/**
 * Task C：四步向导与复核交互直接测试。
 *
 * 覆盖：
 * - 准备保存成功 → 自动进入 PRECHECK 并启动预检 → 预检成功自动启动 IMPORT（3s 轮询，无 SSE）；
 * - IMPORT 完成前不得进入/提交复核；
 * - 提交复核候选人来自后端并过滤当前测试身份，必填单选；
 * - 分配后提交人只读，仅指定复核人可驳回或通过并发布；
 * - 驳回回 UPLOAD，必须重新预检、导入、分配；
 * - 通过并发布仅调用 approve 接口并进入 PUBLISH 轮询，REPLACE 确认保留；
 * - 任务中心“待我复核”传后端 review=PENDING_MINE，入口复用 /import?taskId=。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, type PropType } from 'vue'

const confirmIrreversible = vi.hoisted(() => ({
  shouldConfirmIrreversible: vi.fn(),
  shouldConfirmPublishByMode: vi.fn()
}))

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
const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  replace: vi.fn(),
  resolve: vi.fn(() => ({ href: '/excel-editor' }))
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  routeHolder.route = reactive({ query: { taskId: '3' } })
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => routerMock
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

vi.mock('@/utils/confirm-irreversible', () => confirmIrreversible)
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

import ElementPlus, { ElMessage } from 'element-plus'
import ImportWizardView from '@/views/ImportWizardView.vue'
import TaskCenterView from '@/views/TaskCenterView.vue'
import { useTaskStore } from '@/stores/task'
import type { Job } from '@/types/job'
import type { Task, TaskSummary } from '@/types/task'
import type { Reviewer } from '@/types/review'
import { TEST_IDENTITY_STORAGE_KEY, writeTestIdentity } from '@/utils/test-identity'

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
  { id: '101', name: '复核人01' },
  { id: '102', name: '复核人02' },
  { id: '103', name: '复核人03' }
]

function importTask(overrides: Partial<Task> = {}): Task {
  return {
    id: 3,
    type: 'IMPORT',
    title: '导入任务',
    currentStep: 'UPLOAD',
    status: 'ACTIVE',
    settingsJson: '{"importMode":"MERGE"}',
    version: '1',
    items: [{ id: 1, taskId: 3, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING' }],
    ...overrides
  }
}

const PRECHECK_STORAGE_KEY = 'tasks/3/files/CURRENCY-v1.xlsx'
const PRECHECK_RESULT_JSON = JSON.stringify({
  CURRENCY: {UPLOAD: {sha256: 'sha-1', size: 12, version: '1', storageKey: PRECHECK_STORAGE_KEY}}
})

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
    resultJson: jobType === 'PRECHECK' && status === 'COMPLETED' ? PRECHECK_RESULT_JSON : null,
    items: [],
    ...overrides
  }
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void; reject: (reason?: unknown) => void } {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function setIdentity(userId: string): void {
  localStorage.setItem('test-identity', JSON.stringify({ tenantId: '1', userId }))
}

function setupState(wrapper: VueWrapper): Record<string, (...args: unknown[]) => unknown> & { stepIndex: number; task: Task | null; checkJob: Job | null; importJob: Job | null } {
  return (wrapper.vm as unknown as { $: { setupState: Record<string, (...args: unknown[]) => unknown> & { stepIndex: number; task: Task | null; checkJob: Job | null; importJob: Job | null } } }).$.setupState
}

function findButton(wrapper: VueWrapper, text: string): ReturnType<VueWrapper['find']> | undefined {
  return wrapper.findAll('button').find((button) => button.text().includes(text))
}

async function mountWizard(task: Task = importTask()): Promise<VueWrapper> {
  api.getTask.mockResolvedValue(task)
  const pinia = createPinia()
  setActivePinia(pinia)
  wrapper = mount(ImportWizardView, {
    attachTo: document.body,
    global: { plugins: [pinia, ElementPlus] }
  })
  await flushPromises()
  await flushPromises()
  return wrapper
}

async function flushMany(times = 6): Promise<void> {
  for (let i = 0; i < times; i += 1) {
    await flushPromises()
  }
}

let wrapper: VueWrapper | null = null
const mountedWrappers: VueWrapper[] = []

class EventSourceStub {
  static instances: EventSourceStub[] = []
  readonly url: string
  onopen: (() => void) | null = null
  onerror: ((event: Event) => void) | null = null
  readyState = 1

  constructor(url: string) {
    this.url = url
    EventSourceStub.instances.push(this)
  }

  close(): void {}
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  setIdentity('101')
  EventSourceStub.instances = []
  vi.stubGlobal('EventSource', EventSourceStub)
  routeHolder.route.query.taskId = '3'
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  for (const fn of Object.values(confirmIrreversible)) {
    fn.mockReset()
  }
  for (const fn of Object.values(ElMessage)) {
    vi.mocked(fn).mockClear()
  }
  routerMock.push.mockReset()
  routerMock.replace.mockReset()
  routerMock.resolve.mockClear()
  confirmIrreversible.shouldConfirmIrreversible.mockResolvedValue(true)
  confirmIrreversible.shouldConfirmPublishByMode.mockResolvedValue(true)
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([{
    taskId: 3,
    defCode: 'CURRENCY',
    fileType: 'UPLOAD',
    fileName: 'CURRENCY.xlsx',
    version: '1',
    storageKey: PRECHECK_STORAGE_KEY
  }])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue(importTask())
  api.selectDefs.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({ currentStep: step })))
  api.saveFile.mockResolvedValue(undefined)
  api.downloadFile.mockResolvedValue(new Blob(['x']))
  api.downloadUploadFile.mockResolvedValue(new Blob(['x']))
  api.saveUploadFile.mockResolvedValue(undefined)
  api.uploadFile.mockResolvedValue({ matchedFiles: [], unmatchedFiles: [], count: 0 })
  api.downloadTemplates.mockResolvedValue(new Blob(['x']))
  api.cancelJob.mockResolvedValue({})
  api.listReviewers.mockResolvedValue(REVIEWERS)
  api.listTasks.mockResolvedValue({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 10, numberOfElements: 0, first: true, last: true, empty: true })
})

afterEach(() => {
  while (mountedWrappers.length > 0) {
    mountedWrappers.pop()?.unmount()
  }
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
  localStorage.clear()
  vi.unstubAllGlobals()
})

describe('Task C：导入向导自动预检、自动导入与无 SSE', () => {
  it('准备保存成功后自动进入 PRECHECK 并启动预检；预检成功自动启动 IMPORT', async () => {
    const importGate = deferred<Job>()
    api.createJob.mockImplementation((_id: number | string, jobType: Job['jobType']) => {
      return Promise.resolve(jobType === 'PRECHECK' ? makeJob(11, 'PRECHECK') : makeJob(12, 'IMPORT'))
    })
    api.getJob.mockImplementation((id: number | string, config: unknown) => {
      void config
      if (String(id) === '11') {
        return Promise.resolve(makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }))
      }
      if (String(id) === '12') {
        return importGate.promise
      }
      return Promise.resolve(makeJob(Number(id), 'PUBLISH'))
    })

    const view = await mountWizard()
    api.getTask.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))
    await setupState(view).nextStep()
    await flushPromises()
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('3', ['CURRENCY'], expect.objectContaining({ useTestIdentity: true }))
    expect(api.goToStep).toHaveBeenCalledWith('3', 'PRECHECK', expect.objectContaining({ useTestIdentity: true }))
    expect(api.createJob.mock.calls.map((call) => [call[0], call[1]])).toEqual([
      ['3', 'PRECHECK'],
      ['3', 'IMPORT']
    ])
    expect(api.createJob.mock.calls.every((call) => call[2]?.useTestIdentity === true)).toBe(true)
    expect(api.getJob).toHaveBeenCalledWith('11', expect.objectContaining({ useTestIdentity: true }))
    expect(setupState(view).stepIndex).toBe(1)
    expect(EventSourceStub.instances).toHaveLength(0)

    importGate.resolve(makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 }))
    await flushPromises()
    await flushPromises()
    expect(setupState(view).importJob?.status).toBe('COMPLETED')
  })

  it('IMPORT 完成前禁止进入/提交复核，完成后才允许提交复核', async () => {
    const importGate = deferred<Job>()
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'RUNNING')
    ])
    api.getJob.mockImplementation((id: number | string) => {
      if (String(id) === '12') {
        return importGate.promise
      }
      return Promise.resolve(makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }))
    })

    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    const state = setupState(view)
    const blocked = await state.goStep(2) as { ok: boolean; reason?: string }

    expect(blocked.ok).toBe(false)
    expect(state.stepIndex).toBe(1)
    expect(findButton(view, '提交复核')).toBeUndefined()
    expect(state.reviewDialogVisible).toBe(false)

    importGate.resolve(makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 }))
    await flushMany()

    const passed = await state.goStep(2) as { ok: boolean }
    expect(passed.ok).toBe(true)
    expect(state.stepIndex).toBe(1)
    expect(state.reviewDialogVisible).toBe(true)
    expect(view.find('[data-testid="review-dialog"]').exists()).toBe(true)
    expect(api.listReviewers).toHaveBeenCalled()
  })
})

describe('Task C：提交复核弹窗、候选人过滤与提交人只读', () => {
  it('候选人来自后端并过滤当前测试身份；未选择不可提交；分配后提交人只读', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
    ])
    api.assignReviewer.mockResolvedValue(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))

    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    await (setupState(view).nextStep as () => Promise<void>)()
    await flushMany()

    expect(api.listReviewers).toHaveBeenCalledWith(expect.objectContaining({ useTestIdentity: true }))
    const dialogText = view.text()
    expect(dialogText).toContain('复核人02')
    expect(dialogText).toContain('复核人03')
    expect(dialogText).not.toContain('复核人01')

    await findButton(view, '确认提交')!.trigger('click')
    await flushPromises()
    expect(api.assignReviewer).not.toHaveBeenCalled()

    const radio = view.find('input[type="radio"][value="102"]')
    expect(radio.exists()).toBe(true)
    await radio.setValue(true)
    await flushPromises()
    await findButton(view, '确认提交')!.trigger('click')
    await flushPromises()

    expect(api.assignReviewer).toHaveBeenCalledWith('3', '102', expect.objectContaining({ useTestIdentity: true }))
    expect(setupState(view).task?.reviewStatus).toBe('PENDING_REVIEW')
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeDefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeDefined()
    await findButton(view, '通过并发布')!.trigger('click')
    await flushPromises()
    expect(api.approveReview).not.toHaveBeenCalled()
  })
})

describe('Task C：指定复核人驳回、重新预检导入与重新分配', () => {
  it('驳回回 UPLOAD 并清空旧轮次；必须重新预检、导入后才能重新提交复核', async () => {
    setIdentity('102')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
    ])
    api.rejectReview.mockResolvedValue(importTask({
      currentStep: 'UPLOAD',
      reviewStatus: 'REJECTED',
      rejectReason: '材料不完整',
      rejectedAt: '2026-12-20T02:00:00',
      rejectedImportJobId: 12,
      reviewerId: null,
      reviewerName: null,
      submitterId: null
    }))

    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeUndefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeUndefined()

    await findButton(view, '驳回')!.trigger('click')
    await flushPromises()

    expect(api.rejectReview).toHaveBeenCalledWith('3', undefined, expect.objectContaining({ useTestIdentity: true }))
    const state = setupState(view)
    expect(state.stepIndex).toBe(0)
    expect(state.task?.reviewStatus).toBe('REJECTED')
    expect(state.checkJob).toBeNull()
    expect(state.importJob).toBeNull()
    expect(view.text()).toContain('材料不完整')

    // 旧轮次作业不得被复用：重新进入检查配置必须创建新的 PRECHECK/IMPORT。
    api.createJob.mockImplementation((_id: number | string, jobType: Job['jobType']) => {
      return Promise.resolve(jobType === 'PRECHECK' ? makeJob(21, 'PRECHECK') : makeJob(22, 'IMPORT'))
    })
    api.getJob.mockImplementation((id: number | string) => {
      if (String(id) === '21') {
        return Promise.resolve(makeJob(21, 'PRECHECK', 'COMPLETED', { errorCount: 0 }))
      }
      return Promise.resolve(makeJob(22, 'IMPORT', 'COMPLETED', { errorCount: 0 }))
    })

    api.getTask.mockResolvedValue(importTask({
      currentStep: 'PRECHECK',
      reviewStatus: 'REJECTED',
      rejectedImportJobId: 12,
      rejectedAt: '2026-12-20T02:00:00'
    }))
    api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({
      currentStep: step,
      reviewStatus: 'REJECTED',
      rejectedImportJobId: 12,
      rejectedAt: '2026-12-20T02:00:00'
    })))
    await state.nextStep()
    await flushPromises()
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(api.createJob.mock.calls.map((call) => [call[0], call[1]])).toEqual([
      ['3', 'PRECHECK'],
      ['3', 'IMPORT']
    ])
    expect(api.createJob.mock.calls.every((call) => call[2]?.useTestIdentity === true)).toBe(true)
    expect(state.checkJob?.id).toBe(21)
    expect(state.importJob?.id).toBe(22)

    const passed = await state.goStep(2) as { ok: boolean }
    expect(passed.ok).toBe(true)
    expect(state.stepIndex).toBe(1)
    expect(state.reviewDialogVisible).toBe(true)
    expect(view.find('[data-testid="review-dialog"]').exists()).toBe(true)
  })
})

describe('Task C：指定复核人通过并发布（仅 approve + PUBLISH 轮询 + REPLACE 确认）', () => {
  it('REPLACE 确认取消时不调用 approve；确认后仅调用 approve 并进入 PUBLISH 轮询', async () => {
    setIdentity('102')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
    ])
    const publishGate = deferred<Job>()
    api.getTask.mockResolvedValue(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101,
      settingsJson: '{"importMode":"REPLACE"}'
    }))
    api.getJob.mockImplementation((id: number | string) => {
      if (String(id) === '99') {
        return publishGate.promise
      }
      return Promise.resolve(makeJob(Number(id), 'PRECHECK', 'COMPLETED', { errorCount: 0 }))
    })
    confirmIrreversible.shouldConfirmPublishByMode.mockResolvedValueOnce(false).mockResolvedValue(true)

    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101,
      settingsJson: '{"importMode":"REPLACE"}'
    }))
    const reviewTask = importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101,
      settingsJson: '{"importMode":"REPLACE"}'
    })
    const publishTask = importTask({
      currentStep: 'PUBLISH',
      reviewStatus: 'APPROVED',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101,
      settingsJson: '{"importMode":"REPLACE"}'
    })
    let published = false
    api.getTask.mockImplementation(() => Promise.resolve(published ? publishTask : reviewTask))
    api.approveReview.mockImplementation(() => {
      published = true
      return Promise.resolve(makeJob(99, 'PUBLISH'))
    })

    await findButton(view, '通过并发布')!.trigger('click')
    await flushPromises()
    expect(confirmIrreversible.shouldConfirmPublishByMode).toHaveBeenCalledWith('REPLACE')
    expect(api.approveReview).not.toHaveBeenCalled()

    await findButton(view, '通过并发布')!.trigger('click')
    await flushPromises()
    await flushPromises()

    expect(api.approveReview).toHaveBeenCalledWith('3', expect.objectContaining({ useTestIdentity: true }))
    expect(api.createJob).not.toHaveBeenCalled()
    expect(setupState(view).stepIndex).toBe(3)
    expect(setupState(view).task?.reviewStatus).toBe('APPROVED')
    expect(api.getJob).toHaveBeenCalledWith('99', expect.objectContaining({ useTestIdentity: true }))

    publishGate.resolve(makeJob(99, 'PUBLISH', 'COMPLETED'))
    await flushPromises()
    await flushPromises()
    expect(setupState(view).task?.currentStep).toBe('PUBLISH')
  })

  it('非指定复核人不能调用驳回或通过并发布', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
    ])
    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    const state = setupState(view)
    await state.rejectReviewAction()
    await state.approveAndPublish()
    await flushPromises()
    expect(api.rejectReview).not.toHaveBeenCalled()
    expect(api.approveReview).not.toHaveBeenCalled()
  })
})

describe('Task C 返修：轮次顺序、重复 PRECHECK 与失败/驳回刷新恢复', () => {
  it('重复执行 PRECHECK 后旧 IMPORT 失效：新 PRECHECK 完成自动创建新 IMPORT，完成前不可进入复核', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    const newCheckGate = deferred<Job>()
    const newImportGate = deferred<Job>()
    api.createJob.mockImplementation((_id: number | string, jobType: Job['jobType']) => {
      return Promise.resolve(jobType === 'PRECHECK'
        ? makeJob(21, 'PRECHECK', 'RUNNING', { createdAt: '2026-12-20T02:03:00' })
        : makeJob(22, 'IMPORT', 'RUNNING', { createdAt: '2026-12-20T02:04:00' }))
    })
    api.getJob.mockImplementation((id: number | string) => {
      if (String(id) === '21') {
        return newCheckGate.promise
      }
      if (String(id) === '22') {
        return newImportGate.promise
      }
      return Promise.resolve(makeJob(Number(id), 'PRECHECK', 'COMPLETED', { errorCount: 0 }))
    })
    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    api.getTask.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))

    await findButton(view, '启动预检查')!.trigger('click')
    await flushMany()
    expect(api.createJob.mock.calls.map((call) => call[1])).toEqual(['PRECHECK'])

    newCheckGate.resolve(makeJob(21, 'PRECHECK', 'COMPLETED', {
      errorCount: 0,
      createdAt: '2026-12-20T02:03:00'
    }))
    await flushMany(8)

    expect(api.createJob.mock.calls.map((call) => call[1])).toEqual(['PRECHECK', 'IMPORT'])
    const state = setupState(view)
    expect(state.checkJob?.id).toBe(21)
    expect(state.importJob?.id).toBe(22)
    const blocked = await state.goStep(2) as { ok: boolean }
    expect(blocked.ok).toBe(false)

    newImportGate.resolve(makeJob(22, 'IMPORT', 'COMPLETED', {
      errorCount: 0,
      createdAt: '2026-12-20T02:04:00'
    }))
    await flushMany(8)
    const passed = await state.goStep(2) as { ok: boolean }
    expect(passed.ok).toBe(true)
    expect(state.stepIndex).toBe(1)
    expect(state.reviewDialogVisible).toBe(true)
    expect(view.find('[data-testid="review-dialog"]').exists()).toBe(true)
  })

  it('从准备配置再次点下一步会创建新 PRECHECK，并在其完成后自动创建新 IMPORT', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    api.createJob.mockImplementation((_id: number | string, jobType: Job['jobType']) => {
      return Promise.resolve(jobType === 'PRECHECK'
        ? makeJob(21, 'PRECHECK', 'RUNNING', { createdAt: '2026-12-20T02:03:00' })
        : makeJob(22, 'IMPORT', 'RUNNING', { createdAt: '2026-12-20T02:04:00' }))
    })
    api.getJob.mockImplementation((id: number | string) => {
      if (String(id) === '21') {
        return Promise.resolve(makeJob(21, 'PRECHECK', 'COMPLETED', {
          errorCount: 0,
          createdAt: '2026-12-20T02:03:00'
        }))
      }
      return Promise.resolve(makeJob(22, 'IMPORT', 'COMPLETED', {
        errorCount: 0,
        createdAt: '2026-12-20T02:04:00'
      }))
    })
    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    api.getTask.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))
    const state = setupState(view)

    const back = await state.goStep(0) as { ok: boolean }
    expect(back.ok).toBe(true)
    await state.nextStep()
    await flushMany(10)

    expect(api.createJob.mock.calls.map((call) => call[1])).toEqual(['PRECHECK', 'IMPORT'])
    expect(state.checkJob?.id).toBe(21)
    expect(state.importJob?.id).toBe(22)
  })

  it('IMPORT FAILED 后新 PRECHECK 完成仍自动创建新 IMPORT', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'FAILED', { errorCount: 1, createdAt: '2026-12-20T02:02:00' })
    ])
    api.createJob.mockImplementation((_id: number | string, jobType: Job['jobType']) => {
      return Promise.resolve(jobType === 'PRECHECK'
        ? makeJob(21, 'PRECHECK', 'RUNNING', { createdAt: '2026-12-20T02:03:00' })
        : makeJob(22, 'IMPORT', 'RUNNING', { createdAt: '2026-12-20T02:04:00' }))
    })
    api.getJob.mockImplementation((id: number | string) => {
      if (String(id) === '21') {
        return Promise.resolve(makeJob(21, 'PRECHECK', 'COMPLETED', {
          errorCount: 0,
          createdAt: '2026-12-20T02:03:00'
        }))
      }
      return Promise.resolve(makeJob(22, 'IMPORT', 'COMPLETED', {
        errorCount: 0,
        createdAt: '2026-12-20T02:04:00'
      }))
    })
    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    api.getTask.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))

    await findButton(view, '启动预检查')!.trigger('click')
    await flushMany(10)

    expect(api.createJob.mock.calls.map((call) => call[1])).toEqual(['PRECHECK', 'IMPORT'])
    expect(setupState(view).importJob?.id).toBe(22)
  })

  it('当前轮 IMPORT FAILED 刷新时不自动重建，但允许手动重新启动导入', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'FAILED', { errorCount: 1, createdAt: '2026-12-20T02:02:00' })
    ])
    api.createJob.mockResolvedValue(makeJob(13, 'IMPORT', 'RUNNING', { createdAt: '2026-12-20T02:03:00' }))
    api.getJob.mockResolvedValue(makeJob(13, 'IMPORT', 'RUNNING'))
    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    await flushMany()
    expect(api.createJob).not.toHaveBeenCalled()

    const startImport = findButton(view, '启动导入')
    expect(startImport).toBeDefined()
    expect(startImport?.attributes('disabled')).toBeUndefined()
    await startImport!.trigger('click')
    await flushMany()
    expect(api.createJob).toHaveBeenCalledWith('3', 'IMPORT', expect.objectContaining({ useTestIdentity: true }))
  })

  it('驳回后刷新恢复：旧被驳回 IMPORT 仍在时，新 PRECHECK 完成会自动恢复新 IMPORT', async () => {
    setIdentity('102')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T01:58:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T01:59:00' }),
      makeJob(21, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' })
    ])
    api.createJob.mockResolvedValue(makeJob(22, 'IMPORT', 'COMPLETED', {
      errorCount: 0,
      createdAt: '2026-12-20T02:02:00'
    }))
    api.getJob.mockResolvedValue(makeJob(22, 'IMPORT', 'COMPLETED', {
      errorCount: 0,
      createdAt: '2026-12-20T02:02:00'
    }))
    const rejectedTask = importTask({
      currentStep: 'UPLOAD',
      reviewStatus: 'REJECTED',
      rejectedAt: '2026-12-20T02:00:00',
      rejectedImportJobId: 12
    })
    const view = await mountWizard(rejectedTask)
    await flushMany()

    expect(api.createJob).toHaveBeenCalledWith('3', 'IMPORT', expect.objectContaining({ useTestIdentity: true }))
    const state = setupState(view)
    expect(state.checkJob?.id).toBe(21)
    expect(state.importJob?.id).toBe(22)
    expect((state as unknown as { canSubmitReview: boolean }).canSubmitReview).toBe(true)
  })

  it('REJECTED 状态下旧 PRECHECK 不能单独启动新 IMPORT；必须先产生新 PRECHECK', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T01:58:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T01:59:00' })
    ])
    api.createJob.mockResolvedValue(makeJob(13, 'IMPORT', 'RUNNING', { createdAt: '2026-12-20T02:05:00' }))
    api.getJob.mockResolvedValue(makeJob(13, 'IMPORT', 'RUNNING'))
    const view = await mountWizard(importTask({
      currentStep: 'PRECHECK',
      reviewStatus: 'REJECTED',
      rejectReason: '材料不完整',
      rejectedAt: '2026-12-20T02:00:00',
      rejectedImportJobId: 12
    }))
    await flushMany()
    expect(api.createJob).not.toHaveBeenCalled()

    const startImport = findButton(view, '启动导入')
    expect(startImport).toBeDefined()
    expect(startImport?.attributes('disabled')).toBeDefined()
    await setupState(view).startImport()
    await flushMany()
    expect(api.createJob).not.toHaveBeenCalled()
  })
})

describe('Task C 返修：复核锁定态只读与同页身份切换', () => {
  it('锁定态准备/检查写入口全部禁用或拒绝，指定复核人驳回/通过按钮保持可用', async () => {
    setIdentity('102')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
    ])
    api.createJob.mockResolvedValue(makeJob(90, 'PRECHECK', 'RUNNING'))
    api.getJob.mockResolvedValue(makeJob(90, 'PRECHECK', 'RUNNING'))
    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeUndefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeUndefined()

    const state = setupState(view)
    await state.viewStep(0)
    await flushPromises()

    const checkboxes = view.findAll('input[type="checkbox"]')
    expect(checkboxes.length).toBeGreaterThan(0)
    expect(checkboxes.every((checkbox) => checkbox.attributes('disabled') !== undefined)).toBe(true)
    for (const label of ['下载模板', '上传', '保存草稿到服务端', '启动预检查', '启动导入']) {
      const button = findButton(view, label)
      expect(button, label).toBeDefined()
      expect(button?.attributes('disabled'), label).toBeDefined()
    }

    const openSpy = vi.spyOn(window, 'open').mockReturnValue({
      opener: null,
      close: vi.fn(),
      location: { href: '' }
    } as unknown as Window)
    await state.openExcelEditor('CURRENCY')
    await state.uploadOne(new File(['x'], 'CURRENCY.xlsx'))
    await state.downloadTemplates()
    await state.saveSelectionDraft()
    await state.startCheck()
    await state.startImport()
    await state.nextStep()
    await flushPromises()

    expect(openSpy).not.toHaveBeenCalled()
    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.downloadTemplates).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
    expect(api.goToStep).not.toHaveBeenCalled()
    openSpy.mockRestore()
  })

  it('同页身份切换立即刷新指定复核人操作权限（writeTestIdentity 通知）', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
    ])
    const view = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeDefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeDefined()

    writeTestIdentity({ tenantId: '1', userId: '102' })
    await flushPromises()
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeUndefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeUndefined()

    writeTestIdentity({ tenantId: '1', userId: '101' })
    await flushPromises()
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeDefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeDefined()
  })

  it('同页身份切换立即刷新复核候选人过滤，并响应原生 storage 事件', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    await (setupState(view).nextStep as () => Promise<void>)()
    await flushMany()
    const values = (): string[] => view.find('[data-testid="review-dialog"]')
      .findAll('input[type="radio"]')
      .map((input) => String(input.attributes('value')))
    expect(values()).toEqual(['102', '103'])

    writeTestIdentity({ tenantId: '1', userId: '102' })
    await flushPromises()
    expect(values()).toEqual(['101', '103'])

    setIdentity('103')
    window.dispatchEvent(new StorageEvent('storage', { key: TEST_IDENTITY_STORAGE_KEY }))
    await flushPromises()
    expect(values()).toEqual(['101', '102'])
  })
})

describe('Task C 返修：复核快照 fence 与候选人请求竞态', () => {
  it('旧任务快照晚于分配响应返回时不得撤销 PENDING_REVIEW、只读锁定与复核权限', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    api.assignReviewer.mockResolvedValue(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    const view = await mountWizard(importTask({ currentStep: 'PRECHECK' }))
    const state = setupState(view)
    const staleGate = deferred<Task>()
    api.getTask.mockReturnValueOnce(staleGate.promise)
    const staleRefresh = state.refreshTaskSnapshot() as Promise<unknown>
    await flushPromises()

    await (state.nextStep as () => Promise<void>)()
    await flushMany()
    const radio = view.find('input[type="radio"][value="102"]')
    expect(radio.exists()).toBe(true)
    await radio.setValue(true)
    await flushPromises()
    await findButton(view, '确认提交')!.trigger('click')
    await flushMany()

    expect(state.task?.reviewStatus).toBe('PENDING_REVIEW')
    expect(state.stepIndex).toBe(2)

    staleGate.resolve(importTask({ currentStep: 'PRECHECK' }))
    await staleRefresh
    await flushMany()

    expect(state.task?.reviewStatus).toBe('PENDING_REVIEW')
    expect(state.stepIndex).toBe(2)
    const checkboxes = view.findAll('input[type="checkbox"]')
    expect(checkboxes.length).toBeGreaterThan(0)
    expect(checkboxes.every((checkbox) => checkbox.attributes('disabled') !== undefined)).toBe(true)
    expect(findButton(view, '下载模板')?.attributes('disabled')).toBeDefined()
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeDefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeDefined()
    expect(view.text()).toContain('已提交复核，仅指定复核人可驳回或通过并发布。')

    writeTestIdentity({ tenantId: '1', userId: '102' })
    await flushPromises()
    expect(findButton(view, '驳回')?.attributes('disabled')).toBeUndefined()
    expect(findButton(view, '通过并发布')?.attributes('disabled')).toBeUndefined()
  })

  it('旧任务快照晚于驳回响应返回时不得撤销 REJECTED 与回到 UPLOAD 的新状态', async () => {
    setIdentity('102')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    const staleTask = importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    })
    api.rejectReview.mockResolvedValue(importTask({
      currentStep: 'UPLOAD',
      reviewStatus: 'REJECTED',
      rejectReason: '材料不完整',
      rejectedAt: '2026-12-20T02:00:00',
      rejectedImportJobId: 12,
      reviewerId: null,
      reviewerName: null,
      submitterId: null
    }))
    const view = await mountWizard(staleTask)
    const state = setupState(view)
    const staleGate = deferred<Task>()
    api.getTask.mockReturnValueOnce(staleGate.promise)
    const staleRefresh = state.refreshTaskSnapshot() as Promise<unknown>
    await flushPromises()

    await findButton(view, '驳回')!.trigger('click')
    await flushMany()
    expect(state.task?.reviewStatus).toBe('REJECTED')
    expect(state.stepIndex).toBe(0)

    staleGate.resolve(staleTask)
    await staleRefresh
    await flushMany()

    expect(state.task?.reviewStatus).toBe('REJECTED')
    expect(state.stepIndex).toBe(0)
    expect(state.checkJob).toBeNull()
    expect(view.text()).toContain('材料不完整')
  })

  it('复核候选人请求 last-wins：旧请求晚到不覆盖最新候选人', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    const first = deferred<Reviewer[]>()
    const second = deferred<Reviewer[]>()
    api.listReviewers.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    const view = await mountWizard(importTask({ currentStep: 'REVIEW' }))
    const state = setupState(view)

    state.openReviewDialog()
    await flushPromises()
    state.closeReviewDialog()
    await flushPromises()
    state.openReviewDialog()
    await flushPromises()
    expect(api.listReviewers).toHaveBeenCalledTimes(2)

    const values = (): string[] => view.find('[data-testid="review-dialog"]')
      .findAll('input[type="radio"]')
      .map((input) => String(input.attributes('value')))

    second.resolve([
      { id: '102', name: '复核人02' },
      { id: '103', name: '复核人03' }
    ])
    await flushMany()
    expect(values()).toEqual(['102', '103'])

    first.resolve([
      { id: '101', name: '复核人01' },
      { id: '102', name: '复核人02' }
    ])
    await flushMany()
    expect(values()).toEqual(['102', '103'])
    expect(state.reviewersLoading).toBe(false)
  })

  it('同任务失效候选人请求 reject 时记录日志且不污染最新 UI', async () => {
    setIdentity('101')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:01:00' }),
      makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0, createdAt: '2026-12-20T02:02:00' })
    ])
    const first = deferred<Reviewer[]>()
    const second = deferred<Reviewer[]>()
    api.listReviewers.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    const view = await mountWizard(importTask({ currentStep: 'REVIEW' }))
    const state = setupState(view)

    state.openReviewDialog()
    await flushPromises()
    state.closeReviewDialog()
    await flushPromises()
    state.openReviewDialog()
    await flushPromises()
    expect(api.listReviewers).toHaveBeenCalledTimes(2)

    const values = (): string[] => view.find('[data-testid="review-dialog"]')
      .findAll('input[type="radio"]')
      .map((input) => String(input.attributes('value')))

    second.resolve([
      { id: '102', name: '复核人02' },
      { id: '103', name: '复核人03' }
    ])
    await flushMany()
    expect(values()).toEqual(['102', '103'])
    vi.mocked(ElMessage.error).mockClear()
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})

    first.reject(new Error('old candidate request failed'))
    await flushMany()

    expect(consoleSpy).toHaveBeenCalled()
    expect(values()).toEqual(['102', '103'])
    expect(state.reviewersLoading).toBe(false)
    expect(state.reviewersLoadError).toBeNull()
    expect(ElMessage.error).not.toHaveBeenCalled()
    expect(view.text()).not.toContain('复核候选人加载失败')
    consoleSpy.mockRestore()
  })

  it('旧代次复核请求失败时记录异常日志且不向新任务弹错', async () => {
    setIdentity('102')
    const pendingTask = importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101,
      title: '旧任务'
    })
    api.listJobs.mockImplementation((id: number | string) => Promise.resolve(
      String(id) === '4'
        ? []
        : [
            makeJob(11, 'PRECHECK', 'COMPLETED', { errorCount: 0 }),
            makeJob(12, 'IMPORT', 'COMPLETED', { errorCount: 0 })
          ]
    ))
    const rejectGate = deferred<Task>()
    api.rejectReview.mockReturnValueOnce(rejectGate.promise)
    const view = await mountWizard(pendingTask)
    api.getTask.mockImplementation((id: number | string) => Promise.resolve(
      String(id) === '4'
        ? importTask({ id: 4, title: '新任务', currentStep: 'UPLOAD' })
        : pendingTask
    ))
    const state = setupState(view)
    vi.mocked(ElMessage.error).mockClear()
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})

    const rejectPromise = state.rejectReviewAction() as Promise<void>
    await flushPromises()
    expect(api.rejectReview).toHaveBeenCalledTimes(1)

    routeHolder.route.query.taskId = '4'
    await flushMany()
    expect(state.task?.id).toBe(4)

    rejectGate.reject(new Error('old task reject failed'))
    await rejectPromise
    await flushPromises()

    expect(consoleSpy).toHaveBeenCalled()
    expect(ElMessage.error).not.toHaveBeenCalled()
    expect(state.task?.id).toBe(4)
    expect(state.task?.title).toBe('新任务')
    consoleSpy.mockRestore()
  })
})

describe('Task C：任务中心“待我复核”使用后端过滤与导入向导入口', () => {
  const TableStub = defineComponent({
    props: { data: { type: Array as unknown as PropType<unknown[]>, default: () => [] } },
    provide(): { elTableRows: () => unknown[] } {
      const vm = this
      return { elTableRows: () => vm.data }
    },
    template: '<div class="table-stub"><slot v-if="!(data && data.length)" name="empty" /><slot v-else /></div>'
  })
  const ColumnStub = defineComponent({
    inject: ['elTableRows'],
    template: '<span class="col-stub"><template v-for="(row, i) in elTableRows()" :key="i"><slot :row="row" /></template></span>'
  })
  const centerStubs = {
    'el-alert': true,
    'el-button': { template: '<button v-bind="$attrs"><slot /></button>' },
    'el-input': { template: '<input />' },
    'el-select': { template: '<select><slot /></select>' },
    'el-option': { props: ['label', 'value'], template: '<option :value="value">{{ label }}</option>' },
    'el-table': TableStub,
    'el-table-column': ColumnStub,
    'el-tag': { template: '<span><slot /></span>' },
    'el-progress': true,
    'el-pagination': true,
    'el-dialog': { template: '<div><slot /><slot name="footer" /></div>' },
    'el-form': { template: '<form><slot /></form>' },
    'el-form-item': { template: '<div><slot /></div>' },
    'el-radio-group': { template: '<div><slot /></div>' },
    'el-radio': { template: '<label><slot /></label>' },
    'el-empty': true
  }

  it('点击“待我复核”向 listTasks 传 review=PENDING_MINE；入口复用导入向导 /import?taskId=', async () => {
    const summary: TaskSummary = {
      task: importTask({
        currentStep: 'REVIEW',
        reviewStatus: 'PENDING_REVIEW',
        reviewerId: 101,
        reviewerName: '复核人01',
        submitterId: 102
      }),
      itemCount: 1,
      fileCount: 0,
      latestJob: null
    }
    api.listTasks.mockResolvedValue({
      content: [summary],
      totalElements: 1,
      totalPages: 1,
      number: 0,
      size: 10,
      numberOfElements: 1,
      first: true,
      last: true,
      empty: false
    })
    const pinia = createPinia()
    setActivePinia(pinia)
    const view = mount(TaskCenterView, { global: { plugins: [pinia], stubs: centerStubs } })
    mountedWrappers.push(view)
    await flushPromises()

    expect(api.listTasks).toHaveBeenCalledWith({ page: 0, size: 10 }, expect.objectContaining({ useTestIdentity: true }))
    const filterButton = findButton(view, '待我复核')
    expect(filterButton).toBeDefined()
    await filterButton!.trigger('click')
    await flushPromises()

    expect(api.listTasks).toHaveBeenLastCalledWith(
      { page: 0, size: 10, review: 'PENDING_MINE' },
      expect.objectContaining({ useTestIdentity: true })
    )
    const titleButton = view.findAll('button').find((button) => button.text().includes('导入任务'))
    expect(titleButton).toBeDefined()
    await titleButton!.trigger('click')
    await flushPromises()

    expect(routerMock.push).toHaveBeenCalledWith({ name: 'import-wizard', query: { taskId: '3' } })
    expect(useTaskStore().total).toBe(1)
  })
})
