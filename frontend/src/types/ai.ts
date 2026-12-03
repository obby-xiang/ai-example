/**
 * AI 侧契约（一轮对话 / HITL 确认 / 前端工具回灌 / 健康探测 / 历史恢复）。
 *
 * 核对源：backend/.../ai/web/AiChatRequest.java、ConfirmRequest.java、
 *         FrontendToolResultRequest.java、AiController.java（端点与响应体现场）
 */

import type {
  SseFrame,
  SseTimeoutStage,
  ContextUsage,
  PendingToolCallSnapshot,
  PendingStatus,
  ToolKind,
  ToolOutcome,
  ToolPreflight,
  ToolPreflightSummary,
  TruncationNoticeCode
} from './sse'
import type { FormSpec, FormValueIssue } from './form-schema'
import type { TaskStatus } from './task'
import type { ResultView } from './resultview'
import type { SheetToolMeta } from '@/utils/sheet-tools'
import type { ErrorCard } from '@/utils/error-card'
import type { ExportFilterItemInput, ExportJobInput } from './export-filter'

declare module './sse' {
  interface SseToolResultFrame {
    /** 工具结果的用户文案稳定代码；缺省表示沿用 result 原文。 */
    userTextCode?: string | null
    /**
     * 用户文案的**结构化插值**（与 `userTextCode` 配套，2026-10-30 结构化批）。
     *
     * <p>为什么需要：`userTextCode` 只说"用哪条词条"，词条里的 `{id}` 一类插值过去只能从
     * **中文回执文本里正则反解**（如「本轮已创建任务 #12」）。有了本键，界面按 `code + args`
     * 直接 `t(code, args)`，不再解析自然语言。
     * 后端尚未发该键 ⇒ 缺省（界面按"无插值"渲染，见 AiPanel#toolResultText 的适配点）。
     */
    userTextArgs?: Record<string, unknown> | null
  }

  interface SseFrontendToolResultFrame {
    userTextCode?: string | null
    userTextArgs?: Record<string, unknown> | null
  }
}

/**
 * 工作区上下文（AiChatRequest.Context）。
 *
 * **键集 = 后端 `AiChatRequest.Context` 的 6 个顶层字段**：page / taskType / step / taskId /
 * taskStatus / extra。后端 `Context` 带 `@JsonIgnoreProperties(ignoreUnknown = true)`（由
 * `ContextFieldGate` 白名单化 + 计数降级），但**多写的键仍会被闸门丢弃**，等于静默失效 ——
 * 所以 `taskStatus` 这类有后端消费面的字段必须**顶层**上报，不能塞进 `extra`；
 * 工作区其余自由信息才进 `extra`。
 *
 * page/taskType/step 三个标签决定本轮披露给模型的工具子集（见 types/tools.ts 的 ToolScope）；
 * taskStatus 作为真实业务状态供预检与域层使用，不单独决定 `start_export` 的披露或授权。
 */
export interface AiChatContext {
  /** 页面标签：任务中心 / 导出向导 / 导入向导 / 配置定义 / 数据浏览（ToolScope 的 page:* 口径：tasks/definitions/data） */
  page?: string
  /** 任务类型标签：EXPORT / IMPORT（ToolScope 的 task:* 口径） */
  taskType?: 'EXPORT' | 'IMPORT' | null
    /** 当前步骤 key：SELECT_DEFS / EXPORT / UPLOAD / PRECHECK / IMPORT / PUBLISH */
  step?: string | null
  taskId?: string | null
  /**
   * 当前任务状态（`Task.TaskStatus` 全集）：只认 ACTIVE / COMPLETED / CANCELLED / FAILED；
   * 未知值后端降级为 null。前端只如实上报，不自行推断，也不据此单独决定工具披露或授权。
   */
  taskStatus?: TaskStatus | null
  /** 额外上下文（工作区摘要、数据版本号等自由信息） */
  extra?: Record<string, unknown>
}

/** 一轮对话请求体（POST /api/ai/chat）。 */
export interface AiChatRequest {
  /** 页签会话 id（记忆窗口 CONVERSATION_ID）：sessionStorage 级，跨刷新保持、跨页签不同 */
  sessionId: string
  message: string
  context?: AiChatContext
  /**
   * 客户端请求 id（additive，停止闭环）：发送前生成并写入本页签镜像，后端用它把本轮与
   * "未拿到 runId 的停止"精确关联（取消/取消墓碑）。**不是 runId**，不能用来指定别人的轮。
   */
  clientRequestId?: string
}

/** HITL 确认/拒绝请求体（POST /api/ai/confirm）。 */
export interface ConfirmRequest {
  runId: string
  toolCallId: string
  /** true=放行执行，false=拒绝 */
  approved: boolean
  /** 拒绝原因，会原样回填给模型（放行时可空） */
  reason?: string | null
  /** start_export 批准时提交用户刚编辑的完整配置、筛选值与草案身份。 */
  input?: ExportJobInput
}

/** 确认结果（POST /api/ai/confirm 的响应体，**裸对象**，不套 ApiResponse）。 */
export interface ConfirmResult {
  accepted: boolean
  duplicate: boolean
  runId: string
  toolCallId: string
  status: PendingStatus | string
  approved?: boolean
  reason?: string | null
  executed?: boolean
  wokeInProcessGate?: boolean
  /** 写入者实例标识 */
  storedBy?: string
  note?: string
}

/** 前端工具结果回灌请求体（POST /api/ai/frontend-tool-result）。 */
export interface FrontendToolResultRequest {
  runId: string
  toolCallId: string
  /** 前端执行结果文本（值 JSON），原样作为工具结果回填给模型；cancelled=true 时可省 */
  result?: string
  /** 结果来源标注（默认 http-post），仅用于留档 */
  source?: string
  /**
   * GF-B（GFa 裁决 #2，可选字段）：true = 用户放弃 / 渲染器不可用 ——
   * 条目立刻落 FRONTEND_CANCELLED，不必等超时；与提交共用同一幂等入口。
   */
  cancelled?: boolean
  /**
   * 治理 P0-1：前端执行器的结局八态（`FrontendToolExecution.outcome` 原样回灌）。
   * 后端据此落台账并在 tool_result 帧回发同值；取消路径可不带（`cancelled=true` 已表达结局）。
   */
  outcome?: ToolOutcome
  /**
   * 表格采样元数据（AI 表格工具治理批；additive，可空 = 非表格工具/旧调用方）。
   *
   * <p>后端按白名单过滤后才落日志与台账：**任何业务值（单元格原文 / 条件取值 /
   * scopeSummary）在这里都会被丢弃**，不是靠调用方自觉。
   */
  sheetMeta?: SheetToolMeta
  /**
   * 批 A：前端工具机器码（可选 additive；`UI_*` 闭集）。后端入口只认
   * `^UI_[A-Z_]{2,40}$`，非法值丢弃不报 400；码只进台账/诊断，不进用户可见文案。
   */
  code?: string
}

/** 前端工具回灌结果（响应体同样是裸对象）。 */
export interface FrontendToolResultAck {
  accepted: boolean
  duplicate: boolean
  runId: string
  toolCallId: string
  status: PendingStatus | string
  executed: boolean
  wokeInProcessGate?: boolean
  storedBy?: string
}

/** AI 可用性（GET /api/ai/health；不可用时 HTTP 503 + 同样的体）。 */
export interface AiHealth {
  available: boolean
  /** AI_AVAILABLE 或不可用原因码（AI_UNAVAILABLE / AI_KEY_MISSING / AI_KEY_UNREADABLE / AI_REDIS_UNAVAILABLE） */
  code: string
  model: string
  baseUrl: string
  memoryBackend: string
  sessionTtl: string
  /** 前端工具挂起上限（秒；`app.ai.hitl.frontend-tool-timeout` 的折算值） */
  frontendToolTimeoutSeconds: number
  suspendPoolSize: number
  activeSuspendGates: number
  heldSessions: number
  sessionLockRenewals: number
  /**
   * 会话锁**累计丢锁**次数（续期失败：脚本返 0 或异常）—— additive 观测键。
   * 计数是进程内累计值（不随轮次释放回落）。
   */
  sessionLockLost?: number
  /**
   * 会话锁已降级（跨实例互斥失效，仅剩进程内单值门）—— additive 观测键。
   * 两条来源：①累计丢锁 > 0；②取门时锁服务不可确认（只置持有者降级、不累加丢锁计数）。
   * 缺省 = 该实例未上报此键（旧装配）⇒ 按未知处理，**不得**据此判为健康。
   */
  sessionLockDegraded?: boolean
  resumeOnStartup: boolean
  instanceId: string
  /** ISO 时刻 */
  checkedAt: string
  message?: string
  redis?: Record<string, unknown>
  resilience?: Record<string, unknown>
  cancellations?: Record<string, unknown>
  /**
   * 模型配置专项批①（additive）：当前默认目标的 provider 身份。
   *
   * <p>
   * 批① 复审登记 N3 的口径：快照里没有可用 provider 时，`model`/`baseUrl` 会回落 env 回读，
   * 而 `providerId`/`defaultModelId` 为 null —— 消费者**先判 `providerId == null`** 再决定
   * 要不要相信 `model`（否则会把"env 回读值"当成"配置库里的默认模型"）。
   */
  providerId?: string | null
  defaultModelId?: string | null
  /** 逐 provider 的 key 状态（永不含 key 本身）；合成行 synthetic=true / id=null。 */
  providers?: AiHealthProvider[]
  /**
   * 表格工具开关的有效值 + 进程内计数（AI 表格工具治理批，additive）。
   *
   * <p>
   * `sampleMaxRows` / `projectionMaxColumns` 是**生效值**（已按硬顶收敛）：前端据此收紧采样上界
   * `min(args.limit, sampleMaxRows)`。缺该块（旧后端 / 未装配）⇒ 用硬编码常量兜底，
   * 与治理批之前的行为逐字等价（不引入"健康检查失败就不能用表格"的新故障面）。
   */
  sheet?: AiSheetHealth
}

