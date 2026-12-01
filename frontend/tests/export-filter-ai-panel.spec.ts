import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import { useAiStore } from '@/stores/ai'
import type { ChatMessage, ToolPart } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/utils/markdown', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  renderMermaidSvg: () => Promise.resolve(null),
  setStreamFlushHandler: () => {}
}))

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  api.health.mockResolvedValue({ available: true })
  api.history.mockResolvedValue({ messages: [] })
  installIdentityFixture()
})

enableAutoUnmount(afterEach)

const initialItems = [{ defCode: 'CURRENCY', conditions: { code: 'CNY', name: '旧名称' } }]
const finalItems = [{ defCode: 'CURRENCY', conditions: { code: 'EUR', name: '欧元' } }]

function args(items = initialItems): string {
  return JSON.stringify({
    taskId: 7,
    items,
    currentValues: items,
    schema: [{
      defCode: 'CURRENCY',
      defName: '货币字典',
      fields: [
        { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
        { key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false }
      ]
    }],
    revision: 4,
    fingerprint: 'fp-pending'
  })
}

function message(status: ToolPart['status'] = 'pending'): ChatMessage {
  const part: ToolPart = {
    kind: 'tool',
    seg: 0,
    toolCallId: 'export-terminal',
    name: 'start_export',
    kind2: 'CONFIRM',
    status,
    args: args(),
    requiresAction: status === 'pending'
  }
  return {
    id: `message-${status}`,
    role: 'assistant',
    content: '',
    parts: [part],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

function field(wrapper: VueWrapper, key: string) {
  return wrapper.get(`[data-testid$="-${key}"]`)
}

function expectSameForm(wrapper: VueWrapper, readonly: boolean): void {
  expect(wrapper.findAll('[data-section-key="__common__"]')).toHaveLength(1)
  expect(wrapper.find('[data-section-key="CURRENCY"]').exists()).toBe(true)
  expect(wrapper.text()).toContain('货币字典')
  expect((field(wrapper, 'common_name').element as HTMLInputElement).value).toBe('欧元')
  expect((field(wrapper, 'def0_code').element as HTMLInputElement).value).toBe('EUR')
  expect((field(wrapper, 'common_name').element as HTMLInputElement).disabled).toBe(readonly)
  expect((field(wrapper, 'def0_code').element as HTMLInputElement).disabled).toBe(readonly)
  expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(!readonly)
  expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(!readonly)
  expect(wrapper.find('[data-testid="ro-rows-export-terminal"]').exists()).toBe(false)
  expect(wrapper.find('fieldset[data-testid^="filter-group-"]').exists()).toBe(false)
}

describe('AI export filter terminal rendering', () => {
  it('keeps pending success rejected cancelled and history forms identical with final values', async () => {
    const current = message()
    const store = useAiStore()
    store.messages = [current]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.suspended = true
    const wrapper = mount(AiPanel)
    await wrapper.vm.$nextTick()

    await field(wrapper, 'common_name').setValue('欧元')
    await field(wrapper, 'def0_code').setValue('EUR')
    expectSameForm(wrapper, false)

    const part = store.messages[0]!.parts[0] as ToolPart
    part.exportFilterDraft = finalItems
    part.args = args(finalItems)
    part.requiresAction = false
    part.status = 'succeeded'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true)

    part.status = 'rejected'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true)

    part.status = 'cancelled'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true)

    store.messages = [message('succeeded')]
    const historyPart = store.messages[0]!.parts[0] as ToolPart
    historyPart.args = args(finalItems)
    historyPart.requiresAction = false
    await flushPromises()
    expectSameForm(wrapper, true)
  })
})
