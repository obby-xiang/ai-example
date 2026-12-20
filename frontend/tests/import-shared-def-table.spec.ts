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

const message = vi.hoisted(() => ({success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn()}))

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
    ElMessage: message,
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
import type { ConfigDefinition } from '@/types/definition'
import type { Job } from '@/types/job'
import type { Task, TaskFile } from '@/types/task'

const DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '币种字典',
    sortOrder: 1,
    fields: [
      {defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1},
      {defCode: 'CURRENCY', code: 'name', label: '名称', fieldType: 'STRING', required: false, key: false, sortOrder: 2}
    ]
  },
  {
    code: 'COUNTRY',
    name: '国家',
    level: 'COUNTRY',
    description: '国家字典',
    sortOrder: 2,
    fields: [
      {defCode: 'COUNTRY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}
    ]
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
    currentStep: 'UPLOAD',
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

function stagingRow(rowKey: string, defCode = 'CURRENCY') {
  return {
    id: rowKey,
    taskId: 3,
    defCode,
    opType: 'UPSERT',
    rowKey,
    scopeType: 'GLOBAL',
    dataJson: JSON.stringify({code: rowKey, name: `名称-${rowKey}`}),
    status: 'STAGED'
  }
}

function pageOf(rows: unknown[], page: number, totalElements: number, totalPages: number) {
  return {
    content: rows,
    totalElements,
    totalPages,
    number: page,
    size: 50,
    numberOfElements: rows.length,
    first: page === 0,
    last: page + 1 >= totalPages,
    empty: rows.length === 0
  }
}

interface WizardState extends Record<string, unknown> {
  stepIndex: number
  task: Task | null
  checkJob: Job | null
  importJob: Job | null
  publishJob: Job | null
  stagingSummary: Array<{defCode: string; rowCount: number}>
  stagingDetails: Record<string, unknown>
  previewStagingDetails: unknown
  viewStep: (index: number) => Promise<void>
  loadStaging: () => Promise<void>
  onDefExpandChange: (row: {code: string}, expanded: boolean) => void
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

function selectorOf(view: VueWrapper) {
  const selectors = view.findAllComponents({name: 'DefSelector'})
  expect(selectors).toHaveLength(1)
  return selectors[0]!
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  localStorage.setItem('test-identity', JSON.stringify({tenantId: '1', userId: '101'}))
  routeHolder.route.query.taskId = '3'
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  for (const fn of Object.values(message)) {
    fn.mockClear()
  }
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([file()])
  api.listJobs.mockResolvedValue([
    makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
    makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
  ])
  api.getIssues.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.getDiff.mockResolvedValue({items: [{defCode: 'CURRENCY', rowCount: 120}]})
  api.getDiffRows.mockResolvedValue(pageOf([], 0, 0, 0))
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue(importTask())
  api.selectDefs.mockResolvedValue(importTask())
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask({currentStep: step})))
  api.createJob.mockResolvedValue(makeJob(21, 'PRECHECK', 'RUNNING'))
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

describe('导入共享配置项表格：单实例、步骤状态列与只读控制', () => {
  it('准备/检查/复核/发布保持同一 DefSelector 实例；状态列随步骤切换，复核与发布只读', async () => {
    const view = await mountWizard(importTask({currentStep: 'UPLOAD'}))
    const state = stateOf(view)
    expect(state.stepIndex).toBe(0)

    const selector = selectorOf(view)
    const uid = selector.vm.$.uid
    expect(selector.props('showEditAction')).toBe(true)
    expect(selector.props('showStatus')).toBe(true)
    expect(selector.props('statusLabel')).toBe('状态')
    expect(selector.props('showExpand')).toBe(false)
    expect(selector.props('disabled')).toBe(false)
    expect(selector.props('selectionDisabled')).toBe(false)
    expect(selector.props('editDisabled')).toBe(false)

    const statusCell = (code: string): string => {
      const cell = selector.find(`.def-status-cell[data-def-code="${code}"]`)
      expect(cell.exists(), code).toBe(true)
      return cell.text()
    }
    expect(statusCell('CURRENCY')).toContain('已上传')
    expect(statusCell('COUNTRY')).toContain('未上传')
    const currencyEdit = selector.findAll('.def-edit-action')
        .find((button) => button.attributes('data-def-code') === 'CURRENCY')!
    expect(currencyEdit.attributes('disabled')).toBeUndefined()

    await state.viewStep(1)
    await flushMany()
    expect(state.stepIndex).toBe(1)
    expect(selectorOf(view).vm.$.uid).toBe(uid)
    expect(selector.props('selectionDisabled')).toBe(true)
    expect(selector.props('editDisabled')).toBe(false)
    expect(statusCell('CURRENCY')).toContain('已上传')
    expect(statusCell('CURRENCY')).toContain('预检通过')

    await state.viewStep(2)
    await flushMany()
    expect(state.stepIndex).toBe(2)
    expect(selectorOf(view).vm.$.uid).toBe(uid)
    expect(selector.props('selectionDisabled')).toBe(true)
    expect(selector.props('editDisabled')).toBe(true)
    expect(statusCell('CURRENCY')).toContain('未提交复核')

    await state.viewStep(3)
    await flushMany()
    expect(state.stepIndex).toBe(3)
    expect(selectorOf(view).vm.$.uid).toBe(uid)
    expect(selector.props('showExpand')).toBe(true)
    expect(selector.props('selectionDisabled')).toBe(true)
    expect(selector.props('editDisabled')).toBe(true)
    expect(statusCell('CURRENCY')).toContain('导入通过')
    expect(statusCell('CURRENCY')).toContain('待发布')
    expect(statusCell('CURRENCY')).toContain('120 行暂存')

    const editButtons = selector.findAll('.def-edit-action')
    expect(editButtons.length).toBeGreaterThan(0)
    expect(editButtons.every((button) => button.attributes('disabled') !== undefined)).toBe(true)
  })

  it('检查步骤状态列显示预检错误信息；复核步骤显示复核状态', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {errorCount: 1, resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'})
    ])
    api.getIssues.mockResolvedValue({
      content: [{severity: 'ERROR', defCode: 'CURRENCY', message: '币种编码必填'}],
      totalElements: 1,
      totalPages: 1,
      number: 0,
      size: 50,
      numberOfElements: 1,
      first: true,
      last: true,
      empty: false
    })
    const checkView = await mountWizard(importTask({currentStep: 'PRECHECK'}))
    const checkSelector = selectorOf(checkView)
    const checkCell = checkSelector.find('.def-status-cell[data-def-code="CURRENCY"]')
    expect(checkCell.text()).toContain('预检失败')
    expect(checkCell.text()).toContain('币种编码必填')

    wrapper?.unmount()
    api.getIssues.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
    const reviewView = await mountWizard(importTask({
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    const reviewSelector = selectorOf(reviewView)
    expect(reviewSelector.find('.def-status-cell[data-def-code="CURRENCY"]').text()).toContain('待复核')
    expect(reviewSelector.props('disabled')).toBe(true)
  })
})

describe('发布步骤：暂存摘要与按需分页行明细', () => {
  it('初始只加载摘要不加载行；展开行后分页加载明细，翻页与失败状态可见', async () => {
    api.getTask.mockResolvedValue(importTask({
      currentStep: 'PUBLISH',
      reviewStatus: 'APPROVED',
      reviewerId: 102,
      reviewerName: '复核人02',
      submitterId: 101
    }))
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    api.getDiffRows.mockImplementation((_jobId: number | string, defCode: string, page = 0) => {
      if (defCode === 'CURRENCY' && page === 0) {
        return Promise.resolve(pageOf([stagingRow('K1')], 0, 120, 3))
      }
      if (defCode === 'CURRENCY' && page === 1) {
        return Promise.resolve(pageOf([stagingRow('K51')], 1, 120, 3))
      }
      return Promise.resolve(pageOf([], page, 120, 3))
    })

    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.stepIndex).toBe(3)
    expect(api.getDiff).toHaveBeenCalledWith(12, expect.objectContaining({useTestIdentity: true}))
    expect(state.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 120}])
    expect(api.getDiffRows).not.toHaveBeenCalled()
    const selector = selectorOf(view)
    expect(selector.props('showExpand')).toBe(true)
    expect(selector.find('.def-status-cell[data-def-code="CURRENCY"]').text()).toContain('120 行暂存')

    const expandIcons = selector.findAll('.el-table__body-wrapper .el-table__expand-icon')
    expect(expandIcons.length).toBeGreaterThan(0)
    await expandIcons[0]!.trigger('click')
    await flushMany()

    expect(api.getDiffRows).toHaveBeenCalledWith(12, 'CURRENCY', 0, 50, expect.objectContaining({useTestIdentity: true}))
    const detail = selector.find('[data-testid="staging-detail"][data-def-code="CURRENCY"]')
    expect(detail.exists()).toBe(true)
    expect(detail.text()).toContain('K1')
    expect(detail.text()).toContain('名称-K1')
    expect(detail.text()).toContain('第 1/3 页，共 120 行')

    await detail.get('[data-testid="staging-detail-next"]').trigger('click')
    await flushMany()
    expect(api.getDiffRows).toHaveBeenCalledWith(12, 'CURRENCY', 1, 50, expect.objectContaining({useTestIdentity: true}))
    const secondDetail = selector.find('[data-testid="staging-detail"][data-def-code="CURRENCY"]')
    expect(secondDetail.text()).toContain('K51')
    expect(secondDetail.text()).toContain('第 2/3 页，共 120 行')
    expect(secondDetail.get('[data-testid="staging-detail-prev"]').attributes('disabled')).toBeUndefined()

    api.getDiffRows.mockRejectedValueOnce(new Error('rows down'))
    await secondDetail.get('[data-testid="staging-detail-next"]').trigger('click')
    await flushMany()
    const errorDetail = selector.find('[data-testid="staging-detail"][data-def-code="CURRENCY"]')
    expect(errorDetail.text()).toContain('暂存明细加载失败')
    expect(errorDetail.find('[data-testid="staging-detail-error"]').exists()).toBe(true)
    const failedState = state.stagingDetails.CURRENCY as {
      page: number; rows: Array<{rowKey: string}>; totalPages: number; totalElements: number
    }
    expect(failedState.page).toBe(1)
    expect(failedState.rows.map((row) => row.rowKey)).toEqual(['K51'])
    expect(failedState.totalPages).toBe(3)
    expect(failedState.totalElements).toBe(120)
  })

  it('旧数组摘要/畸形摘要 fail-closed：清空摘要并提示，不调用行明细', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValue([])
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.stagingSummary).toEqual([])
    expect(api.getDiffRows).not.toHaveBeenCalled()
    expect(message.error).toHaveBeenCalled()

    wrapper?.unmount()
    api.getDiff.mockResolvedValue({items: 'not-an-array'})
    const second = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    expect(stateOf(second).stagingSummary).toEqual([])
    expect(api.getDiffRows).not.toHaveBeenCalled()
  })
})

