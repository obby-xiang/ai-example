# AI 对话重复读取治理 Task A 交付摘要（2026-12-21）

## 范围

Task A：宿主导入/导出预检与配置目录操作内只读快照（后端 worktree `ai-read-host`，基线 `3b374a13`）。

- 生产文件（9）：`DefinitionSlotCatalog.java`、`ExportFilterSchemaService.java`、`ExportFilterConditionValidator.java`、`ToolPreflightService.java`、`ImportPrepareForm.java`、`ExportStartForm.java`、`ConfirmGate.java`、`SpToolCallingManager.java`、`JobService.java`。
- 测试文件（15，含新增 1 个）：`DefinitionSlotCatalogTest`、`ExportFilterSchemaServiceTest`、`TaxUnitConditionValidatorTest`、`ToolPreflightDirectorySnapshotTest`（新增）、`ToolPreflightImportCreateTest`、`ToolPreflightServiceTest`、`SpToolCallingManagerHostStartCallbackTest`、`SpToolCallingManagerPendingArgumentsTest`、`ConfirmGateExportRejectionTest`、`ImportPrecheckTwoStageIntegrationTest`、`DefinitionSelectionFormDefaultTest`、`ExportStartFormTest`、`ImportPrepareFormTest`、`CreateEntryHitlProtectionTest`、`ImportPrecheckLaunchTest`。
- 本交付文档与同批 `docs/delivery/development-standards-review.json` 记录。

## 功能变化摘要

1. **操作内目录只读快照**：`DefinitionSlotCatalog` 新增 `Snapshot` 与 `snapshot()`，按编码首次匹配提供只读查询；`ExportFilterSchemaService` 与 `ExportFilterConditionValidator` 各操作只读取一次快照并贯穿摘要/schema/清洗/规范化；快照仅存在于单次方法调用上下文，无跨请求缓存、无 Redis/静态/ThreadLocal 事实源，快照失败记 WARN 并保留原逐项查询降级。
2. **`ToolPreflightService` 共享快照与 `create_task` 批量校验**：`prepareExport`、`inspectCreate`、`start_precheck` 预览/启动、`start_export` 条件检查均在同一操作内复用快照；`create_task` 非空 `defCodes` 先做 200 项上限检查（超过失败短路、不做目录读取、摘要返回 `notDetermined`），未超限时优先使用操作快照校验，快照不可用时回退一次 `findAll()`，避免逐 code `findByCode`。
3. **`start_precheck` 两段事实**：保留批准前 preparation 基线、批准时 launch 启动事实以及执行前/`JobService` 行锁内重新读取当前上传文件并计算 SHA-256 与批准 hash 比较；`JobService.createAndStartPrecheck` 复用已锁定任务进入统一启动路径，不二次加锁或裸查任务。
4. **`start_export` 同阶段合并与执行前复核**：`ExportStartForm` 挂卡 `prepareExport + inspect` 与 `ConfirmGate` 批准 `validateExportSubmission + refreshConfirmedExport` 通过操作内 `SchemaSnapshotContext` 各共享一次 schema；`SpToolCallingManager` 执行前只回写已确认草稿参数，不覆盖批准报告 hash，随后单次预检与批准 hash 比较，漂移按 `PRECHECK_STALE` 阻断；导出筛选字段/算子/值及启动文案不变。
5. **任务/冲突读取复用**：`ImportPrepareForm` / `ExportStartForm` 提交选择后复用已加载/保存任务；`JobService.finalizedConflict(Task, JobType)` 供预检与表单使用已加载任务，减少同一阶段重复读取。

## 审查结论

- 独立 DeepSeek 审查：CHANGES_REQUIRED（I-1/I-2/I-3/I-4），已按审查意见逐项修复并补齐组合路径计数测试与基线 HEAD 干净 archive 对照。
- 独立 K3.1 Pro 终审 `K31-FINAL`：CHANGES_REQUIRED（仅 M-1 陈旧 Javadoc、M-2 报告边界误述），已完成文字同步与编译覆盖。
- 独立 K3.1 Pro 短复审 `K31-REREVIEW`：**APPROVED**，Critical 0 / Important 0 / Minor 0。

## 验证证据

- RED→GREEN：`ToolPreflightDirectorySnapshotTest` 5/5、`ToolPreflightImportCreateTest` 11/11、`ToolPreflightDirectorySnapshotTest`、`ImportPrepareFormTest` 6/6、`ExportStartFormTest` 新增组合用例、`ConfirmGateExportRejectionTest` 新增组合用例、`SpToolCallingManagerHostStartCallbackTest` 25/25、`SpToolCallingManagerLaunchFactsTest` 6/6、`ImportPrecheckTwoStageIntegrationTest` 14/14、`ImportPrecheckRedisPersistenceIntegrationTest` 1/1、`ImportPrecheckLaunchTest` 7/7、`TaxUnitConditionValidatorTest` 11/11、`DefinitionSlotCatalogTest` 3/3、`ExportFilterSchemaServiceTest` 5/5、`ToolPreflightServiceAppliedSummaryTest` 5/5、`CreateTaskExportFilterDraftTest` 17/17。
- 基线既有失败已用基线 HEAD 干净 archive 同测试类逐文件对照确认非本片回归：`ToolPreflightServiceTest`（5F/1E）、`ExportStartFormTest`（`launchPreflightSkipsBlankText`）、`SpToolCallingManagerPendingArgumentsTest`（8F/2E）、`ConfirmGateExportRejectionTest`（`failedApprovalPreflightKeepsDraftAndPendingRetryable` 1E）。
- 静态门禁：`mvn -o -B -s maven-settings.xml -DskipTests compile` BUILD SUCCESS（409 源文件）；`checkstyle:check` 0 violations；`pmd:check` BUILD SUCCESS。
- 提交前 IDEA Reformat Code 仅覆盖上述 9 个后端生产文件（IDE MCP 返回 `ok`，格式化前后 diff 无变化），逐 hunk 复核记录见 `development-standards-review.json`。
- 提交后干净归档回归、测试/静态门禁结果与 NOT_RUN 边界记录于仓外交付报告 `DELIVERY.md`。

## 边界

- NOT_RUN：全量后端测试套件、服务启动、真实模型/浏览器/Redis E2E、终帧/87fe 与前端任务。
- 本批未修改 AI 对话数据库边界、Redis 键/锁/TTL 脚本、消息/终帧协议；未新增跨请求缓存或永久 Redis 文件事实。
