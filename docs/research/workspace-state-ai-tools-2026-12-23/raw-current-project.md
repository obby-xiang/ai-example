# 当前项目 `get_workspace_state` 与前端状态同步链现状分析

- 分析日期：2026-12-23
- 分析者身份：agent-342；模型 DeepSeek/deepseek-flash
- 分析对象：`W = <WORKTREE>`
- 基线提交：`343834a6`（导入准备提交值原子持久化与恢复，闭合 PMD 集合空值门禁）
- 分析方式：只读源码与测试，未修改代码、未运行测试、未提交或推送
- 路径说明：除特别注明外，下文文件路径均相对 `W`

> 范围声明：本 worktree 基线 `343834a6` 中**尚不存在“Excel 四工具”实现，也不存在 `workbookId` / `workbooks` 字段或上送逻辑**。另一个并行 worktree `<PARALLEL-WORKTREE-ai-excel-four-tools>` 正在实现相关能力；主控项目在据此做适配决策时，必须结合该并行实现再次复核，不能把本文的“当前未实现”当作最终产品现状或最终接口结论。

---

## 一、`get_workspace_state` 后端实现、Schema 与返回事实

### 1. 工具定义与模型可见 Schema

- 文件：`backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java:321-338`
  - 工具名：`get_workspace_state`，常量定义在 `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java:36`。
  - 元数据：`@ToolScope("*")`、`@ToolRisk(ToolMeta.RiskLevel.READ)`、`@ToolCategory(ToolMeta.Category.R)`。
  - 结果转换：`resultConverter = PlainTextToolResultConverter.class`（纯文本，不是 JSON Schema 输出）。
  - 模型可见参数只有可选的 `Long taskId`；`ToolContext toolContext` 是注入参数，不是模型 Schema。
  - 参数说明（`AiTools.java:330`）明确：`taskId` 仅供没有宿主执行信封的直调使用；正常模型调用始终以宿主当前绑定的 `taskId/page` 为准；宿主信封存在时忽略模型传入的 `taskId`。
  - 工具描述（`AiTools.java:321-324`）明确声明：
    - 读取当前页面与宿主绑定任务的快照；
    - 用于核对任务类型、步骤、状态、最近一条作业、EXPORT 文件数量与编码、选择是否初始化及已保存配置项；
    - 无作业或无文件会明确返回；
    - 选择初始化为空与未初始化分别返回；
    - 未打开任务时不查询任务、作业或文件；
    - 结果不含 `storagePath`、全部历史作业、文件内容或页面实时未提交选择。
- 工具族总体约束：`ToolRegistry` 在启动时校验 `AiToolNames.ALL` 与实际已注册 `@Tool` 回调集合一致（`AiToolNames.java:76-84`），增删工具必须同步工具名总表。

### 2. 输入解析与 envelope 口径

- `AiTools.java:329-337`
  - 从 `ToolContext` 使用 `ToolExecutionEnvelope.fromToolContext(...)` 读取执行信封。
  - 信封存在：`taskId` 取 `envelope.context().get("taskId")`（经 `JsonValues.longValueExact`）；`page` 取 `envelope.context().get("page")`（仅接受 String）。
  - 信封不存在：`currentTaskId` 才取工具参数 `taskId`，`page` 为 `null`。
  - `getWorkspaceState(Long taskId)`（`:340-342`）与 `workspaceState(Long taskId)`（`:344-346`）是直调入口；后者固定以 `"tasks"` 页面调用。

### 3. 实际读取路径与输出文本

- `AiTools.java:348-363` `workspaceState(Long taskId, String page)`：
  1. 首行固定输出：`页面：<ContextBuilder.pageLabel(page)>`。
  2. `taskId == null`：立即返回“当前未打开任何任务；本结果不含任务、作业或文件信息。”，**不访问 `TaskService` / `JobService`**（`backend/src/test/java/com/example/configmgr/ai/tools/AiToolsWorkspaceFactsTest.java:46-53` 用 `verifyNoInteractions` 锁定）。
  3. 有 `taskId`：调用 `taskService.findById(taskId)`，输出：
     - `任务 #<id>: <title>`
     - `类型: <type>，步骤: <currentStep>，状态: <status>`
  4. 之后依次追加最近作业、导出文件、选择状态。

- 最近作业：`AiTools.java:365-375` `appendLatestJob`
  - 调用 `jobService.findByTaskId(taskId)`；
  - 列表为空输出“最近作业: 无作业”；
  - 否则取列表第一条 `jobs.getFirst()`（不在该方法内另行排序）；
  - 输出 `作业 #id [jobType] 状态:<status> 进度:<progress>/<total> 错误:<errorCount>`；
  - 不返回全部历史作业、不返回错误明细或文件清单（与工具描述一致；测试 `AiToolsWorkspaceFactsTest.java:55-73` 断言只显示 latest、不显示 older）。

- 导出文件：`AiTools.java:377-395` `appendExportFiles`
  - 调用 `taskService.getFiles(taskId)`；
  - 只保留 `fileType == "EXPORT"` 且 `defCode` 非 blank 的记录；
  - 为空输出“导出文件: 无导出文件”；
  - 非空输出总数与前 `WORKSPACE_FILES_MAX_CODES = 50` 个 `defCode`（`AiTools.java:257-260`）；
  - 超出 50 个追加“，… 等 N 个”；
  - 不输出 `storagePath`（`AiToolsWorkspaceFactsTest.java:55-73` 断言不含 `storage`/`secret-storage`；`:87-97` 断言 60 个时显示“等 10 个”）。

- 选择状态：`AiTools.java:397-408` `appendSelection`
  - `initialized = TaskSlotResolver.hasPersistedSelection(task)`；
  - `savedCodes = TaskSlotResolver.savedDefCodes(task)`；
  - 输出 `已初始化选择: true/false`；
  - `savedCodes` 非空：输出 `已保存配置项: <逐项 join ", ">`；
  - `savedCodes` 为空且 `initialized == true`：输出 `已保存配置项: （空，已明确清空）`；
  - `savedCodes` 为空且 `initialized == false`：输出 `已保存配置项: （未初始化）`。
  - 三分支语义由 `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsWorkspaceStateSelectionTest.java:31-86` 逐项锁定。
  - `TaskSlotResolver.hasPersistedSelection` / `savedDefCodes` 定义见 `backend/src/main/java/com/example/configmgr/ai/slot/TaskSlotResolver.java:164-209`：
    - 已持久化选择 = `settingsJson.selectionInitialized == true` **或**任务 `items` 中存在非空 `defCode`；
    - `savedDefCodes` 读取任务 `items` 的 `defCode` 列表。

### 4. 该工具没有读取什么（关键事实）

- **不调用前端 `workspace.snapshot()`**；实现中不存在任何对浏览器 store 或 HTTP 前端查询的调用。
- **不读取前端 `extra` 中的页面事实**，例如 `selectedDefs`、`selectionSynced`、`recentActions`、`dataVersion`、`contractVersion`、`uiRegionCount`。
- 页面行只来自工具执行信封中的 `context.page`（冻结的 run 上下文副本），不是实时路由；任务字段则按 `taskId` 从数据库新鲜读取。
- **不返回任何 workbook 数据**；源码中没有 workbook 读取路径。
- 前端 `workspace.ts` 顶部注释称 `snapshot()` 用于“`get_workspace_state` 类工具”（`frontend/src/stores/workspace.ts:1-7,418-431`），但后端工具并未接入该 snapshot；`snapshot()` 实际由若干前端工具和 DOM 工具使用（见第三节）。

---

## 二、前端 `workspace.ts` 状态与上送事实

### 1. `buildContext()` 上送内容

