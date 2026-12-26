/**
 * `import.syncReview`：复核受理后当前导入向导只读刷新权威任务并进入 REVIEW 步骤。
 *
 * 锁住：handler 只刷新提交时绑定的当前任务；任务号不匹配不发请求；刷新途中切换任务
 * 不得把迟到回包写进新任务；读取失败或权威步骤非 REVIEW 返回未同步。
 */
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
vi.mock('@/utils/confirm-irreversible', () => ({
  shouldConfirmIrreversible: vi.fn().mockResolvedValue(true),
  shouldConfirmPublishByMode: vi.fn().mockResolvedValue(true)
}))

import ElementPlus from 'element-plus'
import ImportWizardView from '@/views/ImportWizardView.vue'
import { getPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import type { Task } from '@/types/task'

const DEFS = [{
  code: 'CURRENCY',
  name: '币种',
  level: 'GLOBAL' as const,
  description: '',
  sortOrder: 1,
  fields: [{ defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }]
}]

function importTask(currentStep: string, id = 3, reviewStatus?: Task['reviewStatus']): Task {
  return {
    id,
    type: 'IMPORT',
    title: '导入任务',
    currentStep,
    status: 'ACTIVE',
    settingsJson: '{"importMode":"MERGE"}',
    version: '1',
    items: [{ id: 1, taskId: id, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING' }],
    ...(reviewStatus === undefined ? {} : { reviewStatus })
  }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

interface WizardState extends Record<string, unknown> {
  stepIndex: number
  task: Task | null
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

beforeEach(() => {
  sessionStorage.clear()
  document.body.innerHTML = ''
  routeHolder.route.query.taskId = '3'
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  watchState.watchJob.mockReset()
  watchState.watchJob.mockImplementation(() => vi.fn())
  api.getTask.mockImplementation((id: number | string) => Promise.resolve(importTask('PRECHECK', Number(id))))
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.getDiff.mockResolvedValue({items: []})
  api.getDiffRows.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.listDefinitions.mockResolvedValue(DEFS)
  api.listReviewers.mockResolvedValue([])
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask(step)))
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  unregisterPageHandler('import.syncJob')
  unregisterPageHandler('import.syncReview')
  document.body.innerHTML = ''
})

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

describe('ImportWizard import.syncReview handler', () => {
  it('复核受理：权威任务 REVIEW/PENDING_REVIEW ⇒ stepIndex=2、workspace.step=REVIEW、任务复核状态更新', async () => {
    const view = await mountWizard()
    expect(stateOf(view).stepIndex).toBe(1)
    const handler = getPageHandler('import.syncReview')
    expect(handler).not.toBeNull()
    api.getTask.mockClear()
    api.getTask.mockResolvedValueOnce(importTask('REVIEW', 3, 'PENDING_REVIEW'))

    const result = await handler!({taskId: '3', toolCallId: 'gf-review-1'})
    await flushMany()

    expect(typeof result).toBe('string')
    expect(result).toContain('复核')
    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(stateOf(view).stepIndex).toBe(2)
    expect(useWorkspaceStore().step).toBe('REVIEW')
    expect(stateOf(view).task?.currentStep).toBe('REVIEW')
    expect(stateOf(view).task?.reviewStatus).toBe('PENDING_REVIEW')
    expect(useWorkspaceStore().taskId).toBe('3')
  })

  it('任务号不匹配：不发任务请求、不切步，返回 {ok:false}', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncReview')!
    api.getTask.mockClear()

    const result = await handler({taskId: '99', toolCallId: 'gf-review-old'})
    await flushMany()

    expect(result).toMatchObject({ok: false})
    expect(api.getTask).not.toHaveBeenCalled()
    expect(stateOf(view).stepIndex).toBe(1)
    expect(useWorkspaceStore().step).toBe('PRECHECK')
  })

  it('刷新途中切换任务：迟到回包不写新任务步骤或复核状态', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncReview')!
    api.getTask.mockClear()
    const pending = deferred<Task>()
    api.getTask.mockReturnValueOnce(pending.promise)

    const promised = handler({taskId: '3', toolCallId: 'gf-review-late'})
    await flushPromises()
    routeHolder.route.query.taskId = '4'
    await flushMany()

    pending.resolve(importTask('REVIEW', 3, 'PENDING_REVIEW'))
    const result = await promised
    await flushMany()

    expect(result).toMatchObject({ok: false})
    expect(stateOf(view).stepIndex).not.toBe(2)
    expect(useWorkspaceStore().step).not.toBe('REVIEW')
    expect(stateOf(view).task?.reviewStatus).not.toBe('PENDING_REVIEW')
    expect(useWorkspaceStore().taskId).toBe('4')
  })

  it('读取任务失败：返回 {ok:false} 且不切步', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncReview')!
    api.getTask.mockClear()
    api.getTask.mockRejectedValueOnce(new Error('task request failed'))

    const result = await handler({taskId: '3', toolCallId: 'gf-review-fail'})
    await flushMany()

    expect(result).toMatchObject({ok: false})
    expect(stateOf(view).stepIndex).toBe(1)
    expect(useWorkspaceStore().step).toBe('PRECHECK')
  })

  it('权威步骤非 REVIEW：返回 {ok:false} 且不进入复核确认', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncReview')!
    api.getTask.mockClear()
    api.getTask.mockResolvedValueOnce(importTask('PRECHECK', 3))

    const result = await handler({taskId: '3', toolCallId: 'gf-review-not-yet'})
    await flushMany()

    expect(result).toMatchObject({ok: false})
    expect(stateOf(view).stepIndex).toBe(1)
    expect(useWorkspaceStore().step).toBe('PRECHECK')
  })

  it('卸载时注销 import.syncReview handler', async () => {
    const view = await mountWizard()
    expect(getPageHandler('import.syncReview')).not.toBeNull()
    view.unmount()
    wrapper = null
    expect(getPageHandler('import.syncReview')).toBeNull()
  })
})
