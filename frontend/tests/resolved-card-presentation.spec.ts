import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import DefSelector from '@/components/wizard/DefSelector.vue'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import { applyLocale } from '@/locales'
import { cardStatusOf, isAcceptedInteractiveUnknown } from '@/utils/blocks'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ChatMessage, MessagePart, ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'
import type { ToolPreflight } from '@/types/sse'

const api = vi.hoisted(() => ({
  health: vi.fn(), history: vi.fn(), runsCurrent: vi.fn(), getContext: vi.fn(),
  reattachRun: vi.fn(), frontendToolResult: vi.fn(), chat: vi.fn(), confirm: vi.fn(),
  cancel: vi.fn(), deleteHistory: vi.fn()
}))
vi.mock('@/api/ai', () => ({ aiApi: api }))

const taxUnitApi = vi.hoisted(() => ({ list: vi.fn() }))
const prepareTasksApi = vi.hoisted(() => ({ getTask: vi.fn(), getFiles: vi.fn() }))
const prepareDefinitionsApi = vi.hoisted(() => ({ listDefinitions: vi.fn() }))
vi.mock('@/api/tasks', () => ({ tasksApi: prepareTasksApi }))
vi.mock('@/api/definitions', () => ({ definitionsApi: prepareDefinitionsApi }))
vi.mock('@/api/export-filter', () => ({ exportFilterApi: { taxUnits: taxUnitApi.list } }))
vi.mock('@/utils/markdown', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  renderMermaidSvg: () => Promise.resolve(null),
  setStreamFlushHandler: () => undefined
}))

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

const GF_FORM: FormSpec = {
  purpose: 'SELECT_DEFINITIONS',
  title: '选择配置项',
  fields: [{
    key: 'defCodes', label: '配置项', type: 'multi_select', required: true,
    options: [{value: 'A', label: '甲'}, {value: 'B', label: '乙'}],
    defaultValue: []
  }]
}

const GF_ARGS = JSON.stringify({form: GF_FORM})
const GF_SUBMITTED = {defCodes: ['A']}