/** `/health.sheet`（配置面 + 计数面）。四个配置键与 `AiProperties.Sheet` 同源。 */
export interface AiSheetHealth {
  readEnabled: boolean
  writeEnabled: boolean
  /** 有效采样行数上界（= min(配置值, 20)） */
  sampleMaxRows: number
  /** 有效投影列数上界（= min(配置值, 5)；选区路径不适用） */
  projectionMaxColumns: number
  /** 取值来源（当前恒 config） */
  effectiveFrom?: string
  /** 进程内计数（多实例下各实例视图；不作审计结论） */
  counters?: Record<string, number | string>
}

/**
 * `/health.providers[]` 的一行（M5：设置页据此判断"env 兜底还没落库"）。
 *
 * 合成行 = 表为空但 env 有 key 时临时合成的种子行：`id=null`、`source=ENV_SEED`、`synthetic=true`。
 * 全局 Jackson `default-property-inclusion=non_null` 可能省掉 `id` 键 ⇒ **认 `synthetic`**，不要认 `id`。
 */
export interface AiHealthProvider {
  id?: string | null
  code: string
  name: string
  baseUrl?: string
  enabled: boolean
  keyConfigured: boolean
  keyRef: string
  source: string
  /** true = env 兜底合成行（尚未写入配置库） */
  synthetic?: boolean
  /** OK / MISSING / UNREADABLE / DISABLED */
  status: string
}

/** 取消一轮对话的结果（POST /api/ai/cancel/{runId}，裸对象）。 */
export interface AiCancelResult {
  runId: string
  cancelled: boolean
  alreadyCancelled: boolean
  redisFlagWritten: boolean
  wokeInProcess: boolean
  cancelKey: string
  degraded: boolean
  runExists: boolean
  statusBeforeCancel?: string | null
  storedBy?: string
  note?: string
}

/** 会话历史消息（GET /api/ai/history/{sessionId} → data.messages 元素）。 */
export interface AiHistoryMessage extends MessageTruncationFields {
  /** Spring AI MessageType 名称：USER / ASSISTANT / SYSTEM / TOOL */
  type: string
  text: string
  /** 持久化条目的稳定身份（additive）；与 segments[].seq 共同定位持久化 part。 */
  entryId?: string
  /** assistant 的真实展示段序；工具与正文的顺序只认它，缺失时不重建工具顺序。 */
  segments?: Array<{
    kind: 'text' | 'reasoning' | 'tool'
    text?: string | null
    toolCallId?: string | null
    seq: number | string
    /** 本段真实 SSE 帧时刻（后端 Long 字符串或旧 number）；缺省 = 无时间证据，不显示耗时。 */
    startedAt?: number | string
    endedAt?: number | string
    lastFrameAt?: number | string
  }>
  /** 失败终帧的机器码与诊断原文；空白正文的失败条目也据此保留并重建错误卡。 */
  errorCode?: string
  errorMessage?: string
  /** assistant 所属 run 的权威终态；CANCELLED 用于恢复消息级停止事实。 */
  outcome?: string
  /** 状态未确认标记（additive）；与 outcome=UNCONFIRMED 等价，缺省 = 旧载荷/无未确认事实。 */
  unconfirmed?: boolean
  /** transcript 降级标记；DONE 不能抵消这些字段或 code/errorCode 中的 AI_TRANSCRIPT_INCOMPLETE、AI_TRANSCRIPT_WRITE_FAILED。 */
  transcriptDegraded?: boolean
  historyComplete?: boolean
  /** assistant 的 toolCalls（Spring AI AssistantMessage.ToolCall 列表，字段结构由上游协议决定） */
  toolCalls?: Array<{ id?: string; type?: string; name?: string; arguments?: string }>
  /** tool 消息的响应（ToolResponseMessage.ToolResponse 列表） */
  toolResponses?: Array<{
    id?: string
    name?: string
    responseData?: string
    /** 与 tool_result 帧一致的用户文案稳定代码。 */
    userTextCode?: string | null
    userTextArgs?: Record<string, unknown> | null
    /** 历史信封中的结构化任务/作业目标；不从响应文本反解。 */
    target?: Record<string, unknown>
    /**
     * L-78：历史面的**结果视图**（后端按工具名从注册表重新派生，只对成功结局出）。
     * 缺省 = 该工具没有声明视图投影 / 旧载荷 ⇒ 卡面走旧形态（与帧内 `resultView` 同契约）。
     */
    resultView?: ResultView
  }>
  /**
   * R-144（后端历史携带状态）：按 toolCallId 映射的段级真态（挂在带 toolCalls 的 ASSISTANT 消息
   * metadata 上随载荷透出）。缺该字段或条目无 status/outcome ⇒ 段落当前 `unknown` 占位
   * （不伪造成功；kind2 保持 'UNKNOWN'）；resume 重建轮（T4）同样无状态，共用该口径。
   * R-160 M1：已决条目增透决策元数据 —— decision（approved/rejected/cancel，条目态派生）/
   * decidedAt（epoch 毫秒）/ submittedValues（FRONTEND 的 resultText 原文，前端 JSON.parse、
   * 失败兜底 null）。
   */
  toolCallStates?: Record<string, {
    status?: string
    kind?: string
    decision?: string
    decidedAt?: number
    submittedValues?: string
    /**
     * 治理 P0-1：条目结局八态（含契约增量的 skipped）。**有则优先**于 status 经词表映射；
     * 两者都缺 ⇒ 段落 `unknown`，不推断成功或确定失败。
     */
    outcome?: string
    /** 治理 P0-1：错误码（可选，null = 无码）；一期不展示 */
    code?: string | null
    /** 用户文案稳定摘要码；与 toolResponses 同码，供 transcript 历史恢复。 */
    userTextCode?: string | null
    /** 用户摘要的结构化参数，预检等业务列表不从原文反解。 */
    userTextArgs?: Record<string, unknown> | null
    /** 已执行工具的结构化目标；旧 history 缺省时不推断或反解。 */
    target?: Record<string, unknown>
    /**
     * 已结算工具仍保留的预检**展示摘要**（后端在挂起写点与终态写点同源落进 toolCallStates，
     * `/history` 原样透出）。只含 target / impact / conditionSummary / publishMode；
     * `checks` / `reportHash` 属内部预检明细，不从历史新暴露。
     *
     * 缺省 = 旧载荷 / 无预检的工具 ⇒ 卡头回落工具名；同 entryId 重写时后端保证只增不减。
     */
    preflight?: ToolPreflightSummary | null
  }>
  timestamp?: unknown
  /**
   * 所属 runId（additive；服务端条目带则透传，40 条记忆窗口通常不带）。
   * 有则前端把它落到 {@link ChatMessage.runId}，供断流重挂/恢复链路定位 run。
   */
  runId?: string
  /**
   * B5：合成提示的明确类别（`compaction` / `step_limit` / `turn_budget` / `correction`）。
   * 仅作 additive 诊断：展示历史一律丢弃带 `synthetic` 的条目，不据类别补造节点；
   * 真实压缩节点只由 B3 已提交事件恢复。缺省 = 旧后端。
   */
  syntheticKind?: 'compaction' | 'step_limit' | 'turn_budget' | 'correction' | string
  /**
   * 批G · S4：这一条 assistant 是**被用户停止**的半截正文（后端 {@code stopped} 元数据透出）。
   * 前端据此渲染「已停止」，而不是把半句话当完整答案。
   */
  stopped?: boolean
  /**
   * 截断专项：这一条 assistant 因模型输出达到长度上限（{@code finish_reason=length}）而不完整
   * （后端 assistant metadata 的 {@code truncated=true} 经历史通道透出）。
   *
   * <p>与 {@link stopped} 区分：停止是用户决定，截断是上游上限。缺键 = 未截断（旧数据/正常完成），
   * 因此"没说"与"没截断"可区分，前端不得把缺键当 {@code false} 写进段或提示。
   */
  truncated?: boolean
  /**
   * 批次2 / AR-01 第 5 条：该条是<b>合成/系统提示</b>（上下文压缩摘要、工具步数/预算收尾），
   * 不是用户原话、也不是模型答复。后端 `toHistoryItem` 按与写侧同源的判据加本键。
   * B5：带本键的条目一律<b>不进展示历史</b>（含旧后端缺 `syntheticKind` 的情形），
   * 不再转成消息或灰条；真实压缩节点只由 B3 已提交事件恢复。
   */
  synthetic?: boolean
  /**
   * 批次6A 返修 / AR-12：历史 assistant 条目**已有**的思考正文（记忆 metadata 的
   * `reasoningContent`，由历史通道按需透出）。
   *
   * <p>只读展示：前端把它映射成一条 `streaming=false` 的思考段（**不带任何计时字段**），
   * 既不为补全而新写持久化，也不按当前时刻回算耗时。通道没有本键（当前 `/history` 尚未
   * 透出）⇒ 不出思考卡，保持"不伪造"。
   */
  reasoningContent?: string
}

