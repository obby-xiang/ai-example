# RAW-EDITOR-UX — 非 AI 主流在线 Excel 编辑交互官方资料调研（原始证据）

- 调研日期：`2026-12-21`（Asia/Shanghai）
- 目标读者：主控 agent / 后续整理者
- 文档性质：**只记录事实、官方原文、来源与 SpreadJS 组件 API 映射；不形成方案、不提出建议、不做能力评估、不比较优劣。**
- 报告路径：`docs/research/ai-excel-interaction-2026-12-22/raw-editor-ux.md`
- 同目录既有文件：`RAW-SPREADJS.md`、`RAW-MICROSOFT-GOOGLE.md`、`RAW-ONLYOFFICE-OPENSOURCE.md`、`RAW-AI-UX-PRIVACY.md`（本次未修改、未覆盖）

## 0. 身份自证、范围与只读边界

### 0.1 身份自证（实际输出）

已先执行规定的 Node 身份自证，实际返回：

```json
{"agentId":"agent-335","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-335","usageModel":"DeepSeek/deepseek-flash","usageTime":1797866218253}
```

- `agentId`：`agent-335`
- 模型：`DeepSeek/deepseek-flash`

### 0.2 只读边界

- 未修改仓库内任何文件。
- 未执行 `git commit`、`git push`、`git reset` 等操作。
- 未派发任何子 agent。
- 只读参考基线仓库：`本仓`
  - 前序只读检查记录：`HEAD = origin/main = a8511897ca4e0002960c1387bed6969481be795d`，任务开始时工作区干净。
- 唯一写入：本报告（位于仓库外 `仓外/ai-excel-interaction-spec/`）。
- 未进行浏览器真实 UI 操作、未连接真实在线表格服务、未做任何性能实测。

### 0.3 调研对象（限定为四者）

1. MESCIUS SpreadJS 17.1.5 官方用户指南 / API 文档
2. Microsoft Excel for the web 官方支持文档（含部分通用 Excel Support 页面）
3. Google Sheets 官方支持文档
4. ONLYOFFICE 官方 Help Center（Spreadsheet Editor）

## 1. 方法与证据分级

### 1.1 方法

- 使用 `WebSearch` 定位官方页面，使用 `FetchURL` 抓取页面正文。
- SpreadJS 17.1.5 版本精确签名仅通过既有本地只读资料交叉核对：`frontend/node_modules/@grapecity/*` 的 `.d.ts` 与 `frontend/package.json` / `frontend/yarn.lock`。本报告不对未核对的方法签名作版本化断言。
- 所有抓取日期均为 `2026-12-21`。
- 记录内容：官方标题、URL、抓取结果、页面原文或原文要点、适用版本/平台限制。
- 无法抓取、HTTP 404、仅搜索命中未取正文、以及“通用 Excel 而非 Excel for web 专属”的页面，均在下文与第 4 节明确标注。

### 1.2 证据等级标记（仅用于本报告）

- `[抓取成功]`：`FetchURL` 实际返回了可读正文。
- `[部分]`：页面抓取到但正文不完整，或页面仅动态导航。
- `[仅搜索命中]`：只在 `WebSearch` 结果中见到标题/摘要，未抓取到完整正文。
- `[失败]`：HTTP 404、工具错误或未找到官方页面。
- `[API/项目只读]`：来自官方 API 页或基线仓库只读调用事实，而非对应专题用户指南正文。

### 1.3 SpreadJS 版本的限定

- 官方用户指南 URL 为当前最新无版本号路径（如 `https://developer.mescius.com/spreadjs/docs/features/...`），部分页面顶部显示 `(Showing Draft Content)`，并非 17.1.5 版本化快照。
- `https://developer.mescius.com/spreadjs/docs/v17/...` 形式的版本化路径在前序核对中返回的是非文档内容（JSON 标签数组），本次不再将其作为有效来源。
- 项目基线本地依赖事实：
  - `frontend/package.json:18-20`：`@grapecity/spread-excelio`、`@grapecity/spread-sheets`、`@grapecity/spread-sheets-resources-zh` 均为 `17.1.5`。
  - `frontend/yarn.lock:345-361` 记录同版本。
  - 本地安装目录 `frontend/node_modules/@grapecity/*` 版本为 `17.1.5`。
  - 17.1.5 `Workbook.fromJSON` 类型声明位于本地 `.d.ts:22930`，返回 `Promise<any>`；`ExcelIO.open` 声明为 `open(file: Blob, successCallBack: Function, errorCallBack?: Function, options?: OpenOptions): void`。
- 因此：本报告中的 SpreadJS 用户指南原文用于说明官方当前文档行为；其与 17.1.5 的精确 API 签名对应关系，以本地 17.1.5 `.d.ts` 核对到的部分为准。

## 2. 按重点话题的官方事实

### 2.1 多 Sheet 标签与导航

#### 2.1.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets
- 标题：`Work with Worksheets | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `You can add a worksheet to workbook by using the Workbook.addSheet method.`
  - `You can remove a worksheet from workbook by using the Workbook.removeSheet method.`
  - `You can set the number of sheets to add in a workbook by using the Workbook.setSheetCount method.`
  - `An error is thrown when using duplicate names or special characters in worksheet names within a workbook.`
  - `The copied sheet looks exactly the same as the original sheet. It modifies the relevant current sheet references in the content and retains references to other sheets.`
  - `The Worksheet.visible class method can be used to set the visibility status of worksheets in runtime.`
  - `SheetTabVisible.veryHidden ... a sheet cannot be set to visible through the UI`
  - veryHidden 状态下列出的限制：不能设为活动工作表、不能选择、查找替换不可检索、GoTo 不影响、超链接不可引用、不能打印。
- 相关 API（同页 / Workbook API 页）：
  - `Workbook.addSheet`、`removeSheet`、`setSheetCount`、`getSheet`、`getSheetCount`、`changeSheetIndex`、`Worksheet.name`、`Worksheet.visible`
  - `Workbook.setActiveSheet(name)`（名称大小写敏感且仅可切到可见表）、`setActiveSheetIndex(value)`、`getActiveSheet`、`getActiveSheetIndex`
  - 事件：`Events.ActiveSheetChanging`（可取消）、`Events.ActiveSheetChanged`（`oldSheet` / `newSheet`）
- 补充来源：`GC.Spread.Sheets.Workbook` API 页 https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook `[抓取成功]`

#### 2.1.2 Microsoft Excel（通用 Excel Support 页，非 Web 专属） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f
- 标题：`Keyboard shortcuts in Excel`
- 正文自述：`This article describes the keyboard shortcuts ... in Excel for Windows.`
- 关键快捷键：
  - `Ctrl+Page Up` / `Ctrl+Page Down`：上/下一个 sheet。
  - `Ctrl+Shift+Page Down` / `Ctrl+Shift+Page Up`：同时选中当前与下/上一个 sheet。

#### 2.1.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键：
  - `Insert new sheet`：`Shift+F11`
  - `Rename sheet`：`Alt+1`
  - `Move to next sheet`：`Alt+Down Arrow`
  - `Move to previous sheet`：`Alt+Up Arrow`
  - `Display list of sheets`：`Alt+Shift+K`

#### 2.1.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts
- 标题：`Keyboard shortcuts`
- 关键事实：
  - `Duplicate a worksheet`：按住 `Ctrl` 拖动 sheet tab。
  - `Move to previous sheet`：`Alt+Page Up`
  - `Move to next sheet`：`Alt+Page Down`
  - 编辑器选项卡切换：`Ctrl+Tab` / `Ctrl+Shift+Tab`（与 sheet 导航分列于快捷键表）

---

### 2.2 范围选择与多选

#### 2.2.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells
- 标题：`Work with Cells | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `Get Ranges of Selected Cells` 示例：`var selectedRanges = spread.getActiveSheet().getSelections();`，遍历每项的 `row` / `rowCount` / `col` / `colCount`。
  - `Select Multiple Cells` 示例：
    ```js
    sheet.selectionPolicy(GC.Spread.Sheets.SelectionPolicy.MultiRange);
    sheet.addSelection(0,0,2,2);
    sheet.addSelection(3,3,2,2);
    ```
- 相关 API：
  - `Worksheet.selectionPolicy(...)`、`SelectionPolicy.MultiRange`
  - `Worksheet.addSelection(row, col, rowCount, colCount)`
  - `Worksheet.getSelections()`
  - `Worksheet.setSelection(...)`（API 页存在）
  - 事件：`Events.SelectionChanging` / `Events.SelectionChanged`

#### 2.2.2 Microsoft Excel（Windows 通用页） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f
- 标题：`Keyboard shortcuts in Excel`
- 关键快捷键：
  - 选择：`Ctrl+A`、`Ctrl+Shift+Space`、`Shift+方向键`、`Ctrl+Shift+方向键`
  - 扩展选择模式：`F8`；`Shift+F8` 添加非相邻单元格/范围
  - 整列：`Ctrl+Space`；整行：`Shift+Space`
  - `Ctrl+Enter`：用当前输入填入整个选区
  - `Shift+Enter`：确认输入并上移

#### 2.2.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键：
  - Select column：`Ctrl+Space`
  - Select row：`Shift+Space`
  - Select all：`Ctrl+A` / `Ctrl+Shift+Space`
  - 页面还列出 `Ctrl+Enter` 填充选区、`Ctrl+D` 向下填充、`Ctrl+R` 向右填充。

#### 2.2.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts
- 标题：`Keyboard shortcuts`
- 关键快捷键：
  - `Ctrl+A` 全选
  - `Ctrl+Space` 选中列；`Shift+Space` 选中行
  - `Shift+方向键` 扩展选择；`Ctrl+Shift+方向键` 扩展到非空/边缘单元格
  - `Shift+Space`、`Shift+Down/Up` 等用于选区调整
  - `Ctrl+Enter` 用当前输入填充选中范围

---

### 2.3 公式栏与公式输入

#### 2.3.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells
- 标题：`Work with Cells | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `To set a cell's formula, you can utilize either formula() or setFormula().`
  - `Setting a new value in a formula-containing cell requires clearing the formula first.`
