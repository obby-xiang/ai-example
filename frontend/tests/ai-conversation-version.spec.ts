/**
 * 对话主版本停止写入（前端 Task 5）：
 * - 独立 versionStopped 与集中 isSessionReadOnly，不持久化、不冒充过期/销毁；
 * - status-first：组件挂载、enterIdentity 持久指针、非组件 loadHistory 先等待版本检查；
 * - 直接 409 版本码收敛，所有写动作/自动恢复/迟到帧短路；
 * - 历史镜像与新建按钮保留，独立文案，不自动新建/清 storage/purge/重发。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import type { ChatMessage, ToolPart } from '@/types/ai'
import { applyLocale } from '@/locales'
import { useAiStore } from '@/stores/ai'
import {
  mirrorStorageKey,
  sessionIdStorageKey,
  type AiIdentity
} from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  tenantUsers: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  createSession: vi.fn(),
  cancel: vi.fn(),
  cancelClientRequest: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  sessionStatus: vi.fn(),
  resumeRun: vi.fn(),
  reattachRun: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const confirmMock = vi.hoisted(() => vi.fn())

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { confirm: confirmMock } }
})

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: true,
  SpreadGrid: true,
  DefSelector: true,
  TaxUnitMultiSelect: true,
  UploadHandoffCard: true
}

const OLD_SESSION = '7001'
const NEW_SESSION = '7002'
const VERSION_NOTICE_ZH = '此对话版本已停止，请新建对话。'
const OTHER_NOTICE_ZH = '本次对话已过期，旧内容仅本机可见；发送已暂停。可新建对话，输入草稿会保留。'
const PURGED_NOTICE_ZH = '本次对话已失效，旧内容仅本机可见；发送已暂停。可新建对话，输入草稿会保留。'
const BUSINESS_KEY = 'import-wizard-draft'

function versionError(status = 409): ApiError {
  return new ApiError('对话版本已停止，请新建对话。', status,
    ErrorCode.AI_CONVERSATION_VERSION_UNSUPPORTED, {
      code: ErrorCode.AI_CONVERSATION_VERSION_UNSUPPORTED,
      message: '对话版本已停止，请新建对话。'
    })
}

function deferred<T>(): {
  promise: Promise<T>
  resolve: (value: T) => void
  reject: (reason?: unknown) => void
} {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function historyMessage(): ChatMessage {
  return {
    id: 'a-history',
    role: 'assistant',
    content: '旧历史正文',
    parts: [{ kind: 'text', seg: 0, text: '旧历史正文', streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  } as ChatMessage
}

function hitlMessage(toolCallId = 'hitl-1'): ChatMessage {
  return {
    id: 'a-hitl',
    role: 'assistant',
    content: '',
    parts: [{
      kind: 'tool',
      seg: 0,
      toolCallId,
      name: 'create_task',
      kind2: 'CONFIRM',
      status: 'pending',
      requiresAction: true,
      args: '{"taskName":"版本停止"}'
    } as ToolPart],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  } as ChatMessage
}

let identityFixture: ReturnType<typeof installIdentityFixture>

function setupApiDefaults(): void {
  api.health.mockResolvedValue({
    available: true, code: 'OK', model: 'm', baseUrl: 'b', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  })
  api.tenantUsers.mockResolvedValue([{ tenantId: 7, users: [{ userId: 71, displayName: 'u' }] }])
  api.history.mockResolvedValue({ sessionId: OLD_SESSION, count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
  })
  api.getContext.mockResolvedValue({
    source: 'none', usedTokens: 0, limitTokens: 0, percent: 0, estimated: false
  })
  api.chat.mockResolvedValue(undefined)
  api.createSession.mockResolvedValue(NEW_SESSION)
  api.cancel.mockResolvedValue({})
  api.cancelClientRequest.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.frontendToolResult.mockResolvedValue({ accepted: true })
  api.confirm.mockResolvedValue({ accepted: true })
  api.sessionStatus.mockResolvedValue('ALIVE')
  api.resumeRun.mockResolvedValue({ resumed: true })
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  confirmMock.mockReset()
  setupApiDefaults()
  identityFixture = installIdentityFixture({ sessionId: OLD_SESSION })
})

afterEach(() => {
  applyLocale('zh-CN')
})

describe('主版本停止 · 状态识别与只读判定', () => {
  it('409 + AI_CONVERSATION_VERSION_UNSUPPORTED 进入独立 versionStopped 与集中只读', async () => {
    api.sessionStatus.mockRejectedValue(versionError())
    const store = useAiStore()

    await expect(store.checkSessionStatus()).resolves.toBe('UNSUPPORTED')

    expect(store.versionStopped).toBe(true)
    expect(store.isSessionReadOnly).toBe(true)
    expect(store.isBusinessWriteBlocked).toBe(true)
    expect(store.canSend).toBe(false)
    expect(store.sessionExpiryState).toBe('unknown')
    expect(store.sessionId).toBe(OLD_SESSION)
    expect(store.noticeCode).toBe('ai.notice.conversationVersionStopped')
    expect(store.notice).toBe(VERSION_NOTICE_ZH)
    expect(store.notice).not.toBe(OTHER_NOTICE_ZH)
    expect(store.notice).not.toBe(PURGED_NOTICE_ZH)
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(sessionStorage.getItem(identityFixture.sessionIdKey)).toBe(OLD_SESSION)
  })

  it('其他 409、503、网络错误与错误组合不冒充版本停止', async () => {
    const store = useAiStore()
    const cases: unknown[] = [
      new ApiError('busy', 409, ErrorCode.SESSION_BUSY, { code: ErrorCode.SESSION_BUSY }),
      new ApiError('invalid', 503, ErrorCode.AI_CONVERSATION_VERSION_INVALID, {
        code: ErrorCode.AI_CONVERSATION_VERSION_INVALID
      }),
      new ApiError('wrong status', 503, ErrorCode.AI_CONVERSATION_VERSION_UNSUPPORTED, {
        code: ErrorCode.AI_CONVERSATION_VERSION_UNSUPPORTED
      }),
      new Error('network')
    ]
    for (const error of cases) {
      api.sessionStatus.mockRejectedValueOnce(error)
      await expect(store.checkSessionStatus()).resolves.toBe('UNKNOWN')
      expect(store.versionStopped).toBe(false)
      expect(store.isSessionReadOnly).toBe(false)
      expect(store.canSend).toBe(true)
      expect(store.noticeCode).toBeNull()
    }
  })
})

describe('主版本停止 · status-first 准入', () => {
  it('非组件 loadHistory：先等待版本检查；版本停止时 history/context/runsCurrent/resume 全未发出', async () => {
    const gate = deferred<'ALIVE'>()
    api.sessionStatus.mockImplementation(() => gate.promise)
    const store = useAiStore()

    const loading = store.loadHistory()
    await flushPromises()

    expect(api.sessionStatus).toHaveBeenCalledWith(OLD_SESSION)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.resumeRun).not.toHaveBeenCalled()

    gate.reject(versionError())
    await loading
    await flushPromises()

    expect(store.versionStopped).toBe(true)
    expect(store.isSessionReadOnly).toBe(true)
    expect(store.notice).toBe(VERSION_NOTICE_ZH)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.resumeRun).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('非组件 loadHistory：版本检查 ALIVE 后才启动 history/context/runsCurrent', async () => {
    const gate = deferred<'ALIVE'>()
    api.sessionStatus.mockImplementation(() => gate.promise)
    const store = useAiStore()

    const loading = store.loadHistory()
    await flushPromises()
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()

    gate.resolve('ALIVE')
    await loading
    await flushPromises()

    expect(store.versionStopped).toBe(false)
    expect(api.history).toHaveBeenCalled()
    expect(api.getContext).toHaveBeenCalled()
    expect(api.runsCurrent).toHaveBeenCalled()
  })

  it('enterIdentity 持久指针恢复：先等待版本检查，版本停止时零 history/context/runsCurrent/resume', async () => {
    const other: AiIdentity = { tenantId: 7, userId: 72 }
    sessionStorage.setItem(sessionIdStorageKey(other), '7003')
    const gate = deferred<'ALIVE'>()
    api.sessionStatus.mockImplementation(() => gate.promise)
    const store = useAiStore()

    const entering = store.enterIdentity(other)
    await flushPromises()

    expect(api.sessionStatus).toHaveBeenCalledWith('7003')
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.resumeRun).not.toHaveBeenCalled()

    gate.reject(versionError())
    await entering
    await flushPromises()

    expect(store.versionStopped).toBe(true)
    expect(store.sessionId).toBe('7003')
    expect(store.isSessionReadOnly).toBe(true)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.resumeRun).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('组件挂载：先等待版本检查，版本停止后无 history/context/runsCurrent，并展示独立文案与新建按钮', async () => {
    const gate = deferred<'ALIVE'>()
    api.sessionStatus.mockImplementation(() => gate.promise)
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await flushPromises()

    expect(api.sessionStatus).toHaveBeenCalledWith(OLD_SESSION)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()

    gate.reject(versionError())
    await flushPromises()

    const store = useAiStore()
    expect(store.versionStopped).toBe(true)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.resumeRun).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="conversation-version-stopped"]').text()).toContain(VERSION_NOTICE_ZH)
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="notice-bar"]').text()).toContain(VERSION_NOTICE_ZH)
    expect(wrapper.find('[data-testid="new-chat"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="send-btn"]').attributes('disabled')).toBeDefined()

    store.composerDraft = '不应发出的草稿'
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()
    expect(api.chat).not.toHaveBeenCalled()

    const historyCalls = api.history.mock.calls.length
    const contextCalls = api.getContext.mock.calls.length
    const currentCalls = api.runsCurrent.mock.calls.length
    const statusCalls = api.sessionStatus.mock.calls.length
    window.dispatchEvent(new Event('pageshow'))
    await flushPromises()
    expect(api.history.mock.calls.length).toBe(historyCalls)
    expect(api.getContext.mock.calls.length).toBe(contextCalls)
    expect(api.runsCurrent.mock.calls.length).toBe(currentCalls)
    expect(api.sessionStatus.mock.calls.length).toBe(statusCalls)
    expect(wrapper.find('[data-testid="notice-bar"]').text()).toContain(VERSION_NOTICE_ZH)
    wrapper.unmount()
  })

  it('连续刷新：重新挂载仍先等待版本检查并保持只读、零历史读取', async () => {
    api.sessionStatus.mockRejectedValue(versionError())
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const first = mount(AiPanel, { global: { stubs } })
    await flushPromises()
    expect(useAiStore().versionStopped).toBe(true)
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    first.unmount()

    setActivePinia(createPinia())
    const callsBefore = {
      history: api.history.mock.calls.length,
      context: api.getContext.mock.calls.length,
      current: api.runsCurrent.mock.calls.length
    }
    const second = mount(AiPanel, { global: { stubs } })
    await flushPromises()
    expect(useAiStore().versionStopped).toBe(true)
    expect(api.history.mock.calls.length).toBe(callsBefore.history)
    expect(api.getContext.mock.calls.length).toBe(callsBefore.context)
    expect(api.runsCurrent.mock.calls.length).toBe(callsBefore.current)
    expect(second.find('[data-testid="conversation-version-stopped"]').text()).toContain(VERSION_NOTICE_ZH)
    second.unmount()
  })
})

describe('主版本停止 · 直接 409 收敛', () => {
  it('chat 直接收到版本 409 ⇒ versionStopped、独立文案、不自动新建/重发', async () => {
    api.chat.mockRejectedValueOnce(versionError())
    const store = useAiStore()
    store.historyLoaded = true
    store.messages = [historyMessage()]

    const result = await store.send('这次不应该成功')

    expect(result.outcome).toBe('error')
    expect(store.versionStopped).toBe(true)
    expect(store.isSessionReadOnly).toBe(true)
    expect(store.canSend).toBe(false)
    expect(store.noticeCode).toBe('ai.notice.conversationVersionStopped')
    expect(store.notice).toBe(VERSION_NOTICE_ZH)
    expect(store.sessionId).toBe(OLD_SESSION)
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(store.messages.some((message) => message.content.includes('旧历史正文'))).toBe(true)
  })

  it('confirm 直接收到版本 409 ⇒ 收敛 versionStopped 且不再重试', async () => {
    api.confirm.mockRejectedValueOnce(versionError())
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-hitl'
    store.messages = [hitlMessage('hitl-1')]

    await store.confirm(true, undefined, 'hitl-1')

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(store.versionStopped).toBe(true)
    expect(store.noticeCode).toBe('ai.notice.conversationVersionStopped')
    expect(store.notice).toBe(VERSION_NOTICE_ZH)
    expect(store.sessionId).toBe(OLD_SESSION)
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('frontend-tool-result 直接收到版本 409 ⇒ 收敛 versionStopped 且不重连', async () => {
    api.frontendToolResult.mockRejectedValueOnce(versionError())
    const store = useAiStore()
    store.historyLoaded = true
    store.activeRunId = 'run-ft'
    store.messages = [hitlMessage('ft-1')]

    const outcome = await store.submitFrontendToolResult('ft-1', '{"ok":true}')

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(store.versionStopped).toBe(true)
    expect(store.noticeCode).toBe('ai.notice.conversationVersionStopped')
    expect(store.notice).toBe(VERSION_NOTICE_ZH)
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(outcome.versionStopped).toBe(true)
  })
})

describe('主版本停止 · 全部写动作/自动恢复/迟到帧短路', () => {
  it('版本停止后所有动作零请求，历史镜像与存储保留，迟到帧不驱动旧会话', async () => {
    sessionStorage.setItem(BUSINESS_KEY, 'keep-business')
    identityFixture.writeMirror(OLD_SESSION, [])
    api.sessionStatus.mockRejectedValue(versionError())
    const store = useAiStore()
    store.historyLoaded = true
    store.composerDraft = '保留的草稿'
    store.messages = [historyMessage(), hitlMessage('hitl-1')]
    store.activeRunId = 'run-x'
    store.loading = true
    store.suspended = true
    store.activeForm = {
      toolCallId: 'gf-1',
      runId: 'run-x',
      form: { fields: [{ key: 'note', label: '备注', type: 'text', required: false }] },
      status: 'filling',
      error: null,
      values: { note: '草稿值' },
      fieldErrors: []
    } as never
    store.queuedForms = [{
      toolCallId: 'gf-2',
      runId: 'run-x',
      form: { fields: [] }
    }] as never
    await store.checkSessionStatus()
    for (const fn of Object.values(api)) {
      fn.mockClear()
    }
    const messageCount = store.messages.length

    const sendResult = await store.send('不会发出')
    await store.confirm(true, undefined, 'hitl-1')
    const ftResult = await store.submitFrontendToolResult('hitl-1', '{}')
    await store.submitGenerativeForm({ note: '改' })
    await store.cancelGenerativeForm()
    await store.cancelQueuedForm('gf-2')
    await store.cancelUploadHandoff('up-1')
    await store.chooseUploadFile()
    await store.stop()
    await store.reattachBusyRun()
    await store.retryLoadHistory()
    await store.retryRestoreSnapshot()
    await store.reattachActive('run-x')
    await store.resumeSnapshotStream('run-x', '0')
    await store.reconnectSuspendedRun('run-x', 'hitl-1', true, 0)
    await store.loadHistory()
    await store.loadEarlierHistory()
    await flushPromises()

    expect(sendResult.outcome).toBe('not-sent')
    expect(ftResult.ok).toBe(false)
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()
    expect(api.cancelClientRequest).not.toHaveBeenCalled()
    expect(api.history).not.toHaveBeenCalled()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(api.runsCurrent).not.toHaveBeenCalled()
    expect(api.resumeRun).not.toHaveBeenCalled()
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(store.sessionId).toBe(OLD_SESSION)
    expect(store.composerDraft).toBe('保留的草稿')
    expect(store.messages.some((message) => message.content.includes('旧历史正文'))).toBe(true)
    expect(sessionStorage.getItem(identityFixture.mirrorKey(OLD_SESSION))).not.toBeNull()
    expect(sessionStorage.getItem(BUSINESS_KEY)).toBe('keep-business')
    expect(sessionStorage.getItem(identityFixture.sessionIdKey)).toBe(OLD_SESSION)
    expect(store.noticeCode).toBe('ai.notice.conversationVersionStopped')
    expect(store.notice).toBe(VERSION_NOTICE_ZH)

    const before = JSON.stringify(store.messages.map((message) => message.content))
    store.handleFrame({
      type: 'delta',
      runId: 'run-x',
      seq: '999',
      text: '迟到内容'
    } as never)
    expect(store.messages).toHaveLength(messageCount)
    expect(JSON.stringify(store.messages.map((message) => message.content))).toBe(before)
    expect(store.loading).toBe(false)
    expect(store.suspended).toBe(false)
    expect(store.activeRunId).toBeNull()
  })
})

describe('主版本停止 · 手动新建', () => {
  it('只有用户显式 resetSession 才走既有建会话流程：新 id、不自动重发、草稿保留', async () => {
    sessionStorage.setItem(BUSINESS_KEY, 'keep-business')
    sessionStorage.setItem(mirrorStorageKey(OLD_SESSION), JSON.stringify({
      v: 2, savedAt: 1, messages: []
    }))
    api.sessionStatus.mockRejectedValue(versionError())
    const store = useAiStore()
    await store.checkSessionStatus()
    store.historyLoaded = true
    store.messages = [historyMessage()]
    store.composerDraft = '旧输入草稿'
    expect(store.versionStopped).toBe(true)
    expect(sessionStorage.getItem(identityFixture.mirrorKey(OLD_SESSION))).not.toBeNull()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()

    await store.resetSession()
    await flushPromises()

    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(api.deleteHistory).toHaveBeenCalledTimes(1)
    expect(api.deleteHistory.mock.calls[0]![0]).toBe(OLD_SESSION)
    expect(api.chat).not.toHaveBeenCalled()
    expect(store.sessionId).toBe(NEW_SESSION)
    expect(store.versionStopped).toBe(false)
    expect(store.isSessionReadOnly).toBe(false)
    expect(store.canSend).toBe(true)
    expect(store.messages).toHaveLength(0)
    expect(store.composerDraft).toBe('旧输入草稿')
    expect(store.noticeCode).toBeNull()
    expect(sessionStorage.getItem(identityFixture.sessionIdKey)).toBe(NEW_SESSION)
    expect(sessionStorage.getItem(BUSINESS_KEY)).toBe('keep-business')
  })

  it('英文界面使用独立英文文案，不复用过期/销毁文案', async () => {
    applyLocale('en-US')
    api.sessionStatus.mockRejectedValue(versionError())
    const store = useAiStore()

    await store.checkSessionStatus()

    expect(store.noticeCode).toBe('ai.notice.conversationVersionStopped')
    expect(store.notice).not.toMatch(/[\u4e00-\u9fff]/)
    expect(store.notice).not.toContain('expired')
    expect(store.notice).not.toContain('no longer available')
    expect(store.notice).toContain('new conversation')
  })
})
