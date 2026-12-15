# Track B 真实 Redis 集成复测返修报告

- 日期：2026-12-15
- 身份自证：`{"agentId":"agent-408","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-408","usageModel":"DeepSeek/deepseek-flash","usageTime":1797325300638}`
- 范围：修复 `B6Batch2ARealRedisTest` / `B6CoreReadSideRealRedisTest` 在真实 Redis（`127.0.0.1:6391`）复测中暴露的 8 个失败；按 canonical 方案修复生产代码，仅迁移确实过时的测试，不放宽断言。
- 声明：未执行 `git add` / `git commit` / `git push` / 任何 git 写操作；未使用 Computer Use、脚本/正则批量修改或 `replace_all`；生产代码修改均通过 Read + Edit；测试仅使用隔离端口 `6391`，未连接 `6379`。

## 1. 功能逻辑变化清单

### 1.1 Snapshot 工具 payload 保留完整 display mapper 字段与失败关闭序列化

文件：`backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java`

| 项 | 变更前 | 变更后 | 修改理由 | 正常路径不变项 | 测试证据 |
|---|---|---|---|---|---|
| canonical `tool_call` payload | 只构造固定 `{id,toolCallId,type,name,arguments}` 新 Map，丢弃 display mapper 返回的其它字段（如 `longValue`/`decimal`/`nullable`/嵌套 metadata） | 先完整复制 display mapper 的 call Map（`copyMap`，保留全部字段及嵌套对象引用），再覆盖 canonical `id`、`toolCallId`、`type:"function"`、`name`、`arguments` | 保留 display mapper 字段/嵌套 metadata 的 AiJsonUtils 展示语义，同时 canonical 身份/配对不被展示字段篡改 | 规范 mapper 的 `id/type/name/arguments` 输出与 canonical 身份/配对规则不变；`IdentityTrackBSnapshotTest` 仍全通过 | `B6CoreReadSideRealRedisTest.projectorToolPayloadsUseAiJsonUtilsDisplaySemantics`（display 字段保留）；`IdentityTrackBSnapshotTest` 相关 canonical payload 断言 |
| fallback `tool_call` payload | 只构造固定字段并强制补 `toolCallId/type/name/arguments`，丢失 display 字段，且循环引用被丢弃成 `arguments:"null"` | 完整复制 display mapper 的 call Map；仅当原 map 缺 `id` 时补默认 `id`；随后直接走真实序列化出口 `displayJson.apply(payload)` | 保持 display mapper 任意字段/嵌套 metadata，且自引用循环在真实序列化出口抛出 `AiStateUnavailableException` 失败关闭，不吞成 `null` | 有 `id` 的 display map 原样保留；无 `id` 时仍补默认 `tool-call`；无循环的正常路径序列化语义由 AiJsonUtils 决定 | `B6CoreReadSideRealRedisTest.projectorToolPayloadsUseAiJsonUtilsDisplaySemantics`、`canonicalJsonUsesProtocolWriterAndSerializationFailureFailsClosed` |
| 非 canonical 活跃 tool delta 载荷 | `nextToolPayload` 对所有 tool part 都把 delta payload 序列化为 JSON；对于不含工具身份字段的事件（仅 `role/partKind/kind`），会改变旧快照 message/part 内容，导致终态一致性校验 `-9` | `applyDelta` 仅当 delta payload 或既有 payload 含有非空 `toolCallId`/`id` 时走 `nextToolPayload` 的 JSON 合并；否则沿用原 `nextPayload` 文本/内容合并路径 | 活动闭合消息经 projector 重投影后必须与旧 Snapshot 的 message/part 覆盖一致，不能通过放宽 Lua 一致性校验绕过 | 含 canonical `toolCallId`/`id` 的 `tool_start`/`tool_result` 活跃 delta 仍按 JSON 合并并补 `id`/`toolCallId`；文本/推理 delta 逻辑不变 | `B6Batch2ARealRedisTest.terminalKernelCommitsWhenActiveClosedMessageIsReprojectedAndReplaysSameEventId`；`IdentityTrackBSnapshotTest` / `IdentityTrackBLiveTest` 回归 |

