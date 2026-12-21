# RAW-LATEST-AI-INTERACTION

- 调研截止日期（访问日期）：2026-12-21（Asia/Shanghai）
- 目标文件：`docs/research/ai-excel-interaction-2026-12-22/raw-latest-ai-interaction.md`
- 范围：Microsoft Excel Copilot、Google Sheets Gemini / Fill with Gemini、ONLYOFFICE AI 插件与 Spreadsheet API、Zoho Sheet Zia；并记录固定组件 GrapeCity Spread.Sheets 17.1.5 的边界。
- 约束：GrapeCity Spread.Sheets 17.1.5 已固定不可替换，仅作交互参考；本文件只记录截至 2026-12-21 可获得的官方交互设计、官方源码与官方发布说明，不提供项目方案，不修改仓库，不提交，不派 agent。
- 证据规则：每个事实尽量给出官方 URL、官方发布日期/更新时间（或 GitHub commit SHA + UTC 时间）及关键英文原文。官方页面未显示日期时明确写“页面未显示日期（访问 2026-12-21）”。找不到 AI 专用公开规范的，明确写“未知”。

## 0. 执行身份自证

任务开始时执行的身份自证输出（与要求一致，未停止）：

```json
{"agentId":"agent-297","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-297","usageModel":"DeepSeek/deepseek-flash","usageTime":1797866081697}
```

实际执行的取证方式：`WebSearch`、`FetchURL`，以及用 `curl` 读取官方 GitHub raw / GitHub API 文件内容；用 `curl` 读取官方页面 `<meta name="updated_at">`、`postTime` 等时间元数据。

---

## 1. Microsoft Excel Copilot

### 1.1 命名与版本演进：Agent Mode → Edit with Copilot

- 官方支持页 **Get started editing with Copilot in Office**（`updated_at` 2026-09-09 04:56 PM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/office/copilot-frontier/get-started-editing-with-copilot-in-office
  - 关键原文：
    - “In previous releases, this was marketed as 'Agent Mode' but is now integrated into the regular Copilot experience.”
    - “Agentic design: Editing with Copilot in your Office apps uses Anthropic models. It uses a custom multi-agent approach...”
  - 入口流程原文：Open Office app → Copilot in Home tab/sidebar → **“Tools > Edit with Copilot”** in Copilot prompt box → 输入请求 → “watch as Copilot uses AI-powered agents to build your requested content... in real time.”
  - 计划/订阅范围原文：“Editing with Copilot in Excel, PowerPoint, and Word... Microsoft 365 Personal, Family, and Premium plans.”

- 官方旧 Agent Mode 页（本轮未取得页面 `updated_at`）
  - URL: https://support.microsoft.com/en-us/topic/get-started-with-agent-mode-in-word-excel-and-powerpoint-4d322d7f-5e89-4f66-9fa4-57d328b156ff
  - 关键原文：“Agent mode is a content creation agent in Microsoft 365 Copilot experiences within Word, Excel, and PowerPoint to create and edit content in place.”；“Office Agent runs on Anthropic models. It uses a custom multi-agent approach...”

- 官方发布说明 **Microsoft 365 Copilot release notes**（页面顶部最新区间为 “Updates released between December 2, 2026, and December 15, 2026.”；访问 2026-12-21）
  - URL: https://learn.microsoft.com/en-us/copilot/improve/release-notes
  - 区间 **February 10, 2026, and February 24, 2026** 条目：
    - 标题原文：**“Edit with Copilot in Excel to enhance your productivity (formerly Agent Mode) [Windows, Web, Mac]”**
    - “A new option is available in Copilot in Excel that enables you to edit your workbook through chat. You can use Copilot as an assistant to create and make changes by describing what you want to do through chat.”
    - “Open Copilot chat in Excel and see ‘Let's edit together’ welcome message. If you don't see the message, then go to the tools menu and select ‘Edit with Copilot’.”
    - “Describe what you'd like to do in the chat. For example, ‘Build an expense tracking template, then add formulas for variance calculations.’”
    - “lets Copilot perform multi-step workbook updates while you stay focused on insights.”
    - Roadmap IDs：542182、527835。

### 1.2 入口与模式：Edit / Plan / Chat only、Chat/Edit switcher

- 官方支持页 **Get started with Copilot in Excel**（`updated_at` 2026-12-15 09:42 PM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel
  - 关键原文：
    - “Copilot in Excel helps you build and edit workbooks.”
    - “Copilot updates your workbook using Excel's built-in features.”
    - 三种模式：edit / plan / chat。**Plan**：“Copilot generates a plan so you can review and confirm the approach before starting.”
    - **Allow editing** 支持 “multi-step tasks like reshaping data, merging sheets, building reports”；**Chat only** 不改 workbook。
    - 执行反馈：“Copilot analyzes your task and creates a step-by-step plan... In editing mode, it works directly in your workbook... see it make changes live”。
    - 页面列出 **Stop** 按钮。

- 官方支持页 **Edit with Copilot in Excel**（`updated_at` 2026-12-15 09:42 PM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/office/edit-with-copilot-in-excel-a2fd6fe4-97ac-416b-b89a-22f4d1357c7a
  - 本轮 FetchURL 返回的正文与最新 “Get started with Copilot in Excel” 精简版一致：包括 Import data、Highlight/sort/filter、Generate/understand formulas、Identify insights、Make formatting changes、custom skills、edit/chat/plan、Stop。

- 官方 Excel 博客 **What's New in Excel (April 2026)**（页面正文未显示精确发布时间；标题为 April 2026；访问 2026-12-21）
  - URL: https://techcommunity.microsoft.com/blog/excelblog/whats-new-in-excel-april-2026/4502696
  - 关键原文：
    - “New Edit with Copilot capabilities include the Chat/Edit switcher, step-by-step reasoning with Copilot in Excel, understanding changes made by Copilot, and the ability to use Python directly from Copilot, as well as new OpenAI GPT-5.5 and Claude Opus 4.7 models.”
    - Chat/Edit switcher：
      - Chat only：“answers, suggestions, or guidance without making direct changes to the file”。
      - Allow editing：“actively works in the workbook... creating content, applying formatting, building formulas, and making app-native edits”。
      - “By default, ‘Allow editing’ is enabled for many users with Copilot access”。
    - Understand changes：“highlighting changes directly on the grid and marking modified sheets with a green tab indicator. These visual cues persist during a Copilot turn and clear once you're done”。

- 官方博客 **What's New in Microsoft 365 Copilot | April 2026**（JSON 元数据 `postTime: "2026-04-30T08:30:00.026-07:00"`；访问 2026-12-21）
  - URL: https://techcommunity.microsoft.com/blog/microsoft-copilot-blog/what%E2%80%99s-new-in-microsoft-365-copilot--april-2026/4510935
  - 关键原文：
    - Plan mode：“helps users make complex changes with confidence by outlining a clear, step-by-step approach before anything in the workbook is updated. To enter Plan mode, users select Plan from the menu above the prompt box. Users can then review how Copilot intends to complete a task, see which data or capabilities it may use, and adjust the plan as needed... before edits are applied.”
    - “This feature is rolling out in May.”
    - Python support for Copilot in Excel 同样描述为“rolling out in May”。

- 日期差异提示：Excel Blog April 2026 把上述能力写成 “New Edit with Copilot capabilities”，而 2026-04-30 的 Microsoft 365 Copilot 月报写 Plan mode / Python “rolling out in May”。本报告如实并列，不推断为已全量可用。

### 1.3 计划、预览、确认与执行

- **Plan 模式（官方支持页）**：见 1.2，原文 “Copilot generates a plan so you can review and confirm the approach before starting.”；入口为菜单中的 Plan（月报原文：“select Plan from the menu above the prompt box”）。
- **Edit 模式不是“逐项确认后写入”**：
  - 官方支持页 **Review and undo edits made by Copilot in Excel**（`updated_at` 2026-12-16 12:45 AM；访问 2026-12-21）
    - URL: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo
    - 关键原文：“**Copilot applies changes to your workbook before you review them. You don't need to approve each edit or select a button to keep the changes.**”
  - 官方支持页 **Frequently asked questions about Copilot in Excel**（`updated_at` 2026-12-15 09:42 PM；访问 2026-12-21）
    - URL: https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel
    - 关键原文：“**Copilot applies changes directly to your workbook without a separate approval step.**”
    - “Anyone with access to the file can see saved changes, including people in a coauthoring session.”
    - “To check or undo changes from a request, see Review and undo changes made by Copilot in Excel. To restore an earlier version of the workbook, use Version History.”
- **Plan 是执行前计划审阅；Edit 是直接写入后审阅**。官方支持页没有把 Plan 描述为所有请求的强制步骤；默认是 Allow editing。
- **执行中反馈**：Excel Blog April 2026 描述执行时在 grid 高亮改动、被修改的 sheet 显示绿色 tab indicator，且这些视觉提示在一次 Copilot turn 期间保留、结束后清除；Get started 描述 “see it make changes live”，并提供 **Stop** 按钮。
- **2026-04-22 官方 GA 博客（日期来自 URL 与正文 Today，访问 2026-12-21）**：
  - URL: https://www.microsoft.com/en-us/microsoft-365/blog/2026/04/22/copilots-agentic-capabilities-in-word-excel-and-powerpoint-are-generally-available/
  - 关键原文：
    - “Copilot can take multi-step, app-native actions directly in your documents, worksheets, and presentations... while you stay in control.”
    - “Control is non-negotiable. People need to be able to review changes, keep what they want, and stay confident...”
    - Excel：“Copilot helps you explore data, build and explain analysis, and make changes directly in your workbook—from formulas to tables to visuals”。
    - What's next：“**More transparency and control. Making it easier to preview changes, understand what was changed and why, and fine-tune outcomes without losing your place.**” 这是“未来方向”措辞，不能当作当前已全量具备的预览功能。

### 1.4 变更可视化、审阅（Review edits）与撤销（Undo）

