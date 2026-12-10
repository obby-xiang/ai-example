# AI Authoritative Snapshot Recovery Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 AI 对话刷新恢复替换为“权威快照 + 有序增量 + 被动恢复”，消除正文、思考、工具卡和表单在刷新、断线及多实例场景下的丢失、重复与重复副作用。

**Architecture:** `SseChatEmitter` 的统一 `UiRunProjector` 同时服务 SSE、UI 快照与终态 outbox；帧归档、快照和版本在现有 run 槽 Lua 中原子推进。前端整体应用快照后只从该快照 `coveredSeq` 续传，缺段重新取快照；自动前端工具通过 post-snapshot 新请求帧和服务端 claim 恢复，重放本身不执行副作用。

**Tech Stack:** Java 21、Spring Boot、Spring AI、Redis Cluster、TypeScript、Pinia、Vue、Vitest、JUnit。

**Spec:** `docs/research/AI对话刷新恢复官方开源实现调研与目标架构-2026-12-09.md`；K3.1 Pro 最终审查记录见主会话 `agent-1649`（2026-12-10）。

## Global Constraints

- 最终只存在一种恢复算法；禁止 history/mirror 双读、旧协议兼容、灰度双跑或 `complete:false` 回退 history。
- 快照整体替换后必须严格从该快照 `coveredSeq` 续传，禁止与 `appliedSeq` 取大；`runSeq` 仅作当前连接内去重。
- 快照只分完整可恢复与不可用；不得静默截断、返回 `coveredSeq=0` 或把读取失败伪装成空快照。
- 项目未上线，不保留旧逻辑、旧协议、旧数据或历史运行时状态兼容。
- 代码只能使用内置 Read + Edit 精确修改；禁止脚本/正则批量修改、`replace_all`、codemod、IDEA `apply_patch`。后端只在主仓合并前使用 IDEA Reformat；前端禁止 IDEA 格式化。
- 每次只能运行一个具名 Java 测试方法或一个具名前端 `it/test`；禁止整类、整 spec、多方法、循环或全量测试。编译和构建按项目门禁执行。
- 每片施工报告必须包含独立“功能逻辑变化清单”；DeepSeek 施工后由独立 DeepSeek 复审，再由 K3.1 Pro 终审，全部通过后才可提交、合入和推送。
- 提交前完成 staged 逐 hunk 审查、实际编译、中文提交信息、`development-standards-review.json` 有效指纹和 `node scripts/ci/check-d6-sync.mjs --standards`。
- 不把 NOT_RUN 写成 PASS；最终由 DeepSeek 使用最新代码和真实模型做全量回归复测。
- 运行证据统一写入仓外 `<RUNTIME_LOG_DIR>/authoritative-recovery-20261210/`，不得提交运行日志、数据库或本地密钥。

## Review Focus

- 快照覆盖到 100、页面曾应用到 105：整体替换后仍从 100 重放，测试位于批次 5。
- Stream 裁剪不得裁掉未被任何完整快照覆盖的尾部，测试位于批次 2。
- 多页签同时收到 post-snapshot 工具请求：只有服务端 claim 胜者执行，测试位于批次 4、5。
- transcript 部分写入或 current 清理失败：outbox 重入且不重复条目、不提前删除，测试位于批次 3。
- 取消/过期表单保留草稿，提交回执由快照恢复且不混入 `submittedValues`，测试位于批次 1、5。

---

