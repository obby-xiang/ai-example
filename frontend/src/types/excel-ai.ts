/** AI Excel 四工具的共享类型（仅浏览器本地使用，不进入模型结果或持久化状态）。 */

export type ExcelAiToolName = 'excel_navigate' | 'excel_history' | 'excel_find' | 'excel_replace'

export const EXCEL_AI_TOOL_NAMES: readonly ExcelAiToolName[] = [
    'excel_navigate',
    'excel_history',
    'excel_find',
    'excel_replace'
]

export interface ExcelRange {
    row: number
    col: number
    rowCount: number
    colCount: number
}

export interface WorkbookRef {
    workbookId: string
    defCode: string
    name: string
}

export interface ActiveSheetRef {
    sheetName: string
    sheetIndex: number
}

export interface WorkbookContext {
    workbookId: string
    workbookInstanceId: string
    loadGeneration: number
    activeSheet: ActiveSheetRef
}

export interface SheetTable {
    sheetName: string
    sheetIndex: number
    headers: string[]
    /** 数据行（不含表头），0 基坐标与 Range 一致。 */
    rows: string[][]
    /** 显示文本（TEXT 查找目标）；缺省按值。 */
    texts?: string[][]
    /** 公式文本（FORMULA 查找目标 / 公式目标拒绝依据）；空字符串表示非公式。 */
    formulas?: string[][]
}

export interface SheetCellUpdate {
    row: number
    col: number
    value: unknown
}

export interface SheetWriteOutcome {
    applied: SheetCellUpdate[]
    error?: unknown
}

export interface ExcelFindConditions {
    workbookId: string
    sheetName?: string
    sheetIndex?: number
    range?: ExcelRange
    searchString: string
    matchCase?: boolean
    wholeCell?: boolean
    useWildcard?: boolean
    searchTarget?: 'VALUE' | 'TEXT' | 'FORMULA'
    searchOrder?: 'ROW' | 'COLUMN'
}

export interface ExcelReplaceArguments extends ExcelFindConditions {
    replacement: string
}
