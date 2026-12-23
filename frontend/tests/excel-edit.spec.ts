import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { registerExcelAiTools, type ExcelAiHost } from '@/utils/excel-ai-tools'
import { useWorkspaceStore } from '@/stores/workspace'
import type {
    ActiveSheetRef,
    ExcelSpanRect,
    ExcelWorksheetCellKind,
    ExcelWorksheetRange
} from '@/types/excel-ai'
import { isRegisteredDataSheetEntry } from '@/utils/excel-data-sheets'
import { EXCEL_EDIT_LIMIT_EXCEEDED, runExcelEdit } from '@/utils/excel-edit'
import { ExcelAiLocalStore } from '@/utils/excel-ai-plans'

interface TestSheet {
    sheetName: string
    sheetIndex: number
    visible: boolean
    cells: string[][]
    formulas?: string[][]
    spans?: ExcelSpanRect[]
    headerRows: number[] | null
}

function colCountOf(sheet: TestSheet): number {
    return Math.max(0, ...sheet.cells.map((row) => row.length), 0)
}

function structureOf(sheets: TestSheet[], activeIndex: number) {
    return {
        source: 'live' as const,
        activeSheetIndex: activeIndex,
        sheets: sheets.map((sheet) => {
            const visible = sheet.visible
            return {
                sheetName: sheet.sheetName,
                sheetIndex: sheet.sheetIndex,
                visible,
                dataRowCount: Math.max(0, sheet.cells.length - (sheet.headerRows?.length ?? 0)),
                colCount: colCountOf(sheet),
                registered: isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible})
            }
        })
    }
}

