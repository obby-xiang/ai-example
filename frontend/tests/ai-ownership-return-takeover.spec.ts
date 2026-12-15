/**
 * D21：删除跨页签广播、handoff/takenOver 状态与跨页签会话接手逻辑。
 *
 * <p>旧协议消息（released/claim/returning）与旧返回意向键均不得再触发会话迁移/接管；
 * 复制页签始终保持自己的会话，只通过 Web Locks 保证锁账本一致。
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

describe('D21：旧接管入口与返回意向已移除', () => {
  it('store 不暴露 takeover/广播处理方法，复制页签不被旧 released/claim 迁移', async () => {
    seedTab('9701')
    locks.hold(sessionLockName('9701'))

    const store = useAiStore()
    await store.ensureTabOwnership()
    const copySession = store.sessionId
    expect(copySession).not.toBe('9701')
    expect(store.tabOwnership).toBe('owner')
    expect('takeOverSession' in store).toBe(false)
    expect('giveBackTakenOverSession' in store).toBe(false)
    expect('reclaimReturnedSession' in store).toBe(false)
    expect('onOwnershipMessage' in store).toBe(false)

    locks.release(sessionLockName('9701'))
    broadcast({ kind: 'released', sessionId: '9701', pageId: 'page-orig', tenantId: 7, userId: 71 })
    broadcast({
      kind: 'claim',
      sessionId: '9701',
      pageId: 'page-orig',
      tenantId: 7,
      userId: 71,
      returning: true
    })
    await wait(PROBE_BUDGET_MS)
    await flushPromises()

    expect(store.sessionId).toBe(copySession)
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(copySession)
    expect(locks.isHeld(sessionLockName('9701'))).toBe(false)
    expect(api.conversationSnapshot.mock.calls.map((call) => call[0])).not.toContain('9701')
    expect(store.notice).toBeNull()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('旧返回意向键不改变复制页签处理：仍清空继承现场并换新会话', async () => {
    seedTab('9703')
    sessionStorage.setItem(PAGE_ID_KEY, 'page-orig')
    sessionStorage.setItem('ai-session-return-intent', JSON.stringify({
      sessionId: '9703', pageId: 'page-orig', at: Date.now(), fingerprint: '7:71'
    }))
    locks.hold(sessionLockName('9703'))

    const store = useAiStore()
    await store.ensureTabOwnership()

    expect(store.tabOwnership).toBe('owner')
    expect(store.sessionId).not.toBe('9703')
    expect(sessionStorage.getItem('ai-session-return-intent')).toBeNull()
    expect(sessionStorage.getItem(PAGE_ID_KEY)).not.toBe('page-orig')
  })
})
