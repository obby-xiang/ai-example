/**
 * AI excel_edit：普通数据编辑与可恢复计划。
 *
 * <p>所有坐标均为独立 ExcelWorksheetRange 真实 0 基（含表头）坐标；先在有界内存影子状态上
 * 按顺序预检，全部通过后才按同序落笔。公式单元格、合并相交、越界与任何上限超限均整组拒绝；
 * 真实落笔后未完整成功返回 partially_applied 并保存真实 after，不读取整表。
 */
import type { UiEventLifetime } from '@/stores/workspace'
import type {
    ActiveSheetRef,
    ExcelEditAction,
    ExcelEditOperation,
    ExcelWorksheetCellKind,
    ExcelWorksheetCellUpdate,
    ExcelWorksheetRange,
    TrustedHeaderMetadata
} from '@/types/excel-ai'
import type { ExcelAiHost } from '@/utils/excel-ai-tools'
import {
    type ExcelAiLocalStore,
    type ExcelEditCellChange,
    type ExcelEditCellStep,
    type ExcelEditPlanStep,
    type ExcelEditRowsStep,
    type LocalEditPlan
} from '@/utils/excel-ai-plans'

export const EXCEL_EDIT_LIMIT_EXCEEDED = 'EXCEL_EDIT_LIMIT_EXCEEDED'
export const MAX_EDIT_OPERATIONS = 50
export const MAX_EDIT_ROW_COUNT = 5000
export const MAX_EDIT_PLAN_CELLS = 5000
export const MAX_EDIT_TEXT = 10000
const WORKSHEET_RANGE_KEYS = new Set(['row', 'col', 'rowCount', 'colCount'])
const EDIT_ACTIONS = new Set<ExcelEditAction>(['SET_VALUES', 'CLEAR_VALUES', 'INSERT_ROWS', 'DELETE_ROWS',
    'PAD', 'UPPER', 'LOWER', 'FILL_DOWN', 'COPY_RANGE'])
const ARG_KEYS = new Set(['workbookId', 'sheetName', 'sheetIndex', 'operations'])
const OPERATION_KEYS: Record<ExcelEditAction, Set<string>> = {
    SET_VALUES: new Set(['action', 'range', 'values']),
    CLEAR_VALUES: new Set(['action', 'range']),
    INSERT_ROWS: new Set(['action', 'row', 'count']),
    DELETE_ROWS: new Set(['action', 'row', 'count']),
    PAD: new Set(['action', 'range', 'mode', 'prefix', 'suffix']),
    UPPER: new Set(['action', 'range']),
    LOWER: new Set(['action', 'range']),
    FILL_DOWN: new Set(['action', 'range', 'mode', 'start', 'step']),
    COPY_RANGE: new Set(['action', 'sourceRange', 'targetRange'])
}

interface ParsedEditArgs {
    workbookId: string
    sheetName?: string
    sheetIndex?: number
    operations: ExcelEditOperation[]
}

function rejectedResult(): string {
    return JSON.stringify({status: 'rejected'})
}

function resultText(value: Record<string, unknown>): string {
    return JSON.stringify(value)
}

