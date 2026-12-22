/**
 * 真实 SpreadJS 宿主的仅结构描述与注册数据表 Range 块读取（生产与真实宿主验证共用）。
 */
import type { WorkbookStructure } from '@/types/excel-ai'
import { isRegisteredDataSheetEntry } from '@/utils/excel-data-sheets'

export const RANGE_READ_BLOCK_ROWS = 500

export interface WorksheetLike {
    name(): string
    visible?: () => boolean | number
    getRowCount(): number
    getColumnCount(): number
    getArray(row: number, col: number, rowCount: number, colCount: number, getFormula?: boolean): unknown[]
    getText?: (row: number, col: number) => string
    getValue?: (row: number, col: number) => unknown
}

export interface WorkbookLike {
    getSheetCount(): number
    getSheet(index: number): WorksheetLike | null
    getActiveSheetIndex(): number
}

export function worksheetVisible(sheet: WorksheetLike): boolean {
    if (typeof sheet.visible !== 'function') {
        return true
    }
    const value = sheet.visible()
    if (typeof value === 'boolean') {
        return value
    }
    // SpreadJS Worksheet.visible() 返回 SheetTabVisible 枚举：hidden=0 / visible=1 / veryHidden=2。
    if (typeof value === 'number') {
        return value === 1
    }
    return true
}

function normalizeCellText(value: unknown): string {
    return value === null || value === undefined ? '' : String(value)
}

export function structureOfWorkbook(workbook: WorkbookLike): WorkbookStructure {
    const sheets: WorkbookStructure['sheets'] = []
    const count = workbook.getSheetCount()
    for (let index = 0; index < count; index += 1) {
        const sheet = workbook.getSheet(index)
        if (!sheet) {
            continue
        }
        const sheetName = sheet.name()
        const visible = worksheetVisible(sheet)
        sheets.push({
            sheetName,
            sheetIndex: index,
            visible,
            dataRowCount: Math.max(0, sheet.getRowCount() - 1),
            colCount: Math.max(0, sheet.getColumnCount()),
            registered: isRegisteredDataSheetEntry({sheetName, visible})
        })
    }
    return {sheets, source: 'live', activeSheetIndex: workbook.getActiveSheetIndex()}
}

/** 按 500 行/块读取注册数据表目标 Range；VALUE/FORMULA 走 getArray，TEXT 块内取显示文本。 */
export function readRegisteredRange(
    workbook: WorkbookLike,
    sheetName: string,
    sheetIndex: number,
    range: {row: number; col: number; rowCount: number; colCount: number},
    target: 'VALUE' | 'TEXT' | 'FORMULA'
): string[][] | null {
    if (sheetIndex < 0 || sheetIndex >= workbook.getSheetCount()) {
        return null
    }
    const sheet = workbook.getSheet(sheetIndex)
    if (!sheet || sheet.name() !== sheetName) {
        return null
    }
    const visible = worksheetVisible(sheet)
    if (!isRegisteredDataSheetEntry({sheetName, visible})) {
        return null
    }
    const dataRowCount = Math.max(0, sheet.getRowCount() - 1)
    const colCount = Math.max(0, sheet.getColumnCount())
    if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
        || range.row + range.rowCount > dataRowCount || range.col + range.colCount > colCount) {
        return null
    }
    const out: string[][] = []
    for (let offset = 0; offset < range.rowCount; offset += RANGE_READ_BLOCK_ROWS) {
        const rows = Math.min(RANGE_READ_BLOCK_ROWS, range.rowCount - offset)
        const baseRow = range.row + offset + 1
        if (target === 'TEXT') {
            for (let r = 0; r < rows; r += 1) {
                const line: string[] = []
                for (let c = 0; c < range.colCount; c += 1) {
                    const raw = typeof sheet.getText === 'function'
                        ? sheet.getText(baseRow + r, range.col + c)
                        : sheet.getValue?.(baseRow + r, range.col + c)
                    line.push(normalizeCellText(raw ?? sheet.getValue?.(baseRow + r, range.col + c)))
                }
                out.push(line)
            }
        } else {
            const array = sheet.getArray(baseRow, range.col, rows, range.colCount, target === 'FORMULA') as unknown[][]
            if (!Array.isArray(array) || array.length < rows) {
                return null
            }
            for (let r = 0; r < rows; r += 1) {
                const line = Array.isArray(array[r]) ? array[r] : []
                out.push(line.slice(0, range.colCount).map(normalizeCellText))
            }
        }
    }
    return out
}
