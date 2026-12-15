/**
 * D21：复制页签不再记录复制来源资格，也不接管原会话（无 handoff/takenOver）。
 *
 * <p>原页签关闭、锁释放或旧 released 消息到达时，复制页签始终使用自己的会话；
 * 用户主动新建/切换身份同样只影响本页签自己的会话。
 */
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import {
  LOCK_PROBE_ATTEMPTS,
  LOCK_PROBE_RETRY_MS,
  PAGE_ID_KEY,
  useAiStore
} from '@/stores/ai'
import { sessionIdStorageKey, sessionLockName } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'
import {
  channels,
  FakeBroadcastChannel,
  FakeLockManager,
  seedTab,
  wait
} from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  conversationSnapshot: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

let locks: FakeLockManager

const PROBE_BUDGET_MS = LOCK_PROBE_ATTEMPTS * LOCK_PROBE_RETRY_MS + 400

function broadcast(message: Record<string, unknown>): void {
  new FakeBroadcastChannel('ai-session-ownership').postMessage(message)
}

beforeEach(() => {
  sessionStorage.clear()
  channels.clear()
  setActivePinia(createPinia())
  locks = new FakeLockManager()
  Object.defineProperty(navigator, 'locks', { value: locks, configurable: true })
  vi.stubGlobal('BroadcastChannel', FakeBroadcastChannel)

  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false
  })
  api.deleteHistory.mockResolvedValue({})
  api.cancel.mockResolvedValue({})
  api.conversationSnapshot.mockResolvedValue({
    conversationId: 'x', version: 1, coveredSeq: 0, activeRunId: null,
    runStatus: 'IDLE', messages: [], pendingCards: []
  })
  installIdentityFixture()
})

afterEach(() => {
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('D21：复制页签不接管原会话', () => {
  it('原页签关闭（锁释放 + released）⇒ 空白副本保持自己的会话，不读原历史、不抢锁', async () => {
    seedTab('9601')
    sessionStorage.setItem(PAGE_ID_KEY, 'page-orig')
    locks.hold(sessionLockName('9601'))

    const store = useAiStore()
    await store.ensureTabOwnership()
    const copySession = store.sessionId
    expect(copySession).not.toBe('9601')
    expect(store.tabOwnership).toBe('owner')
    expect(locks.isHeld(sessionLockName(copySession))).toBe(true)

    locks.release(sessionLockName('9601'))
    broadcast({ kind: 'released', sessionId: '9601', pageId: 'page-orig', tenantId: 7, userId: 71 })
    await wait(PROBE_BUDGET_MS)
    await flushPromises()

    expect(store.sessionId).toBe(copySession)
    expect(store.tabOwnership).toBe('owner')
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(copySession)
    expect(api.conversationSnapshot.mock.calls.map((call) => call[0])).not.toContain('9601')
    expect(locks.isHeld(sessionLockName('9601'))).toBe(false)
    expect(locks.isHeld(sessionLockName(copySession))).toBe(true)
    expect(store.notice).toBeNull()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('旧广播对任意其他会话也不触发迁移或抢锁', async () => {
    seedTab('9604')
    locks.hold(sessionLockName('9604'))

    const store = useAiStore()
    await store.ensureTabOwnership()
    const copySession = store.sessionId

    broadcast({ kind: 'released', sessionId: '9699', pageId: 'page-other', tenantId: 7, userId: 71 })
    await wait(PROBE_BUDGET_MS)
    await flushPromises()

    expect(store.sessionId).toBe(copySession)
    expect(api.conversationSnapshot.mock.calls.map((call) => call[0])).not.toContain('9699')
    expect(locks.isHeld(sessionLockName('9699'))).toBe(false)
  })
})
