/**
 * `START_JOB_SYNC`：`start_precheck` 成功（PENDING + createdJobId）→ `import.syncJob`。
 *
 * 锁住：AI 只交一次"任务号 + 作业号"，由导入向导页自己绑定 PRECHECK 作业并开始 watcher；
 * 旧任务/迟到回包不得绑定、刷新或切步到新任务。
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
import { getPageHandler, registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import { useAiStore } from '@/stores/ai'
import type { Job } from '@/types/job'
import type { Task } from '@/types/task'
import type { ChatMessage } from '@/types/ai'

const DEFS = [{
  code: 'CURRENCY',
  name: '币种',
  level: 'GLOBAL' as const,
  description: '',
  sortOrder: 1,
  fields: [{ defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }]
}]

function importTask(currentStep: string): Task {
  return {
    id: 3,
    type: 'IMPORT',
    title: '导入任务',
    currentStep,
    status: 'ACTIVE',
    settingsJson: '{"importMode":"MERGE"}',
    version: '1',
    items: [{ id: 1, taskId: 3, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING' }]
  }
}

function job(id: number, jobType: Job['jobType'], status: Job['status'] = 'RUNNING', taskId: number | string = 3): Job {
  return {
    id,
    taskId,
    jobType,
    status,
    progress: 0,
    total: 0,
    errorCount: 0,
    warningCount: 0,
    items: []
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
  checkJob: Job | null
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
  api.getTask.mockImplementation((_id: number | string) => Promise.resolve(importTask('PRECHECK')))
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.getDiff.mockResolvedValue({items: []})
  api.getDiffRows.mockResolvedValue({content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0, first: true, last: true, empty: true})
  api.listDefinitions.mockResolvedValue(DEFS)
  api.listReviewers.mockResolvedValue([])
  api.getJob.mockResolvedValue(job(55, 'PRECHECK'))
  api.goToStep.mockImplementation((_id: number | string, step: string) => Promise.resolve(importTask(step)))
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  unregisterPageHandler('import.syncJob')
  document.body.innerHTML = ''
})

describe('START_JOB_SYNC：start_precheck → import.syncJob', () => {
  it('start_precheck 终态带 createdJobId ⇒ 调页面 import.syncJob（只一次，不轮询）', async () => {
    const handler = vi.fn(async () => '已同步导入预检作业 #88')
    registerPageHandler('import.syncJob', handler)
    setActivePinia(createPinia())
    const store = useAiStore()
    store.activeRunId = 'run-import'
    const message: ChatMessage = {
      id: 'm-precheck',
      role: 'assistant',
      content: '',
      parts: [{
        kind: 'tool',
        seg: 0,
        toolCallId: 'precheck-1',
        name: 'start_precheck',
        kind2: 'CONFIRM',
        status: 'running',
        args: '{"taskId":"7"}',
        requiresAction: false
      }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    }
    store.messages = [message]
    store.armStartJobSync(store.messages[0]!, {
      type: 'tool_result',
      toolCallId: 'precheck-1',
      name: 'start_precheck',
      kind: 'CONFIRM',
      executed: true,
      outcome: 'ok',
      result: '已创建预检作业',
      target: {taskId: '7', jobId: '88'},
      runId: 'run-import',
      seq: '9'
    } as never)
    await flushMany()

    expect(handler).toHaveBeenCalledTimes(1)
    expect(handler).toHaveBeenCalledWith({taskId: '7', jobId: '88', toolCallId: 'precheck-1'})
  })
})

describe('ImportWizard import.syncJob handler', () => {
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

  it('绑定 PRECHECK 作业、进入 PRECHECK 步并开始 watcher', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncJob')
    expect(handler).not.toBeNull()

    const result = await handler!({taskId: '3', jobId: '55', toolCallId: 'precheck-1'})
    await flushMany()

    expect(typeof result).toBe('string')
    expect(stateOf(view).stepIndex).toBe(1)
    expect(useWorkspaceStore().step).toBe('PRECHECK')
    expect(stateOf(view).checkJob?.id).toBe(55)
    expect(watchState.watchJob).toHaveBeenCalled()
  })

  it('旧任务作业（taskId 不匹配）⇒ 拒绝且不绑定、不刷新、不切步', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncJob')!
    const stepBefore = stateOf(view).stepIndex
    api.getJob.mockClear()
    api.getTask.mockClear()

    const result = await handler!({taskId: '99', jobId: '55', toolCallId: 'precheck-old'})
    await flushMany()

    expect(result).toMatchObject({ok: false})
    expect(api.getJob).not.toHaveBeenCalled()
    expect(api.getTask).not.toHaveBeenCalled()
    expect(stateOf(view).stepIndex).toBe(stepBefore)
    expect(stateOf(view).checkJob).toBeNull()
    expect(watchState.watchJob).not.toHaveBeenCalled()
  })

  it('getJob 在途期间切换任务 ⇒ 迟到回包不绑定、不切步到新任务', async () => {
    const view = await mountWizard()
    const handler = getPageHandler('import.syncJob')!
    const pending = deferred<Job>()
    api.getJob.mockReturnValueOnce(pending.promise)

    const promised = handler({taskId: '3', jobId: '55', toolCallId: 'precheck-late'})
    await flushPromises()
    routeHolder.route.query.taskId = '4'
    await flushMany()

    pending.resolve(job(55, 'PRECHECK', 'RUNNING', 3))
    const result = await promised
    await flushMany()

    expect(result).toMatchObject({ok: false})
    expect(watchState.watchJob).not.toHaveBeenCalled()
    expect(stateOf(view).checkJob).toBeNull()
  })
})
