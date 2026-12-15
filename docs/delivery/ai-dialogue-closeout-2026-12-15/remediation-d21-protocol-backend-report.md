# D21 协议预留后端施工报告（含 DS 审后返修）

- 日期：2026-12-15
- 身份自证：`{"agentId":"agent-408","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-408","usageModel":"DeepSeek/deepseek-flash","usageTime":1797327190672}`
- 施工依据：`remediation-d21-protocol-plan.md`（K3 修订稿）及 `remediation-d21-protocol-k3-review.md` 末尾 `DESIGN_APPROVED`
- 范围：后端 D21 协议预留（canonical Delta/Snapshot `tabId`、`/chat` 实时帧统一信封、`version` 来源与失败关闭、统一终帧归一化与幂等）；未实现跨页签同步
- 声明：未执行 `git add` / `git commit` / `git push` / 任何 git 写操作；未使用 Computer Use、脚本/正则批量修改或 `replace_all`；生产代码修改均通过 Read + Edit；未修改 TerminalCommit / ResilientChatService / AiJsonUtils / ObjectMapperCustomizers。

## 1. 功能逻辑变化清单

### 1.1 canonical Delta / Snapshot 预留 `tabId`

文件：`ConversationDelta.java`、`ConversationViewSnapshot.java`

| 项 | 变更前 | 变更后 | 修改理由 | 正常路径不变项 | 测试证据 |
|---|---|---|---|---|---|
| `tabId` 只读访问器 | 无 `tabId` 字段 | 新增只读 `tabId()` 固定返回 `null`，同时标注 `@JsonProperty("tabId")` + `@JsonInclude(JsonInclude.Include.ALWAYS)`；D21 未改动 record 构造签名 | 满足 §14 协议预留且防止类/全局 `NON_NULL` 省略 null 字段；不引入第二事实源或构造兼容 | D21 施工仅新增只读访问器；当前工作树 `ConversationViewSnapshot` 已含并行基线的 `degraded` 字段，非 D21 本次构造签名变化 | `D21ProtocolBackendTest.canonicalDeltaAndSnapshotSerializeTabIdAndRoundTripSnapshot`（真实 `AiJsonUtils.OBJECT_MAPPER`：Delta 往返相等；Snapshot 完整对象/全字段/ViewPart/ViewPendingCard/嵌套 metadata 往返相等） |

### 1.2 `/chat` 实时帧统一协议信封

文件：`SseChatEmitter.java`

| 项 | 变更前 | 变更后 | 修改理由 | 正常路径不变项 | 测试证据 |
|---|---|---|---|---|---|
| 帧基础字段 | 仅 `type/atMs`（及各帧业务字段），无 `conversationId/version/tabId` | `frame(type)` 提供 `conversationId`、`tabId` 基础值；所有交付出口经 `applyProtocolFields(frame, version)` 统一写入 `conversationId`、JSON 数值 `version`、`tabId:null`（`RawValue` 保证 version 为 JSON number，`NullNode` 保证全局 `NON_NULL` 下仍输出 `"tabId":null`） | 覆盖 start / 普通 / 工具 / 确认 / done / error / unresolved / heartbeat，避免 wire 出现两套形态 | 既有业务字段不变；心跳仍不占业务 `seq`、不归档 | `D21ProtocolBackendTest.realEmitterFramesAndHeartbeatCarryProtocolEnvelopeAndAppendVersion`、`errorUnresolvedAndHeartbeatUseConfirmedOrHeadVersionWithoutFullReads` |
| 普通帧 `version` 来源 | 丢弃 `AppendResult.version`，本地 `localSeq` 递增交付 | `appendEvent` 返回真实 `AppendResult`；普通业务帧复用 `AppendResult.version`（要求 `eventSeq > 0 && version > 0` 否则失败关闭），并缓存为已确认版本；不人工推进 version | append 不推进版本，只有 `switchActiveRun` 推进；避免第二版本事实链 | 消息/part 字段、归档事件顺序与 `eventSeq` 语义不变 | `realEmitterFramesAndHeartbeatCarryProtocolEnvelopeAndAppendVersion`（多帧 version 恒为 7，append 不递增）、`restoredSnapshotVersionIsCachedForTerminalAndHeartbeatWithoutHeadRead` |
| 恢复读取版本 | `restoreArchivedState` 读取 Snapshot 后仅恢复序号/身份/文本 | 同步保存已读 `snapshot.version()` 到 `confirmedVersion`（仅正值、取 max） | 保留既有恢复读取结果，不新增数据流 | 既有恢复序号、身份、文本恢复逻辑不变 | `restoredSnapshotVersionIsCachedForTerminalAndHeartbeatWithoutHeadRead`（snapshot version=11，heartbeat/普通/终帧均 11 且不调用 head） |
| 版本解析兜底 | 无统一 head 兜底 | `resolveVersionForProtocol()` 仅优先返回已确认正数版本，否则只读轻量 `events.head(conversationId)` 并缓存正数版本；head 失败/缺失 WARN 后返回 0。心跳在 `!isArchiveConfigured() || !archiveStateRecovered` 时直接不发帧（不能因 head 正数绕过）；终帧保留既有 `restoreArchivedState()` 调用不变 | 版本解析仅用轻量 head，不新增 facts/project 读取；心跳失败关闭 | 终帧既有恢复读取行为保留（非 D21 新增）；未恢复且 archive 缺失时仍不交付正常心跳 | `recoveryFailureUsesHeadVersionAndUnknownDoneBecomesError`（恢复失败且 head=6：heartbeat 不发、error/done 用 head=6）、`headFailureFailsClosedWithUnconfirmedZeroErrorAndNoHeartbeat`、`errorUnresolved...`（heartbeat 两次均交付、projector.project 零调用） |
| `payload` 与协议信封隔离 | `eventFieldsOf` 从 frame 复制全部字段 | 从归档 delta payload 移除 `conversationId`、`version`、`tabId` | 统一字段只作帧信封，不能进入 canonical Delta 业务 payload 造成第二份版本事实 | 其它 payload 字段与消息/part 字段不变 | `realEmitterFramesAndHeartbeatCarryProtocolEnvelopeAndAppendVersion`（所有归档 candidate payload 不含三字段） |