const EXPORT_ITEMS = [{defCode: 'MERP_HTAX_SS_040', conditions: {taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002']}}]
const EXPORT_INITIAL = [{defCode: 'MERP_HTAX_SS_040', conditions: {taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0001']}}]
const EXPORT_ARGS = JSON.stringify({
  taskId: '7', items: EXPORT_INITIAL, currentValues: EXPORT_INITIAL,
  schema: [{
    defCode: 'MERP_HTAX_SS_040', defName: '税制配置', level: 'TAX_UNIT',
    fields: [
      {key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false},
      {key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false}
    ]
  }],
  revision: '4', fingerprint: 'fp-pending'
})
const EXPORT_PREFLIGHT = {target: {taskId: '7'}, impact: '导出影响说明'} as unknown as ToolPreflight
const EXPORT_SUBMITTED = {taskId: '7', items: EXPORT_ITEMS, revision: '4', fingerprint: 'fp-pending'}

const IMPORT_SUBMISSION = {
  mode: 'EXCEL', defCodes: ['CURRENCY'],
  files: [{uploadFileId: 'upload-1', fileName: 'CURRENCY.xlsx', size: 12, type: 'UPLOAD', coveredDefCodes: ['CURRENCY']}],
  serverFiles: [{defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-1'}]
}
const IMPORT_ARGS = JSON.stringify({taskId: '7', defCodes: ['CURRENCY']})
const IMPORT_PREFLIGHT = {
  target: {taskId: '7'}, impact: '导入影响说明',
  submission: IMPORT_SUBMISSION
} as unknown as ToolPreflight

const REVIEW_OPTIONS = [{value: '102', label: '复核人02'}, {value: '103', label: '复核人03'}]
const REVIEW_PREFLIGHT = {
  target: {review: {taskId: '3', precheckJobId: '41', options: REVIEW_OPTIONS}},
  impact: '复核影响说明'
} as unknown as ToolPreflight
const REVIEW_PREFLIGHT_ACCEPTED = {...(REVIEW_PREFLIGHT as unknown as Record<string, unknown>), submission: {reviewerId: '102'}} as unknown as ToolPreflight

function basePart(overrides: Partial<ToolPart>): ToolPart {
  return {
    kind: 'tool', seg: 0, toolCallId: 'call-1', name: 'create_task', kind2: 'CONFIRM',
    status: 'succeeded', decision: 'approved', args: JSON.stringify({title: '导出任务', type: 'EXPORT'}),
    requiresAction: false, ...overrides
  } as ToolPart
}

function message(parts: MessagePart[]): ChatMessage {
  return {
    id: 'a-1', role: 'assistant', content: '', parts, reasoning: '', toolRuns: [],
    pendingCall: null, streaming: false, done: true
  } as unknown as ChatMessage
}

async function mountParts(parts: MessagePart[]): Promise<VueWrapper> {
  const store = useAiStore()
  store.messages = [message(parts)]
  store.historyLoaded = true
  const wrapper = mount(AiPanel, {global: {plugins: [ElementPlus]}})
  await flushPromises()
  return wrapper
}

function badgeText(wrapper: VueWrapper, id: string): string {
  return wrapper.get(`[data-testid="ro-badge-${id}"]`).text()
}

function expectNoResolvedActions(wrapper: VueWrapper): void {
  for (const selector of [
    'gate-actions', 'gf-submit', 'gf-cancel', 'start-review-actions', 'start-review-submit',
    'start-review-cancel', 'import-prepare-submit', 'import-prepare-cancel',
    'export-filter-submit', 'export-filter-cancel'
  ]) {
    expect(wrapper.find(`[data-testid="${selector}"]`).exists(), selector).toBe(false)
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  applyLocale('zh-CN')
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  for (const fn of [...Object.values(taxUnitApi), ...Object.values(prepareTasksApi), ...Object.values(prepareDefinitionsApi)]) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({available: true, code: 'OK', model: 'm', baseUrl: 'b', sessionTtl: '1h'})
  api.history.mockResolvedValue({sessionId: 's', count: 0, messages: []})
  api.runsCurrent.mockResolvedValue({found: false, runId: null, awaitingExternal: false, pendingEntries: []})
  api.getContext.mockResolvedValue({source: 'none'})
  taxUnitApi.list.mockResolvedValue([
    {taxCalcCommunityCode: 'TU0001', taxCalcCommunityName: 'Synthetic Tax Unit 0001', territoryCode: 'CN'},
    {taxCalcCommunityCode: 'TU0002', taxCalcCommunityName: 'Synthetic Tax Unit 0002', territoryCode: 'HK'}
  ])
  prepareTasksApi.getTask.mockResolvedValue({id: 7, items: [{defCode: 'CURRENCY'}]})
  prepareTasksApi.getFiles.mockResolvedValue([])
  prepareDefinitionsApi.listDefinitions.mockResolvedValue([{code: 'A', name: '甲'}, {code: 'B', name: '乙'}])
  installIdentityFixture()
  useWorkspaceStore().enterPage({pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7})
})

enableAutoUnmount(afterEach)
afterEach(() => {
  useAiStore().adoptFreshSession()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('已决卡统一隐藏提示并保留结构与状态', () => {
  it.each([
    ['succeeded', 'approved'], ['rejected', 'rejected'], ['cancelled', 'cancel'],
    ['failed', 'approved'], ['blocked', 'approved'], ['expired', undefined]
  ] as const)('create_task resolved %s/%s 无原因/影响/错误提示且保留字段和状态', async (status, decision) => {
    const id = `ct-${status}`
    const wrapper = await mountParts([basePart({
      toolCallId: id, status, decision, reason: '内部失败原因', result: '{"error":"raw"}',
      preflight: {target: {type: 'EXPORT', title: '导出任务'}, impact: '创建任务影响说明'} as unknown as ToolPreflight
    })])
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="tool-error"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="tool-name-missing-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="start-precheck-degraded-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-rows-${id}"]`).text()).toContain('导出配置')
    expectNoResolvedActions(wrapper)
    wrapper.unmount()
  })

  it('GF 已受理失败保留快照并隐藏 gf-readonly-reason/错误/操作', async () => {
    const id = 'gf-failed'
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'generative_form', kind2: 'FRONTEND', status: 'failed', decision: 'approved',
      args: GF_ARGS, submittedValues: GF_SUBMITTED, reason: '执行失败原因', requiresAction: false
    })])
    expect(badgeText(wrapper, id)).toContain('执行失败')
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-readonly-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-error"]').exists()).toBe(false)
    expectNoResolvedActions(wrapper)
    expect(wrapper.find(`[data-testid="ro-form-${id}"]`).exists()).toBe(true)
    expect(wrapper.findComponent(DefSelector).props('modelValue')).toEqual(['A'])
    wrapper.unmount()
  })

  it('GF 取消/停止不展示未提交选择草稿，恢复初始空选且无提示', async () => {
    const id = 'gf-cancelled'
    const store = useAiStore()
    store.unsubmittedFormValues[id] = {defCodes: ['A']}
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled', decision: 'cancel',
      args: GF_ARGS, reason: '取消回灌未送达', requiresAction: false
    })])
    expect(wrapper.find(`[data-testid="gf-readonly-reason"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expectNoResolvedActions(wrapper)
    expect(wrapper.findComponent(DefSelector).props('modelValue')).toEqual([])
    wrapper.unmount()
  })

  it.each([
    ['succeeded', 'approved'], ['failed', 'approved'], ['rejected', 'rejected'], ['cancelled', 'cancel']
  ] as const)('start_export 已决 %s/%s 隐藏提示并保留筛选结构和提交值', async (status, decision) => {
    const id = `ex-${status}`
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_export', kind2: 'CONFIRM', status, decision, args: EXPORT_ARGS,
      preflight: EXPORT_PREFLIGHT, reason: '导出失败原因',
      submittedValues: status === 'failed' || status === 'succeeded' ? EXPORT_SUBMITTED : undefined,
      exportFilterDraft: EXPORT_ITEMS
    })])
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-readonly-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-launch-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    const regime = wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement
    const accepted = status === 'succeeded' || status === 'failed'
    expect(regime.value).toBe(accepted ? 'R2' : 'R1')
    expectNoResolvedActions(wrapper)
    wrapper.unmount()
  })

  it.each([
    ['succeeded', 'approved'], ['failed', 'approved'], ['rejected', 'rejected'], ['cancelled', 'cancel']
  ] as const)('start_precheck 已决 %s/%s 隐藏提示并保留导入结构和快照', async (status, decision) => {
    const id = `pre-${status}`
    const accepted = status === 'succeeded' || status === 'failed'
    const preflight = accepted ? IMPORT_PREFLIGHT : {target: {taskId: '7'}, impact: '导入影响说明'} as unknown as ToolPreflight
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_precheck', kind2: 'CONFIRM', status, decision, args: IMPORT_ARGS,
      preflight, submittedValues: accepted ? IMPORT_SUBMISSION : undefined, reason: '导入失败原因'
    })])
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-readonly-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
    expect(wrapper.find(`[data-testid="tool-error"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    if (accepted) {
      expect(wrapper.find('[data-testid="import-prepare-readonly"]').text()).toContain('CURRENCY.xlsx')
    } else {
      expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(0)
    }
    expectNoResolvedActions(wrapper)
    wrapper.unmount()
  })

  it('mismatch 已决卡统一隐藏原因/影响并保留业务结构与已失效标签', async () => {
    const parts = [
      basePart({
        toolCallId: 'mm-ct', name: 'create_task', kind2: 'CONFIRM', status: 'rejected', decision: 'rejected',
        userTextCode: 'TASK_CONTEXT_MISMATCH', reason: '任务已切换', args: JSON.stringify({title: '导出任务'}),
        preflight: {target: {type: 'EXPORT', title: '导出任务'}, impact: '创建影响'} as unknown as ToolPreflight
      }),
      basePart({
        toolCallId: 'mm-gf', name: 'generative_form', kind2: 'FRONTEND', status: 'rejected', decision: 'rejected',
        userTextCode: 'TASK_CONTEXT_MISMATCH', reason: '任务已切换', args: GF_ARGS
      }),
      basePart({
        toolCallId: 'mm-ex', name: 'start_export', kind2: 'CONFIRM', status: 'rejected', decision: 'rejected',
        userTextCode: 'TASK_CONTEXT_MISMATCH', reason: '任务已切换', args: EXPORT_ARGS, preflight: EXPORT_PREFLIGHT
      }),
      basePart({
        toolCallId: 'mm-pre', name: 'start_precheck', kind2: 'CONFIRM', status: 'rejected', decision: 'rejected',
        userTextCode: 'TASK_CONTEXT_MISMATCH', reason: '任务已切换', args: IMPORT_ARGS,
        preflight: {target: {taskId: '7'}, impact: '导入影响'} as unknown as ToolPreflight
      }),
      basePart({
        toolCallId: 'mm-rv', name: 'start_review', kind2: 'CONFIRM', status: 'rejected', decision: 'rejected',
        userTextCode: 'TASK_CONTEXT_MISMATCH', reason: '任务已切换', args: '{}', preflight: REVIEW_PREFLIGHT
      })
    ]
    const wrapper = await mountParts(parts)
    for (const part of parts) {
      const id = part.toolCallId
      expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists(), id).toBe(true)
      expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists(), id).toBe(false)
      expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists(), id).toBe(false)
      expect(wrapper.find('[data-testid="tool-error"]').exists(), id).toBe(false)
    }
    expect(wrapper.find('[data-testid="gf-readonly-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-readonly-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('已失效')
    expect(wrapper.text()).not.toContain('任务已切换')
    expectNoResolvedActions(wrapper)
    wrapper.unmount()
  })

  it.each([
    ['succeeded', 'approved'], ['failed', 'approved'], ['rejected', 'rejected'], ['cancelled', 'cancel']
  ] as const)('start_review 已决 %s/%s 隐藏提示并保留复核结构与选择', async (status, decision) => {
    const id = `rv-${status}`
    const accepted = status === 'succeeded' || status === 'failed'
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_review', kind2: 'CONFIRM', status, decision, args: '{}',
      preflight: accepted ? REVIEW_PREFLIGHT_ACCEPTED : REVIEW_PREFLIGHT,
      submittedValues: accepted ? {reviewerId: '102'} : undefined, reason: '复核失败原因'
    })])
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="start-review-error"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-consequence-' + id + '"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(select.value).toBe(accepted ? '102' : '')
    expect(select.disabled).toBe(true)
    expectNoResolvedActions(wrapper)
    wrapper.unmount()
  })
})

