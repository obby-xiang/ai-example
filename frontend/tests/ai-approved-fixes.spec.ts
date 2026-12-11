/**
 * 2026-12-08：批准修复 R01 / R03 / R07 / R11（前端）回归锁。
 */
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { installIdentityFixture } from './ai-identity-fixture'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'
import type { useAiStore } from '@/stores/ai'
import { isReadOnlyCard } from '@/utils/blocks'
import { loadFormDraft, saveFormDraft } from '@/utils/form-draft'

type AiStore = ReturnType<typeof useAiStore>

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
  feedbackSubmit: vi.fn(),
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
  FormRenderer: true
}

/** 文件级挂载登记：用例超时/提前失败时也由 afterEach 统一卸载，避免泄漏污染后续用例。 */
const mountedPanels: ReturnType<typeof mount>[] = []

beforeAll(async () => {
  await import('@/stores/ai')
  await import('@/components/AiPanel/AiPanel.vue')
}, 30_000)

afterEach(() => {
  for (const wrapper of mountedPanels.splice(0)) {
    wrapper.unmount()
  }
})

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  installIdentityFixture({ sessionId: 7001 })
  api.health.mockResolvedValue({
    available: true, code: 'OK', model: 'm', baseUrl: 'b', memoryBackend: 'redis', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({ sessionId: '7001', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  api.getContext.mockRejectedValue(new Error('no context'))
  api.createSession.mockResolvedValue('7002')
  api.deleteHistory.mockResolvedValue({})
})

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  mountedPanels.push(wrapper)
  await flushPromises()
  return wrapper
}

const gfSchema: FormSpec = {
  purpose: 'SELECT_DEFINITIONS',
  fields: [{
    key: 'defCodes',
    label: '配置项',
    type: 'multi_select',
    required: true,
    options: [{ value: 'A', label: '甲' }]
  }]
}

function toolPartOf(store: { messages: ChatMessage[] }, toolCallId: string): ToolPart | null {
  for (const message of store.messages) {
    for (const part of message.parts) {
      if (part.kind === 'tool' && part.toolCallId === toolCallId) {
        return part
      }
    }
  }
  return null
}

function armGenerativeForm(store: AiStore, toolCallId: string): void {
  store.handleFrame({ type: 'start', runId: 'run-9', sessionId: store.sessionId, seq: '1' })
  store.messages = [{
    id: 'a-gf',
    role: 'assistant',
    content: '',
    parts: [{
      kind: 'tool', seg: 0, toolCallId,
      name: 'generative_form', kind2: 'FRONTEND',
      status: 'pending', requiresAction: true,
      args: JSON.stringify({ form: gfSchema })
    }],
    reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
  }] as ChatMessage[]
  store.presentGenerativeForm(toolCallId, 'run-9', gfSchema)
}

describe('R11 · 过期后点赞不得进入提交链', () => {
  it('会话过期后点赞：不调用提交、不显示反馈失败，只提示会话过期', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.historyLoaded = true
    store.messages = store.buildHistoryMessages(
      [{ type: 'ASSISTANT', text: '回答', segments: [{ kind: 'text', text: '回答', seq: '1' }] }],
      0, [], {})
    store.sessionExpiryState = 'expired'
    const submit = vi.spyOn(store, 'submitFeedback')
    const wrapper = await mountPanel()
    // 挂载时的 history/health 取数可能重置过期态：点击前重新落过期事实
    store.sessionExpiryState = 'expired'
    const up = wrapper.find('[data-testid="feedback-up-history-0"]')
    expect(up.exists()).toBe(true)

    await up.trigger('click')
    await flushPromises()

    expect(submit).not.toHaveBeenCalled()
    expect(up.attributes('aria-pressed')).toBe('false')
    const notice = wrapper.find('[data-testid="notice-bar"]')
    expect(notice.exists()).toBe(true)
    expect(notice.text()).toContain('本次对话已过期')
    expect(notice.text()).not.toContain('反馈没有提交成功')
  })
})

