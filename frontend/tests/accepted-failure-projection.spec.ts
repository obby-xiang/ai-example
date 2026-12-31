/**
 * R2 补充覆盖：受理后 failed/blocked/unknown 四卡矩阵（GF / start_export / start_precheck / start_review）。
 *
 * <p>每条用例都同时走两条真实链路后挂载真实 `AiPanel` 对照：
 * 1) live：真实 SSE 帧 `confirm_request → confirm_decision(approved) → tool_result`（GF 为
 *    `frontend_tool_request → frontend_tool_result`）建段；
 * 2) history：与后端 `TranscriptEntries.settledStatuses/statesFrom` 投影一致的 `toolCallStates`
 *    载荷经 `buildHistoryMessages` 投影。
 *
 * <p>断言实际组件、字段值、只读布局、批准事实与提交值保持一致；failed 显示失败、blocked 显示未执行、
 * 受理 unknown 保留已提交布局且不得落入浏览器未知分支；start_review 的 select 值来自权威
 * `preflight.submission`，不依赖本地选择快照。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import { isBrowserUnknownPart } from '@/utils/blocks'
import type { AiHistoryMessage, ConfirmRequest, ImportPrepareCandidate, ImportPrepareSubmission, ToolPart } from '@/types/ai'
import type { ExportJobInput } from '@/types/export-filter'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  reattachRun: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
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

let messageSeq = 0
function nextId(prefix: string): string {
  messageSeq += 1
  return `${prefix}-${messageSeq}`
}

const GF_SCHEMA = {
  purpose: 'SELECT_DEFINITIONS',
  title: '选择配置项',
  fields: [{
    key: 'defCodes',
    label: '配置项',
    type: 'multi_select',
    required: true,
    options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }],
    defaultValue: []
  }]
}

const GF_SUBMITTED = { defCodes: ['A'] }

const EXPORT_ITEMS = [{
  defCode: 'MERP_HTAX_SS_040',
  conditions: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
}]
const EXPORT_INITIAL = [{
  defCode: 'MERP_HTAX_SS_040',
  conditions: { taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0001'] }
}]
const EXPORT_ARGS = JSON.stringify({
  taskId: '7',
  items: EXPORT_INITIAL,
  currentValues: EXPORT_INITIAL,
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
const EXPORT_INPUT: ExportJobInput = {
  taskId: '7', items: EXPORT_ITEMS, revision: '4', fingerprint: 'fp-pending'
}
const EXPORT_SUBMITTED_VALUES = {
  taskId: '7', items: EXPORT_ITEMS, revision: '4', fingerprint: 'fp-pending'
}
const EXPORT_PREFLIGHT = {
  target: { taskId: '7' },
  impact: '批准后按当前筛选条件启动导出作业。'
}

const IMPORT_SUBMISSION: ImportPrepareSubmission = {
  mode: 'EXCEL',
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
const IMPORT_CANDIDATE: ImportPrepareCandidate = {
  attempt: 'attempt-accepted',
  mode: 'EXCEL',
  defCodes: ['CURRENCY'],
  files: [{
    uploadFileId: 'upload-1',
    fileName: 'CURRENCY.xlsx',
    size: 12,
    type: 'UPLOAD',
    coveredDefCodes: ['CURRENCY']
  }]
}
const PRECHECK_ARGS = JSON.stringify({ taskId: '7', defCodes: ['CURRENCY'] })
const PRECHECK_PREFLIGHT = {
  target: { taskId: '7' },
  impact: '上传文件并启动导入预检。'
}

const REVIEW_OPTIONS = [
  { value: '102', label: '复核人02' },
  { value: '103', label: '复核人03' }
]
const REVIEW_PREFLIGHT = {
  target: { review: { taskId: '3', precheckJobId: '41', options: REVIEW_OPTIONS } },
  impact: '批准后把当前任务提交给所选复核人。'
}
const REVIEW_PREFLIGHT_ACCEPTED = {
  ...REVIEW_PREFLIGHT,
  submission: { reviewerId: '102' }
}

type Outcome = 'failed' | 'blocked' | 'unknown'
type CardKey = 'GF' | 'START_EXPORT' | 'START_PRECHECK' | 'START_REVIEW'
const OUTCOMES: readonly Outcome[] = ['failed', 'blocked', 'unknown']
const CARDS: readonly CardKey[] = ['GF', 'START_EXPORT', 'START_PRECHECK', 'START_REVIEW']

const CARD_META: Record<CardKey, {
  name: string
  kind: 'CONFIRM' | 'FRONTEND'
  args: string
  preflight: Record<string, unknown> | null
  preflightAccepted: Record<string, unknown> | null
  input?: ExportJobInput | ImportPrepareCandidate | { reviewerId: string }
  submittedValues?: Record<string, unknown>
  historyStatus: (outcome: Outcome) => string
  badge: (outcome: Outcome) => string
}> = {
  GF: {
    name: 'generative_form',
    kind: 'FRONTEND',
    args: JSON.stringify({ form: GF_SCHEMA }),
    preflight: null,
    preflightAccepted: null,
    submittedValues: GF_SUBMITTED,
    historyStatus: () => 'FRONTEND_RESULT',
    badge: (outcome) => outcome === 'failed' ? '执行失败' : outcome === 'blocked' ? '未执行' : '结果未知'
  },
  START_EXPORT: {
    name: 'start_export',
    kind: 'CONFIRM',
    args: EXPORT_ARGS,
    preflight: EXPORT_PREFLIGHT,
    preflightAccepted: EXPORT_PREFLIGHT,
    input: EXPORT_INPUT,
    submittedValues: EXPORT_SUBMITTED_VALUES,
    historyStatus: (outcome) => outcome === 'blocked' ? 'BLOCKED' : 'EXECUTED',
    badge: (outcome) => outcome === 'failed' ? '执行失败' : outcome === 'blocked' ? '未执行' : '结果未知'
  },
  START_PRECHECK: {
    name: 'start_precheck',
    kind: 'CONFIRM',
    args: PRECHECK_ARGS,
    preflight: PRECHECK_PREFLIGHT,
    preflightAccepted: PRECHECK_PREFLIGHT,
    input: IMPORT_CANDIDATE,
    submittedValues: IMPORT_SUBMISSION as unknown as Record<string, unknown>,
    historyStatus: (outcome) => outcome === 'blocked' ? 'BLOCKED' : 'EXECUTED',
    badge: (outcome) => outcome === 'failed' ? '执行失败' : outcome === 'blocked' ? '未执行' : '结果未知'
  },
  START_REVIEW: {
    name: 'start_review',
    kind: 'CONFIRM',
    args: '{}',
    preflight: REVIEW_PREFLIGHT,
    preflightAccepted: REVIEW_PREFLIGHT_ACCEPTED,
    input: { reviewerId: '102' },
    historyStatus: (outcome) => outcome === 'blocked' ? 'BLOCKED' : 'EXECUTED',
    badge: (outcome) => outcome === 'failed' ? '失败' : outcome === 'blocked' ? '未执行' : '结果未知'
  }
}

function resultTextOf(card: CardKey, outcome: Outcome): string {
  if (card === 'GF') {
    return JSON.stringify(GF_SUBMITTED)
  }
  if (outcome === 'failed') {
    return card === 'START_REVIEW' ? '复核分配失败，任务未提交复核。' : '启动失败，作业未创建。'
  }
  if (outcome === 'blocked') {
    return '本次调用未执行。'
  }
  return '执行结局未知，请核对任务状态。'
}

function findPart(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | null {
  for (const message of store.messages) {
    for (const part of message.parts) {
      if (part.kind === 'tool' && part.toolCallId === toolCallId) {
        return part
      }
    }
  }
  return null
}

async function armLive(
  store: ReturnType<typeof useAiStore>,
  card: CardKey,
  outcome: Outcome,
  toolCallId: string
): Promise<void> {
  const meta = CARD_META[card]
  const runId = nextId('run-accepted')
  const sessionId = nextId('sess-accepted')
  store.sessionId = sessionId
  store.historyLoaded = true
  store.handleFrame({ type: 'start', runId, sessionId, seq: '1' } as never)
  store.appendAssistantMessage()
  if (card === 'GF') {
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId,
      name: meta.name,
      args: meta.args,
      timeoutSeconds: 120,
      runId,
      seq: '2'
    } as never)
    store.handleFrame({
      type: 'frontend_tool_result',
      toolCallId,
      name: meta.name,
      status: 'FRONTEND_RESULT',
      outcome,
      result: resultTextOf(card, outcome),
      runId,
      seq: '3'
    } as never)
    return
  }
  store.suspended = true
  store.handleFrame({
    type: 'confirm_request',
    toolCallId,
    name: meta.name,
    args: meta.args,
    preflight: meta.preflight,
    runId,
    seq: '2'
  } as never)
  api.confirm.mockResolvedValueOnce({
    accepted: true, duplicate: false, runId, toolCallId, status: 'APPROVED', approved: true
  })
  if (card === 'START_PRECHECK') {
    api.runsCurrent.mockResolvedValueOnce({
      found: true,
      runId,
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId,
        entryStatus: 'APPROVED',
        kind: 'CONFIRM',
        name: 'start_precheck',
        arguments: PRECHECK_ARGS,
        preflight: {...PRECHECK_PREFLIGHT, submission: IMPORT_SUBMISSION}
      }],
      unresolvedExternal: [],
      awaitingExternal: false,
      archiveMaxSeq: '2'
    } as never)
  }
  vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)
  await store.confirm(true, undefined, toolCallId, meta.input as never)
  expect(api.confirm).toHaveBeenCalledTimes(1)
  const request = api.confirm.mock.calls.at(-1)?.[0] as ConfirmRequest
  expect(request).toMatchObject({ runId, toolCallId, approved: true })
  store.handleFrame({
    type: 'confirm_decision',
    toolCallId,
    name: meta.name,
    decision: 'approve',
    status: 'APPROVED',
    runId,
    seq: '3'
  } as never)
  store.handleFrame({
    type: 'tool_result',
    toolCallId,
    name: meta.name,
    kind: 'CONFIRM',
    status: meta.historyStatus(outcome),
    outcome,
    executed: outcome !== 'blocked',
    result: resultTextOf(card, outcome),
    preflight: meta.preflightAccepted,
    runId,
    seq: '4'
  } as never)
  store.handleFrame({ type: 'done', runId, seq: '5' } as never)
}

function historyEntryFor(card: CardKey, outcome: Outcome, toolCallId: string): AiHistoryMessage[] {
  const meta = CARD_META[card]
  const runId = nextId('run-history')
  const submittedValues = card === 'GF' || card === 'START_EXPORT' || card === 'START_PRECHECK'
    ? JSON.stringify(card === 'START_PRECHECK' ? IMPORT_SUBMISSION : meta.submittedValues)
    : undefined
  const state: Record<string, unknown> = {
    status: meta.historyStatus(outcome),
    outcome,
    transcriptSegmentRequired: true,
    transcriptReasoningVisible: true,
    kind: meta.kind,
    ...(meta.kind === 'CONFIRM' ? { decision: 'approved' } : {}),
    ...(submittedValues !== undefined ? { submittedValues } : {}),
    ...(meta.preflightAccepted ? { preflight: meta.preflightAccepted } : {})
  }
  return [
    {
      type: 'ASSISTANT',
      text: '',
      runId,
      toolCalls: [{ id: toolCallId, type: 'function', name: meta.name, arguments: meta.args }],
      segments: [{ kind: 'tool', toolCallId, seq: '2' }],
      toolCallStates: { [toolCallId]: state }
    },
    {
      type: 'TOOL',
      text: '',
      toolResponses: [{
        id: toolCallId,
        name: meta.name,
        responseData: resultTextOf(card, outcome)
      }]
    }
  ] as AiHistoryMessage[]
}

function mountPanel(): ReturnType<typeof mount> {
  return mount(AiPanel, { global: { plugins: [ElementPlus] } })
}

interface CardView {
  badge: string
  component: 'form' | 'export' | 'precheck' | 'review'
  fields: Record<string, unknown>
}

function assertCardDom(wrapper: VueWrapper, card: CardKey, toolCallId: string, outcome: Outcome): CardView {
  const meta = CARD_META[card]
  if (meta.badge(outcome) === '') {
    expect(wrapper.find(`[data-testid="ro-badge-${toolCallId}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="card-status-${toolCallId}"]`).exists()).toBe(false)
  } else {
    expect(wrapper.get(`[data-testid="ro-badge-${toolCallId}"]`).text()).toContain(meta.badge(outcome))
    expect(wrapper.find(`[data-testid="card-status-${toolCallId}"]`).exists()).toBe(false)
  }
  expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
  expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
  expect(wrapper.find(`[data-testid="ro-reason-${toolCallId}"]`).exists()).toBe(false)
  expect(wrapper.find(`[data-testid="ro-consequence-${toolCallId}"]`).exists()).toBe(false)
  expect(wrapper.find('[data-testid="gf-readonly-reason"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="import-prepare-readonly-reason"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="start-review-error"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="tool-error"]').exists()).toBe(false)
  if (card === 'GF') {
    expect(wrapper.find(`[data-testid="ro-form-${toolCallId}"]`).exists()).toBe(true)
    const form = wrapper.findComponent(FormRenderer)
    expect(form.exists()).toBe(true)
    expect(form.props('readonly')).toBe(true)
    expect(form.props('initialValues')).toMatchObject({ defCodes: ['A'] })
    return { badge: meta.badge(outcome), component: 'form', fields: { defCodes: ['A'] } }
  }
  if (card === 'START_EXPORT') {
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="card-title-' + toolCallId + '"]').text()).toBe('确认条件并开始导出')
    const regime = wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement
    expect(regime.value).toBe('R2')
    expect(regime.disabled).toBe(true)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('disabled')).toBe(true)
    return {
      badge: meta.badge(outcome),
      component: 'export',
      fields: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
    }
  }
  if (card === 'START_PRECHECK') {
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-card"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('CURRENCY')
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('CURRENCY.xlsx')
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    return {
      badge: meta.badge(outcome),
      component: 'precheck',
      fields: { mode: 'EXCEL', defCodes: ['CURRENCY'], file: 'CURRENCY.xlsx' }
    }
  }
  expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
  expect(wrapper.find('form').exists()).toBe(true)
  const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
  expect(select.value).toBe('102')
  expect(select.disabled).toBe(true)
  expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
  return {
    badge: meta.badge(outcome),
    component: 'review',
    fields: { reviewerId: select.value, disabled: select.disabled }
  }
}

function assertPartContract(part: ToolPart | null, card: CardKey, outcome: Outcome): void {
  expect(part, `${card}/${outcome} 段应存在`).not.toBeNull()
  const meta = CARD_META[card]
  expect(part?.status).toBe(outcome)
  expect(part?.requiresAction).toBe(false)
  expect(isBrowserUnknownPart(part as ToolPart)).toBe(false)
  if (meta.kind === 'CONFIRM') {
    expect(part?.decision).toBe('approved')
  } else {
    expect(part?.decision).toBeUndefined()
  }
  if (card === 'START_REVIEW') {
    expect(part?.preflight).toMatchObject({ submission: { reviewerId: '102' } })
    expect(part?.submittedValues).toBeUndefined()
  } else {
    expect(part?.submittedValues).toEqual(meta.submittedValues)
  }
  if (card === 'GF') {
    expect(part?.kind2).toBe('FRONTEND')
  } else {
    expect(part?.kind2).toBe('CONFIRM')
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  messageSeq = 0
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  for (const fn of [...Object.values(taxUnitApi), ...Object.values(prepareTasksApi), ...Object.values(prepareDefinitionsApi)]) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true })
  api.history.mockResolvedValue({ messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
  })
  api.getContext.mockResolvedValue({ source: 'none' })
  api.reattachRun.mockResolvedValue(undefined)
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  taxUnitApi.list.mockResolvedValue([
    { taxCalcCommunityCode: 'TU0001', taxCalcCommunityName: 'Synthetic Tax Unit 0001', territoryCode: 'CN' },
    { taxCalcCommunityCode: 'TU0002', taxCalcCommunityName: 'Synthetic Tax Unit 0002', territoryCode: 'HK' }
  ])
  prepareTasksApi.getTask.mockResolvedValue({ id: 7, items: [{ defCode: 'CURRENCY' }] })
  prepareTasksApi.getFiles.mockResolvedValue([])
  prepareDefinitionsApi.listDefinitions.mockResolvedValue([
    { code: 'A', name: '甲' }, { code: 'B', name: '乙' }
  ])
  api.confirm.mockResolvedValue({ accepted: true, duplicate: false, approved: true })
  installIdentityFixture()
  useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7 })
})

enableAutoUnmount(afterEach)

afterEach(() => {
  useAiStore().adoptFreshSession()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('R2 矩阵：真实 live 帧建段 + 后端投影 history 形状 + 真实 AiPanel DOM 对照', () => {
  for (const card of CARDS) {
    for (const outcome of OUTCOMES) {
      it(`${card} × ${outcome}：failed失败/blocked未执行/受理unknown保留提交布局，live 与 history 一致`, async () => {
        const liveId = `live-${card}-${outcome}`
        const historyId = `hist-${card}-${outcome}`

        const liveStore = useAiStore()
        await armLive(liveStore, card, outcome, liveId)
        const livePart = findPart(liveStore, liveId)
        assertPartContract(livePart, card, outcome)
        const liveWrapper = mountPanel()
        await flushPromises()
        const liveView = assertCardDom(liveWrapper, card, liveId, outcome)
        liveWrapper.unmount()

        setActivePinia(createPinia())
        installIdentityFixture()
        useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7 })
        const historyStore = useAiStore()
        historyStore.sessionId = 'sess-history'
        historyStore.historyLoaded = true
        historyStore.messages = historyStore.buildHistoryMessages(historyEntryFor(card, outcome, historyId))
        const historyPart = findPart(historyStore, historyId)
        assertPartContract(historyPart, card, outcome)
        const historyWrapper = mountPanel()
        await flushPromises()
        const historyView = assertCardDom(historyWrapper, card, historyId, outcome)
        historyWrapper.unmount()

        expect(historyView).toEqual(liveView)
      })
    }
  }
})

describe('R2 对照：网络未知不写 submittedValues 且无标签，权威 PENDING 恢复可编辑', () => {
  it('start_review 浏览器未知：不落 submittedValues、无状态标签，PENDING 恢复可编辑', async () => {
    const store = useAiStore()
    const toolCallId = 'review-network-unknown'
    const runId = 'run-network-unknown'
    store.sessionId = 'sess-network-unknown'
    store.historyLoaded = true
    store.handleFrame({ type: 'start', runId, sessionId: store.sessionId, seq: '1' } as never)
    store.appendAssistantMessage()
    store.suspended = true
    store.handleFrame({
      type: 'confirm_request',
      toolCallId,
      name: 'start_review',
      args: '{}',
      preflight: REVIEW_PREFLIGHT,
      runId,
      seq: '2'
    } as never)
    api.confirm.mockRejectedValueOnce(new (await import('@/api/http')).ApiError('Network Error', 0, 'NETWORK_ERROR', null))
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId,
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId,
        entryStatus: 'PENDING',
        kind: 'CONFIRM',
        name: 'start_review',
        arguments: '{}',
        preflight: REVIEW_PREFLIGHT,
        req: true
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      archiveMaxSeq: '2'
    } as never)
    const wrapper = mountPanel()
    await flushPromises()
    const select = wrapper.get('[data-testid="start-review-options"]')
    await select.setValue('103')
    api.confirm.mockRejectedValueOnce(new (await import('@/api/http')).ApiError('Network Error', 0, 'NETWORK_ERROR', null))
    await wrapper.get('[data-testid="start-review-submit"]').trigger('click')
    await flushPromises()

    const unknownPart = findPart(store, toolCallId)
    expect(unknownPart).toMatchObject({ status: 'unknown', decision: undefined, submittedValues: undefined })
    expect(wrapper.find(`[data-testid="ro-badge-${toolCallId}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="card-status-${toolCallId}"]`).exists()).toBe(false)
    const selectEl = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(selectEl.value).toBe('103')
    expect(selectEl.disabled).toBe(true)
    expect(wrapper.get('[data-testid="start-review-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="start-review-cancel"]').attributes('disabled')).toBeDefined()

    await store.syncGateFromAuthority(toolCallId)
    await flushPromises()
    expect(findPart(store, toolCallId)).toMatchObject({ status: 'pending', requiresAction: true, decision: undefined })
    expect(findPart(store, toolCallId)?.submittedValues).toBeUndefined()
    expect(wrapper.get('[data-testid="start-review-options"]').element).toBe(selectEl)
    expect(selectEl.disabled).toBe(false)
    expect(selectEl.value).toBe('103')
    expect(wrapper.get('[data-testid="start-review-submit"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })
})