/** 会话历史响应（GET /api/ai/history/{sessionId} 的 data）。 */
/** 已提交压缩事实（B3；`/history.events`）。位置按 `runId` + `anchorToolCallId` 恢复到 parts。 */
export interface AiHistoryCompactionEvent {
  eventId: string
  runId: string
  /** 后端 `RunStore.events` 原样透传，可能是 null。 */
  atMs?: number | null
  anchorToolCallId?: string | null
}

export interface AiHistory {
  sessionId: string
  count: number
  messages: AiHistoryMessage[]
  /** B3 additive：已提交压缩事实（已按 atMs,eventId 升序）；缺省 = 旧后端/无事件。 */
  events?: AiHistoryCompactionEvent[]
  /** B2/B5 additive：更早的展示历史因容量上限未在本机保留（消息流内中性标记，非压缩事件）。 */
  truncated?: boolean
  /**
   * R-154 #16 additive：窗口内条目总数（不受本次切片影响）。
   * 缺省 = 旧后端不支持分页（等价于本次返回即全量）。
   */
  total?: number
  /** 本次切片之前还有更早条目；有则通过 nextCursor 继续向前读取。 */
  hasMore?: boolean
}

/**
 * 会话销毁响应的**客户端清理指令**（DELETE /api/ai/session/{sessionId}）。
 *
 * <p>服务端删不了浏览器 sessionStorage：只回报精确键，前端按此清理。缺字段兼容旧后端。
 *
 * <p><b>Task 4 键形契约（前端已按此实现，后端 `AiSessionPurgeService` 尚未同步）：</b>
 * <ul>
 * <li>`mirrorKey`：`ai-mirror:&lt;tenantId&gt;:&lt;userId&gt;:&lt;sessionId&gt;`（旧形无身份键不再兼容）；</li>
 * <li>`draftPrefix`：`cm.ai.form.draft.&lt;tenantId&gt;:&lt;userId&gt;.`；</li>
 * <li>`draftToolCallIds`：与上面前缀拼成完整键。</li>
 * </ul>
 */
export interface SessionPurgeClientCleanup {
  mirrorKey?: string
  draftPrefix?: string
  draftToolCallIds?: string[]
}

/**
 * 会话销毁响应（裸对象）。`complete/deferred/errors/aborted` 是后台销毁进度，前端不再据此
 * 打扰用户；`clientCleanup` 用于精确清理本页签的镜像/草稿。
 */
export interface SessionPurgeResponse extends Record<string, unknown> {
  complete?: boolean
  aborted?: boolean
  deferred?: unknown[]
  errors?: unknown[]
  clientCleanup?: SessionPurgeClientCleanup
}

// ── 前端展示态（消息模型） ──────────────────────────────────────────────────

/**
 * 工具卡状态：
 * pending=待人确认或待前端执行，running=执行中，succeeded/failed=已结束，
 * rejected=人工拒绝，expired=会话已失效（后端历史为空，挂起态无法续跑），
 * blocked=被渐进披露防线③拦下（DC-14 T1：越 scope 的调用未执行 —— 与"执行失败"不是一回事），
 * unknown=结局未知（未确认成功/失败；执行器超时、历史缺状态/缺 outcome 等"无法判定成败"的
 * 收尾都落此态，**不得**用 succeeded 冒充），
 * cancelled=已取消（用户放弃 / 渲染器不可用 / 整轮取消），
 * skipped=已跳过（上游确定性失败导致本工具未执行；**一等状态**，不是 failed、不是空）。
 */
export type ToolRunStatus =
    'pending'
    | 'running'
    | 'succeeded'
    | 'failed'
    | 'rejected'
    | 'expired'
    | 'blocked'
    | 'unknown'
    | 'cancelled'
    | 'skipped'

/** 工具卡的一次执行记录（同一轮可多次工具调用）。 */
export interface ToolRun {
  toolCallId: string
  name: string
  kind: ToolKind | 'UNKNOWN'
  status: ToolRunStatus
  /** 入参 JSON 字符串（原样展示，可折叠） */
  args?: string
  /** 结果文本摘要 */
  result?: string | null
  /** 拒绝原因 / 失败原因 */
  reason?: string | null
  /** DC-14 T5：结果铸为消息后的消息 id（`tool-<toolCallId>`），供消息级渲染/去重 */
  messageId?: string
}

/** 前端展示用的对话消息。 */
export interface ChatMessage {
  id: string
  role: 'user' | 'assistant' | 'system'
  /** 助手在实时/history/镜像间复用的逻辑身份；当前为 assistant-{runId}。 */
  messageId?: string
  /**
   * 批次2：这条消息所属的 **run**（后端 `start` / `message_start` 帧的 `runId`）。
   *
   * <p>用途 = 断流重挂与恢复链路定位后端 run 的归属证据（不拿 `activeRunId` 猜：
   * 刷新后它可能为空或指向更晚的一轮）。缺键 = 归属不可证明（旧镜像 / 历史通道），
   * 不得回退到别的轮。
   */
  runId?: string
  content: string
  /**
   * 消息的**段序列**：带顺序信息的判别联合 —— 文本段 / 思考段 / 工具段按真实时序交错，
   * 弥补 content + toolRuns + pendingCall 三字段并列、字段间无顺序信息的缺口。
   *
   * 本批口径（**权威翻转后**，对话时序包 批2）：`parts` 是**唯一真值**（面板按它渲染，
   * 帧只写它）；下方 `content` / `reasoning` / `toolRuns` / `pendingCall` 四个字段是同一份
   * 数据的**派生投影**（`utils/parts.ts` 的 `deriveProjections` 是唯一写口，delta / reasoning
   * 高频路径由 store 与段文本锁步 `+=`），保留它们只为存量读点（getter / 镜像 / 外部读）零改动。
   * 任何新写入点都必须写段、再派生 —— 直接写旧字段会与段漂移。
   */
  parts: MessagePart[]
  /** 思考链文本（= reasoning 段 join；L-91 起由 `delta{kind:'reasoning'}` 累积而来） */
  reasoning: string
  toolRuns: ToolRun[]
  /** 当前挂起（待确认 / 待前端执行）的工具调用：= 最后一个 requiresAction 的工具段派生 */
  pendingCall: PendingToolCall | null
  /** 正文生成中 */
  streaming: boolean
  /** 已收到终帧 */
  done: boolean
  /**
   * B4：真实 L2 压缩的紫色过程态起点（客户端锚点，epoch 毫秒）。
   *
   * <p>只由 `heartbeat{phase:'compacting'}` 写、由 `context`/`streaming`/`done`/`error`/本地停止/换轮清除。
   * **纯内存态，不入镜像**（[`AiSessionMirror`] 的字段白名单不含它）⇒ 刷新后不伪造"压缩中"。
   */
  compactingStartedAtMs?: number
  /**
   * 本轮以**断流**收尾（缺 done/error 终帧，ADR-6）—— 消息级事实，入镜像。
   *
   * <p>为什么不复用 `lastRoundOutcome`：那是纯内存轮次态，刷新即丢；失败末条的「继续」入口
   * 必须以消息级事实为准。续收拿到 `start`/终帧后清除（成功轮不再算断流）。
   */
  interrupted?: boolean
  /** 断流原因（additive，入镜像）；缺省为普通 interrupted，首帧超时才写 first-frame。 */
  interruptedReason?: 'interrupted' | 'first-frame'
  /**
   * R-154 #17：消息时间戳（epoch 毫秒或 ISO 字符串，载荷原样透传）。历史路 = 后端历史条目
   * metadata 的 timestamp（AiHistoryMessage.timestamp，后端已回传）；实时 AI 路先以
   * message_start（缺省时 start）帧的 atMs 记录在途兜底，整轮 done/error 终帧的 atMs 确定
   * 最终显示值。仅展示用途，可选、不参与任何判定；入镜像，刷新时恢复原记录，不用当前时间伪造。
   */
  timestamp?: unknown
  /**
   * 已应用过的帧序号（`types/sse.ts` 的 `frameSeq`；R2-1 的重复投递幂等记账）。
   *
   * **内部幂等记账，不入镜像**：`writeMirror` 的 `Pick` 不含本字段（刷新后新消息从空集合起算，
   * 旧帧的"已应用"事实不必跨刷新保留 —— 重挂以 `runSeq.lastSeq` 为准）。
   */
  appliedSeqs?: number[]
  /**
   * R-165 S5c：错误卡（demo v7.7 裁决区 08）—— **内联于对话流、按发生位置插入，绝不做顶部固定**。
   * 挂在本消息上（= 错误发生的那一轮），面板在元信息行之后渲染；分类口径见 `utils/error-card.ts`。
   *
   * <p>批2 起**入镜像**（`AiSessionMirror` 的可选键，additive）：刷新后这一轮仍是"失败现场"，
   * 不得被历史/镜像归一成一条完整回答。历史条目带 errorCode/errorMessage 时直接重建；
   * 其它 outcome 标记仍可由镜像侧回填（见 store `carryMirrorOutcomeMarkers`）。
   */
  errorCard?: ErrorCard | null
  /**
   * 批2（镜像 additive 键）：本轮终帧的机器码（`error` 帧的 `code`，或 `handleChatError` 的 ApiError 码）。
   * 只作诊断与面板分派，**不直接展示**；入镜像（刷新后仍可区分"哪种失败"）。
   */
  code?: string | null
  /**
   * 批2 / AR-05：**中性「状态未确认」视图态** —— 本轮已有产出但权威终态无法确认。
   *
   * <p>后端收尾 = `error` 终帧携带 additive `unconfirmed=true`（code 仍是既有的
   * `AI_REDIS_UNAVAILABLE`，**不能**靠该故障码判断"可能成功"）+ `turn_end=unconfirmed`。
   * 不是失败、也不是完整答案：自动对账期间静默，耗尽后才进入统一恢复错误条。
   */
  unconfirmed?: boolean
  /**
   * 本轮业务已完成、但部分历史未能保存（additive，入镜像）。
   * 与 unconfirmed 互斥；可与其他真实错误码并存，健康 DONE 对账成功前不得归一成历史完整。
   */
  transcriptDegraded?: boolean
  /**
   * 恢复完整性内部标记；镜像合并等不确定性只保留该布尔值，不直接生成用户提示。
   */
  recoveryGap?: boolean
  /** 权威永久缺帧原因（additive，入镜像）；只由后端 archive-window 信号写入。 */
  recoveryGapReason?: 'archive-window'
  /**
   * 批G · S3：本轮被用户**手工停止**（消息尾出「已停止」标识）。
   *
   * <p>
   * 与 {@link errorCard} / 断流提示互斥：一条被停的回答不是"出错"，也不是"完整答案"。
   * 实时路（`done{cancelled}` 帧 / `stop()` 本地收口）与刷新路（后端 history 的 `stopped`）
   * 都写这个字段；**入镜像**（刷新后标记仍在），不入历史载荷之外的任何持久化。
   *
   * <p>停止是**消息级事实**：即使本轮零产出（无正文、无工具段），主动停止也必须写它 ——
   * 恢复入口（继续）一律据此排除，不能因为"没内容可续"退回成可恢复的失败轮。
   */
  stopped?: boolean
  /**
   * 截断专项：本轮回答因上游 {@code finish_reason=length} 被截断（**不是**用户停止）。
   *
   * <p>
   * 实时路由 `done{truncated:true}` 写入；刷新路（历史 `truncated` / 会话镜像）恢复。
   * 与 {@link stopped} 语义正交：一条回答可以只截断、只停止或（理论上）都没有。
   * **入镜像**（刷新后仍能提示"这不是完整答案"）；缺键 = 未截断，不写 {@code false}。
   */
  truncated?: boolean
}

