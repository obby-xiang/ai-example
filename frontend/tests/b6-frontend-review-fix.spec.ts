import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { useAiStore } from './d21-wire-store-fixture'
import { installIdentityFixture } from './ai-identity-fixture'
import type {
  ConversationDelta,
  ConversationReplayPage,
  ConversationSnapshot
} from '@/types/sse'

const api = vi.hoisted(() => ({
  sessionStatus: vi.fn(),
  conversationSnapshot: vi.fn(),
  conversationEvents: vi.fn(),
  conversationFeedback: vi.fn(),
  conversationStream: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolClaim: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  feedbackSubmit: vi.fn(),
  getContext: vi.fn(),
  tenantUsers: vi.fn(),
  createSession: vi.fn(),
  reattachRun: vi.fn()
}))

const executeFrontendToolMock = vi.hoisted(() => vi.fn())

vi.mock('@/api/ai', () => ({aiApi: api}))

vi.mock('@/utils/frontend-tools', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/frontend-tools')>()
  return {...actual, executeFrontendTool: executeFrontendToolMock}
})

vi.mock('@/router', () => ({
  default: {push: async () => undefined},
  ROUTE_NAMES: new Proxy({}, {get: (_target, key) => String(key)})
}))

interface StreamEntry {
  sessionId: string
  handlers: {
    onDelta?: (delta: ConversationDelta, context?: {source?: 'live' | 'archive'}) => boolean | void
    onInvalidFrame?: (reason: string, raw?: string) => void
    onOpen?: () => void
    onClose?: (info: {terminal: boolean}) => void
  }
  options: {cursor?: () => string; signal?: AbortSignal}
  aborted: boolean
  resolve: (value: {terminal: boolean; reconnects: number; finalizing: boolean}) => void
}

let streams: StreamEntry[] = []
let snapshotQueue: ConversationSnapshot[] = []
let eventPages: ConversationReplayPage[] = []

function snapshot(overrides: Partial<ConversationSnapshot> = {}): ConversationSnapshot {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    coveredSeq: 5,
    activeRunId: 'run-1',
    runStatus: 'SUSPENDED',
    messages: [
      {
        messageId: 'assistant-run-1',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [
          {partId: 'p-user', kind: 'text', payload: '请在当前页面执行', open: false, closed: true},
          {partId: 'p-1', kind: 'text', payload: 'A', open: true, closed: false}
        ],
        metadata: {}
      }
    ],
    pendingCards: [{
      cardId: 'card-1',
      type: 'CONFIRM',
      runId: 'run-1',
      turnId: 'assistant-run-1',
      schemaVersion: 1,
      version: 2,
      status: 'PENDING',
      decision: null,
      toolCallId: 'tc-1',
      createdAtMs: 1700000000000
    }],
    ...overrides
  }
}

function confirmSnapshotWithParts(): ConversationSnapshot {
  return snapshot({
    messages: [{
      messageId: 'assistant-run-1',
      role: 'ASSISTANT',
      status: 'STREAMING',
      parts: [
        {
          partId: 'tc-1',
          kind: 'tool_call',
          payload: JSON.stringify({id: 'tc-1', type: 'function', name: 'start_export', arguments: '{}'}),
          open: false,
          closed: true
        },
        {
          partId: 'tr-1',
          kind: 'tool_result',
          payload: JSON.stringify({id: 'tc-1', name: 'start_export', responseData: ''}),
          open: false,
          closed: true
        },
        {partId: 'p-1', kind: 'text', payload: 'A', open: true, closed: false}
      ],
      metadata: {toolCallStates: {'tc-1': {kind: 'CONFIRM', status: 'PENDING'}}}
    }],
    pendingCards: [{
      cardId: 'card-1',
      type: 'CONFIRM',
      runId: 'run-1',
      turnId: 'assistant-run-1',
      schemaVersion: 1,
      version: 2,
      status: 'PENDING',
      decision: null,
      toolCallId: 'tc-1',
      createdAtMs: 1
    }]
  })
}

function delta(overrides: Partial<ConversationDelta> = {}): ConversationDelta {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'part_delta',
    payload: {content: 'B', role: 'ASSISTANT', partKind: 'text'},
    messageId: 'assistant-run-1',
    partId: 'p-1',
    open: true,
    closed: false,
    replay: 'delta',
    ...overrides
  }
}