- `frontend/src/stores/workspace.ts:392-415`
  - 顶层六个键与后端 `AiChatRequest.Context` 对齐（后端 record 定义：`backend/src/main/java/com/example/configmgr/ai/web/AiChatRequest.java:58-74`；前端类型定义：`frontend/src/types/ai.ts:50-75`）：
    - `page`
    - `taskType`
    - `step`
    - `taskId`
    - `taskStatus`
    - `extra`
  - `extra` 实际内容：
    - `pageId`
    - `selectedDefs`（数组复制）
    - `selectionSynced = isTaskDetailApplied(this.pageId, this.taskId)`
    - `importMode`
    - `dataVersion`
    - `contractVersion`
    - `uiRegionCount = listAiRegions().length`
    - `recentActions`：映射为字符串数组 `` `${record.summary}（来源：${record.source}）` ``
  - `selectionInitialized` **不在** `buildContext()` 上送；它只存在于本地 `snapshot()`。
  - 当前没有 `workbookId`、`workbooks` 或其他 workbook 字段上送。

### 2. `enterPage()` 的页面复位和动作语义

- `workspace.ts:93-101` `resetWorkspacePage`：
  - 带页面身份进入时，将 `taskType / step / taskId / taskStatus / selectedDefs / selectionInitialized / importMode` 整体按“声明即全集”重置；
  - 未声明的字段回中性值（`null`、`[]`、`false`）。
- `workspace.ts:103-125` `patchWorkspacePage`：
  - 不带页面身份时只增量写入显式给出的字段。
- `workspace.ts:211-230` `enterPage`：
  - 带 `pageId` 或 `page`：整体复位；仅带页面身份时才更新 `pageId/page`；
  - 不带页面身份：增量更新；
  - `previousTaskId !== this.taskId` 时清空 `recentActions`；
  - 每次调用都执行 `touch("进入…", "UI")`，因此会增加 `dataVersion` 并写入一条 `recentActions`（初始进入页面也会记录）；
  - `dataVersion`、`contractVersion` 不因进页复位。
- 页面调用点示例：
  - 导出向导恢复任务：`frontend/src/views/ExportWizardView.vue:1038-1059`，`enterPage` 写入 `taskType/step/taskId/taskStatus/selectedDefs/selectionInitialized`；
  - 导入向导：`frontend/src/views/ImportWizardView.vue:1203-1221`，写入 `selectedDefs/importMode` 等；
  - 数据浏览页：`frontend/src/views/DataBrowserView.vue:271-283`，显式把任务字段置空，`selectedDefs` 仅表示正在浏览的定义；
  - AI 设置页也有页面复位调用：`frontend/src/views/AiSettingsView.vue:393-404`（边界：只复位页面级事实）。

### 3. `selectedDefs`、`selectionSynced` 与页面实时选择

- 写入口：`workspace.ts:315-323` `setSelectedDefs(codes, mode, source)`；
  - 支持 `REPLACE` / `ADD`；
  - 更新后记 `touch`（带来源），进入 `recentActions`。
- 页面到 workspace 的收敛：
  - 导出页：`ExportWizardView.vue:434-459`，手动勾选/页面 handler 改变本页 `selectedDefs` ref 后，比较集合差异再写入 workspace；不直接调用 `tasksApi.selectDefs`，落库由防抖保存/步骤持久化负责；
  - 导入页：`ImportWizardView.vue:1150-1167`，同理；
  - 页面恢复时从任务条目设置页面 `selectedDefs`（如 `ExportWizardView.vue:1038-1059`；`ImportWizardView.vue:1203-1221`）。
- `selectionSynced` 计算：`workspace.ts:440-474`
  - `TASK_DETAIL_PROBES` 当前只有导出探针：
    ```ts
    const TASK_DETAIL_PROBES = { export: 'export.taskDetailReady' }
    ```
    （`workspace.ts:446-448`）
  - `isTaskDetailApplied(pageId, taskId)` 需同时满足：
    - `taskId != null`；
    - 该 `pageId` 在 `TASK_DETAIL_PROBES` 中存在；
    - 对应页面 handler 已注册；
    - handler 返回 `true`。
  - 探针注册：`frontend/src/views/ExportWizardView.vue:2720`（`registerPageHandler('export.taskDetailReady', () => taskDetailReady.value)`）。
  - **现状不对称**：导入页未注册 `import.taskDetailReady`，因此导入页的 `selectionSynced` 恒为 `false`（只要 `taskId` 非空且 `pageId='import'`，探针不存在即 false）。

- 后端消费 `selectionSynced`：
  - `backend/src/main/java/com/example/configmgr/ai/tool/ContextBuilder.java:68-114`
    - `SELECTION_SYNCED_KEY = "selectionSynced"`；
    - `JUDGE_ONLY_EXTRA_KEYS = List.of(SELECTION_SYNCED_KEY)`（只进判定，永不进模型提示词）；
    - `ALLOWED_EXTRA_KEYS = ["pageId", "selectedDefs", "importMode", "dataVersion", "contractVersion", "recentActions"]`；
    - `TAG_ONLY_EXTRA_KEYS = ["uiRegionCount"]`（只进披露标签，不进提示词）；
    - `SELECTION_PAGE_IDS = List.of("export", "import")`。
  - `ContextBuilder.java:371-404` `pageSelectedDefs`：
    - 只有 `extra.pageId` 属于 `SELECTION_PAGE_IDS` 且 `extra.selectedDefs` 是 List 时才读取页面选择；
    - 返回三态：
      1. 非空列表：页面实时勾选；
      2. 空列表且 `selectionSynced == true`：用户明确清空的权威空集；
      3. 不在拥有选择集的页面、未带选择键、空列表且未同步：返回私有哨兵，回退任务条目。
  - 提示词作用：
    - `ContextBuilder.java:211-255` `buildContextMessage`
      - 任务标题/状态通过 `taskService.findById(ctx.getTaskId())` 每轮读取数据库；
      - 当前步骤优先使用 `ctx.getStep()`，为空才回退任务 `currentStep`；
      - 已选配置项：页面选择为权威值时注明“来源：页面实时勾选；若为空则为已同步的显式空集”；否则若任务条目非空注明“来源：任务条目”。
    - `ContextBuilder.java:412-445` `renderExtra`
      - 只渲染 `ALLOWED_EXTRA_KEYS`；
      - 每个值先经 `safeDelimitedField` 序列化并截断到 `EXTRA_VALUE_MAX_CHARS = 300`；
      - 整段 extra 预算为 `EXTRA_TOTAL_MAX_CHARS = 800`，超出保留项的按顺序截停并注明“另有 N 项因超出上下文预算被省略”。

- 任务槽位的权威与页面展示分离：
  - `TaskSlotResolver.java:78-101` `resolve(AiContext)`：
    - 任务类型取 `ctx.taskType`；
    - 任务对象由 `taskService.findById(ctx.taskId)` 读取；
    - 已持久化选择 = `hasPersistedSelection(task)`；
    - 除显式 `createTaskSelectionUpdate`（绑定当前任务）外，权威 `defCodes` 一律取任务已保存条目/创建候选，**不以页面 `selectedDefs` 覆盖已保存草稿**；
    - 代码注释明确“页面选择只承载编辑与展示，不得覆盖已保存草稿”。
  - 因此：页面 `selectedDefs` 是浏览器瞬时/编辑事实，供提示词和 `get_workspace_state` 之外的展示；任务已保存条目是后端表单/槽位权威。

### 4. `recentActions`、`dataVersion`、`contractVersion` 与上送时机

- `frontend/src/types/tools.ts:190-201`
  - `WorkspaceActionRecord` 含 `version/summary/at/source`；
  - `WORKSPACE_ACTION_LIMIT = 5`，只保留最近 5 条。
- `workspace.ts:345-383`
  - `touch(summary, source)` 与 `recordAction` 都递增 `dataVersion`，并截取最近 5 条写入 `recentActions`；
  - `clearRecentActions()` 清空。
- `/chat` 发送路径：
  - `frontend/src/stores/ai.ts:9211-9215`：`const context = workspace.buildContext(); workspace.clearRecentActions()`；构造请求上下文后立即清空，因此默认只注入下一轮 chat。
