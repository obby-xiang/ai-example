/**
 * 2026-10-29 审计批（M-19 / N5）：start 帧之前停止的传输保留、真实补 cancel 与停止意向生命周期。
 * 旧历史重载/快照恢复/runSeq 账本用例随旧 per-run 恢复链删除。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ChatMessage } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import { channels, FakeBroadcastChannel, FakeLockManager } from './tab-ownership-fixtures'
import { createFakeChat, type FakeChat, type FakeTransport } from './ai-fake-transport'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

let locks: FakeLockManager
let fakeChat: FakeChat

/** 起一轮（拿真实传输句柄与宿主），帧一律经 `transport.emit` 投递。 */
async function startRound(
  store: ReturnType<typeof useAiStore>,
  text = '开始'
): Promise<{ sending: Promise<unknown>; transport: FakeTransport; host: ChatMessage }> {
  const sending = store.send(text)
  await flushPromises()
  const transport = fakeChat.last()
  const host = store.messages.find((message) => message.role === 'assistant')
  if (!host) {
    throw new Error('send() 没有建出助手宿主')
  }
  return { sending, transport, host }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  channels.clear()
  setActivePinia(createPinia())
  locks = new FakeLockManager()
  Object.defineProperty(navigator, 'locks', { value: locks, configurable: true })
  vi.stubGlobal('BroadcastChannel', FakeBroadcastChannel)
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  fakeChat = createFakeChat()
  api.history.mockResolvedValue({ sessionId: 'sess', count: 0, messages: [] })
  api.chat.mockImplementation(fakeChat.impl)
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.getContext.mockRejectedValue(new ApiError('no context', 404, 'NOT_FOUND', null))
  api.frontendToolResult.mockResolvedValue({})
  installIdentityFixture()
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('M-19 start 帧之前停止（C2：传输保留 + 真实补 cancel）', () => {
  it('C2 原始：runId 未知时停止不 abort /chat；start 到达后补真实 cancel 并收尾连接', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-m19'
    store.historyLoaded = true

    const { sending, transport } = await startRound(store, '跑一个长任务')
    expect(transport.aborted).toBe(false)

    await store.stop()
    expect(transport.aborted).toBe(false)
    expect(api.cancel).not.toHaveBeenCalled()
    expect(store.loading).toBe(false)
    expect(store.stopped).toBe(true)

    transport.emit({ type: 'start', runId: 'run-late' } as SseFrame)
    await flushPromises()

    expect(api.cancel).toHaveBeenCalledTimes(1)
    expect(api.cancel.mock.calls.map((call) => call[0])).toContain('run-late')
    expect(store.stoppedRunId).toBe('run-late')
    expect(transport.aborted).toBe(true)

    await sending
    expect(store.stopIntent).toBeNull()
  })

  it('C2 反向：旧意向不得取消新轮；新轮 start 不清旧意向/不 abort 旧传输，等旧轮自身收尾清理', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-m19-new-round'
    store.historyLoaded = true

    const first = await startRound(store, '第一轮')
    await store.stop()
    expect(store.stopIntent).toBeTruthy()

    const second = await startRound(store, '第二轮')
    second.transport.emit({ type: 'start', runId: 'run-second' } as SseFrame)
    await flushPromises()

    expect(api.cancel).not.toHaveBeenCalled()
    expect(store.stoppedRunId).toBeNull()
    expect(store.stopIntent).toBeTruthy()
    expect(first.transport.aborted).toBe(false)

    first.transport.close({ terminal: true })
    await first.sending
    await flushPromises()
    expect(store.stopIntent).toBeNull()
    expect(api.cancel).not.toHaveBeenCalled()

    second.transport.close({ terminal: true })
    await second.sending
  })

  it('I5 跨页签：停止意向不得取消另一页签的新轮（409 只登记，不猜归属）', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-i5-cross-tab'
    store.historyLoaded = true

    const first = await startRound(store, '被停的这一轮')
    await store.stop()
    expect(store.stopIntent).toBeTruthy()

    api.chat.mockRejectedValueOnce(
      new ApiError('busy', 409, 'SESSION_BUSY', { runId: 'run-other-tab' })
    )
    await store.send('再来一条')
    await flushPromises()

    expect(api.cancel).not.toHaveBeenCalled()
    expect(store.stoppedRunId).toBeNull()
    expect(store.busyRun).toMatchObject({ runId: 'run-other-tab' })

    first.transport.close({ terminal: true })
    await first.sending
  })

  it('I5 生命周期：被停那一轮的传输收尾仍无 start ⇒ 意向作废（不留到 TTL 影响后续判断）', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-i5-lifecycle'
    store.historyLoaded = true

    const { sending, transport } = await startRound(store, '没有 start 的一轮')
    await store.stop()
    expect(store.stopIntent).toBeTruthy()

    transport.close({ terminal: false, reason: '首帧超时' })
    await sending
    await flushPromises()

    expect(store.stopIntent).toBeNull()
    expect(api.cancel).not.toHaveBeenCalled()
  })
})

describe('N5 新轮 start 不清理旧停止意向/不收旧传输（等被停轮自身收尾）', () => {
  it('N5 原始：新轮 start 不取消也不收旧传输；旧轮收尾后才清理意向', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-n5'
    store.historyLoaded = true

    const first = await startRound(store, '被停的一轮')
    await store.stop()
    expect(store.stopIntent).toBeTruthy()
    expect(first.transport.aborted).toBe(false)

    const second = await startRound(store, '新的一轮')
    second.transport.emit({ type: 'start', runId: 'run-second' } as SseFrame)
    await flushPromises()

    expect(api.cancel).not.toHaveBeenCalled()
    expect(store.stoppedRunId).toBeNull()
    expect(store.stopIntent).toBeTruthy()
    expect(first.transport.aborted).toBe(false)

    first.transport.close({ terminal: true })
    await first.sending
    await flushPromises()
    expect(store.stopIntent).toBeNull()
    expect(api.cancel).not.toHaveBeenCalled()

    second.transport.close({ terminal: true })
    await second.sending
  })

  it('N5 相邻：自身 start 命中（补 cancel）同样收掉该传输，且只收自己的', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-n5-own'
    store.historyLoaded = true

    const round = await startRound(store, '被停的这一轮')
    await store.stop()
    round.transport.emit({ type: 'start', runId: 'run-own' } as SseFrame)
    await flushPromises()

    expect(api.cancel.mock.calls.map((call) => call[0])).toContain('run-own')
    expect(round.transport.aborted).toBe(true)

    await round.sending
  })
})