describe('Excel 卡片：待决保留 impact，已决移除 impact 与解释提示', () => {
  const IMPACT_TEXT = '批准后执行编辑影响说明'
  function excelPart(name: 'excel_edit' | 'excel_replace' | 'excel_history', pending: boolean): ToolPart {
    const args = name === 'excel_edit'
      ? JSON.stringify({
        workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 0,
        operations: [{action: 'PAD', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}],
        operationCount: 1, impactCells: 8
      })
      : name === 'excel_replace'
        ? JSON.stringify({workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 0, range: {row: 0, col: 0, rowCount: 2, colCount: 2}})
        : JSON.stringify({workbookId: '7:DEMO', action: 'UNDO', steps: 2})
    return basePart({
      toolCallId: `xl-${name}-${pending ? 'pending' : 'resolved'}`, name, status: pending ? 'pending' : 'succeeded',
      decision: pending ? undefined : 'approved', args, requiresAction: pending,
      preflight: {
        target: {workbookId: '7:DEMO', workbookName: '演示配置', sheetName: 'Sheet1', sheetIndex: 0,
          action: 'UNDO', steps: 2, operations: [{action: 'PAD', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}],
          operationCount: 1, impactCells: 8, range: {row: 0, col: 0, rowCount: 2, colCount: 2}},
        impact: IMPACT_TEXT
      } as unknown as ToolPreflight
    })
  }

  it.each(['excel_edit', 'excel_replace', 'excel_history'] as const)('%s 待决保留 impact 与解释提示', async (name) => {
    const part = excelPart(name, true)
    const wrapper = await mountParts([part])
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gate-consequence"]').text()).toBe(IMPACT_TEXT)
    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect(rows).toContain('演示配置 (7:DEMO)')
    if (name === 'excel_edit') {
      expect(rows).toContain('影响规模')
      expect(rows).toContain('影响 8 个单元格')
    }
    wrapper.unmount()
  })

  it.each(['excel_edit', 'excel_replace', 'excel_history'] as const)('%s 已决移除 impact 与解释提示，保留业务结构', async (name) => {
    const part = excelPart(name, false)
    const id = part.toolCallId
    const wrapper = await mountParts([part])
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-error"]').exists()).toBe(false)
    const rows = wrapper.get(`[data-testid="ro-rows-${id}"]`).text()
    expect(rows).toContain('演示配置 (7:DEMO)')
    expect(rows).not.toContain('影响规模')
    expect(rows).not.toContain('影响 8 个单元格')
    if (name === 'excel_edit') {
      expect(rows).toContain('Sheet1 (0)')
      expect(rows).toContain('PAD')
    } else if (name === 'excel_replace') {
      expect(rows).toContain('Sheet1 (0)')
      expect(rows).toContain('row=0, col=0, rowCount=2, colCount=2')
    } else {
      expect(rows).toContain('UNDO')
      expect(rows).toContain('2')
    }
    expectNoResolvedActions(wrapper)
    wrapper.unmount()
  })
})

