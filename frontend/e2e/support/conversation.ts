/**
 * B6/B7 会话级协议公共层（e2e 专用）：
 * - 裸 JSON：snapshot / events / feedback / DELETE session / confirm v2；
 * - ConversationDelta → 语义帧适配（仅还原旧帧字段名，供既有断言读取）；
 * - 会话事件 SSE 流读取（heartbeat 忽略、terminal 收口、X-High-Seq）；
 * - 既有 current-run 调用形状到 canonical Snapshot 的投影（含 pending 详情回填）。
 */
import { aiFetch } from './ai-identity'

export type WireLong = string | number

export interface ConversationViewPart {
  partId: string
  kind: string
  payload: string
  open?: boolean
  closed?: boolean
}

export interface ConversationViewMessage {
  messageId: string
  role: string
  status?: string
  parts?: ConversationViewPart[]
  metadata?: Record<string, unknown>
}

export interface ConversationPendingCard {
  cardId: string
  type?: string
  runId?: string
  turnId?: string
  schemaVersion?: number
  version: WireLong
  status?: string
  decision?: string | null
  toolCallId?: string
  createdAtMs?: WireLong
}

export interface ConversationSnapshot {
  conversationId: string
  version: WireLong
  coveredSeq: WireLong
  activeRunId: string | null
  runStatus: string
  messages: ConversationViewMessage[]
  pendingCards: ConversationPendingCard[]
}

export interface ConversationDelta {
  conversationId: string
  version: WireLong
  eventSeq: WireLong
  runId: string
  kind: string
  payload: Record<string, unknown>
  messageId?: string | null
  partId?: string | null
  open?: boolean | null
  closed?: boolean | null
  replay?: string | null
}

export interface ConversationReplayPage {
  status: string
  events: ConversationDelta[]
  highSeq: WireLong
  lowSeq: WireLong
}

export interface SemanticFrame {
  type: string
  seq?: string
  runId?: string
  [key: string]: unknown
}

export interface RawHttpResult<T = unknown> {
  status: number
  headers: Record<string, string>
  text: string
  body: T | null
}

export function defaultApiBase(): string {
  return process.env.E2E_API_BASE ?? `http://127.0.0.1:${process.env.E2E_BACKEND_PORT ?? '18330'}`
}

export function asLongText(value: unknown, fallback = '0'): string {
  if (typeof value === 'string' && /^\d+$/.test(value)) {
    try {
      return BigInt(value).toString()
    } catch {
      return fallback
    }
  }
  if (typeof value === 'number' && Number.isFinite(value) && Number.isInteger(value) && value >= 0) {
    return String(value)
  }
  return fallback
}