### Task 1: 统一投影、快照模型及生命周期

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/run/UiRunSnapshot.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/run/UiRunProjector.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify comments only: `backend/src/main/java/com/example/configmgr/ai/tenant/RunKeyScope.java`
- Modify comments only: `backend/src/main/java/com/example/configmgr/ai/run/RedisFrameStore.java`
- Modify comments only: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SessionKeyRegistry.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SessionActivityRenewal.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/AiSessionPurgeService.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/UiRunProjectorTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreUiSnapshotKeyTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/session/AiSessionPurgeServiceUiSnapshotTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/SessionKeyRegistryTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreSlidingTtlTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/ClusterSlotTest.java`
- Test as required by the projection extraction: `backend/src/test/java/com/example/configmgr/ai/run/CancelTranscriptRecoveryTest.java`
- Test as required by the projection extraction: `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterFramesTest.java`
- Test as required by the projection extraction: `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterFrameStoreTest.java`
- Test as required by the projection extraction: `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterReasoningFramesTest.java`
- Test as required by the projection extraction: `backend/src/test/java/com/example/configmgr/ai/run/SystemRejectedTranscriptTest.java`
- Test as required by the projection extraction: `backend/src/test/java/com/example/configmgr/ai/run/TerminalTranscriptRecoveryTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreTenantIsolationTest.java`

**Interfaces:**
- Produces: `UiRunProjector` 作为唯一 UI 投影，包含有序 text/reasoning/tool parts、工具参数/结果/preflight、pending 顺序、`decision/decidedAt/submittedValues/status/outcome/result`。
- Produces: pending 自包含 `toolCallId/kind/name/args/status/req/outcome/result/preflight/batchIndex/decision/decidedAt/submittedValues/executed/executedBy/claimedAtMs/claimedEpoch/expiresAt/irreversible`；tool_result 同步收敛对应 pending 与 tool part。
- Produces: `UiRunSnapshot` 包含 `runId/sessionId/tenantId/userId/runEpoch/snapshotVersion/coveredSeq/status/parts/pending/terminal/materializedAtMs`；terminal 结构化保留 `type/cancelled/code/message/model/usage`；Long 在 JSON 中使用十进制字符串。
- Produces: `ai:uisnap:{runTag}`、`ai:uiver:{runTag}` 键及统一读取、续期、删除能力；与 `ai:run` 同槽同 TTL。
- Produces: 所有投影写入与快照读取使用同一把 `emitLock`，且只有帧归档成功后才允许修改投影；失败不得留下未入档事实。
- Consumes temporarily: `archivedTranscriptTimeline` 仅是既有 transcript 的只读派生缓存，严禁作为 `uiSnapshot()` 数据源；Task 3 随 outbox 切换删除，不属于旧数据兼容。

- [ ] **Step 1: 写投影与键生命周期故障测试。** 分别覆盖工具结果/preflight/回执/顺序、表单提交值与草稿分离、purge 删除新键、TTL 同步；每个测试方法单独 RED。
- [ ] **Step 2: 提取并补全唯一 `UiRunProjector`。** 替代 `transcriptTimeline`，不得平行维护第二份 UI 状态；SSE、后续快照和 outbox 均消费同一投影。
- [ ] **Step 3: 接入快照键生命周期。** 登记 `SessionKeyRegistry`、滑动续期、run 删除和会话 purge；不引入数据库访问。
- [ ] **Step 4: 各新增测试方法单独 GREEN。** 记录实际方法名与日志，禁止整类运行。
- [ ] **Step 5: 编译、双审并提交本批。** 同时纳入用户已批准的 `AGENTS.md` 身份自证简化及本计划文档；功能逻辑变化未审定不得提交。

### Task 2: 原子物化、裁剪约束及快照 API

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/FrameStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RedisFrameStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/UiRunProjector.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify as required for the new error code: `backend/src/main/java/com/example/configmgr/common/ErrorCodes.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/web/dto/UiSnapshotView.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RedisFrameStoreUiSnapshotAtomicTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterUiSnapshotMaterializationTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/UiRunProjectorTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/InMemoryFrameStore.java`
- Test fixture required by the APPEND script marker: `backend/src/test/java/com/example/configmgr/ai/run/FakeFrameRedis.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RedisFrameStoreTerminalKeyTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/web/AiControllerUiSnapshotTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/web/AiControllerRunsCurrentTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/conformance/ReattachLastSeqConformanceTest.java`

**Interfaces:**
- Consumes: Task 1 的 `UiRunProjector`、`UiRunSnapshot` 和快照键。
- Produces: `GET /api/ai/runs/{runId}/ui-snapshot`；`/runs/current` 仅增加 `runEpoch/snapshotVersion/coveredSeq` 并删除 `archiveMaxSeq`。
- Produces: 现有 `GET /api/ai/events/{runId}?lastSeq=coveredSeq` 作为唯一增量通道，不新增 SSE 帧型。

- [ ] **Step 1: 写原子物化与裁剪故障测试。** 验证 XADD/快照/版本同成同败、失败不扇出、快照损坏不归零，以及不得裁掉未覆盖尾部；逐方法 RED。
- [ ] **Step 2: 扩展现有 APPEND Lua。** 在 `start/message_start/message_end/tool_start/tool_result/confirm_request/confirm_decision/frontend_tool_request/frontend_tool_result/suspended/done/error` 物化；`delta` 仅由 Stream 增量承担。
- [ ] **Step 3: 接入 emitter 接管重建。** 新 emitter 出帧前必须先“最近快照 + Stream 尾部”重建投影；失败则拒绝出帧。必须分别增加单方法测试：快照 hydrate 后恢复完整 pending/result/receipt；result-first 尾部重放后 Pending/Tool 同源。hydrate 必须以权威快照为底，不得用空投影重放替代。
- [ ] **Step 4: 提供快照 API。** 读取失败返回 `503 AI_SNAPSHOT_UNAVAILABLE`；缺段只重新取快照，不回退 history。
- [ ] **Step 5: 各新增测试方法单独 GREEN，编译、双审并提交本批。**

### Task 3: 终态 outbox 与跨槽幂等 relay

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/run/TerminalOutbox.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/run/TerminalOutboxRelay.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SessionKeyRegistry.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SessionActivityRenewal.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/AiSessionPurgeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/CancelledRunFinalizer.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/StartupResumeRunner.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/history/ConversationTranscriptStore.java`
- Modify terminal projection: `backend/src/main/java/com/example/configmgr/ai/history/TranscriptEntries.java`
- Modify terminal projection: `backend/src/main/java/com/example/configmgr/ai/history/TranscriptEntry.java`
- Modify terminal projection: `backend/src/main/java/com/example/configmgr/ai/run/UiRunProjector.java`
- Modify terminal resume: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify snapshot history completeness: `backend/src/main/java/com/example/configmgr/ai/web/dto/UiSnapshotView.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Test fixture: `backend/src/test/java/com/example/configmgr/ai/run/FakeLeaseRedis.java`
- Test direct ring-out contract: `backend/src/test/java/com/example/configmgr/ai/web/AiControllerRingOutExitTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreTerminalOutboxAtomicTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/TerminalOutboxRelayTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/TerminalTranscriptOrderTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/CancelTranscriptRecoveryTest.java`
- Test old-path replacement: `backend/src/test/java/com/example/configmgr/ai/run/TerminalTranscriptRecoveryTest.java`
- Test old-path replacement: `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterFrameStoreTest.java`
- Test old-path replacement: `backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterReasoningFramesTest.java`
- Test old-path replacement: `backend/src/test/java/com/example/configmgr/ai/run/SystemRejectedTranscriptTest.java`
- Test startup outbox discovery: `backend/src/test/java/com/example/configmgr/ai/run/StartupResumeRunnerTest.java`
- Test direct key lifecycle contracts: `backend/src/test/java/com/example/configmgr/ai/run/SessionKeyRegistryTest.java`
- Test direct key lifecycle contracts: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreSlidingTtlTest.java`
- Test direct key lifecycle contracts: `backend/src/test/java/com/example/configmgr/ai/run/ClusterSlotTest.java`
- Test direct key lifecycle contracts: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreTenantIsolationTest.java`
- Test direct purge contract: `backend/src/test/java/com/example/configmgr/ai/session/AiSessionPurgeServiceUiSnapshotTest.java`

**Interfaces:**
- Produces: `ai:termout:{runTag}`；一次 run 槽 Lua 原子写 `ai:run/ai:runstate/ai:uisnap/ai:uiver/ai:termout`。
- Produces: relay 状态推进为 transcript 全部确认 → `HISTORY_WRITTEN` → 条件清理 current → 删除 outbox；所有步骤幂等且失败可重入。
- Produces: `historyComplete=true` 仅表示全部 transcript entries 已确认；`false` 必须同时 `transcriptDegraded=true`。

- [ ] **Step 1: 写终态原子性、部分写入重入、current 清理失败和取消优先测试，逐方法 RED。**
- [ ] **Step 2: 所有成功/失败/取消/空回复/环外异常出口统一 commitTerminal。** 终态条目只来自统一投影，不再扫描 Stream 反推。
- [ ] **Step 3: 实现严格 relay。** `clearSessionCurrent` 提取返回结果且失败抛错的变体，禁止吞异常冒充成功；触发面仅终态快路径和现有启动/resume 入口，不新增无界周期轮询。
- [ ] **Step 4: 归档 done 前走同步快路径。** 异步 relay 完成后不发第二个 done；快照按 outbox 当前状态派生历史完整性。
- [ ] **Step 5: 各新增测试方法单独 GREEN，编译、双审并提交本批。**

### Task 4: 自动前端工具 live 请求与 claim 协议

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/web/FrontendToolClaimRequest.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/web/FrontendToolReissueRequest.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/FrontendToolResultRequest.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PendingToolCall.java`
- Modify claim projection fields: `backend/src/main/java/com/example/configmgr/ai/run/UiRunSnapshot.java`
- Modify claim projection fields: `backend/src/main/java/com/example/configmgr/ai/run/UiRunProjector.java`
- Modify token error code: `backend/src/main/java/com/example/configmgr/common/ErrorCodes.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify structural HITL classification: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify structural HITL classification: `backend/src/main/java/com/example/configmgr/ai/form/HostForm.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/web/FrontendToolReissueClaimTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/web/FrontendToolResultClaimTokenTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/UiSnapshotPendingRestoreTest.java`

**Interfaces:**
- Produces: `POST /api/ai/runs/{runId}/frontend-tool-requests/reissue`，体为 `{runEpoch,snapshotVersion}`。
- Produces: `POST /api/ai/frontend-tool-claim`，体为 `{runId,runEpoch,toolCallId,executionToken,claimantId}`，返回 `WON/LOST/STALE/CANCELLED`；同令牌不同 claimant 不得同时 WON。
- Produces: 自动工具 `/frontend-tool-result` 校验同一 `executionToken + claimantId`；claim 与快照版本更新同槽原子完成，`executedBy` 仍只表示服务实例。

- [ ] **Step 1: 写双页签仅一胜者、重复 reissue、stale epoch、claim 后崩溃不重跑、结果 token 不符测试，逐方法 RED。**
- [ ] **Step 2: 实现 reissue。** 仅对自动 `FRONTEND + PENDING + req=true + 未claim + 未executed + 无终态结果` 归档现有 `frontend_tool_request`，新 seq 必须大于该快照 coveredSeq。
- [ ] **Step 3: 实现服务端 claim/fence。** 只有 `WON` 可执行；其他结果不得执行；claim 后崩溃不得自动解认领重跑。
- [ ] **Step 4: 结果只允许重发，不允许重复调用执行器。** 删除任何工具名特判，不新增 SSE 帧型。
- [ ] **Step 5: 各新增测试方法单独 GREEN，编译、双审并提交本批。**

### Task 5: 前端同批切流并删除旧恢复算法

**Files:**
- Modify: `frontend/src/api/ai.ts`
- Modify: `frontend/src/types/ai.ts`
- Modify: `frontend/src/stores/ai.ts`
- Create: `frontend/tests/restore-snapshot-wholesale.spec.ts`
- Create: `frontend/tests/recovery-passive-anchor.spec.ts`
- Create: `frontend/tests/frontend-tool-live-claim.spec.ts`
- Modify: `frontend/tests/ai-resume-anchor-pending.spec.ts`
- Modify: `frontend/tests/ai-store-recovery-fix.spec.ts`
- Modify: `frontend/tests/ai-replay-snapshot-tool-gate.spec.ts`
- Modify: `frontend/tests/recovery-duplicate-restore.spec.ts`
- Modify direct deleted-API assertions: `frontend/tests/long-numeric-contract.spec.ts`
- Modify as required by direct assertions: `frontend/tests/ai-form-unsubmitted-draft.spec.ts`

**Interfaces:**
- Consumes: Tasks 1–4 的快照、增量、reissue 和 claim API。
- Produces: 单一恢复入口“使旧连接失效 → 快照整体替换 parts → 重置去重游标为 coveredSeq → reissue → 增量续传”。
- Produces: 快照回执直接恢复只读卡；sessionStorage 只承担草稿，不作第二事实源。

- [ ] **Step 1: 写快照整体重建、零副作用、同版本幂等、回执恢复及 coveredSeq+5 仍从 coveredSeq 重放测试，逐 `it` RED。**
- [ ] **Step 2: 写 `seq<=coveredSeq` 零执行、post-snapshot 仅 claim 胜者执行、本地结果仅重发测试，逐 `it` RED。**
- [ ] **Step 3: 同批替换恢复入口。** 删除 `RecoveryReplayMode/recoveryReplayPlan/positiveSeq/hasRecoverableScene/persistentMaterializedToolSeq`、`await-history/replay-empty`、所有 `?? '0'` 回放和本地回执 overlay。
- [ ] **Step 4: 删除恢复即执行。** 移除 `drivePendingFrontendTools`、`RoundGuard.recovery`、回放执行分支、`isReplaySafeWithoutSnapshotFact/snapshotExecutionFact`；保留实时工具正常路径与当前连接去重。
- [ ] **Step 5: 保留普通 history 分页与草稿生命周期。** 取消/过期只读保留草稿；权威提交回执优先，整体替换 parts 不清 sessionStorage。
- [ ] **Step 6: 各新增及改写用例逐 `it` GREEN，执行 `npm run build`，双审并提交本批。**

### Final Verification: DeepSeek 全量真实回归

- [ ] 使用最新 main 构建并按 `AGENTS.md` 历史方式启动后端 8081、前端 5202，核查启动日志、真实模型与 Redis 健康。
- [ ] 全量覆盖正常对话、知识库、配置查询、创建/继续草稿、选择卡、筛选卡、导出启动、下载、取消/拒绝、停止、会话过期及不同页面发起对话。
- [ ] 在正文、思考、工具参数、单卡、多卡、提交中、取消、post-park、done 前后分别连续刷新多次，并继续后续流程。
- [ ] 覆盖 history 滞后、缺段、归档裁剪、断线、终态写失败、多实例接管、多页签工具 claim 和表单草稿恢复。
- [ ] 所有失败只登记并由 DeepSeek 分析、K3.1 Pro 确认修复方案；不得把未执行、环境缺失或既有失败写成通过。