/** 消息段序号：同一消息内单调递增（封口后另起的段不复用编号）。 */
interface MessagePartBase {
  seg: number
  /** 持久化条目身份；与 seq 成对出现，缺省 = 实时新段或旧数据无跨来源身份。 */
  entryId?: string
  /** 该段首个展示帧的 run 内序号；不是本地 seg，也不用于压缩事件。 */
  seq?: number
}

/** A10 R-15：正文/思考 delta 的帧级截断字段（与 ToolPart 同形；缺键 = 未截断）。 */
export interface MessageTruncationFields {
  truncated?: boolean
  noticeCode?: TruncationNoticeCode
  originalChars?: number
  returnedChars?: number
  strategy?: string | null
}

/** 正文段（一次连续输出；被工具段/思考段打断即封口，后续正文另起一段）。 */
export interface TextPart extends MessagePartBase, MessageTruncationFields {
  kind: 'text'
  text: string
  /** 该段是否仍在接收增量（封口后为 false） */
  streaming: boolean
}

/**
 * 思考段（`delta{kind:'reasoning'}` 的累积分段；L-91 起后端真实产出）。
 *
 * 批次6A / AR-12：服务端时刻三段（`startedAt` / `endedAt` / `lastFrameAt`）全部取帧的 `atMs`；
 * 实时与历史 segments 都只读真实帧时间，在途刷新随段入镜像，不写回后端记忆。
 * 实时的本地推进用 `lastFrameLocalAt`（收帧那一刻的本地钟）做**接收锚**换算 —— 不拿本地 now
 * 直接减服务端 atMs（两端钟差会整段偏移）；刷新读回时该本地锚由镜像 `savedAt` 重播，
 * 离线期间也按这个锚计入。历史段缺这些键
 * ⇒ 面板不显示耗时（`reasoningElapsedMs` 返回 null），不伪造。
 */
export interface ReasoningPart extends MessagePartBase, MessageTruncationFields {
  kind: 'reasoning'
  text: string
  streaming: boolean
  /** 服务端帧时刻：本段第一个思考帧（`message_start{kind:'reasoning'}` 优先）。无 = 无起点。 */
  startedAt?: number | string
  /** 服务端帧时刻：本段封口（`message_end{kind:'reasoning'}` / 换段 / 轮终态）。缺省 = 仍在流式。 */
  endedAt?: number | string
  /** 服务端帧时刻：本段最后一帧。 */
  lastFrameAt?: number | string
  /**
   * 本地接收锚：收到该帧那一刻的 `Date.now()`（与 `lastFrameAt` 成对，吸收两端钟差）。
   * **只存在于运行时**：镜像写出时剔除（AR-12 不新增持久化字段），刷新读回时由镜像
   * `savedAt` 重播；历史通道不产生本键。
   */
  lastFrameLocalAt?: number
}

/**
 * 工具段（一次工具调用的时序占位，字段与旧投影 `ToolRun` 对齐 + 挂起语义）。
 * `kind2` 避开判别字段 `kind:'tool'` 的命名冲突，取值口径同 `ToolRun.kind`。
 */
