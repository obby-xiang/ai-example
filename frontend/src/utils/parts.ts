/**
 * 消息段（`parts`）纯函数层：消息段的唯一写口。
 *
 * 结构约定：
 * - `ChatMessage.parts` 是**唯一真值**（带顺序信息的判别联合：text / reasoning / tool）；
 * - `content` / `reasoning` / `toolRuns` / `pendingCall` 四个字段是**派生投影**，
 *   只允许由 {@link deriveProjections} 写入（delta / reasoning 高频路径在 store 侧与段文本**锁步** `+=`，不触发全量重算）；
 * - 帧 → 段的写入只经 {@link applyFrameToParts}，帧级守卫（轮次归属 / seq 幂等）留在
 *   `stores/ai.ts` 的 `handleFrame`。
 *
 * 本文件**不依赖 store**（纯函数：入参 message 就地改写、返回 void），便于仓内 vitest 直测。
 */
import { isEmpty, isFinite, isNil, isObjectLike, last as lastElement, trim, uniq } from 'lodash'
import { toTaskIdText } from '@/utils/task-id'
import { toSafeEpochMs } from '@/utils/safe-time'
import {
  GENERATIVE_FORM_TOOL,
  type ChatMessage,
  type CompactionEventPart,
  type MessagePart,
  type PendingToolCall,
  type ReasoningPart,
  type TextPart,
  type ToolPart,
  type ToolPartPatch,
  type ToolRun,
  type ToolRunStatus
} from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import { isBlankText, isStartLaunchTool, parseReviewAssignmentResult } from '@/utils/blocks'
import { parseToolArgs } from '@/utils/frontend-tools'
import { parseImportPrepareSubmission } from '@/utils/import-prepare-submission'
import { translate } from '@/composables/useCopy'
import { logCaughtError } from '@/utils/log-caught-error'


/** 段序列的下一个 seg（单调递增：封口后另起的段不复用旧编号）。 */
export function nextSeg(parts: MessagePart[]): number {
  return parts.reduce((max, part) => Math.max(max, part.seg), -1) + 1
}

/**
 * 取"当前可续写的同类段"，没有则另起一段（seg 递增，streaming=true）。
 *
 * 口径：只有**末尾**且**同类型且未封口**的段才续写 —— 中间夹了工具段/思考段即视为新段
 * （这正是 parts 相对 content 单字段要多记的顺序信息）。
 *
 * 另起新段前，把被中断的**末尾流式段**（交错的另一类：text ↔ reasoning）
 * 先封口 —— 与 {@link sealTrailingStreamPart} 对称。段级状态参与后续状态机，
 * 不封口会出现"两段同时 streaming"的假态。
 *
 * 思考段的接收锚（`startedAt` / `lastFrameAt` / `lastFrameLocalAt`）**只在这里**落 ——
 * 新起段与续写已在流的段都走 {@link noteReasoningFrame}，调用方不必再各自补一次。`atMs` 对
 * **正文段**只有"封口被中断的上一段"这一个用途，绝不写进正文段（文本段无计时语义）。
 */
export function openStreamPart(message: ChatMessage, kind: 'text' | 'reasoning', atMs?: number | string): TextPart | ReasoningPart {
  const at = toSafeEpochMs(atMs)
  const last = lastElement(message.parts)
  if (last && last.kind === kind && last.streaming) {
    if (last.kind === 'reasoning') {
      noteReasoningFrame(last, at ?? undefined)
    }
    return last
  }
  if (last && (last.kind === 'text' || last.kind === 'reasoning') && last.streaming) {
    sealStreamPart(last, at ?? undefined)
  }
  const seg = nextSeg(message.parts)
  if (kind === 'reasoning') {
    // 起点取**本帧**的服务端 atMs（`message_start{kind:'reasoning'}` 优先；缺 atMs
    // 则由首个思考 delta 补上）。没有 atMs 就不造起点 —— 面板据此不显示耗时。
    const part: ReasoningPart = { kind: 'reasoning', seg, text: '', streaming: true }
    message.parts.push(part)
    noteReasoningFrame(part, at ?? undefined)
    return part
  }
  const part: TextPart = { kind: 'text', seg, text: '', streaming: true }
  message.parts.push(part)
  return part
}

/**
 * 段封口的**唯一**收尾：置 `streaming=false`，并给思考段补 `endedAt`。
 *
 * `endedAt` 只认服务端 `atMs`（封口帧自己的时刻），脚本内没有帧时刻时退回
 * 该段最后一次帧的 `lastFrameAt`（仍是服务端钟）—— 两条都不成立就留空，绝不按本地 now 编一个。
 */
function sealStreamPart(part: TextPart | ReasoningPart, atMs?: number | string): void {
  if (!part.streaming) {
    return
  }
  part.streaming = false
  if (part.kind === 'reasoning' && part.endedAt === undefined) {
    const endedAt = toSafeEpochMs(atMs) ?? toSafeEpochMs(part.lastFrameAt)
    if (endedAt !== null) {
      part.endedAt = endedAt
    }
  }
}

/**
 * 思考帧的**接收锚**：服务端 `atMs` + 本地收帧时刻成对落段。
 *
 * 计时不用 `Date.now() - 服务端 atMs`（两端钟差会整段偏移），而是
 * `(lastFrameAt - startedAt) + (now - lastFrameLocalAt)` —— 钟差被这一对锚吸收。刷新读回时
 * 本地锚由镜像 `savedAt` 重播（镜像不持久化本字段），离线/关闭页签的那段也计入真实已用时长。
 * 旧帧没有 `atMs` 时什么都不写（保持"无起点不显示"）。
 */
function noteReasoningFrame(part: ReasoningPart, atMs?: number | string, receivedAtMs?: number): void {
  const at = toSafeEpochMs(atMs)
  if (at === null) {
    return
  }
  if (part.startedAt === undefined) {
    part.startedAt = at
  }
  const lastFrameAt = toSafeEpochMs(part.lastFrameAt)
  // 单调：重连全量回放会从更早的帧重放，不能把已观测到的 lastFrameAt 往回拨（否则秒表倒退）。
  if (lastFrameAt === null || at >= lastFrameAt) {
    part.lastFrameAt = at
    part.lastFrameLocalAt = receivedAtMs ?? Date.now()
  }
}

/** 消息内最后一个思考段（`message_end{kind:'reasoning'}` 落 `endedAt` 的定位口径）。 */
function lastReasoningPart(message: ChatMessage): ReasoningPart | null {
  for (let index = message.parts.length - 1; index >= 0; index -= 1) {
    const part = message.parts[index]
    if (part && part.kind === 'reasoning') {
      return part
    }
  }
  return null
}

/**
 * 思考段已用时长（毫秒；`null` = 无起点 ⇒ 面板不显示计时）。
 *
 * 实时 / 续跑 / 重连 / **刷新在途**都走本函数。换算只用**帧接收锚**：
 * 收帧那一刻同时记下服务端 `lastFrameAt` 与本地 `lastFrameLocalAt`，时长 =
 * `(lastFrameAt - startedAt) + (now - lastFrameLocalAt)` —— 等价于 `now - (startedAt + 钟差)`，
 * 刷新/离线的那段也计入，且**不做** `Date.now() - 服务端 atMs` 的裸减法（两端钟差被接收锚吸收）。
 *
 * - `endedAt` 后静止：两端都是服务端钟，直接相减（不受本地钟影响）；
 * - 没有接收锚的段：只报服务端已确认的 `lastFrameAt - startedAt`，
 *   不拿本地 now 猜（宁可偏低，不虚报）；
 * - 已完成轮没有这些键 ⇒ 返回 null，**不按当前时刻回算**、不给数据补造耗时。
 */
export function reasoningElapsedMs(part: ReasoningPart, nowMs: number): number | null {
  const startedAt = toSafeEpochMs(part.startedAt)
  if (startedAt === null) {
    return null
  }
  const endedAt = toSafeEpochMs(part.endedAt)
  if (endedAt !== null) {
    return Math.max(0, endedAt - startedAt)
  }
  const lastFrameAt = toSafeEpochMs(part.lastFrameAt)
  const confirmed = lastFrameAt !== null ? Math.max(0, lastFrameAt - startedAt) : 0
  if (part.streaming) {
    if (typeof part.lastFrameLocalAt === 'number' && isFinite(part.lastFrameLocalAt)) {
      return confirmed + Math.max(0, nowMs - part.lastFrameLocalAt)
    }
    return confirmed
  }
  if (lastFrameAt !== null) {
    return confirmed
  }
  return null
}

