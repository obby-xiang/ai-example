# AI 对话重复读取治理 Task B 交付摘要（2026-12-21）

## 范围

Task B：AI 任务与工作区定向读取（后端 worktree `ai-read-workspace`，基线 `3b374a13`）。

- 生产文件（8）：`SpToolCallingManager.java`、`ListTasksResultViewProvider.java`、`ToolResultViewProvider.java`、`AiTools.java`、`JobRepository.java`、`TaskFileRepository.java`、`TaskRepository.java`、`TaskService.java`。
- 测试文件（17，含新增 3 个）：`ListTasksResultViewProviderTest`、`ListTasksHistoryProjectionTest`、`Task5ResultViewLogEvidenceTest`、`SpToolCallingManagerJobExecutionScopeTest`、`AiToolsControlFlowTest`、`AiToolsInvocationTest`、`AiToolsListConfigDefsMetadataTest`、`AiToolsListConfigDefsTruncationTest`、`AiToolsListTasksTruncationTest`、`AiToolsToolResultPlainTextTest`、`AiToolsWorkspaceFactsTest`、`AiToolsWorkspaceStateSelectionTest`、`AiControllerHistoryPayloadTest`、`LogOutputBehaviorTest`、`TaskReadReductionIntegrationTest`、`TaskServiceFindByIdTest`、`TaskServiceTargetedReadTest`。
- 本交付文档与同批 `docs/delivery/development-standards-review.json` 记录。

## 功能变化摘要

1. **`list_tasks` 单次调用复用同一快照**：`TaskRepository.findRecentRows` 按 `updatedAt DESC, id DESC` 标量投影限量读取，`TaskService.listRecentTasks` 在 `@Transactional(readOnly = true)` 内返回最近 20 行与权威 `count()`（空行/非正上限仍保留权威 count）；`AiTools.listTasks(ToolContext)` 将同一 `TaskListSnapshot` 发布到本次调用的结果数据持有器，`SpToolCallingManager` 经 `jobExecutionScope → emitClaimedResult → resultViewOf` 原样传给 `ListTasksResultViewProvider.build(..., resultData)`。实时视图不再持有 `TaskService` 或查库，缺快照不出视图；工具文本格式与历史归档 `fromPersistedText` 读取不变，无跨请求缓存。
2. **`getWorkspaceState` 定向读取**：最近作业改为 `JobRepository.findLatestRefs(..., PageRequest.of(0,1))` 六列标量单条投影；导出文件改为 `TaskFileRepository.findDefCodesByTaskIdAndFileType(taskId, "EXPORT")` 仅取 `EXPORT` 的 `defCode`；工具文案、空白过滤、50 条上限与选择集语义不变。
3. **`findById` / `findByIdRaw`**：`findById` 移除显式 `taskItemRepository.findByTaskIdOrderBySortOrder` 二次加载，依赖 `Task.items` EAGER + `@OrderBy("sortOrder ASC")`；`findByIdRaw` 实现不变，Javadoc 对齐 EAGER 仍水合 items 的真实行为。
4. **`listConfigDefs` 标量投影**：`AiTools` 仅投影 `code/name/level/description` 并按 `sortOrder, code` 排序，不水合 EAGER `fields`；输出格式、总数与层级分布不变。因方案限定 6 个生产文件，该只读四列查询在 `AiTools` 内完成，经终审确认为可接受最小范围。

## 审查结论

- 初审 DeepSeek 审查：CHANGES_REQUIRED（I-1 `list_tasks` 双查库、M-1 行与 count 非同事务/空行跳过 count、M-2/M-3 提示）。第一轮返修修复 I-1、M-1；M-2/M-3 保留终审。
- 独立 K3.1 Pro 终审 `K31-FINAL`：APPROVED，Critical 0 / Important 0 / Minor 0。

## 验证证据

- I-1 RED：`logs/30-i1-shared-red.log`；M-1 RED：`logs/31-m1-red.log`。
- 逐类/单方法 GREEN：`ListTasksResultViewProviderTest` 8/0、`ListTasksHistoryProjectionTest` 8/0、`SpToolCallingManagerJobExecutionScopeTest` 4/0、`TaskServiceTargetedReadTest` 7/0、`TaskReadReductionIntegrationTest` 7/0、`AiToolsWorkspaceFactsTest` 7/0、`AiToolsListConfigDefsMetadataTest` 2/0、`AiToolsListConfigDefsTruncationTest` 2/0、`AiToolsListTasksTruncationTest` 2/0、`AiToolsToolResultPlainTextTest` 3/0、`LogOutputBehaviorTest` 2/0、`Task5ResultViewLogEvidenceTest` 2/0、`AiToolsControlFlowTest` 1/0、`AiToolsToolSchemaTest` 1/0、`SpToolCallingManagerInjectionNullnessTest` 1/0、`TaskServiceFindByIdTest` 2/0、`TaskSelectDefsInitialStepTest#emptySelectionIsRejectedAndPreservesExistingSelection` 1/0。
- `mvn -o -s maven-settings.xml test-compile checkstyle:check pmd:check`：BUILD SUCCESS，0 Checkstyle violations，PMD 通过（`logs/51-compile-checkstyle-pmd.log`）。
- 提交前 IDEA Reformat Code 仅覆盖 8 个后端生产文件（IDE MCP 返回 ok，格式化前后 diff 无变化），逐 hunk 复核记录见 `development-standards-review.json`。
- 基线既有失败（非本改动引入）：`ToolDefinitionConvergenceTest` 仅 `create_task`/`navigate_to` 哈希与基线不一致（`list_tasks` 哈希未变）；`AiControllerHistoryPayloadTest` 27/2 失败（transcript 投影通道未调用 `historyResultView`，响应确认无 `resultView`）。
- NOT_RUN：全量测试、真实模型/浏览器/Redis/SSE E2E；提交后干净归档回归结果记录于仓外 `workspace/DELIVERY.md`。
