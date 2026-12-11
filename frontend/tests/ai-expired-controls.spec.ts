/**
 * N03：过期/销毁会话的恢复卡只读（仅展示层 sessionExpiredReadOnly 并入 disabled/readonly）。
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

function hitlMessage(irreversible = true): ChatMessage {
  return {
    id: 'a-hitl',
    role: 'assistant',
    content: '',
    parts: [{
      kind: 'tool', seg: 0, toolCallId: 'hitl-1',
      name: 'create_task', kind2: 'CONFIRM',
      status: 'pending', requiresAction: true, irreversible,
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

describe('N03 · 过期会话恢复卡只读', () => {
  it('EXPIRED（镜像恢复 HITL）：勾选/拒绝/批准禁用，点击零请求，草稿不变', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage()]
    store.sessionExpiryState = 'expired'
    store.composerDraft = '过期HITL草稿-保留'
    await flushPromises()

    const buttons = wrapper.findAll('[data-testid="gate-actions"] button')
    expect(buttons).toHaveLength(2)
    for (const button of buttons) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    expect(wrapper.get('[data-testid="gate-ack-box"]').attributes('disabled')).toBeDefined()

    await buttons[1]!.trigger('click')
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.composerDraft).toBe('过期HITL草稿-保留')
    wrapper.unmount()
  })

  it('EXPIRED（history-only 恢复 GF）：字段只读、提交禁用/取消本地可用，值与草稿不变', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [gfMessage()]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-1', form: gfSchema,
      status: 'filling', error: null, values: { note: '草稿值' }, fieldErrors: []
    }
    store.composerDraft = '过期GF草稿-保留'
    store.sessionExpiryState = 'expired'
    await flushPromises()

    const form = wrapper.findComponent(FormRenderer)
    expect(form.exists()).toBe(true)
    expect(form.props('readonly')).toBe(true)
    // 过期后 GF 入口不消失：提交保留但禁用；本地取消保留且可用。
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-cancel"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    const input = wrapper.find('input[type="text"]')
    expect(input.exists()).toBe(true)
    expect(input.attributes('disabled')).toBeDefined()
    expect(store.activeForm?.values).toEqual({ note: '草稿值' })

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.activeForm?.values).toEqual({ note: '草稿值' })

    await wrapper.get('[data-testid="gf-cancel"]').trigger('click')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.activeForm).toBeNull()
    expect(store.composerDraft).toBe('过期GF草稿-保留')
    wrapper.unmount()
  })

  it('PURGED：HITL 与排队 GF 取消均禁用，点击零请求', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage(), gfMessage('gf-1'), gfMessage('q-1')]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-1', form: gfSchema,
      status: 'filling', error: null, values: {}, fieldErrors: []
    }
    store.queuedForms = [{ toolCallId: 'q-1', runId: 'run-1', form: gfSchema }]
    store.sessionExpiryState = 'purged'
    await flushPromises()

    for (const button of wrapper.findAll('[data-testid="gate-actions"] button')) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    const queueCancel = wrapper.get('[data-testid="gf-queue-cancel"]')
    expect(queueCancel.attributes('disabled')).toBeDefined()
    await queueCancel.trigger('click')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('ALIVE：HITL/活动 GF/排队取消保持可用', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage(false), gfMessage('gf-1'), gfMessage('q-1')]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-1', form: gfSchema,
      status: 'filling', error: null, values: {}, fieldErrors: []
    }
    store.queuedForms = [{ toolCallId: 'q-1', runId: 'run-1', form: gfSchema }]
    store.sessionExpiryState = 'alive'
    await flushPromises()

    for (const button of wrapper.findAll('[data-testid="gate-actions"] button')) {
      expect(button.attributes('disabled')).toBeUndefined()
    }
    expect(wrapper.findComponent(FormRenderer).props('readonly')).toBe(false)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-queue-cancel"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('UNKNOWN：不得误报过期，HITL/GF/排队取消保持可用', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.messages = [hitlMessage(false), gfMessage('gf-1'), gfMessage('q-1')]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-1', form: gfSchema,
      status: 'filling', error: null, values: {}, fieldErrors: []
    }
    store.queuedForms = [{ toolCallId: 'q-1', runId: 'run-1', form: gfSchema }]
    store.sessionExpiryState = 'unknown'
    await flushPromises()

    for (const button of wrapper.findAll('[data-testid="gate-actions"] button')) {
      expect(button.attributes('disabled')).toBeUndefined()
    }
    expect(wrapper.findComponent(FormRenderer).props('readonly')).toBe(false)
    expect(wrapper.get('[data-testid="gf-queue-cancel"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