describe('R01 · 确认门收到 410 过期丢包', () => {
  it('confirm 收到 SESSION_EXPIRED：落过期态与只读卡，不复活待决、不报决策失败', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = 'sess'
    store.handleFrame({ type: 'start', runId: 'run-9', sessionId: store.sessionId, seq: '1' })
    store.appendAssistantMessage()
    store.handleFrame({ type: 'confirm_request', toolCallId: 'c-exp', name: 'danger_tool', args: '{"x":1}', seq: '2' })
    api.confirm.mockRejectedValue(
      new ApiError('expired', 410, ErrorCode.SESSION_EXPIRED, { code: ErrorCode.SESSION_EXPIRED }))

    await store.confirm(true, undefined, 'c-exp')

    expect(store.sessionExpiryState).toBe('expired')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    const part = store.messages
      .flatMap((message) => message.parts)
      .find((item) => item.kind === 'tool' && item.toolCallId === 'c-exp')
    expect(part?.kind === 'tool' ? part.status : null).toBe('expired')
    expect(part?.kind === 'tool' ? part.requiresAction : null).toBe(false)
    expect(store.gateSubmissionOf('c-exp')).toBeNull()
    expect(store.noticeCode).not.toBe('ai.notice.decisionFailed')
  })
})

describe('R01 · 前端工具回灌收到 410 过期丢包', () => {
  it('frontendToolResult 收到 SESSION_PURGED：返回 expired，不报工具提交失败', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = 'sess'
    store.handleFrame({ type: 'start', runId: 'run-9', sessionId: store.sessionId, seq: '1' })
    api.frontendToolResult.mockRejectedValue(
      new ApiError('purged', 410, ErrorCode.SESSION_PURGED, { code: ErrorCode.SESSION_PURGED }))

    const outcome = await store.submitFrontendToolResult('tc-1', '{}')

    expect(outcome.ok).toBe(false)
    expect(outcome.expired).toBe(true)
    expect(store.sessionExpiryState).toBe('purged')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(store.noticeCode).not.toBe('ai.notice.toolSubmitFailed')
  })
})