function isObject(value: unknown): value is Record<string, unknown> {
    return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function hasOnlyKeys(record: Record<string, unknown>, allowed: Set<string>): boolean {
    return Object.keys(record).every((key) => allowed.has(key))
}

function parseRange(value: unknown): ExcelWorksheetRange | null {
    if (!isObject(value) || !hasOnlyKeys(value, WORKSHEET_RANGE_KEYS)) {
        return null
    }
    const {row, col, rowCount, colCount} = value
    if (![row, col, rowCount, colCount].every((item) => typeof item === 'number' && Number.isInteger(item))) {
        return null
    }
    if ((row as number) < 0 || (col as number) < 0 || (rowCount as number) < 1 || (colCount as number) < 1) {
        return null
    }
    return {row: row as number, col: col as number, rowCount: rowCount as number, colCount: colCount as number}
}

function parseText(value: unknown): string | null {
    return typeof value === 'string' && value.length <= MAX_EDIT_TEXT ? value : null
}

function parseOptionalAffix(value: unknown): string | null | undefined {
    if (value === undefined || value === null) {
        return undefined
    }
    return parseText(value) ?? null
}

function parseOperation(value: unknown): ExcelEditOperation | 'limit' | null {
    if (!isObject(value) || typeof value.action !== 'string' || !EDIT_ACTIONS.has(value.action as ExcelEditAction)) {
        return null
    }
    const action = value.action as ExcelEditAction
    if (!hasOnlyKeys(value, OPERATION_KEYS[action])) {
        return null
    }
    const op: ExcelEditOperation = {action}
    if (value.range !== undefined) {
        const range = parseRange(value.range)
        if (!range) {
            return null
        }
        op.range = range
    }
    if (value.sourceRange !== undefined) {
        const sourceRange = parseRange(value.sourceRange)
        if (!sourceRange) {
            return null
        }
        op.sourceRange = sourceRange
    }
    if (value.targetRange !== undefined) {
        const targetRange = parseRange(value.targetRange)
        if (!targetRange) {
            return null
        }
        op.targetRange = targetRange
    }
    if (value.values !== undefined) {
        if (!Array.isArray(value.values) || value.values.length < 1) {
            return null
        }
        const rows: string[][] = []
        for (const rawRow of value.values) {
            if (!Array.isArray(rawRow) || rawRow.length < 1) {
                return null
            }
            const row: string[] = []
            for (const cell of rawRow) {
                if (typeof cell !== 'string') {
                    return null
                }
                if (cell.length > MAX_EDIT_TEXT) {
                    return 'limit'
                }
                row.push(cell)
            }
            rows.push(row)
        }
        op.values = rows
    }
    if (value.row !== undefined && value.row !== null) {
        if (typeof value.row !== 'number' || !Number.isInteger(value.row) || value.row < 0) {
            return null
        }
        op.row = value.row
    }
    if (value.count !== undefined && value.count !== null) {
        if (typeof value.count !== 'number' || !Number.isInteger(value.count)) {
            return null
        }
        if (value.count < 1) {
            return null
        }
        if (value.count > MAX_EDIT_ROW_COUNT) {
            return 'limit'
        }
        op.count = value.count
    }
    if (value.mode !== undefined && value.mode !== null) {
        if (typeof value.mode !== 'string'
            || !['ADD', 'REMOVE', 'COPY_VALUE', 'NUMBER_SEQUENCE'].includes(value.mode)) {
            return null
        }
        op.mode = value.mode as ExcelEditOperation['mode']
    }
    if (value.prefix !== undefined) {
        if (typeof value.prefix === 'string' && value.prefix.length > MAX_EDIT_TEXT) {
            return 'limit'
        }
        const prefix = parseOptionalAffix(value.prefix)
        if (prefix === null) {
            return null
        }
        op.prefix = prefix
    }
    if (value.suffix !== undefined) {
        if (typeof value.suffix === 'string' && value.suffix.length > MAX_EDIT_TEXT) {
            return 'limit'
        }
        const suffix = parseOptionalAffix(value.suffix)
        if (suffix === null) {
            return null
        }
        op.suffix = suffix
    }
    if (value.start !== undefined && value.start !== null) {
        if (typeof value.start !== 'number' || !Number.isFinite(value.start)) {
            return null
        }
        op.start = value.start
    }
    if (value.step !== undefined && value.step !== null) {
        if (typeof value.step !== 'number' || !Number.isFinite(value.step)) {
            return null
        }
        op.step = value.step
    }
    return op
}

function parseEditArgs(args: Record<string, unknown>): ParsedEditArgs | 'limit' | null {
    if (!hasOnlyKeys(args, ARG_KEYS) || typeof args.workbookId !== 'string' || args.workbookId.trim() === '') {
        return null
    }
    const hasName = args.sheetName !== undefined && args.sheetName !== null
    const hasIndex = args.sheetIndex !== undefined && args.sheetIndex !== null
    if (hasName !== hasIndex) {
        return null
    }
    if (hasName && (typeof args.sheetName !== 'string' || args.sheetName.trim() === '')) {
        return null
    }
    if (hasIndex && (typeof args.sheetIndex !== 'number' || !Number.isInteger(args.sheetIndex) || args.sheetIndex < 0)) {
        return null
    }
    if (!Array.isArray(args.operations) || args.operations.length < 1) {
        return null
    }
    if (args.operations.length > MAX_EDIT_OPERATIONS) {
        return 'limit'
    }
    const operations: ExcelEditOperation[] = []
    for (const raw of args.operations) {
        const op = parseOperation(raw)
        if (op === 'limit') {
            return 'limit'
        }
        if (!op) {
            return null
        }
        operations.push(op)
    }
    return {
        workbookId: args.workbookId,
        sheetName: hasName ? args.sheetName as string : undefined,
        sheetIndex: hasIndex ? args.sheetIndex as number : undefined,
        operations
    }
}

function validHeaderRows(meta: TrustedHeaderMetadata | null | undefined): number[] | null {
    if (!meta || meta.conflict === true || !Array.isArray(meta.headerRows)) {
        return null
    }
    const rows = meta.headerRows
    if (rows.length < 1 || rows.length > 10) {
        return null
    }
    for (let index = 0; index < rows.length; index += 1) {
        if (!Number.isInteger(rows[index]) || rows[index] < 0 || rows[index] !== index) {
            return null
        }
    }
    return [...rows]
}

function rangeArea(range: ExcelWorksheetRange): number {
    return range.rowCount * range.colCount
}

function rangeWithin(range: ExcelWorksheetRange, rowCount: number, colCount: number): boolean {
    return range.row >= 0 && range.col >= 0 && range.rowCount >= 1 && range.colCount >= 1
        && range.row + range.rowCount <= rowCount
        && range.col + range.colCount <= colCount
}

interface RowSegment {
    kind: 'original' | 'blank'
    start: number
    count: number
}

function sliceSegment(segment: RowSegment, offset: number, count: number): RowSegment {
    return {kind: segment.kind, start: segment.start + offset, count}
}

class VirtualSheet {
    private segments: RowSegment[]

    private overlay = new Map<string, string>()

    private kindOverlay = new Map<string, ExcelWorksheetCellKind>()

    constructor(private readonly host: ExcelAiHost,
                private readonly sheet: ActiveSheetRef,
                private readonly dimensions: {rowCount: number; colCount: number}) {
        this.segments = dimensions.rowCount > 0
            ? [{kind: 'original', start: 0, count: dimensions.rowCount}]
            : []
    }

    get rowCount(): number {
        return this.segments.reduce((total, segment) => total + segment.count, 0)
    }

    get colCount(): number {
        return this.dimensions.colCount
    }

    private originalRowAt(row: number): number | null {
        let offset = 0
        for (const segment of this.segments) {
            if (row < offset + segment.count) {
                return segment.kind === 'original' ? segment.start + (row - offset) : null
            }
            offset += segment.count
        }
        return null
    }

    readRange(range: ExcelWorksheetRange): string[][] | null {
        if (!rangeWithin(range, this.rowCount, this.colCount)) {
            return null
        }
        const out: string[][] = []
        let index = 0
        while (index < range.rowCount) {
            const virtualRow = range.row + index
            const original = this.originalRowAt(virtualRow)
            if (original === null) {
                out.push(Array.from({length: range.colCount}, () => ''))
                index += 1
                continue
            }
            let count = 1
            while (index + count < range.rowCount
                && this.originalRowAt(range.row + index + count) === original + count) {
                count += 1
            }
            const chunk = this.host.readWorksheetRange?.(this.sheet, {
                row: original, col: range.col, rowCount: count, colCount: range.colCount
            }, 'VALUE')
            if (!chunk || chunk.length !== count) {
                return null
            }
            for (const line of chunk) {
                const row = Array.from({length: range.colCount}, (_, c) =>
                    String(line?.[c] ?? ''))
                out.push(row)
            }
            index += count
        }
        for (let r = 0; r < range.rowCount; r += 1) {
            for (let c = 0; c < range.colCount; c += 1) {
                const key = `${range.row + r}:${range.col + c}`
                if (this.overlay.has(key)) {
                    out[r][c] = this.overlay.get(key) as string
                }
            }
        }
        return out
    }

    readCellKinds(range: ExcelWorksheetRange): ExcelWorksheetCellKind[][] | null {
        if (!rangeWithin(range, this.rowCount, this.colCount)) {
            return null
        }
        const out: ExcelWorksheetCellKind[][] = []
        let index = 0
        while (index < range.rowCount) {
            const virtualRow = range.row + index
            const original = this.originalRowAt(virtualRow)
            if (original === null) {
                out.push(Array.from({length: range.colCount}, () => 'blank' as ExcelWorksheetCellKind))
                index += 1
                continue
            }
            let count = 1
            while (index + count < range.rowCount
                && this.originalRowAt(range.row + index + count) === original + count) {
                count += 1
            }
            const chunk = this.host.worksheetCellKinds?.(this.sheet, {
                row: original, col: range.col, rowCount: count, colCount: range.colCount
            })
            if (!chunk || chunk.length !== count) {
                return null
            }
            for (let r = 0; r < count; r += 1) {
                const line = chunk[r]
                if (!line || line.length !== range.colCount) {
                    return null
                }
                out.push(Array.from({length: range.colCount}, (_, c) => line[c]))
            }
            index += count
        }
        for (let r = 0; r < range.rowCount; r += 1) {
            for (let c = 0; c < range.colCount; c += 1) {
                const key = `${range.row + r}:${range.col + c}`
                if (this.kindOverlay.has(key)) {
                    out[r][c] = this.kindOverlay.get(key) as ExcelWorksheetCellKind
                }
            }
        }
        return out
    }

    readFormulaRange(range: ExcelWorksheetRange): 'none' | 'formula' | 'error' {
        if (!rangeWithin(range, this.rowCount, this.colCount)) {
            return 'error'
        }
        let index = 0
        while (index < range.rowCount) {
            const virtualRow = range.row + index
            const original = this.originalRowAt(virtualRow)
            if (original === null) {
                index += 1
                continue
            }
            let count = 1
            while (index + count < range.rowCount
                && this.originalRowAt(range.row + index + count) === original + count) {
                count += 1
            }
            const chunk = this.host.readWorksheetRange?.(this.sheet, {
                row: original, col: range.col, rowCount: count, colCount: range.colCount
            }, 'FORMULA')
            if (!chunk || chunk.length !== count) {
                return 'error'
            }
            for (const line of chunk) {
                for (const cell of line ?? []) {
                    if (typeof cell === 'string' && cell.trim().startsWith('=')) {
                        return 'formula'
                    }
                }
            }
            index += count
        }
        return 'none'
    }

    writeCells(changes: Array<{row: number; col: number; value: string; kind?: ExcelWorksheetCellKind}>): void {
        for (const change of changes) {
            const key = `${change.row}:${change.col}`
            this.overlay.set(key, change.value)
            this.kindOverlay.set(key, change.kind ?? (change.value === '' ? 'blank' : 'string'))
        }
    }

    private shiftOverlays(row: number, count: number, remove: boolean): void {
        const end = row + count
        const shift = <T>(source: Map<string, T>): Map<string, T> => {
            const shifted = new Map<string, T>()
            for (const [key, value] of source) {
                const [r, c] = key.split(':')
                const rowIndex = Number(r)
                if (remove) {
                    if (rowIndex >= row && rowIndex < end) {
                        continue
                    }
                    shifted.set(`${rowIndex >= end ? rowIndex - count : rowIndex}:${c}`, value)
                } else {
                    shifted.set(`${rowIndex >= row ? rowIndex + count : rowIndex}:${c}`, value)
                }
            }
            return shifted
        }
        this.overlay = shift(this.overlay)
        this.kindOverlay = shift(this.kindOverlay)
    }

    insertRows(row: number, count: number): void {
        this.shiftOverlays(row, count, false)
        const out: RowSegment[] = []
        let offset = 0
        let inserted = false
        for (const segment of this.segments) {
            const end = offset + segment.count
            if (!inserted && row <= offset) {
                out.push({kind: 'blank', start: 0, count})
                inserted = true
            }
            if (!inserted && row > offset && row < end) {
                const inside = row - offset
                out.push(sliceSegment(segment, 0, inside))
                out.push({kind: 'blank', start: 0, count})
                out.push(sliceSegment(segment, inside, segment.count - inside))
                inserted = true
            } else {
                out.push(segment)
            }
            offset = end
        }
        if (!inserted) {
            out.push({kind: 'blank', start: 0, count})
        }
        this.segments = out
    }

    deleteRows(row: number, count: number): void {
        const end = row + count
        this.shiftOverlays(row, count, true)
        const out: RowSegment[] = []
        let offset = 0
        for (const segment of this.segments) {
            const segmentStart = offset
            const segmentEnd = offset + segment.count
            offset = segmentEnd
            if (segmentEnd <= row || segmentStart >= end) {
                out.push(segment)
                continue
            }
            const before = Math.max(0, row - segmentStart)
            const afterStart = Math.max(0, end - segmentStart)
            const after = segment.count - afterStart
            if (before > 0) {
                out.push(sliceSegment(segment, 0, before))
            }
            if (after > 0) {
                out.push(sliceSegment(segment, afterStart, after))
            }
        }
        this.segments = out
    }
}

function noMerged(host: ExcelAiHost, sheet: ActiveSheetRef, range: ExcelWorksheetRange): boolean {
    const spans = host.worksheetSpans?.(sheet, range)
    return spans !== null && spans !== undefined && spans.length === 0
}

function noFormula(sheet: VirtualSheet, range: ExcelWorksheetRange): boolean {
    return sheet.readFormulaRange(range) === 'none'
}

function numberSequenceSeed(value: string, start: number): boolean {
    if (value.trim() === '') {
        return false
    }
    const parsed = Number(value)
    return Number.isFinite(parsed) && parsed === start
}

function asciiUpper(text: string): string {
    let out = ''
    for (let index = 0; index < text.length; index += 1) {
        const code = text.charCodeAt(index)
        out += code >= 97 && code <= 122 ? String.fromCharCode(code - 32) : text[index]
    }
    return out
}

function asciiLower(text: string): string {
    let out = ''
    for (let index = 0; index < text.length; index += 1) {
        const code = text.charCodeAt(index)
        out += code >= 65 && code <= 90 ? String.fromCharCode(code + 32) : text[index]
    }
    return out
}

function buildCellStep(range: ExcelWorksheetRange, before: string[][], after: string[][],
                       onlyChanged: boolean): ExcelEditCellStep {
    const changes: ExcelEditCellChange[] = []
    for (let r = 0; r < range.rowCount; r += 1) {
        for (let c = 0; c < range.colCount; c += 1) {
            const beforeValue = before[r]?.[c] ?? ''
            const afterValue = after[r]?.[c] ?? ''
            if (!onlyChanged || beforeValue !== afterValue) {
                changes.push({row: range.row + r, col: range.col + c, before: beforeValue, after: afterValue})
            }
        }
    }
    return {kind: 'cells', range, changes}
}

const CELL_KINDS = new Set<ExcelWorksheetCellKind>(['blank', 'string', 'number', 'boolean', 'date', 'error', 'other'])

function applyCellStep(shadow: VirtualSheet, step: ExcelEditPlanStep,
                       kinds?: ExcelWorksheetCellKind[][] | null): void {
    if (step.kind !== 'cells') {
        return
    }
    shadow.writeCells(step.changes
        .filter((change) => change.after !== change.before)
        .map((change) => {
            const kind = kinds?.[change.row - step.range.row]?.[change.col - step.range.col]
            return {row: change.row, col: change.col, value: change.after, ...(kind ? {kind} : {})}
        }))
}

interface BuiltEditPlan {
    steps: ExcelEditPlanStep[]
    firstRange: ExcelWorksheetRange
    snapshotCells: number
}

interface PlanBuildError {
    rejected: true
    code?: string
}

function buildPlan(host: ExcelAiHost, active: ActiveSheetRef, shadow: VirtualSheet, operations: ExcelEditOperation[],
                   dataStartRow: number, dataRowCount: number): BuiltEditPlan | PlanBuildError {
    let virtualDataRowCount = dataRowCount
    let snapshotCells = 0
    let impactCells = 0
    const steps: ExcelEditPlanStep[] = []
    let firstRange: ExcelWorksheetRange | null = null
    const reject = (code?: string): PlanBuildError => ({
        rejected: true,
        ...(code ? {code} : {})
    })
    const recordRange = (range: ExcelWorksheetRange): void => {
        if (!firstRange) {
            firstRange = range
        }
    }
    for (const op of operations) {
        if (op.action === 'INSERT_ROWS' || op.action === 'DELETE_ROWS') {
            const count = op.count ?? 1
            const appendRow = dataStartRow + virtualDataRowCount
            const row = op.action === 'INSERT_ROWS' && op.row === undefined ? appendRow : op.row
            if (row === undefined || count < 1 || count > MAX_EDIT_ROW_COUNT) {
                return reject()
            }
            if (row < dataStartRow || row > dataStartRow + virtualDataRowCount) {
                return reject()
            }
            if (op.action === 'DELETE_ROWS' && row + count > dataStartRow + virtualDataRowCount) {
                return reject()
            }
            if (op.action === 'INSERT_ROWS' ? row > shadow.rowCount : row + count > shadow.rowCount) {
                return reject()
            }
            const cells = count * shadow.colCount
            const snapshotIncrement = op.action === 'DELETE_ROWS' ? cells * 2 : cells
            impactCells += cells
            snapshotCells += snapshotIncrement
            if (impactCells > MAX_EDIT_PLAN_CELLS || snapshotCells > MAX_EDIT_PLAN_CELLS) {
                return reject(EXCEL_EDIT_LIMIT_EXCEEDED)
            }
            if (op.action === 'DELETE_ROWS') {
                if (!noFormula(shadow, {row, col: 0, rowCount: count, colCount: shadow.colCount})) {
                    return reject()
                }
            }
            if (row < shadow.rowCount) {
                const affectedRange: ExcelWorksheetRange = {
                    row, col: 0, rowCount: shadow.rowCount - row, colCount: shadow.colCount
                }
                if (!noMerged(host, active, affectedRange)) {
                    return reject()
                }
            }
            const beforeRows = readRowBlock(shadow, row, count, shadow.colCount)
            if (!beforeRows) {
                return reject()
            }
            const step: ExcelEditRowsStep = {
                kind: 'rows', action: op.action, row, count, beforeRows
            }
            if (op.action === 'INSERT_ROWS') {
                shadow.insertRows(row, count)
                virtualDataRowCount += count
            } else {
                shadow.deleteRows(row, count)
                virtualDataRowCount -= count
                const afterRows = readRowBlock(shadow, row, count, shadow.colCount)
                if (!afterRows) {
                    return reject()
                }
                step.afterRows = afterRows
            }
            recordRange({row, col: 0, rowCount: count, colCount: shadow.colCount})
            steps.push(step)
            continue
        }
        const range = op.action === 'COPY_RANGE' ? op.targetRange : op.range
        const sourceRange = op.action === 'COPY_RANGE' ? op.sourceRange : undefined
        if (!range || !rangeWithin(range, shadow.rowCount, shadow.colCount)) {
            return reject()
        }
        if (range.row < dataStartRow || (sourceRange && sourceRange.row < dataStartRow)) {
            return reject()
        }
        if (sourceRange && !rangeWithin(sourceRange, shadow.rowCount, shadow.colCount)) {
            return reject()
        }
        const areas = op.action === 'COPY_RANGE' && sourceRange ? rangeArea(sourceRange) + rangeArea(range) : rangeArea(range)
        impactCells += rangeArea(range)
        snapshotCells += op.action === 'FILL_DOWN' ? 0 : areas
        if (impactCells > MAX_EDIT_PLAN_CELLS || snapshotCells > MAX_EDIT_PLAN_CELLS) {
            return reject(EXCEL_EDIT_LIMIT_EXCEEDED)
        }
        if (!noFormula(shadow, range) || (sourceRange && !noFormula(shadow, sourceRange))
            || !noMerged(host, active, range) || (sourceRange && !noMerged(host, active, sourceRange))) {
            return reject()
        }
        let cellKinds: ExcelWorksheetCellKind[][] | null = null
        let copyKinds: ExcelWorksheetCellKind[][] | null = null
        if (op.action === 'PAD' || op.action === 'UPPER' || op.action === 'LOWER') {
            if (!host.worksheetCellKinds) {
                return reject()
            }
            cellKinds = shadow.readCellKinds(range)
            if (!cellKinds || cellKinds.some((row) => row.some((kind) =>
                kind !== 'blank' && kind !== 'string' && kind !== 'number'))) {
                return reject()
            }
        }
        if (op.action === 'COPY_RANGE') {
            if (!host.worksheetCellKinds || !sourceRange) {
                return reject()
            }
            copyKinds = shadow.readCellKinds(sourceRange)
            if (!copyKinds || copyKinds.some((row) => row.some((kind) => !CELL_KINDS.has(kind)))) {
                return reject()
            }
        }
        const before = shadow.readRange(range)
        if (!before) {
            return reject()
        }
        let after: string[][] | null = null
        let onlyChanged = false
        if (op.action === 'SET_VALUES') {
            if (!op.values || op.values.length !== range.rowCount
                || op.values.some((row) => row.length !== range.colCount)) {
                return reject()
            }
            if (op.values.some((row) => row.some((value) => value.startsWith('=')))) {
                return reject()
            }
            after = op.values.map((row) => [...row])
        } else if (op.action === 'CLEAR_VALUES') {
            after = before.map((row) => row.map(() => ''))
        } else if (op.action === 'PAD') {
            if (op.mode !== 'ADD' && op.mode !== 'REMOVE') {
                return reject()
            }
            const prefix = op.prefix ?? ''
            const suffix = op.suffix ?? ''
            if (prefix === '' && suffix === '') {
                return reject()
            }
            if (op.mode === 'ADD' && prefix.startsWith('=')) {
                return reject()
            }
            after = before.map((row, r) => row.map((value, c) => {
                if (value === '' || cellKinds?.[r]?.[c] === 'blank') {
                    return ''
                }
                if (op.mode === 'ADD') {
                    return prefix + value + suffix
                }
                let next = value
                if (prefix !== '' && next.startsWith(prefix)) {
                    next = next.slice(prefix.length)
                }
                if (suffix !== '' && next.endsWith(suffix)) {
                    next = next.slice(0, next.length - suffix.length)
                }
                return next
            }))
            if (after.some((row) => row.some((value) => value.startsWith('=')))) {
                return reject()
            }
        } else if (op.action === 'UPPER' || op.action === 'LOWER') {
            after = before.map((row, r) => row.map((value, c) => {
                const kind = cellKinds?.[r]?.[c]
                if (value === '' || kind === 'blank' || kind === 'number') {
                    return value
                }
                return op.action === 'UPPER' ? asciiUpper(value) : asciiLower(value)
            }))
        } else if (op.action === 'FILL_DOWN') {
            if (range.rowCount < 2 || (op.mode !== 'COPY_VALUE' && op.mode !== 'NUMBER_SEQUENCE')) {
                return reject()
            }
            if (op.mode === 'COPY_VALUE' && (op.start !== undefined || op.step !== undefined)) {
                return reject()
            }
            after = before.map((row) => [...row])
            for (let c = 0; c < range.colCount; c += 1) {
                const seed = before[0]?.[c] ?? ''
                if (op.mode === 'NUMBER_SEQUENCE') {
                    if (op.start === undefined || op.step === undefined || !numberSequenceSeed(seed, op.start)) {
                        return reject()
                    }
                }
                for (let r = 1; r < range.rowCount; r += 1) {
                    if ((before[r]?.[c] ?? '') !== '') {
                        continue
                    }
                    if (op.mode === 'COPY_VALUE') {
                        if (seed !== '') {
                            after[r][c] = seed
                        }
                    } else {
                        after[r][c] = String((op.start as number) + r * (op.step as number))
                    }
                }
            }
            onlyChanged = true
        } else if (op.action === 'COPY_RANGE') {
            if (!sourceRange || sourceRange.rowCount !== range.rowCount || sourceRange.colCount !== range.colCount) {
                return reject()
            }
            const source = shadow.readRange(sourceRange)
            if (!source) {
                return reject()
            }
            after = source
        }
        if (!after) {
            return reject()
        }
        const step = buildCellStep(range, before, after, onlyChanged)
        if (op.action === 'FILL_DOWN') {
            snapshotCells += step.changes.filter((change) => change.before !== change.after).length
            if (snapshotCells > MAX_EDIT_PLAN_CELLS) {
                return reject(EXCEL_EDIT_LIMIT_EXCEEDED)
            }
        }
        applyCellStep(shadow, step, copyKinds)
        recordRange(range)
        steps.push(step)
    }
    if (!firstRange || steps.length === 0) {
        return reject()
    }
    return {steps, firstRange, snapshotCells}
}

function readLiveRowBlock(host: ExcelAiHost, active: ActiveSheetRef, row: number, count: number,
                          colCount: number): string[][] | null {
    const dimensions = host.worksheetDimensions?.(active)
    if (!dimensions) {
        return null
    }
    const available = Math.min(count, Math.max(0, dimensions.rowCount - row))
    const block: string[][] = []
    if (available > 0) {
        const values = host.readWorksheetRange?.(active, {row, col: 0, rowCount: available, colCount}, 'VALUE')
        if (!values) {
            return null
        }
        block.push(...values)
    }
    while (block.length < count) {
        block.push(Array.from({length: colCount}, () => ''))
    }
    return block
}

function readRowBlock(shadow: VirtualSheet, row: number, count: number, colCount: number): string[][] | null {
    const available = Math.min(count, Math.max(0, shadow.rowCount - row))
    const block: string[][] = []
    if (available > 0) {
        const values = shadow.readRange({row, col: 0, rowCount: available, colCount})
        if (!values) {
            return null
        }
        block.push(...values)
    }
    while (block.length < count) {
        block.push(Array.from({length: colCount}, () => ''))
    }
    return block
}

function outputText(value: Record<string, unknown>): string {
    return resultText(value)
}

function hostIdentity(host: ExcelAiHost, workbookId: string) {
    return {
        workbookId,
        workbookInstanceId: host.workbookInstanceId(),
        loadGeneration: host.loadGeneration(),
        contentVersion: host.contentVersion(),
        activeSheet: host.activeSheet()
    }
}

function sameHostIdentity(a: ReturnType<typeof hostIdentity>, b: ReturnType<typeof hostIdentity>): boolean {
    return a.workbookId === b.workbookId && a.workbookInstanceId === b.workbookInstanceId
        && a.loadGeneration === b.loadGeneration && a.contentVersion === b.contentVersion
        && (a.activeSheet?.sheetName ?? null) === (b.activeSheet?.sheetName ?? null)
        && (a.activeSheet?.sheetIndex ?? -1) === (b.activeSheet?.sheetIndex ?? -1)
}

function actualCellChanges(step: ExcelEditCellStep, actual: Map<string, string>): ExcelEditCellChange[] {
    return step.changes
        .map((change) => {
            const key = `${change.row}:${change.col}`
            return {...change, after: actual.has(key) ? actual.get(key) as string : change.before}
        })
        .filter((change) => change.after !== change.before)
}

function mergeLiveCellValues(host: ExcelAiHost, active: ActiveSheetRef, step: ExcelEditCellStep,
                             confirmed: Map<string, string>, known?: string[][] | null): Map<string, string> {
    const live = known ?? host.readWorksheetRange?.(active, step.range, 'VALUE')
    if (!live) {
        return confirmed
    }
    for (const change of step.changes) {
        confirmed.set(`${change.row}:${change.col}`,
            live[change.row - step.range.row]?.[change.col - step.range.col] ?? '')
    }
    return confirmed
}

function confirmedRowStep(step: ExcelEditRowsStep, liveAfter: string[][] | null): ExcelEditRowsStep {
    if (liveAfter) {
        return {...step, afterRows: liveAfter}
    }
    return {
        kind: 'rows',
        action: step.action,
        row: step.row,
        count: step.count,
        beforeRows: step.beforeRows
    }
}

function planIdentity(host: ExcelAiHost, workbookId: string, active: ActiveSheetRef,
                      beforeVersion: number, afterVersion: number) {
    return {
        workbookId,
        workbookInstanceId: host.workbookInstanceId(),
        loadGeneration: host.loadGeneration(),
        sheetName: active.sheetName,
        sheetIndex: active.sheetIndex,
        beforeContentVersion: beforeVersion,
        afterContentVersion: afterVersion
    }
}

export async function runExcelEdit(
    host: ExcelAiHost,
    store: ExcelAiLocalStore,
    args: Record<string, unknown>,
    lifetime?: UiEventLifetime,
    isActive: () => boolean = () => true
): Promise<string> {
    const alive = (): boolean => !(lifetime && lifetime.abandoned) && isActive()
    if (!alive()) {
        return rejectedResult()
    }
    const parsed = parseEditArgs(args)
    if (parsed === 'limit') {
        return resultText({status: 'rejected', code: EXCEL_EDIT_LIMIT_EXCEEDED})
    }
    if (!parsed || parsed.workbookId !== host.currentWorkbookId()) {
        return rejectedResult()
    }
    const structure = host.structure()
    const active = host.activeSheet()
    if (!structure || !active) {
        return rejectedResult()
    }
    const activeEntry = structure.sheets.find((sheet) =>
        sheet.sheetName === active.sheetName && sheet.sheetIndex === active.sheetIndex) ?? null
    if (!activeEntry || !activeEntry.registered) {
        return rejectedResult()
    }
    if (parsed.sheetName !== undefined && (parsed.sheetName !== active.sheetName
        || parsed.sheetIndex !== active.sheetIndex)) {
        return rejectedResult()
    }
    if (!host.headerMetadata || !host.worksheetDimensions || !host.worksheetSpans
        || !host.readWorksheetRange || !host.writeWorksheetCells) {
        return rejectedResult()
    }
    const headerRows = validHeaderRows(host.headerMetadata(active))
    const dimensions = host.worksheetDimensions(active)
    if (!headerRows || !dimensions || !Number.isInteger(dimensions.rowCount) || dimensions.rowCount < 0
        || !Number.isInteger(dimensions.colCount) || dimensions.colCount < 0) {
        return rejectedResult()
    }
    const identity = hostIdentity(host, parsed.workbookId)
    const shadow = new VirtualSheet(host, active, dimensions)
    const built = buildPlan(host, active, shadow, parsed.operations, headerRows.length, activeEntry.dataRowCount)
    if ('rejected' in built) {
        return built.code ? resultText({status: 'rejected', code: built.code}) : rejectedResult()
    }
    if (!alive()) {
        return rejectedResult()
    }
    if (host.writeGuard && host.writeGuard()) {
        return rejectedResult()
    }
    if (!sameHostIdentity(identity, hostIdentity(host, parsed.workbookId))) {
        return resultText({status: 'stale'})
    }
    const reserveCells = Math.max(1, built.snapshotCells)
    const reserve = store.reserveHistoryCapacity(reserveCells)
    if (!reserve.ok) {
        return resultText({status: 'rejected', code: reserve.code})
    }
    const appliedSteps: ExcelEditPlanStep[] = []
    const beforeVersion = identity.contentVersion
    const appendPartial = (): string => partialResult(host, store, parsed.workbookId, active, beforeVersion,
        appliedSteps, built)
    let failed = false
    let expectedRowCount = dimensions.rowCount
    for (const step of built.steps) {
        if (!alive()) {
            return appliedSteps.length > 0 ? appendPartial() : resultText({status: 'stale'})
        }
        if (host.writeGuard && host.writeGuard()) {
            return appliedSteps.length > 0 ? appendPartial() : rejectedResult()
        }
        if (step.kind === 'cells') {
            const updates: ExcelWorksheetCellUpdate[] = step.changes
                .filter((change) => change.after !== change.before)
                .map((change) => ({row: change.row, col: change.col, value: change.after}))
            if (updates.length === 0) {
                continue
            }
            const outcome = host.writeWorksheetCells?.(active, updates)
            if (!outcome) {
                failed = true
                break
            }
            const appliedMap = new Map<string, string>()
            for (const applied of outcome.applied) {
                appliedMap.set(`${applied.row}:${applied.col}`, String(applied.value))
            }
            if (outcome.error !== undefined || outcome.applied.length < updates.length) {
                const actual = actualCellChanges(step, mergeLiveCellValues(host, active, step, appliedMap))
                if (actual.length > 0) {
                    appliedSteps.push({kind: 'cells', range: step.range, changes: actual})
                }
                failed = true
                break
            }
            const table = host.readWorksheetRange?.(active, step.range, 'VALUE')
            const verified = table && step.changes.every((change) =>
                (table[change.row - step.range.row]?.[change.col - step.range.col] ?? '') === change.after)
            if (!verified) {
                const changed = actualCellChanges(step,
                    mergeLiveCellValues(host, active, step, appliedMap, table))
                if (changed.length > 0) {
                    appliedSteps.push({kind: 'cells', range: step.range, changes: changed})
                }
                failed = true
                break
            }
            appliedSteps.push(step)
        } else {
            if (!host.applyWorksheetRows) {
                failed = true
                break
            }
            const outcome = host.applyWorksheetRows(active, step.action, step.row, step.count)
            const expectedAfter = step.action === 'INSERT_ROWS'
                ? expectedRowCount + step.count : expectedRowCount - step.count
            if (!outcome || !outcome.applied) {
                const liveDimensions = host.worksheetDimensions?.(active)
                if (liveDimensions && liveDimensions.rowCount === expectedAfter) {
                    appliedSteps.push(confirmedRowStep(step,
                        readLiveRowBlock(host, active, step.row, step.count, shadow.colCount)))
                    expectedRowCount = expectedAfter
                }
                failed = true
                break
            }
            expectedRowCount = expectedAfter
            let verified = outcome.error === undefined
            if (verified) {
                const live = readLiveRowBlock(host, active, step.row, step.count, shadow.colCount)
                if (step.action === 'INSERT_ROWS') {
                    verified = !!live && live.every((line) => line.every((cell) => cell === ''))
                } else if (step.afterRows) {
                    verified = !!live && live.every((line, r) => line.every((cell, c) =>
                        cell === (step.afterRows?.[r]?.[c] ?? '')))
                }
            }
            if (!verified) {
                appliedSteps.push(confirmedRowStep(step,
                    readLiveRowBlock(host, active, step.row, step.count, shadow.colCount)))
                failed = true
                break
            }
            appliedSteps.push(step)
        }
    }
    if (failed) {
        return appliedSteps.length > 0 ? appendPartial() : rejectedResult()
    }
    if (!alive()) {
        return appliedSteps.length > 0 ? appendPartial() : resultText({status: 'stale'})
    }
    const saved = store.addPlan({
        ...planIdentity(host, parsed.workbookId, active, beforeVersion, host.contentVersion()),
        planKind: 'edit',
        range: {row: 0, col: 0, rowCount: 1, colCount: 1},
        worksheetRange: built.firstRange,
        before: [],
        after: [],
        editSteps: appliedSteps,
        snapshotCells: reserveCells,
        status: 'applied'
    })
    return outputText({status: 'succeeded', planId: saved.planId, contentVersion: host.contentVersion()})
}

export interface ExcelEditHistoryOutcome {
    status: 'undone' | 'redone' | 'rejected' | 'partially_applied' | 'stale'
    appliedSteps: number
}

type EditHistoryAction =
    | {kind: 'cells'; range: ExcelWorksheetRange; updates: ExcelWorksheetCellUpdate[]; expected: Map<string, string>}
    | {kind: 'rows'; action: 'INSERT_ROWS' | 'DELETE_ROWS'; row: number; count: number}

interface PlannedPlanExecution {
    plan: LocalEditPlan
    actions: EditHistoryAction[]
}

function rowsEqual(actual: string[][], expected: string[][] | undefined): boolean {
    if (!expected) {
        return false
    }
    for (let r = 0; r < expected.length; r += 1) {
        for (let c = 0; c < expected[r].length; c += 1) {
            if ((actual[r]?.[c] ?? '') !== (expected[r]?.[c] ?? '')) {
                return false
            }
        }
    }
    return true
}

function blankRows(rows: string[][]): boolean {
    return rows.every((row) => row.every((cell) => cell === ''))
}

export async function executeExcelEditHistoryPlans(
    host: ExcelAiHost,
    store: ExcelAiLocalStore,
    action: 'UNDO' | 'REDO',
    plans: LocalEditPlan[],
    alive: () => boolean
): Promise<ExcelEditHistoryOutcome> {
    const active = host.activeSheet()
    const dimensions = active ? host.worksheetDimensions?.(active) : null
    if (!active || !dimensions || !Number.isInteger(dimensions.rowCount) || dimensions.rowCount < 0
        || !Number.isInteger(dimensions.colCount) || dimensions.colCount < 0
        || !host.readWorksheetRange || !host.writeWorksheetCells || !host.applyWorksheetRows) {
        return {status: 'rejected', appliedSteps: 0}
    }
    const forward = action === 'REDO'
    const shadow = new VirtualSheet(host, active, dimensions)
    const executions: PlannedPlanExecution[] = []
    for (const plan of plans) {
        if (plan.planKind !== 'edit' || !Array.isArray(plan.editSteps)) {
            return {status: 'rejected', appliedSteps: 0}
        }
        const steps = forward ? plan.editSteps : [...plan.editSteps].reverse()
        const actions: EditHistoryAction[] = []
        for (const step of steps) {
            if (step.kind === 'cells') {
                const current = shadow.readRange(step.range)
                if (!current) {
                    return {status: 'rejected', appliedSteps: 0}
                }
                const updates: ExcelWorksheetCellUpdate[] = []
                const expected = new Map<string, string>()
                for (const change of step.changes) {
                    const actual = current[change.row - step.range.row]?.[change.col - step.range.col] ?? ''
                    const mustMatch = forward ? change.before : change.after
                    if (actual !== mustMatch) {
                        return {status: 'rejected', appliedSteps: 0}
                    }
                    const target = forward ? change.after : change.before
                    if (target !== actual) {
                        updates.push({row: change.row, col: change.col, value: target})
                        expected.set(`${change.row}:${change.col}`, target)
                        shadow.writeCells([{row: change.row, col: change.col, value: target}])
                    }
                }
                if (updates.length > 0) {
                    actions.push({kind: 'cells', range: step.range, updates, expected})
                }
            } else {
                if (step.action === 'DELETE_ROWS' && !step.afterRows) {
                    return {status: 'rejected', appliedSteps: 0}
                }
                const row = step.row
                const count = step.count
                const currentBlock = readRowBlock(shadow, row, count, shadow.colCount)
                if (!currentBlock) {
                    return {status: 'rejected', appliedSteps: 0}
                }
                if (action === 'UNDO') {
                    if (step.action === 'INSERT_ROWS') {
                        if (!blankRows(currentBlock)) {
                            return {status: 'rejected', appliedSteps: 0}
                        }
                        shadow.deleteRows(row, count)
                        actions.push({kind: 'rows', action: 'DELETE_ROWS', row, count})
                    } else {
                        if (!rowsEqual(currentBlock, step.afterRows)) {
                            return {status: 'rejected', appliedSteps: 0}
                        }
                        shadow.insertRows(row, count)
                        const before = step.beforeRows
                        shadow.writeCells(before.flatMap((line, r) => line.map((value, c) => ({
                            row: row + r, col: c, value
                        }))))
                        actions.push({kind: 'rows', action: 'INSERT_ROWS', row, count})
                        const updates: ExcelWorksheetCellUpdate[] = []
                        const expected = new Map<string, string>()
                        for (let r = 0; r < count; r += 1) {
                            for (let c = 0; c < shadow.colCount; c += 1) {
                                const value = before[r]?.[c] ?? ''
                                updates.push({row: row + r, col: c, value})
                                expected.set(`${row + r}:${c}`, value)
                            }
                        }
                        if (updates.length > 0) {
                            actions.push({
                                kind: 'cells',
                                range: {row, col: 0, rowCount: count, colCount: shadow.colCount},
                                updates,
                                expected
                            })
                        }
                    }
                } else if (step.action === 'INSERT_ROWS') {
                    if (!rowsEqual(currentBlock, step.beforeRows)) {
                        return {status: 'rejected', appliedSteps: 0}
                    }
                    shadow.insertRows(row, count)
                    actions.push({kind: 'rows', action: 'INSERT_ROWS', row, count})
                } else {
                    if (!rowsEqual(currentBlock, step.beforeRows)) {
                        return {status: 'rejected', appliedSteps: 0}
                    }
                    shadow.deleteRows(row, count)
                    actions.push({kind: 'rows', action: 'DELETE_ROWS', row, count})
                }
            }
        }
        executions.push({plan, actions})
    }
    if (!alive()) {
        return {status: 'stale', appliedSteps: 0}
    }
    if (host.writeGuard && host.writeGuard()) {
        return {status: 'rejected', appliedSteps: 0}
    }
    let appliedSteps = 0
    let anyWrite = false
    for (const execution of executions) {
        let failed = false
        for (const item of execution.actions) {
            if (!alive()) {
                return {status: appliedSteps > 0 || anyWrite ? 'partially_applied' : 'stale',
                    appliedSteps}
            }
            if (item.kind === 'rows') {
                const outcome = host.applyWorksheetRows?.(active, item.action, item.row, item.count)
                if (!outcome || !outcome.applied || outcome.error !== undefined) {
                    failed = true
                    break
                }
                anyWrite = true
            } else {
                const outcome = host.writeWorksheetCells?.(active, item.updates)
                if (!outcome || outcome.error !== undefined || outcome.applied.length < item.updates.length) {
                    failed = true
                    break
                }
                anyWrite = true
                const table = host.readWorksheetRange?.(active, item.range, 'VALUE')
                if (!table || item.updates.some((update) =>
                    (table[update.row - item.range.row]?.[update.col - item.range.col] ?? '')
                    !== item.expected.get(`${update.row}:${update.col}`))) {
                    failed = true
                    break
                }
            }
        }
        if (failed) {
            return {status: appliedSteps > 0 || anyWrite ? 'partially_applied' : 'rejected',
                appliedSteps}
        }
        appliedSteps += 1
        const version = host.contentVersion()
        if (action === 'UNDO') {
            store.markUndone(execution.plan.planId)
            execution.plan.beforeContentVersion = version
            const next = store.peekUndo()
            if (next) {
                next.afterContentVersion = version
            }
        } else {
            store.markRedone(execution.plan.planId)
            execution.plan.afterContentVersion = version
            const next = store.peekRedo()
            if (next) {
                next.beforeContentVersion = version
            }
        }
    }
    return {status: action === 'UNDO' ? 'undone' : 'redone', appliedSteps}
}

function partialResult(host: ExcelAiHost, store: ExcelAiLocalStore, workbookId: string, active: ActiveSheetRef,
                       beforeVersion: number, appliedSteps: ExcelEditPlanStep[],
                       built: BuiltEditPlan): string {
    const saved = store.addPlan({
        ...planIdentity(host, workbookId, active, beforeVersion, host.contentVersion()),
        planKind: 'edit',
        range: {row: 0, col: 0, rowCount: 1, colCount: 1},
        worksheetRange: built.firstRange,
        before: [],
        after: [],
        editSteps: appliedSteps,
        snapshotCells: Math.max(1, built.snapshotCells),
        status: 'partially_applied'
    })
    return outputText({
        status: 'partially_applied', planId: saved.planId, contentVersion: host.contentVersion()
    })
}
