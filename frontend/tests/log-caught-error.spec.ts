import {readFileSync} from 'node:fs'
import {resolve} from 'node:path'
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

describe('logCaughtError simple dedupe', () => {
  const BASE = 1_700_000_000_000
  const DEDUPE_LABEL = '[ui] caught error (further occurrences may be suppressed)'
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
    return vi.spyOn(console, 'error').mockImplementation(() => {})
  }

  it('默认连续直接输出，逐条投影、不建 timer、不写去重状态', () => {
    const spy = spyConsole()
    log(new Error('default-1'), 'default-key')
    log(new Error('default-2'), 'default-key')
    log(new Error('default-3'), 'default-key')
    expect(spy).toHaveBeenCalledTimes(3)
    expect(vi.getTimerCount()).toBe(0)
    expect(spy.mock.calls.map((call) => call[0])).toEqual([
      '[ui] caught error', '[ui] caught error', '[ui] caught error'
    ])
    expect((spy.mock.calls[0]?.[1] as Record<string, unknown>).message).toBe('default-1')
    expect((spy.mock.calls[1]?.[1] as Record<string, unknown>).message).toBe('default-2')
    expect((spy.mock.calls[2]?.[1] as Record<string, unknown>).message).toBe('default-3')
  })

  it('显式 dedupe:false 连续直接输出，不建 timer', () => {
    const spy = spyConsole()
    log(new Error('false-1'), 'false-key', {dedupe: false})
    log(new Error('false-2'), 'false-key', {dedupe: false})
    expect(spy).toHaveBeenCalledTimes(2)
    expect(vi.getTimerCount()).toBe(0)
    expect(spy.mock.calls[0]?.[0]).toBe('[ui] caught error')
    expect(spy.mock.calls[1]?.[0]).toBe('[ui] caught error')
  })

  it('opt-in 首条输出、5 秒内抑制、到期放行，且所有输出使用未知结局标记', () => {
    const spy = spyConsole()
    log(new Error('first'), 'win-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(1)
    expect(spy.mock.calls[0]?.[0]).toBe(DEDUPE_LABEL)
    expect((spy.mock.calls[0]?.[1] as Record<string, unknown>).message).toBe('first')

    vi.advanceTimersByTime(4999)
    log(new Error('second'), 'win-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(1)

    vi.advanceTimersByTime(1)
    log(new Error('third'), 'win-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(2)
    expect(spy.mock.calls[1]?.[0]).toBe(DEDUPE_LABEL)
    expect((spy.mock.calls[1]?.[1] as Record<string, unknown>).message).toBe('third')
    expect(vi.getTimerCount()).toBe(0)
    const projection = spy.mock.calls[1]?.[1] as Record<string, unknown>
    expect(projection.suppressedCount).toBeUndefined()
    expect(projection.windowStartedAtEpochMs).toBeUndefined()
    expect(projection.windowEndedAtEpochMs).toBeUndefined()
  })

  it('同一 key 内 59.999 秒边界语义（毫秒级 4999/5000）与不同 key 隔离', () => {
    const spy = spyConsole()
    log(new Error('a1'), 'key-a', {dedupe: true})
    log(new Error('b1'), 'key-b', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(2)
    vi.advanceTimersByTime(4999)
    log(new Error('a2'), 'key-a', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(2)
    vi.advanceTimersByTime(1)
    log(new Error('a3'), 'key-a', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(3)
    log(new Error('b2'), 'key-b', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(4)
  })

  it('时钟回拨立即放行并重置时间戳', () => {
    const spy = spyConsole()
    log(new Error('before'), 'clock-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(1)
    vi.setSystemTime(BASE - 10_000)
    log(new Error('back'), 'clock-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(2)
    vi.setSystemTime(BASE - 10_000 + 1000)
    log(new Error('after-back'), 'clock-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(2)
    vi.setSystemTime(BASE - 10_000 + 5000)
    log(new Error('expired-after-back'), 'clock-key', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(3)
  })

  it('512 容量淘汰最旧键、每次调用有界过期清理，无 timer/summary', () => {
    const spy = spyConsole()
    for (let i = 0; i < 512; i++) {
      log(new Error(`e-${i}`), `cap-${i}`, {dedupe: true})
    }
    expect(spy).toHaveBeenCalledTimes(512)
    expect(vi.getTimerCount()).toBe(0)

    log(new Error('cap-0-again'), 'cap-0', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(512)

    log(new Error('e-512'), 'cap-512', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(513)
    expect((spy.mock.calls[512]?.[1] as Record<string, unknown>).message).toBe('e-512')

    log(new Error('cap-0-after-evict'), 'cap-0', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(514)
    expect((spy.mock.calls[513]?.[1] as Record<string, unknown>).message).toBe('cap-0-after-evict')

    vi.advanceTimersByTime(5000)
    log(new Error('e-1-after-expiry'), 'cap-1', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(515)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('opt-in 输出仍使用脱敏投影，不包含原始 Error 与敏感路径', () => {
    const spy = spyConsole()
    const error = new Error('secret at https://api.example.com/v1/secret?token=abc and /var/lib/private.db')
    log(error, 'sanitized-dedupe', {dedupe: true})
    expect(spy).toHaveBeenCalledTimes(1)
    const call = spy.mock.calls[0] as unknown[]
    expect(call[0]).toBe(DEDUPE_LABEL)
    expect(call).toHaveLength(2)
    expect(call).not.toContain(error)
    const projection = call[1] as Record<string, unknown>
    expect(projection.message).toBe('secret at https://api.example.com/v1/secret and [path]')
    expect(JSON.stringify(projection)).not.toContain('token=abc')
  })
})

describe('logCaughtError 23 opt-in static sites', () => {
  const OPT_IN_SITES: ReadonlyArray<readonly [string, number]> = [
    ['api/http.ts', 67],
    ['api/sse.ts', 416],
    ['components/AiPanel/AiPanel.vue', 4357],
    ['components/AiPanel/AiPanel.vue', 4379],
    ['main.ts', 146],
    ['stores/ai.ts', 2179],
    ['stores/ai.ts', 3087],
    ['stores/ai.ts', 3118],
    ['types/data.ts', 71],
    ['types/definition.ts', 108],
    ['utils/display-text.ts', 191],
    ['utils/display-text.ts', 218],
    ['utils/job-watch.ts', 94],
    ['utils/markdown.ts', 178],
    ['utils/markdown.ts', 244],
    ['utils/markdown.ts', 933],
    ['utils/markdown.ts', 1088],
    ['utils/markdown.ts', 1362],
    ['utils/markdown.ts', 1404],
    ['utils/markdown.ts', 1496],
    ['utils/polling.ts', 116],
    ['utils/resultview.ts', 150],
    ['utils/resultview.ts', 187]
  ]

  it('opt-in 清单精确为 23 处', () => {
    expect(OPT_IN_SITES).toHaveLength(23)
  })

  for (const [relativePath, lineNumber] of OPT_IN_SITES) {
    it(`${relativePath}:${lineNumber} 显式 dedupe:true`, () => {
      const root = resolve(process.cwd(), 'src')
      const lines = readFileSync(resolve(root, relativePath), 'utf8').split(/\r?\n/)
      const line = lines[lineNumber - 1] ?? ''
      expect(line, `${relativePath}:${lineNumber}`).toContain('logCaughtError(')
      expect(line, `${relativePath}:${lineNumber}`).toContain('{dedupe: true}')
    })
  }
})