describe('R01 · 表单提交/取消途中会话过期', () => {
  it('GF 提交收到 expired：卡落只读过期态、无提交动作，值与草稿保留', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-1')
    store.updateFormDraft({ defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: false, expired: true })

    await store.submitGenerativeForm({ defCodes: ['A'] })

    expect(store.activeForm).toBeNull()
    const part = toolPartOf(store, 'gf-1')
    expect(part?.status).toBe('expired')
    expect(part?.requiresAction).toBe(false)
    expect(part !== null && isReadOnlyCard(part)).toBe(true)
    expect(store.unsubmittedFormValues['gf-1']).toEqual({ defCodes: ['A'] })
    expect(loadFormDraft('gf-1')).toEqual({ defCodes: ['A'] })
  })

  it('过期 GF 卡在面板上只读呈现：ro-form 存在，无提交/取消动作', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-1')
    store.updateFormDraft({ defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: false, expired: true })
    await store.submitGenerativeForm({ defCodes: ['A'] })

    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="ro-form-gf-1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
  })

  it('刷新后只读恢复：镜像卡保持过期只读，草稿回填展示值', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-1')
    store.updateFormDraft({ defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: false, expired: true })
    await store.submitGenerativeForm({ defCodes: ['A'] })
    store.writeMirrorNow()

    setActivePinia(createPinia())
    api.history.mockResolvedValue({ sessionId: '7001', count: 0, messages: [] })
    api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
    const fresh = useAiStore()
    await fresh.loadHistory()

    const part = toolPartOf(fresh, 'gf-1')
    expect(part?.status).toBe('expired')
    expect(part !== null && isReadOnlyCard(part)).toBe(true)
    expect(fresh.unsubmittedFormValues['gf-1']).toEqual({ defCodes: ['A'] })
    expect(loadFormDraft('gf-1')).toEqual({ defCodes: ['A'] })
  })

  it('已知过期时取消活动表单：零请求、不收取消失败、草稿保留', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-1')
    store.updateFormDraft({ defCodes: ['A'] })
    store.sessionExpiryState = 'expired'
    const submit = vi.spyOn(store, 'submitFrontendToolResult')

    await store.cancelGenerativeForm()

    expect(submit).not.toHaveBeenCalled()
    expect(store.activeForm).toBeNull()
    const part = toolPartOf(store, 'gf-1')
    expect(part?.status).toBe('expired')
    expect(part?.requiresAction).toBe(false)
    expect(part?.reason ?? null).toBeNull()
    // 现行只留持久过期 banner：不追加一次性 sessionExpired notice，也不落 formCancelFailed。
    expect(store.sessionExpiryState).toBe('expired')
    expect(store.noticeCode).toBeNull()
    expect(loadFormDraft('gf-1')).toEqual({ defCodes: ['A'] })
  })

  it('取消回灌收到 expired：不发通用失败、不清草稿，只落只读过期', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-1')
    store.updateFormDraft({ defCodes: ['A'] })
    const submit = vi.spyOn(store, 'submitFrontendToolResult')
      .mockResolvedValue({ ok: false, expired: true, message: 'tool submit failed' })

    await store.cancelGenerativeForm()

    expect(submit).toHaveBeenCalledTimes(1)
    expect(store.activeForm).toBeNull()
    const part = toolPartOf(store, 'gf-1')
    expect(part?.status).toBe('expired')
    expect(part?.reason ?? null).toBeNull()
    expect(loadFormDraft('gf-1')).toEqual({ defCodes: ['A'] })
  })

  it('已知过期时取消排队表单：零请求、草稿保留、卡落只读过期', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = 'sess'
    store.messages = [{
      id: 'a-queue',
      role: 'assistant',
      content: '',
      parts: [{
        kind: 'tool', seg: 0, toolCallId: 'q-1',
        name: 'generative_form', kind2: 'FRONTEND',
        status: 'pending', requiresAction: true,
        args: JSON.stringify({ form: gfSchema })
      }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }] as ChatMessage[]
    store.queuedForms = [{ toolCallId: 'q-1', runId: 'run-9', form: gfSchema }]
    saveFormDraft('q-1', { defCodes: ['B'] })
    store.sessionExpiryState = 'purged'
    const submit = vi.spyOn(store, 'submitFrontendToolResult')

    await store.cancelQueuedForm('q-1')

    expect(submit).not.toHaveBeenCalled()
    expect(store.queuedForms).toHaveLength(0)
    const part = toolPartOf(store, 'q-1')
    expect(part?.status).toBe('expired')
    expect(part?.requiresAction).toBe(false)
    expect(part?.reason ?? null).toBeNull()
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(loadFormDraft('q-1')).toEqual({ defCodes: ['B'] })
  })
})