- URL：https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas
- 标题：`Set Formulas | JavaScript Spreadsheet | SpreadJS`
- 关键原文/示例：
  - 跨 sheet 公式：`sheet.setFormula(3,1,"=Average('Math - Grade 5'!C5:G5)");`
  - 批量载入模板示例使用 `spread.suspendPaint(); spread.fromJSON(template); ... spread.resumePaint();`
- 相关 API：
  - `Worksheet.getCell(...).formula()` / `setFormula(...)`
  - `Worksheet.getFormula` / `setFormula` / `hasFormula`
  - `Worksheet.getValue` / `setValue` / `getText` / `setText`
- 说明：本任务未单独抓取 SpreadJS 公式栏 UI（formula bar）用户指南专题页，以上为单元格/公式 API 证据。

#### 2.3.2 Microsoft Excel（Windows 通用页） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f
- 标题：`Keyboard shortcuts in Excel`
- 关键快捷键：
  - `F2`：编辑活动单元格；进入公式栏
  - `Ctrl+Shift+U`：展开/折叠公式栏
  - `Ctrl+End`：在公式栏跳到文本末尾
  - `Esc` 取消；`Enter` 完成
  - `Alt+Enter`：单元格内换行
  - `Ctrl+Enter`：用当前输入填满整个选区
  - `F4`：在公式中切换绝对/相对引用
  - `F9` / `Shift+F9` / `Ctrl+Alt+F9`：计算
  - `Alt+Equal`：Insert Sum
  - `Ctrl+Grave`：显示公式/值
  - `Ctrl+D`：Fill Down；`Ctrl+E`：Flash Fill

#### 2.3.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键：
  - 切换公式范围选择：`F2` / `Ctrl+E`
  - 调整公式栏大小：`Ctrl+Up/Down`
  - 切换公式结果预览：`F9`
  - 显示所有公式：`Ctrl+~`
  - 数组公式：`Ctrl+Shift+Enter`
  - 公式帮助：`Shift+F1` / `F1`
  - 绝对/相对引用：`F4`
  - `Ctrl+Enter` 填充范围、`Ctrl+D` 向下填充、`Ctrl+R` 向右填充

#### 2.3.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts
- 标题：`Keyboard shortcuts`
- 关键快捷键：
  - `F2`：编辑活动单元格；若禁用单元格内编辑，则将插入点移到公式栏
  - `Ctrl+Enter`：用当前输入填充选中范围
  - `Alt+Enter`：换行
  - `Shift+F3`：插入函数
  - `Alt+=`：SUM
  - `F4`：切换引用类型
  - `F9`：重算整个工作簿；`Shift+F9`：重算当前工作表

---

### 2.4 查找与替换

#### 2.4.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/workbook/searching
- 标题：`Search Data | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `You can search for a string in the widget and specify various search options, such as case, exact matches, wildcards, cell ranges, and the order of the search. The search method and the SearchCondition class allows you to check cell text, cell tags, comments, values, or formulas.`
  - `SearchFoundFlags` 决定搜索目标（values / formulas / tags / comments）
  - 示例涉及：`searchCondition.searchString`、`startSheetIndex` / `endSheetIndex`、`SearchOrder.nOrder`、`SearchFoundFlags.cellComment` / `SearchFoundFlags.CellText`、`SearchFlags.ignoreCase | SearchFlags.useWildCards`、`spread.search(searchCondition)`
  - Designer 组件提供 Find and Replace 对话框。
- 相关 API：
  - `Workbook.search(searchCondition)`
  - `GC.Spread.Sheets.Search.SearchCondition`
  - `GC.Spread.Sheets.Search.SearchFoundFlags`
  - `GC.Spread.Sheets.Search.SearchFlags`
  - `GC.Spread.Sheets.Search.SearchOrder`
- 备注：Designer 的 `Find and Replace` 页（https://developer.mescius.com/spreadjs/docs/spreadjs-designer-component/spdesignerwork/find-replace ）仅 `[仅搜索命中]`，未 FetchURL 正文，本报告不引用其正文内容。

#### 2.4.2 Microsoft Excel（通用 Excel Support 页，非 Web 专属） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/excel/get-started/find-or-replace-text-and-numbers-on-a-worksheet
- 标题：`Find or replace text and numbers on a worksheet`
- 关键原文：
  - `Use the Find and Replace features in Excel to search for something in your workbook, such as a particular number or text string. You can either locate the search item for reference, or you can replace it with something else.`
  - `To find something, press Ctrl+F ...`
  - Options：
    - `Within`：`Sheet` 或 `Workbook`
    - `Search`：`By Rows (default)` 或 `By Columns`
    - `Look in`：Find 支持 `Formulas, Values, Notes, or Comments`；Replace 页仅 `Formulas`
    - `Match case`
    - `Match entire cell contents`
    - `Format`
  - `To replace text or numbers, press Ctrl+H ...`
  - `Replace All` / `Replace`
  - 通配符：`?`、`*`、`~`
  - `Find All` 结果列表可排序、选中并跳转

#### 2.4.3 Google Sheets `[抓取成功（仅快捷键页覆盖）]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键：
  - Find：`Ctrl+F`
  - Find and replace：`Ctrl+H`
- 证据缺口：未找到可抓取的 Google Sheets 查找替换官方专页；候选 URL 均 404（见第 4 节）。

#### 2.4.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/tools-and-settings/search
- 标题：`Search and Replace functions`
- 关键原文/事实：
  - 左侧边栏/右上角搜索图标或 `Ctrl+F`（mac `Cmd+F`）打开小的 Find 面板。
  - `Ctrl+H` 打开完整 Find panel。
  - 小面板含搜索框、结果数量、上一/下一、关闭；提供高级设置入口。
  - Find and Replace 面板：Find / Replace with / Replace / Replace All（也可用 Home 选项卡）。
  - 范围：`Within` 可选活动 Sheet、整个 Workbook、Specific range（可用 Select Data range 选择）。
  - 方向：按行向右或按列向下。
  - `Look in`：`Value` 或 `Formulas`。
  - 选项：`Case sensitive`、`Entire cell contents`。
  - 所有匹配高亮，并在左侧列表展示。

---

### 2.5 填充柄与序列填充

#### 2.5.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/cells/AutoFillData/dragfill
- 标题：`Drag Fill | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `SpreadJS has a drag fill option that allows the user to select cells and fill other cells with the same or different values. The fill type can be set to linear, growth, date, or automatic fill. The fill direction can also be specified. Additional options can be set such as step and stop values.`
  - `Select a cell or block and move the mouse pointer over the square at the corner of the selection. The mouse pointer changes to a plus shape ...`
  - `Drag fill is not supported if the destination range contains a spanned cell. Drag fill does not apply to a conditional format or filtered range.`
  - `options.allowUserDragFill` 控制是否允许用户拖拽填充。
  - 示例 API：`fillAuto(startRange, targetRange, {fillType, series, fillDirection, unit, step, stop})`
  - `InvalidOperation` 事件：`args.invalidType == GC.Spread.Sheets.InvalidOperationType.dragFill`，参数提供 `fillRange`。
- 相关 API：
  - `Worksheet.options.allowUserDragFill`
  - `Worksheet.fillAuto(startRange, targetRange, options)`
  - `Events.InvalidOperation` / `InvalidOperationType.dragFill`

#### 2.5.2 Microsoft Excel（Windows 通用页，仅键盘覆盖） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f
- 标题：`Keyboard shortcuts in Excel`
- 关键快捷键：
  - `Ctrl+D`：Fill Down
  - `Ctrl+E`：Flash Fill
  - `Ctrl+Enter`：把当前输入填入整个选区
  - `Ctrl+R`：Fill Right（Excel 键盘表中填充方向相关；本报告只将上述已核对项列为证据）
- 证据缺口：Microsoft 官方 fill handle / series 专页未在检索中找到；搜索结果仅见论坛/第三方。见第 4 节。

#### 2.5.3 Google Sheets `[抓取成功（仅快捷键页覆盖）]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键：
  - `Ctrl+Enter`：Fill range
  - `Ctrl+D`：Fill down
  - `Ctrl+R`：Fill right
- 证据缺口：Google Sheets 官方 fill/series 专页未找到；候选 URL 404。见第 4 节。

#### 2.5.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/basic-operations/copy-paste-data
- 标题：`Cutting/copying/pasting data, importing text`
- 关键原文/事实：
  - `Use the Auto Fill option`：
    - 选择含数据的单元格/范围。
    - 鼠标移到单元格右下角 fill handle，光标变为黑色十字。
    - 拖动 fill handle 到相邻单元格进行填充。
    - `If you need to create a series of numbers (such as 1, 2, 3, 4...; 2, 4, 6, 8..., etc.) or dates, you can enter at least two starting values and quickly extend the series by selecting these cells and dragging the fill handle. For a series of days of the week or months, enter the initial value and drag the fill handle.`
  - 用鼠标右键拖动范围打开 Auto Fill 上下文菜单：
    - `Copy cells`
    - `Fill series`
    - `Fill days`
    - `Fill weekdays`
    - `Fill months`
    - `Fill years`
    - `Linear trend`
    - `Growth trend`
    - `Series`（打开 Series 设置菜单）
  - `Fill cells using the Series tool`：
    - 选择初始数据与目标方向空单元格；Home 选项卡 Fill 图标 > Series；也可用 Down / Right / Up / Left。
    - 或选择初始数据，右键按住 fill handle 拖动后松开，菜单中出现 Series。
    - Series 对话框选项：
      - `Series in`：Rows / Columns
      - `Type`：Linear / Growth / Date / AutoFill
      - `Date unit`：Day / Weekday / Month / Year
      - `Trend`：当有多个起始值时可用
      - `Step value`：默认 1
      - `Stop value`
  - 同页另有 `Fill cells in the column with text values`：右键单元格选 `Select from drop-down list`，从该列已有文本值中选择替换或填入空单元格。

---

### 2.6 复制粘贴与格式

