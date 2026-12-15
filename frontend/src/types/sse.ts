/**
 * SSE 帧契约（判别联合，全部以 `type` 字段判别）。
 *
 * 核对源：backend/.../ai/run/SseChatEmitter.java（帧构造现场）、
 *         ai/run/PendingToolCall.java、ai/web/AiController.java
 *
 * 形态说明：后端用**无名 SSE 事件**，把 JSON 放进 data 字段，`type` 在帧内
 * （SseChatEmitter#emit → objectMapper.writeValueAsString(frame)），
 * 因此前端只需解析 data 文本，不必 addEventListener 按事件名分派。
 *
 * 与规格书 §3 的差异（核对结论）：规格书按简写列了 `tool_call`，
 * 后端实际是 **两帧**：`tool_start`（工具开始执行）与 `tool_result`（执行结束），
 * 另有 `confirm_decision` / `frontend_tool_request` / `frontend_tool_result` / `retry`。
 * 本文件按后端实测帧集定义。
 */

import { isNil, isObjectLike, isString } from 'lodash'
import type { ResultView } from './resultview'
import type { ExportFilterItemInput, ExportFilterSchema } from './export-filter'

/** 挂起种类（PendingToolCall.KIND_*）。 */
export type ToolKind = 'CONFIRM' | 'FRONTEND' | 'BACKEND'

/**
 * 工具结局维度（治理 P0-1 统一结果信封的 `outcome` 取值域；
 * 依据 `docs/research/调研-AI工具执行治理与互斥-2026-10-19.md` §6.4 P0-1）。
 *
 * 当前协议的唯一结局来源。业务失败被异常处理器吞成文本时，后端按 `outcome` 如实报 `failed`，
 * 前端不得从其他布尔字段反推成功；帧缺 `outcome` 时按真实降级处理（业务失败/未知）。
 *
 * `skipped`（契约增量，与后端已锁定）：上游确定性失败导致本工具**未执行**；信封 `code`
 * 通常为 `UPSTREAM_FAILED`。它是一等状态 —— 不是 `failed`，也不是"空"。
 */
export type ToolOutcome = 'ok' | 'failed' | 'rejected' | 'blocked' | 'timeout' | 'cancelled' | 'unknown' | 'skipped'

/** 挂起条目状态（PendingToolCall 的状态常量）。 */
export type PendingStatus =
  | 'PENDING'
  | 'APPROVED'
  | 'REJECTED'
  | 'TIMEOUT'
  | 'FRONTEND_RESULT'
  /** T2a-D#2（C2）：前端工具取消终态（用户放弃/渲染器不可用），结局帧 status 实发值 */
  | 'FRONTEND_CANCELLED'
  /**
   * 整轮取消（`ConfirmGate#cancel` 落地）的实发值；映射到 `cancelled` 终态。
   */
  | 'CANCELLED'
  | 'EXECUTED'
  /**
   * 入参被 schema 安全闸拒绝（`SpToolCallingManager#rejectFrontendArguments`）的实发值。
   */
  | 'REJECTED_ARGUMENTS'
  /** DC-14 T1：防线③（执行兜底）拦截 —— 越 scope 的工具调用未执行 */
  | 'BLOCKED'
  /** 契约增量：上游确定性失败导致本工具未执行（一等状态，对应 outcome=`skipped`） */
  | 'SKIPPED'
  /** F5 预检未通过：后端就地结算"未进确认门、未执行"的终态条目（code 同名，outcome=failed） */
  | 'PRECHECK_FAILED'

/**
 * H1 确认门**预检摘要**（可选契约增量，与后端已锁定；缺省 = null/undefined，旧帧零影响）。
 *
 * 预检数据随帧与恢复载荷保留，用于业务标题与必要后果说明；创建任务不直接展示后端
 * 面向开发流程的 `impact` 原文，其他确认卡只保留真实业务影响。
 * 预检不通过 → 后端**不弹卡**（不进确认门，无卡形态），故前端不存在「未通过」的门卡分支。
 * 高危操作的后果说明与复选框由 `irreversible` 独立控制，不依赖预检摘要。
 *
 * <p><b>`ToolPreflightTarget` 的字段形状有两族</b>（后端 `ToolPreflightService` 的两个分支，
 * 前端不得假设同形）：
 * <ul>
 * <li>`start_*`：任务已存在 ⇒ 带 `taskId/status`；</li>
 * <li>`create_task`：任务**批准后才存在** ⇒ target 只有 `type/title`
 * （`taskId` 不存在），卡头因此走「创建…任务」句式，不套 `任务 #<id>` 模板。</li>
 * </ul>
 */
export interface ToolPreflightTarget {
  /** 任务 id（demo 卡面渲染为「任务 #5」）；`create_task` 无此键 */
  taskId?: string | number
  /** 任务标题（demo：「订单配置导入」）；`create_task` 为待创建任务的标题 */
  title: string
  /** 任务类型（demo：「导入」；`create_task` 为待创建类型 EXPORT/IMPORT） */
  type: string
  /** 任务状态（demo：「进行中」）；`create_task` 无此键 */
  status?: string
}

/** 单项预检结论（`pass=false` 在门卡形态下不会出现 —— 预检失败后端不弹卡）。 */
export interface ToolPreflightCheck {
  /**
   * 稳定机器码（`ToolPreflightService.CheckCode`，如 `TASK_EXISTS` / `CONDITIONS_DECIDED`）。
   * 协议面：按码与 `args` 分支；`name`/`detail` 只是人读渲染（随 ReplyLanguage 变）。
   * 缺省 = 旧帧（后端升级前）
   */
  code?: string
  /** 检查项名（demo：「任务存在」/「预检已通过」） */
  name: string
  pass: boolean
  /** 补充说明（demo：指纹「3a9f…」），缺省 = 只显示检查项名 */
  detail?: string | null
  /**
   * 结构化参数（如 `taskId` / `jobType` / `undecided`）。协议面：与 `code` 一起构成可分支的结论；
   * 缺省 = 旧帧
   */
  args?: Record<string, unknown>
}

