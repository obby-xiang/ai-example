/**
 * AI 域 client（端点对齐 backend AiController，见 S4.4 规格 §3）。
 *
 * 响应形态两种并存：多数 AI 端点是**裸对象**，发号与表单附件等业务端点是 `{success,data}`
 * 信封。这里一律用 http.ts 的 post/get 原样放行，需要时用 `unwrapApiData` 拆包。
 */

import type {AxiosRequestConfig} from 'axios'
import {defaultTo, isBoolean, isEmpty, isNumber, isObjectLike, isString} from 'lodash'
import {ApiError, del, get, post} from './http'
import {streamChat, streamConversationEvents as openConversationEventStream} from './sse'
import {logCaughtError} from '@/utils/log-caught-error'
import type {
    ConversationStreamCloseInfo,
    ConversationStreamHandlers,
    ConversationStreamOptions,
    SseFrameHandlers,
    SseStreamOptions
} from './sse'
import {
    toConversationReplayPage,
    toConversationSnapshot,
    type ConversationDelta,
    type ConversationReplayPage,
    type ConversationSnapshot
} from '@/types/sse'
import {normalizeFeedbackRatings, type FeedbackRating} from '@/utils/feedback'
import {getActivePinia} from 'pinia'
import {useWorkspaceStore} from '@/stores/workspace'
import type {TenantUsersEntry} from '@/utils/ai-identity'
import {normalizeSessionId} from '@/utils/ai-identity'
import type {WorkspaceOwnerEvidence} from '@/utils/workspace-owner'
import type {
    AiCancelResult,
    AiChatContext,
    AiChatRequest,
    AiHealth,
    ContextSnapshot,
    AiHistory,
    SessionPurgeResponse,
    ConfirmRequest,
    ConfirmResult,
    FrontendToolClaimAck,
    FrontendToolClaimRequest,
    FrontendToolResultAck,
    FrontendToolResultRequest,
    StreamCloseInfo
} from '@/types/ai'

/** POST /api/ai/chat（SSE 一轮对话；409→SESSION_BUSY 携 runId，503→池饱和/无 key/无 Redis）。 */
export function chat(
    request: AiChatRequest,
    handlers?: SseFrameHandlers,
    options?: SseStreamOptions
): Promise<StreamCloseInfo> {
    return streamChat(request, handlers, options)
}

/**
 * POST /api/ai/confirm（HITL 放行/拒绝；重复 toolCallId → 409 DUPLICATE_TOOL_CALL_ID）。
 * start_export 的 `input` 与 approved 同属一个请求体，完整透传当前编辑值，不在客户端裁成批准标志。
 *
 * <p>`config` 用于显式身份头与挂起归属证据：身份头避免切身份后误发；归属证据决定能否附带当前工作区。
 */
interface WorkspaceRequestConfig extends AxiosRequestConfig {
    workspaceOwnerEvidence?: WorkspaceOwnerEvidence
}

export function confirm(request: ConfirmRequest, config?: WorkspaceRequestConfig): Promise<ConfirmResult> {
    return post<ConfirmResult>('/ai/confirm', withWorkspaceContext(request, config?.workspaceOwnerEvidence), config)
}

/**
 * POST /api/ai/frontend-tool-result（前端工具回灌；重复 → 409，未知 → 409）。
 *
 * <p>`config` 同 {@link confirm}：提交时身份显式随请求发出，避免切换到新身份后旧回灌被 409 丢弃。
 */
export function frontendToolResult(
    request: FrontendToolResultRequest,
    config?: WorkspaceRequestConfig
): Promise<FrontendToolResultAck> {
    return post<FrontendToolResultAck>('/ai/frontend-tool-result',
        withWorkspaceContext(request, config?.workspaceOwnerEvidence), config)
}

/**
 * 只有挂起归属可证明时才附带当前工作区；明确跨任务或证据缺失均不附带，由后端做最终校验。
 */
function withWorkspaceContext<T extends object>(request: T, evidence?: WorkspaceOwnerEvidence): T {
    if (!evidence || !defaultTo(evidence.known, false)) {
        return request
    }
    const context = currentWorkspaceContext()
    if (!context || evidence.taskId !== null && evidence.taskId !== context.taskId) {
        return request
    }
    return {...request, context} as T
}

