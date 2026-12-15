# D21 Pure Package 整理与外部 Post-Image 验证报告

- 仓库 / 基准：`<repo>`，`HEAD=446df0a388b1c96ea311278ddd7a9eaf47890336`
- 施工代理：`agent-398`（`modelAlias=DeepSeek/deepseek-flash`，`usageAgentId=agent-398`）
- 范围：仅整理并验证 D21 前后端纯包；未修改实际 worktree 的生产/测试逻辑，未执行 `git add/commit/push`，所有产物仍未提交。
- 外部验证根目录：`<d21-pure-root>`（与共享 `backend/target` 隔离，未使用其 `classes`/`test-classes` 产物）。

## 1. 纯包产物与 SHA256

| 包 | 路径 | SHA256 | 规模 | 应用校验 |
| --- | --- | --- | --- | --- |
| 后端 pure diff | `review-packages/pure-d21-backend.diff` | `e85ff2626a564db0f43972394f9a0cf0b0465e8b830b7ba222f77b80a8e64f7d` | 10 files，+1182/-40，27 hunks | 外部 HEAD 归档 `git apply --check` / `git apply` 通过 |
| 后端 pure stat | `review-packages/pure-d21-backend.stat` | — | 3 生产 + 7 测试 | — |
| 前端 pure diff（沿用已批准件） | `review-packages/pure-d21-frontend.diff` | `0cf8ca8e3784b25f701ed15fad63f61d05b7c0be0a5d65140ee5cad687e9ffb5` | 51 files，+624/-156 | 路径前缀为 `a/head/frontend/...`→`b/d21-only/frontend/...`；外部 HEAD 用 `git apply -p2` 通过 |
| 合并 pure diff | `review-packages/pure-d21-combined.diff` | `f3527f22f0e42c02820a0053b54adeee362a48548bab05872d56f50e66cbaf1b` | 72 files，+2755/-196（后端 10 + 前端 51 + 文档 11） | 路径已统一为 `a/`/`b/` 根路径；外部 HEAD 归档单次 `git apply --check` / `git apply` 通过 |
| 合并 pure stat | `review-packages/pure-d21-combined.stat` | — | 72 files | `git apply --stat` 生成 |

说明：`pure-d21-combined.diff` 的前端部分仅将已批准 `pure-d21-frontend.diff` 的路径前缀归一化为 `a/frontend/...`、`b/frontend/...`，补丁内容未改；原始已批准 diff 及其 SHA256 保持不变。

## 2. 文件 / Hunk 归属

### 2.1 后端生产文件（3 个）

| 文件 | Hunks | 保留的 D21 内容 | 明确排除 |
| --- | --- | --- | --- |
| `backend/src/main/java/com/example/configmgr/ai/run/ConversationDelta.java` | 1 个（`@@ -30,4 +30,10`） | `@JsonProperty("tabId") @JsonInclude(ALWAYS) tabId()` 只读访问器 | 无构造签名变化；不带 `degraded` 或其他字段 |
| `backend/src/main/java/com/example/configmgr/ai/run/ConversationViewSnapshot.java` | 1 个（`@@ -28,6 +28,12`） | 仅 `tabId()` 访问器，保持 HEAD 7 参数 record 构造签名 | 排除 `degraded` 字段/构造参数、`StringUtils` 导入、`ViewPart` payload `defaultString` compact 构造器 |
| `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java` | 11 个（合计 +218/-32） | 见下表 | 见下表 |

`SseChatEmitter.java` 的 11 个 hunk 归属：

