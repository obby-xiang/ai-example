# SpreadJS 17.1.5 官方资料与项目实际用法原始调研（RAW-SPREADJS）

## 0. 身份、范围与方法

- 真实 `agentId`：`agent-335`；要求模型：`DeepSeek/deepseek-flash`
- 规定 Node 身份自证实际输出：

```json
{"agentId":"agent-335","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-335","usageModel":"DeepSeek/deepseek-flash","usageTime":1797865868581}
```

- 调研日期：`2026-12-21`（Asia/Shanghai）
- 只读对象：`本仓`，当前 `HEAD = origin/main = a8511897ca4e0002960c1387bed6969481be795d`，工作区干净。
- 调研方式：实际执行 WebSearch / FetchURL 访问 MESCIUS 官方文档与 API 页面、npm 官方包页面；同时只读检查项目 `frontend/package.json`、`frontend/yarn.lock`、已安装的 `frontend/node_modules/@grapecity/*` 17.1.5 类型声明，以及项目 `SpreadGrid.vue`、`ExcelEditorView.vue`、`ExportWizardView.vue`、`utils/excel.ts`、`utils/spreadjs.ts`、`utils/sheet-tools.ts`。
- 本报告仅记录事实、官方原文、版本匹配/不匹配、失败项及项目 API 映射，不形成方案或建议；未修改仓库、未提交、未派 agent、未运行浏览器/服务/真实 Excel 回归。

## 1. 版本事实（项目侧与官方资料侧）

| 来源 | 事实 |
| --- | --- |
| `frontend/package.json:18-20` | `"@grapecity/spread-excelio": "17.1.5"`、`"@grapecity/spread-sheets": "17.1.5"`、`"@grapecity/spread-sheets-resources-zh": "17.1.5"` |
| `frontend/yarn.lock:345-361` | 三包锁定为 `17.1.5`，`spread-excelio` 依赖 `spread-sheets 17.1.5` |
| `frontend/node_modules/@grapecity/*/package.json` | 实际安装版本均为 `17.1.5`；`spread-sheets` 含 `dist/gc.spread.sheets.d.ts`（3.2MB），`spread-excelio` 含 `dist/gc.spread.excelio.d.ts` |
| 官方文档 URL | 多数为不带版本号的当前文档（部分页首有 `(Showing Draft Content)`）；检索到跨工作簿公式页为 `/spreadjs/docs/v20/...` 路径；官方 Release Notes 目录列出 `17.1.0` / `17.0.0`，未检索到独立 `17.1.5` 发布说明页 |
| 版本匹配口径 | 官方网页为当前/草稿版本，不等于 17.1.5 快照；具体签名用项目本地安装的 `17.1.5` `.d.ts` 复核。官方 API 页标注的 `update 17.0.0`、`17.1.0` 与本地 17.1.5 声明一致时已在各条标明。 |

## 2. 多 sheet 与激活切换

### 2.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets
- 标题：`Work with Worksheets | JavaScript Spreadsheet | SpreadJS`
- 结果：成功（FetchURL 返回完整正文）
- 关键原文：
  - “You can add a worksheet to workbook by using the Workbook.addSheet method.”
  - “You can remove a worksheet from workbook by using the Workbook.removeSheet method.”
  - “You can set the number of sheets to add in a workbook by using the Workbook.setSheetCount method.”
  - “An error is thrown when using duplicate names or special characters in worksheet names within a workbook.”
  - “The copied sheet looks exactly the same as the original sheet. It modifies the relevant current sheet references in the content and retains references to other sheets.”
  - “The Worksheet.visible class method can be used to set the visibility status of worksheets in runtime.”
  - “The SheetTabVisible.veryHidden enumeration option allows the application to hide a sheet… a sheet cannot be set to visible through the UI…”
  - “Users cannot perform the following operations on a ‘very hidden’ sheet: Cannot be set as an active worksheet. Cannot select the worksheet. Content of the sheet cannot be retrieved using find or replace… Cannot print the worksheet.”
- 版本匹配：官方当前文档；本地 17.1.5 `dist/gc.spread.sheets.d.ts` 存在 `Workbook.addSheet`（:22643）、`removeSheet`（:23313）、`setActiveSheet`（:23431）、`setActiveSheetIndex`（:23441）、`getActiveSheet`（:22935）、`getSheet`（:23031）、`getSheetCount`（:23042）。

### 2.2 Workbook API 页面

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook
- 标题：`Workbook | JavaScript Spreadsheet | SpreadJS`
- 结果：成功（FetchURL 正文超 50k 字符，完整缓存 92,376 字符）
- 关键原文：
  - `addSheet`: “Inserts a worksheet into the workbook's worksheet collection. The worksheet name must be unique across worksheets and sheet tabs; duplicate names cause an error.”
  - `getActiveSheet`: “Gets the currently active worksheet.”
  - `setActiveSheet`: “Activates a visible worksheet by its case-sensitive name.”
  - `setActiveSheetIndex`: “Activates a visible worksheet by its index in the worksheet collection.”
  - `setActiveSheetIndex` 示例：`spread.setActiveSheetIndex(1); console.log(spread.getActiveSheetIndex()); // 1 unless the switch is canceled.`
  - `fromJSON` / `toJSON` 见 §3。
  - `suspendPaint`: “Suspends painting for the workbook's worksheets, sheet tabs, and tab strip. Pair each call with resumePaint(); nested calls require the same number of resume calls.”
- 版本匹配：页面含 `collaboration` 的 `since 18.1.0`、`customPivotTableThemes` 的 `since 17.1.0`，说明网页非 17.1.5 快照；上述 sheet 相关方法在本地 17.1.5 `.d.ts` 存在且签名同形。

### 2.3 项目实际用法

