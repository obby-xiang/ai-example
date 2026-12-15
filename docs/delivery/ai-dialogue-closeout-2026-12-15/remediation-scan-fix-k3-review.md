# SCAN/purge 键发现根治方案：独立 K3.1 Pro 审查

## 结论

**CHANGES_REQUIRED**

方案选择“会话槽 ZSET + 持久零值 run-count”的方向正确：ZSET 为空时 Redis 会删除键，单凭 ZCARD=0 无法区分“确实没有 run”和“索引丢失”；一个仅用于删除协调、且 0 值也保留的计数可以补齐这个判定维度。run JSON/runState 仍是运行事实，ZSET 仍是 runId 枚举面；只要 run-count 不进入列表、状态、恢复或投影判据，它就不是第二业务事实源。

但当前方案还不能作为施工依据。计数缺失语义、计数重放幂等、TerminalCommit 直写接线、TTL 支配关系和分页总工作量均未闭环。以下各项修入方案并补齐测试矩阵后再复审。

本次为**静态只读审查**。未修改生产/测试文件，未运行测试，未执行 Git 写操作，未派发子 agent，未使用 CU；所有动态验证均为 **NOT_RUN**。身份自证输出为：

`{"agentId":"agent-1840","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1840","usageModel":"kimi-code/k3.1-pro","usageTime":1797324216705}`

## 阻断问题

### 1. “原子 INCR/DECR”没有定义重放幂等，且唯一写入口假设漏掉 TerminalCommit

方案 `.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-scan-fix-plan.md:7-9` 要求创建/续期/终态/删除与 run JSON/runState 在同一原子写路径维护索引和 count，但当前实现并非全部经过 `RunStore`：

- `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java:2183-2204` 的条件创建先执行 run/runState 脚本，成功后才由 `afterSnapshotWrite` 登记旧索引；这正是方案要消除的两段式结构。
- `backend/src/main/java/com/example/configmgr/ai/run/TerminalCommit.java:721-728` 在独立 Lua 中直接 SET run/runState 并写 terminalReceipt；其键清单见 `TerminalCommit.java:910-928`，没有 RunStore 的会话 run 索引。
- `RunStore.java:4357-4362` 当前先删 per-run 键，随后才在 `RunStore.java:4372-4434` 分步清理索引；新方案必须替换这个顺序，而不能在其后再补一次 DECR。

必须在方案中明确以下原子转移，而不是只写“INCR/DECR”：

1. 会话创建脚本原子物化 meta 与 `run-count=0`，并赋予 TTL；不允许出现meta 已创建、count 尚未创建的可见中间态。
2. run 创建脚本只有在 run JSON 由不存在变为创建成功时，才同时 ZADD 新 member 并 INCR；`created=false`、精确重放及未知回包后的重试不得再次计数。
3. 普通保存和终态提交只更新既有 member 的 score/TTL，不改变 count；TerminalCommit 必须在同一 Lua 内维护 runs ZSET/count 的必需簿记。其终态业务语义可以不变，但 `TerminalCommit.java` 必须列入实施文件边界。
4. 删除脚本只有在本次实际移除该 run 的索引 member 时才 DECR，并同拍删除 run/runState/ack/terminalAttempt/terminalReceipt；重复删除不得再次 DECR。任何会使 count 小于 0 的结果都是损坏，必须失败关闭。
5. 上述脚本全部使用 `{c:<cid>}` 同槽键；脚本返回 null、部分结果不可判定或 owner/fence/epoch 不符时不得留下“run 已写、索引/count 未写”的状态。

测试矩阵必须增加创建未知回包重放、并发条件创建、删除重放、并发删除、TerminalCommit 首次提交与精确重放，以及每一步的 ZCARD==run-count 断言。

### 2. meta 缺失分支只定义了 count>0 和 count=0，count 自身缺失/非法仍会落入未知解释

方案 `remediation-scan-fix-plan.md:20-21` 规定 count>0 时索引缺失/失配失败关闭，count=0 才允许无 run 清理，但没有规定 **run-count 键缺失、读取 null、非数字、负数**。缺失 count 绝不能按 0 处理，否则仍会把索引/count 丢失伪造成“零 run”。

方案应固定以下判定表，并明确同时适用于 meta 存在和 meta 已缺失的 purge 路径：

