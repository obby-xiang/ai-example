import type {
    ActiveSheetRef,
    ExcelRange,
    SheetCellUpdate,
    SheetWriteOutcome,
    WorkbookStructure
} from '@/types/excel-ai'
import type { ExcelAiHost } from '@/utils/excel-ai-tools'
import { isRegisteredDataSheetEntry } from '@/utils/excel-data-sheets'

export interface FixtureSheet {
    sheetName: string
    sheetIndex: number
    visible?: boolean
    headers?: string[]
    rows: string[][]
    texts?: string[][]
    formulas?: string[][]
}

export interface RangeReadRecord {
    sheetName: string
    sheetIndex: number
    range: ExcelRange
    target: 'VALUE' | 'TEXT' | 'FORMULA'
}

export function sheetColCount(sheet: FixtureSheet): number {
    return Math.max(
        sheet.headers?.length ?? 0,
        ...sheet.rows.map((row) => row.length),
        0
    )
}

export function buildStructure(sheets: FixtureSheet[], activeIndex: number): WorkbookStructure {
    return {
        source: 'live',
        activeSheetIndex: activeIndex,
        sheets: sheets.map((sheet) => {
            const visible = sheet.visible !== false
            return {
                sheetName: sheet.sheetName,
                sheetIndex: sheet.sheetIndex,
                visible,
                dataRowCount: sheet.rows.length,
                colCount: sheetColCount(sheet),
                registered: isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible})
            }
        })
    }
}

function normalizedCell(value: unknown): string {
    return value === null || value === undefined ? '' : String(value)
}

export function readTableRange(
    sheet: FixtureSheet,
    range: ExcelRange,
    target: 'VALUE' | 'TEXT' | 'FORMULA'
): string[][] {
    const matrix = target === 'FORMULA' ? sheet.formulas : target === 'TEXT' ? sheet.texts : sheet.rows
    const out: string[][] = []
    for (let r = range.row; r < range.row + range.rowCount; r += 1) {
        const row: string[] = []
        for (let c = range.col; c < range.col + range.colCount; c += 1) {
            if (target === 'TEXT') {
                row.push(normalizedCell(matrix?.[r]?.[c] ?? sheet.rows[r]?.[c]))
            } else if (target === 'FORMULA') {
                row.push(normalizedCell(matrix?.[r]?.[c]))
            } else {
                row.push(normalizedCell(sheet.rows[r]?.[c]))
            }
        }
        out.push(row)
    }
    return out
}

export interface MockExcelHostOptions {
    workbookId?: string
    taskId?: string
    defCode?: string
    sheets: FixtureSheet[]
    activeIndex?: number
    partialWrite?: boolean
    failWriteAt?: number
    writeGuard?: () => boolean
}

export interface MockExcelHostState {
    sheets: FixtureSheet[]
    activeIndex: number
    version: number
    writeCalls: number
    writes: SheetCellUpdate[]
    reads: RangeReadRecord[]
    rangeSelections: ExcelRange[]
    selectSheetCalls: string[]
}

export function createExcelTestHost(options: MockExcelHostOptions): {
    host: ExcelAiHost
    state: MockExcelHostState
} {
    const workbookId = options.workbookId ?? '7:DEMO'
    const taskId = options.taskId ?? '7'
    const defCode = options.defCode ?? 'DEMO'
    const state: MockExcelHostState = {
        sheets: options.sheets,
        activeIndex: options.activeIndex ?? 0,
        version: 1,
        writeCalls: 0,
        writes: [],
        reads: [],
        rangeSelections: [],
        selectSheetCalls: []
    }
    const sheetByIndex = (index: number): FixtureSheet | null =>
        state.sheets.find((sheet) => sheet.sheetIndex === index) ?? null
    const activeSheet = (): ActiveSheetRef | null => {
        const sheet = sheetByIndex(state.activeIndex)
        return sheet ? {sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex} : null
    }
    const structure = (): WorkbookStructure => buildStructure(state.sheets, state.activeIndex)
    const host: ExcelAiHost = {
        workbooks: () => [{workbookId, defCode, name: '演示配置'}],
        currentWorkbookId: () => workbookId,
        workbookName: () => '演示配置',
        workbookInstanceId: () => 'wb-1',
        loadGeneration: () => 1,
        contentVersion: () => state.version,
        activeSheet,
        structure,
        readRange: (sheetRef, range, target) => {
            state.reads.push({
                sheetName: sheetRef.sheetName,
                sheetIndex: sheetRef.sheetIndex,
                range: {...range},
                target
            })
            const sheet = state.sheets.find((item) =>
                item.sheetIndex === sheetRef.sheetIndex && item.sheetName === sheetRef.sheetName)
            if (!sheet) {
                return null
            }
            const visible = sheet.visible !== false
            if (!isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible})) {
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
            state.selectSheetCalls.push(ref.sheetName)
            const hit = state.sheets.find((sheet) => sheet.sheetName === ref.sheetName
                && sheet.sheetIndex === ref.sheetIndex)
            if (!hit) {
                return false
            }
            state.activeIndex = hit.sheetIndex
            return true
        },
        selectRange: (range) => {
            state.rangeSelections.push({...range})
            return true
        },
        writeCells: (updates) => {
            state.writeCalls += 1
            state.writes.push(...updates.map((update) => ({...update})))
            if (options.failWriteAt && state.writeCalls === options.failWriteAt) {
                return {applied: [], error: new Error('engine failure')}
            }
            const sheet = sheetByIndex(state.activeIndex)
            if (!sheet) {
                return {applied: [], error: new Error('no active sheet')}
            }
            const toApply = options.partialWrite ? updates.slice(0, 1) : updates
            const applied: SheetCellUpdate[] = []
            for (const update of toApply) {
                const row = sheet.rows[update.row] ?? []
                row[update.col] = normalizedCell(update.value)
                sheet.rows[update.row] = row
                applied.push(update)
            }
            if (applied.length > 0) {
                state.version += 1
            }
            const outcome: SheetWriteOutcome = {applied}
            if (options.partialWrite && updates.length > 1) {
                outcome.error = new Error('partial')
            }
            return outcome
        }
    }
    if (options.writeGuard) {
        host.writeGuard = options.writeGuard
    }
    void taskId
    return {host, state}
}

export function cloneFixtureSheets(sheets: FixtureSheet[]): FixtureSheet[] {
    return sheets.map((sheet) => ({
        ...sheet,
        headers: sheet.headers ? [...sheet.headers] : undefined,
        rows: sheet.rows.map((row) => [...row]),
        texts: sheet.texts ? sheet.texts.map((row) => [...row]) : undefined,
        formulas: sheet.formulas ? sheet.formulas.map((row) => [...row]) : undefined
    }))
}
