/**
 * 空态快捷 chips 点即发与可用性闸。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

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

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'AI_AVAILABLE',
    model: 'deepseek-flash',
    baseUrl: 'http://placeholder',
    memoryBackend: 'redis',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z',
    allowedParams: true,
    defaultParams: { temperature: 0.2, topP: null, maxTokens: 1024 }
  })
  api.history.mockResolvedValue({ count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  api.getContext.mockRejectedValue(new Error('not stubbed'))
  installIdentityFixture()
})

describe('空态 chips 点即发', () => {
  it('空态 chips 点即发（不再回填输入框）', async () => {
    const wrapper = await mountPanel()

    const chips = wrapper.findAll('[data-testid="suggestion-chip"]')
    expect(chips.length).toBeGreaterThanOrEqual(4)
    expect(chips[0].text()).toBe('列出全部配置定义')
    expect(chips[0].attributes('aria-label')).toBeTruthy()

    await chips[0].trigger('click')
    await flushPromises()

    expect(api.chat).toHaveBeenCalledTimes(1)
    expect((api.chat.mock.calls[0][0] as Record<string, unknown>).message).toBe('列出全部配置定义')
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value).toBe('')
    wrapper.unmount()
  })

  it('U3：空态 chips 与 composer 共用 health / 挂起 / 待决可用性闸', async () => {
    const wrapper = await mountPanel()
    const store = useAiStore()
    const chip = () => wrapper.find('[data-testid="suggestion-chip"]')

    // 健康可用：chips 可见且可点。
    expect(chip().exists()).toBe(true)
    expect(chip().attributes('disabled')).toBeUndefined()

    // health 不可用 ⇒ 发送闸关闭时建议直接隐藏，而不是置灰。
    store.health = { ...store.health!, available: false }
    await wrapper.vm.$nextTick()
    expect(chip().exists()).toBe(false)
    expect(api.chat).not.toHaveBeenCalled()

    // 挂起/待决等待 ⇒ 同样隐藏（pendingToolCall 由消息派生；空态下以挂起态覆盖同一闸）。
    store.health = { ...store.health!, available: true }
    store.suspended = true
    await wrapper.vm.$nextTick()
    expect(chip().exists()).toBe(false)
    expect(api.chat).not.toHaveBeenCalled()

    wrapper.unmount()
  })
})
