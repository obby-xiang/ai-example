import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import { ElSelect } from 'element-plus'
import { resetSessionMirrorForTests, useAiStore } from './d21-wire-store-fixture'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ChatMessage, ToolPart } from '@/types/ai'
import { mirrorStorageKey } from '@/utils/ai-identity'
import { flushFormDraft, loadFormDraft, saveFormDraft } from '@/utils/form-draft'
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
const taxUnitApi = vi.hoisted(() => ({ list: vi.fn() }))
vi.mock('@/api/export-filter', () => ({ exportFilterApi: { taxUnits: taxUnitApi.list } }))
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
  // 模块级镜像订阅随首个 store 独占；每个用例先复位，确保自己的 store 能 startMirror。
  resetSessionMirrorForTests()
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  // 调用次数断言（取消只发一次）不得被同文件前序用例的调用污染。
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true })
  api.history.mockResolvedValue({ messages: [] })
  taxUnitApi.list.mockReset()
  taxUnitApi.list.mockResolvedValue([{
    taxCalcCommunityCode: 'TU0001',
    taxCalcCommunityName: 'Synthetic Tax Unit 0001',
    taxCalcCommunityNameAlias: '示例计税单元0001',
    territoryCode: 'CN',
    enableFlag: 'Y',
    effectiveDate: '2026-01-01',
    disableDate: ''
  }, {
    taxCalcCommunityCode: 'TU0002',
    taxCalcCommunityName: 'Synthetic Tax Unit 0002',
    taxCalcCommunityNameAlias: '示例计税单元0002',
    territoryCode: 'HK',
    enableFlag: 'Y',
    effectiveDate: '2026-01-01',
    disableDate: ''
  }])
  installIdentityFixture()
})

enableAutoUnmount(afterEach)

