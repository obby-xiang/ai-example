/**
 * 会话过期/清除运行态收敛回归：
 * - 被动过期（pageshow/checkSessionStatus）与多卡 410 都必须收敛 loading/suspended/activeRunId/
 *   activeForm/queuedForms/gateSubmissions 与待决操作状态；
 * - 过期后不显示工作中/等待中/停止按钮，待决卡不显示取消/提交操作按钮；
 * - 历史只读保留，后续零 chat/confirm/frontend-tool-result 请求，不出现假已确认；
 * - 正常会话（ALIVE/UNKNOWN）不受影响。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import { useAiStore } from '@/stores/ai'
import { sessionIdStorageKey } from '@/utils/ai-identity'
import { applyLocale } from '@/locales'
import ExportFilterLaunchDialog from '@/components/export/ExportFilterLaunchDialog.vue'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  createSession: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  sessionStatus: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  SpreadGrid: true,
  DefSelector: true,
  TaxUnitMultiSelect: true,
  UploadHandoffCard: true
}

const gfSchema: FormSpec = {
  purpose: 'SELECT_DEFINITIONS',
  fields: [{
    key: 'defCodes',
    label: '配置项',
    type: 'multi_select',
    required: true,
    options: [{ value: 'A', label: '甲' }],
    defaultValue: []
  }]
}

function gfPart(toolCallId: string): ToolPart {
  return {
    kind: 'tool', seg: 0, toolCallId,
    name: 'generative_form', kind2: 'FRONTEND',
    status: 'pending', requiresAction: true,
    args: JSON.stringify({ form: gfSchema })
  }
}

function confirmPart(toolCallId: string): ToolPart {
  return {
    kind: 'tool', seg: 1, toolCallId,
    name: 'create_task', kind2: 'CONFIRM',
    status: 'pending', requiresAction: true,
    args: '{"taskName":"会话过期"}'
  }
}

function exportFilterPart(toolCallId: string): ToolPart {
  return {
    kind: 'tool', seg: 2, toolCallId,
    name: 'start_export', kind2: 'CONFIRM',
    status: 'pending', requiresAction: true,
    args: JSON.stringify({
      taskId: '2051',
      revision: '0',
      fingerprint: 'fp-expiry',
      items: [{ defCode: 'MERP_HTAX_SS_040', conditions: {} }],
      currentValues: [{ defCode: 'MERP_HTAX_SS_040', conditions: {} }],
      schema: [{
        defCode: 'MERP_HTAX_SS_040',
        defName: '配置',
        level: 'TAX_UNIT',
        fields: [{ key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false }]
      }]
    })
  }
}

function startReviewPart(toolCallId: string): ToolPart {
  return {
    kind: 'tool', seg: 3, toolCallId,
    name: 'start_review', kind2: 'CONFIRM',
    status: 'pending', requiresAction: true,
    args: '{}',
    preflight: {
      target: { review: { taskId: '3', precheckJobId: '41', options: [{ value: '102', label: '复核人02' }] } },
      checks: [{ code: 'REVIEW_ASSIGNMENT', name: '复核分配', pass: true }],
      impact: '批准后提交复核。',
      reportHash: 'hash'
    } as never
  }
}

function richMessage(): ChatMessage {
  return {
    id: 'a-expiry',
    role: 'assistant',
    content: '已有历史正文',
    parts: [
      { kind: 'text', seg: 0, text: '已有历史正文', streaming: false },
      confirmPart('c-hitl'),
      exportFilterPart('c-export'),
      startReviewPart('c-review'),
      gfPart('c-gf'),
      gfPart('c-queue')
    ],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false
  } as ChatMessage
}

function findPart(toolCallId: string): ToolPart | null {
  const store = useAiStore()
  return store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId) ?? null
}

function armRichExpiredScenario(): void {
  const store = useAiStore()
  store.sessionId = '7001'
  store.historyLoaded = true
  store.activeRunId = 'run-expiry'
  store.suspended = true
  store.loading = true
  store.messages = [richMessage()]
  store.activeForm = {
    toolCallId: 'c-gf', runId: 'run-expiry', form: gfSchema,
    status: 'filling', error: null, values: { defCodes: ['A'] }, fieldErrors: []
  }
  store.queuedForms = [{ toolCallId: 'c-queue', runId: 'run-expiry', form: gfSchema }]
  store.gateSubmissions = { 'c-hitl': { decision: 'approved', submittedAt: Date.now(), syncing: false } }
}

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  installIdentityFixture({ sessionId: 7001 })
  api.health.mockResolvedValue({
    available: true, code: 'OK', model: 'm', baseUrl: 'b', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({ sessionId: '7001', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.getContext.mockRejectedValue(new Error('no context'))
  api.chat.mockResolvedValue(undefined)
  api.confirm.mockResolvedValue({ accepted: true, duplicate: false })
  api.cancel.mockResolvedValue({})
  api.sessionStatus.mockResolvedValue('ALIVE')
})

describe('会话过期运行态统一收口', () => {
  it('被动过期（pageshow）：working/等待/停止消失，待决卡无操作按钮，历史只读保留且后续零请求', async () => {
    armRichExpiredScenario()
    const store = useAiStore()
    const wrapper = await mountPanel()
    store.composerDraft = '保留的草稿'

    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-queue-cancel"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)

    api.sessionStatus.mockResolvedValue('EXPIRED')
    window.dispatchEvent(new Event('pageshow'))
    await flushPromises()
    await vi.waitFor(() => expect(store.sessionExpiryState).toBe('expired'))

    expect(store.loading).toBe(false)
    expect(store.suspended).toBe(false)
    expect(store.activeRunId).toBeNull()
    expect(store.runPhase).toBe('idle')
    expect(store.activeForm).toBeNull()
    expect(store.queuedForms).toEqual([])
    expect(store.gateSubmissions).toEqual({})
    expect(store.messages[0]?.streaming).toBe(false)
    expect(store.messages[0]?.done).toBe(true)
    for (const id of ['c-hitl', 'c-export', 'c-review', 'c-gf', 'c-queue']) {
      expect(findPart(id), id).toMatchObject({ status: 'expired', requiresAction: false })
    }
    expect(findPart('c-hitl')?.decision).toBeUndefined()
    expect(findPart('c-hitl')?.reason ?? null).toBeNull()
    expect(store.messages[0]?.parts.some((part) => part.kind === 'text' && part.text === '已有历史正文')).toBe(true)
    expect(store.composerDraft).toBe('保留的草稿')

    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-queue-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('已有历史正文')
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')

    for (const fn of [api.chat, api.confirm, api.frontendToolResult, api.cancel]) {
      fn.mockClear()
    }
    const sendResult = await store.send('过期后仍尝试发送')
    expect(sendResult.outcome).toBe('not-sent')
    await store.confirm(true, undefined, 'c-hitl')
    await store.submitGenerativeForm({ defCodes: ['A'] })
    await store.submitFrontendToolResult('c-gf', '{"defCodes":["A"]}')
    await store.cancelGenerativeForm()
    await store.cancelQueuedForm('c-queue')
    await store.stop()
    await flushPromises()
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('运行中（working）被动过期：呼吸点与停止按钮消失，历史只读保留', async () => {
    const store = useAiStore()
    store.sessionId = '7001'
    store.historyLoaded = true
    store.activeRunId = 'run-working'
    store.loading = true
    store.messages = [{
      id: 'a-working',
      role: 'assistant',
      content: '流式内容',
      parts: [{ kind: 'text', seg: 0, text: '流式内容', streaming: true }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: true,
      done: false
    } as ChatMessage]
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(true)

    api.sessionStatus.mockResolvedValue('EXPIRED')
    window.dispatchEvent(new Event('pageshow'))
    await flushPromises()
    await vi.waitFor(() => expect(store.sessionExpiryState).toBe('expired'))

    expect(store.loading).toBe(false)
    expect(store.suspended).toBe(false)
    expect(store.activeRunId).toBeNull()
    expect(store.runPhase).toBe('idle')
    expect(store.messages[0]?.streaming).toBe(false)
    expect(store.messages[0]?.done).toBe(true)
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('流式内容')
    wrapper.unmount()
  })

  it('多卡 410：全部待决卡转只读、不显示等待/停止，后续不再有请求', async () => {
    const store = useAiStore()
    store.sessionId = '7001'
    store.historyLoaded = true
    store.handleFrame({ type: 'start', runId: 'run-410', sessionId: store.sessionId, seq: '1' })
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'confirm_request', runId: 'run-410', toolCallId: 'card-a',
      name: 'create_task', args: '{"a":1}', seq: '2'
    } as never)
    store.handleFrame({
      type: 'confirm_request', runId: 'run-410', toolCallId: 'card-b',
      name: 'create_task', args: '{"b":2}', seq: '3'
    } as never)
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="pending-card-card-a"] [data-testid="gate-actions"] button')).toHaveLength(2)
    expect(wrapper.findAll('[data-testid="pending-card-card-b"] [data-testid="gate-actions"] button')).toHaveLength(2)

    api.confirm.mockRejectedValueOnce(
      new ApiError('expired', 410, ErrorCode.SESSION_EXPIRED, { code: ErrorCode.SESSION_EXPIRED }))
    await wrapper.findAll('[data-testid="pending-card-card-a"] [data-testid="gate-actions"] button')[1]!.trigger('click')
    await flushPromises()
    await vi.waitFor(() => expect(store.sessionExpiryState).toBe('expired'))

    expect(store.loading).toBe(false)
    expect(store.suspended).toBe(false)
    expect(store.activeRunId).toBeNull()
    expect(store.runPhase).toBe('idle')
    expect(store.activeForm).toBeNull()
    expect(store.queuedForms).toEqual([])
    expect(store.gateSubmissions).toEqual({})
    for (const id of ['card-a', 'card-b']) {
      expect(findPart(id), id).toMatchObject({ status: 'expired', requiresAction: false })
    }
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="hitl-receipt"]')).toHaveLength(2)
    expect(wrapper.find('[data-testid="pending-card-card-b"]').exists()).toBe(false)
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')

    const confirmCalls = api.confirm.mock.calls.length
    expect(confirmCalls).toBe(1)
    for (const fn of [api.chat, api.frontendToolResult, api.cancel]) {
      fn.mockClear()
    }
    await store.confirm(true, undefined, 'card-b')
    const sendResult = await store.send('再发')
    expect(sendResult.outcome).toBe('not-sent')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledTimes(confirmCalls)
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('直接标记 expired/purged 时：待决卡也不显示取消/提交按钮，停止/等待/工作中隐藏', async () => {
    armRichExpiredScenario()
    const store = useAiStore()
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(true)

    store.sessionExpiryState = 'purged'
    await flushPromises()

    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-queue-cancel"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('已有历史正文')
    wrapper.unmount()
  })

  it('/chat 410 SESSION_PURGED：历史只读保留、不自动换号/不自动新建，后续操作零请求，主动新建才创建会话', async () => {
    const store = useAiStore()
    const oldSessionId = store.sessionId
    store.historyLoaded = true
    store.messages = [{
      id: 'a-history',
      role: 'assistant',
      content: '旧历史正文',
      parts: [{ kind: 'text', seg: 0, text: '旧历史正文', streaming: false }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    } as ChatMessage]
    const wrapper = await mountPanel()
    store.setComposerDraft('保留的草稿')
    api.createSession.mockResolvedValue('7002')
    api.deleteHistory.mockResolvedValue({})
    api.chat.mockRejectedValueOnce(
      new ApiError('该会话已被销毁，请新建对话', 410, ErrorCode.SESSION_PURGED, {
        code: ErrorCode.SESSION_PURGED,
        message: '该会话已被销毁，请新建对话',
        sessionId: oldSessionId,
        action: 'NEW_SESSION'
      }))

    const result = await store.send('清除后仍尝试发送')
    await flushPromises()

    expect(result.outcome).toBe('error')
    expect(store.sessionId).toBe(oldSessionId)
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(oldSessionId)
    expect(store.sessionExpiryState).toBe('purged')
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(store.loading).toBe(false)
    expect(store.suspended).toBe(false)
    expect(store.activeRunId).toBeNull()
    expect(store.canSend).toBe(false)
    expect(store.messages.some((message) => message.content.includes('旧历史正文'))).toBe(true)
    expect(store.messages.some((message) => message.role === 'user' && message.content === '清除后仍尝试发送')).toBe(true)
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(wrapper.text()).toContain('旧历史正文')
    expect(wrapper.find('[data-testid="session-expired-readonly"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)

    for (const fn of [api.chat, api.confirm, api.frontendToolResult, api.cancel, api.createSession, api.deleteHistory]) {
      fn.mockClear()
    }
    const second = await store.send('清除后第二条')
    expect(second.outcome).toBe('not-sent')
    await store.confirm(true, undefined, 'call-1')
    await store.submitGenerativeForm({ region: 'HB' })
    await store.submitFrontendToolResult('call-1', '{}')
    await store.cancelGenerativeForm()
    await store.cancelQueuedForm('call-1')
    await store.stop()
    await flushPromises()
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()

    expect(store.composerDraft).toBe('保留的草稿')
    await store.resetSession()
    await flushPromises()
    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(api.deleteHistory).toHaveBeenCalledTimes(1)
    expect(store.sessionId).toBe('7002')
    expect(store.messages).toHaveLength(0)
    expect(store.composerDraft).toBe('保留的草稿')
    expect(wrapper.text()).not.toContain('旧历史正文')
    wrapper.unmount()
  })

  it('内联筛选卡启动（launchExportFilter）：purged/expired 抛对应只读文案、通知码正确、零 confirm 请求', async () => {
    applyLocale('zh-CN')
    armRichExpiredScenario()
    const store = useAiStore()
    const wrapper = await mountPanel()
    const launchHandler = wrapper.findComponent(ExportFilterLaunchDialog).props('launchHandler') as
      (input: unknown) => Promise<void>

    store.sessionExpiryState = 'purged'
    await flushPromises()
    await expect(launchHandler({})).rejects.toThrow(
      '本次对话已失效，以下内容仅本机可见（只读）；发送与继续会话操作已暂停。')
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')

    store.sessionExpiryState = 'expired'
    await flushPromises()
    await expect(launchHandler({})).rejects.toThrow(
      '本次对话已过期，以下内容仅本机可见（只读）；发送与继续会话操作已暂停。')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')

    expect(api.confirm).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('正常会话（ALIVE）不受影响：运行态、表单、待决卡与操作入口保持', async () => {
    armRichExpiredScenario()
    const store = useAiStore()
    const wrapper = await mountPanel()
    const state = await store.checkSessionStatus()

    expect(state).toBe('ALIVE')
    expect(store.sessionExpiryState).toBe('alive')
    expect(store.loading).toBe(true)
    expect(store.suspended).toBe(true)
    expect(store.activeRunId).toBe('run-expiry')
    expect(store.runPhase).toBe('parked')
    expect(store.activeForm?.toolCallId).toBe('c-gf')
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toEqual(['c-queue'])
    expect(Object.keys(store.gateSubmissions)).toEqual(['c-hitl'])
    for (const id of ['c-hitl', 'c-export', 'c-review', 'c-gf', 'c-queue']) {
      expect(findPart(id), id).toMatchObject({ status: 'pending', requiresAction: true })
    }
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-queue-cancel"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    wrapper.unmount()
  })
})
