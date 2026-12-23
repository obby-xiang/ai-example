/**
 * Range/块读取与查找/替换扫描（500 行/块）。
 *
 * <p>对齐 SpreadJS 宿主：只按块 `getArray`/Range 读取，不做全表 rows/texts/formulas 物化；
 * 匹配语义统一来自 {@link spreadSearchMatch}。find 只保留当前页与游标，replace 扫描最多 1001 个匹配即止。
 */
import type { ActiveSheetRef, ExcelFindConditions, ExcelRange } from '@/types/excel-ai'
import { FIND_SCAN_BLOCK_ROWS, REPLACE_BLOCK_ROWS, REPLACE_MAX_UPDATES } from '@/utils/excel-ai-plans'
import { spreadSearchMatch, type SpreadSearchOptions } from '@/utils/excel-search'

export type RangeTarget = 'VALUE' | 'TEXT' | 'FORMULA'

export interface RangeReadSource {
    readRange(
        sheet: ActiveSheetRef,
        range: ExcelRange,
        target: RangeTarget,
        dataRowCount?: number
    ): string[][] | null
}

export interface ScanSheet extends ActiveSheetRef {
    dataRowCount: number
    colCount: number
}

export interface ScanMatch {
    sheetName: string
    sheetIndex: number
    row: number
    col: number
}

export interface FindPageResult {
    totalMatches: number
    matches: ScanMatch[]
    cursor: ScanMatch | null
}

function normalizeCell(value: unknown): string {
    return value === null || value === undefined ? '' : String(value)
}

function validMatrix(matrix: string[][] | null, rows: number, cols: number): string[][] | null {
    if (!matrix || matrix.length !== rows) {
        return null
    }
    for (const row of matrix) {
        if (!row || row.length !== cols) {
            return null
        }
    }
    return matrix.map((row) => row.map(normalizeCell))
}

/** 按 500 行/块读取目标 Range，拼接为完整矩阵；任一块失败返回 null。 */
export function readRangeBlocks(
    source: RangeReadSource,
    sheet: ScanSheet,
    range: ExcelRange,
    target: RangeTarget,
    blockRows: number = REPLACE_BLOCK_ROWS
): string[][] | null {
    const out: string[][] = []
    for (let offset = 0; offset < range.rowCount; offset += blockRows) {
        const rows = Math.min(blockRows, range.rowCount - offset)
        const blockRange: ExcelRange = {row: range.row + offset, col: range.col, rowCount: rows, colCount: range.colCount}
        const matrix = validMatrix(source.readRange(sheet, blockRange, target, sheet.dataRowCount), rows, range.colCount)
        if (!matrix) {
            return null
        }
        out.push(...matrix)
    }
    return out
}

function searchOptions(conditions: ExcelFindConditions): SpreadSearchOptions {
    return {
        matchCase: conditions.matchCase === true,
        wholeCell: conditions.wholeCell === true,
        useWildcard: conditions.useWildcard === true
    }
}

function rangeForSheet(sheet: ScanSheet, conditions: ExcelFindConditions): ExcelRange {
    if (conditions.range) {
        return conditions.range
    }
    return {row: 0, col: 0, rowCount: sheet.dataRowCount, colCount: sheet.colCount}
}

