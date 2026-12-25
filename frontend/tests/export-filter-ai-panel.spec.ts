import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import { ElSelect } from 'element-plus'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ChatMessage, MessagePart, ToolPart } from '@/types/ai'
import { mirrorStorageKey } from '@/utils/ai-identity'
import { deriveCopyText } from '@/utils/parts'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
const taxUnitApi = vi.hoisted(() => ({ list: vi.fn() }))
const prepareTasksApi = vi.hoisted(() => ({ getTask: vi.fn(), getFiles: vi.fn() }))
const prepareDefinitionsApi = vi.hoisted(() => ({ listDefinitions: vi.fn() }))
vi.mock('@/api/tasks', () => ({ tasksApi: prepareTasksApi }))
vi.mock('@/api/definitions', () => ({ definitionsApi: prepareDefinitionsApi }))
const streamFlush = vi.hoisted(() => ({ handler: null as (() => void) | null }))
vi.mock('@/api/export-filter', () => ({ exportFilterApi: { taxUnits: taxUnitApi.list } }))
vi.mock('@/utils/markdown', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  renderMermaidSvg: () => Promise.resolve(null),
  setStreamFlushHandler: (handler: (() => void) | null) => {
    streamFlush.handler = handler
  }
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
  taxUnitApi.list.mockReset()
  prepareTasksApi.getTask.mockReset()
  prepareTasksApi.getFiles.mockReset()
  prepareDefinitionsApi.listDefinitions.mockReset()
  prepareTasksApi.getTask.mockResolvedValue({ id: 7, items: [{ defCode: 'CURRENCY' }] })
  prepareTasksApi.getFiles.mockResolvedValue([])
  prepareDefinitionsApi.listDefinitions.mockResolvedValue([{ code: 'CURRENCY', name: '币种' }])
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
  it('create_task EXPORT 省略/null/{} conditions 不渲染导出筛选卡并保留创建摘要', async () => {
    const cases = [
      '{"taskType":"EXPORT","title":"月报"}',
      '{"taskType":"EXPORT","title":"月报","conditions":null}',
      '{"taskType":"EXPORT","title":"月报","conditions":{}}'
    ]
    for (const args of cases) {
      const store = useAiStore()
      store.messages = [{
        id: 'm-create-no-filter',
        role: 'assistant',
        content: '',
        reasoning: '',
        toolRuns: [],
        pendingCall: null,
        streaming: false,
        done: false,
        parts: [{
          kind: 'tool',
          seg: 0,
          toolCallId: 'create-task-no-filter',
          name: 'create_task',
          kind2: 'CONFIRM',
          status: 'pending',
          args,
          requiresAction: true,
          preflight: {
            target: {type: 'EXPORT', title: '月报'},
            checks: [],
            impact: '将创建 EXPORT 任务「月报」',
            conditionSummary: '暂未确定',
            publishMode: null,
            reportHash: 'hash-create-no-filter'
          }
        } as unknown as ToolPart]
      }]
      store.historyLoaded = true
      const wrapper = mount(AiPanel)
      await flushPromises()

      expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(false)
      const rows = wrapper.get('[data-testid="gate-rows"]').text()
      expect(rows).toContain('配置项')
      expect(rows).toContain('筛选条件')
      expect(rows).not.toContain('任务名称')
      expect(rows).not.toContain('月报')
      wrapper.unmount()
    }
  })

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
    store.rebuildPendingCard({
      toolCallId: 'export-restored',
      entryStatus: 'PENDING',
      kind: 'CONFIRM',
      name: 'start_export',
      arguments: args(),
      req: true,
      batchIndex: 0
    } as never, 'run-export')
    await flushPromises()
    expect(store.pendingConfirms).toHaveLength(1)
    expect(workspace.step).toBe('SELECT_DEFS')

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

    part.status = 'rejected'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '提交未通过')

    part.status = 'succeeded'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已提交')

    part.status = 'rejected'
    part.decision = undefined
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '提交未通过')

    part.status = 'cancelled'
    await wrapper.vm.$nextTick()
    expectSameForm(wrapper, true, '已取消')

    store.messages = [message('rejected')]
    const historyPart = store.messages[0]!.parts[0] as ToolPart
    historyPart.args = args(finalItems)
    historyPart.requiresAction = false
    await flushPromises()
    expectSameForm(wrapper, true, '提交未通过')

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
      target: { jobId: '41', jobStatus: 'FAILED' },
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

  it('does not infer post execution failure from check_job_status display text alone', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const check: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-old-text-only',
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
      id: 'message-job-status-old-text-only',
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

    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
  })

  it('uses structured jobStatus even when display text conflicts', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const check: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-structured-status',
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'succeeded',
      args: '{"jobId":41}',
      result: '作业 #41 [EXPORT] 状态:RUNNING 进度:1/4 错误:0',
      target: { jobId: '41', jobStatus: 'FAILED' },
      outcome: 'ok',
      requiresAction: false
    }
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-structured-status',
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
  })

  it('does not treat non-failed or unknown structured jobStatus as failure', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const statuses: Array<string | undefined> = [
      'PENDING', 'RUNNING', 'COMPLETED', 'CANCELLED', 'UNKNOWN', undefined
    ]
    const checks: ToolPart[] = statuses.map((jobStatus, index) => ({
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-non-failed-' + index,
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'succeeded',
      args: '{"jobId":41}',
      result: '作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
      target: jobStatus === undefined ? { jobId: '41' } : { jobId: '41', jobStatus },
      outcome: 'ok',
      requiresAction: false
    }))
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-non-failed',
      role: 'assistant',
      content: '',
      parts: checks,
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    }]
    store.historyLoaded = true

    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
  })

  it('matches failed export job by target jobId before conflicting args jobId', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const check: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-target-priority',
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'succeeded',
      args: '{"jobId":99}',
      result: '作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
      target: { jobId: '41', jobStatus: 'FAILED' },
      outcome: 'ok',
      requiresAction: false
    }
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-target-priority',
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
  })

  it('falls back to structured args jobId when target jobId is blank', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const check: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-args-fallback',
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'succeeded',
      args: '{"jobId":41}',
      result: '作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
      target: { jobId: '', jobStatus: 'FAILED' },
      outcome: 'ok',
      requiresAction: false
    }
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-args-fallback',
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
  })

  it('matches 19 digit jobId and rejects non-canonical jobId text', async () => {
    const longJobId = '1234567890123456789'
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: longJobId }
    const validCheck: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-long',
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'succeeded',
      args: '{"jobId":41}',
      result: '作业 #1234567890123456789 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
      target: { jobId: longJobId, jobStatus: 'FAILED' },
      outcome: 'ok',
      requiresAction: false
    }
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-long',
      role: 'assistant',
      content: '',
      parts: [validCheck],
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
    wrapper.unmount()

    const invalidCases: Array<{ name: string; jobId: unknown }> = [
      { name: 'whitespace', jobId: ' 41 ' },
      { name: 'decimal', jobId: 41.5 },
      { name: 'negative', jobId: -41 },
      { name: 'leading-zero', jobId: '0041' },
      { name: 'unsafe-number', jobId: 9007199254740992 }
    ]
    for (const { name, jobId } of invalidCases) {
      const invalid = message('succeeded')
      const invalidStart = invalid.parts[0] as ToolPart
      invalidStart.args = args(finalItems)
      invalidStart.decision = 'approved'
      invalidStart.submittedValues = { taskId: 7, items: finalItems }
      invalidStart.target = { taskId: '47', jobId }
      const invalidCheck: ToolPart = {
        kind: 'tool',
        seg: 0,
        toolCallId: `job-status-${name}`,
        name: 'check_job_status',
        kind2: 'BACKEND',
        status: 'succeeded',
        args: JSON.stringify({ jobId }),
        result: '作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
        target: { jobId, jobStatus: 'FAILED' },
        outcome: 'ok',
        requiresAction: false
      }
      store.messages = [invalid, {
        id: `message-job-status-${name}`,
        role: 'assistant',
        content: '',
        parts: [invalidCheck],
        reasoning: '',
        toolRuns: [],
        pendingCall: null,
        streaming: false,
        done: true
      }]
      const invalidWrapper = mount(AiPanel)
      await flushPromises()
      expect(invalidWrapper.get('[data-testid="ro-badge-export-terminal"]').text(), name).toBe('已提交')
      invalidWrapper.unmount()
    }
  })

  it('does not treat non-ok check_job_status as post execution failure', async () => {
    const current = message('succeeded')
    const start = current.parts[0] as ToolPart
    start.args = args(finalItems)
    start.decision = 'approved'
    start.submittedValues = { taskId: 7, items: finalItems }
    start.target = { taskId: '47', jobId: '41' }
    const check: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'job-status-non-ok',
      name: 'check_job_status',
      kind2: 'BACKEND',
      status: 'failed',
      args: '{"jobId":41}',
      result: '作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:1',
      target: { jobId: '41', jobStatus: 'FAILED' },
      outcome: 'failed',
      requiresAction: false
    }
    const store = useAiStore()
    store.messages = [current, {
      id: 'message-job-status-non-ok',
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

    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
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

describe('start_export suspended 首帧闪卡修复', () => {
  it('仅 suspended 首帧直接渲染 ExportFilterLaunchDialog，不出现 hitl-gate/gate-actions/拒绝批准；confirm_request 后不覆盖', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    const wrapper = mount(AiPanel)

    store.handleFrame({
      type: 'suspended',
      runId: 'run-export',
      seq: '1',
      toolCalls: [{
        toolCallId: 'export-suspended',
        name: 'start_export',
        type: 'function',
        kind: 'CONFIRM',
        arguments: args(),
        status: 'PENDING',
        executed: false
      }]
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    const title = wrapper.get('[data-testid="card-title-export-suspended"]')
    expect(title.text()).toBe('确认条件并开始导出')
    const cardText = title.element.closest('article')?.textContent ?? ''
    expect(cardText).not.toContain('拒绝')
    expect(cardText).not.toContain('批准')
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    const before = store.messages
      .flatMap((item) => item.parts)
      .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'export-suspended')
    expect(before?.args).toBe(args())

    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-suspended',
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '2'
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    const after = store.messages
      .flatMap((item) => item.parts)
      .filter((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'export-suspended')
    expect(after).toHaveLength(1)
    expect(after[0]?.seg).toBe(before?.seg)
    expect(after[0]?.args).toBe(args())
    expect(store.messages.flatMap((item) => item.parts).filter((part) => part.kind === 'tool')).toHaveLength(1)
  })

  it('无 schema 的旧 start_export 参数保持既有通用确认卡', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    const wrapper = mount(AiPanel)

    store.handleFrame({
      type: 'suspended',
      runId: 'run-export',
      seq: '1',
      toolCalls: [{
        toolCallId: 'export-legacy',
        name: 'start_export',
        type: 'function',
        kind: 'CONFIRM',
        arguments: '{"taskId":"7"}',
        status: 'PENDING',
        executed: false
      }]
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(false)
    const part = store.messages
      .flatMap((item) => item.parts)
      .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'export-legacy')
    expect(part?.args).toBe('{"taskId":"7"}')
  })
})

describe('筛选中提交态取值（K3 契约）', () => {
  it('提交在途：本端 approved + syncing=false 时保持原组件并显示 draft 混合条件', async () => {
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

  it('提交中无权威快照：保留原组件与草稿；快照到达后以快照为准', async () => {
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
    const reactivePart = store.messages[0]!.parts[0] as ToolPart

    expect(part.submittedValues).toBeUndefined()
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-badge-export-terminal"]').exists()).toBe(false)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')

    reactivePart.submittedValues = {taskId: '7', items: initialItems, revision: '4', fingerprint: 'fp-pending'}
    await wrapper.vm.$nextTick()
    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R1')
  })

  it('409 syncing：提交中保持原组件并禁用，不写 submittedValues；快照到达后才只读', async () => {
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
    const reactivePart = store.messages[0]!.parts[0] as ToolPart

    expect(part.submittedValues).toBeUndefined()
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')

    reactivePart.submittedValues = {taskId: '7', items: initialItems, revision: '4', fingerprint: 'fp-pending'}
    await wrapper.vm.$nextTick()
    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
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
    expect(payload.approved).toBe(false)
    expect(payload.input).toBeUndefined()
  })
})

function task4Deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return {promise, resolve, reject}
}

const T4_FACT = '导出作业 #20001 已启动（任务 #7）'

function t4Text(seg: number, text: string): MessagePart {
  return {kind: 'text', seg, text, streaming: false}
}

function t4StartExportPart(overrides: Partial<ToolPart> = {}): ToolPart {
  return {
    kind: 'tool',
    seg: 1,
    toolCallId: 'export-summary',
    name: 'start_export',
    kind2: 'CONFIRM',
    status: 'succeeded',
    args: args(finalItems),
    result: T4_FACT,
    outcome: 'ok',
    decision: 'approved',
    submittedValues: {taskId: '7', items: finalItems, revision: '4', fingerprint: 'fp-pending'},
    requiresAction: false,
    ...overrides
  }
}

function t4Message(parts: MessagePart[], id = 'a-task4'): ChatMessage {
  return {
    id,
    role: 'assistant',
    content: '',
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

function t4FindPart(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | undefined {
  return store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
}

describe('Task 4 · 提交三态、总结去重与复制', () => {
  it('点击提交后保持原组件并防重，POST 受理后才写快照并切只读', async () => {
    const store = useAiStore()
    store.messages = [message('pending')]
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.suspended = true
    api.confirm.mockReset()
    const pending = task4Deferred<Record<string, unknown>>()
    api.confirm.mockImplementation(() => pending.promise)
    const wrapper = mount(AiPanel)
    await flushPromises()

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    const submittingPart = t4FindPart(store, 'export-terminal')
    expect(submittingPart?.submittedValues).toBeUndefined()
    expect(submittingPart?.status).toBe('pending')
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-badge-export-terminal"]').exists()).toBe(false)
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledTimes(1)

    pending.resolve({})
    await flushPromises()

    const acceptedPart = t4FindPart(store, 'export-terminal')
    expect(acceptedPart?.submittedValues).toMatchObject({
      taskId: '7',
      items: initialItems,
      revision: '4',
      fingerprint: 'fp-pending'
    })
    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
  })

  it('提前批准帧无快照保持原组件；runs/current 确认参数恢复快照后只读', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-export'
    store.suspended = true
    const wrapper = mount(AiPanel)
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-terminal',
      name: 'start_export',
      args: args(),
      runId: 'run-export',
      seq: '1'
    })
    await flushPromises()

    store.handleFrame({
      type: 'confirm_decision',
      toolCallId: 'export-terminal',
      name: 'start_export',
      decision: 'approve',
      status: 'APPROVED',
      runId: 'run-export',
      seq: '2'
    })
    await flushPromises()

    const submitting = t4FindPart(store, 'export-terminal')
    expect(submitting).toMatchObject({status: 'running', decision: 'approved', requiresAction: false})
    expect(submitting?.submittedValues).toBeUndefined()
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-badge-export-terminal"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()

    store.applyGateReceipt('export-terminal', {
      decision: 'approved',
      status: 'running',
      args: args(finalItems)
    }, undefined)
    await flushPromises()

    const accepted = t4FindPart(store, 'export-terminal')
    expect(accepted?.submittedValues).toMatchObject({taskId: '7', items: finalItems})
    expect(wrapper.get('[data-testid="ro-badge-export-terminal"]').text()).toBe('已提交')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
  })

  it('工具前有文、工具后空白：卡面无 finalFact 自由文本，结构化字段与 part.result 保留；复制保留前文并追加一次', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    store.messages = [t4Message([t4Text(0, '工具前正文'), t4StartExportPart(), t4Text(2, '   ')])]
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.text()).toContain('工具前正文')
    expect(wrapper.findAll('[data-testid="export-filter-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(T4_FACT)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
    expect(t4FindPart(store, 'export-summary')?.result).toBe(T4_FACT)

    await wrapper.get('[data-testid="copy-msg-a-task4"]').trigger('click')
    await flushPromises()
    const copied = String(writeText.mock.calls[0]?.[0] ?? '')
    const base = deriveCopyText(store.messages[0] as ChatMessage)
    expect(copied.startsWith(base)).toBe(true)
    expect(copied).toBe(`${base}\n\n${T4_FACT}`)
    expect(copied.split(T4_FACT)).toHaveLength(2)
  })

  it('工具后 AI 正文非空：卡面无 finalFact，复制保留前文与后文并跳过 args 模板摘要', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    store.messages = [t4Message([t4Text(0, '工具前正文'), t4StartExportPart(), t4Text(2, 'AI 后续总结')])]
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.find('[data-testid="export-filter-final-fact"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('AI 后续总结')
    expect(wrapper.text()).not.toContain(T4_FACT)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect(t4FindPart(store, 'export-summary')?.result).toBe(T4_FACT)

    await wrapper.get('[data-testid="copy-msg-a-task4"]').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith('工具前正文\n\nAI 后续总结')
    expect(writeText.mock.calls[0]?.[0]).not.toContain('启动导出作业（任务 #7）')
  })

  it('工具前后均空白：仅保留 result 数据；卡面无 finalFact；finalFact 为空不伪造也不追加工具摘要', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    store.messages = [t4Message([t4StartExportPart()])]
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()
    expect(wrapper.findAll('[data-testid="export-filter-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(T4_FACT)
    expect(t4FindPart(store, 'export-summary')?.result).toBe(T4_FACT)
    await wrapper.get('[data-testid="copy-msg-a-task4"]').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith(T4_FACT)

    writeText.mockClear()
    store.messages = [t4Message([t4StartExportPart({result: '   '})])]
    await flushPromises()
    expect(wrapper.find('[data-testid="export-filter-final-fact"]').exists()).toBe(false)
    await wrapper.get('[data-testid="copy-msg-a-task4"]').trigger('click')
    await flushPromises()
    expect(writeText).not.toHaveBeenCalled()
  })

  it('非 OK 启动工具不使用 finalFact 兜底', async () => {
    const store = useAiStore()
    const failed = t4StartExportPart({
      status: 'failed',
      outcome: 'failed',
      result: '失败结果不应作为最终事实展示',
      reason: '启动失败'
    })
    store.messages = [t4Message([failed])]
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.find('[data-testid="export-filter-final-fact"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('失败结果不应作为最终事实展示')
    expect(t4FindPart(store, 'export-summary')?.result).toBe('失败结果不应作为最终事实展示')
  })

  it('流式切换：tool_result 后卡面始终不显示 finalFact，非空白 delta 后正文正常显示', async () => {
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-stream'
    store.suspended = true
    const wrapper = mount(AiPanel)

    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'export-stream',
      name: 'start_export',
      args: args(finalItems),
      runId: 'run-stream',
      seq: '1'
    })
    store.handleFrame({
      type: 'confirm_decision',
      toolCallId: 'export-stream',
      name: 'start_export',
      decision: 'approve',
      status: 'APPROVED',
      runId: 'run-stream',
      seq: '2'
    })
    store.handleFrame({
      type: 'tool_result',
      toolCallId: 'export-stream',
      name: 'start_export',
      kind: 'CONFIRM',
      executed: true,
      status: 'EXECUTED',
      outcome: 'ok',
      result: T4_FACT,
      target: {taskId: '7', jobId: '20001', status: 'RUNNING'},
      runId: 'run-stream',
      seq: '3'
    } as never)
    await flushPromises()
    expect(wrapper.findAll('[data-testid="export-filter-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(T4_FACT)
    expect(t4FindPart(store, 'export-stream')?.result).toBe(T4_FACT)

    store.handleFrame({type: 'delta', runId: 'run-stream', seq: '4', text: '   '})
    await flushPromises()
    expect(wrapper.findAll('[data-testid="export-filter-final-fact"]')).toHaveLength(0)

    store.handleFrame({type: 'delta', runId: 'run-stream', seq: '5', text: '导出作业已启动。'})
    // 与真实流式 75ms 落地一致：越过防抖窗口后触发流式 flush 回调。
    await new Promise((resolve) => setTimeout(resolve, 100))
    streamFlush.handler?.()
    await wrapper.vm.$nextTick()
    await flushPromises()
    await wrapper.vm.$nextTick()
    const streamedTexts = store.messages.flatMap((item) => item.parts)
      .filter((item): item is Extract<MessagePart, {kind: 'text'}> => item.kind === 'text')
      .map((item) => item.text)
    expect(streamedTexts.join('')).toContain('导出作业已启动。')
    expect(wrapper.find('[data-testid="export-filter-final-fact"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('导出作业已启动。')
    expect(wrapper.text()).not.toContain(T4_FACT)
  })

  it('history 同 run 合并后卡面无 finalFact；结构化字段与 result 保留，复制跳过后续正文', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    const built = store.buildHistoryMessages([
      {
        type: 'ASSISTANT',
        text: '工具前正文',
        runId: 'run-history',
        toolCalls: [{id: 'hist-export', type: 'function', name: 'start_export', arguments: args(finalItems)}],
        toolCallStates: {
          'hist-export': {
            status: 'EXECUTED',
            outcome: 'ok',
            kind: 'CONFIRM',
            decision: 'approved',
            submittedValues: JSON.stringify({taskId: '7', items: finalItems, revision: '4', fingerprint: 'fp-pending'})
          }
        },
        segments: [
          {kind: 'text', text: '工具前正文', seq: '1'},
          {kind: 'tool', toolCallId: 'hist-export', seq: '2'}
        ]
      },
      {
        type: 'TOOL',
        text: '',
        toolResponses: [{id: 'hist-export', name: 'start_export', responseData: T4_FACT}]
      },
      {
        type: 'ASSISTANT',
        text: 'AI 后续总结',
        runId: 'run-history',
        segments: [{kind: 'text', text: 'AI 后续总结', seq: '4'}]
      }
    ])
    expect(built).toHaveLength(1)
    store.messages = built
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.find('[data-testid="export-filter-final-fact"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('AI 后续总结')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
    expect(t4FindPart(store, 'hist-export')?.result).toBe(T4_FACT)
    await wrapper.get('[data-testid="copy-msg-assistant-run-history"]').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith('工具前正文\n\nAI 后续总结')
    expect(writeText.mock.calls[0]?.[0]).not.toContain(T4_FACT)
  })

  it('history 无后续 AI 正文：卡面无 finalFact；结构化字段与 result 保留，复制保留 fact 一次', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    const built = store.buildHistoryMessages([
      {
        type: 'ASSISTANT',
        text: '工具前正文',
        runId: 'run-history-only',
        toolCalls: [{id: 'hist-export-only', type: 'function', name: 'start_export', arguments: args(finalItems)}],
        toolCallStates: {
          'hist-export-only': {
            status: 'EXECUTED',
            outcome: 'ok',
            kind: 'CONFIRM',
            decision: 'approved',
            submittedValues: JSON.stringify({taskId: '7', items: finalItems, revision: '4', fingerprint: 'fp-pending'})
          }
        },
        segments: [
          {kind: 'text', text: '工具前正文', seq: '1'},
          {kind: 'tool', toolCallId: 'hist-export-only', seq: '2'}
        ]
      },
      {
        type: 'TOOL',
        text: '',
        toolResponses: [{id: 'hist-export-only', name: 'start_export', responseData: T4_FACT}]
      }
    ])
    expect(built).toHaveLength(1)
    store.messages = built
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findAll('[data-testid="export-filter-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(T4_FACT)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect((field(wrapper, 'def0_taxRegimeCode').element as HTMLInputElement).value).toBe('R2')
    expect(t4FindPart(store, 'hist-export-only')?.result).toBe(T4_FACT)
    await wrapper.get(`[data-testid="copy-msg-${built[0]!.id}"]`).trigger('click')
    await flushPromises()
    const copied = String(writeText.mock.calls[0]?.[0] ?? '')
    const base = deriveCopyText(built[0] as ChatMessage)
    expect(copied).toBe(`${base}\n\n${T4_FACT}`)
    expect(copied.split(T4_FACT)).toHaveLength(2)
  })
})

const PRECHECK_FACT = '预检作业 #88 已启动（任务 #7）'
const PRECHECK_SUBMISSION = {
  mode: 'EXCEL' as const,
  defCodes: ['CURRENCY'],
  files: [{
    uploadFileId: 'upload-1',
    fileName: 'CURRENCY.xlsx',
    size: 12,
    type: 'UPLOAD',
    coveredDefCodes: ['CURRENCY']
  }],
  serverFiles: [{
    defCode: 'CURRENCY',
    fileName: 'CURRENCY.xlsx',
    fileType: 'UPLOAD',
    storageKey: 'storage-1'
  }]
}
const PRECHECK_ARGS = JSON.stringify({ taskId: '7', defCodes: ['CURRENCY'] })

function t5PrecheckPart(overrides: Partial<ToolPart> = {}): ToolPart {
  return {
    kind: 'tool',
    seg: 1,
    toolCallId: 'precheck-summary',
    name: 'start_precheck',
    kind2: 'CONFIRM',
    status: 'succeeded',
    outcome: 'ok',
    decision: 'approved',
    args: PRECHECK_ARGS,
    result: PRECHECK_FACT,
    submittedValues: PRECHECK_SUBMISSION,
    requiresAction: false,
    ...overrides
  } as ToolPart
}

describe('Task 1 · start_precheck 专用宿主与复制对照', () => {
  it('待决宿主：ImportPrepareCard 显示，未被未登记通用卡过滤；结构化参数保留', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    const store = useAiStore()
    store.messages = [t4Message([{
      kind: 'tool',
      seg: 0,
      toolCallId: 'precheck-pending',
      name: 'start_precheck',
      kind2: 'CONFIRM',
      status: 'pending',
      args: PRECHECK_ARGS,
      requiresAction: true
    } as ToolPart], 'a-precheck-pending')]
    store.historyLoaded = true

    const wrapper = mount(AiPanel)
    await flushPromises()
    await flushPromises()

    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="card-title-precheck-pending"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('其他操作')
    expect((wrapper.get('[data-testid="import-prepare-mode-EXCEL"]').element as HTMLInputElement).checked).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-file"]').exists()).toBe(true)
    expect(prepareTasksApi.getTask).toHaveBeenCalledWith('7')
    expect(prepareTasksApi.getFiles).toHaveBeenCalledWith('7')
    const part = t4FindPart(store, 'precheck-pending')
    expect(part).toMatchObject({ name: 'start_precheck', status: 'pending', args: PRECHECK_ARGS, requiresAction: true })
  })

  it('成功只读无后续 AI 正文：卡面无 finalFact，结构化字段与 result 保留，复制仍追加 finalFact 一次', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    store.messages = [t4Message([t4Text(0, '工具前正文'), t5PrecheckPart()], 'a-precheck-copy')]
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-precheck-summary"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('其他操作')
    expect(wrapper.findAll('[data-testid="import-prepare-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(PRECHECK_FACT)
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('CURRENCY')
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('CURRENCY.xlsx')
    expect(t4FindPart(store, 'precheck-summary')?.result).toBe(PRECHECK_FACT)

    await wrapper.get('[data-testid="copy-msg-a-precheck-copy"]').trigger('click')
    await flushPromises()
    const copied = String(writeText.mock.calls[0]?.[0] ?? '')
    const base = deriveCopyText(store.messages[0] as ChatMessage)
    expect(copied).toBe(`${base}\n\n${PRECHECK_FACT}`)
    expect(copied.split(PRECHECK_FACT)).toHaveLength(2)
  })

  it('成功只读有后续 AI 正文：卡面无 finalFact，复制保留前后文并跳过 finalFact', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    store.messages = [t4Message([t4Text(0, '工具前正文'), t5PrecheckPart(), t4Text(2, 'AI 后续总结')], 'a-precheck-after')]
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.findAll('[data-testid="import-prepare-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).toContain('AI 后续总结')
    expect(wrapper.text()).not.toContain(PRECHECK_FACT)
    expect(t4FindPart(store, 'precheck-summary')?.result).toBe(PRECHECK_FACT)
    await wrapper.get('[data-testid="copy-msg-a-precheck-after"]').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith('工具前正文\n\nAI 后续总结')
    expect(writeText.mock.calls[0]?.[0]).not.toContain(PRECHECK_FACT)
    expect(writeText.mock.calls[0]?.[0]).not.toContain('其他操作')
  })

  it('历史恢复：卡面无 finalFact，只读卡结构化字段与 result 保留，复制按原规则追加 finalFact 一次', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true})
    const store = useAiStore()
    const built = store.buildHistoryMessages([
      {
        type: 'ASSISTANT',
        text: '工具前正文',
        runId: 'precheck-history',
        toolCalls: [{id: 'hist-precheck', type: 'function', name: 'start_precheck', arguments: PRECHECK_ARGS}],
        toolCallStates: {
          'hist-precheck': {
            status: 'EXECUTED',
            outcome: 'ok',
            kind: 'CONFIRM',
            decision: 'approved',
            submittedValues: JSON.stringify(PRECHECK_SUBMISSION)
          }
        },
        segments: [
          {kind: 'text', text: '工具前正文', seq: '1'},
          {kind: 'tool', toolCallId: 'hist-precheck', seq: '2'}
        ]
      },
      {
        type: 'TOOL',
        text: '',
        toolResponses: [{id: 'hist-precheck', name: 'start_precheck', responseData: PRECHECK_FACT}]
      }
    ] as never)
    expect(built).toHaveLength(1)
    store.messages = built
    store.historyLoaded = true
    const wrapper = mount(AiPanel)
    await flushPromises()

    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('其他操作')
    expect(wrapper.findAll('[data-testid="import-prepare-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(PRECHECK_FACT)
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('CURRENCY')
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('CURRENCY.xlsx')
    expect(t4FindPart(store, 'hist-precheck')?.result).toBe(PRECHECK_FACT)
    await wrapper.get(`[data-testid="copy-msg-${built[0]!.id}"]`).trigger('click')
    await flushPromises()
    const copied = String(writeText.mock.calls[0]?.[0] ?? '')
    const base = deriveCopyText(built[0] as ChatMessage)
    expect(copied).toBe(`${base}\n\n${PRECHECK_FACT}`)
    expect(copied.split(PRECHECK_FACT)).toHaveLength(2)
  })
})
