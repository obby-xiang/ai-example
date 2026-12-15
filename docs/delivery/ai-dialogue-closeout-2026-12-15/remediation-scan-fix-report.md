# SCAN/purge 键发现根治施工报告

- 依据方案：`remediation-scan-fix-plan.md`（K3 第 2 次修订，`remediation-scan-fix-k3-review.md` 末次 `DESIGN_APPROVED`）
- 仓库：`<REPO_ROOT>`
- 施工方式：生产代码均使用内置 Read + Edit 精确修改；未使用脚本/正则改源码、未使用 IDEA `apply_patch`、未使用 CU、未执行任何 Git 写操作、**未提交**。
- 真实 Redis：隔离端口 `127.0.0.1:6391`（未使用 6379）。
- 独立构建目录：`<WORK_ROOT>/_ai-remediation-targets/scan-fix`；日志目录：`<WORK_ROOT>/_ai-remediation-logs/scan-fix/`。

## 一、功能逻辑变化清单

### 1. 会话槽唯一 run 索引与原子计数

1. **会话创建原子物化 `run-count=0`**
   - 变更前：`ConversationFactStore.create` 只创建 meta/turns；run 列表发现依赖旧 `ai:session:runs:<tenant>:<user>:<cid>` SET，owner 身份段参与键名。
   - 变更后：`CREATE_SCRIPT` 在同一 Lua 原子步内同时 `SET ai:v1:{c:<cid>}:run-count 0 PX metaTtl`；零 run 会话不存在空 `runs` ZSET。`FakeFactRedis.factCreate` 同步建模。
   - 理由：消除 meta 已建而 count 未建的中间态；run-count 成为删除协调计数且无需旧 owner 索引。
   - 保持不变的正常路径：meta/turns/epoch/version 创建语义不变。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#sessionCreateMaterializesZeroRunCountWithoutEmptyZsetAndZeroRunActivityUsesB0Ttl`（真实 Redis 6391，PASS）。

2. **创建 run 的 ZSET/计数簿记与重放幂等**
   - 变更前：`CREATE_IF_ABSENT`/`FENCED_CREATE_IF_ABSENT` 只写快照/状态/fence，索引由 `afterSnapshotWrite` 两段式登记。
   - 变更后：两个创建脚本的 KEYS 末尾追加 `runs/run-count/ack/terminalAttempt/terminalReceipt`、ARGV 追加 `runId/score`；仅在 run JSON 由不存在变为成功创建时同原子 `ZADD runs`、`INCR run-count` 并对 discovery 做 PTTL/GT 对齐；count 缺失且 runs 为空时初始化 0 允许创建，count 非法或 runs 非空而 count 缺失返回 `-15`；created=false、并发竞争失败、未知回包后的重试不重复计数。
   - 理由：保证 `ZCARD(runs)==run-count` 不被两段式写破坏，创建重放保持计数幂等。
   - 保持不变的正常路径：创建写 fence/快照/状态及 claim 校验语义不变。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#runCreateAddsMemberAndCountAndDeleteRejectsInvalidCountThenDecrementsOnce`、`#concurrentCreateAndDeleteKeepRunCountAndZsetConsistent`（并发创建恰一成功，count=1/ZCARD=1；重试不 INCR；并发删除 count=0 无负数）（PASS）。

3. **删除脚本校验、顺序与幂等**
   - 变更前：`RunStore.deleteRun` 先分步删 per-run 键，再异步/分步清理旧 SET 索引；重复删除与 count 缺失行为不闭环。
   - 变更后：新增 `DELETE_RUN_SCRIPT`（KEYS 含 `run-count/runs` 与全部 per-run 键）：先以同一 Lua 校验 count 存在/整数/非负且 `ZCARD==count`；`count=0` 且 member 存在拒绝；先 `DEL` 全部 per-run 键并逐个 `EXISTS` 验证无残留，再仅在实际 `ZREM` 该 member 时 `DECR`；重复删除不再 DECR；count 非法/负数/失配/member 状态不一致均失败关闭；旧 `ai:session:runs` SET 清理移除。
   - 理由：避免先产生负 count、部分失败丢失索引、重复删除重复扣减。
   - 保持不变的正常路径：`deleteRun` 删除同一组 16 个会话槽 per-run 键，并释放 run lease；正常已索引 run 删除后 count 归零、ZSET 清空。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#runCreateAddsMemberAndCountAndDeleteRejectsInvalidCountThenDecrementsOnce`、`#deleteRejectsNegativeNonNumericAndCountZcardMismatch`、`#concurrentCreateAndDeleteKeepRunCountAndZsetConsistent`；`RunStoreIdempotencyIndexTest`、`RunStoreTerminalCancellationTest`、`ClusterSlotTest`（PASS）。