| run-count | runs ZSET / ZCARD | 允许结局 |
| --- | --- | --- |
| 缺失、读取 null、非法数字、负数 | 任意 | fail-closed，保留现场并重试 |
| 0 | ZCARD=0；ZSET 不存在是合法空 | 仅此时允许按“零 run”继续 |
| 0 | ZCARD>0 或页读取含 member | fail-closed |
| >0 | ZSET 缺失、ZCARD!=count、页读取 null/非法 runId | fail-closed |
| >0 | ZCARD==count，分页读取成功 | 仅处理本批，完成后再复核 |

这里的“0+空索引”只合法，是因为新写路径已经保证任何 per-run 创建都同拍增加 count；不能把它推广为对未知损坏状态的猜测。失败时必须保留 meta（若尚在）、guard、due、runs 索引和 count，不得返回 completed，也不得先推进到 PURGED。

还需明确 count/ZCARD/首页的同拍或可复核读取方式，避免分别读取造成无限误判；并发变化可以继续失败关闭，但不能把其中一次空响应当作零 run。

### 3. TTL 只写“不要缩短”和 count 的 guard 档，未证明 count/index 不先于任何 per-run 键过期

方案 `remediation-scan-fix-plan.md:8,26` 只明确：

- count 随会话活动续期、guard 建立时取 +48h；
- count/index 不缩短既有 TTL。

这还不足以证明清理发现面完整。当前 per-run 键并非全部同寿：run 记录的活动/终态 TTL 见 `RunStore.java:7959-7977`，而 TerminalCommit 的 terminalReceipt 在 `TerminalCommit.java:723-728` 使用 `contentTtl`。terminalAttempt 按 R36 也有“不短于 run 记录”的独立要求。仅延长 count、不明确延长 runs ZSET，会稳定制造 `count>0 + 索引缺失`，使 guard-only 清理持续失败；若 count 先于 receipt/attempt 过期，则会退化为“count 缺失”，同样无法完成清理。

方案必须把 TTL 写成可验收的不变量：

1. 当 count>0 时，`PTTL(run-count)` 与 runs ZSET 的有效发现期必须覆盖所有仍可能存在的 run/runState/ack/terminalAttempt/terminalReceipt；至少不得先于其中任意一个过期。count=0 的零值哨兵须保留到 PURGED guard/due 重试不再需要它，并随 guard 生命周期回收。
2. run 创建、普通写、TerminalCommit、terminalAttempt/receipt 写入时，同拍对 count/index 做必要的 TTL 对齐；不能只延长 run JSON 而留下较早过期的发现面。
3. 真实用户活动按 B0 分档续期 count/index；活动不得延长终态 run 本身，也不得延长 stream/run lease/compaction lease。后台 purge/replay/reattach/poll/SSE/heartbeat/sweeper 不续期。
4. guard 建立后，count 与尚存的 runs ZSET 都必须续到不短于 guard 的清理窗口，不能只处理 count。续期失败则本次 purge 失败关闭并保留 due；口子仍须在最后续。
5. 所有写入创建即带 TTL，续期遵守 R34 的 PTTL/GT、裸键处理、每批 64 和写后核验；不得通过续期复活 count=0 时已清空的 ZSET，或复活已过期/已删除 run。

真实 Redis 测试必须在创建、活动、首次终态、终态重放、guard 建立和失败重试后分别读取 per-run 键、runs ZSET、count、guard 的 PTTL，证明上述先后关系，而不只检查“存在 TTL”。

### 4. 每页 100/每批 64 只是单批上限，previousTerminalRun 和 purge 仍缺少单次调用总上限与稳定推进规则

方案 `remediation-scan-fix-plan.md:13-14` 允许倒序分页“直到命中或 ZCARD 耗尽”，删除也没有规定每次 purge 最多处理多少页/run。run 数可增长时，这仍是一次调用内无固定上限的读取、receipt HASH 读取和删除循环，不满足 R34 的 run 枚举有界及规范 §6.13 的资源硬约束。

方案需补充：

