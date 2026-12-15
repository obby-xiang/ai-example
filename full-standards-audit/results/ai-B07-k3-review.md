# ai-B07 K3.1 Pro 独立终审

## 最终短复核结论（2026-12-07）

**APPROVED**。

原唯一阻断 `B07-1` 已关闭，无新增阻断项：

- 当前 `diff/ai-B07.diff` 中，`HostFormParkAllTest` 使用非 final 的 `RequestContextUtils.SafeCloseable identity`；`@BeforeEach setUp()` 首行通过 `useContext(1L, 101L)` 建立身份，新增 `@AfterEach tearDown()` 在非 null 时调用 `identity.close()`，随后置 null。成功和断言失败后的清理路径均已覆盖，不再遗留跨测试身份。
- 施工报告 §6.1、§6.3 和 §7 记录：两个 HostForm 新增测试均在身份清理修复后逐单运行并通过，最终 `test-compile` 为 `EXIT=0`；本次短复核未重跑测试或构建，仅核对这些既有证据。
- 全 diff 仍与施工报告一致：8 个生产文件和其余 4 个测试文件的 hunk 未出现原终审范围之外的变化；HostForm 测试的新增身份建立、关闭及置空正是原要求的夹具修复，既有断言未改。原 `ConfirmGateArmTest` 身份前置 ERROR 仍如实保留，真实 Redis/SSE/多实例等仍 **NOT_RUN**。

---

## 历史审查记录（原报告全文保留，原阻断已解除）

### 结论

**CHANGES_REQUIRED**。

生产代码部分可通过静态审查：8 个生产文件的 hunk 未改变 ConfirmGate 的 HSETNX/回执/epoch/fence/key/TTL/DB 边界，新增空值守卫不改变合法路径；ConfirmGate 方法清单完整，7 个新增测试均有独立保存的单方法成功报告，原 1 个身份前置失败也保留为真实 ERROR。

但 DeepSeek 所列 `HostFormParkAllTest.identity` 未关闭不能只作为非阻断观察。它是可确定的跨测试身份污染路径，并可能掩盖本批明确要求保持真实的身份前置失败。须先做一处测试夹具返修，再转为 APPROVED；不需要因此修改生产状态机。

## 1. 必须返修项

### B07-1：HostForm 测试身份作用域未关闭，存在跨类污染与假绿风险

- `backend/src/test/java/com/example/configmgr/ai/form/HostFormParkAllTest.java:64` 新增：
  `private final RequestContextUtils.SafeCloseable identity = RequestContextUtils.useContext(1L, 101L);`
- 该类只有 `@BeforeEach`（`:94-100`），没有 `@AfterEach`，两个新增测试也未用 try-with-resources 或 finally 关闭此句柄。
- `RequestContextUtils.java:35` 的身份载体是静态 `TransmittableThreadLocal<TenantUser>`；`:72-76` 的 `useContext` 直接 `HOLDER.set(identity)`。`:114-130` 证明只有 `SafeCloseable.close()` 才恢复 previous 或在无旧值时 remove；没有自动清理机制，JUnit 也不会因字段实现 AutoCloseable 而自动关闭它。
- `backend/pom.xml:276-277` 明确当前 Surefire 默认 `forkCount=1、reuseForks=true`。因此单方法 Maven 调用的新 fork 中报告可以真实通过，但同一线程执行后续测试类时身份会残留。
- 原 `ConfirmGateArmTest.java:216` 直接调用 `LocalRunKey.of(RUN_ID)`，没有建立身份。其保存报告为 `tests="1" errors="1"`，堆栈是 `RequestContextUtils.require → LocalRunKey.of → ConfirmGateArmTest:216`，失败发生在进入 `ConfirmGate.clearRunState` 之前。
- 若 HostForm 测试先于该用例在同一复用线程执行，残留的 `(1L,101L)` 会让 `LocalRunKey.of` 不再抛出预期之外的身份异常，使这个原本应如实登记的夹具前置失败因测试顺序而消失；其他依赖空身份或不同身份的测试也可能被污染。

