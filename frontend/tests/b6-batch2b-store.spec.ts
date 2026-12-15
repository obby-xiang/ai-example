import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { streamConversationEvents } from '@/api/sse'
import type { ConversationStreamHandlers, ConversationStreamOptions } from '@/api/sse'
import { useAiStore } from './d21-wire-store-fixture'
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
    tabId: null,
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
    tabId: null,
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
  it('version1/runR1 cursor=N-1 → 旧terminal N 不提前关闭，非终态 EOF 单飞 resnapshot 到 version2/runR2 并用新 cursor/version 重连', async () => {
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
      tabId: null,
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
      return Promise.resolve(new Response(new ReadableStream<Uint8Array>({start() {}}), {
        status: 200,
        headers: {'content-type': 'text/event-stream', 'X-High-Seq': '7'}
      }))
    })
    vi.stubGlobal('fetch', fetchMock)
    let terminalClosed = 0
    const resnapshotReasons: string[] = []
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
        onResnapshotRequired: (reason, error) => {
          resnapshotReasons.push(reason)
          handlers.onResnapshotRequired?.(reason, error)
        },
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
    await vi.waitFor(() => expect(requests.length).toBe(2))

    expect(requests[0]).toContain('cursor=5')
    expect(requests[0]).toContain('expectedVersion=1')
    expect(requests[0]).toContain('expectedRunId=run-1')
    expect(requests[1]).toContain('cursor=7')
    expect(requests[1]).toContain('expectedVersion=2')
    expect(requests[1]).toContain('expectedRunId=run-2')
    expect(optionReturns[1]).toEqual({cursor: '7', version: '2', run: 'run-2'})
    expect(resnapshotReasons).toEqual(['STREAM_EOF'])
    expect(fetchMock).toHaveBeenCalledTimes(2)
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

describe('B8 canonical Snapshot 与实时 assistant 恢复去重', () => {
  it('运行中 Snapshot 接管同 run 宿主后，实时 done 收敛原宿主且迟到正文不重复', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-1', sessionId: '7001', seq: '1'} as never)
    store.handleFrame({type: 'delta', runId: 'run-1', seq: '2', text: '半截'} as never)

    expect(store.applyConversationSnapshot(snapshot({
      coveredSeq: 6,
      messages: [{
        messageId: 'assistant-run-1',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-1', kind: 'text', payload: '完整回答', open: false, closed: true}],
        metadata: {}
      }]
    }))).toBe(true)

    store.handleFrame({type: 'done', runId: 'run-1', seq: '7', cancelled: false} as never, live.id)
    store.handleFrame({type: 'delta', runId: 'run-1', seq: '8', text: '重复正文'} as never)

    expect(store.messages.filter((message) => message.role === 'assistant')).toHaveLength(1)
    expect(store.messages[0]).toMatchObject({
      id: live.id,
      messageId: 'assistant-run-1',
      runId: 'run-1',
      content: '完整回答',
      streaming: false,
      done: true
    })
    expect(store.loading).toBe(false)
  })

  it('失败 Snapshot 到达后，原实时连接的错误帧仍在同一宿主保留错误卡', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.handleFrame({type: 'start', runId: 'run-1', sessionId: '7001', seq: '1'} as never)
    store.handleFrame({type: 'delta', runId: 'run-1', seq: '2', text: '半截回答'} as never)

    expect(store.applyConversationSnapshot(snapshot({
      coveredSeq: 6,
      activeRunId: null,
      runStatus: 'FAILED',
      messages: [{
        messageId: 'assistant-run-1',
        role: 'ASSISTANT',
        status: 'CLOSED',
        parts: [{partId: 'p-1', kind: 'text', payload: '半截回答', open: false, closed: true}],
        metadata: {}
      }]
    }))).toBe(true)

    store.handleFrame({
      type: 'error', runId: 'run-1', seq: '7',
      code: 'UPSTREAM_STREAM_ERROR_AFTER_PARTIAL', message: '上游连接中断'
    } as never, live.id)

    expect(store.messages.filter((message) => message.role === 'assistant')).toHaveLength(1)
    expect(store.messages[0]).toMatchObject({
      id: live.id,
      content: '半截回答',
      code: 'UPSTREAM_STREAM_ERROR_AFTER_PARTIAL',
      streaming: false,
      done: true
    })
    expect(store.messages[0]?.errorCard).not.toBeNull()
    expect(store.loading).toBe(false)
  })
})

