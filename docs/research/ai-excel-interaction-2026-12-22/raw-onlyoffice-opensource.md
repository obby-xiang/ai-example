# ONLYOFFICE Spreadsheet Editor 与 Univer 官方文档原始调研

- 调研日期：2026-12-21
- 身份自证（规定 node 命令输出）：
  `{"agentId":"agent-336","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-336","usageModel":"DeepSeek/deepseek-flash","usageTime":1797865868337}`
- 调研方式：实际执行 WebSearch 与 FetchURL，读取 ONLYOFFICE 官方 API/Help Center 页面及 Univer 官方文档页面；以下均标注 URL 与标题，原文引用保留英文/中文原文。
- 边界：未修改仓库、未提交、未派 agent。本文只记录官方文档事实与对照，不形成项目方案。

---

## 1. ONLYOFFICE 产品与 API 入口

### [Basic concepts | ONLYOFFICE](https://api.onlyoffice.com/docs/docs-api/get-started/basic-concepts)

- 关键原文：
  > "ONLYOFFICE Docs is an open-source office suite that includes editors for documents, spreadsheets, presentations, PDFs, and fillable forms."
  >
  > "This documentation describes: How to extend the editors functionality with plugins and customization settings, or limit it to suit your use-case; How to manage editors via Automation API; How to use the WOPI protocol to integrate your application with an online office; How to integrate ONLYOFFICE Docs into a range of frameworks and Document Management Systems (DMSs)"
  >
  > "collaborating on files with other teammates in real time."
  >
  > "ONLYOFFICE Docs API is used to let the developers integrate the ONLYOFFICE Document/Spreadsheet/Presentation/Pdf Editors into their own web sites and setup and manage the editors."

### [Compare ONLYOFFICE Docs editions](https://www.onlyoffice.com/compare-editions)

- 关键原文：
  > "Community ... Free and open source ... Open source under AGPL v3"
  >
  > "Developer ... Extended API access, such as the Automation API"
  >
  > "All features in every edition."（同页特性表将 Automation API 标为 Enterprise/Developer 的 Add-on；Community 栏为否）
  >
  > "AI tools in the editors ... Central AI settings ... Local and offline AI models ... Apps: Rooms, Forms, Files, AI agents"

---

## 2. 插件、宏与自动化接口

### [Overview | ONLYOFFICE（插件）](https://api.onlyoffice.com/docs/plugins/get-started/overview)

- 关键原文：
  > "ONLYOFFICE plugins are web apps built with HTML, CSS, and JavaScript that run inside the document, spreadsheet, presentation, and PDF editors. A plugin can open a panel or a window, add toolbar buttons and context menu items, or run in the background, and it reads and changes the document through the Plugin API."
  >
  > "What plugins cannot do: Directly access the editor's internal DOM or JavaScript scope; Access the file system on the user's machine; Bypass the API to perform operations not exposed by the plugin SDK"
  >
  > "This sandboxing is intentional - it keeps the editor stable and secure regardless of what the plugin does."

- 插件与宏对照表原文：
  > **What is it?** Plugins: "HTML/CSS/JS app embedded in editor"; Macros: "JavaScript code in documents"
  >
  > **Installation**: Plugins "Required (marketplace or manual)"; Macros "None (embedded in docs)"
  >
  > **User interface**: Plugins "Full custom UI"; Macros "No UI"
  >
  > **External APIs**: Plugins "Yes (REST, GraphQL, etc.)"; Macros "No"
  >
  > **Offline use**: Plugins "Depends on features"; Macros "Fully offline"
  >
  > **Skill level**: Plugins "Intermediate"; Macros "Beginner"
  >
  > **Best for**: Plugins "Reusable tools, integrations"; Macros "Personal automation"
  >
  > **Framework support**: Plugins "Any (React, Vue, Angular, or plain HTML)"; Macros "Plain JavaScript only"
  >
  > 同页还列出 "Also available: Macros | AI Tools"。

### [Spreadsheet API | ONLYOFFICE（插件 API）](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/spreadsheet-api)

- 关键原文：
  > "The Spreadsheet API lists the methods and events a plugin can use when working with a spreadsheet in ONLYOFFICE Docs. To work with the spreadsheet content directly, such as worksheets and ranges, run Office API code in `callCommand`."
  >
  > 方法表列出的代表性方法：`AddComment`、`ChangeComment`、`GetAllComments`、`RemoveComments`、`CoAuthoringChatSendMessage`、`GetMacros`、`SetMacros`、`GetRestrictions`、`GetSelectedContent`、`GetSelectedText`、`GetVBAMacros`、`GetVersion`、`ReplaceTextSmart`、`SetCustomFunctions`、`SetPluginsOptions`、`StartAction`、`EndAction`、`ShowInputHelper` 等。
  >
  > 事件表：`onChangeCurrentSheet`、`onChangeRestrictions`、`onChangeToolbarDisableReasons`、`onClick`、`onDocumentContentReady`、`onTargetPositionChanged` 等。
  >
  > 方法表说明：`GetRestrictions` "Returns the restrictions the editor currently applies to the document."；`GetVBAMacros` "Returns all VBA macros from the document."；`SetMacros` "Sets macros to the document."

### [How to call commands | ONLYOFFICE](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/overview/how-to-call-commands)

- 关键原文：
  > "To call commands and send the data back to the editor, use the Editor.RunMacro method. In editors before version 10.0, use the callCommand method instead. Both methods allow the plugin to send structured data that can be inserted to the resulting document file (formatted paragraphs, tables, text parts, and separate words, etc.)."
  >
  > "`RunMacro` always keeps the plugin window open and recalculates the document. To close the window after the command or skip recalculation, use `callCommand`."
  >
  > "The function runs in its own context and cannot see the plugin variables. Pass everything it needs as arguments. The `Asc.scope` object is still available inside it."
  >
  > "The arguments are serialized to JSON. Strings, numbers, booleans, `null`, arrays, and plain objects arrive intact. Functions, DOM nodes, and class instances are lost or arrive as plain objects."
  >
  > "Only the JS standard types can be returned. Office JavaScript API objects, such as `ApiParagraph`, arrive in the plugin as `undefined`."
  >
  > "`RunMacro` passes the errors thrown by the function back to the plugin. If the function throws, the Promise rejects with an Error whose message contains the name and the message of the original error..."
  >
  > `callCommand` 参数包括 `func`、`isClose`（默认 `false`）、`isCalc`（默认 `true`）、`callback`；`Asc.scope` 用于向隔离上下文传参，且 "The functions cannot be passed to the callCommand method using the Asc.scope object."

### [How to call methods | ONLYOFFICE](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/overview/how-to-call-methods)

- 关键原文：
  > "To execute editor methods using the plugin, call them on the Editor object. In editors before version 10.0, use the executeMethod method instead."
  >
  > "Each method is called as a function that takes the method arguments directly and returns a Promise with the method result"
  >
  > "The method name is not checked. A misspelled name, or a method that the current editor does not have, does not throw an error: the Promise resolves with `undefined`."
  >
  > "The Promise never rejects. Editor methods report failure through their return value, as described on each method page."
  >
  > "Methods run one at a time, as with executeMethod. A call made while another one is in progress waits in a queue..."
  >
  > `executeMethod` 形式：`window.Asc.plugin.executeMethod(name, params, callback)`；返回类型 boolean。

### [Overview | ONLYOFFICE（宏）](https://api.onlyoffice.com/docs/macros/get-started/overview)

- 关键原文：
  > "ONLYOFFICE macros are lightweight JavaScript scripts that run directly inside documents using the Office JavaScript API. No installation required - write the code, run it, done."
  >
  > "Perfect for: One-click formatting (Reset text properties - quickly reset text to default formatting); Batch operations (Remove empty tables - remove all empty tables across the document); Custom calculations (Find weighted average - calculate a weighted average on the selected range); Document cleanup (Remove empty paragraphs - remove blank paragraphs across the entire presentation)"
  >
  > "Installation: None (embedded in docs)"、 "User interface: No UI"、 "External APIs: No"（同页底部引导至 Office API reference / macro examples / AI Tools）。

### [Getting started | ONLYOFFICE（宏）](https://api.onlyoffice.com/docs/macros/guides/getting-started)

- 关键原文：
  > "Macros are small scripts used to facilitate your day-to-day routine work with different types of documents. ONLYOFFICE macros use the JavaScript syntax and Office JavaScript API scripting notation."
  >
  > "cross-platform, easy to use, security, as macros do not have any access to the system. They are just JS code that runs in the same window with the editors."
  >
  > "Starting from version 7.1, the access to the `window` and `document` objects and the `alert` function is restricted from the macros because the `use strict` mode was applied to the macro scripts. Don't forget to declare variables before using them so that the macros work correctly."
  >
  > 创建入口：打开 ONLYOFFICE Desktop Editors，进入 **View** 标签，点击 **Macros** 打开 macro editor；可复制示例并运行/重命名/删除/复制宏。

### [Automation API | ONLYOFFICE](https://api.onlyoffice.com/docs/docs-api/usage-api/automation-api)

- 关键原文：
  > "Automation API enables interaction with office documents from external sources through custom interface elements. Build your own UI components while leveraging ONLYOFFICE document processing — manage comments, control review workflows, auto-fill forms, and more, all from outside the editor."
  >
  > "Automation API is available only for **ONLYOFFICE Docs Developer**. This is a premium feature available at an extra cost."
  >
  > "To start using Automation API, create a connector using the createConnector method. Create it when the editor is ready — in the onDocumentReady event handler or at any moment after this event is fired"
  >
  > "The connector provides methods to execute editor commands, listen to document events, and interact with the editor UI"
  >
  > "Reuse the created connector instead of creating a new one for each operation. Each createConnector call returns a new independent connector with its own identifier..."
  >
  > "Do not create a connector before the onDocumentReady event is fired."
  >
  > "Call disconnect when the connector is no longer needed, including before calling destroyEditor."
  >
  > "Since `commandFn` runs in an isolated context, errors inside it are not propagated to the caller. Use a try/catch block and return the result via the callback"

