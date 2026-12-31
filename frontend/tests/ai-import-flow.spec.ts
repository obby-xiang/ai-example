/**
 * AI 导入配置链路（前端端到端）：
 * 创建通用确认 → IMPORT 导航绑定 → SELECT_DEFINITIONS 选择卡（FormRenderer/DefSelector +
 * 独立 IMPORT 只读同步）→ 宿主 start_precheck 准备卡（两段上传外观 + getFiles 对账）→
 * 同一 toolCallId 走既有 decide/ai.confirm 提交 → 工具结果 PENDING + createdJobId →
 * `START_JOB_SYNC` 交页面 `import.syncJob` 绑定 PRECHECK 并进入 PRECHECK。
 *
 * 断言重点：无状态轮询、无第二张通用确认卡、无后续复核/发布自动推进；
 * 已知配置默认选已知、未明确默认全选；页面步骤始终正确；EXPORT 断言在其他 spec 保持不变。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import ImportWizardView from '@/views/ImportWizardView.vue'
import { ApiError } from '@/api/http'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import type { Job } from '@/types/job'
import type { Task, TaskFile } from '@/types/task'
import type { ToolPart } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { resetAiTestState } from './ai-fixtures'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  getContext: vi.fn(),
  runsCurrent: vi.fn(),
  runs: vi.fn(),
  run: vi.fn(),
  resume: vi.fn(),
  pending: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  cancelStatus: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn()
}))
const tasks = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  getJob: vi.fn(),
  uploadFile: vi.fn(),
  uploadToFileStorage: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadFile: vi.fn(),
  downloadUploadFile: vi.fn(),
  saveUploadFile: vi.fn(),
  saveFile: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  setImportMode: vi.fn(),
  listDefinitions: vi.fn(),
  listTasks: vi.fn(),
  createTask: vi.fn(),
  deleteTask: vi.fn(),
  listReviewers: vi.fn(),
  assignReviewer: vi.fn(),
  rejectReview: vi.fn(),
  approveReview: vi.fn()
}))
const watchState = vi.hoisted(() => ({ watchJob: vi.fn() }))
const routeState = vi.hoisted(() => ({
  route: null as unknown as { name?: string; query: Record<string, string> },
  push: vi.fn(),
  replace: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/api/tasks', () => ({ tasksApi: tasks }))
vi.mock('@/api/jobs', () => ({ jobsApi: tasks }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: tasks.listDefinitions } }))
vi.mock('@/api/review', () => ({
  reviewApi: {
    listReviewers: tasks.listReviewers,
    assignReviewer: tasks.assignReviewer,
    rejectReview: tasks.rejectReview,
    approveReview: tasks.approveReview
  }
}))
vi.mock('@/api/data', () => ({ dataApi: {} }))
vi.mock('@/utils/job-watch', () => ({
  watchJob: watchState.watchJob,
  JOB_FALLBACK_POLL_MS: 3000
}))
vi.mock('@/utils/confirm-irreversible', () => ({
  shouldConfirmIrreversible: vi.fn().mockResolvedValue(true),
  shouldConfirmPublishByMode: vi.fn().mockResolvedValue(true)
}))
vi.mock('@/utils/markdown', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  renderMermaidSvg: () => Promise.resolve(null),
  setStreamFlushHandler: () => {}
}))
vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  routeState.route = reactive({ name: 'import-wizard', query: {} as Record<string, string> })
  return {
    ...actual,
    useRoute: () => routeState.route,
    useRouter: () => ({ push: routeState.push, replace: routeState.replace, resolve: vi.fn(() => ({ href: '/excel-editor' })) })
  }
})
vi.mock('@/router', () => ({
  default: { push: routeState.push, replace: routeState.replace, currentRoute: { value: routeState.route } },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

const DEFS = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL' as const,
    description: '',
    sortOrder: 1,
    fields: []
  },
  {
    code: 'COUNTRY',
    name: '国家',
    level: 'COUNTRY' as const,
    description: '',
    sortOrder: 2,
    fields: []
  }
]

const IMPORT_PREFLIGHT = {
  target: {type: 'IMPORT', title: '导入任务'},
  checks: [{name: '创建类型合法', pass: true, detail: ''}],
  impact: '将创建 IMPORT 任务「导入任务」（创建≠执行，不启动作业）',
  conditionSummary: '不适用（导入任务不使用导出筛选条件）',
  configSummary: '暂未确定',
  publishMode: null,
  reportHash: 'hash-import-create'
}

interface FlowState {
  selectedCodes: string[]
  uploaded: TaskFile[]
  step: string
  createArgs: Record<string, unknown>
  selectionDefaults: string[]
}

let flow: FlowState
let seq = 0

function nextSeq(): string {
  seq += 1
  return String(seq)
}

function buildTask(): Task {
  return {
    id: 7,
    type: 'IMPORT',
    title: '导入任务',
    currentStep: flow.step,
    status: 'ACTIVE',
    settingsJson: '{"importMode":"MERGE"}',
    version: '1',
    items: flow.selectedCodes.map((defCode, index) => ({
      id: index + 1,
      taskId: 7,
      defCode,
      sortOrder: index,
      status: 'PENDING'
    }))
  }
}

function makeJob(id: number, jobType: Job['jobType'], status: Job['status'] = 'RUNNING'): Job {
  return {
    id,
    taskId: 7,
    jobType,
    status,
    progress: 0,
    total: 0,
    errorCount: 0,
    warningCount: 0,
    items: []
  }
}

function emptyPage() {
  return {content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true}
}

function selectionFormArgs(defaults: string[]): string {
  return JSON.stringify({
    form: {
      purpose: 'SELECT_DEFINITIONS',
      title: '选择要导入的配置项',
      fields: [{
        key: 'defCodes',
        label: '配置项',
        type: 'multi_select',
        required: true,
        options: [
          {value: 'CURRENCY', label: '币种'},
          {value: 'COUNTRY', label: '国家'}
        ],
        defaultValue: defaults
      }]
    }
  })
}

function findToolPartOf(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | undefined {
  return store.messages
      .flatMap((message) => message.parts)
      .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
}

function wizardState(wrapper: VueWrapper): { stepIndex: number; checkJob: Job | null } {
  return (wrapper.vm as unknown as {$: {setupState: {stepIndex: number; checkJob: Job | null}}}).$.setupState
}

async function waitUntil(cond: () => boolean, timeoutMs = 4000): Promise<void> {
  const start = Date.now()
  for (;;) {
    await flushPromises()
    if (cond()) {
      return
    }
    if (Date.now() - start > timeoutMs) {
      throw new Error(`waitUntil timeout after ${timeoutMs}ms`)
    }
    await new Promise((resolve) => setTimeout(resolve, 10))
  }
}

function submitValuesOf(call: unknown): {defCodes: string[]} {
  const body = call as {result?: string}
  const parsed = JSON.parse(String(body.result ?? '{}')) as {defCodes?: unknown}
  return {defCodes: Array.isArray(parsed.defCodes) ? parsed.defCodes.map((code) => String(code)) : []}
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  document.body.innerHTML = ''
  resetAiTestState()
  setActivePinia(createPinia())
  vi.clearAllMocks()
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  seq = 0
  flow = {
    selectedCodes: [],
    uploaded: [],
    step: 'UPLOAD',
    createArgs: {},
    selectionDefaults: []
  }
  routeState.route.query = {}
  routeState.push.mockImplementation(async (target: {name?: string; query?: Record<string, string>}) => {
    if (target?.name === 'importWizard' && target.query !== undefined) {
      routeState.route.query = {...target.query}
    }
    return undefined
  })
  routeState.replace.mockImplementation(async (target: {name?: string; query?: Record<string, string>}) => {
    if (target?.name === 'importWizard' && target.query !== undefined) {
      routeState.route.query = {...target.query}
    }
    return undefined
  })
  api.health.mockResolvedValue({available: true})
  api.history.mockResolvedValue({messages: []})
  api.chat.mockResolvedValue(undefined)
  api.confirm.mockImplementation(async (request: {toolCallId?: string}) => ({
    accepted: true,
    duplicate: false,
    runId: 'run-import',
    toolCallId: request?.toolCallId ?? '',
    status: 'APPROVED',
    approved: true,
    executed: true
  }))
  api.frontendToolResult.mockResolvedValue({
    accepted: true, duplicate: false, runId: 'run-import', toolCallId: '', status: 'APPROVED', executed: true
  })
  watchState.watchJob.mockReset()
  watchState.watchJob.mockImplementation(() => vi.fn())
  tasks.listDefinitions.mockResolvedValue(DEFS)
  tasks.listTasks.mockResolvedValue({...emptyPage(), totalPages: 0})
  tasks.listJobs.mockResolvedValue([])
  tasks.getIssues.mockResolvedValue(emptyPage())
  tasks.getDiff.mockResolvedValue({items: []})
  tasks.getDiffRows.mockResolvedValue(emptyPage())
  tasks.listReviewers.mockResolvedValue([])
  tasks.downloadTemplates.mockResolvedValue(new Blob(['tpl']))
  tasks.getTask.mockImplementation(async () => buildTask())
  tasks.getFiles.mockImplementation(async () => [...flow.uploaded])
  tasks.getJob.mockResolvedValue(makeJob(88, 'PRECHECK', 'RUNNING'))
  tasks.uploadToFileStorage.mockImplementation(async (file: File) => {
    const base = file.name.replace(/\.xlsx$/i, '')
    return `upload-${base}`
  })
  tasks.uploadFile.mockImplementation(async (_taskId: number | string, file: File, defCodes: readonly string[]) => {
    const base = file.name.replace(/\.xlsx$/i, '')
    if (!defCodes.includes(base)) {
      return {matchedFiles: [], unmatchedFiles: [file.name], count: 0}
    }
    const existing = flow.uploaded.find((item) => item.defCode === base && item.fileType === 'UPLOAD')
    if (existing === undefined) {
      flow.uploaded.push({
        id: flow.uploaded.length + 1,
        taskId: 7,
        defCode: base,
        fileType: 'UPLOAD',
        fileName: file.name,
        storageKey: `storage-${base}`,
        uploadFileId: `upload-${base}`
      })
    }
    return {
      defCode: base,
      fileName: file.name,
      fileId: `upload-${base}`,
      matchedFiles: [{defCode: base, fileName: file.name}],
      count: 1
    }
  })
  installIdentityFixture()
})

enableAutoUnmount(afterEach)

/**
 * 完整导入链：创建通用确认 → 导航 → 选择 → start_precheck 准备卡 → 同一 toolCallId 提交 →
 * PENDING + createdJobId 收尾。knownDefaults=true 表示创建时已点名配置（只选已知）；
 * false 表示未指定配置（后端表单默认全选）。
 */