describe('unknown 三分支与自动工具输出', () => {
  it('accepted 交互卡 unknown 显示中性“结果未知”（中英文）', async () => {
    const gf = basePart({
      toolCallId: 'u-gf', name: 'generative_form', kind2: 'FRONTEND', status: 'unknown', decision: undefined,
      args: GF_ARGS, submittedValues: GF_SUBMITTED
    })
    const ex = basePart({
      toolCallId: 'u-ex', name: 'start_export', kind2: 'CONFIRM', status: 'unknown', decision: 'approved',
      args: EXPORT_ARGS, preflight: EXPORT_PREFLIGHT, submittedValues: EXPORT_SUBMITTED
    })
    const wrapper = await mountParts([gf, ex])
    expect(badgeText(wrapper, 'u-gf')).toBe('结果未知')
    expect(badgeText(wrapper, 'u-ex')).toBe('结果未知')
    for (const id of ['u-gf', 'u-ex']) {
      const badge = wrapper.get(`[data-testid="ro-badge-${id}"]`)
      expect(badge.attributes('data-state')).toBe('unknown')
      expect(badge.classes()).toContain('text-[#57606a]')
      expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    }
    applyLocale('en-US')
    await wrapper.vm.$nextTick()
    expect(badgeText(wrapper, 'u-gf')).toBe('Result unknown')
    expect(badgeText(wrapper, 'u-ex')).toBe('Result unknown')
    wrapper.unmount()
  })

  it.each([
    ['create_task', 'rejected', 'rejected', '已拒绝'],
    ['create_task', 'cancel', 'cancelled', '已取消'],
    ['start_review', 'rejected', 'rejected', '已拒绝'],
    ['start_review', 'cancel', 'cancelled', '已取消'],
    ['start_export', 'rejected', null, null],
    ['start_export', 'cancel', null, null],
    ['start_precheck', 'rejected', null, null],
    ['start_precheck', 'cancel', null, null]
  ] as const)('%s status=unknown + decision=%s 不进入 accepted unknown，不显示结果未知', async (name, decision, expectedKey, expectedLabel) => {
    const id = `neg-${name}-${decision}`
    const args = name === 'create_task'
      ? JSON.stringify({title: '月报'})
      : name === 'start_review'
        ? '{}'
        : name === 'start_export' ? EXPORT_ARGS : IMPORT_ARGS
    const preflight = name === 'create_task'
      ? {target: {type: 'EXPORT', title: '月报'}, impact: '创建影响'}
      : name === 'start_review'
        ? REVIEW_PREFLIGHT
        : name === 'start_export' ? EXPORT_PREFLIGHT : IMPORT_PREFLIGHT
    const part = basePart({
      toolCallId: id, name: name as ToolPart['name'], kind2: 'CONFIRM', status: 'unknown',
      decision, args, preflight: preflight as unknown as ToolPreflight
    })

    expect(isAcceptedInteractiveUnknown(part)).toBe(false)
    const status = cardStatusOf(part)
    expect(status.key).not.toBe('unknown')
    expect(status.label).not.toBe('结果未知')
    if (expectedKey !== null) {
      expect(status.key).toBe(expectedKey)
      expect(status.label).toBe(expectedLabel)
    }

    const wrapper = await mountParts([part])
    const badge = wrapper.get(`[data-testid="ro-badge-${id}"]`)
    expect(badge.text()).not.toContain('结果未知')
    if (expectedLabel !== null) {
      expect(badge.text()).toBe(expectedLabel)
    }
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    wrapper.unmount()
  })

  it('浏览器 unknown 无标签并保留原交互控件与本地选择', async () => {
    const id = 'browser-unknown-review'
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_review', kind2: 'CONFIRM', status: 'unknown', decision: undefined,
      submittedValues: undefined, args: '{}', preflight: REVIEW_PREFLIGHT, requiresAction: true
    })])
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="card-status-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-options"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('普通 BACKEND/FRONTEND 自动工具 unknown 无标签且保留真实输出', async () => {
    const bg = basePart({
      toolCallId: 'auto-bg', name: 'create_task', kind2: 'BACKEND', status: 'unknown', decision: undefined,
      args: '{"title":"月报"}', result: '创建结果未知', requiresAction: false
    })
    const fe = basePart({
      toolCallId: 'auto-fe', name: 'navigate_to', kind2: 'FRONTEND', status: 'unknown', decision: undefined,
      args: '{"page":"jobs"}', result: '导航结果', requiresAction: false
    })
    const wrapper = await mountParts([bg, fe])
    for (const id of ['auto-bg', 'auto-fe']) {
      expect(wrapper.find(`[data-testid="card-status-${id}"]`).exists()).toBe(false)
      expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(false)
    }
    expect(wrapper.get('[data-testid="tool-card-auto-bg"] [data-testid="tool-output-text"]').text()).toContain('创建结果未知')
    expect(wrapper.get('[data-testid="tool-card-auto-fe"] [data-testid="tool-output-text"]').text()).toContain('导航结果')
    wrapper.unmount()
  })

  it('自动工具错误行与真实输出重复时只保留 tool-output-text；不重复时保留错误行', async () => {
    const dup = basePart({
      toolCallId: 'auto-dup', name: 'create_task', kind2: 'BACKEND', status: 'failed', decision: undefined,
      args: '{}', result: '作业冲突，请先取消在途作业', reason: '作业冲突，请先取消在途作业', requiresAction: false
    })
    const diff = basePart({
      toolCallId: 'auto-diff', name: 'create_task', kind2: 'BACKEND', status: 'failed', decision: undefined,
      args: '{}', result: '执行失败', reason: '目标库不可写', requiresAction: false
    })
    const wrapper = await mountParts([dup, diff])
    expect(wrapper.get('[data-testid="tool-card-auto-dup"] [data-testid="tool-output-text"]').text()).toContain('作业冲突')
    expect(wrapper.find('[data-testid="tool-card-auto-dup"] [data-testid="tool-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="tool-card-auto-diff"] [data-testid="tool-output-text"]').text()).toContain('执行失败')
    expect(wrapper.get('[data-testid="tool-card-auto-diff"] [data-testid="tool-error"]').text()).toContain('目标库不可写')
    wrapper.unmount()
  })
})