- `/confirm` 和 `/frontend-tool-result` 路径：
  - `frontend/src/api/ai.ts:63-105`
    - `confirm(request, config)` 与 `frontendToolResult(request, config)` 经过 `withWorkspaceContext(request, evidence, config)`；
    - 仅当 `evidence.known === true` 且（`taskId === null` 或 `evidence.taskId === context.taskId`）时，附加 `currentWorkspaceContext()`（内部调用 `workspace.buildContext()`）；
    - 否则不附带 `context`。
  - `WorkspaceOwnerEvidence` 生成：`frontend/src/utils/workspace-owner.ts:40-57`
    - 优先取运行快照的 `taskId`；
    - 否则从待决条目 preflight/target/arguments 的 `taskId`/`draftTaskId` 推断；
    - `create_task` 视为 `{known:true, taskId:null}`；
    - 都拿不到则为 `{known:false, taskId:null}`。
  - 注意：该路径调用 `buildContext()` 但不调用 `clearRecentActions()`，因此 `recentActions` 在 `/confirm` 或 `/frontend-tool-result` 上可能再次上送，直至某次 `/chat` 后清空。

### 5. `workspace.snapshot()` 本地用途与字典缺口

- `workspace.ts:418-431` `snapshot()` 返回：
  - `page/pageId/taskType/step/taskId/taskStatus/selectedDefs/selectionInitialized/importMode/dataVersion`；
  - 不含 `recentActions`；
  - 不含任何 workbook 字段。
- `snapshot()` 的前端消费点：
  - `frontend/src/utils/frontend-tools.ts:1052`（`runRestoreTask`）；
  - `frontend/src/utils/frontend-tools.ts:1128`（`runNavigateTo`）；
  - `frontend/src/utils/frontend-tools.ts:1250`；
  - `frontend/src/utils/ai-dom-tools.ts:166`（`currentUiContext`）。
- 与 `buildContext()` 的字段差异：
  - `buildContext()` 含 `extra` 但顶层没有 `selectionInitialized`、没有 `recentActions` 对象列表（转为字符串数组）；
  - `snapshot()` 含 `selectionInitialized` 但不含 `recentActions`。
- `workspace.ts` 头注释所说“snapshot()（get_workspace_state 类工具的完整快照）”与后端 `get_workspace_state` 实际实现并不连通，属于现有注释与实现的口径差异。

### 6. `workbookId` / `workbooks` 与当前表格能力

- 本 worktree 基线 `343834a6` 的 `frontend/src` 与 `backend/src/main/java` 中没有 `workbookId` / `workbooks` 字段、上送或查询实现；仅研究文档出现该概念：
  - `docs/research/ai-excel-interaction-2026-12-22/spec-k31.md:107-127,627` 等。
- 当前表格运行时是浏览器本地 SpreadJS：
  - `frontend/src/components/SpreadGrid.vue:102-107` 持有本地 `GC.Spread.Sheets.Workbook`，实现本地选区/内容版本/数据变更；
  - `frontend/src/views/ExcelEditorView.vue:116-126,157-166` 使用独立 Excel 编辑页与 `SpreadGrid`，保存由本地上传链路完成；
  - `frontend/src/utils/sheet-tools.ts:1-8` 明确说明 AI 表格工具（读摘要/聚合/诊断/校验/检索/归一化/替换/更新行/撤销）已整体退场，目前只保留适配器类型；
  - `frontend/src/types/tools.ts:22-26,70-94`：在线导出文件编辑器、AI 表格工具、导入启动工具均已退出 AI 注册与披露；`FRONTEND_TOOLS` 当前只含 `download_export_files`；
  - `frontend/package.json:18-20` 包含 `@grapecity/spread-sheets`、`@grapecity/spread-sheets-resources-zh`、`@grapecity/spread-excelio` 17.1.5。
- 并行 worktree `<PARALLEL-WORKTREE-ai-excel-four-tools>` 正在实现“Excel 四工具”；本文不对其具体实现作预设。主控项目应把该并行 worktree 的实现、Schema 与边界纳入最终复核。

---

## 三、后端 `ContextBuilder` / `ContextFieldGate` / `AiController` / `RunContextRefresher` 的合并与清理

### 1. `/chat` 路径（无 `PAGE_FACT` 合并）

- 入口：`backend/src/main/java/com/example/configmgr/ai/web/AiController.java:342` `chat`。
- 请求上下文消毒：`AiController.java:472-480` `effectiveChatRequest`
  - `ContextFieldGate.sanitize(request.context())`；
  - 降级原因计数通过 `securityEvents.contextDowngraded(...)` 记录。
- 传给服务：`ResilientChatService.chat` → `prepareFirstTurn`（`backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java:528-565`）。
  - `prepareFirstTurnMemory` 中 `toContext(request.context())`（`ResilientChatService.java:543`, `449` 附近定义为 `:6449-6454`）直接按请求字段构造 `AiContext`；
  - 随后 `taskSlotResolver.enrich(context)`（`:562-564`）只补任务槽位 `extra[taskSlots]`，不替换页面/步骤/任务状态等顶层字段。
- 初始快照写入：`backend/src/main/java/com/example/configmgr/ai/run/RunStore.java:1447-1505`
  - `createWithReasoningEffort` 创建快照；
  - `newInitialSnapshot` 在 `:1496` 写入 `snapshot.setContext(CorrectionPrefixes.withoutRunInternalState(context).toMap())`。
- 请求边界工具披露：
  - `ResilientChatService.java:528-539` 中 `toolRegistry.forContext(memory.context())`；
  - `ToolRegistry.java:305-321` 按上下文返回披露回调；
  - `ToolRegistry.java:410-427` 从 `page/taskType/step/uiRegionCount` 生成 tags；
  - `ToolRegistry.java:358-375` 执行前复查 `isContextMatched` 使用同一标签判据。
- 结论：`/chat` 的页面/步骤/任务绑定来自客户端请求（经闸门消毒），服务端只补任务槽位；不存在 `PAGE_FACT` 覆盖或清理流程。

### 2. `ContextFieldGate` 白名单与降级规则

- `backend/src/main/java/com/example/configmgr/ai/gate/ContextFieldGate.java:72-91` 总入口：
  - `raw == null` 原样返回 null；
  - 对 `page/taskType/step/taskId/taskStatus/extra` 逐字段消毒。
- 具体规则：
  - `page`（`:94-104`）：空/blank 保持空；已知 `ContextBuilder.PAGE_LABELS`（tasks/export/import/definitions/data/settings_ai）才保留；未知归一为 `unknown`（不回显原值），记降级原因。
  - `taskType`（`:106-116`）：只认 `EXPORT` / `IMPORT`（大小写归一后比对），其它置 null 并记降级。
  - `taskStatus`（`:118-128`）：只认 `ACTIVE/COMPLETED/CANCELLED/FAILED`，其它置 null 并记降级。
  - `step`（`:130-151`）：过滤不可见控制字符，只保留字母/数字/`_`/`-`/`.`/`/`/空格，最长 64 字符。
  - `taskId`（`:80-84`）：`<= 0` 视为未提供。
  - `extra`（`:153-189`）：
    - `ContextBuilder.ALLOWED_EXTRA_KEYS` 全部按键保留；
    - `JUDGE_ONLY_EXTRA_KEYS`（`selectionSynced`）：仅接受 `Boolean`，其它形态丢弃；
    - `TAG_ONLY_EXTRA_KEYS`（`uiRegionCount`）：仅接受有限数值（Number 或可解析为有限 double 的数字字符串），其它形态丢弃；
    - 其它键一律丢弃并累加 `extra:N`。
  - 任一路径产生降级时输出 WARN（只记字段名/计数，不含原值）。
- 关键适配事实：**当前 `ContextFieldGate` 不认 `workbookId/workbooks`；如果主控项目或并行 worktree 通过 `buildContext().extra` 上送这些键，而闸门未同步登记，它们会被丢弃且不进入快照/提示词。**

### 3. `/confirm` 与 `/frontend-tool-result` 的上下文回写与 PAGE_FACT 合并

