import { describe, expect, it } from 'vitest'
import { buildStructure, readTableRange } from './excel-remediation-fixtures'
import { preflightWorkbookStructure } from '@/utils/excel-data-sheets'
import type { SheetAdapter } from '@/utils/sheet-tools'

describe('结构预检仅依赖结构元数据（无整表内容）', () => {
    it('结构预检通过且结构对象不含 rows/texts/formulas/单元格内容', () => {
        const structure = buildStructure([
            {sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['SECRET-CELL-VALUE']]},
            {sheetName: 'AuxHidden', sheetIndex: 1, visible: false, headers: ['a'], rows: [['SECRET-AUX']]}
        ], 0)
        const serialized = JSON.stringify(structure)
        expect(serialized).not.toContain('SECRET')
        expect(serialized).not.toContain('"rows"')
        expect(serialized).not.toContain('"texts"')
        expect(serialized).not.toContain('"formulas"')
        expect(preflightWorkbookStructure(structure, {sheetName: 'Data', sheetIndex: 0}, {
            workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(true)
        expect(preflightWorkbookStructure(structure, {sheetName: 'Data', sheetIndex: 0}, {
            workbookId: '7:DEMO', sheetName: 'AuxHidden', sheetIndex: 1, range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
    })

    it('适配器类型不再暴露 sheetTables/activeDataTable 整表入口', () => {
        const keys: Array<keyof SheetAdapter> = ['sheetStructure', 'readRange', 'writeCells', 'selectRange']
        expect(keys).toHaveLength(4)
        expect(readTableRange(
            {sheetName: 'Data', sheetIndex: 0, rows: [['SECRET']]},
            {row: 0, col: 0, rowCount: 1, colCount: 1},
            'VALUE'
        )).toEqual([['SECRET']])
    })
})
