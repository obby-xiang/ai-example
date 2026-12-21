# 空值修复 A1/A9 交付摘要（2026-12-21）

## 范围

依据经独立终审 APPROVED 的 `CONFIG-K31-FINAL.md`，仅提交当前 8 个代码/测试文件、v4 规范审查记录及本交付摘要，不夹带 runtime 修复、条件摘要或其它修改。已集成 `origin/main` `c7ef0fbd`（保留 AGENTS 测试执行规则与公共计税单元编码提示词更新）。

- 生产：
  - `backend/src/main/java/com/example/configmgr/ai/gate/CreateTaskReferenceResolver.java`
  - `backend/src/main/java/com/example/configmgr/data/service/ConfigDataService.java`
  - `backend/src/main/java/com/example/configmgr/job/service/ExportJobRunner.java`
  - `backend/src/main/java/com/example/configmgr/job/service/PrecheckReferenceIndexService.java`
- 测试：
  - `backend/src/test/java/com/example/configmgr/ai/gate/CreateTaskReferenceResolverTest.java`
  - `backend/src/test/java/com/example/configmgr/data/service/ConfigDataServiceTypedConditionTest.java`
  - `backend/src/test/java/com/example/configmgr/job/service/ExportJobRunnerTypedFilterTest.java`
  - `backend/src/test/java/com/example/configmgr/job/service/PrecheckReferenceIndexTest.java`
- 记录：`docs/delivery/development-standards-review.json`、本交付摘要

## 功能逻辑变化

1. **A1 税单元模糊匹配空值安全**：`taxUnitMatch` 的 code/name 使用 `Strings.CS.contains(StringUtils.lowerCase(unit.xxx(), Locale.ROOT), lower)`，alias 使用 `Strings.CS.contains(alias, reference)`。修改前任一目录字段为 `null` 会触发 NPE 并使引用解析返回 `CREATE_TASK_REFERENCE_RESOLUTION_FAILED`；修改后 `Strings.CS.contains` 对 null 安全返回 false，并保持基线 code/name 忽略大小写、alias 大小写敏感语义。精确匹配、trim/blank、候选顺序、`limit(20)`、歧义判定、编码写回、`EQ→IN` 与去重顺序不变。
2. **A9 三处 `data_json` 字面量 null 行隔离**：`ConfigDataService.filterRows`、`ExportJobRunner.filterRows`、`PrecheckReferenceIndexService.indexPublishedPair/indexStagedRows` 在 JSON 解析结果为 `null` 时逐行记录 WARN 并跳过该行；修改前会在 `ConditionEvaluator` 或索引字段读取处 NPE，修改后有效对象行继续筛选/索引。解析异常与 `ConditionEvaluator` 异常边界未吞并，合法 0 行仍为成功终态。

无其它功能逻辑变化。

## 验证摘要

- 评审前定向证据：`CreateTaskReferenceResolverTest` 新增 4 方法经 RED（alias 大小写敏感）→ GREEN 4/0；`HtaxReferenceResolutionTest` 12/0；`ConfigDataServiceTypedConditionTest` 6/0；`ExportJobRunnerTypedFilterTest` 2/0；`PrecheckReferenceIndexTest` 21/0；`compile`、`checkstyle:check`（0 violations）、`pmd:check` 均 BUILD SUCCESS。
- 既有基线问题如实保留：`CreateTaskReferenceResolverTest` 整类含旧 7 参反射测试 `createTaskRequiresDefCodesArrayInToolContract` 的 `NoSuchMethodException` Error；另有依赖测试 H2 种子的 `PublishedQueryConditionTest`/`ExportJobRunnerTest` 失败记录，不伪装通过。
- `IDEA Reformat Code` 仅对 worktree 的 4 个生产文件调用并返回 `ok`，格式化前后 4 个文件 SHA-256 一致，主仓同名文件未被改写；逐 hunk 复核无额外格式变化。
- 提交后干净 archive 的批量相关类回归、`compile/checkstyle/pmd` 以及 `check-d6-sync --standards`、真实 pre-commit 结果记录于仓外交付报告；不从定向结果外推全量。

## 未执行（NOT_RUN）

未执行后端全量测试或真实服务启动/真实模型/浏览器/Redis/数据库/E2E；未创建或切换分支，未强推，未使用 `--no-verify`。
