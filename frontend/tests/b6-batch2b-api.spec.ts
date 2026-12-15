import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, http } from '@/api/http'
import {
  aiApi,
  conversationEvents,
  conversationFeedback,
  conversationSnapshot,
  feedbackSubmit
} from '@/api/ai'
import { parseConversationDeltaPayload, streamConversationEvents } from '@/api/sse'
import { toConversationDelta, toConversationSnapshot } from '@/types/sse'

const encoder = new TextEncoder()

function byteStream(chunks: Uint8Array[]): ReadableStream<Uint8Array> {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      chunks.forEach((chunk) => controller.enqueue(chunk))
      controller.close()
    }
  })
}

function sseResponse(lines: string[], init: ResponseInit = {}): Response {
  const bytes = encoder.encode(lines.join(''))
  const split = Math.max(1, Math.floor(bytes.length / 2))
  const headers = new Headers(init.headers)
  headers.set('content-type', 'text/event-stream')
  return new Response(byteStream([bytes.slice(0, split), bytes.slice(split)]), {
    status: init.status ?? 200,
    headers
  })
}

function delta(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    tabId: null,
    conversationId: 'c-1',
    version: 1,
    eventSeq: 6,
    runId: 'run-1',
    kind: 'part_delta',
    payload: {content: '你好', role: 'ASSISTANT', partKind: 'text'},
    messageId: 'assistant-run-1',
    partId: 'p-1',
    open: true,
    closed: false,
    replay: 'delta',
    ...overrides
  }
}

describe('B6 Batch2B 会话 wire 校验', () => {
  it('Snapshot 必填字段缺失一律拒绝，合法快照保留字段', () => {
    expect(toConversationSnapshot({conversationId: 'c-1', version: 1})).toBeNull()
    const snapshot = toConversationSnapshot({
      tabId: null,
      conversationId: 'c-1',
      version: 2,
      coveredSeq: 7,
      activeRunId: 'run-1',
      runStatus: 'RUNNING',
      messages: [
        {
          messageId: 'assistant-run-1',
          role: 'ASSISTANT',
          status: 'STREAMING',
          parts: [{partId: 'p-1', kind: 'text', payload: 'hi', open: true, closed: false}],
          metadata: {}
        }
      ],
      pendingCards: []
    })
    expect(snapshot).not.toBeNull()
    expect(snapshot?.conversationId).toBe('c-1')
    expect(snapshot?.tabId).toBeNull()
  })

  it('实际 conversationSnapshot API 入口接受 tabId:null 并拒绝缺失/非 null tabId', async () => {
    const base = {
      tabId: null as null | string | number | Record<string, unknown>,
      conversationId: 'c-api',
      version: 1,
      coveredSeq: 3,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [],
      pendingCards: []
    }
    const getSpy = vi.spyOn(http, 'get')
    getSpy.mockResolvedValueOnce({data: base} as never)
    await expect(conversationSnapshot('c-api')).resolves.toMatchObject({
      tabId: null,
      conversationId: 'c-api',
      version: 1
    })

    const badValues: Array<{label: string; mutate: (value: Record<string, unknown>) => void}> = [
      {label: '缺失', mutate: (value) => { delete value.tabId }},
      {label: '字符串', mutate: (value) => { value.tabId = 'tab-1' }},
      {label: '数字', mutate: (value) => { value.tabId = 1 }},
      {label: '对象', mutate: (value) => { value.tabId = {} }}
    ]
    for (const item of badValues) {
      const raw = {...base}
      item.mutate(raw)
      getSpy.mockResolvedValueOnce({data: raw} as never)
      await expect(conversationSnapshot('c-api'), item.label).rejects.toMatchObject({
        code: 'INVALID_CONVERSATION_SNAPSHOT'
      })
    }
  })

  it('工具 part 空串 payload 被接受，缺失或 null payload 仍被拒绝', () => {
    const toolSnapshot = (part: Record<string, unknown>) => ({
      tabId: null,
      conversationId: 'c-1',
      version: 2,
      coveredSeq: 7,
      activeRunId: 'run-1',
      runStatus: 'RUNNING',
      messages: [{
        messageId: 'assistant-run-1',
        role: 'ASSISTANT',
        status: 'STREAMING',
        parts: [{
          partId: 'call-stub-1',
          kind: 'tool',
          open: true,
          closed: false,
          ...part
        }],
        metadata: {}
      }],
      pendingCards: []
    })

    const accepted = toConversationSnapshot(toolSnapshot({payload: ''}))
    expect(accepted).not.toBeNull()
    expect(accepted?.messages[0].parts[0].payload).toBe('')
    expect(toConversationSnapshot(toolSnapshot({}))).toBeNull()
    expect(toConversationSnapshot(toolSnapshot({payload: null}))).toBeNull()
  })

  it('消息/part 帧缺少 replay/messageId/partId/open/closed 时拒绝，不推断默认值', () => {
    expect(toConversationDelta(delta({replay: undefined}))).toBeNull()
    expect(toConversationDelta(delta({messageId: undefined}))).toBeNull()
    expect(toConversationDelta(delta({partId: undefined}))).toBeNull()
    expect(toConversationDelta(delta({open: undefined}))).toBeNull()
    expect(toConversationDelta(delta({closed: undefined}))).toBeNull()
    expect(toConversationDelta(delta({replay: 'bad'}))).toBeNull()
    expect(toConversationDelta(delta())).not.toBeNull()
    // 无消息/part 语义的帧不携带这些字段也合法
    expect(toConversationDelta({
      tabId: null,
      conversationId: 'c-1',
      version: 1,
      eventSeq: 8,
      runId: 'run-1',
      kind: 'terminal',
      payload: {status: 'DONE'}
    })).not.toBeNull()
  })
})

