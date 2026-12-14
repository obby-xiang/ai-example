import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { streamConversationEvents } from '@/api/sse'
import type { ConversationStreamHandlers, ConversationStreamOptions } from '@/api/sse'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ConversationDelta, ConversationSnapshot } from '@/types/sse'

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
  createSession: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: {push: async () => undefined},
  ROUTE_NAMES: new Proxy({}, {get: (_target, key) => String(key)})
}))

function snapshot(overrides: Partial<ConversationSnapshot> = {}): ConversationSnapshot {
  return {
    conversationId: '7001',
    version: 1,
    coveredSeq: 5,
    activeRunId: 'run-1',
    runStatus: 'RUNNING',
    messages: [
      {
        messageId: 'm-user',
        role: 'USER',
        status: 'CLOSED',
        parts: [{partId: 'p-user', kind: 'text', payload: '你好', open: false, closed: true}],
        metadata: {}
      },
      {
        messageId: 'assistant-run-1',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-1', kind: 'text', payload: '半截', open: true, closed: false}],
        metadata: {}
      }
    ],
    pendingCards: [],
    ...overrides
  }
}

function partDelta(overrides: Partial<ConversationDelta> = {}): ConversationDelta {
  return {
    conversationId: '7001',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'part_delta',
    payload: {content: ' world', role: 'ASSISTANT', partKind: 'text'},
    messageId: 'assistant-run-1',
    partId: 'p-1',
    open: true,
    closed: false,
    replay: 'delta',
    ...overrides
  }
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
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  installIdentityFixture({sessionId: '7001'})
  api.sessionStatus.mockResolvedValue('ALIVE')
  api.conversationFeedback.mockResolvedValue({})
  api.conversationStream.mockResolvedValue({terminal: false, reconnects: 0, finalizing: false})
  api.conversationEvents.mockResolvedValue({status: 'OK', events: [], highSeq: 0, lowSeq: 1})
  api.getContext.mockResolvedValue({
    sessionId: '7001', model: null, turnNo: 0, measuredAtMs: null, limitTokens: null,
    usedTokens: 0, percent: null, source: 'none', estimated: false,
    compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
  })
  api.confirm.mockResolvedValue({outcome: 'APPROVED'})
  api.cancel.mockResolvedValue({alreadyCancelled: false})
  api.feedbackSubmit.mockResolvedValue({saved: true, cancelled: false})
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('B6 Batch2B 首屏只读链', () => {
  it('sessionStatus → Snapshot + feedback 并行 → 按 coveredSeq 建连；零旧接口/零 POST', async () => {
    const order: string[] = []
    api.sessionStatus.mockImplementation(async () => {
      order.push('status')
      return 'ALIVE'
    })
    api.conversationSnapshot.mockImplementation(async () => {
      order.push('snapshot')
      return snapshot({
        messages: [
          {
            messageId: 'assistant-run-1',
            role: 'ASSISTANT',
            status: 'STREAMING',
            parts: [
              {partId: 'p-1', kind: 'text', payload: '半截', open: true, closed: false},
              {partId: 'tc-1', kind: 'tool_call', payload: JSON.stringify({id: 'tc-1', type: 'function', name: 'start_export', arguments: '{"a":1}'}), open: false, closed: true},
              {partId: 'tool_result:tc-1', kind: 'tool_result', payload: JSON.stringify({id: 'tc-1', name: 'start_export', responseData: '待确认'}), open: false, closed: true}
            ],
            metadata: {
              toolCallStates: {
                'tc-1': {kind: 'CONFIRM', status: 'PENDING', decision: null}
              }
            }
          }
        ],
        pendingCards: [{
          cardId: 'card-1', type: 'CONFIRM', runId: 'run-1', turnId: 'assistant-run-1',
          schemaVersion: 1, version: 2, status: 'PENDING', decision: null,
          toolCallId: 'tc-1', createdAtMs: 1700000000000
        }]
      })
    })
    api.conversationFeedback.mockImplementation(async () => {
      order.push('feedback')
      return {'assistant-run-1': -1}
    })
    api.conversationStream.mockImplementation(async () => {
      order.push('stream')
      return {terminal: false, reconnects: 0, finalizing: false}
    })
    const store = useAiStore()
    const loaded = await store.loadHistory()

    expect(loaded).toBe(true)
    expect(order[0]).toBe('status')
    expect(order.indexOf('snapshot')).toBeGreaterThan(0)
    expect(order.indexOf('feedback')).toBeGreaterThan(0)
    expect(order.indexOf('stream')).toBeGreaterThan(order.indexOf('snapshot'))
    expect(store.conversationVersion).toBe('1')
    expect(store.conversationCursor).toBe('5')
    expect(store.conversationActiveRunId).toBe('run-1')
    expect(store.messages.map((message) => message.role)).toEqual(['assistant'])
    expect(store.messages[0]?.feedback).toBe(-1)
    const tool = store.messages[0]?.parts.find((part) => part.kind === 'tool')
    expect(tool).toMatchObject({
      toolCallId: 'tc-1',
      name: 'start_export',
      cardId: 'card-1',
      cardVersion: 2,
      kind2: 'CONFIRM',
      status: 'pending',
      requiresAction: true
    })
    expect(store.conversationPendingCards).toHaveLength(1)
    const streamOptions = api.conversationStream.mock.calls[0]?.[2] as {
      cursor?: () => string
      expectedVersion?: () => string | number | null | undefined
      expectedRunId?: () => string | null | undefined
    }
    expect(streamOptions?.cursor?.()).toBe('5')
    expect(streamOptions?.expectedVersion?.()).toBe('1')
    expect(streamOptions?.expectedRunId?.()).toBe('run-1')

    for (const legacy of [
      'history', 'runsCurrent', 'uiSnapshot', 'reissueFrontendToolRequests',
      'frontendToolClaim', 'frontendToolResult', 'confirm', 'cancel', 'feedbackSubmit'
    ] as const) {
      expect(api[legacy]).not.toHaveBeenCalled()
    }
    const rawCache = sessionStorage.getItem('ai-feedback:7:71:7001')
    expect(rawCache).not.toBeNull()
    expect(JSON.parse(rawCache ?? '{}')).toEqual({'assistant-run-1': -1})
  })

  it('首屏反馈查询失败不阻断快照并保留缓存', async () => {
    sessionStorage.setItem('ai-feedback:7:71:7001', JSON.stringify({'assistant-run-1': 1}))
    api.conversationSnapshot.mockResolvedValue(snapshot())
    api.conversationFeedback.mockRejectedValue(new Error('network'))
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(store.messages).toHaveLength(2)
    expect(store.messages[1]?.feedback).toBeUndefined()
    expect(JSON.parse(sessionStorage.getItem('ai-feedback:7:71:7001') ?? '{}')).toEqual({'assistant-run-1': 1})
  })
})

describe('B6 Batch2B 跨代次回放', () => {
  it('version1/runR1 cursor=N-1 → 旧terminal N → 新run N+1：不提前关闭，RUN_SWITCH 单飞 resnapshot 到 version2/runR2', async () => {
    const encoder = new TextEncoder()
    let snapshotCalls = 0
    api.conversationSnapshot.mockImplementation(async () => {
      snapshotCalls += 1
      if (snapshotCalls === 1) {
        return snapshot({version: 1, coveredSeq: 5, activeRunId: 'run-1', runStatus: 'RUNNING'})
      }
      return snapshot({
        version: 2,
        coveredSeq: 7,
        activeRunId: 'run-2',
        runStatus: 'RUNNING',
        messages: [{
          messageId: 'assistant-run-2',
          role: 'ASSISTANT',
          status: 'STREAMING',
          parts: [{partId: 'p-2', kind: 'text', payload: '新一轮', open: true, closed: false}],
          metadata: {}
        }],
        pendingCards: []
      })
    })
    const requests: string[] = []
    const oldTerminal = {
      conversationId: '7001',
      version: 1,
      eventSeq: 6,
      runId: 'run-1',
      kind: 'terminal',
      payload: {outcome: 'DONE'}
    }
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      requests.push(url)
      if (requests.length === 1) {
        const body = new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(encoder.encode(`data: ${JSON.stringify(oldTerminal)}\n\n`))
            controller.close()
          }
        })
        return Promise.resolve(new Response(body, {
          status: 200,
          headers: {'content-type': 'text/event-stream', 'X-High-Seq': '7'}
        }))
      }
      if (requests.length === 2 || requests.length === 3) {
        return Promise.resolve(new Response(
          JSON.stringify({status: 'RUN_SWITCH', events: [], highSeq: 7, lowSeq: 1}),
          {status: 503, headers: {'content-type': 'application/json', 'Retry-After': '0'}}
        ))
      }
      return Promise.resolve(new Response(new ReadableStream<Uint8Array>({start() {}}), {
        status: 200,
        headers: {'content-type': 'text/event-stream', 'X-High-Seq': '7'}
      }))
    })
    vi.stubGlobal('fetch', fetchMock)
    let terminalClosed = 0
    const optionReturns: Array<{cursor?: string; version?: string; run?: string}> = []
    api.conversationStream.mockImplementation((sid: string, handlers: ConversationStreamHandlers, options: ConversationStreamOptions) => {
      optionReturns.push({
        cursor: String(typeof options.cursor === 'function' ? options.cursor() : (options.cursor ?? '')),
        version: String(typeof options.expectedVersion === 'function'
          ? (options.expectedVersion() ?? '')
          : (options.expectedVersion ?? '')),
        run: typeof options.expectedRunId === 'function'
          ? (options.expectedRunId() ?? undefined)
          : (options.expectedRunId ?? undefined)
      })
      const closeHandler = handlers.onClose
      const wrapped: ConversationStreamHandlers = {
        ...handlers,
        onClose: (info) => {
          if (info.terminal) {
            terminalClosed += 1
          }
          closeHandler?.(info)
        }
      }
      return streamConversationEvents(sid, wrapped, {
        ...options,
        reconnectDelayMs: () => 0,
        sleep: async () => undefined
      })
    })

    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(optionReturns[0]).toEqual({cursor: '5', version: '1', run: 'run-1'})

    await vi.waitFor(() => expect(api.conversationSnapshot).toHaveBeenCalledTimes(2))
    await vi.waitFor(() => expect(store.conversationVersion).toBe('2'))
    await vi.waitFor(() => expect(store.conversationCursor).toBe('7'))
    await vi.waitFor(() => expect(requests.length).toBeGreaterThanOrEqual(4))

    expect(requests[0]).toContain('cursor=5')
    expect(requests[0]).toContain('expectedVersion=1')
    expect(requests[0]).toContain('expectedRunId=run-1')
    expect(requests[1]).toContain('cursor=6')
    expect(requests[1]).toContain('expectedVersion=1')
    expect(requests[1]).toContain('expectedRunId=run-1')
    expect(requests[2]).toContain('expectedVersion=1')
    expect(requests[2]).toContain('expectedRunId=run-1')
    expect(requests[3]).toContain('cursor=7')
    expect(requests[3]).toContain('expectedVersion=2')
    expect(requests[3]).toContain('expectedRunId=run-2')
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(2)
    expect(store.conversationActiveRunId).toBe('run-2')
    expect(terminalClosed).toBe(0)
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery).toBeNull()
    store.resetConversationState()
  })
})

