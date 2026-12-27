/**
 * 前端任务会话恢复与 AI 导航待补切（A1/A2）。
 *
 * 覆盖：
 * - 身份指纹 + taskId → sessionId 的页签持久化与刷新恢复（探活 + loadHistory）；
 * - 失效映射（探活被占、410、无效条目）删除并走既有新会话；
 * - AI 导航在旧 run 未终态时仅对完全匹配的绑定暂缓 startTaskSession，写入结构化待补切记录；
 * - done/error（含取消）终态后只补切一次；快速 B→C 取最新；手动导航/身份切换/刷新/新建对话失效；
 * - B 发号失败清除记录并保留既有失败态，不回退 A、不无界重试；
 * - 任何路径都不写 B→A 映射，且旧回执不写入新轮。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { identityFingerprint, writeAiIdentity } from '@/utils/ai-identity'
import type { SseFrame } from '@/types/sse'
import { installIdentityFixture } from './ai-identity-fixture'
import { channels, FakeBroadcastChannel, FakeLockManager } from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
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

const tasksApi = vi.hoisted(() => ({
  getTask: vi.fn(),
  listTasks: vi.fn(),
  createTask: vi.fn(),
  deleteTask: vi.fn()
}))

const nav = vi.hoisted(() => ({
  current: null as unknown as { name: string; query: Record<string, string> },
  push: vi.fn(),
  onPush: null as null | ((target: { name?: string; query?: Record<string, string> }) => Promise<void> | void)
}))

vi.mock('@/router', async () => {
  const { reactive } = await import('vue')
  const route = reactive({ name: 'export-wizard', query: { taskId: '501' } as Record<string, string> })
  nav.current = route
  nav.push.mockImplementation(async (target: { name?: string; query?: Record<string, string> }) => {
    if (target?.name) {
      route.name = target.name
    }
    route.query = target?.query ?? {}
    if (nav.onPush !== null) {
      await nav.onPush(target)
    }
  })
  const ROUTE_NAMES = {
    taskCenter: 'task-center',
    exportWizard: 'export-wizard',
    importWizard: 'import-wizard',
    excelEditor: 'excel-editor',
    definitions: 'definitions',
    dataBrowser: 'data-browser',
    aiSettings: 'ai-settings'
  }
  return {
    default: {
      push: nav.push,
      replace: nav.push,
      get currentRoute() {
        return { value: route }
      }
    },
    ROUTE_NAMES
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/api/tasks', () => ({ tasksApi }))
vi.mock('@/api/jobs', () => ({
  jobsApi: { listJobs: vi.fn(async () => []), cancelJob: vi.fn(), getIssues: vi.fn(), getJob: vi.fn(), openTaskEvents: vi.fn() }
}))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: vi.fn(async () => []) } }))

const TASK_501 = { id: 501, type: 'EXPORT', title: '任务501', status: 'ACTIVE', items: [], currentStep: 'SELECT_DEFS' }
const TASK_502 = { id: 502, type: 'EXPORT', title: '任务502', status: 'ACTIVE', items: [], currentStep: 'SELECT_DEFS' }
const TASK_503 = { id: 503, type: 'EXPORT', title: '任务503', status: 'ACTIVE', items: [], currentStep: 'SELECT_DEFS' }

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

function streamingMessage(id = 'a-old', runId = 'run-A') {
  return {
    id,
    role: 'assistant',
    content: '',
    parts: [],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false,
    runId
  }
}

function doneFrame(runId: string, seq = '9', cancelled = false): SseFrame {
  return {
    type: 'done',
    runId,
    seq,
    atMs: String(Date.now()),
    cancelled,
    ...(cancelled ? { userStopped: true } : {})
  } as unknown as SseFrame
}

function errorFrame(runId: string, seq = '9'): SseFrame {
  return {
    type: 'error',
    runId,
    seq,
    atMs: String(Date.now()),
    code: 'AI_UPSTREAM_ERROR',
    message: '上游失败'
  } as unknown as SseFrame
}

function persistedMappingKey(): string | null {
  for (let index = 0; index < sessionStorage.length; index += 1) {
    const key = sessionStorage.key(index)
    if (key !== null && key.startsWith('ai-task-sessions:')) {
      return key
    }
  }
  return null
}

function readPersistedMapping(taskId: string): string | undefined {
  const key = persistedMappingKey()
  if (key === null) {
    return undefined
  }
  try {
    const parsed = JSON.parse(sessionStorage.getItem(key) ?? '{}') as Record<string, unknown>
    return typeof parsed[taskId] === 'string' ? parsed[taskId] : undefined
  } catch {
    return undefined
  }
}

function persistedValues(): string[] {
  const key = persistedMappingKey()
  if (key === null) {
    return []
  }
  try {
    return Object.values(JSON.parse(sessionStorage.getItem(key) ?? '{}') as Record<string, string>)
  } catch {
    return []
  }
}

let locks: FakeLockManager
let fixture: ReturnType<typeof installIdentityFixture>
let issued: number
let createCalls: number

function newPinia(): void {
  setActivePinia(createPinia())
}

async function bindTaskA(taskId = '501'): Promise<{ store: ReturnType<typeof useAiStore>; workspace: ReturnType<typeof useWorkspaceStore>; sessionA: string }> {
  const workspace = useWorkspaceStore()
  workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
  const store = useAiStore()
  const ok = await store.startTaskSession(taskId)
  expect(ok).toBe(true)
  const sessionA = store.sessionId
  workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId })
  nav.current.name = 'export-wizard'
  nav.current.query = { taskId }
  return { store, workspace, sessionA }
}

function startActiveRun(store: ReturnType<typeof useAiStore>, runId = 'run-A'): void {
  store.messages = [streamingMessage('a-old', runId)] as never
  store.activeRunId = runId
  store.loading = true
  store.suspended = false
}

async function simulateViewLoad(
  taskId: string,
  options: { notifyRoute?: boolean; navigationToolCallId?: string | null } = {}
): Promise<boolean> {
  const workspace = useWorkspaceStore()
  const store = useAiStore()
  const navigationToolCallId = options.notifyRoute === false
    ? (options.navigationToolCallId ?? null)
    : workspace.noteRouteTaskChanged(taskId)
  const previous = workspace.taskId
  const ok = await store.startTaskSession(taskId, previous, navigationToolCallId)
  if (ok) {
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId })
  }
  return ok
}

function simulateManualRouteChange(taskId: string | null): void {
  const workspace = useWorkspaceStore()
  if (typeof (workspace as unknown as { noteRouteTaskChanged?: (id: string | null) => void }).noteRouteTaskChanged === 'function') {
    ;(workspace as unknown as { noteRouteTaskChanged: (id: string | null) => void }).noteRouteTaskChanged(taskId)
  }
  if (taskId === null) {
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
  }
  nav.current.query = taskId === null ? {} : { taskId }
}

async function aiNavigateTo(targetTaskId: string, toolCallId = 'call-nav-1', runId = 'run-A') {
  const store = useAiStore()
  expect(store.sessionIdentity).not.toBeNull()
  return await executeFrontendTool({
    name: 'restore_task',
    toolCallId,
    runId,
    args: { taskId: targetTaskId },
    budgetMs: 5_000,
    navigation: {
      identityFingerprint: identityFingerprint(store.sessionIdentity!),
      sourceSessionId: store.sessionId
    }
  } as never)
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  channels.clear()
  writeAiIdentity(null)
  newPinia()
  for (const fn of [...Object.values(api), ...Object.values(tasksApi)]) {
    fn.mockReset()
  }
  nav.push.mockClear()
  nav.onPush = null
  nav.current.name = 'export-wizard'
  nav.current.query = { taskId: '501' }
  issued = 2000
  createCalls = 0
  api.createSession.mockImplementation(async () => {
    createCalls += 1
    return String(++issued)
  })
  api.history.mockImplementation(async (sid: string) => ({ sessionId: sid, count: 0, messages: [] }))
  api.runsCurrent.mockResolvedValue(noSuspension())
  api.getContext.mockResolvedValue({ source: 'none' })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.sessionStatus.mockResolvedValue('ALIVE')
  api.frontendToolResult.mockResolvedValue({})
  api.reattachRun.mockImplementation(() => new Promise(() => undefined))
  api.chat.mockImplementation(() => new Promise(() => undefined))
  tasksApi.getTask.mockImplementation(async (id: string | number) => {
    const key = String(id)
    if (key === '501') return TASK_501
    if (key === '502') return TASK_502
    if (key === '503') return TASK_503
    if (key === '7') return { ...TASK_502, id: 7 }
    if (key === '8') return { ...TASK_502, id: 8 }
    if (key === '9') return { ...TASK_502, id: 9 }
    throw new Error('not found')
  })
  tasksApi.listTasks.mockResolvedValue([])
  vi.stubGlobal('BroadcastChannel', FakeBroadcastChannel)
  locks = new FakeLockManager()
  Object.defineProperty(navigator, 'locks', { value: locks, configurable: true })
  fixture = installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '' })
})

afterEach(() => {
  writeAiIdentity(null)
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('A1 持久化任务会话映射', () => {
  it('身份指纹 + taskId → sessionId 写入页签存储；重建 store（刷新）后优先走探活+loadHistory 恢复旧会话', async () => {
    const first = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    expect(await first.startTaskSession('501')).toBe(true)
    const sessionA = first.sessionId
    expect(sessionA).toBe('2001')
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('501')).toBe(sessionA)
    expect(persistedValues()).toContain(sessionA)

    // 刷新：新 pinia/store，sessionStorage 保留（指针 2001 + 任务映射）
    newPinia()
    const second = useAiStore()
    expect(second.sessionId).toBe(sessionA)
    expect(second.sessionRestoredFromStorage).toBe(true)
    api.history.mockClear()
    expect(await second.startTaskSession('501')).toBe(true)
    expect(second.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(api.history).toHaveBeenCalledWith(sessionA, expect.anything())
    expect(Object.values(second.taskSessions)).toContain(sessionA)
  })

  it('探活失败（会话被其他页签持有）：删除失效映射并走既有新会话，不读取旧历史', async () => {
    const sessionA = '1001'
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': sessionA }))
    sessionStorage.setItem(fixture.sessionIdKey, sessionA)
    locks.hold(fixture.lockName(sessionA))
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    api.history.mockClear()
    expect(await store.startTaskSession('501')).toBe(true)
    const fresh = store.sessionId
    expect(fresh).not.toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(api.history).not.toHaveBeenCalledWith(sessionA, expect.anything())
    expect(readPersistedMapping('501')).toBe(fresh)
    expect(persistedValues()).not.toContain(sessionA)
  })

  it('恢复时历史返回 410：删除失效映射并走既有新会话，映射改指向新号', async () => {
    const first = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    expect(await first.startTaskSession('501')).toBe(true)
    const sessionA = first.sessionId

    newPinia()
    const second = useAiStore()
    api.history.mockImplementation(async (sid: string) => {
      if (sid === sessionA) {
        throw new ApiError('session purged', 410, 'SESSION_PURGED', null)
      }
      return { sessionId: sid, count: 0, messages: [] }
    })
    expect(await second.startTaskSession('501')).toBe(true)
    const fresh = second.sessionId
    expect(fresh).not.toBe(sessionA)
    expect(second.sessionId).toBe(fresh)
    expect(readPersistedMapping('501')).toBe(fresh)
    expect(persistedValues()).not.toContain(sessionA)
  })

  it('无效持久化条目：读取时丢弃并删除坏存储，不崩溃，新建会话并回写有效映射', async () => {
    sessionStorage.setItem('ai-task-sessions:7:71', '{"501":"not-a-session","502":42}')
    const store = useAiStore()
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    // 读取即删除坏条目（无效值/非字符串），净化后的存储为空
    expect(sessionStorage.getItem('ai-task-sessions:7:71')).toBeNull()
    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe('2001')
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('501')).toBe('2001')
    expect(readPersistedMapping('502')).toBeUndefined()
  })

  it('sessionStorage 数组根与重复会话坏条目被拒绝并从存储删除', async () => {
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify(['1001', '1002']))
    const store = useAiStore()
    expect(store.taskSessions).toEqual({})
    expect(sessionStorage.getItem('ai-task-sessions:7:71')).toBeNull()
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    expect(await store.startTaskSession('1')).toBe(true)
    expect(createCalls).toBe(1)

    // 同一 session 被两个任务映射：只保留首个，重复条目从存储删除
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': '2001', '502': '2001', 'bad': '2002' }))
    newPinia()
    const cleaned = useAiStore()
    expect(Object.keys(cleaned.taskSessions)).toEqual(['7:71\u0000501'])
    expect(JSON.parse(sessionStorage.getItem('ai-task-sessions:7:71') ?? '{}')).toEqual({ '501': '2001' })
  })

  it('身份切换同时清理旧身份与新身份的持久化任务映射', async () => {
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': '2001' }))
    sessionStorage.setItem('ai-task-sessions:7:72', JSON.stringify({ '502': '2002' }))
    const store = useAiStore()
    await store.enterIdentity({ tenantId: 7, userId: 72 })
    expect(sessionStorage.getItem('ai-task-sessions:7:71')).toBeNull()
    expect(sessionStorage.getItem('ai-task-sessions:7:72')).toBeNull()
    expect(store.taskSessions).toEqual({})
  })

  it('removeTaskSessionMapping 即使内存无键也清理持久化条目', async () => {
    const store = useAiStore()
    expect(store.taskSessions).toEqual({})
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': '1001' }))
    store.removeTaskSessionMapping('501', fixture.identity)
    expect(sessionStorage.getItem('ai-task-sessions:7:71')).toBeNull()
  })

  it('持久化回退映射在探活/代次校验通过前不写入任务映射（迟到 op 不落盘）', async () => {
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': '1001' }))
    const originalRequest = locks.request.bind(locks)
    let releaseProbe!: () => void
    const probeGate = new Promise<void>((resolve) => {
      releaseProbe = resolve
    })
    locks.request = ((name: string, options: { ifAvailable?: boolean }, callback: (lock: unknown) => unknown) => {
      if (name === fixture.lockName('1001')) {
        return probeGate.then(() => originalRequest(name, options, callback))
      }
      return originalRequest(name, options, callback)
    }) as typeof locks.request
    // 让内存先空出来，迫使 startTaskSession 走持久化回退
    const store = useAiStore()
    store.taskSessions = {}
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem')
    const first = store.startTaskSession('501')
    // 探活在途时，较新的任务会话操作推进 taskSessionOp
    const second = store.startTaskSession('502')
    expect(await second).toBe(true)
    const persistedBeforeProbe = sessionStorage.getItem('ai-task-sessions:7:71')
    releaseProbe()
    expect(await first).toBe(false)
    // 第一次操作未获准，映射未被它写入/改写（仍只有第二次操作绑定的 502）
    expect(readPersistedMapping('502')).toBe(store.sessionId)
    expect(persistedBeforeProbe).not.toContain('501')
    expect(setItemSpy.mock.calls.filter(([key]) => key === 'ai-task-sessions:7:71').length)
      .toBe(1)
    setItemSpy.mockRestore()
  })

  it('mapped===sessionId 分支拒绝 B→A 残留映射并新建独立会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    // 注入坏残留：目标 7 的持久化/内存映射指向当前属于 501 的会话 A
    const key7 = '7:71\u00007'
    store.taskSessions = { ...store.taskSessions, [key7]: sessionA }
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': sessionA, '7': sessionA }))
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: '501' })
    const ok = await store.startTaskSession('7', '501')
    expect(ok).toBe(true)
    expect(store.sessionId).not.toBe(sessionA)
    expect(Object.entries(store.taskSessions).some(([key, value]) => key.endsWith('\u00007') && value === sessionA)).toBe(false)
    expect(readPersistedMapping('7')).not.toBe(sessionA)
    expect(readPersistedMapping('7')).toBe(store.sessionId)
  })

  it('复制页签：整份 sessionStorage 清空并新建会话时，任务映射同步清空，不继承旧页签映射', async () => {
    sessionStorage.clear()
    const duplicated = installIdentityFixture({ tenantId: 7, userId: 71, sessionId: '1001' })
    sessionStorage.setItem('ai-task-sessions:7:71', JSON.stringify({ '501': '1001' }))
    locks.hold(duplicated.lockName('1001'))
    const store = useAiStore()
    const pending = store.ensureTabOwnership()
    expect(pending).not.toBeNull()
    await pending
    await vi.waitFor(() => expect(store.sessionId).not.toBe('1001'))
    expect(store.sessionId).not.toBe('')
    expect(Object.keys(store.taskSessions)).toHaveLength(0)
    expect(readPersistedMapping('501')).toBeUndefined()
    expect((useWorkspaceStore() as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
  })

  it('resetSession（新建对话）同步移除旧会话的任务映射并持久化；其他会话映射保留', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    expect(await store.startTaskSession('502')).toBe(true)
    const sessionB = store.sessionId
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: '502' })
    expect(readPersistedMapping('501')).toBe(sessionA)
    expect(readPersistedMapping('502')).toBe(sessionB)

    await store.resetSession()
    expect(readPersistedMapping('502')).toBeUndefined()
    expect(readPersistedMapping('501')).toBe(sessionA)
    expect(Object.values(store.taskSessions)).not.toContain(sessionB)
    expect(Object.values(store.taskSessions)).toContain(sessionA)
  })
})

describe('A2 AI 导航结构化待补切与确定收口', () => {
  it('run 未终态：完全匹配时暂缓 startTaskSession；终态 done 后只补切一次到 B，不写 B→A 映射，旧回执不落新轮', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }

    const execution = await aiNavigateTo('7', 'call-nav-1')
    expect(execution.outcome).toBe('ok')
    const pending = (workspace as unknown as { pendingAiTaskNavigation?: Record<string, unknown> | null }).pendingAiTaskNavigation
    expect(pending).toMatchObject({
      identityFingerprint: '7:71',
      sourceSessionId: sessionA,
      runId: 'run-A',
      toolCallId: 'call-nav-1',
      targetTaskId: '7'
    })
    expect(typeof pending?.navigationGeneration).toBe('number')
    // 暂缓：仍停留在旧任务 A 的会话；没有 B 的映射；没有为 B 发号
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(Object.values(store.taskSessions)).toContain(sessionA)
    expect(Object.entries(store.taskSessions).some(([key, value]) => key.endsWith('\u00007') && value === sessionA)).toBe(false)
    expect(readPersistedMapping('7')).toBeUndefined()
    expect(workspace.taskId).toBe('7')

    store.handleFrame(doneFrame('run-A'))
    await vi.waitFor(() => {
      expect(store.sessionId).not.toBe(sessionA)
      expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
      expect(readPersistedMapping('7')).toBe(store.sessionId)
    })
    const sessionB = store.sessionId
    expect(sessionB).not.toBe('')
    expect(createCalls).toBe(2)
    expect(Object.entries(store.taskSessions).some(([key, value]) => key.endsWith('\u00007') && value === sessionB)).toBe(true)
    expect(Object.entries(store.taskSessions).some(([key, value]) => key.endsWith('\u0000501') && value === sessionA)).toBe(true)
    expect(Object.entries(store.taskSessions).some(([key, value]) => key.endsWith('\u00007') && value === sessionA)).toBe(false)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(readPersistedMapping('7')).toBe(sessionB)

    // 重复终态 / 迟到帧：不二次补切，不把旧回执写进新轮
    store.handleFrame(doneFrame('run-A', '10'))
    store.handleFrame({ type: 'delta', runId: 'run-A', seq: '11', text: 'LATE-OLD-FRAME' } as unknown as SseFrame, 'a-old')
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(store.sessionId).toBe(sessionB)
    expect(createCalls).toBe(2)
    expect(store.messages.map((message) => message.content).join('\n')).not.toContain('LATE-OLD-FRAME')
  })

  it('快速 B→C：同一 run 以最新记录替换旧记录，只补切到 C 一次；B 不创建会话、无 B→A/B→C 映射', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-B')).outcome).toBe('ok')
    const generationAfterB = (workspace as unknown as { pendingAiTaskNavigation?: { navigationGeneration: number } }).pendingAiTaskNavigation?.navigationGeneration
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)

    expect((await aiNavigateTo('9', 'call-nav-C')).outcome).toBe('ok')
    const pending = (workspace as unknown as {
      pendingAiTaskNavigation?: { toolCallId: string; targetTaskId: string; navigationGeneration: number }
    }).pendingAiTaskNavigation
    expect(pending).toMatchObject({ toolCallId: 'call-nav-C', targetTaskId: '9' })
    expect(pending?.navigationGeneration).toBeGreaterThan(generationAfterB ?? 0)
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('7')).toBeUndefined()

    store.handleFrame(doneFrame('run-A'))
    await vi.waitFor(() => {
      expect(store.sessionId).not.toBe(sessionA)
      expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
      expect(readPersistedMapping('9')).toBe(store.sessionId)
    })
    const sessionC = store.sessionId
    expect(createCalls).toBe(2)
    expect(readPersistedMapping('9')).toBe(sessionC)
    expect(readPersistedMapping('7')).toBeUndefined()
    expect(Object.entries(store.taskSessions).some(([, value]) => value === sessionA)).toBe(true)
    expect(Object.entries(store.taskSessions).some(([key]) => key.endsWith('\u00007'))).toBe(false)
    expect(Object.entries(store.taskSessions).some(([key]) => key.endsWith('\u00009') && valueIs(key, store.taskSessions, sessionC))).toBe(true)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
  })

  it('同任务返回：已在目标任务/页面时幂等直返，不写待补切记录也不切会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    // 已在 501（taskType=EXPORT）→ restore_task(501) 应幂等
    const execution = await aiNavigateTo('501', 'call-same')
    expect(execution.outcome).toBe('ok')
    expect(execution.code).toBe('UI_ALREADY_ON_PAGE')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(Object.values(store.taskSessions)).toEqual([sessionA])
  })

  it('手动导航：旧记录失效，终态不迟到补切；手动切任务保持既有隔离行为', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-B')).outcome).toBe('ok')
    expect(store.sessionId).toBe(sessionA)

    simulateManualRouteChange('503')
    await simulateViewLoad('503')
    const sessionManual = store.sessionId
    expect(sessionManual).not.toBe(sessionA)
    expect(createCalls).toBe(2)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(readPersistedMapping('7')).toBeUndefined()

    store.handleFrame(doneFrame('run-A'))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(store.sessionId).toBe(sessionManual)
    expect(createCalls).toBe(2)
    expect(readPersistedMapping('7')).toBeUndefined()
  })

  it('真实 stop→send：stop 本地确定收口待补切（不依赖取消终帧），B 后续新轮使用 B 独立会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    const chats: Array<{
      request: { sessionId?: string }
      handlers: { onFrame?: (frame: SseFrame) => void }
      signal?: AbortSignal
    }> = []
    api.chat.mockImplementation((request: unknown, handlers: unknown, options: unknown) => {
      const call = {
        request: request as { sessionId?: string },
        handlers: handlers as { onFrame?: (frame: SseFrame) => void },
        signal: (options as { signal?: AbortSignal } | undefined)?.signal
      }
      chats.push(call)
      if (chats.length === 1) {
        return new Promise((_resolve, reject) => {
          call.signal?.addEventListener('abort', () => reject(new Error('aborted')))
        })
      }
      return Promise.resolve({ terminal: true })
    })
    const firstSend = store.send('第一轮问题')
    await vi.waitFor(() => expect(chats).toHaveLength(1))
    expect(chats[0]?.request.sessionId).toBe(sessionA)
    chats[0]?.handlers.onFrame?.({ type: 'start', runId: 'run-A', seq: '1', atMs: Date.now() } as unknown as SseFrame)
    await vi.waitFor(() => expect(store.activeRunId).toBe('run-A'))

    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'call-nav-stop',
      name: 'restore_task',
      args: JSON.stringify({ taskId: '7' }),
      runId: 'run-A',
      seq: '2',
      atMs: Date.now()
    } as unknown as SseFrame)
    await vi.waitFor(() => expect(workspace.taskId).toBe('7'))
    expect(store.sessionId).toBe(sessionA)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()

    await store.stop()
    expect(chats[0]?.signal?.aborted).toBe(true)
    await vi.waitFor(() => expect(store.sessionId).not.toBe(sessionA))
    const sessionB = store.sessionId
    expect(sessionB).not.toBe('')
    expect(readPersistedMapping('7')).toBe(sessionB)
    expect(readPersistedMapping('501')).toBe(sessionA)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(Object.entries(store.taskSessions)
      .some(([key, value]) => key.endsWith('\u00007') && value === sessionA)).toBe(false)
    expect((await firstSend).outcome).toBe('cancelled')

    const secondSend = store.send('B 的独立问题')
    await vi.waitFor(() => expect(chats).toHaveLength(2))
    expect(chats[1]?.request.sessionId).toBe(sessionB)
    expect(chats[1]?.request.sessionId).not.toBe(sessionA)
    await secondSend
  })

  it('run error：终态后一次性补切到 B', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-B')).outcome).toBe('ok')
    store.handleFrame(errorFrame('run-A'))
    await vi.waitFor(() => {
      expect(store.sessionId).not.toBe(sessionA)
      expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
      expect(readPersistedMapping('7')).toBe(store.sessionId)
    })
    expect(createCalls).toBe(2)
  })

  it('刷新：待补切记录不持久化、不复活；刷新后按 A1 映射恢复或为 B 新建独立会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-B')).outcome).toBe('ok')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()

    newPinia()
    const refreshed = useAiStore()
    const refreshedWorkspace = useWorkspaceStore()
    expect((refreshedWorkspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(refreshed.sessionId).toBe(sessionA)
    refreshedWorkspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null })
    expect(await refreshed.startTaskSession('7')).toBe(true)
    const sessionB = refreshed.sessionId
    expect(sessionB).not.toBe(sessionA)
    expect(createCalls).toBe(2)
    expect(readPersistedMapping('7')).toBe(sessionB)
    expect(Object.values(refreshed.taskSessions)).toContain(sessionA)
    // 没有从刷新中恢复出任何 B→A 待切
    expect((refreshedWorkspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
  })

  it('身份切换：旧待补切记录失效；终态不迟到补切；任务映射不跨身份', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-B')).outcome).toBe('ok')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()

    await store.enterIdentity({ tenantId: 7, userId: 72 }, { forceNewSession: true })
    const sessionNewIdentity = store.sessionId
    expect(sessionNewIdentity).not.toBe('')
    expect(sessionNewIdentity).not.toBe(sessionA)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(Object.keys(store.taskSessions)).toHaveLength(0)

    const callsAfterSwitch = createCalls
    store.handleFrame(doneFrame('run-A'))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(store.sessionId).toBe(sessionNewIdentity)
    expect(createCalls).toBe(callsAfterSwitch)
    expect(readPersistedMapping('7')).toBeUndefined()
  })

  it('B 补切发号失败：清除记录并显示既有失败态，不回退 A，不无界重试', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-B')).outcome).toBe('ok')
    expect(store.sessionId).toBe(sessionA)

    api.createSession.mockRejectedValue(new Error('issue boom'))
    const callsBeforeDone = createCalls
    store.handleFrame(doneFrame('run-A'))
    await vi.waitFor(() => expect(store.sessionIssueFailed).toBe(true))
    await new Promise((resolve) => setTimeout(resolve, 30))
    expect(store.sessionId).toBe('')
    expect(store.sessionId).not.toBe(sessionA)
    expect(store.sessionIssueFailed).toBe(true)
    expect(store.noticeCode).toBe('ai.notice.sessionIssueFailed')
    expect(createCalls).toBe(callsBeforeDone)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(readPersistedMapping('7')).toBeUndefined()
    expect(Object.entries(store.taskSessions).some(([key]) => key.endsWith('\u00007'))).toBe(false)
  })

  it('工具超时不等于 run 终态：导航工具预算到点不提前补切，终态到达后才补切一次', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    let releasePush!: () => void
    const pushGate = new Promise<void>((resolve) => {
      releasePush = resolve
    })
    nav.onPush = async (target) => {
      await pushGate
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    const execution = await executeFrontendTool({
      name: 'restore_task',
      toolCallId: 'call-nav-timeout',
      runId: 'run-A',
      args: { taskId: '7' },
      budgetMs: 20,
      navigation: {
        identityFingerprint: identityFingerprint(store.sessionIdentity!),
        sourceSessionId: store.sessionId
      }
    } as never)
    expect(execution.outcome).toBe('timeout')
    expect(store.sessionId).toBe(sessionA)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()
    expect(createCalls).toBe(1)

    releasePush()
    await vi.waitFor(() => expect(workspace.taskId).toBe('7'))
    store.handleFrame(doneFrame('run-A'))
    await vi.waitFor(() => expect(store.sessionId).not.toBe(sessionA))
    expect(createCalls).toBe(2)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
  })

  it('从 frontend_tool_request 捕获来源：待补切记录字段来自真实帧与当前轮会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'call-frame-1',
      name: 'restore_task',
      args: JSON.stringify({ taskId: '7' }),
      runId: 'run-A',
      seq: '2'
    } as unknown as SseFrame)
    await vi.waitFor(() => {
      const pending = (workspace as unknown as { pendingAiTaskNavigation?: Record<string, unknown> | null }).pendingAiTaskNavigation
      expect(pending).not.toBeNull()
      expect(pending).toMatchObject({
        identityFingerprint: '7:71',
        sourceSessionId: sessionA,
        runId: 'run-A',
        toolCallId: 'call-frame-1',
        targetTaskId: '7'
      })
    })
    expect(store.sessionId).toBe(sessionA)
  })

  it('UI_ALREADY_ON_PAGE 早退也作废旧待补切记录（新 AI 导航旧记录不悬挂）', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-old')).outcome).toBe('ok')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()
    // 已在目标页/任务：再次 restore_task 走 UI_ALREADY_ON_PAGE 早退，必须清掉旧记录
    const again = await aiNavigateTo('7', 'call-nav-again')
    expect(again.outcome).toBe('ok')
    expect(again.code).toBe('UI_ALREADY_ON_PAGE')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    const callsAfter = createCalls
    store.handleFrame(doneFrame('run-A'))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(createCalls).toBe(callsAfter)
    expect(store.sessionId).toBe(sessionA)
    expect(readPersistedMapping('7')).toBeUndefined()
  })

  it('手动导航到同目标 B 使旧记录失效；AI 导航 armed 首次路由到达不被误伤', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-ai')).outcome).toBe('ok')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()
    expect(store.sessionId).toBe(sessionA)
    // 同目标再次到达（armed 已消费）按手动导航作废旧记录
    workspace.noteRouteTaskChanged('7')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    const callsAfter = createCalls
    store.handleFrame(doneFrame('run-A'))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(callsAfter)
    expect(readPersistedMapping('7')).toBeUndefined()
  })

  it('deferral 完全匹配校验真实导航 toolCallId：生产 startTaskSession 对视图绑定不匹配 fail-closed', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        const arrivalToolCallId = workspace.noteRouteTaskChanged(targetTaskId)
        expect(arrivalToolCallId).toBe('call-nav-match')
        const ok = await store.startTaskSession(targetTaskId, workspace.taskId, 'wrong-tool-call')
        if (ok) {
          workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: targetTaskId })
        }
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-match')).outcome).toBe('ok')
    expect(store.sessionId).not.toBe(sessionA)
    expect(createCalls).toBe(2)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(readPersistedMapping('7')).toBe(store.sessionId)
    expect(Object.entries(store.taskSessions)
      .some(([key, value]) => key.endsWith('\u00007') && value === sessionA)).toBe(false)
  })

  it('not-owned 旧轮终态同样作废旧 run 记录且不切当前新轮', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-old-run')).outcome).toBe('ok')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()
    // 用户已开始新轮 run-B：旧轮 run-A 的终态以旧宿主 assistantId 迟到，进入 !ownedByActiveRound 分支
    store.messages = [streamingMessage('a-old', 'run-A'), streamingMessage('a-new', 'run-B')] as never
    store.activeRunId = 'run-B'
    store.loading = true
    const callsBefore = createCalls
    store.handleFrame(doneFrame('run-A'), 'a-old')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(callsBefore)
    expect(readPersistedMapping('7')).toBeUndefined()
  })

  it('当前 run 终态清除异 run 旧残留记录（旧记录不悬挂）', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    // 手动注入旧 run-A 记录，再把当前活动轮切到 run-B
    expect((await aiNavigateTo('7', 'call-nav-old')).outcome).toBe('ok')
    const pending = (workspace as unknown as {
      pendingAiTaskNavigation?: { runId: string } | null
    }).pendingAiTaskNavigation
    if (pending !== null && pending !== undefined) {
      pending.runId = 'run-A'
    }
    store.messages = [streamingMessage('a-new', 'run-B')] as never
    store.activeRunId = 'run-B'
    store.handleFrame(doneFrame('run-B'), 'a-new')
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(store.sessionId).toBe(sessionA)
    expect(readPersistedMapping('7')).toBeUndefined()
  })

  it('补切 await 后重查路由/代次：等待发号期间切走路由则不切到 B、不写映射', async () => {
    const { store, sessionA } = await bindTaskA('501')
    startActiveRun(store)
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-route-change')).outcome).toBe('ok')
    let releaseCreate!: (value: string) => void
    const delayedCreate = new Promise<string>((resolve) => {
      releaseCreate = resolve
    })
    api.createSession.mockImplementationOnce(() => delayedCreate)
    store.handleFrame(doneFrame('run-A'))
    await vi.waitFor(() => expect(api.createSession).toHaveBeenCalled())
    // 发号在途时用户离开任务路由（手动导航：路由清空，代次推进）
    simulateManualRouteChange(null)
    releaseCreate('2999')
    await new Promise((resolve) => setTimeout(resolve, 30))
    expect(store.sessionId).not.toBe('2999')
    expect(store.sessionId).not.toBe(sessionA)
    expect(readPersistedMapping('7')).toBeUndefined()
    expect((useWorkspaceStore() as unknown as { aiTaskNavigationCompletion?: unknown }).aiTaskNavigationCompletion).toBeNull()
  })

  it('cancel HTTP 延迟时：补切/新会话建立后 send 仍须等待 stop gate，stop 自己 finally 才复位 stopping', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    const chats: Array<{
      request: { sessionId?: string }
      handlers: { onFrame?: (frame: SseFrame) => void }
      signal?: AbortSignal
    }> = []
    api.chat.mockImplementation((request: unknown, handlers: unknown, options: unknown) => {
      const call = {
        request: request as { sessionId?: string },
        handlers: handlers as { onFrame?: (frame: SseFrame) => void },
        signal: (options as { signal?: AbortSignal } | undefined)?.signal
      }
      chats.push(call)
      if (chats.length === 1) {
        return new Promise((_resolve, reject) => {
          call.signal?.addEventListener('abort', () => reject(new Error('aborted')))
        })
      }
      return Promise.resolve({ terminal: true })
    })
    let releaseCancel: (() => void) | null = null
    api.cancel.mockImplementation(() => new Promise((resolve) => {
      releaseCancel = () => resolve({})
    }))
    const firstSend = store.send('第一轮问题')
    await vi.waitFor(() => expect(chats).toHaveLength(1))
    chats[0]?.handlers.onFrame?.({ type: 'start', runId: 'run-A', seq: '1', atMs: Date.now() } as unknown as SseFrame)
    await vi.waitFor(() => expect(store.activeRunId).toBe('run-A'))

    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'call-nav-stop-delayed',
      name: 'restore_task',
      args: JSON.stringify({ taskId: '7' }),
      runId: 'run-A',
      seq: '2',
      atMs: Date.now()
    } as unknown as SseFrame)
    await vi.waitFor(() => expect(workspace.taskId).toBe('7'))
    expect(store.sessionId).toBe(sessionA)
    expect((workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).not.toBeNull()

    const stopPromise = store.stop()
    await vi.waitFor(() => expect(api.cancel).toHaveBeenCalledTimes(1))
    await vi.waitFor(() => expect(readPersistedMapping('7')).toBeDefined())
    const sessionB = readPersistedMapping('7')!
    expect(store.sessionId).toBe(sessionB)
    expect(sessionB).not.toBe(sessionA)
    // 补切/新会话已完成、cancel HTTP 仍延迟：stop 尚未 finally ⇒ stopping 必须仍为 true，send 必须等 stop gate
    expect(store.stopping).toBe(true)
    const secondSend = store.send('B 的独立问题')
    await new Promise((resolve) => setTimeout(resolve, 40))
    expect(chats).toHaveLength(1)
    expect(api.chat).toHaveBeenCalledTimes(1)

    releaseCancel!()
    await stopPromise
    expect(store.stopping).toBe(false)
    await vi.waitFor(() => expect(chats).toHaveLength(2))
    expect(chats[1]?.request.sessionId).toBe(sessionB)
    expect(chats[1]?.request.sessionId).not.toBe(sessionA)
    expect((await firstSend).outcome).toBe('cancelled')
    await secondSend
  })

  it('迟到旧 stop finally 不得清除新一轮 stop 的 stopping 与 stop gate', async () => {
    const { store } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    api.chat.mockImplementation(() => Promise.resolve({ terminal: true }))
    let releaseFirstCancel: (() => void) | null = null
    let releaseSecondCancel: (() => void) | null = null
    api.cancel
      .mockImplementationOnce(() => new Promise((resolve) => {
        releaseFirstCancel = () => resolve({})
      }))
      .mockImplementationOnce(() => new Promise((resolve) => {
        releaseSecondCancel = () => resolve({})
      }))

    const firstStop = store.stop()
    expect(store.stopping).toBe(true)
    expect(api.cancel).toHaveBeenCalledTimes(1)

    // 新建对话（其他新建/重置会话路径）保留既有行为：复位 stopping 并发新会话
    await store.resetSession()
    expect(store.stopping).toBe(false)
    expect(store.sessionId).not.toBe('')
    startActiveRun(store, 'run-N')
    const secondStop = store.stop()
    expect(store.stopping).toBe(true)
    expect(api.cancel).toHaveBeenCalledTimes(2)

    // 旧 stop 的 cancel 迟到返回：其 finally 不得清除新 stop 的 stopping 与 gate
    releaseFirstCancel!()
    await firstStop
    expect(store.stopping).toBe(true)
    let secondSendSettled = false
    const secondSend = store.send('新轮问题').then((result) => {
      secondSendSettled = true
      return result
    })
    await new Promise((resolve) => setTimeout(resolve, 40))
    expect(secondSendSettled).toBe(false)
    expect(api.chat).not.toHaveBeenCalled()

    releaseSecondCancel!()
    await secondStop
    expect(store.stopping).toBe(false)
    await secondSend
    expect(api.chat).toHaveBeenCalledTimes(1)
  })

  it('同目标新导航建立新 completion 后：旧补切 guard 失败不得清新令牌、不写旧会话映射、不二次补切', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }
    expect((await aiNavigateTo('7', 'call-nav-old', 'run-A')).outcome).toBe('ok')
    let releaseOldCreate!: (value: string) => void
    const delayedOldCreate = new Promise<string>((resolve) => {
      releaseOldCreate = resolve
    })
    api.createSession.mockImplementationOnce(() => delayedOldCreate)
    store.handleFrame(doneFrame('run-A'))
    await vi.waitFor(() => expect(api.createSession).toHaveBeenCalledTimes(2))

    // 旧补切仍等待发号时，同目标新导航建立并收口出新的 completion 令牌
    workspace.beginPendingAiTaskNavigation({
      identityFingerprint: '7:71',
      sourceSessionId: sessionA,
      runId: 'run-B',
      toolCallId: 'call-nav-new',
      targetTaskId: '7'
    })
    expect(workspace.consumePendingAiTaskNavigationForTerminal({
      identityFingerprint: '7:71',
      sourceSessionId: sessionA,
      runId: 'run-B',
      routeTaskId: '7'
    })).toBe('7')
    const newCompletion = (workspace as unknown as {
      aiTaskNavigationCompletion: { targetTaskId: string; navigationGeneration: number } | null
    }).aiTaskNavigationCompletion
    expect(newCompletion).not.toBeNull()

    releaseOldCreate('2002')
    await new Promise((resolve) => setTimeout(resolve, 30))

    // 旧 guard 必须失败：不绑定旧会话、不清新 completion、不发第二次号
    expect((workspace as unknown as {
      aiTaskNavigationCompletion: { targetTaskId: string; navigationGeneration: number } | null
    }).aiTaskNavigationCompletion).toEqual(newCompletion)
    expect(readPersistedMapping('7')).toBeUndefined()
    expect(store.sessionId).not.toBe('2002')
    expect(Object.entries(store.taskSessions)
      .some(([key, value]) => key.endsWith('\u00007') && value === '2002')).toBe(false)
    const callsAfterOld = api.createSession.mock.calls.length
    // 旧轮迟到终态只能幂等处理：无 pending 记录 ⇒ 不二次补切、不再发号、不污染新 completion
    store.handleFrame(doneFrame('run-A'))
    store.handleFrame(doneFrame('run-A'))
    await new Promise((resolve) => setTimeout(resolve, 30))
    expect(api.createSession.mock.calls.length).toBe(callsAfterOld)
    expect((workspace as unknown as {
      aiTaskNavigationCompletion: { targetTaskId: string; navigationGeneration: number } | null
    }).aiTaskNavigationCompletion).toEqual(newCompletion)
    expect((workspace as unknown as { pendingAiTaskNavigation: unknown }).pendingAiTaskNavigation).toBeNull()
  })

  it('finishAiTaskNavigationCompletion 按 navigationGeneration 精确归属：旧代次 finish 不得清除同目标新 completion', () => {
    const workspace = useWorkspaceStore()
    workspace.beginPendingAiTaskNavigation({
      identityFingerprint: '7:71',
      sourceSessionId: 's-old',
      runId: 'run-old',
      toolCallId: 'call-old',
      targetTaskId: '7'
    })
    expect(workspace.consumePendingAiTaskNavigationForTerminal({
      identityFingerprint: '7:71',
      sourceSessionId: 's-old',
      runId: 'run-old',
      routeTaskId: '7'
    })).toBe('7')
    const oldCompletion = (workspace as unknown as {
      aiTaskNavigationCompletion: { targetTaskId: string; navigationGeneration: number } | null
    }).aiTaskNavigationCompletion
    expect(oldCompletion).not.toBeNull()

    workspace.beginPendingAiTaskNavigation({
      identityFingerprint: '7:71',
      sourceSessionId: 's-new',
      runId: 'run-new',
      toolCallId: 'call-new',
      targetTaskId: '7'
    })
    expect(workspace.consumePendingAiTaskNavigationForTerminal({
      identityFingerprint: '7:71',
      sourceSessionId: 's-new',
      runId: 'run-new',
      routeTaskId: '7'
    })).toBe('7')
    const newCompletion = (workspace as unknown as {
      aiTaskNavigationCompletion: { targetTaskId: string; navigationGeneration: number } | null
    }).aiTaskNavigationCompletion
    expect(newCompletion).not.toBeNull()
    expect(newCompletion!.navigationGeneration).not.toBe(oldCompletion!.navigationGeneration)

    expect(workspace.isAiTaskNavigationCompletionCurrent('7', oldCompletion!.navigationGeneration)).toBe(false)
    expect(workspace.isAiTaskNavigationCompletionCurrent('7', newCompletion!.navigationGeneration)).toBe(true)
    workspace.finishAiTaskNavigationCompletion('7', oldCompletion!.navigationGeneration)
    expect((workspace as unknown as {
      aiTaskNavigationCompletion: { targetTaskId: string; navigationGeneration: number } | null
    }).aiTaskNavigationCompletion).toEqual(newCompletion)

    workspace.finishAiTaskNavigationCompletion('7', newCompletion!.navigationGeneration)
    expect((workspace as unknown as { aiTaskNavigationCompletion: unknown }).aiTaskNavigationCompletion).toBeNull()
  })

  it('create_task 成功后同 run 导航新任务：保留创建会话、清 pending/marker、done 后不二次补切', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }

    store.handleFrame({
      type: 'tool_result',
      toolCallId: 'call-create-8',
      name: 'create_task',
      kind: 'CONFIRM',
      executed: true,
      outcome: 'ok',
      result: '任务 #8 已创建',
      target: { taskId: '8', type: 'EXPORT' },
      runId: 'run-A',
      seq: '2',
      atMs: String(Date.now())
    } as unknown as SseFrame)
    expect((store as unknown as { pendingCreatedTask: unknown }).pendingCreatedTask).not.toBeNull()

    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'host-nav-run-A-8',
      name: 'navigate_to',
      args: JSON.stringify({ page: 'export', taskId: '8' }),
      runId: 'run-A',
      seq: '3',
      atMs: String(Date.now()),
      timeoutSeconds: 120
    } as unknown as SseFrame)
    await vi.waitFor(() => expect(workspace.taskId).toBe('8'))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalled())

    expect((workspace as unknown as {
      pendingAiTaskNavigation?: { toolCallId: string; targetTaskId: string } | null
    }).pendingAiTaskNavigation).toBeNull()
    expect((store as unknown as { pendingCreatedTask: unknown }).pendingCreatedTask).toBeNull()
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('8')).toBe(sessionA)

    store.handleFrame({
      type: 'delta',
      runId: 'run-A',
      seq: '4',
      text: '导出作业已提交，进度请在当前页面查看。',
      atMs: String(Date.now())
    } as unknown as SseFrame)
    expect(store.messages.map((message) => message.content).join('\n'))
      .toContain('导出作业已提交，进度请在当前页面查看。')

    store.handleFrame(doneFrame('run-A', '5'))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('8')).toBe(sessionA)
    expect(store.messages.map((message) => message.content).join('\n'))
      .toContain('导出作业已提交，进度请在当前页面查看。')
    expect((workspace as unknown as { pendingAiTaskNavigation: unknown }).pendingAiTaskNavigation).toBeNull()
    expect((store as unknown as { pendingCreatedTask: unknown }).pendingCreatedTask).toBeNull()

    // 重复终态不得二次补切/二次发号/清空消息
    store.handleFrame(doneFrame('run-A', '6'))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(store.messages.map((message) => message.content).join('\n'))
      .toContain('导出作业已提交，进度请在当前页面查看。')
  })

  it('create_task 同 run 导航并写映射后真实刷新：路由 B 恢复创建会话与 history/待决卡，不额外发号/重跑模型或导航，待决卡可操作', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-create-refresh')
    const historyText = '创建任务时的用户消息'
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }

    store.handleFrame({
      type: 'tool_result',
      toolCallId: 'call-create-8-refresh',
      name: 'create_task',
      kind: 'CONFIRM',
      executed: true,
      outcome: 'ok',
      result: '任务 #8 已创建',
      target: { taskId: '8', type: 'EXPORT' },
      runId: 'run-create-refresh',
      seq: '2',
      atMs: String(Date.now())
    } as unknown as SseFrame)
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'host-nav-run-create-refresh-8',
      name: 'navigate_to',
      args: JSON.stringify({ page: 'export', taskId: '8' }),
      runId: 'run-create-refresh',
      seq: '3',
      atMs: String(Date.now()),
      timeoutSeconds: 120
    } as unknown as SseFrame)
    await vi.waitFor(() => expect(workspace.taskId).toBe('8'))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalled())

    const createdPending = (workspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation ?? null
    const createdMarker = (store as unknown as { pendingCreatedTask: unknown }).pendingCreatedTask
    const createdMapping = readPersistedMapping('8')
    const createdPersistedValues = persistedValues()
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(sessionStorage.getItem(fixture.sessionIdKey)).toBe(sessionA)

    const navCallsAfterCreate = nav.push.mock.calls.length
    const createCallsAfterCreate = api.createSession.mock.calls.length
    const chatCallsAfterCreate = api.chat.mock.calls.length

    // 真实刷新：新建 Pinia/store，保留同页签 sessionStorage（会话指针 + 任务映射），内存 pending 清空
    api.history.mockImplementation(async (sid: string) => ({
      sessionId: sid,
      count: 1,
      messages: [{ type: 'USER', text: historyText }]
    }))
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-refresh-8',
      snapshotStatus: 'PENDING',
      pendingEntries: [{
        toolCallId: 'g-refresh-8',
        entryStatus: 'PENDING',
        kind: 'FRONTEND',
        name: 'generative_form',
        arguments: JSON.stringify({
          form: {
            purpose: 'SELECT_DEFINITIONS',
            fields: [{
              key: 'defCodes',
              label: '配置项',
              type: 'multi_select',
              required: true,
              options: [{ value: 'MERP_HTAX_SS_030', label: '申报表' }]
            }]
          }
        }),
        batchIndex: 0,
        req: true
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      archiveMaxSeq: '4'
    })
    api.history.mockClear()
    api.frontendToolResult.mockClear()
    api.frontendToolResult.mockResolvedValue({ accepted: true, duplicate: false })

    newPinia()
    const refreshed = useAiStore()
    const refreshedWorkspace = useWorkspaceStore()
    expect(refreshed.sessionId).toBe(sessionA)
    expect(refreshed.sessionRestoredFromStorage).toBe(true)
    expect((refreshedWorkspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect((refreshed as unknown as { pendingCreatedTask: unknown }).pendingCreatedTask).toBeNull()
    nav.current.name = 'export-wizard'
    nav.current.query = { taskId: '8' }
    refreshedWorkspace.enterPage({
      pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: null
    })

    expect(await refreshed.startTaskSession('8')).toBe(true)

    expect(refreshed.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(api.createSession).toHaveBeenCalledTimes(createCallsAfterCreate)
    expect(readPersistedMapping('8')).toBe(sessionA)
    expect(persistedValues()).toEqual([sessionA])
    expect(api.history).toHaveBeenCalledWith(sessionA, expect.anything())
    expect(refreshed.historyLoaded).toBe(true)
    expect(refreshed.messages.some((message) => message.content.includes(historyText)
      || message.parts.some((part) => part.kind === 'text' && part.text.includes(historyText)))).toBe(true)
    expect(api.runsCurrent).toHaveBeenCalledWith(sessionA)
    expect(refreshed.suspended).toBe(true)
    expect(refreshed.activeForm?.toolCallId).toBe('g-refresh-8')
    expect(refreshed.activeForm?.status).toBe('filling')
    expect(refreshed.activeForm?.runId).toBe('run-refresh-8')
    expect(api.chat).toHaveBeenCalledTimes(chatCallsAfterCreate)
    expect(nav.push).toHaveBeenCalledTimes(navCallsAfterCreate)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(0)
    expect((refreshedWorkspace as unknown as { pendingAiTaskNavigation?: unknown }).pendingAiTaskNavigation).toBeNull()
    expect(createdPending).toBeNull()
    expect(createdMarker).toBeNull()
    expect(createdMapping).toBe(sessionA)
    expect(createdPersistedValues).toEqual([sessionA])

    // 待决卡仍可操作：提交生成式表单会回灌到原创建会话的同一 run
    await refreshed.submitGenerativeForm({ defCodes: ['MERP_HTAX_SS_030'] })
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    const submitCall = api.frontendToolResult.mock.calls[0]?.[0] as
      { runId?: string; toolCallId?: string; result?: string } | undefined
    expect(submitCall).toMatchObject({ runId: 'run-refresh-8', toolCallId: 'g-refresh-8' })
    expect(String(submitCall?.result)).toContain('MERP_HTAX_SS_030')
    expect(refreshed.activeForm?.status).toBe('submitted')
  })

  it('对照：真正已有任务 B 的跨任务 AI 导航仍暂缓，终态后为 B 建独立会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }

    expect((await aiNavigateTo('8', 'host-nav-run-A-existing-8', 'run-A')).outcome).toBe('ok')
    expect(workspace.taskId).toBe('8')
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('8')).toBeUndefined()
    expect((workspace as unknown as {
      pendingAiTaskNavigation?: { toolCallId: string; targetTaskId: string } | null
    }).pendingAiTaskNavigation).toMatchObject({ toolCallId: 'host-nav-run-A-existing-8', targetTaskId: '8' })

    store.handleFrame(doneFrame('run-A', '3'))
    await vi.waitFor(() => {
      expect(store.sessionId).not.toBe(sessionA)
      expect(readPersistedMapping('8')).toBe(store.sessionId)
    })
    expect(createCalls).toBe(2)
    expect(readPersistedMapping('501')).toBe(sessionA)
  })

  it('marker 目标不匹配不误用：create_task 8 后导航已有任务 9，仍按跨任务终态建独立会话', async () => {
    const { store, workspace, sessionA } = await bindTaskA('501')
    startActiveRun(store, 'run-A')
    nav.onPush = async (target) => {
      const targetTaskId = String(target.query?.taskId ?? '')
      if (targetTaskId !== '') {
        await simulateViewLoad(targetTaskId)
      }
    }

    store.handleFrame({
      type: 'tool_result',
      toolCallId: 'call-create-8-for-other-nav',
      name: 'create_task',
      kind: 'CONFIRM',
      executed: true,
      outcome: 'ok',
      result: '任务 #8 已创建',
      target: { taskId: '8', type: 'EXPORT' },
      runId: 'run-A',
      seq: '2',
      atMs: String(Date.now())
    } as unknown as SseFrame)
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'host-nav-run-A-9',
      name: 'navigate_to',
      args: JSON.stringify({ page: 'export', taskId: '9' }),
      runId: 'run-A',
      seq: '3',
      atMs: String(Date.now()),
      timeoutSeconds: 120
    } as unknown as SseFrame)
    await vi.waitFor(() => expect(workspace.taskId).toBe('9'))
    expect(store.sessionId).toBe(sessionA)
    expect(createCalls).toBe(1)
    expect(readPersistedMapping('9')).toBeUndefined()
    expect(readPersistedMapping('8')).toBeUndefined()

    store.handleFrame(doneFrame('run-A', '4'))
    await vi.waitFor(() => {
      expect(store.sessionId).not.toBe(sessionA)
      expect(readPersistedMapping('9')).toBe(store.sessionId)
    })
    expect(createCalls).toBe(2)
    expect(readPersistedMapping('8')).toBeUndefined()
    expect((store as unknown as { pendingCreatedTask: unknown }).pendingCreatedTask).toBeNull()
  })
})

function valueIs(key: string, map: Record<string, string>, value: string): boolean {
  return map[key] === value
}
