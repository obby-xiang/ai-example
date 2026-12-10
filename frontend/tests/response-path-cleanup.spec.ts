import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { useAiStore } from '@/stores/ai'
import { resetAiIdentityCache, sessionIdStorageKey, writeAiIdentity } from '@/utils/ai-identity'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

describe('响应路径收敛', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    setActivePinia(createPinia())
    for (const fn of Object.values(api)) {
      fn.mockReset()
    }
    api.reattachRun.mockImplementation(() => new Promise(() => {}))
    api.history.mockResolvedValue({ sessionId: 'sess-busy', count: 0, messages: [] })
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-live',
      snapshotStatus: 'RUNNING',
      pendingEntries: [],
      unresolvedExternal: [],
      awaitingExternal: false,
      coveredSeq: '3'
    })
    // RUNNING 权威快照：恢复路径按 coveredSeq 续收，不因缺快照而落 snapshot-unavailable 缺口
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-live',
      sessionId: 'sess-busy',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [],
      pending: [],
      terminal: null
    })
    api.cancel.mockResolvedValue({})
    api.deleteHistory.mockResolvedValue({})
    api.getContext.mockRejectedValue(new ApiError('no context', 404, 'NOT_FOUND', null))
    const identity = { tenantId: 7, userId: 71 }
    resetAiIdentityCache()
    writeAiIdentity(identity)
    sessionStorage.setItem(sessionIdStorageKey(identity), 'sess-busy')
  })

  afterEach(() => {
    useAiStore().adoptFreshSession()
  })

  it('409 只有 runId 时保留手动重挂且不自动接流', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-busy'
    api.chat.mockRejectedValue(new ApiError('busy', 409, 'SESSION_BUSY', {
      code: 'SESSION_BUSY',
      sessionId: 'sess-busy',
      runId: 'run-live',
      degraded: false
    }))

    await store.send('继续')

    expect(store.busyRun).toEqual({ runId: 'run-live' })
    expect(api.reattachRun).not.toHaveBeenCalled()

    await store.reattachBusyRun()

    // 恢复走权威快照（RUNNING + coveredSeq）而不是历史/镜像拼接：快照按该 runId 取
    expect(api.uiSnapshot).toHaveBeenCalledWith('run-live')
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls[0]?.[0]).toBe('run-live')
  })
})
