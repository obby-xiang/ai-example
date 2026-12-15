/**
 * SSE 通道（规格 §2「SSE 进度通道」/ §3 帧契约）。
 *
 * 两条通道都必须带租户/用户身份头，因此都走裸 `fetch` + `ReadableStream` 自解 SSE 帧：
 * 1. `POST /api/ai/chat`：POST + text/event-stream 的一轮实时对话；
 * 2. `GET /api/ai/conversations/{conversationId}/stream?cursor=`：会话级事件流。
 *
 * 帧解析口径：后端用无名 SSE 事件，data 是 JSON 对象且带 `type` 字段
 * （SseChatEmitter#emit），两条通道共用同一个帧解析器。
 */

import { defaultTo, endsWith, isEmpty, isBoolean, isFunction, isNumber, isObjectLike, isString, join, replace, split, startsWith, toLower, trim } from 'lodash'
import {
  ApiError,
  FRONTEND_ERROR_CODES,
  conversationReplayStatusOf,
  isConversationFinalizingError,
  parseRetryAfterMs
} from './http'
import { acceptLanguage } from '@/locales'
import { translate } from '@/composables/useCopy'
import { identityHeaders } from '@/utils/ai-identity'
import { logCaughtError } from '@/utils/log-caught-error'
import {
  compareSeq,
  conversationSeqText,
  isTerminalFrame,
  toConversationDelta,
  toSseFrame
} from '@/types/sse'
import type { ConversationDelta, SseDoneFrame, SseErrorFrame, SseFrame } from '@/types/sse'
import type { AiChatRequest, AuthoritativeTerminalFacts, StreamCloseInfo } from '@/types/ai'

/**
 * 帧间静默上限：超过即判断流（后端挂起期有 heartbeat，正常不会触发）。
 *
 * 取 45s：nginx / ALB 一类反向代理的默认空闲超时是 60s，若帧间判据更长，代理会先静默掐掉连接，
 * 前端看到的就永远是「连接中断」而不是「静默超时」，判定链与提示文案对不上号。
 * 45s < 60s（代理）< 90s（后端 `app.ai.resilience.inter-event-timeout`）：
 * 这是**刻意的错层** —— 前端先失败、先复位 loading、先出提示，后端那层继续按机器口径判。
 */
export const DEFAULT_IDLE_TIMEOUT_MS = 45_000

/** 首次重连等待（后续指数退避，叠加 ±25% 抖动）。 */
export const DEFAULT_RECONNECT_DELAY_MS = 1_000

/** 退避抖动幅度（±25%）：避免"整批客户端在同一毫秒重连"的雷群。 */
export const RECONNECT_JITTER_RATIO = 0.25

/**
 * 第 `attempt` 次重连的等待（毫秒）= 基数 × 2^(attempt-1)，再乘 [0.75, 1.25] 的抖动。
 *
 * `random` 可注入（默认 `Math.random`）：抖动是"防雷群"的手段，但它会让断言失去确定性 ——
 * 测试注入固定值即可同时锁住基数与抖动边界（见 `tests/sse-watchdog.spec.ts`）。
 */
export function reconnectDelayMs(attempt: number, random: () => number = Math.random): number {
  const base = DEFAULT_RECONNECT_DELAY_MS * 2 ** (Math.max(1, attempt) - 1)
  const factor = 1 - RECONNECT_JITTER_RATIO + random() * RECONNECT_JITTER_RATIO * 2
  return Math.round(base * factor)
}

/**
 * **建连**（`onopen` 之前）的看门狗上限。
 *
 * 为什么不能复用 `DEFAULT_IDLE_TIMEOUT_MS`：帧间静默是"连上了但没数据"，建连超时是"根本没连上"，
 * 预算理应显著更短。一次 TCP/TLS 握手 + 代理首包 + 服务端排队都要放得下，把"活但慢的连接被误判为死"
 * 的假阳性压到最低；远小于 `api/http.ts` 的 axios 单请求上限（60s）与后端前端工具挂起上限（120s）。
 */
export const DEFAULT_CONNECT_TIMEOUT_MS = 15_000

/**
 * `POST /api/ai/chat` 的**首帧**阶段上限。
 *
 * 与建连超时分开计：建连是"响应头都还没回来"，首帧是"连上了但一个帧都没来"。
 * 后端把 `start` 前移到同步压缩之前，`start` 是首帧且应立刻到达，故这条预算
 * 可以显著短于帧间 45s（取 40s：覆盖服务端首包 30s 预算 + 传输余量）；
 * 压缩期的保活由服务端**独立定时器**发 `heartbeat{phase:'compacting'}`，
 * 只要心跳到达就算"已有首帧"，后续一律回到 45s 帧间看门狗 —— **45s 本身不放宽**。
 */
export const DEFAULT_FIRST_FRAME_TIMEOUT_MS = 40_000

/**
 * 超时阶段：三种失败必须能被调用方区分，不能一律说成"断流"。
 *
 * - `connect`：`fetch` 到响应头之间超时（请求可能根本没到后端）；
 * - `first-frame`：响应已建立，但一个 SSE 帧都没收到；
 * - `idle`：已经收到过帧，但连续 45s 无任何帧（含阶段心跳）。
 */
export type SseTimeoutStage = 'connect' | 'first-frame' | 'idle'

/**
 * 阶段超时的前端机器码（只用于 store 分派文案，不进用户可见串）。
 */
export const SSE_TIMEOUT_CODES = {
  connect: 'CHAT_CONNECT_TIMEOUT',
  firstFrame: 'CHAT_FIRST_FRAME_TIMEOUT'
} as const

export const SSE_PATHS = {
  chat: '/api/ai/chat',
  /** B6 会话级只读 interface。 */
  conversationsSnapshot: (conversationId: string): string =>
    `/api/ai/conversations/${encodeURIComponent(conversationId)}/snapshot`,
  conversationsEvents: (
    conversationId: string,
    cursor: string,
    extra: { limit?: number; expectedVersion?: string; expectedRunId?: string } = {}
  ): string => {
    const query = new URLSearchParams()
    query.set('cursor', cursor)
    if (typeof extra.limit === 'number' && extra.limit > 0) {
      query.set('limit', String(Math.floor(extra.limit)))
    }
    if (extra.expectedVersion !== undefined) {
      query.set('expectedVersion', extra.expectedVersion)
    }
    if (extra.expectedRunId !== undefined && !isEmpty(extra.expectedRunId)) {
      query.set('expectedRunId', extra.expectedRunId)
    }
    return `/api/ai/conversations/${encodeURIComponent(conversationId)}/events?${query.toString()}`
  },
  conversationsStream: (
    conversationId: string,
    cursor: string,
    extra: { limit?: number; expectedVersion?: string; expectedRunId?: string } = {}
  ): string => {
    const query = new URLSearchParams()
    query.set('cursor', cursor)
    if (typeof extra.limit === 'number' && extra.limit > 0) {
      query.set('limit', String(Math.floor(extra.limit)))
    }
    if (extra.expectedVersion !== undefined) {
      query.set('expectedVersion', extra.expectedVersion)
    }
    if (extra.expectedRunId !== undefined && !isEmpty(extra.expectedRunId)) {
      query.set('expectedRunId', extra.expectedRunId)
    }
    return `/api/ai/conversations/${encodeURIComponent(conversationId)}/stream?${query.toString()}`
  },
  conversationsFeedback: (conversationId: string): string =>
    `/api/ai/conversations/${encodeURIComponent(conversationId)}/feedback`
} as const