function textOf(store: ReturnType<typeof useAiStore>, messageId = 'assistant-run-1', partId = 'p-1'): string {
  const message = store.messages.find((item) => item.id === messageId || item.messageId === messageId)
  const part = message?.parts.find((item) => item.partId === partId)
  return part && (part.kind === 'text' || part.kind === 'reasoning') ? part.text : ''
}

function toolDelta(overrides: Partial<ConversationDelta> = {}): ConversationDelta {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'frontend_tool_request',
    payload: {
      toolCallId: 'ft-1',
      name: 'ui_highlight',
      args: '{"target":"x"}',
      kind: 'FRONTEND',
      timeoutSeconds: 30
    },
    ...overrides,
    ...(overrides.payload !== undefined ? {payload: overrides.payload} : {})
  }
}

async function flush(): Promise<void> {
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return {promise, resolve, reject}
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  streams = []
  snapshotQueue = []
  eventPages = []
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  executeFrontendToolMock.mockReset()
  executeFrontendToolMock.mockResolvedValue({
    outcome: 'ok',
    availability: 'available',
    result: '{"ok":true}'
  })
  installIdentityFixture({sessionId: '7001'})
  api.sessionStatus.mockResolvedValue('ALIVE')
  api.conversationFeedback.mockResolvedValue({})
  api.conversationSnapshot.mockImplementation(async () => {
    const next = snapshotQueue.shift()
    return next ?? snapshot()
  })
  api.conversationEvents.mockImplementation(async () => {
    const next = eventPages.shift()
    return next ?? {status: 'OK', events: [], highSeq: 5, lowSeq: 1}
  })
  api.conversationStream.mockImplementation((sessionId: string, handlers: StreamEntry['handlers'], options: StreamEntry['options']) => {
    let resolvePromise!: StreamEntry['resolve']
    const promise = new Promise<{terminal: boolean; reconnects: number; finalizing: boolean}>((resolve) => {
      resolvePromise = resolve
    })
    const entry: StreamEntry = {sessionId, handlers, options, aborted: false, resolve: resolvePromise}
    options?.signal?.addEventListener('abort', () => {
      entry.aborted = true
    })
    streams.push(entry)
    return promise
  })
  api.getContext.mockResolvedValue({
    sessionId: '7001', model: null, turnNo: 0, measuredAtMs: null, limitTokens: null,
    usedTokens: 0, percent: null, source: 'none', estimated: false,
    compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
  })
  api.confirm.mockResolvedValue({outcome: 'APPROVED'})
  api.cancel.mockResolvedValue({alreadyCancelled: false})
  api.frontendToolResult.mockResolvedValue({accepted: true, duplicate: false, status: 'FRONTEND_RESULT'})
  api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-1', toolCallId: 'ft-1'})
  for (const fn of [api.history, api.runsCurrent, api.uiSnapshot, api.reissueFrontendToolRequests, api.reattachRun]) {
    fn.mockImplementation(() => new Promise(() => undefined))
  }
})