#### 2.6.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/workbook/clipboard
- 标题：`Clipboard Operations | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `The user can cut, copy, and paste data in the widget.`
  - `The active cell becomes the first cell of the target range when pasting.`
  - `Multiple ranges can be copied and pasted to a single block of cells if they have the same number of rows or columns.`
  - `Filtered rows are not copied when copying a single range of cells or rows. Filtered rows are included when cutting data.`
  - 配置项：`options.cutCopyIndicatorVisible`、`options.cutCopyIndicatorBorderColor`、`options.copyPasteHeaderOptions`、`options.clipBoardOptions`
  - 命令示例：`spread.commandManager().execute({ cmd: "clipboardPaste", ... })`
  - `ClipboardPasting` 事件：`args.cancel = true` 可取消粘贴。
- 相关 API / 事件：
  - `Workbook.commandManager().execute({ cmd: "clipboardPaste", ... })`
  - `Events.ClipboardChanging`、`ClipboardPasting`、`ClipboardPasted`
  - `Workbook.options.cutCopyIndicatorVisible`、`cutCopyIndicatorBorderColor`、`copyPasteHeaderOptions`、`clipBoardOptions`

#### 2.6.2 Microsoft Excel（Windows 通用页，键盘与 Paste Special） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f
- 标题：`Keyboard shortcuts in Excel`
- 关键快捷键/事实：
  - `Ctrl+C` 复制、`Ctrl+X` 剪切、`Ctrl+V` 粘贴
  - `Ctrl+Alt+V`：Paste Special
  - Paste Special 字母选项：`A` 全部、`F` 仅公式、`V` 仅值、`T` 仅格式、`C` 仅批注、`N` 仅数据验证、`H` 全部、`X` 无边框、`W` 列宽、`R` 公式+数字格式、`U` 值+数字格式
  - `Ctrl+D` Fill Down、`Ctrl+E` Flash Fill

#### 2.6.3 Google Sheets `[抓取成功（仅快捷键页覆盖）]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键：
  - Copy：`Ctrl+C`；Cut：`Ctrl+X`；Paste：`Ctrl+V`
  - Paste values only：`Ctrl+Shift+V`
  - 页面同时列出 `Ctrl+Enter` 填充范围、`Ctrl+D` 向下填充、`Ctrl+R` 向右填充。

#### 2.6.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/basic-operations/copy-paste-data
- 标题：`Cutting/copying/pasting data, importing text`
- 关键原文/事实：
  - `To cut, copy, and paste data in the current spreadsheet, make use of the right-click menu or use the corresponding icons of the Spreadsheet Editor available on any tab of the top toolbar.`
  - 在线版与桌面版差异：`In the online version, the following key combinations are only used to copy or paste data from/into another spreadsheet or some other program. In the desktop version, both the corresponding buttons/menu options and key combinations can be used for any copy/paste operations ...`
    - `Ctrl+X` 剪切、`Ctrl+C` 复制、`Ctrl+V` 粘贴（mac 为 `Command` 对应键）
  - 同一工作表内可不剪切粘贴，直接悬停选区边框变箭头后拖放。
  - Paste Options 按钮自动出现开关：`File > Advanced Settings > Show the Paste Options button when the content is pasted`。
  - 协同限制原文：`For collaborative editing, the Paste Special feature is available in the Strict co-editing mode only.`
  - 粘贴后右下角出现 Paste Special 按钮；也可按 `Ctrl` 打开菜单，再按括号内字母：
    - `Paste`（`P`）：全部内容和格式
    - 含公式时：`F` 仅公式、`O` 公式+数字格式、`K` 公式+全部格式、`B` 公式无边框、`W` 公式+列宽、`T` 转置（Transpose，普通数据范围可用，格式化表格不可用）
    - 仅粘贴公式结果：`V` 仅值、`A` 值+数字格式、`E` 值+全部格式
    - `R`：仅格式
    - `N`：Paste link（在线版链接当前门户内另一表格的单元格/范围，桌面版链接本地文件）
  - Paste Special 高级设置：
    - `Paste`：Formulas、Values、Formats、Comments、Column widths、All except borders、Formulas & formatting、Formulas & column widths、Formulas & number formulas、Values & number formats、Values & formatting
    - `Operation`：Add、Subtract、Multiply、Divide
    - `Transpose`
    - `Skip blanks`
  - 粘贴单个单元格或自选图形内文本时：`Source formatting (Ctrl menu then K)`、`Destination formatting (Ctrl menu then M)`。
  - 粘贴分隔文本：`Keep text only (Ctrl menu then T)`、`Use text import wizard`；以及 Data 选项卡的 `Text to columns`（分隔符、Advanced 中的 Decimal / Thousands 分隔符；右侧已有数据会被覆盖）。
  - 同页涵盖 Auto Fill / Series（见 2.5.4）。

---

### 2.7 排序与筛选

#### 2.7.1 SpreadJS `[API/项目只读]`

- 本任务未单独抓取 SpreadJS 排序/筛选用户指南专题页。
- 官方 Worksheet API 页列出 `sortRange`、`rowFilter` 等 API（仅 API 级证据，不在此引用未抓取的教程原文）。
- 基线项目只读事实：`frontend/src/utils/excel.ts:347` 调用 `sheet.frozenRowCount(1)`；本任务没有在基线源码中检索到排序/筛选调用。

#### 2.7.2 Microsoft Excel（通用 Excel Support 页，非 Web 专属） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/excel/sort-data-in-a-range-or-table-in-excel
- 标题：`Sort data in a range or table in Excel`
- 关键原文/事实：
  - 可按文本、数字、日期、自定义列表、单元格颜色/字体颜色/图标集排序。
  - `By default, sorting is case-insensitive. If you select Case sensitive ...`
  - `Blank cells are always placed last, in both ascending and descending sorts.`
  - 可按多列/多行排序，最多 64 列；使用 `Add Level`、`Copy`、`Delete`、`Up`、`Down`。
  - 支持 `Sort by cell color, font color, or icon`、`Sort by a custom list`、`Sort from left to right`（Tables 不支持从左到右排序）。
  - 关于大纲中的行、排序警告（Expand selection / Continue current selection）、隐藏行列不被移动、建议排序前取消隐藏、区域设置影响排序、表头行开关均有说明。
- 证据缺口：本任务未抓取 Excel for the web 的筛选专页。

#### 2.7.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/3540681?hl=en
- 标题：`Sort & filter your data - Computer`
- 关键原文/事实：
  - `You can sort data in alphabetical and numerical order, or use filters to hide data you don't want to find.`
  - 高级范围排序：选中范围 > `Data > Sort range > Advanced range sorting options`；可勾选 header row、`Add another sort column`、执行 Sort。
  - 整表排序：右键列字母 > `Sort sheet A to Z` / `Sort sheet Z to A`。
  - 过滤共享性原文：`When you add a filter, anyone with access to your spreadsheet will find the filter too. Anyone with permission to edit your spreadsheet will be able to change the filter.`
  - Filter 支持：
    - `Filter by condition`（含自定义公式示例 `COUNTIF` / `REGEXMATCH`）
    - `Filter by values`
    - 搜索
    - `Filter by color`（不支持 alternating colors）
  - 底部显示 filtered rows / total rows。
  - `Filter views`：只有查看权限的用户可创建临时 filter view，仅自己使用且不保存；可保存、命名、删除、复制、分享；`You can only apply one filter view at a time.`
  - 页面提示过滤对公式的影响，以及可能无法创建 filter 的情形：合并单元格、隐藏行列、条件格式、数据验证。

#### 2.7.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/sort-data
- 标题：`Sorting and filtering data`
- 关键原文/事实：
  - 快速升序/降序排序可从 Home / Data 选项卡访问。
  - 可先选单元格范围，或只选范围中单个单元格。
  - `If you select a single column/row within a cell range or a part of the column/row, you will be asked if you want to expand the selection...`
  - 右键菜单可排序，支持按单元格颜色、字体颜色。
  - Filter 通过 Home / Data 选项卡启用；下拉列表包含 values、Blanks、搜索、Select All Search Results、Add current selection。
  - Number filter：Equals / Not equal / Greater / Less / Between / Top 10 / Above Average / Below Average / Custom。
  - Text filter：Equals / Begins / Ends / Contains / Custom；可组合 And / Or。
  - Top 10：item 或 percent，1–500。
  - 支持按颜色筛选。
  - 状态栏显示过滤统计，如 `25 of 80 records filtered`。
  - 过滤后行为原文：`When the filter is applied, the rows that are filtered out cannot be modified when autofilling, formatting, deleting the visible contents. Such actions affect the visible rows only ... copying and pasting filtered data, only visible rows can be copied and pasted. This is not equivalent to manually hidden rows...`
  - 支持对过滤结果排序、按所选单元格内容过滤、Format as Table Template、Reapply / Clear / Remove Filter。
  - Custom Sort：多级排序、排序方向、`My data has headers`、`Sort on` Values / Cell color / Font color、Order Ascending / Descending / Top / Below / Left / Right。

---

### 2.8 撤销与重做

#### 2.8.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/worksheet/undo
- 标题：`Undo and Redo | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `You can use Ctrl + Z to undo an action in the widget. You can then use Ctrl + Y to redo the action you canceled.`
  - 可撤销动作包括：文本编辑、双击自动适应、拖拽/调整行列、`Ctrl+V`、Commands 类动作等。
  - 不可撤销动作包括：排序/筛选下拉、选择范围、导航、滚动、新 tab；以及在 `CommandManager` 的 execute 中调用 `fromJSON` 或 `UndoManager` 的 Undo/Redo 方法。
  - `options.allowUndo` 控制撤销。
  - 自定义命令使用 `startTransaction` / `undoTransaction` / `endTransaction`。
  - `undoManager().maxSize(20)` 限制栈大小；`getUndoStack()` / `getRedoStack()` 可读取栈。
- 相关 API：
  - `Workbook.options.allowUndo`
  - `Workbook.undoManager()`
  - `UndoManager.maxSize(...)`、`getUndoStack()`、`getRedoStack()`
  - `GC.Spread.Commands`：`startTransaction`、`undoTransaction`、`endTransaction`

#### 2.8.2 Microsoft Excel（Office 通用页，非 Web 专属） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/foundations-experiences/undo-redo-or-repeat-an-action
- 标题：`Undo, redo, or repeat an action`
- 关键原文：
  - `You can undo, redo, or repeat many actions in Microsoft Word, PowerPoint, and Excel. You can undo changes, even after you have saved, and then save again, as long as you are within the undo limits (By default Office saves the last 100 undoable actions).`
  - 撤销：`Ctrl+Z` 或 Quick Access Toolbar 的 Undo；可重复撤销多步。
  - 不可撤销动作（例如 File 选项卡上的命令、保存文件）时，Undo 会变为 `Can't Undo`。
  - 点击 Undo 旁箭头可一次选择多个动作一起撤销。
  - 重做：`Ctrl+Y` 或 `F4`；Redo 按钮仅在撤销后出现。
  - 重复简单动作：`Ctrl+Y` 或 `F4`；Excel 默认不在 QAT 显示 Repeat，需要手动添加；不可重复时变为 `Can't Repeat`。
  - 默认 undo/redo 上限 100；可通过 Windows 注册表 `UndoHistory` 修改。
  - 警告原文要点：File 选项卡命令/保存不可撤销；运行宏会清空 undo 栈；提高 undo 层数会增加 RAM 占用并影响 Excel 性能。