export interface ToolPart extends MessagePartBase {
  kind: 'tool'
  toolCallId: string
  name: string
  kind2: ToolKind | 'UNKNOWN'
  status: ToolRunStatus
  /** 入参 JSON 字符串（原样展示，可折叠） */
  args?: string
  /** 结果文本摘要 */
  result?: string | null
  /** 用户文案稳定代码；卡体优先按当前语言翻译，缺 code 或缺词条时回退 result。 */
  userTextCode?: string | null
  /**
   * 用户文案的结构化插值（与 `userTextCode` 配套；2026-10-30 结构化批）。
   *
   * <p>界面按 `t(code, userTextArgs)` 渲染。缺省 = 后端尚未发该键 / 旧帧 / 旧镜像
   * （此时按"无插值"渲染，**不得**回头从中文回执里正则反解）。
   */
  userTextArgs?: Record<string, unknown> | null
  /**
   * 工具结果帧的结构化目标（`tool_result.target`，2026-10-30 结构化批）。
   *
   * <p>为什么落段：帧级 `target` 是 `userTextArgs` 之外的**第二个**结构化插值来源
   * （后端 `start_*` 的 target 恒带 `taskId`）。不落段的话"回落到 target"就是死分支 ——
   * 卡面取不到它，只能退化成无插值的通用档。
   */
  target?: Record<string, unknown> | null
  /** 拒绝原因 / 失败原因 */
  reason?: string | null
  /** DC-14 T5：结果铸为消息后的消息 id（`tool-<toolCallId>`） */
  messageId?: string
  /**
   * R-158 #10：HITL 只读回执元数据（confirm()/submitGenerativeForm 写回，随段持久化，
   * 历史/镜像/过期降级的 spread 重建语义下保留；旧数据缺省 ⇒ 徽标从 status 派生）。
   *
   * 2A 挂账①：`timeout` 已随确认门去超时退场，当前决策只有 approved / rejected / cancel。
   * 批G · S13：`cancel` 是**用户决策**的第三种门结局（停止/取消收尾，闸门未开、本次未执行）——
   * 卡面「✗ 已取消」；缺省时 `cancelled` 段仍按 K2 归未批准收尾（已超时）。
   */
  decision?: 'approved' | 'rejected' | 'cancel'
  decidedAt?: number
  /** R-158 #10：generative_form 提交值回执（提交成功时写入，刷新后可回溯已填值） */
  submittedValues?: Record<string, unknown>
  /**
   * R-154 #2 / A10 R-15：帧侧截断标记（FrameSizeLimiter 64KB 字段级截断）。
   * true = result 被截断；`noticeCode` 是展示契约。
   */
  truncated?: boolean
  /** 展示码（缺省 = 该帧未给截断原因）。 */
  noticeCode?: TruncationNoticeCode
  /** 截断前字符数（展示层按 locale 拼装）。 */
  originalChars?: number
  /** 截断后返回字符数（展示层按 locale 拼装）。 */
  returnedChars?: number
  /** head / tail / head_tail（结构化字段，不直接展示）。 */
  strategy?: string | null
  /**
   * S6 批 2：工具结果的视图通道（`tool_result.resultView` 落段，或发布冲突检出时由前端
   * 确定性构造后写段）。随段持久化 —— 镜像/历史恢复后卡面表格仍在（设计稿 §6.3-1/2）。
   *
   * 缺省 = 旧段（无视图）⇒ 卡面走旧渲染路径（发布冲突仍按 reason 反解，§7.1 的最后一步才删）。
   */
  resultView?: ResultView
  /**
   * 治理 P0-1：帧侧结局八态（tool_result 帧带 outcome 时落段，随镜像持久化；旧帧无值）。
   * 卡面**不展示本字段**（阶段二期再做）；段状态仍以 `status` 为准，二者由 parts.ts 的
   * `outcomeStatus` 单表映射，当前写入点只在 tool_result。
   */
  outcome?: ToolOutcome
  /** start_export 待决卡的可编辑草稿；确认失败回退时保留用户修改。 */
  exportFilterDraft?: ExportFilterItemInput[]
  /** 该工具段当前是否在等人工/前端动作（确认门待放行、前端工具待执行） */
  requiresAction: boolean
  /**
   * 前端工具 `frontend_tool_request` 的等待上限与到期口径（T4 / T4-3 原文，仅 FRONTEND 段有）。
   *
   * 为什么落在段上（批2 起）：`message.pendingCall` 已改为由段派生，若这几个字段不随段持久化，
   * 派生的挂起卡就丢了原始等待口径。
   *
   * 即时前端工具优先按 `expiresAt` 的绝对剩余期限计算执行预算，缺失时保留 `timeoutSeconds`
   * 兼容折算；镜像与快照重建照原样携带（后端 Long = 十进制字符串，兼容旧 number）。
   * 确认门（`confirm_request`）不再携带这两字段。
   */
  timeoutSeconds?: number
  expiresAt?: number | string
  atMs?: number
  /**
   * H1 确认门预检摘要（可选契约增量；来自 confirm_request / suspended 帧，随段持久化）。
   * 缺省 = 旧帧 / 无预检的工具。预检只用于既有业务标题等展示，不渲染固定三字段摘要；
   * 不可逆操作的后果说明与勾选批准门由 `irreversible` 独立控制。
   *
   * 历史恢复（`/history` 的 toolCallStates）只带展示摘要 {@link ToolPreflightSummary}
   * （无 `checks` / `reportHash`）；卡面据 `target` 与 `impact` 生成标题和必要后果说明。
   */
  preflight?: ToolPreflight | ToolPreflightSummary | null
  /**
   * 批4-D（用户 2026-10-23 裁决）：该确认**不可撤销**（后端 `ToolMeta.Category.P`，当前唯一 =
   * `start_publish`）。true ⇒ 门卡在字段区与按钮行之间叠加复选框，未勾选只禁用「批准」。
   *
   * 缺省 = 普通确认卡按真实参数与预检展示必要业务字段和后果，不叠加复选框。
   */
  irreversible?: boolean
}

// ── AI 表格操作专项：写预览计划（设计稿 §3.3bis / §3.5） ─────────────────────

/** 预览三档：count（0 行业务值）/ sample-diff（≤20 行）/ full-diff（0 行经模型，只在前端卡渲染）。 */
export type SheetPreviewLevel = 'count' | 'sample-diff' | 'full-diff'

/**
 * 计数档的分布（AI 表格工具治理方案 2026-10-22 §6.4）。
 *
 * <p>
 * `rows` 与 `cells` 必须都显示：一 row 多列命中时二者不等，只报格数会低估影响面。
 * 键是<b>业务值</b>（D2），但**只在浏览器渲染、不回灌**（`planAppliedText` 不含本块）——
 * 一旦回灌，模型侧的 D2 体积就多一块，而模型此刻正在等它确认，本就不需要分布。
 */
export interface SheetDistribution {
  /** 分组列（字段编码） */
  by: string
  /** 字段中文标签（有则显示，无则只显示 code） */
  byLabel?: string
  /** 前 5 组（按 rows 降序，同值按键字典序） */
  groups: { key: string; rows: number; cells: number }[]
  /** 被折叠的组数（0 = 无折叠；不含「其他」这一组本身） */
  otherGroups: number
  /** 组数是否超过内部上限 20（超过即只统计前 20 组，"其余"不再细分） */
  truncated: boolean
}

/** 单个单元格改动（预览 / 反向补丁共用的最小单元）。 */
export interface SheetChange {
  /** 数据行下标（0 基；文案转 Excel 行号） */
  row: number
  /** 列下标（0 基） */
  col: number
  oldValue: unknown
  newValue: unknown
}

/**
 * 写预览计划：模型只签一张“变更集”（planId + 计数 + 分布），业务行值留在浏览器。
 *
 * `changes` 只供前端卡渲染（P2 全量 diff），**不得**进入回灌文本；
 * `fingerprint` 与 `targetRows` 一一对应（行指纹，应用前逐行复核）。
 */
export interface SheetWritePlan {
  planId: string
  toolCallId: string
  defCode: string
  tool: string
  level: 'small' | 'large'
  preview: SheetPreviewLevel
  /**
   * 预览身份（用户 2026-10-25「同文件后写可覆盖」口径）：
   * `toolCallId + sheetInstanceId + loadGeneration + scope`。
   *
   * <p>上传新文件 / 重跑导出 / 程序化重载（`loadGeneration++`）/ 换任务 / 换选区后，
   * 这份身份与当前表格对不上 ⇒ 应用与撤销一律拒绝。**不是**逐格 CAS：同一文件内的后续
   * 手改允许被本次计划覆盖（仍保留既有行指纹）。
   *
   * <p>可选只为兼容手搭计划与旧载荷；由 `makePlan` 产出的真实计划恒有值。
   */
  previewId?: string
  /** 生成 `previewId` 时的表格实例身份（诊断/测试；缺省 = 不可判） */
  sheetInstanceId?: string
  /** 生成 `previewId` 时的程序化载入代数（诊断/测试；缺省 = 0） */
  loadGeneration?: number
  /**
   * 作用域（B12 收口判据）：`selection` = 用户亲手框选算出来的计划 —— 选区一变，计划即失效；
   * 其余作用域（sheet / columns / rows / predicate）与选区无关，不得因选区变化被误伤。
   * 可选：旧载荷 / 手搭计划缺省 = 不可判，收口函数按"非选区"保守处理。
   */
  scope?: 'selection' | 'sheet' | 'columns' | 'rows' | 'predicate'
  scopeSummary: string
  predicateSummary: string
  rowsCount: number
  cellsCount: number
  skippedCount: number
  samples: SheetChange[]
  changes: SheetChange[]
  targetRows: number[]
  fingerprint: string[]
  warnings: string[]
  rulesText: string
  /**
   * `pending` = 可应用；`applied` = 已落笔（**全量或部分**，回执按实际落笔报格/行数与撤销范围；
   * 部分落笔时被忽略的格已披露；零落笔不判 `applied`）；
   * `failed` = **部分**落笔后中途异常（已写部分尽力登记撤销，`undoable` 如实回报登记结果；
   * 同一计划不得重放）；
   * `cancelled` / `stale` = 用户放弃 / 上下文失效。
   */
  status: 'pending' | 'applied' | 'failed' | 'cancelled' | 'stale'
  /**
   * 明细粒度（AI 表格工具治理方案 §6.2 的 P0 快路径）：
   * `none` = 计数档，**没有物化逐格 changes**（`changes` 不承载全量明细）；
   * 但 `targetRows` / `fingerprint` **仍然有值**（三个写工具的计数档都会记命中行并现算指纹，
   * 这是预览硬闸的第二道）—— 别把"没有明细"误读成"没有闸"。
   * `full` = 已物化逐格明细（sample-diff / full-diff）。
   *
   * <p>
   * 为什么必须有这个字段：count 档此前也走"先物化全量再判 10 万上限"，300 万格会先建
   * 300 万个对象再拒绝。快路径只数不建，但"没有明细"这件事必须显式化 —— 否则
   * {@code changes.length === 0} 会被误读成"没有命中"，而"应用"会静默改 0 格。
   */
  detail: 'none' | 'full'
  /**
   * 计数档的分布（§6.3）。`undefined` = 无命中 / 无分组列（不渲染空块）。
   *
   * <p>只在卡面渲染，**不进回灌**（P-06）：分布键是业务值，回灌等于白送一块 D2 体积。
   */
  distribution?: SheetDistribution
  /**
   * 本计划的入参快照（切档重算用）：`setPreviewLevel` 用它把同一份计划重跑成另一档，
   * `planId` 保持不变（撤销补丁按 planId 绑定，换 id 会让撤销指向不存在的计划）。
   *
   * <p><b>只留浏览器</b>：内存与页签级 sessionStorage 镜像可持有，但绝不进回灌、后端或日志。
   */
  args?: Record<string, unknown>
  /** 计划生成时的**表内内容版本**（元数据/诊断；预览硬闸只看 previewId 与行指纹，不比对它）。 */
  sheetVer?: number
  /** 所属轮次（store 回灌用；纯函数计划不带） */
  runId?: string
}