### 1.3 失败关闭、零版本规则与统一终帧归一化

| 项 | 变更前 | 变更后 | 修改理由 | 正常路径不变项 | 测试证据 |
|---|---|---|---|---|---|
| archive 缺失 | `isArchiveConfigured()==false` 时 `sequenceUnknown=false`，业务帧/正常 done 走本地序号降级 | `emit` 对业务帧要求 archive 已配置且恢复成功、append 返回正数版本，否则记录 archive failure 且不交付帧；`emitTerminal`/`terminalRetryOutcome`/`unresolvedEnding` 共用 `isTerminalSequenceUnknown(version)`（`!isArchiveConfigured || !archiveStateRecovered || archiveFailurePending || version<=0`）；`heartbeat` 在 `!isArchiveConfigured() || !archiveStateRecovered` 时直接不发帧 | 生产装配缺失按不可用处理，禁止本地序号正常降级；心跳不能因 head 正数绕过 | 已配置 archive 且恢复成功的正常业务/心跳/终态路径保持 | `archiveMissingDoesNotDeliverNormalFramesAndUnknownTerminalIsUnconfirmedZero`、`recoveryFailure...`、`headFailure...` |
| 正常帧 version | 可为 0/缺失/本地伪造 | 正常业务帧、心跳必须正数版本；无正数版本则不交付；`unconfirmed=true` 只用于 error 未知帧 | 前端严格契约：仅 `error + unconfirmed=true` 允许 version=0 | 已确认正数版本路径不变 | `archiveMissing...`、`headFailure...` |
| 统一终帧归一化（DS 返修） | 首次 `emitTerminal` 直接补 `unconfirmed`/转换 unknown done；`terminalRetryOutcome` 仅复制入参 frame + 补信封，未走同一归一化，导致未知 error 重试丢失 `unconfirmed` 被判 `CONFLICT` | 新增 `canonicalTerminalFrame(frame, sequenceUnknown)`：首次 `emitTerminal` 与 `terminalRetryOutcome` 共用；`sequenceUnknown` 且 `done` 统一转 `unknownTerminalFrame()`（type=error、code=AI_REDIS_UNAVAILABLE、message、unconfirmed=true），`sequenceUnknown` 时统一补 `unconfirmed=true`，再补协议信封并比较 `terminalContent`（去 atMs/seq）。首次未知 done 返回 `CONFLICT`；同内容重试返回 `TERMINAL_IDEMPOTENT`；变化内容（已知 error / 未知 error）返回 `CONFLICT`，不丢 `unconfirmed` | 满足“终帧幂等比较在统一字段与归一化后仍一致”，修复未知 error 重试误判 | 已知 done/error 正常 `APPENDED`，同内容重试 `TERMINAL_IDEMPOTENT`，变化内容 `CONFLICT`；`unconfirmed/version=0` 规则不变 | `archiveMissing...`（未知 error 同内容幂等/变化冲突、未知 done 重复调用）、`headFailure...`（未知 error 同内容幂等/变化冲突）、`recoveryFailure...`（未知 error 同内容幂等/变化冲突、未知 done 重复调用）、`errorUnresolved...`（已知 error 同内容幂等/变化冲突）、`terminalIdempotency...`（已知 done） |
| `unresolvedEnding` 统一未知终态（联合 K3 返修） | 仅 `version <= 0` 时补 `unconfirmed`，未检查 archive 配置/恢复状态/archiveFailurePending；恢复失败且 head 返回正数时会交付缺少 `unconfirmed=true` 的 error 帧（与 `emitTerminal` 语义不一致） | 与 `emitTerminal`/`terminalRetryOutcome` 共用 `isTerminalSequenceUnknown(version)`（含 `!isArchiveConfigured \|\| !archiveStateRecovered \|\| archiveFailurePending \|\| version<=0`）；随后经 `canonicalTerminalFrame` 归一化和 `applyProtocolFields` 输出；恢复失败 + 正数 head 也补 `unconfirmed=true`，archive 缺失/head 失败时 `version=0 + unconfirmed=true`；healthy 状态仍保留正数 version 且无 `unconfirmed` | 关闭联合 K3 SPEC 阻断，保证 `unresolvedEnding` 与 `emitTerminal` 对未知终态使用同一 wire 语义 | 健康 archive/恢复成功路径的 unresolved 仍携带正数 version、错误码/message/extra；心跳抑制、未知 done/error 归一化保持不变 | `D21ProtocolBackendTest` 中 `archiveMissing...`、`recoveryFailure...`、`headFailure...` 均新增实际 `FrameWire` 的 `unresolvedEnding` 断言（覆盖 archive 缺失、恢复失败 + 正数 head、恢复/head 同失败三种场景） |
| 未知 done | 终态 sequenceUnknown 时 done 转 unknown error | `canonicalTerminalFrame` 对 sequenceUnknown 的 done 统一转 `error + code=AI_REDIS_UNAVAILABLE + unconfirmed=true`，绝不交付 `done+version=0`；首次 `CONFLICT`，同内容重复调用按 canonical 内容判 `TERMINAL_IDEMPOTENT` | 不得把未知终局伪装成成功；重复调用结果稳定 | 已知 done 正常交付 | `recoveryFailure...`、`archiveMissing...` |
| 未知 error | sequenceUnknown 时补 `unconfirmed=true`，无 version/重试丢 unconfirmed | 首次和重试均经 canonical 归一化：保留原 error code/message/extra，`sequenceUnknown` 补 `unconfirmed=true`；完全无法确认版本时 `version=0`，已确认过正数版本则继续使用正数；同内容重试 `TERMINAL_IDEMPOTENT`，变化 `CONFLICT` | 失败真实可观测且幂等不误判 | 已知 error 正常携带正数 version | `archiveMissing...`、`headFailure...`、`recoveryFailure...`、`errorUnresolved...` |

