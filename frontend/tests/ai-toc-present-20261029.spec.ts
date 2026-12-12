/**
 * ToC 前端呈现减负批（2026-10-29）：同一事实只留一个提示面 / 准备中阶段条 / GF 提交后只读锁定 /
 * 失效确认卡禁用决策 / 展开按本轮未终态 / 不可提交表单只读 / 技术词只进诊断 / 硬编码走 locale。
 *
 * <p>本文件只覆盖**呈现层**（AiPanel / FormRenderer / UploadHandoffCard / locales），
 * 不动 `stores/ai.ts`（并行批）：所有现场都用 store 公开字段直接摆好，断言只看 DOM 与 locale 词条。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import ElementPlus from 'element-plus'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore } from '@/stores/workspace'
import { applyLocale } from '@/locales'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'
import UploadHandoffCard from '@/components/AiPanel/UploadHandoffCard.vue'
import type { ActiveGenerativeForm, ChatMessage, MessagePart, PendingToolCall, ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  confirm: vi.fn(),
  frontendToolResult: vi.fn(),
  deleteHistory: vi.fn(),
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

const FORM_SPEC: FormSpec = {
  title: '导出参数',
  fields: [
    { key: 'region', label: '导出范围', type: 'enum', required: true, options: [{ value: 'HB', label: '华北' }] },
    { key: 'note', label: '备注', type: 'text', required: false }
  ]
}

const FORM_ARGS = JSON.stringify({ form: FORM_SPEC })

/** 现行唯一合法 GF：SELECT_DEFINITIONS 单字段 defCodes 多选（通用 GF 已退场）。 */
const SELECTION_FORM: FormSpec = {
  purpose: 'SELECT_DEFINITIONS',
  title: '导出参数',
  fields: [{
    key: 'defCodes',
    label: '配置项',
    type: 'multi_select',
    required: true,
    options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }]
  }]
}

const SELECTION_ARGS = JSON.stringify({ form: SELECTION_FORM })

function buildMessage(parts: MessagePart[], pendingCall: PendingToolCall | null = null, streaming = false): ChatMessage {
  const text = parts.map((part) => (part.kind === 'text' ? part.text : '')).join('')
  return {
    id: 'a-1',
    role: 'assistant',
    content: text,
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall,
    streaming,
    done: !streaming
  }
}

function activeForm(toolCallId: string, status: ActiveGenerativeForm['status']): ActiveGenerativeForm {
  return { toolCallId, runId: 'run-1', form: FORM_SPEC, status, error: null, values: { region: 'HB' }, fieldErrors: [] }
}

function selectionActiveForm(toolCallId: string, status: ActiveGenerativeForm['status']): ActiveGenerativeForm {
  return { toolCallId, runId: 'run-1', form: SELECTION_FORM, status, error: null, values: { defCodes: ['A'] }, fieldErrors: [] }
}

async function mountPanel(
  messages: ChatMessage[],
  options: { realForm?: boolean } = {}
): Promise<ReturnType<typeof mount>> {
  const store = useAiStore()
  store.messages = messages
  store.historyLoaded = true
  store.expanded = true
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const global = options.realForm
    ? { plugins: [ElementPlus], stubs: { ...stubs, FormRenderer: false } }
    : { stubs }
  const wrapper = mount(AiPanel, { global })
  await nextTick()
  return wrapper
}

function zhString(path: string): string {
  const walk = (node: unknown): string => {
    if (typeof node === 'string') {
      return node
    }
    throw new Error(`not a string: ${path}`)
  }
  let cur: unknown = zhCN
  for (const key of path.split('.')) {
    cur = (cur as Record<string, unknown>)[key]
  }
  return walk(cur)
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'OK',
    model: 'm',
    baseUrl: 'b',
    memoryBackend: 'redis',
    sessionTtl: '24h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'i',
    checkedAt: '2026-10-29T08:00:00Z'
  })
  api.history.mockResolvedValue({ sessionId: 'sess-toc', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false })
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.confirm.mockResolvedValue(undefined)
  applyLocale('zh-CN')
  installIdentityFixture()
})

