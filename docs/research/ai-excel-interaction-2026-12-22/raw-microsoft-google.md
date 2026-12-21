# Microsoft Excel for web/Copilot 与 Google Sheets Gemini/Sheets API 官方文档原始记录

- 调研日期：2026-12-21
- 调研方式：实际调用 `WebSearch` 与 `FetchURL` 检索/抓取官方页面；以下仅记录官方来源、页面标题、原始 URL、关键原文摘录与访问失败项。
- 范围约束：仅记录事实，不形成项目方案、架构决策或实施建议。
- 说明：引号内为页面原文（主要保留英文/原语言）；中文仅为检索整理时的定位说明。所有事实均附对应官方 URL。

---

## 一、Microsoft Excel for web / Copilot

### 1. AI 常用编辑流程（Copilot in Excel）

- 来源：[Get started with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel)
  - 原文：
    > “Copilot in Excel helps you build and edit workbooks. When you're updating budgets, creating financial models, or analyzing data, Copilot uses Excel tools like tables, charts, PivotTables, and formulas to complete your requests.”
  - 原文（编辑范围）：
    > “Edit worksheets: Add, rename, and delete worksheets; insert and modify cell values and ranges; apply conditional formatting, data validation, borders, and styles; and manage workbook layout.”
  - 原文（公式/多 sheet）：
    > “Generate data and formulas: Generate data based on your prompts, perform calculations and apply formulas across multiple sheets, and summarize data.”
  - 原文（多步编辑）：
    > “Allow editing mode supports complex, multi-step tasks like reshaping data, merging sheets, or building reports with multiple elements.”
  - 原文（模式）：
    > “Copilot in Excel offers three modes: edit, plan, or chat. By default, Copilot in Excel opens in edit mode. In editing mode, Copilot in Excel can edit your workbook directly based on your requests.”
  - 原文（执行/复核流程）：
    > “After you submit a prompt, Copilot analyzes your task and creates a step-by-step plan. In editing mode, it works directly in your workbook to carry out that plan, review the results, and evaluate whether the outcome matches your intent.”
    > “Changes are already applied to your workbook; you don't need to approve each edit to keep it.”
  - 原文（平台）：
    > “Excel on the Web | Edit, chat, and plan modes.”

- 来源：[Copilot in Excel tips](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips)
  - 原文（提示词/范围）：
    > “Name the columns or ranges you want Copilot to work with, especially for formatting and analysis requests.”
    > “Start broad, then refine. If a result isn't quite right, add more detail and ask Copilot to try again.”
  - 原文（可复用任务/规则）：
    > “Create guidelines for a workbook with rules. Use built-in skills, custom skills, or skills from plugins to complete repeatable tasks.”
  - 原文（模型选择）：
    > “Before submitting a prompt, you can select which model you prefer to use. Copilot in Excel supports the latest Anthropic and OpenAI models.”
    > “Your model choice applies only to the active session. When you close Excel or end your session, Copilot reverts to the default generative AI model for Microsoft 365.”

- 来源：[Frequently asked questions about Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel)
  - 原文（直接改工作簿及协作可见性）：
    > “Direct workbook changes: Copilot applies changes directly to your workbook without a separate approval step. Anyone with access to the file can see saved changes, including people in a coauthoring session.”
  - 原文（计算设置限制）：
    > “Calculation settings: Copilot editing is only supported when Calculation Options are set to Automatic.”
  - 原文（AI 输出风险）：
    > “Copilot uses AI to generate suggestions and can sometimes make mistakes, misinterpret information, or produce inaccurate results.”
  - 原文（技能边界）：
    > “Skills do not introduce a new code-execution mechanism to Excel. Code execution occurs through existing Copilot in Excel tools, operating within approved environments.”

### 2. 批量 / 范围操作（Excel JavaScript API）

- 来源：[Core Excel object model concepts - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-core-concepts)
  - 原文（对象层级）：
    > “A Workbook contains one or more Worksheet objects. A Worksheet contains cells and sheet-level objects. A Range represents one cell or a block of contiguous cells.”
  - 原文（Range 三属性）：
    > “Ranges expose three core properties that most add-ins use right away: values to read or write cell values. formulas to read or write formulas. format to change visual formatting.”
  - 原文（无 Cell 对象）：
    > “The Excel JavaScript API doesn't have a "Cell" object or class. Instead, the Excel JavaScript API defines all Excel cells as Range objects.”
  - 原文（批处理基础）：
    > “await Excel.run(async (context) => { ... await context.sync(); });”

- 来源：[Using the application-specific API model - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/develop/application-specific-api-model)
  - 原文（批处理队列）：
    > “Any methods that you invoke or properties that you set or load on proxy objects are simply added to a queue of pending commands. When you call the sync() method on the request context (for example, context.sync()), the queued commands are dispatched to the Office application and run. These APIs are fundamentally batch-centric.”
  - 原文（减少 sync）：
    > “Performance tip: Minimize the number of sync calls. In the Excel JavaScript API, sync() is the only asynchronous operation, and it can be slow under some circumstances, especially for Excel on the web.”
  - 原文（少建对象）：
    > “Performance tip: Minimize the number of proxy objects created. Avoid repeatedly creating the same proxy object.”
  - 原文（显式 load）：
    > “Before you can read the properties of a proxy object, you must explicitly load the properties to populate the proxy object with data from the Office document, and then call context.sync().”

- 来源：[Work with Excel cells by using Range objects - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-cells)
  - 原文：
    > “A Range can represent more than one cell as long as the cells form one unbroken rectangle. Use a single Range when your add-in works with a row, a column, or any rectangular block of adjacent cells.”
    > “Use the Excel.RangeAreas object when your add-in needs to perform the same operation on multiple ranges at once and those ranges don't touch.”

- 来源：[Work with multiple ranges simultaneously in Excel add-ins - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-multiple-ranges)
  - 原文：
    > “Use RangeAreas to read or set the same thing on several separate ranges in one call.”
    > “A property is null unless all member ranges share the same value.”
    > “Set a property once on the RangeAreas object instead of looping, unless each range needs different logic.”
    > “Avoid large RangeAreas objects made of many single cells. Narrow first with getSpecialCells or other filters.”
    > “Be careful with whole columns or rows.”
  - 原文（RangeAreas 的 dataValidation 规则）：
    > “dataValidation returns a single object only if every range has the same rule, otherwise it returns null.”
  - 原文（布尔属性）：
    > “Boolean properties are true only if they're true in all ranges, otherwise they're false.”
  - 原文（不可直接增删成员）：
    > “You cannot directly add additional ranges to a RangeAreas object. For example, the collection in RangeAreas.areas does not have an add method.”

### 3. 数据验证（Excel JavaScript API）

