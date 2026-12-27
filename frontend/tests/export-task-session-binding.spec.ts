/**
 * ExportWizardView 任务绑定与任务会话迁移：
 * - 路由换到不同任务：详情加载成功后真实发号新建任务会话并绑定；
 * - 任务详情加载失败：不调用 startTaskSession、不改绑 workspace、保持原会话；
 * - ensureTaskBoundForTool 预取过期返回明确 STALE 文案（不宣称已切换），真实文件加载失败才用原失败文案；
 * - create_task 新任务：保留当前创建会话（marker 命中），不另开空白会话。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import { ElMessage } from 'element-plus'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { identityFingerprint } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'

const aiApi = vi.hoisted(() => ({
  tenantUsers: vi.fn(),
  createSession: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn(),
  sessionStatus: vi.fn()
}))

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  goToStep: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  listDefinitions: vi.fn(),
  downloadFile: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({
  route: null as unknown as { query: { taskId?: string } }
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
    useRouter: () => ({
      push: async (target: unknown) => {
        const taskId = (target as { query?: { taskId?: unknown } } | null)?.query?.taskId
        if (taskId !== undefined && taskId !== null && routeHolder.route !== null) {
          routeHolder.route.query = { taskId: String(taskId) }
        }
        return true
      },
      replace: vi.fn()
    })
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))

vi.mock('@/router', () => ({
  default: {
    push: async (target: { query?: { taskId?: unknown } } | null) => {
      const taskId = target?.query?.taskId
      if (taskId !== undefined && taskId !== null && routeHolder.route !== null) {
        routeHolder.route.query = { taskId: String(taskId) }
      }
      return true
    },
    replace: vi.fn(async () => true),
    get currentRoute() {
      return { value: routeHolder.route }
    }
  },
  ROUTE_NAMES: {
    taskCenter: 'task-center',
    exportWizard: 'export-wizard',
    importWizard: 'import-wizard',
    excelEditor: 'excel-editor',
    definitions: 'definitions',
    dataBrowser: 'data-browser',
    aiSettings: 'ai-settings'
  }
}))

vi.mock('@/components/SpreadGrid.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'SpreadGrid', setup: () => () => null }) }
})
vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'JobProgress', setup: () => () => null }) }
})
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'TaskWizard', setup: () => () => null }) }
})

vi.mock('@/api/ai', () => ({ aiApi }))
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs, getIssues: api.getIssues } }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))

const TASK_7 = { id: 7, type: 'EXPORT', title: '任务七', status: 'ACTIVE', items: [], currentStep: 'SELECT_DEFS' }
const TASK_8 = { id: 8, type: 'EXPORT', title: '任务八', status: 'ACTIVE', items: [], currentStep: 'SELECT_DEFS' }
const TASK_9 = { id: 9, type: 'EXPORT', title: '任务九', status: 'ACTIVE', items: [], currentStep: 'SELECT_DEFS' }

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

/** `logCaughtError` 以 `console.error('[ui] caught error', projection)` 输出；取逐条 projection.message。 */
function loggedCaughtMessages(spy: { mock: { calls: unknown[][] } }): string[] {
  return spy.mock.calls
    .map((call) => call[1] as { message?: unknown } | undefined)
    .filter((projection): projection is { message: string } => projection != null
      && typeof projection === 'object' && typeof projection.message === 'string')
    .map((projection) => projection.message)
}

function noSuspension() {
  return {
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0'
  }
}

function readPersistedTaskMapping(taskId: string): string | undefined {
  for (let index = 0; index < sessionStorage.length; index += 1) {
    const key = sessionStorage.key(index)
    if (key === null || !key.startsWith('ai-task-sessions:')) {
      continue
    }
    try {
      const parsed = JSON.parse(sessionStorage.getItem(key) ?? '{}') as Record<string, unknown>
      if (typeof parsed[taskId] === 'string') {
        return parsed[taskId]
      }
    } catch {
      return undefined
    }
  }
  return undefined
}