/**
 * 预检的**展示摘要**（历史恢复形态）：`/history` 的 `toolCallStates[toolCallId].preflight` 只带这一层。
 *
 * <p>为什么不是完整报告：`checks`（含文件指纹等内部结论）与 `reportHash` 属内部预检明细，
 * 后端不写进展示历史。展示面只需要业务标题（`target`）与必要后果说明，因此历史恢复用它；
 * 实时帧仍是完整 {@link ToolPreflight}（本接口的超集）。
 */
export interface ToolPreflightSummary {
  /**
   * 任务目标（卡头业务标题的唯一来源）。形状两族见 {@link ToolPreflightTarget}；
   * 历史摘要只在有 target 时才存在（后端不写空预检）。
   */
  target: ToolPreflightTarget
  /** 真实业务影响说明；创建任务不直接展示这段开发流程向文本。 */
  impact?: string | null
  /**
   * 创建摘要的配置行（additive 可选键）：后端按实际参数顺序渲染 `编码（名称）`；
   * 缺失/空/不可识别时后端给“暂未确定”。前端只用它覆盖裸 `defCodes` 行，不反推初始化或“全部配置项”。
   */
  configSummary?: string | null
  /**
   * AR-02：结构化条件的**后端可读摘要**（预检阶段算好，additive 可选键）。
   * 缺省 = 旧载荷 / 无此信息 ⇒ 不渲染条件行；前端不得用 args/模型文本自行反解。
   */
  conditionSummary?: string | null
  /**
   * AR-02：宿主给出的**权威发布模式**（`Task.settingsJson.importMode` 同口径枚举，如
   * `MERGE` / `REPLACE`；additive 可选键）。缺省 = 未知 ⇒ 不渲染模式行；前端不得默认
   * 成 MERGE，也不得从模型回复猜模式。
   */
  publishMode?: string | null
}

/** 预检摘要载荷（suspended 帧 toolCalls[] / confirm_request 帧可选字段）。 */
export interface ToolPreflight extends ToolPreflightSummary {
  /** 真实业务影响说明；创建任务不直接展示这段开发流程向文本 */
  impact: string
  checks: ToolPreflightCheck[]
  /** 预检报告指纹（demo：「批准绑定」行的依据；卡面只展示说明行，不直接显示本值） */
  reportHash: string
}

/** 外置挂起条目（PendingToolCall#asMap 的字段集）。 */
export interface PendingToolCallSnapshot {
  toolCallId: string
  name: string
  /** AssistantMessage.ToolCall.type() 原文（OpenAI 协议下为 'function'） */
  type: string
  kind: ToolKind
  /** 工具入参 JSON **字符串** */
  arguments: string
  status: PendingStatus | string
  reason?: string | null
  resultText?: string | null
  /** 已创建作业的结构化事实（Long 字符串）；旧条目缺省时不反解 resultText。 */
  createdJobId?: string | number | null
  executed: boolean
  executedBy?: string | null
  claimedAtMs?: number
  executedAtMs?: number
  requestedAtMs?: number
  resolvedAtMs?: number
  /** 治理 P0-1：条目结局八态（可选，旧载荷没有；含契约增量的 skipped） */
  outcome?: ToolOutcome
  /** 治理 P0-1：错误码（可选，null = 无码） */
  code?: string | null
  /** H1 确认门预检摘要（可选增量；缺省 = 旧载荷，门卡无预检区） */
  preflight?: ToolPreflight | null
  /**
   * 批4-D：本条目不可撤销（{@code Category.P}）—— 与 `confirm_request` 帧同口径的
   * additive 字段（`suspended` 帧先到，复选框不该等到请求帧才出现）。
   */
  irreversible?: boolean
}

/** 全部帧类型常量（顺序即后端产出顺序语义）。 */
export const SseFrameTypes = [
  'start',
  /**
   * 上下文压缩事件（上下文统计与压缩专项批①；帧类型集 15 → 16 的**唯一**新增）。
   *
   * 位置：压缩发生在**请求前**，故它必然出现在本轮第一个 `delta` / `tool_start` 之前；
   * 载荷 `{level, before, after, turns, lostTokens, reason, est, eventId, committed, cause, anchorToolCallId, runId, atMs}`。
   * 未发生压缩则**一帧不发**（不是"每轮发一个 level=none"）。
   */
  'context',
  'message_start',
  'delta',
  'message_end',
  'tool_start',
  'tool_result',
  'confirm_request',
  'confirm_decision',
  'frontend_tool_request',
  'frontend_tool_result',
  'suspended',
  'heartbeat',
  'retry',
  'done',
  'error'
] as const

export type SseFrameType = (typeof SseFrameTypes)[number]

/**
 * 超时阶段：三种收尾失败必须能被调用方区分，不能一律说成"断流"。
 *
 * - `connect`：`fetch` 到响应头之间超时（请求可能根本没到后端）；
 * - `first-frame`：响应已建立，但一个 SSE 帧都没收到；
 * - `idle`：已经收到过帧，但连续 45s 无任何帧（含阶段心跳）。
 *
 * <p>
 * 定义在**契约层**（本文件）：消费方是 `types/ai.ts` 的 `StreamInterrupted.timeoutStage`
 * （消息级收尾契约），而类型层不得反向依赖 api 层（api 层的看门狗只负责判出阶段，不拥有这个词汇）。
 * `api/sse.ts` 现仍保留一份同值的本地声明（等价联合，双向可赋值）；收敛时把它改成
 * `import type` + 再导出即可，本次不动 api 层。
 */
export type SseTimeoutStage = 'connect' | 'first-frame' | 'idle'

/**
 * 截断展示码（A10 R-15 I-3，additive 可选键，不是新帧型）。
 *
 * 展示层据此选 locale 模板，并与 `originalChars/returnedChars` 拼装文案。
 */
export type TruncationNoticeCode = 'frame_truncated' | 'frame_limit_unreached' | 'model_view_truncated'