- 来源：[Add data validation to Excel ranges - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-data-validation)
  - 原文（入口与属性）：
    > “The Range.dataValidation property, which takes a DataValidation object, is the entry point for programmatic control of data validation in Excel. The object has five properties: rule, errorAlert, prompt, ignoreBlanks, type.”
    > “ignoreBlanks — Specifies whether the data validation rule applies to blank cells in the range. Defaults to true.”
  - 原文（与手工验证一致/触发条件）：
    > “Data validation added programmatically behaves just like manually added data validation. In particular, note that data validation is triggered only if the user directly enters a value into a cell or copies and pastes a cell from elsewhere in the workbook and chooses the Values paste option. If the user copies a cell and does a plain paste into a range with data validation, validation is not triggered.”
  - 原文（规则互斥）：
    > “This takes a DataValidationRule object which has seven optional properties. No more than one of these properties may be present in any DataValidationRule object. The property that you include determines the type of validation.”
  - 原文（列表来源）：
    > “The source property specifies the list of valid values. The string argument refers to a range containing the names. You can also assign a comma-delimited list such as "Sue, Ricky, Liz".”
    > “source: "=Names!$A$1:$A$3"”
  - 原文（错误提示样式）：
    > “The style property determines whether the user gets an informational alert, a warning, or a "stop" alert. Only stop actually prevents the user from adding invalid data. The pop-ups for warning and information have options that allow the user enter the invalid data anyway.”
  - 原文（清除）：
    > “The range you clear doesn’t need to precisely match the range on which you added data validation. If the two ranges aren't an exact match, only overlapping cells are cleared.”
    > “Clearing data validation from a range will also clear any data validation that a user has added manually to the range.”

### 4. 跨 sheet 引用（Excel）

