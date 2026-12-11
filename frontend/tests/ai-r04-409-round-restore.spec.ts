/**
 * R04（刷新恢复）：**一次未起轮的 409 发送不算新轮**，不得否决旧历史恢复。
 *
 * <h2>缺陷</h2>
 * `loadHistoryInner` 用 `roundEpoch` 是否变化来判"取历史期间用户已起新轮"。但 `send()` 在
 * **开流之前**就递增纪元：一条撞上 409 SESSION_BUSY 的发送（后端拒绝，本轮**从未开始**）
 * 同样让纪元变化。于是历史回来时整份被当成"过期现场"丢掉 —— 真正的在途轮（刷新恢复要接回的
 * 那一条）既不落盘也不接回，用户看不到「停止」入口，只能再刷新一次。
 *
 * <h2>口径（本文件锁住）</h2>
 * <ol>
 * <li>只有 `loading` / `suspended` / `currentAbort`（未停止时）能证明"新轮真正占场"—— 才拒绝旧历史；</li>
 * <li>409 回执里的 runId 只作**手动**入口（`busyRun`），绝不自动接进本页签（不自动 reattach）；</li>
 * <li>真新轮（loading 在途）照旧受保护：历史不得整体替换屏上本轮。</li>
 * </ol>
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import { useAiStore } from '@/stores/ai'
import type { AiHistory } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void; reject: (reason?: unknown) => void } {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

function sessionBusy(runId: string): ApiError {
  return new ApiError('该会话已有一轮对话在进行中', 409, ErrorCode.SESSION_BUSY, {
    code: 'SESSION_BUSY',
    runId
  })
}

function runningSnapshot(runId: string) {
  return {
    found: true,
    runId,
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq: '3'
  }
}

function emptySnapshot() {
  return {
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq: null
  }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(emptySnapshot())
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  installIdentityFixture()
})

/**
 * 跨用例收尾：本文件的 chat/reattachRun 桩可能永不结算 ⇒ 模块级在途连接不会自行清空。
 * 换会话 = 丢弃本页签轮次（与 tool-outcome-envelope.spec.ts 同口径）。
 */
afterEach(() => {
  useAiStore().adoptFreshSession()
})

