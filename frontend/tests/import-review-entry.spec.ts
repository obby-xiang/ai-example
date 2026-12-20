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

const confirmState = vi.hoisted(() => ({
  shouldConfirmIrreversible: vi.fn(),
  shouldConfirmPublishByMode: vi.fn()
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
vi.mock('@/utils/confirm-irreversible', () => confirmState)
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  downloadBlob: vi.fn()
}))

import ElementPlus from 'element-plus'
import ImportWizardView from '@/views/ImportWizardView.vue'
import type { Job } from '@/types/job'
import type { Reviewer } from '@/types/review'
import type { Task, TaskFile } from '@/types/task'

const DEFS = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL' as const,
    description: '',
    sortOrder: 1,
    fields: [{ defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }]
  }
]

const REVIEWERS: Reviewer[] = [
  {id: '102', name: '复核人02'},
  {id: '103', name: '复核人03'}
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

interface WizardState extends Record<string, unknown> {
  stepIndex: number
  task: Task | null
  reviewDialogVisible: boolean
  reviewBusy: string | null
  isDesignatedReviewer: boolean
  canDecideReview: boolean
  precheckBindingState: string
  goStep: (next: number) => Promise<{ok: boolean; reason?: string}>
  nextStep: () => Promise<void>
  closeReviewDialog: () => void
  rejectReviewAction: () => Promise<void>
  approveAndPublish: () => Promise<void>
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

function findButton(view: VueWrapper, text: string): ReturnType<VueWrapper['find']> | undefined {
  return view.findAll('button').find((button) => button.text().includes(text))
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  localStorage.setItem('test-identity', JSON.stringify({tenantId: '1', userId: '101'}))
  routeHolder.route.query.taskId = '3'
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  for (const fn of Object.values(confirmState)) {
    fn.mockReset()
  }
  confirmState.shouldConfirmIrreversible.mockResolvedValue(true)
  confirmState.shouldConfirmPublishByMode.mockResolvedValue(true)
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([file()])
  api.listJobs.mockResolvedValue([
    makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
    makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
  ])
  api.getIssues.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.getDiff.mockResolvedValue({items: []})
  api.getDiffRows.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue(importTask())
  api.selectDefs.mockResolvedValue(importTask())
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({currentStep: step})))
  api.createJob.mockResolvedValue(makeJob(21, 'PRECHECK', 'RUNNING'))
  api.cancelJob.mockResolvedValue({})
  api.getJob.mockResolvedValue(makeJob(21, 'PRECHECK', 'RUNNING'))
  api.listReviewers.mockResolvedValue(REVIEWERS)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
  localStorage.clear()
})

