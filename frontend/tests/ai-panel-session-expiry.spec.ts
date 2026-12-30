/**
 * 2026-12-08：会话过期的发送前保护（不清输入、不建乐观气泡、不自动重发）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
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

const confirmMock = vi.hoisted(() => vi.fn())

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { confirm: confirmMock } }
})

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: true
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  confirmMock.mockReset()
  installIdentityFixture({ sessionId: 7001 })
  api.health.mockResolvedValue({
    available: true, code: 'OK', model: 'm', baseUrl: 'b', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({ sessionId: '7001', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  api.getContext.mockRejectedValue(new Error('no context'))
  api.createSession.mockResolvedValue('7002')
  api.deleteHistory.mockResolvedValue({})
})

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await flushPromises()
  return wrapper
}

async function typeAndSend(wrapper: ReturnType<typeof mount>, text: string): Promise<void> {
  await wrapper.find('[data-testid="composer-input"]').setValue(text)
  await wrapper.find('[data-testid="send-btn"]').trigger('click')
  await flushPromises()
}

describe('2026-12-08 · 发送前过期保护', () => {
  it('EXPIRED + 取消：不发送、不清输入、不建乐观消息', async () => {
    const wrapper = await mountPanel()
    api.sessionStatus.mockResolvedValue('EXPIRED')
    confirmMock.mockRejectedValueOnce('cancel')

    await typeAndSend(wrapper, '还没发出去的消息')

    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(confirmMock.mock.calls[0]?.[0]).toBe('本次对话已过期，消息未发送；新建对话会保留输入草稿。')
    expect(confirmMock.mock.calls[0]?.[1]).toBe('对话已过期')
    expect(confirmMock.mock.calls[0]?.[2]).toMatchObject({ confirmButtonText: '新建对话（保留草稿）' })
    expect(api.chat).not.toHaveBeenCalled()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
      .toBe('还没发出去的消息')
    wrapper.unmount()
  })

  it('PURGED + 取消：确认框使用已失效独立文案，不发送不清输入且不新建会话', async () => {
    const wrapper = await mountPanel()
    api.sessionStatus.mockResolvedValue('PURGED')
    confirmMock.mockRejectedValueOnce('cancel')

    await typeAndSend(wrapper, '已销毁会话草稿')

    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(confirmMock.mock.calls[0]?.[0]).toBe('本次对话已失效，消息未发送；新建对话会保留输入草稿。')
    expect(confirmMock.mock.calls[0]?.[1]).toBe('对话已失效')
    expect(confirmMock.mock.calls[0]?.[2]).toMatchObject({ confirmButtonText: '新建对话（保留草稿）' })
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
      .toBe('已销毁会话草稿')
    wrapper.unmount()
  })
})

describe('2026-12-08 · 过期保护补充回归', () => {
  it('UNKNOWN（状态检查失败）不误报过期，正常发送', async () => {
    const wrapper = await mountPanel()
    api.sessionStatus.mockRejectedValue(new Error('network'))

    await typeAndSend(wrapper, '普通消息')

    expect(confirmMock).not.toHaveBeenCalled()
    expect(api.chat).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('确认新建：换新会话且不自动重发，草稿保留', async () => {
    const wrapper = await mountPanel()
    api.sessionStatus.mockResolvedValue('EXPIRED')
    confirmMock.mockResolvedValueOnce(undefined)
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()

    await typeAndSend(wrapper, '保留的草稿')

    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(api.chat).not.toHaveBeenCalled()
    expect(store.sessionId).toBe('7002')
    expect(store.sessionExpiryState).not.toBe('expired')
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)
    expect(store.composerDraft).toBe('保留的草稿')
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
      .toBe('保留的草稿')
    wrapper.unmount()
  })
})

describe('2026-12-08 · 被动过期检查', () => {
  it('打开面板：EXPIRED 显示单条过期横幅，重复 pageshow 不重复提示', async () => {
    api.sessionStatus.mockResolvedValue('EXPIRED')
    const wrapper = await mountPanel()
    await flushPromises()

    expect(wrapper.find('[data-testid="notice-bar"]').text()).toContain('本次对话已过期')
    window.dispatchEvent(new Event('pageshow'))
    await flushPromises()
    expect(wrapper.findAll('[data-testid="notice-bar"]')).toHaveLength(1)
    wrapper.unmount()
  })

  it('打开面板：PURGED 显示已失效通知与只读横幅，不残留过期文案', async () => {
    api.sessionStatus.mockResolvedValue('PURGED')
    const wrapper = await mountPanel()
    await flushPromises()

    const notice = wrapper.find('[data-testid="notice-bar"]')
    expect(notice.text()).toContain('本次对话已失效')
    expect(notice.text()).not.toContain('本次对话已过期')
    const banner = wrapper.find('[data-testid="session-expired-readonly"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('本次对话已失效，以下内容仅本机可见（只读）')
    expect(banner.text()).not.toContain('本次对话已过期')
    window.dispatchEvent(new Event('pageshow'))
    await flushPromises()
    expect(wrapper.findAll('[data-testid="notice-bar"]')).toHaveLength(1)
    expect(api.createSession).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

describe('2026-12-08 · 旧内容只读标识', () => {
  it('过期后旧内容带只读标识', async () => {
    api.sessionStatus.mockResolvedValue('EXPIRED')
    const wrapper = await mountPanel()
    await flushPromises()

    const banner = wrapper.find('[data-testid="session-expired-readonly"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('本次对话已过期，以下内容仅本机可见（只读）')
    wrapper.unmount()
  })
})

describe('2026-12-08 · 被动 UNKNOWN 与多页签隔离', () => {
  it('被动检查 UNKNOWN：不显示过期横幅、状态保持未知', async () => {
    api.sessionStatus.mockRejectedValue(new Error('redis down'))
    const wrapper = await mountPanel()
    await flushPromises()

    expect(wrapper.find('[data-testid="notice-bar"]').exists()).toBe(false)
    const { useAiStore } = await import('@/stores/ai')
    expect(useAiStore().sessionExpiryState).toBe('unknown')
    wrapper.unmount()
  })

  it('多页签：过期标志按页签隔离，不共享永久状态', async () => {
    const { useAiStore } = await import('@/stores/ai')
    setActivePinia(createPinia())
    const tabA = useAiStore()
    tabA.sessionId = '7001'
    tabA.sessionExpiryState = 'expired'
    tabA.noteSessionExpiredOnce()

    setActivePinia(createPinia())
    const tabB = useAiStore()

    expect(tabB.sessionExpiryState).toBe('unknown')
    expect(tabB.noticeCode).toBeNull()
  })
})

describe('2026-12-08 · /chat SESSION_EXPIRED 兜底', () => {
  it('首轮 expectExistingSession=false；响应过期不清草稿不换会话，后续不再发送', async () => {
    api.sessionStatus.mockResolvedValue('ALIVE')
    const wrapper = await mountPanel()
    const { useAiStore } = await import('@/stores/ai')
    const { ApiError } = await import('@/api/http')
    const { ErrorCode } = await import('@/types/api')
    const store = useAiStore()
    const before = store.sessionId
    api.chat.mockRejectedValue(new ApiError('expired', 410, ErrorCode.SESSION_EXPIRED,
        { code: ErrorCode.SESSION_EXPIRED }))

    // 首轮：已发号（sessionId 非空）但本地没有任何历史 ⇒ false，不得把“已发号”当“已有会话”。
    await typeAndSend(wrapper, '首轮消息')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect((api.chat.mock.calls[0][0] as Record<string, unknown>).expectExistingSession).toBe(false)

    // 过期后本地历史只读保留，但不得继续发送（即使本地已有历史）。
    store.messages = [{
      id: 'u-h1', role: 'user', content: '历史问题',
      parts: [{ kind: 'text', seg: 0, text: '历史问题', streaming: false }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }]
    await typeAndSend(wrapper, '续聊消息')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(store.sessionId).toBe(before)
    expect(store.sessionExpiryState).toBe('expired')
    expect(wrapper.find('[data-testid="notice-bar"]').text()).toContain('本次对话已过期')
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
      .toBe('续聊消息')
    wrapper.unmount()
  })

  it('正常会话有历史续聊：expectExistingSession=true', async () => {
    api.sessionStatus.mockResolvedValue('ALIVE')
    const wrapper = await mountPanel()
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    await vi.waitFor(() => expect(store.historyLoaded).toBe(true))
    store.messages = [{
      id: 'u-h1', role: 'user', content: '历史问题',
      parts: [{ kind: 'text', seg: 0, text: '历史问题', streaming: false }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }]
    await typeAndSend(wrapper, '续聊消息')
    await vi.waitFor(() => expect(api.chat).toHaveBeenCalledTimes(1))
    expect((api.chat.mock.calls[0][0] as Record<string, unknown>).expectExistingSession).toBe(true)
    wrapper.unmount()
  })
})

describe('2026-12-08 · SSE error 帧 SESSION_EXPIRED', () => {
  it('SSE error 帧 SESSION_EXPIRED 识别为过期', async () => {
    api.sessionStatus.mockResolvedValue('ALIVE')
    const wrapper = await mountPanel()
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const before = store.sessionId
    store.composerDraft = '还没发出去的草稿'
    const assistant = {
      id: 'a-expired', role: 'assistant' as const, content: '旧内容',
      parts: [{ kind: 'text' as const, seg: 0, text: '旧内容', streaming: true }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: true, done: false
    }
    store.messages = [assistant]
    const adopt = vi.spyOn(store, 'adoptFreshSession')

    store.handleFrame({ type: 'error', runId: 'run-expired', code: 'SESSION_EXPIRED', message: '会话已过期' })
    await flushPromises()

    expect(store.sessionExpiryState).toBe('expired')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(store.sessionId).toBe(before)
    expect(store.composerDraft).toBe('还没发出去的草稿')
    expect(adopt).not.toHaveBeenCalled()
    expect(api.chat).not.toHaveBeenCalled()
    expect(assistant.streaming).toBe(false)
    expect(assistant.done).toBe(true)
    expect(wrapper.find('[data-testid="notice-bar"]').text()).toContain('本次对话已过期')
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    wrapper.unmount()
  })
})

describe('2026-12-08 · 新建对话统一确认框', () => {
  it('新建对话走 ElMessageBox：保留运行说明与草稿提示，取消/确认语义不变', async () => {
    const wrapper = await mountPanel()
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.messages = [{
      id: 'u-1', role: 'user', content: '问题', parts: [{ kind: 'text', seg: 0, text: '问题', streaming: false }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }]
    await flushPromises()
    const reset = vi.spyOn(store, 'resetSession').mockResolvedValue(undefined)
    confirmMock.mockRejectedValueOnce('cancel')

    await wrapper.find('[data-testid="new-chat"]').trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalledTimes(1)
    const [message, title] = confirmMock.mock.calls[0] as [string, string]
    expect(title).toBe('开始新对话？')
    expect(message).toContain('当前对话将被清空')
    expect(message).toContain('输入框草稿会保留')
    expect(reset).not.toHaveBeenCalled()

    confirmMock.mockResolvedValueOnce(undefined)
    await wrapper.find('[data-testid="new-chat"]').trigger('click')
    await flushPromises()
    expect(reset).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})