describe('1 · 同一事实只留一个提示面', () => {
  it('挂起池 Alert 在时不叠同义通知；不被覆盖的通知照常显示', async () => {
    const store = useAiStore()
    store.poolSaturated = {
      code: 'SUSPEND_POOL_SATURATED',
      message: 'pool full',
      runId: 'run-1',
      poolSize: 4
    } as never
    store.noticeCode = 'ai.notice.poolSaturatedWithSize'
    store.noticeArgs = { size: 4 }
    store.noticeSeverity = 'error'
    store.notice = '挂起池已饱和（容量 4），请稍后重试。'

    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '回答', streaming: false }])])
    expect(wrapper.find('[data-testid="alert-pool-saturated"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="notice-bar"]').exists()).toBe(false)

    // 对照：换一条不被专属 Alert 覆盖的通知 ⇒ 通知槽照常显示（不做全局静音）
    store.noticeCode = null
    store.noticeArgs = null
    store.noticeSeverity = 'info'
    store.notice = '本轮已取消'
    await nextTick()
    expect(wrapper.find('[data-testid="notice-bar"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('工作区同步反馈条已退役：UI 事件回执是唯一提示面', async () => {
    const store = useAiStore()
    // ① 失败回执（handled=false）
    store.lastUiEventResult = { event: 'cancel_job', handled: false, message: '当前没有进行中的任务' }
    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '回答', streaming: false }])])
    expect(wrapper.find('[data-testid="panel-context-bar"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="alert-ui-event"]').exists()).toBe(true)

    // ② 成功回执（handled=true）：无同步反馈可让位，回执位照常显示
    store.lastUiEventResult = { event: 'cancel_job', handled: true, message: '已取消作业 #9' }
    await nextTick()
    expect(wrapper.find('[data-testid="alert-ui-event"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('接续耗尽路径的短断流同样由统一恢复条承接（不另出通知槽）', async () => {
    const store = useAiStore()
    store.streamInterrupted = true
    store.lastRoundOutcome = 'interrupted'
    // 现行出口：断流耗尽发布 current/manualRecovery(interrupted)，由统一恢复条呈现。
    const error = { scope: 'current' as const, code: 'STREAM_INTERRUPTED', status: 0, at: Date.now() }
    store.currentError = error
    store.manualRecovery = { scope: 'current', reason: 'interrupted', error }

    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '部分回答', streaming: false }])])
    expect(wrapper.find('[data-testid="alert-history-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="notice-bar"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('连接中断')
    expect(wrapper.find('[data-testid="retry-history"]').exists()).toBe(true)
    wrapper.unmount()
  })
})

describe('2 · 准备中阶段条已退役', () => {
  it('preparing 现场不再渲染阶段条/重试出口，且不露 runId', async () => {
    const store = useAiStore()
    store.loading = true
    store.sessionId = 'sess-toc'
    store.activeRunId = 'secret-run-id'
    store.preparingRun = { runId: 'secret-run-id', startedAtMs: Date.now() - 4_000, elapsedMs: 4_000 }

    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '', streaming: true }], null, true)])
    expect(wrapper.find('[data-testid="compaction-status"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="compaction-retry"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('secret-run-id')
    wrapper.unmount()
  })

  it('压缩心跳期间只给宿主消息紫色过程态，顶部无压缩条', async () => {
    const store = useAiStore()
    store.loading = true
    const host = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: true }], null, true)
    host.compactingStartedAtMs = Date.now() - 12_000

    const wrapper = await mountPanel([host])
    expect(wrapper.find('[data-testid="compaction-status"]').exists()).toBe(false)
    const compacting = wrapper.find('[data-testid="compaction-message"]')
    expect(compacting.exists()).toBe(true)
    expect(compacting.text()).toMatch(/已用 1[23] 秒/)
    wrapper.unmount()
  })
  it('压缩计时按秒向上取整：1.6s 显示 2 秒而非 1 秒', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    try {
      vi.setSystemTime(new Date('2026-12-12T00:00:00Z'))
      const store = useAiStore()
      store.loading = true
      const host = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: true }], null, true)
      host.compactingStartedAtMs = Date.now() - 1_600

      const wrapper = await mountPanel([host])
      const compacting = wrapper.find('[data-testid="compaction-message"]')
      expect(compacting.exists()).toBe(true)
      expect(compacting.text()).toContain('已用 2 秒')
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })
})

