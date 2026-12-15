# SCAN/purge 键发现根治后端独立审查报告

## 身份自证与审查边界

```json
{"agentId":"agent-405","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-405","usageModel":"DeepSeek/deepseek-flash","usageTime":1797328063771}
```

- 实际审查仓库：`<REPO_ROOT>`
- 审查输入：`remediation-scan-fix-report.md`、`remediation-scan-fix-plan.md`、`remediation-scan-fix-k3-review.md`、`remediation-scan-ds-review.md`、当前工作树源码与测试、日志 `<WORK_ROOT>/_ai-remediation-logs/scan-fix/`。
- 本轮只读静态审查，未修改文件、未运行测试/编译、未执行 git 写操作、未使用 CU。

## 最终结论

- **SPEC verdict：CHANGES_REQUIRED**
- **QUALITY verdict：CHANGES_REQUIRED**
- **FINAL：CHANGES_REQUIRED**

主体方案要求（run 索引/count 原子簿记、TTL 支配、旧索引删除、guard-only、无目标链 SCAN、417 项 GREEN、真实 Redis 6391 直接证据）大部分已落地；但**跨调用游标在脚本读页时即推进，Java 侧处理页内条目发生失败（receipt 读取失败、active run 读取/expire 失败、页内非法 member 等）后，下一次重试会跳过该页剩余候选**，这是会破坏 purge/切换安全性的阻断缺陷。另有两项质量/证据问题。

---

## 一、阻断发现

### 发现 1（SPEC，阻断）：跨调用游标在读取页时立即推进，页内处理部分失败后重试会跳过本页剩余候选

**位置：**

- `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java:1625-1698`，关键 `1676-1696`
  - `RUN_INDEX_PAGE_SCRIPT` 在 `ZREVRANGE` 读取当前页后，**在 Java 处理该页之前**就执行：
    ```lua
    redis.call('HSET', KEYS[3], 'purpose', ARGV[1], 'score', lastScore, 'runId', lastMember,
      'headVersion', tostring(metaVersion), 'expectedCount', tostring(count))
    redis.call('PEXPIRE', KEYS[3], 300000)
    ```
  - 即脚本返回第 N 页的同时，游标已指向本页最后一个 member（下一页起点）。

- `backend/src/main/java/com/example/configmgr/ai/run/RedisConversationEventStore.java:1191-1233`（`previousTerminalRun`）
  - `1192` 取页后，`1195-1223` 逐个读取 receipt；
  - `1198-1201`：`opsForHash().entries(key)` 返回 null 或抛异常 → `AiStateUnavailableException`；其他运行时异常也会向上抛出；
  - 此时游标已被脚本推进到本页末尾。下一次调用从下一页开始，**本页中未处理/未读完的候选被永久跳过**；
  - 可能造成本应命中的 previous terminal run 漏检，或在剩余页面遍历完后错误返回 `null`（“未完整遍历却返回无匹配”），违反方案 `remediation-scan-fix-plan.md:39,42`“只有完整遍历才能返回无匹配、receipt 读取失败统一失败关闭、重试按游标推进”。

- `backend/src/main/java/com/example/configmgr/ai/session/ConversationPurgeService.java:177-221`（`closeActiveRuns`）
  - `180` 取页即推进游标；
  - 页内 `191-216` 对活动 run 调 `recovery.expire`、回读、校验；
  - `201-205` 回读失败返回 `RETRY ACTIVE_RUN`，`210-215` 非终态/未接受返回 `RETRY ACTIVE_RUN`；
  - 这些 `RETRY` 后游标已越过整页。下一次 purge 调用从下一页继续，**跳过本页尚未处理的活动 run**；若跳过的页面包含活动 run，后续 `closeActiveRuns` 可能在未收口全部活动 run 的情况下返回 null 进入 guard acquire/deleteRuns，或至少让活动 run 永久不被 `recovery.expire` 收口，违背方案“前 100 均终态、第 101 个活动 run 连续重试可达”和失败关闭要求。
  - 同样，`parseRunIndexPage`（`RunStore.java:3901-3950`）在页内出现非法 member/score 时抛异常，但脚本已经保存游标，下一调用会跳过该页。