/** 帧回调集合。 */
export interface SseFrameHandlers {
  /** 每收到一帧调用一次（含心跳） */
  onFrame?: (frame: SseFrame) => void
  /** 连接建立 */
  onOpen?: () => void
  /** 收到终帧 done/error */
  onTerminal?: (frame: SseDoneFrame | SseErrorFrame) => void
  /** 流关闭（terminal=false 表示断流） */
  onClose?: (info: StreamCloseInfo) => void
  /** 连接层面或处理器回调的错误（HTTP 非 2xx、网络异常、回调异常） */
  onError?: (error: ApiError) => void
}

/** 流选项。 */
export interface SseStreamOptions {
  /** 外部取消（用户点"停止"） */
  signal?: AbortSignal
}

interface StreamState {
  runId: string | null
  terminal: boolean
  terminalFacts: AuthoritativeTerminalFacts | null
  lastFrame: SseFrame | null
  reconnects: number
  /**
   * 本连接收到挂起类请求帧后的正常收流语义。
   *
   * 挂起即断：服务端在这类帧之后**主动完成订阅**（流派 B），
   * 因此"连接关闭"在这里是**正常收尾**而不是断流，也不交给调用方按断流提示。
   */
  awaitsInput: boolean
}

function newState(): StreamState {
  return {
    runId: null,
    terminal: false,
    terminalFacts: null,
    lastFrame: null,
    reconnects: 0,
    awaitsInput: false
  }
}

/** B1：挂起类请求帧 —— 服务端发出它们之后会主动收流（挂起即断）。 */
function isSuspendRequestFrame(frame: SseFrame): boolean {
  return frame.type === 'confirm_request' || frame.type === 'frontend_tool_request'
}

/** 单个 SSE 事件最多保留 256 KiB 文本，防止未闭合事件无限占用内存。 */
const SSE_EVENT_BUFFER_LIMIT = 256 * 1024

/**
 * SSE 事件块切分器：把字节流切成一个个 data 载荷。
 *
 * <p>导出理由：**可测试性**。分片 / 换行归一 / 多行 data / 流尾残余这些分支只在
 * `readStream` 内部可达，没有导出就只能靠整条 `streamChat` + fetch mock 间接覆盖，
 * 边界用例（一帧跨多块、`\r` 与 `\n` 分属两块、BOM）无法逐分支断言。
 * 它不是公共 API —— 生产调用点仍只有 `readStream`。
 */
export class SseChunkParser {
  private buffer = ''

  /** 上一块以裸 `\r` 结尾：留到下一块再归一，避免 CRLF 被块边界劈成"空行"。 */
  private carryCr = false

  /**
   * 既有 256 KiB 上限按 UTF-16 code unit（{@code String.length}）比较；不做 UTF-8 字节换算，
   * 避免改变既有阈值与分帧行为。
   */
  private assertEventSize(size: number): void {
    if (size > SSE_EVENT_BUFFER_LIMIT) {
      throw new Error('SSE protocol error: event exceeds the 256 KiB limit; stream aborted')
    }
  }

  /** 投喂一段文本，返回本次新产生的完整事件载荷。 */
  push(chunk: string): string[] {
    let text = this.carryCr ? `\r${chunk}` : chunk
    this.carryCr = false
    // CRLF / 单 CR 都归一成 LF；块尾的 CR 可能是被切开的 CRLF 前半，先挂起
    if (endsWith(text, '\r')) {
      text = text.slice(0, -1)
      this.carryCr = true
    }
    this.buffer += replace(replace(text, /\r\n/g, '\n'), /\r/g, '\n')
    // 挂起的 CR 若已跟在换行之后（空行已成型），它就是该空行的行结束 —— 立即收口，
    // 否则 `\r\r` 这类块内分隔要等到下一块或 flush 才成帧。
    if (this.carryCr && endsWith(this.buffer, '\n')) {
      this.buffer += '\n'
      this.carryCr = false
    }
    return this.drain()
  }

  /** 流结束时冲刷残余块（后端正常以 \n\n 结尾，这里是防御）。 */
  flush(): string[] {
    if (this.carryCr) {
      this.buffer += '\n'
      this.carryCr = false
    }
    this.assertEventSize(this.buffer.length)
    if (isEmpty(trim(this.buffer))) {
      this.buffer = ''
      return []
    }
    const payload = extractData(this.buffer)
    this.buffer = ''
    return payload === null ? [] : [payload]
  }

  private drain(): string[] {
    const payloads: string[] = []
    let index = this.buffer.indexOf('\n\n')
    while (index >= 0) {
      this.assertEventSize(index)
      const block = this.buffer.slice(0, index)
      this.buffer = this.buffer.slice(index + 2)
      const payload = extractData(block)
      if (payload !== null) {
        payloads.push(payload)
      }
      index = this.buffer.indexOf('\n\n')
    }
    this.assertEventSize(this.buffer.length)
    return payloads
  }
}

/**
 * 从单个事件块抽取 data（多行 data 以 \n 连接；忽略注释与 event/id 字段）。
 *
 * BOM 容忍：部分代理/中间件会在流首（甚至每个事件块）补 U+FEFF，它落在 `data:` 之前时
 * 会让 `startsWith('data:')` 判定失败、整帧静默丢失 —— 先剥掉行首 BOM 再判前缀。
 */
function extractData(block: string): string | null {
  const lines = split(block, '\n')
  const dataLines: string[] = []
  for (const raw of lines) {
    const line = startsWith(raw, '\ufeff') ? raw.slice(1) : raw
    if (!startsWith(line, 'data:')) {
      continue
    }
    dataLines.push(replace(line.slice(5), /^ /, ''))
  }
  return isEmpty(dataLines) ? null : join(dataLines, '\n')
}

/**
 * 文本 → 帧（非 JSON 或 type 不在白名单时返回 null，并交给 onFrame 之外的路径忽略）。
 *
 * BOM 容忍：`data: \ufeff{...}` 里的 BOM 会让 JSON.parse 失败；剥掉首字符后按原口径解析。
 */
export function parseSseFrame(text: string): SseFrame | null {
  const payload = startsWith(text, '\ufeff') ? text.slice(1) : text
  if (isEmpty(payload) || payload === '[DONE]') {
    return null
  }
  try {
    return toSseFrame(JSON.parse(payload))
  } catch (error) {
    logCaughtError(error, 'api/sse.ts:419')
    return null
  }
}

