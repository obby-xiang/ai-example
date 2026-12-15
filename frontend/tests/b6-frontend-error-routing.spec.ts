import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from './d21-wire-store-fixture'
import { streamConversationEvents, type ConversationStreamHandlers, type ConversationStreamOptions } from '@/api/sse'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ConversationSnapshot } from '@/types/sse'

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

vi.mock('@/api/ai', () => ({aiApi: api}))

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
    messages: [{
      messageId: 'assistant-run-1',
      role: 'ASSISTANT',
      status: 'STREAMING',
      parts: [{partId: 'p-1', kind: 'text', payload: 'A', open: true, closed: false}],
      metadata: {}
    }],
    pendingCards: [],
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

function json503(body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status: 503,
    headers: {
      'content-type': 'application/json',
      'Retry-After': '0'
    }
  })
}

function openStream(): Response {
  const body = new ReadableStream<Uint8Array>({start() {}})
  return new Response(body, {
    status: 200,
    headers: {
      'content-type': 'text/event-stream',
      'X-High-Seq': '6'
    }
  })
}

function eofStream(): Response {
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.close()
    }
  })
  return new Response(body, {
    status: 200,
    headers: {
      'content-type': 'text/event-stream',
      'X-High-Seq': '6'
    }
  })
}

function terminalStream(payload: unknown): Response {
  const encoder = new TextEncoder()
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(encoder.encode(`data: ${JSON.stringify(payload)}\n\n`))
      controller.close()
    }
  })
  return new Response(body, {
    status: 200,
    headers: {
      'content-type': 'text/event-stream',
      'X-High-Seq': '6'
    }
  })
}

