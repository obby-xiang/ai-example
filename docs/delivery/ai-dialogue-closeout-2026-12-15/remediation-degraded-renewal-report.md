# 原方案偏差整改：degraded 与 64 键续期施工报告

实际施工仓库：`<REPO_ROOT>`（仅 `main` 工作区；未提交、未暂存、未推送）。
施工依据：`.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-degraded-renewal-brief.md`。
独立构建目录：`<WORK_ROOT>/_ai-remediation-targets/degraded-renewal`；日志目录：`<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/`。

## 功能逻辑变化清单

1. **B1 读取缺失 turn 判定 degraded（`ConversationFactStore.load/loadTail/readTurns`）**
   - 变更前行为：`readTurns` 对索引中存在但 HASH 内容缺失（键不存在或首字段 `fact` 为空）的 turn 直接 `continue` 静默丢弃；`load`/`loadTail` 返回的快照无 `degraded` 标记，调用方无法区分“完整空历史”和“内容缺失”。`load` 中 `zCard` 返回 `null` 按 0 处理；`loadTail` 中 `reverseRange` 返回 `null` 按空集合处理。
   - 变更后行为（K3 修订返修后）：`readTurns` 统计缺失并返回 `TurnRead(turns, missing)`；`load`/`loadTail` 在保留并返回已有 turns 的同时设置 `degraded=true`。**仅**在索引/明确 turn id 的 HMGET 正常返回且 `fact` 字段不存在时记为内容缺失 degraded。`zCard/range/reverseRange/executePipelined` 整体 null、预期非空页为空/短页、pipeline 短结果、单项非 List/空/非二元形状、turn fact 或 turnSeq 损坏不可解析、Redis 读取异常均抛 `AiStateUnavailableException`（Redis 异常保留类型）fail-closed，不返回空历史或 degraded 成功；guard/owner/版本冲突保持既有 `FactAccessException` 语义，owner mismatch 仍不可见。零 turn 空索引合法返回空历史且 `degraded=false`。
   - 修改理由：规格 §3.4 “部分 key 缺失但 meta 存在：返回 degraded 标记与已有内容，不得用空内容冒充完整历史”；读取故障与内容缺失必须分开。
   - 保持不变的正常路径：完整历史的 turn 读取、排序、summary/feedback 读取、guard/owner/epoch/version 校验与冲突失败语义不变；未知会话仍返回 `ConversationSnapshot.empty`（`degraded=false`）。
   - 直接测试证据：`ConversationFactStoreDegradedTest`（23 个用例，含缺 HASH/缺 fact/完整/零 turn/版本冲突/guard/owner/整体 null/空页/短页/短 pipeline/单项畸形/损坏 JSON/turnSeq 损坏/Redis 异常/loadTail reverseRange null）；`ConversationFactStoreRealRedisTest` 真实 Lua 用例；全部相关事实测试 183 项通过（见 K3 修订返修证据）。

2. **快照模型新增 `degraded` 分量与贯穿传播（`ConversationSnapshot` → `ConversationSnapshotProjector` → `ConversationViewSnapshot`）**
   - 变更前行为：`ConversationSnapshot` 无 `degraded`；`ConversationViewSnapshot` 无 `degraded`，JSON 不含该字段；投影器无法把事实层部分缺失传给视图快照。
   - 变更后行为：`ConversationSnapshot` 末尾新增 `boolean degraded`（`empty()` 为 `false`）；`ConversationViewSnapshot` 末尾新增 `@JsonProperty("degraded") boolean degraded`，JSON 始终输出该布尔字段；`projectOnce` 传递 `factSnapshot.degraded()`，`applyCandidate` 与 `withPosition` 保留原 `degraded`；空/跳过快照为 `false`；`RedisConversationEventStore.snapshotTemplate` 保留 `degraded`；`ConversationTerminalKernel` 终态快照取 `current.degraded() || factSnapshot.degraded()`；`ResilientChatService` 活动 run 切换快照保留 `base.degraded()`。Snapshot GET 继续调用 `ConversationEventStore.snapshot`，只读单个已物化 JSON 并执行既有 owner/schema/guard/expiry/FINALIZING/meta/Stream 同拍校验；不在 GET 重投影或逐 turn 探测。
   - 修改理由：brief 第 3 条与 K3 修订方案第 2 项要求 degraded 在物化时同源并全链保留，GET 保持单物化读取预算。
   - 保持不变的正常路径：完整内容时均为 `degraded=false`，消息、pending、版本/覆盖序号、run 状态与投影身份不变；JSON 为 additive 字段。
   - 直接测试证据：`ConversationSnapshotProjectorDegradedTest`（投影透传 true/false、applyCandidate/withPosition/snapshotTemplate 保留 true）；`AiControllerConversationSnapshotDegradedTest`；新增 `ConversationSnapshotDegradedRealRedisTest`（真实 Redis 6391：B1 缺失 turn → projector → events.append 物化 → Snapshot API/degraded true 且幸存消息保留、完整事实 false；GET 两次响应一致、不调用 facts.load/投影器、不 append/head/replay、不改变 (version,coveredSeq) 与 stream）。

3. **history API 返回真实 `degraded` 标记（`AiController.history`）**
   - 变更前行为：`GET /api/ai/history/{sessionId}` 响应体只有 `sessionId/count/messages/total/hasMore/revision/nextCursor/feedbacks`，不暴露事实层 degraded。
   - 变更后行为：响应体新增 `degraded: snapshot.degraded()`（布尔）；完整历史返回 `false`，部分 turn 缺失返回 `true`，仍返回已有消息与原有全部字段。
   - 修改理由：brief 第 3 条“history API 若独立组装响应，也必须返回同一真实标记”。
   - 保持不变的正常路径：分页、消息映射、`total`、`revision`、`nextCursor`、`feedbacks` 逻辑不变。
   - 直接测试证据：`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead`（true/false 两段断言通过）。