describe('B6 Batch2B Snapshot 去重与整体替换', () => {
  it('(version, coveredSeq) 同一二元组只应用一次；旧 version/同 version 更低 coveredSeq 丢弃；更高 coveredSeq 允许', () => {
    const store = useAiStore()
    expect(store.applyConversationSnapshot(snapshot())).toBe(true)
    expect(store.conversationCursor).toBe('5')
    expect(store.messages[1]?.content).toBe('半截')

    expect(store.applyConversationSnapshot(snapshot())).toBe(false)
    expect(store.applyConversationSnapshot(snapshot({
      coveredSeq: 4,
      messages: [{messageId: 'late', role: 'USER', status: 'CLOSED', parts: [{partId: 'x', kind: 'text', payload: '迟到', open: false, closed: true}], metadata: {}}]
    }))).toBe(false)
    expect(store.messages[1]?.content).toBe('半截')

    expect(store.applyConversationSnapshot(snapshot({
      coveredSeq: 8,
      messages: [{messageId: 'm-new', role: 'USER', status: 'CLOSED', parts: [{partId: 'n', kind: 'text', payload: '更新', open: false, closed: true}], metadata: {}}]
    }))).toBe(true)
    expect(store.conversationCursor).toBe('8')
    expect(store.messages.map((message) => message.content)).toEqual(['更新'])

    expect(store.applyConversationSnapshot(snapshot({
      version: 0,
      coveredSeq: 9,
      messages: []
    }))).toBe(false)
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 1,
      activeRunId: 'run-2',
      messages: [{messageId: 'm-2', role: 'USER', status: 'CLOSED', parts: [{partId: 'n2', kind: 'text', payload: '新一轮', open: false, closed: true}], metadata: {}}]
    }))).toBe(true)
    expect(store.conversationVersion).toBe('2')
    expect(store.conversationCursor).toBe('1')
    expect(store.conversationActiveRunId).toBe('run-2')
  })
})

