import { beforeEach, describe, expect, it } from 'vitest'
import type { Page } from '@playwright/test'
import {
  AI_IDENTITY,
  expectSameIdentity,
  identityFingerprint,
  pageIdentity,
  pageMirrorKey,
  pageMirrorKeyOf,
  pageSessionId,
  pageSessionKey,
  pageSessionKeyOf
} from '../e2e/support/ai-identity'

function fakePage(): Page {
  return {
    evaluate: async (fn: (arg: unknown) => unknown, arg?: unknown) => fn(arg)
  } as unknown as Page
}

function setIdentityRaw(raw: string): void {
  sessionStorage.setItem('ai-identity', raw)
}

function setIdentity(value: unknown): void {
  setIdentityRaw(JSON.stringify(value))
}

describe('E2E support ai-identity 解析契约', () => {
  beforeEach(() => {
    sessionStorage.clear()
  })

  it('number 与 string 身份统一归一为字符串，指纹相同并接受混合形式与超长字符串', async () => {
    const page = fakePage()
    setIdentity({tenantId: 1, userId: 101})
    expect(await pageIdentity(page)).toEqual({tenantId: '1', userId: '101'})

    setIdentity({tenantId: '1', userId: '101'})
    expect(await pageIdentity(page)).toEqual({tenantId: '1', userId: '101'})

    setIdentity({tenantId: 1, userId: '101'})
    expect(await pageIdentity(page)).toEqual({tenantId: '1', userId: '101'})

    setIdentity({tenantId: '1', userId: 101})
    expect(await pageIdentity(page)).toEqual({tenantId: '1', userId: '101'})

    const longTenant = '9223372036854775807'
    const longUser = '123456789012345678901234567890'
    setIdentity({tenantId: longTenant, userId: longUser})
    expect(await pageIdentity(page)).toEqual({tenantId: longTenant, userId: longUser})

    expect(identityFingerprint({tenantId: 1, userId: 101}))
      .toBe(identityFingerprint({tenantId: '1', userId: '101'}))
  })

  it('非法 ID 值一律拒绝，任一非法 pageIdentity 返回 null', async () => {
    const page = fakePage()
    const invalidValues: Array<[string, unknown]> = [
      ['number 0', 0],
      ['负数', -1],
      ['小数', 1.5],
      ['NaN', Number.NaN],
      ['Infinity', Number.POSITIVE_INFINITY],
      ['-Infinity', Number.NEGATIVE_INFINITY],
      ['非安全整数', Number.MAX_SAFE_INTEGER + 1],
      ['空串', ''],
      ['前导零', '01'],
      ['前导空白', ' 1'],
      ['尾随空白', '1 '],
      ['小数文本', '1.0'],
      ['非数字文本', 'abc'],
      ['负数文本', '-1'],
      ['零文本', '0'],
      ['科学计数法', '1e3'],
      ['正号文本', '+1'],
      ['null', null],
      ['boolean true', true],
      ['boolean false', false],
      ['空数组', []],
      ['数组', [1]],
      ['空对象', {}],
      ['对象', {id: 1}]
    ]
    for (const [label, invalid] of invalidValues) {
      setIdentity({tenantId: invalid, userId: 101})
      expect(await pageIdentity(page), `tenantId ${label}`).toBeNull()
      setIdentity({tenantId: 1, userId: invalid})
      expect(await pageIdentity(page), `userId ${label}`).toBeNull()
    }

    for (const raw of ['{bad', 'null', 'true', '"1"', '[1,101]', '{"tenantId":1}', '{"userId":101}']) {
      setIdentityRaw(raw)
      expect(await pageIdentity(page), `raw ${raw}`).toBeNull()
    }
    sessionStorage.clear()
    expect(await pageIdentity(page)).toBeNull()
  })

  it('pageSessionId/expectSameIdentity 按统一指纹比较，接受字符串页面身份并拒绝跨身份', async () => {
    const page = fakePage()
    const defaultIdentity = {
      tenantId: String(AI_IDENTITY.tenantId),
      userId: String(AI_IDENTITY.userId)
    }
    const sessionKey = pageSessionKey(defaultIdentity)
    sessionStorage.setItem(sessionKey, '1797299643025')
    setIdentity(defaultIdentity)

    expect(await pageSessionId(page)).toBe('1797299643025')
    expect(await pageSessionId(page, {tenantId: Number(defaultIdentity.tenantId), userId: Number(defaultIdentity.userId)}))
      .toBe('1797299643025')
    expect(await pageSessionId(page, {tenantId: defaultIdentity.tenantId, userId: Number(defaultIdentity.userId)}))
      .toBe('1797299643025')
    await expect(expectSameIdentity(page)).resolves.toBeUndefined()
    await expect(expectSameIdentity(page, {tenantId: Number(defaultIdentity.tenantId), userId: defaultIdentity.userId}))
      .resolves.toBeUndefined()

    await expect(pageSessionId(page, {
      tenantId: Number(defaultIdentity.tenantId) + 1,
      userId: Number(defaultIdentity.userId)
    })).rejects.toThrow(/跨身份取证/)
    await expect(expectSameIdentity(page, {
      tenantId: Number(defaultIdentity.tenantId),
      userId: Number(defaultIdentity.userId) + 1
    })).rejects.toThrow(/不一致/)
  })

  it('session/mirror 键复用归一结果并保持精确键形', async () => {
    const page = fakePage()
    setIdentity({tenantId: 1, userId: 101})
    expect(await pageSessionKeyOf(page)).toBe('ai-session-id:1:101')
    expect(await pageMirrorKeyOf(page, 'sid-9')).toBe('ai-mirror:1:101:sid-9')

    setIdentity({tenantId: '1', userId: '101'})
    expect(await pageSessionKeyOf(page)).toBe('ai-session-id:1:101')
    expect(await pageMirrorKeyOf(page, 'sid-9')).toBe('ai-mirror:1:101:sid-9')

    const longTenant = '9223372036854775807'
    const longUser = '123456789012345678901234567890'
    setIdentity({tenantId: longTenant, userId: longUser})
    expect(await pageSessionKeyOf(page)).toBe(`ai-session-id:${longTenant}:${longUser}`)
    expect(await pageMirrorKeyOf(page, 'sid-9')).toBe(`ai-mirror:${longTenant}:${longUser}:sid-9`)

    expect(pageSessionKey({tenantId: 1, userId: 101})).toBe('ai-session-id:1:101')
    expect(pageSessionKey({tenantId: '1', userId: '101'})).toBe('ai-session-id:1:101')
    expect(pageMirrorKey('sid-9', {tenantId: 1, userId: 101})).toBe('ai-mirror:1:101:sid-9')
    expect(pageMirrorKey('sid-9', {tenantId: '1', userId: '101'})).toBe('ai-mirror:1:101:sid-9')
  })

  it('缺失或非法身份不得进入 session/mirror 键形', async () => {
    const page = fakePage()
    sessionStorage.clear()
    await expect(pageSessionKeyOf(page)).rejects.toThrow(/页面尚未落 AI 身份/)
    await expect(pageMirrorKeyOf(page, 'sid-9')).rejects.toThrow(/页面尚未落 AI 身份/)

    for (const identity of [
      {tenantId: '01', userId: '101'},
      {tenantId: 1, userId: 0},
      {tenantId: null, userId: 101},
      {tenantId: [1], userId: 101}
    ]) {
      setIdentity(identity)
      await expect(pageSessionKeyOf(page)).rejects.toThrow(/页面尚未落 AI 身份/)
      await expect(pageMirrorKeyOf(page, 'sid-9')).rejects.toThrow(/页面尚未落 AI 身份/)
    }
  })
})
