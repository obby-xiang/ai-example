/**
 * AI excel_state：可信结构、表头列映射、合并区域与少量只读样本。
 *
 * <p>仅读取当前已挂载实例；真实工作表坐标（含表头）独立于既有 ExcelRange。
 * 所有输出均有固定上限，截断只作用于解析后的字符串字段并显式标记，不截断序列化 JSON。
 */
import type { UiEventLifetime } from '@/stores/workspace'
import type {
    ActiveSheetRef,
    ExcelSpanRect,
    ExcelStateColumn,
    ExcelStateMergedRegion,
    ExcelStateSample,
    ExcelStateSheet,
    ExcelWorksheetRange,
    TrustedHeaderMetadata,
    WorkbookStructure
} from '@/types/excel-ai'
import { findSheetStructure, registeredDataSheets } from '@/utils/excel-data-sheets'
import { takeGraphemePrefix } from '@/utils/graphemes'

export const EXCEL_STATE_LIMIT_EXCEEDED = 'EXCEL_STATE_LIMIT_EXCEEDED'
export const MAX_SHEETS = 100
export const MAX_COLUMNS = 200
export const MAX_HEADER_ROWS = 10
export const MAX_MERGED_REGIONS = 200
export const DEFAULT_SAMPLE_ROWS = 10
export const MAX_SAMPLE_ROWS = 20
export const MAX_SAMPLE_COLS = 50
export const MAX_SAMPLE_CELLS = 600
export const MAX_CELL_TEXT = 1000
export const MAX_RESULT_CHARS = 16000

const STATE_KEYS = new Set(['workbookId', 'sheetName', 'sheetIndex', 'range', 'target', 'maxRows'])
const WORKSHEET_RANGE_KEYS = new Set(['row', 'col', 'rowCount', 'colCount'])
const SAMPLE_TARGETS = new Set(['VALUE', 'TEXT', 'FORMULA'])

export interface ExcelStateHost {
    currentWorkbookId(): string | null
    activeSheet(): ActiveSheetRef | null
    structure(): WorkbookStructure | null
    headerMetadata?(sheet: ActiveSheetRef): TrustedHeaderMetadata | null
    worksheetSpans?(sheet: ActiveSheetRef, range: ExcelWorksheetRange): ExcelSpanRect[] | null
    worksheetDimensions?(sheet: ActiveSheetRef): {rowCount: number; colCount: number} | null
    readWorksheetRange?(sheet: ActiveSheetRef, range: ExcelWorksheetRange,
                        target: 'VALUE' | 'TEXT' | 'FORMULA'): string[][] | null
}

export interface HeaderMetadataSheetLike {
    getValue(row: number, col: number): unknown
    getColumnCount(): number
}

interface DirectWorksheetLike {
    name(): string
    visible?: () => boolean | number
    getRowCount(): number
    getColumnCount(): number
    getArray(row: number, col: number, rowCount: number, colCount: number, getFormula?: boolean): unknown[]
    getText?: (row: number, col: number) => string
    getValue?: (row: number, col: number) => unknown
    getSpans?: (range: {row: number; col: number; rowCount: number; colCount: number}, area: number) => ExcelSpanRect[]
}

function cellText(value: unknown): string {
    return value === null || value === undefined ? '' : String(value)
}

function rangeFitsWorksheet(range: ExcelWorksheetRange,
                            dimensions: {rowCount: number; colCount: number}): boolean {
    return Number.isInteger(dimensions.rowCount) && dimensions.rowCount >= 0
        && Number.isInteger(dimensions.colCount) && dimensions.colCount >= 0
        && range.row >= 0 && range.col >= 0 && range.rowCount >= 1 && range.colCount >= 1
        && range.row + range.rowCount <= dimensions.rowCount
        && range.col + range.colCount <= dimensions.colCount
}

/**
 * 独立真实坐标读取（不经过既有 readRegisteredRange 的 +1 转换）。
 * 调用方负责校验注册身份与边界，这里只按绝对 0 基坐标读取。
 */