/** 分页查找扫描：返回总匹配数、当前页坐标与游标，不保存完整匹配集合。 */
export function scanFindPage(
    source: RangeReadSource,
    sheets: ScanSheet[],
    conditions: ExcelFindConditions,
    page: number,
    pageSize: number
): FindPageResult | null {
    const target = conditions.searchTarget ?? 'VALUE'
    const options = searchOptions(conditions)
    const pageStart = (page - 1) * pageSize
    const pageEnd = pageStart + pageSize
    const matches: ScanMatch[] = []
    let cursor: ScanMatch | null = null
    let total = 0
    const visit = (sheet: ScanSheet, row: number, col: number, value: string): void => {
        if (value === '' || !spreadSearchMatch(value, conditions.searchString, options)) {
            return
        }
        const ordinal = total
        total += 1
        if (ordinal >= pageStart && ordinal < pageEnd) {
            const hit: ScanMatch = {sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex, row, col}
            matches.push(hit)
            cursor = hit
        }
    }
    for (const sheet of sheets) {
        const range = rangeForSheet(sheet, conditions)
        const sheetRef: ActiveSheetRef = {sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex}
        if (conditions.searchOrder === 'COLUMN') {
            for (let col = range.col; col < range.col + range.colCount; col += 1) {
                for (let offset = 0; offset < range.rowCount; offset += FIND_SCAN_BLOCK_ROWS) {
                    const rows = Math.min(FIND_SCAN_BLOCK_ROWS, range.rowCount - offset)
                    const blockRange: ExcelRange = {row: range.row + offset, col, rowCount: rows, colCount: 1}
                    const matrix = validMatrix(
                        source.readRange(sheetRef, blockRange, target, sheet.dataRowCount), rows, 1)
                    if (!matrix) {
                        return null
                    }
                    for (let rowOffset = 0; rowOffset < rows; rowOffset += 1) {
                        visit(sheet, range.row + offset + rowOffset, col, matrix[rowOffset][0])
                    }
                }
            }
        } else {
            for (let offset = 0; offset < range.rowCount; offset += FIND_SCAN_BLOCK_ROWS) {
                const rows = Math.min(FIND_SCAN_BLOCK_ROWS, range.rowCount - offset)
                const blockRange: ExcelRange = {row: range.row + offset, col: range.col, rowCount: rows, colCount: range.colCount}
                const matrix = validMatrix(
                    source.readRange(sheetRef, blockRange, target, sheet.dataRowCount), rows, range.colCount)
                if (!matrix) {
                    return null
                }
                for (let rowOffset = 0; rowOffset < rows; rowOffset += 1) {
                    for (let colOffset = 0; colOffset < range.colCount; colOffset += 1) {
                        visit(sheet, range.row + offset + rowOffset, range.col + colOffset, matrix[rowOffset][colOffset])
                    }
                }
            }
        }
    }
    return {totalMatches: total, matches, cursor}
}

export interface ReplaceScanMatch {
    row: number
    col: number
}

export interface ReplaceScanResult {
    matches: ReplaceScanMatch[]
    exceeded: boolean
    formulaConflict: boolean
}

/** replace 扫描：500 行/块，超过 1000 个匹配立即停止；命中公式单元格时标记冲突。 */
export function scanReplaceMatches(
    source: RangeReadSource,
    sheet: ScanSheet,
    range: ExcelRange,
    conditions: ExcelFindConditions
): ReplaceScanResult | null {
    const target = conditions.searchTarget ?? 'VALUE'
    const options = searchOptions(conditions)
    const matches: ReplaceScanMatch[] = []
    let formulaConflict = false
    const sheetRef: ActiveSheetRef = {sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex}
    for (let offset = 0; offset < range.rowCount; offset += REPLACE_BLOCK_ROWS) {
        const rows = Math.min(REPLACE_BLOCK_ROWS, range.rowCount - offset)
        const blockRange: ExcelRange = {row: range.row + offset, col: range.col, rowCount: rows, colCount: range.colCount}
        const matrix = validMatrix(
            source.readRange(sheetRef, blockRange, target, sheet.dataRowCount), rows, range.colCount)
        if (!matrix) {
            return null
        }
        const hits: ReplaceScanMatch[] = []
        for (let rowOffset = 0; rowOffset < rows; rowOffset += 1) {
            for (let colOffset = 0; colOffset < range.colCount; colOffset += 1) {
                const value = matrix[rowOffset][colOffset]
                if (value !== '' && spreadSearchMatch(value, conditions.searchString, options)) {
                    hits.push({row: range.row + offset + rowOffset, col: range.col + colOffset})
                }
            }
        }
        if (hits.length === 0) {
            continue
        }
        if (matches.length + hits.length > REPLACE_MAX_UPDATES) {
            return {matches: [], exceeded: true, formulaConflict: false}
        }
        let formulas: string[][] | null = null
        if (target === 'FORMULA') {
            formulaConflict = true
        } else {
            formulas = validMatrix(
                source.readRange(sheetRef, blockRange, 'FORMULA', sheet.dataRowCount), rows, range.colCount)
            if (!formulas) {
                return null
            }
        }
        for (const hit of hits) {
            if (formulas && formulas[hit.row - (range.row + offset)]?.[hit.col - range.col] !== '') {
                formulaConflict = true
            }
            matches.push(hit)
        }
    }
    if (conditions.searchOrder === 'COLUMN') {
        matches.sort((a, b) => a.col - b.col || a.row - b.row)
    }
    return {matches, exceeded: false, formulaConflict}
}
