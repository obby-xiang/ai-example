import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from './d21-wire-store-fixture'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ConversationDelta, ConversationSnapshot } from '@/types/sse'
import type { ToolPart } from '@/types/ai'

const api = vi.hoisted(() => ({
  sessionStatus: vi.fn(),
  conversationSnapshot: vi.fn(),
  conversationEvents: vi.fn(),
  conversationFeedback: vi.fn(),
  conversationStream: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolClaim: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  feedbackSubmit: vi.fn(),
  getContext: vi.fn(),
  tenantUsers: vi.fn(),
  createSession: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: {push: async () => undefined},
  ROUTE_NAMES: new Proxy({}, {get: (_target, key) => String(key)})
}))

const TURN = 'turn-track-b'

function snapshot(overrides: Partial<ConversationSnapshot> = {}): ConversationSnapshot {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    coveredSeq: 5,
    activeRunId: 'run-1',
    runStatus: 'RUNNING',
    messages: [],
    pendingCards: [],
    ...overrides
  }
}

function toolView(overrides: Record<string, unknown> = {}) {
  return {
    messageId: `${TURN}:m2`,
    role: 'ASSISTANT',
    status: 'CLOSED',
    parts: [toolCallPart('model-call-1', 'list_tasks')],
    metadata: {
      toolCallStates: {
        'model-call-1': {name: 'list_tasks', kind: 'BACKEND', status: 'EXECUTED'}
      }
    },
    ...overrides
  }
}

function toolCallPart(modelId: string, name: string, partId = `${TURN}:m2:tool:1`) {
  return {
    partId,
    kind: 'tool_call',
    payload: JSON.stringify({id: modelId, toolCallId: modelId, type: 'function', name, arguments: '{}'}),
    open: false,
    closed: true
  }
}

function toolResultPart(modelId: string, name: string, result: string,
                        partId = `${TURN}:m2:tool:1`) {
  return {
    partId,
    kind: 'tool_result',
    payload: JSON.stringify({id: modelId, toolCallId: modelId, name, responseData: result}),
    open: false,
    closed: true
  }
}

function delta(overrides: Partial<ConversationDelta> = {}): ConversationDelta {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'tool_result',
    payload: {
      role: 'ASSISTANT',
      partKind: 'tool',
      toolKind: 'BACKEND',
      toolCallId: 'model-call-1',
      name: 'list_tasks',
      status: 'EXECUTED',
      outcome: 'ok',
      result: '结果一'
    },
    messageId: `${TURN}:m2:r`,
    partId: `${TURN}:m2:tool:1`,
    open: false,
    closed: true,
    replay: 'delta',
    ...overrides
  }
}