- `frontend/src/utils/excel.ts:760-791`（`buildTemplateWorkbookJson`）：`await createHiddenWorkbook(gs)`（内部 `new gs.Spread.Sheets.Workbook(host, { sheetCount: 1 })`，行 515-520）；`workbook.getSheet(0)`；需要 `_meta` 时 `new gs.Spread.Sheets.Worksheet(META_SHEET_NAME)`、`workbook.addSheet(workbook.getSheetCount(), meta)`、`meta.visible(false)`、`JSON.stringify(workbook.toJSON())`。
- `frontend/src/utils/excel.ts:813-823`（`findDataSheet`）：循环 `workbook.getSheetCount()`、`workbook.getSheet(index)`，跳过 `_` 前缀工作表，若无则回退 `workbook.getSheet(0)`。
- `frontend/src/components/SpreadGrid.vue:371-373`：`activeSheet()` 固定返回 `workbook.value.getActiveSheet()`；行 284、325、461、489、619、622、624 分别使用 `getActiveSheet` / `getSheetCount` / `getSheet(index)` / `isLiveSheet` 判断工作表实例是否仍被工作簿持有。
- 项目源码中未检出 `setActiveSheet`、`setActiveSheetIndex`、`removeSheet`、`setSheetCount` 调用（仅 `addSheet` 用于 `_meta` 隐藏表）；`ExcelEditorView.vue:90-125` 的多配置切换是页面级 `activeDefCode` + 单个 `<SpreadGrid :key="taskId:activeDefCode">`（每次切换重建 SpreadGrid），不是同一个 SpreadJS Workbook 内切换活动 sheet；`ExportWizardView.vue:95-113` 为每个导出结果 tab 挂载各自的 `<SpreadGrid>`，每 tab 有独立 Workbook 实例。

## 3. Workbook 导入导出与 JSON

### 3.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/excelimpexp/json
- 标题：`Import and Export JSON | JavaScript Spreadsheet | SpreadJS`
- 结果：成功（FetchURL 完整正文）
- 关键原文：
  - “You can import data from or export data to a JSON object using the fromJSON method and toJSON method.”
  - “While importing data from a JSON object, you can set several deserialization options… `ignoreStyle`, `ignoreFormula`, `frozenColumnsAsRowHeaders`, `frozenRowsAsColumnHeaders` and `doNotRecalculateAfterLoad`.”
  - “While exporting data to a JSON object, you can set several serialization options… `includeBindingSource`, `ignoreStyle`, `ignoreFormula`, `saveAsView`, `rowHeadersAsFrozenColumns`, `columnHeadersAsFrozenRows`, `includeAutoMergedCells`, `saveR1C1Formula`, and `saveExternalSourcePivotCache`.”
  - 示例：`workbook.fromJSON(jsonData, { ignoreFormula: true, ignoreStyle: true, ... }); workbook.toJSON({ includeBindingSource: true, ... });`
  - ssjson 加载示例用 `spread.suspendPaint(); spread.fromJSON(JSON.parse(data)); spread.resumePaint();`
- 版本匹配/不匹配：网页为当前草稿内容；`Workbook.fromJSON` 在本地 17.1.5 `.d.ts:22930` 为 `fromJSON(workbookData: Object, deserializationOptions?: GC.Spread.Sheets.IDeserializationOptions): Promise<any>`；`toJSON` 为 `toJSON(serializationOption?: GC.Spread.Sheets.ISerializationOption): Object`（:23513）。

### 3.2 Workbook API 页 fromJSON/toJSON 版本标注

- URL：https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook
- 标题：`Workbook | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - `fromJSON`: “Replaces the current workbook state with data produced by `Workbook.toJSON`.”；“**`update`** 17.0.0 Return type changed to Promise.”；“**`update`** 17.1.0 Parameter type changed to IDeserializationOptions.”
  - 示例：`spread.fromJSON(workbookData).then(() => { ... });`
  - `toJSON`: “Serializes the current workbook state to a plain object.”；“**`update`** 17.1.0 Parameter type changed to ISerializationOption.”
  - `fromJSON` 声明：`fromJSON(workbookData, deserializationOptions?): Promise<any>`。
- 版本匹配：本地 17.1.5 `.d.ts:22895-22930` 注释含 “Loads the object state from the specified JSON string.” 与 `Promise` 示例，实际声明 `fromJSON(...): Promise<any>`；与 17.0.0/17.1.0 标注一致。

### 3.3 项目实际用法

- `frontend/src/components/SpreadGrid.vue:447-473`（`loadFromJson`）：`await waitForReady()` 后执行 `instance.fromJSON(json)`（行 460），随后同步执行 `findDataSheet(instance)`、`applyColumnsToSheet(...)`、`applyReadOnly()`；代码未 `await` `fromJSON` 返回值。
- `frontend/src/utils/excel.ts:732-742`（`blobToWorkbookJson`）：`loadSpreadExcelIO()` → `new excelIoModule.IO()` → `excelIo.open(blob, resolve, reject)` 得到工作簿 JSON 字符串；成功后由 `SpreadGrid.loadFromXlsx`（行 480-493）转调 `loadFromJson`。
- `frontend/src/components/SpreadGrid.vue:505-508`（`toWorkbookJson`）：`workbook.value ? JSON.stringify(workbook.value.toJSON()) : null`。
- `frontend/src/utils/excel.ts:791`：`JSON.stringify(workbook.toJSON())` 生成模板 JSON。
- `frontend/src/components/SpreadGrid.vue:516-521`（`toXlsxBlob`）：不调用 ExcelIO 保存，而是 `buildRowsXlsxBlob(fields, collectRows(), { defCode, sheetName })` 自写 OOXML；`utils/excel.ts:535-574` 说明原因并构造数据表 + `_dict` + `_meta` 三个 sheet 的 XML/ZIP 内容。

## 4. 范围与单元格读写

### 4.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells
- 标题：`Work with Cells | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “This example gets and sets cell values.” 示例包含 `sheet.getCell(0, 0).text("10")`、`sheet.setText(1, 0, "10")`、`sheet.getCell(0, 1).value(10)`、`sheet.setValue(1, 1, 10)`、`sheet.getText(1, 0)`、`sheet.getValue(1, 1)`。
  - “To set a cell's formula, you can utilize either formula() or setFormula().” `sheet.getCell(1,1).formula("=SUM(A1,C3)");` / `sheet.setFormula(1, 1, '=SUM(A1,C3)');`
  - “Setting a new value in a formula-containing cell requires clearing the formula first. Failure to do so will prevent the new value from taking effect.”
  - “Get Ranges of Selected Cells”：`var selectedRanges = spread.getActiveSheet().getSelections();`，遍历 `row` / `rowCount` / `col` / `colCount`。
  - “SpreadJS offers many additional advanced formula features. Please refer to the full documentation… For complex scenarios like cross-sheet referencing and subtotal formulas, please refer to Set Formulas.”
- 版本匹配：当前网页；本地 17.1.5 `.d.ts` 有 `getValue`（:25142）、`setValue`（:26217）、`getArray`（:24449）、`setArray`（:25729）、`getFormula`（:24823）、`setFormula`（:25974）、`getSelections`（:24996）、`setDataValidator`（:25908/:25928）、`validator`（:17877）、`clear`（:24113）。

