import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {logCaughtError} from '@/utils/log-caught-error'

describe('logCaughtError projection', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('boxed name/status/stack 不进入投影，普通错误的 name/code/status 保留', () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    logCaughtError(
      {name: new String('BoxedName'), status: new String('500'), stack: new String('    at run (file:///a.js:1:1)')},
      'p11-boxed',
      {dedupe: false}
    )
    const boxed = spy.mock.calls[0]?.[1] as Record<string, unknown>
    expect(boxed.name).toBe('object')
    expect(boxed.status).toBeUndefined()
    expect(boxed.stack).toBeUndefined()

    logCaughtError(
      Object.assign(new Error('boom'), {code: 'E_X', response: {status: 503}}),
      'p11-normal',
      {dedupe: false}
    )
    const normal = spy.mock.calls[1]?.[1] as Record<string, unknown>
    expect(normal.name).toBe('Error')
    expect(normal.code).toBe('E_X')
    expect(normal.status).toBe(503)
  })

  it('message 与 cause 经脱敏后进入投影，不直接打印原始 error', () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const cause = new Error('inner at http://127.0.0.1:8080/internal/secret and /var/lib/private.db')
    const windowsPath = ['C:', 'Users', 'alice', 'secret.txt'].join(String.fromCharCode(92))
    const error = Object.assign(
      new Error(`outer at https://api.example.com/v1/secret?token=abc and ${windowsPath} file:///tmp/a.js`),
      {cause}
    )

    logCaughtError(error, 'task5-message', {dedupe: false})

    expect(spy).toHaveBeenCalledTimes(1)
    const call = spy.mock.calls[0] as unknown[]
    expect(call[0]).toBe('[ui] caught error')
    expect(call).toHaveLength(2)
    expect(call[1]).not.toBe(error)
    expect(call).not.toContain(error)
    expect(call).not.toContain(cause)

    const projection = call[1] as {message?: string; cause?: {message?: string; stack?: string; name?: string}}
    expect(projection.message).toBe('outer at https://api.example.com/v1/secret and [path] [path]')
    expect(projection.message).not.toContain('token=abc')
    expect(projection.message).not.toContain('alice')
    expect(projection.cause?.name).toBe('Error')
    expect(projection.cause?.message).toBe('inner at [internal-origin] and [path]')
    const serialized = JSON.stringify(projection)
    expect(serialized).not.toContain('127.0.0.1')
    expect(serialized).not.toContain('/var/lib')
    expect(serialized).not.toContain('file:///tmp')
  })

  it('boxed message/cause 不进入投影', () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    logCaughtError(
      {message: new String('BoxedMessage'), cause: new String('BoxedCause')},
      'task5-boxed-message',
      {dedupe: false}
    )
    const projection = spy.mock.calls[0]?.[1] as Record<string, unknown>
    expect(projection.message).toBeUndefined()
    expect(projection.cause).toBeUndefined()
  })

  it('循环 cause 在投影中截断', () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const outer = new Error('outer') as Error & {cause?: unknown}
    const inner = new Error('inner') as Error & {cause?: unknown}
    outer.cause = inner
    inner.cause = outer

    logCaughtError(outer, 'task5-cycle', {dedupe: false})

    const projection = spy.mock.calls[0]?.[1] as {message?: string; cause?: {message?: string; cause?: unknown}}
    expect(projection.message).toBe('outer')
    expect(projection.cause?.message).toBe('inner')
    expect(projection.cause?.cause).toBeUndefined()
  })
})