/** 当前工作区上下文（无活动 pinia / store 异常 ⇒ undefined，绝不阻断请求）。 */
function currentWorkspaceContext(): AiChatContext | undefined {
    try {
        if (!getActivePinia()) {
            return undefined
        }
        return useWorkspaceStore().buildContext()
    } catch (error) {
        logCaughtError(error, 'api/ai.ts:102')
        return undefined
    }
}

/**
 * POST /api/ai/session（**唯一**的会话发号入口）。
 *
 * <p>前端不再自己造 sessionId：切换身份、复制页签、410 恢复、刷新后无会话时统一走这里。
 *
 * <p>响应是普通 JSON：`data.sessionId` 已由后端统一序列化为十进制字符串（long 不会退化成
 * 精度丢失的 number），这里只做形态收窄。
 */
export async function createSession(): Promise<string> {
    const body = await post<unknown>('/ai/session')
    const data = unwrapApiData(body) as { sessionId?: unknown } | null
    const sessionId = normalizeSessionId(data?.sessionId)
    if (!sessionId) {
        throw new Error('Session creation failed: response is missing a valid sessionId')
    }
    return sessionId
}

/**
 * GET /api/ai/tenants（预置租户与用户目录；与后端 `TenantDirectoryController` 同一路径）。
 *
 * <p>不参与租户隔离（用户还没选身份，必须先能读到选项），故不在 `TenantIdentityFilter` 的
 * 边界内、前端也不带身份头。返回 `{tenantId, tenantName?, users:[{userId, displayName|userName}]}`
 * —— 字段兼容由 store 的 `normalizeTenantEntry` 收口。
 */
export function tenantUsers(): Promise<TenantUsersEntry[]> {
    return get<TenantUsersEntry[]>('/ai/tenants')
}

/** POST /api/ai/cancel/{runId}（取消一轮；幂等，重复返回 alreadyCancelled=true）。 */
export function cancel(runId: string, config?: AxiosRequestConfig): Promise<AiCancelResult> {
    return post<AiCancelResult>(`/ai/cancel/${encodeURIComponent(runId)}`, undefined, config)
}

/**
 * POST /api/ai/cancel/client-request（停止闭环 additive 端点）。
 *
 * 只凭**会话 + clientRequestId** 精确定位：后端映射在 /chat 创建 run 前写入，客户端无法用它
 * 指定 runId，也不扫描 run；run 尚未创建时写取消墓碑，随后到达的 /chat 在压缩/建快照/模型调用
 * 前收敛。幂等（重复刷新/重复取消不重复副作用）。
 */
export function cancelClientRequest(
    request: { sessionId: string; clientRequestId: string },
    config?: AxiosRequestConfig
): Promise<{
    cancelled: boolean
    alreadyCancelled: boolean
    clientRequestId?: string
    sessionId?: string
    runId?: string | null
    pendingRun?: boolean
    redisFlagWritten?: boolean
    degraded?: boolean
    note?: string
}> {
    return post('/ai/cancel/client-request', request, config)
}

export interface AiHistoryPage extends AiHistory {
    nextCursor?: string
    /** 后端 Long 十进制字符串；仅作游标代次，不做算术。 */
    revision?: string
}

/** 无参数读取最近一页；latest 限定页大小，before 稳定向前翻页。 */
export function history(
    sessionId: string,
    page: { latest?: number; before?: string } = {}
): Promise<AiHistoryPage> {
    const query = new URLSearchParams()
    if (isNumber(page.latest)) {
        query.set('latest', String(page.latest))
    }
    if (isString(page.before) && !isEmpty(page.before)) {
        query.set('before', page.before)
    }
    const suffix = isEmpty(query.toString()) ? '' : `?${query.toString()}`
    return get<AiHistoryPage>(`/ai/history/${encodeURIComponent(sessionId)}${suffix}`)
}

/** 信封拆包：业务端点 `{success,data}` 取 `data`；AI 域的裸对象原样返回（与 http.ts 拦截器同口径）。 */
function unwrapApiData(body: unknown): unknown {
    if (isObjectLike(body) && isBoolean((body as { success?: unknown }).success)) {
        return (body as { data?: unknown }).data
    }
    return body
}