- **Review edits / Undo this edit / Undo all**（官方支持页 `copilot-in-excel-review-undo`，`updated_at` 2026-12-16 12:45 AM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo
  - 关键原文：
    - “Use **Review edits** to see what Copilot in Excel changed in your workbook, such as formulas, formatting, and charts. You can go to the affected cells and objects, undo changes in a selected review item, or undo all changes from a request.”
    - “**Review edits** is rolling out to production and may not be available for all customers.”
    - 流程：“After Copilot finishes, select **Review edits** below its response.” → “Read the list of changes to understand what Copilot did.” → 选择某一项可跳到受影响 cells/range/object，Excel 高亮改动内容；一项可包含多个相关 edit。
    - “Select **Hide edits** to close the list and remove the highlights. This action doesn't undo any changes.”
    - **Undo this edit**：选择某一 review item → “Review the description, and then select **Undo this edit**.”；“Not every review item can be undone. When **Undo this edit** is available, it undoes the changes in the selected item.”
    - **Undo all**：“To undo all workbook changes made by a Copilot request, select **Undo all** below that response. You don't need to open **Review edits** first.”；“This option doesn't undo changes from other requests or restore an earlier version of the workbook.”
    - 边界原文：
      - “**Review edits is specific to a request.** The list isn't a complete history of changes made by you, your collaborators, or Copilot.”
      - “**Undo options can become unavailable.** As the workbook changes, you might no longer be able to undo an edit or all changes from a request.”
      - “**Check your results.** Review Copilot's changes for accuracy before you rely on them.”
    - 与 Show Changes 的关系：To find changes made with AI assistance, including Copilot, use the **AI assistance** filter in Show Changes.

- **Copilot in Excel tips**（`updated_at` 2026-12-15 09:42 PM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips
  - 关键原文：
    - “Name the columns or ranges you want Copilot to work with, especially for formatting and analysis requests.”
    - “Start broad, then refine...”
    - “Copilot in Excel runs in workbooks with autosave enabled or disabled... disable autosave” 可在尝试修改时不自动保存。
    - Review edits / Undo this edit / Undo all；Version History 恢复旧版本。
    - “Review edits is rolling out to production and may not be available for all customers.”

- **工作簿变更历史（change history）**（官方支持页 `copilot-in-excel-change-history`，`updated_at` 2026-12-15 09:42 PM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-change-history
  - 关键原文：
    - Tip：“To review or undo changes from a single Copilot request, use **Review edits** below that response. This list is separate from the workbook's change history.”
    - 可按整个 workbook 或指定 sheet、range、cell 询问变化；示例：“_Catch me up on the changes to this workbook._”、“_Summarize the changes made to this workbook in the past seven days._”、“_Who changed the values on the Forecast sheet, and what did they change?_”、“_What changes has Copilot made to this workbook?_”
    - “Include a worksheet name, cell, range, or time period in your prompt to narrow the results.”
    - “Copilot only reports changes that are available in the workbook's change history. Excel tracks supported changes for up to 365 days. Some edits might not appear if they were made with an unsupported version of Excel or by using a feature that isn't tracked.”
    - “To inspect the underlying history yourself, select the **Review** tab in Excel, and then select **Show Changes**.”
    - “To restore an earlier version of the workbook, use Version History.”

- **官方发布说明中的相关条目**（页面最新区间 Dec 2–15, 2026；访问 2026-12-21）
  - URL: https://learn.microsoft.com/en-us/copilot/improve/release-notes
  - 区间 **August 26, 2026, and September 22, 2026**：
    - **“Navigate to your workbook changes directly from the Copilot chat pane response [Windows, Web, Mac]”**
      - “In Copilot in Excel, the response contains links to highlight where changes are made in your workbook. Navigate directly to new sheets, tables, ranges, and objects like charts and shapes.”
      - “Previously, you would need to locate the change in the response and navigate in the sheet on your own.”
      - “We want you to understand where copilot made edits and connect you to them directly from the chat response. This will help build confidence in the changes and allow you to review while you're reading the response in the chat pane.”
      - Try this：“1. Send a prompt to Copilot where the workbook is modified. 2. The chat response will show the changes in a different format with a highlight to indicate a link you can click for navigation. New Sheets, tables, ranges, and objects will be highlighted.”
    - **“See Copilot usage in show changes pane [Windows, Mac, Web]”**
      - “Users can now view Copilot usage details directly within the Show Changes pane in Excel.”
      - “Now, the pane includes on-card attribution showing when Copilot made edits or suggestions.”
      - Try this：“1. Open an Excel workbook with Copilot edits. 2. Select Review tab, then click Show Changes. 3. Look for Copilot attribution cards indicating AI-generated changes.”
  - 区间 **October 28, 2026 and November 3, 2026**：重复收录同一 “Navigate to your workbook changes directly from the Copilot chat pane response” 条目（说明同一功能在两个发布说明周期均出现）。
  - 区间 **August 11, 2026, and August 25, 2026**：**“Use Python when Editing with Copilot in Excel [Windows, Mac, Web]”**
    - “Edit with Copilot helps you work with Python in Excel by executing Python code for advanced analysis, automation, and data transformation with results outputted directly in your workbook.”
    - 流程含 “Open an Excel workbook with data you want to analyze.” 与 “4. Review the output and inspect the results in Excel.”
  - 区间 **August 26, 2026, and September 22, 2026** 还包含：“Federated Copilot connectors... supported in Researcher, Microsoft 365 Chat, and when editing with Copilot in Excel, enabling users to bring external data directly into their workflows.”（第三方 MCP 连接器在 editing with Copilot in Excel 场景可用）
  - 区间 **July 01, 2026, and July 15, 2026**：MCP agents available in Word, Excel, PowerPoint, Outlook, Catalyst（“Users can now access agents built with the Model Context Protocol (MCP) directly within Word, Excel, PowerPoint, Outlook, and Catalyst apps.”）。

- **官方 Excel 博客 What's New in Excel (August 2026)**（JSON 元数据 `postTime: "2026-08-25T06:00:00.040-07:00"`；访问 2026-12-21）
  - URL: https://techcommunity.microsoft.com/blog/excelblog/whats-new-in-excel-august-2026/4527283
  - 关键原文：
    - **change history skill**：“The change history skill helps users understand how a workbook has evolved over time. Copilot can summarize recent changes, identify who made edits, and explain how both people and AI have modified the workbook. It can also help undo specific edits or restore formulas by returning the workbook to a previous working state.”
    - **chat history**：“Use the menu icon in the upper left corner of the Copilot in Excel pane to access your Copilot chat history. Conversations are listed based on recency, with your most recent chat at the top of the list. Select a conversation from the list to view it. Access to Copilot in Excel conversation history requires a Microsoft 365 Copilot commercial license.”
    - **Chart and PivotTable skills**：“Create and organize PivotTables to summarize your data with new-built in capabilities. Use @chart-design to improve visualizations.”
    - **Python skill (Insiders)**：“Analyze and visualize complex data with Python in Excel. Create editable, refreshable Python formulas... Start using @ python-in-excel to insert Python into your workbook today.”

### 1.5 上下文范围与跨 sheet

- 官方 FAQ（`updated_at` 2026-12-15 09:42 PM）：Allow editing 支持 “multi-step tasks like reshaping data, **merging sheets**, building reports”。
- 官方 Tips（`updated_at` 2026-12-15 09:42 PM）：“Name the columns or ranges you want Copilot to work with, especially for formatting and analysis requests.”
- 官方 change history 页（`updated_at` 2026-12-15 09:42 PM）支持询问指定 worksheet、range、cell、time period；显示 Copilot 可按 sheet 范围查询历史。
- 官方 Plan 页/月报：用户可 review “see which data or capabilities may be used”。
- **跨 sheet 选择的明确规则（AI 如何枚举/选择其它 sheet、是否默认读取全部 sheet、是否有 sheet 选择器/范围确认 UI）在以上官方页面中没有可引用的完整规范 → 未知**。可确认的只是：官方承认 “merging sheets” 属于 Allow editing 的多步任务范围，且历史查询可按指定 worksheet 缩小范围。

### 1.6 数据来源、权限、隐私与限制

- **Copilot in Excel data sources**（`updated_at` 2026-12-09 06:45 AM；访问 2026-12-21）
  - URL: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-data-sources
  - 关键原文：
    - Web / Work 数据源由用户控制；“Disabled data sources aren't used by Copilot in Excel.”
    - Work source 需用户显式 “select and confirm specific work sources”；“Starting a new chat resets your previous approvals and denials”。
    - “Copilot has access to your entire conversation history during your chat session.”

- **Frequently asked questions about Copilot in Excel**（`updated_at` 2026-12-15 09:42 PM）
  - URL: https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel
  - 关键原文：
    - “Copilot applies changes directly to your workbook without a separate approval step.”
    - “Anyone with access to the file can see saved changes, including people in a coauthoring session.”
    - “To check or undo changes from a request, see Review and undo changes made by Copilot in Excel. To restore an earlier version of the workbook, use Version History.”
    - Copilot editing 仅支持 Calculation Options = Automatic。
    - “Copilot in Excel supports Claude (Anthropic) and GPT (OpenAI) models for editing workbooks.”
    - Skills 不引入新代码执行机制，使用 “existing Copilot in Excel tools, operating within approved environments”。

- **Microsoft 365 Copilot 隐私文档**
  - URL: https://learn.microsoft.com/en-us/copilot/microsoft-365/microsoft-365-copilot-privacy
  - 关键原文：
    - accesses content/context through Microsoft Graph；
    - prompts/responses/Graph accessed data not used to train foundation LLMs；
    - “only surfaces data the user has at least view permission to”；
    - 存储 prompt/response/citations 供 Copilot activity history / Purview；
    - 遵循 Purview Information Protection / IRM 权限。

- **权限与错误限制可确认项**：
  - 文件权限遵循用户现有访问权限（隐私文档、Graph 权限）；共享文件改动对协作者可见（FAQ）；Copilot 编辑只支持 Calculation Options = Automatic（FAQ）；数据源可禁用，Work source 需要逐次显式选择确认（data sources 页）。
  - **具体错误提示文案、失败重试策略、部分失败回滚语义、撤销在并发协作者编辑下的冲突处理：官方页面未给出完整规范 → 未知**。
  - Review/Undo 的边界已知：Undo options can become unavailable as workbook changes；Review edits 只针对单个 request；Undo all 不跨 request、不恢复旧版本；Version History 才是版本恢复入口。

---

## 2. Google Sheets / Gemini

### 2.1 官方页面与日期

- Google Workspace Updates 2026 年 4 月归档页：https://workspaceupdates.googleblog.com/2026/04/ （访问 2026-12-21）
  - 2026-04-22 **Build and edit complex spreadsheets with Gemini in Google Sheets**
    - 直链：https://workspaceupdates.googleblog.com/2026/04/build-and-edit-complex-spreadsheets-with-Gemini-in-Google-Sheets.html
  - 2026-04-22 **Effortlessly automate data entry in Google Sheets using Fill with Gemini**
    - 直链：https://workspaceupdates.googleblog.com/2026/04/effortlessly-automate-data-entry-in-Google-Sheets-using-Fill-with-Gemini.html
  - 2026-04-22 **Paste and convert unformatted text into Google Sheets tables with Gemini**
    - 直链：https://workspaceupdates.googleblog.com/2026/04/paste-and-convert-unformatted-text-into-Google-Sheets-tables-with-Gemini.html
  - 2026-04-22 **Faster performance and doubled cell limits in Google Sheets**（非 AI 交互，但涉及大表上下文/限制）
    - 大表（1M+ cells）打开快 up to 30%、filter 快 60%、conditional formatting 快 60%；Beta 将 cell limits 从 10 million 提升到 20 million（new/existing/imported files）。
  - 2026-04-22 **Introducing Workspace Intelligence, with admin controls**