describe('3 · 生成式表单提交后保留 submitting 只读态直到结局', () => {
  it('已提交未结局：同一张选择卡锁定、卡头已提交、无操作行与 schema', async () => {
    const store = useAiStore()
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'g1',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'running',
      args: SELECTION_ARGS,
      requiresAction: true,
      submittedValues: { defCodes: ['A'] }
    }
    const msg = buildMessage([part], { toolCallId: 'g1', name: 'generative_form', kind: 'FRONTEND', args: { form: SELECTION_FORM }, rawArgs: SELECTION_ARGS, status: 'running' })
    msg.id = 'a-gf'
    store.activeRunId = 'run-1'
    // 提交后 store 已把活动表单切成 submitted（下一步由结局帧收口）
    store.activeForm = selectionActiveForm('g1', 'submitted')

    const wrapper = await mountPanel([msg], { realForm: true })
    const card = wrapper.find('[data-testid="hitl-receipt"]')
    expect(card.exists()).toBe(true)
    expect(wrapper.find('[data-testid="tool-card-g1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-badge-g1"]').text()).toContain('已提交')
    const roForm = wrapper.find('[data-testid="ro-form-g1"]')
    expect(roForm.exists()).toBe(true)

    const body = wrapper.find('[data-testid="ro-body-g1"]')
    expect(body.find('[data-testid="gf-selection-defCodes"]').exists()).toBe(true)
    const boxes = body.findAll('tbody input[type="checkbox"]')
    expect(boxes).toHaveLength(2)
    expect(boxes.every((box) => box.attributes('disabled') !== undefined)).toBe(true)
    expect(boxes.map((box) => (box.element as HTMLInputElement).checked)).toEqual([true, false])
    expect(body.text()).toContain('已选 1/2')
    expect(body.text()).toContain('甲')
    // 只读态零操作：不是置灰，而是操作行整体不存在
    expect(body.findAll('button')).toHaveLength(0)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
    // 不闪 schema / JSON：表单定义键不上屏
    for (const key of ['purpose', 'fields', '{', '[', 'multi_select']) {
      expect(body.text()).not.toContain(key)
    }

    // 结局帧到达（success）⇒ 同一张卡、同一张表单不二次换形
    const receiptElement = card.element
    const formElement = roForm.element
    const live = store.messages[0]!.parts[0] as ToolPart
    live.status = 'succeeded'
    live.requiresAction = false
    await nextTick()
    const receiptAfter = wrapper.find('[data-testid="hitl-receipt"]')
    expect(receiptAfter.exists()).toBe(true)
    expect(receiptAfter.element).toBe(receiptElement)
    expect(wrapper.find('[data-testid="ro-badge-g1"]').text()).toContain('已提交')
    const formAfter = wrapper.find('[data-testid="ro-form-g1"]')
    expect(formAfter.exists()).toBe(true)
    expect(formAfter.element).toBe(formElement)
    expect(wrapper.findAll('[data-testid="ro-form-g1"] tbody input[type="checkbox"]')
      .map((box) => (box.element as HTMLInputElement).checked)).toEqual([true, false])
    expect(wrapper.find('[data-testid="ro-body-g1"]').text()).toContain('已选 1/2')
    wrapper.unmount()
  })

  it('提交在途的只读选择卡在非成功结局仍回填提交值（真实 FormRenderer）', async () => {
    const store = useAiStore()
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'g2',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'running',
      args: SELECTION_ARGS,
      requiresAction: true,
      submittedValues: { defCodes: ['A'] }
    }
    const msg = buildMessage([part], { toolCallId: 'g2', name: 'generative_form', kind: 'FRONTEND', args: { form: SELECTION_FORM }, rawArgs: SELECTION_ARGS, status: 'running' })
    msg.id = 'a-gf2'
    store.activeRunId = 'run-1'
    store.activeForm = selectionActiveForm('g2', 'submitted')

    const wrapper = await mountPanel([msg], { realForm: true })
    const checked = (): boolean[] => wrapper.findAll('[data-testid="ro-form-g2"] tbody input[type="checkbox"]')
      .map((box) => (box.element as HTMLInputElement).checked)

    // 提交在途（结局未到）：卡体就是提交值
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-form-g2"]').exists()).toBe(true)
    expect(checked()).toEqual([true, false])
    expect(wrapper.find('[data-testid="ro-form-g2"]').text()).toContain('已选 1/2')
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-form-g2"]').findAll('button')).toHaveLength(0)

    // 结局 = 执行失败：值不得被清空，仍不退回普通工具卡
    const live = store.messages[0]!.parts[0] as ToolPart
    live.status = 'failed'
    live.requiresAction = false
    await nextTick()
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-form-g2"]').exists()).toBe(true)
    expect(checked()).toEqual([true, false])
    expect(live.submittedValues).toEqual({ defCodes: ['A'] })
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)

    // 结局 = 超时（结果回灌丢失，段被收成 expired）：同样保留提交值
    live.status = 'expired'
    await nextTick()
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-form-g2"]').exists()).toBe(true)
    expect(checked()).toEqual([true, false])
    expect(live.submittedValues).toEqual({ defCodes: ['A'] })
    expect(wrapper.find('[data-testid="ro-form-g2"]').findAll('button')).toHaveLength(0)
    wrapper.unmount()
  })

  it('提交在途不再显示「等待你操作」，走既有工作中语义', async () => {
    const store = useAiStore()
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'g3',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'running',
      args: FORM_ARGS,
      requiresAction: true,
      submittedValues: { region: 'HB' }
    }
    const msg = buildMessage([part], { toolCallId: 'g3', name: 'generative_form', kind: 'FRONTEND', args: { form: FORM_SPEC }, rawArgs: FORM_ARGS, status: 'running' }, true)
    msg.id = 'a-gf3'
    store.activeRunId = 'run-1'
    store.activeForm = activeForm('g3', 'submitted')
    // 挂起语义仍在（runPhase=parked），但人这一侧已经没有待办
    store.suspended = true
    store.loading = true

    const wrapper = await mountPanel([msg])
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="loading-breath"]').text()).toContain('工作中')
    wrapper.unmount()

    // 对照：仍在填写（无提交值）的挂起表单照旧报「等待你操作」
    const store2 = useAiStore()
    const pendingPart: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'g4',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'pending',
      args: FORM_ARGS,
      requiresAction: true
    }
    const pendingMsg = buildMessage([pendingPart], { toolCallId: 'g4', name: 'generative_form', kind: 'FRONTEND', args: { form: FORM_SPEC }, rawArgs: FORM_ARGS, status: 'pending' }, true)
    pendingMsg.id = 'a-gf4'
    store2.activeForm = activeForm('g4', 'filling')
    store2.suspended = true
    store2.loading = false
    const wrapper2 = await mountPanel([pendingMsg])
    expect(wrapper2.find('[data-testid="park-waiting"]').exists()).toBe(true)
    wrapper2.unmount()
  })
})

