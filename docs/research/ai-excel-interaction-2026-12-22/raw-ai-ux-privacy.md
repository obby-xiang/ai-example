# AI 表格编辑：主流交互、数据最小化、权限与大数据处理官方资料调研

> 性质：原始资料调研记录（非项目方案，不含架构/接口/产品设计建议）。
> 调研日期：2026-12-21。
> 调研对象：Microsoft Copilot in Excel / Microsoft Graph Excel API、Google Workspace Gemini in Sheets / Google Sheets API、ONLYOFFICE Docs / Spreadsheet API、OpenAI function calling / data controls、Anthropic tool use 官方资料。
> 方法：实际执行 WebSearch 与 FetchURL；以下每条“关键原文”均来自 FetchURL 返回页面文本或明确标注的搜索结果。未能抓取或官方页面未说明的内容统一记为“未知/NOT_VERIFIED”，不从第三方文章外推。

## 0. 身份自证

- 规定 Node 身份自证命令输出（已匹配主控要求）：
  `{"agentId":"agent-297","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-297","usageModel":"DeepSeek/deepseek-flash","usageTime":1797865868276}`
- 约束执行：未修改仓库、未提交、未派 agent。

## 1. 已成功抓取的官方来源与关键原文

| # | 官方来源 | Fetch 状态 | 关键原文（摘录，英文为页面原文） |
| --- | --- | --- | --- |
| M1 | Microsoft Support, *Get started with Copilot in Excel* — https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel | 成功 | “Copilot in Excel helps you build and edit workbooks.”；“Copilot updates your workbook using Excel's built-in features. Your content stays editable, and you're in control of everything that's modified.”；“Edit worksheets: Add, rename, and delete worksheets; insert and modify cell values and ranges; apply conditional formatting, data validation, borders, and styles; and manage workbook layout.”；“Import data from other workbooks: Retrieve data from other Excel workbooks saved to your OneDrive or SharePoint, or on your computer.”；“Plan mode creates a structured approach to completing tasks. Instead of immediate actions, Copilot generates a plan so you can review and confirm the approach before starting.”；“Chat only mode can analyze your workbook data and provide insights without making changes to your workbook.”；“After Copilot finishes, select Review edits below its response to see what changed. Changes are already applied to your workbook; you don't need to approve each edit to keep it. When available, use Undo this edit to undo changes in a selected review item or Undo all to undo all changes from that request.”；“Review edits is rolling out to production and may not be available for all customers.” |
| M2 | Microsoft Support, *Copilot in Excel tips* — https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips | 成功 | “Name the columns or ranges you want Copilot to work with, especially for formatting and analysis requests.”；“Start broad, then refine. If a result isn't quite right, add more detail and ask Copilot to try again.”；“Copilot in Excel runs in workbooks with autosave enabled or disabled. To experiment with Copilot in Excel changes without automatically saving those changes to a workbook, disable autosave.”；“Review Copilot's changes carefully, especially in sensitive or shared workbooks. Select Review edits below a response to see what changed... To restore an earlier version of the workbook, use Version History.” |
| M3 | Microsoft Support, *Frequently asked questions about Copilot in Excel* — https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel | 成功 | “Direct workbook changes: Copilot applies changes directly to your workbook without a separate approval step. Anyone with access to the file can see saved changes, including people in a coauthoring session.”；“Calculation settings: Copilot editing is only supported when Calculation Options are set to Automatic.”；“Copilot in Excel supports Claude models from Anthropic and GPT models from OpenAI for editing your workbooks.”；“Skills do not introduce a new code-execution mechanism to Excel. Code execution occurs through existing Copilot in Excel tools, operating within approved environments.” |
| M4 | Microsoft Support, *Copilot in Excel data sources* — https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-data-sources | 成功 | “You have control over the data sources available for Copilot in Excel to use. These include the web and your work resources.”；“Work search allows Copilot to find information from your work documents and conversations.”；“You're explicitly asked to select and confirm which specific work sources you're allowing Copilot to use for the response. Sources you approve or deny apply to your current chat... Starting a new chat resets your previous approvals and denials, and you need to confirm sources again.”；“Remember that Copilot has access to your entire conversation history during your chat session. Only approve sources that you're comfortable with Copilot pulling into your document...” |
| M5 | Microsoft Support, *Excel specifications and limits* — https://support.microsoft.com/en-us/excel/excel-specifications-and-limits | 成功 | “Total number of rows and columns on a worksheet: 1,048,576 rows by 16,384 columns”；“Total number of characters that a cell can contain: 32,767 characters”；“Undo levels: 100”；“Open workbooks: Limited by available memory and system resources”。 |
| M6 | Microsoft Learn, *Working with Excel in Microsoft Graph* — https://learn.microsoft.com/en-us/graph/api/resources/excel?view=graph-rest-1.0 | 成功 | “The Excel REST API supports only Office Open XML file formatted workbooks. The .xls extension workbooks aren't supported.”；“One of the following permission scopes is required to use the Excel resource: Files.Read (for read actions); Files.ReadWrite (for read and write actions)”；“Persistent session - All changes made to the workbook are persisted (saved).”；“Non-persistent session - Changes made by the API aren't saved to the source location... When the Excel session expires, the changes are lost.”；“Typically, the persistent session expires after about 5 minutes of inactivity. Non persistent session expires after about 7 minutes of inactivity.”；“Single input copy... The API looks for a single cell value and, if the target range dimension doesn't match the input range dimension, it applies the update to the entire range in the CTRL+Enter model...”；“null input inside a two-dimensional array (for values, number-format, formula) is ignored in the Range and Table resources. No update takes place to the intended target (cell) when null input is sent...”；“Setting cell level properties (such as values, numberFormat, etc.) on unbounded Range is not allowed because the input request might be too large to handle.”；“Large Range implies a Range of a size that is too large for a single API call... To avoid this, we recommend that you read or write for large Range in multiple smaller range sizes.” |
| M7 | Microsoft Learn, *Microsoft 365 Copilot privacy / Data, Privacy, and Security for Microsoft Copilot* — https://learn.microsoft.com/en-us/copilot/microsoft-365/microsoft-365-copilot-privacy | 成功 | “Microsoft Copilot accesses content and context through Microsoft Graph.”；“Prompts, responses, and data accessed through Microsoft Graph aren't used to train foundation LLMs, including those used by Microsoft Copilot.”；“Microsoft Copilot only surfaces organizational data to which individual users have at least view permissions.”；“When a user interacts with Microsoft Copilot (using apps such as Word, PowerPoint, Excel, OneNote, Loop, or Whiteboard), we store data about these interactions. The stored data includes the user's prompt and Copilot's response, including citations to any information used to ground Copilot's response.”；“When you have data that's encrypted by Microsoft Purview Information Protection, Microsoft Copilot honors the usage rights granted to the user.” |
| G1 | Google Blog, *Gemini updates to Docs, Sheets, Slides and Drive (Mar 10, 2026)* — https://blog.google/products-and-platforms/products/workspace/gemini-workspace-updates-march-2026/ | 成功 | “Gemini in Sheets... creates, organizes and edits entire sheets, from basic tasks to complex data analysis — just describe what you need.”；“Make spreadsheets more easily than ever... it will set up the entire project for you, drawing on relevant details from your own emails and files. Have an existing spreadsheet that needs a little love? Gemini can also help build it out, adding tables, dashboards and more.”；“Fill with Gemini” describes “instantly generate custom text, categorize data and summarize data or access real-time information from Google Search”；“populate column headers for the information you want, then drag down to let Gemini fill in the table for you based on relevant information from the web.” |
| G2 | Google Workspace Admin Help, *Generative AI in Google Workspace Privacy Hub* — https://knowledge.workspace.google.com/admin/generative-ai/generative-ai-in-google-workspace-privacy-hub?hl=en | 成功 | “Gemini accesses customer data in order to provide personalized responses, such as summarizing a document in Google Docs or analyzing data in a Google Sheet.”；“Gemini only retrieves relevant content in Workspace that the user has access to in order to contextualize the prompt and ground responses. If the user doesn't have access to a document or email, Gemini will not retrieve that content.”；“User prompts are considered customer data under the Cloud Data Processing Addendum. Workspace does not use customer data for training models without customer's prior permission or instruction.”；“Your conversations are visible only to you. Even in shared files or folders, other collaborators cannot see your prompts or Gemini's responses.”；“In Google Sheets, cross-application grounding is disabled for autogeneration features like Fill with Gemini and AI functions.”；“Client-side encryption (CSE) can restrict Gemini's access to sensitive data...”；“existing DLP control will continue to apply to generated output from Gemini that is inserted into Workspace services covered by DLP”；“The Gemini Side Panel displays an out-of-domain banner to alert users that prompts and AI-generated content in the document may be visible to external participants.” |
| G3 | Google for Developers, *Method: spreadsheets.batchUpdate* — https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate | 成功 | “Applies one or more updates to the spreadsheet. Each request is validated before being applied. If any request is not valid then the entire request will fail and nothing will be applied.”；“Due to the collaborative nature of spreadsheets, it is not guaranteed that the spreadsheet will reflect exactly your changes after this completes, however it is guaranteed that the updates in the request will be applied together atomically. Your changes may be altered with respect to collaborator changes.”；请求含 `requests[]`、`UpdateCellsRequest`、`AppendCellsRequest`、`SetDataValidationRequest`、`AddProtectedRangeRequest`、`AddSheetRequest` 等请求类型；OAuth scopes 为 `drive` / `drive.file` / `spreadsheets`。 |
| G4 | Google for Developers, *Usage limits (Google Sheets API)* — https://developers.google.com/sheets/api/limits?hl=en | 成功（首次不带 `?hl=en` 返回孟加拉语本地化页，重试英文页成功） | “While Sheets API has no hard size limits for an API request, users might experience limits from different processing components not controlled by Google Sheets. To speed up requests, we recommend a 2 MB maximum payload.”；“Sheets API has per-minute quotas, and they're refilled every minute. For example, there's a read request limit of 300 per minute per project.”；读取/写入均为“Per minute per project 300 / Per minute per user per project 60”；“Each batch request, including any subrequest, is counted as one API request toward your usage limit.”；“All Sheets requests are applied atomically. That is, if any request is not valid then the entire update is unsuccessful and none of the (potentially dependent) changes are applied.”；“When Sheets processes a request for more than 180 seconds, the request returns a timeout error.”；Sheets MCP server 另有每分钟与 Standard Tier 每日 5,000 请求限制。 |
| O1 | ONLYOFFICE API, *Spreadsheet API* — https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api | 成功 | “A spreadsheet document has a more simple structure than that of a document, most of the spreadsheet elements are nested within the worksheet element...”；示例通过 `builder.OpenFile("https://example.com/myspreadsheet.xlsx")` 打开单个工作簿，`Api.GetActiveSheet()`，`oWorksheet.GetRange("A1").SetValue("New cell")`，`builder.SaveFile("xlsx", "example.xlsx")`。 |
| O2 | ONLYOFFICE API, *ApiWorksheet.GetRange* — https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/GetRange | 成功 | “Returns an object that represents the selected range of the current sheet. Can be a single cell - A1, or cells from a single row - A1:E1, or cells from a single column - A1:A10, or cells from several rows and columns - A1:E10.”；示例 `worksheet.GetRange("A2").SetValue("2"); let range = worksheet.GetRange("A1:D5"); range.SetAlignHorizontal("center");`。 |
| O3 | ONLYOFFICE API, *Permissions (Docs API document.permissions)* — https://api.onlyoffice.com/docs/docs-api/usage-api/config/document/permissions | 成功 | `edit`：“Whether to allow editing the document or only viewing it... if the editing permission is set to false the document will be opened in viewer and you will not be able to switch it to the editor even if mode is edit.”；`comment` / `review` / `copy` / `download` / `print` / `protect` / `modifyFilter` 等按文档配置；“Whether to apply the filter globally (true) affecting all the other users, or locally (false), i.e. for the current user only.”；“The [\"\"] value means that the user can edit/remove/view comments made by someone who belongs to none of these groups...” |
| P1 | OpenAI, *Function calling* — https://platform.openai.com/docs/guides/function-calling | 成功 | “Function calling... a powerful and flexible way for OpenAI models to interface with external systems and access data outside their training data.”；“Execute code on the application side with input from the tool call”；函数定义字段：`name`、`description`、`parameters`（“JSON schema defining the function’s input arguments”）、`strict`；`strict` 要求“additionalProperties must be set to false for each object”与“All fields in properties must be marked as required”；“A response can include zero, one, or multiple function calls.”；`parallel_tool_calls` 设为 `false` 可确保 0 或 1 个工具；“Offload the burden from the model and use code where possible. Don’t make the model fill arguments you already know.”；“Keep the number of initially available functions small for higher accuracy.” |
| P2 | OpenAI, *Your data* — https://platform.openai.com/docs/guides/your-data | 成功 | “As of March 1, 2023, data sent to the OpenAI API is not used to train or improve OpenAI models (unless you explicitly opt in to share data with us).”；“Abuse monitoring logs may contain certain customer content, such as prompts and responses... By default, abuse monitoring logs are generated for all API feature usage and retained for up to 30 days...”；“Eligible customers may have their customer content excluded from these abuse monitoring logs... by getting approved for the Zero Data Retention or Modified Abuse Monitoring controls.”；`/v1/chat/completions` 与 `/v1/responses` 默认 application state 保留说明存在（Responses 默认 30 天，`store`/ZDR 行为另有说明）。 |
| A1 | Anthropic, *How tool use works* — https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works | 成功 | “Tool use is a contract between your application and the model. You specify what operations are available and what shape their inputs and outputs take; Claude determines when and how to call them. The model never runs anything on its own. It emits a structured request, your code (or Anthropic's servers) runs the operation, and the result flows back into the conversation.”；“When Claude calls one of your tools, the API response contains a tool_use block with the tool name and a JSON object of arguments. Your application extracts those arguments, runs the operation... and sends the output back in a tool_result block on the next request.” |
| A2 | Anthropic, *Tool use with Claude (overview)* — https://docs.anthropic.com/en/docs/build-with-claude/tool-use/overview | 成功 | “To have Claude call a function that you define, pass a tool with an input_schema, then run the call when Claude returns a tool_use block.”；“Claude responds with stop_reason: \"tool_use\" and one or more tool_use blocks. Your code runs the operation and sends back a tool_result.”；“tool_choice of {\"type\": \"auto\"}”；“Pricing... The additional tokens from tool use come from: The tools parameter in API requests (tool names, descriptions, and schemas); tool_use content blocks...; tool_result content blocks...”。 |
| A3 | Anthropic, *Define tools* — https://docs.claude.com/en/docs/agents-and-tools/tool-use/implement-tool-use | 成功 | 工具字段：`name`（regex `^[a-zA-Z0-9_-]{1,128}$`）、`description`（“A detailed plain text description...”）、`input_schema`（“A JSON Schema object defining the expected parameters for the tool.”）、可选 `input_examples`；“Consolidate related operations into fewer tools. Rather than creating a separate tool for every action (create_pr, review_pr, merge_pr), group them into a single tool with an action parameter. Fewer, more capable tools reduce selection ambiguity...”；“Design tool responses to return only high-signal information... include only the fields Claude needs to reason about its next step. Bloated responses waste context...”；`tool_choice` 四选项：`auto`、`any`、`tool`、`none`；`strict: true` 与 `input_schema` 相关描述。 |

### 1.1 关键原文去重与归属校正

- **OpenAI 归属**：“The model never runs anything on its own...”和“Design tool responses to return only high-signal information...”实际来自 Anthropic 页面（A1/A3），不是 OpenAI 页面；本报告不把它们归给 OpenAI。OpenAI P1 可确认的官方原文是：函数名/描述/JSON schema 参数、strict、多个 function call、`parallel_tool_calls`、tool choice、函数定义计入 context/input tokens、将工具定义和 tool call/tool output 再送回模型。
- **Anthropic 归属**：“The model never runs anything on its own...”确来自 A1；A3 的“Consolidate related operations...”和“Design tool responses...”确来自 A3；A2 的 token 计费原文来自 A2。
- 所有 FetchURL 返回正文均按页面实际语言记录；抓取 Google 页面时曾出现本地化重定向（`lg`/`hl`），在表中注明。

## 2. 主题一：主流 AI 表格编辑的常见用户操作（官方资料可证部分）

### 2.1 Microsoft Copilot in Excel

- 官方定位是“build and edit workbooks”，并明确它通过 Excel 内置功能更新工作簿，内容保持可编辑：`Copilot updates your workbook using Excel's built-in features. Your content stays editable...`（M1）。
- 它列举的用户操作不是只用自然语言生成文本，而是覆盖常见表格操作（M1）：编辑工作表（增删重命名工作表、插入/修改单元格值与范围、条件格式、数据验证、边框样式、布局）；生成数据/公式/跨多个 sheet 计算；创建图表、数据透视表与形状；识别洞察（图表、数据透视表、汇总、趋势、离群值）；高亮、排序、筛选；从其他工作簿导入数据；重复任务（custom skills）；插件与技能扩展。
- 官方将交互分成 **edit / plan / chat** 三种模式（M1）：edit 直接修改工作簿；plan 先生成计划供用户 review/confirm 后开始；chat only 只分析工作簿并给洞察、不改工作簿。
- 官方提示用户写明列或范围：`Name the columns or ranges you want Copilot to work with, especially for formatting and analysis requests.`（M2）。
- 官方说明 Copilot 的改动是直接写入的（M3：“applies changes directly to your workbook without a separate approval step”），并提示协作者可见、可用 Review edits / Undo this edit / Undo all / 版本历史恢复（M1、M2）。
- 官方说明 Copilot 的数据来源可由用户控制（Web / Work），Work 来源要求用户在对话中明确选择并确认（M4）；Excel 工作簿里也会保存 Copilot 交互的 prompt/response 以便活动历史/审计（M7）。
- 官方文档没有给出 Copilot 内部“自然语言→结构化范围编辑”的算法、AST、范围语法或模型 prompt 原文；也未提供每个单元格改动如何映射为 API 请求的协议细节（**未知**）。

### 2.2 Google Workspace Gemini in Sheets

- 官方 Google Blog（2026-03-10）称 Gemini in Sheets 可以创建、组织和编辑整个电子表格，面向“basic tasks to complex data analysis”，并可从用户邮件/文件/网页中获得上下文（G1）。
- 官方描述的具体用户操作包括：根据一句话创建完整项目表（如打包清单、联系人/报价表）、给已有表格添加表格/仪表盘、通过 **Fill with Gemini** 生成文本/分类/摘要/实时网页信息并拖动填充范围（G1）。
- Google Workspace Privacy Hub 表示 Gemini 侧栏在 Docs/Sheets/Slides/Drive/Gmail/Meet 中提供连续体验，历史按应用分开且仅本人可见（G2）。
- 官方隐私文档特别说明：在 Google Sheets 中，面向自动生成功能（如 Fill with Gemini 和 AI functions）的跨应用 grounding 默认被禁用；外部分享文档会显示 out-of-domain 提醒（G2）。
- 本次抓取到的 Google 官方页面未明确说明 Gemini in Sheets 的“逐条确认/预览/撤销”交互细节；是否先预览改动的范围、如何撤销，官方抓取内容中没有可引用句子（**未知**）。

### 2.3 ONLYOFFICE

- ONLYOFFICE 官方 Spreadsheet API 文档描述的是文档模型与编程接口，不是面向终端用户的 AI 对话界面：`ApiWorksheet`、`GetRange("A1...A1:E10")`、`SetValue` 等（O1、O2）；`builder.OpenFile`/`SaveFile` 操作单个 `.xlsx` 文件（O1）。
- 权限文档提供对编辑、评论、审阅、复制、下载、打印、保护、筛选是否全局生效等 per-document `document.permissions` 配置（O3）。
- 抓取到的 ONLYOFFICE 官方文档中没有关于 AI 插件如何将自然语言映射到范围编辑、是否向模型发送真实单元格数据、是否确认/预览/撤销的说明（**未知**；本次未取得官方 AI 交互规范）。

## 3. 主题二：自然语言到结构化范围编辑

### 3.1 工具调用协议官方能证明什么

- OpenAI 官方文档明确：函数工具由 `name`、`description`、`parameters`（JSON Schema 定义输入参数）与 `strict` 等字段定义；模型在需要时返回结构化 tool call，应用执行后把 tool call output 送回模型；`strict` 模式要求 schema 中 `additionalProperties: false` 且所有 `properties` 字段进入 `required`（P1）。
- OpenAI 官方文档明确：一次响应可包含零个、一个或多个 function calls；默认模型决定调用数量；`parallel_tool_calls: false` 可限制为 0/1 个工具调用；`tool_choice` 可限定自动/必须/指定工具/允许工具集合（P1）。
- Anthropic 官方文档明确：客户端工具通过 `input_schema`（JSON Schema）描述输入，模型返回 `tool_use` 内容块与 JSON 参数，应用执行后以 `tool_result` 返回；`tool_choice` 有 `auto`/`any`/`tool`/`none`；工具定义、`tool_use`、`tool_result` 均计入输入 token（A1、A2、A3）。
- Anthropic 官方最佳实践建议将相关操作合并为较少工具（例如用 `action` 参数），工具描述要写清参数与限制，工具响应只返回高信号信息/模型下一步所需字段（A3）。
- OpenAI 官方最佳实践建议不要把模型已知的参数让模型填写（例如已在代码中确认的 ID 不放进函数参数），把总在顺序上调用的函数合并，并保持初始工具数量较小（P1）。
- 两家官方文档都没有提供“自然语言 → 表格范围编辑”的专用 schema 规范、范围表达语法或解析器；也都没有说明“编辑范围应先由模型直接生成为 A1/结构化范围，还是由服务端代码解析”这一产品决策（**未知**）。

### 3.2 表格 API 对结构化范围编辑的支持

- Microsoft Graph Excel：`PATCH .../worksheets('test')/range(address='test!A1:B2')` 用二维 `values` 更新范围；单个标量输入在目标范围大于输入范围时按 Ctrl+Enter 语义填充整个范围；二维数组中 `null` 元素会被忽略（保留目标单元格原值），空白 `""` 在写入时表示清除/重置属性（M6）。
- Google Sheets API：`spreadsheets.batchUpdate` 将一组请求（含 `UpdateCellsRequest`、`AppendCellsRequest`、`SetDataValidationRequest`、`AddProtectedRangeRequest` 等）提交到单个 spreadsheetId，并在任一请求无效时整批失败、恰好原子地一起应用（G3）。
- ONLYOFFICE：`GetRange` 接受单个单元格、单行、单列或矩形范围；`SetValue` 可对单个单元格写入；示例可对范围设置对齐等格式（O1、O2）。
- 以上只能证明各表格平台公开 API 的范围/结构操作能力；**不能证明各 AI 产品内部如何从自然语言产生这些结构化请求**（未知）。

## 4. 主题三：确认 / 预览 / 撤销

- **Microsoft Copilot in Excel（官方可证）**：
  - Plan 模式会在执行前生成计划供用户 review/confirm 方法（M1）。
  - Edit 模式直接修改工作簿，不需要每个修改逐条批准（M3）；完成后 Review edits 可以查看改了什么，但此时改动**已经应用**（M1）。
  - 可在 Review edits 里对选中项 Undo this edit，或 Undo all 撤销该次请求全部改动；也可以用 Version History 恢复旧版本；Review edits 功能官方标注仍在分阶段推出，可能并非所有客户可用（M1、M2）。
  - 可关闭 autosave 来尝试修改而不自动保存到工作簿（M2）。
  - FAQ 明确 “Copilot applies changes directly to your workbook without a separate approval step”（M3）；这不是“执行前预览确认”，而是执行后审查/撤销机制。
- **Google Gemini in Sheets（官方抓取范围内）**：本次抓取的 G1、G2、G3、G4 未给出逐项确认/执行前预览/撤销的明确产品交互描述；不能从隐私保护（权限、CSE、DLP、外部分享提醒）推导为“编辑前确认”或“可撤销”；记 **未知**。
- **ONLYOFFICE**：权限文档可配置 edit/review/comment/copy 等打开权限（O3），但没有抓取到 AI 编辑的确认/预览/撤销流程说明；记 **未知**。
- **模型工具调用侧**：OpenAI/Anthropic 文档说明模型输出 tool call、应用执行、再送回 tool result 的循环，应用完全可以在执行前插入自己的确认/预览/撤销；但官方文档没有强制这样的 UX（P1、A1、A2、A3）。`stream` 的函数参数增量事件可让应用展示参数逐步生成（P1），但这不等于表格改动预览。

## 5. 主题四：数据最小化（不要向模型发送真实单元格数据；只传表结构/字段定义/验证规则）与权限

### 5.1 官方资料明确的事实

- **Microsoft Copilot in Excel**：
  - Copilot **会访问工作簿内容与上下文**用于回答/编辑：`Microsoft Copilot accesses content and context through Microsoft Graph`（M7）；在 Excel 场景会分析/编辑工作簿内容，FAQ 也说明 Copilot in Excel makes direct changes to workbook（M3）。
  - Copilot 只呈现个人用户至少有 view 权限的组织数据；遵循 Microsoft 365 已有权限模型、Purview 敏感度标签/IRM、租户隔离等（M7）。
  - 用户可控制 Web/Work 数据源；Work source 要求在对话中明确选择并确认具体工作来源；新对话会重置批准/拒绝（M4）。
  - 官方文档**没有**声明 Copilot in Excel 只向模型发送表结构/字段定义/验证规则而不发送真实单元格数据；相反，官方描述显示 Copilot 会访问/分析工作簿数据（**“仅发送 schema/规则、不发送真实单元格值”在官方资料中 NOT_VERIFIED，不能从上述官方文档得出该保证**）。
  - Copilot 保存的交互数据（prompt/response 及引用内容）在 Microsoft 365 服务中存储，可由 Purview 审计/留存；prompt/response/Graph 访问的数据不用于训练基础 LLM（M7）。
- **Google Workspace Gemini in Sheets**：
  - Privacy Hub 明确“Gemini accesses customer data in order to provide personalized responses, such as... analyzing data in a Google Sheet”（G2）。
  - Gemini 只检索用户有权限访问的 Workspace 内容；无权限的文件/邮件不会检索（G2）；遵循现有 Workspace 权限、CSE（客户端加密可限制 Gemini 访问）、IRM（禁用下载/复制/打印时可限制 Gemini 检索）、DLP（对生成输出插入 Workspace 服务时适用）（G2）。
  - 用户 prompt 属客户数据，Workspace 在无客户许可/指示下不用客户数据训练模型；用户对话只自己可见；外部分享文件显示提醒并默认禁用跨应用 grounding（Sheets 中 Fill with Gemini/AI functions 的跨应用 grounding 也禁用）（G2）。
  - 官方文档**没有**声明 Gemini in Sheets 只向模型传送结构/字段定义/验证规则；官方资料明确 Gemini 可访问客户数据并分析 Google Sheet（**数据最小化到“仅 schema”属 NOT_VERIFIED**）。
- **OpenAI API**：
  - API 数据默认不用于训练/改进模型（除非明确 opt in）；abuse monitoring logs 默认保留最多 30 天，符合资格的客户可申请 Zero Data Retention 或 Modified Abuse Monitoring；不同 endpoint 的 application state 留存区别很大（例如 `/v1/responses` 默认有 30 天 application state 保留说明，`store=false`/ZDR 有相应行为）(P2)。
  - Function calling 的 tools 定义、tool call、tool output 都会被放进模型上下文并计费（P1；A2 同理）；**官方 API 说明没有替应用决定什么内容可以放入 tool 参数/结果**。如果应用不想传真实单元格，需由应用自身不放入 prompt/tools/tool output，而不是 API 自动最小化。
- **Anthropic API**：
  - A2 明确 tools 参数、tool_use、tool_result 都计入模型输入 tokens；A3 建议工具响应只返回模型下一步所需的高信号信息（“include only the fields Claude needs to reason about its next step”），这是对工具响应设计的官方指引，但不是对表格单元格数据的强制过滤规范。
  - Anthropic 的数据保留/零数据保留页面本次 FetchURL 被地域提示阻断，无法引用官方正文（见失败项）；仅搜索摘要出现 “API and data retention — Learn about... zero data retention (ZDR) and HIPAA-ready API access”，未用其作详细证据。
- **ONLYOFFICE**：
  - `document.permissions` 提供文档级权限开关（edit/comment/review/copy/download/print/protect/modifyFilter 等），并可配置评论/跟踪修订组（O3）；但本次抓取到的官方文档不涉及 AI 模型的数据最小化或 prompt 内容边界（**未知**）。

### 5.2 权限与隔离边界（官方可证）

- **Microsoft**：Excel REST 需要 `Files.Read` 或 `Files.ReadWrite` scope（M6）；Copilot 遵循 Microsoft 365 租户权限模型、Purview/IRM、Entra/RBAC 隔离等，只向用户展示其至少有 view 权限的数据（M7）；Work 数据源每次对话需显式选择批准（M4）。
- **Google**：Sheets API OAuth scope 为 `drive` / `drive.file` / `spreadsheets`（G3）；Gemini 遵循既有 Workspace 权限和 IRM/CSE/DLP；共享文件外部分享时侧栏有提醒且跨应用 grounding 受限（G2）。
- **OnlyOffice**：per-document permissions 可拒绝编辑、复制、下载、打印、评论、审阅等，且 `edit=false` 时文档以 viewer 打开即使 mode=edit 也不能切回 editor（O3）。
- **OpenAI/Anthropic**：工具调用协议不定义终端用户权限模型；权限/授权/可访问范围由应用侧工具执行代码决定（A1 明确 “your code... runs the operation”；OpenAI P1 为应用执行代码）。

## 6. 主题五：局部/批量操作

- **Microsoft Graph Excel**：
  - Range PATCH 是矩形范围操作；支持单值填充整段范围、二维数组 null 忽略、空白清除（M6）。
  - 表格操作可对 Table rows/columns 增删、排序、筛选、清筛选（M6）。
  - 对未限定行列的 unbounded Range（如 `A:B`、`1:4`）不允许写 cell-level 属性；Large Range 推荐拆分为多个 smaller ranges 读写（M6）。
- **Google Sheets API**：
  - `batchUpdate` 一次提交多个请求，按顺序应用；任一失败则全部不应用；请求在协作场景下保证原子一起应用但可能与协作者变化交错（G3）。
  - 请求类型含 `UpdateCellsRequest`、`AppendCellsRequest`、`DeleteRangeRequest`、`SortRangeRequest`、`SetDataValidationRequest`、`AddProtectedRangeRequest` 等（G3）。
  - 每个 batch request（含子请求）按 1 个 API 请求计入配额；请求超过 180 秒返回超时错误（G4）。
- **ONLYOFFICE**：Spreadsheet API 以 `GetRange` 返回单格/行列/矩形范围对象，`SetValue` 等对范围写入；示例演示对整块 range 设置对齐（O1、O2）。官方抓取页面未给出批量事务原子性或单个 API 最大范围限制（**未知**）。
- **模型调用侧批量**：OpenAI 支持一次返回多个 function calls，可用 `parallel_tool_calls: false` 限制；Anthropic 工具循环可返回一个或多个 `tool_use`，并有 `disable_parallel_tool_use` 相关示例（A2）；但两家官方文档都没有规定多个表格编辑 tool call 如何映射为单一事务或自动回滚（**未知**）。

## 7. 主题六：跨 sheet 与跨工作簿边界

- **Microsoft Graph Excel**：
  - API 以 workbook 资源为根，通过 Drive item 定位单个工作簿；通过 `/workbook/worksheets/{worksheet-id}/range(...)` 访问该工作簿的单个工作表范围（M6）。所有示例路径均指向单个 workbook item。
  - Excel 单元格/公式可与工作表交互；Excel 官方规格表说明 “Cross-worksheet dependency: 64,000 worksheets that can refer to other sheets”（M5）。
  - Copilot in Excel 官方能力明确有 “Import data from other workbooks: Retrieve data from other Excel workbooks saved to your OneDrive or SharePoint, or on your computer.”（M1）；其 Work 数据源可在用户同意后搜索工作文档/会话（M4）。但官方页面未说明跨工作簿 AI 修改的权限/写入边界或是否可跨 workbook 执行写操作（**未知**）。
- **Google Sheets API**：
  - `spreadsheets.batchUpdate` 路径只有单个 `spreadsheetId`；请求中的 `sheetId` 指向该 spreadsheet 内 sheet；官方示例与请求对象都以单个 spreadsheet 为中心（G3）。
  - Google Workspace Privacy Hub 说明 Gemini 在 Sheets 中可访问用户有权访问的内容；外部共享文档有 out-of-domain 提醒与跨应用 grounding 限制（G2）。
  - 抓取到的 Google 官方页面未说明 Gemini in Sheets 是否可跨多个 spreadsheet 编辑以及跨文件权限边界细节（**未知**）。
- **ONLYOFFICE**：`builder.OpenFile` 打开一个 spreadsheet 文件；Spreadsheet API 文档示例针对单个活动工作簿（O1）；本次抓取资料未涉及跨工作簿操作边界（**未知**）。

## 8. 主题七：大数据处理与限制（官方可证数据）

- **Excel 桌面/工作簿规格（M5）**：单工作表最大 `1,048,576 rows × 16,384 columns`；单元格最大 `32,767 characters`；Undo levels `100`；打开工作簿数量/部分对象数量受可用内存与系统资源限制。
- **Microsoft Graph Excel（M6）**：persistent session 约 5 分钟无操作过期，non-persistent 约 7 分钟；unbounded Range 写入 cell-level 属性不允许（请求可能过大）；Large Range 建议拆分多次 smaller range 读写；sessionless 性能较低。
- **Google Sheets API（G4）**：无严格 API 请求硬大小上限，但推荐最大 payload `2 MB`；读/写分别 300 次/分钟/项目、60 次/分钟/用户/项目；Sheets MCP server 有单独每分钟配额（读 3,000、写 600 每项目每分钟）与 Standard Tier 每日 5,000 请求；单请求处理超过 180 秒超时；batch 中每个子请求计 1 个 API 请求；全部请求原子应用。
- **ONLYOFFICE**：抓取到的 Spreadsheet API / Permissions 页面未给出单元格数、文件大小、批量请求或性能配额数值（**未知**）。
- **模型侧约束**：OpenAI 官方说明函数定义注入上下文并按 input tokens 计费；工具数量/描述长度会占 context token（P1）；Anthropic 官方说明 tools/description/schema/tool_use/tool_result 都计入输入 tokens（A2、A3）。官方文档没有把表格平台行/列上限与模型上下文上限建立换算规则（**未知**）。

## 9. 官方资料不能证明的事项（明确未知）

1. **不能证明**“主流 AI 表格产品只向模型发送表结构/字段定义/验证规则、不发送真实单元格数据”。Microsoft/Google 官方文档反而明确 Copilot/Gemini 会访问和分析工作簿/Sheet 数据；其内部 prompt/token payload 是否最小化、具体发送哪些单元格/摘要，官方未公开（**未知**）。
2. **不能证明**Microsoft Copilot in Excel 的自然语言如何被解析成范围/AST/结构化编辑指令；官方只描述用户可按列/范围命名、Plan/Edit/Chat 模式和工具调用生态（M1、M2；P1/A1 只给通用 tool call schema，不给表格专用映射）。
3. **不能证明**Google Gemini in Sheets 与 ONLYOFFICE 的确认/执行前预览/撤销机制细节（本次抓取的官方页面无说明，**未知**）。
4. **不能证明**多个模型 tool calls / 多个表格范围写入在 Microsoft/Google/ONLYOFFICE 内部是单个事务、整批原子或自动回滚；Google Sheets API batchUpdate 本身原子（G3），但多 batch 或跨 sheet/跨 workbook 不保证（未在官方 AI 文档中确认，**未知**）；Microsoft Graph 也未给出跨多个 PATCH 的原子事务保证。
5. **不能证明**跨工作簿 AI 修改的授权/写入边界、数据合并最小化；Google 单 spreadsheet API 与 ONLYOFFICE 单文件 API 不能外推跨工作簿能力，Copilot 的“import data from other workbooks”是数据导入能力（M1），不等于跨工作簿自动编辑。
6. **不能证明**各产品对“真实单元格数据不进入模型/不落日志”的具体保证；OpenAI/Anthropic/Google/Microsoft 官方页面有数据保留、训练、租户权限、abuse monitoring/ZDR 等政策，但表格产品内部实现是否仅传 schema 没有公开证据（**未知**）。
7. **不能证明**大表格在模型上下文中如何分块/采样/摘要；官方文档只给出各表格 API 的限制与模型 token 计费规则，无跨系统换算或保证（**未知**）。

## 10. FetchURL / WebSearch 失败与缺口记录

### 10.1 FetchURL 失败或不可用

| URL | 结果 | 处理 |
| --- | --- | --- |
| https://support.google.com/docs/answer/13676332?hl=en | HTTP 404 Not Found | 未引用其内容；改用 Google Blog G1 与 Privacy Hub G2 |
| https://support.microsoft.com/en-us/excel/copilot/review-and-undo-changes-made-by-copilot-in-excel | FetchURL 返回空响应体 | 未单独引用；Review/Undo 信息改引 M1、M2 中官方原文 |
| https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use | 返回 “Claude is only available in certain regions right now” | 改用 https://docs.claude.com/en/docs/agents-and-tools/tool-use/implement-tool-use 成功抓取（A3） |
| https://docs.anthropic.com/en/docs/build-with-claude/zero-data-retention | 返回 “Claude is only available in certain regions right now” | 未取得官方正文；Anthropic 数据保留细节记未知（仅搜索摘要出现标题，不作为详细证据） |
| https://developers.google.com/sheets/api/limits（首次无 `?hl=en`） | 返回孟加拉语本地化页面 | 改用 `?hl=en` 重试成功（G4） |

### 10.2 WebSearch 未获得有效官方结果（site 限定/no results）

以下查询返回 “No search results found” 或未返回目标官方页面，因此最终以直接 FetchURL 官方 URL 为准，不把第三方摘要当官方原文：

- `site:developers.google.com Google Sheets API batchUpdate range values official`
- `site:support.google.com Google Sheets help me create/edit with Gemini official`
- `site:api-docs.onlyoffice.com spreadsheet editor API range official`
- `site:support.google.com/docs "Help me organize" Google Sheets Gemini`
- `site:support.google.com/docs Google Sheets create edit Gemini side panel`
- `site:support.google.com/docs Google Sheets maximum cells 10 million columns official`
- `site:support.google.com/docs Google Sheets Gemini "Create tables" OR "Organize with AI" answer 13676332`
- `site:workspaceupdates.googleblog.com Gemini Sheets edit tables dashboards official`
- `site:platform.openai.com/docs data controls retention API data not used for training`（返回的是其他 API Reference 结果，非目标指南；后直接抓取 P2）

### 10.3 非官方结果的使用边界

- 搜索结果中出现大量第三方博客、论坛、教程与重复转载（如关于 Gemini Help me organize、Copilot Excel 使用技巧、ONLYOFFICE 集成等）；本报告仅用它们辅助定位链接，不把第三方陈述写入“官方资料关键原文”。官方证据仅来自第 1 节列出的已成功抓取官方页面。
- 部分官方页面自身标注功能为 beta/rolling out（M1 的 Review edits；G1 的 Google AI Ultra/Pro beta），本报告只记录官方当下的文本，不推断所有客户均已可用。
