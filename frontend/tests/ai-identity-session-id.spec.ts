/**
 * 会话号收窄的精度契约。
 *
 * <p>唯一合法形态是十进制字符串：后端以字符串下发会话号，number 形态一律拒绝，
 * 避免 JSON number 在大 long 上舍入后仍被当作会话身份。十进制字符串分支原样保留。
 */
import { describe, expect, it } from 'vitest'
import { normalizeSessionId } from '@/utils/ai-identity'

describe('normalizeSessionId 精度契约', () => {
  it('number 形态一律拒绝（不经过 Number 往返）', () => {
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