describe('I-1 暂存摘要与明细的单调请求 fence', () => {
  function deferred<T>() {
    let resolve!: (value: T) => void
    let reject!: (reason?: unknown) => void
    const promise = new Promise<T>((res, rej) => {
      resolve = res
      reject = rej
    })
    return {promise, resolve, reject}
  }

  it('loadStaging 并发请求 last-wins：旧摘要晚到不得覆盖新摘要', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValueOnce({items: [{defCode: 'CURRENCY', rowCount: 1}]})
    const first = deferred<{items: Array<{defCode: string; rowCount: number}>}>()
    const second = deferred<{items: Array<{defCode: string; rowCount: number}>}>()
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 1}])

    api.getDiff.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    const firstLoad = state.loadStaging()
    const secondLoad = state.loadStaging()
    second.resolve({items: [{defCode: 'CURRENCY', rowCount: 20}]})
    await secondLoad
    await flushMany()
    expect(state.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 20}])

    first.resolve({items: [{defCode: 'CURRENCY', rowCount: 10}]})
    await firstLoad
    await flushMany()
    expect(state.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 20}])
  })

  it('loadStaging 校验当前 IMPORT 作业身份：同任务换作业后旧摘要响应不得覆盖', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValueOnce({items: [{defCode: 'CURRENCY', rowCount: 1}]})
    const oldDiff = deferred<{items: Array<{defCode: string; rowCount: number}>}>()
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 1}])

    api.getDiff.mockReturnValueOnce(oldDiff.promise)
    const oldLoad = state.loadStaging()
    await flushPromises()

    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
      makeJob(13, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T03:00:00'})
    ])
    window.dispatchEvent(new Event('focus'))
    await flushMany()

    oldDiff.resolve({items: [{defCode: 'CURRENCY', rowCount: 99}]})
    await oldLoad
    await flushMany()
    expect(state.stagingSummary).toEqual([])
  })

  it('清空明细序号后旧 getDiffRows 响应（即使新请求同页）不得覆盖新明细', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValue({items: [{defCode: 'CURRENCY', rowCount: 1}]})
    const oldRows = deferred<ReturnType<typeof pageOf>>()
    const newRows = deferred<ReturnType<typeof pageOf>>()
    const view = await mountWizard()
    const state = stateOf(view)

    api.getDiffRows.mockReturnValueOnce(oldRows.promise).mockReturnValueOnce(newRows.promise)
    state.onDefExpandChange({code: 'CURRENCY'}, true)
    await flushPromises()
    await state.loadStaging()
    expect(state.stagingDetails).toEqual({})

    state.onDefExpandChange({code: 'CURRENCY'}, true)
    await flushPromises()
    newRows.resolve(pageOf([stagingRow('B')], 0, 1, 1))
    await flushMany()
    const detailAfterNew = state.stagingDetails.CURRENCY as {rows: Array<{rowKey: string}>}
    expect(detailAfterNew.rows.map((row) => row.rowKey)).toEqual(['B'])

    oldRows.resolve(pageOf([stagingRow('A')], 0, 1, 1))
    await flushMany()
    const detailAfterOld = state.stagingDetails.CURRENCY as {rows: Array<{rowKey: string}>}
    expect(detailAfterOld.rows.map((row) => row.rowKey)).toEqual(['B'])
  })
})