/** 表格写回执：业务语义只取 kind 与计数，text 仅供卡片和模型阅读。 */
export interface SheetWriteResult {
  kind: 'applied' | 'failed' | 'cancelled'
  text: string
  cells: number
  rows: number
  plan: { cells: number; rows: number }
}

/**
 * 压缩事件段（B3）：消息 parts 时序里的全宽流程分隔行 `已压缩上下文`。
 *
 * <p>不是回复属性、不是工具卡：不参与正文投影/复制/工具查找/展开态；只按 `eventId` 幂等去重。
 * 不含摘要正文、toolCallId、token、秒表或级别。
 */
export interface CompactionEventPart extends MessagePartBase {
  kind: 'event'
  eventType: 'compaction'
  eventId: string
  /** 服务端提交时刻（仅用于同轮多事件的稳定排序，不上屏）。 */
  atMs?: number
  anchorToolCallId?: string
}

/** 消息段判别联合（按 `kind` 判别）。 */
export type MessagePart = TextPart | ReasoningPart | ToolPart | CompactionEventPart

/**
 * `upsertToolPart` 的补丁口径：前三项定位与建立段所需，其余为可选就地更新字段。
 * 字段名与 `ToolPart` / `ToolRun` 同名，便于"同一帧同时写两侧"时逐字段对齐。
 *
 * `status` 可选：**只更新**语义的调用点（如 suspended 帧，它不写工具投影）不提供 status，
 * 就地合并时保留段上原值 —— 若给成新值就会与同帧没被改写的旧投影对不上。
 */
export interface ToolPartPatch {
  toolCallId: string
  name: string
  kind2: ToolKind | 'UNKNOWN'
  requiresAction: boolean
  status?: ToolRunStatus
  args?: string
  result?: string | null
  userTextCode?: string | null
  /** 用户文案的结构化插值（见 {@link ToolPart.userTextArgs}） */
  userTextArgs?: Record<string, unknown> | null
  /**
   * 工具结果帧的结构化目标（`tool_result.target`，2026-10-30 结构化批）。
   *
   * <p>为什么落段：帧级 `target` 是 `userTextArgs` 之外的**第二个**结构化插值来源
   * （后端 `start_*` 的 target 恒带 `taskId`）。不落段的话"回落到 target"就是死分支 ——
   * 卡面取不到它，只能退化成无插值的通用档。
   */
  target?: Record<string, unknown> | null
  reason?: string | null
  messageId?: string
  /** 见 {@link ToolPart.decision} / {@link ToolPart.submittedValues}（R-158 #10 回执元数据） */
  decision?: 'approved' | 'rejected' | 'cancel'
  decidedAt?: number
  submittedValues?: Record<string, unknown>
  /** 见 {@link ToolPart.truncated}（R-154 #2 / A10 R-15 帧侧截断标记，随段持久化） */
  truncated?: boolean
  noticeCode?: TruncationNoticeCode
  originalChars?: number
  returnedChars?: number
  strategy?: string | null
  /** 见 {@link ToolPart.resultView}（S6 批 2 视图通道，随段持久化） */
  resultView?: ResultView
  /** 见 {@link ToolPart.outcome}（治理 P0-1 帧侧结局八态） */
  outcome?: ToolOutcome
  /** 见 {@link ToolPart.timeoutSeconds}（前端工具的等待口径，随段持久化；Long 字符串兼容旧 number） */
  timeoutSeconds?: number
  expiresAt?: number | string
  atMs?: number
  /** 见 {@link ToolPart.preflight}（H1 确认门预检摘要，可选增量；历史恢复可只带展示摘要） */
  preflight?: ToolPreflight | ToolPreflightSummary | null
  /** 见 {@link ToolPart.irreversible}（批4-D 不可撤销位：confirm_request / suspended 帧落段） */
  irreversible?: boolean
}

/** 展示态的挂起调用（由 SSE 帧聚合而来）。 */
export interface PendingToolCall {
  toolCallId: string
  name: string
  kind: 'CONFIRM' | 'FRONTEND'
  /** 入参对象（由帧里的 args JSON 字符串解析；解析失败为 null） */
  args: Record<string, unknown> | null
  /** 原始入参字符串 */
  rawArgs?: string
  /**
   * T4-3：帧的**服务端构造时刻**（epoch 毫秒；实时 / 归档帧均带）。保留以对账。
   */
  atMs?: number
  /**
   * T2a-D#2：帧 status → pendingCall.status 终态映射的落点（FRONTEND_RESULT→succeeded /
   * FRONTEND_CANCELLED→cancelled / TIMEOUT→expired / REJECTED→rejected / BLOCKED→blocked），
   * 另保留本地确认/执行过程的 running/approved。
   */
  status: 'pending' | 'running' | 'approved' | 'rejected' | 'expired' | 'cancelled' | 'succeeded' | 'blocked'
}

/**
 * 批次6B（N8）：确认门提交时后端明确表示"条目已不存在/已过期"的码。
 *
 * <p>只有这两个码能把卡**落只读终态**：它们证明后端已无该条目（换会话销毁、24h TTL 到期、
 * bfcache 旧卡等），重试同一张卡永远不会成功。其它 4xx/5xx 仍按"提交失败、可重试"回退，
 * 不得借本表把临时故障判成死卡。码到这里已由后端定名，前端不得从 `message` 文本反推。
 */
export type GateStaleCode = 'UNKNOWN_TOOL_CALL' | 'UNKNOWN_RUN'

/**
 * R-166（口径③）：确认门提交态（同 toolCallId **最多提交一次**）。
 *
 * 进表时机 = 点击批准/拒绝的同一刻（**点击即入表**，按钮与程序化入口皆据此禁用/短路）；
 * 出表时机 = 结局帧到达 / 权威校正落定 / 提交失败回退。
 */
export interface GateSubmission {
  /** 本次提交的裁决（若已知 —— 由 `confirm()` 落账；仅作诊断/对账，不参与任何判定） */
  decision?: 'approved' | 'rejected'
  submittedAt: number
  /**
   * true = 409 `DUPLICATE_TOOL_CALL_ID` 之后的**「已提交，同步中…」瞬态** ——
   * 不写任何乐观裁决，等 SSE 结局帧落真实状态；3 秒未达则拉 `runs/current` 校正。
   */
  syncing: boolean
}

/**
 * 页签级会话镜像（sessionStorage）写入形态。
 *
 * 版本（`v`）：当前为 {@link MIRROR_VERSION}。读取侧只认**当前协议**（版本匹配且每条消息带
 * `parts`）；旧版本 / 损坏镜像直接丢弃并交由服务端 history 重建（不在前端做历史迁移）。
 *
 * 批2（权威翻转）起：`parts` 是唯一真值，`content` / `reasoning` / `toolRuns` / `pendingCall`
 * 是同一次写入前由段派生出的投影 —— 镜像里**仍双存**两份，为的是回滚（旧版前端读镜像）与
 * 外部读（调试/对账脚本直接看 JSON）不需要自行派生。
 *
 * 批2（本轮整改，schema **additive**）：message 级可选键 `errorCard` / `code` / `unconfirmed` /
 * `transcriptDegraded` / `recoveryGap` / `recoveryGapReason` / `interrupted` / `interruptedReason` / `runId` / `messageId` / `timestamp` —— 刷新后失败现场、历史降级、中性态、
 * 断流事实、run 归属、实时助手身份与已记录时间仍在，不会被归一成完整答案或用户气泡，也不会因缺归属而恢复到错的轮次。
 * （`synthetic` 自 B5 起不再入镜像；旧镜像读取侧按同一口径过滤。）
 *
 * <p><b>为什么不升 `v`</b>：新增键全是**可选**（缺省 = 没有现场），读写两侧组合自洽
 * （新前端把缺键读成"无现场"），段判别结构未变。将来若出现**必填**新键或段结构变化，再升 `v`。
 */