afterEach(() => {
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

function activeStreamCount(): number {
  return streams.filter((entry) => !entry.aborted).length
}

describe('返修1：新首屏后的显式动作只走会话 Snapshot/coveredSeq', () => {
  it('确认/拒绝后刷新会话快照并从 coveredSeq 重建会话流，不调用旧 per-run 恢复链', async () => {
    snapshotQueue.push(confirmSnapshotWithParts())
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(api.conversationStream).toHaveBeenCalledTimes(1)

    await store.confirm(true, undefined, 'tc-1')
    await flush()
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.conversationSnapshot.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(streams.length).toBeGreaterThanOrEqual(2)
    expect(streams.at(-1)?.options.cursor?.()).toBe('5')
    expect(activeStreamCount()).toBe(1)
    for (const legacy of [api.runsCurrent, api.uiSnapshot, api.reattachRun, api.reissueFrontendToolRequests] as const) {
      expect(legacy).not.toHaveBeenCalled()
    }

    streams = []
    setActivePinia(createPinia())
    snapshotQueue = [confirmSnapshotWithParts()]
    const rejectionStore = useAiStore()
    expect(await rejectionStore.loadHistory()).toBe(true)
    await rejectionStore.confirm(false, '用户拒绝执行', 'tc-1')
    await flush()
    expect(api.confirm).toHaveBeenLastCalledWith(
      expect.objectContaining({decision: 'REJECT', cardId: 'card-1', expectedVersion: 2}),
      expect.anything()
    )
    expect(api.conversationSnapshot.mock.calls.length).toBeGreaterThanOrEqual(4)
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.uiSnapshot).not.toHaveBeenCalled()
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(activeStreamCount()).toBe(1)
  })

  it('前端工具结果回灌后走会话快照/流，不走旧 reconnect 链', async () => {
    snapshotQueue.push(snapshot({
      runStatus: 'RUNNING',
      pendingCards: [],
      messages: [{
        messageId: 'assistant-run-1',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [
          {partId: 'ft-1', kind: 'tool_call', payload: JSON.stringify({id: 'ft-1', type: 'function', name: 'ui_highlight', arguments: '{}'}), open: false, closed: true},
          {partId: 'ftr-1', kind: 'tool_result', payload: JSON.stringify({id: 'ft-1', name: 'ui_highlight', responseData: ''}), open: false, closed: true}
        ],
        metadata: {toolCallStates: {'ft-1': {kind: 'FRONTEND', status: 'PENDING'}}}
      }]
    }))
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    await store.submitFrontendToolResult('ft-1', '{"ok":true}', 'test', false, 'run-1', 'ok')
    await flush()
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(api.conversationSnapshot.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(activeStreamCount()).toBe(1)
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.uiSnapshot).not.toHaveBeenCalled()
    expect(api.reattachRun).not.toHaveBeenCalled()
  })

  it('409 后的权威校正读取会话快照，不调用 runs/current', async () => {
    snapshotQueue.push(confirmSnapshotWithParts())
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    const before = api.conversationSnapshot.mock.calls.length
    snapshotQueue.push(snapshot({
      pendingCards: [{
        cardId: 'card-1', type: 'CONFIRM', runId: 'run-1', turnId: 'assistant-run-1',
        schemaVersion: 1, version: 2, status: 'REJECTED', decision: 'REJECTED',
        toolCallId: 'tc-1', createdAtMs: 1
      }]
    }))
    await store.syncGateFromAuthority('tc-1')
    expect(api.conversationSnapshot.mock.calls.length).toBeGreaterThan(before)
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.uiSnapshot).not.toHaveBeenCalled()
  })
})