describe('R01 round2 · 草稿持久化 / 旧失败清理 / 边界', () => {
  it('提交默认值未走 updateFormDraft：410 后草稿写实，刷新只读展示不丢', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-default')
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: false, expired: true })

    // 不改草稿、不调用 updateFormDraft：直接提交表单默认值
    await store.submitGenerativeForm({ defCodes: ['A'] })

    expect(store.unsubmittedFormValues['gf-default']).toEqual({ defCodes: ['A'] })
    expect(loadFormDraft('gf-default')).toEqual({ defCodes: ['A'] })

    store.writeMirrorNow()
    setActivePinia(createPinia())
    api.history.mockResolvedValue({ sessionId: '7001', count: 0, messages: [] })
    api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
    const fresh = useAiStore()
    await fresh.loadHistory()

    expect(toolPartOf(fresh, 'gf-default')?.status).toBe('expired')
    expect(fresh.unsubmittedFormValues['gf-default']).toEqual({ defCodes: ['A'] })
  })

  it('过期 patch 清旧失败字段：confirm 与 GF 都不再显示旧 reason/result', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = 'sess'
    store.handleFrame({ type: 'start', runId: 'run-9', sessionId: store.sessionId, seq: '1' })
    store.appendAssistantMessage()
    store.handleFrame({ type: 'confirm_request', toolCallId: 'c-old', name: 'danger_tool', args: '{"x":1}', seq: '2' })
    const confirmPart = toolPartOf(store, 'c-old')!
    confirmPart.reason = '决策提交失败'
    confirmPart.userTextCode = 'SUBMIT_FAILED'
    confirmPart.result = '{"error":"old"}'
    api.confirm.mockRejectedValue(
      new ApiError('expired', 410, ErrorCode.SESSION_EXPIRED, { code: ErrorCode.SESSION_EXPIRED }))

    await store.confirm(true, undefined, 'c-old')

    const expiredConfirm = toolPartOf(store, 'c-old')!
    expect(expiredConfirm.status).toBe('expired')
    expect(expiredConfirm.reason ?? null).toBeNull()
    expect(expiredConfirm.userTextCode ?? null).toBeNull()
    expect(expiredConfirm.result ?? null).toBeNull()

    armGenerativeForm(store, 'gf-old-reason')
    store.sessionExpiryState = 'unknown'
    const gfPart = toolPartOf(store, 'gf-old-reason')!
    gfPart.reason = '表单提交未完成'
    gfPart.userTextCode = 'PRECHECK_FAILED'
    gfPart.result = '{"error":"old form"}'
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: false, expired: true })

    await store.submitGenerativeForm({ defCodes: ['A'] })

    const expiredGf = toolPartOf(store, 'gf-old-reason')!
    expect(expiredGf.status).toBe('expired')
    expect(expiredGf.reason ?? null).toBeNull()
    expect(expiredGf.userTextCode ?? null).toBeNull()
    expect(expiredGf.result ?? null).toBeNull()

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="ro-reason-gf-old-reason"]').exists()).toBe(false)
  })

  it('取消回灌 expired 时 activeForm 已变化：仍按原 toolCallId 落只读过期', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    armGenerativeForm(store, 'gf-mismatch')
    store.updateFormDraft({ defCodes: ['A'] })
    let release: (value: unknown) => void = () => undefined
    const submit = vi.spyOn(store, 'submitFrontendToolResult')
      .mockReturnValue(new Promise((resolve) => {
        release = resolve
      }) as never)

    const pending = store.cancelGenerativeForm()
    await Promise.resolve()
    expect(submit).toHaveBeenCalledTimes(1)
    // 请求在途期间活动表单单例被其他路径推进/清空
    store.activeForm = null
    release({ ok: false, expired: true })
    await pending

    const part = toolPartOf(store, 'gf-mismatch')
    expect(part?.status).toBe('expired')
    expect(part?.requiresAction).toBe(false)
    expect(loadFormDraft('gf-mismatch')).toEqual({ defCodes: ['A'] })
  })

  it('hydrate 回填 expired/cancelled 卡；failed 的既有展示不被改动', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    const formPart = (toolCallId: string, status: 'expired' | 'cancelled' | 'failed'): ToolPart => ({
      kind: 'tool', seg: 0, toolCallId,
      name: 'generative_form', kind2: 'FRONTEND',
      status, requiresAction: false,
      args: JSON.stringify({ form: gfSchema })
    })
    store.messages = [{
      id: 'a-hydrate',
      role: 'assistant',
      content: '',
      parts: [formPart('gf-exp', 'expired'), formPart('gf-cancel', 'cancelled'), formPart('gf-failed', 'failed')],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }] as ChatMessage[]
    saveFormDraft('gf-exp', { defCodes: ['A'] })
    saveFormDraft('gf-cancel', { defCodes: ['B'] })
    saveFormDraft('gf-failed', { defCodes: ['C'] })
    store.unsubmittedFormValues = {}

    store.hydrateReadOnlyFormDrafts(store.messages)

    expect(store.unsubmittedFormValues['gf-exp']).toEqual({ defCodes: ['A'] })
    expect(store.unsubmittedFormValues['gf-cancel']).toEqual({ defCodes: ['B'] })
    expect(store.unsubmittedFormValues['gf-failed']).toBeUndefined()
  })
})