describe('复核入口：同轮预检+导入完成直接打开原复核弹窗', () => {
  it('下一步直接打开复核弹窗并停留检查页；取消后仍停留检查页且不分配', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.stepIndex).toBe(1)
    expect(state.precheckBindingState).toBe('fresh')

    await state.nextStep()
    await flushMany()

    expect(state.stepIndex).toBe(1)
    expect(state.reviewDialogVisible).toBe(true)
    expect(view.find('[data-testid="review-dialog"]').exists()).toBe(true)
    expect(api.listReviewers).toHaveBeenCalledWith(expect.objectContaining({useTestIdentity: true}))
    expect(api.assignReviewer).not.toHaveBeenCalled()
    const dialogText = view.find('[data-testid="review-dialog"]').text()
    expect(dialogText).toContain('复核人02')
    expect(dialogText).not.toContain('复核人01')

    await findButton(view, '取消')!.trigger('click')
    await flushMany()
    expect(state.reviewDialogVisible).toBe(false)
    expect(state.stepIndex).toBe(1)
    expect(api.assignReviewer).not.toHaveBeenCalled()
  })

  it('分配成功后才进入 REVIEW；分配失败停留检查页并保留弹窗错误', async () => {
    const view = await mountWizard()
    const state = stateOf(view)
    api.assignReviewer.mockRejectedValueOnce(new Error('assign down'))

    await state.nextStep()
    await flushMany()
    const radio = view.find('input[type="radio"][value="102"]')
    expect(radio.exists()).toBe(true)
    await radio.setValue(true)
    await flushPromises()
    await findButton(view, '确认提交')!.trigger('click')
    await flushMany()

    expect(api.assignReviewer).toHaveBeenCalledWith('3', '102', expect.objectContaining({useTestIdentity: true}))
    expect(state.stepIndex).toBe(1)
    expect(state.reviewDialogVisible).toBe(true)
    expect(state.task?.reviewStatus).toBeUndefined()

    wrapper?.unmount()
    api.assignReviewer.mockResolvedValue(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    const second = await mountWizard()
    const secondState = stateOf(second)
    await secondState.nextStep()
    await flushMany()
    const secondRadio = second.find('input[type="radio"][value="102"]')
    await secondRadio.setValue(true)
    await flushPromises()
    await findButton(second, '确认提交')!.trigger('click')
    await flushMany()

    expect(secondState.stepIndex).toBe(2)
    expect(secondState.task?.reviewStatus).toBe('PENDING_REVIEW')
    expect(secondState.reviewDialogVisible).toBe(false)
    expect(second.find('[data-testid="review-status-alert"]').exists()).toBe(true)
    const selector = second.findComponent({name: 'DefSelector'})
    expect(selector.props('disabled')).toBe(true)
    expect(selector.findAll('.def-edit-action').every((button) => button.attributes('disabled') !== undefined)).toBe(true)
  })

  it('复核步骤不再保留非锁定态的“提交复核”兼容按钮', async () => {
    const view = await mountWizard(importTask({currentStep: 'REVIEW'}))
    expect(stateOf(view).stepIndex).toBe(2)
    expect(view.find('[data-testid="submit-review-button"]').exists()).toBe(false)
    expect(findButton(view, '提交复核')).toBeUndefined()
  })
})

describe('复核权限：提交人不能审批或编辑，仅指定复核人可操作', () => {
  it('当前用户是提交人且同时被指为复核人 ⇒ 不能驳回/通过，操作入口禁用', async () => {
    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 101,
      reviewerName: '提交人',
      submitterId: 101
    }))
    const state = stateOf(view)
    expect(state.stepIndex).toBe(2)
    expect(state.isDesignatedReviewer).toBe(false)
    expect(state.canDecideReview).toBe(false)
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeDefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeDefined()

    await state.rejectReviewAction()
    await state.approveAndPublish()
    await flushMany()
    expect(api.rejectReview).not.toHaveBeenCalled()
    expect(api.approveReview).not.toHaveBeenCalled()

    const selector = view.findComponent({name: 'DefSelector'})
    expect(selector.props('disabled')).toBe(true)
    const editButtons = selector.findAll('.def-edit-action')
    expect(editButtons.length).toBeGreaterThan(0)
    expect(editButtons.every((button) => button.attributes('disabled') !== undefined)).toBe(true)
    const checkboxes = selector.findAll('input[type="checkbox"]')
    expect(checkboxes.length).toBeGreaterThan(0)
    expect(checkboxes.every((checkbox) => (checkbox.element as HTMLInputElement).disabled)).toBe(true)
  })

  it('非提交人的指定复核人可以驳回/通过；复核步骤表格保持只读', async () => {
    localStorage.setItem('test-identity', JSON.stringify({tenantId: '1', userId: '102'}))
    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    const state = stateOf(view)
    expect(state.isDesignatedReviewer).toBe(true)
    expect(state.canDecideReview).toBe(true)
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeUndefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeUndefined()

    const selector = view.findComponent({name: 'DefSelector'})
    expect(selector.props('disabled')).toBe(true)
    const editButtons = selector.findAll('.def-edit-action')
    expect(editButtons.length).toBeGreaterThan(0)
    expect(editButtons.every((button) => button.attributes('disabled') !== undefined)).toBe(true)
  })
})
