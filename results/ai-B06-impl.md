# B06 施工报告：context 尾 + exec + feedback + form 头

- 批次：B06（backend-ai）
- 施工者：DeepSeek（独立上下文）
- worktree：`<REPO_ROOT>/.worktrees/std-ai-b06`
- 分支：`standards/ai-b06`
- 基线 HEAD：`0e4109d1`（批次基线；主仓当前 HEAD `d50c7dda`，worktree 未随主仓后移）
- 状态：已施工、未提交；仅修改 9 个生产文件，`FormIssueCodes.java` 复核后无需改动。
- K3 返修：`B06-K3-01`（comment-only）已修正 —— `ExcerptGuard` 类 Javadoc 改为共享凭据判定，明确覆盖 `AiController` 反馈归档与 `ResilientChatService` 日志正文脱敏两个当前消费者；未改匹配规则、逻辑、测试或其他文件，未重跑 15 项行为测试。
- 依据：主仓 `AGENTS.md`、`docs/delivery/development-standards.md`、`full-standards-audit/briefs/backend-ai/B06.md`、`backend-ai-inventory.md` §B06。

## 1. 结论摘要

| 文件 | 处理 | 结论 |
| --- | --- | --- |
| `context/ToolResultShrink.java` | 注释清理 | 保持行为；截断仍走共享 `ToolResultLimiter` |
| `context/TurnBudgetPlan.java` | 注释清理 | 保持行为；四档判定、armed 上界、返回码未变 |
| `exec/AiExecutorConfig.java` | 注释清理 + FQN 收敛 + 调度器说明 | 池容量/队列/拒绝/停机语义未变 |
| `feedback/AiFeedback.java` | 注释清理 | 字段、Lombok、JPA、JSON 输出面未变 |
| `feedback/AiFeedbackRepository.java` | 注释清理 | 查询签名与身份边界未变 |
| `feedback/ExcerptGuard.java` | 注释清理 + 类 Javadoc 消费者修正 + `isEmpty`→`isBlank` | 共享凭据判定；反馈归档与日志正文脱敏两个消费者；空白串仍返回 false，可见行为不变 |
| `form/DefinitionSelectionForm.java` | 未用 import 清理、FQN 收敛、异常收窄 | 判据、表单正文、空集语义未变 |
| `form/ExportStartForm.java` | 88 行方法拆分、手写 JSON 改唯一 mapper、Javadoc | 分支顺序与返回结果保持不变 |
| `form/FormIssue.java` | 注释清理 | record 组件、`@JsonProperty`、默认值未变 |
| `form/FormIssueCodes.java` | 无改动 | 常量白名单完整，未发现问题 |

最终 diff：9 files changed, 177 insertions(+), 124 deletions(-)。无测试文件、无配置、无依赖、无 `package.json`/pom 改动。

## 2. 逐文件逐方法清单（人工行数/决策点）

> 口径：只列显式方法/构造器/record 访问器；行数为人工计数，含方法头、参数续行与大括号，不含注释和空行（±1 行）；决策点按 `if`/循环/`catch`/`&&`/`||`/三元/`case` 计。全部方法整改后 ≤50 行、决策点 ≤20。`record` 的隐式访问器不单列。

### 2.1 `context/ToolResultShrink.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| `Plan.changed()` | 3 | 0 | |
| `Plan.shrunkIds()` | 3 | 0 | 消费者 `SpToolCallingManager` 仍在用 |
| `plan(...)` | 21 | 6 | 纯函数；`messages/protected/limiter` 三处空值保护 |
| `planShrink(...)` | 21 | 3 | 最新优先、按需收敛 |
| `shrinkSlot(...)` | 41 | 9 | 3 次尝试上限；解析失败跳过 |
| `applyShrink(...)` | 8 | 2 | 只重建命中消息 |
| `keepLargerOriginalChars(...)` | 9 | 1 | 二次收缩保留首次 originalChars |
| `candidates(...)` | 31 | 10 | 跳过受保护/已清除/非信封 |
| `rebuild(...)` | 13 | 2 | 保留 metadata |
| `record Shrunk` / `Plan` / `ShrinkPlan` / `SlotRewrite` / `Slot` | 2–11 | 0 | 不可变载体，无需 Lombok |
| 私有构造器 | 2 | 0 | |