#### 2.8.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 关键快捷键/事实：
  - Undo：`Ctrl+Z`
  - Redo：`Ctrl+Y` / `Ctrl+Shift+Z` / `F4`
  - 保存：页面说明每次更改会自动保存到 Drive；`Ctrl+S` 也在快捷键表中。

#### 2.8.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts
- 标题：`Keyboard shortcuts`
- 关键快捷键：Undo `Ctrl+Z`；Redo `Ctrl+Y`。
- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/collaborative-editing
- 标题：`Co-editing spreadsheets in real time`
- 协同下的限制原文：Fast mode 下 `the possibility to Redo the last undone operation is not available`。

---

### 2.9 数据验证与错误提示

#### 2.9.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/features/datavalidate
- 标题：`Data Validation | JavaScript Spreadsheet | SpreadJS`
- 关键原文/事实：
  - 列表下拉自动弹出；输入时实时前缀过滤且不区分大小写。
  - `dataValidator.inCellDropdown()` 控制单元格内下拉。
  - 工厂方法：`createDateValidator`、`createFormulaValidator`、`createFormulaListValidator`、`createListValidator`、`createNumberValidator`、`createTextLengthValidator`。
  - `spread.options.highlightInvalidData = true` 高亮无效数据。
  - `setDataValidator(...)` 绑定验证器。
  - `The ValidationError event occurs when the applied cell value is invalid.`
- 相关 API：
  - `GC.Spread.Sheets.DataValidation.DataValidation`
  - `Worksheet.setDataValidator` / `getDataValidator`
  - `CellRange.validator()`（项目现有调用与 API 一致）
  - `Workbook.options.highlightInvalidData`
  - `Events.ValidationError`

#### 2.9.2 Microsoft Excel 通用 Apply data validation 页 `[抓取成功；搜索结果摘要显示 Applies To 包含 Excel for the web]`

- URL：https://support.microsoft.com/en-us/office/apply-data-validation-to-cells-29fecbcc-d1b9-42c1-9d76-eff3ce5f7249
- 标题：`Apply data validation to cells`
- 关键原文：
  - `Use data validation to restrict the type of data or the values that users enter into a cell, like a dropdown list.`
  - `Select Data > Data Validation`
  - Allow：`Whole Number`、`Decimal`、`List`、`Date`、`Time`、`Text Length`、`Custom`
  - Data 条件设置。
  - `Input Message` 标签：标题/消息，`Show input message when cell is selected`。
  - `Error Alert` 标签：自定义消息和 Style。
  - `Now, if the user tries to enter a value that is not valid, an Error Alert appears with your customized message.`

#### 2.9.3 Google Sheets `[抓取成功，范围限于 in-cell dropdown 页面]`

- URL：https://support.google.com/docs/answer/186103?hl=en
- 标题：`Create an in-cell dropdown list - Computer`
- 关键原文/事实：
  - 在 `Data validation rules` 面板的 Criteria 中选择：
    - `Dropdown from a range`
    - `Dropdown`（逐个 `Add another item`）
  - 可选 `Allow multiple selections`：仅 chip 格式下拉可用；移动端即使启用也不能多选。
  - 提示移除选项前后空白以便多选。
  - 默认输入不在列表中的值会被拒绝；原文：`If you enter data in a cell that doesn’t match an item on the list, it is rejected. If you want people to be able to enter items not from the list: Click Advanced options. Under "If the data is invalid:," select Show a warning.`
  - `Tools > Suggestion controls > Enable dropdown chip suggestions`
  - 已有数据上右键 `Dropdown` 可追加下拉项；选项顺序先沿列向下再沿行向右；已有下拉规则会追加合并。
  - Display Style：`Chip`、`Arrow`、`Plain text`。
  - 删除带颜色的源范围值时，值仍出现在 criteria 下但不可编辑。
- 说明：未抓取 Google Sheets 其他验证类型（数字/文本长度/日期/自定义公式等）的完整官方说明；不将其他的行为写成 Google 官方原文。

#### 2.9.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/data-validation
- 标题：`Data validation`
- 关键原文/事实：
  - `ONLYOFFICE Spreadsheet Editor offers a data validation feature that controls the parameters of the information entered in cells by users.`
  - 入口：`Data` 选项卡 > `Data Validation`
  - 三个标签：`Settings`、`Input Message`、`Error Alert`
  - `Apply these changes to all other cells with the same settings`
  - Allow：Any value / Whole number / Decimal / List（可隐藏 in-cell dropdown）/ Date / Time / Text length / Other（formula）
  - Data 条件：between / not between / equals / does not equal / greater than / less than / greater or equal / less or equal
  - Source / Formula
  - Input Message：Title、body、`Show input message when cell selected`
  - Error Alert：Style 为 Stop / Alert / Message；Title、Error Message；`Show error alert after invalid data is entered`

---

### 2.10 冻结行列

#### 2.10.1 SpreadJS `[API/项目只读]`

- 本任务未单独抓取 SpreadJS 冻结行/列专题用户指南页。
- 官方 Worksheet API 页存在 `frozenRowCount`、`frozenColumnCount`。
- 基线项目只读事实：`frontend/src/utils/excel.ts:347` 调用 `sheet.frozenRowCount(1)`。

#### 2.10.2 Microsoft Excel `[抓取成功；通用支持页，页尾含 Excel for the web 入口]`

- URL：https://support.microsoft.com/en-us/excel/get-started/freeze-panes-to-lock-rows-and-columns
- 标题：`Freeze panes to lock rows and columns`
- 关键原文：
  - `To keep an area of a worksheet visible while you scroll to another area of the worksheet, go to the View tab, where you can Freeze Panes to lock specific rows and columns in place, or you can Split panes...`
  - `Freeze Panes freezes the rows above and the columns left of the selected cell.`
  - `On the View tab > Freeze Panes > Unfreeze Panes.`
  - 页面末尾含 `Get started for free with Excel for the web` 入口链接。

#### 2.10.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/9060449?hl=en
- 标题：`Freeze, group, hide, or merge rows & columns - Computer`
- 关键原文/事实：
  - `To pin data in the same place and see it when you scroll, you can freeze rows or columns.`
  - 选中行或列 > 顶部 `View > Freeze` > 选择冻结多少行或列。
  - 取消：选中行或列 > `View > Freeze > No rows` / `No columns`。
  - 同页还含：group / ungroup 行列及 `+/-` 展开折叠、右键隐藏行/列（多选可用 command 键）、`Format > Merge cells` 合并单元格。

#### 2.10.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/freeze-rows-and-columns
- 标题：`Freezing rows and columns`
- 关键原文/事实：
  - `Step 1. Select the necessary cell`：`Select the cell located below the row you want to lock and to the right of the column you want to lock.`
  - 示例：
    - 仅冻结首行：选 A2 / 第 2 行，或 `View > Freeze Panes > Freeze Top Row`
    - 冻结多行：选择最后要锁定行的下一行
    - 仅冻结首列：选 B1 / B 列，或 `Freeze First Column`
    - 冻结多列：选择最后要锁定列的右侧列
    - 首行+首列：B2
    - 2 行+2 列：C3
  - `Step 2. Apply the Freeze Panes option`：View 选项卡 > Freeze Panes，预设 Freeze Panes / Top Row / First Column。
  - 也可用右键菜单，但完整功能仅在 View 选项卡。
  - 默认绿色细线；可选择显示 `Show frozen panes shadow`。
  - 取消：`View > Freeze Panes > Unfreeze Panes` 或右键。

---

### 2.11 协同编辑

#### 2.11.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/spreadjs-collaboration-server
- 标题：`SpreadJS Collaboration Server | JavaScript Spreadsheet | SpreadJS`
- 关键原文/事实：
  - `SpreadJS provides a robust Collaboration Server ... Collaboration Framework and SpreadJS Sheets Collaboration`
  - 三个模块：
    - `js-collaboration`：双向数据同步/广播
    - `js-collaboration-ot`：OT 文档协同库，含数据库适配器
    - `js-collaboration-presence`：光标位置/选中高亮
  - `SpreadJS Sheets Collaboration framework (spread-sheets-collaborative), which enables multiple users to edit the same document simultaneously or a single user with multiple views, while ensuring real-time synchronization of all operations.`
  - 协同中显示在线状态、可分配 edit 或 view-only 权限；框架支持用户管理、版本历史。
- 基线项目只读事实：当前基线源码/依赖中未检索到 collaboration 相关集成代码或依赖。

#### 2.11.2 Microsoft Excel for the web `[抓取成功；页面标题即 Excel for the web 专属]`

- URL：https://support.microsoft.com/en-us/office/share-and-collaborate-with-excel-for-the-web-c72e0df7-d999-4225-b839-6fd79fc97145
- 标题：`Share and collaborate with Excel for the web`
- 关键原文：
  - `Select Share`
  - 权限：铅笔图标设置权限；`Can edit` 默认勾选，`Can view` 可设为仅查看，`Can't download` 可设仅查看且不可下载。
  - 输入姓名/邮箱、消息，`Send` 或 `Copy link`。
  - `After you share your file, you can work on it with others at the same time.`
  - `For the best experience, work together in Excel for the web and see real-time changes.`
  - `To the left of the Share button, you'll see the names of who else is also editing the file.`
  - `Colored cells show you exactly each person is working in the workbook. Click a color to see who's editing that cell.`
  - `Tip: To see and restore a previous version, select File > Version History.`
  - 评论可添加/编辑/删除/显示。
  - `Chat` 面板支持实时聊天；关闭文件后不保存，记录保留需 Teams（页面原文要点）。