- Google Workspace Updates 2026 年 10 月归档页：https://workspaceupdates.googleblog.com/2026/10/
  - 2026-10-28 **Fill with Gemini now provides cell-level citations for web sources and supports larger requests**
    - 直链：https://workspaceupdates.googleblog.com/2026/10/fill-with-gemini-now-provides-cell-level-citations-for-web-sources-and-supports-larger-requests.html
  - 2026-10-29 **Create, preview, and edit files directly in the Gemini app**
    - 直链：https://workspaceupdates.googleblog.com/2026/10/create-preview-and-edit-files-directly-in-the-Gemini-app.html
  - 2026-10-19 **Analyze BigQuery data using natural language with Gemini in Google Sheets**
    - 直链：https://workspaceupdates.googleblog.com/2026/10/analyze-bigquery-data-using-natural-language-with-Gemini-in-Google-Sheets.html
  - 2026-10-19 **Gemini in Google Sheets is now available on iOS devices**
    - 直链：https://workspaceupdates.googleblog.com/2026/10/gemini-in-google-sheets-is-now-available-on-iOS-devices.html
  - 2026-10-30 **Edit entire presentations with Gemini in Google Slides**（非 Sheets，但为官方“编辑整个文件 + 侧栏变更摘要 + undo/version history”交互参照）
    - 直链：https://workspaceupdates.googleblog.com/2026/10/edit-entire-presentations-with-gemini-in-Google-Slides.html
- Google Workspace Updates 2026 年 11 月归档页：https://workspaceupdates.googleblog.com/2026/11/
  - 2026-11-24 **Simplifying agent access while keeping organizations in control: MCP servers, CLI, standardized usage tiers, and admin policies**
- Google Workspace Updates 2026 年 12 月归档页：https://workspaceupdates.googleblog.com/2026/12/
  - 2026-12-18 **Introducing Gemini Helium in Google Workspace**
  - 2026-12-18 **New Workspace MCP and CLI updates and Workspace Studio approval controls**
  - 2026-12-16 **Bringing the Gemini agent and new admin controls to Google Workspace Business plans**
  - 2026-12-18 **More reliable refreshes for complex BigQuery queries in Connected Sheets**（非 AI 编辑，但为大数据上下文/刷新边界）
- Google Blog 2026-03-10 **Gemini updates to Docs, Sheets, Slides and Drive**
  - URL: https://blog.google/products-and-platforms/products/workspace/gemini-workspace-updates-march-2026/

### 2.2 自然语言入口：Gemini in Sheets / Build 侧栏

- 官方帮助 **Build or edit entire spreadsheets with Gemini in Sheets**（页面未显示更新日期；访问 2026-12-21）
  - URL: https://support.google.com/docs/answer/16959434
  - 关键原文：
    - “On your computer, open Google Sheets. On the right, the side panel automatically opens with **Build**.”
    - “To edit or create a spreadsheet, type your prompt.”
    - **“Optional: Answer clarification questions should they arise.”**
    - **“Review the plan and the template outline that Gemini provides.”**
    - “Optional: To add sources, click **Add sources**. To remove all sources, click **Clear**.”
    - “In the side panel, select one of the suggestions or type your own prompt.”
    - 示例 prompts：create new sheet（“Create a sheet to track my monthly expenses...”）、complete end-to-end tasks（“Run a full analysis on the data set...”、“Create a visual dashboard of this sales data set.”、“Update my budget based on last year's revenue.”）。
    - Stop：“You can press the stop button within the side panel.”；“You can submit a new prompt. This restarts the generation process for a new sheet.”
    - 适用边界：“This feature works best with native Google Sheets files. To use Gemini features in an Excel file, go to File > Save as Google Sheets.”；“If you have a personal Google Account, you might be able to use Canvas and Build up to 3 times a month.”
    - 数据收集（Workspace Experiments 页面段落）：“When you use Gemini in Google Sheets, Google uses and stores: Prompts you enter or select. Generated content. Google Workspace content that you have access to and is referenced for content generation... Your feedback on the Gemini in Sheets side panel.”
    - 反馈控制：Bad suggestion 后可勾选/取消 “Attach collected data to your feedback” 与 “Additional context”，再 Submit。

- 官方公告 **2026-04-22 Build and edit complex spreadsheets with Gemini in Google Sheets**（URL 路径日期 2026-04-22；访问 2026-12-21）
  - URL: https://workspaceupdates.googleblog.com/2026/04/build-and-edit-complex-spreadsheets-with-Gemini-in-Google-Sheets.html
  - 关键原文：
    - “new Gemini in Sheets capabilities that enable you to build and edit entire spreadsheets using simple natural language.”
    - “Gemini in Sheets orchestrates the multi-step construction from start to finish.”
    - **“Gemini will synthesize relevant information, construct a plan for your approval, and then build out the entire formatted spreadsheet.”**
    - Workspace Intelligence 综合 files、emails、chats、web；stylized tables、formulas、pivot tables、charts。
    - Side-by-side editing：在 side panel “refine/update existing models, budgets, analysis”。
    - 能力还包括 pivot tables / complex formulas、OR-Tools 优化；SpreadsheetBench 70.48%。
    - 入口：Gemini icon in Sheets side panel。
    - 发布范围原文：“currently available in the US in English only”；promotional limits through July 15, 2026。
    - 可用范围原文（页面列表）：Business Standard and Plus；Enterprise Standard and Plus；AI Add-ons（AI Expanded Access、AI Ultra Access、Google AI Pro for Education）；Consumer（Google AI Pro and Ultra）。

- 官方 Blog 2026-03-10：
  - URL: https://blog.google/products-and-platforms/products/workspace/gemini-workspace-updates-march-2026/
  - 关键原文：“Gemini in Sheets... creates, organizes and edits entire sheets, from basic tasks to complex data analysis — just describe what you need.”；现有 spreadsheet 也可添加 tables、dashboards；Fill with Gemini “instantly generate custom text, categorize data and summarize data or access real-time information from Google Search”；“populate column headers... then drag down to let Gemini fill in the table... based on relevant information from the web.”
  - 文章开头注明新 beta features rolling out to Google AI Ultra/Pro subscribers。

- **BigQuery + Connected Sheets（2026-10-19）**
  - URL: https://workspaceupdates.googleblog.com/2026/10/analyze-bigquery-data-using-natural-language-with-Gemini-in-Google-Sheets.html
  - 关键原文：
    - Connected Sheets；Gemini queries run against the full dataset in BigQuery, not just the visible spreadsheet。
    - “Build a quarterly sales review... **Gemini will share its plan for you to review, then build a new spreadsheet tab with native, connected, refreshable objects like database formulas, pivot tables, and charts.**”

### 2.3 Fill with Gemini / AI 函数：确认、插入、归属、限制

- 官方帮助 **Use the AI function in Google Sheets**（页面未显示更新日期；访问 2026-12-21）
  - URL: https://support.google.com/docs/answer/15877199
  - 关键原文：
    - 支持：Generate text、Summarize information、Categorize information、Analyze sentiment、Access real-time information from Google Search。
    - 入口/公式：“In a cell, enter an AI function. You can use either ‘=AI()’ or ‘=Gemini()’.”
    - 确认步骤：“Select the cell or cells with an AI function. **Click Generate and Insert.**”
    - 编辑归属：“Tip: When you click ‘Generate and Insert’ or ‘Refresh and Insert,’ generated content is inserted and **the cell edit is attributed to you in version history**.”
    - Add an AI column：“At the top right of the last column in the table, click **Insert AI column** right.”；first non-header row automatically shows the AI function；enter function in that row，autofill rest of column and generate entries。
    - Fill columns with Gemini：
      - Drag-and-drop：“If your column has at least one completed cell, you can use a new drag entry point to fill the column based on the context of the table.”
      - Prompt-based filling：“For empty multi-cell selections, you can use a one-click entry point to ‘Fill’ the range. You can either automatically fill cells when a column has at least one completed cell or write a custom prompt to fit your specific needs.”
    - 语法：`AI("prompt",[optional range])`；“Prompt: A specific prompt that describes your desired action.”；“Range: This is optional. It's the range that the prompt refers to when it generates data.”
    - **上下文边界原文（重要）**：
      - “Responses are limited to text.”
      - “**The AI function doesn't have access to your entire spreadsheet or other files in your Google Drive.**”
      - “To provide data or context to your prompt, add the data to your current spreadsheet and use the optional range argument. This is highly recommended to improve output quality.”
      - 非连续 range 可用 concatenation；但“if there's a change in the data in ranges that are part of the prompt, you don't get a prompt to refresh the data.”
    - **撤销/重做边界原文（重要）**：
      - “**You can't undo or redo your function. You can regenerate your output instead.**”
    - 其他限制：
      - “You can't have more than one function with the same name in Sheets...”
      - “Embedded AI functions aren't supported. For example: =IF(AI(‘sentiment analysis’, A2)),’negative’,0)”
      - “AI function not available” 可能原因：不在 Workspace Experiments、计划不支持、Admin settings 或 language setting。
      - “The AI function has short term and long term generation limits. If you reach a long term limit, you temporarily can't click ‘Generate.’ You can wait for 24 hours and then try again.”
      - “You can select multiple cells with AI functions and generate outputs; however, **only the first 350 selected cells with AI functions will be generated**. You can wait for the generation to complete and select more cells to generate outputs.”
      - 不能通过 Box、Dropbox、Egnyte 等其它云存储（配合 Google Drive）访问时生成内容。
  - 注意：上述 “can't undo or redo your function” 针对 AI function 单元格公式；与 Gemini in Sheets Build 侧栏编辑、以及 Google Slides 的 undo/version history 属于不同功能，不能互相外推。

