/**
 * M08 · 重连探测（前端面）。
 *
 * <h2>被钉住的缺陷（真机 trace）</h2>
 * 断流后的探测原来打的是**正式 SSE 端点**并声明 `Accept: text/event-stream`：
 * 服务端因此把它当成一次真实重挂（建订阅、回放归档、续期保留期），而前端又在
 * 断流里**先 await 探测、再**起退避 —— 探测一慢，1/2/4/8s 的退避时间线整体后移。
 *
 * <h2>本组口径（R1 返修后）</h2>
 * <ul>
 * <li>探测走 `?probe=1` 并声明 JSON（服务端只读状态，不建订阅）；</li>
 * <li>退避**立即**起算：探测挂起/失败都不得推迟首次重连（也不得多开连接）；</li>
 * <li>C1：`onReconnect` 是**用户通告**，只在"确实要开新连接"时发 —— 排期已经开始，
 *     但探测命中 202/404 后撤销排期，**一条重试通告都不发**；</li>
 * <li>I1：探测结果带**连接世代 + 尝试序号**，两者都未变才可应用；过期结果（含上一世代
 *     的慢 202）不得收掉/误判后来的连接，而"下一尝试前到达"的 202 仍必须正确进入准备中；</li>
 * <li>202 准备中 / 404 真不存在仍然"不重连即收尾"（AR-06 语义不回退）；</li>
 * <li>真实连接次数 = **事件流请求数**（Task 4 返修：reattach 走 fetch，不构造 EventSource）；
 *     探测本身不计入连接。</li>
 * </ul>
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { probeReattach, reattach } from '@/api/sse'
import { installLiveFetch, type LiveConnection } from './sse-live-fetch'

interface Step {
  status: number
  body?: unknown
  delayMs: number
}

function asResponse(step: Step): Response {
  return new Response(step.body === undefined ? '' : JSON.stringify(step.body), {
    status: step.status,
    headers: { 'Content-Type': 'application/json' }
  })
}

let connections: LiveConnection[] = []

/**
 * 安装"事件流 + 探测"两路 fetch：事件流由 {@link installLiveFetch} 接成可控连接，
 * 探测按调用顺序消费 `steps`（步数不够就重复最后一步，延迟用假计时器推进）。
 */
function installScriptedProbe(steps: Step[]): ReturnType<typeof vi.fn> {
  let index = 0
  const probeMock = vi.fn((url: string, init?: RequestInit) => {
    void url
    void init
    const step = steps[Math.min(index, steps.length - 1)]
    index += 1
    if (step.delayMs <= 0) {
      return Promise.resolve(asResponse(step))
    }
    return new Promise<Response>((resolve) => {
      setTimeout(() => resolve(asResponse(step)), step.delayMs)
    })
  })
  connections = installLiveFetch(probeMock).connections
  return probeMock
}

/** 探测永不 resolve（模拟探测挂起：请求既不到也不失败）。 */
function installHangingProbe(): ReturnType<typeof vi.fn> {
  const probeMock = vi.fn(() => new Promise<Response>(() => {}))
  connections = installLiveFetch(probeMock).connections
  return probeMock
}

const PREPARING = (runId: string, elapsedMs: number): Step => ({
  status: 202,
  body: { preparing: true, runId, elapsedMs, retryAfterMs: 1_000 },
  delayMs: 0
})

async function flush(): Promise<void> {
  await vi.advanceTimersByTimeAsync(0)
}

function last(): LiveConnection | undefined {
  return connections.at(-1)
}

beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('M08 · 探测端点与请求头', () => {
  it('probeReattach 打 ?probe=1 且声明 JSON Accept；不建立事件流连接', async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({
      ready: true,
      preparing: false,
      runId: 'run-live',
      status: 'RUNNING'
    }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)

    const probe = await probeReattach('run-live')

    expect(probe.status).toBe(200)
    expect(probe.preparing).toBeNull()
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
    expect(url).toBe('/api/ai/events/run-live?probe=1')
    expect(String((init.headers as Record<string, string>).Accept)).toBe('application/json')
  })
})

describe('M08 · 200 JSON 读取后不再取消已锁 body', () => {
  it('成功读取 JSON 后不对 body 调 cancel（body.locked=true 不触发 TypeError）', async () => {
    const cancel = vi.fn()
    const response = {
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json' }),
      body: { locked: true, cancel },
      json: async () => ({ ready: true, preparing: false, runId: 'run-locked', status: 'RUNNING' })
    } as unknown as Response
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(response))

    const probe = await probeReattach('run-locked')

    expect(probe.status).toBe(200)
    expect(probe.snapshotStatus).toBe('RUNNING')
    expect(cancel).not.toHaveBeenCalled()
  })

  it('非 JSON 的 200 响应仍取消未消费的 body', async () => {
    const cancel = vi.fn().mockResolvedValue(undefined)
    const json = vi.fn()
    const response = {
      status: 200,
      headers: new Headers({ 'Content-Type': 'text/plain' }),
      body: { locked: false, cancel },
      json
    } as unknown as Response
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(response))

    const probe = await probeReattach('run-plain')

    expect(probe.status).toBe(200)
    expect(probe.preparing).toBeNull()
    expect(json).not.toHaveBeenCalled()
    expect(cancel).toHaveBeenCalledTimes(1)
  })

  it('JSON 解析失败仍 cancel 一次，按未证明 park 返回', async () => {
    const cancel = vi.fn().mockRejectedValue(new TypeError('Cannot cancel a locked stream'))
    const response = {
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json' }),
      body: { locked: true, cancel },
      json: async () => { throw new SyntaxError('Unexpected token') }
    } as unknown as Response
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(response))

    const probe = await probeReattach('run-broken-json')

    expect(probe.status).toBe(200)
    expect(probe.preparing).toBeNull()
    expect(probe.snapshotStatus).toBeUndefined()
    expect(cancel).toHaveBeenCalledTimes(1)
  })
})