/**
 * GET /api/ai/context/{sessionId}（上下文占用摘要：刷新恢复）。
 *
 * 姿态与 `/history` 同族：只读、不查 AI key；Redis 不可用或计量未装配时后端回 503
 * （调用方保持现状，**不得**把它当成"用了 0"）。七项拆分 / 压缩台账已不再消费。
 */
export function getContext(sessionId: string): Promise<ContextSnapshot> {
    return get<ContextSnapshot>(`/ai/context/${encodeURIComponent(sessionId)}`)
}

/**
 * DELETE /api/ai/session/{sessionId}（「新建对话」= 完整会话销毁）。
 *
 * 幂等：会话不存在 / 重复删除也返回 200（裸 Map，不套 ApiResponse 信封），故调用方不需要
 * 区分"删过没删过"，也不需要处理 404。`complete/deferred/errors/clientCleanup` 由调用方消费：
 * 本地只按 `clientCleanup` 精确清理，销毁进度本身是后台语义。
 * `config` 同 {@link cancel}：调用方可显式携带操作入口捕获的旧身份头。
 */
export function deleteHistory(sessionId: string, config?: AxiosRequestConfig): Promise<SessionPurgeResponse> {
    return del<SessionPurgeResponse>(`/ai/session/${encodeURIComponent(sessionId)}`, config)
}

/**
 * GET /api/ai/health（AI 可用性）。
 *
 * 不可用时后端返回 **503 + 同一个体**（available=false、code=AI_UNAVAILABLE/AI_REDIS_UNAVAILABLE），
 * 这是正常语义而非异常，故这里把 503 的体照样解析返回，只有网络异常才 reject。
 */
export async function health(): Promise<AiHealth> {
    try {
        return await get<AiHealth>('/ai/health')
    } catch (error) {
        if (error instanceof ApiError && error.status === 503) {
            const body = error.bodyAs<AiHealth>()
            if (body && isBoolean(body.available)) {
                return body
            }
        }
        logCaughtError(error, 'ai:health')
        throw error
    }
}

/**
 * POST /api/ai/frontend-tool-claim（前端工具认领）。
 *
 * <p>只有 `WON` 允许执行；`LOST`/`STALE`/`CANCELLED` 一律不执行。
 */
export function frontendToolClaim(request: FrontendToolClaimRequest): Promise<FrontendToolClaimAck> {
    return post<FrontendToolClaimAck>('/ai/frontend-tool-claim', request)
}

export const aiApi = {
    createSession,
    tenantUsers,
    chat,
    confirm,
    frontendToolResult,
    cancel,
    cancelClientRequest,
    history,
    getContext,
    deleteHistory,
    health,
    frontendToolClaim,
    feedbackSubmit,
    sessionStatus,
    conversationSnapshot,
    getConversationSnapshot: conversationSnapshot,
    conversationEvents,
    getConversationEvents: conversationEvents,
    replayConversationEvents: conversationEvents,
    conversationFeedback,
    getConversationFeedback: conversationFeedback,
    conversationStream
}

/** 会话权威状态（只读，不续 TTL）：EXPIRED/PURGED 需要用户显式新建，UNKNOWN 不得当作过期。 */
export type SessionStatus = 'ALIVE' | 'EXPIRED' | 'PURGED'

/**
 * GET /api/ai/session/{sessionId}/status（只读投影）。
 *
 * <p>
 * 业务端点回 `{success,data:{state}}` 信封：先用 {@link unwrapApiData} 拆包，再只接受
 * ALIVE/EXPIRED/PURGED 三态；非法/缺失一律 UNKNOWN（网络/服务异常照旧向上抛，由调用方归 UNKNOWN），
 * 不把 503 或畸形响应当成过期。
 */
export function sessionStatus(sessionId: string): Promise<SessionStatus | 'UNKNOWN'> {
    return get<unknown>(`/ai/session/${encodeURIComponent(sessionId)}/status`).then((body) => {
        const data = unwrapApiData(body)
        const state = isObjectLike(data) ? (data as { state?: unknown }).state : undefined
        if (state === 'ALIVE' || state === 'EXPIRED' || state === 'PURGED') {
            return state
        }
        return 'UNKNOWN'
    })
}

