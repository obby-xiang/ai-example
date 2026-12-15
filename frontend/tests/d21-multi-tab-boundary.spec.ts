/**
 * D21 多页签边界：只预留可空 tabId，不做跨页签广播、会话迁移、共享游标或多 run 并行。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import * as storeModule from '@/stores/ai'
import { useAiStore } from '@/stores/ai'
import { parseConversationDeltaPayload, parseSseFrame } from '@/api/sse'
import { toConversationDelta, toConversationSnapshot, type ConversationSnapshot } from '@/types/sse'
import { installIdentityFixture } from './ai-identity-fixture'
import { createFakeChat, type FakeChat } from './ai-fake-transport'
import { pageEvent } from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  chat: vi.fn(),
  runsCurrent: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn(),
  conversationSnapshot: vi.fn(),
  conversationFeedback: vi.fn(),
  sessionStatus: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

class RecordingBroadcastChannel {
  static instances: RecordingBroadcastChannel[] = []
  static posted: unknown[] = []
  readonly name: string
  onmessage: ((event: { data: unknown }) => void) | null = null

  constructor(name: string) {
    this.name = name
    RecordingBroadcastChannel.instances.push(this)
  }

  postMessage(data: unknown): void {
    RecordingBroadcastChannel.posted.push(data)
  }

  close(): void {
    // 记录型桩：不需要真实资源释放
  }
}

function snapshot(
  conversationId: string,
  coveredSeq: number,
  messages: ConversationSnapshot['messages'] = []
): ConversationSnapshot {
  return {
    tabId: null,
    conversationId,
    version: 1,
    coveredSeq,
    activeRunId: null,
    runStatus: 'IDLE',
    messages,
    pendingCards: []
  }
}

function textMessage(id: string, role: 'USER' | 'ASSISTANT', text: string): ConversationSnapshot['messages'][number] {
  return {
    messageId: id,
    role,
    status: 'CLOSED',
    parts: [{ partId: `${id}-p`, kind: 'text', payload: text, open: false, closed: true }],
    metadata: {}
  }
}

let fakeChat: FakeChat

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  RecordingBroadcastChannel.instances = []
  RecordingBroadcastChannel.posted = []
  vi.stubGlobal('BroadcastChannel', RecordingBroadcastChannel)
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  fakeChat = createFakeChat()
  api.chat.mockImplementation(fakeChat.impl)
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false
  })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.confirm.mockResolvedValue({ outcome: 'APPROVED' })
  api.feedbackSubmit.mockResolvedValue({ saved: true, cancelled: false })
  api.conversationFeedback.mockResolvedValue({})
  api.sessionStatus.mockResolvedValue('ALIVE')
  installIdentityFixture({ sessionId: '2101' })
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('D21-TAB-003：无跨页签广播、无隐藏轮询，tabId 仅可空预留', () => {
  it('所有权判定与页面生命周期不创建/发送 BroadcastChannel，也不写返回意向', async () => {
    const store = useAiStore(createPinia())
    await store.ensureTabOwnership()
    window.dispatchEvent(pageEvent('pagehide', false))
    window.dispatchEvent(pageEvent('pageshow', true))
    await flushPromises()

    expect(RecordingBroadcastChannel.instances).toHaveLength(0)
    expect(RecordingBroadcastChannel.posted).toHaveLength(0)
    expect(sessionStorage.getItem('ai-session-return-intent')).toBeNull()
    expect(store.tabOwnership).toBe('unsupported')
    expect(store.tabId).toBeNull()
  })

  it('旧广播/接管导出与 store 方法已移除，且无隐藏轮询', () => {
    const store = useAiStore(createPinia())
    const intervalSpy = vi.spyOn(globalThis, 'setInterval')

    expect('OWNERSHIP_CHANNEL_NAME' in storeModule).toBe(false)
    expect('RETURN_INTENT_KEY' in storeModule).toBe(false)
    expect('onOwnershipMessage' in store).toBe(false)
    expect('takeOverSession' in store).toBe(false)
    expect('giveBackTakenOverSession' in store).toBe(false)
    expect('reclaimReturnedSession' in store).toBe(false)
    expect(Object.keys(store.$state).filter((key) =>
      /^(handoffOrigin|takenOver|returnIntentPending|handoff$|takenOverSession$)/i.test(key))).toHaveLength(0)
    expect(intervalSpy).not.toHaveBeenCalled()
  })
})

describe('D21-TAB-001：A 页操作不触发 B 新 run/双写，刷新展示同一 transcript', () => {
  it('两个同会话页签：A 发送只产生一次 /chat，B 保持空闲；B 刷新只读同一快照', async () => {
    const tabA = useAiStore(createPinia())
    const tabB = useAiStore(createPinia())
    tabA.historyLoaded = true
    tabB.historyLoaded = true

    const sending = tabA.send('A页消息')
    await flushPromises()
    const transport = fakeChat.last()
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(api.chat.mock.calls[0]?.[0]).toMatchObject({ sessionId: '2101', message: 'A页消息' })
    expect(tabB.loading).toBe(false)
    expect(tabB.activeRunId).toBeNull()
    expect(tabB.messages).toHaveLength(0)

    transport.close({ terminal: true })
    await sending
    await flushPromises()

    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(api.conversationSnapshot).not.toHaveBeenCalled()
    expect(api.history).not.toHaveBeenCalled()

    api.conversationSnapshot.mockResolvedValue(snapshot('2101', 9, [
      textMessage('m-user', 'USER', 'A页消息'),
      textMessage('m-assistant', 'ASSISTANT', '回答')
    ]))
    const refreshed = useAiStore(createPinia())
    const loaded = await refreshed.loadHistory()

    expect(loaded).toBe(true)
    expect(refreshed.messages.map((message) => message.content)).toEqual(['A页消息', '回答'])
    expect(refreshed.conversationCursor).toBe('9')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(RecordingBroadcastChannel.instances).toHaveLength(0)
  })
})

describe('D21-TAB-002：两个不同会话互不影响，各自 coveredSeq 独立', () => {
  it('两个 store 分别应用 Snapshot，cursor/version 不共享', () => {
    const tabA = useAiStore(createPinia())
    const tabB = useAiStore(createPinia())
    tabA.sessionId = 'sess-a'
    tabB.sessionId = 'sess-b'

    expect(tabA.applyConversationSnapshot(snapshot('sess-a', 7, [
      textMessage('a-1', 'USER', 'A')
    ]))).toBe(true)
    expect(tabB.applyConversationSnapshot(snapshot('sess-b', 11, [
      textMessage('b-1', 'USER', 'B')
    ]))).toBe(true)

    expect(tabA.conversationCursor).toBe('7')
    expect(tabB.conversationCursor).toBe('11')
    expect(tabA.conversationSnapshotKey).toBe('1:7')
    expect(tabB.conversationSnapshotKey).toBe('1:11')

    expect(tabA.applyConversationSnapshot(snapshot('sess-a', 8, [
      textMessage('a-1', 'USER', 'A'),
      textMessage('a-2', 'ASSISTANT', 'A2')
    ]))).toBe(true)
    expect(tabA.conversationCursor).toBe('8')
    expect(tabB.conversationCursor).toBe('11')
    expect(tabB.messages.map((message) => message.content)).toEqual(['B'])
  })
})

describe('D21-TAB-004：无会话迁移/共享游标注册表/多 run 并行入口', () => {
  it('一页签换会话只重置自身状态，不迁移/写入另一 store 的会话与游标', () => {
    const tabA = useAiStore(createPinia())
    const tabB = useAiStore(createPinia())
    tabA.sessionId = 'sess-a'
    tabB.sessionId = 'sess-b'
    expect(tabA.applyConversationSnapshot(snapshot('sess-a', 7, [
      textMessage('a-1', 'USER', 'A')
    ]))).toBe(true)
    expect(tabB.applyConversationSnapshot(snapshot('sess-b', 11, [
      textMessage('b-1', 'USER', 'B')
    ]))).toBe(true)

    tabA.adoptFreshSession()

    expect(tabA.sessionId).toBe('')
    expect(tabA.conversationCursor).toBe('0')
    expect(tabA.conversationSnapshotKey).toBeNull()
    expect(tabB.sessionId).toBe('sess-b')
    expect(tabB.conversationCursor).toBe('11')
    expect(tabB.conversationSnapshotKey).toBe('1:11')
    expect(tabB.messages.map((message) => message.content)).toEqual(['B'])
  })

  it('单会话只有单个活动 run/游标标量：loading 时 send 被拒绝且不创建并行 run', async () => {
    const store = useAiStore(createPinia())
    store.sessionId = '2101'
    store.historyLoaded = true
    store.loading = true

    const result = await store.send('并行 run')

    expect(result.outcome).toBe('not-sent')
    expect(api.chat).not.toHaveBeenCalled()
    expect(store.activeRunId).toBeNull()
    expect(store.conversationActiveRunId).toBeNull()
    expect(typeof store.conversationCursor).toBe('string')
    expect(typeof store.conversationVersion).toBe('string')
    expect(Array.isArray(store.conversationCursor)).toBe(false)
    expect(Array.isArray(store.conversationActiveRunId)).toBe(false)
  })
})

function chatWireFrame(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    type: 'delta',
    tabId: null,
    conversationId: 'conv-d21',
    version: 3,
    runId: 'run-d21',
    seq: '2',
    atMs: 1000,
    text: 'hello',
    ...overrides
  }
}

function snapshotWire(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    tabId: null,
    conversationId: 'conv-d21',
    version: 3,
    coveredSeq: 7,
    activeRunId: null,
    runStatus: 'IDLE',
    messages: [],
    pendingCards: [],
    ...overrides
  }
}

function deltaWire(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    tabId: null,
    conversationId: 'conv-d21',
    version: 3,
    eventSeq: 7,
    runId: 'run-d21',
    kind: 'terminal',
    payload: {status: 'DONE'},
    ...overrides
  }
}

describe('D21-TAB-003：真实协议载荷与严格 wire 解析', () => {
  it('D21-TAB-003 真实 payload 经实际 SSE/API 解析入口保留 tabId:null、conversationId、version', () => {
    const parsedChat = parseSseFrame(JSON.stringify(chatWireFrame({
      type: 'start',
      runId: 'run-d21',
      sessionId: 'sess-d21',
      seq: '1'
    })))
    expect(parsedChat).toMatchObject({
      type: 'start',
      tabId: null,
      conversationId: 'conv-d21',
      version: 3,
      runId: 'run-d21'
    })
    expect(Object.prototype.hasOwnProperty.call(parsedChat, 'tabId')).toBe(true)

    const snapshot = toConversationSnapshot(snapshotWire())
    expect(snapshot).not.toBeNull()
    expect(snapshot).toMatchObject({tabId: null, conversationId: 'conv-d21', version: 3})
    expect(Object.prototype.hasOwnProperty.call(snapshot, 'tabId')).toBe(true)

    const delta = parseConversationDeltaPayload(JSON.stringify(deltaWire()))
    expect(delta).not.toBeNull()
    expect(delta).toMatchObject({tabId: null, conversationId: 'conv-d21', version: 3})
    expect(Object.prototype.hasOwnProperty.call(delta, 'tabId')).toBe(true)
  })

  it.each(['delta', 'error', 'done', 'heartbeat', 'start', 'tool_result', 'confirm_request'] as const)(
    '/chat %s 帧接受 tabId:null 与正整数 version 并保留字段',
    (type) => {
      const extra = type === 'error'
        ? {code: 'AI_RUN_FAILED', message: '失败'}
        : type === 'heartbeat'
          ? {phase: 'streaming'}
          : {}
      const frame = parseSseFrame(JSON.stringify(chatWireFrame({type, ...extra})))
      expect(frame).toMatchObject({type, tabId: null, conversationId: 'conv-d21', version: 3})
      expect(Object.prototype.hasOwnProperty.call(frame, 'tabId')).toBe(true)
    }
  )

  it.each([
    ['缺失', undefined, false],
    ['字符串', 'tab-1', true],
    ['数字', 1, true],
    ['对象', {}, true],
    ['布尔', true, true]
  ] as const)('/chat 帧 tabId %s 失败关闭', (_label, tabId, include) => {
    const frame = chatWireFrame()
    if (include) {
      frame.tabId = tabId
    } else {
      delete frame.tabId
    }
    expect(parseSseFrame(JSON.stringify(frame))).toBeNull()
  })

  it.each([
    ['缺失', undefined, false],
    ['字符串', 'tab-1', true],
    ['数字', 1, true],
    ['对象', {}, true]
  ] as const)('canonical Snapshot tabId %s 失败关闭', (_label, tabId, include) => {
    const raw = snapshotWire()
    if (include) {
      raw.tabId = tabId
    } else {
      delete raw.tabId
    }
    expect(toConversationSnapshot(raw)).toBeNull()
  })

  it.each([
    ['缺失', undefined, false],
    ['字符串', 'tab-1', true],
    ['数字', 1, true],
    ['对象', {}, true]
  ] as const)('canonical Delta tabId %s 失败关闭', (_label, tabId, include) => {
    const raw = deltaWire()
    if (include) {
      raw.tabId = tabId
    } else {
      delete raw.tabId
    }
    expect(toConversationDelta(raw)).toBeNull()
  })

  it('/chat 帧缺失或非法 conversationId/version 失败关闭', () => {
    const cases: Array<[string, (frame: Record<string, unknown>) => void]> = [
      ['缺失 conversationId', (frame) => { delete frame.conversationId }],
      ['空 conversationId', (frame) => { frame.conversationId = '' }],
      ['非字符串 conversationId', (frame) => { frame.conversationId = 1 }],
      ['缺失 version', (frame) => { delete frame.version }],
      ['字符串 version', (frame) => { frame.version = '3' }],
      ['非整数 version', (frame) => { frame.version = 1.5 }],
      ['负 version', (frame) => { frame.version = -1 }],
      ['普通帧 version=0', (frame) => { frame.version = 0 }],
      ['heartbeat version=0', (frame) => { frame.type = 'heartbeat'; frame.version = 0 }],
      ['done unconfirmed version=0', (frame) => {
        frame.type = 'done'; frame.unconfirmed = true; frame.version = 0
      }],
      ['error unconfirmed=false version=0', (frame) => {
        frame.type = 'error'; frame.code = 'AI_RUN_FAILED'; frame.message = 'x'
        frame.unconfirmed = false; frame.version = 0
      }],
      ['error 缺 unconfirmed version=0', (frame) => {
        frame.type = 'error'; frame.code = 'AI_RUN_FAILED'; frame.message = 'x'; frame.version = 0
      }]
    ]
    for (const [label, mutate] of cases) {
      const frame = chatWireFrame()
      mutate(frame)
      expect(parseSseFrame(JSON.stringify(frame)), label).toBeNull()
    }
  })

  it('/chat 仅 type=error + unconfirmed=true 接受 version=0，且不把 done 当成功', () => {
    const errorFrame = parseSseFrame(JSON.stringify(chatWireFrame({
      type: 'error',
      code: 'AI_REDIS_UNAVAILABLE',
      message: 'unknown terminal state',
      unconfirmed: true,
      version: 0
    })))
    expect(errorFrame).toMatchObject({
      type: 'error',
      unconfirmed: true,
      version: 0,
      tabId: null,
      conversationId: 'conv-d21'
    })

    const doneFrame = parseSseFrame(JSON.stringify(chatWireFrame({
      type: 'done',
      unconfirmed: true,
      version: 0
    })))
    expect(doneFrame).toBeNull()
  })

  it('heartbeat 也必须携带完整基础字段；不可确认版本的心跳失败关闭', () => {
    const heartbeat = parseSseFrame(JSON.stringify(chatWireFrame({
      type: 'heartbeat',
      phase: 'streaming',
      version: 4
    })))
    expect(heartbeat).toMatchObject({
      type: 'heartbeat',
      tabId: null,
      conversationId: 'conv-d21',
      version: 4,
      phase: 'streaming'
    })

    const missingTab = chatWireFrame({type: 'heartbeat', phase: 'streaming'})
    delete missingTab.tabId
    expect(parseSseFrame(JSON.stringify(missingTab))).toBeNull()
    expect(parseSseFrame(JSON.stringify(chatWireFrame({type: 'heartbeat', version: 0})))).toBeNull()
  })
})
