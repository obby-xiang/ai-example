/**
 * 2026-12-08：未提交 GF 草稿的展示副本（停止/取消保留内容，不写 submittedValues）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ChatMessage } from '@/types/ai'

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
    feedbackSubmit: vi.fn(),
    cancel: vi.fn()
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

function gfMessage(toolCallId: string): ChatMessage {
  return {
    id: 'a-1',
    role: 'assistant',
    content: '',
    parts: [{
      kind: 'tool',
      seg: 0,
      toolCallId,
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'pending',
      requiresAction: true,
      args: JSON.stringify({ form: schema })
    }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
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

  it('显式取消：草稿保留在既有 sessionStorage 键，值只进展示副本、不进 submittedValues', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.messages = [gfMessage('call-cancel')]
    store.presentGenerativeForm('call-cancel', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['B'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.cancelGenerativeForm()

    expect(store.activeForm).toBeNull()
    expect(store.unsubmittedFormValues['call-cancel']).toEqual({ defCodes: ['B'] })
    expect(loadFormDraft('call-cancel')).toEqual({ defCodes: ['B'] })
    const part = store.messages[0]?.parts[0] as { submittedValues?: unknown }
    expect(part.submittedValues).toBeUndefined()
  })
})

describe('2026-12-08 · 队列取消 / 取消未知 / 提交同步', () => {
  it('队列取消：sessionStorage 草稿保留并落到展示副本', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft, saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.presentGenerativeForm('call-active', 'run-1', schema)
    store.presentGenerativeForm('call-queue', 'run-1', schema)
    saveFormDraft('call-queue', { defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.cancelQueuedForm('call-queue')

    expect(store.unsubmittedFormValues['call-queue']).toEqual({ defCodes: ['A'] })
    expect(loadFormDraft('call-queue')).toEqual({ defCodes: ['A'] })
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

describe('2026-12-08 · 过期后确认/赞踩拦截', () => {
  it('过期后确认门与赞踩入口被统一拦截', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const store = useAiStore()
    store.sessionId = '7001'
    store.sessionExpiryState = 'expired'

    await store.confirm(true)
    expect(store.noticeCode).toBe('ai.notice.sessionExpired')

    const result = await store.submitFeedback('m-1', 1)
    expect(result).toBe(false)
    expect(aiApi.feedbackSubmit).not.toHaveBeenCalled()
  })
})

describe('2026-12-08 · SSE 重连检查', () => {
  it('重连时检查会话：EXPIRED 给单条过期提示', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const store = useAiStore()
    store.sessionId = '7001'
    vi.spyOn(store, 'checkSessionStatus').mockResolvedValue('EXPIRED')

    await store.checkSessionExpiryOnReconnect()

    expect(store.noticeCode).toBe('ai.notice.sessionExpired')
  })
})

describe('2026-12-09 · 取消与只读草稿生命周期', () => {
  it('活动取消后连续两次 history 仍保留只读草稿', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { aiApi } = await import('@/api/ai')
    const { loadFormDraft } = await import('@/utils/form-draft')
    const { mirrorStorageKey } = await import('@/utils/ai-identity')
    const store = useAiStore()
    store.sessionId = 'sess-cancel'
    store.messages = [gfMessage('call-cancel')]
    store.presentGenerativeForm('call-cancel', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['B'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)
    await store.cancelGenerativeForm()
    expect(loadFormDraft('call-cancel')).toEqual({ defCodes: ['B'] })
    expect(store.unsubmittedFormValues['call-cancel']).toEqual({ defCodes: ['B'] })

    const history = {
      sessionId: 'sess-cancel',
      count: 2,
      messages: [
        { type: 'USER', text: '导出', entryId: 'e-u', runId: 'run-1', timestamp: '1' },
        {
          type: 'ASSISTANT', text: '', entryId: 'e-a', runId: 'run-1', timestamp: '2', outcome: 'DONE',
          toolCalls: [{
            id: 'call-cancel', type: 'function', name: 'generative_form',
            arguments: JSON.stringify({ form: schema })
          }],
          toolCallStates: { 'call-cancel': { status: 'CANCELLED' } }
        }
      ]
    }
    ;(aiApi.history as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue(history)
    ;(aiApi.runsCurrent as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    sessionStorage.removeItem(mirrorStorageKey('sess-cancel'))
    await store.loadHistory()
    expect(store.unsubmittedFormValues['call-cancel']).toEqual({ defCodes: ['B'] })

    sessionStorage.removeItem(mirrorStorageKey('sess-cancel'))
    store.unsubmittedFormValues = {}
    await store.loadHistory()
    expect(store.unsubmittedFormValues['call-cancel']).toEqual({ defCodes: ['B'] })
    expect(loadFormDraft('call-cancel')).toEqual({ defCodes: ['B'] })
  })

  it('取消帧先到仍保留当前会话草稿与只读回退', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.handleFrame({ type: 'start', runId: 'run-1', sessionId: store.sessionId, seq: '1' })
    const host = store.messages[store.messages.length - 1]
    host.parts = gfMessage('call-frame').parts
    store.presentGenerativeForm('call-frame', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['A'] })

    store.handleFrame({
      type: 'frontend_tool_result',
      toolCallId: 'call-frame',
      name: 'generative_form',
      status: 'FRONTEND_CANCELLED',
      result: '',
      runId: 'run-1',
      seq: '3'
    } as never)

    const part = store.messages[store.messages.length - 1]?.parts[0] as { status?: string, submittedValues?: unknown }
    expect(part.status).toBe('cancelled')
    expect(part.submittedValues).toBeUndefined()
    expect(store.unsubmittedFormValues['call-frame']).toEqual({ defCodes: ['A'] })
    expect(loadFormDraft('call-frame')).toEqual({ defCodes: ['A'] })
  })

  it('orphan prune 保留当前会话 cancelled/expired 只读草稿，真孤儿仍删除', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft, saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.messages = [gfMessage('keep-cancel'), gfMessage('keep-expired')]
    const cancelled = store.messages[0]?.parts[0] as { status: string, requiresAction: boolean }
    const expired = store.messages[1]?.parts[0] as { status: string, requiresAction: boolean }
    cancelled.status = 'cancelled'
    cancelled.requiresAction = false
    expired.status = 'expired'
    expired.requiresAction = false
    saveFormDraft('keep-cancel', { defCodes: ['A'] })
    saveFormDraft('keep-expired', { defCodes: ['B'] })
    saveFormDraft('true-orphan', { defCodes: ['C'] })

    store.pruneOrphanFormDrafts()

    expect(loadFormDraft('keep-cancel')).toEqual({ defCodes: ['A'] })
    expect(loadFormDraft('keep-expired')).toEqual({ defCodes: ['B'] })
    expect(loadFormDraft('true-orphan')).toBeNull()
  })

  it('成功提交仍清 sessionStorage 草稿', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.messages = [gfMessage('call-submit-clear')]
    store.presentGenerativeForm('call-submit-clear', 'run-1', schema)
    store.updateFormDraft({ defCodes: ['A'] })
    vi.spyOn(store, 'submitFrontendToolResult').mockResolvedValue({ ok: true } as never)

    await store.submitGenerativeForm({ defCodes: ['A'] })

    expect(loadFormDraft('call-submit-clear')).toBeNull()
  })

  it('多宿主成功终态不因陈旧 cancelled 段保留草稿', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft, saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    const cancelled = gfMessage('multi-host')
    const succeeded = gfMessage('multi-host')
    ;(cancelled.parts[0] as { status: string }).status = 'cancelled'
    ;(cancelled.parts[0] as { requiresAction: boolean }).requiresAction = false
    ;(succeeded.parts[0] as { status: string }).status = 'succeeded'
    ;(succeeded.parts[0] as { requiresAction: boolean }).requiresAction = false
    store.messages = [cancelled, succeeded]
    store.presentGenerativeForm('multi-host', 'run-1', schema)
    saveFormDraft('multi-host', { defCodes: ['A'] })

    store.settleActiveForm('multi-host')

    expect(loadFormDraft('multi-host')).toBeNull()
  })

  it('prune 保留已排队未呈现的恢复卡草稿', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft, saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.messages = []
    store.restoredPendingQueue = [{ toolCallId: 'queued-draft' } as never]
    saveFormDraft('queued-draft', { defCodes: ['A'] })

    store.pruneOrphanFormDrafts()

    expect(loadFormDraft('queued-draft')).toEqual({ defCodes: ['A'] })
  })

  it('prune 与 hydrate 同口径：历史缺 kind2 的取消表单草稿仍保留', async () => {
    const { useAiStore } = await import('@/stores/ai')
    const { loadFormDraft, saveFormDraft } = await import('@/utils/form-draft')
    const store = useAiStore()
    store.messages = [{
      ...gfMessage('no-kind'),
      parts: [{
        kind: 'tool', seg: 0, toolCallId: 'no-kind', name: 'generative_form',
        status: 'cancelled', requiresAction: false
      } as ChatMessage['parts'][number]]
    }]
    saveFormDraft('no-kind', { defCodes: ['A'] })

    store.pruneOrphanFormDrafts()

    expect(loadFormDraft('no-kind')).toEqual({ defCodes: ['A'] })
  })
})