**要求：**

1. 游标推进必须与“本页已成功处理完”绑定：不要在一次读取脚本中同时提交下一页游标；应拆成“读页不推进 → Java 成功处理完本页 → 原子提交游标”，或在页内失败时显式删除/回退游标，使重试重读同一页。
2. 对 `previousTerminalRun` 的 receipt 读取失败/返回 null、`closeActiveRuns` 的读取/expire/回读失败、`parseRunIndexPage` 非法 member 增加用例，证明失败后游标不前进且重试可继续处理完整页。
3. 补充“页内第 k 个候选处理失败后重试仍命中目标/不跳过活动 run”的真实 Redis 6391 测试。

---

### 发现 2（SPEC/QUALITY，重要）：游标失效校验只检查游标 member 自身 score，未检测其他成员并发改分导致游标越过/漏扫

**位置：** `RunStore.java:1648-1674`（`RUN_INDEX_PAGE_SCRIPT` 游标校验）

当前脚本校验：

- `cHead == metaVersion`（`1654-1657`）
- `cCount == count`（`1656-1657`）
- `ZSCORE(runs, cRunId) == cScore`（`1661-1664`）

但不校验整个 ZSET 其它 member 的 score 是否在两次调用之间改变。若页间某成员（尚未扫描、位于游标之后）因并发终态保存/`RunStore.save` 更新 `updatedAtMs` 而 score 升高，移动到游标之前（已扫描区域）：

- `ZREVRANK` 会按新位置计算，后续页从游标之后继续，该成员会被跳过；
- 对 `previousTerminalRun` 可能漏掉本应命中的 receipt；对 `closeActiveRuns` 可能漏掉尚未收口的活动 run；
- 对已扫描成员 score 降低移动至游标之后，则可能重复处理（`previousTerminalRun` 收到重复 match 甚至影响唯一性判断）。

方案 `remediation-scan-fix-plan.md:39` 明确“并发改分/成员变化导致无法确认时同样失败关闭”，必测项 `:51` 要求“score 并列、并发终态改分”。当前测试 `ScanFixRunIndexRealRedisTest.java:248-305` 只覆盖 headVersion 变化及游标 member 本身 score 变化，没有覆盖“非游标 member 改分跨过游标”的场景。

**要求：** 为游标增加可证明的全页/全成员稳定性校验（例如保存/校验页边界 score 范围及 ZSET 代次、写路径在成员 score 变化时递增 meta/index 代次，或使用 snapshot 副本/不可变 score），并补并发终态改分跨游标测试；无法确认时删除游标并失败关闭。

---

## 二、其他质量/证据问题

### 发现 3（QUALITY）：`closeActiveRuns` 部分读取/处理异常未统一返回 RETRY，与失败关闭路径不一致

**位置：** `ConversationPurgeService.java:191-205`

- `192-193` 的 `readRunForPurge(runId, owner)` 未包在 try/catch 中；Redis/解析异常可逃出 `closeActiveRuns`，而 `purge` 调用处 `96-99` 也未捕获；
- `197` `recovery.expire(conversationId, runId)` 若抛出运行时异常同样直接逃出；
- 只有 `200-205` 的第二次回读有 try/catch 返回 `RETRY ACTIVE_RUN`。
- 失败虽不会假成功，但会绕过 `PurgeOutcome.retry` 和 due/TTL 保留语义（特别是在 sweeper 调度链上）。方案要求页面/回执读取失败统一失败关闭并可重试。建议将首读与 expire 调用纳入同一失败隔离，并配合发现 1 保证游标不推进。

### 发现 4（QUALITY/证据准确性）：报告“5 个其他失败”与实际日志不一致