describe('M-1 明细分页元数据严格校验', () => {
  it('缺失分页元数据或非法元数据不得显示为空成功，应进入错误态', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValue({items: [{defCode: 'CURRENCY', rowCount: 1}]})
    api.getDiffRows.mockResolvedValueOnce({content: []})
    const view = await mountWizard()
    const state = stateOf(view)
    const selector = selectorOf(view)
    await selector.findAll('.el-table__body-wrapper .el-table__expand-icon')[0]!.trigger('click')
    await flushMany()

    const detail = state.stagingDetails.CURRENCY as {error: string | null; rows: unknown[]}
    expect(detail.error).not.toBeNull()
    expect(detail.rows).toEqual([])
    const detailDom = selector.find('[data-testid="staging-detail"][data-def-code="CURRENCY"]')
    expect(detailDom.find('[data-testid="staging-detail-error"]').exists()).toBe(true)
    expect(detailDom.text()).toContain('暂存明细加载失败')

    wrapper?.unmount()
    api.getDiffRows.mockResolvedValueOnce({
      content: [],
      totalElements: 0,
      totalPages: 0,
      number: 0,
      size: 0,
      numberOfElements: 0,
      first: true,
      last: true,
      empty: true
    })
    const second = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const secondState = stateOf(second)
    const secondSelector = selectorOf(second)
    await secondSelector.findAll('.el-table__body-wrapper .el-table__expand-icon')[0]!.trigger('click')
    await flushMany()
    const secondDetail = secondState.stagingDetails.CURRENCY as {error: string | null}
    expect(secondDetail.error).not.toBeNull()
  })

  it('分页一致性：totalPages 与 ceil(totalElements/size)、first/last 与 number/totalPages 不一致时失败关闭；数字字符串按协议接受', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValue({items: [{defCode: 'CURRENCY', rowCount: 120}]})
    const malformed = [
      {...pageOf([stagingRow('K1')], 0, 120, 3), totalPages: 1, last: true},
      {...pageOf([stagingRow('K1')], 0, 120, 3), first: false},
      {...pageOf([stagingRow('K1')], 0, 120, 3), last: true}
    ]
    for (const result of malformed) {
      api.getDiffRows.mockResolvedValueOnce(result)
      const view = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
      const state = stateOf(view)
      const selector = selectorOf(view)
      await selector.findAll('.el-table__body-wrapper .el-table__expand-icon')[0]!.trigger('click')
      await flushMany()
      const detail = state.stagingDetails.CURRENCY as {error: string | null}
      expect(detail.error).not.toBeNull()
      wrapper?.unmount()
    }

    api.getDiffRows.mockResolvedValueOnce({
      content: [stagingRow('K1')],
      totalElements: '120',
      totalPages: '3',
      number: '0',
      size: '50',
      numberOfElements: '1',
      first: true,
      last: false,
      empty: false
    })
    const validView = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const validState = stateOf(validView)
    const validSelector = selectorOf(validView)
    await validSelector.findAll('.el-table__body-wrapper .el-table__expand-icon')[0]!.trigger('click')
    await flushMany()
    const validDetail = validState.stagingDetails.CURRENCY as {
      error: string | null; rows: Array<{rowKey: string}>; totalPages: number
    }
    expect(validDetail.error).toBeNull()
    expect(validDetail.rows.map((row) => row.rowKey)).toEqual(['K1'])
    expect(validDetail.totalPages).toBe(3)
  })
})

