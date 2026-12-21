# Excel 在线编辑 AI 交互官方调研总结（K3.1 Pro，Revision 2）

- 调研日期：2026-12-21；依据 `K31-REVIEW.md` 与 `K31-REREVIEW.md` 修订日期：2026-12-22（Asia/Shanghai）
- 撰写身份：`agent-2036`，`kimi-code/k3.1-pro`
- 固定技术约束：GrapeCity Spread.Sheets **17.1.5**，不替换组件，不引用高版本 AI 能力作为本版本能力。
- 必读原始资料：`RAW-SPREADJS.md`、`RAW-MICROSOFT-GOOGLE.md`、`RAW-ONLYOFFICE-OPENSOURCE.md`、`RAW-AI-UX-PRIVACY.md`、`RAW-LATEST-AI-INTERACTION.md`、`RAW-EDITOR-UX.md`。
- 补充官方取证：SpreadJS 排序与筛选专题页；17.1.5 精确签名同时以基线安装包 `gc.spread.sheets.d.ts` 复核。
- 本文是调研总结，不是实施计划。项目适配裁决仅用于划清事实与设计的边界，完整规范见 `SPEC-K31.md`。

## 1. 证据分级与版本口径

本文严格区分以下四类：

1. **最新 AI 交互**：官方产品帮助、发布说明、官方博客或固定 commit 的官方源码能够直接证明的自然语言入口、计划、确认、执行、审阅和撤销行为。
2. **普通 API / 普通编辑交互**：表格组件或平台公开 API、非 AI 用户指南能够证明的范围读写、公式、填充、查找、剪贴板、排序筛选、验证和撤销能力。普通 API 的存在不等于 AI 产品已经采用同一交互。
3. **无法证明项**：官方资料未公开的内部 payload、跨 sheet 自动选择规则、原子回滚、错误恢复等；统一写“无法证明”，不从功能名称外推。
4. **项目自定义裁决**：由本项目的保密、大数据、现有独立 Workbook 页面结构和固定 17.1.5 约束决定，绝不称为“业界标准”。