describe('B6 Batch2B 只读 API 客户端', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('snapshot/events/feedback 走会话级只读路径与编码参数', async () => {
    const snapshotBody = {
      tabId: null,
      conversationId: 'c 1',
      version: 1,
      coveredSeq: 5,
      activeRunId: null,
      runStatus: 'IDLE',
      messages: [],
      pendingCards: []
    }
    const getSpy = vi.spyOn(http, 'get')
    getSpy.mockResolvedValueOnce({data: snapshotBody} as never)

    const snapshot = await conversationSnapshot('c 1')
    expect(getSpy.mock.calls.at(-1)?.[0]).toBe('/ai/conversations/c%201/snapshot')
    expect(snapshot.conversationId).toBe('c 1')
    expect(snapshot.tabId).toBeNull()
    expect(snapshot.version).toBe(1)

    const page = {
      status: 'OK',
      events: [delta({conversationId: 'c 1'})],
      highSeq: 6,
      lowSeq: 1
    }
    getSpy.mockResolvedValueOnce({data: page} as never)
    const replay = await conversationEvents('c 1', '5', {limit: 50})
    expect(getSpy.mock.calls.at(-1)?.[0]).toBe('/ai/conversations/c%201/events?cursor=5&limit=50')
    expect(replay.status).toBe('OK')
    expect(replay.events).toHaveLength(1)

    getSpy.mockResolvedValueOnce({data: {'assistant-run-1': 1, 'm-2': -1, ignored: 0}} as never)
    const feedback = await conversationFeedback('c 1')
    expect(getSpy.mock.calls.at(-1)?.[0]).toBe('/ai/conversations/c%201/feedback')
    expect(feedback).toEqual({'assistant-run-1': 1, 'm-2': -1})
  })

  it('feedbackSubmit 不带 excerpt，统一为 messageId/rating/reasonCode', async () => {
    const postSpy = vi.spyOn(http, 'post').mockResolvedValueOnce({data: {saved: true, cancelled: false}} as never)
    await feedbackSubmit({messageId: 'm-1', sessionId: 'c-1', rating: 1, reasonCode: 'helpful'})
    expect(postSpy.mock.calls[0]?.[0]).toBe('/ai/feedback')
    expect(postSpy.mock.calls[0]?.[1]).toEqual({
      messageId: 'm-1',
      sessionId: 'c-1',
      rating: 1,
      reasonCode: 'helpful'
    })
    const body = postSpy.mock.calls[0]?.[1] as Record<string, unknown>
    expect(body).not.toHaveProperty('excerpt')
    expect(typeof aiApi.conversationSnapshot).toBe('function')
    expect(typeof aiApi.conversationEvents).toBe('function')
    expect(typeof aiApi.conversationFeedback).toBe('function')
  })
})

