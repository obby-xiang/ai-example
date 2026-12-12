/**
 * SSE 通道（规格 §2「SSE 进度通道」/ §3 帧契约）。
 *
 * 两个通道形态不同，必须分开实现：
 * 1. `POST /api/ai/chat`：**POST + text/event-stream**，EventSource 只支持 GET，
 *    因此这里用 fetch + ReadableStream 自解 SSE 帧；
 * 2. `GET /api/ai/events/{runId}`：**GET**，是 ADR-5 的 reattach 通道。两条通道都必须带
 *    租户/用户身份头（Task 4），因此都走裸 `fetch` + `ReadableStream` 自解 SSE 帧 ——
 *    原生 `EventSource` 不能设请求头，无法满足身份契约。
 *
 * 完成帧校验（规格 §3）：流正常收尾前必须出现过 `done` 或 `error` 终帧；
 * 缺终帧一律判**断流**，先尝试 reattach（有 runId 时），仍失败则按 ADR-6 提示。
 *
 * 帧解析口径：后端用无名 SSE 事件，data 是 JSON 对象且带 `type` 字段
 * （SseChatEmitter#emit），所以两种通道共用同一个帧解析器。
 */

import { defaultTo, endsWith, isEmpty, isBoolean, isObjectLike, isString, join, replace, split, startsWith, toLower, toUpper, trim } from 'lodash'
import { ApiError, FRONTEND_ERROR_CODES } from './http'
import { acceptLanguage } from '@/locales'
import { translate } from '@/composables/useCopy'
import { identityHeaders } from '@/utils/ai-identity'
import { logCaughtError } from '@/utils/log-caught-error'
import { toSafeEpochMs } from '@/utils/safe-time'
import { frameSeq, isTerminalFrame, maxSeq, toSseFrame } from '@/types/sse'
import type { SseDoneFrame, SseErrorFrame, SseFrame } from '@/types/sse'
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

/**
 * 断流后自动重挂的最大次数（4 次 / 1·2·4·8s + jitter）。
 *
 * 2 次（1s/2s）在"代理重建 + 后端跨实例续跑（数秒级）"的现实里偏少：两次退避合计 3s，
 * 常常在"续跑还没就绪"时就把重挂额度用完。
 */
export const DEFAULT_MAX_RECONNECTS = 4

/** 首次重连等待（后续指数退避 1/2/4/8s，叠加 ±25% 抖动）。 */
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
 * reattach **建连**（`onopen` 之前）的看门狗上限。
 *
 * 为什么不能复用 `DEFAULT_IDLE_TIMEOUT_MS`：帧间静默是"连上了但没数据"，建连超时是"根本没连上"
 * —— 后者判死的证据更强（reattach 是 GET + SseEmitter，响应头应立即 commit，且后端有心跳），
 * 预算理应显著更短。取值依据：
 * - 取 15s：一次 TCP/TLS 握手 + 代理首包 + 服务端排队都要放得下，把"活但慢的连接被误判为死"
 *   的假阳性压到最低；
 * - 建连预算按**每条连接**计（15s），不与重挂次数相乘后对比帧间静默：重挂 4 次时整段
 *   reattach 的最坏耗时 = 5×15 + (1+2+4+8) = 90s（抖动再乘 ≤1.25）—— 这是"断流后的恢复窗口"，
 *   与 `DEFAULT_IDLE_TIMEOUT_MS`（45s，单条流的无进展判据）是**两个维度**，不构成矛盾；
 * - 远小于 `api/http.ts` 的 axios 单请求上限（60s）与后端前端工具挂起上限（120s）⇒
 *   前端先失败、先复位 `loading`、先出提示，不再沉默到后端超时才收尾。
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
  /**
   * reattach 通道（DC-14 T6）：带 `lastSeq` 时服务端只补发 `seq > lastSeq` 的帧
   * （孤儿过滤）—— 长轮次的重挂代价从"整轮全部帧"降到"差量"。
   */
  events: (runId: string, lastSeq?: string): string =>
    lastSeq === undefined
      ? `/api/ai/events/${encodeURIComponent(runId)}`
      : `/api/ai/events/${encodeURIComponent(runId)}?lastSeq=${lastSeq}`,
  /**
   * M08：同路径的**轻量探测**（`?probe=1` + JSON）—— 服务端只读状态，
   * 不建 SseEmitter、不回放、不 `touchActiveRun`。
   *
   * 为什么不能复用 `events`：正式端点被探测一次就产生一次真实订阅（订阅 + 回放 + 续期），
   * 真机 trace 里因此是"5 条 EventSource + 5 条 probe fetch"。
   */
  eventsProbe: (runId: string): string => `/api/ai/events/${encodeURIComponent(runId)}?probe=1`
} as const

/**
 * 重挂探测得到的"准备中"事实（后端 202 + `preparing=true`）。
 */