interface ConsumeResult {
  terminal: boolean
  reason?: string
  aborted: boolean
  /** 本次中止是否由阶段超时触发（connect 在 fetch 阶段抛出，不走这里）。 */
  timeoutStage?: SseTimeoutStage
}

function consumeFrame(
  frame: SseFrame,
  state: StreamState,
  handlers: SseFrameHandlers
): void {
  /**
   * 终帧闸门：终态（`done` / `error`）之后到达的帧**一条都不落地** ——
   * 不更新 lastFrame，不投递 `onFrame`，更不触发 `onTerminal`。
   *
   * <p>为什么必须在逐帧投递前判定：若等整块消费完再判终态（`for (const payload of parser.push(text))`
   * 循环之后才 `break`），同一 TCP 块里跟在 `done` 后面的迟到帧仍会逐帧投递给 `onFrame`，
   * 调用方据此写 parts / 新建工具卡 / 改卡状态（违反蓝本 §2.1 S-12「帧不入 parts、不改卡状态、
   * 不进镜像」）。
   *
   * <p>闸门放在本函数顶部而不是三个循环体内：主读循环、流尾 `decoder.decode()` 冲刷、
   * `parser.flush()` 残余块都只经这一个投递口 —— 一处判定即覆盖全部到达路径。
   */
  if (state.terminal) {
    return
  }
  /**
   * 单连接单轮次（帧归属闸）：一条 SSE 连接只承载一轮。若服务端/代理异常地把**另一轮**的帧
   * 混进同一连接，这里整帧丢弃 —— 否则异轮的 `start` 会把 `state.runId` 改写成别人，
   * 异轮的 `done` 会把本轮判成终态、提前收流，业务帧则会写进本轮的 parts（串轮）。
   *
   * 判据：本轮 runId 已确立（`start` 已到）、帧自带 runId 且不等。
   * 帧不带 runId（心跳）与尚未确立 runId 的窗口一律照收。
   */
  const incomingRunId = (frame as { runId?: unknown }).runId
  if (state.runId !== null && isString(incomingRunId) && !isObjectLike(incomingRunId) && incomingRunId !== state.runId) {
    return
  }
  state.lastFrame = frame
  if (frame.type === 'start') {
    state.runId = frame.runId
  }
  if (isSuspendRequestFrame(frame)) {
    // B1：卡面请求帧已送达 ⇒ 服务端随后主动收流（挂起即断）。标记只在本连接内有效。
    state.awaitsInput = true
  } else if (frame.type === 'delta' || frame.type === 'message_start'
    || frame.type === 'retry' || frame.type === 'tool_start' || frame.type === 'tool_result'
    || frame.type === 'frontend_tool_result') {
    state.awaitsInput = false
  }
  handlers.onFrame?.(frame)
  if (isTerminalFrame(frame)) {
    state.terminal = true
    handlers.onTerminal?.(frame)
  }
}

/** 把外部 signal 与内部（含静默看门狗）signal 串起来。 */
function linkAbort(external: AbortSignal | undefined, controller: AbortController): () => void {
  if (!external) {
    return () => undefined
  }
  if (external.aborted) {
    controller.abort()
    return () => undefined
  }
  const forward = (): void => controller.abort()
  external.addEventListener('abort', forward, { once: true })
  return () => external.removeEventListener('abort', forward)
}

/** 非 2xx 响应 → ApiError（体可能是业务信封，也可能是 AI 裸对象）。 */
async function toResponseError(response: Response): Promise<ApiError> {
  let body: unknown = null
  let message = `Request failed (HTTP ${response.status})`
  let code = String(response.status)
  try {
    body = await response.json()
  } catch (error) {
    logCaughtError(error, 'api/sse.ts:510')
    body = null
  }
  if (isObjectLike(body)) {
    const candidate = body as { code?: unknown; message?: unknown }
    if (isString(candidate.code) && !isObjectLike(candidate.code)) {
      code = candidate.code
    }
    if (isString(candidate.message) && !isObjectLike(candidate.message)) {
      message = candidate.message
    }
  }
  return new ApiError(
    message,
    response.status,
    code,
    body,
    parseRetryAfterMs(response.headers.get('retry-after'))
  )
}

function notifyError(handlers: SseFrameHandlers, error: ApiError): void {
  try {
    handlers.onError?.(error)
  } catch (callbackError) {
    logCaughtError(callbackError, 'api/sse.ts:onError')
  }
}

function reportCallbackError(handlers: SseFrameHandlers, error: unknown, callback: string): void {
  logCaughtError(error, `api/sse.ts:${callback}`)
  notifyError(handlers, new ApiError(
    `SSE ${callback} callback failed`,
    0,
    FRONTEND_ERROR_CODES.UNKNOWN_ERROR,
    null
  ))
}

function finish(
  state: StreamState,
  handlers: SseFrameHandlers,
  terminal: boolean,
  reason: string | undefined,
  timeoutStage?: SseTimeoutStage,
  cancelled = false
): StreamCloseInfo {
  // 调用方主动中止 = 停止的收尾，不是"挂起等待"（也不该借 suspended 分支跳过停止逻辑）。
  const suspended = !terminal && !cancelled && state.awaitsInput
  const info: StreamCloseInfo = {
    terminal,
    ...(state.terminalFacts ?? {}),
    lastFrame: state.lastFrame,
    reconnects: state.reconnects,
    ...(reason === undefined ? {} : { reason }),
    ...(suspended ? { suspended: true } : {}),
    ...(timeoutStage === undefined ? {} : { timeoutStage }),
    ...(cancelled ? { cancelled: true } : {})
  }
  try {
    handlers.onClose?.(info)
  } catch (error) {
    reportCallbackError(handlers, error, 'onClose')
  }
  return info
}