### [Connector class | ONLYOFFICE](https://api.onlyoffice.com/docs/docs-api/usage-api/automation-api/connector-class)

- 关键原文：
  > "The Connector class allows editing documents, spreadsheets, presentations, PDFs, and fillable forms from an external source. It has the same interface as plugins."
  >
  > 入口方法包括 `attachEvent`、`addContextMenuItem`、`addToolbarMenuItem`、`callCommand`、`connect`、`createWindow`、`detachEvent`、`disconnect`、`executeMethod`、`sendEvent`、`updateContextMenuItem`。
  >
  > `attachEvent` 说明："The list of all the available events is the same as for the plugins: Document events / Spreadsheet events / Presentation events / PDF events / Form events"；"Only one listener can be attached to an event name: attaching a listener with the same name replaces the previous one."
  >
  > `callCommand` 说明："A function containing Office JavaScript API commands to manipulate the document."；callback 支持 "Primitives, plain objects, arrays, and TypedArrays ... up to 10 levels of nesting"；`isNoCalc` "Whether to skip document recalculation... Default: `false`."
  >
  > `executeMethod` 说明："execute certain editor methods using the connector. The full list of these methods is the same as for the plugins: Document methods / Spreadsheet methods / Presentation methods / PDF methods / Form methods."
  >
  > `sendEvent` 说明可向 plugins 发送自定义事件，插件通过 `attachEditorEvent` 或 `config.json` 的 `events` 接收。

---

## 3. ONLYOFFICE Spreadsheet API：工作表、单元格、数据验证

### [Spreadsheet API | ONLYOFFICE（Office API）](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api)

- 关键原文：
  > "A spreadsheet document has a more simple structure than that of a document, most of the spreadsheet elements are nested within the worksheet element with all the other elements placed on it."
  >
  > "The cells can be given various values... The range element can contain areas and comments. Some drawn objects - images, shapes, charts - can be placed directly to the worksheet."
  >
  > "If you want to edit an already existing spreadsheet, you can open it using ONLYOFFICE Document Builder, get its elements and change them however you need."
  >
  > 示例代码：`builder.CreateFile("xlsx"); const oWorksheet = Api.GetActiveSheet(); ... oWorksheet.GetRange("A1").SetValue("New cell"); builder.SaveFile("xlsx", "example.xlsx");`

### 工作表相关方法（官方页面）

- [GetSheets | ONLYOFFICE](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/Api/Methods/GetSheets)
  > 示例：`Api.AddSheet("new_sheet_name"); let sheets = Api.GetSheets(); let sheetName1 = sheets[0].GetName(); ... sheets[1].GetRange("A1").SetValue(sheetName1);`
- [GetSheet | ONLYOFFICE](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/Api/Methods/GetSheet)
  > "Returns an object that represents a sheet."；语法 `expression.GetSheet(nameOrIndex);`；参数 `nameOrIndex` 为 "Sheet name or sheet index."；返回 `ApiWorksheet | null`。
- [AddSheet | ONLYOFFICE](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/Api/Methods/AddSheet)
  > "Creates a new worksheet."；"The new worksheet becomes the active sheet."；语法 `expression.AddSheet(sName);`；返回 `ApiWorksheet`。
- [Copy | ONLYOFFICE（ApiWorksheet）](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/Copy)
  > 搜索片段："Copies the current sheet to another location in the workbook. The copy becomes active unless the current sheet is hidden."；示例为按模板复制多个月份 sheet。
- [SetName | ONLYOFFICE（ApiWorksheet）](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/SetName)
  > "Sets a name to the current sheet."；语法 `expression.SetName(sName);`

### 单元格与范围方法（官方页面）

- [GetRange | ONLYOFFICE](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/GetRange)
  > "Returns an object that represents the selected range of the current sheet."；可表示 "A1"、"A1:E1"、"A1:A10"、"A1:E10"；返回 `ApiRange | null`。
- [SetValue | ONLYOFFICE](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiRange/Methods/SetValue)
  > "Sets a value to the current cell or cell range."；示例通过 `worksheet.GetRange("B1").SetValue("2"); ... worksheet.GetRange("B3").SetValue("=B1*B2");` 写入公式。

### 数据验证（UI 与 API）

- [Data validation | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/data-validation)
  - 关键原文：
    > "ONLYOFFICE Spreadsheet Editor offers a data validation feature that controls the parameters of the information entered in cells by users."
    >
    > "To access the data validation feature, choose a cell, a range of cells, or a whole spreadsheet you want to apply the feature to, open the Data tab, and click the Data Validation icon on the top toolbar. The opened Data Validation window contains three tabs: Settings, Input Message, and Error Alert."
    >
    > 允许类型："Any value"、"Whole number"、"Decimal"、"List"、"Date"、"Time"、"Text length"、"Other"（formula）。
    >
    > 条件："between"、"not between"、"equals"、"does not equal"、"greater than"、"less than"、"greater than or equal to"、"less than or equal to"。
    >
    > "Check the Apply these changes to all other cells with the same settings box to use the same settings to the selected range of cells or a whole worksheet."
    >
    > List 类型可提供 "Source"；Other 类型可输入 "Formula"；Input Message 可设置标题/正文/选中时显示；Error Alert 可设置 Stop/Alert/Message 和错误标题/正文/是否显示。
- [ApiValidation | ONLYOFFICE](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiValidation)
  - 关键原文：
    > "Class representing data validation."
    >
    > 属性包括 `AlertStyle`、`ErrorMessage`、`ErrorTitle`、`Formula1`、`Formula2`、`IgnoreBlank`、`InCellDropdown`、`InputMessage`、`InputTitle`、`Operator`、`Parent`、`ShowError`、`ShowInput`、`Type`、`Value`。
    >
    > 方法包括 `Add`（"Adds data validation to the specified range."）、`Delete`、`Modify`（"Modifies data validation for a range."）、`GetType`/`GetFormula1`/`GetFormula2`/`GetAlertStyle`/`GetOperator`/`GetShowError`/`GetShowInput`/`SetErrorMessage`/`SetErrorTitle`/`SetIgnoreBlank`/`SetInCellDropdown`/`SetInputMessage`/`SetInputTitle`/`SetShowError`/`SetShowInput` 等。
- [GetValidation | ONLYOFFICE（ApiRange）](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiRange/Methods/GetValidation)
  - 示例代码关键原文：
    > `const validation = range.GetValidation();`
    > `validation.Add('xlValidateWholeNumber', 'xlValidAlertWarning', 'xlGreater', 10);`
    > `worksheet.GetRange('B7').SetValue(validation.GetType());`
    > `worksheet.GetRange('B8').SetValue(validation.GetParent().GetAddress());`
- [Add | ONLYOFFICE（ApiValidation）](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiValidation/Methods/Add)
  - 搜索摘要与页面示例：
    > "Adds data validation to the specified range. Attach a data validation rule to a cell range in a spreadsheet."
    > `validation.Add("xlValidateDecimal", "xlValidAlertWarning", "xlGreater", "12");`
- [Modify | ONLYOFFICE（ApiValidation）](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiValidation/Methods/Modify)
  - 示例：
    > `targetRange.GetValidation().Modify("xlValidateDecimal", "xlValidAlertStop", "xlLess", "12");`

---

## 4. ONLYOFFICE 权限、保护与共享

### [Permissions | ONLYOFFICE](https://api.onlyoffice.com/docs/docs-api/usage-api/config/document/permissions)

- 关键原文：
  > "The permissions section defines the document permission parameters."
  >
  > `chat`: "Whether to enable the chat functionality in the document."
  >
  > `edit`: "Whether to allow editing the document or only viewing it. In case the editing permission is set to `true` the File menu will contain the Edit Document menu option; please note that if the editing permission is set to `false` the document will be opened in viewer and you will not be able to switch it to the editor even if the mode parameter is set to `edit`."
  >
  > `comment`: 页面说明当 `edit=true` 且 `comment=true` 可编辑并评论；`edit=true`、`comment=false` 时评论仅可查看；`edit=false`、`comment=true` 时可仅评论；并描述 `edit=false`、`review=false`、`comment=true` 时 `fillForms` 不生效。
  >
  > `copy`: "Whether to allow copying content to the clipboard. In case the parameter is set to `false`, pasting the content will be available within the current document editor only."
  >
  > `download`: "Whether to allow downloading the document or only viewing or editing it online."
  >
  > `fillForms`: 控制填写表单；页面注明 form filling only mode 当前仅适用于 document 和 pdf editors。
  >
  > `modifyFilter`: "Whether to apply the filter globally (`true`) affecting all the other users, or locally (`false`), i.e. for the current user only. Filter modification will only be available for the spreadsheet editor if the mode parameter is set to `edit`."；并注明 "In case the document is edited by a user with the full access rights, the filters applied by such a user will be visible to all other users despite their local settings."
  >
  > `print`: "Whether to allow printing the document."
  >
  > `protect`: "Whether to display the Protection tab on the toolbar and the Protect button in the left menu (`true`) or hide them (`false`)."
  >
  > `commentGroups`: "The groups whose comments the user can edit, remove and/or view."；`[""]` 表示不属于任何组的评论，`[]` 表示不能编辑/删除/查看任何组。

### [Sharing | ONLYOFFICE FAQ](https://api.onlyoffice.com/docs/docs-api/more-information/faq/sharing)

