import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from './d21-wire-store-fixture'
import { streamConversationEvents } from '@/api/sse'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ConversationDelta, ConversationSnapshot } from '@/types/sse'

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
  createSession: vi.fn(),
  reattachRun: vi.fn()
}))

const executeFrontendToolMock = vi.hoisted(() => vi.fn())

vi.mock('@/api/ai', () => ({aiApi: api}))

vi.mock('@/utils/frontend-tools', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/frontend-tools')>()
  return {...actual, executeFrontendTool: executeFrontendToolMock}
})

vi.mock('@/router', () => ({
  default: {push: async () => undefined},
  ROUTE_NAMES: new Proxy({}, {get: (_target, key) => String(key)})
}))

function snapshot(overrides: Partial<ConversationSnapshot> = {}): ConversationSnapshot {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    coveredSeq: 5,
    activeRunId: 'run-1',
    runStatus: 'RUNNING',
    messages: [{
      messageId: 'assistant-run-1',
      role: 'ASSISTANT',
      status: 'STREAMING',
      parts: [{partId: 'p-1', kind: 'text', payload: 'A', open: true, closed: false}],
      metadata: {}
    }],
    pendingCards: [],
    ...overrides
  }
}

function toolDelta(overrides: Partial<ConversationDelta> = {}): ConversationDelta {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'frontend_tool_request',
    payload: {
      toolCallId: 'ft-1',
      name: 'ui_highlight',
      args: '{"target":"x"}',
      kind: 'FRONTEND',
      timeoutSeconds: 30
    },
    ...overrides,
    ...(overrides.payload !== undefined ? {payload: overrides.payload} : {})
  }
}

function partDelta(overrides: Partial<ConversationDelta> = {}): ConversationDelta {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'part_delta',
    payload: {content: 'B', role: 'ASSISTANT', partKind: 'text'},
    messageId: 'assistant-run-1',
    partId: 'p-1',
    open: true,
    closed: false,
    replay: 'delta',
    ...overrides
  }
}

function textOf(store: ReturnType<typeof useAiStore>): string {
  const part = store.messages[0]?.parts.find((item) => item.partId === 'p-1')
  return part && (part.kind === 'text' || part.kind === 'reasoning') ? part.text : ''
}