function toolPartsOf(store: ReturnType<typeof useAiStore>): ToolPart[] {
  return store.messages.flatMap(
    (message) => message.parts.filter((part): part is ToolPart => part.kind === 'tool')
  )
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  installIdentityFixture({sessionId: '7001'})
  api.sessionStatus.mockResolvedValue('ALIVE')
  api.conversationFeedback.mockResolvedValue({})
  api.conversationStream.mockResolvedValue({terminal: false, reconnects: 0, finalizing: false})
  api.conversationEvents.mockResolvedValue({status: 'OK', events: [], highSeq: 0, lowSeq: 1})
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('轨道 B canonical 工具身份（前端）', () => {
  it('快照转换使用服务端 messageId/partId，模型 toolCallId 仅来自 payload，无 tool_result: 前缀', () => {
    const store = useAiStore()
    const raw = snapshot({
      activeRunId: null,
      runStatus: 'IDLE',
      version: 2,
      coveredSeq: 10,
      messages: [
        {
          messageId: `${TURN}:m1`,
          role: 'USER',
          status: 'CLOSED',
          parts: [{partId: `${TURN}:m1:text`, kind: 'text', payload: '问题', open: false, closed: true}],
          metadata: {}
        },
        toolView() as never,
        {
          messageId: `${TURN}:m2:r`,
          role: 'TOOL',
          status: 'CLOSED',
          parts: [toolResultPart('model-call-1', 'list_tasks', '结果一')],
          metadata: {}
        } as never
      ]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    const assistant = store.messages.find((message) => message.messageId === `${TURN}:m2`)
    const result = store.messages.find((message) => message.messageId === `${TURN}:m2:r`)
    expect(assistant).toBeDefined()
    expect(result).toBeDefined()
    const callPart = assistant?.parts.find((part): part is ToolPart => part.kind === 'tool')
    const resultPart = result?.parts.find((part): part is ToolPart => part.kind === 'tool')
    expect(callPart).toMatchObject({
      partId: `${TURN}:m2:tool:1`,
      toolCallId: 'model-call-1',
      name: 'list_tasks',
      args: '{}'
    })
    expect(resultPart).toMatchObject({
      partId: `${TURN}:m2:tool:1`,
      toolCallId: 'model-call-1',
      name: 'list_tasks',
      result: '结果一'
    })
    expect(toolPartsOf(store).every((part) => !part.partId?.startsWith('tool_result:'))).toBe(true)
  })

  it('H10：B1 已闭合工具 + 同 run 活跃 Delta 按服务端 partId 合并，合并键不是模型 id', () => {
    const store = useAiStore()
    expect(store.applyConversationSnapshot(snapshot({
      messages: [
        toolView() as never,
        {
          messageId: `${TURN}:m2:r`,
          role: 'TOOL',
          status: 'CLOSED',
          parts: [toolResultPart('model-call-1', 'list_tasks', '结果一')],
          metadata: {}
        } as never
      ]
    }))).toBe(true)
    const beforeResult = store.messages.find((message) => message.messageId === `${TURN}:m2:r`)
    expect(beforeResult).toBeDefined()

    expect(store.applyConversationDelta(delta({eventSeq: 6}))).toBe(true)
    expect(store.messages.filter((message) => message.messageId === `${TURN}:m2:r`)).toHaveLength(1)
    const resultParts = toolPartsOf(store).filter((part) => part.partId === `${TURN}:m2:tool:1`)
    expect(resultParts).toHaveLength(2)
    expect(store.messages.find((message) => message.messageId === `${TURN}:m2:r`)
      ?.parts.find((part): part is ToolPart => part.kind === 'tool')).toMatchObject({
      partId: `${TURN}:m2:tool:1`,
      toolCallId: 'model-call-1',
      result: '结果一'
    })
    expect(store.messages.find((message) => message.messageId === `${TURN}:m2`)
      ?.parts.find((part): part is ToolPart => part.kind === 'tool')).toMatchObject({
      partId: `${TURN}:m2:tool:1`,
      toolCallId: 'model-call-1'
    })
    expect(toolPartsOf(store).every((part) => !part.partId?.startsWith('tool_result:'))).toBe(true)
  })

  it('多 assistant 工具调用按各自 payload 模型 id 对齐，不复用其他消息 metadata', () => {
    const store = useAiStore()
    const raw = snapshot({
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [
        {
          messageId: `${TURN}:m2`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [toolCallPart('model-call-1', 'list_tasks', `${TURN}:m2:tool:1`)],
          metadata: {
            toolCallStates: {
              'model-call-1': {name: 'list_tasks', kind: 'CONFIRM', status: 'PENDING'}
            }
          }
        } as never,
        {
          messageId: `${TURN}:m3`,
          role: 'ASSISTANT',
          status: 'CLOSED',
          parts: [toolCallPart('model-call-2', 'read_file', `${TURN}:m3:tool:1`)],
          metadata: {}
        } as never
      ]
    })
    expect(store.applyConversationSnapshot(raw)).toBe(true)

    const m2 = store.messages.find((message) => message.messageId === `${TURN}:m2`)
    const m3 = store.messages.find((message) => message.messageId === `${TURN}:m3`)
    const m2Tool = m2?.parts.find((part): part is ToolPart => part.kind === 'tool')
    const m3Tool = m3?.parts.find((part): part is ToolPart => part.kind === 'tool')
    expect(m2Tool).toMatchObject({
      partId: `${TURN}:m2:tool:1`,
      toolCallId: 'model-call-1',
      name: 'list_tasks',
      kind2: 'CONFIRM',
      status: 'pending'
    })
    expect(m3Tool).toMatchObject({
      partId: `${TURN}:m3:tool:1`,
      toolCallId: 'model-call-2',
      name: 'read_file'
    })
    expect(m3Tool?.kind2).toBe('UNKNOWN')
  })

  it('frontend_tool_result Delta 以 resultMessageId/共享 partId 合并到独立工具消息宿主', () => {
    const store = useAiStore()
    expect(store.applyConversationSnapshot(snapshot({
      messages: [toolView({
        metadata: {
          toolCallStates: {
            'model-call-1': {name: 'ui_highlight', kind: 'FRONTEND', status: 'PENDING'}
          }
        }
      }) as never]
    }))).toBe(true)

    const frontendDelta = delta({
      eventSeq: 6,
      kind: 'frontend_tool_result',
      messageId: `${TURN}:m2:r`,
      partId: `${TURN}:m2:tool:1`,
      payload: {
        role: 'ASSISTANT',
        partKind: 'tool',
        toolKind: 'FRONTEND',
        toolCallId: 'model-call-1',
        name: 'ui_highlight',
        status: 'FRONTEND_RESULT',
        outcome: 'ok',
        result: '{"ok":true}'
      }
    })
    expect(store.applyConversationDelta(frontendDelta)).toBe(true)

    const resultHost = store.messages.find((message) => message.messageId === `${TURN}:m2:r`)
    expect(resultHost).toBeDefined()
    expect(resultHost?.parts.find((part): part is ToolPart => part.kind === 'tool')).toMatchObject({
      partId: `${TURN}:m2:tool:1`,
      toolCallId: 'model-call-1',
      kind2: 'FRONTEND',
      status: 'succeeded',
      result: '{"ok":true}'
    })
    expect(store.messages.filter((message) => message.messageId === `${TURN}:m2:r`)).toHaveLength(1)
    expect(toolPartsOf(store).every((part) => !part.partId?.startsWith('tool_result:'))).toBe(true)
  })
})