本文件仅删除 `C13`、`I6` 过程编号（3 处注释），无代码行为变化。

### 2.2 `context/TurnBudgetPlan.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| `Request.nextEstimate()` | 7 | 2 | 真值优先；prompt 真值不可用则退估算 |
| `Decision.triggered()` | 3 | 0 | |
| `Decision.failureCode()` | 4 | 1 | `WRAP_UP_IGNORED` → `TOOL_BUDGET_EXHAUSTED`，其余 `CONTEXT_OVERFLOW` |
| `plan(Request)` | 34 | 9 | 硬上限优先，其次 armed 上界、95 档、70 档 |
| `ratioOf(...)` | 4 | 0 | 分母最小 1 |
| 私有构造器 | 2 | 0 | |

仅清理 `工具轮内上下文预算批`、`C13`、`B1`、`N1` 过程叙述（5 处），判定顺序与返回值未改。

### 2.3 `exec/AiExecutorConfig.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| `aiRunExecutor(AiProperties)` | 22 | 0 | core=max=pool-size、queue=0、AbortPolicy、允许核心超时、优雅停机 |
| `aiStreamWatchdog()` | 7 | 0 | 2 平台守护线程 + TTL 包装 |
| `aiCancelPoll()` | 6 | 0 | 2 平台守护线程 + TTL 包装 |
| `aiSessionPurgeRetryScheduler()` | 8 | 0 | 1 平台守护线程；不包 TTL（见 §5） |
| `daemonThreadFactory(...)` | 7 | 0 | daemon=true |
| `configureScheduler(...)` | 9 | 0 | 回收/取消出队/关闭策略 |
| `aiResumeTrigger(AiProperties)` | 18 | 0 | 有界队列、AbortPolicy、优雅停机 |
| `aiTaskDecorator()` | 6 | 0 | MDC + 身份双装饰 |

改动：删除 `S4.2`/`DC-12`/`ADR-2`/`SP-02`/`T-02`/`T-04`/`T-01`/`T3-6a` 等过程编号；`java.util.concurrent.TimeUnit` 完全限定名改为 import；新增 `aiSessionPurgeRetryScheduler` 与 `configureScheduler` 的当前行为说明。**池容量、队列、拒绝策略、await 秒数、destroyMethod 均未改。**

### 2.4 `feedback/AiFeedback.java` / `AiFeedbackRepository.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| `AiFeedback` 显式方法 | 0 | 0 | `@Getter/@Setter/@ToString(onlyExplicitlyIncluded=true)`；无手写重复 |
| `findByMessageIdAndTenantIdAndUserId` | 1 | 0 | 单实体可返回 null，两个调用方均先判空 |
| `findTop100...` | 1 | 0 | 上限 100，带 tenant/user |

改动仅为删除 `R-163 T5`、`net-new`、`当前协议`、`租户任务 2 收尾组 / V11` 历史叙述。字段、列名、唯一约束、`@ToString.Include` 白名单、JPA 行为未变。`AiFeedback` 未直接作为 JSON 响应返回：`AiController.feedbackList()` 手工映射白名单键，故无需新增 `@JsonProperty`。

### 2.5 `feedback/ExcerptGuard.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| `isSensitive(String)` | 11 | 3 | 空/空白 → false；逐 pattern `find()` |
| 私有构造器 | 2 | 0 | |

改动：删除 `L-99` 裁定、已删除 DLP 管道等历史说明；类 Javadoc 改为共享凭据判定，明确覆盖 `AiController` 反馈归档与 `ResilientChatService` 日志正文脱敏两个当前消费者；`StringUtils.isEmpty` → `isBlank`。空白串在旧实现中也不会命中任何 pattern，故对外可见结果不变。