export interface SseFrameBase {
  type: SseFrameType
  /** D21 协议预留：当前唯一合法值为 null；缺字段或任何非 null 值均失败关闭。 */
  tabId: null
  conversationId: string
  /** /chat 帧已确认版本：正常帧必须为正整数；仅 type=error + unconfirmed=true 允许 0。 */
  version: number
  runId?: string
  /**
   * 帧的单调序号（DC-14 T6，后端 Long 输出十进制字符串，后端每帧递增，重启续跑后接着归档里的最大值继续）。
   * 缺字段的帧按"照收"处理。
   */
  seq?: string
  /**
   * T4-3：帧的**服务端构造时刻**（epoch 毫秒；后端帧构造点 `SseChatEmitter#frame` 取值）。
   * **实时帧与归档 / 回放帧都带本字段**（同一份帧：`RunStore#appendEvent` 的补入只是兜底），
   * 故前端按可选字段处理即可 —— 仅旧格式帧 / 损坏数据缺失。
   * 与 `expiresAt` 同一服务端钟、同一帧内单点取值 ⇒ 二者之差精确等于 `timeoutSeconds * 1000`，
   * 即服务端给出的**剩余时长**（T4-3 后半）。
   */
  atMs?: number | string
  /**
   * A10 R-15：帧级截断标记（`text` / `result` 都可能被单帧字节预算降采样）。
   * 旧帧缺省 = 未截断；新帧同时带 `noticeCode` + 数字，展示层按 locale 拼装。
   */
  truncated?: boolean
  /** 展示码（新客户端优先读它；旧帧没有该键）。 */
  noticeCode?: TruncationNoticeCode
  /** 截断前字符数（结构化字段；展示层用于本地化数字）。 */
  originalChars?: number
  /** 截断后实际返回字符数（结构化字段）。 */
  returnedChars?: number
  /** head / tail / head_tail（结构化字段；展示层不直接展示）。 */
  strategy?: string | null
}

/** 首包：runId 由服务端生成，前端据此做 reattach。 */
export interface SseStartFrame extends SseFrameBase {
  type: 'start'
  runId: string
  sessionId: string
}

/** 正文增量（生成中）。 */
export interface SseDeltaFrame extends SseFrameBase {
  type: 'delta'
  text: string
  /**
   * 段归属（L-91 起后端真实产出思考段）：
   * - **缺省 / `'text'`** = 正文增量 —— 旧帧没有该键，键集合逐字不变（additive 口径）；
   * - `'reasoning'` = 思考增量（上游 `reasoning_content` 的透传，配
   *   `message_start/message_end` 的 `kind='reasoning'` 边界，后端 `SseChatEmitter#reasoningDelta`）。
   *
   * 为什么是"可选键"而不是第 17 种帧型：帧类型集冻结在 16（后端 `FrameTypeSetFrozenTest`
   * 双端比对守卫），而思考段需要的信息只有"这一段属于哪种段" —— 边界帧早已带 `kind`，
   * 补上 delta 侧的同一位即可，双端白名单 / conformance / 桩协议都不必新增帧型。
   */
  kind?: 'text' | 'reasoning'
  /** DC-14 T5：本片正文所属的助手消息 id（消息级渲染/去重的判据） */
  messageId?: string
}

/**
 * 消息边界帧（DC-14 T5 / R8-2 的三段式：`message_start` → `delta`* → `message_end`）。
 *
 * 为什么需要它：一条助手消息可能"先思考、再正文、中间夹工具调用"，只有 content 帧时
 * 客户端无法判断两段文本属于同一条消息还是两条（SP-01ab §7.3 的混合消息渲染痛点）。
 * `kind` 区分文本段（`text`）与思考段（`reasoning`）—— **L-91 起两者都是真实产出的**
 * （思考段由后端 `SseChatEmitter#reasoningDelta` 开出，段内 delta 带 `kind='reasoning'`）。
 */
export interface SseMessageBoundaryFrame extends SseFrameBase {
  type: 'message_start' | 'message_end'
  messageId: string
  kind: 'text' | 'reasoning' | string
  /** 仅 message_end：本段字符数（与 done 帧对账用） */
  chars?: number
}

/** 工具开始（后端执行或挂起前的公告）。 */
export interface SseToolStartFrame extends SseFrameBase {
  type: 'tool_start'
  toolCallId: string
  name: string
  kind: ToolKind
  /** 入参 JSON 字符串 */
  args?: string
}

/** 工具执行结束。 */
export interface SseToolResultFrame extends SseFrameBase {
  type: 'tool_result'
  toolCallId: string
  name: string
  kind: ToolKind
  executed: boolean
  executedBy?: string | null
  reused?: boolean
  /** 待决条目的最终状态（DC-14 T1：BLOCKED = 被防线③拦下，未执行） */
  status?: PendingStatus | string
  /** DC-14 T5：结果铸为消息后的消息 id（`tool-<toolCallId>`，重放/重挂不变） */
  messageId?: string
  result?: string | null
  /**
   * 治理 P0-1（统一结果信封）：结局八态，后端当前恒发本字段。业务失败被异常处理器吞成文本时，
   * 只有 `outcome` 如实报 `failed`；缺字段（损坏/非当前协议帧）按真实降级处理。
   */
  outcome?: ToolOutcome
  /** 治理 P0-1：错误码（可选，null = 无码）；一期只落段/展示二期，卡面不展示 */
  code?: string | null
  /** 治理 P0-1：是否可重试（可选；旧帧没有）；一期仅契约透传，不参与卡面判定 */
  retryable?: boolean
  /** 治理 P0-1：目标资源（可选，null = 未声明）；一期仅契约透传 */
  target?: Record<string, unknown> | null
  /**
   * 信封人读文本（可选；SKIPPED 时由后端给出「未执行：上游失败…」一类说明）。
   * 卡面 reason 行在 skipped 时直接展示本字段。
   */
  message?: string | null
  /**
   * S6 批 2：工具结果的**视图通道**（additive 可选键，设计稿 §6）。
   *
   * 帧类型集仍是 16（新增的是键，不是帧名）：`result` 是给模型/人读的那一份，
   * `resultView` 是给卡面渲染器的结构化投影，两者同源。缺省 = 旧帧 → 卡面走旧形态。
   */
  resultView?: ResultView | null
  /**
   * H1 预检**展示摘要**（additive 可选键；仅确认门工具、且后端有预检时出现）。
   *
   * <p>为什么结局帧也要带：刷新恢复的全量帧重放对"已决"确认工具会跳过
   * `suspended` / `confirm_request`（挂起语义不重放），结局帧是唯一还会被应用的帧；
   * 它若不带摘要，重建出的卡就退回工具名并丢掉必要的后果说明。
   * 只含 target / impact / configSummary / conditionSummary / publishMode（内部 checks / reportHash 不下发）。
   */
  preflight?: ToolPreflightSummary | null
}