describe('真实历史投影（buildHistoryMessages）', () => {
  function historyEntry(toolCallId: string, name: string, args: string, state: Record<string, unknown>,
                       responseData: string): ChatMessage[] {
    const runId = `run-hist-${toolCallId}`
    const entries = [
      {
        type: 'ASSISTANT', text: '', runId, entryId: `entry-${toolCallId}`,
        segments: [{kind: 'tool', toolCallId, seq: '2'}],
        toolCalls: [{id: toolCallId, type: 'function', name, arguments: args}],
        toolCallStates: {[toolCallId]: state}
      },
      {
        type: 'TOOL', text: '',
        toolResponses: [{id: toolCallId, name, responseData}]
      }
    ]
    const store = useAiStore()
    return store.buildHistoryMessages(entries as never[])
  }

  const EXCEL_HISTORY_CASES = [
    {
      name: 'excel_edit',
      args: JSON.stringify({
        workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 0,
        operations: [{action: 'PAD', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}],
        operationCount: 1, impactCells: 8
      }),
      target: {workbookId: '7:DEMO', workbookName: '演示配置', sheetName: 'Sheet1', sheetIndex: 0,
        operations: [{action: 'PAD', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}],
        operationCount: 1, impactCells: 8}
    },
    {
      name: 'excel_replace',
      args: JSON.stringify({workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 0, range: {row: 0, col: 0, rowCount: 2, colCount: 2}}),
      target: {workbookId: '7:DEMO', workbookName: '演示配置', sheetName: 'Sheet1', sheetIndex: 0,
        range: {row: 0, col: 0, rowCount: 2, colCount: 2}}
    },
    {
      name: 'excel_history',
      args: JSON.stringify({workbookId: '7:DEMO', action: 'UNDO', steps: 2}),
      target: {workbookId: '7:DEMO', workbookName: '演示配置', action: 'UNDO', steps: 2}
    }
  ] as const

  it('create_task 历史投影：已决无影响/原因/错误提示且业务结构保留', async () => {
    const id = 'hist-create-task'
    const preflight = {
      target: {type: 'EXPORT', title: '月报'}, impact: '将创建 EXPORT 任务「月报」',
      configSummary: 'MERP_HTAX_SS_140（税则配置）', conditionSummary: '计税单元：0021', publishMode: null
    }
    const messages = historyEntry(id, 'create_task', JSON.stringify({title: '月报', type: 'EXPORT'}), {
      status: 'EXECUTED', outcome: 'failed', kind: 'CONFIRM', decision: 'approved', preflight
    }, '已创建导出任务 #12')
    const store = useAiStore()
    store.messages = messages
    store.historyLoaded = true
    const wrapper = mount(AiPanel, {global: {plugins: [ElementPlus]}})
    await flushPromises()
    const part = useAiStore().messages[0]!.parts.find((item): item is ToolPart => item.kind === 'tool' && item.toolCallId === id)
    expect(part).toMatchObject({name: 'create_task', status: 'failed', decision: 'approved'})
    expect(part?.preflight).toMatchObject({impact: '将创建 EXPORT 任务「月报」'})
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-error"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('将创建 EXPORT 任务「月报」')
    const rows = wrapper.get(`[data-testid="ro-rows-${id}"]`).text()
    expect(rows).toContain('导出配置')
    expect(rows).toContain('MERP_HTAX_SS_140（税则配置）')
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).text()).not.toBe('结果未知')
    wrapper.unmount()
  })

  it.each(EXCEL_HISTORY_CASES)('$name 历史投影：已决无 impact/提示且工作簿/工作表/Range/action 保留', async (item) => {
    const id = `hist-${item.name}`
    const impact = `${item.name} 历史影响说明`
    const preflight = {target: item.target, impact}
    const messages = historyEntry(id, item.name, item.args, {
      status: 'EXECUTED', outcome: 'ok', kind: 'CONFIRM', decision: 'approved', preflight
    }, '已执行')
    const store = useAiStore()
    store.messages = messages
    store.historyLoaded = true
    const wrapper = mount(AiPanel, {global: {plugins: [ElementPlus]}})
    await flushPromises()
    const part = useAiStore().messages[0]!.parts.find((entry): entry is ToolPart => entry.kind === 'tool' && entry.toolCallId === id)
    expect(part).toMatchObject({name: item.name, status: 'succeeded', decision: 'approved'})
    expect(part?.preflight).toMatchObject({impact})
    expect(wrapper.find(`[data-testid="ro-badge-${id}"]`).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-error"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(impact)
    const rows = wrapper.get(`[data-testid="ro-rows-${id}"]`).text()
    expect(rows).toContain('演示配置 (7:DEMO)')
    expect(rows).not.toContain('影响规模')
    expect(rows).not.toContain('影响 8 个单元格')
    if (item.name === 'excel_edit') {
      expect(rows).toContain('Sheet1 (0)')
      expect(rows).toContain('PAD')
    } else if (item.name === 'excel_replace') {
      expect(rows).toContain('Sheet1 (0)')
      expect(rows).toContain('row=0, col=0, rowCount=2, colCount=2')
    } else {
      expect(rows).toContain('UNDO')
      expect(rows).toContain('2')
    }
    wrapper.unmount()
  })

  it('历史投影 status=unknown × decision=rejected/cancel 不显示结果未知并保留拒绝/取消语义', async () => {
    const cases = [
      ['hist-neg-ct-rejected', 'create_task', 'rejected', '已拒绝'],
      ['hist-neg-ct-cancel', 'create_task', 'cancel', '已取消'],
      ['hist-neg-rv-rejected', 'start_review', 'rejected', '已拒绝'],
      ['hist-neg-rv-cancel', 'start_review', 'cancel', '已取消']
    ] as const
    for (const [id, name, decision, label] of cases) {
      const args = name === 'create_task' ? JSON.stringify({title: '月报'}) : '{}'
      const preflight = name === 'create_task'
        ? {target: {type: 'EXPORT', title: '月报'}, impact: '创建影响'}
        : REVIEW_PREFLIGHT
      const messages = historyEntry(id, name, args, {
        status: decision === 'rejected' ? 'REJECTED' : 'CANCELLED',
        outcome: 'unknown',
        kind: 'CONFIRM',
        decision,
        preflight
      }, '已结算')
      const store = useAiStore()
      store.messages = messages
      store.historyLoaded = true
      const wrapper = mount(AiPanel, {global: {plugins: [ElementPlus]}})
      await flushPromises()
      const part = useAiStore().messages[0]!.parts.find((entry): entry is ToolPart => entry.kind === 'tool' && entry.toolCallId === id)
      expect(part).toMatchObject({name, status: 'unknown', decision})
      expect(isAcceptedInteractiveUnknown(part as ToolPart)).toBe(false)
      expect(cardStatusOf(part as ToolPart).key).not.toBe('unknown')
      expect(cardStatusOf(part as ToolPart).label).not.toBe('结果未知')
      const badge = wrapper.get(`[data-testid="ro-badge-${id}"]`)
      expect(badge.text()).toBe(label)
      expect(badge.text()).not.toContain('结果未知')
      expect(wrapper.find(`[data-testid="ro-reason-${id}"]`).exists()).toBe(false)
      expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
      expect(wrapper.find('[data-testid="start-review-error"]').exists()).toBe(false)
      wrapper.unmount()
    }
  })
})