### 2.6 `form/DefinitionSelectionForm.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| 构造器 | 5 | 0 | |
| `setExportStartForm(...)` | 3 | 0 | 断开循环依赖 |
| `toolCallId(...)` | 6 | 1 | blank runId 拒绝 |
| `parkNavigateIfDue(...)` | 36 | 10 | 导航挂起与一次重试 |
| `resolveNavigation(...)` | 30 | 9 | 只看当前 settledBatch |
| `parkSelectDefinitionsIfDue(...)` | 30 | 12 | 提交值 → 保存 → 启动卡 |
| `submittedDefinitionCodes(...)` | 28 | 17 | 只认 OK 的 SELECT_DEFINITIONS |
| `wizardPage(...)` | 9 | 2 | 仅 EXPORT |
| `toJson(...)` | 8 | 1 | 失败不发半截参数 |
| `settledCreateTask(...)` | 15 | 7 | 成功且带真实 taskId |
| `failedFirstHostNavigation(...)` | 24 | 12 | 只认首发纯数字 id |
| `firstHostNavigationTaskId(...)` | 21 | 6 | 前缀/纯数字校验 |
| `hasOtherNavigateInBatch(...)` | 12 | 6 | |
| `parkIfDue(...)` | 22 | 6 | fail-safe 只 WARN |
| `argumentsIfDue(...)` | 25 | 8 | 任务号/页面/步骤/槽位/去重 |
| `hostSelectionFormHandled(...)` | 11 | 7 | |
| `selectionFormSettled(...)` | 13 | 6 | |
| `buildArguments(...)` | 44 | 9 | 目录可枚举才下发 |
| `normalizedDefaults(...)` | 9 | 3 | 显式空集保持空 |
| `label(...)` | 9 | 2 | 超长按选项上限截断 |
| `record NavigationDecision` | 2 | 0 | |

改动：删除未使用的 `BooleanUtils`、`RunContextRefresher` import；`TaskSteps` 完全限定名改为 import；`catch (Exception)` 收窄为 `catch (JsonProcessingException)`。表单 schema、问题码、快照与“未初始化 vs 明确清空”语义未改。

### 2.7 `form/ExportStartForm.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| 构造器 | 9 | 0 | |
| `toolCallId(...)` | 3 | 1 | 兼容 null runId 的既有拼接 |
| `parkIfDueAtExportResult(...)` 公开重载 | 3 | 0 | 非严格入口 |
| `parkIfDueAtExportResult(...)` 私有 | **29** | 11 | 整改前为 88 行跨度（非注释约 75 行），已拆分 |
| `isLaunchContextReady(...)` | 23 | 8 | 依赖/草稿失败/任务步骤 |
| `existingLaunchResult(...)` | 14 | 4 | 严格复用/冲突；非严格去重 |
| `prepareLaunch(...)` | 25 | 5 | 去重、预检、构造确认卡 |
| `handleDraftWriteFailure(...)` | 13 | 2 | 保存 blocked context |
| `exportArguments(...)` | 7 | 1 | 唯一 mapper 序列化 |
| `park(...)` | 8 | 2 | |
| `parkAfterSubmittedSelection(...)` | 48 | 12 | 保存选择后严格挂起 |
| `sameCodes(...)` | 6 | 1 | 集合等价 |
| `isHostLaunchPending(...)` | 3 | 0 | |
| `isHostLaunchApproved(...)` | 4 | 1 | 只认存储条目 APPROVED |
| `hostLaunchEntry(...)` | 31 | 16 | 精确 id/name/kind/taskId |
| `reusableHostLaunch(...)` | 12 | 5 | 未执行 + PENDING/APPROVED |
| `acceptableHostLaunchState(...)` | 11 | 5 | 非 OK/REJECTED/FAILED |
| `hasConflictingStartExport(...)` | 15 | 4 | 同 id 或同 taskId |
| `isExportReady(...)` | 9 | 4 | EXPORT + items + 步骤 |
| `hasContinuationIntent(...)` | 5 | 4 | create_task + openWizard |
| `hasStartExport(...)` | 13 | 5 | 缺 taskId 也视为冲突 |
| `hasJobConflict(...)` | 3 | 3 | 终态/在飞/缺依赖 |
| `confirm(...)` | 13 | 0 | |
| `enum ParkResult` | 4 | 0 | |