/**
 * 封口末尾的流式段（工具段插入前 / message_end / done / error 收尾调用）。
 *
 * o-R1：本函数在批2 起公开化 —— 轮终态（done / error）与段边界（message_end）都必须封口，
 * 否则"已完成的消息里仍有 streaming 段"（刷新后由镜像重建会把这个假态一并持久化）。
 */
export function sealTrailingStreamPart(message: ChatMessage): void {
  const last = lastElement(message.parts)
  if (last && (last.kind === 'text' || last.kind === 'reasoning') && last.streaming) {
    sealStreamPart(last)
  }
}

/**
 * 恢复边界：把刷新归一置为非流式的末尾 text/reasoning 段重新打开。
 * 只改 streaming，保留段身份、计时锚和文本；已结束或跨工具边界时不重开。
 */
export function reopenRecoveredStreamPart(message: ChatMessage): void {
  const streaming = message.streaming
  const done = message.done
  if ((typeof streaming !== 'boolean' || !streaming) || (typeof done !== 'boolean' || done)) {
    return
  }
  const last = lastElement(message.parts)
  if (isNil(last) || (last.kind !== 'text' && last.kind !== 'reasoning')) {
    return
  }
  if (last.kind === 'reasoning' && last.endedAt !== undefined) {
    return
  }
  last.streaming = true
}

/**
 * 工具段**诊断分层**的分类（`null` = 卡面照常展示，不分层）。
 *
 * 卡面只展示**给用户看**的结果；内部码（`TOOL_BUDGET_EXHAUSTED` / `RESOURCE_LOCKED` /
 * `KIND_MISMATCH`）、`app.ai.*` 配置键、回灌端点路径、陈旧确认卡的 `runId/toolCallId`
 * 属技术诊断。段里仍可能带这些标识，本分类是**前端展示层的安全网**：
 * - `staleGate`：无决策的 CONFIRM 段已 expired/cancelled，且文本里还残留机器标识；
 * - `skipped`：skipped 段的文本仍是模型向/机器向（预算、步数上限、配置键）；
 * - `internal`：blocked（**未执行**）段里残留内部码/路径（错入口、资源锁同族）。
 *
 * 业务失败说明照常展示；只有明确的机器标记、异常类名或内部标识才归入技术诊断。
 */
export type PartDiagnostic = 'skipped' | 'staleGate' | 'internal'

/** 机器向文本的判据（稳定机器码、异常类名、内部标识或路径；不按中文措辞猜语义）。 */
const INTERNAL_MARKER_RE = /(?:^|[^A-Za-z0-9_])(?:TOOL_BUDGET_EXHAUSTED|TOOL_STEP_LIMIT|TOOL_KIND_MISMATCH|RESOURCE_LOCKED|SCOPE_NOT_DISCLOSED|UPSTREAM_FAILED|TOOL_ALREADY_CLAIMED|CREATE_TASK_TURN_LIMIT|UNKNOWN_TOOL_CALL|UNKNOWN_RUN)(?:[^A-Za-z0-9_]|$)|app\.ai\.[a-z]|\/api\/ai\/frontend-tool-result|toolCallId=|runId\/toolCallId/
const TECHNICAL_ERROR_RE = /\b[A-Za-z_$][\w$]*(?:Error|Exception)\b\s*[:：]?|\b(?:error|exception)\s*[:：]|\b(?:runId|toolCallId|fileId|sessionId)\s*[=:]|[A-Za-z]:\\|\/(?:home|var|usr|etc|opt|tmp|private)\//i

function hasInternalMarker(part: ToolPart): boolean {
  return INTERNAL_MARKER_RE.test(`${part.reason ?? ''}\n${part.result ?? ''}`)
}

function hasTechnicalFailure(part: ToolPart): boolean {
  return TECHNICAL_ERROR_RE.test(`${part.reason ?? ''}\n${part.result ?? ''}`)
}

export function partDiagnosticOf(part: MessagePart): PartDiagnostic | null {
  if (part.kind !== 'tool' || part.status === 'succeeded' || (!hasInternalMarker(part) && !hasTechnicalFailure(part))) {
    return null
  }
  const staleGate = part.kind2 === 'CONFIRM'
    && part.decision === undefined
    && (part.status === 'expired' || part.status === 'cancelled')
  if (staleGate) {
    return 'staleGate'
  }
  if (part.status === 'skipped') {
    return 'skipped'
  }
  return part.status === 'blocked' || hasTechnicalFailure(part) ? 'internal' : null
}

/** 该段的 `result` 自身是否就是机器向文本（`true` ⇒ 卡面「输出」位让位给诊断详情，不同屏双显）。 */
export function isPartResultInternal(part: MessagePart): boolean {
  return part.kind === 'tool' && part.status !== 'succeeded'
    && (INTERNAL_MARKER_RE.test(part.result ?? '') || TECHNICAL_ERROR_RE.test(part.result ?? ''))
}

/**
 * 收进「诊断详情」的原文：只收**自身带机器记号**的字段（reason / result 去重后拼接）。
 * 人话字段不高亮进诊断层（否则同一句人话会在「输出」与「诊断详情」各出现一次）。
 * 无分层或无可收原文 ⇒ null。
 */
export function partDiagnosticText(part: MessagePart): string | null {
  if (part.kind !== 'tool' || partDiagnosticOf(part) === null) {
    return null
  }
  const values = [part.reason, part.result]
    .filter((value): value is string => typeof value === 'string'
      && !isEmpty(trim(value))
      && INTERNAL_MARKER_RE.test(value))
  const unique = uniq(values)
  return !isEmpty(unique) ? unique.join('\n\n') : null
}

/** 定位工具段（不建段）。 */
export function findToolPart(message: ChatMessage, toolCallId: string): ToolPart | null {
  const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
  return part && part.kind === 'tool' ? part : null
}

/**
 * 工具段的**用户文案结构化插值**（`userTextCode` 的配套 args）。
 *
 * <p>卡面文案一律 `t(code, args)`，**不许**再从中文回执里正则反解参数
 * （例如从「本轮已创建任务 #12」抠 id）。字段来源优先级：
 * <ol>
 * <li>段上的 `userTextArgs`（帧/历史透传；后端尚未发 ⇒ 缺省）；</li>
 * <li>帧级 `target`（`tool_result.target` 的结构化目标，部分工具会带 `taskId`/`jobId`）。</li>
 * </ol>
 * 都没有 ⇒ `null` = 按"无插值"渲染（词条里的 `{id}` 空串）。这是**唯一的适配点**：
 * 后端补发 `userTextArgs` 后无需再改 UI。
 */
export function userTextArgsOf(part: Pick<ToolPart, 'userTextArgs' | 'target'>): Record<string, unknown> | null {
  const args = part.userTextArgs
  if (isObjectLike(args)) {
    return args as Record<string, unknown>
  }
  const target = part.target
  return isObjectLike(target) ? target as Record<string, unknown> : null
}

/** 作业号只读结构化 `target.jobId`；展示文本与旧 history 均不参与关联。 */
export function jobIdOfToolResult(
  _result: unknown,
  structured?: Record<string, unknown> | null
): string | null {
  return toTaskIdText(structured?.jobId)
}

/**
 * 工具帧 → `parts` 的**唯一写点**：与旧的 `upsertToolRun` 同语义
 * （按 toolCallId 就地 spread 合并，不产生重复段）。
 *
 * 新建时先**封口末尾的流式段**（工具调用之后到达的正文属于新的一段，seg 单调递增）；
 * `createIfMissing=false` = 只更新语义（段已存在才写；③b D5 起 suspended 帧不再用此形态），
 * status 省略时保留段上原值，理由见 {@link ToolPartPatch}。
 */
export function upsertToolPart(message: ChatMessage, patch: ToolPartPatch, createIfMissing = true): void {
  const index = message.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === patch.toolCallId)
  const existing = index >= 0 ? message.parts[index] : undefined
  if (existing && existing.kind === 'tool') {
    message.parts.splice(index, 1, { ...existing, ...patch })
    return
  }
  const status = patch.status
  if (!createIfMissing || status === undefined) {
    return
  }
  sealTrailingStreamPart(message)
  message.parts.push({ kind: 'tool', seg: nextSeg(message.parts), ...patch, status })
}