- 关键原文：
  > Reviewing and editing enabled: `document.permissions.edit: true`、`document.permissions.review: true`，"the user will be able to edit the document, accept/reject the changes made and switch to the review mode him-/herself."
  >
  > Reviewing only: `edit: false`、`review: true`。
  >
  > Reviewing and commenting enabled: `edit: false`、`review: true`、`comment: true`。
  >
  > Commenting only: `edit: false`、`comment: true`。
  >
  > Comments view only: `edit: true`、`comment: false`，"the adding and editing of comments will be unavailable."
  >
  > Viewer: `edit: false`、`review: false`、`fillForms: false`；若需禁用评论再设 `comment: false`；建议同时 `chat: false`。
  >
  > "Most permission parameters are independent... There are, though, several combinations, when the permission will be either enabled or disabled notwithstanding the corresponding parameter value"（给出 fillForms/comment 的组合规则）。
  >
  > "The sharing settings are stored at the document storage service and must be defined by the software integrators themselves."；`document.info.sharingSettings` 只是展示由存储服务传来的权限名称。
  >
  > 评论限制：`document.permissions.editCommentsAuthorOnly` 与 `deleteCommentsAuthorOnly` 可限制作者只能编辑/删除自己的评论；并提示 `editorConfig.mode` 必须为 `edit`。

### [Editor | ONLYOFFICE（editorConfig）](https://api.onlyoffice.com/docs/docs-api/usage-api/config/editor)

- 关键原文：
  > `editorConfig.mode`: "The editor opening mode. `edit | view`... Default: `edit`."
  >
  > `editorConfig.coEditing.mode`: "`fast | strict`... Default: `fast`."；"The `fast` mode requires autosave to be enabled, so `customization.autosave` will be forced to `true` if it is set to `false`."
  >
  > `editorConfig.coEditing.change`: "Whether to allow changing the co-editing mode in the editor interface."（默认 `true`）
  >
  > "In case `mode` setting is changed in the editor interface, it will be stored in the browser local storage and will overwrite any values sent as the `editorConfig.coEditing.mode` parameter."

### [GetRestrictions | ONLYOFFICE](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/spreadsheet-api/Methods/GetRestrictions) 与 [EditorRestrictions | ONLYOFFICE](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/pdf-api/Enumeration/EditorRestrictions)

- 关键原文：
  > `GetRestrictions`: "Returns the restrictions the editor currently applies to the document."；示例 `window.Asc.plugin.executeMethod("GetRestrictions", [], function(restrictions) { if (restrictions & 0x80) ... })`
  >
  > `EditorRestrictions`: "The current editing restrictions, a combination of the flags: `0x00` - no editing restrictions, `0x01` - allows editing form fields, `0x02` - allows editing comments and regions delimited by range permissions, `0x04` - the document is signed and cannot be changed, `0x80` - does not allow editing."
  >
  > 示例：`let canEdit = 0 === editorRestrictions;`

### [Protecting a workbook | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/protecting-a-spreadsheet/protect-workbook)

- 关键原文：
  > "The Protect Workbook option allows you to protect workbook structure and to control user's workbook manipulations so that no one can view hidden worksheets, add, move, delete, hide and rename worksheets. You can protect the workbook with or without a password. If you don't use a password, anyone can unprotect the workbook."
  >
  > "The password cannot be restored if you lose or forget it."

---

## 5. ONLYOFFICE 多 Sheet、工作簿结构与格式/公式兼容

### [Managing sheets | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/operations-with-sheets/manage-sheets)

- 关键原文：
  > "By default, a newly created spreadsheet has a single sheet."；可通过 Sheet Navigation 旁的 Plus 按钮或右键 Insert 添加 sheet；"A new sheet will be inserted after the selected one."
  >
  > 支持 activate/delete/rename/move/copy/hide/tab color；"To differentiate the sheets, you can assign different colors to the sheet tabs."
  >
  > "You can work with multiple sheets simultaneously"：使用 Shift/Ctrl 选中多个 sheet 后，可 Insert、Delete、Move or copy、Hide、Tab color、Select All Sheets、Ungroup Sheets。
  >
  > "you cannot delete all sheets in the workbook, as the workbook must contain at least one visible sheet"；"you cannot hide all sheets in the workbook, as the workbook must contain at least one visible sheet"。
  >
  > 可拖动 sheet 到另一个 book；"Currently, it's not possible to drag and drop sheets to a new workbook in Desktop Editors on Linux."；跨 book 拖拽后原 spreadsheet 的 sheet "will be deleted"。

### [Supported formats of spreadsheets | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/supported-formats)

- 关键原文：
  > "The Spreadsheet Editor allows you to open, view and edit the most popular spreadsheet file formats."
  >
  > "While uploading or opening the file for editing, it will be converted to the Office Open XML (XLSX) format. It's done to speed up the file processing and increase the interoperability."
  >
  > 抓取到的表格中：XLSX、XLSB、XLTM 的 View natively / Edit natively 为勾选；CSV、ET、ETT、FODS、ODS、OTS、SXC、TSV、XLS、XLTX、XML 等为 "View after conversion to OOXML" / "Edit after conversion to OOXML"；JPG/PNG 可原生查看；HEIF 仅转换后查看。
  >
  > 下载表列出 CSV/ET/ETT/FODS/ODS/SXC/OTS/XLS/XLSB/XLSM/XLSX/XLTM/XML 可下载为（按输入不同）CSV、JPG、ODS、OTS、PDF、PDF/A-2a、PNG、XLSB、XLSM、XLSX、XLTM、XLTX 等；页面附 `api.onlyoffice.com` conversion matrix 链接。

### [About Spreadsheet Editor | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/about)

- 关键原文：
  > "The Spreadsheet Editor is both an online and desktop application that allows you to edit spreadsheets directly in your browser."
  >
  > "print the edited spreadsheets keeping all the formatting details or download them onto your computer hard disk drive as CSV, JPG / JPEG, ODS, OTS, PDF, PDF/A, PNG, XLSX, XLTM, XLTX file."

### [How to use external links | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/basic-operations/add-external-links)

- 关键原文：
  > "In the Spreadsheet Editor, you can create an external link to a cell or a range of cells in another workbook. The external links to cells can be created between files within the current portal (in the online editor) or between local files (in the desktop editor)."
  >
  > "In the online editor, the ability to insert data via an external link must also be implemented on the integrator side (e.g., in a third-party document management system)."
  >
  > "If data in the source workbook changes, you can update values in the destination workbook without copying them manually once again."
  >
  > 链接在公式栏的显示示例：`='[SourceWorkbook.xlsx]Sheet1'!A1`
  >
  > 可通过 Data > External Links 查看/更新/Change source/Break Links；"You can refer to data in another workbook"：打开 source 与 destination，输入公式时点击另一 workbook 的 cell。

### [IMPORTRANGE function | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/functions/text-and-data/IMPORTRANGE)

- 关键原文：
  > "The IMPORTRANGE function is one of the text and data functions. It is used to import a range of cells from a specified spreadsheet."
  >
  > Syntax: `IMPORTRANGE("spreadsheet_url", "range_string")`
  >
  > `spreadsheet_url`: "Is used to specify the URL of the spreadsheet the data is imported from."；`range_string`: "A string specifying the range to import."

### [Spreadsheet formulas and functions | ONLYOFFICE](https://www.onlyoffice.com/spreadsheet-editor/formulas-and-functions)

- 关键原文：
  > "Easily calculate with over 450 spreadsheet functions"
  >
  > "work with named ranges, and calculate your sheets and entire workbooks, all in one place. Inspect results in large spreadsheets using Watch Window. Use Trace Precedents and Trace Dependents to display the relationships between formulas and cells."
  >
  > "Validate data entry ... Apply validation to numbers and texts and set detailed conditions to precisely filter out errors."
  >
  > "Protect the structure and content of a spreadsheet ... Set a password on the entire spreadsheet, workbook, and even a separate sheet. Hide formulas to keep them private. Lock cells, shapes, and text. Enable editing only in specified ranges."
  >
  > "Automate your work with macros ... create your own JavaScript macros or use existing ones ... Run macros automatically or disable them and receive notifications about macros in the editor."

### [Inserting functions | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/work-with-functions/insert-function)

- 关键原文：
  > "To perform any other calculations, you can insert the required formula manually using the common mathematical operators or insert a predefined formula — Function."
  >
  > "Generally, numeric values, logical values (TRUE, FALSE), text values (must be quoted), cell references, cell range references, names assigned to ranges and other functions can be used as function arguments."
  >
  > "Each formula must begin with the equal sign (=)."
  >
  > "If you enter new data or change the values used as arguments, recalculation of functions is performed automatically by default."；支持 F9 重算 workbook、Shift+F9 重算 current worksheet；页面列出 Text and Data、Statistical、Math and Trigonometry、Date and Time、Engineering、Database、Financial、Lookup and Reference、Information、Logical 等函数分类。

---

## 6. ONLYOFFICE AI 编辑交互与相关限制

> 官方页面存在版本/命名差异：较新的 "Enabling AI in Docs" 页面称 AI Tools 已内置、无需安装插件；而若干 AI User Guides 仍写 "AI plugin" 的安装与配置步骤。以下分别记录页面原文，不自行合并推断版本时间线。

### [Enabling AI in Docs | ONLYOFFICE](https://helpcenter.onlyoffice.com/ai/installation/cloud/configuration)

