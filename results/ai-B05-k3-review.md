# ai-B05 K3.1 Pro 独立终审

## 结论

**APPROVED**（静态代码与现存证据范围内，无生产代码阻断项）。

已独立逐 hunk 核对 10 个生产文件和 3 个直接测试文件，并按 brief 逐方法读完 10 个生产文件全文。`SystemMessages` 空入参、`ContextSummaryClient` 致命 `Error` 与 2 秒关闭、三处日志采样、`RedisContextStateStore` 的 Spring Null 注解与显式 fail-fast 均符合要求；JSON、Redis key、TTL、CAS/Lua、事件裁剪和消息裁剪正常路径未被改写。

本结论不是本终审运行测试、真实 Redis/Cluster、真实模型或真实停机验证的结论。上述动态场景按施工证据及本终审边界分别列明，真实环境项目均为 **NOT_RUN**。

## 1. 材料、范围与方法

- 已读主仓 `AGENTS.md`、完整 `docs/delivery/development-standards.md`。
- 已读 `.superpowers/sdd/full-standards-audit/briefs/backend-ai/B05.md`、主仓根 `results/ai-B05-impl.md`、主仓根 `results/ai-B05-deepseek-review.md` 和 `.superpowers/sdd/full-standards-audit/diff/ai-B05.diff`。另核对 `.superpowers/sdd` 下的施工报告副本，内容一致。
- worktree 为 `.worktrees/std-ai-b05`。实时 `git diff` 与保存 diff 内容一致；`git status --short` 仅显示 10 个生产文件和 3 个测试文件，统计为 **13 files changed, 86 insertions, 25 deletions**。
- `git diff --check` 退出码为 0。
- 本次只读使用源码阅读、Git diff/status、Surefire 产物阅读和 `javap -c -p` 反汇编；未运行测试、Maven、编译、构建、服务或任何真实 Redis/模型调用。

以下源码路径均相对于 `.worktrees/std-ai-b05`。

## 2. 逐文件、逐 hunk 核对

| 文件 | 实际 hunk 与结论 |
| --- | --- |
| `CompactionFuse.java` | 仅删除类注中的专项批次标记；三态、冷却和失败计数逻辑未动。 |
| `ContextSummaryClient.java` | 4 个 hunk：两处注释清理、`ExecutionException` 的 `Error` 传播、关闭方法 Guava 语义说明；其余摘要与关闭逻辑未动。 |
| `ContextTrigger.java` | 仅类注去批次标记；阈值、预留、滞回及兼容别名未动。 |
| `ConversationTurns.java` | 仅类注去批次标记；Turn 切分与 pin 规则未动。 |
| `HardTrim.java` | 仅类注去批次标记；L3 整轮裁剪与保护逻辑未动。 |
| `MemoryWindow.java` | 仅新增 `IntPredicate`/`ToIntFunction` import 并替换完全限定名；裁剪逻辑未动。 |
| `RedisContextStateStore.java` | import、Null 性返修、两处日志 hunk 均已核；Lua、key、TTL、CAS、JSON 和上限未动。 |
| `RollingSummarizer.java` | import/logger、两处类注和摘要异常采样 WARN；提示词、分块、合并及失败返回未动。 |
| `SystemMessages.java` | `ObjectUtils` import、`body`/`reattach` 空值修复及注释修正；正常引用与子列表语义保持。 |
| `ToolResultClearing.java` | 两处注释清理；不原地修改入参、pin/HITL/活跃 run 保护及重建逻辑未动。 |
| `ContextSummaryClientTest.java` | 只新增 fatal `AssertionError` 原样传播测试，finally 关闭 client；未降低既有断言。 |
| `SystemPrefixPreservationTest.java` | 只新增 `body(null)` 与 `reattach(null, null)` 空列表断言。 |
| `RunStoreContextEventsTest.java` | 只新增两个 `PendingCompaction` null 组件拒绝断言及所需 import；既有 JSON 读回测试未改。 |

未发现新增依赖、第二套 JSON mapper、第二模型调用路径、数据库访问、场景特判或越界文件。

## 3. 重点行为复核

