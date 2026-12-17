import { describe, expect, it } from 'vitest'
import JSZip from 'jszip'
import { buildRowsXlsxBlob, safeSheetName } from '@/utils/excel'
import type { ConfigField } from '@/types/definition'

const FAMILY_ZWJ = '\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66'
const SKIN_TONE = '\uD83D\uDC4B\uD83C\uDFFD'
const FLAG = '\uD83C\uDDE8\uD83C\uDDF3'
const KEYCAP = '1\uFE0F\u20E3'
const TAG = '\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F'

const FIELDS: ConfigField[] = [
  {
    defCode: 'DEMO',
    code: 'sku',
    label: 'sku',
    fieldType: 'STRING',
    required: false,
    key: false,
    sortOrder: 1,
    optionsJson: null
  }
]

function hasUnpairedSurrogate(text: string): boolean {
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i)
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = text.charCodeAt(i + 1)
      if (!(next >= 0xdc00 && next <= 0xdfff)) {
        return true
      }
      i += 1
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      return true
    }
  }
  return false
}

describe('safeSheetName：31 code unit 内保留完整字素', () => {
  it('保留非法字符替换、默认值与 31 个 ASCII', () => {
    expect(safeSheetName(null)).toBe('Sheet1')
    expect(safeSheetName(undefined)).toBe('Sheet1')
    expect(safeSheetName('')).toBe('Sheet1')
    expect(safeSheetName('bad\\/?*[]:')).toBe('bad_______')
    expect(safeSheetName('A'.repeat(31))).toBe('A'.repeat(31))
    expect(safeSheetName('A'.repeat(32))).toBe('A'.repeat(31))
  })

  it('30 ASCII + 非 BMP emoji 时回退到完整 ASCII 前缀', () => {
    const result = safeSheetName('A'.repeat(30) + '😀')
    expect(result).toBe('A'.repeat(30))
    expect(result.length).toBeLessThanOrEqual(31)
    expect(hasUnpairedSurrogate(result)).toBe(false)
  })

  it('组合字符、ZWJ、肤色、国旗、keycap、tag 均在字素边界截断', () => {
    expect(safeSheetName('A'.repeat(30) + 'e\u0301')).toBe('A'.repeat(30))
    expect(safeSheetName('A'.repeat(29) + FAMILY_ZWJ)).toBe('A'.repeat(29))
    expect(safeSheetName('A'.repeat(29) + SKIN_TONE)).toBe('A'.repeat(29))
    expect(safeSheetName('A'.repeat(29) + FLAG)).toBe('A'.repeat(29))
    expect(safeSheetName('A'.repeat(29) + KEYCAP)).toBe('A'.repeat(29))
    expect(safeSheetName('A'.repeat(29) + TAG)).toBe('A'.repeat(29))
    for (const name of [
      'A'.repeat(30) + 'e\u0301',
      'A'.repeat(29) + FAMILY_ZWJ,
      'A'.repeat(29) + SKIN_TONE,
      'A'.repeat(29) + FLAG,
      'A'.repeat(29) + KEYCAP,
      'A'.repeat(29) + TAG
    ]) {
      const result = safeSheetName(name)
      expect(result.length).toBeLessThanOrEqual(31)
      expect(hasUnpairedSurrogate(result)).toBe(false)
    }
  })

  it('恰好 31 code unit 的完整字素保持不变', () => {
    const exact = 'A'.repeat(27) + FLAG
    expect(exact.length).toBe(31)
    expect(safeSheetName(exact)).toBe(exact)
  })

  it('首个字素超过 31 code unit 时回退 Sheet1', () => {
    const longCluster = 'e' + '\u0301'.repeat(40)
    expect(longCluster.length).toBeGreaterThan(31)
    expect(safeSheetName(longCluster)).toBe('Sheet1')
  })

  it('JSZip 解包工作簿确认 sheet name 未切碎字素', async () => {
    const input = 'A'.repeat(30) + '😀'
    const blob = await buildRowsXlsxBlob(FIELDS, [], { defCode: 'DEMO', sheetName: input })
    const zip = await JSZip.loadAsync(await blob.arrayBuffer())
    const workbookXml = await zip.file('xl/workbook.xml')!.async('string')
    const match = /<sheet name="([^"]*)"/.exec(workbookXml)
    expect(match).not.toBeNull()
    const sheetName = match![1]
    expect(sheetName).toBe('A'.repeat(30))
    expect(sheetName.length).toBeLessThanOrEqual(31)
    expect(hasUnpairedSurrogate(sheetName)).toBe(false)
  })
})