/** start_export 挂起 args 内的固定筛选 schema、当前值与草案身份（Long 一律十进制字符串）。 */
export interface SseExportFilterPending {
  taskId: string
  schema: ExportFilterSchema[]
  currentValues: ExportFilterItemInput[]
  revision: string
  fingerprint: string
}

/** HITL 确认请求（挂起等待口径）。 */
export interface SseConfirmRequestFrame extends SseFrameBase {
  type: 'confirm_request'
  toolCallId: string
  /** B1 待决卡身份（`tool:<toolCallId>`）；实时首张卡随帧下发，不必等恢复条目。 */
  cardId?: string
  /** B1 待决卡版本（唯一权威，不得在前端固定为 1）。 */
  cardVersion?: number
  name: string
  args?: string
  /** 与 args 同值（后端同时放了两份，供展示摘要用） */
  summary?: string
  /** H1 确认门预检摘要（可选增量；缺省 = 旧帧，门卡不渲染预检区） */
  preflight?: ToolPreflight | null
  /**
   * 本次确认**不可撤销**（后端 `ToolMeta.Category.P`；当前注册工具中没有 P 类）——
   * 前端据此在门卡上叠加复选框（勾选才放行「批准」）。
   *
   * 可选增量：缺省/`false` = 普通确认卡按真实参数与预检展示必要业务字段和后果，
   * 不叠加复选框。
   */
  irreversible?: boolean
}

/** HITL 确认决策回执（放行/拒绝双路径都走这里）。 */
export interface SseConfirmDecisionFrame extends SseFrameBase {
  type: 'confirm_decision'
  toolCallId: string
  name: string
  /**
   * 决策值（后端 `SseChatEmitter#confirmDecision` 实发）：`approve` / `reject` / `cancel`。
   * （确认门去超时后不再发 `timeout` 帧；旧注释里的 APPROVED/REJECTED 是内部状态名，不是本字段值。）
   */
  decision: string
  status: PendingStatus | string
  reason?: string | null
  waitedMs?: number
  /**
   * F5 批准绑定：决策回执带回的预检指纹（`PendingToolCall.preflight.reportHash`；
   * 无预检 / 旧后端帧为 null 或缺省）。一期仅契约透传，不参与卡面判定。
   */
  preflightHash?: string | null
}

/** 前端工具请求（副作用在浏览器：打开编辑器 / 触发下载）。 */
export interface SseFrontendToolRequestFrame extends SseFrameBase {
  type: 'frontend_tool_request'
  toolCallId: string
  name: string
  args?: string
  /**
   * 前端工具回执等待上限（秒）。**可选**：`generative_form` 等人工填写场景后端不设上限，
   * 帧里不带本字段；有值的即时执行类工具仍成对下发。
   */
  timeoutSeconds?: number
  /** DC-14 T4 同口径：绝对到期时刻（epoch 毫秒；后端 Long 为十进制字符串，兼容旧 number）；与 `timeoutSeconds` 成对出现（无上限时缺省）。 */
  expiresAt?: number | string
  /**
   * 服务端铸造的执行令牌（只在已签发时出现）：post-snapshot 自动前端工具认领与结果回灌
   * 必须原样携带它，客户端不得自造。
   */
  executionToken?: string
}

/** 前端工具结果回执。 */
export interface SseFrontendToolResultFrame extends SseFrameBase {
  type: 'frontend_tool_result'
  toolCallId: string
  name: string
  executed: boolean
  /** 待决条目的最终状态（BLOCKED = 被防线③拦下） */
  status?: PendingStatus | string
  /** DC-14 T5：结果铸为消息后的消息 id */
  messageId?: string
  result?: string | null
  /**
   * 治理 P0-1（统一结果信封，I1 收口）：结局八态，契约同 `tool_result` 帧。后端当前恒发
   * 本字段并优先于 `status` 词表；缺字段时按 `status` 词表/失败降级。
   */
  outcome?: ToolOutcome
  /** 治理 P0-1：错误码（可选，null = 无码）；一期不参与卡面判定 */
  code?: string | null
  /** 治理 P0-1：是否可重试（可选；旧帧没有）；一期仅契约透传 */
  retryable?: boolean
  /** 治理 P0-1：目标资源（可选，null = 未声明）；一期仅契约透传 */
  target?: Record<string, unknown> | null
  /** 信封人读文本（可选；SKIPPED 时卡面 reason 行直接展示本字段） */
  message?: string | null
}

/** 挂起公告（快照已外置 Redis，带键名与写入者实例，供"可重挂"提示）。 */
export interface SseSuspendedFrame extends SseFrameBase {
  type: 'suspended'
  runId: string
  toolCalls: PendingToolCallSnapshot[]
  stateKey?: string
  pendingKey?: string
  writtenBy?: string
}

/**
 * 心跳帧（挂起期保活；流式期只保活）。键集不固定。
 *
 * 挂起期载荷见后端 `ConfirmGate.heartbeatData`（`runId` / `suspendKind` / `toolCallId` /
 * `name` / `status` / `waitedSeconds` / `timeoutSeconds`）。去超时裁决后前端只消费它维持
 * 挂起流保活，不再据秒数折算门卡倒计时。
 * 流式期心跳（`ResilientChatService`）不带这四个键，前端据此区分两条心跳通道。
 */
export interface SseHeartbeatFrame extends SseFrameBase {
  type: 'heartbeat'
  /** 挂起种类：`confirm`（确认门）/ `frontend-tool`（前端工具）；流式期心跳无此键 */
  suspendKind?: string
  /** 本条挂起条目的 toolCallId（流式期心跳无此键） */
  toolCallId?: string
  /** 挂起等待上限（秒；仅对账口径） */
  timeoutSeconds?: number
  /** 已等待秒数（服务端钟；仅对账口径） */
  waitedSeconds?: number
  /**
   * 阶段心跳。`streaming` 是流式保活；`compacting` 是**请求前同步压缩**的
   * 独立保活（首轮 `start` 之后、压缩完成之前）；`preparing` 用于"已 start、快照未建"的
   * 重挂窗口。缺键 = 服务端未标注阶段，按普通保活处理（不进入任何阶段）。
   */
  phase?: 'streaming' | 'compacting' | 'preparing' | string
  /**
   * 本阶段**真实已用毫秒数**（服务端钟，单点取值）。
   *
   * 前端只用它显示"已用 N 秒"，**不据此折算百分比**；缺键 = 服务端未提供
   * （仅保活的心跳），前端不得编造数字。
   */
  elapsedMs?: number
  [key: string]: unknown
}