- 统一入口：`AiController.java:886-968` `applyWorkspaceContext`
  - 调用点：
    - `/confirm`：`AiController.java:1140-1144`；
    - `/frontend-tool-result`：`AiController.java:1248-1252`。
  - 前置条件：
    - `raw != null`，`entry != null`，`expectedKind != null`；
    - 条目 kind 匹配（缺失按不匹配处理）；
    - 条目 `status == PENDING`；
    - 请求上下文经 `sanitizedWorkspaceContext` 后 page 非空；
    - `runStore.get(runId)` 快照存在且 `status == SUSPENDED`。
  - 任务一致性校验：`workspaceTaskRejection` `AiController.java:974-990`
    - 默认要求快照任务、entry 证据、请求任务一致，否则 409 `TASK_CONTEXT_MISMATCH`；
    - 唯一例外：前端通道 `navigate_to` 且 entry 目标等于请求上下文目标任务，允许旧快照 A 导航到 B；
    - `create_task` 可在两者均空时作为创建前处理；其它无证据场景失败关闭。
  - 合并：`mergeWorkspaceFacts`（`:950` 调用，定义 `:1075-1101`）。
  - 条件写回：仅当合并后的 `mergedContext` 与 `snapshot.getContext()` 不同，才调用 `runStore.isContextUpdatedIfSuspended(snapshot, mergedContext)`（`:952-960`）；
  - 合并/写回异常只 WARN 并忽略（`:962-966`），不阻断用户确认/结果提交。

- `mergeWorkspaceFacts` 具体口径：`AiController.java:1060-1101`
  - `PAGE_FACT_EXTRA_KEYS` 定义（`:1063-1064`）：
    - `pageId`
    - `selectedDefs`
    - `selectionSynced`
    - `recentActions`
    - `dataVersion`
    - `contractVersion`
  - `taskChanged = !Objects.equals(server.getTaskId(), client.taskId())`（`:1077`）。
  - 新 `AiContext` 的顶层字段（`:1078-1080`）：
    - `page`：客户端值；
    - `step`：客户端值；
    - `taskId`：客户端值；
    - `taskType`：同任务保留服务端值；换任务取客户端值；
    - `taskStatus`：同任务保留服务端值；换任务取客户端值；
    - `extra`：以服务端 `extra` 的副本为底。
  - 换任务时（`:1081-1088`）：
    - 清任务作用域状态：若 `runContextRefresher == null` 调静态 `RunContextRefresher.clearTaskScopedExtra(merged)`，否则调 `runContextRefresher.clearTaskScopedState(runId, merged)`；
    - 额外删除 `importMode`。
  - 覆盖客户端页面事实（`:1089-1094`）：
    - 对 `PAGE_FACT_EXTRA_KEYS` 中每个键，只要 `clientExtra.containsKey(key)` 就 `extra.put(key, clientExtra.get(key))`。
  - `importMode` 特殊规则（`:1095-1099`）：
    - 只有服务端 `importMode` 为空/blank 且客户端 `importMode != null` 时才写入客户端值；
    - 同任务中服务端已有值则保留，防止无意翻转预检输入。

- `RunStore.isContextUpdatedIfSuspended`：`RunStore.java:1688-1726`
  - 读取当前快照 raw；
  - 校验快照存在、是 JSON object、`status == SUSPENDED`、`runEpoch` 与 `updatedAtMs` 均等于调用方读取时的期望值（`:1736-1751`）；
  - 只替换 context 字段（`contextUpdatedJson` / `isContextCasWritten`），以原始 JSON 版本做条件写；
  - 成功后刷新 TTL 并执行写后索引联动；失败返回 false。
  - 设计意义：挂起期间 `/confirm`、`/frontend-tool-result` 写入的是“决策/回执提交前的最新页面上下文”，但并发写入不能覆盖别人已推进的快照。

### 4. `RunContextRefresher` 的批间刷新与清理

- 类说明：`backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java:38-66`
  - 解决“请求边界按当时上下文算披露面，而同一轮工具批内 scope 复查使用本轮冻结快照”导致的跨步骤工具不可见问题；
  - 只把已结算且成功的页面动作翻译成新 `AiContext`。

- 支持的工具：`RunContextRefresher.java:153-155`
  - 仅 `navigate_to` 和 `create_task`。

- `next(runId, current, settled)`：`:173-189`
  - 仅当 `settled.isResolved()` 且 `effectiveOutcome() == ToolOutcome.OK` 才处理；
  - 不支持的或未成功的不改变上下文。

- `navigate_to`：`:216-236`
  - 从结构化参数读取 `page` 与 `taskId`；
  - 无 `taskId`：清 `taskId/taskType/step/taskStatus`，调用 `clearTaskScopedState`；
  - 有 `taskId`：`requireTask` 通过 `TaskService.findByIdRaw` 读取权威 `type/currentStep/status`，`applyTask` 写入并检测任务号变化；
  - `page` 为空时按任务类型推导（EXPORT→export，IMPORT→import）；
  - `applyPage` 仅在 page 真的变化时更新，并删除旧页 `extra.uiRegionCount`（`:608-617`），不写 0，避免伪造“本页确定无 UI”。

- `create_task`：`:242-269`
  - 仅从回执结构化字段 `createdTaskId` 取任务号；取不到不编造、不改上下文；
  - 读取任务权威值；
  - 写创建候选、条件下发/持久化导出筛选草案、会话级草稿等；
  - 任务变化时清任务作用域 extra；同一任务幂等重放保留已有事实。

- `syncTask(current)`：`:204-211`
  - 仅用于续跑交棒前：按当前 `taskId` 读任务权威 `type/step/status` 覆盖上下文；
  - 不改页面与 extra；
  - 无 taskId 或值无变化返回 empty。

- 任务权威写入：`:545-554` `applyTask`
  - `taskId/taskType/step/taskStatus` 从任务实体读取；
  - 任务号变化时调用 `clearTaskScopedState`；
  - 读取入口 `requireTask` 使用 `findByIdRaw`，避免只读披露字段时水合任务全部条目；读不到或异常抛 `IllegalStateException`，由调用方保留旧上下文并 WARN（刷新不是授权面）。

- 清理范围：`:556-599`
  - `clearTaskScopedState(runId, base)`：
    - 若 `runId` 非空，要求 `runStore`/`exportFilterDraftStore` 可用，解出快照归属 session 后删除当前 session/run 的导出筛选草案；
    - 再调用 `clearTaskScopedExtra(base)`。
  - `clearTaskScopedExtra(base)` 清理：
    - `TaskSlots.EXTRA_KEY`（任务槽位）
    - `createTaskDefCodes`
    - `createTaskTaskId`
    - `createTaskRunId`
    - `createTaskConditions`
    - `createTaskSelectionUpdate`
    - `exportFilterDraftWriteFailed`
    - `selectedDefs`
    - `selectionSynced`（统一用 `ContextBuilder.SELECTION_SYNCED_KEY`）
  - 目的：换任务/新建任务后旧任务槽位、创建候选和旧任务页面勾选事实不得污染新任务；新任务由 `TaskSlotResolver` 按目标任务重算。

### 5. `ResumeService` 的上下文恢复与交棒

- 恢复历史：`backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java:1749-1760`
  - `AiContext.fromMap(state.snapshot.getContext())`；
  - 恢复的 `context` 同时作为 `state.nextHopContext` 的初始值。
- 批后刷新与交棒：
  - `completeToolRebuild`：`ResumeService.java:1878-1898`
    - `refreshRunContextAfterBatch(...)`
    - `syncAuthorityForHandoff(...)`
    - `rewriteAuthoritativeSystem(...)`
    - 将新上下文写入快照并置 RUNNING，经写门保存。
  - `rebuildWithoutTools`：`:1906-1922`
    - 直接 `syncAuthorityForHandoff`，重写 system 动态段，保存。
  - `refreshRunContextAfterBatch`：`:2396-2433`
    - 对已结算且 `RunContextRefresher.isSupported` 的条目逐个调用 `refresher.next`；
    - 单条异常只 WARN，保留旧上下文继续折下一条；
    - 有变化才 `persistRefreshedContext`。
  - `persistRefreshedContext`：`:2358-2394`
    - 写回 `snapshot.setContext(current.toMap())` 并 `store.save`；
    - 重新 `store.get` 读回快照，以读回真值为准；任一步失败回滚内存到 before 并 WARN，避免未经核实的上下文扩大披露面。
  - `syncAuthorityForHandoff`：`:2447-2464`
    - `syncTaskBeforeHandoff` 调 `contextRefresher.syncTask(context)` 同步任务权威 `type/step/status`；
    - `recomputeSlotsBeforeHandoff` 调 `taskSlotResolver.enrich(context)` 重算任务槽位；
    - 失败只 WARN，保留旧值，不阻断续跑。