describe('R04：未起轮 409 不否决旧历史恢复', () => {
  it('历史在途时撞 409 ⇒ 历史照常落盘，并把真正的在途轮接回（停止入口在）', async () => {
    const store = useAiStore()
    store.sessionId = 's-r04'
    // 可达时序：发送先占场（chat 悬挂）→ 历史开始取数 → 409 回执 → 历史返回。
    // 旧顺序（先 loadHistory 再 send）会被恢复期的 businessWriteBlocked 挡成 not-sent，测不到 409。
    const chat = deferred<never>()
    api.chat.mockImplementation(() => chat.promise)
    // 409 是"上一轮（本页签刷新前的那条）仍在跑" ⇒ 快照里确有在途轮，恢复要把它接回来
    api.runsCurrent.mockResolvedValue(runningSnapshot('run-a'))
    // 合法权威快照：若入口在途不被误当作真轮占场，历史提交后应能按快照接回 run-a
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-a',
      sessionId: 's-r04',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [],
      pending: [],
      terminal: null
    })

    const sending = store.send('这条会撞 409')
    await flushPromises()

    const history = deferred<AiHistory>()
    api.history.mockImplementation(() => history.promise)
    const loading = store.loadHistory()
    await flushPromises()

    chat.reject(sessionBusy('run-a'))
    const result = await sending
    expect(result.outcome).toBe('error')

    history.resolve({
      sessionId: 's-r04',
      count: 1,
      feedbacks: {},
      messages: [{ type: 'USER', text: '上一轮的问题' }]
    })
    await loading
    await flushPromises()

    // 历史没有被当成"过期现场"丢掉（原始生产在此 RED：入口在途被误判成真轮占场）
    expect(store.messages.some((message) => message.content === '上一轮的问题')).toBe(true)
    expect(store.historyLoaded).toBe(true)
    // 在途轮被接回：读的是本会话权威快照（不是 409 回执里的猜归属）
    expect(api.runsCurrent).toHaveBeenCalledWith('s-r04')
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls[0]?.[0]).toBe('run-a')
    // 停止入口（loading）在 ⇒ 用户能看到「停止」而不是一句"没发出去"后无事可做
    expect(store.loading).toBe(true)
    expect(store.canSend).toBe(false)
  })

  it('409 回执里的别页签 run 只登记为手动入口：不自动接流、不改 activeRunId', async () => {
    const store = useAiStore()
    store.sessionId = 's-r04b'
    // 先完成 send 的 409（本会话没有在途轮：那条 409 说的是别处的轮），再做历史对账
    api.runsCurrent.mockResolvedValue(emptySnapshot())
    api.chat.mockRejectedValue(sessionBusy('run-other'))

    const result = await store.send('这条会撞 409')
    expect(result.outcome).toBe('error')

    const history = deferred<AiHistory>()
    api.history.mockImplementation(() => history.promise)
    const loading = store.loadHistory()
    await flushPromises()

    history.resolve({
      sessionId: 's-r04b',
      count: 1,
      feedbacks: {},
      messages: [{ type: 'USER', text: '历史里的问题' }]
    })
    await loading
    await flushPromises()

    // 旧历史照常恢复（未被 409 的纪元变化否决）
    expect(store.messages.some((message) => message.content === '历史里的问题')).toBe(true)
    // 但别页签的 run 一个字都不接：不 reattach、不占 activeRunId、不置 loading
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(store.activeRunId).toBeNull()
    expect(store.loading).toBe(false)
    // 手动入口（点击才过去）仍在
    expect(store.busyRun).toMatchObject({ runId: 'run-other' })
  })

  it('真新轮保护：历史在途时已起新轮（loading 占场）⇒ 历史整体丢弃，不替换屏上本轮', async () => {
    const store = useAiStore()
    store.sessionId = 's-r04c'
    store.historyLoaded = true
    // 先起真实新轮（连接永不结算），历史随后才取数
    api.chat.mockImplementation(() => new Promise(() => {}))
    void store.send('真正的新一轮')
    await flushPromises()
    const hostId = store.messages.find((message) => message.role === 'assistant')?.id
    expect(store.loading).toBe(true)
    const activeRunIdBefore = store.activeRunId

    const history = deferred<AiHistory>()
    api.history.mockImplementation(() => history.promise)
    const loading = store.loadHistory()
    await flushPromises()

    history.resolve({
      sessionId: 's-r04c',
      count: 2,
      feedbacks: {},
      messages: [
        { type: 'USER', text: '旧问题' },
        { type: 'ASSISTANT', text: '旧回答' }
      ]
    })
    await loading
    await flushPromises()

    expect(store.messages.some((message) => message.id === hostId)).toBe(true)
    expect(store.messages.some((message) => message.content === '旧回答')).toBe(false)
    // 本轮在途 ⇒ 不接别的轮。runsCurrent 可被本入口预取（旧"零调用"断言已不成立），
    // 真正的判据是"不 reattach / activeRunId 不变"。
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(store.activeRunId).toBe(activeRunIdBefore)
    expect(store.loading).toBe(true)
  })

  it('同 timing 5xx 不发票据：错误卡与失败宿主保留，历史不整替、不 reattach', async () => {
    const store = useAiStore()
    store.sessionId = 's-r04d'
    const chat = deferred<never>()
    api.chat.mockImplementation(() => chat.promise)
    // 即使会话里确有别的在途轮，这条非 409 失败也不得放行历史整替或自动接流
    api.runsCurrent.mockResolvedValue(runningSnapshot('run-a'))

    const sending = store.send('这条会撞 5xx')
    await flushPromises()
    const hostId = store.messages.find((message) => message.role === 'assistant')?.id

    const history = deferred<AiHistory>()
    api.history.mockImplementation(() => history.promise)
    const loading = store.loadHistory()
    await flushPromises()

    chat.reject(new ApiError('服务暂不可用', 503, ErrorCode.UPSTREAM_FAILED, null))
    const result = await sending
    expect(result.outcome).toBe('error')

    history.resolve({
      sessionId: 's-r04d',
      count: 1,
      feedbacks: {},
      messages: [{ type: 'USER', text: '上一轮的问题' }]
    })
    await loading
    await flushPromises()

    // 失败宿主与错误卡保留（不得被历史整替顶掉）
    const host = store.messages.find((message) => message.id === hostId)
    expect(host).toBeDefined()
    expect(host?.errorCard ?? null).not.toBeNull()
    expect(host?.code).toBe(ErrorCode.UPSTREAM_FAILED)
    expect(store.messages.some((message) => message.content === '上一轮的问题')).toBe(false)
    // 非 409 不自动接流
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(store.loading).toBe(false)
    expect(store.historyLoaded).toBe(true)
  })
})
