import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { registerExcelAiTools, type ExcelAiHost } from '@/utils/excel-ai-tools'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ActiveSheetRef } from '@/types/excel-ai'
import type { FixtureSheet } from './excel-remediation-fixtures'
import { buildStructure, readTableRange, sheetColCount } from './excel-remediation-fixtures'

vi.mock('@/router', () => ({
    default: { push: async () => undefined },
    ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

function makeHost(options: {partial?: boolean} = {}) {
    const table: FixtureSheet = {sheetName: 'Sheet1', sheetIndex: 0, headers: ['name', 'code'], rows: [['Alpha', 'A-1'], ['Beta', 'B-1']]}
    const auxTable: FixtureSheet = {sheetName: 'AuxSheet', sheetIndex: 1, visible: false, headers: ['name', 'code'], rows: [['Aux', 'X-1']]}
    const state = {
        table,
        auxTable,
        active: {sheetName: 'Sheet1', sheetIndex: 0} as ActiveSheetRef,
        version: 1,
        writes: [] as Array<{row: number; col: number; value: unknown}>,
        partial: options.partial ?? false
    }
    const sheets = (): FixtureSheet[] => [state.table, state.auxTable]
    const host: ExcelAiHost = {
        workbooks: () => [{workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'}],
        currentWorkbookId: () => '7:DEMO',
        workbookName: () => '演示配置',
        workbookInstanceId: () => 'wb-1',
        loadGeneration: () => 1,
        contentVersion: () => state.version,
        activeSheet: () => state.active,
        structure: () => buildStructure(sheets(), state.active.sheetIndex),
        readRange: (sheetRef, range, target) => {
            const sheet = sheets().find((item) =>
                item.sheetIndex === sheetRef.sheetIndex && item.sheetName === sheetRef.sheetName)
            if (!sheet || sheet.visible === false) {
                return null
            }
            if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
                || range.row + range.rowCount > sheet.rows.length
                || range.col + range.colCount > sheetColCount(sheet)) {
                return null
            }
            return readTableRange(sheet, range, target)
        },
        navigateToWorkbook: async () => undefined,
        selectSheet: async (ref) => {
            const hit = sheets().find((sheet) => sheet.sheetName === ref.sheetName && sheet.sheetIndex === ref.sheetIndex)
            if (!hit) {
                return false
            }
            state.active = {...ref}
            return true
        },
        selectRange: () => true,
        writeCells: (updates) => {
            state.writes.push(...updates.map((update) => ({...update})))
            const toApply = state.partial ? updates.slice(0, 1) : updates
            const applied: typeof updates = []
            for (const update of toApply) {
                const row = state.table.rows[update.row] ?? []
                row[update.col] = String(update.value)
                state.table.rows[update.row] = row
                applied.push(update)
            }
            if (applied.length > 0) {
                state.version += 1
            }
            return state.partial ? {applied, error: new Error('partial')} : {applied}
        }
    }
    return {host, state}
}

async function run(name: string, args: Record<string, unknown>) {
    const execution = await executeFrontendTool({name, args, budgetMs: 5_000})
    return {execution, parsed: JSON.parse(execution.result) as Record<string, unknown>}
}

beforeEach(() => {
    setActivePinia(createPinia())
    useWorkspaceStore().enterPage({pageId: 'excel-editor', page: 'excel-editor', taskId: 7})
})

describe('excel_find 本地查找', () => {
    it('全部条件与 0 匹配都只返回 completed + localQueryId，匹配信息只留在本地', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_find', {
                workbookId: '7:DEMO',
                sheetName: 'Sheet1',
                sheetIndex: 0,
                range: {row: 0, col: 0, rowCount: 2, colCount: 2},
                searchString: 'a',
                matchCase: false,
                wholeCell: false,
                useWildcard: true,
                searchTarget: 'VALUE',
                searchOrder: 'COLUMN'
            })
            expect(parsed.status).toBe('completed')
            expect(Object.keys(parsed).sort()).toEqual(['localQueryId', 'status'])
            expect(String(parsed.localQueryId)).not.toContain('Alpha')
            expect(session.store.queryCount()).toBe(1)
            const zero = await run('excel_find', {workbookId: '7:DEMO', searchString: 'NoSuchText'})
            expect(zero.parsed.status).toBe('completed')
            expect(Object.keys(zero.parsed).sort()).toEqual(['localQueryId', 'status'])
            expect(state.writes).toEqual([])
        } finally {
            session.dispose()
        }
    })

    it('错误 workbookId、sheet 不匹配或越界 Range 拒绝', async () => {
        const {host} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_find', {workbookId: '7:OTHER', searchString: 'a'})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_find', {workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 1, searchString: 'a'})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_find', {
                workbookId: '7:DEMO', searchString: 'a', range: {row: 0, col: 0, rowCount: 5, colCount: 1}
            })).parsed).toEqual({status: 'rejected'})
        } finally {
            session.dispose()
        }
    })
})