/** R-163 T5 / B6：赞踩上报（rating ∈ 1/-1/0，0=取消；后端幂等 upsert；不再携带正文 excerpt）。 */
export interface AiFeedbackRequest {
    messageId: string
    sessionId: string
    rating: 1 | -1 | 0
    reasonCode?: string
    reason?: string
}

/** POST /api/ai/feedback（幂等 upsert；message_id 唯一）。 */
export function feedbackSubmit(request: AiFeedbackRequest): Promise<{ saved: boolean; cancelled: boolean }> {
    return post<{ saved: boolean; cancelled: boolean }>('/ai/feedback', request)
}

/** GET /api/ai/conversations/{conversationId}/snapshot（只读 canonical 全量快照）。 */
export async function conversationSnapshot(conversationId: string): Promise<ConversationSnapshot> {
    const body = await get<unknown>(`/ai/conversations/${encodeURIComponent(conversationId)}/snapshot`)
    const snapshot = toConversationSnapshot(body)
    if (snapshot === null) {
        throw new ApiError('Invalid conversation snapshot', 0, 'INVALID_CONVERSATION_SNAPSHOT', body)
    }
    return snapshot
}

export interface ConversationEventsOptions {
    limit?: number
    expectedVersion?: string | number
    expectedRunId?: string
}

/**
 * GET /api/ai/conversations/{conversationId}/events?cursor=&limit=（只读 ReplayPage）。
 *
 * <p>兼容 `(id, cursor, options)` 与 `(id, {cursor, limit, ...})` 两种调用形态。
 */
export async function conversationEvents(
    conversationId: string,
    cursorOrOptions: string | number | ({cursor?: string | number} & ConversationEventsOptions) = '0',
    maybeOptions: ConversationEventsOptions = {}
): Promise<ConversationReplayPage> {
    const options: {cursor?: string | number} & ConversationEventsOptions = isObjectLike(cursorOrOptions)
        ? cursorOrOptions as ({cursor?: string | number} & ConversationEventsOptions)
        : maybeOptions
    const cursor = isObjectLike(cursorOrOptions) ? options.cursor ?? '0' : cursorOrOptions
    const query = new URLSearchParams()
    query.set('cursor', String(cursor))
    if (isNumber(options.limit) && options.limit > 0) {
        query.set('limit', String(Math.floor(options.limit)))
    }
    if (options.expectedVersion !== undefined && options.expectedVersion !== null) {
        query.set('expectedVersion', String(options.expectedVersion))
    }
    if (isString(options.expectedRunId) && !isEmpty(options.expectedRunId)) {
        query.set('expectedRunId', options.expectedRunId)
    }
    const body = await get<unknown>(
        `/ai/conversations/${encodeURIComponent(conversationId)}/events?${query.toString()}`
    )
    const page = toConversationReplayPage(body)
    if (page === null) {
        throw new ApiError('Invalid conversation replay page', 0, 'INVALID_CONVERSATION_REPLAY_PAGE', body)
    }
    return page
}

export type ConversationFeedbackRatings = Record<string, 1 | -1>

/** GET /api/ai/conversations/{conversationId}/feedback（只读 messageId→rating，不读整份 history）。 */
export async function conversationFeedback(conversationId: string): Promise<ConversationFeedbackRatings> {
    const body = await get<unknown>(`/ai/conversations/${encodeURIComponent(conversationId)}/feedback`)
    const normalized = normalizeFeedbackRatings(body)
    const result: ConversationFeedbackRatings = {}
    normalized.forEach((rating: FeedbackRating, messageId: string) => {
        if (rating === 1 || rating === -1) {
            result[messageId] = rating
        }
    })
    return result
}

/** GET /api/ai/conversations/{conversationId}/stream?cursor=（SSE 实时 Delta）。 */
export function conversationStream(
    conversationId: string,
    handlers?: ConversationStreamHandlers,
    options?: ConversationStreamOptions
): Promise<ConversationStreamCloseInfo> {
    return openConversationEventStream(conversationId, handlers, options)
}

/** 便捷别名：会话事件流中的单帧 Delta 工具类型。 */
export type ConversationEventDelta = ConversationDelta
