/**
 * 表格适配器窄接口（人工 SpreadGrid 与页面共享的类型契约）。
 *
 * AI 表格工具（读摘要 / 聚合 / 诊断 / 校验 / 检索 / 归一化 / 替换 / 更新行 / 撤销）已整体退场；
 * 本文件只保留 `SpreadGrid` 实现、导出/导入向导引用的适配器类型，不再承载任何工具内核。
 *
 * 行列口径：适配器行 = **数据行下标（0 基）**，对外文案统一 Excel 行号；列 = 适配器列下标（0 基）。
 */
import type {
    ExcelWorksheetCellKind,
    ExcelWorksheetCellUpdate,
    ExcelWorksheetRowsOutcome,
    ExcelWorksheetWriteOutcome,
    WorkbookStructure
} from '@/types/excel-ai'

/** 适配器批量写单位（`writeCells` 一条 = 一次 suspendPaint 内的批量落值）。 */
export interface SheetCellUpdate {
    row: number
    col: number
    value: unknown
}

/**
 * 一次 `writeCells` 的落笔回报（**不 throw**）。
 *
 * <p>`applied` 是真正进了表格的更新（顺序 = 调用顺序；被适配器过滤/越界的不在其中）。
 * `error` 存在 = 中途失败，`applied` 仍是失败前已落的部分（可为空）。
 */
export interface SheetWriteBatchResult {
    applied: SheetCellUpdate[]
    error?: unknown
}

/** 选区（行 = 数据行下标；与 `SheetAdapter#selection` 同口径）。 */
export interface SheetSelection {
    row: number
    col: number
    rowCount: number
    colCount: number
}

/**
 * 屏幕态标记的两种色调：`applied` = 已应用的 AI 改动；`preview` = 预览期的待改格。
 */
export type SheetMarkTone = 'applied' | 'preview'

/**
 * 表格适配器窄接口。
 *
 * 只暴露纯数据面：**读写都走 array 版本**（批量），逐格 `getValue/setValue` 在数千行上会卡主线程。
 */
export interface SheetAdapter {
    rowCount(): number
    colCount(): number
    header(col: number): string
    getCell(row: number, col: number): unknown
    getArray(row: number, col: number, rows: number, cols: number): unknown[][]
    /**
     * 批量写单元格。
     *
     * <p><b>契约</b>：**不 throw**。返回真实落笔的 `applied` 集合与
     * 可选 `error`；中途失败时 `applied` = 失败前已落的部分（可为空）。
     */
    writeCells(updates: readonly SheetCellUpdate[]): SheetWriteBatchResult
    selection(): SheetSelection | null
    /**
     * 屏幕态标记（可选能力）：给这些格加临时底色。
     *
     * <p><b>只走屏幕绘制</b>：不写 cell style、不调 `conditionalFormats`，不污染工作簿 JSON 与导出文件。
     *
     * @param tone 缺省 = `applied`；预览期显式传 `preview`
     */
    markCells?(cells: readonly { row: number; col: number }[], tone?: SheetMarkTone): void
    /**
     * 清除标记（同样只是屏幕态）。
     *
     * @param tone 缺省 = 全清；撤销只传 `applied`，预览收口只传 `preview`（互不误伤）
     */
    clearMarks?(tone?: SheetMarkTone): void
    /**
     * 表格实例身份（可选）：同一工作表实例稳定，`fromJSON` 重建 / 换文件后变化。
     */
    instanceId?(): string
    /**
     * 程序化载入代数（可选）：每次 `fromJSON` / 程序化落数据递增。
     */
    loadGeneration?(): number
    /**
     * 表内内容版本（可选）：这张表自己的内容每变一次 +1（载入 / AI 写入 / 用户手改）。
     */
    contentVersion?(): number
    /** Workbook 级随机身份（每次挂载一个，不复用 worksheet 级 instanceId）。 */
    workbookInstanceId?(): string
    /** 当前活动 sheet 的名称与 0 基索引。 */
    activeSheetInfo?(): { sheetName: string; sheetIndex: number } | null
    /** 当前挂载 Workbook 的仅结构元数据（不含任何单元格内容）。 */
    sheetStructure?(): WorkbookStructure
    /** 按块读取注册数据 sheet 的目标 Range（VALUE/TEXT/FORMULA）；非法/非注册表返回 null。 */
    readRange?(
        sheetName: string,
        sheetIndex: number,
        range: { row: number; col: number; rowCount: number; colCount: number },
        target: 'VALUE' | 'TEXT' | 'FORMULA',
        dataRowCount?: number
    ): string[][] | null
    /** excel_state 可信表头元数据（模板/注册 sheet 元数据，不猜深度）。 */
    worksheetHeaderMetadata?(sheetName: string, sheetIndex: number): {
        headerRows: number[] | null
        conflict?: boolean
    } | null
    /** excel_state 表头块有界 getSpans(range, SheetArea.viewport)。 */
    worksheetSpans?(sheetName: string, sheetIndex: number,
                    range: { row: number; col: number; rowCount: number; colCount: number }): {
        row: number; col: number; rowCount: number; colCount: number
    }[] | null
    /** excel_state 当前活动真实 worksheet 的只读行列维度（含表头行）。 */
    worksheetDimensions?(sheetName: string, sheetIndex: number): {
        rowCount: number; colCount: number
    } | null
    /** excel_state 真实坐标（含表头）只读 Range，独立于 readRange。 */
    readWorksheetRange?(
        sheetName: string,
        sheetIndex: number,
        range: { row: number; col: number; rowCount: number; colCount: number },
        target: 'VALUE' | 'TEXT' | 'FORMULA'
    ): string[][] | null
    /** excel_edit 有界只读单元格类型（仅 PAD/UPPER/LOWER 所需 Range）。 */
    worksheetCellKinds?(
        sheetName: string,
        sheetIndex: number,
        range: { row: number; col: number; rowCount: number; colCount: number }
    ): ExcelWorksheetCellKind[][] | null
    /** excel_edit 独立真实坐标写入（含表头，0 基），不复用 writeCells。 */
    writeWorksheetCells?(
        sheetName: string,
        sheetIndex: number,
        updates: readonly ExcelWorksheetCellUpdate[]
    ): ExcelWorksheetWriteOutcome | null
    /** excel_edit 插删数据行；真实行坐标在适配器单一转换。 */
    applyWorksheetRows?(
        sheetName: string,
        sheetIndex: number,
        action: 'INSERT_ROWS' | 'DELETE_ROWS',
        row: number,
        count: number
    ): ExcelWorksheetRowsOutcome | null
    selectSheet?(sheetName: string, sheetIndex: number): boolean
    selectRange?(range: { row: number; col: number; rowCount: number; colCount: number }): boolean
    whenLoaded?(): Promise<void>
}
