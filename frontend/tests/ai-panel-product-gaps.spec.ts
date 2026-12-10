/**
 * 面板真实产品缺口 P1/P3/P4 + 既有行为保护的独立 focused 测试。
 *
 * <p>不修改 `ai-panel-parts-render.spec.ts`（另一 owner 的迁移文件）；本文件只锁本批生产行为：
 * 空卡不可交互（requiresAction 门卡保持 BASE 不变）、复制按钮按 parts 非空、
 * start_publish 安全标题与业务标题；同时保护既有决策：cancelled GF 保留已选值只读确认、
 * 普通 skipped 默认隐藏、unknown 维持既定“无状态标签”。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, MessagePart, ToolPart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { readOnlyFormValues } from '@/utils/ai-panel-readonly-values'
import type { FormSpec } from '@/types/form-schema'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn()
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

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

function buildMessage(parts: MessagePart[], id = 'a-1'): ChatMessage {
  return {
    id,
    role: 'assistant',
    content: parts.map((part) => (part.kind === 'text' ? part.text : '')).join(''),
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

function toolPart(overrides: Partial<ToolPart>): ToolPart {
  return {
    kind: 'tool',
    seg: 0,
    toolCallId: 't1',
    name: 'check_job_status',
    kind2: 'BACKEND',
    status: 'succeeded',
    args: '{}',
    requiresAction: false,
    ...overrides
  } as ToolPart
}

async function mountPanel(messages: ChatMessage[]): Promise<ReturnType<typeof mount>> {
  const store = useAiStore()
  store.messages = messages
  store.historyLoaded = true
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  Object.values(api).forEach((fn) => fn.mockReset())
  api.health.mockResolvedValue({
    available: true, code: 'OK', model: 'm', baseUrl: 'b', memoryBackend: 'redis', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({ sessionId: 's-1', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [] })
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
})

enableAutoUnmount(afterEach)

describe('P1 空工具卡', () => {
  it('空普通工具卡：卡头 disabled、无 aria-expanded、无卡体、点击不展开', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({ toolCallId: 'z1', args: '{}', result: '', reason: '' })
    ])])
    const head = wrapper.find('[data-testid="block-toggle-a-1:z1"]')
    expect(head.exists()).toBe(true)
    expect(head.attributes('disabled')).toBeDefined()
    expect(head.attributes('aria-expanded')).toBeUndefined()
    expect(head.findAll('svg')).toHaveLength(1)
    expect(wrapper.find('[data-testid="block-body-a-1:z1"]').exists()).toBe(false)

    await head.trigger('click')
    expect(wrapper.find('[data-testid="block-body-a-1:z1"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('非空普通工具卡仍可展开，有 aria-expanded/controls', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({ toolCallId: 'ok1', args: '{"taskId":3}', result: '任务清单' })
    ])])
    const head = wrapper.find('[data-testid="block-toggle-a-1:ok1"]')
    expect(head.attributes('disabled')).toBeUndefined()
    expect(head.attributes('aria-expanded')).toBe('false')
    expect(head.attributes('aria-controls')).toBe('business-card-body-a-1:ok1')
    expect(wrapper.find('[data-testid="block-body-a-1:ok1"]').exists()).toBe(true)

    await head.trigger('click')
    expect(head.attributes('aria-expanded')).toBe('true')
    wrapper.unmount()
  })

  it('requiresAction 门卡保持 BASE 卡头/chevron/展开，gate 卡体与按钮不受空卡规则影响', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({ toolCallId: 'g1', name: 'start_export', kind2: 'CONFIRM', status: 'pending', args: '{"taskId":3}', requiresAction: true })
    ])])
    const head = wrapper.find('[data-testid="block-toggle-a-1:g1"]')
    expect(head.attributes('disabled')).toBeUndefined()
    expect(head.attributes('aria-expanded')).toBe('true')
    expect(head.attributes('aria-controls')).toBe('business-card-body-a-1:g1')
    expect(head.findAll('svg')).toHaveLength(2)
    expect(wrapper.find('[data-testid="block-body-a-1:g1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="hitl-gate"] button')).toHaveLength(2)
    wrapper.unmount()
  })

  it('只读 GF 卡体不因空内容规则消失', async () => {
    const gf = toolPart({
      toolCallId: 'gf1',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'succeeded',
      submittedValues: { defCodes: ['A'] },
      args: JSON.stringify({ form: { purpose: 'SELECT_DEFINITIONS', fields: [] } })
    })
    const wrapper = await mountPanel([buildMessage([gf])])
    expect(wrapper.find('[data-testid="ro-body-gf1"]').exists()).toBe(true)
    wrapper.unmount()
  })
})

describe('P2 cancelled GF 取值（BASE 保护：已选值只读保留）', () => {
  const spec = { purpose: 'SELECT_DEFINITIONS', fields: [] } as unknown as FormSpec

  it('cancelled status 保留 submittedValues 供只读确认，不清空', () => {
    const card = toolPart({
      toolCallId: 'g9', name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled',
      submittedValues: { defCodes: ['B'] }
    })
    expect(readOnlyFormValues(card, spec, {})).toEqual({ defCodes: ['B'] })
  })

  it('cancelled decision 同样保留 submittedValues；无提交值时才回退 unsubmitted', () => {
    const withSubmitted = toolPart({
      toolCallId: 'g9', name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled',
      decision: 'cancel', submittedValues: { defCodes: ['B'] }
    })
    expect(readOnlyFormValues(withSubmitted, spec, { g9: { defCodes: ['A'] } })).toEqual({ defCodes: ['B'] })
    const withoutSubmitted = toolPart({
      toolCallId: 'g10', name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled',
      decision: 'cancel'
    })
    expect(readOnlyFormValues(withoutSubmitted, spec, { g10: { defCodes: ['A'] } })).toEqual({ defCodes: ['A'] })
  })

  it('无提交值且无回退时仍显式空选；已受理提交优先', () => {
    const empty = toolPart({
      toolCallId: 'g11', name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled'
    })
    expect(readOnlyFormValues(empty, spec, {})).toEqual({ defCodes: [] })
    const approved = toolPart({
      toolCallId: 'g12', name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded',
      submittedValues: { defCodes: ['B'] }
    })
    expect(readOnlyFormValues(approved, spec, { g12: { defCodes: ['A'] } })).toEqual({ defCodes: ['B'] })
  })
})

describe('P3 复制按钮', () => {
  it('text part 非空即使 content 为空也出按钮；part 为空即使 content 有字也不出', async () => {
    const inconsistent = buildMessage([{ kind: 'text', seg: 0, text: '段里有正文', streaming: false }], 'a-inc')
    inconsistent.content = ''
    const empty = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: false }], 'a-empty')
    empty.content = '投影里有正文但段是空的'

    const wrapper = await mountPanel([inconsistent, empty])
    expect(wrapper.findAll('[data-testid^="copy-msg-"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="copy-msg-a-inc"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="copy-msg-a-empty"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('skipped-only 消息不出复制按钮', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({ toolCallId: 'skc', name: 'start_import', status: 'skipped', args: '{}', result: 'RAW_SKIPPED_TEXT' })
    ], 'a-skip')])
    expect(wrapper.find('[data-testid="copy-msg-a-skip"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('P4 start_publish 标题与 DANGER 操作名', () => {
  const preflight = {
    target: { taskId: 5, title: '订单配置导入', type: 'IMPORT', status: 'ACTIVE' },
    checks: [], impact: '', reportHash: 'h'
  }

  it('pending CONFIRM 且有完整 preflight：显示任务类型/编号/标题', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({
        toolCallId: 'pf1', name: 'start_publish', kind2: 'CONFIRM', status: 'pending',
        args: '{"taskId":5}', requiresAction: true, preflight
      })
    ])])
    expect(wrapper.find('[data-testid="card-title-pf1"]').text()).toBe('待你确认：导入 任务 #5『订单配置导入』')
    wrapper.unmount()
  })

  it('缺 preflight 时回落安全动作名；未知工具仍为「其他操作」', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({ toolCallId: 'p0', name: 'start_publish', kind2: 'CONFIRM', status: 'pending', args: '{"taskId":5}', requiresAction: true }),
      toolPart({ toolCallId: 'd0', name: 'danger_tool', kind2: 'CONFIRM', status: 'pending', args: '{"x":1}', requiresAction: true })
    ])])
    expect(wrapper.find('[data-testid="card-title-p0"]').text()).toBe('启动发布作业')
    expect(wrapper.find('[data-testid="card-title-d0"]').text()).toBe('其他操作')
    wrapper.unmount()
  })

  it('不可逆 start_publish 勾选文案带具体动作名', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({
        toolCallId: 'pub1', name: 'start_publish', kind2: 'CONFIRM', status: 'pending',
        args: '{"taskId":9}', requiresAction: true, irreversible: true
      })
    ])])
    expect(wrapper.find('[data-testid="gate-ack"]').text()).toContain('确认启动发布作业，执行后无法恢复')
    wrapper.unmount()
  })
})

describe('skipped 与 unknown', () => {
  it('普通 skipped 保持 BASE 隐藏：无卡、无复制、原文不上屏', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({
        toolCallId: 'sk1', name: 'start_import', status: 'skipped',
        args: '{"secret":"RAW_ARG"}', result: 'RAW_RESULT_TEXT'
      })
    ])])
    expect(wrapper.find('[data-testid="block-toggle-a-1:sk1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="copy-msg-a-1"]').exists()).toBe(false)
    const html = wrapper.html()
    expect(html).not.toContain('start_import')
    expect(html).not.toContain('RAW_ARG')
    expect(html).not.toContain('RAW_RESULT_TEXT')
    wrapper.unmount()
  })

  it('unknown 维持无状态标签，不出现「结局未知/需人工核对」', async () => {
    const wrapper = await mountPanel([buildMessage([
      toolPart({ toolCallId: 'u1', status: 'unknown', result: '事实文本' })
    ])])
    expect(wrapper.find('[data-testid="card-status-u1"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('结局未知')
    expect(wrapper.text()).not.toContain('需人工核对')
    wrapper.unmount()
  })
})