主要整改：
1. 将 88 行方法按“前置条件 / 已有卡 / 新卡准备 / 草稿异常”拆为 5 个私有方法，分支顺序与原实现逐一对应；严格模式的异常仍从 `try` 内抛出并被原 `catch (RuntimeException)` 记录后重抛。
2. 手写 `"{\"taskId\":\"" + taskId + "\"}"` 改为 `AiJsonUtils.OBJECT_MAPPER.writeValueAsString(Map.of("taskId", taskId))`；`AiJsonUtils` 的 Long 序列化口径为十进制字符串，输出仍为 `{"taskId":"42"}`。
3. 新增类/公开入口 Javadoc，说明严格与非严格入口差异。

### 2.8 `form/FormIssue.java` / `FormIssueCodes.java`

| 方法 | 行数 | 决策点 | 备注 |
| --- | --- | --- | --- |
| `FormIssue` 紧凑构造器 | 4 | 0 | key/message 默认空串 |
| `form(...)` | 3 | 0 | |
| `field(...)` | 3 | 0 | |
| `FormIssueCodes` 显式方法 | 0 | 0 | 44 个码常量 |

`FormIssue` 仅删除“与旧 schemaReasons/resultReasons 同源”的历史叙述；`@JsonProperty` 三个组件名未变。`FormIssueCodes` 复核无问题，未改。

## 3. 调用链复核

- `AiExecutorConfig` → `AiController`/`ConfirmGate`/`ResumeService`/`StreamWatchdog`/`SessionPurgeRetryRunner`/`KbSchedulerConfig`：池 bean 名称、类型、容量、队列、拒绝策略、destroyMethod 未变；`aiSessionPurgeRetryScheduler` 仍被 `SessionPurgeRetryRunner` 按 `@Qualifier` 注入。
- `DefinitionSelectionForm`/`ExportStartForm` → `ConfirmGate`/`SpToolCallingManager`/`ResumeService`：公开签名未变；严格/非严格返回语义经现有测试覆盖（见 §6）。
- `ExcerptGuard` → `AiController` 反馈归档与 `ResilientChatService` 日志正文脱敏：`isSensitive` 签名与返回语义未变；反馈写点测试通过，日志脱敏路径未单独执行。类注释已按 K3 `B06-K3-01` 修正为这两个当前消费者；发现 `ResilientChatService` 内 `{@link ExcerptGuard#sensitive(String)}` 为过期链接（实际方法 `isSensitive`），不在本批 10 文件范围，未改，列入 §8 后续。
- `ToolResultShrink`/`TurnBudgetPlan` → `SpToolCallingManager`：`Plan.shrunkIds()/savedTokens()`、`Decision.action()/reason()/failureCode()` 未变；`SpToolCallingManager` 调用点无需修改。
- 辅助核对文件：`SessionPurgeRetryRunner`（逐条台账恢复身份）、`ToolResultLimiter`/`GraphemeText`（截断边界）、`AiController` 反馈段、`HostForm`（表单挂起基类）。未逐行通读 `AiController`/`ConfirmGate`/`ResumeService` 全文，仅核对相关调用点（大文件，超出本批 10 文件）。

## 4. 规范维度核对

| 维度 | 结论 |
| --- | --- |
| 公共工具 | 判空继续用 `StringUtils/CollectionUtils/ObjectUtils/MapUtils`；无新增手写工具 |
| 完整空值 | 包装类型比较均先判空；`Long` 与 `long` 混用处均为已判空的数值比较；`ExcerptGuard` 补空白值语义 |
| 线程池 | 未新增/未改容量；无静态池、无 `new Thread`、无继承；调度器有界说明已写清 |
| record/Lombok | `ToolResultShrink`/`TurnBudgetPlan`/`FormIssue` 使用 record；`AiFeedback` 用 Lombok，无 `@Data/@Value`、无隐式 equals/hashCode |
| JSON | 唯一 mapper；`ExportStartForm` 手写 JSON 已收敛到 `AiJsonUtils`；`FormIssue` 显式 `@JsonProperty`；反馈响应仍手工白名单映射 |
| 死代码 | 删除未使用 import；`Plan.shrunkIds()` 等仍有消费者，未误删 |
| 废弃引用 | 10 文件无 `@Deprecated`、`printStackTrace`、通配/static import；无废弃 API |
| 简洁注释 | 删除 C13/B1/I6/T-0x/ADR/SP-02/R-163/L-99/V11 等过程编号与历史叙述；保留停机预算、并发边界等非显然约束 |

