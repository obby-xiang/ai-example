/**
 * 2026-12-08：未提交 GF 草稿的展示副本（停止/取消保留内容，不写 submittedValues）。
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
  it('停止：保留当前填写值到展示副本，活动表单收起', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.presentGenerativeForm('call-stop', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['A'] })

    store.suspendActiveFormDrafts()

    expect(store.activeForm).toBeNull()
    expect(store.unsubmittedFormValues['call-stop']).toEqual({ defCodes: ['A'] })
  })

  it('显式取消：先取草稿再清存储，值只进展示副本、不进 submittedValues', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.presentGenerativeForm('call-cancel', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['B'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.cancelGenerativeForm()

    expect(store.activeForm).toBeNull()
    expect(store.unsubmittedFormValues['call-cancel']).toEqual({ defCodes: ['B'] })
    expect(sessionStorage.getItem('cm.ai.form.draft.call-cancel')).toBeNull()
  })
})

describe('2026-12-08 · 队列取消 / 取消未知 / 提交同步', () => {
  it('队列取消：先取队列草稿再清存储，保留到展示副本', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.presentGenerativeForm('call-active', 'run-1', schema)
    store.presentGenerativeForm('call-queue', 'run-1', schema)
    saveFormDraft('call-queue', { defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.cancelQueuedForm('call-queue')

    expect(store.unsubmittedFormValues['call-queue']).toEqual({ defCodes: ['A'] })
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
    expect(store.unsubmittedFormValues['call-unknown']).toEqual({ defCodes: ['B'] })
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