describe('B6 Batch2B 会话事件流', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('按 UTF-8 流式解码合法 Delta 并随终态收流', async () => {
    const terminal = {
      tabId: null,
      conversationId: 'c-1',
      version: 1,
      eventSeq: 7,
      runId: 'run-1',
      kind: 'terminal',
      payload: {status: 'DONE'}
    }
    const fetchMock = vi.fn().mockResolvedValue(sseResponse([
      `data: ${JSON.stringify(delta())}\n\n`,
      `data: ${JSON.stringify(terminal)}\n\n`
    ]))
    vi.stubGlobal('fetch', fetchMock)
    const seen: unknown[] = []
    const info = await streamConversationEvents('c-1', {
      onDelta: (item) => {
        seen.push(item)
        return true
      }
    }, {cursor: '5', reconnectDelayMs: () => 0, sleep: async () => undefined})

    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
    expect(url).toBe('/api/ai/conversations/c-1/stream?cursor=5')
    expect((init.headers as Record<string, string>).Accept).toBe('text/event-stream')
    expect(seen).toHaveLength(2)
    expect((seen[0] as {payload: {content: string}}).payload.content).toBe('你好')
    expect(info.terminal).toBe(true)
    expect(parseConversationDeltaPayload(JSON.stringify(delta()))?.eventSeq).toBe(6)
  })

  it('非终态 EOF 触发 resnapshot 而不是在本流盲目重连，且不调用 onReconnect', async () => {
    const first = delta({eventSeq: 6})
    const firstResponse = sseResponse([`data: ${JSON.stringify(first)}\n\n`])
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(firstResponse)
      .mockImplementation(() => Promise.resolve(sseResponse([])))
    vi.stubGlobal('fetch', fetchMock)
    const reconnects: number[] = []
    const resnapshotReasons: string[] = []
    const cursors: string[] = []
    const info = await streamConversationEvents('c-1', {
      onDelta: (item) => {
        cursors.push(String(item.eventSeq))
        return true
      },
      onReconnect: (attempt) => reconnects.push(attempt),
      onResnapshotRequired: (reason) => resnapshotReasons.push(reason)
    }, {cursor: '5', maxReconnects: 3, reconnectDelayMs: () => 0, sleep: async () => undefined})

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(reconnects).toEqual([])
    expect(cursors).toEqual(['6'])
    expect(resnapshotReasons).toEqual(['STREAM_EOF'])
    expect(info.reconnects).toBe(0)
    expect(info.terminal).toBe(false)
    expect(info.code).toBe('STREAM_EOF')
  })

  it('跨代次回放：version1/runR1 cursor=N-1 → 旧terminal N → 新run N+1 不提前收口，非终态 EOF 触发 resnapshot 且带预期参数', async () => {
    const oldTerminal = {
      tabId: null,
      conversationId: 'c-1',
      version: 1,
      eventSeq: 6,
      runId: 'run-1',
      kind: 'terminal',
      payload: {outcome: 'DONE'}
    }
    const newRun = delta({
      version: 2,
      eventSeq: 7,
      runId: 'run-2',
      messageId: 'assistant-run-2',
      partId: 'p-2',
      payload: {content: '新', role: 'ASSISTANT', partKind: 'text'}
    })
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(sseResponse([
        `data: ${JSON.stringify(oldTerminal)}\n\n`,
        `data: ${JSON.stringify(newRun)}\n\n`
      ], {headers: {'X-High-Seq': '7'}}))
      .mockImplementation(() => Promise.resolve(sseResponse([])))
    vi.stubGlobal('fetch', fetchMock)
    const seen: string[] = []
    const resnapshotReasons: string[] = []
    const info = await streamConversationEvents('c-1', {
      onDelta: (item) => {
        seen.push(String(item.eventSeq))
        return true
      },
      onResnapshotRequired: (reason) => resnapshotReasons.push(reason)
    }, {
      cursor: '5',
      expectedVersion: 1,
      expectedRunId: 'run-1',
      reconnectDelayMs: () => 0,
      sleep: async () => undefined
    })

    expect(seen).toEqual(['6', '7'])
    expect(info.terminal).toBe(false)
    expect(info.code).toBe('STREAM_EOF')
    expect(resnapshotReasons).toEqual(['STREAM_EOF'])
    expect(fetchMock).toHaveBeenCalledTimes(1)
    const firstUrl = String(fetchMock.mock.calls[0]?.[0])
    expect(firstUrl).toContain('cursor=5')
    expect(firstUrl).toContain('expectedVersion=1')
    expect(firstUrl).toContain('expectedRunId=run-1')
  })

  it.each(['VERSION_MISMATCH', 'RUN_SWITCH'] as const)(
    '503 %s 首次即触发 resnapshot，不按 Retry-After 重试旧 version/cursor',
    async (status) => {
      const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(new Response(
        JSON.stringify({status, events: [], highSeq: 7, lowSeq: 1}),
        {status: 503, headers: {'content-type': 'application/json', 'Retry-After': '5'}}
      )))
      vi.stubGlobal('fetch', fetchMock)
      const sleeps: number[] = []
      const reconnects: number[] = []
      const reasons: string[] = []
      const onFinalizing = vi.fn()
      const info = await streamConversationEvents('c-1', {
        onResnapshotRequired: (reason) => reasons.push(reason),
        onReconnect: (attempt) => reconnects.push(attempt),
        onFinalizing
      }, {
        cursor: '5',
        expectedVersion: 1,
        expectedRunId: 'run-1',
        maxReconnects: 3,
        reconnectDelayMs: () => 0,
        sleep: async (ms) => {
          sleeps.push(ms)
        }
      })

      expect(fetchMock).toHaveBeenCalledTimes(1)
      expect(sleeps).toEqual([])
      expect(reconnects).toEqual([])
      expect(reasons).toEqual([status])
      expect(onFinalizing).not.toHaveBeenCalled()
      expect(info.terminal).toBe(false)
      expect(info.finalizing).toBe(false)
      expect(info.code).toBe(status)
      const url = String(fetchMock.mock.calls[0]?.[0])
      expect(url).toContain('cursor=5')
      expect(url).toContain('expectedVersion=1')
      expect(url).toContain('expectedRunId=run-1')
    }
  )

  it('终态 503 按 Retry-After 自动重试一次，仍失败才进入收尾态；重试成功则继续', async () => {
    const unavailable = () => new Response(
      JSON.stringify({code: 'AI_REDIS_UNAVAILABLE', message: '正在收尾，可稍后刷新'}),
      {status: 503, headers: {'content-type': 'application/json', 'Retry-After': '2'}}
    )
    const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(unavailable()))
    vi.stubGlobal('fetch', fetchMock)
    const sleeps: number[] = []
    const onFinalizing = vi.fn()
    const info = await streamConversationEvents('c-1', {onFinalizing}, {
      cursor: '5',
      sleep: async (ms) => {
        sleeps.push(ms)
      },
      reconnectDelayMs: () => 0
    })
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(sleeps).toEqual([2000])
    expect(onFinalizing).toHaveBeenCalledTimes(1)
    expect(info.finalizing).toBe(true)
    expect(info.terminal).toBe(false)

    const terminal = extra({
      tabId: null,
      conversationId: 'c-1',
      version: 1,
      eventSeq: 6,
      runId: 'run-1',
      kind: 'terminal',
      payload: {status: 'DONE'}
    })
    const retryFetch = vi.fn()
      .mockResolvedValueOnce(unavailable())
      .mockResolvedValueOnce(sseResponse([`data: ${JSON.stringify(terminal)}\n\n`]))
    vi.stubGlobal('fetch', retryFetch)
    const retryInfo = await streamConversationEvents('c-1', {}, {
      cursor: '5',
      sleep: async () => undefined,
      reconnectDelayMs: () => 0
    })
    expect(retryFetch).toHaveBeenCalledTimes(2)
    expect(retryInfo.terminal).toBe(true)
    expect(retryInfo.finalizing).toBe(false)
  })
})

function extra(value: Record<string, unknown>): Record<string, unknown> {
  return value
}

describe('B6 Batch2B ApiError', () => {
  it('保留 Retry-After 毫秒信息', () => {
    const error = new ApiError('正在收尾', 503, 'AI_REDIS_UNAVAILABLE', null, 1500)
    expect(error.retryAfterMs).toBe(1500)
  })
})