describe('K3 I-1 暂存摘要 rowCount 兼容 Long 十进制字符串', () => {
  it('rowCount 为 Long 十进制字符串："120" 与 "0" 归一为 number 并正常展示', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockResolvedValueOnce({items: [{defCode: 'CURRENCY', rowCount: '120'}]})
    const view = await mountWizard()
    const state = stateOf(view)
    expect(state.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 120}])
    expect(typeof (state.stagingSummary[0] as {rowCount: unknown}).rowCount).toBe('number')
    expect(selectorOf(view).find('.def-status-cell[data-def-code="CURRENCY"]').text()).toContain('120 行暂存')
    expect(view.find('.el-card').text()).toContain('暂存摘要已加载')

    wrapper?.unmount()
    api.getDiff.mockResolvedValueOnce({items: [{defCode: 'CURRENCY', rowCount: '0'}]})
    const zeroView = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const zeroState = stateOf(zeroView)
    expect(zeroState.stagingSummary).toEqual([{defCode: 'CURRENCY', rowCount: 0}])
    const zeroSelector = selectorOf(zeroView)
    expect(zeroSelector.find('.def-status-cell[data-def-code="CURRENCY"]').text()).toContain('0 行暂存')
    expect(zeroSelector.find('.def-status-cell[data-def-code="COUNTRY"]').text()).toContain('暂无暂存')
  })

  it('rowCount 非法 number/字符串（负数、小数、非有限、空串、畸形）失败关闭', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const invalidValues: unknown[] = [
      -1, 1.5, Number.POSITIVE_INFINITY, Number.NaN,
      '-1', '1.5', 'Infinity', 'NaN', '', '12abc', '0x10', '1e2', ' 120', '001'
    ]
    for (const rowCount of invalidValues) {
      api.getDiff.mockResolvedValueOnce({items: [{defCode: 'CURRENCY', rowCount}]})
      message.error.mockClear()
      const view = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
      const state = stateOf(view)
      expect(state.stagingSummary).toEqual([])
      expect(view.find('[data-testid="staging-summary-error"]').exists()).toBe(true)
      expect(message.error).toHaveBeenCalled()
      wrapper?.unmount()
    }
  })
})