**要求**：在 `HostFormParkAllTest` 中用 `@AfterEach` 于创建线程关闭该 `identity`，或把身份建立改为每个测试内 try-with-resources/finally，确保成功和断言失败路径都恢复进入前身份。测试代码不适用生产格式门禁，但仍必须满足测试隔离和证据真实性。

返修后由施工流程逐单复跑两个 HostForm 新增方法并保存报告；不得用整类/逗号列表替代。原 `ConfirmGateArmTest#clearRunStateDropsOnlyTheDispatchRetryBudget` 的身份前置失败继续按原证据登记，不得借身份泄漏写成通过，也不要求在本专项顺带修改它的既有断言。

## 2. 审查范围与完整性

- 已读主仓 `AGENTS.md`、完整开发规范、`.superpowers/sdd/full-standards-audit/briefs/backend-ai/B07.md`、worktree `results/ai-B07-impl.md`、`results/ai-B07-deepseek-review.md`、`diff/ai-B07.diff` 及 `results/surefire-original/`、`results/surefire-new/`。
- 实时状态为 8 个生产文件 + 5 个测试文件变更，统计 **13 files changed, 167 insertions, 67 deletions**，与保存 diff 一致；`git diff --check` 退出码为 0。worktree 下另有未跟踪的 `diff/`、`results/` 证据目录，不属于生产源码变更。
- 按 brief 阅读了全部 10 个 brief 文件全文，包括当前 3169 行的 `ConfirmGate`、571 行但未修改的 `GenerativeFormRules`，以及未修改的 `FormOptionSourceUnavailableException`。
- 本终审未运行测试、编译或构建，未修改生产/测试代码；唯一写入物为本报告。

以下路径均相对于 `.worktrees/std-ai-b07`。

## 3. ConfirmGate 全量方法清单与 hunk 核对

### 3.1 方法清单完整性

施工报告 §3.1 与当前 3169 行源码相符，覆盖的不只是业务方法，还包括：

- `submitLockFor:255`、`RetryScheduler.schedule:321`、`defaultRetryScheduler:330`；
- 6/8/9/10 参、包内和私有构造器 `:341/:351/:359/:368/:380/:388`；
- 生命周期与等待方法：`shutdown:422`、`arm:563`、`disarm:587`、`await:688`、`prepareAwait:714`、`finishAwait:918`；
- 数据载体与工厂：`AwaitPreparation:929`、`WaitStep:933` 及 `finished/ongoing/retryLater`、`AwaitState:949/966`；
- 请求车位/租约：`reserveRequestSlot:1233`、`releaseCreatorLease:1042`、`handOffLease:1101`、`markDrivingGuarded:1123`、`renewWaitingLease:1185`、`releaseWaitingLease:1198`；
- 到期/回执：`ExpiryResult:1486`、`ExpiryEmission:1490`、`submitDecision:1862/1866`、`doSubmitDecision:1896`、`Submission:1815/1823`、`ResumeTrigger:1841` 及三工厂；
- 导出确认：`ExportSubmission:2054` 及校验/刷新方法；
- 回灌/结算/重试：`doSubmitFrontendResult:2305`、`submitAcceptedFrontendResult:2332`、`dismiss:2393`、`triggerResume:2586`、`dispatchResume:2648`、`retryDispatch:2737/2741`、`clearRunState:2879`；
- 唤醒与本地键：`hasActiveLatch:3089`、`signal:3105`、`key:3141`、`latchPrefix:3148`；
- `Latch` 类及 `await/signal:3155/3159/3163`。

逐方法阅读未发现清单遗漏。先前缺失的构造器、record、工厂、接口和 Latch 方法均已补齐。

### 3.2 实际代码变化