### 4.2 Worksheet API 页面

- URL：https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet
- 标题：`Worksheet | JavaScript Spreadsheet | SpreadJS`
- 结果：成功（FetchURL 正文超 50k，完整缓存 177,859 字符）
- 关键原文：
  - `getArray`: “Gets an object array from a specified range of cells.” 签名 `getArray(row, column, rowCount, columnCount, getFormula?): any[]`。
  - `setArray`: “Sets the values in the specified two-dimensional array of objects into the specified range of cells on this sheet.” 签名 `setArray(row, column, array, setFormula?): void`。
  - `getValue`: “Gets the unformatted data from the specified cell in the specified sheet area.” 签名 `getValue(row, col, sheetArea?, valueType?): any`。
  - `setValue`: “Sets the value for the specified cell in the specified sheet area.” 签名 `setValue(row, col, value, sheetArea?, ignoreRecalc?): void`。
  - `getSelections`: “Gets the currently selected viewport ranges.” 返回 `Range[]`，“or an empty array when there are no selections.”
  - `clear`: 签名 `clear(row, column, rowCount, columnCount, area, storageType): void`。
  - `setDataValidator`: “Assigns a data validator to one cell, a whole row, or a whole column.”（`row`/`col` 可 `-1`）。
  - `frozenRowCount` / `setColumnWidth` / `setRowCount` / `setColumnCount` 均在方法列表及声明中。
- 版本匹配：官方最新页面与本地 17.1.5 方法签名一致。

### 4.3 项目实际用法与映射

- `frontend/src/utils/sheet-tools.ts:10-15,28-34,36-86`：`SheetAdapter` 接口契约——`rowCount()`、`colCount()`、`header(col)`、`getCell(row,col)`、`getArray(row,col,rows,cols)`、`writeCells(updates)`、`selection()`，可选 `markCells/clearMarks/instanceId/loadGeneration/contentVersion`。行口径：适配器行是数据行下标 0 基，视口第 0 行是表头；列是 0 基。注释行 44：“只暴露纯数据面：**读写都走 array 版本**（批量），逐格 `getValue/setValue` 在数千行上会卡主线程。”
- `frontend/src/utils/excel.ts:300-370`：`applyColumnField` 使用 `sheet.setColumnWidth(index, ..., SheetArea.viewport)`（:307）、`sheet.getCell(-1, index, SheetArea.viewport)`（:308）、`columnCell.formatter(...)`（:310/:312）、`columnCell.backColor('#fff7e6')`（:315）、`columnCell.validator(validator)`（:324）；`applyHeaderRow` 使用 `sheet.setValue(0, index, headerText(field), SheetArea.viewport)`（:334）和 `sheet.getCell(0, index, SheetArea.viewport)` 设置 font/backColor/hAlign/foreColor（:335-341）；`applySheetDisplayOptions` 调用 `sheet.frozenRowCount(1)`（:347）与 `sheet.options.selectionBackColor`（:352）；外层 `sheet.suspendPaint()`（:360）与 `resumePaint()`（:368）。
- `frontend/src/utils/excel.ts:420-436`（`setRows`）：`suspendPaint()` 后 `sheet.setRowCount(Math.max(rows.length + 2, DEFAULT_SHEET_ROWS))`（`DEFAULT_SHEET_ROWS = 200`，:31），再按字段列循环 `sheet.setValue(rowIndex + 1, columnIndex, spreadValue(...))`，最后 `resumePaint()`。数值/布尔写原生类型，其余写字符串（:438-451）。
- `frontend/src/utils/excel.ts:454-505`（`readRows`）：`sheet.getColumnCount()`、`sheet.getRowCount()`，按表头 `sheet.getValue(0, column)` 归一化匹配字段 label/code，再逐行逐列 `sheet.getValue(row, column)`，跳过全空行，返回 `{rows, missingHeaders}`。
- `frontend/src/components/SpreadGrid.vue:387-415`（`applyLoad`）：`sheet.clear(0, 0, sheet.getRowCount(), sheet.getColumnCount(), SheetArea.viewport, StorageType.data)` 后 `applyColumnsToSheet`、`setRows`，整体处于 `suspendPaint/resumePaint` 内并切 `restoring`。
- `frontend/src/components/SpreadGrid.vue:532-541`（`selectionOf`）：把 `getSelections()` 的首个 Range 转为数据行选区，`row = Math.max(0, first.row - 1)`，扣除表头行（`first.row > 0 ? 0 : 1`）。
- `frontend/src/components/SpreadGrid.vue:657-666`（适配器读）：`rowCount = max(0, live().getRowCount() - 1)`，`colCount` 优先字段数，否则 `getColumnCount()`；`header(col) = live().getValue(0,col)`；`getCell(row,col) = live().getValue(row+1,col)`；`getArray(row,col,rows,cols) = live().getArray(row+1,col,rows,cols)`。
- `frontend/src/components/SpreadGrid.vue:667-758`（适配器批量写）：按列分桶、列内按 row 排序并合并连续行为一段；每段 `sheet.setArray(first.row + 1, col, run.map(item => [item.value]))`（:718），整过程 `suspendPaint()`/`resumePaint()`（:697/:745）；越界/引擎失活等返回 `{applied, error}` 而不抛出（契约见 `sheet-tools.ts:52-58`）。
- `frontend/src/components/SpreadGrid.vue:766-817`：`markCells`/`clearMarks` 仅对 `sheet.getCell(row+1, col).backColor(...)` 做屏幕底色读写，使用 `markedCells` 账本；注释明确不写 cell style、不调 `conditionalFormats`。

## 5. 数据验证（Data Validation）