describe('M-2 未知/失败与真实未上传/0 行/无暂存分别展示', () => {
  function deferred<T>() {
    let resolve!: (value: T) => void
    let reject!: (reason?: unknown) => void
    const promise = new Promise<T>((res, rej) => {
      resolve = res
      reject = rej
    })
    return {promise, resolve, reject}
  }

  it('文件清单未知/刷新失败时上传状态显示未知而非未上传', async () => {
    const view = await mountWizard(importTask({currentStep: 'UPLOAD'}))
    const selector = selectorOf(view)
    const cellText = (code: string): string =>
      selector.find(`.def-status-cell[data-def-code="${code}"]`).text()
    expect(cellText('CURRENCY')).toContain('已上传')
    expect(cellText('COUNTRY')).toContain('未上传')

    api.getFiles.mockRejectedValueOnce(new Error('files down'))
    window.dispatchEvent(new Event('focus'))
    await flushMany()

    expect(cellText('CURRENCY')).toContain('上传状态未知')
    expect(cellText('CURRENCY')).not.toContain('未上传')
    expect(cellText('COUNTRY')).toContain('上传状态未知')
    expect(cellText('COUNTRY')).not.toContain('未上传')
  })

  it('暂存加载中、失败、真实 0 行与无暂存分别展示', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const gate = deferred<{items: Array<{defCode: string; rowCount: number}>}>()
    api.getDiff.mockReturnValueOnce(gate.promise)
    const view = await mountWizard()
    const selector = selectorOf(view)
    const cellText = (code: string): string =>
      selector.find(`.def-status-cell[data-def-code="${code}"]`).text()
    expect(cellText('CURRENCY')).toContain('暂存加载中')
    expect(cellText('CURRENCY')).not.toContain('暂无暂存')

    gate.resolve({items: [{defCode: 'CURRENCY', rowCount: 0}]})
    await flushMany()
    expect(cellText('CURRENCY')).toContain('0 行暂存')
    expect(cellText('COUNTRY')).toContain('暂无暂存')

    wrapper?.unmount()
    api.getDiff.mockRejectedValueOnce(new Error('diff down'))
    const failedView = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const failedSelector = selectorOf(failedView)
    const failedText = failedSelector.find('.def-status-cell[data-def-code="CURRENCY"]').text()
    expect(failedText).toContain('暂存加载失败')
    expect(failedText).not.toContain('暂无暂存')
    expect(failedText).not.toContain('0 行暂存')
  })

  it('同任务换 IMPORT 作业后旧摘要失效，暂存状态显示未知而非暂无暂存', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const view = await mountWizard()
    const selector = selectorOf(view)
    expect(selector.find('.def-status-cell[data-def-code="CURRENCY"]').text()).toContain('120 行暂存')

    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
      makeJob(13, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T03:00:00'})
    ])
    window.dispatchEvent(new Event('focus'))
    await flushMany()
    const text = selector.find('.def-status-cell[data-def-code="CURRENCY"]').text()
    expect(text).toContain('暂存状态未知')
    expect(text).not.toContain('暂无暂存')
  })
})