function install503(body: unknown, extraSnapshot?: Promise<ConversationSnapshot>): {
  fetchMock: ReturnType<typeof vi.fn>
  snapshotCalls: () => number
} {
  let snapshotCalls = 0
  api.conversationSnapshot.mockImplementation(async () => {
    snapshotCalls += 1
    if (snapshotCalls === 1 || extraSnapshot === undefined) {
      return snapshot()
    }
    return extraSnapshot
  })
  api.conversationStream.mockImplementation((sid, handlers, options) =>
    streamConversationEvents(sid, handlers, options))
  let fetchCalls = 0
  const fetchMock = vi.fn().mockImplementation(() => {
    fetchCalls += 1
    if (fetchCalls <= 2) {
      return Promise.resolve(json503(body))
    }
    return Promise.resolve(openStream())
  })
  vi.stubGlobal('fetch', fetchMock)
  return {fetchMock, snapshotCalls: () => snapshotCalls}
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
  api.conversationEvents.mockResolvedValue({status: 'OK', events: [], highSeq: 5, lowSeq: 1})
  api.getContext.mockResolvedValue({
    sessionId: '7001', model: null, turnNo: 0, measuredAtMs: null, limitTokens: null,
    usedTokens: 0, percent: null, source: 'none', estimated: false,
    compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
  })
  for (const fn of [api.history, api.runsCurrent, api.uiSnapshot, api.reissueFrontendToolRequests, api.reattachRun]) {
    fn.mockImplementation(() => new Promise(() => undefined))
  }
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

function installImmediateResnapshot503(
  body: unknown,
  resnapshot: Promise<ConversationSnapshot>
): {
  fetchMock: ReturnType<typeof vi.fn>
  snapshotCalls: () => number
  sleeps: () => number[]
  urls: () => string[]
} {
  let snapshotCalls = 0
  api.conversationSnapshot.mockImplementation(async () => {
    snapshotCalls += 1
    return snapshotCalls === 1 ? snapshot() : resnapshot
  })
  const sleeps: number[] = []
  api.conversationStream.mockImplementation((sid: string, handlers: ConversationStreamHandlers, options: ConversationStreamOptions) =>
    streamConversationEvents(sid, handlers, {
      ...options,
      reconnectDelayMs: () => 0,
      sleep: async (ms) => {
        sleeps.push(ms)
      }
    }))
  const urls: string[] = []
  let fetchCalls = 0
  const fetchMock = vi.fn().mockImplementation((url: string) => {
    urls.push(String(url))
    fetchCalls += 1
    if (fetchCalls === 1) {
      return Promise.resolve(new Response(JSON.stringify(body), {
        status: 503,
        headers: {
          'content-type': 'application/json',
          'Retry-After': '5'
        }
      }))
    }
    return Promise.resolve(openStream())
  })
  vi.stubGlobal('fetch', fetchMock)
  return {fetchMock, snapshotCalls: () => snapshotCalls, sleeps: () => sleeps, urls: () => urls}
}

describe('stream 503 错误路由（避免所有 503 都当 FINALIZING）', () => {
  it.each(['VERSION_MISMATCH', 'RUN_SWITCH'] as const)(
    'ReplayPage %s：首次 503 即进入单飞 resnapshot，不按 Retry-After 重试旧 version/cursor，重连使用新快照参数，不收尾',
    async (status) => {
      const resnapshot = deferred<ConversationSnapshot>()
      const harness = installImmediateResnapshot503({
        status,
        events: [],
        highSeq: 5,
        lowSeq: 1
      }, resnapshot.promise)
      const store = useAiStore()
      await store.loadHistory()
      await vi.waitFor(() => expect(harness.snapshotCalls()).toBe(2))
      expect(harness.fetchMock).toHaveBeenCalledTimes(1)
      expect(harness.sleeps()).toEqual([])
      expect(store.conversationFinalizing).toBe(false)
      expect(store.manualRecovery).toBeNull()
      expect(store.conversationResnapshotting).toBe(true)
      resnapshot.resolve(snapshot({coveredSeq: 6}))
      await vi.waitFor(() => expect(store.conversationCursor).toBe('6'))
      await vi.waitFor(() => expect(harness.fetchMock).toHaveBeenCalledTimes(2))
      await vi.waitFor(() => expect(store.conversationResnapshotting).toBe(false))
      expect(harness.sleeps()).toEqual([])
      const urls = harness.urls()
      expect(urls[0]).toContain('cursor=5')
      expect(urls[0]).toContain('expectedVersion=1')
      expect(urls[0]).toContain('expectedRunId=run-1')
      expect(urls[1]).toContain('cursor=6')
      expect(urls[1]).toContain('expectedVersion=1')
      expect(urls[1]).toContain('expectedRunId=run-1')
      expect(store.conversationFinalizing).toBe(false)
      expect(store.manualRecovery).toBeNull()
      store.resetConversationState()
    }
  )

  it('ReplayPage UNAVAILABLE：进入可操作恢复失败，不显示“正在收尾”', async () => {
    const harness = install503({
      status: 'UNAVAILABLE',
      events: [],
      highSeq: 5,
      lowSeq: 1
    })
    const store = useAiStore()
    await store.loadHistory()
    await vi.waitFor(() => expect(store.manualRecovery?.reason).toBe('load'))
    expect(harness.fetchMock).toHaveBeenCalledTimes(2)
    expect(harness.snapshotCalls()).toBe(1)
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery?.reason).toBe('load')
    expect(store.historyError).not.toBeNull()
    expect(store.conversationConnectionState).toBe('failed')
  })

  it('真实 FINALIZING 503（安全业务文案）：保留 Retry-After 重试一次后进入“正在收尾”', async () => {
    const harness = install503({
      code: 'AI_REDIS_UNAVAILABLE',
      message: '正在收尾，可稍后刷新'
    })
    const store = useAiStore()
    await store.loadHistory()
    await vi.waitFor(() => expect(store.conversationFinalizing).toBe(true))
    expect(harness.fetchMock).toHaveBeenCalledTimes(2)
    expect(harness.snapshotCalls()).toBe(1)
    expect(store.conversationFinalizing).toBe(true)
    expect(store.manualRecovery?.reason).toBe('finalizing')
  })

  it('普通非收尾 503（服务暂不可用）：进入可操作恢复失败，不收尾', async () => {
    const harness = install503({
      code: 'AI_REDIS_UNAVAILABLE',
      message: 'AI 服务暂不可用，请稍后重试。'
    })
    const store = useAiStore()
    await store.loadHistory()
    await vi.waitFor(() => expect(store.manualRecovery?.reason).toBe('load'))
    expect(harness.fetchMock).toHaveBeenCalledTimes(2)
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery?.reason).toBe('load')
    expect(store.historyError).not.toBeNull()
  })
})

