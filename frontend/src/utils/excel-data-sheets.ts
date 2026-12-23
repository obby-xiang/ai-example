/**
 * 统一数据表身份判定与结构预检。
 *
 * <p>排除评估版水印 `Evaluation Version`、`_meta`/`_dict`（以及所有 `_` 前缀辅助表）与隐藏辅助表；
 * 没有合法注册数据表时 fail-closed，不回退首个/水印表。已挂载 SpreadJS 实例与 OOXML
 * 结构-only 读取共用本模块，不保存任何单元格内容。
 */
import type { ActiveSheetRef, ExcelRange, SheetStructure, WorkbookStructure } from '@/types/excel-ai'

export const EVALUATION_SHEET_NAME = 'Evaluation Version'
export const META_SHEET_NAME = '_meta'
export const DICT_SHEET_NAME = '_dict'

/** 合法注册数据表名称判定（不含可见性）。 */
export function isRegisteredDataSheetName(name: string): boolean {
    const trimmed = name.trim()
    if (trimmed === '' || trimmed !== name) {
        return false
    }
    if (trimmed === EVALUATION_SHEET_NAME || trimmed === META_SHEET_NAME || trimmed === DICT_SHEET_NAME) {
        return false
    }
    return !trimmed.startsWith('_')
}

/** 合法注册数据表身份判定：名称合法且可见。 */
export function isRegisteredDataSheetEntry(entry: { sheetName: string; visible: boolean }): boolean {
    return entry.visible && isRegisteredDataSheetName(entry.sheetName)
}

export function registeredDataSheets(structure: WorkbookStructure): SheetStructure[] {
    return structure.sheets.filter((sheet) => sheet.registered)
}

export function findSheetStructure(
    structure: WorkbookStructure,
    target: { sheetName?: string; sheetIndex?: number }
): SheetStructure | null {
    const hasName = target.sheetName !== undefined && target.sheetName !== null
    const hasIndex = target.sheetIndex !== undefined && target.sheetIndex !== null
    if (!hasName && !hasIndex) {
        return null
    }
    return structure.sheets.find((sheet) =>
        (!hasName || sheet.sheetName === target.sheetName)
        && (!hasIndex || sheet.sheetIndex === target.sheetIndex)) ?? null
}

function activeSheetStructure(
    structure: WorkbookStructure,
    active: ActiveSheetRef | null
): SheetStructure | null {
    if (active) {
        return structure.sheets.find((sheet) => sheet.sheetName === active.sheetName
            && sheet.sheetIndex === active.sheetIndex) ?? null
    }
    if (structure.activeSheetIndex !== null) {
        return structure.sheets.find((sheet) => sheet.sheetIndex === structure.activeSheetIndex) ?? null
    }
    return null
}

export function rangeFitsStructure(sheet: { dataRowCount: number; colCount: number }, range: ExcelRange): boolean {
    return range.row >= 0 && range.col >= 0
        && range.rowCount >= 1 && range.colCount >= 1
        && range.row + range.rowCount <= sheet.dataRowCount
        && range.col + range.colCount <= sheet.colCount
}

/**
 * 目标导航/选区预检：sheet 名与索引（如给出）必须共同命中；Range 只能落在目标注册数据表上。
 * 结构没有合法注册数据表时 fail-closed。
 */
export function preflightWorkbookStructure(
    structure: WorkbookStructure,
    active: ActiveSheetRef | null,
    target: {
        workbookId: string
        sheetName?: string
        sheetIndex?: number
        range?: ExcelRange
    }
): boolean {
    if (!structure.sheets.some((sheet) => sheet.registered)) {
        return false
    }
    const hasSheet = (target.sheetName !== undefined && target.sheetName !== null)
        || (target.sheetIndex !== undefined && target.sheetIndex !== null)
    const hit = hasSheet ? findSheetStructure(structure, target) : null
    if (hasSheet && (!hit || !hit.registered)) {
        return false
    }
    if (target.range) {
        const rangeSheet = hit ?? activeSheetStructure(structure, active)
        if (!rangeSheet || !rangeSheet.registered) {
            return false
        }
        return rangeFitsStructure(rangeSheet, target.range)
    }
    return true
}