- 关键原文：
  > "The AI Tools tab gives you access to all AI features, and you can assign specific tasks to different models depending on what each model can do."
  >
  > "AI tools are built into the editors, so you don't need to install any plugins. However, for security reasons, no AI model is connected by default."
  >
  > "If the AI Tools tab is not displayed on the top toolbar, go to the Plugins tab, click Background Plugins, and make sure the AI Tools switch is turned on."
  >
  > 连接模型：AI Tools > Settings / AI Chat，选择 Provider、填 API key；可 Import Custom Provider；Base URL、Model、Profile name；模型列表在有效 API key 后才可用。
  >
  > "Model Assignment" 标签可为不同 task 选择不同模型；"The AI Settings window also has the MCP Servers and Web search tabs, where you can connect MCP servers and set up web search for your AI assistant."
  >
  > 功能列表：AI Chat、Create Quick AI Action、Summarization、Translation、Create AI assistant、Show all results、Grammar & Spelling。
  >
  > "AI can help you create and convert macros"：View > Macros > AI，支持 "Create from description" 与 "Convert from VBA"；警告称代码由所选 AI 服务处理，"Data leaks or unexpected code modifications may occur."
  >
  > "If you assign a model to a task it doesn't support, errors may occur."

### [AI inline agent | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/ai/gettingstarted/onlyoffice-and-artificial-intelligence/ai-inline-agent)

- 关键原文：
  > "The AI inline agent is a contextual assistant integrated into ONLYOFFICE editors. It appears as a panel and allows you to interact with your documents using natural language commands directly inside the editor."
  >
  > "This feature is available as part of the AI plugin and is currently provided in beta."
  >
  > "Allows you to complete common editing tasks using natural language without navigating through menus."；"Provides a set of simple built-in functions adapted to each editor."；"Maintains conversation history so you can refine results step by step."
  >
  > Features 表：Text generation and rewriting（summarize/expand/rewrite/adjust tone/style）、Smart formatting（lists/headings/restructure by description）、Data analysis and visualization（"Analyze and sort spreadsheet data and generate charts, diagrams, slides based on the provided prompt"）。
  >
  > 配置步骤：Plugins > Plugin Manager 安装/更新 AI plugin；Plugins > Background plugins 启用；AI > Settings > Edit AI models > Add 选择 provider、填 API key、更新 models list；本地 provider（LM Studio/Ollama）填 base URL 替代 API key；AI > Settings 为 Chatbot 选择 model。
  >
  > 使用：`Ctrl` + `/` 打开；Enter 提交；`Ctrl` + `Alt` + `/` 清空历史；`Esc` 关闭。
  >
  > "The plugin is disabled by default and must be enabled manually, and users are responsible for selecting and connecting their preferred AI provider."；"ONLYOFFICE is not responsible for the third-party AI models or assistants output accuracy. Since this feature is currently in beta, its behavior and functionality may change."

### [Cleaning data with AI | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor/ai-cleaning-data)

- 关键原文：
  > "The ONLYOFFICE Spreadsheet Editor allows you to use AI assistants to help clean and prepare your data for analysis."
  >
  > "By default, AI is not connected to editors for security reasons. To use AI for data cleaning, you need to install and configure the AI plugin first."
  >
  > "The Spreadsheet Editor offers two approaches that work together: AI-assisted cleaning — Use natural language prompts to identify issues, get recommendations, and generate cleaning formulas. Built-in cleaning features — Use the Remove Duplicates tool, text functions, and Find & Replace for precise corrections."
  >
  > "To open the AI prompt in the Spreadsheet Editor, press `Ctrl` + `/` (or `⌘` + `/` on macOS)."
  >
  > 具体流程示例：选数据范围、向 AI 询问重复列/近似重复/处理策略；AI 生成标准化公式后，用户在新列应用公式，再 Paste Special > Values 替换原列；AI 帮助识别缺失值并推荐填补策略（线性插值、中位数、分类均值等）。
  >
  > Limitations：
  > "**AI provides guidance, not automation**: AI helps identify issues and recommend solutions, but you apply the cleaning steps using the Spreadsheet Editor's built-in features."
  >
  > "Data cleaning operations can permanently modify your data. Always work on a copy of your original spreadsheet. ONLYOFFICE assumes no responsibility for data loss resulting from cleaning operations."

### [Data analysis with AI | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor/ai-data-analysis)

- 关键原文：
  > "The ONLYOFFICE Spreadsheet Editor allows you to use AI assistants to analyze your data, identify trends, generate insights, and create statistical summaries."
  >
  > 打开方式：AI Tools 标签 > AI Chat；右键选中数据 > AI Tools > AI Chat；`Ctrl` + `/`（macOS `⌘` + `/`）。
  >
  > AI 可分析趋势方向/变化率/季节性/异常值；生成关键发现、比较、相关性、异常、建议；生成统计摘要（均值/中位数/众数、范围/方差/标准差、最小/最大/四分位、计数/唯一值/空白、比例/增长率等）。
  >
  > 排序/筛选：AI 帮助确定多级排序或过滤条件，并对排序/筛选后的数据进行分析；手工操作仍通过 Data/Home 的排序、Filter、Custom Sort 完成。
  >
  > Limitations："Data privacy: Your data is processed by the AI service you have configured."；"Accuracy: AI-generated analysis should be verified"；"Data size: Very large datasets may need to be analyzed in smaller segments for optimal results."；"ONLYOFFICE assumes no responsibility for the accuracy or reliability of the information provided by third-party AI models and assistants."

### [Trend prediction with AI | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor/ai-trend-prediction)

- 关键原文：
  > "The ONLYOFFICE Spreadsheet Editor allows you to use AI assistants to predict future trends based on your historical data. By combining AI capabilities with the built-in forecasting functions, you can generate predictions..."
  >
  > "AI provides insights and recommendations but does not perform the mathematical forecasting. Use the built-in functions for precise calculations."
  >
  > 内置函数示例：`FORECAST.LINEAR`（线性趋势）、`FORECAST.ETS`（趋势+季节性，指数平滑）、`FORECAST.ETS.SEASONALITY`、`FORECAST.ETS.CONFINT`、`TREND`（数组公式）。
  >
  > 限制："Historical patterns may not continue"；"Data quality matters"；"Confidence decreases over time"；"AI interpretation vs. calculation"。

### [Configuring the AI plugin using the Info page | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/configuration/enterprise/docker/configure-ai-plugin)

- 关键原文：
  > "Starting from version 9.0, the Info page includes the ability to configure the AI plugin models, allowing integration and management of AI-related features directly from the interface."
  >
  > AI Models Configuration 可配置模型参数和 key、添加/编辑/删除模型；添加模型时选择 provider、model，填入 API key，并选择模型用途：Text、Images、Embeddings、Audio Processing、Content Moderation、Realtime Tasks、Coding Help、Visual Analysis。
  >
  > 安装 AI plugin 两种方式："Manual installation by users" 与 "Centralized installation for ONLYOFFICE Docs on-premises"（后者在服务端集中安装，所有用户默认可用）。

### [How to use AI in ONLYOFFICE spreadsheets: a quick guide | ONLYOFFICE Blog](https://www.onlyoffice.com/blog/2025/06/how-to-use-ai-in-onlyoffice-spreadsheets)

- 关键原文：
  > "The key AI update brought by version 9.0 to ONLYOFFICE Spreadsheet Editor is the AI function which allows you to apply correct formulas and run complex data analysis."
  >
  > "Other AI-related enhancements in ONLYOFFICE Docs 9.0 include: Creation of macros based on prompts; Conversion of VBA macros with a few clicks; OCR for PDF pages; Centralized configuration of the AI plugin for all users in the self-hosted Docs version."
  >
  > "In ONLYOFFICE, the AI integration works via a special plugin that allows you to connect various AI assistants developed by popular providers — ChatGPT, Google Gemini, Claude Sonnet, Mistral, Groq, DeepSeek, GPT4All, Ollama, Stability AI and more."
  >
  > 安装步骤：Plugins > Plugin Manager > 安装 AI plugin；Plugins > Background plugins 启用，出现 AI 标签；AI > Settings > Edit AI models 添加模型。

---

## 7. ONLYOFFICE 协作与协同编辑

### [Co-editing spreadsheets in real time | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/collaborative-editing)

- 关键原文：
  > "In Spreadsheet Editor, you can collaborate on spreadsheets in real time using two modes: Fast or Strict."
  >
  > "The number of users who are working on the current spreadsheet is specified on the right side of the editor header"；可点击图标或打开 Chat panel 查看用户列表。
  >
  > Fast mode：
  > "The Fast mode is used by default and shows the changes made by other users in real time. When you co-edit a spreadsheet in this mode, the possibility to Redo the last undone operation is not available. This mode will show the actions and the names of the co-editors when they are editing the data in cells. Different border colors also highlight the ranges of cells selected by someone else at the moment."
  >
  > Strict mode：
  > "The Strict mode is selected to hide changes made by other users until you click the Save icon to save your changes and accept the changes made by co-authors."
  > 在多人同时编辑时，"the edited cells are marked with dashed lines of different colors, the tab of the sheet where these cells are situated are marked with red marker."
  >
  > Live Viewer："The Live Viewer mode is used to see the changes made by other users in real time when the spreadsheet is opened by a user with the View only access rights."；需启用 "Show changes from other users"。
  >
  > Anonymous："Portal users who are not registered and do not have a profile are considered to be anonymous, although they still can collaborate on documents."

### [Collaboration tab | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/program-interface/collaboration-tab)

- 关键原文：
  > "The Collaboration tab allows working collaboratively in the Spreadsheet Editor. In the online version, you can share the file, select the required co-editing mode and manage comments. In the commenting mode, you can add and remove comments and communicate via chat. In the desktop version, you can only manage comments."
  >
  > Online version 可：调整 sharing settings、切换 Strict/Fast co-editing modes、add/remove comments、打开 Chat panel、track version history（均标注 online version only）；desktop version 仅 comments。

### [Version history | ONLYOFFICE Help Center](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/version-history)

