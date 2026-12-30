/**
 * R06：`sessionExpiryPrompted` 必须是 Pinia state 字段（本页签去重数组），
 * 不能写在 options store 的 actions 里（dev devtools 会把 actions 键包装成函数）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  createSession: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  sessionStatus: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  installIdentityFixture({ sessionId: 7001 })
})

describe('R06 · sessionExpiryPrompted 的 state 归属', () => {
  it('sessionExpiryPrompted 是 $state 上的数组字段', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()

    expect(Object.prototype.hasOwnProperty.call(store.$state, 'sessionExpiryPrompted')).toBe(true)
    expect(Array.isArray(store.$state.sessionExpiryPrompted)).toBe(true)
  })

  it('ALIVE 探测清去重键且不抛错', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionExpiryState = 'expired'
    store.noteSessionExpiredOnce()
    expect(store.sessionExpiryPrompted).toHaveLength(1)
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    api.sessionStatus.mockResolvedValue('ALIVE')

    const state = await store.checkSessionStatus()

    expect(state).toBe('ALIVE')
    expect(store.sessionExpiryState).toBe('alive')
    expect(store.sessionExpiryPrompted).toHaveLength(0)
    expect(errorSpy).not.toHaveBeenCalled()
    errorSpy.mockRestore()
  })

  it('重连 EXPIRED 只提示一次', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    api.sessionStatus.mockResolvedValue('EXPIRED')

    await store.reattachActive()
    await store.reattachActive()

    expect(api.sessionStatus).toHaveBeenCalledTimes(2)
    expect(store.sessionExpiryState).toBe('expired')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(store.notice).not.toBeNull()
    expect(store.sessionExpiryPrompted).toHaveLength(1)
  })

  it('重连 PURGED 只提示一次且使用 PURGED 独立通知', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    api.sessionStatus.mockResolvedValue('PURGED')

    await store.reattachActive()
    await store.reattachActive()

    expect(api.sessionStatus).toHaveBeenCalledTimes(2)
    expect(store.sessionExpiryState).toBe('purged')
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.notice).toBe('本次对话已失效，旧内容仅本机可见；发送已暂停。可新建对话，输入草稿会保留。')
    expect(store.sessionExpiryPrompted).toHaveLength(1)
  })

  it('expired → purged 更新通知文案且不残留过期通知', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = '7001'
    store.sessionExpiryState = 'expired'
    store.noteSessionExpiredOnce()
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(store.notice).toBe('本次对话已过期，旧内容仅本机可见；发送已暂停。可新建对话，输入草稿会保留。')

    store.sessionExpiryState = 'purged'
    store.noteSessionExpiredOnce()
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.notice).toBe('本次对话已失效，旧内容仅本机可见；发送已暂停。可新建对话，输入草稿会保留。')
    expect(store.notice).not.toContain('已过期')
    expect(store.sessionExpiryPrompted).toHaveLength(2)

    store.noteSessionExpiredOnce()
    expect(store.sessionExpiryPrompted).toHaveLength(2)
  })

  it('clearSessionExpiryState 清空去重键后可再次提示', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    api.sessionStatus.mockResolvedValue('EXPIRED')
    await store.reattachActive()
    expect(store.sessionExpiryPrompted).toHaveLength(1)

    store.clearSessionExpiryState()
    expect(store.sessionExpiryPrompted).toHaveLength(0)
    expect(store.sessionExpiryState).toBe('unknown')
    expect(store.noticeCode).toBeNull()

    await store.reattachActive()
    expect(api.sessionStatus).toHaveBeenCalledTimes(2)
    expect(store.sessionExpiryPrompted).toHaveLength(1)
    expect(store.sessionExpiryState).toBe('expired')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(store.notice).not.toBeNull()
  })

  it('clearSessionExpiryState 同时清理 sessionPurged 通知与去重键', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = '7001'
    store.sessionExpiryState = 'purged'
    store.noteSessionExpiredOnce()
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.sessionExpiryPrompted).toHaveLength(1)

    store.clearSessionExpiryState()

    expect(store.sessionExpiryState).toBe('unknown')
    expect(store.sessionExpiryPrompted).toHaveLength(0)
    expect(store.noticeCode).toBeNull()
    expect(store.notice).toBeNull()
  })
})