describe('4 · 失效确认卡禁用批准与拒绝', () => {
  function pendingGate(): ChatMessage {
    return buildMessage(
      [{ kind: 'tool', seg: 0, toolCallId: 'c1', name: 'start_export', kind2: 'CONFIRM', status: 'pending', args: '{"taskId":1}', requiresAction: true }],
      { toolCallId: 'c1', name: 'start_export', kind: 'CONFIRM', args: { taskId: 1 }, rawArgs: '{"taskId":1}', status: 'pending' }
    )
  }

  it('会话已过期 ⇒ 批准与拒绝一并禁用；alive 时两钮可用', async () => {
    const store = useAiStore()
    store.activeRunId = 'run-x'
    // 现行过期只读由会话状态驱动（runExpiry 已退役）。
    store.sessionExpiryState = 'expired'
    const wrapper = await mountPanel([pendingGate()])

    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    const buttons = wrapper.find('[data-testid="gate-actions"]').findAll('button')
    expect(buttons).toHaveLength(2)
    for (const button of buttons) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    wrapper.unmount()

    // 负例：同一张卡，会话仍有效时两钮可用
    const store2 = useAiStore()
    store2.activeRunId = 'run-y'
    store2.sessionExpiryState = 'alive'
    const wrapper2 = await mountPanel([pendingGate()])
    expect(wrapper2.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)
    const live = wrapper2.find('[data-testid="gate-actions"]').findAll('button')
    for (const button of live) {
      expect(button.attributes('disabled')).toBeUndefined()
    }
    wrapper2.unmount()
  })

  it('失效门卡不留下照做不了的「请先勾选确认项」死指令', async () => {
    const store = useAiStore()
    store.activeRunId = 'run-irr'
    store.sessionExpiryState = 'expired'
    const msg = buildMessage(
      [{ kind: 'tool', seg: 0, toolCallId: 'c9', name: 'start_publish', kind2: 'CONFIRM', status: 'pending', args: '{"taskId":3}', requiresAction: true, irreversible: true }],
      { toolCallId: 'c9', name: 'start_publish', kind: 'CONFIRM', args: { taskId: 3 }, rawArgs: '{"taskId":3}', status: 'pending' }
    )
    const wrapper = await mountPanel([msg])
    // 唯一出口：现有过期 banner 说明“新建对话（输入草稿保留）”，头部 new-chat 仍可用
    const banner = wrapper.find('[data-testid="session-expired-readonly"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('新建对话')
    expect(banner.text()).toContain('草稿')
    expect(wrapper.find('[data-testid="new-chat"]').attributes('disabled')).toBeUndefined()
    // 勾选框已禁用 ⇒ 提示行必须一起退场（否则是指着禁用控件的死指令）
    expect(wrapper.find('[data-testid="gate-ack-box"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="gate-ack-hint"]').exists()).toBe(false)
    // 批准/拒绝仍禁用，不伪造本地决策；卡内没有新增第三个出口
    const buttons = wrapper.find('[data-testid="gate-actions"]').findAll('button')
    expect(buttons).toHaveLength(2)
    for (const button of buttons) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    wrapper.unmount()

    // 负例：未过期的不可撤销卡照旧给提示行，按钮按正常规则可用（未勾选时仅「批准」受既有 ack 约束）
    const store2 = useAiStore()
    store2.activeRunId = 'run-irr2'
    store2.sessionExpiryState = 'alive'
    const wrapper2 = await mountPanel([msg])
    expect(wrapper2.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)
    expect(wrapper2.find('[data-testid="gate-ack-hint"]').exists()).toBe(true)
    expect(wrapper2.find('[data-testid="gate-ack-box"]').attributes('disabled')).toBeUndefined()
    expect(wrapper2.find('[data-testid="gate-actions"]').findAll('button')[0]?.attributes('disabled')).toBeUndefined()
    wrapper2.unmount()
  })
})

describe('5 · 确认卡批准后保持展开', () => {
  it('确认卡批准后（决策在途/收口）保持展开，不折叠回弹', async () => {
    const store = useAiStore()
    const msg = buildMessage(
      [{ kind: 'tool', seg: 0, toolCallId: 'c1', name: 'start_export', kind2: 'CONFIRM', status: 'pending', args: '{"taskId":1}', requiresAction: true }],
      { toolCallId: 'c1', name: 'start_export', kind: 'CONFIRM', args: { taskId: 1 }, rawArgs: '{"taskId":1}', status: 'pending' }
    )
    msg.id = 'a-park'
    store.activeRunId = 'run-park'
    store.suspended = true
    store.loading = false

    const wrapper = await mountPanel([msg])
    const actions = wrapper.find('[data-testid="gate-actions"]').findAll('button')
    await actions[1]!.trigger('click')
    await nextTick()

    // 批准后段切只读（status running / decision approved），本轮仍在挂起语义里 ⇒ 卡体保持展开
    const card = wrapper.find('[data-testid="hitl-receipt"]')
    expect(card.exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-body-c1"]').attributes('style') ?? '').not.toContain('display: none')
    expect(wrapper.find('[data-testid="ro-badge-c1"]').text()).toContain('已批准')

    // 决策已送达、挂起已清掉，而重连尚未建立起 loading —— `runPhase` 短暂回到 idle，
    // 但这一轮的决策仍在途（结局帧未到）⇒ 卡体不得折叠再展开
    store.suspended = false
    store.loading = false
    await nextTick()
    expect(wrapper.find('[data-testid="ro-body-c1"]').attributes('style') ?? '').not.toContain('display: none')

    // 结局帧撤掉在途态 ⇒ 本轮收口：现行卡面保持批准时固定的展开态，不折叠
    store.clearGateSubmission('c1')
    await nextTick()
    expect(wrapper.find('[data-testid="ro-body-c1"]').attributes('style') ?? '').not.toContain('display: none')
    wrapper.unmount()
  })

  it('历史恢复期（restoringRecovery）不得把已决只读卡异常展开再折叠', async () => {
    const store = useAiStore()
    // 镜像落屏：末条消息里的已决只读卡（刷新/重新载入后的常态）
    const msg = buildMessage([
      { kind: 'tool', seg: 0, toolCallId: 'p9', name: 'start_publish', kind2: 'CONFIRM', status: 'succeeded', args: '{"taskId":3}', requiresAction: false, decision: 'approved', decidedAt: 1_700_000_000_000 }
    ])
    msg.id = 'a-hist'
    // 恢复在途：restoringRecovery=true，但既没有收流也没有挂起
    store.loading = false
    store.suspended = false
    store.restoringRecovery = true

    const wrapper = await mountPanel([msg])
    // 恢复期不是"本轮未终态"：卡保持既有的折叠形态（不先展开、HTTP 回来再折叠）
    expect(wrapper.find('[data-testid="ro-body-p9"]').attributes('style') ?? '').toContain('display: none')

    // 恢复结束：形态不变（无二次换形）
    store.restoringRecovery = false
    await nextTick()
    expect(wrapper.find('[data-testid="ro-body-p9"]').attributes('style') ?? '').toContain('display: none')
    wrapper.unmount()
  })
})

describe('6 · 不可提交表单字段只读', () => {
  it('会话已过期 ⇒ 表单控件只读、提交禁用、取消仍可用并本地收口', async () => {
    const store = useAiStore()
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'g1',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'pending',
      args: FORM_ARGS,
      requiresAction: true
    }
    const msg = buildMessage([part], { toolCallId: 'g1', name: 'generative_form', kind: 'FRONTEND', args: { form: FORM_SPEC }, rawArgs: FORM_ARGS, status: 'pending' })
    msg.id = 'a-lock'
    store.activeRunId = 'run-lock'
    store.activeForm = activeForm('g1', 'filling')
    store.sessionExpiryState = 'expired'
    store.notice = null
    store.noticeCode = null

    const wrapper = await mountPanel([msg], { realForm: true })
    await flushPromises()
    // 面板 onMounted 的恢复对账先落地，避免在恢复窗口内点击被 store 门禁短路。
    expect(store.businessWriteBlocked).toBe(false)
    const form = wrapper.find('[data-testid="gf-form-g1"]')
    expect(form.exists()).toBe(true)
    const select = form.find('select')
    expect(select.attributes('disabled')).toBeDefined()
    expect(form.find('input[type="text"]').attributes('disabled')).toBeDefined()
    expect(form.find('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
    // 本地原因只解释这张卡的动作，不重复整条 banner 的“新建对话/草稿保留”
    const reason = form.find('[data-testid="gf-readonly-reason"]')
    expect(reason.exists()).toBe(true)
    expect(reason.text()).toBe(zhString('ai.panel.sessionExpired.formReadOnly'))
    expect(reason.text()).not.toContain('新建对话')
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    // 取消是本地收口出口，不随失效一起锁死
    const cancel = form.find('[data-testid="gf-cancel"]')
    expect(cancel.exists()).toBe(true)
    expect(cancel.attributes('disabled')).toBeUndefined()
    expect(store.businessWriteBlocked).toBe(false)

    await cancel.trigger('click')
    await flushPromises()

    expect(store.sessionExpiryState).toBe('expired')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    // 本地过期收口：不发回灌/确认、不写 submittedValues；已选值保留
    expect(store.activeForm).toBeNull()
    expect(store.unsubmittedFormValues['g1']).toEqual({ region: 'HB' })
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    // 持久 banner 已是提示，取消不再追加一次性 notice
    expect(store.noticeCode).toBeNull()
    expect(store.notice).toBeNull()
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)

    // 再渲染：过期卡保留只读态且无提交入口；已选值保留在 unsubmittedFormValues/草稿。
    // 注意：formSpecOf 只重建 SELECT_DEFINITIONS 选择卡的只读 schema；本夹具是通用表单，
    // 只读体走既有「表单内容不可用」回退，不在本批扩展通用 GF 渲染。
    await nextTick()
    const storedPart = store.messages[0]?.parts.find((item) => item.kind === 'tool' && item.toolCallId === 'g1')
    expect(storedPart).toMatchObject({ status: 'expired', requiresAction: false, args: FORM_ARGS })
    expect(wrapper.find('[data-testid="ro-body-g1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('alive 活动表单：操作行与提交/取消正常，无只读原因', async () => {
    const store = useAiStore()
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'g2',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'pending',
      args: FORM_ARGS,
      requiresAction: true
    }
    const msg = buildMessage([part], { toolCallId: 'g2', name: 'generative_form', kind: 'FRONTEND', args: { form: FORM_SPEC }, rawArgs: FORM_ARGS, status: 'pending' })
    msg.id = 'a-live'
    store.activeRunId = 'run-live'
    store.activeForm = activeForm('g2', 'filling')

    const wrapper = await mountPanel([msg], { realForm: true })
    const form = wrapper.find('[data-testid="gf-form-g2"]')
    expect(form.exists()).toBe(true)
    expect(form.find('[data-testid="gf-readonly-reason"]').exists()).toBe(false)
    expect(form.find('[data-testid="gf-cancel"]').attributes('disabled')).toBeUndefined()
    expect(form.find('[data-testid="gf-submit"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })
})

describe('7 · 技术词不上首屏（诊断载体已退役）', () => {
  it('首屏不出现会话 id / 数据版本；panel-diagnostics / 上下文条 / 已同步条均不存在', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    store.sessionId = 'abcdef1234567890'
    workspace.dataVersion = 7

    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '回答', streaming: false }])])
    const text = wrapper.text()
    expect(text).not.toContain('abcdef12')
    expect(text).not.toContain('数据版本')
    // 当前真实载体 = 无：旧的诊断详情 / 上下文条 /「已同步」反馈条都已退役
    expect(wrapper.find('[data-testid="panel-diagnostics"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="panel-context-line"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="context-synced"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('AI 用户面词条不含 Redis / runId / 实例 / 线程池（双语）', () => {
    const banned = ['Redis', 'runId', '实例', '线程池', 'epoch', 'fence', '数据版本', '会话 id']
    const enBanned = ['Redis', 'runId', 'execution instance', 'thread pool', 'epoch', 'fence', 'Data version', 'Session id']
    const zhKeys = [
      'ai.notice.redisUnavailable',
      'ai.notice.missingRunId',
      'ai.panel.toolResult.TOOL_ALREADY_CLAIMED',
      'ai.panel.poolSaturatedDetail',
      'ai.panel.suspendPoolFull'
    ]
    for (const key of zhKeys) {
      const text = zhString(key)
      for (const word of banned) {
        expect(`${key} => ${text}`).not.toContain(word)
      }
    }
    const walk = (node: unknown, path: string): void => {
      if (typeof node === 'string') {
        if (path.startsWith('ai.panel.session') || path.startsWith('ai.panel.dataVersion')) {
          return
        }
        for (const word of enBanned) {
          expect(`${path} => ${node}`).not.toContain(word)
        }
        return
      }
      if (node !== null && typeof node === 'object') {
        for (const [key, value] of Object.entries(node as Record<string, unknown>)) {
          walk(value, `${path}.${key}`)
        }
      }
    }
    walk((enUS as Record<string, unknown>).ai, 'ai')
  })

  it('池饱和两条通知也不带池/容量术语（双语，503 无 body 时的回落路径）', () => {
    const read = (tree: unknown, key: string): string => {
      let cur: unknown = tree
      for (const part of key.split('.')) {
        cur = (cur as Record<string, unknown>)[part]
      }
      return cur as string
    }
    for (const key of ['ai.notice.poolSaturated', 'ai.notice.poolSaturatedWithSize']) {
      const zh = read(zhCN, key)
      for (const word of ['挂起池', '线程池', '容量', '{size}']) {
        expect(zh, `${key} 的 zh 文案`).not.toContain(word)
      }
      const en = read(enUS, key)
      for (const word of ['suspended-run', 'pool', 'capacity', '{size}']) {
        expect(en.toLowerCase(), `${key} 的 en 文案`).not.toContain(word)
      }
    }
  })
})

describe('8 · 硬编码走 locale', () => {
  it('UploadHandoffCard 英文界面不夹中文（兜底标签 / 三态说明 / 选择提示）', async () => {
    applyLocale('en-US')
    const wrapper = mount(UploadHandoffCard, { props: { status: 'missing' } })
    const text = wrapper.find('[data-testid="upload-handoff"]').text()
    expect(text).not.toMatch(/[\u4e00-\u9fa5]/)
    expect(text).toContain('import')
    wrapper.unmount()

    const degraded = mount(UploadHandoffCard, { props: { status: 'unsupported' } })
    expect(degraded.find('[data-testid="upload-handoff"]').text()).not.toMatch(/[\u4e00-\u9fa5]/)
    degraded.unmount()
  })

})

describe('9 · 自动恢复接管本条时面板不回稿', () => {
  it('本条确实被自动恢复接管（结局 interrupted 且消息仍在、loading）⇒ 不回稿', async () => {
    const store = useAiStore()
    const wrapper = await mountPanel([])
    const box = wrapper.find('[data-testid="composer-input"]')
    await box.setValue('原始草稿')

    let resolveSend!: (value: { outcome: 'interrupted'; userMessageId: string }) => void
    const pending = new Promise<{ outcome: 'interrupted'; userMessageId: string }>((resolve) => {
      resolveSend = resolve
    })
    vi.spyOn(store, 'send').mockReturnValue(pending)
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()
    expect((box.element as HTMLTextAreaElement).value).toBe('')

    // 自动恢复接管**本条**：连接仍在跑（loading），本条用户气泡仍在消息流里
    store.loading = true
    store.messages.push({
      id: 'u-1',
      role: 'user',
      content: '原始草稿',
      parts: [{ kind: 'text', seg: 0, text: '原始草稿', streaming: false }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    })
    resolveSend({ outcome: 'interrupted', userMessageId: 'u-1' })
    await flushPromises()

    expect((box.element as HTMLTextAreaElement).value).toBe('')
    expect(store.loading).toBe(true)
    wrapper.unmount()
  })

  it('409 接管回滚（气泡已被删、loading 为真）⇒ 草稿照旧回稿', async () => {
    const store = useAiStore()
    const wrapper = await mountPanel([])
    const box = wrapper.find('[data-testid="composer-input"]')
    await box.setValue('接管中的草稿')

    let resolveSend!: (value: { outcome: 'interrupted'; userMessageId: string }) => void
    const pending = new Promise<{ outcome: 'interrupted'; userMessageId: string }>((resolve) => {
      resolveSend = resolve
    })
    vi.spyOn(store, 'send').mockReturnValue(pending)
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await nextTick()

    // R-04 回滚现场：接管方让 loading 为真，但**本次乐观气泡与助手气泡都已被删**
    //（提示是「这条消息没有发出去」）⇒ 草稿必须留在输入框，否则「只留一处」变成"零处"
    store.loading = true
    resolveSend({ outcome: 'interrupted', userMessageId: 'u-gone' })
    await flushPromises()

    expect(store.messages.some((message) => message.id === 'u-gone')).toBe(false)
    expect((box.element as HTMLTextAreaElement).value).toBe('接管中的草稿')
    wrapper.unmount()
  })

  it('未发送（userMessageId=null，loading 为真）⇒ 草稿照旧回稿', async () => {
    const store = useAiStore()
    const wrapper = await mountPanel([])
    const box = wrapper.find('[data-testid="composer-input"]')
    await box.setValue('没发出去的草稿')

    vi.spyOn(store, 'send').mockImplementation(async () => {
      // `stopping` 等待期间被一次续收插进来：本轮根本没发出去，也没有任何提示面
      store.loading = true
      return { outcome: 'not-sent', userMessageId: null }
    })
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()

    expect((box.element as HTMLTextAreaElement).value).toBe('没发出去的草稿')
    wrapper.unmount()
  })

  it('真失败（loading=false）照旧回稿并聚焦', async () => {
    const store = useAiStore()
    const wrapper = await mountPanel([])
    const box = wrapper.find('[data-testid="composer-input"]')
    await box.setValue('原始草稿')
    const focusSpy = vi.spyOn(box.element as HTMLTextAreaElement, 'focus')

    vi.spyOn(store, 'send').mockResolvedValue({ outcome: 'error', userMessageId: 'u-2' })
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()

    expect((box.element as HTMLTextAreaElement).value).toBe('原始草稿')
    expect(focusSpy).toHaveBeenCalledWith({ preventScroll: true })
    wrapper.unmount()
  })
})
