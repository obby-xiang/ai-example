# AI 对话 Redis Cluster 性能与同槽正确性静态审查

> **文档性质：静态审查证据，不是批准修改清单。文中后续方向仅为审查建议；未经用户明确命令不得修改，部分结论需再次确认。**

- 仓库：`ai-example`（路径均以仓库根目录为基准）
- 基线：`cebae613`（审查开始时 `git status --short` 无输出）
- 范围：`backend/src/main/java/com/example/configmgr/ai/**` 中与 AI 对话直接相关的 Redis 使用，以及 `config/RedisClusterTopologyGuard` 等直接基础设施；重点覆盖 run/session/context/history/memory/form/purge/frame/wake 键族。
- 排除：KB（`ai/kb/**`）及其缓存、模型 provider/模型配置、任务/作业/导入导出等其他业务 Redis；测试代码。KB 只在 `read_tool_result` 的 KB 分支边界被引用，不展开。
- 方法：**只读静态代码审查**。未修改代码、未运行测试/构建/服务/压测，未使用浏览器/CU/子 agent。所有“最坏值/每秒放大”均为代码常量与调用频率的静态推导，**不是实测**。
- 路径缩写：下文 `.../x` 均表示 `backend/src/main/java/com/example/configmgr/ai/x`；资源/配置路径使用完整 `backend/src/main/resources/...`。行号以当前基线为准。
- 严重度：**P0/P1 = 无**（在线 ≤10 的低频使用下，本轮未发现可造成不可接受延迟、Redis 突发或持续增长的 P0/P1）；**P2 = 需特定数据量/故障/并发才触发，当前作观察项**；**P3/保留 = 有界或低频，仅记录**。所有推算均为静态推导，不是实测。

## 0. 结论摘要

- **总体结论**：同槽/13 键 DEL/帧七键/memory/transcript 的设计正确；在线 ≤10 的低频使用下**无 P0/P1**。R-01/R-02/R-03/R-04/R-06/R-09 最高 P2；R-08 仅注释级；R-05/R-07/R-10/R-11/R-13 保留；R-12 撤回（2s 锁内表述误报）。
- **R-01（P2）**：`pendings()` 每次 HGETALL `pending/req/decided` 三个 HASH（含 `resultText`），三条 HASH 只增不删；`max-tool-steps=25` **不是 pending field 的严格上限**，`25×64KB≈1.6MB` 只是示例估算，**不是硬上界**。在线 ≤10 低频下属观察项，不构成 P1。
- **R-02（P2）**：`SessionActivityRenewal` 的 SSCAN/HSCAN `COUNT` 只是提示；**实际触发需单页 >512 成员或 >64KiB**，此时整页在本拍处理并绕过 `KEYS_PER_PASS`。不新增分页状态机；当前低频下作 P2 观察。
- **R-03（P2）**：`ai:xack` 活跃出帧时每个归档帧写一个 field；但**会话销毁按 run 精确删除**（`AiSessionPurgeService.java:1274-1280`），**终态后 120s 过期**。这是短 TTL 设计的一部分，**不分桶、不做热路径清理**；仅记录活跃 run 内的字段增长。
- **R-04（P2）**：`touchActiveRun` 的 **`activityRenewal` 非空分支提前返回**，不会执行后面的 5 键 READ 续期；约 6–7 条命令而非 8 条。无 P1；保留现有顺序。
- **R-05（保留）**：非 oversized 主仓约 **426 唯一键/拍**，Task4 约 **329**；`KEYS_PER_PASS=1024` 是安全余量，**保留**，不按 1024 最坏值放大。
- **R-06（P2）**：**Task4 删除附件链**，附件枚举 N+1 不再落在 Task4 后代码；剩余 run 枚举低频，作 P2 观察，不新增状态机。
- **R-08（注释级，≤P2）**：仅修 `LINDEX` 注释 `O(1)→O(N)`；不改 ledger 存储、不新增清理。
- **R-12（撤回）**：`emitLock` 内归档是 seq 顺序正确性所需；PUBLISH 已在锁外；此前“锁内 2s”表述为误报，不作为问题。
- **Task4 边界**：Task4 删除附件链，R-06 的附件 `SMEMBERS+GET` 不再属于 Task4 后代码，只保留 run 枚举；R-05 的非 oversized 唯一键数按主仓约 426、Task4 约 329 计。
- **合理设计保留**：run tag + 13 键同槽 `DEL`、帧七键同 tag、多键 Lua 同槽、`RENEW_SAME_SLOT` 按 tag 分组、`RedisClusterScanSupport` 三重预算、Stream 窗口/字节预算、memory/transcript 同 tag 与上限、ClientRequest 有界 HSCAN、按 run 订阅 + 容器重连。详见 §4。

## 1. 键形、hash tag 与租户/用户隔离

### 1.1 键族与隔离

| 键族 | 键形（示意） | tag / 身份 | 结论 |
| --- | --- | --- | --- |
| run 级 | `ai:run:{<t>:<u>:run:<runId>}` 等 | tag = `<t>:<u>:run:<runId>`；`RunKeyScope` 拒绝 runId 含 `{}` | 同 run 的 13 键同槽；跨租户同 runId 不共享 |
| session 级 | `ai:session:<t>:<u>:<sid>`、`ai:ctx:<t>:<u>:<sid>`、`ai:creq:<t>:<u>:<sid>` | 无 tag，前缀 + `<t>:<u>:` 身份段 | 单键命令/单键脚本；不同会话不保证同槽，不能进多键 Lua |
| 全局/身份索引 | `ai:recovery:due`、`ai:runs:<t>:<u>`、`ai:recovery:due:<t>:<u>` | 无 tag | 单键 ZSET/SET 命令；不跨键脚本 |
| memory | `chat:mem:<t>:<u>:{<escapedId>}` + `:ver/:gen`、staging | tag = `{<escapedId>}` | `RENAME`/CAS 脚本同槽 |
| transcript | `ai:tx:<t>:<u>:{<escapedSid>}` + `:order/:meta/:truncated` | tag = `{<escapedSid>}` | 四键同槽；Lua 原子读写 |
| 表单附件 | `ai:form:att:<t>:<u>:<fileId>`、`...:sess:...`、`...:form:...` | 无 tag；身份段 | 单键脚本/逐键 pipeline；不使用多键 Lua |
| 唤醒频道 | `ai:wake:<t>:<u>:<runId>` | 身份段 | PUBLISH/SUBSCRIBE，不涉及 slot |

