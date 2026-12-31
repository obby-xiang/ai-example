/**
 * 2026-12-08：未提交 GF 草稿处理（批次2：停止/取消清除本地未提交修改，不再保留展示副本）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { installIdentityFixture } from './ai-identity-fixture'

vi.mock('@/api/ai', () => ({
  aiApi: {
    health: vi.fn(),
    history: vi.fn(),
    runsCurrent: vi.fn(),
    createSession: vi.fn(),
    deleteHistory: vi.fn(),
    chat: vi.fn(),
    frontendToolResult: vi.fn(),
    confirm: vi.fn(),
    cancel: vi.fn(),
    sessionStatus: vi.fn()
  }
}))

const schema = {
  purpose: 'SELECT_DEFINITIONS' as const,
  fields: [
    {
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select' as const,
      required: true,
      options: [
        { value: 'A', label: '甲' },
        { value: 'B', label: '乙' }
      ]
    }
  ]
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  installIdentityFixture()
})

describe('2026-12-08 · 未提交草稿展示副本', () => {
  it('停止：清除未提交草稿，活动表单收起，不保留展示副本', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.presentGenerativeForm('call-stop', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['A'] })
    store.loading = true

    await store.stop()

    expect(store.activeForm).toBeNull()
    expect(store.unsubmittedFormValues['call-stop']).toBeUndefined()
    expect(sessionStorage.getItem('cm.ai.form.draft.call-stop')).toBeNull()
  })

  it('显式取消：清除草稿与本地值，不写入 submittedValues', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.presentGenerativeForm('call-cancel', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['B'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.cancelGenerativeForm()

    expect(store.activeForm).toBeNull()
    expect(store.unsubmittedFormValues['call-cancel']).toBeUndefined()
    expect(sessionStorage.getItem('cm.ai.form.draft.call-cancel')).toBeNull()
  })
})

describe('2026-12-08 · 队列取消 / 取消未知 / 提交同步', () => {
  it('队列取消：清除队列草稿与本地值', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.presentGenerativeForm('call-active', 'run-1', schema)
    store.presentGenerativeForm('call-queue', 'run-1', schema)
    saveFormDraft('call-queue', { defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.cancelQueuedForm('call-queue')

    expect(store.unsubmittedFormValues['call-queue']).toBeUndefined()
    expect(sessionStorage.getItem('cm.ai.form.draft.call-queue')).toBeNull()
  })

  it('取消未知：保持待确认（cancelling），期间停止不冻结为已提交', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const store = useAiStore()
    store.messages = [{
      id: 'a-1', role: 'assistant', content: '',
      parts: [{
        kind: 'tool', seg: 0, toolCallId: 'call-unknown', name: 'generative_form',
        kind2: 'FRONTEND', status: 'running', requiresAction: true,
        args: JSON.stringify({ form: schema })
      }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    } as never]
    store.presentGenerativeForm('call-unknown', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['B'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ uncertain: true } as never)
    ;(aiApi.cancel as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue({ cancelled: true })

    await store.cancelGenerativeForm()

    expect(store.activeForm).not.toBeNull()
    expect(store.activeForm?.status).toBe('submitting')
    expect(store.activeForm?.cancelling).toBe(true)
    expect(store.unsubmittedFormValues['call-unknown']).toBeUndefined()

    store.loading = true
    await store.stop()

    const part = store.messages[0]?.parts[0] as { submittedValues?: unknown }
    expect(part.submittedValues).toBeUndefined()
    expect(store.unsubmittedFormValues['call-unknown']).toBeUndefined()
    expect(sessionStorage.getItem('cm.ai.form.draft.call-unknown')).toBeNull()
  })

  it('提交先把本次 values（含选择快照）同步回表单', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { DEFINITION_DISPLAY_SNAPSHOT_KEY } = await import('@/types/form-schema')
    const store = useAiStore()
    store.presentGenerativeForm('call-submit', 'run-1', schema)
    store.updateFormDraft({ defCodes: [] })
    let release: (value: unknown) => void = () => undefined
    vi.spyOn(store, 'submitFrontendToolResult')
      .mockReturnValue(new Promise((resolve) => { release = resolve }) as never)
    const snapshot = [{ code: 'A', name: '甲' }]
    const pending = store.submitGenerativeForm({ defCodes: ['A'], [DEFINITION_DISPLAY_SNAPSHOT_KEY]: snapshot })
    await Promise.resolve()

    expect(store.activeForm?.values).toMatchObject({ defCodes: ['A'], [DEFINITION_DISPLAY_SNAPSHOT_KEY]: snapshot })
    release({ ok: true })
    await pending
  })
})

describe('2026-12-08 · 过期后继续会话操作拦截', () => {
  it('会话已过期：表单提交被拦截，不发请求并给出过期提示', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.presentGenerativeForm('call-blocked', 'run-1', schema)
    store.sessionExpiryState = 'expired'
    const submit = vi.spyOn(store, 'submitFrontendToolResult')

    await store.submitGenerativeForm({ defCodes: ['A'] })

    expect(submit).not.toHaveBeenCalled()
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
  })
})

describe('2026-12-08 · 过期后确认拦截', () => {
  it('过期后确认门被统一拦截', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = '7001'
    store.sessionExpiryState = 'expired'

    await store.confirm(true)
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
  })
})

describe('2026-12-08 · SSE 重连检查', () => {
  it('重连时检查会话：EXPIRED 给单条过期提示', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const store = useAiStore()
    store.sessionId = '7001'
    vi.mocked(aiApi.sessionStatus).mockResolvedValue('EXPIRED')

    await store.reattachActive()

    expect(aiApi.sessionStatus).toHaveBeenCalledTimes(1)
    expect(aiApi.sessionStatus).toHaveBeenCalledWith('7001')
    expect(store.sessionExpiryState).toBe('expired')
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
    expect(store.notice).not.toBeNull()
    expect(store.sessionExpiryPrompted).toHaveLength(1)
  })
})

describe('批次2返修2 · 普通工具 unknown 与 GF 浏览器未知', () => {
  it('停止不把普通 BACKEND/FRONTEND unknown 段误改 cancelled', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const store = useAiStore()
    store.activeRunId = 'run-ordinary'
    store.loading = true
    store.messages = [{
      id: 'm-ordinary',
      role: 'assistant',
      content: '',
      parts: [
        {
          kind: 'tool', seg: 0, toolCallId: 'ord-bg', name: 'check_job_status', kind2: 'BACKEND',
          status: 'unknown', args: '{"taskId":7}', result: '作业状态未知', requiresAction: false
        },
        {
          kind: 'tool', seg: 1, toolCallId: 'ord-fe', name: 'navigate_to', kind2: 'FRONTEND',
          status: 'unknown', args: '{"page":"jobs"}', result: '', requiresAction: false
        }
      ],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: false
    } as never]
    ;(aiApi.cancel as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue({ cancelled: true })

    await store.stop()

    const bg = store.messages[0]!.parts[0] as { status?: string; decision?: string; result?: string }
    const fe = store.messages[0]!.parts[1] as { status?: string; decision?: string }
    expect(bg).toMatchObject({ status: 'unknown', result: '作业状态未知' })
    expect(bg.decision).toBeUndefined()
    expect(fe).toMatchObject({ status: 'unknown' })
    expect(fe.decision).toBeUndefined()
  })

  it('GF 浏览器未知保留内容；权威 PENDING 恢复可编辑且值仍在', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const store = useAiStore()
    store.sessionId = 'sess-gf-unknown'
    store.messages = [{
      id: 'm-gf-unknown',
      role: 'assistant',
      content: '',
      parts: [{
        kind: 'tool', seg: 0, toolCallId: 'call-gf-unknown', name: 'generative_form', kind2: 'FRONTEND',
        status: 'running', requiresAction: true,
        args: JSON.stringify({ form: schema })
      }],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    } as never]
    store.presentGenerativeForm('call-gf-unknown', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ uncertain: true } as never)

    await store.submitGenerativeForm({ defCodes: ['A'] })

    const unknownPart = store.messages[0]!.parts[0] as { status?: string; decision?: string; submittedValues?: unknown }
    expect(unknownPart).toMatchObject({ status: 'unknown', decision: undefined, submittedValues: undefined })
    expect(store.activeForm?.status).toBe('submitted')
    expect(store.activeForm?.values).toMatchObject({ defCodes: ['A'] })
    expect(store.unsubmittedFormValues['call-gf-unknown']).toEqual({ defCodes: ['A'] })
    const { loadFormDraft } = await import('@/utils/form-draft')
    expect(loadFormDraft('call-gf-unknown')).toEqual({ defCodes: ['A'] })

    ;(aiApi.runsCurrent as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue({
      found: true,
      runId: 'run-1',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId: 'call-gf-unknown',
        entryStatus: 'PENDING',
        kind: 'FRONTEND',
        name: 'generative_form',
        arguments: JSON.stringify({ form: schema }),
        req: true
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      archiveMaxSeq: '2'
    })

    await store.syncGateFromAuthority('call-gf-unknown')

    const restoredPart = store.messages[0]!.parts[0] as { status?: string; requiresAction?: boolean; submittedValues?: unknown }
    expect(restoredPart).toMatchObject({ status: 'pending', requiresAction: true, submittedValues: undefined })
    expect(store.activeForm?.status).toBe('filling')
    expect(store.activeForm?.values).toMatchObject({ defCodes: ['A'] })
    expect(store.unsubmittedFormValues['call-gf-unknown']).toBeUndefined()
  })
})

describe('R2 面板级 · 普通 BACKEND unknown 全链（tool_result → handleFrame → store → AiPanel → stop）', () => {
  it('帧建段→卡体非空无状态标签→停止不误改 cancelled', async () => {
    const { flushPromises, mount } = await import('@vue/test-utils')
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const store = useAiStore()
    const sessionId = 'sess-backend-unknown-chain'
    const runId = 'run-backend-unknown-chain'
    const toolCallId = 'ord-bg-unknown'
    store.sessionId = sessionId
    store.historyLoaded = true
    store.handleFrame({ type: 'start', runId, sessionId, seq: '1' } as never)
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'tool_start',
      runId,
      seq: '2',
      toolCallId,
      name: 'list_config_defs',
      kind: 'BACKEND',
      args: '{"level":"GLOBAL"}'
    } as never)
    store.handleFrame({
      type: 'tool_result',
      runId,
      seq: '3',
      toolCallId,
      name: 'list_config_defs',
      kind: 'BACKEND',
      status: 'EXECUTED',
      outcome: 'unknown',
      result: '作业状态查询超时，结局未知'
    } as never)
    expect(store.activeRunId).toBe(runId)
    store.loading = true
    expect(store.loading).toBe(true)

    const wrapper = mount(AiPanel)
    await flushPromises()
    expect(wrapper.find(`[data-testid="tool-card-${toolCallId}"]`).exists()).toBe(true)
    const card = wrapper.get(`[data-testid="tool-card-${toolCallId}"]`)
    expect(wrapper.find(`[data-testid="args-rows-${toolCallId}"]`).exists()).toBe(true)
    expect(wrapper.get(`[data-testid="args-rows-${toolCallId}"]`).text()).toContain('层级')
    const output = wrapper.get(`[data-testid="tool-card-${toolCallId}"] [data-testid="tool-output-text"]`)
    expect(output.text()).toContain('作业状态查询超时，结局未知')
    expect(wrapper.find(`[data-testid="card-status-${toolCallId}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-badge-${toolCallId}"]`).exists()).toBe(false)
    expect(card.text().trim()).not.toBe('')

    ;(aiApi.cancel as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue({ cancelled: true })
    await store.stop()
    await flushPromises()

    const part = store.messages
      .flatMap((message) => message.parts)
      .find((item) => item.kind === 'tool' && item.toolCallId === toolCallId) as
      { status?: string; decision?: string; result?: string | null; requiresAction?: boolean } | undefined
    expect(part).toMatchObject({
      status: 'unknown',
      result: '作业状态查询超时，结局未知',
      requiresAction: false
    })
    expect(part?.decision).toBeUndefined()
    expect(wrapper.get(`[data-testid="tool-card-${toolCallId}"] [data-testid="tool-output-text"]`).text())
      .toContain('作业状态查询超时，结局未知')
    expect(wrapper.find(`[data-testid="card-status-${toolCallId}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="ro-badge-${toolCallId}"]`).exists()).toBe(false)
    wrapper.unmount()
  })
})