/** 段 status（canonical）→ pendingCall.status（展示态）的口径映射。 */
function pendingStatusOf(status: ToolRunStatus): PendingToolCall['status'] {
  switch (status) {
    case 'running':
      return 'running'
    case 'succeeded':
      return 'succeeded'
    case 'rejected':
      return 'rejected'
    case 'blocked':
      return 'blocked'
    case 'expired':
      return 'expired'
    case 'cancelled':
      return 'cancelled'
    default:
      // pending / failed / unknown：仍在等动作的段只可能是 pending；后两者无挂起语义。
      // 批3③a X1：unknown 段连"等动作"语义都不允许携带（requiresAction 必须 false），
      // deriveProjections 在调用本函数之前已按不变式拦截违例段 —— 本 default 折 unknown
      // 仅为类型穷尽兜底，正常数据流不可达。
      return 'pending'
  }
}

/**
 * 批3③a X1 dev 断言：`unknown` 段与 `requiresAction === false` 互锁。
 * 违例（unknown + requiresAction=true，只能来自镜像迁移或未来写点的缺陷）在此留痕，
 * 但**不阻断**投影 —— 挂起卡被 deriveProjections 跳过，工具卡仍如实显示 unknown。
 *
 * 补 `import.meta.env.DEV` 门 —— 本断言是 dev 诊断口径，生产不留痕。
 * vitest 环境 DEV=true ⇒ ③a 既有测试锁行为不变（守卫 + 测试锁双保护不因此削弱）。
 */
function assertUnknownTerminalInvariant(part: ToolPart): void {
  if (!import.meta.env.DEV) {
    return
  }
  console.error(
    'unknown tool part must not have requiresAction=true; suspended projection skipped this part',
    { toolCallId: part.toolCallId }
  )
}

/**
 * 工具段 → 挂起投影（复刻原 `toPendingCall` 的形状：args 已解析、rawArgs 原样、
 * 倒计时元数据随段持久化）。`kind` 由段 kind2 派生；非 FRONTEND 一律按 CONFIRM 卡展示
 * （段 kind2 是后端三值原文，而落段白名单早已收窄到 CONFIRM/FRONTEND —— 刷新恢复只为
 * `kind ∈ {CONFIRM, FRONTEND}` 且 `req !== false`（缺键 = 孤儿轮可建）的条目建段，
 * `suspended` 帧路径同样按 `kind === 'CONFIRM' || kind === 'FRONTEND'` 择条，
 * 故 BACKEND 条目不会走到这里）。
 */
function toPendingCallProjection(part: ToolPart): PendingToolCall {
  return {
    toolCallId: part.toolCallId,
    name: part.name,
    kind: part.kind2 === 'FRONTEND' ? 'FRONTEND' : 'CONFIRM',
    args: parseToolArgs(part.args),
    rawArgs: part.args,
    atMs: part.atMs,
    status: pendingStatusOf(part.status)
  }
}

/**
 * **唯一派生写口**：由 `parts` 重算四个旧投影字段（形状与翻转前逐字一致，存量读点零改动）。
 *
 * - `content` = 全部 text 段 join（现状是"整轮文本按到达顺序拼接"，段只切显示不丢字符 ⇒ 等价）；
 * - `reasoning` = 全部 reasoning 段 join；
 * - `toolRuns` = 全部工具段逐字段映射（`kind` ← 段 `kind2`）；
 * - `pendingCall` = 该消息**最后一个** `requiresAction === true` 的工具段（等人工/前端动作的
 *   那一个）按上面口径映射；没有则 `null`。
 *
 * 调用时机（§6.1 性能注）：工具类帧 / message_start / message_end / done / error 之后全量重算；
 * delta / reasoning 高频路径**不调**本函数（store 侧增量维护 content/reasoning）。
 */
export function deriveProjections(message: ChatMessage): void {
  const texts: string[] = []
  const reasonings: string[] = []
  const runs: ToolRun[] = []
  let pending: PendingToolCall | null = null
  for (const part of message.parts) {
    if (part.kind === 'event') {
      // 事件节点不参与正文/工具投影
      continue
    }
    if (part.kind === 'text') {
      texts.push(part.text)
      continue
    }
    if (part.kind === 'reasoning') {
      reasonings.push(part.text)
      continue
    }
    runs.push({
      toolCallId: part.toolCallId,
      name: part.name,
      kind: part.kind2,
      status: part.status,
      args: part.args,
      result: part.result,
      reason: part.reason,
      messageId: part.messageId
    })
    if (part.requiresAction) {
      // 批3③a X1 不变式：unknown 段永不复活为挂起卡（unknown ⇒ requiresAction === false）。
      // 镜像/未来写点若产出 unknown+requiresAction:true 的违例段，这里显式跳过挂起投影并
      // 触发 dev 断言（不阻断投影 —— 工具卡仍如实显示 unknown）。
      if (part.status === 'unknown') {
        assertUnknownTerminalInvariant(part)
      } else {
        pending = toPendingCallProjection(part)
      }
    }
  }
  message.content = texts.join('')
  message.reasoning = reasonings.join('')
  message.toolRuns = runs
  message.pendingCall = pending
}

/** 一次已提交压缩事实在 parts 里的落点（B3）。 */
export interface CompactionEventPlacement {
  eventId: string
  anchorToolCallId?: string | null
  atMs?: number
}

/**
 * 从协议 eventId `<runId>:c<compSeq>` 严格解析数值序号。
 *
 * <p>只认结尾的 `:c` + 非负整数（不接受小数/负号/额外后缀）；无法解析返回 null，
 * 调用方走安全的字符串兜底，不臆造序号。
 */
export function compactionEventSeq(eventId: string | null | undefined): number | null {
  if (!eventId) {
    return null
  }
  const match = /:c(\d+)$/.exec(eventId)
  if (!match) {
    return null
  }
  const seq = Number(match[1])
  return Number.isSafeInteger(seq) ? seq : null
}

/**
 * 压缩事件的稳定排序：先 `atMs`，同毫秒按 eventId 的**数值序号**（c2 < c10）。
 *
 * <p>两处消费者（实时插入 / history 恢复）共用这一份，避免 c10 被字符串序排到 c2 前。
 * 任一侧序号不可解析时保持既有字符串序兜底（确定性、不丢事件）。
 */
export function compareCompactionEvents(
  left: { eventId: string; atMs?: number | null },
  right: { eventId: string; atMs?: number | null }
): number {
  const byAt = (left.atMs ?? 0) - (right.atMs ?? 0)
  if (byAt !== 0) {
    return byAt
  }
  const leftSeq = compactionEventSeq(left.eventId)
  const rightSeq = compactionEventSeq(right.eventId)
  if (leftSeq !== null && rightSeq !== null && leftSeq !== rightSeq) {
    return leftSeq - rightSeq
  }
  return left.eventId.localeCompare(right.eventId)
}

/**
 * 把已提交压缩事实插入消息 parts。
 *
 * <p>规则：
 * <ul>
 * <li>按 `eventId` 幂等：已存在同 id 事件段 ⇒ 返回 false（实时/重挂/镜像/历史都不重复）；</li>
 * <li>有锚点 ⇒ 插到该工具段之后；找不到锚点／无锚点 ⇒ 插到本消息 parts 开头；</li>
 * <li>同一落点已有多条事件时按 `atMs` + eventId 数值序号排序插入（不依赖到达顺序；
 *     乱序重放也不会让 c10 排到 c2 前）；</li>
 * <li>插入后重排 `seg`（渲染 key 稳定）；不调用投影（事件不参与正文/工具派生）。</li>
 * </ul>
 */
