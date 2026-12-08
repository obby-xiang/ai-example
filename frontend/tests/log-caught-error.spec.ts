import {describe, expect, it, vi} from 'vitest'
import {logCaughtError} from '@/utils/log-caught-error'

describe('logCaughtError projection', () => {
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
})