- 来源：[Create or change a cell reference - Microsoft Support](https://support.microsoft.com/en-us/excel/create-or-change-a-cell-reference)
  - 原文：
    > “Data on other worksheets in the same workbook.”
    > “Create a cell reference to another worksheet ... You can refer to cells that are on other worksheets in the same workbook by prepending the name of the worksheet followed by an exclamation point (!) to the start of the cell reference.”
    > “=Sheet2!B2 | Cell B2 on Sheet2 | The value in cell B2 on Sheet2.”
  - 原文（特殊名称）：
    > “If the name of the other worksheet contains nonalphabetical characters, you must enclose the name (or the path) within single quotation marks (').”

- 来源：[Excel JavaScript API Core concepts](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-core-concepts)
  - 原文：
    > “formulas to read or write formulas.”
    > “await Excel.run(async (context) => { ... totalRange.formulas = totalFormulas; ... await context.sync(); });”

### 5. 性能限制与资源约束（Excel / Excel JavaScript API）

- 来源：[Excel JavaScript API performance optimization - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/performance)
  - 原文（快速策略）：
    > “Batch loads and writes: group property load calls, then make a single context.sync().”
    > “Minimize object creation: operate on block ranges instead of many single-cell ranges.”
    > “Write data in arrays, then assign once to a target range.”
    > “Suspend screen updating or calculation only around large changes.”
    > “Avoid per-iteration Excel.run or context.sync() inside loops.”
    > “Reuse worksheet, table, and range objects instead of re-querying inside loops.”
    > “Keep payloads below size limits by chunking or aggregating before assignment.”
  - 原文（计算/界面暂停）：
    > “If you need to update a large range (such as to assign values and then recalculate dependent formulas) and interim recalculation results aren't needed, suspend calculation temporarily until the next context.sync().”
    > “Only formula calculations are suspended. Any altered references are still rebuilt. For example, renaming a worksheet still updates any references in formulas to that worksheet.”
    > “Application.suspendScreenUpdatingUntilNextSync() pauses visual updates until the next context.sync() or the end of Excel.run.”
    > “Don't call suspendScreenUpdatingUntilNextSync repeatedly (such as in a loop). Repeated calls will cause the Excel window to flicker.”
  - 原文（表格批量导入）：
    > “When you import large datasets directly into a Table, such as repeatedly calling TableRowCollection.add(), performance can degrade. Instead ... Write the entire 2D array to a range with range.values. Create the table over that populated range (worksheet.tables.add()).”
  - 原文（大小限制）：
    > “The Excel JavaScript API has size limitations for API calls. Excel on the web limits requests and responses to 5 MB. The API returns a RichAPI.Error error if this limit is exceeded. On all platforms, a range is limited to five million cells for get operations. Large ranges often exceed both limits.”
    > “When a get operation using Range.values exceeds the five-million-cell limit, the API doesn't always throw an error. In some cases, Range.values returns null instead. To avoid this, check the address of the range before you read Range.values. If the range exceeds the limit, read it in multiple smaller batches.”
  - 原文（请求载荷组成）：
    > “The payload size of a request combines: The number of API calls. The number of objects, such as Range objects. The length of the value to set or get.”

- 来源：[Excel specifications and limits - Microsoft Support](https://support.microsoft.com/en-us/office/excel-specifications-and-limits-1672b34d-7043-467e-8e27-269d656771c3)
  - 原文（工作表规模）：
    > “Total number of rows and columns on a worksheet | 1,048,576 rows by 16,384 columns”
    > “Total number of characters that a cell can contain | 32,767 characters”
    > “Sheets in a workbook | Limited by available memory (default is 1 sheet)”
    > “Undo levels | 100”
  - 原文（公式/依赖）：
    > “Length of formula contents | 8,192 characters”
    > “Internal length of formula | 16,384 bytes”
    > “Cross-worksheet dependency | 64,000 worksheets that can refer to other sheets”
    > “Dependency on a single cell | 4 billion formulas that can depend on a single cell”

- 来源（仅抓取到标题，正文未返回）：[Resource limits and performance optimization for Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/concepts/resource-limits-and-performance-optimization)
  - 抓取结果：标题返回，正文为空（失败/不完整，见失败项）。

### 6. 权限与数据边界（Copilot / Excel Add-ins）

- 来源：[Data, Privacy, and Security for Microsoft Copilot](https://learn.microsoft.com/en-us/copilot/plan/microsoft-365-copilot-privacy)
  - 原文（训练边界）：
    > “Prompts, responses, and data accessed through Microsoft Graph aren't used to train foundation LLMs, including those used by Microsoft Copilot.”
  - 原文（用户权限边界）：
    > “Microsoft Copilot only surfaces organizational data to which individual users have at least view permissions.”
    > “The permissions model within your Microsoft 365 tenant can help ensure that data won't unintentionally leak between users, groups, and tenants. Microsoft Copilot presents only data that each individual can access using the same underlying controls for data access used in other Microsoft 365 services. Semantic Index honors the user identity-based access boundary so that the grounding process only accesses content that the current user is authorized to access.”
  - 原文（存储与 Purview）：
    > “When a user interacts with Microsoft Copilot (using apps such as Word, PowerPoint, Excel, OneNote, Loop, or Whiteboard), we store data about these interactions. The stored data includes the user's prompt and Copilot's response, including citations to any information used to ground Copilot's response.”
    > “The data is encrypted while it's stored and isn't used to train foundation LLMs.”
    > “To view and manage this stored data, admins can use Content search or Microsoft Purview.”
  - 原文（区域）：
    > “Microsoft Copilot calls to the LLM are routed to the closest data centers in the region, but also can call into other regions where capacity is available during high utilization periods.”
  - 原文（隐私开关影响可用性）：
    > “If you turn off connected experiences that analyze your content on devices in your organization, Microsoft Copilot features won't be available to your users in the following apps: Excel...”

- 来源：[Copilot in Excel data sources](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-data-sources)
  - 原文（数据源选择）：
    > “You have control over the data sources available for Copilot in Excel to use. These include the web and your work resources.”
    > “To enable or disable data sources, select the Add menu in the prompt field, and then select Change data sources. Disabled data sources aren't used by Copilot in Excel.”
  - 原文（Work 源授权）：
    > “The Work source is available to customers with a commercial Microsoft Copilot subscription. Work search allows Copilot to find information from your work documents and conversations.”
    > “You're explicitly asked to select and confirm which specific work sources you're allowing Copilot to use for the response.”
    > “Starting a new chat resets your previous approvals and denials, and you need to confirm sources again.”
    > “Remember that Copilot has access to your entire conversation history during your chat session.”

- 来源：[Frequently asked questions about Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel)
  - 原文（许可/管理）：
    > “Copilot in Excel requires one of the following: A Microsoft 365 Personal or Family subscription with an AI credits plan. A Microsoft 365 Premium subscription. A commercial Microsoft Copilot subscription. A Copilot Chat-eligible Microsoft 365 or Office 365 business or enterprise subscription.”
    > “Copilot in Excel is a Microsoft Copilot Chat tool and can't be turned off independently. All admin settings for controlling access to Microsoft Copilot Chat apply.”

- 来源：[Permissions element in the manifest file - Office Add-ins](https://learn.microsoft.com/en-us/javascript/api/manifest/permissions?view=common-js-preview)
  - 原文：
    > “Specifies the level of API access for your Office Add-in; you should request permissions based on the principle of least privilege.”
    > “<Permissions> [Restricted | ReadDocument | ReadAllDocument | WriteDocument | ReadWriteDocument]</Permissions>”
  - 抓取补充：该页面仅给出权限元素语法/说明；尝试抓取 `request-permissions` 路径返回空响应（见失败项）。

### 7. 工作表管理（Excel JavaScript API）

- 来源：[Manage Excel worksheets with the JavaScript API - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-worksheets)
  - 原文（获取/激活/相对位置）：
    > “Use context.workbook.worksheets when your add-in needs the worksheet collection for the current workbook.”
    > “Use activate() to switch the Excel UI to a specific worksheet.”
    > “getFirst(), getLast(), getNext(), getPrevious()”
  - 原文（新增/复制/删除/重命名/移动/可见性）：
    > “The Worksheet.copy method adds a new worksheet that is a copy of an existing worksheet. The new worksheet's name includes a number at the end...”
    > “You can't delete a worksheet with a visibility of Very Hidden by using the delete method. To delete the worksheet, first change its visibility.”
    > “The following code sample moves a worksheet from the last position in the workbook to the first position...”
    > “sheet.visibility = Excel.SheetVisibility.hidden;”
  - 原文（ID 稳定性）：
    > “The id property of a worksheet uniquely identifies the worksheet in a given workbook. Its value stays the same even when you rename or move the worksheet. If you delete a worksheet from a workbook in Excel on Mac, the id of the deleted worksheet might be reassigned to a new worksheet that you create.”
  - 原文（工作表事件/查找/筛选/保护）：
    > “To detect these changes, register an event handler for the onChanged event of a worksheet.”
    > “The onFormulaChanged event detects when a formula itself changes, not the data value resulting from the formula's calculation.”
    > “The Worksheet object has a findAll method that searches for a specified string across the entire worksheet and returns a RangeAreas object...”
    > “Use the worksheet's protection property ... protect() ... options ... password.”

- 来源：[Manage Excel workbooks with the Excel JavaScript API - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-workbooks)
  - 原文（工作簿工作表管理相关限制）：
    > “If multiple ranges are selected, the method throws an InvalidSelection error.”（getSelectedRange）
    > “insertWorksheetsFromBase64() is supported in Excel on the web, Excel on Windows, and Excel on Mac. It isn't supported on iOS. In Excel on the web, the source worksheets also can't contain PivotTable, Chart, Comment, or Slicer elements.”
    > “Use workbook protection when your add-in needs to prevent users from adding, deleting, moving, or renaming worksheets.”
  - 原文（计算模式/保存关闭）：
    > “Application.calculationMode ... automatic ... automaticExceptTables ... manual”
    > “Use Workbook.save() to save the workbook to persistent storage.”
    > “Use Workbook.close() to close the workbook and any add-ins associated with it.”

### 8. 撤销（Excel / Copilot）

- 来源：[Undo capabilities with the Excel JavaScript API - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-undo-capabilities)
  - 原文（基础行为）：
    > “Excel add-ins support undo behavior. This preserves both actions performed by Excel JavaScript APIs and actions performed by the user in Excel. These actions are saved in the undo stack for an individual user, allowing the user to step back through their actions when desired.”
  - 原文（分组）：
    > “The Excel JavaScript API also supports undo grouping. This allows you to group multiple API calls into a single undoable action for your add-in user... This is done with the mergeUndoGroup property provided to the Excel.run function.”
    > “If an API within the group doesn't offer undo support, the UndoNotSupported error is thrown...”
  - 原文（不支持 API 影响）：
    > “Most Excel JavaScript APIs do support undo actions. However, see the following table for a list of APIs that do not support undo behavior.”
    > “If you call an unsupported API in your add-in, the user’s undo stack is cleared starting from that API call, and a user cannot undo actions past that point.”
  - 原文（表格中与本调研相关的项）：
    > “Worksheet.copy | No | No”；“Worksheet.delete | No | No”；“Worksheet.name | Yes | No”；“Worksheet.position | Yes | No”；“Worksheet.visibility | Yes | No”（列分别为 Excel on the web / Excel on Windows and Excel on Mac）；“Workbook.save | No | No”；“WorksheetProtection.protect | No | No”
  - 原文（应用模型文档的提醒）：
    > “Undo is partially supported by the application-specific Office JavaScript APIs. This means that users may be able to revert changes made by add-ins through the undo command. If a particular API doesn't support undo, the application's undo stack is cleared... Don't design your add-in in such a way that it relies on undo support.” — [Using the application-specific API model](https://learn.microsoft.com/en-us/office/dev/add-ins/develop/application-specific-api-model)

- 来源：[Copilot in Excel tips](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips)
  - 原文：
    > “Select Review edits below a response to see what changed. When available, use Undo this edit to undo changes in a selected review item or Undo all to undo all changes from that request.”
    > “To restore an earlier version of the workbook, use Version History.”
  - 原文（自动保存）：
    > “Copilot in Excel runs in workbooks with autosave enabled or disabled. To experiment with Copilot in Excel changes without automatically saving those changes to a workbook, disable autosave.”

- 来源：[Frequently asked questions about Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel)
  - 原文：
    > “To check or undo changes from a request, see Review and undo changes made by Copilot in Excel. To restore an earlier version of the workbook, use Version History.”
  - 来源：[Review the change history of your workbook with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-change-history)
    > “To review or undo changes from a single Copilot request, use Review edits below that response. This list is separate from the workbook's change history.”
    > “Copilot only reports changes that are available in the workbook's change history. Excel tracks supported changes for up to 365 days. Some edits might not appear if they were made with an unsupported version of Excel or by using a feature that isn't tracked.”

### 9. 协作（Excel coauthoring / AutoSave）

- 来源：[Coauthoring in Excel add-ins - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/co-authoring-in-excel-add-ins)
  - 原文（同步边界）：
    > “Excel automatically synchronizes workbook content (such as cell values, formatting, table data) across all coauthors. However, Excel doesn't synchronize your add-in's JavaScript variables, objects, or in-memory state. Each user runs their own instance of your add-in with separate memory.”
  - 原文（AutoSave）：
    > “In Excel for Microsoft 365, AutoSave synchronizes changes in real-time. When you turn on AutoSave, coauthoring problems become more frequent and noticeable.”
  - 原文（事件刷新）：
    > “When you copy workbook values to JavaScript variables, those copies don't stay synchronized with the workbook. You must explicitly refresh values or use events to detect changes.”
  - 原文（事件中不要弹 UI）：
    > “When coauthoring is active, your event handlers run for all users when any user makes a change. This behavior creates a critical design constraint.”
    > “Only show dialogs, alerts, or modal UI in response to explicit user actions, such as button clicks or menu selections.”
  - 原文（表格行冲突）：
    > “When your add-in uses TableRowCollection.add while coauthors are editing the same table or nearby cells, Excel detects a merge conflict. Users see a yellow bar prompting them to refresh, and recent changes might be lost.”
    > “Instead of using the Table API, set values in the range directly below the table. Excel automatically expands the table without creating conflicts.”
  - 原文（数据验证/表下方数据）：
    > “For the Range.values approach to work reliably: No data validation rules below the table: Remove data validation rules from cells below the table, or apply validation to entire columns instead of specific cell ranges.”
    > “Handle existing data below the table: If users have data below your table, insert a blank row first.”

---

## 二、Google Sheets Gemini / Google Sheets API

### 1. AI 常用编辑流程（Gemini in Google Sheets）

- 来源：[AI in Google Sheets makes categorizing, summarizing or even generating hundreds of rows of text quick and painless — Google Blog](https://blog.google/products/workspace/workspace-feature-drop-ai-sheets/)
  - 原文：
    > “AI in Google Sheets makes categorizing, summarizing or even generating hundreds of rows of text quick and painless.”
    > “Simply type =AI in any cell, along with your instruction for Gemini. Gemini will then carry out your request across the specific range.”
  - 说明：该页面为 Google 官方产品博客（非开发者 API 参考），记录了 `=AI` 函数按指定范围执行 AI 指令。

- 来源：[Gemini in Google Sheets just achieved state-of-the-art performance — Google Blog](https://blog.google/products-and-platforms/products/workspace/gemini-google-sheets-state-of-the-art/)
  - 原文：
    > “Today we announced new beta features for Gemini in Sheets to help you create, organize and edit entire sheets, from basic tasks to complex data analysis — just describe what you need.”
    > “Achieving a 70.48% success rate, Gemini in Sheets not only exceeds competitors but nears human expert ability.”（SpreadsheetBench 数据集评估）

- 来源：[New ways to create faster with Gemini in Docs, Sheets, Slides and Drive — Google Blog](https://blog.google/products-and-platforms/products/workspace/gemini-workspace-updates-march-2026/)
  - 原文：
    > “Gemini in Sheets, which delivers state-of-the-art performance, now acts as your collaborative partner that creates, organizes and edits entire sheets, from basic tasks to complex data analysis — just describe what you need.”
    > “Just tell Gemini what you’re working on ... and it will set up the entire project for you, drawing on relevant details from your own emails and files.”
    > “Fill in missing data ... use "Fill with Gemini" to instantly generate custom text, categorize data and summarize data or access real-time information from Google Search.”
    > “Instead of needing to manually research the due date, tuition and more information for each school, you can populate column headers for the information you want, then drag down to let Gemini fill in the table...”
    > “These new features are starting to roll out today in beta and will be first available to Google AI Ultra and Pro subscribers — available in English globally for Google Docs, Sheets and Slides...”

- 来源：[Generative AI in Google Workspace Privacy Hub](https://support.google.com/a/answer/15706919?hl=en)
  - 原文（Gemini 访问边界）：
    > “Gemini only retrieves relevant content in Workspace that the user has access to in order to contextualize the prompt and ground responses. If the user doesn't have access to a document or email, Gemini will not retrieve that content.”
  - 原文（Sheets 外部共享/接地限制）：
    > “Other Gemini features in Workspace apps, such as Fill with Gemini in Google Sheets, have popups to inform you that internal Workspace context isn't used on externally shared documents.”
    > “In Google Sheets, cross-application grounding is disabled for autogeneration features like Fill with Gemini and AI functions.”
  - 原文（会话历史/隐私）：
    > “History is contained within the specific app where the interaction occurred. For example, your Gemini history in Google Docs is separate from your history in Gmail.”
    > “Your conversations are visible only to you. Even in shared files or folders, other collaborators cannot see your prompts or Gemini's responses.”
    > “Your content is not used for any other customers. Your content is not human reviewed or otherwise used for Generative AI model training outside your domain without permission.”

### 2. 批量 / 范围操作（Google Sheets API）

- 来源：[Read and write cell values | Google Sheets API](https://developers.google.com/sheets/api/guides/values?hl=en)
  - 原文（批量读取/写入）：
    > “In general, it's a good idea to combine multiple reads or updates with the batchGet and batchUpdate methods (respectively), as this improves efficiency.”
  - 原文（单/多范围）：
    > “To read multiple, discontinuous ranges of values from a spreadsheet, use a spreadsheets.values.batchGet request that lets you specify several ranges to retrieve.”
    > “If you want to write multiple discontinuous ranges, you can use a spreadsheets.values.batchUpdate request.”
  - 原文（数据返回）：
    > “There's no explicit limit to the amount of data returned. Errors return no data. Empty trailing rows and columns are omitted.”
  - 原文（写入解释）：
    > “RAW — The input isn't parsed and is inserted as a string. For example, the input "=1+2" places the string, not the formula, "=1+2" in the cell.”
    > “USER_ENTERED — The input is parsed exactly as if it were entered into the Sheets UI. For example, "Mar 1 2016" becomes a date, and "=1+2" becomes a formula.”
  - 原文（追加）：
    > “To append data after a table of data in a sheet, use a spreadsheets.values.append request.”
    > “By default, the input overwrites data after the table. To write the new data into new rows, use the InsertDataOption and specify insertDataOption=INSERT_ROWS.”

- 来源：[Update spreadsheets | Google Sheets API](https://developers.google.com/sheets/api/guides/batchupdate?hl=en)
  - 原文（batchUpdate 的整体性）：
    > “The spreadsheets.batchUpdate method lets you update any of these spreadsheet details. Changes are grouped in a batch so that if one request is unsuccessful, none of the other (potentially dependent) changes are written.”
  - 原文（请求类型表）：
    > “DataValidationRule | SetDataValidationRequest”
    > “Sheets | AddSheetRequest, DuplicateSheetRequest | UpdateSheetPropertiesRequest | DeleteSheetRequest”
    > “Cells (including values, formats, data validation, etc.) | InsertRangeRequest | RepeatCellRequest, UpdateCellsRequest, AppendCellsRequest | DeleteRangeRequest”
    > “AutoFillRequest / CopyPasteRequest / CutPasteRequest / DeleteDuplicatesRequest / FindReplaceRequest / PasteDataRequest / RandomizeRangeRequest / SortRangeRequest / TextToColumnsRequest / TrimWhitespaceRequest”
  - 原文（字段掩码）：
    > “Many update requests require a FieldMask. A field mask is a comma-delimited list of fields used to indicate which fields in an object to update, while leaving all other fields unchanged. Using a field mask prevents accidental overwrites of fields that aren't specified in the request.”
  - 原文（响应顺序）：
    > “These are returned in an array, with each response occupying the same index as the corresponding request. Some requests don't have responses and for those the response is empty.”

- 来源：[Method: spreadsheets.batchUpdate | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)
  - 原文（顺序/失败/协作）：
    > “Applies one or more updates to the spreadsheet. Each request is validated before being applied. If any request is not valid then the entire request will fail and nothing will be applied.”
    > “Requests will be applied in the order they are specified. If any request is not valid, no requests will be applied.”
    > “Due to the collaborative nature of spreadsheets, it is not guaranteed that the spreadsheet will reflect exactly your changes after this completes, however it is guaranteed that the updates in the request will be applied together atomically. Your changes may be altered with respect to collaborator changes.”
  - 原文（OAuth scopes）：
    > “Requires one of the following OAuth scopes: https://www.googleapis.com/auth/drive; https://www.googleapis.com/auth/drive.file; https://www.googleapis.com/auth/spreadsheets”

- 来源：[Method: spreadsheets.values.batchUpdate | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets.values/batchUpdate?hl=en)
  - 原文：
    > “Sets values in one or more ranges of a spreadsheet. The caller must specify the spreadsheet ID, a valueInputOption, and one or more ValueRanges.”
    > “responses[]: One UpdateValuesResponse per requested range, in the same order as the requests appeared.”
  - 原文（OAuth scopes）：
    > “Requires one of the following OAuth scopes: https://www.googleapis.com/auth/drive; https://www.googleapis.com/auth/drive.file; https://www.googleapis.com/auth/spreadsheets”

### 3. 数据验证（Google Sheets API）

- 来源：[Cells | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/cells?hl=en)
  - 原文（CellData.dataValidation）：
    > “dataValidation: object (DataValidationRule) — A data validation rule on the cell, if any. When writing, the new data validation rule will overwrite any prior rule.”
  - 原文（DataValidationRule 字段）：
    > “condition: object (BooleanCondition) — The condition that data in the cell must match.”
    > “inputMessage: string — A message to show the user when adding data to the cell.”
    > “strict: boolean — True if invalid data should be rejected.”
    > “showCustomUi: boolean — True if the UI should be customized based on the kind of condition. If true, "List" conditions will show a dropdown.”
  - 原文（GridRange 坐标）：
    > “A range on a sheet. All indexes are zero-based. Indexes are half open, i.e. the start index is inclusive and the end index is exclusive -- [startIndex, endIndex). Missing indexes indicate the range is unbounded on that side.”

- 来源：[Other | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/other?hl=en)
  - 原文（BooleanCondition/ConditionType）：
    > “BooleanConditions are used by conditional formatting, data validation, and the criteria in filters.”
    > “values[] — The values of the condition. The number of supported values depends on the condition type. Some support zero values, others one or two values, and ConditionType.ONE_OF_LIST supports an arbitrary number of values.”
    > “ONE_OF_RANGE — The cell's value must be listed in the grid in condition value's range. Supported by data validation. Requires a single ConditionValue, and the value must be a valid range in A1 notation.”
    > “ONE_OF_LIST — The cell's value must be in the list of condition values. Supported by data validation. Supports any number of condition values, one per item in the list. Formulas are not supported in the values.”
    > “CUSTOM_FORMULA — The condition's formula must evaluate to true. Supported by data validation... Requires a single ConditionValue.”
    > “BOOLEAN — The cell's value must be TRUE/FALSE or in the list of condition values. Supported by data validation. Renders as a cell checkbox.”

- 来源：[Update spreadsheets | Google Sheets API](https://developers.google.com/sheets/api/guides/batchupdate?hl=en)
  - 原文：
    > “DataValidationRule | SetDataValidationRequest”

### 4. 跨 sheet 引用（Google Sheets / Sheets API）

- 来源：[Google Sheets API Overview](https://developers.google.com/sheets/api/guides/concepts?hl=en)
  - 原文（A1 notation 含 sheet 名）：
    > “Sheet1!A1:B2 refers to all the cells in the first two rows and columns of Sheet1.”
    > “Sheet1!A:A refers to all the cells in the first column of Sheet1.”
    > “Sheet1!A5:A refers to all the cells of the first column of Sheet 1, from row 5 onward.”
    > “'Jon's_Data'!A1:D5 refers to all the cells in the first five rows and four columns of a sheet named "Jon's_Data."”
    > “Single quotes are required for sheet names with spaces or special characters.”
  - 原文（R1C1）：
    > “Sheet1!R1C1:R2C2 refers to the first two cells in the top two rows of Sheet1.”
    > “Sheet1!R[3]C[1] refers to the cell that is three rows below and one column to the right of the current cell.”
  - 原文（sheetId 稳定）：
    > “Sheet IDs are stable, even if the sheet name changes.”

- 来源：[IMPORTRANGE - Google Docs Editors Help](https://support.google.com/docs/answer/3093340?hl=en)
  - 原文（跨 spreadsheet 导入）：
    > “Imports a range of cells from a specified spreadsheet.”
    > “range_string - A string, of the format "[sheet_name!]range" (e.g. "Sheet1!A2:B6" or "A2:B6") specifying the range to import.”
    > “The sheet_name component of range_string is optional; by default IMPORTRANGE will import from the given range of the first sheet.”
  - 原文（权限）：
    > “Spreadsheets must be explicitly granted permission to pull data from other spreadsheets using IMPORTRANGE. The first time the destination sheet pulls data from a new source sheet, the user will be prompted to grant permission.”
    > “Once access is granted, any editor on the destination spreadsheet can use IMPORTRANGE to pull from any part of the source spreadsheet. The access remains in effect until the user who granted access is removed from the source. Note that the access granted to the destination sheet counts against the 600-user share limit for the source sheet.”
  - 原文（性能/刷新/限制）：
    > “Sheets must download the entire range to your computer and will be affected by slow network, and is capped at 10MB of received data per request.”
    > “Limit chains of IMPORTRANGE across multiple sheets. Avoid cycles of IMPORTRANGE.”
    > “IMPORTRANGE automatically checks for updates every hour while the document is open, even if the formula and spreadsheet don’t change.”
    > “IMPORTRANGE updates can propagate to other sheets when you chain sheets together.”
    > “If you turn on “Disable options to download, print, and copy” in a source spreadsheet, you can’t use new IMPORTRANGE formulas to export data.”

### 5. 性能限制与配额（Google Sheets API / Sheets）

- 来源：[Usage limits | Google Sheets API](https://developers.google.com/sheets/api/limits?hl=en)
  - 原文（请求大小/配额）：
    > “While Sheets API has no hard size limits for an API request, users might experience limits from different processing components not controlled by Google Sheets. To speed up requests, we recommend a 2 MB maximum payload.”
    > “Sheets API has per-minute quotas, and they're refilled every minute. For example, there's a read request limit of 300 per minute per project.”
    > “Read requests | Per minute per project 300 | Per minute per user per project 60”
    > “Write requests | Per minute per project 300 | Per minute per user per project 60”
  - 原文（批请求计数/原子性/超时）：
    > “Each batch request, including any subrequest, is counted as one API request toward your usage limit.”
    > “All Sheets requests are applied atomically. That is, if any request is not valid then the entire update is unsuccessful and none of the (potentially dependent) changes are applied.”
    > “There's a maximum time limit for processing one API request. When Sheets processes a request for more than 180 seconds, the request returns a timeout error.”
  - 原文（重试/每日）：
    > “For Sheets API REST requests, there's no limit to the number of requests you can make per day if you stay within the per-minute quotas.”
    > “For all time-based errors (maximum of N requests per X minutes), we recommend your code catches the exception and uses a truncated exponential backoff...”
  - 原文（MCP 配额，独立于 REST）：页面另有 Sheets MCP server 配额表：read 3,000/min/project、60/min/user/project；write 600/min/project、60/min/user/project；standard tier 5,000/day/project。

- 来源：[Files you can store in Google Drive - Google Drive Help](https://support.google.com/drive/answer/37603?hl=en)
  - 原文：
    > “Spreadsheets — Up to 20 million cells or 100MB for spreadsheets that are created in or converted to Google Sheets.”
    > “When you convert a document from Excel to Google Sheets, any cell with more than 50,000 characters will be removed in Sheets.”
    > “Up to 200k rows for pivot tables in Connected Sheets. Up to 500k rows or 5m cells for extracts in Connected Sheets.”

- 来源：[IMPORTRANGE - Google Docs Editors Help](https://support.google.com/docs/answer/3093340?hl=en)
  - 原文：
    > “IMPORTRANGE is an external data function ... requires an internet connection to work. Sheets must download the entire range to your computer and will be affected by slow network, and is capped at 10MB of received data per request.”
    > “A user must consider the sum of all Import functions usage across all open documents they create. An edit that a collaborator makes could also count against your quota.”
    > “Limit chains of IMPORTRANGE across multiple sheets. Avoid cycles of IMPORTRANGE.”

### 6. 权限与数据边界（Google Sheets API / Gemini）

- 来源：[Choose Google Sheets API scopes | Google Sheets API](https://developers.google.com/sheets/api/scopes?hl=en)
  - 原文（scope 粒度）：
    > “Note that Sheets API scopes are applied to a spreadsheet file and cannot be limited to a specific sheet.”
    > “To prevent modification of a sheet, use a ProtectedRange to define a cell or range of cells that cannot be edited.”
  - 原文（scopes 表）：
    > “https://www.googleapis.com/auth/spreadsheets — See, edit, create, and delete all your Google Sheets spreadsheets. — Sensitive”
    > “https://www.googleapis.com/auth/spreadsheets.readonly — See all your Google Sheets spreadsheets. — Sensitive”
    > “https://www.googleapis.com/auth/drive.file — See, edit, create, and delete only the specific Google Drive files you use with this app. — Recommended / Non-sensitive”
    > “https://www.googleapis.com/auth/drive — See, edit, create, and delete all of your Google Drive files. — Restricted”
    > “https://www.googleapis.com/auth/drive.readonly — See and download all your Google Drive files. — Restricted”
  - 原文（最小权限）：
    > “Generally, you should choose the most narrowly focused scope possible and avoid requesting scopes that your app doesn't require.”
    > “When possible, we recommend using non-sensitive scopes as it grants per-file access scope and narrows access to specific features needed by an app.”

- 来源：[Configure the OAuth consent screen and choose scopes | Google Workspace](https://developers.google.com/sheets/api/guides/authorizing?hl=en)
  - 原文：
    > “You should carefully select authorization scopes to provide your app with the minimum necessary access to Google Workspace data, as users are more likely to grant consent to apps with limited and clearly defined scopes.”
    > “Sensitive and restricted scopes require additional verification and security assessments due to their access levels to user data, so consider using non-sensitive alternatives whenever possible.”
    > “Restricted scopes ... require you to go through a restricted scope verification process ... If you store restricted scope data on servers (or transmit), then you must go through a security assessment.”

- 来源：[Generative AI in Google Workspace Privacy Hub](https://support.google.com/a/answer/15706919?hl=en)
  - 原文（组织/用户边界）：
    > “Your interactions with Gemini stay within your organization. Gemini does not share your content outside your organization without your permission.”
    > “Your content is not used for any other customers. Your content is not human reviewed or otherwise used for Generative AI model training outside your domain without permission.”
    > “The strict data access control model for Gemini does not allow for inputs or session content to leak across user boundaries. The model is structured to only present data from a session to that individual user.”
  - 原文（检索权限）：
    > “Gemini only retrieves relevant content in Workspace that the user has access to in order to contextualize the prompt and ground responses. If the user doesn't have access to a document or email, Gemini will not retrieve that content.”
  - 原文（CSE/IRM/DLP）：
    > “Client-side encryption (CSE) can restrict Gemini's access to sensitive data, because no Google system or Google employee have the technical means to access CSE content...”
    > “Information Rights Management (IRM) ... can also help restrict Gemini's access to sensitive data.”
    > “Workspace DLP capabilities apply to interactions with Gemini? ... existing DLP control will continue to apply to generated output from Gemini that is inserted into Workspace services covered by DLP...”
  - 原文（外部共享/Sheets AI）：
    > “Other Gemini features in Workspace apps, such as Fill with Gemini in Google Sheets, have popups to inform you that internal Workspace context isn't used on externally shared documents.”
    > “To prevent sensitive internal information from being pulled into an externally visible document, cross-application grounding using organizational Drive and Gmail is disabled by default when a file is accessible to external collaborators, or was created outside your domain.”
    > “In Google Sheets, cross-application grounding is disabled for autogeneration features like Fill with Gemini and AI functions.”
  - 原文（审计/管理）：
    > “Google Workspace provides admins with a robust set of audit logs to track user activity and interactions with Gemini in the Gemini app and Workspace apps (Chat, Classroom, Docs, Drive, Gmail, Keep, Meet, Sheets, Slides, and Vids).”
    > “Admins have control over conversation history for their organization.”

- 来源：[IMPORTRANGE - Google Docs Editors Help](https://support.google.com/docs/answer/3093340?hl=en)
  - 原文（权限边界）：
    > “Spreadsheets must be explicitly granted permission to pull data from other spreadsheets using IMPORTRANGE.”
    > “If you turn on “Disable options to download, print, and copy” in a source spreadsheet, you can’t use new IMPORTRANGE formulas to export data. Any other formulas you’ve set up before you turned this setting on continue to function normally.”

### 7. 工作表管理（Google Sheets API）

- 来源：[Update spreadsheets | Google Sheets API](https://developers.google.com/sheets/api/guides/batchupdate?hl=en)
  - 原文（Sheets 请求类型）：
    > “Sheets | AddSheetRequest, DuplicateSheetRequest | UpdateSheetPropertiesRequest | DeleteSheetRequest”
  - 原文（同一批中的相关请求类型）：
    > “Cells (including values, formats, data validation, etc.) | InsertRangeRequest | RepeatCellRequest, UpdateCellsRequest, AppendCellsRequest | DeleteRangeRequest”
    > “Dimension (including DimensionRange) | InsertDimensionRequest, AppendDimensionRequest | UpdateDimensionPropertiesRequest, MoveDimensionRequest, AutoResizeDimensionsRequest | DeleteDimensionRequest”
  - 原文（请求顺序/失败一致性）：
    > “If one request is unsuccessful, none of the other (potentially dependent) changes are written.”
    > “Requests will be applied in the order they are specified. If any request is not valid, no requests will be applied.”（[batchUpdate 参考](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)）

- 来源：[Google Sheets API Overview](https://developers.google.com/sheets/api/guides/concepts?hl=en)
  - 原文：
    > “The Sheets resource represents a sheet. It contains a unique numeric sheetId value and sheet title as part of the SheetProperties object.”
    > “Sheet IDs are stable, even if the sheet name changes.”
    > “Spreadsheet IDs are stable, even if the spreadsheet name changes.”

### 8. 撤销（Google Sheets / Sheets API）

- 来源：[Find what's changed in a file - Computer - Google Docs Editors Help](https://support.google.com/docs/answer/190843?hl=en)
  - 原文（用户可见历史/版本）：
    > “You can see changes that have been made to a document in Google Docs, Sheets, Slides, or Vids.”
    > “At the top right, hover over Last edit to see who was the last person to update the file and when they last made changes.”
    > “To browse earlier versions of a file, you need permission to edit that file.”
    > “See who changed a specific cell in Google Sheets ... Right-click a cell ... Show edit history.”
  - 原文（历史覆盖限制）：
    > “Some changes might not show up in the edit history. Some examples are: Added or deleted rows and columns; Changes to the cell's format; Changes made by formulas; Changes made prior to restoring a past version of the spreadsheet.”
  - 原文（版本合并/删除）：
    > “The revisions for your file may occasionally be merged.”
    > “As the file owner, you can manage your document's version history to remove historical content. ... Feature availability: Deleting version history is available only for users with a personal Google Account. ... Deleting version history is permanent and cannot be undone.”

- Sheets API 官方参考/指南检索结果（失败项/缺口记录）：
  - 实际检索 `developers.google.com/sheets/api` 官方 guides/reference 页面（values、update spreadsheets、batchUpdate、batchUpdate reference、values.batchUpdate reference、limits、scopes）未发现名为 Undo 的 API 端点或 UndoRequest 类型；`spreadsheets.batchUpdate` 的 Request 官方列表包含 Add/Update/Delete/CopyPaste/FindReplace/Sort 等请求，但未列出 Undo 请求。
  - 官方 Docs Editors Help 仅记录用户界面版的版本历史/单元格编辑历史，不等同于 Sheets REST API 的撤销接口；未找到 official Google Sheets API undo 文档。

### 9. 协作（Google Sheets / Sheets API）

- 来源：[Method: spreadsheets.batchUpdate | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)
  - 原文：
    > “Due to the collaborative nature of spreadsheets, it is not guaranteed that the spreadsheet will reflect exactly your changes after this completes, however it is guaranteed that the updates in the request will be applied together atomically. Your changes may be altered with respect to collaborator changes. If there are no collaborators, the spreadsheet should reflect your changes.”
    > “Each request is validated before being applied. If any request is not valid then the entire request will fail and nothing will be applied.”

- 来源：[Usage limits | Google Sheets API](https://developers.google.com/sheets/api/limits?hl=en)
  - 原文：
    > “Users can submit multiple requests at the same time, as long as they're within the quota limit.”
    > “All Sheets requests are applied atomically. That is, if any request is not valid then the entire update is unsuccessful and none of the (potentially dependent) changes are applied.”

- 来源：[Find what's changed in a file - Computer - Google Docs Editors Help](https://support.google.com/docs/answer/190843?hl=en)
  - 原文：
    > “At the top right, hover over Last edit to see who was the last person to update the file and when they last made changes.”
    > “See who changed a specific cell in Google Sheets ... Right-click a cell ... Show edit history.”
    > “Some changes might not show up in the edit history. Some examples are: Added or deleted rows and columns ...”
    > “The revisions for your file may occasionally be merged.”

- 来源：[IMPORTRANGE - Google Docs Editors Help](https://support.google.com/docs/answer/3093340?hl=en)
  - 原文（协作更新传播）：
    > “Any update to the source document IMPORTRANGE will cause all open receiving documents to refresh and show a green loading bar.”
    > “An edit that a collaborator makes could also count against your quota.”

---

## 三、抓取/检索失败项（原始记录）

1. `WebSearch`：`site:support.microsoft.com Copilot in Excel for the web get started edit data`（首次检索）→ **No search results found**。
2. `FetchURL`：`https://support.microsoft.com/en-us/excel/copilot/review-and-undo-changes-made-by-copilot-in-excel` → **响应体为空**；该路径未能取得正文。相同主题通过官方 FAQ、Copilot tips、change history 页面取得原文。
3. `FetchURL`：`https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-coauthoring` → **响应体为空**；实际有效地址为 `https://learn.microsoft.com/en-us/office/dev/add-ins/excel/co-authoring-in-excel-add-ins`（已抓取成功）。
4. `FetchURL`：`https://learn.microsoft.com/en-us/office/dev/add-ins/concepts/resource-limits-and-performance-optimization` → **仅返回页面标题，正文为空**；相关 5MB/5,000,000 cells 限制已从 `excel/performance` 页面取得。
5. `FetchURL`：`https://developers.google.com/sheets/api/guides/authorization?hl=en` → **HTTP 404 Not Found**。
6. `FetchURL`：`https://developers.google.com/workspace/sheets/api/guides/authorization?hl=en` → **HTTP 404 Not Found**；实际有效页面为 `https://developers.google.com/sheets/api/scopes?hl=en` 与 `https://developers.google.com/sheets/api/guides/authorizing?hl=en`。
7. `FetchURL`：`https://developers.google.com/sheets/api/guides/data-validation?hl=en` → **HTTP 404 Not Found**；数据验证字段通过 Cells/Other REST 参考页取得。
8. `WebSearch`：`"Use Gemini in Google Sheets" Google Docs Editors Help` → **No search results found**；`"Gemini in Google Sheets" "support.google.com/docs"` 多次检索未返回官方 support/article URL。已改用 Google 官方 Blog 的 Gemini in Sheets 页面与 Google Workspace Privacy Hub 原文；未取得可验证的 support.google.com/docs Gemini in Sheets 帮助文章正文。
9. `FetchURL`：`https://workspace.google.com/security/gemini/` → **HTTP 404 Not Found**。
10. `FetchURL`：`https://cloud.google.com/security/compliance/gemini-for-google-workspace` → **HTTP 404 Not Found**；实际取得官方隐私原文的页面为 `https://support.google.com/a/answer/15706919?hl=en`（Generative AI in Google Workspace Privacy Hub）。
11. `FetchURL`：`https://learn.microsoft.com/en-us/office/dev/add-ins/develop/request-permissions` → **响应体为空**；权限等级通过 `Permissions element in the manifest file` 参考页取得。
12. `FetchURL`：`https://support.google.com/docs/answer/3093343?hl=en` → 实际为 `QUERY function` 页面，不是跨表引用页面；跨表引用/跨文件导入改用 `Google Sheets API Overview` 的 A1 notation 与 `IMPORTRANGE` 帮助页（`https://support.google.com/docs/answer/3093340?hl=en`）。
13. `WebSearch`：Google Sheets API 官方 undo 文档检索 → 未返回官方 API undo 端点/文档；仅取得用户界面版 `Find what's changed in a file`。已记录为未找到项，不推断 API 具备撤销能力。
14. `FetchURL`：`https://support.google.com/docs/answer/16521290?hl=en` → **HTTP 404 Not Found**（尝试定位 Gemini in Sheets 帮助页失败）。

---

## 四、已成功抓取/引用的官方页面清单

### Microsoft

1. [Get started with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel)
2. [Copilot in Excel tips](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips)
3. [Frequently asked questions about Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/frequently-asked-questions-about-copilot-in-excel)
4. [Copilot in Excel data sources](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-data-sources)
5. [Review the change history of your workbook with Copilot in Excel](https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-change-history)
6. [Data, Privacy, and Security for Microsoft Copilot](https://learn.microsoft.com/en-us/copilot/plan/microsoft-365-copilot-privacy)
7. [Core Excel object model concepts - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-core-concepts)
8. [Using the application-specific API model - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/develop/application-specific-api-model)
9. [Excel JavaScript API performance optimization - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/performance)
10. [Work with Excel cells by using Range objects - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-cells)
11. [Work with multiple ranges simultaneously in Excel add-ins - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-multiple-ranges)
12. [Add data validation to Excel ranges - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-data-validation)
13. [Manage Excel worksheets with the JavaScript API - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-worksheets)
14. [Manage Excel workbooks with the Excel JavaScript API - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-workbooks)
15. [Undo capabilities with the Excel JavaScript API - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-undo-capabilities)
16. [Coauthoring in Excel add-ins - Office Add-ins](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/co-authoring-in-excel-add-ins)
17. [Permissions element in the manifest file - Office Add-ins](https://learn.microsoft.com/en-us/javascript/api/manifest/permissions?view=common-js-preview)
18. [Create or change a cell reference - Microsoft Support](https://support.microsoft.com/en-us/excel/create-or-change-a-cell-reference)
19. [Excel specifications and limits - Microsoft Support](https://support.microsoft.com/en-us/office/excel-specifications-and-limits-1672b34d-7043-467e-8e27-269d656771c3)

### Google

1. [AI in Google Sheets — Google Blog](https://blog.google/products/workspace/workspace-feature-drop-ai-sheets/)
2. [Gemini in Google Sheets just achieved state-of-the-art performance — Google Blog](https://blog.google/products-and-platforms/products/workspace/gemini-google-sheets-state-of-the-art/)
3. [New ways to create faster with Gemini in Docs, Sheets, Slides and Drive — Google Blog](https://blog.google/products-and-platforms/products/workspace/gemini-workspace-updates-march-2026/)
4. [Generative AI in Google Workspace Privacy Hub](https://support.google.com/a/answer/15706919?hl=en)
5. [Google Sheets API Overview](https://developers.google.com/sheets/api/guides/concepts?hl=en)
6. [Read and write cell values | Google Sheets API](https://developers.google.com/sheets/api/guides/values?hl=en)
7. [Update spreadsheets | Google Sheets API](https://developers.google.com/sheets/api/guides/batchupdate?hl=en)
8. [Method: spreadsheets.batchUpdate | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)
9. [Method: spreadsheets.values.batchUpdate | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets.values/batchUpdate?hl=en)
10. [Cells | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/cells?hl=en)
11. [Other | Google Sheets API](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/other?hl=en)
12. [Usage limits | Google Sheets API](https://developers.google.com/sheets/api/limits?hl=en)
13. [Choose Google Sheets API scopes | Google Sheets API](https://developers.google.com/sheets/api/scopes?hl=en)
14. [Configure the OAuth consent screen and choose scopes | Google Workspace](https://developers.google.com/sheets/api/guides/authorizing?hl=en)
15. [Files you can store in Google Drive - Google Drive Help](https://support.google.com/drive/answer/37603?hl=en)
16. [IMPORTRANGE - Google Docs Editors Help](https://support.google.com/docs/answer/3093340?hl=en)
17. [Find what's changed in a file - Computer - Google Docs Editors Help](https://support.google.com/docs/answer/190843?hl=en)

---

## 五、边界声明

- 本报告仅记录检索到的官方文档原文及访问失败项；未对文档内容进行项目适配、方案设计或建议推导。
- 未修改任何仓库文件，未执行提交/推送，未派发子 agent。
- 抓取失败或官方帮助页缺失的条目已在“失败项”逐条保留，未用非官方来源替代为官方事实。