#### 2.11.3 Google Drive / Google Sheets `[抓取成功；Drive 级共享页，非 Sheets 实时协同界面说明]`

- URL：https://support.google.com/drive/answer/2494822?hl=en
- 标题：`Share and manage access to files and folders in Google Drive - Computer`
- 关键原文/事实：
  - 角色：Viewer（仅查看，不能更改、评论、共享）、Commenter（可评论/建议，不能改文件夹结构或共享）、Editor（可打开、编辑、删除、移动文件夹内文件，可新增文件，默认也可改权限和共享）。
  - 单个文件最多与 600 个独立邮箱地址共享。
  - `A Google file can only be actively edited on up to 100 open tabs or devices at the same time. If this limit is exceeded, only the owner and some users with edit permissions can make changes.`
  - 可设置链接共享（Restricted / Anyone with the link / Your Organization）、到期日（工作/学校账号）、禁止下载/复制/打印、禁止 Editor 改权限和共享、转移所有权。
  - 页面包含共享文件夹继承、删除共享文件、外部文件提示、Chat spaces、会议参与者、邮箱通知协作者、高共享文档排障。
- 证据缺口：未抓取到 Google Sheets 页面内实时协作指示器（在线用户光标、单元格高亮、版本历史入口等）的官方专页；不把 Drive 权限模型等同于 Sheets 的实时协同 UI 细节。

#### 2.11.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/collaborative-editing
- 标题：`Co-editing spreadsheets in real time`
- 关键原文/事实：
  - `In Spreadsheet Editor, you can collaborate on spreadsheets in real time using two modes: Fast or Strict.`
  - 模式选择位于 Advanced Settings 或 Collaboration 选项卡的 Co-editing Mode。
  - 顶部右侧显示用户数；Chat 面板显示用户列表。
  - `Fast mode`：默认；实时显示其他用户更改；`the possibility to Redo the last undone operation is not available`；显示协作动作和姓名；不同颜色边框高亮其他用户选区，悬停显示姓名。
  - `Strict mode`：隐藏其他用户更改直到点击 Save 接受；协作中单元格用不同颜色虚线标记，sheet tab 显示红点，悬停显示姓名；保存后其他用户看到更新提示，需点击保存/获取更新。
  - `Live Viewer mode`：用于仅有查看权限的用户实时查看；需在 Advanced Settings 勾选 `Show changes from other users`。
  - `Anonymous` 未注册用户可协作并输入名字。
  - 页面开头还列出共享文件/文件夹、评论、版本管理相关协同能力入口。

---

### 2.12 键盘操作（页面级汇总）

> 各产品快捷键在 2.1–2.11 已按主题引用；本节只补充页面范围与未在上述主题中展开的关键事实。

#### 2.12.1 SpreadJS

- 本任务未抓取到 SpreadJS 专门的键盘快捷键用户指南页。`[证据缺口]`
- 已抓取页面中提及的键盘事实：
  - Undo 页：`Ctrl + Z` 撤销、`Ctrl + Y` 重做；`Ctrl+V` 可撤销。
  - Clipboard 页：cut / copy / paste 操作存在，未列全量快捷键表。

#### 2.12.2 Microsoft Excel（Windows 通用页） `[抓取成功]`

- URL：https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f
- 标题：`Keyboard shortcuts in Excel`
- 页面自述：`This article describes the keyboard shortcuts ... in Excel for Windows.`
- 除前述主题外还包含：`Ctrl+S` 保存、`Ctrl+O` 打开、`Ctrl+W` 关闭、`Delete` 清除、`Ctrl+1` 格式单元格、`Ctrl+E` Flash Fill、`F8` / `Shift+F8` 扩展/添加选择、`Ctrl+Shift+F2` 线程批注、`Shift+F2` note、`Ctrl+Alt+5` 切换 floating shapes 等。
- 平台限制：该页不是 Excel for the web 专属快捷键页。

#### 2.12.3 Google Sheets `[抓取成功]`

- URL：https://support.google.com/docs/answer/181110?hl=en
- 标题：`Keyboard shortcuts for Google Sheets - Computer`
- 页面原文：`Use keyboard shortcuts in Google Sheets to navigate, format, and use formulas.`
- 页面级事实：
  - `Ctrl + /`（`⌘ + /`）查看快捷键；`Alt + /` 打开 Tool finder。
  - 覆盖 PC、移动端、ChromeOS 表格快捷键；本报告只引用 Computer 页列出的键位。
  - 支持其他厂商电子表格快捷键：`Help > Keyboard shortcuts > Enable compatible spreadsheet shortcuts`。
  - 页面还覆盖 Comments、菜单（File/Edit/View/Insert/Format/Data/Tools）、公式、筛选等快捷键。

#### 2.12.4 ONLYOFFICE `[抓取成功]`

- URL：https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts
- 标题：`Keyboard shortcuts`
- 页面原文：`Use keyboard shortcuts for a faster and easier access to the features of the Spreadsheet Editor without using a mouse.`
- 页面还覆盖：`Alt/Option` key tips；File panel `Alt+F`；`Ctrl+S` 保存、`Ctrl+P` 打印、`Ctrl+Shift+S` 下载为、`F11` 全屏、`F1` 帮助、`Ctrl+O` 打开、`Ctrl+Tab`/`Ctrl+Shift+Tab` 切换选项卡、`Ctrl+W`/`Ctrl+F4` 关闭、`Shift+F10` 上下文菜单、`Esc`；`Ctrl+F` Find、`Ctrl+H` Find and Replace；评论 `Ctrl+Shift+H` / `Alt+H`；Chat `Alt+Q`；`Ctrl+Shift+L` 启用/移除筛选；`Alt+Down` 打开筛选窗口；缩放 `Ctrl + +/-`；日期时间快捷键；格式化快捷键。

---

### 2.13 性能与批量操作

#### 2.13.1 SpreadJS `[抓取成功]`

