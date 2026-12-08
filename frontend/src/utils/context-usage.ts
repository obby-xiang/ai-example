import { isFinite } from 'lodash'

/**
 * 上下文占用的展示口径（上下文统计与压缩专项批①；设计稿 §3.4(c)）。
 *
 * <h2>为什么把格式化抽成纯函数</h2>
 * pill 的三档边界（70/85/95）与 `k` 缩写规则是**逐点可错的判定**（`>=` 写成 `>` 就差一格），
 * 而这类判定一旦埋在模板里就只能靠"挂载 + 读 class"来测，读数与判定混在一起。
 * 抽出来后：判定是纯函数（逐点断言），模板只负责把结果贴到 class 上。
 *
 * <h2>数字纪律</h2>
 * - `< 1000` 不缩写（"842 tokens" 比 "0.8k" 可读且不会被误读成 800）；
 * - `>= 1000` 用 `k`，**保留一位**、整数不补 `.0`（84.2k / 84k / 128k）；
 * - 百分比由**服务端**算（一位小数），前端不重复折算 —— 前后端各 round 一次会出现同源分歧。
 */

/**
 * 三档换色的阈值：70 / 85 / 95（设计稿 §3.4(c) 逐字）。
 *
 * <p>与后端 `app.ai.context.l1-percent` 是**语义对齐但不是同一个配置**：界面分档是为了"读到进度"，
 * 后端阈值是为了"判定压缩"，两者可以独立调；共用一个键会把"界面换色"绑死在"何时压缩"上。
 */
export const CONTEXT_TIER_WARN = 70

export const CONTEXT_TIER_HIGH = 85

export const CONTEXT_TIER_DANGER = 95

export type ContextTier = 'none' | 'safe' | 'warn' | 'high' | 'danger'

/** token 数的缩写（见文件头"数字纪律"）。 */
export function formatTokens(tokens: number): string {
  const value = isFinite(tokens) ? Math.max(0, Math.trunc(tokens)) : 0
  if (value < 1000) {
    return String(value)
  }
  const scaled = value / 1000
  const oneDecimal = Math.round(scaled * 10) / 10
  return `${Number.isInteger(oneDecimal) ? oneDecimal.toFixed(0) : oneDecimal.toFixed(1)}k`
}

/**
 * 档位判定（边界逐点：69→safe、70→warn、84→warn、85→high、94→high、95→danger）。
 *
 * @param percent 服务端给的百分比；null = 上限未知/未测 ⇒ `none`（不换色、不显示百分比）
 */
export function contextTier(percent: number | null): ContextTier {
  if (percent === null || !isFinite(percent)) {
    return 'none'
  }
  if (percent >= CONTEXT_TIER_DANGER) {
    return 'danger'
  }
  if (percent >= CONTEXT_TIER_HIGH) {
    return 'high'
  }
  if (percent >= CONTEXT_TIER_WARN) {
    return 'warn'
  }
  return 'safe'
}

/** 档位 → 药丸配色（全 Tailwind；与面板既有配色族同源：灰/琥珀/橙/红）。 */
export function tierClass(tier: ContextTier): string {
  switch (tier) {
    case 'warn':
      return 'border-[#f0d9a8] bg-[#fff8e6] text-[#9a6700]'
    case 'high':
      return 'border-[#ffd8b5] bg-[#fff1e5] text-[#bc4c00]'
    case 'danger':
      return 'border-[#ffcecb] bg-[#ffebe9] text-[#d1242f]'
    case 'none':
    case 'safe':
    default:
      return 'border-[#e3e6ea] bg-white text-[#57606a]'
  }
}

/** 百分比展示：整数不带小数（66%），非整数保留一位（65.8%）。 */
export function formatPercent(percent: number): string {
  if (!isFinite(percent)) {
    return '0'
  }
  const rounded = Math.round(percent * 10) / 10
  return Number.isInteger(rounded) ? String(rounded) : rounded.toFixed(1)
}