- `RunKeyScope`（`backend/src/main/java/com/example/configmgr/ai/tenant/RunKeyScope.java:15-69`）把身份和 runId 同时放进 tag，并显式拒绝 runId 含 `{`/`}`；无身份 = 拼键失败，不存在无身份 run 键。
- `TenantKeyScope`（`.../tenant/TenantKeyScope.java:17-80`）要求 `tenantId > 0` 且 `userId > 0` 或系统账号 `-1`；无上下文直接抛，不生成默认租户。
- 结论：**AI run/session 键均带身份段**；跨租户相同 sessionId/runId 落到不同键。会话销毁只读会话索引和点名 run，不扫描全局索引（`AiSessionPurgeService.java:589-635`）。

### 1.2 13 键同槽删除

`RunStore.deleteRunKeys`（`backend/src/main/java/com/example/configmgr/ai/run/RunStore.java:3258-3287`）用一条 `redis.delete(List.of(...))` 删除：

`run / runstate / pending / claim / ledger / idem / seq / xevents / lease:run / fence / req / decided / lease:epoch`

13 个键全部通过 `runScopedKey` 生成，共享同一 tag；`RunStore.java:3170-3174` 明确说明：真实 Lettuce 的 `del(Iterable)` 对跨槽会按槽拆分，**原子性会丢失**，所以这里靠 tag 保证同槽。该设计是 Cluster 正确性的关键证据。

## 2. 多键 Lua、事务、pipeline 与命令兼容性

### 2.1 多键 Lua 全部同槽

| 脚本/位置 | KEYS | 同槽依据 |
| --- | --- | --- |
| `FENCED_SET`（`RunStore.java:505`） | runKey / fenceKey / runStateKey | 同一 run tag |
| `IDEM_PUSH`（`:810`） | ledgerKey / idemKey | 同一 run tag |
| `COMPLETE_EXECUTION_WITH_LEDGER`（`:754`） | pending / claim / fence / ledger / idem / cancel | 同一 run tag（cancelKey 也是 run tag） |
| `CLAIM_EXECUTION`（`:666`） | claim / pending / fence / cancel | 同一 run tag |
| `ACQUIRE`（`LeaseService.java:689`） | lease / epoch / fence | 同一 run tag；`LeaseService.java:653-671` 入口校验 tag 相等，不等直接抛 |
| transcript `APPEND/REMOVE/READ_PAGE`（`ConversationTranscriptStore.java:400/439/501`） | data/order/meta/truncated | 同一 `{<escapedSid>}` tag |
| memory `STAGING_COMMIT/MERGE_CAS/...`（`RedisChatMemoryRepository.java:520/650/747/897/966`） | staging/final/version/generation/index | 同一 `{<escapedId>}` tag |

未发现 `MULTI/EXEC/WATCH`（事务）在 AI 生产代码中的使用；`executePipelined` 承载的都是单键命令，唯一例外是 memory staging 清理的 2-key `EVAL`（`RedisChatMemoryRepository.java:371-379`，staging 键与索引同 tag），仍不跨槽。`RunStore.deleteRun` 的索引清理 pipeline 跨槽但每条都是单键 `ZREM/SREM`（`:3311-3320`），失败有逐条回退（`:3330-3338`）。

### 2.2 命令兼容性（目标 Redis 5.0.14）

对 AI Lua/Java 中出现的命令做了静态枚举：`PEXPIRE/EXPIRE/GET/SET/HSET/HGET/HDEL/INCR/INCRBY/HINCRBY/EXISTS/DEL/ZADD/ZSCORE/ZREM/ZRANGE/ZREVRANGE/ZREVRANGEBYSCORE/ZRANK/ZCARD/SADD/SREM/SISMEMBER/RPUSH/LRANGE/LTRIM/LLEN/HMGET/HSCAN/SSCAN/TYPE/RENAME/XADD/XRANGE/XREVRANGE/PTTL/TIME`。这些均为 Redis 5.0 可用命令；**未发现** `GETDEL`、`COPY`、`ZRANGESTORE`、`EXPIRE ... NX` 等 6.2+ 命令，也未发现 `KEYS`/`FLUSHDB`/`FLUSHALL`。

### 2.3 SCAN/SSCAN/HSCAN/ZSCAN 盘点

| 调用点 | 命令/游标 | COUNT/预算 | 结论 |
| --- | --- | --- | --- |
| `RedisClusterScanSupport.scan`（`.../session/RedisClusterScanSupport.java:20-32/50-156`） | `SCAN`（standalone/逐 master） | 结果键 1024、游标推进 4096、总工作 2s；COUNT 由调用方传入 | 有界；失败不返回部分结果 |
| `RedisChatMemoryRepository.findConversationIds`（`.../memory/RedisChatMemoryRepository.java:428-429`） | `SCAN chat:mem:<t>:<u>:{*}` | `SCAN_COUNT=256`，预算同上；仅诊断/低频 | 有界但仍是 O(命名空间) 扫描，不能进请求热路径 |
| `SessionActivityRenewal.scanSetPage/scanHashPage`（`.../run/SessionActivityRenewal.java:734-773`） | `SSCAN/HSCAN`，游标存会话 HASH | `COUNT=64` 只是提示；返回页可更大 | **R-02**：oversized 页绕过 `KEYS_PER_PASS` |
| `RunStore.sessionRunIds(sessionId, maxRuns)`（`.../run/RunStore.java:2518-2545`） | `SSCAN` 会话 run SET | COUNT ≤100，成员上限 `maxRuns` | 有界重载；销毁枚举使用了无界 `SMEMBERS` 重载（R-06/R-11） |
| ZSCAN | 未使用 | — | ZSET 读取用 `ZRANGE/ZREVRANGE/ZREVRANGEBYSCORE` 带范围/limit |