export function isCompactionEventInserted(message: ChatMessage, event: CompactionEventPlacement): boolean {
  if (message.parts.some((part) => part.kind === 'event' && part.eventId === event.eventId)) {
    return false
  }
  const anchorIndex = event.anchorToolCallId
    ? message.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === event.anchorToolCallId)
    : -1
  let index = anchorIndex >= 0 ? anchorIndex + 1 : 0
  // 同一位置已有事件段：按 atMs + eventId 数值序号插到首个更大的事件之前
  // （c2 < c10；乱序重放也稳定，不会因字符串序把 c10 排到 c2 前）
  while (index < message.parts.length && message.parts[index]?.kind === 'event') {
    const existing = message.parts[index] as CompactionEventPart
    if (compareCompactionEvents(existing, event) > 0) {
      break
    }
    index += 1
  }
  const part: CompactionEventPart = {
    kind: 'event',
    eventType: 'compaction',
    eventId: event.eventId,
    atMs: event.atMs,
    seg: index
  }
  message.parts.splice(index, 0, part)
  message.parts.forEach((item, seg) => {
    item.seg = seg
  })
  return true
}

/**
 * `frontend_tool_result` 帧的 `status` → 段终态。
 *
 * 后端 `SseChatEmitter#frontendToolResult` 把 `pending.getStatus()` 原样入帧，故取值域 =
 * `PendingToolCall` 的状态常量。该帧型的发口与实发值：
 * - `FRONTEND_RESULT`（`ConfirmGate#submitFrontendResult`，ok=true，成功）；
 * - `FRONTEND_CANCELLED`（`ConfirmGate#dismiss`，用户放弃表单）/ `CANCELLED`
 *   （`ConfirmGate#cancel`，整轮取消）；
 * - `TIMEOUT`（`ConfirmGate#expire`，前端回执超时）；
 * - `REJECTED_ARGUMENTS`（`SpToolCallingManager#rejectFrontendArguments`，入参被闸门拒）。
 *
 * `REJECTED` / `BLOCKED` 该帧型不发（分别走 confirm_decision/tool_result、tool_result），
 * 此处一并同形映射：既与 store 侧 `frameStatusToPendingStatus`（stores/ai.ts）的穷举口径对齐，
 * 也覆盖 `ConfirmGate#cancel` "发帧不受 PENDING 守卫"的竞态（条目已被他端落定时会带出已决状态）。
 *
 * 返回 null = 帧未给可翻译终态（status 缺失/未知），由调用方按真实失败（failed）兜底。
 *
 * 导出仅为批3③b D9 防漂移一致性锁（表驱动单测直译两表，见 frontend-tool-result-terminal.spec.ts）；
 * 生产调用点仍只有 applyFrameToParts 一处。
 *
 * 防漂移注记（**三对**）：
 * ① 本表 vs `frameStatusToPendingStatus`（stores/ai.ts）——实发交集
 *   FRONTEND_RESULT/FRONTEND_CANCELLED/CANCELLED/TIMEOUT/REJECTED_ARGUMENTS/REJECTED/BLOCKED
 *   两表同映射；旧 `SUCCEEDED` 已零生产者并删除；
 * ② 段侧终态枚举 `localTerminal`（本文件 `frontend_tool_result` case 内）vs store 侧 `isFrameDecidedPendingStatus`
 *   （ai.ts）——同 8 态（succeeded/rejected/blocked/expired/cancelled/unknown/failed/skipped）、
 *   **无共享常量**（parts.ts 不依赖 store 的纯函数层约束），漂移由 D9 表驱动一致性锁兜底。
 * ③ 本表 + `historyToolCallStatus`（下方，history 载荷面单表）——分叉逐条见
 *   `historyToolCallStatus` 头注（EXECUTED / APPROVED→running·PENDING→pending / DONE 三条），
 *   有意分叉、禁对齐；两表实发交集（FRONTEND_RESULT/FRONTEND_CANCELLED/CANCELLED/TIMEOUT/
 *   REJECTED_ARGUMENTS/REJECTED/BLOCKED）同映射，漂移由 D9 表驱动一致性锁兜底。
 */
export function frontendResultStatus(status: unknown): ToolRunStatus | null {
  switch (status) {
    case 'FRONTEND_RESULT':
      return 'succeeded'
    case 'FRONTEND_CANCELLED':
    case 'CANCELLED':
      return 'cancelled'
    case 'TIMEOUT':
      return 'expired'
    case 'REJECTED_ARGUMENTS':
    case 'REJECTED':
      return 'rejected'
    case 'BLOCKED':
      return 'blocked'
    default:
      return null
  }
}

/**
 * 后端不向用户发帧的<b>系统拒绝</b>码（与后端 {@code ErrorCodes} 同值）。
 *
 * <p>共同点：被判的是模型输入或调用顺序，不是用户的动作 —— 零副作用、有明确纠正出口，
 * 后端只把结论回执模型，不对用户发任何卡片帧。
 * <p>{@code generative_form}：{@code FORM_SLOTS_ALREADY_KNOWN}（没有信息缺口）与
 * {@code FORM_SCHEMA_REJECTED}（schema 未过白名单）。
 */
export const FORM_SLOTS_ALREADY_KNOWN = 'FORM_SLOTS_ALREADY_KNOWN'

const FORM_SCHEMA_REJECTED = 'FORM_SCHEMA_REJECTED'

const SYSTEM_REJECT_GENERATIVE_FORM_CODES = new Set([FORM_SLOTS_ALREADY_KNOWN, FORM_SCHEMA_REJECTED])

/**
 * 该 toolCall 是否是后端未发用户帧的<b>系统拒绝幻影卡</b>。
 *
 * <p>后端对系统拒绝静默了全部用户可见的工具帧（{@code tool_start} /
 * {@code frontend_tool_request} / {@code frontend_tool_result} 都不发），但条目、日志与模型回执
 * 照旧保留 —— 于是历史载荷里仍有这条调用。前端若照常建段，就会出现"实时流里没有、刷新后多出一张"
 * 的幻影卡。历史加载与 AiPanel 的实时/镜像展示共用本判据，保持两种来源一致。
 *
 * <p>判据只认生成式表单的两个系统拒绝码（{@code FORM_SLOTS_ALREADY_KNOWN} /
 * {@code FORM_SCHEMA_REJECTED}）；跨任务 mismatch 是已结算的真实只读卡，不再隐藏。
 * 不检查 {@code result} 文本；其它拒绝、取消和真实失败仍要让用户看到，别的工具即便带同名表单码也不隐藏。
 */
export function isSystemRejectPhantom(name: unknown, code?: string | null): boolean {
  if (typeof code !== 'string') {
    return false
  }
  return name === GENERATIVE_FORM_TOOL && SYSTEM_REJECT_GENERATIVE_FORM_CODES.has(code)
}

/**
 * history 载荷状态码 → 段状态，单表单一事实源：唯一消费方 = `loadHistory` 历史整替。
 * 载荷码 = 后端 `PendingToolCall` 10 码（T2 升格判据落地后 APPROVED∧已执行 已归 EXECUTED）+
 * 快照态兜底（CANCELLED/DONE；FAILED 不参与段态推导 ⇒ null，与 A-1-4 判据序同源）。
 * 与 `frontendResultStatus` 的有意分叉（D9 注记第③对逐条点名，禁擅自"对齐"）：
 * ① `EXECUTED → succeeded`（本表独有：T2 升格判据的目标码；帧/响应面无此码）；
 * ② `APPROVED → running` / `PENDING → pending`：批准是用户决定，不是待操作，也不是执行成功；
 *    与 confirm_decision 的实时形状一致，执行终态仍由 outcome / 后续结果恢复；
 *    `frontendResultStatus` 对这两码返回 null —— 响应面它们瞬态不存在，历史面是合法兜底态；
 * ③ `DONE → succeeded`（快照态兜底落点；帧/响应面无此码）；
 * 旧 `SUCCEEDED` / `SHEET_DISABLED` 已零生产者并删除映射，不保留旧协议兼容。
 * `FRONTEND_RESULT → succeeded` 为**定稿修正**（已回灌结果即成功终码，非瞬态）——
 * 与 `frontendResultStatus` 同映射，非分叉。
 * 契约增量：`SKIPPED → skipped`（上游失败导致未执行；历史载荷通道的 status 实发值）。
 * 契约增量：`PRECHECK_FAILED → failed`（F5 预检未通过就地结算的终态；后端该条目
 * outcome=failed，缺 outcome 时若无本映射会落 `null` ⇒ 历史构造占位 `unknown`
 * （不伪造成功，见 {@link outcomeStatus} 与 store 的历史段构造））。
 */