### 1.2 TerminalCommit 一致性校验按 canonical partId + 模型 toolCallId/id 核对 view tool_call

文件：`backend/src/main/java/com/example/configmgr/ai/run/TerminalCommit.java`（Lua `COMMIT_SCRIPT`）

| 项 | 变更前 | 变更后 | 修改理由 | 正常路径不变项 | 测试证据 |
|---|---|---|---|---|---|
| `toolCallMatches` | 要求 view `tool_call` part 的 payload 与 B1 原始 `PartFact.payload`（`name\0arguments`）逐字相等 | 仍要求 view part `kind=tool_call` 且 `partId == canonical partId`；新增 `modelToolCallId(message)` 从 canonical `message.metadata.toolCallId` 读取非空模型 id；`cjson.decode` view payload 后要求 `decoded.toolCallId == expectedId` 且 `decoded.id == expectedId`；任一缺失/类型不符/解码失败/part 缺失均返回 false | view 现在是 canonical JSON payload（带模型 `id/toolCallId`），不能再与 B1 原始 `name\0args` 字符串逐字比较；同时保持身份核对和失败关闭 | 消息角色、文本、canonical `tool_result`/`artifact_ref` part 覆盖、pending card 收口、`-9` 及其它错误码校验全部保留不变；Lua 其它逻辑未改 | `B6Batch2ARealRedisTest.terminalCommitPreservesEmptyMessagePartsThroughLuaEncodingAndReplay`；`LiveB1MessageIdentityTest.terminalCommitScriptRejectsLegacyToolResultPrefix` |

### 1.3 过时测试迁移（仅迁移过时断言/签名，不放宽）

文件：`backend/src/test/java/com/example/configmgr/ai/run/B6Batch2ARealRedisTest.java`

1. `recoveryCoordinatorDoesNotFallBackToOldTerminalChain`：反射调用的私方法签名由旧的 5 参 `persistTerminal(RunSnapshot, ClaimToken, String, String, String)` 更新为当前规范 8 参 `persistTerminal(RunSnapshot, ClaimToken, String, String, String, TurnFact, String, Map)`，传入 `CANCELLED` 状态、空 `TurnFact`、`LEASE_OWNER`、`Map.of()`；仍断言返回 `RecoveryExecutionResult` 且 outcome 为 `UNAVAILABLE`、`mockRuns` 无交互。
2. `terminalKernelFailurePreservesFinalizingAndRetryProducesNoSecondTerminal`：canonical snapshot 校验（`tool_call missing model toolCallId`）现在发生在 `beginFinalizing` 之前，迁移为断言不创建 `terminalAttempt` key、meta `terminalAttempt` 为空、`events.snapshot` 仍可读取且 coveredSeq 为 1；后续重试成功仍断言 coveredSeq 2、stream 长度 2、无第二次终态。
3. `terminalKernelBuildsCanonicalSnapshotAndSyncsRunSnapshotStatus`：canonical B1 文本 partId 使用 `PartFact.partId`：`m-h1:p-h1`、`m-h2:p-h2`、`m-final:p-final`（事件快照消息 `m1:p1` 不变）。
4. `terminalKernelReplayAfterSuccessMatchesReceiptRejectsChangedContentAndAbsorbsOtherOutcome`：`m-replay` 文本 partId 查询改为 canonical `p-replay`。

## 2. 修改文件列表

- `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java`
- `backend/src/main/java/com/example/configmgr/ai/run/TerminalCommit.java`
- `backend/src/test/java/com/example/configmgr/ai/run/B6Batch2ARealRedisTest.java`
- `.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-identity-b-redis-fix-report.md`（本报告）

说明：工作区仍包含前序 Track B 未提交改动（`SseChatEmitter.java`、`frontend/src/stores/ai.ts`、`frontend/src/types/sse.ts` 及相关测试），本轮未回退、未提交。

