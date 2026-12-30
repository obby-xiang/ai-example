/**
 * 跨任务 mismatch 409 的前端收口（真实回归最小修复）。
 *
 * 协议事实：后端 `ConfirmGate.settleContextMismatch` 已把 pending 单写者结算为
 * `REJECTED_ARGUMENTS/rejected/TASK_CONTEXT_MISMATCH`，但 409 响应本身不携带终态帧。
 * 前端不得把已结算卡回退为可重试 `pending`，也不得写提交事实/选择同步/通用失败提示；
 * 应把目标段收成只读已结算，复用既有 `reconnectSuspendedRun` 接收续跑流，并只清理本次条目。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'
import type { AiHistoryMessage, ChatMessage, ToolPart } from '@/types/ai'
import type { SseFrame } from '@/types/sse'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

const FORM_A = {
  purpose: 'SELECT_DEFINITIONS',
  fields: [{
    key: 'defCodes', label: '配置项', type: 'multi_select', required: true,
    options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }], defaultValue: []
  }]
}

const FORM_B = {
  purpose: 'SELECT_DEFINITIONS',
  fields: [{
    key: 'defCodes', label: '配置项', type: 'multi_select', required: true,
    options: [{ value: 'B', label: '乙' }, { value: 'C', label: '丙' }], defaultValue: []
  }]
}

function mismatchError(): ApiError {
  return new ApiError('当前任务已切换，请返回原任务后再处理', 409, ErrorCode.TASK_CONTEXT_MISMATCH, {
    code: ErrorCode.TASK_CONTEXT_MISMATCH,
    message: '当前任务已切换，请返回原任务后再处理'
  })
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.chat.mockImplementation(() => new Promise(() => {}))
  api.history.mockResolvedValue({ sessionId: 'sess', count: 0, messages: [] })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.confirm.mockResolvedValue({ accepted: true, duplicate: false })
  api.frontendToolResult.mockResolvedValue({ accepted: true, duplicate: false })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
  })
  frontendTools.executeFrontendTool.mockReset()
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

function toolPart(toolCallId: string, name: string, kind2: 'CONFIRM' | 'FRONTEND'): ToolPart {
  return {
    kind: 'tool',
    seg: 0,
    toolCallId,
    name,
    kind2,
    status: 'pending',
    requiresAction: true,
    args: name === 'generative_form' ? JSON.stringify({ form: FORM_A }) : '{}'
  }
}

function assistantWith(parts: ToolPart[]): ChatMessage {
  return {
    id: 'assistant-run-1',
    role: 'assistant',
    runId: 'run-1',
    content: '',
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: false
  } as ChatMessage
}

function findPart(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | null {
  for (const message of store.messages) {
    for (const part of message.parts) {
      if (part.kind === 'tool' && part.toolCallId === toolCallId) {
        return part
      }
    }
  }
  return null
}

function armGenerativeForms(store: ReturnType<typeof useAiStore>, ids: ['g1'] | ['g1', 'g2']): void {
  store.sessionId = 'sess'
  store.handleFrame({ type: 'start', runId: 'run-1', sessionId: 'sess', seq: '1' })
  store.appendAssistantMessage()
  ids.forEach((id, index) => {
    const seq = String(index + 2)
    const form = id === 'g1' ? FORM_A : FORM_B
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: id,
      name: 'generative_form',
      args: JSON.stringify({ form }),
      timeoutSeconds: 120,
      runId: 'run-1',
      seq
    } as never)
  })
  store.activeRunId = 'run-1'
  store.suspended = true
}

describe('confirm 409 TASK_CONTEXT_MISMATCH：只读已结算并复用既有重连', () => {
  it('不回退 pending、不抛通用失败、清理 gate submission 并精确重连', async () => {
    const store = useAiStore()
    store.sessionId = 'sess'
    store.activeRunId = 'run-1'
    store.suspended = true
    store.messages = [assistantWith([toolPart('c1', 'create_task', 'CONFIRM')])]
    api.confirm.mockRejectedValueOnce(mismatchError())
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)

    await expect(store.confirm(true, undefined, 'c1', undefined, { propagateError: true }))
      .resolves.toBeUndefined()

    const part = findPart(store, 'c1')
    expect(part?.status).toBe('rejected')
    expect(part?.decision).toBe('rejected')
    expect(part?.requiresAction).toBe(false)
    expect(part?.reason).toBeNull()
    expect(store.gateSubmissions['c1']).toBeUndefined()
    expect(store.notice).toBeNull()
    expect(store.noticeCode).toBeNull()
    expect(store.messages).toHaveLength(1)
    expect(store.messages.every((message) => message.errorCard == null && message.code == null)).toBe(true)
    expect(store.suspended).toBe(false)
    expect(reconnect).toHaveBeenCalledTimes(1)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'c1', true, 0)
  })

  it('另有真实待决卡时保留下一张与 suspended', async () => {
    const store = useAiStore()
    store.sessionId = 'sess'
    store.activeRunId = 'run-1'
    store.suspended = true
    store.messages = [assistantWith([
      toolPart('c1', 'create_task', 'CONFIRM'),
      toolPart('c2', 'create_task', 'CONFIRM')
    ])]
    api.confirm.mockRejectedValueOnce(mismatchError())
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)

    await store.confirm(true, undefined, 'c1')

    expect(findPart(store, 'c1')?.status).toBe('rejected')
    expect(findPart(store, 'c1')?.requiresAction).toBe(false)
    const other = findPart(store, 'c2')
    expect(other?.status).toBe('pending')
    expect(other?.requiresAction).toBe(true)
    expect(store.suspended).toBe(true)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'c1', true, 0)
  })

})

describe('GF submit/cancel 409 TASK_CONTEXT_MISMATCH：清理本次表单、不写提交事实、不堵队列', () => {
  it('submit：活动表单已决、下一张补上、无提交值/选择同步/notice 并精确重连', async () => {
    const store = useAiStore()
    armGenerativeForms(store, ['g1', 'g2'])
    api.frontendToolResult.mockRejectedValueOnce(mismatchError())
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)
    const writeSubmitted = vi.spyOn(store, 'writeSubmittedValues')
    const syncSelection = vi.spyOn(store, 'syncSelectionFromAuthoritativeTask').mockResolvedValue(undefined)

    await store.submitGenerativeForm({ defCodes: ['A'] })

    const part = findPart(store, 'g1')
    expect(part?.status).toBe('rejected')
    expect(part?.decision).toBe('rejected')
    expect(part?.requiresAction).toBe(false)
    expect(part?.submittedValues).toBeUndefined()
    expect(writeSubmitted).not.toHaveBeenCalled()
    expect(syncSelection).not.toHaveBeenCalled()
    expect(store.notice).toBeNull()
    expect(store.noticeCode).toBeNull()
    expect(store.activeForm?.toolCallId).toBe('g2')
    expect(store.activeForm?.status).toBe('filling')
    expect(store.activeForm?.error).toBeNull()
    expect(store.queuedForms).toHaveLength(0)
    expect(store.suspended).toBe(true)
    expect(reconnect).toHaveBeenCalledTimes(1)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'g1', true, 0)
  })

  it('submit（无其他待决卡）：清活动表单并清 suspended', async () => {
    const store = useAiStore()
    armGenerativeForms(store, ['g1'])
    api.frontendToolResult.mockRejectedValueOnce(mismatchError())
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)

    await store.submitGenerativeForm({ defCodes: ['A'] })

    expect(findPart(store, 'g1')?.status).toBe('rejected')
    expect(findPart(store, 'g1')?.requiresAction).toBe(false)
    expect(store.activeForm).toBeNull()
    expect(store.notice).toBeNull()
    expect(store.suspended).toBe(false)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'g1', true, 0)
  })

  it('cancel（活动表单）：不复活 filling、无 formCancelFailed、队列继续并精确重连', async () => {
    const store = useAiStore()
    armGenerativeForms(store, ['g1', 'g2'])
    api.frontendToolResult.mockRejectedValueOnce(mismatchError())
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)
    const writeSubmitted = vi.spyOn(store, 'writeSubmittedValues')
    const syncSelection = vi.spyOn(store, 'syncSelectionFromAuthoritativeTask').mockResolvedValue(undefined)

    await store.cancelGenerativeForm()

    const part = findPart(store, 'g1')
    expect(part?.status).toBe('rejected')
    expect(part?.requiresAction).toBe(false)
    expect(part?.reason).toBeNull()
    expect(part?.submittedValues).toBeUndefined()
    expect(writeSubmitted).not.toHaveBeenCalled()
    expect(syncSelection).not.toHaveBeenCalled()
    expect(store.notice).toBeNull()
    expect(store.activeForm?.toolCallId).toBe('g2')
    expect(store.activeForm?.status).toBe('filling')
    expect(store.queuedForms).toHaveLength(0)
    expect(store.suspended).toBe(true)
    expect(reconnect).toHaveBeenCalledTimes(1)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'g1', true, 0)
  })

  it('cancel（排队表单）：不动活动表单、队列清掉该条目、无 formCancelFailed 并精确重连', async () => {
    const store = useAiStore()
    armGenerativeForms(store, ['g1', 'g2'])
    api.frontendToolResult.mockRejectedValueOnce(mismatchError())
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)
    const writeSubmitted = vi.spyOn(store, 'writeSubmittedValues')
    const syncSelection = vi.spyOn(store, 'syncSelectionFromAuthoritativeTask').mockResolvedValue(undefined)

    await store.cancelGenerativeForm('g2')

    expect(findPart(store, 'g2')?.status).toBe('rejected')
    expect(findPart(store, 'g2')?.requiresAction).toBe(false)
    expect(findPart(store, 'g2')?.reason).toBeNull()
    expect(findPart(store, 'g2')?.submittedValues).toBeUndefined()
    expect(writeSubmitted).not.toHaveBeenCalled()
    expect(syncSelection).not.toHaveBeenCalled()
    expect(store.activeForm?.toolCallId).toBe('g1')
    expect(store.activeForm?.status).toBe('filling')
    expect(store.queuedForms).toHaveLength(0)
    expect(store.notice).toBeNull()
    expect(store.suspended).toBe(true)
    expect(reconnect).toHaveBeenCalledTimes(1)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'g2', true, 0)
  })
})

describe('runFrontendTool 执行器崩溃路径：mismatch duplicate 不覆盖已结算段', () => {
  function crashFrame(toolCallId = 'p1'): Extract<SseFrame, { type: 'frontend_tool_request' }> {
    return {
      type: 'frontend_tool_request',
      toolCallId,
      name: 'probe.tool',
      args: '{}',
      timeoutSeconds: 120,
      runId: 'run-1',
      seq: '2'
    }
  }

  function armCrashTool(store: ReturnType<typeof useAiStore>, toolCallId = 'p1'): {
    message: ChatMessage
    frame: Extract<SseFrame, { type: 'frontend_tool_request' }>
  } {
    const message = store.appendAssistantMessage('')
    store.upsertToolPart(message, {
      toolCallId,
      name: 'probe.tool',
      kind2: 'FRONTEND',
      status: 'pending',
      args: '{}',
      requiresAction: true
    })
    return { message, frame: crashFrame(toolCallId) }
  }

  it('crashSubmit 返回 duplicate（TASK_CONTEXT_MISMATCH）：保持 rejected、不写 FRONTEND_EXECUTOR_FAILED、精确重连并清 suspended', async () => {
    vi.stubGlobal('navigator', { ...navigator, locks: new FakeLockManager() })
    frontendTools.executeFrontendTool.mockRejectedValue(new Error('执行器炸了'))
    api.frontendToolResult.mockRejectedValueOnce(mismatchError())
    const store = useAiStore()
    store.sessionId = 'sess'
    store.activeRunId = 'run-1'
    store.suspended = true
    const { message, frame } = armCrashTool(store)
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)

    await expect(store.runFrontendTool(message, frame)).resolves.toBeUndefined()

    const part = findPart(store, 'p1')
    expect(part?.status).toBe('rejected')
    expect(part?.decision).toBe('rejected')
    expect(part?.requiresAction).toBe(false)
    expect(part?.userTextCode).not.toBe('FRONTEND_EXECUTOR_FAILED')
    expect(part?.result ?? '').not.toContain('前端工具执行异常')
    expect(store.notice).toBeNull()
    expect(store.noticeCode).toBeNull()
    expect(store.suspended).toBe(false)
    expect(reconnect).toHaveBeenCalledTimes(1)
    expect(reconnect).toHaveBeenCalledWith('run-1', 'p1', true, 0)
  })

  it('普通崩溃路径保持不变：仍落 failed/FRONTEND_EXECUTOR_FAILED', async () => {
    vi.stubGlobal('navigator', { ...navigator, locks: new FakeLockManager() })
    frontendTools.executeFrontendTool.mockRejectedValue(new Error('执行器炸了'))
    api.frontendToolResult.mockResolvedValueOnce({})
    const store = useAiStore()
    store.sessionId = 'sess'
    store.activeRunId = 'run-1'
    const { message, frame } = armCrashTool(store, 'p2')
    vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)

    await expect(store.runFrontendTool(message, frame)).resolves.toBeUndefined()

    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    const part = findPart(store, 'p2')
    expect(part?.status).toBe('failed')
    expect(part?.userTextCode).toBe('FRONTEND_EXECUTOR_FAILED')
    expect(part?.requiresAction).toBe(false)
  })
})

describe('R3 历史投影：mismatch 首位混合批终态载荷', () => {
  function historyToolParts(messages: ChatMessage[]): ToolPart[] {
    return messages.flatMap((message) => message.parts.filter((part): part is ToolPart => part.kind === 'tool'))
  }

  const mismatchState = {
    status: 'REJECTED_ARGUMENTS',
    outcome: 'rejected',
    code: 'TASK_CONTEXT_MISMATCH',
    transcriptSegmentRequired: false,
    decision: 'rejected'
  }
  const ordinaryState = { status: 'EXECUTED', outcome: 'ok', kind: 'FRONTEND' }
  const pendingState = {
    status: 'PENDING',
    transcriptSegmentRequired: true,
    kind: 'FRONTEND',
    userTextCode: 'TOOL_RESULT_UNCERTAIN'
  }
  const toolResponses = {
    type: 'TOOL' as const,
    text: '',
    toolResponses: [
      { id: 'm-1', name: 'generative_form', responseData: '本次调用未执行' },
      { id: 'o-1', name: 'excel_state', responseData: 'ok' },
      { id: 'p-1', name: 'generative_form', responseData: '等待' }
    ]
  }

  it('mismatch 保留结构化标记并按已失效展示，普通 toolCallId 恰好一张卡，正文顺序不变', () => {
    const store = useAiStore()
    const authoritative: AiHistoryMessage[] = [
      {
        type: 'ASSISTANT',
        text: '前文',
        toolCalls: [
          { id: 'm-1', name: 'generative_form', arguments: '{}' },
          { id: 'o-1', name: 'excel_state', arguments: '{}' },
          { id: 'p-1', name: 'generative_form', arguments: '{}' }
        ],
        toolCallStates: { 'm-1': mismatchState, 'o-1': ordinaryState, 'p-1': pendingState }
      },
      toolResponses,
      { type: 'ASSISTANT', text: '最终回答' }
    ]

    const built = store.buildHistoryMessages(authoritative)
    const cards = historyToolParts(built)

    expect(cards.map((part) => part.toolCallId)).toEqual(['m-1', 'o-1', 'p-1'])
    const mismatchCard = cards.find((part) => part.toolCallId === 'm-1')
    expect(mismatchCard?.userTextCode).toBe('TASK_CONTEXT_MISMATCH')
    expect(mismatchCard?.status).toBe('rejected')
    expect(cards.filter((part) => part.toolCallId === 'm-1')).toHaveLength(1)
    expect(cards.filter((part) => part.toolCallId === 'o-1')).toHaveLength(1)
    expect(cards.filter((part) => part.toolCallId === 'p-1')).toHaveLength(1)
    expect(built.flatMap((message) => message.parts
      .filter((part) => part.kind === 'text')
      .map((part) => (part as { text?: string }).text ?? ''))).toEqual(['前文', '最终回答'])

    // 旧后端重复 assistant 载荷在本前端会渲染两张同 toolCallId 卡（证明未依赖前端去重）。
    const legacyDuplicate: AiHistoryMessage[] = [
      {
        type: 'ASSISTANT',
        text: '',
        toolCalls: [
          { id: 'm-1', name: 'generative_form', arguments: '{}' },
          { id: 'o-1', name: 'excel_state', arguments: '{}' },
          { id: 'p-1', name: 'generative_form', arguments: '{}' }
        ],
        toolCallStates: { 'm-1': mismatchState, 'o-1': ordinaryState, 'p-1': pendingState }
      },
      {
        type: 'ASSISTANT',
        text: '',
        toolCalls: [
          { id: 'o-1', name: 'excel_state', arguments: '{}' },
          { id: 'p-1', name: 'generative_form', arguments: '{}' }
        ],
        toolCallStates: { 'o-1': ordinaryState, 'p-1': pendingState }
      },
      { type: 'ASSISTANT', text: '最终回答' }
    ]
    const legacyCards = historyToolParts(store.buildHistoryMessages(legacyDuplicate))
    expect(legacyCards.filter((part) => part.toolCallId === 'm-1')).toHaveLength(1)
    expect(legacyCards.filter((part) => part.toolCallId === 'o-1')).toHaveLength(2)
    expect(legacyCards.filter((part) => part.toolCallId === 'p-1')).toHaveLength(2)
  })
})

describe('无待决卡时 cleared suspended 后由 done 正常收口', () => {
  it('confirm mismatch 后无其他待决卡：suspended 清除，done 帧封口', async () => {
    const store = useAiStore()
    store.sessionId = 'sess'
    store.activeRunId = 'run-1'
    store.suspended = true
    store.messages = [assistantWith([toolPart('c1', 'create_task', 'CONFIRM')])]
    api.confirm.mockRejectedValueOnce(mismatchError())
    vi.spyOn(store, 'reconnectSuspendedRun').mockResolvedValue(undefined)

    await store.confirm(true, undefined, 'c1')
    expect(store.suspended).toBe(false)
    expect(store.pendingToolCall).toBeNull()

    store.handleFrame({ type: 'done', runId: 'run-1', seq: '9' } as never)
    expect(store.suspended).toBe(false)
    expect(store.messages[0]?.done).toBe(true)
  })
})