**位置：** 报告 `remediation-scan-fix-report.md:108`；日志：
- `<WORK_ROOT>/_ai-remediation-logs/scan-fix/alone-CreateEntryHitlProtectionTest.log:320-325`：28 found / 26 successful / **2 failed**
- `alone-RecoveryCoordinatorDecisionConflictTest.log:19-24`：5 found / 4 success / **1 failed**
- `alone-DefinitionFormResumeParkTest.log:109-114`：19 found / 18 success / **1 failed**
- `alone-ConvergeMemoryToolCallStatesTest.log:89-94`：20 found / 19 success / **1 failed**
- `alone-RunStoreLedgerNullnessTest.log:15-20`：1 found / 0 success / **1 failed**

实际是 **5 个测试类 / 6 个 failed tests**，而报告写“5 个...失败”，括号内又列出 2+1+1+1+1=6 项，数量表述不一致。另 `relevant-all-wip1.log:40340-40345` 是 1811 tests / 1729 successful / **82 failed**；其中包含 Spring 上下文连锁失败及后续已修正的 `RunStoreTerminalCancellationTest`/`ClusterSlotTest` 等，不能仅概括成“5 个既有失败”。这些失败未计入 417 项 GREEN 是正确边界，但报告应如实写 5 个测试类/6 个用例以及 broader run 的 82 失败构成，不宜用“5 个”概括。

### 发现 5（QUALITY，低风险文档漂移）：`ConversationFactStore.CREATE_SCRIPT` 注释与实际 KEYS 不符

- `ConversationFactStore.java:139-142` 注释写 `KEYS: meta, turns, turn, guard`；
- 实际调用 `ConversationFactStore.java:1141-1142` 传入 `List.of(metaKey, guardKey, runCountKey)`；
- 脚本 `144-160` 使用 `KEYS[2]` 判断 guard（`EXISTS`）、`KEYS[3]` 写 `run-count=0`（`SET KEYS[3] '0' PX ARGV[5]`），功能正确但注释/键名说明有误导，建议同步更新。

---

## 三、逐项核对通过/未闭合汇总

