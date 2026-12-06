/**
 * 收尾/回执文案的证据边界：首帧未收到只说明结果未知，不宣称后端没有开始处理；
 * 未映射失败码使用结构化通用文案（双语可用）。
 */
import { describe, expect, it } from 'vitest'
import { applyLocale, i18n } from '@/locales'

describe('收尾文案证据边界', () => {
  it('首帧超时只说不确定，通用失败文案双语可用', () => {
    applyLocale('zh-CN')
    const zh = i18n.global.t('ai.notice.firstFrameTimeout')
    expect(zh).not.toContain('没有开始处理')
    expect(zh).toContain('尚不确定')
    expect(i18n.global.t('ai.panel.toolResult.TOOL_FAILED_GENERIC'))
        .toBe('本次操作未完成，请稍后重试或联系管理员。')
    expect(i18n.global.t('ai.panel.toolResult.TOOL_RESULT_UNCERTAIN'))
        .toContain('先核对')
    expect(i18n.global.t('ai.panel.toolResult.TARGET_INVALID'))
        .toContain('更换目标任务')

    applyLocale('en-US')
    const en = i18n.global.t('ai.notice.firstFrameTimeout')
    expect(en.toLowerCase()).not.toContain('never started')
    expect(en.toLowerCase()).toContain('unconfirmed')
    expect(i18n.global.t('ai.panel.toolResult.TOOL_FAILED_GENERIC'))
        .toBe('This action did not complete. Please try again later or contact an administrator.')
  })
})
