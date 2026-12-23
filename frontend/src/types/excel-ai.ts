/** AI Excel 工具的共享类型（仅浏览器本地使用，不进入模型结果或持久化状态）。 */

export type ExcelAiToolName = 'excel_navigate' | 'excel_state' | 'excel_edit' | 'excel_history' | 'excel_find' | 'excel_replace'

export const EXCEL_AI_TOOL_NAMES: readonly ExcelAiToolName[] = [
    'excel_navigate',
    'excel_state',
    'excel_edit',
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

/** 独立真实工作表坐标：0 基、包含表头行；与不含表头的 ExcelRange 完全分离。 */
export interface ExcelWorksheetRange {
    row: number
    col: number
    rowCount: number
    colCount: number
}

export type ExcelEditAction =
    | 'SET_VALUES'
    | 'CLEAR_VALUES'
    | 'INSERT_ROWS'
    | 'DELETE_ROWS'
    | 'PAD'
    | 'UPPER'
    | 'LOWER'
    | 'FILL_DOWN'
    | 'COPY_RANGE'

export interface ExcelEditOperation {
    action: ExcelEditAction
    range?: ExcelWorksheetRange
    sourceRange?: ExcelWorksheetRange
    targetRange?: ExcelWorksheetRange
    values?: string[][]
    row?: number
    count?: number
    mode?: 'ADD' | 'REMOVE' | 'COPY_VALUE' | 'NUMBER_SEQUENCE'
    prefix?: string | null
    suffix?: string | null
    start?: number
    step?: number
}

export interface ExcelWorksheetCellUpdate {
    row: number
    col: number
    value: string
}

export type ExcelWorksheetCellKind = 'blank' | 'string' | 'number' | 'boolean' | 'date' | 'error' | 'other'

export interface ExcelWorksheetWriteOutcome {
    applied: ExcelWorksheetCellUpdate[]
    error?: unknown
}

export interface ExcelWorksheetRowsOutcome {
    applied: boolean
    error?: unknown
}

export interface ExcelSpanRect {
    row: number
    col: number
    rowCount: number
    colCount: number
}

export interface TrustedHeaderMetadata {
    headerRows: number[] | null
    conflict?: boolean
}

export interface ExcelStateColumn {
    col: number
    letter: string
    name: string
    headerPath: string[]
}

export interface ExcelStateMergedRegion {
    row: number
    col: number
    rowCount: number
    colCount: number
    text: string
}

export interface ExcelStateSample {
    range: ExcelWorksheetRange
    target: 'VALUE' | 'TEXT' | 'FORMULA'
    rows: string[][]
    truncated?: true
}

export interface ExcelStateSheet {
    sheetName: string
    sheetIndex: number
    dataRowCount: number
    colCount: number
    registered: true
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

/** 单张工作表的结构元数据（不含任何单元格内容）。 */
export interface SheetStructure {
    sheetName: string
    sheetIndex: number
    visible: boolean
    /** 数据行数（不含表头行），0 基 Range 上界按此口径。 */
    dataRowCount: number
    colCount: number
    /** 是否为合法注册数据表（可见、非水印/辅助表）。 */
    registered: boolean
}

/** 工作簿结构元数据：来自已挂载 SpreadJS 实例或 OOXML 结构-only 读取。 */
export interface WorkbookStructure {
    sheets: SheetStructure[]
    source: 'live' | 'ooxml'
    /** 活动 sheet 索引；未知为 null。 */
    activeSheetIndex: number | null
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