### 6. 任务/页面权威数据源与多实例/Redis 恢复

- 任务事实权威：
  - 任务实体/条目/文件：`TaskService`（`TaskSlotResolver.java:211-216`、`ContextBuilder.java:220-241`、`AiTools.java:355-408`、`RunContextRefresher.java:625-636`）。
  - 作业事实：`JobService`（`AiTools.java:365-375`）。
  - 已保存选择与初始化标记：任务 `items` 与 `settingsJson`，由 `TaskSlotResolver` 读取。
  - 服务端上下文中的 `taskType/taskStatus` 在 `/confirm`、`/frontend-tool-result` 同任务回写时保留服务端值；`RunContextRefresher` 在 navigate/create_task 或交棒前按任务数据库刷新。
- 页面事实权威：
  - 浏览器路由/store 是页面身份和实时页面的源头；服务端只有请求/回写/刷新器写入 run 快照的副本。
  - 页面切换不通过工具时没有主动通知；下一次 `/chat`、`/confirm`、`/frontend-tool-result` 才带入，或在 `navigate_to`/`create_task` 结算后由刷新器更新。
- Redis 运行态与恢复键：`RunStore.java:73-159`
  - run 级键全部带 `{<tenantId>:<userId>:run:<runId>}` hash tag（`:81-85`）；
  - `ai:run:<runId>` STRING JSON：`RunSnapshot`，包含完整请求历史、挂起工具、状态、**上下文**（`:88-89`）；
  - `ai:runstate:<runId>`：轻量状态键（`:90-95`）；
  - `ai:recovery:due` ZSET：全局恢复候选（`:96-101,167-171`）；
  - `ai:pending:` / `ai:claim:` / `ai:req:` / `ai:decided:` / `ai:lease:run:` / `ai:fence:run:` / `ai:xevents:` / `ai:beat:` / `ai:activity:` / `ai:seq:` / `ai:session:current:` 等；
  - 键构造唯一入口：`RunStore.runScopedKey` / `runKey`（`:1225-1245`）。
- 快照与上下文写入：
  - 初始快照 `RunStore.java:1447-1505`（`:1496` 写入 context）；
  - `save` `RunStore.java:1567-1569`；
  - 挂起期条件上下文写 `RunStore.java:1688-1726`；
  - 快照读取/序列化带身份范围（见 `RunStore.java:3160-3193` 等）。
- 恢复发现与续跑：
  - `ResumeService.listRunsForRecovery` 有界读取到期候选，默认页 64（`ResumeService.java:551-577`）；
  - `loadResume` 读取 `store.get(runId)` 快照（`:1448-1453`）；
  - 续跑前 acquire/fence/verify 租约与写权限检查（`:1293-1445,1735-1747,2740-2754` 等相关方法）；
  - 恢复历史用快照 context（`:1749-1760`）；
  - 交棒前同步任务权威值并重算槽位（`:1878-1922,2436-2464`）。
- 结论：任务/作业/文件/已保存选择由数据库权威；运行态、挂起、上下文副本、租约/fence 在 Redis，支持任意实例恢复；浏览器页面信息只有被请求/回写/刷新器写入后才是快照的一部分，且可能滞后于用户当前界面。

---

## 四、后端权威事实与浏览器瞬时事实清单

| 事实 | 当前权威来源 | 服务器表示 | 读取/同步路径 | 性质 |
|---|---|---|---|---|
| 任务 ID、标题、类型、状态 | 数据库 `TaskService` | 请求 context / run 快照中有副本 | `get_workspace_state` 直接读 DB；`ContextBuilder` 每轮读 DB；`RunContextRefresher` 按 DB 刷新 | 后端权威 |
| 任务当前步骤 | 数据库任务 `currentStep` | 快照 context `step` 副本 | `ContextBuilder` 优先用 context.step，否则任务 currentStep；`RunContextRefresher.syncTask` 在交棒前刷新 | 后端权威（但页面可改，需刷新） |
| 已保存配置项集合 | 任务 `items[].defCode` | 快照 `taskSlots`/`selectedDefs` 副本 | `get_workspace_state` 读任务；`TaskSlotResolver.resolve` 读任务/创建候选 | 后端权威 |
| 选择是否初始化 / 明确清空 | 任务 `settingsJson.selectionInitialized` + 非空 items | `initialized`/槽位副本 | `TaskSlotResolver.hasPersistedSelection`；`get_workspace_state` 三分支输出 | 后端权威 |
| 最近作业、导出文件清单/编码 | `JobService` / `TaskService.getFiles` | 不常驻快照业务字段 | `get_workspace_state` 实时读 | 后端权威 |
| 当前页面/路由、页面步骤 UI | 浏览器路由与 `workspace` store | 请求 context、快照 context 副本 | `/chat`、`/confirm`、`/frontend-tool-result`、刷新器 | 浏览器瞬时 |
| 页面实时未提交 `selectedDefs` | 页面 `selectedDefs` ref / workspace store | `/chat` 等请求的 `extra.selectedDefs` | `buildContext`；`ContextBuilder.pageSelectedDefs`；不进入 `get_workspace_state` | 浏览器瞬时（编辑事实） |
| `selectionSynced` | 页面任务详情探针 | 请求 `extra`，`JUDGE_ONLY` | 前端 `isTaskDetailApplied`；后端 `pageSelectedDefs` 判空集合法性 | 浏览器瞬时/判定标记 |
| `selectionInitialized` | 页面本地/任务恢复结果 | 仅本地 `snapshot()`，不进入 `buildContext()` | 页面 UI 初始化与提示；权威初始化在任务数据库 | 浏览器本地派生 + 后端权威并存 |
| `recentActions` | 浏览器 store，最多 5 条 | 请求 `extra.recentActions` 字符串数组 | `touch`/`recordAction` 记录；`/chat` 构造后清空；`/confirm`、`/frontend-tool-result` 可能再次附带 | 浏览器瞬时 |
| `dataVersion` / `contractVersion` | 浏览器 store | 请求 `extra` 副本 | 每次 touch/recordAction 自增 dataVersion；contractVersion 常量 | 浏览器瞬时/版本号 |
| `uiRegionCount` | 浏览器 DOM AI 区域注册 | 请求 `extra`，`TAG_ONLY` | 只参与 `ToolRegistry` 的 `ui:on` 披露标签，不进提示词 | 浏览器瞬时/披露标签 |
| `importMode` | 页面 UI/任务设置 | 请求 extra 与快照副本 | 挂起回写仅服务端为空时采纳客户端；`ContextBuilder` 白名单可渲染 | 页面事实 + 服务端保留保护 |
| Workbook 内容/sheet/选区/loadGeneration/contentVersion/本地恢复点 | 浏览器 SpreadJS 实例（当前基线尚无 AI workbook 状态模型） | 当前无 | 当前仅本地 `SpreadGrid` / `ExcelEditorView` | 浏览器本地事实；并行 worktree 正在实现相关工具 |
| 运行状态、挂起待决、租约、fence、决策 guard、事件日志 | Redis `RunStore` + 租约设施 | 服务端权威 | `RunStore`、`ResumeService`、`ConfirmGate` 等 | 后端权威 |

---

## 五、为什么当前需要同步

1. **披露面在请求边界按上下文计算**
   - `/chat` 进入时 `ToolRegistry.forContext(context)` 依据 `page/taskType/step/uiRegionCount` 生成 `page:*`、`task:*`、`ui:on` 标签（`ResilientChatService.java:528-539`；`ToolRegistry.java:305-321,410-450`）。
   - 前端不上报当前页面/类型/步骤，模型会看到错误工具集合；执行前 `isContextMatched` 也用同一判据（`ToolRegistry.java:358-375`）。