- 官方公告 **2026-04-22 Effortlessly automate data entry in Google Sheets using Fill with Gemini**（访问 2026-12-21）
  - URL: https://workspaceupdates.googleblog.com/2026/04/effortlessly-automate-data-entry-in-Google-Sheets-using-Fill-with-Gemini.html
  - 关键原文：
    - “Fill with Gemini infers your intent, allowing you to populate data 9x faster than manual entry for 100-cell tasks.”
    - 两种方式：Drag-and-drop（列中至少一个已完成 cell，从新 drag entry point 根据 table context 填整列）；Prompt-based filling（empty multi-cell selections，one-click “Fill” range，或 custom prompt）。
    - “This feature is an entry point to the existing AI function. **It will be hidden if the Smart features for Google Workspace setting is disabled.**”
    - User trigger：dragging selection 或选择 empty cells 看到 prompt menu。
    - ON by default for eligible users。
  - 文章链接的帮助页正是 `https://support.google.com/docs/answer/15877199`。

- 官方公告 **2026-10-28 Fill with Gemini now provides cell-level citations for web sources and supports larger requests**（访问 2026-12-21）
  - URL: https://workspaceupdates.googleblog.com/2026/10/fill-with-gemini-now-provides-cell-level-citations-for-web-sources-and-supports-larger-requests.html
  - 关键原文：
    - “When you use the AI function to generate cell values, Gemini will now provide the exact web sources referenced directly within each individual cell.”
    - “cell-level source attribution... audit, verify, and cross-reference outputs”；available on Google Sheets on the web。
    - 性能：“up to 55x faster than manual entry for 500 cell tasks”；expanded capacity **“up to 3,000 cells per request”**。
    - 入口：“clicking on ‘Ask Gemini’ (spark button) in the top right corner of Sheets”。
    - Rollout gradual starting **Oct 20, 2026**；available Business Standard/Plus、Enterprise Standard/Plus、Google AI Pro/Ultra、Education add-on 等。
  - 差异记录：帮助页写 AI function 一次最多 350 selected cells；10-28 公告写 Fill with Gemini 每次请求最多 3,000 cells。两者是不同文档/功能表述，不强行合并；应视为各自来源的官方陈述。

- 官方公告 **2026-04-22 Paste and convert unformatted text into Google Sheets tables with Gemini**（访问 2026-12-21）
  - URL: https://workspaceupdates.googleblog.com/2026/04/paste-and-convert-unformatted-text-into-Google-Sheets-tables-with-Gemini.html
  - 关键原文：粘贴 bulleted lists / freeform text / JSON 时出现 **“Convert to table”** 按钮，Gemini 转成表格（single click）；是 existing AI table generation 的 additional entry point；“It will be hidden if the Smart features for Google Workspace setting is disabled.”；Help Center 链接为官方页面 `https://support.google.com/docs/answer/14356410#zippy=%2Ccreate-tables-with-gemini`（由该官方公告 HTML 直接提取；该帮助页未在本轮逐字抓取正文）。

### 2.4 用户控制、权限与隐私

- **Workspace Intelligence with admin controls（2026-04-22）**
  - URL: https://workspaceupdates.googleblog.com/2026/04/ （归档页条目 “Introducing Workspace Intelligence, with admin controls”）
  - 关键原文：
    - grounding across Gmail/Chat/Calendar/Drive incl Sheets。
    - Admins 可在 domain/OU/group 控制 data sources；禁用后 Gemini 不再主动搜索该来源，但用户在 prompt 中显式添加特定 source 仍可使用。
    - “AI features respect user-level content access, ensuring responses are grounded only in content that a user already has permission to view. **Your data is never used to train generative AI models or for advertising purposes.**”
    - Workspace Intelligence ON by default；admin controls。

- **Google Workspace Privacy Hub**（页面显示 “Last updated: December 10, 2026”；HTML 元数据另有 “Last updated 2026-12-17 UTC”；访问 2026-12-21）
  - URL: https://knowledge.workspace.google.com/admin/generative-ai/generative-ai-in-google-workspace-privacy-hub?hl=en
  - 关键原文：
    - “Gemini accesses customer data in order to provide personalized responses, such as summarizing a document in Google Docs or **analyzing data in a Google Sheet**.”
    - Gemini respects existing user permissions；无权文档不检索。
    - user prompts considered customer data，not used to train without permission。
    - conversations visible only to you；external collaborators cannot see prompts/responses。
    - external shared files: out-of-domain banner and cross-application grounding disabled in Sheets for Fill with Gemini / AI functions。
    - CSE / IRM / DLP 限制/保护；Workspace Intelligence honors user permissions。
  - 因此：官方文档并未声称“只发送 schema / 不发送单元格数据”；相反官方明确说明会访问并分析 Sheet 数据。实际发送 payload 结构未公开 → **未知**。

- **Admin / 功能开关**：
  - Fill with Gemini / Convert to table：Smart features for Google Workspace setting disabled 时隐藏（2026-04-22 两篇公告）。
  - AI function 不可用可能来自 admin settings 或 language setting（帮助页）。
  - Workspace Intelligence：admin 可按 domain/OU/group 控制数据源，ON by default（2026-04-22 归档）。
  - 2026-12-16 Business plans 公告：Gemini agent + admin-approved connectors；third-party models prepaid credits OFF by default。
  - 2026-12-18 Gemini Helium：rollout extended starting Dec 18, 2026；existing Gemini settings in Admin console govern controls。

- **Gemini agent / MCP 边界**：
  - 2026-11-24：Workspace MCP servers GA，Google-hosted，across Gmail、Drive、Docs、Sheets、Slides、Calendar、Chat、Tasks；MCP tools “return synthesized summaries within Workspace's boundary” rather than raw data line-by-line via REST；security controls。
  - 2026-12-18：MCP/CLI updates “with existing user review and admin governance controls in place”；CLI command lists read/write labels “so you can let reads run and review writes in your own agent setup. Workspace user review still applies”；end users can inspect third-party MCP approval history and revoke saved “Always allow” permissions in Workspace Studio。
  - 这些是 agent 访问 Workspace/Sheets 的外部接口治理，不是 Sheets 内 Gemini 编辑交互规范，报告中仅作边界记录。

### 2.5 跨 surface：Gemini app 预览/编辑、iOS、Slides 参照

- **2026-10-29 Create, preview, and edit files directly in the Gemini app**
  - URL: https://workspaceupdates.googleblog.com/2026/10/create-preview-and-edit-files-directly-in-the-Gemini-app.html
  - 关键原文：generate, preview, edit files inside Gemini app chat；expand full screen to type edits directly / highlight text to ask questions / ask Gemini refine；“Build and export Google Sheets: Generate structured trackers, tables, and data models from a prompt, **preview them in Gemini, and open them directly in Google Sheets.**”；non-PDF formats supported web only；PDF preview/edit web+mobile。
  - 边界：这是 Gemini app 中的文件生成/预览，不等同于 Sheets 内 Build 侧栏。

- **2026-10-19 Gemini in Google Sheets is now available on iOS devices**
  - URL: https://workspaceupdates.googleblog.com/2026/10/gemini-in-google-sheets-is-now-available-on-iOS-devices.html
  - 关键原文：tap Gemini spark；ask questions about data、generate analytical insights、create charts；suggested prompts “Summarize this table”、“Analyze for insights”；rollout started Oct 15, 2026；**该条目未提及单元格编辑/写入**。

- **2026-10-30 Edit entire presentations with Gemini in Google Slides**（仅作参考，非 Sheets）
  - URL: https://workspaceupdates.googleblog.com/2026/10/edit-entire-presentations-with-gemini-in-Google-Slides.html
  - 关键原文：Gemini determines slides need change，applies edits directly to native editable slides；“Once Gemini finishes, a summary of the changes appears in the side panel. **Edits are applied as if you made them, so you can use undo or version history to review or revert them.**”
  - 这条证明 Google 在其它 Workspace app 的整文件编辑中使用“直接应用 + 侧栏摘要 + undo/version history”，但 **不能直接证明 Sheets 内 Build 编辑同样可 undo**；Sheets 帮助页对 AI function 明确写 “You can't undo or redo your function”。

- **2026-12-18 Gemini Helium**
  - URL: https://workspaceupdates.googleblog.com/2026/12/
  - 关键原文：newest model rolling out to Gemini app and select Gemini-powered creation/editing in Workspace；“Google Sheets: Building spreadsheets in Google Sheets with Gemini.”；rollout extended starting Dec 18, 2026。

### 2.6 Google 侧未知项

- Sheets Build 侧栏是否对每次写入都强制“plan + 用户审批”：帮助页说 “Review the plan and the template outline that Gemini provides.”；4 月公告说 “construct a plan for your approval, and then build out...”。官方没有给出审批按钮文案、拒绝/编辑计划的完整交互，具体实现 → 部分未知。
- Build 侧栏编辑是否支持 undo/version history、变更是否按“用户操作”归属：官方 Sheets 页面未明确（只有 Slides 和 AI function 的条款）；→ 未知。
- Gemini in Sheets 的跨 sheet/workbook 选择器、允许引用的 sheet 范围：帮助页只写可在 Build 侧栏 Add sources / Clear；AI function 明确不能访问整个 spreadsheet 或 Drive 其它文件，需要可选 range；更细的跨 sheet 行为 → 未知。
- 实际发送给模型的 payload、单元格数据保留/日志细节、错误提示与重试：官方隐私页只说明访问与分析数据；→ 未知。

---

## 3. ONLYOFFICE（官方 GitHub 源码 + 官方文档/博客）

### 3.1 官方仓库与 commit 固定信息

- 仓库：https://github.com/ONLYOFFICE/onlyoffice.github.io
- AI 插件路径：`sdkjs-plugins/content/ai/`
- GitHub API 查询该路径的最近 commits（`https://api.github.com/repos/ONLYOFFICE/onlyoffice.github.io/commits?path=sdkjs-plugins/content/ai&per_page=5`；访问 2026-12-21）：
  - `828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3` — `2026-12-16T20:28:19Z` — “Add media access permissions to AI, Jitsi, Rainbow, Speech Input, and Zoom configurations”
  - `76ad7540cc0c600cce1eba14c814b8fea3c06cf1` — `2026-08-31T14:26:14Z` — “Add "offered" field to all plugin config files”
  - `905ea65a1a7c3049b3bab08d246072b64d981217` — `2026-05-19T13:54:58Z` — “Update for new server setttings”
  - `21786582fe638a434f31253f0ac366ef97f9a381` — `2026-04-27T16:13:41Z` — “Update to 3.2.2 version”
  - `423809c44d1872f898afa96a269249fb4e687fd5` — `2026-03-20T17:22:01Z` — “Merge pull request #526 from ONLYOFFICE-PLUGINS/feature/AI Feature/ai”
- 本报告引用的 raw 源码固定到 commit `828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3`，URL 形如：
  `https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/<path>`

### 3.2 插件配置与入口（commit 828dffa，2026-12-16）

