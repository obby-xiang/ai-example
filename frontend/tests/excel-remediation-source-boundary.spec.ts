import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
    FIND_DEFAULT_PAGE_SIZE,
    FIND_MAX_PAGE_SIZE,
    FIND_SCAN_BLOCK_ROWS,
    HISTORY_MAX_PLANS,
    HISTORY_MAX_PLAN_CELLS,
    HISTORY_MAX_TOTAL_CELLS,
    REPLACE_BLOCK_ROWS,
    REPLACE_MAX_PLAN_CELLS,
    REPLACE_MAX_UPDATES
} from '@/utils/excel-ai-plans'

function source(relative: string): string {
    return readFileSync(resolve(process.cwd(), relative), 'utf8')
}

describe('整改边界静态锁：移除全表物化/旧通配符链', () => {
    it('SpreadGrid/excel-ai-tools/sheet-tools/ExcelEditorView 不再保留整表物化入口', () => {
        const grid = source('src/components/SpreadGrid.vue')
        expect(grid).not.toContain('readSheetTable')
        expect(grid).not.toContain('sheetTables')
        expect(grid).not.toContain('activeDataTable')
        expect(grid).toContain('sheetStructure')
        expect(grid).toContain('readRange')
        const tools = source('src/utils/excel-ai-tools.ts')
        expect(tools).not.toContain('wildcardRegex')
        expect(tools).not.toContain('JSON.stringify(current.rows)')
        expect(tools).not.toContain('activeDataTable')
        expect(tools).not.toContain('sheetTables')
        expect(tools).toContain('reserveHistoryCapacity')
        expect(tools).toContain('writeGuard')
        const sheetTools = source('src/utils/sheet-tools.ts')
        expect(sheetTools).not.toContain('sheetTables?')
        expect(sheetTools).not.toContain('activeDataTable?')
        expect(sheetTools).toContain('sheetStructure?')
        expect(sheetTools).toContain('readRange?')
        const view = source('src/views/ExcelEditorView.vue')
        expect(view).not.toContain('workbookMetaCache')
        expect(view).not.toContain('sheetTables')
        expect(view).not.toContain('activeDataTable')
        expect(view).toContain('setExcelWorkbookContext')
        expect(view).toContain('clearExcelWorkbookContext')
        expect(view).toContain('loadWorkbookStructureOnly')
        expect(view).toContain('preflightWorkbookStructure')
    })

    it('容量常量与定稿一致', () => {
        expect(FIND_DEFAULT_PAGE_SIZE).toBe(50)
        expect(FIND_MAX_PAGE_SIZE).toBe(100)
        expect(FIND_SCAN_BLOCK_ROWS).toBe(500)
        expect(REPLACE_MAX_PLAN_CELLS).toBe(5000)
        expect(REPLACE_BLOCK_ROWS).toBe(500)
        expect(REPLACE_MAX_UPDATES).toBe(1000)
        expect(HISTORY_MAX_PLANS).toBe(50)
        expect(HISTORY_MAX_PLAN_CELLS).toBe(5000)
        expect(HISTORY_MAX_TOTAL_CELLS).toBe(100000)
    })

    it('OOXML 结构读取仅解析 workbook/rels/dimension，不调用 sheetData 或整本 Workbook JSON', () => {
        const ooxml = source('src/utils/excel-ooxml-structure.ts')
        expect(ooxml).not.toContain('getValue(')
        expect(ooxml).not.toContain('getCell(')
        expect(ooxml).not.toContain('readRows')
        expect(ooxml).not.toContain('fromJSON')
        expect(ooxml).not.toContain('toJSON')
        expect(ooxml).toContain('dimension')
        expect(ooxml).toContain('internalStream')
        const preflight = source('src/utils/excel-workbook-preflight.ts')
        expect(preflight).not.toContain('createElement')
        expect(preflight).not.toContain('fromJSON')
        expect(preflight).not.toContain('new GC')
    })
})