describe('excel_replace 本地预览与确认生命周期', () => {
    it('执行器不再自行确认：批准后调用即写当前活动数据 sheet 并返回 succeeded + planId + contentVersion', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_replace', {
                workbookId: '7:DEMO',
                searchString: 'Alpha',
                replacement: 'Gamma'
            })
            expect(parsed.status).toBe('succeeded')
            expect(Object.keys(parsed).sort()).toEqual(['contentVersion', 'planId', 'status'])
            expect(parsed.contentVersion).toBe(2)
            expect(state.table.rows[0][0]).toBe('Gamma')
            expect(state.writes).toHaveLength(1)
            expect(session.store.canUndo()).toBe(true)
        } finally {
            session.dispose()
        }
    })

    it('replacement 允许空字符串以删除匹配内容', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_replace', {
                workbookId: '7:DEMO',
                searchString: 'Alpha',
                replacement: ''
            })
            expect(parsed.status).toBe('succeeded')
            expect(state.table.rows[0][0]).toBe('')
        } finally {
            session.dispose()
        }
    })

    it('替换后记录全空或公式写入均整组拒绝且零写入', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            // 把第一行清成单列记录，删除唯一值会使记录全空
            state.table.rows[0][1] = ''
            const empty = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: ''})
            expect(empty.parsed).toEqual({status: 'rejected'})
            const formula = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: '=SUM(A1)'})
            expect(formula.parsed).toEqual({status: 'rejected'})
            expect(state.writes).toEqual([])
        } finally {
            session.dispose()
        }
    })

    it('部分真实落笔返回 partially_applied，不得返回 succeeded', async () => {
        const {host, state} = makeHost({partial: true})
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_replace', {
                workbookId: '7:DEMO',
                range: {row: 0, col: 0, rowCount: 2, colCount: 1},
                searchString: 'a',
                replacement: 'z'
            })
            expect(parsed.status).toBe('partially_applied')
            expect(Object.keys(parsed).sort()).toEqual(['contentVersion', 'planId', 'status'])
            expect(state.writes.length).toBe(2)
            expect(session.store.canUndo()).toBe(true)
            expect(session.store.plan(String(parsed.planId))?.status).toBe('partially_applied')
            state.partial = false
            const undo = await run('excel_history', {action: 'UNDO'})
            expect(undo.parsed.status).toBe('undone')
            expect(undo.parsed.appliedSteps).toBe(1)
            expect(state.table.rows[0][0]).toBe('Alpha')
            expect(state.table.rows[1][0]).toBe('Beta')
        } finally {
            session.dispose()
        }
    })

    it('searchTarget 分别按 VALUE/TEXT/FORMULA 本地数据查找', async () => {
        const {host, state} = makeHost()
        state.table = {
            sheetName: 'Sheet1',
            sheetIndex: 0,
            headers: ['name', 'code'],
            rows: [['raw-value', 'A-1'], ['other', 'B-1']],
            texts: [['Display Text', 'A-1'], ['other', 'B-1']],
            formulas: [['SUM(A1:A2)', ''], ['', '']]
        }
        const session = registerExcelAiTools(host)
        try {
            const valueHit = await run('excel_find', {workbookId: '7:DEMO', searchString: 'raw-value', searchTarget: 'VALUE'})
            expect(session.store.query(String(valueHit.parsed.localQueryId))?.matches).toHaveLength(1)
            const valueMiss = await run('excel_find', {workbookId: '7:DEMO', searchString: 'Display', searchTarget: 'VALUE'})
            expect(session.store.query(String(valueMiss.parsed.localQueryId))?.matches).toHaveLength(0)
            const textHit = await run('excel_find', {workbookId: '7:DEMO', searchString: 'Display', searchTarget: 'TEXT'})
            expect(session.store.query(String(textHit.parsed.localQueryId))?.matches).toHaveLength(1)
            const formulaHit = await run('excel_find', {workbookId: '7:DEMO', searchString: 'SUM(', searchTarget: 'FORMULA'})
            expect(session.store.query(String(formulaHit.parsed.localQueryId))?.matches).toHaveLength(1)
            const formulaMiss = await run('excel_find', {workbookId: '7:DEMO', searchString: 'SUM(', searchTarget: 'VALUE'})
            expect(session.store.query(String(formulaMiss.parsed.localQueryId))?.matches).toHaveLength(0)
        } finally {
            session.dispose()
        }
    })

    it('replace 遇到公式目标拒绝，不改写公式且零写入', async () => {
        const {host, state} = makeHost()
        state.table = {
            sheetName: 'Sheet1',
            sheetIndex: 0,
            headers: ['name', 'code'],
            rows: [['10', 'A-1'], ['Beta', 'B-1']],
            texts: [['10', 'A-1'], ['Beta', 'B-1']],
            formulas: [['SUM(A1:A2)', ''], ['', '']]
        }
        const session = registerExcelAiTools(host)
        try {
            const valueTarget = await run('excel_replace', {workbookId: '7:DEMO', searchString: '10', replacement: '20'})
            expect(valueTarget.parsed).toEqual({status: 'rejected'})
            const formulaTarget = await run('excel_replace', {
                workbookId: '7:DEMO', searchString: 'SUM(', searchTarget: 'FORMULA', replacement: 'X'
            })
            expect(formulaTarget.parsed).toEqual({status: 'rejected'})
            expect(state.writes).toEqual([])
            expect(state.table.formulas?.[0]?.[0]).toBe('SUM(A1:A2)')
        } finally {
            session.dispose()
        }
    })

    it('辅助表不是当前活动注册数据 sheet 时 replace 拒绝且零写入', async () => {
        const {host, state} = makeHost()
        state.active = {sheetName: 'AuxSheet', sheetIndex: 1}
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'X'})
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(state.writes).toEqual([])
        } finally {
            session.dispose()
        }
    })

})
