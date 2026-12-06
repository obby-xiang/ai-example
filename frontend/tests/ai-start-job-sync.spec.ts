/**
 * 批 D · D3（问题 6）：**AI 触发作业后工作区同步**。
 *
 * <h2>缺陷</h2>
 * AI 经确认门放行 `start_export` / `start_precheck` / `start_import` 后，作业在后端跑起来了，
 * 但向导页自己的作业面板仍是空的（用户切过去看不到进度、也不知道该等哪个作业）——
 * 工具结果只回到对话侧，页面侧没有任何人把"作业号 + 任务号"绑进自己的跟踪面。
 *
 * <h2>口径（仿 R-155 发布冲突跟踪 `armPublishConflictWatch`）</h2>
 * store 在 `tool_result.target` 里取结构化 jobId + 工具段 args 的 taskId，
 * 调页面自己注册的能力 `export.syncJob` / `import.syncJob`（AI 侧不 import 任何视图）；
 * 页面 handler 在 taskId 匹配时走既有 `resumeJobs()`，终态时再刷一次结果面。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import type { ChatMessage } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { getPageHandler, registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import { useTaskStore } from '@/stores/task'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  goToStep: vi.fn(),
  downloadFile: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getJob: vi.fn(),
  openTaskEvents: vi.fn(),
  listDefinitions: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({
  route: null as unknown as { query: { taskId: string } }
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  if (routeHolder.route === null) {
    routeHolder.route = reactive({ query: { taskId: '7' } })
  }
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => ({ push: vi.fn(), replace: vi.fn() })
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))

vi.mock('@/components/SpreadGrid.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'SpreadGrid', setup: () => () => null }) }
})
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'TaskWizard', setup: () => () => null }) }
})
vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'JobProgress', props: { job: { type: Object, default: null } }, emits: ['cancel'], setup: () => () => null }) }
})

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: api }))

vi.mock('@/api/ai', () => ({
  aiApi: {
    health: vi.fn(),
    history: vi.fn(),
    runsCurrent: vi.fn(),
    chat: vi.fn(),
    frontendToolResult: vi.fn(),
    reattachRun: vi.fn(),
    feedbackSubmit: vi.fn(),
    confirm: vi.fn()
  }
}))

const TASK_7 = {
  id: 7,
  type: 'EXPORT',
  status: 'IN_PROGRESS',
  items: [],
  currentStep: 'EXPORT'
}

function streamingMessage(): ChatMessage {
  return {
    id: 'a-1',
    role: 'assistant',
    content: '',
    parts: [],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false
  }
}

/** 走真实帧路径：tool_start（带 args）→ tool_result（带结构化 target 与展示文本）。 */
function feedJobFrames(
  store: ReturnType<typeof useAiStore>,
  name: 'start_export' | 'start_precheck' | 'start_import' | 'start_publish',
  result: string,
  ok = true,
  args = '{"taskId":"7"}',
  seq = '1'
): void {
  const jobId = /作业 #(\d+)/.exec(result)?.[1] ?? null
  store.handleFrame({
    type: 'tool_start', toolCallId: `c-${seq}`, name, kind: 'CONFIRM', args, runId: 'run-1', seq
  })
  store.handleFrame({
    type: 'tool_result', toolCallId: `c-${seq}`, name, kind: 'CONFIRM', executed: true,
    outcome: ok ? 'ok' : 'failed', result,
    target: jobId === null ? { taskId: '7' } : { taskId: '7', jobId }, runId: 'run-1', seq: String(Number(seq) + 1)
  })
}

/** 组件内部可见的 setup 状态（本 spec 的 TaskWizard 是 null stub，批次号只能从 setupState 断言）。 */
function setupState(wrapper: ReturnType<typeof mount>): Record<string, unknown> {
  return (wrapper.vm as unknown as {$: {setupState: Record<string, unknown>}}).$.setupState
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.clearAllMocks()
  if (routeHolder.route !== null) {
    routeHolder.route.query.taskId = '7'
  }
  api.getTask.mockResolvedValue(TASK_7)
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.listDefinitions.mockResolvedValue([])
  api.selectDefs.mockResolvedValue({})
  api.setCondition.mockResolvedValue({})
  api.goToStep.mockResolvedValue(TASK_7)
  api.openTaskEvents.mockReturnValue({ onopen: null, onerror: null, readyState: 1, close: vi.fn() })
})