2. **页面实时选择与已保存选择必须区分**
   - 前端不发送当前 `selectedDefs`，模型只能看到任务上次保存的条目，用户刚勾选/取消却未保存时会被模型误答。
   - `selectionSynced` 用来避免“任务详情未水合的空 `[]`”被当成明确清空；只有详情已应用或非空页面列表才作为页面真值（`ContextBuilder.java:68-78,371-404`）。
   - 同时 `TaskSlotResolver` 不允许页面选择覆盖已保存草稿，避免编辑中状态改变实际任务配置（`TaskSlotResolver.java:91-100`）。

3. **用户手动动作不在工具调用历史中**
   - `recentActions` 记录手动勾选、切步骤、导航、导入模式变化等动作（`workspace.ts:353-378`），下一轮 chat 注入模型；否则模型无法知道“用户刚刚自己改过什么”，可能继续按旧意图操作。
   - 该列表上限 5 条，chat 构造后清空，防止无界增长（`types/tools.ts:190-201`；`ai.ts:9211-9215`）。

4. **挂起期间用户可继续改页面，续跑只读快照**
   - `/confirm` 与 `/frontend-tool-result` 在处理决策/结果前，通过 `applyWorkspaceContext` 把最新页面上下文合并进 `SUSPENDED` 快照，续跑随后读取快照即可拿到最新页面/选择（`AiController.java:886-968`）。
   - 若完全没有同步，用户在确认卡挂起期间改选配置或切步骤后批准，续跑会用旧页面事实继续执行。

5. **多实例、刷新与崩溃恢复必须依赖外置状态**
   - 运行快照、上下文、挂起工具、租约/fence 都在 Redis，任一实例可恢复（`RunStore.java:73-159,1447-1505`；`ResumeService.java:551-577,1448-1453,1749-1760`）。
   - 浏览器本地 store 不跨实例、不跨页签可靠共享；多实例恢复时无法依赖某一浏览器或进程内存。

6. **部分服务端事实需要保持防翻转**
   - `mergeWorkspaceFacts` 在同任务时保留服务端 `taskType/taskStatus`，换任务才接受客户端值并清理旧任务作用域（`AiController.java:1075-1101`）；
   - 任务权威值由 `RunContextRefresher`/`ResumeService` 在导航、创建、交棒前读取，避免客户端过期状态直接驱动披露和槽位。

---

## 六、哪些字段可改由前端工具直接读取

以下字段适合由 **FRONTEND 通道、请求时执行** 的前端工具直接读取浏览器当前现场，而非依赖持续状态刷新：

- 页面与路由：
  - `page`、`pageId`、当前步骤 key、页面内当前 UI 状态；
  - 页面是否处于可操作/只读/加载中（若工具需要）。
- 页面实时选择：
  - `selectedDefs`（当前未提交勾选）；
  - `selectionInitialized`、`selectionSynced`（当前详情是否已应用）；
  - 从页面 ref 计算的实际选择语义（含显式空集）。
- 页面动作与版本：
  - `recentActions`、`dataVersion`、`contractVersion`；
  - `uiRegionCount`（如仅用于披露，仍可留作标签）；
  - `importMode` 页面当前选择。
- 未来 workbook 事实（如果并行 worktree/主控项目引入）：
  - `workbookId`、workbooks 列表、当前 workbook 实例标识、`loadGeneration`、`activeSheet`、选区、`contentVersion`、本地 dirty/保存状态等**只有浏览器实例才能实时读取**的事实；
  - 但必须过滤 D3/D4 敏感数据，不能把真实单元格值矩阵、旧值、公式结果、搜索/筛选匹配结果、恢复点等返回给模型/服务端（见下节）。

以下字段不宜改由前端工具作为权威，仍应以后端工具/数据库为准：

- 任务是否存在、任务标题/类型/状态、任务当前步骤；
- 已保存配置项、初始化/明确清空标记；
- 作业状态/进度/错误数；
- 导出文件数量与编码、定义数据、权限和身份；
- `get_workspace_state` 已覆盖的任务/作业/文件/已保存选择事实。

已有前端工具直接读取本地工作区状态的先例：

- `frontend/src/utils/frontend-tools.ts:1052,1128,1250` 使用 `workspace.snapshot()`；
- `frontend/src/utils/ai-dom-tools.ts:164-171` 通过 `snapshot()` 生成 `UiContext`（`pageId/step/taskId`）。
- 因此新增前端查询工具在通道和本地读取模式上有现成先例；但需要补齐工具描述、执行器、页面 handler、结果长度上限、错误/不可用语义及安全白名单。

---

## 七、当前 worktree 基线无 Excel 四工具与 workbook 字段的明确说明

- 本 worktree `343834a6`：
  - `frontend/src/types/tools.ts:22-26,70-94`：当前 `FRONTEND_TOOLS` 只有 `download_export_files`；AI 表格工具、在线导出文件编辑器、导入启动工具已退出 AI 注册与披露。
  - `frontend/src/utils/sheet-tools.ts:1-8`：明确 AI 表格工具（读摘要/聚合/诊断/校验/检索/归一化/替换/更新行/撤销）已整体退场。
  - `frontend/src/stores/workspace.ts:127-158,392-431`：状态与 `buildContext().extra` 没有 `workbookId` / `workbooks`。
  - `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java:30-84`：已注册 AI 工具清单中无 Excel/Workbook 工具。
  - `backend/src/main/java/com/example/configmgr/ai/tool/ContextBuilder.java:65-66,80-107`、`backend/src/main/java/com/example/configmgr/ai/gate/ContextFieldGate.java:153-189`：extra 白名单也没有 workbook 字段。
- 并行 worktree `<PARALLEL-WORKTREE-ai-excel-four-tools>` 正在实现 Excel 四工具相关能力。**上述“不存在”只描述本 worktree 基线 `343834a6` 的源码事实，不代表最终产品状态；主控项目适配时必须结合该并行实现的工具名、Schema、数据边界、前端页面/abort/状态同步方式与测试证据复核。**

---

## 八、Excel 四工具为何不能靠持续刷状态

以下结论基于当前基线 `343834a6` 的同步架构与 `docs/research/ai-excel-interaction-2026-12-22/spec-k31.md` 研究稿约束；并行 worktree 的实际实现仍需另行核对。

1. **当前同步是请求边界事件，不是持续通道**
   - 现有上下文只在 `/chat`（`AiController.java:473-480` → `ResilientChatService.java:6449-6454`）、`/confirm`、`/frontend-tool-result` 回写，以及 `navigate_to`/`create_task` 批后刷新（`RunContextRefresher.java:153-189`）时更新；没有编辑期间自动推送机制。
   - 若为 Excel 持续刷 workbook 状态，需要新增高频编辑→服务器通道，并把大量状态写入快照/Redis；这超出当前有界请求/恢复模型，也与项目对后台任务、有界队列/批次、禁止放大重复工作的要求冲突（`AGENTS.md:24-25`）。

2. **上下文白名单、体积上限与安全边界不支持**
   - `ContextFieldGate.java:153-189` 只保留白名单键、Boolean 的 `selectionSynced`、有限数值的 `uiRegionCount`；未知工作簿键会被丢弃。
   - `ContextBuilder.java:65-66,133-138,412-445` 的 extra 单值上限 300 字符、总上限 800 字符；完整 workbook/sheet/行数据无法进入上下文。
   - `spec-k31.md:100-105,186-189,581` 明确禁止真实旧值、公式及结果、既有验证器、剪贴板、完整事件/异常、JSON/XLSX、整表 `getArray`、整 Workbook `toJSON`、无界整列写入进入 AI/计划域、Redis、遥测或日志。
   - `get_workspace_state` 当前也只返回任务/作业/文件元数据，不返回文件内容（`AiTools.java:321-408`），正是这一边界。

