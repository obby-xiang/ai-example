import {afterEach, describe, expect, it, vi} from 'vitest'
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