- 关键原文：
  > "The Spreadsheet Editor allows you to maintain a constant team-wide approach to work flow... and you can view the version history of the spreadsheet you collaborate on."
  >
  > 查看：File > Version History 或 Collaboration > Version History 图标；列表显示版本/修订作者与创建时间，版本含版本号（例如 `ver. 2`）。
  >
  > 点击某版本可查看该版本中作者所做修改，修改以作者头像相同颜色高亮；可通过 **Close History** 返回当前版本；通过 **Restore** 回滚到选定版本/修订。

---

## 8. 对照：Univer Office SDK / Univer Sheets 官方文档

### [Univer Office SDK](https://docs.univer.ai/) 与 [Univer Sheets](https://docs.univer.ai/guides/sheets)

- 关键原文：
  > Docs Home："Univer Office SDK brings a unified Office runtime into your product, enabling humans and AI agents to work together with freely composable and embeddable spreadsheets, documents, presentations, Bases, Boards and PDFs."
  >
  > Docs Home："Spreadsheets: Familiar Excel-like interface. Supports 500+ functions, cross-sheet references, sorting & filtering, freeze panes, and rich text cell editing."
  >
  > Docs Home："High Performance: Canvas2D rendering engine with 50–60 FPS scrolling up to 6M cells."；"Formula Engine: 500+ built-in functions, custom functions, array formulas, and named ranges."；"Collaboration: Real-time collaboration with OT algorithm and conflict resolution."；"Import & Export: Import and export common formats including xlsx, csv, tsv, docx, pptx, and pdf."
  >
  > Docs Home："Headless Univer: Process documents on the server with native support for AI and automation"；"Node.js Support: Run headless Univer directly in Node.js without a browser."；"AI & Automation: LLMs and agents can directly call the Facade API for automated document read/write and analysis."
  >
  > Docs Home 页面上的动态指标区域在 FetchURL 文本中显示为 `0s Load 1M cells / 0 FPS Scroll 6M cells / 0s 20k formulas / 0+ Concurrent users`（计数器由前端动态填充；仅静态抓取，无法确认实际数字）；文本性声明为 "50–60 FPS scrolling up to 6M cells"。
  >
  > Sheets 概览："Univer Sheets is its spreadsheet component, built on Web SDK."；"Univer Sheets runs in the browser and on a Node.js server."；"Start with Quick Start."
  >
  > Sheets 概览："Creating, editing, and deleting cells, rows, and columns. Calculating values in cells with formulas. Setting number formats. Validating data and applying conditional formatting. Filtering and sorting. Controlling permissions. Inserting images. Additional features."
  >
  > Sheets 概览："Web SDK ... Running it entirely in the browser needs no backend services. Add collaboration, shared history or comments, and file conversion by composing the required modules from Univer Server SDK in your own backend. Authentication, permissions, storage, and deployment remain the responsibility of the application."
  >
  > Sheets 概览："Add Server SDK for collaboration and file conversion, and AI SDK when an agent needs to read and write workbooks."

### [Core Features | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/core)

- 关键原文：
  > "The core of Univer Sheets consists of a spreadsheet editor and the components that the editor requires: the formula engine, rendering engine, number formatting engine, design system, and UI component library."
  >
  > "Formula calculation: Adds and calculates formulas, with support for nearly every Excel function, including math, statistical, text, and date functions."
  >
  > "Gridlines and frozen panes: Shows gridlines and frozen panes, which makes large datasets easier to read and edit."
  >
  > "Plugin system: Allows the addition of custom plugins, such as formula, image, and chart plugins."
  >
  > 核心 preset 配置含 `workerURL`："Run formula calculation in a browser Worker."
  >
  > 核心 preset 配置含 `formula.initialFormulaComputing`（`CalculationMode.WHEN_EMPTY` 默认）；`maxAutoHeightCount` 默认 `1000`（"Limits how many rows can be resized automatically."）。

### [Univer Sheets API | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/core/sheets-api)

- 关键原文：
  > "Univer Sheets provides a complete spreadsheet engine, and its concepts are designed to stay as close to Microsoft Excel as is reasonable."
  >
  > "A workbook contains one or more worksheets, and it corresponds to an Excel file."；`unitId` 是 workbook 唯一标识；`subUnitId` 在 workbook 内唯一标识 worksheet；"A workbook can contain multiple worksheets, and worksheet names must be unique within one workbook."
  >
  > `univerAPI.createWorkbook(data, options)`；`univerAPI.getActiveWorkbook()`；`fWorkbook.save()` 得到 snapshot；`disposeUnit`/`univer.dispose()` 卸载。
  >
  > 工作表 API：
  > `fWorkbook.getSheets()`、`fWorkbook.getActiveSheet()`、`fWorkbook.create('Sheet2', 10, 10)`、`fWorkbook.deleteSheet(sheet)`、`fWorkbook.setActiveSheet(sheet)`、`fWorkbook.duplicateSheet(activeSheet)`、`fWorksheet.getSheetId()`、`fWorksheet.setTabColor('')`、`fWorksheet.setRowCount(100000)`、`fWorksheet.setColumnCount(30)`、`fWorksheet.refreshCanvas()`、`fWorksheet.zoom(2)`、`fWorksheet.scrollToCell(row, column)`。
  >
  > "Set row count to 100000" 及 `fWorksheet.setRowCount(100000)`（官方示例，未声明最大/推荐上限）。

### [Data Validation | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/data-validation)

- 关键原文：
  > "Data validation applies rules to cells and checks entered values against them. It catches input errors early and keeps the data in a sheet accurate and consistent."
  >
  > 支持类型："Number, Integer, Text length, Date, Checkbox, Dropdown list (single/multiple selection), Custom formula."
  >
  > 安装/使用：Preset 模式 `UniverSheetsCorePreset()` + `UniverSheetsDataValidationPreset()`；Plugin 模式 `@univerjs/data-validation`、`@univerjs/sheets-data-validation`、`@univerjs/sheets-data-validation-ui` 及对应 plugins。
  >
  > Preset/Plugin 配置：`showEditOnDropdown`（默认 `true`，显示列表下拉编辑按钮）、`showSearchOnDropdown`（默认 `true`，显示搜索框）。
  >
  > Value matching："List validation ignores case, so `green` satisfies an option written `Green`, and a referenced list follows the same rule. Number and integer rules accept numeric text only. Booleans and blank text do not satisfy them."
  >
  > Facade API：
  > `univerAPI.newDataValidation()` 返回 `FDataValidationBuilder`；主要方法包括 `build`、`requireCheckbox`、`requireDateAfter/Before/Between/EqualTo/NotBetween/OnOrAfter/OnOrBefore`、`requireFormulaSatisfied`、`requireNumberBetween/EqualTo/GreaterThan/GreaterThanOrEqualTo/LessThan/LessThanOrEqualTo/NotBetween/NotEqualTo`、`requireValueInList`、`requireValueInRange`、`setOptions`。
  >
  > 示例：
  > ```ts
  > const fRange = fWorksheet.getRange('A1:B10')
  > const rule = univerAPI.newDataValidation()
  >   .requireNumberBetween(1, 10)
  >   .setOptions({ allowBlank: true, showErrorMessage: true, error: 'Please enter a number between 1 and 10' })
  >   .build()
  > fRange.setDataValidation(rule)
  > ```
  >
  > 清除：`fRange.setDataValidation(null)`；读取：`fWorksheet.getDataValidations()`、`fWorksheet.getDataValidation(uid)`、`fRange.getDataValidation()`、`fRange.getDataValidations()`；规则方法 `copy/getCriteriaType/getCriteriaValues/getHelpText/getRanges/setCriteria/setOptions/setRanges/delete`。
  >
  > 错误检查：`fWorkbook.getAllDataValidationErrorAsync()`、`fWorksheet.getAllDataValidationErrorAsync()`、`fRange.getDataValidationErrorAsync()`；错误对象含 `sheetName`、`row`、`column`、`ruleId`、`inputValue`、`rule`。
  >
  > 校验状态：`DataValidationStatus` 枚举 `valid`、`invalid`、`validating`；`fWorkbook.getValidatorStatus()`、`fWorksheet.getValidatorStatusAsync()`、`fRange.getValidatorStatus()`。
  >
  > 事件：`SheetDataValidationChanged`、`BeforeSheetDataValidationAdd`、`BeforeSheetDataValidationDelete`、`BeforeSheetDataValidationDeleteAll`、`BeforeSheetDataValidationCriteriaUpdate`、`BeforeSheetDataValidationRangeUpdate`、`BeforeSheetDataValidationOptionsUpdate`、`SheetDataValidatorStatusChanged`；`Before*` 事件可通过 `params.cancel = true` 取消操作。
  >
  > Error style："`STOP`: Rejects the invalid entry; `WARNING`: Accepts the invalid entry and shows a warning; `INFO`: Accepts the invalid entry and shows an information message."；`renderMode` 支持 `TEXT`、`ARROW`、`CUSTOM`（默认 `CUSTOM`）。

### [Permission Control | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/core/permission)