- `sdkjs-plugins/content/ai/config.json`
  - `name`: `"AI"`；`guid`: `asc.{9DC93CDB-B576-4F0C-B55E-FCC9C48DD007}`
  - `version`: `"3.2.3"`；`minVersion`: `"8.2.0"`；`offered`: `"Ascensio System SIA"`
  - `mediaAccess`: `["microphone"]`（对应 2026-12-16 commit message）
  - `EditorsSupport`: `["word","cell","slide","pdf"]`
  - `variation.description`: “Use the AI chatbot to perform tasks which involve understanding or generating natural language or code.”
  - `type`: `"background"`；`initDataType`: `"none"`
  - `events`: `["onAIPluginSettings","onContextMenuShow","onContextMenuClick","onToolbarMenuClick"]`
  - 事实：官方插件是跨编辑器（含 cell）的 background 插件，入口事件包含 context menu 与 toolbar menu；不是表格专用 AI 协议。

- `sdkjs-plugins/content/ai/CHANGELOG.md`
  - 最新 `3.2.3`：`Bug fix.`
  - `3.2.2`：`Add support 9.4.0+ server settings`
  - `3.2.0`：`Chat has been redesigned.`
  - `3.0.5`：`New Feature: Build Your Own AI Assistants`
  - `2.4.2`：`Add agent for simple functions.`
  - `2.2.6`：`Fix bug with custom functions in spreadsheets editor.`
  - 说明：changelog 只有版本，无日期；可用 commit 日期辅助定位。

### 3.3 官方表格 AI helpers 的 schema 与上下文/范围行为

- 目录 `.dev/helpers/cell/` 文件（GitHub tree at commit 828dffa）：
  - `fill-missing-data.js`、`format-table.js`、`explain-formula.js`、`add-chart.js`、`insert-pivot-table.js`、`highlight-anomalies.js`、`highlight-duplicates.js`、`set-sort.js`、`set-multi-sort.js`、`set-auto-filter.js`、`add-conditional-formatting.js`、`add-color-scale.js`、`add-data-bars.js`、`add-icon-set.js`、`add-top10-condition.js`、`add-unique-values.js`、`add-above-average.js`、`add-cell-value-condition.js`、`clear-conditional-formatting.js`、`fix-formula.js`、`summarize-data.js`、`text-style.js`、`write-macro.js` 等。
  - 本轮逐行核对了前四个 helper；其余仅确认文件存在，未逐行核对，写“未知”。

- **`fill-missing-data.js`**（raw at commit 828dffa）
  - `RegisteredFunction`：`name: "fillMissingData"`，`text: "Fill Missing Data"`
  - `description`：“Intelligently fills missing or empty cells in a data range using appropriate statistical methods. For numeric columns, fills with median values. For categorical columns, uses the most frequent value. For time series data, applies forward fill (uses the previous non-empty value). Automatically detects column types and highlights filled cells with light blue color for easy identification.”
  - 参数 schema：`range`（string）；description 原文：“Cell range to fill missing data (e.g., 'A1:D10'). If omitted, uses active/selected range.”；`required: []`。
  - examples 含空参数（使用当前 selection）与 `{"range":"A1:D10"}`。
  - `call` 逻辑（源码事实）：
    - 若 `params.range !== undefined && typeof params.range !== 'string'`，抛出 `window.AgentState.ToolError('Parameter "range" must be a string like "A1:D100". Got: ...')`。
    - 在 `Asc.Editor.callCommand` 内：`let ws = Api.GetActiveSheet();`；有 `Asc.scope.range` 时 `range = ws.GetRange(Asc.scope.range)`，无效则返回 error：“Invalid range ... Please provide a valid Excel range like 'A1:D10'.”；否则 `range = ws.Selection`；返回 `[range.Address, range.GetValue2()]`。
    - 将实际 range values 转成 CSV，拼入 prompt（“You are a data analyst.”、“Input is CSV...”、numeric median / categorical most frequent / time series forward fill、JSON 数组坐标格式），通过 `AI.Request.create(AI.ActionType.Chat).chatRequest(argPrompt, false, callback)` 发送给 AI。
    - 撤销分组/操作块：`await Asc.Editor.callMethod("StartAction", ["Block", "AI (" + requestEngine.modelUI.name + ")"]);` 与 `StartAction ["GroupActions"]`；失败/结束调用 `EndAction ["Block", ...]`、`EndAction ["GroupActions"]`。
    - 解析 JSON 数组后再次 `callCommand`，用 `Api.GetActiveSheet()`、`ws.GetRange(Asc.scope.address)`，逐项写入 `new_value` 并设置 `cell.FillColor = Api.CreateColorFromRGB(173, 216, 230)`（light blue）；`FORWARD_FILL` 用 `originalData` 向前查找非空值写入。
  - **事实结论**：该 helper 的 AI 上下文是“当前 active sheet 的 selection 或显式 A1 样式 range”的实际值（CSV）；不是跨 sheet 参数；修改直接写入并分组以便撤销；未见写入前用户确认/预览。

- **`format-table.js`**（raw at commit 828dffa）
  - `name: "formatTable"`，`text: "Format as Table"`
  - `range` description：“If omitted, uses active/selected range or entire sheet if no selection.”
  - `colorScheme` enum：blue / green / orange / gray / red / auto；`applyHeaderStyle`、`applyBorders`、`detectHeaders` boolean，默认 true / true / true。
  - `call` 逻辑：校验 range 为 string、colorScheme 合法；`StartAction ["GroupActions", "Format table"]`；`Api.GetActiveSheet()`；无 range 时 `Api.GetSelection()`，若 selection 为空或为单 cell 则 `ws.GetUsedRange()`；空 sheet 且无 range 时抛 `ToolError` 要求提供 range；对 range 应用格式；最后 `EndAction ["GroupActions"]`。
  - **事实结论**：存在 active-sheet selection → used range 回退；通过 GroupActions 形成可撤销操作组；未见用户确认/预览。

- **`explain-formula.js`**（raw at commit 828dffa）
  - `name: "explainFormula"`；`range` description：“Cell range containing formula to explain (e.g., 'A1'). If omitted, uses active/selected cell.”
  - call：`Api.GetActiveSheet()`；未提供 range 时用 `Api.GetSelection()`；取第一个 cell 的 `GetFormula` / `GetAddress`；无公式返回提示；将 formula 与 cell address 发 AI；说明文字作为 cell comment 写入；未见跨 sheet 参数或确认/预览。

- **`add-chart.js`**（raw at commit 828dffa）
  - `name: "addChart"`；`range` description：“Cell range with data for chart (e.g., 'A1:D10'). If omitted, uses current selection.”
  - `chartType` enum（bar、barStacked 等多种）；`title` optional。
  - call：校验 chartType 列表，否则抛 `AgentState.ToolError` 并带 validTypes；`Api.GetActiveSheet()`；无 range 取 `Api.GetSelection().GetAddress(...)`；`ws.AddChart(chartRange, true, chartType, 2, widthEMU, heightEMU, fromCol, 0, fromRow, 0)` 自动放在数据 range 下方 3 行；可选 `SetTitle`；未见确认/预览。

### 3.4 工具调用执行、确认与撤销（官方源码事实）

- `sdkjs-plugins/content/ai/scripts/helpers/helperFuncs.js`（commit 828dffa）
  - system prompt 中定义函数调用格式：`[functionCalling (functionName)]: parameters`；示例：“If the user says: ... Respond exactly with: [functionCalling (func.name)]: {arguments}”。
  - 执行说明原文：“When you call a function, the system will execute it and return a result message like: ‘Function executed successfully’ with optional return data... Or an error message if something went wrong”；“When you receive a successful function execution result, use the returned data to answer the user or proceed with the next step.”；“If a writeMacro call fails with an error, analyze the error, fix the code, and call writeMacro again (up to 5 retries per macro request).”
  - `EditorHelperImpl.prototype.callFunc`：解析 `(funcName)` 与 JSON 参数；`let func = this.names2funcs[funcName]`；`let toolResultMessage = await func.call(eval(...))`；成功返回 `"Function executed successfully" + JSON.stringify(result)`；异常返回 `{ error: "Error:\n" + e.message }`。
  - 在 helperFuncs.js 中 grep `confirm|approve|preview|undo|reject|callMethod|EndAction|StartAction|GroupActions|tool_call|functionCall|insertMessage|replace|review`：未发现任何 confirm/approve/preview 逻辑；命中仅为 functionCalling 解析、callFunc、以及工具结果返回。
  - **事实结论**：在公开 3.2.3 源码中，AI 发起的 functionCalling 被 `callFunc` 解析后**直接执行**，没有强制用户确认/预览步骤；错误以文本回传给 AI，由 AI 决定重试/修正。

- `sdkjs-plugins/content/ai/scripts/engine/engine.js`（commit 828dffa；1363 行）
  - 工具注入：`if (content.tools) { provider.addTools(objRequest.body, content.tools); }`；`isSimpleStream = content.tools ? true : false`；流式响应中检测 tool calls（`tc.id`、`tc.type`、`tc.function.name`、`tc.function.arguments`），累积到 `allTools[index]`，最终 `finalToolCalls = Object.values(allTools)`。
  - grep `confirm|approve|preview|undo|reject|callFunc|tools`：未发现 confirm/approve/preview/undo 相关逻辑。
  - **事实结论**：engine 负责把 tools schema 传给模型并解析 tool call；未发现确认/预览/撤销 UI 或强制流程。

- `sdkjs-plugins/content/ai/scripts/chat.js`（commit 828dffa）
  - `_renderToolCall(item)`：渲染 `.tool_call_message` / `.tool_call_content`；可折叠 header（`TOOL_CALL_HEADER_MODE = 'name'`，名称截断 40 字符）；`tool_call_details` 中显示 call arguments 与 result；支持多个 calls（`item.calls`）与展开状态保持。
  - 响应操作按钮（`actionButtons`）：
    - Copy
    - “Replace original text” → `insertEngine('replace', plainText)`
    - “Insert result” → `insertEngine('insert', htmlContent)`
    - “In comment” → `insertEngine('comment', plainText)`
    - “As review” → `insertEngine('review', htmlContent)`
  - `insertEngine` 发送 `window.Asc.plugin.sendToPlugin("onChatReplace", { type, data })`。
  - 对非 word 编辑器（`this.info && this.info.editorType !== "word"`），从 actionButtons 中移除 “As review”（因此 cell 编辑器没有该按钮）。
  - **事实结论**：这些按钮是用户在聊天回复上手动选择“插入/替换/评论/审阅”的入口，不是 functionCalling 写入前的强制确认；tool call 详情面板提供可折叠的参数/结果展示，便于事后查看。**未发现“执行前预览/拒绝工具调用”的 UI 逻辑。**

