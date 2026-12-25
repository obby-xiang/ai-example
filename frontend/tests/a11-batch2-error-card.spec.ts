/**
 * 批次2 前端展示层 · 错误卡（AR-05 / AR-09 / AR-13）：
 *
 * 口径变化（相对 R-165 S5c 的「派生码削回基础码」）：
 * 1. **码面不坍缩**：`card.code` 逐字保留完整码，新增 `baseCode` / `derived` 供诊断与分派；
 * 2. **两层文案**：`summary` = 用户向短句（可读、随派生后缀变），`detail` = 后端原文，
 *    只作为「诊断详情」的载荷，不再当作首屏正文；
 * 3. `title/guide/action` 仍按基础码族取，但派生后缀会在标题追加短的现场标签，三态不再共用一句。
 *
 * 本文件只有第一个用例是聚焦 RED/GREEN 用例；其余用例只写不跑（批次2 纪律）。
 */
import { describe, expect, it } from 'vitest'
import { applyLocale } from '@/locales'
import { baseErrorCode, buildErrorCard } from '@/utils/error-card'

describe('批次2 · 错误卡派生码与两层文案', () => {
  it('keeps the full derived code and layers user copy above diagnostic detail', () => {
    applyLocale('zh-CN')
    const base = buildErrorCard('UPSTREAM_STREAM_INCOMPLETE', '上游流提前结束')
    const derived = buildErrorCard(
      'UPSTREAM_STREAM_INCOMPLETE_AFTER_TOOL_SIDE_EFFECT',
      '上游流提前结束'
    )

    expect(base).not.toBeNull()
    expect(derived).not.toBeNull()

    // 1) 码面不坍缩：完整码、基础码、派生语义三者都在卡上
    expect(derived?.code).toBe('UPSTREAM_STREAM_INCOMPLETE_AFTER_TOOL_SIDE_EFFECT')
    expect(derived?.baseCode).toBe('UPSTREAM_STREAM_INCOMPLETE')
    expect(baseErrorCode(derived?.code ?? '')).toBe('UPSTREAM_STREAM_INCOMPLETE')
    expect(derived?.derived).toBe('tool-side-effect')

    // 2) 三态不再共用同一句：派生卡标题/摘要有自己的现场语义
    expect(derived?.title).not.toBe(base?.title)
    expect(derived?.title).toContain('已执行工具')
    expect(derived?.summary).not.toBe(base?.summary)
    expect(derived?.summary).toContain('工具')

    // 3) 用户向与诊断分层：detail 仍是后端原文（不翻译、不加工），summary 是人类短句
    expect(derived?.detail).toBe('上游流提前结束')
    expect(derived?.summary).not.toBe(derived?.detail)
    expect(derived?.guide).toBe(base?.guide)
  })

  it('marks the AFTER_PARTIAL suffix with the incomplete-content wording', () => {
    applyLocale('zh-CN')
    const card = buildErrorCard('UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL', '缺终帧')
    expect(card?.derived).toBe('partial')
    expect(card?.baseCode).toBe('UPSTREAM_STREAM_INCOMPLETE')
    expect(card?.title).toContain('内容不完整')
    expect(card?.summary).toContain('不完整')
    expect(card?.detail).toBe('缺终帧')
  })

  /**
   * C13 / I4：工具预算耗尽有了<b>自己的终局文案</b>，且"本轮已执行工具"这条现场信息不被静默丢掉。
   *
   * <p>缺陷现场：换码前这条错误卡落通用红卡（"AI 服务暂时不可用"）；换码后若只登记基础码，
   * 派生后缀会被削掉、摘要还沿用工具卡那套"会继续回答"—— 与"整轮已失败、且可能有副作用"相反。
   */
  it('C13: tool-budget exhaustion has its own copy and keeps the tool-side-effect suffix', () => {
    applyLocale('zh-CN')
    const base = buildErrorCard('TOOL_BUDGET_EXHAUSTED', 'tool budget exhausted')
    const derived = buildErrorCard('TOOL_BUDGET_EXHAUSTED_AFTER_TOOL_SIDE_EFFECT', 'tool budget exhausted')

    expect(base).not.toBeNull()
    expect(base?.title).toContain('工具')
    expect(base?.summary).toContain('工具')
    expect(base?.summary).not.toContain('继续回答')
    expect(base?.summary).not.toBe('AI 服务暂时不可用，请稍后重试。')

    expect(derived?.code).toBe('TOOL_BUDGET_EXHAUSTED_AFTER_TOOL_SIDE_EFFECT')
    expect(derived?.baseCode).toBe('TOOL_BUDGET_EXHAUSTED')
    expect(derived?.derived).toBe('tool-side-effect')
    expect(derived?.title).toContain('已执行工具')
    expect(derived?.summary).toContain('工具')
    expect(derived?.summary).toContain('已执行')
    expect(derived?.summary).not.toContain('继续回答')

    applyLocale('en-US')
    const en = buildErrorCard('TOOL_BUDGET_EXHAUSTED_AFTER_TOOL_SIDE_EFFECT', 'tool budget exhausted')
    expect(en?.title).toContain('Tools already ran')
    expect(en?.summary.toLowerCase()).toContain('already ran')
    expect(en?.summary.toLowerCase()).toContain('tool')
    expect(en?.summary.toLowerCase()).not.toContain('continue')
    applyLocale('zh-CN')
  })

  it('keeps dedicated alert codes out of the inline card, even with a derived suffix', () => {
    expect(buildErrorCard('SESSION_BUSY', 'busy')).toBeNull()
    expect(buildErrorCard('SESSION_BUSY_AFTER_PARTIAL', 'busy')).toBeNull()
  })

  it('shows the actionable create-entry clarification instead of the generic empty-reply card', () => {
    applyLocale('zh-CN')
    const card = buildErrorCard(
      'CREATE_ENTRY_CLARIFICATION_REQUIRED',
      '未能确定配置项或筛选条件，请补充后再试。'
    )
    expect(card?.code).toBe('CREATE_ENTRY_CLARIFICATION_REQUIRED')
    expect(card?.summary).toBe('未能确定配置项或筛选条件。')
    expect(card?.summary).not.toContain('请补充后再试')
    expect(card?.title).not.toContain('本轮没有返回内容')
    expect(card?.summary).not.toContain('模型没有返回任何内容')
  })

  it('localizes the user-facing summary but never translates the diagnostic detail', () => {
    applyLocale('en-US')
    const card = buildErrorCard('UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL', 'upstream stream ended')
    expect(card?.title).toContain('Incomplete')
    expect(card?.summary).toContain('incomplete')
    expect(card?.detail).toBe('upstream stream ended')
    expect(card?.guide).toContain('try again')
  })

  it('normalizes runtime non-string code/message to empty strings without throwing', () => {
    applyLocale('zh-CN')
    const generic = buildErrorCard({} as unknown as string, 123 as unknown as string)
    expect(generic).not.toBeNull()
    expect(generic?.variant).toBe('generic')
    expect(generic?.code).toBe('')
    expect(generic?.baseCode).toBe('')
    expect(generic?.derived).toBeNull()
    expect(generic?.detail).toBe('')
    expect(generic?.summary).toBe(buildErrorCard('', '')?.summary)

    const dedicated = buildErrorCard('UPSTREAM_STREAM_ERROR', {bad: true} as unknown as string)
    expect(dedicated?.code).toBe('UPSTREAM_STREAM_ERROR')
    expect(dedicated?.baseCode).toBe('UPSTREAM_STREAM_ERROR')
    expect(dedicated?.derived).toBeNull()
    expect(dedicated?.detail).toBe('')

    const normal = buildErrorCard('UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL', '缺终帧')
    expect(normal?.code).toBe('UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL')
    expect(normal?.baseCode).toBe('UPSTREAM_STREAM_INCOMPLETE')
    expect(normal?.derived).toBe('partial')
    expect(normal?.detail).toBe('缺终帧')
  })
})