- 删除未使用的 `AtomicReference` import。
- `dispatchRetries:284` 与 `retryDispatch:2746-2747` 仅把完全限定 `AtomicInteger` 改为既有 import 类型，Map、计数、钉死和重试语义未变。
- `signal:3105-3112` 保留原实际唤醒方法体；删除旧 `isSignaled` 名称及 `signal` 委托壳。全仓源码未再发现 `isSignaled` 引用。
- 其余 hunk 均为历史兼容叙述、构造器命名或当前行为说明清理；没有修改决策、帧、锁、租约、调度或清理语句。

## 4. 其余生产文件逐 hunk 结论

| 文件 | 独立结论 |
| --- | --- |
| `FormOptionSource.java:91-100` | null 字段元素直接跳过；合法字段仍按声明顺序生成 value/label，label 空白回落编码，空父值和读取异常契约未变。 |
| `FormOptionSourceRegistry.java:31-52` | null source 或空白 id 跳过并 WARN；有效 source 仍按 id 注册，`options` 未注册返回空列表。删除 `ids/supports/isSupported` 后未检出相关调用方。 |
| `FormPurposes.java:24-30` | purpose 节点只读取一次；缺 form、非对象、purpose 缺失/显式 null/非文本均 false，文本值仍只接受 `SELECT_DEFINITIONS`，与原短路逻辑等价。 |
| `GenerativeFormGuard.java:141-156` | fields 非数组或空数组先返回空集合，再取首元素 options；合法恰好一字段的 schema 路径不变，空 fields 仍由既有 schema 校验按 `FORM_FIELDS_TOO_MANY` 拒绝。 |
| `HostForm.java:272-310` | 失败收敛与日志 ID 收集跳过 null pending；非空条目挂起顺序、`saveSuspended` 参数、suspended/请求帧/收流和失败收敛未变。 |
| `ContextFieldGate.java` | 删除无消费者 `PAGE_MAX_CHARS`，两处 `Locale.ROOT` import 化简；page/taskType/taskStatus/step/extra 白名单、未知字段只降级不拒绝、计数与不泄原值逻辑未变。 |
| `CreateTaskReferenceResolver.java:168-193,609-649` | null fields 的审计原文改为字符串 `"null"`；主键解析增加 definitionService/dataRowRepository 前置守卫。非空依赖时仍走原 `canResolvePrimaryKeyValue` 与两次既有读取，合法 canonical 化不变。 |

未发现新增 Null 性注解、依赖、ObjectMapper、API/SSE 协议或数据库访问面。

## 5. 核心不变量

### 5.1 HSETNX、回执与 epoch/fence

- `doSubmitDecision:1896-1960` 的 kind/PENDING 判定、`tryApplyDecision`、guard 失败收敛及“落库→回执帧→signal”顺序未改。
- `emitFrontendDecision:2275-2299`、`doSubmitFrontendResult:2305-2330`、`submitAcceptedFrontendResult:2332-2369` 与 `dismiss:2393-2420` 的 guard、回执、唤醒和 park 结算顺序未改。
- `prepareAwait:714-756`、`switchParkedLifecycle:1016-1026`、`releaseCreatorLease:1042-1065` 的 acquireFenced、key+owner+epoch、创建者句柄与失败关闭未改。
- `triggerResume:2586-2643`、`dispatchResume:2648-2678`、`handleResumeOutcome:2961-2997` 的租约抢/续/交/放及 `LEASE_HELD_ELSEWHERE` 未改。
- 本次只是删除重复 `isSignaled` 入口，不影响 HSETNX 恰好一次、ACCEPTED/DUPLICATE/REJECTED 或回执帧恰一次。

### 5.2 key、TTL 与 DB 面

- 本 diff 未修改 `RunStore`、LeaseService、Redis Lua、key 拼接或 TTL 配置；ConfirmGate 本地 latch key 仍为身份+runId+toolCallId（`:3141-3149`）。
- `ai:decided`、`ai:observed`、lease/fence 键与 24h TTL 仍归原组件，本批只能声明代码未改，不能声明真实 Redis 行为已验证。
- `CreateTaskReferenceResolver` 仍只通过既有 `DefinitionService.findByCode` 与 `ConfigDataRowRepository.findRow` 读取业务数据；新增代码是依赖 null 时提前返回，没有新增 SQL、仓储、写库或 AI 会话状态落库。