const initialItems = [{
  defCode: 'MERP_HTAX_SS_040',
  conditions: { taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0001'] }
}]
const finalItems = [{
  defCode: 'MERP_HTAX_SS_040',
  conditions: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
}]

function args(items = initialItems): string {
  return JSON.stringify({
    taskId: '7',
    items,
    currentValues: items,
    schema: [{
      defCode: 'MERP_HTAX_SS_040',
      defName: '税制配置',
      level: 'TAX_UNIT',
      fields: [
        { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
        { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
      ]
    }],
    revision: '4',
    fingerprint: 'fp-pending'
  })
}

function message(status: ToolPart['status'] = 'pending'): ChatMessage {
  const part: ToolPart = {
    kind: 'tool',
    seg: 0,
    toolCallId: 'export-terminal',
    cardId: 'card:export-terminal',
    cardVersion: 1,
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

function expectSameForm(wrapper: VueWrapper, readonly: boolean, statusLabel: string): void {
  expect(wrapper.get('[data-testid="card-title-export-terminal"]').text()).toBe('确认条件并开始导出')
  expect(wrapper.get(`[data-testid="${readonly ? 'ro-badge' : 'card-status'}-export-terminal"]`).text()).toBe(statusLabel)
  const cardText = wrapper.get('[data-testid="card-title-export-terminal"]').element.closest('article')?.textContent ?? ''
  expect(cardText).not.toContain('待确认')
  expect(cardText).not.toContain('已批准')
  expect(cardText).not.toContain('已拒绝')
  expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
  expect(wrapper.findAll('[data-section-key="__common__"]')).toHaveLength(1)
  expect(wrapper.find('[data-section-key="MERP_HTAX_SS_040"]').exists()).toBe(true)
  expect(wrapper.text()).toContain('税制配置')
  expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
  expect(wrapper.findComponent(TaxUnitMultiSelect).props('disabled')).toBe(readonly)
  expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
  expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).disabled).toBe(readonly)
  expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(!readonly)
  expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(!readonly)
  expect(wrapper.find('[data-testid="ro-rows-export-terminal"]').exists()).toBe(false)
  expect(wrapper.find('fieldset[data-testid^="filter-group-"]').exists()).toBe(false)
}

describe('AI export filter terminal rendering', () => {
  it('待决筛选卡与快照重建不推进工作区步骤：保持 SELECT_DEFS', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({
      pageId: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7, taskStatus: 'ACTIVE'
    })
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    const wrapper = mount(AiPanel)

    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      cardId: 'card:export-terminal',
      cardVersion: 1,
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '1'
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(workspace.step).toBe('SELECT_DEFS')
    expect(workspace.buildContext().step).toBe('SELECT_DEFS')

    store.messages = []
    workspace.step = 'SELECT_DEFS'
    await flushPromises()

    workspace.enterPage({
      pageId: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 99, taskStatus: 'ACTIVE'
    })
    await flushPromises()
    expect(workspace.step).toBe('SELECT_DEFS')

    const failedSelection = message('failed')
    failedSelection.parts = [{
      kind: 'tool',
      seg: 0,
      toolCallId: 'select-failed',
      name: 'download_export_files',
      kind2: 'FRONTEND',
      status: 'failed',
      args: '{"taskId":7}',
      requiresAction: false
    }]
    store.messages = [failedSelection]
    workspace.enterPage({
      pageId: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7, taskStatus: 'ACTIVE'
    })
    await flushPromises()
    expect(workspace.step).toBe('SELECT_DEFS')
  })

  it('取消待决筛选卡不进入 EXPORT', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({
      pageId: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7, taskStatus: 'ACTIVE'
    })
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    mount(AiPanel)
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      cardId: 'card:export-terminal',
      cardVersion: 1,
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '1'
    })
    await flushPromises()
    const part = store.messages
        .flatMap((candidate) => candidate.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'export-terminal')
    expect(part?.status).toBe('pending')
    api.confirm.mockResolvedValue({})

    await store.confirm(false, '取消导出', 'export-terminal')
    await flushPromises()

    expect(workspace.step).toBe('SELECT_DEFS')
    const decided = store.messages
        .flatMap((candidate) => candidate.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'export-terminal')
    expect(decided?.decision).toBe('rejected')
  })

  it('keeps pending success rejected cancelled and history forms identical with final values', async () => {
    const current = message()
    const store = useAiStore()
    store.messages = [current]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.suspended = true
    const wrapper = mount(AiPanel)
    await wrapper.vm.$nextTick()

    wrapper.findComponent(TaxUnitMultiSelect).findComponent(ElSelect).vm.$emit('update:modelValue', ['TU0002'])
    await field(wrapper, 'def0_taxRegimeCode').setValue('R2')
    expectSameForm(wrapper, false, '待操作')

    const part = store.messages[0]!.parts[0] as ToolPart
    part.exportFilterDraft = finalItems
    part.submittedValues = { taskId: 7, items: finalItems }
    part.args = args(finalItems)
    part.requiresAction = false
    part.decision = 'approved'
    part.requiresAction = false
    part.status = 'pending'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已提交')

    part.status = 'succeeded'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已提交')

    part.status = 'failed'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '执行失败')

    part.status = 'cancelled'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已取消')

    // 导出筛选卡没有独立"提交审核"步骤：拒绝与取消同按一次撤销呈现为「已取消」。
    part.status = 'rejected'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已取消')

    part.status = 'succeeded'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已提交')

    part.status = 'rejected'
    part.decision = undefined
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已取消')

    part.status = 'cancelled'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已取消')

    store.messages = [message('rejected')]
    const historyPart = store.messages[0]!.parts[0] as ToolPart
    historyPart.args = args(finalItems)
    historyPart.requiresAction = false
    await flushPromises()
    // 导出筛选卡的拒绝/取消统一按一次撤销呈现为「已取消」（无独立"提交审核"步骤）。
    expectSameForm(wrapper, true, '已取消')

    historyPart.decision = 'rejected'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已取消')

    store.messages = [message('failed')]
    const restoredFailure = store.messages[0]!.parts[0] as ToolPart
    restoredFailure.args = args(finalItems)
    restoredFailure.requiresAction = false
    restoredFailure.decision = 'approved'
    await flushPromises()
    expectSameForm(wrapper, true, '执行失败')
  })

  it('只读筛选卡优先回放提交快照：历史 args 仍是旧值时也不丢已提交条', async () => {
    const store = useAiStore()
    const current = message('running')
    const part = current.parts[0] as ToolPart
    part.decision = 'approved'
    part.requiresAction = false
    part.submittedValues = {taskId: '7', items: finalItems, revision: '5', fingerprint: 'fp-5'}
    store.messages = [current]
    store.historyLoaded = true

    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
    expect(part.args).toBe(args())
  })

  it('只读筛选卡：权威 args 优先于残留的本地草稿', async () => {
    const store = useAiStore()
    const current = message('succeeded')
    const part = current.parts[0] as ToolPart
    part.decision = 'approved'
    part.requiresAction = false
    // 本地曾把筛选值编辑为 B：权威已决后只读卡必须展示权威 args A，而不是草稿 B。
    part.exportFilterDraft = finalItems
    store.messages = [current]
    store.historyLoaded = true

    const wrapper = mount(AiPanel)
    await flushPromises()

    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R1')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
  })

  it('shows post execution failure over the pre approved submission without mutating tool facts', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const check: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-check',
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'succeeded',
      args: '{"jobId":41}',
      result: '作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
      outcome: 'ok',
      requiresAction: false
    }
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-check',
      role: 'assistant',
      content: '',
      parts: [check],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    }]
    store.historyLoaded = true

    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('执行失败')
    expect(start.status).toBe('succeeded')
    expect(start.decision).toBe('approved')
    expect(start.submittedValues).toEqual({ taskId: 7, items: finalItems })
    expect(check.result).toBe('作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1')
  })

  it('编辑未提交筛选草稿后镜像包含该字段（刷新可恢复的写入口）', async () => {
    const session = 'sess-edit-filter-draft'
    const store = useAiStore()
    store.sessionId = session
    store.messages = [message()]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.suspended = true
    store.startMirror()
    const wrapper = mount(AiPanel)
    await flushPromises()

    await field(wrapper, 'def0_taxRegimeCode').setValue('DRAFT-REFRESH-6B')
    await new Promise((resolve) => setTimeout(resolve, 400))

    const raw = sessionStorage.getItem(mirrorStorageKey(session))
    expect(raw).not.toBeNull()
    const mirror = JSON.parse(raw as string) as { messages: ChatMessage[] }
    const mirrored = mirror.messages
        .flatMap((item) => item.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool'
            && candidate.toolCallId === 'export-terminal')
    expect(mirrored?.exportFilterDraft).toEqual([{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'DRAFT-REFRESH-6B', taxCalcCommunityCode: ['TU0001'] }
    }])
    expect(mirrored?.args).toBe(args())
  }, 20_000)
})