describe('返修2：实时前端工具恰好一次 / 归档零 claim 零回灌', () => {
  it('新实时连接上的 frontend_tool_request 经闸门后执行并回灌恰好一次', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    const stream = streams.at(-1)!
    const live = toolDelta()
    expect(stream.handlers.onDelta?.(live, {source: 'live'})).toBe(true)
    await vi.waitFor(() => expect(executeFrontendToolMock).toHaveBeenCalledTimes(1))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    // 重复同一帧被 eventSeq 闸门挡住，不重复执行/回灌
    expect(stream.handlers.onDelta?.(live, {source: 'live'})).toBe(false)
    await flush()
    expect(executeFrontendToolMock).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('归档 ReplayPage 中的 frontend_tool_request 只渲染，零 claim/零结果 POST', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    const archived = toolDelta({eventSeq: 6})
    eventPages.push({status: 'OK', events: [archived], highSeq: 6, lowSeq: 1})
    await store.catchUpConversationEvents()
    await flush()
    expect(store.messages.some((message) => message.parts.some(
      (part) => part.kind === 'tool' && part.toolCallId === 'ft-1'
    ))).toBe(true)
    expect(executeFrontendToolMock).not.toHaveBeenCalled()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})

describe('返修3：全 kind 闭集与非法帧触发单飞 resnapshot', () => {
  it('delta/tool_start/tool_result 缺字段、非法 replay、未知 kind 均拒绝', async () => {
    const {toConversationDelta} = await import('@/types/sse')
    expect(toConversationDelta(delta({
      kind: 'delta',
      messageId: undefined,
      partId: undefined,
      open: undefined,
      closed: undefined,
      replay: undefined
    }))).toBeNull()
    expect(toConversationDelta(delta({
      kind: 'tool_start',
      replay: undefined
    }))).toBeNull()
    expect(toConversationDelta(delta({
      kind: 'tool_result',
      replay: 'reset' as never
    }))).toBeNull()
    expect(toConversationDelta({...delta(), kind: 'not_a_known_kind'})).toBeNull()
  })

  it('store 收到非法 Delta 触发单飞 resnapshot，期间后续帧不落地', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    const before = api.conversationSnapshot.mock.calls.length
    const pendingSnapshot = deferred<ConversationSnapshot>()
    api.conversationSnapshot.mockReturnValueOnce(pendingSnapshot.promise)
    const invalid = {...delta({eventSeq: 6}), replay: undefined}
    expect(store.applyConversationDelta(invalid as never)).toBe(false)
    expect(store.applyConversationDelta(invalid as never)).toBe(false)
    expect(store.applyConversationDelta(delta({eventSeq: 6}))).toBe(false)
    expect(api.conversationSnapshot.mock.calls.length).toBe(before + 1)
    expect(store.conversationCursor).toBe('5')
    expect(textOf(store)).toBe('A')
    pendingSnapshot.resolve(snapshot({
      coveredSeq: 6,
      messages: [{
        messageId: 'assistant-run-1', role: 'ASSISTANT', status: 'STREAMING',
        parts: [{partId: 'p-1', kind: 'text', payload: 'A', open: true, closed: false}],
        metadata: {}
      }]
    }))
    await vi.waitFor(() => expect(store.conversationResnapshotting).toBe(false))
  })

  it('SSE 非法 JSON/缺字段帧 fail-closed：上报 invalid 且不再应用后续帧', async () => {
    const {streamConversationEvents} = await import('@/api/sse')
    const encoder = new TextEncoder()
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(encoder.encode('data: {bad json}\n\n'))
        controller.enqueue(encoder.encode(`data: ${JSON.stringify({...delta({eventSeq: 6, kind: 'part_delta'}), replay: undefined})}\n\n`))
        controller.enqueue(encoder.encode(`data: ${JSON.stringify({
          conversationId: '7001', version: 1, eventSeq: 7, runId: 'run-1', kind: 'terminal', payload: {status: 'DONE'}
        })}\n\n`))
        controller.close()
      }
    })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(body, {
      status: 200,
      headers: {'content-type': 'text/event-stream'}
    })))
    const deltas: unknown[] = []
    const invalid = vi.fn()
    const info = await streamConversationEvents('7001', {
      onDelta: (item) => {
        deltas.push(item)
        return true
      },
      onInvalidFrame: invalid
    }, {cursor: '5', reconnectDelayMs: () => 0, sleep: async () => undefined, maxReconnects: 0})
    expect(invalid).toHaveBeenCalledTimes(1)
    expect(deltas).toHaveLength(0)
    expect(info.terminal).toBe(false)
    expect((info as {invalid?: boolean}).invalid).toBe(true)
  })
})

describe('返修4：ReplayPage 整页校验后零应用', () => {
  it('OK 页 [6,8] 不应用 event6，进入 resnapshot', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    eventPages.push({
      status: 'OK',
      events: [delta({eventSeq: 6, payload: {content: 'B'}}), delta({eventSeq: 8, payload: {content: 'C'}})],
      highSeq: 8,
      lowSeq: 1
    })
    const pending = deferred<ConversationSnapshot>()
    api.conversationSnapshot.mockReturnValueOnce(pending.promise)
    const catching = store.catchUpConversationEvents()
    await flush()
    expect(store.conversationCursor).toBe('5')
    expect(textOf(store)).toBe('A')
    pending.resolve(snapshot({coveredSeq: 10}))
    await catching
  })

  it('空 OK 页 cursor<highSeq、非 OK 携带事件、low/high 矛盾均零应用', async () => {
    for (const page of [
      {status: 'OK', events: [], highSeq: 7, lowSeq: 6},
      {status: 'ARCHIVE_GAP', events: [delta({eventSeq: 6})], highSeq: 7, lowSeq: 1},
      {status: 'OK', events: [], highSeq: 5, lowSeq: 7}
    ] as ConversationReplayPage[]) {
      setActivePinia(createPinia())
      const store = useAiStore()
      expect(await store.loadHistory()).toBe(true)
      api.conversationEvents.mockResolvedValueOnce(page)
      const pending = deferred<ConversationSnapshot>()
      api.conversationSnapshot.mockReturnValueOnce(pending.promise)
      const catching = store.catchUpConversationEvents()
      await flush()
      expect(store.conversationCursor).toBe('5')
      expect(textOf(store)).toBe('A')
      pending.resolve(snapshot({coveredSeq: 10}))
      await catching
    }
  })

  it('UNAVAILABLE 进入可操作恢复失败，不被当作正在收尾终态', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    api.conversationEvents.mockResolvedValueOnce({status: 'UNAVAILABLE', events: [], highSeq: 5, lowSeq: 1})
    await store.catchUpConversationEvents()
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery?.reason).toBe('load')
    expect(store.historyError).not.toBeNull()
  })
})