describe('B6 Batch2B Delta 应用与消息级 replay reset', () => {
  it('只按 version/runId/eventSeq+1 严格连续应用；重复/旧帧丢弃；full 只清该消息 parts 重建', () => {
    const store = useAiStore()
    store.applyConversationSnapshot(snapshot())

    expect(store.applyConversationDelta(partDelta())).toBe(true)
    expect(store.conversationCursor).toBe('6')
    expect(store.messages[1]?.content).toBe('半截 world')
    expect(store.messages[0]?.content).toBe('你好')

    expect(store.applyConversationDelta(partDelta())).toBe(false)
    expect(store.applyConversationDelta(partDelta({eventSeq: 5}))).toBe(false)
    expect(store.conversationCursor).toBe('6')

    expect(store.applyConversationDelta(partDelta({
      eventSeq: 7,
      replay: 'full',
      payload: {content: '重置', role: 'ASSISTANT', partKind: 'text'}
    }))).toBe(true)
    expect(store.conversationCursor).toBe('7')
    expect(store.messages[1]?.parts.filter((part) => part.kind === 'text').map((part) => part.text)).toEqual(['重置'])
    expect(store.messages[0]?.content).toBe('你好')

    expect(store.applyConversationDelta(partDelta({
      eventSeq: 8,
      payload: {delta: '!', role: 'ASSISTANT', partKind: 'text'}
    }))).toBe(true)
    expect(store.messages[1]?.content).toBe('重置!')
    expect(store.applyConversationDelta({
      conversationId: '7001', version: 1, eventSeq: 9, runId: 'other-run', kind: 'terminal', payload: {status: 'DONE'}
    })).toBe(false)
    expect(store.conversationCursor).toBe('8')
  })

  it('gap 单飞 resnapshot：期间缓存后续 Delta，Snapshot 到达后只回放 coveredSeq 之后且 version/run 匹配者', async () => {
    const store = useAiStore()
    store.applyConversationSnapshot(snapshot())
    const pending = deferred<ConversationSnapshot>()
    api.conversationSnapshot.mockReturnValueOnce(pending.promise)

    // 缺少 eventSeq 6 的 7 ⇒ gap
    expect(store.applyConversationDelta(partDelta({
      eventSeq: 7,
      payload: {content: 'gap', role: 'ASSISTANT', partKind: 'text'}
    }))).toBe(false)
    expect(store.conversationResnapshotting).toBe(true)
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(1)

    // 单飞期间后续 Delta 只缓存，不再触发第二个快照
    expect(store.applyConversationDelta(partDelta({
      eventSeq: 8,
      messageId: 'm-2',
      partId: 'p-2',
      payload: {content: 'buffered', role: 'ASSISTANT', partKind: 'text'}
    }))).toBe(false)
    expect(store.applyConversationDelta(partDelta({
      eventSeq: 9,
      version: 2,
      runId: 'run-2',
      payload: {content: 'other-version', role: 'ASSISTANT', partKind: 'text'}
    }))).toBe(false)
    expect(store.applyConversationDelta(partDelta({
      eventSeq: 8,
      messageId: 'm-2',
      partId: 'p-2',
      payload: {content: 'buffered', role: 'ASSISTANT', partKind: 'text'}
    }))).toBe(false)
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(1)

    const flight = store.requestConversationResnapshot()
    pending.resolve(snapshot({
      coveredSeq: 7,
      messages: [
        {messageId: 'm-user', role: 'USER', status: 'CLOSED', parts: [{partId: 'p-user', kind: 'text', payload: '你好', open: false, closed: true}], metadata: {}},
        {messageId: 'm-2', role: 'ASSISTANT', status: 'STREAMING', parts: [{partId: 'p-2', kind: 'text', payload: '', open: true, closed: false}], metadata: {}}
      ]
    }))
    expect(await flight).toBe(true)
    expect(store.conversationResnapshotting).toBe(false)
    expect(store.conversationCursor).toBe('8')
    expect(store.messages.find((message) => message.messageId === 'm-2')?.content).toBe('buffered')
    expect(store.messages.some((message) => message.messageId === 'assistant-run-1')).toBe(false)
  })
})