/** 读取一个 fetch 响应体到结束；返回结束原因。 */
async function readStream(
  response: Response,
  controller: AbortController,
  state: StreamState,
  handlers: SseFrameHandlers,
  idleTimeoutMs: number,
  firstFrameTimeoutMs: number,
  onTimeout: (stage: SseTimeoutStage) => void
): Promise<ConsumeResult> {
  if (!response.body) {
    return { terminal: false, aborted: false, reason: '响应无流式主体（浏览器不支持 ReadableStream）' }
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  const parser = new SseChunkParser()

  let timeoutStage: SseTimeoutStage | null = null
  const markTimeout = (stage: SseTimeoutStage): void => {
    timeoutStage = stage
    onTimeout(stage)
    controller.abort()
  }

  /** 首帧看门狗：收到任意一帧即让位给帧间看门狗（之后 45s 上限/心跳口径不变）。 */
  let firstFrameTimer: ReturnType<typeof setTimeout> | null = setTimeout(() => {
    firstFrameTimer = null
    markTimeout('first-frame')
  }, firstFrameTimeoutMs)
  const clearFirstFrame = (): void => {
    if (firstFrameTimer !== null) {
      clearTimeout(firstFrameTimer)
      firstFrameTimer = null
    }
  }

  let idleTimer: ReturnType<typeof setTimeout> | null = null
  const resetIdle = (): void => {
    if (idleTimer !== null) {
      clearTimeout(idleTimer)
    }
    idleTimer = setTimeout(() => {
      markTimeout('idle')
    }, idleTimeoutMs)
  }
  resetIdle()

  const consumePayload = (payload: string): void => {
    const frame = parseSseFrame(payload)
    if (!frame) {
      return
    }
    resetIdle()
    clearFirstFrame()
    consumeFrame(frame, state, handlers)
  }

  const abortedResult = (reason: string): ConsumeResult => ({
    terminal: state.terminal,
    aborted: true,
    reason,
    ...(timeoutStage === null ? {} : { timeoutStage })
  })
  let reachedEof = false

  try {
    for (;;) {
      // **每块前先看中止标志**。abort 只断网络，不会撤回 `reader.read()` 已经返回
      // 的那一整块帧 —— 不先判中止就会把它全部消费掉（停止后仍能新建/改写工具卡）。
      if (controller.signal.aborted) {
        return abortedResult('连接被中止')
      }
      const { done, value } = await reader.read()
      if (done) {
        reachedEof = true
        break
      }
      if (controller.signal.aborted) {
        // 读返回与 abort 同一 tick：这块帧属于"停止之后"，一律不落地
        return abortedResult('连接被中止')
      }
      const text = decoder.decode(value, { stream: true })
      for (const payload of parser.push(text)) {
        consumePayload(payload)
      }
      // 终帧到达即不再等待服务端关流（后端紧随其后 complete()）
      if (state.terminal) {
        break
      }
    }
    if (controller.signal.aborted) {
      return abortedResult('连接被中止')
    }
    const tail = decoder.decode()
    if (tail) {
      for (const payload of parser.push(tail)) {
        consumePayload(payload)
      }
    }
    for (const payload of parser.flush()) {
      consumePayload(payload)
    }
  } catch (error) {
    const aborted = controller.signal.aborted
    if (aborted) {
      return abortedResult('连接被中止')
    }
    logCaughtError(error, 'api/sse.ts:652')
    return {
      terminal: state.terminal,
      aborted: false,
      reason: translate('ai.notice.reasonInterrupted')
    }
  } finally {
    if (idleTimer !== null) {
      clearTimeout(idleTimer)
    }
    clearFirstFrame()
    if (state.terminal && !reachedEof && !controller.signal.aborted) {
      try {
        await reader.cancel()
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:669')
        // 已关闭 / 不可取消：不影响终帧的正常清理
      }
    }
    try {
      reader.releaseLock()
    } catch (error) {
      logCaughtError(error, 'api/sse.ts:675')
      // releaseLock 在已关闭的流上可能抛错，忽略
    }
  }
  return { terminal: state.terminal, aborted: false }
}

/**
 * 一轮对话：POST /api/ai/chat 并消费 SSE。
 *
 * 断流（未收终帧）时以 terminal=false 收尾，由调用方按 ADR-6 提示；
 * 恢复与续收统一由会话级 Snapshot/stream 链承担。
 *
 * <h2>为什么这条通道要自己带 `Accept-Language`</h2>
 *
 * axios 的请求拦截器给所有 REST 调用加了该头，但本通道是裸 `fetch`（EventSource 只支持 GET，
 * 且不能设请求头）—— 修复前这里只有 `Content-Type`/`Accept`，后端因此恒按 `zh-CN` 处理：
 * ① 开流前错误（`SESSION_BUSY`/`MESSAGE_TOO_LONG`/429/503）在英文界面上仍是中文；
 * ② 后端拿不到本轮 locale，A3-Y1（4B：默认中文、随用户语言）的"回答语言"没有来源。
 * 取值与 REST 通道同一函数（`acceptLanguage()`），两条通道的语言口径因此不会再分叉。
 *
 * <p>覆盖范围（I-1 修完之后）：走 `errorBody()/localize()` 的码**与**5 个专门 helper
 * （超长 / 限流 / 池饱和 / AI 不可用 / Redis 不可用）以及 `/context` 的 503 都由后端按同一
 * locale 出文案 —— 前端拿到的 `error.message` 已是目标语言，不再需要在模板里二次拼接。
 */
export async function streamChat(
  request: AiChatRequest,
  handlers: SseFrameHandlers = {},
  options: SseStreamOptions = {}
): Promise<StreamCloseInfo> {
  const idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS
  const state = newState()
  const controller = new AbortController()
  const unlink = linkAbort(options.signal, controller)
  let timeoutStage: SseTimeoutStage | null = null

  try {
    let response: Response
    let connectTimedOut = false
    let connectTimer: ReturnType<typeof setTimeout> | null = setTimeout(() => {
      connectTimedOut = true
      controller.abort()
    }, DEFAULT_CONNECT_TIMEOUT_MS)
    try {
      response = await fetch(SSE_PATHS.chat, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream',
          'Accept-Language': acceptLanguage(),
          ...identityHeaders()
        },
        body: JSON.stringify(request),
        signal: controller.signal
      })
    } catch (error) {
      /**
       * 调用方主动中止（= 用户停止）不是传输失败：`fetch` 被 abort 时抛 AbortError，
       * 若包成 NETWORK_ERROR 抛给 store，停止后反而挂出"本轮出错"的错误卡。
       * 这里按正常收尾返回 `cancelled`，由调用方按"已停止"口径收口。
       */
      if (options.signal?.aborted) {
        return finish(state, handlers, false, '调用方已取消连接', undefined, true)
      }
      // 建连阶段超时与"网络没发出去"必须可区分（两者文案与后续动作不同）。
      if (connectTimedOut && !options.signal?.aborted) {
        const apiError = new ApiError('Connection timeout', 0, SSE_TIMEOUT_CODES.connect, null)
        notifyError(handlers, apiError)
        throw apiError
      }
      logCaughtError(error, 'api/sse.ts:959')
      const apiError = new ApiError(
        translate('api.error.network'),
        0,
        FRONTEND_ERROR_CODES.NETWORK_ERROR,
        null
      )
      notifyError(handlers, apiError)
      throw apiError
    } finally {
      if (connectTimer !== null) {
        clearTimeout(connectTimer)
        connectTimer = null
      }
    }

    if (!response.ok) {
      const apiError = await toResponseError(response)
      notifyError(handlers, apiError)
      throw apiError
    }

    handlers.onOpen?.()
    const result = await readStream(
      response,
      controller,
      state,
      handlers,
      idleTimeoutMs,
      DEFAULT_FIRST_FRAME_TIMEOUT_MS,
      (stage) => {
        timeoutStage = stage
      }
    )

    if (state.terminal) {
      return finish(state, handlers, true, undefined)
    }
    if (result.aborted) {
      const stage = result.timeoutStage ?? timeoutStage
      const callerCancelled = defaultTo(options.signal?.aborted, false)
      const reason = stage === 'first-frame'
        ? '首帧超时（已连接但未收到任何帧），判定断流'
        : stage === 'idle'
          ? '帧间静默超时，判定断流'
          : callerCancelled ? '调用方已取消连接' : '连接已中止'
      return finish(state, handlers, false, reason, stage ?? undefined, callerCancelled)
    }
    if (state.awaitsInput) {
      // 挂起即断：卡面请求帧已送达 ⇒ 服务端主动收流，这是**正常收尾**。
      return finish(state, handlers, false, '挂起等待（服务端已主动收流）')
    }
    return finish(state, handlers, false, result.reason ?? '未收到终帧（断流）')
  } finally {
    unlink()
  }
}