describe('logCaughtError bounded window re-emission', () => {
  const BASE = 1_700_000_000_000
  let log: typeof logCaughtError

  beforeEach(async () => {
    vi.resetModules()
    vi.useFakeTimers()
    vi.setSystemTime(BASE)
    const module = await import('@/utils/log-caught-error')
    log = module.logCaughtError
  })

  afterEach(() => {
    vi.clearAllTimers()
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  function spyConsole() {
    const times: number[] = []
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {
      times.push(Date.now())
    })
    return {spy, times}
  }

  it('首条立即、末条到期补发、计数与首末事件时间精确且与 timer 执行时刻不同', () => {
    const {spy, times} = spyConsole()

    log(new Error('first'), 'win-key')
    expect(spy).toHaveBeenCalledTimes(1)
    const firstProjection = spy.mock.calls[0]?.[1] as Record<string, unknown>
    expect(firstProjection.message).toBe('first')
    expect(firstProjection.suppressedCount).toBeUndefined()
    expect(firstProjection.windowStartedAtEpochMs).toBeUndefined()
    expect(firstProjection.windowEndedAtEpochMs).toBeUndefined()

    vi.advanceTimersByTime(100)
    log(new Error('second'), 'win-key')
    vi.advanceTimersByTime(250)
    log(new Error('third'), 'win-key')
    expect(spy).toHaveBeenCalledTimes(1)

    vi.advanceTimersByTime(4650)
    expect(spy).toHaveBeenCalledTimes(2)
    const summary = spy.mock.calls[1]?.[1] as Record<string, unknown>
    expect(spy.mock.calls[1]?.[0]).toBe('[ui] caught error')
    expect(summary.message).toBe('third')
    expect(summary.windowStartedAtEpochMs).toBe(BASE)
    expect(summary.windowEndedAtEpochMs).toBe(BASE + 350)
    expect(summary.suppressedCount).toBe(2)
    expect(times).toEqual([BASE, BASE + 5000])
    expect(times[1]).not.toBe(summary.windowEndedAtEpochMs)
    expect(spy.mock.calls[1]).toHaveLength(2)
  })

  it('持续失败按窗补发，不刷新首条时间造成永久静默', () => {
    const {spy} = spyConsole()

    log(new Error('f-0'), 'continuous-key')
    vi.advanceTimersByTime(1000)
    log(new Error('f-1'), 'continuous-key')
    vi.advanceTimersByTime(4000)
    expect(spy).toHaveBeenCalledTimes(2)
    const firstSummary = spy.mock.calls[1]?.[1] as Record<string, unknown>
    expect(firstSummary.message).toBe('f-1')
    expect(firstSummary.suppressedCount).toBe(1)
    expect(firstSummary.windowStartedAtEpochMs).toBe(BASE)
    expect(firstSummary.windowEndedAtEpochMs).toBe(BASE + 1000)

    vi.advanceTimersByTime(1000)
    log(new Error('f-2'), 'continuous-key')
    expect(spy).toHaveBeenCalledTimes(3)
    const newFirst = spy.mock.calls[2]?.[1] as Record<string, unknown>
    expect(newFirst.message).toBe('f-2')
    expect(newFirst.suppressedCount).toBeUndefined()

    vi.advanceTimersByTime(1000)
    log(new Error('f-3'), 'continuous-key')
    vi.advanceTimersByTime(4000)
    expect(spy).toHaveBeenCalledTimes(4)
    const secondSummary = spy.mock.calls[3]?.[1] as Record<string, unknown>
    expect(secondSummary.message).toBe('f-3')
    expect(secondSummary.suppressedCount).toBe(1)
    expect(secondSummary.windowStartedAtEpochMs).toBe(BASE + 6000)
    expect(secondSummary.windowEndedAtEpochMs).toBe(BASE + 7000)
  })

  it('补发使用窗口最后一个错误的脱敏投影，不包含原始 Error 与敏感路径', () => {
    const {spy} = spyConsole()
    const first = new Error('first at https://api.example.com/v1/secret?token=abc')
    const last = new Error('last at http://127.0.0.1:8080/internal/secret and /var/lib/private.db', {
      cause: new Error('inner at http://127.0.0.1:8080/internal/secret')
    })

    log(first, 'sanitized-key')
    vi.advanceTimersByTime(100)
    log(last, 'sanitized-key')
    vi.advanceTimersByTime(4900)

    expect(spy).toHaveBeenCalledTimes(2)
    const call = spy.mock.calls[1] as unknown[]
    expect(call[0]).toBe('[ui] caught error')
    expect(call).toHaveLength(2)
    expect(call).not.toContain(last)
    const projection = call[1] as {message?: string; cause?: {message?: string}; suppressedCount?: number}
    expect(projection.message).toBe('last at [internal-origin] and [path]')
    expect(projection.cause?.message).toBe('inner at [internal-origin]')
    expect(projection.suppressedCount).toBe(1)
    const serialized = JSON.stringify(projection)
    expect(serialized).not.toContain('token=abc')
    expect(serialized).not.toContain('127.0.0.1')
    expect(serialized).not.toContain('/var/lib')
  })

  it('512 容量淘汰先补发最旧窗口并清理 timer，Map/timer 有界且迟到回调不影响新窗', () => {
    const {spy} = spyConsole()
    for (let i = 0; i < 512; i++) {
      log(new Error(`e-${i}`), `cap-${i}`)
    }
    expect(spy).toHaveBeenCalledTimes(512)
    expect(vi.getTimerCount()).toBe(512)

    log(new Error('cap-0-last'), 'cap-0')
    expect(spy).toHaveBeenCalledTimes(512)

    log(new Error('e-512'), 'cap-512')
    expect(spy).toHaveBeenCalledTimes(514)
    expect(vi.getTimerCount()).toBe(512)
    const evicted = spy.mock.calls[512]?.[1] as Record<string, unknown>
    expect(evicted.message).toBe('cap-0-last')
    expect(evicted.suppressedCount).toBe(1)
    expect(evicted.windowStartedAtEpochMs).toBe(BASE)
    expect(evicted.windowEndedAtEpochMs).toBe(BASE)
    const fresh = spy.mock.calls[513]?.[1] as Record<string, unknown>
    expect(fresh.message).toBe('e-512')
    expect(fresh.suppressedCount).toBeUndefined()

    log(new Error('cap-512-last'), 'cap-512')
    vi.advanceTimersByTime(5000)
    expect(spy).toHaveBeenCalledTimes(515)
    expect(vi.getTimerCount()).toBe(0)
    const lastSummary = spy.mock.calls[514]?.[1] as Record<string, unknown>
    expect(lastSummary.message).toBe('cap-512-last')
    expect(lastSummary.suppressedCount).toBe(1)
    const cap0SummaryCount = spy.mock.calls.filter((call) => {
      const projection = call[1] as Record<string, unknown>
      return projection.message === 'cap-0-last'
    }).length
    expect(cap0SummaryCount).toBe(1)
  })

  it('跨窗事件先补发旧窗再输出新首条且计数不串', () => {
    const {spy} = spyConsole()

    log(new Error('cross-first'), 'cross-key')
    vi.advanceTimersByTime(100)
    log(new Error('cross-last'), 'cross-key')
    expect(spy).toHaveBeenCalledTimes(1)

    vi.setSystemTime(BASE + 6000)
    log(new Error('cross-new-first'), 'cross-key')
    expect(spy).toHaveBeenCalledTimes(3)
    const oldSummary = spy.mock.calls[1]?.[1] as Record<string, unknown>
    expect(oldSummary.message).toBe('cross-last')
    expect(oldSummary.suppressedCount).toBe(1)
    expect(oldSummary.windowStartedAtEpochMs).toBe(BASE)
    expect(oldSummary.windowEndedAtEpochMs).toBe(BASE + 100)
    const newFirst = spy.mock.calls[2]?.[1] as Record<string, unknown>
    expect(newFirst.message).toBe('cross-new-first')
    expect(newFirst.suppressedCount).toBeUndefined()

    vi.advanceTimersByTime(100)
    log(new Error('cross-new-last'), 'cross-key')
    vi.advanceTimersByTime(4900)
    expect(spy).toHaveBeenCalledTimes(4)
    const newSummary = spy.mock.calls[3]?.[1] as Record<string, unknown>
    expect(newSummary.message).toBe('cross-new-last')
    expect(newSummary.suppressedCount).toBe(1)
    expect(newSummary.windowStartedAtEpochMs).toBe(BASE + 6000)
    expect(newSummary.windowEndedAtEpochMs).toBe(BASE + 6100)
  })

  it('dedupe:false 完全绕开窗口与 timer，每次立即输出原始投影', () => {
    const {spy} = spyConsole()
    log(new Error('no-dedupe-1'), 'no-dedupe-key', {dedupe: false})
    log(new Error('no-dedupe-2'), 'no-dedupe-key', {dedupe: false})
    expect(spy).toHaveBeenCalledTimes(2)
    expect(vi.getTimerCount()).toBe(0)
    const first = spy.mock.calls[0]?.[1] as Record<string, unknown>
    const second = spy.mock.calls[1]?.[1] as Record<string, unknown>
    expect(first.message).toBe('no-dedupe-1')
    expect(second.message).toBe('no-dedupe-2')
    expect(first.suppressedCount).toBeUndefined()
    expect(second.suppressedCount).toBeUndefined()
  })
})