- **撤销（undo）事实**：
  - `fill-missing-data.js` 与 `format-table.js` 使用 `Asc.Editor.callMethod("StartAction", ["GroupActions", ...])` / `EndAction ["GroupActions"]` 包裹批量写入；`fill-missing-data.js` 还用 `Block` 动作名 `"AI (" + requestEngine.modelUI.name + ")"` 包裹 AI 请求。
  - 这表明官方源码通过编辑器 action grouping 支持撤销分组；但公开文档中未找到独立的 ONLYOFFICE AI 交互规范/“必须确认/预览/撤销”政策 → **规范未知**；源码可确认的是分组动作与自动执行。

- **权限/错误事实**：
  - 配置 `mediaAccess: ["microphone"]`。
  - 参数校验与 `AgentState.ToolError`（invalid range、invalid chartType 等）会在工具结果中返回给 AI。
  - `config.json` `EditorsSupport` 含 `"cell"`，AI 插件在表格编辑器中可用。
  - 跨 sheet：已核对 helpers 一律 `Api.GetActiveSheet()`，没有 sheet 名称/workbook 参数；`fillMissingData` 使用 active selection 或显式 A1 range；`formatTable` 使用 selection/used range。**是否其它 helper 或 writeMacro 可跨 sheet：未知（未逐行核对）**。

### 3.5 官方博客/文档：v10 AI Tools、扩展框架、Spreadsheet API

- **ONLYOFFICE 官方博客 “8 best AI tools for working with documents in 2026”**（URL 路径 `2026/11`；搜索结果元数据显示 2026-11-20，正文未显示日期；访问 2026-12-21）
  - URL: https://www.onlyoffice.com/blog/2026/11/best-ai-tools-for-working-with-documents
  - 关键原文：
    - “With version 10.0, ONLYOFFICE Docs replaced its earlier AI plugin with **AI Tools**, a dedicated tab available in the document, spreadsheet, presentation, and PDF editors.”
    - “In spreadsheets, it creates and explains formulas, cleans up data, spots trends, and suggests charts.”
    - “supports OpenAI, Claude, Gemini, Mistral, DeepSeek... local models via Ollama or LM Studio. With a properly configured local setup, documents can be processed without sending their contents to an external AI provider.”
    - “The desktop editors go a step further with an AI Chat that processes local files without opening them, including several files at once.”
    - “save your own prompts, create quick AI actions... AI assistants that keep working in background...”
  - 事实提示：官方博客称 v10 已用 AI Tools 替代早期 AI plugin；与此同时 GitHub `onlyoffice.github.io` 的 AI plugin 仍在更新（最新 commit 2026-12-16，version 3.2.3）。两者是官方并存产物；它们的版本对应、镜像关系、AI Tools 是否复用同 repo → 官方抓取页面未说明，记为 **未知**。

- **官方博客 “How to add custom features to the ONLYOFFICE AI plugin”**（URL 路径 `2025/12`；搜索结果元数据显示 2025-12-11；访问 2026-12-21）
  - URL: https://www.onlyoffice.com/blog/2025/12/how-to-add-custom-features-to-the-onlyoffice-ai-plugin
  - 关键原文：
    - 新架构 `.dev/helpers/{word,cell,slide}`；`helpers.py` 构建 `helpers.js`。
    - `RegisteredFunction` 定义 capability：name / description / parameters JSON Schema / examples / call。
    - 示例 `describeImage`：`call` 中使用 `Asc.Editor.callCommand`、`Api.GetDocument` / range selection；将选中的图片数据与 prompt 发送给 `AI.Request.create(AI.ActionType.Chat).chatRequest(messages, false, callback)`；结果通过 `insertMessage` 插入文档；支持 vision provider 检查。
    - 该文档是扩展框架，不是完整的 AI 编辑交互规范；其中没有强制预览/确认/撤销流程。

- **ONLYOFFICE API 文档：Spreadsheet API**（前轮抓取，本轮未重抓）
  - URL: https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api
  - 关键点：`builder.OpenFile` 单文件、`GetActiveSheet()`、`GetRange("A1").SetValue`、`SaveFile`。
  - URL: https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/GetRange
  - 关键点：`GetRange` 支持 A1 / A1:E1 / A1:A10 / A1:E10，返回 ApiRange。
  - 仅作 API/范围边界参考，不能当作 AI 交互规范。

- **ONLYOFFICE API 文档：Document permissions**（前轮抓取）
  - URL: https://api.onlyoffice.com/docs/docs-api/usage-api/config/document/permissions
  - 关键点：edit / comment / review / copy / download / print / protect / modifyFilter 等 per-document permissions；`edit=false` 时 viewer 不能切 editor。仅作权限边界参考。

- **ONLYOFFICE `aiSettings` 搜索摘要（未独立验证）**
  - 搜索命中 URL: https://api.onlyoffice.com/zh-CN/docs/docs-api/get-started/configuration/server-config/ai-settings/
  - 本轮 FetchURL 英文路径返回空响应体，搜索 snippet 显示参数：`aiSettings.version` int default `3`、`aiSettings.timeout` string default `"5m"`、`aiSettings.proxy` string default `""`、`aiSettings.allowedCorsOrigins` string[] default `["https://onlyoffice.github.io","https://onlyoffice-plugins.github.io"]`。
  - 状态：**仅搜索摘要，官方页面正文未成功抓取/未独立验证**；报告中不作为已证实事实。

### 3.6 ONLYOFFICE 未知项

- 是否存在公开的 AI 编辑确认/预览/撤销“规范文档”：本轮未发现；公开源码显示自动执行 + GroupActions，不能据此断言官方禁止或要求确认 → **规范未知**。
- AI tools 是否总是自动执行；用户能否在 tool call 执行前取消/修改参数：源码中未发现 → **未知**。
- 跨 sheet/workbook 的 AI 上下文选择规则：所核对 helpers 仅 active sheet；其它 helper/writeMacro 规则未核对 → **未知**。
- v10 AI Tools 与 GitHub AI plugin 3.2.3 的关系、AI Tools 是否有独立的预览/确认/撤销行为 → **未知**。
- `aiSettings` 参数与权限关系 → 仅搜索摘要，**未验证**。

---

## 4. Zoho Sheet（Zia）

- 官方帮助 **Get AI recommended charts and pivots for your data**（页面未显示日期；访问 2026-12-21）
  - URL: https://help.zoho.com/portal/en/kb/sheet/getting-data-analysis-done/articles/get-ai-recommended-charts-and-pivots-for-your-data
  - 关键原文：
    - “Zia, Zoho Sheet's Artificial Intelligence recommends personalized charts and pivots for your data. You can even ask queries in natural language about the data to Zia.”
    - “Click on [Zia icon] in the side pane. By default, the insights tab will open.”
    - “Edit the range to get contextually suggested charts and tables.”
    - 或 select range → Tools > Zia。
    - “Hover over the chart or table... Click on the '+' symbol... Alternatively, click, drag and drop charts from side panel to spreadsheet.”
    - “You can click on the 'Zoom' symbol... to have a closer look... before you do so.”（在加入前可放大查看）
    - Ask Zia：“Enter your queries... In the answer, you will find the result, along with a chart or a pivot table to represent it, or the formula Zia used... You can click and drag these formulas to drop them in the cell you choose.”
    - Insights by Zia：side pane 默认 top 2 insights；点击 Insights 查看 detailed analysis。
  - 交互事实：有 side pane / range 上下文输入、推荐对象预览（zoom）与手动拖放/选择加入；公式由用户拖入指定 cell。没有“AI 直接修改单元格”的说明；**计划/确认/撤销未说明 → 未知**；跨 sheet、权限、错误限制未说明 → **未知**。

- 官方产品页 **Zia**（FetchURL 返回西班牙语本地化正文；页面未显示日期；访问 2026-12-21）
  - URL: https://www.zoho.com/sheet/zia.html
  - 关键原文（西语，报告如实注明返回语言）：Zia recomendará gráficos... añadir por drag-and-drop；pivot tables；preguntas en lenguaje sencillo；respuestas con gráficos；tablas dinámicas；fórmulas；insights；móvil con voz。
  - 与英文搜索摘要一致方向，但未取得英文原文；不作为完整官方原文引用。

- 官方分析页 **Analyze**（FetchURL 返回西班牙语正文；页面未显示日期；访问 2026-12-21）
  - URL: https://www.zoho.com/sheet/analyze.html
  - 关键原文（西语）：“Zia: Deja que la inteligencia artificial se encargue del análisis de datos... Zia te ayudará a analizar datos mediante la creación automática de gráficos, la generación de tablas dinámicas, y la respuesta a dudas relacionadas con datos.”
  - 同样未提及直接编辑/计划/撤销/跨 sheet/权限。

---

## 5. GrapeCity SpreadJS 17.1.5（固定组件，仅作交互参考）

- 固定约束：组件为 **GrapeCity Spread.Sheets 17.1.5**，不可替换；仅作交互参考。本报告不能把更高版本的 AI 能力当作 17.1.5 的能力。
- 官方 SpreadJS v19 发布页（FetchURL 成功；页面未显示精确发布日期；访问 2026-12-21）
  - URL: https://developer.mescius.com/spreadjs/releases/spreadjs-19
  - 关键原文：
    - “With v19, SpreadJS introduces an optional **AI Assistant add-on** including a powerful new set of AI-driven features designed to transform how users interact with JavaScript spreadsheets.”
    - “The SpreadJS AI Assistant offers: Formula Generation & Explanation Using Natural Language; PivotTable Generation Based on Descriptive Input; AI Worksheet Functions for Text Processing & Translation.”
    - “Use natural language in the AI Formula Editor to instantly generate Excel-style formulas and get clear, step-by-step explanations of complex formulas...”
    - “AI-powered PivotTable tools... through simple natural language input.”
    - “AI functions in SpreadJS let you query data, translate content, and analyze sentiment directly in cells...”
  - 官方区分：这是 **v19** 的 optional AI Assistant add-on；不能视为 17.1.5 已有功能。页面同时提到 v19 起旧 npm 包 `@grapecity/spread-sheets` 不再更新，需迁移到 `@mescius/spread-sheets`。
- **17.1.5 官方 AI 交互规范**：本轮未找到/未验证；→ **未知**。报告中不引用第三方对 17.1.5 的 AI 功能描述。

---

## 6. 横向对照矩阵（截至 2026-12-21 可确认的官方事实）