describe('会话事件流 EOF / terminal 恢复出口', () => {
  it('非终态 EOF：EOF→单飞 resnapshot→新快照→用新 cursor/version 重连，不在旧 cursor 盲重试', async () => {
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
    const urls: string[] = []
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      urls.push(String(url))
      return Promise.resolve(urls.length === 1 ? eofStream() : openStream())
    })
    vi.stubGlobal('fetch', fetchMock)
    const resnapshotReasons: string[] = []
    api.conversationStream.mockImplementation((sid: string, handlers: ConversationStreamHandlers, options: ConversationStreamOptions) => {
      const wrapped: ConversationStreamHandlers = {
        ...handlers,
        onResnapshotRequired: (reason, error) => {
          resnapshotReasons.push(reason)
          handlers.onResnapshotRequired?.(reason, error)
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
    await vi.waitFor(() => expect(snapshotCalls).toBe(2))
    await vi.waitFor(() => expect(store.conversationVersion).toBe('2'))
    await vi.waitFor(() => expect(store.conversationCursor).toBe('7'))
    await vi.waitFor(() => expect(store.conversationActiveRunId).toBe('run-2'))
    await vi.waitFor(() => expect(urls.length).toBe(2))
    expect(resnapshotReasons).toEqual(['STREAM_EOF'])
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(urls[0]).toContain('cursor=5')
    expect(urls[0]).toContain('expectedVersion=1')
    expect(urls[0]).toContain('expectedRunId=run-1')
    expect(urls[1]).toContain('cursor=7')
    expect(urls[1]).toContain('expectedVersion=2')
    expect(urls[1]).toContain('expectedRunId=run-2')
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery).toBeNull()
    store.resetConversationState()
  })

  it('正常 terminal：不触发额外 resnapshot，不额外拉取快照或重连', async () => {
    api.conversationSnapshot.mockResolvedValue(snapshot({version: 1, coveredSeq: 5, activeRunId: 'run-1', runStatus: 'RUNNING'}))
    const terminal = {
      tabId: null,
      conversationId: '7001',
      version: 1,
      eventSeq: 6,
      runId: 'run-1',
      kind: 'terminal',
      payload: {status: 'DONE'}
    }
    const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(terminalStream(terminal)))
    vi.stubGlobal('fetch', fetchMock)
    const resnapshotReasons: string[] = []
    api.conversationStream.mockImplementation((sid: string, handlers: ConversationStreamHandlers, options: ConversationStreamOptions) => {
      const wrapped: ConversationStreamHandlers = {
        ...handlers,
        onResnapshotRequired: (reason, error) => {
          resnapshotReasons.push(reason)
          handlers.onResnapshotRequired?.(reason, error)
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
    await vi.waitFor(() => expect(store.conversationConnectionState).toBe('closed'))
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(api.conversationSnapshot).toHaveBeenCalledTimes(1)
    expect(api.conversationStream).toHaveBeenCalledTimes(1)
    expect(resnapshotReasons).toEqual([])
    expect(store.conversationResnapshotting).toBe(false)
    expect(store.manualRecovery).toBeNull()
    store.resetConversationState()
  })
})

describe('会话事件流重连耗尽恢复出口', () => {
  it('会话事件流重试耗尽：重试期间静默，耗尽后发布可见人工恢复出口', async () => {
    api.conversationSnapshot.mockResolvedValue(snapshot())
    const sleeps: Array<() => void> = []
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('Failed to fetch'))
    vi.stubGlobal('fetch', fetchMock)
    api.conversationStream.mockImplementation((sid, handlers, options) =>
      streamConversationEvents(sid, handlers, {
        ...options,
        reconnectDelayMs: () => 1,
        sleep: () => new Promise<void>((resolve) => sleeps.push(resolve))
      }))

    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)

    for (let attempt = 1; attempt <= 3; attempt += 1) {
      await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(attempt))
      await vi.waitFor(() => expect(sleeps).toHaveLength(1))
      await vi.waitFor(() => expect(store.conversationConnectionState).toBe('reconnecting'))
      expect(store.manualRecovery).toBeNull()
      expect(store.historyError).toBeNull()
      sleeps.shift()!()
    }

    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(4))
    await vi.waitFor(() => expect(store.conversationConnectionState).toBe('failed'))
    expect(store.manualRecovery).toMatchObject({
      scope: 'history',
      reason: 'load',
      error: {scope: 'history', code: 'NETWORK_ERROR'}
    })
    expect(store.historyError).toEqual(store.manualRecovery?.error)
  })
})
