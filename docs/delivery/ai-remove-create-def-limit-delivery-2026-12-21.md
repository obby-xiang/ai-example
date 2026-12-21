# 移除 create_task 配置项 200 上限交付摘要（2026-12-21）

## 范围

按用户明确要求移除 `MAX_CREATE_DEF_CODES = 200` 擅自上限，仅保留最小删除与对应测试替换，不夹带其它修复。基线 `origin/main` `40ca1089`。

- 生产文件：`backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- 测试文件：`backend/src/test/java/com/example/configmgr/ai/gate/ToolPreflightImportCreateTest.java`
- 同批 `docs/delivery/development-standards-review.json` v4 记录与本交付文档。

## 功能逻辑变化

1. **删除 200 上限及拒绝分支**：删除 `MAX_CREATE_DEF_CODES` 常量与 Javadoc、`checkCreateDefCodes` 超限拒绝分支、`isCreateDefCodesOverLimit` 与 `createDefCodesBatchLimitCheck`；`inspectCreate` 删除 `limitExceeded` 变量及 `configSummary`/`conditionSummary` 短路。任意数量非空有效 `defCodes` 统一走既有共享目录快照校验，快照不可用时回退单次 `findAll`。
2. **保持原语义**：未知编码、形状非法、NEW 缺失 `defCodes` 继续 fail-closed；共享快照一次 `findAll`、`findByCode=0`、`target`/`impact`/`reportHash`、IMPORT/EXPORT 其它预检与创建链路均未改变。
3. **测试同步**：两条 200 超限拒绝旧规格测试替换为 201 个有效 `defCodes` 正常预检且仅一次目录读取的正向测试（IMPORT 单次读取；EXPORT 共享快照与摘要），断言 `findAll` 一次且 `findByCode` 零次。

## 审查与验证

- 独立 K3.1 Pro 终审 APPROVED（Critical 0 / Important 0 / Minor 0）；按批准范围仅提交上述两文件、本交付文档与 v4 记录。
- RED：`ToolPreflightImportCreateTest` 为 11 次运行 2 失败（两条 201 正向用例预检返回 false）；生产删除后 GREEN 11/11 通过。
- 逐类比定向回归：`ToolPreflightDirectorySnapshotTest` 5/5、`CreateTaskExportFilterDraftTest` 17/17、`SpToolCallingManagerHostStartCallbackTest` 25/25。
- `compile`、`checkstyle:check`（0 violations）、`pmd:check`（PMD 7.29.0）均 BUILD SUCCESS。
- 提交前 IDEA Reformat Code 仅作用于 worktree 生产文件 `ToolPreflightService.java`，返回 `ok`，格式化前后源码与 diff 无变化；主仓同名文件哈希未变。
- `check-d6-sync --standards` 与真实 pre-commit 结果记录于仓外交付报告。

## 未执行边界（NOT_RUN）

未执行后端全量测试、全量循环、真实服务启动、真实模型/浏览器/Redis/DB E2E；上述验证仅覆盖列出的定向测试与静态命令，不写成全量通过。