/** 断流重试公告（本轮无正文产出时才会重试）。键集不固定。 */
export interface SseRetryFrame extends SseFrameBase {
  type: 'retry'
  [key: string]: unknown
}

/** 终帧：done（正常完成或取消共用，cancelled=true 表示取消）。 */
export interface SseDoneFrame extends SseFrameBase {
  type: 'done'
  runId: string
  /**
   * 本轮 usage（上下文专项批① 起含计量增量键）：既有三维 `promptTokens/completionTokens/totalTokens`
   * 不变，新增 `est`（是否估算）· `source`（`stream`/`estimate`）· `frames`（采集到的非空 usage 帧数）·
   * `dirty`（prompt 回退的脏帧数）。旧后端没有这四个键 ⇒ 前端按"未知"处理，不显示 `≈`。
   */
  usage?: Record<string, unknown>
  model?: string
  /**
   * 上下文计量快照（上下文专项批①；每轮都带，旧后端缺该键）。
   *
   * `usedTokens` 是**真值**（`usage.promptTokens`；无 usage 时为估算并置 `est=true`），
   * `limitTokens` 为 null 表示上限未知（降级态：只显示已用，不显示百分比）。
   */
  context?: ContextUsage
  cancelled?: boolean
  /** additive：主动停止整轮为 true，HITL 拒绝/放弃当前动作为 false。 */
  userStopped?: boolean
  attempts?: number
  upstreamEvents?: number
  terminalSignal?: string
  /**
   * 批③（additive 键，帧型不变）：本轮请求带了 `params` 但被策略锁住
   * （`ai_setting['allow.userParams']=false`）⇒ 参数<b>未生效</b>。缺键 = 参数允许或本轮没带。
   */
  paramsLocked?: boolean
  /**
   * 上游以 `finish_reason=length` 收尾（达到 max_tokens）：本轮已有正文被截断，后端不重试。
   * additive 可选键；缺键 = 未截断（旧后端），"没说"与"没截断"因此可区分。
   */
  truncated?: boolean
  /**
   * 安全事件摘要（防护批③ B3-4；**additive 可选键**，帧类型集仍是 16）。
   *
   * `{redacted, rules, blocked}`：本轮正文里被脱敏的处数、命中的规则 id、是否被阻断。
   * **未命中时后端不写该键** —— "没发生"与"发生 0 次"必须可区分（与 `context` 同姿态）。
   */
  safety?: {
    redacted: number
    rules: string[]
    blocked: boolean
  }
}

/**
 * 上下文占用（`done.context` 与端点 `GET /api/ai/context/{sessionId}` 的公共子集）。
 *
 * 刻意与后端设计稿 §3.4(a) 逐键对应；`percent` 由服务端算（一位小数），前端不重复折算 ——
 * 前后端各自 round 一次会出现"49.95 → 一个显示 50.0、另一个 49.9"的同源分歧。
 */
export interface ContextUsage {
  usedTokens: number
  /** null = 上限未知（降级态） */
  limitTokens: number | null
  /** 服务端算好的百分比（一位小数）；上限未知时为 null */
  percent: number | null
  /** 本轮压缩级别（`none`/`L1`/`L2`/`L3`） */
  level: string
  /** usedTokens 是否来自估算（界面显示 `≈` 的唯一来源） */
  est: boolean
  /** 熔断态（`closed`/`open`/`half_open`；批③ 写入，批① 恒 closed） */
  circuit?: string
}

/** 压缩事件帧（仅在真发生压缩时出现）。 */
export interface SseContextFrame extends SseFrameBase {
  type: 'context'
  /** 实际应用的级别（批① 只到 `L1`） */
  level: string
  /** 压缩前/后的历史估算 */
  before: number
  after: number
  /** 折叠掉的 Turn 数（L1 恒 0：只清结果不丢轮） */
  turns: number
  /** 丢掉的 token（L1 恒 0） */
  lostTokens: number
  reason: string
  est: boolean
  /** B3（additive）：稳定事实身份；只有已提交压缩才有。 */
  eventId?: string
  committed?: boolean
  cause?: string
  anchorToolCallId?: string | null
  runId?: string
  atMs?: number | string
}

/** 终帧：error。 */
export interface SseErrorFrame extends SseFrameBase {
  type: 'error'
  runId: string
  code: string
  message: string
  /**
   * `true` = 这条 error 的语义是<b>终态暂不可确认</b>（中性视图），
   * 不是普通失败。`code` 仍可是 `AI_REDIS_UNAVAILABLE` —— 前端**只能**认本显式键
   * （或 `turn_end=unconfirmed`），不得拿故障码推断"可能成功"。
   */
  unconfirmed?: boolean
  /** additive 取消来源；仅 AI_RUN_CANCELLED 类终帧使用。 */
  userStopped?: boolean
}

/**
 * 一轮对话的 SSE 帧判别联合（后端 16 类；思考段走 `delta{kind:'reasoning'}`，不另设帧型）。
 */
export type SseFrame =
  | SseStartFrame
  | SseContextFrame
  | SseMessageBoundaryFrame
  | SseDeltaFrame
  | SseToolStartFrame
  | SseToolResultFrame
  | SseConfirmRequestFrame
  | SseConfirmDecisionFrame
  | SseFrontendToolRequestFrame
  | SseFrontendToolResultFrame
  | SseSuspendedFrame
  | SseHeartbeatFrame
  | SseRetryFrame
  | SseDoneFrame
  | SseErrorFrame

/** 终帧判定：只有 done / error 是终帧（缺终帧 = 断流，按 ADR-6 提示）。 */
export function isTerminalFrame(frame: SseFrame): frame is SseDoneFrame | SseErrorFrame {
  return frame.type === 'done' || frame.type === 'error'
}