async function flush(): Promise<void> {
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  executeFrontendToolMock.mockReset()
  executeFrontendToolMock.mockResolvedValue({
    outcome: 'ok',
    availability: 'available',
    result: '{"ok":true}'
  })
  installIdentityFixture({sessionId: '7001'})
  api.sessionStatus.mockResolvedValue('ALIVE')
  api.conversationFeedback.mockResolvedValue({})
  api.conversationSnapshot.mockResolvedValue(snapshot())
  api.conversationEvents.mockResolvedValue({status: 'OK', events: [], highSeq: 5, lowSeq: 1})
  api.conversationStream.mockImplementation(async () => ({terminal: false, reconnects: 0, finalizing: false}))
  api.getContext.mockResolvedValue({
    sessionId: '7001', model: null, turnNo: 0, measuredAtMs: null, limitTokens: null,
    usedTokens: 0, percent: null, source: 'none', estimated: false,
    compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
  })
  api.confirm.mockResolvedValue({outcome: 'APPROVED'})
  api.frontendToolResult.mockResolvedValue({accepted: true, duplicate: false, status: 'FRONTEND_RESULT'})
  api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-1', toolCallId: 'ft-1'})
  for (const fn of [api.history, api.runsCurrent, api.uiSnapshot, api.reissueFrontendToolRequests, api.reattachRun]) {
    fn.mockImplementation(() => new Promise(() => undefined))
  }
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('时序1：/stream 必须有传输 archive→live 边界（X-High-Seq / start 控制帧）', () => {
  it('SSE 先归档后实时：归档段零执行/零claim/零结果POST，追平后实时段恰好一次', async () => {
    api.conversationStream.mockImplementation((sid, handlers, options) =>
      streamConversationEvents(sid, handlers, options))
    const encoder = new TextEncoder()
    let controller: ReadableStreamDefaultController<Uint8Array> | null = null
    let calls = 0
    const fetchMock = vi.fn().mockImplementation(() => {
      calls += 1
      if (calls === 1) {
        const body = new ReadableStream<Uint8Array>({
          start(inner) {
            controller = inner
          }
        })
        return Promise.resolve(new Response(body, {
          status: 200,
          headers: {
            'content-type': 'text/event-stream',
            'X-High-Seq': '6'
          }
        }))
      }
      const idle = new ReadableStream<Uint8Array>({start() {}})
      return Promise.resolve(new Response(idle, {
        status: 200,
        headers: {'content-type': 'text/event-stream', 'X-High-Seq': '6'}
      }))
    })
    vi.stubGlobal('fetch', fetchMock)
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    await vi.waitFor(() => expect(controller).not.toBeNull())

    controller!.enqueue(encoder.encode(`data: ${JSON.stringify(toolDelta({eventSeq: 6}))}\n\n`))
    await vi.waitFor(() => expect(store.conversationCursor).toBe('6'))
    expect(executeFrontendToolMock).not.toHaveBeenCalled()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(store.messages.some((message) => message.parts.some(
      (part) => part.kind === 'tool' && part.toolCallId === 'ft-1'
    ))).toBe(true)

    controller!.enqueue(encoder.encode(`data: ${JSON.stringify(toolDelta({
      eventSeq: 7,
      payload: {toolCallId: 'live-1', name: 'ui_highlight', args: '{"target":"y"}', kind: 'FRONTEND', timeoutSeconds: 30}
    }))}\n\n`))
    await vi.waitFor(() => expect(executeFrontendToolMock).toHaveBeenCalledTimes(1))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({toolCallId: 'live-1'})
    controller!.enqueue(encoder.encode(`data: ${JSON.stringify({
      tabId: null, conversationId: '7001', version: 1, eventSeq: 8, runId: 'run-1', kind: 'terminal', payload: {status: 'DONE'}
    })}\n\n`))
    controller!.close()
  })

  it('无 X-High-Seq 头时可用 start 控制帧 highSeq 建立边界；缺失元数据时归档 fail-closed', async () => {
    const encoder = new TextEncoder()
    const makeStream = (lines: string[]) => new ReadableStream<Uint8Array>({
      start(c) {
        for (const line of lines) {
          c.enqueue(encoder.encode(line))
        }
        c.close()
      }
    })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(makeStream([
      `data: ${JSON.stringify({tabId: null, conversationId: '7001', version: 1, kind: 'start', payload: {highSeq: 6}})}\n\n`,
      `data: ${JSON.stringify(partDelta({eventSeq: 6, payload: {content: 'B'}}))}\n\n`,
      `data: ${JSON.stringify(partDelta({eventSeq: 7, payload: {content: 'C'}}))}\n\n`,
      `data: ${JSON.stringify({
        tabId: null, conversationId: '7001', version: 1, eventSeq: 8, runId: 'run-1', kind: 'terminal', payload: {status: 'DONE'}
      })}\n\n`
    ]), {status: 200, headers: {'content-type': 'text/event-stream'}})))
    const seen: Array<{seq: string; source?: string}> = []
    await streamConversationEvents('7001', {
      onDelta: (item, context) => {
        seen.push({seq: String(item.eventSeq), source: context?.source})
        return true
      }
    }, {cursor: '5', reconnectDelayMs: () => 0, sleep: async () => undefined})
    expect(seen).toEqual([
      {seq: '6', source: 'archive'},
      {seq: '7', source: 'live'},
      {seq: '8', source: 'live'}
    ])

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(makeStream([
      `data: ${JSON.stringify(partDelta({eventSeq: 6, payload: {content: 'B'}}))}\n\n`,
      `data: ${JSON.stringify({
        tabId: null, conversationId: '7001', version: 1, eventSeq: 7, runId: 'run-1', kind: 'terminal', payload: {status: 'DONE'}
      })}\n\n`
    ]), {status: 200, headers: {'content-type': 'text/event-stream'}})))
    const fallback: Array<string | undefined> = []
    await streamConversationEvents('7001', {
      onDelta: (_item, context) => {
        fallback.push(context?.source)
        return true
      }
    }, {cursor: '5', reconnectDelayMs: () => 0, sleep: async () => undefined})
    expect(fallback).toEqual(['archive', 'archive'])
  })

  it('gap 缓冲保留原 archive 来源：重放归档 frontend_tool_request 仍零执行', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    api.conversationSnapshot.mockResolvedValueOnce(snapshot({coveredSeq: 6}))
    const archived = toolDelta({eventSeq: 7})
    expect(store.applyConversationDelta(archived, 'archive')).toBe(false)
    await vi.waitFor(() => expect(store.conversationResnapshotting).toBe(false))
    await flush()
    expect(store.conversationCursor).toBe('7')
    expect(store.messages.some((message) => message.parts.some(
      (part) => part.kind === 'tool' && part.toolCallId === 'ft-1'
    ))).toBe(true)
    expect(executeFrontendToolMock).not.toHaveBeenCalled()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})

describe('时序2：相同 Snapshot 仅在 cursor==coveredSeq 且 part 未闭合时 reset 临时 buffer', () => {
  it('cursor 已推进的未闭合 part：相同 Snapshot 不得清掉已应用 suffix', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(store.applyConversationDelta(partDelta({eventSeq: 6, payload: {content: 'B'}}))).toBe(true)
    expect(store.conversationCursor).toBe('6')
    expect(textOf(store)).toBe('AB')
    // 相同 Snapshot 连续返回（coveredSeq 仍 5 < cursor 6）
    expect(store.applyConversationDelta(partDelta({eventSeq: 8, payload: {content: 'C'}}))).toBe(false)
    await vi.waitFor(() => expect(store.manualRecovery?.reason).toBe('load'))
    expect(store.conversationCursor).toBe('6')
    expect(textOf(store)).toBe('AB')
  })

  it('已 closed 的 part：相同 Snapshot 不得清空展示文本', async () => {
    const store = useAiStore()
    expect(await store.loadHistory()).toBe(true)
    expect(store.applyConversationDelta(partDelta({
      eventSeq: 6,
      open: false,
      closed: true,
      payload: {content: 'B'}
    }))).toBe(true)
    expect(store.conversationCursor).toBe('6')
    expect(textOf(store)).toBe('AB')
    const part = store.messages[0]?.parts.find((item) => item.partId === 'p-1')
    expect(part && (part.kind === 'text' || part.kind === 'reasoning') ? part.streaming : null).toBe(false)
    expect(store.applyConversationDelta(partDelta({eventSeq: 8, payload: {content: 'C'}}))).toBe(false)
    await vi.waitFor(() => expect(store.manualRecovery?.reason).toBe('load'))
    expect(textOf(store)).toBe('AB')
  })
})