export interface AiSessionMirror {
  /** 镜像结构版本（当前恒为 {@link MIRROR_VERSION}；不匹配的镜像整份丢弃） */
  v?: number
  savedAt: number
  messages: Array<Pick<ChatMessage, 'id' | 'role' | 'content' | 'parts' | 'reasoning' | 'toolRuns' | 'pendingCall' | 'stopped' | 'truncated' | 'errorCard' | 'code' | 'unconfirmed' | 'transcriptDegraded' | 'recoveryGap' | 'recoveryGapReason' | 'interrupted' | 'interruptedReason' | 'runId' | 'messageId' | 'timestamp'>>
  /** 最近一轮的 runId（刷新后据此静默续收在途轮） */
  lastRunId?: string | null
  /**
   * 批G · G4：写入时该轮**是否仍在途中**（`loading`）。
   *
   * <p>
   * 刷新侧唯一的"这一轮还没收尾"判据：`messages` 里没有 `done` 字段（写入侧本来就不存），
   * 而"最后一条助手消息是不是流式"恰恰决定要不要静默续收。
   */
  inFlight?: boolean
  /**
   * 批G · G4：各 runId 已收到的最大帧序号（刷新后若走增量续收，服务端据此只补差量）。
   * 缺省 = 序号未知（走全量重放）。
   */
  runSeq?: Record<string, number>
  /**
   * 本端已发出停止的那一轮（run 级停止墓碑）。取消请求可能因后端不可达而失败；
   * 刷新后靠它识别"这条 run 是本端停掉的"：权威状态已取消 ⇒ 正常收口；仍在运行 ⇒
   * **不自动接回**，只在既有取消通道上有界静默补一次取消。
   *
   * <p>additive 可选键（缺省 = 没有墓碑），不升镜像版本。
   */
  stoppedRunId?: string | null
  /**
   * 当前在途/刚停止轮次的客户端请求 id（停止闭环 additive）。与 {@link stoppedRunId} 互补：
   * runId 尚未取得（start 之前）或 start 帧丢失时，刷新后仍可用它精确取消后端这一轮。
   * 终态/换轮/换会话后由 store 清理；缺省 = 旧镜像/旧客户端。
   */
  clientRequestId?: string | null
  /**
   * 该 {@link clientRequestId} 是否已被本端停止。刷新恢复只在它为真时补取消并拒绝自动重挂；
   * 正常运行的轮次为缺省（false），行为与改造前一致。
   */
  clientRequestStopped?: boolean
  /** 最后一次已知的上下文占用摘要（additive 可选键；缺省 = 旧镜像/未知）。 */
  contextUsage?: ContextUsage | null
  /** 当前会话尚未发送的输入草稿（additive 可选键；缺省 = 旧镜像/空草稿）。 */
  composerDraft?: string
  /** 当前活动写预览，按 toolCallId 索引；至多一张且受镜像字符预算约束（additive 可选键）。 */
  previewPlans?: Record<string, SheetWritePlan>
}

/**
 * 当前镜像结构版本（**只描述段结构**，不描述可选的现场键）：
 * v2 = `parts` 段序列（唯一真值；`content` / `toolRuns` / `pendingCall` 为派生投影）。
 *
 * 版本不匹配的镜像不再迁移：读取侧整份丢弃，由服务端 history 重建。
 */
export const MIRROR_VERSION = 2

/** 生成式表单（generative_form）的会话态生命周期。 */
export type GenerativeFormStatus = 'filling' | 'submitting' | 'submitted' | 'cancelled'

/**
 * GF-B（DC-15）：当前待填写的生成式表单（会话态，挂在 store 上，AiPanel 据此渲染 FormRenderer）。
 * 不走 frontend-tools.ts 通用执行器 —— 那段说明文本不是值 JSON，会被闸门 400 拒；去超时裁决后
 * 表单一直可填，收口只认后端结局帧 / 用户取消（GFa §8.3），故 frontend_tool_request 帧在 store
 * 层特判挂起，等用户填写。
 */
export interface ActiveGenerativeForm {
  toolCallId: string
  runId: string
  /** 已过防御性解析的表单 schema */
  form: FormSpec
  status: GenerativeFormStatus
  /** 客户端复核 / 后端 FORM_RESULT_REJECTED 的提示（null = 无） */
  error: string | null
  /**
   * GF 优化批（G-B）：**浏览器草稿快照**（sessionStorage 镜像 `cm.ai.form.draft.<toolCallId>`）。
   * 只在本机读写：永不进模型上下文、永不写服务器；提交/取消/终态即清。
   */
  values: Record<string, unknown>
  /**
   * GF 优化批（G-A）：后端回灌拒绝的结构化错误（`{key, code, message}`），
   * 前端按 `key` 点亮对应字段；`code` 决定是否可重试。
   */
  fieldErrors: FormValueIssue[]
}

/**
 * 视图层加载失败的**机器可读**现场（批次2，Task 3 Step 1-3）。
 *
 * <p>store 只落这个结构，不落任何用户可见文案 —— 面板按 `scope` 选重试动作、按 `code` 选 locale
 * 词条。`status` 是 HTTP 状态（`0` = 请求未到达后端），只作日志/分档，不进用户文案。
 */
export type AiLoadErrorScope = 'history' | 'current'

export interface AiLoadErrorView {
  scope: AiLoadErrorScope
  /** ApiError.code / 前端兜底码（NETWORK_ERROR、UNKNOWN_ERROR） */
  code: string
  /** HTTP 状态；0 = 未到达后端 */
  status: number
  /** 发生时刻（epoch 毫秒） */
  at: number
}

/** 恢复缺口的原因：历史读不到 / 快照读不到 / 归档窗口裁掉了中间帧。 */
export type AiRecoveryGapReason = 'history-unavailable' | 'snapshot-unavailable' | 'archive-window'

/**
 * 「不可完整恢复」的显式表示（批次2）。
 *
 * <p>它不是轮失败，也不是"答案完整"：只是一个**中性事实**——此刻无法保证屏上内容的完整性。
 * `fromSeq`/`toSeq` 只在能给出缺口区间时（归档窗口裁剪）有值，其余为 null（不臆造区间）。
 */
export interface AiRecoveryGap {
  reason: AiRecoveryGapReason
  /** 缺失区间起点（含）；null = 区间不可知 */
  fromSeq: number | null
  /** 缺失区间终点（含）；null = 区间不可知 */
  toSeq: number | null
  /** 检出时刻（epoch 毫秒） */
  at: number
}

/**
 * 409 `SESSION_BUSY` 回执里可指回的**进行中轮**（批次2）。
 *
 * <p>只作"手动回到进行中的回答"的入参：面板给一个动作钮，store 收到点击后做**一次**历史对账 +
 * 静默续收（不是轮询）。`runId` **不得**进入任何用户可见文本。
 */
export interface AiBusyRunRef {
  runId: string
}

/** 权威 probe 从快照或真实归档末帧读到的终态事实；缺字段 = 未证明。 */
export interface AuthoritativeTerminalFacts {
  snapshotStatus?: string | null
  runStatus?: string | null
  code?: string | null
  message?: string | null
  transcriptDegraded?: boolean
  historyComplete?: boolean
  unconfirmed?: boolean
  /** 权威取消终态，或调用方主动中止连接的正常收尾。 */
  cancelled?: boolean
}

/** SSE 一轮的收尾判定结果。 */
export interface StreamCloseInfo extends AuthoritativeTerminalFacts {
  /** 是否收到终帧或经权威探测确认终态；false = 断流，按 ADR-6 提示 */
  terminal: boolean
  lastFrame?: SseFrame | null
  /** 已尝试过的重连次数 */
  reconnects: number
  /** 断流原因文案 */
  reason?: string
  /**
   * B1（2026-10-20 挂起即断）：本次收尾是**挂起**导致的服务端主动收流（正常收尾），
   * 不是断流。判据 = 本连接已收到 `confirm_request` / `frontend_tool_request` 之后连接关闭。
   * 调用方据此不置 `streamInterrupted`、不报「结果可能不完整」；卡仍待用户决策。
   */
  suspended?: boolean
  /**
   * 批次3：这次非终态收尾由哪一段超时造成（缺省 = 不是超时，例如用户停止 / 服务端收流）。
   * 建连超时走 `ApiError.code`（`CHAT_CONNECT_TIMEOUT`），不落本字段。
   */
  timeoutStage?: SseTimeoutStage
}

/** 前端开发期读取 Spring AI 历史时使用的宽松消息快照（供对账比较）。 */
export interface AiHistorySnapshot {
  sessionId: string
  count: number
  /** 与镜像对比用：回答条数 */
  assistantCount: number
  /** 用户条数 */
  userCount: number
}

/** 由历史条目抽取对账摘要。 */
export function summarizeHistory(history: AiHistory): AiHistorySnapshot {
  let assistantCount = 0
  let userCount = 0
  for (const message of history.messages) {
    const type = (message.type || '').toUpperCase()
    if (type === 'ASSISTANT') {
      assistantCount += 1
    } else if (type === 'USER') {
      userCount += 1
    }
  }
  return { sessionId: history.sessionId, count: history.count, assistantCount, userCount }
}

/** 待决条目的固定键（供工具卡与确认卡复用）。 */
export type PendingSnapshotKey = keyof PendingToolCallSnapshot

/**
 * T2b 顺手项⑤：生成式表单工具名的唯一字面量来源。
 * 与后端 GenerativeFormRules.TOOL_NAME（backend/.../ai/form/GenerativeFormRules.java）同步 ——
 * 改值需双侧同步，单侧改会断判定。
 */
