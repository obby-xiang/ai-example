import { describe, expect, it } from 'vitest'
import { ExcelWorkbookMetaCache } from '@/utils/excel-ai-tools'
import type { SheetTable } from '@/types/excel-ai'

describe('ExcelWorkbookMetaCache 最小结构元数据', () => {
    it('只保存结构元数据，不保存 rows/texts/formulas 或任何单元格内容', () => {
        const cache = new ExcelWorkbookMetaCache()
        const sensitive: SheetTable[] = [
            {
                sheetName: 'Sheet1',
                sheetIndex: 0,
                headers: ['SENSITIVE-HEADER'],
                rows: [['SECRET-CELL-VALUE']],
                texts: [['SECRET-DISPLAY-TEXT']],
                formulas: [['SECRET-FORMULA']]
            },
            {sheetName: '_Aux', sheetIndex: 1, headers: ['h'], rows: [['SECRET-AUX']]}
        ]
        cache.remember('7:DEMO', sensitive, {sheetName: 'Sheet1', sheetIndex: 0})

        const meta = cache.get('7:DEMO')
        const serialized = JSON.stringify(meta)
        expect(serialized).not.toContain('SECRET')
        expect(serialized).not.toContain('SENSITIVE')
        expect(serialized).not.toContain('"rows"')
        expect(serialized).not.toContain('"texts"')
        expect(serialized).not.toContain('"formulas"')
        expect(meta?.sheets).toEqual([
            {sheetName: 'Sheet1', sheetIndex: 0, dataRowCount: 1, colCount: 1},
            {sheetName: '_Aux', sheetIndex: 1, dataRowCount: 1, colCount: 1}
        ])
        expect(meta?.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
        expect(meta?.dataSheet).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
    })

    it('预检只依据结构：辅助 sheet + Range 或越界 Range 拒绝，合法数据表 Range 通过', () => {
        const cache = new ExcelWorkbookMetaCache()
        cache.remember('7:DEMO', [
            {sheetName: 'Sheet1', sheetIndex: 0, headers: ['name'], rows: [['a']]},
            {sheetName: '_Aux', sheetIndex: 1, headers: ['name'], rows: [['aux']]}
        ], {sheetName: 'Sheet1', sheetIndex: 0})

        expect(cache.preflight({workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}})).toBe(true)
        expect(cache.preflight({
            workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 0,
            range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(true)
        expect(cache.preflight({
            workbookId: '7:DEMO', sheetName: '_Aux', sheetIndex: 1,
            range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
        expect(cache.preflight({
            workbookId: '7:DEMO', range: {row: 5, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
    })

    it('切换 Workbook 清理旧缓存后旧资格不再可用，新缓存可重新建立', () => {
        const cache = new ExcelWorkbookMetaCache()
        cache.remember('7:DEMO', [{sheetName: 'Sheet1', sheetIndex: 0, headers: ['name'], rows: [['a']]}],
            {sheetName: 'Sheet1', sheetIndex: 0})
        cache.remember('7:OTHER', [{sheetName: 'OtherSheet', sheetIndex: 0, headers: ['name'], rows: [['b']]}],
            {sheetName: 'OtherSheet', sheetIndex: 0})
        expect(cache.size()).toBe(2)

        cache.clear()
        expect(cache.size()).toBe(0)
        expect(cache.get('7:DEMO')).toBeNull()
        expect(cache.preflight({workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}))
            .toBe(false)

        cache.remember('7:OTHER', [{sheetName: 'OtherSheet', sheetIndex: 0, headers: ['name'], rows: [['b']]}],
            {sheetName: 'OtherSheet', sheetIndex: 0})
        expect(cache.preflight({workbookId: '7:OTHER', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}))
            .toBe(true)
    })
})