// ── B6 会话级事件流 ────────────────────────────

/** 连接恢复的有界自动重连次数（B6：3 次）。 */
export const CONVERSATION_MAX_RECONNECTS = 3
export const CONVERSATION_STREAM_MAX_RECONNECTS = CONVERSATION_MAX_RECONNECTS
export const MAX_CONVERSATION_RECONNECTS = CONVERSATION_MAX_RECONNECTS

export interface ConversationStreamCloseInfo {
  terminal: boolean
  reconnects: number
  finalizing: boolean
  cancelled?: boolean
  invalid?: boolean
  reason?: string
  code?: string
}

/** 会话事件流响应头：声明本次连接建立时的归档高水位，用于划分 archive→live 段。 */
export const CONVERSATION_STREAM_HIGH_SEQ_HEADER = 'X-High-Seq'

export type ConversationDeltaSource = 'live' | 'archive'

export interface ConversationStreamDeltaContext {
  source: ConversationDeltaSource
  archiveHighSeq?: string | null
}

export interface ConversationStreamHandlers {
  /**
   * 每个通过校验的会话 Delta；返回 false = 未接受（游标不推进）。
   * context.source 由传输元数据（X-High-Seq 响应头或 start 控制帧 highSeq）精确划分：
   * eventSeq <= archiveHighSeq 为 archive；无元数据时 fail-closed 全部 archive。
   */
  onDelta?: (delta: ConversationDelta, context?: ConversationStreamDeltaContext) => boolean | void
  onOpen?: () => void
  onReconnect?: (attempt: number, delayMs: number) => void
  onError?: (error: ApiError) => void
  onClose?: (info: ConversationStreamCloseInfo) => void
  /** 真实 FINALIZING 终态 503 按 Retry-After 自动重试一次后仍失败。 */
  onFinalizing?: () => void
  /** VERSION_MISMATCH/RUN_SWITCH（及 gap/ahead）503：进入单飞 Snapshot resnapshot。 */
  onResnapshotRequired?: (reason: string, error?: ApiError) => void
  /** 普通 UNAVAILABLE / 非收尾 503：进入可操作恢复失败（不是“正在收尾”）。 */
  onRecoveryFailed?: (error: ApiError) => void
  /** 非法业务帧/缺字段/非法 replay/非法 JSON：fail-closed，由调用方进入单飞 resnapshot。 */
  onInvalidFrame?: (reason: string, raw?: string) => void
}

export interface ConversationStreamOptions {
  /** 初始 cursor（Snapshot.coveredSeq）；可以是 getter（各页签独立、严格 +1 推进后的当前值）。 */
  cursor?: string | number | (() => string | number)
  limit?: number
  /** 当前快照 version；getter 在每次建流/重连时读取最新值。 */
  expectedVersion?: string | number | (() => string | number | null | undefined)
  /** 当前快照 activeRunId；getter 在每次建流/重连时读取最新值；null/空串不下发。 */
  expectedRunId?: string | null | (() => string | null | undefined)
  signal?: AbortSignal
  maxReconnects?: number
  /** 固定毫秒数或按 attempt 计算；缺省走 1/2/4s + jitter。 */
  reconnectDelayMs?: number | ((attempt: number) => number)
  random?: () => number
  fetchImpl?: typeof fetch
  /** 可注入等待（测试用）；默认 setTimeout。 */
  sleep?: (ms: number) => Promise<void>
  connectTimeoutMs?: number
  idleTimeoutMs?: number
  firstFrameTimeoutMs?: number
}

export type ConversationDeltaDecode =
  | { kind: 'delta'; delta: ConversationDelta }
  | { kind: 'control'; highSeq: string }
  | { kind: 'ignored' }
  | { kind: 'invalid'; reason: string }

/**
 * 解码单个 SSE data 载荷：区分 keepalive/`[DONE]` 与非法业务帧。
 * 非法 JSON、未知 kind、缺必填字段、非法 replay 都返回 invalid（不得静默跳过）。
 */
export function decodeConversationDeltaPayload(text: string): ConversationDeltaDecode {
  const payload = startsWith(text, '\ufeff') ? text.slice(1) : text
  if (isEmpty(payload) || payload === '[DONE]') {
    return {kind: 'ignored'}
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(payload)
  } catch (error) {
    logCaughtError(error, 'api/sse.ts:parseConversationDelta')
    return {kind: 'invalid', reason: 'invalid_json'}
  }
  if (isObjectLike(parsed) && isBoolean((parsed as { success?: unknown }).success)) {
    parsed = (parsed as { data?: unknown }).data
  }
  if (isObjectLike(parsed) && !('conversationId' in (parsed as Record<string, unknown>))
    && isObjectLike((parsed as { delta?: unknown }).delta)) {
    parsed = (parsed as { delta: unknown }).delta
  }
  if (isObjectLike(parsed)
    && (parsed as { kind?: unknown }).kind === 'heartbeat'
    && !Object.prototype.hasOwnProperty.call(parsed, 'eventSeq')) {
    return {kind: 'ignored'}
  }
  if (isObjectLike(parsed) && (parsed as { kind?: unknown }).kind === 'start') {
    const payload = (parsed as { payload?: unknown }).payload
    if (isObjectLike(payload) && !Array.isArray(payload)) {
      const controlHighSeq = conversationSeqText((payload as { highSeq?: unknown }).highSeq)
      if (controlHighSeq !== null) {
        return {kind: 'control', highSeq: controlHighSeq}
      }
    }
  }
  const delta = toConversationDelta(parsed)
  if (delta === null) {
    return {kind: 'invalid', reason: 'invalid_delta'}
  }
  return {kind: 'delta', delta}
}

/** 解析单个 SSE data 载荷为会话 Delta（拒绝非法/缺必填字段的帧）。 */
export function parseConversationDeltaPayload(text: string): ConversationDelta | null {
  const decoded = decodeConversationDeltaPayload(text)
  return decoded.kind === 'delta' ? decoded.delta : null
}

function conversationCursorInitial(cursor: ConversationStreamOptions['cursor']): string {
  if (isFunction(cursor)) {
    try {
      return conversationSeqText(cursor()) ?? '0'
    } catch (error) {
      logCaughtError(error, 'api/sse.ts:conversationCursor')
      return '0'
    }
  }
  return conversationSeqText(cursor) ?? '0'
}

