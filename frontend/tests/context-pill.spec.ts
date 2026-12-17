/**
 * 上下文占用药丸（UI/R 组：C-31…C-34；上下文统计与压缩专项批①）。
 *
 * <h2>为什么先测纯函数</h2>
 * 三档边界（70/85/95）与 `k` 缩写是"逐点可错"的判定：`>=` 写成 `>` 只差一格，而挂载后读 class
 * 的用例很难把这种差写成可读的失败信息。判定抽到 `utils/context-usage.ts` 后，边界是 6 个断言点的
 * 表格；组件用例只负责"把判定结果贴到 DOM 上"。
 *
 * <h2>断言面</h2>
 * <ol>
 * <li>C-31 文本格式：`66% · 84k/128k`，1000 以下不缩写、`k` 保留一位（整数不补 .0）；</li>
 * <li>C-32 三档色：69/70、84/85、94/95 逐点（边界归高档）；</li>
 * <li>C-33 `≈` 与未知上限两态：估算带 `≈`；上限未知只显示已用；</li>
 * <li>C-34 分项 popover：七项顺序稳定、`free<0` 显示"已超 +N"。</li>
 * </ol>
 */
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { applyLocale, i18n } from '@/locales'

const api = vi.hoisted(() => ({
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

import ContextPill from '@/components/AiPanel/ContextPill.vue'
import { useAiStore } from '@/stores/ai'
import type { ContextUsage } from '@/types/ai'
import {
  CONTEXT_TIER_DANGER,
  CONTEXT_TIER_HIGH,
  CONTEXT_TIER_WARN,
  contextTier,
  formatPercent,
  formatTokens,
  tierClass
} from '@/utils/context-usage'

const measured = (used: number, limit: number | null, est = false): ContextUsage => ({
  usedTokens: used,
  limitTokens: limit,
  percent: limit === null ? null : Math.round((used * 1000) / limit) / 10,
  level: 'none',
  est,
  circuit: 'closed'
})

describe('formatTokens（C-31：k 缩写纪律）', () => {
  it('1000 以下不缩写', () => {
    expect(formatTokens(0)).toBe('0')
    expect(formatTokens(999)).toBe('999')
  })

  it('k 保留一位、整数不补 .0', () => {
    expect(formatTokens(1000)).toBe('1k')
    expect(formatTokens(1500)).toBe('1.5k')
    expect(formatTokens(84213)).toBe('84.2k')
    expect(formatTokens(128000)).toBe('128k')
    expect(formatTokens(1250)).toBe('1.3k')
  })
})

describe('contextTier（C-32：三档边界逐点）', () => {
  it('阈值常量与设计稿一致', () => {
    expect([CONTEXT_TIER_WARN, CONTEXT_TIER_HIGH, CONTEXT_TIER_DANGER]).toEqual([70, 85, 95])
  })

  it('69/70、84/85、94/95 逐点切换（边界归高档）', () => {
    expect(contextTier(0)).toBe('safe')
    expect(contextTier(69)).toBe('safe')
    expect(contextTier(70)).toBe('warn')
    expect(contextTier(84)).toBe('warn')
    expect(contextTier(85)).toBe('high')
    expect(contextTier(94)).toBe('high')
    expect(contextTier(95)).toBe('danger')
    expect(contextTier(100)).toBe('danger')
  })

  it('上限未知/未测 ⇒ none（不换色）', () => {
    expect(contextTier(null)).toBe('none')
  })

  it('每档配色互不相同（防"换了档但看着一样"）', () => {
    const classes = (['safe', 'warn', 'high', 'danger'] as const).map((tier) => tierClass(tier))
    expect(new Set(classes).size).toBe(4)
    expect(tierClass('none')).toBe(tierClass('safe'))
  })
})

describe('formatPercent（C-31）', () => {
  it('整数百分比不带小数', () => {
    expect(formatPercent(66)).toBe('66')
  })
})

describe('P10 数值边界（X-1…X-3）', () => {
  it('token 非有限/负数、百分比 null/NaN/Infinity 与档位边界保持原出口', () => {
    expect(formatTokens(Number.NaN)).toBe('0')
    expect(formatTokens(Number.POSITIVE_INFINITY)).toBe('0')
    expect(formatTokens(-5)).toBe('0')
    expect(formatTokens(999)).toBe('999')
    expect(formatTokens(1000)).toBe('1k')
    expect(contextTier(null)).toBe('none')
    expect(contextTier(Number.NaN)).toBe('none')
    expect(contextTier(Number.POSITIVE_INFINITY)).toBe('none')
    expect(contextTier(0)).toBe('safe')
    expect(contextTier(70)).toBe('warn')
    expect(contextTier(95)).toBe('danger')
    expect(formatPercent(Number.NaN)).toBe('0')
    expect(formatPercent(Number.NEGATIVE_INFINITY)).toBe('0')
    expect(formatPercent(65.8)).toBe('65.8')
  })
})

describe('组件（C-33 / C-34 的 DOM 面）', () => {
  beforeAll(async () => {
    await import('@/components/AiPanel/ContextPill.vue')
  }, 30_000)

  beforeEach(() => {
    setActivePinia(createPinia())
    api.getContext.mockReset()
  })

  it('无数据也显示中性轨道圆环：一行「暂无上下文占用」，无文字、无 value', async () => {
    const wrapper = mount(ContextPill)
    await flushPromises()

    const pill = wrapper.find('[data-testid="context-pill"]')
    // 圆环始终在场（不再是"没数据就整块消失"）
    expect(pill.exists()).toBe(true)
    expect(pill.attributes('data-tier')).toBe('none')
    expect(pill.element.hasAttribute('value')).toBe(false)
    // 默认态没有任何可见文字；唯一读数是一行 tooltip
    expect(pill.text()).toBe('')
    const tip = wrapper.find('[data-testid="context-ring-tip"]')
    expect(tip.exists()).toBe(true)
    expect(tip.text()).toBe('暂无上下文占用')
    expect(pill.attributes('aria-label')).toBe('暂无上下文占用')
    // 与发送钮的间距 = 父容器 gap 6px + 圆环自身 18px = 24px
    expect(wrapper.classes()).toContain('mr-[18px]')
  })

  it('原生 title 退场：自定义 tooltip 单行 + 箭头 + 仅键盘聚焦出气泡，aria-label 同文案', async () => {
    const store = useAiStore()
    store.contextUsage = measured(84213, 128000)
    const wrapper = mount(ContextPill)
    await flushPromises()

    const pill = wrapper.find('[data-testid="context-pill"]')
    // 原生 title 会出第二套不可样式化的气泡 ⇒ 必须没有
    expect(pill.attributes('title')).toBeUndefined()
    // 唯一可聚焦点是外层触发槽（group）：只有 :focus-visible 才亮 ⇒ 鼠标点击不会把气泡钉住
    expect(wrapper.attributes('tabindex')).toBe('0')
    expect(wrapper.attributes('role')).toBe('group')
    expect(wrapper.attributes('aria-label')).toBe('上下文占用 65.8%')
    expect(pill.attributes('tabindex')).toBeUndefined()
    expect(pill.attributes('aria-label')).toBe('上下文占用 65.8%')

    const tip = wrapper.find('[data-testid="context-ring-tip"]')
    expect(tip.text()).toBe('上下文占用 65.8%')
    expect(tip.attributes('aria-hidden')).toBe('true')
    // 项目同款深色气泡：单行 + 深底 + 悬停/键盘聚焦渐显 + 箭头
    expect(tip.classes()).toContain('whitespace-nowrap')
    expect(tip.classes()).toContain('bg-[#1f2328]')
    expect(tip.classes()).toContain('group-hover/tip:opacity-100')
    expect(tip.classes()).toContain('group-focus-visible/tip:opacity-100')
    // focus-within 会把"点击聚焦"也算进来 ⇒ 气泡被钉住，必须没有
    expect(tip.classes()).not.toContain('group-focus-within/tip:opacity-100')
    const arrow = tip.find('.tip-arrow')
    expect(arrow.exists()).toBe(true)
    expect(arrow.attributes('aria-hidden')).toBe('true')
    // 圆环自身仍然没有可见文字
    expect(pill.text()).toBe('')
  })

  it('渲染为圆环：无可见文字、一行 tooltip、点击不展开、progress value 正确', async () => {
    const store = useAiStore()
    store.contextUsage = measured(84213, 128000)
    const wrapper = mount(ContextPill)
    await flushPromises()

    const pill = wrapper.find('[data-testid="context-pill"]')
    // 语义源是原生 <progress>，不是按钮
    expect(pill.element.tagName).toBe('PROGRESS')
    expect(wrapper.find('button').exists()).toBe(false)
    // 默认态无任何可见文字（不出已用/上限/占比三件，也不出七项）
    expect(pill.text()).toBe('')
    // 圆环读的就是占比本身
    expect(pill.attributes('value')).toBe('65.8')
    expect(pill.attributes('max')).toBe('100')
    expect(pill.attributes('data-tier')).toBe('safe')
    // hover 只有一行（气泡与 aria-label 同源），不含已用/上限/占比三件
    const label = pill.attributes('aria-label') ?? ''
    expect(label).toBe('上下文占用 65.8%')
    expect(label).not.toMatch(/[\r\n]/)
    expect(label).not.toContain('84.2k')
    expect(label).not.toContain('128k')
    expect(wrapper.find('[data-testid="context-ring-tip"]').text()).toBe(label)

    // 点击不展开：不拉端点、不出详情、不留展开态 a11y 属性
    await pill.trigger('click')
    await flushPromises()
    expect(api.getContext).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid^="context-row-"]').exists()).toBe(false)
    expect(pill.attributes('aria-expanded')).toBeUndefined()
    expect(pill.attributes('aria-haspopup')).toBeUndefined()
  })

  it('未知上限：圆环不确定态（无 value、不谎报 0%），档位 none、tooltip 只说已用', async () => {
    const store = useAiStore()
    store.contextUsage = measured(84213, null)
    const wrapper = mount(ContextPill)
    await flushPromises()

    const pill = wrapper.find('[data-testid="context-pill"]')
    expect(pill.text()).toBe('')
    expect(pill.attributes('data-tier')).toBe('none')
    // 没有分母就没有占比：不写 value（原生不确定态），视觉只剩轨道，绝不用 0 冒充
    expect(pill.element.hasAttribute('value')).toBe(false)
    expect(pill.attributes('aria-label')).toBe('上下文已用 84.2k tokens')
    expect(wrapper.find('[data-testid="context-ring-tip"]').text()).toBe('上下文已用 84.2k tokens')
  })

  it('估算态 tooltip 带「约」（估的数必须一眼看出来）', async () => {
    applyLocale('zh-CN')
    const store = useAiStore()
    store.contextUsage = measured(84213, 128000, true)
    const wrapper = mount(ContextPill)
    await flushPromises()

    const pill = wrapper.find('[data-testid="context-pill"]')
    expect(pill.attributes('aria-label')).toBe('上下文占用 约65.8%')
    expect(wrapper.find('[data-testid="context-ring-tip"]').text()).toBe('上下文占用 约65.8%')
    expect(pill.text()).toBe('')
    wrapper.unmount()
  })

  it('P10 percent 值域：null/undefined/NaN/Infinity 不确定态，0 与超界钳制不变', async () => {
    const store = useAiStore()
    const base = measured(0, 100)
    for (const percent of [null, undefined, Number.NaN, Number.POSITIVE_INFINITY]) {
      store.contextUsage = {...base, percent: percent as number | null}
      const wrapper = mount(ContextPill)
      await flushPromises()
      const pill = wrapper.find('[data-testid="context-pill"]')
      expect(pill.element.hasAttribute('value')).toBe(false)
      expect(pill.attributes('data-tier')).toBe('none')
      wrapper.unmount()
    }
    for (const [percent, expected] of [[0, '0'], [150, '100']] as const) {
      store.contextUsage = {...base, percent}
      const wrapper = mount(ContextPill)
      await flushPromises()
      expect(wrapper.find('[data-testid="context-pill"]').attributes('value')).toBe(expected)
      wrapper.unmount()
    }
  })

  it('缺键时不回退组件内硬编码中文，按 vue-i18n 缺键行为返回 key 原文', async () => {
    applyLocale('zh-CN')
    const original = i18n.global.getLocaleMessage('zh-CN')
    const missing = JSON.parse(JSON.stringify(original)) as typeof original
    delete (missing as unknown as { ai: { context: Record<string, string> } }).ai.context.pillEmpty
    i18n.global.setLocaleMessage('zh-CN', missing)
    const store = useAiStore()
    store.contextUsage = null
    try {
      const wrapper = mount(ContextPill)
      await flushPromises()
      const tip = wrapper.find('[data-testid="context-ring-tip"]')
      // 新实现直接使用 t('ai.context.pillEmpty')：缺键返回 key 原文，不再出现旧硬编码中文
      expect(tip.text()).toBe('ai.context.pillEmpty')
      expect(tip.text()).not.toBe('暂无上下文占用')
      wrapper.unmount()
    } finally {
      i18n.global.setLocaleMessage('zh-CN', original)
      applyLocale('zh-CN')
    }
  })

  it('英文界面 tooltip 走 en-US 一行文案', async () => {
    applyLocale('en-US')
    const store = useAiStore()
    store.contextUsage = measured(84213, 128000)
    const wrapper = mount(ContextPill)
    await flushPromises()

    const pill = wrapper.find('[data-testid="context-pill"]')
    const label = pill.attributes('aria-label') ?? ''
    expect(label).toBe('Context usage 65.8%')
    expect(label).not.toContain('已用')
    expect(wrapper.find('[data-testid="context-ring-tip"]').text()).toBe(label)
    expect(pill.text()).toBe('')
    wrapper.unmount()
  })
})