export function readWorksheetRangeDirect(
    sheet: DirectWorksheetLike,
    range: ExcelWorksheetRange,
    target: 'VALUE' | 'TEXT' | 'FORMULA'
): string[][] | null {
    if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
        || range.row + range.rowCount > sheet.getRowCount()
        || range.col + range.colCount > sheet.getColumnCount()) {
        return null
    }
    if (target === 'TEXT') {
        const rows: string[][] = []
        for (let r = 0; r < range.rowCount; r += 1) {
            const line: string[] = []
            for (let c = 0; c < range.colCount; c += 1) {
                const raw = typeof sheet.getText === 'function'
                    ? sheet.getText(range.row + r, range.col + c)
                    : sheet.getValue?.(range.row + r, range.col + c)
                line.push(cellText(raw))
            }
            rows.push(line)
        }
        return rows
    }
    const matrix = sheet.getArray(range.row, range.col, range.rowCount, range.colCount,
        target === 'FORMULA') as unknown[][]
    if (!Array.isArray(matrix) || matrix.length < range.rowCount) {
        return null
    }
    return matrix.slice(0, range.rowCount).map((line) => (Array.isArray(line) ? line : [])
        .slice(0, range.colCount).map(cellText))
}

/** 有界 getSpans(range, viewportArea)；viewport 为 SheetArea.viewport 枚举值 0/1 由宿主传入。 */
export function worksheetSpansDirect(
    sheet: DirectWorksheetLike,
    range: ExcelWorksheetRange,
    viewportArea: number
): ExcelSpanRect[] | null {
    if (typeof sheet.getSpans !== 'function') {
        return null
    }
    const spans = sheet.getSpans({row: range.row, col: range.col, rowCount: range.rowCount, colCount: range.colCount},
        viewportArea)
    if (!Array.isArray(spans)) {
        return null
    }
    return spans.map((span) => ({
        row: span.row, col: span.col, rowCount: span.rowCount, colCount: span.colCount
    }))
}

function normalizeTemplateHeaderLabel(value: unknown): string {
    return cellText(value).trim().replace(/^\*\s*/, '')
}

function metaConflict(): TrustedHeaderMetadata {
    return {headerRows: null, conflict: true}
}

/**
 * 真实 `_meta` 单行模板元数据校验：仅当标准两行结构、定义编码、列数、字段编码与当前注册
 * sheet 首行表头全部可信匹配时返回 `[0]`；冲突返回 conflict，缺少可验证来源返回 null。
 */
export function trustedTemplateHeaderMetadata(
    metaSheet: HeaderMetadataSheetLike | null,
    dataSheet: HeaderMetadataSheetLike,
    defCode: string | null | undefined
): TrustedHeaderMetadata | null {
    const trimmedDefCode = typeof defCode === 'string' ? defCode.trim() : ''
    if (!metaSheet || trimmedDefCode === '') {
        return null
    }
    if (cellText(metaSheet.getValue(0, 0)).trim() !== 'def_code'
        || cellText(metaSheet.getValue(1, 0)).trim() !== trimmedDefCode) {
        return metaConflict()
    }
    const dataColCount = dataSheet.getColumnCount()
    const metaColCount = metaSheet.getColumnCount()
    if (!Number.isInteger(dataColCount) || dataColCount < 1
        || !Number.isInteger(metaColCount) || metaColCount < 2) {
        return metaConflict()
    }
    let lastMetaCol = 0
    for (let col = 0; col < metaColCount; col += 1) {
        if (cellText(metaSheet.getValue(0, col)).trim() !== ''
            || cellText(metaSheet.getValue(1, col)).trim() !== '') {
            lastMetaCol = col
        }
    }
    if (lastMetaCol !== dataColCount) {
        return metaConflict()
    }
    for (let col = 1; col <= dataColCount; col += 1) {
        const code = cellText(metaSheet.getValue(1, col)).trim()
        const label = normalizeTemplateHeaderLabel(metaSheet.getValue(0, col))
        if (code === '' || label === ''
            || label !== normalizeTemplateHeaderLabel(dataSheet.getValue(0, col - 1))) {
            return metaConflict()
        }
    }
    return {headerRows: [0], conflict: false}
}

export function columnLetter(index: number): string {
    let value = index
    let out = ''
    while (value >= 0) {
        out = String.fromCharCode(65 + (value % 26)) + out
        value = Math.floor(value / 26) - 1
    }
    return out
}

