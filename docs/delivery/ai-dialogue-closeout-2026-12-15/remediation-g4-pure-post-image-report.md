# G4 pure post-image 外部编译与复测报告

- 验证者：`agent-385`（`DeepSeek/deepseek-flash`）
- 身份自证（项目读取前仅执行指定命令）：
  `{"agentId":"agent-385","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-385","usageModel":"DeepSeek/deepseek-flash","usageTime":1797329970305}`
- 仓内文件修改：无（未修改任何仓内文件、未提交、未暂存、未推送）
- 基准 HEAD：`446df0a388b1c96ea311278ddd7a9eaf47890336`
- Pure 包：`<repo>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/review-packages/pure-g4.diff`
- 干净归档：`<g4-pure-archive>`（仅 `git archive HEAD` + `git apply pure-g4.diff`）
- 独立 target：`<g4-pure-target>`
- 日志目录：`<g4-pure-logs>/`
- 未使用 `backend/target`，未运行真实 Redis 或真实模型。

## 一、归档与 pure 包应用（真实命令与结果）

```bash
cd <repo>
git rev-parse HEAD
# 446df0a388b1c96ea311278ddd7a9eaf47890336

rm -rf <g4-pure-archive> && mkdir -p <g4-pure-archive>
git archive 446df0a388b1c96ea311278ddd7a9eaf47890336 | tar -x -C <g4-pure-archive>
cd <g4-pure-archive>
git apply --check <repo>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/review-packages/pure-g4.diff
# APPLY_CHECK_RC=0
git apply <repo>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/review-packages/pure-g4.diff
# APPLIED
```

确认归档包含 pure 新增测试文件 `CompactionPlannerG4Test.java`，且 `ModelCallPreparerTest` 的 `summaryResult()` 断言行存在（第 587 行）。未带入共享工作树其他批次改动。

## 二、主编译

```bash
cd <g4-pure-archive>/backend
find src/main/java -name '*.java' | sort > <g4-pure-target>/main-sources.txt
DEPS="$(cat <runtime-logs>/artifact-ref-wiring-20261215/test-classpath.txt)"
javac -encoding UTF-8 -parameters -cp "$DEPS" \
  -d <g4-pure-target>/classes \
  @<g4-pure-target>/main-sources.txt
cp -r src/main/resources/. <g4-pure-target>/classes/
```

- 结果：`MAIN_RC=0`（日志：`<g4-pure-logs>/main-compile.log`）。

## 三、直接 42 项测试（主编译 + 直接测试编译 + 运行）

```bash
cd <g4-pure-archive>/backend
TESTCP="<g4-pure-target>/classes;<g4-pure-target>/test-classes;<g4-pure-target>/runner;$DEPS;<m2-repo>/org/junit/platform/junit-platform-launcher/1.12.2/junit-platform-launcher-1.12.2.jar"
javac -encoding UTF-8 -parameters -cp "$TESTCP" -sourcepath src/test/java \
  -d <g4-pure-target>/test-classes \
  src/test/java/com/example/configmgr/ai/context/CompactionPlannerG4Test.java \
  src/test/java/com/example/configmgr/ai/context/ModelCallPreparerTest.java \
  src/test/java/com/example/configmgr/ai/projection/ProjectionBuilderTest.java \
  src/test/java/com/example/configmgr/ai/projection/ProjectionBuilderArtifactRefTest.java
# DIRECT_TEST_COMPILE_RC=0（日志 test-compile-direct42.log）

java -cp "$TESTCP" RunTests \
  com.example.configmgr.ai.context.CompactionPlannerG4Test \
  com.example.configmgr.ai.context.ModelCallPreparerTest \
  com.example.configmgr.ai.projection.ProjectionBuilderTest \
  com.example.configmgr.ai.projection.ProjectionBuilderArtifactRefTest \
  > <g4-pure-logs>/green-direct-42.log 2>&1
```

- 结果：**42 tests found / 42 successful / 0 failed**（`DIRECT_RUN_RC=0`，日志 `green-direct-42.log`）。
- 覆盖：`CompactionPlannerG4Test` 6 + `ModelCallPreparerTest` 17 + `ProjectionBuilderTest` 15 + `ProjectionBuilderArtifactRefTest` 4；
- 直接 42 项在 pure post-image 上全部通过，包含新增 `summaryResult()` 断言。