## 3. 逐项问题

### R-01 · P2 · `pendings()` 每次 HGETALL 三个只增不删的 run HASH（观察项）

**证据**
- `RunStore.putPending`（`backend/src/main/java/com/example/configmgr/ai/run/RunStore.java:3939-3943`）只 `HSET` + `EXPIRE`，全类没有对 `pendingKey` 的 `HDEL`（仅 `deleteRun` 整键删除，`:3278`）。
- `RunStore.readPendingHashes`（`:4010-4038`）用一条 pipeline 对 `pendingKey`、`reqKey`、`decidedKey` 三个 HASH 做 `HGETALL`；`readPendings`（`:3986-3991`）随后 `decodePendings` 反序列化全部字段。
- `tryRecordDecision`（`:5789-5793`）对 `decidedKey` 只 `HSETNX` + `EXPIRE`；`requestMarker` 写 `reqKey` 同样只增不删。
- `PendingToolCall` 含 `resultText`（`.../run/PendingToolCall.java:211-214`），即 HGETALL 会把工具结果正文一并拉回。
- `SettlementObservationStore.claim`（`.../observe/SettlementObservationStore.java:153-155`）对 `ai:observed` HASH 同样只 `HSETNX` + `EXPIRE`，成功结算不 `HDEL`。

**触发规模**
- `app.ai.max-tool-steps=25`（`backend/src/main/resources/application.yml:237`，累计、跨挂起不重置）限制 tool 步数，但**不是 pending HASH 字段数的严格上限**：同一 run 的字段/记录还受挂起批次、宿主表单、预检/回执等路径影响，代码没有一个“最多 25 个 pending field”的硬校验。
- `resultText` 也没有一个“单字段 64KB”的硬上界；`25×64KB≈1.6MB` 只是按 25 步和帧上限量级做的**示例估算，不是硬上界**。
- `pendings()` / `pendingsLenient()` 在决策、续跑、恢复、展示、取消收尾等多处调用（例如 `ResilientChatService.java:1490/1756/1874/2253`、`ConfirmGate.java:1680/2425`、`ResumeService.java:602/672/754`）。

**复杂度/频率**
- 每次读：3 次 `HGETALL`，网络与解析复杂度 O(S)（S = 该 run 的 pending 字段数，非严格 25），字节量 O(Σ resultText)。
- 触发频率：每个决策/每次续跑/每次恢复读取；在线 ≤10 的低频使用下不构成 P1。

**影响**
- 单次 HGETALL 可能拉回多个工具结果正文；S 越大，Redis 带宽、请求线程堆压力越高。
- `pending`/`req`/`decided` 在 run 生命周期内只增不删；长期 run 的内存随字段数上升。

**最小修复（本批不新增存储/清理设施）**
- 本批仅记录为 P2 观察项，不改语义。
- 若后续确需优化，只能复用现有 HASH/字段读取路径（例如按已知 toolCallId 单取、或在现有读口内过滤），**不新增索引键族、不做后台清理、不引入并发设施**；任何字段删除都必须先核对续跑重建、幂等判定与前端历史消费者。

**风险**：删除/迁移字段会影响续跑重建与幂等判定；当前不改。

### R-02 · P2 · `SessionActivityRenewal` 的 SSCAN/HSCAN 单页可绕过 `KEYS_PER_PASS`（需 >512 或 >64KiB 页）

**证据**
- `SCAN_HINT_COUNT = 64`（`backend/src/main/java/com/example/configmgr/ai/run/SessionActivityRenewal.java:99`）；`KEYS_PER_PASS = 1024`（`:129`）。
- `planSetFamily`（`:658-679`）：当 `fitsPending(...)` 为 false（成员 > `PENDING_MEMBER_CAP=512` 或序列化 > `PENDING_BYTE_CAP=64KB`）时，**遍历整页全部成员**加入 plan 并置 `plan.oversized=true`，游标直接推进到下一页。
- `renewAll`（`:354-358`）只有在 `!plan.oversized` 时才检查 `plan.keys.size() > KEYS_PER_PASS` 并失败；oversized 路径只打一条 WARN，随后 `renewKeys` 分批 64 条发 PEXPIRE（`:919-932`）。
- `scanSetPage`/`scanHashPage`（`:734-773`）自己注释“返回成员可以多于 COUNT 提示”。

**触发规模**
- **实际触发条件**：单次 SSCAN/HSCAN 返回 >512 成员或 >64KiB 序列化值；`COUNT` 只是提示，Redis 对小集合/特定编码可一次返回全部成员。在线 ≤10 的低频下，只有会话附件/staging/表单索引很大时才可能命中。
- 附件每成员生成 2 个 PEXPIRE key；staging 每成员 1 个；表单每成员 2 个。Task4 删除附件链后，附件索引来源减少；staging/form 仍是候选。

**复杂度/频率**
- 单次 pass 的 PEXPIRE 数 = O(实际返回页大小)，不是 O(KEYS_PER_PASS)；pipeline 批次数 = 页大小/64。
- 频率：每会话每 60s 一次（`THROTTLE_WINDOW=60s`，`:84`）。