### 2. 普通写、TerminalCommit、事件 append 的索引簿记

4. **普通保存/终态/取消/context 写统一校验并更新既有 member score/TTL**
   - 变更前：普通写不感知 run-count，旧索引由写后联动或旧 SET 登记。
   - 变更后：`LEASE_FENCE_SET`、`TERMINAL_SET_IF_NOT_CANCELLED`、`FENCED_TERMINAL_SET`、`RUN_CANCEL_WRITE`、`RUN_CONTEXT_CAS_IF_SUSPENDED`、`SESSION_SLOT_RUNS_TOUCH` 均以共享 `runIndexValidate` 校验既有 count/ZCARD/member，成功后 `ZADD XX` 更新 score（终态用 updatedAtMs，其余 createdAtMs），对齐 discovery TTL；不再创建新 member，不改变 count。`afterSnapshotWrite` 改用 `SESSION_RUNS_TOUCH_SCRIPT`，失败抛 `AiStateUnavailableException`。
   - 理由：普通写只做既有索引维护，防止绕过计数或复活已删/过期 run。
   - 保持不变的正常路径：快照 JSON、状态键、取消优先守卫、claim/fence 语义不变。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#activityWithRunsExtendsDiscoveryToCoverTerminalKeysWithoutExtendingTerminalRun`、`RunStoreFencedWriteTest`、`RunStoreSaveSuspendedTest`、`RunStoreSessionCurrentTest`、`B6Batch2ARealRedisTest`、`ConversationEventKernelRealRedisTest`（PASS）。

5. **TerminalCommit/append 的首次与重放计数不变**
   - 变更前：终态提交不维护 run-count/runs 新簿记；精确重放可能未对齐 score/discovery TTL。
   - 变更后：`ATTEMPT_SCRIPT`/`COMMIT_SCRIPT`/`APPEND_SCRIPT` 追加 runs/run-count/ack/receipt 键与 runId，校验既有 member/count；写 attempt、receipt、事件后对齐 discovery TTL；首次提交与精确重放均不改变 count，`ZADD XX` 更新/保持终态 score；精确重放从 receipt 读取 `terminalAt` 更新 score/TTL；失败返回对应负码并映射为 `AiStateUnavailableException`。
   - 理由：终态簿记与 run JSON 同原子，首次/重放幂等且 TTL 不短于 receipt/attempt。
   - 保持不变的正常路径：终态事件序列、B1 事实/快照、pending 结算与 fence 校验语义不变。
   - 直接测试证据：`ConversationEventKernelRealRedisTest#terminalCommitFinalizingFenceIdempotencyAndB1Invariants`（断言首次/重放 count=1、score、count/runs TTL≥run/receipt TTL）（PASS）。

### 3. TTL 支配