### 1.4 直接协议/emitter 测试迁移与补强

- 新增 `D21ProtocolBackendTest.java`（8 tests）：真实 `AiJsonUtils` mapper（Delta/Snapshot tabId、Snapshot 完整对象/全字段/ViewPart/ViewPendingCard/嵌套 metadata 往返相等）；真实 `SseChatEmitter` + `FrameWire` 实际 JSON wire（start/message_start/delta/tool_start/confirm_request/heartbeat/done）；error/unresolved/心跳调用次数与 `projector.project` 零调用；恢复失败 + head 版本 + 心跳抑制 + 未知 error 幂等/冲突 + 未知 done 重复调用；archive 缺失（含未知 error 幂等/冲突、未知 done 重复、unresolvedEnding FrameWire 断言）；head 失败（含未知 error 幂等/冲突、unresolvedEnding FrameWire 断言）；恢复失败（含 unresolvedEnding + 正数 head 的 unconfirmed/version 断言）；已知 done/error 幂等与冲突；restored snapshot 版本缓存。
- 迁移 `SseChatEmitterRecoveryTest`：`duplicateDoneWithOutcomeReturnsTerminalIdempotent` 改用真实 mock 协议协作者（archive 恢复 + 正数版本），不再依赖无 archive 本地序号降级。
- 迁移 `ContextFrameWiringTest`：`emitter()` 改为装配 mock 协议协作者（snapshot version=12、append 返回真实 AppendResult、head 可用），保留原帧序断言。
- 迁移 `LiveConfirmCardFactsTest`、`TurnKeepaliveTest`：直接 emitter 构造改为配置协议协作者，保留原确认卡/保活/阶段帧引用断言。
- 迁移 `RunRegistryTerminalRecycleTest`：改用 `TestRunRegistryFactory.create`（真实 RunRegistry + 测试协议协作者）并保留 registry 回收断言。
- 迁移 `TestRunRegistryFactory.create(store, properties)`：为轻装配测试提供协议协作者（mock `ConversationEventStore`/`ConversationSnapshotProjector`，append 返回合法 `AppendResult`，head/恢复返回正数版本），避免无 archive 本地降级；不改变 `create(..., fixedEmitter)` 行为。