export const GENERATIVE_FORM_TOOL = 'generative_form'

/** GET /api/ai/runs/current 单条挂起条目快照（后端 PendingToolCall 条目原文）。 */
export interface AiRunCurrentEntry {
  toolCallId: string
  /** 后端条目状态原文：PENDING / TIMEOUT / FRONTEND_RESULT / FRONTEND_CANCELLED /
   * CANCELLED / REJECTED / BLOCKED / APPROVED / EXECUTED */
  entryStatus: string
  kind: string
  name: string
  /** 入参 JSON 字符串（原样，展示/解析由前端做） */
  arguments?: string | null
  /** 在快照 inFlightToolCalls 中的协议序号；缺省 = 旧快照无可用批次顺序。 */
  batchIndex?: number
  /**
   * L0（2026-10-21）：该条目的请求帧（`confirm_request` / `frontend_tool_request`）**真的发过**。
   *
   * 一批多调用挂起时请求帧是逐条发的，`pendingEntries` 却是整批一起落库的 —— `req === false`
   * 的条目（同批尚未轮到）刷新恢复时不建卡，等实时帧到达，否则会画出一张"后端还没走到、
   * 请求帧还没发出"的卡并被提前点击。
   * M-2b（2026-10-22）：**缺键 = 升级前遗留的孤儿轮**（无法判定），按可建处理（无感恢复）；
   * 已决条目恒 false。
   */
  req?: boolean
  /** 上述置位时刻（服务端钟；null/缺键 = 未发射或旧数据） */
  reqAtMs?: number | null
  /** R-160 M3：挂起到期口径（服务端钟，Long 为十进制字符串、兼容旧 number；保留作对账/回滚，前端不再据此折算任何倒计时） */
  expiresAt?: number | string | null
  /**
   * R-160 M3：expiresAt 的构造时刻（帧内单点取值）。去超时裁决后本字段只作对账口径，
   * 前端不再据此折算倒计时。
   */
  atMs?: number | null
  /**
   * H1 确认门预检摘要（可选增量；缺省 = 旧载荷/无预检的工具）。刷新恢复据此重建带摘要的
   * 挂起卡 —— 与 `suspended` / `confirm_request` 帧同一形状（后端 `PendingToolCall.preflight`）。
   */
  preflight?: ToolPreflight | null
  /**
   * 批4-D（用户 2026-10-23 裁决）：条目不可撤销（`Category.P`）。刷新恢复据此重建门卡上的
   * 复选框 —— 缺键 = 旧后端/普通确认卡（不加复选框，与既有形态一字不差）。
   */
  irreversible?: boolean
}

export interface AiRunCurrentContext extends Omit<AiChatContext, 'taskId'> {
  taskId?: number | string | null
}

/** GET /api/ai/runs/current?sessionId= 的 data：当前会话进行中的 run 挂起快照（T2b-D#3）。 */
export interface AiRunCurrent {
  /** 空态（索引缺失/进程已死/快照已清）：仅 found=false，其余为默认值 */
  found: boolean
  runId: string | null
  snapshotStatus: string | null
  context?: AiRunCurrentContext
  pendingEntries: AiRunCurrentEntry[]
  unresolvedExternal: string[]
  awaitingExternal: boolean
  /** 归档流最大帧序号：增量续收（lastSeq）的锚点 */
  archiveMaxSeq: number
  /**
   * 批次3 / AR-06：`true` = 本轮**已 start（runId 已知）但快照尚未建立**（首轮压缩窗口）。
   *
   * 语义不是"轮不存在"，也不是"失败"：自动探活与恢复过程保持静默，**不得**封口镜像里的在途轮；
   * 自动预算耗尽后才落 `currentError`，由统一恢复条提供重试入口。
   * 判定只认显式 `preparing=true`；`snapshotStatus` 是快照状态（RUNNING/SUSPENDED/终态）。
   */
  preparing?: boolean
  /** 准备开始时刻（epoch 毫秒，服务端钟）；缺省 = 用 `preparingElapsedMs` 反推或本地收到时刻。 */
  preparingSinceMs?: number | null
  /** 已准备毫秒数（服务端钟；存在时优先于 `preparingSinceMs` 用于内部恢复计时与对账）。 */
  preparingElapsedMs?: number | null
  /**
   * AR-10（批次3 补齐）：本轮运行态键的**权威**剩余毫秒 —— 后端对 `ai:run:<runId>` 做
   * `PTTL` 的只读推导。只用于卡面可见化（剩余时间 / 已到期），**不改 TTL、不续期**。
   * `null`/缺键 = 未知（键刚过期、旧后端、读失败）⇒ 前端不显示时间，也不折算成 0。
   */
  snapshotRemainingMs?: number | string | null
  /** 上述剩余额对应的到期时刻（epoch 毫秒，服务端钟；Long 为十进制字符串、兼容旧 number）；与 `snapshotRemainingMs` 同一次取值。 */
  snapshotExpiresAt?: number | string | null
}

/**
 * 批次3：快照未建时的"准备中"现场。自动探活与恢复过程静默，不单独展示手动恢复 UI；
 * 自动预算耗尽后由 `currentError` 驱动统一恢复条及唯一重试入口。
 *
 * `runId` **绝不出现在用户可见文本**：只用于内部恢复与动作入参。
 */
export interface AiPreparingRun {
  runId: string
  /** 准备开始时刻（客户端锚点：收到服务端 elapsed 时按"此刻 − elapsed"折算）。 */
  startedAtMs: number
  /** 最近一次服务端已用毫秒（缺省 = null，内部恢复计时回落本地 elapsed）。 */
  elapsedMs: number | null
}

// ── 上下文占用（上下文统计与压缩专项批①：GET /api/ai/context/{sessionId}） ────────────

/**
 * `done.context` 的形状（真值来源在帧类型里，故定义在 `types/sse.ts` 的 `SseDoneFrame` 边上，
 * 这里转出给 store/组件用 —— 避免 store 为了一个类型去 import 帧模块的整个判别联合）。
 */
export type { ContextUsage } from './sse'

/** 压缩态（批① 只有 `level=turns=lostTokens=0` 与 `circuit=closed`；字段先定形状，批③ 填值）。 */
export interface ContextCompaction {
  level: string
  compactedTurns: number
  lostTokens: number
  /** 后端 Long.toString：十进制字符串。 */
  lastAtMs: string | null
  reason: string | null
  circuit: string
  fuseFails: number
}

/**
 * 上下文快照端点载荷（刷新恢复 / 展开分项 / 挂起态的唯一数据源）。
 *
 * `source` 三态：`stream`（真值）/ `estimate`（估算）/ `none`（会话从未记账 —— 此时
 * `percent` 为 null，界面不得显示 0%）。
 */
export interface ContextSnapshot {
  sessionId: string
  model: string | null
  turnNo: number
  /** 后端 Long.toString：十进制字符串。 */
  measuredAtMs: string | null
  limitTokens: number | null
  usedTokens: number
  percent: number | null
  source: 'stream' | 'estimate' | 'none' | string
  estimated: boolean
  compaction: ContextCompaction
}

/* ────────────────────────────────────────────────────────────────────────────
 * 批③（模型配置 · 对话面板 + 契约）：**尾部追加**
 *
 * 为什么用「同名 interface 合并」而不是回到文件中部改 `AiChatRequest` / `AiHealth`：
 * 本文件与表格专项共享（对方在同一文件的工具类型段追加 Sheet*）。把本批的新增全部落在文件末尾，
 * 两批合并就不存在行号/lint 竞争 —— TypeScript 的 declaration merging 让同名的 interface
 * 在同一个模块里自然合并，类型面与"就地加两个可选字段"完全等价。
 * ──────────────────────────────────────────────────────────────────────────── */

/** 一轮对话的三项参数覆盖（键名与后端 `AiChatRequest.Params` 的 record 组件名逐字一致）。 */
export interface AiChatParams {
  temperature?: number | null
  topP?: number | null
  maxTokens?: number | null
}

/**
 * `POST /api/ai/chat` 的批③ 增量（可选）。
 *
 * - `modelId` 缺省 ⇒ 后端按默认解析链（`is_default` → 首个 enabled → 全局默认 → env）；
 * - 显式 `modelId` 必须同时携带所属 `providerId`，缺省模型不补造 provider 身份；
 * - `params` 缺省 ⇒ 全部用全局默认。
 *
 * <p><b>批 F · F1</b>：两个键都只是<b>后端能力</b>的镜像 —— 界面已无模型选择与参数弹层，
 * 前端请求体<b>既不带 `modelId` 也不带 `params`</b>（字段保留，重做选择器/调参时零后端改动）。
 */
export interface AiChatRequest {
  modelId?: string
  providerId?: number | string
  params?: AiChatParams
}

/**
 * `/health` 的批③ 增量（additive）。
 *
 * - `allowedParams`：`ai_setting['allow.userParams']`，缺省 = true；
 * - `defaultParams`：全局默认三值（null = 该项未设置）。
 */
export interface AiHealth {
  allowedParams?: boolean
  defaultParams?: AiChatParams
}