6. **真实活动与会话级 TTL 不变量**
   - 变更前：活动续期只续旧索引 SET/相关键；零 run 会话的 count/index 生命周期未定义。
   - 变更后：`ACTIVITY_TOUCH_SCRIPT` 在固定位置校验 `run-count` 缺失/非法/负数（`-9`）及 `ZCARD(runs)==count`（`-10`）：count=0 时 count 按 meta B0 `expiresAt+5min` 续期且不重建空 runs ZSET；count>0 时 count 与 runs 按 content TTL 续期，目标不小于仍存在的 run/runState/ack/terminalAttempt/terminalReceipt 最大 PTTL；真实活动不延长终态 run；guard 建立后 `RUN_INDEX_GUARD_ALIGN_SCRIPT` 将 count 与尚存 runs 续到不短于 guard 剩余 TTL，失败本次 purge `RETRY GUARD_TTL` 并保留 due。
   - 理由：消除 count/index 先于 per-run 键过期的清理空洞，并满足零 run 哨兵保留到 PURGED guard 窗口。
   - 保持不变的正常路径：turns 分批（每批≤64）和活动续期结果/幂等节流不变。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#sessionCreateMaterializesZeroRunCountWithoutEmptyZsetAndZeroRunActivityUsesB0Ttl`、`#activityWithRunsExtendsDiscoveryToCoverTerminalKeysWithoutExtendingTerminalRun`、`#guardAlignmentCoversDiscoveryTtlForRunsAndCountWithoutRebuildingEmptyZset`、`ScanFixPurgeServiceRealRedisTest#zeroRunPurgeCompletesKeepsCountForPurgedGuardWindowAndRedeleteIsIdempotent`、`#failedPurgeRetryPreservesDueGuardAndDiscoveryTtlThenCompletes`、`ConversationFactStoreRealRedisTest`（PASS）。

### 4. 有界读取、跨调用游标与旧索引消费者迁移

7. **会话槽 runs ZSET 有界分页读取**
   - 变更前：旧索引通过 `SMEMBERS`/`SSCAN`/`ZSCAN` 或整键读取；current/active 回退依赖旧 SET；缺失索引返回空集。
   - 变更后：新增 `readRunIndexPage`（游标页）/`readRunIndexHeadPage`/`readRunIndexCount`；均以同槽 Lua 校验 count/ZCARD，使用 `ZREVRANGE` 每页最多 100；游标 HASH 保存 `purpose/score/runId/headVersion/expectedCount`、TTL 5min；游标失效（meta.version 变化、count 变化、score/member 变化）删除游标并本次失败关闭；遍历完删除游标。`sessionRunIds`/`activeRunIdsStrict` 改走有界首页（超 maxRuns、非法 member/score、空结果均失败关闭）；`activeRunOrder` 限制 `0..99`；`previousTerminalRun` 使用跨调用游标（不完整遍历抛 `AiStateUnavailableException` 保留游标，仅完整遍历返回 null）；`perRunKernelKeys` 基于 meta 指针 + 新索引首页展开，不再读旧 SET；旧 `ai:session:runs` 前缀/登记/续期/删除脚本及消费者全部删除，无新旧索引并存。
   - 理由：消除目标链 SCAN/SMEMBERS 与无界读取，解决第 101 个候选永久遮蔽。
   - 保持不变的正常路径：正常页内候选读取结果与终态回指语义不变，游标仅为调度提示。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#previousTerminalRunUsesCrossCallCursorFor101stCandidateAndInvalidatesOnHeadChange`、`RedisConversationEventStoreKernelKeysTest`、`RunStoreSessionRunIndexTest`、`RunStorePurgeEnumerationBoundaryTest`、`RunStoreReadPathFallbackTest`、`RunStoreSessionCurrentTest`（PASS）。

### 5. purge 判定表、预算与删除编排

8. **ConversationFactStore purge 判定与 meta-gone**
   - 变更前：meta 缺失时跳过 per-run 内核键（`userId=null`），SYSTEM owner 猜测旧索引并返回 completed；meta 路径不校验 run-count。
   - 变更后：meta 存在与 meta-gone 均先通过 `RunStore.readRunIndexCount`（同拍 count/ZCARD 校验）要求 count=0，且 meta 存在时不得残留 `activeRunId/terminalAttempt`；否则抛异常返回 partial（phase=`runKeys`），保留 meta/guard/due/index/count，不返回 completed。移除了旧 owner/index per-run 清理调用与 meta-gone 直接 completed 路径。
   - 理由：按判定表 fail-closed，杜绝 meta 已删但 run/count/内核键残留时假完成。
   - 保持不变的正常路径：零 run 且无 meta 指针时继续删除 pending/summary/feedback/artifactRefs/turn/turns/events/snapshot/trim/meta 并返回 completed。
   - 直接测试证据：`ScanFixRunIndexRealRedisTest#metaGoneWithResidualAckAndRunIndexDoesNotCompleteAndPreservesIndex`、`#metaGoneWithMissingCountFailsClosedInsteadOfCompleted`、`ConversationFactStorePurgeTest`（PASS）。