export interface PreparingProbe {
  runId: string
  /**
   * 服务端钟的真实已用毫秒（只用于内部恢复计时与对账，不是进度百分比或独立阶段展示）。
   * 缺失/非法 = null（未知保持未知，不伪造 0）。
   */
  elapsedMs: number | null
  /** 后端建议的下一次重试间隔（毫秒；缺省 = null，调用方自行决定）。 */
  retryAfterMs: number | null
}

/**
 * 重挂探测结果（只读状态，不消费响应体里的流）。
 */
export interface ReattachProbe extends AuthoritativeTerminalFacts {
  /** HTTP 状态；0 = 请求未到达 */
  status: number
  /** 202 且 `preparing=true` 时非 null */
  preparing: PreparingProbe | null
}

/**
 * Task 3：**归档裁剪的唯一事实源**（不可完整恢复的中性缺口）。
 *
 * <h2>为什么不能再自己推断</h2>
 * 旧口径用"续收首帧 `seq > 锚点 + 1`"推断归档窗口裁掉了中间帧。生产允许**多实例**发号
 * （每 run 唯一、单调、允许跳号，不要求 +1 连续）——正常跳号会被这条推断误报成"不可完整恢复"。
 * 缺帧只能由**后端明确告知**，前端不得猜测；心跳/帧序与这条判定无关。
 *
 * <h2>契约（Task 2）</h2>
 * reattach（`GET /api/ai/events/{runId}`）的**响应头**携带明确截断状态：
 * `archive-trimmed: true` + `archive-from: <seq>` + `archive-to: <seq>`（区间含端点；
 * from/to 缺失 = 区间不可知）。响应头只在"确实被归档窗口裁掉"时出现。
 *
 * <h2>唯一适配点</h2>
 * 读取口 = {@link archiveTrimSignalOfHeaders}，交付口 = `SseFrameHandlers.onArchiveTrim`
 * （每条 reattach 连接最多一次）。后端若调整头名/取值，只改这里的 {@link ARCHIVE_TRIM_HEADERS}
 * 与解析，store 不需要动。不得回到按帧序号推断。
 */
export interface ArchiveTrimSignal {
  /** 缺口起始序号（含）；null = 不可知 */
  fromSeq: number | null
  /** 缺口结束序号（含）；null = 不可知 */
  toSeq: number | null
}

/** 归档截断响应头（Task 2 契约；大小写不敏感）。 */
export const ARCHIVE_TRIM_HEADERS = {
  trimmed: 'archive-trimmed',
  from: 'archive-from',
  to: 'archive-to'
} as const

/** 读一组响应头；没有明确截断标记 ⇒ null（未知/非法值一律不猜）。 */
export function archiveTrimSignalOfHeaders(headers: Headers | null | undefined): ArchiveTrimSignal | null {
  if (!headers) {
    return null
  }
  const pick = (name: string): string | null => headers.get(name)
  const trimmed = toLower(trim(pick(ARCHIVE_TRIM_HEADERS.trimmed) ?? ''))
  if (trimmed !== 'true' && trimmed !== '1') {
    return null
  }
  const seqOf = (name: string): number | null => {
    const raw = trim(pick(name) ?? '')
    if (!/^\d+$/.test(raw)) {
      return null
    }
    return Number(raw)
  }
  return { fromSeq: seqOf(ARCHIVE_TRIM_HEADERS.from), toSeq: seqOf(ARCHIVE_TRIM_HEADERS.to) }
}

/** 帧回调集合。 */
export interface SseFrameHandlers {
  /** 每收到一帧调用一次（含心跳） */
  onFrame?: (frame: SseFrame) => void
  /** 连接建立（含 reattach 重连成功） */
  onOpen?: () => void
  /** 收到终帧 done/error */
  onTerminal?: (frame: SseDoneFrame | SseErrorFrame) => void
  /** 流关闭（terminal=false 表示断流） */
  onClose?: (info: StreamCloseInfo) => void
  /**
   * 重连公告：**只在确实要开新连接时**发出（C1 —— 排期在断流当刻开始，但探测命中 202/404
   * 会把它撤销，届时一条公告都不发）。`delayMs` 保留为"本次排期用掉的等待"，文案已改为
   * 无倒计时表述（"正在第 N 次重连"），不再对用户承诺未来时。
   */
  onReconnect?: (attempt: number, delayMs: number) => void
  /** 连接层面或处理器回调的错误（HTTP 非 2xx、网络异常、回调异常） */
  onError?: (error: ApiError) => void
  /**
   * 重挂命中了"已 start、快照未建"（HTTP 202 + `preparing=true`）。
   * 不是错误；准备中事实仅供内部恢复对账，由有界自动恢复接管，耗尽后进入统一恢复条。
   */
  onPreparing?: (probe: PreparingProbe) => void
  /** 任一连接或探测确认该 runId 在服务端不存在（404）——调用方应封口镜像里的在途轮。 */
  onUnavailable?: () => void
  /**
   * Task 3：reattach 响应头携带**后端明确**的归档裁剪状态（见 {@link ArchiveTrimSignal}）。
   * 每条连接最多回调一次；没有头 ⇒ 不回调（正常跳号不报缺口）。
   */
  onArchiveTrim?: (signal: ArchiveTrimSignal) => void
}