### 3.1 `SystemMessages` 空入参与正常路径

- `SystemMessages.java:35-43`：`leadingCount(null)` 返回 0；空列表自然得到 0。
- `:49-51`：`leading(null)` 返回 `List.of()`；非 null 输入仍返回开头系统段的 `subList` 视图。
- `:56-62`：`body(null)` 在 `count == 0` 时经 `ObjectUtils.defaultIfNull` 返回空列表，不再返回 null。
- 对非 null 且没有系统段的输入，`defaultIfNull` 返回原对象，保持“未改动即同引用”；空但非 null 列表也保持原引用。存在系统段时仍返回原来的 body 子列表视图。
- `:67-76`：`reattach` 先把 null body 归一为 `List.of()`；空/ null system 返回安全 body，非空 system 使用安全 body 计算容量并复制，避免 `addAll(null)`。
- 对正常非空 body，system 为空时仍返回 body 原引用；system 非空时仍按 system→body 原顺序复制。没有引入正文变化或重排。
- 注释将“不可变视图”改为“只读子列表视图”，比旧描述准确；代码没有声称创建不可变副本。

### 3.2 `ContextSummaryClient` 致命 Error、普通异常与 2 秒关闭

- `ContextSummaryClient.java:171-214` 的提交、超时、取消、中断和池拒绝路径保持原结构。
- `:199-208` 在 `ExecutionException` 中先保持 `Exception` 原样抛出，再对 `cause instanceof Error` 原样抛出；只有其他未知 Throwable 才构造 `AI_SUMMARY_UNAVAILABLE`。
- 新兜底消息固定为 `"summary request failed"`，不再拼接 cause 文本；原 cause 仍作为 Throwable 保存，因果链未丢。
- `RollingSummarizer.java:243-252` 只捕获 `InterruptedException` 和 `Exception`，不会把重新抛出的 `Error` 再吞成 `summary_failed`。因此 fatal Error 能穿过摘要编排，而不是被包装成可重试业务失败。
- `ContextSummaryClient.java:114` 固定 `SHUTDOWN_WAIT_SECONDS=2L`；`:255-273` 先 `shutdown()`，再以 2 秒调用 `awaitTermination`，仅在超时或关闭线程中断时进入取消流程。
- `:265-271` 中断路径在 finally 中恢复调用线程中断标记；`:275-284` 使用 `shutdownNow()` 中断活动任务、取消队列中的 Future，并记录 queued/active/terminated 真实摘要。
- `:248-254` 新 Javadoc 准确说明不改用 Guava 的原因：Guava 工具在等待预算过半时取消，而这里明确等满 2 秒再取消。没有虚假声称公共库无能力，也没有为复用库改变项目等待语义。
- 既有测试源码中存在 2 秒等待、超时取消、队列取消、幂等和中断恢复用例；但本批最终保留的 Surefire testcase 不是这些 close 方法，本终审也未运行它们，故不写成关闭测试本次通过。Spring 容器真实销毁回调仍为 NOT_RUN。

### 3.3 日志采样、错误可见性与 key 泄露

- `RollingSummarizer.java:247-252`：摘要异常时按 `context-summary-failed` 采样 WARN，异常对象为最后参数；随后仍返回原来的 `changed=false`、`reason=summary_failed` 和历史同引用结果。采样不改变失败结局，也不把失败包装成成功。
- `RedisContextStateStore.java:355-360`：事件读取/解析异常按 `context-history-read` 采样 WARN，只显式记录 `sessionId`，不再输出包含租户/用户段的完整 Redis key；原读取/降级返回流程未改。
- `:379-388`：TTL touch 失败仍不阻断本次读取，但新增 `context-ttl-touch` 采样 WARN 和 Throwable，避免续期失败完全无声；没有输出 key。
- `LogSampling.java:20-22` 只决定是否写重复诊断日志，不修改调用方控制流、异常、返回值或状态。三处采样类别固定且有界，符合“可采样但不能改变真实业务结局”的边界。
- 三处日志均为英文技术消息，异常对象保留；固定消息没有 API key、上游响应体或完整内部 Redis key。

