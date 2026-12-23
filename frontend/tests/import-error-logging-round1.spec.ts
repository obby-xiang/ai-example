import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const logCaught = vi.hoisted(() => ({ logCaughtError: vi.fn() }))
vi.mock('@/utils/log-caught-error', () => logCaught)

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
vi.mock('@/api/review', () => ({
  reviewApi: {
    listReviewers: api.listReviewers,
    assignReviewer: api.assignReviewer,
    rejectReview: api.rejectReview,
    approveReview: api.approveReview
  }
}))
vi.mock('@/api/data', () => ({ dataApi: {} }))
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
    fields: [{defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1}]
  }
]

const STORAGE_KEY = 'tasks/3/files/CURRENCY-v1.xlsx'

function precheckResult(): string {
  return JSON.stringify({
    CURRENCY: {UPLOAD: {sha256: 'sha-1', size: 12, version: '1', storageKey: STORAGE_KEY}}
  })
}

function file(): TaskFile {
  return {
    taskId: 3,
    defCode: 'CURRENCY',
    fileType: 'UPLOAD',
    fileName: 'CURRENCY.xlsx',
    version: '1',
    storageKey: STORAGE_KEY
  }
}

function importTask(overrides: Partial<Task> = {}): Task {
  return {
    id: 3,
    type: 'IMPORT',
    title: '导入任务',
    currentStep: 'PUBLISH',
    status: 'ACTIVE',
    settingsJson: '{"importMode":"MERGE"}',
    version: '1',
    items: [{id: 1, taskId: 3, defCode: 'CURRENCY', sortOrder: 0, status: 'CHECKED'}],
    reviewStatus: 'APPROVED',
    reviewPrecheckJobId: 12,
    ...overrides
  }
}

function makeJob(id: number, jobType: Job['jobType'], status: Job['status'], overrides: Partial<Job> = {}): Job {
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

function emptyPage() {
  return {
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  }
}

interface WizardState extends Record<string, unknown> {
  onDefExpandChange: (row: {code: string}, expanded: boolean) => void
}

function stateOf(wrapper: VueWrapper): WizardState {
  return (wrapper.vm as unknown as {$: {setupState: WizardState}}).$.setupState
}

async function flushMany(times = 8): Promise<void> {
  for (let i = 0; i < times; i += 1) {
    await flushPromises()
  }
}

let wrapper: VueWrapper | null = null

async function mountWizard(): Promise<VueWrapper> {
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
  logCaught.logCaughtError.mockReset()
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([file()])
  api.listJobs.mockResolvedValue([
    makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
    makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
  ])
  api.getIssues.mockResolvedValue(emptyPage())
  api.getDiff.mockResolvedValue({items: [{defCode: 'CURRENCY', rowCount: 1}]})
  api.getDiffRows.mockResolvedValue(emptyPage())
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue(importTask())
  api.selectDefs.mockResolvedValue(importTask())
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({currentStep: step})))
  api.cancelJob.mockResolvedValue({})
  api.listReviewers.mockResolvedValue([])
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
  localStorage.clear()
})

describe('第一轮返修：新增/改动异常出口按 logCaughtError 记录上下文', () => {
  it('暂存行明细加载失败记录 import-wizard:staging-detail 上下文', async () => {
    const failure = new Error('rows boom')
    api.getDiffRows.mockRejectedValueOnce(failure)
    const view = await mountWizard()
    stateOf(view).onDefExpandChange({code: 'CURRENCY'}, true)
    await flushMany()

    expect(logCaught.logCaughtError).toHaveBeenCalledWith(failure, 'import-wizard:staging-detail')
  })

  it('暂存摘要加载失败记录 import-wizard:staging-summary 上下文', async () => {
    const failure = new Error('diff boom')
    api.getDiff.mockRejectedValueOnce(failure)
    await mountWizard()

    expect(logCaught.logCaughtError).toHaveBeenCalledWith(failure, 'import-wizard:staging-summary')
  })
})