function hasNullTabId(value: Record<string, unknown>): boolean {
  return hasOwn(value, 'tabId') && value.tabId === null
}

function hasValidChatEnvelope(value: Record<string, unknown>): boolean {
  if (!hasNullTabId(value)) {
    return false
  }
  if (!isString(value.conversationId) || isObjectLike(value.conversationId) || value.conversationId.length === 0) {
    return false
  }
  if (!hasOwn(value, 'version')) {
    return false
  }
  const version = value.version
  if (typeof version !== 'number' || !Number.isFinite(version) || !Number.isInteger(version)) {
    return false
  }
  if (version > 0) {
    return true
  }
  return version === 0 && value.type === 'error' && value.unconfirmed === true
}

/** 运行时校验：把任意 JSON 值收窄为 SseFrame（只认后端白名单，缺失协议基础字段或值非法一律丢弃）。 */
export function toSseFrame(value: unknown): SseFrame | null {
  if (!isObjectLike(value)) {
    return null
  }
  const candidate = value as Record<string, unknown>
  if (!isString(candidate.type) || isObjectLike(candidate.type)) {
    return null
  }
  if (!(SseFrameTypes as readonly string[]).includes(candidate.type)) {
    return null
  }
  if (!hasValidChatEnvelope(candidate)) {
    return null
  }
  return value as SseFrame
}

/** 十进制序号身份：只认十进制字符串并原样返回；其余（含 number）一律 null。 */
export function seqIdentityOf(value: unknown): string | null {
  return isString(value) && !isObjectLike(value) && /^\d+$/.test(value) ? value : null
}

/**
 * 帧序号的读取（DC-14 T6）：只认十进制字符串身份；缺字段/非十进制一律 null
 * （无序号帧按"照收"处理，不参与孤儿过滤）。
 */
export function frameSeq(frame: SseFrame): string | null {
  return seqIdentityOf((frame as { seq?: unknown }).seq)
}

/**
 * 两个十进制序号身份的精确大小比较（-1/0/1）。
 *
 * <p>BigInt 只用于比较，序号身份始终保留十进制字符串 —— 超过 2^53 也不丢位、不折算。
 */
export function compareSeq(left: string, right: string): number {
  const a = BigInt(left)
  const b = BigInt(right)
  return a < b ? -1 : a > b ? 1 : 0
}

/** 取较大序号（null/undefined = 无锚点）；身份原串返回。 */
export function maxSeq(left: string | null | undefined, right: string | null | undefined): string | null {
  if (isNil(left)) {
    return right ?? null
  }
  if (isNil(right)) {
    return left
  }
  return compareSeq(left, right) >= 0 ? left : right
}

// ── B6 会话级 Snapshot / Delta / ReplayPage / Feedback 契约 ──────────────────────────

/** 会话级 Long 序号/代次；wire 通常是 JSON number，也接受十进制字符串。 */
export type ConversationLong = number | string

/** 消息级 replay 模式：full = 仅清空该消息 parts 重建；delta = 续写已确认前缀 / 重置末尾未闭合临时段。 */
export type ConversationReplayMode = 'full' | 'delta'

/** 会话事件回放页状态（D04-SSE-007 / R36）。 */
export type ConversationReplayStatus =
  | 'OK'
  | 'ARCHIVE_GAP'
  | 'CURSOR_AHEAD'
  | 'VERSION_MISMATCH'
  | 'RUN_SWITCH'
  | 'UNAVAILABLE'

export interface ConversationViewPart {
  partId: string
  kind: string
  payload: string
  open: boolean
  closed: boolean
}

export interface ConversationViewMessage {
  messageId: string
  role: string
  status: string
  parts: ConversationViewPart[]
  metadata: Record<string, unknown>
}

export interface ConversationPendingCard {
  cardId: string
  type: string
  runId: string
  turnId: string
  schemaVersion: number
  version: number
  status: string
  decision?: string | null
  toolCallId: string
  createdAtMs: number | string
}

/** GET /api/ai/conversations/{conversationId}/snapshot 的 canonical 全量快照。 */
export interface ConversationSnapshot {
  tabId: null
  conversationId: string
  version: ConversationLong
  coveredSeq: ConversationLong
  activeRunId: string | null
  runStatus: string
  messages: ConversationViewMessage[]
  pendingCards: ConversationPendingCard[]
}

/**
 * 会话级事件增量。消息/part 语义帧必填 messageId/partId/open/closed/replay；
 * 无消息/part 语义的帧不携带这些字段。
 */
export interface ConversationDelta {
  tabId: null
  conversationId: string
  version: ConversationLong
  eventSeq: ConversationLong
  runId: string
  kind: string
  payload: Record<string, unknown>
  messageId?: string | null
  partId?: string | null
  open?: boolean | null
  closed?: boolean | null
  replay?: ConversationReplayMode | null
}

/** GET /api/ai/conversations/{conversationId}/events 的回放页。 */
export interface ConversationReplayPage {
  status: ConversationReplayStatus
  events: ConversationDelta[]
  highSeq: ConversationLong
  lowSeq: ConversationLong
}

export type Snapshot = ConversationSnapshot
export type Delta = ConversationDelta
export type ReplayPage = ConversationReplayPage
export type ReplayStatus = ConversationReplayStatus
export type ConversationMessage = ConversationViewMessage
export type ConversationPart = ConversationViewPart

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return isObjectLike(value) && !Array.isArray(value)
}

/** 非负十进制 Long 的统一文本身份（number 必须是有限非负整数；非法返回 null）。 */
export function conversationSeqText(value: unknown): string | null {
  if (typeof value === 'number') {
    if (!Number.isFinite(value) || !Number.isInteger(value) || value < 0) {
      return null
    }
    return String(value)
  }
  if (isString(value) && /^\d+$/.test(value)) {
    try {
      return BigInt(value).toString()
    } catch {
      return null
    }
  }
  return null
}

function hasOwn(record: Record<string, unknown>, key: string): boolean {
  return Object.prototype.hasOwnProperty.call(record, key)
}

function isReplayMode(value: unknown): value is ConversationReplayMode {
  return value === 'full' || value === 'delta'
}