| 核对项 | 结论 | 精确位置/证据 |
|---|---|---|
| run 索引/count 原子幂等 | 创建/删除/TerminalCommit/append/普通写主体通过 | `ConversationFactStore.java:144-160,1141-1145`；`RunStore.java:611-657,862-938,1625-1795`；`TerminalCommit.java:47-135,492-515,754-767`；`RedisConversationEventStore.java:93-230`；测试 `ScanFixRunIndexRealRedisTest.java:130-222,348-412` |
| 删除失败关闭与重复删除 | 通过（待修游标问题不影响单次删除） | `RunStore.java:1755-1776`；`RunStore.java:4747-4790`；测试 `ScanFixRunIndexRealRedisTest.java:169-222,348-412` |
| count 缺失/非法/负/0+member/失配判定 | 通过（meta 存在与 meta-gone 均校验 count；meta 存在还校验 active/attempt 指针） | `RunStore.java:612-627,1722-1728,3901-3959`；`ConversationFactStore.java:1998-2009,2011-2030`；测试 `ScanFixRunIndexRealRedisTest.java:308-345,183-222`；`ScanFixPurgeServiceRealRedisTest.java:156-199` |
| count/index TTL 支配、零 run B0、guard 窗口 | 通过 | `ConversationFactStore.java:617-704,2182-2201`；`RunStore.java:648-655,1782-1795`；`TerminalCommit.java:84-88,492-508,763-767`；测试 `ScanFixRunIndexRealRedisTest.java:130-166,224-245,414-445`；`ScanFixPurgeServiceRealRedisTest.java:201-225,290-345` |
| 跨调用游标与第 101+ 活性 | **未完全闭合**：顺序推进/101 命中正常，但页内失败跳过与并发改分失效有缺口 | `RunStore.java:1625-1698`；`RedisConversationEventStore.java:1191-1233`；`ConversationPurgeService.java:177-221`；测试 `ScanFixRunIndexRealRedisTest.java:248-305`；`ScanFixPurgeServiceRealRedisTest.java:228-288` |
| 全部旧 `ai:session:runs` 迁移删除 | 通过（目标五文件无旧前缀/旧 SET 活动读写；`activeRunIdsStrict` 改走新索引；旧 session anchor 按方案不在本批范围） | grep 目标主代码仅无活动引用；`RunStore.java:3795-3797,3876-3899,3613-3615`；`RedisConversationEventStore.java:1441-1467` |
| guard-only / SYSTEM owner | 通过主体（不猜旧 owner；deleteRunForPurge 记录存在时校验租户/非 SYSTEM 校验用户） | `ConversationFactStore.java:1922-1953,1977-1996,1998-2009`；`RunStore.java:4658-4700`；`ConversationPurgeService.java:317-321`；`ConversationPurgeServiceTest.java:355-378`；`ScanFixRunIndexRealRedisTest.java:308-328` |
| 各类删除预算 | 基本通过（100 run→预算截断 60 run；other/kernel/lease/session/claim 上限；预算截断返回 RETRY 不假完成）。备注：`ConversationFactStore.deleteTurnBatches`（`2032-2066`）沿用既有每批 64 循环直到清空，未按整次会话键 64 总预算截断，报告将其归为既有 turns 分批语义 | `ConversationPurgeService.java:39-55,230-251,277-341`；`ConversationPurgeServiceTest.java:481-518` |
| 部分失败重试 | **未完全闭合**：`closeActiveRuns`/`previousTerminalRun` 页内失败后游标已前进（发现 1）；其余 `failedPurgeRetryPreservesDueGuardAndDiscoveryTtlThenCompletes` 通过相关路径 | `ScanFixPurgeServiceRealRedisTest.java:290-345`；代码见发现 1 |
| 无 SMEMBERS/SSCAN/ZSCAN/SCAN | 目标五文件生产代码无实际调用（仅注释提及）；`RedisChatMemoryRepository` 仍有 `members/scan`，属本批范围外残留 | grep 目标五文件无 `.scan(`/`opsForSet`/`ScanOptions`；`RedisChatMemoryRepository.java:355,430-431` 属其他域 |
| 417 项 GREEN | 可核验 | `green-targeted-final3.log:12294-12299`：417 found / 417 started / 417 successful / **0 failed**；`green-kernel-final.log` 10/10；`green-scanfix-index2.log` 9/9；`green-scanfix-purge2.log` 4/4；`green-targeted-final2.log` 1 个既有时序偶发失败与报告说明一致 |
| RED 证据 | 可核验 | `red-scan-fix.log` 首段 `ScanFixRunIndexRealRedisTest` 7 tests / 0 successful / 7 failed（报告第 93 行一致） |
| 6391 真实 Redis 证据 | 可核验为单机隔离 Redis 6391 证据 | 上述日志；测试 `ScanFix*RealRedisTest` 使用 `-Dai.test.redis.port` 且显式拒绝 `6379`（如 `ScanFixRunIndexRealRedisTest.java:75-80`、`ScanFixPurgeServiceRealRedisTest.java:83-88`） |
| 5 个其他失败边界 | 报告数量表述不准确（实际 5 类/6 用例；broader 82 失败） | 见发现 4；均未计入 417 项，不应当作本批 GREEN 或修复证明 |
| NOT_RUN 边界 | 报告已列；不得外推 | 报告 §四 144-150：全量后端、真实 Redis Cluster/多实例/滚动/崩溃、真实模型/E2E、前端构建回归均 NOT_RUN；`ScanFix*` 仅单机 6391 |

---

## 四、最终判定

**CHANGES_REQUIRED**。

必须修正：
1. **发现 1**：跨调用游标不得在页读取阶段提前推进；页内 receipt/active run/解析失败后必须保持原游标或回退，重试重新处理未完成页，并补真实 Redis 部分失败重试用例。
2. **发现 2**：补充并发改分/其他成员变化导致游标不可确认时的失败关闭校验与测试。

建议同时处理发现 3（首读/expire 异常统一 RETRY）、修正发现 4 证据计数表述、更新发现 5 脚本注释。其余原子簿记、TTL 支配、旧索引迁移、guard-only、预算及 417 项 GREEN 证据已核验通过；但以上两项游标缺陷属于方案明确要求与 purge 安全性范围，闭合前不能批准。