afterEach(() => {
  unregisterPageHandler('export.syncJob')
  unregisterPageHandler('import.syncJob')
})

describe('D3 · store 侧：tool_result 取号并调页面能力', { timeout: 20_000 }, () => {
  it('start_export ok ⇒ 调 export.syncJob，带 taskId 与 jobId', async () => {
    const handler = vi.fn().mockResolvedValue('ok')
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()

    expect(handler).toHaveBeenCalledTimes(1)
    expect(handler).toHaveBeenCalledWith(expect.objectContaining({ taskId: '7', jobId: '12' }))
  })

  it('start_precheck / start_import ok ⇒ 调 import.syncJob（同一页面能力，作业类型由 jobId 归属）', async () => {
    const handler = vi.fn().mockResolvedValue('ok')
    registerPageHandler('import.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobFrames(store, 'start_precheck', '预检查已启动（作业 #31），正在检查数据格式和依赖关系…', true, '{"taskId":"7"}', '1')
    await flushPromises()
    expect(handler).toHaveBeenLastCalledWith(expect.objectContaining({ taskId: '7', jobId: '31' }))

    feedJobFrames(store, 'start_import', '导入作业已启动（作业 #32），数据将写入暂存区，发布前可预览', true, '{"taskId":"7"}', '3')
    await flushPromises()
    expect(handler).toHaveBeenLastCalledWith(expect.objectContaining({ taskId: '7', jobId: '32' }))
    expect(handler).toHaveBeenCalledTimes(2)
  })

  it('非三件套 / ok=false / 结果里没有作业号 ⇒ 不调页面能力（不猜、不空调）', async () => {
    const handler = vi.fn().mockResolvedValue('ok')
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度', false)
    feedJobFrames(store, 'start_export', '导出作业已启动，请稍后查看进度')
    store.handleFrame({
      type: 'tool_start', toolCallId: 'c-9', name: 'list_tasks', kind: 'BACKEND', args: '{}', runId: 'run-1', seq: '3'
    })
    store.handleFrame({
      type: 'tool_result', toolCallId: 'c-9', name: 'list_tasks', kind: 'BACKEND', executed: true, result: '作业 #12', runId: 'run-1', seq: '4'
    })
    await flushPromises()

    expect(handler).not.toHaveBeenCalled()
  })

  it('当前页没注册该能力（不在向导页）⇒ 静默跳过，不抛错、不影响对话', async () => {
    const store = useAiStore()
    store.messages = [streamingMessage()]

    expect(() => feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度'))
      .not.toThrow()
    await flushPromises()
  })
})

describe('D3 · 导出向导页：AI 触发 start_export 后 exportJob 绑定并进入跟踪', { timeout: 20_000 }, () => {
  it('作业号进页面：exportJob = 作业 #12，且开始跟踪（getJob → getIssues → openTaskEvents 按 job 12 / task 7 建链）', async () => {
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'RUNNING', progress: 3, total: 10, errorCount: 0, warningCount: 0, items: []
    })
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    // 挂载期的既有恢复链先清零：本用例只计 AI 同步这一次
    api.getIssues.mockClear()
    api.openTaskEvents.mockClear()
    api.getJob.mockClear()

    const store = useAiStore()
    store.messages = [streamingMessage()]
    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()

    // 绑定：页面按 job 12 读取并绑进 exportJob，再拉问题清单
    expect(api.getJob).toHaveBeenCalledWith('12')
    expect(api.getIssues).toHaveBeenCalledWith('12')
    // 跟踪：进度通道按该作业建立（taskId 7 / jobId 12，与用户手点「开始导出」同一条链）
    expect(api.openTaskEvents).toHaveBeenCalledWith('7', expect.any(Function), expect.anything())
    wrapper.unmount()
  })

  it('真实作业同步成功后才进入 EXPORT；详情未确认时保留本地 EXPORT 并提示', async () => {
    const selectedTask = {...TASK_7, currentStep: 'SELECT_DEFS'}
    api.getTask.mockResolvedValue(selectedTask)
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'RUNNING', progress: 1, total: 2,
      errorCount: 0, warningCount: 0, items: []
    })
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.step).toBe('SELECT_DEFS')

    // 真实作业已经创建，但任务详情读取失败：本地 EXPORT 兜底，并给出真实提示。
    api.getTask.mockRejectedValue(new Error('detail down'))
    const store = useAiStore()
    store.messages = [streamingMessage()]
    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()

    expect(workspace.step).toBe('EXPORT')
    expect(ElMessage.error).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('COMPLETED 同步只保留 helper 内一次结果刷新', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    api.getTask.mockResolvedValue(TASK_7)
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'COMPLETED', progress: 1, total: 1,
      errorCount: 0, warningCount: 0, items: []
    })
    api.getFiles.mockClear()

    const handler = getPageHandler('export.syncJob')
    const reply = await handler?.({taskId: '7', jobId: '12', toolCallId: 'c-completed'})
    await flushPromises()
    await flushPromises()

    expect(typeof reply).toBe('string')
    // helper ensureStepLoaded 一次 + 后台 loadTask 一次；旧 handler 的额外 refreshResults 会是第 3 次。
    expect(api.getFiles.mock.calls.length).toBe(2)
    wrapper.unmount()
  })

  it('loadTask 详情 id 错配零应用，不覆盖当前任务快照/选择/步骤', async () => {
    const baseTask = {...TASK_7, items: [{defCode: 'DEMO'}]}
    api.getTask.mockResolvedValue(baseTask)
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    const before = setupState(wrapper)
    const beforeTaskId = (before.task as {id: number}).id
    const beforeDefs = [...(before.selectedDefs as string[])]
    expect(beforeTaskId).toBe(7)
    expect(beforeDefs).toEqual(['DEMO'])

    api.getTask.mockResolvedValue({
      ...TASK_7, id: 8, currentStep: 'SELECT_DEFS', items: [{defCode: 'OTHER'}]
    })
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'RUNNING', progress: 1, total: 2,
      errorCount: 0, warningCount: 0, items: []
    })
    const handler = getPageHandler('export.syncJob')
    await handler?.({taskId: '7', jobId: '12', toolCallId: 'c-mismatch'})
    await flushPromises()

    const after = setupState(wrapper)
    expect((after.task as {id: number}).id).toBe(beforeTaskId)
    expect(after.selectedDefs).toEqual(beforeDefs)
    expect(after.stepIndex).toBe(1)
    expect(useWorkspaceStore().step).toBe('EXPORT')
    wrapper.unmount()
  })

  it('旧任务 AI 同步迟到到新任务：不推进新任务批次，不加载新任务', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.step).toBe('EXPORT')
    api.getTask.mockResolvedValue({...TASK_7, id: 8, currentStep: 'SELECT_DEFS'})

    let resolveJob!: (job: unknown) => void
    api.getJob.mockReturnValue(new Promise((resolve) => {
      resolveJob = resolve
    }))
    const handler = getPageHandler('export.syncJob')
    expect(handler).not.toBeNull()
    const pending = handler?.({taskId: '7', jobId: '12', toolCallId: 'c-old-1'})
    await flushPromises()

    // 旧任务同步等待 getJob 期间切到任务 8
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    expect(workspace.step).toBe('SELECT_DEFS')
    api.getTask.mockClear()

    resolveJob({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'COMPLETED', progress: 1, total: 1,
      errorCount: 0, warningCount: 0, items: []
    })
    const reply = await pending
    await flushPromises()

    expect(reply).toMatchObject({ok: false})
    expect(api.getTask).not.toHaveBeenCalled()
    expect((setupState(wrapper).jobBatch)).toBe(1)
    wrapper.unmount()
  })

  it('旧任务同步在结果刷新期间被切走：不再对新任务对账或回灌旧任务成功', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    const workspace = useWorkspaceStore()
    api.getTask.mockResolvedValue({...TASK_7, id: 8, currentStep: 'SELECT_DEFS'})
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'COMPLETED', progress: 1, total: 1,
      errorCount: 0, warningCount: 0, items: []
    })

    let releaseFiles!: () => void
    api.getFiles.mockReturnValueOnce(new Promise<void>((resolve) => {
      releaseFiles = resolve
    }))
    const handler = getPageHandler('export.syncJob')
    expect(handler).not.toBeNull()
    const pending = handler?.({taskId: '7', jobId: '12', toolCallId: 'c-old-2'})
    await flushPromises()

    // 旧任务同步停在 ensureStepLoaded → refreshResults(getFiles) 期间切到任务 8
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    expect(workspace.step).toBe('SELECT_DEFS')
    api.getTask.mockClear()

    releaseFiles()
    const reply = await pending
    await flushPromises()

    expect(reply).toMatchObject({ok: false})
    expect(api.getTask).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('在途作业同步只推进一次 jobBatch（PENDING/RUNNING）', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    expect(useWorkspaceStore().step).toBe('EXPORT')
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'RUNNING', progress: 1, total: 2,
      errorCount: 0, warningCount: 0, items: []
    })

    const handler = getPageHandler('export.syncJob')
    const reply = await handler?.({taskId: '7', jobId: '12', toolCallId: 'c-once'})
    await flushPromises()

    expect(typeof reply).toBe('string')
    expect(setupState(wrapper).jobBatch).toBe(2)
    expect(setupState(wrapper).resultsBatch).toBe(1)
    wrapper.unmount()
  })

  it('同一在途作业重复同步不跳号', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [pinia] } })
    await flushPromises()
    api.getJob.mockResolvedValue({
      id: '12', taskId: '7', jobType: 'EXPORT', status: 'RUNNING', progress: 1, total: 2,
      errorCount: 0, warningCount: 0, items: []
    })

    const handler = getPageHandler('export.syncJob')
    await handler?.({taskId: '7', jobId: '12', toolCallId: 'c-repeat-1'})
    await flushPromises()
    expect(setupState(wrapper).jobBatch).toBe(2)

    await handler?.({taskId: '7', jobId: '12', toolCallId: 'c-repeat-2'})
    await flushPromises()
    expect(setupState(wrapper).jobBatch).toBe(2)
    wrapper.unmount()
  })

  it('taskId 不匹配 ⇒ 不把别的任务的作业绑进来（只回一句如实说明）', async () => {
    const { getPageHandler } = await import('@/stores/workspace')
    api.listJobs.mockResolvedValue([
      { id: '12', taskId: '7', jobType: 'EXPORT', status: 'RUNNING', progress: 3, total: 10, errorCount: 0, warningCount: 0, items: [] }
    ])
    const { default: ExportWizardView } = await import('@/views/ExportWizardView.vue')
    const wrapper = mount(ExportWizardView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    // 挂载期 resumeJobs 已按本任务恢复过现场；本用例只断言 handler 的 taskId 闸
    api.openTaskEvents.mockClear()
    api.getIssues.mockClear()
    const handler = getPageHandler('export.syncJob')
    expect(handler).not.toBeNull()

    const reply = await handler?.({ taskId: '99', jobId: '12', toolCallId: 'c-9' })

    // 批次 5B：失败分支改为结构化 `{ ok:false, reason }`（store 侧据此出可见回执）
    expect(reply).toMatchObject({ ok: false })
    expect(String((reply as { reason?: string }).reason)).toContain('未同步')
    expect(api.openTaskEvents).not.toHaveBeenCalled()
    expect(api.getIssues).not.toHaveBeenCalled()
    wrapper.unmount()
    expect(ElMessage.error).not.toHaveBeenCalled()
  })
})

