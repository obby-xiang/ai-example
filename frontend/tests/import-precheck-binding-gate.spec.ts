import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  setImportMode: vi.fn(),
  listDefinitions: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  getJob: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadFile: vi.fn(),
  downloadUploadFile: vi.fn(),
  saveUploadFile: vi.fn(),
  saveFile: vi.fn(),
  listReviewers: vi.fn(),
  assignReviewer: vi.fn(),
  rejectReview: vi.fn(),
  approveReview: vi.fn()
}))

const watchState = vi.hoisted(() => ({
  handlers: new Map<string, {
    onSnapshot?: (job: unknown) => void
    onFinal?: (job: unknown) => void | Promise<void>
  }>(),
  disposers: [] as Array<ReturnType<typeof vi.fn>>,
  watchJob: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId?: string } } }))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive: vueReactive } = await import('vue')
  routeHolder.route = vueReactive({ query: { taskId: '3' } })
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => ({ push: vi.fn(), replace: vi.fn(), resolve: vi.fn(() => ({ href: '/excel-editor' })) })
  }
})

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn(), alert: vi.fn() }
  }
})

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/review', () => ({
  reviewApi: {
    listReviewers: api.listReviewers,
    assignReviewer: api.assignReviewer,
    rejectReview: api.rejectReview,
    approveReview: api.approveReview
  }
}))
vi.mock('@/api/data', () => ({ dataApi: {} }))
vi.mock('@/utils/job-watch', () => ({
  watchJob: watchState.watchJob,
  JOB_FALLBACK_POLL_MS: 3000
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  downloadBlob: vi.fn()
}))
vi.mock('@/utils/confirm-irreversible', () => ({
  shouldConfirmIrreversible: vi.fn().mockResolvedValue(true),
  shouldConfirmPublishByMode: vi.fn().mockResolvedValue(true)
}))

import ElementPlus from 'element-plus'
import ImportWizardView from '@/views/ImportWizardView.vue'
import type { Job } from '@/types/job'
import type { Task, TaskFile } from '@/types/task'