describe('Minor-3 发布卡片主体：失败/未知不显示“暂无数据”', () => {
  it('暂存摘要加载失败与作业变更未知时卡片主体分别显示失败/未知；合法空摘要才显示暂无数据', async () => {
    api.getTask.mockResolvedValue(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    api.getDiff.mockRejectedValueOnce(new Error('diff down'))
    const failedView = await mountWizard()
    const failedCardText = failedView.find('.el-card').text()
    expect(failedCardText).toContain('暂存摘要加载失败')
    expect(failedCardText).not.toContain('暂存区暂无数据')
    expect(failedView.find('[data-testid="staging-summary-error"]').exists()).toBe(true)

    wrapper?.unmount()
    api.getDiff.mockResolvedValue({items: [{defCode: 'CURRENCY', rowCount: 120}]})
    const unknownView = await mountWizard()
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
      makeJob(13, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T03:00:00'})
    ])
    window.dispatchEvent(new Event('focus'))
    await flushMany()
    const unknownCardText = unknownView.find('.el-card').text()
    expect(unknownCardText).toContain('暂存摘要尚未加载或当前导入作业已变更')
    expect(unknownCardText).not.toContain('暂存区暂无数据')
    expect(unknownView.find('[data-testid="staging-summary-unknown"]').exists()).toBe(true)

    wrapper?.unmount()
    api.getDiff.mockResolvedValueOnce({items: []})
    const emptyView = await mountWizard(importTask({currentStep: 'PUBLISH', reviewStatus: 'APPROVED'}))
    const emptyCardText = emptyView.find('.el-card').text()
    expect(emptyCardText).toContain('暂存区暂无数据')
    expect(emptyView.find('.el-empty').exists()).toBe(true)
  })
})