4. **活动续期恢复 64 键分批、逐键结果与失败关闭（`ConversationFactStore.touchActivity` / `ACTIVITY_TOUCH_SCRIPT`）**
   - 变更前行为：删除前的工作区实现先一次 `ZCARD`，超过硬编码 `ACTIVITY_TOUCH_MAX_TURNS=1000` 直接拒绝（脚本 `-7`），否则一次读取最多 1000 个 turn，把所有键交给单条 Lua 全量续期；脚本仅返回 `{code, effectiveExpiresAt, advanced}`，无逐键结果，Java 不校验逐键结果。
   - 变更后行为：删除 `ACTIVITY_TOUCH_MAX_TURNS` 常量、单 Lua `touchActivityAtomic` 与脚本 `-7` 分支。Java 只读一次 `ZCARD` 得到 `expectedTotal`；按 offset 分页读取，每批最多 64 个 turn 键（`ZRANGE offset offset+63`），每批键为 `meta/turns/guard + 本批 turn:*`，仅首批附加 6 个可选键（`summary/feedback/pending/artifactRefs/snapshot/eventTrim`）；每批脚本参数新增 `ARGV[7]=expectedTotal`，脚本内 `ZCARD(KEYS[2]) ~= expectedTotal` 返回 `-8`。脚本先做全部只读校验（guard `-1`、schema `-3`、expiresAt/now `-2`、expectedTotal `-8`、逐键 PTTL 校验：required 缺失 `-4`、required 裸键 `-5`），仅 `advanced==1` 才 `HSET` meta，仅对需要延长（`target > pttl`）或可选裸键的键执行 `PEXPIRE`，`PEXPIRE` 非 1 返回 `-6`；脚本返回 `{code, effectiveExpiresAt, advanced, r1..rN}`，`r` 为每键 0/1。Java 要求成功结果长度严格等于 `3 + keys.size()` 且每个逐键结果属于 `{0,1}`，否则失败关闭；任一批返回非 0 错误码、结果不完整/逐键结果非法、页为空但 `offset < expectedTotal`（“turn set changed”）均立即抛 `AiStateUnavailableException`，不推进后续页、不返回整体 `RENEWED`。仅当成功批次中发生过 `advanced=1` 才返回 `RENEWED` 及权威 `expiresAt`；均未前移则返回 `THROTTLED` 并保留 `scriptExecuted=true` 语义。
   - 修改理由：brief 第 1/5 条与规格 §3.3：64 键/批、返回并逐键校验、部分失败不得当成功、去除 1000 阈值、保留 optional 语义与并发 turn set 变化校验。
   - 保持不变的正常路径：meta 续期计算（`activity + sessionTtl`、仅在大于 current 时前移）、60s throttle、guard 查询、owner 访问判定、`ownerMeta` 的 guard/权限前置检查、错误码 `-1/-2/-3/-4/-5/-6/-8` 语义与 `"turn set changed"` 文案、首批 6 个可选键、不缩短已有更长 TTL 的行为保持不变；`advanced` 仍由 meta 是否实际前移决定。
   - **K3 修订修正（零 turn turns TTL）**：上一版公式 `(i == 2 and turnCount == 0) or i > 3 + turnCount` 把“零 turn 时 turns 可缺失”和“TTL 档位”混为一谈，曾把存在的零 turn turns 键错误分到 +30min contentGrace；本次拆分为 `missingAllowed`（零 turn turns 可缺失；optional 可缺失）与 `optionalContent`（仅 optional 内容键使用 +30min），turns 键只要存在或裸键修复始终使用 +5min metaGrace。不再是“旧公式保持不变”。
   - 直接测试证据：`ConversationFactStoreActivityTest`（65 turns 2 批、129 turns 3 批、1001 turns 16 批、0 turns 首批 keys/expectedTotal、逐键/失败码/并发 -8/空页/脚本结构/PTTL 不缩短）；`ConversationFactStoreRealRedisTest` 在隔离 Redis 6391 真实 Lua 通过（含 65 turns 真实分批、optional 存在/缺失/裸键、零 turn turns 缺失/存在/裸键、非零 turn turns 缺失拒绝、PTTL 不缩短、并发 -8）。

5. **构造函数签名机械迁移**
   - 变更前行为：`ConversationSnapshot` 12 参数、`ConversationViewSnapshot` 7 参数。
   - 变更后行为：分别增加末尾 `degraded` 参数（13 / 8 参数），未增加兼容重载；当前 main 与 test 构造调用全部迁移。空/测试构造默认传 `false`；从既有 `base/current/snapshot/terminalSnapshot` 派生的位置传源对象的 `degraded` 值。
   - 修改理由：brief 第 4 条“直接迁移当前构造调用与测试，不加兼容重载”。
   - 保持不变的正常路径：除新增字段外对象身份、消息、卡片与版本字段不变。
   - 直接测试证据：主代码全量独立构建编译通过；含所有 `ConversationSnapshot`/`ConversationViewSnapshot` 构造调用的测试文件定向 `javac` 编译退出码 0。

## RED 证据（实现前）

日志：`<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/red-compile.log`、`red-test.log`。

- 测试编译（仅新增/修改相关测试与依赖）退出码 0。
- 运行 5 个测试类/方法集合：`63 tests found, 43 tests successful, 20 tests failed`。
- 其中 16 项为本次整改预期的 RED：
  - `ConversationFactStoreDegradedTest`：5 项缺失 turn 应 `degraded=true` 但为 `false`（`load` 缺 HASH/缺 `fact`、`loadTail` 尾部缺、required 缺、required 不存在）失败；完整历史与版本冲突用例通过。
  - `ConversationFactStoreActivityTest`：10 项分批/逐键/1000 阈值/并发/optional/脚本结构用例失败（旧实现单脚本一次执行、拒绝 1001 turns、无逐键校验、无 expectedTotal 参数、脚本无 `ARGV[7]` 且含 `1000`/`-7`）。
  - `AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead`：`$.data.degraded` 不存在。
- 其余 4 项为 `AiControllerHistoryPayloadTest` 中与本次改动无关的既有失败（`existingFiveFieldsAreUnchanged`、`oldPayloadWithoutToolCallStatesProducesNoField`、`historyDerivesResultViewByToolName`、`envelopeResponseDataIsUnwrappedToPlainMessageInHistory`，均为 toolCall/resultView id 断言与当前并行工作区其他改动不一致），RED 与 GREEN 运行中持续存在，本次未修改这些行为。
- 快照 API 与投影器接线测试在签名/透传接线完成后即已通过；行为 RED 由事实存储 degraded 检测、分批续期与 history 响应测试覆盖。

## GREEN 证据（实现后）

日志：
- 主代码编译：`<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/green-main-compile2.log`（419 源文件，退出码 0；仅有既有废弃/未检查 API 注记）。
- 定向测试编译：`green-test-compile2.log`（退出码 0）。
- 目标测试集合：`green-final-targeted2.log` —— `39 tests found, 39 tests successful, 0 failed`，包含 `ConversationFactStoreDegradedTest`、`ConversationFactStoreActivityTest`、`ConversationSnapshotProjectorDegradedTest`、`AiControllerConversationSnapshotDegradedTest`、`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead`。
- 事实存储与接线回归：`green-final-fact-and-wiring.log` —— `123 tests found, 123 tests successful, 0 failed`（`ConversationFactStoreTest`、`ConversationFactStoreArtifactRefTest`、`ConversationFactStoreCreateDueTest`、`ConversationFactStoreSummaryTest`、`ConversationFactClaimTakeoverRaceTest`、`ConversationFactPendingClaimGateTest`、`ConversationPurgeGuardTest`、`ConversationFactStoreDegradedTest`、`ConversationFactStoreActivityTest`、`ConversationSnapshotProjectorDegradedTest`、`AiControllerConversationSnapshotDegradedTest`）。
- `AiControllerHistoryPayloadTest` 全类：`green-history-payload.log` —— `26 found, 22 successful, 4 failed`，4 项失败与 RED 中既有无关失败相同；新增 degraded 用例通过。
- 构造调用编译检查：`green-constructor-calls-compile.log`（所有含 `new ConversationSnapshot(` / `new ConversationViewSnapshot(` 的测试文件定向编译退出码 0）。
- 真实 Redis 类：`real-redis-not-run.log` —— `ConversationFactStoreRealRedisTest` 9 tests found / 9 aborted（`Assumptions` 因缺少 `-Dai.test.redis.port` 跳过；本机仅发现 `127.0.0.1:6379` 监听，测试与 brief 均禁止使用 6379，无可用隔离 Redis 实例，故如实 NOT_RUN，未伪造 PASS）。