| Hunk（HEAD 起始） | 归属内容 |
| --- | --- |
| `@@ -12,11 +12,15` | 仅增加 `AiStateUnavailableException`、`CollectionUtils`、`DataAccessResourceFailureException`、`QueryTimeoutException` 导入 |
| `@@ -99,6 +103,14` | `archiveStateRecovered`、`archiveFailurePending`、`confirmedVersion`、`terminalFrameContent` 字段 |
| `@@ -110,6 +122,43` | 构造器末尾 `restoreArchivedState()`；`isArchiveConfigured()`、`restoreArchivedState()`、`restoreSequence()`（保存 `snapshot.coveredSeq()`、active run 事件数量、正数 `snapshot.version()`）；保留 HEAD 的 `assistantMessageId = "assistant-" + runId` |
| `@@ -236,6 +285,8` | `frame(type)` 增加 `conversationId`、`tabId` 基础字段 |
| `@@ -375,11 +426,21` | `heartbeat` 失败关闭（archive 未配置/未恢复/版本 `<=0` 不发帧）与协议信封 |
| `@@ -603,8 +664,7` | `doneWithOutcome` 直接返回 `emitTerminal(...)` 的 `TerminalEmitOutcome` |
| `@@ -661,51 +721,171` | `unresolvedEnding` 统一未知终态；`emit` archive/正版本失败关闭与 `recordArchiveFailure`；`emitTerminal` 统一未知终态/首终帧/重试；`terminalRetryOutcome`；`isTerminalSequenceUnknown`；`canonicalTerminalFrame`；`applyProtocolFields`（`RawValue` + `NullNode`）；`terminalContent`；`resolveVersionForProtocol`（仅 `events.head`）；`unknownTerminalFrame`；`assignTerminalSeq` |
| `@@ -759,6 +939,9` | `eventFieldsOf` payload 移除 `conversationId`、`version`、`tabId` |
| `@@ -802,25 +985,25` | `appendEvent` 改为返回 `AppendResult`；claim/epoch、身份、base version 失败抛 `IllegalStateException`；append 结果为 null/非正 eventSeq 返回 null；区分不可用异常 WARN 返回 null 与其他 RuntimeException WARN 后重抛 |
| `@@ -833,14 +1016,17` | 同 `appendEvent` 尾部 catch/返回逻辑（D21 失败关闭/异常传播） |

`SseChatEmitter.java` 明确排除的 Track B/其他批次内容：`identityLock`、可变 `assistantMessageId`、`toolCallIdentities`、`toolHostedMessages`、`identityResolved`、`identityTurnId`、`maxMessageSeq`、`textSegmentMessageId`、`reasoningSegmentMessageId`、`reserveToolIdentity*`、`restoreIdentity`/`restoreMessage`/`restorePart`、`messageSeqOf`、`ToolCallIdentity`、身份相关 `toolStart`/`toolResult`/`frontendToolResult`/`delta`/`messageBoundary` 改写、`frontend_tool_result` 归档分支、`degraded`、SCAN 及其他批次改动；保留 HEAD 的 `toolMessageId(PendingToolCall)` 与 HEAD 业务事件映射逻辑。

### 2.2 后端测试文件（7 个）

| 文件 | Hunks / 规模 | 归属与纯化适配 |
| --- | --- | --- |
| `ContextFrameWiringTest.java` | 1 hunk，+30/-2 | 仅迁移 `emitter()` 为协议协作者夹具（snapshot 7 参）；排除 Track B 的 `ASSISTANT_MESSAGE_ID`、7 个新增归档测试方法、`archive()`/`Archive` helper |
| `D21ProtocolBackendTest.java` | 新增文件 501 行 | D21 8 项测试完整保留；纯化适配：`ConversationViewSnapshot` 改 7 参、删除 `degraded` JSON/往返断言与构造参数 |
| `LiveConfirmCardFactsTest.java` | 4 hunks，+35/-2 | `anyInt` 导入、`protocolEmitter()` 夹具（7 参 snapshot）、setUp/realEmitter 改用协议协作者；保留原 2 项 |
| `RunRegistryTerminalRecycleTest.java` | 3 hunks，+3/-3 | 3 处 `new RunRegistry(store, null)` 改为 `TestRunRegistryFactory.create(store, null)` |
| `TestRunRegistryFactory.java` | 2 hunks，+44/-1 | 协议协作者 mock 夹具（7 参 snapshot）与 5 参 `RunRegistry` 构造；固定 emitter 重载不变 |
| `TurnKeepaliveTest.java` | 3 hunks，+39/-1 | mock 导入、setUp 改用 `protocolEmitter()`（7 参 snapshot）；保留原 6 项 |
| `SseChatEmitterRecoveryTest.java` | 新增文件 299 行（12 tests） | 保留 D21 恢复/失败关闭/终态/coveredSeq 测试；剔除仅依赖 Track B `restoreMessage` 的 `resumedEmitterRestoresOpenTextBoundaryAndTranscript`；helper 改 7 参 snapshot |