### 5.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/datavalidate
- 标题：`Data Validation | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “SpreadJS lets you set up validation rules to ensure data integrity—restricting invalid inputs while guiding users with clear options.”
  - “When editing a cell with list data validation, a drop-down menu pops up automatically… As you type, the list filters in real time, matching your input as a prefix (case doesn’t matter).”
  - “You can disable the in-cell drop-down by setting dataValidator.inCellDropdown() to false… This feature is only compatible with text-based cell types.”
  - “The createDateValidator method can be used to validate specific date criteria for a cell.”
  - “The createFormulaValidator method can be used to validate the formula entered in a cell.”
  - “The createFormulaListValidator method can be used to validate the list of formulas in the spreadsheet.”
  - “The createListValidator method creates a validator based on a list.”
  - “The createNumberValidator method can be used to validate the number entered in a cell.”
  - “The createTextLengthValidator method can be used to validate the length of the text entered in a cell.”
  - `spread.options.highlightInvalidData = true;` 启用无效高亮；`activeSheet.setDataValidator(1, 1, 1, 1, dv, GC.Spread.Sheets.SheetArea.viewport)` 示例。
  - “The ValidationError event occurs when the applied cell value is invalid.”
- 版本匹配：本地 17.1.5 `.d.ts` 存在 `createDateValidator`（:37196）、`createFormulaListValidator`（:37217）、`createListValidator`（:37251）、`createNumberValidator`（:37270），`CellRange.validator`（:17877），`Worksheet.setDataValidator/getDataValidator`（:25908/:24721）。

### 5.2 项目实际用法

- `frontend/src/utils/excel.ts:372-417`（`buildValidator`）：
  - ENUM：`DataValidation.createListValidator(list.join(','))`，`inputTitle('请选择')`、`inputMessage(...)`（:380-388）；
  - BOOLEAN：`DataValidation.createFormulaListValidator('"true,false"')`（:391）；
  - NUMBER：`DataValidation.createNumberValidator(ComparisonOperators.between, -1e15, 1e15, false)`（:397）；
  - DATE：`DataValidation.createDateValidator(ComparisonOperators.between, new Date(2000,0,1), new Date(2099,11,31))`（:401-405）；
  - 统一设置 `errorTitle('取值不合法')`、`errorMessage(...)`、`showErrorMessage(true)`（:411-415）；未调用 `showInputMessage`（项目源码未见该调用）。
- 逐字段 try/catch 包裹于 `applyColumnField`（:317-328），失败 `logCaughtError`；校验器通过 `columnCell.validator(validator)` 挂到 `row=-1` 的整列单元格（:308、:323-325）。
- 另有纯 JS 本地校验器 `validateRows`（`utils/excel.ts:215-259`，检查 REQUIRED/NUMBER/DATE/ENUM/BOOLEAN/DUPLICATE_KEY），由 `SpreadGrid.validateLocal`（:523-526）在保存前调用（`ExcelEditorView.saveCurrent` 行 740-758 先执行 `validateLocal`）。

## 6. 批量操作、性能与大数据

### 6.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/BestPractices/SettingLargeAmountsofData
- 标题：`Set Large Amounts of Data | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “You can insert large amounts of data using the setArray method instead of the setValue method to achieve optimized performance.”
  - “When you're dealing with spreadsheets having bulk data, using the setArray method improves the overall performance of the spreadsheet (as compared to the setValue method), both in terms of memory footprint and efficiency.”
  - 示例：`sheet.setArray(0, 0, dataArray, false);`；`sheet.setArray(5, 2, formulaArray, true);`（第二参数 `setFormula=true` 设置公式）。
- 版本匹配：本地 17.1.5 `setArray(row, column, array, setFormula?)`（:25729）与官方一致。

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/BestPractices/UsingsuspendPaintandresumePaint
- 标题：`suspendPaint and resumePaint | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “Each time a change is incorporated in the worksheet, SpreadJS automatically refreshes itself.”
  - “When a user plans to integrate a lot of changes concurrently, it reduces the performance significantly because SpreadJS is painted repeatedly. Therefore, it is recommended to use the suspendPaint method and the resumePaint method.”
  - “The suspendPaint method allows users to stop the repaint process while the modifications are being done… Spread will now paint only once after all the changes have been done.”
  - 示例同时使用 `spread.suspendPaint(); spread.suspendEvent(); ... spread.resumeEvent(); spread.resumePaint();`
- 版本匹配：本地 17.1.5 `.d.ts` 有 `Workbook.suspendPaint/resumePaint`（:23497/:23369）与 `Worksheet.suspendPaint/resumePaint`（:26377/:25588）。

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/workbook/clipboard
- 标题：`Clipboard Operations | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “The user can cut, copy, and paste data in the widget.”
  - “The active cell becomes the first cell of the target range when pasting.”
  - “The target range size may be adjusted to the source range size when copying and pasting.”
  - “Multiple ranges can be copied and pasted to a single block of cells if they have the same number of rows or columns.”
  - 示例通过 `spread.commandManager().execute({ cmd: "clipboardPaste", ... })` 执行剪切/粘贴；`ClipboardPasting` 事件可通过 `args.cancel = true` 取消粘贴。
- 版本匹配：官方当前文档；项目目标文件未检出 `commandManager` / `clipboardPaste` 调用（见 §10 检索结果）。

### 6.2 项目实际用法

- `frontend/src/utils/sheet-tools.ts:10-15,44`：批量写单位 `SheetCellUpdate {row, col, value}`，说明“一条 = 一次 suspendPaint 内的批量落值”；接口注释强调“读写都走 array 版本（批量），逐格 getValue/setValue 在数千行上会卡主线程”。
- `frontend/src/components/SpreadGrid.vue:194-198`：`markedCells` 账本注释：“清标记只扫这一份，不扫全表 —— 3 万行应用后 clearMarks 若逐格 getCell 会把主线程卡住；这与写路径‘批量 setArray’的取舍同源。”
- `frontend/src/components/SpreadGrid.vue:697-745`：`writeCells` 使用 `sheet.suspendPaint()` → 按列分段 `setArray` → `resumePaint()`；只对真正落笔的 `applied` 计数并一次性 `emit('data-changed','ai')`（:752-755）。
- `frontend/src/components/SpreadGrid.vue:420-436`：`setRows` 是在 `suspendPaint/resumePaint` 包裹下按字段列嵌套 `sheet.setValue(...)`（非 `setArray`）。
- `frontend/src/utils/excel.ts:360-369` / `425-435`：列初始化与数据行写入均用 `suspendPaint/resumePaint`；`DEFAULT_SHEET_ROWS = 200`（:31）。
- 项目无性能压测/大数据 benchmark 证据（本次只读代码，未执行浏览器或性能测试）。

## 7. 公式与跨 sheet 引用