- 关键原文：
  > "Use a workbook mode to control editing and commenting across a spreadsheet. To let selected collaborators edit a sheet or a range, protect that sheet or range. In a collaborative deployment, the server must also authorize reads, session joins, and document changes."
  >
  > `viewer` 模式允许查看和打印；`'commenter'` 允许评论但保持单元格只读；`const permission = fWorkbook.getWorkbookPermission(); await permission.setMode('viewer')`。
  >
  > `await permission.setPoint(univerAPI.Enum.WorkbookPermissionPoint.Edit, false)` 可关闭 workbook 编辑；"When the value changes, the SDK calls `IAuthzIoService.update` with the policy role `Editor` for `true` or `Owner` for `false`. To keep the policy when the document reopens, connect an authorization service."
  >
  > 工作表保护：`fWorksheet.getWorksheetPermission().protect({ allowedUsers: ['user1','user2'], name: 'My Worksheet Protection' })`；`unprotect()` 移除。
  >
  > 范围保护：`fRange.getRangePermission().protect({ name, allowViewByOthers: false, allowedUsers: [...] })`；`listRules()` 列出相交规则；`unprotect()` 移除所有相交规则。
  >
  > 诊断单元格不可编辑原因：`debugCellPermission(0, 0)` 返回覆盖 A1 的保护规则或 `undefined`；示例检查 workbook/worksheet/range 权限点。
  >
  > 权限点列表（节选原文）：输入普通单元格值需 `WorkbookEditablePermission`、`WorksheetEditPermission`、`WorksheetSetCellValuePermission`、`RangeProtectionPermissionEditPoint`；插入工作表需 `WorkbookEditablePermission`、`WorkbookCreateSheetPermission`；复制/移动/重命名/隐藏/删除工作表各有对应 `Workbook*SheetPermission`；排序需 `WorkbookEditablePermission`、`WorksheetEditPermission`、`WorksheetSortPermission` 及相交保护范围 edit point。
  >
  > Workbook 权限枚举包含 `Edit`、`View`、`Print`、`Export`、`Share`、`CopyContent`、`DuplicateFile`、`Comment`、`ManageCollaborator`、`CreateSheet`、`DeleteSheet`、`RenameSheet`、`MoveSheet`、`HideSheet`、`CopySheet`、`ViewHistory`、`RecoverHistory`、`CreateProtection`、`InsertRow`、`InsertColumn`、`DeleteRow`、`DeleteColumn`。
  >
  > "When a required point is `false`, the command is rejected before it changes the document."
  >
  > "Register your `IAuthzIoService` implementation before creating the workbook. The service must save protection rules and collaborator changes, return permissions for the current user, and propagate request failures to the caller."

### [Collaboration | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/collaboration)

- 关键原文：
  > "Collaborative editing requires a backend behind the browser editor. Begin with Collaboration integration: run the example there, then connect the application's identity, permissions, and storage."
  >
  > "Create the document through an authenticated API in the application, then load the Unit identifier that the API returns with the method below. Reuse that identifier whenever the same document is opened again."
  >
  > 设置当前用户：`univer.__getInjector().get(UserManagerService).setCurrentUser({ userID, name, avatar })`；加载：`const collaboration = univerAPI.getCollaboration(); const unit = await collaboration.loadSheetAsync('your-unit-id')`。
  >
  > "As of version 1.2.0, Univer has removed the built-in URL loading for collaborative documents. It no longer automatically reads the `unit`, `type`, and `subunit` URL parameters to load a document and activate a worksheet."；如依赖该行为，可注册自定义插件恢复。

### [Import and export | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/import-export)

- 关键原文：
  > "The APIs on this page require a conversion backend. Configure file exchange integration first so that uploads, conversion, task queries, and downloads work, and then configure the browser plugins."
  >
  > Supported formats 表：
  > Import: `.xls`, `.xlsx`, `.csv`, `.tsv`；Export: `.xlsx`, `.csv`, `.tsv`。
  >
  > "CSV and TSV export a single worksheet, without workbook formatting or the other worksheets. Pass `ExchangeFormat.CSV` or `ExchangeFormat.TSV` together with the `sheetId` to the export API; XLSX is the default. The browser API does not accept `.xlsm`, even when the conversion backend supports it."
  >
  > Import：`univerAPI.importSheetToUnitIdAsync(file)` 需要 collaboration，返回 `unitId`；`univerAPI.importSheetToSnapshotAsync(file)` 不需要 collaboration，返回 `IWorkbookData` 并通过 `univerAPI.createWorkbook(snapshot)` 创建。
  >
  > Export：`univerAPI.exportSheetByUnitIdAsync(unitId)` 需要 collaboration，返回 `File`；`univerAPI.exportSheetBySnapshotAsync(snapshot)` 不需要 collaboration，返回 `File`；`univerAPI.downloadFile(file, 'univer', 'xlsx')`。
  >
  > "As of version 1.2.0, Univer no longer includes built-in import/export menus and UI interactions. The underlying services and Facade APIs remain available."

### [Formula | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/core/formula)

- 关键原文：
  > "Formulas are a core part of Univer... The supported functions match Excel and cover math, logical, text, date, and other categories."
  >
  > "A workbook that contains many formulas can occupy the main thread for extended periods and slow down the page. Running formula calculation in a Worker limits the impact on rendering and user interaction."
  >
  > `initialFormulaComputing` 控制加载时公式计算：`CalculationMode.FORCED`（重算全部）、`CalculationMode.WHEN_EMPTY`（默认，仅计算无存储 `v` 值的公式）、`CalculationMode.NO_CALCULATION`（跳过）。
  >
  > "Configure cross-workbook bindings: If an application needs to associate a formula name with a stable document ID, it can use the reference-binding APIs provided by `@univerjs-pro/engine-formula`. This is a Pro extension. Configure a client license, replace `UniverFormulaEnginePlugin` with `UniverProFormulaEnginePlugin` during initialization, and import the Pro Facade. Only one formula engine can be registered."
  >
  > Cross-workbook references 语法表：
  > | Scenario | Example | Meaning |
  > | --- | --- | --- |
  > | Another sheet in the same workbook | `=SUM(Data!A1:A10)` | Cells in the current workbook's `Data` sheet |
  > | A range in another workbook | `=SUM('[Sales.xlsx]Data'!A1:A10)` | Cells in the `Data` sheet of `Sales.xlsx` |
  > | A table in another workbook | `=SUM(Sales.xlsx!SalesTable[Amount])` | The `Amount` column of an existing `SalesTable` table in the source workbook |
  >
  > "`Sales.xlsx` is a workbook name, not a file path or a download URL. Writing a formula does not read a file, download an Excel workbook, or connect to an editor in another browser page. To use a structured table reference, create the corresponding table first."
  >
  > "With the core formula engine, both workbooks must be loaded into the same Univer instance and share the same formula calculation environment."

### [Advanced Formula Engine | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/advanced-formula)

- 关键原文：
  > "The Advanced Formula Engine replaces the built-in formula engine. It calculates faster, handles large datasets, and supports more complex formula calculations. Error handling and debugging are better than in the default engine."
  >
  > 使用 `@univerjs/preset-sheets-advanced`（`UniverSheetsAdvancedPreset`，依赖 `UniverSheetsDrawingPreset`）或 plugin 模式 `@univerjs-pro/engine-formula`（`UniverProFormulaEnginePlugin`）；"If you have a commercial license for Univer, see Using License in Client for setup instructions."

### [Outline | Univer Office SDK](https://docs.univer.ai/guides/sheets/features/outline)

- 关键原文：
  > "The outline feature, also called grouping or dimension outline, groups rows or columns in a worksheet into collapsible groups, which makes large datasets easier to organize and summarize."
  >
  > 支持 Group rows/columns、Collapse/expand、Nested groups；Preset 模式使用 `@univerjs/preset-sheets-advanced`；plugin 模式使用 `@univerjs-pro/sheets-outline` / `@univerjs-pro/sheets-outline-ui`；如使用商业 license 需配置。
  >
  > Facade API：`fWorksheet.addRowOutline(1, 5)`、`addColumnOutline(1, 4)`、`getDimensionOutlines(...)`、`setDimensionOutlineCollapsed(id, true/false)`、`removeDimensionOutline(id)`、`clearDimensionOutlines(...)`；数据字段含 `id/unitId/subUnitId/axis/start/end/collapsed`。
  >
  > 校验："Invalid range"、"Out of bounds"、"Crossing groups"、"Maximum depth"；失败时命令不运行并通过 `SheetsOutlineErrorService` 发出错误。

### [License configuration | Univer Office SDK](https://docs.univer.ai/server/license)

- 关键原文：
  > "You obtain a License from the Univer website, which also lists the licensing options. A License consists of two files: `license.txt` holds the License content, and `licenseKey.txt` holds the key the server uses to verify it."
  >
  > 无 License 时表：Web SDK "Client features and local printing work, with watermarks on affected output"；Collaboration SDK "Free tier: 1 collaboration node, 3 collaborative editing connections"；Exchange "Free tier: 10 watermark-free exports per month; further complete exports carry watermarks"。
  >
  > "Commercial production deployments require a valid Business or Enterprise license."
  >
  > `@univerjs-pro/license` / `UniverLicensePlugin`、`UniverCollabService({ dbAdapter, license, licenseKey })`、`configureExchange({ license, licenseKey })` 等配置入口；"Never expose `licenseKey` to the frontend."

---

## 9. 关键事实对照（仅基于上述官方页面）

