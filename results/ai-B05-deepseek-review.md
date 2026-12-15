# B05 独立复审（DeepSeek，非施工者）

- 复审对象：worktree `<REPO_ROOT>/.worktrees/std-ai-b05`，分支 `standards/ai-b05`，HEAD `0e4109d1`
- Brief：`.superpowers/sdd/full-standards-audit/briefs/backend-ai/B05.md`
- 施工报告：`.superpowers/sdd/full-standards-audit/results/ai-B05-impl.md`
- Diff：`diff/ai-B05.diff` / `diff/ai-B05.stat`（与 worktree 实时 `git diff` 逐字节一致）
- 复审方式：只读静态复核；未修改源码，未运行 Maven/测试/构建，未派子 agent；仅写本报告。
- 复审时间：2026-12-07（第 1 轮 Null 性注解返修后复核）

## 结论

**最终结论：APPROVED（静态代码与证据；真实 Redis/Cluster 仍 NOT_RUN）**

- 上一轮唯一阻断项已修复：`RedisContextStateStore` 已无 `lombok.NonNull`，`PendingCompaction` 两个组件改为 Spring `@NonNull`，并在 compact 构造器用 `Objects.requireNonNull` 逐组件显式 fail-fast；未改 `@JsonProperty` 名称、Redis key、TTL、CAS/Lua 或 ledger/event 上限。
- 新增 `RunStoreContextEventsTest#pendingCompactionRejectsNullComponentsBeforeRedis`（`:89-96`）经公共 `commitCompaction` 同时拒绝 null `ledgerEvents` 与 null `event`，断言在触达 Redis 前抛 NPE 且文案为新的显式拒绝；施工报告记录 RED → GREEN，正常路径单方法 `eventsReadBackParsesStoredJsonWithTheBoundedWindow`（`:74-86`）复跑报告为 1 个测试、0 失败。
- 其余已批准 hunk 与上一轮一致：除 `RedisContextStateStore` 的 import/构造器 hunk 和新增 `RunStoreContextEventsTest` 外，9 个生产文件与 2 个既有测试 hunk 逐字节未变；`SystemMessages`、`ContextSummaryClient`、`RollingSummarizer`、MemoryWindow 裁剪/状态/TTL/CAS 路径未发现回归。
- 真实 Redis/Redis Cluster、真实模型摘要/超时中断、Spring 容器真实停机、服务启动/E2E 仍 **NOT_RUN**；本报告不把静态审查或单方法测试写成真实运行通过。

---

## 1. Diff 与工作区一致性

- `git status --short`：13 个 `M`（10 生产 + 3 测试），无其他源码/配置改动。
- worktree 实时 `git diff` 与 `diff/ai-B05.diff` 逐字节一致；`diff/ai-B05.stat` 的 13 文件、86 增 / 25 删与实时统计一致。
- 与上一轮 12 文件 diff 对比：仅 `RedisContextStateStore` 的 import/`PendingCompaction` 构造器 hunk 变化，并新增 `RunStoreContextEventsTest` 的 null 拒绝测试；其余 9 个生产文件和 2 个既有测试 hunk 逐字节未变。
- 未改 `pom.xml`、lock、`AiJsonUtils`/`ObjectMapperCustomizers`/Jackson 基线。

---

## 2. Null 性注解最终核对（原阻断项已解除）

### 2.1 注解与 fail-fast

| 位置 | 最终内容 |
| --- | --- |
| `backend/src/main/java/com/example/configmgr/ai/context/RedisContextStateStore.java:22` | `import org.springframework.lang.NonNull;` |
| `RedisContextStateStore.java:294-296` | `PendingCompaction` record 组件 `ledgerEvents`/`event` 仍标 Spring `@NonNull`，`@JsonProperty` 名称未变 |
| `RedisContextStateStore.java:299` | `ledgerEvents = List.copyOf(Objects.requireNonNull(ledgerEvents, "ledgerEvents must not be null"));` |
| `RedisContextStateStore.java:300` | `event = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(event, "event must not be null")));` |

