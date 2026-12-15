import { afterEach, describe, expect, it, vi } from 'vitest'
import { streamConversationEvents } from '@/api/sse'
import type { ConversationStreamDeltaContext } from '@/api/sse'
import type { ConversationDelta } from '@/types/sse'

const encoder = new TextEncoder()

interface ControlledStream {
  response: Response
  send: (payload: unknown) => void
  close: () => void
  fail: (error: Error) => void
}

function controlledStream(signal?: AbortSignal | null): ControlledStream {
  let controller!: ReadableStreamDefaultController<Uint8Array>
  const body = new ReadableStream<Uint8Array>({
    start(inner) {
      controller = inner
    }
  })
  signal?.addEventListener('abort', () => {
    try {
      controller.error(new Error('aborted'))
    } catch {
      // 已关闭/已出错
    }
  })
  return {
    response: new Response(body, {
      status: 200,
      headers: {
        'content-type': 'text/event-stream',
        'X-High-Seq': '5'
      }
    }),
    send: (payload) => {
      controller.enqueue(encoder.encode(`data: ${JSON.stringify(payload)}\n\n`))
    },
    close: () => {
      controller.close()
    },
    fail: (error) => {
      controller.error(error)
    }
  }
}

function heartbeat(): unknown {
  return {tabId: null, conversationId: '7001', version: 1, kind: 'heartbeat'}
}

function partDelta(eventSeq: number): unknown {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq,
    runId: 'run-1',
    kind: 'part_delta',
    payload: {content: 'A'},
    messageId: 'assistant-run-1',
    partId: 'p-1',
    open: true,
    closed: false,
    replay: 'delta'
  }
}

function terminal(eventSeq: number): unknown {
  return {
    tabId: null,
    conversationId: '7001',
    version: 1,
    eventSeq,
    runId: 'run-1',
    kind: 'terminal',
    payload: {status: 'DONE'}
  }
}

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('会话事件流 keepalive：heartbeat 重置首帧与 idle 计时器但不交付业务 Delta', () => {
  it('初始空页：持续 heartbeat 超过 first-frame 预算仍不断连、不交付 Delta、不重连、不触发收尾', async () => {
    vi.useFakeTimers()
    const opened = vi.fn()
    const onDelta = vi.fn(() => true)
    const onClose = vi.fn()
    const onFinalizing = vi.fn()
    const onResnapshot = vi.fn()
    const onRecoveryFailed = vi.fn()
    let stream!: ControlledStream
    const fetchMock = vi.fn().mockImplementation((_url: string, init: RequestInit) => {
      stream = controlledStream(init.signal)
      return Promise.resolve(stream.response)
    })
    vi.stubGlobal('fetch', fetchMock)
    const pending = streamConversationEvents('7001', {
      onOpen: opened,
      onDelta,
      onClose,
      onFinalizing,
      onResnapshotRequired: onResnapshot,
      onRecoveryFailed
    }, {
      cursor: '5',
      firstFrameTimeoutMs: 100,
      idleTimeoutMs: 120,
      connectTimeoutMs: 500,
      maxReconnects: 0,
      reconnectDelayMs: () => 0,
      sleep: async () => undefined
    })
    await vi.advanceTimersByTimeAsync(0)
    expect(opened).toHaveBeenCalledTimes(1)

    // 每 30ms 一个合法 heartbeat，持续 300ms（远超前 40/45s 缩放后的首帧 100ms/idle 120ms 预算）。
    for (let elapsed = 30; elapsed <= 300; elapsed += 30) {
      await vi.advanceTimersByTimeAsync(30)
      stream.send(heartbeat())
      await vi.advanceTimersByTimeAsync(0)
    }
    expect(onDelta).not.toHaveBeenCalled()
    expect(onClose).not.toHaveBeenCalled()
    expect(onFinalizing).not.toHaveBeenCalled()
    expect(onResnapshot).not.toHaveBeenCalled()
    expect(onRecoveryFailed).not.toHaveBeenCalled()
    expect(fetchMock).toHaveBeenCalledTimes(1)

    stream.send(terminal(6))
    await vi.advanceTimersByTimeAsync(0)
    const info = await pending
    expect(info.terminal).toBe(true)
    expect(info.finalizing).toBe(false)
    expect(onFinalizing).not.toHaveBeenCalled()
  })

  it('追平后 idle：heartbeat 保持连接；只交付业务 Delta、cursor 不因 heartbeat 推进', async () => {
    vi.useFakeTimers()
    const onDelta = vi.fn((_delta: ConversationDelta, _context?: ConversationStreamDeltaContext) => true)
    const onClose = vi.fn()
    const onReconnect = vi.fn()
    const onResnapshot = vi.fn()
    const urls: string[] = []
    let stream: ControlledStream | null = null
    const fetchMock = vi.fn().mockImplementation((url: string, init: RequestInit) => {
      urls.push(url)
      stream = controlledStream(init.signal)
      return Promise.resolve(stream.response)
    })
    vi.stubGlobal('fetch', fetchMock)
    const pending = streamConversationEvents('7001', {
      onDelta,
      onClose,
      onReconnect,
      onResnapshotRequired: onResnapshot
    }, {
      cursor: '5',
      firstFrameTimeoutMs: 100,
      idleTimeoutMs: 120,
      connectTimeoutMs: 500,
      maxReconnects: 1,
      reconnectDelayMs: () => 0,
      sleep: async () => undefined
    })
    await vi.advanceTimersByTimeAsync(0)
    // 追平后的业务 Delta（eventSeq=6）进入实时段。
    stream!.send(partDelta(6))
    await vi.advanceTimersByTimeAsync(0)
    expect(onDelta).toHaveBeenCalledTimes(1)
    expect(onDelta.mock.calls[0]?.[0]).toMatchObject({eventSeq: 6})
    expect(onDelta.mock.calls[0]?.[1]).toMatchObject({source: 'live'})

    for (let elapsed = 30; elapsed <= 300; elapsed += 30) {
      await vi.advanceTimersByTimeAsync(30)
      stream!.send(heartbeat())
      await vi.advanceTimersByTimeAsync(0)
    }
    expect(onDelta).toHaveBeenCalledTimes(1)
    expect(onClose).not.toHaveBeenCalled()
    expect(fetchMock).toHaveBeenCalledTimes(1)

    // 非终态 EOF：交给 resnapshot 单飞链，不在本流盲目重连；heartbeat 不得推进 cursor。
    stream!.close()
    await vi.advanceTimersByTimeAsync(0)
    const info = await pending
    expect(onReconnect).not.toHaveBeenCalled()
    expect(onResnapshot).toHaveBeenCalledTimes(1)
    expect(onResnapshot).toHaveBeenCalledWith('STREAM_EOF')
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(urls).toHaveLength(1)
    expect(info.terminal).toBe(false)
    expect(info.code).toBe('STREAM_EOF')
    expect(info.reconnects).toBe(0)
  })
})