describe('H10 Snapshot 展示投影去重与宿主 id 续用', () => {
  it('同 turn continuation 去重：保留 B1 正文，只过滤 aux 相同 kind+payload 的 text/reasoning，保留不同正文与工具', () => {
    const turnId = '72503b90-7e20-4976-953b-08866c058834'
    const store = useAiStore()
    const raw = snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${turnId}:m1:text`, kind: 'text', payload: '问题', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [
            {partId: `${turnId}:m2:text`, kind: 'text', payload: '重复正文', open: false, closed: true},
            {partId: `${turnId}:m2:reasoning`, kind: 'reasoning', payload: '重复思考', open: false, closed: true}
          ],
          metadata: {}
        },
        {
          messageId: 'assistant-run-new',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [
            {partId: 'text', kind: 'text', payload: '重复正文', open: false, closed: true},
            {partId: 'reasoning', kind: 'reasoning', payload: '重复思考', open: false, closed: true},
            {partId: 'text-2', kind: 'text', payload: '补充正文', open: false, closed: true},
            {
              partId: 'tc-1',
              kind: 'tool_call',
              payload: JSON.stringify({id: 'tc-1', type: 'function', name: 'start_export', arguments: '{}'}),
              open: false,
              closed: true
            }
          ],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:tc-1', type: 'TOOL', runId: 'run-new', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-1', createdAtMs: 1
      }]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(2)
    const b1 = assistants.find((message) => message.messageId === `${turnId}:m2`)
    expect(b1).toMatchObject({content: '重复正文', reasoning: '重复思考'})
    expect(b1?.parts.map((part) => part.kind)).toEqual(['text', 'reasoning'])
    const aux = assistants.find((message) => message.messageId === 'assistant-run-new')
    expect(aux).toBeDefined()
    expect(aux?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')).toBe(true)
    expect(aux?.parts.filter((part) => part.kind === 'text').map((part) => part.text)).toEqual(['补充正文'])
    expect(aux?.parts.some((part) => part.kind === 'reasoning')).toBe(false)
    expect(aux?.content).toBe('补充正文')
    expect(aux?.reasoning).toBe('')
    expect(raw.messages[2]?.parts).toHaveLength(4)
  })

  it('aux 过滤后无 parts 时移除；不同 turn 的同文 B1 不被全局误删', () => {
    const turn1 = 'turn-1'
    const turn2 = 'turn-2'
    const store = useAiStore()
    const raw = snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turn1}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${turn1}:m1:text`, kind: 'text', payload: '问题1', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turn1}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: `${turn1}:m2:text`, kind: 'text', payload: '同一句', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: 'assistant-run-new',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'text', kind: 'text', payload: '同一句', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turn2}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${turn2}:m1:text`, kind: 'text', payload: '问题2', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turn2}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: `${turn2}:m2:text`, kind: 'text', payload: '同一句', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:tc-aux', type: 'TOOL', runId: 'run-new', turnId: turn1,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-aux', createdAtMs: 1
      }]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    expect(store.messages.map((message) => message.messageId)).toEqual([
      `${turn1}:m1`, `${turn1}:m2`, `${turn2}:m1`, `${turn2}:m2`
    ])
    expect(store.messages.filter((message) => message.role === 'assistant').map((message) => message.content))
      .toEqual(['同一句', '同一句'])
    expect(store.messages.some((message) => message.messageId === 'assistant-run-new')).toBe(false)
    expect(raw.messages).toHaveLength(5)
  })

  it('B1 <turnId>:mN 跨 run 复用 previousActiveHost id 并承接同 turn 待决卡，不新建错配宿主', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    store.handleFrame({
      type: 'delta', runId: 'run-old', seq: '2', text: '好的，本轮已完成，请查看上方的结果。'
    } as never)
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-old',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-old', kind: 'text', payload: '旧正文', open: true, closed: false}],
        metadata: {}
      }],
      pendingCards: []
    }))).toBe(true)
    const turnId = '72503b90-7e20-4976-953b-08866c058834'
    const raw = snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${turnId}:m1:text`, kind: 'text', payload: '导出向导', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: `${turnId}:m2:text`, kind: 'text', payload: '好的，本轮已完成，请查看上方的结果。', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: 'assistant-run-new',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'text', kind: 'text', payload: '好的，本轮已完成，请查看上方的结果。', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: [
        {
          cardId: 'tool:call-stub-1', type: 'TOOL', runId: 'run-old', turnId,
          schemaVersion: 1, version: 1, status: 'APPROVED', decision: 'APPROVED',
          toolCallId: 'call-stub-1', createdAtMs: 1
        },
        {
          cardId: 'tool:host-start-export-1', type: 'TOOL', runId: 'run-old', turnId,
          schemaVersion: 1, version: 1, status: 'APPROVED', decision: 'APPROVED',
          toolCallId: 'host-start-export-1', createdAtMs: 2
        }
      ]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(2)
    const b1 = assistants.find((message) => message.messageId === `${turnId}:m2`)
    expect(b1?.id).toBe(live.id)
    expect(b1?.content).toBe('好的，本轮已完成，请查看上方的结果。')
    expect(b1?.parts.filter((part) => part.kind === 'tool').map((part) => part.toolCallId))
      .toEqual(['call-stub-1', 'host-start-export-1'])
    const aux = assistants.find((message) => message.messageId === 'assistant-run-new')
    expect(aux?.content).toBe('好的，本轮已完成，请查看上方的结果。')
    expect(assistants.some((message) => message.messageId === turnId)).toBe(false)
  })

  it('中间 RUNNING 快照后再到 IDLE 快照：B1 已桥接的原气泡 id 按同 messageId 保留', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-old',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-old', kind: 'text', payload: '旧正文', open: true, closed: false}],
        metadata: {}
      }],
      pendingCards: []
    }))).toBe(true)
    const turnId = '72503b90-7e20-4976-953b-08866c058834'
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 8,
      activeRunId: 'run-new',
      runStatus: 'RUNNING',
      messages: [
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{
            partId: 'tool-start-export',
            kind: 'tool_call',
            payload: JSON.stringify({
              id: 'host-start-export-1', type: 'function', name: 'start_export', arguments: '{}'
            }),
            open: false,
            closed: true
          }],
          metadata: {
            toolCallStates: {
              'host-start-export-1': {name: 'start_export', kind: 'CONFIRM', status: 'PENDING'}
            }
          }
        },
        {
          messageId: 'assistant-run-new',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'text', kind: 'text', payload: '好的，本轮已完成，请查看上方的结果。', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:host-start-export-1', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'APPROVED', decision: 'APPROVED',
        toolCallId: 'host-start-export-1', createdAtMs: 1
      }]
    }))).toBe(true)
    const bridged = store.messages.find((message) => message.messageId === `${turnId}:m2`)
    expect(bridged?.id).toBe(live.id)

    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${turnId}:m1:text`, kind: 'text', payload: '导出向导', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: `${turnId}:m2:text`, kind: 'text', payload: '好的，本轮已完成，请查看上方的结果。', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: 'assistant-run-new',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'text', kind: 'text', payload: '好的，本轮已完成，请查看上方的结果。', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:host-start-export-1', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'APPROVED', decision: 'APPROVED',
        toolCallId: 'host-start-export-1', createdAtMs: 1
      }]
    }))).toBe(true)

    const b1 = store.messages.find((message) => message.messageId === `${turnId}:m2`)
    expect(b1?.id).toBe(live.id)
    expect(b1?.content).toBe('好的，本轮已完成，请查看上方的结果。')
    const retainedTool = b1?.parts.find(
      (part) => part.kind === 'tool' && part.toolCallId === 'host-start-export-1'
    )
    expect(retainedTool).toMatchObject({name: 'start_export', kind2: 'CONFIRM'})
    const aux = store.messages.find((message) => message.messageId === 'assistant-run-new')
    expect(aux?.content).toBe('好的，本轮已完成，请查看上方的结果。')
  })

  it('同 run aux 已复用 previousActiveHost id 时，同 turn B1 不重复占用同一 id', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-old',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-old', kind: 'text', payload: '旧正文', open: true, closed: false}],
        metadata: {}
      }],
      pendingCards: []
    }))).toBe(true)
    const turnId = '337094a1-52b2-48d3-92c2-1db082e13012'
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 7,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{
            partId: 'tool-call-def-form',
            kind: 'tool_call',
            payload: JSON.stringify({
              id: 'host-def-form-1', type: 'function', name: 'generative_form', arguments: '{}'
            }),
            open: false,
            closed: true
          }],
          metadata: {}
        },
        {
          messageId: 'assistant-run-old',
          role: 'ASSISTANT',
          status: 'STREAMING',
          parts: [{
            partId: 'tool-part-old',
            kind: 'tool_call',
            payload: JSON.stringify({
              id: 'call-stub-1', type: 'function', name: 'start_export', arguments: '{}'
            }),
            open: true,
            closed: false
          }],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:call-stub-1', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'call-stub-1', createdAtMs: 1
      }]
    }))).toBe(true)

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(2)
    expect(new Set(store.messages.map((message) => message.id)).size).toBe(store.messages.length)
    const aux = assistants.find((message) => message.messageId === 'assistant-run-old')
    expect(aux?.id).toBe(live.id)
    const b1 = assistants.find((message) => message.messageId === `${turnId}:m1`)
    expect(b1?.id).toBe(`${turnId}:m1`)
  })

  it('applyConversationPendingCards 新建合成宿主不参与 id 复用', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    const turnId = 'turn-synthetic'
    const raw = snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [{
        messageId: `${turnId}:m1`,
        role: 'USER',
        status: 'CLOSED',
        parts: [{partId: `${turnId}:m1:text`, kind: 'text', payload: '问题', open: false, closed: true}],
        metadata: {}
      }],
      pendingCards: [{
        cardId: 'card-syn', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-syn', createdAtMs: 1
      }]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    const synthetic = store.messages.find((message) => message.role === 'assistant')
    expect(synthetic?.id).toBe(turnId)
    expect(synthetic?.messageId).toBe(turnId)
    expect(synthetic?.runId).toBe('run-old')
    expect(synthetic?.id).not.toBe(live.id)
    expect(synthetic?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-syn')).toBe(true)
  })

  it('新轮同文 aux 无明确 turn 归属时保留，不被归入上一轮 B1 去重', () => {
    const oldTurn = 'turn-old'
    const store = useAiStore()
    const raw = snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${oldTurn}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${oldTurn}:m1:text`, kind: 'text', payload: '旧问题', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${oldTurn}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: `${oldTurn}:m2:text`, kind: 'text', payload: '同一句', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: 'assistant-run-new',
          role: 'ASSISTANT',
          status: 'STREAMING',
          parts: [{partId: 'text', kind: 'text', payload: '同一句', open: true, closed: false}],
          metadata: {}
        }
      ],
      pendingCards: []
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    expect(store.messages.map((message) => message.messageId)).toEqual([
      `${oldTurn}:m1`, `${oldTurn}:m2`, 'assistant-run-new'
    ])
    expect(store.messages.find((message) => message.messageId === 'assistant-run-new')?.content).toBe('同一句')
  })

  it('同 run 两条 assistant 共用旧 id 时 usedIds 只允许一条复用，禁止重复 data-testid', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-old',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-old', kind: 'text', payload: '旧', open: true, closed: false}],
        metadata: {}
      }],
      pendingCards: []
    }))).toBe(true)
    const turnId = 'turn-dup'
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'a', kind: 'text', payload: 'A', open: false, closed: true}],
          metadata: {runId: 'run-old'}
        },
        {
          messageId: 'assistant-run-old',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'b', kind: 'text', payload: 'B', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: []
    }))).toBe(true)

    expect(new Set(store.messages.map((message) => message.id)).size).toBe(store.messages.length)
    expect(store.messages.filter((message) => message.id === live.id)).toHaveLength(1)
  })

  it('保留旧工具详情前全目标消息查重：另一 canonical 消息已有同 toolCallId 时不复制', () => {
    const store = useAiStore()
    const turnId = 'turn-tool-dup'
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [{
        messageId: `${turnId}:m2`,
        role: 'ASSISTANT',
        status: 'CLOSED',
        parts: [{
          partId: 'tool-start-export',
          kind: 'tool_call',
          payload: JSON.stringify({
            id: 'tc-1', type: 'function', name: 'start_export', arguments: '{}'
          }),
          open: false,
          closed: true
        }],
        metadata: {
          toolCallStates: {'tc-1': {name: 'start_export', kind: 'CONFIRM', status: 'PENDING'}}
        }
      }],
      pendingCards: []
    }))).toBe(true)
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: 'u', kind: 'text', payload: '问题', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 't', kind: 'text', payload: '完成', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: 'assistant-run-holder',
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{
            partId: 'tc-holder',
            kind: 'tool_call',
            payload: JSON.stringify({
              id: 'tc-1', type: 'function', name: 'start_export', arguments: '{}'
            }),
            open: false,
            closed: true
          }],
          metadata: {
            toolCallStates: {'tc-1': {name: 'start_export', kind: 'CONFIRM', status: 'PENDING'}}
          }
        }
      ],
      pendingCards: [{
        cardId: 'tool:tc-1', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-1', createdAtMs: 1
      }]
    }))).toBe(true)

    const b1 = store.messages.find((message) => message.messageId === `${turnId}:m2`)
    expect(b1?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')).toBe(false)
    const holders = store.messages.filter(
      (message) => message.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')
    )
    expect(holders).toHaveLength(1)
    expect(holders[0]?.messageId).toBe('assistant-run-holder')
  })

  it('多 assistant 同 turn 无唯一宿主时不复用 activeHost id、不复制旧工具详情、卡片建合成宿主', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-old',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{
          partId: 'tool-old',
          kind: 'tool_call',
          payload: JSON.stringify({
            id: 'tc-1', type: 'function', name: 'start_export', arguments: '{}'
          }),
          open: false,
          closed: true
        }],
        metadata: {
          toolCallStates: {'tc-1': {name: 'start_export', kind: 'CONFIRM', status: 'PENDING'}}
        }
      }],
      pendingCards: []
    }))).toBe(true)
    const turnId = 'turn-multi'
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: 'u', kind: 'text', payload: '问题', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'a', kind: 'text', payload: '第一段', open: false, closed: true}],
          metadata: {}
        },
        {
          messageId: `${turnId}:m3`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'b', kind: 'text', payload: '第二段', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:tc-1', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-1', createdAtMs: 1
      }]
    }))).toBe(true)

    const m2 = store.messages.find((message) => message.messageId === `${turnId}:m2`)
    const m3 = store.messages.find((message) => message.messageId === `${turnId}:m3`)
    expect(m2?.id).toBe(`${turnId}:m2`)
    expect(m3?.id).toBe(`${turnId}:m3`)
    expect(store.messages.some((message) => message.id === live.id)).toBe(false)
    expect(m2?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')).toBe(false)
    expect(m3?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')).toBe(false)
    const synthetic = store.messages.find(
      (message) => message.role === 'assistant' && message.messageId === turnId
    )
    expect(synthetic?.id).toBe(turnId)
    expect(store.messages.flatMap(
      (message) => message.parts.filter((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')
    )).toHaveLength(1)
    expect(new Set(store.messages.map((message) => message.id)).size).toBe(store.messages.length)
  })

  it('pendingCards runId 命中多条 assistant 时不择一，创建合成宿主', () => {
    const store = useAiStore()
    const turnId = 'turn-run-multi'
    const raw = snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'a', kind: 'text', payload: 'A', open: false, closed: true}],
          metadata: {runId: 'run-shared'}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'b', kind: 'text', payload: 'B', open: false, closed: true}],
          metadata: {runId: 'run-shared'}
        }
      ],
      pendingCards: [{
        cardId: 'tool:tc-shared', type: 'TOOL', runId: 'run-shared', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-shared', createdAtMs: 1
      }]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    expect(store.messages.find((message) => message.messageId === `${turnId}:m1`)
      ?.parts.some((part) => part.kind === 'tool')).toBe(false)
    expect(store.messages.find((message) => message.messageId === `${turnId}:m2`)
      ?.parts.some((part) => part.kind === 'tool')).toBe(false)
    const synthetic = store.messages.find((message) => message.messageId === turnId)
    expect(synthetic?.id).toBe(turnId)
    expect(synthetic?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-shared')).toBe(true)
  })

  it('同 turn 空 assistant 不构成歧义：唯一非空 B1 assistant 承接 activeHost id 与卡片', () => {
    const store = useAiStore()
    const live = store.appendAssistantMessage()
    store.loading = true
    store.handleFrame({type: 'start', runId: 'run-old', sessionId: '7001', seq: '1'} as never)
    expect(store.applyConversationSnapshot(snapshot({
      version: 1,
      coveredSeq: 5,
      activeRunId: 'run-old',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-old',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{partId: 'p-old', kind: 'text', payload: '旧正文', open: true, closed: false}],
        metadata: {}
      }],
      pendingCards: []
    }))).toBe(true)
    const turnId = 'turn-empty-sibling'
    expect(store.applyConversationSnapshot(snapshot({
      version: 2,
      coveredSeq: 10,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${turnId}:m1`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [],
          metadata: {timestamp: '1'}
        },
        {
          messageId: `${turnId}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [{partId: 'text', kind: 'text', payload: '好的，本轮已完成。', open: false, closed: true}],
          metadata: {}
        }
      ],
      pendingCards: [{
        cardId: 'tool:tc-1', type: 'TOOL', runId: 'run-old', turnId,
        schemaVersion: 1, version: 1, status: 'PENDING', decision: null,
        toolCallId: 'tc-1', createdAtMs: 1
      }]
    }))).toBe(true)

    const emptySibling = store.messages.find((message) => message.messageId === `${turnId}:m1`)
    expect(emptySibling?.id).toBe(`${turnId}:m1`)
    const host = store.messages.find((message) => message.messageId === `${turnId}:m2`)
    expect(host?.id).toBe(live.id)
    expect(host?.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-1')).toBe(true)
    expect(store.messages.some((message) => message.messageId === turnId)).toBe(false)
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