/** 流选项。 */
export interface SseStreamOptions {
  /** 外部取消（用户点"停止"）：abort 后不再重连 */
  signal?: AbortSignal
  /**
   * 退避抖动源（默认 `Math.random`）：只给测试注入固定值用 —— 生产不要传。
   * 传了也不会改变退避的"基数 × 2^n ± 25%"口径，只改变抽到的那个点。
   */
  random?: () => number
  /**
   * reattach 专用（DC-14 T6）：前端已收到的最大帧序号（Long 十进制字符串身份）——
   * 服务端据此只补发增量。不传 = 全量回放。
   */
  lastSeq?: string
  /** 快照或剩余待决卡证明本轮仍 park；旧请求帧不会因增量回放再次送达。 */
  awaitingInput?: boolean
}

interface StreamState {
  runId: string | null
  terminal: boolean
  terminalFacts: AuthoritativeTerminalFacts | null
  lastFrame: SseFrame | null
  reconnects: number
  /** 已收到的最大帧序号（T6：重挂时回传，服务端只补增量；十进制字符串身份）。 */
  lastSeq: string | null
  /**
   * 本连接收到挂起类请求帧，或调用方已由快照/剩余待决卡确认本轮仍 park。
   *
   * 挂起即断：服务端在这类帧之后**主动完成订阅**（流派 B），
   * 因此"连接关闭"在这里是**正常收尾**而不是断流 —— 既不自动重连（否则挂起期
   * 又挂一条连接、还白占 2s 心跳），也不交给调用方按断流提示。重连只由用户决策后的
   * 显式路径触发（`stores/ai.ts` 决策成功后带 lastSeq 重连）。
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
    lastSeq: null,
    awaitsInput: false
  }
}

function isTerminalSnapshotStatus(status: string | null | undefined): boolean {
  const normalized = toUpper(status ?? '')
  return normalized === 'DONE' || normalized === 'FAILED' || normalized === 'CANCELLED' || normalized === 'REJECTED'
}

function terminalFactsOfProbe(probe: ReattachProbe): AuthoritativeTerminalFacts {
  return {
    snapshotStatus: probe.runStatus ?? probe.snapshotStatus ?? null,
    runStatus: probe.runStatus ?? null,
    code: probe.code ?? null,
    message: probe.message ?? null,
    transcriptDegraded: probe.transcriptDegraded,
    historyComplete: probe.historyComplete,
    unconfirmed: probe.unconfirmed,
    cancelled: probe.cancelled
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
   * 不更新 lastSeq / lastFrame，不投递 `onFrame`，更不触发 `onTerminal`。
   *
   * <p>为什么必须在逐帧投递前判定：若等整块消费完再判终态（`for (const payload of parser.push(text))`
   * 循环之后才 `break`），同一 TCP 块里跟在 `done` 后面的迟到帧仍会逐帧投递给 `onFrame`，
   * 调用方据此写 parts / 新建工具卡 / 改卡状态（违反蓝本 §2.1 S-12「帧不入 parts、不改卡状态、
   * 不进镜像」）。
   *
   * <p>闸门放在本函数顶部而不是三个循环体内：主读循环、流尾 `decoder.decode()` 冲刷、
   * `parser.flush()` 残余块、以及 reattach 通道的 `onmessage` 都只经这一个投递口 ——
   * 一处判定即覆盖全部到达路径（双通道 / 重挂回放同样受约束）。
   */
  if (state.terminal) {
    return
  }
  /**
   * 单连接单轮次（帧归属闸）：一条 SSE 连接只承载一轮（`streamChat` 的 POST 与 `reattach`
   * 的 GET 都是按 runId 建连）。若服务端/代理异常地把**另一轮**的帧混进同一连接，
   * 这里整帧丢弃 —— 否则异轮的 `start` 会把 `state.runId` 改写成别人（断流后重挂到错的轮次），
   * 异轮的 `done` 会把本轮判成终态、提前收流，业务帧则会写进本轮的 parts（串轮）。
   *
   * 判据：本轮 runId 已确立（`start` 已到或 `reattach` 入参）、帧自带 runId 且不等。
   * 帧不带 runId（旧帧 / 心跳）与尚未确立 runId 的窗口一律照收，保持既有兼容口径。
   */
  const incomingRunId = (frame as { runId?: unknown }).runId
  if (state.runId !== null && isString(incomingRunId) && !isObjectLike(incomingRunId) && incomingRunId !== state.runId) {
    return
  }
  state.lastFrame = frame
  const seq = frameSeq(frame)
  if (seq !== null) {
    state.lastSeq = maxSeq(state.lastSeq, seq)
  }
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
  return new ApiError(message, response.status, code, body)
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
 * 重挂前的**准备中探测**（一次 GET，不建立长期消费）。
 *
 * <p>为什么不能直接用 EventSource：`GET /api/ai/events/{runId}` 在"已 start、快照未建"窗口
 * 返回 **202 + JSON**（`{preparing:true, elapsedMs, retryAfterMs, ...}`），而 EventSource 只能
 * 把非 200 当 `onerror`，读不到响应体。因此这里用裸 `fetch` 探一次状态。
 *
 * <p><b>M08：探测走 `?probe=1` 并声明 `Accept: application/json`</b>（{@link SSE_PATHS#eventsProbe}）。
 * 修复前这里打的是正式端点、声明 `text/event-stream`，服务端于是照常建订阅、回放归档、
 * `touchActiveRun` 续期 —— "只想看看状态"的探测产生了一次真实订阅（真机 trace 的 10 个请求里
 * 一半是它）。探测端点只读状态，因此这条路径不再占用任何真实连接。
 *
 * <ul>
 * <li>202 + `preparing=true` ⇒ 返回准备中事实（供内部恢复计时与对账，由有界自动恢复接管，耗尽后进入统一恢复条）；</li>
 * <li>200 + `ready=true` ⇒ 快照已建/归档有终帧，立即 cancel 这条请求（调用方会走正式的 EventSource 重挂）；</li>
 * <li>404 / 503（`degraded`）等原样返回，由调用方决定封口或按时重试。</li>
 * </ul>
 * 本函数**不**消费流，也不自行重试。普通世代与已排退避并行；挂起或末代收尾前必须等待这一次有界结果。
 */
export async function probeReattach(runId: string, signal?: AbortSignal): Promise<ReattachProbe> {
  const controller = new AbortController()
  const unlink = linkAbort(signal, controller)
  const timer = setTimeout(() => controller.abort(), DEFAULT_CONNECT_TIMEOUT_MS)
  try {
    const response = await fetch(SSE_PATHS.eventsProbe(runId), {
      method: 'GET',
      headers: { Accept: 'application/json', 'Accept-Language': acceptLanguage(), ...identityHeaders() },
      cache: 'no-store',
      signal: controller.signal
    })
    if (response.status === 202) {
      let body: unknown = null
      try {
        body = await response.json()
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:719')
        body = null
      }
      if (isObjectLike(body) && defaultTo((body as { preparing?: boolean }).preparing, false)) {
        const candidate = body as { runId?: unknown; elapsedMs?: unknown; retryAfterMs?: unknown }
        const elapsedMs = toSafeEpochMs(candidate.elapsedMs as number | string | null | undefined)
        const retryAfterMs = toSafeEpochMs(candidate.retryAfterMs as number | string | null | undefined)
        return {
          status: response.status,
          preparing: {
            runId: isString(candidate.runId) && !isObjectLike(candidate.runId) && !isEmpty(candidate.runId) ? candidate.runId : runId,
            elapsedMs: elapsedMs !== null ? Math.max(0, elapsedMs) : null,
            retryAfterMs: retryAfterMs !== null ? Math.max(0, retryAfterMs) : null
          }
        }
      }
      return { status: response.status, preparing: null }
    }
    // 200 = 就绪（`ready=true` 的轻量 JSON）：读 `status` 判 park（SUSPENDED ⇒ 服务端会 park 收流）。
    // `jsonReadSucceeded` 只在 `await response.json()` 成功后置真：成功消费的 body 已被锁定，
    // 再 cancel 会稳定抛 `TypeError: Cannot cancel a locked stream`；非 JSON 与 JSON 解析失败
    // 都保留原有的收流尝试（解析失败时 body 可能已锁，由下面的既有 try/catch 记录并忽略）。
    // 非 JSON 应答（中间层 / 旧端点 / 无 content-type）一律按 "未证明 park" 处理 ——
    // 绝不为了一个可选判据去读一条可能是事件流的响应体。
    let terminalFacts: AuthoritativeTerminalFacts = {}
    let jsonReadSucceeded = false
    const contentType = response.headers.get('content-type') ?? ''
    if (contentType.includes('application/json')) {
      try {
        const body = await response.json() as Record<string, unknown> | null
        jsonReadSucceeded = true
        if (isObjectLike(body)) {
          const payload = body as Record<string, unknown>
          const text = (key: string): string | null => isString(payload[key]) && !isObjectLike(payload[key]) && !isEmpty(payload[key]) ? payload[key] as string : null
          const flag = (key: string): boolean | undefined => isBoolean(payload[key]) ? payload[key] as boolean : undefined
          terminalFacts = {
            snapshotStatus: text('status'),
            runStatus: text('runStatus'),
            code: text('code'),
            message: isString(payload.message) && !isObjectLike(payload.message) ? payload.message : null,
            transcriptDegraded: flag('transcriptDegraded'),
            historyComplete: flag('historyComplete'),
            unconfirmed: flag('unconfirmed'),
            cancelled: flag('cancelled')
          }
        }
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:750')
        terminalFacts = {}
      }
    }
    if (!jsonReadSucceeded) {
      try {
        await response.body?.cancel()
      } catch (error) {
        logCaughtError(error, 'api/sse.ts:756')
        // 已关闭 / 不可取消：忽略
      }
    }
    return { status: response.status, preparing: null, ...terminalFacts }
  } catch (error) {
    logCaughtError(error, 'api/sse.ts:760')
    return { status: 0, preparing: null }
  } finally {
    unlink()
    clearTimeout(timer)
  }
}

/**
 * 带身份头的 GET 流（Task 4）：reattach 通道不能用原生 `EventSource` —— 它**不能设请求头**，
 * 新后端按 `X-Tenant-Id` / `X-User-Id` 建身份上下文（缺失即拒绝），故这里改用 `fetch` +
 * `ReadableStream` 自解 SSE 帧，语义与既有 EventSource 口径一一对应：
 * `onopen` = 响应 2xx 且拿到流；`onmessage` = 一个 data 载荷；`onerror` = 连接失败/干净 EOF。
 *
 * <p>`close()` 是"本端主动收流"（看门狗/退避/终帧）：置 closed 后 abort，且**不再**回调
 * `onFailure` —— 否则主动收流会被误报成断流，退避路径会重复排期。
 */
interface LiveStream {
  close(): void
}

function openLiveStream(
  path: string,
  handlers: {
    onOpen: (headers: Headers) => void
    onData: (payload: string) => void
    onFailure: (reason: string, httpStatus?: number) => void
  }
): LiveStream {
  const controller = new AbortController()
  let closed = false
  const close = (): void => {
    if (closed) {
      return
    }
    closed = true
    try {
      controller.abort()
    } catch (error) {
      logCaughtError(error, 'api/sse.ts:798')
      // 已中止/不可中止：忽略
    }
  }
  void (async (): Promise<void> => {
    try {
      const response = await fetch(path, {
        method: 'GET',
        headers: {
          Accept: 'text/event-stream',
          'Accept-Language': acceptLanguage(),
          ...identityHeaders()
        },
        cache: 'no-store',
        signal: controller.signal
      })
      if (closed) {
        try {
          await response.body?.cancel()
        } catch (error) {
          logCaughtError(error, 'api/sse.ts:817')
          // 已关闭：忽略
        }
        return
      }
      if (!response.ok) {
        // 用户可见原因保持既有口径（技术细节/HTTP 码不上屏）。
        handlers.onFailure('重挂连接中断', response.status)
        return
      }
      /**
       * **不能对 202 / 非事件流响应伪造 `onOpen`**。
       *
       * <p>后端在"已 start、快照未建"窗口对 `GET /api/ai/events/{runId}` 回
       * **202 + application/json `{preparing:true,...}`**；这种响应不是事件流，不能当作已连接。
       * 判定链保持：连接未成立 ⇒ 走 `?probe=1` 探测 ⇒ `onPreparing`。
       * fetch 版必须保持同一条链：这里只报"连接失败"，不置 onOpen/不等同已连接；
       * 探测与"准备中"的对外回调仍由 `reattach` 的 `?probe=1` 路径负责（契约不变）。
       */
      const contentType = toLower(response.headers.get('content-type') ?? '')
      if (response.status === 202 || !contentType.includes('text/event-stream')) {
        try {
          await response.body?.cancel()
        } catch (error) {
          logCaughtError(error, 'api/sse.ts:840')
          // 已关闭/不可取消：忽略
        }
        handlers.onFailure('重挂连接中断')
        return
      }
      handlers.onOpen(response.headers)
      if (!response.body) {
        handlers.onFailure('重挂连接中断')
        return
      }
      const reader = response.body.getReader()
      const decoder = new TextDecoder('utf-8')
      const parser = new SseChunkParser()
      try {
        for (;;) {
          const { done, value } = await reader.read()
          if (closed) {
            return
          }
          if (done) {
            break
          }
          const text = decoder.decode(value, { stream: true })
          for (const payload of parser.push(text)) {
            handlers.onData(payload)
          }
        }
        const tail = decoder.decode()
        if (tail) {
          for (const payload of parser.push(tail)) {
            handlers.onData(payload)
          }
        }
        for (const payload of parser.flush()) {
          handlers.onData(payload)
        }
        if (!closed) {
          handlers.onFailure('重挂连接中断')
        }
      } finally {
        try {
          reader.releaseLock()
        } catch (error) {
          logCaughtError(error, 'api/sse.ts:883')
          // 已在关闭的流上释放：忽略
        }
      }
    } catch (error) {
      if (closed) {
        return
      }
      logCaughtError(error, 'sse:reattach')
      handlers.onFailure('重挂连接中断')
    }
  })()
  return { close }
}

/**
 * 一轮对话：POST /api/ai/chat 并消费 SSE。
 *
 * 断流（未收终帧）时：有 runId → 自动 reattach 重挂；无 runId 或重挂用尽 →
 * 以 terminal=false 收尾，由调用方按 ADR-6 提示。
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
 * 未覆盖项：reattach 通道不读取错误响应体，其 `reason` 文案仍是本地前端字符串。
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
      // 调用方主动中止（停止）既不重挂、也不按断流上报；只有"已经收到过帧"的静默才能带
      // runId 重挂（首帧超时说明连 start 都没有，不能重挂）。
      const reattached = stage === 'idle' && !callerCancelled
        ? await tryReattach(state, handlers, options)
        : { terminal: false, reason }
      return reattached.terminal
        ? finish(state, handlers, true, undefined)
        : finish(state, handlers, false, reattached.reason ?? reason, stage ?? undefined, callerCancelled)
    }
    if (state.awaitsInput) {
      // 挂起即断：卡面请求帧已送达 ⇒ 服务端主动收流，这是**正常收尾**。
      // 不自动重连（挂起期不占连接）；重连由决策成功后的显式路径带 lastSeq 触发。
      return finish(state, handlers, false, '挂起等待（服务端已主动收流，决策后带 lastSeq 重连）')
    }
    const reattached = await tryReattach(state, handlers, options)
    return reattached.terminal
      ? finish(state, handlers, true, undefined)
      : finish(state, handlers, false, reattached.reason ?? result.reason ?? '未收到终帧（断流）')
  } finally {
    unlink()
  }
}

/** 断流后的重挂尝试（无 runId 或未配置重连时直接返回失败事实）。 */
async function tryReattach(
  state: StreamState,
  handlers: SseFrameHandlers,
  options: SseStreamOptions
): Promise<{ terminal: boolean; reason?: string }> {
  if (!state.runId) {
    return { terminal: false, reason: '未收到 start 帧（无 runId 可重挂），判定断流' }
  }
  if (options.signal?.aborted) {
    return { terminal: false, reason: '连接已取消' }
  }
  // 主 /chat 由外层 finish 统一发布一次 onClose；内部 reattach 只返回事实，不重复通知。
  const info = await reattach(state.runId, { ...handlers, onClose: undefined }, options, state)
  return info.terminal ? { terminal: true } : { terminal: false, reason: info.reason ?? '重挂未能收到终帧' }
}

/**
 * reattach：重挂进行中/刚结束的那一轮（GET /api/ai/events/{runId}）。
 *
 * 通道本身不会在连接断开时自动重连，这里实现有界重连以便：限制重连次数、
 * 走指数退避、并在收到终帧或重连耗尽时明确收尾（避免"静默重连"把断流掩盖成挂起）。
 *
 * 两只看门狗（缺一不可）：
 * - **建连看门狗**（`connectTimer`，R-03）：覆盖 `open()` 到 `onopen` 之间的窗口 —— fetch 版
 *   在这段没有任何计时器，连接迟迟不 open 也不 error 时 `settle` 原本无可达路径；
 * - **帧间看门狗**（`idleTimer`）：原有行为，`onopen` / 每帧刷新，静默超过 `idleTimeoutMs` 判断流。
 *
 * 本函数**只 resolve、不 reject**（错误一律经 `onClose` 的 `terminal=false` + `reason` 表达），
 * 调用方的 `finally`（复位 `loading`）因此必然执行。
 */
export async function reattach(
  runId: string,
  handlers: SseFrameHandlers = {},
  options: SseStreamOptions = {},
  existing?: StreamState
): Promise<StreamCloseInfo> {
  const state = existing ?? newState()
  state.runId = runId
  state.awaitsInput ||= defaultTo(options.awaitingInput, false)
  const maxReconnects = DEFAULT_MAX_RECONNECTS
  const random = options.random ?? Math.random
  const idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS

  return await new Promise<StreamCloseInfo>((resolve) => {
    let source: LiveStream | null = null
    let idleTimer: ReturnType<typeof setTimeout> | null = null
    let connectTimer: ReturnType<typeof setTimeout> | null = null
    /** 退避计时器（M08：由 `scheduleReconnect` 记录，`settle` 必须清掉，否则探测命中 202/404 后仍留残留定时器）。 */
    let retryTimer: ReturnType<typeof setTimeout> | null = null
    let attempts = 0
    let settled = false
    let connectionEstablished = false
    /** 本次连接是否已做过 202 准备中探测（每次 open 重置，避免重复探测）。 */
    let probedThisConnection = false
    /** Task 3：归档截断只通报一次（重连拿到同一个头不重复登记）。 */
    let archiveTrimAnnounced = false
    /**
     * 连接世代（I1）：每次 `open()` 递增。探测结果只对"发起它的那一代连接"有效 ——
     * 上一代的慢 202 不得替下一代（或退役后的空窗）做决定。
     */
    let generation = 0

    const clearIdle = (): void => {
      if (idleTimer !== null) {
        clearTimeout(idleTimer)
      }
      idleTimer = null
    }

    /**
     * 清建连看门狗（R-03）。
     *
     * 不变量：任一时刻**只武装一个**看门狗 —— 建连看门狗在 `onopen`（或首个帧）让位给帧间
     * 看门狗，退避期间两个都清（避免上一只残留计时器在退避中途再次 `scheduleReconnect`，
     * 造成次数重复计数 / 双连接）。
     */
    const clearConnect = (): void => {
      if (connectTimer !== null) {
        clearTimeout(connectTimer)
      }
      connectTimer = null
    }

    /** 清退避计时器（`settle` / 重新排期时都要清，保证收尾后不留计时器）。 */
    const clearRetry = (): void => {
      if (retryTimer !== null) {
        clearTimeout(retryTimer)
      }
      retryTimer = null
    }

    const settle = (terminal: boolean, reason?: string): void => {
      if (settled) {
        return
      }
      settled = true
      clearIdle()
      clearConnect()
      clearRetry()
      source?.close()
      source = null
      options.signal?.removeEventListener('abort', onAbort)
      // 调用方主动中止 = 停止的正常收尾（不是传输失败）；终帧已到则仍按终态收口。
      resolve(finish(
        state,
        handlers,
        terminal,
        reason,
        undefined,
        !state.terminal && defaultTo(options.signal?.aborted, false)
      ))
    }

    const onAbort = (): void => {
      settle(state.terminal, '连接已取消')
    }

    const startIdle = (): void => {
      connectionEstablished = true
      clearIdle()
      // 连接已被证明活着（onopen / 收到帧），建连看门狗让位
      clearConnect()
      idleTimer = setTimeout(() => {
        if (state.terminal) {
          settle(true)
          return
        }
        source?.close()
        source = null
        scheduleReconnect('帧间静默超时，判定断流')
      }, idleTimeoutMs)
    }

    /**
     * 建连看门狗（R-03 / 前端篇 B-03）：覆盖 `open()` 之后到 `onopen` 之间的窗口。
     *
     * 修掉的缺陷：fetch 版从 `open()` 到 `onopen` 之间原本**没有任何计时器**，
     * `idleTimer` 只在 `onopen` 里 `startIdle()` 才武装 ⇒ 连接迟迟不 open 也不 error 时
     * （TCP 已建但响应头不 commit / 代理黑洞 / 静默挂起），`settle` 无可达路径，promise 永不
     * settle，调用方（`stores/ai.ts` 的 send / reattachActive / resumeSnapshotStream）的
     * `finally` 不执行 ⇒ `loading` 永不复位、输入区假死。超时后走既有收尾路径
     * （`scheduleReconnect` → 退避重试 → 次数耗尽后 `settle(false, …)` → `onClose` 提示）。
     */
    const startConnect = (): void => {
      clearConnect()
      connectTimer = setTimeout(() => {
        connectTimer = null
        if (settled) {
          return
        }
        if (state.terminal) {
          settle(true)
          return
        }
        source?.close()
        source = null
        scheduleReconnect('重挂连接建立超时（未收到 onopen）')
      }, DEFAULT_CONNECT_TIMEOUT_MS)
    }

    const scheduleReconnect = (reason: string): void => {
      if (settled) {
        return
      }
      // 退避期间不保留任何看门狗：重试由下面的 delay 计时器负责，open() 会重新武装建连看门狗
      clearIdle()
      clearConnect()
      if (options.signal?.aborted) {
        settle(state.terminal, '连接已取消')
        return
      }
      if (state.awaitsInput && connectionEstablished) {
        // 请求帧或权威快照都已确认本轮在等人：服务端收流属正常收尾，不做无意义重连。
        // 后续连接是否允许重连由调用方重新判定；已收到的终帧不会被这个初始状态覆盖。
        settle(false, '挂起等待（服务端已主动收流，决策后带 lastSeq 重连）')
        return
      }
      if (attempts >= maxReconnects) {
        if (!connectionEstablished) {
          state.awaitsInput = false
        }
        settle(state.terminal, `${reason}（重挂已尝试 ${attempts} 次）`)
        return
      }
      attempts += 1
      state.reconnects = attempts
      const attempt = attempts
      const delay = reconnectDelayMs(attempt, random)
      clearRetry()
      retryTimer = setTimeout(() => {
        retryTimer = null
        if (settled || options.signal?.aborted) {
          return
        }
        // C1：`onReconnect` 是**用户通告**，只随"确实要开新连接"发出 ——
        // 排期在断流当刻就已开始，但探测命中 202/404 会把排期连同这句通告一起撤销，
        // 用户因此不会看到一条不会发生的重试（旧行为在 arm 时就通告，notice 会残留）。
        try {
          handlers.onReconnect?.(attempt, delay)
        } catch (error) {
          reportCallbackError(handlers, error, 'onReconnect')
        }
        open()
      }, delay)
    }

    const open = (): void => {
      if (settled || options.signal?.aborted || source !== null) {
        return
      }
      // T6：优先用"本连接已收到的最大序号"（增量重连），退回调用方给的 lastSeq
      const since = state.lastSeq ?? options.lastSeq
      generation += 1
      probedThisConnection = false
      // R-03：看门狗必须在 onopen 之前武装（构造是同步的，首个事件只会在此后的任务里派发，
      // 故此处与构造之间没有可丢失事件的窗口）
      startConnect()
      source = openLiveStream(SSE_PATHS.events(runId, since ?? undefined), {
        onOpen: (headers) => {
          if (settled) {
            return
          }
          // Task 3：归档裁剪只认响应头的明确标记（与帧序号/心跳无关），每条连接最多通报一次。
          if (!archiveTrimAnnounced) {
            const signal = archiveTrimSignalOfHeaders(headers)
            if (signal !== null) {
              archiveTrimAnnounced = true
              handlers.onArchiveTrim?.(signal)
            }
          }
          handlers.onOpen?.()
          startIdle()
        },
        onData: (payload) => {
          if (settled) {
            return
          }
          const frame = parseSseFrame(payload)
          if (!frame) {
            return
          }
          startIdle()
          consumeFrame(frame, state, handlers)
          if (state.terminal) {
            settle(true)
          }
        },
        onFailure: onConnectionLost
      })
    }

    const settleUnavailable = (): void => {
      try {
        handlers.onUnavailable?.()
      } catch (error) {
        reportCallbackError(handlers, error, 'onUnavailable')
      } finally {
        settle(false)
      }
    }

    /**
     * 连接失败/干净收尾（原 `EventSource.onerror` 的等价物）。
     *
     * <p>Task 4 起 reattach 走 `fetch` + `ReadableStream`（原生 `EventSource` 不能设身份头），
     * 失败事件不再带 `event`/`readyState`，其余判定原样保留：终态轮次直接收尾；任何连接的
     * 404 都按不存在收口；其他失败每代连接并行做一次 `?probe=1` 探测，退避照旧先行。
     */
    function onConnectionLost(reason: string, httpStatus?: number): void {
      if (settled) {
        return
      }
      if (state.terminal) {
        // 已终态轮次：后端回放完即关流，干净 EOF 也是正常收尾
        settle(true)
        return
      }
      source?.close()
      source = null
      if (httpStatus === 404) {
        settleUnavailable()
        return
      }
      // 普通世代先排退避，probe 并行补充事实；挂起/末代则等本代唯一一次有界 probe 再按原语义收尾。
      // 结果只在**本世代、本尝试**下才可应用（I1），防止慢探测关掉新连接或把旧状态写到下一代。
      // 已建连后的干净 EOF/丢包同样探测：lastSeq 已越过终帧时不会回放终帧，运行终态由 probe 独立确认。
      if (!probedThisConnection) {
        probedThisConnection = true
        const waitForProbe = (state.awaitsInput && connectionEstablished) || attempts >= maxReconnects
        if (!waitForProbe) {
          scheduleReconnect(reason)
          if (settled) {
            return
          }
        }
        const probeGeneration = generation
        const probeAttempt = attempts
        void probeReattach(runId, options.signal).then((probe) => {
          if (settled || generation !== probeGeneration || attempts !== probeAttempt) {
            // 已收尾 / 世代已换代 / 尝试已推进：本探测结果不得改写当前现场
            return
          }
          if (probe.status === 200 && isTerminalSnapshotStatus(probe.runStatus ?? probe.snapshotStatus)) {
            state.terminalFacts = terminalFactsOfProbe(probe)
            settle(true)
            return
          }
          if (probe.preparing) {
            try {
              handlers.onPreparing?.(probe.preparing)
            } catch (error) {
              reportCallbackError(handlers, error, 'onPreparing')
            }
            settle(false, '准备中（快照未建，可重试）')
            return
          }
          if (probe.status === 404) {
            settleUnavailable()
            return
          }
          if (waitForProbe) {
            // 挂起/末代只是推迟原收尾等这一次有界事实；非终态仍按各自原语义结束。
            scheduleReconnect(reason)
          }
          // 其余世代：RUNNING/SUSPENDED / 5xx / 网络失败不影响已排退避。
        })
        return
      }
      scheduleReconnect(reason)
    }

    if (options.signal?.aborted) {
      settle(false, '连接已取消')
      return
    }
    options.signal?.addEventListener('abort', onAbort, { once: true })
    open()
  })
}