function nextSeqText(seq: string): string {
  try {
    return (BigInt(seq) + 1n).toString()
  } catch {
    return seq
  }
}

function waitConversationDelay(
  ms: number,
  signal: AbortSignal | undefined,
  sleep?: (ms: number) => Promise<void>
): Promise<boolean> {
  if (signal?.aborted) {
    return Promise.resolve(false)
  }
  if (ms <= 0) {
    return Promise.resolve(true)
  }
  if (sleep !== undefined) {
    return Promise.resolve(sleep(ms)).then(() => !signal?.aborted, () => false)
  }
  return new Promise<boolean>((resolve) => {
    let settled = false
    const finish = (ok: boolean): void => {
      if (settled) {
        return
      }
      settled = true
      clearTimeout(timer)
      signal?.removeEventListener('abort', onAbort)
      resolve(ok)
    }
    const onAbort = (): void => finish(false)
    const timer = setTimeout(() => finish(true), ms)
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

function noteConversationHandlerError(error: unknown, callback: string): void {
  logCaughtError(error, `api/sse.ts:${callback}`)
}

/** 读取 `X-High-Seq` 响应头（兼容 Headers 与测试用的普通对象头）；非法/缺失 = null。 */
function conversationHighSeqHeaderOf(response: Response): string | null {
  const headers = response.headers as unknown
  if (isObjectLike(headers) && isFunction((headers as { get?: unknown }).get)) {
    const getter = (headers as { get: (name: string) => unknown }).get
    return conversationSeqText(getter.call(headers, CONVERSATION_STREAM_HIGH_SEQ_HEADER))
  }
  if (isObjectLike(headers)) {
    for (const [name, value] of Object.entries(headers as Record<string, unknown>)) {
      if (toLower(name) === CONVERSATION_STREAM_HIGH_SEQ_HEADER.toLowerCase()) {
        return conversationSeqText(value)
      }
    }
  }
  return null
}

/**
 * 会话事件 SSE 流（GET /api/ai/conversations/{conversationId}/stream?cursor=&expectedVersion=&expectedRunId=）。
 *
 * <p>建流/重连携带当前 Snapshot 的 version/activeRunId；终态 Delta 仅在仍匹配当前活动
 * run/version 且没有更高序号时收口，旧 run terminal 不当作整个连接终态。503 的
 * VERSION_MISMATCH/RUN_SWITCH 首次即触发单飞 resnapshot（不按 Retry-After 重试旧 version/cursor），
 * 非终态 EOF 同样交给 resnapshot 单飞链而不是在当前流盲目重连。
 *
 * <p>只交付经 `toConversationDelta` 校验的 Delta；普通网络重连有界 3 次；终态/finalizing 503 按
 * `Retry-After` 自动重试一次，仍失败进入收尾态（不无限重连）。只负责传输与卡带，
 * 不改写快照、不执行任何 POST/工具。
 */
export async function streamConversationEvents(
  conversationId: string,
  handlers: ConversationStreamHandlers = {},
  options: ConversationStreamOptions = {}
): Promise<ConversationStreamCloseInfo> {
  const fetchImpl = options.fetchImpl ?? fetch
  const maxReconnects = options.maxReconnects ?? CONVERSATION_MAX_RECONNECTS
  const idleTimeoutMs = options.idleTimeoutMs ?? DEFAULT_IDLE_TIMEOUT_MS
  const connectTimeoutMs = options.connectTimeoutMs ?? DEFAULT_CONNECT_TIMEOUT_MS
  const firstFrameTimeoutMs = options.firstFrameTimeoutMs ?? DEFAULT_FIRST_FRAME_TIMEOUT_MS
  const random = options.random ?? Math.random
  const external = options.signal
  let internalCursor = conversationCursorInitial(options.cursor)

  const cursorNow = (): string => {
    if (isFunction(options.cursor)) {
      try {
        const value = conversationSeqText(options.cursor())
        if (value !== null) {
          internalCursor = value
          return value
        }
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:conversationCursorNow')
      }
    }
    return internalCursor
  }

  const delayFor = (attempt: number): number => {
    if (isNumber(options.reconnectDelayMs)) {
      return Math.max(0, options.reconnectDelayMs)
    }
    if (isFunction(options.reconnectDelayMs)) {
      return Math.max(0, options.reconnectDelayMs(attempt))
    }
    return reconnectDelayMs(attempt, random)
  }

  const expectedVersionNow = (): string | undefined => {
    try {
      const raw = isFunction(options.expectedVersion) ? options.expectedVersion() : options.expectedVersion
      if (raw === undefined || raw === null) {
        return undefined
      }
      return String(raw)
    } catch (error) {
      logCaughtError(error, 'api/sse.ts:expectedVersion')
      return undefined
    }
  }

  const expectedRunIdNow = (): string | undefined => {
    try {
      const raw = isFunction(options.expectedRunId) ? options.expectedRunId() : options.expectedRunId
      return isString(raw) && !isEmpty(raw) ? raw : undefined
    } catch (error) {
      logCaughtError(error, 'api/sse.ts:expectedRunId')
      return undefined
    }
  }

  const extraOf = (): { limit?: number; expectedVersion?: string; expectedRunId?: string } => {
    const extra: { limit?: number; expectedVersion?: string; expectedRunId?: string } = {}
    if (isNumber(options.limit) && options.limit > 0) {
      extra.limit = options.limit
    }
    const expectedVersion = expectedVersionNow()
    if (expectedVersion !== undefined) {
      extra.expectedVersion = expectedVersion
    }
    const expectedRunId = expectedRunIdNow()
    if (expectedRunId !== undefined) {
      extra.expectedRunId = expectedRunId
    }
    return extra
  }

  const closeInfo = (
    terminal: boolean,
    reconnects: number,
    finalizing: boolean,
    reason?: string,
    cancelled = false,
    code?: string,
    invalid = false
  ): ConversationStreamCloseInfo => {
    const info: ConversationStreamCloseInfo = {
      terminal,
      reconnects,
      finalizing,
      ...(reason === undefined ? {} : { reason }),
      ...(cancelled ? { cancelled: true } : {}),
      ...(invalid ? { invalid: true } : {}),
      ...(code === undefined ? {} : { code })
    }
    try {
      handlers.onClose?.(info)
    } catch (error) {
      noteConversationHandlerError(error, 'conversationOnClose')
    }
    return info
  }

  let attempts = 0
  let terminalSeen = false
  let finalizingRetried = false

  const notifyError = (error: ApiError): void => {
    try {
      handlers.onError?.(error)
    } catch (callbackError) {
      noteConversationHandlerError(callbackError, 'conversationOnError')
    }
  }

  for (;;) {
    if (external?.aborted) {
      return closeInfo(false, attempts, false, '连接已取消', true)
    }
    const controller = new AbortController()
    const unlink = linkAbort(external, controller)
    let connectTimedOut = false
    const connectTimer = setTimeout(() => {
      connectTimedOut = true
      controller.abort()
    }, connectTimeoutMs)
    let response: Response
    try {
      response = await fetchImpl(SSE_PATHS.conversationsStream(conversationId, cursorNow(), extraOf()), {
        method: 'GET',
        headers: {
          Accept: 'text/event-stream',
          'Accept-Language': acceptLanguage(),
          ...identityHeaders()
        },
        cache: 'no-store',
        signal: controller.signal
      })
    } catch (error) {
      clearTimeout(connectTimer)
      unlink()
      if (external?.aborted) {
        return closeInfo(false, attempts, false, '连接已取消', true)
      }
      const apiError = connectTimedOut
        ? new ApiError('Connection timeout', 0, SSE_TIMEOUT_CODES.connect, null)
        : new ApiError(translate('api.error.network'), 0, FRONTEND_ERROR_CODES.NETWORK_ERROR, null)
      if (!connectTimedOut) {
        logCaughtError(error, 'api/sse.ts:conversationStream')
      }
      notifyError(apiError)
      if (attempts >= maxReconnects) {
        return closeInfo(false, attempts, false, '连接重试已用尽', false, apiError.code)
      }
      attempts += 1
      const delay = delayFor(attempts)
      try {
        handlers.onReconnect?.(attempts, delay)
      } catch (callbackError) {
        noteConversationHandlerError(callbackError, 'conversationOnReconnect')
      }
      const waited = await waitConversationDelay(delay, external, options.sleep)
      if (!waited) {
        return closeInfo(false, attempts, false, '连接已取消', true)
      }
      continue
    }
    clearTimeout(connectTimer)

    if (response.status === 503) {
      const apiError = await toResponseError(response)
      notifyError(apiError)
      const replayStatus = conversationReplayStatusOf(apiError)
      if (replayStatus === 'VERSION_MISMATCH' || replayStatus === 'RUN_SWITCH') {
        try {
          handlers.onResnapshotRequired?.(replayStatus, apiError)
        } catch (callbackError) {
          noteConversationHandlerError(callbackError, 'conversationOnResnapshotRequired')
        }
        unlink()
        return closeInfo(false, attempts, false, '会话事件流需重新同步', false, replayStatus)
      }
      if (!finalizingRetried) {
        finalizingRetried = true
        const delay = apiError.retryAfterMs ?? 0
        const waited = await waitConversationDelay(delay, external, options.sleep)
        if (!waited) {
          unlink()
          return closeInfo(false, attempts, false, '连接已取消', true)
        }
        unlink()
        continue
      }
      if (replayStatus === 'ARCHIVE_GAP' || replayStatus === 'CURSOR_AHEAD') {
        try {
          handlers.onResnapshotRequired?.(replayStatus, apiError)
        } catch (callbackError) {
          noteConversationHandlerError(callbackError, 'conversationOnResnapshotRequired')
        }
        unlink()
        return closeInfo(false, attempts, false, '会话事件流需重新同步', false, replayStatus)
      }
      if (replayStatus === 'UNAVAILABLE' || !isConversationFinalizingError(apiError)) {
        try {
          handlers.onRecoveryFailed?.(apiError)
        } catch (callbackError) {
          noteConversationHandlerError(callbackError, 'conversationOnRecoveryFailed')
        }
        unlink()
        return closeInfo(false, attempts, false, '会话事件流不可用', false, replayStatus ?? apiError.code)
      }
      try {
        handlers.onFinalizing?.()
      } catch (callbackError) {
        noteConversationHandlerError(callbackError, 'conversationOnFinalizing')
      }
      unlink()
      return closeInfo(false, attempts, true, '正在收尾，可稍后刷新', false, apiError.code)
    }

    if (!response.ok) {
      const apiError = await toResponseError(response)
      notifyError(apiError)
      const replayStatus = conversationReplayStatusOf(apiError)
      if (replayStatus === 'VERSION_MISMATCH' || replayStatus === 'RUN_SWITCH'
        || replayStatus === 'ARCHIVE_GAP' || replayStatus === 'CURSOR_AHEAD') {
        try {
          handlers.onResnapshotRequired?.(replayStatus, apiError)
        } catch (callbackError) {
          noteConversationHandlerError(callbackError, 'conversationOnResnapshotRequired')
        }
        unlink()
        return closeInfo(false, attempts, false, '会话事件流需重新同步', false, replayStatus)
      }
      if (replayStatus === 'UNAVAILABLE') {
        try {
          handlers.onRecoveryFailed?.(apiError)
        } catch (callbackError) {
          noteConversationHandlerError(callbackError, 'conversationOnRecoveryFailed')
        }
        unlink()
        return closeInfo(false, attempts, false, '会话事件流不可用', false, replayStatus)
      }
      const retryable = response.status === 429 || response.status >= 500
      if (!retryable) {
        unlink()
        return closeInfo(false, attempts, false, '会话事件流不可用', false, apiError.code)
      }
      if (attempts >= maxReconnects) {
        unlink()
        return closeInfo(false, attempts, false, '连接重试已用尽', false, apiError.code)
      }
      attempts += 1
      const delay = delayFor(attempts)
      try {
        handlers.onReconnect?.(attempts, delay)
      } catch (callbackError) {
        noteConversationHandlerError(callbackError, 'conversationOnReconnect')
      }
      const waited = await waitConversationDelay(delay, external, options.sleep)
      unlink()
      if (!waited) {
        return closeInfo(false, attempts, false, '连接已取消', true)
      }
      continue
    }

    const contentType = toLower(response.headers?.get('content-type') ?? '')
    if (response.status === 202 || (contentType.length > 0 && !contentType.includes('text/event-stream'))) {
      try {
        await response.body?.cancel()
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:conversationStreamContentType')
      }
      notifyError(new ApiError('会话事件流不可用', response.status, String(response.status), null))
      unlink()
      return closeInfo(false, attempts, false, '会话事件流不可用')
    }
    if (!response.body) {
      notifyError(new ApiError('会话事件流不可用', response.status, String(response.status), null))
      unlink()
      if (attempts >= maxReconnects) {
        return closeInfo(false, attempts, false, '连接重试已用尽')
      }
      attempts += 1
      const delay = delayFor(attempts)
      try {
        handlers.onReconnect?.(attempts, delay)
      } catch (callbackError) {
        noteConversationHandlerError(callbackError, 'conversationOnReconnect')
      }
      const waited = await waitConversationDelay(delay, external, options.sleep)
      if (!waited) {
        return closeInfo(false, attempts, false, '连接已取消', true)
      }
      continue
    }

    try {
      handlers.onOpen?.()
    } catch (error) {
      noteConversationHandlerError(error, 'conversationOnOpen')
    }

    const reader = response.body.getReader()
    const decoder = new TextDecoder('utf-8')
    const parser = new SseChunkParser()
    let archiveHighSeq = conversationHighSeqHeaderOf(response)
    let maxSeenSeq: string | null = archiveHighSeq
    const rememberSeenSeq = (seq: string | null): void => {
      if (seq === null) {
        return
      }
      if (maxSeenSeq === null || compareSeq(seq, maxSeenSeq) > 0) {
        maxSeenSeq = seq
      }
    }
    let timedOutStage: 'first-frame' | 'idle' | null = null
    let firstFrameTimer: ReturnType<typeof setTimeout> | null = setTimeout(() => {
      firstFrameTimer = null
      timedOutStage = 'first-frame'
      controller.abort()
    }, firstFrameTimeoutMs)
    let idleTimer: ReturnType<typeof setTimeout> | null = null
    const clearFirstFrame = (): void => {
      if (firstFrameTimer !== null) {
        clearTimeout(firstFrameTimer)
        firstFrameTimer = null
      }
    }
    const resetIdle = (): void => {
      if (idleTimer !== null) {
        clearTimeout(idleTimer)
      }
      idleTimer = setTimeout(() => {
        timedOutStage = 'idle'
        controller.abort()
      }, idleTimeoutMs)
    }
    let invalidFrameSeen = false
    const consumePayload = (payload: string): boolean => {
      const decoded = decodeConversationDeltaPayload(payload)
      resetIdle()
      clearFirstFrame()
      if (decoded.kind === 'ignored') {
        // 合法 keepalive（heartbeat/空注释/[DONE]）刷新超时计时器，但不交付 Delta/不推进游标/不进入执行链。
        return false
      }
      if (decoded.kind === 'invalid') {
        invalidFrameSeen = true
        try {
          handlers.onInvalidFrame?.(decoded.reason, payload)
        } catch (error) {
          noteConversationHandlerError(error, 'conversationOnInvalidFrame')
        }
        return true
      }
      if (decoded.kind === 'control') {
        if (archiveHighSeq === null) {
          archiveHighSeq = decoded.highSeq
        }
        rememberSeenSeq(decoded.highSeq)
        return false
      }
      const delta = decoded.delta
      if (delta.conversationId !== conversationId) {
        invalidFrameSeen = true
        try {
          handlers.onInvalidFrame?.('conversation_mismatch', payload)
        } catch (error) {
          noteConversationHandlerError(error, 'conversationOnInvalidFrame')
        }
        return true
      }
      const deltaSeqText = conversationSeqText(delta.eventSeq)
      const deltaSource: ConversationDeltaSource = archiveHighSeq !== null
        && deltaSeqText !== null
        && BigInt(deltaSeqText) > BigInt(archiveHighSeq)
        ? 'live'
        : 'archive'
      let accepted: boolean | void = true
      try {
        accepted = handlers.onDelta?.(delta, {
          source: deltaSource,
          archiveHighSeq
        })
      } catch (error) {
        noteConversationHandlerError(error, 'conversationOnDelta')
        accepted = false
      }
      const seq = conversationSeqText(delta.eventSeq)
      if (accepted !== false && seq !== null && seq === nextSeqText(cursorNow())) {
        internalCursor = seq
      }
      rememberSeenSeq(seq)
      if (delta.kind === 'terminal' || delta.kind === 'done' || delta.payload.terminal === true) {
        const expectedRun = expectedRunIdNow()
        const expectedVersion = expectedVersionNow()
        const versionMismatch = expectedVersion !== undefined
          && (conversationSeqText(expectedVersion) !== null && conversationSeqText(delta.version) !== null
            ? conversationSeqText(expectedVersion) !== conversationSeqText(delta.version)
            : String(expectedVersion) !== String(delta.version))
        const staleByRun = expectedRun !== undefined && delta.runId !== expectedRun
        const staleByHigherSeq = seq !== null && maxSeenSeq !== null && compareSeq(seq, maxSeenSeq) < 0
        const staleTerminal = versionMismatch || staleByRun || staleByHigherSeq
        if (!staleTerminal) {
          terminalSeen = true
        }
      }
      return terminalSeen
    }

    let reachedEof = false
    try {
      for (;;) {
        if (controller.signal.aborted && !timedOutStage) {
          break
        }
        const { done, value } = await reader.read()
        if (done) {
          reachedEof = true
          break
        }
        if (controller.signal.aborted) {
          break
        }
        const text = decoder.decode(value, { stream: true })
        for (const payload of parser.push(text)) {
          if (consumePayload(payload)) {
            break
          }
        }
        if (terminalSeen || invalidFrameSeen) {
          break
        }
      }
      if (!controller.signal.aborted && !invalidFrameSeen) {
        const tail = decoder.decode()
        if (tail) {
          for (const payload of parser.push(tail)) {
            if (consumePayload(payload)) {
              break
            }
          }
        }
        if (!terminalSeen && !invalidFrameSeen) {
          for (const payload of parser.flush()) {
            if (consumePayload(payload)) {
              break
            }
          }
        }
      }
    } catch (error) {
      if (!controller.signal.aborted) {
        logCaughtError(error, 'api/sse.ts:conversationStreamRead')
      }
    } finally {
      clearFirstFrame()
      if (idleTimer !== null) {
        clearTimeout(idleTimer)
      }
      if (!reachedEof && !controller.signal.aborted) {
        try {
          await reader.cancel()
        } catch (error) {
          logCaughtError(error, 'api/sse.ts:conversationStreamCancel')
        }
      }
      try {
        reader.releaseLock()
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:conversationStreamRelease')
      }
      unlink()
    }

    if (invalidFrameSeen) {
      return closeInfo(false, attempts, false, '非法会话事件帧', false, undefined, true)
    }
    if (terminalSeen) {
      return closeInfo(true, attempts, false)
    }
    if (external?.aborted) {
      return closeInfo(false, attempts, false, '连接已取消', true)
    }
    if (timedOutStage !== null) {
      notifyError(new ApiError(
        timedOutStage === 'first-frame' ? '首帧超时' : '帧间静默超时',
        0,
        timedOutStage === 'first-frame' ? SSE_TIMEOUT_CODES.firstFrame : 'CONVERSATION_IDLE_TIMEOUT',
        null
      ))
    }
    if (reachedEof && timedOutStage === null) {
      try {
        handlers.onResnapshotRequired?.('STREAM_EOF')
      } catch (callbackError) {
        noteConversationHandlerError(callbackError, 'conversationOnResnapshotRequired')
      }
      return closeInfo(false, attempts, false, '会话事件流需重新同步', false, 'STREAM_EOF')
    }
    if (attempts >= maxReconnects) {
      return closeInfo(false, attempts, false, timedOutStage === 'idle' ? '帧间静默超时' : '连接重试已用尽')
    }
    attempts += 1
    const delay = delayFor(attempts)
    try {
      handlers.onReconnect?.(attempts, delay)
    } catch (callbackError) {
      noteConversationHandlerError(callbackError, 'conversationOnReconnect')
    }
    const waited = await waitConversationDelay(delay, external, options.sleep)
    if (!waited) {
      return closeInfo(false, attempts, false, '连接已取消', true)
    }
  }
}

/** 兼容别名：会话事件连接。 */
export const openConversationStream = streamConversationEvents
export const streamConversation = streamConversationEvents