export function historyToolCallStatus(status: unknown): ToolRunStatus | null {
  switch (status) {
    case 'EXECUTED':
    case 'FRONTEND_RESULT':
    case 'DONE':
      return 'succeeded'
    case 'REJECTED':
    case 'REJECTED_ARGUMENTS':
      return 'rejected'
    case 'TIMEOUT':
      return 'expired'
    case 'CANCELLED':
    case 'FRONTEND_CANCELLED':
      return 'cancelled'
    case 'BLOCKED':
      return 'blocked'
    case 'SKIPPED':
      return 'skipped'
    case 'PRECHECK_FAILED':
      return 'failed'
    case 'APPROVED':
      return 'running'
    case 'PENDING':
      return 'pending'
    default:
      return null
  }
}

/**
 * 统一结果信封单表：`outcome` 八态 → 段状态。唯一消费方 =
 * `applyFrameToParts` 的 `tool_result` / `frontend_tool_result` 与 `loadHistory`
 * 的历史段构造（有 outcome 则用；无则 status 词表；两者都缺落 `unknown`）。
 *
 * 口径：
 * - `ok → succeeded`；`failed → failed`；`rejected → rejected`；`blocked → blocked`；
 * - `timeout → expired`（沿用既有超时口径，与 `TIMEOUT`/`FRONTEND_CANCELLED` 词表同族）；
 * - `cancelled → cancelled`（沿用既有取消口径）；
 * - `unknown → unknown`（结局未知是一等状态，不得伪造成成功或确定失败）；
 * - `skipped → skipped`（上游确定性失败导致本工具未执行；一等状态，不得折成 failed）；
 * - 缺失 / 域外值 ⇒ null，调用方按当前协议兜底（不再读旧 `ok` 三元）。
 *
 * 返回 null 不等于失败 —— 只表示"本字段未给出可翻译结局"。
 */
export function outcomeStatus(outcome: unknown): ToolRunStatus | null {
  switch (outcome) {
    case 'ok':
      return 'succeeded'
    case 'failed':
      return 'failed'
    case 'unknown':
    case 'UNKNOWN':
      return 'unknown'
    case 'rejected':
      return 'rejected'
    case 'blocked':
      return 'blocked'
    case 'timeout':
      return 'expired'
    case 'cancelled':
      return 'cancelled'
    case 'skipped':
      return 'skipped'
    default:
      return null
  }
}

/**
 * `confirm_decision` 帧的门结局：**帧 status/decision 是唯一来源**。
 *
 * 后端实发（`SseChatEmitter#confirmDecision`）：`decision` ∈ {approve, reject, cancel}
 * （ConfirmGate 的三处发口），`status` ∈ {APPROVED, REJECTED, CANCELLED}。
 *
 * 返回 null = 帧未给可翻译结局，调用方不动段。
 * `cancelled` 批G · S13 起落 **decision='cancel'**：用户停止是一次决策（门卡第五态「已取消」），
 * 不写决策元数据就会被 `readOnlyStateOf` 的 status 兜底读成「已超时」。
 */
type ConfirmOutcome =
  | { state: 'approved' }
  | { state: 'rejected' }
  | { state: 'cancelled' }

function confirmDecisionOutcome(frame: { decision?: unknown; status?: unknown }): ConfirmOutcome | null {
  const status = typeof frame.status === 'string' ? frame.status.toUpperCase() : ''
  const decision = typeof frame.decision === 'string' ? frame.decision.toLowerCase() : ''
  // **具体终态 status 先于 decision 词表**。后端 cancel 对非 PENDING 条目
  // 仍发 decision='cancel' + 真实 status（APPROVED/EXECUTED/REJECTED/…）的帧 —— 若让 decision
  // 先行，会把「已批准（后执行失败）」「已拒绝」等真实结局误读成「已取消 → 卡面已超时」。
  if (status === 'APPROVED' || status === 'EXECUTED') {
    return { state: 'approved' }
  }
  if (status === 'REJECTED' || status === 'REJECTED_ARGUMENTS') {
    return { state: 'rejected' }
  }
  if (status === 'CANCELLED') {
    return { state: 'cancelled' }
  }
  // status 不具终态（PENDING/缺失）时才走 decision 词表。
  if (decision === 'cancel') {
    return { state: 'cancelled' }
  }
  if (decision === 'reject') {
    return { state: 'rejected' }
  }
  if (decision === 'approve') {
    return { state: 'approved' }
  }
  return null
}

/**
 * 2A②：GF 结局帧的 `result` 就是用户提交值原文（ConfirmGate#submitFrontendResult 落 resultText
 * → SseChatEmitter#frontendToolResult 原样入帧）；start_export 的宿主筛选卡与 start_precheck 的
 * 导入准备卡由历史状态携带同一形状。
 *
 * <p>只收合法 JSON **对象**；坏 JSON / 数组 / null / 标量一律不伪造（回执卡从 status 派生，值缺失保持空）。
 * `start_precheck` 另经 `parseImportPrepareSubmission` 严格形状校验：缺字段、坏数组、禁止字段或
 * 错误类型均不恢复（不写 `submittedValues`）。
 */
export function submittedValuesFromResult(name: string, result: string | null | undefined): Record<string, unknown> | null {
  if ((name !== GENERATIVE_FORM_TOOL && name !== 'start_export' && name !== 'start_precheck'
          && name !== 'start_review')
      || typeof result !== 'string' || result === '') {
    return null
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(result)
  } catch (error) {
      logCaughtError(error, 'utils/parts.ts:771')
    return null
  }
  if (!isObjectLike(parsed) || Array.isArray(parsed)) {
    return null
  }
  if (name === 'start_precheck') {
    const submission = parseImportPrepareSubmission(parsed)
    return submission === null ? null : submission as unknown as Record<string, unknown>
  }
  if (name === 'start_review') {
    const reviewResult = parseReviewAssignmentResult(parsed)
    return reviewResult === null ? null : reviewResult as unknown as Record<string, unknown>
  }
  return parsed as Record<string, unknown>
}

export interface SubmittedValuesWriteOptions {
  /**
   * `false`（帧路径）⇒ first-wins：已有 `submittedValues` 的段不覆盖；
   * `true`（POST 成功路径）⇒ 本次提交值为准。
   */
  overwrite: boolean
  /** 同一批写入共用的决策时刻（缺省 `Date.now()`），保证多段 `decidedAt` 一致。 */
  decidedAt?: number
}

/**
 * 2A② **单一提交值写口**（帧路径与 POST 路径共用，避免两套 first-wins 漂移）：
 * 把值写到该消息内**所有**匹配 `toolCallId` 的段（同消息重复段也不漏），不碰其他工具；
 * `overwrite=false` 时已有值的段保持原值。返回是否有段被改写（调用方据此派生投影）。
 */
export function canWriteSubmittedValuesToMessage(
  message: ChatMessage,
  toolCallId: string,
  values: Record<string, unknown>,
  options: SubmittedValuesWriteOptions
): boolean {
  let touched = false
  const decidedAt = options.decidedAt ?? Date.now()
  for (let index = 0; index < message.parts.length; index += 1) {
    const part = message.parts[index]
    if (!part || part.kind !== 'tool' || part.toolCallId !== toolCallId) {
      continue
    }
    if (!options.overwrite && part.submittedValues !== undefined) {
      continue
    }
    message.parts.splice(index, 1, {
      ...part,
      submittedValues: values,
      // GF 提交同样记 `decidedAt`（**数据层记录，卡面不渲染** ——
      // r10 起卡头只留状态徽标 + 摘要 + chevron，时间不上卡面）。
      ...(part.decidedAt === undefined ? { decidedAt } : {}),
      requiresAction: false
    })
    touched = true
  }
  return touched
}