- URL：https://developer.mescius.com/spreadjs/docs/BestPractices/SettingLargeAmountsofData
- 标题：`Set Large Amounts of Data | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `You can insert large amounts of data using the setArray method instead of the setValue method to achieve optimized performance.`
  - `using the setArray method improves the overall performance ... both in terms of memory footprint and efficiency.`
- URL：https://developer.mescius.com/spreadjs/docs/BestPractices/UsingsuspendPaintandresumePaint
- 标题：`suspendPaint and resumePaint | JavaScript Spreadsheet | SpreadJS`
- 关键原文：
  - `Each time a change is incorporated in the worksheet, SpreadJS automatically refreshes itself. ... it reduces the performance significantly because SpreadJS is painted repeatedly. Therefore, it is recommended to use the suspendPaint method and the resumePaint method.`
  - `Spread will now paint only once after all the changes have been done.`
  - 示例配合 `suspendEvent` / `resumeEvent` 使用。
- 相关 API：
  - `Worksheet.getArray` / `setArray`
  - `Workbook.suspendPaint` / `resumePaint`
  - `Workbook.suspendEvent` / `resumeEvent`
  - `Workbook.suspendDirty` / `resumeDirty`（API 存在，本任务未抓取对应专题正文）
- URL：https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas
- 关键示例：批量模板载入时使用 `spread.suspendPaint(); spread.fromJSON(template); ... spread.resumePaint();`

#### 2.13.2 其他三产品

- Microsoft Excel：仅在 Undo 页有与性能相关的原文——提高 undo 层数会增加 RAM 占用并影响 Excel 性能。未抓取 Excel 性能最佳实践官方页。`[证据缺口]`
- Google Sheets：未抓取性能官方页；Sort & filter 页提到大量共享/筛选相关 UI 行为，但无性能基准数据。`[证据缺口]`
- ONLYOFFICE：未抓取性能官方页。`[证据缺口]`
- 四者均无任何实测性能数据；本报告不做性能结论。

---

## 3. 来源清单表

> 日期均为 `2026-12-21`。`结果` 为本次抓取/检索实际状态。

| # | 产品 | URL | 标题 | 结果 | 关键原文 / 内容摘要 | 版本 / 平台限制 |
|---|---|---|---|---|---|---|
| S1 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets | Work with Worksheets \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | addSheet/removeSheet/setSheetCount；重名或特殊字符报错；复制 sheet 保留引用；`Worksheet.visible`；veryHidden 不可通过 UI 恢复且限制查找/选择/活动表/超链接/打印 | 最新无版本号文档；部分页标 Draft Content；17.1.5 签名以本地 `.d.ts` 为准 |
| S2 | SpreadJS | https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook | GC.Spread.Sheets.Workbook API | 抓取成功 | Workbook API；`fromJSON` 返回 `Promise<any>`（17.0.0 起），17.1.0 参数改为 `IDeserializationOptions`；`toJSON`；`search` 等 | 官方 API 页；17.1.5 本地 `.d.ts:22930` 同为 `Promise<any>` |
| S3 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells | Work with Cells \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | `getCell().text()/value()`、`setText/setValue`、`getText/getValue`；`formula()`/`setFormula()`；公式单元格改值前须清公式；`getSelections()`；`selectionPolicy(MultiRange)` + `addSelection` | 同上 |
| S4 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas | Set Formulas \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 跨 sheet 公式 `=Average('Math - Grade 5'!C5:G5)`；`suspendPaint()` / `fromJSON` / `resumePaint()` | 同上 |
| S5 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/workbook/searching | Search Data \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | `spread.search(searchCondition)`；SearchCondition；SearchFoundFlags（values/formulas/tags/comments）；SearchFlags（ignoreCase/useWildCards）；SearchOrder；起止 sheet 索引 | 同上 |
| S6 | SpreadJS | https://developer.mescius.com/spreadjs/docs/spreadjs-designer-component/spdesignerwork/find-replace | Find and Replace \| JavaScript Spreadsheet \| SpreadJS | 仅搜索命中 | 搜索结果显示有 Designer Find and Replace 页面；未抓取正文，不引用正文 | 未抓取 |
| S7 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/cells/AutoFillData/dragfill | Drag Fill \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 拖拽 fill handle；fillType linear/growth/date/automatic；fillDirection；step/stop；`allowUserDragFill`；`fillAuto`；跨 spanned cell 不支持；不作用于条件格式/过滤范围；`InvalidOperationType.dragFill` | 同上 |
| S8 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/datavalidate | Data Validation \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 下拉自动弹出、输入前缀过滤不区分大小写；`inCellDropdown()`；六类 create validator；`highlightInvalidData`；`setDataValidator`；`ValidationError` 事件 | 同上 |
| S9 | SpreadJS | https://developer.mescius.com/spreadjs/docs/BestPractices/SettingLargeAmountsofData | Set Large Amounts of Data \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 批量数据用 `setArray` 替代 `setValue`；提升内存占用与效率 | 同上 |
| S10 | SpreadJS | https://developer.mescius.com/spreadjs/docs/BestPractices/UsingsuspendPaintandresumePaint | suspendPaint and resumePaint \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 每次更改自动重绘会降低性能；`suspendPaint`/`resumePaint` 使全部修改后只绘制一次；示例含 `suspendEvent`/`resumeEvent` | 同上 |
| S11 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/workbook/clipboard | Clipboard Operations \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | cut/copy/paste；粘贴时活动单元格成为目标范围首格；同行列数的多范围可粘贴为单块；过滤行复制/剪切行为；`cutCopyIndicatorVisible` 等；`commandManager().execute({cmd:"clipboardPaste"})`；`ClipboardPasting` cancel | 同上 |
| S12 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/worksheet/undo | Undo and Redo \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | `Ctrl+Z`/`Ctrl+Y`；可撤销/不可撤销动作清单；`allowUndo`；自定义命令 transaction；`undoManager().maxSize(20)`；栈读取 | 同上 |
| S13 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/worksheet/celllock | Protect Worksheet and Lock Cells \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | `isProtected`、`locked`；锁定仍可复制；`protectionOptions`（allowInsertRows/DeleteRows/SelectLockedCells/Sort/Filter 等）；`protect(password)`、`unprotect`、`hasPassword`；隐藏公式；PivotTable 保护仅限 UI 操作 | 同上 |
| S14 | SpreadJS | https://developer.mescius.com/spreadjs/docs/scevents | Events \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 事件定义在 `GC.Spread.Sheets.Events`；可绑 Workbook/Worksheet；`bind`/`unbind`/`unbindAll`；args 含 `action`/`isUndo`/`cancel`；Changing/Ending 可取消，Changed/Ended 不可取消；避免高频事件重处理；销毁/重建后移除处理器 | 同上 |
| S15 | SpreadJS | https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Events | GC.Spread.Sheets.Events API | 抓取成功 | ActiveSheetChanging/Changed、CellChanged、RangeChanged、RowChanged、SelectionChanged、ClipboardChanging/Pasted、ValidationError 等；`CellChanged` 可能需重绘单元格，参数含 `isUndo`；`RangeChanged` 在范围变化时触发 | 官方 API 页 |
| S16 | SpreadJS | https://developer.mescius.com/spreadjs/docs/spreadjs-collaboration-server | SpreadJS Collaboration Server \| JavaScript Spreadsheet \| SpreadJS | 抓取成功 | 三模块 js-collaboration / js-collaboration-ot / js-collaboration-presence；OT 协同库含 DB 适配器；presence 光标与选区高亮；`spread-sheets-collaborative` 实时同步多用户/多视图；在线状态、edit 或 view-only 权限；用户管理/版本历史 | 同上 |
| S17 | SpreadJS | https://developer.mescius.com/spreadjs/docs/excelimpexp/json | Import and Export JSON | 抓取成功 | `fromJSON` / `toJSON`；fromJSON 选项 `ignoreStyle/ignoreFormula/frozenColumnsAsRowHeaders/frozenRowsAsColumnHeaders/doNotRecalculateAfterLoad`；toJSON 选项含 `includeBindingSource/ignoreStyle/ignoreFormula/saveAsView/rowHeadersAsFrozenColumns/columnHeadersAsFrozenRows/includeAutoMergedCells/saveR1C1Formula/saveExternalSourcePivotCache`；示例 `suspendPaint` + `fromJSON` + `resumePaint` | 17.1.5 本地 `fromJSON` 返回 Promise |
| S18 | SpreadJS | https://developer.mescius.com/spreadjs/docs/excelimpexp/excelclient | Excel Import and Export | 抓取成功 | 客户端 `spread.import(file, success, error, {fileType: FileType.excel})` / `spread.export(blobCb, error, {...})`；SJS 格式在大文件加载/内存/体积上的提升；支持格式/宏/密码；特性表 validation/protected sheet/freeze/activeRow 等为 √ | 同上 |
| S19 | SpreadJS | https://developer.mescius.com/spreadjs/docs/features/spreadjs-file-format | SpreadJS File Format | 抓取成功 | `As of v16.0.0, the gc.spread.sheets.excelIo.xxx.js module has been deprecated and replaced by the enhanced gc.spread.sheets.io.xxx.js plugin.`；Workbook `open/save/export/import` 与选项 | 旧 ExcelIO 模块 v16 起 deprecated |
| M1 | Microsoft Excel | https://support.microsoft.com/en-us/excel/get-started/freeze-panes-to-lock-rows-and-columns | Freeze panes to lock rows and columns | 抓取成功 | View > Freeze Panes / Split panes；冻结所选单元格上方行与左侧列；View > Freeze Panes > Unfreeze Panes；页尾有 Excel for the web 入口 | 通用 Excel Support 页；非明确 Web 专属 |
| M2 | Microsoft Excel | https://support.microsoft.com/en-us/excel/get-started/find-or-replace-text-and-numbers-on-a-worksheet | Find or replace text and numbers on a worksheet | 抓取成功 | `Ctrl+F` 查找、`Ctrl+H` 替换；Within Sheet/Workbook；Search By Rows/By Columns；Look in Formulas/Values/Notes/Comments（Find）与仅 Formulas（Replace）；Match case；Match entire cell contents；Format；通配符 `? * ~`；Find All 结果列表 | 通用 Excel Support 页；非明确 Web 专属 |
| M3 | Microsoft Excel | https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f | Keyboard shortcuts in Excel | 抓取成功 | 正文自述为 Excel for Windows 快捷键；含 sheet 导航、多选、公式栏、Paste Special、填充、撤销重做、公式计算等完整表 | 通用 Excel/Windows 页；非 Excel for web 专属 |
| M4 | Microsoft Excel | https://support.microsoft.com/en-us/excel/sort-data-in-a-range-or-table-in-excel | Sort data in a range or table in Excel | 抓取成功 | 按文本/数字/日期/自定义列表/颜色/图标排序；默认不区分大小写；空单元格始终最后；最多 64 列多级排序；Add/Copy/Delete/Up/Down；从左到右排序（Tables 不支持）；排序警告与隐藏行列行为 | 通用 Excel Support 页；非明确 Web 专属 |
| M5 | Microsoft Excel | https://support.microsoft.com/en-us/office/apply-data-validation-to-cells-29fecbcc-d1b9-42c1-9d76-eff3ce5f7249 | Apply data validation to cells | 抓取成功 | 限制输入类型/值；Data > Data Validation；Allow Whole Number/Decimal/List/Date/Time/Text Length/Custom；Input Message；Error Alert 自定义消息与 Style；非法输入触发 Error Alert | 搜索摘要显示 Applies To 含 Excel for the web；正文为通用指引 |
| M6 | Microsoft Excel | https://support.microsoft.com/en-us/office/share-and-collaborate-with-excel-for-the-web-c72e0df7-d999-4225-b839-6fd79fc97145 | Share and collaborate with Excel for the web | 抓取成功 | Share；Can edit/Can view/Can't download；同时协作与实时更改；Share 按钮左侧显示其他编辑者姓名；彩色单元格标出各人工作位置；File > Version History；评论；Chat 临时会话 | Excel for the web 专属页 |
| M7 | Microsoft Excel | https://support.microsoft.com/en-us/office/foundations-experiences/undo-redo-or-repeat-an-action | Undo, redo, or repeat an action | 抓取成功 | 默认 100 步撤销；`Ctrl+Z`；不可撤销动作显示 Can't Undo；一次撤销多步；`Ctrl+Y`/`F4` 重做与重复；部分动作不可重复；注册表 UndoHistory；宏清空 undo 栈；更多 undo 层级增加 RAM 占用 | Office 通用页（Word/PowerPoint/Excel）；非 Web 专属 |
| G1 | Google Sheets | https://support.google.com/docs/answer/181110?hl=en | Keyboard shortcuts for Google Sheets - Computer | 抓取成功 | `Ctrl+/` 查看快捷键；`Alt+/` Tool finder；选择/导航/sheet 导航/撤销重做/查找替换/填充/复制粘贴/公式/批注/菜单快捷键；`Help > Keyboard shortcuts > Enable compatible spreadsheet shortcuts`；更改自动保存到 Drive | Computer 页；另含移动端/ChromeOS 页未引用 |
| G2 | Google Sheets | https://support.google.com/docs/answer/9060449?hl=en | Freeze, group, hide, or merge rows & columns - Computer | 抓取成功 | View > Freeze 冻结行/列；View > Freeze > No rows/No columns 取消；group/ungroup；隐藏行列；Format > Merge cells | Computer 页 |
| G3 | Google Sheets | https://support.google.com/docs/answer/3540681?hl=en | Sort & filter your data - Computer | 抓取成功 | 字母/数字排序；Data > Sort range > Advanced range sorting options；表头行与多列排序；过滤对协作者可见且可被有编辑权限者修改；按条件（自定义公式 COUNTIF/REGEXMATCH）、值、搜索、颜色过滤；底部计数；Filter views 仅查看权限可创建临时视图且不保存；一次只能应用一个 filter view；无法创建 filter 的常见原因 | Computer 页 |
| G4 | Google Sheets | https://support.google.com/docs/answer/186103?hl=en | Create an in-cell dropdown list - Computer | 抓取成功 | Data validation rules 面板；Dropdown from a range / Dropdown；Allow multiple selections（仅 chip 下拉，移动端不可多选）；非法输入默认拒绝，可在 Advanced options 设 Show a warning；Tools > Suggestion controls；右键 Dropdown 追加；Display Style Chip/Arrow/Plain text | Computer 页；内容以 in-cell dropdown 为限 |
| G5 | Google Drive | https://support.google.com/drive/answer/2494822?hl=en | Share and manage access to files and folders in Google Drive - Computer | 抓取成功 | Viewer/Commenter/Editor 角色；单文件最多 600 个独立邮箱；单个 Google 文件同时最多 100 个打开标签页/设备活跃编辑；链接共享、到期日、禁止下载/复制/打印、禁止 Editor 共享、所有权转移 | Google Drive 共享页；不是 Sheets 实时协同 UI 专页 |
| O1 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor | Spreadsheet Editor | 部分 | FetchURL 仅返回顶部 banner/导航，正文为动态内容未提取；WebSearch 摘要显示目录含 Freezing rows and columns、Sorting and filtering data、Spreadsheet Editor Keyboard shortcuts 等 | 基页面抓取不完整；改用子页 |
| O2 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts | Keyboard shortcuts | 抓取成功 | 完整快捷键表：文件/查找替换/评论/保存/选项卡/导航/多选/撤销重做/剪贴板/Paste Special/公式/筛选/缩放/格式化；F2 在禁单元格内编辑时把插入点移到公式栏；Ctrl+Shift+L 筛选；Alt+Down 打开筛选窗口 | Spreadsheet Editor 官方 Help Center |
| O3 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/sort-data | Sorting and filtering data | 抓取成功 | 升序/降序；单列/部分选区触发 Expand selection 询问；右键排序与按颜色排序；Number/Text filter；Top 10；And/Or；状态栏“25 of 80 records filtered”；过滤行在自动填充/格式化/删除/复制粘贴时仅影响可见行且不等同手动隐藏；Custom Sort 多级/方向/表头/Sort on；Reapply/Clear/Remove | Spreadsheet Editor 官方 Help Center |
| O4 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/freeze-rows-and-columns | Freezing rows and columns | 抓取成功 | 选“要锁定行的下一行、要锁定列的右侧列”；View > Freeze Panes 预设 Freeze Panes/Top Row/First Column；默认绿色细线；Show frozen panes shadow；Unfreeze Panes | Spreadsheet Editor 官方 Help Center |
| O5 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/tools-and-settings/search | Search and Replace functions | 抓取成功 | 搜索图标或 Ctrl+F 打开小 Find 面板；Ctrl+H 打开完整 Find/Replace；Within 活动 Sheet/整个 Workbook/指定范围；按行/按列；Look in Value/Formulas；Case sensitive；Entire cell contents；匹配高亮并列于左侧 | Spreadsheet Editor 官方 Help Center |
| O6 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/data-validation | Data validation | 抓取成功 | Data > Data Validation；Settings/Input Message/Error Alert；应用到同设置的其他单元格；Allow Any value/Whole number/Decimal/List（可隐藏 in-cell dropdown）/Date/Time/Text length/Other(formula)；Data 条件；Input Message；Error Alert Style Stop/Alert/Message | Spreadsheet Editor 官方 Help Center |
| O7 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/collaborative-editing | Co-editing spreadsheets in real time | 抓取成功 | Fast / Strict 两种模式；Co-editing Mode 在 Advanced Settings 或 Collaboration 选项卡；顶部用户数、Chat 用户列表；Fast 实时显示更改但不可 Redo 最后撤销操作，彩色边框与悬停姓名；Strict 需 Save 接受，虚线边框、sheet tab 红点、保存后更新提示；Live Viewer mode 需 Show changes from other users；Anonymous 可协作 | Spreadsheet Editor 官方 Help Center |
| O8 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/basic-operations/copy-paste-data | Cutting/copying/pasting data, importing text | 抓取成功 | 在线版 Ctrl+X/C/V 仅用于跨表格/程序复制粘贴，桌面版可用于任意复制粘贴；拖放移动；Paste Special 仅 Strict 协同模式可用；Paste Special 字母选项与高级 Paste/Operation/Transpose/Skip blanks；Source/Destination formatting；分隔文本 Text Import Wizard / Text to Columns；Auto Fill 与 Series 对话框及右键拖拽菜单 | Spreadsheet Editor 官方 Help Center |

## 4. 失败项与证据缺口

### 4.1 抓取/检索失败（实际 HTTP 404 或工具错误）

| # | 产品 | URL / 查询 | 结果 | 说明 |
|---|---|---|---|---|
| F1 | Google Sheets | https://support.google.com/docs/answer/97741?hl=en | HTTP 404 | 尝试查找 Find/Replace 官方页失败 |
| F2 | Google Sheets | https://support.google.com/docs/answer/9610749?hl=en | HTTP 404 | 尝试查找 Data Validation 官方页失败 |
| F3 | Google Sheets | https://support.google.com/docs/answer/7551476?hl=en | HTTP 404 | 尝试查找 Fill/Series 官方页失败 |
| F4 | Google Sheets | https://support.google.com/docs/answer/2494822?hl=en | HTTP 404 | 尝试查找 Sheets 共享/协同官方页失败（后改用 Drive 页 G5，但非 Sheets 实时协同 UI 专页） |
| F5 | Google Sheets | https://support.google.com/docs/answer/9212567?hl=en | HTTP 404 | 尝试查找官方页失败 |
| F6 | Google Sheets | https://support.google.com/docs/answer/7494970?hl=en | HTTP 404 | 尝试查找 Find/Replace 官方页失败 |
| F7 | 多产品 | 多次 `site:` 限定 WebSearch（SpreadJS 多处 site 查询、Google Sheets 多处 site 查询、ONLYOFFICE 部分查询） | 无结果或偏离 | 未能直接命中部分官方专页 |
| F8 | Microsoft Excel | WebSearch 查找官方 fill handle / series 专页 | 仅返回论坛/第三方结果 | 未找到 Microsoft 官方 fill handle/序列填充专页；仅以键盘页的 Ctrl+D/Ctrl+E/Ctrl+Enter 作为官方证据 |
| F9 | SpreadJS | `https://developer.mescius.com/spreadjs/docs/v17/...` 版本化路径（前序核对） | 返回 JSON 标签数组等非文档内容 | 无法使用 v17 路径取得 17.1.5 版本化用户指南；本次全部改用无版本号官方路径 |
| F10 | SpreadJS | 未抓取 Designer Find and Replace 正文 | 仅搜索命中 | 本报告未引用该页正文 |

