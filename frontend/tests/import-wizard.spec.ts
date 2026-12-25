import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  createTask: vi.fn(),
  deleteTask: vi.fn(),
  listTasks: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  listDefinitions: vi.fn(),
  setImportMode: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  saveFile: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadFile: vi.fn(),
  downloadUploadFile: vi.fn(),
  saveUploadFile: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  getJob: vi.fn(),
  listReviewers: vi.fn(),
  assignReviewer: vi.fn(),
  rejectReview: vi.fn(),
  approveReview: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId?: string } } }))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  routeHolder.route = reactive({ query: { taskId: '3' } })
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
vi.mock('@/api/review', () => ({ reviewApi: api }))
vi.mock('@/api/data', () => ({ dataApi: {} }))
vi.mock('@/utils/confirm-irreversible', () => ({
  shouldConfirmIrreversible: vi.fn().mockResolvedValue(true),
  shouldConfirmPublishByMode: vi.fn().mockResolvedValue(true)
}))

import ElementPlus from 'element-plus'
import ImportWizardView from '@/views/ImportWizardView.vue'
import type { Job } from '@/types/job'
import type { Task } from '@/types/task'

const STORAGE_KEY = 'tasks/3/files/CURRENCY-v1.xlsx'
const DEFS = [{
  code: 'CURRENCY',
  name: '币种',
  level: 'GLOBAL',
  description: '',
  sortOrder: 1,
  fields: [{defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}]
}]
const PRECHECK_RESULT_JSON = JSON.stringify({
  CURRENCY: {UPLOAD: {sha256: 'sha-1', size: 12, version: '1', storageKey: STORAGE_KEY}}
})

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

function makeJob(id: number, jobType: Job['jobType'], status: Job['status'], overrides: Partial<Job> = {}): Job {
  return {
    id, taskId: 3, jobType, status, progress: 0, total: 0, errorCount: 0, warningCount: 0, items: [], ...overrides
  }
}

function stateOf(wrapper: VueWrapper) {
  return (wrapper.vm as unknown as { $: { setupState: Record<string, unknown> & {
    checkJob: Job | null
    createJob: (...args: unknown[]) => Promise<unknown>
    goStep: (next: number) => Promise<{ok: boolean}>
    reviewDialogVisible: boolean
    precheckBindingState: string
  } } }).$.setupState
}

async function flushMany(times = 8): Promise<void> {
  for (let i = 0; i < times; i += 1) {
    await flushPromises()
  }
}

let wrapper: VueWrapper | null = null

async function mountWizard(task: Task): Promise<VueWrapper> {
  api.getTask.mockResolvedValue(task)
  const pinia = createPinia()
  setActivePinia(pinia)
  wrapper = mount(ImportWizardView, {
    attachTo: document.body,
    global: {plugins: [pinia, ElementPlus]}
  })
  await flushMany()
  return wrapper
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  localStorage.setItem('test-identity', JSON.stringify({tenantId: '1', userId: '101'}))
  routeHolder.route.query.taskId = '3'
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.getFiles.mockResolvedValue([{
    taskId: 3, defCode: 'CURRENCY', fileType: 'UPLOAD', fileName: 'CURRENCY.xlsx',
    version: '1', storageKey: STORAGE_KEY
  }])
  api.getIssues.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 200,
    numberOfElements: 0, first: true, last: true, empty: true
  })
  api.getDiff.mockResolvedValue({items: []})
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50,
    numberOfElements: 0, first: true, last: true, empty: true
  })
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue(importTask())
  api.selectDefs.mockResolvedValue(importTask({currentStep: 'PRECHECK'}))
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({currentStep: step})))
  api.createJob.mockResolvedValue(makeJob(21, 'PRECHECK', 'RUNNING'))
  api.getJob.mockResolvedValue(makeJob(21, 'PRECHECK', 'COMPLETED', {errorCount: 0}))
  api.cancelJob.mockResolvedValue({})
  api.listReviewers.mockResolvedValue([])
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
  localStorage.clear()
})

describe('导入向导静默消费与复核入口', () => {
  it('检查配置页无独立 IMPORT 面板/启动导入，人工点击下一步打开复核弹窗', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {errorCount: 0, resultJson: PRECHECK_RESULT_JSON,
        createdAt: '2026-12-20T02:01:00'})
    ])
    const view = await mountWizard(importTask())
    const state = stateOf(view)

    expect(view.find('[data-testid="import-import-panel"]').exists()).toBe(false)
    expect(view.findAll('button').some((button) => button.text().includes('启动导入'))).toBe(false)
    expect(state.precheckBindingState).toBe('fresh')
    const passed = await state.goStep(2)
    expect(passed.ok).toBe(true)
    expect(state.reviewDialogVisible).toBe(true)
    expect(view.find('[data-testid="review-dialog"]').exists()).toBe(true)
  })

  it('预检失败、取消或绑定漂移时不打开复核弹窗', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'FAILED', {errorCount: 1, createdAt: '2026-12-20T02:01:00'})
    ])
    const failedView = await mountWizard(importTask())
    const failedState = stateOf(failedView)
    expect(failedState.reviewDialogVisible).toBe(false)
    expect((await failedState.goStep(2)).ok).toBe(false)
    wrapper?.unmount()

    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'CANCELLED', {errorCount: 0, createdAt: '2026-12-20T02:01:00'})
    ])
    const cancelledView = await mountWizard(importTask())
    const cancelledState = stateOf(cancelledView)
    expect((await cancelledState.goStep(2)).ok).toBe(false)
    wrapper?.unmount()

    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {errorCount: 0, resultJson: PRECHECK_RESULT_JSON,
        createdAt: '2026-12-20T02:01:00'})
    ])
    const staleView = await mountWizard(importTask())
    api.getFiles.mockResolvedValue([{
      taskId: 3, defCode: 'CURRENCY', fileType: 'UPLOAD', fileName: 'CURRENCY.xlsx',
      version: '2', storageKey: 'tasks/3/files/CURRENCY-v2.xlsx'
    }])
    window.dispatchEvent(new Event('focus'))
    await flushMany()
    const staleState = stateOf(staleView)
    expect(staleState.precheckBindingState).toBe('stale')
    expect(staleState.reviewDialogVisible).toBe(false)
    expect((await staleState.goStep(2)).ok).toBe(false)
  })
})