1. 每次调用的最大页数、最大 run 数和最大展开/删除键数；每页仍不超过 100，每个删除子批仍不超过 64。达到总上限而尚未完成时返回可重试结果，previousTerminalRun 不得把“预算耗尽”当成“未找到”并返回 null。
2. 删除分页不能在 ZREM 后继续使用递增 offset，否则会跳过移动后的 member。可采用“每次重读首页→原子删除该批并 ZREM/DECR→复核”的推进方式；本批部分失败保留索引/count，下轮重试。
3. previousTerminalRun 需要稳定的倒序游标或同拍快照，并在命中/未命中结论前复核 count、ZCARD及必要 head 状态。score 在终态时更新，普通 offset 翻页在并发 score/member 变化下可能重复或漏读；不能仅以第一次 ZCARD 作为正确性证明。
4. 预算耗尽、页结果 null、非法 member、receipt 读取失败或最终一致性无法确认时统一失败关闭；不得用空结果驱动后续 run switch 或 purge completed。
5. 测试除“>100 run 能翻页”外，还要覆盖总预算截断、同页 ZREM 后不跳项、score 并列、并发终态改分、预算耗尽与真正无匹配的区别，以及跨 purge 重试最终完成。

## 其他必须落实到施工清单的边界

- 删除旧 `ai:session:runs` 不违反 R34/R36；现行规格要求的是有界 run 枚举和 purge 能力，并未冻结该旧键。方案 `remediation-scan-fix-plan.md:9` 的全量迁移方向可接受，但必须覆盖 `RunStore.java:3218-3227` 的 active 候选回退、`RunStore.java:3716-3765` 的 current fallback、登记/续期/删除脚本及 `RedisConversationEventStore.java:1431-1453`，不得留下双读双写。
- 新 ZSET/count 使用会话槽键后，鉴权仍由 meta owner 或有效 guard tenant/fence 执行；guard-only 不再构造 SYSTEM_USER_ID 的旧 owner 索引。跨租户/跨用户、伪造 guard、错误 fence 仍需负例。
- pending/feedback 全量 entries 按方案留交 G1 登记，本批不得借此保留 run 侧的无界读取，也不得新增另一套分页协议。
- DS 审查对当前实现的阻断判断成立：meta-gone 跳过 per-run、guard-only 猜 SYSTEM_USER_ID、缺失索引被空集吞掉，以及 SSCAN/ZSCAN/SMEMBERS 和无界展开均来自当前代码。新方案复审通过后，施工验收仍须在当前集成源码上重跑原 brief 点名的真实 Redis 用例并逐项归类既有两项失败；本次审查没有复测这些日志。

## 复审最小条件

只有在方案补入以下内容后才可转为 `DESIGN_APPROVED`：

- count 缺失/非法/负数的完整失败关闭判定表，以及 0 值哨兵生命周期；
- 创建、TerminalCommit、删除三条同槽原子写路径和创建/删除精确重放的计数幂等；
- count/index 覆盖全部 per-run 键的 TTL 不变量、guard 同窗口续期和真实 PTTL 验收；
- 单次调用总页数/run/键上限、稳定分页推进及预算耗尽失败语义；
- 全部旧索引消费者迁移清单和上述并发、重试、TTL、分页测试矩阵。


---

## Scoped re-review（2026-12-15）

### Scoped 结论

**CHANGES_REQUIRED**

本次只复核修订稿对首次五项阻断的关闭情况，以及 100 run/300 键、100 候选和 count=0 生命周期边界。身份自证输出为：

`{"agentId":"agent-1840","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1840","usageModel":"kimi-code/k3.1-pro","usageTime":1797324837224}`

本次仍为静态只读审查；未修改生产/测试文件，未运行测试，未执行 Git 写操作，未使用 CU，动态验证均为 **NOT_RUN**。

| 首次阻断 | 本次判定 | 依据与剩余问题 |
| --- | --- | --- |
| 创建/删除/TerminalCommit 原子计数幂等 | 基本关闭，补一处脚本前置条件 | 修订稿 `remediation-scan-fix-plan.md:8-11,45` 已覆盖会话创建零值、创建/删除重放、并发创建/删除及 TerminalCommit 首次/重放，文件边界也已加入 TerminalCommit。删除 Lua 还应在 ZREM/DECR 前校验当前 count>0 且与待删 member 一致，不能先产生负 count 再报错；Lua 异常不会回滚已执行写入。 |
| count 缺失/非法/负数判定 | 已关闭 | `remediation-scan-fix-plan.md:14-24` 的判定表覆盖缺失、null、非数字、负数、0+非空、正数+缺失/失配，并同时适用于 meta 存在与缺失；失败保留 meta/guard/due/index/count，未见假完成分支。 |
| count/index 覆盖全部 per-run 键 TTL | count>0 已关闭；count=0 尚未完整 | `remediation-scan-fix-plan.md:28-32` 已覆盖五类 per-run 键、同拍 PTTL/GT、guard 同窗口和真实 PTTL 验收；无 guard 的 count=0 具体生命周期见下文阻断 3。 |
| 单次调用总预算和稳定推进 | 未关闭 | 已有单次预算及预算耗尽非 null/非 completed 语义，但固定首页会造成下述永久饥饿；300 展开键也不是全部实际删除键。 |
| 全部旧索引消费者迁移 | 已关闭 | `remediation-scan-fix-plan.md:12` 明确覆盖 active 回退、current fallback、登记/续期/删除、RedisConversationEventStore 和 RunStore 全部活动读写，并禁止双读双写。 |