describe('未受理可编辑失败保留错误和操作', () => {
  it('start_export 待决失败显示错误和提交/取消', async () => {
    const id = 'ex-pending-error'
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_export', kind2: 'CONFIRM', status: 'pending', decision: undefined,
      args: EXPORT_ARGS, preflight: EXPORT_PREFLIGHT, reason: '导出筛选启动失败', requiresAction: true
    })])
    expect(wrapper.find('[data-testid="gf-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-error"]').text()).not.toBe('')
    expect(wrapper.find('[data-testid="export-filter-inline"] [data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="export-filter-inline"] [data-testid="gf-cancel"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('start_precheck 待决失败显示错误和提交/取消', async () => {
    const id = 'pre-pending-error'
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_precheck', kind2: 'CONFIRM', status: 'pending', decision: undefined,
      args: IMPORT_ARGS, preflight: IMPORT_PREFLIGHT, reason: '导入预检失败', requiresAction: true
    })])
    expect(wrapper.get('[data-testid="import-prepare-error"]').text()).toContain('导入预检失败')
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('GF 未受理可编辑失败显示错误和提交/取消', async () => {
    const id = 'gf-pending-error'
    const store = useAiStore()
    store.activeForm = {
      toolCallId: id, runId: 'run-1', form: GF_FORM, status: 'filling', error: '表单提交失败原因',
      values: {defCodes: []}, fieldErrors: []
    }
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'generative_form', kind2: 'FRONTEND', status: 'pending', decision: undefined,
      args: GF_ARGS, reason: '表单提交失败原因', requiresAction: true
    })])
    expect(wrapper.find('[data-testid="gf-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-error"]').text()).not.toBe('')
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('start_review failed+无decision 仍显示失败原因，不渲染只读复核卡', async () => {
    const id = 'review-failed-no-decision'
    const wrapper = await mountParts([basePart({
      toolCallId: id, name: 'start_review', kind2: 'CONFIRM', status: 'failed', decision: undefined,
      args: '{}', preflight: REVIEW_PREFLIGHT, reason: '复核预检参数不合法', requiresAction: false
    })])
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-card-' + id + '"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="tool-error"]').text()).toContain('复核预检参数不合法')
    wrapper.unmount()
  })
})