### 4.2 页面抓取不完整

| # | 产品 | URL | 结果 | 影响 |
|---|---|---|---|---|
| P1 | ONLYOFFICE | https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor | 仅返回顶部 banner/导航 | 基页面不能作为正文证据；改用具体子页 O2–O8 |
| P2 | SpreadJS | 多个用户指南页 | 页面顶部显示 `(Showing Draft Content)`，且为当前最新无版本号路径 | 不能视为 17.1.5 版本化快照；17.1.5 精确签名仅以本地 `.d.ts` 只读核对部分为准 |

### 4.3 官方页面缺口（未取得对应专题证据）

1. **Google Sheets**
   - 未取得 Find/Replace 官方详细页；仅快捷键页 `Ctrl+F`/`Ctrl+H`。
   - 未取得 Data Validation 全量验证类型官方页；仅取得 `Create an in-cell dropdown list`（G4）。
   - 未取得 Fill handle / Series 官方页；仅快捷键页 `Ctrl+Enter`/`Ctrl+D`/`Ctrl+R`。
   - 未取得 Sheets 实时协同 UI（在线成员光标、选区高亮、版本历史入口）官方专页；仅取得 Google Drive 共享权限页（G5）和键盘页的 `Ctrl+Alt+Shift+H`（Open revision history）。
   - 未取得性能官方页。
2. **Microsoft Excel**
   - 未取得 Microsoft 官方 fill handle / series 专页。
   - 未取得 Excel for the web 筛选专页；仅取得通用 Excel 排序页（M4）。
   - 未取得 Excel for web 专属完整快捷键页；M3 自述为 Excel for Windows；版本/平台差异未验证。
   - 未取得 Excel 性能最佳实践官方页；仅 Undo 页提到 undo 层级与 RAM/性能关系。
   - M1/M2/M4/M5/M7 为通用 Excel 或 Office 支持页，不全是 Excel for the web 专属；M5 的 Applies To 含 Excel for the web 来自搜索结果摘要，未逐字验证页面标签；M6 为明确的 Excel for the web 页。
3. **SpreadJS**
   - 未单独抓取冻结行/列用户指南页；仅 Worksheet API 与基线项目调用。
   - 未单独抓取排序/筛选用户指南页；仅 API 方法名与基线项目事实。
   - 未抓取专门的键盘快捷键用户指南页。
   - 未抓取公式栏 UI（formula bar）专题指南；仅单元格/公式 API 与 `setFormula` 页。
   - 未抓取 `suspendDirty`/`resumeDirty` 专题正文。
   - 未抓取 SpreadJS 性能基准或实测数据。
4. **ONLYOFFICE**
   - 未取得基页面完整正文（P1）；子页覆盖键盘、冻结、排序筛选、查找替换、数据验证、协同、复制粘贴与填充。
   - 未取得 ONLYOFFICE 性能官方页。
   - 未取得 ONLYOFFICE 撤销重做独立专题页；仅键盘表与协同页 Fast mode 说明。

## 5. SpreadJS 17.1.5 组件 API 映射汇总（仅事实映射）

> 以下仅为“常见编辑交互 -> 官方文档/API 页列出的 SpreadJS 组件 API”映射，不是实现方案。标注 `[17.1.5 本地核对]` 的签名来自基线仓库 `frontend/node_modules/@grapecity/*` 的 `.d.ts` 只读核对；其余来自官方无版本号文档/API 页。