- `RedisContextStateStore` 已无 `import lombok.NonNull`，也无其他 Lombok/JetBrains/JSpecify/SpotBugs Null 性注解；Spring 注解是唯一 Null 性声明。
- fail-fast 语义：两个组件在 compact 构造器显式 `Objects.requireNonNull`，null `ledgerEvents`/`event` 仍在构造阶段抛 NPE；没有改成 `null -> 空列表/空 Map`，与旧 Lombok 行为一致（仅 NPE 文案由 Lombok 版本变为显式文案）。
- 其余 9 个生产文件和 3 个测试文件未发现 Null 性注解；新测试也没有引入非 Spring 注解。

### 2.2 JSON/key/TTL/CAS 不变量

- `@JsonProperty` 名称仍为 `compactionId`/`ledgerEvents`/`event`，record 组件顺序未变。
- `RedisContextStateStore` 的 `ai:ctx:` / ledger / events key 拼接、`ttlMillis()`、`CAS_WRITE` Lua、`COMPLETE_COMPACTION`、ledger 20/event 200 上限均未在本次返修中改动。
- `commitCompaction` 的 0=CONFLICT / 1=APPLIED / 2=ALREADY_APPLIED 分支与 `pendingCompaction` 重放路径未变。

---

## 3. 10 个生产文件 hunk 复核（其余已批准 hunk 未变）

- `CompactionFuse.java`、`ContextTrigger.java`、`ConversationTurns.java`、`HardTrim.java`、`ToolResultClearing.java`：仅类头/方法注释去批次标签，逻辑未动。
- `ContextSummaryClient.java`：`ExecutionException` 的 `Error` 原样重抛（`:199-208`），普通 `Exception`/超时/中断/池拒绝路径不变；`close()`（`:255-273`）仍为满 2 秒等待后取消，`SHUTDOWN_WAIT_SECONDS=2L`（`:114`），Javadoc 明确 Guava 半程语义差异；无第二模型调用路径。
- `MemoryWindow.java`：仅 `IntPredicate`/`ToIntFunction` import 调整（`:14-15`），裁剪逻辑未变。
- `RedisContextStateStore.java`：除 §2.1 的 Null 性修复外，`readEvents` 采样 WARN（`:353-359`）与 `touchQuietly` 采样 WARN（`:381-388`）与上一轮一致；日志只带 `sessionId`、不带完整内部 key，异常对象保留；Redis 读写路径未改。
- `RollingSummarizer.java`：摘要异常采样 WARN（`:247-252`），仍返回历史不变的失败结果；摘要提示词/分块/合并/空产物失败逻辑未变。
- `SystemMessages.java`：`body(null)` 返回空表（`:56-62`），`reattach(system, null)` 按空 body 处理（`:67-76`）；非空历史同引用/子列表视图/顺序不变。
- `ToolResultClearing.java`：仅注释变化；不原地修改入参、pin/HITL/活跃 run 保护逻辑未变。
- 与上一轮 diff 逐字节对比，除 `RedisContextStateStore` import/构造器和新增测试外，无其他 hunk 变化。

---

## 4. 测试证据

### 4.1 8 个单方法

施工报告 §3 列出 8 个单方法（3 个新增 + 5 个既有）：

| 测试方法 | 位置 | 证据 |
| --- | --- | --- |
| `SystemPrefixPreservationTest#missingHistoryProducesAnEmptyBodyInsteadOfNull` | `SystemPrefixPreservationTest.java:103` | 新增；RED→GREEN 叙述与旧 `body(null)` 返回 null 一致；最终报告被后续单方法覆盖 |
| `ContextSummaryClientTest#fatalErrorFromModelCallIsRethrownAsIs` | `ContextSummaryClientTest.java:664` | 新增；RED→GREEN 叙述与旧 `Error` 被包装一致；最终报告被后续单方法覆盖 |
| `RunStoreContextEventsTest#pendingCompactionRejectsNullComponentsBeforeRedis` | `RunStoreContextEventsTest.java:89-96` | 新增；RED（Lombok 文案）→GREEN（显式文案）；最终报告被正常路径覆盖 |
| `ContextSummaryClientTest#summaryOutputMustBeClosedInsideConversationSummary` | `:603` | 最终 surefire：1 test, 0 failures, 0 errors |
| `SystemPrefixPreservationTest#memoryWindowKeepsSystemAtTheFrontWhenTurnsAreDropped` | `:48` | 最终 surefire：1 test, 0 failures, 0 errors |
| `RollingSummarizerTest#summaryFailureLeavesHistoryUntouched` | `RollingSummarizerTest.java:282` | 最终 surefire：1 test, 0 failures, 0 errors |
| `MemoryWindowTest#tokenBudgetDropsTheOldestTurnsUntilUnderBudget` | `MemoryWindowTest.java:137` | 最终 surefire：1 test, 0 failures, 0 errors |
| `RunStoreContextEventsTest#eventsReadBackParsesStoredJsonWithTheBoundedWindow` | `RunStoreContextEventsTest.java:74-86` | 最终 surefire（18:21）：1 test, 0 failures, 0 errors |