### 剩余阻断 1：previousTerminalRun 的 100 候选上限会永久饥饿

修订稿 `remediation-scan-fix-plan.md:37` 每次调用最多读取一页/100 个候选，虽然定义了 `(score,runId)` 游标，但下一次调用仍从最新首页开始。若匹配 receipt 的 run 位于第 101 名以后，每次都会读取同一批前 100 项并返回 `UNAVAILABLE`，游标没有跨调用推进机会。该结果不会假完成，却会永久阻断后续 run switch；`remediation-scan-fix-plan.md:47` 的“预算耗尽与无匹配区分”测试也不能证明最终可完成。

必须二选一并写成可证明的设计：

- 提供由 head/count/ZCARD 代次约束的跨调用续页游标，每次仍最多处理 100 项，后续调用从上次位置继续；成员/score/head 变化使游标失效时失败关闭，不得重新从首页静默循环。
- 或证明并由写路径强制“目标 receipt 必然位于最新 100 项”的不变量。该证明必须覆盖并发创建大量新 run、score 并列和终态改分；不能以通常只有一个活动 run 代替证明。

只有稳定遍历完全部候选后才能返回真正“无匹配”；预算耗尽继续返回明确 `UNAVAILABLE`。

### 剩余阻断 2：purge 删除阶段可单调推进，但活跃收口及 300 键口径尚未保证同样的活性

`remediation-scan-fix-plan.md:38-39` 的“重读首页→同拍删除并 ZREM/DECR”在进入删除阶段后具备单调进展：每个成功批次至少减少一个 member，PURGING 写门阻止新 run 增加，count=0 前不得 completed。因此该阶段不会因固定首页而必然饥饿，也不会因达到 100/300 上限直接假完成。

但方案还必须把这一活性证明覆盖到 **PURGING 前的 closeActiveRuns**：若活跃枚举也读取全量 runs ZSET 的固定首页，而前 100 个终态 member 只被跳过、不摘除，后续活动 run 会永远不可达。应使用可证明会消耗终态候选的活跃索引，或提供同样的跨调用游标/原子推进；每次调用结束仍须复核，不能把本页“未发现活动 run”当成全会话无活动 run。

同时，“100 run/300 展开键”只覆盖 ack/terminalAttempt/terminalReceipt。当前 RunStore.deleteRun 还删除 run/runState、run lease 及其他 per-run 键，100 run 的实际删除量明显超过 300。方案需明确 300 是仅限三类内核键的子预算，还是整个 purge 的总键预算，并分别给 run lease、deleteRun 键族和会话级键设定可核验上限；不得宣称全部删除已被 300 键封顶。

测试须增加“前 100 个均为终态、第 101 个为活动 run”的连续重试用例，以及恰好 100 run、超过 100 run、每批部分失败后 count/ZCARD 复核和最终 completed；只有 count=0、ZCARD=0 且所有残余核验成功才可 completed。

### 剩余阻断 3：count=0 在无 guard 与 due 已删除后的精确生命周期仍需固定

修订稿 `remediation-scan-fix-plan.md:30` 只写“保留到 guard/due 重试不再需要，并随 guard生命周期回收”，尚未明确：

- 普通零 run 会话没有 guard 时，count=0 的初始目标 TTL 和真实活动续期档位；应明确随 meta 的 B0 内容档（口子+5 分钟）创建和续期，避免 meta 仍存在而零值计数先过期导致后续 purge 长期失败关闭。
- due 删除后 PURGED guard 仍存在时，显式 DELETE 或 sweeper 的幂等重删仍可能读取 count=0 来证明零 run。因此不能在 due 删除时提前删除 count；count=0 必须保留整个 guard 清理窗口，并随 guard 到期回收。
- 无 run 会话只允许 count 键存在，续期不得重建空 ZSET；count=0 到期/读取失败与合法缺失的适用边界必须继续遵守判定表，不能默认零 run。