3. **浏览器工作簿是本地可变实例，服务器快照无法保证执行时一致性**
   - `SpreadGrid.vue:102-107` 持有本地 `GC.Spread.Sheets.Workbook`；`sheet-tools.ts:74-86` 暴露 `instanceId`、`loadGeneration`、`contentVersion` 等本地版本语义。
   - 用户手改和 AI 执行都可能在两次请求之间发生；服务器 context 是请求边界/回写时刻的副本，不能证明当前 sheet、选区、单元格版本仍与计划一致。
   - `spec-k31.md:116-125,155-158` 要求用 `workbookInstanceId + loadGeneration + sheetName/sheetIndex` 定位，内容变化后旧计划必须 stale；计划/确认/执行需要 fence/CAS，不能靠持续刷来的可能过期状态直接改表。

4. **多 Workbook 隔离**
   - `spec-k31.md:14,116-120,179-189,625-627`：每个 Workbook 有独立 AI 上下文、计划 fence 和本地敏感数据生命周期；工具 Schema 不接受多个 `workbookId`，不得合并两个工作簿的结构或值；切换 workbook 不是切换 sheet。
   - 当前 `workspace.ts` 是单个全局 page 上下文，没有多 workbook 容器；持续刷单一全局状态无法表达多个实时 workbook 实例，也容易残留旧工作簿数据。

5. **执行权限与敏感数据必须留在浏览器侧**
   - `spec-k31.md:19,88,100-105,157,665-669`：服务端负责认证/权限/共享计划记录；浏览器负责实例、版本、执行和恢复事实；真实旧值、内容依赖结果、恢复点等 D3/D4 只在本地受控内存，不写入 Redis，不作为跨服务实例事实源。
   - 因此 Excel 工具应走浏览器侧执行器/请求时前端工具，读取当前本地实例，返回有界白名单数据；持续上送工作簿状态会把敏感数据复制到服务端/模型上下文，既无法保证实时性，也违反数据边界。

6. **已有前端工具通道适合“按需查询/执行”**
   - 前端工具已有统一预算、取消、存活标记、结果回灌通道（`frontend/src/utils/frontend-tools.ts:25-45,430-455`；`backend/src/main/java/com/example/configmgr/ai/web/AiController.java:1223-1256`；`FrontendToolResultRequest.java:9-35`）。
   - 对 Excel 应在工具调用时读取 `SpreadGrid`/`SheetAdapter` 当前实例并做本地版本校验；持续刷新全局 workspace 状态不能替代请求时的本地校验与执行。

---

## 九、现状优缺点

### 优点

- **后端事实与页面事实有明确区分**：任务/作业/文件/已保存选择由数据库权威；页面实时选择、动作时间线走前端 `extra`；`selectionSynced` 区分未水合空集与明确清空（`ContextBuilder.java:68-78,371-404`；`TaskSlotResolver.java:91-100`）。
- **上下文安全闸门完整**：`ContextFieldGate` 白名单化 + 未知值降级 + 不回显未知 page；`ContextBuilder` 定界、控制字符清理、单项/总预算截断（`ContextFieldGate.java:18-41,72-91,153-189`；`ContextBuilder.java:197-210,311-349,412-445`）。
- **挂起期上下文回写和续跑闭环较完整**：`/confirm`、`/frontend-tool-result` 回写上下文，条件 CAS 写入挂起快照；`RunContextRefresher` 在已结算工具批后刷新上下文；`ResumeService` 交棒前同步任务权威值并重算槽位（`AiController.java:886-968`；`RunContextRefresher.java:173-236,545-617`；`ResumeService.java:1749-1760,1878-1922,2358-2464`）。
- **多实例/崩溃恢复基础设施完整**：Redis 外置快照、身份 hash tag、租约/fence、取消优先状态守卫、有界恢复发现索引（`RunStore.java:73-159,1447-1505,1688-1726`；`ResumeService.java:551-577,1448-1453,2740-2754`）。
- **手动 UI 动作可观测且防膨胀**：`recentActions` 只保留 5 条，`/chat` 构造上下文后清空（`types/tools.ts:190-201`；`workspace.ts:365-383`；`ai.ts:9211-9215`）。
- **任务槽位不被页面选择误导**：`TaskSlotResolver` 只采用任务持久化选择/显式创建候选，避免编辑态空集或临时勾选改变真实任务配置（`TaskSlotResolver.java:78-101`）。

### 缺点与风险

- **页面事实缺少后端权威源，刷新依赖事件点**
  - 单纯切页/改步骤/改选而不发请求时，快照中的 `page/step/selectedDefs` 不会更新；`RunContextRefresher` 只处理 `navigate_to`/`create_task`，`syncTask` 只在续跑交棒前执行（`RunContextRefresher.java:153-211`；`ResumeService.java:1906-1910,2436-2464`）。
  - 多标签页/刷新场景下浏览器本地状态与服务器快照可能分叉。
- **挂起回写是否发生取决于归属证据**
  - `/confirm`、`/frontend-tool-result` 的 context 只有在 `workspaceOwnerEvidence` 已知且 taskId 匹配时才附带（`api/ai.ts:83-105`；`workspace-owner.ts:40-57`）；否则挂起期间的页面改动可能不进入快照。
- **`mergeWorkspaceFacts` 字段权威不一致**
  - 同任务保留服务端 `taskType/taskStatus`，但 `page/step/taskId` 取客户端值（`AiController.java:1077-1080`）；同一 context 不同字段权威来源不同，理解和排障成本较高。
- **`selectionSynced` 前后端不对称**
  - 前端当前只有 export 注册任务详情探针（`workspace.ts:446-448`），import 页 `selectionSynced` 恒 false；而 `ContextBuilder` 将 export/import 都列为 `SELECTION_PAGE_IDS`（`ContextBuilder.java:114`）。导入页空选择的“权威空集”语义因此可能无法触发，回退任务条目。
- **`get_workspace_state` 名称/描述与实际数据面存在期望差**
  - 工具描述称读取“当前页面与宿主绑定任务的快照”，实际页面来自冻结执行信封（`AiTools.java:332-336`），不读浏览器实时页面；`workspace.snapshot()` 又只供前端工具使用，与后端工具不连通（`workspace.ts:1-7,418-431`；`frontend-tools.ts:1052,1128,1250`）。
- **字段职责分散，新增字段需多处同步**
  - 新增浏览器字段需同时处理 `workspace.ts` 状态/buildContext、`ContextFieldGate` 白名单、`ContextBuilder.ALLOWED_EXTRA_KEYS`/`JUDGE_ONLY`/`TAG_ONLY`、`AiController.PAGE_FACT_EXTRA_KEYS`（如需要挂起回写）、`RunContextRefresher` 清理及测试；漏一处会静默被丢弃或不会刷新。
  - 当前 `ContextFieldGate`/`ContextBuilder` 均不支持 `workbookId/workbooks`。
- **`snapshot()` 与 `buildContext()` 字段集不一致**
  - `snapshot()` 不含 `recentActions`；`buildContext()` 不含 `selectionInitialized`（`workspace.ts:392-431`）。按不同接口读取页面事实的前端工具可能看到不同的字段集。
- **`/confirm`、`/frontend-tool-result` 上送 `recentActions` 未在构造后清除**
  - 只在 `/chat` 路径调用 `clearRecentActions`（`ai.ts:9211-9215`），其它路径通过 `withWorkspaceContext` 的 `buildContext()` 可能重复携带动作时间线；需结合主控实现复核是否期望该行为。
- **Excel/Workbook 能力当前基线缺失**
  - 本 worktree 无 Excel 四工具与 workbook 字段，仅有本地 `SpreadGrid` 渲染和已退场的 AI 表格内核（`sheet-tools.ts:1-8`）；真实单元格/选区/版本状态无法通过当前上下文通道可靠表达。并行 worktree `ai-excel-four-tools` 正在实现，需以该实现为准复核。

---

## 十、最小改造选项（A/B/C，只做方案对比，不施工）

### 选项 A：保留后端 `get_workspace_state`（零接口变化）

**做法**

- 保留 `get_workspace_state` 作为后端权威查询工具，继续输出任务类型/步骤/状态、最近作业、EXPORT 文件数量与编码、已保存选择/初始化状态、页面标签。
- 不新增参数、不改返回格式、不改工具 scope/risk，不接入前端实时状态。