function toConversationPart(value: unknown): ConversationViewPart | null {
  if (!isPlainRecord(value)) {
    return null
  }
  if (!isString(value.partId) || value.partId.length === 0
    || !isString(value.kind) || value.kind.length === 0
    || !isString(value.payload)) {
    return null
  }
  return {
    partId: value.partId,
    kind: value.kind,
    payload: value.payload,
    open: typeof value.open === 'boolean' ? value.open : false,
    closed: typeof value.closed === 'boolean' ? value.closed : false
  }
}

function toConversationMessage(value: unknown): ConversationViewMessage | null {
  if (!isPlainRecord(value)) {
    return null
  }
  if (!isString(value.messageId) || value.messageId.length === 0 || !isString(value.role)) {
    return null
  }
  if (!Array.isArray(value.parts)) {
    return null
  }
  const parts: ConversationViewPart[] = []
  for (const rawPart of value.parts) {
    const part = toConversationPart(rawPart)
    if (part === null) {
      return null
    }
    parts.push(part)
  }
  return {
    messageId: value.messageId,
    role: value.role,
    status: isString(value.status) ? value.status : 'CLOSED',
    parts,
    metadata: isPlainRecord(value.metadata) ? {...value.metadata} : {}
  }
}

function toConversationCard(value: unknown): ConversationPendingCard | null {
  if (!isPlainRecord(value)) {
    return null
  }
  if (!isString(value.cardId) || value.cardId.length === 0 || !isString(value.type)
    || !isString(value.runId) || !isString(value.turnId)
    || !isString(value.toolCallId) || value.toolCallId.length === 0
    || !isString(value.status)) {
    return null
  }
  const schemaVersion = Number(conversationSeqText(value.schemaVersion) ?? '')
  const version = Number(conversationSeqText(value.version) ?? '')
  if (!Number.isFinite(schemaVersion) || !Number.isFinite(version)) {
    return null
  }
  const createdAt = conversationSeqText(value.createdAtMs)
  if (createdAt === null) {
    return null
  }
  const decision = value.decision === null || value.decision === undefined
    ? null
    : (isString(value.decision) ? value.decision : null)
  return {
    cardId: value.cardId,
    type: value.type,
    runId: value.runId,
    turnId: value.turnId,
    schemaVersion,
    version,
    status: value.status,
    decision,
    toolCallId: value.toolCallId,
    createdAtMs: typeof value.createdAtMs === 'number' ? value.createdAtMs : createdAt
  }
}

/** 运行时校验：会话 Snapshot 必填字段缺一即 null（不补造默认快照）。 */
export function toConversationSnapshot(value: unknown): ConversationSnapshot | null {
  if (!isPlainRecord(value)) {
    return null
  }
  if (!hasNullTabId(value)
    || !isString(value.conversationId) || value.conversationId.length === 0
    || !hasOwn(value, 'version') || conversationSeqText(value.version) === null
    || !hasOwn(value, 'coveredSeq') || conversationSeqText(value.coveredSeq) === null
    || !hasOwn(value, 'activeRunId')
    || (value.activeRunId !== null && !isString(value.activeRunId))
    || !isString(value.runStatus) || value.runStatus.length === 0
    || !Array.isArray(value.messages) || !Array.isArray(value.pendingCards)) {
    return null
  }
  const messages: ConversationViewMessage[] = []
  for (const rawMessage of value.messages) {
    const message = toConversationMessage(rawMessage)
    if (message === null) {
      return null
    }
    messages.push(message)
  }
  const pendingCards: ConversationPendingCard[] = []
  for (const rawCard of value.pendingCards) {
    const card = toConversationCard(rawCard)
    if (card === null) {
      return null
    }
    pendingCards.push(card)
  }
  return {
    tabId: null,
    conversationId: value.conversationId,
    version: value.version as ConversationLong,
    coveredSeq: value.coveredSeq as ConversationLong,
    activeRunId: value.activeRunId as string | null,
    runStatus: value.runStatus,
    messages,
    pendingCards
  }
}

/** 消息/part 语义帧的完整闭集（与后端 ConversationEventStore 校验口径对齐，并含旧帧名）。 */
export const CONVERSATION_MESSAGE_SCOPED_KINDS: ReadonlySet<string> = new Set([
  'message_start', 'message_delta', 'message_end',
  'part_start', 'part_delta', 'part_end',
  'text_delta', 'reasoning_delta',
  'tool_call', 'tool_result', 'tool_start',
  'delta', 'replay'
])

/** 无消息/part 语义的业务帧闭集（不得携带 messageId/partId/open/closed/replay）。 */
export const CONVERSATION_NON_MESSAGE_KINDS: ReadonlySet<string> = new Set([
  'start', 'context', 'confirm_request', 'confirm_decision',
  'frontend_tool_request', 'frontend_tool_result', 'suspended',
  'heartbeat', 'retry', 'done', 'error', 'terminal',
  'pending_card', 'card_update', 'card', 'run_switch', 'snapshot'
])

export const CONVERSATION_KNOWN_KINDS: ReadonlySet<string> = new Set([
  ...CONVERSATION_MESSAGE_SCOPED_KINDS,
  ...CONVERSATION_NON_MESSAGE_KINDS
])

function hasAnyMessageField(value: Record<string, unknown>): boolean {
  return (value.messageId !== undefined && value.messageId !== null)
    || (value.partId !== undefined && value.partId !== null)
    || (value.open !== undefined && value.open !== null)
    || (value.closed !== undefined && value.closed !== null)
    || (value.replay !== undefined && value.replay !== null)
}

function validNonMessagePayload(kind: string, payload: Record<string, unknown>): boolean {
  if (kind === 'frontend_tool_request' || kind === 'confirm_request') {
    return isString(payload.toolCallId) && payload.toolCallId.length > 0
      && isString(payload.name) && payload.name.length > 0
  }
  if (kind === 'confirm_decision' || kind === 'frontend_tool_result') {
    return isString(payload.toolCallId) && payload.toolCallId.length > 0
  }
  return true
}

