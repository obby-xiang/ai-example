import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { applyLocale } from '@/locales'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'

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
import type { ConfigDefinition } from '@/types/definition'
import type { Job, ValidationIssue } from '@/types/job'
import type { Task, TaskFile } from '@/types/task'

const DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '币种字典',
    sortOrder: 1,
    fields: [{defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}]
  },
  {
    code: 'COUNTRY',
    name: '国家',
    level: 'COUNTRY',
    description: '国家字典',
    sortOrder: 2,
    fields: [{defCode: 'COUNTRY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}]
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

function issue(defCode: string, message: string, severity: ValidationIssue['severity'] = 'ERROR'): ValidationIssue {
  return {jobId: 11, defCode, severity, message}
}

function issuePage(content: ValidationIssue[], page: number, totalElements: number, totalPages: number, size = 200) {
  return {
    content,
    totalElements,
    totalPages,
    number: page,
    size,
    numberOfElements: content.length,
    first: page === 0,
    last: page + 1 >= totalPages,
    empty: content.length === 0
  }
}

function emptyIssuePage() {
  return issuePage([], 0, 0, 0)
}

interface WizardState extends Record<string, unknown> {
  stepIndex: number
  checkIssues: ValidationIssue[]
  refreshIssues: (kind: 'check' | 'import' | 'publish', jobId: number | string) => Promise<void>
}

function stateOf(wrapper: VueWrapper): WizardState {
  return (wrapper.vm as unknown as {$: {setupState: WizardState}}).$.setupState
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return {promise, resolve, reject}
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

function statusCellText(view: VueWrapper, code = 'CURRENCY'): string {
  const selector = view.findComponent({name: 'DefSelector'})
  const cell = selector.find(`.def-status-cell[data-def-code="${code}"]`)
  expect(cell.exists(), code).toBe(true)
  return cell.text()
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  localStorage.setItem('test-identity', JSON.stringify({tenantId: '1', userId: '101'}))
  routeHolder.route.query.taskId = '3'
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([file()])
  api.listJobs.mockResolvedValue([
    makeJob(11, 'PRECHECK', 'COMPLETED', {resultJson: precheckResult(), createdAt: '2026-12-20T02:01:00'}),
    makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
  ])
  api.getIssues.mockResolvedValue(emptyIssuePage())
  api.getDiff.mockResolvedValue({items: []})
  api.getDiffRows.mockResolvedValue(issuePage([], 0, 0, 0, 50))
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

describe('M-3 预检错误文案走 i18n 模板', () => {
  it('英文 locale 下错误计数与首条消息使用英文冒号模板，不拼接中文全角冒号', async () => {
    applyLocale('en-US')
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 1,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T02:01:00'
      }),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    api.getIssues.mockResolvedValue(issuePage([issue('CURRENCY', 'code required')], 0, 1, 1))
    const view = await mountWizard()
    const text = statusCellText(view)

    expect(text).toContain('1 error(s)')
    expect(text).toContain(': code required')
    expect(text).not.toContain('：')
  })
})

describe('I-2 预检状态列：完整分页/作业级 fence/中间态不伪造通过', () => {
  it('错误数超过一页（>200）时加载后续页，失败配置项不显示预检通过且错误摘要来自后续页', async () => {
    const page0Issues = Array.from({length: 200}, (_, index) => issue('OTHER', `other error ${index}`))
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 201,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T02:01:00'
      }),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    api.getIssues.mockImplementation((_jobId: number | string, page = 0) => {
      if (page === 0) {
        return Promise.resolve(issuePage(page0Issues, 0, 201, 2))
      }
      if (page === 1) {
        return Promise.resolve(issuePage([issue('CURRENCY', 'currency error')], 1, 201, 2))
      }
      return Promise.resolve(issuePage([], page, 201, 2))
    })

    const view = await mountWizard()
    await flushMany()
    expect(api.getIssues).toHaveBeenCalledWith(11, 1, 200, expect.objectContaining({useTestIdentity: true}))
    const text = statusCellText(view)
    expect(text).toContain('预检失败')
    expect(text).toContain('currency error')
    expect(text).not.toContain('预检通过')
  })

  it('分页受有界上限限制无法确认完整错误清单 ⇒ 未命中错误的配置项显示未知而非通过', async () => {
    const pageIssues = Array.from({length: 200}, (_, index) => issue('OTHER', `other error ${index}`))
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 1200,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T02:01:00'
      }),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    api.getIssues.mockImplementation((_jobId: number | string, page = 0) => {
      return Promise.resolve(issuePage(pageIssues, page, 1200, 6))
    })

    const view = await mountWizard()
    await flushMany()
    const text = statusCellText(view)
    expect(text).toContain('预检状态未知')
    expect(text).not.toContain('预检通过')
  })

  it('问题清单读取失败且 errorCount=0 ⇒ 预检状态未知而非通过', async () => {
    api.getIssues.mockRejectedValue(new Error('issues down'))
    const view = await mountWizard()
    await flushMany()
    const text = statusCellText(view)
    expect(text).toContain('预检状态未知')
    expect(text).not.toContain('预检通过')
  })

  it('终态作业问题清单仍在加载 ⇒ 中间态显示核实中而非预检通过', async () => {
    const gate = deferred<ReturnType<typeof emptyIssuePage>>()
    api.getIssues.mockReturnValueOnce(gate.promise)
    const view = await mountWizard()
    expect(stateOf(view).stepIndex).toBe(1)
    const during = statusCellText(view)
    expect(during).toContain('预检结果核实中')
    expect(during).not.toContain('预检通过')

    gate.resolve(emptyIssuePage())
    await flushMany()
    expect(statusCellText(view)).toContain('预检通过')
  })

  it('旧作业问题清单晚到不得覆盖新作业状态', async () => {
    const oldIssues = deferred<ReturnType<typeof emptyIssuePage>>()
    const view = await mountWizard()
    const state = stateOf(view)
    expect(statusCellText(view)).toContain('预检通过')

    api.getIssues.mockImplementation((jobId: number | string) => {
      if (String(jobId) === '11') {
        return oldIssues.promise
      }
      return Promise.resolve(emptyIssuePage())
    })
    const oldRequest = state.refreshIssues('check', 11)
    await flushPromises()

    api.listJobs.mockResolvedValue([
      makeJob(13, 'PRECHECK', 'COMPLETED', {
        errorCount: 0,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T03:00:00'
      }),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    window.dispatchEvent(new Event('focus'))
    await flushMany()
    expect(statusCellText(view)).toContain('预检通过')

    oldIssues.resolve(issuePage([issue('CURRENCY', 'stale old error')], 0, 1, 1))
    await oldRequest
    await flushMany()
    expect(statusCellText(view)).toContain('预检通过')
    expect(statusCellText(view)).not.toContain('预检失败')
    expect(state.checkIssues.some((item) => item.message === 'stale old error')).toBe(false)
  })

  it('问题分页 totalPages/first/last 一致性不满足 Spring Page 约定时失败关闭为未知；数字字符串按协议接受', async () => {
    const malformed = [
      {...issuePage([], 0, 0, 0), first: false},
      {...issuePage([], 0, 0, 0), last: false},
      {...issuePage([], 0, 0, 0), totalPages: 1}
    ]
    for (const page of malformed) {
      api.getIssues.mockReset()
      api.getIssues.mockResolvedValueOnce(page)
      api.getIssues.mockResolvedValue(emptyIssuePage())
      const view = await mountWizard()
      await flushMany()
      const text = statusCellText(view)
      expect(text).toContain('预检状态未知')
      expect(text).not.toContain('预检通过')
      wrapper?.unmount()
    }

    api.getIssues.mockReset()
    api.getIssues.mockResolvedValueOnce({
      content: [],
      totalElements: '0',
      totalPages: '0',
      number: '0',
      size: '200',
      numberOfElements: '0',
      first: true,
      last: true,
      empty: true
    })
    api.getIssues.mockResolvedValue(emptyIssuePage())
    const validView = await mountWizard()
    await flushMany()
    expect(statusCellText(validView)).toContain('预检通过')
  })
})

describe('K3 M-1 预检/导入文案与真实状态', () => {
  it('预检查通过只陈述确认事实；导入完成或运行中不再宣称正在自动启动', async () => {
    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 0,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T02:01:00'
      }),
      makeJob(12, 'IMPORT', 'COMPLETED', {createdAt: '2026-12-20T02:02:00'})
    ])
    const completedView = await mountWizard()
    const completedText = completedView.text()
    expect(completedText).toContain('预检查通过。')
    expect(completedText).toContain('导入完成')
    expect(completedText).not.toContain('正在自动启动导入')
    expect(completedView.find('[data-testid="precheck-passed-alert"]').exists()).toBe(true)
    wrapper?.unmount()

    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 0,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T02:01:00'
      }),
      makeJob(12, 'IMPORT', 'RUNNING', {createdAt: '2026-12-20T02:02:00'})
    ])
    api.getJob.mockResolvedValue(makeJob(12, 'IMPORT', 'RUNNING', {createdAt: '2026-12-20T02:02:00'}))
    const runningView = await mountWizard()
    expect(runningView.text()).not.toContain('正在自动启动导入')
    expect(runningView.find('[data-testid="precheck-passed-alert"]').exists()).toBe(true)
    wrapper?.unmount()

    api.listJobs.mockResolvedValue([
      makeJob(11, 'PRECHECK', 'COMPLETED', {
        errorCount: 1,
        resultJson: precheckResult(),
        createdAt: '2026-12-20T02:01:00'
      })
    ])
    const failedView = await mountWizard()
    expect(failedView.find('[data-testid="precheck-passed-alert"]').exists()).toBe(false)
  })

  it('中英文 precheckPassed / precheckHint / importHint 使用预检写暂存、导入消费本轮暂存语义', () => {
    const zh = (zhCN as unknown as {views: {import: Record<string, string>}}).views.import
    const en = (enUS as unknown as {views: {import: Record<string, string>}}).views.import

    expect(zh.precheckPassed).toBe('预检查通过。')
    expect(en.precheckPassed).toBe('Pre-check passed.')
    expect(zh.precheckPassed).not.toContain('自动启动')
    expect(en.precheckPassed).not.toContain('automatically')

    expect(zh.importHint).toContain('消费')
    expect(zh.importHint).toContain('暂存')
    expect(zh.importHint).not.toContain('再次校验后写入暂存')
    expect(en.importHint).toContain('consumes')
    expect(en.importHint).toContain('staging')
    expect(en.importHint).not.toContain('Validates again and writes to staging')

    expect(zh.precheckHint).toContain('暂存')
    expect(zh.precheckHint).not.toContain('不写入任何数据')
    expect(en.precheckHint).toContain('staging')
    expect(en.precheckHint).not.toContain('writes no data')
  })
})