**优点**

- 改动面最小，`AiToolsWorkspaceFactsTest`、`AiToolsWorkspaceStateSelectionTest` 等既有行为保持不变。
- 维持现有安全边界：不把浏览器页面自由状态、敏感内容或 workbook 数据引入模型上下文。
- 不改变工具披露面和多实例恢复链。

**局限**

- 无法回答当前页面实时未提交选择、`recentActions`、workbook 实例/sheet/选区/版本等浏览器瞬时事实。
- 不能单独支撑 Excel 四工具（四工具若依赖实时 workbooks/选区/版本，仍需新增前端能力）。
- 如果团队把“工作区状态”理解为实时 UI 快照，需明确工具描述/边界，避免误用。

**适用场景**

- 只需任务/作业/文件等后端权威查询，或作为其它前台工具的基础事实源保留。

---

### 选项 B：新增前端查询工具（请求时读取浏览器实时事实）

**做法**

- 保留 `get_workspace_state` 不变，新增一个（或按需少量）`FRONTEND` 通道查询工具，在前端执行器内直接读取当前 `workspace` store、页面本地 ref、以及（若存在）`SpreadGrid`/`SheetAdapter` 的当前实例状态。
- 通过现有 `frontend_tool_request` / `/frontend-tool-result` 通道回灌结果；后端负责工具注册、参数/结果校验、披露范围和工具名一致性。
- 返回内容限定为白名单、结构化/有界文本，明确“不可用/已切换/版本过期”的结局。

**优点**

- 按需读取请求时刻的浏览器真实状态，解决页面实时选择、时间线、版本号、workbook 实例/sheet/选区/loadGeneration/contentVersion 等无法持续同步的事实。
- 不把大规模 workbook/敏感内容放入持续 `buildContext().extra` 或 Redis 快照，可配合本地过滤 D3/D4 数据。
- 复用现有前端工具预算、停止、存活标记和回灌机制（`frontend-tools.ts:25-45,430-455`；`AiController.java:1223-1256`）。
- 可独立演进 Excel 工具，不破坏现有 `get_workspace_state` 的任务事实契约。

**局限与必须约束**

- 依赖浏览器页面存活且处于目标页签；刷新/恢复/无客户端时工具不可用，必须返回明确失败/降级，不能伪造成后端事实。
- 工具结果必须做长度上限、字段白名单、敏感数据过滤；不得返回 D3/D4（真实单元格值、旧值、公式结果、恢复点等，参见 `spec-k31.md:100-105,186-189`）。
- 前端读取本地 `taskStatus`/`selectedDefs` 等仅为本地观察值，任务/作业/文件等权威仍需后端工具确认，避免用本地副本替代数据库权威。
- 新增工具需同步 `AiToolNames.ALL`、`ToolRegistry` 披露/执行前复查、前端工具描述/执行器/测试及结果 schema；并行 worktree 若已有 Excel 四工具实现，应复用其工具命名、Schema 和结果约定，避免两套前端查询面。
- 对 workbook 操作必须校验当前 `workbookId`/实例/`loadGeneration`/`contentVersion`；返回旧版本或跨 workbook 结果应显式拒绝，而不是信任快照缓存。

**适用场景**

- 主控项目需要读取页面实时选择和未来 Excel 工作簿本地状态；是保留后端 A 方案后的最小增量方向。

---

### 选项 C：按域拆分（后端权威域 / 浏览器瞬时域）

**做法**

- 将当前混合在 workspace context 中的事实按域拆分：
  - **后端权威域**：任务/作业/导出文件/已保存选择/初始化标记 → 保留 `get_workspace_state`（必要时后端按域拆分工具，但当前不必改）；
  - **浏览器瞬时域**：页面/实时未提交选择/动作时间线/版本号/workbook 实例与本地状态 → 前端查询/执行工具按需读取；
  - **披露上下文**：`buildContext()` 仅保留工具披露和槽位确实需要的最小标签（如 `page/pageId/taskType/step/taskStatus/uiRegionCount`，以及保留现有 `selectionSynced` 语义所需的判定信息），避免把非权威、易过期数据持续塞进 run 快照。
- 对 `ContextFieldGate`、`ContextBuilder`、`AiController.PAGE_FACT_EXTRA_KEYS`、`RunContextRefresher`/`ResumeService` 的字段清理进行按域整理：明确哪些字段需要进入 run 快照、哪些只在请求时查询。

**优点**

- 权威归属清晰：数据库/任务服务负责持久事实，浏览器/前端工具负责实时页面与 workbook 实例，Redis 快照只保存恢复所需的运行上下文和披露标签。
- 减少 run 快照中的过期 UI 副本，降低 `mergeWorkspaceFacts` 不同字段来源不一致和新增字段漏同步的风险。
- 支持多 workbook 独立上下文，与 `spec-k31.md` 的 `ServerSecurityContext` / `BrowserWorkbookContext` 分离方向一致（该文档为研究稿，需结合并行实现复核）。

**局限**

- 改动范围最大，会牵涉 `workspace.ts`、`api/ai.ts`、`frontend-tools.ts`、`ContextFieldGate`、`ContextBuilder`、`AiController`、`RunContextRefresher`、`ResumeService`、工具披露和大量既有测试。
- 需要先定义清楚哪些字段仍必须随 `/chat` 上报用于披露/槽位，哪些可以从 context 移除；还要处理旧行为/测试预期并保证多实例恢复上下文完整。
- 若并行 worktree 的 Excel 四工具已经采用某种状态/查询协议，拆分方案必须先与其实现在工具名、工作簿绑定、版本/fence 和敏感数据边界上对齐，避免合流冲突。

**适用场景**

- 主控项目确定长期支持多工作簿/Excel 四工具，且愿意承担上下文契约、披露面和恢复链的调整；建议作为长期目标，而不是第一步热修。

---

## 十一、给主控项目的适配结论要点

1. **当前 worktree 基线 `343834a6` 的确定事实**：
   - `get_workspace_state` 是后端纯任务/作业/文件/已保存选择查询，页面只来自执行信封；不读前端实时状态，不读 workbook；
   - 前端通过 `buildContext()` 在 `/chat`、`/confirm`、`/frontend-tool-result`（条件附带）上送页面与选择事实；`selectionSynced` 当前仅 export 有探针对，import 恒 false；
   - 后端 `ContextFieldGate`/`ContextBuilder` 白名单只认现有六键 extra 及两个旁路键，`workbookId/workbooks` 会被丢弃；
   - `PAGE_FACT` 合并只在挂起期回写路径发生；`RunContextRefresher` 只处理 `navigate_to`/`create_task`；`ResumeService` 交棒前按任务数据库同步任务权威值；
   - Redis 快照、租约/fence、恢复索引支撑多实例恢复，但页面副本只在事件点更新。

2. **Excel 四工具 / workbook 字段的口径**：
   - 本 worktree `343834a6` **尚无** Excel 四工具与 `workbookId`/`workbooks`；不能把“未实现”写成最终产品现状。
   - 并行 worktree `<PARALLEL-WORKTREE-ai-excel-four-tools>` 正在实现；主控项目应结合该 worktree 的：
     - 工具定义/Schema/披露范围；
     - 前端执行器与页面绑定；
     - workbook 实例/版本/选区/内容边界；
     - 敏感数据过滤与错误/取消/超时结局；
     - 与现有 `workspace.ts`、`ContextFieldGate`、`ContextBuilder`、`AiController` 的接口适配；
     进行复核后，再决定是否采用 B 或 C 的改造路线。

3. **建议的最小路径**：
   - 若只为保持后端任务事实查询：选 A，保留 `get_workspace_state` 原样；
   - 若需要页面实时事实或接入并行 Excel 四工具：在 A 基础上先选 B，新增请求时前端查询/执行工具并严格做白名单、长度、版本和敏感数据边界；
   - 不建议把 `workbookId/workbooks` 或 workbook 内容直接放入现有 `buildContext().extra` 做持续状态刷新；如长期需要多工作簿和复杂计划/恢复，再按 C 进行按域拆分和契约整理。