## 修改文件

生产代码：
- `backend/src/main/java/com/example/configmgr/ai/fact/ConversationSnapshot.java`
- `backend/src/main/java/com/example/configmgr/ai/fact/ConversationFactStore.java`
- `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java`
- `backend/src/main/java/com/example/configmgr/ai/run/ConversationViewSnapshot.java`
- `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- `backend/src/main/java/com/example/configmgr/ai/run/RedisConversationEventStore.java`（构造签名迁移 + snapshotTemplate 保留 degraded）
- `backend/src/main/java/com/example/configmgr/ai/run/ConversationTerminalKernel.java`（构造签名迁移 + 终态 degraded 合并）
- `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`（构造签名迁移 + 保留 base.degraded）

测试代码（新增/行为与接线）：
- `backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreDegradedTest.java`（新增）
- `backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreActivityTest.java`（重写为 64 键分批与逐键失败关闭测试）
- `backend/src/test/java/com/example/configmgr/ai/run/ConversationSnapshotProjectorDegradedTest.java`（新增）
- `backend/src/test/java/com/example/configmgr/ai/web/AiControllerConversationSnapshotDegradedTest.java`（新增）
- `backend/src/test/java/com/example/configmgr/ai/web/AiControllerHistoryPayloadTest.java`（新增 degraded 标记用例 + 构造签名迁移）
- `backend/src/test/java/com/example/configmgr/ai/run/B1TestFactStore.java`（degraded 可控开关 + 构造签名迁移）
- `backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreRealRedisTest.java`（保留未改动）

机械构造签名迁移（测试调用点）：
- `backend/src/test/java/com/example/configmgr/ai/context/ModelCallPreparerTest.java`
- `backend/src/test/java/com/example/configmgr/ai/gate/ConfirmGateFrontendClaimGateTest.java`
- `backend/src/test/java/com/example/configmgr/ai/gate/ParkedFrontendExpiryTest.java`
- `backend/src/test/java/com/example/configmgr/ai/gate/ToolIdempotencyTest.java`
- `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerHistoryTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/B7RuntimePrepareWiringTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/LiveB1MessageIdentityTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/MultiCardParkResumeTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/RecoveryCoordinatorContinuationClaimTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/RecoveryCoordinatorExecuteAuthorityTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/RecoveryCoordinatorExecuteTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/RecoveryCoordinatorRepairCTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/ResilientChatServiceArtifactProjectionTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/ResilientChatServiceProjectionWiringTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterRecoveryTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/ClusterSlotTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/ContextFrameWiringTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/ConversationEventKernelRealRedisTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/B6Batch2ARealRedisTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/B6CoreReadSideRealRedisTest.java`
- `backend/src/test/java/com/example/configmgr/ai/tool/ToolResultDualChannelContractTest.java`
- `backend/src/test/java/com/example/configmgr/ai/web/AiControllerChatClaimTest.java`
- `backend/src/test/java/com/example/configmgr/ai/web/AiControllerFailureOwnershipOrderTest.java`
- `backend/src/test/java/com/example/configmgr/ai/web/B7ContextEndpointTest.java`
- `backend/src/test/java/com/example/configmgr/perf/production/ConversationEventTerminalScenario.java`
- `backend/src/test/java/com/example/configmgr/perf/production/ConversationRecoveryDecisionTerminalScenario.java`

## 未执行边界与说明

- **真实 Redis 测试未执行（NOT_RUN）**：`ConversationFactStoreRealRedisTest`（含 optional 键缺失续期、零 turn optional 缺失、optional 键存在续期、并发 turn set 变化 `-8` 用例）需要 `-Dai.test.redis.port` 指向隔离 Redis 实例并禁止 6379；本机只检测到共享 `127.0.0.1:6379`，无可用隔离实例/可用的独立 `redis-server`，9 个用例全部因 `Assumptions` 中止（aborted），未记录为 PASS。同理，`B6Batch2ARealRedisTest`/`B6CoreReadSideRealRedisTest`/`ConversationEventKernelRealRedisTest` 等需要隔离 Redis 的测试未执行。
- **全量测试未执行**：工作区存在并行未提交改动，当前全量测试编译在无关文件 `perf/production/KbCorpusScenario.java`、`KbGenerationPruneScenario.java` 仍缺少 `KbCache` 符号（3 个错误），因此未执行全量测试；本次仅按独立构建目录编译 main 全量源码并定向编译/运行直接相关测试与既有事实存储回归测试。
- **无关既有失败**：`AiControllerHistoryPayloadTest` 中 4 个既有用例（toolCall id/resultView id 断言）在当前并行工作区持续失败，与本次 degraded/续期改动无关，未修改。
- 未修改 append Lua、投影消息身份、启动扫描、旧 session 锚点、版本方案；未提交、未暂存、未推送；未触碰前端代码。

## K3 修订返修（2026-12-15，四项闭合）

### 本轮功能逻辑变化清单补充

1. **读取失败与内容缺失分离**：`ConversationFactStore.load/loadTail/readTurns/readTailTurns/readTurnsPagewise`：整体 null（`zCard/range/reverseRange/executePipelined`）、预期非空页为空/短页、pipeline 短/长结果、单项非 List/空/非二元形状、turn fact/turnSeq 损坏 JSON 或数值、Redis 读取异常均 fail-closed 抛出（损坏/形状/short 为 `AiStateUnavailableException`，Redis 异常保持原类型），不返回空历史或 degraded 成功；仅正常 HMGET 明确返回 fact 不存在时记为内容缺失 degraded。零 turn 空索引仍合法 `degraded=false`；owner mismatch 仍不可见；guard/版本冲突语义不变。
2. **Snapshot 物化同源与 GET 预算**：Snapshot GET 继续走 `ConversationEventStore.snapshot` 单物化 JSON 与既有同拍校验；`degraded` 在物化时携带并保留。新增真实链测试与 GET 预算/协议测试（不读 B1、不调投影器、不追加/读取事件流、不改变 `(version,coveredSeq)`）。
3. **零 turn turns 键 TTL**：旧公式曾把零 turn turns 错分到 +30min contentGrace；现拆分 `missingAllowed` 与 `optionalContent`，turns 存在/裸键修复始终 +5min metaGrace，optional 内容键 +30min；保留零 turn turns/optional 可缺失语义与 PTTL 只增不减。
4. **保持范围**：未改 64 键/expectedTotal/逐键结果/失败页不推进机制，未改 append CAS/消息身份；未新增生产者。

### 本轮实际命令与结果

- 隔离 Redis：`127.0.0.1:6391` 经 RESP `PING` 返回 `+PONG`；全程未使用 6379。
- 主代码实际编译（独立 target `<WORK_ROOT>/_ai-remediation-targets/degraded-renewal/classes`，419 源文件，`javac -parameters`）：退出码 0；日志 `<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/remediation2-main-compile-params.log`。
- 受影响测试编译（35 个含 `new ConversationSnapshot(` / `new ConversationViewSnapshot(` 的构造迁移文件 + 全部 `ai.fact` 测试 + 新增真实链测试 + 测试工具）：退出码 0；日志 `<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/remediation2-affected-compile.log`。
- **RED**（真实行为失败）：`java -Dai.test.redis.port=6391 ... RunTests ConversationFactStoreDegradedTest ConversationFactStoreActivityTest ConversationFactStoreRealRedisTest ConversationSnapshotDegradedRealRedisTest` -> `65 tests found / 51 successful / 14 failed`；失败为 11 个新读取 fail-closed 用例（null/空页/短页/短 pipeline/单项畸形/损坏 JSON/turnSeq/loadTail）、1 个脚本旧公式断言、2 个真实 Lua 零 turn turns 被错误置于 +30min；日志 `<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/red-remediation2.log`。
- **GREEN（目标与全部事实/快照测试）**：
  - 命令：`java -Dai.test.redis.port=6391 ... RunTests <全部 ai.fact 测试 + ConversationSnapshotProjectorDegradedTest + AiControllerConversationSnapshotDegradedTest + ConversationSnapshotDegradedRealRedisTest + AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead>` -> `183 tests found / 183 successful / 0 failed`；日志 `<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/green-remediation2-all-fact.log`。
  - 真实 Lua 测试已实际执行（`ConversationFactStoreRealRedisTest` 全部通过，含 65 turns 真实分批、optional 存在/缺失/裸键、零 turn turns 缺失/存在/裸键、非零 turn turns 缺失拒绝、PTTL 不缩短、并发 -8）；日志同上及 `green-remediation2-02.log`（121/121）。
  - 真实链/预算：`ConversationSnapshotDegradedRealRedisTest` 在 6391 上全部通过（物化前缺 turn → projector degraded true 且幸存消息保留 → events 物化 → Snapshot API；完整事实 false；GET 两次同字节、不调用 facts.load/投影器、不新增事件/head/replay、position 不变）。
- **额外回归与归类**：`ConversationEventKernelRealRedisTest + B6CoreReadSideRealRedisTest` -> 31 found / 29 successful / 2 failed；2 项失败均在 `B6CoreReadSideRealRedisTest`（`projectorToolPayloadsUseAiJsonUtilsDisplaySemantics` 与 `canonicalJsonUsesProtocolWriterAndSerializationFailureFailsClosed`），为并行消息身份/canonical toolCallId 改动后的旧快照投影断言，与本次 degraded/续期/读取 fail-closed 改动无关，未修改这些消息身份行为；日志 `<WORK_ROOT>/_ai-remediation-logs/degraded-renewal/green-remediation2-event-chain.log`。

### 本轮修改文件

- 生产：`backend/src/main/java/com/example/configmgr/ai/fact/ConversationFactStore.java`
- 测试：
  - `backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreDegradedTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreActivityTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/fact/ConversationFactStoreRealRedisTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/run/ConversationSnapshotProjectorDegradedTest.java`
  - 新增 `backend/src/test/java/com/example/configmgr/ai/web/ConversationSnapshotDegradedRealRedisTest.java`
- 报告：本文件。

### NOT_RUN / 边界

- 真实 Redis Cluster/多实例、滚动部署、性能压测 NOT_RUN（仅单机隔离 6391 真实 Lua 已跑）。
- 全量测试（全部 779 个测试源码/其他并行域）NOT_RUN；仅编译 419 生产源文件 + 35 个构造迁移文件及全部受影响测试，并运行上述事实/快照/事件链测试。未把定向 183/183 外推为全量绿。
- `B6CoreReadSideRealRedisTest` 上述 2 个并行消息身份断言失败未修复（不在本批范围）。
- Checkstyle/PMD/IDEA Reformat、`development-standards-review.json`、git 写/提交/推送 NOT_RUN（按要求不 git 写）。


## 最终收口（当前最新源码：HEAD 446df0a3 + 当前工作树多批次改动上的 degraded-only 验证）

### 功能逻辑变化清单补充

1. **`ConversationFactStore.load`/`loadTail` meta null 失败关闭（本轮新增）**
   - 变更前行为：`redis.opsForHash().entries(metaKey)` 返回 `null` 时与真实空 Map 合并判断 `meta == null || meta.isEmpty()`，按空 meta 走 absent（`ConversationSnapshot.empty`）或 `turns` 键存在时 `FactAccessException.expired()`。
   - 变更后行为：`meta == null` 时立即 `factReadFailure(conversationId, "meta entries returned null")`（WARN + `AiStateUnavailableException`）失败关闭；只有真实空 Map 才保留原 absent/expired/owner 语义；`load` 与 `loadTail` 同步修改。
   - 修改理由：原批准方案“整体 null 必须失败关闭”的直接边界；Redis 读取结果缺失不能被解释为“会话不存在/已过期”。
   - 保持不变的正常路径：真实空 Map、owner mismatch、expired/purge guard、版本冲突、degraded 判定与既有读取正路径不变。
   - 直接测试证据：`ConversationFactStoreDegradedTest` 新增 `loadFailsClosedWhenMetaEntriesReturnsNull`、`loadTailFailsClosedWhenMetaEntriesReturnsNull`、`loadAndLoadTailKeepAbsentSemanticsWhenMetaEntriesIsEmptyMap`。

2. **Snapshot GET 两阶段预算断言拆分（仅测试修正，无生产 Controller 改动）**
   - 变更前行为：`ConversationSnapshotDegradedRealRedisTest` 对 `factsSpy` 使用 `verifyNoInteractions(factsSpy, projector)`，把整个 HTTP GET 的 `FactStore` 交互误当作投影预算。
   - 变更后行为：测试改用合法正十进制会话 id 并通过真实 `SessionActivityService`（固定 `RedisSessionClock`）执行 R34 活动入口；分别断言：
     - Snapshot 投影读取阶段：`eventsSpy.snapshot(cid)` 调用 2 次；`factsSpy.load`、`loadTail` 从未调用；`redisSpy.executePipelined` 从未调用（不读 turn fact 批）；projector 无交互；`eventsSpy.append/head/replay` 从未调用；`(version, coveredSeq)` 与 stream 长度不变；两次响应字节一致且 `degraded=true`、幸存消息保留。
     - R34 续期阶段：单独验证 `activity.recordUserActivity(cid)` 以 `times(2)` 被调用，`factsSpy.ownerAccess` 与 `factsSpy.touchActivity` 各 `times(2)` 被调用（真实续期入口合法使用 FactStore；缺失 turn 导致 touch 失败仅按既有 WARN 记录，不影响 Snapshot 响应）。
   - 修改理由：按批准方案与补充裁决，投影读取预算与 R34 活动续期分账；不得删除生产 Controller 活动续期。
   - 保持不变的正常路径：Controller 生产调用顺序未改动；degraded/JSON wire/TTL 断言均未放宽。

### RED / GREEN（独立 target：`<WORK_ROOT>/_ai-remediation-targets/degraded-final`）

- 隔离 Redis：`127.0.0.1:6391`；未使用 6379，未复用 `backend/target`。
- **RED（meta-null 测试）**：`<WORK_ROOT>/_ai-remediation-logs/degraded-final/red-meta-null.log`
  - 先补测试后运行 `ConversationFactStoreDegradedTest`：**28 tests found, 26 successful, 2 failed**；失败为 `loadFailsClosedWhenMetaEntriesReturnsNull` 与 `loadTailFailsClosedWhenMetaEntriesReturnsNull`（旧代码未抛异常）；空 Map 对照用例通过。
- **GREEN**：
  - `green-meta-null.log`：生产最小修改后重编译（423 个 main source files + 794 个 test source files）并运行 `ConversationFactStoreDegradedTest`：**28 tests, 0 failures, 0 errors, BUILD SUCCESS**。
  - `green-degraded-realredis.log`：`ConversationSnapshotDegradedRealRedisTest` 在 6391 实际运行：**3 tests, 0 failures, 0 errors, BUILD SUCCESS**（含 R34 两阶段预算断言）。
  - `green-degraded-all.log`：当前最新源码重编译并运行 degraded 全部受影响测试 + 真实 Redis 6391：**196 tests, 0 failures, 0 errors, BUILD SUCCESS**。覆盖：
    - `ArtifactRefTest` 6、`ConversationFactClaimTakeoverRaceTest` 4、`ConversationFactPendingClaimGateTest` 1、`ConversationFactStoreActivityTest` 25、`ConversationFactStoreArtifactRefTest` 10、`ConversationFactStoreCreateDueTest` 4、`ConversationFactStoreDegradedTest` 28、`ConversationFactStorePurgeTest` 20、`ConversationFactStoreRealRedisTest` 20（真实 Lua 在 6391 实际执行）、`ConversationFactStoreSummaryRealRedisTest` 1、`ConversationFactStoreSummaryTest` 10、`ConversationFactStoreTest` 50、`ConversationPurgeGuardTest` 7、`ConversationSnapshotProjectorDegradedTest` 4、`AiControllerConversationSnapshotDegradedTest` 2、`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead` 1、`ConversationSnapshotDegradedRealRedisTest` 3。
  - 本轮 196 项运行无其他域失败项；不将定向 196 外推为全量测试通过。

### 最终 degraded-only 证据包（35 文件，含机械构造迁移与新增测试）

- `review-packages/remediation-degraded-final.diff` 与 `review-packages/remediation-degraded-final.stat` 已重生成：**35 files changed, 1755 insertions(+), 183 deletions(-)**，基线为当前 HEAD `446df0a3`（含已提交 Track A），仅保留 degraded 批次相对 HEAD 的增量。
- 共享生产文件逐 hunk 归属：
  - `ConversationFactStore.java`：保留 meta-null 失败关闭、load/loadTail degraded 传播、`ACTIVITY_TOUCH_SCRIPT` 64 键/TTL/逐键结果/expectedTotal、`touchActivityBatched`/`activityTurnPage`/`activityKeys`（审查包已剔除 SCAN 该批的 `runCountKey`/`runsKey` 键位与 `runCountKeyIndex`/`runsKeyIndex` 脚本逻辑）、活动结果逐键校验与 `-8`；剔除 SCAN 的 create key/count 初始化、`currentEpochGuarded`、purge run-index 校验/删除顺序、`runsKey`/`runCountKey`/`purgeScanCursorKey` 方法等 hunk。
  - `ConversationSnapshotProjector.java`：仅保留 5 个 `new ConversationViewSnapshot(..., false/base.degraded()/factSnapshot.degraded())` 构造迁移与 degraded 传播 hunk；剔除 Track B 消息身份/工具身份 hunk。
  - `ConversationTerminalKernel.java`：仅保留终态快照 `..., current.degraded() || factSnapshot.degraded());` 一行 hunk；剔除 runLeaseOwner/cardOverrides/active 合并等其它批 hunk。
  - `ConversationViewSnapshot.java`：仅保留 `degraded` 分量与 `withPosition` 保留 hunk；剔除 D21 `tabId` 与 ViewPart 并行 hunk。
  - `RedisConversationEventStore.java`：仅保留 3 处 Snapshot `false`/`snapshot.degraded()` 构造迁移 hunk；剔除 SCAN/run-index/EXPIRED/purge 等其它 hunk。
  - `ResilientChatService.java`：仅保留活动 run 切换 `base.degraded()` 构造迁移 hunk；剔除其它批 hunk。
  - `AiController.java`：仅保留 history 响应 `body.put("degraded", snapshot.degraded())` hunk；剔除健康检查/异常/SCAN 等其它 hunk。
  - `ConversationSnapshot.java`：degraded 分量与 `empty()` 完整迁移。
- 测试归属：
  - 完整 retained degraded 新/行为测试：`ConversationFactStoreDegradedTest`、`ConversationFactStoreActivityTest`、`ConversationFactStoreRealRedisTest`、`ConversationSnapshotProjectorDegradedTest`（新）、`AiControllerConversationSnapshotDegradedTest`（新）、`ConversationSnapshotDegradedRealRedisTest`（新，含本轮两阶段预算修改）、`B1TestFactStore`；其中 ActivityTest/RealRedisTest/DegradedRealRedisTest 在审查包中剔除了 SCAN `runsKey/runCountKey/purgeScanCursorKey` 键期望与清理耦合行（当前共享工作树保留这些行以配合 SCAN 批，degraded-only 包不混入）。
  - 机械构造迁移（相对 HEAD 确实存在 `ConversationSnapshot`/`ConversationViewSnapshot` 构造调用的测试文件，仅保留构造参数迁移 hunk 或由 HEAD 目标自动补 `false`）：`ModelCallPreparerTest`、`SpToolCallingManagerHistoryTest`、`B6Batch2ARealRedisTest`、`B6CoreReadSideRealRedisTest`、`B7RuntimePrepareWiringTest`、`ClusterSlotTest`、`ConversationEventKernelRealRedisTest`、`IdentityTrackARegressionTest`（仅 constructor hunk，剔除 ProjectionInput/TerminalKernel 等其它批 hunk）、`MultiCardParkResumeTest`、`RecoveryCoordinatorExecuteAuthorityTest`、`RecoveryCoordinatorExecuteTest`、`RecoveryCoordinatorRepairCTest`、`ResilientChatServiceArtifactProjectionTest`、`ResilientChatServiceProjectionWiringTest`、`AiControllerChatClaimTest`、`AiControllerFailureOwnershipOrderTest`、`B7ContextEndpointTest`、`ConversationEventTerminalScenario`、`ConversationRecoveryDecisionTerminalScenario`。
  - `AiControllerHistoryPayloadTest.java`：仅保留新增 `historyExposesDegradedFlagForPartialFactRead` hunk；剔除 Track B/并行 live archive 等 hunk。
  - 原任务清单中在 HEAD 无 `ConversationSnapshot`/`ConversationViewSnapshot` 构造调用、仅由其它并行批次新增 helper/test 构造（如 `ConfirmGateFrontendClaimGateTest`、`ParkedFrontendExpiryTest`、`ToolIdempotencyTest`、`ContextFrameWiringTest`、`RecoveryCoordinatorContinuationClaimTest`、`ToolResultDualChannelContractTest`、`LiveB1MessageIdentityTest`、`SseChatEmitterRecoveryTest` 等）的文件不属于 degraded 相对 HEAD 的构造迁移，未整文件混入最终包；当前共享工作树中它们的构造调用已带 degraded 参数，归属对应并行批。
- 最终包不包含 D21（`tabId`/`applyProtocolFields`）、SCAN（`ScanOptions`/`runIndex`/`runCountKey`/`runsKey`/`purgeScanCursorKey`）、Track B 消息身份（`toolModelIds` 等）、KB、G4 的 hunk；前端文件不在本包。

### NOT_RUN / 边界（最终收口）

- 全量后端测试套件 NOT_RUN；仅运行上述 degraded 受影响测试 196 项与真实 Redis 6391 用例，未外推全量。
- 真实 Redis Cluster/多实例滚动/性能压测 NOT_RUN（仅单机隔离 6391）。
- 真实模型/浏览器 E2E/前端 NOT_RUN。
- Checkstyle/PMD/IDEA Reformat、`development-standards-review.json`、git 写/提交/推送 NOT_RUN（按要求不 git 写）。


## 最终 DS 阻断收口（load ≤50 行）与 pure post-image 证据

### 纯结构变化与方法长度自查

- 仅处理 `backend/src/main/java/com/example/configmgr/ai/fact/ConversationFactStore.java` 的方法长度阻断：按“缺失/空 meta 与 owner 校验”职责提取私有 helper `requireOwnedMeta(String conversationId, TenantUser owner)`，`load` 与 `loadTail` 共用。
- 行为顺序保持逐字等价：`checkGuard` → `opsForHash().entries(metaKey)` → `meta == null` 时 WARN + `AiStateUnavailableException` → `meta.isEmpty()` 时 `turnsKey` 存在抛 `expired` 否则返回空 `ConversationSnapshot` → `!owns(meta, owner)` 返回空快照；随后 schema/epoch/version/turn/degraded/guard/versionAfter/feedback 逻辑不变；无功能变化。
- 方法长度自查（含签名与闭合括号）：
  - `load(String conversationId)`：**41 行**（HEAD 47 行，上一版 51 行越界已闭合；≤50）。
  - `loadTail(String conversationId, int maxTurns, Set<String> requiredTurnIds)`：**28 行**（≤50）。
  - `requireOwnedMeta(...)`：**17 行**（≤50）。
  - `verifyVersionAfter(...)`：**10 行**（≤50）。
- 圈复杂度自查：`requireOwnedMeta`（if/else 分支约 6）、`load`（约 10）、`loadTail`（约 6）均 ≤20；未做其它重构。

### 共享工作树当前源码测试（非 pure 包）

- 独立 target：`<WORK_ROOT>/_ai-remediation-targets/degraded-pure/current`（仓外 pom 指向当前共享工作树，target 为 `.../degraded-pure/current/target`）；日志目录 `<WORK_ROOT>/_ai-remediation-logs/degraded-pure/`；隔离 Redis `127.0.0.1:6391`；未共享 `backend/target`，未使用 6379。
- `current-196.log`：当前共享工作树最新源码（含 Track A 已提交、SCAN/D21 等工作树改动及本轮 helper）实际编译并运行 196 项 degraded 受影响测试 + 真实 Redis 6391：
  - **196 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**。
  - 明细：`ArtifactRefTest` 6、`ConversationFactClaimTakeoverRaceTest` 4、`ConversationFactPendingClaimGateTest` 1、`ConversationFactStoreActivityTest` 25、`ConversationFactStoreArtifactRefTest` 10、`ConversationFactStoreCreateDueTest` 4、`ConversationFactStoreDegradedTest` 28、`ConversationFactStorePurgeTest` 20、`ConversationFactStoreRealRedisTest` 20（6391 真实 Redis）、`ConversationFactStoreSummaryRealRedisTest` 1（6391）、`ConversationFactStoreSummaryTest` 10、`ConversationFactStoreTest` 50、`ConversationPurgeGuardTest` 7、`ConversationSnapshotProjectorDegradedTest` 4、`AiControllerConversationSnapshotDegradedTest` 2、`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead` 1、`ConversationSnapshotDegradedRealRedisTest` 3（6391）。
- 该结果仅代表共享工作树，不能冒充 pure post-image 结果。

### pure post-image 尝试与最小缺失依赖（如实报告，未完成运行）

- 纯源码目录：`<WORK_ROOT>/_ai-remediation-worktrees/degraded-pure-postimage`（`git archive HEAD`，HEAD=`446df0a388b1c96ea311278ddd7a9eaf47890336` 后应用更新后的 35 文件 `remediation-degraded-final.diff`；`pure-patch-dryrun.log` 与 `pure-patch-apply.log` 均为成功）。
- pure 构建 target：`<WORK_ROOT>/_ai-remediation-targets/degraded-pure/pure`（pom 源目录全部指向干净 post-image 目录）；日志：`<WORK_ROOT>/_ai-remediation-logs/degraded-pure/pure-196.log`。
- 实际编译结果：**main 编译成功（418 source files）**；**testCompile 763 source files 失败，196 项 pure 测试 NOT_RUN**（未伪造通过，未以共享工作树结果替代）。最小缺失依赖分类如下：
  1. **HEAD 基线自身测试与已提交生产 API 失配（非 degraded 包，来自其它未提交工作树批次）**：
     - `PendingCardFact` 已为 `long createdAtMs`，但 HEAD 多个测试仍传 `Instant`：`ConversationFactClaimTakeoverRaceTest:171`、`ConversationFactPendingClaimGateTest:104`、`ConversationEventKernelRealRedisTest:377/379/580`、`CreateEntryHitlProtectionTest:1420`、`MultiCardParkResumeTest:225/276/340`、`RecoveryCoordinatorCollaboratorContractTest:139`、`RecoveryCoordinatorDecisionConflictTest:67/108/138/156`、`RecoveryCoordinatorExecuteAuthorityTest:612/774`、`RecoveryCoordinatorExecuteTest:821`、`RecoveryCoordinatorRepairCTest:482`、`RecoveryCoordinatorTest:579`、`ConversationEventTerminalScenario:360/362/364`、`ConversationRecoveryDecisionTerminalScenario:192`。共享工作树中这些测试已有 `.toEpochMilli()` 等未提交迁移，不在 degraded 35 文件包内。
     - `ProductionCommandMetrics` 在 HEAD 为 `final class`，HEAD 的 `CommandObservation` 却继承它并调用当前未提交工作树才有的成员（`onCommandStarted`/`onCommandFailed` 等）；共享工作树 `ProductionCommandMetrics.java` 的非 `final`/成员扩展示其它批次未提交改动，不在 degraded 包内。
  2. **degraded 机械构造迁移在纯包中的缺口**：HEAD `RecoveryCoordinatorDecisionConflictTest.java:120/180` 仍有两处 12 参 `new ConversationSnapshot(...)`，当前 35 文件包未包含该文件的构造迁移（若加入会改变“仍只能含35文件”约束）；该文件在当前共享工作树已含 `, false` 迁移。
- 由于上述最小缺失依赖，pure post-image 无法完成 `testCompile` 与 196 项运行；按要求停止，未继续以任何共享工作树改动填补 pure 源目录，pure 结果标记 **NOT_RUN**。

### 最终包与本轮结论

- `review-packages/remediation-degraded-final.diff` / `.stat` 已重生成：**35 files changed, 1765 insertions(+), 181 deletions(-)**；仍只含 35 文件 degraded hunk，未带入 D21/SCAN/Track B/KB/G4（`load`/`loadTail` 现通过 `requireOwnedMeta` 收敛，diff 中可见 `requireOwnedMeta` 与 meta-null WARN/异常分支）。
- 本轮共享工作树 196 项 GREEN（6391 真实 Redis）已实测；pure post-image 仅 main 编译成功，测试编译因上述不属于 degraded 包的基线/并行依赖失败，pure 196 项为 NOT_RUN。
- 其余 NOT_RUN 边界保持：全量后端测试、Redis Cluster/多实例/滚动/性能压测、真实模型/浏览器 E2E/前端、Checkstyle/PMD/IDEA Reformat、规范指纹、git 写操作均未执行。


## 最终包完整性返修（RecoveryCoordinatorDecisionConflictTest 构造迁移纳入 + pure 分区证据）

### 最终包与构造完整性

- 最终包：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/review-packages/remediation-degraded-final.diff` / `.stat`
- 当前统计：**36 files changed, 1771 insertions(+), 201 deletions(-)**（在上一版 35 文件基础上仅新增 `RecoveryCoordinatorDecisionConflictTest.java` 的 2 处构造参数迁移 hunk：`2 insertions / 2 deletions`；此前遗漏的 `ConversationFactStore.load/loadTail` 改用 helper 的 hunk 亦已正确收录，无 D21/SCAN/Track B/KB/G4 hunk）。
- `RecoveryCoordinatorDecisionConflictTest.java` 纳入内容仅为 `:120` 与 `:180` 两处 `new com.example...ConversationSnapshot(...)` 末尾补 `, false`，不包含该文件 Track B 或其它任何 hunk。
- HEAD 构造完整性核对：对纯 post-image 全仓 `backend/src/main` 与 `backend/src/test` 所有 `new ConversationSnapshot(...)` / `new ConversationViewSnapshot(...)`（含全限定名与跨行调用）做参数个数扫描，期望分别为 13 / 8；结果 **0 处遗漏**（全部调用已迁移）。

### 共享工作树 196 项（当前源码，非 pure）

- target：`<WORK_ROOT>/_ai-remediation-targets/degraded-pure/current`；日志：`<WORK_ROOT>/_ai-remediation-logs/degraded-pure/current-196.log`；Redis 6391。
- **196 tests, 0 failures, 0 errors, BUILD SUCCESS**（详情见上一节；仍为共享多批次工作树结果，不冒充 pure）。

### pure post-image（HEAD 446df0a3 + 36 文件最终包）

- 纯源码目录：`<WORK_ROOT>/_ai-remediation-worktrees/degraded-pure-postimage`（重新 `git archive HEAD` 后应用最终 36 文件 diff；`pure-patch-apply.log` 成功）。
- pure Maven target：`<WORK_ROOT>/_ai-remediation-targets/degraded-pure/pure`；日志目录 `<WORK_ROOT>/_ai-remediation-logs/degraded-pure/`；Redis 6391；未使用 6379/共享 `backend/target`。
- **main 编译**：418 source files，成功（`pure-196.log`、`pure-excluded-191.log`、`pure-direct-105.log` 均显示 main 编译成功）。
- **无排除 testCompile**：`pure-196.log` 失败于 HEAD 基线/其它未提交批次造成的测试源码失配：
  - `PendingCardFact` 的 `long createdAtMs` 与 HEAD 多测试文件仍传 `Instant` 失配（`ConversationFactClaimTakeoverRaceTest`、`ConversationFactPendingClaimGateTest`、`ConversationEventKernelRealRedisTest`、`CreateEntryHitlProtectionTest`、`MultiCardParkResumeTest`、`RecoveryCoordinatorCollaboratorContractTest`、`RecoveryCoordinatorDecisionConflictTest`、`RecoveryCoordinatorExecuteAuthorityTest`、`RecoveryCoordinatorExecuteTest`、`RecoveryCoordinatorRepairCTest`、`RecoveryCoordinatorTest`、`ConversationEventTerminalScenario`、`ConversationRecoveryDecisionTerminalScenario`）。
  - `ProductionCommandMetrics` 在 HEAD 为 final 且缺少当前 `perf/production/CommandObservation` 期望成员（由其它未提交批次修改 `ProductionCommandMetrics`/`CommandObservation` 解决）。
  - 这些均按主控裁决不属于 degraded，不得混入本包；HEAD 的 `RecoveryCoordinatorDecisionConflictTest` 两处 `ConversationSnapshot` 构造迁移已在本包修复。
- **明确 testExcludes（pure target pom，仅仓外）**：
  - 编译失败文件/隐式 sourcepath 依赖闭包：`**/perf/production/*.java`（包含 `CommandObservation`、`ConversationEventTerminalScenario`、`ConversationRecoveryDecisionTerminalScenario` 及其引用的 perf harness 文件；理由：上述 HEAD 基线/其它批次失配，非 degraded，且不在 degraded 196 直接测试集合）。
  - 直接编译失败测试：`ConversationFactClaimTakeoverRaceTest.java`、`ConversationFactPendingClaimGateTest.java`、`ConversationEventKernelRealRedisTest.java`、`CreateEntryHitlProtectionTest.java`、`MultiCardParkResumeTest.java`、`RecoveryCoordinatorCollaboratorContractTest.java`、`RecoveryCoordinatorDecisionConflictTest.java`、`RecoveryCoordinatorExecuteAuthorityTest.java`、`RecoveryCoordinatorExecuteTest.java`、`RecoveryCoordinatorRepairCTest.java`、`RecoveryCoordinatorTest.java`。
- **pure 排除后完整尝试**（`pure-excluded-191.log`，实际 test-compile 715 files 成功，实际运行 **187 tests, 13 failures**）：
  - 实际计数 187 = 196 减去被排除的 `ConversationFactClaimTakeoverRaceTest` 4 项与 `ConversationFactPendingClaimGateTest` 1 项，并因 HEAD `ConversationFactStorePurgeTest` 为 16 项（共享工作树为 20 项）少 4 项；不写作完整 196。
  - 13 项失败全部为 HEAD 基线 purge/run-index 与工作树未提交 SCAN 批差异：`ConversationFactStoreTest` 10、`ConversationFactStorePurgeTest` 2、`ConversationFactStoreArtifactRefTest` 1（失败路径 `purgeFactKeys → perRunKernelKeys` / delete 返回，属非 degraded 基线依赖）。
- **pure 可真实编译的 degraded 直接/事实/快照测试运行**（`pure-direct-105.log`）：
  - 在 pure target 排除上述非本批基线类后，运行 11 个 degraded 直接/事实/快照测试类：
    `ConversationFactStoreCreateDueTest` 4、`ConversationFactStoreSummaryTest` 10、`ConversationFactStoreDegradedTest` 28、`ConversationFactStoreActivityTest` 25、`ConversationFactStoreRealRedisTest` 20（6391 真实 Redis）、`ConversationFactStoreSummaryRealRedisTest` 1、`ConversationPurgeGuardTest` 7、`ConversationSnapshotProjectorDegradedTest` 4、`AiControllerConversationSnapshotDegradedTest` 2、`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead` 1、`ConversationSnapshotDegradedRealRedisTest` 3（6391 真实 Redis）。
  - 实际结果：**105 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**（pure post-image，未排除后冒充 196 项）。
- pure 观察：`ConversationFactStoreRealRedisTest` 20 项全部真实通过，含 65 键分批、optional/零 turn turns 裸键、并发 -8 等；`ConversationSnapshotDegradedRealRedisTest` 3 项全部通过，含 R34 两阶段预算断言。

### NOT_RUN / 边界

- 纯 post-image 完整 196 项：NOT_RUN（compile-excluded 测试文件未编译，另有 13 项 HEAD 基线 purge 测试失败，均非 degraded 可直接结论）。
- 全量后端测试、真实 Redis Cluster/多实例/滚动/性能压测、真实模型/浏览器 E2E/前端、Checkstyle/PMD/IDEA Reformat、规范指纹、git 写/提交/推送均 NOT_RUN。


## K3 终审阻断修正：剔除三处非本批内容并重验（最终包 36 文件）

### 修正范围与最终包

- 基准 HEAD：`446df0a388b1c96ea311278ddd7a9eaf47890336`（K3 终审固定基线；施工期间共享仓 HEAD 因其它批次提交推进，但本包保持相对该基线的 36 文件 degraded 包内容，未混入其它已提交批次）。
- 审查包：`review-packages/remediation-degraded-final.diff` / `.stat`
  - 最终统计：**36 files changed, 1687 insertions(+), 200 deletions(-)**。
- 从最终包剔除以下三处非 degraded 内容（未删除共享工作树中其它批次测试/API 适配）：
  1. `ConversationFactStoreRealRedisTest.java` 的 `idempotentReplayStaleEpochAndWrongClaimKeepStoredFactUnchanged` 方法；
  2. 同文件 `toolPairingAndCrossTurnToolCallIdConflictRemainEnforced` 方法；
  3. `ConversationEventTerminalScenario.java` 中的 `card.createdAtMs()` 迁移 hunk，恢复原行 `card.createdAt() == null ? 0L : card.createdAt().toEpochMilli()`。
- 剔除核对：最终 diff 中上述两个方法名、`createdAtMs` 均 **0 命中**；pure post-image 中对应方法 **0 命中**、Scenario `createdAtMs` **0 命中**；`ConversationViewSnapshot.withPosition` 仍保留 `this.degraded` 参数；其余 36 文件内 degraded hunk 保持不变。
- `RecoveryCoordinatorDecisionConflictTest.java` 仍仅包含两处构造末尾 `, false` 的构造迁移 hunk（2 insertions / 2 deletions），无其它 hunk。
- pure post-image 构造完整性扫描：全部 `new ConversationSnapshot(...)` **26 处**、`new ConversationViewSnapshot(...)` **75 处**，参数个数分别符合 13 / 8，**0 处遗漏**。

### pure 新包实际编译与测试（独立 target）

- pure 源码目录：`<WORK_ROOT>/_ai-remediation-worktrees/degraded-pure-final-postimage`（`git archive 446df0a3` 后应用新 36 文件 diff；patch dry-run 与 apply 成功，36 个文件全部 patched）。
- pure Maven target：`<WORK_ROOT>/_ai-remediation-targets/degraded-pure-final/pure`；日志目录：`<WORK_ROOT>/_ai-remediation-logs/degraded-pure-final/`；隔离 Redis：`127.0.0.1:6391`（未使用 6379，未复用共享 `backend/target`）。
- **main 编译**（`pure-main-compile.log`）：`Compiling 418 source files with javac ...`，**BUILD SUCCESS**。
- **test 编译**（`pure-test-compile.log`，明确 testExcludes 排除非本批基线失败类后）：`Compiling 715 source files with javac ...`，**BUILD SUCCESS**。
- **degraded 直接/事实/快照套件**（`pure-direct-103.log`，实际运行于新 pure post-image + Redis 6391）：
  - **103 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**。
  - 明细：`ConversationFactStoreActivityTest` 25、`ConversationFactStoreCreateDueTest` 4、`ConversationFactStoreDegradedTest` 28、`ConversationFactStoreRealRedisTest` **18**（剔除 2 个非本批 append/配对方法后，原 20 降至 18，6391 真实 Redis 实际通过）、`ConversationFactStoreSummaryRealRedisTest` 1、`ConversationFactStoreSummaryTest` 10、`ConversationPurgeGuardTest` 7、`ConversationSnapshotProjectorDegradedTest` 4、`AiControllerConversationSnapshotDegradedTest` 2、`AiControllerHistoryPayloadTest#historyExposesDegradedFlagForPartialFactRead` 1、`ConversationSnapshotDegradedRealRedisTest` 3。
  - 合计 25+4+28+18+1+10+7+4+2+1+3 = **103**，与真实输出一致（105→103，减少 2 个被剔除方法）。

### 历史计数口径与 NOT_RUN 边界

- 旧共享工作树 `196/196` 与旧 pure `pure-direct-105.log` 的 `105/105` 均为修正前混合证据（包含本轮剔除的两个非本批测试），**不得作为精简后新包结果**；新包仅以本轮 `pure-direct-103.log` 的 **103/103** 为准。
- 历史 `pure-excluded-191.log` 的 187 项（含 13 项 HEAD 基线 purge/run-index 失败）同样为修正前历史混合证据，本轮未重跑该 187 项，不冒充新包结果；其 13 项非本批失败边界保留。
- **NOT_RUN**：pure 完整 196 项、全量后端测试、真实 Redis Cluster/多实例滚动/性能压测、真实模型/浏览器 E2E/前端、Checkstyle/PMD/IDEA Reformat、规范指纹、git 写/提交/推送。