| 维度 | ONLYOFFICE Docs / Spreadsheet Editor | Univer Office SDK / Sheets |
| --- | --- | --- |
| 编辑与自动化入口 | 插件：HTML/CSS/JS，`window.Asc.plugin.executeMethod`（旧于 10.0）或 `Editor` 对象；`callCommand` / `Editor.RunMacro` 执行 Office API；宏为嵌入文档的 JS（[Plugins Overview](https://api.onlyoffice.com/docs/plugins/get-started/overview)、[How to call commands](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/overview/how-to-call-commands)、[How to call methods](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/overview/how-to-call-methods)） | Web SDK 的 Facade API (`univerAPI`) 与插件系统；`@univerjs/presets` / plugin 模式；Node.js headless 支持；官方称 LLM/agents 可直接调用 Facade API 做读写/分析（[Univer Office SDK](https://docs.univer.ai/)、[Univer Sheets](https://docs.univer.ai/guides/sheets)、[Core Features](https://docs.univer.ai/guides/sheets/features/core)） |
| 外部 API / 自动化 | 插件支持外部 REST/GraphQL 等；宏无外部 API、离线；Automation API 通过 `createConnector` / `Connector` 类在外部操作，但仅 Developer 版、额外付费（[Plugins Overview](https://api.onlyoffice.com/docs/plugins/get-started/overview)、[Macros Overview](https://api.onlyoffice.com/docs/macros/get-started/overview)、[Automation API](https://api.onlyoffice.com/docs/docs-api/usage-api/automation-api)、[Connector class](https://api.onlyoffice.com/docs/docs-api/usage-api/automation-api/connector-class)） | Web SDK 浏览器端可无后端运行；协作、历史、评论、文件转换需组合 Server SDK；协作需要应用提供后端、认证、权限、存储（[Univer Sheets](https://docs.univer.ai/guides/sheets)、[Collaboration](https://docs.univer.ai/guides/sheets/features/collaboration)） |
| AI 编辑交互 | 官方文档呈现两种路径：AI Tools 内置（无需安装插件，默认不连接模型，设置 provider/API key，可配置 MCP/Web search）；AI plugin / inline agent（面板、自然语言、内置函数、对话历史，beta）；AI cleaning 页面明确 "AI provides guidance, not automation"，生成公式/建议后由用户通过内置功能应用；趋势预测页面明确 AI 提供解释/建议，不做数学预测（[Enabling AI in Docs](https://helpcenter.onlyoffice.com/ai/installation/cloud/configuration)、[AI inline agent](https://helpcenter.onlyoffice.com/ai/gettingstarted/onlyoffice-and-artificial-intelligence/ai-inline-agent)、[Cleaning data with AI](https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor/ai-cleaning-data)、[Trend prediction with AI](https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor/ai-trend-prediction)） | 官方文档提供 `Office Copilot` 参考应用：可编辑 Sheets/Docs/Slides/Base/Board，选择 Ask 检查文件或 Edit 直接修改当前文件；模型 provider 可配；Node 后端运行 LangChain tool loop 与 bounded editing scripts，对 headless Univer client 执行，确认后的修改通过 collaboration channel 到浏览器；应用源码 Apache-2.0，嵌入的 Univer Pro 有独立 SDK license（[Office Copilot](https://docs.univer.ai/overview/examples/copilot)、[Univer Sheets](https://docs.univer.ai/guides/sheets)） |
| 宏/批处理 | JavaScript 宏，嵌入文档、无需安装，宏编辑器执行；示例含批量操作（跨文档移除空表等）；7.1 起限制宏访问 `window`、`document`、`alert`；`GetMacros`/`SetMacros` 在插件 Spreadsheet API 中；AI 可从描述创建宏或转换 VBA 宏（[Macros Overview](https://api.onlyoffice.com/docs/macros/get-started/overview)、[Getting started](https://api.onlyoffice.com/docs/macros/guides/getting-started)、[Plugin Spreadsheet API](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/spreadsheet-api)、[Enabling AI in Docs](https://helpcenter.onlyoffice.com/ai/installation/cloud/configuration)） | 官方文档未见独立“文档内宏”机制；通过 Facade API、插件、Server SDK 与 AI SDK 自动化；支持 headless Node.js（[Univer Office SDK](https://docs.univer.ai/)、[Univer Sheets](https://docs.univer.ai/guides/sheets)） |
| 多 Sheet | UI 默认单 sheet，支持新增、激活、删除、重命名、移动/复制、隐藏、tab 颜色、多 sheet 分组；不能删除/隐藏全部（至少一个可见）；API `GetSheets`、`GetSheet(nameOrIndex)`、`AddSheet`（新 sheet 成 active）、`ApiWorksheet.Copy`、`SetName`；插件事件 `onChangeCurrentSheet`（[Managing sheets](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/operations-with-sheets/manage-sheets)、[GetSheets](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/Api/Methods/GetSheets)、[GetSheet](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/Api/Methods/GetSheet)、[AddSheet](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/Api/Methods/AddSheet)、[Copy](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/Copy)、[Plugin Spreadsheet API](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/spreadsheet-api)） | workbook 含一个或多个 worksheet，名称唯一；`getSheets()`、`getActiveSheet()`、`create(name, rows, cols, options)`、`deleteSheet()`、`setActiveSheet()`、`duplicateSheet()`、`setRowCount(100000)`、`setTabColor()`；workbook permission 提供 Create/Delete/Rename/Move/Hide/CopySheet 权限点（[Univer Sheets API](https://docs.univer.ai/guides/sheets/features/core/sheets-api)、[Permission Control](https://docs.univer.ai/guides/sheets/features/core/permission)） |
| 数据验证 | UI 有 Any value/Whole number/Decimal/List/Date/Time/Text length/Other；条件 between/not between/equals/does not equal/greater/less/等；Input Message、Error Alert（Stop/Alert/Message）；可应用到 whole spreadsheet；Office API `ApiValidation` 类有 `Add`/`Modify`/`GetType`/`GetFormula1/2`/`GetAlertStyle` 等，示例 `range.GetValidation().Add("xlValidateDecimal", "xlValidAlertWarning", "xlGreater", "12")`（[Data validation](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/editing-rows-columns/data-validation)、[ApiValidation](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiValidation)、[GetValidation](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiRange/Methods/GetValidation)、[Add](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiValidation/Methods/Add)、[Modify](https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiValidation/Methods/Modify)） | Validation types: Number/Integer/Text length/Date/Checkbox/Dropdown(single/multiple)/Custom formula；`newDataValidation()` builder（`requireNumberBetween`、`requireValueInList`、`requireValueInRange`、`requireFormulaSatisfied` 等）；`setDataValidation(rule)`、`getDataValidations`、`getAllDataValidationErrorAsync`、`getValidatorStatus`、事件监听含 `Before*` 可 cancel；`errorStyle` STOP/WARNING/INFO；列表校验忽略大小写，number/integer 只接受 numeric text（[Data Validation](https://docs.univer.ai/guides/sheets/features/data-validation)） |
| 权限与保护 | `document.permissions` 提供 `edit`、`comment`、`review`、`copy`、`download`、`fillForms`、`modifyFilter`、`print`、`protect`、`chat` 等；`editorConfig.mode` 与 `editorConfig.coEditing`；`sharingSettings` 由存储服务提供；插件 `GetRestrictions` 返回标志组合（0x00/0x01/0x02/0x04/0x80）；UI Protect Workbook 可保护结构（阻止查看隐藏/增删移动隐藏重命名 sheet），密码不可恢复（[Permissions](https://api.onlyoffice.com/docs/docs-api/usage-api/config/document/permissions)、[Editor](https://api.onlyoffice.com/docs/docs-api/usage-api/config/editor)、[Sharing FAQ](https://api.onlyoffice.com/docs/docs-api/more-information/faq/sharing)、[GetRestrictions](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/spreadsheet-api/Methods/GetRestrictions)、[EditorRestrictions](https://api.onlyoffice.com/docs/plugins/interacting-with-editors/pdf-api/Enumeration/EditorRestrictions)、[Protect Workbook](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/protecting-a-spreadsheet/protect-workbook)） | workbook mode `viewer`/`commenter`；`getWorkbookPermission().setMode()`/`setPoint()`；worksheet `protect()`、range `protect()`/`allowViewByOthers`/`allowedUsers`、`debugCellPermission`；workbook/worksheet/range 权限点枚举；`IAuthzIoService` 必须由应用实现/接入；"server must also authorize reads, session joins, and document changes"（[Permission Control](https://docs.univer.ai/guides/sheets/features/core/permission)、[Collaboration](https://docs.univer.ai/guides/sheets/features/collaboration)） |
| Excel 兼容 | 打开/编辑时转换为 OOXML/XLSX 以提高处理速度/互操作；抓取表格中 XLSX/XLSB/XLTM 原生查看/编辑，XLS/ODS/CSV/TSV/XLTX/XML 等经转换；下载支持 CSV/JPG/ODS/OTS/PDF/PDFA/PNG/XLSB/XLSM/XLSX/XLTM/XLTX 等组合（[Supported formats](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/supported-formats)、[About](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/helpful-hints/about)） | Import `.xls/.xlsx/.csv/.tsv`；Export `.xlsx/.csv/.tsv`；CSV/TSV 仅单 worksheet，无 workbook 格式/其他 sheet；browser API 不接受 `.xlsm`（即使转换后端支持）；需要 conversion backend；API 1.2.0 起移除内置导入导出菜单/UI（[Import and export](https://docs.univer.ai/guides/sheets/features/import-export)） |
| 跨 sheet / 跨工作簿引用 | 官方文档明确 `IMPORTRANGE("spreadsheet_url", "range_string")` 从指定 spreadsheet 导入范围；外部链接可引用 another workbook，公式栏示例 `='[SourceWorkbook.xlsx]Sheet1'!A1`；在线编辑器需 integrator 实现外部链接插入数据；公式页称 450+ functions、计算 sheet 和整个 workbook、Trace Precedents/Dependents、named ranges（[IMPORTRANGE](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/functions/text-and-data/IMPORTRANGE)、[Adding external links](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/basic-operations/add-external-links)、[Formulas and functions](https://www.onlyoffice.com/spreadsheet-editor/formulas-and-functions)） | 同 workbook 其他 sheet：`=SUM(Data!A1:A10)`；其他 workbook：`=SUM('[Sales.xlsx]Data'!A1:A10)` 或 `=SUM(Sales.xlsx!SalesTable[Amount])`；`Sales.xlsx` 是 workbook name，不是路径/URL；写公式不会读文件/下载/连接另一页面；核心引擎要求两个 workbook 载入同一 Univer 实例并共享公式计算环境；stable document ID binding 属 Pro extension（[Formula](https://docs.univer.ai/guides/sheets/features/core/formula)） |
| 协作 | 实时协作 Fast/Strict 两模式；Fast 默认实时显示，不能 Redo 最后撤销；Strict 隐藏他人改动直到 Save；显示编辑者姓名/颜色、选中区域边框、sheet tab 红标；Live Viewer 供 view-only 用户实时查看；匿名用户可协作；版本历史支持查看/恢复；Online Collaboration tab 提供共享、模式、评论、Chat、版本历史，desktop 仅评论（[Co-editing](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/collaborative-editing)、[Collaboration tab](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/program-interface/collaboration-tab)、[Version history](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/collaboration/version-history)） | 协作需要应用后端/Server SDK；浏览器编辑器通过 `UserManagerService` 设置当前用户，`getCollaboration().loadSheetAsync(unitId)` 加载；1.2.0 起移除内置 URL 自动加载，可自定义插件恢复；官方称实时协作使用 OT algorithm 与 conflict resolution；应用负责身份、权限、存储、部署（[Collaboration](https://docs.univer.ai/guides/sheets/features/collaboration)、[Univer Office SDK](https://docs.univer.ai/)、[Permission Control](https://docs.univer.ai/guides/sheets/features/core/permission)） |
| 大数据/性能 | 官方公式/产品页提到 450+ functions、Watch Window、Trace Precedents/Dependents、整个 workbook 重算；未在抓取页面中找到 ONLYOFFICE 的明确行数/单元格数性能基准或最大行数上限（[Formulas and functions](https://www.onlyoffice.com/spreadsheet-editor/formulas-and-functions)、[Inserting functions](https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/work-with-functions/insert-function)） | Docs Home 文本称 Canvas2D 50–60 FPS scrolling up to 6M cells，并列出 "Load 1M cells / Scroll 6M cells / 20k formulas" 指标标签（动态计数器静态抓取显示 0）；公式页称多公式可占用主线程，`workerURL` 可在浏览器 Worker 计算公式；核心 preset 有 `maxAutoHeightCount=1000`；`setRowCount(100000)` 示例；Advanced Formula Engine 称处理 large datasets；Outline 称 large datasets 折叠分组（[Univer Office SDK](https://docs.univer.ai/)、[Core Features](https://docs.univer.ai/guides/sheets/features/core)、[Formula](https://docs.univer.ai/guides/sheets/features/core/formula)、[Advanced Formula Engine](https://docs.univer.ai/guides/sheets/features/advanced-formula)、[Outline](https://docs.univer.ai/guides/sheets/features/outline)、[Sheets API](https://docs.univer.ai/guides/sheets/features/core/sheets-api)） |

---

## 10. 失败项、空正文与检索限制记录

1. **页面返回空正文**：
   - `https://helpcenter.onlyoffice.com/ai/userguides/ai-in-the-spreadsheet-editor` — FetchURL 返回 "The response body is empty."（根路径可能不是实际内容页；其子页 `ai-cleaning-data`、`ai-data-analysis`、`ai-trend-prediction` 抓取成功）。
   - `https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiWorksheet/Methods/GetValidation` — FetchURL 返回 "The response body is empty."；实际可用的同类页面为 `https://api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api/ApiRange/Methods/GetValidation`（抓取成功）。
2. **仅返回站点横幅/无正文**：
   - `https://helpcenter.onlyoffice.com/ai/userguides` — 仅返回 "User guides" 站点横幅式内容；
   - `https://helpcenter.onlyoffice.com/ai/gettingstarted` — 仅返回 Docs 10.0 横幅；
   - `https://helpcenter.onlyoffice.com/docs/userguides/plugins` — 仅返回 Docs 10.0 横幅。
3. **WebSearch 无结果/旧路径失效**：
   - 查询 `site:api.onlyoffice.com/docs/plugin-and-macros ONLYOFFICE Plugin API overview executeMethod Spreadsheet Editor` 无结果；当前官方路径已变为 `/docs/plugins/get-started/overview`、`/docs/plugins/interacting-with-editors/...` 与 `/docs/macros/...`。
   - 查询 `site:api.onlyoffice.com/docs/plugin-and-macros macros JavaScript macro samples Spreadsheet Editor` 无结果。
   - 查询 `site:api.onlyoffice.com/docs/office-api/usage-api/spreadsheet-api "GetAllSheets" OR "GetSheets" OR "SetActiveSheet"` 仅找到 `GetSheets`；官方页面使用 `GetSheets`、`GetSheet`、`AddSheet`、`ApiWorksheet.Copy`，未找到名为 `GetAllSheets`/`SetActiveSheet` 的 ONLYOFFICE Office API 页面。
   - 查询 `site:helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor "another worksheet" OR "different sheet" formula` 无结果；同工作簿跨 sheet 的 `Sheet2!A1` 语法未在抓取到的 ONLYOFFICE 官方帮助页中明确出现，官方抓取到的是 `IMPORTRANGE`（指定 spreadsheet URL）与 external links（another workbook）。
   - 查询 `site:docs.univer.ai/guides/sheets performance large workbook row count` 仅返回 Pivot Table 等间接结果；未找到单独的 Univer“最大行数/内存基准”页面。
4. **动态内容/抓取限制**：
   - `https://docs.univer.ai/` 的首页基准指标由前端脚本动态计数，FetchURL 静态文本显示 `0s / 0 FPS / 0s / 0+`；因此本报告仅记录页面文本声明与指标标签，不把动态数字当作已核实实测数据。
   - `https://www.onlyoffice.com/blog/2025/06/how-to-use-ai-in-onlyoffice-spreadsheets` 抓取仅得到文章前半段步骤，后续内容未完整抓取；关键 AI 9.0 声明与安装步骤已引用。
   - 部分 ONLYOFFICE Help Center 页面内容较长，FetchURL 为“main text”提取，表格中的图片/图标及部分链接锚点不保留；本报告仅引用可读文本与 URL。
5. **官方文档版本/命名差异（仅记录，不裁决）**：
   - `Enabling AI in Docs`（cloud/configuration）称 AI Tools 已内置于编辑器、无需安装插件；`AI inline agent`、`Cleaning data with AI`、`Data analysis with AI`、`Trend prediction with AI`、`Configuring the AI plugin` 等页面仍以 "AI plugin" 描述安装/配置；`AI inline agent` 标注 beta。不同页面出现版本 9.0 / 10.0 与 AI plugin / AI Tools 两套称呼，需按具体版本核对。

---

## 11. 本次实际检索/抓取清单（摘要）

- WebSearch 查询覆盖：
  - `site:onlyoffice.com ONLYOFFICE Docs API Spreadsheet Editor official documentation`
  - `site:onlyoffice.com ONLYOFFICE plugin API Spreadsheet Editor methods data validation sheets`
  - `site:onlyoffice.com ONLYOFFICE AI plugin official documentation`
  - `site:api.onlyoffice.com plugin and macros Spreadsheet API data validation GetSheet AddSheet`
  - `site:api.onlyoffice.com docs-api config editor permissions edit comment review copy`
  - `site:helpcenter.onlyoffice.com spreadsheet editor collaboration co-editing track changes cross sheet formulas xlsx compatibility`
  - `site:docs.univer.ai data validation multiple sheets performance large data API`
  - `site:onlyoffice.com ONLYOFFICE Spreadsheet Editor ai plugin formula AI assistant official docs`
  - 以及围绕 `Automation API`、`Connector`、`Editor.RunMacro`、`callCommand`、`ExecuteMethod`、`GetSheets`、`ApiValidation`、`Permissions`、`supported formats`、`IMPORTRANGE`、`external links`、`Co-editing`、`AI in spreadsheet`、`Univer Sheets API`、`Univer data validation`、`Univer permission`、`Univer collaboration`、`Univer formula`、`Univer import/export`、`Univer license` 的定向检索。
- FetchURL 成功页面（标题见正文各节）：
  - ONLYOFFICE API：`basic-concepts`、`spreadsheet-api`（Office API）、`Api/Methods/GetSheet`、`GetSheets`、`AddSheet`、`ApiWorksheet/Methods/GetRange`、`ApiRange/Methods/SetValue`、`ApiWorksheet/Methods/Copy`、`ApiRange/Methods/GetValidation`、`ApiValidation`、`ApiValidation/Methods/Add`、`Modify`、`ApiWorksheet/Methods/GetValidation`（空）、`Permissions`、`Editor`、`Sharing`、`GetRestrictions`、`EditorRestrictions`、`Automation API`、`Connector class`、plugins `overview`、plugin `spreadsheet-api`、`how-to-call-commands`、`how-to-call-methods`、macros `overview`、`getting-started`、macro sample `sum-of-highlighted-cells`。
  - ONLYOFFICE Help Center：`supported-formats`、`data-validation`、`collaborative-editing`、`version-history`、`collaboration-tab`、`manage-sheets`、`IMPORTRANGE`、`insert-function`、`add-external-links`、`protect-workbook`、`about`、`ai-inline-agent`、`ai-cleaning-data`、`ai-data-analysis`、`ai-trend-prediction`、`configure-ai-plugin`、`configuration/cloud`（Enabling AI in Docs）。
  - ONLYOFFICE 产品/博客：`formulas-and-functions`、`how-to-use-ai-in-onlyoffice-spreadsheets`、`compare-editions`。
  - Univer：docs home、`guides/sheets`、`features/core`、`features/core/sheets-api`、`features/data-validation`、`features/core/permission`、`features/collaboration`、`features/import-export`、`features/core/formula`、`features/advanced-formula`、`features/outline`、`server/license`、`overview/examples/copilot`。
- 以上页面均通过 FetchURL 实际访问；引用的关键原文已在对应章节保留原语言。报告不包含项目方案或选型建议。