let wrapper: VueWrapper | null = null
let pinia: Pinia
let createCalls: number

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  vi.clearAllMocks()
  pinia = createPinia()
  setActivePinia(pinia)
  if (routeHolder.route !== null) {
    routeHolder.route.query = { taskId: '7' }
  }
  createCalls = 0
  aiApi.tenantUsers.mockResolvedValue([{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }])
  aiApi.createSession.mockImplementation(async () => {
    createCalls += 1
    return String(2000 + createCalls)
  })
  aiApi.history.mockResolvedValue({ sessionId: '1001', count: 0, messages: [] })
  aiApi.runsCurrent.mockResolvedValue(noSuspension())
  aiApi.getContext.mockResolvedValue({ source: 'none' })
  aiApi.cancel.mockResolvedValue({})
  aiApi.deleteHistory.mockResolvedValue({})
  aiApi.sessionStatus.mockResolvedValue('ALIVE')
  aiApi.reattachRun.mockImplementation(() => new Promise(() => undefined))
  api.getTask.mockImplementation(async (id: string | number) => {
    const key = String(id)
    if (key === '7') return TASK_7
    if (key === '8') return TASK_8
    throw new Error('not found')
  })
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.listDefinitions.mockResolvedValue([])
  Object.defineProperty(navigator, 'locks', { value: new FakeLockManager(), configurable: true })
  installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '' })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

async function mountLoaded(): Promise<void> {
  wrapper = shallowMount(ExportWizardView, { global: { plugins: [pinia] } })
  await flushPromises()
  await flushPromises()
}

function unmountCurrent(): void {
  const current = wrapper
  wrapper = null
  current?.unmount()
}