## 2. 修改文件列表

- `backend/src/main/java/com/example/configmgr/ai/run/ConversationDelta.java`
- `backend/src/main/java/com/example/configmgr/ai/run/ConversationViewSnapshot.java`
- `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- `backend/src/test/java/com/example/configmgr/ai/run/D21ProtocolBackendTest.java`（新增）
- `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterRecoveryTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/ContextFrameWiringTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/LiveConfirmCardFactsTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/TurnKeepaliveTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/RunRegistryTerminalRecycleTest.java`
- `backend/src/test/java/com/example/configmgr/ai/run/TestRunRegistryFactory.java`（测试协作者迁移）
- `.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-d21-protocol-backend-report.md`（本报告）

## 3. RED / GREEN 证据

独立 Maven target：`<d21-backend-target>`
日志目录：`<d21-backend-log-dir>/`

### RED（联合 K3 返修前基线）

使用修复前已编译的 `<d21-backend-target>/classes`（包含前次 DS 返修的终帧归一化/心跳抑制，但尚未统一 `unresolvedEnding`）作为旧基线，编译新版 `D21ProtocolBackendTest` 到 `<tmp>/d21-red-tests` 后运行 `RunTests`：

- 日志：`red-d21-backend.log`
- 结果：**8 tests found, 7 successful, 1 failed**（失败为 `recoveryFailure...`：恢复失败 + head=6 时 `unresolvedEnding` 未携带 `unconfirmed=true`）；`archiveMissing...` 与 `headFailure...` 新增的 `unresolvedEnding` 断言在旧基线因 `version=0` 路径已有 `unconfirmed=true` 而通过，现作为三种场景的固定 wire 覆盖保留。

### GREEN（联合 K3 返修后重新运行）

- `green-d21-maven.log`（独立 target `d21-protocol-backend`）：
  - `mvn -o -s ... -Dtest=D21ProtocolBackendTest test`
  - **8 tests, 0 failures, 0 errors, BUILD SUCCESS**
- `green-d21-suite.log`（直接协议/emitter 与相关身份回归，9 类）：
  - `D21ProtocolBackendTest` 8、`IdentityTrackBLiveTest` 11、`IdentityTrackBSnapshotTest` 7、`LiveB1MessageIdentityTest` 5、`SseChatEmitterRecoveryTest` 13、`ContextFrameWiringTest` 12、`LiveConfirmCardFactsTest` 2、`TurnKeepaliveTest` 6、`RunRegistryTerminalRecycleTest` 3
  - 合计 **67 tests, 0 failures, 0 errors, BUILD SUCCESS**
- 历史相关回归日志（本轮返修未重跑，仅保留前次证据）：`green-d21-related-suite.log` 曾为 195 tests 中 1 个并行 RunStore/ArtifactRef 相关失败；`regression-suite-precompiled2.log` 曾为 180 tests 全通过。

### 独立 target 的编译边界（如实说明）

施工期间工作区并行改动了 `RunStore`（移除 `SESSION_RUNS_PREFIX` 标识），导致 7 个不相关测试源文件 `test-compile` 失败：`B6Batch2ARealRedisTest`、`B6CoreReadSideRealRedisTest`、`ConversationEventKernelRealRedisTest`、`RedisConversationEventStoreKernelKeysTest`、`RunStoreSessionRunIndexTest`、`ConversationSnapshotDegradedRealRedisTest`、`ConversationFactStorePurgeTest`。为在独立 target 完成 D21 测试编译，target 的 `pom.xml`（仓外文件）在 `maven-compiler-plugin` 配置 `testExcludes` 排除了这 7 个不相关测试文件；未修改仓库源码/测试以绕过该编译问题。生产源码编译正常。

## 4. D21-only 证据包与 diff 基线说明

- 提供的 `review-packages/remediation-d21-backend.diff` / `.stat` 是相对较早 HEAD 的工作树整体 diff，包含 D21 之前并行基线的改动（例如 `ConversationViewSnapshot.degraded` 字段及 `ViewPart` 的 `StringUtils.defaultString`、`SseChatEmitter` 的消息身份恢复等历史工作树改动）。
- D21 本次施工的增量仅为：
  1. `ConversationDelta` / `ConversationViewSnapshot` 新增 `tabId()` 访问器（`@JsonProperty` + `@JsonInclude(ALWAYS)`）；未改变 record 构造参数；`degraded` 是并行基线已有字段，不属于 D21 构造签名变化。
  2. `SseChatEmitter` 的 D21 增量：协议信封（`conversationId/version/tabId`、`applyProtocolFields`、`RawValue`/`NullNode`）、`confirmedVersion` 与 `restoreSequence` 保存、`resolveVersionForProtocol` 仅 `events.head`、统一终帧归一化 `canonicalTerminalFrame`、`heartbeat` 的 `!isArchiveConfigured() || !archiveStateRecovered` 抑制、`emit` archive/正版本失败关闭、`eventFieldsOf` payload 移除三字段。
  3. 测试增量：新增 `D21ProtocolBackendTest`；迁移直接 emitter 测试与 `TestRunRegistryFactory` 协议协作者（见 §2）；完整 stat 包含上述 3 个生产文件、7 个测试文件与本报告共 11 项。其中 `SseChatEmitterRecoveryTest.java` 属于 D21 与身份联合适配，当前工作树为未跟踪新文件，已按完整新增文件形态纳入最终 diff/stat，不遗漏。
- 已更新最终证据包：`review-packages/remediation-d21-backend-final.diff` 与 `.stat` 现包含 3 个生产文件（`ConversationDelta`、`ConversationViewSnapshot`、`SseChatEmitter`）、全部 7 个测试文件（`ContextFrameWiringTest`、`LiveConfirmCardFactsTest`、`RunRegistryTerminalRecycleTest`、`TestRunRegistryFactory`、`TurnKeepaliveTest`、`D21ProtocolBackendTest`、`SseChatEmitterRecoveryTest`）及本报告，共 11 项；其中 `D21ProtocolBackendTest`、`SseChatEmitterRecoveryTest`、本报告均以 `new file mode` 完整内容收录。
- 因此，`degraded`/身份恢复等出现在工作树整体 diff 不代表 D21 修改了它们；独立复核 D21 增量请按上述文件和 §1 的变更点核对。

### 版本解析与终帧恢复读取边界

- **版本解析仅 head**：`resolveVersionForProtocol` 仅读取 `events.head(conversationId)`（O(1)），不调用 `projector.project` / facts 全量加载；正常业务帧复用 `AppendResult.version`，恢复成功时复用已读 Snapshot.version。
- **终帧保留既有 restore 行为**：`emitTerminal` 首行仍保留既有 `restoreArchivedState()`；当 archive 配置齐全但此前恢复失败且 `archiveStateRecovered=false` 时，每次终帧调用会再次尝试 `restoreArchivedState`（其中既有 `projector.project` + `activeRunEvents(...,500)` 全量恢复读取），再使用轻量 head 解析版本。此为既有行为保留，不是 D21 新增的版本解析读取；恢复失败场景的重复读取边界按此如实说明。

## 5. 未执行（NOT_RUN）与边界

- 前端 D21 实现与测试：NOT_RUN（本任务仅施工后端）。
- 真实浏览器 HAR / 跨页签验收：NOT_RUN。
- 全量后端测试套件：NOT_RUN（独立 target 排除了上述 7 个并行失败编译文件；本轮仅重跑 D21 8 项及 67 项直接协议/身份/emitter 套件）。
- 195 项相关回归、180 项预编译回归本轮返修未重跑（历史日志保留，不冒充本轮 GREEN）。
- 真实 Redis / Redis Cluster 测试、真实模型 / E2E：NOT_RUN。
- 未执行任何 git 暂存、提交、推送操作；未使用 Computer Use、脚本批量修改或 `replace_all`。