| 产品 / 官方产物 | 自然语言入口 | 上下文范围 | 计划 / 预览 / 确认 | 执行后审阅 / 撤销 | 跨 sheet 选择 | 用户控制 / 权限 | 错误 / 限制 |
|---|---|---|---|---|---|---|---|
| **Microsoft Excel Copilot（Edit / Plan / Chat）** | Copilot pane；Tools > Edit with Copilot（原 Agent Mode）；Chat/Edit switcher；Plan 菜单 | 官方示例包含 reshaping data、merging sheets；可让用户命名 columns/ranges；Plan 中可看拟用数据/能力；具体内部 payload 未知 | **Plan**：执行前审阅并确认计划，可调整；**Edit**：直接写入，“without a separate approval step”；**Chat only**：不改文件 | 写入后 **Review edits** 列出变更、跳转并高亮；**Undo this edit**、**Undo all**（按单次 request）；**Hide edits** 仅关闭高亮；Version History / Show Changes 可恢复/追踪；Review edits 分批推出；undo 条件可能失效 | 官方承认 merging sheets 属 Allow editing 多步任务；历史可按 worksheet/range/cell 查询；**AI 跨 sheet 自动选择规则未知** | 数据源可禁用；Work source 需显式 select+confirm，新 chat 重置 approvals/denials；文件权限遵循用户 view permission；共享文件改动对协作者可见；可用 Calculation Options 限制 | 编辑需 Calculation Options=Automatic；Review edits 不一定可用；Undo options can become unavailable；只报告 workbook change history 中可用的 ≤365 天变更；错误文案未知 |
| **Google Sheets Gemini in Sheets（Build 侧栏）** | Sheets 右侧自动打开 Build 侧栏；Gemini icon；可输入 prompt 或选建议 | Workspace Intelligence 综合 files/emails/chats/web；侧栏可 Add sources / Clear；native Google Sheets 最佳；**内部 sheet 选择规则未知** | 帮助页：可回答 clarification questions；“Review the plan and the template outline”；公告：“construct a plan for your approval, and then build”；编辑计划的具体按钮/拒绝交互未知 | 帮助页有 Stop 按钮、提交新 prompt 重启；**Build 编辑的 undo/version history 未在已抓 Sheets 文档明确**（Slides 有 summary+undo/version history，但不能外推） | Add sources / Clear；BigQuery Connected Sheets 可跨全量数据集并生成新 tab；**是否可选择工作簿内其它 sheet 未知** | 需合格 Workspace/Google AI plan；Workspace Intelligence 按用户内容权限；admin 可按 domain/OU/group 控数据源；Smart features 开关；反馈可取消附加数据 | 个人账号 Canvas/Build 3 次/月；US English only（2026-04 公告）；promotional limits through 2026-07-15；错误提示未知 |
| **Google Sheets AI function / Fill with Gemini** | 单元格 `=AI()` / `=Gemini()`；Insert AI column；选择区域后 Fill（drag entry point / prompt）；Ask Gemini spark button | **明确不能访问整个 spreadsheet 或 Drive 其它文件**；需把数据放在当前 spreadsheet，用可选 range；支持非连续 range 拼接 | **Generate and Insert / Refresh and Insert** 按钮触发生成和插入；Cell edit attributed to user in version history | **明确不能 undo/redo AI function**，可 regenerate output；与 Build 侧栏不同功能 | 只能用当前 sheet 的 range/引用；跨 sheet 行为按“不能访问整个 spreadsheet”与可选 range 理解，细节未知 | 行级 source attribution（2026-10-28 起，web）；按用户权限；Smart features 关闭则入口隐藏；rate limits | 仅文本输出；无 embedded AI functions；短/长期生成限制（长期需等 24h）；一次最多生成前 350 个选中 AI function 单元格；10-28 公告称 Fill with Gemini 每请求最多 3,000 cells；Box/Dropbox/Egnyte 场景不可用 |
| **Google Sheets paste convert / Gemini app / iOS** | Paste 后 “Convert to table” 按钮；Gemini app 内 prompt 生成文件并预览；iOS spark 提问 | Paste 内容是剪贴板文本；Gemini app 为独立文件生成环境；iOS 条目未提编辑 | Paste 为 single click 转表；Gemini app 可 preview 后 open in Sheets；iOS 为问答/洞察/图表 | Gemini app 可 edit（web），细节未知；iOS 未提写入/撤销 | 不适用/未知 | Convert to table 受 Smart features 开关控制；Gemini app 文件导出到 Sheets；隐私策略见 Privacy Hub | Convert 仅支持特定粘贴结构；Gemini app 非 PDF 格式仅 web；iOS 仅列问答/洞察/图表 |
| **ONLYOFFICE AI plugin 3.2.3（GitHub）** | background 插件；`onContextMenuShow/Click`、`onToolbarMenuClick`；chat UI；tool_call 折叠面板；回复按钮 Copy/Replace/Insert/In comment（cell 无 As review） | helpers 使用 `Api.GetActiveSheet()` + `ws.Selection` 或显式 A1 样式 range；`fillMissingData` 把选中范围实际值转 CSV 发 AI；无 cross-sheet 参数（已核对 helpers） | 源码中 functionCalling 经 `callFunc` **直接执行**；**未发现执行前确认/预览**；公开规范未找到 | 批量写操作包在 `StartAction ["GroupActions", ...]` / `EndAction` 中（fill-missing-data、format-table）；tool_call 面板可查看 args/result；回复操作由用户手动点击；无统一强制撤销规范 | 已核对 helpers 仅 active sheet；**其它 helper/writeMacro 未知** | 插件配置 `mediaAccess:["microphone"]`；文档 permissions（edit/comment/review/...）为平台边界；`aiSettings` 仅搜索摘要未验证 | 参数校验抛 `AgentState.ToolError`（如 invalid range、invalid chartType），错误作为工具结果回给 AI；writeMacro 失败可让 AI 重试最多 5 次；其它限制未知 |
| **ONLYOFFICE Docs v10 AI Tools** | 独立 “AI Tools” tab（document/spreadsheet/presentation/PDF 编辑器）；桌面端 AI Chat 可处理本地文件甚至多文件 | 本地模型（Ollama/LM Studio）可避免外发；桌面 AI Chat 可一次处理多个本地文件；具体上下文 UI 未在抓取页面描述 | 官方博客未描述 AI 编辑的计划/预览/确认；**未知** | 官方博客未描述撤销/审阅；**未知** | **未知** | 官方博客称可本地处理；具体权限/管理文档未抓取 | **未知** |
| **Zoho Sheet Zia** | side pane Zia icon（默认 insights tab）；Tools > Zia；自然语言 Ask Zia | 通过选择/编辑 range 获取上下文建议；具体 AI 可读范围未知 | 推荐图表/透视可 hover、Zoom 查看后手动 + 或拖放；公式由用户拖入 cell；**无计划/审批说明** | **无 AI 编辑撤销/审阅说明 → 未知** | **未知** | **未知**（帮助页未说明权限） | **未知**（帮助页未说明错误/rate limits） |
| **GrapeCity SpreadJS 17.1.5（固定）** | 仅知 v19 有 optional AI Assistant add-on（AI Formula Editor / PivotTable NL / AI Worksheet Functions）；**17.1.5 无已确认 AI 交互规范** | **未知** | **未知** | **未知** | **未知** | **未知** | **未知**；不得把 v19 能力套用到 17.1.5 |

---

## 7. 明确“未知 / 官方资料不能证明”的事项

1. 各产品内部发给模型的上下文 payload（是否包含整本 workbook、多少 cells、是否做压缩/摘要、保留日志）——微软/Google/ONLYOFFICE 均未公开完整 schema；Google 隐私页明确会 “analyzing data in a Google Sheet”，ONLYOFFICE `fillMissingData` 源码明确发送所选范围 CSV；其余未知。
2. Microsoft Excel Copilot 的跨 sheet 自动范围解析规则、sheet 选择器细节、Plan 模式在所有入口/版本是否默认可用，以及 2026-04 Excel blog 与 2026-04-30 月报的 rollout 时间差异的最终状态——未知。
3. Microsoft Edit 模式下是否存在“写入前预览/回滚事务”：官方 Review/undo 页明确 “Copilot applies changes to your workbook before you review them. You don't need to approve each edit...” 与 FAQ “without a separate approval step”；因此可证明**默认不强制逐项审批**，但官方 GA 博客把 “Making it easier to preview changes...” 列为 What's next，故当前全量预览能力不能假定存在。
4. Google Sheets Build 侧栏：审批后的逐项变更列表、拒绝/编辑计划交互、Build 编辑是否可 undo/version history、是否可按 sheet 选择写入/读取范围——官方已抓页面未完整说明，未知。
5. Google AI function 与 Fill with Gemini 的 350 cells vs 3,000 cells 差异、各计划真实配额、cell-level citation 在 UI 的交互细节——只记录各自官方原文，不推断统一配额。
6. ONLYOFFICE：是否存在公开的“AI 执行前确认/预览/撤销”政策文档未知；公开 3.2.3 源码显示自动执行与 GroupActions；v10 AI Tools 与 GitHub plugin 的版本关系未知；`aiSettings` 页面未独立抓取成功；其它 helper 与 writeMacro 的上下文/范围行为未逐行核对。
7. Zoho Sheet：未找到 AI 直接编辑、计划/确认/撤销、跨 sheet、权限、错误与 rate limits 的官方说明——未知。
8. GrapeCity SpreadJS 17.1.5：未找到官方 AI 交互规范；v19 AI Assistant add-on 属于更高版本，不能当作 17.1.5 能力——未知。

---

## 8. 抓取失败 / 限制记录（真实执行结果）