**影响**
- 触发时一次请求可在请求线程内发出超过 1024 条 PEXPIRE，形成 Redis 突发；但需要 >512/>64KiB 页这一前提，在线 ≤10 的低频下作 P2 观察，不升级为 P1。
- `KEYS_PER_PASS` 在 oversized 分支失效是容量评估边界，不是当前必然发生。

**最小修复（不新增分页状态机）**
- 本批不改；若未来触发，**只能在现有 pending/游标语义内**处理 oversized 页（例如本拍只处理预算内成员，余下沿用现有 pending/游标），**不新增分页状态机、不新增键族/清理设施**；任何改动需另行评审。

**风险**：新增切分逻辑会改变“整页成功才推进游标”的现有语义；当前不引入。

### R-03 · P2 · `ai:xack` 活跃出帧期间字段增长；终态 120s 过期 + 会话销毁逐 run 精确删除

**证据**
- `ACK_TTL_SECONDS=120`（`RedisFrameStore.java:257`）。
- `APPEND_BODY` 每次成功/幂等 append 都 `HSET ackKey token <seq>` 并 `EXPIRE ackKey 120`（`RedisFrameStore.java:485-486`，幂等路径 `:422-423`/`:437-438`）。
- **会话销毁按 run 精确删除 xack**：`AiSessionPurgeService.deleteObservabilityKeys` 对 `ai:xtrim`/`ai:xack` 逐 run 单键 DEL（`AiSessionPurgeService.java:1274-1280`）。
- 终态后不再 append，`EXPIRE` 不再续期，120s 后整键过期。

**触发规模**
- 只在**活跃 run** 内随归档帧增长一个 field；`ai:xevents` 窗口是 6000 条，但 `xack` 不受 Stream 窗口裁剪；活跃 run 可以超过 6000 个 field。
- 每 field 约几十字节（token + seq）；1 万帧约数百 KB（静态估算）。不是 P1。

**复杂度/频率**
- 每帧 1 次 `HSET` + 1 次 `EXPIRE`，O(1)；字段数 O(F)（F = 活跃 run 内归档帧数）。

**影响**
- 活跃 run 的 `xack` 内存随帧数增长；但终态 120s 过期、会话销毁逐 run 精确删除，不会跨 run/会话永久残留。
- 属于短 TTL 设计的活跃期占用，不是无界泄漏。

**最小修复**
- **不分桶、不做热路径清理**；保留现有“终态 120s 过期 + 会话销毁逐 run 精确删除”的设计。若未来帧数规模显著上升，再另行评审，不在本批新增清理设施。

**风险**：分桶/热清理会引入新的重试窗口与清理设施，当前不需要。

### R-04 · P2 · `touchActiveRun` 生产分支提前返回，约 6–7 条命令（不是 8 条）

**证据**
- `RunStore.touchActiveRun(String)`（`RunStore.java:5663-5676`）先 `get(runId)` 读完整快照。
- `touchActiveRun(RunSnapshot)`（`:5715-5755`）在 **`activityRenewal != null` 时提前返回**（`:5727-5737`）：执行 `renewActiveRunIndexes`（3 条索引脚本）、`renewSessionRunsIndex`（1）、`SessionActivityRenewal.renewActivity`（1 条 `SET NX` 节流，可能触发整轮 pass）、SUSPENDED 时 `touchBusinessActivity`（1），随后直接 `return true`。
- 因此**不会**执行后面的 `renewSuspensionTtl`、`renewSessionCurrent`、`renew(runId, READ)`；约 6–7 条命令（取决于 SUSPENDED），此前“约 8 条 + 5 键 READ 续期”的推导有误。
- `application-cluster.yml:33-34`：单命令 `timeout: 2s`、`connect-timeout: 2s`；但该分支是有限条数，不构成 P1。

**触发规模**
- 每个 `/api/ai/runs/current`、每次批准/拒绝、每次重挂/恢复读都会走；`AiController.runsCurrent` 明确调用 `touchActiveRun(snapshot)`（`AiController.java:2184`）。
- 在线 ≤10 的低频下，6–7 条命令/读属于正常养活性维护；activity pass 命中时再加最多 1024 键（R-05，实际约 426/329）。

**复杂度/频率**
- O(snapshot 大小) + ~6–7 RTT；读侧热路径，但规模有界。

**影响**
- 每次读支付快照 + 索引/会话索引/activity 节流；慢 Redis 时仍逐命令等待，但无 P1 证据。

**最小修复**
- 本批不改；记录“activityRenewal 分支提前返回、约 6–7 条”的准确口径即可。
- 若后续优化，只复用现有调用顺序/减少重复（例如现有索引续期与 activity pass 的合并需另行评审），**不新增存储/清理/并发设施**。

**风险**：把索引续期并入 activity pass 会改变活跃 run 的续期时机，需另行验证；当前不改。

### R-05 · 保留（非问题）· `SessionActivityRenewal` 非 oversized 实际约 426/329 唯一键/拍

**证据**
- `THROTTLE_WINDOW=60s`（`SessionActivityRenewal.java:84`）；`KEYS_PER_PASS=1024`（`:129`）；`PIPELINE_BATCH_SIZE=64`（`:94`）。
- `sessionKeys`（`:884-910`）固定加入会话/记忆/transcript 键；每个 run 再通过 `addRunKeysFor`（`:714-721`）加入 16 条登记键 + 导出草稿键。
- **非 oversized 实际唯一键数**：主仓约 **426/拍**，Task4 约 **329/拍**（K3 复核口径）；低于 1024 的预算上限。

**结论**
- `KEYS_PER_PASS=1024` 是安全余量，不是常态负载；**保留**。
- 不按“100 会话 × 1024”推导容量风险；实际每会话按 run/附件配额产生唯一键，且 60s 节流。
- 失败时节流键不删除、60s 内 `SKIPPED`（`:322-334`/`:359-368`）是既定节流语义，不列为问题；若未来要快速重试需另行评审，本批不新增清理/并发设施。

