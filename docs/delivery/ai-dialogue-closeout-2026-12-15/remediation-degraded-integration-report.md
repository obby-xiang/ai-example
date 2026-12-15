# degraded 推送后 D21+degraded 测试构造集成修复报告

- 基线 HEAD：`a7449b335906417b54179a53a57b0079b61d2ddd`
- 目标仓库：`<REPO_ROOT>`（仅修改测试；本补丁尚未提交）
- 审查包：`review-packages/remediation-d21-degraded-integration.diff` / `.stat`
- 独立 target：`<WORK_ROOT>/_ai-remediation-targets/d21-degraded-integration`
- 日志目录：`<WORK_ROOT>/_ai-remediation-logs/d21-degraded-integration/`
- 干净 post-image：`<WORK_ROOT>/_ai-remediation-worktrees/d21-degraded-integration-postimage`（`git -c core.autocrlf=false archive a7449b33` 后应用本补丁）

## 功能逻辑变化清单

**无生产功能变化。** 本补丁仅修改 `backend/src/test/java` 下的 21 个测试/测试辅助文件，不修改任何生产代码，不改变生产断言或测试断言意图：

1. **D21 新增测试/辅助类与 degraded 8 参 `ConversationViewSnapshot` 的构造集成（6 文件、8 处）**
   - 变更前：D21 新增/迁移测试仍调用 7 参 `ConversationViewSnapshot(...)`，而 degraded 已为 record 增加末尾 `boolean degraded`（8 参），导致 `a7449b33` 干净归档全量 testCompile 失败。
   - 变更后：逐个在构造末尾传 `false`；D21 测试不新增任何 `degraded` 字段断言，保持 D21 协议/恢复测试归属。`D21ProtocolBackendTest` 两处构造均传 `false`。
   - 涉及文件：`TestRunRegistryFactory.java:44`、`ContextFrameWiringTest.java:169`、`D21ProtocolBackendTest.java:64/474`、`LiveConfirmCardFactsTest.java:167`、`SseChatEmitterRecoveryTest.java:271/280`、`TurnKeepaliveTest.java:243`。

2. **未提交的既有测试 API/测试辅助类编译失配的纯测试适配（15 文件）**
   - 说明：修复上述 D21 构造后，真实零排除全量 testCompile 仍失败于 `a7449b33` 干净归档中测试对已提交生产 API/测试辅助的旧调用；为满足零排除硬门槛，按编译器逐项修复，均为测试构造参数或测试辅助方法签名适配，不涉及生产逻辑、业务断言、SCAN/TrackB/KB hunk。
   - `PendingCardFact` 末字段已为 `long createdAtMs`，测试仍传 `Instant`：在 13 个测试/场景文件的构造实参补 `.toEpochMilli()`（`ConversationFactClaimTakeoverRaceTest`、`ConversationFactPendingClaimGateTest`、`ConversationEventKernelRealRedisTest`、`CreateEntryHitlProtectionTest`、`MultiCardParkResumeTest`、`RecoveryCoordinatorCollaboratorContractTest`、`RecoveryCoordinatorDecisionConflictTest`、`RecoveryCoordinatorExecuteAuthorityTest`、`RecoveryCoordinatorExecuteTest`、`RecoveryCoordinatorRepairCTest`、`RecoveryCoordinatorTest`、`ConversationEventTerminalScenario`、`ConversationRecoveryDecisionTerminalScenario`）。
   - `ConversationEventTerminalScenario` 的 `viewCard` 使用生产已移除的 `card.createdAt()`，改为 `card.createdAtMs()`；同文件卡构造时间 `cardAt` 改为 `Instant.now().toEpochMilli()`。
   - `ProductionCommandMetrics`/`CommandObservation` 测试观测辅助类：`ProductionCommandMetrics` 改非 final、字段 protected、监听方法改为 `onCommandStarted(RedisCommand)`/`onCommandFailed()`；`HarnessMetrics` 增加测试辅助方法 `commandLatency(String, long)`，与 `CommandObservation` 已提交调用保持一致。均为 `src/test` 压测辅助类，不修改生产代码。
   - 未改动任何测试断言，未混入 SCAN、Track B、KB 或 G4 生产/测试逻辑。

## 补丁文件清单与统计

`review-packages/remediation-d21-degraded-integration.diff`：**21 files changed, 47 insertions(+), 46 deletions(-)**。