## 3. RED / GREEN 证据

独立 Maven target：`<WORK_ROOT>/_ai-remediation-targets/identity-b-redis-fix`
日志目录：`<WORK_ROOT>/_ai-remediation-logs/identity-b-redis-fix/`
Redis 端口：`127.0.0.1:6391`（已 PING 返回 `+PONG`；测试显式断言端口不等于 `6379`）

### RED（修复前）

命令：

```bash
cd "<WORK_ROOT>/_ai-remediation-targets/identity-b-redis-fix"
"<IDEA_MAVEN>" -o \
  -s "<REPO_ROOT>/backend/maven-settings.xml" \
  -Dai.test.redis.port=6391 -Dtest=B6Batch2ARealRedisTest,B6CoreReadSideRealRedisTest test
```

日志：`red-redis-two.log`

结果：**74 tests, 7 failures, 1 error**（8 个失败）：

- `B6Batch2ARealRedisTest`（5 failures + 1 error）：
  - `terminalKernelCommitsWhenActiveClosedMessageIsReprojectedAndReplaysSameEventId`（`-9`）
  - `terminalCommitPreservesEmptyMessagePartsThroughLuaEncodingAndReplay`（`-9`）
  - `recoveryCoordinatorDoesNotFallBackToOldTerminalChain`（反射旧签名方法不存在）
  - `terminalKernelFailurePreservesFinalizingAndRetryProducesNoSecondTerminal`（失败发生在 `beginFinalizing` 前，不应创建 `terminalAttempt`）
  - `terminalKernelBuildsCanonicalSnapshotAndSyncsRunSnapshotStatus`（canonical 文本 partId 期望过时）
  - `terminalKernelReplayAfterSuccessMatchesReceiptRejectsChangedContentAndAbsorbsOtherOutcome`（canonical 文本 partId 期望过时）
- `B6CoreReadSideRealRedisTest`（2 failures）：
  - `projectorToolPayloadsUseAiJsonUtilsDisplaySemantics`（display 字段丢失）
  - `canonicalJsonUsesProtocolWriterAndSerializationFailureFailsClosed`（循环引用未失败关闭，projector 未抛异常）

### GREEN（修复后）

1. 两个失败类复跑：`green-redis-two.log`
   - `B6Batch2ARealRedisTest`：53 tests, 0 failures, 0 errors
   - `B6CoreReadSideRealRedisTest`：21 tests, 0 failures, 0 errors
   - 合计 **74 tests, 0 failures, 0 errors, BUILD SUCCESS**
2. 四个指定类同端口复跑：`green-redis-four.log`
   - `B6Batch2ARealRedisTest`：53
   - `B6CoreReadSideRealRedisTest`：21
   - `ConversationEventKernelRealRedisTest`：10
   - `RecoveryCoordinatorExecuteAuthorityTest`：11
   - 合计 **95 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**
   - WARN 核对：日志中 logger `WARN` 共 27 条，logger `ERROR` 0 条；WARN 均为负向用例预期路径（receipt content conflict 3、恢复执行租约/驱动/饱和/注册/只读拒绝等、序列化/解析失败预期 WARN、会话注册模拟失败、activity touch 失败、terminal kernel state unreadable/commit failed/canonical snapshot failed 负向用例、lease-less write 测试等），无 `invalid terminal commit command` 残余。
3. Track B 非 Redis 回归（同独立 target）：`green-track-b-regression.log`
   - `IdentityTrackBLiveTest` 11、`IdentityTrackBSnapshotTest` 7、`LiveB1MessageIdentityTest` 5、`SseChatEmitterRecoveryTest` 13、`ContextFrameWiringTest` 12，合计 **48 tests, 0 failures, BUILD SUCCESS**。

## 4. 未执行（NOT_RUN）与边界