## 6. 七个新增测试与原证据

### 6.1 新增分支测试

`results/surefire-new/` 恰有 7 份保存 XML，均为 `tests="1" errors="0" failures="0"`，testcase 分别为：

1. `DefinitionFieldOptionSourceTest#nullFieldElementIsSkippedWithoutBreakingTheRemainingOptions`
2. `DefinitionOptionSourceTest#registrySkipsNullAndBlankSourcesAndKeepsTheValidOne`
3. `HostFormParkAllTest#nullPendingEntryIsSkippedWhenParkingAndLoggingIds`
4. `HostFormParkAllTest#nullPendingEntryIsSkippedWhenConvergingAfterParkFailure`
5. `GenerativeFormContractTest#providedOptionValuesTreatsEmptyFieldsAsNoOptions`
6. `CreateTaskReferenceResolverTest#primaryKeyWithMissingRepositoriesPreservesOriginalValue`
7. `CreateTaskReferenceResolverTest#nullConditionFieldsProduceADiscardedStructureWithoutNpe`

报告与逐单声明一致，未发现整类、逗号列表或批量结果。断言覆盖全部新增 null/空白/空 fields 分支，未降低产品断言。身份未关闭不影响这些独立 fork 的单方法结果真实性，但影响后续同 JVM 测试隔离，因此仍需按 §1 返修。

### 6.2 原 5 个 GREEN 与 1 个真实 ERROR

`results/surefire-original/` 中以下 5 份均为单方法、0 失败、0 错误：

- `ConfirmGateIdentityIsolationTest#latchesAndSuspensionTablesAreScopedToIdentityPlusRunId`
- `DefinitionFieldOptionSourceTest#knownDefinitionReturnsFieldsInDeclaredOrder`
- `ContextFieldGateTest#taskTypeOutsideTheEnumIsDropped`
- `CreateTaskReferenceResolverTest#canonicalizesUniquePrimaryKeyFromBoundedCaseCandidates`
- `GenerativeFormContractTest#guardRejectsInvalidSchemaBeforeSlotRules`

`ConfirmGateArmTest#clearRunStateDropsOnlyTheDispatchRetryBudget` 为 `tests="1" errors="1"`，不是 PASS。XML 堆栈明确为：

- `RequestContextUtils.require(RequestContextUtils.java:46)`
- `LocalRunKey.of(LocalRunKey.java:31)`
- `ConfirmGateArmTest.clearRunStateDropsOnlyTheDispatchRetryBudget(ConfirmGateArmTest.java:216)`

这证明原失败发生在测试建立重试键时，尚未进入 ConfirmGate 的 clearRunState 产品逻辑。本终审保留该真实失败，不把它记为产品回归或通过。

## 7. NOT_RUN

- 真实 Redis、Redis Cluster、真实 key/TTL/HSETNX 恰好一次：**NOT_RUN**。
- 真实 SSE 回执帧序、断连/重挂：**NOT_RUN**。
- 多实例、租约接管、epoch/fence、park 到期收敛：**NOT_RUN**。
- 真实表单提交/取消、宿主选择卡/筛选启动卡 E2E：**NOT_RUN**。
- 全量测试、整类/批量测试、真实模型、前端/浏览器：**NOT_RUN**。
- 本终审未重跑任何单测、编译或构建；施工报告的最终 `test-compile EXIT=0` 仅作为施工证据引用。

**放行条件**：只需关闭 `HostFormParkAllTest` 新增身份作用域并按 §1 逐单复验。生产 8 文件和其余测试 hunk 无其他阻断项；在该测试隔离问题修复前，本批整体维持 **CHANGES_REQUIRED**。