describe('返修5：相同快照 gap 恢复编排与总重试上限', () => {
  it('相同 (version,coveredSeq) 快照仍会回放连续 buffer，不被去重阻断', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    const pending = deferred<ConversationSnapshot>()
    api.conversationSnapshot.mockReturnValueOnce(pending.promise)
    expect(store.applyConversationDelta(delta({eventSeq: 7, payload: {content: 'C'}}))).toBe(false)
    expect(store.applyConversationDelta(delta({eventSeq: 6, payload: {content: 'B'}}))).toBe(false)
    pending.resolve(snapshot())
    await flush()
    await flush()
    expect(store.conversationCursor).toBe('7')
    expect(textOf(store)).toBe('AC')
    expect(api.conversationSnapshot.mock.calls.length).toBe(2)
    expect(store.manualRecovery).toBeNull()
  })

  it('相同/新快照连续仍不连续：真实总计最多 3 次重试后显示可操作失败', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    const start = api.conversationSnapshot.mock.calls.length
    // 每个新快照都推进 coveredSeq 但 buffer 的 eventSeq 10 仍缺 9
    snapshotQueue.push(
      snapshot({coveredSeq: 6}),
      snapshot({coveredSeq: 7}),
      snapshot({coveredSeq: 8}),
      snapshot({coveredSeq: 9})
    )
    expect(store.applyConversationDelta(delta({eventSeq: 10, payload: {content: 'X'}}))).toBe(false)
    await vi.waitFor(() => expect(api.conversationSnapshot.mock.calls.length).toBe(start + 3))
    await vi.waitFor(() => expect(store.manualRecovery?.reason).toBe('load'))
    expect(api.conversationSnapshot.mock.calls.length).toBe(start + 3)
    expect(store.conversationResnapshotting).toBe(false)
    expect(store.conversationFinalizing).toBe(false)
  })
})

describe('返修6：partId 确认前缀与临时 buffer、delta reset 与 full 仅目标消息', () => {
  it('确认前缀 A + 未确认 B，continuation 重放后写 C 得到 AC 而非 AB+C/重复 B', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(textOf(store)).toBe('A')
    expect(store.applyConversationDelta(delta({eventSeq: 6, payload: {content: 'B'}}))).toBe(true)
    expect(textOf(store)).toBe('AB')
    expect(store.applyConversationDelta(delta({eventSeq: 7, payload: {content: 'C'}}))).toBe(true)
    expect(textOf(store)).toBe('AC')
  })

  it('interleaved 消息 full 只清目标 message，另一条 delta 状态保持', async () => {
    snapshotQueue.push(snapshot({
      messages: [
        {
          messageId: 'm-a', role: 'ASSISTANT', status: 'STREAMING',
          parts: [{partId: 'p-a', kind: 'text', payload: 'A', open: true, closed: false}],
          metadata: {}
        },
        {
          messageId: 'm-b', role: 'ASSISTANT', status: 'STREAMING',
          parts: [{partId: 'p-b', kind: 'text', payload: 'X', open: true, closed: false}],
          metadata: {}
        }
      ],
      pendingCards: []
    }))
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(store.applyConversationDelta(delta({
      eventSeq: 6, messageId: 'm-a', partId: 'p-a', payload: {content: 'B'}
    }))).toBe(true)
    expect(textOf(store, 'm-a', 'p-a')).toBe('AB')
    expect(store.applyConversationDelta(delta({
      eventSeq: 7, messageId: 'm-b', partId: 'p-b', payload: {content: 'Y'}, replay: 'full'
    }))).toBe(true)
    expect(textOf(store, 'm-b', 'p-b')).toBe('Y')
    expect(textOf(store, 'm-a', 'p-a')).toBe('AB')
    expect(store.applyConversationDelta(delta({
      eventSeq: 8, messageId: 'm-a', partId: 'p-a', payload: {content: 'C'}
    }))).toBe(true)
    expect(textOf(store, 'm-a', 'p-a')).toBe('AC')
    expect(textOf(store, 'm-b', 'p-b')).toBe('Y')
  })
})