| 文件（均 `backend/src/test/java/` 下） | 改动 |
|---|---|
| `com/example/configmgr/ai/run/TestRunRegistryFactory.java` | `ConversationViewSnapshot` 7→8 参，补 `false`（1/1） |
| `com/example/configmgr/ai/run/ContextFrameWiringTest.java` | `ConversationViewSnapshot` 7→8 参，补 `false`（1/1） |
| `com/example/configmgr/ai/run/D21ProtocolBackendTest.java` | 两处 `ConversationViewSnapshot` 7→8 参，补 `false`；不新增 degraded 断言（2/2） |
| `com/example/configmgr/ai/run/LiveConfirmCardFactsTest.java` | `ConversationViewSnapshot` 7→8 参，补 `false`（1/1） |
| `com/example/configmgr/ai/run/SseChatEmitterRecoveryTest.java` | 两处 `ConversationViewSnapshot` 7→8 参，补 `false`（2/2） |
| `com/example/configmgr/ai/run/TurnKeepaliveTest.java` | `ConversationViewSnapshot` 7→8 参，补 `false`（1/1） |
| `com/example/configmgr/ai/fact/ConversationFactClaimTakeoverRaceTest.java` | `PendingCardFact` 时间传 `NOW.toEpochMilli()`（1/1） |
| `com/example/configmgr/ai/fact/ConversationFactPendingClaimGateTest.java` | `PendingCardFact` 时间传 `NOW.toEpochMilli()`（1/1） |
| `com/example/configmgr/ai/run/ConversationEventKernelRealRedisTest.java` | 三处 `PendingCardFact` 时间转 epoch milli（3/3） |
| `com/example/configmgr/ai/run/CreateEntryHitlProtectionTest.java` | `PendingCardFact` 时间转 epoch milli（1/1） |
| `com/example/configmgr/ai/run/MultiCardParkResumeTest.java` | 三处 `PendingCardFact` 时间转 epoch milli（3/3） |
| `com/example/configmgr/ai/run/RecoveryCoordinatorCollaboratorContractTest.java` | `PendingCardFact` 时间转 epoch milli（1/1） |
| `com/example/configmgr/ai/run/RecoveryCoordinatorDecisionConflictTest.java` | 四处 `PendingCardFact` 时间转 epoch milli（4/4） |
| `com/example/configmgr/ai/run/RecoveryCoordinatorExecuteAuthorityTest.java` | 两处 `PendingCardFact` 时间转 epoch milli（2/2） |
| `com/example/configmgr/ai/run/RecoveryCoordinatorExecuteTest.java` | `PendingCardFact` 时间转 epoch milli（1/1） |
| `com/example/configmgr/ai/run/RecoveryCoordinatorRepairCTest.java` | `PendingCardFact` 时间转 epoch milli（1/1） |
| `com/example/configmgr/ai/run/RecoveryCoordinatorTest.java` | `PendingCardFact` 时间传 `CLOCK.instant().toEpochMilli()`（2/1） |
| `com/example/configmgr/perf/production/ConversationEventTerminalScenario.java` | 卡时间转 epoch milli、`createdAt` 改 `createdAtMs()`（2/2） |
| `com/example/configmgr/perf/production/ConversationRecoveryDecisionTerminalScenario.java` | `PendingCardFact` 时间直接传 `nowMs`（1/1） |
| `com/example/configmgr/perf/production/ProductionCommandMetrics.java` | 测试观测辅助类非 final/protected 钩子，与 `CommandObservation` 调用匹配（10/16） |
| `com/example/configmgr/perf/redis/HarnessMetrics.java` | 增加测试辅助 `commandLatency(String, long)` 方法（6/0） |

## 验证（HEAD a7449b33 + 本补丁，零排除）

- 补丁应用到干净 post-image：`patch -p1 --dry-run` 与 `patch -p1` 均成功（`patch-dryrun.log`、`patch-apply.log`，无 reject/fuzz，21 文件 patched）。
- 外部 Maven pom：`<WORK_ROOT>/_ai-remediation-logs/d21-degraded-integration/pom.xml`，**无任何 `<testExcludes>`**（`grep -c testExclude` = 0）。
- **main 编译**：`main-compile.log` —— `Compiling 418 source files with javac [debug parameters release 21]`，BUILD SUCCESS。
- **无排除全量 testCompile**：`test-compile.log` —— `Compiling 766 source files with javac [debug parameters release 21]`，BUILD SUCCESS（零 testExcludes）。
- **D21 + 直接 emitter 36 项**：`d21-direct-36.log` —— `36 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS`；明细：`D21ProtocolBackendTest` 8、`SseChatEmitterRecoveryTest` 12、`ContextFrameWiringTest` 5、`LiveConfirmCardFactsTest` 2、`TurnKeepaliveTest` 6、`RunRegistryTerminalRecycleTest` 3，合计 36。
- **degraded 直接/事实/快照 103 项**（真实隔离 Redis `127.0.0.1:6391`）：`degraded-direct-103.log` —— `103 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS`；明细：`ConversationFactStoreActivityTest` 25、`ConversationFactStoreCreateDueTest` 4、`ConversationFactStoreDegradedTest` 28、`ConversationFactStoreRealRedisTest` 18、`ConversationFactStoreSummaryRealRedisTest` 1、`ConversationFactStoreSummaryTest` 10、`ConversationPurgeGuardTest` 7、`ConversationSnapshotProjectorDegradedTest` 4、`AiControllerConversationSnapshotDegradedTest` 2、`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead` 1、`ConversationSnapshotDegradedRealRedisTest` 3，合计 103。
- 未修改实际仓库工作树生产文件；测试修改在干净 post-image 上以内置 Read+Edit 完成，补丁包与报告为交付物；未执行 Git 写/提交、未使用 CU、脚本/正则改生产或 `replace_all`。

## NOT_RUN

- 完整后端全量测试运行（非全量 testCompile）：NOT_RUN；仅执行上述 D21+emitter 36 项与 degraded 直接/事实/快照 103 项。
- 真实 Redis Cluster/多实例、滚动部署、性能压测、真实模型、前端 E2E/全量 Vitest、提交/推送：NOT_RUN（等待独立 DS/K3 审查后由主控决定提交）。