### 7.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas
- 标题：`Set Formulas | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “In SpreadJS, you can set formulas in cells by using the **setFormula** method of the Worksheet class.”
  - “You can reference other sheets in a formula.”
  - 跨 sheet 示例：`sheet.setFormula(3,1,"=Average('Math - Grade 5'!C5:G5)");`、`sheet.setFormula(4,1, "=Sum('Math - Grade 5'!C5:G5)");`
  - 示例中使用 `spread.suspendPaint(); spread.fromJSON(template); ... spread.resumePaint();`
- 版本匹配：本地 17.1.5 `.d.ts` 有 `Worksheet.setFormula`（:25974）、`getFormula`（:24823），并有跨 sheet 示例注释（:22711-22715：`spread.sheets[0].setFormula(1,0,"=Sheet2!A1")`）。

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells
- 标题：`Work with Cells | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：`formula()`/`setFormula()` 设置，`hasFormula(1,1)` 检查，`getFormula(1,1,SheetArea.viewport)` 获取；清除公式两种方式（`clear` 清公式+结果，`setFormula(..., null)` 仅移除公式保留上次结果）；“Setting a new value in a formula-containing cell requires clearing the formula first.”
- 版本匹配：本地 17.1.5 `.d.ts` 有 `getFormula`/`setFormula`；`Worksheet.hasFormula` 未在本次本地 grep 单独核对签名（官方网页有示例）。

### 7.2 项目实际用法

- 在 `frontend/src/views/ExcelEditorView.vue`、`frontend/src/components/SpreadGrid.vue`、`frontend/src/utils/excel.ts`、`frontend/src/utils/sheet-tools.ts` 中检索 `setFormula|getFormula|hasFormula` 为 0 命中。
- `frontend/src/utils/excel.ts:453-505`（`readRows`）只读取 `getValue` 值，不读取公式；`utils/excel.ts:535-550` 自写 OOXML 只写 `cell value`（数值 cell `<v>`、共享字符串），注释明确“无边框/样式”，未写公式 XML/F 节点。`buildValidator` 中的 `createFormulaListValidator` 是数据验证公式列表，不是单元格公式。

## 8. 事件与撤销/重做

### 8.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/scevents
- 标题：`Events | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “All events are defined in the GC.Spread.Sheets.Events class and can be bound to either a Workbook or a Worksheet, depending on the scope of the operation.”
  - “Workbook events are triggered by operations that affect the workbook as a whole, such as: Active sheet changes, Clipboard operations, Table structural updates, Collaboration workflows, Calculation progress, Permission changes.”
  - “Worksheet events are triggered by interactions within a specific sheet, including: Cell interaction and selection, Editing lifecycle, Value and range changes, Row and column operations…”
  - “Use the bind method to register an event handler and unbind (or unbindAll) to remove it.”
  - 事件参数统一模式含 “State indicators — `action`, `isUndo`” 与 “Control flag — `cancel`”；Changing/Ending 可取消，Changed/Ended 不可取消。
  - 使用建议：“Avoid heavy processing inside frequently triggered events (such as selection or scrolling).” “Remove handlers when disposing or recreating sheets to prevent unintended behavior.”
- 版本匹配：本地 17.1.5 `.d.ts` 有 `Events` 类（:18272）及 `ActiveSheetChanged`（:18293）、`CellChanged`（:18402）、`RangeChanged`（:19317）、`SelectionChanged`（:19841）；`Worksheet.bind/unbind/unbindAll` 声明存在。

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Events
- 标题：`Events | JavaScript Spreadsheet | SpreadJS`
- 结果：成功（正文超 50k，完整缓存 119,062 字符）
- 关键原文：
  - `ActiveSheetChanged`：“Occurs when the user has changed the active sheet.” 参数 oldSheet/newSheet；
  - `ActiveSheetChanging`：“Occurs when the user is changing the active sheet.” 参数含 `cancel`；示例 `args.cancel = true` 阻止 sheet 切换；
  - `CellChanged`：“Occurs when a change is made to a cell in this sheet that may require the cell to be repainted.” 参数含 `isUndo`；
  - `RangeChanged`：“Occurs when the cell range has changed.” 参数含 `isUndo`；
  - `RowChanged`：“Occurs when a change is made to a row or range of rows…” 参数含 `isUndo`；
  - `SelectionChanged`：“Occurs when the selection of cells on the sheet has changed.”；
  - `ValidationError`：“Occurs when the applied cell value is invalid.”
- 版本匹配：本地 17.1.5 `.d.ts` 事件接口 `IRangeChangedEventArgs`（:13537）包含 `action: RangeChangedAction`；`ICellChangedEventArgs`（:12639）、`ISelectionChangedEventArgs`（:13649）、`IActiveSheetChangedEventArgs`（:12545）存在。

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/worksheet/undo
- 标题：`Undo and Redo | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “You can use Ctrl + Z to undo an action in the widget. You can then use Ctrl + Y to redo the action you canceled.”
  - 可撤销类型包括文本编辑、拖拽行列、Ctrl+V 粘贴、通过 `Commands` 类执行动作等；不可撤销包括排序/筛选下拉、选择范围、导航、滚动等。
  - “You can prevent or allow the undo action in code with the **options.allowUndo** property.”
  - “After setting the allowUndo property to true, you can undo or redo an action by using the startTransaction method, undoTransaction and the endTransaction methods.”
  - 不可撤销项包括：“Invoking the Workbook fromJSON method or the Worksheet fromJSON method in the CommandManager execute class method.” 以及 “Invoking the UndoManager Undo and Redo class methods in the CommandManager execute class method.”
  - “The maxSize method in undoManager class can be used to do the same [limit undo/redo stack size]. This helps in increasing the application performance by reducing memory consumption.”
  - `getUndoStack` / `getRedoStack` 可获取撤销/重做栈。
- 版本匹配：本地 17.1.5 `.d.ts` 有 `Workbook.undoManager(): GC.Spread.Commands.UndoManager`（:23558），`Workbook` 构造选项含 `allowUndo`（:22404 附近）。

### 8.2 项目实际用法

- `frontend/src/components/SpreadGrid.vue:264-289`（`bindSheetEvents` / `rebindActiveSheetEvents`）：对当前活动 sheet 绑定 `Events.CellChanged`、`Events.RangeChanged`、`Events.RowChanged`（三者共用 `onChanged`，`restoring` 为 true 时不发事件；否则 `sheetContentVersion += 1` 并 `emit('data-changed','user')`）与 `Events.SelectionChanged`（`restoring` 为 true 时不发，否则 `emit('selection-changed', selectionOf(sheet.getSelections()))`）。
- `frontend/src/components/SpreadGrid.vue:460,480-490`：`fromJSON`/`loadFromXlsx` 后由 `ExcelEditorView.vue:391/480/880` 调用 `grid.rebindActiveSheetEvents()` 重新绑定活动 sheet 事件；注释说明 `fromJSON` 重建工作表集，旧实例被丢弃（:553-555、:608-610）。
- 项目目标文件未检出 `undoManager`、`commandManager`、`allowUndo`、`suspendEvent` 调用（grep 0 命中）；`SpreadGrid` 的 `suspendPaint/resumePaint` 只用于批量绘制开关，非事件暂停。