function makeHost(options: {
    sheets?: TestSheet[]
    partialWrite?: boolean
    failWrite?: boolean
    failWriteAt?: number
    failRow?: boolean
    failLegacyWrite?: boolean
    rowAppliedWithError?: boolean
    blockReadsAfterWrite?: boolean
    silentPartialWrite?: boolean
    silentRowFailure?: boolean
    mismatchThenNull?: boolean
    writeGuard?: boolean
    cellKinds?: Record<string, ExcelWorksheetCellKind>
} = {}) {
    const sheets = options.sheets ?? [baseSheet()]
    const state = {
        sheets,
        activeIndex: 0,
        version: 1,
        driveWrites: [] as Array<{row: number; col: number; value: string}>,
        worksheetWriteCalls: 0,
        legacyWriteCalls: 0,
        rowOps: [] as Array<{action: string; row: number; count: number}>,
        legacyReadCalls: 0,
        blockReadsAfterWrite: options.blockReadsAfterWrite === true,
        postWriteReads: 0,
        listReads: [] as Array<{range: ExcelWorksheetRange; target: string}>
    }
    const find = (ref: ActiveSheetRef) => state.sheets.find((sheet) =>
        sheet.sheetName === ref.sheetName && sheet.sheetIndex === ref.sheetIndex) ?? null
    const active = (): ActiveSheetRef => {
        const sheet = state.sheets[state.activeIndex]
        return {sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex}
    }
    const visibleAndRegistered = (sheet: TestSheet) =>
        isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible: sheet.visible})
    const readMatrix = (sheet: TestSheet, range: ExcelWorksheetRange, target: 'VALUE' | 'TEXT' | 'FORMULA') => {
        if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
            || range.row + range.rowCount > sheet.cells.length
            || range.col + range.colCount > colCountOf(sheet)) {
            return null
        }
        const rows: string[][] = []
        for (let r = 0; r < range.rowCount; r += 1) {
            const line: string[] = []
            for (let c = 0; c < range.colCount; c += 1) {
                if (target === 'FORMULA') {
                    line.push(String(sheet.formulas?.[range.row + r]?.[range.col + c] ?? ''))
                } else {
                    line.push(String(sheet.cells[range.row + r]?.[range.col + c] ?? ''))
                }
            }
            rows.push(line)
        }
        return rows
    }
    const host: ExcelAiHost = {
        workbooks: () => [{workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'}],
        currentWorkbookId: () => '7:DEMO',
        workbookName: () => '演示配置',
        workbookInstanceId: () => 'wb-1',
        loadGeneration: () => 1,
        contentVersion: () => state.version,
        activeSheet: active,
        structure: () => structureOf(state.sheets, state.activeIndex),
        headerMetadata: (ref) => {
            const sheet = find(ref)
            return sheet ? {headerRows: sheet.headerRows, conflict: false} : null
        },
        worksheetDimensions: (ref) => {
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return null
            }
            return {rowCount: sheet.cells.length, colCount: colCountOf(sheet)}
        },
        worksheetSpans: (ref, range) => {
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return null
            }
            return (sheet.spans ?? []).filter((span) =>
                span.row < range.row + range.rowCount && range.row < span.row + span.rowCount
                && span.col < range.col + range.colCount && range.col < span.col + span.colCount)
        },
        readWorksheetRange: (ref, range, target) => {
            state.listReads.push({range: {...range}, target})
            if (state.blockReadsAfterWrite && (state.worksheetWriteCalls > 0 || state.rowOps.length > 0)) {
                return null
            }
            if (options.mismatchThenNull && state.worksheetWriteCalls > 0) {
                state.postWriteReads += 1
                if (state.postWriteReads > 1) {
                    return null
                }
            }
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return null
            }
            return readMatrix(sheet, range, target)
        },
        worksheetCellKinds: (ref, range) => {
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return null
            }
            if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
                || range.row + range.rowCount > sheet.cells.length
                || range.col + range.colCount > colCountOf(sheet)) {
                return null
            }
            const kinds: ExcelWorksheetCellKind[][] = []
            for (let r = 0; r < range.rowCount; r += 1) {
                const line: ExcelWorksheetCellKind[] = []
                for (let c = 0; c < range.colCount; c += 1) {
                    const key = `${range.row + r}:${range.col + c}`
                    const override = options.cellKinds?.[key]
                    if (override) {
                        line.push(override)
                    } else {
                        const value = sheet.cells[range.row + r]?.[range.col + c] ?? ''
                        line.push(value === '' ? 'blank' : 'string')
                    }
                }
                kinds.push(line)
            }
            return kinds
        },
        writeWorksheetCells: (ref, updates) => {
            state.worksheetWriteCalls += 1
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return {applied: [], error: new Error('unavailable')}
            }
            if (options.silentPartialWrite) {
                const first = updates[0]
                if (first) {
                    const line = sheet.cells[first.row] ?? []
                    line[first.col] = String(first.value)
                    sheet.cells[first.row] = line
                    state.driveWrites.push({...first})
                    state.version += 1
                }
                return {applied: [], error: new Error('throw after partial write')}
            }
            if (options.mismatchThenNull) {
                const first = updates[0]
                if (first) {
                    const line = sheet.cells[first.row] ?? []
                    line[first.col] = String(first.value)
                    sheet.cells[first.row] = line
                    state.driveWrites.push({...first})
                }
                state.version += 1
                return {applied: updates.map((update) => ({...update}))}
            }
            if (options.failWrite || options.failWriteAt === state.worksheetWriteCalls) {
                return {applied: [], error: new Error('engine failure')}
            }
            const toApply = options.partialWrite ? updates.slice(0, 1) : updates
            const applied: Array<{row: number; col: number; value: string}> = []
            for (const update of toApply) {
                const line = sheet.cells[update.row] ?? []
                line[update.col] = String(update.value)
                sheet.cells[update.row] = line
                applied.push({...update})
                state.driveWrites.push({...update})
            }
            if (applied.length > 0) {
                state.version += 1
            }
            return options.partialWrite && updates.length > 1
                ? {applied, error: new Error('partial')}
                : {applied}
        },
        applyWorksheetRows: (ref, action, row, count) => {
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return {applied: false, error: new Error('unavailable')}
            }
            state.rowOps.push({action, row, count})
            if (options.failRow) {
                return {applied: false, error: new Error('row failure')}
            }
            const blanks = Array.from({length: count}, () => Array.from({length: colCountOf(sheet)}, () => ''))
            if (action === 'INSERT_ROWS') {
                sheet.cells.splice(row, 0, ...blanks)
            } else {
                sheet.cells.splice(row, count)
            }
            state.version += 1
            if (options.silentRowFailure) {
                return {applied: false, error: new Error('row throw after partial write')}
            }
            return options.rowAppliedWithError
                ? {applied: true, error: new Error('row partial')}
                : {applied: true}
        },
        writeCells: (updates) => {
            state.legacyWriteCalls += 1
            const sheet = find(active())
            if (!sheet) {
                return {applied: [], error: new Error('unavailable')}
            }
            if (options.failLegacyWrite) {
                return {applied: [], error: new Error('legacy failure')}
            }
            const applied: Array<{row: number; col: number; value: unknown}> = []
            for (const update of updates) {
                const line = sheet.cells[update.row + 1] ?? []
                line[update.col] = String(update.value)
                sheet.cells[update.row + 1] = line
                applied.push({...update})
                state.driveWrites.push({row: update.row + 1, col: update.col, value: String(update.value)})
            }
            if (applied.length > 0) {
                state.version += 1
            }
            return {applied}
        },
        readRange: (ref, range, target, dataRowCount) => {
            state.legacyReadCalls += 1
            const sheet = find(ref)
            if (!sheet || !visibleAndRegistered(sheet)) {
                return null
            }
            const rows = sheet.cells.length - 1
            if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
                || range.row + range.rowCount > (dataRowCount ?? rows)
                || range.col + range.colCount > colCountOf(sheet)) {
                return null
            }
            const matrix: string[][] = []
            for (let r = 0; r < range.rowCount; r += 1) {
                const line: string[] = []
                for (let c = 0; c < range.colCount; c += 1) {
                    const viewRow = range.row + 1 + r
                    line.push(target === 'FORMULA'
                        ? String(sheet.formulas?.[viewRow]?.[range.col + c] ?? '')
                        : String(sheet.cells[viewRow]?.[range.col + c] ?? ''))
                }
                matrix.push(line)
            }
            return matrix
        },
        navigateToWorkbook: async () => undefined,
        selectSheet: async () => false,
        selectRange: () => false
    }
    if (options.writeGuard) {
        host.writeGuard = () => true
    }
    return {host, state}
}

function baseSheet(overrides: Partial<TestSheet> = {}): TestSheet {
    return {
        sheetName: '税码配置',
        sheetIndex: 0,
        visible: true,
        cells: [
            ['编码', '名称', '数量', '备注'],
            ['A1', 'Alpha', '1', 'x'],
            ['A2', 'Beta', '2', 'y'],
            ['A3', 'Gamma', '3', '']
        ],
        headerRows: [0],
        ...overrides
    }
}