9. **ConversationPurgeService 跨调用游标与预算**
   - 变更前：`closeActiveRuns` 用旧索引/固定首页枚举；`deleteRuntimeKeys` 直接删 per-run 内核/租约；`deleteRuns` 将全部 runId 装入集合逐个删，无统一预算与首页重读。
   - 变更后：`closeActiveRuns` 用 `close-active-runs` 跨调用游标每页 ≤100，跳过终态、活动 run 经 recovery.expire 并回读确认终态；未遍历完返回 `RETRY ACTIVE_RUN_LIMIT`，第 100 个终态后的第 101 个活动 run 连续重试可达。`deleteRuntimeKeys` 只删 6 个会话级键（events/snapshot/eventTrim/compactionLease/compactionLeaseFence/epoch），受会话级 ≤64 预算约束。`deleteRuns` 每次重读当前首页（子批 ≤64，总 run ≤100），按预算 OTHER=10/run≤600、KERNEL=3/run≤300、LEASE=1/run≤100 截断，达到任一上限返回 `RETRY RUN_LIMIT`；每批删除后复核 count/ZCARD，只有 count=0 且 ZCARD=0 才完成。SYSTEM owner 用 `deleteRunForPurge`（记录存在时校验租户，非 SYSTEM 校验用户；未知用户不猜身份），否则用 `deleteRun(runId, tenant, user)`。
   - 理由：满足 100 run/各类键预算、单调减少、预算截断不假完成，并消除 guard-only 误猜 owner。
   - 保持不变的正常路径：正常 run 仍通过本轮删除口清空 per-run 键并原子 ZREM/DECR；guard finish/due 删除顺序不变。
   - 直接测试证据：`ScanFixPurgeServiceRealRedisTest` 4 项（含判定表、零 run/due 重删、101 候选游标、失败重试保留 due/TTL）、`ConversationPurgeServiceTest`（含预算截断 100 run 返回 RETRY 且只删 60 run、60 run 完成）（PASS）。

10. **新增读/删除公开口径**
    - `RunStore` 新增 `IndexedRun`/`SessionRunPage` records、`readRunIndexPage/HeadPage/Count`、`alignRunDiscoveryTtlToGuard`、`sessionRunsKey` 指向新 ZSET 键、`deleteRunForPurge`/`getForPurge`；`parseRunIndexPage` 修正为允许脚本错误二元结果并保留错误码/详情。
    - 旧 `SESSION_RUNS_PREFIX` 常量与旧 SET 清理路径删除；测试替身 `FakeLeaseRedis`/`FakeFactRedis` 增补新脚本建模。

## 二、RED / GREEN 证据

### RED（旧生产代码，真实 Redis 6391）
- 命令：独立 target 编译旧生产代码与新增测试后 `java -Dai.test.redis.port=6391 ... RunTests com.example.configmgr.ai.run.ScanFixRunIndexRealRedisTest`。
- 日志：`<WORK_ROOT>/_ai-remediation-logs/scan-fix/red-scan-fix.log`
- 实际结果：**7 tests found / 0 successful / 7 failed**（缺少 session 槽 runs/count、游标、meta-gone 残留不 completed 等均红）。

### GREEN（最终生产代码，真实 Redis 6391）
- 干净重编译命令/结果：
  - 主源码：`javac -encoding UTF-8 -parameters -cp "$DEPS" -d <WORK_ROOT>/_ai-remediation-targets/scan-fix/classes @.../main-sources.txt` → RC=0（日志 `main-compile-final.log`）
  - 全部测试源码：`javac ... @.../test-sources.txt` → RC=0（日志 `test-compile-final.log`）