function parseRange(value: unknown): ExcelWorksheetRange | null {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) {
        return null
    }
    const record = value as Record<string, unknown>
    if (!Object.keys(record).every((key) => WORKSHEET_RANGE_KEYS.has(key))) {
        return null
    }
    for (const key of WORKSHEET_RANGE_KEYS) {
        const field = record[key]
        if (typeof field !== 'number' || !Number.isInteger(field) || field < 0) {
            return null
        }
    }
    if ((record.rowCount as number) < 1 || (record.colCount as number) < 1) {
        return null
    }
    return {
        row: record.row as number, col: record.col as number,
        rowCount: record.rowCount as number, colCount: record.colCount as number
    }
}

function truncateGrapheme(text: string): {text: string; truncated: boolean} {
    const prefix = takeGraphemePrefix(text, MAX_CELL_TEXT)
    return {text: prefix.text, truncated: prefix.omitted}
}

function rejected(code?: string): string {
    return JSON.stringify(code ? {status: 'rejected', code} : {status: 'rejected'})
}

function validHeaderRows(meta: TrustedHeaderMetadata | null | undefined): number[] | null {
    if (!meta || meta.conflict === true || !Array.isArray(meta.headerRows)) {
        return null
    }
    const rows = meta.headerRows
    if (rows.length < 1 || rows.length > MAX_HEADER_ROWS) {
        return null
    }
    for (let index = 0; index < rows.length; index += 1) {
        const row = rows[index]
        if (!Number.isInteger(row) || row < 0 || row !== index) {
            return null
        }
    }
    return [...rows]
}

function rectKey(span: ExcelSpanRect): string {
    return `${span.row}:${span.col}:${span.rowCount}:${span.colCount}`
}

function spansUsable(spans: ExcelSpanRect[], headerDepth: number, colCount: number): boolean {
    for (let i = 0; i < spans.length; i += 1) {
        const a = spans[i]
        if (a.row < 0 || a.col < 0 || a.rowCount < 1 || a.colCount < 1
            || a.row + a.rowCount > headerDepth || a.col + a.colCount > colCount) {
            return false
        }
        for (let j = i + 1; j < spans.length; j += 1) {
            const b = spans[j]
            const overlap = a.row < b.row + b.rowCount && b.row < a.row + a.rowCount
                && a.col < b.col + b.colCount && b.col < a.col + a.colCount
            if (overlap) {
                return false
            }
        }
    }
    return true
}

function spanCovering(spans: ExcelSpanRect[], row: number, col: number): ExcelSpanRect | null {
    return spans.find((span) => row >= span.row && row < span.row + span.rowCount
        && col >= span.col && col < span.col + span.colCount) ?? null
}

function buildColumns(
    headerDepth: number,
    colCount: number,
    cells: string[][],
    spans: ExcelSpanRect[]
): {columns: ExcelStateColumn[]; unresolvedLeaf: boolean; truncated: boolean} {
    let truncated = false
    const columns: ExcelStateColumn[] = []
    let unresolvedLeaf = false
    for (let col = 0; col < colCount; col += 1) {
        const path: string[] = []
        for (let row = 0; row < headerDepth; row += 1) {
            const span = spanCovering(spans, row, col)
            if (span) {
                if (span.row === row) {
                    const anchor = cells[span.row]?.[span.col] ?? ''
                    const value = truncateGrapheme(anchor)
                    truncated = truncated || value.truncated
                    if (value.text.trim() !== '') {
                        path.push(value.text)
                    }
                }
                continue
            }
            const raw = cells[row]?.[col] ?? ''
            const value = truncateGrapheme(raw)
            truncated = truncated || value.truncated
            if (value.text.trim() !== '') {
                path.push(value.text)
            }
        }
        const name = path.length > 0 ? path[path.length - 1] : ''
        if (name === '') {
            unresolvedLeaf = true
        }
        columns.push({col, letter: columnLetter(col), name, headerPath: path})
    }
    return {columns, unresolvedLeaf, truncated}
}