describe('取消/停止边界与多卡隔离', () => {
  it('停止/取消不展示未提交数据；已受理失败卡保留自身快照且不被另一张清理', async () => {
    const store = useAiStore()
    store.sessionId = 'sess'
    store.handleFrame({type: 'start', runId: 'run-1', sessionId: 'sess', seq: '1'} as never)
    store.appendAssistantMessage()
    const accepted = basePart({
      toolCallId: 'mc-accepted', name: 'generative_form', kind2: 'FRONTEND', status: 'failed', decision: 'approved',
      args: GF_ARGS, submittedValues: {defCodes: ['A']}
    })
    const pending = basePart({
      toolCallId: 'mc-pending', name: 'generative_form', kind2: 'FRONTEND', status: 'pending', decision: undefined,
      args: GF_ARGS, requiresAction: true
    })
    store.messages[0]!.parts.push(accepted, pending)
    store.unsubmittedFormValues['mc-pending'] = {defCodes: ['B']}
    store.unsubmittedFormValues['mc-accepted'] = {defCodes: ['B']}
    store.cancelRoundParts('run-1')
    await flushPromises()
    const wrapper = mount(AiPanel, {global: {plugins: [ElementPlus]}})
    await flushPromises()
    const acceptedForm = wrapper.get('[data-testid="ro-form-mc-accepted"]')
    const pendingForm = wrapper.get('[data-testid="ro-form-mc-pending"]')
    expect(acceptedForm.findComponent(DefSelector).props('modelValue')).toEqual(['A'])
    expect(pendingForm.findComponent(DefSelector).props('modelValue')).toEqual([])
    expect(wrapper.find('[data-testid="gf-readonly-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-reason-mc-pending"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-reason-mc-accepted"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