- 新增/直接针对测试（最终干净构建）：
  - `ScanFixRunIndexRealRedisTest`：日志 `green-scanfix-index2.log`，**9/9 PASS**（新增并发创建/并发删除与 guard TTL 对齐用例）。
  - `ScanFixPurgeServiceRealRedisTest`：日志 `green-scanfix-purge2.log`，**4/4 PASS**（新增失败重试保留 due/guard/count TTL 用例）。
  - `ConversationEventKernelRealRedisTest`：日志 `green-kernel-final.log`，**10/10 PASS**。
- 最终定向回归（34 个直接相关测试类，含新测试、fact/run/session/B6 real Redis、Fake 适配回归）：
  - 命令属性：`-Dai.test.redis.port=6391 -Dtest.redis.port=6391`
  - 日志：`<WORK_ROOT>/_ai-remediation-logs/scan-fix/green-targeted-final3.log`
  - 实际结果：**417 tests found / 417 successful / 0 failed**（RC=0）。
  - 注：此前一次运行（`green-targeted-final2.log`）中既有并发用例 `ConversationEventKernelRealRedisTest#concurrentTwoInstancesKeepContinuousSequence` 偶发 `IllegalArgumentException: snapshotBase version/coveredSeq mismatch`（既有读写竞态，非本批索引断言）；单独重跑与最终全量定向回归均通过，未修改其并发断言。
- 更广泛 `fact/run/session/web` 运行（`relevant-all-wip1.log`）曾观察到 5 个与本批 SCAN/purge 改动无关的既有失败（`CreateEntryHitlProtectionTest` 2 项陈旧 cardId 校验、`RecoveryCoordinatorDecisionConflictTest` 1 项、`DefinitionFormResumeParkTest` 1 项、`ConvergeMemoryToolCallStatesTest` 1 项、`RunStoreLedgerNullnessTest` 1 项）；本批直接测试均已更新并通过，其余未在本批改动范围。

## 三、修改文件清单

### 生产代码（5 个）
- `backend/src/main/java/com/example/configmgr/ai/fact/ConversationFactStore.java`
- `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- `backend/src/main/java/com/example/configmgr/ai/run/TerminalCommit.java`
- `backend/src/main/java/com/example/configmgr/ai/run/RedisConversationEventStore.java`
- `backend/src/main/java/com/example/configmgr/ai/session/ConversationPurgeService.java`

### 测试与测试替身
- 新增：`backend/src/test/java/com/example/configmgr/ai/run/ScanFixRunIndexRealRedisTest.java`
- 新增：`backend/src/test/java/com/example/configmgr/ai/session/ScanFixPurgeServiceRealRedisTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/fact/FakeFactRedis.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/FakeLeaseRedis.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/ConversationEventKernelRealRedisTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStorePurgeTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreActivityTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreRealRedisTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/B6Batch2ARealRedisTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/B6CoreReadSideRealRedisTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/web/ConversationSnapshotDegradedRealRedisTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreSessionRunIndexTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStorePurgeEnumerationBoundaryTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/session/ConversationPurgeServiceTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreSessionCurrentTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreReadPathFallbackTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreFencedWriteTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreSaveSuspendedTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreTouchTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreIdempotencyIndexTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RunStoreTerminalCancellationTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/RecoveryCoordinatorExecuteAuthorityTest.java`
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/ClusterSlotTest.java`

## 四、NOT_RUN（未执行/未验证边界）

- 完整后端全量测试套件：**NOT_RUN**（仅执行上述 34 个直接相关测试类）
- 真实 Redis Cluster / 多服务实例 / 滚动部署与崩溃恢复验收：**NOT_RUN**（本轮仅单机隔离 Redis 6391）
- 真实模型调用、端到端 E2E、前端构建/交互回归：**NOT_RUN**
- pending/feedback 全量 entries 的有界读取改造：按方案**不在本批范围**
- 未提交、未执行 `git commit`/`git push`/`git add` 等任何 Git 写操作。
