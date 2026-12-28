/**
 * 待决卡恢复归属与去重顺序回归锁。
 *
 * 真实根因：刷新时镜像已过期（mirror.lastRunId=旧 run），`restoreSnapshotGuarded` 以旧镜像的
 * activeRunId 作为归属基线；`restoreSuspendedSnapshot` 在 isOwner 复核前把 activeRunId 改成
 * 快照真实待决 run，导致 isOwner 自失效，权威待决重建（requiresAction/pendingCall/activeForm/
 * 自动前端工具驱动/续收）全部被跳过，历史段停留在 requiresAction=false 的只读态。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import type { AiRunCurrent, AiRunCurrentEntry, ChatMessage, ToolPart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { mirrorStorageKey } from '@/utils/ai-identity'
import { useWorkspaceStore } from '@/stores/workspace'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  reattachRun: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/api/definitions', () => ({
  definitionsApi: {
    listDefinitions: vi.fn(async () => [
      { code: 'A', name: '甲', level: 'GLOBAL', description: '', sortOrder: 1, fields: [] }
    ])
  }
}))

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: true
}

const SESSION = 'sess-pending-recovery'
const STALE_RUN = 'run-stale'
const PENDING_RUN = 'run-pending'
const CONFIRM_TOOL_ID = 'tc-confirm'
const GF_TOOL_ID = 'gf-restore'
const NAV_TOOL_ID = 'nav-restore'
const CONFIRM_ARGS = JSON.stringify({ taskType: 'EXPORT', title: '待决恢复验收', defCodes: [] })
const GF_ARGS = JSON.stringify({
  form: {
    purpose: 'SELECT_DEFINITIONS',
    title: '选择配置项',
    fields: [{
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select',
      required: true,
      options: [{ value: 'A', label: '甲' }],
      defaultValue: ['A']
    }]
  }
})
const REVIEW_PREFLIGHT = {
  target: {
    review: {
      taskId: '3',
      precheckJobId: '41',
      options: [{ value: '102', label: '复核人02' }, { value: '103', label: '复核人03' }]
    }
  },
  impact: '批准后把当前任务提交给所选复核人。',
  checks: [],
  reportHash: 'hash-review'
}
const REVIEW_TOOL_ID = 'sr-restore'
const NAV_ARGS = JSON.stringify({ page: 'tasks' })

function mirrorMessage(id: string, role: 'user' | 'assistant', text: string): ChatMessage {
  return {
    id,
    role,
    content: text,
    parts: [{ kind: 'text', seg: 0, text, streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

function writeStaleMirror(lastRunId: string): void {
  sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
    v: 2,
    savedAt: 1,
    lastRunId,
    inFlight: false,
    runSeq: { [lastRunId]: '9' },
    messages: [
      mirrorMessage('old-u', 'user', '旧问题'),
      mirrorMessage('old-a', 'assistant', '旧回答')
    ]
  }))
}

function pendingEntry(toolCallId: string, kind: AiRunCurrentEntry['kind'], name: string, args: string): AiRunCurrentEntry {
  return {
    toolCallId,
    entryStatus: 'PENDING',
    kind,
    name,
    arguments: args,
    req: true
  }
}

function snapshot(entries: AiRunCurrentEntry[], overrides: Partial<AiRunCurrent> = {}): AiRunCurrent {
  const unresolvedExternal = entries
    .filter((entry) => entry.entryStatus === 'PENDING' && entry.kind !== 'BACKEND')
    .map((entry) => entry.toolCallId)
  return {
    found: true,
    runId: PENDING_RUN,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: entries,
    unresolvedExternal,
    awaitingExternal: unresolvedExternal.length > 0,
    archiveMaxSeq: '12',
    ...overrides
  }
}

function historyWithPendingTool(
  toolCallId: string,
  name: string,
  args: string,
  kind: 'CONFIRM' | 'FRONTEND',
  extraState: Record<string, unknown> = {}
): Record<string, unknown> {
  return {
    sessionId: SESSION,
    count: 2,
    total: '2',
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '待决恢复输入' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: PENDING_RUN,
        entryId: 'entry-pending',
        segments: [{ kind: 'tool', toolCallId, seq: '11' }],
        toolCalls: [{ id: toolCallId, type: 'function', name, arguments: args }],
        toolCallStates: {
          [toolCallId]: { status: 'PENDING', kind, userTextCode: 'TOOL_RESULT_UNCERTAIN', ...extraState }
        }
      }
    ]
  }
}

function historyConfirm(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return historyWithPendingTool(CONFIRM_TOOL_ID, 'create_task', CONFIRM_ARGS, 'CONFIRM', overrides)
}

function historyGf(): Record<string, unknown> {
  return historyWithPendingTool(GF_TOOL_ID, 'generative_form', GF_ARGS, 'FRONTEND')
}

function historyNavigate(): Record<string, unknown> {
  return historyWithPendingTool(NAV_TOOL_ID, 'navigate_to', NAV_ARGS, 'FRONTEND')
}

function toolPartOf(toolCallId: string): ToolPart | null {
  const store = useAiStore()
  const hit = store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
  return hit ?? null
}

async function mountPanel(options: { realForm?: boolean } = {}): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const global = options.realForm
    ? { plugins: [ElementPlus], stubs: { ...stubs, FormRenderer: false } }
    : { plugins: [ElementPlus], stubs: { ...stubs } }
  const wrapper = mount(AiPanel, { global })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'AI_AVAILABLE',
    model: 'deepseek-flash',
    baseUrl: 'http://127.0.0.1',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'test-instance',
    checkedAt: '2026-12-26T00:00:00Z'
  })
  api.history.mockResolvedValue(historyConfirm())
  api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS)]))
  api.reattachRun.mockImplementation((_runId: string, handlers: { onClose?: (info: { terminal: boolean; suspended: boolean }) => void }) => {
    handlers?.onClose?.({ terminal: false, suspended: true })
    return Promise.resolve()
  })
  api.frontendToolResult.mockResolvedValue({})
  api.chat.mockImplementation(() => new Promise(() => {}))
  api.confirm.mockResolvedValue(undefined)
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  installIdentityFixture()
  useAiStore().sessionId = SESSION
})

afterEach(() => {
  useAiStore().adoptFreshSession()
})

describe('待决卡恢复归属与执行顺序：过期镜像', () => {
  it('过期镜像 lastRunId≠待决 run：真实 loadHistory 重建 CONFIRM，requiresAction/pendingCall/hitl-gate 可操作', async () => {
    writeStaleMirror(STALE_RUN)
    const store = useAiStore()

    await store.loadHistory()

    expect(store.activeRunId).toBe(PENDING_RUN)
    expect(store.suspended).toBe(true)
    const part = toolPartOf(CONFIRM_TOOL_ID)
    expect(part).toMatchObject({
      kind2: 'CONFIRM',
      status: 'pending',
      requiresAction: true
    })
    const host = store.messages.find((message) => message.parts.some(
      (candidate) => candidate.kind === 'tool' && candidate.toolCallId === CONFIRM_TOOL_ID
    ))
    expect(host?.pendingCall).toMatchObject({
      toolCallId: CONFIRM_TOOL_ID,
      name: 'create_task',
      kind: 'CONFIRM',
      status: 'pending'
    })
    expect(host?.toolRuns).toHaveLength(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls[0]?.[0]).toBe(PENDING_RUN)
    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ awaitingInput: true })

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    const buttons = wrapper.findAll('[data-testid="gate-actions"] button')
    expect(buttons).toHaveLength(2)
    expect(buttons.map((button) => button.text().trim())).toEqual(['拒绝', '批准'])
    expect(buttons.every((button) => button.attributes('disabled') === undefined)).toBe(true)
    wrapper.unmount()
  }, 20000)

  it('过期镜像 GF：重建 activeForm 与可见可填表单', async () => {
    writeStaleMirror(STALE_RUN)
    api.history.mockResolvedValue(historyGf())
    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(GF_TOOL_ID, 'FRONTEND', 'generative_form', GF_ARGS)]))
    const store = useAiStore()

    await store.loadHistory()

    expect(store.activeRunId).toBe(PENDING_RUN)
    expect(store.suspended).toBe(true)
    expect(store.activeForm).toMatchObject({
      toolCallId: GF_TOOL_ID,
      runId: PENDING_RUN,
      status: 'filling'
    })
    const part = toolPartOf(GF_TOOL_ID)
    expect(part).toMatchObject({
      kind2: 'FRONTEND',
      name: 'generative_form',
      status: 'pending',
      requiresAction: true
    })
    expect(api.reattachRun).toHaveBeenCalledTimes(1)

    const wrapper = await mountPanel({ realForm: true })
    expect(wrapper.find('[data-testid="gf-fields"]').exists()).toBe(true)
    const submit = wrapper.find('[data-testid="gf-submit"]')
    expect(submit.exists()).toBe(true)
    expect(submit.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(true)
    wrapper.unmount()
  }, 20000)

  it('过期镜像 GF 二次 loadHistory：同快照去重，表单与可操作段保持、续收不重复', async () => {
    writeStaleMirror(STALE_RUN)
    api.history.mockResolvedValue(historyGf())
    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(GF_TOOL_ID, 'FRONTEND', 'generative_form', GF_ARGS)]))
    const store = useAiStore()

    await store.loadHistory()
    await flushPromises()
    expect(store.activeForm).toMatchObject({ toolCallId: GF_TOOL_ID, runId: PENDING_RUN, status: 'filling' })
    expect(toolPartOf(GF_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    const reattachAfterFirst = api.reattachRun.mock.calls.length
    expect(reattachAfterFirst).toBe(1)
    store.writeMirrorNow()

    await store.loadHistory()
    await flushPromises()

    expect(store.activeRunId).toBe(PENDING_RUN)
    expect(store.suspended).toBe(true)
    expect(store.activeForm).toMatchObject({ toolCallId: GF_TOOL_ID, runId: PENDING_RUN, status: 'filling' })
    expect(toolPartOf(GF_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    expect(api.reattachRun.mock.calls.length).toBe(reattachAfterFirst)
  }, 20000)

  it('过期镜像 navigate 同快照二次 loadHistory：不重复自动驱动与回灌', async () => {
    useWorkspaceStore().enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    writeStaleMirror(STALE_RUN)
    api.history.mockResolvedValue(historyNavigate())
    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(NAV_TOOL_ID, 'FRONTEND', 'navigate_to', NAV_ARGS)]))
    const store = useAiStore()

    await store.loadHistory()
    await flushPromises()
    await flushPromises()
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    const reattachAfterFirst = api.reattachRun.mock.calls.length
    store.writeMirrorNow()

    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls.length).toBe(reattachAfterFirst)
    expect(store.activeRunId).toBe(PENDING_RUN)
  }, 20000)

  it('过期镜像 navigate：自动驱动与回灌恰好一次；权威已转 FRONTEND_RESULT 后再次 loadHistory 不重复驱动', async () => {
    useWorkspaceStore().enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    writeStaleMirror(STALE_RUN)
    api.history.mockResolvedValue(historyNavigate())
    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(NAV_TOOL_ID, 'FRONTEND', 'navigate_to', NAV_ARGS)]))
    const store = useAiStore()

    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({ toolCallId: NAV_TOOL_ID })
    expect(store.activeRunId).toBe(PENDING_RUN)

    store.writeMirrorNow()
    api.runsCurrent.mockResolvedValue(snapshot([], {
      snapshotStatus: 'DONE',
      awaitingExternal: false,
      unresolvedExternal: [],
      pendingEntries: [{ ...pendingEntry(NAV_TOOL_ID, 'FRONTEND', 'navigate_to', NAV_ARGS), entryStatus: 'FRONTEND_RESULT' }]
    }))
    api.history.mockResolvedValue(historyConfirm())
    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  }, 20000)

  it('真实二次 loadHistory 不抹掉已重建的按钮：段仍 requiresAction=true、pendingCall/hitl-gate 保持、续收不重复', async () => {
    writeStaleMirror(STALE_RUN)
    const store = useAiStore()

    await store.loadHistory()
    await flushPromises()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    const reattachAfterFirst = api.reattachRun.mock.calls.length
    expect(reattachAfterFirst).toBe(1)
    store.writeMirrorNow()

    await store.loadHistory()
    await flushPromises()

    const part = toolPartOf(CONFIRM_TOOL_ID)
    expect(part).toMatchObject({ requiresAction: true, status: 'pending' })
    const host = store.messages.find((message) => message.parts.some(
      (candidate) => candidate.kind === 'tool' && candidate.toolCallId === CONFIRM_TOOL_ID
    ))
    expect(host?.pendingCall).toMatchObject({ toolCallId: CONFIRM_TOOL_ID, status: 'pending' })
    expect(store.suspended).toBe(true)
    expect(api.reattachRun.mock.calls.length).toBe(reattachAfterFirst)

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="gate-actions"] button')).toHaveLength(2)
    wrapper.unmount()
  }, 20000)

  it('同快照已完成恢复：再次恢复在历史覆盖前整段跳过（不调用 commitHistory、不抹掉按钮/队列）', async () => {
    writeStaleMirror(STALE_RUN)
    const entries = [
      pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS),
      pendingEntry('tc-confirm-next', 'CONFIRM', 'create_task', CONFIRM_ARGS)
    ]
    api.runsCurrent.mockResolvedValue(snapshot(entries))
    const store = useAiStore()
    await store.loadHistory()
    await flushPromises()
    await flushPromises()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['tc-confirm-next'])
    let commits = 0
    const destructiveCommit = (): void => {
      commits += 1
      for (const message of store.messages) {
        message.parts = message.parts.map((part) => (part.kind === 'tool' && part.toolCallId === CONFIRM_TOOL_ID
          ? { ...part, requiresAction: false, status: 'pending' }
          : part))
      }
    }
    await store.restoreSnapshotGuarded({
      current: snapshot(entries),
      error: null
    }, destructiveCommit)
    await flushPromises()

    expect(commits).toBe(0)
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['tc-confirm-next'])
    expect(store.suspended).toBe(true)
  }, 20000)

  it('同 run 镜像与无镜像时仍正常重建（正常路径不回归）', async () => {
    writeStaleMirror(PENDING_RUN)
    const store = useAiStore()
    await store.loadHistory()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    expect(store.activeRunId).toBe(PENDING_RUN)
    expect(store.suspended).toBe(true)

    // 无镜像：新 store 现场
    const store2 = useAiStore()
    store2.adoptFreshSession()
    sessionStorage.clear()
    installIdentityFixture()
    store2.sessionId = SESSION
    api.history.mockResolvedValue(historyConfirm())
    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS)]))
    await store2.loadHistory()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    expect(store2.activeRunId).toBe(PENDING_RUN)
    expect(store2.suspended).toBe(true)
  }, 20000)

  it('显式驱动重置清空同快照去重：允许重新续收', async () => {
    writeStaleMirror(STALE_RUN)
    const store = useAiStore()
    await store.loadHistory()
    await flushPromises()
    const reattachAfterFirst = api.reattachRun.mock.calls.length
    expect(reattachAfterFirst).toBe(1)
    store.restartRunStreamDrive(PENDING_RUN)

    await store.restoreSnapshotGuarded()
    await flushPromises()

    expect(api.reattachRun.mock.calls.length).toBeGreaterThan(reattachAfterFirst)
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
  }, 20000)

  it('真实活动宿主 run 与快照 run 不匹配：显式拒绝，不写快照/不重建/不驱动/不续收', async () => {
    const store = useAiStore()
    const sendPromise = store.send('新轮消息')
    await vi.waitFor(() => expect(api.chat).toHaveBeenCalled())
    const host = [...store.messages].reverse().find((message) => message.role === 'assistant' && !message.done)
    expect(host).toBeTruthy()
    store.handleFrame({
      type: 'start',
      runId: 'run-live',
      sessionId: SESSION,
      seq: '1',
      atMs: Date.now()
    } as never, host!.id)
    expect(host!.runId).toBe('run-live')
    expect(store.activeRunId).toBe('run-live')
    const livePartsBefore = JSON.stringify(host!.parts)
    const liveFormBefore = store.activeForm

    api.history.mockResolvedValue(historyGf())
    api.runsCurrent.mockResolvedValue(snapshot([
      pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS),
      pendingEntry(GF_TOOL_ID, 'FRONTEND', 'generative_form', GF_ARGS)
    ], { runId: 'run-old' }))

    await store.restoreSnapshotGuarded()
    await flushPromises()

    expect(store.activeRunId).toBe('run-live')
    expect(store.suspended).toBe(false)
    expect(store.activeForm).toBe(liveFormBefore)
    expect(JSON.stringify(host!.parts)).toBe(livePartsBefore)
    const allParts = store.messages.flatMap((message) => message.parts)
    expect(allParts.some((part) => part.kind === 'tool' && part.toolCallId === CONFIRM_TOOL_ID)).toBe(false)
    expect(allParts.some((part) => part.kind === 'tool' && part.toolCallId === GF_TOOL_ID)).toBe(false)
    expect(api.reattachRun).not.toHaveBeenCalled()
    void sendPromise
  }, 20000)

  it('历史 PENDING 在权威快照不支持恢复时保持只读：不机械复活', async () => {
    writeStaleMirror(STALE_RUN)
    api.history.mockResolvedValue(historyConfirm())
    api.runsCurrent.mockResolvedValue(snapshot([], { awaitingExternal: false, unresolvedExternal: [] }))
    const store = useAiStore()

    await store.loadHistory()

    const part = toolPartOf(CONFIRM_TOOL_ID)
    expect(part).toMatchObject({ status: 'pending', requiresAction: false })
    expect(store.suspended).toBe(false)
    const host = store.messages.find((message) => message.parts.some(
      (candidate) => candidate.kind === 'tool' && candidate.toolCallId === CONFIRM_TOOL_ID
    ))
    expect(host?.pendingCall ?? null).toBeNull()
  }, 20000)

  it('过期镜像 req=false 与 BACKEND 待决条目不建卡、不自动驱动回灌，再次刷新仍不重复', async () => {
    writeStaleMirror(STALE_RUN)
    const navFalse: AiRunCurrentEntry = { ...pendingEntry(NAV_TOOL_ID, 'FRONTEND', 'navigate_to', NAV_ARGS), req: false }
    const backendPending: AiRunCurrentEntry = { ...pendingEntry('backend-precheck', 'BACKEND', 'start_precheck', '{}'), req: false }
    api.history.mockResolvedValue(historyNavigate())
    api.runsCurrent.mockResolvedValue(snapshot([backendPending, navFalse]))
    const store = useAiStore()

    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    expect(store.activeForm).toBeNull()
    expect(store.suspended).toBe(false)
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)
    expect(store.messages.flatMap((message) => message.parts).some(
      (part) => part.kind === 'tool' && part.requiresAction)).toBe(false)
    expect(toolPartOf(NAV_TOOL_ID)).toMatchObject({ status: 'pending', requiresAction: false })
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    const reattachAfterFirst = api.reattachRun.mock.calls.length
    store.writeMirrorNow()

    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(store.activeForm).toBeNull()
    expect(store.suspended).toBe(false)
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)
    expect(store.messages.flatMap((message) => message.parts).some(
      (part) => part.kind === 'tool' && part.requiresAction)).toBe(false)
    expect(api.reattachRun.mock.calls.length).toBe(reattachAfterFirst)
  }, 20000)

  it('从过期镜像重建的卡：拒绝后终态保持、再次 loadHistory 不复活且 confirm 仅一次', async () => {
    writeStaleMirror(STALE_RUN)
    const store = useAiStore()
    await store.loadHistory()
    await flushPromises()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })

    await store.confirm(false, undefined, CONFIRM_TOOL_ID)
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({ approved: false, toolCallId: CONFIRM_TOOL_ID, runId: PENDING_RUN })
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({
      status: 'rejected',
      decision: 'rejected',
      requiresAction: false
    })
    expect(store.suspended).toBe(false)

    store.writeMirrorNow()
    const reattachAfterDecision = api.reattachRun.mock.calls.length
    api.runsCurrent.mockResolvedValue(snapshot([], {
      snapshotStatus: 'DONE',
      awaitingExternal: false,
      unresolvedExternal: [],
      pendingEntries: [{ ...pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS), entryStatus: 'REJECTED' }]
    }))
    api.history.mockResolvedValue({
      ...historyConfirm(),
      messages: [{
        type: 'USER', text: '待决恢复输入'
      }, {
        type: 'ASSISTANT',
        text: '',
        runId: PENDING_RUN,
        entryId: 'entry-pending',
        segments: [{ kind: 'tool', toolCallId: CONFIRM_TOOL_ID, seq: '11' }],
        toolCalls: [{ id: CONFIRM_TOOL_ID, type: 'function', name: 'create_task', arguments: CONFIRM_ARGS }],
        toolCallStates: {
          [CONFIRM_TOOL_ID]: { status: 'REJECTED', decision: 'rejected', kind: 'CONFIRM', outcome: 'rejected' }
        }
      }]
    })
    await store.loadHistory()
    await flushPromises()

    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ status: 'rejected', requiresAction: false })
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls.length).toBe(reattachAfterDecision)
  }, 20000)

  it('从过期镜像重建的卡：批准后逐项收敛且 confirm 仅一次、不再显示可点卡', async () => {
    writeStaleMirror(STALE_RUN)
    const store = useAiStore()
    await store.loadHistory()
    await flushPromises()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })

    await store.confirm(true, undefined, CONFIRM_TOOL_ID)
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({ approved: true, toolCallId: CONFIRM_TOOL_ID, runId: PENDING_RUN })
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({
      status: 'running',
      decision: 'approved',
      requiresAction: false
    })
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)

    store.writeMirrorNow()
    api.runsCurrent.mockResolvedValue(snapshot([], {
      snapshotStatus: 'DONE',
      awaitingExternal: false,
      unresolvedExternal: [],
      pendingEntries: [{ ...pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS), entryStatus: 'EXECUTED' }]
    }))
    api.history.mockResolvedValue({
      ...historyConfirm(),
      messages: [{
        type: 'USER', text: '待决恢复输入'
      }, {
        type: 'ASSISTANT',
        text: '',
        runId: PENDING_RUN,
        entryId: 'entry-pending',
        segments: [{ kind: 'tool', toolCallId: CONFIRM_TOOL_ID, seq: '11' }],
        toolCalls: [{ id: CONFIRM_TOOL_ID, type: 'function', name: 'create_task', arguments: CONFIRM_ARGS }],
        toolCallStates: {
          [CONFIRM_TOOL_ID]: { status: 'EXECUTED', decision: 'approved', kind: 'CONFIRM', outcome: 'ok' }
        }
      }, {
        type: 'ASSISTANT',
        text: '已创建导出配置任务。',
        runId: PENDING_RUN,
        entryId: 'entry-pending-final',
        segments: [{ kind: 'text', text: '已创建导出配置任务。', seq: '12' }]
      }]
    })
    await store.loadHistory()
    await flushPromises()

    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ status: 'succeeded', requiresAction: false })
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)
    expect(api.confirm).toHaveBeenCalledTimes(1)
  }, 20000)

  it('从过期镜像重建的卡：停止取消后终态保持、不复活且 cancel 仅一次', async () => {
    writeStaleMirror(STALE_RUN)
    const store = useAiStore()
    await store.loadHistory()
    await flushPromises()
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })

    await store.stop()
    await flushPromises()

    expect(api.cancel).toHaveBeenCalledTimes(1)
    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({
      status: 'cancelled',
      decision: 'cancel',
      requiresAction: false
    })
    expect(store.suspended).toBe(false)
    expect(store.stopped).toBe(true)

    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(CONFIRM_TOOL_ID, 'CONFIRM', 'create_task', CONFIRM_ARGS)], {
      awaitingExternal: true
    }))
    await store.loadHistory()
    await flushPromises()

    expect(toolPartOf(CONFIRM_TOOL_ID)).toMatchObject({ status: 'cancelled', requiresAction: false })
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.cancel).toHaveBeenCalledTimes(1)
  }, 20000)

  it('过期镜像 start_review：恢复同一张专用确认卡并保留 target.review/options，不重调模型/分配', async () => {
    writeStaleMirror(STALE_RUN)
    api.history.mockResolvedValue(historyWithPendingTool(
      REVIEW_TOOL_ID, 'start_review', '{}', 'CONFIRM', { preflight: REVIEW_PREFLIGHT }
    ))
    api.runsCurrent.mockResolvedValue(snapshot([{
      ...pendingEntry(REVIEW_TOOL_ID, 'CONFIRM', 'start_review', '{}'),
      preflight: REVIEW_PREFLIGHT
    }]))
    const store = useAiStore()

    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    const part = toolPartOf(REVIEW_TOOL_ID)
    expect(part).toMatchObject({
      name: 'start_review', kind2: 'CONFIRM', status: 'pending', requiresAction: true
    })
    expect(part?.preflight?.target.review).toMatchObject({
      taskId: '3', precheckJobId: '41',
      options: [{ value: '102', label: '复核人02' }, { value: '103', label: '复核人03' }]
    })
    expect(part?.submittedValues).toBeUndefined()
    expect(store.activeForm).toBeNull()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.chat).not.toHaveBeenCalled()

    const reattachAfterFirst = api.reattachRun.mock.calls.length
    expect(reattachAfterFirst).toBe(1)
    store.writeMirrorNow()
    await store.loadHistory()
    await flushPromises()
    await flushPromises()

    expect(toolPartOf(REVIEW_TOOL_ID)).toMatchObject({ requiresAction: true, status: 'pending' })
    const occurrences = store.messages
      .flatMap((message) => message.parts)
      .filter((candidate) => candidate.kind === 'tool' && candidate.toolCallId === REVIEW_TOOL_ID)
    expect(occurrences).toHaveLength(1)
    expect(api.reattachRun.mock.calls.length).toBe(reattachAfterFirst)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.chat).not.toHaveBeenCalled()

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="card-title-sr-restore"]').text()).toBe('提交复核')
    expect(wrapper.find('input[type="radio"]').exists()).toBe(false)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect(select.attributes('required')).toBeDefined()
    expect((select.element as HTMLSelectElement).value).toBe('')
    expect(wrapper.find('[data-testid="start-review-option-102"]').exists()).toBe(true)
    expect((wrapper.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    wrapper.unmount()
  }, 20000)
})
