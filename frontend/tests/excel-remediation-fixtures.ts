import type {
    ActiveSheetRef,
    ExcelRange,
    SheetCellUpdate,
    SheetWriteOutcome,
    WorkbookStructure
} from '@/types/excel-ai'
import type { ExcelAiHost } from '@/utils/excel-ai-tools'
import { isRegisteredDataSheetEntry, preflightWorkbookStructure } from '@/utils/excel-data-sheets'
import { readRegisteredRange, structureOfWorkbook, type WorkbookLike, type WorksheetLike } from '@/utils/excel-worksheet-read'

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

export interface RealWorksheetSpec {
    name: string
    rows: unknown[][]
    formulas?: unknown[][]
    visible?: boolean | number
}

export interface RealWorkbookSpec {
    workbookId: string
    defCode: string
    name: string
    sheets: RealWorksheetSpec[]
    activeIndex?: number
}

export interface RealGetArrayCall {
    workbookId: string
    sheetIndex: number
    row: number
    col: number
    rowCount: number
    colCount: number
    getFormula: boolean
}

export interface RealReadCall {
    sheetName: string
    sheetIndex: number
    range: ExcelRange
    target: 'VALUE' | 'TEXT' | 'FORMULA'
    dataRowCount?: number
}

export interface RealExcelHostState {
    currentWorkbookId: string
    activeIndexes: Record<string, number>
    versions: Record<string, number>
    writes: SheetCellUpdate[]
    structureCalls: number
    readCalls: RealReadCall[]
    getArrayCalls: RealGetArrayCall[]
    navigateCalls: string[]
    selectSheetCalls: string[]
    rangeSelections: ExcelRange[]
}