const DEFS = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL' as const,
    description: '',
    sortOrder: 1,
    fields: [{ defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }]
  },
  {
    code: 'COUNTRY',
    name: '国家',
    level: 'COUNTRY' as const,
    description: '',
    sortOrder: 2,
    fields: [{ defCode: 'COUNTRY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }]
  }
]

const STORAGE_KEY_V1 = 'tasks/3/files/CURRENCY-v1.xlsx'
const STORAGE_KEY_V2 = 'tasks/3/files/CURRENCY-v2.xlsx'

function precheckResult(version: string | number = '1', storageKey = STORAGE_KEY_V1): string {
  return JSON.stringify({
    CURRENCY: {
      UPLOAD: {sha256: `sha-${version}`, size: 12, version, storageKey}
    }
  })
}

function file(overrides: Partial<TaskFile> = {}): TaskFile {
  return {
    taskId: 3,
    defCode: 'CURRENCY',
    fileType: 'UPLOAD',
    fileName: 'CURRENCY.xlsx',
    version: '1',
    storageKey: STORAGE_KEY_V1,
    ...overrides
  }
}

function importTask(overrides: Partial<Task> = {}): Task {
  return {
    id: 3,
    type: 'IMPORT',
    title: '导入任务',
    currentStep: 'PRECHECK',
    status: 'ACTIVE',
    settingsJson: '{"importMode":"MERGE"}',
    version: '1',
    items: [{id: 1, taskId: 3, defCode: 'CURRENCY', sortOrder: 0, status: 'CHECKED'}],
    ...overrides
  }
}

function makeJob(id: number, jobType: Job['jobType'], status: Job['status'] = 'RUNNING', overrides: Partial<Job> = {}): Job {
  return {
    id,
    taskId: 3,
    jobType,
    status,
    progress: 0,
    total: 0,
    errorCount: 0,
    warningCount: 0,
    items: [],
    ...overrides
  }
}

function completedRoundJobs(): Job[] {
  return [
    makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
    makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
  ]
}

interface WizardState extends Record<string, unknown> {
  stepIndex: number
  task: Task | null
  checkJob: Job | null
  importJob: Job | null
  precheckBindingState: string
  precheckBindingReason: string | null
  isPrecheckBindingFresh: boolean
  canEnterReviewStage: boolean
  canStartImport: boolean
  reviewDialogVisible: boolean
  goStep: (next: number) => Promise<{ok: boolean; reason?: string}>
  startCheck: () => Promise<void>
  startImport: () => Promise<void>
  uploadOne: (file: File) => Promise<string>
}

function stateOf(wrapper: VueWrapper): WizardState {
  return (wrapper.vm as unknown as { $: { setupState: WizardState } }).$.setupState
}

async function flushMany(times = 8): Promise<void> {
  for (let i = 0; i < times; i += 1) {
    await flushPromises()
  }
}

let wrapper: VueWrapper | null = null

async function mountWizard(task?: Task): Promise<VueWrapper> {
  if (task !== undefined) {
    api.getTask.mockResolvedValue(task)
  }
  const pinia = createPinia()
  setActivePinia(pinia)
  wrapper = mount(ImportWizardView, {
    attachTo: document.body,
    global: {plugins: [pinia, ElementPlus]}
  })
  await flushMany()
  return wrapper
}

async function focusWindow(): Promise<void> {
  window.dispatchEvent(new Event('focus'))
  await flushMany()
}

function taskWizardNextDisabled(view: VueWrapper): boolean {
  const wizard = view.findComponent({name: 'TaskWizard'})
  return Boolean(wizard.props('nextDisabled'))
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  routeHolder.route.query.taskId = '3'
  watchState.handlers.clear()
  watchState.disposers = []
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  watchState.watchJob.mockReset()
  watchState.watchJob.mockImplementation((options: {
    jobId: number | string
    onSnapshot?: (job: unknown) => void
    onFinal?: (job: unknown) => void | Promise<void>
  }) => {
    watchState.handlers.set(String(options.jobId), options)
    const dispose = vi.fn()
    watchState.disposers.push(dispose)
    return dispose
  })
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([file()])
  api.listJobs.mockResolvedValue(completedRoundJobs())
  api.getIssues.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.getDiff.mockResolvedValue({items: []})
  api.getDiffRows.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue(importTask())
  api.selectDefs.mockResolvedValue(importTask())
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({currentStep: step})))
  api.createJob.mockImplementation((_id: number | string, jobType: Job['jobType']) => Promise.resolve(
    jobType === 'PRECHECK' ? makeJob(21, 'PRECHECK', 'RUNNING') : makeJob(22, 'IMPORT', 'RUNNING')
  ))
  api.cancelJob.mockResolvedValue({})
  api.getJob.mockResolvedValue(makeJob(21, 'PRECHECK', 'RUNNING'))
  api.listReviewers.mockResolvedValue([])
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
  localStorage.clear()
})

describe('预检绑定门禁：初始 fresh 与失败关闭', () => {
  it('同轮预检+导入完成、文件版本/存储键/任务项与摘要一致 ⇒ fresh 且下一步可用', async () => {
    const view = await mountWizard()
    const state = stateOf(view)

    expect(api.getFiles).toHaveBeenCalledWith('3', expect.objectContaining({useTestIdentity: true}))
    expect(state.precheckBindingState).toBe('fresh')
    expect(state.precheckBindingReason).toBeNull()
    expect(state.isPrecheckBindingFresh).toBe(true)
    expect(state.canEnterReviewStage).toBe(true)
    expect(taskWizardNextDisabled(view)).toBe(false)
    expect(view.find('[data-testid="precheck-binding-stale"]').exists()).toBe(false)
  })

  it('预检完成但 resultJson 缺失或缺少版本/存储键 ⇒ stale fail-closed', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {errorCount: 0, resultJson: undefined, createdAt: '2026-12-20T02:01:00'}),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    const missingSummary = await mountWizard()
    expect(stateOf(missingSummary).precheckBindingState).toBe('stale')
    expect(stateOf(missingSummary).precheckBindingReason).toBe('summary-missing')
    expect(stateOf(missingSummary).canEnterReviewStage).toBe(false)

    wrapper?.unmount()
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 0,
        resultJson: JSON.stringify({CURRENCY: {UPLOAD: {version: '1'}}}),
        createdAt: '2026-12-20T02:01:00'
      }),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    const invalidSummary = await mountWizard()
    expect(stateOf(invalidSummary).precheckBindingState).toBe('stale')
    expect(stateOf(invalidSummary).precheckBindingReason).toBe('summary-invalid')
    expect(stateOf(invalidSummary).canEnterReviewStage).toBe(false)
  })

  it('文件缺少版本/存储键、缺文件或任务项集合与摘要不一致 ⇒ stale fail-closed', async () => {
    api.getFiles.mockResolvedValue([file({storageKey: undefined})])
    const metadataMissing = await mountWizard()
    expect(stateOf(metadataMissing).precheckBindingReason).toBe('file-metadata-missing')
    expect(stateOf(metadataMissing).canEnterReviewStage).toBe(false)

    wrapper?.unmount()
    api.getFiles.mockResolvedValue([])
    const fileMissing = await mountWizard()
    expect(stateOf(fileMissing).precheckBindingReason).toBe('file-missing')
    expect(stateOf(fileMissing).canEnterReviewStage).toBe(false)

    wrapper?.unmount()
    api.getTask.mockResolvedValue(importTask({
      items: [
        {id: 1, taskId: 3, defCode: 'CURRENCY', sortOrder: 0, status: 'CHECKED'},
        {id: 2, taskId: 3, defCode: 'COUNTRY', sortOrder: 1, status: 'CHECKED'}
      ]
    }))
    api.getFiles.mockResolvedValue([
      file(),
      file({defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx', storageKey: 'tasks/3/files/COUNTRY-v1.xlsx'})
    ])
    const itemsMismatch = await mountWizard()
    expect(stateOf(itemsMismatch).precheckBindingReason).toBe('items-mismatch')
    expect(stateOf(itemsMismatch).canEnterReviewStage).toBe(false)
  })

  it('预检作业失败或携带错误时不视为 fresh', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {errorCount: 1, resultJson: precheckResult()}),
      makeJob(12, 'IMPORT', 'COMPLETED')
    ])
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('job-not-passed')
    expect(state.canEnterReviewStage).toBe(false)
  })
})