export async function runExcelState(
    host: ExcelStateHost,
    args: Record<string, unknown>,
    lifetime?: UiEventLifetime,
    isActive: () => boolean = () => true
): Promise<string> {
    const alive = (): boolean => !(lifetime && lifetime.abandoned) && isActive()
    if (!alive() || !Object.keys(args).every((key) => STATE_KEYS.has(key))) {
        return rejected()
    }
    const workbookId = typeof args.workbookId === 'string' ? args.workbookId : ''
    if (workbookId === '' || host.currentWorkbookId() !== workbookId) {
        return rejected()
    }
    const hasName = args.sheetName !== undefined && args.sheetName !== null
    const hasIndex = args.sheetIndex !== undefined && args.sheetIndex !== null
    if (hasName !== hasIndex) {
        return rejected()
    }
    if (hasName && (typeof args.sheetName !== 'string' || (args.sheetName as string).trim() === '')) {
        return rejected()
    }
    if (hasIndex && (typeof args.sheetIndex !== 'number' || !Number.isInteger(args.sheetIndex)
        || (args.sheetIndex as number) < 0)) {
        return rejected()
    }
    const target = args.target === undefined || args.target === null ? 'VALUE' : args.target
    if (typeof target !== 'string' || !SAMPLE_TARGETS.has(target)) {
        return rejected()
    }
    const maxRows = args.maxRows === undefined || args.maxRows === null ? DEFAULT_SAMPLE_ROWS : args.maxRows
    if (typeof maxRows !== 'number' || !Number.isInteger(maxRows) || maxRows < 0) {
        return rejected()
    }
    if (maxRows > MAX_SAMPLE_ROWS) {
        return rejected(EXCEL_STATE_LIMIT_EXCEEDED)
    }
    let requestedRange: ExcelWorksheetRange | null = null
    if (args.range !== undefined && args.range !== null) {
        requestedRange = parseRange(args.range)
        if (!requestedRange) {
            return rejected()
        }
    }
    const structure = host.structure()
    const active = host.activeSheet()
    if (!structure || !active) {
        return rejected()
    }
    if (hasName || hasIndex) {
        const hit = findSheetStructure(structure, {
            sheetName: hasName ? args.sheetName as string : undefined,
            sheetIndex: hasIndex ? args.sheetIndex as number : undefined
        })
        if (!hit || !hit.registered || hit.sheetName !== active.sheetName || hit.sheetIndex !== active.sheetIndex) {
            return rejected()
        }
    }
    const activeEntry = structure.sheets.find((sheet) =>
        sheet.sheetName === active.sheetName && sheet.sheetIndex === active.sheetIndex) ?? null
    if (!activeEntry || !activeEntry.registered) {
        return rejected()
    }
    if (requestedRange) {
        const dimensions = host.worksheetDimensions?.(active) ?? null
        if (!dimensions || !rangeFitsWorksheet(requestedRange, dimensions)) {
            return rejected()
        }
    }
    const registered = registeredDataSheets(structure)
    if (registered.length > MAX_SHEETS) {
        return rejected(EXCEL_STATE_LIMIT_EXCEEDED)
    }
    if (activeEntry.colCount > MAX_COLUMNS) {
        return rejected(EXCEL_STATE_LIMIT_EXCEEDED)
    }
    const sheets: ExcelStateSheet[] = registered.map((sheet) => ({
        sheetName: sheet.sheetName,
        sheetIndex: sheet.sheetIndex,
        dataRowCount: sheet.dataRowCount,
        colCount: sheet.colCount,
        registered: true
    }))
    const headerRowsMeta = validHeaderRows(host.headerMetadata?.(active) ?? null)
    let headerStatus: 'RESOLVED' | 'UNRESOLVED' = 'RESOLVED'
    let columns: ExcelStateColumn[] = []
    let mergedRegions: ExcelStateMergedRegion[] = []
    let headerRows: number[] = []
    let dataStartRow: number | null = null
    let headerTruncated = false
    if (headerRowsMeta) {
        headerRows = headerRowsMeta
        dataStartRow = headerRowsMeta.length
        const colCount = activeEntry.colCount
        let spans: ExcelSpanRect[] = []
        let spansOk = true
        if (colCount > 0) {
            const rawSpans = host.worksheetSpans?.(active, {row: 0, col: 0, rowCount: headerRowsMeta.length, colCount})
            if (rawSpans === null || rawSpans === undefined) {
                spansOk = false
            } else {
                const unique = new Map<string, ExcelSpanRect>()
                for (const span of rawSpans) {
                    if (!span || !Number.isInteger(span.row) || !Number.isInteger(span.col)
                        || !Number.isInteger(span.rowCount) || !Number.isInteger(span.colCount)) {
                        spansOk = false
                        break
                    }
                    unique.set(rectKey(span), {...span})
                }
                spans = [...unique.values()].sort((a, b) => a.row - b.row || a.col - b.col)
                if (!spansUsable(spans, headerRowsMeta.length, colCount)) {
                    spansOk = false
                }
            }
        }
        const headerCells = colCount > 0
            ? host.readWorksheetRange?.(active, {row: 0, col: 0, rowCount: headerRowsMeta.length, colCount}, 'VALUE')
            : []
        if (!spansOk || !headerCells) {
            headerStatus = 'UNRESOLVED'
            headerRows = []
            dataStartRow = null
        } else {
            let merged = spans.map((span) => {
                const raw = headerCells[span.row]?.[span.col] ?? ''
                const value = truncateGrapheme(raw)
                headerTruncated = headerTruncated || value.truncated
                return {...span, text: value.text}
            })
            if (merged.length > MAX_MERGED_REGIONS) {
                merged = merged.slice(0, MAX_MERGED_REGIONS)
                headerTruncated = true
            }
            mergedRegions = merged
            const built = buildColumns(headerRowsMeta.length, colCount, headerCells, spans)
            columns = built.columns
            headerTruncated = headerTruncated || built.truncated
            if (built.unresolvedLeaf) {
                headerStatus = 'UNRESOLVED'
            }
        }
    } else {
        headerStatus = 'UNRESOLVED'
    }
    let sample: ExcelStateSample | undefined
    let sampleTruncated = false
    if (requestedRange) {
        const sampleBudgetRows = Math.min(requestedRange.rowCount, Math.max(1, maxRows))
        if (requestedRange.colCount > MAX_SAMPLE_COLS
            || requestedRange.colCount * sampleBudgetRows > MAX_SAMPLE_CELLS) {
            return rejected(EXCEL_STATE_LIMIT_EXCEEDED)
        }
        if (maxRows === 0) {
            const effective: ExcelWorksheetRange = {...requestedRange, rowCount: 0}
            sample = {range: effective, target: target as 'VALUE' | 'TEXT' | 'FORMULA', rows: [],
                ...(effective.rowCount < requestedRange.rowCount ? {truncated: true as const} : {})}
        } else {
            const rowCount = Math.min(requestedRange.rowCount, maxRows)
            const effective: ExcelWorksheetRange = {...requestedRange, rowCount}
            const rows = host.readWorksheetRange?.(active, effective, target as 'VALUE' | 'TEXT' | 'FORMULA')
            if (!rows || rows.length !== rowCount) {
                return rejected()
            }
            const clipped: string[][] = []
            let cellTruncated = false
            for (const row of rows) {
                const line: string[] = []
                for (const cell of row.slice(0, effective.colCount)) {
                    const value = truncateGrapheme(cell)
                    cellTruncated = cellTruncated || value.truncated
                    line.push(value.text)
                }
                clipped.push(line)
            }
            const rowClipped = rowCount < requestedRange.rowCount
            sampleTruncated = sampleTruncated || cellTruncated || rowClipped
            sample = {
                range: effective, target: target as 'VALUE' | 'TEXT' | 'FORMULA', rows: clipped,
                ...(rowClipped || cellTruncated ? {truncated: true as const} : {})
            }
        }
    }
    if (!alive()) {
        return rejected()
    }
    const truncated = headerTruncated || sampleTruncated
    const result: Record<string, unknown> = {
        status: 'succeeded',
        workbookId,
        activeSheet: {sheetName: active.sheetName, sheetIndex: active.sheetIndex},
        sheets,
        headerRows,
        dataStartRow,
        columns,
        mergedRegions,
        dataRowCount: activeEntry.dataRowCount,
        colCount: activeEntry.colCount,
        headerStatus,
        ...(truncated ? {truncated: true} : {}),
        ...(sample ? {sample} : {})
    }
    const text = JSON.stringify(result)
    if (text.length > MAX_RESULT_CHARS) {
        return rejected(EXCEL_STATE_LIMIT_EXCEEDED)
    }
    return text
}