### R-06 · P2 · 会话销毁 run 枚举阶段不受 10s 预算约束（Task4 已删附件链）

**证据**
- `AiSessionPurgeService.EXECUTION_BUDGET=10s`（`AiSessionPurgeService.java:156`）；`PurgeExecution` 的 deadline 在 `:1750`。
- `purgeInternal` 在 `prepareDeletion` 前只做一次 `execution.checkpoint("ENUMERATING")`（`:438`），随后 `enumerate(sessionId)`（`:589`）**不接收 execution**，内部没有 `checkDeadline`。
- `enumerate` 中：
  - `sessionRunIds(sessionId)` 走无界 `SMEMBERS`（`RunStore.java:2502-2507`）；
  - 每个候选 run 调 `runStore.get(runId)` 读完整快照，再 `pendingsLenient(runId)` 读 3 个 HASH（`AiSessionPurgeService.java:644-660`）；
  - `enumerateExistence` 对 11 个键做 pipeline/逐键存在性读（`:691-708`）。
- 删除主体（`deleteAllTargets`）才在 run 循环里 `checkDeadline`（`:546`），所以 10s 预算只覆盖后半段。
- **Task4 边界**：Task4 删除附件链，`attachments.findBySessionId` 的 `SMEMBERS + 逐件 GET` 不再属于 Task4 后代码；本报告不把附件 N+1 作为 Task4 工作项。基线中仍可见旧附件链，仅作为历史观察。

**触发规模**
- 会话 run 数 R、每 run pending 字段数 S（非严格 25）；每个 run 至少 1 次完整快照 GET + 1 次三 HASH HGETALL。
- 单命令 2s 超时；R/S 较大时，枚举段本身可超过 10s。在线 ≤10 的低频销毁下作 P2 观察，不是 P1。

**复杂度/频率**
- O(R × snapshotSize) + O(R) HGETALL；仅 DELETE 会话时触发（低频），请求线程同步执行。

**影响**
- DELETE 延迟可能超过 10s；10s 预算的“有界”承诺在枚举段不成立。
- 无附件链后，R-06 的剩余放大来自 run 枚举本身，不再包含附件 N+1。

**最小修复（不新增状态机/清理设施）**
- 本批不改；若后续需要，**只在现有 `PurgeExecution`/枚举顺序上**增加 checkpoint，或使用已有的 `sessionRunIds(sessionId, maxRuns)` 有界重载；不新增状态机、键族或后台清理。
- 超时按既有 deferred/aborted 语义返回，不删半截。

**风险**：枚举预算化可能让大会话一次删不完，必须保留 pending/retry 语义（现有 `deferred`/`pending` 已具备）。

### R-07 · 保留（P3）· 每轮记忆写入读取/重写整窗，且每次写做两次 `isArmed`

**证据**
- `RedisChatMemoryRepository.findByConversationId`（`RedisChatMemoryRepository.java:478-484`）`LRANGE 0 -1` + 全量反序列化。
- `upsertRun`（`:572-676`）读版本/代次/整窗，`RunMemoryMerge` 合并，写 staging，`MERGE_CAS` RENAME；每轮一次完整窗口读改写。
- `saveAll`（`:498-541`）同样 staging + RENAME；入口与 `finally` 各一次 `isArmed`（`:503`/`:532`）；`upsertRun` 也在 `:575`/`:676` 附近做两次。
- `SessionPurgeGuard.isArmed`（`.../session/SessionPurgeGuard.java:226-246`）先 `hasKey(guard)`、再 `hasKey(pending)`，未命中再 `readAnchor` GET；每次 2–3 条命令。
- `app.ai.memory.max-messages=40`（`application.yml:160`）给窗口条数上界。

**结论**
- 每轮 O(40) 消息的读写 + 2 次守卫检查；在线 ≤10 下属于正常主链成本，**保留**。
- 不新增增量 tail 写、pipeline 守卫或新存储；若未来容量有证据，再另行评审。

**风险**：增量追加/合并会改变 CAS 与清空代次语义；当前不改。

### R-08 · P2（仅注释）· `LINDEX` 复杂度注释错误

**证据**
- `RunStore` 多处注释称 `LINDEX` 取回原记录 **O(1)**（`RunStore.java:120/312/4492/4651`）；实际 `recordAt` 使用 `opsForList().index(...)`（`:4982`），Redis `LINDEX` 是 O(N) 链表遍历（N = 索引位置）。
- 当前 ledger 长度受工具步数限制，实际 N 很小；但注释的 O(1) 不成立。

**结论**
- 仅修注释：`O(1)` → `O(N)`；**不改 ledger 存储、不改 `ledgerMetadata`、不新增清理/迁移**。
- 当前上限下无 P1；注释级 P2（仅修正注释）。

**风险**：若未来工具步数上限显著上调，再另行评审存储形态；本批不动。

### R-09 · P2（观察）· transcript 单页最多 500 条，Lua 一次 HMGET 最多 8MiB 正文

**证据**
- `ConversationTranscriptStore.MAX_ENTRIES=5000`、`MAX_BYTES=8MiB`（`ConversationTranscriptStore.java:35-37`）；`DEFAULT_PAGE_SIZE=200`、`MAX_PAGE_SIZE=500`（`:39-41`）。
- `readPage`（`:432-439`）把客户端 `latest` clamp 到 500；`READ_PAGE_SCRIPT`（`:267-277`）在 Lua 内 `ZREVRANGE` 取 ID，再 `HMGET` 全部 payload；单页最多 500 条、总存储上限 8MiB。