- 真实 Redis Cluster / 多实例滚动与共享存储验收：NOT_RUN（本轮仅使用 `127.0.0.1:6391` standalone 隔离实例）。
- 其它真实 Redis 测试（如 `ConversationFactStoreRealRedisTest`、`ConversationFactStoreSummaryRealRedisTest`、`RunStoreCompactionFidelityRealRedisTest`、`ClaimedFrontendResultRealRedisIT` 等）：NOT_RUN。
- 真实模型 / 浏览器 E2E / 前端测试：NOT_RUN（本轮无前端改动）。
- 编译证据仅覆盖本轮独立 target 的构建输出；未运行全量后端测试套件。
- 未执行任何 git 暂存、提交、推送操作。

## 5. K3-Q1 新增生产代码规范等价整改（无功能逻辑变化）

- 身份自证：`{"agentId":"agent-406","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-406","usageModel":"DeepSeek/deepseek-flash","usageTime":1797326509777}`（符合要求）。
- 范围：仅 `SseChatEmitter.java`、`ConversationSnapshotProjector.java` 及本报告；未改 `TerminalCommit`、测试夹具、Redis 脚本、messageId 格式、活跃排序规则或 display payload 语义。
- 独立 target：`<WORK_ROOT>/_ai-remediation-targets/identity-b-api-cleanup`（复制 `identity-b` pom 并改独立 `<directory>`）；日志：`<WORK_ROOT>/_ai-remediation-logs/identity-b-api-cleanup/`；Redis 端口仅 `127.0.0.1:6391`，未连接 6379。

### 5.1 功能逻辑变化清单（等价无功能变化）

| 文件/位置 | 变更前 | 变更后 | 等价性说明 | 测试/证据 |
|---|---|---|---|---|
| `SseChatEmitter.messageSeqOf`（`:303`） | `StringUtils.startsWith(messageId, prefix)` | `Strings.CS.startsWith(messageId, prefix)` | 仅替换 commons-lang3 3.18 已废弃 API；大小写敏感前缀语义不变 | Track B 48 项回归 |
| `SseChatEmitter.messageSeqOf`（`:311`） | `Integer.parseInt(suffix)` | `NumberUtils.toInt(suffix, -1)` + `seq < 0` 抛 `NumberFormatException` | 非法非数字仍由 `StringUtils.isNumeric` 返回 0；溢出不再产生默认错序号而是与原先 `parseInt` 一样失败关闭抛 `NumberFormatException` | Track B 48 项回归 |
| `ConversationSnapshotProjector.activeOrderKey`（`:595`） | `StringUtils.lastIndexOf(messageId, ":m")`、`StringUtils.startsWith(suffix, digits + ":r")` | `Strings.CS.lastIndexOf`、`Strings.CS.startsWith` | 废弃 API 替换；匹配/后缀判断语义不变 | Track B 48 项回归（含 `IdentityTrackBSnapshotTest` 活跃顺序断言） |
| `ConversationSnapshotProjector.activeOrderKey`（`:604`） | `Long.parseLong(digits) * 2L` | `NumberUtils.toLong(digits, Long.MIN_VALUE)`；`< 0` 或 `> Long.MAX_VALUE / 2` 抛 `NumberFormatException`；使用 `base = parsed * 2L` / `base + 1L` | 非数字仍返回 `Long.MAX_VALUE`；合法数字排序键与 `:r` 顺序不变；超 `long` 或乘 2 溢出显式失败关闭，绝不回绕为错误排序 | Track B 48 项回归（含活跃顺序精确断言） |
| `ConversationSnapshotProjector` canonical/fallback tool response（`:338,345,371,378`） | `canonical.size()` / `calls.size()` / `responses.size()` | `CollectionUtils.size(...)` | 输入均非 null，结果相同；按规范复用集合判空/大小公共能力 | Activity 相关 `B6`/`Identity` 回归中 projector 路径；`B6CoreReadSideRealRedisTest` 21/21 |
| `ConversationSnapshotProjector` canonical/fallback response 复制（`:381,423`） | 两处重复 `new LinkedHashMap<>(); response.forEach((key,value) -> payload.put(String.valueOf(key), value))` | 统一 `Map<String,Object> payload = copyMap(response)` | 复制结果、键顺序、覆盖/`putIfAbsent` 行为不变；消除重复手工复制 | 同下 |
| `ConversationSnapshotProjector.copyMap`（`:409`） | `String.valueOf(key)` 手工键转换 | `Objects.toString(key, "null")` | 对非 null 键 `toString` 结果相同；null 键仍映射为 `"null"`，不改变现有 null-key 语义；满足禁止 `String.valueOf` 手工键转换要求 | 同下；`B6CoreReadSideRealRedisTest` display payload 语义 21/21 |