补齐上述跨调用活性、全阶段键预算和零值生命周期后，才可转为 `DESIGN_APPROVED`。


---

## 第 2 次修订 scoped final re-review（2026-12-15）

### Scoped 结论

**DESIGN_APPROVED**

本结论仅针对 `remediation-scan-fix-plan.md` 的第 2 次修订稿，替代前两轮对旧方案文本的 `CHANGES_REQUIRED`。它表示方案可以进入施工，不表示当前实现、真实 Redis、Cluster、多实例或测试已经通过。

身份自证输出为：

`{"agentId":"agent-1840","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1840","usageModel":"kimi-code/k3.1-pro","usageTime":1797325156416}`

本次仍为静态只读审查；未修改生产/测试文件，未运行测试，未执行 Git 写操作，未使用 CU，动态验证均为 **NOT_RUN**。

### 三项残余核对

1. **跨调用推进与失效处理：已关闭。**
   - `remediation-scan-fix-plan.md:38-39` 为 previousTerminalRun 与 closeActiveRuns 定义了带 purpose、score、runId、headVersion、expectedCount 的同槽跨调用游标，每次仍最多处理 100 个候选，下一次从保存位置继续，只有完整遍历才能返回“无匹配”。因此第 101+ 候选不再被固定首页永久遮蔽。
   - headVersion/count 变化时删除游标并令本次失败，下一次显式从最新端重启；该路径不会把失效游标当作无匹配，也不是同一调用内静默反复从首页循环。持续并发变化可以持续失败关闭，但不能产生假完成。
   - `remediation-scan-fix-plan.md:41,50-51` 明确 closeActiveRuns 用游标跳过终态候选，并纳入“前 100 均终态、第 101 个活动 run”和 previousTerminalRun 第 101+ 最终命中的必测场景，覆盖上次两项活性缺口。

2. **删除预算：已关闭。**
   - `remediation-scan-fix-plan.md:40` 将每次 purge 的 100 run 上限拆为三类内核键≤300、deleteRun 其他键族≤600、run lease≤100、claim 三键≤300、会话级键≤64，不再宣称 300 是全部删除量。
   - 各上限是本次调用的工作预算，不是“100 run 必然只含这些键”的断言；任一类达到上限即返回可重试且不得 completed。施工可按完整 run 为原子单位在达到下一上限前停止本批，后续调用继续。
   - 删除阶段仍按“当前阶段首页→原子删除并 ZREM/DECR→复核”单调减少 member；closeActiveRuns 由跨调用游标推进。最终只有 count=0、ZCARD=0 且全部残余核验成功才 completed，预算截断不会假完成。

3. **count=0 生命周期：已关闭。**
   - `remediation-scan-fix-plan.md:30` 明确无 guard 零 run 会话的初始及真实活动续期均使用 meta 的 B0 `expiresAt+5min` 档，且不得在 meta 仍存在时先过期；续期不重建空 ZSET。
   - `remediation-scan-fix-plan.md:31` 明确 due 删除后 count=0 仍在整个 PURGED guard 窗口保留，供显式 DELETE/sweeper 幂等重删证明零 run，最后随 guard 到期回收，不得提前删除。
   - `remediation-scan-fix-plan.md:32-33,52` 保留缺失/读取失败判定，并加入 due 删除、零 run 无 guard 生命周期和重删的 PTTL 验收。

### 已批准项回归核对

未发现回退：

- `remediation-scan-fix-plan.md:11,48` 已加入删除前 count>0 及 member 一致性校验，禁止先产生负 count 再报错；创建/删除重放和 TerminalCommit 首次/精确重放仍不改变计数。
- count 缺失/null/非数字/负数、0+非空及正数+索引缺失/失配的失败关闭判定表保持完整。
- count>0 时 count/index 覆盖五类 per-run 键的 PTTL/GT 支配关系、guard 同窗口和后台不续期要求保持不变。
- 全部旧 `ai:session:runs` 活动消费者迁移及禁止双读双写保持不变。
- 必测矩阵保留原子计数、并发、TTL、分页、部分失败和最终 completed 核验；真实 Cluster/多实例/滚动若未执行仍须记为 NOT_RUN。

**最终 scoped 裁决：DESIGN_APPROVED。**