describe('返修7：首屏按 session 单飞 Promise 与代次', () => {
  it('并发重复首屏共享同一在飞结果：只一次 status/Snapshot/feedback/一条活动连接', async () => {
    const statusDeferred = deferred<'ALIVE'>()
    api.sessionStatus.mockReturnValue(statusDeferred.promise)
    const store = useAiStore()
    const p1 = store.loadConversationFirstScreen()
    const p2 = store.loadConversationFirstScreen()
    statusDeferred.resolve('ALIVE')
    await expect(Promise.all([p1, p2])).resolves.toEqual([true, true])
    expect(api.sessionStatus).toHaveBeenCalledTimes(1)
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(1)
    expect(api.conversationFeedback).toHaveBeenCalledTimes(1)
    expect(api.conversationStream).toHaveBeenCalledTimes(1)
    expect(activeStreamCount()).toBe(1)
  })

  it('旧恢复的迟到错误/反馈不覆盖新恢复，且旧连接不成为活动连接', async () => {
    const oldSnapshot = deferred<ConversationSnapshot>()
    const oldFeedback = deferred<Record<string, number>>()
    const newSnapshot = deferred<ConversationSnapshot>()
    let snapshotCall = 0
    api.conversationSnapshot.mockImplementation(() => {
      snapshotCall += 1
      return snapshotCall === 1 ? oldSnapshot.promise : newSnapshot.promise
    })
    let feedbackCall = 0
    api.conversationFeedback.mockImplementation(() => {
      feedbackCall += 1
      return feedbackCall === 1 ? oldFeedback.promise : Promise.resolve({})
    })
    const store = useAiStore()
    const oldRecovery = store.loadConversationFirstScreen()
    await flush()
    // 新会话/新恢复代次
    store.resetConversationState()
    store.sessionId = '7002'
    const newRecovery = store.loadConversationFirstScreen()
    newSnapshot.resolve(snapshot({conversationId: '7002', coveredSeq: 9}))
    await expect(newRecovery).resolves.toBe(true)
    expect(store.conversationCursor).toBe('9')
    expect(activeStreamCount()).toBe(1)
    // 旧恢复迟到错误/反馈/快照不得覆盖新现场
    oldFeedback.resolve({'assistant-run-1': 1})
    oldSnapshot.reject(new ApiError('old failed', 503, 'AI_REDIS_UNAVAILABLE', null))
    await oldRecovery
    await flush()
    expect(store.sessionId).toBe('7002')
    expect(store.conversationCursor).toBe('9')
    expect(store.manualRecovery).toBeNull()
    expect(store.historyError).toBeNull()
    expect(store.conversationFeedback).toEqual({})
    expect(api.conversationStream).toHaveBeenCalledTimes(1)
    expect(activeStreamCount()).toBe(1)
  })

  it('连续 F5：新恢复替换旧现场并中止旧连接，只保留一条活动连接', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(activeStreamCount()).toBe(1)
    snapshotQueue.push(snapshot({coveredSeq: 8}))
    expect(await store.loadHistory()).toBe(true)
    expect(api.conversationStream).toHaveBeenCalledTimes(2)
    expect(streams[0]?.aborted).toBe(true)
    expect(activeStreamCount()).toBe(1)
    expect(store.conversationCursor).toBe('8')
  })
})
