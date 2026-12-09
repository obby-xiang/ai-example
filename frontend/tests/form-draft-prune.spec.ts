/**
 * 批次6B（N10）：表单草稿孤儿键清理只按前缀 + 在场白名单，**禁止** `sessionStorage.clear()`。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  FORM_DRAFT_PREFIX,
  clearFormDraft,
  formDraftKey,
  loadFormDraft,
  peekFormDraft,
  pruneFormDrafts,
  saveFormDraft,
  scheduleFormDraft
} from '@/utils/form-draft'
import { AI_IDENTITY_KEY, resetAiIdentityCache, writeAiIdentity } from '@/utils/ai-identity'

beforeEach(() => {
  sessionStorage.clear()
  // 草稿键恒带身份指纹；无身份裸键已删除，本文件按真实身份现场铺草稿。
  resetAiIdentityCache()
  writeAiIdentity({ tenantId: 7, userId: 71 })
})

describe('pruneFormDrafts', () => {
  it('只删 draft 前缀且不在白名单的键，返回删除数', () => {
    sessionStorage.setItem(formDraftKey('a'), '{}')
    sessionStorage.setItem(formDraftKey('b'), '{}')
    sessionStorage.setItem('business', 'keep')
    sessionStorage.setItem('cm.ai.form.draftx', 'not-a-draft')

    expect(pruneFormDrafts(new Set(['b']))).toBe(1)

    expect(sessionStorage.getItem(formDraftKey('a'))).toBeNull()
    expect(sessionStorage.getItem(formDraftKey('b'))).toBe('{}')
    expect(sessionStorage.getItem('business')).toBe('keep')
    expect(sessionStorage.getItem('cm.ai.form.draftx')).toBe('not-a-draft')
  })

  it('空白名单 ⇒ 清光当前身份的草稿，但绝不调用 clear()，也不碰无身份旧键', () => {
    sessionStorage.setItem(formDraftKey('a'), '{}')
    sessionStorage.setItem(formDraftKey('b'), '{}')
    // 无身份指纹的旧键不在当前身份的扫描面：不迁移、不清理。
    sessionStorage.setItem(FORM_DRAFT_PREFIX + 'b', '{}')
    // 非草稿键（身份是页签级状态，绝不能被孤儿清理带走）当哨兵
    sessionStorage.setItem(AI_IDENTITY_KEY, '{"tenantId":7,"userId":71}')

    expect(pruneFormDrafts([])).toBe(2)
    expect(sessionStorage.getItem(formDraftKey('a'))).toBeNull()
    expect(sessionStorage.getItem(formDraftKey('b'))).toBeNull()
    expect(sessionStorage.getItem(FORM_DRAFT_PREFIX + 'b')).toBe('{}')
    expect(sessionStorage.getItem(AI_IDENTITY_KEY)).toBe('{"tenantId":7,"userId":71}')
  })
})

describe('P10 草稿值域（F-1…F-4）', () => {
  it('空 toolCallId 全部 no-op；坏 JSON/数组/空对象读回按原出口；清理按 id 收口', () => {
    const before = sessionStorage.length
    scheduleFormDraft('', {a: 1})
    saveFormDraft('', {a: 1})
    clearFormDraft('')
    expect(loadFormDraft('')).toBeNull()
    expect(sessionStorage.length).toBe(before)

    saveFormDraft('tc-p10', {a: 1})
    expect(loadFormDraft('tc-p10')).toEqual({a: 1})

    sessionStorage.setItem(formDraftKey('tc-bad'), 'not-json')
    expect(loadFormDraft('tc-bad')).toBeNull()
    sessionStorage.setItem(formDraftKey('tc-arr'), '[1,2]')
    expect(loadFormDraft('tc-arr')).toBeNull()
    sessionStorage.setItem(formDraftKey('tc-empty'), '{}')
    expect(loadFormDraft('tc-empty')).toEqual({})

    clearFormDraft('tc-p10')
    expect(loadFormDraft('tc-p10')).toBeNull()
  })

  it('peekFormDraft 只读不 flush：合并窗口内的值仍由 loadFormDraft 写实', () => {
    vi.useFakeTimers()
    try {
      scheduleFormDraft('tc-peek', {a: 1})
      scheduleFormDraft('tc-peek', {a: 2})
      expect(peekFormDraft('tc-peek')).toEqual({a: 1})
      expect(loadFormDraft('tc-peek')).toEqual({a: 2})
    } finally {
      vi.useRealTimers()
    }
  })
})