export function asLongNumber(value: unknown, fallback = 0): number {
  const text = asLongText(value, '')
  return text === '' ? fallback : Number(text)
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function strictDecimalText(
  value: unknown,
  label: string,
  options: { positive?: boolean } = {}
): string {
  let text: string
  if (typeof value === 'string' && /^\d+$/.test(value)) {
    text = BigInt(value).toString()
  } else if (typeof value === 'number' && Number.isSafeInteger(value) && value >= 0) {
    text = String(value)
  } else {
    throw new Error(`${label} 必须是合法的非负十进制整数/整数，实得 ${JSON.stringify(value)}`)
  }
  if (options.positive === true && BigInt(text) <= 0n) {
    throw new Error(`${label} 必须是正整数，实得 ${text}`)
  }
  return text
}

/** 与前端 `CONVERSATION_MESSAGE_SCOPED_KINDS` / `CONVERSATION_KNOWN_KINDS` 同闭集。 */
const MESSAGE_SCOPED_KINDS = new Set([
  'message_start', 'message_delta', 'message_end',
  'part_start', 'part_delta', 'part_end',
  'text_delta', 'reasoning_delta',
  'tool_call', 'tool_result', 'tool_start',
  'delta', 'replay'
])

const KNOWN_CONVERSATION_KINDS = new Set([
  ...MESSAGE_SCOPED_KINDS,
  'start', 'context', 'confirm_request', 'confirm_decision',
  'frontend_tool_request', 'frontend_tool_result', 'suspended',
  'heartbeat', 'retry', 'terminal',
  'pending_card', 'card_update', 'card', 'run_switch', 'snapshot'
])

const MESSAGE_SCOPED_FIELDS = ['messageId', 'partId', 'open', 'closed', 'replay'] as const

function validateConversationDelta(
  raw: unknown,
  expectedConversationId: string,
  expectedEventSeq: string
): ConversationDelta {
  if (!isPlainRecord(raw)) {
    throw new Error('会话事件帧必须是 JSON 对象')
  }
  if (typeof raw.conversationId !== 'string' || raw.conversationId === '') {
    throw new Error('会话事件帧缺少非空 conversationId')
  }
  if (raw.conversationId !== expectedConversationId) {
    throw new Error(`会话事件帧 conversationId=${raw.conversationId} 与订阅目标 ${expectedConversationId} 不一致`)
  }
  if (!Object.prototype.hasOwnProperty.call(raw, 'version')) {
    throw new Error('会话事件帧缺少 version')
  }
  strictDecimalText(raw.version, 'version')
  if (!Object.prototype.hasOwnProperty.call(raw, 'eventSeq')) {
    throw new Error('会话事件帧缺少 eventSeq')
  }
  const eventSeq = strictDecimalText(raw.eventSeq, 'eventSeq', { positive: true })
  if (eventSeq !== expectedEventSeq) {
    throw new Error(`会话事件帧 eventSeq 必须严格推进（期望 ${expectedEventSeq}，实得 ${eventSeq}）`)
  }
  if (typeof raw.runId !== 'string' || raw.runId === '') {
    throw new Error('会话事件帧缺少非空 runId')
  }
  if (typeof raw.kind !== 'string' || raw.kind === '') {
    throw new Error('会话事件帧缺少非空 kind')
  }
  if (!KNOWN_CONVERSATION_KINDS.has(raw.kind)) {
    throw new Error(`会话事件帧 kind=${raw.kind} 不在当前 DTO 闭集内`)
  }
  if (!isPlainRecord(raw.payload)) {
    throw new Error('会话事件帧 payload 必须是对象')
  }
  if (raw.kind === 'terminal') {
    const outcome = raw.payload.outcome
    if (typeof outcome !== 'string' || outcome.trim() === '') {
      throw new Error('终态帧（kind=terminal）必须携带非空 payload.outcome')
    }
  }
  if (MESSAGE_SCOPED_KINDS.has(raw.kind)) {
    if (typeof raw.messageId !== 'string' || raw.messageId === '') {
      throw new Error(`消息/part 帧（kind=${raw.kind}）缺少非空 messageId`)
    }
    if (typeof raw.partId !== 'string' || raw.partId === '') {
      throw new Error(`消息/part 帧（kind=${raw.kind}）缺少非空 partId`)
    }
    if (typeof raw.open !== 'boolean') {
      throw new Error(`消息/part 帧（kind=${raw.kind}）open 必须是 boolean`)
    }
    if (typeof raw.closed !== 'boolean') {
      throw new Error(`消息/part 帧（kind=${raw.kind}）closed 必须是 boolean`)
    }
    if (raw.replay !== 'delta' && raw.replay !== 'full') {
      throw new Error(`消息/part 帧（kind=${raw.kind}）replay 必须是 delta/full，实得 ${JSON.stringify(raw.replay)}`)
    }
    if (raw.open && raw.closed) {
      throw new Error(`消息/part 帧（kind=${raw.kind}）不得同时 open=true 且 closed=true`)
    }
  } else {
    for (const field of MESSAGE_SCOPED_FIELDS) {
      if (raw[field] !== undefined && raw[field] !== null) {
        throw new Error(`非消息帧（kind=${raw.kind}）不得携带 ${field}`)
      }
    }
  }
  return raw as unknown as ConversationDelta
}

/** runId 自描述形态 `<conversationId>.<canonical-lowercase-uuid>`：按最后一个 `.` 切分。 */
export function conversationIdOfRunId(runId: string): string {
  const index = runId.lastIndexOf('.')
  return index > 0 ? runId.slice(0, index) : runId
}

function headersToObject(headers: Headers): Record<string, string> {
  const out: Record<string, string> = {}
  headers.forEach((value, key) => {
    out[key.toLowerCase()] = value
  })
  return out
}

export async function rawHttp<T = unknown>(
  base: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  body?: unknown,
  init: { signal?: AbortSignal; headers?: Record<string, string> } = {}
): Promise<RawHttpResult<T>> {
  const headers: Record<string, string> = {
    ...(init.headers ?? {}),
    ...(body === undefined ? {} : { 'content-type': 'application/json' })
  }
  const res = await aiFetch(`${base}${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: init.signal ?? AbortSignal.timeout(60_000)
  })
  const text = await res.text()
  let parsed: unknown = null
  try {
    parsed = JSON.parse(text)
  } catch {
    parsed = null
  }
  return { status: res.status, headers: headersToObject(res.headers), text, body: parsed as T | null }
}

// ── Snapshot / feedback / session purge（裸 JSON） ─────────────────────────────

export async function conversationSnapshotRaw(
  base: string,
  conversationId: string
): Promise<RawHttpResult<ConversationSnapshot>> {
  return rawHttp<ConversationSnapshot>(
    base,
    'GET',
    `/api/ai/conversations/${encodeURIComponent(conversationId)}/snapshot`
  )
}

export async function conversationSnapshot(base: string, conversationId: string): Promise<ConversationSnapshot> {
  const res = await conversationSnapshotRaw(base, conversationId)
  if (res.status !== 200 || res.body === null) {
    throw new Error(`GET /conversations/${conversationId}/snapshot => HTTP ${res.status} ${res.text.slice(0, 300)}`)
  }
  const snapshot = res.body
  return {
    conversationId: String(snapshot.conversationId ?? conversationId),
    version: asLongText(snapshot.version),
    coveredSeq: asLongText(snapshot.coveredSeq),
    activeRunId: snapshot.activeRunId === null || snapshot.activeRunId === undefined
      ? null : String(snapshot.activeRunId),
    runStatus: String(snapshot.runStatus ?? 'IDLE'),
    messages: Array.isArray(snapshot.messages) ? snapshot.messages : [],
    pendingCards: Array.isArray(snapshot.pendingCards) ? snapshot.pendingCards : []
  }
}

export async function conversationFeedbackRaw(base: string, conversationId: string): Promise<RawHttpResult<Record<string, number>>> {
  return rawHttp<Record<string, number>>(
    base,
    'GET',
    `/api/ai/conversations/${encodeURIComponent(conversationId)}/feedback`
  )
}

export async function deleteSessionRaw(base: string, sessionId: string): Promise<RawHttpResult<Record<string, unknown>>> {
  return rawHttp<Record<string, unknown>>(base, 'DELETE', `/api/ai/session/${encodeURIComponent(sessionId)}`)
}

export interface RawEnvelope<T> {
  status: number
  data?: T
  body: unknown
  text: string
}

export async function rawEnvelope<T>(
  base: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  body?: unknown
): Promise<RawEnvelope<T>> {
  const res = await rawHttp(base, method, path, body)
  const envelope = res.body as { success?: boolean; data?: T } | null
  return {
    status: res.status,
    data: envelope?.data,
    body: res.body,
    text: res.text
  }
}

// ── current-run 调用形状 → canonical Snapshot 适配 ─────────────────────────────

export interface LegacyPendingEntry extends Record<string, unknown> {
  toolCallId?: string
  entryStatus?: string
  cardId?: string
  cardVersion?: number
}

export interface LegacyCurrentRun {
  found: boolean
  runId?: string
  snapshotStatus?: string
  pendingEntries: LegacyPendingEntry[]
  unresolvedExternal: string[]
  awaitingExternal: boolean
  archiveMaxSeq?: number
  coveredSeq?: string
  snapshotVersion?: string
  runStatus?: string
  pendingCards: ConversationPendingCard[]
}

async function readPendingDetails(base: string, runId: string): Promise<Array<Record<string, unknown>>> {
  const res = await rawEnvelope<Array<Record<string, unknown>>>(
    base,
    'GET',
    `/api/ai/pending/${encodeURIComponent(runId)}`
  )
  if (res.status !== 200) return []
  return Array.isArray(res.data)
    ? res.data.filter((item): item is Record<string, unknown> => item !== null && typeof item === 'object')
    : []
}

/** 把 canonical Snapshot 投影成既有 `runCurrent` / `currentRun` 调用点所需形状（pending 详情回填 /pending）。 */
export async function legacyCurrentRun(base: string, conversationId: string): Promise<LegacyCurrentRun> {
  const snapshot = await conversationSnapshot(base, conversationId)
  const activeRunId = snapshot.activeRunId !== null && snapshot.activeRunId !== ''
    ? snapshot.activeRunId : undefined
  const runStatus = snapshot.runStatus
  const cards = snapshot.pendingCards
  if (activeRunId === undefined || runStatus === 'IDLE') {
    return {
      found: false,
      pendingEntries: [],
      unresolvedExternal: [],
      awaitingExternal: false,
      coveredSeq: asLongText(snapshot.coveredSeq),
      snapshotVersion: asLongText(snapshot.version),
      runStatus,
      pendingCards: cards
    }
  }
  const activeCards = cards.filter((card) => card.runId === undefined || card.runId === activeRunId)
  const cardByTool = new Map<string, ConversationPendingCard>()
  for (const card of activeCards) {
    if (card.toolCallId !== undefined && card.toolCallId !== '') {
      cardByTool.set(String(card.toolCallId), card)
    }
  }
  const details = await readPendingDetails(base, activeRunId)
  const entries: LegacyPendingEntry[] = []
  const seen = new Set<string>()
  for (const detail of details) {
    const toolCallId = String(detail.toolCallId ?? '')
    if (toolCallId === '') continue
    const card = cardByTool.get(toolCallId)
    seen.add(toolCallId)
    entries.push({
      ...detail,
      entryStatus: detail.status ?? detail.entryStatus,
      cardId: (detail.cardId as string | undefined) ?? card?.cardId,
      cardVersion: (detail.cardVersion as number | undefined) ?? (card ? asLongNumber(card.version, 0) : undefined)
    })
  }
  for (const card of activeCards) {
    const toolCallId = card.toolCallId === undefined ? '' : String(card.toolCallId)
    if (toolCallId === '' || seen.has(toolCallId)) continue
    entries.push({
      toolCallId,
      cardId: card.cardId,
      cardVersion: asLongNumber(card.version, 0),
      entryStatus: card.status,
      kind: card.type
    })
  }
  const unresolvedExternal = entries
    .filter((entry) => String(entry.entryStatus ?? '') === 'PENDING' && String(entry.kind ?? '') !== 'BACKEND')
    .map((entry) => String(entry.toolCallId ?? ''))
    .filter((id) => id !== '')
  return {
    found: true,
    runId: activeRunId,
    snapshotStatus: runStatus,
    runStatus,
    pendingEntries: entries,
    unresolvedExternal,
    awaitingExternal: runStatus === 'SUSPENDED' && unresolvedExternal.length > 0,
    archiveMaxSeq: asLongNumber(snapshot.coveredSeq),
    coveredSeq: asLongText(snapshot.coveredSeq),
    snapshotVersion: asLongText(snapshot.version),
    pendingCards: cards
  }
}

// ── 会话事件回放（分页 / 差量）───────────────────────────────────────────────

export interface ConversationReplayOptions {
  cursor?: WireLong
  limit?: number
  expectedVersion?: WireLong
  expectedRunId?: string
}

export interface ConversationReplayResult {
  httpStatus: number
  status: string
  events: ConversationDelta[]
  highSeq: string
  lowSeq: string
  highSeqHeader: string | null
  pages: number
}

function normalizeCursor(cursor: WireLong | undefined): string {
  if (cursor === undefined) return '0'
  const text = asLongText(cursor, '')
  if (text === '') throw new Error(`cursor 必须是十进制字符串，实得 ${String(cursor)}`)
  return text
}

export function conversationEventsUrl(
  base: string,
  conversationId: string,
  options: ConversationReplayOptions = {}
): string {
  const query = new URLSearchParams()
  query.set('cursor', normalizeCursor(options.cursor))
  if (options.limit !== undefined) query.set('limit', String(options.limit))
  if (options.expectedVersion !== undefined) query.set('expectedVersion', asLongText(options.expectedVersion))
  if (options.expectedRunId !== undefined && options.expectedRunId !== '') {
    query.set('expectedRunId', options.expectedRunId)
  }
  return `${base}/api/ai/conversations/${encodeURIComponent(conversationId)}/events?${query.toString()}`
}

export function conversationStreamUrl(
  base: string,
  conversationId: string,
  options: ConversationReplayOptions = {}
): string {
  const query = new URLSearchParams()
  query.set('cursor', normalizeCursor(options.cursor))
  if (options.limit !== undefined) query.set('limit', String(options.limit))
  if (options.expectedVersion !== undefined) query.set('expectedVersion', asLongText(options.expectedVersion))
  if (options.expectedRunId !== undefined && options.expectedRunId !== '') {
    query.set('expectedRunId', options.expectedRunId)
  }
  return `${base}/api/ai/conversations/${encodeURIComponent(conversationId)}/stream?${query.toString()}`
}

/**
 * 从 cursor 起按 highSeq 分页聚合会话事件，直到非 OK / 空页 / 到达 highSeq。
 * 返回全部 delta（按服务端页序），并保留末页状态与高水位。
 */
export async function conversationReplay(
  base: string,
  conversationId: string,
  options: ConversationReplayOptions = {}
): Promise<ConversationReplayResult> {
  let cursor = normalizeCursor(options.cursor)
  const limit = options.limit ?? 200
  let status = 'UNAVAILABLE'
  let highSeq = cursor
  let lowSeq = '0'
  let highSeqHeader: string | null = null
  let httpStatus = 200
  const events: ConversationDelta[] = []
  let expectedNextEventSeq = (BigInt(cursor) + 1n).toString()
  let pages = 0
  for (let pageIndex = 0; pageIndex < 100; pageIndex += 1) {
    const query = new URLSearchParams()
    query.set('cursor', cursor)
    query.set('limit', String(limit))
    if (options.expectedVersion !== undefined) query.set('expectedVersion', asLongText(options.expectedVersion))
    if (options.expectedRunId !== undefined && options.expectedRunId !== '') {
      query.set('expectedRunId', options.expectedRunId)
    }
    const res = await rawHttp<ConversationReplayPage>(
      base,
      'GET',
      `/api/ai/conversations/${encodeURIComponent(conversationId)}/events?${query.toString()}`
    )
    httpStatus = res.status
    pages += 1
    if (res.headers['x-high-seq'] !== undefined) highSeqHeader = res.headers['x-high-seq']
    if (res.body !== null && typeof res.body === 'object') {
      const page = res.body
      status = String(page.status ?? (res.status === 503 ? 'UNAVAILABLE' : 'UNAVAILABLE'))
      const pageHigh = asLongText(page.highSeq, '')
      if (pageHigh !== '') highSeq = pageHigh
      const pageLow = asLongText(page.lowSeq, '')
      if (pageLow !== '') lowSeq = pageLow
      const pageEvents: unknown[] = Array.isArray(page.events) ? page.events : []
      const validatedPageEvents: ConversationDelta[] = []
      for (const rawEvent of pageEvents) {
        const delta = validateConversationDelta(rawEvent, conversationId, expectedNextEventSeq)
        expectedNextEventSeq = (BigInt(expectedNextEventSeq) + 1n).toString()
        validatedPageEvents.push(delta)
      }
      events.push(...validatedPageEvents)
      if (status !== 'OK') break
      if (validatedPageEvents.length === 0) break
      const nextCursor = strictDecimalText(
        validatedPageEvents[validatedPageEvents.length - 1].eventSeq,
        'eventSeq',
        { positive: true }
      )
      if (BigInt(nextCursor) <= BigInt(cursor)) break
      cursor = nextCursor
      if (BigInt(cursor) >= BigInt(highSeq)) break
      continue
    }
    status = res.status === 503 ? 'UNAVAILABLE' : 'UNAVAILABLE'
    break
  }
  return { httpStatus, status, events, highSeq, lowSeq, highSeqHeader, pages }
}

export function isTerminalDelta(delta: ConversationDelta): boolean {
  if (delta.kind !== 'terminal') return false
  const outcome = delta.payload?.outcome
  return typeof outcome === 'string' && outcome.trim() !== ''
}

export function terminalOutcomeOf(delta: ConversationDelta): string {
  const outcome = delta.payload?.outcome
  return typeof outcome === 'string' ? outcome.toUpperCase() : ''
}

/**
 * ConversationDelta → 旧 SseFrame 语义帧（字段名适配，不伪造服务端缺失字段）：
 * - `type` = `kind`，`seq` = `eventSeq`；
 * - delta 的 `payload.delta` 还原为 `text`（旧帧字段名）；
 * - tool_start/tool_result 的 `payload.toolKind` 还原为 `kind`；
 * - terminal delta 映射为 done/error 语义（outcome/runStatus 保留）。
 */
export function deltaToSemanticFrame(delta: ConversationDelta): SemanticFrame {
  const payload: Record<string, unknown> = { ...(delta.payload ?? {}) }
  if (delta.kind === 'delta') {
    if (payload.text === undefined && payload.delta !== undefined) {
      payload.text = payload.delta
    }
    if (payload.kind === undefined && payload.partKind !== undefined) {
      payload.kind = payload.partKind
    }
  }
  if (delta.kind === 'message_start' || delta.kind === 'message_end') {
    if (payload.kind === undefined && payload.partKind !== undefined) {
      payload.kind = payload.partKind
    }
  }
  if (delta.kind === 'tool_start' || delta.kind === 'tool_result') {
    if (payload.toolKind !== undefined) {
      payload.kind = payload.toolKind
    }
  }
  const seq = asLongText(delta.eventSeq)
  if (isTerminalDelta(delta)) {
    const outcome = terminalOutcomeOf(delta)
    const type = outcome === 'FAILED' ? 'error' : 'done'
    return {
      ...payload,
      type,
      outcome,
      runStatus: outcome,
      seq,
      runId: delta.runId
    }
  }
  return {
    ...payload,
    type: delta.kind,
    seq,
    runId: typeof payload.runId === 'string' && payload.runId !== '' ? payload.runId : delta.runId,
    ...(delta.messageId !== undefined && delta.messageId !== null
      ? { messageId: delta.messageId } : {}),
    ...(delta.partId !== undefined && delta.partId !== null ? { partId: delta.partId } : {})
  }
}

export async function conversationReplayFrames(
  base: string,
  conversationId: string,
  options: ConversationReplayOptions = {}
): Promise<{ replay: ConversationReplayResult; frames: SemanticFrame[] }> {
  const replay = await conversationReplay(base, conversationId, options)
  return { replay, frames: replay.events.map(deltaToSemanticFrame) }
}

export async function conversationFrames(
  base: string,
  conversationId: string,
  options: ConversationReplayOptions = {}
): Promise<SemanticFrame[]> {
  const { frames } = await conversationReplayFrames(base, conversationId, options)
  return frames
}

// ── 会话事件 SSE 流 ─────────────────────────────────────────────────────────

export interface ConversationStreamResult {
  frames: SemanticFrame[]
  deltas: ConversationDelta[]
  highSeq: string | null
  terminal: ConversationDelta | null
}

export interface ConversationStreamHandle {
  frames: SemanticFrame[]
  deltas: ConversationDelta[]
  done: Promise<ConversationStreamResult>
  close: () => void
  highSeq: () => string | null
}

export function openConversationStream(
  base: string,
  conversationId: string,
  options: ConversationReplayOptions & { timeoutMs?: number } = {}
): ConversationStreamHandle {
  const controller = new AbortController()
  const frames: SemanticFrame[] = []
  const deltas: ConversationDelta[] = []
  let highSeq: string | null = null
  let terminal: ConversationDelta | null = null
  let settled = false
  let settle: (value: ConversationStreamResult) => void = () => undefined
  let fail: (error: Error) => void = () => undefined
  const done = new Promise<ConversationStreamResult>((resolve, reject) => {
    settle = resolve
    fail = reject
  })
  const timeoutMs = options.timeoutMs ?? 120_000
  const timer = setTimeout(() => {
    controller.abort()
    if (!settled) {
      settled = true
      fail(new Error(`会话事件流订阅超时（${timeoutMs}ms）：${conversationId}`))
    }
  }, timeoutMs)
  const finish = (): void => {
    if (settled) return
    settled = true
    clearTimeout(timer)
    settle({ frames, deltas, highSeq, terminal })
  }
  void (async () => {
    try {
      const url = conversationStreamUrl(base, conversationId, options)
      const res = await aiFetch(url, {
        method: 'GET',
        headers: { accept: 'text/event-stream' },
        signal: controller.signal
      })
      if (!res.ok || !res.body) {
        const text = await res.text().catch(() => '')
        throw new Error(`会话事件流 HTTP ${res.status}：${text.slice(0, 300)}`)
      }
      const header = res.headers.get('x-high-seq')
      if (header === null || !/^\d+$/.test(header.trim())) {
        throw new Error(`会话事件流缺少合法 X-High-Seq（实得 ${JSON.stringify(header)}）：${conversationId}`)
      }
      highSeq = BigInt(header.trim()).toString()
      let nextEventSeq = (BigInt(normalizeCursor(options.cursor)) + 1n).toString()
      const processLine = (line: string): boolean => {
        if (!line.startsWith('data:')) return false
        const payload = line.slice(5).trim()
        if (payload === '') {
          throw new Error(`会话事件流 data 帧为空：${conversationId}`)
        }
        let parsed: unknown
        try {
          parsed = JSON.parse(payload)
        } catch {
          throw new Error(`会话事件流 data 帧不是合法 JSON：${payload.slice(0, 160)}`)
        }
        if (isPlainRecord(parsed) && parsed.kind === 'heartbeat'
          && !Object.prototype.hasOwnProperty.call(parsed, 'eventSeq')) {
          const keys = Object.keys(parsed)
          if (keys.length !== 1) {
            throw new Error(`会话事件流 heartbeat 帧携带非法字段：${keys.join(',')}`)
          }
          return false
        }
        const delta = validateConversationDelta(parsed, conversationId, nextEventSeq)
        nextEventSeq = (BigInt(nextEventSeq) + 1n).toString()
        deltas.push(delta)
        frames.push(deltaToSemanticFrame(delta))
        if (isTerminalDelta(delta)) {
          terminal = delta
          return true
        }
        return false
      }
      const reader = res.body.getReader()
      const decoder = new TextDecoder('utf-8')
      let buffer = ''
      let terminalReached = false
      const consumeText = (text: string): void => {
        buffer += text
        let index = buffer.indexOf('\n')
        while (index >= 0 && !terminalReached) {
          const line = buffer.slice(0, index).replace(/\r$/, '')
          buffer = buffer.slice(index + 1)
          if (processLine(line)) terminalReached = true
          index = buffer.indexOf('\n')
        }
      }
      while (!terminalReached) {
        const chunk = await reader.read()
        if (chunk.done) break
        consumeText(decoder.decode(chunk.value, { stream: true }))
      }
      if (!terminalReached) {
        consumeText(decoder.decode())
        if (!terminalReached && buffer !== '') {
          const tail = buffer.replace(/\r$/, '')
          if (tail.startsWith('data:')) {
            if (processLine(tail)) terminalReached = true
          } else if (tail.trim() !== '' && tail.trim().startsWith('data:')) {
            if (processLine(tail.trim())) terminalReached = true
          }
        }
      }
      if (terminalReached) {
        finish()
        controller.abort()
        return
      }
      finish()
    } catch (error) {
      if (settled) return
      if ((error as Error).name === 'AbortError') {
        finish()
        return
      }
      settled = true
      clearTimeout(timer)
      fail(error as Error)
    }
  })()
  return {
    frames,
    deltas,
    done,
    highSeq: () => highSeq,
    close: () => {
      controller.abort()
      finish()
    }
  }
}

// ── confirm v2 / 前端工具认领 + 结果 ────────────────────────────────────────

export interface ConfirmCardOptions {
  base: string
  conversationId?: string
  runId: string
  cardId?: string
  toolCallId?: string
  decision?: 'APPROVE' | 'REJECT' | 'CANCEL'
  approved?: boolean
  expectedVersion?: number
  reason?: string
  context?: unknown
  input?: unknown
}

export async function confirmCard(
  options: ConfirmCardOptions
): Promise<{ status: number; body: Record<string, unknown>; text: string }> {
  const conversationId = options.conversationId ?? conversationIdOfRunId(options.runId)
  const explicitCardId = options.cardId !== undefined && options.cardId !== '' ? options.cardId : undefined
  const explicitVersion = options.expectedVersion
  if (explicitVersion !== undefined
    && (typeof explicitVersion !== 'number' || !Number.isInteger(explicitVersion) || explicitVersion <= 0)) {
    throw new Error(`confirmCard expectedVersion 必须是正整数，实得 ${String(explicitVersion)}`)
  }
  let cardId: string
  let expectedVersion: number
  if (explicitCardId !== undefined && explicitVersion !== undefined) {
    // 只有调用方同时显式给出非空 cardId 与正数整数 expectedVersion 时才允许跳过快照查询。
    cardId = explicitCardId
    expectedVersion = explicitVersion
  } else {
    // 快照失败必须直接抛出使测试失败（不吞异常、不猜卡号/版本）。
    const snapshot = await conversationSnapshot(options.base, conversationId)
    const toolCallId = options.toolCallId !== undefined && options.toolCallId !== ''
      ? options.toolCallId : undefined
    const card = explicitCardId !== undefined
      ? snapshot.pendingCards.find((item) => item.cardId === explicitCardId)
      : toolCallId !== undefined
        ? snapshot.pendingCards.find((item) =>
            item.toolCallId === toolCallId
            || item.cardId === `tool:${toolCallId}`
            || item.cardId === toolCallId)
        : undefined
    if (card === undefined) {
      throw new Error(
        `confirmCard: snapshot 中找不到待决卡（conversationId=${conversationId}, `
        + `cardId=${explicitCardId ?? '∅'}, toolCallId=${toolCallId ?? '∅'}）；禁止猜测 cardId/expectedVersion`
      )
    }
    if (typeof card.cardId !== 'string' || card.cardId.trim() === '') {
      throw new Error(`confirmCard: snapshot 卡片 cardId 非法（conversationId=${conversationId}）`)
    }
    const versionText = strictDecimalText(card.version, 'snapshot.pendingCards[].version', { positive: true })
    const snapshotVersion = Number(versionText)
    if (!Number.isSafeInteger(snapshotVersion) || snapshotVersion <= 0) {
      throw new Error(`confirmCard: snapshot 卡片 version 必须是正整数（实得 ${versionText}）`)
    }
    cardId = card.cardId
    expectedVersion = snapshotVersion
  }
  if (cardId.trim() === '') {
    throw new Error('confirmCard: cardId 不能为空')
  }
  if (!Number.isInteger(expectedVersion) || expectedVersion <= 0) {
    throw new Error(`confirmCard: expectedVersion 必须是正整数，实得 ${String(expectedVersion)}`)
  }
  const decision = options.decision ?? (options.approved === false ? 'REJECT' : 'APPROVE')
  const body: Record<string, unknown> = {
    conversationId,
    runId: options.runId,
    cardId,
    decision,
    expectedVersion
  }
  if (options.reason !== undefined) body.reason = options.reason
  if (options.context !== undefined) body.context = options.context
  if (options.input !== undefined) body.input = options.input
  const res = await rawHttp<Record<string, unknown>>(options.base, 'POST', '/api/ai/confirm', body)
  return { status: res.status, body: res.body ?? {}, text: res.text }
}

export async function frontendToolClaim(
  base: string,
  body: {
    runId: string
    runEpoch: number
    toolCallId: string
    executionToken: string
    claimantId: string
  }
): Promise<RawHttpResult<Record<string, unknown>>> {
  return rawHttp<Record<string, unknown>>(base, 'POST', '/api/ai/frontend-tool-claim', body)
}

/**
 * 前端工具结果回灌：请求体携带 executionToken + claimantId 时先认领（WON 后带同一对凭据回灌）；
 * 当前服务端未签发令牌的条目（HITL 表单 / 实时工具）按契约不带令牌径直接回灌。
 */
export async function submitFrontendToolResult(
  base: string,
  body: Record<string, unknown>
): Promise<{ status: number; body: Record<string, unknown>; text: string }> {
  const payload: Record<string, unknown> = { ...body }
  const token = payload.executionToken
  const claimantId = payload.claimantId
  if (typeof token === 'string' && token !== '' && typeof claimantId === 'string' && claimantId !== ''
    && typeof payload.runId === 'string' && typeof payload.toolCallId === 'string') {
    const runRes = await rawHttp<{ data?: { snapshot?: { runEpoch?: WireLong } }; snapshot?: { runEpoch?: WireLong } }>(
      base,
      'GET',
      `/api/ai/runs/${encodeURIComponent(payload.runId)}`
    )
    const envelope = runRes.body
    const epochRaw = envelope?.data?.snapshot?.runEpoch ?? envelope?.snapshot?.runEpoch
    if (epochRaw !== undefined) {
      await frontendToolClaim(base, {
        runId: payload.runId,
        runEpoch: asLongNumber(epochRaw, 0),
        toolCallId: payload.toolCallId,
        executionToken: token,
        claimantId
      })
    }
  }
  const res = await rawHttp<Record<string, unknown>>(base, 'POST', '/api/ai/frontend-tool-result', payload)
  return { status: res.status, body: res.body ?? {}, text: res.text }
}