async function runFullImportFlow(knownDefaults: boolean): Promise<{
  wrapper: VueWrapper
  wizardWrapper: VueWrapper
  store: ReturnType<typeof useAiStore>
  defaults: string[]
}> {
  const defaults = knownDefaults ? ['CURRENCY'] : ['CURRENCY', 'COUNTRY']
  flow.selectionDefaults = defaults
  flow.createArgs = knownDefaults
    ? {taskType: 'IMPORT', title: '导入任务', defCodes: ['CURRENCY']}
    : {taskType: 'IMPORT', title: '导入任务'}
  const createPreflight = knownDefaults
    ? {...IMPORT_PREFLIGHT, configSummary: 'CURRENCY（币种）'}
    : IMPORT_PREFLIGHT

  const store = useAiStore()
  const workspace = useWorkspaceStore()
  store.historyLoaded = true
  store.sessionId = 'sess-import-e2e'
  store.activeRunId = 'run-import'
  store.messages = [{
    id: 'm-flow',
    role: 'assistant',
    content: '',
    parts: [],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: false
  }]
  const wrapper = mount(AiPanel, {
    attachTo: document.body,
    global: {plugins: [ElementPlus]}
  })
  const wizardWrapper = mount(ImportWizardView, {
    attachTo: document.body,
    global: {plugins: [ElementPlus]}
  })
  await flushPromises()

  // ① 创建导入任务：复用通用确认卡（无第二套确认 UI、尚无准备卡）
  store.handleFrame({
    type: 'confirm_request',
    toolCallId: 'create-1',
    name: 'create_task',
    args: JSON.stringify(flow.createArgs),
    preflight: createPreflight,
    runId: 'run-import',
    seq: nextSeq()
  } as never)
  await flushPromises()
  expect(wrapper.get('[data-testid="card-title-create-1"]').text()).toBe('创建任务')
  expect(wrapper.find('[data-testid="gate-consequence"]').exists()).toBe(false)
  const createRows = wrapper.get('[data-testid="gate-rows"]').text()
  expect((createRows.match(/任务类型/g) ?? []).length).toBe(1)
  expect(createRows).toContain('导入配置')
  expect(createRows).toContain('配置项')
  expect(createRows).not.toContain('任务名称')
  expect(createRows).not.toContain('导入任务')
  expect(createRows).not.toContain('筛选条件')
  if (knownDefaults) {
    expect(createRows).toContain('CURRENCY')
  } else {
    expect(createRows).toContain('暂未确定')
  }
  expect(wrapper.find('[data-testid="import-prepare-card"]').exists()).toBe(false)
  expect(workspace.step).toBeNull()
  // 通用确认卡批准（同一个 toolCallId）
  const approve = wrapper.findAll('[data-testid="gate-actions"] button').at(-1)
  expect(approve).toBeDefined()
  expect(store.isBusinessWriteBlocked).toBe(false)
  expect(store.sessionExpiryState).not.toBe('expired')
  expect(store.gateSubmissionOf('create-1')).toBeNull()
  expect(approve!.attributes('disabled')).toBeUndefined()
  await approve!.trigger('click')
  await flushPromises()
  expect(store.gateSubmissions['create-1']).toBeDefined()
  await waitUntil(() => api.confirm.mock.calls.length === 1)
  expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({toolCallId: 'create-1', approved: true})
  store.handleFrame({
    type: 'confirm_decision',
    toolCallId: 'create-1',
    name: 'create_task',
    decision: 'approve',
    status: 'APPROVED',
    runId: 'run-import',
    seq: nextSeq()
  })
  store.handleFrame({
    type: 'tool_result',
    toolCallId: 'create-1',
    name: 'create_task',
    kind: 'CONFIRM',
    executed: true,
    outcome: 'ok',
    result: '已创建导入任务 #7（标题：导入任务）。请调用 navigate_to(page="import", taskId=7)。',
    target: {taskId: '7', type: 'IMPORT', title: '导入任务'},
    runId: 'run-import',
    seq: nextSeq()
  } as never)
  await flushPromises()
  expect(findToolPartOf(store, 'create-1')).toMatchObject({status: 'succeeded'})

  // ② IMPORT 导航：navigate_to(page=import, taskId=7) 经前端工具 → 绑定导入向导
  store.handleFrame({
    type: 'frontend_tool_request',
    toolCallId: 'nav-1',
    name: 'navigate_to',
    args: JSON.stringify({page: 'import', taskId: 7}),
    timeoutSeconds: 120,
    runId: 'run-import',
    seq: nextSeq()
  } as never)
  await waitUntil(() => api.frontendToolResult.mock.calls.length === 1)
  expect(routeState.push).toHaveBeenCalledWith({name: 'importWizard', query: {taskId: '7'}})
  await waitUntil(() => workspace.pageId === 'import' && workspace.taskId === '7')
  expect(workspace.taskType).toBe('IMPORT')
  expect(workspace.step).toBe('UPLOAD')
  expect(wizardState(wizardWrapper).stepIndex).toBe(0)
  expect(String(api.frontendToolResult.mock.calls[0]?.[0]?.result ?? '')).toContain('已打开任务 #7')
  // 无 EXPORT 筛选、无筛选卡
  expect(routeState.push).not.toHaveBeenCalledWith(expect.objectContaining({name: 'exportWizard'}))

  // ③ 选择配置项：FormRenderer/DefSelector + SELECT_DEFINITIONS（后端表单默认值）
  store.handleFrame({
    type: 'frontend_tool_request',
    toolCallId: 'gf-sel-1',
    name: 'generative_form',
    args: selectionFormArgs(defaults),
    timeoutSeconds: 120,
    runId: 'run-import',
    seq: nextSeq()
  } as never)
  await flushPromises()
  await waitUntil(() => wrapper.findComponent({name: 'DefSelector'}).exists())
  expect(wrapper.get('[data-testid="card-title-gf-sel-1"]').text()).toBe('选择配置项')
  expect(wrapper.get('[data-testid="gf-full-title"]').text()).toBe('选择要导入的配置项')
  const selector = wrapper.findComponent({name: 'DefSelector'})
  expect(selector.props('modelValue')).toEqual(defaults)
  // 提交前后端持久化选择（权威任务条目）
  flow.selectedCodes = [...defaults]
  await wrapper.get('[data-testid="gf-submit"]').trigger('click')
  await waitUntil(() => api.frontendToolResult.mock.calls.length === 2)
  expect(submitValuesOf(api.frontendToolResult.mock.calls[1]?.[0]).defCodes).toEqual(defaults)
  await waitUntil(() => workspace.selectionInitialized === true)
  expect(workspace.selectedDefs).toEqual(defaults)
  expect(workspace.step).toBe('UPLOAD')
  expect(wizardState(wizardWrapper).stepIndex).toBe(0)
  expect(tasks.selectDefs).not.toHaveBeenCalled()

  // ④ 宿主 start_precheck 准备卡：最小契约 param（仅 taskId；defCodes 由任务条目权威读取）
  store.handleFrame({
    type: 'confirm_request',
    toolCallId: 'precheck-1',
    name: 'start_precheck',
    args: JSON.stringify({taskId: '7'}),
    runId: 'run-import',
    seq: nextSeq()
  } as never)
  await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())
  expect(wrapper.get('[data-testid="card-title-precheck-1"]').text()).toBe('上传配置并开始预检')
  // 专用卡面替代通用卡：start_precheck 自身不渲染 hitl-gate/gate-rows/gate-actions，
  // 且此刻全屏不存在第二张通用确认卡（create_task 已结算为只读）
  expect(wrapper.find('[data-testid="card-title-precheck-1"]').element.closest('article')
      ?.querySelector('[data-testid="hitl-gate"]')).toBeNull()
  expect(wrapper.findAll('[data-testid="hitl-gate"]')).toHaveLength(0)
  expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
  expect(wrapper.find('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
  // 选择文件只暂存本地：不触发上传/对账（EXCEL：单配置 single / 多配置 multiple）
  const input = wrapper.get('[data-testid="import-prepare-file"]')
  const picked = defaults.map((code) => new File(['x'], `${code}.xlsx`))
  expect((input.element as HTMLInputElement).multiple).toBe(defaults.length > 1)
  const filesCallsBeforePick = tasks.getFiles.mock.calls.length
  Object.defineProperty(input.element, 'files', {value: picked, configurable: true})
  await input.trigger('change')
  await flushPromises()
  expect(tasks.uploadFile).not.toHaveBeenCalled()
  expect(tasks.getFiles.mock.calls.length).toBe(filesCallsBeforePick)
  expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(defaults.length)
  expect(wrapper.get('[data-testid="import-prepare-count"]').text()).toBe(`${defaults.length}/${defaults.length}`)
  expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeUndefined()

  // ⑤ 提交只上传通用临时 fileId，候选携带 attempt+临时引用（不含 serverFiles），再走同一 toolCallId 确认
  const acceptedSubmission = {
    mode: 'EXCEL',
    defCodes: defaults,
    files: defaults.map((code) => ({
      uploadFileId: `upload-${code}`,
      fileName: `${code}.xlsx`,
      size: 1,
      type: 'xlsx',
      coveredDefCodes: [code]
    })),
    serverFiles: defaults.map((code) => ({
      defCode: code,
      fileName: `${code}.xlsx`,
      fileType: 'UPLOAD',
      storageKey: `storage-${code}`
    }))
  }
  api.runsCurrent.mockResolvedValue({
    found: true,
    runId: 'run-import',
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [{
      toolCallId: 'precheck-1',
      entryStatus: 'APPROVED',
      kind: 'CONFIRM',
      name: 'start_precheck',
      arguments: JSON.stringify({taskId: '7'}),
      preflight: {target: {taskId: '7'}, submission: acceptedSubmission}
    }],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '2'
  } as never)
  const getFilesCallsBeforeSubmit = tasks.getFiles.mock.calls.length
  await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
  await waitUntil(() => api.confirm.mock.calls.length === 2)
  await waitUntil(() => tasks.uploadToFileStorage.mock.calls.length === defaults.length)
  expect(tasks.uploadFile).not.toHaveBeenCalled()
  expect(tasks.uploadToFileStorage).toHaveBeenCalledTimes(defaults.length)
  expect(tasks.getFiles.mock.calls.length).toBe(getFilesCallsBeforeSubmit)
  expect(api.confirm.mock.calls[1]?.[0]).toMatchObject({toolCallId: 'precheck-1', approved: true})
  expect(api.confirm.mock.calls[1]?.[0]?.input).toBeUndefined()
  const importSubmission = api.confirm.mock.calls[1]?.[0]?.importSubmission as Record<string, unknown> & {
    files: Array<{uploadFileId?: string; coveredDefCodes?: string[]}>
  } | undefined
  expect(importSubmission).toMatchObject({mode: 'EXCEL', defCodes: defaults, attempt: expect.any(String)})
  expect(importSubmission).not.toHaveProperty('serverFiles')
  expect(importSubmission?.files).toHaveLength(defaults.length)
  expect(importSubmission?.files.every((file) => typeof file.uploadFileId === 'string' && file.uploadFileId !== '')).toBe(true)

  // ⑥ 后端受理快照 PENDING + createdJobId（88）→ START_JOB_SYNC → import.syncJob
  store.handleFrame({
    type: 'confirm_decision',
    toolCallId: 'precheck-1',
    name: 'start_precheck',
    decision: 'approve',
    status: 'APPROVED',
    runId: 'run-import',
    seq: nextSeq()
  })
  store.handleFrame({
    type: 'tool_result',
    toolCallId: 'precheck-1',
    name: 'start_precheck',
    kind: 'CONFIRM',
    executed: true,
    outcome: 'ok',
    result: '已受理预检启动，作业 #88 状态 PENDING。请直接结束本轮，不要轮询。',
    target: {taskId: '7', jobId: '88', status: 'PENDING'},
    runId: 'run-import',
    seq: nextSeq()
  } as never)
  flow.step = 'PRECHECK'
  await waitUntil(() => workspace.step === 'PRECHECK' && wizardState(wizardWrapper).stepIndex === 1)
  expect(wizardState(wizardWrapper).checkJob?.id).toBe(88)
  expect(watchState.watchJob).toHaveBeenCalledTimes(1)
  expect(watchState.watchJob.mock.calls[0]?.[0]).toMatchObject({taskId: '7', jobId: '88'})

  return {wrapper, wizardWrapper, store, defaults}
}

describe('AI 导入配置完整链路（创建→导航→选择→准备卡→提交→PENDING+jobId）', () => {
  it('已知配置：默认只选已知配置；全链收尾于 PENDING+jobId，无轮询/无第二张确认卡/无后续自动推进', async () => {
    const {wrapper, wizardWrapper, store, defaults} = await runFullImportFlow(true)
    const workspace = useWorkspaceStore()

    // 终态与步骤：PRECHECK（不自动推进到 REVIEW/PUBLISH）
    expect(workspace.step).toBe('PRECHECK')
    expect(wizardState(wizardWrapper).stepIndex).toBe(1)
    expect(tasks.goToStep).not.toHaveBeenCalled()
    expect(tasks.createJob).not.toHaveBeenCalled()
    expect(tasks.listReviewers).not.toHaveBeenCalled()
    expect(tasks.assignReviewer).not.toHaveBeenCalled()
    expect(tasks.rejectReview).not.toHaveBeenCalled()
    expect(tasks.approveReview).not.toHaveBeenCalled()

    // 无状态轮询：AI 侧不调用 chat / 不查作业状态 / 不拉任务列表；页面 watcher 只登记一次
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.runsCurrent).toHaveBeenCalledTimes(1)
    expect(tasks.listTasks).not.toHaveBeenCalled()
    expect(tasks.getJob).toHaveBeenCalledTimes(1)
    expect(watchState.watchJob).toHaveBeenCalledTimes(1)
    const parts = store.messages.flatMap((message) => message.parts)
    expect(parts.some((part) => part.kind === 'tool' && part.name === 'check_job_status')).toBe(false)
    expect(parts.some((part) => part.kind === 'tool' && part.name === 'get_workspace_state')).toBe(false)

    // 无第二张通用确认卡：两次确认只有 create_task 与 start_precheck 各一次；收尾后原卡只读保留
    expect(api.confirm).toHaveBeenCalledTimes(2)
    const precheck = findToolPartOf(store, 'precheck-1')
    expect(precheck).toMatchObject({status: 'succeeded', target: {taskId: '7', jobId: '88', status: 'PENDING'}})
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    const readonlyCard = wrapper.get('[data-testid="import-prepare-readonly"]')
    expect(readonlyCard.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(defaults.length)
    expect(readonlyCard.text()).toContain('已上传')
    expect(readonlyCard.text()).toContain(`${defaults[0]}.xlsx`)
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-choose"]').attributes('disabled')).toBeDefined()
    expect((wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement).disabled).toBe(true)
    expect((wrapper.get('[data-testid="import-prepare-mode-EXCEL"]').element as HTMLInputElement).disabled).toBe(true)
    expect(readonlyCard.findAll('[data-testid="import-prepare-remove"]').every((button) => button.attributes('disabled') !== undefined)).toBe(true)
    // 选择卡只提交一次、导航工具回灌一次
    expect(api.frontendToolResult).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="gf-form-selection"]').exists()).toBe(false)
  })

  it('未明确配置：默认全选；同一全链收尾且步骤/无轮询断言一致', async () => {
    const {wrapper, wizardWrapper, store, defaults} = await runFullImportFlow(false)
    expect(defaults).toEqual(['CURRENCY', 'COUNTRY'])
    const workspace = useWorkspaceStore()
    expect(workspace.selectedDefs).toEqual(['CURRENCY', 'COUNTRY'])
    expect(workspace.step).toBe('PRECHECK')
    expect(wizardState(wizardWrapper).stepIndex).toBe(1)
    expect(api.confirm).toHaveBeenCalledTimes(2)
    expect(tasks.selectDefs).not.toHaveBeenCalled()
    expect(tasks.goToStep).not.toHaveBeenCalled()
    expect(tasks.createJob).not.toHaveBeenCalled()
    expect(api.chat).not.toHaveBeenCalled()
    expect(tasks.listTasks).not.toHaveBeenCalled()
    expect(tasks.getJob).toHaveBeenCalledTimes(1)
    expect(watchState.watchJob).toHaveBeenCalledTimes(1)
    expect(findToolPartOf(store, 'precheck-1')).toMatchObject({status: 'succeeded'})
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    const readonlyCard = wrapper.get('[data-testid="import-prepare-readonly"]')
    expect(readonlyCard.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(defaults.length)
    expect(readonlyCard.text()).toContain('已上传')
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(2)
  })
})

describe('start_precheck 准备卡取消操作', () => {
  it('点击取消对同一 toolCallId 走 decide(false) → ai.confirm(approved=false)，不上传/不提交', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    store.historyLoaded = true
    store.sessionId = 'sess-import-e2e'
    store.activeRunId = 'run-import'
    store.messages = [{
      id: 'm-cancel',
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'precheck-cancel',
      name: 'start_precheck',
      args: JSON.stringify({taskId: '7'}),
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())

    await wrapper.get('[data-testid="import-prepare-cancel"]').trigger('click')
    await waitUntil(() => api.confirm.mock.calls.length === 1)

    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({toolCallId: 'precheck-cancel', approved: false})
    expect(tasks.uploadFile).not.toHaveBeenCalled()
    expect(tasks.downloadTemplates).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('切到别的任务后旧卡取消仍走 decide(false)：无 stale、不保存业务值', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    store.historyLoaded = true
    store.sessionId = 'sess-import-e2e'
    store.activeRunId = 'run-import'
    store.messages = [{
      id: 'm-cancel-inactive',
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'precheck-cancel-inactive',
      name: 'start_precheck',
      args: JSON.stringify({taskId: '7'}),
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())

    // 工作区切到别的任务：旧卡不再进入 stale 或禁用，取消仍按同一 toolCallId 走 decide(false)
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99'})
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
    const cancelButton = wrapper.get('[data-testid="import-prepare-cancel"]')
    expect(cancelButton.attributes('disabled')).toBeUndefined()
    await cancelButton.trigger('click')
    await waitUntil(() => api.confirm.mock.calls.length === 1)
    await flushPromises()

    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({toolCallId: 'precheck-cancel-inactive', approved: false})
    expect(tasks.uploadFile).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    const part = findToolPartOf(store, 'precheck-cancel-inactive')
    expect(part).toMatchObject({status: 'rejected', decision: 'rejected'})
    expect(part?.submittedValues).toBeUndefined()
  })
})

describe('start_precheck suspended 首帧闪卡修复与普通确认卡负向回归', () => {
  function suspendedPanel(store: ReturnType<typeof useAiStore>, messageId: string): void {
    store.historyLoaded = true
    store.sessionId = `sess-${messageId}`
    store.activeRunId = 'run-import'
    store.messages = [{
      id: messageId,
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
  }

  it('仅 suspended 的 start_precheck 直接 ImportPrepareCard，不出现 hitl-gate/拒绝批准；confirm_request 后不重复、不切回', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    suspendedPanel(store, 'm-import-suspended')
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()
    const args = JSON.stringify({taskId: '7'})

    store.handleFrame({
      type: 'suspended',
      runId: 'run-import',
      seq: nextSeq(),
      toolCalls: [{
        toolCallId: 'precheck-suspended',
        name: 'start_precheck',
        type: 'function',
        kind: 'CONFIRM',
        arguments: args,
        status: 'PENDING',
        executed: false
      }]
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    const title = wrapper.get('[data-testid="card-title-precheck-suspended"]')
    expect(title.text()).toBe('上传配置并开始预检')
    const cardText = title.element.closest('article')?.textContent ?? ''
    expect(cardText).not.toContain('拒绝')
    expect(cardText).not.toContain('批准')
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    const before = findToolPartOf(store, 'precheck-suspended')
    expect(before?.args).toBe(args)

    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'precheck-suspended',
      name: 'start_precheck',
      args,
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await flushPromises()

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="card-title-precheck-suspended"]').text()).toBe('上传配置并开始预检')
    const after = store.messages
      .flatMap((item) => item.parts)
      .filter((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === 'precheck-suspended')
    expect(after).toHaveLength(1)
    expect(after[0]?.seg).toBe(before?.seg)
    expect(after[0]?.args).toBe(args)
  })

  it('普通 create_task CONFIRM 首帧仍为 hitl 卡，不误入导入准备卡或导出筛选卡', async () => {
    const store = useAiStore()
    suspendedPanel(store, 'm-create-suspended')
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()
    const args = JSON.stringify({taskType: 'EXPORT', title: '导出任务', defCodes: []})

    store.handleFrame({
      type: 'suspended',
      runId: 'run-import',
      seq: nextSeq(),
      toolCalls: [{
        toolCallId: 'create-suspended',
        name: 'create_task',
        type: 'function',
        kind: 'CONFIRM',
        arguments: args,
        status: 'PENDING',
        executed: false
      }]
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="hitl-gate"]').exists())

    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="gate-actions"]').text()).toContain('拒绝')
    expect(wrapper.get('[data-testid="gate-actions"]').text()).toContain('批准')
    expect(findToolPartOf(store, 'create-suspended')?.args).toBe(args)

    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'create-suspended',
      name: 'create_task',
      args,
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await flushPromises()

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(false)
  })
})

describe('start_precheck 确认失败真实宿主链路（AiPanel → decide → ai.confirm）', () => {
  const failureCases = [
    {
      status: 400,
      code: 'BAD_REQUEST',
      body: {success: false, code: 'BAD_REQUEST', message: '预检启动失败：上传文件校验不一致'},
      detail: '预检启动失败：上传文件校验不一致'
    },
    {
      status: 409,
      code: 'PRECHECK_STALE',
      body: {success: false, code: 'PRECHECK_STALE', detail: '预检事实已过期，请刷新后重试'},
      detail: '预检事实已过期，请刷新后重试'
    }
  ] as const

  it.each(failureCases)('确认 API $status 失败：全局错误条展示后端安全详情，卡片仍可编辑且未进入已提交', async (failure) => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    const toolCallId = `precheck-fail-${failure.status}`
    flow.selectedCodes = ['COUNTRY']
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    store.historyLoaded = true
    store.sessionId = `sess-confirm-fail-${failure.status}`
    store.activeRunId = 'run-import'
    store.messages = [{
      id: `m-confirm-fail-${failure.status}`,
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()

    store.handleFrame({
      type: 'confirm_request',
      toolCallId,
      name: 'start_precheck',
      args: JSON.stringify({taskId: '7'}),
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())
    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', {value: [new File(['x'], 'COUNTRY.xlsx')], configurable: true})
    await input.trigger('change')
    await flushPromises()

    api.confirm.mockRejectedValueOnce(new ApiError('confirm failed', failure.status, failure.code, failure.body))
    await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
    await waitUntil(() => api.confirm.mock.calls.length === 1)
    await flushPromises()
    await flushPromises()

    expect(wrapper.get('[data-testid="import-prepare-error"]').text()).toBe(failure.detail)
    const submit = wrapper.get('[data-testid="import-prepare-submit"]')
    expect(submit.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="import-prepare-cancel"]').attributes('disabled')).toBeUndefined()
    expect(findToolPartOf(store, toolCallId)).toMatchObject({status: 'pending', requiresAction: true})
    expect(store.gateSubmissionOf(toolCallId)).toBeNull()
  })
})

describe('start_precheck 候选缺失/非法：不静默省略 importSubmission', () => {
  it('缺/坏候选直接本地失败：不发送 /api/ai/confirm，卡片保持待决可重试', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-import-invalid-candidate'
    store.activeRunId = 'run-import'
    store.messages = [{
      id: 'm-invalid-candidate',
      role: 'assistant',
      content: '',
      parts: [{
        kind: 'tool',
        seg: 0,
        toolCallId: 'precheck-invalid',
        name: 'start_precheck',
        kind2: 'CONFIRM',
        status: 'pending',
        args: JSON.stringify({taskId: '7'}),
        requiresAction: true
      }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]

    await store.confirm(true, undefined, 'precheck-invalid',
      {attempt: 'bad attempt!', mode: 'EXCEL', defCodes: [], files: []})

    expect(api.confirm).not.toHaveBeenCalled()
    const part = findToolPartOf(store, 'precheck-invalid')
    expect(part).toMatchObject({status: 'pending', requiresAction: true})
    expect(part?.submittedValues).toBeUndefined()
    expect(store.gateSubmissionOf('precheck-invalid')).toBeNull()
  })
})

describe('start_precheck 浏览器未知：保留原交互卡实例、localFiles 与配置', () => {
  it('真实点击提交遇到网络未知：原交互卡与本地文件保留、无标签禁用；权威 PENDING 恢复可编辑；真取消清理', async () => {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    const toolCallId = 'precheck-unknown-1'
    flow.selectedCodes = ['CURRENCY']
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    store.historyLoaded = true
    store.sessionId = 'sess-precheck-unknown'
    store.activeRunId = 'run-import'
    store.messages = [{
      id: 'm-precheck-unknown',
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()
    store.handleFrame({
      type: 'confirm_request',
      toolCallId,
      name: 'start_precheck',
      args: JSON.stringify({taskId: '7'}),
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-file"]').exists()
      && !(wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement).disabled)

    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', {
      value: [new File(['x'], 'CURRENCY.xlsx')], configurable: true
    })
    await input.trigger('change')
    await flushPromises()
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('CURRENCY.xlsx')

    api.confirm.mockRejectedValueOnce(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))
    await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
    await waitUntil(() => findToolPartOf(store, toolCallId)?.status === 'unknown')
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(findToolPartOf(store, toolCallId)).toMatchObject({
      status: 'unknown', decision: undefined, submittedValues: undefined, requiresAction: false
    })
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-badge-${toolCallId}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="card-status-${toolCallId}"]`).exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('CURRENCY.xlsx')
    expect(wrapper.get('[data-testid="import-prepare-count"]').text()).toContain('1')
    expect(wrapper.get('[data-testid="import-prepare-choose"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="import-prepare-cancel"]').attributes('disabled')).toBeDefined()
    expect((wrapper.get('[data-testid="import-prepare-mode-EXCEL"]').element as HTMLInputElement).disabled).toBe(true)

    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-import',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId,
        entryStatus: 'PENDING',
        kind: 'CONFIRM',
        name: 'start_precheck',
        arguments: JSON.stringify({taskId: '7'}),
        req: true
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      archiveMaxSeq: '2'
    } as never)
    await store.syncGateFromAuthority(toolCallId)
    await flushPromises()

    expect(findToolPartOf(store, toolCallId)).toMatchObject({status: 'pending', requiresAction: true})
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('CURRENCY.xlsx')
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeUndefined()
    expect((wrapper.get('[data-testid="import-prepare-mode-EXCEL"]').element as HTMLInputElement).disabled).toBe(false)

    // 真实取消：清理本地文件并保持只读原卡
    flow.uploaded = []
    api.confirm.mockResolvedValue({})
    await wrapper.get('[data-testid="import-prepare-cancel"]').trigger('click')
    await waitUntil(() => findToolPartOf(store, toolCallId)?.status === 'rejected')
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(0)
  })
})

describe('Task 2 · 导入卡临时引用、未受理/取消/停止边界', () => {
  async function mountPendingPrecheck(toolCallId: string, sessionId: string) {
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7})
    store.historyLoaded = true
    store.sessionId = sessionId
    store.activeRunId = 'run-import'
    store.messages = [{
      id: `m-${toolCallId}`,
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
    const wrapper = mount(AiPanel, {attachTo: document.body, global: {plugins: [ElementPlus]}})
    await flushPromises()
    store.handleFrame({
      type: 'confirm_request',
      toolCallId,
      name: 'start_precheck',
      args: JSON.stringify({taskId: '7'}),
      runId: 'run-import',
      seq: nextSeq()
    } as never)
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-card"]').exists())
    await waitUntil(() => wrapper.find('[data-testid="import-prepare-file"]').exists()
      && !(wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement).disabled)
    return {store, wrapper}
  }

  it('400 未受理保持 pending+requiresAction+SUSPENDED、不写 submittedValues；重试沿用同一 attempt', async () => {
    flow.selectedCodes = ['COUNTRY']
    const toolCallId = 'precheck-task2-400'
    const {store, wrapper} = await mountPendingPrecheck(toolCallId, 'sess-task2-400')
    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', {value: [new File(['x'], 'COUNTRY.xlsx')], configurable: true})
    await input.trigger('change')
    await flushPromises()

    api.confirm.mockRejectedValueOnce(new ApiError('confirm failed', 400, 'BAD_REQUEST',
      {message: '临时上传校验失败'}))
    await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
    await waitUntil(() => api.confirm.mock.calls.length === 1)
    await flushPromises()
    await flushPromises()

    expect(store.suspended).toBe(true)
    expect(findToolPartOf(store, toolCallId)).toMatchObject({status: 'pending', requiresAction: true})
    expect(findToolPartOf(store, toolCallId)?.submittedValues).toBeUndefined()
    expect(store.gateSubmissionOf(toolCallId)).toBeNull()
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(wrapper.get('[data-testid="import-prepare-file-card"]').text()).toContain('COUNTRY.xlsx')
    const first = api.confirm.mock.calls[0]?.[0]?.importSubmission as
      {attempt: string; files: Array<{uploadFileId?: string}>; serverFiles?: unknown} | undefined
    expect(first?.attempt).toEqual(expect.any(String))
    expect(first).not.toHaveProperty('serverFiles')
    expect(first?.files).toHaveLength(1)
    expect(tasks.uploadFile).not.toHaveBeenCalled()

    api.confirm.mockResolvedValueOnce({
      accepted: true, duplicate: false, runId: 'run-import', toolCallId, status: 'APPROVED', approved: true
    } as never)
    await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
    await waitUntil(() => api.confirm.mock.calls.length === 2)
    await flushPromises()
    const second = api.confirm.mock.calls[1]?.[0]?.importSubmission as {attempt: string; files: Array<{uploadFileId?: string}>} | undefined
    expect(second?.attempt).toBe(first?.attempt)
    expect(second?.files).toHaveLength(1)
    expect(tasks.uploadFile).not.toHaveBeenCalled()
    expect(tasks.uploadToFileStorage).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('取消清理本地未提交草稿与临时引用，不写 submittedValues/不显示为权威值/零存储写入', async () => {
    flow.selectedCodes = ['COUNTRY']
    const toolCallId = 'precheck-task2-cancel'
    const sessionBefore = storageKeysOf(sessionStorage)
    const localBefore = storageKeysOf(localStorage)
    const {store, wrapper} = await mountPendingPrecheck(toolCallId, 'sess-task2-cancel')
    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', {value: [new File(['x'], 'COUNTRY.xlsx')], configurable: true})
    await input.trigger('change')
    await flushPromises()
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)

    api.confirm.mockResolvedValue({} as never)
    await wrapper.get('[data-testid="import-prepare-cancel"]').trigger('click')
    await waitUntil(() => findToolPartOf(store, toolCallId)?.status === 'rejected')
    await flushPromises()

    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({toolCallId, approved: false})
    expect(tasks.uploadFile).not.toHaveBeenCalled()
    expect(tasks.uploadToFileStorage).not.toHaveBeenCalled()
    expect(findToolPartOf(store, toolCallId)?.submittedValues).toBeUndefined()
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(0)
    expect(storageKeysOf(sessionStorage)
      .some((key) => /import|draft|prepare|precheck/i.test(key))).toBe(false)
    expect(storageKeysOf(localStorage)).toEqual(localBefore)
    expect(storageKeysOf(sessionStorage).filter((key) => !sessionBefore.includes(key)))
      .toEqual(['ai-tab-page-id'])
    wrapper.unmount()
  })

  it('停止清理本地未提交导入草稿与临时引用：卡收口取消、不写 submittedValues', async () => {
    flow.selectedCodes = ['COUNTRY']
    const toolCallId = 'precheck-task2-stop'
    const {store, wrapper} = await mountPendingPrecheck(toolCallId, 'sess-task2-stop')
    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', {value: [new File(['x'], 'COUNTRY.xlsx')], configurable: true})
    await input.trigger('change')
    await flushPromises()
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)

    api.cancel.mockResolvedValue({cancelled: true, alreadyCancelled: false} as never)
    store.loading = true
    await store.stop()
    await flushPromises()

    expect(findToolPartOf(store, toolCallId)).toMatchObject({status: 'cancelled'})
    expect(findToolPartOf(store, toolCallId)?.submittedValues).toBeUndefined()
    expect(wrapper.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(0)
    expect(tasks.uploadFile).not.toHaveBeenCalled()
    expect(tasks.uploadToFileStorage).not.toHaveBeenCalled()
    expect(storageKeysOf(sessionStorage)
      .some((key) => /import|draft|prepare|precheck/i.test(key))).toBe(false)
    wrapper.unmount()
  })
})

function storageKeysOf(storage: Storage): string[] {
  const keys: string[] = []
  for (let index = 0; index < storage.length; index += 1) {
    const key = storage.key(index)
    if (key !== null) {
      keys.push(key)
    }
  }
  return keys
}

describe('Task 2 清理 · 受理后权威快照恢复按会话/身份/轮次防写回', () => {
  it('runsCurrent await 后身份已切换：迟到响应不写回 submittedValues', async () => {
    const store = useAiStore()
    const toolCallId = 'precheck-refresh-stale-identity'
    store.historyLoaded = true
    store.sessionId = 'sess-refresh-stale'
    store.sessionIdentity = {tenantId: 7, userId: 71}
    store.activeRunId = 'run-refresh-stale'
    store.messages = [{
      id: 'm-refresh-stale',
      role: 'assistant',
      content: '',
      parts: [{
        kind: 'tool',
        seg: 0,
        toolCallId,
        name: 'start_precheck',
        kind2: 'CONFIRM',
        status: 'running',
        decision: 'approved',
        args: JSON.stringify({taskId: '7'}),
        requiresAction: false
      }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: false
    }]
    let resolveCurrent!: (value: unknown) => void
    api.runsCurrent.mockReturnValueOnce(new Promise((resolve) => {
      resolveCurrent = resolve
    }))
    const pending = store.refreshAcceptedImportSnapshot(toolCallId)
    store.sessionIdentity = {tenantId: 7, userId: 72}
    resolveCurrent({
      found: true,
      runId: 'run-refresh-stale',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId,
        entryStatus: 'APPROVED',
        kind: 'CONFIRM',
        name: 'start_precheck',
        arguments: JSON.stringify({taskId: '7'}),
        preflight: {
          target: {taskId: '7'},
          submission: {
            mode: 'EXCEL',
            defCodes: ['COUNTRY'],
            files: [{
              uploadFileId: 'temp-country',
              fileName: 'COUNTRY.xlsx',
              size: 1,
              type: 'xlsx',
              coveredDefCodes: ['COUNTRY']
            }],
            serverFiles: [{
              defCode: 'COUNTRY',
              fileName: 'COUNTRY.xlsx',
              fileType: 'UPLOAD',
              storageKey: 'storage-COUNTRY'
            }]
          }
        }
      }],
      unresolvedExternal: [],
      awaitingExternal: false,
      archiveMaxSeq: '2'
    })
    await flushPromises()
    await pending

    expect(findToolPartOf(store, toolCallId)?.submittedValues).toBeUndefined()
  })
})