describe('窗口聚焦/可见刷新：版本、存储键、任务项、刷新失败', () => {
  it('聚焦后文件版本变化 ⇒ stale、下一步禁用、goStep 被拒且不打开复核弹窗', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.precheckBindingState).toBe('fresh')

    api.getFiles.mockResolvedValue([file({version: '2', storageKey: STORAGE_KEY_V2})])
    await focusWindow()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('version-mismatch')
    expect(state.isPrecheckBindingFresh).toBe(false)
    expect(state.canEnterReviewStage).toBe(false)
    expect(state.canStartImport).toBe(false)
    expect(taskWizardNextDisabled(view)).toBe(true)
    expect(view.find('[data-testid="precheck-binding-stale"]').exists()).toBe(true)

    const blocked = await state.goStep(2)
    expect(blocked.ok).toBe(false)
    expect(state.stepIndex).toBe(1)
    expect(state.reviewDialogVisible).toBe(false)
  })

  it('聚焦后仅存储键变化（版本号相同）⇒ stale storage-key-mismatch', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.getFiles.mockResolvedValue([file({version: '1', storageKey: STORAGE_KEY_V2})])
    await focusWindow()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('storage-key-mismatch')
    expect(state.canEnterReviewStage).toBe(false)
  })

  it('仅 updatedAt 变化不改变版本/存储键 ⇒ 仍为 fresh', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.getFiles.mockResolvedValue([file({updatedAt: '2026-12-20T03:00:00'})])
    await focusWindow()

    expect(state.precheckBindingState).toBe('fresh')
    expect(state.precheckBindingReason).toBeNull()
  })

  it('页面重新可见（visibilitychange）同样触发刷新并捕获版本变化', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.getFiles.mockResolvedValue([file({version: '2', storageKey: STORAGE_KEY_V2})])
    document.dispatchEvent(new Event('visibilitychange'))
    await flushMany()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('version-mismatch')
  })

  it('聚焦时文件清单刷新失败 ⇒ fail-closed stale', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.getFiles.mockRejectedValueOnce(new Error('GET files 500'))
    await focusWindow()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('files-refresh-failed')
    expect(state.canEnterReviewStage).toBe(false)
    expect(state.canStartImport).toBe(false)
  })

  it('聚焦时最新作业刷新失败 ⇒ fail-closed stale', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.listJobs.mockRejectedValueOnce(new Error('GET jobs 500'))
    await focusWindow()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('jobs-refresh-failed')
    expect(state.canEnterReviewStage).toBe(false)
  })

  it('聚焦时任务详情刷新失败 ⇒ fail-closed stale', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.getTask.mockRejectedValueOnce(new Error('GET task 500'))
    await focusWindow()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('task-refresh-failed')
    expect(state.canEnterReviewStage).toBe(false)
  })

  it('聚焦后任务项集合变化 ⇒ stale items-mismatch', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.getTask.mockResolvedValue(importTask({
      items: [
        {id: 1, taskId: 3, defCode: 'CURRENCY', sortOrder: 0, status: 'CHECKED'},
        {id: 2, taskId: 3, defCode: 'COUNTRY', sortOrder: 1, status: 'CHECKED'}
      ]
    }))
    await focusWindow()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('items-mismatch')
    expect(state.canEnterReviewStage).toBe(false)
  })
})

