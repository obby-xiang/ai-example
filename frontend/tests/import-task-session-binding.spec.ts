/**
 * ImportWizardView 任务绑定与任务会话迁移：
 * - 首次打开任务：真实发号并绑定；
 * - A→B：真实发号新建任务会话；
 * - B 加载失败：不创建任务会话、不改写会话；
 * - 刷新后恢复的旧会话无法证明归属：任务页按新会话处理。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, shallowMount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import { defineComponent } from 'vue'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { identityFingerprint } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'
import AiPanel from '@/components/AiPanel/AiPanel.vue'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  listDefinitions: vi.fn(),
  setImportMode: vi.fn(),
  setCondition: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  saveFile: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadFile: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  openTaskEvents: vi.fn(),
  getJob: vi.fn(),
  saveBlob: vi.fn()
}))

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
  sessionStatus: vi.fn(),
  health: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId?: string } } }))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive: vueReactive } = await import('vue')
  routeHolder.route = vueReactive({ query: {} as { taskId?: string } })
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
    onBeforeRouteLeave: () => undefined
  }
})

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

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn() }
  }
})

vi.mock('@/api/ai', () => ({ aiApi }))
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  saveBlob: api.saveBlob
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  buildTemplateWorkbookJson: vi.fn().mockResolvedValue('{"sheets":{}}'),
  downloadBlob: vi.fn(),
  xlsxFileName: (name: string) => name
}))

vi.mock('@/components/SpreadGrid.vue', () => ({
  default: defineComponent({ name: 'SpreadGrid', render: () => null })
}))
vi.mock('@/components/JobProgress.vue', () => ({
  default: defineComponent({ name: 'JobProgress', setup: () => () => null })
}))
vi.mock('@/components/TaskWizard.vue', () => ({
  default: defineComponent({ name: 'TaskWizard', emits: ['next'], setup: () => () => null })
}))
vi.mock('@/components/wizard/DefSelector.vue', () => ({
  default: defineComponent({ name: 'DefSelector', emits: ['update:modelValue'], setup: () => () => null })
}))

import ImportWizardView from '@/views/ImportWizardView.vue'

const TASK_7 = { id: 7, type: 'IMPORT', status: 'ACTIVE', currentStep: 'UPLOAD', items: [], settingsJson: null }
const TASK_8 = { id: 8, type: 'IMPORT', status: 'ACTIVE', currentStep: 'UPLOAD', items: [], settingsJson: null }

let pinia: Pinia
const mounted: VueWrapper[] = []
let createCalls: number

function mountWizard(): VueWrapper {
  const wrapper = mount(ImportWizardView, { global: { plugins: [pinia] } })
  mounted.push(wrapper)
  return wrapper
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

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  vi.clearAllMocks()
  pinia = createPinia()
  setActivePinia(pinia)
  routeHolder.route.query = { taskId: '7' }
  createCalls = 0
  api.listDefinitions.mockResolvedValue([])
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
  api.getTask.mockImplementation(async (id: string | number) => {
    const key = String(id)
    if (key === '7') return TASK_7
    if (key === '8') return TASK_8
    throw new Error('not found')
  })
  aiApi.tenantUsers.mockResolvedValue([{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }])
  aiApi.createSession.mockImplementation(async () => String(2000 + (++createCalls)))
  aiApi.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  aiApi.runsCurrent.mockResolvedValue(noSuspension())
  aiApi.getContext.mockResolvedValue({ source: 'none' })
  aiApi.cancel.mockResolvedValue({})
  aiApi.deleteHistory.mockResolvedValue({})
  aiApi.sessionStatus.mockResolvedValue('ALIVE')
  aiApi.health.mockResolvedValue({ status: 'ok' })
  aiApi.reattachRun.mockImplementation(() => new Promise(() => undefined))
  Object.defineProperty(navigator, 'locks', { value: new FakeLockManager(), configurable: true })
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('ImportWizard 任务会话迁移', () => {
  it('首次打开任务发号并绑定；A→B 新建任务会话；B 加载失败不新建、不改绑', async () => {
    installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '' })
    mountWizard()
    await flushPromises()
    await flushPromises()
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

    routeHolder.route.query = { taskId: '999' }
    await flushPromises()
    await flushPromises()
    expect(workspace.taskId).toBeNull()
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
  })

  it('刷新后恢复的旧会话无法证明归属：任务页按新会话处理', async () => {
    installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '1001' })
    mountWizard()
    await flushPromises()
    await flushPromises()
    const ai = useAiStore()
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
  })

  it('restore_task 经真实视图路由到达传递 toolCallId：旧 run 未终态时暂缓会话切换', async () => {
    installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '' })
    mountWizard()
    await flushPromises()
    await flushPromises()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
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
      toolCallId: 'call-nav-import',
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
    expect(pending).toMatchObject({ toolCallId: 'call-nav-import', targetTaskId: '8' })
    expect(Object.entries(ai.taskSessions)
      .some(([key, value]) => key.endsWith('\u00008') && value === '2001')).toBe(false)
  })

  it('真实 ?taskId=7 刷新恢复：持久化任务映射命中旧会话，走探活+loadHistory 且不新建会话', async () => {
    installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '' })
    mountWizard()
    await flushPromises()
    await flushPromises()
    const first = useAiStore()
    expect(first.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    mounted.pop()?.unmount()

    aiApi.history.mockClear()
    pinia = createPinia()
    setActivePinia(pinia)
    mountWizard()
    await flushPromises()
    await flushPromises()
    const refreshed = useAiStore()
    expect(refreshed.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    expect(aiApi.history).toHaveBeenCalledWith('2001', expect.anything())
    expect(createCalls).toBe(1)
    expect(Object.values(refreshed.taskSessions)).toContain('2001')
  })

  it('真实同批挂载 AiPanel+Import：所有权/目录/会话初始化落定后才加载任务（不手动 retryIdentitySession）', async () => {
    installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '1001' })
    let releaseDirectory!: (value: unknown) => void
    const directory = new Promise<unknown>((resolve) => {
      releaseDirectory = resolve
    })
    aiApi.tenantUsers.mockReturnValue(directory)
    // 同一批同步挂载：Import 与常驻 AiPanel（真实 onMounted：所有权探测 -> 目录加载）
    const wrapper = mountWizard()
    const panel = shallowMount(AiPanel, { global: { plugins: [pinia] } })
    await flushPromises()
    await flushPromises()
    expect(api.getTask).not.toHaveBeenCalled()
    const ai = useAiStore()
    expect(ai.identity).toMatchObject({ tenantId: '7', userId: '71' })

    releaseDirectory([{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }])
    await flushPromises()
    await flushPromises()
    await flushPromises()
    await flushPromises()
    expect(api.getTask).toHaveBeenCalledWith('7', expect.anything())
    expect(useWorkspaceStore().taskId).toBe('7')
    expect(ai.sessionId).not.toBe('')
    expect(Object.values(ai.taskSessions)).toContain(ai.sessionId)
    panel.unmount()
    wrapper.unmount()
    mounted.pop()
  })

  it('跨页重入 A→任务中心→B：挂载 B 必须新建会话并保留 A 映射，切回 A 经探活恢复', async () => {
    installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '' })
    aiApi.history.mockImplementation(async (sid: string) => sid === '2001'
      ? { sessionId: sid, count: 1, messages: [{ type: 'USER', text: 'A-history' }] }
      : { sessionId: sid, count: 0, messages: [] })
    mountWizard()
    await flushPromises()
    await flushPromises()
    const ai = useAiStore()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')

    mounted.pop()?.unmount()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    expect(workspace.taskId).toBeNull()
    expect(ai.sessionId).toBe('2001')
    expect(Object.values(ai.taskSessions)).toContain('2001')

    routeHolder.route.query = { taskId: '8' }
    mountWizard()
    await flushPromises()
    await flushPromises()
    expect(workspace.taskId).toBe('8')
    expect(ai.sessionId).toBe('2002')
    expect(createCalls).toBe(2)
    expect(Object.values(ai.taskSessions)).toEqual(expect.arrayContaining(['2001', '2002']))

    mounted.pop()?.unmount()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    routeHolder.route.query = { taskId: '7' }
    mountWizard()
    await flushPromises()
    await flushPromises()
    expect(workspace.taskId).toBe('7')
    expect(ai.sessionId).toBe('2001')
    expect(createCalls).toBe(2)
    expect(aiApi.history).toHaveBeenCalledWith('2001', expect.anything())
    expect(ai.messages.map((message) => message.content).join('\n')).toContain('A-history')
  })
})