**触发规模**
- 客户端 `latest=500` 且条目正文较大；单次响应/Redis Lua 回包可接近 8MiB。
- 默认 200 条约 1.6–3.2MiB（取决于条目大小）。

**复杂度/频率**
- O(page) HMGET + 解析，每历史页；无跨页缓存。

**影响**
- 历史接口延迟/内存峰值；Redis 服务端 Lua 需构造大回包，可能阻塞其他命令。
- 有 8MiB 硬上限，不是无界；风险取决于真实条目大小。

**最小修复（本批不改）**
- 保留现有 5000 条/8MiB 上限与 200/500 页；在线 ≤10 低频下作 P2 观察。
- 若未来历史页实测接近 8MiB，再评审是否调整现有 `MAX_PAGE_SIZE`（不新增存储/缓存设施）。

**风险**：降低页大小会增加历史请求次数/前端翻页；当前不改。

### R-10 · 保留（P3）· context 事件去重每次 LRANGE + cjson 解码最多 200 条；transcript remove 的 HVALS 兜底 O(N)

**证据**
- `RedisContextStateStore.APPEND_EVENT`（`RedisContextStateStore.java:109-126`）每次 append 先 `LRANGE 0..199`，对每条 `cjson.decode` 检查 `eventId`，再 LPUSH/LTRIM。
- `APPEND_LEDGER`（`:90-107`）同样对最多 20 条做解码去重。
- `ConversationTranscriptStore.REMOVE_SCRIPT`（`ConversationTranscriptStore.java:227-231`）在 `meta.bytes` 缺失时 `HVALS` 整个 transcript HASH 求和，最多 5000 条。

**触发规模**
- context 事件：每次压缩事件（低频）；ledger：每次压缩台账（低频）。
- transcript remove：字节元数据缺失/坏值时；正常路径有 `bytes` 字段，不触发。

**复杂度/频率**
- O(200)/O(20) 解码每事件；O(5000) HVALS 在兜底路径。
- 低频，非每帧/每轮。

**影响**
- 服务端 Lua CPU 短时上升；不会造成持续放大。

**最小修复（本批不改）**
- 保留现有有界 LRANGE（200/20）与 `bytes` 元数据兜底；低频压缩/删除路径不新增去重键族或清理设施。
- 若未来事件量显著上升，再另行评审去重结构；当前只记录。

**风险**：新增去重键族/清理会扩大存储与生命周期面；当前不改。

### R-11 · 保留（P3）· `session:runs` / `ai:runs` / `ctdraft` / `clientRequest` 等按会话/用户增长的索引

**证据**
- `RunStore.sessionRunIds`（`RunStore.java:2502-2507`）无界 `SMEMBERS`；另有有界重载 `sessionRunIds(sessionId, maxRuns)`（`:2518-2545`），销毁枚举使用无界重载（`AiSessionPurgeService.java:625`）。
- `RUN_LIST_INDEX_PREFIX`（`RunStore.java:174`）每 run 一个 ZSET 成员；`runListPage` 有分页，索引本身靠清理/TTL。
- `CreateTaskDraftStore`（`CreateTaskDraftStore.java:50-66/132`）每个 taskId 一个 HASH field，随会话 TTL。
- `ClientRequestRegistry` 有界 HSCAN 只回收 `DONE` 字段；`CANCELLED`/`RUN` 字段随会话 TTL（类注释 `ClientRequestRegistry.java:42-60`）。

**结论**
- 均为小字符串成员，随 24h 会话 TTL/销毁收敛；在线 ≤10 下保留现状，不新增清理设施或索引上限。
- 销毁枚举使用无界 `SMEMBERS` 的旁注归入 R-06；本项不单独要求改。

**风险**：过早裁剪会话 run 索引会让销毁漏删；当前不改。

### R-12 · 撤回（非问题）· `emitLock` 内归档是 seq 顺序设计，不是 2s 阻塞问题

**撤回说明**
- 此前“`emitLock` 内归档可能导致 2s 锁等待”的表述为误报：`emitLock` 内归档（`RedisFrameStore.append`）是“分配序=归档序=交付序”的顺序正确性要求；没有代码证据表明锁内固定等待 2s。
- PUBLISH 已明确移到锁外（`flushWakeSyncIfUnlocked`，`SseChatEmitter.java:130-141`）；`RedisFrameWakeBus.publish` 正常在派发线程执行，饱和时内联是另一个独立的池饱和分支，不构成“锁内 2s”问题。
- 本项不作为问题、不进入定级；保留现有设计。

### R-13 · 保留（P3）· typed `readFromWithStatus` 在回退路径读取整窗（最多 6000）后再按 limit 截断

**证据**
- `RedisFrameStore.readFromWithStatus`（`RedisFrameStore.java:1297-1310`）先 `streamFramesAbove`，再 `subList(0, limit)`。
- `streamFramesAbove`（`:1365-1399`）对差量读调用 `readRange(runId, afterSeq, window, false)`，`window=effectiveWindow`（最多 6000），而 `readRange` 用 `XRANGE ... COUNT window`（`:1559-1568`）。
- 生产重挂/回放主路径使用 `readRawFrom`（XRANGE COUNT limit，`:1429-1455`）；typed 读只在原文口不可用/兼容实现回退（`SseChatEmitter.java:1793-1811`、`:5590-5608`）。

**触发规模**
- 回退路径一次读最多 6000 帧并解析 JSON，然后才按 limit（如 256）切；触发条件为原始读口异常/兼容实现。

**复杂度/频率**
- O(window) 帧 + JSON 解析；仅回退时发生，不是主路径。

**影响**
- 回退时单次重挂/唤醒的内存与延迟放大；主路径已分页，风险受限。

**最小修复（本批不改）**
- 保留现有 typed 回退；在线 ≤10 低频下作 P3 观察，不新增存储/缓存/并发设施。
- 若未来回退路径成为常态，再评审是否复用现有 `readRawFrom` 分页口径；当前不动。