describe('筛选中提交态取值（K3 契约）', () => {
  it('提交在途：本端 approved + syncing=false 时只读卡显示 draft 混合条件', async () => {
    const store = useAiStore()
    const current = message('running')
    const part = current.parts[0] as ToolPart
    part.decision = 'approved'
    part.requiresAction = false
    part.exportFilterDraft = [{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
    }]
    store.messages = [current]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.gateSubmissions = {
      'export-terminal': { decision: 'approved', submittedAt: 1, syncing: false }
    }
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
  })

  it('无本端 submission：残留 draft 不得覆盖权威 currentValues', async () => {
    const store = useAiStore()
    const current = message('running')
    const part = current.parts[0] as ToolPart
    part.decision = 'approved'
    part.requiresAction = false
    part.exportFilterDraft = [{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
    }]
    store.messages = [current]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R1')
  })

  it('409 syncing：同步中不得用 draft', async () => {
    const store = useAiStore()
    const current = message('running')
    const part = current.parts[0] as ToolPart
    part.decision = 'approved'
    part.requiresAction = false
    part.exportFilterDraft = [{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
    }]
    store.messages = [current]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.gateSubmissions = {
      'export-terminal': { decision: 'approved', submittedAt: 1, syncing: true }
    }
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R1')
  })
})

