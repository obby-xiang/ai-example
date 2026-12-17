/**
 * 确认门提交生命周期（普通确认卡）：提交入在途表、拒绝照常提交、失败回退、结局帧收口与会话重置。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, MessagePart, ToolPart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

function buildMessage(parts: MessagePart[]): ChatMessage {
  const text = parts.map((part) => (part.kind === 'text' ? part.text : '')).join('')
  return {
    id: 'a-1', role: 'assistant', content: text, parts, reasoning: '', toolRuns: [],
    pendingCall: null, streaming: false, done: true
  }
}

function pendingPart(toolCallId = 'pub1', name = 'start_export'): ToolPart {
  return {
    kind: 'tool', seg: 0, toolCallId, name, kind2: 'CONFIRM', status: 'pending',
    args: '{"taskId":9}', requiresAction: true
  }
}

function armPendingCard(store: ReturnType<typeof useAiStore>, part: ToolPart, runId = 'run-1'): void {
  store.messages = [buildMessage([part])]
  store.historyLoaded = true
  store.activeRunId = runId
  store.suspended = true
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: false })
  api.history.mockResolvedValue({ sessionId: 's', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingMaxSeq: 0, archiveMaxSeq: '0'
  })
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.cancel.mockResolvedValue({})
  installIdentityFixture()
})

describe('确认门提交：批准与拒绝', () => {
  it('普通确认卡批准直接提交，并在途表入表', async () => {
    const store = useAiStore()
    armPendingCard(store, pendingPart('pub2'), 'run-2')
    api.confirm.mockResolvedValue(undefined)

    await store.confirm(true, undefined, 'pub2')
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0]![0]).toMatchObject({ runId: 'run-2', toolCallId: 'pub2', approved: true })
    expect(store.gateSubmissionOf('pub2')).not.toBeNull()
  })

  it('拒绝照常提交', async () => {
    const store = useAiStore()
    armPendingCard(store, pendingPart('pub2'), 'run-2')
    api.confirm.mockResolvedValue(undefined)

    await store.confirm(false, '用户拒绝执行', 'pub2')
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0]![0]).toMatchObject({ runId: 'run-2', toolCallId: 'pub2', approved: false })
  })

  it('提交失败回退：段回 pending、在途表清空', async () => {
    const store = useAiStore()
    armPendingCard(store, pendingPart('pub4'), 'run-4')
    api.confirm.mockRejectedValueOnce(new Error('网络中断'))

    await store.confirm(true, undefined, 'pub4')

    expect(store.gateSubmissionOf('pub4')).toBeNull()
    const part = store.messages[0]!.parts[0] as ToolPart
    expect(part.requiresAction).toBe(true)
    expect(part.status).toBe('pending')
    // Task 3：非后端错误（裸 Error）的原文不上屏 —— 落本地化兜底文案。
    expect(store.noticeCode).toBe('ai.notice.decisionFailed')
    expect(store.notice ?? '').not.toContain('网络中断')
  })

  it('结局帧到达后撤提交在途态', async () => {
    const store = useAiStore()
    armPendingCard(store, pendingPart('pub3'), 'run-3')
    api.confirm.mockResolvedValue(undefined)

    await store.confirm(true, undefined, 'pub3')
    expect(store.gateSubmissionOf('pub3')).not.toBeNull()

    store.handleFrame({
      type: 'confirm_decision', seq: '1', atMs: 1_790_000_000_000,
      toolCallId: 'pub3', name: 'start_export', decision: 'APPROVED', approved: true, status: 'APPROVED'
    } as never)
    expect(store.gateSubmissionOf('pub3')).toBeNull()
  })

  it('换会话（adoptFreshSession）清空提交在途态', () => {
    const store = useAiStore()
    armPendingCard(store, pendingPart('pub6'), 'run-6')
    store.gateSubmissions = { pub6: { decision: 'approved', submittedAt: 1, syncing: false } }

    store.adoptFreshSession()
    expect(store.gateSubmissions).toEqual({})
  })
})