### 2.3 前端纯包（51 个文件）与文档（11 个文件）

- 前端沿用已批准 `review-packages/pure-d21-frontend.diff`：51 files，覆盖 `src/types/sse.ts` 协议信封/解析边界及与 D21 wire fixture 相关的测试/夹具；静态核对 `frontend_tool_result` 命中 0、`S-03` 命中 0，不夹带 Track B 身份批次。
- 合并包新增 11 个已有 D21 报告/审查文档（均新增文件，不参与代码编译/测试）：
  - `.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/`：`remediation-d21-protocol-plan.md`、`remediation-d21-protocol-review-brief.md`、`remediation-d21-protocol-k3-review.md`、`remediation-d21-protocol-backend-report.md`、`remediation-d21-protocol-frontend-report.md`、`remediation-d21-backend-ds-rereview.md`、`remediation-d21-backend-ds-final-review.md`、`remediation-d21-combined-k3-review-brief.md`、`remediation-d21-combined-k3-review.md`
  - `.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/review-packages/`：`remediation-d21-frontend-pure-package.md`、`remediation-d21-protocol-frontend-report.md`
- 文档目录被 `.superpowers/sdd/.gitignore` 忽略，合并包中以 new-file hunk 收录，可独立后续提交；不改变纯代码 post-image 的编译/测试结果。`remediation-d21-pure-package-report.md` 本身及生成的 `.diff/.stat` 未纳入 combined diff，避免自引用与包内递归。

## 3. 外部纯 Post-Image 验证（HEAD 归档 + 纯包）

### 3.1 后端

- Post-image：`<d21-pure-root>/postimage/backend`（由 `git archive HEAD backend` 展开后仅叠加纯 D21 后端改动）；编译输出：`<d21-pure-root>/classes`、`test-classes`、`runner`，未写入共享 `backend/target`。
- 工具链说明：本机 PATH 无 `mvn`，采用 `javac` + JUnit Platform Launcher 直接编译/运行；依赖 classpath 复制为 `<d21-pure-root>/cp.txt`（仅依赖清单，不使用共享 `backend/target` 的类产物）。
- 编译日志：
  - 主源码编译成功（RC=0）：`<d21-pure-log-dir>/backend-main-compile.log`
  - 全量 HEAD 测试编译首次失败（RC=1，仅 HEAD 基线测试/生产不兼容、与 D21 无关的 14 个文件）：`<d21-pure-log-dir>/backend-test-compile.log`
  - 排除 14 个后仍因 `perf/production` 依赖失败（RC=1）：`<d21-pure-log-dir>/backend-test-compile2.log`
  - 再排除 `perf/production` 后编译成功（714 个测试源文件，RC=0）：`<d21-pure-log-dir>/backend-test-compile3.log`
  - 基线排除清单共 22 个非 D21 文件：11 个其他包/run 测试（`ConversationFactClaimTakeoverRaceTest`、`ConversationFactPendingClaimGateTest`、`ConversationEventKernelRealRedisTest`、`CreateEntryHitlProtectionTest`、`MultiCardParkResumeTest`、`RecoveryCoordinatorCollaboratorContractTest`、`RecoveryCoordinatorDecisionConflictTest`、`RecoveryCoordinatorExecuteAuthorityTest`、`RecoveryCoordinatorExecuteTest`、`RecoveryCoordinatorRepairCTest`、`RecoveryCoordinatorTest`）+ 11 个 `perf/production` 文件。
- 实际运行结果（每类独立日志，均 0 failures/0 errors）：