describe('2026-12-09 · inline 筛选草稿提交收口', () => {
  it('真实输入写入信封，提交受理后清空并由权威值接管', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    api.confirm.mockResolvedValue({ accepted: true })
    const wrapper = mount(AiPanel)
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      cardId: 'card:export-terminal',
      cardVersion: 1,
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '1'
    })
    await flushPromises()

    await field(wrapper, 'def0_taxRegimeCode').setValue('R9')
    await flushPromises()
    flushFormDraft('export-terminal')

    const envelope = loadFormDraft('export-terminal')
    expect(envelope?.revision).toBe('4')
    expect(envelope?.fingerprint).toBe('fp-pending')
    expect(envelope?.values).toEqual([{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'R9', taxCalcCommunityCode: ['TU0001'] }
    }])

    wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(loadFormDraft('export-terminal')).toBeNull()
    const part = store.messages
      .flatMap((message) => message.parts)
      .find((item) => item.kind === 'tool' && item.toolCallId === 'export-terminal') as ToolPart
    expect(part.submittedValues?.items).toEqual([{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'R9', taxCalcCommunityCode: ['TU0001'] }
    }])
  })

  it('提交受理后清 toolCallId 草稿并由权威 args 接管', async () => {
    const store = useAiStore()
    store.messages = [message('pending')]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    saveFormDraft('export-terminal', {
      values: finalItems,
      revision: '4',
      fingerprint: 'fp-pending'
    })
    api.confirm.mockResolvedValue({ accepted: true })

    await store.confirm(true, undefined, 'export-terminal', {
      taskId: '7',
      items: finalItems,
      revision: '4',
      fingerprint: 'fp-pending'
    })

    const part = store.messages[0]?.parts[0] as ToolPart
    expect(part.submittedValues?.items).toEqual(finalItems)
    expect(loadFormDraft('export-terminal')).toBeNull()
  })
})

describe('R03 · 筛选卡取消只传决策', () => {
  it('取消筛选卡不携带导出筛选 input（拒绝只传决策）', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    api.confirm.mockResolvedValue({})
    const wrapper = mount(AiPanel)

    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      cardId: 'card:export-terminal',
      cardVersion: 1,
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '1'
    })
    await flushPromises()

    await wrapper.get('[data-testid="gf-cancel"]').trigger('click')
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    const payload = api.confirm.mock.calls[0]![0] as Record<string, unknown>
    expect(payload.decision).toBe('REJECT')
    expect(payload.input).toBeUndefined()
  })

  it('inline 筛选真无镜像：toolCallId 表单草稿连续两次挂载仍恢复', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    saveFormDraft('export-terminal', {
      values: finalItems,
      revision: '4',
      fingerprint: 'fp-pending'
    })
    expect(Object.keys(sessionStorage).some((key) => key.startsWith('ai-mirror:'))).toBe(false)

    const first = mount(AiPanel)
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      cardId: 'card:export-terminal',
      cardVersion: 1,
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '1'
    })
    await flushPromises()

    expect((field(first, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
    expect(first.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    first.unmount()

    for (const key of Object.keys(sessionStorage)) {
      if (key.startsWith('ai-mirror:')) {
        sessionStorage.removeItem(key)
      }
    }
    store.messages = []
    const second = mount(AiPanel)
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      cardId: 'card:export-terminal',
      cardVersion: 1,
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '2'
    })
    await flushPromises()

    expect((field(second, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
    expect(second.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
  })
})