## 5. Brief 专项评估

1. **`aiSessionPurgeRetryScheduler` 是否补 `TtlExecutors`**：评估为**不需要**。`SessionPurgeRetryRunner` 在每条候选执行前用 `RequestContextUtils.useContext(pending.identity())` 按持久化台账恢复身份，不依赖调度提交线程的 ThreadLocal；包装不会增加正确性，反而会捕获 Registration 时刻的无关上下文。已在方法 Javadoc 写明理由，线程数/停机不变。
2. **`configureScheduler` 无界队列**：`DelayedWorkQueue` 本身无界，但生产侧只有“每轮 1 个看门狗节拍 + 1 个取消轮询 + 1 个销毁重试周期任务”，轮数上限为挂起池容量，且 `setRemoveOnCancelPolicy(true)` 保证取消任务出队。已在方法 Javadoc 写明，不改成无界线程。
3. **`ToolResultShrink` 字素截断**：评估结论为**本文件无独立截断实现**，实际裁剪在共享 `ToolResultLimiter.cutChars`；该方法已避免切断 UTF-16 代理对，但未使用 `GraphemeText`，仍可能切断组合字符/ZWJ 字素簇。该文件不在 B06 的 10 文件清单内，按“不越界”未修改；列入 §8 后续批次。`ToolResultShrink` 的预算计算、`originalChars` 保留与幂等性未改。
4. **`ExportStartForm` 组合判空/空集语义**：逐方法确认 `taskId==null`、`taskService/preflight==null`、`history==null`、`defCodes` 空集合、`context.getExtra()` 缺省等路径；`CollectionUtils.isEmpty(defCodes)` 仍表示“提交空选择不保存、不挂起”，未把显式空集改成默认全选；空集语义未变。

## 6. 实际验证（真实执行）

环境：Windows，Git Bash；JDK 21.0.12；IDEA 自带 Maven：`<IDEA_MAVEN>`；离线 `-o`，`-s maven-settings.xml`。

### 6.1 编译

命令（worktree/backend）：

```bash
mvn -o -q -s maven-settings.xml -DskipTests test-compile
```

- 第一次执行失败：`ExportStartForm` 使用 `Optional` 但未 import（编译错误 2 处）。
- 通过 Edit 增加 `java.util.Optional` import 后重跑：**退出码 0，test-compile 通过**，覆盖 main + test 源码。
- 本轮只执行 `test-compile`，未执行 `package`/`install`。

### 6.2 单方法测试（每次只选一个方法）

命令模板：

```bash
mvn -o -q -s maven-settings.xml -Dtest='<Class>#<method>' test
```

| # | 测试方法 | 结果 |
| --- | --- | --- |
| 1 | `ExportStartFormTest#hostParksEmptyFilterFormWithoutCallingLegacyConditions` | PASS |
| 2 | `ExportStartFormTest#submittedSelectionSavesSubmittedCodesNotContextSlots` | PASS |
| 3 | `ExportStartFormTest#draftWriteFailurePersistsBlockedContextAndPreventsCard` | PASS |
| 4 | `ExportStartFormTest#strictRejectsHostCardForAnotherTask` | PASS |
| 5 | `ExportStartFormTest#retryAfterSuccessfulParkReturnsParkedWithoutSavingAgain` | PASS |
| 6 | `ExportStartFormTest#emptySubmittedSelectionDoesNotSaveOrPark` | PASS |
| 7 | `ExportStartFormTest#postSaveParkFailurePropagatesAndRetryDoesNotSaveTwice` | PASS |
| 8 | `AiExecutorConfigTest#purgeSchedulerUsesDedicatedDaemonThreadWithCancellationPolicies` | PASS |
| 9 | `AiExecutorConfigTest#watchdogPoolsUseDedicatedDaemonThreadsAndCancellationPolicies` | PASS |
| 10 | `SchedulerInjectionContextTest#contextResolvesDedicatedPurgeAndKbSchedulers` | PASS |
| 11 | `ToolResultShrinkTest#shrinksTheNewestUnprotectedResultAndKeepsPairing` | PASS |
| 12 | `ToolResultShrinkTest#reShrinkKeepsTheFirstOriginalCharsInsteadOfRewritingToTheCurrentLength` | PASS |
| 13 | `TurnBudgetPlanTest#armedWrapUpThatIsIgnoredStopsAtTheCap` | PASS |
| 14 | `DefinitionSelectionFormTest#parksFlatMultiSelectFormAfterCreatingAndNavigatingToTheNewTask` | PASS |
| 15 | `AiControllerFeedbackTest#excerptContainingASecretIsStoredAsRedactedPlaceholder` | PASS |