describe('B6 Batch2B 终态 503 Replay-After 与显式动作', () => {
  it('快照终态 503 按 Retry-After 自动重试一次，仍失败进入收尾提示且无技术文案', async () => {
    api.conversationSnapshot
      .mockRejectedValueOnce(new ApiError('正在收尾，可稍后刷新', 503, 'AI_REDIS_UNAVAILABLE', {code: 'AI_REDIS_UNAVAILABLE'}, 1))
      .mockRejectedValueOnce(new ApiError('正在收尾，可稍后刷新', 503, 'AI_REDIS_UNAVAILABLE', {code: 'AI_REDIS_UNAVAILABLE'}, 1))
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(false)
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(2)
    expect(store.conversationFinalizing).toBe(true)
    expect(store.manualRecovery?.reason).toBe('finalizing')
  })

  it('快照终态 503 首次失败后按 Retry-After 重试成功', async () => {
    api.conversationSnapshot
      .mockRejectedValueOnce(new ApiError('正在收尾，可稍后刷新', 503, 'AI_REDIS_UNAVAILABLE', {code: 'AI_REDIS_UNAVAILABLE'}, 1))
      .mockResolvedValueOnce(snapshot())
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(2)
    expect(store.conversationFinalizing).toBe(false)
    expect(store.messages).toHaveLength(2)
  })

  it('停止与确认仍是显式动作：仍调用 cancel / confirm，不在刷新路径自动触发', async () => {
    const store = useAiStore()
    api.conversationSnapshot.mockResolvedValue(snapshot({
      runStatus: 'RUNNING',
      pendingCards: [{
        cardId: 'card-1', type: 'CONFIRM', runId: 'run-1', turnId: 'assistant-run-1',
        schemaVersion: 1, version: 2, status: 'PENDING', decision: null,
        toolCallId: 'tc-1', createdAtMs: 1
      }],
      messages: [
        {
          messageId: 'assistant-run-1', role: 'ASSISTANT', status: 'STREAMING',
          parts: [
            {partId: 'tc-1', kind: 'tool_call', payload: JSON.stringify({id: 'tc-1', type: 'function', name: 'start_export', arguments: '{}'}), open: false, closed: true},
            {partId: 'tr-1', kind: 'tool_result', payload: JSON.stringify({id: 'tc-1', name: 'start_export', responseData: ''}), open: false, closed: true}
          ],
          metadata: {toolCallStates: {'tc-1': {kind: 'CONFIRM', status: 'PENDING'}}}
        }
      ]
    }))
    expect(await store.loadHistory()).toBe(true)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()

    await store.confirm(true, undefined, 'tc-1')
    expect(api.confirm).toHaveBeenCalledWith(
      expect.objectContaining({
        conversationId: '7001', runId: 'run-1', cardId: 'card-1', decision: 'APPROVE', expectedVersion: 2
      }),
      expect.anything()
    )
    await store.stop()
    expect(api.cancel).toHaveBeenCalledWith('run-1', expect.anything())
  })
})

describe('B6 Batch2B feedback 去 excerpt 与缓存校正', () => {
  it('submitFeedback 请求不含 excerpt；支持 reasonCode', async () => {
    const store = useAiStore()
    const saved = await store.submitFeedback('assistant-run-1', 1, 'helpful')
    expect(saved).toBe(true)
    expect(api.feedbackSubmit).toHaveBeenCalledWith({
      messageId: 'assistant-run-1',
      sessionId: '7001',
      rating: 1,
      reasonCode: 'helpful'
    })
    const request = api.feedbackSubmit.mock.calls[0]?.[0] as Record<string, unknown>
    expect(request).not.toHaveProperty('excerpt')
  })
})
