/**
 * LEG-10：会话/镜像/草稿/页签锁的键形**只认身份指纹**。
 *
 * <p>身份缺失时不再退回无身份裸键：会话/镜像/锁/草稿键构建明确失败；草稿前缀返回 null
 * （孤儿清理保持"无身份不扫描"）。有身份时键形恒为 `...:<tenantId>:<userId>[:<sessionId>]`。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import {
  formDraftPrefix,
  formDraftStorageKey,
  mirrorStorageKey,
  resetAiIdentityCache,
  sessionIdStorageKey,
  sessionLockName,
  writeAiIdentity
} from '@/utils/ai-identity'

beforeEach(() => {
  sessionStorage.clear()
  resetAiIdentityCache()
})

describe('LEG-10 身份键形', () => {
  it('身份缺失：会话/镜像/锁/草稿键明确失败，草稿前缀保持 null（无裸键回退）', () => {
    expect(() => sessionIdStorageKey()).toThrow()
    expect(() => mirrorStorageKey('1001')).toThrow()
    expect(() => sessionLockName('1001')).toThrow()
    expect(() => formDraftStorageKey('tc-1')).toThrow()
    expect(formDraftPrefix()).toBeNull()
  })

  it('有身份：会话/镜像/锁/草稿键全部带 tenantId:userId 指纹', () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })

    expect(sessionIdStorageKey()).toBe('ai-session-id:7:71')
    expect(mirrorStorageKey('1001')).toBe('ai-mirror:7:71:1001')
    expect(sessionLockName('1001')).toBe('ai-session-7:71:1001')
    expect(formDraftPrefix()).toBe('cm.ai.form.draft.7:71.')
    expect(formDraftStorageKey('tc-1')).toBe('cm.ai.form.draft.7:71.tc-1')
  })
})
