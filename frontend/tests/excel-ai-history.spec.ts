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

function makeHost(options: {failWriteAt?: number} = {}) {
    const table: FixtureSheet = {sheetName: 'Sheet1', sheetIndex: 0, headers: ['name', 'code'], rows: [['Alpha', 'A-1'], ['Beta', 'B-1']]}
    const auxTable: FixtureSheet = {sheetName: 'AuxSheet', sheetIndex: 1, visible: false, headers: ['name', 'code'], rows: [['Aux', 'X-1']]}
    const state = {
        table,
        auxTable,
        active: {sheetName: 'Sheet1', sheetIndex: 0} as ActiveSheetRef,
        version: 1,
        writeCalls: 0,
        failWriteAt: options.failWriteAt ?? 0
    }
    const sheets = (): FixtureSheet[] => [state.table, state.auxTable]
    const activeTable = (): FixtureSheet | null =>
        sheets().find((sheet) => sheet.sheetIndex === state.active.sheetIndex) ?? null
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
            state.writeCalls += 1
            if (state.failWriteAt > 0 && state.failWriteAt === state.writeCalls) {
                return {applied: [], error: new Error('engine failure')}
            }
            const target = activeTable()
            if (!target) {
                return {applied: [], error: new Error('no active data sheet')}
            }
            const applied: typeof updates = []
            for (const update of updates) {
                const row = target.rows[update.row] ?? []
                row[update.col] = String(update.value)
                target.rows[update.row] = row
                applied.push(update)
            }
            if (applied.length > 0) {
                state.version += 1
            }
            return {applied}
        }
    }
    return {host, state}
}

async function run(name: string, args: Record<string, unknown>) {
    const execution = await executeFrontendTool({name, args, budgetMs: 5_000})
    return {execution, parsed: JSON.parse(execution.result) as Record<string, unknown>}
}

async function createTwoPlans(host: ExcelAiHost) {
    void host
    const first = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Alpha2'})
    const second = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Beta', replacement: 'Beta2'})
    expect(first.parsed.status).toBe('succeeded')
    expect(second.parsed.status).toBe('succeeded')
}

beforeEach(() => {
    setActivePinia(createPinia())
    useWorkspaceStore().enterPage({pageId: 'excel-editor', page: 'excel-editor', taskId: 7})
})

describe('excel_history 多步历史', () => {
    it('UNDO 核对 after 恢复 before，REDO 核对 before 恢复 after，并做后置核对', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            await createTwoPlans(host)
            expect(state.table.rows[0][0]).toBe('Alpha2')
            expect(state.table.rows[1][0]).toBe('Beta2')
            const undone = await run('excel_history', {action: 'UNDO'})
            expect(undone.parsed.status).toBe('undone')
            expect(undone.parsed.appliedSteps).toBe(1)
            expect(undone.parsed.canUndo).toBe(true)
            expect(undone.parsed.canRedo).toBe(true)
            expect(Object.keys(undone.parsed).sort()).toEqual(['appliedSteps', 'canRedo', 'canUndo', 'contentVersion', 'status'])
            expect(state.table.rows[1][0]).toBe('Beta')
            expect(state.table.rows[0][0]).toBe('Alpha2')

            const redone = await run('excel_history', {action: 'REDO'})
            expect(redone.parsed.status).toBe('redone')
            expect(redone.parsed.appliedSteps).toBe(1)
            expect(state.table.rows[1][0]).toBe('Beta2')
        } finally {
            session.dispose()
        }
    })

    it('多步实际预检、同一批内完成并返回真实 appliedSteps（执行器不再自行确认）', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            await createTwoPlans(host)
            const result = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(result.parsed.status).toBe('undone')
            expect(result.parsed.appliedSteps).toBe(2)
            expect(state.table.rows[0][0]).toBe('Alpha')
            expect(state.table.rows[1][0]).toBe('Beta')

            const redo = await run('excel_history', {action: 'REDO', steps: 2})
            expect(redo.parsed.status).toBe('redone')
            expect(redo.parsed.appliedSteps).toBe(2)
            expect(state.table.rows[0][0]).toBe('Alpha2')
            expect(state.table.rows[1][0]).toBe('Beta2')
        } finally {
            session.dispose()
        }
    })

    it('步数不足或撤销后出现其他编辑时整组拒绝且不写入', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            await createTwoPlans(host)
            state.writeCalls = 0
            const tooMany = await run('excel_history', {action: 'UNDO', steps: 3})
            expect(tooMany.parsed.status).toBe('rejected')
            expect(tooMany.parsed.appliedSteps).toBe(0)
            expect(state.writeCalls).toBe(0)

            state.table.rows[1][0] = 'ManualEdit'
            const edited = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(edited.parsed.status).toBe('rejected')
            expect(edited.parsed.appliedSteps).toBe(0)
            expect(state.writeCalls).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('部分引擎失败返回 partially_applied 与真实 appliedSteps，不得返回 undone/redone', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            await createTwoPlans(host)
            state.failWriteAt = state.writeCalls + 2
            const partial = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(partial.parsed.status).toBe('partially_applied')
            expect(partial.parsed.appliedSteps).toBe(1)
            expect(partial.parsed.canUndo).toBe(true)
            expect(partial.parsed.canRedo).toBe(true)
            expect(state.table.rows[1][0]).toBe('Beta')
            expect(state.table.rows[0][0]).toBe('Alpha2')
        } finally {
            session.dispose()
        }
    })

    it('历史结果只含白名单字段，不携带 before/after/坐标/旧值', async () => {
        const {host} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            await createTwoPlans(host)
            const {execution} = await run('excel_history', {action: 'UNDO'})
            expect(execution.result).not.toContain('Alpha2')
            expect(execution.result).not.toContain('Beta2')
            expect(execution.result).not.toContain('row')
        } finally {
            session.dispose()
        }
    })

    it('活动 sheet 与计划不一致时 history 拒绝且零写入', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            await createTwoPlans(host)
            state.writeCalls = 0
            state.active = {sheetName: 'AuxSheet', sheetIndex: 1}
            const result = await run('excel_history', {action: 'UNDO'})
            expect(['stale', 'rejected']).toContain(result.parsed.status)
            expect(result.parsed.appliedSteps).toBe(0)
            expect(state.writeCalls).toBe(0)
            expect(state.table.rows[1][0]).toBe('Beta2')
        } finally {
            session.dispose()
        }
    })
})
