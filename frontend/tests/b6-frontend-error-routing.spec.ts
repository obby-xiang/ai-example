import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { streamConversationEvents } from '@/api/sse'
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

describe('stream 503 错误路由（避免所有 503 都当 FINALIZING）', () => {
  it('ReplayPage VERSION_MISMATCH：保留 Retry-After 重试一次后进入单飞 resnapshot，不收尾', async () => {
    const resnapshot = deferred<ConversationSnapshot>()
    const harness = install503({
      status: 'VERSION_MISMATCH',
      events: [],
      highSeq: 5,
      lowSeq: 1
    }, resnapshot.promise)
    const store = useAiStore()
    await store.loadHistory()
    await vi.waitFor(() => expect(harness.snapshotCalls()).toBe(2))
    expect(harness.fetchMock).toHaveBeenCalledTimes(2)
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery).toBeNull()
    expect(store.conversationResnapshotting).toBe(true)
    resnapshot.resolve(snapshot({coveredSeq: 6}))
    await vi.waitFor(() => expect(store.conversationCursor).toBe('6'))
    expect(store.conversationFinalizing).toBe(false)
    store.resetConversationState()
  })

  it('ReplayPage RUN_SWITCH：保留 Retry-After 重试一次后进入单飞 resnapshot，不收尾', async () => {
    const resnapshot = deferred<ConversationSnapshot>()
    const harness = install503({
      status: 'RUN_SWITCH',
      events: [],
      highSeq: 5,
      lowSeq: 1
    }, resnapshot.promise)
    const store = useAiStore()
    await store.loadHistory()
    await vi.waitFor(() => expect(harness.snapshotCalls()).toBe(2))
    expect(harness.fetchMock).toHaveBeenCalledTimes(2)
    expect(store.conversationFinalizing).toBe(false)
    expect(store.manualRecovery).toBeNull()
    expect(store.conversationResnapshotting).toBe(true)
    resnapshot.resolve(snapshot({coveredSeq: 6}))
    await vi.waitFor(() => expect(store.conversationCursor).toBe('6'))
    expect(store.conversationFinalizing).toBe(false)
    store.resetConversationState()
  })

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