**风险**：改 typed 路径的 `limit/window` 语义会影响差量完整性判断；当前不改。

## 4. 合理设计证据（建议保留）

1. **run 级 tag + 13 键原子 DEL**：`RunKeyScope` 同时绑定身份与 runId，`deleteRun` 的 13 键全部同 tag（`RunStore.java:3258-3287`）；租户/用户隔离与同槽删除是正确设计。
2. **多键 Lua 同槽**：`FENCED_SET`、`IDEM_PUSH`、`COMPLETE_EXECUTION_WITH_LEDGER`、`CLAIM_EXECUTION`、`ACQUIRE` 的 KEYS 全部来自同一 run tag；`LeaseService.acquire` 在入口检查 fence tag 与 lease tag 相等（`LeaseService.java:653-671`），不等直接抛，避免 CROSSSLOT 被折成 UNAVAILABLE。
3. **同槽续期分组**：`RunStore.groupBySlot`（`:5578-5596`）把有 tag 的键按 tag 分组，无 tag 的键各自成组，单键 `EXPIRE` 回退；`RENEW_SAME_SLOT_SCRIPT`（`:1036-1048`）逐键 `pcall`，单键失败不阻断同组其他键。
4. **有界 SCAN**：`RedisClusterScanSupport`（`.../session/RedisClusterScanSupport.java:20-32/50-80/99-156`）standalone 单连接、Cluster 逐 master，同时限制结果键数（1024）、游标推进（4096）和总工作时间（2s）；失败不返回部分结果。`RedisChatMemoryRepository.findConversationIds`（`RedisChatMemoryRepository.java:428-429`）只用于诊断/低频，使用同一预算。
5. **事件 Stream 容量治理**：`RedisFrameStore.STREAM_WINDOW=6000`、`MIN_WINDOW=256`、`ENTRY_OVERHEAD_BYTES=256`，按 `byte-budget=64MiB` 动态收窄窗口（`application.yml:367-372`），`XADD MAXLEN ~`；裁剪低水位由 APPEND 脚本在 XADD 前后比较首条时更新（`RedisFrameStore.java:495-502`），读侧只按低水位判截断，不按“号是否连续”猜。`XTRIM_SCRIPT`（`:527`）当前定义为未使用，属死代码，不影响性能。
6. **transcript 上限与分页**：`ConversationTranscriptStore` 5000 条/8MiB 上限（`:35-37`），`readPage` 真实游标分页、Lua 内 `ZREVRANGE` + `HMGET` 单页，默认 200/上限 500（`:39-41`）；历史读取不再全量 `LRANGE 0 -1`。
7. **ClientRequest 有界 HSCAN**：`ClientRequestRegistry` 每次最多检查 256 个字段、删除 32 个，游标保存在同 HASH 的 `#sweep` 字段（`ClientRequestRegistry.java:100-180`），不会每请求全表扫描。
8. **Pub/Sub 重连与隔离**：`RedisFrameWakeBus` 按 run 订阅（`ai:wake:<t>:<u>:<runId>`），无裸 run 频道；`RedisMessageListenerContainer` 懒启动并自带重连；派发池 2/8/1024、订阅池 1/2/64 分离（`:116-156`），退订按监听器对象精确摘除；PUBLISH 合并 10ms（`:61`）。
9. **无 MULTI/WATCH/阻塞列表命令**：AI 生产代码未使用 `MULTI/EXEC/WATCH`，未使用 `BLPOP/BRPOP`；同步命令受 2s timeout 约束。事件流用 Stream，不用阻塞读。
10. **TTL 与续期登记**：`SessionKeyRegistry` 将 run 级 16 条键按 HEARTBEAT/READ/WRITE 登记（`.../run/SessionKeyRegistry.java:120-210`），`RunStore.renew` 从登记表派生；`app.ai.session-ttl=24h`（`application.yml:155`）统一 clamp；`ai:xevents/ai:seq/ai:ledger/ai:idem` 均按会话 TTL 续期。

## 5. 每轮/每秒/每实例放大（静态推导）

| 路径 | 单次成本 | 频率 | 放大结论 |
| --- | --- | --- | --- |
| `touchActiveRun` | 1 次完整快照 GET + 3 次索引 Lua + 1 次 session runs + 1 次 activity 节流 + SUSPENDED 时 1 次 activity 写（约 6–7 条；`activityRenewal` 分支提前返回，不执行 5 键 READ 续期） | 每次 `/runs/current`、批准/拒绝、重挂 | 约 6–7 条/读；不按 8 条/2s 推导；activity pass 命中时按 R-05 的实际约 426/329 键/拍 |
| `SessionActivityRenewal` | 非 oversized 约 426（主仓）/329（Task4）唯一键/拍；1024 是安全上限 | 每会话每 60s 一次 | 不按 1024×100 会话放大；保留 1024 预算 |
| `pendings()` | 3 次 HGETALL + 全量 JSON 解析 | 每次决策/attempt/恢复 | `max-tool-steps=25` 不是字段硬上限；`25×64KB` 只是示例，不是硬上界；在线 ≤10 作 P2 观察 |
| `RedisFrameStore.append` | 1 条 7-key Lua（XADD/ack/trim/TTL） | 每个归档业务帧 | 每帧 1 次 Lua；ack HASH 活跃期 +1 field，终态 120s 过期、销毁逐 run 删除 |
| 会话销毁枚举 | 1 次 `SMEMBERS` + R 次快照 GET + R 次三 HASH HGETALL（Task4 后无附件枚举） | 每次 DELETE | R 线性；低频，P2；枚举段无 10s deadline |
| memory 写 | LRANGE 0 -1 + 合并 + staging/RENAME + 2 次 isArmed | 每轮 | 最多 40 条消息的读写 + 守卫检查；保留 |
| history 页 | ZREVRANGE + HMGET 单页（默认 200/上限 500），存储上限 8MiB | 每次历史请求 | 500 条/接近 8MiB 的单次回包；保留 |
| wake PUBLISH | 1 次 PUBLISH/合并窗口；每订阅实例读归档 | 每帧/10ms 合并 | 订阅实例数 × 归档读；当前按 run 订阅；R-12 已撤回 |

