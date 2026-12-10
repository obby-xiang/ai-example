/**
 * 会话号收窄的精度契约。
 *
 * <p>会话号只认<b>非零十进制字符串</b>：number 分支一律拒绝（后端 long 以 JSON 数字下发时，
 * `JSON.parse` 可能已把超过 2^53-1 的值舍成别的整数；安全整数也不接受，避免两套载体混用）。
 * 十进制字符串分支是长整的载体，必须原样保留。
 */
import { describe, expect, it } from 'vitest'
import { normalizeSessionId } from '@/utils/ai-identity'

describe('normalizeSessionId 精度契约', () => {
  it('number 分支一律拒绝（只认十进制字符串），已失真的大 long 同样拒绝', () => {
    expect(normalizeSessionId(1001)).toBe('')
    expect(normalizeSessionId(Number.MAX_SAFE_INTEGER)).toBe('')
    expect(normalizeSessionId(Number.MAX_SAFE_INTEGER + 1)).toBe('')
    expect(normalizeSessionId(Number.MAX_SAFE_INTEGER + 2)).toBe('')

    // 9223372036854775807 经 JSON.parse 后变成 9223372036854776000：不是真号，必须拒绝。
    const parsed = JSON.parse('{"sessionId":9223372036854775807}') as { sessionId: number }
    expect(Number.isSafeInteger(parsed.sessionId)).toBe(false)
    expect(String(parsed.sessionId)).not.toBe('9223372036854775807')
    expect(normalizeSessionId(parsed.sessionId)).toBe('')
  })

  it('十进制字符串原样保留，超长也不改写', () => {
    expect(normalizeSessionId('1001')).toBe('1001')
    expect(normalizeSessionId('9223372036854775807')).toBe('9223372036854775807')
    expect(normalizeSessionId('0')).toBe('')
    expect(normalizeSessionId('01')).toBe('')
  })
})