describe('ExportWizard 任务会话迁移', () => {
  it('路由换到不同任务：loadTask 成功后真实发号新建会话并提交新任务绑定', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)

    routeHolder.route.query = { taskId: '8' }
    await flushPromises()
    await flushPromises()

    expect(workspace.taskId).toBe('8')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
  })

  it('restore_task 经真实视图路由到达传递 toolCallId：旧 run 未终态时暂缓会话切换', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    ai.messages = [{
      id: 'a-old',
      role: 'assistant',
      content: '',
      parts: [],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: true,
      done: false,
      runId: 'run-A'
    }] as never
    ai.activeRunId = 'run-A'
    ai.loading = true

    const execution = await executeFrontendTool({
      name: 'restore_task',
      toolCallId: 'call-nav-view',
      runId: 'run-A',
      args: { taskId: '8' },
      budgetMs: 5_000,
      navigation: {
        identityFingerprint: identityFingerprint(ai.sessionIdentity!),
        sourceSessionId: ai.sessionId
      }
    })

    expect(execution.outcome).toBe('ok')
    expect(workspace.taskId).toBe('8')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    const pending = (workspace as unknown as {
      pendingAiTaskNavigation?: { toolCallId: string; targetTaskId: string } | null
    }).pendingAiTaskNavigation
    expect(pending).toMatchObject({ toolCallId: 'call-nav-view', targetTaskId: '8' })
    expect(Object.entries(ai.taskSessions)
      .some(([key, value]) => key.endsWith('\u00008') && value === '2001')).toBe(false)
    expect(readPersistedTaskMapping('8')).toBeUndefined()
  })

  it('真实 ?taskId=7 刷新恢复：持久化任务映射命中旧会话，走探活+loadHistory 且不新建会话', async () => {
    await mountLoaded()
    const first = useAiStore()
    expect(first.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    unmountCurrent()

    aiApi.history.mockClear()
    pinia = createPinia()
    setActivePinia(pinia)
    await mountLoaded()
    const refreshed = useAiStore()
    expect(refreshed.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    expect(aiApi.history).toHaveBeenCalledWith('2001', expect.anything())
    expect(Object.values(refreshed.taskSessions)).toContain('2001')
  })

  it('任务详情加载失败：不创建任务会话、不改绑 workspace、保持原会话', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)

    routeHolder.route.query = { taskId: '999' }
    await flushPromises()
    await flushPromises()

    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    expect(ElMessage.error).toHaveBeenCalled()
  })

  it('create_task 新任务：保留当前会话承接创建流程，不另开空白会话', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)

    ai.recordCreatedTaskForBinding('8')
    routeHolder.route.query = { taskId: '8' }
    await flushPromises()
    await flushPromises()

    expect(workspace.taskId).toBe('8')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
  })

  it('跨页重入 A→任务中心→B：挂载 B 必须新建会话并保留 A 映射，切回 A 经探活恢复', async () => {
    aiApi.history.mockImplementation(async (sid: string) => sid === '2001'
      ? { sessionId: sid, count: 1, messages: [{ type: 'USER', text: 'A-history' }] }
      : { sessionId: sid, count: 0, messages: [] })
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')

    unmountCurrent()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    expect(workspace.taskId).toBeNull()
    expect(ai.sessionId).toBe('2001')
    expect(Object.values(ai.taskSessions)).toContain('2001')

    routeHolder.route.query = { taskId: '8' }
    await mountLoaded()
    expect(workspace.taskId).toBe('8')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
    expect(Object.values(ai.taskSessions)).toEqual(expect.arrayContaining(['2001', '2002']))

    unmountCurrent()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    routeHolder.route.query = { taskId: '7' }
    await mountLoaded()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(2)
    expect(aiApi.history).toHaveBeenCalledWith('2001', expect.anything())
    expect(ai.messages.map((message) => message.content).join('\n')).toContain('A-history')
  })

  it('B/C 详情反序返回：较早 B 的迟到详情不得覆盖较新 C 的绑定或提前创建会话', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')

    const slowB = deferred<typeof TASK_8>()
    api.getTask.mockImplementation((id: string | number) => {
      const key = String(id)
      if (key === '8') {
        return slowB.promise
      }
      if (key === '9') {
        return Promise.resolve(TASK_9)
      }
      if (key === '7') {
        return Promise.resolve(TASK_7)
      }
      throw new Error('not found')
    })

    routeHolder.route.query = { taskId: '8' }
    await vi.waitFor(() => expect(api.getTask).toHaveBeenCalledWith('8'))
    routeHolder.route.query = { taskId: '9' }
    await flushPromises()
    await flushPromises()
    expect(workspace.taskId).toBe('9')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)

    slowB.resolve(TASK_8)
    await flushPromises()
    await flushPromises()
    expect(workspace.taskId).toBe('9')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
    expect(Object.values(ai.taskSessions)).not.toContain('2003')
  })

  it('ensureTaskBoundForTool 预取反序：B(8) 的迟到详情不得覆盖已完成的 C(9) 或为 B 创建会话', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: '7' })

    const slowB = deferred<typeof TASK_8>()
    api.getTask.mockImplementation((id: string | number) => {
      const key = String(id)
      if (key === '8') {
        return slowB.promise
      }
      if (key === '9') {
        return Promise.resolve(TASK_9)
      }
      if (key === '7') {
        return Promise.resolve(TASK_7)
      }
      throw new Error('not found')
    })

    // 工具意图先发起：预取 B(8) 详情被挂起
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const pendingTool = executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: '8', defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    let toolResult: Awaited<ReturnType<typeof executeFrontendTool>> | null = null
    try {
      await vi.waitFor(() => expect(api.getTask).toHaveBeenCalledWith('8'))

      // 更新的意图 C(9) 先完成绑定
      routeHolder.route.query = { taskId: '9' }
      await flushPromises()
      await flushPromises()
      expect(workspace.taskId).toBe('9')
      expect(ai.sessionId).toBe('2002')
      expect(createCalls).toBe(2)

      // 较早 B 的预取迟到：不得覆盖 C，也不得为 B 建会话
      slowB.resolve(TASK_8)
      toolResult = await pendingTool
      await flushPromises()
      await flushPromises()

      // 返回给工具的回执与 console 日志一致：明确 STALE，不宣称已切换到旧 B
      const messages = loggedCaughtMessages(consoleSpy)
      const staleMessage = messages.find((message) => message.includes('STALE'))
      expect(staleMessage).toBeDefined()
      expect(staleMessage).toContain('绑定任务 #9')
      expect(staleMessage).not.toContain('已切换')
      expect(messages.every((message) => !message.includes('已切换到任务 #8'))).toBe(true)
      expect(toolResult?.outcome).toBe('failed')
      expect(String(toolResult?.result ?? '')).not.toContain('已切换到任务 #8')
    } finally {
      consoleSpy.mockRestore()
    }

    expect(workspace.taskId).toBe('9')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
    expect(Object.values(ai.taskSessions)).not.toContain('2003')
    expect(Object.keys(ai.taskSessions).some((key) => key.endsWith('\u00008'))).toBe(false)
  })

  it('ensureTaskBoundForTool 真实文件列表加载失败：保留已切换失败文案（非 STALE）', async () => {
    await mountLoaded()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: '7' })
    api.getFiles.mockImplementation(async (id: string | number) => {
      if (String(id) === '8') {
        throw new Error('files unavailable')
      }
      return []
    })
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    let toolResult: Awaited<ReturnType<typeof executeFrontendTool>> | null = null
    try {
      toolResult = await executeFrontendTool({
        name: 'download_export_files',
        args: { taskId: '8', defCodes: ['DEMO'] },
        budgetMs: 5_000
      })
      const messages = loggedCaughtMessages(consoleSpy)
      expect(messages.some((message) => message.includes('已切换到任务 #8')
        && message.includes('导出文件列表读取失败'))).toBe(true)
      expect(messages.every((message) => !message.includes('STALE'))).toBe(true)
    } finally {
      consoleSpy.mockRestore()
    }
    expect(workspace.taskId).toBe('8')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
    expect(toolResult?.outcome).toBe('failed')
  })
})