## 6. 未发现 / 排除 / 待实测

- **未发现** `KEYS`、`FLUSHDB`、`FLUSHALL`、无界 `SCAN`；`sessionRunIds` 的 `SMEMBERS` 是会话内集合读（已在 R-11 单列），不是键空间扫描。会话销毁按会话索引 + 点名 run 删除（`AiSessionPurgeService.java:589-635`），不使用通配删除。
- **未发现** `ZSCAN`；ZSET 读取使用带 `limit`/`range` 的 `ZRANGE/ZREVRANGE/ZREVRANGEBYSCORE`（如 `runListPage`、`activeRunOrder`），没有 ZSET 全量遍历路径。
- **未发现** Redis 阻塞列表命令（`BLPOP/BRPOP`）；`AiSessionPurgeService.awaitTerminal` 是 50ms 本地轮询（`:934-960`），不是 Redis 阻塞。
- **未发现** `MULTI/EXEC/WATCH`；pipeline 只承载单键命令（唯一 2-key memory staging EVAL 同 tag）；多键 Lua 的 KEYS 均同 tag（§2.1）。
- **未发现** Redis 6.2+ 专有命令；`XRANGE/XREVRANGE/XADD MAXLEN ~` 等在目标 5.0 可用。
- **待实测（本次未执行）**：
  1. 真实 Cluster 下 `executePipelined` 对跨槽单键命令的实际分包/RTT；静态代码只证明“单键、无 CROSSSLOT 语义”，不证明单次网络往返。
  2. 生产 SSCAN/HSCAN 单页实际返回大小；R-02 需要 >512 成员或 >64KiB 页才触发。
  3. `PendingToolCall.resultText` 的实际分布；R-01 的 25/1.6MB 只是示例，不是字段/字节硬上界。
  4. 真实会话的 run 数分布与 DELETE 枚举耗时；Task4 后无附件枚举，R-06 只看 run 枚举。
  5. `ai:xack` 单 run 实际归档帧数；终态 120s 过期、会话销毁逐 run 精确删除，量级只影响活跃期。
- **范围外**：KB 缓存 `ai:kb:*`（`RedisKbCacheStore`）、模型配置 `ai:cfg:*`、任务事件 `task:events:*`、作业 `job:*`；本报告未展开，不能据此判断其 Cluster 安全性。

## 7. 最终建议

- **无 P0/P1**：在线 ≤10 的低频使用下，本轮不发现需要立即施工的 P0/P1；不新增存储、清理、并发或分页状态机。
- **P2 观察，不改**：R-01、R-02、R-03、R-04、R-06、R-09 保留现状；只在容量/延迟有实测证据时再评审。
- **保留，不改**：R-05（非 oversized 实际约 426/329 唯一键/拍）、R-07、R-10、R-11、R-13；不新增清理/索引设施。
- **唯一建议的注释修正**：R-08 的 `LINDEX` 注释 `O(1)→O(N)`；不改 ledger 存储、不做清理。
- **R-12 撤回**：不再作为问题；`emitLock` 内归档是 seq 顺序设计，PUBLISH 已在锁外，此前“锁内 2s”表述不成立。
- **Task4 边界**：Task4 删除附件链，R-06 的附件 `SMEMBERS+GET` 不再属于 Task4 后代码；R-05 的主仓/Task4 唯一键数分别为约 426/329。
- 本报告所有“最坏值/每秒放大”均为静态推导，不是实测；本任务只更正报告，未改代码/测试/配置。

## 8. K3 复核更正记录（agent-1491）

- 确认设计正确：同槽 hash tag、13 键原子 `DEL`、帧七键同槽、memory/transcript 同 tag 与上限、多键 Lua/pipeline 同槽设计均正确。
- 定级更正：在线 ≤10 低频下**无 P0/P1**；R-01/R-02/R-03/R-04/R-06/R-09 最高 P2；R-08 仅注释级；R-05/R-07/R-10/R-11/R-13 保留；R-12 撤回。
- R-01 更正：`max-tool-steps=25` **不是 pending field 的严格上限**；`25×64KB≈1.6MB` 只是示例估算，**不是硬上界**。
- R-02 更正：实际触发需单页 **>512 成员或 >64KiB**；**不新增分页状态机**，本批不改。
- R-03 更正：`xack` **会话销毁逐 run 精确删除**，终态 **120s 过期**；**不分桶、不做热路径清理**，现有设计正确。
- R-04 更正：`activityRenewal` 非空分支**提前返回**，不会执行后面的 5 键 READ 续期；约 **6–7 条**，此前“约 8 条”推导有误。
- R-05 更正：非 oversized 主仓约 **426 唯一键/拍**、Task4 约 **329**；`KEYS_PER_PASS=1024` 保留。
- R-06 更正：**Task4 删除附件**，附件 N+1 不再属于 Task4 后代码；销毁低频，P2。
- R-08 更正：**仅修 `LINDEX` 注释**；不改 ledger 存储/清理。
- R-12 更正：**“锁内 2s”表述误报**，撤回，不作为问题。
- 全局约束：所有推算非实测；本批**不新增存储/清理/并发设施**。

> 本文所有结论均为静态代码审查；没有运行 Redis/Cluster、没有压测、没有接口实测。文中“最坏值/每秒放大”是常量与调用频率的推导，不是运行观测。