SpreadJS 官方网页多数是无版本号的当前文档，部分含 Draft 或更高版本内容，不能当作 17.1.5 快照。本文仅在官方当前页与 17.1.5 本地类型声明相互吻合时给出精确签名；官方 API 页明确记载 `Workbook.fromJSON` 自 17.0.0 起返回 Promise、17.1.0 起参数改为 `IDeserializationOptions`，17.1.5 声明为 `fromJSON(workbookData: Object, deserializationOptions?: IDeserializationOptions): Promise<any>`。版本依据：[Workbook API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook)、[Import and Export JSON](https://developer.mescius.com/spreadjs/docs/excelimpexp/json)。

## 2. 最新 AI 交互：官方能够证明的事实

### 2.1 Microsoft Copilot in Excel

| 主题 | 官方事实 | 官方来源 |
| --- | --- | --- |
| 入口与命名 | 原 Agent Mode 已并入常规 Copilot，入口包括 Copilot 侧栏和 Tools > Edit with Copilot；发布说明支持 Windows、Web、Mac。 | [Get started editing with Copilot in Office](https://support.microsoft.com/en-us/office/copilot-frontier/get-started-editing-with-copilot-in-office)、[Microsoft 365 Copilot release notes](https://learn.microsoft.com/en-us/copilot/improve/release-notes) |
| 三种模式 | Edit 直接编辑；Plan 先给出方法供 review/confirm；Chat only 只分析、不改工作簿。Plan 不是所有请求的强制前置步骤。 | [Get started with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel) |
| 常用写入 | 官方列出增删重命名 sheet、修改单元格和范围、数据验证、公式及跨多个 sheet 计算、排序筛选等；多步任务包括 reshaping data、merging sheets。 | [Get started with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel) |
| 范围表达 | 官方建议用户在提示中写明 columns 或 ranges；这不能证明内部采用何种 A1/AST 解析协议。 | [Copilot in Excel tips](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips) |
| Edit 确认时点 | Edit 模式“without a separate approval step”，改动先进入工作簿，之后审阅；不能把 Review edits 描述为写入前预览。 | [FAQ about Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel)、[Review and undo edits made by Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo) |
| 变更审阅 | Review edits 按单次 request 列出变更，可跳到受影响 cells/ranges/objects；Hide edits 只关闭列表和高亮，不撤销。该能力仍在分批推出。 | [Review and undo edits made by Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo) |
| 撤销边界 | 可用时支持 Undo this edit / Undo all；Undo all 只针对该请求，不跨请求，也不等于 Version History。工作簿继续变化后，撤销可能不可用。 | [Review and undo edits made by Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo) |
| 变更定位与历史 | 聊天响应中的链接可导航到新 sheet、table、range 等；历史查询可按 worksheet/range/cell/time period 缩小，但只覆盖 change history 中受支持的记录。 | [Microsoft 365 Copilot release notes](https://learn.microsoft.com/en-us/copilot/improve/release-notes)、[Review the change history of your workbook with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-change-history) |
| 数据源与权限 | Web / Work 数据源可由用户控制；Work source 要显式选择确认，新聊天重置授权。Copilot 只呈现用户至少有 view 权限的组织数据，并保存 prompt/response/citations 供活动历史和审计。 | [Copilot in Excel data sources](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-data-sources)、[Data, Privacy, and Security for Microsoft Copilot](https://learn.microsoft.com/en-us/copilot/plan/microsoft-365-copilot-privacy) |
| 跨工作簿 | 官方证明可从其他工作簿导入数据，但未证明可在一次 AI 请求中跨多个工作簿任意写入或提供跨簿原子事务。 | [Get started with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel) |

**边界结论**：Microsoft 官方证明“计划确认”和“直接编辑后审阅”并存；不能据此宣称所有主流产品都强制写入前确认，也不能宣称所有 AI 编辑都能无条件撤销。

### 2.2 Google Sheets Gemini / AI function / Fill with Gemini

| 主题 | 官方事实 | 官方来源 |
| --- | --- | --- |
| Build 侧栏 | 右侧 Build 侧栏接受自然语言，可提出澄清问题；用户审阅计划和 template outline。2026-04-22 公告明确“construct a plan for your approval, and then build”。 | [Build or edit entire spreadsheets with Gemini in Sheets](https://support.google.com/docs/answer/16959434)、[Build and edit complex spreadsheets with Gemini in Google Sheets](https://workspaceupdates.googleblog.com/2026/04/build-and-edit-complex-spreadsheets-with-Gemini-in-Google-Sheets.html) |
| 停止与重启 | 侧栏提供 Stop；提交新 prompt 会重新开始新 sheet 的生成过程。具体拒绝/编辑计划按钮及逐项变更确认未被完整公开。 | [Build or edit entire spreadsheets with Gemini in Sheets](https://support.google.com/docs/answer/16959434) |
| AI function 上下文 | `=AI()` / `=Gemini()` 只返回文本；官方明确 AI function 不能访问整个 spreadsheet 或 Drive 其他文件，需要把上下文放入当前 spreadsheet 并通过可选 range 提供。 | [Use the AI function in Google Sheets](https://support.google.com/docs/answer/15877199) |
| 显式插入与归属 | 用户选择含 AI function 的单元格后点击 Generate and Insert / Refresh and Insert；插入在版本历史中归属该用户。 | [Use the AI function in Google Sheets](https://support.google.com/docs/answer/15877199) |
| AI function 撤销 | 官方明确“不能 undo/redo your function”，只能 regenerate；该限制属于 AI function，不能外推到 Build 侧栏，也不能用 Google Slides 的撤销说明替代 Sheets 证据。 | [Use the AI function in Google Sheets](https://support.google.com/docs/answer/15877199) |
| Fill 入口 | 支持拖拽入口和对空的多格选区执行 Fill / custom prompt；它是 AI function 的入口，受 Smart features 开关控制。 | [Effortlessly automate data entry in Google Sheets using Fill with Gemini](https://workspaceupdates.googleblog.com/2026/04/effortlessly-automate-data-entry-in-Google-Sheets-using-Fill-with-Gemini.html) |
| 限额表述差异 | AI function 帮助页写一次只生成前 350 个选中函数单元格；2026-10-28 Fill 公告写每请求最多 3,000 cells。两者是不同页面/功能表述，不能合并成统一配额。 | [Use the AI function in Google Sheets](https://support.google.com/docs/answer/15877199)、[Fill with Gemini: cell-level citations and larger requests](https://workspaceupdates.googleblog.com/2026/10/fill-with-gemini-now-provides-cell-level-citations-for-web-sources-and-supports-larger-requests.html) |
| 隐私 | Gemini 会访问客户数据以分析 Sheet，遵循用户权限；Sheets 的 Fill / AI functions 禁用跨应用 grounding。官方没有声称只发送 schema 而不发送真实单元格数据。 | [Generative AI in Google Workspace Privacy Hub](https://support.google.com/a/answer/15706919?hl=en) |

### 2.3 ONLYOFFICE AI Tools / 官方 AI plugin

- 官方 v10 资料称 AI Tools 已内置且默认不连接模型；较早或并行资料仍称 AI plugin，inline agent 标为 beta，版本与命名不能混为同一稳定规范。[Enabling AI in Docs](https://helpcenter.onlyoffice.com/ai/installation/cloud/configuration)、[AI inline agent](https://helpcenter.onlyoffice.com/ai/gettingstarted/onlyoffice-and-artificial-intelligence/ai-inline-agent)
- 固定官方源码 `onlyoffice.github.io` commit `828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3` 的 AI plugin 3.2.3 中，`fillMissingData` 使用 active sheet 的 selection 或显式 A1 range，把范围内**真实值转 CSV 发给 AI**，随后写回并高亮；没有跨 sheet 参数。[fill-missing-data.js](https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/fill-missing-data.js)
- 同一源码的 functionCalling 由 `callFunc` 直接执行，未找到强制写入前 confirm/approve/preview；chat 中可折叠查看 tool call 参数和结果。[helperFuncs.js](https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/scripts/helpers/helperFuncs.js)、[chat.js](https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/scripts/chat.js)
- `fillMissingData` 与 `formatTable` 使用 `StartAction` / `EndAction` 的 `GroupActions` 包裹操作，证明动作分组，不等于证明统一的 AI 撤销政策。[format-table.js](https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/format-table.js)
- 官方 Cleaning data 指南反而明确“AI provides guidance, not automation”，由用户应用内置功能；这说明 ONLYOFFICE 不同入口的自动化程度不同，不能概括成单一交互范式。[Cleaning data with AI](https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor/ai-cleaning-data)

### 2.4 其他官方参照

- Zoho Sheet Zia 的先前官方正文见 `RAW-LATEST-AI-INTERACTION.md`，记录侧栏、选区上下文、推荐结果查看及手动拖放公式/对象；2026-12-22 独立复核时该 URL 仅返回页面脚本，WebSearch 官方摘要只补充支持“公式可拖放到所选单元格”。因此本条保留先前取证边界，不把“AI 不直接写单元格”或统一计划/撤销流程提升为独立复核后的强结论。[Zia recommended charts and pivots](https://help.zoho.com/portal/en/kb/sheet/getting-data-analysis-done/articles/get-ai-recommended-charts-and-pivots-for-your-data)
- Univer 官方文档证明 workbook 可含多个 worksheet、Facade API 支持读写，且核心公式引擎的跨 workbook 计算要求相关 workbook 加载到同一 Univer 实例并共享计算环境；它不是 SpreadJS 能力证据。[Univer Sheets API](https://docs.univer.ai/guides/sheets/features/core/sheets-api)、[Univer Formula](https://docs.univer.ai/guides/sheets/features/core/formula)
- SpreadJS **v19** 才有官方 optional AI Assistant add-on 的发布说明；不能将该 AI Formula Editor、AI PivotTable 或 AI Worksheet Functions 归到 17.1.5。[SpreadJS v19 release](https://developer.mescius.com/spreadjs/releases/spreadjs-19)

## 3. 普通 API 与普通编辑交互：可复用的事实

### 3.1 Spread.Sheets 17.1.5 能力基线

下表是组件能力，不是 AI 交互承诺。签名与 17.1.5 类型声明一致；官方网页版本限制见第 1 节。

| 能力 | 17.1.5 精确 API 基线 | 官方依据与关键限制 |
| --- | --- | --- |
| Workbook 多 sheet | `getSheet(index)`、`getSheetCount()`、`getSheetFromName(name)`、`getActiveSheet()`、`setActiveSheet(name)`、`setActiveSheetIndex(index)`、`addSheet(index, sheet?)`、`removeSheet(index)` | `setActiveSheet` 名称大小写敏感且只能激活可见 sheet；重名/特殊字符会报错。[Work with Worksheets](https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets)、[Workbook API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook) |
| 选区与定位 | `getSelections(): Range[]`、`addSelection(row,column,rowCount,columnCount)`、`setSelection(...)`、`setActiveCell(row,col)`、`showCell(row,col,verticalPosition,horizontalPosition)` | `Range` 构造为 `(r,c,rc,cc)`，坐标为 0 基加行列数量。[Work with Cells](https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells)、[Worksheet API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet) |
| 单格/范围读写 | `getValue`、`setValue`、`getText`、`setText`、`getArray(row,column,rowCount,columnCount,getFormula?)`、`setArray(row,column,array,setFormula?)` | 官方建议大量数据使用 `setArray` 而非逐格 `setValue`。[Work with Cells](https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells)、[Set Large Amounts of Data](https://developer.mescius.com/spreadjs/docs/BestPractices/SettingLargeAmountsofData) |
| 记录追加 | `addRows(row,count,sheetArea?)` | 17.1.5 类型声明存在该 API，但当前 AI 仅允许每条至少一个字段含非空新值的末尾追加；新增空行拒绝，`insert_rows/delete_rows` 因行结构恢复不可完整证明而关闭。[Worksheet API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet) |
| 公式/跨 sheet | `getFormula(row,col,sheetArea?)`、`setFormula(row,col,value,sheetArea?)`、`setArray(..., true)` | 支持 `=Average('Math - Grade 5'!C5:G5)`；含公式单元格写新值前须处理原公式。[Set Formulas](https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas)、[Work with Cells](https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells) |
| 填充 | `fillAuto(startRange, wholeRange, options)`，`IFillOptions` 含 `fillType/series/direction?/step?/stop?/unit?` | 支持 linear、growth、date、automatic；目标含 spanned cell 不支持，且不作用于 conditional format 或 filtered range。[Drag Fill](https://developer.mescius.com/spreadjs/docs/features/cells/AutoFillData/dragfill) |
| 查找 | `Workbook.search(searchCondition)` / `Worksheet.search(...)`；`SearchCondition` 支持 sheet 起止索引、block range、searchTarget、searchFlags、searchOrder | 可搜索 text/values/formulas/tags/comments。官方当前资料未证明独立通用 Replace API，替换应由搜索定位与受控写入组合。[Search Data](https://developer.mescius.com/spreadjs/docs/features/workbook/searching) |
| 复制粘贴 | `workbook.commandManager().execute({cmd:"clipboardPaste", sheetName, fromSheet, fromRanges, pastedRanges, isCutting, clipboardText, pasteOption})` | `ClipboardPasteOptions` 含 `all/values/formulas/validation` 等；粘贴可用事件取消。[Clipboard Operations](https://developer.mescius.com/spreadjs/docs/features/workbook/clipboard) |
| 排序 | `sortRange(row,column,rowCount,columnCount,byRows,sortInfo,sortOption?): boolean`；值排序项 `{index, ascending}`，选项含 `ignoreHidden?/groupSort?` | 支持多个 sort keys；隐藏行行为必须显式决定。[Sort Data](https://developer.mescius.com/spreadjs/docs/features/sort-data/sorting) |
| 筛选 | `rowFilter(new HideRowFilter(new Range(...)))`、`addFilterItem(col,condition)`、`filter(col?)`、`unfilter(col?)`、`reset()` | 支持按条件筛选并隐藏不匹配行。[Filter Rows](https://developer.mescius.com/spreadjs/docs/features/rows-columns/filter) |
| 数据验证 | `setDataValidator` 单格/范围两个重载、`getDataValidator`；`createListValidator`、`createFormulaListValidator`、`createFormulaValidator`、`createNumberValidator`、`createDateValidator`、`createTextLengthValidator` | 支持输入/错误消息、`highlightInvalidData` 和 `ValidationError`；程序写入后的业务校验仍需应用负责，不能只依赖 UI 阻止。[Data Validation](https://developer.mescius.com/spreadjs/docs/features/datavalidate) |
| 撤销/重做 | `workbook.options.allowUndo`、`workbook.undoManager()`；`UndoManager.undo()/redo()/canUndo()/canRedo()/maxSize()`；自定义命令 `GC.Spread.Sheets.Commands.startTransaction/endTransaction/undoTransaction` | 排序/筛选下拉、选择、导航、滚动等不等于可撤销数据写入；`fromJSON` 在 CommandManager execute 中不可撤销。[Undo and Redo](https://developer.mescius.com/spreadjs/docs/features/worksheet/undo) |
| 事件与状态 | `ActiveSheetChanging/Changed`、`SelectionChanged`、`CellChanged`、`RangeChanged`、`ValidationError`；Changing 类可 cancel | 高频事件避免重处理；sheet 重建后需解除旧 handler。[Events](https://developer.mescius.com/spreadjs/docs/scevents)、[Events API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Events) |
| 批量绘制 | `suspendPaint()` / `resumePaint()`，另有 `suspendEvent()` / `resumeEvent()` | 成对调用可减少批量变化的重绘；不等于事务、权限或撤销保证。[suspendPaint and resumePaint](https://developer.mescius.com/spreadjs/docs/BestPractices/UsingsuspendPaintandresumePaint) |
| JSON 生命周期 | `fromJSON(...): Promise<any>`、`toJSON(...): Object` | 必须等待 fromJSON Promise 完成后再读取 sheet、绑定事件或允许编辑。[Workbook API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook) |

### 3.2 普通在线编辑器交互证据

- Excel、Google Sheets、ONLYOFFICE 都有范围选择、填充、复制粘贴、查找替换、排序筛选、数据验证和撤销等普通交互，但平台、快捷键及边界不同，不能把 Windows Excel 快捷键表当作 Web 专属规范。[Excel keyboard shortcuts](https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f)、[Google Sheets keyboard shortcuts](https://support.google.com/docs/answer/181110?hl=en)、[ONLYOFFICE keyboard shortcuts](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/keyboard-shortcuts)
- Excel 查找支持 Sheet / Workbook 范围、按行列搜索、值/公式等目标和 Replace / Replace All；ONLYOFFICE 另外明确支持 Specific range。这是查找 UX 参照，不是 SpreadJS Replace API 证据。[Excel Find or Replace](https://support.microsoft.com/en-us/excel/get-started/find-or-replace-text-and-numbers-on-a-worksheet)、[ONLYOFFICE Search and Replace](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/tools-and-settings/search)
- Google Sheets 普通过滤可被有权限者看到和修改，filter view 可提供个人视图；协同中的可见性必须在产品语义中明确，不能默认筛选只是个人临时状态。[Google Sort & filter](https://support.google.com/docs/answer/3540681?hl=en)
- Microsoft Excel JavaScript API 以 Range 和批处理为中心，官方建议减少 sync、用二维数组写入、避免逐格对象；这些原则与 SpreadJS `setArray` 的官方性能建议方向一致，但 API 不可互换。[Excel core concepts](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-core-concepts)、[Excel performance](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/performance)
- Google Sheets `spreadsheets.batchUpdate` 在单个 spreadsheet 内按顺序应用，任一请求无效则整批失败；它只能证明 Google API 的原子性，不能证明 SpreadJS 或多个浏览器 Workbook 有同事务。[Google batchUpdate](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)

## 4. 数据最小化、权限与大数据：事实和项目边界

### 4.1 官方事实

1. Microsoft 和 Google 官方均说明其 AI 会访问并分析工作簿/Sheet 内容；ONLYOFFICE 已核对 helper 更直接发送选区 CSV。没有任何所读官方资料能证明“主流产品默认只传 schema、不传真实值”。[Microsoft Copilot privacy](https://learn.microsoft.com/en-us/copilot/plan/microsoft-365-copilot-privacy)、[Google Privacy Hub](https://support.google.com/a/answer/15706919?hl=en)、[ONLYOFFICE fill-missing-data.js](https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/fill-missing-data.js)
2. OpenAI 与 Anthropic 工具调用文档都证明：模型生成结构化调用，应用代码执行操作并返回结果；权限、执行前确认、参数过滤由应用决定。[OpenAI Function calling](https://platform.openai.com/docs/guides/function-calling)、[Anthropic How tool use works](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works)
3. 工具定义、tool call、tool result 都进入模型上下文并消耗 token；Anthropic 建议工具结果只含下一步所需高信号字段，OpenAI 建议保持初始工具数量小。[Anthropic Define tools](https://docs.claude.com/en/docs/agents-and-tools/tool-use/implement-tool-use)、[OpenAI Function calling](https://platform.openai.com/docs/guides/function-calling)
4. Excel JavaScript API 对 Web 请求/响应有 5 MB 限制、get range 有五百万单元格限制；Google Sheets API 建议 2 MB payload 并有配额和 180 秒超时。它们不是 SpreadJS 17.1.5 的限制，不能移植为项目数值阈值。[Excel performance](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/performance)、[Google Sheets API limits](https://developers.google.com/sheets/api/limits?hl=en)
5. SpreadJS 官方只证明 `setArray` 与暂停重绘的批量优化方向，没有为本项目提供可承诺的最大行数、吞吐量或浏览器内存基准。[Set Large Amounts of Data](https://developer.mescius.com/spreadjs/docs/BestPractices/SettingLargeAmountsofData)

### 4.2 项目自定义裁决

- **AI 不直接或间接访问真实值**：现有单元格值、公式计算结果、整表 JSON、选区 CSV、剪贴板文本、导出文件及含这些值的日志均不得进入模型 prompt、工具参数或工具结果。搜索/筛选/验证产生的坐标、计数、空结果、违规位置和逐查询布尔答案也只供本地用户，防止模型通过连续候选查询反推旧值。
- **允许的结构信息仅限注册白名单**：Workbook/sheet 标识、注册字段定义和字段类型、当前选择范围元数据可以发送；验证元数据只限注册 schema 明确批准披露的子集。既有验证器的列表、公式、来源文本、输入/错误文案均不是可一概而论的 D0，完整 `getDataValidator` 对象不得发送给 AI 或计划域。
- **用户提供的新值可接受**：当前请求中由用户明确输入的新标量、新二维数组、公式、查找文本、替换文本、筛选字面量可进入计划；不得借此回读或夹带旧值。
- **本地计算、后端编排与校验**：查找、排序、筛选、填充、预览中的旧值处理只在浏览器本地完成；后端执行工具调用编排、权限检查、计划结构校验和业务规则校验，Spread.Sheets 的实际修改在浏览器执行，保存时服务端再做权威业务校验。内容依赖结果不得进入后端计划域日志。
- **大数据只传结构/分页/局部范围**：任何模型工具都不得返回整表；操作范围必须有界，预览只在本地分页。分页不使内容依赖坐标、计数或哈希变为可披露，具体性能上限不能伪称官方数值。

## 5. 多 sheet 与跨 Excel 裁决依据

### 5.1 同 Workbook 多 sheet：纳入

SpreadJS 官方明确支持 Workbook 内多个 Worksheet、活动 sheet 切换和跨 sheet 公式；Microsoft 也使用同一 Workbook 内的 `Sheet2!B2` 引用，特殊名称用单引号。[SpreadJS Work with Worksheets](https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets)、[SpreadJS Set Formulas](https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas)、[Microsoft cell references](https://support.microsoft.com/en-us/excel/create-or-change-a-cell-reference)

项目当前左侧 Excel 切换是多个独立 Workbook 页面，而不是同一 Workbook 多 sheet。规格必须同时表达两层导航：左侧切换独立 Excel；每个 Excel 内部使用 sheet tab 和显式 sheet 目标。计划必须绑定 Workbook 实例及目标 sheet，不能把当前活动 sheet 当作隐式跨页上下文。

**保存表示补充裁决**：上述官方事实只证明组件支持多 sheet 和跨 sheet 公式。项目当前保存链只完整往返注册数据表的**非空记录序列**，全空行会被跳过且后续位置压缩，不保证空行或空记录位置。Revision 2 当前仅开放多 sheet 导航、白名单结构读取和本地查找；跨 sheet 公式、跨 sheet 写入及 sheet 新增/重命名不开放，`delete_sheet` 完全移除。不得把浏览器执行成功表述为可持久化。[SpreadJS Import and Export JSON](https://developer.mescius.com/spreadjs/docs/excelimpexp/json)

### 5.2 跨 Excel AI 读写、合并、外部链接：本规格不纳入

这是**项目自定义裁决**，依据如下：

1. 当前结构是独立 Workbook，缺少共享计算环境、统一版本栅栏和跨簿事务；Google 单 spreadsheet 原子 batch 也不能外推到多个 Workbook。[Google batchUpdate](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)
2. Microsoft 的“从其他工作簿导入”不等于跨簿任意写入；Google `IMPORTRANGE` 有独立授权、刷新与限制；Univer 也要求同实例共享公式环境。跨簿不是同 Workbook 多 sheet 的自然免费扩展。[Microsoft Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel)、[Google IMPORTRANGE](https://support.google.com/docs/answer/3093340?hl=en)、[Univer Formula](https://docs.univer.ai/guides/sheets/features/core/formula)
3. 涉密边界下，跨簿会扩大数据源授权、错误目标和审计范围。本期保留手动切换和每个 Workbook 独立会话，不增加跨簿复制、合并、链接或跨簿公式。

## 6. 官方资料无法证明的项目

以下事项不得写成“业界标准”或“官方已经支持”：

1. Copilot / Gemini 内部自然语言到 A1、AST 或结构化编辑指令的完整协议。
2. Copilot 跨 sheet 自动枚举、默认读取全部 sheet、sheet 选择器的完整规则。
3. Google Build 侧栏逐项变更列表、拒绝/编辑计划的完整交互，以及 Build 编辑统一的 undo/version history 语义。
4. Gemini Build、ONLYOFFICE AI Tools 的真实模型 payload、日志字段、数据压缩/采样算法。
5. “只传 schema/字段/验证规则、不传真实值”是任何所调研主流 AI 表格产品的默认保证。
6. 多个模型 tool calls 自动组成一个表格事务，或失败时自动跨 sheet/跨 workbook 回滚。
7. Copilot 从其他工作簿导入数据等于具备跨工作簿任意写入能力。
8. ONLYOFFICE v10 AI Tools 与 GitHub AI plugin 3.2.3 的完全对应关系及统一预览/撤销规范。
9. SpreadJS 17.1.5 自带 AI Assistant；官方发布页证明的是 v19 的可选 add-on。
10. SpreadJS 17.1.5 有独立通用 Replace API；已读官方资料只充分证明 Search API 和 Designer Find/Replace 入口。
11. SpreadJS 17.1.5 对本项目的最大安全行数、响应时间、内存或整表预览能力；未做性能实测。
12. `fromJSON` 可当作同步完成；17.1.5 类型和官方版本说明均明确返回 Promise。
13. 撤销永远可用；Microsoft 官方明确后续变化可能使撤销不可用，SpreadJS 也列有不可撤销操作。
14. 数据验证 UI 能替代后端业务校验；Microsoft Excel API 文档还说明某些粘贴路径不会触发验证，应用必须自行校验。[Excel data validation](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-data-validation)
15. 去掉 `foundString` 就足以阻止旧值泄露；内容依赖的搜索/筛选/验证坐标、计数、空结果和布尔答案也可能形成自适应推断通道。
16. 当前项目保存链能完整持久化公式、任意多 sheet 结构或完整验证器；现有证据只支持注册数据表的值保存，因此这些写入当前不开放。
17. 全局 `undoManager.undo()` 能证明撤销的是指定 planId；它只撤销全局栈顶命令，计划级恢复必须另有 plan/op 作用域逆操作和后置核对。[SpreadJS Undo and Redo](https://developer.mescius.com/spreadjs/docs/features/worksheet/undo)
18. 当前保存链能保留空行或空记录位置；实际只保存非空记录序列，因此新增空行、整行清空、向空行写值以占用其位置及含空行排序均不开放。
19. `addRows + setArray` 能完整恢复行插入/删除；该组合不覆盖引用调整、行高、样式、批注、合并、个别验证及筛选可见性，因此 `insert_rows/delete_rows` 当前关闭。[SpreadJS Worksheet API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet)

## 7. 调研落到规格的最小能力集

以下为项目选择，不是能力堆叠清单：选择/定位/白名单结构读取、既有非空记录的值编辑、每条含非空新值的记录追加、确定性值填充、查找替换、同表值复制、无空行排序、筛选、注册规则校验、可证明的值操作撤销、计划预览确认、错误恢复、多 sheet 导航和大数据局部分页。新增空行、整行清空、空行位置敏感操作及 `insert_rows/delete_rows` 当前不开放。图表、透视表、协同、Python、宏、AI 单元格函数、跨 Excel 合并/链接及 `delete_sheet` 均不进入本规格。公式、跨 sheet 写入、sheet 新增/重命名和任意验证写入只保留组件 API 调研记录，当前因保存表示不足不开放。

交互上采用“所有 AI 写入先计划、预览、确认”的项目自定义流程，包含 `filter/unfilter/reset`；结合 Microsoft Plan 的执行前审阅、Review edits 的定位思想和 Google Build 的计划审批证据，不复制 Microsoft Edit 的默认直接写入，也不假设 Google/ONLYOFFICE 有相同撤销语义。数据上采用比所调研产品更严格的“真实旧值及其内容依赖派生结果不出浏览器”边界，这是项目保密要求驱动的显式设计。