- Microsoft `https://support.microsoft.com/en-us/excel/copilot/review-and-undo-changes-made-by-copilot-in-excel` FetchURL 早期返回空响应体；随后通过 `change-history` 页面 HTML 的相对链接 `copilot-in-excel-review-undo` 找到并成功抓取实际官方 URL `https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo`（`updated_at` 2026-12-16 12:45 AM）。猜测的 `/office/review-and-undo-changes-made-by-copilot-in-excel` 与旧 `/excel/copilot/review-and-undo-...` URL 返回 404。
- Microsoft Learn release notes 页面非常大（FetchURL 输出约 415 KB，已保存并 Grep）；本报告只引用其中与 Excel/Copilot 编辑相关的条目。
- ONLYOFFICE `https://raw.githubusercontent.com/.../ai/scripts/engine.js` 404；实际路径为 `scripts/engine/engine.js`，随后成功抓取。
- ONLYOFFICE `aiSettings` 英文文档 FetchURL 返回空响应体；中文搜索结果 URL 仅取得搜索摘要，未独立验证。
- Google Workspace API limits 页面早期无 `?hl=en` 时返回孟加拉语，后以 `?hl=en` 成功抓取（前轮）；仅作平台 API 边界。
- Google Support 帮助页（`docs/answer/15877199`、`docs/answer/16959434`、`docs/answer/14356410`）正文未显示更新日期；HTML 中也未提取到可靠 `datePublished/dateModified`；报告统一标“页面未显示日期（访问 2026-12-21）”。
- Google 产品页 `zoho.com/sheet/zia.html` 与 `zoho.com/sheet/analyze.html` FetchURL 返回西班牙语本地化正文；已如实注明返回语言。
- 早期 WebSearch 对某些官方 Review/undo 精确 URL 的检索只返回第三方/二手文章；本报告不把第三方文章当官方原文，最终事实均来自成功抓取的官方页面或官方源码。
- GrapeCity 17.1.5 官方 AI 交互规范本轮未获取到；只成功抓取并确认了 v19 发布页的 AI Assistant add-on 描述。

---

## 9. 官方来源清单（按产品）

### Microsoft
1. Get started with Copilot in Excel — https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel — 页面 `updated_at` 2026-12-15 09:42 PM
2. Edit with Copilot in Excel — https://support.microsoft.com/en-us/office/edit-with-copilot-in-excel-a2fd6fe4-97ac-416b-b89a-22f4d1357c7a — `updated_at` 2026-12-15 09:42 PM
3. Copilot in Excel tips — https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips — `updated_at` 2026-12-15 09:42 PM
4. FAQ about Copilot in Excel — https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel — `updated_at` 2026-12-15 09:42 PM
5. Copilot in Excel data sources — https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-data-sources — `updated_at` 2026-12-09 06:45 AM
6. Review and undo edits made by Copilot in Excel — https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo — `updated_at` 2026-12-16 12:45 AM
7. Review the change history of your workbook with Copilot in Excel — https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-change-history — `updated_at` 2026-12-15 09:42 PM
8. Get started editing with Copilot in Office — https://support.microsoft.com/en-us/office/copilot-frontier/get-started-editing-with-copilot-in-office — `updated_at` 2026-09-09 04:56 PM
9. Get started with Agent Mode in Word, Excel, and PowerPoint — https://support.microsoft.com/en-us/topic/get-started-with-agent-mode-in-word-excel-and-powerpoint-4d322d7f-5e89-4f66-9fa4-57d328b156ff — 页面日期未取得
10. What's New in Excel (April 2026) — https://techcommunity.microsoft.com/blog/excelblog/whats-new-in-excel-april-2026/4502696 — 标题月份 2026-04，页面正文未显示精确发布时间
11. What's New in Microsoft 365 Copilot | April 2026 — https://techcommunity.microsoft.com/blog/microsoft-copilot-blog/what%E2%80%99s-new-in-microsoft-365-copilot--april-2026/4510935 — `postTime` 2026-04-30T08:30:00.026-07:00
12. What's New in Excel (August 2026) — https://techcommunity.microsoft.com/blog/excelblog/whats-new-in-excel-august-2026/4527283 — `postTime` 2026-08-25T06:00:00.040-07:00
13. Copilot's agentic capabilities in Word, Excel, and PowerPoint are generally available — https://www.microsoft.com/en-us/microsoft-365/blog/2026/04/22/copilots-agentic-capabilities-in-word-excel-and-powerpoint-are-generally-available/ — URL 日期 2026-04-22（正文 “Today...”）
14. Microsoft 365 Copilot release notes — https://learn.microsoft.com/en-us/copilot/improve/release-notes — 最新区间 2026-12-02 至 2026-12-15（访问 2026-12-21）
15. Microsoft 365 Copilot privacy — https://learn.microsoft.com/en-us/copilot/microsoft-365/microsoft-365-copilot-privacy — 页面日期未取得

### Google
16. Build or edit entire spreadsheets with Gemini in Sheets — https://support.google.com/docs/answer/16959434 — 页面未显示日期（访问 2026-12-21）
17. Use the AI function in Google Sheets — https://support.google.com/docs/answer/15877199 — 页面未显示日期（访问 2026-12-21）
18. Create tables with Gemini（帮助页，链接由官方公告提取，本轮未逐字抓取）— https://support.google.com/docs/answer/14356410#zippy=%2Ccreate-tables-with-gemini
19. Workspace Updates 2026-04 归档 — https://workspaceupdates.googleblog.com/2026/04/ — 条目日期 2026-04-22
20. Build and edit complex spreadsheets with Gemini in Google Sheets — https://workspaceupdates.googleblog.com/2026/04/build-and-edit-complex-spreadsheets-with-Gemini-in-Google-Sheets.html — 2026-04-22
21. Effortlessly automate data entry in Google Sheets using Fill with Gemini — https://workspaceupdates.googleblog.com/2026/04/effortlessly-automate-data-entry-in-Google-Sheets-using-Fill-with-Gemini.html — 2026-04-22
22. Paste and convert unformatted text into Google Sheets tables with Gemini — https://workspaceupdates.googleblog.com/2026/04/paste-and-convert-unformatted-text-into-Google-Sheets-tables-with-Gemini.html — 2026-04-22
23. Faster performance and doubled cell limits in Google Sheets — https://workspaceupdates.googleblog.com/2026/04/faster-performance-and-doubled-cell-limits-in-Google-Sheets.html — 2026-04-22
24. Gemini updates to Docs, Sheets, Slides and Drive — https://blog.google/products-and-platforms/products/workspace/gemini-workspace-updates-march-2026/ — 2026-03-10
25. Workspace Updates 2026-10 归档 — https://workspaceupdates.googleblog.com/2026/10/ — 条目日期 2026-10-19、2026-10-28、2026-10-29、2026-10-30
26. Fill with Gemini now provides cell-level citations... — https://workspaceupdates.googleblog.com/2026/10/fill-with-gemini-now-provides-cell-level-citations-for-web-sources-and-supports-larger-requests.html — 2026-10-28
27. Create, preview, and edit files directly in the Gemini app — https://workspaceupdates.googleblog.com/2026/10/create-preview-and-edit-files-directly-in-the-Gemini-app.html — 2026-10-29
28. Analyze BigQuery data using natural language with Gemini in Google Sheets — https://workspaceupdates.googleblog.com/2026/10/analyze-bigquery-data-using-natural-language-with-Gemini-in-Google-Sheets.html — 2026-10-19
29. Gemini in Google Sheets is now available on iOS devices — https://workspaceupdates.googleblog.com/2026/10/gemini-in-google-sheets-is-now-available-on-iOS-devices.html — 2026-10-19
30. Edit entire presentations with Gemini in Google Slides — https://workspaceupdates.googleblog.com/2026/10/edit-entire-presentations-with-gemini-in-Google-Slides.html — 2026-10-30
31. Workspace Updates 2026-11 归档（MCP servers GA）— https://workspaceupdates.googleblog.com/2026/11/ — 条目 2026-11-24
32. Workspace Updates 2026-12 归档（Gemini Helium、MCP/CLI 审批控制、Business plans agent）— https://workspaceupdates.googleblog.com/2026/12/ — 条目 2026-12-16、2026-12-18
33. Google Workspace Privacy Hub — https://knowledge.workspace.google.com/admin/generative-ai/generative-ai-in-google-workspace-privacy-hub?hl=en — 页面 “Last updated: December 10, 2026”；HTML 元数据 2026-12-17 UTC
34. Google Sheets API batchUpdate — https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate — 平台 API 边界
35. Google Sheets API limits — https://developers.google.com/sheets/api/limits?hl=en — 平台 API 边界

### ONLYOFFICE
36. GitHub 仓库 — https://github.com/ONLYOFFICE/onlyoffice.github.io
37. AI 插件目录 — https://github.com/ONLYOFFICE/onlyoffice.github.io/tree/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai
38. config.json — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/config.json
39. CHANGELOG.md — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/CHANGELOG.md
40. fill-missing-data.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/fill-missing-data.js
41. format-table.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/format-table.js
42. explain-formula.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/explain-formula.js
43. add-chart.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/add-chart.js
44. helperFuncs.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/scripts/helpers/helperFuncs.js
45. engine.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/scripts/engine/engine.js
46. chat.js — https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/scripts/chat.js
47. 官方博客 8 best AI tools for working with documents in 2026 — https://www.onlyoffice.com/blog/2026/11/best-ai-tools-for-working-with-documents — URL 路径 2026/11（搜索元数据 2026-11-20，正文未显示日期）
48. 官方博客 How to add custom features to the ONLYOFFICE AI plugin — https://www.onlyoffice.com/blog/2025/12/how-to-add-custom-features-to-the-onlyoffice-ai-plugin — URL 路径 2025/12（搜索元数据 2025-12-11，正文未显示日期）
49. Spreadsheet API — https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api
50. GetRange — https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/GetRange
51. Document permissions — https://api.onlyoffice.com/docs/docs-api/usage-api/config/document/permissions
52. aiSettings（仅搜索摘要，未验证）— https://api.onlyoffice.com/zh-CN/docs/docs-api/get-started/configuration/server-config/ai-settings/

### Zoho
53. Zia help — https://help.zoho.com/portal/en/kb/sheet/getting-data-analysis-done/articles/get-ai-recommended-charts-and-pivots-for-your-data — 页面未显示日期（访问 2026-12-21）
54. Zia product page（返回西语）— https://www.zoho.com/sheet/zia.html — 页面未显示日期（访问 2026-12-21）
55. Analyze page（返回西语）— https://www.zoho.com/sheet/analyze.html — 页面未显示日期（访问 2026-12-21）

### GrapeCity
56. SpreadJS v19 release page（AI Assistant add-on，v19 专属，不适用于 17.1.5）— https://developer.mescius.com/spreadjs/releases/spreadjs-19 — 页面未显示精确日期（访问 2026-12-21）
57. SpreadJS AI Assistant video（前轮搜索命中，本轮未抓取正文；搜索显示 Dec 19 2025）— https://developer.mescius.com/videos/featured/new-spreadjs-ai-assistant-add-on-in-javascript-spreadsheets

---

## 10. 交付说明

- 本文件仅新增 `RAW-LATEST-AI-INTERACTION.md`；未覆盖目录内已有的 `RAW-AI-UX-PRIVACY.md`、`RAW-MICROSOFT-GOOGLE.md`、`RAW-ONLYOFFICE-OPENSOURCE.md`、`RAW-SPREADJS.md`。
- 未修改仓库文件，未执行 git 提交，未派发 agent。