describe('作业刷新时重拉文件与最新作业；预检期间编辑被捕获且阻断自动导入', () => {
  it('作业刷新（snapshot/final）重新拉取文件清单和最新作业', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'RUNNING', {createdAt: '2026-12-20T02:01:00'})
    ])
    const view = await mountWizard()
    const state = stateOf(view)
    const handler = watchState.handlers.get('11')
    expect(handler?.onSnapshot).toBeDefined()

    await flushMany()
    const filesCallsBefore = api.getFiles.mock.calls.length
    const jobsCallsBefore = api.listJobs.mock.calls.length
    api.getFiles.mockResolvedValue([file({version: '2', storageKey: STORAGE_KEY_V2})])

    handler!.onSnapshot!(makeJob(11, 'PRECHECK', 'RUNNING', {createdAt: '2026-12-20T02:01:00'}))
    await flushMany()

    expect(api.getFiles.mock.calls.length).toBeGreaterThan(filesCallsBefore)
    expect(api.listJobs.mock.calls.length).toBeGreaterThan(jobsCallsBefore)
    expect(state.precheckBindingState).toBe('stale')
  })

  it('预检运行期间文件版本变化：final 后 stale、禁用下一步且不自动启动 IMPORT；重检通过后恢复 fresh', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'RUNNING', {createdAt: '2026-12-20T02:01:00'})
    ])
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.precheckBindingState).toBe('stale')
    const handler11 = watchState.handlers.get('11')
    expect(handler11?.onFinal).toBeDefined()

    api.getFiles.mockResolvedValue([file({version: '2', storageKey: STORAGE_KEY_V2})])
    await handler11!.onFinal!(makeJob(11, 'PRECHECK', 'COMPLETED', {
      errorCount: 0,
      resultJson: precheckResult('1', STORAGE_KEY_V1),
      createdAt: '2026-12-20T02:01:00'
    }))
    await flushMany()

    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('version-mismatch')
    expect(state.canEnterReviewStage).toBe(false)
    expect(state.canStartImport).toBe(false)
    expect(api.createJob.mock.calls.some((call) => call[1] === 'IMPORT')).toBe(false)
    expect(view.find('[data-testid="precheck-binding-stale"]').exists()).toBe(true)

    await state.startCheck()
    await flushMany()
    expect(api.createJob).toHaveBeenCalledWith('3', 'PRECHECK', expect.objectContaining({useTestIdentity: true}))
    const handler21 = watchState.handlers.get('21')
    expect(handler21?.onFinal).toBeDefined()
    await handler21!.onFinal!(makeJob(21, 'PRECHECK', 'COMPLETED', {
      errorCount: 0,
      resultJson: precheckResult('2', STORAGE_KEY_V2),
      createdAt: '2026-12-20T02:05:00'
    }))
    await flushMany()

    expect(state.precheckBindingState).toBe('fresh')
    expect(state.precheckBindingReason).toBeNull()
    expect(state.isPrecheckBindingFresh).toBe(true)
    expect(api.createJob.mock.calls.some((call) => call[1] === 'IMPORT')).toBe(true)
  })

  it('绑定 stale 时直接 startImport 被拒绝，不创建导入作业', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {errorCount: 0, resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
      makeJob(12, 'IMPORT', 'FAILED', {errorCount: 1, createdAt: '2026-12-20T02:02:00'})
    ])
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.precheckBindingState).toBe('fresh')
    api.getFiles.mockResolvedValue([file({version: '2', storageKey: STORAGE_KEY_V2})])
    await focusWindow()
    expect(state.precheckBindingState).toBe('stale')

    await state.startImport()
    await flushMany()
    expect(api.createJob).not.toHaveBeenCalled()
  })
})

