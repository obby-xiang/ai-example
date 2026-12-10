/**
 * M08 · R2（N1）· 重连通告已退场：不再有"第 N 次重连"进度文案。
 *
 * 背景：重连改为**静默自动恢复**后，`ai.notice.reconnect` / `ai.notice.resumeRetry` 两份 locale
 * 与写入点都已删除（见 `stores/ai.ts` 各 `setNotice` 点）。用户可见的断流文案只剩
 * `ai.notice.interruptedKeepShort`（统一恢复条详情）。
 *
 * 本用例钉住的契约：
 * 1. zh/en 都不再提供 `ai.notice.reconnect` / `ai.notice.resumeRetry`（不恢复旧的"第 N 次"承诺）；
 * 2. 现行断流文案不含未来时倒计时、不含 `{seconds}` / `{attempt}` 占位符；
 * 3. 真机 E2E 的提示正则 `第 ?[1-4] ?次重试|连接中断` 仍能匹配（由现行文案命中"连接中断"）。
 */
import { describe, expect, it } from 'vitest'
import { applyLocale, i18n } from '@/locales'

/** 真机 `frontend/e2e/15-mdo.spec.ts` E2E-M08 对提示文案的断言（逐字照抄，不得放宽）。 */
const E2E_NOTICE_PATTERN = /第 ?[1-4] ?次重试|连接中断/

const RETIRED_KEYS = ['ai.notice.reconnect', 'ai.notice.resumeRetry'] as const

describe('M08 · 重连通告文案（不带过期倒计时）', () => {
  it('重连进度通知已退场 ⇒ 两份 locale 不再提供倒计时/尝试次数文案', () => {
    applyLocale('zh-CN')
    for (const key of RETIRED_KEYS) {
      expect(i18n.global.te(key), `${key}(zh) 不应再存在`).toBe(false)
    }
    const zh = i18n.global.t('ai.notice.interruptedKeepShort')
    expect(zh).toContain('连接中断')
    expect(zh).not.toMatch(/秒后/)
    expect(zh).not.toContain('{seconds}')
    expect(zh).not.toContain('{attempt}')
    expect(zh).toMatch(E2E_NOTICE_PATTERN)

    applyLocale('en-US')
    for (const key of RETIRED_KEYS) {
      expect(i18n.global.te(key), `${key}(en) 不应再存在`).toBe(false)
    }
    const en = i18n.global.t('ai.notice.interruptedKeepShort')
    expect(en).toContain('Connection interrupted')
    expect(en).not.toMatch(/\bin \d+s\b/)
    expect(en).not.toContain('{seconds}')
    expect(en).not.toContain('{attempt}')
  })
})