| 测试类 | 通过/总数 | 日志绝对路径 |
| --- | --- | --- |
| `com.example.configmgr.ai.run.D21ProtocolBackendTest` | **8/8** | `<d21-pure-log-dir>/backend-D21ProtocolBackendTest.log` |
| `com.example.configmgr.ai.run.SseChatEmitterRecoveryTest`（pure 12 tests） | **12/12** | `<d21-pure-log-dir>/backend-SseChatEmitterRecoveryTest.log` |
| `com.example.configmgr.ai.run.ContextFrameWiringTest`（pure 5 tests） | **5/5** | `<d21-pure-log-dir>/backend-ContextFrameWiringTest.log` |
| `com.example.configmgr.ai.run.LiveConfirmCardFactsTest` | **2/2** | `<d21-pure-log-dir>/backend-LiveConfirmCardFactsTest.log` |
| `com.example.configmgr.ai.run.TurnKeepaliveTest` | **6/6** | `<d21-pure-log-dir>/backend-TurnKeepaliveTest.log` |
| `com.example.configmgr.ai.run.RunRegistryTerminalRecycleTest` | **3/3** | `<d21-pure-log-dir>/backend-RunRegistryTerminalRecycleTest.log` |
| 合并运行（上述 6 类） | **36/36** | `<d21-pure-log-dir>/backend-pure-tests.log` |

直接 emitter 套件为 `SseChatEmitterRecoveryTest` + `ContextFrameWiringTest` + `LiveConfirmCardFactsTest` + `TurnKeepaliveTest` + `RunRegistryTerminalRecycleTest`，pure 版合计 **28 tests** 全通过；加上 D21 8 项合计 **36/36**。

### 3.2 前端

- Post-image：`<d21-pure-root>/frontend-postimage/frontend`（`git archive HEAD frontend` + 已批准纯前端 diff 以 `git apply -p2` 应用，51 files）；外部复制 `node_modules` 后运行，未改动实际 worktree。
- `npm run typecheck`（`vue-tsc --noEmit`）：**RC=0，通过**；日志：`<d21-pure-log-dir>/frontend-typecheck.log`
- 直接入口测试（`node node_modules/vitest/vitest.mjs run ...`）：**4 个测试文件、104 tests 全部通过**；日志：`<d21-pure-log-dir>/frontend-pure-tests.log`
  - `tests/d21-multi-tab-boundary.spec.ts`：**30 passed**
  - `tests/b6-batch2b-api.spec.ts`：**13 passed**
  - `tests/sse-parser-boundary.spec.ts`：**25 passed**
  - `tests/ai-reasoning-frame.spec.ts`：**36 passed**
  - 合计：**104 passed (104)**，0 failed / 0 skipped。

## 4. NOT_RUN 与边界

- Maven 全生命周期（`mvn test` / `mvn verify`）：**NOT_RUN**（本机 PATH 无 `mvn`；改用外部 `javac` + JUnit Platform Launcher 实际编译/运行）。
- 后端全量测试套件：**NOT_RUN**（外部仅编译 714 个非基线不兼容测试源文件并运行 D21 与直接 emitter 6 类；基线不兼容的 22 个文件未纳入编译）。
- Track B/身份回归（`IdentityTrackBLiveTest`、`IdentityTrackBSnapshotTest`、`LiveB1MessageIdentityTest` 等）及 `SseChatEmitterRecoveryTest` 被剔除的 Track B 文本恢复测试：**NOT_RUN / 不在 pure D21 包内**。
- 前端全量测试、生产构建（`npm run build`）、E2E/Playwright：**NOT_RUN**；仅运行 typecheck 与报告所列 4 个直接测试入口。
- 真实 Redis / Redis Cluster、真实模型调用、浏览器 HAR / 跨页签验收：**NOT_RUN**。
- 实际 worktree 的 `git add/commit/push`：**NOT_EXECUTED**；工作树并行脏改动未触碰，新增文件仅为本报告与 `review-packages/pure-d21-backend.diff/.stat`、`pure-d21-combined.diff/.stat`。