## 9. 只读/权限保护

### 9.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/worksheet/celllock
- 标题：`Protect Worksheet and Lock Cells | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “SpreadJS allows you to protect a worksheet that locks all cells and prevents other users from changing, moving, or deleting the data. However, you can still copy the data from locked cells.”
  - “The **isProtected** option can be set to true to protect a worksheet and the locked method can be used to lock or unlock the cells.”
  - 示例：`sheet.getCell(1,1, GC.Spread.Sheets.SheetArea.viewport).locked(false); … sheet.options.isProtected = true;`
  - “The **options.protectionOptions** property can be used to specify the areas which can be changed. These areas can include resizing, dragging, inserting, or deleting rows or columns, and so on.”
  - 保护选项表包含 `allowDragInsertRows`、`allowInsertRows`、`allowDeleteRows`、`allowSelectLockedCells`、`allowSelectUnlockedCells`、`allowSort`、`allowFilter`、`allowEditObjects`、`allowResizeRows`、`allowResizeColumns`、`allowOutlineRows`、`allowUsePivotTable` 等。
  - “Note: The protection options: allowInsertRows, allowInsertColumns, allowDeleteRows, and allowDeleteColumns are available only when you are performing an operation on the user interface…”
  - 密码：`activeSheet.protect(password)` 会自动把 `isProtected` 设为 true；`hasPassword()` / `unprotect(password)`；隐藏公式：`style.hidden` 或 `CellRange.hidden`。
  - **Limitations** 中说明 TableSheet/GanttSheet/ReportSheet 不支持 hidden attributes；hidden 不影响通过 API 访问的公式。
  - PivotTable 保护说明：“Protection of PivotTables applies to **UI-level actions only**. API-based modifications (made programmatically through code) remain unrestricted.”
- 版本匹配：本地 17.1.5 `.d.ts` 有 `options.isProtected: boolean`（:14416）、`options.protectionOptions: GC.Spread.Sheets.IProtectionOptions`（:14420）、`locked(value?: boolean): any`（:17615）。

### 9.2 项目实际用法

- `frontend/src/components/SpreadGrid.vue:64-79`：props `readOnly` 默认 `false`，另有 `defCode`、`sheetName`。
- `frontend/src/components/SpreadGrid.vue:375-384`：`applyReadOnly()` 仅做 `sheet.options.isProtected = props.readOnly`；`watch(() => props.readOnly, applyReadOnly)` 在只读态场内翻转时重新设置；`initEngine` 行 328、`applyLoad` 行 414、`loadFromJson` 行 469 均调用 `applyReadOnly()`。
- 项目目标文件未检出 `protectionOptions`、`locked(`、`protect(`、`unprotect(`、`hasPassword` 调用（grep 0 命中）。
- `frontend/src/views/ExcelEditorView.vue:281-283,318-323,329-333`：`isReviewLocked` 由 `task.reviewStatus === 'PENDING_REVIEW' || 'APPROVED'` 计算；`gridReadOnly` 为 `saving || switching || loading || uploading || isReviewLocked || activeDefCode === '' || uploadState 不在 ready/draft || activeUploadReadError !== ''`；`isUploadDisabled` 包含 `isReviewLocked`；上传/保存入口另有 `isReviewLocked` 早退（:687-691、:930-933）。
- `frontend/src/views/ExportWizardView.vue:103-107`：`<SpreadGrid ... :read-only="isReadOnly" ...>`。

## 10. Excel IO / 文件导入导出

### 10.1 官方来源

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/excelimpexp/excelclient
- 标题：`Excel Import and Export | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “You can import an Excel file (.xlsx, .xltx, .xlsm, .xltm) to JSON and export a JSON object to Excel using the import and export methods on the client side.”
  - “You must include `<!DOCTYPE html>` to view the widget properly and the reference file `gc.spread.sheets.io.x.x.x.min.js` to import and export Excel files.”
  - 客户端示例：`spread.import(file, success, error, { fileType: GC.Spread.Sheets.FileType.excel })`、`spread.export(blobCallback, error, { fileType: GC.Spread.Sheets.FileType.excel })`；SJS 示例 `spread.open(excelFile, ...)`、`spread.save(sjs, ...)`。
  - “With .SJS format, the imported file can significantly improve the load time and memory usage when working with very large Excel files. It will also reduce the file size significantly when resaving.”
  - 特性表列出 workbook/sheets/worksheet/cellInfo/validation/protected sheet/merged cells/freeze/conditional format/picture/table/filter 等导入导出支持标记（√/X）。
  - 宏：`.xlsm/.xltm` 可无损导入导出，但 “Macros are stripped when exporting to .xlsx or SpreadJS-native formats (.sjs, .ssjson).” “Macros cannot be viewed, edited, or executed within SpreadJS.”
  - 加密：import/export 可传 `password` 选项；无效密码触发 `errorCode`。
- 版本匹配：官方当前文档；本地 17.1.5 项目包有 `spread-excelio` 17.1.5 与 `spread-sheets` 17.1.5。

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/features/spreadjs-file-format
- 标题：`SpreadJS File Format | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “SpreadJS allows users to open and save large files in minimum time and export or import in different file formats like Excel (XLSX, XLTX, XLSM, XLTM), CSV, SSJSON (older SpreadJS format), and SJS (new faster SpreadJS format).”
  - “The new SJS format significantly improves the load time and memory usage when working with very large Excel files…”
  - “To perform file operations such as open, save, import and export in different formats, SpreadJS provides the **gc.spread.sheets.io.xxx.js** plugin.”
  - “**Note:** As of v16.0.0, the `gc.spread.sheets.excelIo.xxx.js` module has been deprecated and replaced by the enhanced `gc.spread.sheets.io.xxx.js` plugin.”
  - Workbook methods 表：`open`（Loads a SpreadJS file）、`save`（Saves the SpreadJS file）、`export`（Exports…）、`import`（Imports…）。
  - open options 包括 `includeStyles/includeFormulas/fullRecalc/dynamicReferences/calcOnDemand/incrementalCalculation/includeUnusedStyles/openMode/progress`；save options 包括 `includeBindingSource/includeStyles/includeFormulas/saveAsView/includeAutoMergedCells/includeCalcModelCache/includeUnusedNames/includeEmptyRegionCells/saveR1C1Formula`。
- 版本匹配/不匹配：官方当前文档明确“As of v16.0.0, `gc.spread.sheets.excelIo.xxx.js` module has been deprecated and replaced by `gc.spread.sheets.io.xxx.js`”；项目依赖实际为 `@grapecity/spread-excelio 17.1.5`，`utils/spreadjs.ts:71-85` 动态加载 `@grapecity/spread-excelio`，`utils/excel.ts:732-741` 使用 `new excelIoModule.IO().open(blob, ...)`。官方 npm 包页面（https://www.npmjs.com/package/@grapecity/spread-excelio ，2026-12-21 抓取）显示该包最新 `18.1.4`，README 称 “Extends SpreadJS with client-side Excel import and export: XLSX to SpreadJS JSON, and SpreadJS JSON to XLSX.”（该页未展示 17.1.5 专门版本页）。

- 日期：2026-12-21
- URL：https://www.npmjs.com/package/@grapecity/spread-sheets/v/17.1.5
- 标题：`@grapecity/spread-sheets`（npm 包页面，URL 含 `/v/17.1.5`）
- 结果：部分成功（FetchURL 返回包 README 通用介绍与安装/文档链接，未返回 17.1.5 版本元数据明细）
- 关键原文：“A Complete JavaScript Spreadsheet for Enterprise Apps.”；“npm install @grapecity/spread-sheets”；“powerful formula engine (450+ functions), PivotTables, charting, slicers, sparklines, conditional formatting, tables, international localization, printing, sorting, filtering, drag-fill, grouping, undo/redo, data validation, input controls, native Excel input and output”。
- 版本匹配：npm 页面未提供 17.1.5 专属 API 快照；17.1.5 版本事实以项目 `package.json` / `yarn.lock` / 本地 `node_modules` 为准。

- 日期：2026-12-21
- URL：https://www.npmjs.com/package/@grapecity/spread-excelio
- 标题：`@grapecity/spread-excelio`（npm 包页面）
- 结果：成功（显示当前 npm 最新版本 `18.1.4`，README 说明其为 SpreadJS 客户端 Excel IO 插件）
- 关键原文：“SpreadJS Client-Side Excel IO”；“The Client-side Excel IO package is one of the plug-ins for GrapeCity SpreadJS.”；“Extends SpreadJS with client-side Excel import and export: XLSX to SpreadJS JSON, and SpreadJS JSON to XLSX.”；“npm install @grapecity/spread-excelio”。
- 版本匹配/不匹配：npm 页面当前显示 `18.1.4`；项目实际依赖与本地安装为 `17.1.5`（`package.json`/`yarn.lock`/`node_modules`）。

### 10.2 项目实际用法

- `frontend/src/utils/spreadjs.ts:47-69`：`loadSpreadCore()` 动态 `import('@grapecity/spread-sheets')`，再 `import('@grapecity/spread-sheets-resources-zh')`、导入 CSS，随后 `GC.Spread.Common.CultureManager.culture('zh-cn')`，若 `import.meta.env.VITE_SPREADJS_KEY` 则设置 `GC.Spread.Sheets.LicenseKey`；失败不缓存 promise。
- `frontend/src/utils/spreadjs.ts:72-85`：`loadSpreadExcelIO()` 先 `await loadSpreadCore()` 再动态 `import('@grapecity/spread-excelio')`，取 `default ?? namespace`；注释说明 UMD 工厂在模块求值瞬间读取全局 `GC`，必须在 core 后加载。
- `frontend/src/utils/excel.ts:732-742`：`blobToWorkbookJson(blob)` 用 `new excelIoModule.IO()` 的 `open(blob, success, error)`（对应本地 17.1.5 `dist/gc.spread.excelio.d.ts:53` 的 `open(file: Blob, successCallBack: Function, errorCallBack?: Function, options?: OpenOptions): void`）；`utils/excel.ts` 中未调用 `excelIo.save`（grep 未见 `excelIo.save`；本地 d.ts 存在 `save(json, success, error?, options?)`，:84）。
- `frontend/src/utils/excel.ts:535-574`：`buildRowsXlsxBlob` 注释称评估版 ExcelIO 在 `save()` 时会向工作簿首位插入可见 “Evaluation Version” 水印表，导致后端 `ExcelReader#findDataSheet` 把水印表当数据表；因此该路径自写 OOXML（`[Content_Types].xml`、`_rels/.rels`、`xl/workbook.xml`、`xl/_rels/workbook.xml.rels`、`xl/styles.xml`、`xl/sharedStrings.xml`、`xl/worksheets/sheet*.xml`）并用 JSZip 生成 xlsx Blob。
- `frontend/src/utils/excel.ts:551-575`：`buildRowsXlsxBlob` 生成三个 sheet：数据表（第 0 行表头，第 1 行起数据）、`_dict` 隐藏表（ENUM 字段列）、`_meta` 隐藏表（`def_code` 与字段标签/编码映射）。
- `frontend/src/components/SpreadGrid.vue:480-493`：`loadFromXlsx` 通过 `blobToWorkbookJson(blob)` → `loadFromJson(json, fieldDefs)` → `readRows(...).missingHeaders` 载入 xlsx；`:516-521` `toXlsxBlob` 通过 `buildRowsXlsxBlob` 导出 xlsx。
- `frontend/src/views/ExcelEditorView.vue:353-408,410-499`：模板下载/加载与上传下载读回走 `definitionsApi.downloadTemplate` / `tasksApi.downloadUploadFile` → `grid.loadFromXlsx` → `grid.rebindActiveSheetEvents`；`:740-795` 保存顺序 `grid.validateLocal()` → `grid.toXlsxBlob()` → `tasksApi.uploadFile`（draft）或 `tasksApi.saveUploadFile`（ready）；`:929-999` 上传本地 `.xlsx` 后 `readBackUploadedFile` 重新 `loadFromXlsx`。

## 11. 发布说明与失败项记录

### 11.1 官方发布说明

- 日期：2026-12-21
- URL：https://developer.mescius.com/spreadjs/docs/rnotes/release-notes-for-version-1710
- 标题：`Release Notes for Version 17.1.0 | JavaScript Spreadsheet | SpreadJS`
- 结果：成功
- 关键原文：
  - “SpreadJS now can save the r1c1 style formula in the JSON or SJS file for better export performance.”
  - “SpreadJS now supports incremental calculation that divides the entire calculation into segments during execution when the calculation task is huge.”
  - “Added support to hide formula cells in a protected sheet.”
  - “Added support to set different x-axis values for each data series in a scatter/bubble chart.”
  - Resolved Issues 包含 “The data validator's inputMessage() method with a line break code now displays correctly when importing an Excel file using the SheetsIO module.”、“No error occurred while exporting Excel files.”、“Resolved the inconsistency issue between SpreadJS and Excel when setting null values for charts.” 等。
- 版本匹配：与项目 `17.1.5` 同属 17.1.x；官方 Release Notes 目录检索显示 `Release Notes for Version 17.1.0` / `17.0.0`，本次未检索到独立 `17.1.5` 页面。

### 11.2 失败/受限检索项

| 类型 | 目标/查询 | 实际结果 |
| --- | --- | --- |
| FetchURL 失败 | `https://developer.mescius.com/spreadjs/docs/v17/excelimpexp/json` | 返回一段 JSON 标签/链接数组（非文档正文），无法作为 v17 版本文档证据；未找到可用的 `/docs/v17/...` 官方文档快照 |
| FetchURL 失败 | `https://registry.npmjs.org/@grapecity%2Fspread-sheets/17.1.5`、`.../spread-excelio/17.1.5` | 网络/内容提取失败（页面可能需 JS 或不可用），未取得该 URL 的 17.1.5 元数据 |
| FetchURL 内容受限 | `https://developer.mescius.com/spreadjs/docs/rnotes` | 仅返回页脚版权文本，未取得版本列表正文 |
| FetchURL 内容受限 | `https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets` | 返回正文中包含 `kimi-web-img` 图片代理 URL（图片未作为内容核验）；文本已获取 |
| WebSearch 无结果 | 多次 `site:developer.mescius.com/spreadjs/docs ...`（含 `addSheet`、`ExcelIO`、`clipboard copy paste` 等组合） | 返回 `No search results found.` 或未命中目标页面 |
| 版本快照缺失 | 官方 17.1.5 专属发布说明/API 快照 | 未检索到独立 17.1.5 页面；官方文档页为当前/草稿版本（部分含 `since 18.1.0` 的 `collaboration` 属性、`/v20/` 路径），17.1.5 精确签名改由项目本地 `node_modules` 类型声明交叉核对 |
| 运行验证 | 真实浏览器 SpreadJS 渲染、ExcelIO 文件解析、CDN 加载、服务/DB | 未执行（本任务只读调研，未启动服务或浏览器） |

## 12. 项目源码使用面汇总（事实/API 映射）

| 主题 | 项目文件与行号 | 实际 SpreadJS/sheet-tools API |
| --- | --- | --- |
| 懒加载与运行配置 | `utils/spreadjs.ts:47-85` | 动态 import 核心/中文资源/CSS；`CultureManager.culture('zh-cn')`；`LicenseKey`；`@grapecity/spread-excelio` 延后加载 |
| Workbook 创建与销毁 | `SpreadGrid.vue:324,361`；`excel.ts:515-520,524` | `new GC.Spread.Sheets.Workbook(host)` / `new Workbook(host, {sheetCount:1})`；`destroy()` |
| 多 sheet | `excel.ts:780-789,814-823`；`SpreadGrid.vue:619-627` | `new Worksheet`、`addSheet(getSheetCount(), meta)`、`meta.visible(false)`、`getSheetCount`、`getSheet`、`getActiveSheet`、`getSheet(0)`；未使用 `setActiveSheet/Index`、`removeSheet` |
| JSON 导入导出 | `SpreadGrid.vue:447-473,505-508`；`excel.ts:791` | `workbook.fromJSON(json)`（未等待 Promise）；`JSON.stringify(workbook.toJSON())` |
| xlsx 导入（读） | `excel.ts:732-742`；`SpreadGrid.vue:480-493` | `new GC.Spread.Excel.IO().open(blob, success, error)` → JSON → `fromJSON` → `readRows` |
| xlsx 导出（写） | `excel.ts:535-574`；`SpreadGrid.vue:516-521` | 自写 OOXML + JSZip (`buildRowsXlsxBlob`)，未调用 `ExcelIO.save` |
| 单元格读写 | `excel.ts:307-341,420-436,454-505`；`SpreadGrid.vue:659-666,718` | `setColumnWidth`、`getCell(-1,...)`、`getCell(0,...)`、`setValue`、`getValue`、`getArray`、`setArray`、`getRowCount`、`getColumnCount`、`setRowCount`、`setColumnCount`、`formatter`、`backColor`、`suspendPaint`/`resumePaint` |
| 数据验证 | `excel.ts:317-328,372-417` | `DataValidation.createListValidator`、`createFormulaListValidator`、`createNumberValidator`、`createDateValidator`；`CellRange.validator`；`showErrorMessage` |
| 批量/性能/屏幕标记 | `SpreadGrid.vue:194-198,697-758,766-817`；`sheet-tools.ts:44,46-86` | `setArray` + `suspendPaint/resumePaint`；`getCell(...).backColor`；`markedCells` 账本 |
| 公式/跨 sheet | 本次目标源码 grep `setFormula|getFormula|hasFormula` 为 0 | 未使用公式 API；`buildRowsXlsxBlob` 仅写值 |
| 事件 | `SpreadGrid.vue:264-289,283-288`；`ExcelEditorView.vue:391,480,880` | `sheet.bind(Events.CellChanged/RangeChanged/RowChanged/SelectionChanged)`；`getActiveSheet()`；`getSelections()`；`rebindActiveSheetEvents` |
| 撤销/重做 | 目标源码 grep `undoManager|commandManager|allowUndo` 为 0 | 未使用 SpreadJS 撤销/命令栈 |
| 只读/权限 | `SpreadGrid.vue:375-384`；`ExcelEditorView.vue:281-283,318-323`；`ExportWizardView.vue:103-107` | `sheet.options.isProtected = props.readOnly`；`isReviewLocked`/`gridReadOnly` 页面态控制；未使用 `locked()`、`protectionOptions`、`protect/unprotect` |
| 预览/实例身份 | `SpreadGrid.vue:532-541,560-588,612-633,759-763` | `getSelections`、`getActiveSheet`、`getSheetCount/getSheet` 判断实例存活；`instanceId/loadGeneration/contentVersion` 自维护 |

## 13. 本次未执行/限制

- 仅静态只读调研与官方 WebSearch/FetchURL；未运行项目测试、编译、浏览器、真实 SpreadJS 实例、ExcelIO 解析/导出、服务或真实模型。
- 官方网页为当前/草稿版本而非 17.1.5 版本化快照；17.1.5 具体签名以本地 `frontend/node_modules/@grapecity/*` 实际安装包类型声明核对，未验证运行时行为。
- 报告不提出实现方案、不修改仓库、不形成决策。