/**
 * 批次 5B（Task 8）新增面：
 * - `start_publish` 也要进页面作业面板（补进 `START_JOB_SYNC`）；
 * - 页面 handler 的失败**必须可见**（通知槽），不再静默吞掉；
 * - 工具结果成功即通知任务中心（AR-08「事件后」的入口，与页面是否挂载无关）。
 *
 * 本组只写不跑（批次 5B 只跑 `task-center-view.spec.ts` 的一条聚焦用例）。
 */
describe('批次 5B · start_publish 同步 / 失败回执可见 / AR-08 事件通知', { timeout: 20_000 }, () => {
  it('start_publish ok ⇒ 调 import.syncJob（发布作业也进导入向导的作业面板）', async () => {
    const handler = vi.fn().mockResolvedValue('已同步发布作业 #41（RUNNING）到导入向导')
    registerPageHandler('import.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]
    // 发布冲突跟踪的同源副作用（watchPublishOutcome 会起 300s 墙钟）与本次断言无关，桩掉
    vi.spyOn(useTaskStore(), 'watchPublishOutcome').mockReturnValue(() => {})

    feedJobFrames(store, 'start_publish', '发布作业已启动（作业 #41），正在将数据写入正式库…')
    await flushPromises()

    expect(handler).toHaveBeenCalledTimes(1)
    expect(handler).toHaveBeenCalledWith(expect.objectContaining({ taskId: '7', jobId: '41' }))
  })

  it('页面同步连续失败 ⇒ 自动重试一次后显示定稿，不展示内部 reason', async () => {
    const handler = vi.fn().mockResolvedValue({ ok: false, reason: '未同步：该作业属于任务 #99，当前导入向导绑定的是任务 #7' })
    registerPageHandler('import.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]
    vi.spyOn(useTaskStore(), 'watchPublishOutcome').mockReturnValue(() => {})

    feedJobFrames(store, 'start_publish', '发布作业已启动（作业 #41），正在将数据写入正式库…')
    await flushPromises()

    expect(handler).toHaveBeenCalledTimes(2)
    expect(store.notice).toBe('作业已启动，可重新打开任务查看进度。')
    expect(store.notice).not.toContain('任务 #99')
    expect(store.noticeSeverity).toBe('warning')
  })

  it('页面同步连续抛错 ⇒ 重试一次后显示定稿，不展示异常原文', async () => {
    const handler = vi.fn().mockRejectedValue(new Error('页面已卸载'))
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()

    expect(handler).toHaveBeenCalledTimes(2)
    expect(store.notice).toBe('作业已启动，可重新打开任务查看进度。')
    expect(store.notice).not.toContain('页面已卸载')
    expect(store.noticeSeverity).toBe('warning')
  })

  it('start_export ok ⇒ 通知任务中心（AR-08 事件后的入口，与页面能力是否注册无关）', async () => {
    const notify = vi.spyOn(useTaskStore(), 'notifyJobEvent')
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()

    expect(notify).toHaveBeenCalledWith('start_export')
  })
})


describe('定稿：作业页面同步一次有界自动重试', () => {
  it('首次失败、第二次成功后静默收口', async () => {
    const handler = vi.fn()
      .mockResolvedValueOnce({ ok: false, reason: 'internal detail' })
      .mockResolvedValueOnce('ok')
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]
    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()
    expect(handler).toHaveBeenCalledTimes(2)
    expect(store.notice).toBeNull()
  })

  it('换会话后旧失败不再重试，也不写入新会话通知', async () => {
    let rejectFirst: ((error: Error) => void) | null = null
    const handler = vi.fn().mockImplementation(() => new Promise((_resolve, reject) => {
      rejectFirst = reject
    }))
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]
    feedJobFrames(store, 'start_export', '导出作业已启动（作业 #12），请稍后查看进度')
    await flushPromises()
    store.adoptFreshSession()
    ;(rejectFirst as unknown as (error: Error) => void)(new Error('stale failure'))
    await flushPromises()
    expect(handler).toHaveBeenCalledTimes(1)
    expect(store.notice).toBeNull()
  })
})
