/**
 * Task 4 返修 C2/I5：身份目录不可用、跨身份接管拒绝、锁/草稿键隔离、410 恢复取号。
 *
 * <p>每个用例只锁一个契约点（逐条精确运行，不做批量）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { HISTORY_PAGE_SIZE, useAiStore } from '@/stores/ai'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import { loadFormDraft, saveFormDraft } from '@/utils/form-draft'
import {
  formDraftStorageKey,
  resetAiIdentityCache,
  sessionIdStorageKey,
  sessionLockName,
  writeAiIdentity
} from '@/utils/ai-identity'

const api = vi.hoisted(() => ({
  tenantUsers: vi.fn(),
  createSession: vi.fn(),
  health: vi.fn(),
  history: vi.fn(),
  getContext: vi.fn(),
  runsCurrent: vi.fn(),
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

const DIRECTORY = [{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }]

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  resetAiIdentityCache()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.tenantUsers.mockResolvedValue(DIRECTORY)
  api.createSession.mockResolvedValue('1001')
  api.history.mockResolvedValue({ sessionId: '1001', count: 0, messages: [] })
  api.getContext.mockRejectedValue(new Error('no context'))
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false
  })
  api.deleteHistory.mockResolvedValue({})
  api.cancel.mockResolvedValue({})
  api.feedbackSubmit.mockResolvedValue({ saved: true, cancelled: false })
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  resetAiIdentityCache()
})

describe('Task 4 返修：身份守卫单点', () => {
  it('目录失败 ⇒ 明确不可用态、发送禁用（不发请求）；重试成功后恢复身份与发号', async () => {
    // 目录加载自带一次重试；持续拒绝才能稳定落在不可用态（只拒一次会被重试“救回”）。
    api.tenantUsers.mockRejectedValue(new Error('directory down'))
    const store = useAiStore()

    await store.loadTenantDirectory()
    expect(store.directoryStatus).toBe('unavailable')
    expect(store.identity).toBeNull()
    expect(store.sessionId).toBe('')
    expect(store.sessionReady).toBe(false)

    const result = await store.send('你好')
    expect(result.outcome).toBe('not-sent')
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()

    // 显式重试：目录恢复 ⇒ 默认第一项身份 + 后端发号。
    api.tenantUsers.mockResolvedValueOnce(DIRECTORY)
    await store.retryLoadTenantDirectory()
    expect(store.directoryStatus).toBe('ready')
    expect(store.identity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.sessionId).toBe('1001')
    expect(api.createSession).toHaveBeenCalledTimes(1)
  })

  it('跨身份接管被拒绝；同身份让渡才进入接手流程', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })
    const store = useAiStore()
    store.identity = { tenantId: 7, userId: 71 }
    store.sessionId = '1001'
    store.tabOwnership = 'duplicate'
    store.messages = []
    store.loading = false
    store.activeRunId = null
    const takeover = vi.spyOn(store, 'takeOverSession').mockResolvedValue(undefined)

    vi.useFakeTimers()
    // 异身份（tenant 8 / user 81）的让渡：即便本页签是空白复制品也**不得**接手。
    store.onOwnershipMessage({ kind: 'released', sessionId: '9001', pageId: 'other', tenantId: 8, userId: 81 })
    vi.advanceTimersByTime(2000)
    expect(takeover).not.toHaveBeenCalled()

    // 同身份让渡：宽限后进入接手（以锁为最终裁决，这里只锁"进入流程"）。
    store.onOwnershipMessage({ kind: 'released', sessionId: '9001', pageId: 'other', tenantId: 7, userId: 71 })
    vi.advanceTimersByTime(2000)
    expect(takeover).toHaveBeenCalledTimes(1)
    expect(takeover).toHaveBeenCalledWith('9001')
  })

  it('锁名/草稿键按身份指纹隔离，不同身份读不到彼此草稿', () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })
    saveFormDraft('tc-1', { amount: 1 })
    expect(sessionLockName('1001')).toBe('ai-session-7:71:1001')
    expect(formDraftStorageKey('tc-1')).toBe('cm.ai.form.draft.7:71.tc-1')
    expect(loadFormDraft('tc-1')).toEqual({ amount: 1 })

    writeAiIdentity({ tenantId: 8, userId: 81 })
    expect(sessionLockName('1001')).toBe('ai-session-8:81:1001')
    expect(loadFormDraft('tc-1')).toBeNull()

    writeAiIdentity({ tenantId: 7, userId: 71 })
    expect(loadFormDraft('tc-1')).toEqual({ amount: 1 })
  })

  it('发号成功后补判所有权（启动期无号跳过的判定不会永久关闭）', async () => {
    // 目录加载会在引导门内发号（含一次重试）；持续拒绝才能稳定停在“有身份、无会话”。
    api.createSession.mockRejectedValue(new Error('session endpoint down'))
    const store = useAiStore()
    await store.loadTenantDirectory()
    // 首次发号失败：有身份、无会话，目录本身是就绪的。
    expect(store.directoryStatus).toBe('ready')
    expect(store.identity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.sessionId).toBe('')
    expect(store.tabOwnership).toBe('unknown')

    const ownership = vi.spyOn(store, 'ensureTabOwnership')
    api.createSession.mockResolvedValueOnce('3001')
    const issued = await store.ensureSession()

    expect(issued).toBe('3001')
    expect(store.sessionId).toBe('3001')
    // 返修 I2：发号成功立刻补一次所有权判定（无 Web Locks ⇒ 'unsupported' 终态，不再是 unknown）。
    expect(ownership).toHaveBeenCalled()
    expect(store.tabOwnership).toBe('unsupported')
  })

  it('U1 目录加载与历史恢复并行：门内发号恰一次、历史恰一次', async () => {
    const store = useAiStore()
    // 面板不再 await 目录：目录在后台跑，历史恢复同时启动并等待引导门。
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    const [gateResult, loaded] = await Promise.all([directory, history])

    expect(gateResult.restoredHistoryFor).toBeNull()
    expect(loaded).toBe(true)
    expect(store.directoryStatus).toBe('ready')
    expect(store.identity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.sessionIdentity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.sessionId).toBe('1001')
    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(api.history).toHaveBeenCalledTimes(1)
    expect(api.history).toHaveBeenCalledWith('1001', { latest: HISTORY_PAGE_SIZE })
    expect(store.historyLoaded).toBe(true)
    expect(store.historyError).toBeNull()
  })

  it('U2 指针恢复并行：门内恢复成功后外层不重复拉取历史', async () => {
    const store = useAiStore()
    const gate = deferred<typeof DIRECTORY>()
    api.tenantUsers.mockReturnValue(gate.promise)
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    // 门落定前铺好 7:71 的会话指针：enterIdentity 走恢复分支（门内自己会 loadHistory）。
    sessionStorage.setItem(sessionIdStorageKey({ tenantId: 7, userId: 71 }), '9001')
    gate.resolve(DIRECTORY)
    const [gateResult, loaded] = await Promise.all([directory, history])

    expect(gateResult.restoredHistoryFor).toBe('9001')
    expect(loaded).toBe(true)
    expect(store.sessionId).toBe('9001')
    expect(store.identity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.sessionIdentity).toEqual({ tenantId: '7', userId: '71' })
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.history).toHaveBeenCalledTimes(1)
    expect(api.history.mock.calls[0]?.[0]).toBe('9001')
    expect(store.historyLoaded).toBe(true)
    expect(store.historyError).toBeNull()
  })

  it('U3 两个外层等待方共享同一次门结果：指针历史仍恰一次', async () => {
    const store = useAiStore()
    const gate = deferred<typeof DIRECTORY>()
    api.tenantUsers.mockReturnValue(gate.promise)
    const directory = store.loadTenantDirectory()
    const first = store.loadHistory()
    const second = store.loadHistory()
    sessionStorage.setItem(sessionIdStorageKey({ tenantId: 7, userId: 71 }), '9001')
    gate.resolve(DIRECTORY)
    const [gateResult, firstLoaded, secondLoaded] = await Promise.all([directory, first, second])

    expect(gateResult.restoredHistoryFor).toBe('9001')
    expect(firstLoaded).toBe(true)
    expect(secondLoaded).toBe(true)
    expect(store.sessionId).toBe('9001')
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.history).toHaveBeenCalledTimes(1)
    expect(api.history.mock.calls[0]?.[0]).toBe('9001')
  })

  it('U4 门结束后显式刷新：同一会话正常发新请求（门结果不被消费）', async () => {
    const store = useAiStore()
    const gate = deferred<typeof DIRECTORY>()
    api.tenantUsers.mockReturnValue(gate.promise)
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    sessionStorage.setItem(sessionIdStorageKey({ tenantId: 7, userId: 71 }), '9001')
    gate.resolve(DIRECTORY)
    await Promise.all([directory, history])
    expect(api.history).toHaveBeenCalledTimes(1)

    const refreshed = await store.loadHistory()

    expect(refreshed).toBe(true)
    expect(api.history).toHaveBeenCalledTimes(2)
    expect(api.history.mock.calls[1]?.[0]).toBe('9001')
    expect(store.sessionId).toBe('9001')
    expect(store.identity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.sessionIdentity).toEqual({ tenantId: '7', userId: '71' })
    expect(store.historyLoaded).toBe(true)
    expect(store.historyError).toBeNull()
  })

  it('U5 旧门与新身份交错：旧门结果不得令新会话跳过历史', async () => {
    const store = useAiStore()
    const gate = deferred<typeof DIRECTORY>()
    api.tenantUsers.mockReturnValue(gate.promise)
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    sessionStorage.setItem(sessionIdStorageKey({ tenantId: 7, userId: 71 }), '9001')
    // 门内恢复的首次拉取挂起，便于在它完成前切换身份。
    const stale = deferred<{ sessionId: string; count: number; messages: never[] }>()
    api.history.mockReturnValueOnce(stale.promise)
    api.createSession.mockResolvedValue('1002')
    gate.resolve(DIRECTORY)
    for (let i = 0; i < 20 && api.history.mock.calls.length === 0; i++) {
      await Promise.resolve()
    }
    expect(api.history).toHaveBeenCalledTimes(1)
    expect(api.history.mock.calls[0]?.[0]).toBe('9001')

    await store.switchIdentity(8, 81)
    stale.resolve({ sessionId: '9001', count: 0, messages: [] })
    const [gateResult, loaded] = await Promise.all([directory, history])

    expect(gateResult.restoredHistoryFor).toBeNull()
    expect(loaded).toBe(true)
    expect(store.sessionId).toBe('1002')
    expect(store.identity).toEqual({ tenantId: '8', userId: '81' })
    expect(store.sessionIdentity).toEqual({ tenantId: '8', userId: '81' })
    expect(api.createSession).toHaveBeenCalledTimes(1)
    // 旧身份那次请求（切走前已发出）+ 新会话补载，恰两次；新身份不出现旧号。
    expect(api.history).toHaveBeenCalledTimes(2)
    expect(api.history.mock.calls.map((call) => call[0])).toEqual(['9001', '1002'])
    expect(api.history.mock.calls.some((call) => call[0] === '1001')).toBe(false)
    expect(store.historyLoaded).toBe(true)
    expect(store.historyError).toBeNull()
  })

  it('U6 门内发号失败：返回空、历史零请求、失败可见且不本地造号', async () => {
    const store = useAiStore()
    api.createSession.mockRejectedValue(new Error('session endpoint down'))
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    const [gateResult, loaded] = await Promise.all([directory, history])

    expect(gateResult.restoredHistoryFor).toBeNull()
    expect(loaded).toBe(false)
    expect(store.sessionId).toBe('')
    expect(store.sessionIssueFailed).toBe(true)
    expect(api.createSession).toHaveBeenCalledTimes(2)
    expect(api.history).not.toHaveBeenCalled()
  })

  it('U7 归属不一致：不得把旧号交给当前身份', async () => {
    const store = useAiStore()
    const gate = deferred<typeof DIRECTORY>()
    api.tenantUsers.mockReturnValue(gate.promise)
    api.createSession.mockRejectedValue(new Error('session endpoint down'))
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    // 等待中用直接置值构造"有号但归属不一致"的现场；空目录落定不改代次、不落身份。
    store.sessionId = '7001'
    store.sessionIdentity = { tenantId: '8', userId: '81' }
    store.identity = { tenantId: '7', userId: '71' }
    gate.resolve([])
    const [gateResult, loaded] = await Promise.all([directory, history])

    expect(gateResult.restoredHistoryFor).toBeNull()
    expect(loaded).toBe(false)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.createSession).toHaveBeenCalledTimes(2)
    expect(store.historyLoaded).toBe(true)
  })

  it('U8 匿名 null/null 不复用：目录不可用时不返回匿名旧号、不发历史请求', async () => {
    const store = useAiStore()
    const gate = deferred<typeof DIRECTORY>()
    api.tenantUsers.mockReturnValue(gate.promise)
    const directory = store.loadTenantDirectory()
    const history = store.loadHistory()
    store.sessionId = '7001'
    gate.resolve([])
    const [gateResult, loaded] = await Promise.all([directory, history])

    expect(gateResult.restoredHistoryFor).toBeNull()
    expect(loaded).toBe(false)
    expect(store.identity).toBeNull()
    expect(store.sessionIdentity).toBeNull()
    expect(api.history).not.toHaveBeenCalled()
  })

  it('U9 门内恢复历史失败：外层不得跳过，并补载成功', async () => {
    vi.useFakeTimers()
    try {
      const store = useAiStore()
      const gate = deferred<typeof DIRECTORY>()
      api.tenantUsers.mockReturnValue(gate.promise)
      const directory = store.loadTenantDirectory()
      const history = store.loadHistory()
      sessionStorage.setItem(sessionIdStorageKey({ tenantId: 7, userId: 71 }), '9001')
      const failed = deferred<{ sessionId: string; count: number; messages: never[] }>()
      api.history.mockReturnValueOnce(failed.promise)
      gate.resolve(DIRECTORY)
      for (let i = 0; i < 20 && api.history.mock.calls.length === 0; i++) {
        await Promise.resolve()
      }
      expect(api.history).toHaveBeenCalledTimes(1)

      failed.reject(new Error('offline'))
      const [gateResult, loaded] = await Promise.all([directory, history])

      expect(gateResult.restoredHistoryFor).toBeNull()
      expect(loaded).toBe(true)
      expect(store.sessionId).toBe('9001')
      expect(store.identity).toEqual({ tenantId: '7', userId: '71' })
      expect(store.sessionIdentity).toEqual({ tenantId: '7', userId: '71' })
      expect(api.createSession).not.toHaveBeenCalled()
      expect(api.history).toHaveBeenCalledTimes(2)
      expect(api.history.mock.calls.map((call) => call[0])).toEqual(['9001', '9001'])
      expect(store.historyLoaded).toBe(true)
      expect(store.historyError).toBeNull()
      // K3：失败的门不得成为可跳过事实；成功补载后既有恢复缺口完成清理。
      expect(store.recoveryGap).toBeNull()
    } finally {
      vi.clearAllTimers()
    }
  })

  it('410 会话已销毁 ⇒ 本地换会话并向后端重新取号（旧指针被新号替换）', async () => {
    api.createSession
      .mockResolvedValueOnce('1001')
      .mockResolvedValueOnce('1002')
    api.chat.mockRejectedValue(new ApiError(
      '会话已销毁', 410, ErrorCode.SESSION_PURGED, { code: ErrorCode.SESSION_PURGED }
    ))
    const store = useAiStore()
    await store.loadTenantDirectory()
    expect(store.sessionId).toBe('1001')

    const result = await store.send('查一下')

    expect(result.outcome).toBe('error')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(api.chat.mock.calls[0]?.[0]).toMatchObject({ sessionId: '1001' })
    expect(api.createSession).toHaveBeenCalledTimes(2)
    expect(store.sessionId).toBe('1002')
    expect(sessionStorage.getItem('ai-session-id:7:71')).toBe('1002')
  })
})