/**
 * 帧 → 段序列的写入（只写 `message.parts` 与消息身份/流式标志，**不碰旧投影**）。
 *
 * 覆盖帧集：delta（`kind` 缺省 = 正文 / `'reasoning'` = 思考段）/
 * message_start / message_end / tool_start / tool_result /
 * confirm_request / confirm_decision / frontend_tool_request / frontend_tool_result / suspended。
 * 其它帧（start / heartbeat / retry / done / error）的语义留在 store 的 case 分支
 * （它们还带轮次级副作用），此处一律 no-op。
 *
 * 裁决口径逐条照抄翻转前的 case 分支：
 * - `tool_result`：BLOCKED（防线③未执行）> 已被拒（REJECTED）> **outcome 八态**；
 *   阻断文案按 `code` 选择（`TOOL_ALREADY_CLAIMED`
 *   与披露范围拦截不是同一件事）；SKIPPED 单独早分支（只落「输出」、不写 reason，见 case 内注）；
 * - `frontend_tool_result`：本地已终态（failed/rejected/blocked/succeeded/expired/cancelled/unknown/skipped）first-wins，
 *   否则 **outcome 八态** > 帧 `status`（后端 PendingToolCall 大写实发值）> failed；
 * - `confirm_decision`：**帧 status/decision 优先**（REJECTED → rejected、CANCELLED → cancelled、
 *   APPROVED/EXECUTED → running + decision='approved'）；二者皆缺则不动段，
 *   超时帧对已落定段 first-wins。
 */