## 四、相关 298 项尝试结果与 pure 包外最小依赖

### 1. 全测试源码编译（参考）
- 命令：`javac ... @g4-pure/test-sources.txt`。
- 结果：RC=1（日志 `test-compile-all.log`），30 个错误，均为 pure 包外 HEAD 测试/生产签名不一致（如 `PendingCardFact(..., Instant)` 对 `long createdAtMs`、`CommandObservation` 继承 final 类型等）；未把其他批次代码补入 pure 归档。

### 2. 298 项相关类编译
- 尝试编译 27 个相关测试类（日志 `test-compile-related298.log`）。
- 结果：RC=1，5 个错误，集中在 3 个类：
  - `MultiCardParkResumeTest.java:225,276,340`：`PendingCardFact(..., Instant.now())` 不兼容 `long`；
  - `RecoveryCoordinatorExecuteTest.java:821`：`PendingCardFact(..., Instant.now())` 不兼容 `long`；
  - `RecoveryCoordinatorRepairCTest.java:482`：`PendingCardFact(..., Instant.now())` 不兼容 `long`。
- **最小 pure 包外依赖**：共享工作树中其他批次的测试 hunk 将这些 `Instant.now()` 改为 `Instant.now().toEpochMilli()`（属于 pure 包外改动，未补入归档，因此上述 3 类 **NOT_RUN**）。

### 3. 剩余 24 个相关类编译与运行
- 排除上述 3 个无法编译的类后，24 个相关测试类编译成功：`COMPILE24_RC=0`（日志 `test-compile-related-minus3.log`）。
- 运行日志：`<g4-pure-logs>/green-related-compilable.log`
- 结果：**228 tests found / 216 successful / 12 failed**（`RUN24_RC=1`）。
- 失败明细（均落在 pure 包外 HEAD 测试/非 G4 生产基线差异，不属于 G4 直接测试）：
  - `ResilientChatServiceArtifactProjectionTest` 2 项失败：`ResilientChatService.buildProjection` 在 pure-HEAD 代码第 5481 行 NPE（HEAD 测试仅 stub `contextBuilder.buildContextMessage`，HEAD 生产调用 `buildBoundedBusiness`；相关修复属其他批次，未纳入 pure）。
  - `ConversationFactStoreTest` 10 项失败：全部在 `store.delete(...).completed()` 断言得到 false（pure-HEAD 事实删除脚本/Fake 与当前测试基线差异，非 G4 三个生产文件改动）。
- 其余相关类（含全部 context/projection、B7 wiring、B7ContextEndpoint、IdentityTrackARegression、SpToolCallingManagerHistory、AiControllerSessionPurged 等）均通过；未观察到 G4 pure hunk 导致的失败。

## 五、计数汇总

| 项目 | 结果 |
| --- | --- |
| pure 归档应用 | `git apply --check` / `git apply` 均成功 |
| 主源码编译 | RC=0 |
| 直接测试编译 | RC=0（直接 4 类） |
| 直接 42 项运行 | **42/42 successful，0 failed** |
| 相关 298 项全量编译/运行 | 3 类因 pure 包外测试 hunk 无法编译（NOT_RUN）；剩余 24 类 **228 项：216 pass / 12 fail**（失败为 pure 包外基线差异） |

## 六、边界与 NOT_RUN

- 未修改任何仓内文件、未提交/暂存/推送；pure 归档外仅生成 target/log/report。
- 未运行真实 Redis、Redis Cluster、真实模型、多实例/滚动、E2E、前端、perf 场景。
- 相关 298 项中的 `MultiCardParkResumeTest`、`RecoveryCoordinatorExecuteTest`、`RecoveryCoordinatorRepairCTest` 因上述 pure 包外 `PendingCardFact` 测试 hunk 未运行（NOT_RUN）。
- 相关 24 类中 12 项失败（`ResilientChatServiceArtifactProjectionTest` 2、`ConversationFactStoreTest` 10）为 pure 包外非 G4 基线差异，未通过修改 pure 包或补入其他批次代码掩盖。