/**
 * 运行时校验：会话 Delta（完整 kind 闭集 + 消息/part 必填字段 + 业务帧最小载荷）。
 *
 * <p>消息/part 语义帧必须同时具备 messageId/partId/open/closed/replay；replay 必填且只能是
 * full/delta。无消息/part 语义的帧不得携带这些字段。未知 kind、缺字段、非法 replay 一律 null，
 * 由上层 fail-closed 进入单飞 resnapshot，不静默跳过。
 */
export function toConversationDelta(value: unknown): ConversationDelta | null {
  if (!isPlainRecord(value)) {
    return null
  }
  if (!hasNullTabId(value)
    || !isString(value.conversationId) || value.conversationId.length === 0
    || !hasOwn(value, 'version') || conversationSeqText(value.version) === null
    || !hasOwn(value, 'eventSeq') || conversationSeqText(value.eventSeq) === null
    || !isString(value.runId) || value.runId.length === 0
    || !isString(value.kind) || value.kind.length === 0
    || !isPlainRecord(value.payload)) {
    return null
  }
  const kind = value.kind
  if (!CONVERSATION_KNOWN_KINDS.has(kind)) {
    return null
  }
  let messageId: string | null = null
  let partId: string | null = null
  let open: boolean | null = null
  let closed: boolean | null = null
  let replay: ConversationReplayMode | null = null
  if (CONVERSATION_MESSAGE_SCOPED_KINDS.has(kind)) {
    if (!isString(value.messageId) || value.messageId.length === 0
      || !isString(value.partId) || value.partId.length === 0
      || typeof value.open !== 'boolean' || typeof value.closed !== 'boolean'
      || !isReplayMode(value.replay)) {
      return null
    }
    if (value.open && value.closed) {
      return null
    }
    messageId = value.messageId
    partId = value.partId
    open = value.open
    closed = value.closed
    replay = value.replay
  } else {
    if (hasAnyMessageField(value)) {
      return null
    }
    const payload = value.payload as Record<string, unknown>
    if (!validNonMessagePayload(kind, payload)) {
      return null
    }
  }
  return {
    tabId: null,
    conversationId: value.conversationId,
    version: value.version as ConversationLong,
    eventSeq: value.eventSeq as ConversationLong,
    runId: value.runId,
    kind,
    payload: {...value.payload},
    messageId,
    partId,
    open,
    closed,
    replay
  }
}

const REPLAY_STATUSES: readonly ConversationReplayStatus[] = [
  'OK', 'ARCHIVE_GAP', 'CURSOR_AHEAD', 'VERSION_MISMATCH', 'RUN_SWITCH', 'UNAVAILABLE'
]

export interface ConversationReplayPageValidation {
  conversationId?: string
  cursor?: string | number
  expectedVersion?: string | number
  expectedRunId?: string | null
}

/**
 * 运行时校验：ReplayPage（整页校验后才允许应用）。
 *
 * <p>除字段形状外还验证：lowSeq <= highSeq + 1（空 Stream 有效 lowSeq=highSeq+1）；
 * 非 OK 不得携带 events；OK 事件互相严格 +1、与请求 cursor+1 对齐、不超过 highSeq、空页只允许
 * cursor==highSeq；事件 conversationId/version/runId 与当前现场一致。任一不满足即 null（零应用）。
 */
export function toConversationReplayPage(
  value: unknown,
  validation: ConversationReplayPageValidation = {}
): ConversationReplayPage | null {
  if (!isPlainRecord(value)) {
    return null
  }
  if (!isString(value.status) || !(REPLAY_STATUSES as readonly string[]).includes(value.status)
    || !Array.isArray(value.events)
    || !hasOwn(value, 'highSeq') || conversationSeqText(value.highSeq) === null
    || !hasOwn(value, 'lowSeq') || conversationSeqText(value.lowSeq) === null) {
    return null
  }
  const status = value.status as ConversationReplayStatus
  const highSeqText = conversationSeqText(value.highSeq) as string
  const lowSeqText = conversationSeqText(value.lowSeq) as string
  if (BigInt(lowSeqText) > BigInt(highSeqText) + 1n) {
    return null
  }
  if (status !== 'OK' && value.events.length > 0) {
    return null
  }
  const events: ConversationDelta[] = []
  for (const rawEvent of value.events) {
    const event = toConversationDelta(rawEvent)
    if (event === null) {
      return null
    }
    events.push(event)
  }
  if (validation.conversationId !== undefined) {
    if (events.some((event) => event.conversationId !== validation.conversationId)) {
      return null
    }
  }
  const expectedVersion = validation.expectedVersion === undefined
    ? null
    : conversationSeqText(validation.expectedVersion)
  if (validation.expectedVersion !== undefined && expectedVersion === null) {
    return null
  }
  const expectedRunId = validation.expectedRunId === undefined
    ? undefined
    : (validation.expectedRunId ?? null)
  if (events.some((event) => expectedVersion !== null
    && conversationSeqText(event.version) !== expectedVersion)) {
    return null
  }
  if (events.some((event) => expectedRunId !== undefined && event.runId !== expectedRunId)) {
    return null
  }
  if (status === 'OK') {
    const cursorText = validation.cursor === undefined ? null : conversationSeqText(validation.cursor)
    if (validation.cursor !== undefined && cursorText === null) {
      return null
    }
    if (cursorText !== null) {
      if (BigInt(cursorText) > BigInt(highSeqText)) {
        return null
      }
      if (BigInt(cursorText) + 1n < BigInt(lowSeqText)) {
        return null
      }
    }
    if (events.length === 0) {
      if (cursorText !== null && BigInt(cursorText) !== BigInt(highSeqText)) {
        return null
      }
    } else {
      let previous = cursorText === null ? null : BigInt(cursorText)
      for (const event of events) {
        const seqText = conversationSeqText(event.eventSeq)
        if (seqText === null) {
          return null
        }
        const seq = BigInt(seqText)
        if (previous !== null && seq !== previous + 1n) {
          return null
        }
        previous = seq
        if (seq > BigInt(highSeqText)) {
          return null
        }
      }
      if (cursorText !== null && BigInt(conversationSeqText(events[0]?.eventSeq) as string) !== BigInt(cursorText) + 1n) {
        return null
      }
    }
  }
  return {
    status,
    events,
    highSeq: value.highSeq as ConversationLong,
    lowSeq: value.lowSeq as ConversationLong
  }
}
