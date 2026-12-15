/**
 * 页签所有权生命周期（D21 边界）：不做跨页签广播、不做会话接手/迁移。
 *
 * <p>复制页签只通过 pageId + Web Locks 判定并起自己的新会话；原页签关闭/锁释放/broadcast
 * 都不会让本页签迁移到原会话。换会话前只释放本页签持有的旧锁，不碰别人的锁。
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
import {
  mirrorStorageKey,
  sessionIdStorageKey,
  sessionLockName
} from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'
import {
  channels,
  FakeBroadcastChannel,
  FakeLockManager,
  pageEvent,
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

/** 模拟另一页签发送一条旧协议广播（本页签不应有监听/接手行为）。 */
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
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  installIdentityFixture()
})

afterEach(() => {
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('D21：原页签离开/广播不触发复制页签接管', () => {
  it('原页签锁释放且广播 released ⇒ 复制页签保持自己的会话，不迁移、不读原历史', async () => {
    seedTab('9202')
    locks.hold(sessionLockName('9202'))

    const store = useAiStore()
    await store.ensureTabOwnership()
    const ownSession = store.sessionId
    expect(ownSession).not.toBe('9202')
    expect(channels.size).toBe(0)

    locks.release(sessionLockName('9202'))
    broadcast({ kind: 'released', sessionId: '9202', pageId: 'page-orig', tenantId: 7, userId: 71 })
    await wait(PROBE_BUDGET_MS)
    await flushPromises()

    expect(store.sessionId).toBe(ownSession)
    expect(store.tabOwnership).toBe('owner')
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(ownSession)
    expect(api.conversationSnapshot.mock.calls.map((call) => call[0])).not.toContain('9202')
    expect(locks.isHeld(sessionLockName('9202'))).toBe(false)
    expect(locks.isHeld(sessionLockName(ownSession))).toBe(true)
    expect(store.notice).toBeNull()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('别人的会话广播不改变本页签会话与锁', async () => {
    seedTab('9203')
    locks.hold(sessionLockName('9203'))

    const store = useAiStore()
    await store.ensureTabOwnership()
    const ownSession = store.sessionId
    expect(locks.isHeld(sessionLockName(ownSession))).toBe(true)

    locks.hold(sessionLockName('9211'))
    locks.release(sessionLockName('9211'))
    broadcast({ kind: 'released', sessionId: '9211', pageId: 'page-other', tenantId: 7, userId: 71 })
    await wait(PROBE_BUDGET_MS)
    await flushPromises()

    expect(store.sessionId).toBe(ownSession)
    expect(locks.isHeld(sessionLockName(ownSession))).toBe(true)
    expect(locks.isHeld(sessionLockName('9211'))).toBe(false)
    expect(api.conversationSnapshot.mock.calls.map((call) => call[0])).not.toContain('9211')
  })

  it('pagehide/pageshow 不广播 released/claim，也不同步释放锁或写返回意向', async () => {
    seedTab('9208')
    sessionStorage.setItem(PAGE_ID_KEY, 'page-bfcache')
    const store = useAiStore()
    await store.ensureTabOwnership()
    expect(store.tabOwnership).toBe('owner')
    expect(channels.size).toBe(0)

    window.dispatchEvent(pageEvent('pagehide', false))
    window.dispatchEvent(pageEvent('pageshow', true))
    await flushPromises()

    expect(channels.size).toBe(0)
    expect(sessionStorage.getItem('ai-session-return-intent')).toBeNull()
    expect(locks.isHeld(sessionLockName('9208'))).toBe(true)
    expect(store.sessionId).toBe('9208')
    expect(store.tabOwnership).toBe('owner')
  })
})

describe('adoptFreshSession 换 id：只释放本页签文档持有的旧锁', () => {
  it('换 id 前释放旧会话的锁，新会话照旧认领', async () => {
    seedTab('9206')
    const store = useAiStore()
    await store.ensureTabOwnership()
    expect(store.tabOwnership).toBe('owner')
    expect(locks.isHeld(sessionLockName('9206'))).toBe(true)

    locks.hold(sessionLockName('9207'))

    expect(store.adoptFreshSession()).toBe('')
    await flushPromises()
    expect(locks.isHeld(sessionLockName('9206'))).toBe(false)
    expect(locks.isHeld(sessionLockName('9207'))).toBe(true)

    const nextId = await store.ensureSession()
    expect(nextId).not.toBe('')
    expect(nextId).not.toBe('9206')
    await store.claimSessionOwnership(nextId)
    await flushPromises()
    expect(locks.isHeld(sessionLockName(nextId))).toBe(true)
  })

  it('unsupported（无 Web Locks）⇒ 换 id 照旧可用，不抛错', async () => {
    Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
    const store = useAiStore()
    const before = store.sessionId

    expect(store.adoptFreshSession()).toBe('')
    const nextId = await store.ensureSession()

    expect(nextId).not.toBe('')
    expect(nextId).not.toBe(before)
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(nextId)
    expect(sessionStorage.getItem(mirrorStorageKey(before))).toBeNull()
  })
})