async function run(name: string, args: Record<string, unknown>) {
    const execution = await executeFrontendTool({name, args, budgetMs: 5_000})
    let parsed: Record<string, unknown> = {}
    try {
        parsed = JSON.parse(execution.result) as Record<string, unknown>
    } catch {
        parsed = {}
    }
    return {execution, parsed}
}

function editArgs(operations: unknown[], extra: Record<string, unknown> = {}) {
    return {workbookId: '7:DEMO', operations, ...extra}
}

beforeEach(() => {
    setActivePinia(createPinia())
    useWorkspaceStore().enterPage({
        pageId: 'excel-editor',
        page: 'excel-editor',
        taskType: 'IMPORT',
        step: 'UPLOAD',
        taskId: 7,
        workbookId: '7:DEMO',
        workbooks: [{workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'}]
    })
})

describe('excel_edit 普通数据编辑与历史', () => {
    it('SET_VALUES 以真实 0 基坐标写普通值，拒绝公式/形状不符/合并相交', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const ok = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                values: [['甲'], ['乙']]
            }]))
            expect(ok.parsed).toMatchObject({status: 'succeeded', contentVersion: 2})
            expect(typeof ok.parsed.planId).toBe('string')
            expect(state.sheets[0].cells[1][1]).toBe('甲')
            expect(state.sheets[0].cells[2][1]).toBe('乙')
            expect(state.worksheetWriteCalls).toBe(1)
            expect(state.legacyWriteCalls).toBe(0)

            const beforeWrites = state.worksheetWriteCalls
            const formula = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['=1+1']]
            }]))
            expect(formula.parsed).toEqual({status: 'rejected'})
            const shape = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                values: [['only one']]
            }]))
            expect(shape.parsed).toEqual({status: 'rejected'})
            state.sheets[0].spans = [{row: 1, col: 0, rowCount: 1, colCount: 2}]
            const merged = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['merged']]
            }]))
            expect(merged.parsed).toEqual({status: 'rejected'})
            expect(state.worksheetWriteCalls).toBe(beforeWrites)
        } finally {
            session.dispose()
        }
    })

    it('CLEAR_VALUES 清普通值，公式单元格拒绝清空', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const ok = await run('excel_edit', editArgs([{
                action: 'CLEAR_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1}
            }]))
            expect(ok.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][1]).toBe('')
            expect(state.sheets[0].cells[2][1]).toBe('')
            state.sheets[0].formulas = []
            state.sheets[0].formulas[2] = ['', '=A2']
            state.sheets[0].cells[2][1] = '=A2'
            const before = state.worksheetWriteCalls
            const rejected = await run('excel_edit', editArgs([{
                action: 'CLEAR_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1}
            }]))
            expect(rejected.parsed).toEqual({status: 'rejected'})
            expect(state.worksheetWriteCalls).toBe(before)
        } finally {
            session.dispose()
        }
    })

    it('INSERT_ROWS 支持指定行前插入与默认追加，DELETE_ROWS 仅删数据行并拒绝表头/公式/合并', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const appended = await run('excel_edit', editArgs([{action: 'INSERT_ROWS'}]))
            expect(appended.parsed.status).toBe('succeeded')
            expect(state.rowOps.at(-1)).toEqual({action: 'INSERT_ROWS', row: 4, count: 1})
            expect(state.sheets[0].cells).toHaveLength(5)
            expect(state.sheets[0].cells[4].every((cell) => cell === '')).toBe(true)

            const inserted = await run('excel_edit', editArgs([{action: 'INSERT_ROWS', row: 2, count: 2}]))
            expect(inserted.parsed.status).toBe('succeeded')
            expect(state.rowOps.at(-1)).toEqual({action: 'INSERT_ROWS', row: 2, count: 2})
            expect(state.sheets[0].cells[2].every((cell) => cell === '')).toBe(true)
            expect(state.sheets[0].cells[4][1]).toBe('Beta')

            const deleted = await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 4, count: 1}]))
            expect(deleted.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[4][1]).toBe('Gamma')
            expect(state.sheets[0].cells[0][0]).toBe('编码')

            const beforeOps = state.rowOps.length
            expect((await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 0}]))).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_edit', editArgs([{action: 'INSERT_ROWS', count: 0}]))).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_edit', editArgs([{action: 'INSERT_ROWS', count: 5001}]))).parsed)
                .toEqual({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
            state.sheets[0].formulas = []
            state.sheets[0].formulas[1] = ['', '=SUM(A1:A3)']
            expect((await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 1}]))).parsed)
                .toEqual({status: 'rejected'})
            state.sheets[0].formulas = []
            state.sheets[0].spans = [{row: 2, col: 0, rowCount: 1, colCount: 2}]
            expect((await run('excel_edit', editArgs([{action: 'INSERT_ROWS', row: 1}]))).parsed)
                .toEqual({status: 'rejected'})
            expect(state.rowOps).toHaveLength(beforeOps)
        } finally {
            session.dispose()
        }
    })

    it('PAD 精确添加/删除一次前后缀，空白不变，普通数值转文本，空 affix 拒绝', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const add = await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                mode: 'ADD',
                prefix: 'x-',
                suffix: '-y'
            }]))
            expect(add.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][1]).toBe('x-Alpha-y')
            expect(state.sheets[0].cells[2][1]).toBe('x-Beta-y')

            const remove = await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                mode: 'REMOVE',
                prefix: 'x-',
                suffix: '-y'
            }]))
            expect(remove.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][1]).toBe('Alpha')
            expect(state.sheets[0].cells[2][1]).toBe('Beta')

            const numeric = await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 2, rowCount: 1, colCount: 1},
                mode: 'ADD',
                prefix: 'n'
            }]))
            expect(numeric.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][2]).toBe('n1')

            const before = state.worksheetWriteCalls
            expect((await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                mode: 'ADD',
                prefix: '',
                suffix: ''
            }]))).parsed).toEqual({status: 'rejected'})
            expect((await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                mode: 'ADD',
                prefix: 'x'.repeat(10001)
            }]))).parsed).toEqual({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
            expect(state.worksheetWriteCalls).toBe(before)
        } finally {
            session.dispose()
        }
    })

    it('UPPER/LOWER 仅转换 ASCII 字母，其他字符和空白保持不变', async () => {
        const cells = [['头', '文本'], ['k', 'aBc-Äß-123 中文']]
        const {host, state} = makeHost({sheets: [baseSheet({cells})]})
        const session = registerExcelAiTools(host)
        try {
            const upper = await run('excel_edit', editArgs([{
                action: 'UPPER',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1}
            }]))
            expect(upper.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][1]).toBe('ABC-Äß-123 中文')
            const lower = await run('excel_edit', editArgs([{
                action: 'LOWER',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1}
            }]))
            expect(lower.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][1]).toBe('abc-Äß-123 中文')
        } finally {
            session.dispose()
        }
    })

    it('FILL_DOWN COPY_VALUE/NUMBER_SEQUENCE 仅填空白且不改非空目标，数值种子校验', async () => {
        const cells = [
            ['编码', '名称', '数量'],
            ['Seed', '1', 'X'],
            ['Keep', '', ''],
            ['', '', '']
        ]
        const {host, state} = makeHost({sheets: [baseSheet({cells})]})
        const session = registerExcelAiTools(host)
        try {
            const copy = await run('excel_edit', editArgs([{
                action: 'FILL_DOWN',
                range: {row: 1, col: 0, rowCount: 3, colCount: 1},
                mode: 'COPY_VALUE'
            }]))
            expect(copy.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1][0]).toBe('Seed')
            expect(state.sheets[0].cells[2][0]).toBe('Keep')
            expect(state.sheets[0].cells[3][0]).toBe('Seed')

            const sequence = await run('excel_edit', editArgs([{
                action: 'FILL_DOWN',
                range: {row: 1, col: 1, rowCount: 3, colCount: 1},
                mode: 'NUMBER_SEQUENCE',
                start: 1,
                step: 1
            }]))
            expect(sequence.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[2][1]).toBe('2')
            expect(state.sheets[0].cells[3][1]).toBe('3')

            const before = state.worksheetWriteCalls
            expect((await run('excel_edit', editArgs([{
                action: 'FILL_DOWN',
                range: {row: 1, col: 1, rowCount: 3, colCount: 1},
                mode: 'NUMBER_SEQUENCE',
                start: 99,
                step: 1
            }]))).parsed).toEqual({status: 'rejected'})
            expect((await run('excel_edit', editArgs([{
                action: 'FILL_DOWN',
                range: {row: 1, col: 2, rowCount: 3, colCount: 1},
                mode: 'NUMBER_SEQUENCE',
                start: 1,
                step: 1
            }]))).parsed).toEqual({status: 'rejected'})
            expect((await run('excel_edit', editArgs([{
                action: 'FILL_DOWN',
                range: {row: 1, col: 0, rowCount: 1, colCount: 1},
                mode: 'COPY_VALUE'
            }]))).parsed).toEqual({status: 'rejected'})
            expect(state.worksheetWriteCalls).toBe(before)
        } finally {
            session.dispose()
        }
    })

    it('COPY_RANGE 形状一致、支持重叠按原源快照，空白清目标，拒绝公式与合并', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const overlap = await run('excel_edit', editArgs([{
                action: 'COPY_RANGE',
                sourceRange: {row: 1, col: 1, rowCount: 2, colCount: 1},
                targetRange: {row: 2, col: 1, rowCount: 2, colCount: 1}
            }]))
            expect(overlap.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[2][1]).toBe('Alpha')
            expect(state.sheets[0].cells[3][1]).toBe('Beta')

            state.sheets[0].cells[1][1] = ''
            state.sheets[0].cells[2][1] = 'target'
            const cleared = await run('excel_edit', editArgs([{
                action: 'COPY_RANGE',
                sourceRange: {row: 1, col: 1, rowCount: 1, colCount: 1},
                targetRange: {row: 2, col: 1, rowCount: 1, colCount: 1}
            }]))
            expect(cleared.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[2][1]).toBe('')

            const before = state.worksheetWriteCalls
            expect((await run('excel_edit', editArgs([{
                action: 'COPY_RANGE',
                sourceRange: {row: 1, col: 1, rowCount: 1, colCount: 1},
                targetRange: {row: 2, col: 1, rowCount: 2, colCount: 1}
            }]))).parsed).toEqual({status: 'rejected'})
            state.sheets[0].formulas = []
            state.sheets[0].formulas[1] = ['', '=A1']
            expect((await run('excel_edit', editArgs([{
                action: 'COPY_RANGE',
                sourceRange: {row: 1, col: 1, rowCount: 1, colCount: 1},
                targetRange: {row: 2, col: 1, rowCount: 1, colCount: 1}
            }]))).parsed).toEqual({status: 'rejected'})
            expect(state.worksheetWriteCalls).toBe(before)
        } finally {
            session.dispose()
        }
    })

    it('多操作影子顺序预检：任一失败整组 rejected 且零落笔；插行后后续操作按新行序生效', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const before = state.worksheetWriteCalls
            const rejected = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['NEW']]},
                {action: 'CLEAR_VALUES', range: {row: 0, col: 0, rowCount: 1, colCount: 1}}
            ]))
            expect(rejected.parsed).toEqual({status: 'rejected'})
            expect(state.worksheetWriteCalls).toBe(before)
            expect(state.sheets[0].cells[1][1]).toBe('Alpha')

            const combined = await run('excel_edit', editArgs([
                {action: 'INSERT_ROWS', row: 2},
                {action: 'SET_VALUES', range: {row: 2, col: 1, rowCount: 1, colCount: 1}, values: [['插入']]},
                {action: 'SET_VALUES', range: {row: 3, col: 1, rowCount: 1, colCount: 1}, values: [['移位']]}
            ]))
            expect(combined.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[2][1]).toBe('插入')
            expect(state.sheets[0].cells[3][1]).toBe('移位')
        } finally {
            session.dispose()
        }
    })

    it('部分落笔返回 partially_applied 并保存真实 after；写前守卫拒绝零落笔', async () => {
        const {host, state} = makeHost({partialWrite: true})
        const session = registerExcelAiTools(host)
        try {
            const partial = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                values: [['X'], ['Y']]
            }]))
            expect(partial.parsed.status).toBe('partially_applied')
            expect(state.sheets[0].cells[1][1]).toBe('X')
            expect(state.sheets[0].cells[2][1]).toBe('Beta')
            expect(session.store.planCount()).toBe(1)
        } finally {
            session.dispose()
        }
        const guarded = makeHost({writeGuard: true})
        const session2 = registerExcelAiTools(guarded.host)
        try {
            const result = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['NO']]
            }]))
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(guarded.state.sheets[0].cells[1][1]).toBe('Alpha')
        } finally {
            session2.dispose()
        }
    })

    it('上限：operations 50、行 count 1..5000、计划影响 5000、文本 10000 任一超限整组拒绝', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const fiftyOne = Array.from({length: 51}, () => ({
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['x']]
            }))
            expect((await run('excel_edit', editArgs(fiftyOne))).parsed)
                .toEqual({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
            expect((await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['x'.repeat(10001)]]
            }]))).parsed).toEqual({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
            const wideRows = Array.from({length: 101}, (_, r) =>
                Array.from({length: 51}, (_, c) => `${r}-${c}`))
            const wide = makeHost({sheets: [baseSheet({cells: wideRows})]})
            const wideSession = registerExcelAiTools(wide.host)
            try {
                expect((await run('excel_edit', editArgs([{
                    action: 'CLEAR_VALUES',
                    range: {row: 1, col: 0, rowCount: 100, colCount: 51}
                }]))).parsed).toEqual({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
            } finally {
                wideSession.dispose()
            }
            expect(state.worksheetWriteCalls).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('excel_history 支持 excel_edit 计划的 UNDO/REDO、多步与目标被后续修改时拒绝', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const first = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['One']]
            }]))
            const second = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 2, col: 1, rowCount: 1, colCount: 1},
                values: [['Two']]
            }]))
            expect(first.parsed.status).toBe('succeeded')
            expect(second.parsed.status).toBe('succeeded')
            const undo2 = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(undo2.parsed.status).toBe('undone')
            expect(undo2.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].cells[1][1]).toBe('Alpha')
            expect(state.sheets[0].cells[2][1]).toBe('Beta')
            const redo2 = await run('excel_history', {action: 'REDO', steps: 2})
            expect(redo2.parsed.status).toBe('redone')
            expect(state.sheets[0].cells[1][1]).toBe('One')
            expect(state.sheets[0].cells[2][1]).toBe('Two')

            state.sheets[0].cells[2][1] = 'ManualEdit'
            const beforeWrites = state.worksheetWriteCalls
            const rejected = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(rejected.parsed.status).toBe('rejected')
            expect(rejected.parsed.appliedSteps).toBe(0)
            expect(state.worksheetWriteCalls).toBe(beforeWrites)
            expect(state.sheets[0].cells[2][1]).toBe('ManualEdit')
        } finally {
            session.dispose()
        }
    })

    it('excel_history 支持插删行结构计划 UNDO/REDO 恢复真实行状态', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const insert = await run('excel_edit', editArgs([{action: 'INSERT_ROWS', row: 2}]))
            expect(insert.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[2].every((cell) => cell === '')).toBe(true)
            const undoInsert = await run('excel_history', {action: 'UNDO'})
            expect(undoInsert.parsed.status).toBe('undone')
            expect(state.sheets[0].cells[2][1]).toBe('Beta')
            const redoInsert = await run('excel_history', {action: 'REDO'})
            expect(redoInsert.parsed.status).toBe('redone')
            expect(state.sheets[0].cells[2].every((cell) => cell === '')).toBe(true)

            const del = await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 1, count: 1}]))
            expect(del.parsed.status).toBe('succeeded')
            expect(state.sheets[0].cells[1].every((cell) => cell === '')).toBe(true)
            expect(state.sheets[0].cells[2][0]).toBe('A2')
            const undoDelete = await run('excel_history', {action: 'UNDO'})
            expect(undoDelete.parsed.status).toBe('undone')
            expect(state.sheets[0].cells[1][0]).toBe('A1')
            expect(state.sheets[0].cells[1][1]).toBe('Alpha')
            expect(state.sheets[0].cells[2].every((cell) => cell === '')).toBe(true)
            const redoDelete = await run('excel_history', {action: 'REDO'})
            expect(redoDelete.parsed.status).toBe('redone')
            expect(state.sheets[0].cells[1].every((cell) => cell === '')).toBe(true)
            expect(state.sheets[0].cells[2][0]).toBe('A2')
        } finally {
            session.dispose()
        }
    })

    it('零真实落笔失败返回 rejected 且不 addPlan；alive 取消不落计划；行已 applied 异常记录真实 live after', async () => {
        const failWrite = makeHost({failWrite: true})
        const s1 = registerExcelAiTools(failWrite.host)
        try {
            const result = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                values: [['X']]
            }]))
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(s1.store.planCount()).toBe(0)
            expect(failWrite.state.sheets[0].cells[1][1]).toBe('Alpha')
        } finally {
            s1.dispose()
        }
        const failRow = makeHost({failRow: true})
        const s2 = registerExcelAiTools(failRow.host)
        try {
            const result = await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 1}]))
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(s2.store.planCount()).toBe(0)
            expect(failRow.state.sheets[0].cells[1][1]).toBe('Alpha')
        } finally {
            s2.dispose()
        }
        const noopFail = makeHost({failWrite: true})
        const s3 = registerExcelAiTools(noopFail.host)
        try {
            const result = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['Alpha']]},
                {action: 'SET_VALUES', range: {row: 1, col: 2, rowCount: 1, colCount: 1}, values: [['Y']]}
            ]))
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(s3.store.planCount()).toBe(0)
        } finally {
            s3.dispose()
        }
        const cancelHost = makeHost()
        const store = new ExcelAiLocalStore()
        const cancelled = await runExcelEdit(cancelHost.host, store, editArgs([{
            action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['X']]
        }]), {abandoned: true} as never)
        expect(['stale', 'rejected']).toContain(JSON.parse(cancelled).status)
        expect(store.planCount()).toBe(0)

        const rowError = makeHost({rowAppliedWithError: true})
        const s4 = registerExcelAiTools(rowError.host)
        try {
            const result = await run('excel_edit', editArgs([{action: 'INSERT_ROWS', row: 2}]))
            expect(result.parsed.status).toBe('partially_applied')
            const plan = s4.store.plan(result.parsed.planId as string)
            expect(plan).not.toBeNull()
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('rows')
            if (step?.kind === 'rows') {
                expect(step.afterRows).toEqual([['', '', '', '']])
                expect(step.beforeRows).toEqual([['A2', 'Beta', '2', 'y']])
            }
        } finally {
            s4.dispose()
        }
    })

    it('excel_history 支持 replace+edit 混合计划 UNDO/REDO，后续失败聚合 partially_applied', async () => {
        const options: {failLegacyWrite?: boolean} = {}
        const {host, state} = makeHost(options)
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_replace', {
                workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'AlphaX'
            })).parsed.status).toBe('succeeded')
            expect((await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 2, col: 1, rowCount: 1, colCount: 1},
                values: [['Edited']]
            }]))).parsed.status).toBe('succeeded')
            const undo = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(undo.parsed.status).toBe('undone')
            expect(undo.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].cells[1][1]).toBe('Alpha')
            expect(state.sheets[0].cells[2][1]).toBe('Beta')
            const redo = await run('excel_history', {action: 'REDO', steps: 2})
            expect(redo.parsed.status).toBe('redone')
            expect(redo.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].cells[1][1]).toBe('AlphaX')
            expect(state.sheets[0].cells[2][1]).toBe('Edited')

            options.failLegacyWrite = true
            const partial = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(partial.parsed.status).toBe('partially_applied')
            expect(partial.parsed.appliedSteps).toBe(1)
            expect(state.sheets[0].cells[2][1]).toBe('Beta')
            expect(state.sheets[0].cells[1][1]).toBe('AlphaX')
        } finally {
            session.dispose()
        }
    })

    it('PAD 合成以=开头结果与 FILL_DOWN COPY_VALUE 携带 start/step 均整组拒绝零落笔', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const padFormula = await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                mode: 'ADD',
                prefix: '='
            }]))
            expect(padFormula.parsed).toEqual({status: 'rejected'})
            const fillCopyWithStart = await run('excel_edit', editArgs([{
                action: 'FILL_DOWN',
                range: {row: 1, col: 0, rowCount: 3, colCount: 1},
                mode: 'COPY_VALUE',
                start: 1,
                step: 1
            }]))
            expect(fillCopyWithStart.parsed).toEqual({status: 'rejected'})
            expect(state.worksheetWriteCalls).toBe(0)
            expect(state.sheets[0].cells[1][1]).toBe('Alpha')
        } finally {
            session.dispose()
        }
    })

    it('PAD/UPPER/LOWER 仅接受空白/字符串/普通有限数值，布尔/日期/错误/其他整组拒绝', async () => {
        for (const kind of ['boolean', 'date', 'error', 'other'] as const) {
            const {host: h, state} = makeHost({cellKinds: {'1:1': kind}})
            const session = registerExcelAiTools(h)
            try {
                const result = await run('excel_edit', editArgs([{
                    action: 'PAD',
                    range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                    mode: 'ADD',
                    prefix: 'x'
                }]))
                expect(result.parsed, kind).toEqual({status: 'rejected'})
                const upper = await run('excel_edit', editArgs([{
                    action: 'UPPER',
                    range: {row: 1, col: 1, rowCount: 1, colCount: 1}
                }]))
                expect(upper.parsed, kind).toEqual({status: 'rejected'})
                expect(state.worksheetWriteCalls, kind).toBe(0)
            } finally {
                session.dispose()
            }
        }
        const numeric = makeHost({cellKinds: {'1:2': 'number'}})
        const numSession = registerExcelAiTools(numeric.host)
        try {
            const pad = await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 2, rowCount: 1, colCount: 1},
                mode: 'ADD',
                prefix: 'n'
            }]))
            expect(pad.parsed.status).toBe('succeeded')
            expect(numeric.state.sheets[0].cells[1][2]).toBe('n1')
            const upper = await run('excel_edit', editArgs([{
                action: 'UPPER',
                range: {row: 1, col: 2, rowCount: 1, colCount: 1}
            }]))
            expect(upper.parsed.status).toBe('succeeded')
            expect(numeric.state.sheets[0].cells[1][2]).toBe('n1')
        } finally {
            numSession.dispose()
        }
        const missing = makeHost()
        delete missing.host.worksheetCellKinds
        const missSession = registerExcelAiTools(missing.host)
        try {
            const result = await run('excel_edit', editArgs([{
                action: 'PAD',
                range: {row: 1, col: 1, rowCount: 1, colCount: 1},
                mode: 'ADD',
                prefix: 'x'
            }]))
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(missing.state.worksheetWriteCalls).toBe(0)
        } finally {
            missSession.dispose()
        }
    })

    it('DELETE_ROWS 2500×2列快照两份=10000 在读取前以 EXCEL_EDIT_LIMIT_EXCEEDED 拒绝', async () => {
        const cells = Array.from({length: 2501}, (_, r) =>
            r === 0 ? ['头1', '头2'] : [`a${r}`, `b${r}`])
        const {host, state} = makeHost({sheets: [baseSheet({cells})]})
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 1, count: 2500}]))
            expect(result.parsed).toEqual({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
            expect(state.listReads).toHaveLength(0)
            expect(state.rowOps).toHaveLength(0)
            expect(state.sheets[0].cells).toHaveLength(2501)
        } finally {
            session.dispose()
        }
    })

    it('写成功但连续回读不可用仍按宿主 applied 记录真实变化并返回 partially_applied', async () => {
        const cellHost = makeHost({blockReadsAfterWrite: true})
        const cellSession = registerExcelAiTools(cellHost.host)
        try {
            const result = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                values: [['X'], ['Y']]
            }]))
            expect(result.parsed.status).toBe('partially_applied')
            expect(cellHost.state.sheets[0].cells[1][1]).toBe('X')
            expect(cellHost.state.sheets[0].cells[2][1]).toBe('Y')
            const plan = cellSession.store.plan(result.parsed.planId as string)
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('cells')
            if (step?.kind === 'cells') {
                expect(step.changes).toEqual([
                    expect.objectContaining({row: 1, col: 1, before: 'Alpha', after: 'X'}),
                    expect.objectContaining({row: 2, col: 1, before: 'Beta', after: 'Y'})
                ])
            }
        } finally {
            cellSession.dispose()
        }
        const insertHost = makeHost({blockReadsAfterWrite: true})
        const insertSession = registerExcelAiTools(insertHost.host)
        try {
            const result = await run('excel_edit', editArgs([{action: 'INSERT_ROWS', row: 2}]))
            expect(result.parsed.status).toBe('partially_applied')
            const plan = insertSession.store.plan(result.parsed.planId as string)
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('rows')
            if (step?.kind === 'rows') {
                expect(step.beforeRows).toEqual([['A2', 'Beta', '2', 'y']])
                expect(step.afterRows).toBeUndefined()
            }
        } finally {
            insertSession.dispose()
        }
        const deleteHost = makeHost({blockReadsAfterWrite: true})
        const deleteSession = registerExcelAiTools(deleteHost.host)
        try {
            const result = await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 1}]))
            expect(result.parsed.status).toBe('partially_applied')
            const plan = deleteSession.store.plan(result.parsed.planId as string)
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('rows')
            if (step?.kind === 'rows') {
                expect(step.afterRows).toBeUndefined()
            }
            expect(deleteHost.state.sheets[0].cells[1][0]).toBe('A2')
            deleteHost.state.blockReadsAfterWrite = false
            const undo = await run('excel_history', {action: 'UNDO'})
            expect(undo.parsed).toMatchObject({status: 'rejected', appliedSteps: 0})
            expect(deleteHost.state.sheets[0].cells[1][0]).toBe('A2')
        } finally {
            deleteSession.dispose()
        }
    })

    it('宿主抛错前已部分写入时按实时页记录真实变化并返回 partially_applied', async () => {
        const cellHost = makeHost({silentPartialWrite: true})
        const cellSession = registerExcelAiTools(cellHost.host)
        try {
            const result = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                values: [['X'], ['Y']]
            }]))
            expect(result.parsed.status).toBe('partially_applied')
            expect(cellHost.state.sheets[0].cells[1][1]).toBe('X')
            expect(cellHost.state.sheets[0].cells[2][1]).toBe('Beta')
            const plan = cellSession.store.plan(result.parsed.planId as string)
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('cells')
            if (step?.kind === 'cells') {
                expect(step.changes).toEqual([
                    expect.objectContaining({row: 1, col: 1, before: 'Alpha', after: 'X'})
                ])
            }
        } finally {
            cellSession.dispose()
        }
        const rowHost = makeHost({silentRowFailure: true})
        const rowSession = registerExcelAiTools(rowHost.host)
        try {
            const result = await run('excel_edit', editArgs([{action: 'DELETE_ROWS', row: 1}]))
            expect(result.parsed.status).toBe('partially_applied')
            expect(rowHost.state.sheets[0].cells[1][0]).toBe('A2')
            const plan = rowSession.store.plan(result.parsed.planId as string)
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('rows')
            if (step?.kind === 'rows') {
                expect(step.afterRows).toEqual([['A2', 'Beta', '2', 'y']])
            }
        } finally {
            rowSession.dispose()
        }
    })

    it('顺序影子类型：空单元格 SET→PAD 与数值 SET→UPPER/LOWER 不丢失新值或跳过转换', async () => {
        const blankHost = makeHost()
        const blankSession = registerExcelAiTools(blankHost.host)
        try {
            const result = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 3, col: 3, rowCount: 1, colCount: 1}, values: [['abc']]},
                {action: 'PAD', range: {row: 3, col: 3, rowCount: 1, colCount: 1}, mode: 'ADD', prefix: 'x'}
            ]))
            expect(result.parsed.status).toBe('succeeded')
            expect(blankHost.state.sheets[0].cells[3][3]).toBe('xabc')
        } finally {
            blankSession.dispose()
        }
        const upperHost = makeHost({cellKinds: {'1:1': 'number'}})
        const upperSession = registerExcelAiTools(upperHost.host)
        try {
            const result = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['abc']]},
                {action: 'UPPER', range: {row: 1, col: 1, rowCount: 1, colCount: 1}}
            ]))
            expect(result.parsed.status).toBe('succeeded')
            expect(upperHost.state.sheets[0].cells[1][1]).toBe('ABC')
        } finally {
            upperSession.dispose()
        }
        const lowerHost = makeHost({cellKinds: {'1:1': 'number'}})
        const lowerSession = registerExcelAiTools(lowerHost.host)
        try {
            const result = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['ABC']]},
                {action: 'LOWER', range: {row: 1, col: 1, rowCount: 1, colCount: 1}}
            ]))
            expect(result.parsed.status).toBe('succeeded')
            expect(lowerHost.state.sheets[0].cells[1][1]).toBe('abc')
        } finally {
            lowerSession.dispose()
        }
    })

    it('顺序影子类型随插删行平移并保留 COPY_RANGE 源类型', async () => {
        const insertHost = makeHost({cellKinds: {'1:1': 'number'}})
        const insertSession = registerExcelAiTools(insertHost.host)
        try {
            const result = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['abc']]},
                {action: 'INSERT_ROWS', row: 1},
                {action: 'UPPER', range: {row: 2, col: 1, rowCount: 1, colCount: 1}}
            ]))
            expect(result.parsed.status).toBe('succeeded')
            expect(insertHost.state.sheets[0].cells[2][1]).toBe('ABC')
        } finally {
            insertSession.dispose()
        }
        const deleteHost = makeHost({cellKinds: {'2:1': 'number'}})
        const deleteSession = registerExcelAiTools(deleteHost.host)
        try {
            const result = await run('excel_edit', editArgs([
                {action: 'SET_VALUES', range: {row: 2, col: 1, rowCount: 1, colCount: 1}, values: [['xyz']]},
                {action: 'DELETE_ROWS', row: 1, count: 1},
                {action: 'UPPER', range: {row: 1, col: 1, rowCount: 1, colCount: 1}}
            ]))
            expect(result.parsed.status).toBe('succeeded')
            expect(deleteHost.state.sheets[0].cells[1][1]).toBe('XYZ')
        } finally {
            deleteSession.dispose()
        }
        const copyHost = makeHost({cellKinds: {'1:1': 'number'}})
        const copySession = registerExcelAiTools(copyHost.host)
        try {
            const result = await run('excel_edit', editArgs([
                {
                    action: 'COPY_RANGE',
                    sourceRange: {row: 1, col: 1, rowCount: 1, colCount: 1},
                    targetRange: {row: 2, col: 1, rowCount: 1, colCount: 1}
                },
                {action: 'UPPER', range: {row: 2, col: 1, rowCount: 1, colCount: 1}}
            ]))
            expect(result.parsed.status).toBe('succeeded')
            expect(copyHost.state.sheets[0].cells[2][1]).toBe('Alpha')
        } finally {
            copySession.dispose()
        }
    })

    it('首次回读不匹配时保留首次真实矩阵：第二次回读 null 仍保存真实 after 而非计划值', async () => {
        const {host, state} = makeHost({mismatchThenNull: true})
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_edit', editArgs([{
                action: 'SET_VALUES',
                range: {row: 1, col: 1, rowCount: 2, colCount: 1},
                values: [['X'], ['Y']]
            }]))
            expect(result.parsed.status).toBe('partially_applied')
            expect(state.postWriteReads).toBe(1)
            expect(state.sheets[0].cells[1][1]).toBe('X')
            expect(state.sheets[0].cells[2][1]).toBe('Beta')
            const plan = session.store.plan(result.parsed.planId as string)
            const step = plan?.editSteps?.[0]
            expect(step?.kind).toBe('cells')
            if (step?.kind === 'cells') {
                expect(step.changes).toEqual([
                    expect.objectContaining({row: 1, col: 1, before: 'Alpha', after: 'X'})
                ])
            }
        } finally {
            session.dispose()
        }
    })
})