export function applyFrameToParts(message: ChatMessage, frame: SseFrame): void {
  switch (frame.type) {
    case 'message_start': {
      message.messageId = frame.messageId
      message.streaming = true
      // 实时路时间戳 = 帧的服务端构造时刻（atMs 与 messageId 同帧单点取值）
      if (message.timestamp === undefined && frame.atMs !== undefined) {
        message.timestamp = frame.atMs
      }
      // 思考段边界帧就是**段的起点**（首个思考 delta 之前可能有一段静默，起点不能
      // 从 delta 才起算）。只认服务端 atMs；帧没有本键则不造起点。
      if (frame.kind === 'reasoning') {
        openStreamPart(message, 'reasoning', frame.atMs)
      }
      break
    }
    case 'message_end': {
      // 段边界：只封口末尾流式段 + 记身份，不改段结构（R2-2）
      message.messageId = frame.messageId
      sealTrailingStreamPart(message)
      // 思考段封口帧的 atMs 是 `endedAt` 的权威来源（秒表就此停住）。
      // 上面的 sealStreamPart 已用 lastFrameAt 兜底过一次 —— 本帧带 atMs 时以帧为准覆盖
      // （帧才是"段到此结束"的服务端钟；否则封口时长会停在上一个 delta 的时刻）。
      if (frame.kind === 'reasoning') {
        const part = lastReasoningPart(message)
        if (part) {
          noteReasoningFrame(part, frame.atMs)
          const endedAt = toSafeEpochMs(frame.atMs)
          if (endedAt !== null) {
            part.endedAt = endedAt
          } else if (part.endedAt === undefined && part.lastFrameAt !== undefined) {
            part.endedAt = part.lastFrameAt
          }
        }
      }
      break
    }
    case 'delta': {
      // `kind==='reasoning'` = 思考段增量（缺省 = 正文，旧帧行为一字不动）。
      // 段的开合仍由边界帧/上一个段的状态机决定：`openStreamPart` 会在切换类型时封口末尾段
      //（封口时刻取当前帧 atMs —— 那正是段边界发生时的服务端钟）。
      const part = openStreamPart(message, frame.kind === 'reasoning' ? 'reasoning' : 'text', frame.atMs)
      part.text += frame.text
      part.streaming = true
      // delta 的 text 也可能被单帧字节预算截断（FrameSizeLimiter fields=text）。
      // 旧帧缺省 ⇒ 不新增键；新帧把码/数字透传到段上，由 AiPanel 给角标提示。
      if (frame.truncated !== undefined) {
        part.truncated = frame.truncated
      }
      if (frame.noticeCode !== undefined) {
        part.noticeCode = frame.noticeCode
      }
      if (frame.originalChars !== undefined) {
        part.originalChars = frame.originalChars
      }
      if (frame.returnedChars !== undefined) {
        part.returnedChars = frame.returnedChars
      }
      if (frame.strategy !== undefined) {
        part.strategy = frame.strategy
      }
      if (frame.kind !== 'reasoning') {
        message.streaming = true
      }
      break
    }
    case 'tool_start': {
      // 帧序防御：park 开启时后端把「本批请求帧」提前公布，`tool_start` 可能
      // 晚于 `frontend_tool_request` 到达。已建立的等动作卡（pending + requiresAction）不得被
      // 复位成只读 running —— 一旦 requiresAction 归零，deriveProjections 不再产出 pendingCall，
      // 生成式表单的提交入口（gf-submit）就永远消失。契约顺序（tool_start → request）不变；
      // 这里只保证"顺序反过来时也不丢用户的提交路径"。
      const pending = findToolPart(message, frame.toolCallId)
      if (pending && pending.requiresAction) {
        break
      }
      upsertToolPart(message, {
        toolCallId: frame.toolCallId,
        name: frame.name,
        kind2: frame.kind,
        status: 'running',
        args: frame.args,
        requiresAction: false
      })
      break
    }
    case 'tool_result': {
      // 契约增量（SKIPPED 一等状态）：上游确定性失败导致本工具**未执行** —— 帧以
      // outcome='skipped'（或 status='SKIPPED'）声明时直接落 skipped。本支先于下方既有判据序，
      // 不改变其口径。真实后端序列：批次停走时该调用从未执行、**不发 tool_start**，只能凭
      // tool_result 建段。
      //
      // skipped 卡面**只走「输出」** —— 人读文案统一落 `result`，**不写 reason**。
      // 后端把同一句措辞同时放进帧 result 与台账 reason，两键齐落会让「输出」块与红色「原因」行
      // 同屏重复同一句话。reason 缺失 ⇒ AiPanel 原因行（`!isBlankText(part.reason)`）自然不渲染，
      // 卡面视觉结构/样式/emoji 零改动。
      if (frame.outcome === 'skipped' || frame.status === 'SKIPPED') {
        upsertToolPart(message, {
          toolCallId: frame.toolCallId,
          name: frame.name,
          kind2: frame.kind,
          status: 'skipped',
          messageId: frame.messageId,
          // 信封文案（后端 skippedMessage 同文放帧 result）；result 是唯一来源。
          result: frame.result ?? null,
          ...(frame.userTextCode !== undefined ? { userTextCode: frame.userTextCode } : {}),
          ...(frame.userTextArgs !== undefined ? { userTextArgs: frame.userTextArgs } : {}),
          ...(frame.target != null ? { target: frame.target } : {}),
          truncated: frame.truncated ?? false,
          ...(frame.noticeCode !== undefined ? { noticeCode: frame.noticeCode } : {}),
          ...(frame.originalChars !== undefined ? { originalChars: frame.originalChars } : {}),
          ...(frame.returnedChars !== undefined ? { returnedChars: frame.returnedChars } : {}),
          ...(frame.strategy !== undefined ? { strategy: frame.strategy } : {}),
          ...(frame.outcome !== undefined ? { outcome: frame.outcome } : {}),
          ...(frame.preflight ? { preflight: frame.preflight } : {}),
          requiresAction: false
        })
        break
      }
      // 补丁③：被人工拒绝（REJECTED）保持「已拒绝」，不被紧随其后的 tool_result(ok=false)
      // 覆盖成「执行失败」；防线③拦截（BLOCKED）同为"未执行"，展示口径与拒绝同类
      const existing = findToolPart(message, frame.toolCallId)
      const rejected = existing?.status === 'rejected'
      // outcome='blocked' 与 status='BLOCKED' 同义（防线③未执行），一并落阻断口径
      const blocked = frame.status === 'BLOCKED' || frame.outcome === 'blocked' || existing?.status === 'blocked'
      // **outcome 是当前协议的唯一结局来源**（旧 ok 三元回退已退场）。
      // 业务失败被异常处理器吞成文本时 ok 仍为 true，只有 outcome='failed' 能纠正卡头谎报。
      // BLOCKED 仍为最高优先级（status/段侧/outcome 三来源同义），已拒绝次之（补丁③口径）。
      const fromOutcome = outcomeStatus(frame.outcome)
      const status: ToolRunStatus = blocked
        ? 'blocked'
        : rejected ? 'rejected' : (fromOutcome ?? 'failed')
      // 阻断文案按 `code` 区分 —— 互斥抢占（TOOL_ALREADY_CLAIMED）不是"未披露"。
      // 资源锁冲突（RESOURCE_LOCKED）与目标资源不成立（TARGET_INVALID）——
      // 两者都是"本次未执行"，但原因完全不同（一个等对方收尾、一个参数就是错的）。
      // 错入口（TOOL_KIND_MISMATCH）不是"越出披露范围"，而是走错通道 ——
      // 后端桩不执行前端工具，正确出口是当前页面。文案走 locale（与用户摘要同义）。
      const reason = blocked
        ? (frame.code === 'TOOL_ALREADY_CLAIMED'
            ? '该操作已由另一实例执行，本次未重复执行'
            : frame.code === 'RESOURCE_LOCKED'
              ? '该任务已有作业在执行，本次未执行'
              : frame.code === 'TARGET_INVALID'
                ? '目标资源不存在或不在当前任务内，本次未执行'
                : frame.code === 'TOOL_KIND_MISMATCH'
                  ? translate('ai.panel.toolKindMismatch')
                  : '该工具不在当前工作区上下文的披露范围内，未执行')
        : rejected ? (existing?.reason ?? '用户拒绝执行') : null
      const reviewResult = frame.name === 'start_review' && status === 'succeeded' && !blocked && !rejected
        ? submittedValuesFromResult('start_review', frame.result)
        : null
      upsertToolPart(message, {
        toolCallId: frame.toolCallId,
        name: frame.name,
        kind2: frame.kind,
        status,
        messageId: frame.messageId,
        result: frame.result ?? null,
        ...(frame.userTextCode !== undefined ? { userTextCode: frame.userTextCode } : {}),
        ...(frame.userTextArgs !== undefined ? { userTextArgs: frame.userTextArgs } : {}),
        // 结构化目标随段落库：`userTextArgs` 缺省时卡面用它取 taskId 一类插值（不落段就是死分支）
        ...(frame.target != null ? { target: frame.target } : {}),
        // 消费帧侧截断标记（noticeCode + 结构化数字），
        // 随段持久化供卡面「已截断」角标渲染。
        truncated: frame.truncated ?? false,
        ...(frame.noticeCode !== undefined ? { noticeCode: frame.noticeCode } : {}),
        ...(frame.originalChars !== undefined ? { originalChars: frame.originalChars } : {}),
        ...(frame.returnedChars !== undefined ? { returnedChars: frame.returnedChars } : {}),
        ...(frame.strategy !== undefined ? { strategy: frame.strategy } : {}),
        // 结局随段落库（当前帧恒带 outcome）
        ...(frame.outcome !== undefined ? { outcome: frame.outcome } : {}),
        // H1 预检展示摘要（additive 可选键）：刷新恢复的全量帧重放对"已决"确认工具会跳过
        // suspended/confirm_request，结局帧是唯一还会被应用的帧 —— 卡头业务标题与必要后果说明
        // 靠它重建（后端只发白名单 target/impact/configSummary/conditionSummary/publishMode）。
        ...(frame.preflight ? { preflight: frame.preflight } : {}),
        reason,
        requiresAction: false
      })
      if (reviewResult) {
        canWriteSubmittedValuesToMessage(message, frame.toolCallId, reviewResult, { overwrite: false })
      }
      break
    }
    case 'confirm_request':
      upsertToolPart(message, {
        toolCallId: frame.toolCallId,
        name: frame.name,
        kind2: 'CONFIRM',
        status: 'pending',
        args: frame.args,
        atMs: toSafeEpochMs(frame.atMs) ?? undefined,
        // H1 预检摘要（可选增量）：仅帧带该字段时落段 —— 旧帧不产生 undefined 键，
        // 已落段的预检摘要也不会被后续无该字段的帧抹掉。
        ...(frame.preflight ? { preflight: frame.preflight } : {}),
        // 待确认 = 等人工动作（该段此刻正在等用户）
        requiresAction: true
      })
      break
    case 'confirm_decision': {
      // 结局以帧 status/decision 为准（REJECTED→rejected / CANCELLED→cancelled /
      // APPROVED→running）。二者皆缺 ⇒ 无可翻译结局，不动段。
      const resolved = confirmDecisionOutcome(frame)
      if (resolved === null) {
        break
      }
      if (resolved.state === 'rejected') {
        upsertToolPart(message, {
          toolCallId: frame.toolCallId,
          name: frame.name,
          kind2: 'CONFIRM',
          status: 'rejected',
          decision: 'rejected',
          reason: frame.reason ?? '用户拒绝',
          requiresAction: false
        })
      } else if (resolved.state === 'cancelled') {
        // 批G · S13：取消 = 用户决策（decision='cancel'）⇒ 门卡第五态「✗ 已取消」，
        // 不再被 status 兜底读成「! 已超时」（段态仍是 cancelled，只读态由 decision 派生）。
        upsertToolPart(message, {
          toolCallId: frame.toolCallId,
          name: frame.name,
          kind2: 'CONFIRM',
          status: 'cancelled',
          decision: 'cancel',
          requiresAction: false
        })
      } else {
        // 放行后工具立刻进入执行（工具卡转"调用中"，结果帧随后落定）。决策元数据一并落段，
        // 供 readOnlyStateOf 的「已批准 · 执行失败」分支读。
        upsertToolPart(message, {
          toolCallId: frame.toolCallId,
          name: frame.name,
          kind2: 'CONFIRM',
          status: 'running',
          decision: 'approved',
          requiresAction: false
        })
      }
      break
    }
    case 'frontend_tool_request':
      upsertToolPart(message, {
        toolCallId: frame.toolCallId,
        name: frame.name,
        kind2: 'FRONTEND',
        status: 'pending',
        args: frame.args,
        timeoutSeconds: frame.timeoutSeconds,
        expiresAt: frame.expiresAt,
        atMs: toSafeEpochMs(frame.atMs) ?? undefined,
        // 待前端执行（含等用户填写的生成式表单）= 等前端动作
        requiresAction: true
      })
      break
    case 'frontend_tool_result': {
      // 帧的 `status` 是后端对该次调用的**终态裁决**（实发值见 frontendResultStatus
      // 的注释）。旧 `ok` 布尔只表示"回灌已收到"，前端不消费；把它当成功/失败判据会让
      // 取消/超时/入参被拒四类终态全落成"执行失败"。
      // 本地已终态的段（含乐观 cancelled 与批3③a 的 unknown）first-wins：不得被回执帧改写成
      // 另一种终态，也不得把前端自己判定的失败/结局未知改写成成功。
      // 批3③a D5(甲)：'unknown' 纳入 localTerminal —— 回灌 payload 不带 status/ok
      // （types/ai.ts FrontendToolResultRequest），后端回帧恒为 FRONTEND_RESULT，若 unknown
      // 不在此集合，回执帧会把它翻成 succeeded（T1 生死线用例锁定）。
      // 契约增量：'skipped' 同为终态（一等状态），first-wins 不得被后续回执改写。
      const existing = findToolPart(message, frame.toolCallId)
      const localTerminal = existing?.status === 'failed' || existing?.status === 'rejected'
        || existing?.status === 'blocked' || existing?.status === 'succeeded'
        || existing?.status === 'expired' || existing?.status === 'cancelled'
        || existing?.status === 'unknown' || existing?.status === 'skipped'
      // 回执帧补齐 outcome 四字段后，结局以 outcome 为准（复用单表）——
      // 后端回帧 status 仍是 FRONTEND_RESULT，若让旧表先行，失败结局会被盖成成功。
      // 契约增量：status='SKIPPED' 与 outcome='skipped' 同义；结局只认 outcome / status。
      const frameStatus: ToolRunStatus = frame.outcome === 'skipped' || frame.status === 'SKIPPED'
        ? 'skipped'
        : outcomeStatus(frame.outcome)
          ?? frontendResultStatus(frame.status)
          ?? 'failed'
      const status: ToolRunStatus = localTerminal
        ? (existing?.status ?? 'failed')
        : frameStatus
      // 2A②：结局帧先于 POST 应答到达时，只读卡已挂载且 submittedValues 尚未写回 —— 同帧把
      // result（提交值原文）落到段上，卡面无需等应答即可显示真值。已受理的 failed/blocked/unknown
      // 保留权威提交值；取消、拒绝、skipped 不写值；已有值 first-wins，落值走唯一写口。
      const retainsSubmittedValues = status !== 'cancelled' && status !== 'rejected'
        && status !== 'skipped' && frameStatus !== 'cancelled' && frameStatus !== 'rejected'
        && frameStatus !== 'skipped'
      const submittedValues = retainsSubmittedValues
        ? submittedValuesFromResult(frame.name, frame.result)
        : null
      upsertToolPart(message, {
        toolCallId: frame.toolCallId,
        name: frame.name,
        kind2: 'FRONTEND',
        status,
        messageId: frame.messageId,
        result: frame.result ?? null,
        ...(frame.userTextCode !== undefined ? { userTextCode: frame.userTextCode } : {}),
        ...(frame.userTextArgs !== undefined ? { userTextArgs: frame.userTextArgs } : {}),
        // 结构化目标随段落库：`userTextArgs` 缺省时卡面用它取 taskId 一类插值（不落段就是死分支）
        ...(frame.target != null ? { target: frame.target } : {}),
        // frontend_tool_result 帧同样会挂截断四件套（模型侧预裁 / 帧字节裁），
        // 必须随段透传；缺省帧不产生 undefined 键（旧帧零变化）。
        ...(frame.truncated !== undefined ? { truncated: frame.truncated } : {}),
        ...(frame.noticeCode !== undefined ? { noticeCode: frame.noticeCode } : {}),
        ...(frame.originalChars !== undefined ? { originalChars: frame.originalChars } : {}),
        ...(frame.returnedChars !== undefined ? { returnedChars: frame.returnedChars } : {}),
        ...(frame.strategy !== undefined ? { strategy: frame.strategy } : {}),
        // 契约增量：skipped 的卡面 reason 取信封 message（缺省回落结果文本；均无则不覆盖原值）
        ...(status === 'skipped' && (frame.message !== undefined || frame.result !== undefined)
          ? { reason: frame.message ?? frame.result ?? null }
          : {}),
        requiresAction: false
      })
      if (submittedValues) {
        canWriteSubmittedValuesToMessage(message, frame.toolCallId, submittedValues, { overwrite: false })
      }
      break
    }
    case 'suspended': {
      // 后端对**每一批工具调用**都会先发 suspended，其中只有 CONFIRM/FRONTEND 需要人工或浏览器
      // 介入。"只发 suspended"路径可达（SpToolCallingManager 取消竞态：
      // out.suspended 先发、checkCancelled 可让整轮在 toolStart 前终止）——段尚不存在时**建占位段**
      // （status='pending' + requiresAction=true），不再什么都不写；生命周期双兜底：
      // ① 轮终态 expireResidueToolParts（pending ⇒ expired）；② 快照恢复路非 PENDING 收敛。
      // 已决 toolCallId 的建段拦截在 store 侧 handleFrame 的 D8 守卫（建段前过闸，防跨消息双段）。
      // 契约增量：suspended 载荷的条目也可能声明 skipped（上游失败导致未执行）—— 逐条落终态段，
      // 不建待决占位；已有终态的段 first-wins（延迟帧不得改写已落定结局）。
      let waitingCreated = false
      for (const call of frame.toolCalls) {
        const skipped = call.outcome === 'skipped' || call.status === 'SKIPPED'
        if (skipped) {
          const existing = findToolPart(message, call.toolCallId)
          if (existing && existing.status !== 'pending' && existing.status !== 'running') {
            continue
          }
          upsertToolPart(message, {
            toolCallId: call.toolCallId,
            name: call.name,
            kind2: call.kind,
            status: 'skipped',
            // resultText 是信封人读文案（后端 skippedMessage）；reason 仅为错误码，作末位兜底。
            reason: call.resultText ?? call.reason ?? null,
            requiresAction: false
          })
          continue
        }
        const waiting = call.kind === 'CONFIRM' || call.kind === 'FRONTEND'
        if (!waiting || waitingCreated) {
          continue
        }
        upsertToolPart(message, {
          toolCallId: call.toolCallId,
          name: call.name,
          kind2: call.kind,
          status: 'pending',
          ...(typeof call.arguments === 'string' ? { args: call.arguments } : {}),
          // H1 预检摘要（可选增量）：同 confirm_request 口径 —— 帧带才落段，缺省不产生键。
          ...(call.preflight ? { preflight: call.preflight } : {}),
          requiresAction: true
        })
        waitingCreated = true
      }
      break
    }
    default:
      // 联合类型已穷尽；运行时多出的未知帧（后端加帧）在此静默忽略
      break
  }
}

