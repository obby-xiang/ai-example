/**
 * N03 返修：模拟真实时序——行已按 ALIVE 渲染后，仅切换 sessionExpiryState，
 * 同一行必须立即更新 disabled/readonly（v-memo 依赖 sessionExpiredReadOnly）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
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
  feedbackSubmit: vi.fn(),
  sessionStatus: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span><slot /></span>' },
  SpreadGrid: true,
  DefSelector: true,
  TaxUnitMultiSelect: true,
  UploadHandoffCard: true
}

const gfSchema: FormSpec = {
  fields: [{ key: 'note', label: '备注', type: 'text', required: false }]
}

function hitlMessage(): ChatMessage {
  return {
    id: 'a-hitl',
    role: 'assistant',
    content: '',
    parts: [{
      kind: 'tool', seg: 0, toolCallId: 'hitl-1',
      name: 'create_task', kind2: 'CONFIRM',
      status: 'pending', requiresAction: true, irreversible: true,
      args: '{"taskName":"N03"}'
    }],
    reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
  } as ChatMessage
}

function gfMessage(toolCallId = 'gf-1'): ChatMessage {
  const part: ToolPart = {
    kind: 'tool', seg: 0, toolCallId,
    name: 'generative_form', kind2: 'FRONTEND',
    status: 'pending', requiresAction: true,
    args: JSON.stringify({ form: gfSchema })
  }
  return {
    id: `a-${toolCallId}`,
    role: 'assistant',
    content: '',
    parts: [part],
    reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
  } as ChatMessage
}

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  installIdentityFixture({ sessionId: 7001 })
  api.health.mockResolvedValue({ available: true })
  api.history.mockResolvedValue({ sessionId: '', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  api.getContext.mockRejectedValue(new Error('no context'))
  api.createSession.mockResolvedValue('7002')
  api.deleteHistory.mockResolvedValue({})
})

describe('N03 返修 · 仅切换过期状态时同一行即时失效', () => {
  it('HITL：ALIVE 渲染后切 expired，勾选/拒绝/批准同一行立即 disabled，零请求草稿不变', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage()]
    store.sessionExpiryState = 'alive'
    store.composerDraft = 'N03时序草稿-保留'
    store.ackGate('hitl-1')
    await flushPromises()
    const enabled = [...wrapper.findAll('[data-testid="gate-actions"] button')]
    expect(enabled).toHaveLength(2)
    for (const button of enabled) {
      expect(button.attributes('disabled')).toBeUndefined()
    }
    expect(wrapper.get('[data-testid="gate-ack-box"]').attributes('disabled')).toBeUndefined()

    store.sessionExpiryState = 'expired'
    await flushPromises()

    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    for (const button of wrapper.findAll('[data-testid="gate-actions"] button')) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    expect(wrapper.get('[data-testid="gate-ack-box"]').attributes('disabled')).toBeDefined()

    await wrapper.findAll('[data-testid="gate-actions"] button')[1]!.trigger('click')
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.composerDraft).toBe('N03时序草稿-保留')
    wrapper.unmount()
  })

  it('GF：ALIVE 渲染后切 expired，同一行 readonly/字段禁用、提交禁用/取消可用，值不变', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [gfMessage()]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-1', form: gfSchema,
      status: 'filling', error: null, values: { note: '时序草稿值' }, fieldErrors: []
    }
    store.composerDraft = '过期GF草稿-保留'
    store.sessionExpiryState = 'alive'
    await flushPromises()
    expect(wrapper.findComponent(FormRenderer).props('readonly')).toBe(false)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.find('input[type="text"]').attributes('disabled')).toBeUndefined()

    store.sessionExpiryState = 'expired'
    await flushPromises()

    expect(wrapper.findComponent(FormRenderer).props('readonly')).toBe(true)
    // 过期后 GF 入口不消失：提交保留但禁用；本地取消保留且可用（只读卡仍需本地收口出口）。
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-cancel"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('input[type="text"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    expect(store.activeForm?.values).toEqual({ note: '时序草稿值' })

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.activeForm?.values).toEqual({ note: '时序草稿值' })

    await wrapper.get('[data-testid="gf-cancel"]').trigger('click')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.activeForm).toBeNull()
    expect(store.composerDraft).toBe('过期GF草稿-保留')
    wrapper.unmount()
  })

  it('PURGED：ALIVE 渲染后切 purged，HITL 与排队 GF 取消同一行立即 disabled', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage(), gfMessage('gf-1'), gfMessage('q-1')]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-1', form: gfSchema,
      status: 'filling', error: null, values: {}, fieldErrors: []
    }
    store.queuedForms = [{ toolCallId: 'q-1', runId: 'run-1', form: gfSchema }]
    store.sessionExpiryState = 'alive'
    store.ackGate('hitl-1')
    await flushPromises()
    for (const button of wrapper.findAll('[data-testid="gate-actions"] button')) {
      expect(button.attributes('disabled')).toBeUndefined()
    }
    expect(wrapper.get('[data-testid="gf-queue-cancel"]').attributes('disabled')).toBeUndefined()

    store.sessionExpiryState = 'purged'
    await flushPromises()

    for (const button of wrapper.findAll('[data-testid="gate-actions"] button')) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    expect(wrapper.get('[data-testid="gf-queue-cancel"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="gf-queue-cancel"]').trigger('click')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('ALIVE/UNKNOWN 恢复可用：expired→unknown→alive 同一行重新启用，不误报过期', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage()]
    store.sessionExpiryState = 'expired'
    store.ackGate('hitl-1')
    await flushPromises()
    expect(wrapper.findAll('[data-testid="gate-actions"] button')[1]!.attributes('disabled')).toBeDefined()

    store.sessionExpiryState = 'unknown'
    await flushPromises()
    expect(wrapper.findAll('[data-testid="gate-actions"] button')[1]!.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)

    store.sessionExpiryState = 'alive'
    await flushPromises()
    expect(wrapper.findAll('[data-testid="gate-actions"] button')[0]!.attributes('disabled')).toBeUndefined()
    expect(wrapper.findComponent(FormRenderer).exists()).toBe(false)
    wrapper.unmount()
  })
})