说明：每个命令只指定一个方法，未使用整类、逗号列表、循环或批量。测试输出中的 WARN/异常栈为被测代码按既有路径记录的日志，命令退出码均为 0。

### 6.3 静态/差异检查

| 检查 | 命令 | 结果 |
| --- | --- | --- |
| 空白错误 | `git diff --check` | 退出 0 |
| 变更范围 | `git status --short` / `git diff --stat` | 仅 9 个生产文件；177+/124- |
| 未使用 import | 编译覆盖 + 人工核对 | 已删除 `BooleanUtils`/`RunContextRefresher`；无新增未用 import |
| 废弃/通配/static import | 人工逐文件检索 | 10 文件 0 命中 |
| 方法规模 | 人工逐方法计数 | 整改后全部 ≤50 行、决策点 ≤20；`ExportStartForm` 原 88 行方法已拆分 |

## 7. 行为缺陷 RED→GREEN 说明

本批**未发现需要改变行为的缺陷**：

- `ExcerptGuard.isBlank` 对空白串的返回值与 `isEmpty` 相同（旧实现也不会命中任何 pattern），不构成行为变化。
- `ExportStartForm` 手写 JSON → `AiJsonUtils` 输出字节一致（Long 统一十进制字符串）。
- `ExportStartForm` 方法拆分保持分支顺序、返回枚举与异常路径不变。
- 其余为注释/import/FQN/异常类型收窄，语义等价。

因此没有新增 RED 测试；改动由 §6.2 的现有单方法测试回归覆盖。若审查要求为上述等价改动补“先失败”用例，需另立测试任务。

## 8. NOT_RUN 与后续

**NOT_RUN**：

- 未运行整类、整测试套件、前端测试、E2E、真实模型、Redis/H2 启动与日志验收。
- 未运行 Checkstyle/PMD/IDEA Inspect Code（brief 要求静态工具仅在授权时执行）。
- 未运行 IDEA Reformat Code（本批只允许 Read+Edit；`ToolResultShrink`/`TurnBudgetPlan`/`AiExecutorConfig`/`ExcerptGuard`/`FormIssue` 的 Tab 缩进仍在，格式化需单独授权）。
- 未新增/修改测试文件；`ExcerptGuard` 无独立测试类，反馈写点路径由 `AiControllerFeedbackTest` 单方法间接覆盖，`ResilientChatService` 日志脱敏路径未单独执行。
- 未更新 `docs/delivery/development-standards-review.json`（本批未提交；提交前由主控按 AGENTS.md 追加记录并复核指纹）。
- 未验证 Windows 杀毒锁、容器停机宽限期实际值、跨实例调度。

**后续建议（超出 B06 10 文件，未改）**：

1. `ToolResultLimiter.cutChars` 改用 `GraphemeText.precedingBoundary`，补齐 §7 字素边界；影响模型侧与帧侧共享截断，需其所属批次统一评估。
2. `ResilientChatService:6436` 的 `{@link ExcerptGuard#sensitive(String)}` 应改为 `#isSensitive(String)`；同文件还有批次编号注释，建议其所属批次清理。
3. `ToolResultShrink`/`TurnBudgetPlan`/`AiExecutorConfig`/`ExcerptGuard`/`FormIssue` 的 Tab 缩进按格式化授权单独处理，避免本批产生整文件空白噪声。
4. 提交前补 standards 记录；`ExportStartForm` 的 `Map.of("taskId", taskId)` 输出依赖 `AiJsonUtils` 的 Long 字符串口径，后续若修改 Jackson 基线必须同步回归本路径。

## 9. 交付产物

- 本报告：`results/ai-B06-impl.md`
- 完整 diff：`diff/ai-B06.diff`
- diff stat：`diff/ai-B06.stat`