/**
 * 复制文本 = 全部 text 段 `join('\n\n')`（段间空行，单一事实源）。
 *
 * 为什么独立纯函数：复制口径与 `deriveProjections` 的 content 契约（逐字一致，parts.ts:167
 * 红线）分家——content 按"到达顺序拼接无间隔"服务渲染/历史，复制按业界惯例段间空行。
 * **不碰** deriveProjections / 镜像 / delta 路径。
 */
export function deriveCopyText(message: ChatMessage): string {
  return message.parts
    .filter((part): part is TextPart => part.kind === 'text')
    .map((part) => part.text)
    .join('\n\n')
}

/**
 * 当前工具段之后的 AI 正文：按 toolCallId 定位工具，只收集其后的 TextPart（空行连接）。
 * 工具前正文不参与“AI 总结非空”判定；实时与 history 同 run 合并共用本 helper。
 */
export function followingAiSummaryText(message: ChatMessage, toolCallId: string): string {
  const toolIndex = message.parts.findIndex((part) => part.kind === 'tool' && part.toolCallId === toolCallId)
  if (toolIndex < 0) {
    return ''
  }
  return message.parts
    .slice(toolIndex + 1)
    .filter((part): part is TextPart => part.kind === 'text')
    .map((part) => part.text)
    .join('\n\n')
}

/** 启动工具是否处于成功（OK）终态；非 OK 不参与 finalFact.message 兜底。 */
export function isOkStartLaunchPart(part: ToolPart): boolean {
  return isStartLaunchTool(part.name)
    && part.status === 'succeeded'
    && (part.outcome === undefined || part.outcome === 'ok')
}

/** 启动工具的最终事实文案（现有 part.result 即 finalFact.message；非 OK/空白返回空串）。 */
export function startLaunchResultMessage(part: ToolPart): string {
  if (!isOkStartLaunchPart(part) || isBlankText(part.result)) {
    return ''
  }
  return part.result ?? ''
}

/**
 * 复制时启动工具的替换贡献：
 * - null ⇒ 非成功启动工具，沿用既有 toolSummary；
 * - 字符串（可空）⇒ 成功启动工具跳过 args 模板摘要；后续 AI 正文空白时只追加 finalFact.message 一次。
 */
export function startLaunchCopyContribution(message: ChatMessage, part: ToolPart): string | null {
  if (!isOkStartLaunchPart(part)) {
    return null
  }
  const fact = startLaunchResultMessage(part)
  if (fact === '' || !isBlankText(followingAiSummaryText(message, part.toolCallId))) {
    return ''
  }
  return fact
}

/** 该帧是否已应用过（消息级幂等记账，R2-1：只去重、不做连续性判定）。 */
export function isAlreadyApplied(message: ChatMessage, seq: string): boolean {
  return Array.isArray(message.appliedSeqs) && message.appliedSeqs.includes(seq)
}

/**
 * 幂等记账保留的最近帧序号个数（B2 有界）。
 *
 * <p>为什么定长：`appliedSeqs` 是一条消息的"已应用帧"台账，长轮会累积到成千上万条 ——
 * 每条一次 `includes` 线性查找，整体 O(n²)，且随镜像/内存一起膨胀。重投窗口远小于 64
 *（续收/重挂只回放最近一段），超窗丢最旧的风险可忽略。
 */
export const APPLIED_SEQ_WINDOW = 64

/** 记账一条已应用的帧序号（幂等；保留最近 {@link APPLIED_SEQ_WINDOW} 条，仍按成员去重）。 */
export function markApplied(message: ChatMessage, seq: string): void {
  if (!Array.isArray(message.appliedSeqs)) {
    message.appliedSeqs = []
  }
  const applied = message.appliedSeqs
  if (applied.includes(seq)) {
    return
  }
  applied.push(seq)
  if (applied.length > APPLIED_SEQ_WINDOW) {
    applied.splice(0, applied.length - APPLIED_SEQ_WINDOW)
  }
}