- 最终 `backend/target/surefire-reports` 保留 5 个 `TEST-*.xml`/`.txt`，每份 `tests="1"`，testcase 名与上表后 5 个方法一致；未发现整类/逗号列表运行证据。
- 3 个新增方法的报告被后续单方法运行覆盖（surefire 覆盖写）；`RunStoreContextEventsTest` 的 18:16/18:18/18:20 dumpstream 与 18:21 正常路径报告，支持“null 测试 RED→GREEN + 正常路径”三次单方法运行。施工报告的 RED 失败文本与测试断言/生产 diff 一致：
  - `body(null)` 旧实现返回 null → `AssertionError: Expecting actual not to be null`；
  - fatal `Error` 旧实现被包装为 `CodedIllegalStateException`；
  - null `ledgerEvents` 旧 Lombok 文案为 `ledgerEvents is marked non-null but is null`，新测试期望 `ledgerEvents must not be null`，故 RED 失败、返修后 GREEN。
- 本复审未重跑测试；证据以现有 surefire 报告、dumpstream 与施工报告命令/断言为准。

### 4.2 真实运行边界

- 真实 Redis/Redis Cluster：`commitCompaction` 的 `pendingCompaction` 重放、CAS 冲突、TTL/PEXPIRE、跨实例路径 **NOT_RUN**。
- 真实模型摘要调用、真实 HTTP 超时/中断收口、Spring 容器关闭真实销毁回调：**NOT_RUN**。
- 后端/前端启动、启动日志、健康检查、真实 SSE、真实表单/摘要端到端：**NOT_RUN**。
- 全量测试、`mvn test/verify`、压测、E2E、IDEA Reformat/Inspect、Checkstyle/PMD、pre-commit：**NOT_RUN**。
- 未把静态审查、单方法测试或上述 `NOT_RUN` 写成真实运行通过。

---

## 5. 非阻断观察

- `RedisContextStateStore.readEvents` 的失败文案仍写 `"returning empty events"`，但解析失败前 `out` 可能已累积部分事件并原样返回（非本批引入）；异常仍以采样 WARN 记录，错误可观测，但文案与实际“可能部分返回”不完全一致。建议后续改为 `partial` 或按契约清空 `out`，不影响本次批准。
- 3 个新增方法的最终 surefire 报告被后续单方法运行覆盖；如果验收要求每个方法都有独立留存产物，建议保留单次命令日志。当前证据已足以核对 RED/GREEN 与正常路径。
- 多数 context 文件沿用既有 Tab 缩进；本批未做整文件 Reformat，测试代码不适用生产格式门禁，IDEA Reformat/Inspect 仍 `NOT_RUN`。

---

## 6. 最终结论

**APPROVED（静态代码与证据；真实 Redis/Cluster 仍 NOT_RUN）**。

`RedisContextStateStore` 已符合 Null 性注解新规：仅 Spring `@NonNull`，`PendingCompaction` 两个组件显式 `Objects.requireNonNull` 保持 fail-fast；`@JsonProperty`/key/TTL/CAS/Lua/上限未变。新增 null 拒绝测试的 RED→GREEN 与正常路径单方法证据真实可核，其他已批准 hunk 与上一轮逐字节一致；未发现需要继续返修的生产代码缺陷。真实 Redis/Cluster、真实模型与停机验证仍按 `NOT_RUN` 保留。
