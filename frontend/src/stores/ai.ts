/**
 * AI 会话 store（状态层）。
 *
 * 形态来源：kimi-k3 `stores/ai.js`（`initSessionId` / 会话镜像 / `loadHistory` 后端对账，
 * 原 .js:25-52 与 248-301），TS 化并按本仓后端契约重写：
 * - 会话 id 存 **sessionStorage**（页签级：同页签刷新保持，新页签是新会话，DC-06③）；
 * - 刷新恢复走"镜像即时恢复 + `GET /api/ai/history/{sessionId}` 对账"两步；
 * - 409 SESSION_BUSY 不当作普通失败：回收乐观气泡（不出现幻影双份），提示里不暴露 runId；
 *   在途轮由刷新恢复**静默续收**（批G，用户看不到「重挂」概念）；
 * - 断流与恢复失败先记内部事实，自动续接耗尽后才发布唯一手动恢复提示；
 * - 契约联动：工作区动作由 workspace store 记入 `recentActions`（随下一轮请求进入
 *   `buildContext().extra.recentActions`）；AI store 只订阅 `ui_event_result` 维护面板回执位。
 */

import {defineStore, getActivePinia} from 'pinia'
import {markRaw, nextTick, watch} from 'vue'
import {findLast, get, head, isEmpty, isFinite, isNil, isObjectLike, last, nth, size, trim, uniq} from 'lodash'
import {importPreflightSubmission, isBlankText, isBrowserUnknownPart, reviewResultOf, reviewTargetOf,
    startLaunchSubmissionOf, TASK_CONTEXT_MISMATCH} from '@/utils/blocks'
import {ApiError, FRONTEND_ERROR_CODES} from '@/api/http'
import {aiApi, type AiHistoryPage} from '@/api/ai'
import {
    AI_MIRROR_PREFIX,
    AI_SESSION_ID_KEY,
    AI_SESSION_LOCK_PREFIX,
    currentAiIdentity,
    identityFingerprint,
    identityHeaders,
    isSameIdentity,
    mirrorStorageKey,
    normalizeIdentity,
    normalizeSessionId,
    sessionIdStorageKey,
    sessionLockName,
    writeAiIdentity,
    type AiIdentity,
    type TenantUsersEntry
} from '@/utils/ai-identity'
import {
    SSE_TIMEOUT_CODES,
    probeReattach,
    type ArchiveTrimSignal,
    type SseFrameHandlers,
    type SseStreamOptions
} from '@/api/sse'
import {ElMessage} from 'element-plus'
import router, {ROUTE_NAMES} from '@/router'
import {getPageHandler, onWorkspaceEvent, useWorkspaceStore} from '@/stores/workspace'
import {useTaskStore} from '@/stores/task'
import {tasksApi} from '@/api/tasks'
import {type Task} from '@/types/task'
import {aiConfigErrorKey} from '@/constants/ai-settings-copy'
import {
    deriveFrontendToolBudgetMs,
    abandonInFlightFrontendTools,
    executeFrontendTool,
    parseToolArgs
} from '@/utils/frontend-tools'
import {toolStatusOfOutcome} from '@/utils/ui-receipt'
import {FRONTEND_TOOLS, UI_HANDOFF_TOOLS} from '@/types/tools'
import type {ActiveUploadHandoff} from '@/types/ui-handoff'
import {
    abortUiOperations,
    beginUiTurn,
    clearUiAnnouncement,
    peekUiAnnouncement,
    requestFilePicker,
    canUseFilePicker,
    uploadFileNameOf,
    validateUploadArgs
} from '@/utils/ai-dom-tools'
import {
    currentAiEpoch,
    listAiRegions,
    resolveAiRef,
    type AiRegion
} from '@/utils/ai-regions'
import {aiHighlight, clearUiHighlights} from '@/utils/ai-dom-tools'
import {
    isAlreadyApplied,
    applyFrameToParts,
    compareCompactionEvents,
    deriveProjections,
    findToolPart,
    historyToolCallStatus,
    isCompactionEventInserted,
    isSystemRejectPhantom,
    jobIdOfToolResult,
    markApplied,
    outcomeStatus,
    reopenRecoveredStreamPart,
    sealTrailingStreamPart,
    upsertToolPart as writeToolPart,
    canWriteSubmittedValuesToMessage,
    submittedValuesFromResult
} from '@/utils/parts'
import {ErrorCode, STRUCTURED_RESULT_MAX_CHARS, type SuspendPoolSaturated} from '@/types/api'
import {toTaskIdText} from '@/utils/task-id'
import {toSafeEpochMs} from '@/utils/safe-time'
import {
    compareSeq,
    frameSeq,
    isTerminalFrame,
    maxSeq,
    seqIdentityOf,
    type SseConfirmDecisionFrame,
    type SseFrame,
    type SseFrontendToolResultFrame,
    type SseSuspendedFrame,
    type SseToolResultFrame,
    type ToolOutcome,
    type TruncationNoticeCode
} from '@/types/sse'
import {
    GENERATIVE_FORM_TOOL,
    MIRROR_VERSION,
    type ActiveGenerativeForm,
    type AiBusyRunRef,
    type AiHealth,
    type AiHistory,
    type AiHistoryCompactionEvent,
    type AiHistoryMessage,
    type AiLoadErrorScope,
    type AiLoadErrorView,
    type AiPreparingRun,
    type AiRecoveryGap,
    type AiRecoveryGapReason,
    type AiRunCurrent,
    type AiRunCurrentEntry,
    type AiSessionMirror,
    type AuthoritativeTerminalFacts,
    type ChatMessage,
    type ConfirmCallOptions,
    type ContextUsage,
    type FrontendToolResultAck,
    type GateStaleCode,
    type GateSubmission,
    type ImportPrepareCandidate,
    type MessagePart,
    type MessageTruncationFields,
    type PendingToolCall,
    type ReviewSubmission,
    type SessionPurgeResponse,
    type ToolPart,
    type ToolPartPatch,
    type ToolRunStatus
} from '@/types/ai'
import type {FormSpec, FormValueIssue} from '@/types/form-schema'
import type {ExportFilterItemInput, ExportJobInput} from '@/types/export-filter'
import {parseImportPrepareCandidate} from '@/utils/import-prepare-submission'
import {
    FORM_DRAFT_PREFIX,
    clearFormDraft,
    flushFormDraft,
    formDraftKey,
    loadFormDraft,
    pruneFormDrafts,
    saveFormDraft,
    scheduleFormDraft
} from '@/utils/form-draft'
import {
    DEFINITION_DISPLAY_SNAPSHOT_KEY,
    parseFormSchema,
    checkFormIssues
} from '@/types/form-schema'

/**
 * 复核提交受理后的页面同步现场（提交时刻捕获）。
 */
interface ReviewTaskSync {
    taskId: string
    toolCallId: string
    sessionId: string
    identity: AiIdentity | null
}

/** start_review 批准提交白名单：仅 reviewerId 十进制正整数文本，其余形状本地拒绝。 */
function parseReviewSubmission(input: unknown): ReviewSubmission | null {
    if (!isObjectLike(input) || Array.isArray(input)) {
        return null
    }
    const raw = input as Record<string, unknown>
    if (Object.keys(raw).length !== 1 || typeof raw.reviewerId !== 'string'
        || !/^[1-9][0-9]*$/.test(raw.reviewerId)) {
        return null
    }
    return {reviewerId: raw.reviewerId}
}

/** 提交时刻的复核同步现场：任务号优先权威预检，其次权威结果，再次当前工作区；缺任务号不同步。 */
function reviewTaskSyncOf(
    part: ToolPart | null,
    toolCallId: string,
    sessionId: string,
    identity: AiIdentity | null
): ReviewTaskSync | null {
    if (!part || part.name !== 'start_review') {
        return null
    }
    const targetTaskId = reviewTargetOf(part)?.taskId ?? null
    const resultTaskId = reviewResultOf(part)?.taskId ?? null
    const workspaceTaskId = (() => {
        try {
            const value = getActivePinia() ? useWorkspaceStore().taskId : null
            return value === null || value === undefined ? null : String(value)
        } catch (error) {
            logCaughtError(error, 'stores/ai.ts:reviewTaskSync')
            return null
        }
    })()
    const taskId = targetTaskId ?? resultTaskId ?? workspaceTaskId
    if (taskId === null || taskId === '') {
        return null
    }
    return {taskId, toolCallId, sessionId, identity}
}

/** 待权威结果到达的复核同步现场（confirm 200 受理时暂存，tool_result 成功/停止轮结果消费）。 */
const pendingReviewSyncs = new Map<string, ReviewTaskSync>()
/** 同一会话/身份/任务/工具调用的 import.syncReview 只调用一次（409 与 tool_result/历史结果共用）。 */
const reviewSyncRequested = new Set<string>()

function pendingReviewSyncKey(sessionId: string, toolCallId: string): string {
    return `${sessionId}\0${toolCallId}`
}

function reviewTaskSyncRequestKey(sync: ReviewTaskSync): string {
    const identity = sync.identity === null ? '' : `${sync.identity.tenantId}:${sync.identity.userId}`
    return `${sync.sessionId}\0${identity}\0${sync.taskId}\0${sync.toolCallId}`
}
import {baseErrorCode, buildErrorCard} from '@/utils/error-card'
import {
    runExpiryAnchorOf,
    runExpiryRemainingMs,
    type RunExpiryAnchor
} from '@/utils/run-expiry'
import {translate} from '@/composables/useCopy'
import {userFacingErrorText} from '@/utils/ui-error'
import {logCaughtError} from '@/utils/log-caught-error'

/** sessionStorage 键：会话 id 与镜像前缀（Task 4 起带身份时追加 `tenantId:userId` 指纹）。 */
export const SESSION_ID_KEY = AI_SESSION_ID_KEY
export const MIRROR_PREFIX = AI_MIRROR_PREFIX

const FORM_REJECTION_SUFFIX = '.rejected'

interface StoredFormRejection {
    fieldErrors: FormValueIssue[]
    error: string | null
}

function formRejectionKey(toolCallId: string): string {
    return `${formDraftKey(toolCallId)}${FORM_REJECTION_SUFFIX}`
}

function saveFormRejection(toolCallId: string, fieldErrors: FormValueIssue[], error: string | null): void {
    try {
        const target = globalThis.sessionStorage
        if (!target) {
            return
        }
        target.setItem(formRejectionKey(toolCallId), JSON.stringify({fieldErrors, error}))
    } catch (caught) {
        logCaughtError(caught, 'stores/ai.ts:form-rejection-save')
    }
}

function loadFormRejection(toolCallId: string): StoredFormRejection | null {
    try {
        const target = globalThis.sessionStorage
        const raw = target ? target.getItem(formRejectionKey(toolCallId)) : null
        if (isEmpty(raw)) {
            return null
        }
        const parsed: unknown = JSON.parse(raw ?? '')
        if (!isObjectLike(parsed) || Array.isArray(parsed)) {
            return null
        }
        const record = parsed as Record<string, unknown>
        const rawIssues = Array.isArray(record.fieldErrors) ? record.fieldErrors : []
        const fieldErrors: FormValueIssue[] = []
        for (const item of rawIssues) {
            if (!isObjectLike(item)) {
                continue
            }
            const issue = item as Record<string, unknown>
            const code = typeof issue.code === 'string' ? issue.code : ''
            if (isEmpty(code)) {
                continue
            }
            fieldErrors.push({
                key: typeof issue.key === 'string' ? issue.key : '',
                code,
                message: typeof issue.message === 'string' ? issue.message : ''
            })
        }
        return {
            fieldErrors,
            error: typeof record.error === 'string' ? record.error : null
        }
    } catch (caught) {
        logCaughtError(caught, 'stores/ai.ts:form-rejection-load')
        return null
    }
}

function clearFormRejection(toolCallId: string): void {
    try {
        const target = globalThis.sessionStorage
        if (!target) {
            return
        }
        target.removeItem(formRejectionKey(toolCallId))
    } catch (caught) {
        logCaughtError(caught, 'stores/ai.ts:form-rejection-clear')
    }
}

/**
 * 同批后续表单的排队态 —— 只保存"重建这张卡所需"的三件。
 *
 * <p>为什么不在排队时就建 `ActiveGenerativeForm`：活动表单的 `status` 蕴含"用户此刻能填/能交"，
 * 排队中的那张还没有这个语义；草稿仍按 toolCallId 留在 sessionStorage（{@link loadFormDraft}），
 * 轮到它时再回填。这样"同一时刻只有一个活动表单"由类型本身约束，不靠调用方自觉。
 */
export interface QueuedGenerativeForm {
    toolCallId: string
    runId: string
    /** 已过防御性解析的 schema（解析失败的不会进队） */
    form: FormSpec
}

/** `send()` 收尾结果：composer 据此决定是否保稿与回稿。 */
export type AiSendOutcome = 'ok' | 'error' | 'interrupted' | 'cancelled' | 'not-sent'

export interface AiSendResult {
    outcome: AiSendOutcome
    /** 本轮新记录的用户消息 id；发送前早退时为 null。 */
    userMessageId: string | null
}

/**
 * 通知槽级别（AR-13）：**随通知自身写入**，不从 `lastRoundOutcome` 推断 ——
 * 换会话/新轮留下的旧结局不得把一条无害提示染红。
 */
export type NoticeSeverity = 'info' | 'success' | 'warning' | 'error'

/** 当前轮的 AbortController（模块级：不进响应式状态）。 */
let currentAbort: AbortController | null = null
/** 被 stop() 本地中止的传输：停止触发的待补切换会话后仍按 cancelled 收尾（不得误判为 interrupted）。 */
const stopAbortedControllers = new WeakSet<AbortController>()
/**
 * 已在**同步入口**发起、但尚未完成建连登记的接管 runId（模块级，问题2）。
 *
 * <p>`reattachActive` / `resumeSnapshotStream` 的首个 await（`ensureSession`）之前，
 * `activeStreamRunId` 还没登记。若用户在这一刻点停止，旧判据看不到"正在接管的这一轮"，
 * 会误判为"没有可停的轮"。本值只在两个入口的最前面同步置位，建连/早退/停止/新轮/换会话时清除
 * —— 它不参与连接判活（那仍由 `activeStreamRunId` + `currentAbort` 决定）。
 */
let pendingAttachRunId: string | null = null
/** 待补切 AI 导航的一次性补切任务（stop/终态共用的确定性收口；新发送在补切完成前不得使用旧会话）。 */
let aiTaskNavigationCompletionTask: Promise<void> | null = null
const historyRequestGenerations = new Map<string, number>()
const contextRequestGenerations = new Map<string, number>()
const historyDoneRequestGenerations = new Map<string, number>()
const unconfirmedHistoryRequestFloors = new Map<string, number>()
const historyRequestsInFlight = new Map<string, number>()

interface TerminalHistoryFollowup {
    sessionId: string
    runId: string
    messageId: string
}

type TerminalHistoryResolution =
    | { kind: 'invalid' }
    | { kind: 'pending' }
    | { kind: 'ready'; followup: TerminalHistoryFollowup; message: ChatMessage }

type RecoveryProbe = Awaited<ReturnType<typeof probeReattach>>

interface SnapshotRecoveryPreload {
    current: AiRunCurrent | null
    error: unknown | null
}

interface HistoryCommitGuard {
    isValid(): boolean

    settle(): void
}

const terminalHistoryFollowups = new Map<string, TerminalHistoryFollowup>()
const terminalHistoryFollowupWaiters = new WeakMap<AutoRecoveryOperation, string>()

function historyRunKey(sessionId: string, runId: string): string {
    return `${sessionId}\0${runId}`
}

function clearTerminalHistoryFollowups(sessionId: string): void {
    const prefix = `${sessionId}\0`
    for (const key of [...terminalHistoryFollowups.keys()]) {
        if (key.startsWith(prefix)) {
            terminalHistoryFollowups.delete(key)
        }
    }
}

function clearUnconfirmedHistoryMarkers(sessionId: string, runId: string): void {
    const key = historyRunKey(sessionId, runId)
    terminalHistoryFollowups.delete(key)
    unconfirmedHistoryRequestFloors.delete(key)
}

function clearTerminalHistoryState(sessionId: string, runId?: string): void {
    if (runId !== undefined) {
        clearUnconfirmedHistoryMarkers(sessionId, runId)
        const key = historyRunKey(sessionId, runId)
        historyDoneRequestGenerations.delete(key)
        return
    }
    clearTerminalHistoryFollowups(sessionId)
    const prefix = `${sessionId}\0`
    for (const [key] of unconfirmedHistoryRequestFloors) {
        if (key.startsWith(prefix)) {
            unconfirmedHistoryRequestFloors.delete(key)
        }
    }
    for (const [key] of historyDoneRequestGenerations) {
        if (key.startsWith(prefix)) {
            historyDoneRequestGenerations.delete(key)
        }
    }
}

function recordUnconfirmedHistoryFloor(sessionId: string, runId: string | null | undefined): void {
    const key = historyRunKey(sessionId, runId ?? '')
    if (unconfirmedHistoryRequestFloors.has(key)) {
        return
    }
    unconfirmedHistoryRequestFloors.set(key, historyRequestGenerations.get(sessionId) ?? 0)
}

function unconfirmedHistoryFloor(sessionId: string, runId: string | null | undefined): number {
    return unconfirmedHistoryRequestFloors.get(historyRunKey(sessionId, runId ?? '')) ?? 0
}

function moveUnconfirmedHistoryFloor(sessionId: string, previousRunId: string, nextRunId: string): void {
    if (previousRunId === nextRunId) {
        return
    }
    const previousKey = historyRunKey(sessionId, previousRunId)
    const floor = unconfirmedHistoryRequestFloors.get(previousKey)
    if (floor === undefined) {
        return
    }
    const nextKey = historyRunKey(sessionId, nextRunId)
    const nextFloor = Math.max(floor, unconfirmedHistoryRequestFloors.get(nextKey) ?? 0)
    unconfirmedHistoryRequestFloors.set(nextKey, nextFloor)
    unconfirmedHistoryRequestFloors.delete(previousKey)
}

function noteHistoryDoneEvidence(
    sessionId: string,
    requestGeneration: number,
    entries: readonly AiHistoryMessage[]
): void {
    for (const entry of entries) {
        if (entry.type.toUpperCase() !== 'ASSISTANT' || !entry.runId
            || entry.outcome !== 'DONE' || isTranscriptDegraded(entry)) {
            continue
        }
        const key = historyRunKey(sessionId, entry.runId)
        const applied = Math.max(historyDoneRequestGenerations.get(key) ?? 0, requestGeneration)
        historyDoneRequestGenerations.set(key, applied)
    }
}

/**
 * 会话发号引导门（模块级）。
 *
 * <p>同一身份并发进入（面板恢复 + 首条发送 + 复制页签判定）只发**一次** `POST /api/ai/session`；
 * 切换身份/换会话时递增 `sessionGateToken`，在途旧号的回包据此丢弃（不得写进新身份）。
 */
let sessionGate: Promise<string> | null = null
let sessionGateFingerprint: string | null = null
let sessionGateToken = 0
/** 会话现场代次：复制清理/主动换会话后，旧代次的异步回包与回调一律失效。 */
let sessionEpoch = 0

/** 所有权探活只在同一会话、同一现场代次内单飞。 */
let ownershipProbe: { sessionId: string; epoch: number; task: Promise<void> } | null = null

interface HealthProbeResult {
    health: AiHealth | null
    error: unknown | null
}

let healthProbe: Promise<HealthProbeResult> | null = null
/** 目录加载单飞句柄（`ensureSession` 在需要身份时等待它，而不是让面板阻塞启动）。 */
let directoryGate: Promise<void> | null = null
let directoryGateEpoch = -1

function applyExistingCompactionEvent(
    anchored: ChatMessage | undefined,
    existing: ChatMessage,
    event: NonNullable<AiHistory['events']>[number]
): void {
    if (!anchored) {
        return
    }
    if (existing === anchored) {
        const eventIndex = anchored.parts.findIndex((part) => part.kind === 'event' && part.eventId === event.eventId)
        const anchorIndex = event.anchorToolCallId
            ? anchored.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === event.anchorToolCallId)
            : -1
        if (anchorIndex < 0 || eventIndex < 0 || eventIndex >= anchorIndex) {
            return
        }
    }
    canRemoveCompactionEventPart(existing, event.eventId)
    isCompactionEventInserted(anchored, {
        eventId: event.eventId,
        anchorToolCallId: event.anchorToolCallId,
        atMs: toSafeEpochMs(event.atMs) ?? undefined
    })
}

async function forceIdentitySession(
    identity: AiIdentity,
    adoptFresh: () => void,
    applyIdentity: () => void,
    ensureSession: () => Promise<void>
): Promise<void> {
    clearHandoffOrigin()
    adoptFresh()
    writeAiIdentity(identity)
    applyIdentity()
    try {
        sessionStorage.removeItem(sessionIdStorageKey(identity))
    } catch (error) {
        logCaughtError(error, 'ai:force-identity:clear-pointer')
    }
    await ensureSession()
}

async function prepareDuplicatedTab(
    identity: AiIdentity | null,
    sourceSessionId: string,
    identityAtEntry: AiIdentity | null,
    adoptFresh: () => void,
    ensureSession: () => Promise<void>
): Promise<void> {
    clearDuplicatedTabStorage(identity)
    adoptFresh()
    rememberHandoffOrigin(sourceSessionId, identityAtEntry)
    rotatePageId()
    await ensureSession()
}

function claimOwnerSession(sessionId: string, identity: AiIdentity | null): void {
    ownedSessionId = sessionId
    clearReturnIntentPending()
    postOwnership('claim', sessionId, identity)
}

function claimReturningSession(sessionId: string, identityAtEntry: AiIdentity | null): void {
    returnIntentPending = {
        sessionId,
        fingerprint: identityAtEntry ? identityFingerprint(identityAtEntry) : ''
    }
    postOwnership('claim', sessionId, identityAtEntry, {returning: true})
}

function releaseProbedSessionLock(verdict: Awaited<ReturnType<typeof probeSessionLock>>): void {
    if (verdict !== 'occupied') {
        releaseSessionLock()
    }
}

/**
 * 当前轮的宿主助手消息 id（模块级：与 `currentAbort` 同为"这一轮"的身份判据）。
 *
 * issue#5 R2：终帧只允许复位**本轮**的轮次级状态 —— 旧轮迟到帧（`resetSession` 之后、
 * 或新轮已起）不得把新轮标记成空闲。runId 不能单独做判据：新一轮 start 帧到达之前
 * `activeRunId` 仍是上一轮的值，而宿主消息 id 在 send / reattachActive / 续收入口即已就位。
 */
let activeRoundHostId: string | null = null
let authoritativeTerminalSealedRunId: string | null = null

/**
 * 轮次纪元：**真正换轮**才递增 —— `send()` 起新轮、`reattachActive()` 重挂到
 * 既有轮、`adoptFreshSession()` 换会话、`stop()` 取消本轮。
 *
 * 与 `currentAbort` 的分工：后者是**连接**身份，挂起收流（服务端主动收流 → `finally` 置 null）
 * 与决策后的同轮重连（`resumeSnapshotStream` 换 controller）都会换掉/清掉它，但那一轮**并未结束**
 * ——在途前端工具的结局仍属于本轮，必须照常写段终态并回灌。因此 `runFrontendTool` 的"晚到结局
 * 丢弃"守卫比对本纪元，而不是比对 controller 引用；上列四个换轮入口之外的任何路径都不得递增。
 */
let roundEpoch = 0

/**
 * 真轮**开流**的单调计数：只在收到 `start` 帧时 +1。
 *
 * <p>为什么不复用 `roundEpoch`：`send()` 在**开流之前**就递增纪元，一条撞 409 SESSION_BUSY 的
 * 发送（后端拒绝、本轮从未开始）也会让它变化 —— 拿纪元判"取数窗口内起过真轮"会误判。
 * `start` 帧是后端对"这一轮真的开始了"的正面证据，且只增不减：即使这一轮在窗口内**已收尾**
 * （loading/suspended/currentAbort 全部复位），计数也已前进，历史不得再整替。
 */
let roundStartSeq = 0

/**
 * 轮次现场快照（B2 共性代次）：异步动作**入队/发起时**取一份，回到现场再比一次。
 *
 * <p>三件一起判：会话身份（换会话后旧现场不得落进新会话）、轮次纪元（停止/换轮即失效）、
 * 以及必要时的 runId（同一会话里只允许原来那一轮）。判据本身是纯函数、不读 store 状态
 * —— 排队工具在 `frontendToolChains` 里等执行时也能拿它自查。
 */
interface RoundGuard {
    sessionId: string | null
    epoch: number
    runId: string | null
    /** 帧来自接管/续收通道；有副作用工具的恢复只认持久台账或后端明确事实。 */
    recovery?: boolean
}

function captureRound(sessionId: string | null, runId: string | null, recovery = false): RoundGuard {
    return {sessionId, epoch: roundEpoch, runId, recovery}
}

/**
 * 是否仍是同一轮现场。
 *
 * <p>runId 只做**附加**约束：调用方读不到当前 run（轮已收尾 / 首次挂载）时以会话 + 纪元为准，
 * 否则同会话里换了 run 也算换轮。
 */
function isStillSameRound(guard: RoundGuard, sessionId: string | null, runId: string | null): boolean {
    if (roundEpoch !== guard.epoch || sessionId !== guard.sessionId) {
        return false
    }
    return guard.runId === null || runId === null || runId === guard.runId
}

/**
 * 记录某轮已见最大帧序号（B2 有界）：唯一写入口 —— 只增不减 + 只留最近 {@link RUN_SEQ_MAX_RUNS} 个 runId。
 *
 * <p>为什么有界：`runSeq` 按 runId 累积、随会话长期存活，长会话里每个 run 一条永不回收。
 * 键序即插入序，超窗时丢最旧的那个；未超窗时返回原对象（不制造无谓的响应式写入）。
 */
const RUN_SEQ_MAX_RUNS = 16

function recordRunSeq(runSeqs: Record<string, string>, runId: string, seq: string): Record<string, string> {
    const previous = runSeqs[runId]
    runSeqs[runId] = previous === undefined || compareSeq(seq, previous) > 0 ? seq : previous
    const ids = Object.keys(runSeqs)
    if (ids.length <= RUN_SEQ_MAX_RUNS) {
        return runSeqs
    }
    return Object.fromEntries(
        ids.slice(-RUN_SEQ_MAX_RUNS).map((id) => [id, runSeqs[id] as string] as const)
    )
}

/**
 * 本页签该 run 的**已应用**最大帧序号（回放锚点的"已应用"部分）。
 *
 * <p>为什么不能用服务端 `runs/current.archiveMaxSeq`：那是"归档里最大的号"，不是"本页签收到的号"。
 * 刷新/重挂时以它当 `lastSeq`，服务端会跳过本端从未收到的 `suspended` / `confirm_request` /
 * `frontend_tool_request` —— 挂起卡恢复不出来、无卡的自动前端工具永远不执行（后端只能等超时）。
 * 本函数只回答"本页签确实处理过哪些帧"：`runSeq`（按 run 记录的应用台账，随镜像落盘）+ 各消息的
 * `appliedSeqs`（同一份事实的按消息视图，取最大值即可 —— 帧去重仍按单帧序号判定）。
 *
 * <p>**有效重放锚点 = 已应用 ∪ 持久历史完整物化**：`resumeSnapshotStream` 在入口再与
 * {@link persistentMaterializedToolSeq} 取大。历史转录在工具段整批落盘时，该段 seq 之前的文本已完整
 * 写入；只按"已应用"重放会把已物化的尾巴再追加一遍，并在工具段之后另起一段（C193-2）。
 *
 * @returns null = 本端锚点未知；调用方不得因此清空既有段或把旧请求帧当成首次执行
 */
function appliedSeqOfRun(runSeq: Record<string, string>, messages: ChatMessage[], runId: string): string | null {
    let applied: string | null = runSeq[runId] ?? null
    for (const message of messages) {
        if (message.runId !== runId || !Array.isArray(message.appliedSeqs)) {
            continue
        }
        for (const seq of message.appliedSeqs) {
            applied = maxSeq(applied, seq)
        }
    }
    return applied
}

/**
 * 无镜像锚点时的重放位置：只有本地已有正文/工具进度才从归档尾续收；本地没有任何进度时
 * 必须从 0 全量重放，否则已归档的前缀不会补发。
 *
 * @param appliedSeq      本页签已应用的帧序号；非 null 时永远优先
 * @param hasLocalProgress 当前宿主是否已有正文或工具段
 * @param archiveMaxSeq   服务端归档最大序号
 * @returns lastSeq 与实际展示缺口标记（只有“本地有进度但缺前缀”才为 true）
 */
function recoveryReplayAnchor(appliedSeq: string | null, hasLocalProgress: boolean,
                              archiveMaxSeq: string): { lastSeq: string; recoveryGap: boolean } {
    const hasArchive = archiveMaxSeq !== '' && compareSeq(archiveMaxSeq, '0') > 0
    return {
        lastSeq: appliedSeq ?? (hasLocalProgress ? archiveMaxSeq : '0'),
        recoveryGap: appliedSeq === null && hasLocalProgress && hasArchive
    }
}

/**
 * 持久历史**完整物化**的重放边界（窄口径，只服务 `resumeSnapshotStream`）。
 *
 * <p>触发场景（C193-2）：镜像 `runSeq` 停在思考段最后一个 delta 之前（如 66），而历史转录已在
 * 挂起写点整批落盘（工具段 `seq=68`，段前 536 字符思考文本完整）。从 66 重放时
 * `delta(67)` 到达宿主末尾是工具段，`openStreamPart` 只续写末尾段 ⇒ 同一段思考被拆成第二张卡。
 *
 * <p>只认**宿主 runId 匹配**且**带持久 `entryId`** 的工具段：这类段的 seq 来自服务端转录
 * （= suspended 帧号），段前文本已完整物化；镜像段（无 entryId）与实时段不构成物化证据。
 * `transcriptDegraded` / `truncated` / `recoveryGap` 任一为真时历史并非"完整物化"，
 * 保持调用方原锚点（返回 null）。
 *
 * @returns 持久物化边界；null = 不抬高（保持原 lastSeq）
 */
function persistentMaterializedToolSeq(host: ChatMessage | undefined, runId: string): string | null {
    if (!host || host.runId !== runId
        || (typeof host.transcriptDegraded === 'boolean' && host.transcriptDegraded) || (typeof host.truncated === 'boolean' && host.truncated) || (typeof host.recoveryGap === 'boolean' && host.recoveryGap)) {
        return null
    }
    let materialized: string | null = null
    for (const part of host.parts) {
        if (part.kind === 'tool' && partEntryId(part) !== null) {
            materialized = maxSeq(materialized, partSeq(part))
        }
    }
    return materialized
}

/**
 * 轮终态序号（M-d / fix2）：`done` / `error` 各递增一次，且只在**本轮**的终帧上递增
 * （帧归属守卫已在前置 `ownedByActiveRound` 分支返回旧轮帧）。
 *
 * <p>为什么需要它：决策 POST 在途时，本轮的结局帧可能先到（帧与决策同锁发出）——
 * `suspended` 会被结局帧清掉，此后 `reconnectSuspendedRun` 的"帧先于 POST"补救分支就
 * 必须能区分"帧只是清了挂起（本轮仍在服务端挂起，要续收）"与"本轮已经收口（绝不重连终态）"。
 * 决策入口捕获本值，送达后不等 ⇒ 不重连。不响应式、不落镜像。
 */
let roundTerminalSeq = 0

/**
 * 409 幂等拒绝后**等待真实裁决**的宽限（毫秒）—— 到点仍未收到结局帧，
 * 就拉一次 `GET /api/ai/runs/current` 校正（见 `syncGateFromAuthority`）。
 * 取值 3s：挂起期心跳节拍 2s，结局帧与决策同锁发出（`ConfirmGate.submitDecision` 的
 * 「落库 → 发帧 → 唤醒」），故 3s 足够覆盖正常投递；再等只是让用户多看一会儿假态。
 */
export const GATE_SYNC_GRACE_MS = 3000

/**
 * FE-17：409 后权威校正的**次数上限**（有界重试，含首次）。
 *
 * 旧口径只查一次：条目仍 PENDING（滞后读）/ 轮次快照取不到时，门卡就永久停在
 * 「已提交，同步中…」——双按钮与输入区一直禁用，只能刷新。改成有界退避（3s / 6s / 12s，
 * 合计 21s）后，用尽即**解锁并如实提示**：409 是幂等拒绝，用户重试不会翻转已落的裁决。
 */
export const GATE_SYNC_MAX_ATTEMPTS = 3

/** 409 后的校正在途计时器（按 toolCallId 记账；模块级，不进响应式状态）。 */
const gateSyncTimers = new Map<string, ReturnType<typeof setTimeout>>()
/** 已完成的校正轮次（按 toolCallId 记账；`armGateSync` 的退避指数与"用尽"判据）。 */
const gateSyncAttempts = new Map<string, number>()

function disarmGateSync(toolCallId: string): void {
    const timer = gateSyncTimers.get(toolCallId)
    if (timer !== undefined) {
        clearTimeout(timer)
        gateSyncTimers.delete(toolCallId)
    }
    gateSyncAttempts.delete(toolCallId)
}

function disarmAllGateSync(): void {
    gateSyncTimers.forEach((timer) => clearTimeout(timer))
    gateSyncTimers.clear()
    gateSyncAttempts.clear()
}

/** 会话镜像是否已启动（防止重复 $subscribe）。 */
let mirrorStarted = false
let mirrorTimer: ReturnType<typeof setTimeout> | null = null
/** trailing 写盘的 idle 句柄（有 requestIdleCallback 时用它，避免占渲染帧）。 */
let mirrorIdleHandle: number | null = null
/** G4：最后一次真实落盘时刻（throttle 的 leading 判据）与节流窗口。 */
let mirrorLastWriteAt = 0
const MIRROR_THROTTLE_MS = 300

/** 展示历史每页条目数（首屏只取最接近现在的一页；「加载更早」每次再向前取一页）。 */
export const HISTORY_PAGE_SIZE = 200

/** 取消待写的 trailing（timer + idle 各一），pagehide/可见性 flush 前必须先取消，避免重复写。 */
function cancelMirrorSchedule(): void {
    if (mirrorTimer !== null) {
        clearTimeout(mirrorTimer)
        mirrorTimer = null
    }
    if (mirrorIdleHandle !== null) {
        const cancel = (window as unknown as { cancelIdleCallback?: (handle: number) => void }).cancelIdleCallback
        if (typeof cancel === 'function') {
            cancel(mirrorIdleHandle)
        }
        mirrorIdleHandle = null
    }
}

/** 把一次（已经节流过的）落盘放到浏览器空闲期；没有 idle API 时同步执行。 */
function writeMirrorWhenIdle(run: () => void): void {
    const requestIdle = (window as unknown as {
        requestIdleCallback?: (callback: () => void, options?: { timeout?: number }) => number
    }).requestIdleCallback
    if (typeof requestIdle !== 'function') {
        run()
        return
    }
    mirrorIdleHandle = requestIdle(() => {
        mirrorIdleHandle = null
        run()
    }, {timeout: MIRROR_THROTTLE_MS})
}

/**
 * **开流前**瞬时失败的有界重试。
 *
 * <p>判据极窄 —— 只有"一个帧都没收到"（`sawAnyFrame === false`）、本轮仍属当前连接、且失败是
 * 瞬时类型（网络不可达 / 502/503/504 的传输层失败）时才重试；`SESSION_BUSY` / `SESSION_PURGED`
 * 与配置类 503（无 key / 无模型 / Redis 不可用）都**不**重试。重试复用同一条用户气泡与同一条
 * 助手消息（零副作用：不追加消息、不重跑工具、不换会话），次数 = 1（共 2 次尝试）。
 *
 * <p>重试复用**同一个 clientRequestId**：若第一次请求其实已到达后端（映射已绑定既有 run），
 * 后端回 409 SESSION_BUSY + `duplicateRequest=true`；这里识别为本条请求的重复到达，同步接管本轮
 * 现场后由后台 probe 走既有 events/reattach（或 preparing 有界恢复）自动收帧 —— 既不新建第二条
 * 驱动，也不显示"消息没发出"，且不 await 整条 SSE 才返回。
 */
export const PRE_STREAM_RETRY_MAX = 1
/** 重试前等待（毫秒）：给瞬时抖动一个恢复窗口，但不让用户感知为"卡住"。 */
export const PRE_STREAM_RETRY_DELAY_MS = 400

/**
 * 共用**有界自动恢复**的预算：每类事件最多自动尝试次数、两次尝试的间隔。
 *
 * <p>四类事件（准备中 / 首帧超时 / 历史读取失败 / 410 已换会话）共用同一套预算与调度：
 * 只对**可证明零副作用**的恢复动作发起（读快照、读历史、把既有轮接回来），绝不重发用户消息、
 * 不重放工具；耗尽后一律回到既有的手动出口（错误条重试 / 回稿）。
 */
export const AUTO_RECOVERY_MAX_ATTEMPTS = 2
export const AUTO_RECOVERY_DELAY_MS = 400

/** 自动恢复的四类触发面（预算与调度按类共享；同类同时只有一条恢复链）。 */
export type AutoRecoveryKind = 'preparing' | 'first-frame' | 'history' | 'purged'

export interface AiManualRecoveryView {
    scope: 'history' | 'current'
    reason: 'load' | 'unconfirmed' | 'interrupted' | 'first-frame' | 'archive-window' | 'transcript-degraded'
    runId?: string
    error: AiLoadErrorView | null
}

/** 已排上的自动恢复计时器（按类唯一）。 */
const autoRecoveryTimers = new Map<AutoRecoveryKind, ReturnType<typeof setTimeout>>()
/** 正在等下一次尝试的解析函数（作废时立刻放行，避免悬空 await）。 */
const autoRecoveryWaiters = new Map<AutoRecoveryKind, () => void>()
/** 正在执行的恢复尝试；旧 finally 只释放自己持有的 operation。 */
const autoRecoveryInFlight = new Map<AutoRecoveryKind, AutoRecoveryOperation>()
/** 每类一个版本号：换会话 / 停止 / 新轮 / 用户手动重试都推进它，链路每步之后对版。 */
const autoRecoveryEpochs = new Map<AutoRecoveryKind, number>()

function hasActiveAutoRecovery(store: { sessionId: string }): boolean {
    return [...autoRecoveryOperations].some(([kind, operation]) => operation.sessionId === store.sessionId
        && operation.epoch === autoRecoveryEpoch(kind))
}

function currentAutoRecoveryOperation(
    store: { sessionId: string },
    kind: AutoRecoveryKind
): AutoRecoveryOperation | undefined {
    const operation = autoRecoveryOperations.get(kind)
    return operation !== undefined && operation.sessionId === store.sessionId
    && operation.epoch === autoRecoveryEpoch(kind) ? operation : undefined
}

function hasTerminalFollowupRecovery(
    store: { sessionId: string; manualRecovery: AiManualRecoveryView | null },
    runId: string
): boolean {
    const active = currentAutoRecoveryOperation(store, 'history')
    return active?.terminalFollowupRunId === runId
        || terminalHistoryFollowups.has(historyRunKey(store.sessionId, runId))
        || store.manualRecovery?.reason === 'unconfirmed' && store.manualRecovery.runId === runId
}

let recoveryOperationSequence = 0
const activeRecoveryOperations = new Set<number>()

function beginRecoveryOperation(store: { restoringRecovery: boolean }): number {
    recoveryOperationSequence += 1
    const token = recoveryOperationSequence
    activeRecoveryOperations.add(token)
    store.restoringRecovery = true
    return token
}

function endRecoveryOperation(store: { restoringRecovery: boolean }, token: number): void {
    activeRecoveryOperations.delete(token)
    if (activeRecoveryOperations.size === 0) {
        store.restoringRecovery = false
    }
}

function clearRecoveryOperations(store: { restoringRecovery: boolean }): void {
    activeRecoveryOperations.clear()
    store.restoringRecovery = false
}

interface AutoRecoveryOperation {
    store: { restoringRecovery: boolean; sessionId: string }
    token: number
    epoch: number
    sessionId: string
    terminalFollowupRunId: string | null
    ended: Promise<void>
    settle: () => void
}

const autoRecoveryOperations = new Map<AutoRecoveryKind, AutoRecoveryOperation>()

function autoRecoveryEpoch(kind: AutoRecoveryKind): number {
    return autoRecoveryEpochs.get(kind) ?? 0
}

function beginAutoRecoveryOperation(
    store: { restoringRecovery: boolean; sessionId: string },
    kind: AutoRecoveryKind,
    epoch: number,
    terminalFollowupRunId: string | null = null
): AutoRecoveryOperation {
    let settle = (): void => {
    }
    const ended = new Promise<void>((resolve) => {
        settle = resolve
    })
    const operation = {
        store,
        token: beginRecoveryOperation(store),
        epoch,
        sessionId: store.sessionId,
        terminalFollowupRunId,
        ended,
        settle
    }
    autoRecoveryOperations.set(kind, operation)
    return operation
}

function endAutoRecoveryOperation(kind: AutoRecoveryKind, operation: AutoRecoveryOperation): void {
    if (autoRecoveryOperations.get(kind) === operation) {
        autoRecoveryOperations.delete(kind)
        endRecoveryOperation(operation.store, operation.token)
    }
    if (autoRecoveryInFlight.get(kind) !== operation) {
        operation.settle()
    }
}

/**
 * 作废自动恢复：清计时器、放行等待中的链路、推进版本号并释放整链 operation。
 * 缺省 = 全部作废（换会话 / 停止 / 新发送这类"现场整体作废"的出口）。
 */
function cancelAutoRecovery(kind?: AutoRecoveryKind): void {
    const kinds = kind === undefined
        ? uniq<AutoRecoveryKind>([
            ...autoRecoveryEpochs.keys(),
            ...autoRecoveryTimers.keys(),
            ...autoRecoveryWaiters.keys(),
            ...autoRecoveryInFlight.keys(),
            ...autoRecoveryOperations.keys()
        ])
        : [kind]
    for (const item of kinds) {
        autoRecoveryEpochs.set(item, autoRecoveryEpoch(item) + 1)
        const timer = autoRecoveryTimers.get(item)
        if (timer !== undefined) {
            clearTimeout(timer)
            autoRecoveryTimers.delete(item)
        }
        const waiter = autoRecoveryWaiters.get(item)
        if (waiter !== undefined) {
            autoRecoveryWaiters.delete(item)
            waiter()
        }
        const operation = autoRecoveryOperations.get(item)
        if (operation !== undefined) {
            endAutoRecoveryOperation(item, operation)
        }
    }
}

function canWaitAutoRecoveryDelay(kind: AutoRecoveryKind): Promise<boolean> {
    return new Promise<boolean>((resolve) => {
        const waiter = (): void => resolve(false)
        autoRecoveryWaiters.set(kind, waiter)
        const timer = setTimeout(() => {
            if (autoRecoveryTimers.get(kind) === timer) {
                autoRecoveryTimers.delete(kind)
            }
            if (autoRecoveryWaiters.get(kind) === waiter) {
                autoRecoveryWaiters.delete(kind)
            }
            resolve(true)
        }, AUTO_RECOVERY_DELAY_MS)
        autoRecoveryTimers.set(kind, timer)
    })
}

/**
 * O02：同 tick「停止 + 发送」时，发送在**停止落地**（cancel 送达）前最多等这么久。
 *
 * <p>停止是一个决策：`stop()` 的本地收敛是同步的，cancel 请求则要一点时间才到后端。
 * 发送等它落地，才不会撞上"停止尚未传播"的残留 409（那会让界面谎报"上一轮仍在进行中"）。
 * 等待有界：后端不可达时不能让用户的新消息卡在输入框里 —— 超时后照常发送，残影 409
 * 仍由 {@link isAuthoritativeBusyRun} 拦下。
 */
export const STOP_SETTLE_MAX_WAIT_MS = 2_000

/**
 * **start 帧之前就停止**时，"停止意向"的有效期（毫秒）。
 *
 * <p>这段时间里后端可能刚建好这一轮（runId 只能从 start 帧或下一条消息的 409 响应体里拿到）。
 * 超时即作废 —— 绝不拿一个很久以前的停止意向去取消后来的新轮。
 */
export const STOP_INTENT_TTL_MS = 60_000

/**
 * run 级停止墓碑**补取消**的去重集合（模块级，有界）。
 *
 * <p>刷新后墓碑仍指向一条在服务端还在跑的 run（cancel 当时没送达）：允许在既有取消通道上
 * **静默补一次**。同一 runId 只补一次、集合只留最近若干个 —— 不轮询、不无限重试，也绝不对
 * 别的 runId 发取消（旧 run 的墓碑不得误杀新轮）。
 */
const STOP_TOMBSTONE_RECANCEL_MAX = 16
const stopTombstoneRecancelled = new Set<string>()

/**
 * start 帧之前停止的**意向登记**（按 /chat 传输句柄记账，模块级）。
 *
 * <p>为什么不能只放 store 的一个槽：停止后可能马上切身份 / 新建对话（`adoptFreshSession`
 * 清空 store 现场），而被停的那一轮的 start 仍会从**旧传输**回来。意向必须跟着传输走，
 * 才能在被停轮自己的 start 到达时按**旧身份**精确补 cancel，且不把旧 run 的任何状态写进
 * 新身份会话。不同宿主的 start（新轮）只会让"这条传输"的意向继续等待，绝不误取消新轮。
 *
 * <p>生命周期：自身 start 命中 ⇒ 消耗；自身传输收尾仍无 start ⇒ 删除；超过
 * {@link STOP_INTENT_TTL_MS} ⇒ 删除；条数有界（最旧的先丢，不重试、不轮询）。
 */
interface PendingStopIntentEntry {
    hostMessageId: string | null
    at: number
    transport: AbortController
    /** 发出停止时的会话号（换会话时按它精确判定哪些意向要转成"只取消"）。 */
    sessionId: string | null
    /** 发出停止时的会话身份（跨身份切换后仍按旧身份取消）。 */
    identity: AiIdentity | null
    /**
     * true = 会话/身份已切换，只取消、不写当前 store 的 `stoppedRunId` / 镜像 / 忙态。
     */
    cancelOnly: boolean
}

const STOP_INTENT_MAX_ENTRIES = 8
const pendingStopIntents = new Map<AbortController, PendingStopIntentEntry>()
/**
 * 已消费（start 命中并补过 cancel）的停止传输：之后从这条连接再派发的任何帧都不得写进
 * 当前现场（尤其是切身份后旧会话的帧不得落进新会话）。
 */
const consumedStopTransports = new WeakSet<AbortController>()

/**
 * 换会话时把**该会话**所有待 start 的停止意向转成"只取消"：
 * 旧会话的 run 仍可能在服务端启动，但它的任何状态都不得写进新会话。
 */
function markSessionStopIntentsCancelOnly(
    sessionId: string | null,
    identity: AiIdentity | null
): void {
    for (const [transport, entry] of pendingStopIntents) {
        if (entry.sessionId !== sessionId) {
            continue
        }
        pendingStopIntents.set(transport, {
            ...entry,
            cancelOnly: true,
            identity: identity ?? entry.identity
        })
    }
}

function rememberPendingStopIntent(entry: PendingStopIntentEntry): void {
    pendingStopIntents.set(entry.transport, entry)
    while (pendingStopIntents.size > STOP_INTENT_MAX_ENTRIES) {
        const oldest = pendingStopIntents.keys().next().value
        if (oldest === undefined) {
            break
        }
        pendingStopIntents.delete(oldest)
    }
}

function forgetPendingStopIntent(transport: AbortController): void {
    pendingStopIntents.delete(transport)
}

function isStopIntentHostMatch(intent: PendingStopIntentEntry, hostMessageId: string): boolean {
    return intent.hostMessageId !== null && intent.hostMessageId === hostMessageId
}

/** 该传输是否已被标记为"只取消、不再写入本地现场"（切身份 / 换会话后的旧传输）。 */
function isCancelOnlyStopTransport(transport: AbortController): boolean {
    const cancelOnly = pendingStopIntents.get(transport)?.cancelOnly; return typeof cancelOnly === 'boolean' && cancelOnly
}

/** 该传输是否已被消费（已补过 cancel）—— 之后任何帧都不得写本地现场。 */
function isConsumedStopTransport(transport: AbortController): boolean {
    return consumedStopTransports.has(transport)
}

/**
 * 新连接顶替旧连接时的统一释放：旧连接若挂着**start 之前停止**的意向，不能直接 abort ——
 * 它是唯一能等到被停轮 runId 的通道；改成"只取消"让它继续等，其余情况照旧中止。
 */
function releaseSupersededTransport(transport: AbortController | null): void {
    if (transport === null) {
        return
    }
    if (canMarkPendingStopIntentCancelOnly(transport, null)) {
        return
    }
    try {
        transport.abort()
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:703')
        // 忽略：中止失败不影响新连接
    }
}

/**
 * 切身份 / 换会话时把这条**待 start** 的停止意向改成"只取消"：
 * 保留传输等旧轮 start，命中后按保存的旧身份取消，且不写当前现场。
 *
 * @returns 是否确实有可保留的停止意向（false = 普通在途连接，调用方可按既有口径中止）
 */
function canMarkPendingStopIntentCancelOnly(
    transport: AbortController,
    identity: AiIdentity | null
): boolean {
    const entry = pendingStopIntents.get(transport)
    if (entry === undefined) {
        return false
    }
    pendingStopIntents.set(transport, {
        ...entry,
        cancelOnly: true,
        identity: identity ?? entry.identity
    })
    return true
}

/**
 * 每轮发送前的客户端请求 id（停止闭环 additive）。
 *
 * <p>为什么需要：新一轮 /chat 已发出但 start 未到就停止、随后刷新时，本端从未拿到 runId。
 * 只有把这个**发送前生成**的 id 写进本页签镜像，刷新后才能让后端精确关联/取消这一轮
 * （run 尚未创建时后端留墓碑，随后 /chat 在压缩/建快照/模型调用前收敛）。
 * 它不是 runId，不能指定别人的轮。
 */
function newClientRequestId(): string {
    const cryptoApi = globalThis.crypto as (Crypto & { randomUUID?: () => string }) | undefined
    if (cryptoApi && typeof cryptoApi.randomUUID === 'function') {
        return cryptoApi.randomUUID()
    }
    return `creq-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

/**
 * 同一 clientRequestId 的"按 id 取消"只发一次（模块级，有界）：重复刷新/重入不重复请求。
 * 失败也不重试 —— 墓碑/映射本身是幂等的，下一次刷新仍可再试一次。
 */
const CLIENT_REQUEST_CANCEL_MAX = 16
const clientRequestCancelSent = new Set<string>()
const clientRequestCancelInFlight = new Map<string, Promise<void>>()

function canBeginClientRequestCancel(clientRequestId: string): boolean {
    if (clientRequestCancelSent.has(clientRequestId)) {
        return false
    }
    clientRequestCancelSent.add(clientRequestId)
    if (clientRequestCancelSent.size > CLIENT_REQUEST_CANCEL_MAX) {
        const oldest = clientRequestCancelSent.values().next().value
        if (typeof oldest === 'string') {
            clientRequestCancelSent.delete(oldest)
        }
    }
    return true
}

function canBeginTombstoneRecancel(runId: string): boolean {
    if (stopTombstoneRecancelled.has(runId)) {
        return false
    }
    stopTombstoneRecancelled.add(runId)
    if (stopTombstoneRecancelled.size > STOP_TOMBSTONE_RECANCEL_MAX) {
        const oldest = stopTombstoneRecancelled.values().next().value
        if (typeof oldest === 'string') {
            stopTombstoneRecancelled.delete(oldest)
        }
    }
    return true
}

const STOP_RUN_PREFIX = 'ai-stopped-run:'
const STOP_RUN_TTL_MS = 24 * 60 * 60 * 1000

function stoppedRunKey(sessionId: string, runId: string, identity: AiIdentity | null): string | null {
    if (identity === null) {
        return null
    }
    return `${STOP_RUN_PREFIX}${[identityFingerprint(identity), sessionId, runId].map((part) => encodeURIComponent(part)).join(':')}`
}

function rememberStoppedRun(sessionId: string, runId: string, identity: AiIdentity | null): void {
    const key = sessionId === '' ? null : stoppedRunKey(sessionId, runId, identity)
    if (key === null) {
        return
    }
    try {
        localStorage.setItem(key, JSON.stringify({at: Date.now()}))
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:796')
        // 当前页签的镜像仍是停止事实的兜底持久面。
    }
}

function hasStoppedRun(sessionId: string, runId: string, identity: AiIdentity | null): boolean {
    const key = sessionId === '' ? null : stoppedRunKey(sessionId, runId, identity)
    if (key === null) {
        return false
    }
    try {
        const raw = localStorage.getItem(key)
        if (raw === null) {
            return false
        }
        const value = JSON.parse(raw) as { at?: unknown }
        if (typeof value.at !== 'number' || Date.now() - value.at > STOP_RUN_TTL_MS) {
            localStorage.removeItem(key)
            return false
        }
        return true
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:817')
        return false
    }
}

function clearStoppedRuns(sessionId: string, identity: AiIdentity | null): void {
    if (identity === null) {
        // 无身份 = 没有该会话的墓碑键形可清；不迁移、不猜别人的键。
        return
    }
    const prefix = `${STOP_RUN_PREFIX}${encodeURIComponent(identityFingerprint(identity))}:${encodeURIComponent(sessionId)}:`
    try {
        const keys: string[] = []
        for (let index = 0; index < localStorage.length; index += 1) {
            const key = localStorage.key(index)
            if (key?.startsWith(prefix)) {
                keys.push(key)
            }
        }
        keys.forEach((key) => localStorage.removeItem(key))
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:834')
        // 被销毁会话的 id 不复用；失败不影响新会话。
    }
}

/**
 * O02：`stop()` 的落地闸门（模块级，与 `currentAbort` 同为"这一轮"的句柄）。
 * 非 null = 有一次停止还在等 cancel 送达；{@link send} 据此先等它落地。
 */
let stopSettleGate: Promise<void> | null = null

/**
 * **正在进行的那一次**停止的归属令牌（与 `stopSettleGate` 成对）。
 *
 * <p>`stop()` 的 `finally` 只能清自己那一次：第一次停止的 cancel 在途时若已换会话（新建对话 /
 * 切身份会把 `stopping` 本地复位）并又发起了一次停止，迟到的 `finally` 不得把第二次的
 * `stopping` / 落闸门抹掉 —— 否则新发送不等 cancel 落地就开流，撞上停止尚未传播的 409。
 */
let activeStopToken: object | null = null

/** 等停止落地（有界：见 {@link STOP_SETTLE_MAX_WAIT_MS}）。无停止在途 = 立即返回。 */
function waitForStopSettlement(): Promise<void> {
    const gate = stopSettleGate
    if (gate === null) {
        return Promise.resolve()
    }
    return new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, STOP_SETTLE_MAX_WAIT_MS)
        void gate.then(() => {
            clearTimeout(timer)
            resolve()
        })
    })
}

/**
 * 同一 runId 的**续流驱动**预算 —— 一次 SSE 生命周期
 * （一次 `aiApi.reattachRun` 调用，其内部已自带 4 次退避重连）。
 *
 * <p>为什么按"生命周期"而不是按"连接"计：连接一断就清登记会让另一个恢复入口下一拍
 * 再建一条，两条驱动各烧一份内部重试预算。所有权与预算都按 runId 固化到"驱动"上：
 * 连接存活、退避、重连都是同一个驱动；只有终态 / 停止 / 换会话 /
 * 显式动作（决策、用户重试）才释放或重置，连接结束本身不算放弃这一轮。
 */
export const RUN_STREAM_DRIVE_BUDGET = 1

/** M08-R2：某 run 的续流驱动现场（所有权 + 预算）。 */
interface RunStreamDrive {
    /** 驱动令牌（每次真正接管时递增；旧驱动的收尾据它判定"已被接管"） */
    token: number
    /** 已消耗的生命周期预算（只有**中断**收尾才消耗：终态/挂起/准备中/用户停止都不算） */
    used: number
    /** 是否有在途驱动（连接存活 / 退避 / 重连中） */
    active: boolean
}

/** M08-R2：驱动令牌发号器（模块级：与 `currentAbort` 同为连接/驱动身份判据）。 */
let runStreamDriveSeq = 0

/** 这些码即使带 5xx 也是**确定性**失败（重试只会重复同一结果）。 */
const NON_TRANSIENT_PRE_STREAM_CODES: ReadonlySet<string> = new Set([
    ErrorCode.SESSION_BUSY,
    ErrorCode.SESSION_PURGED,
    ErrorCode.AI_CONVERSATION_VERSION_UNSUPPORTED,
    ErrorCode.AI_UNAVAILABLE,
    ErrorCode.AI_KEY_MISSING,
    ErrorCode.AI_KEY_UNREADABLE,
    ErrorCode.AI_REDIS_UNAVAILABLE,
    ErrorCode.NO_MODEL_CONFIGURED
])

/** 开流前失败是否属于"瞬时、可安全重试"（零副作用）类型。 */
function isTransientPreStreamError(error: unknown): boolean {
    if (!(error instanceof ApiError)) {
        return false
    }
    if (NON_TRANSIENT_PRE_STREAM_CODES.has(error.code)) {
        return false
    }
    if (error.code === FRONTEND_ERROR_CODES.NETWORK_ERROR || error.status === 0) {
        return true
    }
    // 502/504 = 网关瞬时失败；503 在配置类码被排除后也只剩传输层/池抖动
    return error.status === 502 || error.status === 503 || error.status === 504
}

/**
 * 同一 {@code clientRequestId} 的重复到达识别（停止闭环兼容批）。
 *
 * <p>开流前瞬时失败会复用同一个 id 重发 /chat；后端若发现这个 id 已绑定既有 run，会回既有
 * 409 SESSION_BUSY 形态 + additive 标记 `duplicateRequest=true` 并回显 `clientRequestId`。
 * 只有**回显与本次 id 完全一致**才算重复（避免普通 409 的猜测）；命中后走既有 events/reattach
 * 自动收帧，不显示"没发出去"、不回收气泡、不启动第二条驱动。
 *
 * @returns 既有 runId；null = 不是本条请求的重复回执
 */
function duplicateClientRequestRunId(error: unknown, clientRequestId: string): string | null {
    if (!(error instanceof ApiError) || error.status !== 409) {
        return null
    }
    const body = error.bodyAs<{ duplicateRequest?: unknown; clientRequestId?: unknown; runId?: unknown }>()
    if (!body || body.duplicateRequest !== true || body.clientRequestId !== clientRequestId) {
        return null
    }
    return typeof body.runId === 'string' && body.runId !== '' ? body.runId : null
}

/** 仅精确的 409 + AI_CONVERSATION_VERSION_UNSUPPORTED 才算对话主版本停止。 */
function isConversationVersionUnsupportedError(error: unknown): boolean {
    return error instanceof ApiError
        && error.status === 409
        && error.code === ErrorCode.AI_CONVERSATION_VERSION_UNSUPPORTED
}

/** 任意异常 → 视图错误现场（机器码，不含文案）。 */
function toLoadErrorView(scope: AiLoadErrorScope, error: unknown): AiLoadErrorView {
    if (error instanceof ApiError) {
        return {scope, code: error.code, status: error.status, at: Date.now()}
    }
    return {scope, code: FRONTEND_ERROR_CODES.UNKNOWN_ERROR, status: 0, at: Date.now()}
}

/** 阶段心跳里的真实已用毫秒（Long 字符串/null 缺省；非法 = null）。 */
function heartbeatElapsedMs(frame: { elapsedMs?: unknown }): number | null {
    const elapsed = toSafeEpochMs(frame.elapsedMs as number | string | null | undefined)
    return elapsed !== null ? Math.max(0, elapsed) : null
}

/** `/history.total` 的入站契约：只认十进制字符串；归一为非负安全整数，非法 = null。 */
function historyTotalOf(value: unknown): number | null {
    if (typeof value !== 'string' || value === '') {
        return null
    }
    const parsed = toSafeEpochMs(value)
    return parsed !== null && Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : null
}

/** 409 回执 → 可手动指回的进行中轮（runId 不可用时返回 null）。 */
function readBusyRunRef(error: ApiError): AiBusyRunRef | null {
    const body = error.bodyAs<{ runId?: unknown; unknown?: unknown }>()
    if (!body || body.unknown === true || typeof body.runId !== 'string' || isBlankText(body.runId)) {
        return null
    }
    return {runId: body.runId}
}

/**
 * 中性「状态未确认」终帧的判据。
 *
 * <p>只认**显式标记**（协议增量，均为 additive 键）：`code=TURN_UNCONFIRMED` / `turnEnd=unconfirmed`
 * / `unconfirmed=true`。**不**拿 `AI_REDIS_UNAVAILABLE` 猜 —— 那是真实故障码，猜错会把普通失败
 * 说成"可能成功"，比不说更糟。
 */
function isUnconfirmedTerminal(frame: unknown): boolean {
    const raw = frame as { code?: unknown; turnEnd?: unknown; unconfirmed?: unknown }
    return raw.code === 'TURN_UNCONFIRMED' || raw.turnEnd === 'unconfirmed' || raw.unconfirmed === true
}

function isTranscriptErrorCode(code: unknown): boolean {
    return typeof code === 'string'
        && (baseErrorCode(code) === 'AI_TRANSCRIPT_INCOMPLETE' || baseErrorCode(code) === 'AI_TRANSCRIPT_WRITE_FAILED')
}

function isTranscriptDegraded(source: {
    transcriptDegraded?: unknown
    historyComplete?: unknown
    code?: unknown
    errorCode?: unknown
}): boolean {
    if (source.transcriptDegraded === true || source.historyComplete === false) {
        return true
    }
    return [source.code, source.errorCode].some(isTranscriptErrorCode)
}

function clearTranscriptErrorPresentation(message: ChatMessage): void {
    if (isTranscriptErrorCode(message.code)) {
        message.code = null
    }
    if (isTranscriptErrorCode(message.errorCard?.baseCode)) {
        message.errorCard = null
    }
}

function hasOtherFailurePresentation(message: ChatMessage): boolean {
    if (typeof message.code === 'string' && !isBlankText(message.code) && !isTranscriptErrorCode(message.code)) {
        return true
    }
    return message.errorCard != null && !isTranscriptErrorCode(message.errorCard.baseCode)
}

function isCompletedTranscriptDegraded(source: {
    type?: unknown
    outcome?: unknown
    runStatus?: unknown
    cancelled?: unknown
    code?: unknown
    turnEnd?: unknown
    unconfirmed?: unknown
    transcriptDegraded?: unknown
    historyComplete?: unknown
    errorCode?: unknown
}): boolean {
    const completed = source.runStatus === 'DONE' || source.outcome === 'DONE'
        || (source.type === 'done' && source.cancelled !== true)
    return completed && !isUnconfirmedTerminal(source) && isTranscriptDegraded(source)
}

/**
 * `error` 终帧是否是**用户取消**的中性收口（停止闭环）。
 *
 * <p>取消有时由后端以 `error` 帧送达（`AI_RUN_CANCELLED`，可能带 `_AFTER_PARTIAL` /
 * `_AFTER_TOOL_SIDE_EFFECT` 派生后缀）。它和 `done{cancelled:true}` 是同一事实：不是失败、
 * 不出错误卡/错误通知、`lastRoundOutcome='cancelled'`、消息打 `stopped`，因此也不会出现继续。
 * 只认基础码为 `AI_RUN_CANCELLED`；其它错误码一律不受影响。
 */
function isCancelledTerminalError(frame: unknown): boolean {
    const code = (frame as { code?: unknown }).code
    return typeof code === 'string' && code !== '' && baseErrorCode(code) === ErrorCode.AI_RUN_CANCELLED
}

/**
 * 目录行收窄（`{tenantId, users:[{userId,displayName}]}`）：非正整数 id / 空用户组一律丢弃，
 * 面板只渲染收窄后的数据（模型/后端返回畸形数据不该让下拉崩掉）。
 */
function normalizeTenantEntry(raw: unknown): TenantUsersEntry | null {
    if (!isObjectLike(raw)) {
        return null
    }
    const candidate = raw as { tenantId?: unknown; tenantName?: unknown; users?: unknown }
    const tenantId = toTaskIdText(candidate.tenantId)
    if (tenantId === null || !Array.isArray(candidate.users)) {
        return null
    }
    const users = candidate.users
        .map((item) => {
            if (!isObjectLike(item)) {
                return null
            }
            const user = item as { userId?: unknown; displayName?: unknown; userName?: unknown }
            const userId = toTaskIdText(user.userId)
            if (userId === null) {
                return null
            }
            const label = typeof user.displayName === 'string' && user.displayName !== ''
                ? user.displayName
                : (typeof user.userName === 'string' && user.userName !== '' ? user.userName : String(userId))
            return {userId, displayName: label}
        })
        .filter((user): user is { userId: string; displayName: string } => user !== null)
    return users.length > 0
        ? {
            tenantId,
            ...(typeof candidate.tenantName === 'string' && candidate.tenantName !== '' ? {tenantName: candidate.tenantName} : {}),
            users
        }
        : null
}

/** 目录里是否有该身份（刷新恢复时校验存量身份仍然有效）。 */
function containsDirectoryEntry(directory: TenantUsersEntry[], identity: AiIdentity): boolean {
    return directory.some(
        (entry) => entry.tenantId === identity.tenantId
            && entry.users.some((user) => user.userId === identity.userId)
    )
}

/** 页面离开/隐藏时的立即落盘是否已装上（只装一次）。 */
let mirrorFlushInstalled = false
let mirrorFlushHandler: (() => void) | null = null
/** 工作区契约事件订阅是否已启动 + 反订阅句柄。 */
let workspaceSyncStarted = false
let workspaceSyncStops: Array<() => void> = []

/**
 * 成功即**不回执位**的 ui_event（"结果已在工具卡/业务页体现"）。
 *
 * 这些写类动作的成功都能在页面上直接看见（导航换页、取消作业后的状态、导入批次/动作后的
 * 页面状态、任务列表刷新）；模型侧要的证明也已由工具结果回灌文本给出。
 *
 * **保留回执的成功结果**（"视口外/异步，页面此刻看不全"）：
 * - `download`：文件落在下载目录，不在视口内。
 *
 * **失败/被拒永远保留**；未知事件（新后端）也保留 —— 不凭名字猜"用户看得见"。
 *
 * 底层不动：`workspace.touch` / `recentActions` / `dispatchUiEvent` 的记录与广播全部照旧 ——
 * 本表只决定 **AI 面板回执位**（`lastUiEventResult`）写不写。
 */
const SILENT_SUCCESS_UI_EVENTS: ReadonlySet<string> = new Set([
    'open_page',
    'restore_task',
    'cancel_job',
    'export_started',
    'refresh_tasks'
])

/**
 * 页签随机 id（**只**用于 pageId 轮换）。会话 id 一律由后端 `POST /api/ai/session` 发号，
 * 本函数与"会话"无关 —— 名字保持中性，防止再被误用为本地会话号。
 */
export function createPageIdToken(): string {
    try {
        if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
            return crypto.randomUUID()
        }
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1092')
        // 落回退实现
    }
    return `s-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

/**
 * 挂起条目态（后端 `PendingToolCall` 状态常量 / `runs/current` 的 `entryStatus`）
 * → 确认门回执（`decision` + 段终态）。
 *
 * 为什么不复用 `frameStatusToPendingStatus`：那张表是**帧/回灌**口径，**不收录 `APPROVED` /
 * `EXECUTED`**（`/confirm` 的 409 响应体与 `runs/current` 却正是这两个值），照用会把"已批准"
 * 读成"未定"⇒ 门卡永远收不了口。`null` = 条目仍未定（PENDING / 未知态）。
 */
function gateReceiptOfStatus(status: unknown, outcome?: unknown, executed?: unknown): {
    decision?: 'approved' | 'rejected' | 'cancel';
    status: ToolRunStatus;
    accepted?: boolean;
} | null {
    switch (status) {
        case 'APPROVED':
        case 'EXECUTED': {
            const terminal = status === 'EXECUTED' || executed === true
            const mapped = terminal ? outcomeStatus(outcome) : null
            if (outcome === 'rejected' || mapped === 'rejected') {
                return {decision: 'rejected', status: 'rejected', accepted: false}
            }
            if (outcome === 'cancelled' || mapped === 'cancelled') {
                return {decision: 'cancel', status: 'cancelled', accepted: false}
            }
            return {
                decision: 'approved',
                status: terminal ? (mapped ?? 'succeeded') : 'running',
                accepted: true
            }
        }
        case 'REJECTED':
        case 'REJECTED_ARGUMENTS':
            return {decision: 'rejected', status: 'rejected', accepted: false}
        case 'TIMEOUT':
            return {status: 'expired', accepted: false}
        case 'CANCELLED':
        case 'FRONTEND_CANCELLED':
            // S13：取消是用户决策（与 confirm_decision(decision=cancel) 帧同口径）⇒「✗ 已取消」
            return {decision: 'cancel', status: 'cancelled', accepted: false}
        case 'BLOCKED':
            return {status: 'blocked', accepted: false}
        default:
            return null
    }
}

/**
 * 回包缺失（网络/超时，status=0）或服务端未给出可判定结局（5xx）：请求可能已被受理 ——
 * 调用方不得立刻回退成可重复提交，只能进入有界权威对账或保持「结果待确认」。
 */
function isUnknownOutcomeError(error: ApiError): boolean {
    return error.status === 0 || error.status >= 500
}

const SAFE_ERROR_DETAIL_FIELDS = ['message', 'error', 'detail'] as const

function safeErrorDetailOf(error: unknown): string | null {
    if (!(error instanceof ApiError)) {
        return null
    }
    const body = error.bodyAs<Record<string, unknown>>()
    if (body === null) {
        return null
    }
    for (const field of SAFE_ERROR_DETAIL_FIELDS) {
        const value = get(body, field)
        if (typeof value === 'string') {
            const detail = trim(value)
            if (!isEmpty(detail)) {
                return detail
            }
        }
    }
    return null
}

/**
 * ── RC-4：复制页签会话隔离（三层握手）─────────
 *
 * <h3>为什么不用 navigation type 判据</h3>
 * `performance.getEntriesByType('navigation')[0].type` 不能区分复制页签：浏览器按历史恢复复制页签时
 * 类型为 `back_forward`，且复制页签会连 `sessionStorage` 一起继承，两页签共写同一后端会话。
 *
 * <h3>三层握手</h3>
 * ① **pageId**：每页签一个 `crypto.randomUUID()` 存 `sessionStorage`（`ai-tab-page-id`）——
 *    本页签身份，随刷新保持；复制页签会继承原值，故**判为复制品时轮换**。
 * ② **Web Locks 探活**（决定性判据）：`navigator.locks.request('ai-session-<sessionId>',
 *    { ifAvailable: true })` —— 拿到锁 ⇒ 本页签是原页签（持锁到文档销毁）；回调收到 `null`
 *    ⇒ 该会话已被另一页签持有 ⇒ **本页签是复制品** ⇒ 起新会话，不接管原会话。
 *    锁是浏览器按**文档（页签）**维护的资源，不依赖任何前端启发式。
 * ③ **BroadcastChannel**（`ai-session-ownership`）：`claim` / `released` 两种广播 ——
 *    原页签 `pagehide` 时广播 `released`（**让渡意向**），被判为复制品的**空白**页签在
 *    {@link OWNERSHIP_RELEASE_GRACE_MS} 宽限后**再探一次锁**才接手；原页签在这段期间重新广播
 *    `claim`（刷新回来拿到同一把锁）⇒ 副本撤销接手。
 *
 * <h3>为什么 `released` 不是"立刻交接"</h3>
 * `pagehide` 一到就 `released` + 释放锁会让刷新 / 慢重载时空白副本立刻接手，原页签的新文档
 * 回来反被判成复制品并清屏。故 `pagehide` 只广播意向、**不**同步释放锁（锁的真实归属由浏览器在
 * 文档销毁时裁决），并给副本一段**有界宽限**：
 * <ul>
 * <li>宽限是**顺序辅助**，不是"某毫秒能证明所有浏览器/任意慢重载"——锁始终是唯一裁决；</li>
 * <li>确实关掉的页签：文档销毁 ⇒ 锁释放 ⇒ 副本宽限后探活拿到锁，照旧接手（现有意图保留）；</li>
 * <li>比宽限还慢的重载：副本可能先接手。回来的原页签凭 `pagehide` 写下的**返回意向**
 *   （{@link RETURN_INTENT_KEY}，一次性、按 pageId + 时效校验）认出自己不是复制品，只把角色
 *   降级为 'duplicate'，**不清会话、不清屏**（复制页签没有这份意向，仍走"换新会话 + 清镜像"）。</li>
 * </ul>
 *
 * <h3>bfcache</h3>
 * `pagehide.persisted === true` = 文档进 bfcache（还会回来）⇒ **不广播、不释放**；`pageshow`
 * 恢复后做一次**有界重认领**：锁仍归我 ⇒ 重播 `claim`；锁已归别人 ⇒ 角色降级为 'duplicate'，
 * 但不清会话（清屏在 bfcache 恢复时是灾难），也不再自认 owner（不双广播）。
 *
 * 环境不支持 Web Locks（旧浏览器 / jsdom）⇒ 判 'unsupported'，按**恢复**处理（保守：不丢现场）。
 */

/** 本页签 pageId 的 sessionStorage 键（RC-4 ①）。 */
export const PAGE_ID_KEY = 'ai-tab-page-id'
/** 会话所有权锁名前缀（RC-4 ②）：`ai-session-<sessionId>`；带身份时 `ai-session-<t>:<u>:<sessionId>`。 */
export const SESSION_LOCK_PREFIX = AI_SESSION_LOCK_PREFIX
/** 所有权广播通道名（RC-4 ③）。 */
export const OWNERSHIP_CHANNEL_NAME = 'ai-session-ownership'
/** 锁探活次数与间隔（RC-4 ②）：刷新时旧文档的锁可能尚未随文档销毁释放，限次重试再判"被占"。 */
export const LOCK_PROBE_ATTEMPTS = 3
export const LOCK_PROBE_RETRY_MS = 150
/**
 * 让渡宽限（毫秒）：副本收到 `released` 后等这么久再探活/接手，给原页签的新文档留出"拿回同一把锁
 * 并重播 claim"的窗口（`claim` 会撤销待接手）。取 1500ms 只是常见刷新时长的折中，**不是正确性证明**
 * —— 真正的裁决仍是锁；慢于宽限的重载由 {@link RETURN_INTENT_KEY} 的降级路兜住"不清屏"。
 */
export const OWNERSHIP_RELEASE_GRACE_MS = 1500
/** 「本页签刚从 pagehide 回来」的一次性意向键（慢重载时用来区分"回来的原页签"与"复制页签"）。 */
export const RETURN_INTENT_KEY = 'ai-session-return-intent'
/** 返回意向的有效期：过期的意向不再可信（避免旧值把后续复制页签误判成原页签）。 */
export const RETURN_INTENT_TTL_MS = 60_000

/** 本页签的会话所有权角色（RC-4）：'duplicate' = 由复制产生、已换新会话且尚未接手原会话；
 *  'unsupported' = 环境无 Web Locks（旧浏览器）⇒ 按恢复处理（终态，不再探活）。 */
export type TabOwnership = 'unknown' | 'owner' | 'duplicate' | 'unsupported'

/** 所有权通道的最小面（环境无 `BroadcastChannel` 时为 null）。 */
interface OwnershipChannel {
    postMessage(data: unknown): void

    close(): void

    onmessage: ((event: { data: unknown }) => void) | null
}

/** 通道消息（RC-4 ③）：`claim` = 认领 / `released` = 原页签离开、所有权让渡。 */
export interface OwnershipMessage {
    kind: 'claim' | 'released'
    sessionId: string
    pageId: string
    /**
     * 身份指纹（`tenantId` + `userId`）。带身份时**必填**且必须与接收方身份一致 ——
     * 不同租户/用户不得互相接管会话；无身份（未接目录）时缺省，保持旧单用户口径。
     */
    tenantId?: string | number
    userId?: string | number
    /**
     * **返回意向**标记 —— 来自"慢重载回来的原页签"的 `claim`。
     *
     * <p>它在探活时被判为 duplicate（会话已被空白副本接手），但又确实带着有效的
     * `pagehide` 返回意向 ⇒ 当前持有者应当**静默让回**（否则 1500ms 宽限一过，原页签回来就
     * 只能降级坐等，会话永远归副本）。接收方只在"本页签正是接管方、且仍然空白"时才动作。
     */
    returning?: boolean
}

/** 本页签持有的会话锁与自有会话 id（模块级：文档级资源，不进响应式状态）。 */
let heldLock: { name: string; release: () => void } | null = null
let ownedSessionId: string | null = null

function releasePreviousSessionLock(
    previousLock: { name: string; release: () => void },
    previous: string,
    identity: AiIdentity | null
): void {
    postOwnership('released', previous, identity)
    try {
        previousLock.release()
    } catch (error) {
        logCaughtError(error, 'ai:take-over:release-previous')
    }
}

function persistTakenOverSession(sessionId: string, previous: string, identity: AiIdentity | null): void {
    if (identity === null) {
        // 无身份 = 没有键形：保持未初始化，不写裸键、也不迁移旧键。
        return
    }
    const sessionKey = sessionIdStorageKey(identity)
    const mirrorKey = mirrorStorageKey(previous, identity)
    try {
        sessionStorage.setItem(sessionKey, sessionId)
        sessionStorage.removeItem(mirrorKey)
    } catch (error) {
        logCaughtError(error, 'ai:take-over:persist')
    }
}

let ownershipChannel: OwnershipChannel | null = null
let ownershipLifecycleBound = false
/** 本页签曾在 pagehide 里"离开"过（bfcache 冻结 / 卸载）——`pageshow` 只在此时重认领。 */
let ownershipHidden = false
/** 待接手的让渡（`released` 之后的宽限计时器）；`claim` 到达即撤销。 */
let pendingTakeover: { sessionId: string; timer: ReturnType<typeof setTimeout> } | null = null
/** 生命周期监听只绑一次，回调里的 store 面由最近一次 `ensureTabOwnership` 的实例提供。 */
let tabStore: TabOwnershipSink | null = null

/** 生命周期回调需要的 store 最小面（避免闭包捕获某一个 pinia 实例）。 */
interface TabOwnershipSink {
    revalidateTabOwnership(): Promise<void>

    /** 该 store 当前**会话**归属的身份（生命周期广播按它发，不现读全局身份）。 */
    sessionIdentity: AiIdentity | null
}

function sleep(ms: number): Promise<void> {
    return new Promise((resolve) => setTimeout(resolve, ms))
}

function readPageId(): string {
    try {
        return sessionStorage.getItem(PAGE_ID_KEY) ?? ''
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1258')
        return ''
    }
}

/** 本页签 pageId（RC-4 ①）：缺失即生成落盘；复制页签继承原值，判为复制品时由调用方轮换。 */
function ensurePageId(): string {
    const stored = readPageId()
    return stored !== '' ? stored : rotatePageId()
}

function rotatePageId(): string {
    const created = createPageIdToken()
    try {
        sessionStorage.setItem(PAGE_ID_KEY, created)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1273')
        // 隐私模式/配额：落不了盘不影响本页签内存里的身份
    }
    return created
}

function channelCtor(): (new (name: string) => OwnershipChannel) | null {
    const ctor = (globalThis as { BroadcastChannel?: new (name: string) => OwnershipChannel }).BroadcastChannel
    return typeof ctor === 'function' ? ctor : null
}

/** 关掉旧通道再开新的（RC-4 ③）：同一文档只留一条所有权通道，重复初始化不叠加监听。 */
function openOwnershipChannel(onMessage: (message: OwnershipMessage) => void): void {
    closeOwnershipChannel()
    const ctor = channelCtor()
    if (!ctor) {
        return
    }
    try {
        const channel = new ctor(OWNERSHIP_CHANNEL_NAME)
        channel.onmessage = (event) => {
            const data = event.data as Partial<OwnershipMessage> | null
            if (!data || (data.kind !== 'claim' && data.kind !== 'released') || typeof data.sessionId !== 'string') {
                return
            }
            onMessage({
                kind: data.kind,
                sessionId: data.sessionId,
                pageId: typeof data.pageId === 'string' ? data.pageId : '',
                ...(typeof data.tenantId === 'number' ? {tenantId: data.tenantId} : {}),
                ...(typeof data.userId === 'number' ? {userId: data.userId} : {}),
                // F1：返回意向必须随消息透传（被丢弃就等于"慢重载只能坐等被抢"）
                ...(data.returning === true ? {returning: true} : {})
            })
        }
        ownershipChannel = channel
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1309')
        ownershipChannel = null
    }
}

function closeOwnershipChannel(): void {
    try {
        ownershipChannel?.close()
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1317')
        // 关不掉只影响本页签的广播能力，不影响所有权判定
    }
    ownershipChannel = null
}

/**
 * 所有权消息的身份判据（Task 4）：双方身份必须**完全一致**（含"双方都无身份"的旧单用户口径）。
 * 不同租户/用户之间既不认领也不让渡 —— 收到异身份消息一律忽略，避免跨身份接管。
 */
function isOwnershipIdentityMatch(message: OwnershipMessage, identity: AiIdentity | null): boolean {
    const hasMessageIdentity = message.tenantId !== undefined && message.userId !== undefined
    if (identity === null) {
        return !hasMessageIdentity
    }
    return hasMessageIdentity
        && String(message.tenantId) === String(identity.tenantId)
        && String(message.userId) === String(identity.userId)
}

/**
 * 广播一条所有权消息。
 *
 * <p>身份**由调用方在所有权动作入口捕获**后传入 —— 广播描述的是"这个**会话**归谁"，
 * 不是"广播这一刻界面选中的是谁"。若在回调里现读 `currentAiIdentity()`，探活/退避期间发生的
 * 身份切换会把旧会话的 claim 贴上**新**身份指纹（接管方据此拒绝接手，旧会话变成谁都接不了的孤儿）。
 */
function postOwnership(
    kind: OwnershipMessage['kind'],
    sessionId: string,
    identity: AiIdentity | null,
    options: { returning?: boolean } = {}
): void {
    // 身份指纹随消息发出（接管方据此拒绝跨租户/跨用户接手）；无身份时省略字段，保持旧单用户口径。
    const message: OwnershipMessage = {
        kind,
        sessionId,
        pageId: readPageId(),
        ...(identity ? {tenantId: identity.tenantId, userId: identity.userId} : {}),
        // F1：返回意向（只由"带有效返回意向、却被判 duplicate 的原页签"发出）
        ...((typeof options.returning === 'boolean' && options.returning) ? {returning: true} : {})
    }
    try {
        ownershipChannel?.postMessage(message)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1361')
        // 广播失败只影响让渡，不影响本页签继续用当前会话
    }
}

/** Web Locks 面（RC-4 ②）：环境不支持时为 null ⇒ 判 'unknown' 走恢复兜底。 */
function lockManager(): LockManager | null {
    try {
        const locks = typeof navigator === 'undefined' ? undefined : navigator.locks
        return locks && typeof locks.request === 'function' ? locks : null
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1371')
        return null
    }
}

/**
 * 会话锁探活（RC-4 ②）：'granted' = 锁到手（本页签是原页签，持锁至文档销毁）；
 * 回调收到 `null` = 'occupied'（别的页签持着该会话 ⇒ 本页签是复制品）；无锁能力 = 'unsupported'。
 * 调用入口已先判锁能力（`ensureTabOwnership`），这里的 'unsupported' 只服务认领/让渡两个补路。
 *
 * <p>API 失败（`request` 同步抛错 / promise reject）一律判 'unsupported'，**绝不**判 'occupied'：
 * 前者只说明"无法确认"，后者是"另一文档确持锁"的正面证据。判定下游连着不可恢复的整份清空
 * （{@link clearDuplicatedTabStorage}），把"问不到"当"确认复制"会误删现场。
 *
 * <p>锁名按**传入的身份**算（缺省 = 当前身份）。会话属于哪个身份就探哪把锁 ——
 * 探活期间身份被切走/全局身份漂移时，不能改探（或认领）新身份名下的同名会话锁。
 */
async function probeSessionLock(
    sessionId: string,
    identity: AiIdentity | null = currentAiIdentity()
): Promise<'granted' | 'occupied' | 'unsupported'> {
    const locks = lockManager()
    if (!locks) {
        return 'unsupported'
    }
    if (identity === null) {
        // 无身份 = 没有可探活的锁名：不猜、不代入别人的锁，按"无法确认"处理。
        return 'unsupported'
    }
    const name = sessionLockName(sessionId, identity)
    if (heldLock?.name === name) {
        // 同一文档重复探活：锁已在手（自持锁的 ifAvailable 请求会被判"不可用"）
        return 'granted'
    }
    return await new Promise<'granted' | 'occupied' | 'unsupported'>((resolve) => {
        let settled = false
        const settle = (verdict: 'granted' | 'occupied' | 'unsupported'): void => {
            if (!settled) {
                settled = true
                resolve(verdict)
            }
        }
        try {
            void locks.request(name, {ifAvailable: true}, (lock) => {
                if (!lock) {
                    settle('occupied')
                    return undefined
                }
                ownedSessionId = sessionId
                settle('granted')
                // 常挂 promise = 持锁到文档销毁（释放由浏览器负责；让渡/离开时显式释放）
                return new Promise<void>((release) => {
                    heldLock = {name, release}
                })
            }).catch((error) => {
                logCaughtError(error, 'ai:session-lock:request')
                settle('unsupported')
            })
        } catch (error) {
            logCaughtError(error, 'stores/ai.ts:1422')
            settle('unsupported')
        }
    })
}

/** 释放本页签持有的会话锁（让渡 / 离开页面时用；文档销毁时浏览器自会释放）。 */
function releaseSessionLock(): void {
    const held = heldLock
    heldLock = null
    ownedSessionId = null
    try {
        held?.release()
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1435')
        // 释放失败只影响让渡时序
    }
}

/**
 * 只释放「本页签文档持有、且确实属于 `sessionId` 这把锁」的会话锁 —— 换会话 id 前用。
 *
 * <p>换 id 不释放旧锁会让 `heldLock` 被随后的新锁覆盖：旧锁的 `release` 句柄丢失，锁一直占着
 * 到文档销毁（别的页签在此期间探活会被误判"原页签还活着"）。反向约束同样重要：**不碰别人的锁**
 * —— 账本不一致时只清归属、不做释放（宁可少释放，也不误放别人的）。
 *
 * <p>两种环境：**supported**（有 Web Locks）按上面的账本释放；**unsupported**（旧浏览器 /
 * jsdom，`ownedSessionId` 恒为 null）两者都是空操作 —— 没有锁可泄漏，也不需要额外分支。
 */
function releaseOwnLock(
    sessionId: string,
    identity: AiIdentity | null = currentAiIdentity()
): void {
    if (ownedSessionId !== sessionId) {
        return
    }
    // 锁名按操作入口捕获的身份算 —— 全局身份漂移时不能拿"新身份名下"的锁名去比，
    // 否则会误判成"不是我持有的那把"，跳过释放、让旧锁一直占到文档销毁。
    if (identity === null) {
        // 无身份时算不出"这把锁"：宁可只清归属账本，也不误放别人的锁。
        ownedSessionId = null
        return
    }
    const name = sessionLockName(sessionId, identity)
    if (heldLock !== null && heldLock.name !== name) {
        ownedSessionId = null
        return
    }
    releaseSessionLock()
}

/** 撤销待接手的让渡（`claim` 到达 / 重新判定角色 / 换会话时）。 */
function cancelPendingTakeover(): void {
    if (pendingTakeover === null) {
        return
    }
    clearTimeout(pendingTakeover.timer)
    pendingTakeover = null
}

/** 记下"本页签刚从 pagehide 离开"的意向（刷新/慢重载回来后据此认出自己不是复制品）。 */
function rememberReturnIntent(
    sessionId: string,
    identity: AiIdentity | null = currentAiIdentity()
): void {
    try {
        sessionStorage.setItem(
            RETURN_INTENT_KEY,
            JSON.stringify({
                sessionId,
                pageId: readPageId(),
                at: Date.now(),
                ...(identity ? {fingerprint: identityFingerprint(identity)} : {})
            })
        )
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1490')
        // 隐私模式/配额：写不进去只是少一条降级保护，不影响所有权判定
    }
}

/**
 * 读取并**消费**返回意向：一次性（读到即删），且必须同会话 + 同 pageId + 未过期。
 * 任何不自洽的意向都当不存在 —— 复制页签继承了旧意向时，最多退化成"不清屏"的无害降级。
 */
function canTakeReturnIntent(sessionId: string): boolean {
    let raw: string | null = null
    try {
        raw = sessionStorage.getItem(RETURN_INTENT_KEY)
        if (raw !== null) {
            sessionStorage.removeItem(RETURN_INTENT_KEY)
        }
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1506')
        return false
    }
    if (raw === null) {
        return false
    }
    try {
        const value = JSON.parse(raw) as { sessionId?: unknown; pageId?: unknown; at?: unknown; fingerprint?: unknown }
        const identity = currentAiIdentity()
        const fingerprintMatches = identity
            ? value.fingerprint === identityFingerprint(identity)
            : value.fingerprint === undefined
        return value.sessionId === sessionId
            && value.pageId === readPageId()
            && fingerprintMatches
            && typeof value.at === 'number'
            && Date.now() - value.at <= RETURN_INTENT_TTL_MS
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1523')
        return false
    }
}

/**
 * 复制来源会话：被判为复制页签时记下"从哪个会话复制来的"，作为让渡**接手资格**。
 *
 * <p>为什么不能只看角色：复制页签判完就向后端取自己的号并认领锁 ⇒ 角色立刻是 'owner'，
 * 而 `onOwnershipMessage` 只认 'duplicate' 的页签接手 `released`
 * —— "原页签关闭 ⇒ 空白副本接手原会话"整条路径因此**永远不可达**（关掉原页签后另一个页签
 * 只剩一个空会话）。资格只对**这一段记录**生效（别的会话的 `released` 一律不接手，防劫持），
 * 并在用户主动新建对话 / 切换身份时作废（那时页签已有自己的会话意图，再换会话就是串会话）。
 *
 * <p>`takenOver`（F1）：资格用掉之后**不删记录**，改标记"本页签是接管来的" —— 慢重载回来的
 * 原页签带有效返回意向广播 `claim.returning` 时，只有这个标记能证明"该让回"。
 */
let handoffOrigin: { sessionId: string; fingerprint: string; takenOver: boolean } | null = null

function rememberHandoffOrigin(sessionId: string, identity: AiIdentity | null): void {
    handoffOrigin = {
        sessionId,
        fingerprint: identity ? identityFingerprint(identity) : '',
        takenOver: false
    }
}

function markHandoffTakenOver(sessionId: string, identity: AiIdentity | null): void {
    if (handoffOrigin === null || handoffOrigin.sessionId !== sessionId) {
        return
    }
    handoffOrigin = {
        ...handoffOrigin,
        fingerprint: identity ? identityFingerprint(identity) : handoffOrigin.fingerprint,
        takenOver: true
    }
}

function clearHandoffOrigin(): void {
    handoffOrigin = null
}

/** 接手**资格**（尚未用过）：仍是复制来源那一段、且身份一致。 */
function isHandoffOriginMatch(sessionId: string, identity: AiIdentity | null): boolean {
    if (handoffOrigin === null || handoffOrigin.sessionId !== sessionId || handoffOrigin.takenOver) {
        return false
    }
    return handoffOrigin.fingerprint === (identity ? identityFingerprint(identity) : '')
}

/** F1 回让资格：本页签**确实是从这条会话接管来的**（资格已用掉），且身份一致。 */
function isTookOverOriginMatch(sessionId: string, identity: AiIdentity | null): boolean {
    if (handoffOrigin === null || handoffOrigin.sessionId !== sessionId || !handoffOrigin.takenOver) {
        return false
    }
    return handoffOrigin.fingerprint === (identity ? identityFingerprint(identity) : '')
}

/**
 * 本页签"带着有效返回意向、但会话已被接收手"的待收回记录（F1）。
 *
 * <p>慢重载的原页签回来时探活必然 occupied（会话归副本）⇒ 只能降级 duplicate。它把返回意向
 * 随 `claim` 广播出去；接管方空白时静默让回（先放锁再广播 `released`）。本页签收到"自己这条
 * 会话的 released"时据此重新探活认领 —— 不靠宽限、不靠重试，只靠这两条可观测消息。
 */
let returnIntentPending: { sessionId: string; fingerprint: string } | null = null

function clearReturnIntentPending(): void {
    returnIntentPending = null
}

/**
 * 三层握手的判定入口（RC-4）：锁被占**限次重试**（`LOCK_PROBE_ATTEMPTS` × `LOCK_PROBE_RETRY_MS`）
 * —— 刷新场景里旧文档的锁可能尚未随文档销毁释放，早判会把刷新误判成复制品。
 *
 * <p>`duplicate` 只能由**每一次探活都真实收到 `null` 回调**得出；探活 API 失败（'unsupported'）
 * 按无 Web Locks 保守处理，返回终态 'unsupported'（不换身份、不清空、不重试）。
 */
async function resolveTabOwnership(
    sessionId: string,
    identity: AiIdentity | null = currentAiIdentity()
): Promise<TabOwnership> {
    for (let attempt = 1; attempt <= LOCK_PROBE_ATTEMPTS; attempt += 1) {
        const verdict = await probeSessionLock(sessionId, identity)
        if (verdict === 'unsupported') {
            return 'unsupported'
        }
        if (verdict === 'granted') {
            return 'owner'
        }
        if (attempt < LOCK_PROBE_ATTEMPTS) {
            await sleep(LOCK_PROBE_RETRY_MS)
        }
    }
    return 'duplicate'
}

/**
 * 页签生命周期（RC-4 ③）：`pagehide` 广播**让渡意向**，`pageshow` 重新探活。只绑一次。
 *
 * <p>`pagehide` 不再同步释放锁 —— 刷新场景里新的文档要能立刻重新拿到同一把锁（浏览器在文档
 * 销毁时才释放）。宽限到期仍未销毁的文档自己做一次清理，避免长期占着"已让渡"的锁。
 *
 * <p>`pagehide.persisted === true`（进 bfcache）连意向都不发：文档还活着，锁与会话都在，
 * 广播只会让空白副本接手一个还会回来的页签。
 */
function bindOwnershipLifecycle(): void {
    if (ownershipLifecycleBound) {
        return
    }
    ownershipLifecycleBound = true
    window.addEventListener('pagehide', (event) => {
        if (ownedSessionId === null) {
            return
        }
        ownershipHidden = true
        if (typeof (event as PageTransitionEvent).persisted === 'boolean' && (event as PageTransitionEvent).persisted) {
            return
        }
        const sid = ownedSessionId
        // 让渡/返回意向的身份 = **该会话**的身份（捕获于认领时），不是现读的全局身份。
        const identity = tabStore?.sessionIdentity ?? currentAiIdentity()
        postOwnership('released', sid, identity)
        rememberReturnIntent(sid, identity)
        // 卸载路径上这个计时器不会跑（文档先销毁，锁由浏览器释放）；跑得到说明文档还活着 ⇒ 释放不占着
        setTimeout(() => {
            if (ownedSessionId === sid) {
                releaseSessionLock()
            }
        }, OWNERSHIP_RELEASE_GRACE_MS)
    })
    window.addEventListener('pageshow', () => {
        if (!ownershipHidden) {
            return
        }
        ownershipHidden = false
        void tabStore?.revalidateTabOwnership()
    })
}

/** 清掉本页签全部镜像引用（键前缀口径，不依赖当前 sessionId）。 */
function clearMirrorRefs(): void {
    try {
        const doomed: string[] = []
        for (let i = 0; i < sessionStorage.length; i += 1) {
            const key = sessionStorage.key(i)
            if (key && key.startsWith(MIRROR_PREFIX)) {
                doomed.push(key)
            }
        }
        doomed.forEach((key) => sessionStorage.removeItem(key))
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1674')
        // 隐私模式/配额：清不掉不影响"本页签用新 id"的口径
    }
}

/**
 * 复制页签（用户批准口径）：对本页签**从原页签继承**来的整份 sessionStorage 执行**一次** `clear()`。
 *
 * <p>只在这一条路径上允许整份清空 —— 调用点必须已经由 {@link resolveTabOwnership} 用 Web Locks
 * **证实**"该会话锁被另一个文档持有"（每一次 `ifAvailable` 探活都真实收到 `null` 回调；
 * 探活 API 失败只算 'unsupported'，不构成复制的证据），且不是带着返回意向回来的原页签。清空发生在
 * `adoptFreshSession()` / `rotatePageId()` **之前**：先抹掉继承现场（会话镜像、未提交表单草稿、
 * 业务页签键），再写回全新的 sessionId 与 pageId；顺序反了会把刚建的新身份一起抹掉。
 *
 * <p>边界：**只清本页签**（sessionStorage 按页签隔离），`localStorage` 一个字不碰；原页签的锁、
 * 广播与服务端会话都不受影响。`clear()` 不可用（隐私模式/被禁用）时退回镜像前缀清理 ——
 * 宁可残留，也不抛错打断"本页签用新 id"。
 */
function clearDuplicatedTabStorage(identity: AiIdentity | null): void {
    try {
        sessionStorage.clear()
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1695')
        clearMirrorRefs()
    }
    // 清空的是"从原页签继承来的现场"，**不包括**本页签当前选择的身份。
    // 身份的内存缓存是权威，这里必须立即回写 storage —— 否则该页签此后所有 AI 请求漏身份头，
    // 镜像/草稿/锁也因没有身份键形而无法建立（不再有无身份裸键兜底）。
    if (identity !== null) {
        writeAiIdentity(identity)
    }
}

/**
 * 取页签会话 id（只读，不生成）。
 *
 * <p>**选定身份后**只读该身份的会话键，缺失即返回 ''（等 `ensureSession()` 向后端发号）。
 * 前端不存在任何"本地造会话号"的分支 —— 无身份时也返回 ''；「空 id 不发请求」是引导门的第一条。
 *
 * RC-4：**不用**导航类型判"新页签 / 复制页签"（复制页签会继承 `sessionStorage`，且导航类型为
 * `back_forward`）—— 存量 id 一律先按**恢复**取用，是否复制品由 {@link resolveTabOwnership} 在面板挂载后用
 * Web Locks 判定，判为复制品再就地换新 id（见 store 的 `ensureTabOwnership`）。
 */
function initSessionId(): string {
    const identity = currentAiIdentity()
    if (!identity) {
        // 未选身份就没有"本页签会话"可恢复；等目录落定后由 `ensureSession()` 向后端发号。
        sweepExpiredBrowserArtifacts('', null)
        return ''
    }
    const sessionId = storedSessionPointer(identity)
    // STO-05：store 首次建立（面板挂载前的启动点）做一次有界过期清理。
    sweepExpiredBrowserArtifacts(sessionId, identity)
    return sessionId
}

/** 该身份当前保存的会话指针（切换身份时保留；空 = 没有可恢复会话）。 */
function storedSessionPointer(identity: AiIdentity): string {
    try {
        return normalizeSessionId(sessionStorage.getItem(sessionIdStorageKey(identity)) ?? '')
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1729')
        return ''
    }
}

/** 页签初始会话：从 sessionStorage 恢复出的号带"归属未证明"标记；新发号/任务绑定后清除。 */
function initialSessionBoot(): { sessionId: string; sessionRestoredFromStorage: boolean } {
    const sessionId = initSessionId()
    return { sessionId, sessionRestoredFromStorage: sessionId !== '' }
}

/** 任务会话映射键：按身份指纹 + taskId 隔离（值同时写入页签 sessionStorage，刷新可恢复）。 */
function taskSessionKey(identity: AiIdentity | null, taskId: string): string {
    const fingerprint = identity === null ? '' : identityFingerprint(identity)
    return `${fingerprint}\u0000${taskId}`
}

/** 任务会话映射的页签存储键：按身份指纹分桶，值形如 `{ "<taskId>": "<sessionId>" }`。 */
const TASK_SESSION_STORAGE_PREFIX = 'ai-task-sessions:'

function taskSessionStorageKey(identity: AiIdentity | null): string | null {
    return identity === null ? null : `${TASK_SESSION_STORAGE_PREFIX}${identityFingerprint(identity)}`
}

/** 读取某身份在本页签持久化的任务映射；数组/结构损坏/无效条目/重复会话在此拒绝并删除坏存储。 */
function readPersistedTaskSessions(identity: AiIdentity | null): Record<string, string> {
    const storageKey = taskSessionStorageKey(identity)
    if (identity === null || storageKey === null) {
        return {}
    }
    let raw: string | null
    try {
        raw = sessionStorage.getItem(storageKey)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:task-session:read')
        return {}
    }
    if (raw === null || raw === '') {
        return {}
    }
    let parsed: unknown
    try {
        parsed = JSON.parse(raw)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:task-session:parse')
        clearPersistedTaskSessions(identity)
        return {}
    }
    if (!isObjectLike(parsed) || Array.isArray(parsed)) {
        clearPersistedTaskSessions(identity)
        return {}
    }
    const fingerprint = identityFingerprint(identity)
    const sessions: Record<string, string> = {}
    const entries: Record<string, string> = {}
    const usedSessions = new Set<string>()
    for (const [rawTaskId, rawSessionId] of Object.entries(parsed as Record<string, unknown>)) {
        const taskId = toTaskIdText(rawTaskId)
        const sessionId = normalizeSessionId(rawSessionId)
        if (taskId === null || sessionId === '' || usedSessions.has(sessionId)) {
            continue
        }
        usedSessions.add(sessionId)
        entries[taskId] = sessionId
        sessions[`${fingerprint}\u0000${taskId}`] = sessionId
    }
    // 无效/重复条目已丢弃：带坏条目的旧值必须从 sessionStorage 删除（只保留净化后的有效映射）。
    const cleaned = JSON.stringify(entries)
    if (cleaned !== raw) {
        try {
            if (isEmpty(entries)) {
                sessionStorage.removeItem(storageKey)
            } else {
                sessionStorage.setItem(storageKey, cleaned)
            }
        } catch (error) {
            logCaughtError(error, 'stores/ai.ts:task-session:clean')
        }
    }
    return sessions
}

/** 将当前身份的任务映射写回页签存储（同一会话只允许映射一个任务）。 */
function persistTaskSessions(identity: AiIdentity | null, sessions: Record<string, string>): void {
    const storageKey = taskSessionStorageKey(identity)
    if (identity === null || storageKey === null) {
        return
    }
    const prefix = `${identityFingerprint(identity)}\u0000`
    const entries: Record<string, string> = {}
    const usedSessions = new Set<string>()
    for (const [key, value] of Object.entries(sessions)) {
        if (!key.startsWith(prefix)) {
            continue
        }
        const taskId = key.slice(prefix.length)
        const sessionId = normalizeSessionId(value)
        if (taskId === '' || sessionId === '' || usedSessions.has(sessionId)) {
            continue
        }
        usedSessions.add(sessionId)
        entries[taskId] = sessionId
    }
    try {
        if (isEmpty(entries)) {
            sessionStorage.removeItem(storageKey)
        } else {
            sessionStorage.setItem(storageKey, JSON.stringify(entries))
        }
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:task-session:persist')
    }
}

function clearPersistedTaskSessions(identity: AiIdentity | null): void {
    const storageKey = taskSessionStorageKey(identity)
    if (storageKey === null) {
        return
    }
    try {
        sessionStorage.removeItem(storageKey)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:task-session:clear')
    }
}

function isTaskSessionExpiredError(error: AiLoadErrorView | null): boolean {
    return error !== null && (error.status === 410
        || error.code === ErrorCode.SESSION_EXPIRED
        || error.code === ErrorCode.SESSION_PURGED)
}

/** 当前路由的任务号（用于补切前核对“当前路由仍为 B”）。 */
function currentRouteTaskId(): string | null {
    try {
        const current = (router as unknown as {
            currentRoute?: { value?: { query?: Record<string, unknown> } }
        }).currentRoute
        return toTaskIdText(current?.value?.query?.taskId)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:current-route-task')
        return null
    }
}

function persistSessionPointer(sessionId: string, identity: AiIdentity | null): void {
    if (identity === null) {
        return
    }
    try {
        sessionStorage.setItem(sessionIdStorageKey(identity), sessionId)
    } catch (error) {
        logCaughtError(error, 'ai:task-session:persist-pointer')
    }
}

/** AI 栏展开态（同源布局偏好：用户收起后刷新及其他页签仍保持收起）。 */
export const EXPANDED_KEY = 'ai-panel-expanded'

function canInitExpanded(): boolean {
    try {
        return localStorage.getItem(EXPANDED_KEY) !== '0'
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1740')
        return true
    }
}

function persistExpanded(expanded: boolean): void {
    try {
        localStorage.setItem(EXPANDED_KEY, expanded ? '1' : '0')
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1748')
        // 隐私模式忽略：展开态只是展示偏好
    }
}

/** 镜像 runSeq 归一：只保留非空 runId 键与合法十进制序号字符串。 */
function normalizedMirrorRunSeq(value: unknown): Record<string, string> | null {
    if (!isObjectLike(value) || Array.isArray(value)) {
        return null
    }
    const normalized: Record<string, string> = {}
    for (const [runId, seq] of Object.entries(value as Record<string, unknown>)) {
        const identity = seqIdentityOf(seq)
        if (trim(runId) !== '' && identity !== null) {
            normalized[runId] = identity
        }
    }
    return normalized
}

function readMirror(sessionId: string): AiSessionMirror | null {
    const identity = currentAiIdentity()
    if (identity === null) {
        // 无身份 = 没有镜像键：保持未初始化（不读裸键、不迁移旧键）。
        return null
    }
    const key = mirrorStorageKey(sessionId, identity)
    try {
        const raw = sessionStorage.getItem(key) ?? ''
        if (isEmpty(raw)) {
            return null
        }
        const parsed = JSON.parse(raw) as AiSessionMirror
        if (!isObjectLike(parsed)) {
            return parsed
        }
        const runSeq = normalizedMirrorRunSeq((parsed as {runSeq?: unknown}).runSeq)
        if (runSeq === null) {
            delete (parsed as {runSeq?: unknown}).runSeq
        } else {
            parsed.runSeq = runSeq
        }
        return parsed
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:1760', {dedupe: true})
        return null
    }
}

/**
 * 镜像形状闸：只接受当前协议（`v === MIRROR_VERSION` 且每条消息都有 `parts` 段序列）。
 *
 * <p>版本不符或缺少 `parts` 的镜像一律丢弃，可由服务端 `history` 重建。
 */
function isCurrentMirror(mirror: AiSessionMirror): boolean {
    return mirror.v === MIRROR_VERSION
        && Array.isArray(mirror.messages)
        && mirror.messages.every((message) => Array.isArray(message?.parts))
}

interface ComposerDraftOwnerState {
    sessionId: string
    sessionIdentity: AiIdentity | null
    composerDraft: string
    composerDraftOwnerKey: string | null
    composerDraftHydrated: boolean
    composerDraftMirrorRead: boolean
    composerDraftDirty: boolean
}

function composerIdentityKey(identity: AiIdentity | null): string {
    return identity === null ? '' : identityFingerprint(identity)
}

function composerDraftOwnerKeyOf(state: Pick<ComposerDraftOwnerState, 'sessionId' | 'sessionIdentity'>): string {
    return `${state.sessionId}\0${composerIdentityKey(state.sessionIdentity)}`
}

function ensureComposerDraftOwner(state: ComposerDraftOwnerState): void {
    const ownerKey = composerDraftOwnerKeyOf(state)
    if (state.composerDraftOwnerKey === ownerKey) {
        return
    }
    state.composerDraftOwnerKey = ownerKey
    state.composerDraft = ''
    state.composerDraftHydrated = false
    state.composerDraftMirrorRead = false
    state.composerDraftDirty = false
}

function inheritPendingComposerDraftOnFirstIssue(state: ComposerDraftOwnerState, issuedSessionId: string): void {
    if (!state.composerDraftDirty || state.sessionId !== '') {
        return
    }
    const identityKey = composerIdentityKey(state.sessionIdentity)
    if (state.composerDraftOwnerKey !== `\0${identityKey}`) {
        return
    }
    state.composerDraftOwnerKey = `${issuedSessionId}\0${identityKey}`
    state.composerDraftHydrated = false
    state.composerDraftMirrorRead = false
}

function mirrorMessagesForWrite(mirror: AiSessionMirror): ChatMessage[] {
    return mirror.messages.map((message) => ({
        ...message,
        streaming: false,
        done: true
    }) as ChatMessage)
}

/**
 * 镜像读取侧的 requiresAction 残留收口。
 *
 * <p>只处理 done 的消息：把仍挂 requiresAction 的工具段降级（requiresAction=false；段 status
 * 仍 pending 的一并降为 expired，与空历史的 expired 降级惯例一致）。必须在 writeMirror 回写之前执行，
 * 幂等；返回是否有改动（供调用方决定是否需要回写镜像）。
 *
 * <p>入参契约 = 调用方须已归一 `done`（writeMirror 不落 done 字段）。直接传镜像原始数据
 * （done 为 undefined）会整段跳过，调用点必须先归一。
 */
function canSanitizeMirrorResidues(messages: ChatMessage[]): boolean {
    let changed = false
    for (const message of messages) {
        message.parts.forEach((part, index) => {
            if (part.kind === 'tool' && part.requiresAction) {
                message.parts.splice(index, 1, {
                    ...part,
                    requiresAction: false,
                    status: part.status === 'pending' ? 'expired' : part.status
                })
                changed = true
            }
        })
    }
    return changed
}

/** 批2 前置 + 批3③a D5③：轮次收尾（done / error 帧）时，消息上仍在等动作的工具段收口——
 * pending 段落 `expired`；非 pending 段（含 unknown 违例段）保持原终态、只收 requiresAction。 */
function expireResidueToolParts(message: ChatMessage): void {
    message.parts.forEach((part, index) => {
        if (part.kind === 'tool' && part.requiresAction) {
            // 批3③a D5③：与 :233 对齐 —— 非 pending 的残留段（含 unknown 违例段）保持原终态，
            // 只收 requiresAction；不得把 unknown 翻成 expired。
            message.parts.splice(index, 1, {
                ...part,
                requiresAction: false,
                status: part.status === 'pending' ? 'expired' : part.status
            })
        }
    })
}

/**
 * 需要"整帧处理完后全量重算派生投影"的帧类型（§6.1 性能注）。
 *
 * 收录口径：可能改动**段结构**或**段状态**的帧（工具类帧、段边界帧、轮终态帧）。
 * `delta` / `reasoning` 是每 token 一帧的高频路径 —— 它们在 case 内与段文本**锁步**维护
 * `content` / `reasoning`，不触发全量重算（否则每 token 替换 `toolRuns` 数组 ⇒ 工具卡重渲染）。
 */
const DERIVE_FRAME_TYPES: ReadonlySet<string> = new Set([
    'message_start',
    'message_end',
    'tool_start',
    'tool_result',
    'confirm_request',
    'confirm_decision',
    'frontend_tool_request',
    'frontend_tool_result',
    'suspended',
    'done',
    'error'
])

/**
 * 批 D · D3（问题 6）：**发起作业类工具 → 页面能力名**。
 *
 * 工具成功后作业在后端已经跑起来了，但向导页的作业面板没有任何人告诉它"该跟哪个作业"
 * —— 用户切过去看到的是一张空面板。映射到页面自己注册的能力（页面侧 = 既有 `resumeJobs()`），
 * AI 侧只给"任务号 + 作业号"，不 import 任何视图。
 */
const START_JOB_SYNC: Readonly<Record<string, string>> = {
    start_export: 'export.syncJob',
    start_precheck: 'import.syncJob'
}

/**
 * 页面同步 handler 的**失败**结局（失败回执必须可见，不得静默）。
 *
 * 页面 handler 的约定形态：成功回说明字符串；失败回结构化 `{ ok: false, reason }`。
 * 本函数只认严格 `ok === false`：字符串、缺省与其它畸形形态均不产生失败回执（按“无失败”处理）。
 * 通用执行器 `interpretHandlerOutcome` 对畸形形态落 `unknown`，两者不是同一口径，不得互相套用。
 *
 * @returns `{ reason }`（`reason === null` = 页面没给原因）；`null` = 成功
 */
function startJobSyncFailure(outcome: unknown): { reason: string | null } | null {
    if (!isObjectLike(outcome) || !('ok' in (outcome as object))) {
        return null
    }
    const structured = outcome as { ok: unknown; reason?: unknown }
    if (structured.ok !== false) {
        return null
    }
    return {
        reason: typeof structured.reason === 'string' && structured.reason !== '' ? structured.reason : null
    }
}

/**
 * 同一助手消息内 `frontend_tool_request` 的**串行队列**。
 *
 * 键 = 助手消息 id（一轮一条助手消息），值 = 该消息已排队动作的**队尾** promise。
 */
const frontendToolChains = new Map<string, Promise<void>>()

/**
 * 把一次前端工具执行排到该消息队尾（严格串行）。
 *
 * <h2>为什么必须串行</h2>
 * 一帧 `frontend_tool_request` 只有一条工具，但同一轮里模型可以连续下发多条
 * （如连续的 `navigate_to` / 页面动作）。若每条都 `void runFrontendTool(...)`
 * 并发开跑：后一条会在前一条改变界面**之前**读现场（目标页还没挂载 / 任务还没绑定），
 * 于是模型拿到"页面不支持该动作"这种**假失败**，并据此放弃一条本来可行的工作区操作。
 *
 * <h2>边界</h2>
 * - 串行范围只到"回灌 POST 发出"（`runFrontendTool` 的返回点），不再往后拖整轮收尾；
 * - 队尾一次失败不阻塞后续（`runFrontendTool` 自带结局收敛；这里再兜一层 catch，
 *   保证队列不会因为一次异常永久卡死）；
 * - **不跨消息**：不同助手消息属于不同轮次，串起来只会让两条并行回复互相拖住。
 * - 等人类工具（生成式表单 / 上传交接 / 表格写预览）**不排队**：它们在帧分支里就建卡返回，
 *   等的是人而不是执行器，排进队列会把后续动作一起挂住。
 * - **入队即捕获轮次现场**（B2）：排队期间被停止 / 换会话 / 换轮后，轮到它时不执行任何动作
 *   （不写段、不动浏览器、不回灌）—— 停止必须对**排队中**的动作也立即生效，而不是等它们在
 *   旧纪元里跑完。
 */
function enqueueFrontendTool(
    messageId: string,
    stillCurrent: () => boolean,
    // 执行体可带返回值（`canRunFrontendToolAttempt` 回"回灌是否受理"）：队列本身只关心"排到即执行"，
    // 返回值由执行体自己的收尾（`onSettled` / `.then`）消费。
    run: () => Promise<unknown>,
    onSettled?: () => void
): void {
    const previous = frontendToolChains.get(messageId) ?? Promise.resolve()
    const settled = previous
        .then(async () => {
            if (stillCurrent()) {
                await run()
            }
        })
        .catch((error: unknown) => {
            logCaughtError(error, 'ai:frontend-tool-chain')
        })
        .finally(() => {
            // 入队占位（执行中 toolCallId 去重）必须在**结算**时释放 ——
            // 包括"轮到它时已被 stillCurrent 判掉"的分支（否则占位永久泄漏，后续同名调用全被挡）。
            onSettled?.()
        })
    frontendToolChains.set(messageId, settled)
    void settled.then(() => {
        if (frontendToolChains.get(messageId) === settled) {
            frontendToolChains.delete(messageId)
        }
    })
}

/**
 * 换轮 / 换会话时丢弃排队链表（B2）。
 *
 * <p>只清 map 是不够的：已排队的 promise 已经挂在前一条的 then 上，清掉 map 不会让它们停下 ——
 * 真正的"停"由每条队列项自带的轮次现场判据（`enqueueFrontendTool` 的 `stillCurrent`）执行。
 * 这里清 map 的作用是**不把新会话的新动作排到旧链尾**（否则新动作要等一条可能永远不返回的
 * 旧执行器），并让旧链的引用随会话一起被回收。
 */
function clearFrontendToolChains(): void {
    frontendToolChains.clear()
}

/** 同一页签内同一 toolCallId 的执行/回灌单飞占位。 */
const frontendToolsInFlight = new Set<string>()
/** start_export 成功后的 `export_started` 导航去重（同一工具调用只导航一次）。 */
const exportStartedNavigated = new Set<string>()
const completedSnapshotRestores = new Map<string, string>()

const EXECUTOR_CRASH_TEXT = '前端工具执行异常，本次未完成。请提示用户手动重试'
const UNCERTAIN_RECOVERY_TEXT = '恢复时无法确认此前是否已执行；本页签没有再次执行，请人工核对后再继续。'

interface FrontendToolJournalEntry {
    token: string
    sessionId: string
    runId: string
    toolCallId: string
    state: 'claimed' | 'completed'
    updatedAt: number
    result?: string
    outcome?: ToolOutcome
    code?: string
}

const FRONTEND_TOOL_JOURNAL_PREFIX = 'ai-frontend-tool:'
const FRONTEND_TOOL_JOURNAL_TTL_MS = 24 * 60 * 60 * 1000

function frontendToolJournalKey(
    identity: AiIdentity | null,
    sessionId: string,
    runId: string,
    toolCallId: string
): string | null {
    if (identity === null) {
        return null
    }
    return `${FRONTEND_TOOL_JOURNAL_PREFIX}${[identityFingerprint(identity), sessionId, runId, toolCallId]
        .map((part) => encodeURIComponent(part)).join(':')}`
}

function readFrontendToolJournal(
    identity: AiIdentity | null,
    sessionId: string,
    runId: string,
    toolCallId: string
): FrontendToolJournalEntry | null {
    if (sessionId === '') {
        return null
    }
    const key = frontendToolJournalKey(identity, sessionId, runId, toolCallId)
    if (key === null) {
        // 无身份 = 没有这一轮的日志键：保持未初始化（不读裸键、不迁移旧键）。
        return null
    }
    try {
        const raw = localStorage.getItem(key)
        if (raw === null) {
            return null
        }
        const value = JSON.parse(raw) as Partial<FrontendToolJournalEntry>
        if (value.sessionId !== sessionId || value.runId !== runId || value.toolCallId !== toolCallId
            || (value.state !== 'claimed' && value.state !== 'completed') || typeof value.token !== 'string'
            || typeof value.updatedAt !== 'number') {
            return null
        }
        if (value.state === 'completed' && (typeof value.result !== 'string'
            || !['ok', 'failed', 'rejected', 'blocked', 'timeout', 'cancelled', 'unknown', 'skipped']
                .includes(value.outcome ?? ''))) {
            return null
        }
        if (Date.now() - value.updatedAt > FRONTEND_TOOL_JOURNAL_TTL_MS) {
            localStorage.removeItem(key)
            return null
        }
        return value as FrontendToolJournalEntry
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:2017')
        return null
    }
}

function canWriteFrontendToolJournal(entry: FrontendToolJournalEntry, identity: AiIdentity | null): boolean {
    if (entry.sessionId === '') {
        return false
    }
    const key = frontendToolJournalKey(identity, entry.sessionId, entry.runId, entry.toolCallId)
    if (key === null) {
        // 无身份 = 没有可写的日志键：不落盘，也不伪造"已登记执行事实"。
        return false
    }
    try {
        localStorage.setItem(key, JSON.stringify(entry))
        return true
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:2032')
        // 存储不可用时仍由 Web Locks 与页签内占位防重；不得因此伪造执行事实。
        return false
    }
}

function clearFrontendToolJournals(sessionId: string, identity: AiIdentity | null): void {
    if (identity === null) {
        // 无身份 = 没有该会话的日志键形可清；不迁移、不猜别人的键。
        return
    }
    const prefix = `${FRONTEND_TOOL_JOURNAL_PREFIX}${encodeURIComponent(identityFingerprint(identity))}:${encodeURIComponent(sessionId)}:`
    try {
        const keys: string[] = []
        for (let index = 0; index < localStorage.length; index += 1) {
            const key = localStorage.key(index)
            if (key?.startsWith(prefix)) {
                keys.push(key)
            }
        }
        keys.forEach((key) => localStorage.removeItem(key))
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:2049')
        // 会话 id 不复用；清理失败不会污染新会话。
    }
}

/**
 * STO-05：启动期对**业务自有** localStorage 前缀做一次有界过期清理。
 *
 * <p>扫描面只有停止墓碑（{@link STOP_RUN_PREFIX}）与前端工具日志
 * （{@link FRONTEND_TOOL_JOURNAL_PREFIX}）两个前缀；Web Locks 名称、镜像/草稿/身份等
 * 其他前缀一概不碰。只删**已过期且不属于当前会话**的键：当前身份 + 当前会话指针下的
 * 键即使过期也保留（本轮仍在用，读取路径自己会判过期）。键上限与删除上限都固定，
 * 不做无界循环；解析失败/无时间戳的记录不当作过期数据删除。
 *
 * @returns 实际删除的键数（测试与诊断用）
 */
export function sweepExpiredBrowserArtifacts(
    sessionId: string,
    identity: AiIdentity | null
): number {
    const fingerprint = identity === null ? null : identityFingerprint(identity)
    const now = Date.now()
    const doomed: string[] = []
    try {
        const available = Math.min(localStorage.length, BROWSER_ARTIFACT_SWEEP_MAX_KEYS)
        for (let index = 0; index < available && doomed.length < BROWSER_ARTIFACT_SWEEP_MAX_DELETIONS; index += 1) {
            const key = localStorage.key(index)
            if (key === null) {
                continue
            }
            if (isExpiredNonCurrentArtifact(key, fingerprint, sessionId, now)) {
                doomed.push(key)
            }
        }
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:storage-sweep')
        // 扫描失败：不猜未扫描到的键，只清理已确认命中的项。
    }
    let removed = 0
    for (const key of doomed) {
        try {
            localStorage.removeItem(key)
            removed += 1
        } catch (error) {
            // 隐私模式/配额：逐个隔离失败，只累计实际删除成功的键；失败如实记录、可观测。
            logCaughtError(error, 'stores/ai.ts:storage-sweep-remove')
        }
    }
    return removed
}

/** 启动清理的单次键上限（有界；不随存储增长无限扩张）。 */
const BROWSER_ARTIFACT_SWEEP_MAX_KEYS = 200
/** 启动清理的单次删除上限（有界；剩余过期键留给后续启动继续收）。 */
const BROWSER_ARTIFACT_SWEEP_MAX_DELETIONS = 64

/** 该键是否属于"当前身份 + 当前会话"（属当前会话的数据即使过期也不由启动清理删除）。 */
function isCurrentArtifact(parts: string[], fingerprint: string | null, sessionId: string): boolean {
    return fingerprint !== null && head(parts) === fingerprint && nth(parts, 1) === sessionId
}

/** 解析 `前缀 + 冒号分隔的 encodeURIComponent 段`；编码非法 ⇒ null（不猜键形）。 */
function decodedStorageKeyParts(key: string, prefix: string): string[] | null {
    try {
        return key.slice(prefix.length).split(':').map((part) => decodeURIComponent(part))
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:storage-key-parts')
        return null
    }
}

/** 读取记录时间戳并判断是否已过期；无记录/非法 JSON/无数字时间戳一律 false（不误删）。 */
function isExpiredLocalRecord(
    raw: string | null,
    field: 'at' | 'updatedAt',
    ttlMs: number,
    now: number
): boolean {
    if (raw === null) {
        return false
    }
    try {
        const parsed = JSON.parse(raw) as Record<string, unknown>
        const stamp = parsed[field]
        return typeof stamp === 'number' && isFinite(stamp) && now - stamp > ttlMs
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:local-record-expiry')
        return false
    }
}

/** 该键是否为"已过期且非当前会话"的墓碑/日志键。 */
function isExpiredNonCurrentArtifact(
    key: string,
    fingerprint: string | null,
    sessionId: string,
    now: number
): boolean {
    if (key.startsWith(STOP_RUN_PREFIX)) {
        const parts = decodedStorageKeyParts(key, STOP_RUN_PREFIX)
        if (parts === null || parts.length !== 3 || isCurrentArtifact(parts, fingerprint, sessionId)) {
            return false
        }
        return isExpiredLocalRecord(localStorage.getItem(key), 'at', STOP_RUN_TTL_MS, now)
    }
    if (key.startsWith(FRONTEND_TOOL_JOURNAL_PREFIX)) {
        const parts = decodedStorageKeyParts(key, FRONTEND_TOOL_JOURNAL_PREFIX)
        if (parts === null || parts.length !== 4 || isCurrentArtifact(parts, fingerprint, sessionId)) {
            return false
        }
        return isExpiredLocalRecord(localStorage.getItem(key), 'updatedAt', FRONTEND_TOOL_JOURNAL_TTL_MS, now)
    }
    return false
}

interface RecoveryEntries {
    trusted: boolean
    byToolCallId: Map<string, AiRunCurrentEntry>
    advancedDecisions: Set<string>
    context?: AiRunCurrent['context']
}

const recoveryEntriesByRun = new Map<string, RecoveryEntries>()

function rememberRecoveryEntries(runId: string, current: AiRunCurrent): void {
    recoveryEntriesByRun.set(runId, {
        trusted: Array.isArray(current.pendingEntries),
        byToolCallId: new Map((current.pendingEntries ?? []).map((entry) => [entry.toolCallId, entry])),
        advancedDecisions: recoveryEntriesByRun.get(runId)?.advancedDecisions ?? new Set<string>(),
        context: current.context
    })
}

function clearRecoveryEntries(runId?: string): void {
    if (runId === undefined) {
        recoveryEntriesByRun.clear()
    } else {
        recoveryEntriesByRun.delete(runId)
    }
}

type SnapshotExecutionFact = 'settled' | 'not-executed' | 'claimed' | 'unknown'

function snapshotExecutionFact(entry: AiRunCurrentEntry | undefined): SnapshotExecutionFact {
    if (!entry) {
        return 'unknown'
    }
    if (entry.entryStatus !== 'PENDING') {
        return 'settled'
    }
    const raw = entry as AiRunCurrentEntry & {
        executed?: unknown
        executedBy?: unknown
        claimedAtMs?: unknown
        claimedEpoch?: unknown
    }
    const claimedAtMs = toSafeEpochMs(raw.claimedAtMs as number | string | null | undefined)
    const claimedEpoch = toSafeEpochMs(raw.claimedEpoch as number | string | null | undefined)
    if (raw.executed === true || (typeof raw.executedBy === 'string' && raw.executedBy !== '')
        || (claimedAtMs !== null && claimedAtMs > 0)
        || (claimedEpoch !== null && claimedEpoch > 0)) {
        return 'claimed'
    }
    // PENDING 且没有任何认领痕迹 = 仍在等首次执行。`executed` 字段缺失时也必须保持这条路径，
    // 不能把“字段缺失”误读成“可能执行过”。
    return 'not-executed'
}

function isReplaySafeWithoutSnapshotFact(name: string): boolean {
    if (name === 'navigate_to') {
        return true
    }
    if (name === 'download_export_files') {
        return false
    }
    return FRONTEND_TOOLS.some((tool) => tool.name === name && tool.riskLevel === 'READ')
}

function snapshotTerminalStatus(entry: AiRunCurrentEntry): ToolRunStatus | 'approved' | null {
    if (entry.entryStatus === 'PENDING' || entry.entryStatus === 'APPROVED') {
        return frameStatusToPendingStatus(entry.entryStatus)
    }
    const outcome = (entry as AiRunCurrentEntry & { outcome?: unknown }).outcome
    const mapped = outcomeStatus(outcome)
    if (mapped !== null) {
        return mapped
    }
    return frameStatusToPendingStatus(entry.entryStatus)
}

async function withFrontendToolFence<T>(
    identity: AiIdentity | null,
    sessionId: string,
    runId: string,
    toolCallId: string,
    task: () => Promise<T>
): Promise<{ acquired: boolean; value?: T; failed?: boolean }> {
    const locks = lockManager()
    if (!locks) {
        // 没有硬互斥时不得自动执行；台账只记录结果，不能冒充 CAS。
        return {acquired: false, failed: true}
    }
    const fingerprint = identity === null ? '' : identityFingerprint(identity)
    const name = `ai-frontend-tool:${[fingerprint, sessionId, runId, toolCallId]
        .map((part) => encodeURIComponent(part)).join(':')}`
    try {
        return await locks.request(name, {ifAvailable: true}, async (lock) => {
            if (!lock) {
                return {acquired: false}
            }
            return {acquired: true, value: await task()}
        })
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:2145')
        return {acquired: false, failed: true}
    }
}

/* ============================ 镜像增量 / 有界 / idle 落盘 ============================
 * 为什么不做全量序列化：每次节流窗口把**整个会话**重新 deep `JSON.stringify`（O(会话)），长会话在流式每帧
 * 稳定做一次全量序列化；配额/隐私模式失败又被 catch 静默吞掉（用户不知道刷新恢复已失效）。
 *
 * 口径：
 * - **增量**：按消息对象 WeakMap 缓存已序列化 JSON（guard = 消息字段/段字段浅比较），
 *   未变化的历史消息不再重复 stringify；只有变化的那条重算；
 * - **浅比较前提**：`toolRuns` / `pendingCall` / `errorCard` / 段内 `preflight` /
 *   `submittedValues` 在当前全部写点都是**整体替换**（含 `Object.assign` 只写
 *   截断标量字段），故按引用比较即可；若将来出现原地改嵌套字段，必须先扩展这里的比较，
 *   否则会漏更新；
 * - **有界**：只保最近 {@link MIRROR_MAX_MESSAGES} 条，且消息 JSON 总量不超过
 *   {@link MIRROR_MAX_CHARS}（从最旧开始丢；更早内容只剩服务端 Redis 记忆窗口，不再落库补齐）。最后一条助手 /
 *   最后一条用户 / 最新一条不受字符预算约束（`mirrorBoundedMessages`），保证在途轮
 *   「提问 + 半截回答」不被拆散；
 * - **不重复写**：现场（消息 + lastRunId + inFlight + runSeq + composerDraft）与上次落盘一致时**整次 no-op**，
 *   `savedAt` 不前进（与既有"无改动不回写"的幂等断言同口径）；
 * - **配额失败一次性可见**：写失败落一次通知（同一故障段不刷屏，成功写盘后再次失败可重新提示）。
 * 消息字段映射（含 errorCard/code/runId/思考 timing 剔除本地锚）与镜像读侧形状一致，读侧零改动。
 * 序列化失败（脏段 / 循环引用）与写盘失败分开口径：前者只吞异常不外溢，不冒充配额提示。
 * ================================================================================================ */

/** 镜像有界：最多保留的最近消息条数（更早的只剩服务端 Redis 记忆窗口，不再落库补齐）。 */
export const MIRROR_MAX_MESSAGES = 120
/** 镜像有界：消息 JSON 总量预算（UTF-16 字符，与 sessionStorage 配额同单位）。 */
export const MIRROR_MAX_CHARS = 512 * 1024
/** 写盘失败（配额已满 / 隐私模式）的通知码；同一故障段只提示一次。 */
const MIRROR_STORAGE_NOTICE = 'ai.notice.mirrorQuotaExceeded'

type MirrorWriteOutcome = 'ok' | 'unchanged' | 'error'

type MirroredMessage = AiSessionMirror['messages'][number]

interface MirrorMessageSnapshot {
    scalars: unknown[]
    parts: Array<{ part: MessagePart; fields: Array<[string, unknown]> }>
}

/** 与 `AiSessionMirror.messages` 的 Pick 键一一对应（顺序只影响快照比较，不影响镜像 JSON）。 */
const MIRROR_MESSAGE_SCALAR_KEYS = [
    'id',
    'role',
    'content',
    'reasoning',
    'toolRuns',
    'pendingCall',
    'stopped',
    'truncated',
    'errorCard',
    'code',
    'unconfirmed',
    'transcriptDegraded',
    'recoveryGap',
    'recoveryGapReason',
    'interrupted',
    'interruptedReason',
    'runId',
    'messageId',
    'timestamp'
] as const

/** 消息 → 上次序列化时的快照与 JSON（WeakMap：消息被替换/回收即释放）。 */
const mirrorMessageCache = new WeakMap<ChatMessage, { snapshot: MirrorMessageSnapshot; json: string }>()

function mirrorPartFields(part: MessagePart): Array<[string, unknown]> {
    const fields: Array<[string, unknown]> = []
    for (const key of Object.keys(part)) {
        // 运行时锚不入镜像（AR-12），也不参与变更判定 —— 否则每个思考帧都会触发重算。
        if (key === 'lastFrameLocalAt') {
            continue
        }
        fields.push([key, (part as unknown as Record<string, unknown>)[key]])
    }
    return fields
}

function mirrorSnapshotOf(message: ChatMessage): MirrorMessageSnapshot {
    return {
        scalars: MIRROR_MESSAGE_SCALAR_KEYS.map((key) => message[key]),
        parts: message.parts.map((part) => ({part, fields: mirrorPartFields(part)}))
    }
}

/** 段字段浅比较（值按 `===`；正文/args 都是不可变字符串，同引用时 O(1)）。 */
function hasSameMirrorPartFields(previous: Array<[string, unknown]>, part: MessagePart): boolean {
    const comparable = Object.keys(part).filter((key) => key !== 'lastFrameLocalAt')
    if (comparable.length !== previous.length) {
        return false
    }
    for (let index = 0; index < comparable.length; index += 1) {
        const key = comparable[index] as string
        const prev = previous[index]
        if (prev === undefined || prev[0] !== key || prev[1] !== (part as unknown as Record<string, unknown>)[key]) {
            return false
        }
    }
    return true
}

function isSameMirrorSnapshot(snapshot: MirrorMessageSnapshot, message: ChatMessage): boolean {
    for (let index = 0; index < MIRROR_MESSAGE_SCALAR_KEYS.length; index += 1) {
        if (snapshot.scalars[index] !== message[MIRROR_MESSAGE_SCALAR_KEYS[index]]) {
            return false
        }
    }
    if (snapshot.parts.length !== message.parts.length) {
        return false
    }
    for (let index = 0; index < message.parts.length; index += 1) {
        const previous = snapshot.parts[index]
        const part = message.parts[index]
        if (previous === undefined || part === undefined || previous.part !== part) {
            return false
        }
        if (!hasSameMirrorPartFields(previous.fields, part)) {
            return false
        }
    }
    return true
}

/** 单条消息 → 镜像形态（字段与 `AiSessionMirror.messages` 的 Pick 一致）。 */
function mirrorMessageOf(message: ChatMessage): MirroredMessage {
    return {
        id: message.id,
        role: message.role,
        content: message.content,
        parts: stripReasoningLocalAnchors(message.parts),
        reasoning: message.reasoning,
        toolRuns: message.toolRuns,
        pendingCall: message.pendingCall,
        ...(message.stopped ? {stopped: true} : {}),
        ...(message.truncated ? {truncated: true} : {}),
        // 失败现场与中性态活过刷新 —— 否则"失败"会被归一成一条完整回答。
        ...(message.errorCard ? {errorCard: message.errorCard} : {}),
        ...(message.code ? {code: message.code} : {}),
        ...(message.unconfirmed ? {unconfirmed: true} : {}),
        ...(message.transcriptDegraded ? {transcriptDegraded: true} : {}),
        ...(message.recoveryGap ? {recoveryGap: true} : {}),
        ...(message.recoveryGapReason ? {recoveryGapReason: message.recoveryGapReason} : {}),
        // 断流及具体原因随镜像恢复，供最终提示按原类型重建。
        ...(message.interrupted ? {interrupted: true} : {}),
        ...(message.interruptedReason ? {interruptedReason: message.interruptedReason} : {}),
        // run 归属必须活过刷新 —— 断流重挂/恢复链路按它定位后端 run（不得猜 activeRunId）
        ...(message.runId ? {runId: message.runId} : {}),
        ...(message.messageId ? {messageId: message.messageId} : {}),
        ...(message.timestamp !== undefined ? {timestamp: message.timestamp} : {})
    }
}

/** 末条 assistant 是否以断流收尾（镜像 `inFlight` 判据：#1 断流后仍要能刷新恢复半截 + 继续）。 */
function isLastAssistantInterrupted(messages: ChatMessage[]): boolean {
    for (let index = messages.length - 1; index >= 0; index -= 1) {
        const message = messages[index]
        if (message?.role === 'assistant') {
            return (typeof message.interrupted === 'boolean' && message.interrupted) && (typeof message.stopped !== 'boolean' || !message.stopped)
        }
    }
    return false
}

/** 移除一条消息里的压缩事件段并重排 seg（分页后事件需要从粗宿主校正到锚点宿主）。 */
function canRemoveCompactionEventPart(message: ChatMessage, eventId: string): boolean {
    const index = message.parts.findIndex((part) => part.kind === 'event' && part.eventId === eventId)
    if (index < 0) {
        return false
    }
    message.parts.splice(index, 1)
    message.parts.forEach((part, seg) => {
        part.seg = seg
    })
    return true
}

function mirrorMessageJsonOf(message: ChatMessage): string {
    const cached = mirrorMessageCache.get(message)
    if (cached !== undefined && isSameMirrorSnapshot(cached.snapshot, message)) {
        return cached.json
    }
    const json = JSON.stringify(mirrorMessageOf(message))
    mirrorMessageCache.set(message, {snapshot: mirrorSnapshotOf(message), json})
    return json
}

/**
 * 从最新往回取，直到条数/字符预算用尽。
 *
 * 两条**永不按字符预算裁剪**：①最新一条（丢它=丢本轮现场）；②最后一条助手消息与最后一条
 * 用户消息（在途轮的「提问 + 半截回答」必须成对）—— 否则超大回答会把配对提问挤掉，
 * 刷新后只剩孤儿回答，`mergeMirrorInFlightRound` / `carryMirrorOutcomeMarkers` 的同句配对
 * 判据也会失配。条数上限（{@link MIRROR_MAX_MESSAGES}）天然覆盖这三条（一轮至多两三条）。
 */
function mirrorBoundedMessages(messages: ChatMessage[]): string[] {
    let lastUserIndex = -1
    let lastAssistantIndex = -1
    for (let index = messages.length - 1; index >= 0; index -= 1) {
        const role = messages[index]?.role
        if (lastAssistantIndex < 0 && role === 'assistant') {
            lastAssistantIndex = index
        }
        if (lastUserIndex < 0 && role === 'user') {
            lastUserIndex = index
        }
        if (lastUserIndex >= 0 && lastAssistantIndex >= 0) {
            break
        }
    }
    const json: string[] = []
    let chars = 0
    for (let index = messages.length - 1; index >= 0 && json.length < MIRROR_MAX_MESSAGES; index -= 1) {
        const message = messages[index]
        if (message === undefined) {
            continue
        }
        const serialized = mirrorMessageJsonOf(message)
        // 最新一条 / 最后一条助手 / 最后一条用户：不受字符预算约束（条数上限仍生效）。
        const preserved = index === messages.length - 1 || index === lastAssistantIndex || index === lastUserIndex
        if (!preserved && json.length > 0 && chars + serialized.length > MIRROR_MAX_CHARS) {
            break
        }
        json.push(serialized)
        chars += serialized.length
    }
    return json.reverse()
}

interface MirrorWriteMemo {
    sessionId: string | null
    messageCount: number
    messages: string[]
    lastRunId: string | null
    inFlight: boolean
    runSeq: string
    stoppedRunId: string | null
    clientRequestId: string | null
    clientRequestStopped: boolean
    contextUsageJson: string
    composerDraft: string
}

/** 每个 store 实例一份"上次落盘现场"（WeakMap：新 store / 换会话自然失效）。 */
const mirrorWriteMemos = new WeakMap<object, MirrorWriteMemo>()

function mirrorMemoOf(owner: object): MirrorWriteMemo {
    let memo = mirrorWriteMemos.get(owner)
    if (memo === undefined) {
        memo = {
            sessionId: null,
            messageCount: 0,
            messages: [],
            lastRunId: null,
            inFlight: false,
            runSeq: 'null',
            stoppedRunId: null,
            clientRequestId: null,
            clientRequestStopped: false,
            contextUsageJson: 'null',
            composerDraft: ''
        }
        mirrorWriteMemos.set(owner, memo)
    }
    return memo
}

/** 同一故障段是否已提示过（按 store 实例 + 会话记账；成功写盘后清除）。 */
const mirrorFailureNotified = new WeakMap<object, string>()

function noteMirrorFailure(sink: object & NoticeSink, sessionId: string): void {
    if (mirrorFailureNotified.get(sink) === sessionId) {
        return
    }
    mirrorFailureNotified.set(sink, sessionId)
    setNotice(sink, MIRROR_STORAGE_NOTICE, {}, 'warning')
}

/**
 * 唯一写口：增量序列化 + 有界裁剪 + 幂等去重 + 失败通知。
 *
 * @returns `unchanged` = 现场与上次一致，未写盘（`savedAt` 不前进）；`error` = 写盘/序列化失败。
 */
function writeMirror(
    sink: object & NoticeSink,
    sessionId: string,
    messages: ChatMessage[],
    lastRunId: string | null,
    extra: {
        inFlight?: boolean
        runSeq?: Record<string, string>
        /** run 级停止墓碑（刷新后识别"本端停掉的轮"，见 AiSessionMirror.stoppedRunId）。 */
        stoppedRunId?: string | null
        /** 当前轮客户端请求 id + 是否已被本端停止（停止闭环，见 AiSessionMirror）。 */
        clientRequestId?: string | null
        clientRequestStopped?: boolean
        contextUsage?: ContextUsage | null
        composerDraft?: string
    } = {}
): MirrorWriteOutcome {
    const inFlight = typeof extra.inFlight === 'boolean' && extra.inFlight
    const stoppedRunId = extra.stoppedRunId ?? null
    const clientRequestId = extra.clientRequestId ?? null
    const clientRequestStopped = typeof extra.clientRequestStopped === 'boolean' && extra.clientRequestStopped
    const contextUsageJson = JSON.stringify(extra.contextUsage ?? null)
    const composerDraft = extra.composerDraft ?? ''
    const memo = mirrorMemoOf(sink)
    let messageJsons: string[] = []
    let runSeqJson = 'null'
    let payload = ''
    try {
        runSeqJson = JSON.stringify(extra.runSeq ?? null)
        messageJsons = mirrorBoundedMessages(messages)
        if (
            memo.sessionId === sessionId
            && memo.messageCount === messages.length
            && memo.lastRunId === lastRunId
            && memo.inFlight === inFlight
            && memo.runSeq === runSeqJson
            && memo.stoppedRunId === stoppedRunId
            && memo.clientRequestId === clientRequestId
            && memo.clientRequestStopped === clientRequestStopped
            && memo.contextUsageJson === contextUsageJson
            && memo.composerDraft === composerDraft
            && memo.messages.length === messageJsons.length
            && memo.messages.every((json, index) => json === messageJsons[index])
        ) {
            return 'unchanged'
        }

        // 信封携带版本、运行现场与可选草稿；messages 直接拼
        // **已序列化**的单条 JSON，不再把整棵镜像对象交给一次全量 stringify。
        const envelope = JSON.stringify({
            v: MIRROR_VERSION,
            savedAt: Date.now(),
            lastRunId,
            inFlight,
            ...(extra.runSeq ? {runSeq: {...extra.runSeq}} : {}),
            ...(stoppedRunId !== null ? {stoppedRunId} : {}),
            ...(clientRequestId !== null ? {clientRequestId} : {}),
            ...(clientRequestStopped ? {clientRequestStopped: true} : {}),
            ...(extra.contextUsage !== undefined ? {contextUsage: extra.contextUsage} : {}),
            ...(composerDraft !== '' ? {composerDraft} : {})
        })
        payload = `${envelope.slice(0, -1)},"messages":[${messageJsons.join(',')}]}`
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:2494', {dedupe: true})
        // 序列化异常（脏段 / 循环引用等）：异常不得外溢 —— 镜像是刷新体验
        // 增强，不是正确性依赖，绝不能把异常抛进 `$subscribe`。此类失败不冒充配额提示。
        return 'error'
    }
    const identity = currentAiIdentity()
    if (identity === null) {
        // 无身份 = 没有可写的镜像键：不落盘，也不把失败包装成成功。
        return 'error'
    }
    const mirrorKey = mirrorStorageKey(sessionId, identity)
    try {
        sessionStorage.setItem(mirrorKey, payload)
        memo.sessionId = sessionId
        memo.messageCount = messages.length
        memo.messages = messageJsons
        memo.lastRunId = lastRunId
        memo.inFlight = inFlight
        memo.runSeq = runSeqJson
        memo.stoppedRunId = stoppedRunId
        memo.clientRequestId = clientRequestId
        memo.clientRequestStopped = clientRequestStopped
        memo.contextUsageJson = contextUsageJson
        memo.composerDraft = composerDraft
        mirrorFailureNotified.delete(sink)
        // 故障恢复后清掉**自己留下的**降级提示（不误清别的通知）。
        if (sink.noticeCode === MIRROR_STORAGE_NOTICE) {
            clearNotice(sink)
        }
        return 'ok'
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:2516', {dedupe: true})
        // 配额/隐私模式：镜像是刷新体验优化，不是正确性依赖 —— 但失败必须**一次性可见**。
        noteMirrorFailure(sink, sessionId)
        return 'error'
    }
}

/** 一条消息的全部正文（段是唯一真值；`content` 只是同一份数据的派生投影）。 */
function messageText(message: ChatMessage): string {
    return message.parts
        .filter((part): part is Extract<ChatMessage['parts'][number], { kind: 'text' }> => part.kind === 'text')
        .map((part) => part.text)
        .join('')
}

function assistantMessageId(runId: string): string {
    return `assistant-${runId}`
}

function hasMessageTimestamp(message: ChatMessage): boolean {
    return !isNil(message.timestamp) && message.timestamp !== ''
}

function messageTimestampMs(message: ChatMessage): number | null {
    const numeric = toSafeEpochMs(message.timestamp as number | string | null | undefined)
    if (numeric !== null) {
        return numeric
    }
    if (typeof message.timestamp === 'string') {
        const parsed = Date.parse(message.timestamp)
        return Number.isNaN(parsed) ? null : parsed
    }
    return null
}

function isMemberOutcomeAuthority(target: ChatMessage, member: ChatMessage, preferTarget: boolean): boolean {
    if (preferTarget) {
        return false
    }
    if (!hasMessageTimestamp(target) || !hasMessageTimestamp(member)) {
        return true
    }
    const targetMs = messageTimestampMs(target)
    const memberMs = messageTimestampMs(member)
    return targetMs === null || memberMs === null || memberMs >= targetMs
}

function mergeMessageOutcomeFacts(target: ChatMessage, member: ChatMessage, preferTarget = false): void {
    const memberIsAuthority = isMemberOutcomeAuthority(target, member, preferTarget)
    if (hasMessageTimestamp(member) && (memberIsAuthority || (preferTarget && !hasMessageTimestamp(target)))) {
        target.timestamp = member.timestamp
    }
    if (typeof member.stopped === 'boolean' && member.stopped) {
        target.stopped = true
    }
    if (typeof member.truncated === 'boolean' && member.truncated) {
        target.truncated = true
    }
    if (member.recoveryGapReason === 'archive-window') {
        target.recoveryGap = true
        target.recoveryGapReason = 'archive-window'
    }
    if (memberIsAuthority && typeof member.done === 'boolean' && member.done) {
        if (typeof member.interrupted === 'boolean' && member.interrupted) {
            target.interrupted = true
            if (member.interruptedReason !== undefined) {
                target.interruptedReason = member.interruptedReason
            } else {
                delete target.interruptedReason
            }
        } else {
            delete target.interrupted
            delete target.interruptedReason
        }
        if (typeof member.unconfirmed === 'boolean' && member.unconfirmed) {
            target.unconfirmed = true
        }
        if (typeof member.transcriptDegraded === 'boolean' && member.transcriptDegraded) {
            target.transcriptDegraded = true
            target.unconfirmed = false
            clearTranscriptErrorPresentation(target)
        }
        if (target.recoveryGapReason === 'archive-window') {
            target.recoveryGap = true
        } else if (typeof member.recoveryGap === 'boolean' && member.recoveryGap) {
            target.recoveryGap = true
            delete target.recoveryGapReason
        } else {
            delete target.recoveryGap
        }
    }
    const targetHasError = target.errorCard !== undefined || target.code !== undefined
    if ((member.errorCard !== undefined || member.code !== undefined)
        && (memberIsAuthority || (preferTarget && !targetHasError))) {
        if (typeof member.transcriptDegraded === 'boolean' && member.transcriptDegraded) {
            if (member.errorCard != null && !isTranscriptErrorCode(member.errorCard.baseCode)) {
                target.errorCard = member.errorCard
            }
            if (member.code != null && !isTranscriptErrorCode(member.code)) {
                target.code = member.code
            }
        } else {
            target.errorCard = member.errorCard
            target.code = member.code
        }
    }
}

/** 同 run 镜像成员投影为一个 UI 助手，不按位置丢弃任何唯一 part。 */
function projectMirrorAssistantsPerRun(messages: ChatMessage[]): ChatMessage[] {
    const projected: ChatMessage[] = []
    const assistants = new Map<string, ChatMessage>()
    const partGaps = new Set<string>()
    for (const message of messages) {
        if (message.role !== 'assistant' || !message.runId) {
            projected.push(message)
            continue
        }
        const runId = message.runId
        const existing = assistants.get(runId)
        if (!existing) {
            const assistant = cloneMessage(message)
            assistant.messageId = assistantMessageId(runId)
            assistants.set(runId, assistant)
            projected.push(assistant)
            continue
        }
        mergeMessageOutcomeFacts(existing, message)
        const outcomeGap = typeof existing.recoveryGap === 'boolean' && existing.recoveryGap
        delete existing.recoveryGap
        canMergeMirrorRoundParts(existing, message, false)
        if (typeof existing.recoveryGap === 'boolean' && existing.recoveryGap) {
            partGaps.add(runId)
        }
        if (outcomeGap || partGaps.has(runId)) {
            existing.recoveryGap = true
        }
        existing.streaming = existing.streaming || message.streaming
        existing.done = existing.done && message.done
    }
    return projected
}

const recoveryGapSources = new WeakMap<ChatMessage, Set<AiRecoveryGapReason>>()

function noteRecoveryGapSource(message: ChatMessage, reason: AiRecoveryGapReason): void {
    const sources = recoveryGapSources.get(message) ?? new Set<AiRecoveryGapReason>()
    sources.add(reason)
    recoveryGapSources.set(message, sources)
}

function copyRecoveryGapSources(source: ChatMessage, target: ChatMessage): void {
    const sources = recoveryGapSources.get(source)
    if (sources) {
        const merged = new Set(recoveryGapSources.get(target) ?? [])
        for (const reason of sources) {
            merged.add(reason)
        }
        recoveryGapSources.set(target, merged)
    }
}

function isRecoveryGapSourceCleared(message: ChatMessage, reason: AiRecoveryGapReason): boolean {
    const sources = recoveryGapSources.get(message)
    if (!sources?.delete(reason)) {
        return false
    }
    if (sources.size === 0) {
        recoveryGapSources.delete(message)
        if (message.recoveryGapReason !== 'archive-window') {
            delete message.recoveryGap
        }
    }
    return true
}

/** 跨镜像/历史搬运消息时的浅拷贝（段与投影各复制一层，避免两处共写同一对象）。 */
function cloneMessage(message: ChatMessage): ChatMessage {
    const cloned = {
        ...message,
        parts: message.parts.map((part) => ({...part})) as ChatMessage['parts'],
        toolRuns: message.toolRuns.map((run) => ({...run})),
        pendingCall: message.pendingCall ? {...message.pendingCall} : null,
        appliedSeqs: []
    }
    copyRecoveryGapSources(message, cloned)
    return cloned
}

/**
 * 镜像写出时剔除思考段的**本地接收锚**（AR-12：不为计时新增持久化字段）。
 * 锚只在运行时有效；刷新读回时由 `seedReasoningLocalAnchors` 用镜像 `savedAt` 重播。
 */
function stripReasoningLocalAnchors(parts: MessagePart[]): MessagePart[] {
    return parts.map((part) => {
        if (part.kind !== 'reasoning' || part.lastFrameLocalAt === undefined) {
            return part
        }
        const rest = {...part}
        delete (rest as { lastFrameLocalAt?: number }).lastFrameLocalAt
        return rest as MessagePart
    })
}

/**
 * 镜像读回时为思考段重播本地接收锚 = 镜像写入时刻（`savedAt`，本地钟）。
 *
 * <p>为什么用 `savedAt`：它是"最后一帧已包含在这份镜像里"的本地收帧时刻（镜像写盘由帧事件
 * 节流触发），与段的 `lastFrameAt`（服务端钟）成对，正好构成接收锚 —— 刷新/离线的那段
 * 因此计入真实已用时长，且不落任何新持久化字段。已有的运行时锚（同一次页面会话）不覆盖。
 */
function seedReasoningLocalAnchors(messages: ChatMessage[], savedAtMs: unknown): void {
    if (typeof savedAtMs !== 'number' || !isFinite(savedAtMs)) {
        return
    }
    for (const message of messages) {
        for (const part of message.parts) {
            if (part.kind === 'reasoning' && part.lastFrameAt !== undefined && part.lastFrameLocalAt === undefined) {
                part.lastFrameLocalAt = savedAtMs
            }
        }
    }
}

/**
 * R5/R2：**提问判重的同口径归一化**。
 *
 * <p>
 * 历史侧的用户消息是后端 `InputSanitizer` 的产物 —— NFKC 折叠（全角标点/兼容字符 → 规范形态）
 * 后再落 ChatMemory；镜像侧是用户原文。逐字比原文时两边永远不等（`，` vs `,`），同一句提问就会
 * 在刷新后被补成两条气泡（两条 head 只差标点）。
 *
 * <p>
 * 这里复刻后端的同一把尺：NFKC + 剥离不可见/控制字符（保留换行与制表，同 `stripInvisible`
 * 的例外），再折叠空白。只用于**判定"是不是同一句"**，不参与任何展示 —— 界面照旧显示各自原文。
 */
function normalizeUserText(text: string): string {
    const strip = (value: string): string => value
        // Cf = 格式字符（零宽/BOM/双向控制符）、Cs = 孤立代理项 —— 肉眼不可见，整类剥掉
        .replace(/[\p{Cf}\p{Cs}]/gu, '')
        // Cc = 控制字符，保留换行与制表（与后端 stripInvisible 的例外一字对齐）
        .replace(/\p{Cc}/gu, (char) => (char === '\n' || char === '\t' ? char : ''))
    // 与后端同序：先剥再 NFKC，再收敛一次（剥字符可能让新的组合序列浮现）
    return strip(strip(text).normalize('NFKC')).replace(/\s+/g, ' ').trim()
}

/**
 * `start` 帧证明本轮 runId 后，只给"列表中最后一条 USER、且紧邻本轮宿主助手之前"的那条补
 * `runId`（不改 id、不改任何旧轮消息）。
 *
 * <p>中间夹着非 system 消息、该用户已带别的 runId、或最后一条 USER 在宿主之后，一律不动。
 */
function stampRoundUserRunId(messages: ChatMessage[], host: ChatMessage, runId: string): void {
    let lastUserIndex = -1
    for (let index = messages.length - 1; index >= 0; index -= 1) {
        if (messages[index]?.role === 'user') {
            lastUserIndex = index
            break
        }
    }
    if (lastUserIndex < 0) {
        return
    }
    const hostIndex = messages.findIndex((message) => message.id === host.id && message.role === 'assistant')
    if (hostIndex <= lastUserIndex) {
        return
    }
    for (let index = lastUserIndex + 1; index < hostIndex; index += 1) {
        if (messages[index]?.role !== 'system') {
            return
        }
    }
    const user = messages[lastUserIndex]
    if (!user || (user.runId && user.runId !== runId)) {
        return
    }
    user.runId = runId
}

/**
 * 历史占位状态（载荷缺 `toolCallStates`/outcome 时写的 `unknown` 不是结局断言）。
 *
 * <p>按 toolCallId 记账（不依赖段对象身份：合并/分页前插都会复制段）。真实状态写入时
 * 立即删除；占位只影响"终态权威性"与 `hasDecidedToolPart`（后者必须忽略占位，挂起卡才能按
 * 快照/帧重建）。
 */
const historyPlaceholderStatusIds = new Set<string>()

/** 该段当前是否仍是历史占位（只有 `unknown` 才算，真实状态写入后 Set 已删除）。 */
function isHistoryPlaceholderStatus(toolCallId: string, status: ToolRunStatus): boolean {
    return status === 'unknown' && historyPlaceholderStatusIds.has(toolCallId)
}

/** 段是否带真实结局/决策证据（result/kind/messageId 不算）。 */
function hasTerminalEvidence(part: ToolPart): boolean {
    return part.outcome !== undefined
        || part.decision !== undefined
        || part.decidedAt !== undefined
        || part.submittedValues !== undefined
}

/**
 * 镜像侧"继承来的占位"：`unknown` 但没有结局/决策证据。
 *
 * <p>镜像可能由上一次刷新后的历史占位段落盘而来；这种段不能在合并时被当成真实终态写掉。
 * result/kind 不参与判定（历史占位也可能配到 TOOL 原文与 kind）。
 */
function isInheritedPlaceholderLike(part: ToolPart): boolean {
    return part.status === 'unknown' && !hasTerminalEvidence(part)
}

/**
 * 本地回灌/执行产生的 unknown/failed/cancelled，未带任何结局/决策证据 —— 不是后端权威终态。
 *
 * <p>这类段不得覆盖历史真实 pending/running，也不能在没胜出时删占位账。
 */
function isUnprovenLocalTerminal(part: ToolPart): boolean {
    return (part.status === 'unknown' || part.status === 'failed' || part.status === 'cancelled')
        && !hasTerminalEvidence(part)
}

/**
 * 应用工具帧并在**实际写段成功**时清掉该 toolCallId 的历史占位账。
 *
 * <p>守卫拦下（不调用本函数）、帧落到别的宿主（不在本分支）都不会走到这里；这里再用
 * 写前/写后字段对比确认确实产生了**状态变化或结局证据**，避免 no-op 帧、只补 result/messageId
 * 的 bare unknown 误删占位。
 */
const applyFrameToPartsRaw = applyFrameToParts

const PENDING_TOOL_PART_SEQ_MAX_ENTRIES = 256
const pendingToolPartSeqs = new Map<string, string>()

function pendingToolPartSeqKey(runId: string, toolCallId: string): string {
    return `${runId}\0${toolCallId}`
}

function reserveSuspendedToolPartSeqs(runId: string | null, seq: string | null, frame: SseSuspendedFrame): void {
    if (runId === null || seq === null) {
        return
    }
    for (const call of frame.toolCalls) {
        if (!call.toolCallId) {
            continue
        }
        const key = pendingToolPartSeqKey(runId, call.toolCallId)
        if (pendingToolPartSeqs.has(key)) {
            continue
        }
        pendingToolPartSeqs.set(key, seq)
        if (pendingToolPartSeqs.size > PENDING_TOOL_PART_SEQ_MAX_ENTRIES) {
            const oldest = pendingToolPartSeqs.keys().next().value
            if (oldest !== undefined) {
                pendingToolPartSeqs.delete(oldest)
            }
        }
    }
}

function consumeReservedToolPartSeq(runId: string | null, toolCallId: string): string | null {
    if (runId === null) {
        return null
    }
    const key = pendingToolPartSeqKey(runId, toolCallId)
    const seq = pendingToolPartSeqs.get(key) ?? null
    if (seq !== null) {
        pendingToolPartSeqs.delete(key)
    }
    return seq
}

function clearPendingToolPartSeqs(runId?: string): void {
    if (runId === undefined) {
        pendingToolPartSeqs.clear()
        return
    }
    const prefix = `${runId}\0`
    for (const key of pendingToolPartSeqs.keys()) {
        if (key.startsWith(prefix)) {
            pendingToolPartSeqs.delete(key)
        }
    }
}

function stampFramePartSeq(
    message: ChatMessage,
    frame: SseFrame,
    beforeLast: MessagePart | undefined,
    beforeLastText: string | undefined,
    beforeToolCallIds: ReadonlySet<string> | null
): void {
    const seq = frameSeq(frame)
    if (seq === null) {
        return
    }
    if (frame.type === 'delta') {
        const part = last(message.parts)
        if (part && (part.kind === 'text' || part.kind === 'reasoning') && part.seq === undefined
            && (part !== beforeLast || beforeLastText === '')) {
            part.seq = seq
        }
        return
    }
    if (beforeToolCallIds === null) {
        return
    }
    const runId = frame.runId ?? message.runId ?? null
    for (const part of message.parts) {
        if (part.kind === 'tool' && !beforeToolCallIds.has(part.toolCallId) && part.seq === undefined) {
            part.seq = consumeReservedToolPartSeq(runId, part.toolCallId) ?? seq
        }
    }
}

function applyFrameToPartsAndClearPlaceholder(message: ChatMessage, frame: SseFrame): void {
    const beforeLast = last(message.parts)
    const beforeLastText = beforeLast && (beforeLast.kind === 'text' || beforeLast.kind === 'reasoning')
        ? beforeLast.text
        : undefined
    const tracksToolParts = frame.type === 'suspended'
        || ('toolCallId' in frame && typeof frame.toolCallId === 'string')
    const beforeToolCallIds = tracksToolParts
        ? new Set(message.parts.flatMap((part) => part.kind === 'tool' ? [part.toolCallId] : []))
        : null
    if (frame.type === 'delta' && typeof frame.messageId === 'string' && !message.messageId) {
        message.messageId = frame.messageId
    }
    if (!('toolCallId' in frame) || typeof frame.toolCallId !== 'string') {
        applyFrameToPartsRaw(message, frame)
        stampFramePartSeq(message, frame, beforeLast, beforeLastText, beforeToolCallIds)
        return
    }
    const toolCallId = frame.toolCallId
    // 写前快照（按值，不持对象引用：段可能被原地修改）。
    const before = findToolPart(message, toolCallId)
    const beforeStatus = before?.status
    const beforeOutcome = before?.outcome
    const beforeDecision = before?.decision
    const beforeDecidedAt = before?.decidedAt
    const beforeSubmittedValues = before?.submittedValues
    // 本地未受理的 failed/unknown 不是后端终态；权威结局帧可以纠正它。
    if (before && (before.status === 'failed' || before.status === 'unknown') && !hasTerminalEvidence(before)
        && (frame.type === 'tool_result' || frame.type === 'frontend_tool_result' || frame.type === 'confirm_decision')) {
        const index = message.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === toolCallId)
        if (index >= 0) {
            message.parts.splice(index, 1, {...before, status: 'running', requiresAction: false})
        }
    }
    applyFrameToPartsRaw(message, frame)
    stampFramePartSeq(message, frame, beforeLast, beforeLastText, beforeToolCallIds)
    const after = findToolPart(message, toolCallId)
    if (!after) {
        return
    }
    // 状态确实变化，或写入了结局/决策证据，才算真实状态落段。
    // 仅更新 result/messageId 的 bare unknown 不得清占位账。
    const statusChanged = before !== null && after.status !== beforeStatus
    const evidenceChanged = after.outcome !== beforeOutcome
        || after.decision !== beforeDecision
        || after.decidedAt !== beforeDecidedAt
        || after.submittedValues !== beforeSubmittedValues
    if (statusChanged || evidenceChanged) {
        historyPlaceholderStatusIds.delete(toolCallId)
    }
}

/**
 * 刷新合并：pending(0) < 历史占位(1) < running(2) < 服务端/镜像终态(3)。
 *
 * <p>占位档只在 `status === 'unknown'` 时生效；镜像的 running/真终态可覆盖占位，但镜像的
 * pending 不能凭占位值复活一张可能已经过期的 HITL 卡（真挂起由 runs/current 快照重建）。
 */
function toolStatusRank(status: ToolRunStatus, placeholder = false): number {
    if (placeholder && status === 'unknown') {
        return 1
    }
    if (status === 'running') {
        return 2
    }
    if (status === 'pending') {
        return 0
    }
    return 3
}

function preferMergedValue<T>(
    historyValue: T | null | undefined,
    mirrorValue: T | null | undefined,
    mirrorWins: boolean
): T | undefined {
    const primary = mirrorWins ? mirrorValue : historyValue
    const secondary = mirrorWins ? historyValue : mirrorValue
    return primary ?? secondary ?? undefined
}

/**
 * 刷新合并：按 toolCallId 对账**同一张卡**的历史段与镜像段。
 *
 * <p>状态单调：历史/服务端已终态时旧镜像的 pending/running 不得盖回；镜像已终态（例如已执行完
 * 但历史快照还停在 pending）时保留镜像新态。镜像侧无 outcome/decision/decidedAt/submittedValues
 * 的 unknown/failed/cancelled 视为未受理/未决，不得覆盖历史真实 pending/running，
 * 未胜出时也不得清理占位账。其余字段（result/decision/decidedAt/submittedValues 等）跟随
 * **状态胜者**取值，胜者缺值才回落到另一侧；`requiresAction` 只在 pending 段上保留
 * （running 是执行中，终态一律不挂起）。
 */
function syncHistoryPlaceholderStatus(
    target: ToolPart,
    sourceUnproven: boolean,
    mirrorWins: boolean,
    targetPlaceholder: boolean,
    status: ToolPart['status']
): void {
    if (sourceUnproven) {
        if (targetPlaceholder) {
            if (status === 'unknown') {
                historyPlaceholderStatusIds.add(target.toolCallId)
            } else {
                historyPlaceholderStatusIds.delete(target.toolCallId)
            }
        }
    } else if (mirrorWins) {
        historyPlaceholderStatusIds.delete(target.toolCallId)
    } else if (targetPlaceholder && status === 'unknown') {
        historyPlaceholderStatusIds.add(target.toolCallId)
    } else {
        historyPlaceholderStatusIds.delete(target.toolCallId)
    }
}

function mergeToolPartFields(target: ToolPart, source: ToolPart, mirrorWins: boolean, status: ToolPart['status']): void {
    target.args = target.args ?? source.args
    if (target.kind2 === 'UNKNOWN' && source.kind2 !== 'UNKNOWN') {
        target.kind2 = source.kind2
    }
    target.result = preferMergedValue(target.result, source.result, mirrorWins)
    target.reason = preferMergedValue(target.reason, source.reason, mirrorWins)
    target.userTextCode = preferMergedValue(target.userTextCode, source.userTextCode, mirrorWins)
    target.userTextArgs = preferMergedValue(target.userTextArgs, source.userTextArgs, mirrorWins)
    target.target = preferMergedValue(target.target, source.target, mirrorWins)
    target.decision = preferMergedValue(target.decision, source.decision, mirrorWins)
    target.decidedAt = preferMergedValue(target.decidedAt, source.decidedAt, mirrorWins)
    target.submittedValues = preferMergedValue(target.submittedValues, source.submittedValues, mirrorWins)
    target.exportFilterDraft = preferMergedValue(target.exportFilterDraft, source.exportFilterDraft, mirrorWins)
    target.outcome = preferMergedValue(target.outcome, source.outcome, mirrorWins)
    target.truncated = preferMergedValue(target.truncated, source.truncated, mirrorWins)
    target.noticeCode = preferMergedValue(target.noticeCode, source.noticeCode, mirrorWins)
    target.originalChars = preferMergedValue(target.originalChars, source.originalChars, mirrorWins)
    target.returnedChars = preferMergedValue(target.returnedChars, source.returnedChars, mirrorWins)
    target.strategy = preferMergedValue(target.strategy, source.strategy, mirrorWins)
    target.preflight = preferMergedValue(target.preflight, source.preflight, mirrorWins)
    target.timeoutSeconds = preferMergedValue(target.timeoutSeconds, source.timeoutSeconds, mirrorWins)
    target.expiresAt = preferMergedValue(target.expiresAt, source.expiresAt, mirrorWins)
    target.atMs = preferMergedValue(target.atMs, source.atMs, mirrorWins)
    target.messageId = target.messageId ?? source.messageId
    target.requiresAction = status === 'pending' && (target.requiresAction || source.requiresAction)
}

function canApplyGenericToolTerminal(
    item: ChatMessage,
    partIndex: number,
    part: ToolPart,
    mapped: ToolRunStatus | null
): boolean {
    const correctable = part.status === 'pending' || part.status === 'failed'
        || part.status === 'unknown' || part.status === 'running'
    if (mapped !== null && correctable) {
        item.parts.splice(partIndex, 1, {...part, requiresAction: false, status: mapped})
        deriveProjections(item)
        return true
    }
    if (part.requiresAction) {
        item.parts.splice(partIndex, 1, {...part, requiresAction: false})
        deriveProjections(item)
    }
    return false
}

function canApplyGenerativeToolTerminal(
    item: ChatMessage,
    partIndex: number,
    part: ToolPart,
    mapped: ToolRunStatus | null
): boolean {
    if (part.status !== 'pending' && part.status !== 'cancelled'
        && part.status !== 'failed' && part.status !== 'unknown') {
        return false
    }
    item.parts.splice(partIndex, 1, mapped === null
        ? {...part, requiresAction: false}
        : {...part, requiresAction: false, status: mapped})
    deriveProjections(item)
    return mapped !== null
}

function mergeToolPartState(target: ToolPart, source: ToolPart): void {
    const targetPlaceholder = isHistoryPlaceholderStatus(target.toolCallId, target.status)
    const sourceUnproven = isInheritedPlaceholderLike(source) || isUnprovenLocalTerminal(source)
    const unprovenBlocks = sourceUnproven && (target.status === 'pending' || target.status === 'running')
    const mirrorWins = !unprovenBlocks && toolStatusRank(source.status) > toolStatusRank(target.status, targetPlaceholder)
    const status = mirrorWins ? source.status : target.status
    target.status = status
    syncHistoryPlaceholderStatus(target, sourceUnproven, mirrorWins, targetPlaceholder, status)
    if (!sourceUnproven || mirrorWins) {
        mergeToolPartFields(target, source, mirrorWins, status)
    }
}

function hasOutcomeMarkers(message: ChatMessage): boolean {
    return message.errorCard != null || message.code != null
        || (typeof message.unconfirmed === 'boolean' && message.unconfirmed) || (typeof message.transcriptDegraded === 'boolean' && message.transcriptDegraded) || (typeof message.recoveryGap === 'boolean' && message.recoveryGap)
}

function isSameUserRound(historical: ChatMessage[], mirrorMessages: ChatMessage[]): boolean {
    const mirrorUser = findLast(mirrorMessages, (item) => item.role === 'user')
    const historyUser = findLast(historical, (item) => item.role === 'user')
    return mirrorUser !== undefined && historyUser !== undefined
        && normalizeUserText(messageText(mirrorUser)) === normalizeUserText(messageText(historyUser))
}

function mirrorOutcomePair(
    historical: ChatMessage[],
    mirrorMessages: ChatMessage[]
): { tail: ChatMessage; target: ChatMessage } | null {
    const tail = last(mirrorMessages)
    if (!tail || tail.role !== 'assistant' || typeof tail.runId !== 'string' || tail.runId === '') {
        return null
    }
    if (!hasOutcomeMarkers(tail)) {
        return null
    }
    const target = last(historical)
    if (!target || target.role !== 'assistant') {
        return null
    }
    const targetRunId = typeof target.runId === 'string' && target.runId !== '' ? target.runId : null
    if (targetRunId !== null && targetRunId !== tail.runId) {
        return null
    }
    return isSameUserRound(historical, mirrorMessages) ? {tail, target} : null
}

function copyMirrorOutcomeMarkers(target: ChatMessage, tail: ChatMessage): void {
    if (tail.recoveryGapReason === 'archive-window') {
        target.recoveryGap = true
        target.recoveryGapReason = 'archive-window'
    }
    if (typeof tail.transcriptDegraded === 'boolean' && tail.transcriptDegraded) {
        target.transcriptDegraded = true
        target.unconfirmed = false
        clearTranscriptErrorPresentation(target)
        if (isNil(target.errorCard) && tail.errorCard != null && !isTranscriptErrorCode(tail.errorCard.baseCode)) {
            target.errorCard = tail.errorCard
        }
        if (isNil(target.code) && tail.code != null && !isTranscriptErrorCode(tail.code)) {
            target.code = tail.code
        }
        if (typeof tail.recoveryGap === 'boolean' && tail.recoveryGap) {
            target.recoveryGap = true
        }
        return
    }
    if (typeof tail.unconfirmed === 'boolean' && tail.unconfirmed) {
        target.unconfirmed = true
    }
    if (hasOutcomeMarkers(target)) {
        return
    }
    if (tail.errorCard != null) {
        target.errorCard = tail.errorCard
    }
    if (tail.code != null) {
        target.code = tail.code
    }
    if (typeof tail.recoveryGap === 'boolean' && tail.recoveryGap) {
        target.recoveryGap = true
    }
}

type MirrorTextPart = Extract<MessagePart, { kind: 'text' } | { kind: 'reasoning' }>

function partSeq(part: MessagePart): string | null {
    return typeof part.seq === 'string' ? part.seq : null
}

function partEntryId(part: MessagePart): string | null {
    return typeof part.entryId === 'string' && part.entryId !== '' ? part.entryId : null
}

function isCompatiblePersistentEntry(left: MessagePart, right: MessagePart): boolean {
    const leftEntryId = partEntryId(left)
    const rightEntryId = partEntryId(right)
    return leftEntryId === null || rightEntryId === null || leftEntryId === rightEntryId
}

function mirrorLegacyTextCandidates(pool: MirrorTextPart[], source: MirrorTextPart): MirrorTextPart[] {
    if (partSeq(source) === null) {
        return []
    }
    return pool.filter((part) => part.kind === source.kind && partSeq(part) === null
        && part.text === source.text && isCompatiblePersistentEntry(part, source))
}

function mirrorTextFrameCandidates(pool: MirrorTextPart[], source: MirrorTextPart): MirrorTextPart[] {
    const seq = partSeq(source)
    return seq === null ? [] : pool.filter((part) => part.kind === source.kind && partSeq(part) === seq)
}

function mirrorTextCandidates(pool: MirrorTextPart[], source: MirrorTextPart): MirrorTextPart[] {
    return mirrorTextFrameCandidates(pool, source).filter((part) => isCompatiblePersistentEntry(part, source))
}

function isMirrorTextPartMerged(target: MirrorTextPart, source: MirrorTextPart): boolean {
    const sourceExtendsTarget = source.text.startsWith(target.text)
    if (!sourceExtendsTarget && !target.text.startsWith(source.text)) {
        return false
    }
    if (partEntryId(target) === null && partEntryId(source) !== null) {
        target.entryId = source.entryId
    }
    if (sourceExtendsTarget) {
        target.text = source.text
        target.streaming = source.streaming
        if (target.kind === 'reasoning' && source.kind === 'reasoning') {
            target.startedAt = source.startedAt ?? target.startedAt
            target.endedAt = source.endedAt ?? target.endedAt
            target.lastFrameAt = source.lastFrameAt ?? target.lastFrameAt
            target.lastFrameLocalAt = source.lastFrameLocalAt ?? target.lastFrameLocalAt
        }
    }
    return true
}

function insertMirrorPart(parts: MessagePart[], addition: MessagePart, previousAnchor: MessagePart | null): void {
    const seq = partSeq(addition)
    if (seq !== null) {
        const nextIndex = parts.findIndex((part) => {
            const candidateSeq = partSeq(part)
            return candidateSeq !== null && compareSeq(candidateSeq, seq) > 0
        })
        if (nextIndex >= 0) {
            parts.splice(nextIndex, 0, addition)
        } else {
            parts.push(addition)
        }
        return
    }
    const previousIndex = previousAnchor === null ? -1 : parts.indexOf(previousAnchor)
    if (previousIndex >= 0) {
        parts.splice(previousIndex + 1, 0, addition)
        return
    }
    parts.push(addition)
}

/** 保留唯一 parts；镜像内部按 seq/锚点插入，history 只吸收顺序可证明的新段。 */
function canMergeMirrorRoundParts(target: ChatMessage, source: ChatMessage, historyAuthoritative = true): boolean {
    if (target.parts.length === 0 && source.parts.length === 0) {
        return false
    }
    const targetTools = new Map<string, ToolPart>()
    const mergedParts = [...target.parts]
    const textPool = target.parts.filter((part): part is MirrorTextPart => part.kind === 'text' || part.kind === 'reasoning')
    let latestTargetSeq: string | null = null
    let latestIdentifiedPartIndex = -1
    target.parts.forEach((part, index) => {
        latestTargetSeq = maxSeq(latestTargetSeq, partSeq(part))
        if (part.kind === 'tool' && !targetTools.has(part.toolCallId)) {
            targetTools.set(part.toolCallId, part)
        }
        if (partSeq(part) !== null) {
            latestIdentifiedPartIndex = index
        }
    })
    const hasLegacyAfterLatestIdentified = target.parts.some((part, index) => index > latestIdentifiedPartIndex
        && (part.kind === 'text' || part.kind === 'reasoning') && partSeq(part) === null)
    const sourceLegacyCounts = {
        text: source.parts.filter((part) => part.kind === 'text' && partSeq(part) === null).length,
        reasoning: source.parts.filter((part) => part.kind === 'reasoning' && partSeq(part) === null).length
    }
    let previousAnchor: MessagePart | null = null
    for (const sourcePart of source.parts) {
        if (sourcePart.kind === 'event') {
            const existing = mergedParts.find((part) => part.kind === 'event' && part.eventId === sourcePart.eventId)
            if (existing) {
                previousAnchor = existing
            } else {
                const addition = {...sourcePart}
                insertMirrorPart(mergedParts, addition, previousAnchor)
                previousAnchor = addition
            }
            continue
        }
        const seq = partSeq(sourcePart)
        if (sourcePart.kind === 'tool') {
            const existing = targetTools.get(sourcePart.toolCallId)
            if (existing) {
                mergeToolPartState(existing, sourcePart)
                previousAnchor = existing
            } else {
                const addition = {...sourcePart}
                if (addition.kind2 === 'UNKNOWN' && isInheritedPlaceholderLike(addition)) {
                    historyPlaceholderStatusIds.add(addition.toolCallId)
                } else {
                    historyPlaceholderStatusIds.delete(addition.toolCallId)
                }
                const uncertain = seq === null
                    || (latestTargetSeq !== null && compareSeq(seq, latestTargetSeq) < 0)
                if (!historyAuthoritative || !uncertain) {
                    insertMirrorPart(mergedParts, addition, previousAnchor)
                    targetTools.set(addition.toolCallId, addition)
                    previousAnchor = addition
                }
                if (uncertain) {
                    target.recoveryGap = true
                }
            }
            latestTargetSeq = maxSeq(latestTargetSeq, seq)
            continue
        }
        if (seq === null) {
            if (sourcePart.text === '') {
                continue
            }
            const legacyTargets = textPool.filter((part) => part.kind === sourcePart.kind && partSeq(part) === null)
            if (legacyTargets.length === 1 && sourceLegacyCounts[sourcePart.kind] === 1) {
                const existing = head(legacyTargets) as MirrorTextPart
                const merged = isMirrorTextPartMerged(existing, sourcePart)
                if (!merged) {
                    target.recoveryGap = true
                }
                if (!merged && !historyAuthoritative) {
                    const addition = {...sourcePart}
                    insertMirrorPart(mergedParts, addition, previousAnchor)
                    textPool.push(addition)
                    previousAnchor = addition
                } else {
                    previousAnchor = existing
                }
            } else {
                if (!historyAuthoritative) {
                    const addition = {...sourcePart}
                    insertMirrorPart(mergedParts, addition, previousAnchor)
                    textPool.push(addition)
                    previousAnchor = addition
                }
                target.recoveryGap = true
            }
            continue
        }
        const legacyCandidates = mirrorLegacyTextCandidates(textPool, sourcePart)
        const duplicateMirrorCandidates = source.parts.filter((part) => part.kind === sourcePart.kind
            && partSeq(part) === seq && isCompatiblePersistentEntry(part, sourcePart)).length
        if (legacyCandidates.length === 1 && duplicateMirrorCandidates === 1) {
            const existing = head(legacyCandidates) as MirrorTextPart
            if (isMirrorTextPartMerged(existing, sourcePart)) {
                existing.seq = seq
                previousAnchor = existing
                latestTargetSeq = maxSeq(latestTargetSeq, seq)
                continue
            }
        }
        if (legacyCandidates.length > 0) {
            target.recoveryGap = true
        }
        const sameFrame = mirrorTextFrameCandidates(textPool, sourcePart)
        const candidates = mirrorTextCandidates(textPool, sourcePart)
        if (candidates.length === 1) {
            const existing = head(candidates) as MirrorTextPart
            const merged = isMirrorTextPartMerged(existing, sourcePart)
            if (!merged) {
                target.recoveryGap = true
            }
            if (!merged && !historyAuthoritative) {
                const addition = {...sourcePart}
                insertMirrorPart(mergedParts, addition, previousAnchor)
                textPool.push(addition)
                previousAnchor = addition
            } else {
                previousAnchor = existing
            }
        } else {
            const uncertain = sameFrame.length > 0 || hasLegacyAfterLatestIdentified
                || (latestTargetSeq !== null && compareSeq(seq, latestTargetSeq) < 0)
            if (!historyAuthoritative || !uncertain) {
                const addition = {...sourcePart}
                insertMirrorPart(mergedParts, addition, previousAnchor)
                textPool.push(addition)
                previousAnchor = addition
            }
            if (uncertain) {
                target.recoveryGap = true
            }
        }
        latestTargetSeq = maxSeq(latestTargetSeq, seq)
    }
    target.parts = mergedParts.map((part, seg) => ({...part, seg})) as MessagePart[]
    deriveProjections(target)
    return true
}

/**
 * 刷新合并：历史窗口里是否已有**本轮**用户消息。
 *
 * <p>先按 runId 扫整个窗口。未命中时只认一条窄情形：历史**末条就是一条未答复的 USER**、
 * 它不带别的 runId、且归一化正文与镜像提问相同。历史末条是助手时不看正文；两侧 runId
 * 不同（连续同文的两轮）也不合并。
 */
function findHistoryRoundUserIndex(
    historical: ChatMessage[],
    mirrorUser: ChatMessage,
    roundRunId: string | null
): number {
    if (roundRunId !== null) {
        for (let index = historical.length - 1; index >= 0; index -= 1) {
            const candidate = historical[index]
            if (candidate?.role === 'user' && candidate.runId === roundRunId) {
                return index
            }
        }
    }
    const tailIndex = historical.length - 1
    const tail = historical[tailIndex]
    if (!tail || tail.role !== 'user') {
        return -1
    }
    if (roundRunId !== null && tail.runId && tail.runId !== roundRunId) {
        return -1
    }
    if (mirrorUser.runId && tail.runId && mirrorUser.runId !== tail.runId) {
        return -1
    }
    const tailText = normalizeUserText(messageText(tail))
    return tailText !== '' && tailText === normalizeUserText(messageText(mirrorUser))
        ? tailIndex
        : -1
}

/**
 * 镜像 tail 是否已经"开流"：正文/思考有非空文本，或存在工具/事件等非文本段。
 * 只有空正文段（或完全没有段）不算开流 —— 空 tail 仍按旧口径补宿主。
 */
function hasProgressMessage(message: ChatMessage): boolean {
    return message.parts.some((part) => {
        if (part.kind === 'text' || part.kind === 'reasoning') {
            return !isBlankText(part.text)
        }
        return true
    })
}

/** 最后一条用户消息之后的未收尾助手消息（用于预览消息列表上的续收锚点计算）。 */
function findInFlightHostIn(messages: readonly ChatMessage[]): ChatMessage | null {
    let lastUserIndex = -1
    for (let index = messages.length - 1; index >= 0; index -= 1) {
        if (messages[index]?.role === 'user') {
            lastUserIndex = index
            break
        }
    }
    for (let index = messages.length - 1; index > lastUserIndex; index -= 1) {
        const item = messages[index]
        if (item && item.role === 'assistant' && !item.done) {
            return item
        }
    }
    return null
}

/**
 * 镜像段上只在本地产生的已决/编辑事实（提交值、筛选草稿、决策与时刻）。
 *
 * <p>历史载荷只在 FRONTEND 条目投影 `submittedValues`，且结算前仍是旧 args —— 这些事实
 * 若因"历史已有同 toolCallId"就被判成已覆盖，刷新后筛选卡会丢提交值/草稿、确认卡会重新开放。
 */
function hasMirrorPartLocalFacts(mirrorPart: ToolPart, targetPart: ToolPart | undefined): boolean {
    if (!targetPart) {
        return true
    }
    return (mirrorPart.submittedValues !== undefined && targetPart.submittedValues === undefined)
        || (mirrorPart.exportFilterDraft !== undefined && targetPart.exportFilterDraft === undefined)
        || (mirrorPart.decision !== undefined && targetPart.decision === undefined)
        || (mirrorPart.decidedAt !== undefined && targetPart.decidedAt === undefined)
}

/**
 * 有 part 身份时按 part 判断覆盖；镜像没有 part 身份时仅用正文前缀判断版本新旧，且不据此创建 part。
 *
 * <p>例外：镜像工具段带历史不可能携带的本地事实（`submittedValues` / `exportFilterDraft` /
 * `decision` / `decidedAt`）而历史对应段缺失时判未覆盖 —— 结构覆盖不等于内容覆盖；直接走合并让
 * `mergeToolPartFields` 带走这些事实。否则刷新对账会跳过合并，随后镜像回写就把已提交值/草稿/裁决
 * 抹掉（#6）。已决段上的残留草稿同样按本地事实处理：合并按状态序 target-wins，不会覆盖权威值。
 */
function hasHistoryCoveredMirrorRound(target: ChatMessage, mirror: ChatMessage): boolean {
    if (typeof target.done !== 'boolean' || !target.done || target.streaming) {
        return false
    }
    const toolParts = new Map<string, ToolPart>()
    for (const part of target.parts) {
        if (part.kind === 'tool' && !toolParts.has(part.toolCallId)) {
            toolParts.set(part.toolCallId, part)
        }
    }
    const textPool = target.parts.filter((part): part is MirrorTextPart => part.kind === 'text' || part.kind === 'reasoning')
    const legacyTextCovered = messageText(target).startsWith(messageText(mirror))
        && target.reasoning.startsWith(mirror.reasoning)
    return mirror.parts.every((part) => {
        if (part.kind === 'event') {
            return true
        }
        if (part.kind === 'tool') {
            return !hasMirrorPartLocalFacts(part, toolParts.get(part.toolCallId))
        }
        if (partSeq(part) === null) {
            return legacyTextCovered
        }
        const candidates = mirrorTextCandidates(textPool, part)
        return size(candidates) === 1 && (head(candidates) as MirrorTextPart).text.startsWith(part.text)
    })
}

/** 刷新合并：同一 run 的全部历史助手，保持原消息与段落顺序。 */
function isSameRoundAssistant(message: ChatMessage, roundRunId: string | null): boolean {
    return message?.role === 'assistant' && (message.runId ?? null) === roundRunId
}

function roundAssistantMessages(
    historical: ChatMessage[],
    historyUserIndex: number,
    roundRunId: string | null
): ChatMessage[] {
    const matched = historical.filter((message) => isSameRoundAssistant(message, roundRunId))
    if (roundRunId === null || matched.length > 0 || historyUserIndex < 0) {
        return matched
    }
    const legacy: ChatMessage[] = []
    for (let index = historyUserIndex + 1; index < historical.length; index += 1) {
        const message = historical[index]
        if (!message) {
            continue
        }
        if (message.role === 'user') {
            break
        }
        if (isSameRoundAssistant(message, null)) {
            legacy.push(message)
        }
    }
    return legacy
}

/**
 * 刷新合并：没有 runId 命中时，用 toolCallId 反查同一轮的历史助手消息。
 *
 * <p>toolCallId 由后端生成且跨轮不复用 ⇒ 同 id 工具段是同一轮的强证据，不依赖回答正文。
 */
function assistantMessageByToolCallId(
    historical: ChatMessage[],
    source: ChatMessage
): ChatMessage | null {
    const ids = new Set<string>()
    for (const part of source.parts) {
        if (part.kind === 'tool') {
            ids.add(part.toolCallId)
        }
    }
    if (ids.size === 0) {
        return null
    }
    for (let index = historical.length - 1; index >= 0; index -= 1) {
        const message = historical[index]
        if (message?.role === 'assistant'
            && message.parts.some((part) => part.kind === 'tool' && ids.has(part.toolCallId))) {
            return message
        }
    }
    return null
}

/** 轮次快照状态是否已终态（`/runs/current` 的 `snapshotStatus` 口径）。 */
function isTerminalRunStatus(status: string | null | undefined): boolean {
    const normalized = (status ?? '').toUpperCase()
    return normalized === 'DONE' || normalized === 'FAILED' || normalized === 'CANCELLED' || normalized === 'REJECTED'
}

/** 历史消息 type → 展示角色。 */
function roleOf(type: string): ChatMessage['role'] {
    const normalized = (type || '').toUpperCase()
    if (normalized === 'USER') {
        return 'user'
    }
    if (normalized === 'SYSTEM') {
        return 'system'
    }
    return 'assistant'
}

/**
 * 历史载荷的截断元数据：只按<b>实际存在的键</b>透传到段上。
 *
 * <p>两条来源：① `toolResponses[]` —— 后端从持久化信封里取回
 * `truncated/noticeCode/originalChars/returnedChars/strategy`；② 历史条目自身
 * （additive，文本段可携带同名字段；当前后端仅对 `toolResponses` 产出）。缺键一律不写，保证
 * 重建后的段形状稳定（不制造 `undefined` 键）。
 *
 * <p><b>消息级 vs 段级同名键（截断专项）</b>：只有裸 `truncated` 时按消息级长度截断处理，
 * 走 {@link ChatMessage.truncated} + 面板徽标；若同时有 noticeCode/字符数/策略等段级
 * 元数据，则是段级截断，必须保留 truncated 及其余字段，刷新后角标不能丢。
 */
function historyTruncationFields(
    source: unknown,
    options: { includeTruncated?: boolean } = {}
): Partial<MessageTruncationFields> {
    if (!isObjectLike(source)) {
        return {}
    }
    const value = source as {
        truncated?: unknown
        noticeCode?: unknown
        originalChars?: unknown
        returnedChars?: unknown
        strategy?: unknown
    }
    const fields: Partial<MessageTruncationFields> = {}
    if (options.includeTruncated !== false && typeof value.truncated === 'boolean') {
        fields.truncated = value.truncated
    }
    if (value.noticeCode === 'frame_truncated' || value.noticeCode === 'frame_limit_unreached'
        || value.noticeCode === 'model_view_truncated') {
        fields.noticeCode = value.noticeCode as TruncationNoticeCode
    }
    if (typeof value.originalChars === 'number') {
        fields.originalChars = value.originalChars
    }
    if (typeof value.returnedChars === 'number') {
        fields.returnedChars = value.returnedChars
    }
    if (typeof value.strategy === 'string' || value.strategy === null) {
        fields.strategy = value.strategy as string | null
    }
    return fields
}

type HistoryToolCall = NonNullable<AiHistoryMessage['toolCalls']>[number]
type IdentifiedHistoryToolCall = HistoryToolCall & { id: string }

/**
 * 只按 `segments` 的真实帧序建段；缺失/空数组/结构非法返回 null，由调用方回退 legacyParts
 * 保留正文与工具段（不按聚合字段重建工具顺序）。合法的 text/reasoning 段缺 text 或为 null/非字符串
 * 时按空串处理，不因此废弃整条段序；seq/kind/tool 身份校验仍失败关闭。
 * `text` / `toolCalls` 只提供旧聚合字段的展示模板。归档裁剪后 segments 缺 reasoning 时，
 * 用该条目真实 `reasoningContent` 补回一个无精确时间/顺序证据的思考段；已有 reasoning 段不重复补。
 */
function orderedHistoryParts(item: AiHistoryMessage, fallback: MessagePart[]): MessagePart[] | null {
    if (!Array.isArray(item.segments) || item.segments.length === 0) {
        return null
    }
    const tools = new Map<string, ToolPart>()
    for (const part of fallback) {
        if (part.kind === 'tool') {
            tools.set(part.toolCallId, part)
        }
    }
    const usedTools = new Set<string>()
    const parts: MessagePart[] = []
    let previousSeq: string | null = null
    for (const segment of item.segments) {
        // 同一条 suspended 帧可携带多个工具段，因此 seq 允许相等，只拒绝倒序。
        const segmentSeq = seqIdentityOf(segment?.seq)
        if (segmentSeq === null || (previousSeq !== null && compareSeq(segmentSeq, previousSeq) < 0)) {
            return null
        }
        previousSeq = segmentSeq
        const persistentIdentity = typeof item.entryId === 'string' && item.entryId !== ''
            ? {entryId: item.entryId, seq: segmentSeq}
            : {}
        if (segment.kind === 'tool') {
            const id = segment.toolCallId
            const tool = typeof id === 'string' ? tools.get(id) : undefined
            if (!tool || usedTools.has(tool.toolCallId)) {
                return null
            }
            usedTools.add(tool.toolCallId)
            parts.push({...tool, ...persistentIdentity})
            continue
        }
        if (segment.kind !== 'text' && segment.kind !== 'reasoning') {
            return null
        }
        const template = fallback.find((part) => part.kind === segment.kind)
        parts.push({
            ...(template ?? {kind: segment.kind, text: '', streaming: false}),
            kind: segment.kind,
            text: typeof segment.text === 'string' ? segment.text : '',
            streaming: false,
            ...(segment.kind === 'reasoning' ? {
                startedAt: toSafeEpochMs(segment.startedAt) ?? undefined,
                endedAt: toSafeEpochMs(segment.endedAt) ?? undefined,
                lastFrameAt: toSafeEpochMs(segment.lastFrameAt) ?? undefined
            } : {}),
            ...persistentIdentity
        } as MessagePart)
    }
    const aggregateReasoning = fallback.find((part) => part.kind === 'reasoning')
    const hasReasoning = parts.some((part) => part.kind === 'reasoning')
    if (aggregateReasoning && !hasReasoning) {
        parts.unshift({...aggregateReasoning})
    }
    parts.forEach((part, seg) => {
        part.seg = seg
    })
    return parts
}

/**
 * T2a-D#2（C2）：帧/响应体 status（后端 PendingStatus 大写口径）→ pendingCall.status（小写展示态）。
 * 映射必须穷举后端经 `frontend_tool_result` / 409 响应体**实发**的 status：本函数是帧/响应体
 * status 到 pendingCall 终态的唯一翻译层，漏一支就会被 handler 的兜底（置 null）吞成"卡片消失"。
 * 导出仅为批3③b D9 防漂移一致性锁（表驱动单测与 parts.ts#frontendResultStatus 对账）。
 *
 * 防漂移注记：本表与
 * parts.ts `frontendResultStatus` 在实发交集七值上同映射；`CANCELLED` 的 run-cancel 依据注释见下。
 * 契约增量（skipped）：`SKIPPED` 显式登记为 null —— 它不经本表的翻译语义（skipped 段只由
 * tool_result 早分支落；409 里见到 SKIPPED 时该段已终态、无待收敛投影），
 * 两表同返回 null ⇒ 不构成新分叉，见 case 内注。
 */
export function frameStatusToPendingStatus(status: unknown): PendingToolCall['status'] | null {
    switch (status) {
        case 'FRONTEND_RESULT':
            return 'succeeded'
        case 'FRONTEND_CANCELLED':
            return 'cancelled'
        case 'CANCELLED':
            // run-cancel 路径实发值 —— ConfirmGate.cancel 把仍 PENDING 的条目标为
            // CANCELLED（reason=RUN_CANCELLED），SseChatEmitter#frontendToolResult 取 getStatus() 入帧。
            // 与 form-cancel 的 FRONTEND_CANCELLED 同收 cancelled 终态，两条取消路径不再分叉
            return 'cancelled'
        case 'REJECTED_ARGUMENTS':
            // 入参被 schema 安全闸拒绝的实发值
            // （SpToolCallingManager#rejectFrontendArguments，未挂起/未执行），语义同 REJECTED
            return 'rejected'
        case 'TIMEOUT':
            return 'expired'
        case 'REJECTED':
            return 'rejected'
        case 'BLOCKED':
            return 'blocked'
        case 'SKIPPED':
            // 契约增量（SKIPPED 一等状态）**不经本表**：SKIPPED 只由后端批次策略
            // （SpToolCallingManager#skipAsUpstreamFailed）经 **tool_result** 帧发出，段由 parts.ts 的
            // tool_result 早分支直接落 skipped（requiresAction=false ⇒ 无挂起投影）。
            // 本表只翻译 `frontend_tool_result` 帧与 409 响应体的 status：前者由 GF 提交/取消路径铸帧
            //（FRONTEND_RESULT / FRONTEND_CANCELLED），不含 SKIPPED；后者的 SKIPPED 只可能出现在
            // "该条目已被批策略跳过、又被重复回灌"的 409 里 —— 此时段已是 skipped 终态、无待收敛投影。
            // `PendingToolCall['status']` 也没有 skipped 成员（挂起卡态没有"已跳过"）。
            // 故显式返回 null：不收敛挂起投影、不误落成 pending/failed，且与 parts.ts#frontendResultStatus
            // 同映射（两表不产生新分叉）。
            return null
        default:
            return null
    }
}

/**
 * T2a-D#2：该 pendingCall.status 是否已是终态。集合**含** `cancelled` —— 本地乐观 cancelled
 * 也算终态：用户取消后同一 toolCallId 不应再被重新挂起，`frontend_tool_request` case 的入口
 * 守卫（`hasDecidedPendingResidue`）据此把后到的同 toolCallId 帧挡在**任何新挂起投影**之外，
 * 防"取消竞态重挂"成一张 filling 死卡。
 * 帧终态覆盖乐观 cancelled 属**写入路径**，两条路各自的口径：
 * - `frontend_tool_result` 帧路：`applyFrameToParts` 把乐观 cancelled 一并算作本地终态
 *   （first-wins），帧 status 只改非终态段；
 * - 非帧路（409 响应体 / 续收快照）：`applyFrontendToolTerminal` 仍按后端终态覆盖
 *   pending/cancelled 段。
 * 两者都与本函数的**入口拦截**语义互不冲突（入口拦截在 `frontend_tool_request` / `suspended`）。
 *
 * 批2（权威翻转）：入参同时接受段侧 `ToolRunStatus` —— 判据改读段（`hasDecidedPendingResidue`
 * 读 `part.status`），两个枚举的终态集合在这里取并集。
 *
 * 防漂移注记：本枚举（8 态：succeeded/rejected/blocked/expired/cancelled/
 * unknown/failed/skipped）与段侧 `localTerminal`（parts.ts 的 `frontend_tool_result` case 内）**同 8 态、无共享常量**
 * （parts.ts 不依赖 store 的纯函数层约束）——漂移由 frontend-tool-result-terminal.spec.ts
 * 的 D9 表驱动一致性锁兜底，不得为"消除重复"抽公共表。
 *
 * 集合纳入 `unknown` 和 `failed`（两者均为终态）—— 否则 unknown 段不被视为
 * 已决，重投帧可再次挂起（挂起卡复活）。
 * **保护面如实申报（不得写成"全覆盖"）**：两条帧路守卫（frontend_tool_request / suspended）
 * 均带 GENERATIVE_FORM_TOOL 前缀，故本扩充实际保护 = ①快照恢复路（restoreSuspendedSnapshot
 * 全条目）+ ②GF 帧路；**通用 FRONTEND 工具的重投帧现状不经本守卫**（handleFrame 直跑
 * runFrontendTool）—— 该缺口不属于本守卫的保护面。
 */
function isFrameDecidedPendingStatus(status: PendingToolCall['status'] | ToolRunStatus): boolean {
    return status === 'succeeded' || status === 'rejected' || status === 'blocked'
        || status === 'expired' || status === 'cancelled'
        || status === 'unknown' || status === 'failed' || status === 'skipped'
}

/**
 * 快照条目是否可重建为挂起卡。
 *
 * - `PENDING` + `kind === 'CONFIRM'`，或确实需要用户操作的 FRONTEND 条目；
 * - `req !== false`：`true` = 请求帧已发；**缺键 = 无法判定的遗留轮**——
 *   按可建处理，否则刷新后整轮从界面消失、输入框永久禁用。显式 `false`（同批请求帧
 *   还没轮到）不建卡，等实时帧到达（活轮行为不变）。
 * 自动前端工具不走挂起卡恢复：它们的后续请求帧仍由续收路径处理，不伪造等待确认。
 */
function isRestorablePendingEntry(entry: AiRunCurrentEntry): boolean {
    if (entry.entryStatus !== 'PENDING' || entry.req === false) {
        return false
    }
    if (entry.kind === 'CONFIRM') {
        return true
    }
    if (entry.kind !== 'FRONTEND') {
        return false
    }
    return entry.name === GENERATIVE_FORM_TOOL
        || UI_HANDOFF_TOOLS.has(entry.name)
}

/**
 * 快照条目是否证明「本轮仍在等**本页签**的动作」（= 服务端会按 park 收流）。
 *
 * <p>与 {@link isRestorablePendingEntry} 的分界：后者回答"能不能重建出一张可点的卡"，本函数回答
 * **连接语义**。自动前端工具（`navigate_to` 等）没有可重建的卡，但请求帧
 * 已发、后端正等这一条的回灌 —— 不算它，`resumeSnapshotStream` 就会按"无人在等"建连：服务端
 * park 收流后这条正常收尾被判成断流（误报"结果可能不完整"），且挂起态被判成空闲。
 *
 * <p>`req !== true` 不计入：请求帧还没发（或旧载荷缺键）时后端可能仍在跑工具，此时的断流要保留
 * 自动重连（sse 的 `awaitingInput` 会关掉重连）。BACKEND 条目后端直接执行，同样不计入。
 */
function isAwaitingClientEntry(entry: AiRunCurrentEntry): boolean {
    return entry.entryStatus === 'PENDING' && typeof entry.req === 'boolean' && entry.req && entry.kind !== 'BACKEND'
}

/** 待决条目按 batchIndex 排序（缺失排后，保持其余稳定序）。 */
function sortedPendingEntries(entries: readonly AiRunCurrentEntry[]): AiRunCurrentEntry[] {
    return entries
        .filter((entry) => entry.entryStatus === 'PENDING')
        .sort((left, right) => {
            const leftKnown = typeof left.batchIndex === 'number' && Number.isInteger(left.batchIndex)
            const rightKnown = typeof right.batchIndex === 'number' && Number.isInteger(right.batchIndex)
            if (leftKnown && rightKnown) {
                return (left.batchIndex as number) - (right.batchIndex as number)
            }
            return leftKnown ? -1 : rightKnown ? 1 : 0
        })
}

/**
 * AI 可视可操作专项：上传入口的定位（显式 ref 优先，否则取区域声明的 `uploadEntry`）。
 *
 * 只在**已注册区域**里找：区域未注册 = 该页没有上传入口（不可见即不可操作）。
 */
function resolveUploadRegion(refArg: string | null): { region: AiRegion; entry: string } | null {
    if (refArg) {
        const hit = resolveAiRef(refArg)
        if (hit) {
            return {region: hit.region, entry: refArg}
        }
    }
    for (const region of listAiRegions()) {
        if (region.uploadEntry) {
            return {region, entry: region.uploadEntry}
        }
    }
    return null
}

/**
 * 上传交接的两种"交不出去"人话原因（**模型侧单语串，按 C5 红线留源码**）。
 *
 * 三处共用同一份字面量（建卡闸 / 卡面已 missing 时的 choose / 选文件期间区域消失），
 * 避免同一句话在三处漂移；`check-i18n-residue` 按文件计行，提取成常量不增残留。
 */
const UPLOAD_NO_REGION_TEXT = (): string => translate('ai.notice.uploadNoRegion')
const UPLOAD_READONLY_TEXT = (): string => translate('ai.notice.uploadReadonly')

/** 高亮上传入口（失败不影响交接主流程：高亮是"引导"，不是前提）。 */
function highlightUploadEntry(ref: string): void {
    try {
        // 落点来自已注册区域（`resolveUploadRegion`），按内部受信调用执行，区域/元素围栏照旧。
        aiHighlight({ref, epoch: currentAiEpoch()}, true)
    } catch (error) {
        logCaughtError(error, 'stores/ai.ts:3400')
        // 高亮失败不改变交接三态（用户仍能在对话里点「选择文件」）
    }
}

/** 通知槽的写入面（store 的 `this` 只暴露这四个字段时即可调用）。 */
interface NoticeSink {
    notice: string | null
    noticeCode: string | null
    noticeArgs: Record<string, string | number> | null
    noticeSeverity: NoticeSeverity
}

/**
 * 本地模板通知的默认级别（AR-13）：在**写入时**定级并随通知保存。
 * 未列出的模板退化为 `info`；不要在这里读 `lastRoundOutcome`。
 */
const NOTICE_SEVERITY: Readonly<Record<string, NoticeSeverity>> = {
    'ai.notice.sendFailed': 'error',
    'ai.notice.chatRequestFailed': 'error',
    'ai.notice.turnError': 'error',
    'ai.notice.poolSaturated': 'error',
    'ai.notice.poolSaturatedWithSize': 'error',
    'ai.notice.aiDisabled': 'error',
    'ai.notice.keyMissing': 'error',
    'ai.notice.keyUnreadable': 'error',
    'ai.notice.noModelConfigured': 'error',
    'ai.notice.redisUnavailable': 'error',
    'ai.notice.missingRunId': 'error',
    'ai.notice.decisionFailed': 'error',
    'ai.notice.toolSubmitFailed': 'error',
    'ai.notice.formRejected': 'error',
    'ai.notice.formSubmitFailed': 'error',
    'ai.notice.formSubmitFailedPlain': 'error',
    'ai.notice.formCancelFailed': 'error',
    'ai.notice.uploadReceiveFailed': 'error',
    'ai.notice.networkError': 'error',
    'ai.notice.historyEarlierFailed': 'error',
    'ai.notice.healthProbeFailed': 'warning',
    'ai.notice.sessionPurged': 'warning',
    'ai.notice.conversationVersionStopped': 'warning',
    'ai.notice.decisionPending': 'warning',
    'ai.notice.runExpired': 'warning',
    'ai.notice.decisionSubmitting': 'warning',
    'ai.notice.decisionIdempotent': 'warning',
    'ai.notice.staleConfirmCard': 'warning',
    'ai.notice.formSubmittedElsewhere': 'warning',
    'ai.notice.formResultTooLarge': 'warning',
    'ai.notice.formResultTooLargeRejected': 'warning',
    'ai.notice.uploadNoRegion': 'warning',
    'ai.notice.uploadPickerUnsupported': 'warning',
    'ai.notice.uploadPickerCancelled': 'warning',
    'ai.notice.uploadPickerFailed': 'warning',
    'ai.notice.uploadNoFile': 'warning',
    'ai.notice.noPendingDecision': 'warning',
    'ai.notice.toolTerminal': 'warning',
    'ai.notice.toolAlreadySubmitted': 'warning',
    // 镜像写盘失败（配额已满 / 隐私模式）是刷新恢复的降级事实，按 warning 提示一次。
    [MIRROR_STORAGE_NOTICE]: 'warning'
}

/** 陈旧确认卡：码 → 人话 key。只收"后端已无该条目"的码（见 {@link GateStaleCode}）。 */
const STALE_GATE_NOTICE: Readonly<Partial<Record<GateStaleCode, string>>> = {
    UNKNOWN_TOOL_CALL: 'ai.notice.staleConfirmCard',
    UNKNOWN_RUN: 'ai.notice.staleConfirmCard'
}

/** 码在陈旧表里 ⇒ 返回人话 key；否则 null（仍按可重试失败处理）。 */
function staleGateNoticeKey(code: string): string | null {
    return STALE_GATE_NOTICE[code as GateStaleCode] ?? null
}

function noticeSeverityOf(code: string): NoticeSeverity {
    return NOTICE_SEVERITY[code] ?? 'info'
}

/**
 * 写一条**本地模板**通知：`code` = locale key（`ai.notice.*`），`args` = 命名插值。
 *
 * <p>
 * 同时落一份**设定时刻**的译文到 `notice` —— 既有消费方（单槽字符串断言 / 面板以外的读点）
 * 不必改；结构化形态才是渲染与切语言的依据（见 store 的 `noticeText` getter）。
 * 级别随本次写入落 `noticeSeverity`，调用方可用第四参覆盖默认表。
 */
function setNotice(
    sink: NoticeSink,
    code: string,
    args: Record<string, string | number> = {},
    severity: NoticeSeverity = noticeSeverityOf(code)
): void {
    if (sink.notice !== null && sink.noticeSeverity === 'error' && severity === 'info') {
        return
    }
    sink.noticeCode = code
    sink.noticeArgs = args
    sink.noticeSeverity = severity
    sink.notice = translate(code, args)
}

/**
 * 写一条**原文**通知：后端 `message`（中文兜底，设计稿 §3.5）与测试注入走这里。
 *
 * 不翻译、不带 code —— 原文是数据不是文案（C5 同口径）。级别默认 info，调用方可按现场覆盖。
 */
function setRawNotice(sink: NoticeSink, text: string, severity: NoticeSeverity = 'info'): void {
    if (sink.notice !== null && sink.noticeSeverity === 'error' && severity === 'info') {
        return
    }
    sink.noticeCode = null
    sink.noticeArgs = null
    sink.noticeSeverity = severity
    sink.notice = text
}

/** 清空通知槽（code / args / 级别一并清，否则 getter 会把旧模板重新翻出来）。 */
function clearNotice(sink: NoticeSink): void {
    sink.noticeCode = null
    sink.noticeArgs = null
    sink.noticeSeverity = 'info'
    sink.notice = null
}

/**
 * 精确清理旧会话的浏览器残留（服务端 `clientCleanup` 的唯一消费点）。
 *
 * <p>只删两处：<b>该会话**当前身份**的镜像键</b>（响应值必须与期望键一致，否则回落期望键，
 * 防止服务端字段异常删到别的键）与<b>枚举到的</b> `draftToolCallIds` 对应草稿键（由
 * `clearFormDraft` 固定拼 `cm.ai.form.draft.<id>`）。本函数**不做**前缀扫描、更不
 * `sessionStorage.clear()`：同一页签可能已换到新会话，业务状态也在同一 sessionStorage 里。
 * 整份清空只有复制页签确认那一条路径（{@link clearDuplicatedTabStorage}）；换会话留下的孤儿
 * 草稿键由 {@link useAiStore.pruneOrphanFormDrafts} 按前缀 + 在场白名单清（同样不是 clear）。
 *
 * <p>响应缺字段时仍清该会话镜像；草稿只在有 id 时清（当前活动表单已由
 * `adoptFreshSession` 的 `dropActiveForm` 清掉，孤儿键也已由同处的 prune 收口）。
 * 旧形 `ai-mirror:<sid>` 键不再参与双删：当前契约只写身份键。
 */
function cleanupSessionLocalArtifacts(
    sessionId: string,
    payload: SessionPurgeResponse | null,
    identity: AiIdentity | null = currentAiIdentity()
): void {
    const cleanup = payload?.clientCleanup
    // 无身份 = 没有镜像键可清：草稿清理由下方按 toolCallId 的固定入口处理。
    if (identity !== null) {
        const expectedMirror = mirrorStorageKey(sessionId, identity)
        const mirrorKey = cleanup?.mirrorKey === expectedMirror ? cleanup.mirrorKey : expectedMirror
        try {
            sessionStorage.removeItem(mirrorKey)
        } catch (error) {
            logCaughtError(error, 'stores/ai.ts:3555')
            // 隐私模式/存储被禁用：清不掉不影响主流程（新会话已换 id）
        }
    }
    // 草稿键按**当前身份**拼；身份在销毁回包前已切换 ⇒ 一个都不清（那是新身份的草稿）。
    // 无身份 = 没有草稿键形可清（不猜别人的键）。
    if (identity === null || !isSameIdentity(identity, currentAiIdentity())) {
        return
    }
    const draftIds = Array.isArray(cleanup?.draftToolCallIds) ? cleanup.draftToolCallIds : []
    // clientCleanup 的新键形由后端给出（`cm.ai.form.draft.<tenant>:<user>.`）；前端按契约同时
    // 认自己的身份前缀与后端给的 draftPrefix（两者一致时就是同一个键），多清一次也不会误删 ——
    // 两个键都带同一身份指纹，且 id 来自本会话的清理清单。
    const serverPrefix = typeof cleanup?.draftPrefix === 'string' && cleanup.draftPrefix.startsWith(FORM_DRAFT_PREFIX)
        ? cleanup.draftPrefix
        : null
    for (const toolCallId of draftIds) {
        if (typeof toolCallId === 'string' && toolCallId.length > 0) {
            clearFormDraft(toolCallId)
            clearFormRejection(toolCallId)
            if (serverPrefix !== null) {
                try {
                    sessionStorage.removeItem(`${serverPrefix}${toolCallId}`)
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:3575')
                    // 隐私模式/存储被禁用：忽略
                }
            }
        }
    }
}

interface ResetSessionGate {
    key: string
    fingerprint: string
    task: Promise<void>
}

let resetSessionGate: ResetSessionGate | null = null
const sessionPurgeTasks = new Map<string, Promise<void>>()

function sessionResetKey(sessionId: string, identity: AiIdentity | null): string {
    return `${identity === null ? '' : identityFingerprint(identity)}:${sessionId}`
}

function purgeSession(sessionId: string, identity: AiIdentity | null): Promise<void> {
    if (sessionId === '') {
        return Promise.resolve()
    }
    const key = sessionResetKey(sessionId, identity)
    const existing = sessionPurgeTasks.get(key)
    if (existing) {
        return existing
    }
    const task = (async (): Promise<void> => {
        try {
            const purge = await aiApi.deleteHistory(sessionId, {headers: identityHeaders(identity)})
            cleanupSessionLocalArtifacts(sessionId, purge, identity)
            clearFrontendToolJournals(sessionId, identity)
            clearStoppedRuns(sessionId, identity)
        } catch (error) {
            logCaughtError(error, 'stores/ai.ts:3611')
            cleanupSessionLocalArtifacts(sessionId, null, identity)
            clearFrontendToolJournals(sessionId, identity)
            clearStoppedRuns(sessionId, identity)
        }
    })()
    const tracked = task.finally(() => {
        if (sessionPurgeTasks.get(key) === tracked) {
            sessionPurgeTasks.delete(key)
        }
    })
    sessionPurgeTasks.set(key, tracked)
    return tracked
}

/** 选择卡提交后的只读同步：有界确认次数与间隔（后端结算可能晚于回灌受理）。 */
const SELECTION_SYNC_ATTEMPTS = 4
const SELECTION_SYNC_RETRY_MS = 150

/**
 * 选择同步的提交代次（按身份 + 会话 + 任务作用域隔离）。
 *
 * <p>同一任务连续两次提交时，两次只读 GET 可能乱序返回；没有 fence 时旧响应会最后写入、
 * 覆盖用户更新的选择。代次键只由**会话身份 + 会话号 + taskId** 组成，A 任务的提交不会
 * 取消 B 任务仍为最新的同步；不同会话/身份各记各的。代次按全局单调序号发放，键内比较。
 *
 * <p>有界：最多保留 {@link SELECTION_SYNC_FENCE_LIMIT} 个键，超出按插入序淘汰最旧；
 * 会话/身份切换在 {@link clearSelectionSyncFences} 的现有清理点整体释放。
 */
const SELECTION_SYNC_FENCE_LIMIT = 16
let selectionSyncFenceSeq = 0
const selectionSyncFences = new Map<string, number>()

interface SelectionSyncFence {
    key: string
    generation: number
}

function selectionSyncFenceKey(identity: AiIdentity | null, sessionId: string, taskId: string): string {
    // JSON 数组作键：三段互相不拼接歧义，且不含控制字符。
    return JSON.stringify([identity === null ? '' : identityFingerprint(identity), sessionId, taskId])
}

/** 为一次新的选择提交签发代次（同键覆盖为最新；Map 超限淘汰最旧）。 */
function issueSelectionSyncFence(
    identity: AiIdentity | null,
    sessionId: string,
    taskId: string
): SelectionSyncFence {
    const key = selectionSyncFenceKey(identity, sessionId, taskId)
    const generation = ++selectionSyncFenceSeq
    selectionSyncFences.set(key, generation)
    if (selectionSyncFences.size > SELECTION_SYNC_FENCE_LIMIT) {
        const oldest = selectionSyncFences.keys().next()
        if (typeof oldest.done !== 'boolean' || !oldest.done) {
            selectionSyncFences.delete(oldest.value!)
        }
    }
    return {key, generation}
}

function isSelectionSyncFenceCurrent(fence: SelectionSyncFence): boolean {
    return selectionSyncFences.get(fence.key) === fence.generation
}

/** 会话/身份切换的清理点：旧会话的选择同步不再有任何落点。 */
function clearSelectionSyncFences(): void {
    selectionSyncFences.clear()
}

function isSameCodeSet(left: readonly string[], right: ReadonlySet<string>): boolean {
    return left.length === right.size && left.every((code) => right.has(code))
}

/**
 * 回灌回包里的权威任务（后端 GF 结算链直接写 `TaskService.selectDefs` 后返回）。
 *
 * <p>字段名以当前后端为准；未见任务体时返回 null，调用方回落一次**只读**任务详情刷新，
 * 绝不再发一次选择保存。
 */
function authoritativeTaskFromAck(ack: unknown, forTask: string): Task | null {
    if (!isObjectLike(ack)) {
        return null
    }
    const record = ack as Record<string, unknown>
    for (const key of ['task', 'savedTask', 'taskDetail']) {
        const candidate = record[key]
        if (!isObjectLike(candidate)) {
            continue
        }
        const task = candidate as {id?: unknown; items?: unknown}
        if (!Array.isArray(task.items)) {
            continue
        }
        const id = toTaskIdText(task.id)
        if (id === null || id === forTask) {
            return candidate as Task
        }
    }
    return null
}

export const useAiStore = defineStore('ai', {
    state: () => ({
        ...initialSessionBoot(),
        /** 页签内 taskId → sessionId 映射（同步持久化到本页签 sessionStorage，刷新经探活+历史恢复） */
        taskSessions: readPersistedTaskSessions(currentAiIdentity()),
        /** 任务会话操作代次：并发切换时迟到的发号/恢复不得覆盖较新的任务绑定 */
        taskSessionOp: 0,
        /** create_task 成功后登记的"创建会话来源"：绑定新任务时保留当前会话承接创建流程 */
        pendingCreatedTask: null as { taskId: string; sessionId: string; identityFingerprint: string } | null,
        /** 当前页签选中的租户/用户（null = 尚未接入目录：不建会话键、不发 AI 请求）。 */
        identity: currentAiIdentity() as AiIdentity | null,
        /** 当前会话归属的身份（换身份/换会话时更新；镜像写入据此拒绝跨身份落盘）。 */
        sessionIdentity: currentAiIdentity() as AiIdentity | null,
        /** `GET /api/ai/tenants` 的目录（少量预置租户，不做循环处理）。 */
        tenantDirectory: [] as TenantUsersEntry[],
        /** 目录加载态：`unavailable` = 身份功能不可用（面板横幅 + 发送禁用 + 可重试），不得静默降级。 */
        directoryStatus: 'idle' as 'idle' | 'loading' | 'ready' | 'unavailable',
        /** 目录加载失败（面板提示）。 */
        directoryError: null as string | null,
        /**
         * 发号失败：只在**确实失败**时置位，横幅据此显示；发号中只是
         * `isSessionReady=false`，不再闪红条。成功后立即清除。
         */
        sessionIssueFailed: false,
        /**
         * 本页签的会话所有权角色（RC-4）：'unknown' = 尚未判定；'owner' = 本页签持有会话锁；
         * 'duplicate' = 由复制产生、已就地换新会话且**尚未**接手原会话（让渡判据）；
         * 'unsupported' = 环境无 Web Locks，按恢复处理（终态）。
         */
        tabOwnership: 'unknown' as TabOwnership,
        /** AI 面板是否展开（裁剪性：收起后业务照常；同源布局偏好，刷新及其他页签保持用户选择） */
        expanded: canInitExpanded(),
        messages: [] as ChatMessage[],
        composerDraft: '',
        composerDraftOwnerKey: null as string | null,
        composerDraftHydrated: false,
        composerDraftMirrorRead: false,
        composerDraftDirty: false,
        /** 是否有轮次在进行 */
        loading: false,
        /** 当前轮 runId（来自 start 帧） */
        activeRunId: null as string | null,
        /**
         * 本轮运行态（Redis 24h 滑动保留期）的**只读**寿命锚点。
         *
         * <p>只在 `GET /api/ai/runs/current` 明确给出 `snapshotRemainingMs` 时落值（服务端
         * `PTTL(ai:run:<runId>)` 的权威推导）。前端不拿 24h 常量另算一套：卡面只按
         * "收到时刻 + 剩余毫秒"递减，到期后转「已失效 + 可达出口」。
         * `null` = 未知（旧后端 / 键刚过期 / 无锚点）——此时不显示时间，也不猜测。
         */
        runExpiry: null as RunExpiryAnchor | null,
        /** 是否处于挂起等待（suspended / confirm_request 帧口径） */
        suspended: false,
        /** 连接/降级提示（断流、重连、池饱和、无 key 等） */
        notice: null as string | null,
        /**
         * 通知槽的结构化形态：`code` = locale key、`args` = 命名插值。
         * 只有经过 {@link setNotice} 写入的通知才有（本地模板），后端 `message` 原文与测试注入走
         * `notice` 裸串、这两个字段为 null。渲染层以 code 为准重译（切语言即变），`notice` 只是**设定时**
         * 的语言快照（既有断言与「单槽纯字符串」消费方仍可读）。
         */
        noticeCode: null as string | null,
        noticeArgs: null as Record<string, string | number> | null,
        /**
         * 通知槽级别（AR-13）：与 `notice` 同时写入、同时清空。
         * 渲染层只认这个字段，**不**读 `lastRoundOutcome` —— 后者是轮次状态，不是通知属性。
         */
        noticeSeverity: 'info' as NoticeSeverity,
        /**
         * S2：停止请求在途（按钮「停止中」disabled；`stop()` 幂等）。
         * 只由 `stop()` 置位/复位，其它地方不得改写。
         */
        stopping: false,
        /** 503 挂起池饱和现场 */
        poolSaturated: null as SuspendPoolSaturated | null,
        /** AI 可用性 */
        health: null as AiHealth | null,
        healthError: null as string | null,
        /** 历史对账是否完成（UI 可用它做骨架屏） */
        historyLoaded: false,
        /** 分页：本页已加载窗口之前还有更早的展示历史（`/history.hasMore`）。 */
        historyHasMore: false,
        /** 分页：当前窗口在服务端条目列表中的起始下标（0 = 已到最早）。 */
        historyOffset: 0,
        /** 分页：服务端条目总数（最近一次 `/history` 的 `total`）。 */
        historyTotal: 0,
        /** 分页：`loadEarlierHistory` 在途（入口置 disabled，防重复请求）。 */
        historyPageLoading: false,
        /** 分页：最近一次 `/history.events`（加载更早页后按同一批事件再补一轮节点，幂等）。 */
        historyEvents: [] as AiHistoryCompactionEvent[],
        /**
         * 分页：当前窗口的**原始条目**（旧→新，含 TOOL 条目）。
         * 「加载更早」把它作为跨页配对的附加窗口：页边界切开的 toolCall / TOOL 响应按 id 回填，
         * 而不是按名字猜（见 {@link buildHistoryMessages} 的 `pairingEntries`）。
         */
        historyWindowEntries: markRaw([]) as AiHistoryMessage[],
        /** 稳定向前游标与首屏版本；加载更早期间首屏刷新会使旧响应作废。 */
        historyNextCursor: null as string | null,
        historyRevision: '',
        /**
         * B4：最近一次**已提交**压缩事实的 eventId（`context{committed:true,eventId}`）。
         * 供面板把「压缩完成」播报绑定到真实提交事实，而不是紫色退场（未提交/失败/停止也会退场）。
         */
        lastCommittedCompactionEventId: null as string | null,
        /**
         * 本轮是否已被用户停止。
         * 只由 `stop()` 置位；复位点仅限「**新连接**建立处」—— `send()` / `reattachActive()` /
         * `resumeSnapshotStream()`（新连接 ≠ 被停止的那条连接）—— 与 `resetSession()`。
         * 自动恢复出口（`restoreInFlightRound` / `notePreparingState` / 两个接管入口的入口守卫）
         * **不得**对被停止的轮复位它：那是"把已停的轮接回来"，不是新连接。
         * 用途**仅限**抑制"主动停止轮"的断流提示 —— abort 会让 `onClose(terminal=false)` 到达，
         * 那是停止的正常收尾而非断流。新增调用方直接改写它会稀释该语义，请勿在其它地方置位。
         */
        stopped: false,
        /** 缺 done/error 终帧的内部事实；仅最终收尾发布到 manualRecovery。 */
        streamInterrupted: false,
        /**
         * 最近一轮结局（内存态，不进镜像/持久化）；unconfirmed 在自动对账期间同样只作内部事实，
         * 用于抑制继续入口，耗尽后才发布手动恢复。
         */
        lastRoundOutcome: 'ok' as 'ok' | 'error' | 'interrupted' | 'cancelled' | 'unconfirmed',
        /** 最近一次 ui_event 分发结果（AI 驱动工作区的回执展示） */
        lastUiEventResult: null as { event: string; handled: boolean; message: string } | null,
        /**
         * GF-B（DC-15）：当前待填写的生成式表单（generative_form 特判挂起，等用户填写）。
         * 不进镜像：刷新后由 pendingCall 的 expired 降级与后端超时收敛。
         *
         * <p><b>同一时刻只有一个活动表单</b>。同批到达的第二张及以后进 {@link queuedForms}，
         * 第一张结算（提交 / 取消 / 失败）后按到达序补上 —— 不覆盖、不丢弃、不留死卡。
         */
        activeForm: null as ActiveGenerativeForm | null,
        /**
         * 同批后续表单的排队态（**到达序**；只留在内存，草稿在 sessionStorage 按 toolCallId 存）。
         *
         * <p>为什么排队而不是拒绝第二张：实时路径若是单槽覆盖 ⇒ 第二张连同用户可能看到的信息
         * 一起消失；排队等于**让实时路径与恢复路径同构**。不提供"批量一次提交"：仍逐张确认（HITL 语义）。
         */
        queuedForms: [] as QueuedGenerativeForm[],

        /**
         * 未提交草稿的**只读展示副本**（toolCallId → values）。
         *
         * <p>停止/显式取消/队列取消/过期收口把用户已填值从这里保留下来，供只读卡继续展示；
         * 它**不是**提交值（永不写入 `submittedValues`、不参与已提交判断），提交成功或换会话即清。
         */
        unsubmittedFormValues: {} as Record<string, Record<string, unknown>>,

        /** 会话过期的本地展示状态（仅本页签；不持久化、不跨页签共享）。 */
        sessionExpiryState: 'unknown' as 'unknown' | 'alive' | 'expired' | 'purged',
        /** 对话主版本停止的独立只读状态（仅内存，不持久化；仅显式新建会话时复位）。 */
        versionStopped: false,
        /** 被动检查发现过期后的单条提示（本页签按会话去重；不持久化、不跨页签共享）。 */
        sessionExpiryPrompted: [] as string[],
        /**
         * 快照恢复时**尚未呈现**的同批待决条目。
         *
         * 串行呈现与实时路径一致（一次只出一张卡）：刷新恢复只建第一张，其余按快照顺序排在这里，
         * 当前卡决完后由 {@link revealNextRestoredPendingCard} 就地补下一张。只活在内存、不落镜像，
         * 换会话 / 起新轮 / 停止即清空。
         */
        restoredPendingQueue: [] as AiRunCurrentEntry[],
        /**
         * AI 可视可操作专项：上传交接的活动态（设计稿 §3.9）。
         *
         * 交接只依赖「页面入口是否还在」，刷新后仍可继续（`status` 由区域是否仍注册决定）。
         * 不进镜像：`toolCallId/runId/ref` 足够重建，卡渲染时再判区域。
         */
        activeUploadHandoff: null as ActiveUploadHandoff | null,
        /** 界面原语的一次性播报（面板 `aria-live` 区消费）。 */
        uiAnnouncement: null as string | null,
        /**
         * 已收到的最大帧序号（DC-14 T6）：reattach 时回传，服务端只补增量。
         * 按 runId 记录 —— 换轮次（新 runId）即从零开始，不跨轮混用序号。
         */
        runSeq: {} as Record<string, string>,
        /**
         * 批4④ A5'/D4：折叠块展开态（**会话内内存态**：不进镜像、不做 sessionStorage）。
         * 三态（D-C6）：true = 显式展开 / false = 显式收起 / 键缺省（undefined）= 未触碰 ——
         * 自动逻辑（isDefaultExpanded）只作用于未触碰组；requiresAction 组强制展开（isBlockExpanded，
         * 手动收起不生效）。resetSession / 新建会话须清空（防跨会话串味）。
         */
        expandedBlocks: {} as Record<string, boolean>,
        /**
         * 确认门提交态（同 toolCallId 最多提交一次）。
         * 进表 = 点击批准/拒绝的同一刻；出表 = 结局帧 / 权威校正 / 提交失败回退。
         */
        gateSubmissions: {} as Record<string, GateSubmission>,
        /**
         * 上下文占用（上下文专项批①）：`done.context` 的逐轮快照 + 端点重建的摘要。
         *
         * 更新口径（C-36）：**只在 `done` 帧与历史恢复的端点重建时**写 —— 流式中不跳动
         * （半轮的真值是半轮的，拿它刷新进度条会让读者把"正在变大"误读成"要爆了"）。
         * 七项明细随 ContextPopover 一并退场；ContextPill 只消费本摘要。
         */
        contextUsage: null as ContextUsage | null,
        /**
         * 快照未建的"准备中"现场（可重试，不是错误、不是"轮不存在"）。
         * `null` = 当前没有该阶段。
         */
        preparingRun: null as AiPreparingRun | null,
        /** 历史/快照失败的内部台账；自动恢复期间不直接用于用户提示。 */
        historyError: null as AiLoadErrorView | null,
        currentError: null as AiLoadErrorView | null,
        /** 恢复完整性内部台账；仅 archive-window 永久缺帧可发布到 manualRecovery。 */
        recoveryGap: null as AiRecoveryGap | null,
        /** 自动恢复耗尽或永久缺口确定后，发布给面板唯一错误条的视图。 */
        manualRecovery: null as AiManualRecoveryView | null,
        /**
         * 恢复/续收进行中（面板据此显示中性的"正在恢复"而不是普通生成中，
         * 也用于 `runPhase` 四态判定）。只由 loadHistory 与"回到进行中的回答"置位。
         */
        restoringRecovery: false,
        /**
         * 409 `SESSION_BUSY` 回执里可手动指回的进行中轮。
         *
         * <p>**只作动作入参**：面板给"回到进行中的回答"入口，`runId` 绝不进用户可见文本；
         * store 不自动重挂、不轮询。持有者不可知（`unknown=true`）时为 null。
         */
        busyRun: null as AiBusyRunRef | null,
        /**
         * O02：本端已经**发出停止**的那一轮（`stop()` 同步置位）。
         *
         * <p>停止与它的传播之间存在窗口：窗口里后端仍可能回 409 指回这一轮。那是对"停止尚未
         * 传播"的残影，不是"上一轮仍在进行中" —— 见 {@link isAuthoritativeBusyRun}。
         * runId 每轮唯一，故置位后无需回收（换会话时随现场清空）。
         *
         * <p>同时是**刷新后的 run 级停止墓碑**（随镜像持久化，见 {@link AiSessionMirror.stoppedRunId}）：
         * cancel 请求可能因后端不可达而失败 —— 刷新后权威快照仍指向这一轮时，恢复面不得自动接回，
         * 只在既有取消通道上有界静默补一次取消。
         */
        stoppedRunId: null as string | null,
        /**
         * 当前轮的客户端请求 id（停止闭环 additive，随镜像持久化）。
         *
         * <p>在 /chat 发送**之前**生成并写镜像：新一轮在 start 帧之前停止、随后刷新时，本端从未拿到
         * runId；刷新后用它与后端映射精确取消这一轮（run 尚未创建则留取消墓碑）。**不是 runId**，
         * 不能用来指定别人的轮。生命周期：`start` 帧**不清理**（同一轮后续停止/刷新仍要用它）；
         * `done` / `error` 终态、新发送、换会话清空；旧镜像缺省 null。
         */
        pendingClientRequestId: null as string | null,
        /**
         * 该 {@link pendingClientRequestId} 是否已被本端停止（随镜像持久化）。
         *
         * <p>只由 `stop()` 置 true；新发送/终态/换会话清 false。刷新恢复只在为 true 时按 id 补取消
         * 并拒绝自动重挂 —— 正常运行的轮次不受影响。
         */
        clientRequestStopped: false,
        /**
         * **start 帧之前就停止**的会话停止意向（`stop()` 在 runId 未知时置位）。
         *
         * <p>为什么需要：runId 只由 start 帧给出。若 runId 为空时只做本地收敛、**不发 cancel**
         * —— 后端那一轮继续跑（工具副作用、记忆写入），用户却以为已停。
         *
         * <p>`stop()` 此时**不得 abort 初始 /chat 传输** —— 否则 start 帧永远到不了，
         * "拿到 runId 再补 cancel"就成了不可达的假绿。传输留着，start 到达即按 runId 精确补 cancel，
         * 随后再关掉本地连接。`transport` 就是这条要等的连接（同时用作"意向失效"的判据）。
         *
         * <p>生命周期：自身 start 到达并补 cancel ⇒ 消耗；自身传输收尾仍无 start ⇒ 作废；
         * 超过 {@link STOP_INTENT_TTL_MS} ⇒ 作废。**不同宿主的 start（新轮）不清除意向** —— 被停轮
         * 的 start 可能稍后才从自己的传输到达，届时仍要精确补 cancel。真正的等待登记按**传输**
         * 保存在模块级 Map（切身份 / 换会话后仍有效，改成"只取消"）；本字段只是当前传输的指针。
         * **不再拿 409 猜归属**：会话级 409 的 runId 无法证明是本端被停的那一轮（可能是另一页签的新轮），
         * 猜着取消会误杀别人的轮。
         */
        stopIntent: null as {
            hostMessageId: string | null
            at: number
            transport: AbortController | null
        } | null,
        /**
         * M08：当前**活动续收连接**所在的 runId（single-flight 登记位，null = 没有活动连接）。
         *
         * <p>与 `currentAbort` 一起判活（{@link hasLiveRunStream}）：同一 runId 只允许一条 SSE，
         * 后到的恢复入口并入现连接，不新建 —— 否则 `reattachActive` 与 `resumeSnapshotStream`
         * 各起一条（全量回放 + 增量续收并存），连接与重连预算都翻倍。
         */
        activeStreamRunId: null as string | null,
        /**
         * M08：上面那条活动连接是否**按"挂起等待"语义**建立的（服务端送达请求帧后会主动收流）。
         *
         * <p>这类连接不会带来决策之后的续跑帧 —— 决策送达时必须**重连**（既有 B1 口径），
         * 所以它不参与 single-flight 的"并入"（否则续流会被静默吞掉）。判据见 {@link resumeSnapshotStream}。
         */
        activeStreamParked: false,
        /**
         * M08-R2：按 runId 固化的**续流驱动**（所有权 + 已消耗预算）。
         *
         * <p>与 {@link activeStreamRunId} 的分工：后者只描述"此刻有一条连接活着"，连接一断就清；
         * 本记录描述"这个 run 由谁驱动、还剩几份预算"，**跨连接存活期**有效（连接存活 / 退避 /
         * 重连都属于同一次驱动）。记录只在终态 / 停止 / 换会话 / 显式动作时删除 —— 见
         * {@link acquireRunStreamDrive} / {@link settleRunStreamDrive} / {@link restartRunStreamDrive}。
         */
        streamDrives: {} as Record<string, RunStreamDrive>,
        /**
         * 共用**有界自动恢复**的已用次数（按类别）。
         *
         * <p>不落镜像、不进持久面：它只描述"这一次现场里自动恢复试了几次"。换会话 / 停止 /
         * 新发送 / 用户手动重试都清零或作废（见 {@link resetAutoRecovery}）。
         */
        autoRecoveryUsed: {} as Partial<Record<AutoRecoveryKind, number>>
    }),

    getters: {
        /**
         * 会话就绪（后端已发号）。`false` 时**任何** AI 请求都不得发出 ——
         * 这是"不发空 id"的引导门只读标志（真正的闸在 `ensureSession()`）。
         */
        isSessionReady(state): boolean {
            return state.sessionId !== ''
        },
        /** 当前待处理（待确认 / 待前端执行）的工具调用。 */
        pendingToolCall(state): PendingToolCall | null {
            for (let i = state.messages.length - 1; i >= 0; i -= 1) {
                const message = state.messages[i]
                if (!message) {
                    continue
                }
                if (message.role === 'assistant' && message.pendingCall) {
                    // T2a-D#2（C3）：非 pending 终态（含旧镜像残留）按终态展示、跳过继续向前扫，
                    // 不得提前短路（否则会漏掉更早消息里真正 pending 的调用）
                    if (message.pendingCall.status === 'pending') {
                        return message.pendingCall
                    }
                }
            }
            return null
        },
        /** 需要人工放行的确认门（DANGER 工具）。 */
        pendingConfirm(): PendingToolCall | null {
            const pending = this.pendingToolCall as PendingToolCall | null
            return pending && pending.kind === 'CONFIRM' ? pending : null
        },
        /**
         * 全部待人工放行的确认门段 —— 同一消息可有多张确认卡（多闸门并存），
         * 逐段扫描、不用 `pendingCall` 单槽（调研 §3.9 ③：审批身份按卡片而非全局槽）。
         */
        pendingConfirms(state): ToolPart[] {
            const result: ToolPart[] = []
            for (const message of state.messages) {
                for (const part of message.parts) {
                    if (part.kind !== 'tool') {
                        continue
                    }
                    if (part.kind2 === 'CONFIRM' && part.requiresAction && part.status === 'pending') {
                        result.push(part)
                    }
                }
            }
            return result
        },
        /** AI 侧是否可用（无 key / 无 Redis 时降级提示）。 */
        isAvailable(state): boolean {
            return state.health?.available ?? false
        },
        /**
         * 降级原因文案（不可用时）。
         *
         * <p>**只读服务端的 `health.message`**（可读的原因），固定兜底由面板的
         * `degradeReason` 给（`ai.panel.degradeUnknown`）。`healthError` 是**诊断字段**（探针失败的
         * 异常原文，可能含 `AI_API_KEY` / provider / KEK 等机制词），不进任何用户文案 —— 它的出口只有
         * DEV 日志与"探测失败"的固定提示。
         *
         * <p>用 `||` 而不是 `??` —— 后端 `message: ''`（空串）时 `??` 会把它当有效值返回，降级条
         * 就成了一条空白栏；空串/undefined 都回落到面板的固定兜底。
         */
        unavailableReason(state): string | null {
            if (state.health?.available) {
                return null
            }
            return state.health?.message || null
        },
        /** 通知槽的渲染文本：有 code 就按**当前语言**重译，否则回落裸串。
         *  `notice === null` 一律视为空槽（外部直接置 null / 既有清空写法不得被旧 code 复活）。 */
        noticeText(state): string | null {
            if (state.notice === null) {
                return null
            }
            if (state.noticeCode !== null) {
                return translate(state.noticeCode, state.noticeArgs ?? {})
            }
            return state.notice
        },
        /** 集中只读判断：版本停止 / 过期 / 销毁均停止写入，保留历史镜像与显式新建入口。 */
        isSessionReadOnly(state): boolean {
            return state.versionStopped
                || state.sessionExpiryState === 'expired'
                || state.sessionExpiryState === 'purged'
        },
        /** 恢复在途、持久恢复失败或版本停止时禁写；已确认终态的 transcript 降级自动补写与对账，不锁新轮。 */
        isBusinessWriteBlocked(state): boolean {
            return state.versionStopped || state.restoringRecovery || state.manualRecovery !== null
                && state.manualRecovery.reason !== 'transcript-degraded'
                && state.manualRecovery.reason !== 'archive-window'
        },
        /** 输入区是否可用（执行中/恢复在途/只读时禁发；transcript 降级不锁新轮）。 */
        canSend(state): boolean {
            return !state.loading && !this.isBusinessWriteBlocked && !this.isSessionReadOnly
        },
        /**
         * 本轮的**视图阶段**（四态，单一判据）。
         *
         * <p>为什么不让面板自己拼 `loading`/`suspended`：B1「挂起即断」之后 park 是
         * `loading=false && suspended=true`，与"空闲"只差一个布尔 —— 拼错就会把"等人决策"说成
         * "没有在途轮"。这里把口径钉死：
         * <ul>
         * <li>`parked` = 挂起等待（有卡等人/等前端执行；连接可能已按设计收流）；</li>
         * <li>`recovering` = 正在恢复/续收（`restoringRecovery`，含"回到进行中的回答"）；</li>
         * <li>`running` = 有连接在收流且无人工等待；</li>
         * <li>`idle` = 没有在途轮。</li>
         * </ul>
         * 优先级：recovering > parked > running > idle。恢复对账完成前不提前发布镜像里的挂起态；
         * 完成后才按权威快照显示等待或继续工作。
         */
        runPhase(state): 'idle' | 'running' | 'parked' | 'recovering' {
            if (state.restoringRecovery) {
                return 'recovering'
            }
            if (state.suspended) {
                return 'parked'
            }
            return state.loading ? 'running' : 'idle'
        },
        /**
         * 某挂起条目的提交态（null = 未提交）——面板据此把批准/拒绝双按钮
         * 一并禁用，并在 `syncing` 时显示「已提交，同步中…」瞬态。
         */
        gateSubmissionOf(state) {
            return (toolCallId: string): GateSubmission | null => state.gateSubmissions[toolCallId] ?? null
        }
    },

    actions: {
        /**
         * 写一条**原文**通知：调用方已按当前语言取好文案（如面板已本地化的业务提示），
         * 或文案本身是后端/工具原文 —— 同时清掉 `noticeCode`，否则旧模板会在渲染时盖掉这条。
         */
        showRawNotice(text: string, severity: NoticeSeverity = 'info'): void {
            setRawNotice(this, text, severity)
        },

        dismissNotice(): void {
            clearNotice(this)
        },

        dismissUiEventReceipt(): void {
            this.lastUiEventResult = null
        },

        /**
         * B4：清除所有消息上的压缩过程态（新轮 / 换会话 / 本地停止）。
         *
         * <p>过程态是消息级内存态（`ChatMessage.compactingStartedAtMs`），**不入镜像**；
         * 清除只发生在明确的边界，不伪造刷新后的"还在压缩"。
         */
        clearCompactingMessages(): void {
            for (const message of this.messages) {
                if (message.compactingStartedAtMs !== undefined) {
                    message.compactingStartedAtMs = undefined
                }
            }
        },

        /**
         * 消费 `heartbeat{phase:'preparing'}` / 快照准备中信号。
         * 只存内部 runId 与真实起点；面板**不显示 runId**，也不把它当成错误。
         */
        notePreparingHeartbeat(runId: string, elapsedMs: number | null): void {
            const current = this.preparingRun
            const startedAtMs = elapsedMs !== null
                ? Date.now() - elapsedMs
                : current?.runId === runId
                    ? current.startedAtMs
                    : null
            this.preparingRun = {
                runId,
                startedAtMs,
                elapsedMs: elapsedMs ?? (current?.runId === runId ? current.elapsedMs : null)
            }
        },

        /** 清掉"准备中"现场（快照建成 / 新轮 / 终态 / 换会话）。 */
        clearPreparingRun(): void {
            this.preparingRun = null
        },

        /** 准备中只走有界自动探活，耗尽后由统一恢复错误条提供重试。 */
        notePreparingState(runId: string, elapsedMs: number | null): void {
            // 问题3/8：已停止的轮不进入"准备中"（否则 loading 重新锁输入、自动恢复再把它接回来）。
            if (this.versionStopped || this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                return
            }
            this.restoredPendingQueue = []
            this.notePreparingHeartbeat(runId, elapsedMs)
            this.activeRunId = runId
            this.currentError = null
            this.loading = true
            this.suspended = false
            this.streamInterrupted = false
            this.canStartAutoRecovery(
                'preparing',
                async () => {
                    if (this.preparingRun === null) {
                        return true
                    }
                    if (!(await this.admitSessionAccess())) {
                        return true
                    }
                    // 自动恢复的 attempt 与手动包装层同款 —— 恢复在途期间
                    // `restoringRecovery` 必须为真，否则呈现层（`turnStillOpen`）会把"恢复期"当成
                    // "本轮未终态"，末条已决只读卡照旧先展开、快照回来再折。
                    const operation = beginRecoveryOperation(this)
                    try {
                        await this.restoreSnapshotGuarded()
                        return this.preparingRun === null
                    } finally {
                        endRecoveryOperation(this, operation)
                    }
                },
                () => this.notePreparingExhausted()
            )
        },

        /** 准备中自动恢复耗尽后才发布唯一错误条；准备中本身不伪造终态。 */
        notePreparingExhausted(): void {
            if (this.preparingRun === null) {
                return
            }
            if (this.currentError === null) {
                this.currentError = toLoadErrorView(
                    'current',
                    new ApiError('preparing: auto recovery exhausted', 202, 'PREPARING_TIMEOUT', null)
                )
            }
            this.sealRecordedRecovery()
            this.publishManualRecovery({scope: 'current', reason: 'load', error: this.currentError})
        },

        /** 手动出口接管：清掉该类自动恢复的排期与预算（用户/其它入口已经自己动手了）。 */
        resetAutoRecovery(kind: AutoRecoveryKind): void {
            cancelAutoRecovery(kind)
            if (this.autoRecoveryUsed[kind] === undefined) {
                return
            }
            const next = {...this.autoRecoveryUsed}
            delete next[kind]
            this.autoRecoveryUsed = next
        },

        /**
         * 共用**有界自动恢复**。
         *
         * <p>调用方必须保证 `attempt` 是**零副作用**的：读快照 / 读历史 / 把既有轮接回来 /
         * 给新会话做一次对账 —— 绝不重发用户消息、不重放工具、不重复任何写。
         * 预算按类别计（{@link AUTO_RECOVERY_MAX_ATTEMPTS}），两次尝试之间隔
         * {@link AUTO_RECOVERY_DELAY_MS}；任何一步之后现场被作废（换会话 / 停止 / 新轮 / 手动重试）
         * 即放弃，不再写回。
         *
         * @param onExhausted 预算用尽（或本次调用时已用尽）的回调 —— 调用方在这里把现场交回
         *   **既有**手动出口（错误条 + 重试钮 / 回稿），不新增 UI
         * @returns 是否恢复成功
         */
        async canAutoRecoverBounded(
            kind: AutoRecoveryKind,
            attempt: () => Promise<boolean>,
            onExhausted?: () => void,
            scheduledOperation?: AutoRecoveryOperation
        ): Promise<boolean> {
            const chainSessionId = this.sessionId
            if (scheduledOperation === undefined && autoRecoveryOperations.has(kind)) {
                return false
            }
            const epoch = scheduledOperation?.epoch ?? autoRecoveryEpoch(kind)
            const operation = scheduledOperation ?? beginAutoRecoveryOperation(this, kind, epoch)
            const isCurrent = (): boolean => autoRecoveryOperations.get(kind) === operation
                && autoRecoveryEpoch(kind) === epoch && operation.sessionId === this.sessionId
            if (!isCurrent()) {
                endAutoRecoveryOperation(kind, operation)
                return false
            }
            const previousAttempt = autoRecoveryInFlight.get(kind)
            if (previousAttempt !== undefined && previousAttempt !== operation) {
                await previousAttempt.ended
                if (!isCurrent()) {
                    endAutoRecoveryOperation(kind, operation)
                    return false
                }
            }
            if (autoRecoveryInFlight.has(kind)) {
                endAutoRecoveryOperation(kind, operation)
                return false
            }
            let used = this.autoRecoveryUsed[kind] ?? 0
            if (used >= AUTO_RECOVERY_MAX_ATTEMPTS) {
                try {
                    onExhausted?.()
                } finally {
                    endAutoRecoveryOperation(kind, operation)
                }
                return false
            }
            autoRecoveryInFlight.set(kind, operation)
            try {
                while (used < AUTO_RECOVERY_MAX_ATTEMPTS) {
                    if (!isCurrent()) {
                        return false
                    }
                    used += 1
                    this.autoRecoveryUsed = {...this.autoRecoveryUsed, [kind]: used}
                    if (await attempt()) {
                        this.autoRecoveryUsed = {...this.autoRecoveryUsed, [kind]: 0}
                        return true
                    }
                    if (!isCurrent()) {
                        return false
                    }
                    if (used >= AUTO_RECOVERY_MAX_ATTEMPTS) {
                        break
                    }
                    const keepGoing = await canWaitAutoRecoveryDelay(kind)
                    if (!keepGoing || !isCurrent()) {
                        return false
                    }
                }
                onExhausted?.()
                return false
            } finally {
                const flushHistoryFollowup = kind === 'history' && isCurrent()
                if (autoRecoveryInFlight.get(kind) === operation) {
                    autoRecoveryInFlight.delete(kind)
                }
                endAutoRecoveryOperation(kind, operation)
                if (flushHistoryFollowup) {
                    this.flushTerminalHistoryFollowup(chainSessionId)
                }
            }
        },

        /**
         * 排一次自动恢复（**延时启动**：先给人 / 其它入口让路，自动动作不抢先）。
         * 排期即取得整链 operation，直到成功、耗尽或取消才释放；单次 attempt 与退避不中断门禁。
         *
         * @returns 是否排上（false = 同类已在跑 / 已排 / 预算用尽 —— 调用方据此保留既有手动出口；
         *   注意 false 不区分"在跑"与"用尽"，只有用尽时才回调 `onExhausted`）
         */
        canStartAutoRecovery(
            kind: AutoRecoveryKind,
            attempt: () => Promise<boolean>,
            onExhausted?: () => void,
            terminalFollowupRunId: string | null = null
        ): boolean {
            const epoch = autoRecoveryEpoch(kind)
            const active = autoRecoveryOperations.get(kind)
            if (active !== undefined && active.epoch === epoch && active.sessionId === this.sessionId) {
                return false
            }
            if (active !== undefined) {
                endAutoRecoveryOperation(kind, active)
            }
            if ((this.autoRecoveryUsed[kind] ?? 0) >= AUTO_RECOVERY_MAX_ATTEMPTS) {
                onExhausted?.()
                return false
            }
            const operation = beginAutoRecoveryOperation(this, kind, epoch, terminalFollowupRunId)
            try {
                const timer = setTimeout(() => {
                    if (autoRecoveryTimers.get(kind) === timer) {
                        autoRecoveryTimers.delete(kind)
                    }
                    if (autoRecoveryOperations.get(kind) !== operation || autoRecoveryEpoch(kind) !== epoch
                        || operation.sessionId !== this.sessionId) {
                        endAutoRecoveryOperation(kind, operation)
                        return
                    }
                    void this.canAutoRecoverBounded(kind, attempt, onExhausted, operation)
                }, AUTO_RECOVERY_DELAY_MS)
                autoRecoveryTimers.set(kind, timer)
                return true
            } catch (error) {
                logCaughtError(error, 'ai:auto-recovery-schedule')
                endAutoRecoveryOperation(kind, operation)
                throw error
            }
        },

        toggleExpand(): void {
            this.expanded = !this.expanded
            persistExpanded(this.expanded)
        },

        /**
         * 启动会话镜像：messages / composerDraft 任何变化（含流式 token）**节流**写入 sessionStorage。
         *
         * <p>
         * G4：原先是**防抖**（每个 token 都 clearTimeout 重排 300ms）—— 只要帧间间隔 < 300ms，
         * 镜像就永远写不下去（实证 A2：刷新前镜像正文为空、DOM 已 154 字）。节流 = leading 立即写
         * + 窗口内合并为一次 trailing；另在 pagehide / visibilitychange(hidden) 立即 flush，
         * 保证"关页/切后台"那一刻的正文不丢。
         *
         * <p>
         * trailing 落到浏览器 idle 再写（长会话不再占渲染帧）；同一现场重复触发时
         * 由 {@link writeMirror} 去重（no-op），不产生重复写。增量序列化 / 有界裁剪 / 配额提示见该函数。
         */
        startMirror(): void {
            if (mirrorStarted) {
                return
            }
            mirrorStarted = true
            this.$subscribe(() => {
                const now = Date.now()
                const elapsed = now - mirrorLastWriteAt
                if (elapsed >= MIRROR_THROTTLE_MS) {
                    cancelMirrorSchedule()
                    this.writeMirrorNow()
                    return
                }
                if (mirrorTimer !== null || mirrorIdleHandle !== null) {
                    return // 窗口内已有一次待写：合并（trailing 覆盖最新快照）
                }
                // 窗口用尽后**等到浏览器空闲**再写盘（长会话序列化不再占渲染帧）。
                mirrorTimer = setTimeout(() => {
                    mirrorTimer = null
                    writeMirrorWhenIdle(() => this.writeMirrorNow())
                }, MIRROR_THROTTLE_MS - elapsed)
            }, {detached: true, deep: true})
            watch(() => this.restoringRecovery, (recovering) => {
                if (!recovering) {
                    this.writeMirrorNow()
                }
            })
            // 页面隐藏/卸载 = 最后一次机会：立即落盘（退订由浏览器负责，页签生命周期内不重复装）
            if (!mirrorFlushInstalled) {
                mirrorFlushInstalled = true
                mirrorFlushHandler = () => {
                    cancelMirrorSchedule()
                    this.writeMirrorNow()
                }
                window.addEventListener('pagehide', mirrorFlushHandler)
                document.addEventListener('visibilitychange', () => {
                    if (document.visibilityState === 'hidden') {
                        mirrorFlushHandler?.()
                    }
                })
            }
        },

        setComposerDraft(value: string): void {
            ensureComposerDraftOwner(this)
            this.composerDraft = value
            this.composerDraftDirty = true
        },

        /**
         * 立即落盘（throttle 的 leading / trailing、pagehide、stop() 共用唯一写口）。
         * 未初始化且没有本地修改时不写，防止空内存覆盖旧镜像；已有修改时允许只合并草稿，
         * 慢 history / 恢复期和 pagehide 都沿用镜像里的消息与运行元数据，不另建持久化。
         */
        writeMirrorNow(): void {
            ensureComposerDraftOwner(this)
            const hasTerminalRecoveryMarker = this.messages.some((message) => typeof message.unconfirmed === 'boolean' && message.unconfirmed
                || (typeof message.transcriptDegraded === 'boolean' && message.transcriptDegraded))
            const preserveMirror = !hasTerminalRecoveryMarker && (this.restoringRecovery || (this.messages.length === 0
                && (!this.composerDraftMirrorRead || !this.historyLoaded || this.historyError !== null)))
            if (preserveMirror && !this.composerDraftDirty) {
                return
            }
            // 没有后端发号的会话、或会话归属身份已与当前身份不一致（切换在途）⇒ 不落盘，
            // 否则旧身份的在途帧会写进新身份的镜像键（跨身份污染）。
            if (this.sessionId === '' || !isSameIdentity(this.identity, this.sessionIdentity)) {
                return
            }
            const mirror = readMirror(this.sessionId)
            const preserved = preserveMirror && mirror !== null && isCurrentMirror(mirror) ? mirror : null
            const outcome = writeMirror(this, this.sessionId,
                preserved === null ? this.messages : mirrorMessagesForWrite(preserved),
                preserved === null ? this.activeRunId : preserved.lastRunId ?? null, {
                    // R4：**挂起态也是在途** —— B1「挂起即断」把挂起轮写成
                    // `loading=false && suspended=true`（收流了，但这一轮还在等人决策）。只看 loading 会把
                    // "还在等决策的一轮"标成不在途，刷新后 `mergeMirrorInFlightRound` 首行直接返回，
                    // 只存在于镜像里的同段正文与已执行卡全丢。
                    // 已停止的轮**不算在途**：停止是终态决定，镜像不得把宿主标成"还要续收"（问题3/8）。
                    // 断流是"这一轮还没有终态"的消息级事实：`send` 的收尾会先把 loading 复位、再落
                    // interrupted，若只看 loading，镜像会把断流轮的半截回答标成"不在途"，刷新后被历史
                    // 整体替换且不出现「继续」。只认**末条** assistant（新轮一开始就不再命中）。
                    // 表单填写/提交/已受理与续跑建连也是在途；已取消表单不算。
                    inFlight: preserved !== null ? (typeof preserved.inFlight === 'boolean' && preserved.inFlight)
                        : hasTerminalRecoveryMarker && (typeof mirror?.inFlight === 'boolean' && mirror?.inFlight)
                        && authoritativeTerminalSealedRunId !== this.activeRunId ? true
                            : (this.loading || this.suspended || isLastAssistantInterrupted(this.messages)
                            || ((this.currentError !== null || this.historyError !== null)
                                && this.messages.some((message) => message.role === 'assistant' && !message.done))
                            || (this.activeForm !== null && this.activeForm.status !== 'cancelled')
                            || pendingAttachRunId !== null) && !this.stopped,
                    runSeq: preserved === null ? this.runSeq : preserved.runSeq,
                    // run 级停止墓碑：cancel 可能失败（后端不可达），刷新后靠它拒绝自动接回这一轮。
                    stoppedRunId: preserved === null ? this.stoppedRunId : preserved.stoppedRunId,
                    // 停止闭环：发送前生成的 clientRequestId 与"本端已停止"事实（即使 runId 未知）。
                    clientRequestId: preserved === null ? this.pendingClientRequestId : preserved.clientRequestId,
                    clientRequestStopped: preserved === null ? this.clientRequestStopped : preserved.clientRequestStopped,
                    contextUsage: preserved === null ? this.contextUsage : preserved.contextUsage,
                    composerDraft: this.composerDraft
                })
            if (outcome !== 'error') {
                this.composerDraftMirrorRead = true
                this.composerDraftDirty = false
            }
            // 去重命中（现场未变）不推进节流锚 —— 下一次真实变化应尽快落盘。
            if (outcome !== 'unchanged') {
                mirrorLastWriteAt = Date.now()
            }
        },

        /**
         * 启动工作区契约订阅（S4.4c 契约联动）。
         *
         * 只订阅 `ui_event_result`：AI 驱动工作区动作的回执（AI→业务方向）。**成功且结果已在
         * 工具卡/业务页可见**的动作（见 `SILENT_SUCCESS_UI_EVENTS`）不写回执位；失败/被拒与
         * 视口外结果（下载）照旧写。
         *
         * <p>工作区动作由 workspace store 的 `recentActions` 同步；本订阅只维护面板回执位。
         */
        startWorkspaceSync(): void {
            if (workspaceSyncStarted) {
                return
            }
            workspaceSyncStarted = true
            const subscribedEpoch = sessionEpoch
            workspaceSyncStops.push(
                onWorkspaceEvent('ui_event_result', (payload) => {
                    if (subscribedEpoch !== sessionEpoch) {
                        return
                    }
                    const record = payload as { event?: unknown; handled?: unknown; message?: unknown } | null
                    if (record === null || !isObjectLike(record) || typeof record.event !== 'string') {
                        return
                    }
                    // 无噪声成功：这类动作的成功不写回执位（见 SILENT_SUCCESS_UI_EVENTS）。
                    // 槽位保持原样 —— 上一手**确实是失败**的那条事实不该被一次成功的导航抹掉。
                    if (record.handled === true && SILENT_SUCCESS_UI_EVENTS.has(record.event)) {
                        return
                    }
                    this.lastUiEventResult = {
                        event: record.event,
                        handled: record.handled === true,
                        message: typeof record.message === 'string' ? record.message : ''
                    }
                })
            )
        },

        /** 退订工作区事件（面板卸载时调用；测试/热更场景亦可用）。 */
        stopWorkspaceSync(): void {
            workspaceSyncStops.forEach((stop) => stop())
            workspaceSyncStops = []
            workspaceSyncStarted = false
        },

        /** 探测 AI 可用性（不可用时后端 503 + 同一个体，属正常语义）。 */
        async probeHealth(): Promise<void> {
            const entryEpoch = sessionEpoch
            let task = healthProbe
            if (task === null) {
                const request = (async (): Promise<HealthProbeResult> => {
                    try {
                        return {health: await aiApi.health(), error: null}
                    } catch (error) {
                        logCaughtError(error, 'stores/ai.ts:4501')
                        return {health: null, error}
                    }
                })()
                const tracked = request.finally(() => {
                    if (healthProbe === tracked) {
                        healthProbe = null
                    }
                })
                task = tracked
                healthProbe = tracked
            }
            const result = await task
            if (entryEpoch !== sessionEpoch) {
                return
            }
            if (result.error === null) {
                this.health = result.health
                this.healthError = null
                return
            }
            this.health = null
            this.healthError = result.error instanceof Error
                ? result.error.message
                : translate('ai.notice.healthProbeFailed')
            // N-1（R3）：原文只进 DEV 日志（`healthError` 也是诊断字段）—— 探针失败本身不再上屏，
            // 真实不可用由降级条与后端请求错误表达，机制词不上屏。
            if (import.meta.env.DEV) {
                logCaughtError(result.error, 'ai:health-probe')
            }
            // 探测失败不清策略：已生效的收紧值比"回到 20"更安全（K-10：兜底是放宽方向，仍安全）
        },

        /**
         * 进入页面时恢复历史（刷新不丢）：
         * 1) 先按 sessionStorage 镜像即时恢复展示；
         * 2) 再与 `GET /api/ai/history/{sessionId}` 对账 —— 后端有内容以后端为准，
         *    后端为空（重启/TTL 过期）则保留镜像，但把挂起的工具调用降级为 expired
         *    （旧会话已无法回灌续跑，用户发新消息即自动按新会话重建）。
         *
         * 会话身份守卫：本 action 跨越 await 取历史，期间用户可能新建对话 ——
         * `resetSession()` 会换 `sessionId` 并清空 messages/轮次状态。故发起时先记下会话身份，
         * 完成路径每次落盘（写 `messages`、触发 `restoreSuspendedSnapshot`）前对账：身份已变即整体
         * 丢弃，不让旧会话的历史/挂起卡写进新会话（写后写竞态）。守卫口径同本文件 isCurrentRound 同族。
         */
        /**
         * 拉取会话上下文占用摘要（`GET /api/ai/context/{sessionId}`）。
         *
         * <p>调用点：刷新恢复（本地 store 是内存态，刷新即丢，占用量必须由服务端重建）。
         * 七项明细随 ContextPopover 退场，本动作只更新 ContextPill 需要的摘要。
         *
         * <p>两条降级口径：
         * <ul>
         * <li>端点失败（503/网络）⇒ **保持现状**、不覆盖 —— 把"读不到"写成"用了 0"是最糟的谎；</li>
         * <li>`source === 'none'`（会话从未记账）⇒ `contextUsage = null`（ContextPill 仍常驻，
         *     显示中性空轨与「暂无上下文占用」，不谎报 0%）。</li>
         * </ul>
         */
        async loadContext(): Promise<void> {
            const ownership = this.ensureTabOwnership()
            if (ownership !== null) {
                await ownership
            }
            // Task 4 引导门：没有后端发号的会话就**不发请求**（空 id 一律不落网）。
            // 已就绪时**不**多切一个 microtask（既有调用时序/同步断言不变）。
            if (this.sessionId === '' && (await this.ensureSession()) === '') {
                return
            }
            const sid = this.sessionId
            const requestGeneration = (contextRequestGenerations.get(sid) ?? 0) + 1
            contextRequestGenerations.set(sid, requestGeneration)
            try {
                const snapshot = await aiApi.getContext(sid)
                // 会话身份与请求代次对账：换会话或同会话已有更新请求时，旧响应整体丢弃。
                if (this.sessionId !== sid || contextRequestGenerations.get(sid) !== requestGeneration) {
                    return
                }
                if (snapshot.source === 'none') {
                    this.contextUsage = null
                } else {
                    this.contextUsage = {
                        usedTokens: snapshot.usedTokens,
                        limitTokens: snapshot.limitTokens,
                        percent: snapshot.percent,
                        level: snapshot.compaction?.level ?? 'none',
                        est: snapshot.estimated,
                        circuit: snapshot.compaction?.circuit ?? 'closed'
                    }
                }
                this.writeMirrorNow()
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:4592')
                // 读不到就不动数据：ContextPill 继续显示最近一次已知摘要（没有则保持空轨）。
            }
        },

        /**
         * 历史对账入口（活动恢复操作登记与必达释放）。
         *
         * <p>每次调用登记独立 token，finally 只释放本次操作；活动集合为空时才复位
         * `restoringRecovery`，嵌套或 A→B 的旧调用不会误清另一调用的在途标记。
         */
        async loadHistory(): Promise<void> {
            const ownership = this.ensureTabOwnership()
            if (ownership !== null) {
                await ownership
            }
            // Task 4 引导门：history 必须先有后端发号的会话（空 id 不发请求）。
            if (this.sessionId === '' && (await this.ensureSession()) === '') {
                this.historyLoaded = true
                return
            }
            const sessionIdBeforeGate = this.sessionId
            const admission = this.admitSessionAccess()
            if (admission !== true && !(await admission)) {
                this.historyLoaded = true
                return
            }
            if (this.sessionId !== sessionIdBeforeGate) {
                return
            }
            const sid = this.sessionId
            void this.loadContext()
            const requestGeneration = (historyRequestGenerations.get(sid) ?? 0) + 1
            historyRequestGenerations.set(sid, requestGeneration)
            historyRequestsInFlight.set(sid, (historyRequestsInFlight.get(sid) ?? 0) + 1)
            const operation = beginRecoveryOperation(this)
            try {
                await this.loadHistoryInner(requestGeneration)
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:4620')
                if (this.sessionId !== sid || historyRequestGenerations.get(sid) !== requestGeneration) {
                    return // 会话已换或已有更新请求：过期异常不封口、不写旧错误
                }
                // 问题3：停止后的历史读取失败不写恢复失败现场（本轮已被放弃，不该再被恢复面收口）。
                if (this.stopped) {
                    this.historyLoaded = true
                    return
                }
                // 兜底异常同样先记账并走有界恢复，避免自动尝试期间提前发布错误。
                if (!this.historyLoaded) {
                    this.sealRecovery('history', error, true)
                } else if (this.currentError === null) {
                    this.sealRecovery('current', error, true)
                }
                this.isHistoryRecoveryScheduled()
            } finally {
                endRecoveryOperation(this, operation)
                const remaining = (historyRequestsInFlight.get(sid) ?? 1) - 1
                if (remaining > 0) {
                    historyRequestsInFlight.set(sid, remaining)
                } else {
                    historyRequestsInFlight.delete(sid)
                }
                this.flushTerminalHistoryFollowup(sid)
            }
        },

        async loadHistoryInner(requestedGeneration?: number): Promise<void> {
            const sid = this.sessionId
            const requestGeneration = requestedGeneration ?? (historyRequestGenerations.get(sid) ?? 0) + 1
            historyRequestGenerations.set(sid, requestGeneration)
            const historyHost = activeRoundHostId === null ? null : this.messages.find((item) => item.id === activeRoundHostId)
            const historyRunIdAtEntry = historyHost?.runId ?? ''
            const historyHostIdAtEntry = activeRoundHostId ?? ''
            let committed = false
            const historyProjectionAtEntry = {
                total: this.historyTotal,
                offset: this.historyOffset,
                hasMore: this.historyHasMore,
                nextCursor: this.historyNextCursor,
                revision: this.historyRevision,
                events: this.historyEvents,
                windowEntries: this.historyWindowEntries,
                loaded: this.historyLoaded,
                error: this.historyError,
                recoveryGap: this.recoveryGap
            }
            const isHistoryProjectionCurrent = (): boolean => committed || (this.historyTotal === historyProjectionAtEntry.total
                && this.historyOffset === historyProjectionAtEntry.offset
                && this.historyHasMore === historyProjectionAtEntry.hasMore
                && this.historyNextCursor === historyProjectionAtEntry.nextCursor
                && this.historyRevision === historyProjectionAtEntry.revision
                && this.historyEvents === historyProjectionAtEntry.events
                && this.historyWindowEntries === historyProjectionAtEntry.windowEntries
                && this.historyLoaded === historyProjectionAtEntry.loaded
                && this.historyError === historyProjectionAtEntry.error
                && (this.recoveryGap === null
                    || this.recoveryGap.reason === historyProjectionAtEntry.recoveryGap?.reason))
            // 取历史期间用户可能已发出新一轮。历史回来时会整体替换 `messages`
            // —— 在途轮的宿主与半截正文被顶掉，后续帧只能新建第二条助手气泡（同一轮两条气泡）。
            // 判据见下方"真轮是否占场"（不用轮次纪元判，理由在那里）。
            // 入口时本端已有在途轮（用户在本轮里点"重新载入"就是这条路）⇒ 镜像
            // 是**滞后现场**，不得先拿它把屏上本轮换掉；历史回来也只能"对账不替换"。判据放在这里而不是
            // 只靠 await 后比对：镜像物化发生在 await **之前**，只比对轮次身份拦不住它。
            // `stopped` 之后保留的旧传输（为等 start 特意不 abort）不算"在途轮"—— 这一轮
            // 已被放弃，历史重载必须能照常落盘，否则停止后再也刷不出历史。
            const inFlightAtEntry = this.loading || (currentAbort !== null && !this.stopped)
            // 真轮的**单调证据**在入口捕获 —— 只认 `start` 帧（开流成功）。
            // 409 的未起轮永远没有 start 帧，不会被误判成"真轮占过场"；而"开轮并在窗口内收尾"的轮
            // 三个现场判据（loading/suspended/currentAbort）都已复位，只有它还能证明"真轮占过场"。
            const roundStartAtEntry = roundStartSeq
            this.startMirror()
            ensureComposerDraftOwner(this)
            const mirror = readMirror(this.sessionId)
            this.composerDraftMirrorRead = true
            if (!inFlightAtEntry && !this.composerDraftHydrated) {
                if (!this.composerDraftDirty) {
                    this.composerDraft = mirror?.composerDraft ?? ''
                }
                this.composerDraftHydrated = true
            }
            if (mirror?.contextUsage !== undefined) {
                this.contextUsage = mirror.contextUsage
            }
            // G4：镜像里的在途标记与帧序号在**归一之前**取出 —— 归一会把消息一律标成 done
            const mirrorInFlight = !inFlightAtEntry && (typeof mirror?.inFlight === 'boolean' && mirror?.inFlight)
            const mirrorRunSeq = mirror?.runSeq ?? {}
            /** 归一后的镜像消息快照（G3 合并要用 —— this.messages 随后会被历史整体替换） */
            let mirrorMessages: ChatMessage[] = []
            // 当前协议且结构完整才用镜像；旧版本 / 损坏镜像直接丢弃（服务端 history 会重建）。
            if (!inFlightAtEntry && mirror && isCurrentMirror(mirror) && mirror.messages.length > 0) {
                // B5 读侧收口：旧镜像可能仍带 `synthetic=true`（压缩摘要等系统提示）—— 与历史侧同口径
                // 逐条丢弃，绝不把摘要正文当普通消息渲染；新镜像已不再写该键。
                this.messages = projectMirrorAssistantsPerRun(mirror.messages
                    .filter((message) => (message as { synthetic?: unknown }).synthetic !== true)
                    .map((message) => ({
                        ...message,
                        streaming: false,
                        done: true,
                        ...(message.role === 'assistant' && message.runId && !message.messageId
                            ? {messageId: assistantMessageId(message.runId)}
                            : {}),
                        // 存量 v2 镜像把 message.parts 原样入镜像（writeMirror 不做
                        // 段级归一），段级 streaming=true 假态随镜像存活；消费侧 openStreamPart /
                        // sealTrailingStreamPart 读段 streaming（段边界假态）—— 与上一行消息级归一同口径，
                        // 读取侧逐段归一。parts 是数组须逐段 map；**不收进** canSanitizeMirrorResidues（防职责扩大）。
                        parts: message.parts.map((part) => ('streaming' in part && part.streaming ? {
                            ...part,
                            streaming: false
                        } : part))
                    })))
                // 思考段计时用**帧接收锚**（服务器 lastFrameAt ↔ 本地收帧时刻）。
                // 镜像不持久化该本地锚（AR-12），读回时用镜像写入时刻 `savedAt` 重播 —— 仍是本地钟，
                // 与 lastFrameAt 成对，刷新/离线的那段计入真实已用时长。
                seedReasoningLocalAnchors(this.messages, mirror.savedAt)
                this.activeRunId = mirror.lastRunId ?? null
                // run 级停止墓碑随镜像回来：刷新后要能识别"本端已停掉的那一轮"（取消请求可能没送达）。
                // 只补空位 —— 不覆盖本次现场里已有的停止事实。
                if (this.stoppedRunId === null && typeof mirror.stoppedRunId === 'string'
                    && mirror.stoppedRunId !== '') {
                    this.stoppedRunId = mirror.stoppedRunId
                }
                // 停止闭环：恢复发送前生成的 clientRequestId（runId 未知的停止唯一可证明的关联键）
                // 与"本端已停止"事实。只在本次现场没有当前轮 id 时补，不覆盖正在跑的新轮。
                if (this.pendingClientRequestId === null && typeof mirror.clientRequestId === 'string'
                    && mirror.clientRequestId !== '') {
                    this.pendingClientRequestId = mirror.clientRequestId
                    this.clientRequestStopped = typeof mirror.clientRequestStopped === 'boolean' && mirror.clientRequestStopped
                }
                // G4：帧序号随镜像回来（增量续收的锚点）；刷新后本轮之前没有更新的序号，直接接管
                this.runSeq = {...mirrorRunSeq}
                if (mirrorInFlight) {
                    // 写镜像时该轮还在途：末条助手消息保持"流式未收尾"，供静默续收就地续写
                    // （否则 G2 找不到宿主，只能新起一条气泡）
                    const host = findLast(this.messages, (item) => item.role === 'assistant')
                    if (host) {
                        host.done = false
                        host.streaming = true
                        reopenRecoveredStreamPart(host)
                    }
                }
                // 读取侧收口存量镜像残留的 requiresAction=true，须在 writeMirror 回写之前完成 ——
                // 否则刷新复活挂起语义。在途轮保留原样（它还没收尾，挂起语义可能是真的）。
                const sanitized = mirrorInFlight ? false : canSanitizeMirrorResidues(this.messages)
                // 只读 GF 卡从本机草稿回填展示值（过期/停止后草稿仍在；不写 submittedValues）。
                this.hydrateReadOnlyFormDrafts(this.messages)
                // 镜像里的投影一律按段重算（历史双写期的镜像可能仍留着旧口径的投影）
                this.messages.forEach((message) => deriveProjections(message))
                mirrorMessages = this.messages
                this.syncReviewFromAuthoritativeHistory()
                if (sanitized) {
                    // 只在"收口过"时回写：无变化时回写会让每次刷新都写盘
                    // （既有幂等断言 `savedAt` 不变即锁这一口径），派生本身是幂等纯函数
                    writeMirror(this, this.sessionId, this.messages, this.activeRunId, {
                        inFlight: mirrorInFlight,
                        runSeq: this.runSeq,
                        stoppedRunId: this.stoppedRunId,
                        clientRequestId: this.pendingClientRequestId,
                        clientRequestStopped: this.clientRequestStopped,
                        contextUsage: this.contextUsage,
                        composerDraft: this.composerDraft
                    })
                }
            }

            const currentPreload: Promise<SnapshotRecoveryPreload> = aiApi.runsCurrent(sid).then(
                (current) => ({current, error: null}),
                (error: unknown) => ({current: null, error})
            )
            let history: AiHistoryPage
            try {
                history = await aiApi.history(this.sessionId, {latest: HISTORY_PAGE_SIZE})
            } catch (error) {
                const preloaded = await currentPreload
                logCaughtError(error, 'stores/ai.ts:4741')
                if (this.sessionId !== sid || historyRequestGenerations.get(sid) !== requestGeneration) {
                    return // 会话已换或已有更新请求：过期失败不落任何状态
                }
                this.historyLoaded = true
                // 问题3：停止后的历史读取失败不写恢复失败现场（已停止轮保持本地事实，不挂恢复缺口）。
                if (this.stopped) {
                    return
                }
                this.sealRecovery('history', error, true)
                // current 权威终态优先收口，但 history 自身的有界重读与最终手动出口仍须保留。
                await this.restoreSnapshotGuarded(preloaded)
                this.isHistoryRecoveryScheduled()
                return
            }

            // 会话身份与请求代次对账：旧响应不得覆盖更新请求已经恢复的 messages / last-good。
            if (this.sessionId !== sid || historyRequestGenerations.get(sid) !== requestGeneration) {
                return
            }
            // 取数窗口内**真轮占场**，或**入口时本端就在途** ⇒ 这份历史属于过期现场，
            // 只提交历史分页/投影，不替换实时 messages。保留屏上的在途现场（镜像 + 实时帧），`historyLoaded` 仍落定
            // （对账已结束，镜像写入恢复正常），后续帧继续写原来的宿主。历史这一路**成功**了，故历史错误与
            // "历史不可用"缺口一并作废（否则重试成功后错误条还挂着）。
            // 真轮占场的结构性证据：`loading`（在跑）、`suspended`（卡在等人）、`currentAbort`
            // （连接句柄未收）——三者都是**瞬时**现场，覆盖不了"窗口内开流并收尾"的那一轮
            // （`loading` 已复位、句柄已收）。故再并入入口→出口的 **start 帧单调序号**：
            // 只要窗口内真的开过流，这份历史就是过期现场，不得整替掉刚完成的问答/错误卡。
            // `stopped` 之后的残留句柄不算（特意保留的 pre-start 传输是"被放弃的那一轮"的收尾）；
            // 409 未起轮的发送不产生 start 帧，故仍不会误判。
            const newRoundOccupies = (): boolean => this.loading || this.suspended
                || (currentAbort !== null && !this.stopped)
                || roundStartSeq !== roundStartAtEntry
            const pageEntries = [...(history.messages ?? [])]
            const total = historyTotalOf(history.total) ?? pageEntries.length
            const pageOffset = Math.max(0, total - pageEntries.length)
            const commitHistoryProjection = (): void => {
                this.historyTotal = total
                this.historyOffset = pageOffset
                this.historyHasMore = typeof history.hasMore === 'boolean' && history.hasMore
                this.historyNextCursor = history.nextCursor ?? null
                this.historyRevision = history.revision ?? ''
                this.historyEvents = history.events ?? []
                this.historyWindowEntries = markRaw(pageEntries)
            }
            const completeHistoryWithoutMessageCommit = (): void => {
                if (this.sessionId !== sid || historyRequestGenerations.get(sid) !== requestGeneration
                    || !isHistoryProjectionCurrent()) {
                    return
                }
                commitHistoryProjection()
                if (this.isHistoryRecoveryIdentityCurrent(sid, historyRunIdAtEntry, historyHostIdAtEntry)) {
                    noteHistoryDoneEvidence(sid, requestGeneration, history.messages ?? [])
                }
                this.historyLoaded = true
                this.historyError = null
                this.clearHistoryRecoveryGap()
            }
            if (inFlightAtEntry || newRoundOccupies()) {
                completeHistoryWithoutMessageCommit()
                // 真轮占场时消息不替换，但权威仍 PENDING 的未受理表单尝试必须就地复位（只动表单单例）。
                this.reconcilePendingFormsFromSnapshot(await currentPreload, sid, requestGeneration)
                return
            }
            let settled = false
            let settledRoundEpoch = roundEpoch
            let settledRoundStart = roundStartSeq
            let settledAbort = currentAbort
            const historyGuard: HistoryCommitGuard = {
                isValid: (): boolean => {
                    if (this.sessionId !== sid || historyRequestGenerations.get(sid) !== requestGeneration
                        || !isHistoryProjectionCurrent()) {
                        return false
                    }
                    if (settled) {
                        return roundEpoch === settledRoundEpoch
                            && roundStartSeq === settledRoundStart
                            && currentAbort === settledAbort
                    }
                    return !newRoundOccupies()
                },
                settle: (): void => {
                    settled = true
                    settledRoundEpoch = roundEpoch
                    settledRoundStart = roundStartSeq
                    settledAbort = currentAbort
                }
            }
            const preloaded = await currentPreload
            if (!historyGuard.isValid()) {
                completeHistoryWithoutMessageCommit()
                return
            }
            if (this.isHistoryRecoveryIdentityCurrent(sid, historyRunIdAtEntry, historyHostIdAtEntry)) {
                noteHistoryDoneEvidence(sid, requestGeneration, pageEntries)
            }
            let projectedHistoryMessages: ChatMessage[] | null | undefined
            const projectHistoryMessages = (): ChatMessage[] | null => {
                if (projectedHistoryMessages !== undefined) {
                    return projectedHistoryMessages
                }
                if (!history.messages || history.messages.length === 0) {
                    projectedHistoryMessages = null
                    return null
                }
                const mergedMessages = this.buildHistoryMessages(pageEntries, pageOffset, [])
                projectedHistoryMessages = this.mergeMirrorInFlightRound(mergedMessages, mirrorMessages, mirrorInFlight,
                    this.shouldPreserveStoppedRound(pageEntries, mirrorMessages)
                    || this.shouldPreserveUnconfirmedRound(pageEntries, mirrorMessages)
                    || this.shouldPreserveTranscriptRound(pageEntries, mirrorMessages),
                    preloaded.error !== null)
                return projectedHistoryMessages
            }
            const commitHistory = (probe: RecoveryProbe | null = null): void => {
                if (committed || !historyGuard.isValid()) {
                    return
                }
                committed = true
                this.historyError = null
                this.clearHistoryRecoveryGap()
                commitHistoryProjection()
                this.historyLoaded = true
                const mergedMessages = projectHistoryMessages()
                if (mergedMessages === null) {
                    const current = preloaded.current
                    const hasActiveSnapshot = ((typeof current?.found === 'boolean' && current?.found) && current.runId !== null
                            && !isTerminalRunStatus(current.snapshotStatus))
                        || probe?.preparing != null
                        || (probe?.status === 200 && !isTerminalRunStatus(probe.runStatus ?? probe.snapshotStatus))
                    const hasReadFailure = preloaded.error !== null || probe?.status === 0 || (probe?.status ?? 0) >= 500
                    if (!hasActiveSnapshot && !hasReadFailure) {
                        for (const message of this.messages) {
                            if (!message.parts.some((part) => part.kind === 'tool' && part.requiresAction)) {
                                continue
                            }
                            expireResidueToolParts(message)
                            deriveProjections(message)
                        }
                    }
                    return
                }
                this.messages = mergedMessages
                this.carryMirrorOutcomeMarkers(this.messages, mirrorMessages)
                // history-only（无镜像）恢复同样复用同一回填入口（只处理 expired 只读卡）。
                this.hydrateReadOnlyFormDrafts(this.messages)
                this.applyHistoryCompactionEvents(history.events)
                this.syncReviewFromAuthoritativeHistory()
            }
            await this.restoreSnapshotGuarded(preloaded, commitHistory, historyGuard, projectHistoryMessages)
            if (!historyGuard.isValid()) {
                completeHistoryWithoutMessageCommit()
                return
            }
            if (!committed) {
                this.historyError = null
                this.clearHistoryRecoveryGap()
                this.historyLoaded = true
            }
            this.restoreManualRecovery()
        },

        /**
         * 一页历史条目（旧→新）→ 展示消息：工具响应对账 + 幻影卡过滤 + 同轮 ASSISTANT 合并。
         *
         * <p>分页：有 run 的助手复用 `assistant-{runId}`；`idBase` 只服务缺 run 的
         * 展示 ID，不参与跨来源身份推断。工具身份只认后端稳定 `toolCallId`，
         * 缺失 id 的调用不进入可见工具段，也绝不合成 `history-N-*` 身份。
         */
        buildHistoryMessages(
            entries: AiHistoryMessage[],
            idBase = 0,
            pairingEntries: AiHistoryMessage[] = []
        ): ChatMessage[] {
            // 依据 = docs/evidence/补档-CHATTIMELINE-批3③b-决策卡-K3.md:180
            // 后端历史载荷按 toolCallId 携载
            // `toolCallStates`（types/ai.ts AiHistoryMessage），下方段构造**有状态 ⇒ 经词表单表
            // `historyToolCallStatus`（parts.ts）读真态**。状态优先级：① 合法 outcome；② status 词表；
            // ③ 两者都缺 ⇒ `unknown` 占位（kind2 保持 'UNKNOWN'，非事实断言，**不得**伪造成成功）。
            // 占位口径下禁令照旧有效：任何消费方不得以该占位值做成功判定。词表与两帧面表的有意
            // 分叉见 D9 注记第③对。
            // 双条目合并：后端历史里工具结果是**独立 TOOL 条目**（Spring AI 形态），
            // 第一遍遍历建响应索引，第二遍构建 ChatMessage；TOOL 条目跳过（不生成消息，杜绝空白块）。
            // 配对规则只有一条：call.id / response.id 都必须是稳定非空 id，按 id 精确匹配
            // （consume-on-match：命中即从索引摘除）；配不上保持 result=null，卡片保留不丢。
            // 跨页配对窗口：本页 + 相邻窗口的**原始条目**（含 TOOL）。页边界切开 call 与 TOOL 条目时，
            // 结果按 id 从相邻窗口回填；无 id / 孤儿响应一律丢弃，不做序位或名字配对。
            const pairingWindow = pairingEntries.length > 0 ? [...entries, ...pairingEntries] : entries
            const windowCallIds = new Set<string>()
            for (const item of pairingWindow) {
                for (const call of item.toolCalls ?? []) {
                    if (!isNil(call.id) && call.id !== '') {
                        windowCallIds.add(call.id)
                    }
                }
            }
            const responseIndex = new Map<string, NonNullable<AiHistoryMessage['toolResponses']>[number]>()
            // 系统拒绝的幻影卡：后端对 FORM_SLOTS_ALREADY_KNOWN /
            // FORM_SCHEMA_REJECTED 都不发用户可见的工具帧（连结局帧也不发），但条目/历史照旧（审计与
            // 模型回执要留）。历史面按同一口径隐藏该 toolCallId 的段与响应，否则"实时看不到、刷新后又
            // 冒出来一张已拒绝卡"——同一件事两个答案。
            const silentSystemRejectIds = new Set<string>()
            for (const item of pairingWindow) {
                for (const call of item.toolCalls ?? []) {
                    const state = !isNil(call.id) && call.id !== ''
                        ? item.toolCallStates?.[call.id]
                        : undefined
                    if (call.id && isSystemRejectPhantom(call.name, state?.code)) {
                        silentSystemRejectIds.add(call.id)
                    }
                }
            }
            const indexResponses = (items: AiHistoryMessage[]): void => {
                for (const item of items) {
                    if ((item.type || '').toUpperCase() !== 'TOOL') {
                        continue
                    }
                    for (const response of item.toolResponses ?? []) {
                        const id = response.id
                        if (isNil(id) || id === '') {
                            continue
                        }
                        if (silentSystemRejectIds.has(id) || !windowCallIds.has(id)) {
                            continue
                        }
                        // 防御性 tie-break：后端 Spring AI 的 toolCallId 唯一、实际不产重复 id；
                        // 万一载荷出现重复 id，后出现覆盖先出现仅作**确定性兜底**，不宣称符合后端实际产出序
                        responseIndex.set(id, response)
                    }
                }
            }
            indexResponses(entries)
            if (pairingEntries.length > 0) {
                indexResponses(pairingEntries)
            }
            // 整条不产出消息的历史下标（当前唯一来源 = 只带槽位放行幻影卡的 assistant）。
            // 必须记下来交给合并 pass：那里用"非 TOOL 条目 ↔ 已建消息"的**按位游标**配对，
            // 掉了一条而不告诉它，后续每条都会拿到上一条的消息、末尾读到 undefined（合并时直接抛错，
            // 异常被 loadHistory 吞成 historyError，界面表现为历史加载失败 + 内容错位）。
            const suppressedHistoryIndexes = new Set<number>()
            const builtMessages = entries.flatMap((item, index) => {
                if ((item.type || '').toUpperCase() === 'TOOL') {
                    return [] // TOOL 条目：响应已并入 ASSISTANT 工具段，本身不再产生消息
                }
                // B5：合成/系统提示（压缩摘要、步数/预算收尾、内部纠正）一律不进展示历史。
                // 旧后端的 `synthetic=true`（无 kind）同样丢弃；真实压缩节点只由 B3 已提交事件恢复，
                // 不从 synthetic 补造 —— 否则记忆回落或旧后端会让界面凭空多出「已压缩」灰条。
                // 展示历史里也不再保留 `synthetic` 标记（消息级灰条已随之下线）。
                if (typeof item.synthetic === 'boolean' && item.synthetic) {
                    suppressedHistoryIndexes.add(index)
                    return []
                }
                const role: ChatMessage['role'] = roleOf(item.type)
                // 段序只认 segments；无 segments / 空 segments / 校验失败时回退 legacyParts，保留正文与工具段，
                // 不按聚合字段重建工具顺序。
                // result 由 TOOL 条目的 toolResponses 按稳定 id 回填；历史条目没有待决语义，
                // 故 requiresAction=false；投影由 deriveProjections 一次产出，不手工拼 content / toolRuns。
                // status/kind2 双口径——载荷 `toolCallStates[call.id]` 有 outcome/status ⇒
                // 经当前词表读真态；两者都缺 ⇒ 段落 `unknown` 占位（kind2 保持 'UNKNOWN'，不臆造成功）。
                // 工具身份只认稳定非空 `toolCallId`：缺 id 的调用不进入可见工具段，也不合成替代身份；
                // 系统拒绝的幻影卡（FORM_SLOTS_ALREADY_KNOWN / FORM_SCHEMA_REJECTED）同样不进段。
                // 两者的响应都已从响应索引摘除，孤儿响应继续丢弃，不会错配给后面的卡。
                const calls = (item.toolCalls ?? []).filter(
                    (call): call is IdentifiedHistoryToolCall =>
                        typeof call.id === 'string' && call.id !== '' && !silentSystemRejectIds.has(call.id)
                )
                const validCallIds = new Set(calls.map((call) => call.id))
                const blankText = isBlankText(item.text)
                const historyErrorCode = typeof item.errorCode === 'string' ? item.errorCode : ''
                const historyErrorMessage = typeof item.errorMessage === 'string' ? item.errorMessage : ''
                const transcriptDegraded = role === 'assistant' && isCompletedTranscriptDegraded(item)
                const hasHistoryError = !(transcriptDegraded && isTranscriptErrorCode(historyErrorCode))
                    && (!isBlankText(historyErrorCode) || !isBlankText(historyErrorMessage))
                // 全部调用都被隐藏（幻影卡 / 缺稳定 id）⇒ 不补空 text 段：那会留下一个空气泡。
                const allCallsHidden = (item.toolCalls ?? []).length > 0 && calls.length === 0
                const hasTextPart = !blankText || (calls.length === 0 && !allCallsHidden)
                // 聚合 reasoningContent 先形成无计时的模板；规范 segments 自带真实帧时间时由
                // orderedHistoryParts 透出，只有 segments 缺 reasoning 才用这个模板补回唯一思考段。
                // 通道缺 reasoningContent 则不出思考卡，也不新写持久化。
                const reasoningText = typeof item.reasoningContent === 'string' ? item.reasoningContent : ''
                const hasReasoningPart = !isBlankText(reasoningText)
                const textSeg = hasReasoningPart ? 1 : 0
                const toolSegBase = textSeg + (hasTextPart ? 1 : 0)
                const hasTextFrameTruncation = item.noticeCode !== undefined
                    || item.originalChars !== undefined || item.returnedChars !== undefined
                    || item.strategy !== undefined
                const legacyParts: MessagePart[] = [
                    ...(hasReasoningPart
                        ? [{kind: 'reasoning', seg: 0, text: reasoningText, streaming: false} as MessagePart]
                        : []),
                    ...(hasTextPart
                        ? [{
                            kind: 'text',
                            seg: textSeg,
                            text: item.text ?? '',
                            streaming: false,
                            // 裸 truncated 是消息级长度截断；有段级元数据时则保留旧帧的段级截断标记。
                            ...historyTruncationFields(item, {includeTruncated: hasTextFrameTruncation})
                        } as MessagePart]
                        : []),
                    ...calls.map((call, toolIndex): ToolPart => {
                        const name = call.name ?? ''
                        const state = !isNil(call.id) && call.id !== ''
                            ? item.toolCallStates?.[call.id]
                            : undefined
                        // 结局八态 **outcome 优先**（新载荷）—— 有合法 outcome 即用，缺/域外值才
                        // 回落 status 旧表（旧载荷 / resume 重建轮 T4 同口径，行为一字不动）。
                        // PENDING 不得被 outcome='unknown' 覆写成 failed；APPROVED 恢复为
                        // running + approved 决定，后续真实 outcome 仍可恢复执行结果，不冒充成功。
                        const statusDerived = state?.status !== undefined ? historyToolCallStatus(state.status) : null
                        const mappedStatus = statusDerived === 'pending'
                            ? statusDerived
                            : outcomeStatus(state?.outcome) ?? statusDerived
                        const kind = state?.kind
                        let matched: NonNullable<AiHistoryMessage['toolResponses']>[number] | undefined
                        if (!isNil(call.id) && call.id !== '') {
                            const hit = responseIndex.get(call.id)
                            if (hit) {
                                responseIndex.delete(call.id) // consume-on-match：命中即从索引摘除
                                matched = hit
                            }
                        }
                        const partStatus = mappedStatus ?? 'unknown'
                        const startLaunchOutcome = (name === 'start_export' || name === 'start_precheck')
                            && state?.outcome !== undefined && outcomeStatus(state.outcome) !== null
                            ? state.outcome as ToolOutcome
                            : undefined
                        const part: ToolPart = {
                            kind: 'tool',
                            seg: toolSegBase + toolIndex,
                            toolCallId: call.id,
                            name,
                            kind2: kind === 'CONFIRM' || kind === 'FRONTEND' || kind === 'BACKEND' ? kind : 'UNKNOWN',
                            status: partStatus,
                            args: call.arguments,
                            result: null,
                            // 结构化作业目标与预检展示摘要分别透传；旧 history 缺省时不从响应文本补造。
                            ...(state?.target ? {target: state.target} : {}),
                            ...(state?.preflight ? {preflight: state.preflight} : {}),
                            // 仅启动工具补回 outcome，供刷新后的段级总结去重判据使用（不扩成通用历史修复）。
                            ...(startLaunchOutcome !== undefined ? {outcome: startLaunchOutcome} : {}),
                            // 持久化的模型侧截断元数据随历史响应回到段上（刷新后角标/本地化 hover）。
                            ...historyTruncationFields(matched),
                            requiresAction: false
                        }
                        // 回读决策元数据三字段（历史路不读会让刷新回执卡不渲染）。decision 按当前词表白名单
                        // （approved/rejected/cancel）；decidedAt 按 Long 十进制字符串/数值归一；
                        // submittedValues 仅在已受理状态保留（含 failed/blocked/unknown；取消/拒绝/mismatch 不写），
                        // 解析/形状校验归口 parts.ts；start_export 可用批准后 arguments、precheck 可用 preflight.submission 兜底。
                        const cancelRejectOrMismatch = state?.code === TASK_CONTEXT_MISMATCH
                            || state?.userTextCode === TASK_CONTEXT_MISMATCH
                            || matched?.userTextCode === TASK_CONTEXT_MISMATCH
                            || state?.status === 'REJECTED' || state?.status === 'REJECTED_ARGUMENTS'
                            || state?.status === 'CANCELLED' || state?.status === 'FRONTEND_CANCELLED'
                            || state?.outcome === 'rejected' || state?.outcome === 'cancelled'
                        const acceptedFrontend = kind === 'FRONTEND'
                            && mappedStatus !== null && mappedStatus !== 'pending' && mappedStatus !== 'running'
                            && mappedStatus !== 'rejected' && mappedStatus !== 'cancelled' && mappedStatus !== 'skipped'
                        const acceptedConfirm = kind === 'CONFIRM'
                            && (state?.status === 'APPROVED' || state?.status === 'EXECUTED'
                                || state?.decision === 'approved')
                        const acceptsSubmittedValues = !cancelRejectOrMismatch
                            && (acceptedFrontend || acceptedConfirm)
                        if (state) {
                            if (state.decision === 'approved' || state.decision === 'rejected'
                                || state.decision === 'cancel') {
                                part.decision = state.decision
                            }
                            const decidedAt = toSafeEpochMs(state.decidedAt as number | string | null | undefined)
                            if (decidedAt !== null) {
                                part.decidedAt = decidedAt
                            }
                            if (acceptsSubmittedValues && typeof state.submittedValues === 'string') {
                                part.submittedValues =
                                    submittedValuesFromResult(name, state.submittedValues) ?? undefined
                            }
                            if (acceptsSubmittedValues && part.submittedValues === undefined
                                && (name === 'start_export' || name === 'start_precheck')) {
                                const snapshot = startLaunchSubmissionOf(name, undefined, call.arguments, state.preflight)
                                if (snapshot !== null) {
                                    part.submittedValues = snapshot
                                }
                            }
                        }
                        // start_review 权威结果：后端历史把工具结果原文放在 TOOL 条目 responseData，
                        // 仅成功终态且形状严格匹配时解析为 submittedValues（不采本地提交候选）。
                        if (name === 'start_review' && mappedStatus === 'succeeded'
                            && part.submittedValues === undefined && typeof matched?.responseData === 'string') {
                            part.submittedValues = submittedValuesFromResult(name, matched.responseData) ?? undefined
                        }
                        part.userTextCode = matched?.userTextCode === undefined ? state?.userTextCode : matched.userTextCode
                        if (cancelRejectOrMismatch && (state?.code === TASK_CONTEXT_MISMATCH
                            || state?.userTextCode === TASK_CONTEXT_MISMATCH
                            || matched?.userTextCode === TASK_CONTEXT_MISMATCH)) {
                            part.userTextCode = TASK_CONTEXT_MISMATCH
                        }
                        part.userTextArgs = matched?.userTextArgs === undefined ? state?.userTextArgs : matched.userTextArgs
                        if (matched) {
                            part.result = matched.responseData ?? null
                            if (matched.target || state?.target) {
                                // 响应与条目按字段互补；条目中的持久化任务事实在同名冲突时保持权威。
                                part.target = {...(matched.target ?? {}), ...(state?.target ?? {})}
                            }
                        }
                        // 只有"缺 status 且缺 outcome、无决策证据"才是 `unknown` 占位；带 decision/decidedAt/
                        // submittedValues 的条目已有真实结局，不登记占位（否则 hasDecidedToolPart 会误放行
                        // 挂起卡重建）。工具身份已是稳定 `call.id`，占位账不会再登记合成 id。
                        const placeholder = mappedStatus === null
                            && part.decision === undefined
                            && part.decidedAt === undefined
                            && part.submittedValues === undefined
                        if (placeholder) {
                            historyPlaceholderStatusIds.add(part.toolCallId)
                        } else {
                            historyPlaceholderStatusIds.delete(part.toolCallId)
                        }
                        return part
                    })
                ]
                // 没有稳定 toolCallId 的调用（含系统拒绝的幻影卡）也从段序里摘掉：条目的 segments
                // 仍可能带着它们的工具段，但这些调用已被 `calls` 过滤；不摘掉会让整条段序校验失败，
                // 连带把同一消息里的真实工具卡降级掉。文本段不受影响，正文内容照常保留。
                const visibleSegments = item.segments?.filter(
                    (segment) => segment.kind !== 'tool'
                        || (typeof segment.toolCallId === 'string' && validCallIds.has(segment.toolCallId))
                )
                const orderedParts = orderedHistoryParts(
                    visibleSegments === undefined ? item : {...item, segments: visibleSegments},
                    legacyParts
                )
                const ordered = orderedParts !== null && orderedParts.length > 0 ? orderedParts : null
                // 无可用段序时回退 legacyParts：正文仍按非空正文 → 非空思考 → 空正文 → 空思考取单一模板
                // （C188 停止态的关键：无调用空正文要保留同一轮唯一的非空 reasoning），同时保留全部工具段，
                // 不再只取单一文本而把工具卡一起吞掉。
                const fallbackPart = legacyParts.find((part) => part.kind === 'text' && !isBlankText(part.text))
                    ?? legacyParts.find((part) => part.kind === 'reasoning' && !isBlankText(part.text))
                    ?? legacyParts.find((part) => part.kind === 'text')
                    ?? legacyParts.find((part) => part.kind === 'reasoning')
                const fallbackParts = [
                    ...(fallbackPart ? [fallbackPart] : []),
                    ...legacyParts.filter((part) => part.kind === 'tool')
                ].map((part, seg) => ({...part, seg}))
                const parts = ordered ?? fallbackParts
                if (parts.length === 0) {
                    // 本条的段全被隐藏（例如整条只带一张槽位放行的幻影表单卡）⇒ 不产空消息；
                    // 下标登记给合并 pass，保证"按位游标"与 `entries` 不错位。
                    suppressedHistoryIndexes.add(index)
                    return []
                }
                const runId = typeof item.runId === 'string' && item.runId !== '' ? item.runId : null
                const logicalMessageId = role === 'assistant' && runId !== null ? assistantMessageId(runId) : null
                const message: ChatMessage = {
                    // 有 run 的助手与实时协议共用身份；history-数组下标只保留给旧数据展示。
                    id: logicalMessageId ?? `history-${idBase + index}`,
                    role,
                    content: '',
                    parts,
                    reasoning: '',
                    toolRuns: [],
                    pendingCall: null,
                    streaming: false,
                    done: true,
                    // 历史路时间戳 = 后端条目 metadata.timestamp（原样透传，仅展示用途）
                    timestamp: item.timestamp,
                    ...(logicalMessageId !== null ? {messageId: logicalMessageId} : {}),
                    ...(hasHistoryError ? {
                        code: !isBlankText(historyErrorCode) ? historyErrorCode : null,
                        errorCard: buildErrorCard(historyErrorCode, historyErrorMessage)
                    } : {}),
                    ...(transcriptDegraded ? {transcriptDegraded: true} : {}),
                    ...((typeof item.unconfirmed === 'boolean' && item.unconfirmed) || item.outcome === 'UNCONFIRMED' ? {unconfirmed: true} : {}),
                    // 服务端条目带 runId 时落消息，保留恢复链路的 run 归属（40 条记忆窗口通常无此键）
                    ...(runId !== null ? {runId} : {}),
                    // 只有明确的 stopped 元数据代表用户主动停止整轮；CANCELLED 也可能是 HITL 拒绝或放弃当前动作。
                    ...((typeof item.stopped === 'boolean' && item.stopped) ? {stopped: true} : {}),
                    // 截断专项：长度截断（finish_reason=length）的回答不完整 —— 刷新后仍要提示
                    ...((typeof item.truncated === 'boolean' && item.truncated) ? {truncated: true} : {})
                }
                deriveProjections(message)
                return [message]
            })
            // ── 后置 pass：同一非空 runId 的连续 ASSISTANT 合并（中间仅夹被跳过的 TOOL）──
            // 遇 USER/SYSTEM、runId 缺失或变化即断。parts 保留原条目顺序，工具仍按 toolCallId 对账。
            // drop：无 toolCalls、text/思考为空且无失败事实的 ASSISTANT 直接丢弃，不额外断窗。
            const mergedMessages: ChatMessage[] = []
            let builtCursor = 0
            let group: ChatMessage[] = []
            const flushGroup = (): void => {
                if (group.length === 0) {
                    return
                }
                if (group.length === 1) {
                    mergedMessages.push(head(group) as ChatMessage)
                } else {
                    // 合并：parts 顺次拼接（保留空 text 段），seg 全局单调重排（渲染 key = kind+'-'+seg）；
                    // 同 run 各成员本就共享 assistant-{runId}；工具与持久化 part 身份不因重排 seg 改变。
                    const headMessage = head(group) as ChatMessage
                    headMessage.parts = group.flatMap((member) => (member as ChatMessage).parts)
                        .map((part, seg) => ({...part, seg})) as MessagePart[]
                    for (const member of group) {
                        mergeMessageOutcomeFacts(headMessage, member as ChatMessage)
                    }
                    deriveProjections(headMessage) // 拼接 + 重 seg 后重派生投影（content/toolRuns 随 parts）
                    mergedMessages.push(headMessage)
                }
                group = []
            }
            for (const [historyIndex, item] of entries.entries()) {
                const type = (item.type || '').toUpperCase()
                if (type === 'TOOL') {
                    continue // 无消息产出（已跳过），不断窗
                }
                if (suppressedHistoryIndexes.has(historyIndex)) {
                    // 不产出消息的条目不推进游标，也不另造身份；后续 run 变化仍会断开合并窗。
                    continue
                }
                const message = builtMessages[builtCursor] as ChatMessage
                builtCursor += 1
                if (type === 'USER' || type === 'SYSTEM') {
                    flushGroup()
                    mergedMessages.push(message)
                    continue
                }
                // blank-drop 以构建后的 message.parts 为准：仅含空白 text/reasoning 且无错误事实的 assistant
                // 才是可丢弃的空白条目；含工具段或非空正文/思考的条目不得因 message 级聚合字段为空被丢弃。
                const blankParts = message.parts.every((part) =>
                    (part.kind === 'text' || part.kind === 'reasoning') && isBlankText(part.text))
                if (blankParts
                    && isNil(message.errorCard) && isNil(message.code) && (typeof message.transcriptDegraded !== 'boolean' || !message.transcriptDegraded)) {
                    continue // 空白条目仅丢弃，不额外断开同 run 合并窗
                }
                const previous = last(group)
                if (previous && (!previous.runId || !message.runId || previous.runId !== message.runId)) {
                    flushGroup()
                }
                group.push(message)
            }
            flushGroup()
            return mergedMessages
        },

        /**
         * B3：把 `/history.events` 的已提交压缩事实插回消息 parts。
         *
         * <p>定位：优先同 run 且包含 anchor 工具段的消息；否则同 run 最后一条 assistant；
         * 未知 run 不补节点。重复调用/与实时帧重叠由 `isCompactionEventInserted` 的 eventId 去重兜住。
         */
        applyHistoryCompactionEvents(events?: AiHistory['events']): void {
            if (isNil(events) || isEmpty(events)) {
                return
            }
            // 先 atMs，同毫秒按 eventId 的数值序号（c2 < c10）；解析失败才回退字符串序
            const ordered = [...events].sort(compareCompactionEvents)
            for (const event of ordered) {
                if (!event.runId || !event.eventId) {
                    continue
                }
                const hosts = this.messages.filter(
                    (item) => item.role === 'assistant' && item.runId === event.runId
                )
                if (hosts.length === 0) {
                    continue
                }
                const anchored = event.anchorToolCallId
                    ? hosts.find((item) => findToolPart(item, event.anchorToolCallId as string))
                    : undefined
                const target = anchored ?? last(hosts)
                if (!target) {
                    continue
                }
                const existing = this.messages.find((item) => item.parts.some(
                    (part) => part.kind === 'event' && part.eventId === event.eventId
                ))
                if (existing) {
                    applyExistingCompactionEvent(anchored, existing, event)
                    continue
                }
                isCompactionEventInserted(target, {
                    eventId: event.eventId,
                    anchorToolCallId: event.anchorToolCallId,
                    atMs: toSafeEpochMs(event.atMs) ?? undefined
                })
            }
        },

        /**
         * 分页：向前加载一页更早的展示历史（首屏只取最近 {@link HISTORY_PAGE_SIZE} 条）。
         *
         * <p>只**前插**，不重跑首屏链路：不替换整表、不重做镜像在途轮合并、不碰滚动跟随；
         * 视图位置由面板在 DOM 更新后补偿（见 AiPanel `loadEarlierHistory`）。
         * 较早分页不写 DONE 请求代次证据，也不推进 unconfirmed 的新鲜度；当前轮终局只认首屏响应。
         * `truncated`（容量裁掉）与本入口的 `hasMore`（还能向前取）是两件事，互不替代。
         */
        async loadEarlierHistory(): Promise<void> {
            if (this.versionStopped) {
                return
            }
            const cursor = this.historyNextCursor
            if (this.historyPageLoading || !this.historyHasMore || cursor === null) {
                return
            }
            const sid = this.sessionId
            const revision = this.historyRevision
            this.historyPageLoading = true
            try {
                const page = await aiApi.history(sid, {before: cursor, latest: HISTORY_PAGE_SIZE})
                // 首屏刷新或会话切换后，旧游标响应不得前插到新窗口。
                if (this.sessionId !== sid || this.historyNextCursor !== cursor
                    || this.historyRevision !== revision) {
                    return
                }
                const pageMessages = [...(page.messages ?? [])]
                const start = Math.max(0, this.historyOffset - pageMessages.length)
                const older = pageMessages.length > 0
                    ? this.buildHistoryMessages(pageMessages, start, this.historyWindowEntries)
                    : []
                this.prependHistoryMessages(older)
                if (pageMessages.length > 0) {
                    this.historyOffset = start
                    this.historyWindowEntries = markRaw([...pageMessages, ...this.historyWindowEntries])
                }
                this.historyTotal = historyTotalOf(page.total) ?? this.historyTotal
                this.historyHasMore = typeof page.hasMore === 'boolean' && page.hasMore
                this.historyNextCursor = page.nextCursor ?? null
                this.historyRevision = page.revision ?? revision
                this.historyEvents = page.events ?? this.historyEvents
                this.applyHistoryCompactionEvents(this.historyEvents)
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:5454')
                if (this.sessionId === sid) {
                    setNotice(this, 'ai.notice.historyEarlierFailed', undefined, 'error')
                }
            } finally {
                this.historyPageLoading = false
            }
        },

        /**
         * 分页：把更早一页的消息前插到当前消息流头部。
         *
         * <p>跨页边界若两侧都是同一非空 runId 的 assistant（页边界落在一轮中间，中间没有 USER/SYSTEM），
         * 按同口径合并成一条，避免同一轮被拆成两个气泡。保留**当前首条**的 id（屏上块的展开态不跳）。
         */
        prependHistoryMessages(older: ChatMessage[]): void {
            if (older.length === 0) {
                return
            }
            const headMessage = head(this.messages)
            const tail = last(older)
            if (headMessage && tail && headMessage.role === 'assistant' && tail.role === 'assistant'
                && headMessage.runId && tail.runId && headMessage.runId === tail.runId) {
                headMessage.parts = [...tail.parts, ...headMessage.parts]
                    .map((part, seg) => ({...part, seg})) as MessagePart[]
                mergeMessageOutcomeFacts(headMessage, tail, true)
                deriveProjections(headMessage)
                older = older.slice(0, -1)
            }
            this.messages = [...older, ...this.messages]
        },

        /**
         * 快照重建的**兜底出口** —— 未预期异常同样落 `currentError` 并保留现场。
         *
         * <p>`restoreSuspendedSnapshot` 只把 `runs/current` 的失败当错误处理；重建路径里若还有
         * 未预期异常（例如载荷形态异常），不接住就会以 rejected promise 结束且没有可见错误。
         * 这里把这两类失败合成同一个出口（不重复处理已登记的 `currentError`）。
         */
        async restoreSnapshotGuarded(
            preloaded?: SnapshotRecoveryPreload,
            commitHistory?: (probe?: RecoveryProbe | null) => void,
            historyGuard?: HistoryCommitGuard,
            projectedMessages?: () => ChatMessage[] | null
        ): Promise<void> {
            const sessionId = this.sessionId
            const targetHost = activeRoundHostId === null ? null : this.messages.find((item) => item.id === activeRoundHostId)
            // 无活动宿主时不以镜像/旧轮 activeRunId 作为归属基线：换会话与取数期间新轮由
            // sessionId/currentAbort/historyGuard 拒绝；识别快照后再做显式宿主 run 匹配。
            const activeHostRunId = activeRoundHostId === null ? null : (targetHost?.runId ?? '')
            const targetRunId = activeHostRunId ?? ''
            const targetMessageId = activeRoundHostId ?? ''
            const isOwner = (): boolean => this.isSnapshotRecoveryOwned(sessionId, targetRunId, targetMessageId)
            if (this.versionStopped) {
                return
            }
            const operation = beginRecoveryOperation(this)
            try {
                await this.restoreSuspendedSnapshot(isOwner, preloaded, commitHistory, historyGuard,
                    activeHostRunId, projectedMessages)
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:5463')
                // 问题3：停止后的恢复异常不写恢复失败现场（本轮已被放弃，不该再被恢复面收口）。
                if (isOwner() && !this.stopped && this.currentError === null) {
                    this.sealRecovery('current', error)
                }
            } finally {
                endRecoveryOperation(this, operation)
                if (!isOwner()) {
                    return
                }
                const autoRecovering = hasActiveAutoRecovery(this)
                if (this.currentError !== null && this.preparingRun === null && !autoRecovering
                    && (historyGuard?.isValid() ?? true)
                    && this.manualRecovery?.reason !== 'interrupted' && this.manualRecovery?.reason !== 'first-frame') {
                    this.sealRecordedRecovery()
                    this.publishManualRecovery({scope: 'current', reason: 'load', error: this.currentError})
                }
            }
        },

        /** 同 run 的 history 尚无终局时，保留 last-good 停止现场；真实终局到达后仍由 history 接管。 */
        shouldPreserveStoppedRound(entries: AiHistoryMessage[], mirrorMessages: ChatMessage[]): boolean {
            const tail = last(mirrorMessages)
            if (!tail || tail.role !== 'assistant' || typeof tail.stopped !== 'boolean' || !tail.stopped) {
                return false
            }
            const runId = tail.runId
            if (!runId) {
                return false
            }
            return !entries.some((item) => item.type.toUpperCase() === 'ASSISTANT' && item.runId === runId
                && typeof item.outcome === 'string' && !isBlankText(item.outcome))
        },

        /** 没有新的非降级 DONE 证据时保留 unconfirmed 宿主；后续只能由该证据 reconcile 清除。 */
        shouldPreserveUnconfirmedRound(entries: AiHistoryMessage[], mirrorMessages: ChatMessage[]): boolean {
            const tail = last(mirrorMessages)
            if (!tail || tail.role !== 'assistant' || typeof tail.unconfirmed !== 'boolean' || !tail.unconfirmed || !tail.runId) {
                return false
            }
            return !entries.some((item) => item.type.toUpperCase() === 'ASSISTANT' && item.runId === tail.runId
                && item.outcome === 'DONE' && !isTranscriptDegraded(item))
        },

        /** transcript 同样只由新的非降级 DONE 证据清除，空历史不删除宿主。 */
        shouldPreserveTranscriptRound(entries: AiHistoryMessage[], mirrorMessages: ChatMessage[]): boolean {
            const tail = last(mirrorMessages)
            if (!tail || tail.role !== 'assistant' || typeof tail.transcriptDegraded !== 'boolean' || !tail.transcriptDegraded || !tail.runId) {
                return false
            }
            return !entries.some((item) => item.type.toUpperCase() === 'ASSISTANT' && item.runId === tail.runId
                && item.outcome === 'DONE' && !isTranscriptDegraded(item))
        },

        /**
         * G3 / 刷新回归：把镜像里**仍在途**的那一轮对账进历史。
         *
         * <p>runId/messageId 定位唯一 UI 助手，part seq/toolCallId 对账内容。历史已有本轮助手时
         * 只更新这一条，未匹配的镜像版本不得克隆；历史没有本轮助手时才保留最新的一份镜像 tail。
         */
        mergeMirrorInFlightRound(
            historical: ChatMessage[],
            mirrorMessages: ChatMessage[],
            inFlight: boolean,
            preserveStoppedRound = false,
            preserveUncertainMirror = false
        ): ChatMessage[] {
            if ((!inFlight && !preserveStoppedRound) || mirrorMessages.length === 0) {
                return historical
            }
            const source = last(mirrorMessages)
            if (!source || source.role !== 'assistant') {
                return historical
            }
            const mirrorUser = findLast(mirrorMessages, (item) => item.role === 'user') ?? null
            const roundRunId = typeof source.runId === 'string' && source.runId !== ''
                ? source.runId
                : (mirrorUser?.runId ?? null)
            if (roundRunId === null) {
                return historical
            }
            const historyUserIndex = mirrorUser
                ? findHistoryRoundUserIndex(historical, mirrorUser, roundRunId)
                : -1
            const merged = [...historical]
            if (mirrorUser && historyUserIndex >= 0) {
                const historyUser = merged[historyUserIndex]
                if (historyUser && historyUser.timestamp === undefined && mirrorUser.timestamp !== undefined) {
                    historyUser.timestamp = mirrorUser.timestamp
                }
            }
            const roundTargets = roundAssistantMessages(merged, historyUserIndex, roundRunId)
            const logicalMessageId = assistantMessageId(roundRunId)
            const target = merged.find((message) => message.role === 'assistant'
                    && (message.id === logicalMessageId || message.messageId === logicalMessageId
                        || message.id === source.id
                        || (source.messageId !== undefined && message.messageId === source.messageId)))
                ?? assistantMessageByToolCallId(roundTargets, source)
                ?? head(roundTargets)
                ?? null
            if (mirrorUser && historyUserIndex < 0 && !merged.some((message) => message.id === mirrorUser.id)) {
                if (target) {
                    const targetIndex = merged.indexOf(target)
                    let hasPrecedingUser = false
                    for (let index = targetIndex - 1; index >= 0; index -= 1) {
                        const message = merged[index]
                        if (message?.role === 'system') {
                            continue
                        }
                        hasPrecedingUser = message?.role === 'user'
                        break
                    }
                    if (!hasPrecedingUser) {
                        merged.splice(targetIndex < 0 ? merged.length : targetIndex, 0, cloneMessage(mirrorUser))
                    }
                } else {
                    merged.push(cloneMessage(mirrorUser))
                }
            }
            if (!target) {
                const restored = cloneMessage(source)
                restored.runId = roundRunId
                restored.messageId = assistantMessageId(roundRunId)
                restored.id = restored.messageId
                merged.push(restored)
                return merged
            }

            target.runId = roundRunId
            target.messageId = assistantMessageId(roundRunId)
            if (target.timestamp === undefined && source.timestamp !== undefined) {
                target.timestamp = source.timestamp
            }
            copyRecoveryGapSources(source, target)
            const completedByHistory = hasHistoryCoveredMirrorRound(target, source)
            if (!completedByHistory) {
                canMergeMirrorRoundParts(target, source, !preserveUncertainMirror)
            }
            if (preserveStoppedRound) {
                target.stopped = true
            }
            if (last(merged) === target) {
                target.streaming = typeof source.streaming === 'boolean' ? source.streaming : true
                target.done = typeof source.done === 'boolean' ? source.done : false
            }
            return merged
        },

        /**
         * 历史整体替换后，把**镜像侧**的结局标记补回同一轮的助手消息上。
         *
         * <p>为什么需要：`/history` 只带正文/工具/stopped/truncated，**不带** errorCard/code/
         * unconfirmed/recoveryGap。一次失败轮在历史里就是一段 assistant 文本 —— 不加这一步，刷新
         * 后它就变成"一条完整回答"，用户再也看不到"这轮其实失败了/状态未确认"。
         *
         * <p>判据（宁可少补、不可错配）：
         * <ol>
         * <li>镜像末条是 assistant 且带任一**失败/中性**结局标记（`interrupted` 不搬，见下）；</li>
         * <li>历史末条 assistant 未带同类标记（历史口径优先，已有就不覆盖）；</li>
         * <li>两侧最后一条用户消息**归一后同句**（同一轮才补；对不上即放弃）。</li>
         * </ol>
         * 只补标记，不改正文/段/状态。archive-window 原因优先于普通去重；unconfirmed 先保留，
         * 后续只由同 runId 的 ASSISTANT DONE 清除。
         *
         * <p>`interrupted` 是断流（没有终态）的事实，与"历史里已有该轮完整 assistant"互斥：
         * 后者证明该轮正常完成，不能把断流标记搬到完成回答上。
         */
        carryMirrorOutcomeMarkers(historical: ChatMessage[], mirrorMessages: ChatMessage[]): void {
            const pair = mirrorOutcomePair(historical, mirrorMessages)
            if (!pair) {
                return
            }
            if (!pair.target.runId && pair.tail.runId) {
                pair.target.runId = pair.tail.runId
            }
            copyMirrorOutcomeMarkers(pair.target, pair.tail)
        },

        /**
         * 刷新后的挂起卡走"快照重建 + 增量续收"，禁止全量回放重建
         * （防双重渲染/孤儿过滤失效/死卡复活）。数据源为后端 runs/current 的 pendingEntries 快照，
         * 由本 action 在 loadHistory 完成后触发；历史/镜像既有的渲染形态一律兜底，不复制历史工具卡。
         *
         * 会话身份 / 轮次身份：本函数内部自带 await（runs/current），
         * 故**入口自持身份**——取数用入口捕获的 sid（不用写回时的 this.sessionId），
         * await 返回后、**任何写回之前必须二次对账**：会话已换（sid 不等）或同会话已起新轮
         * （`currentAbort` 句柄已被新连接替换）时，旧快照一律不得写回。否则：旧会话的挂起卡 /
         * activeForm / activeRunId 会落进新会话，并用旧快照 runId 覆盖在跑轮的 activeRunId
         * ⇒ 紧接着的 resumeSnapshotStream 会 abort 掉在跑轮自己的连接（死锁链）。
         *
         * **规则：本函数内任何新增 await 之后、写回之前都必须重新对账**（对账口径见下方守卫）。
         *
         * **孤儿轮也重建，且串行呈现。** 判据 ——
         * `entryStatus === 'PENDING'`、真实需要用户操作的 CONFIRM/FRONTEND 条目、`req !== false`。
         * `BACKEND` 与自动前端工具直接续跑、从不弹卡；`req === true` = 请求帧已发；
         * **缺键 = 无法判定的遗留轮**（是否发过帧已不可知）—— 按可建处理，否则整轮从界面消失、
         * 输入框永久禁用。显式 `req === false`（同批里请求帧还没轮到）不建卡，
         * 等实时帧到达（活轮行为不变）。
         *
         * 串行呈现与实时路径一致：本函数**只重建第一张**，同批其余待决条目排进
         * `restoredPendingQueue`；当前卡决完后由 {@link revealNextRestoredPendingCard} 就地补下一张。
         * 未发卡条目不渲染、不新增占位 UI；`suspended` 只按可重建的待人卡置位。
         *
         * **续收锚点 = 本页签在该 run 上实际已应用的 seq**（{@link appliedSeqOfRun}），不是快照的
         * `archiveMaxSeq`（服务端归档末号）：本端没收到的 `suspended` / 请求帧必须能补发回来。
         * 连接语义的 `awaitingInput` 另算：无卡的自动前端工具（`navigate_to` 等）同样是 park
         * （见 {@link isAwaitingClientEntry}），但**不**据此锁输入（`suspended` 仍只认待人卡）。
         */
        async restoreSuspendedSnapshot(
            isOwner: () => boolean,
            preloaded?: SnapshotRecoveryPreload,
            commitHistory?: (probe?: RecoveryProbe | null) => void,
            historyGuard?: HistoryCommitGuard,
            activeHostRunId: string | null = null,
            projectedMessages?: () => ChatMessage[] | null
        ): Promise<void> {
            let historyGuardRejected = false
            const canCommitHistory = (): boolean => {
                const valid = historyGuard?.isValid() ?? true
                if (!valid) {
                    historyGuardRejected = true
                }
                return valid
            }
            try {
                if (this.versionStopped) {
                    return
                }
                if (!canCommitHistory()) {
                    return
                }
                if (!isOwner() && commitHistory === undefined) {
                    return
                }
                // 停止只跳过快照重建；history 在 current 成功且完整后仍按独立提交权收口。
                if (this.stopped && commitHistory === undefined) {
                    return
                }
                if (this.clientRequestStopped && this.stoppedRunId === null && commitHistory === undefined) {
                    void this.cancelStoppedClientRequest()
                    this.sealLeftoverInFlight()
                    return
                }
                // Task 4 引导门：runs/current 属于对话域，必须带后端发号的会话。
                if (this.sessionId === '' && (await this.ensureSession()) === '') {
                    return
                }
                // 问题3：发号 await 期间用户可能已停止 —— 任何 await 之后写回前都要重判，旧现场一律不落。
                if (!canCommitHistory()) {
                    return
                }
                if (!isOwner() && commitHistory === undefined) {
                    return
                }
                if (this.stopped && commitHistory === undefined) {
                    return
                }
                const sid = this.sessionId
                const abortAtEntry = currentAbort
                let current: AiRunCurrent
                try {
                    if (preloaded?.error != null) {
                        throw preloaded.error
                    }
                    current = preloaded?.current ?? await aiApi.runsCurrent(sid)
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:5804')
                    if (!canCommitHistory()) {
                        return
                    }
                    if (!isOwner() || this.sessionId !== sid) {
                        return // 会话已换：过期失败不落进新会话
                    }
                    // 准备中读失败只记内部台账，保持现场并等待有界恢复收尾。
                    if (this.preparingRun) {
                        this.currentError = toLoadErrorView('current', error)
                        return
                    }
                    // current 失败不挡住同事务 history 的权威终态；只收口当前恢复 run，避免旧终态误清新未决。
                    if (commitHistory) {
                        const recoveryRunId = this.activeRunId
                        commitHistory()
                        const terminal = this.historyWindowEntries.find((item) => item.type.toUpperCase() === 'ASSISTANT'
                            && item.runId === recoveryRunId && typeof item.outcome === 'string' && !isBlankText(item.outcome)
                            && item.outcome !== 'UNCONFIRMED' && (!isTranscriptDegraded(item) || item.outcome === 'DONE'))
                        if (terminal?.runId && terminal.outcome) {
                            this.sealAuthoritativeTerminal(terminal.runId, {
                                snapshotStatus: terminal.outcome,
                                code: terminal.errorCode ?? null,
                                message: terminal.errorMessage ?? null,
                                cancelled: terminal.outcome === 'CANCELLED',
                                transcriptDegraded: isTranscriptDegraded(terminal)
                            })
                        }
                    }
                    this.sealRecovery('current', error)
                    return
                }
                // 取数窗口内的身份对账：sid 不等 = 会话已换；abort 句柄已换 = 同会话已起
                // 新轮 —— 两种都说明这份快照属于过期的现场，整体丢弃（含续收连接的建立）
                if (!canCommitHistory() || this.sessionId !== sid || currentAbort !== abortAtEntry) {
                    return
                }
                if (!isOwner() && !this.stopped && !this.clientRequestStopped) {
                    return
                }
                if (current.found && current.runId
                    && (!Array.isArray(current.pendingEntries) || typeof current.awaitingExternal !== 'boolean')) {
                    this.sealRecovery('current', new ApiError('Run snapshot incomplete', 500, 'RUN_SNAPSHOT_INCOMPLETE', null))
                    return
                }
                // 真实活动宿主存在时，快照 run 必须与宿主 run 一致；不匹配时不得写回任何快照事实或续收。
                if (activeHostRunId !== null && current.found && current.runId
                    && activeHostRunId !== current.runId) {
                    return
                }
                if (this.stopped || this.clientRequestStopped) {
                    if (canCommitHistory()) {
                        commitHistory?.()
                    }
                    return
                }
                let pendingEntries: AiRunCurrentEntry[] = []
                let restoreKey = ''
                let pendingSignature = ''
                if (current.found && current.runId && current.awaitingExternal) {
                    pendingEntries = sortedPendingEntries(current.pendingEntries)
                    // 判重锚点与首次续收保持同一口径：优先用本次即将提交的投影消息（不写回），
                    // 其余恢复入口仍用当前 messages。判重命中必须在任何历史覆盖/快照清场之前整段跳过。
                    const anchorMessages = projectedMessages?.() ?? this.messages
                    const appliedSeq = appliedSeqOfRun(this.runSeq, anchorMessages, current.runId)
                    const sameRunHost = findLast(anchorMessages,
                        (item) => item.role === 'assistant' && item.runId === current.runId) ?? null
                    const anchorHost = findInFlightHostIn(anchorMessages) ?? sameRunHost
                    const hasLocalProgress = anchorHost !== null && hasProgressMessage(anchorHost)
                    const replay = recoveryReplayAnchor(appliedSeq, hasLocalProgress, current.archiveMaxSeq)
                    restoreKey = JSON.stringify([sid, current.runId, replay.lastSeq])
                    pendingSignature = JSON.stringify(pendingEntries.map((entry) => [
                        entry.toolCallId, entry.entryStatus, entry.req, entry.kind, entry.name, entry.arguments
                    ]))
                    if (completedSnapshotRestores.get(restoreKey) === pendingSignature) {
                        return
                    }
                }
                const applySnapshotFacts = (): boolean => {
                    if (!canCommitHistory()) {
                        return false
                    }
                    const sharedStop = current.found && current.runId !== null
                        && hasStoppedRun(sid, current.runId, this.sessionIdentity)
                    if (sharedStop && current.runId) {
                        this.stoppedRunId = current.runId
                    }
                    const tombstoneRunId = this.stoppedRunId
                    if (tombstoneRunId !== null && current.found && current.runId === tombstoneRunId) {
                        this.sealLeftoverInFlight()
                        if (!isTerminalRunStatus(current.snapshotStatus) && canBeginTombstoneRecancel(tombstoneRunId)) {
                            void this.cancelStoppedRun(tombstoneRunId, this.sessionIdentity)
                        }
                        return false
                    }
                    this.clearPreparingRun()
                    this.restoredPendingQueue = []
                    this.clearQueuedForms()
                    this.currentError = null
                    if (current.found && current.runId) {
                        this.clearRecoveryGap()
                    }
                    const expiryAnchor = runExpiryAnchorOf(current, Date.now())
                    if (expiryAnchor === null && this.runExpiry !== null
                        && runExpiryRemainingMs(this.runExpiry, Date.now()) <= 0) {
                        this.runExpiry = {...this.runExpiry, remainingMs: 0, receivedAtMs: Date.now()}
                    } else {
                        this.runExpiry = expiryAnchor
                    }
                    return true
                }
                if (preloaded === undefined && !applySnapshotFacts()) {
                    return
                }
                let probe: RecoveryProbe | null = null
                const preloadedInFlightHost = !current.found || !current.runId
                    ? findLast(this.messages, (item) => item.role === 'assistant'
                    && !item.done
                    && item.runId !== undefined
                    && item.runId !== '') ?? null
                    : null
                const recoveryRunId = preloadedInFlightHost?.runId ?? this.activeRunId
                if ((!current.found || !current.runId) && recoveryRunId && preloadedInFlightHost) {
                    const recoveryStopped = (this.stoppedRunId !== null && recoveryRunId === this.stoppedRunId)
                        || hasStoppedRun(sid, recoveryRunId, this.sessionIdentity)
                    if (!recoveryStopped) {
                        probe = await probeReattach(recoveryRunId)
                        if (!canCommitHistory() || this.sessionId !== sid || currentAbort !== abortAtEntry) {
                            return
                        }
                        if (this.stopped || this.clientRequestStopped) {
                            if (canCommitHistory()) {
                                commitHistory?.()
                            }
                            return
                        }
                        if (!isOwner() || this.stoppedRunId === recoveryRunId
                            || hasStoppedRun(sid, recoveryRunId, this.sessionIdentity)) {
                            return
                        }
                    }
                }
                if (canCommitHistory()) {
                    commitHistory?.(probe)
                }
                if (preloaded !== undefined && !applySnapshotFacts()) {
                    return
                }
                if (!current.found || !current.runId) {
                    if (recoveryRunId && ((this.stoppedRunId !== null && recoveryRunId === this.stoppedRunId)
                        || hasStoppedRun(sid, recoveryRunId, this.sessionIdentity))) {
                        this.stoppedRunId = recoveryRunId
                        this.sealLeftoverInFlight()
                        return
                    }
                    if (probe?.preparing) {
                        this.notePreparingState(probe.preparing.runId, probe.preparing.elapsedMs)
                        return
                    }
                    if (probe?.status === 200 && isTerminalRunStatus(probe.runStatus ?? probe.snapshotStatus) && recoveryRunId && preloadedInFlightHost) {
                        this.sealAuthoritativeTerminal(recoveryRunId, probe, preloadedInFlightHost.id)
                        return
                    }
                    if (probe?.status === 200 && recoveryRunId && preloadedInFlightHost) {
                        void this.reattachActive(recoveryRunId, {
                            hostMessageId: preloadedInFlightHost.id,
                            lastSeq: this.runSeq[recoveryRunId] ?? '0',
                            awaitingInput: probe.snapshotStatus === 'SUSPENDED'
                                && this.hasHostPendingCard(preloadedInFlightHost.id)
                        })
                        return
                    }
                    if (probe !== null && (probe.status === 0 || probe.status >= 500)) {
                        this.sealRecovery('current', new ApiError('Reattach probe failed', probe.status, String(probe.status), null))
                        return
                    }
                    this.sealLeftoverInFlight()
                    return
                }
                // 已决条目先对账，再决定是否续收：轮次已不等待外部输入时，本地 unknown/running/pending 仍需要
                // 被这份权威结局纠正；否则“重新载入”只刷新正文，卡片永远保持旧状态。
                for (const entry of current.pendingEntries) {
                    if (entry.entryStatus === 'PENDING') {
                        // 权威仍报 PENDING：本页签的提交/决策只是未受理的本地尝试，收敛成可重试/可填。
                        // 生成式表单另有单例/在途锁要收口，走 GF-only 版本；其余条目（含自动前端工具）
                        // 只做段/草稿对账，不碰单飞锁。
                        if (entry.kind === 'FRONTEND' && entry.name === GENERATIVE_FORM_TOOL) {
                            this.reconcileUnconfirmedGenerativeForm(entry.toolCallId)
                        } else {
                            this.reconcileUnconfirmedPendingEntry(entry.toolCallId)
                        }
                        continue
                    }
                    // 确认门按权威裁决落只读回执（APPROVED→执行中 / EXECUTED→已批准 / REJECTED→已拒绝）：
                    // 历史在结算前仍是 PENDING，只纠 status 会留下可点的双按钮或丢掉 decision/decidedAt。
                    if (entry.kind === 'CONFIRM') {
                        const authority = entry as AiRunCurrentEntry & {outcome?: unknown; executed?: unknown}
                        const receipt = gateReceiptOfStatus(entry.entryStatus, authority.outcome, authority.executed)
                        if (receipt) {
                            this.applyGateReceipt(entry.toolCallId, {
                                ...receipt,
                                ...(typeof entry.arguments === 'string' ? {args: entry.arguments} : {}),
                                ...(entry.preflight ? {preflight: entry.preflight} : {})
                            }, current.pendingEntries)
                            continue
                        }
                    }
                    const mapped = snapshotTerminalStatus(entry)
                    const part = this.messages
                        .map((item) => findToolPart(item, entry.toolCallId))
                        .find((value): value is ToolPart => value !== null) ?? null
                    const generativeForm = part !== null
                        && part.kind2 === 'FRONTEND' && part.name === GENERATIVE_FORM_TOOL
                    // 权威非 PENDING 即权威终态：本地 pending 只是"未受理/未知"的本地事实
                    //（取消回包丢失时保持的结果待确认），不是证据；GF 不纠正就会留下永久无操作残卡。
                    const correctable = part !== null && (part.status === 'running'
                        || isFrameDecidedPendingStatus(part.status)
                        || (generativeForm && part.status === 'pending'))
                    if (mapped && correctable) {
                        this.applyFrontendToolTerminal(entry.toolCallId, mapped)
                        if (generativeForm) {
                            // 同一份快照同步收口本地表单面：活动/排队卡、恢复队列、草稿与在途锁一起收，
                            // 只改段会留下"没有卡体却仍占着待人位"的残段。
                            this.restoredPendingQueue = this.restoredPendingQueue
                                .filter((item) => item.toolCallId !== entry.toolCallId)
                            this.settleActiveForm(entry.toolCallId)
                            clearFormDraft(entry.toolCallId)
                            clearFormRejection(entry.toolCallId)
                            frontendToolsInFlight.delete(entry.toolCallId)
                        }
                    }
                }

                if (!isOwner()) {
                    return
                }
                if (!current.awaitingExternal) {
                    // G2：**在途轮静默续收**。covers RUNNING（纯文本/工具执行中）与 SUSPENDED 但条目
                    // 全决的中间态。用户看不到任何"重挂"概念：不弹横幅、不写占位文案、不出现 runId。
                    // 不 await：续收是长连接，loadHistory 不能被它拖住（loading 已在分支内同步置位）。
                    void this.restoreInFlightRound(current)
                    return
                }

                if (!isOwner()) {
                    return
                }
                // 重建（M-2b）：PENDING + 真实待人卡 + req !== false（缺键 = 孤儿轮，可建）。
                // - PENDING：已决条目不重建挂起卡（勘误 4 同口径：hasDecidedPendingResidue / isFrameDecidedPendingStatus）；
                // - kind：BACKEND 与自动 FRONTEND 工具不弹卡；表单、表格预览、上传交接与 CONFIRM 才等人；
                // - req：显式 false 的同批条目等实时帧，不进队列（活轮行为不变）。
                // 串行呈现：只建第一张，其余进 `restoredPendingQueue`，决完一张补一张。
                const restorable = pendingEntries.filter(isRestorablePendingEntry)
                // 本页签已点过（提交值/决策/迁移中的提交态）的条目：可能快照仍报 PENDING，
                // 但不能再当成"第一张待人卡"，否则后面的真未决卡永远补不出来。
                const hasLocalDecisionEvidence = (toolCallId: string): boolean => {
                    const part = this.messages
                        .map((message) => findToolPart(message, toolCallId))
                        .find((value) => value !== null) ?? null
                    return part?.submittedValues !== undefined
                        || part?.decision !== undefined
                        || part?.decidedAt !== undefined
                        || this.gateSubmissions[toolCallId] !== undefined
                }
                const first = restorable.find((entry) => !this.hasDecidedPendingResidue(entry.toolCallId)
                    && !hasLocalDecisionEvidence(entry.toolCallId)) ?? null
                // 连接语义与"能不能建卡"分开：自动前端工具（`navigate_to` 等）没有可重建的卡，但请求帧已发、
                // 后端正等这一条的回灌 —— 仍属 park。少算它，服务端的正常收流会被判成断流并误报"结果可能不完整"。
                // 已在本页签落定（本地已决残留）的条目不构成"有人在等"：awaitingInput 必须与**有效**条目一致，
                // 否则会按永久 park 静默收流（⑤）。
                const awaitingInput = first !== null
                    || pendingEntries.some((entry) => isAwaitingClientEntry(entry)
                        && !this.hasDecidedPendingResidue(entry.toolCallId))
                const appliedSeq = appliedSeqOfRun(this.runSeq, this.messages, current.runId)
                // 宿主只认本轮；绝不把新一轮帧写进上一轮已经完成的回答。
                const sameRunHost = findLast(
                    this.messages,
                    (item) => item.role === 'assistant' && item.runId === current.runId
                ) ?? null
                const inFlightHost = this.findInFlightHost() ?? sameRunHost
                // 本页有帧锚点就用实际序号；只有本地已有正文/工具进度才从归档尾续收并标缺口；
                // 空宿主（无镜像、无本地进度）必须从 0 全量重放，否则已归档的前缀不会补发。
                // 锚点在 rebuildPendingCard 之前选择：快照重建卡只证明服务端待决，不算本页已应用进度。
                const hasLocalProgress = inFlightHost !== null && hasProgressMessage(inFlightHost)
                const replay = recoveryReplayAnchor(appliedSeq, hasLocalProgress, current.archiveMaxSeq)
                const resumeAnchor = replay.lastSeq
                if (replay.recoveryGap && inFlightHost !== null) {
                    inFlightHost.recoveryGap = true

                }
                if (!isOwner()) {
                    return
                }
                if (pendingEntries.length > 0) {
                    this.activeRunId = current.runId
                }
                // 只有真实可重建的待人卡才锁输入；自动工具/BACKEND/req=false 不制造假挂起。
                this.suspended = first !== null
                rememberRecoveryEntries(current.runId, current)
                const noteRestored = (): void => {
                    completedSnapshotRestores.set(restoreKey, pendingSignature)
                }
                const host = first ? this.rebuildPendingCard(first, current.runId) : null
                this.restoredPendingQueue = restorable.filter((entry) => entry !== first
                    && !hasLocalDecisionEvidence(entry.toolCallId))
                this.backfillRestoredGenerativeForms(current.runId)
                if (pendingEntries.length > 0) {
                    this.drivePendingFrontendTools(current.runId, pendingEntries, host?.id ?? inFlightHost?.id)
                }
                if (host) {
                    void this.resumeSnapshotStream(current.runId, resumeAnchor, host.id, awaitingInput, noteRestored)
                    return
                }
                if (pendingEntries.length === 0) {
                    return
                }
                void this.resumeSnapshotStream(current.runId, resumeAnchor, inFlightHost?.id, awaitingInput, noteRestored)
            } finally {
                if (!historyGuardRejected) {
                    historyGuard?.settle()
                }
            }
        },

        /** 快照中的自动前端工具只按可证明事实恢复；没有“按名称补跑”的通道。 */
        drivePendingFrontendTools(
            runId: string,
            entries: readonly AiRunCurrentEntry[],
            fallbackHostId?: string
        ): number {
            if (this.versionStopped || this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                return 0
            }
            let driven = 0
            for (const entry of entries) {
                if (entry.entryStatus !== 'PENDING' || entry.kind !== 'FRONTEND'
                    || typeof entry.req !== 'boolean' || !entry.req || isRestorablePendingEntry(entry)) {
                    continue
                }
                const toolCallId = entry.toolCallId
                if (this.hasDecidedPendingResidue(toolCallId) || frontendToolsInFlight.has(toolCallId)) {
                    continue
                }
                const journal = readFrontendToolJournal(this.sessionIdentity, this.sessionId, runId, toolCallId)
                const fact = snapshotExecutionFact(entry)
                const frame = {
                    type: 'frontend_tool_request',
                    runId,
                    toolCallId,
                    name: entry.name,
                    ...(typeof entry.arguments === 'string' ? {args: entry.arguments} : {})
                } as Extract<SseFrame, { type: 'frontend_tool_request' }>
                // 已有认领说明执行权在别处；没有真实结果可供本页签结算时不得抢跑。
                if (journal?.state !== 'completed' && fact === 'claimed') {
                    continue
                }
                const host = this.messages.find((item) => item.parts.some(
                        (part): boolean => part.kind === 'tool' && part.toolCallId === toolCallId
                    ))
                    ?? (fallbackHostId
                        ? this.messages.find((item) => item.id === fallbackHostId && item.role === 'assistant')
                        : undefined)
                    ?? this.findInFlightHost()
                    ?? this.messages.find((item) => item.role === 'assistant' && item.runId === runId)
                    ?? this.appendAssistantMessage('')
                host.runId = runId
                host.messageId = assistantMessageId(runId)
                const existing = findToolPart(host, toolCallId)
                if (existing !== null) {
                    this.upsertToolPart(host, {
                        toolCallId,
                        name: entry.name,
                        kind2: 'FRONTEND',
                        args: entry.arguments ?? existing.args,
                        requiresAction: false
                    }, false)
                    deriveProjections(host)
                }
                const round = captureRound(this.sessionId, runId, true)
                frontendToolsInFlight.add(toolCallId)
                enqueueFrontendTool(
                    host.id,
                    () => isStillSameRound(round, this.sessionId, this.activeRunId ?? null),
                    () => this.canRunFrontendToolAttempt(host, frame, round),
                    () => frontendToolsInFlight.delete(toolCallId)
                )
                // 自动前端工具只让后端等待回灌，不在面板伪造一张“待人确认”的挂起态。
                driven += 1
            }
            return driven
        },

        /** 权威运行终态按事实封宿主并复用正常终帧清理；不伪造 terminal frame。 */
        sealAuthoritativeTerminal(
            runId: string,
            facts: AuthoritativeTerminalFacts & { lastFrame?: SseFrame | null },
            hostMessageId?: string | null
        ): void {
            authoritativeTerminalSealedRunId = runId
            const frame = facts.lastFrame ?? null
            const code = facts.code ?? (frame?.type === 'error' ? frame.code : null)
            const message = facts.message ?? (frame?.type === 'error' ? frame.message : null)
            const unconfirmed = (typeof facts.unconfirmed === 'boolean' && facts.unconfirmed) || code === 'TURN_UNCONFIRMED'
                || (frame !== null && isUnconfirmedTerminal(frame))
            const cancelled = (typeof facts.cancelled === 'boolean' && facts.cancelled) || isCancelledTerminalError({code})
                || (frame?.type === 'done' && (typeof frame.cancelled === 'boolean' && frame.cancelled))
            const transcriptDegraded = typeof facts.transcriptDegraded === 'boolean' && facts.transcriptDegraded
                || (frame !== null && isCompletedTranscriptDegraded(frame))
            const explicitStatus = (facts.runStatus ?? facts.snapshotStatus ?? '').toUpperCase()
            const normalized = cancelled ? 'CANCELLED' : explicitStatus !== '' ? explicitStatus
                : frame?.type === 'done' ? 'DONE' : 'FAILED'
            const hosts = this.messages.filter((item) => item.role === 'assistant' && item.runId === runId
                && (isNil(hostMessageId) || item.id === hostMessageId))
            const hasUnconfirmed = unconfirmed || hosts.some((host) => typeof host.unconfirmed === 'boolean' && host.unconfirmed)
            const hasTranscriptDegraded = transcriptDegraded || hosts.some((host) => typeof host.transcriptDegraded === 'boolean' && host.transcriptDegraded)
            const failed = normalized === 'FAILED' || normalized === 'REJECTED' || hasUnconfirmed
            const unconfirmedRecoveryRegistered = hasUnconfirmed && hasTerminalFollowupRecovery(this, runId)
            const transcriptRecoveryRegistered = hasTranscriptDegraded
                && this.manualRecovery?.reason === 'transcript-degraded'
            roundTerminalSeq += 1
            this.clearClientRequestRound()
            this.clearCompactingMessages()
            this.clearPreparingRun()
            this.streamInterrupted = false
            this.currentError = null
            if (!unconfirmedRecoveryRegistered && !transcriptRecoveryRegistered) {
                this.clearManualRecovery()
                if (!hasUnconfirmed && !hasTranscriptDegraded) {
                    if (this.historyError === null) {
                        cancelAutoRecovery()
                        clearRecoveryOperations(this)
                    } else {
                        cancelAutoRecovery('preparing')
                        cancelAutoRecovery('first-frame')
                        cancelAutoRecovery('purged')
                        if (currentAutoRecoveryOperation(this, 'history') === undefined) {
                            clearRecoveryOperations(this)
                        }
                    }
                    clearTerminalHistoryFollowups(this.sessionId)
                }
            }
            const terminalUserStopped = frame && (frame.type === 'done' || frame.type === 'error')
                ? frame.userStopped
                : undefined
            for (const host of hosts) {
                host.streaming = false
                host.done = true
                delete host.interrupted
                delete host.interruptedReason
                sealTrailingStreamPart(host)
                expireResidueToolParts(host)
                // 没有 done/error 终帧时，CANCELLED 快照不能证明主动停止；已有本地 stopped 事实保持不动。
                if (cancelled && (frame?.type === 'done' || frame?.type === 'error') && terminalUserStopped !== false) {
                    host.stopped = true
                } else if (!cancelled && hasUnconfirmed) {
                    host.code = code ?? host.code ?? null
                    host.errorCard = null
                    if (!unconfirmedRecoveryRegistered) {
                        this.recoverUnconfirmedTerminal(host)
                    }
                } else if (!cancelled) {
                    if (code !== null) {
                        host.code = code
                        host.errorCard = buildErrorCard(code, message ?? translate('ai.notice.chatRequestFailed'))
                    } else if (failed && !hasOtherFailurePresentation(host)) {
                        host.code = ErrorCode.AI_RUN_FAILED
                        host.errorCard = buildErrorCard(ErrorCode.AI_RUN_FAILED, translate('ai.notice.chatRequestFailed'))
                    }
                    if (hasTranscriptDegraded) {
                        if (!transcriptRecoveryRegistered) {
                            this.recoverTranscriptDegradedTerminal(host)
                        }
                    } else {
                        host.unconfirmed = false
                        if (normalized === 'DONE') {
                            delete host.transcriptDegraded
                            clearTranscriptErrorPresentation(host)
                        }
                    }
                }
                deriveProjections(host)
            }
            if (cancelled) {
                this.cancelRoundParts(runId)
                this.lastRoundOutcome = 'cancelled'
            } else if (hasUnconfirmed) {
                this.lastRoundOutcome = 'unconfirmed'
            } else if (failed) {
                this.lastRoundOutcome = 'error'
            } else if (normalized === 'DONE' || hasTranscriptDegraded) {
                const otherFailure = hosts.some((host) => hasOtherFailurePresentation(host))
                this.lastRoundOutcome = otherFailure ? 'error' : 'ok'
            }
            this.cleanupTerminalInteractionState()
            this.clearGateSubmissions()
            this.clearBusyRunOnTerminal(runId)
            clearPendingToolPartSeqs(runId)
            this.forgetRunStreamDrive(runId)
            clearRecoveryEntries(runId)
            this.loading = false
            this.suspended = false
            this.writeMirrorNow()
        },

        /**
         * 在途轮续收只补有序差量；既有历史/镜像段永不清空后重放。
         *
         * <p>边界（C193-2 窄方案）：本入口**不**把锚点抬到持久物化边界 ——
         * `persistentMaterializedToolSeq` 只在 {@link resumeSnapshotStream} 生效。这里没有快照补卡，
         * 宿主末尾仍是文本段时重放 delta 走 `openStreamPart` 的续写口径；保持原 `appliedSeq` 锚点，
         * 不扩大行为面。
         */
        async restoreInFlightRound(current: AiRunCurrent): Promise<void> {
            const runId = current.runId
            if (!runId || this.versionStopped) {
                return
            }
            if (this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                this.stoppedRunId = runId
                this.sealLeftoverInFlight()
                return
            }
            const unconfirmedHost = findLast(this.messages, (item) => item.role === 'assistant'
                && item.runId === runId && (typeof item.unconfirmed === 'boolean' && item.unconfirmed))
            if (unconfirmedHost) {
                this.activeRunId = runId
                this.sealAuthoritativeTerminal(runId, {
                    unconfirmed: true,
                    code: unconfirmedHost.code
                }, unconfirmedHost.id)
                return
            }
            if (isTerminalRunStatus(current.snapshotStatus)) {
                this.sealAuthoritativeTerminal(runId, {snapshotStatus: current.snapshotStatus})
                return
            }
            this.activeRunId = runId
            this.stopped = false
            this.streamInterrupted = false
            this.suspended = false
            this.loading = true
            if (this.canJoinRunStream(runId) || !this.canDriveRunStream(runId)) {
                return
            }
            let host = this.findInFlightHost() ?? findLast(
                this.messages,
                (item) => item.role === 'assistant' && item.runId === runId
            ) ?? null
            if (!host) {
                host = this.appendAssistantMessage('')
            }
            host.runId = runId
            host.messageId = assistantMessageId(runId)
            host.streaming = true
            host.done = false
            reopenRecoveredStreamPart(host)
            delete host.interrupted
            delete host.interruptedReason
            rememberRecoveryEntries(runId, current)
            const appliedSeq = appliedSeqOfRun(this.runSeq, this.messages, runId)
            const replay = recoveryReplayAnchor(appliedSeq, hasProgressMessage(host), current.archiveMaxSeq)
            const lastSeq = replay.lastSeq
            if (replay.recoveryGap) {
                host.recoveryGap = true

            }
            await this.reattachActive(runId, {hostMessageId: host.id, lastSeq})
        },

        /**
         * 在途轮的宿主**只认本轮** —— 绝不回落到已收尾的上一轮。
         *
         * <p>
         * 若回落到「最后一条助手消息」：本轮在本地没有宿主（镜像被启动期空写清掉、第 2 轮刚开还没有
         * 助手消息、私有模式写不了 sessionStorage…）时，上一轮那条回答就被本轮帧覆盖 ——
         * 现场会变成 `[user1, assistant(第2轮内容), user2]`：第 1 轮回答被吞，且回答排在提问之前。
         *
         * <p>
         * 判据（结构性的"答案位"）：**最后一条用户消息之后**的助手消息才是本轮的宿主 —— 本轮的回答
         * 必然排在它自己的提问之后。该窗口内只认 `!done` 那条（镜像 `inFlight` 落在
         * `loadHistory` 里被归一成未收尾，见 G2），窗口为空/只有已收尾消息即返回 null，
         * 由调用方**新建**宿主。新建的代价只是多一条气泡；回落覆盖的代价是把上一轮的正文毁掉
         * 并让两轮顺序错乱 —— 两者不对等，前者才是可接受的兜底。
         */
        findInFlightHost(): ChatMessage | null {
            let lastUserIndex = -1
            for (let index = this.messages.length - 1; index >= 0; index -= 1) {
                if (this.messages[index]?.role === 'user') {
                    lastUserIndex = index
                    break
                }
            }
            for (let index = this.messages.length - 1; index > lastUserIndex; index -= 1) {
                const item = this.messages[index]
                if (item && item.role === 'assistant' && !item.done) {
                    return item
                }
            }
            return null
        },

        /**
         * 该宿主消息（省略 = 本轮在途宿主）上是否还挂着**待人卡**（`requiresAction` 工具段）。
         *
         * <p>用途：probe 的 200 体只给快照状态（`SUSPENDED`），不足以证明屏上还有待人卡 —— 没有卡时
         * 按 park 建连就会变成"永久 park + 静默收流"（⑤）。这里只读既有段，不新建任何状态；判据与
         * 面板的挂起投影同源（`requiresAction=true` 的工具段）。
         */
        hasHostPendingCard(hostMessageId?: string): boolean {
            const host = hostMessageId
                ? this.messages.find((item) => item.id === hostMessageId) ?? null
                : this.findInFlightHost()
            return host !== null && host.parts.some(
                (part) => part.kind === 'tool' && (typeof part.requiresAction === 'boolean' && part.requiresAction)
            )
        },

        /**
         * 把镜像留下的"未收尾"助手消息就地封口（后端已无在途轮时）。
         *
         * <p>
         * 不封口的代价：刷新后光标一直"在流"、且镜像被下一次写入继续标成 inFlight，
         * 于是每次刷新都去续收一个不存在的轮（空转）。
         *
         * <p><b>这是"未确认完整"的封口</b>（⑥）：被封的那一条没有收到终帧，只是权威侧证明不了它还在跑。
         * 因此必须落消息级 `interrupted`（入镜像：`mirrorMessageOf` 白名单含它），否则刷新后它会被当成
         * 一条正常完成的回答 —— 快捷动作、「继续」入口、缺口提示全部失真，而且第二次刷新依旧如此。
         * 已标记停止（`stopped`）的轮不写：停止是用户决定，不是断流。
         */
        sealLeftoverInFlight(): void {
            let sealed = false
            for (const message of this.messages) {
                if (message.role !== 'assistant' || message.done) {
                    continue
                }
                message.streaming = false
                message.done = true
                if (typeof message.stopped !== 'boolean' || !message.stopped) {
                    message.interrupted = true
                }
                sealTrailingStreamPart(message)
                deriveProjections(message)
                sealed = true
            }
            if (sealed) {
                this.loading = false
                this.suspended = false
                this.writeMirrorNow()
            }
        },

        /**
         * 重挂 / 续收连接**耗尽**后就地封口本轮宿主。
         *
         * <p>为什么必须封口：`onClose({terminal:false})` 只把 `loading` 复位、不改消息 ——
         * `done=false + streaming=true` 会一直留在屏上（光标永远在闪、"这一轮还在跑"），
         * 而连接早就没了。断流是事实，但**不是**"仍在生成"：封口 + 既有断流提示才是完整口径。
         *
         * <p>只封**消息**（streaming/done/段），不置 `recoveryGap`、不出错误卡、不碰待决段：
         * 卡片仍归用户动作或既有终帧收口。
         *
         * <p>
         * 兜底查找**只认同一个 run 的宿主**（`runId` 与
         * {@link activeStreamRunId} / {@link activeRunId} / 显式传入的 `runId` 相等）。若回落到
         * "最后一条未收尾助手消息"，在没有宿主 id 的续收（`resumeSnapshotStream` 的无卡挂流）里
         * 会封到**与本轮无关**的另一条半截回答上。
         */
        sealInterruptedHost(hostMessageId?: string | null, runId?: string | null): void {
            const run = runId ?? this.activeStreamRunId ?? this.activeRunId
            const isSameRun = (item: ChatMessage): boolean => run !== null && item.runId === run
            const host = (hostMessageId ? this.messages.find((item) => item.id === hostMessageId) : undefined)
                ?? (activeRoundHostId !== null
                    ? this.messages.find((item) => item.id === activeRoundHostId)
                    : undefined)
                ?? findLast(
                    this.messages,
                    (item) => item.role === 'assistant' && !item.done && isSameRun(item)
                )
            if (!host || host.role !== 'assistant' || host.done) {
                return
            }
            host.streaming = false
            host.done = true
            // 断流是消息级事实（入镜像）：刷新后仍能出唯一的「继续」入口，不依赖内存轮次态。
            host.interrupted = true
            sealTrailingStreamPart(host)
            deriveProjections(host)
            this.writeMirrorNow()
        },

        /** 权威快照只解决 snapshot 来源；history 与 archive 缺口由各自成功路径处理。 */
        clearRecoveryGap(): void {
            const clearGlobal = this.recoveryGap?.reason === 'snapshot-unavailable'
            if (clearGlobal) {
                this.recoveryGap = null
            }
            let changed = false
            for (const message of this.messages) {
                if (isRecoveryGapSourceCleared(message, 'snapshot-unavailable')) {
                    changed = true
                } else if (clearGlobal && !recoveryGapSources.has(message)
                    && (typeof message.recoveryGap === 'boolean' && message.recoveryGap) && message.recoveryGapReason !== 'archive-window') {
                    delete message.recoveryGap
                    changed = true
                }
            }
            if (changed) {
                this.writeMirrorNow()
            }
        },

        /** history 成功只清 history 来源，未解决 snapshot 与 archive-window 继续保留。 */
        clearHistoryRecoveryGap(): void {
            const clearGlobal = this.recoveryGap?.reason === 'history-unavailable'
            if (clearGlobal) {
                this.recoveryGap = null
            }
            let changed = false
            for (const message of this.messages) {
                if (isRecoveryGapSourceCleared(message, 'history-unavailable')) {
                    changed = true
                } else if (clearGlobal && !recoveryGapSources.has(message)
                    && (typeof message.recoveryGap === 'boolean' && message.recoveryGap) && message.recoveryGapReason !== 'archive-window') {
                    delete message.recoveryGap
                    changed = true
                }
            }
            if (changed) {
                this.writeMirrorNow()
            }
        },

        clearManualRecovery(reason?: AiManualRecoveryView['reason']): void {
            if (this.recoveryGap?.reason === 'archive-window'
                || this.messages.some((item) => item.recoveryGapReason === 'archive-window')) {
                this.publishManualRecovery({scope: 'history', reason: 'archive-window', error: null})
                return
            }
            if (reason !== undefined && this.manualRecovery?.reason !== reason) {
                return
            }
            this.manualRecovery = null
        },

        publishManualRecovery(view: AiManualRecoveryView): void {
            if (this.manualRecovery?.reason === 'archive-window') {
                return
            }
            if (this.recoveryGap?.reason === 'archive-window'
                || this.messages.some((item) => item.recoveryGapReason === 'archive-window')) {
                this.manualRecovery = {scope: 'history', reason: 'archive-window', error: null}
                return
            }
            this.manualRecovery = view
        },

        publishInterruptedRecovery(reason: 'interrupted' | 'first-frame'): void {
            const firstFrame = reason === 'first-frame'
            const error = toLoadErrorView('current', new ApiError(
                firstFrame ? 'first frame recovery exhausted' : 'stream recovery exhausted',
                firstFrame ? 408 : 0,
                firstFrame ? 'FIRST_FRAME_TIMEOUT' : 'STREAM_INTERRUPTED',
                null
            ))
            this.currentError = error
            const host = this.messages.find((item) => item.id === activeRoundHostId)
                ?? findLast(this.messages, (item) => typeof item.interrupted === 'boolean' && item.interrupted)
            if (host) {
                host.interrupted = true
                host.interruptedReason = reason
                this.writeMirrorNow()
            }
            this.publishManualRecovery({scope: 'current', reason, error})
        },

        /** 恢复读取失败只记录错误并保留 last-good 现场；业务终局仍由真实终帧或权威终态驱动。 */
        sealRecovery(
            this: ReturnType<typeof useAiStore>,
            scope: Exclude<AiLoadErrorScope, 'context'>,
            error: unknown,
            deferMirror = hasActiveAutoRecovery(this)
        ): void {
            const view = toLoadErrorView(scope, error)
            if (scope === 'history') {
                this.historyError = view
            } else {
                this.currentError = view
            }
            const reason = scope === 'history' ? 'history-unavailable' : 'snapshot-unavailable'
            this.markRecoveryGap(reason)
            for (const message of this.messages) {
                if (message.role === 'assistant' && !message.done) {
                    message.recoveryGap = true
                    noteRecoveryGapSource(message, reason)
                }
            }
            if (deferMirror) {
                return
            }
            this.sealRecordedRecovery()
        },

        sealRecordedRecovery(): void {
            if (this.messages.length > 0) {
                this.writeMirrorNow()
            }
        },

        /** 登记恢复完整性内部台账；archive-window 一旦存在即保持最高优先级。 */
        markRecoveryGap(
            reason: AiRecoveryGapReason,
            span: { fromSeq: string | null; toSeq: string | null } = {fromSeq: null, toSeq: null}
        ): void {
            if (reason !== 'archive-window' && this.recoveryGap?.reason === 'archive-window') {
                return
            }
            this.recoveryGap = {reason, fromSeq: span.fromSeq, toSeq: span.toSeq, at: Date.now()}
            for (const message of this.messages) {
                if (typeof message.recoveryGap === 'boolean' && message.recoveryGap) {
                    noteRecoveryGapSource(message, reason)
                }
            }
        },

        /**
         * 登记**后端明确告知**的归档裁剪缺口（`archive-window` ⇒ 不可完整恢复）。
         *
         * <p>唯一事实源是 reattach 的**响应头**（`api/sse.ts#archiveTrimSignalOfHeaders`，经
         * `SseFrameHandlers.onArchiveTrim` 交付）：生产允许多实例跳号，前端**不再**用
         * "首帧 `seq > 锚点 + 1`"推断缺帧（正常跳号会被误报成缺口），也不看心跳。
         * 判定只落缺口标记，不伪造轮失败。
         *
         * @returns 是否登记了缺口（调用方据此只报一次）
         */
        canNoteArchiveTrim(signal: ArchiveTrimSignal | null): boolean {
            if (signal === null) {
                return false
            }
            this.markRecoveryGap('archive-window', {fromSeq: signal.fromSeq, toSeq: signal.toSeq})
            const host = this.messages.find((item) => item.id === activeRoundHostId)
                ?? findLast(this.messages, (item) => item.role === 'assistant')
            if (host) {
                host.recoveryGap = true
                host.recoveryGapReason = 'archive-window'
                this.writeMirrorNow()
            }
            this.publishManualRecovery({scope: 'history', reason: 'archive-window', error: null})
            return true
        },

        /** 当前没有覆盖缺失区间且未降级的完整证据；永久 archive 一律保留。 */
        isArchiveRecoveryReconciled(): boolean {
            this.publishManualRecovery({scope: 'history', reason: 'archive-window', error: null})
            return false
        },

        /** 手动重试与自动链共用 DONE 请求代次对账；旧响应不得清除新到的终局标记。 */
        async retryLoadHistory(): Promise<void> {
            if (!(await this.admitSessionAccess())) {
                return
            }
            const previous = this.manualRecovery
            const sessionId = this.sessionId
            const unconfirmed = previous?.reason === 'unconfirmed'
                ? this.messages.find((item) => typeof item.unconfirmed === 'boolean' && item.unconfirmed) ?? null
                : null
            const transcriptDegraded = previous?.reason === 'transcript-degraded'
                ? this.messages.find((item) => typeof item.transcriptDegraded === 'boolean' && item.transcriptDegraded) ?? null
                : null
            const pendingAtStart = unconfirmed ?? transcriptDegraded
            const targetRunId = pendingAtStart ? pendingAtStart.runId ?? '' : this.activeRunId ?? ''
            const targetMessageId = pendingAtStart?.id ?? activeRoundHostId ?? ''
            this.historyError = null
            this.forgetRunStreamDrive()
            clearTerminalHistoryFollowups(sessionId)
            this.resetAutoRecovery('history')
            if (pendingAtStart) {
                recordUnconfirmedHistoryFloor(sessionId, pendingAtStart.runId ?? '')
            }
            if (transcriptDegraded?.runId) {
                await aiApi.resumeRun(transcriptDegraded.runId)
            }
            if (!this.isHistoryRecoveryIdentityCurrent(sessionId, targetRunId, targetMessageId)) {
                return
            }
            await this.loadHistory()
            if (!this.isHistoryRecoveryIdentityCurrent(sessionId, targetRunId, targetMessageId)) {
                return
            }
            if (this.manualRecovery?.reason === 'archive-window' || this.recoveryGap?.reason === 'archive-window'
                || this.messages.some((item) => item.recoveryGapReason === 'archive-window')) {
                this.isArchiveRecoveryReconciled()
                return
            }
            const pending = pendingAtStart ?? findLast(
                this.messages,
                (item) => (typeof item.unconfirmed === 'boolean' && item.unconfirmed) || (typeof item.transcriptDegraded === 'boolean' && item.transcriptDegraded)
            )
            if (pending) {
                const followup: TerminalHistoryFollowup = {
                    sessionId,
                    runId: pending.runId ?? '',
                    messageId: pending.id
                }
                const resolved = this.resolveTerminalHistoryFollowup(followup)
                if (resolved.kind === 'invalid') {
                    return
                }
                if (resolved.kind === 'pending') {
                    if (typeof pending.transcriptDegraded === 'boolean' && pending.transcriptDegraded) {
                        this.isTranscriptDegradedTerminalReconciled(pending, true, unconfirmedHistoryFloor(sessionId, followup.runId))
                    } else {
                        this.isUnconfirmedRecoveryKept(true)
                    }
                    return
                }
                const floor = unconfirmedHistoryFloor(sessionId, resolved.followup.runId)
                if (typeof resolved.message.transcriptDegraded === 'boolean' && resolved.message.transcriptDegraded) {
                    this.isTranscriptDegradedTerminalReconciled(resolved.message, true, floor)
                } else {
                    this.isUnconfirmedTerminalReconciled(resolved.message, true, floor)
                }
                return
            }
            if (previous?.reason === 'transcript-degraded') {
                this.isTranscriptDegradedRecoveryKept(true)
                return
            }
            if (previous?.reason === 'unconfirmed') {
                this.isUnconfirmedRecoveryKept(true)
                return
            }
            const error = this.historyError ?? this.currentError
            if (error !== null) {
                if (!hasActiveAutoRecovery(this)) {
                    this.sealRecordedRecovery()
                    this.publishManualRecovery({scope: error.scope, reason: 'load', error})
                }
                return
            }
            if (previous?.reason === 'interrupted' || previous?.reason === 'first-frame') {
                this.isInterruptedRecoverySettled(previous.reason)
                return
            }
            this.clearManualRecovery()
        },

        hasRunDone(sessionId: string, runId: string | null | undefined, afterGeneration: number): boolean {
            if (isNil(runId)) {
                return false
            }
            return (historyDoneRequestGenerations.get(historyRunKey(sessionId, runId)) ?? 0) > afterGeneration
        },

        isUnconfirmedTerminalReconciled(message: ChatMessage, publish: boolean, afterGeneration: number): boolean {
            const runId = message.runId
            const current = this.messages.find((item) => item.id === message.id)
                ?? findLast(this.messages, (item) => item.runId === runId)
                ?? message
            if (!this.hasRunDone(this.sessionId, runId, afterGeneration)) {
                current.unconfirmed = true
                this.lastRoundOutcome = 'unconfirmed'
                if (publish) {
                    this.publishManualRecovery({
                        scope: 'history',
                        reason: 'unconfirmed',
                        error: null,
                        runId: runId ?? undefined
                    })
                }
                return false
            }
            for (const item of this.messages) {
                if (item.runId !== runId) {
                    continue
                }
                item.unconfirmed = false
                if (item.code === 'AI_REDIS_UNAVAILABLE') {
                    item.code = null
                }
            }
            current.unconfirmed = false
            if (!isNil(runId)) {
                clearUnconfirmedHistoryMarkers(this.sessionId, runId)
            }
            this.lastRoundOutcome = 'ok'
            this.clearManualRecovery('unconfirmed')
            return true
        },

        /** transcript 降级统一走恢复 alert；其他错误卡各自保留，不占用 notice 槽。 */
        publishTranscriptDegradedRecovery(): void {
            this.publishManualRecovery({scope: 'history', reason: 'transcript-degraded', error: null})
        },

        isTranscriptDegradedRecoveryKept(publish: boolean): boolean {
            if (publish) {
                this.publishTranscriptDegradedRecovery()
            }
            return false
        },

        isPendingTranscriptDegradedTerminalReconciled(followup: TerminalHistoryFollowup, publish: boolean): boolean {
            const message = this.messages.find((item) => item.id === followup.messageId)
                ?? findLast(this.messages, (item) => item.runId === followup.runId)
            if (!message) {
                return this.isTranscriptDegradedRecoveryKept(publish)
            }
            const floor = unconfirmedHistoryFloor(followup.sessionId, followup.runId)
            return this.isTranscriptDegradedTerminalReconciled(message, publish, floor)
        },

        isTranscriptDegradedTerminalReconciled(message: ChatMessage, publish: boolean, afterGeneration: number): boolean {
            const runId = message.runId
            const current = this.messages.find((item) => item.id === message.id)
                ?? findLast(this.messages, (item) => item.runId === runId)
                ?? message
            if (!this.hasRunDone(this.sessionId, runId, afterGeneration)) {
                current.transcriptDegraded = true
                current.unconfirmed = false
                return this.isTranscriptDegradedRecoveryKept(publish)
            }
            for (const item of this.messages) {
                if (item.runId !== runId) {
                    continue
                }
                delete item.transcriptDegraded
                clearTranscriptErrorPresentation(item)
            }
            if (!isNil(runId)) {
                clearUnconfirmedHistoryMarkers(this.sessionId, runId)
            }
            this.lastRoundOutcome = hasOtherFailurePresentation(current) ? 'error' : 'ok'
            this.clearManualRecovery('transcript-degraded')
            if (this.noticeCode === 'ai.notice.transcriptDegraded') {
                clearNotice(this)
            }
            return true
        },

        isHistoryRecoveryIdentityCurrent(sessionId: string, targetRunId: string, targetMessageId: string): boolean {
            if (this.sessionId !== sessionId || this.stopped) {
                return false
            }
            const activeRunId = this.activeRunId ?? ''
            if (targetRunId !== '' && activeRunId !== '' && targetRunId !== activeRunId) {
                return false
            }
            const targetMessage = targetMessageId === ''
                ? undefined
                : this.messages.find((item) => item.id === targetMessageId)
            if (targetMessage) {
                const messageRunId = targetMessage.runId ?? ''
                if (targetRunId !== '' && messageRunId !== '' && targetRunId !== messageRunId) {
                    return false
                }
                if (messageRunId !== '' && activeRunId !== '' && messageRunId !== activeRunId) {
                    return false
                }
                if (activeRoundHostId !== null && activeRoundHostId !== targetMessageId) {
                    const activeHost = this.messages.find((item) => item.id === activeRoundHostId)
                    if (activeHost && !activeHost.runId) {
                        return false
                    }
                }
                return true
            }
            if (activeRoundHostId !== null && activeRoundHostId !== targetMessageId) {
                const activeHost = this.messages.find((item) => item.id === activeRoundHostId)
                if (!activeHost?.runId) {
                    return false
                }
                if (targetRunId === '' && targetMessageId !== '' && (typeof activeHost.unconfirmed !== 'boolean' || !activeHost.unconfirmed)) {
                    return false
                }
                if (targetRunId !== '' && activeHost.runId !== targetRunId) {
                    return false
                }
                if (targetRunId === '' && activeRunId !== '' && activeHost.runId !== activeRunId) {
                    return false
                }
            }
            return true
        },

        isSnapshotRecoveryOwned(sessionId: string, targetRunId: string, targetMessageId: string): boolean {
            if (!this.isHistoryRecoveryIdentityCurrent(sessionId, targetRunId, targetMessageId)) {
                return false
            }
            if (targetMessageId === '') {
                return true
            }
            const targetMessage = this.messages.find((item) => item.id === targetMessageId)
            return !targetMessage
                || (targetMessage.runId !== undefined && targetMessage.runId !== '')
                || activeRoundHostId === targetMessageId
        },

        resolveTerminalHistoryFollowup(followup: TerminalHistoryFollowup): TerminalHistoryResolution {
            if (!this.isHistoryRecoveryIdentityCurrent(followup.sessionId, followup.runId, followup.messageId)) {
                return {kind: 'invalid'}
            }
            const activeRunId = this.activeRunId ?? ''
            let runId = followup.runId
            const activeHost = activeRoundHostId === null ? null : this.messages.find((item) => item.id === activeRoundHostId)
            let message = this.messages.find((item) => item.id === followup.messageId)
            if (!message && ((typeof activeHost?.unconfirmed === 'boolean' && activeHost?.unconfirmed) || (typeof activeHost?.transcriptDegraded === 'boolean' && activeHost?.transcriptDegraded))
                && (activeHost.runId ?? '') === runId) {
                message = activeHost
            }
            if (!message && runId !== '') {
                message = findLast(this.messages, (item) =>
                    ((typeof item.unconfirmed === 'boolean' && item.unconfirmed) || (typeof item.transcriptDegraded === 'boolean' && item.transcriptDegraded)) && (item.runId ?? '') === runId)
            }
            if (!message) {
                return {kind: 'pending'}
            }
            const messageRunId = message.runId ?? ''
            if (messageRunId !== '' && runId !== '' && messageRunId !== runId) {
                return {kind: 'invalid'}
            }
            if ((typeof message.unconfirmed !== 'boolean' || !message.unconfirmed) && (typeof message.transcriptDegraded !== 'boolean' || !message.transcriptDegraded)) {
                return {kind: 'invalid'}
            }
            if (runId === '') {
                runId = messageRunId
            }
            if (runId !== '' && activeRunId !== '' && runId !== activeRunId) {
                return {kind: 'invalid'}
            }
            const resolved = {...followup, runId, messageId: message.id}
            moveUnconfirmedHistoryFloor(followup.sessionId, followup.runId, runId)
            return {kind: 'ready', followup: resolved, message}
        },

        isUnconfirmedRecoveryKept(publish: boolean): boolean {
            this.lastRoundOutcome = 'unconfirmed'
            if (publish) {
                this.publishManualRecovery({
                    scope: 'history',
                    reason: 'unconfirmed',
                    runId: this.activeRunId ?? undefined,
                    error: null
                })
            }
            return false
        },

        requestTerminalHistoryRecovery(followup: TerminalHistoryFollowup): void {
            if (!this.isHistoryRecoveryIdentityCurrent(followup.sessionId, followup.runId, followup.messageId)) {
                return
            }
            terminalHistoryFollowups.set(historyRunKey(followup.sessionId, followup.runId), followup)
            this.flushTerminalHistoryFollowup(followup.sessionId)
        },

        deferTerminalHistoryFollowupFlush(sessionId: string, operation: AutoRecoveryOperation): void {
            const waiting = terminalHistoryFollowupWaiters.has(operation)
            terminalHistoryFollowupWaiters.set(operation, sessionId)
            if (waiting) {
                return
            }
            void operation.ended.then(() => {
                const deferredSessionId = terminalHistoryFollowupWaiters.get(operation)
                if (deferredSessionId !== undefined && this.sessionId === deferredSessionId) {
                    this.flushTerminalHistoryFollowup(deferredSessionId)
                }
            })
        },

        flushTerminalHistoryFollowup(sessionId: string): void {
            const active = currentAutoRecoveryOperation(this, 'history')
            if ((historyRequestsInFlight.get(sessionId) ?? 0) > 0 || active !== undefined) {
                return
            }
            const previousAttempt = autoRecoveryInFlight.get('history')
            if (previousAttempt !== undefined) {
                this.deferTerminalHistoryFollowupFlush(sessionId, previousAttempt)
                return
            }
            const prefix = `${sessionId}\0`
            for (const [key, followup] of [...terminalHistoryFollowups]) {
                if (!key.startsWith(prefix)) {
                    continue
                }
                terminalHistoryFollowups.delete(key)
                const resolved = this.resolveTerminalHistoryFollowup(followup)
                if (resolved.kind === 'invalid') {
                    continue
                }
                if (resolved.kind === 'pending') {
                    const pending = this.messages.find((item) => item.id === followup.messageId)
                    if (typeof pending?.transcriptDegraded === 'boolean' && pending?.transcriptDegraded) {
                        this.isTranscriptDegradedRecoveryKept(true)
                    } else {
                        this.isUnconfirmedRecoveryKept(true)
                    }
                    continue
                }
                if (this.isHistoryRecoveryScheduled(sessionId, resolved.followup)) {
                    break
                }
            }
        },

        isHistoryRecoveryScheduled(requestedSessionId?: string, followup?: TerminalHistoryFollowup): boolean {
            const sessionId = requestedSessionId ?? this.sessionId
            const targetRunId = followup === undefined ? this.activeRunId ?? '' : followup.runId
            const targetMessageId = followup?.messageId ?? activeRoundHostId ?? ''
            const pendingAtStart = followup === undefined
                ? findLast(this.messages, (item) => (typeof item.unconfirmed === 'boolean' && item.unconfirmed) || (typeof item.transcriptDegraded === 'boolean' && item.transcriptDegraded))
                : undefined
            const chain = followup ?? (pendingAtStart
                ? {
                    sessionId,
                    runId: pendingAtStart.runId ?? '',
                    messageId: pendingAtStart.id
                }
                : undefined)
            if (chain) {
                recordUnconfirmedHistoryFloor(sessionId, chain.runId)
            }
            let finalFailurePublished = false
            const scheduled = this.canStartAutoRecovery('history', async () => {
                if (chain) {
                    const pending = this.resolveTerminalHistoryFollowup(chain)
                    if (pending.kind === 'ready' && (typeof pending.message.transcriptDegraded === 'boolean' && pending.message.transcriptDegraded)
                        && pending.followup.runId !== '') {
                        await aiApi.resumeRun(pending.followup.runId)
                    }
                    if (!this.isHistoryRecoveryIdentityCurrent(sessionId, targetRunId, targetMessageId)) {
                        return true
                    }
                }
                await this.loadHistory()
                if (!this.isHistoryRecoveryIdentityCurrent(sessionId, targetRunId, targetMessageId)) {
                    return true
                }
                if (chain) {
                    const resolved = this.resolveTerminalHistoryFollowup(chain)
                    if (resolved.kind === 'invalid') {
                        return true
                    }
                    if (resolved.kind === 'pending') {
                        if (this.manualRecovery?.reason === 'transcript-degraded') {
                            return this.isPendingTranscriptDegradedTerminalReconciled(chain, false)
                        }
                        return this.isUnconfirmedRecoveryKept(false)
                    }
                    const floor = unconfirmedHistoryFloor(sessionId, resolved.followup.runId)
                    return typeof resolved.message.transcriptDegraded === 'boolean' && resolved.message.transcriptDegraded
                        ? this.isTranscriptDegradedTerminalReconciled(resolved.message, false, floor)
                        : this.isUnconfirmedTerminalReconciled(resolved.message, false, floor)
                }
                return this.historyError === null && this.currentError === null
            }, () => {
                if (!this.isHistoryRecoveryIdentityCurrent(sessionId, targetRunId, targetMessageId)) {
                    return
                }
                if (chain) {
                    const resolved = this.resolveTerminalHistoryFollowup(chain)
                    if (resolved.kind === 'invalid') {
                        return
                    }
                    if (resolved.kind === 'pending') {
                        if (this.manualRecovery?.reason === 'transcript-degraded') {
                            this.isPendingTranscriptDegradedTerminalReconciled(chain, true)
                        } else {
                            this.isUnconfirmedRecoveryKept(true)
                        }
                        return
                    }
                    const floor = unconfirmedHistoryFloor(sessionId, resolved.followup.runId)
                    if (typeof resolved.message.transcriptDegraded === 'boolean' && resolved.message.transcriptDegraded) {
                        this.isTranscriptDegradedTerminalReconciled(resolved.message, true, floor)
                    } else {
                        this.isUnconfirmedTerminalReconciled(resolved.message, true, floor)
                    }
                    return
                }
                const error = this.historyError ?? this.currentError
                if (error !== null) {
                    finalFailurePublished = true
                    this.sealRecordedRecovery()
                    this.publishManualRecovery({scope: error.scope, reason: 'load', error})
                }
            }, chain?.runId ?? null)
            if (!scheduled && !finalFailurePublished && !hasActiveAutoRecovery(this)) {
                const error = this.historyError ?? this.currentError
                if (error !== null) {
                    this.sealRecordedRecovery()
                    this.publishManualRecovery({scope: error.scope, reason: 'load', error})
                }
            }
            return scheduled
        },

        recoverUnconfirmedTerminal(message: ChatMessage): void {
            const sessionId = this.sessionId
            const followup: TerminalHistoryFollowup = {
                sessionId,
                runId: message.runId ?? '',
                messageId: message.id
            }
            recordUnconfirmedHistoryFloor(sessionId, followup.runId)
            message.unconfirmed = true
            this.lastRoundOutcome = 'unconfirmed'
            if (hasTerminalFollowupRecovery(this, followup.runId)) {
                return
            }
            this.requestTerminalHistoryRecovery(followup)
        },

        recoverTranscriptDegradedTerminal(message: ChatMessage): void {
            message.transcriptDegraded = true
            message.unconfirmed = false
            this.publishTranscriptDegradedRecovery()
            const followup: TerminalHistoryFollowup = {
                sessionId: this.sessionId,
                runId: message.runId ?? '',
                messageId: message.id
            }
            recordUnconfirmedHistoryFloor(followup.sessionId, followup.runId)
            if (!hasTerminalFollowupRecovery(this, followup.runId)) {
                this.requestTerminalHistoryRecovery(followup)
            }
        },

        hasRunTerminal(runId: string | null | undefined): boolean {
            return !isNil(runId) && this.historyWindowEntries.some((entry) =>
                entry.type.toUpperCase() === 'ASSISTANT' && entry.runId === runId
                && typeof entry.outcome === 'string' && !isBlankText(entry.outcome) && entry.outcome !== 'UNCONFIRMED'
                && (!isTranscriptDegraded(entry) || entry.outcome === 'DONE'))
        },

        isInterruptedRecoverySettled(reason: 'interrupted' | 'first-frame'): boolean {
            const host = findLast(this.messages, (item) => typeof item.interrupted === 'boolean' && item.interrupted)
            const runId = host?.runId ?? this.activeRunId
            const attached = !isNil(runId)
                ? this.activeStreamRunId === runId || (this.activeStreamParked && this.activeRunId === runId)
                : this.activeStreamRunId !== null || this.activeStreamParked
            const terminal = this.hasRunTerminal(runId)
            if (!attached && !terminal) {
                this.publishInterruptedRecovery(reason)
                return false
            }
            this.clearManualRecovery(reason)
            if (terminal && host) {
                delete host.interrupted
                delete host.interruptedReason
                this.writeMirrorNow()
            }
            return true
        },

        /** 手动重试保留断流原因；只有实际接回或确定终局才清除。 */
        async retryRestoreSnapshot(): Promise<void> {
            if (!(await this.admitSessionAccess())) {
                return
            }
            const previous = this.manualRecovery
            const sessionId = this.sessionId
            const targetHost = activeRoundHostId === null ? null : this.messages.find((item) => item.id === activeRoundHostId)
            const targetRunId = targetHost ? targetHost.runId ?? '' : this.activeRunId ?? ''
            const targetMessageId = activeRoundHostId ?? ''
            const isOwner = (): boolean => this.isSnapshotRecoveryOwned(sessionId, targetRunId, targetMessageId)
            this.currentError = null
            const operation = beginRecoveryOperation(this)
            this.forgetRunStreamDrive()
            this.resetAutoRecovery('preparing')
            try {
                await this.restoreSnapshotGuarded()
            } finally {
                endRecoveryOperation(this, operation)
                if (!isOwner()) {
                    return
                }
                if (previous?.reason === 'interrupted' || previous?.reason === 'first-frame') {
                    this.isInterruptedRecoverySettled(previous.reason)
                } else if (this.manualRecovery?.reason === 'archive-window') {
                    this.publishManualRecovery({scope: 'history', reason: 'archive-window', error: null})
                } else if (this.currentError !== null) {
                    if (!hasActiveAutoRecovery(this)) {
                        this.sealRecordedRecovery()
                        this.publishManualRecovery({scope: 'current', reason: 'load', error: this.currentError})
                    }
                } else {
                    this.clearManualRecovery('load')
                }
            }
        },

        /** 刷新后按消息原因标记重建最终提示；没有完整证据时不得静默丢弃。 */
        restoreManualRecovery(): void {
            if (this.recoveryGap?.reason === 'archive-window'
                || this.messages.some((item) => item.recoveryGapReason === 'archive-window')) {
                this.isArchiveRecoveryReconciled()
                return
            }
            const transcriptDegraded = findLast(this.messages, (item) => typeof item.transcriptDegraded === 'boolean' && item.transcriptDegraded)
            if (transcriptDegraded) {
                this.recoverTranscriptDegradedTerminal(transcriptDegraded)
                return
            }
            const unconfirmed = findLast(this.messages, (item) => typeof item.unconfirmed === 'boolean' && item.unconfirmed)
            if (unconfirmed) {
                this.recoverUnconfirmedTerminal(unconfirmed)
                return
            }
            const interrupted = findLast(this.messages, (item) => typeof item.interrupted === 'boolean' && item.interrupted)
            if (interrupted) {
                this.isInterruptedRecoverySettled(interrupted.interruptedReason ?? 'interrupted')
            }
        },

        /**
         * M08：该 runId 是否已有一条**活动**续收连接（single-flight 判据）。
         *
         * <p>判活三件一起：登记位一致、句柄仍是 `currentAbort`、且未被中止（`stop()` /
         * `adoptFreshSession()` 之后立刻失效，不会把新连接误判成"已有连接"）。
         */
        hasLiveRunStream(runId: string): boolean {
            return this.activeStreamRunId === runId && currentAbort !== null && !currentAbort.signal.aborted
        },

        /**
         * M08：该 runId 的现连接能否**并入**（不再新建一条 SSE）。
         *
         * <p>= 有活动连接且它**不是**按挂起语义建的：挂起连接送达请求帧后就被服务端收流，
         * 决策之后的续跑帧只能靠一条新连接接回（既有 B1 口径），并入它等于吞掉续流。
         */
        canJoinRunStream(runId: string): boolean {
            return this.hasLiveRunStream(runId) && !this.activeStreamParked
        },

        /**
         * O02：409 回执里的"进行中轮"是否仍是**权威活动运行**（决定要不要给忙提示）。
         *
         * <p>两条本地证据都足以推翻它：① 本端已对这条 run 发出停止（{@link stoppedRunId}）——
         * 那时的"忙"只是停止还没传播到后端的残影；② 本端已收到这一轮的终态（消息 `done`）——
         * 那一轮已经结束。其余情形（另一页签 / 另一条真实在跑的轮）照常返回 true：
         * 真正的 `SESSION_BUSY` 不被吞，入口照旧给出。
         */
        isAuthoritativeBusyRun(busy: AiBusyRunRef | null): boolean {
            if (busy === null) {
                return false
            }
            if (this.stoppedRunId === busy.runId) {
                return false
            }
            return !this.messages.some((message) => message.role === 'assistant'
                && message.runId === busy.runId
                && message.done)
        },

        /**
         * O02：终态帧（DONE / CANCELLED / error）到达 ⇒ 忙提示立即作废。
         *
         * <p>"回到进行中的回答"只对**仍在进行**的轮成立：那一轮一旦收尾，入口指过去的只会是一条
         * 已结束的回答。只清与终帧同轮（或本端当前轮）的登记，别的活动轮的忙态不受影响。
         */
        clearBusyRunOnTerminal(runId: string | undefined): void {
            const busy = this.busyRun
            if (busy === null) {
                return
            }
            if (runId !== undefined && runId !== busy.runId && this.activeRunId !== busy.runId) {
                return
            }
            this.busyRun = null
        },

        /**
         * M08-R2：该 run 现在能否新起一次驱动（当前没有在途驱动，且还有预算）。
         *
         * <p>恢复入口在改轮次现场或新建连接之前判断；预算耗尽时保留既有内容并交回手动出口。
         */
        canDriveRunStream(runId: string): boolean {
            const drive = this.streamDrives[runId]
            if (drive === undefined) {
                return true
            }
            return !drive.active && drive.used < RUN_STREAM_DRIVE_BUDGET
        },

        /**
         * M08-R2：占用该 run 的续流驱动权（返回驱动令牌；null = 已有驱动在跑或预算已用尽）。
         *
         * <p>预算**跨连接**累计并共用：两个恢复入口不再各烧一份。
         * 被拒绝的入口什么都不做 —— 现场由持有者负责，旁观者不得改写 `loading` / `suspended`。
         */
        acquireRunStreamDrive(runId: string): number | null {
            if (!this.canDriveRunStream(runId)) {
                return null
            }
            const drive = this.streamDrives[runId]
            runStreamDriveSeq += 1
            this.streamDrives = {
                ...this.streamDrives,
                [runId]: {token: runStreamDriveSeq, used: drive?.used ?? 0, active: true}
            }
            return runStreamDriveSeq
        },

        /**
         * M08-R2：一次驱动收尾。**连接结束 ≠ 放弃该 run** —— 所有权与预算都按 run 留着，
         * 只标记"当前没有在途驱动"；只有**中断**（非终态、非挂起、非准备中、非用户停止、
         * 非探测判死）才消耗一份预算。
         */
        settleRunStreamDrive(runId: string, token: number, interrupted: boolean): void {
            const drive = this.streamDrives[runId]
            if (drive === undefined || drive.token !== token) {
                return // 已被终态 / 停止 / 新驱动接管：不动别人的现场
            }
            const used = drive.used + (interrupted ? 1 : 0)
            this.streamDrives = {
                ...this.streamDrives,
                [runId]: {...drive, active: false, used}
            }
            if (interrupted && used >= RUN_STREAM_DRIVE_BUDGET && this.streamInterrupted) {
                this.publishInterruptedRecovery('interrupted')
            }
        },

        /** M08-R2：释放该 run 的驱动所有权（终态 / 停止 / 换会话）。缺省 runId = 全部释放。 */
        forgetRunStreamDrive(runId?: string, preserveSnapshotRestores = false): void {
            if (runId === undefined) {
                if (!preserveSnapshotRestores) {
                    completedSnapshotRestores.clear()
                }
                if (!isEmpty(this.streamDrives)) {
                    this.streamDrives = {}
                }
                return
            }
            if (!preserveSnapshotRestores) {
                for (const key of completedSnapshotRestores.keys()) {
                    const parsed = JSON.parse(key) as [string, string, number]
                    if (parsed[1] === runId) {
                        completedSnapshotRestores.delete(key)
                    }
                }
            }
            if (this.streamDrives[runId] === undefined) {
                return
            }
            const next = {...this.streamDrives}
            delete next[runId]
            this.streamDrives = next
        },

        /**
         * M08-R2：**显式动作**（决策送达 / 用户重试 / 回到进行中的回答）重新接管该 run 的驱动：
         * 重置所有权与预算。挂起语义连接不再代表"这一轮的后续帧"（决策后的续跑只能靠新连接接回，
         * 既有 B1 口径）—— 这里只清登记位、不 abort：入口会先换身份再中止旧连接。
         *
         * <p>自动前端工具（如 `navigate_to`）回灌后的续收重连不是用户决策：`preserveSnapshotRestores`
         * 为真时只重置驱动登记，保留同快照恢复去重，避免重复 `loadHistory` 再次自动驱动/回灌。
         */
        restartRunStreamDrive(runId: string, preserveSnapshotRestores = false): void {
            this.forgetRunStreamDrive(runId, preserveSnapshotRestores)
            if (this.activeStreamRunId === runId && this.activeStreamParked) {
                this.activeStreamRunId = null
                this.activeStreamParked = false
            }
        },

        /**
         * 用户手动"回到进行中的回答"（409 带回 runId 时）。
         *
         * <p>**一次性**动作：先做一次历史对账（把那一轮的用户消息与已有正文取回来），
         * `loadHistory → restoreSuspendedSnapshot` 会按既有 G2 路径**静默续收**在途轮。
         * 不做定时轮询、不自动重试；`runId` 不进入任何用户可见文本。
         */
        async reattachBusyRun(): Promise<void> {
            const busy = this.busyRun
            if (!busy) {
                return
            }
            // 问题1/8：本端已停掉的那一轮不提供"回到进行中"入口（停止是终态决定）。
            if (this.stoppedRunId === busy.runId) {
                this.busyRun = null
                return
            }
            if (!(await this.admitSessionAccess())) {
                return
            }
            this.busyRun = null
            this.activeRunId = busy.runId
            // M08-R2：用户显式"回到进行中的回答" ⇒ 重置该 run 的驱动所有权与预算
            this.restartRunStreamDrive(busy.runId)
            const operation = beginRecoveryOperation(this)
            try {
                await this.loadHistory()
            } finally {
                endRecoveryOperation(this, operation)
            }
        },

        /**
         * 浏览器未收到响应的本地未知态：段收敛为只读 unknown（不显示状态标签、不写提交值），
         * 保留原卡片组件/表格/表单的当前内容；权威确认后再恢复或落真实终态。
         */
        markPendingUnknownReadonly(toolCallId: string): void {
            for (const message of this.messages) {
                const part = findToolPart(message, toolCallId)
                if (!part) {
                    continue
                }
                this.upsertToolPart(message, {
                    toolCallId,
                    name: part.name,
                    kind2: part.kind2,
                    status: 'unknown',
                    decision: undefined,
                    decidedAt: undefined,
                    submittedValues: undefined,
                    reason: null,
                    requiresAction: false
                })
                deriveProjections(message)
            }
        },

        /**
         * 权威快照仍报 PENDING ⇒ 本地提交值/决策只是**未受理的尝试**，不得当已决事实。
         *
         * <p>清掉段上的 `submittedValues/decision/decidedAt` 与提交态，并把用户输入还原成草稿
         * （GF 写回表单草稿、筛选卡写回 `exportFilterDraft`），让同一 toolCallId 恢复成
         * 可安全重试/可取消的挂起卡；重复提交由后端按 toolCallId 幂等裁决。
         *
         * <p>本函数对**所有** PENDING 条目生效，只做段/草稿/提交态对账：`frontendToolsInFlight`
         * 同时服务自动前端工具的单飞占位，不在这里读写（GF 的表单单例与锁见
         * {@link reconcileUnconfirmedGenerativeForm}）。
         */
        reconcileUnconfirmedPendingEntry(toolCallId: string): void {
            const hasLocalAttempt = this.gateSubmissions[toolCallId] !== undefined
                || this.unsubmittedFormValues[toolCallId] !== undefined
                || (this.activeForm?.toolCallId === toolCallId && this.activeForm.status !== 'filling')
                || this.messages.some((message) => message.parts.some((part) => part.kind === 'tool'
                    && part.toolCallId === toolCallId
                    && (part.submittedValues !== undefined || part.decision !== undefined
                        || part.decidedAt !== undefined || part.status === 'unknown')))
            if (!hasLocalAttempt) {
                return
            }
            for (const message of this.messages) {
                const part = findToolPart(message, toolCallId)
                if (!part || part.kind !== 'tool') {
                    continue
                }
                if (part.name === GENERATIVE_FORM_TOOL && part.submittedValues !== undefined
                    && loadFormDraft(toolCallId) === null) {
                    saveFormDraft(toolCallId, part.submittedValues)
                }
                const submittedItems = part.submittedValues?.items
                const restoredDraft = part.name === 'start_export' && Array.isArray(submittedItems)
                    && part.exportFilterDraft === undefined
                    ? submittedItems as ExportFilterItemInput[]
                    : null
                this.upsertToolPart(message, {
                    toolCallId,
                    name: part.name,
                    kind2: part.kind2,
                    status: 'pending',
                    decision: undefined,
                    decidedAt: undefined,
                    submittedValues: undefined,
                    reason: null,
                    requiresAction: true
                })
                const written = findToolPart(message, toolCallId)
                if (written && restoredDraft !== null) {
                    written.exportFilterDraft = restoredDraft
                }
                deriveProjections(message)
            }
            delete this.unsubmittedFormValues[toolCallId]
            this.clearGateSubmission(toolCallId)
        },

        /**
         * **GF-only** 的未受理表单单例对账：先走通用段/草稿对账，再复位匹配的活动表单并把未知结局
         * 残留的在途锁释放掉。
         *
         * <p>为什么锁只在这一处管理：`frontendToolsInFlight` 与自动前端工具（`runFrontendTool` /
         * 串行队列）共用，自动工具在执行/回灌期间持锁且段是 `running`。通用对账若凭锁触发，
         * 会把它们的在途现场改回 `pending + requiresAction` 并提前清锁，导致重复入队/重复副作用。
         * 生成式表单从不自动执行，持锁只来自未知结局的取消回灌，因此复位单例并清锁仅限本函数。
         *
         * <p>同 store 场景：未知提交后 `activeForm` 停在 `submitted`、未知取消后停在 `submitting`，
         * 而 `presentGenerativeForm` 对同一 toolCallId 幂等早退，不归一就会留下"段已待决、表单却
         * 不可填"的残卡 —— 这里恢复为 `filling` 并采用刚恢复的草稿，清提交中/已提交与字段错误；
         * 本地存在拒绝标记时保持 `rejected` 及字段错误/错误文案，不得清回可提交的 `filling`。
         */
        reconcileUnconfirmedGenerativeForm(toolCallId: string): void {
            const part = this.messages
                .map((message) => findToolPart(message, toolCallId))
                .find((value): value is ToolPart => value !== null) ?? null
            if (part === null || part.kind2 !== 'FRONTEND' || part.name !== GENERATIVE_FORM_TOOL) {
                this.reconcileUnconfirmedPendingEntry(toolCallId)
                return
            }
            this.reconcileUnconfirmedPendingEntry(toolCallId)
            const activeForm = this.activeForm?.toolCallId === toolCallId ? this.activeForm : null
            if (activeForm !== null) {
                const rejection = loadFormRejection(toolCallId)
                activeForm.status = rejection === null ? 'filling' : 'rejected'
                activeForm.error = rejection?.error ?? null
                activeForm.fieldErrors = rejection?.fieldErrors ?? []
                activeForm.values = loadFormDraft(toolCallId) ?? activeForm.values
            }
            delete this.unsubmittedFormValues[toolCallId]
            frontendToolsInFlight.delete(toolCallId)
        },

        /**
         * 同 store 再次载入时的**表单单例**对账（历史不替换屏上现场，只收口未受理的表单尝试）。
         *
         * <p>取数窗口内真轮占场时 `loadHistory` 不替换消息，但权威仍报 PENDING 的生成式表单若本端
         * 停在 `submitted`/`submitting`（提交/取消回包丢失）或仍持未知结局的在途锁，必须就地复位
         * 为可填待决 —— 只走 {@link reconcileUnconfirmedPendingEntry}，不动消息/历史/其他卡。
         * 非停轮（RUNNING）、非本人快照、已停止一律跳过。
         */
        reconcilePendingFormsFromSnapshot(
            preloaded: SnapshotRecoveryPreload,
            sid: string,
            requestGeneration: number
        ): void {
            const current = preloaded.current
            if (!current?.found || typeof current.awaitingExternal !== 'boolean' || !current.awaitingExternal) {
                return
            }
            if (this.stopped || this.clientRequestStopped || this.loading
                || this.sessionId !== sid || historyRequestGenerations.get(sid) !== requestGeneration) {
                return
            }
            for (const entry of current.pendingEntries ?? []) {
                if (entry.entryStatus !== 'PENDING' || entry.kind !== 'FRONTEND'
                    || entry.name !== GENERATIVE_FORM_TOOL) {
                    continue
                }
                const busy = (this.activeForm?.toolCallId === entry.toolCallId
                        && this.activeForm.status !== 'filling')
                    || this.queuedForms.some((queued) => queued.toolCallId === entry.toolCallId)
                    || frontendToolsInFlight.has(entry.toolCallId)
                if (busy) {
                    // 本入口已限定 GF；仍走 GF-only 版本，锁与单例管理不落到通用对账。
                    this.reconcileUnconfirmedGenerativeForm(entry.toolCallId)
                }
            }
        },

        /**
         * 把一条快照待决条目重建为挂起卡（刷新恢复与「串行补下一张」共用）。
         *
         * 宿主消息：优先镜像/历史里已持该工具**段**的消息；否则最后一条助手消息；都没有才
         * append 一条空助手消息作宿主 —— 唯一允许的新消息形态（历史/镜像皆无宿主），
         * 不复制历史工具卡、无双渲染。返回宿主供续收连接锚定帧归属。
         */
        rebuildPendingCard(entry: AiRunCurrentEntry, runId: string): ChatMessage {
            // 批2（权威翻转）：判据由 `toolRuns.some` 改读 `parts`（段是唯一真值，语义等价）
            let host = this.messages.find((item) => item.parts.some(
                    (part): boolean => part.kind === 'tool' && part.toolCallId === entry.toolCallId
                ))
                ?? this.findInFlightHost()
                ?? findLast(this.messages, (item) => item.role === 'assistant' && item.runId === runId)
                ?? null
            if (!host) {
                host = this.appendAssistantMessage('')
            }
            // 快照重建的宿主由该 run 的待决条目决定归属（恢复链路的 run 归属，不得留空/留旧）。
            // 待决条目证明本轮仍有后续续跑；只恢复这个宿主的活动事实，不把历史助手一律标成流式。
            host.runId = runId
            host.messageId = assistantMessageId(runId)
            host.streaming = true
            host.done = false
            // 批2：挂起卡不再是"就地写独立投影"，而是**落段再派生** —— 段侧 requiresAction=true
            // 因为该条目正是"等人工/前端动作"的那一个（派生出唯一 pendingCall，不新增重复工具卡）
            // 去超时裁决后快照里的 expiresAt/atMs 只作对账口径：仅前端工具段照原样携带
            //（其 `frontend_tool_request` 仍可能带等待上限）；确认门不再携带这两字段，也不据此折算倒计时。
            const kind = entry.kind === 'CONFIRM' ? 'CONFIRM' : 'FRONTEND'
            const existing = findToolPart(host, entry.toolCallId)
            const restoredImportSubmission = entry.name === 'start_precheck'
                ? importPreflightSubmission(entry.preflight)
                : null
            // 本地已发生过的决策/提交事实（镜像落盘）同样是"不再开放动作"的证据：
            // 快照这一刻仍报 PENDING 时，不能把用户已点的确认卡重建回可点态。
            const hasSubmittedEvidence = restoredImportSubmission !== null
                || existing?.submittedValues !== undefined
                || existing?.decision !== undefined
                || existing?.decidedAt !== undefined
                || this.gateSubmissions[entry.toolCallId] !== undefined
            const restoredStatus = hasSubmittedEvidence && existing && !isHistoryPlaceholderStatus(entry.toolCallId, existing.status)
                ? existing.status
                : 'pending'
            this.upsertToolPart(host, {
                toolCallId: entry.toolCallId,
                name: entry.name,
                kind2: kind,
                status: restoredStatus,
                args: entry.arguments ?? existing?.args,
                requiresAction: !hasSubmittedEvidence,
                ...(restoredImportSubmission !== null
                    ? {submittedValues: restoredImportSubmission as unknown as Record<string, unknown>}
                    : {}),
                ...(kind === 'FRONTEND' && entry.expiresAt != null
                    ? {expiresAt: entry.expiresAt, atMs: entry.atMs ?? undefined}
                    : {}),
                // H1 预检摘要：快照载荷带则原样落段（与 suspended/confirm_request 帧同口径），
                // 缺省不产生该键 —— 旧载荷重建出的门卡与既有形态一字不差。
                ...(entry.preflight ? {preflight: entry.preflight} : {})
            })
            if (existing === null) {
                const created = findToolPart(host, entry.toolCallId)
                if (created) {
                    host.parts.splice(host.parts.indexOf(created), 1)
                    let insertAt = host.parts.length
                    while (insertAt > 0 && host.parts[insertAt - 1]?.kind === 'event') {
                        insertAt -= 1
                    }
                    if (typeof entry.batchIndex === 'number' && Number.isInteger(entry.batchIndex)) {
                        const authorities = recoveryEntriesByRun.get(runId)?.byToolCallId
                        let previous: ToolPart | null = null
                        let next: ToolPart | null = null
                        for (const part of host.parts) {
                            if (part.kind !== 'tool') {
                                continue
                            }
                            const batchIndex = authorities?.get(part.toolCallId)?.batchIndex
                            if (typeof batchIndex !== 'number' || !Number.isInteger(batchIndex)) {
                                continue
                            }
                            if (batchIndex < entry.batchIndex
                                && (!previous || (authorities?.get(previous.toolCallId)?.batchIndex ?? -1) < batchIndex)) {
                                previous = part
                            }
                            if (batchIndex > entry.batchIndex
                                && (!next || batchIndex < (authorities?.get(next.toolCallId)?.batchIndex ?? Number.MAX_SAFE_INTEGER))) {
                                next = part
                            }
                        }
                        if (next) {
                            insertAt = host.parts.indexOf(next)
                        } else if (previous) {
                            insertAt = host.parts.indexOf(previous) + 1
                        }
                    } else {
                        // 旧快照没有协议序号：保守落在尾部事件之前，并留下可观测的恢复缺口。
                        host.recoveryGap = true
                        console.warn('[ai] pending snapshot order unavailable', { runId, toolCallId: entry.toolCallId })
                    }
                    host.parts.splice(insertAt, 0, created)
                    host.parts.forEach((part, seg) => {
                        part.seg = seg
                    })
                }
            }
            deriveProjections(host)
            // AI 可视可操作专项：上传交接**天然可恢复**（不依赖浏览器中间态）—— 区域仍注册即可继续，
            // 区域不在该页则落 missing（主按钮禁用、只能放弃）。与上面"预览已失效"是两种形态。
            if (UI_HANDOFF_TOOLS.has(entry.name) && this.activeUploadHandoff?.toolCallId !== entry.toolCallId) {
                const args = parseToolArgs(entry.arguments)
                const validated = validateUploadArgs(args)
                if (validated.ok) {
                    const target = resolveUploadRegion(validated.value.ref)
                    const status: ActiveUploadHandoff['status'] = target && (typeof target.region.root.isConnected === 'boolean' && target.region.root.isConnected)
                        ? 'waiting'
                        : 'missing'
                    this.activeUploadHandoff = {
                        toolCallId: entry.toolCallId,
                        runId,
                        ref: target?.entry ?? validated.value.ref ?? null,
                        accept: validated.value.accept,
                        status,
                        reason: status === 'missing' ? translate('ai.notice.uploadNoRegion') : null,
                        filename: null
                    }
                }
            }
            if (entry.name === GENERATIVE_FORM_TOOL) {
                // 恢复路径与实时路径走**同一个闸门** —— 空位激活、占位排队（"实时与恢复同构"）。
                // 不武装任何本地时限：表单一直可填，收口只认后端结局帧 / 用户取消。
                // 同一 toolCallId 保留现有填写态；串行补下一张时（旧表已决/已取消）换成本卡的表单。
                const spec = parseFormSchema(parseToolArgs(entry.arguments)?.form)
                if (spec) {
                    this.presentGenerativeForm(entry.toolCallId, runId, spec)
                }
                // schema 非法：只留挂起卡（用户可取消），不武装表单态
            }
            return host
        },

        backfillRestoredGenerativeForms(runId: string): void {
            for (const entry of this.restoredPendingQueue) {
                if (entry.name !== GENERATIVE_FORM_TOOL || !this.hasLiveForm()
                    || this.hasDecidedPendingResidue(entry.toolCallId)) {
                    continue
                }
                const spec = parseFormSchema(parseToolArgs(entry.arguments)?.form)
                if (spec) {
                    this.presentGenerativeForm(entry.toolCallId, runId, spec)
                }
            }
        },

        advanceRestoredDecision(runId: string, toolCallId: string): void {
            if (this.activeRunId !== runId) {
                return
            }
            if (this.restoredPendingQueue.length === 0) {
                clearRecoveryEntries(runId)
                return
            }
            if (!this.suspended) {
                return
            }
            const recovery = recoveryEntriesByRun.get(runId)
            if (!recovery || recovery.advancedDecisions.has(toolCallId)) {
                return
            }
            recovery.advancedDecisions.add(toolCallId)
            this.revealNextRestoredPendingCard(runId)
            this.promoteNextForm()
            if (this.restoredPendingQueue.length === 0) {
                clearRecoveryEntries(runId)
            }
        },

        /**
         * 串行呈现 —— 当前卡决完后把快照里下一张补上。
         *
         * 只消费 `restoreSuspendedSnapshot` 留下的同批队列：**同步、不发请求、不加提示、不新建连接**
         * （决策路径已按既有口径重连）。活轮里尚未发帧（`req=false`）的条目不在队列中，仍由实时帧
         * 到达建卡 —— 与升级前完全一致。调用点在 `clearSuspendedIfNoOtherConfirms` 之前：新卡一出现，
         * 挂起态与输入禁用语义自然延续（全部决完后才收口）。
         */
        revealNextRestoredPendingCard(runId: string): void {
            if (!this.suspended || this.restoredPendingQueue.length === 0) {
                return
            }
            if (this.activeRunId !== runId) {
                // 轮次身份已变：旧队列整体作废（不得把旧轮的卡补进新轮）
                this.restoredPendingQueue = []
                return
            }
            const next = this.restoredPendingQueue.find((entry) => !this.hasDecidedPendingResidue(entry.toolCallId)) ?? null
            if (!next) {
                this.restoredPendingQueue = []
                return
            }
            // 命中的这张出队；跳过的已决条目留在队里（下次扫描仍会跳过），不会复活
            this.restoredPendingQueue = this.restoredPendingQueue.filter((entry) => entry !== next)
            this.rebuildPendingCard(next, runId)
            this.backfillRestoredGenerativeForms(runId)
        },

        /** 同轮续收：保留持久历史/镜像，只应用连接交付的有序帧。 */
        async resumeSnapshotStream(
            runId: string,
            lastSeq: string,
            hostMessageId?: string,
            awaitingInput = false,
            _onReplaySettled?: () => void
        ): Promise<void> {
            const entrySessionEpoch = sessionEpoch
            const entryRoundEpoch = roundEpoch
            // 问题2：同上 —— 首个 await 之前同步登记，stop 同 tick 才能停到这一轮。
            pendingAttachRunId = runId
            if (entrySessionEpoch !== sessionEpoch || entryRoundEpoch !== roundEpoch) {
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                return
            }
            // Task 4 引导门：续收是对话域 SSE（带身份头），无后端发号会话不建连。
            if (this.sessionId === '') {
                const sessionId = await this.ensureSession()
                if (entrySessionEpoch !== sessionEpoch || entryRoundEpoch !== roundEpoch) {
                    if (pendingAttachRunId === runId) {
                        pendingAttachRunId = null
                    }
                    return
                }
                if (sessionId === '') {
                    if (pendingAttachRunId === runId) {
                        pendingAttachRunId = null
                    }
                    return
                }
            }
            const admission = this.admitSessionAccess()
            if (admission !== true && !(await admission)) {
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                return
            }
            if (entrySessionEpoch !== sessionEpoch || entryRoundEpoch !== roundEpoch) {
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                return
            }
            // 问题3/8：已停止的轮（内存停止态 / run 级墓碑）不得被续收复活 ——
            // 不并入、不清 stopped、不重新锁输入。
            if (this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                this.stoppedRunId = runId
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                return
            }
            // C193-2 窄方案：有效重放锚点 = 已应用 ∪ 持久历史完整物化（只认宿主 runId 匹配、
            // 带持久 entryId 的工具段）。在 canJoin 之前算一次，三处消费保持同一个号：
            // ①并入分支的 runSeq（单调闸）②新连接的 runSeq（单调闸）③reattach 的 lastSeq。
            const anchorHost = hostMessageId
                ? this.messages.find((item) => item.id === hostMessageId)
                : undefined
            const materialized = persistentMaterializedToolSeq(anchorHost, runId)
            const effectiveLastSeq = materialized !== null && compareSeq(materialized, lastSeq) > 0
                ? materialized
                : lastSeq
            // M08（single-flight）：同一 runId 只允许一条活动 SSE。已有连接正在写这一轮时**并入**它 ——
            // 不新建连接、不换轮次身份（换身份会让在跑连接的登记与回调一起失效），锚点统一为
            // 「已收最大序号」。两个恢复入口并发（reattachActive + resumeSnapshotStream）因此
            // 不会再出现"全量回放 + 增量续收"两条并存、重连预算翻倍。
            if (this.canJoinRunStream(runId)) {
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                this.runSeq = recordRunSeq(this.runSeq, runId, effectiveLastSeq)
                this.loading = true
                this.streamInterrupted = false
                const joined = hostMessageId ? this.messages.find((item) => item.id === hostMessageId) : null
                if (joined && (!joined.done || joined.runId === runId)) {
                    joined.streaming = true
                    joined.done = false
                    reopenRecoveredStreamPart(joined)
                }
                return
            }
            // 本入口是**同一轮**的续收连接（挂起收流 → 决策后重连 / 刷新恢复），
            // 慢前端工具的结局仍属于本轮 ⇒ 不递增 `roundEpoch`（否则工具回灌会在重连后被误丢）。
            const driveToken = this.acquireRunStreamDrive(runId)
            if (driveToken === null) {
                // M08-R2：这一轮的驱动权已在别处（连接存活 / 退避 / 重连中），或预算已用尽 ⇒
                // 不再另起一条驱动。旁观入口不改写现场（loading / suspended 归持有者）。
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                return
            }
            const previous = currentAbort
            this.runSeq = recordRunSeq(this.runSeq, runId, effectiveLastSeq)
            this.loading = true
            this.streamInterrupted = false
            // 新连接 ≠ 被停止的那条连接 —— `stop()` 留下的 stopped 置位只该
            // 作用于被中止的那一轮，不能跨连接生效（否则本连接断流时 onClose 会误判"用户主动停止"
            // 而不报"结果可能不完整"）。复位点与 send() / resetSession() 对齐。
            this.stopped = false
            const controller = new AbortController()
            currentAbort = controller
            this.activeStreamRunId = runId
            // M08：记下这条连接是否按"挂起等待"语义建立 —— 这类连接不参与并入（见 canJoinRunStream）。
            this.activeStreamParked = awaitingInput
            // 无宿主（I-1「无卡挂流」）：置 null —— `handleFrame` 收到 `assistantId === undefined` 时
            // 按"本轮"处理并惰性取用当前助手消息，故 null 与 undefined 在此等价。
            activeRoundHostId = hostMessageId ?? null
            // 建连登记已完成 ⇒ "待登记接管"的临时证明使命结束（此后以 activeStreamRunId 为准）。
            if (pendingAttachRunId === runId) {
                pendingAttachRunId = null
            }
            // 续收证明本轮仍有后续帧：只恢复已属于本轮的宿主活动事实，不触碰无关历史助手。
            const host = hostMessageId ? this.messages.find((item) => item.id === hostMessageId) : null
            if (host && (!host.done || host.runId === runId)) {
                host.streaming = true
                host.done = false
                reopenRecoveredStreamPart(host)
                // 续收 = 这一轮又有活的驱动：上一段断流事实作废
                delete host.interrupted
                delete host.interruptedReason
            }
            /**
             * R6（issue#5）：续收连接是否仍是"当前轮"（旧连接的断流提示不写进新轮）。
             * M08：连接身份 = 句柄引用 **+ 建连时的轮次纪元** —— 停止/换轮（`roundEpoch` 递增）
             * 之后，被中止的旧连接即使还在派发回调，也一律失效（不写段、不写提示、不写轮次状态）。
             */
            const streamEpoch = roundEpoch
            const isCurrentRound = (): boolean => currentAbort === controller && roundEpoch === streamEpoch
            /** M08-R2：本次生命周期的收尾事实（判"是否消耗预算"只认它）。 */
            const closeTrace: { info: { terminal: boolean; suspended?: boolean } | null } = {info: null}
            // 防双连接：**先换身份再中止旧连接** —— 旧连接的收尾此时判定为"非本轮"，
            // 其 onClose 的断流提示不会写脏新连接的现场。但旧连接若挂着 pre-start 停止意向，
            // 保留它等被停轮 start（见 releaseSupersededTransport），不得掐掉唯一的补 cancel 通道。
            releaseSupersededTransport(previous)
            try {
                await aiApi.reattachRun(
                    runId,
                    {
                        onFrame: (frame) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            this.handleFrame(frame, hostMessageId, true)
                        },
                        onReconnect: () => {
                            if (isCurrentRound()) {
                                this.streamInterrupted = false
                            }
                        },
                        // 归档缺口只认**后端响应头**的明确标记（正常跳号/心跳一律不推断）。
                        onArchiveTrim: (signal) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            this.canNoteArchiveTrim(signal)
                        },
                        onClose: (info) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            closeTrace.info = info
                            // 苞 B 项 3：用户主动停止不报断流（同 send 的守卫；重挂/续收路径同样适用）
                            // 挂起导致的服务端收流同样是正常收尾（多卡批次里第 2 张卡
                            // 送达后就会再断一次；此时不提示"结果可能不完整"）。
                            if (info.suspended) {
                                return
                            }
                            // "准备中"不是断流 —— 准备中的自动恢复由 notePreparingState 排。
                            if (this.preparingRun) {
                                return
                            }
                            if (info.terminal) {
                                this.sealAuthoritativeTerminal(runId, info, hostMessageId)
                                return
                            }
                            if (!this.stopped) {
                                this.streamInterrupted = true
                                this.lastRoundOutcome = 'interrupted'
                                // 续收耗尽同样要封口（断流 ≠ 仍在生成）。
                                // 把本连接的 runId 一并给出 —— 无宿主 id 的"无卡挂流"
                                // 只能封本 run 的宿主，不得回落到别的未收尾助手消息。
                                this.sealInterruptedHost(hostMessageId, runId)
                            }
                        }
                    },
                    {signal: controller.signal, lastSeq: effectiveLastSeq, awaitingInput}
                )
            } finally {
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                if (isCurrentRound()) {
                    // 不置 suspended = false：挂起卡状态由帧/投影决定，done 帧的 handler 会自己清
                    this.loading = false
                    currentAbort = null
                    activeRoundHostId = null
                    this.activeStreamRunId = null
                    this.activeStreamParked = false
                }
                if (typeof closeTrace.info?.suspended === 'boolean' && closeTrace.info?.suspended) {
                    _onReplaySettled?.()
                }
                // M08-R2：驱动收尾 —— 连接结束不等于放弃这一轮。只有"中断"（真断流）才消耗预算；
                // 终态 / 挂起收尾 / 准备中 / 用户停止 / 被新驱动接管都不消耗。
                const closeInfo = closeTrace.info
                this.settleRunStreamDrive(runId, driveToken, closeInfo !== null
                    && !closeInfo.terminal
                    && !closeInfo.suspended
                    && !this.stopped
                    && this.preparingRun === null)
            }
        },

        /**
         * **决策 / 回灌之后带 lastSeq 重连收流**。
         *
         * <p>
         * 挂起即断之后，人等人的那段时间没有连接 —— 决策送达后本轮的后续帧
         * （`confirm_decision` / `delta` / `tool_start` / `done` …）只会进归档。这里以
         * `runSeq[runId]`（前端已知的最大帧序号）为锚点重连，服务端只补 `seq > lastSeq`
         * 的差量（delta 也入档），于是"决策 → 续跑"既不重复渲染也不缺口。
         *
         * <p>
         * 复用 {@link resumeSnapshotStream}：**续写原宿主消息**（不新起助手消息、不引入任何新 UI），
         * 失败提示沿用该路径既有的 `onClose` 口径（自动重连尝试本身静默，不新增元素）。
         * 只在 `suspended` 为真时动作：非挂起轮的 POST（如 409 幂等收敛）不需要重连。
         *
         * <p><b>M-d（fix2）：帧先于 POST 时也要续收。</b>结局帧与决策同锁发出，`confirm_decision` /
         * `frontend_tool_result` 可能**先于** POST 响应抵达并把 `suspended` 清掉（"这张卡不再等人"
         * 是真话，但**本轮**仍在服务端挂起：后面还有 `req=false` 的卡要发请求帧、还有工具结果与终帧）。
         * 此时若不续收，本轮再无连接 ⇒ 后续帧与下一张卡永远不到，用户下一条消息撞 409。
         * 补救分支的判据（任一不满足即不连，**绝不盲连**）：决策前确实处于挂起（`parkedAtDecision`）、
         * 本轮没换（`activeRunId` 一致）、没被停止、当前没有在跑的连接（`loading === false`：
         * inline 前端工具回灌时流还开着，另开一条就是重复连接）、且 POST 期间没有收口
         * （`roundTerminalSeq` 未变 —— 不对终态重连）。
         *
         * @param parkedAtDecision 提交那一刻是否处于挂起（`suspended`）—— 由调用方在 await **之前**捕获
         * @param terminalSeqAtDecision 提交那一刻的 {@link roundTerminalSeq} 快照
         */
        async reconnectSuspendedRun(
            runId: string,
            toolCallId: string,
            parkedAtDecision: boolean,
            terminalSeqAtDecision: number,
            preserveSnapshotRestores = false
        ): Promise<void> {
            if (this.versionStopped || this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                return
            }
            const admission = this.admitSessionAccess()
            if (admission !== true && !(await admission)) {
                return
            }
            if (this.versionStopped || this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                return
            }
            const host = this.messages.find((item) => item.parts.some(
                (part): boolean => part.kind === 'tool' && part.toolCallId === toolCallId
            )) ?? (recoveryEntriesByRun.get(runId)?.byToolCallId.has(toolCallId)
                ? findLast(this.messages, (item) => item.role === 'assistant' && item.runId === runId)
                : undefined)
            if (!host) {
                return
            }
            if (!this.suspended) {
                // `loading` 只代表"有一条连接在跑"，不代表它能送达续跑帧：按 park 语义建立的连接
                // （`activeStreamParked`，服务端送达请求帧后即收流）在回灌/结局帧之后就不再属于这一轮 ——
                // 此时不重连就会漏掉随后的 `done`（刷新恢复 + 自动工具补驱动的现场）。非 park 连接仍按
                // 既有口径并入，不重复建连。
                const streamCanContinue = this.loading && !this.activeStreamParked
                if (!parkedAtDecision || this.stopped || streamCanContinue
                    || this.activeRunId !== runId || roundTerminalSeq !== terminalSeqAtDecision) {
                    return
                }
            }
            const awaitingInput = this.hasOtherPendingCards(toolCallId)
            // M08-R2：决策送达是**显式动作** —— 重新接管该 run 的驱动（重置预算；挂起语义连接
            // 不再代表后续帧）。决不能让"单飞/预算"把决策后的合法续跑吞掉。
            this.restartRunStreamDrive(runId, preserveSnapshotRestores)
            void this.resumeSnapshotStream(runId, this.runSeq[runId] ?? '0', host.id, awaitingInput)
        },

        /**
         * 发一轮消息（含渐进披露上下文注入 + 工作区动作同步）。
         * 所有发送都会记录并展示用户消息（不存在"跳过用户气泡"的通道）。
         */
        async send(text: string): Promise<AiSendResult> {
            const content = text.trim()
            if (isEmpty(content)) {
                // 空内容依旧静默（面板层已用 trim 拦过，此处只是防御）
                return {outcome: 'not-sent', userMessageId: null}
            }
            if (this.versionStopped) {
                return {outcome: 'not-sent', userMessageId: null}
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                this.applySessionExpiry(this.sessionExpiryState)
                this.noteSessionExpiredOnce()
                return {outcome: 'not-sent', userMessageId: null}
            }
            // 本轮是否“已有历史”：只看本地实际历史（发号/乐观消息之前捕获）。
            // 已发号本身不等于续聊——首轮新会话必须为 false。
            const expectExistingSession = this.messages.length > 0
            // O02：同 tick 的「停止 + 发送」—— 停止是一个决策，必须**先落地**（本地收敛同步生效，
            // 这里等 cancel 送达）再判断能不能发、是不是忙态：否则 /chat 会撞上停止尚未传播的
            // 残留 409，界面随即谎报"上一轮仍在进行中"。等待有界（见 waitForStopSettlement）。
            if (this.stopping || stopSettleGate !== null) {
                await waitForStopSettlement()
            }
            if (this.loading || this.isBusinessWriteBlocked) {
                // 在途轮或恢复对账期间输入框可输入，但回车/发送**不响应且零提示**：
                // 不弹 notice、不写占位气泡、不清草稿。恢复完成后才按权威状态重新开放发送。
                return {outcome: 'not-sent', userMessageId: null}
            }
            // 待补切 AI 导航的补切尚未完成时，新独立用户轮必须等 B 会话切换落定，
            // 不得在 B 上下文下用旧源会话 A 发送（也不写 B→A 映射）。
            const navigationCompletion = aiTaskNavigationCompletionTask
            if (navigationCompletion !== null) {
                await navigationCompletion
            }
            if (this.loading || this.isBusinessWriteBlocked) {
                return {outcome: 'not-sent', userMessageId: null}
            }
            // Task 4 引导门：会话必须由后端发号；拿不到号（身份未就绪/发号失败）就**不发请求**，
            // 也绝不把空 id 交给后端（前端已在入口处拒绝，服务端 identity/session 校验才有意义）。
            const sessionId = await this.ensureSession()
            if (sessionId === '' || this.loading || this.isBusinessWriteBlocked) {
                return {outcome: 'not-sent', userMessageId: null}
            }
            const workspace = useWorkspaceStore()
            // 新消息 = 真正换轮：上一轮"正在接管但未登记"的 run 不再属于当前轮（问题2）。
            pendingAttachRunId = null
            authoritativeTerminalSealedRunId = null
            clearPendingToolPartSeqs()
            // 新消息 = 真正换轮 —— 上一轮在途的前端工具结局自此一律丢弃
            roundEpoch += 1
            // 上一轮快照恢复留下的串行队列随换轮作废（不得把旧卡补进新轮）
            this.restoredPendingQueue = []
            // 同批排队的表单同理 —— 换轮即整队作废（连同各自草稿）
            this.clearQueuedForms()
            const userMessage = this.recordUserMessage(content)
            const userMessageId = userMessage.id
            const assistant = this.appendAssistantMessage()
            this.loading = true
            this.stopped = false
            clearNotice(this)
            this.clearManualRecovery()
            this.streamInterrupted = false
            // 新轮不继承上一轮的压缩/准备中阶段（首帧到达前也不残留旧提示）
            this.clearCompactingMessages()
            this.clearPreparingRun()
            this.lastRoundOutcome = 'ok' // 新轮复位「继续」入口判据
            // 回执位是**轮次现场**：上一轮的 ui_event 回执不带到新轮（成功类导航本就不写，
            // 失败类也属于上一轮的事实 —— 见 SILENT_SUCCESS_UI_EVENTS 的边界）
            this.lastUiEventResult = null
            this.poolSaturated = null
            // 新一轮即作废上一轮的"回到进行中的回答"入口（它指的那一轮可能已经结束）
            this.busyRun = null
            // M08-R2：新轮 = 上一轮已放弃 ⇒ 释放它的驱动所有权（预算记录不再有消费者）
            this.forgetRunStreamDrive()
            // 新发送 = 新的轮次现场 —— 上一轮排着的自动恢复一律作废
            // （否则刷新后的首帧超时恢复可能把旧轮接回来盖到新轮上）。
            cancelAutoRecovery()
            clearTerminalHistoryState(sessionId)
            this.autoRecoveryUsed = {}
            // 界面播报（aria-live 的一次性文案）按轮收口：上一轮的"已选择…"不带到新轮
            this.uiAnnouncement = null
            clearUiAnnouncement()
            const controller = new AbortController()
            currentAbort = controller
            activeRoundHostId = assistant.id
            this.activeStreamRunId = null // runId 由 start 帧给出（见 handleFrame 的 start 分支）
            this.activeStreamParked = false
            /** 停止闭环：发送**之前**生成并落镜像（start 前停止 + 刷新的唯一精确关联键）。 */
            const clientRequestId = newClientRequestId()
            this.pendingClientRequestId = clientRequestId
            this.clientRequestStopped = false
            this.writeMirrorNow()
            /** R1/R6（issue#5）：本轮是否仍是"当前轮" —— 以 AbortController 身份为准。 */
            const isCurrentRound = (): boolean => currentAbort === controller

            /** error 终帧会让 `aiApi.chat` 正常 resolve（不是 reject）；用本轮局部标记与开流前 catch 区分。 */
            let sawErrorTerminal = false
            let sealedTerminalOutcome: AiSendOutcome | null = null
            /** 410 SESSION_PURGED 收口为只读终态；本次发送确实失败，面板据此回稿。 */
            let purgedFailure = false
            /** 409 主版本停止收口为只读终态；本次发送确实失败，面板据此回稿。 */
            let versionStoppedFailure = false
            /** 本轮是否已收到**任何**帧 —— 有产出后一律不重试（非零副作用）。 */
            let sawAnyFrame = false
            /** 本轮收尾是否为"挂起导致的服务端收流"（正常收尾）—— finally 据此保留 suspended。 */
            let suspendedClose = false
            /**
             * 首帧超时（**一帧都没有**）已排上自动恢复 ⇒ finally 让位。
             *
             * <p>为什么让位：恢复会把本轮宿主接回续收（同一条助手消息继续写）。若这里照旧复位
             * `loading` 并封口宿主，刚接上的续收就被判成"已结束"，帧只能写进新气泡。
             */
            let firstFrameRecovery = false
            /** 首帧超时（零帧 = 零副作用）的自动恢复：只按快照把**既有轮**接回来，绝不重发。 */
            const canStartFirstFrameRecovery = (): boolean => this.canStartAutoRecovery(
                'first-frame',
                async () => {
                    if (this.stopped || !isCurrentRound()) {
                        return true
                    }
                    if (!(await this.admitSessionAccess()) || this.stopped || !isCurrentRound()) {
                        firstFrameRecovery = false
                        return true
                    }
                    // 同 `notePreparingState` —— 恢复在途期间置位恢复期标志，
                    // 否则这条自动恢复路径的呈现层判据（`turnStillOpen`）仍会把恢复当成"本轮未终态"。
                    const operation = beginRecoveryOperation(this)
                    try {
                        await this.restoreSnapshotGuarded()
                    } finally {
                        endRecoveryOperation(this, operation)
                    }
                    // 成功只认真的接回连接、挂起或准备中现场，不用笼统 loading 冒充恢复成功。
                    const attached = this.activeStreamRunId !== null
                        || this.activeStreamParked
                        || this.preparingRun !== null
                    if (attached) {
                        return true
                    }
                    // 没有可接回的轮：**不在这里**动连接登记 —— 那会把 `isCurrentRound()` 提前判假，
                    // 让下一次尝试误读成"本轮已被替换"而报成功。收尾统一交给 `onExhausted`（结构保证）。
                    return false
                },
                () => {
                    // 耗尽必须有**结构保证**的收尾 —— 不依赖 `restoreSnapshotGuarded`
                    // 内部恰好走了 `sealLeftoverInFlight`/`sealRecovery`：解禁输入（loading=false）+
                    // 封口本轮宿主（不留"工作中无连接"），首帧超时提示保留为手动出口。
                    if (!isCurrentRound()) {
                        return
                    }
                    this.loading = false
                    if (currentAbort === controller) {
                        currentAbort = null
                        activeRoundHostId = null
                        this.activeStreamRunId = null
                        this.activeStreamParked = false
                    }
                    this.sealInterruptedHost(assistant.id)
                    this.publishInterruptedRecovery('first-frame')
                }
            )
            const handlers: SseFrameHandlers = {
                onFrame: (frame) => {
                    /**
                     * 切身份 / 换会话后保留的旧传输只做一件事 —— 等被停轮自己的
                     * start，然后按**旧身份**补 cancel；其它帧（含 start 之后）一律不写新现场。
                     */
                    if (isConsumedStopTransport(controller)) {
                        return
                    }
                    if (isCancelOnlyStopTransport(controller)) {
                        if (frame.type === 'start' && frame.runId !== undefined && frame.runId !== '') {
                            this.canCancelRunIfStopIntended(frame.runId, assistant.id, controller)
                        }
                        return
                    }
                    sawAnyFrame = true
                    if (isCurrentRound() && frame.type === 'error') {
                        sawErrorTerminal = true
                    }
                    // start 帧之前就停止过（runId 当时未知）⇒ 这条 start 带来 runId，立刻补真实
                    // cancel。**不挂 isCurrentRound 门**：停止后连接仍在（C2 故意不 abort），而轮次身份判据
                    // 是"连接句柄"级的，任何被替换过的句柄都会把这一帧挡在补 cancel 之外；归属改由
                    // `canCancelRunIfStopIntended` 的"同一传输 + 同一宿主"判据保证（不同宿主的 start 只忽略，
                    // 不清除旧意向、也不误取消新轮）。
                    if (frame.type === 'start' && frame.runId !== undefined && frame.runId !== '') {
                        if (this.canCancelRunIfStopIntended(frame.runId, assistant.id, controller)) {
                            // 已精确补过 cancel：这一帧及其后的旧帧不再进入本地现场（停止轮已封口）。
                            return
                        }
                    }
                    this.handleFrame(frame, assistant.id)
                },
                onClose: (info) => {
                    // 这条传输收尾仍没等到 start ⇒ 挂在它上面的停止意向再无落地机会（先于
                    // 身份判定清 —— 旧传输的收尾同样要清，否则残留意向会活到 TTL）。
                    this.dropStopIntentFor(controller)
                    if (this.versionStopped || !isCurrentRound()) {
                        return // 版本停止/旧轮断流提示不得覆盖新轮状态
                    }
                    // 用户主动停止的轮次不报断流 —— abort → terminal=false 是停止的**正常**收尾，
                    // 不是断流。`stopped` 只在 stop() 置位，在每次新连接建立处（send/reattachActive/
                    // resumeSnapshotStream）与 resetSession 复位 ⇒ 只影响被停止的那一轮。
                    // 挂起即断 —— 服务端在卡面请求帧之后主动收流，同样不是断流。
                    if (info.suspended) {
                        // 正常收尾：卡还等着人决策（suspended 保持为真，由决策/终帧路径自己收口），
                        // 不置 streamInterrupted、不出「结果可能不完整」（决策后由 confirm/回填路径重连补帧）。
                        suspendedClose = true
                        return
                    }
                    if (info.terminal) {
                        const terminalRunId = assistant.runId ?? this.activeRunId
                        if (terminalRunId) {
                            this.sealAuthoritativeTerminal(terminalRunId, info, assistant.id)
                            sealedTerminalOutcome = this.lastRoundOutcome === 'ok' ? 'ok'
                                : this.lastRoundOutcome === 'cancelled' ? 'cancelled' : 'error'
                        }
                        return
                    }
                    if (!this.stopped) {
                        // 断流先只记内部事实；最终是否提示由恢复收尾决定。
                        this.streamInterrupted = true
                        this.lastRoundOutcome = 'interrupted'
                        if (info.timeoutStage === 'first-frame') {
                            // 零帧时只接回既有轮，绝不重发；已有恢复链时也让它继续接管。
                            firstFrameRecovery = !sawAnyFrame
                            if (firstFrameRecovery) {
                                canStartFirstFrameRecovery()
                            }
                        }
                        // 断流不是结局：确认卡/表单仍在等用户动作，activeForm 与待决段必须原样保留
                        //（重挂或刷新后由 restoreSuspendedSnapshot 按后端快照续上），只认终帧/取消才收口。
                    }
                }
            }

            const options: SseStreamOptions = {signal: controller.signal}
            // 契约联动：上下文里带上"用户刚手点了什么"（buildContext 的 extra.recentActions）；
            // 动作只注入这一轮，构造完即清空，避免下一轮重复携带。
            const context = workspace.buildContext()
            workspace.clearRecentActions()
            // 参数 popover 已退场，`stores/ai-model.ts` 随之删除 ——
            // 请求体**既不带 modelId 也不带 params**（模型与采样参数一律用后端配置；后端能力保留）。
            /** 收尾判定：身份已失效优先，其次用户停止 / 断流，最后才是调用方的正常/异常兜底。 */
            const settleOutcome = (fallback: AiSendOutcome): AiSendOutcome => {
                // 已按停止意向补过 cancel 的旧传输（切身份 / 换会话后仍在收尾）：这是停止的收尾，
                // 不是"被别的轮打断"，面板不应回稿或提示断流。
                if (isConsumedStopTransport(controller) || stopAbortedControllers.has(controller)) {
                    return 'cancelled'
                }
                if (!isCurrentRound()) {
                    return 'interrupted'
                }
                if (this.stopped) {
                    return 'cancelled'
                }
                if (sealedTerminalOutcome !== null) {
                    return sealedTerminalOutcome
                }
                if (this.streamInterrupted) {
                    return 'interrupted'
                }
                return fallback
            }
            let outcome: AiSendOutcome
            /**
             * 同一条 /chat 的重复回执：已交给既有 reattach 接管本轮。
             * 收尾必须让位（不得把刚接上的宿主封口/把 loading 复位），由 reattach 的连接负责收口。
             */
            let delegatedToDuplicate = false
            try {
                /**
                 * **开流前**瞬时失败的有界重试。
                 *
                 * <p>零副作用的判据是结构性的：一个帧都没收到（`sawAnyFrame === false`）⇒ 后端没有产出
                 * 任何可观察的东西，重发同一条请求不会重复正文/工具副作用；重试**复用**同一条用户气泡与
                 * 同一个 assistant 宿主（不追加消息）。一旦收到任何帧，退化为既有失败路径（绝不重放）。
                 */
                let preStreamAttempt = 0
                for (; ;) {
                    try {
                        await aiApi.chat(
                            {sessionId, message: content, context, clientRequestId, expectExistingSession},
                            handlers,
                            options
                        )
                        break
                    } catch (error) {
                        logCaughtError(error, 'stores/ai.ts:7253')
                        /**
                         * 停止闭环兼容批：开流前瞬时失败会用**同一个 clientRequestId** 重发 /chat。
                         * 若第一次请求其实已到达后端（映射已绑定既有 run），后端回 409 SESSION_BUSY +
                         * `duplicateRequest=true`（回显同一个 id）。这里必须识别为"同一请求"，走既有
                         * events/reattach 自动收帧：不重试、不报错、不回收气泡、不新建第二条驱动。
                         */
                        const duplicateRunId = duplicateClientRequestRunId(error, clientRequestId)
                        if (duplicateRunId !== null) {
                            if (this.stopped || this.stoppedRunId === duplicateRunId) {
                                // 停止优先：已停轮/墓碑明确拒绝接管，不得返回 ok。
                                // 只有这条 send 的宿主仍是当前轮时才打「已停止」；新轮已起时不得标到新轮上。
                                if (this.stoppedRunId === duplicateRunId && !this.stopped
                                    && activeRoundHostId === assistant.id) {
                                    this.markStoppedMessage()
                                    this.lastRoundOutcome = 'cancelled'
                                }
                                outcome = 'cancelled'
                                return {outcome, userMessageId}
                            }
                            if (!isCurrentRound()) {
                                // 这条 send 已被新轮/新会话取代：不接管旧现场，也不回稿（重复请求不能变成
                                // "再发一次"）；按取消结局收尾，真正的收口由取代它的轮次负责。
                                outcome = 'cancelled'
                                return {outcome, userMessageId}
                            }
                            const duplicate = this.canAdoptDuplicateClientRequest(duplicateRunId, assistant.id)
                            if (duplicate !== null) {
                                // 同步接管已登记；send 等首次权威 probe，终态不得提前包装成 ok。
                                delegatedToDuplicate = true
                                const duplicateOutcome = await duplicate.completion
                                outcome = duplicateOutcome ?? 'ok'
                                return {outcome, userMessageId}
                            }
                            // 接管未成立（宿主缺失/现场已换）：同样不回稿（避免用户把同一条消息再发一次）。
                            // finally 正常清场；本轮已由后续 reattach/恢复或新轮负责。
                            outcome = 'cancelled'
                            return {outcome, userMessageId}
                        }
                        const retryable = preStreamAttempt < PRE_STREAM_RETRY_MAX
                            && !sawAnyFrame
                            && !this.stopped
                            && isCurrentRound()
                            && !controller.signal.aborted
                            && isTransientPreStreamError(error)
                        if (!retryable) {
                            throw error
                        }
                        preStreamAttempt += 1
                        await new Promise((resolve) => setTimeout(resolve, PRE_STREAM_RETRY_DELAY_MS))
                        if (this.stopped || !isCurrentRound() || controller.signal.aborted) {
                            throw error
                        }
                    }
                }
                outcome = settleOutcome(sawErrorTerminal ? 'error' : 'ok')
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:7307')
                const versionUnsupported = isConversationVersionUnsupportedError(error)
                const busyConflict = error instanceof ApiError && error.code === ErrorCode.SESSION_BUSY
                const sessionPurged = error instanceof ApiError && error.code === ErrorCode.SESSION_PURGED
                const sessionExpired = error instanceof ApiError && error.code === ErrorCode.SESSION_EXPIRED
                // 409 回执里的 runId 只作**手动**"回到进行中的回答"入口。
                // 不自动重挂、不轮询；持有者不可知（unknown=true / 无 runId）时不登记，绝不编造地址。
                // O02：还必须是**权威活动运行** —— 本端刚停止的那一轮、已收到终态的轮都不是
                // "上一轮仍在进行中"（那是停止尚未传播的残影 / 已结束的轮），此时只留"没发出去"的提示。
                if (busyConflict && error instanceof ApiError) {
                    const busy = readBusyRunRef(error)
                    // **不拿 409 猜归属去取消**。会话级 409 的 runId 无法证明是本端被停
                    // 的那一轮（可能是另一页签刚起的新轮），猜着取消会误杀别人的轮。归属只认"同一宿主的
                    // start 帧"（见 `canCancelRunIfStopIntended`）—— C2 保留 /chat 传输正是为了让这条路径可达。
                    // 因此这里照旧：能证明是本端已停的轮（stoppedRunId）或已终态的轮才不算"仍在进行中"。
                    this.busyRun = this.isAuthoritativeBusyRun(busy) ? busy : null
                }
                if (versionUnsupported) {
                    if (isCurrentRound()) {
                        this.handleChatError(error, assistant.id)
                        this.applyConversationVersionStopped()
                        versionStoppedFailure = true
                    }
                } else if (sessionExpired) {
                    // 410 SESSION_EXPIRED = 本地有历史但服务端口子已自然过期：不清本地旧内容、
                    // 不 adoptFreshSession（不自动重建旧 id）、不自动重发；提示后由用户显式新建。
                    if (isCurrentRound()) {
                        // 先走通用错误收口（清乐观气泡/错误卡），再落过期状态与提示 ——
                        // 顺序保证过期提示不被 handleChatError 的通用文案覆盖。
                        this.handleChatError(error, assistant.id)
                        this.applySessionExpiry('expired')
                        setNotice(this, 'ai.notice.sessionExpired')
                    }
                } else if (sessionPurged) {
                    // 410 SESSION_PURGED = 服务端已销毁该 sessionId（`/chat` 开新轮前的销毁守卫）：
                    // 不清本地旧内容、不换 sessionId、不自动创建新会话、不自动重发；统一收敛为只读终态，
                    // 由用户显式「新建对话」走正常创建流程。
                    if (isCurrentRound()) {
                        this.handleChatError(error, assistant.id)
                        this.applySessionExpiry('purged')
                        setNotice(this, 'ai.notice.sessionPurged')
                        purgedFailure = true
                    }
                } else if (isCurrentRound()) {
                    this.handleChatError(error, assistant.id) // 旧轮的异常提示不写进新轮
                } else if (busyConflict) {
                    // 409 与刷新恢复竞态时，本轮身份已在恢复路径上被换掉
                    // ⇒ 只按旧守卫处理会把这次失败**整段吞掉**（既无提示、也不回收乐观气泡，幻影双份留在屏上并写进镜像）。
                    // 失败的是"这次发送"本身而不是别的轮，故照常给一句"没发出去"。
                    setNotice(this, 'ai.notice.sendFailed')
                }
                // 409 SESSION_BUSY 的**乐观气泡回收** —— 先把"以为发出去了"的用户气泡与
                // 空气泡撤掉，草稿只留在输入框一处（否则会同时留下"已发送"气泡 + 回填的草稿，
                // 形成幻影双份并随镜像持久化）。按 id 只撤本次发送造出的两条，与轮次身份无关。
                if (busyConflict) {
                    this.messages = this.messages.filter(
                        (message) => message.id !== assistant.id && message.id !== userMessageId
                    )
                }
                // 410 SESSION_PURGED 收口后本轮已终止 ⇒ 这次发送**确实失败**（不是"被别的轮打断"）：
                // outcome 必须是 'error'，面板据此回稿。其余情形仍按"是否还是本轮"判定。
                outcome = (purgedFailure || versionStoppedFailure) ? 'error' : settleOutcome('error')
            } finally {
                // 重复回执已交给既有 reattach：本轮现场（loading / 宿主流式态 / 连接句柄）
                // 归 reattach 所有，这里不得复位或封口（否则刚接上的帧会写进一条已 done 的气泡）。
                if (!delegatedToDuplicate) {
                    if (isCurrentRound() && !firstFrameRecovery) {
                        // 只有"仍是本轮"时才复位轮次级状态 —— 否则旧轮的收尾会把新轮抹平
                        // （界面谎报空闲 + 新轮丢失本地取消句柄）
                        this.loading = false
                        // 挂起收流不再无条件清 suspended —— 卡还在等人，
                        // 清掉会让停止按钮消失、输入区解禁（"这一轮其实没结束"被谎报成空闲）。
                        if (!suspendedClose) {
                            this.suspended = false
                        }
                        if (this.streamInterrupted && !this.stopped) {
                            this.publishInterruptedRecovery('interrupted')
                        }
                        currentAbort = null
                        activeRoundHostId = null
                        this.activeStreamRunId = null
                        this.activeStreamParked = false
                    }
                    const target = this.messages.find((message) => message.id === assistant.id)
                    // 挂起收流时本轮尚未结束（决策后还要续跑），不封口消息 —— 与流派 A 的观感一致：
                    // 气泡仍是流式态，终帧（done/error）一到由 handleFrame 的既有路径封口。
                    // 首帧超时且已排上自动恢复时不封口 —— 恢复会把这条宿主接回续收，
                    // 这里先封就等于把刚接上的那一轮判成结束（后续帧只能落到新气泡）。
                    if (target && !target.done && !suspendedClose && !firstFrameRecovery) {
                        target.streaming = false
                        target.done = true
                        // 断流（ADR-6）落消息级事实：刷新/重载后「继续」入口据此判定（镜像可恢复）。
                        if (this.streamInterrupted && !this.stopped) {
                            target.interrupted = true
                            this.writeMirrorNow()
                        }
                    }
                }
            }
            return {
                outcome,
                userMessageId
            }
        },

        /**
         * 处理 409/503 等开流前失败（按错误码给不同文案与动作）。
         *
         * <p>问题4：调用方主动停止（`stopped`）后的失败一落不写 —— 停止的本地收敛已经完成，
         * 主动 abort 引起的异常不是"本轮出错"，不得挂错误卡/错误正文。
         */
        handleChatError(error: unknown, assistantId?: string): void {
            if (this.stopped) {
                return
            }
            if (assistantId) {
                const message = this.messages.find((item) => item.id === assistantId)
                if (message) {
                    message.streaming = false
                    message.done = true
                }
            }
            // 错误卡族（demo v7.7 裁决区 08）—— 内联于**出错那一轮的消息**（非顶部固定）。
            // 分类见 utils/error-card.ts；已有专属 Alert 的码返回 null（不重复出卡）。
            let cardAttached = false
            if (assistantId) {
                const card = error instanceof ApiError
                    ? buildErrorCard(error.code, error.message)
                    : buildErrorCard('', error instanceof Error ? error.message : translate('ai.notice.chatRequestFailed'))
                const target = this.messages.find((item) => item.id === assistantId)
                // 机器码随消息落镜像（即使该码不出卡，刷新后也还能区分失败类型）
                if (target) {
                    target.code = error instanceof ApiError ? error.code : null
                }
                if (target && card !== null) {
                    target.errorCard = card
                    cardAttached = true
                    // 关键错误已由错误卡承载，通知条不再重复同一件事。
                    clearNotice(this)
                }
            }
            if (!(error instanceof ApiError)) {
                if (cardAttached) {
                    return
                }
                logCaughtError(error, 'ai:chat-request')
                setNotice(this, 'ai.notice.chatRequestFailed')
                return
            }
            switch (error.code) {
                // 建连超时（POST 已发出但响应头未回）与首帧超时是两件事，必须分开告知。
                case SSE_TIMEOUT_CODES.connect: {
                    setNotice(this, 'ai.notice.connectTimeout')
                    break
                }
                case ErrorCode.SESSION_BUSY: {
                    // G5/G6：不再暴露 runId / "重挂"等实现概念 —— 用户看到的只有"这条没发出去"。
                    // 乐观气泡的回收在 send() 的 catch 里做（这里只管文案与现场标记）。
                    setNotice(this, 'ai.notice.sendFailed')
                    break
                }
                case ErrorCode.SUSPEND_POOL_SATURATED: {
                    const body = error.bodyAs<SuspendPoolSaturated>()
                    this.poolSaturated = body
                    if (body) {
                        setNotice(this, 'ai.notice.poolSaturatedWithSize', {size: body.poolSize})
                    } else {
                        setNotice(this, 'ai.notice.poolSaturated')
                    }
                    break
                }
                case ErrorCode.AI_UNAVAILABLE:
                    // 不再是"模板 + 后端原文"（en 下会中英叠加）；整句走本地词表并指向设置页。
                    setNotice(this, 'ai.notice.aiDisabled')
                    void this.probeHealth()
                    break
                case ErrorCode.AI_KEY_MISSING:
                    // 无 key ⇒ 专门错误卡（见 utils/error-card.ts），不打后端中文原文。
                    if (!cardAttached) {
                        setNotice(this, 'ai.notice.keyMissing')
                    }
                    void this.probeHealth()
                    break
                case ErrorCode.AI_KEY_UNREADABLE:
                    if (!cardAttached) {
                        setNotice(this, 'ai.notice.keyUnreadable')
                    }
                    void this.probeHealth()
                    break
                case ErrorCode.NO_MODEL_CONFIGURED:
                    // 默认目标缺模型/绑定模型失效：专门错误卡，不打后端中文原文。
                    if (!cardAttached) {
                        setNotice(this, 'ai.notice.noModelConfigured')
                    }
                    void this.probeHealth()
                    break
                case ErrorCode.AI_REDIS_UNAVAILABLE:
                    setNotice(this, 'ai.notice.redisUnavailable')
                    void this.probeHealth()
                    break
                // 批③ 新增的 /chat 稳定码（模型配置面）：前端按 code 查同一份词表，
                // 不回显后端 message（i18n 口径）。
                // 批 E · E1：模型选择已退场，不再刷新「可用模型清单」（清单的唯一消费者是选择器）。
                case 'MODEL_NOT_FOUND':
                case 'INVALID_PARAM':
                case 'PARAMS_LOCKED':
                case 'PROVIDER_GONE': {
                    if (!cardAttached) {
                        const key = aiConfigErrorKey(error.code)
                        setNotice(this, key ?? 'ai.settings.errors.UNKNOWN_ERROR')
                    }
                    break
                }
                default:
                    if (!cardAttached) {
                        setNotice(this, 'ai.notice.chatRequestFailed')
                    }
            }
        },

        /**
         * 静默接管一个既有轮：复用宿主消息，只续收差量，不清空后全量回放。
         *
         * <p>
         * 这条路只有刷新恢复一个调用方：用户看不到"重挂"这个概念，宿主是镜像里那条还没收尾的
         * 助手消息，首帧直接续写它。
         *
         * <p>
         * `runId` 参数做**类型防御**：UI 侧若把点击事件当参数传进来（形如 `[object PointerEvent]`），
         * 会把 reattach 打到 404 上，故非字符串一律忽略。
         *
         * DC-14 T6：带上该 runId 已收到的最大帧序号（`options.lastSeq` 优先），服务端只补发
         * `seq > lastSeq` 的增量；缺锚点的旧镜像保留现状并显式标记完整性未知。
         *
         * `options.awaitingInput`：调用方**已由 probe / 快照证明本轮仍 park**（SUSPENDED）时置真 ——
         * 连接按 park 语义建立：服务端的主动收流是正常收尾（不误报断流、不做无意义自动重连）。
         * 未证明时保持既有"接管 = 在跑"口径，绝不靠猜把 RUNNING 轮当成 park。
         */
        async reattachActive(
            runId?: string,
            options: { hostMessageId?: string; lastSeq?: string; awaitingInput?: boolean } = {}
        ): Promise<void> {
            const entrySessionEpoch = sessionEpoch
            const entryRoundEpoch = roundEpoch
            const explicit = typeof runId === 'string' && !isBlankText(runId) ? runId : null
            const targetRunId = explicit ?? this.activeRunId
            // 问题2：在首个 await 之前同步登记"正在接管的 run"—— 同一 tick 的 stop 才停得到它。
            if (targetRunId) {
                pendingAttachRunId = targetRunId
            }
            if (entrySessionEpoch !== sessionEpoch || entryRoundEpoch !== roundEpoch) {
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                return
            }
            const admission = this.admitSessionAccess()
            if (admission !== true && !(await admission)) {
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                return
            }
            if (entrySessionEpoch !== sessionEpoch || entryRoundEpoch !== roundEpoch) {
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                return
            }
            // Task 4 引导门：SSE 重挂带身份头与会话身份，没有后端发号的会话就不建连。
            if (this.sessionId === '') {
                const sessionId = await this.ensureSession()
                if (entrySessionEpoch !== sessionEpoch || entryRoundEpoch !== roundEpoch) {
                    if (pendingAttachRunId === targetRunId) {
                        pendingAttachRunId = null
                    }
                    return
                }
                if (sessionId === '') {
                    if (pendingAttachRunId === targetRunId) {
                        pendingAttachRunId = null
                    }
                    return
                }
            }
            if (!targetRunId) {
                return // 没有可接管的轮：静默（不写任何技术提示）
            }
            /**
             * 问题3/8：接管是"把既有轮接回来"的入口 —— 已停止的轮（内存停止态 / 墓碑）
             * 一律不接管：下面的 `stopped = false`、段重建与再锁输入都不得发生。
             */
            if (this.stopped || this.stoppedRunId === targetRunId
                || hasStoppedRun(this.sessionId, targetRunId, this.sessionIdentity)) {
                this.stoppedRunId = targetRunId
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                return
            }
            // M08（single-flight）：同一 runId 已有活动 SSE 时**并入**，不建第二条连接 ——
            // 也不递增 `roundEpoch`、不作废快照/表单队列：那会让在跑连接的登记与回调一起失效
            // （"接管"只是指回同一个轮，不是换轮次身份）。锚点统一为「已收最大序号」。
            if (this.canJoinRunStream(targetRunId)) {
                // 已有活动连接在写这一轮：接管并入现连接，不再有"待登记"的接管。
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                const joinedSeq = options.lastSeq ?? this.runSeq[targetRunId] ?? '0'
                this.runSeq = recordRunSeq(this.runSeq, targetRunId, joinedSeq)
                this.loading = true
                this.streamInterrupted = false
                const joinedHost = options.hostMessageId
                    ? this.messages.find((item) => item.id === options.hostMessageId)
                    : null
                if (joinedHost && !joinedHost.done) {
                    joinedHost.runId = targetRunId
                    joinedHost.streaming = true
                    reopenRecoveredStreamPart(joinedHost)
                }
                return
            }
            // M08-R2：驱动权按 runId 独占（连接存活 / 退避 / 重连都算同一个驱动），预算跨连接累计。
            // 拿不到 ⇒ 这一轮已在别处驱动或预算已用尽：**在动任何现场之前**退出（不换轮次身份、
            // 不作废队列、不新建气泡），否则被拒绝的入口会把在跑驱动的现场改坏。
            const driveToken = this.acquireRunStreamDrive(targetRunId)
            if (driveToken === null) {
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                return
            }
            // 接管 = 换轮次身份 —— 在途的旧轮前端工具结局丢弃
            roundEpoch += 1
            // 接管走实时帧重建，快照串行队列作废（防旧队列在重连后复读旧卡）
            this.restoredPendingQueue = []
            // 接管 = 换轮次身份 —— 同批表单队列一并作废（重建由实时帧/快照重新给出）
            this.clearQueuedForms()
            const previous = currentAbort
            const lastSeq = options.lastSeq ?? this.runSeq[targetRunId]
            if (lastSeq !== undefined) {
                this.runSeq = recordRunSeq(this.runSeq, targetRunId, lastSeq)
            }
            const host = options.hostMessageId
                ? this.messages.find((item) => item.id === options.hostMessageId)
                : findLast(
                    this.messages,
                    (item) => item.role === 'assistant' && !item.done
                        && (item.runId === undefined || item.runId === targetRunId)
                )
            const assistant = host ?? this.appendAssistantMessage('')
            // 重挂的宿主就是这一 run 的消息 —— 归属必须钉住（后续重挂/恢复按 message.runId 定位）
            assistant.runId = targetRunId
            assistant.messageId = assistantMessageId(targetRunId)
            // 接管 = 重新建立活连接：上一段断流事实作废（与 `stopped=false` 同处）
            delete assistant.interrupted
            delete assistant.interruptedReason
            assistant.streaming = true
            assistant.done = false
            reopenRecoveredStreamPart(assistant)
            this.loading = true
            this.streamInterrupted = false
            // 新连接 ≠ 被停止的那条连接 —— `stop()` 留下的 stopped 置位只该
            // 作用于被中止的那一轮，不能跨连接生效
            this.stopped = false
            clearNotice(this)
            const controller = new AbortController()
            currentAbort = controller
            this.activeStreamRunId = targetRunId
            // 接管连接默认不是挂起等待语义（续跑帧会经它送达）；调用方已由 probe/快照**证明**
            // 本轮仍 park（快照 SUSPENDED + 屏上确有待决卡）时才按 park 建连：服务端的收流属正常收尾，
            // 不误报断流，也不做无意义重连。
            this.activeStreamParked = typeof options.awaitingInput === 'boolean' && options.awaitingInput
            // 仅设 activeStreamParked 不够：`suspended` 才是"这一轮在等人"的对外语义（面板的等待
            // 提示、输入区、后续决策 POST 的 `parkedAtDecision` 都读它）。probe 已证明 park 时同步恢复；
            // 结局帧 / 决策帧 / 停止 / 终态会由既有路径收口，这里不新增任何计时或重试。
            if (typeof options.awaitingInput === 'boolean' && options.awaitingInput) {
                this.suspended = true
            }
            activeRoundHostId = assistant.id
            // 建连登记已完成 ⇒ "待登记接管"的临时证明使命结束（此后以 activeStreamRunId 为准）。
            if (pendingAttachRunId === targetRunId) {
                pendingAttachRunId = null
            }
            /**
             * R1/R6（issue#5）：本次接管是否仍是"当前轮"（以 AbortController 身份为准）。
             * M08：再加**建连时的轮次纪元** —— 停止/换轮之后，被中止的旧连接即使还在派发回调
             * （帧可能已经读到内存里），也一律失效，不得写段、写提示或写轮次状态。
             */
            const streamEpoch = roundEpoch
            const isCurrentRound = (): boolean => currentAbort === controller && roundEpoch === streamEpoch
            /** 探测确认 runId 不存在 ⇒ 已封口，onClose 不得再报"断流"。 */
            let unavailableNotified = false
            /** M08-R2：本次生命周期的收尾事实（判"是否消耗预算"只认它）。 */
            const closeTrace: { info: { terminal: boolean; suspended?: boolean } | null } = {info: null}
            /**
             * B1：本次收尾是否为"挂起导致的服务端收流"（正常收尾）—— finally 据此**保留**挂起态。
             *
             * <p>为什么不能无条件 `suspended = false`：刷新期间重放到 `suspended` / `confirm_request` 帧后
             * 服务端 park 收流，屏上卡还在等人、`suspended` 却被清掉 ⇒ 用户批准时 `parkedAtDecision`
             * 也已是 false，`reconnectSuspendedRun` 静默早退 ⇒ 决策后的续跑帧（如 `navigate_to` 请求帧
             * 与终帧）永远到不了。
             */
            let suspendedClose = false
            // 连点/重复接管先中止既有连接（与 resumeSnapshotStream#防双连接同款）。
            // **先换身份再中止**：旧连接的收尾据此判定"非本轮"，不会把断流/取消提示写脏新连接现场。
            // 挂着 pre-start 停止意向的旧连接保留（等被停轮 start 后补 cancel）。
            releaseSupersededTransport(previous)
            try {
                await aiApi.reattachRun(
                    targetRunId,
                    {
                        onPreparing: (probe) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            // 202 准备中 —— 可恢复，不是断流；不暴露 runId。
                            // 同一条落点排有界自动恢复 —— 这条连接若在准备中收掉，
                            // 没有恢复链的话宿主会永远停在"在流"，而面板并没有可点的重试按钮。
                            this.notePreparingState(probe.runId, probe.elapsedMs)
                        },
                        onUnavailable: () => {
                            if (!isCurrentRound()) {
                                return
                            }
                            unavailableNotified = true
                            this.clearPreparingRun()
                            this.sealLeftoverInFlight()
                        },
                        onFrame: (frame) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            this.handleFrame(frame, assistant.id, true)
                        },
                        onReconnect: () => {
                            if (isCurrentRound()) {
                                this.streamInterrupted = false
                            }
                        },
                        // 归档缺口只认**后端响应头**的明确标记（正常跳号/心跳一律不推断）。
                        onArchiveTrim: (signal) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            this.canNoteArchiveTrim(signal)
                        },
                        onClose: (info) => {
                            if (!isCurrentRound()) {
                                return
                            }
                            closeTrace.info = info
                            // 苞 B 项 3：用户主动停止不报断流（同 send 的守卫；接管/续收路径同样适用）
                            // 挂起即断导致的收流是正常收尾 —— 不报断流（决策后另有显式重连）。
                            if (info.suspended) {
                                suspendedClose = true
                                return
                            }
                            // 准备中是可恢复阶段，不按断流提示（准备中的自动恢复由 notePreparingState 排）
                            if (this.preparingRun) {
                                return
                            }
                            // 探测已确认 runId 不存在 ⇒ 封口已完成，不再叠一条"断流"。
                            if (unavailableNotified) {
                                return
                            }
                            if (info.terminal) {
                                this.sealAuthoritativeTerminal(targetRunId, info, assistant.id)
                                return
                            }
                            if (!this.stopped) {
                                this.streamInterrupted = true
                                this.lastRoundOutcome = 'interrupted'
                                // 断流 ≠ 仍在生成 —— 只提示不封口会让宿主一直
                                // `done=false + streaming=true`（光标永远在闪、界面说"还在跑"）。
                                // 表单/确认卡与待决段照旧保留（那仍是用户的动作面）。
                                this.sealInterruptedHost(assistant.id)
                            }
                        }
                    },
                    {signal: controller.signal, lastSeq, awaitingInput: typeof options.awaitingInput === 'boolean' && options.awaitingInput}
                )
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:7742')
                // 静默：接管失败的现场由当前画面承担（refresh 后仍可再试），不写技术文案
            } finally {
                if (pendingAttachRunId === targetRunId) {
                    pendingAttachRunId = null
                }
                if (isCurrentRound()) {
                    // R1 同型（issue#5）：被后一次接管/新轮取代的旧连接，其收尾不得复位新轮状态
                    // 准备中仍在等快照 ⇒ 保持"有在途轮"（输入区禁用），直到重试/终态。
                    this.loading = this.preparingRun !== null
                    // park 收流是正常收尾 —— 卡还在等人，挂起态由帧/投影决定，
                    // 这里不得清（清掉后决策 POST 的 `parkedAtDecision` / `reconnectSuspendedRun` 全失据）。
                    if (!suspendedClose) {
                        this.suspended = false
                    }
                    currentAbort = null
                    activeRoundHostId = null
                    this.activeStreamRunId = null
                    this.activeStreamParked = false
                }
                // M08-R2：驱动收尾 —— 连接结束不等于放弃这一轮（所有权与预算按 run 保留）。
                // 只有真断流才消耗预算：终态 / 挂起收尾 / 准备中 / 判死 / 用户停止都不消耗。
                const closeInfo = closeTrace.info
                this.settleRunStreamDrive(targetRunId, driveToken, closeInfo !== null
                    && !closeInfo.terminal
                    && !closeInfo.suspended
                    && !this.stopped
                    && !unavailableNotified
                    && this.preparingRun === null)
            }
        },

        // ── 确认门提交态与权威校正 ─────────────────────────────

        setGateReason(toolCallId: string, reason: string | null): void {
            for (const message of this.messages) {
                const part = findToolPart(message, toolCallId)
                if (!part) {
                    continue
                }
                this.upsertToolPart(message, {
                    toolCallId,
                    name: part.name,
                    kind2: part.kind2,
                    reason,
                    requiresAction: part.requiresAction
                }, false)
                deriveProjections(message)
            }
        },

        /** 撤某挂起条目的提交态（结局落定 / 失败回退）。 */
        clearGateSubmission(toolCallId: string): void {
            disarmGateSync(toolCallId)
            if (this.gateSubmissions[toolCallId] === undefined) {
                return
            }
            const next = {...this.gateSubmissions}
            delete next[toolCallId]
            this.gateSubmissions = next
        },

        /** 撤全部提交态（轮终态 / 会话重置；计时器随之中和）。 */
        clearGateSubmissions(): void {
            disarmAllGateSync()
            if (isEmpty(this.gateSubmissions)) {
                return
            }
            this.gateSubmissions = {}
        },

        /**
         * 停止时的提交态收口（问题5）：**已提交、结果在途**的确认门不得被伪记成未决/取消。
         *
         * <p>与 {@link clearGateSubmissions} 的分界：终态帧 / 会话重置 = 这一轮的一切都结束了，
         * 全清；主动停止 = 只停"还没提交的东西"—— 已点过批准/拒绝、后端仍在执行的那张，其结局
         * 帧仍可能到达，提交标记必须留着（面板据此保持「已提交」且不复活按钮）。
         * 已落终态的条目照常清掉（结局已定，提交态不再有意义）。
         */
        settleGateSubmissionsOnStop(): void {
            // 停止后不再发起权威校正请求（不新增任何动作），但已提交的事实保留。
            disarmAllGateSync()
            const next = {...this.gateSubmissions}
            for (const toolCallId of Object.keys(next)) {
                const part = this.messages
                    .map((message) => findToolPart(message, toolCallId))
                    .find((value) => value !== null) ?? null
                if (!part || isFrameDecidedPendingStatus(part.status)) {
                    delete next[toolCallId]
                }
            }
            this.gateSubmissions = next
        },

        /**
         * 409 幂等拒绝后的落点（口径③）：**不写任何乐观裁决或提交快照** ——
         * ① 保持未决段（段回 `pending` + `requiresAction`，门卡与双按钮仍在），
         * ② 提交态置 `syncing`（面板显示「已提交，同步中…」且按钮禁用），
         * ③ 等 SSE 结局帧落真实状态；调用方再按 `GATE_SYNC_GRACE_MS` 武装权威校正。
         */
        markGateSyncing(toolCallId: string, pending: Pick<PendingToolCall, 'name' | 'kind'>): void {
            const record = this.gateSubmissions[toolCallId]
            this.gateSubmissions = {
                ...this.gateSubmissions,
                [toolCallId]: {
                    decision: record?.decision,
                    submittedAt: record?.submittedAt ?? Date.now(),
                    syncing: true
                }
            }
            const host = this.messages.find((item) => item.parts.some(
                (part): boolean => part.kind === 'tool' && part.toolCallId === toolCallId
            ))
            if (!host) {
                return
            }
            const existing = findToolPart(host, toolCallId)
            this.upsertToolPart(host, {
                toolCallId,
                name: pending.name,
                kind2: pending.kind,
                status: 'pending',
                decision: undefined,
                decidedAt: undefined,
                ...(existing?.submittedValues === undefined ? {submittedValues: undefined} : {}),
                reason: null,
                requiresAction: true
            })
            deriveProjections(host)
        },

        /**
         * 409 后武装权威校正计时器（首次 `GATE_SYNC_GRACE_MS`，之后按指数退避，见
         * {@link GATE_SYNC_MAX_ATTEMPTS}）。
         *
         * @param attempt 已完成的校正轮次（0 = 首次宽限）
         */
        armGateSync(toolCallId: string, attempt = 0): void {
            disarmGateSync(toolCallId)
            gateSyncAttempts.set(toolCallId, attempt)
            gateSyncTimers.set(toolCallId, setTimeout(() => {
                gateSyncTimers.delete(toolCallId)
                void this.syncGateFromAuthority(toolCallId)
            }, GATE_SYNC_GRACE_MS * 2 ** attempt))
        },

        /**
         * 拉权威状态校正门卡（口径③的唯一校正口）。
         *
         * 数据源 = `GET /api/ai/runs/current`，落**真实裁决回执**（APPROVED→已批准 / EXECUTED→
         * 已批准（执行成功） / REJECTED→已拒绝 / TIMEOUT→已超时 / CANCELLED→已取消（S13：
         * 用户停止是一次决策，与 confirm_decision(decision=cancel) 帧同口径） /
         * BLOCKED→越界，不进审批只读卡 —— 门卡四态由此增为五态）。
         *
         * 条目仍未定（PENDING）、条目缺失、取数失败或轮次已不存在时 ⇒ **绝不伪造裁决**，
         * 但也不无限等待：走 {@link retryOrGiveUpGateSync} 有界重试，用尽即解锁（FE-17）。
         */
        async syncGateFromAuthority(toolCallId: string): Promise<void> {
            // 409 校正计时器可能落在身份切换/发号失败窗口 —— 空号一律早退，
            // 绝不给 `/runs/current?sessionId=` 发空 id 请求。
            const sid = await this.ensureSession()
            if (sid === '') {
                this.retryOrGiveUpGateSync(toolCallId)
                return
            }
            let current: AiRunCurrent
            try {
                current = await aiApi.runsCurrent(sid)
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:7940')
                // 取数不可用：不写任何推测性裁决（重试/解锁口径同"仍未定"）
                this.retryOrGiveUpGateSync(toolCallId)
                return
            }
            if (this.sessionId !== sid) {
                // 取数窗口内换了会话：旧快照不得写回（同 restoreSuspendedSnapshot 的身份对账）
                return
            }
            const entry = Array.isArray(current?.pendingEntries)
                ? current.pendingEntries.find((item) => item.toolCallId === toolCallId)
                : undefined
            if (entry && entry.entryStatus === 'PENDING') {
                if (entry.kind === 'FRONTEND' && entry.name === GENERATIVE_FORM_TOOL) {
                    this.reconcileUnconfirmedGenerativeForm(toolCallId)
                } else {
                    this.reconcileUnconfirmedPendingEntry(toolCallId)
                }
                return
            }
            const authority = entry as (AiRunCurrentEntry & {outcome?: unknown; executed?: unknown}) | undefined
            const receipt = entry ? gateReceiptOfStatus(entry.entryStatus, authority?.outcome, authority?.executed) : null
            if (receipt) {
                // M-a（fix2）：同一份 `pendingEntries` 一并交给校正口 —— 补下一张前必须先按它分流
                this.applyGateReceipt(
                    toolCallId,
                    {
                        ...receipt,
                        ...(typeof entry?.arguments === 'string' ? {args: entry.arguments} : {}),
                        ...(entry?.preflight ? {preflight: entry.preflight} : {})
                    },
                    Array.isArray(current?.pendingEntries) ? current.pendingEntries : undefined
                )
                return
            }
            this.retryOrGiveUpGateSync(toolCallId)
        },

        /**
         * 权威校正的收尾（FE-17）：仍有余量 ⇒ 退避再试；用尽 ⇒ **解锁提交态**并如实提示。
         *
         * <p>为什么解锁是安全的：409 DUPLICATE 表示该 toolCallId 已有决策，重试只会再吃一次
         * 幂等拒绝（不会把已批准的翻成拒绝）。锁死按钮则让用户连"再试一次/再确认"都做不到。
         */
        retryOrGiveUpGateSync(toolCallId: string): void {
            if (this.gateSubmissions[toolCallId] === undefined) {
                // 提交态已被别的路径收口（结局帧 / 会话重置 / 终态）：不再重试
                gateSyncAttempts.delete(toolCallId)
                return
            }
            const attempt = (gateSyncAttempts.get(toolCallId) ?? 0) + 1
            if (attempt < GATE_SYNC_MAX_ATTEMPTS) {
                this.armGateSync(toolCallId, attempt)
                return
            }
            this.clearGateSubmission(toolCallId)
            this.setGateReason(toolCallId, translate('ai.notice.decisionPending'))
        },

        /**
         * 本轮是否还有**别人**在等人（人围栏判据的唯一实现）。
         *
         * <p>为什么不能只数 `pendingConfirms`（CONFIRM 段）：一轮里同时有确认门 + 前端卡
         * （生成式表单 / 上传交接 / 表格预览）时，决掉确认门就把 `suspended` 置 false ——
         * ① 输入区在还有卡等人时被解锁；② 后续那张非 CONFIRM 卡提交后
         * `reconnectSuspendedRun` 因 `suspended=false` 早退、`revealNextRestoredPendingCard`
         * 同样早退 ⇒ 本轮再无连接、队列里的下一张永不出现，下一次发送撞 409。
         *
         * <p>判据只看"是否仍在等动作"（`requiresAction` + `status='pending'` + 人围栏两类 kind），
         * 不新建任何投影：BACKEND 条目后端直接执行、从不弹卡，自然不计入。
         *
         * <p><b>I-1（审查）：还必须计入"尚未建段"的恢复队列。</b>`restoreSuspendedSnapshot` 只把
         * 第一张建成段，其余进 `restoredPendingQueue` —— 在 `revealNextRestoredPendingCard` 之前
         * 它们没有段，只看段会漏判。于是当 `confirm_decision` 帧**先于** confirm POST 响应到达
         * （合法时序：帧与决策同锁发出）时，帧 handler 看到"没有别的段"就把 `suspended` 清掉，
         * POST 返回后 `reconnectSuspendedRun` / `revealNextRestoredPendingCard` 双双早退 ⇒
         * 不重连、第二张永不出现、输入区被解锁而后端这一轮仍 SUSPENDED。
         * 队列里只剩已决条目时不计入（`revealNext` 会跳过并清队，不会造成永久锁）。
         */
        hasOtherPendingCards(toolCallId: string): boolean {
            const hasPendingPart = this.messages.some((message) => message.parts.some(
                (part): boolean => part.kind === 'tool'
                    && part.toolCallId !== toolCallId
                    && (typeof part.requiresAction === 'boolean' && part.requiresAction)
                    && part.status === 'pending'
                    && (part.kind2 === 'CONFIRM' || part.kind2 === 'FRONTEND')
            ))
            if (hasPendingPart) {
                return true
            }
            // ② 计划已从快照恢复、但还没轮到建段的卡（串行呈现的队列）
            if (this.restoredPendingQueue.some((entry) => !this.hasDecidedPendingResidue(entry.toolCallId))) {
                return true
            }
            // ③ 同批排队、还没轮到的表单（"人在等"的第三类载体 —— 与段、恢复队列同判据）
            return this.queuedForms.some((entry) => !this.hasDecidedPendingResidue(entry.toolCallId))
        },

        /**
         * 挂起态收口的唯一判据：本次结局只清自己这张卡 —— 本轮还有**任何**待人卡
         * （确认门 / 前端卡）时保持 `suspended`。调用方必须**先**把目标卡落终态再调用
         * （终态段 `requiresAction=false`，自然不计入）。
         */
        clearSuspendedIfNoOtherConfirms(toolCallId: string): void {
            if (!this.hasOtherPendingCards(toolCallId)) {
                this.suspended = false
            }
        },

        /**
         * 把权威裁决落成段终态 + 回执元数据，并撤提交态。
         * 本地 pending/running/failed/unknown 都可被权威纠正；其它已终态段保持 first-wins。
         *
         * @param authorities 触发本次校正的**同一份** `runs/current.pendingEntries`（可选）——
         *   用于在补下一张之前先校正恢复队列（M-a，见 {@link reconcileRestoredQueueWithAuthority}）
         */
        applyGateReceipt(
            toolCallId: string,
            receipt: {
                decision?: 'approved' | 'rejected' | 'cancel';
                status: ToolRunStatus;
                accepted?: boolean;
                args?: string;
                preflight?: ToolPart['preflight']
            },
            authorities?: readonly AiRunCurrentEntry[]
        ): void {
            for (const message of this.messages) {
                const part = findToolPart(message, toolCallId)
                if (!part || part.kind !== 'tool') {
                    continue
                }
                const correctable = part.status === 'pending' || part.status === 'running'
                    || part.status === 'failed' || part.status === 'unknown'
                if (!correctable && !part.requiresAction) {
                    continue
                }
                const accepted = receipt.accepted ?? receipt.decision === 'approved'
                const args = receipt.args ?? part.args
                const preflight = receipt.preflight !== undefined ? receipt.preflight : part.preflight
                const snapshot = accepted
                    ? startLaunchSubmissionOf(part.name, part.submittedValues, args, preflight)
                    : null
                const rejectedOrCancelled = receipt.status === 'rejected' || receipt.status === 'cancelled'
                const clearDraft = receipt.args !== undefined || accepted
                    || receipt.status !== 'running' && receipt.status !== 'succeeded'
                this.upsertToolPart(message, {
                    toolCallId,
                    name: part.name,
                    kind2: part.kind2,
                    status: receipt.status,
                    // 权威快照里的入参可能是裁决后刷新的值：以快照为准并清本地未提交草稿，
                    // 但不得清空有效提交快照；仅当受理证据成立时恢复提交快照（含 failed/blocked/unknown）。
                    ...(receipt.args !== undefined ? {args: receipt.args} : {}),
                    ...(receipt.preflight !== undefined ? {preflight: receipt.preflight} : {}),
                    ...(snapshot !== null ? {submittedValues: snapshot} : {}),
                    ...(!accepted && rejectedOrCancelled ? {submittedValues: undefined} : {}),
                    decision: receipt.decision ?? part.decision,
                    // 权威快照不带决策时刻：只有本次真出了裁决才盖本地时刻（沿用旧口径），否则不动原值
                    ...(receipt.decision !== undefined && part.decidedAt === undefined ? {decidedAt: Date.now()} : {}),
                    reason: null,
                    requiresAction: false
                })
                const written = findToolPart(message, toolCallId)
                if (written && clearDraft) {
                    written.exportFilterDraft = undefined
                }
                if (rejectedOrCancelled) {
                    delete this.unsubmittedFormValues[toolCallId]
                    clearFormDraft(toolCallId)
                    clearFormRejection(toolCallId)
                }
                deriveProjections(message)
            }
            this.clearGateSubmission(toolCallId)
            // M-a（fix2）：先用**同一份**权威快照校正恢复队列（已非 PENDING 的条目按真实状态分流），
            // 再补卡 —— 否则会把权威已决的那张补成可点卡（点下去必 409，再落到锁死链）。
            if (authorities !== undefined) {
                this.reconcileRestoredQueueWithAuthority(authorities)
            }
            // I-1 收容：409 → 权威校正拿到真实裁决（`syncGateFromAuthority` 是唯一调用点）时，
            // 决策已经落地，与 confirm() 成功路径同口径把恢复队列里的下一张补上 ——
            // 否则 `suspended` 会因"队列里还有人"而保持为真，却没有任何卡可点（输入区锁死无入口）。
            // 这里不主动重连：本轮仍处于挂起语义，用户决策那一张时 `submitFrontendToolResult` 会续流；
            // 人等人期间本来就没有连接（park 非阻塞语义）。
            const runId = this.activeRunId
            if (runId) {
                this.advanceRestoredDecision(runId, toolCallId)
            }
            // 段已落终态后才计数：仅当无其它待决卡（含尚未建段的队列）时才撤挂起态
            this.clearSuspendedIfNoOtherConfirms(toolCallId)
        },

        /**
         * M-a（fix2）：用**同一份** `runs/current.pendingEntries` 校正恢复队列，避免 409 校正补出一张
         * 权威已决的卡（点下去必 409，再落到"锁死且无卡可点"）。
         *
         * <p>按权威条目的**真实状态**分流，不是简单丢弃：
         * <ul>
         * <li>`PENDING` / 快照未列该条目 / 无法识别的状态 ⇒ 原样保留（信息不足不猜，语义不变）；</li>
         * <li>`APPROVED`（已裁决、尚未执行）⇒ **仍要展现**，但按帧同口径落 `running` + `requiresAction=false`
         * —— 一张"已批准、执行中"的只读卡。`running` 在 `isFrameDecidedPendingStatus` 里**不是**已决，
         * 故不能当"已决"丢掉（丢掉等于把一条正在执行的条目从界面抹掉）；</li>
         * <li>真终态（`EXECUTED` / `REJECTED` / `TIMEOUT` / `BLOCKED` 经 `gateReceiptOfStatus`，
         * `FRONTEND_RESULT` / `FRONTEND_CANCELLED` / `CANCELLED` 等经 `frameStatusToPendingStatus`）
         * ⇒ 出队且**不重建**：该条目已收口，
         * 没有任何需要用户动作的面（重建只会得到一张点了必 409 的卡）。</li>
         * </ul>
         *
         * <p>本地已有段的条目一律不动：它归实时帧路径（`hasDecidedPendingResidue` / first-wins）管，
         * 这里只处置"尚未建段"的队列条目。
         */
        reconcileRestoredQueueWithAuthority(authorities: readonly AiRunCurrentEntry[]): void {
            if (this.restoredPendingQueue.length === 0 || authorities.length === 0) {
                return
            }
            const byId = new Map(authorities.map((entry) => [entry.toolCallId, entry] as const))
            const remaining: AiRunCurrentEntry[] = []
            for (const entry of this.restoredPendingQueue) {
                const materialized = this.messages.some((message) => message.parts.some(
                    (part): boolean => part.kind === 'tool' && part.toolCallId === entry.toolCallId
                ))
                if (materialized) {
                    remaining.push(entry)
                    continue
                }
                const authority = byId.get(entry.toolCallId)
                if (!authority || authority.entryStatus === 'PENDING') {
                    remaining.push(entry)
                    continue
                }
                const receipt = gateReceiptOfStatus(authority.entryStatus)
                const status = receipt?.status ?? frameStatusToPendingStatus(authority.entryStatus)
                if (!status) {
                    // 快照给了无法识别的状态：不猜（保留原语义，交给后到的帧/下次快照收敛）
                    remaining.push(entry)
                    continue
                }
                if (status === 'running') {
                    // APPROVED：已裁决、执行中 —— 展现，但只能是不等动作的只读卡
                    this.materializeRestoredDecidedCard(entry, {decision: receipt?.decision ?? 'approved', status})
                    continue
                }
                if (isFrameDecidedPendingStatus(status)) {
                    continue
                }
                remaining.push(entry)
            }
            this.restoredPendingQueue = remaining
        },

        /**
         * M-a（fix2）：把一条**权威已裁决、尚未执行**的恢复条目落成只读卡（`running`）。
         *
         * <p>宿主口径与 `rebuildPendingCard` 一致（有段用段宿主，否则末条助手消息，都没有才新建），
         * 但**不**武装表单 / 上传交接 / 预览 —— 那些单例只服务"等用户动作"的卡；这张卡不能点。
         */
        materializeRestoredDecidedCard(
            entry: AiRunCurrentEntry,
            receipt: { decision?: 'approved' | 'rejected' | 'cancel'; status: ToolRunStatus }
        ): void {
            let host = this.messages.find((item) => item.parts.some(
                (part): boolean => part.kind === 'tool' && part.toolCallId === entry.toolCallId
            )) ?? findLast(this.messages, (item) => item.role === 'assistant') ?? null
            if (!host) {
                host = this.appendAssistantMessage('')
            }
            // APPROVED 表示本轮仍在执行，宿主不能被恢复路径永久封成完成态。
            host.streaming = true
            host.done = false
            const snapshot = receipt.status === 'running' || receipt.status === 'succeeded'
                ? startLaunchSubmissionOf(entry.name, undefined, entry.arguments, entry.preflight)
                : null
            this.upsertToolPart(host, {
                toolCallId: entry.toolCallId,
                name: entry.name,
                kind2: entry.kind === 'CONFIRM' ? 'CONFIRM' : 'FRONTEND',
                status: receipt.status,
                ...(typeof entry.arguments === 'string' ? {args: entry.arguments} : {}),
                ...(entry.preflight ? {preflight: entry.preflight} : {}),
                ...(snapshot !== null ? {submittedValues: snapshot} : {}),
                ...(receipt.decision !== undefined ? {decision: receipt.decision} : {}),
                decidedAt: Date.now(),
                requiresAction: false
            })
            deriveProjections(host)
        },

        /**
         * HITL 确认/拒绝（双路径：approved=true 放行，false 拒绝并回填原因）。
         *
         * 审批身份（调研 §3.9 ③）：`toolCallId` 由按钮所在卡片传入 —— 多卡并存时按该 id 定位
         * 宿主消息与工具段，不得回落到全局单槽 `pendingToolCall`。省略 id 时保留旧单槽兜底
         * （既有调用方的兼容路径）。
         */
        async confirm(approved: boolean, reason?: string, toolCallId?: string,
                      input?: ExportJobInput | ImportPrepareCandidate | ReviewSubmission,
                      options?: ConfirmCallOptions): Promise<void> {
            if (this.isBusinessWriteBlocked) {
                return
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                // 过期后继续会话的操作统一拦截：不提交、不写决策，统一收口只读并提示。
                this.applySessionExpiry(this.sessionExpiryState)
                this.noteSessionExpiredOnce()
                return
            }
            const runId = this.activeRunId
            let host: ChatMessage | null = null
            let name: string
            let kind: PendingToolCall['kind']
            if (toolCallId !== undefined) {
                let part: ToolPart | null = null
                for (const message of this.messages) {
                    const found = findToolPart(message, toolCallId)
                    if (found) {
                        host = message
                        part = found
                        break
                    }
                }
                // 卡片身份校验：只接受仍待决的确认门段（终态段 / 前端工具卡不得经此提交）
                if (!runId || !part) {
                    return
                }
                if (part.kind2 !== 'CONFIRM' || part.status !== 'pending' || !part.requiresAction) {
                    return
                }
                name = part.name
                kind = 'CONFIRM'
            } else {
                const pending = this.pendingToolCall as PendingToolCall | null
                if (!pending || !runId) {
                    return
                }
                toolCallId = pending.toolCallId
                name = pending.name
                kind = pending.kind
                // 宿主 = 持该 toolCallId 工具段的消息（段由 confirm_request 帧建好；缺失时不新建）
                host = this.messages.find((item) => item.parts.some(
                    (part): boolean => part.kind === 'tool' && part.toolCallId === toolCallId
                )) ?? null
            }
            // 源头防重：**点击即入在途表**，同 toolCallId 最多提交一次。
            // 双按钮连点 / 程序化重入在此短路（面板另据 gateSubmissions 禁用按钮，纵深两道）。
            if (this.gateSubmissions[toolCallId]) {
                return
            }
            this.gateSubmissions = {
                ...this.gateSubmissions,
                [toolCallId]: {decision: approved ? 'approved' : 'rejected', submittedAt: Date.now(), syncing: false}
            }
            // 提交中：POST 前只写 gateSubmissions（原组件保持挂载并防重）；段状态/快照在受理后落。
            // M-d（fix2）：提交前的现场快照（帧可能先于 POST 响应抵达并清掉 suspended / 收口本轮）
            const parkedAtDecision = this.suspended
            const terminalSeqAtDecision = roundTerminalSeq
            // B2：提交在途期间的现场 —— 失败回退前要比一次，已取消/已换轮的卡不得被改回待决
            const roundAtDecision = captureRound(this.sessionId, runId)
            const identityAtDecision = this.sessionIdentity
            /**
             * HITL 的**成功/失败出口共用**现场判据 —— 轮次（会话 + 纪元 + run）与会话身份
             * 都必须原样。换身份 = 换会话：旧身份那张卡的 POST 回包一律作废（不重连、不补卡、
             * 不改挂起态、不写通知），否则旧轮的失败会盖住新身份的通知槽。
             */
            const isStillLive = (): boolean =>
                isStillSameRound(roundAtDecision, this.sessionId, runId)
                && isSameIdentity(identityAtDecision, this.sessionIdentity)
            const targetPart = host ? findToolPart(host, toolCallId) : null
            const exportInput = name === 'start_export' && input ? input as ExportJobInput : null
            const importSubmission = name === 'start_precheck' && approved ? parseImportPrepareCandidate(input) : null
            // 复核人只由宿主表单选择并作为 reviewSubmission 提交；模型工具参数不携带复核人。
            const reviewSubmission = name === 'start_review' && approved ? parseReviewSubmission(input) : null
            const reviewSync = name === 'start_review' && approved
                ? reviewTaskSyncOf(targetPart, toolCallId, this.sessionId, this.sessionIdentity)
                : null
            try {
                if (name === 'start_precheck' && approved && importSubmission === null) {
                    // 缺/坏提交候选不得静默省略后请求批准：按本地失败回退（与后端 400 同一失败面，可重试）。
                    const message = translate('ai.notice.decisionFailed')
                    throw new ApiError(message, 400, ErrorCode.BAD_REQUEST, {message})
                }
                if (name === 'start_review' && approved && reviewSubmission === null) {
                    // 复核批准只接受白名单 reviewerId；缺/坏候选不得请求批准，保持卡可重试。
                    const message = translate('ai.startReview.invalidReviewer')
                    throw new ApiError(message, 400, ErrorCode.BAD_REQUEST, {message})
                }
                await aiApi.confirm(
                    {
                        runId,
                        toolCallId,
                        approved,
                        reason: reason ?? null,
                        ...(exportInput ? {input: exportInput} : {}),
                        ...(importSubmission ? {importSubmission} : {}),
                        ...(reviewSubmission ? {reviewSubmission} : {})
                    },
                    // R7：身份头显式随请求发出（拦截器在微任务里跑，点击后立刻切身份时它读到的是新身份）。
                    {headers: identityHeaders(identityAtDecision)}
                )
                if (reviewSync !== null) {
                    // 200 accepted 只代表批准受理，start_review 仍可能在异步真实分配中：
                    // 暂存提交现场，等真实结果 tool_result outcome=ok（或历史权威结果）再 syncReview。
                    pendingReviewSyncs.set(pendingReviewSyncKey(reviewSync.sessionId, toolCallId), reviewSync)
                }
                if (!isStillLive()) {
                    return
                }
                // 请求被后端受理后才落提交值：回包缺失/409/确定未受理都不得留下"已提交"事实。
                if (approved && exportInput) {
                    this.writeSubmittedValues(toolCallId, {
                        taskId: exportInput.taskId,
                        items: exportInput.items,
                        revision: exportInput.revision,
                        fingerprint: exportInput.fingerprint
                    }, false)
                }
                if (host) {
                    const accepted = findToolPart(host, toolCallId)
                    if (accepted && (accepted.status === 'pending' || accepted.status === 'running')) {
                        this.upsertToolPart(host, {
                            toolCallId,
                            name,
                            kind2: kind,
                            status: approved ? 'running' : 'rejected',
                            decision: approved ? 'approved' : 'rejected',
                            decidedAt: accepted.decidedAt ?? Date.now(),
                            reason: null,
                            ...(approved ? {} : {submittedValues: undefined}),
                            requiresAction: false
                        })
                        const settled = findToolPart(host, toolCallId)
                        if (settled) {
                            settled.exportFilterDraft = undefined
                        }
                        deriveProjections(host)
                    }
                }
                if (!approved) {
                    delete this.unsubmittedFormValues[toolCallId]
                    clearFormDraft(toolCallId)
                }
                if (importSubmission) {
                    // 临时引用候选不是权威提交快照：仅从服务端受理后的 preflight.submission 恢复只读快照。
                    await this.refreshAcceptedImportSnapshot(toolCallId)
                }
                // 决策送达 ⇒ 带 lastSeq 重连收流（挂起期连接已被服务端收掉）。
                // 顺序先于 clearSuspendedIfNoOtherConfirms：后者在多卡批次里可能把 suspended 置 false，
                // 而重连的触发判据正是"这轮仍在挂起语义里"。帧先到时 `suspended` 已被清掉，
                // 由 `parkedAtDecision` + 轮次身份补回这条连接（终态/已停/已有连接一律不连）。
                await this.reconnectSuspendedRun(runId, toolCallId, parkedAtDecision, terminalSeqAtDecision)
                // 快照恢复的多卡批次串行呈现 —— 先补下一张，再按"是否还有待决卡"决定挂起收口
                this.advanceRestoredDecision(runId, toolCallId)
                // 多卡并存：本轮还有别的确认门待决时保持挂起态（只清自己这张）
                this.clearSuspendedIfNoOtherConfirms(toolCallId)
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:8294')
                // 换身份/换轮之后的旧卡回包 —— 整段作废（不写通知、不改新身份的挂起/门状态）。
                if (!isStillLive()) {
                    return
                }
                if (isConversationVersionUnsupportedError(error)) {
                    this.applyConversationVersionStopped()
                    this.clearGateSubmission(toolCallId)
                    return
                }
                const expiry = error instanceof ApiError
                    ? (error.code === ErrorCode.SESSION_EXPIRED ? 'expired'
                        : error.code === ErrorCode.SESSION_PURGED ? 'purged' : null)
                    : null
                if (expiry !== null) {
                    // 410：服务端已判定会话过期/销毁，决策不可能送达 —— 统一收口全部待决卡与运行态，
                    // 不回退成待决（否则再点仍是同一失败），也不自动重试。
                    this.applySessionExpiry(expiry)
                    this.noteSessionExpiredOnce()
                    this.clearGateSubmission(toolCallId)
                    if (host) {
                        this.upsertToolPart(host, {
                            toolCallId,
                            name,
                            kind2: kind,
                            status: 'expired',
                            decision: undefined,
                            decidedAt: undefined,
                            submittedValues: undefined,
                            // 过期卡不得展示上一次失败的原因/结果。
                            reason: null,
                            userTextCode: null,
                            result: null,
                            requiresAction: false
                        })
                        deriveProjections(host)
                    }
                    this.clearSuspendedIfNoOtherConfirms(toolCallId)
                    return
                }
                if (error instanceof ApiError && error.code === ErrorCode.TASK_CONTEXT_MISMATCH) {
                    this.applyContextMismatchSettled(toolCallId)
                    await this.reconnectSuspendedRun(runId, toolCallId, parkedAtDecision, terminalSeqAtDecision)
                    this.advanceRestoredDecision(runId, toolCallId)
                    this.clearSuspendedIfNoOtherConfirms(toolCallId)
                    return
                }
                if (error instanceof ApiError && error.code === ErrorCode.DUPLICATE_TOOL_CALL_ID) {
                    // 409 只说"这条已有决策"，**不说是哪一个** —— 旧口径一律硬写
                    // `approved`+`running`，于是"其实已被拒/已超时"也会被显示成「已批准」（诚实性缺陷）。
                    // 改为不写任何乐观裁决：撤乐观写 → 置「已提交，同步中…」瞬态 → 等 SSE 结局帧 →
                    // 3 秒未达则拉 runs/current 落真实裁决回执。
                    this.markGateSyncing(toolCallId, {name, kind})
                    this.armGateSync(toolCallId)
                    if (reviewSync !== null) {
                        this.syncReviewTaskAfterAccepted(reviewSync)
                    }
                    return
                }
                // 后端明确"条目已不存在/已过期" ⇒ 这不是可重试失败。
                // 旧口径把段改回 pending + 原样打印 message（含 runId/toolCallId，且再点还是同一句）。
                // 现在落只读终态（expired），通知只给人话 key，不携带任何内部 ID。
                const staleKey = error instanceof ApiError ? staleGateNoticeKey(error.code) : null
                if (staleKey !== null) {
                    this.clearGateSubmission(toolCallId)
                    if (host) {
                        this.upsertToolPart(host, {
                            toolCallId,
                            name,
                            kind2: kind,
                            status: 'expired',
                            decision: undefined,
                            decidedAt: undefined,
                            submittedValues: undefined,
                            reason: translate(staleKey),
                            requiresAction: false
                        })
                        deriveProjections(host)
                    }
                    // 这张卡不再等人 ⇒ 没有别的待决卡就把挂起态收口（输入区不被一张死卡锁住）
                    this.clearSuspendedIfNoOtherConfirms(toolCallId)
                    return
                }
                // 请求已发出但回包丢失（网络/超时）或服务端未知结局：不得立刻回退成可重复提交。
                // 与 409 同口径进入有界权威对账；仍未知时由决策提示给出唯一出口，不伪造裁决。
                if (error instanceof ApiError && isUnknownOutcomeError(error)) {
                    // 浏览器未收到响应：不写提交值/决策，原卡片内容只读且不显示状态标签；
                    // 权威对账仍为 PENDING 时恢复可编辑。
                    this.markGateSyncing(toolCallId, {name, kind})
                    this.markPendingUnknownReadonly(toolCallId)
                    this.armGateSync(toolCallId)
                    return
                }
                // 提交失败回退：段回到待决（requiresAction=true），派生出的挂起卡随之复现；
                // 决策元数据一并清回缺省（未形成有效决策，防回执卡误显）。撤在途表 ⇒ 允许重试。
                // B2 例外：这张卡已经**收口为取消**（stop() / 终态帧在提交在途期间落下）或本轮已被
                // 换掉时不得回退 —— 把取消卡改回待决 = 挂起卡复活、输入区再被一张死卡锁住。
                const livePart = host ? findToolPart(host, toolCallId) : null
                const mayRevive = livePart !== null
                    && livePart.status !== 'cancelled'
                    && isStillSameRound(roundAtDecision, this.sessionId, this.activeRunId)
                const failureReason = options?.propagateError === true
                    ? (safeErrorDetailOf(error) ?? translate('ai.notice.decisionFailed'))
                    : translate('ai.notice.decisionFailed')
                this.clearGateSubmission(toolCallId)
                if (host && mayRevive) {
                    this.upsertToolPart(host, {
                        toolCallId,
                        name,
                        kind2: kind,
                        status: 'pending',
                        decision: undefined,
                        decidedAt: undefined,
                        submittedValues: undefined,
                        requiresAction: true
                    })
                    deriveProjections(host)
                    this.setGateReason(toolCallId, failureReason)
                } else if (!host) {
                    setNotice(this, 'ai.notice.decisionFailed')
                }
                if (options?.propagateError === true) {
                    throw error
                }
            }
        },

        /**
         * 前端工具结果回灌（幂等：重复 → 409，未知 → 409）。
         * GF-B：cancelled=true 为取消路径（可选字段，与提交共用同一入口），
         * 用户放弃 / 渲染器不可用时回灌让挂起立刻落 FRONTEND_CANCELLED，不必等超时。
         *
         * 返回结构化结果（供生成式表单区分 400 FORM_RESULT_REJECTED「挂起仍在等待，可重试」
         * 与真失败）；通用执行器路径（runFrontendTool）忽略返回值，行为不变。
         *
         * `outcome` 为前端执行器的结局八态（`FrontendToolExecution.outcome`），仅执行器
         * 路径携带（取消路径由 `cancelled=true` 表达结局）；缺省不产该键，旧请求体形态不变。
         */
        async submitFrontendToolResult(
            toolCallId: string,
            result: string,
            source = 'http-post',
            cancelled = false,
            runId?: string,
            outcome?: ToolOutcome,
            code?: string,
            preserveResultOnCancel = false
        ): Promise<{
            ok: boolean
            duplicate?: boolean
            rejected?: string
            message?: string
            /** G-A：后端结构化错误（按 key 点亮字段） */
            issues?: FormValueIssue[]
            /** G-A：改对后可否重试（code 决定） */
            retryable?: boolean
            /** 结构化回灌体超限（FRONTEND_RESULT_TOO_LARGE）：表单回到可编辑态、保留输入 */
            tooLarge?: boolean
            /**
             * 回灌请求**已被后端受理**，但本地轮次现场已变（停止 / 换轮）：调用方据此保留
             * 「已提交」事实，而不是把它当成失败回退成可编辑态（问题1：停止后的异步回包）。
             */
            accepted?: boolean
            /**
             * 请求已发出但未取得可判定的回包（网络/超时/5xx）：结局未知，调用方不得据此回退成
             * 可重复提交，只能保持「已提交、结果待确认」并由后续刷新/结局帧收敛。
             */
            uncertain?: boolean
            /** 410 会话已过期/销毁：回灌未被受理，调用方不得回退成可重复提交。 */
            expired?: boolean
            /** 对话主版本停止：回灌未受理，调用方不得回退成可重复提交。 */
            versionStopped?: boolean
            /** 成功受理的回包体（选择卡据此只读同步后端已写入的权威任务）。 */
            ack?: FrontendToolResultAck
        }> {
            if (this.versionStopped) {
                return {ok: false, versionStopped: true}
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                this.applySessionExpiry(this.sessionExpiryState)
                this.noteSessionExpiredOnce()
                return {ok: false, expired: true}
            }
            // 表单回灌优先用表单创建时捕获的 runId，
            // 缺省才回退当前轮的 activeRunId（避免旧表单错配到新 run）
            const targetRunId = runId ?? this.activeRunId
            if (!targetRunId) {
                setNotice(this, 'ai.notice.missingRunId')
                return {ok: false, message: '缺少 runId'}
            }
            /**
             * 问题5/7：停止后**不再发起新的回灌**（停止是终态决定，后端已按取消收尾）。
             * 停止前已发出的提交不受影响（本函数已在执行中）；它们的真实结局由结果帧收敛。
             */
            if (this.stopped || this.stoppedRunId === targetRunId
                || hasStoppedRun(this.sessionId, targetRunId, this.sessionIdentity)) {
                return {ok: false}
            }
            // 自动工具-only 恢复不置 suspended，但快照与 parked 连接同样证明本轮在等这次回灌。
            const recoveryEntry = recoveryEntriesByRun.get(targetRunId)?.byToolCallId.get(toolCallId)
            const parkedAtDecision = this.suspended
                || (this.activeStreamRunId === targetRunId && this.activeStreamParked)
                || (recoveryEntry !== undefined && isAwaitingClientEntry(recoveryEntry))
            const terminalSeqAtDecision = roundTerminalSeq
            // 回灌的**成功/失败出口共用**现场判据 —— 轮次（会话 + 纪元 + run）与会话身份。
            // 换身份 = 换会话：旧身份那次回灌的回包一律作废（不重连、不补卡、不写通知）。
            const roundAtSubmit = captureRound(this.sessionId, targetRunId)
            const identityAtSubmit = this.sessionIdentity
            const isStillLive = (): boolean =>
                isStillSameRound(roundAtSubmit, this.sessionId, targetRunId)
                && isSameIdentity(identityAtSubmit, this.sessionIdentity)
                && !hasStoppedRun(this.sessionId, targetRunId, identityAtSubmit)
            try {
                const ack = await aiApi.frontendToolResult(
                    cancelled
                        ? {
                            runId: targetRunId,
                            toolCallId,
                            cancelled: true,
                            source,
                            ...(preserveResultOnCancel ? {result} : {})
                        }
                        // 仅执行器路径带 outcome（旧形态逐字保留，不产 undefined 键）
                        : {
                            runId: targetRunId,
                            toolCallId,
                            result,
                            source,
                            ...(outcome !== undefined ? {outcome} : {}),
                            // 批 A：机器码 additive（非法值在 `makeExecution` 已被闭集丢弃，这里不会产脏码）
                            ...(code !== undefined ? {code} : {})
                        },
                    // R7：身份头显式随请求发出（拦截器在微任务里跑，提交后立刻切身份时它读到的是新身份）。
                    {headers: identityHeaders(identityAtSubmit)}
                )
                if (!isStillLive()) {
                    // 请求本身已被后端受理；只是本地轮次已不在场（停止 / 换轮）⇒ 不做续跑/补卡，
                    // 但把"受理"这一事实交给调用方（表单据此保持已提交，不回退可编辑）。
                    return {ok: false, accepted: true}
                }
                // 回灌送达 ⇒ 带 lastSeq 重连收流（GF 提交/取消与即时前端工具共用）。
                // 不 await：重连要活到本轮终帧，await 会把"表单已提交"的本地收尾拖到整轮结束之后。
                // 帧先到时 `suspended` 已被清掉，由 `parkedAtDecision` + 轮次身份补回这条连接；
                // inline 执行（流还开着）与终态/已停一律不连。自动前端工具的 executor 回灌保留
                // 同快照恢复去重，避免重复恢复再次自动驱动/回灌同一待决条目。
                await this.reconnectSuspendedRun(targetRunId, toolCallId, parkedAtDecision, terminalSeqAtDecision,
                    source === 'frontend-executor')
                // GF / 上传 / 表格预览（放弃）等同族决策 — 快照批次里下一张接着出现
                this.advanceRestoredDecision(targetRunId, toolCallId)
                return {ok: true, ack}
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:8502')
                // 换身份/换轮之后的旧回灌包 —— 整段作废（不写通知、不改新身份的卡/挂起态）。
                if (!isStillLive()) {
                    return {ok: false}
                }
                if (isConversationVersionUnsupportedError(error)) {
                    this.applyConversationVersionStopped()
                    return {ok: false, versionStopped: true}
                }
                const expiry = error instanceof ApiError
                    ? (error.code === ErrorCode.SESSION_EXPIRED ? 'expired'
                        : error.code === ErrorCode.SESSION_PURGED ? 'purged' : null)
                    : null
                if (expiry !== null) {
                    // 410：会话已过期/销毁 —— 回灌不可能被受理；统一收口运行态与全部待决卡，
                    // 提示过期，由调用方保留输入、停止重试。
                    this.applySessionExpiry(expiry)
                    this.noteSessionExpiredOnce()
                    return {ok: false, expired: true}
                }
                if (error instanceof ApiError && error.code === ErrorCode.TASK_CONTEXT_MISMATCH) {
                    this.applyContextMismatchSettled(toolCallId)
                    await this.reconnectSuspendedRun(targetRunId, toolCallId, parkedAtDecision,
                        terminalSeqAtDecision)
                    this.advanceRestoredDecision(targetRunId, toolCallId)
                    this.clearSuspendedIfNoOtherConfirms(toolCallId)
                    return {ok: false, duplicate: true}
                }
                if (error instanceof ApiError && error.code === ErrorCode.DUPLICATE_TOOL_CALL_ID) {
                    // T2a-D#4：409 DUPLICATE 是中性终态（不报错）：按响应体携带的条目 status
                    // 收敛 pendingCall 投影（帧未到达/丢失时的就地收敛；响应体 status 与帧同口径）
                    const bodyStatus = error.bodyAs<{ status?: unknown }>()?.status
                    const mapped = frameStatusToPendingStatus(bodyStatus)
                    if (mapped) {
                        // 与 frontend_tool_result 帧同口径 —— 终态保留只限 generative_form，
                        // 通用 FRONTEND 工具就地收掉挂起投影
                        this.applyFrontendToolTerminal(toolCallId, mapped)
                    }
                    // 409 = 这张卡**已有裁决**，本页签不会再收到它的结局帧。若只收敛
                    // 这张卡：恢复队列里的下一张永不出现、`suspended` 也不按真实待决重算 ⇒ 输入区锁死且
                    // 屏上无可点卡（只能刷新）。与成功路径同口径补出下一张，再只按**真实待决**（段 + 队列）
                    // 决定挂起收口；**不重连**（本轮仍在挂起时由那张卡的决策续流，人等人期间没有连接）。
                    this.advanceRestoredDecision(targetRunId, toolCallId)
                    this.clearSuspendedIfNoOtherConfirms(toolCallId)
                    setNotice(this, cancelled ? 'ai.notice.toolTerminal' : 'ai.notice.toolAlreadySubmitted')
                    return {ok: false, duplicate: true}
                }
                if (error instanceof ApiError && error.code === ErrorCode.FRONTEND_RESULT_TOO_LARGE) {
                    // 结构化回灌体超限（本地预检漏网 / 旧客户端 / 上限下调）：与 FORM_RESULT_REJECTED 同形，
                    // 但语义是"缩短可重试"——挂起仍在等待，表单不得被吞成终态失败。
                    const body = error.bodyAs<{ message?: unknown; reasons?: unknown }>()
                    const reasons = body?.reasons
                    const detail = Array.isArray(reasons) && !isEmpty(reasons)
                        ? reasons.map((item) => String(item)).join('；')
                        : typeof body?.message === 'string' && body.message !== ''
                            ? body.message
                            : error.message
                    return {ok: false, rejected: detail, issues: [], retryable: true, tooLarge: true}
                }
                if (error instanceof ApiError && error.code === ErrorCode.FORM_RESULT_REJECTED) {
                    // 400 + status:"PENDING"：挂起仍在等待 —— 不置 notice 打断填写，由表单卡展示拒绝原因，
                    // 用户改值后用同一 toolCallId 重发，或改发取消
                    const body = error.bodyAs<{ reasons?: unknown; issues?: unknown; retryable?: unknown }>()
                    const reasons = body?.reasons
                    const detail = Array.isArray(reasons) && !isEmpty(reasons)
                        ? reasons.map((item) => String(item)).join('；')
                        : error.message
                    // G-A：结构化错误随拒绝体下发 —— 抽出 {key, code, message} 供表单按字段点亮
                    const issues: FormValueIssue[] = Array.isArray(body?.issues)
                        ? body.issues
                            .filter((item): item is Record<string, unknown> => isObjectLike(item))
                            .map((item) => ({
                                key: typeof item.key === 'string' ? item.key : '',
                                code: typeof item.code === 'string' ? item.code : 'FORM_RESULT_REJECTED',
                                message: typeof item.message === 'string' ? item.message : ''
                            }))
                        : []
                    return {
                        ok: false,
                        rejected: detail,
                        issues,
                        retryable: body?.retryable !== false,
                        // FORM_RESULT_REJECTED 内层 issue code = RESULT_TOO_LARGE 时与
                        // FRONTEND_RESULT_TOO_LARGE 同语义（体积超限 ⇒ 缩短可重试）
                        ...(issues.some((issue) => issue.code === 'RESULT_TOO_LARGE') ? {tooLarge: true} : {})
                    }
                }
                if (error instanceof ApiError) {
                    const fallback = translate('ai.notice.toolSubmitFailed')
                    if (this.activeForm?.toolCallId !== toolCallId || this.activeForm.status !== 'submitting') {
                        setNotice(this, 'ai.notice.toolSubmitFailed')
                    }
                    return {ok: false, message: fallback, uncertain: isUnknownOutcomeError(error)}
                }
                // 非后端错误（内部异常 / 网络桩）一律落本地化兜底 —— 原文不上屏、也不回给表单。
                const fallback = translate('ai.notice.toolSubmitFailed')
                if (this.activeForm?.toolCallId !== toolCallId || this.activeForm.status !== 'submitting') {
                    setNotice(this, 'ai.notice.toolSubmitFailed')
                }
                return {ok: false, message: fallback}
            }
        },

        /**
         * 该 toolCallId 是否已有**已决**的工具段
         * （终态判定看全部消息，含本次帧即将写入的那条）。调用方必须在写入新挂起语义**之前**用它判定
         * —— 已决 toolCallId 不得产生任何新挂起段（含 requiresAction 段 / suspended / activeForm）。
         *
         * 批2（权威翻转）：判据从 `pendingCall` 投影改读**段**（见下方实现注释）。
         */
        hasDecidedPendingResidue(toolCallId: string, runId?: string): boolean {
            // 已决事实按 run 隔离；历史占位不构成恢复卡的终态证据。
            return this.hasDecidedToolPart(toolCallId, undefined, true, runId)
        },

        /** 只读既有段的已决事实；runId 给出时不跨轮拦截同 id 的异常载荷。 */
        hasDecidedToolPart(
            toolCallId: string,
            hostMessageId?: string,
            ignoreAllPlaceholders = false,
            runId?: string
        ): boolean {
            return this.messages.some(
                (item) => (runId === undefined || item.runId === undefined || item.runId === runId)
                    && item.parts.some((part): boolean => {
                        if (part.kind !== 'tool' || part.toolCallId !== toolCallId
                            || !isFrameDecidedPendingStatus(part.status)) {
                            return false
                        }
                        if (!isHistoryPlaceholderStatus(part.toolCallId, part.status)) {
                            return true
                        }
                        // 历史占位只允许在**当前宿主**或**重建判定**里被忽略；别宿主的占位仍要防重复建段。
                        return !(ignoreAllPlaceholders || (hostMessageId !== undefined && item.id === hostMessageId))
                    })
            )
        },

        /**
         * GF-B：generative_form 帧到达 → 防御性解析 schema。
         * 合法：交给"单活动表单"闸门（{@link presentGenerativeForm}）—— 空位即激活（AiPanel 渲染
         * FormRenderer），已有活动表单则**按到达序排队**（AR-07）；**不武装任何本地时限**
         * （去超时裁决：表单一直可填，收口只认后端结局帧 / 用户取消）；
         * 非法 / 缺 runId（渲染器不可用的任何异常路径）：带 cancelled:true 回灌，挂起立刻收敛
         * （GFa §8.3），绝不让通用执行器回灌说明文本。
         */
        openGenerativeForm(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>
        ): void {
            // "已决 toolCallId 不挂起"的守卫由**调用方**在
            // 写段（requiresAction=true）**之前**前置执行（`hasDecidedPendingResidue`，见
            // frontend_tool_request case）—— 放在这里会太晚：段已落 requiresAction，
            // reattach 回放会先渲染一张瞬时"表单状态已丢失"卡，再等后续结局帧收敛。
            // 批2：挂起投影由段派生，args 取调用方已派生好的 pendingCall（同帧的 frontend_tool_request）
            const args = message.pendingCall?.args ?? parseToolArgs(frame.args)
            const spec = parseFormSchema(args?.form)
            const runId = frame.runId ?? this.activeRunId
            if (!spec || !runId) {
                // 原因写清**可执行的下一步** —— 模型据此重出一张可渲染、可填完的表
                const result = '表单 schema 不可渲染（形状不符白名单，或必填选择题在某个父值下没有任何可选项），'
                    + '已带 cancelled:true 回灌收敛（GFa §8.3）。请重新生成一张可填写的表单：'
                    + '必填的选择题必须给出可选项（选项级联要覆盖父值的每个取值）。'
                this.upsertToolPart(message, {
                    toolCallId: frame.toolCallId,
                    name: frame.name,
                    kind2: 'FRONTEND',
                    status: 'failed',
                    result,
                    requiresAction: false
                })
                deriveProjections(message)
                // **必须先提交、后收口** —— `submitFrontendToolResult` 成功路径的续流判据是
                // `parkedAtDecision = this.suspended`（提交那一刻的现场）。先清 suspended 会让它变 false，
                // `reconnectSuspendedRun` 直接早退 ⇒ 决策后的后续帧与下一张卡永远到不了（否则会
                // 变成"挂起收口但这一轮也死了"的）。成功 ⇒ 既有的"决策后带 lastSeq 重连"照常接管；
                // 失败（回灌没送达）才按"这张卡已不在等人"收口，避免输入区被一张不可点的卡锁死。
                void this.submitFrontendToolResult(frame.toolCallId, '', 'frontend-executor', true, runId ?? undefined)
                    .then((outcome) => {
                        if (!outcome.ok) {
                            this.clearSuspendedIfNoOtherConfirms(frame.toolCallId)
                        }
                    })
                return
            }
            this.presentGenerativeForm(frame.toolCallId, runId, spec)
        },

        /** 此刻是否有一张**活**的活动表单（在填 / 在提交 / 已拒绝待取消）—— "单活动表单"判据的唯一实现。 */
        hasLiveForm(): boolean {
            const form = this.activeForm
            return form !== null
                && (form.status === 'filling' || form.status === 'submitting' || form.status === 'rejected')
        },

        /**
         * 把一张已解析的表单交给"单活动表单"闸门 —— **空位激活，占位排队**（到达序）。
         *
         * <p>实时帧（{@link openGenerativeForm}）与刷新恢复（{@link rebuildPendingCard}）共用本入口，
         * 这是"实时与恢复同构"的落点：两条路径对"第二张怎么办"给出同一个答案。
         * 同一 toolCallId 重复到达是幂等的（不重灌草稿、不覆盖用户正在填的内容）。
         */
        presentGenerativeForm(toolCallId: string, runId: string, form: FormSpec): void {
            if (this.activeForm?.toolCallId === toolCallId
                || this.queuedForms.some((entry) => entry.toolCallId === toolCallId)) {
                return
            }
            if (this.hasLiveForm()) {
                this.queuedForms = [...this.queuedForms, {toolCallId, runId, form}]
                return
            }
            // GF 不武装本地时限计时器 —— 表单一直可填，收口只认后端结局帧
            // / 用户主动取消。
            const rejection = loadFormRejection(toolCallId)
            this.activeForm = {
                toolCallId,
                runId,
                form,
                // 业务拒绝的本地持久标记优先恢复为 rejected，刷新后不得重新出现提交入口。
                status: rejection === null ? 'filling' : 'rejected',
                error: rejection?.error ?? null,
                // G-B：刷新恢复 —— 同一 toolCallId 的浏览器镜像回填（草稿从不经服务器）
                values: loadFormDraft(toolCallId) ?? {},
                fieldErrors: rejection?.fieldErrors ?? []
            }
        },

        /**
         * 活动表单结算后按到达序补下一张（没有活动表单才补；已决条目跳过）。
         *
         * <p>为什么"已决就丢"：他端提交 / 后端超时 / 结局帧先到的那些表单已经不需要人填，补出来
         * 就是一张点不动的死卡 —— 出队清草稿才是正确的收口（取消出口不需要它）。
         */
        promoteNextForm(): void {
            if (this.hasLiveForm()) {
                return
            }
            const next = head(this.queuedForms)
            if (next && this.restoredPendingQueue.some((entry) => entry.toolCallId === next.toolCallId)) {
                return
            }
            while (this.queuedForms.length > 0) {
                const next = head(this.queuedForms) as QueuedGenerativeForm
                this.queuedForms = this.queuedForms.slice(1)
                if (this.hasDecidedPendingResidue(next.toolCallId)) {
                    clearFormDraft(next.toolCallId)
                    clearFormRejection(next.toolCallId)
                    frontendToolsInFlight.delete(next.toolCallId)
                    continue
                }
                this.presentGenerativeForm(next.toolCallId, next.runId, next.form)
                return
            }
        },

        /** 队列里的一张已在他处结算（结局帧 / 他端提交）⇒ 出队清草稿，不留死卡。 */
        discardQueuedForm(toolCallId: string): void {
            const hit = this.queuedForms.find((entry) => entry.toolCallId === toolCallId)
            if (!hit) {
                return
            }
            this.queuedForms = this.queuedForms.filter((entry) => entry !== hit)
            clearFormDraft(toolCallId)
            clearFormRejection(toolCallId)
            // 队列项已收敛/被移除 ⇒ 取消在途锁随之释放（未收敛的未知结局不走到这里）。
            frontendToolsInFlight.delete(toolCallId)
        },

        /** 整队收口（换轮 / 停止 / 换会话 / 快照权威覆盖）—— 队列与各自的草稿一起清。 */
        clearQueuedForms(): void {
            for (const entry of this.queuedForms) {
                clearFormDraft(entry.toolCallId)
                clearFormRejection(entry.toolCallId)
                frontendToolsInFlight.delete(entry.toolCallId)
            }
            this.queuedForms = []
        },

        /**
         * 一张表单被结局帧结算 —— 只收这一张（连同草稿），再把队列里的下一张补上。
         *
         * <p>与 {@link dropActiveForm} 的分界：那是"整轮 / 整会话到此为止"（队列一起清），
         * 这里是"这一张决了，还有人在等"（队列留着接续）。结局帧打给**排队中**的那张时
         * （他端提交 / 超时先到）走 {@link discardQueuedForm}，不惊动正在填的那张。
         */
        settleActiveForm(toolCallId: string): void {
            const form = this.activeForm
            if (!form || form.toolCallId !== toolCallId) {
                this.discardQueuedForm(toolCallId)
                return
            }
            clearFormDraft(toolCallId)
            clearFormRejection(toolCallId)
            delete this.unsubmittedFormValues[toolCallId]
            frontendToolsInFlight.delete(toolCallId)
            this.activeForm = null
            this.promoteNextForm()
        },

        /**
         * GF 优化批（G-B）：写草稿 —— **只写 sessionStorage 镜像**，不触发任何网络请求、
         * 不进模型上下文。提交 / 取消 / 终态由 {@link clearActiveFormDraft} 清理。
         *
         * <p>F-1：内存态每次都更新（提交、恢复、只读回填都读它），**落盘**走
         * {@link scheduleFormDraft} 的合并窗口（约 250ms 一次）—— 逐键完整 `JSON.stringify`
         * + 同步写 sessionStorage 会随长文本/大表单拖慢输入；最终值由提交 / 卸载 / pagehide
         * 出口 flush，草稿本身不截断。
         */
        updateFormDraft(values: Record<string, unknown>): void {
            const form = this.activeForm
            if (!form || form.status !== 'filling') {
                return
            }
            form.values = {...values}
            scheduleFormDraft(form.toolCallId, form.values)
        },

        /**
         * 收起当前表单：先清草稿镜像再置空（结局帧 / done / error / 换会话的统一出口）。
         *
         * <p>**停止生成不再走这里** —— 停止是"这一轮到此为止"，不是"用户放弃了
         * 这张表"，未提交草稿要留给同一 toolCallId 的恢复重建（见 {@link suspendActiveFormDrafts}）。
         *
         * <p>同批排队的那几张也一起收（连同各自草稿）—— 这是"整轮/整会话到此为止"的出口，
         * 队列不能带着旧卡活到下一轮。只收**一张**的路径见 {@link settleActiveForm}。
         */
        dropActiveForm(): void {
            const form = this.activeForm
            if (form) {
                clearFormDraft(form.toolCallId)
                clearFormRejection(form.toolCallId)
                frontendToolsInFlight.delete(form.toolCallId)
            }
            this.activeForm = null
            this.clearQueuedForms()
        },

        /**
         * **停止生成**时只收起表单卡，**保留未提交草稿**。
         *
         * <p>为什么与 {@link dropActiveForm} 分开：停止是"这一轮到此为止"，不是"用户放弃了这张表"。
         * 用户已经填进去的值仍在这台机器上（`cm.ai.form.draft.<toolCallId>`，既有 sessionStorage 键，
         * 不新增存储规格）—— 停止后若同一张表单被快照恢复重建成同一 toolCallId，`presentGenerativeForm`
         * 会把草稿回填进控件；清掉就等于让一次停止把用户手填的内容一起删了。
         *
         * <p>只有**明确放弃**才清草稿：取消表单（{@link cancelGenerativeForm} / {@link cancelQueuedForm}）、
         * 提交成功（{@link settleActiveForm}）、轮终态（{@link cleanupTerminalInteractionState} → dropActiveForm）、
         * 换会话（孤儿键由 {@link pruneOrphanFormDrafts} 清）。
         */
        suspendActiveFormDrafts(): void {
            // 仅供会话过期保留草稿出口；停止/取消走 discardActiveFormDrafts 清理未提交值。
            const form = this.activeForm
            if (form) {
                this.unsubmittedFormValues[form.toolCallId] = {...form.values}
                flushFormDraft(form.toolCallId)
                frontendToolsInFlight.delete(form.toolCallId)
            }
            for (const entry of this.queuedForms) {
                const draft = loadFormDraft(entry.toolCallId)
                if (draft !== null && !isEmpty(draft)) {
                    this.unsubmittedFormValues[entry.toolCallId] = draft
                }
                flushFormDraft(entry.toolCallId)
                frontendToolsInFlight.delete(entry.toolCallId)
            }
            this.activeForm = null
            this.queuedForms = []
        },

        /** 停止/取消路径：丢弃活动与排队表单的未提交值，不写展示副本、不保留草稿。 */
        discardActiveFormDrafts(): void {
            const form = this.activeForm
            if (form) {
                clearFormDraft(form.toolCallId)
                clearFormRejection(form.toolCallId)
                delete this.unsubmittedFormValues[form.toolCallId]
                frontendToolsInFlight.delete(form.toolCallId)
            }
            for (const entry of this.queuedForms) {
                clearFormDraft(entry.toolCallId)
                clearFormRejection(entry.toolCallId)
                delete this.unsubmittedFormValues[entry.toolCallId]
                frontendToolsInFlight.delete(entry.toolCallId)
            }
            this.activeForm = null
            this.queuedForms = []
        },

        /**
         * 清**孤儿**草稿键 —— 前缀扫描 + 在场白名单，绝不整份 clear。
         *
         * <p>"在场" = 活动表单 / 排队表单 / 仍 `requiresAction` 的工具段（确认门、前端卡、待填表单）。
         * 终态卡与上一会话留下的 `cm.ai.form.draft.<toolCallId>` 都不在场 ⇒ 删除。换会话时
         * `adoptFreshSession` 先收口活动/排队表单，故白名单为空、全部清掉；接手让渡会话后由
         * `takeOverSession` 在历史载入后调用，保留新会话仍在场的那几张。history/快照尚不可用时
         * 不判定孤儿，待权威恢复成功后再按真实在场集合清理。
         */
        pruneOrphanFormDrafts(): void {
            if (this.historyError !== null || this.recoveryGap?.reason === 'history-unavailable'
                || this.recoveryGap?.reason === 'snapshot-unavailable') {
                return
            }
            const present = new Set<string>()
            if (this.activeForm) {
                present.add(this.activeForm.toolCallId)
            }
            for (const entry of this.queuedForms) {
                present.add(entry.toolCallId)
            }
            for (const message of this.messages) {
                for (const part of message.parts) {
                    if (part.kind === 'tool' && part.requiresAction) {
                        present.add(part.toolCallId)
                    }
                }
            }
            const keep = new Set(present)
            for (const toolCallId of present) {
                keep.add(`${toolCallId}${FORM_REJECTION_SUFFIX}`)
            }
            pruneFormDrafts(keep)
        },

        /**
         * 轮终态的"人围栏单例"收口（FE-25）：`done` / `error` 帧到达时调用一次。
         *
         * <p>收什么：活动表单（默认连同草稿；history 可重试时 flush 后保留）、上传交接单例、
         * 快照恢复的串行队列、界面播报（`uiAnnouncement`）。为什么要一起收：这些单例一旦残留，就等于
         * "已结束的一轮仍能被界面推动"——上传交接会把 `frontend_tool_result` 打到收口的 run 上、
         * 队列会在换轮前把旧卡补进新现场；播报是**一次性的**
         * aria-live 文案，轮已结束还留着，读屏会把它当成这一轮的新事实念出来。
         * 段侧的 `requiresAction` 由 `expireResidueToolParts` 同口径收掉，故这里只清单例、不碰段。
         */
        cleanupTerminalInteractionState(preserveFormDrafts = false): void {
            if (preserveFormDrafts) {
                this.suspendActiveFormDrafts()
            } else {
                this.dropActiveForm()
            }
            this.activeUploadHandoff = null
            this.restoredPendingQueue = []
            this.lastUiEventResult = null
            // 界面播报按轮收口（模块侧与 state 侧同清，否则下一轮 `syncUiRuntimeState`
            // 又能把上一轮的播报读回来）
            clearUiAnnouncement()
            this.uiAnnouncement = null
        },

        // ── 上传交接（保留的通用扩展点；当前无后端工具生产者） ──────────────────────

        /**
         * `ui_request_upload` 帧到达 → 建交接卡。
         *
         * <p>该工具已退出 `@Tool` / `ALL` / YAML 与前端描述注册，当前模型不可见；本链路保留，
         * 供未来重新登记同族「等人」工具时复用。
         *
         * 与 `openGenerativeForm` 同族：**先校验再挂起**，任何异常路径都**带结局回灌收敛**
         * （绝不让挂起悬空）。三态分流：
         * - 只读页 / 无上传入口 ⇒ 直接回灌失败（不建卡）；
         * - 浏览器无 `showOpenFilePicker` ⇒ `unsupported`（仅主按钮禁用，保留高亮入口）；
         * - 其余 ⇒ `waiting`（等用户手势，失败后可重试）。
         */
        async openUploadHandoff(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>
        ): Promise<void> {
            if (this.versionStopped) {
                return
            }
            const toolCallId = frame.toolCallId
            const runId = frame.runId ?? this.activeRunId ?? null
            const fail = async (result: string): Promise<void> => {
                this.upsertToolPart(message, {
                    toolCallId,
                    name: frame.name,
                    kind2: 'FRONTEND',
                    status: 'failed',
                    result,
                    requiresAction: false
                }, false)
                deriveProjections(message)
                // 先提交后收口 —— 成功靠既有 reconnectSuspendedRun 续流，失败才收口这张卡的挂起语义。
                const outcome = await this.submitFrontendToolResult(
                    toolCallId, result, 'frontend-executor', false, runId ?? undefined, 'failed'
                )
                if (!outcome.ok) {
                    this.clearSuspendedIfNoOtherConfirms(toolCallId)
                }
            }

            const validated = validateUploadArgs(parseToolArgs(frame.args))
            if (!validated.ok) {
                await fail(validated.outcome.result)
                return
            }
            // 显式 ref 只要求“能反查到已注册区域内的元素”；缺省（取区域声明的 uploadEntry）照旧回落。
            // 通用界面快照删除后不存在“先快照再上传”的调用序，落点判据只看区域是否仍注册。
            const target = resolveUploadRegion(validated.value.ref)
            if (!target) {
                await fail(UPLOAD_NO_REGION_TEXT())
                return
            }
            const regionReadOnly = target.region.readOnly?.()
            if (typeof regionReadOnly === 'boolean' && regionReadOnly) {
                await fail(UPLOAD_READONLY_TEXT())
                return
            }
            // 高亮入口（把用户送到上传按钮；视觉零变化，只加描边 + 徽标 + 播报）
            highlightUploadEntry(target.entry)
            const pickerOk = canUseFilePicker()
            this.activeUploadHandoff = {
                toolCallId,
                runId,
                ref: target.entry,
                accept: validated.value.accept,
                status: pickerOk ? 'waiting' : 'unsupported',
                reason: pickerOk ? null : translate('ai.notice.uploadPickerUnsupported'),
                filename: null
            }
            this.uiAnnouncement = peekUiAnnouncement()
            this.upsertToolPart(message, {
                toolCallId,
                name: frame.name,
                kind2: 'FRONTEND',
                status: 'pending',
                args: frame.args,
                requiresAction: true
            }, false)
            deriveProjections(message)
        },

        /**
         * 用户点交接卡的「选择文件」。
         *
         * **手势约束（规范级，不得重构掉）**：本方法**首个 `await` 之前**必须同步调用
         * `requestFilePicker` —— 浏览器只在用户手势的同一调用栈里给出 transient activation，
         * 首个 `await` 之后再叫会被拒（`NotAllowedError`）。区域存活判定是同步读写，故可放在它之前。
         *
         * <p>
         * **可操作性判据与卡面同源** = `uploadHandoffAvailability()`（不是建卡那一刻的
         * `handoff.status`）。`missing`（区域已不在当前页 / 只读页）⇒ 不打开文件对话框，
         * 直接以 `failed` + 人话原因收口。若在 `region === null` 时跳过 `receiveFile` 却仍以
         * `succeeded` 回灌「已交给导入向导」，就是谎报上传成功。
         */
        async chooseUploadFile(): Promise<void> {
            if (this.isBusinessWriteBlocked) {
                return
            }
            const handoff = this.activeUploadHandoff
            if (!handoff || handoff.status === 'uploading') {
                return
            }
            // 问题7：入队即捕获本轮现场 —— picker / 页面交接都是 await，回来后必须仍是同一轮。
            const roundAtPick = captureRound(this.sessionId, handoff.runId)
            const isStillOwnHandoff = (): boolean => !this.stopped
                && this.activeUploadHandoff?.toolCallId === handoff.toolCallId
                && isStillSameRound(roundAtPick, this.sessionId, this.activeRunId ?? null)
            if (this.uploadHandoffAvailability() === 'missing') {
                // 不打开文件对话框：区域都没了，选了也无处可交 —— 直接如实收口（不谎报、不留死卡）。
                // A09：ref 缺省时同样按区域实况回落（缺 ref ≠ 没有落点，区域可能刚刚才注册）。
                const target = resolveUploadRegion(handoff.ref)
                const readOnlyValue = target?.region.readOnly?.()
                const readOnly = typeof readOnlyValue === 'boolean' && readOnlyValue
                await this.finishUploadHandoff(handoff, 'failed', readOnly ? UPLOAD_READONLY_TEXT() : UPLOAD_NO_REGION_TEXT(), false)
                return
            }
            const picked = requestFilePicker(handoff.accept)
            if (!picked) {
                this.activeUploadHandoff = {
                    ...handoff,
                    status: 'unsupported',
                    reason: translate('ai.notice.uploadPickerUnsupported')
                }
                this.uiAnnouncement = peekUiAnnouncement()
                return
            }
            const pickingHandoff: ActiveUploadHandoff = {
                ...handoff,
                status: 'uploading',
                reason: null,
                filename: null
            }
            this.activeUploadHandoff = pickingHandoff
            let files: File[]
            try {
                files = await picked
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:9149')
                // 停止/换轮后不再改旧卡（单例已被收口，写了就是复活一张死卡）。
                if (!isStillOwnHandoff()) {
                    return
                }
                const aborted = error instanceof Error && (error.name === 'AbortError' || /abort/i.test(error.message))
                this.activeUploadHandoff = {
                    ...pickingHandoff,
                    status: 'waiting',
                    reason: aborted ? null : translate('ai.notice.uploadPickerFailed')
                }
                this.uiAnnouncement = peekUiAnnouncement()
                return
            }
            if (!isStillOwnHandoff()) {
                return // 选择窗口内已停止：不再接收文件/写交接卡
            }
            const file = head(files)
            if (!file) {
                this.activeUploadHandoff = {
                    ...pickingHandoff,
                    status: 'waiting',
                    reason: translate('ai.notice.uploadNoFile')
                }
                return
            }
            const name = uploadFileNameOf(file)
            const receivingHandoff: ActiveUploadHandoff = {...pickingHandoff, filename: name}
            this.activeUploadHandoff = receivingHandoff
            // 选文件期间区域可能消失（用户切页 / 页面卸载）—— 同一条判据，不得谎报成功。
            // A09：ref 缺省的交接同样要按区域声明的 uploadEntry 回落 —— 否则卡面刚转 waiting，
            // 用户点下去却在这里被判成"没有入口"（同一缺陷的第二道否决）。
            const region = resolveUploadRegion(receivingHandoff.ref)?.region ?? null
            if (region === null || typeof region.root.isConnected !== 'boolean' || !region.root.isConnected) {
                await this.finishUploadHandoff(receivingHandoff, 'failed', UPLOAD_NO_REGION_TEXT(), false)
                return
            }
            let summary = ''
            if (region.receiveFile) {
                try {
                    summary = await region.receiveFile(file)
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:9189')
                    if (!isStillOwnHandoff()) {
                        return // 交接窗口内已停止：失败也不往旧卡上写
                    }
                    this.activeUploadHandoff = {
                        ...receivingHandoff,
                        status: 'waiting',
                        reason: translate('ai.notice.uploadReceiveFailed')
                    }
                    return
                }
            }
            if (!isStillOwnHandoff()) {
                // 停止发生在文件交接期间：副作用已经发生（不回滚），但不再回灌/标成功到已停止的轮。
                return
            }
            const tail = summary ? `；${summary}` : ''
            await this.finishUploadHandoff(
                receivingHandoff,
                'succeeded',
                `用户已选择文件「${name}」并交给导入向导${tail}`,
                false
            )
        },

        /**
         * 用户点「放弃」：`cancelled=true` 走既有 `FRONTEND_CANCELLED`，卡落终态。
         *
         * @param toolCallId 卡面所属的 toolCallId（卡面显式传入）。多张交接卡同屏时单例只记一张，
         *   不带身份会"点了这张、断的是那张"（PK-12）；身份不匹配 ⇒ 空操作，绝不误杀另一张。
         */
        async cancelUploadHandoff(toolCallId?: string): Promise<void> {
            if (this.isBusinessWriteBlocked) {
                return
            }
            const handoff = this.activeUploadHandoff
            if (!handoff) {
                return
            }
            if (toolCallId !== undefined && toolCallId !== '' && toolCallId !== handoff.toolCallId) {
                return
            }
            await this.finishUploadHandoff(handoff, 'cancelled', '用户已放弃本次上传交接，未上传任何文件。', true)
        },

        /**
         * 用户嫌麻烦，直接点了页面上的上传按钮：页面成功后调本方法，活动交接**立即**以 ok 收口
         * （否则 AI 会一直等）。无活动交接时是空操作（不误杀别的轮）。
         */
        async notifyAiUploadDone(summary: string): Promise<void> {
            const handoff = this.activeUploadHandoff
            if (!handoff) {
                return
            }
            await this.finishUploadHandoff(handoff, 'succeeded', `用户已通过页面入口完成上传：${summary}`, false)
        },

        /**
         * 刷新恢复的判据（**只看区域**）：交接不依赖浏览器里算出的中间态，
         * 区域仍注册 ⇒ 可继续；区域已不在该页 ⇒ `missing`（主按钮禁用、只能放弃）。
         * 浏览器 picker 能力在点击时再判（`open` 时的 `unsupported` 是"当时"的分流）。
         *
         * <p>
         * **A09**：`ref` 只表示"模型显式指定了入口"，缺省时落点由区域声明的 `uploadEntry`
         * 决定（`resolveUploadRegion(null)` 回落）。刷新重建那一刻路由页是懒加载的、区域可能
         * 还没注册 ⇒ 重建出的 `ref` 落 `null` 且不会回填；这里若按 `!handoff.ref` 一票判死，
         * 区域随后注册了卡也永远停在 `missing`（按钮永不启用）。故缺 `ref` 不得否决 ——
         * 判据一律交给"区域现在在不在"：区域不在仍取不到目标 ⇒ 依然 `missing`（没有放宽）。
         */
        uploadHandoffAvailability(): 'waiting' | 'missing' | 'unsupported' | null {
            const handoff = this.activeUploadHandoff
            if (!handoff) {
                return null
            }
            if (handoff.status === 'unsupported') {
                return 'unsupported'
            }
            const target = resolveUploadRegion(handoff.ref)
            if (!target || typeof target.region.root.isConnected !== 'boolean' || !target.region.root.isConnected) {
                return 'missing'
            }
            const readOnly = target.region.readOnly?.()
            return (typeof readOnly === 'boolean' && readOnly) ? 'missing' : 'waiting'
        },

        /** 恢复路：后端快照里的 PENDING 交接条目重建卡（不依赖本地 plan，与表格预览的"失效卡"不同）。 */
        async rebuildUploadHandoffFromFrame(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>
        ): Promise<void> {
            const validated = validateUploadArgs(parseToolArgs(frame.args))
            if (!validated.ok) {
                return
            }
            const target = resolveUploadRegion(validated.value.ref)
            const status: ActiveUploadHandoff['status'] = target && (typeof target.region.root.isConnected === 'boolean' && target.region.root.isConnected)
                ? 'waiting'
                : 'missing'
            this.activeUploadHandoff = {
                toolCallId: frame.toolCallId,
                runId: frame.runId ?? this.activeRunId ?? null,
                ref: target?.entry ?? validated.value.ref ?? null,
                accept: validated.value.accept,
                status,
                reason: status === 'missing' ? translate('ai.notice.uploadNoRegion') : null,
                filename: null
            }
            this.uiAnnouncement = peekUiAnnouncement()
            this.upsertToolPart(message, {
                toolCallId: frame.toolCallId,
                name: frame.name,
                kind2: 'FRONTEND',
                status: 'pending',
                args: frame.args,
                requiresAction: true
            }, false)
            deriveProjections(message)
        },

        /** 交接的统一收口：先写段终态（含所有持该 toolCallId 的宿主），再回灌。 */
        async finishUploadHandoff(
            handoff: ActiveUploadHandoff,
            status: ToolRunStatus,
            result: string,
            cancelled: boolean
        ): Promise<void> {
            /**
             * 问题7/5：停止后到达的交接收口不得把已取消的段翻成成功，也不得回灌到已停止的轮。
             * 停止前**已经真实完成**的副作用留在页面上（不回滚），但不再写"成功"到已停轮。
             */
            if (this.stopped || (handoff.runId !== null && this.stoppedRunId === handoff.runId)) {
                return
            }
            // B2：只摘**自己这张卡** —— 迟到的收口（旧卡的 picker 慢一步返回 / 旧卡回灌超时）
            // 不得把单例里已经换成新卡的那张一起摘掉（新卡还在等人选文件，摘掉就再也点不动）。
            if (this.activeUploadHandoff?.toolCallId === handoff.toolCallId) {
                this.activeUploadHandoff = null
            }
            for (const item of this.messages) {
                if (!findToolPart(item, handoff.toolCallId)) {
                    continue
                }
                this.upsertToolPart(item, {
                    toolCallId: handoff.toolCallId,
                    name: 'ui_request_upload',
                    kind2: 'FRONTEND',
                    status,
                    result,
                    requiresAction: false
                }, false)
                deriveProjections(item)
            }
            const outcome: ToolOutcome | undefined = cancelled ? undefined : status === 'succeeded' ? 'ok' : 'failed'
            await this.submitFrontendToolResult(
                handoff.toolCallId,
                result,
                'frontend-executor',
                cancelled,
                handoff.runId ?? undefined,
                outcome
            )
        },

        /** 把原语运行时的一次性播报同步进 store（面板渲染用）。 */
        syncUiRuntimeState(): void {
            this.uiAnnouncement = peekUiAnnouncement()
        },

        /** 面板 aria-live 区播报完毕（消费后清空，避免重复念）。 */
        acknowledgeUiAnnouncement(): void {
            clearUiAnnouncement()
            this.uiAnnouncement = null
        },

        /** 换轮/换页收口：清高亮、播报与上传交接。 */
        resetUiSurfaces(): void {
            clearUiHighlights()
            clearUiAnnouncement()
            this.uiAnnouncement = null
            this.activeUploadHandoff = null
        },

        /**
         * RC-2：GF 提交值写回工具段（**按 toolCallId 直接定位，不依赖 `activeForm` 身份**）。
         *
         * 为什么要独立于 activeForm：结局帧（`frontend_tool_result`）可能先于
         * `POST /frontend-tool-result` 的应答到达，`handleFrame` 会把 `activeForm` 置 null
         * （`:2764`）——旧写法把写回挂在 `activeForm` 身份守卫之后，值就随守卫一起丢掉
         * （只读渲染吃 `submittedValues`：本会话内值缺失，要等刷新才由后端 resultText 补回）。
         *
         * 2A②：写回**全部匹配段**（多消息 / 同消息重复段），不碰其他 toolCallId。
         * `overwrite=true`（默认，POST 成功路径）以本次提交值为准；`overwrite=false`（帧路径）
         * first-wins，只补空段 —— 两条路径共用 `canWriteSubmittedValuesToMessage` 单一写口。
         */
        writeSubmittedValues(toolCallId: string, values: Record<string, unknown>, overwrite = true): void {
            const decidedAt = Date.now()
            for (const item of this.messages) {
                if (canWriteSubmittedValuesToMessage(item, toolCallId, values, {overwrite, decidedAt})) {
                    deriveProjections(item)
                }
            }
        },

        /**
         * 导入候选受理后从权威 runs/current 的 preflight.submission 恢复已受理只读快照。
         * 临时引用候选本身绝不写入 submittedValues；查询失败不改变受理事实，也不伪造快照。
         */
        async refreshAcceptedImportSnapshot(toolCallId: string): Promise<void> {
            try {
                const sid = this.sessionId
                if (sid === '') {
                    return
                }
                const roundAtRefresh = captureRound(sid, this.activeRunId ?? null)
                const identityAtRefresh = this.sessionIdentity
                const isStillLive = (): boolean =>
                    isStillSameRound(roundAtRefresh, this.sessionId, this.activeRunId ?? null)
                    && isSameIdentity(identityAtRefresh, this.sessionIdentity)
                const current = await aiApi.runsCurrent(sid)
                if (!isStillLive()) {
                    return
                }
                const entry = Array.isArray(current?.pendingEntries)
                    ? current.pendingEntries.find((item) => item.toolCallId === toolCallId)
                    : undefined
                if (!entry?.preflight) {
                    return
                }
                const snapshot = startLaunchSubmissionOf('start_precheck', undefined, entry.arguments, entry.preflight)
                if (snapshot !== null) {
                    this.writeSubmittedValues(toolCallId, snapshot, false)
                }
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:importAcceptedSnapshot')
            }
        },

        /**
         * 停止 / 取消终帧到达时，把**已发出提交**的表单段固定在「已提交、结果待确认」。
         *
         * <p>只写提交值快照 + 收 `requiresAction`，**不改 status**：结局仍由真实结果帧裁决。
         * 没有这一步，`cancelRoundParts` / `expireResidueToolParts` 会把这一段伪记成取消/超时，
         * 用户已经发生过的提交就变成了"从没提交"。
         */
        holdSubmittedFormPart(toolCallId: string, values: Record<string, unknown>): void {
            // 单一写口已同时落 submittedValues + decidedAt + requiresAction=false（见 parts.ts）。
            // first-wins：首次权威受理值已存在时不覆盖后到的本地值。
            this.writeSubmittedValues(toolCallId, values, false)
        },

        /**
         * 表单系取消 / 超时收尾记 `decidedAt`（**数据层记录，卡面不渲染**）。
         * 只写第一次决策时刻（重入 / 帧后到不覆盖）；段不存在时静默跳过（与 cancel 回灌同口径）。
         */
        markFormDecided(toolCallId: string): void {
            const host = this.messages.find((item) => item.parts.some(
                (part): boolean => part.kind === 'tool' && part.toolCallId === toolCallId
            ))
            const segment = host?.parts.find((part) => part.kind === 'tool' && part.toolCallId === toolCallId)
            if (!host || !segment || segment.kind !== 'tool' || segment.decidedAt !== undefined) {
                return
            }
            this.upsertToolPart(host, {
                toolCallId,
                name: segment.name,
                kind2: segment.kind2,
                decidedAt: Date.now(),
                requiresAction: false
            })
            deriveProjections(host)
        },

        /**
         * GF 选择卡提交成功后的**只读**同步。
         *
         * <p>选择权威在任务条目里，由后端 GF 结算链直接调用 `TaskService.selectDefs` 写入；
         * 前端只刷新/镜像，**不**发 `POST /tasks/{id}/select-defs`、不产生宿主代选事件。
         *
         * <p>后端结算发生在回灌受理之后（回包可能早于选择落库），因此这里做**有界确认**：
         * 只在权威任务条目与本次提交集合一致时才写入镜像；读不到一致集合就保持现状，
         * 既不报“保存失败”，也不用旧集合覆盖用户刚提交的选择。
         *
         * <p>保存已经成功 —— 同步失败只记日志，不得回退成可编辑卡、不得重发写请求。
         * 响应回来时任务已切换（或类型不再匹配）⇒ 丢弃，旧任务的选择不得写进新任务。
         *
         * @param expectedType 目标任务类型：EXPORT（既有分支，缺省）或 IMPORT（独立导入同步分支，
         *   只读镜像选择，不写任何导出筛选草案）。
         */
        async syncSelectionFromAuthoritativeTask(
            forTask: string | null,
            submittedCodes: readonly string[],
            ack: FrontendToolResultAck | undefined,
            fence: SelectionSyncFence | null,
            expectedType: 'EXPORT' | 'IMPORT' = 'EXPORT'
        ): Promise<void> {
            const workspace = useWorkspaceStore()
            if (fence === null || !isSelectionSyncFenceCurrent(fence)) {
                return
            }
            if (forTask === null || workspace.taskType !== expectedType || workspace.taskId !== forTask) {
                return
            }
            const expected = new Set(submittedCodes)
            if (expected.size === 0) {
                return
            }
            let hinted = authoritativeTaskFromAck(ack, forTask)
            for (let attempt = 0; attempt < SELECTION_SYNC_ATTEMPTS; attempt += 1) {
                let task = hinted
                hinted = null
                if (task === null) {
                    try {
                        task = await tasksApi.getTask(forTask)
                    } catch (error) {
                        logCaughtError(error, 'stores/ai.ts:selection-sync')
                        return
                    }
                }
                if (!isSelectionSyncFenceCurrent(fence)
                    || workspace.taskType !== expectedType || workspace.taskId !== forTask) {
                    return
                }
                const items = task.items
                if (!Array.isArray(items)) {
                    return
                }
                const codes = uniq(items
                    .map((item) => String(item.defCode ?? '').trim())
                    .filter((code) => code !== ''))
                if (isSameCodeSet(codes, expected)) {
                    // 只读镜像：不记 recentActions（这不是用户/AI 的一次新动作，权威写已由后端完成）。
                    workspace.selectedDefs = codes
                    workspace.setSelectionInitialized(true)
                    return
                }
                if (attempt < SELECTION_SYNC_ATTEMPTS - 1) {
                    await new Promise((resolve) => setTimeout(resolve, SELECTION_SYNC_RETRY_MS))
                    if (!isSelectionSyncFenceCurrent(fence)
                        || workspace.taskType !== expectedType || workspace.taskId !== forTask) {
                        return
                    }
                }
            }
        },

        /** GF-B：提交表单值 —— result 为字段 key→值的 JSON 字符串；客户端复核不过就地提示不发出。 */
        async submitGenerativeForm(values: Record<string, unknown>): Promise<void> {
            if (this.isBusinessWriteBlocked) {
                return
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                // 过期后继续会话的提交统一拦截：不发请求、不写提交值、统一收口只读并保留草稿。
                this.applySessionExpiry(this.sessionExpiryState)
                this.noteSessionExpiredOnce()
                return
            }
            const form = this.activeForm
            // 问题7：停止后表单已收起（且可能已被标记取消）—— 不再发起提交请求。
            if (!form || form.status !== 'filling' || this.stopped || this.stoppedRunId === form.runId) {
                return
            }
            // F-1 提交出口：先把合并窗口里的最终值写实再发请求 —— 请求失败/超时回到可填态时，
            // 刷新恢复读到的仍是用户最后填的那份（成功后由下方 clearFormDraft 连同待写值一并清掉）。
            flushFormDraft(form.toolCallId)
            const problems = checkFormIssues(form.form, values).map((issue) => issue.message)
            if (problems.length > 0) {
                form.error = problems.join('；')
                return
            }
            // 结构化回灌体的发送前预检：普通字段与后端同一 max-chars（8000）。
            // 选择卡的展示快照按行数/字段上限独立校验，不占普通结果限额；
            // 超限 = 零请求；挂起保持 PENDING、status 仍 filling、完整输入不清空，用户改小后可重试。
            const resultForLimit = {...values}
            delete resultForLimit[DEFINITION_DISPLAY_SNAPSHOT_KEY]
            const resultTextForLimit = JSON.stringify(resultForLimit)
            if (resultTextForLimit.length > STRUCTURED_RESULT_MAX_CHARS) {
                form.error = translate('ai.notice.formResultTooLarge', {
                    chars: resultTextForLimit.length,
                    max: STRUCTURED_RESULT_MAX_CHARS
                })
                return
            }
            const resultText = JSON.stringify(values)
            form.values = {...values}
            form.cancelling = false
            form.status = 'submitting'
            form.error = null
            form.fieldErrors = []
            // 提交时刻的任务现场：回包回来时若已切任务，权威选择不得写进新任务。
            const syncTaskId = useWorkspaceStore().taskId
            const submittedDefCodes = Array.isArray(values.defCodes)
                ? values.defCodes.map((code) => String(code))
                : null
            // 新提交一落定就作废**同任务**的旧同步（即使本次最终被拒/未知，也不让更旧的响应反写）；
            // 其它任务/会话的代次不受影响。
            const syncFence = submittedDefCodes === null || syncTaskId === null
                ? null
                : issueSelectionSyncFence(this.sessionIdentity, this.sessionId, syncTaskId)
            const outcome = await this.submitFrontendToolResult(form.toolCallId, resultText, 'http-post', false, form.runId, 'ok')
            /**
             * 等待回包期间本轮被停止 ⇒ `isStillSameRound` 会让结果表现为 `ok=false`。
             * 停止轮**不得**因此回退到可编辑（`filling`）、不得新增错误提示，也不得抹掉
             * `holdSubmittedFormPart` 已经固定的「已提交/结果待确认」。
             *
             * <p>真成功 / 重复提交（`accepted`）保留提交事实（清草稿、保持只读提交值）；
             * 真失败保持静默（结局仍由停止轮的已提交语义承载，结果帧放行见
             * {@link isSubmittedStopOutcomeFrame}）。
             */
            if (outcome.versionStopped) {
                if (this.activeForm?.toolCallId === form.toolCallId) {
                    form.status = 'filling'
                    form.cancelling = false
                }
                return
            }
            const stoppedRound = this.stopped
                || (this.stoppedRunId !== null && this.stoppedRunId === form.runId)
            if (stoppedRound) {
                const accepted = outcome.ok || outcome.duplicate || (typeof outcome.accepted === 'boolean' && outcome.accepted)
                if (accepted) {
                    clearFormDraft(form.toolCallId)
                    clearFormRejection(form.toolCallId)
                    form.values = {}
                    form.status = 'submitted'
                    form.error = null
                    form.fieldErrors = []
                    if (!outcome.duplicate) {
                        this.writeSubmittedValues(form.toolCallId, values, false)
                    }
                }
                return
            }
            // 浏览器未收到响应：不写 submittedValues、不显示状态标签；保留当前表单内容只读，
            // 权威确认后再决定，权威仍 PENDING 时恢复可编辑（草稿保留）。
            if (outcome.uncertain) {
                saveFormDraft(form.toolCallId, values)
                this.unsubmittedFormValues[form.toolCallId] = {...values}
                form.values = {...values}
                form.status = 'submitted'
                form.error = null
                form.fieldErrors = []
                this.markPendingUnknownReadonly(form.toolCallId)
                return
            }
            if (outcome.ok || outcome.duplicate || (typeof outcome.accepted === 'boolean' && outcome.accepted)) {
                // 提交成功 ⇒ 草稿镜像与本地拒绝标记即清（它们只是"未提交/被拒绝"的浏览器临时态）
                clearFormDraft(form.toolCallId)
                clearFormRejection(form.toolCallId)
                form.values = {}
                // 值写回**先于** activeForm 身份守卫 —— 结局帧先到（activeForm 已 null）也要落值；
                // 守卫只留给"回填 form.status/error"这类必须择主的本地态（防瞬时覆写）。
                // 409 DUPLICATE = 该 toolCallId 已是终态（他端先提交）—— 本地这份值不是
                // 权威提交值，不写回（既不覆盖先到帧值，也不写入空段冒充「同值」）。正常 ok 路径照旧。
                if (!outcome.duplicate) {
                    this.writeSubmittedValues(form.toolCallId, values, false)
                }
                if (outcome.ok && submittedDefCodes !== null) {
                    // 后端已在 GF 结算链写完选择：前端只读同步，绝不二次保存。
                    // IMPORT 走独立同步分支：只读镜像导入任务的选择，不触碰导出分支与导出筛选草案。
                    const selectionType = useWorkspaceStore().taskType === 'IMPORT' ? 'IMPORT' : 'EXPORT'
                    void this.syncSelectionFromAuthoritativeTask(
                        syncTaskId, submittedDefCodes, outcome.ack, syncFence, selectionType)
                }
                if (this.activeForm?.toolCallId === form.toolCallId) {
                    form.status = 'submitted'
                    // 这一张已结算（提交成功 / 409 已在他处提交）⇒ 同批里还有人等就按到达序补下一张。
                    // 结算记录本身留在 `activeForm` 上（既有口径：结局帧到达才 drop），补卡只是换掉它。
                    this.promoteNextForm()
                }
                return
            }
            if (this.activeForm?.toolCallId !== form.toolCallId) {
                // 结局帧/新表单已收敛：失败提示不写回过期表单（防瞬时覆写）
                return
            }
            if (outcome.rejected) {
                // 400 FORM_RESULT_REJECTED：挂起仍在等待 —— 可重试回填写态；
                // 业务拒绝（retryable=false）进入本地 rejected 态并持久化拒绝标记，刷新后仍不可提交。
                // 结构化错误按 key 落到字段；无法归属的部分才留在卡级错误条。
                const issues = outcome.issues ?? []
                const keyed = issues.filter((issue) => issue.key !== '')
                const unkeyed = issues.filter((issue) => issue.key === '')
                const businessRejection = outcome.retryable === false
                form.status = businessRejection ? 'rejected' : 'filling'
                form.fieldErrors = keyed
                if (outcome.tooLarge) {
                    // 体积问题不是字段值问题：不点亮字段、不把输入判成错值；缩短后同一 toolCallId 重试
                    form.error = translate('ai.notice.formResultTooLargeRejected')
                    return
                }
                form.error = unkeyed.length > 0
                    ? unkeyed.map((issue) => issue.message).join('；')
                    : issues.length > 0
                        ? null
                        : translate('ai.notice.formRejected', {reason: outcome.rejected})
                if (businessRejection) {
                    saveFormRejection(form.toolCallId, keyed, form.error)
                }
                return
            }
            if (outcome.expired) {
                // 会话已过期：回灌未被受理 —— 卡落只读过期态（复用只读卡展示），值/草稿保留，
                // 不再回到可填态，也不叠加"提交失败"文案；入口提交守卫保留作双保险。
                this.expireGenerativeFormCard(form.toolCallId, {...values})
                return
            }
            form.status = 'filling'
            // 泛化文案并入后端具体原因，表单卡内可见真实失败点
            form.error = outcome.message
                ? translate('ai.notice.formSubmitFailed', {message: outcome.message})
                : translate('ai.notice.formSubmitFailedPlain')
        },

        /**
         * 刷新恢复：**expired** 只读 GF 卡从本机草稿回填**展示用**值（不写 submittedValues、不复活表单；
         * cancelled/failed 等其它终态卡不改动）。
         */
        hydrateReadOnlyFormDrafts(messages: ChatMessage[]): void {
            for (const message of messages) {
                for (const part of message.parts) {
                    if (part.kind !== 'tool' || part.name !== GENERATIVE_FORM_TOOL
                        || part.status !== 'expired' || part.requiresAction) {
                        continue
                    }
                    if (part.submittedValues !== undefined && part.submittedValues !== null) {
                        continue
                    }
                    const draft = loadFormDraft(part.toolCallId)
                    if (draft !== null && !isEmpty(draft)) {
                        this.unsubmittedFormValues[part.toolCallId] = draft
                    }
                }
            }
        },

        /**
         * 会话已过期/销毁时把一张 GF 卡收口为**只读过期态**（草稿保留）。
         *
         * <p>复用既有只读卡与 `unsubmittedFormValues` 展示回退：值只作只读展示，绝不写入
         * `submittedValues`、不伪造提交或取消裁决；传入的当前值先写实到 sessionStorage 草稿并保留，
         * 刷新后由 {@link hydrateReadOnlyFormDrafts} 回填只读卡。提交入口守卫仍是双保险。
         */
        expireGenerativeFormCard(toolCallId: string, values?: Record<string, unknown>): void {
            clearFormRejection(toolCallId)
            // 传入值可能从未经过 updateFormDraft（默认值/程序化赋值）：先写实草稿，刷新才读得回。
            if (values !== undefined) {
                saveFormDraft(toolCallId, values)
            }
            // 合并窗口里的最终值再冲刷一次；不清草稿。
            flushFormDraft(toolCallId)
            const draft = values ?? loadFormDraft(toolCallId)
            if (draft !== null) {
                this.unsubmittedFormValues[toolCallId] = {...draft}
            }
            let host: ChatMessage | undefined
            for (let i = this.messages.length - 1; i >= 0; i--) {
                const message = this.messages[i]
                if (message && message.parts.some(
                    (part) => part.kind === 'tool' && part.toolCallId === toolCallId)) {
                    host = message
                    break
                }
            }
            if (host) {
                this.upsertToolPart(host, {
                    toolCallId,
                    name: GENERATIVE_FORM_TOOL,
                    kind2: 'FRONTEND',
                    status: 'expired',
                    decision: undefined,
                    decidedAt: undefined,
                    submittedValues: undefined,
                    // 过期卡不得沿用上一次失败的展示字段（reason/result 会进只读卡原因区）。
                    reason: null,
                    userTextCode: null,
                    result: null,
                    requiresAction: false
                })
                deriveProjections(host)
            }
            if (this.activeForm?.toolCallId === toolCallId) {
                this.activeForm = null
            }
            this.queuedForms = this.queuedForms.filter((entry) => entry.toolCallId !== toolCallId)
            this.restoredPendingQueue = this.restoredPendingQueue.filter(
                (entry) => entry.toolCallId !== toolCallId)
            frontendToolsInFlight.delete(toolCallId)
            this.clearSuspendedIfNoOtherConfirms(toolCallId)
        },

        /**
         * 显式取消 —— 带 cancelled:true 回灌，挂起立刻收敛。
         *
         * <p>取消出口对**每一张**都成立 —— 不带参数 = 取消当前活动表单（卡面自己的「取消」）；
         * 带 toolCallId = 取消**队列里**的那一张（它还没轮到呈现，仍要能从外面收口，不留死卡）。
         * 取消是用户已经做完的决定，故本地结算后立即按到达序补下一张，不干等结局帧。
         */
        async cancelGenerativeForm(toolCallId?: string): Promise<void> {
            if (this.isBusinessWriteBlocked) {
                return
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                // 已知过期：不再发取消回灌、不清草稿 —— 统一收口只读过期态并提示一次。
                this.applySessionExpiry(this.sessionExpiryState)
                this.noteSessionExpiredOnce()
                if (toolCallId !== undefined) {
                    this.expireGenerativeFormCard(toolCallId)
                } else if (this.activeForm !== null) {
                    this.expireGenerativeFormCard(this.activeForm.toolCallId, {...this.activeForm.values})
                }
                return
            }
            // 问题7：停止已经收口了表单卡与回灌，不再补发取消请求。
            if (this.stopped) {
                return
            }
            if (toolCallId !== undefined && this.activeForm?.toolCallId !== toolCallId) {
                await this.cancelQueuedForm(toolCallId)
                return
            }
            const form = this.activeForm
            if (!form || (form.status !== 'filling' && form.status !== 'rejected')) {
                // 'submitting' = 取消回灌在途 / 结果待确认：未收敛前不得重复发送。
                return
            }
            // 取消回灌未知时要能还原用户输入：先留住当前值（成功/确定失败再按原口径清）。
            const values = {...form.values}
            // 复用既有在途态：请求期间表单保持可见但禁用，避免双击/重入发出第二个取消。
            form.status = 'submitting'
            form.cancelling = true
            // T2a-D#2（A2）：本地 cancel 仅乐观置位 —— 只收敛仍处 pending 的 pendingCall 投影；
            // 帧终态为最终裁决，后到帧可覆盖此乐观 cancelled（他端先提交时翻为 succeeded，不降级）
            this.applyPendingTerminal(form.toolCallId, 'cancelled')
            // 取消 / 超时收尾记决策时刻（数据层记录，卡面不渲染）
            this.markFormDecided(form.toolCallId)
            const outcome = await this.submitFrontendToolResult(form.toolCallId, '', 'http-post', true, form.runId)
            if (outcome.versionStopped) {
                if (this.activeForm?.toolCallId === form.toolCallId) {
                    form.status = 'filling'
                    form.cancelling = false
                }
                return
            }
            if (outcome.expired) {
                // 回灌时才判定过期：不清草稿、不写取消失败 —— 无条件按原卡落只读过期态
                // （helper 自行处理 active/queue；请求期间 activeForm 可能已被队列推进/清空）。
                this.expireGenerativeFormCard(form.toolCallId, values)
                return
            }
            if (outcome.uncertain) {
                // 请求可能未到达：不得把本地乐观取消当确定取消（卡消失/队列推进），
                // 也不得立刻恢复可填/可重发 —— 保持结果待确认，等结局帧或刷新后权威对账。
                if (this.activeForm?.toolCallId === form.toolCallId) {
                    this.holdUnknownFormCancel(form, values)
                }
                return
            }
            if (this.activeForm?.toolCallId === form.toolCallId) {
                // 已有可判定结局：取消不保留/不恢复未提交值，清草稿、收卡（明确失败只落原因）。
                delete this.unsubmittedFormValues[form.toolCallId]
                clearFormDraft(form.toolCallId)
                clearFormRejection(form.toolCallId)
                form.values = {}
                form.status = 'cancelled'
                if (!outcome.ok && !outcome.duplicate) {
                    form.error = translate('ai.notice.formCancelFailed', {
                        message: outcome.message ?? translate('ai.notice.networkError')
                    })
                    this.writeFormPartReason(form.toolCallId, form.error)
                }
                // 结算完成 ⇒ 收掉这一张（同批下一张由此接上）；结局帧后到时与它无关（段已终态）
                this.activeForm = null
            }
            if (!outcome.ok && !outcome.duplicate && this.activeForm === null && this.activeRunId === form.runId) {
                this.advanceRestoredDecision(form.runId, form.toolCallId)
            }
            this.promoteNextForm()
        },

        /**
         * 取消**队列里**的一张表单 —— 不动正在填的那张。
         *
         * <p>与活动卡同一套收尾口径：先回灌；未知结局保持排队与 PENDING（不伪记确定取消），
         * 已受理/确定失败才出队清草稿、落终态；失败原因落段（卡面可见），不吞。
         */
        async cancelQueuedForm(toolCallId: string): Promise<void> {
            if (this.isBusinessWriteBlocked) {
                return
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                // 已知过期：队列取消同样零请求、不清草稿，统一收口只读过期态并提示一次。
                this.applySessionExpiry(this.sessionExpiryState)
                this.noteSessionExpiredOnce()
                this.expireGenerativeFormCard(toolCallId)
                return
            }
            // 问题7：停止已整队作废并以本地取消收口，不再补发回灌。
            if (this.stopped) {
                return
            }
            const entry = this.queuedForms.find((item) => item.toolCallId === toolCallId)
            if (!entry) {
                return
            }
            // 复用既有在途锁：请求在途或结果待确认期间，双击/重入不得并发发出多个取消回灌。
            if (frontendToolsInFlight.has(toolCallId)) {
                return
            }
            frontendToolsInFlight.add(toolCallId)
            let keepLock = false
            try {
                // 队列卡没有可见操作面，先等回灌结果：未知结局时保持排队/PENDING，不伪记确定取消。
                const outcome = await this.submitFrontendToolResult(toolCallId, '', 'http-post', true, entry.runId)
                if (outcome.versionStopped) {
                    return
                }
                if (outcome.expired) {
                    // 回灌时才判定过期：队列项与草稿都保留，只落只读过期卡（不写 formCancelFailed）。
                    this.expireGenerativeFormCard(toolCallId)
                    return
                }
                if (outcome.uncertain) {
                    // 未收敛前保持锁定：再次点取消不会重发；刷新后由权威快照收敛。
                    keepLock = true
                    this.writePendingFormReason(toolCallId, translate('ai.notice.formCancelFailed', {
                        message: outcome.message ?? translate('ai.notice.networkError')
                    }))
                    return
                }
                this.restoredPendingQueue = this.restoredPendingQueue.filter((item) => item.toolCallId !== toolCallId)
                delete this.unsubmittedFormValues[toolCallId]
                this.discardQueuedForm(toolCallId)
                if (!this.hasDecidedPendingResidue(toolCallId)) {
                    this.applyPendingTerminal(toolCallId, 'cancelled')
                    this.markFormDecided(toolCallId)
                }
                if (!outcome.ok && !outcome.duplicate) {
                    this.writeFormPartReason(toolCallId, translate('ai.notice.formCancelFailed', {
                        message: outcome.message ?? translate('ai.notice.networkError')
                    }))
                }
            } finally {
                if (!keepLock) {
                    frontendToolsInFlight.delete(toolCallId)
                }
            }
        },

        /**
         * 取消回灌未知（网络/超时/5xx）：保持「结果待确认」，不撤成可填、也不伪记确定取消。
         *
         * <p>复用既有在途态 `submitting`：表单仍可见、输入与提交/取消入口全部禁用，卡内提示
         * "取消结果尚未确认"；用户输入写回既有表单草稿，刷新后由权威快照收敛（仍 PENDING 则回到
         * 可填 + 草稿，已取消则落真实终态）。结局帧到达时由 `settleActiveForm` 正常收卡。
         * 未收敛前不得重复发送 —— 提交/取消入口都以 `status !== 'filling'` 拦截。
         */
        holdUnknownFormCancel(form: ActiveGenerativeForm, values: Record<string, unknown>): void {
            saveFormDraft(form.toolCallId, values)
            form.values = values
            form.status = 'submitting'
            form.fieldErrors = []
            form.error = translate('ai.notice.formCancelFailed', {
                message: translate('ai.notice.networkError')
            })
            let host: ChatMessage | undefined
            for (let i = this.messages.length - 1; i >= 0; i--) {
                const message = this.messages[i]
                if (message && message.parts.some((part) => part.kind === 'tool' && part.toolCallId === form.toolCallId)) {
                    host = message
                    break
                }
            }
            const part = host ? findToolPart(host, form.toolCallId) : null
            if (!host || !part || part.kind !== 'tool') {
                return
            }
            this.upsertToolPart(host, {
                toolCallId: form.toolCallId,
                name: part.name,
                kind2: part.kind2,
                status: 'pending',
                decision: undefined,
                decidedAt: undefined,
                submittedValues: undefined,
                reason: form.error,
                requiresAction: true
            })
            deriveProjections(host)
        },

        /**
         * 仍待动作的表单段只写原因，保持 `requiresAction=true`。
         *
         * <p>取消回灌未知时卡面可解释，但该 `toolCallId` 的在途锁仍保持（未收敛前不重发）；
         * 刷新后由权威快照收敛为真实状态。
         */
        writePendingFormReason(toolCallId: string, reason: string): void {
            let host: ChatMessage | undefined
            for (let i = this.messages.length - 1; i >= 0; i--) {
                const message = this.messages[i]
                if (message && message.parts.some((part) => part.kind === 'tool' && part.toolCallId === toolCallId)) {
                    host = message
                    break
                }
            }
            const existing = host ? findToolPart(host, toolCallId) : null
            if (!host || !existing || existing.kind !== 'tool' || isFrameDecidedPendingStatus(existing.status)) {
                return
            }
            this.upsertToolPart(host, {
                toolCallId,
                name: existing.name,
                kind2: existing.kind2,
                requiresAction: true,
                reason
            })
            deriveProjections(host)
        },

        /**
         * 表单取消回灌失败的原因落段。
         *
         * <p>段持久（activeForm 的清空不影响可见性），卡内 reason 位渲染；不经 applyPendingTerminal
         * （防污染 confirm 路径 reason 语义）。形状固定：requiresAction 显式 false（必填字段，
         * 误置 true 会把刚收口的终态段重挂回 requiresAction）；
         * createIfMissing=false：段不存在时静默丢写（不新建段）+ DEV 警告（须含 toolCallId）。
         */
        writeFormPartReason(toolCallId: string, reason: string): void {
            // reason 单落点 = **末条**持该 toolCallId 的宿主消息 —— 与
            // formHostMessageId（AiPanel.vue 倒序扫末条）同口径。误取首条时，双卡/重投
            // 场景下用户在末条宿主卡上取消，reason 会落到首条消息卡上，与操作位错位。
            let host: ChatMessage | undefined
            for (let i = this.messages.length - 1; i >= 0; i--) {
                const message = this.messages[i]
                if (message && message.parts.some((part) => part.kind === 'tool' && part.toolCallId === toolCallId)) {
                    host = message
                    break
                }
            }
            const existing = host?.parts.find((part) => part.kind === 'tool' && part.toolCallId === toolCallId)
            if (host && existing && existing.kind === 'tool') {
                this.upsertToolPart(host, {
                    toolCallId,
                    name: existing.name,
                    kind2: existing.kind2,
                    requiresAction: false,
                    reason
                }, false)
                // 段 reason 落段后同步派生投影 —— 否则 toolRuns[].reason
                // （parts.ts:199 投影含 reason）滞留旧值，违背「parts 唯一真值、投影由 deriveProjections 派生」契约。
                deriveProjections(host)
            } else if (import.meta.env.DEV) {
                console.warn("cancel backfill failed: no tool part found for toolCallId; reason not persisted (no new part created)", toolCallId)
            }
        },

        /**
         * 停止/取消动作的**当前轮 runId 证明链**（问题2）。
         *
         * <p>为什么不能直接用 `activeRunId`：`send()` 在开流前就把新轮宿主就位，但 `activeRunId`
         * 要等 `start` 帧才更新 —— 第二轮 start 之前它仍指向**上一轮**。若据此取消，既停了
         * 一条已经结束的旧轮，又 abort 掉新轮唯一的 /chat 传输（新轮在服务端继续跑）。
         *
         * <p>可证明的判据（按优先级）：
         * <ol>
         * <li>`pendingAttachRunId`：接管入口在首个 await 之前同步登记、尚未完成建连的 run；</li>
         * <li>`activeStreamRunId`：当前活动连接登记的 run（连接身份证明）；</li>
         * <li>当前宿主消息的 `runId` 与 `activeRunId` 一致：这一轮自己的 start 帧钉在宿主上；</li>
         * <li>`preparingRun`：权威快照/探测给出的准备中 run；</li>
         * <li>没有当前宿主、且本端确实在途/挂起（send 收尾后的挂起轮、刷新接管窗口）：`activeRunId`。</li>
         * </ol>
         * 其余情形（尤其是 start 之前的第二轮、本轮已被换成新宿主）⇒ `null`：调用方走
         * `stopIntent`，等这一轮自己的 start 到达后再精确补 cancel。
         *
         * <p><b>不修改 `activeRunId`</b>：它在恢复/重试路径仍有用途，这里只回答"能停谁"。
         */
        stoppableRunId(): string | null {
            // 正在接管、尚未完成建连登记的那一轮（stop 与 reattach 同 tick 的窗口）。
            if (pendingAttachRunId !== null) {
                return pendingAttachRunId
            }
            if (this.activeStreamRunId !== null && this.activeStreamRunId !== '') {
                return this.activeStreamRunId
            }
            if (activeRoundHostId !== null) {
                const host = this.messages.find((item) => item.id === activeRoundHostId)
                if (host) {
                    // 本轮宿主仍在：只认它自己 start 帧钉下的 runId（未钉 = start 之前，runId 不可证明）。
                    const hostRunId = host.runId ?? null
                    return hostRunId !== null && hostRunId === this.activeRunId ? hostRunId : null
                }
                // 宿主不在本实例的消息里（模块级宿主可能来自另一 store 实例 / 已换会话）——
                // 不能据此判"无可停的轮"，继续按现场证据判断。
            }
            if (this.preparingRun !== null) {
                return this.preparingRun.runId
            }
            if (this.suspended || this.loading) {
                return this.activeRunId
            }
            return null
        },

        /**
         * 停止闸下**允许放行的非终态工具结局帧**（问题5）：只认"段已经提交、结果在途"的证据。
         *
         * <p>停止矩阵：未提交段由 `stop()` 就地取消；已提交段（确认门已点过、表单已发出）保持
         * 「已提交/结果待确认」，其真实 `tool_result` / `confirm_decision` / `frontend_tool_result`
         * 仍要能收敛**这一段**。其余非终态帧（delta / 新工具 / 新请求 / 挂起）一律继续丢弃，
         * 既不恢复整轮、也不新增正文/工具。
         */
        isSubmittedStopOutcomeFrame(
            frame: SseFrame
        ): frame is SseToolResultFrame | SseConfirmDecisionFrame | SseFrontendToolResultFrame {
            if (frame.type !== 'tool_result' && frame.type !== 'confirm_decision'
                && frame.type !== 'frontend_tool_result') {
                return false
            }
            const toolCallId = frame.toolCallId
            const hasPart = this.messages.some((message) => findToolPart(message, toolCallId) !== null)
            // 证据必须落在**已存在的段**上：停止后不得为任何 toolCallId 新建段（新工具）。
            if (!hasPart) {
                return false
            }
            if (this.gateSubmissions[toolCallId] !== undefined) {
                return true
            }
            for (const message of this.messages) {
                const part = findToolPart(message, toolCallId)
                if (!part) {
                    continue
                }
                // 表单提交窗口内（POST 已发出）：`stop()` 会把提交值写回段，保持"已提交"只读态。
                if (part.name === GENERATIVE_FORM_TOOL && part.kind2 === 'FRONTEND'
                    && (part.status === 'pending' || part.status === 'running')
                    && !isNil(part.submittedValues)) {
                    return true
                }
                // 已批准的确认门（决策已送达，后端开始执行）：其结果仍属于这一段的真实结局。
                if (part.decision === 'approved' && part.status === 'running') {
                    return true
                }
            }
            return false
        },

        /**
         * 记下"本会话停止意向"（`stop()` 时后端还没给出 runId）。
         *
         * <p>记录宿主消息 id 是为了**归属可证明**：只有同一宿主的 start 帧才可能是被停的那一轮。
         * `transport` 是被保留下来等 start 的那条 /chat 连接（不能 abort 它）。
         */
        noteStopIntent(transport: AbortController | null): void {
            const at = Date.now()
            this.stopIntent = {hostMessageId: activeRoundHostId, at, transport}
            if (transport !== null) {
                // 意向以**传输句柄**为键：切身份 / 换会话后 store 现场被清掉，它仍跟着旧传输走。
                rememberPendingStopIntent({
                    hostMessageId: activeRoundHostId,
                    at,
                    transport,
                    sessionId: this.sessionId === '' ? null : this.sessionId,
                    identity: this.sessionIdentity,
                    cancelOnly: false
                })
            }
        },

        /**
         * 拿到 runId（start 帧）后补一次真实 cancel。
         *
         * <p>归属判据只有一条可用且可证明：**同一传输 + 同一宿主消息的 start 帧**。不同宿主
         * （另一轮 / 新轮）的 start **不清除**旧意向 —— 被停轮的 start 可能稍后才从它自己的
         * 传输到达，届时仍要补 cancel。会话级 409 里的 runId 依旧不参与猜测。
         *
         * @param runId 刚拿到的 runId
         * @param hostMessageId 该 start 帧所属的助手宿主
         * @param transport 送达该 start 帧的 /chat 传输（缺省 = 当前 `stopIntent` 记录的传输）
         * @returns 是否真的发起了 cancel（`false` = 没有意向 / 已过期 / 归属不符）
         */
        canCancelRunIfStopIntended(
            runId: string,
            hostMessageId: string,
            transport?: AbortController | null
        ): boolean {
            if (runId === '') {
                return false
            }
            const boundTransport = transport ?? this.stopIntent?.transport ?? null
            if (boundTransport === null) {
                return false
            }
            const intent = pendingStopIntents.get(boundTransport)
            if (intent === undefined) {
                return false
            }
            if (Date.now() - intent.at > STOP_INTENT_TTL_MS) {
                // 过期的意向作废：绝不拿它取消一个后来的新轮
                forgetPendingStopIntent(boundTransport)
                if (this.stopIntent?.transport === boundTransport) {
                    this.stopIntent = null
                }
                return false
            }
            if (!isStopIntentHostMatch(intent, hostMessageId)) {
                return false
            }
            // 命中：消耗这一条意向；之后该传输再派发的任何帧都不得写本地现场。
            forgetPendingStopIntent(boundTransport)
            consumedStopTransports.add(boundTransport)
            if (this.stopIntent?.transport === boundTransport) {
                this.stopIntent = null
            }
            const stopSessionId = intent.sessionId ?? (this.sessionId === '' ? null : this.sessionId)
            if (stopSessionId !== null) {
                rememberStoppedRun(stopSessionId, runId, intent.identity ?? this.sessionIdentity)
            }
            /**
             * 切身份 / 换会话后的旧传输（cancelOnly）：只用**旧身份**取消旧 run，
             * 不写当前 store 的 stoppedRunId / 忙态 / 镜像（不得污染新身份会话）。
             */
            if (intent.cancelOnly) {
                void this.cancelStoppedRun(runId, intent.identity)
                intent.transport.abort()
                return true
            }
            this.stoppedRunId = runId
            if (this.busyRun?.runId === runId) {
                this.busyRun = null
            }
            // run 级停止墓碑随镜像落盘：refresh 后即使 cancel 没送达，也不把这一轮自动接回来。
            this.writeMirrorNow()
            // C2：拿到 runId 才关本地连接 —— 先发 cancel，再收掉这条已经没用的 /chat 传输
            void this.cancelStoppedRun(runId, intent.identity ?? this.sessionIdentity)
            intent.transport.abort()
            return true
        },

        /**
         * 某条 /chat 传输收尾时清理挂在它上面的停止意向。
         *
         * <p>传输结束仍没等到 start ⇒ 服务端没有这一轮（或帧丢了），意向再无落地机会；留着只会在
         * TTL 内影响后续判断。只清**这条传输**的意向，不碰其它在等的 pre-start 停止。
         */
        dropStopIntentFor(transport: AbortController): void {
            // 这条传输确实属于一次 pre-start 停止：收尾按"已停止"结算（不误报断流、不回稿）。
            if (pendingStopIntents.has(transport)) {
                consumedStopTransports.add(transport)
            }
            forgetPendingStopIntent(transport)
            if (this.stopIntent?.transport === transport) {
                this.stopIntent = null
            }
        },

        /**
         * best-effort cancel（失败不写技术文案 —— 本地收敛早已完成，与 `stop()` 同口径）。
         *
         * <p>两个调用点：① start 帧之前停止后补发；② 身份切换前按旧身份停掉旧轮
         * （不等待回包，也不重发对话/重跑工具）。
         *
         * <p><b>身份头必须显式随请求发出</b>（缺省 = 当前会话身份）：axios 拦截器在微任务里才跑，
         * 切身份时那里读到的已经是**新身份**。参数里的 `identity` 由调用方在动作入口捕获，
         * `http` 拦截器只补缺省、不覆盖显式值。
         */
        async cancelStoppedRun(runId: string, identity?: AiIdentity | null): Promise<void> {
            const identityAtSend = identity === undefined ? this.sessionIdentity : identity
            try {
                await aiApi.cancel(runId, {headers: identityHeaders(identityAtSend)})
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:10251')
                // 后端不可达不影响本地已落地的停止
            }
        },

        /**
         * 轮次收口：清掉本轮 clientRequestId 关联（done/error/换轮/换会话）。
         * 之后刷新不会再按旧 id 取消；后端映射按会话 TTL 自然过期（会话销毁时精确删除）。
         */
        clearClientRequestRound(): void {
            this.pendingClientRequestId = null
            this.clientRequestStopped = false
        },

        /**
         * 停止闭环：按**发送前生成的 clientRequestId** 精确取消（runId 未知时的唯一证明）。
         *
         * <p>调用点：① start 之前停止（同页签 / 刷新后）；② 刷新恢复发现镜像里"本端已停止"。
         * 后端映射按会话/身份隔离：run 已创建 ⇒ 写该 run 的取消旗标；尚未创建 ⇒ 留取消墓碑，
         * 后续 /chat 在压缩/建快照/模型调用之前收敛。幂等、静默（失败不提示、不自动重试；
         * 同一 id 本页只发一次，下一次刷新仍可再试）。
         */
        async cancelStoppedClientRequest(): Promise<void> {
            const clientRequestId = this.pendingClientRequestId
            const sessionId = this.sessionId
            if (clientRequestId === null || sessionId === '') {
                return
            }
            const pending = clientRequestCancelInFlight.get(clientRequestId)
            if (pending) {
                await pending
                return
            }
            if (!canBeginClientRequestCancel(clientRequestId)) {
                return
            }
            const identityAtCancel = this.sessionIdentity
            const request = (async (): Promise<void> => {
                try {
                    await aiApi.cancelClientRequest(
                        {sessionId, clientRequestId},
                        {headers: identityHeaders(identityAtCancel)}
                    )
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:10294')
                    // 后端不可达不影响本地已落地的停止
                }
            })()
            clientRequestCancelInFlight.set(clientRequestId, request)
            try {
                await request
            } finally {
                if (clientRequestCancelInFlight.get(clientRequestId) === request) {
                    clientRequestCancelInFlight.delete(clientRequestId)
                }
            }
        },

        /**
         * 同一 `clientRequestId` 的重复回执接管（停止闭环兼容批）。
         *
         * <p>同步登记本轮现场后返回首次 probe 的完成 Promise（不 await 整条 SSE）：`pendingAttachRunId`
         * 让 stop/其它判据立刻能认到这一轮；原 send 的 finally 由调用方跳过。首次 probe 完成前 send 不返回：
         * <ul>
         * <li>run 已就绪（200）⇒ 权威终态先 seal；仅 RUNNING/SUSPENDED 走 `reattachActive` 接回；</li>
         * <li>已有 start 但快照未建（202）⇒ 交给既有 `notePreparingState` 的 preparing 有界自动恢复；</li>
         * <li>连 start/归档都还没有（404/503/0）⇒ 本类的有界 readiness 链继续 probe，等 run 可读后接回；
         * 耗尽统一走 `notePreparingExhausted`（既有手动恢复出口），不无限等待。</li>
         * </ul>
         *
         * @returns null = 已停/墓碑/宿主缺失/会话已换；否则 completion 给出首次终态结局或 null（仍在途）
         */
        canAdoptDuplicateClientRequest(runId: string, hostMessageId: string): {
            completion: Promise<AiSendOutcome | null>
        } | null {
            if (this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                return null
            }
            if (this.activeStreamRunId === runId) {
                return {completion: Promise.resolve(null)} // 已有同一 run 的活动驱动：直接并入既有收帧
            }
            const host = this.messages.find((item) => item.id === hostMessageId && item.role === 'assistant')
            if (!host) {
                return null
            }
            const sessionId = this.sessionId
            const epoch = roundEpoch
            this.activeRunId = runId
            this.loading = true
            this.suspended = false
            this.stopped = false
            this.streamInterrupted = false
            this.clearPreparingRun()
            this.activeStreamRunId = null
            this.activeStreamParked = false
            activeRoundHostId = host.id
            pendingAttachRunId = runId
            host.runId = runId
            host.messageId = assistantMessageId(runId)
            host.streaming = true
            host.done = false
            // 原 send 的 /chat 传输已经失败；先收掉，避免它继续充当 currentAbort 干扰判活/停止目标。
            // 先置空再 abort：旧 onClose 因此判定"非本轮"，不会再写提示或清场。
            const stale = currentAbort
            currentAbort = null
            try {
                stale?.abort()
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:10356')
                // 忽略：传输已失败，abort 仅清理句柄
            }
            return {completion: this.probeAndAttachDuplicateRun(runId, host.id, sessionId, epoch)}
        },

        /** 重复轮次的现场是否仍属于本次接管（停止/换轮/换会话/节点消失 ⇒ false）。 */
        isDuplicateRoundStillCurrent(runId: string, hostMessageId: string, sessionId: string, epoch: number): boolean {
            return !this.stopped
                && this.stoppedRunId !== runId
                && !hasStoppedRun(sessionId, runId, this.sessionIdentity)
                && this.sessionId === sessionId
                && roundEpoch === epoch
                && this.activeRunId === runId
                && this.messages.some((item) => item.id === hostMessageId && item.role === 'assistant')
        },

        /** 释放重复轮次的接管现场（停止/换会话后调用；只清**本 run**，不清后来新起的轮）。 */
        releaseDuplicateScene(hostMessageId: string, runId: string): void {
            if (pendingAttachRunId === runId) {
                pendingAttachRunId = null
            }
            if (activeRoundHostId === hostMessageId) {
                activeRoundHostId = null
                // 只收本次接管的轮级进行态；新轮的 loading/host 已在别处登记，不会被这里清掉。
                this.loading = false
                this.suspended = false
            }
            if (this.activeStreamRunId === runId) {
                this.activeStreamRunId = null
                this.activeStreamParked = false
            }
        },

        /** 首次 probe：终态返回真实结局；非终态返回 null 并把在途轮交给既有续收/恢复。 */
        async probeAndAttachDuplicateRun(
            runId: string,
            hostMessageId: string,
            sessionId: string,
            epoch: number
        ): Promise<AiSendOutcome | null> {
            const probe = await probeReattach(runId)
            if (this.stopped || this.stoppedRunId === runId) {
                this.releaseDuplicateScene(hostMessageId, runId)
                return 'cancelled'
            }
            if (!this.isDuplicateRoundStillCurrent(runId, hostMessageId, sessionId, epoch)) {
                // 现场已被停止/新轮/其它同 run 接管：不在这里清 pendingAttachRunId（它可能已是
                // 另一条同 run 接管入口的同步登记）；停止路径由 releaseDuplicateScene 精确清理。
                return 'cancelled'
            }
            if (probe.status === 200 && isTerminalRunStatus(probe.runStatus ?? probe.snapshotStatus)) {
                if (pendingAttachRunId === runId) {
                    pendingAttachRunId = null
                }
                this.sealAuthoritativeTerminal(runId, probe, hostMessageId)
                return this.lastRoundOutcome === 'ok' ? 'ok' : this.lastRoundOutcome === 'cancelled' ? 'cancelled' : 'error'
            }
            if (probe.status === 200) {
                // 探测体带快照状态，但不带待决条目：只有"宿主上确实挂着待人卡"才按 park 建连
                // （否则无卡轮会被永久 park、静默收流）；非 park 连接保持既有"在跑"口径。
                void this.reattachActive(runId, {
                    hostMessageId,
                    lastSeq: this.runSeq[runId] ?? '0',
                    awaitingInput: probe.snapshotStatus === 'SUSPENDED'
                        && this.hasHostPendingCard(hostMessageId)
                })
                if (this.activeStreamRunId === runId || pendingAttachRunId === runId || this.activeStreamParked) {
                    this.clearPreparingRun()
                    return null
                }
            }
            if (pendingAttachRunId === runId) {
                pendingAttachRunId = null
            }
            if (probe.status === 202 && probe.preparing !== null) {
                // 已有 start/归档帧：复用既有 preparing 有界自动恢复（快照建成后走 restoreInFlightRound）。
                this.notePreparingState(runId, probe.preparing?.elapsedMs ?? null)
                return null
            }
            // 连 start/归档都还没有：保持"同一轮待就绪"，由有界 readiness 链继续 probe。
            this.beginDuplicateReadiness(runId, hostMessageId, sessionId, epoch, probe.preparing?.elapsedMs ?? null)
            return null
        },

        /**
         * 尚无归档帧时的有界 readiness：复用 `canStartAutoRecovery('preparing')` 的预算/调度，
         * 每拍 probe 既有 run；就绪即接回，耗尽走 `notePreparingExhausted`（既有手动恢复出口）。
         */
        beginDuplicateReadiness(
            runId: string,
            hostMessageId: string,
            sessionId: string,
            epoch: number,
            elapsedMs: number | null
        ): void {
            if (!this.isDuplicateRoundStillCurrent(runId, hostMessageId, sessionId, epoch)) {
                return
            }
            this.notePreparingHeartbeat(runId, elapsedMs)
            this.activeRunId = runId
            this.loading = true
            this.suspended = false
            this.streamInterrupted = false
            this.resetAutoRecovery('preparing')
            this.canStartAutoRecovery(
                'preparing',
                async () => {
                    if (this.stopped || this.stoppedRunId === runId) {
                        this.releaseDuplicateScene(hostMessageId, runId)
                        return true
                    }
                    if (!this.isDuplicateRoundStillCurrent(runId, hostMessageId, sessionId, epoch)) {
                        return true
                    }
                    const probe = await probeReattach(runId)
                    if (this.stopped || this.stoppedRunId === runId) {
                        this.releaseDuplicateScene(hostMessageId, runId)
                        return true
                    }
                    if (!this.isDuplicateRoundStillCurrent(runId, hostMessageId, sessionId, epoch)) {
                        return true
                    }
                    if (probe.status === 200 && isTerminalRunStatus(probe.runStatus ?? probe.snapshotStatus)) {
                        if (pendingAttachRunId === runId) {
                            pendingAttachRunId = null
                        }
                        this.sealAuthoritativeTerminal(runId, probe, hostMessageId)
                        return true
                    }
                    if (probe.status === 200) {
                        // 与首次 probe 同口径：SUSPENDED + 屏上确有待决卡才按 park 建连
                        void this.reattachActive(runId, {
                            hostMessageId,
                            lastSeq: this.runSeq[runId] ?? '0',
                            awaitingInput: probe.snapshotStatus === 'SUSPENDED'
                                && this.hasHostPendingCard(hostMessageId)
                        })
                        if (this.activeStreamRunId === runId || pendingAttachRunId === runId || this.activeStreamParked) {
                            this.clearPreparingRun()
                            return true
                        }
                        return false // 驱动暂被占用/预算未恢复：继续下一拍
                    }
                    if (probe.status === 202 && probe.preparing !== null) {
                        // 已有 start/归档帧：本链只负责把"完全不可读"等到"可进入既有 preparing 恢复"。
                        // 让出本链（返回 true）后切换到既有 notePreparingState（快照建成后 restoreInFlightRound
                        // 接回）；用一次性定时器避开同类自动恢复的 in-flight 互斥。
                        this.notePreparingHeartbeat(runId, probe.preparing?.elapsedMs ?? null)
                        setTimeout(() => {
                            if (this.stopped || this.stoppedRunId === runId) {
                                return
                            }
                            if (!this.isDuplicateRoundStillCurrent(runId, hostMessageId, sessionId, epoch)) {
                                return
                            }
                            this.notePreparingState(runId, probe.preparing?.elapsedMs ?? null)
                        }, 0)
                        return true
                    }
                    if (probe.preparing) {
                        this.notePreparingHeartbeat(runId, probe.preparing.elapsedMs)
                    }
                    return false
                },
                () => this.notePreparingExhausted()
            )
        },

        /**
         * 停止本轮。
         *
         * <p>
         * 停止必须**本地就地收敛**（不依赖后端帧，后端不可达也成立）。只清"挂起标志"、不碰任何段
         * 会让：挂起态停止后 {@code pendingToolCall} 恒非 null ⇒ **输入框永久禁用**；执行中的工具卡
         * 永远「调用中…」；停止后的正文既不进记忆、刷新后还被历史整替抹掉。
         *
         * <p>
         * 口径：
         * <ol>
         * <li>**未提交**的 pending/running 工具段 → {@code cancelled}、{@code requiresAction=false}，
         *     清 activeForm / 挂起队列 / suspended ⟹ 输入框立刻解禁、卡变只读；
         *     **未提交表单草稿保留**（停止不是"放弃这张表"，见
         *     {@link suspendActiveFormDrafts}）；**已提交、结果在途**的段（确认门已点过 / 表单
         *     POST 已发出）不伪记取消，保留「已提交/结果待确认」语义；</li>
         * <li>本轮助手消息打 {@code stopped} 标记（「已停止」，与「继续」入口互斥）——
         *     **零产出轮同样要打**（停止是消息级事实，不是"没有可续内容"的失败轮）；</li>
         * <li>立即写镜像（done + stopped + 半截正文 + run 级停止墓碑，刷新后仍可见且不自动接回）；</li>
         * <li>幂等：{@code stopping} 在途时重复点击直接返回；{@code alreadyCancelled} 照读。</li>
         * </ol>
         *
         * <p><b>停止目标只认可证明的当前轮 runId</b>（见 {@link stoppableRunId}）：第二轮 start
         * 之前 `activeRunId` 还是上一轮，据此取消会取消旧轮并 abort 新轮的唯一传输；runId 未知
         * 时只记 {@link stopIntent}，等这一轮 start 到达后精确补 cancel。
         */
        async stop(): Promise<void> {
            if (this.versionStopped) {
                return
            }
            if (this.sessionExpiryState === 'expired' || this.sessionExpiryState === 'purged') {
                this.applySessionExpiry(this.sessionExpiryState)
                return
            }
            if (this.stopping) {
                return // 停止在途，重复点击不重复 POST
            }
            // 只停**当前轮可证明**的 runId。start 之前（第二轮）拿到的 null 才是正确答复 ——
            // 绝不能回落到 activeRunId（那是上一轮），也不能 abort 掉新轮等 start 的传输。
            const runId = this.stoppableRunId()
            // 幂等判据：有在途连接 / 挂起等待 / 准备中 / 有一轮尚未被停过的 runId。已停过的轮不重复 POST。
            // 轮末（loading/suspended 皆假、无准备中、无可证明 runId）点停止不得把正常完成轮改 canceled。
            const hadRound = this.loading || this.suspended || this.preparingRun !== null
                || (runId !== null && !this.stopped)
            if (!hadRound) {
                return // 幂等：没有可停的轮（不写任何提示）
            }
            this.stopping = true
            // O02：停止的落地闸门 —— 同 tick 的发送/忙态判断先等它（见 waitForStopSettlement）。
            // 本地收敛在本函数里**同步**完成，闸门只等 cancel 送达后端。
            // 闸门与进行态都带**本次停止**的归属令牌，`finally` 只清自己那一次。
            const stopToken = {}
            activeStopToken = stopToken
            let releaseStopGate: () => void = () => {
            }
            const stopGate = new Promise<void>((resolve) => {
                releaseStopGate = resolve
            })
            stopSettleGate = stopGate
            let preStartCancel: Promise<void> | null = null
            // O02：本端已对这条 run 作出停止决定 —— 此后指回它的 409 只是"停止尚未传播"的残影，
            // 不是"上一轮仍在进行中"（判据见 isAuthoritativeBusyRun）；同时撤掉指向它的忙提示。
            if (runId !== null) {
                // 这一轮已经有可证明的 runId ⇒ 本 store 的"等 start"指针不再需要。
                // 模块 Map 里**其它传输**的意向不在此清除（它们可能属于另一个被停轮，仍要等 start）。
                // 同一传输上的意向会随下方 abort 的 onClose（dropStopIntentFor）自然作废。
                this.stopIntent = null
                this.stoppedRunId = runId
                rememberStoppedRun(this.sessionId, runId, this.sessionIdentity)
                if (this.busyRun?.runId === runId) {
                    this.busyRun = null
                }
            } else {
                // start 帧还没到 ⇒ runId 未知，现在没有 cancel 的对象。
                // 记下"本会话停止意向"，并**保留这条 /chat 传输**（不 abort，见下方 abort 分支）：
                // start 一到即按 runId 精确补一次真实 cancel（abort 掉就等于把唯一的到达路径掐了）。
                // 归属按**传输 + 宿主**判定（见 canCancelRunIfStopIntended）：不同宿主（另一轮 / 新轮）的
                // start 不取消、也不清除这份意向；被停轮自己的 start 稍后仍会从这条传输到达并补 cancel。
                this.noteStopIntent(currentAbort)
                // 停止闭环：runId 未知时还有一条**不依赖 start 帧**的精确通道 —— 发送前生成的
                // clientRequestId（后端已按它绑定/留墓碑）。同页签立即补一次；失败不影响本地停止，
                // 刷新后还会再试一次。
                if (this.pendingClientRequestId !== null) {
                    preStartCancel = this.cancelStoppedClientRequest()
                }
            }
            // 停止闭环：把"本端已停止"随本轮 id 一起写镜像，刷新恢复据此补取消并拒绝自动重挂。
            this.clientRequestStopped = this.pendingClientRequestId !== null
            // M08-R2：停止 = 放弃这一轮 ⇒ 释放驱动所有权与预算（停止是终态动作，不是"连接结束"）
            this.forgetRunStreamDrive(runId ?? undefined)
            // 停止 = 现场作废 ⇒ 所有自动恢复排期与预算一并作废
            // （否则首帧超时/准备中的恢复链会在停止之后把这一轮接回来）
            cancelAutoRecovery()
            clearTerminalHistoryState(this.sessionId, runId ?? undefined)
            this.autoRecoveryUsed = {}
            // 停止 = 本轮被放弃 —— 在途前端工具结局不得再写段/回灌
            roundEpoch += 1
            // B2：停止也对**排队中**的工具生效 —— 队列项自带轮次现场判据（代次已变），
            // 轮到它们时零执行；这里只丢掉链表，不把新会话的新动作排到旧链尾。
            clearFrontendToolChains()
            clearRecoveryEntries(runId ?? undefined)
            clearPendingToolPartSeqs(runId ?? undefined)
            // 停止后不得再把快照队列里的旧卡补出来
            this.restoredPendingQueue = []
            // AI 可视可操作专项：停止后**后续界面动词立即拒绝**（已执行的不回滚）；
            // 交接卡随本轮收起（后端取消会让挂起走取消收尾）。
            abortUiOperations()
            // 停止 = 本轮放弃：**在途前端工具**一并作废 —— 页面 handler / 登记执行器在 await 之后
            // 读到 `abandoned` 即不再写工作区/步骤/选中集（预算到点是同一条判据的另一触发面）。
            abandonInFlightFrontendTools()
            this.activeUploadHandoff = null
            this.stopped = true
            this.lastRoundOutcome = 'cancelled'
            // 只有"知道 runId"或"本来就没有可等的连接"时才 abort。
            // runId 未知且 /chat 还开着 = 正处在 pre-start 窗口：**必须留着这条传输**，否则 start 帧
            // 永远到不了，"拿到 runId 再补 cancel"就成了不可达的假绿。本地展示（停止态/输入解禁）已在
            // 上面同步完成，不依赖这次 abort。
            const keepTransport = runId === null && this.stopIntent !== null && this.stopIntent.transport !== null
            if (!keepTransport) {
                try {
                    if (currentAbort !== null) {
                        stopAbortedControllers.add(currentAbort)
                        currentAbort.abort()
                    }
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:10623')
                    // 忽略：中止失败不影响后续取消请求
                }
            }
            // 停止是"本轮到此为止"：`stopped` 置位让本轮收尾判定为 cancelled；连接仍交给它自己的
            // finally 收口（abort 后立即返回；pre-start 保留的那条则在 start 补完 cancel 后才收），
            // **不在这里清 currentAbort** —— 清了会让本轮 settle 成 interrupted（身份失效），
            // 与"用户主动停止"的语义不符。
            // M08：登记位随之中止（句柄已 abort ⇒ 判活已失效，这里只是不留残值）。
            this.activeStreamRunId = null
            this.activeStreamParked = false
            this.loading = false
            this.suspended = false
            // B4：停止后消息压缩过程态 / 准备中一并收口（否则紫色「压缩中…」会挂在已放弃的轮上）
            this.clearCompactingMessages()
            this.clearPreparingRun()
            // 问题9：停止收敛本轮残留的恢复期与提示（不新增提示；已停止内容照旧保留）。
            clearRecoveryOperations(this)
            clearNotice(this)
            // 停止路径清理未提交值：不写 submittedValues、不持久化/恢复未提交修改，原卡片与原始内容保留。
            this.discardActiveFormDrafts()
            // S1：段级就地收敛（输入框解禁的直接前提：pendingToolCall 由段派生）——
            // 已提交/结果在途的段由该方法跳过（问题5）。
            this.cancelRoundParts()
            // 本轮的勾选态随轮收口；提交态只收**已有结局**的那些（stop 不走 done 帧）：
            // 结果仍在途的已提交决策保留「已提交」标记，其真实结局帧到达时还能收敛对应段。
            this.settleGateSubmissionsOnStop()
            // S3/S4：消息尾标记 + 立即落镜像（含 done、stopped、半截正文与 run 级停止墓碑）
            this.markStoppedMessage()
            this.writeMirrorNow()
            // cancel 回包可能很慢（后端不可达时到 HTTP 上限）—— 期间可能已换身份/换会话/起新轮。
            // 轮次与身份现场在这里捕获，回包写 `lastRoundOutcome` 前必须仍原样。
            const roundAtCancel = captureRound(this.sessionId, runId)
            const identityAtCancel = this.sessionIdentity
            const isStillOwnStop = (): boolean =>
                isStillSameRound(roundAtCancel, this.sessionId, null)
                && isSameIdentity(identityAtCancel, this.sessionIdentity)
            // 停止是本地确定的取消结局：不依赖可能已被本地 abort 吞掉的取消终帧；
            // 复用既有终态收口一次性消费待补切记录（匹配才补切，否则只作废）。
            const navigationSettlement = runId !== null
                ? this.settlePendingAiTaskNavigationAfterTerminal(runId, { keepStopping: true })
                : Promise.resolve()
            try {
                if (runId) {
                    // 身份头显式随请求发出（拦截器在微任务里跑，不能让它现读"那时"的身份）。
                    const response = (await aiApi.cancel(runId, {
                        headers: identityHeaders(identityAtCancel)
                    })) as { alreadyCancelled?: boolean } | undefined
                    // S2：读 alreadyCancelled —— 服务端幂等已生效（另一页签/重复点击已取消过）。
                    // 本地收口在上方早就完成，这里只对齐轮次结局，不追加任何提示（同一件事不说两遍）。
                    // 迟到回包不得改写**新身份/新轮**的结局（旧轮的取消是旧轮的事实）。
                    if (response?.alreadyCancelled === true && isStillOwnStop()) {
                        this.lastRoundOutcome = 'cancelled'
                    }
                } else if (preStartCancel !== null) {
                    await preStartCancel
                }
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:10693')
                // 后端不可达不影响本地停止（上面已收敛）；不写技术文案，用户看到的仍是「已停止」
            } finally {
                // 停止收口确定：等待本次待补切收口/补切结束，再放开发送闸门。
                await navigationSettlement
                const navigationCompletion = aiTaskNavigationCompletionTask
                if (navigationCompletion !== null) {
                    await navigationCompletion
                }
                // O02：停止落地 —— 等在**本次**闸门上的发送可以开始判断"能不能发 / 是不是忙态"了。
                // 只清属于自己那次停止的闸门与进行态（迟到的一次不得抹掉后一次停止的现场）。
                releaseStopGate()
                if (stopSettleGate === stopGate) {
                    stopSettleGate = null
                }
                if (activeStopToken === stopToken) {
                    activeStopToken = null
                    this.stopping = false
                }
            }
        },

        /**
         * S1：把本轮所有**未提交**的未收尾工具段收敛为 {@code cancelled}（`pending` / `running` /
         * `requiresAction` 三条入口都收），并重算投影 —— `pendingToolCall` 立刻变 null。
         *
         * <p>
         * S13：停止是**一次决策**，不是"没人管" —— 段上同时落 `decision='cancel'`，
         * 否则只读态按"无决策元数据"回退 status 落到「已超时」（用户主动停掉的一轮被读成系统超时）。
         *
         * <p>问题5：**已提交、结果在途**的段不在此列 —— 确认门已点过（`gateSubmissions` 有记录，
         * 或段已落 approved/running），表单 POST 已发出（`submittedValues` 已回写）。它们保留
         * 「已提交/结果待确认」，只收 `requiresAction`（不停掉它唯一的结局通道）。
         */
        cancelRoundParts(runId?: string): void {
            for (const message of this.messages) {
                if (runId !== undefined && message.runId !== runId) {
                    continue
                }
                let touched = false
                message.parts.forEach((part, index) => {
                    if (part.kind !== 'tool') {
                        return
                    }
                    const browserUnknown = isBrowserUnknownPart(part)
                    if (!part.requiresAction && part.status !== 'pending' && part.status !== 'running' && !browserUnknown) {
                        return
                    }
                    const submitted = !browserUnknown && (this.gateSubmissions[part.toolCallId] !== undefined
                        || (part.decision === 'approved' && part.status === 'running')
                        || (part.name === GENERATIVE_FORM_TOOL && part.kind2 === 'FRONTEND'
                            && !isNil(part.submittedValues)))
                    if (submitted) {
                        if (part.requiresAction) {
                            message.parts.splice(index, 1, {...part, requiresAction: false})
                            touched = true
                        }
                        return
                    }
                    message.parts.splice(index, 1, {
                        ...part,
                        requiresAction: false,
                        status: 'cancelled',
                        decision: 'cancel',
                        submittedValues: undefined,
                        exportFilterDraft: undefined
                    })
                    delete this.unsubmittedFormValues[part.toolCallId]
                    clearFormDraft(part.toolCallId)
                    touched = true
                })
                if (touched) {
                    deriveProjections(message)
                }
            }
        },

        /**
         * S3：给本轮助手消息打「已停止」标记并封口 —— **不论有没有产出**。
         * 同时清掉错误卡：一条被用户停掉的回答不是"出错"。
         *
         * <p>
         * 标记要落在**本轮宿主**（`activeRoundHostId`）上 —— 其它助手消息
         * 可能是快照重建出来的其它轮宿主，标错了消息就等于没标。宿主缺失时只退到"本轮在途宿主"
         * （最后一条用户消息之后未收尾的那条）或带本 runId 的宿主；**绝不**回落到任意一条已完成回答。
         * 停止是消息级事实：一旦打上不再由后续帧推导覆盖（迟到帧只补段状态，不改这个标记）。
         *
         * <p>为什么零产出轮也要落 `stopped`：只在"有正文或工具段"时写会让零产出轮没有停止事实 ——
         * 面板把 `lastRoundOutcome='cancelled'` 当恢复候选，停止后仍冒出「继续」。故
         * 零产出轮同样落 `stopped`（恢复入口的统一排除依据；不新增任何 UI）。
         */
        markStoppedMessage(): void {
            const roundHost = this.messages.find(
                (message) => message.id === activeRoundHostId && message.role === 'assistant'
            ) ?? null
            // 宿主判定只认本轮：刷新的准备中阶段可能一条本轮消息都还没有 —— 此时不能回落到
            // "最后一条助手消息"（那是上一轮已完成的回答，标成已停止会连带排除它的恢复入口）。
            const stoppedRunHost = this.stoppedRunId !== null
                ? findLast(
                this.messages,
                (message) => message.role === 'assistant' && message.runId === this.stoppedRunId
            ) ?? null
                : null
            const last = roundHost ?? this.findInFlightHost() ?? stoppedRunHost
            if (!last) {
                return
            }
            last.streaming = false
            last.done = true
            sealTrailingStreamPart(last)
            deriveProjections(last)
            last.stopped = true
            last.errorCard = null
            // 停止是终态决定：上一段断流事实作废（「继续」入口由 stopped 统一排除）
            delete last.interrupted
            delete last.interruptedReason
        },

        // ── 身份目录 / 会话发号引导门 / 身份切换 ──────────────────────────

        /**
         * 拉取预置租户/用户目录（`GET /api/ai/tenants`，与后端 `TenantDirectoryController` 同一路径），
         * 并按"目录第一项"落默认身份。
         *
         * <p>口径：
         * <ul>
         * <li>已存身份仍在目录里 ⇒ 沿用（刷新/重开页签的恢复路径），随后 `ensureSession()` 取该身份的
         *   会话（有存量就用存量，没有才向后端发号）；</li>
         * <li>没有身份 / 身份已不在目录 ⇒ 落到**目录第一项**，进入身份模式并发号；这两个入口
         *   （`enterIdentity` 缺省 = 启动补入）保留旧指针与旧镜像（同一身份的会话可恢复），不混用；</li>
         * <li>目录请求失败 ⇒ 自动补一次；仍失败或目录为空 ⇒ `directoryStatus = 'unavailable'`：
         *   面板显示对应横幅，**发送禁用**。空目录不自动重试，绝不静默切到无身份请求。</li>
         * </ul>
         */
        /**
         * 目录加载的单飞包装。面板只在所有权启动闸之后等待它；目录恢复指针时由
         * `ensureSession()` 再补所有权判定，旧代次的目录回包不得落进清理后的现场。
         */
        loadTenantDirectory(): Promise<void> {
            if (directoryGate !== null && directoryGateEpoch === sessionEpoch) {
                return directoryGate
            }
            const entryEpoch = sessionEpoch
            const task = this.loadTenantDirectoryOnce(entryEpoch).finally(() => {
                if (directoryGate === task) {
                    directoryGate = null
                    directoryGateEpoch = -1
                }
            })
            directoryGate = task
            directoryGateEpoch = entryEpoch
            return task
        },

        async loadTenantDirectoryOnce(entryEpoch: number = sessionEpoch): Promise<void> {
            if (entryEpoch !== sessionEpoch) {
                return
            }
            const load = aiApi.tenantUsers
            if (typeof load !== 'function') {
                this.directoryStatus = 'unavailable'
                this.directoryError = translate('ai.notice.directoryFailed')
                return
            }
            this.directoryStatus = 'loading'
            this.directoryError = null
            let directory: TenantUsersEntry[] = []
            let raw: unknown
            try {
                raw = await load()
            } catch (firstError) {
                logCaughtError(firstError, 'ai:directory:first-attempt')
                if (entryEpoch !== sessionEpoch) {
                    return
                }
                try {
                    raw = await load()
                } catch (error) {
                    if (entryEpoch !== sessionEpoch) {
                        logCaughtError(error, 'ai:directory:retry:stale')
                        return
                    }
                    this.directoryStatus = 'unavailable'
                    this.directoryError = userFacingErrorText(error, translate('ai.notice.directoryFailed'))
                    return
                }
            }
            if (entryEpoch !== sessionEpoch) {
                return
            }
            directory = Array.isArray(raw) ? raw.map(normalizeTenantEntry).filter((entry): entry is TenantUsersEntry => entry !== null) : []
            this.tenantDirectory = directory
            if (directory.length === 0) {
                this.directoryStatus = 'unavailable'
                this.directoryError = translate('ai.notice.directoryEmpty')
                return
            }
            this.directoryStatus = 'ready'
            const stored = this.identity
            if (stored !== null && containsDirectoryEntry(directory, stored)) {
                await this.ensureSession()
                return
            }
            const firstTenant = head(directory)!
            const firstUser = head(firstTenant.users)!
            await this.enterIdentity({tenantId: firstTenant.tenantId, userId: firstUser.userId})
        },

        /**
         * 向导页加载任务前的统一等待：等待所有权判定、目录/默认身份初始化、会话发号全部落定。
         * 与常驻 AI 面板同批挂载时共享同一单飞所有权探测与目录加载（不重复请求）；身份非空
         * 也必须等目录与所有权落定后再加载任务，避免旧身份/复制页签/目录默认身份竞态。
         */
        async waitForViewInitialization(): Promise<void> {
            await nextTick()
            const ownership = this.ensureTabOwnership()
            if (ownership !== null) {
                await ownership
            }
            if (this.directoryStatus === 'idle' && this.identity === null) {
                // 同批挂载的 AI 面板若会发起目录初始化，此时已同步进入 loading；仍 idle 说明本业务页
                // 独立于 AI 面板（无初始化在途、无身份）—— 不伪造身份/不触发额外请求，按既有业务步骤继续。
                return
            }
            if (this.directoryStatus !== 'ready') {
                await this.loadTenantDirectory()
            }
            if (this.identity !== null && this.sessionId === '') {
                await this.ensureSession()
            }
        },

        /** 目录失败后的显式重试（面板横幅按钮）；成功则恢复身份与发号。 */
        async retryLoadTenantDirectory(): Promise<void> {
            // 单飞句柄尚未清空时直接 `loadTenantDirectory()` 会复用刚结束的 promise（表现为
            // "点重试没反应"）。先等掉在途的那次，再**重新发起**一次目录加载（不是 no-op）。
            const inFlight = directoryGate
            if (inFlight !== null) {
                try {
                    await inFlight
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:10911')
                    // 目录加载自身的失败已在状态里；这里只等它落定
                }
            }
            this.directoryError = null
            await this.loadTenantDirectory()
        },

        /**
         * 身份不可用/会话未就绪时的**统一重试入口**（面板横幅按钮）：
         * 仅目录不可用时才重载目录；目录已就绪（只是发号失败）直接重新发号，避免多打一次 `/ai/tenants`。
         */
        async retryIdentitySession(): Promise<string> {
            if (this.directoryStatus !== 'ready') {
                await this.retryLoadTenantDirectory()
            }
            if (this.directoryStatus !== 'ready') {
                return ''
            }
            return await this.ensureSession()
        },

        /**
         * 切换租户/用户（面板下拉入口）。
         *
         * <p>切换**任一**维度（租户或用户）都等于换身份：本页签先清掉当前会话指针/锁/草稿展示，
         * 再强制由后端新建会话；切回旧身份同样发新号，不恢复旧指针。旧会话那份浏览器镜像在本页签
         * 已**不可达**（切回也是新会话）⇒ 随切换清掉；**后端历史保留**（不调 purge）。
         * 旧身份在途轮的帧/回包由 `adoptFreshSession` 的轮次纪元 + 会话身份守卫丢弃。
         * 同一身份重复选择是空操作（不白换会话、不重复发号）。
         *
         * <p>切走之前按**旧身份**对在途旧轮做一次 best-effort cancel：旧身份在本函数入口捕获，
         * cancel 请求**显式携带**该身份的 `X-Tenant-Id` / `X-User-Id`（不依赖 axios 拦截器在微任务里
         * 现读身份 —— 那时身份已被写成新的；拦截器只补缺省头，不覆盖显式值）；请求在写新身份之前发出，
         * 且**不等待回包**（后端不可达/慢响应不得拖住本地切换）。这里只发 cancel，不重发对话、
         * 不重试模型步、不重跑任何工具。
         *
         * <p>F-5：旧身份的工作区上下文（任务绑定 / 勾选集 / 查询条件 / 导入模式 / 最近动作）
         * 由 {@link enterIdentity} 在**身份真的变化**时统一收口 —— 本方法不重复清：
         * 目录兜底换身份（存档身份已不在目录，见 `loadTenantDirectoryOnce`）同样走 `enterIdentity`，
         * 复位点只留一处才不会漏入口、也不会在真实切换上清两遍（`dataVersion` 连跳、时间线被重复抹）。
         */
        async switchIdentity(tenantId: string | number, userId: string | number): Promise<void> {
            const next = normalizeIdentity({tenantId, userId})
            if (next === null || isSameIdentity(next, this.identity)) {
                return
            }
            // 身份在**这里**捕获：旧轮属于旧身份；cancel 的身份头显式随请求发出（不被拦截器换成新身份）。
            // 问题2：取消目标只认可证明的当前轮 runId。start 之前的第二轮 `activeRunId` 仍指上一轮，
            // 拿它取消会误杀旧轮、放任新轮（新身份接管的是新会话，不给旧会话补取消）。
            const oldRunId = this.stoppableRunId()
            const oldIdentity = this.sessionIdentity
            if (oldRunId !== null && oldRunId !== '') {
                void this.cancelStoppedRun(oldRunId, oldIdentity)
            }
            await this.enterIdentity(next, {forceNewSession: true})
        },

        /**
         * 进入某个身份。`forceNewSession`（用户显式切换）⇒ **一律**由后端新建会话，不读旧指针；
         * 缺省（目录首次落身份/刷新补入）保留指针恢复语义。
         *
         * <p>顺序不可反：
         * ① 清场时持有的是**旧身份**，镜像键/锁名按旧身份算；后端记录保留（`forceNewSession` 时
         *   旧会话那份已不可达的浏览器镜像随切换清掉，见下）；
         * ② 落身份之后才取号 —— 会话号必须属于新身份；
         * ③ 恢复分支：新身份已有会话指针 ⇒ 先按所有权判定，拿得到就恢复原会话（镜像/历史）；
         *   指针不存在（首次进入）或该会话已被另一页签持有 ⇒ 由后端发新号。
         *
         * <p>**身份真的变化**时在这里收掉旧身份的工作区上下文（任务绑定 / 向导作用域 /
         * 勾选集 / 查询条件 / 导入模式 / 最近动作）。本方法是所有落身份路径的唯一入口 ——
         * 用户显式切换（`switchIdentity` → `forceNewSession`）与目录兜底换身份
         * （存档身份已不在目录，`loadTenantDirectoryOnce` 缺省分支）都经过这里，复位点只留一处。
         * 旧身份在入口捕获；`prev === null`（本页签第一次落身份）不复位：没有"上个身份"，
         * 工作区不是身份上下文。同一身份重复进入也不复位。
         *
         * <p><b>裁决（隔离优先）</b>：复位是**单向作废**，不把旧任务 / 旧页面的工作区重新绑定给
         * 新身份 —— 不复用旧 `taskId` 去换身份后重新 `setTaskId`，不按旧路由重新 `enterPage` 回填
         * 旧页面的事实，也不保留旧选择集给"新身份继续做同一件事"。残留只会把上一个租户/用户的任务、
         * 筛选条件与动作时间线注入新身份的每轮请求与 `get_workspace_state`。用户要接着做，由页面在
         * 新身份下重新声明上下文（那是新身份自己的事实），不是把旧现场搬过去。
         */
        async enterIdentity(
            identity: AiIdentity,
            options: { forceNewSession?: boolean } = {}
        ): Promise<void> {
            // 旧身份必须在任何写入之前捕获（下面两个分支都会把 this.identity 覆盖成目标身份）。
            const previousIdentity = this.identity
            if (previousIdentity !== null && !isSameIdentity(previousIdentity, identity)) {
                // 静默收口：不弹提示、不记动作（记一条等于刚清掉的时间线又回来了）。
                useWorkspaceStore().resetIdentityScopedContext()
            }
            if (options.forceNewSession || (previousIdentity !== null && !isSameIdentity(previousIdentity, identity))) {
                // 身份切换：本页签任务会话映射不可跨身份恢复（旧身份与新身份的页签存储均清理）；在途任务会话操作作废。
                clearPersistedTaskSessions(previousIdentity)
                clearPersistedTaskSessions(identity)
                this.taskSessions = {}
                this.pendingCreatedTask = null
                this.taskSessionOp += 1
            }
            if (options.forceNewSession) {
                // 强制新建：清当前页签指针/锁/草稿展示，发号前不读旧指针。
                // Task 3（不用 keepMirror）：旧会话切走后**本页签已不可达**（切回同一身份也由后端发新号，
                // 新会话 ≠ 旧会话）⇒ `adoptFreshSession()` 按旧身份键删掉那份失效镜像、并按旧身份前缀
                // 清孤儿表单草稿（释放 sessionStorage 配额）。此时身份仍是旧的，键形才对。
                // **后端历史原样保留**（不调任何 purge 端点）。
                // 用户主动切身份 = 换会话意图 ⇒ 复制来源的接手资格作废（防跨身份/串会话接手）。
                await forceIdentitySession(
                    identity,
                    () => this.adoptFreshSession(),
                    () => {
                        this.identity = identity
                        this.sessionIdentity = identity
                    },
                    async () => {
                        await this.ensureSession()
                    }
                )
                return
            }
            const pointer = storedSessionPointer(identity)
            this.adoptFreshSession({keepMirror: true, keepSessionPointer: true})
            // 发号令牌在**清场之后**取：清场会递增令牌，之后的任何切换都会让本入口的续体作废。
            const entryToken = sessionGateToken
            writeAiIdentity(identity)
            this.identity = identity
            this.sessionIdentity = identity
            if (pointer !== '') {
                const verdict = await probeSessionLock(pointer, identity)
                // 探活是异步的（最多 3×150ms），期间用户可能已经又切了身份/换了会话。
                // 三道再校验缺一不可：令牌（清场/发号已换代）、身份（仍是本次目标）、会话号仍空
                // （别把 A 的号写到 B 已发号的会话上）。任一不符即**整体放弃**本次恢复。
                if (entryToken !== sessionGateToken
                    || !isSameIdentity(this.identity, identity)
                    || this.sessionId !== '') {
                    // 本次探活若真的拿到了锁（verdict !== 'occupied'），必须
                    // **还回去** —— 它已经把账本改成这把锁；带着"放弃"返回会把会话锁句柄覆盖掉/泄漏，
                    // 之后本页签再也认领不到自己的会话锁。这里用文档级 releaseSessionLock()（释放的正是
                    // 本次刚探到的那把），不依赖任何身份重算锁名。
                    releaseProbedSessionLock(verdict)
                    return
                }
                if (verdict !== 'occupied') {
                    this.sessionId = pointer
                    this.sessionIdentity = identity
                    this.sessionRestoredFromStorage = true
                    this.sessionIssueFailed = false
                    if (this.noticeCode === 'ai.notice.sessionIssueFailed') {
                        clearNotice(this)
                    }
                    // 号确定之后才认领（探活/认领口只在锁真的到手时记 owner；发号失败/被抢占时不得留下
                    // "owner 但无会话"的假状态）。启动期（角色仍 unknown）先补一次所有权判定，
                    // 完成 BroadcastChannel / pagehide-pageshow 的绑定，否则本页签不会响应别人的 released。
                    if (this.tabOwnership === 'unknown') {
                        const pending = this.ensureTabOwnership()
                        if (pending !== null) {
                            await pending
                        }
                    }
                    await this.loadHistory()
                    if (this.versionStopped) {
                        return
                    }
                    await this.claimSessionOwnership(pointer)
                    return
                }
                // 指针被另一页签持有：落到发号（原指针会被新号覆盖，属可接受的降级——旧会话在那里活着）。
            }
            // 发号成功后的所有权认领由 `ensureSession()` **统一**完成（只探一次、只 claim 一次）。
            await this.ensureSession()
        },

        /**
         * 会话已过期/销毁：统一收敛运行态与待决交互为只读终态。
         *
         * <p>复用既有终态清理（待决段过期、交互单例收口、提交态清理），保持历史内容与
         * 未提交表单草稿；不发起 chat/confirm/frontend-tool-result/cancel 请求。
         */
        applySessionExpiry(expiry: 'expired' | 'purged'): void {
            this.sessionExpiryState = expiry
            roundEpoch += 1
            pendingAttachRunId = null
            try {
                currentAbort?.abort()
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:13549')
            }
            currentAbort = null
            activeRoundHostId = null
            this.activeStreamRunId = null
            this.activeStreamParked = false
            this.activeRunId = null
            this.stopping = false
            this.loading = false
            this.suspended = false
            this.runExpiry = null
            this.busyRun = null
            this.stopIntent = null
            cancelAutoRecovery()
            clearFrontendToolChains()
            clearRecoveryEntries()
            clearRecoveryOperations(this)
            clearPendingToolPartSeqs()
            this.clearCompactingMessages()
            this.clearPreparingRun()
            abandonInFlightFrontendTools()
            abortUiOperations()
            for (const message of this.messages) {
                const expiring = new Set(
                    message.parts
                        .filter((part): part is ToolPart => part.kind === 'tool' && part.requiresAction)
                        .map((part) => part.toolCallId)
                )
                if (message.role === 'assistant' && (message.streaming === true || message.done === false)) {
                    message.streaming = false
                    message.done = true
                    sealTrailingStreamPart(message)
                }
                expireResidueToolParts(message)
                if (expiring.size > 0) {
                    message.parts.forEach((part, index) => {
                        if (part.kind === 'tool' && expiring.has(part.toolCallId) && part.status === 'expired') {
                            message.parts.splice(index, 1, {
                                ...part,
                                decision: undefined,
                                decidedAt: undefined,
                                submittedValues: undefined,
                                reason: null,
                                userTextCode: null,
                                result: null
                            })
                        }
                    })
                    deriveProjections(message)
                }
            }
            this.clearGateSubmissions()
            if (this.identity !== null && this.sessionIdentity !== null) {
                this.cleanupTerminalInteractionState(true)
            } else {
                const form = this.activeForm
                if (form !== null) {
                    this.unsubmittedFormValues[form.toolCallId] = {...form.values}
                }
                this.activeForm = null
                this.queuedForms = []
                this.activeUploadHandoff = null
                this.restoredPendingQueue = []
                this.lastUiEventResult = null
                clearUiAnnouncement()
                this.uiAnnouncement = null
            }
        },

        /**
         * 对话主版本停止：统一收敛运行态与待决交互为只读终态，保留历史镜像/草稿与显式新建入口。
         *
         * <p>不写 sessionStorage、不 purge、不自动新建或重发；仅用户显式新建会话时由
         * `adoptFreshSession()` 复位。
         */
        applyConversationVersionStopped(): void {
            if (this.versionStopped) {
                return
            }
            this.versionStopped = true
            this.sessionExpiryState = 'unknown'
            roundEpoch += 1
            pendingAttachRunId = null
            const transport = currentAbort
            currentAbort = null
            activeRoundHostId = null
            this.activeStreamRunId = null
            this.activeStreamParked = false
            this.activeRunId = null
            this.stopping = false
            this.loading = false
            this.suspended = false
            this.runExpiry = null
            this.busyRun = null
            this.stopIntent = null
            cancelAutoRecovery()
            clearFrontendToolChains()
            clearRecoveryEntries()
            clearRecoveryOperations(this)
            clearPendingToolPartSeqs()
            this.clearCompactingMessages()
            this.clearPreparingRun()
            abandonInFlightFrontendTools()
            abortUiOperations()
            try {
                transport?.abort()
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:conversation-version-abort')
            }
            setNotice(this, 'ai.notice.conversationVersionStopped')
        },

        /**
         * 全部恢复路径共用的单一 store 准入函数（status-first）。
         *
         * <p>已有 sessionId 时先等待版本检查；仅精确的 409 版本码会进入版本停止并阻断后续
         * loadContext/loadHistoryInner/reattach/reconnect/resume。其他 409、503 与网络错误
         * 不得冒充版本停止。
         */
        admitSessionAccess(): boolean | Promise<boolean> {
            if (this.versionStopped) {
                return false
            }
            if (this.sessionId === '') {
                return true
            }
            const probe = (aiApi as { sessionStatus?: unknown }).sessionStatus
            if (typeof probe !== 'function') {
                return true
            }
            return this.checkSessionStatus().then((state) => {
                if (state === 'EXPIRED' || state === 'PURGED') {
                    this.noteSessionExpiredOnce()
                }
                return state !== 'UNSUPPORTED' && !this.versionStopped
            })
        },

        /**
         * 会话发号引导门（Task 4）：**所有** AI 请求在取 `sessionId` 前必须经过这里。
         *
         * <ul>
         * <li>已有会话号 ⇒ 直接返回（刷新恢复 / 已发号）；</li>
         * <li>无身份（未接目录）⇒ 返回 ''，调用方按"无会话"处理，不得发空 id；</li>
         * <li>有身份无会话号 ⇒ `POST /api/ai/session` 发号，同一身份并发只发一次；身份在途被换掉
         *   （令牌/指纹不符）⇒ 丢弃该号，绝不写进新身份；</li>
         * <li>发号失败 ⇒ 返回 '' 并给出可见提示；绝不本地生成、绝不用空 id 兜底。</li>
         * </ul>
         */
        async checkSessionStatus(): Promise<'ALIVE' | 'EXPIRED' | 'PURGED' | 'UNSUPPORTED' | 'UNKNOWN'> {
            if (this.versionStopped) {
                return 'UNSUPPORTED'
            }
            const sessionId = this.sessionId
            if (sessionId === '') {
                return 'ALIVE'
            }
            const probe = (aiApi as { sessionStatus?: (id: string) => Promise<'ALIVE' | 'EXPIRED' | 'PURGED' | 'UNKNOWN'> })
                .sessionStatus
            if (typeof probe !== 'function') {
                return 'UNKNOWN'
            }
            try {
                const state = await probe(sessionId)
                if (state === 'ALIVE') {
                    this.sessionExpiryState = 'alive'
                    // ALIVE：清掉当前会话的去重键，之后的再次过期可以重新提示一次。
                    const identity = this.identity
                    const key = `${sessionId}\0${identity?.tenantId ?? ''}:${identity?.userId ?? ''}`
                    this.sessionExpiryPrompted = this.sessionExpiryPrompted.filter((item) => item !== key && !item.startsWith(`${key}\0`))
                    return state
                }
                if (state === 'PURGED') {
                    this.applySessionExpiry('purged')
                    return state
                }
                if (state === 'EXPIRED') {
                    this.applySessionExpiry('expired')
                    return state
                }
                // 白名单之外的值（含后端未来新增状态）一律未知，不得冒充过期。
                this.sessionExpiryState = 'unknown'
                return 'UNKNOWN'
            } catch (error) {
                if (isConversationVersionUnsupportedError(error)) {
                    this.applyConversationVersionStopped()
                    return 'UNSUPPORTED'
                }
                logCaughtError(error, 'ai:session-status')
                this.sessionExpiryState = 'unknown'
                return 'UNKNOWN'
            }
        },

        /** 换会话/接手后清过期展示状态；只清该会话自己的过期提示，不 blanket 清其他通知。 */
        clearSessionExpiryState(): void {
            this.sessionExpiryState = 'unknown'
            this.sessionExpiryPrompted = []
            if (this.noticeCode === 'ai.notice.sessionExpired' || this.noticeCode === 'ai.notice.sessionPurged') {
                clearNotice(this)
            }
        },

        noteSessionExpiredOnce(): void {
            const identity = this.identity
            const status = this.sessionExpiryState === 'purged' ? 'purged' : 'expired'
            const key = `${this.sessionId}\0${identity?.tenantId ?? ''}:${identity?.userId ?? ''}\0${status}`
            if (this.sessionExpiryPrompted.includes(key)) {
                return
            }
            if (this.sessionExpiryPrompted.length >= 32) {
                this.sessionExpiryPrompted.shift()
            }
            this.sessionExpiryPrompted.push(key)
            setNotice(this, status === 'purged' ? 'ai.notice.sessionPurged' : 'ai.notice.sessionExpired')
        },

        async ensureSession(): Promise<string> {
            const entryEpoch = sessionEpoch
            if (this.sessionId !== '') {
                const ownership = this.ensureTabOwnership()
                if (ownership !== null) {
                    await ownership
                }
                if (this.sessionId === '' || entryEpoch !== sessionEpoch) {
                    return ''
                }
                // 已有号即视为恢复：清掉上一次失败态/失败通知（如切回有指针的身份后）。
                if (this.sessionIssueFailed) {
                    this.sessionIssueFailed = false
                    if (this.noticeCode === 'ai.notice.sessionIssueFailed') {
                        clearNotice(this)
                    }
                }
                return this.sessionId
            }
            // 目录仍在加载时等它落定（面板不再为目录请求阻塞所有权判定/历史恢复）。
            // 只在"无身份"时等；`enterIdentity` 内部调用本方法时身份已落定，不会自等。
            if (this.identity === null && this.directoryStatus === 'loading' && directoryGate !== null) {
                await directoryGate
                if (entryEpoch !== sessionEpoch) {
                    return ''
                }
                // 等待期间目录落定可能已经完成发号（`enterIdentity` 的发号在目录门内）—— 直接复用。
                if (this.sessionId !== '') {
                    return this.sessionId
                }
            }
            const identity = this.identity
            if (identity === null) {
                return ''
            }
            const fingerprint = identityFingerprint(identity)
            if (sessionGate !== null && sessionGateFingerprint === fingerprint) {
                return sessionGate
            }
            const issue = aiApi.createSession
            if (typeof issue !== 'function') {
                return ''
            }
            const token = ++sessionGateToken
            const task = (async (): Promise<string> => {
                let issued = ''
                try {
                    // 会话号唯一来源 = `createSession()` 返回的十进制字符串。
                    issued = normalizeSessionId(await issue())
                } catch (firstError) {
                    logCaughtError(firstError, 'ai:session-issue:first-attempt')
                    if (token !== sessionGateToken || entryEpoch !== sessionEpoch || !isSameIdentity(this.identity, identity)) {
                        return ''
                    }
                    try {
                        issued = normalizeSessionId(await issue())
                    } catch (error) {
                        logCaughtError(error, 'ai:session-issue:retry')
                        if (token === sessionGateToken && entryEpoch === sessionEpoch && isSameIdentity(this.identity, identity)) {
                            this.sessionIssueFailed = true
                            setNotice(this, 'ai.notice.sessionIssueFailed')
                        }
                        return ''
                    }
                }
                if (issued === '' || token !== sessionGateToken || entryEpoch !== sessionEpoch || !isSameIdentity(this.identity, identity)) {
                    return ''
                }
                this.sessionIssueFailed = false
                // 重试成功后清掉上一次失败留下的单槽通知（否则横幅消失但红字还挂着）。
                if (this.noticeCode === 'ai.notice.sessionIssueFailed') {
                    clearNotice(this)
                }
                this.sessionIdentity = identity
                inheritPendingComposerDraftOnFirstIssue(this, issued)
                this.sessionId = issued
                this.sessionRestoredFromStorage = false
                try {
                    sessionStorage.setItem(sessionIdStorageKey(identity), issued)
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:11155')
                    // 隐私模式/配额：本页签内存态照常使用（刷新后重新发号）
                }
                // 发号成功 = 本页签自己的**新会话** ⇒ 在这里**统一**补齐所有权
                // （只探一次、只 claim 一次；enterIdentity / 发号重试等入口不再各自补探）：
                // 启动期（角色仍 unknown）先补一次判定（绑定生命周期 / 识别复制页签，判定内部会认领）；
                // 其余情形（复制页签/切换/新建对话的发号重试成功）直接认领新号 —— 不能停在
                // 'duplicate' / 无锁，否则别的页签会把本页签的新会话当"空白副本"接手。
                // 无 Web Locks 的环境由认领口置 'unsupported'，**不得冒充 owner**。
                if (this.tabOwnership === 'unknown') {
                    const pending = this.ensureTabOwnership()
                    if (pending !== null) {
                        await pending
                    }
                } else {
                    await this.claimSessionOwnership(issued)
                }
                return issued
            })()
            sessionGate = task
            sessionGateFingerprint = fingerprint
            try {
                return await task
            } finally {
                if (sessionGate === task) {
                    sessionGate = null
                    sessionGateFingerprint = null
                }
            }
        },

        /**
         * RC-4：会话本地重置 —— 换新 id + 清屏 + 复位轮次/挂起/时钟，**不碰后端**。
         *
         * 抽取自「新建对话」（`resetSession`）：复制页签判定（`ensureTabOwnership`）与用户新建对话
         * 走**同一段**本地重置，差别只在后端收尾 —— 复制页签**不得**删旧会话的后端记忆
         * （那是原页签的会话），故本段独立出来只管本页签。
         */
        adoptFreshSession(options: {
            keepMirror?: boolean
            keepSessionPointer?: boolean
            keepActiveStream?: boolean
            clearTaskSessions?: boolean
            keepOwnLock?: boolean
            keepNavigationCompletion?: boolean
            keepStopping?: boolean
        } = {}): string {
            const oldSessionId = this.sessionId
            const oldIdentity = this.sessionIdentity
            sessionEpoch += 1
            ownershipProbe = null
            this.pendingCreatedTask = null
            // 换会话/身份切换/新建对话/复制页签/手动切任务 ⇒ 旧待补切记录失效（刷新前不复活）；
            // AI 补切完成路径自身传 keepNavigationCompletion，await 后由 guard 重核路由/代次。
            if (options.keepNavigationCompletion !== true) {
                useWorkspaceStore().clearPendingAiTaskNavigation()
            }
            if (options.clearTaskSessions) {
                this.taskSessions = {}
                clearPersistedTaskSessions(oldIdentity ?? this.identity)
            }
            const restartWorkspaceSync = workspaceSyncStarted
            if (restartWorkspaceSync) {
                this.stopWorkspaceSync()
            }
            // 收口（③）：换 id 前只释放**本页签文档持有、且属于旧会话**的锁 —— 否则新会话的锁随后
            // 覆盖 `heldLock`，旧锁的释放句柄丢失，会一直占着到文档销毁（别的页签探活被误判"原页签还在"）。
            // 不广播 `released`：旧会话可能已被本页签销毁（新建对话），邀请别人接手只会接到一个空壳。
            if (options.keepOwnLock !== true) {
                releaseOwnLock(oldSessionId, oldIdentity)
            }
            // 待接手的让渡属于"上一身份"，换会话即作废
            cancelPendingTakeover()
            // F7：换会话 = 本页签换了会话意图 ⇒ 复制来源的接手资格、以及"等待收回"的返回意向一并作废。
            clearHandoffOrigin()
            clearReturnIntentPending()
            // 换会话 = 真正换轮：旧会话"正在接管但未登记"的 run 不再属于当前轮（问题2）。
            pendingAttachRunId = null
            // 换会话 = 真正换轮 —— 旧会话在途的前端工具结局不得写进新会话
            roundEpoch += 1
            // B2：旧会话排队中的工具随会话作废（判据见 `enqueueFrontendTool`）
            clearFrontendToolChains()
            clearRecoveryEntries()
            // 换会话 = 选择同步的会话作用域已结束：旧代次不得再驱动新会话的镜像。
            clearSelectionSyncFences()
            // 历史占位账属于旧会话的段：换会话即清，跨会话不得撞 toolCallId。
            historyPlaceholderStatusIds.clear()
            pendingReviewSyncs.clear()
            reviewSyncRequested.clear()
            // 旧会话的快照串行队列不得落进新会话
            this.restoredPendingQueue = []
            /**
             * R5①（issue#5）：默认先中止在跑的轮次 —— 否则 loading 不复位（输入区一直禁用到流结束），
             * 且后续帧会写进**已清空**的 messages（按 assistantId 找不到宿主 ⇒ 孤儿消息/孤儿帧）。
             *
             * <p>keepActiveStream 任务切换例外：只清理当前面板代次，不主动中止旧会话传输；
             * 旧后端轮继续独立运行，旧帧由 roundEpoch/currentAbort/sessionId 守卫丢弃。
             * 另一例外 = 这条传输上挂着**start 之前停止**的意向：它是唯一能等到被停轮
             * runId 的通道 —— 此时不 abort，改成"只取消"：旧轮 start 到达后按**旧身份**补 cancel，
             * 且不把旧 run 的 stoppedRunId/镜像/繁忙态写进新身份会话。切换本身仍同步完成，不等待它。
             */
            // 本会话所有 pre-start 停止意向转"只取消"（不只是 currentAbort 那条）：
            // 任意一条旧传输稍后收到 start，都只能按旧身份取消，绝不写新会话的 stoppedRunId/镜像。
            markSessionStopIntentsCancelOnly(oldSessionId === '' ? null : oldSessionId, oldIdentity)
            const abortingTransport = currentAbort
            if (options.keepActiveStream === true) {
                // 任务切换：只清理当前面板代次，不主动中止旧会话传输；旧帧由
                // roundEpoch/sessionId/currentAbort 守卫丢弃，旧后端轮继续独立运行。
            } else if (abortingTransport !== null && pendingStopIntents.has(abortingTransport)) {
                // 保留传输等旧轮 start；consumed/cancelOnly 由 send 的帧入口拦截，不写新现场。
            } else {
                try {
                    abortingTransport?.abort()
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:11240')
                    // 忽略：中止失败不影响重置
                }
            }
            currentAbort = null
            activeRoundHostId = null
            this.loading = false
            /**
             * 换 id 的口径：**不生成**，置 ''，等 `ensureSession()` 向后端发号。
             * 前端没有任何"本地造会话号"的分支 —— 身份模式与无身份模式都一视同仁。
             * 这里必须同时清 `this.sessionId`：只写 sessionStorage 会让 `send` 仍带旧 id 请求，
             * "新建对话"实际继承旧会话的服务端记忆。
             */
            const nextId = ''
            const scopeIdentity = this.identity
            try {
                // 旧镜像按**旧身份**键删。`keepMirror` 只剩"启动补入"那条恢复入口用（指针还在、
                // 会话可恢复 ⇒ 镜像必须留着给 `loadHistory` 读）；用户身份切换/新建对话/接管一律删。
                if (!options.keepMirror && oldSessionId !== '' && oldIdentity !== null) {
                    sessionStorage.removeItem(mirrorStorageKey(oldSessionId, oldIdentity))
                }
                // 会话指针：普通换会话（新建对话/410/复制页签）与用户身份切换都要抹掉，避免刷新复活旧会话；
                // 只有启动补入（keepSessionPointer：目录首次落身份）保留指针，按它恢复原会话。
                if (!options.keepSessionPointer && scopeIdentity !== null) {
                    sessionStorage.removeItem(sessionIdStorageKey(scopeIdentity))
                }
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:11266')
                // 隐私模式/配额：持久化失败不阻断本次重置（本页签内照常换 id）
            }
            // 发号令牌递增：在途的旧发号回包一律作废（不得写进这次换出来的会话）。
            sessionGateToken += 1
            sessionGate = null
            sessionGateFingerprint = null
            this.sessionId = nextId
            this.sessionIdentity = scopeIdentity
            // 换会话/换身份 ⇒ 上一次发号失败的结论不带走（新窗口重新判定）。
            this.sessionIssueFailed = false
            this.sessionRestoredFromStorage = false
            this.messages = []
            this.unsubmittedFormValues = {}
            this.clearSessionExpiryState()
            this.versionStopped = false
            this.composerDraftOwnerKey = null
            ensureComposerDraftOwner(this)
            this.activeRunId = null
            // B2：帧序号锚点属于旧会话的旧 run —— 换会话即清（否则长会话里 runId→seq 只增不减）
            this.runSeq = {}
            clearPendingToolPartSeqs()
            // AR-10：运行态寿命锚点属于旧会话/旧轮 —— 不带走（卡面寿命只对本轮成立）
            this.runExpiry = null
            clearNotice(this)
            if (options.keepStopping !== true) {
                this.stopping = false
            }
            this.poolSaturated = null
            this.suspended = false
            // 恢复失败现场 / 恢复缺口 / 409 手动入口都属于旧会话 —— 一律不带走
            this.manualRecovery = null
            this.historyError = null
            this.currentError = null
            this.recoveryGap = null
            this.busyRun = null
            // M08 / O02：连接登记位与"已停止的那一轮"同属旧会话现场，不带走
            this.activeStreamRunId = null
            this.activeStreamParked = false
            this.stoppedRunId = null
            // 停止闭环：clientRequestId 关联同属旧会话现场（后端映射仍按旧会话 TTL/销毁清理）。
            this.clearClientRequestRound()
            // 停止意向指针同属旧会话现场。**但**模块级 Map 里属于旧会话的条目会保留并
            // 转为"只取消"（问题2）：旧轮 start 到达后仍按旧身份补 cancel，且绝不写新会话现场。
            this.stopIntent = null
            // M08-R2：驱动所有权/预算同样是旧会话现场
            this.forgetRunStreamDrive()
            // 自动恢复的排期与预算同属旧会话现场（不得把旧会话的轮接进新会话）
            cancelAutoRecovery()
            clearTerminalHistoryState(oldSessionId)
            // 旧会话指针已抹掉（keepSessionPointer=false ⇒ 本页签不会再恢复该会话）：
            // 回收按 sessionId 累积的历史/上下文请求代次，避免长页签每次换会话都留一条永不删除的键。
            // keepSessionPointer 的启动补入仍可能恢复旧会话，保留其代次以防旧在途响应与
            // 新请求同代次（ABA）。
            if (!options.keepSessionPointer && oldSessionId !== '') {
                historyRequestGenerations.delete(oldSessionId)
                contextRequestGenerations.delete(oldSessionId)
            }
            this.autoRecoveryUsed = {}
            clearRecoveryOperations(this)
            // ui_event 回执 / 上一轮结局都是**上一会话的现场** ——
            // 不清会让新会话第一条无害通知被旧轮 error 染红（通知级别本身已随写入落 `noticeSeverity`）。
            this.lastUiEventResult = null
            this.lastRoundOutcome = 'ok'
            this.dropActiveForm()
            // AI 可视可操作：高亮 / 播报 / 上传交接随会话收口
            // （resetUiSurfaces 的调用出口是会话切换与页面重置两处）
            this.resetUiSurfaces()
            // 提交在途态随会话清空（防跨会话串味）
            this.clearGateSubmissions()
            // 批4④ A5'/D4：折叠展开态随会话清空（防跨会话串味；会话内内存态，不进镜像）
            this.expandedBlocks = {}
            // 轮次级标志一并复位：新会话不该继承上一轮的停止/断流事实（骨架屏见 historyLoaded）
            this.stopped = false
            this.streamInterrupted = false
            // 上下文专项批①：占用摘要随会话清空（跨会话串味 = 拿上一会话的 84k 配新会话）
            this.contextUsage = null
            // 分页：窗口/事件/在途标记随会话清空（新会话的首屏由它自己的 /history 建立）
            this.historyHasMore = false
            this.historyOffset = 0
            this.historyTotal = 0
            this.historyPageLoading = false
            this.historyEvents = []
            this.historyWindowEntries = markRaw([])
            this.historyNextCursor = null
            this.historyRevision = ''
            this.lastCommittedCompactionEventId = null
            // B4：压缩过程态是消息级内存态，跨会话不带走
            this.clearCompactingMessages()
            this.clearPreparingRun()
            // 换会话 = 旧草稿全部失去引用 ⇒ 按 draft 前缀清孤儿键
            // （活动/排队表单已在上面的 dropActiveForm 收口；禁止整份 sessionStorage.clear()）。
            // 身份切换也走这里（`enterIdentity(forceNewSession)` 不再传 keepMirror）——
            // 旧身份前缀下的孤儿表单草稿随实际切换清掉，不在浏览器里留不可达的残值。
            if (!options.keepMirror) {
                this.pruneOrphanFormDrafts()
            }
            this.historyLoaded = true
            if (restartWorkspaceSync) {
                this.startWorkspaceSync()
            }
            return nextId
        },

        /** 登记 create_task（或界面新建任务）在当前会话中刚创建的任务，供绑定新任务时保留当前会话。 */
        recordCreatedTaskForBinding(taskId: number | string): void {
            const id = toTaskIdText(taskId)
            const identity = this.sessionIdentity
            if (id === null || this.sessionId === '' || identity === null) {
                return
            }
            this.pendingCreatedTask = {
                taskId: id,
                sessionId: this.sessionId,
                identityFingerprint: identityFingerprint(identity)
            }
        },

        /** create_task 成功结果的结构化 taskId（tool_result.target.taskId）登记为创建来源。 */
        recordCreatedTaskFromToolResult(frame: Extract<SseFrame, { type: 'tool_result' }>): void {
            if (frame.name !== 'create_task' || frame.outcome !== 'ok') {
                return
            }
            const taskId = toTaskIdText(frame.target?.taskId)
            if (taskId !== null) {
                this.recordCreatedTaskForBinding(taskId)
            }
        },

        /** 移除指向指定旧会话的全部任务映射（新建对话/purge 后旧会话不可再被作为任务恢复目标）。 */
        clearTaskSessionMappingsForSession(sessionId: string): void {
            if (sessionId === '') {
                return
            }
            const next: Record<string, string> = {}
            for (const [key, mapped] of Object.entries(this.taskSessions)) {
                if (mapped !== sessionId) {
                    next[key] = mapped
                }
            }
            this.taskSessions = next
            persistTaskSessions(this.sessionIdentity, next)
        },

        /** 写入任务→会话映射；同一会话不得同时映射多个任务（create_task 接管旧会话时移除旧任务映射）。 */
        bindTaskSessionMapping(taskId: string, sessionId: string, identity: AiIdentity): void {
            const key = taskSessionKey(identity, taskId)
            const next: Record<string, string> = {}
            for (const [existingKey, existingSession] of Object.entries(this.taskSessions)) {
                if (existingSession === sessionId && existingKey !== key) {
                    continue
                }
                next[existingKey] = existingSession
            }
            next[key] = sessionId
            this.taskSessions = next
            persistTaskSessions(identity, next)
        },

        /** 移除某个目标任务映射（内存无键也必须清理持久化条目，避免坏映射残留）。 */
        removeTaskSessionMapping(taskId: string, identity: AiIdentity): void {
            const key = taskSessionKey(identity, taskId)
            const next: Record<string, string> = {...this.taskSessions}
            delete next[key]
            this.taskSessions = next
            persistTaskSessions(identity, next)
        },

        /** 当前会话是否已属于同身份下另一个非空任务（A→null→B 时必须切换任务会话）。 */
        isCurrentSessionBoundToOtherTask(target: string, identity: AiIdentity): boolean {
            const current = this.sessionId
            if (current === '') {
                return false
            }
            const prefix = `${identityFingerprint(identity)}\u0000`
            const targetKey = taskSessionKey(identity, target)
            return Object.entries(this.taskSessions).some(([key, session]) => session === current
                && key !== targetKey && key.startsWith(prefix))
        },

        /** 保留当前会话（首次绑定/同任务/create_task）：只确保真实会话号并写入映射。 */
        async getOrBindCurrentTaskSession(target: string, identity: AiIdentity, op: number): Promise<boolean> {
            const sid = await this.ensureSession()
            if (op !== this.taskSessionOp || sid === '' || this.sessionId !== sid
                || !isSameIdentity(this.sessionIdentity, identity)) {
                return false
            }
            this.bindTaskSessionMapping(target, sid, identity)
            this.sessionRestoredFromStorage = false
            return true
        },

        /** 为不同任务创建全新空会话：不 abort 旧传输、保留旧镜像/草稿/草稿表单，sessionId 置空后真实发号。 */
        async getOrCreateFreshTaskSession(
            target: string,
            identity: AiIdentity,
            op: number,
            guard?: () => boolean,
            keepNavigationCompletion = false,
            keepStopping = false
        ): Promise<boolean> {
            this.adoptFreshSession({
                keepActiveStream: true,
                keepMirror: true,
                keepNavigationCompletion,
                keepStopping
            })
            const epoch = sessionEpoch
            const sid = await this.ensureSession()
            if (op !== this.taskSessionOp || sessionEpoch !== epoch || sid === '' || this.sessionId !== sid
                || !isSameIdentity(this.sessionIdentity, identity)) {
                return false
            }
            if (guard !== undefined && !guard()) {
                this.discardUnboundNavigationSession(sid, identity)
                return false
            }
            this.bindTaskSessionMapping(target, sid, identity)
            this.sessionRestoredFromStorage = false
            return true
        },

        /** 异步补切在 await 后条件不符时丢弃已发号但未绑定目标的会话（不形成迟到 B 切换/映射）。 */
        discardUnboundNavigationSession(sessionId: string, identity: AiIdentity): void {
            releaseOwnLock(sessionId, identity)
            if (this.sessionId === sessionId) {
                this.sessionId = ''
                this.sessionIdentity = identity
            }
            try {
                sessionStorage.removeItem(sessionIdStorageKey(identity))
            } catch (error) {
                logCaughtError(error, 'stores/ai.ts:nav-discard-session')
            }
        },

        /** 切回旧任务：先探活确认所有权，再走既有 loadHistory 恢复；探活失败按新会话处理（不强行恢复）。 */
        async getOrRestoreTaskSession(
            target: string,
            mapped: string,
            identity: AiIdentity,
            op: number,
            guard?: () => boolean,
            keepNavigationCompletion = false,
            keepStopping = false
        ): Promise<boolean> {
            const currentSessionId = this.sessionId
            const sourceBoundToOther = currentSessionId === mapped && this.sessionIdentity !== null
                && isSameIdentity(this.sessionIdentity, identity)
                && this.isCurrentSessionBoundToOtherTask(target, identity)
            if (sourceBoundToOther) {
                // 不允许把当前源会话（已属于另一任务）的残留映射当作目标任务会话。
                this.removeTaskSessionMapping(target, identity)
                return await this.getOrCreateFreshTaskSession(target, identity, op, guard, keepNavigationCompletion,
                    keepStopping)
            }
            const keepMappedLock = currentSessionId === mapped && this.sessionIdentity !== null
                && isSameIdentity(this.sessionIdentity, identity)
            this.adoptFreshSession({
                keepActiveStream: true,
                keepMirror: true,
                keepOwnLock: keepMappedLock,
                keepNavigationCompletion,
                keepStopping
            })
            const epoch = sessionEpoch
            const verdict = await probeSessionLock(mapped, identity)
            if (op !== this.taskSessionOp || sessionEpoch !== epoch || !isSameIdentity(this.sessionIdentity, identity)) {
                if (verdict === 'granted') {
                    releaseOwnLock(mapped, identity)
                }
                return false
            }
            if (verdict !== 'granted') {
                if (keepMappedLock) {
                    releaseOwnLock(mapped, identity)
                }
                // 归属失效（被其他页签持有/探测不可用）：删除映射并走既有新会话分支。
                this.removeTaskSessionMapping(target, identity)
                return await this.getOrCreateFreshTaskSession(target, identity, op, guard, keepNavigationCompletion,
                    keepStopping)
            }
            if (guard !== undefined && !guard()) {
                releaseOwnLock(mapped, identity)
                return false
            }
            this.sessionId = mapped
            const mappedSessionForGuard = mapped
            this.sessionIdentity = identity
            this.sessionIssueFailed = false
            if (this.noticeCode === 'ai.notice.sessionIssueFailed') {
                clearNotice(this)
            }
            persistSessionPointer(mapped, identity)
            this.tabOwnership = 'owner'
            ownedSessionId = mapped
            postOwnership('claim', mapped, identity)
            this.sessionRestoredFromStorage = false
            await this.loadHistory()
            if (op !== this.taskSessionOp || this.sessionId !== mapped) {
                return false
            }
            if (guard !== undefined && !guard()) {
                this.discardUnboundNavigationSession(mappedSessionForGuard, identity)
                return false
            }
            if (isTaskSessionExpiredError(this.historyError)) {
                // 410 SESSION_PURGED / SESSION_EXPIRED：旧会话失效 ⇒ 删除映射并走既有新会话分支。
                this.removeTaskSessionMapping(target, identity)
                return await this.getOrCreateFreshTaskSession(target, identity, op, guard, keepNavigationCompletion,
                    keepStopping)
            }
            // 探活/历史/补切 guard 全部通过后才写映射（此前迟到操作不得落映射）。
            this.bindTaskSessionMapping(target, mapped, identity)
            return true
        },

        /**
         * 任务级业务会话入口（有效绑定成功后调用）：
         * 已有映射 → 探活后恢复；create_task/同任务/null 首次 → 保留当前会话；
         * 不同非空任务或 A→null→B → 新建空会话；刷新后无映射且无法证明归属 → 新会话。
         * 真实发号失败返回 false 并保持 sessionId 为空（不静默回退旧会话）。
         */
        async startTaskSession(
            taskId: number | string,
            previousTaskId?: string | null,
            navigationToolCallId: string | null = null
        ): Promise<boolean> {
            const target = toTaskIdText(taskId)
            const identityAtEntry = this.sessionIdentity
            const identity = this.identity
            if (target === null || identity === null || identityAtEntry === null
                || !isSameIdentity(identity, identityAtEntry)) {
                return false
            }
            const workspaceTaskId = toTaskIdText(useWorkspaceStore().taskId)
            const previous = previousTaskId === undefined
                ? (workspaceTaskId === target ? null : workspaceTaskId)
                : toTaskIdText(previousTaskId)
            const op = this.taskSessionOp + 1
            this.taskSessionOp = op
            const workspace = useWorkspaceStore()
            const marker = this.pendingCreatedTask
            const createdHere = marker !== null && marker.taskId === target
                && marker.sessionId !== '' && marker.sessionId === this.sessionId
                && marker.identityFingerprint === identityFingerprint(identity)
            if (createdHere) {
                // create_task 后同 run 的 navigate_to 属于创建流程本身：保留当前会话并消费本次待补切记录，
                // 不得按跨任务 deferral 暂缓，否则终态补切会为新建任务另开空白会话。
                this.pendingCreatedTask = null
                workspace.clearPendingAiTaskNavigation()
                return await this.getOrBindCurrentTaskSession(target, identity, op)
            }
            this.pendingCreatedTask = null
            if (workspace.isTaskSessionDeferredForPendingAiNavigation({
                identityFingerprint: identityFingerprint(identity),
                sourceSessionId: this.sessionId,
                targetTaskId: target,
                activeRunId: this.activeRunId,
                toolCallId: navigationToolCallId ?? ''
            })) {
                // AI 导航：旧 run 未终态时暂缓切会话（保留旧会话完成回灌/后续工具；不写目标任务映射）。
                return true
            }
            const key = taskSessionKey(identity, target)
            const mapped = this.taskSessions[key] ?? readPersistedTaskSessions(identity)[key]
            if (mapped !== undefined) {
                if (mapped === this.sessionId && this.sessionId !== '') {
                    const boundToOther = this.isCurrentSessionBoundToOtherTask(target, identity)
                    const previousIsOther = previous !== null && previous !== target
                    if (boundToOther || (previousIsOther && !this.sessionRestoredFromStorage)) {
                        // 残留映射指向当前源会话（如 B→A）：不得接受，删除映射并新建独立会话。
                        this.removeTaskSessionMapping(target, identity)
                        return await this.getOrCreateFreshTaskSession(target, identity, op)
                    }
                    if (!this.sessionRestoredFromStorage) {
                        this.bindTaskSessionMapping(target, mapped, identity)
                        return true
                    }
                }
                return await this.getOrRestoreTaskSession(target, mapped, identity, op)
            }
            // 刷新后恢复出来的指针无法证明属于当前任务（包括同 URL 刷新）：按新会话处理。
            if (this.sessionId !== '' && this.sessionRestoredFromStorage) {
                return await this.getOrCreateFreshTaskSession(target, identity, op)
            }
            if (previous !== null && previous === target) {
                return await this.getOrBindCurrentTaskSession(target, identity, op)
            }
            if (previous !== null && previous !== target) {
                return await this.getOrCreateFreshTaskSession(target, identity, op)
            }
            if (this.isCurrentSessionBoundToOtherTask(target, identity)) {
                return await this.getOrCreateFreshTaskSession(target, identity, op)
            }
            return await this.getOrBindCurrentTaskSession(target, identity, op)
        },

        /**
         * AI 导航终态后的一次性补切：目标任务已有独立会话则探活恢复；否则新建独立会话。
         * 旧源会话不得被借作目标任务会话（不写 B→A 映射）；发号失败保留既有失败态且不重试。
         */
        async completePendingAiTaskNavigation(targetTaskId: string, keepStopping = false): Promise<boolean> {
            const target = toTaskIdText(targetTaskId)
            const workspace = useWorkspaceStore()
            const completion = workspace.aiTaskNavigationCompletion
            const completionGeneration = target !== null && completion !== null
                && completion.targetTaskId === target
                ? completion.navigationGeneration
                : null
            try {
                const identityAtEntry = this.sessionIdentity
                const identity = this.identity
                if (target === null || identity === null || identityAtEntry === null
                    || !isSameIdentity(identity, identityAtEntry)) {
                    return false
                }
                const guard = (): boolean =>
                    completionGeneration !== null
                    && workspace.isAiTaskNavigationCompletionCurrent(target, completionGeneration)
                    && currentRouteTaskId() === target
                if (!guard()) {
                    return false
                }
                const op = this.taskSessionOp + 1
                this.taskSessionOp = op
                const key = taskSessionKey(identity, target)
                let mapped: string | undefined = this.taskSessions[key] ?? readPersistedTaskSessions(identity)[key]
                if (mapped === this.sessionId && mapped !== '') {
                    this.removeTaskSessionMapping(target, identity)
                    mapped = undefined
                }
                return mapped !== undefined
                    ? await this.getOrRestoreTaskSession(target, mapped, identity, op, guard, true, keepStopping)
                    : await this.getOrCreateFreshTaskSession(target, identity, op, guard, true, keepStopping)
            } finally {
                if (target !== null && completionGeneration !== null) {
                    workspace.finishAiTaskNavigationCompletion(target, completionGeneration)
                }
            }
        },

        /** done/error（含取消）收口完成后调用：条件全匹配才补切一次，否则只作废旧记录。 */
        settlePendingAiTaskNavigationAfterTerminal(runId: string | null,
            options: { keepStopping?: boolean } = {}): Promise<void> {
            if (runId === null || runId === '') {
                return Promise.resolve()
            }
            const identity = this.sessionIdentity
            if (identity === null) {
                return Promise.resolve()
            }
            const workspace = useWorkspaceStore()
            const pending = workspace.pendingAiTaskNavigation
            if (pending !== null) {
                const terminalIsOld = this.activeRunId !== null && runId !== this.activeRunId
                if (terminalIsOld) {
                    // 迟到旧轮终态：只作废属于旧 run 的记录，不切当前新轮；较新 active run 的记录保留。
                    if (pending.runId === runId || pending.runId !== this.activeRunId) {
                        workspace.clearPendingAiTaskNavigation()
                    }
                    return Promise.resolve()
                }
                if (pending.runId !== runId) {
                    // 当前 run 的终态到达：异 run 旧记录（例如上一轮残留）直接作废。
                    workspace.clearPendingAiTaskNavigation()
                    return Promise.resolve()
                }
            }
            const target = workspace.consumePendingAiTaskNavigationForTerminal({
                identityFingerprint: identityFingerprint(identity),
                sourceSessionId: this.sessionId,
                runId,
                routeTaskId: currentRouteTaskId()
            })
            if (target === null) {
                return Promise.resolve()
            }
            const task = this.completePendingAiTaskNavigation(target, options.keepStopping === true)
                .then(() => undefined)
                .catch((error: unknown) => {
                    logCaughtError(error, 'stores/ai.ts:complete-pending-navigation')
                })
            aiTaskNavigationCompletionTask = task
            void task.finally(() => {
                if (aiTaskNavigationCompletionTask === task) {
                    aiTaskNavigationCompletionTask = null
                }
            })
            return task
        },

        /**
         * RC-4：解析本页签的会话所有权（三层握手入口，面板挂载时调用一次）。
         *
         * - **原页签**（锁到手）⇒ 沿用会话 id，广播 `claim`；
         * - **环境无 Web Locks**（旧浏览器 / jsdom）⇒ 'unsupported'，按**恢复**处理（保守）：
         *   这一段**同步**收口并返回 `null` —— 调用方（面板 onMounted）不必为一次空判定多等
         *   一个 microtask，既有挂载时序一格不动；
         * - **复制页签**（锁被原页签持有）⇒ 对本页签整份 `sessionStorage` 清**一次**（继承的会话镜像、
         *   未提交表单草稿、业务页签键都不带走；`localStorage` 不动），随后 `adoptFreshSession()` 起
         *   新会话 + 轮换 pageId：**不接管**原会话、**不删**原会话的后端记忆；复制提示保持静默；
         *   同时记下**复制来源会话**（接手资格），让渡监听随之装上（原页签关闭后由
         *   `onOwnershipMessage` 按资格 + 锁决定是否接手）；
         * - **慢重载回来的原页签**（带着 `pagehide` 写下的返回意向、锁却已被副本接手）⇒ 角色降级为
         *   'duplicate'：**不清会话、不清屏、不轮换 pageId、不认领锁**；同时把**返回意向随 `claim`
         *   广播出去**（F1）—— 接管方若仍是空白就静默让回，本页签收到让回后重新认领（不靠宽限）。
         *
         * 幂等：判定过一次（角色非 'unknown'）即不再重复探活。
         *
         * @returns 需要等待的判定 promise；`null` = 已同步判定完（无锁能力），调用方无需 await
         */
        ensureTabOwnership(): Promise<void> | null {
            if (this.tabOwnership !== 'unknown') {
                return null
            }
            // 只有同会话、同代次可并入；旧探活不得替新会话作决定。
            if (ownershipProbe?.sessionId === this.sessionId && ownershipProbe.epoch === sessionEpoch) {
                return ownershipProbe.task
            }
            // 没有后端发号的会话时没有可判/可认领的锁（空 id 不参与所有权判定）。
            // 发号成功后 `ensureSession()` 会再调一次本方法补判。
            if (this.sessionId === '') {
                return null
            }
            // 生命周期监听只绑一次，回调里的 store 面取**最近一次**判定的实例（pinia 可能被换掉）
            tabStore = this
            // 上一身份的待接手一律作废（重新判定角色 = 从头谈）
            cancelPendingTakeover()
            ensurePageId()
            openOwnershipChannel((message) => this.onOwnershipMessage(message))
            bindOwnershipLifecycle()
            if (!lockManager()) {
                this.tabOwnership = 'unsupported'
                return null
            }
            const sid = this.sessionId
            const epochAtEntry = sessionEpoch
            // 判定/认领/广播都按**入口捕获**的会话身份（探活是异步的，期间身份可能被切走）。
            const identityAtEntry = this.sessionIdentity
            // 返回意向一次性消费：无论这次判成 owner 还是 duplicate，都不能留到下一次刷新
            const returning = canTakeReturnIntent(sid)
            const task = (async (): Promise<void> => {
                const role = await resolveTabOwnership(sid, identityAtEntry)
                if (this.sessionId !== sid || epochAtEntry !== sessionEpoch) {
                    // 探活在途期间会话已被换掉（新建对话 / 让渡）：不为旧会话落任何角色
                    return
                }
                this.tabOwnership = role
                if (role === 'owner') {
                    claimOwnerSession(sid, this.sessionIdentity)
                    return
                }
                if (role === 'duplicate') {
                    if (returning) {
                        claimReturningSession(sid, identityAtEntry)
                        return
                    }
                    await prepareDuplicatedTab(
                        this.identity,
                        sid,
                        identityAtEntry,
                        () => this.adoptFreshSession({ clearTaskSessions: true }),
                        async () => {
                            await this.ensureSession()
                        }
                    )
                }
            })()
            const tracked = task.finally(() => {
                if (ownershipProbe?.task === tracked) {
                    ownershipProbe = null
                }
            })
            ownershipProbe = {sessionId: sid, epoch: epochAtEntry, task: tracked}
            return tracked
        },

        /**
         * RC-4 ④：`pageshow` 后的有界重认领 / 降级（bfcache 恢复时角色可能已过期）。
         *
         * <p>只在"本页签自认 owner"时动作，且以锁为唯一裁决（`resolveTabOwnership` 限次重试）：
         * 锁仍归我 ⇒ 重新广播 `claim`（别的页签此间可能已把本页签当"离开"）；锁已归别人 ⇒ 角色降级为
         * 'duplicate' 并**停止自认 owner**（不再广播 claim），但**不清会话、不清屏** ——
         * bfcache 恢复不是"新建对话"，清屏会把用户刚恢复的记录抹掉。
         *
         * <p>取舍：账本里的 `heldLock` 无法证明浏览器在冻结期间是否仍替我们持锁（自持锁的
         * `ifAvailable` 探活会短路成 granted），所以这里**先释放、再真探**。释放到重新认领之间有一个
         * 微任务级窗口：真有别的页签在此刻抢先，它按锁就是新 owner，本页签降级 —— 这正是"以锁为准"，
         * 比"两个页签同时自认 owner"安全。
         */
        async revalidateTabOwnership(): Promise<void> {
            const sid = this.sessionId
            if (sid === null || this.tabOwnership !== 'owner' || ownedSessionId !== sid) {
                return
            }
            // bfcache 冻结期间浏览器可能已经释放了本页签的锁，而账本里的 `heldLock` 仍是旧引用
            // （自持锁的 ifAvailable 探活会因短路而谎报 granted）⇒ 先扔掉账本、再**真**探一次。
            // 仍然空闲 ⇒ 锁还是我们的（重新认领）；已被别人拿走 ⇒ 对方就是新 owner（降级）。
            releaseSessionLock()
            const identityAtEntry = this.sessionIdentity
            const role = await resolveTabOwnership(sid, identityAtEntry)
            // 探活在途期间现场已变（换会话 / 已降级）⇒ 不落任何结论
            if (this.sessionId !== sid || this.tabOwnership !== 'owner') {
                return
            }
            if (role === 'owner') {
                ownedSessionId = sid
                postOwnership('claim', sid, this.sessionIdentity)
                return
            }
            if (role === 'duplicate') {
                this.tabOwnership = 'duplicate'
                cancelPendingTakeover()
            }
        },

        /**
         * RC-4 ②：为本页签会话认领所有权锁（新会话 id 必然空闲），拿到后广播 `claim`。
         *
         * <p>探活与广播都按**该会话**的身份（`sessionIdentity`）—— 探活是异步的，期间身份
         * 可能已被切走；此刻若现读全局身份，会去探/认领**新身份**名下的同名会话锁，并把旧会话的
         * claim 贴上错误指纹（真正的主人再也接不回来）。
         */
        async claimSessionOwnership(sessionId: string): Promise<void> {
            if (sessionId === '' || this.versionStopped) {
                return
            }
            const identity = this.sessionIdentity
            const verdict = await probeSessionLock(sessionId, identity)
            if (verdict === 'unsupported') {
                // 无 Web Locks ⇒ 只能按"无锁能力"记，绝不冒充 owner（否则页签关闭后
                // 别的页签会以为原页签仍持锁）。
                if (this.sessionId === sessionId) {
                    this.tabOwnership = 'unsupported'
                }
                return
            }
            if (verdict !== 'granted' || this.sessionId !== sessionId) {
                return
            }
            ownedSessionId = sessionId
            this.tabOwnership = 'owner'
            postOwnership('claim', sessionId, identity)
        },

        /**
         * RC-4 ③：所有权广播处理。
         *
         * - `claim`：原页签（刷新回来的新文档）重新认领 ⇒ 撤销本页签待接手的让渡（宽限的意义所在）。
         *   带 `returning` 的 `claim` = **慢重载回来的原页签**（F1）：本页签若正是"从这条会话复制来的
         *   接管方"且仍空白 ⇒ **静默让回**（不靠延长宽限）。
         * - `released`：**让渡意向**，不是"立刻交接" —— 空白副本等 {@link OWNERSHIP_RELEASE_GRACE_MS}
         *   再探活接手（`takeOverSession` 内的探活仍是最终裁决）。若本页签正带着返回意向、且这条正是
         *   自己那条会话的让回 ⇒ 重新认领（F1 的另一半）。
         *
         * 只有"**有接手资格**、且自己这边**还没产生任何内容**"的页签接手 —— 已经在自己会话里说过话的
         * 页签不换会话（换掉会让用户眼前内容跳变）。资格有两条：① 角色仍是 `duplicate`（待接手的
         * 空白副本）；② 角色已是 `owner`，但本页签是**从这条会话复制来的**（记下的复制来源，
         * 用户主动新建 / 切身份即作废）。其余消息（自己的回声 / 别人的会话 id）一律忽略。
         */
        onOwnershipMessage(message: OwnershipMessage): void {
            // 不同身份（租户/用户）的页签不互相认领/让渡 —— 接管必须同 tenant + user。
            if (!isOwnershipIdentityMatch(message, this.identity)) {
                return
            }
            // F8：资格/让回属于**会话**，一律按 `sessionIdentity` 判（界面当前选中的 identity 可能已切走）。
            const sessionIdentity = this.sessionIdentity
            if (message.kind === 'claim') {
                // F1：慢重载回来的原页签带有效返回意向 ⇒ 本页签是接管方且仍空白就让回（静默）。
                if (typeof message.returning === 'boolean' && message.returning
                    && this.sessionId === message.sessionId
                    && this.tabOwnership === 'owner'
                    && isTookOverOriginMatch(message.sessionId, sessionIdentity)) {
                    void this.giveBackTakenOverSession(message.sessionId)
                    return
                }
                if (pendingTakeover?.sessionId === message.sessionId) {
                    cancelPendingTakeover()
                }
                return
            }
            // F1（另一半）：本页签带着返回意向、且这条 released 正是**自己那条会话**的让回 ⇒ 重新认领。
            if (returnIntentPending !== null
                && returnIntentPending.sessionId === message.sessionId
                && this.sessionId === message.sessionId) {
                void this.reclaimReturnedSession(message.sessionId)
                return
            }
            if (message.sessionId === this.sessionId) {
                return
            }
            // 接手资格有两条并列来源 —— ① 仍在"待接手"的 duplicate；
            // ② 角色已是 owner，但本页签是**从这条会话复制来的空白页签**（复制来源已记录）。
            // 只看 ① 不够：复制页签取号后角色立刻变 owner ⇒ ② 这条路径永远不可达。
            const handoff = this.tabOwnership === 'duplicate'
                || isHandoffOriginMatch(message.sessionId, sessionIdentity)
            if (!handoff) {
                return
            }
            if (this.messages.length > 0 || this.loading || this.activeRunId !== null) {
                // 已经在这页签产生内容 ⇒ 永不接手，且**资格作废**（此后即便屏被清空也不得再回头接手）
                if (isHandoffOriginMatch(message.sessionId, sessionIdentity)) {
                    clearHandoffOrigin()
                }
                return
            }
            // 宽限后再探活：原页签在此期间重播 claim（刷新回来）⇒ 计时器已撤销，本页签不抢
            cancelPendingTakeover()
            const sessionId = message.sessionId
            const timer = setTimeout(() => {
                pendingTakeover = null
                // 宽限期间现场可能已变（用户新建对话 / 接管完成 / 降级 / 已说话）：只有仍具资格才接手
                if (this.tabOwnership !== 'duplicate'
                    && !isHandoffOriginMatch(sessionId, this.sessionIdentity)) {
                    return
                }
                void this.takeOverSession(sessionId)
            }, OWNERSHIP_RELEASE_GRACE_MS)
            pendingTakeover = {sessionId, timer}
        },

        /**
         * F1：**静默让回**接手的会话 —— 慢重载回来的原页签带着有效返回意向要它。
         *
         * <p>顺序不可反：先放锁、再广播 `released` —— 对方据此重新探活，探到"锁空闲"才认账。
         * 让回只在本页签**仍是接管方 + 仍空白 + 身份一致**时成立（已产生内容就不换会话；身份分叉不碰）。
         * 让回后本页签回到自己的空白会话（取新号并认领），全程无提示。
         */
        async giveBackTakenOverSession(sessionId: string): Promise<void> {
            const identityAtEntry = this.sessionIdentity
            if (!isTookOverOriginMatch(sessionId, identityAtEntry)) {
                return
            }
            if (this.sessionId !== sessionId || this.tabOwnership !== 'owner') {
                return
            }
            if (this.messages.length > 0 || this.loading || this.activeRunId !== null) {
                // 已经在这条会话里产生了内容 ⇒ 让回会换掉用户眼前内容：保持现状，资格作废（不再反复让回）
                clearHandoffOrigin()
                return
            }
            releaseOwnLock(sessionId, identityAtEntry)
            postOwnership('released', sessionId, identityAtEntry)
            // adoptFreshSession 会一并清掉资格与返回意向记录（F7），随后取自己的新号并认领。
            this.adoptFreshSession()
            await this.ensureSession()
        },

        /**
         * F1：**重新认领**被让回的原会话 —— 本页签带着有效返回意向、且收到自己那条会话的 `released`。
         *
         * <p>以锁为唯一裁决（限次探活）：拿到 ⇒ 恢复 owner 并重播 `claim`；拿不到 ⇒ 保持 duplicate
         * （别人抢先就是别人），不留任何"半认领"状态。全程静默、不重读历史（屏上内容本来就是这条会话的）。
         */
        async reclaimReturnedSession(sessionId: string): Promise<void> {
            const pending = returnIntentPending
            if (pending === null || pending.sessionId !== sessionId) {
                return
            }
            const identityAtEntry = this.sessionIdentity
            if (pending.fingerprint !== (identityAtEntry ? identityFingerprint(identityAtEntry) : '')) {
                clearReturnIntentPending()
                return
            }
            if (this.sessionId !== sessionId || this.tabOwnership !== 'duplicate') {
                clearReturnIntentPending()
                return
            }
            const verdict = await probeSessionLock(sessionId, identityAtEntry)
            // 探活期间现场可能已变（换会话 / 已有人认领 / 意向已被消费）
            if (returnIntentPending !== pending || this.sessionId !== sessionId) {
                return
            }
            clearReturnIntentPending()
            if (verdict !== 'granted') {
                return
            }
            ownedSessionId = sessionId
            this.tabOwnership = 'owner'
            postOwnership('claim', sessionId, identityAtEntry)
        },

        /**
         * RC-4 ③：接手让渡过来的会话 —— **以锁为准**：先探活（原页签的锁随文档销毁释放，探到才认账），
         * 再换 id + 读回该会话历史。二次判据同 `onOwnershipMessage`（探活是异步的，期间可能已说话）。
         *
         * <p>账本口径：`probeSessionLock` 一拿到锁就**就地覆盖** `heldLock`/`ownedSessionId`（这是"本页签
         * 只持一把锁"的记账方式），所以旧空白会话那把锁的释放句柄必须在探活**之前**捕获 —— 否则句柄被
         * 覆盖后再也没有释放点，会挂到文档销毁。二次判据拒绝接手时同样要把刚探到的锁还回去，
         * 保持"本页签只持自己会话的锁"。
         */
        async takeOverSession(sessionId: string): Promise<void> {
            const previous = this.sessionId
            const previousLock = ownedSessionId === previous ? heldLock : null
            // F8：资格属于会话 —— 探活/广播都按 `sessionIdentity`（不是界面当前选中的 identity）。
            const identityAtEntry = this.sessionIdentity
            const verdict = await probeSessionLock(sessionId, identityAtEntry)
            if (verdict !== 'granted') {
                return
            }
            // 探活是异步的，期间身份可能已切走 —— 不同身份不得接手（锁已探到也要还回去）。
            if (!isSameIdentity(identityAtEntry, this.sessionIdentity)) {
                releaseOwnLock(sessionId, identityAtEntry)
                return
            }
            // 探活是异步的 —— 期间用户可能**主动新建对话 / 换会话**（adoptFreshSession
            // 已清场换号），也可能资格已被作废。会话身份变了、或"待接手角色 / 接手资格"都不再成立
            // ⇒ 整体放弃并把锁还回去（否则探活回来会把刚新建的会话直接覆盖掉）。
            if (this.sessionId !== previous
                || !(this.tabOwnership === 'duplicate' || isHandoffOriginMatch(sessionId, identityAtEntry))) {
                releaseOwnLock(sessionId, identityAtEntry)
                return
            }
            if (this.messages.length > 0 || this.loading || this.activeRunId !== null) {
                // 探活已把账本换成"待接手"的锁，但二次判据不允许接手 ⇒ 立刻还回去（不占别人的会话）
                releaseOwnLock(sessionId, identityAtEntry)
                // 用户已经在这页签说话 ⇒ 复制来源的接手资格作废（不把眼前内容换掉，也不再反复重试）
                if (isHandoffOriginMatch(sessionId, identityAtEntry)) {
                    clearHandoffOrigin()
                }
                return
            }
            if (previousLock !== null) {
                releasePreviousSessionLock(previousLock, previous, identityAtEntry)
            }
            this.sessionId = sessionId
            this.sessionIdentity = this.identity
            this.sessionRestoredFromStorage = true
            this.sessionIssueFailed = false
            this.unsubmittedFormValues = {}
            this.clearSessionExpiryState()
            // 接手让渡会话 = 放弃本页签的空白旧会话（指针已被新会话覆盖，旧 id 不再可恢复）：
            // 回收其请求代次，避免每次接手让渡都留下一条永不删除的 sessionId 键。
            if (previous !== '' && previous !== sessionId) {
                historyRequestGenerations.delete(previous)
                contextRequestGenerations.delete(previous)
            }
            if (this.noticeCode === 'ai.notice.sessionIssueFailed') {
                clearNotice(this)
            }
            persistTakenOverSession(sessionId, previous, this.identity)
            this.tabOwnership = 'owner'
            ownedSessionId = sessionId
            // 资格用掉 ⇒ 标记"这条会话是本页签接管来的"（F1：原页签带返回意向回来时据此静默让回）。
            markHandoffTakenOver(sessionId, identityAtEntry)
            // claim 的身份 = 接手入口捕获的身份（探活期间切走的身份不参与这条会话的广播）。
            postOwnership('claim', sessionId, identityAtEntry)
            // 接手的是**另一个会话**，上一身份的 ui_event 回执 / 轮结局不带走。
            this.lastUiEventResult = null
            this.lastRoundOutcome = 'ok'
            await this.loadHistory()
            if (this.versionStopped) {
                return
            }
            // 历史载入后再清孤儿草稿 —— 此时"在场"（仍待动作的表单卡）才是最终集合。
            this.pruneOrphanFormDrafts()
        },

        /**
         * 新建对话（页签内重置会话）：立即清屏 + 换新 sessionId + 完整销毁旧会话。
         *
         * 本地清场仍同步完成；旧会话销毁随后立即独立发起，由 DELETE 一并取消旧轮并按响应
         * `clientCleanup` 精确清浏览器镜像/草稿。新会话引导不等待销毁，销毁也不等待前置 cancel。
         * 同一旧身份 + sessionId 的重复引导与销毁分别单飞；引导期间空 sessionId 的重复调用并入原任务。
         *
         * <p>失败与延后收口由后端既有守卫、重试和日志承担，前端保持静默，同时仍按响应或失败兜底
         * 精确清理本地残留。
         *
         * <p>同步清场同时移除指向被放弃旧会话的任务映射：purge 未完成、延迟或失败时旧会话都不可再
         * 被任务恢复路径探活恢复；其他任务的独立映射保留。
         */
        resetSession(): Promise<void> {
            // 销毁请求与回包清理都使用旧会话自己的身份，必须在清场之前捕获。
            const oldSessionId = this.sessionId
            const purgeIdentity = this.sessionIdentity
            const fingerprint = purgeIdentity === null ? '' : identityFingerprint(purgeIdentity)
            const key = sessionResetKey(oldSessionId, purgeIdentity)
            const active = resetSessionGate
            if (active !== null && (active.key === key || (oldSessionId === '' && active.fingerprint === fingerprint))) {
                return active.task
            }
            const task = (async (): Promise<void> => {
                authoritativeTerminalSealedRunId = null
                // 用户主动新建对话 = 本页签自己的会话意图 ⇒ 复制来源的接手资格作废
                // （此后原会话让渡也不接手，防"新建完之后又被换回原会话"的串会话）。
                clearHandoffOrigin()
                // 输入框草稿跨会话保留：先捕获，换会话后立即恢复，再由首次发号继承到新会话。
                const draft = this.composerDraft
                // 旧会话被用户显式放弃：同步移除其任务映射，后续同任务重开只能使用新对话会话。
                this.clearTaskSessionMappingsForSession(oldSessionId)
                this.adoptFreshSession()
                if (draft !== '') {
                    this.setComposerDraft(draft)
                }
                void purgeSession(oldSessionId, purgeIdentity)
                // 发号与所有权认领保持既有 ensureSession 口径；失败时不以空 id 发请求。
                await this.ensureSession()
            })()
            const tracked = task.finally(() => {
                if (resetSessionGate?.task === tracked) {
                    resetSessionGate = null
                }
            })
            resetSessionGate = {key, fingerprint, task: tracked}
            return tracked
        },

        // ── 内部：消息与帧处理 ─────────────────────────────────────────────────

        recordUserMessage(content: string): ChatMessage {
            const message: ChatMessage = {
                id: `u-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
                role: 'user',
                content: '',
                // 用户消息一次性成文：单段文本、非流式（批2：段是唯一真值，投影建段后派生）
                parts: [{kind: 'text', seg: 0, text: content, streaming: false}],
                reasoning: '',
                toolRuns: [],
                pendingCall: null,
                streaming: false,
                done: true,
                // 用户消息时间戳 = 本地发送时刻
                timestamp: Date.now()
            }
            deriveProjections(message)
            this.messages.push(message)
            return message
        },

        appendAssistantMessage(initial = ''): ChatMessage {
            const message: ChatMessage = {
                id: `a-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
                role: 'assistant',
                content: '',
                // 新助手消息以"流式空文本段"起头：delta 帧直接续写该段（工具段插入时才封口）
                parts: [{kind: 'text', seg: 0, text: initial, streaming: true}],
                reasoning: '',
                toolRuns: [],
                pendingCall: null,
                streaming: true,
                done: false
            }
            deriveProjections(message)
            this.messages.push(message)
            return message
        },

        /** 当前正在流式输出的助手消息（没有则新建）。 */
        currentAssistantMessage(): ChatMessage {
            for (let i = this.messages.length - 1; i >= 0; i -= 1) {
                const message = this.messages[i]
                if (!message) {
                    continue
                }
                if (message.role === 'assistant' && !message.done) {
                    return message
                }
            }
            return this.appendAssistantMessage()
        },

        /** SSE 帧 → store；`recovery` 只描述传输来源，不参与帧号推断。 */
        handleFrame(frame: SseFrame, assistantId?: string, recovery = false): void {
            if (this.versionStopped || this.sessionExpiryState === 'expired'
                || this.sessionExpiryState === 'purged') {
                return
            }
            /**
             * 终态闸门：用户停止（或本轮已终态收尾）之后到达的**非终态帧**
             * 一律丢弃 —— 与 `api/sse.ts` 读循环的终帧闸门同口径。
             *
             * <p>为什么必须拦：`stop()` 已把本轮助手消息 `done=true` 封口并就地收敛（工具段 → cancelled），
             * 但宿主的唯一解析口 `currentAssistantMessage()` 是"找最后一条 `!done` 的助手消息，
             * 找不到就 **append 一条新的**" —— 于是停止后迟到的 `delta` 会写进一条**全新的空气泡**，
             * 迟到的 `tool_start` 会新建工具卡，并继续写镜像。
             *
             * <p>闸门必须放在**宿主解析之前**：一旦先解析，空气泡已经被 append 出来，再丢帧也回不去了。
             * 终态帧仍放行（abort 竞态下 `done(cancelled)` 可能已经到达，轮次级收口需要它）。
             * `stopped` 在每个新连接建立处（send / reattachActive / resumeSnapshotStream /
             * restoreInFlightRound / resetSession）复位 ⇒ 本闸门只作用于被停止的那一轮，不跨轮生效。
             *
             * <p>停止后仍要放行**既有段的真实结局帧**（{@link isSubmittedStopOutcomeFrame}：
             * 已点过的确认门 / 已发出的表单提交；普通 BACKEND 段凭既有段身份），只允许收敛对应段；
             * delta / 新工具 / 新请求帧继续丢弃，不恢复整轮、不新增正文或工具。
             */
            const stoppedFrame = this.stopped || (typeof frame.runId === 'string' && frame.runId !== ''
                && frame.runId === this.stoppedRunId)
            const backendStopOutcome = stoppedFrame && frame.type === 'tool_result'
                && this.messages.some((message) => findToolPart(message, frame.toolCallId)?.kind2 === 'BACKEND')
            if (stoppedFrame && !isTerminalFrame(frame) && !this.isSubmittedStopOutcomeFrame(frame) && !backendStopOutcome) {
                return
            }
            /**
             * R2/R6（issue#5）帧归属判定：只有"本轮"（宿主消息仍是当前轮的宿主）的帧才允许改写
             * **轮次级**状态（activeRunId / loading / suspended / notice / activeForm）——旧轮迟到帧
             * （resetSession 之后、或新轮已起）只收敛它自己那条消息，不能把新轮标记成空闲。
             */
            const ownedByActiveRound = assistantId === undefined || assistantId === activeRoundHostId
            /**
             * P-11 宿主解析（停止轮）：放行的终态帧同样**不得新建空气泡** —— `stop()` 已把本轮宿主
             * 封口（`done=true`），若仍走 `currentAssistantMessage()` 的"找不到 `!done` 就 append"
             * 分支，`done(cancelled)` 一到屏上就凭空多一条空消息。停止轮只认
             * 已存在的助手消息（优先本轮宿主），一条都没有就整帧丢弃 —— 轮次级收口 `stop()` 早已做完。
             */
            const sealedRoundHost = (): ChatMessage | null =>
                this.messages.find((item) => item.id === activeRoundHostId && item.role === 'assistant')
                ?? findLast(this.messages, (item) => item.role === 'assistant')
                ?? null
            const foundHost = assistantId ? this.messages.find((item) => item.id === assistantId) : undefined
            const backendOutcomeHost = backendStopOutcome && frame.type === 'tool_result'
                ? this.messages.find((item) => findToolPart(item, frame.toolCallId)?.kind2 === 'BACKEND')
                : undefined
            const message = backendOutcomeHost ?? foundHost
                ?? (stoppedFrame
                    ? (ownedByActiveRound ? sealedRoundHost() : null)
                    : (ownedByActiveRound ? this.currentAssistantMessage() : null))
            if (!message) {
                // 宿主消息已不在（会话已重置/历史已整体替换）且该帧不属于当前轮 ⇒ 整帧丢弃，
                // 不再凭空 append 一条孤儿助手消息（G5）。
                // 停止轮（上文的 sealedRoundHost 返回 null）同理：屏上已无任何助手消息可收敛 ⇒ 整帧丢弃。
                if (isTerminalFrame(frame)) {
                    this.settlePendingAiTaskNavigationAfterTerminal(frame.runId ?? null)
                }
                return
            }

            // T6：按 runId 记录最大帧序号（reattach 时回传，服务端只补增量）
            const seq = frameSeq(frame)
            const seqRunId = frame.runId ?? message.runId ?? (ownedByActiveRound ? this.activeRunId : null)
            const appliedAnchor = seqRunId ? this.runSeq[seqRunId] : undefined
            if (seq !== null && seqRunId && appliedAnchor !== undefined
                && compareSeq(seq, appliedAnchor) <= 0) {
                if (isTerminalFrame(frame)) {
                    this.settlePendingAiTaskNavigationAfterTerminal(frame.runId ?? seqRunId)
                }
                return
            }

            if (backendStopOutcome && frame.type === 'tool_result') {
                if (findToolPart(message, frame.toolCallId)?.kind2 !== 'BACKEND'
                    || (seq !== null && isAlreadyApplied(message, seq))) {
                    return
                }
                applyFrameToPartsAndClearPlaceholder(message, frame)
                deriveProjections(message)
                if (seq !== null) {
                    if (seqRunId) {
                        this.runSeq = recordRunSeq(this.runSeq, seqRunId, seq)
                    }
                    markApplied(message, seq)
                }
                return
            }

            /**
             * 问题5：停止轮**已提交段的真实结局帧** —— 只收敛这一段，不进入正常帧分支。
             *
             * <p>停止后 `stop()` 已把轮次收口；这里若走正常 switch，`tool_result` 还会触发
             * 发布/作业同步等新动作，`confirm_decision` 还会改挂起态。允许的只有"把这一段写成
             * 它的真实结局"，其余轮次级/动作级副作用一律不发生。
             */
            if (stoppedFrame && this.isSubmittedStopOutcomeFrame(frame)) {
                if (seq !== null && isAlreadyApplied(message, seq)) {
                    return
                }
                applyFrameToPartsAndClearPlaceholder(message, frame)
                this.clearGateSubmission(frame.toolCallId)
                deriveProjections(message)
                if (frame.type === 'tool_result') {
                    this.syncReviewFromToolResult(frame)
                }
                if (seq !== null) {
                    if (seqRunId) {
                        this.runSeq = recordRunSeq(this.runSeq, seqRunId, seq)
                    }
                    markApplied(message, seq)
                }
                return
            }

            if (!ownedByActiveRound) {
                /**
                 * 旧轮迟到帧（R2/R6）：只收敛它自己那条消息的收尾，**一律不改写轮次级状态**
                 * （`loading`/`activeRunId`/`suspended`/`notice`/`activeForm`）——否则旧轮的 done/error
                 * 会把正在跑的新轮标记成空闲，旧轮的 retry/取消提示会覆盖新轮提示（G2/G3/G7）。
                 */
                // **先证明归属再记 seq**。这里只有"自带 runId"的迟到帧可以记 —— 它记的是
                // **它自己那个 run** 的锚点（自证归属）；没有 runId 的旧帧一律不记：`frame.runId ?? activeRunId`
                // 会把它借用成**新轮**的锚点，下一次 reattach 就以错误的 lastSeq 起收（缺帧）。
                if (seq !== null && frame.runId !== undefined && frame.runId !== '') {
                    this.runSeq = recordRunSeq(this.runSeq, frame.runId, seq)
                }
                if (isTerminalFrame(frame)) {
                    if (frame.atMs !== undefined) {
                        message.timestamp = frame.atMs
                    }
                    message.streaming = false
                    message.done = true
                    // O02：即便这帧属于旧轮的宿主，只要它就是忙提示所指的那一轮，入口也必须作废
                    //（"回到进行中的回答"只对仍在进行的轮成立）——轮次级状态之外，busyRun 是纯指针。
                    this.clearBusyRunOnTerminal(frame.runId)
                    // M08-R2：终态 = 该 run 的驱动使命结束，所有权与预算一并释放
                    //（runId 缺失时**不得**当作"释放全部"——那会误伤其它在途轮）
                    if (frame.runId !== undefined) {
                        this.forgetRunStreamDrive(frame.runId)
                        clearPendingToolPartSeqs(frame.runId)
                    }
                    // 非当前轮宿主的迟到终态也按记录收口/作废（旧 run 记录清除；不切当前新轮）。
                    this.settlePendingAiTaskNavigationAfterTerminal(frame.runId ?? seqRunId ?? null)
                }
                return
            }

            // 已通过 lastAppliedSeq 单调闸；序号仍只用于展示去重，不用于授权工具执行。
            if (seq !== null && seqRunId) {
                this.runSeq = recordRunSeq(this.runSeq, seqRunId, seq)
            }

            // R2-1（批2）：seq 幂等 —— 同一帧被重复投递（reattach 全量回放 / 双连接竞态）时整帧跳过：
            // 不重复累加文本、不重建段、不重放工具卡。只做"同序号去重"，**不做连续性判定** ——
            // 心跳不占业务 seq、归档续收本就会跳号，序号断层是正常现象（R2-3）。
            if (seq !== null && isAlreadyApplied(message, seq)) {
                if (isTerminalFrame(frame)) {
                    this.settlePendingAiTaskNavigationAfterTerminal(frame.runId ?? seqRunId)
                }
                return
            }

            // 跨宿主"已决"终帧守卫 —— 重挂/续收回放时，若帧的
            // toolCallId 已在**其他消息**上持有已决段（hasDecidedToolPart，统一 8 态），且当前
            // 宿主消息没有它的段，则整帧跳过：不得在新宿主重建同 id 段（旧卡 unknown/failed/cancelled
            // 仍在 ⇒ 第二张状态矛盾卡）。当前宿主已持段的正常收敛不受影响（first-wins）。
            // 挂起语义帧（request/suspended/confirm_request）的拦截由各 case 守卫承担；本守卫只覆盖
            // 工具终态/起始帧。契约前提：后端不重发已终态 toolCallId、toolCallId 跨轮不复用（UUID）。
            // 判据只认**段** —— 刷新回放时段是被有意清空的（"已决"事实暂存在旁路），
            // 该终帧正是重建这条段的那一帧，不得跳过（否则卡片整条消失）。
            if ((frame.type === 'tool_start' || frame.type === 'tool_result'
                    || frame.type === 'frontend_tool_result' || frame.type === 'confirm_decision')
                // 只对**当前宿主**上的历史占位放行（重建/更新）；别宿主的占位继续按已决防重复。
                && this.hasDecidedToolPart(frame.toolCallId, message.id)
                && !findToolPart(message, frame.toolCallId)) {
                return
            }

            // 业务帧一到就说明快照已建、本轮已过"准备中"阶段（心跳不在此列）。
            if (frame.type !== 'heartbeat' && this.preparingRun) {
                this.clearPreparingRun()
            }
            if (frame.type === 'done' || frame.type === 'error') {
                this.clearManualRecovery()
            }

            switch (frame.type) {
                case 'start':
                    clearPendingToolPartSeqs()
                    // F3：`start` 帧 = "这一轮真的开始了"的**单调**证据（409 的未起轮没有它）。
                    // 刷新恢复的取数窗口用它区分"真轮在窗口内开流并收尾"与"只是撞了 409"。
                    roundStartSeq += 1
                    this.activeRunId = frame.runId
                    // M08：本轮 runId 一到就登记活动连接（single-flight 判据的一部分：send 开的流同样
                    // 占有这个 runId，恢复入口据此并入而不是另开一条）。
                    this.activeStreamRunId = frame.runId
                    if (message.timestamp === undefined && frame.atMs !== undefined) {
                        message.timestamp = frame.atMs
                    }
                    // 把 run 归属钉在宿主消息上 —— 断流重挂/恢复只认它（刷新后 activeRunId 可能为空/换轮）
                    if (typeof frame.runId === 'string' && frame.runId !== '') {
                        message.runId = frame.runId
                        message.messageId = assistantMessageId(frame.runId)
                        // 刷新回归：只给"列表最后一条 USER 且紧邻宿主之前"的本轮提问补 runId（不改 id）。
                        // 旧轮用户消息、带别的 runId 的用户消息一律不动。
                        stampRoundUserRunId(this.messages, message, frame.runId)
                    }
                    // start 仍是首帧（压缩已前移到它之后）—— 新轮的阶段态从零开始；
                    // 普通轮的 streaming 心跳不改任何过程态；只有真实 L2 的 compacting 心跳才给宿主落紫色「压缩中…」。
                    this.clearCompactingMessages()
                    this.clearPreparingRun()
                    // 续收/重连拿到 start ⇒ 上一段断流事实作废（成功续跑不再算断流）
                    delete message.interrupted
                    delete message.interruptedReason
                    // runId 一到就落一次镜像。否则刷新落在节流窗口（300ms）内时，
                    // 本地没有 runId 可探测，压缩窗口会被误判成空态。
                    // 只在本轮历史已就绪时写：loadHistory/回放期间的空态无权覆盖更完整的现场。
                    if (this.historyLoaded) {
                        this.writeMirrorNow()
                    }
                    clearNotice(this)
                    break
                case 'message_start':
                case 'message_end':
                    // T5 三段式的 start/end：本段边界（正文/思考段共用同一套帧）—— 只写消息身份与段边界
                    // （message_end 顺带封口末尾流式段，o-R1），**不改段结构**（R2-2：段收口只发生在工具类帧
                    // 与轮终态）。批2：写入统一走 applyFrameToParts。
                    if (typeof frame.runId === 'string' && frame.runId !== '' && !message.runId) {
                        message.runId = frame.runId
                        message.messageId = assistantMessageId(frame.runId)
                    }
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    break
                case 'delta': {
                    // 高频路径（§6.1 性能注）：段文本与派生投影 **锁步** `+=`，不调 deriveProjections
                    //（全量重算会每 token 替换 toolRuns 数组 ⇒ 工具卡列表整列重渲染）
                    //
                    // 段归属看帧上的 additive 键 `kind` —— 缺省 = 正文（旧帧）；`'reasoning'` = 思考段。
                    // 思考文本进 `reasoning` 投影、正文进 `content` 投影，两者同源（parts 段）但互不混入
                    //（`deriveProjections` 的 join 口径与这里逐帧累加必须一致，见 utils/parts.ts）。
                    if (frame.kind === 'reasoning') {
                        message.reasoning += frame.text
                    } else {
                        message.content += frame.text
                    }
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    break
                }
                case 'tool_start': {
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    break
                }
                case 'tool_result': {
                    // 补丁③ / DC-14 T1 的终态裁决口径（BLOCKED > REJECTED > outcome 八态）落在段上，见
                    // utils/parts.ts 的 applyFrameToParts —— 本 case 不再有任何投影直写
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    // 批 D · D3（问题 6）：start_export 取号 → 同步给导出向导页
                    this.armStartJobSync(message, frame)
                    // create_task 成功 → 登记创建来源，随后 navigate_to 绑定新任务时保留当前会话
                    this.recordCreatedTaskFromToolResult(frame)
                    // start_review 真实结果成功（或停止轮已受理结果）后同步导入向导一次
                    this.syncReviewFromToolResult(frame)
                    break
                }
                case 'confirm_request': {
                    // 已决 toolCallId 的重投帧不产生新挂起语义 —— 守卫去 GF 前缀、
                    // 扩到全部工具（判据统一 8 态）。实现取 break：seq 记账与 markApplied（switch 后统一
                    // 收口）照常执行，**语义再投以本闸兜底**（与 seq 幂等的职责分界：闸管语义、seq 管重复）。
                    if (this.hasDecidedPendingResidue(frame.toolCallId)) {
                        break
                    }
                    this.suspended = true
                    // 工具卡四态之"待确认"：确认门未决期间该工具卡显示为待确认（段 status=pending +
                    // requiresAction=true ⇒ 派生出挂起卡）；原始帧口径随段持久化（对账用，见 ToolPart 注）
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    break
                }
                case 'confirm_decision': {
                    // approved → running、rejected → rejected 的段裁决在 applyFrameToParts；
                    // 挂起卡随 requiresAction=false 派生为 null（结局由工具卡承载）
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    // 结局帧到达即撤提交在途态（409 瞬态的就地收敛口）
                    this.clearGateSubmission(frame.toolCallId)
                    if (seqRunId) {
                        this.advanceRestoredDecision(seqRunId, frame.toolCallId)
                    }
                    // M2：段已落终态后才计数 —— 多卡并存时另一张仍待决 ⇒ 保持挂起态
                    this.clearSuspendedIfNoOtherConfirms(frame.toolCallId)
                    break
                }
                case 'frontend_tool_request': {
                    // 已决/在途段不被重投帧翻回 pending；恢复执行的事实判定在执行器围栏内完成。
                    if (this.hasDecidedPendingResidue(frame.toolCallId, frame.runId ?? this.activeRunId ?? undefined)
                        || frontendToolsInFlight.has(frame.toolCallId)) {
                        break
                    }
                    this.suspended = true
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    // 表单武装前先派生：openGenerativeForm 读派生出的 pendingCall.args
                    deriveProjections(message)
                    if (frame.name === GENERATIVE_FORM_TOOL) {
                        // GF-B：表单挂起走渲染器通道等用户填写 —— 绝不能让通用执行器兜底
                        // （那段说明文本不是值 JSON，会被闸门 400 拒、挂起拖到超时，GFa §8.3）
                        this.openGenerativeForm(message, frame)
                        break
                    }
                    // 上传交接是「等人手势」的工具（绝不能让 60s 预算兜底：picker 只认用户手势的同步调用栈）。
                    if (UI_HANDOFF_TOOLS.has(frame.name)) {
                        void this.openUploadHandoff(message, frame)
                        break
                    }
                    // 其余即时执行类前端工具：立即在浏览器执行并回灌结果
                    // **同一助手消息内串行** —— 每条排到该消息队尾，前一条的回灌
                    // 发出后才启动下一条（并发会让紧随导航的动作打在"页面还没挂载 / 任务还没绑定"的窗口上）
                    // B2：**入队即捕获轮次现场** —— 排队期间被停止/换会话后，这条不执行任何动作
                    const round = captureRound(this.sessionId, frame.runId ?? this.activeRunId ?? null, recovery)
                    // 执行中 toolCallId 去重 —— 占位在**入队**就取（同一批复放
                    // 可能在首条开跑前就把两条同 id 请求都送达），释放交给队列结算（含"轮到它时已被
                    // stillCurrent 判掉"的分支）。不占位 ⇒ 回灌窗口里会真的再跑一遍。
                    if (frontendToolsInFlight.has(frame.toolCallId)) {
                        break
                    }
                    frontendToolsInFlight.add(frame.toolCallId)
                    enqueueFrontendTool(
                        message.id,
                        () => isStillSameRound(round, this.sessionId, this.activeRunId ?? null),
                        () => this.canRunFrontendToolAttempt(message, frame, round),
                        () => frontendToolsInFlight.delete(frame.toolCallId)
                    )
                    break
                }
                case 'frontend_tool_result': {
                    // 段侧终态裁决（帧 status 优先 → ok 兜底，本地已终态 first-wins）与 requiresAction 收口
                    // 全在 applyFrameToParts —— 它是本帧型**唯一**的段写点（此处不应二次调用
                    // applyFrontendToolTerminal。F1 之后该调用对绝大多数段是空写（段早已非 pending/cancelled），
                    // 唯一不空的是本地乐观 cancelled 段：applyFrameToParts 的 first-wins 保留了 'cancelled'，
                    // 二次调用却按帧 status 把它翻成另一种终态 —— 同一段两个写点给出不同裁决，正是要收掉的
                    // 双写口径分裂面）。挂起卡随 requiresAction=false 由派生抽掉。
                    // 非帧路径（409 响应体 / 续收快照）仍用 applyFrontendToolTerminal 就地收敛，见其注释。
                    applyFrameToPartsAndClearPlaceholder(message, frame)
                    // 2A② 边缘①：frame-only（POST 应答丢失 / 未回）时，提交值不能只落帧宿主 —— 同
                    // toolCallId 的其他宿主段也按 first-wins 补齐。当前宿主已由 applyFrameToParts 解析并
                    // 写入（或保留更早的值），这里以**帧宿主的落定值**为准对全量消息幂等重放同一写口：
                    // 空宿主补齐、已有值不覆盖，避免多宿主出现两套值。
                    const settled = findToolPart(message, frame.toolCallId)
                    if (settled?.name === GENERATIVE_FORM_TOOL && settled.status === 'succeeded'
                        && settled.submittedValues) {
                        this.writeSubmittedValues(frame.toolCallId, settled.submittedValues, false)
                    }
                    if (this.activeForm?.toolCallId === frame.toolCallId) {
                        // 结局帧已到：表单收敛（提交/取消/超时皆自此收尾）。
                        // T2a-D#2（B2 缓释）：帧到达时本地仍在填写（未在提交在途）→ 该表单已被他端提交/处理
                        if (this.activeForm.status === 'filling') {
                            setNotice(this, 'ai.notice.formSubmittedElsewhere')
                        }
                    }
                    // 只结算**这一张**（活动表单一结局帧就收掉并按到达序补下一张；打给排队中的
                    // 那张则出队清草稿）—— 这里不能用 `dropActiveForm`，它会把整队一起清掉。
                    this.settleActiveForm(frame.toolCallId)
                    if (seqRunId) {
                        this.advanceRestoredDecision(seqRunId, frame.toolCallId)
                    }
                    // M2 / FE-22：只清**这张卡**的挂起语义 —— 同轮还有别的待人卡（确认门 / 另一张前端卡）
                    // 时保持挂起，否则那一张的提交将失去重连判据（`reconnectSuspendedRun` 认 suspended）。
                    this.clearSuspendedIfNoOtherConfirms(frame.toolCallId)
                    this.writeMirrorNow()
                    break
                }
                case 'suspended': {
                    reserveSuspendedToolPartSeqs(seqRunId, seq, frame)
                    // 后端对**每一批工具调用**都会先发 suspended（把挂起态外置，见 SpToolCallingManager），
                    // 其中只有 CONFIRM/FRONTEND 两类需要人工或浏览器介入：BACKEND 工具随即执行完毕，
                    // 不该被判成"挂起等待"（否则运行状态与输入区提示会误报）。
                    // 批3③b D8 遍历口径：suspended 帧**没有单数 toolCallId 字段**（types/sse.ts
                    // SseSuspendedFrame.toolCalls 是复数数组）——判据钉在写面条目（parts.ts 同口径：
                    // find 首个 CONFIRM/FRONTEND）的 toolCallId 上，逐条目遍历判已决；已决 ⇒ 不建段 /
                    // 不写 requiresAction / 不置 suspended（防 failed+requiresAction rogue 面经
                    // pendingStatusOf 折 pending 复活挂起卡）。
                    // 契约增量：skipped 条目是一等终态而非挂起。无待决条目时直接落段（不置 suspended）；
                    // 有待决条目时仍走下方原路（applyFrameToParts 会一并处理 skipped 条目，D8 守卫不变）。
                    const hasSkipped = frame.toolCalls.some((call) => call.outcome === 'skipped' || call.status === 'SKIPPED')
                    const waiting = frame.toolCalls.find((call) => (call.kind === 'CONFIRM' || call.kind === 'FRONTEND')
                        && call.outcome !== 'skipped' && call.status !== 'SKIPPED')
                    if (!waiting && hasSkipped) {
                        applyFrameToPartsAndClearPlaceholder(message, frame)
                        break
                    }
                    if (waiting) {
                        if (this.hasDecidedPendingResidue(waiting.toolCallId)) {
                            break
                        }
                        this.suspended = true
                        // 本帧更新已存在的工具段（requiresAction=true）；段尚不存在时由 applyFrameToParts
                        // 建占位段（③b D5：createIfMissing=true + status='pending'）——"只发 suspended"路径
                        // （取消竞态，SpToolCallingManager）不再整轮无声丢失
                        applyFrameToPartsAndClearPlaceholder(message, frame)
                    }
                    break
                }
                case 'context': {
                    // B3：已提交压缩事实 → 消息 parts 时序节点（按 eventId 幂等；失败/未提交帧没有 eventId）。
                    if (typeof frame.committed === 'boolean' && frame.committed && typeof frame.eventId === 'string' && frame.eventId !== '') {
                        const runId = typeof frame.runId === 'string' && frame.runId !== '' ? frame.runId : this.activeRunId
                        const hosts = runId
                            ? this.messages.filter((item) => item.role === 'assistant' && item.runId === runId)
                            : []
                        const anchored = frame.anchorToolCallId
                            ? hosts.find((item) => findToolPart(item, frame.anchorToolCallId as string))
                            : undefined
                        // 找不到锚点/无锚点 ⇒ 本 run 最后一条 assistant（没有则本帧宿主）
                        const target = anchored ?? last(hosts)
                            ?? ((!message.runId || !runId || message.runId === runId) ? message : undefined)
                        if (target) {
                            isCompactionEventInserted(target, {
                                eventId: frame.eventId,
                                anchorToolCallId: frame.anchorToolCallId,
                                atMs: toSafeEpochMs(frame.atMs) ?? undefined
                            })
                        }
                        // B4：只有「已提交 + 有稳定事实 id」才允许播报"压缩完成"（紫色退场不是成功）。
                        this.lastCommittedCompactionEventId = frame.eventId
                    }
                    // B4：`context` 帧 = 本次压缩已提交 ⇒ 宿主消息的紫色过程态到此结束
                    // （结果节点由 B3 的 event part 承担；顶部不再出现任何压缩提示）。
                    message.compactingStartedAtMs = undefined
                    break
                }
                case 'heartbeat': {
                    // 挂起期/流式期心跳只作保活（keep-alive 由 SSE 层消费）；去超时裁决后前端不再据此
                    // 折算门卡倒计时。
                    // 阶段心跳另带 `phase` —— 这是压缩期/准备期唯一的前端进度来源（帧间 45s
                    // 由心跳自然续命，**不放宽**该上限）。只消费真实已用毫秒，不伪造百分比。
                    if (frame.phase === 'compacting') {
                        // B4：真实 L2 压缩心跳 ⇒ 只给**当前宿主**消息落紫色过程态与真实起点。
                        // 服务端给了 elapsedMs 就按"此刻 − elapsedMs"回推；后续心跳只校正锚点，不重置计时。
                        // 过程态是内存态：不写镜像（刷新后不伪造"还在压缩"）。
                        this.clearPreparingRun()
                        if (!message.done) {
                            const elapsed = heartbeatElapsedMs(frame)
                            message.compactingStartedAtMs = elapsed !== null
                                ? Date.now() - elapsed
                                : message.compactingStartedAtMs ?? Date.now()
                        }
                    } else if (frame.phase === 'preparing') {
                        const runId = typeof frame.runId === 'string' && frame.runId !== ''
                            ? frame.runId
                            : this.activeRunId
                        if (runId) {
                            this.notePreparingHeartbeat(runId, heartbeatElapsedMs(frame))
                        }
                    } else if (frame.phase === 'streaming') {
                        // 压缩后恢复上游流：紫色过程态**立即**退场（`context` 帧可能缺失）；
                        // "准备中"也是同一段窗口的残留，两条一起清，之后只保留"工作中"。
                        this.clearPreparingRun()
                        message.compactingStartedAtMs = undefined
                    }
                    break
                }
                case 'retry':
                    // 空回复内部重试静默；若最终仍失败，EMPTY_REPLY 终帧继续显示真实错误。
                    if (frame.emptyReply === true) {
                        break
                    }
                    setNotice(this, 'ai.notice.upstreamRetry')
                    break
                case 'done': {
                    // M-d（fix2）：本轮已收口 —— 决策 POST 在途时据此判定"不得再续收"
                    roundTerminalSeq += 1
                    // 停止闭环：终态后本轮 clientRequestId 关联结束（刷新不再按旧 id 取消）。
                    this.clearClientRequestRound()
                    // 轮末清掉阶段态（完成提示不跨轮残留；runId 不随阶段态外溢）
                    this.clearCompactingMessages()
                    this.clearPreparingRun()
                    message.streaming = false
                    message.done = true
                    const transcriptDegraded = isCompletedTranscriptDegraded(frame)
                    if (transcriptDegraded) {
                        this.recoverTranscriptDegradedTerminal(message)
                    } else {
                        message.unconfirmed = false
                        delete message.transcriptDegraded
                        this.clearManualRecovery('transcript-degraded')
                        if (this.noticeCode === 'ai.notice.transcriptDegraded') {
                            clearNotice(this)
                        }
                        if (message.runId) {
                            clearUnconfirmedHistoryMarkers(this.sessionId, message.runId)
                        }
                        if (this.lastRoundOutcome === 'unconfirmed') {
                            this.lastRoundOutcome = 'ok'
                        }
                        delete message.interrupted
                        delete message.interruptedReason
                    }
                    // o-R1：轮终态封口末尾流式段（否则已完成的消息里仍留着 streaming 段的假态，且会被
                    // 镜像持久化）+ 批2 前置：仍在等动作的工具段一并过期降级（与空历史 expired 降级惯例一致）。
                    // 旧口径的 `message.pendingCall = pendingCall?.status === 'pending' ? null : ...` 直写
                    // 已删除 —— 挂起卡由段派生（requiresAction=false ⇒ 派生为 null）
                    sealTrailingStreamPart(message)
                    // 问题5：取消终帧到达时，表单 POST 可能已发出 —— 先固定「已提交、结果待确认」，
                    // 再做过期/取消收敛，别把用户真实发生的提交伪记成超时或取消。
                    const submittingForm = this.activeForm
                    if (frame.cancelled && submittingForm !== null && submittingForm.status === 'submitting') {
                        this.holdSubmittedFormPart(submittingForm.toolCallId, submittingForm.values)
                    }
                    expireResidueToolParts(message)
                    // FE-25：轮终态 ⇒ 所有"等人"类单例一并收口（表单 / 上传交接 / 表格预览 + 失效标记）。
                    // 旧口径只收 activeForm：已收口的轮仍能被卡片推动（上传交接继续回灌、预览还能"应用"），
                    // 而组件声明的 `unavailable`（任务已结束，仅供查看）没有任何生产者。
                    this.cleanupTerminalInteractionState()
                    this.suspended = false
                    const hasOtherFailure = transcriptDegraded && hasOtherFailurePresentation(message)
                    if (frame.cancelled) {
                        // S1/S3：取消轮把仍 pending/running 的**未提交**段一并收敛（后端不会再发
                        // tool_result），并在消息尾打「已停止」标记（与「继续」入口互斥）。
                        // 问题1：零产出轮同样要打停止事实 —— 否则面板会把这次取消读成可重试的失败轮。
                        this.cancelRoundParts(message.runId)
                        if (frame.userStopped !== false) {
                            message.stopped = true
                        }
                        this.lastRoundOutcome = 'cancelled'
                    } else {
                        // run 的业务完成与 transcript 完整性分开记录；其他真实错误码仍按普通失败处理。
                        this.lastRoundOutcome = hasOtherFailure ? 'error' : 'ok'
                    }
                    // 截断专项：`done.extra.truncated` 只在 finish_reason=length 时出现（后端口径）。
                    // 消息级标记 —— 面板据此显示「已截断」，刷新后由历史/镜像恢复；取消轮不写（cancelled 优先）。
                    if (!frame.cancelled && (typeof frame.truncated === 'boolean' && frame.truncated)) {
                        message.truncated = true
                    }
                    // 上下文专项批①：轮末占用（唯一刷新点 —— 流式中不跳动，C-36）
                    if (frame.context) {
                        this.contextUsage = frame.context
                    }
                    // 轮终态 ⇒ 提交在途态一并收口（挂起卡已由 expireResidueToolParts 收掉）
                    this.clearGateSubmissions()
                    break
                }
                case 'error': {
                    // M-d（fix2）：与 done 同口径 —— 收口后不得再续收（不对终态重连）
                    roundTerminalSeq += 1
                    // 停止闭环：终态后本轮 clientRequestId 关联结束（刷新不再按旧 id 取消）。
                    this.clearClientRequestRound()
                    // 终态清掉阶段态；unconfirmed / 错误卡语义不受影响（本处不碰）
                    this.clearCompactingMessages()
                    this.clearPreparingRun()
                    /**
                     * 问题4：已停止轮的后到 error 帧**不写错误卡、不写错误正文、不改轮次结局**。
                     * 主动 abort / cancel 竞态下后端仍可能发出 error（含 NETWORK_ERROR 类），
                     * 但这一轮的结局是"用户停止"，不是"本轮出错"。只做终态封口。
                     */
                    if (this.stopped || (frame.runId !== undefined && this.stoppedRunId === frame.runId)) {
                        message.streaming = false
                        message.done = true
                        message.stopped = true
                        message.errorCard = null
                        sealTrailingStreamPart(message)
                        this.suspended = false
                        break
                    }
                    message.streaming = false
                    message.done = true
                    // 出错收尾与 done 同口径：封口末尾流式段 + 待决工具段过期降级
                    delete message.interrupted
                    delete message.interruptedReason
                    sealTrailingStreamPart(message)
                    expireResidueToolParts(message)
                    // FE-25：与 done 同口径 —— 人围栏单例全部收口（轮已经结束，卡不能再推动它）
                    this.cleanupTerminalInteractionState()
                    // I-2（审查）：与 done 同口径解掉挂起态。`expireResidueToolParts` 已把待决段收口
                    // （`pendingToolCall` 变 null）。只有真实待人卡才允许保持等待；自动工具没有卡，
                    // 若 `suspended` 仍留真值就会伪造“等待确认”并锁住输入。
                    this.suspended = false
                    /**
                     * 停止闭环：`AI_RUN_CANCELLED`（含派生后缀）是**用户取消**的中性终态，不是错误。
                     * 与 `done{cancelled:true}` 同等收口：未提交段就地取消（已提交/结果在途段保留），
                     * 消息打 `stopped`，`lastRoundOutcome='cancelled'`；不写错误卡、错误通知，也不出继续。
                     * 只处理基础码 `AI_RUN_CANCELLED`，其它错误码行为不变。
                     */
                    if (isCancelledTerminalError(frame)) {
                        this.cancelRoundParts(message.runId)
                        if (message.runId) {
                            clearUnconfirmedHistoryMarkers(this.sessionId, message.runId)
                        }
                        if (frame.userStopped !== false) {
                            message.stopped = true
                        }
                        message.errorCard = null
                        // 取消不是断流、不是错误：本轮残留的断流提示一并收口（不新增提示）。
                        this.streamInterrupted = false
                        clearNotice(this)
                        this.lastRoundOutcome = 'cancelled'
                        this.clearGateSubmissions()
                        break
                    }
                    message.code = frame.code ?? null
                    if (isCompletedTranscriptDegraded(frame)) {
                        const card = buildErrorCard(frame.code, frame.message)
                        message.errorCard = card
                        this.recoverTranscriptDegradedTerminal(message)
                        if (hasOtherFailurePresentation(message)) {
                            if (card !== null) {
                                clearNotice(this)
                            } else {
                                setNotice(this, 'ai.notice.chatRequestFailed', undefined, 'error')
                            }
                        }
                        this.clearGateSubmissions()
                        break
                    }
                    // 关键错误归错误卡（不再进通知条）。卡挂在**本轮这条助手消息**上 ⇒ 面板在
                    // 它发生的位置内联渲染（绝不做顶部固定）。判据 = 码优先、文案兜底（utils/error-card.ts）。
                    // 只有专属 Alert 码（buildErrorCard 返回 null）才回落到 error 级通知。
                    // 机器码入消息（随镜像持久化）—— 刷新后仍能区分"哪种失败"。
                    if (isUnconfirmedTerminal(frame)) {
                        message.errorCard = null
                        this.recoverUnconfirmedTerminal(message)
                        this.clearGateSubmissions()
                        break
                    }
                    message.unconfirmed = false
                    if (message.runId) {
                        clearUnconfirmedHistoryMarkers(this.sessionId, message.runId)
                    }
                    const card = buildErrorCard(frame.code, frame.message)
                    message.errorCard = card
                    if (card !== null) {
                        clearNotice(this)
                    } else {
                        setNotice(this, 'ai.notice.chatRequestFailed', undefined, 'error')
                    }
                    this.lastRoundOutcome = 'error'
                    if (frame.code === ErrorCode.SESSION_EXPIRED) {
                        // SSE error 帧的 SESSION_EXPIRED：与 `/chat` 的 410 路径同口径 —— 先走通用错误收口，
                        // 再落过期状态并统一收敛全部运行态与待决卡。不 adoptFreshSession、不自动重发；
                        // 旧内容只读保留，后续发送/继续由 sessionExpiryState 拦截。
                        this.applySessionExpiry('expired')
                        setNotice(this, 'ai.notice.sessionExpired')
                    }
                    // 与 done 同口径收口提交在途态
                    this.clearGateSubmissions()
                    break
                }
                default:
                    // 联合类型已穷尽；运行时多出的未知帧（后端加帧）在此静默忽略
                    break
            }

            // 工具类帧 / 段边界帧 / 轮终态帧到达后：段是唯一真值 ⇒ 全量重算派生投影（§6.1）。
            // delta / reasoning 已在各自 case 里与段文本锁步维护，故不在此列（高频路径不重算）。
            if (DERIVE_FRAME_TYPES.has(frame.type)) {
                deriveProjections(message)
            }
            // R2-1：记账"已应用"（放在 case 处理之后 —— 半途 break 的帧同样算处理过，不被重放）
            if (seq !== null) {
                markApplied(message, seq)
            }

            if (isTerminalFrame(frame)) {
                // start/message_start 只作在途兜底；整轮结束后统一以终帧时刻为最终显示值。
                if (frame.atMs !== undefined) {
                    message.timestamp = frame.atMs
                }
                this.loading = false
                // O02：DONE / CANCELLED / FAILED / error 一到，忙提示立即作废 —— "回到进行中的回答"
                // 指的那一轮已经结束，入口指过去只会落到一条收尾的回答上。
                this.clearBusyRunOnTerminal(frame.runId)
                // M08-R2：终态 = 该 run 的驱动使命结束（所有权与预算一并释放）；
                // runId 与 activeRunId 都缺时保持不动（`forgetRunStreamDrive(undefined)` = 释放全部）
                const terminalRunId = frame.runId ?? this.activeRunId
                clearPendingToolPartSeqs(terminalRunId ?? undefined)
                if (terminalRunId !== null) {
                    this.forgetRunStreamDrive(terminalRunId)
                }
                if (terminalRunId !== null) {
                    clearRecoveryEntries(terminalRunId)
                }
                // 轮终态（done/error 含取消）处理完成后只补切一次待补切 AI 导航；工具超时不走此出口。
                this.settlePendingAiTaskNavigationAfterTerminal(frame.runId ?? terminalRunId ?? null)
            }
        },

        /**
         * T2a-D#1/D#2：把帧裁决的终态广播到**段**（挂起投影由其派生）—— 全部持该 toolCallId 且
         * 仍处 pending / 乐观 cancelled / 仍挂 requiresAction 的段就地置终态（已终态段 first-wins 不动）。
         *
         * 批2（权威翻转）：原先把终态广播到 `pendingCall` 的那一半已删除 —— 挂起卡是段的派生结果，
         * 「段收口 ⇒ 挂起卡消失」由 deriveProjections 保证。
         */
        applyPendingTerminal(toolCallId: string, status: PendingToolCall['status']): void {
            // 段侧终态映射（approved 并入 running —— approved 不是 ToolRunStatus 合法值）
            const mapped: ToolRunStatus = status === 'approved' ? 'running' : status
            for (const item of this.messages) {
                const index = item.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === toolCallId)
                const part = index >= 0 ? item.parts[index] : undefined
                if (part && part.kind === 'tool'
                    // 批3③a D5②：覆盖域显式排除 unknown / failed —— 本地已落的终态（含"结局未知"）
                    // first-wins，不得被 409 响应体 / 续收快照的二次收敛改写成别的终态。
                    && part.status !== 'unknown' && part.status !== 'failed'
                    && (part.status === 'pending' || part.status === 'cancelled' || part.requiresAction)) {
                    item.parts.splice(index, 1, {...part, requiresAction: false, status: mapped})
                    deriveProjections(item)
                }
            }
        },

        /**
         * 前端工具结局的**段级**终态收口。与 {@link applyPendingTerminal} 的差别是**只对
         * generative_form 落终态**：通用 FRONTEND 工具（navigate_to / download_export_files 等）
         * 默认只收 requiresAction（结局由结果帧承载），因为它的挂起卡本来就该收掉（留着会与工具卡
         * 叠成一张冗余"已执行"卡）。判定依据取段自身的既有字段（kind2 + name），不依赖帧字段。
         * `status === null` = 未给可翻译终态：只收 requiresAction。
         *
         * <p>通用 FRONTEND 的 pending/running 与**本地单次结论**（failed/unknown）
         * 允许被 mapped 纠正 —— 409 DUPLICATE / 续收快照给的是后端权威终态，本地那次失败可能只是
         * "重复执行的副产物"（刷新回放把已成功的工具又跑了一遍）。已定终态（succeeded/cancelled/
         * rejected/blocked/skipped/expired）仍不动。
         *
         * 调用点（**只剩非帧路径**）：
         * - 409 DUPLICATE 响应体的条目 status（{@link submitFrontendToolResult}）；
         * - 续收快照里非 PENDING 条目对本地残留的就地收敛（{@link restoreSuspendedSnapshot}）。
         * `frontend_tool_result` 帧路径**不调用本 action** —— 该帧型的段写点是唯一的
         * `applyFrameToParts`（它同时承载 status 与 requiresAction；在此二次调用
         * 在帧序下恒为空写，构成双写口径分裂面）。
         *
         * GF 分支服务上述两条没有结果帧的收敛路径：pending/cancelled 与本地 failed/unknown
         * 都可由后端权威结局纠正；其它已终态段仍保持 first-wins。
         *
         * 批2（权威翻转）：原先直接改 `item.pendingCall` 的那一半已删除 —— 挂起卡是段的派生结果。
         */
        applyFrontendToolTerminal(toolCallId: string, status: ToolRunStatus | 'approved' | null): void {
            // approved 并入 running（同 applyPendingTerminal 映射）
            const mapped: ToolRunStatus | null = status === null ? null : status === 'approved' ? 'running' : status
            let wroteStatus = false
            for (const item of this.messages) {
                const partIndex = item.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === toolCallId)
                const part = partIndex >= 0 ? item.parts[partIndex] : undefined
                if (!part || part.kind !== 'tool') {
                    continue
                }
                const generative = part.kind2 === 'FRONTEND' && part.name === GENERATIVE_FORM_TOOL
                const wrote = generative
                    ? canApplyGenerativeToolTerminal(item, partIndex, part, mapped)
                    : canApplyGenericToolTerminal(item, partIndex, part, mapped)
                wroteStatus = wrote || wroteStatus
            }
            if (wroteStatus) {
                // 只有真的写了状态才清占位；占位 unknown 的空写不得先删账。
                historyPlaceholderStatusIds.delete(toolCallId)
            }
            if (mapped === 'rejected' || mapped === 'cancelled') {
                delete this.unsubmittedFormValues[toolCallId]
                clearFormDraft(toolCallId)
                clearFormRejection(toolCallId)
            }
            this.writeMirrorNow()
        },

        /**
         * 跨任务 mismatch 已由后端单写者结算为 {@code REJECTED_ARGUMENTS/TASK_CONTEXT_MISMATCH}，
         * 409 响应不携带终态帧：本地目标段收敛为只读已结算（保留结构化 mismatch 标记、不写提交值），
         * 只清理本次条目的表单/队列/恢复队列/提交态；其他真实待决卡与挂起态不受影响。
         */
        applyContextMismatchSettled(toolCallId: string): void {
            this.clearGateSubmission(toolCallId)
            for (const message of this.messages) {
                const part = findToolPart(message, toolCallId)
                if (!part) {
                    continue
                }
                this.upsertToolPart(message, {
                    toolCallId,
                    name: part.name,
                    kind2: part.kind2,
                    status: 'rejected',
                    decision: 'rejected',
                    decidedAt: part.decidedAt ?? Date.now(),
                    submittedValues: undefined,
                    reason: null,
                    userTextCode: TASK_CONTEXT_MISMATCH,
                    userTextArgs: undefined,
                    requiresAction: false
                }, false)
                const settled = findToolPart(message, toolCallId)
                if (settled) {
                    settled.exportFilterDraft = undefined
                }
                deriveProjections(message)
            }
            this.restoredPendingQueue = this.restoredPendingQueue.filter((entry) => entry.toolCallId !== toolCallId)
            delete this.unsubmittedFormValues[toolCallId]
            clearFormDraft(toolCallId)
            clearFormRejection(toolCallId)
            frontendToolsInFlight.delete(toolCallId)
            this.settleActiveForm(toolCallId)
            this.discardQueuedForm(toolCallId)
        },

        /**
         * 工具帧 → `parts` 的唯一写点（对话时序包 批1 建立、批2 起是权威写口）：
         * 与批1 的 `upsertToolRun` 同语义（按 toolCallId 就地 spread 合并，不产生重复段），
         * 差别只在写的是段序列。本 action 是 `utils/parts.ts` 纯函数的**薄包装**（既有调用点与
         * 测试沿用 action 形态，纯函数层可独立单测）。
         *
         * 新建时先**封口末尾的流式段**（工具调用之后到达的正文属于新的一段，seg 单调递增）；
         * `createIfMissing=false` = 只更新语义（段已存在才写；③b D5 起 suspended 帧不再用此形态，
         * 见 utils/parts.ts 的 suspended 支）。status 省略时保留段上原值，理由见 {@link ToolPartPatch}。
         */
        /**
         * 批4④ A5'/D4：折叠块展开态写动作。blockId = groupParts 产出的稳定组 id
         * （`${messageId}:${toolCallId}` / `${messageId}:reasoning-${seg}` 命名空间）；expanded 为显式三态值（D-C6），
         * 由 AiPanel 经 isBlockExpanded 与 isDefaultExpanded 合成最终展开态。
         */
        setBlockExpanded(blockId: string, expanded: boolean): void {
            this.expandedBlocks[blockId] = expanded
        },

        upsertToolPart(message: ChatMessage, patch: ToolPartPatch, createIfMissing = true): void {
            writeToolPart(message, patch, createIfMissing)
            if (patch.status !== undefined) {
                const written = findToolPart(message, patch.toolCallId)
                if (written && written.status === patch.status) {
                    // 实际写段成功后才清占位（no-op / 未建段不得先删账）。
                    historyPlaceholderStatusIds.delete(patch.toolCallId)
                }
            }
        },

        /**
         * `start_export` 成功且取得真实作业号后导航到该任务的导出向导。
         *
         * <p>以 `toolCallId` 去重：重连/重放同一帧不会重复导航；已停在同一任务时静默。
         * 导航成功静默；失败只说明"作业已启动，但页面未能打开" —— 作业在后端照常运行。
         */
        navigateExportStartedOnce(toolCallId: string, taskId: string): void {
            if (exportStartedNavigated.has(toolCallId)) {
                return
            }
            exportStartedNavigated.add(toolCallId)
            const current = router.currentRoute.value
            if (current.name === ROUTE_NAMES.exportWizard && String(current.query.taskId ?? '') === taskId) {
                return
            }
            void router.push({name: ROUTE_NAMES.exportWizard, query: {taskId}}).then((failure) => {
                if (failure) {
                    ElMessage.warning(translate('ai.notice.exportStartedNavFailed'))
                }
            }).catch((error) => {
                logCaughtError(error, 'ai:export-started')
                ElMessage.warning(translate('ai.notice.exportStartedNavFailed'))
            })
        },

        /**
         * 批 D · D3（问题 6）：AI 触发作业后把"任务号 + 作业号"同步给工作区页面。
         *
         * 作业号只读 `target.jobId`，任务号取工具段 args 的 `taskId`，再调页面自己注册的能力
         * （{@link START_JOB_SYNC}：`export.syncJob`）。页面 handler 负责"绑定 + 进跟踪"
         * （既有 `resumeJobs()`），AI 侧不 import 任何视图。
         *
         * 两处行为：
         * 1. **AR-08 事件驱动刷新**：只要作业号取到了就通知任务中心（`taskStore.notifyJobEvent`）——
         *    用户在任务中心时向导页并没有挂载（没有页面 handler），但列表同样需要这一次事实更新。
         *    三条件（在途 / 可见 / 观察窗）由 task store 判，这里只负责"事件发生了"。
         * 2. **一次有界自动恢复**：handler 返回 `{ ok:false, reason }` 或直接抛错时，仍在原会话/轮次
         *    才自动补一次；连续失败才显示定稿提示，内部 reason 与异常原文不上屏。
         *
         * 作业号 / 任务号任一取不到即静默跳过：作业在后端照常跑，用户回到向导页时
         * `loadTask → resumeJobs` 仍会接上。
         */
        armStartJobSync(message: ChatMessage, frame: Extract<SseFrame, { type: 'tool_result' }>): void {
            const handlerName = START_JOB_SYNC[frame.name]
            if (!handlerName || frame.outcome !== 'ok') {
                return
            }
            const jobId = jobIdOfToolResult(frame.result, frame.target ?? null)
            if (jobId === null) {
                return
            }
            const part = findToolPart(message, frame.toolCallId)
            const args = part ? parseToolArgs(part.args) : null
            const taskId = args ? toTaskIdText(args.taskId) : null
            if (taskId === null) {
                return
            }
            // AR-08：作业真的起来了（事件后）—— 任务中心那边按"在途 + 可见"决定是否拉一次列表。
            // 与页面能力是否注册无关：这一句是**工具结果驱动**的刷新入口，不是前端空转。
            // 无活动 pinia（单测直接调 store、未装 pinia）时跳过：那是测试装配，不是运行期现场。
            if (getActivePinia()) {
                useTaskStore().notifyJobEvent(frame.name)
            }
            // 作业已真实创建：按 toolCallId 去重导航一次。导航**不依赖**页面 handler 是否已注册；
            // 成功静默，失败只说"作业已启动但页面未打开"，绝不说成作业未启动。
            if (frame.name === 'start_export') {
                this.navigateExportStartedOnce(frame.toolCallId, taskId)
            }
            const handler = getPageHandler(handlerName)
            if (!handler) {
                return
            }
            const entrySessionEpoch = sessionEpoch
            const round = captureRound(this.sessionId, frame.runId ?? this.activeRunId ?? null)
            const stillCurrent = (): boolean => entrySessionEpoch === sessionEpoch
                && isStillSameRound(round, this.sessionId, this.activeRunId ?? null)
            const attempt = async (): Promise<{ reason: string | null } | null> => {
                try {
                    return startJobSyncFailure(await handler({taskId, jobId, toolCallId: frame.toolCallId}))
                } catch (error) {
                    logCaughtError(error, 'ai:job-sync')
                    return {reason: null}
                }
            }
            void (async () => {
                let failure = await attempt()
                if (failure !== null && stillCurrent()) {
                    failure = await attempt()
                }
                if (failure !== null && stillCurrent()) {
                    this.noticeStartJobSyncFailure()
                }
            })()
        },

        /**
         * 作业同步连续失败后的可见回执（`ai.notice.startJobSyncFailed`）。
         *
         * 走通知槽而不是错误卡：作业本身在后端正常运行，失败的是"页面跟踪面没接上"这一步 ——
         * 这是提示级事实，不是轮次错误（错误卡会让人以为作业没起来）。
         */
        noticeStartJobSyncFailure(): void {
            setNotice(this, 'ai.notice.startJobSyncFailed', undefined, 'warning')
        },

        /**
         * `start_review` 真实工具结果到达（`tool_result outcome=ok`，含停止轮已受理结果与
         * 历史权威结果）后，请导入向导只读刷新当前任务快照（`import.syncReview`）一次。
         *
         * <p>普通 200 accepted 只代表批准受理，不代表异步分配已落库，不得提前刷新；失败/取消不触发。
         * 409 幂等受理仍在 confirm 兜底分支基于后端既有分配事实调用本方法一次。同一会话/身份/
         * 任务/工具调用只调用一次；同步未完成只在原现场（同会话、同身份、工作区仍绑定任务号）
         * 发一条中性提示。
         */
        syncReviewFromToolResult(frame: Extract<SseFrame, {type: 'tool_result'}>): void {
            if (frame.name !== 'start_review') {
                return
            }
            const pendingKey = pendingReviewSyncKey(this.sessionId, frame.toolCallId)
            const pending = pendingReviewSyncs.get(pendingKey) ?? null
            pendingReviewSyncs.delete(pendingKey)
            if (frame.outcome !== 'ok') {
                return
            }
            const part = this.messages
                .map((message) => findToolPart(message, frame.toolCallId))
                .find((value): value is ToolPart => value !== null) ?? null
            if (!part || part.name !== 'start_review' || part.status !== 'succeeded') {
                return
            }
            const sync = pending
                ?? reviewTaskSyncOf(part, frame.toolCallId, this.sessionId, this.sessionIdentity)
            if (sync !== null) {
                this.syncReviewTaskAfterAccepted(sync)
            }
        },

        /** 历史/镜像恢复出的 `start_review` 权威成功结果同样触发一次只读同步（失败/待决不触发）。 */
        syncReviewFromAuthoritativeHistory(): void {
            const seen = new Set<string>()
            for (const message of this.messages) {
                for (const part of message.parts) {
                    if (part.kind !== 'tool' || part.name !== 'start_review' || seen.has(part.toolCallId)) {
                        continue
                    }
                    seen.add(part.toolCallId)
                    if (part.status !== 'succeeded' || reviewResultOf(part) === null) {
                        continue
                    }
                    if (part.outcome !== undefined && part.outcome !== 'ok') {
                        continue
                    }
                    const sync = reviewTaskSyncOf(part, part.toolCallId, this.sessionId, this.sessionIdentity)
                    if (sync !== null) {
                        this.syncReviewTaskAfterAccepted(sync)
                    }
                }
            }
        },

        /**
         * 复核真实结果/历史权威结果/409 已成立后，请导入向导只读刷新当前任务快照一次。
         *
         * <p>只尝试一次，不自动补试；handler 未注册时静默。同步未完成只在**原现场**
         * （同会话、同身份、工作区仍绑定提交时任务号）发一条中性提示，内部 reason 与异常原文不上屏。
         */
        syncReviewTaskAfterAccepted(sync: ReviewTaskSync): void {
            const handler = getPageHandler('import.syncReview')
            if (!handler) {
                return
            }
            const requestKey = reviewTaskSyncRequestKey(sync)
            if (reviewSyncRequested.has(requestKey)) {
                return
            }
            reviewSyncRequested.add(requestKey)
            const isStillCurrent = (): boolean => {
                if (this.sessionId !== sync.sessionId || !isSameIdentity(sync.identity, this.sessionIdentity)) {
                    return false
                }
                const workspaceTaskId = useWorkspaceStore().taskId
                return workspaceTaskId !== null && String(workspaceTaskId) === sync.taskId
            }
            void (async () => {
                let synced = false
                try {
                    synced = typeof await handler({taskId: sync.taskId, toolCallId: sync.toolCallId}) === 'string'
                } catch (error) {
                    logCaughtError(error, 'ai:review-task-sync')
                }
                if (!synced && isStillCurrent()) {
                    setNotice(this, 'ai.notice.reviewSyncPending', undefined, 'warning')
                }
            })()
        },

        /**
         * 段仍无结论（pending / running）时**中性收敛**为 `unknown`（结局未知）。
         *
         * <p>只用于"这一轮的结局再也不会有人写"的出口（换轮 / 409 已决但后端没给可翻译状态）：
         * 不写 failed（不能把已成功误判成失败）、不写 cancelled（不是用户决策）、不新建段。
         */
        settleUnfinishedToolPart(message: ChatMessage, toolCallId: string): void {
            const part = findToolPart(message, toolCallId)
            if (!part || (part.status !== 'pending' && part.status !== 'running')) {
                return
            }
            this.upsertToolPart(message, {
                toolCallId,
                name: part.name,
                kind2: part.kind2,
                status: 'unknown',
                requiresAction: false
            }, false)
            deriveProjections(message)
        },

        /**
         * `isStillHere=false` 的出口：轮次已不在场（新轮 / 换会话）时把本段中性收口，避免永久 running。
         *
         * <p>**同一 run 的宿主仍是本轮宿主时不动作** —— 那是重挂/重放在同一轮里接管，段的终态由
         * 帧写点给出（此处收成 unknown 反而会盖掉刚重建出来的真实结局）。
         */
        settleAbandonedToolPart(message: ChatMessage, toolCallId: string): void {
            if (activeRoundHostId !== null && activeRoundHostId === message.id) {
                return
            }
            this.settleUnfinishedToolPart(message, toolCallId)
        },

        /** 恢复事实不足时不执行；unknown 只描述这份真实的不确定性，并释放后端等待。 */
        async canSettleUncertainRecoveryTool(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>,
            round: RoundGuard
        ): Promise<boolean> {
            const result = UNCERTAIN_RECOVERY_TEXT
            const submitted = await this.submitFrontendToolResult(
                frame.toolCallId,
                result,
                'frontend-executor',
                false,
                frame.runId ?? this.activeRunId ?? undefined,
                'unknown'
            )
            if (!isStillSameRound(round, this.sessionId, this.activeRunId ?? null)) {
                return false
            }
            if (submitted.duplicate) {
                // 409 已由 submitFrontendToolResult 按响应体落后端权威结局，本地未知不得反向覆盖。
                return false
            }
            this.upsertToolPart(message, {
                toolCallId: frame.toolCallId,
                name: frame.name,
                kind2: 'FRONTEND',
                status: 'unknown',
                result: UNCERTAIN_RECOVERY_TEXT,
                userTextCode: 'UNCERTAIN_RECOVERY',
                requiresAction: false
            })
            // 这里只能证明“这一条工具的执行事实未知”，不能提前宣称整轮已结束；其它待决卡仍可继续。
            message.recoveryGap = true
            this.markRecoveryGap('snapshot-unavailable')
            deriveProjections(message)
            this.clearSuspendedIfNoOtherConfirms(frame.toolCallId)
            if (!submitted.ok) {
                setNotice(this, 'ai.panel.toolResult.UNCERTAIN_RECOVERY', undefined, 'warning')
            }
            return submitted.ok
        },

        /**
         * 执行前端工具并把结果回灌（三级可用性兜底 + **统一超时预算**在 utils/frontend-tools.ts）。
         *
         * 预算优先按帧里的 `expiresAt` 绝对剩余期限折算并预留回灌 POST 上限；缺失时保留
         * `timeoutSeconds` 兼容路径（默认 120s → 60s）。本函数必须等 `executeFrontendTool`
         * 返回才发 POST，因此预算是"回灌一定发出"的保障（issue#6）。
         * `generative_form` 不走本函数（帧 handler 特判 `openGenerativeForm`），其挂起等的是
         * 用户填写，不受本预算影响。
         *
         * <p>顺序口径（P03）：**先回灌受理、再写段终态**。回灌是真实 await 窗口（最坏 60s），
         * 窗口内段保持 `running` 才可能被「停止」取消；只在后端受理后、且仍在同轮时才落最终状态。
         *
         * @param guard 入队时捕获的轮次现场（B2）。省略 = 入口即现场（直接调用方）。
         */
        async runFrontendTool(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>,
            guard?: RoundGuard
        ): Promise<void> {
            // 轮次现场在**入队时**捕获下来，回到现场再比一次
            // —— 丢弃判据 = "本轮已被真正换掉"（新消息 / 重挂 / 换会话 / 停止），而不是
            // "AbortController 引用变了"。挂起收流会在 `send()` 的 finally 里把 `currentAbort` 置 null，
            // 决策后的同轮重连还会换新 controller，但那一轮**尚未结束** —— 慢前端工具的结局必须照常
            // 写段终态并回灌（否则段恒 `running`，后端只能等满 120s 前端工具上限出 `FRONTEND_TIMEOUT`）。
            const round = guard ?? captureRound(this.sessionId, frame.runId ?? this.activeRunId ?? null)
            if (this.versionStopped) {
                return
            }
            // B2：排队期间已停止 / 换会话 / 换轮 ⇒ 本动作**零副作用**：不推进 UI 轮次 token
            //（那会把 `abortUiOperations()` 落下的停止位重新放开）、不写段、不动浏览器、不回灌。
            if (!isStillSameRound(round, this.sessionId, this.activeRunId ?? null)) {
                return
            }
            // 同一 toolCallId 的执行去重。回灌受理前段仍是 running，
            // 重复投递 / 重连重放的请求帧不再被段状态挡住 —— 无占位就会再跑一遍（二次浏览器副作用）。
            // 占位范围 = 执行 → 回灌受理结束；`finally` 释放。
            if (frontendToolsInFlight.has(frame.toolCallId)) {
                return
            }
            frontendToolsInFlight.add(frame.toolCallId)
            try {
                await this.canRunFrontendToolAttempt(message, frame, round)
            } finally {
                frontendToolsInFlight.delete(frame.toolCallId)
            }
        },

        /** 锁被占用时等待持锁方权威结局；仅锁能力不可用时由本端走未知活性出口。 */
        async canRunFrontendToolAttempt(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>,
            round: RoundGuard
        ): Promise<boolean> {
            const runId = frame.runId ?? this.activeRunId
            if (!runId || !isStillSameRound(round, this.sessionId, this.activeRunId ?? null)
                || this.stopped || this.stoppedRunId === runId
                || hasStoppedRun(this.sessionId, runId, this.sessionIdentity)) {
                return false
            }
            const fenced = await withFrontendToolFence(
                this.sessionIdentity,
                this.sessionId,
                runId,
                frame.toolCallId,
                () => this.canExecuteFencedFrontendTool(message, frame, round, runId)
            )
            if (!fenced.acquired && isStillSameRound(round, this.sessionId, this.activeRunId ?? null)) {
                if (typeof fenced.failed !== 'boolean' || !fenced.failed) {
                    // 锁已由他端持有：他端负责执行与回灌，本端只等既有结果帧/恢复通道的权威结局。
                    return false
                }
                // 幂等导航可在锁不可用时安全重放；其它动作维持既定未知活性出口。
                if (frame.name !== 'navigate_to') {
                    return await this.canSettleUncertainRecoveryTool(message, frame, round)
                }
                return await this.canExecuteFencedFrontendTool(message, frame, round, runId)
            }
            return fenced.value ?? false
        },

        async canExecuteFencedFrontendTool(
            message: ChatMessage,
            frame: Extract<SseFrame, { type: 'frontend_tool_request' }>,
            round: RoundGuard,
            runId: string
        ): Promise<boolean> {
            const identity = this.sessionIdentity
            const sessionId = this.sessionId
            const journal = readFrontendToolJournal(identity, sessionId, runId, frame.toolCallId)
            const completed = journal?.state === 'completed' ? journal : null
            if ((typeof round.recovery === 'boolean' && round.recovery) && completed === null) {
                let recovery = recoveryEntriesByRun.get(runId)
                let entry = recovery?.byToolCallId.get(frame.toolCallId)
                if (typeof recovery?.trusted !== 'boolean' || !recovery?.trusted || entry === undefined) {
                    try {
                        const current = await aiApi.runsCurrent(sessionId)
                        if (!isStillSameRound(round, this.sessionId, this.activeRunId ?? null)
                            || hasStoppedRun(sessionId, runId, identity)) {
                            return false
                        }
                        if (current.runId !== null && current.runId !== runId) {
                            return false
                        }
                        if (current.runId === runId) {
                            rememberRecoveryEntries(runId, current)
                            recovery = recoveryEntriesByRun.get(runId)
                            entry = recovery?.byToolCallId.get(frame.toolCallId)
                        } else if (entry !== undefined) {
                            // 旧快照里的 PENDING 已被新的空态取代，不能再拿它证明“仍未执行”。
                            recovery = undefined
                            entry = undefined
                        }
                    } catch (error) {
                        logCaughtError(error, 'stores/ai.ts:12947')
                        if (entry !== undefined) {
                            recovery = undefined
                            entry = undefined
                        }
                        if (!isReplaySafeWithoutSnapshotFact(frame.name) && (typeof recovery?.trusted !== 'boolean' || !recovery?.trusted)) {
                            return await this.canSettleUncertainRecoveryTool(message, frame, round)
                        }
                    }
                }
                const fact = snapshotExecutionFact(entry)
                if (fact === 'settled' || fact === 'claimed') {
                    return false
                }
                const newSinceTrustedSnapshot = (typeof recovery?.trusted === 'boolean' && recovery?.trusted) && entry === undefined
                if (fact !== 'not-executed' && !newSinceTrustedSnapshot
                    && !isReplaySafeWithoutSnapshotFact(frame.name)) {
                    return await this.canSettleUncertainRecoveryTool(message, frame, round)
                }
            }
            if (journal?.state === 'claimed' && frame.name !== 'navigate_to') {
                return await this.canSettleUncertainRecoveryTool(message, frame, round)
            }
            const executionToken = createPageIdToken()
            if (completed === null) {
                canWriteFrontendToolJournal({
                    token: executionToken,
                    sessionId,
                    runId,
                    toolCallId: frame.toolCallId,
                    state: 'claimed',
                    updatedAt: Date.now()
                }, identity)
            }
            beginUiTurn(runId)
            // 批2：本地执行开跑即落 running（只更新语义 —— 段由 frontend_tool_request 帧建好；
            // 段不再等动作）——前端工具段生命周期 pending→running→终态，与确认门放行同口径。
            // 先让出同步窗口：request 帧的 pending 段必须先落盘（m-R2 写点①的同步可观测语义）
            await Promise.resolve()
            if (!isStillSameRound(round, this.sessionId, this.activeRunId ?? null)) {
                return false
            }
            this.upsertToolPart(message, {
                toolCallId: frame.toolCallId,
                name: frame.name,
                kind2: 'FRONTEND',
                status: 'running',
                requiresAction: false
            }, false)
            deriveProjections(message)
            // 已完成台账只允许重放真实结局；没有台账且获准执行时才调用执行器。
            let execution: Awaited<ReturnType<typeof executeFrontendTool>> | null = completed !== null
                ? {
                    outcome: completed.outcome ?? 'unknown',
                    availability: 'available',
                    result: completed.result ?? '',
                    ...(completed.code !== undefined ? {code: completed.code} : {})
                }
                : null
            if (execution === null && completed === null) {
                try {
                    execution = await executeFrontendTool({
                        name: frame.name,
                        toolCallId: frame.toolCallId,
                        runId,
                        args: parseToolArgs(frame.args),
                        budgetMs: deriveFrontendToolBudgetMs(frame.timeoutSeconds),
                        expiresAt: frame.expiresAt,
                        ...(identity !== null && sessionId !== ''
                            ? {
                                navigation: {
                                    identityFingerprint: identityFingerprint(identity),
                                    sourceSessionId: sessionId
                                }
                            }
                            : {})
                    })
                } catch (error) {
                    logCaughtError(error, 'stores/ai.ts:13021')
                    execution = null
                }
            }
            if (!isStillSameRound(round, this.sessionId, this.activeRunId ?? null)) {
                return false
            }
            canWriteFrontendToolJournal({
                token: executionToken,
                sessionId,
                runId,
                toolCallId: frame.toolCallId,
                state: 'completed',
                updatedAt: Date.now(),
                result: execution?.result ?? EXECUTOR_CRASH_TEXT,
                outcome: execution?.outcome ?? 'failed',
                ...(execution?.code !== undefined ? {code: execution.code} : {})
            }, identity)
            const isStillHere = (): boolean => isStillSameRound(round, this.sessionId, this.activeRunId ?? null)
                && !this.stopped && this.stoppedRunId !== runId && !hasStoppedRun(sessionId, runId, identity)
            if (execution === null) {
                // P03/F4：异常同样要**回灌失败事实** —— 只落本地 failed 的话，后端的挂起条目只能等满
                // 120s 前端工具上限（`FRONTEND_TIMEOUT`），这一轮也挂在那不动。回灌用 cancelled=false +
                // outcome='failed'（这是"确定性失败"，不是用户取消，故不写 cancelled）。
                // 停止/换轮后**不覆盖** —— 停止已把段收成 cancelled，晚到的异常结论不该把它翻成失败。
                let accepted = false
                let duplicate = false
                if (isStillHere()) {
                    const crashSubmit = await this.submitFrontendToolResult(
                        frame.toolCallId,
                        EXECUTOR_CRASH_TEXT,
                        'frontend-executor',
                        false,
                        runId,
                        'failed'
                    )
                    accepted = crashSubmit.ok
                    duplicate = crashSubmit.duplicate === true
                }
                if (isStillHere()) {
                    if (duplicate) {
                        // 409 已落权威终态（含 mismatch 的只读 rejected）：与主执行路径同口径，
                        // 不把已结算段回写为通用失败。
                        this.settleUnfinishedToolPart(message, frame.toolCallId)
                    } else {
                        this.upsertToolPart(message, {
                            toolCallId: frame.toolCallId,
                            name: frame.name,
                            kind2: 'FRONTEND',
                            status: 'failed',
                            result: EXECUTOR_CRASH_TEXT,
                            userTextCode: 'FRONTEND_EXECUTOR_FAILED',
                            requiresAction: false
                        })
                        deriveProjections(message)
                    }
                } else {
                    this.settleAbandonedToolPart(message, frame.toolCallId)
                }
                return accepted
            }
            // await 返回后比对**轮次现场** —— 只有"真正换轮"（`send()` 起新轮 /
            // `reattachActive()` 重挂 / `adoptFreshSession()` 换会话 / `stop()` 取消本轮）才丢弃晚到
            // 结局：段终态写与回灌 POST（`submitFrontendToolResult`）整体不落，防晚到结局覆盖已收尾
            // 现场 / 向已取消轮或新轮回灌。挂起收流（`StreamCloseInfo.suspended`）与决策后的同轮重连
            // **不**递增纪元 ⇒ 工具回灌照常（C-1 的原始缺陷即栽在"controller 引用变了"这条判据上）。
            // 本轮正常结束（done）后晚到的执行器同属本轮：段落真实结局、回灌交给 409 幂等收敛，
            // 不把卡留在 running 假态（后端此时已超时/取消，重复回灌只会被幂等拒绝）。
            if (!isStillHere()) {
                // #4：轮次已不在场 ⇒ 中性收敛（不留永久 running；不误判 failed）
                this.settleAbandonedToolPart(message, frame.toolCallId)
                return false
            }
            // 批3③a A8 → 批 A：8 态落卡（下载类或已发生浏览器副作用的到期可落 unknown；
            // rejected/blocked/cancelled/skipped 各有落点，不再一律折成 failed）。
            const status: ToolRunStatus = toolStatusOfOutcome(execution.outcome)
            // **先回灌受理，再写最终状态**。回灌是一段真实 await 窗口（最坏 60s）：
            // 这段里用户仍可点「停止」，而 `cancelRoundParts` 只收 pending/running 的**未提交**段 —— 先把段写成
            // succeeded 就等于把这个窗口关掉（本轮已停、卡却仍写「已成功」）。顺序反过来之后：
            // 窗口内段仍是 running（可被停止取消），后端受理后**仍在同轮**才落终态。
            const submitted = await this.submitFrontendToolResult(
                frame.toolCallId,
                execution.result,
                'frontend-executor',
                false,
                runId,
                execution.outcome,
                execution.code
            )
            // 回灌窗口内可能已停止/换轮：本地已收口的 cancelled（或新轮现场）不得被旧结局覆盖。
            if (!isStillHere()) {
                this.settleAbandonedToolPart(message, frame.toolCallId)
                return false
            }
            if (submitted.duplicate) {
                // #3：409 DUPLICATE = 该 toolCallId 已有裁决（第一次执行真的成功了 / 他端先提交）。
                // 后端权威终态已由 `applyFrontendToolTerminal` 就地纠正（failed/unknown/pending/running
                // → mapped）—— 本地这次重复执行的 outcome **不得覆盖它**（否则"已成功"被写成"失败"）。
                // mapped 缺失（旧后端不带 status）时退到中性收敛，绝不把 running 留成永久卡。
                this.settleUnfinishedToolPart(message, frame.toolCallId)
                // 本页签这次回灌没有被受理（他人已决）：调用方的临时挂起态按"无人卡"口径收口。
                return false
            }
            if (!submitted.ok) {
                // F6：回灌没被受理（非 duplicate：网络/服务端错误、缺 runId、格式化被拒…）⇒ 本地这次执行
                // 的结论**不能自称终态**（后端根本没收下）。保留后端规范文本（`message` / `rejected`），
                // 段收成中性 `unknown`（结局未知）；已终态的段（帧已给结论）保持原值。
                const detail = submitted.rejected ?? submitted.message ?? ''
                const part = findToolPart(message, frame.toolCallId)
                if (!part || !isFrameDecidedPendingStatus(part.status)) {
                    this.upsertToolPart(message, {
                        toolCallId: frame.toolCallId,
                        name: frame.name,
                        kind2: 'FRONTEND',
                        status: 'unknown',
                        ...(detail !== '' ? {reason: detail} : {}),
                        requiresAction: false
                    }, false)
                    deriveProjections(message)
                }
                return false
            }
            // 批2：浏览器侧执行结局落段（工具段在此之前由 frontend_tool_request 建好），投影随段派生
            this.upsertToolPart(message, {
                toolCallId: frame.toolCallId,
                name: frame.name,
                kind2: 'FRONTEND',
                status,
                result: execution.result,
                ...(execution.userTextCode !== undefined ? {userTextCode: execution.userTextCode} : {}),
                ...(execution.userTextArgs !== undefined ? {userTextArgs: execution.userTextArgs} : {}),
                requiresAction: false
            })
            deriveProjections(message)
            // unknown 只保留内部结局（段 status/result 已落），不产生用户可见通知；
            // failed/unavailable 等确定失败仍照常提示。
            if (execution.outcome !== 'unknown'
                && (execution.availability === 'degraded' || execution.availability === 'unavailable')) {
                if (execution.userTextCode) {
                    setNotice(this, `ai.panel.toolResult.${execution.userTextCode}`, execution.userTextArgs)
                } else {
                    setRawNotice(this, execution.result)
                }
            }
            // AI 可视可操作专项：把原语运行时的一次性播报同步给面板
            this.syncUiRuntimeState()
            return true
        }
    }
})