- 结论：以上均为规范 API 替换/抽取复用与溢出显式失败边界，**无功能逻辑变化**；`messageId` 解析、活跃宿主/result 排序、display payload 字段与序列化失败关闭语义均保持不变。

### 5.2 动态验证与真实结果

- **基线重跑尝试**：`baseline-track-b-48.log`（独立 target `identity-b-api-cleanup`）编译失败，原因为并行施工在 17:24 前后正修改 `RunStore` 移除 `SESSION_RUNS_PREFIX` 而测试尚未同步（`B6Batch2ARealRedisTest` 等引用旧常量），非本轮改动；同因 95 项基线未能在本轮改动前执行（NOT_RUN）。随后并行测试更新后重跑。
- **Track B 48 项回归（GREEN）**：命令 `-Dtest=IdentityTrackBLiveTest,IdentityTrackBSnapshotTest,LiveB1MessageIdentityTest,SseChatEmitterRecoveryTest,ContextFrameWiringTest test`；日志 `green-track-b-48.log`；`EXIT=0`。Surefire：IdentityTrackBLiveTest 11、IdentityTrackBSnapshotTest 7、LiveB1MessageIdentityTest 5、SseChatEmitterRecoveryTest 13、ContextFrameWiringTest 12，**合计 48 tests / 0 failures / 0 errors / 0 skipped，BUILD SUCCESS**。
- **真实 Redis 6391 四类 95 项**：命令 `-Dai.test.redis.port=6391 -Dtest=B6Batch2ARealRedisTest,B6CoreReadSideRealRedisTest,ConversationEventKernelRealRedisTest,RecoveryCoordinatorExecuteAuthorityTest test`；日志 `green-redis-6391-95.log` 与 `green-redis-6391-95.run2.log`（两次结果一致）。**实际结果为 `Tests run: 95, Failures: 1, Errors: 2`，不能计为通过**：
  - `B6CoreReadSideRealRedisTest` 21/21 通过；`ConversationEventKernelRealRedisTest` 10/10 通过；
  - `B6Batch2ARealRedisTest` 53 项中 1 failure + 1 error：`factPurgeDeletesNewKeysWithoutHighWaterRevival`（断言 `completed` false）、`terminalKernelReplayUsesStoredOriginalCommandAfterRunSwitchAndAppend`（`events.append` code=-15 `conversationId=1001`）；
  - `RecoveryCoordinatorExecuteAuthorityTest` 11 项中 1 error：`approvedNewRunRealBeginFinalizingAcceptsPersistedRunEpoch`（`TerminalCommit.beginFinalizing` code=-15）。
  - 失败定位：两处 `-15` 均来自并行施工新增的 `runCount` 键要求（`RedisConversationEventStore`/`TerminalCommit` 脚本检查 `runCount`），上述测试夹具仅预置 runKey/runState/lease/fence 未预置 `runCount`；`factPurge...` 同样涉及并行 purge 键集合变化。失败文件/调用链均不在本轮修改的 `SseChatEmitter`/`ConversationSnapshotProjector` 改动路径，但按证据纪律**不将该 95 项计为通过**，待并行 RunStore/runCount 集成夹具收口后由主控复测。
- **NOT_RUN**：全量后端/前端、真实 Redis Cluster、多实例滚动/共享存储、其他真实 Redis 测试类、真实模型、浏览器 E2E、Checkstyle/IDEA；未执行 git 写操作。
- 修改文件：`backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`、`backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java`、本报告。