describe('上传成功后绑定刷新：任务、文件与最新作业全部重拉并 fail-closed', () => {
  it('上传成功后刷新任务、文件和最新作业', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.uploadFile.mockResolvedValue({
      matchedFiles: [{defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx'}],
      unmatchedFiles: [],
      count: 1
    })
    const taskCalls = api.getTask.mock.calls.length
    const filesCalls = api.getFiles.mock.calls.length
    const jobsCalls = api.listJobs.mock.calls.length

    await state.uploadOne(new File(['x'], 'CURRENCY.xlsx'))
    await flushMany()

    expect(api.getTask.mock.calls.length).toBeGreaterThan(taskCalls)
    expect(api.getFiles.mock.calls.length).toBeGreaterThan(filesCalls)
    expect(api.listJobs.mock.calls.length).toBeGreaterThan(jobsCalls)
    expect(api.getTask.mock.calls.at(-1)?.[0]).toBe('3')
    expect(api.getFiles.mock.calls.at(-1)?.[0]).toBe('3')
    expect(api.listJobs.mock.calls.at(-1)?.[0]).toBe('3')
  })

  it('上传后任务或最新作业刷新失败 ⇒ stale fail-closed', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.uploadFile.mockResolvedValue({matchedFiles: [], unmatchedFiles: [], count: 0})
    api.getTask.mockRejectedValueOnce(new Error('task refresh down'))
    await state.uploadOne(new File(['x'], 'CURRENCY.xlsx'))
    await flushMany()
    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('task-refresh-failed')

    wrapper?.unmount()
    const second = await mountWizard()
    const secondState = stateOf(second)
    api.uploadFile.mockResolvedValue({matchedFiles: [], unmatchedFiles: [], count: 0})
    api.listJobs.mockRejectedValueOnce(new Error('jobs refresh down'))
    await secondState.uploadOne(new File(['x'], 'CURRENCY.xlsx'))
    await flushMany()
    expect(secondState.precheckBindingState).toBe('stale')
    expect(secondState.precheckBindingReason).toBe('jobs-refresh-failed')
  })

  it('刷新期间 watcher 同步抛错 ⇒ 记录异常日志、stale 且 loading 复位，不产生未处理拒绝', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.listJobs.mockResolvedValue([
      makeJob(13, 'PRECHECK', 'RUNNING', {createdAt: '2026-12-20T03:00:00'})
    ])
    watchState.watchJob.mockImplementationOnce(() => {
      throw new Error('watch boom')
    })
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const unhandled: unknown[] = []
    const onUnhandled = (reason: unknown): void => {
      unhandled.push(reason)
    }
    process.on('unhandledRejection', onUnhandled)
    let wasLogged = false
    try {
      window.dispatchEvent(new Event('focus'))
      await flushMany()
      await new Promise((resolve) => setTimeout(resolve, 0))
      wasLogged = consoleSpy.mock.calls.length > 0
    } finally {
      process.off('unhandledRejection', onUnhandled)
      consoleSpy.mockRestore()
    }

    expect(unhandled).toEqual([])
    expect(wasLogged).toBe(true)
    expect(state.precheckBindingState).toBe('stale')
    expect(state.precheckBindingReason).toBe('refresh-failed')
  })
})

describe('M-6 绑定提示：预检进行中与刷新中不显示结果已失效', () => {
  it('预检作业 RUNNING 时显示进行中提示而非结果失效警告', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'RUNNING', {createdAt: '2026-12-20T02:01:00'})
    ])
    const view = await mountWizard()

    expect(view.find('[data-testid="precheck-binding-stale"]').exists()).toBe(false)
    const progress = view.find('[data-testid="precheck-binding-progress"]')
    expect(progress.exists()).toBe(true)
    expect(progress.text()).toContain('预检正在进行中')
    expect(view.find('[data-testid="precheck-binding-refreshing"]').exists()).toBe(false)
  })

  it('绑定刷新加载中时显示刷新提示而非结果失效警告', async () => {
    const view = await mountWizard()
    let resolveFiles!: (value: TaskFile[]) => void
    const pending = new Promise<TaskFile[]>((resolve) => {
      resolveFiles = resolve
    })
    api.getFiles.mockReturnValueOnce(pending)
    window.dispatchEvent(new Event('focus'))
    await flushPromises()
    await flushPromises()

    expect(stateOf(view).precheckBindingState).toBe('loading')
    expect(view.find('[data-testid="precheck-binding-stale"]').exists()).toBe(false)
    const refreshing = view.find('[data-testid="precheck-binding-refreshing"]')
    expect(refreshing.exists()).toBe(true)
    expect(refreshing.text()).toContain('正在刷新')
    expect(view.find('[data-testid="precheck-binding-progress"]').exists()).toBe(false)

    resolveFiles([file()])
    await flushMany()
    expect(stateOf(view).precheckBindingState).toBe('fresh')
  })
})