| 编辑交互 | SpreadJS 组件 API / 事件 | 官方证据来源 | 备注 / 限制 |
|---|---|---|---|
| 多 Sheet 新增/删除/数量 | `Workbook.addSheet`、`Workbook.removeSheet`、`Workbook.setSheetCount`、`getSheet`、`getSheetCount`、`getSheetFromName`、`changeSheetIndex`、`Worksheet.name` | S1、S2 | 工作簿内重名或特殊字符抛错 |
| Sheet 显隐与 veryHidden | `Worksheet.visible(...)`、`SheetTabVisible.veryHidden` | S1 | veryHidden 不可通过 UI 恢复为可见；不能设为活动表、不能选择、查找替换不可检索、GoTo 不影响、超链接不可引用、不能打印 |
| Sheet 激活/切换 | `Workbook.setActiveSheet(name)`、`setActiveSheetIndex(value)`、`getActiveSheet`、`getActiveSheetIndex`；`Events.ActiveSheetChanging`、`Events.ActiveSheetChanged` | S1、S2、S15 | `setActiveSheet(name)` 对大小写敏感且仅可见表；Changing 可 cancel；Changed 提供 `oldSheet`/`newSheet` |
| 范围选择/多范围 | `Worksheet.selectionPolicy(SelectionPolicy.MultiRange)`、`addSelection(row,col,rowCount,colCount)`、`getSelections()`、`setSelection(...)`；`Events.SelectionChanging` / `SelectionChanged` | S3、S15 | `getSelections()` 返回每项 `row/rowCount/col/colCount` |
| 单元格读写 | `getCell(...).text()` / `value()`、`setText`、`setValue`、`getText`、`getValue`、`getArray`、`setArray` | S3、S9 | 批量大数据用 `setArray` 而非逐格 `setValue` |
| 公式与公式栏数据 | `getFormula`、`setFormula`、`hasFormula`、`Worksheet.getCell(...).formula()` | S3、S4 | 含公式单元格设新值前须清公式；本任务未抓 SpreadJS 公式栏 UI 指南 |
| 查找/搜索 | `Workbook.search(SearchCondition)`、`SearchFoundFlags`、`SearchFlags`、`SearchOrder`、`SearchCondition.startSheetIndex/endSheetIndex` | S5 | 可搜索 values/formulas/tags/comments；支持 ignoreCase、通配符、搜索顺序、起止 sheet |
| 替换 | 本任务抓取的 SpreadJS 文档仅明确 `SearchCondition`/`SearchFoundFlags` 等搜索 API；Designer 提供 Find and Replace 对话框 | S5、S6 | 未抓取 Designer 正文与专属 Replace API 页；不编造 replace API |
| 填充柄/拖拽填充 | `Worksheet.options.allowUserDragFill`、`Worksheet.fillAuto(startRange, targetRange, {fillType, series, fillDirection, unit, step, stop})`；`Events.InvalidOperation`（`invalidType == InvalidOperationType.dragFill`，含 `fillRange`） | S7 | 目标含 spanned cell 时不支持；不作用于条件格式或过滤范围 |
| 复制/剪切/粘贴 | `Workbook.options.cutCopyIndicatorVisible`、`cutCopyIndicatorBorderColor`、`copyPasteHeaderOptions`、`clipBoardOptions`；`Workbook.commandManager().execute({ cmd: "clipboardPaste", ... })`；`Events.ClipboardChanging`、`ClipboardPasting`（`args.cancel`）、`ClipboardPasted` | S11、S15 | 粘贴时活动单元格成为目标范围首格；多范围同行列数可粘贴到单块；复制单范围/行时不含过滤行，剪切包含过滤行 |
| 排序 | `Worksheet.sortRange(...)` | S2（API 列表） | 未抓取排序用户指南专题原文 |
| 筛选 | `Worksheet.rowFilter` | S2（API 列表） | 未抓取筛选用户指南专题原文；`protectionOptions.allowFilter` 可控制保护下筛选 |
| 撤销/重做 | `Workbook.options.allowUndo`、`Workbook.undoManager()`、`UndoManager.maxSize(...)`、`getUndoStack()`、`getRedoStack()`；自定义命令 `startTransaction` / `undoTransaction` / `endTransaction` | S12 | `fromJSON` 与 `UndoManager` Undo/Redo 在 CommandManager execute 中调用不可撤销；排序/筛选下拉、选择范围、导航、滚动、新 tab 不可撤销 |
| 数据验证（列表/数值/日期/文本/公式） | `DataValidation.createListValidator`、`createFormulaListValidator`、`createFormulaValidator`、`createNumberValidator`、`createDateValidator`、`createTextLengthValidator`；`DataValidator.inCellDropdown()`；`Worksheet.setDataValidator` / `getDataValidator`；`CellRange.validator` | S8、S3 | 列表下拉自动弹出，输入前缀过滤不区分大小写；`inCellDropdown()` 控制单元格内下拉 |
| 非法数据提示 | `Workbook.options.highlightInvalidData = true`；`Events.ValidationError` | S8、S15 | ValidationError 在应用到单元格的值无效时触发 |
| 冻结行列 | `Worksheet.frozenRowCount(...)`、`Worksheet.frozenColumnCount(...)` | S2（API 列表）、基线只读 `frontend/src/utils/excel.ts:347` | 本任务未抓 SpreadJS 冻结专题指南 |
| 保护/只读 | `Worksheet.options.isProtected`、`Worksheet.options.protectionOptions`（`allowInsertRows`、`allowDeleteRows`、`allowSelectLockedCells`、`allowSort`、`allowFilter` 等）、`protect(password)`、`unprotect(password)`、`hasPassword()`、`locked`；`style.hidden` / `CellRange.hidden` | S13 | 锁定单元格仍可复制；PivotTable 保护仅限制 UI 级操作，API 修改不受限 |
| 协同编辑 | SpreadJS Collaboration Server：`js-collaboration`、`js-collaboration-ot`、`js-collaboration-presence`、`spread-sheets-collaborative`；presence 光标位置/选区高亮；在线状态；edit / view-only 权限；用户管理、版本历史 | S16 | 基线项目当前未集成 SpreadJS 协同 |
| 事件绑定与状态 | `Events.bind` / `unbind` / `unbindAll`；事件参数 `action`、`isUndo`、`cancel`；Changing/Ending 可取消，Changed/Ended 不可取消 | S14 | 建议避免高频事件重处理；销毁/重建后移除处理器（官方原文要点） |
| 批量数据/绘制性能 | `setArray`、`getArray`、`Workbook.suspendPaint` / `resumePaint`、`suspendEvent` / `resumeEvent`、`suspendDirty` / `resumeDirty` | S9、S10、S2 | `suspendPaint`/`resumePaint` 使全部修改完成后只绘制一次；无实测性能数据 |
| 前后端/文件导入导出背景 | `Workbook.fromJSON` / `toJSON`；`spread.import` / `spread.export`；Workbook `open/save/export/import` | S2、S17、S18、S19 | 17.1.5 本地 `fromJSON` 返回 `Promise<any>`；`gc.spread.sheets.excelIo.xxx.js` 自 v16.0.0 deprecated，替换为 `gc.spread.sheets.io.xxx.js` |

## 6. 基线项目只读事实（与本次交互调研相关的既有用法）

> 仅记录基线仓库已有的 SpreadJS 调用事实，用作“组件 API 映射”对照；不构成方案。所有路径以 `本仓/` 为根。

- 依赖版本：`frontend/package.json:18-20` 与 `frontend/yarn.lock:345-361` 均为 `17.1.5`（`@grapecity/spread-excelio`、`@grapecity/spread-sheets`、`@grapecity/spread-sheets-resources-zh`）；本地 `frontend/node_modules/@grapecity/*` 同版本。
- `frontend/src/components/SpreadGrid.vue`：
  - `new Workbook(host)`、`fromJSON`、`toJSON`
  - `getActiveSheet` / `getSheetCount` / `getSheet`
  - `sheet.clear(..., viewport, StorageType.data)`
  - `suspendPaint` / `resumePaint`
  - `getCell` / `getValue` / `getArray` / `setArray` / `setValue`
  - `setColumnWidth`、`frozenRowCount`
  - `options.selectionBackColor`
  - `getCell(...).validator`
  - `Events.CellChanged` / `RangeChanged` / `RowChanged` / `SelectionChanged`
  - `getSelections`
  - `sheet.options.isProtected = props.readOnly`
  - `destroy`
  - `SpreadGrid.vue:460`：调用 `instance.fromJSON(json)` 且未 `await`（17.1.5 `fromJSON` 返回 `Promise<any>`）
- `frontend/src/utils/excel.ts`：
  - 使用隐藏 Workbook、`addSheet`、`meta.visible(false)`
  - DataValidation 四个 validator
  - `buildTemplateWorkbookJson`
  - `buildRowsXlsxBlob` 自写 OOXML + JSZip
  - `excel.ts:347`：`sheet.frozenRowCount(1)`
- `frontend/src/utils/spreadjs.ts`：动态 import + `CultureManager.culture('zh-cn')` / LicenseKey。
- `frontend/src/utils/sheet-tools.ts`：仅窄 `SheetAdapter` 类型契约（批量 `setArray`、`getArray`、`markCells`/`clearMarks`、identity/version），不承载工具内核。
- `frontend/src/views/ExcelEditorView.vue`：多配置 tab 是页面级 `activeDefCode` + 单个 `<SpreadGrid :key>`，不是同一个 SpreadJS Workbook 内切换 sheet。
- `frontend/src/views/ExportWizardView.vue`：每个结果 tab 一个独立 SpreadGrid。
- 基线源码中未检出以下 SpreadJS API 调用：`setFormula` / `getFormula` / `hasFormula`、`undoManager` / `commandManager` / `allowUndo`、`protectionOptions` / `locked()` / `protect()` / `unprotect()`。
- 基线源码/依赖中未检索到 SpreadJS Collaboration 相关集成代码或依赖。

## 7. NOT_RUN / 边界声明

- 未在浏览器或真实在线服务中操作 SpreadJS、Excel for the web、Google Sheets、ONLYOFFICE，所有结论仅来自静态官方文档与只读源码/类型声明的检索。
- 未验证各官方文档描述行为在具体浏览器、版本、账号权限、区域设置下的实际差异。
- 未执行任何性能测量、基准测试或容量测试。
- 未抓取第 4 节列出的全部缺口页面；未将第三方/论坛内容作为官方原文引用。
- 未修改基线仓库、未提交、未派发子 agent。
- 未覆盖同目录已有文件 `RAW-SPREADJS.md`、`RAW-MICROSOFT-GOOGLE.md`、`RAW-ONLYOFFICE-OPENSOURCE.md`、`RAW-AI-UX-PRIVACY.md`。