export function createRealWorksheetExcelHost(workbookSpecs: RealWorkbookSpec[]): {
    host: ExcelAiHost
    state: RealExcelHostState
} {
    if (workbookSpecs.length === 0) {
        throw new Error('at least one workbook spec required')
    }
    const state: RealExcelHostState = {
        currentWorkbookId: workbookSpecs[0].workbookId,
        activeIndexes: Object.fromEntries(workbookSpecs.map((spec) => [spec.workbookId, spec.activeIndex ?? 0])),
        versions: Object.fromEntries(workbookSpecs.map((spec) => [spec.workbookId, 1])),
        writes: [],
        structureCalls: 0,
        readCalls: [],
        getArrayCalls: [],
        navigateCalls: [],
        selectSheetCalls: [],
        rangeSelections: []
    }
    const specsById = new Map(workbookSpecs.map((spec) => [spec.workbookId, spec]))
    const workbookObjects = new Map<string, WorkbookLike>()
    for (const spec of workbookSpecs) {
        const sheets: WorksheetLike[] = spec.sheets.map((sheet, sheetIndex) => {
            const colCount = Math.max(0, ...sheet.rows.map((row) => row.length))
            return {
                name: () => sheet.name,
                visible: () => sheet.visible ?? true,
                getRowCount: () => sheet.rows.length,
                getColumnCount: () => colCount,
                getArray: (row, col, rowCount, colCountArg, getFormula = false) => {
                    state.getArrayCalls.push({
                        workbookId: spec.workbookId, sheetIndex, row, col, rowCount, colCount: colCountArg, getFormula
                    })
                    const matrix: unknown[][] = []
                    for (let r = 0; r < rowCount; r += 1) {
                        const line: unknown[] = []
                        for (let c = 0; c < colCountArg; c += 1) {
                            if (getFormula) {
                                const formula = sheet.formulas?.[row + r]?.[col + c]
                                line.push(formula !== undefined && formula !== '' ? formula : null)
                            } else {
                                line.push(sheet.rows[row + r]?.[col + c])
                            }
                        }
                        matrix.push(line)
                    }
                    return matrix
                }
            }
        })
        workbookObjects.set(spec.workbookId, {
            getSheetCount: () => sheets.length,
            getSheet: (index) => sheets[index] ?? null,
            getActiveSheetIndex: () => state.activeIndexes[spec.workbookId] ?? 0
        })
    }
    const specOf = (workbookId: string): RealWorkbookSpec => {
        const spec = specsById.get(workbookId)
        if (!spec) {
            throw new Error(`unknown workbook ${workbookId}`)
        }
        return spec
    }
    const workbookOf = (workbookId: string): WorkbookLike => {
        const workbook = workbookObjects.get(workbookId)
        if (!workbook) {
            throw new Error(`unknown workbook ${workbookId}`)
        }
        return workbook
    }
    const activeOf = (workbookId: string): ActiveSheetRef | null => {
        const spec = specOf(workbookId)
        const index = state.activeIndexes[workbookId] ?? 0
        const sheet = spec.sheets[index]
        return sheet ? {sheetName: sheet.name, sheetIndex: index} : null
    }
    const host: ExcelAiHost = {
        workbooks: () => workbookSpecs.map((spec) => ({
            workbookId: spec.workbookId, defCode: spec.defCode, name: spec.name
        })),
        currentWorkbookId: () => state.currentWorkbookId,
        workbookName: (defCode) => workbookSpecs.find((spec) => spec.defCode === defCode)?.name ?? defCode,
        workbookInstanceId: () => `wb-${state.currentWorkbookId}`,
        loadGeneration: () => 1,
        contentVersion: () => state.versions[state.currentWorkbookId] ?? 1,
        activeSheet: () => activeOf(state.currentWorkbookId),
        structure: () => {
            state.structureCalls += 1
            return structureOfWorkbook(workbookOf(state.currentWorkbookId))
        },
        preflightNavigation: async (target) => {
            if (!specsById.has(target.workbookId)) {
                return false
            }
            return preflightWorkbookStructure(
                structureOfWorkbook(workbookOf(target.workbookId)),
                activeOf(target.workbookId),
                target
            )
        },
        navigateToWorkbook: async (defCode) => {
            state.navigateCalls.push(defCode)
            const target = workbookSpecs.find((spec) => spec.defCode === defCode)
            if (!target) {
                throw new Error(`unknown defCode ${defCode}`)
            }
            state.currentWorkbookId = target.workbookId
        },
        selectSheet: async (ref) => {
            state.selectSheetCalls.push(ref.sheetName)
            const spec = specOf(state.currentWorkbookId)
            const hit = spec.sheets.find((sheet, index) =>
                sheet.name === ref.sheetName && index === ref.sheetIndex)
            if (!hit) {
                return false
            }
            state.activeIndexes[state.currentWorkbookId] = ref.sheetIndex
            return true
        },
        selectRange: (range) => {
            state.rangeSelections.push({...range})
            return true
        },
        writeCells: (updates) => {
            state.writes.push(...updates.map((update) => ({...update})))
            const spec = specOf(state.currentWorkbookId)
            const sheet = spec.sheets[state.activeIndexes[state.currentWorkbookId] ?? 0]
            if (!sheet) {
                return {applied: [], error: new Error('no active sheet')}
            }
            const applied: SheetCellUpdate[] = []
            for (const update of updates) {
                const viewportRow = update.row + 1
                const row = sheet.rows[viewportRow] ?? []
                row[update.col] = String(update.value)
                sheet.rows[viewportRow] = row
                applied.push(update)
            }
            if (applied.length > 0) {
                state.versions[state.currentWorkbookId] = (state.versions[state.currentWorkbookId] ?? 1) + 1
            }
            return {applied}
        },
        readRange: (sheetRef, range, target, dataRowCount) => {
            state.readCalls.push({
                sheetName: sheetRef.sheetName,
                sheetIndex: sheetRef.sheetIndex,
                range: {...range},
                target,
                dataRowCount
            })
            return readRegisteredRange(
                workbookOf(state.currentWorkbookId),
                sheetRef.sheetName,
                sheetRef.sheetIndex,
                range,
                target,
                dataRowCount
            )
        }
    }
    return {host, state}
}
