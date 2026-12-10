/**
 * 表单错误码的中英文案覆盖（I3）。
 *
 * `FormRenderer.issueText` 先查 `ai.gf.errors.<code>`，**缺键（未实现/未知码）回落到同一份 locale 的
 * `ai.gf.errors.UNKNOWN_ERROR`** —— 兜底是本地化的，不会把后端中文 prose 直接吐到英文界面。本 spec 钉住：
 * 1. 现行真实码（`VALUE_* / RESULT_UNKNOWN_FIELD / UNKNOWN_ERROR`，共 7 个）在中英两份 locale 都有键且非空；
 * 2. `ai.gf.errors` 两份 locale 键集相等（`gf-i18n.spec.ts` 覆盖整棵 `ai.gf`，这里单独钉错误码面）；
 * 3. 每个错误码的占位符集合一致（漏 `{label}` 会让英文文案里出现"字面量"或丢失字段名）；
 * 4. **英文值不含中文** —— 即"英文界面永不显示中文"；
 * 5. 未实现的"新码"（`FIELD_STEP_INVALID` / `FIELD_NUMBER_BOUND_INVALID`）**不得为消红扩产品**：
 *    两份 locale 都不建键，渲染期按 `UNKNOWN_ERROR` 逐语言兜底。
 */
import { describe, expect, it } from 'vitest'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'

const CJK = /[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]/

function errorsOf(tree: unknown): Record<string, string> {
  const root = tree as { ai?: { gf?: { errors?: Record<string, string> } } }
  return root.ai?.gf?.errors ?? {}
}

function placeholders(text: string): string[] {
  return [...text.matchAll(/\{(\w+)\}/g)].map((match) => match[1] ?? '').sort()
}

const ZH = errorsOf(zhCN)
const EN = errorsOf(enUS)

/** 现行真实码（FormRenderer.issueText 的查表面）：7 个。 */
const REAL_CODES = [
  'VALUE_REQUIRED_MISSING',
  'VALUE_TOO_LONG',
  'VALUE_OUT_OF_OPTIONS',
  'VALUE_DUPLICATE',
  'VALUE_TYPE_MISMATCH',
  'RESULT_UNKNOWN_FIELD',
  'UNKNOWN_ERROR'
] as const

/**
 * 前后端均不存在、也不得为消红新增的"预期新码"：两份 locale 都不建键，
 * 渲染期由 `issueText` 的 `te()` 未命中分支回落到 `UNKNOWN_ERROR`（逐语言文案）。
 */
const UNIMPLEMENTED_CODES = ['FIELD_STEP_INVALID', 'FIELD_NUMBER_BOUND_INVALID'] as const

describe('GF 错误码双语（I3）', () => {
  it('现行 7 个错误码在中英两份 locale 都有键且非空', () => {
    for (const code of REAL_CODES) {
      expect(ZH[code], `zh-CN 缺 ${code}`).toBeTypeOf('string')
      expect(EN[code], `en-US 缺 ${code}`).toBeTypeOf('string')
      expect(ZH[code]?.trim()).not.toBe('')
      expect(EN[code]?.trim()).not.toBe('')
    }
    // 反向：locale 里不存在"测试臆造的码"（那属于未实现能力，见下方兜底用例）
    expect(Object.keys(ZH)).not.toContain('FIELD_STEP_INVALID')
  })

  it('英文错误文案不含中文（否则等于回落后端中文 prose）', () => {
    for (const code of REAL_CODES) {
      expect(EN[code], `en-US ${code} 必须是英文`).not.toMatch(CJK)
      expect(EN[code]).toMatch(/[A-Za-z]/)
    }
    // 回归面：整个 errors 子树都不许出现中文
    const withChinese = Object.entries(EN)
      .filter(([, value]) => CJK.test(value))
      .map(([code]) => code)
    expect(withChinese).toEqual([])
  })

  it('中文文案是本地语言（不是键名/占位）', () => {
    for (const code of REAL_CODES) {
      expect(ZH[code]).toMatch(CJK)
    }
  })

  it('未实现码不建键：渲染期回落到本地的 UNKNOWN_ERROR（双语兜底）', () => {
    for (const code of UNIMPLEMENTED_CODES) {
      expect(ZH[code], `zh-CN 不应存在 ${code}`).toBeUndefined()
      expect(EN[code], `en-US 不应存在 ${code}`).toBeUndefined()
    }
    // 兜底键在两份 locale 都存在，且各自是本语言 —— 未知码不会显示裸键名，也不会把中文推进英文界面
    expect(ZH.UNKNOWN_ERROR).toMatch(CJK)
    expect(EN.UNKNOWN_ERROR).not.toMatch(CJK)
    expect(EN.UNKNOWN_ERROR).toMatch(/[A-Za-z]/)
    expect(EN.UNKNOWN_ERROR).not.toContain('ai.gf.errors.')
  })

  it('中英 errors 键集与占位符一致', () => {
    expect(Object.keys(EN).sort()).toEqual(Object.keys(ZH).sort())
    for (const code of Object.keys(ZH)) {
      expect(placeholders(EN[code] ?? ''), `占位符不一致：${code}`)
        .toEqual(placeholders(ZH[code] ?? ''))
    }
  })
})