**既有非阻断观察**：`RedisContextStateStore.java:357` 的 `"returning empty events"` 在解析中途失败时不够精确，因为 `out` 可能已有部分元素，`:360` 会返回这些元素。旧代码同样有“treating as empty”与部分返回并存的问题，本批未扩大该行为；为保持 brief 的正常读取语义，本批不强制返修，但后续可将文案改为 `partial or empty events`，使诊断更精确。

### 3.4 `RedisContextStateStore` 仅 Spring `@NonNull` 且显式 fail-fast

- `RedisContextStateStore.java:22` 唯一 Null 性注解 import 为 `org.springframework.lang.NonNull`；没有 `lombok.NonNull`。
- `:294-296` 的 `PendingCompaction` record 组件顺序及 `@JsonProperty("compactionId"/"ledgerEvents"/"event")` 未变；`ledgerEvents` 与 `event` 均标 Spring `@NonNull`。
- `:298-301` 对 `ledgerEvents` 先 `Objects.requireNonNull` 再 `List.copyOf`，对 `event` 先 `Objects.requireNonNull` 再复制为不可变 Map；没有 null→空列表/空 Map 的新兜底。
- `commitCompaction` 在 `:229-245` 的第一步即构造 `PendingCompaction`，早于 `writeState` 和任何 Redis 操作，因此两个 null 组件均在触达 Redis 前被拒绝。
- 主仓旧 class 的只读反汇编确认：Lombok 在 record 原三元表达式之前分别抛出 `ledgerEvents is marked non-null but is null` 和 `event is marked non-null but is null`，旧 `List.of()/Map.of()` 分支对 null 引用不可达。
- worktree 新 class 的反汇编确认：两组件分别执行 `Objects.requireNonNull`，再进入 `List.copyOf` 或 Map 复制；无 `List.of()/Map.of()` null 分支。故本次保持的是原有 fail-fast，而非把空列表契约改成 NPE。
- 非空正常输入的 List 不可变副本、Map 可变副本加不可变包装语义不变；NPE message 文案变化是直接测试明确锁定的新显式文案。

## 4. JSON、key、TTL、CAS 与裁剪不变量

### 4.1 Redis/JSON

- `RedisContextStateStore.java:38-42` 的 `ai:ctx:`、ledger、events 前缀及 20/200 上限未改。
- `:44-140` 的 `CAS_WRITE`、`RECORD_TURN`、`RECORD_FUSE_FAILURE`、`APPEND_LEDGER`、`APPEND_EVENT`、`COMPLETE_COMPACTION` Lua 全部未改。
- `:189-245` 的 version 写入、0=CONFLICT、1=APPLIED、2=ALREADY_APPLIED 和 pending 重放分支未改。
- `:272-287` 仍只使用 `AiJsonUtils.OBJECT_MAPPER` 序列化/反序列化 pending；没有新 mapper 或派生实例。
- `:305-328` 的 ledger/event 写入仍带固定上限和 TTL；`:375-376` 的 `ttlMillis()` 仍来自 `getEffectiveSessionTtl()`。
- 本批改变的是 Null 注解/构造校验和日志，不改变 Redis key、同槽范围、TTL 值、CAS 原子性、去重、LTRIM 或 JSON 字段。

### 4.2 摘要与消息裁剪

- `MemoryWindow.java:157-206` 的 token/条数双预算、摘要固定、SYSTEM 复位和 stillOverBudget 计算未改；`:234-262` 仅 import 化简，整轮淘汰算法不变。
- `HardTrim.java:65-93` 仍只裁连续可裁前缀并保护 SYSTEM、摘要和 pin 段。
- `ConversationTurns.java:47-140` 的 Turn 边界、活跃 run 和 HITL 保护未改。
- `ToolResultClearing.java:105-181` 仍先规划替换再生成新列表；`:213-225` 复制 responses 并保留 metadata，不原地修改入参消息。
- `RollingSummarizer.java:216-253` 除采样日志外，原历史失败返回、请求计数和中断恢复不变；`:256-501` 的分块、递归合并、全部段拼接、定界中和与投影未改。
- `ContextSummaryClient.java:135-167` 仍只使用本轮 runtime，禁用工具，空响应/空白文本/finishReason=length 均失败；没有新增独立模型分支。