describe('M08 · 探测不得推迟退避（C1：通告只随真实重连）', () => {
  it('探测挂起时首次重连仍在 1s 到点开第二条连接，且通告在到点时才发', async () => {
    installHangingProbe()
    const onReconnect = vi.fn()
    const controller = new AbortController()
    const pending = reattach('run-hang', { onReconnect }, {
      signal: controller.signal,
      random: () => 0.5
    })

    last()?.fail()
    await flush()
    // C1：退避已从断流当刻起算，但"1 秒后重挂"这句通告还不该出现（探测可能把它撤销）
    expect(onReconnect).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(1_000)
    expect(onReconnect).toHaveBeenCalledWith(1, 1_000)
    expect(connections).toHaveLength(2)
    expect(connections[1]?.url).toBe('/api/ai/events/run-hang')

    controller.abort()
    await pending
    // 收尾后不留退避/看门狗；挂起的探测由它自己的建连超时（15s）收口，不得无限占位
    await vi.advanceTimersByTimeAsync(15_000)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('探测 reject：不推迟首次重连，重连到点仍照常通告', async () => {
    const probeMock = installScriptedProbe([{ status: 0, delayMs: 0 }])
    probeMock.mockImplementation(() => Promise.reject(new TypeError('network down')))
    const onReconnect = vi.fn()
    const controller = new AbortController()
    const pending = reattach('run-reject', { onReconnect }, {
      signal: controller.signal,
      random: () => 0.5
    })

    last()?.fail()
    await flush()
    expect(onReconnect).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(1_000)
    expect(onReconnect).toHaveBeenCalledWith(1, 1_000)
    expect(connections).toHaveLength(2)

    controller.abort()
    await pending
    expect(probeMock).toHaveBeenCalledTimes(1)
  })

  it('探测 503（degraded）：不推迟首次重连，也不误判准备中/封口', async () => {
    installScriptedProbe([{ status: 503, body: { code: 'AI_REDIS_UNAVAILABLE', degraded: true }, delayMs: 0 }])
    const onReconnect = vi.fn()
    const onPreparing = vi.fn()
    const onUnavailable = vi.fn()
    const controller = new AbortController()
    const pending = reattach('run-503', { onReconnect, onPreparing, onUnavailable }, {
      signal: controller.signal,
      random: () => 0.5
    })

    last()?.fail()
    await flush()
    expect(onReconnect).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(1_000)
    expect(onReconnect).toHaveBeenCalledWith(1, 1_000)
    expect(connections).toHaveLength(2)
    expect(onPreparing).not.toHaveBeenCalled()
    expect(onUnavailable).not.toHaveBeenCalled()

    controller.abort()
    await pending
  })

  it('重挂额度耗尽后：5 条连接各一次有界只读探测，收尾后不再探测', async () => {
    const probeMock = installScriptedProbe([{ status: 0, delayMs: 0 }])
    probeMock.mockImplementation(() => Promise.reject(new TypeError('network down')))
    const onReconnect = vi.fn()
    const controller = new AbortController()
    const pending = reattach('run-exhaust', { onReconnect }, {
      signal: controller.signal,
      random: () => 0.5
    })

    for (const delay of [0, 1_000, 2_000, 4_000, 8_000]) {
      if (delay > 0) {
        await vi.advanceTimersByTimeAsync(delay)
      }
      last()?.fail()
      await flush()
    }

    const info = await pending
    expect(info.reconnects).toBe(4)
    expect(connections).toHaveLength(5)
    // 末代连接（额度已耗尽）仍发一次有界只读探测，再按原语义收尾：5 条连接 = 5 次探测，不是无限探测
    expect(probeMock).toHaveBeenCalledTimes(5)
    expect(vi.getTimerCount()).toBe(0)
    // 收尾后不再探测、不再重连：推进大量时间也不增加探测/连接
    await vi.advanceTimersByTimeAsync(60_000)
    expect(probeMock).toHaveBeenCalledTimes(5)
    expect(connections).toHaveLength(5)
    expect(vi.getTimerCount()).toBe(0)
    controller.abort()
  })
})

describe('M08 · 202/404 语义不回退（C1：撤销排期即不发任何重试通告）', () => {
  it('探测 202 准备中：回调 onPreparing、不重连、不发重试通告', async () => {
    installScriptedProbe([PREPARING('run-prep', 4_000)])
    const onPreparing = vi.fn()
    const onReconnect = vi.fn()
    const pending = reattach('run-prep', { onPreparing, onReconnect }, { random: () => 0.5 })

    last()?.fail()
    await flush()
    await vi.advanceTimersByTimeAsync(0)

    const info = await pending
    expect(onPreparing).toHaveBeenCalledWith(expect.objectContaining({ runId: 'run-prep', elapsedMs: 4_000 }))
    expect(info.reason).toContain('准备中')
    expect(onReconnect).not.toHaveBeenCalled()
    expect(connections).toHaveLength(1)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('探测 404：封口在途轮（onUnavailable）并收尾，不重连、不发重试通告', async () => {
    installScriptedProbe([{ status: 404, body: { code: 'UNKNOWN_RUN', runId: 'run-gone' }, delayMs: 0 }])
    const onUnavailable = vi.fn()
    const onReconnect = vi.fn()
    const pending = reattach('run-gone', { onUnavailable, onReconnect }, { random: () => 0.5 })

    last()?.fail()
    await flush()
    await vi.advanceTimersByTimeAsync(0)

    const info = await pending
    expect(onUnavailable).toHaveBeenCalledTimes(1)
    expect(info.reason).toBeUndefined()
    expect(onReconnect).not.toHaveBeenCalled()
    expect(connections).toHaveLength(1)
    expect(vi.getTimerCount()).toBe(0)
  })
})

describe('M08 · 探测结果的世代归属（I1）', () => {
  it('慢 202 在下一尝试之前到达：仍正确进入准备中（不被世代判据误杀）', async () => {
    installScriptedProbe([{ ...PREPARING('run-early', 7_000), delayMs: 700 }])
    const onPreparing = vi.fn()
    const onReconnect = vi.fn()
    const pending = reattach('run-early', { onPreparing, onReconnect }, { random: () => 0.5 })

    last()?.fail()
    await flush()
    await vi.advanceTimersByTimeAsync(700)

    const info = await pending
    expect(onPreparing).toHaveBeenCalledWith(expect.objectContaining({ runId: 'run-early', elapsedMs: 7_000 }))
    expect(info.reason).toContain('准备中')
    // 撤销排期，一条重试通告都不发，也不开第二条连接
    expect(onReconnect).not.toHaveBeenCalled()
    expect(connections).toHaveLength(1)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('过期 202（退避已开新连接）：不得关掉新连接，也不得回调准备中/封口（I4）', async () => {
    installScriptedProbe([{ ...PREPARING('run-late', 9_000), delayMs: 1_200 }])
    const onPreparing = vi.fn()
    const onUnavailable = vi.fn()
    const controller = new AbortController()
    const pending = reattach('run-late', { onPreparing, onUnavailable }, {
      signal: controller.signal,
      random: () => 0.5
    })

    last()?.fail()
    await flush()
    await vi.advanceTimersByTimeAsync(1_000)
    expect(connections, '退避到点照常重连').toHaveLength(2)

    await vi.advanceTimersByTimeAsync(500)
    const second = connections[1]
    expect(second?.closed, '过期探测不得关掉新连接').toBe(false)
    expect(onPreparing, '过期探测不得回调准备中').not.toHaveBeenCalled()
    expect(onUnavailable, '过期探测不得封口').not.toHaveBeenCalled()

    controller.abort()
    await pending
  })

  it('上一世代的慢 202 不得替下一世代做决定（归属只认本世代的探测）', async () => {
    installScriptedProbe([
      { ...PREPARING('run-gen', 1_111), delayMs: 1_100 },
      { ...PREPARING('run-gen', 2_222), delayMs: 500 }
    ])
    const onPreparing = vi.fn()
    const controller = new AbortController()
    const pending = reattach('run-gen', { onPreparing }, {
      signal: controller.signal,
      random: () => 0.5
    })

    // 世代 1：t=0 断流 ⇒ 探测#1（t=1100 才回 202），退避在 t=1000 已开世代 2
    last()?.fail()
    await flush()
    await vi.advanceTimersByTimeAsync(1_000)
    expect(connections).toHaveLength(2)
    // 世代 2 立刻也断：它自己发起探测#2（t=1500 回 202，elapsedMs=2222）
    connections[1]?.fail()
    await flush()

    // t=1100：世代 1 的 202 到期 —— 它是过期结果，不得据此收尾
    await vi.advanceTimersByTimeAsync(100)
    expect(onPreparing, '上一世代的 202 不得决定下一世代').not.toHaveBeenCalled()

    // t=1500：世代 2 的 202 到期 —— 这才是本世代的权威结论
    await vi.advanceTimersByTimeAsync(400)
    const info = await pending
    expect(onPreparing).toHaveBeenCalledTimes(1)
    expect(onPreparing).toHaveBeenCalledWith(expect.objectContaining({ elapsedMs: 2_222 }))
    expect(info.reason).toContain('准备中')
    expect(connections).toHaveLength(2)
    expect(vi.getTimerCount()).toBe(0)
  })
})