## 5. 直接测试与 RED/GREEN 逐单证据

### 5.1 测试源码与最终可直接核验的 GREEN

施工报告列出 3 个新增方法和 5 个既有回归方法。测试源码均存在，断言与目标缺陷一致，没有改成宽松断言。

现存 5 份最终 `TEST-*.xml` 和对应 `.txt` 均为 **tests=1、failures=0、errors=0**，testcase 名分别为：

1. `ContextSummaryClientTest#summaryOutputMustBeClosedInsideConversationSummary`
2. `SystemPrefixPreservationTest#memoryWindowKeepsSystemAtTheFrontWhenTurnsAreDropped`
3. `RollingSummarizerTest#summaryFailureLeavesHistoryUntouched`
4. `MemoryWindowTest#tokenBudgetDropsTheOldestTurnsUntilUnderBudget`
5. `RunStoreContextEventsTest#eventsReadBackParsesStoredJsonWithTheBoundedWindow`

这些最终产物直接证明对应 5 次最终执行为单方法且成功，不是整类报告。本终审未重跑。

### 5.2 三个新增方法的 RED→GREEN 与覆盖写边界

- `SystemPrefixPreservationTest#missingHistoryProducesAnEmptyBodyInsteadOfNull`：旧 `body(null)` 直接返回 null，和施工报告的 RED“Expecting actual not to be null”一致；新实现满足空列表断言。
- `ContextSummaryClientTest#fatalErrorFromModelCallIsRethrownAsIs`：旧代码将 `AssertionError` 包装为 `CodedIllegalStateException`，与 RED 叙述一致；新代码和测试要求原样 `AssertionError("fatal")` 一致。
- `RunStoreContextEventsTest#pendingCompactionRejectsNullComponentsBeforeRedis`：旧 class 已独立反汇编确认 Lombok NPE 文案；新测试期待 `ledgerEvents/event must not be null`，所以旧实现会按报告所述 RED，新显式校验满足 GREEN。
- Surefire 对同类后续单方法运行会覆盖前次 XML/TXT；三个新增方法的最终单次报告未保留。当前目录有多个时间连续 dumpstream，其中 RunStore 的 18:16、18:18、18:20 三次启动与“RED→GREEN→正常路径”序列相容。
- dumpstream 只含启动时间/类路径警告，不含测试方法名或通过结果；本终审也未找到独立保存的 Maven 命令日志或 RED XML。因此，dumpstream能证明独立启动，不能单独还原每次指定方法和结局。

**准确结论**：施工报告的逐单 RED/GREEN 叙述与旧源码、旧字节码、新断言及现存启动序列一致，未发现伪造或批量执行证据；5 个既有 GREEN 有最终单方法报告直接支持。3 个新增方法的 RED/GREEN 原始逐次结果未全部留存，其完整过程仍以施工报告为证据，不能表述为“本终审从独立日志逐步重放了全部 RED/GREEN”。

## 6. NOT_RUN 与批准边界

- 本终审未运行任何测试、编译、构建、Maven、IDEA Reformat/Inspect、Checkstyle/PMD 或提交门禁。
- 施工报告的 `test-compile` exit 0 是施工证据；本终审未重跑，只额外确认新旧 `PendingCompaction` class 与相应源码语义一致。
- 真实 Redis、Redis Cluster、真实 TTL/PEXPIRE、CAS 冲突、pending 重放、跨实例与真实 key 检查：**NOT_RUN**。
- 真实模型摘要、真实 HTTP 超时/中断收口：**NOT_RUN**。
- Spring 容器真实停机、真实销毁回调：**NOT_RUN**。
- 全量测试、服务启动/E2E、真实 SSE：**NOT_RUN**。
- 本终审未修改生产或测试代码，唯一写入物为本报告。

综上，当前 10 个生产文件及直接测试未发现需要返修的缺陷；证据覆盖范围和未执行项可以如实区分。**APPROVED**。
