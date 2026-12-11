# AI Authoritative Recovery Completion Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 按原五项任务完成“权威快照 + 有序增量 + 被动恢复”的证据、缺陷和真实验收闭环，不再混入无关业务整改。

**Architecture:** 保留现有 `UiRunProjector`、`UiRunSnapshot`、原子 FrameStore、TerminalOutbox 和 claim/reissue 架构。先建立逐项证据矩阵，再按原 Task 1–5 集中补缺；只有当前主仓可复现的架构缺陷才修改生产代码，最终统一执行全量和故障矩阵。

**Tech Stack:** Java 21、Spring Boot、Spring AI、Redis/Redis Cluster、TypeScript、Pinia、Vue、Vitest、JUnit。

**Spec:** `docs/superpowers/specs/2026-12-11-ai-authoritative-recovery-completion-design.md`；原始权威为 `docs/research/AI对话刷新恢复官方开源实现调研与目标架构-2026-12-09.md` 和 `docs/superpowers/plans/2026-12-10-ai-authoritative-recovery.md`。

## Global Constraints

- 只处理原 Task 1–5 及必要支撑；计划外生产变化只审计，未经用户明确批准不得修改或回滚。
- 新生产修复必须先取得当前主仓上的具名测试 RED，再最小实现 GREEN；原始 RED 缺失的既有实现只能标记为“补充故障注入验证”。
- 不恢复旧逻辑、旧协议、旧数据兼容，不解除 TTL、C9/C10/C11、recordTurn/压缩写回、PlainText、History SW-5 等冻结项。
- 不新增依赖、不升级 Spring Boot/Spring AI，不修改 `AiJsonUtils`、`ObjectMapperCustomizers` 和用户 Jackson 基线。
- 施工期间每次只运行一个具名 Java 方法或一个具名前端 `it/test`；禁止整类、整 spec、多方法、循环或全量。只有 Task 7 可执行无排除全量。
- 代码只能 Read + Edit 精确修改；禁止脚本/正则批量修改、`replace_all`、codemod、IDEA `apply_patch`。前端禁止 IDEA 格式化。
- DeepSeek 施工，独立 DeepSeek 复审，K3.1 Pro 终审；每片报告包含“功能逻辑变化清单”。
- 生产变更必须实际编译，使用有效 standards ledger 和中文提交，禁止绕过 pre-commit。
- 证据写入 `.superpowers/sdd/2026-12-11-ai-authoritative-recovery-completion/`；最终报告写入 `docs/verification/AI权威恢复整改验收-2026-12-11.md`。
- 真实 Redis Cluster、多实例、多页签和真实模型不得以测试替身替代；NOT_RUN 不得写成 PASS。

## Review Focus

- 快照覆盖到 100、页面已应用到 105：仍从 100 重放；Task 6 使用 `本地已应用序号高于 coveredSeq 时仍从 coveredSeq 重放，不取最大值`。
- Stream 裁剪不得删除未被完整快照覆盖的尾部；Task 3 使用 `deltaPressureDoesNotTrimUncoveredFrames` 和 `boundaryTrimKeepsUncoveredTailAndRecordsRealWatermark`。
- 多页签收到同一 post-snapshot 请求：只有 claim 胜者执行；Task 5/6 使用 `sameTokenDifferentClaimantOnlyFirstWins` 和 `同 token 不同 claimant：仅 claim WON 的页签执行并回灌`。
- transcript 部分写入或 current 清理失败：outbox 保留并幂等重入；Task 4 使用 `partialTranscriptWriteOnlyAppendsMissingEntriesAndStaysPending` 和 `currentCleanupFailureKeepsOutboxAndNextRelayResumesAfterHistoryWritten`。
- 旧代次、异身份和迟到 reissue 不得污染新轮；Task 6 使用 `代次变化后身份不符快照不写旧缺口`、`代次变化后 reissue 迟到失败不写旧缺口`。

## 测试命令模板

后端具名方法，在 `backend/` 下每次只替换为一个选择器：

```bash
JAVA_HOME="<JAVA_HOME>" \
  "<IDEA_MAVEN>" \
  -B -o -s maven-settings.xml -Dtest='<Class>#<method>' -DfailIfNoTests=false test
```

前端具名用例，在 `frontend/` 下执行：

```bash
yarn vitest run '<spec-path>' -t '<exact-test-title>'
```

Expected 均为单一方法/用例真实执行，0 Failures、0 Errors；跳过或零匹配不算通过。

---

### Task 1: 建立范围与证据基线

**Files:**
- Create: `docs/verification/AI权威恢复整改证据矩阵-2026-12-11.md`
- Modify: `docs/delivery/development-standards-review.json`
- Commit existing approved design: `docs/superpowers/specs/2026-12-11-ai-authoritative-recovery-completion-design.md`
- Commit this plan: `docs/superpowers/plans/2026-12-11-ai-authoritative-recovery-completion.md`
- Create execution ledger: `.superpowers/sdd/2026-12-11-ai-authoritative-recovery-completion/progress.md`

**Interfaces:**
- Produces: 原计划 31 个 checkbox 的证据矩阵，以及 44 个生产文件的“原清单/必要支撑/独立批次”范围分类。
- Produces: Task 2–6 的缺口清单，每项标记 `VERIFIED / MISSING_EVIDENCE / MISSING_TEST / CURRENT_RED / NOT_RUN / FROZEN`。

- [ ] **Step 1: 建立证据矩阵。** 每个原计划步骤记录实现文件、测试方法、原始 RED/GREEN、复审/K3、编译/门禁、当前缺口；不得把报告自述直接写成实测通过。
- [ ] **Step 2: 建立范围清单。** 固定统计 `7d7b338f^` 至当前基线的生产文件；merge 提交不重复计数，计划外 14 个文件单独标记，不纳入后续施工授权。
- [ ] **Step 3: 由 K3.1 Pro 审核矩阵。** 只批准证据真实、边界清晰的 Task 2–6 缺口；CURRENT_RED 必须转严格 TDD，MISSING_EVIDENCE 只能转补充故障注入。
- [ ] **Step 4: 校验文档和暂存门禁。** 运行 `node scripts/ci/check-docs.mjs` 与 `node scripts/ci/check-d6-sync.mjs --standards`，预期均成功。
- [ ] **Step 5: 提交设计与基线。** 中文提交“建立权威恢复整改范围与证据基线”，不包含生产或测试代码。

### Task 2: 原 Task 1 投影、快照模型及生命周期闭环

**Files:**
- Audit only unless a current RED is approved: `UiRunProjector.java`、`UiRunSnapshot.java`、`RunStore.java`、`SessionKeyRegistry.java`、`SessionActivityRenewal.java`、`AiSessionPurgeService.java`
- Test: `UiRunProjectorTest.java`、`RunStoreUiSnapshotKeyTest.java`、`AiSessionPurgeServiceUiSnapshotTest.java`
- Update: `docs/verification/AI权威恢复整改证据矩阵-2026-12-11.md`

**Interfaces:**
- Consumes: Task 1 的原 Task 1 缺口清单。
- Produces: 唯一 UI 投影、pending/回执/草稿边界、run 同槽快照键和 purge/TTL 生命周期的可核验证据。

- [ ] **Step 1: 逐一运行基线选择器。** 分别为 `UiRunProjectorTest#formSubmittedValuesStaySeparateFromDraft`、`#toolStartLeavesProjectionUntouchedWhenArchiveFails`、`#hydrateRestoresPartsPendingResultReceiptAndTerminal`、`RunStoreUiSnapshotKeyTest#uiSnapshotKeysAreRunScopedAndShareTheRunSlot`、`#deleteRunRemovesUiSnapshotKeysInTheSameDelete`、`AiSessionPurgeServiceUiSnapshotTest#purgeRemovesUiSnapshotKeysOfSessionRuns`。
- [ ] **Step 2: 处理当前 RED。** 任一选择器失败时停止生产修改，登记最小复现；K3 批准测试后先写/保持失败测试，再修最小生产 hunk。不得借本步处理计划外失败。
- [ ] **Step 3: 补齐缺失证据。** 对正常 GREEN 但无原始 RED 的不变量，在隔离 worktree 撤销原实现对应 hunk，证明同一具名测试 RED；恢复实现后再证 GREEN，并标为补充故障注入。
- [ ] **Step 4: 编译与门禁。** 有生产变化时运行 `-DskipTests compile`、IDEA Reformat 和 standards 门禁；test-only 不需 ledger。
- [ ] **Step 5: 双审并提交任务结果。** 核对功能逻辑变化清单；无代码变化时只更新证据矩阵，有缺陷修复时提交测试与最小生产变化。

### Task 3: 原 Task 2 原子物化、快照 API 与裁剪闭环

**Files:**
- Audit only unless current RED: `FrameStore.java`、`RedisFrameStore.java`、`SseChatEmitter.java`、`RunStore.java`、`AiController.java`、`UiSnapshotView.java`
- Test: `RedisFrameStoreUiSnapshotAtomicTest.java`、`SseChatEmitterUiSnapshotMaterializationTest.java`、`ReattachLastSeqConformanceTest.java`
- Update evidence matrix.

**Interfaces:**
- Consumes: Task 2 的投影与快照键。
- Produces: 归档/快照/版本同成同败、hydrate 失败关闭和未覆盖尾部不裁剪的证据。

- [ ] **Step 1: 逐一运行基线选择器。** 分别为 `RedisFrameStoreUiSnapshotAtomicTest#failedAppendLeavesSnapshotAndVersionUntouched`、`#deltaPressureDoesNotTrimUncoveredFrames`、`#boundaryTrimKeepsUncoveredTailAndRecordsRealWatermark`、`SseChatEmitterUiSnapshotMaterializationTest#newEmitterHydrateFailureRefusesTerminalMaterial`、`#snapshotMissingWithExistingStreamFailsClosed`、`#hydrateRejectsTruncatedTail`。
- [ ] **Step 2: 单独核对 Reattach。** 仅对现行有序列协议用例取证；legacy 无 seq 用例保持冻结，不通过恢复旧兼容消红。
- [ ] **Step 3: 按 Task 2 Step 2/3 的同一协议处理 CURRENT_RED 或 MISSING_EVIDENCE。** delta 检查点和 XTRIM 属必要支撑，但真实 Redis 结果只能留到 Task 7。
- [ ] **Step 4: 编译、双审并提交任务结果。** 保留缺快照失败关闭、版本 fence 和裁剪负例。

**Task3证据合规纠正（fix round 1，仅文档）：**
- 八方法聚合跑 `t3-r3-final-regression` 违反 Global Constraints，仅作非合规过程记录，不作合规证据；合规证据只用六选择器 6/6 与两个 Reattach 2/2 的逐方法日志/XML。
- FI-1/2 注入 `FakeFrameRedis` 测试替身、FI-7 注入 `RunStoreFrameStore` 测试适配器，均不证明生产 Redis/多实例。
- 真实编译证据取绿色测试运行内 `Compiling 387 source files`；`Nothing to compile` 的独立 `-DskipTests compile` 不计。

### Task 4: 原 Task 3 终态 outbox 与 relay 闭环

**Files:**
- Audit only unless current RED: `TerminalOutbox.java`、`TerminalOutboxRelay.java`、`RunStore.java`、`ResilientChatService.java`、`ResumeService.java`、`StartupResumeRunner.java`、`TranscriptEntries.java`、`TranscriptEntry.java`
- Test: `RunStoreTerminalOutboxAtomicTest.java`、`TerminalOutboxRelayTest.java`、`TerminalTranscriptOrderTest.java`
- Update evidence matrix.

**Interfaces:**
- Produces: 首个终态不可覆盖、取消优先、transcript 确认后 current 清理及失败可重入的证据。

- [ ] **Step 1: 逐一运行基线选择器。** 分别为 `RunStoreTerminalOutboxAtomicTest#terminalCommitWritesRunStateUiSnapshotAndOutboxInOneScript`、`#terminalCommitRefusesToOverwriteFirstTerminal`、`TerminalOutboxRelayTest#partialTranscriptWriteOnlyAppendsMissingEntriesAndStaysPending`、`#currentCleanupFailureKeepsOutboxAndNextRelayResumesAfterHistoryWritten`、`TerminalTranscriptOrderTest#terminalEntriesFollowTheProjectorTimelineWithoutStreamRescan`、`#terminalCommitPrecedesRelayAndNoDirectTranscriptAppendHappens`。
- [ ] **Step 2: 对缺失 RED 的原子性和 relay 故障做补充故障注入。** 每次只注入一种失败，验证 outbox 不丢、条目不重复、current 不提前清理。
- [ ] **Step 3: 当前 RED 转严格 TDD。** 若触及 C10/C11 或冻结写回，只登记并停止，不自行修改产品语义。
- [ ] **Step 4: 编译、双审并提交任务结果。** 真实多实例和 Redis IT 保持 Task 7 NOT_RUN 边界。

### Task 5: 原 Task 4 reissue、claim 与结果令牌闭环

**Files:**
- Audit only unless current RED: `RunStore.java`、`PendingToolCall.java`、`ConfirmGate.java`、`SpToolCallingManager.java`、`HostForm.java`、`AiController.java`、`FrontendToolClaimRequest.java`、`FrontendToolReissueRequest.java`、`FrontendToolResultRequest.java`
- Test: `UiSnapshotPendingRestoreTest.java`、`FrontendToolReissueClaimTest.java`、`FrontendToolResultClaimTokenTest.java`
- Update evidence matrix.

**Interfaces:**
- Produces: 同 token 单胜者、stale/cancelled 不执行、结果只重发及 reissue 新 seq 大于 coveredSeq 的证据。

- [ ] **Step 1: 逐一运行基线选择器。** 分别为 `UiSnapshotPendingRestoreTest#sameTokenDifferentClaimantOnlyFirstWins`、`#staleEpochClaimIsRefusedWithoutWriting`、`#reissuedRequestFrameSeqExceedsCoveredSeq`、`FrontendToolReissueClaimTest#claimSecondTabLosesWhileFirstTabWins`、`#reissueRedisFailureReturns503InsteadOfNothingToReissue`、`FrontendToolResultClaimTokenTest#tokenMismatchReturnsConflictWithoutExecuting`。
- [ ] **Step 2: 对缺证据的 claim 竞争和 token rotation 做补充故障注入。** 不得 mock WON 或放宽 `outcome===WON && won===true`。
- [ ] **Step 3: 当前 RED 转严格 TDD。** 保留 HITL 与自动前端工具边界，不恢复工具名特判。
- [ ] **Step 4: 编译、双审并提交任务结果。** 自然多页签和跨实例竞争留到 Task 7。

### Task 6: 原 Task 5 前端快照续传与被动恢复闭环

**Files:**
- Audit only unless current RED: `frontend/src/api/ai.ts`、`frontend/src/types/ai.ts`、`frontend/src/stores/ai.ts`
- Read-only: `frontend/src/types/sse.ts`（仅消费 executionToken 帧字段，不修改）
- Test: `restore-snapshot-wholesale.spec.ts`、`recovery-passive-anchor.spec.ts`、`frontend-tool-live-claim.spec.ts`
- Update evidence matrix.

**Interfaces:**
- Consumes: Task 2–5 的快照、coveredSeq、reissue 和 claim 契约。
- Produces: 快照整体替换、严格 coveredSeq 续传、零副作用重放和草稿保留的证据。

- [ ] **Step 1: 逐一运行基线选择器。** 分别为 restore spec 的 `整体替换 parts 并直接恢复快照回执，游标与续收锚点均为 coveredSeq`、`快照恢复本身零副作用：不执行前端工具、不回灌`、`本地已应用序号高于 coveredSeq 时仍从 coveredSeq 重放，不取最大值`；passive spec 的 `coveredSeq 为 null 且快照读取失败：保留正文与游标，标记缺口，不建连也不回退 history`；claim spec 的 `seq <= coveredSeq 的请求帧零执行、零认领`、`同 token 不同 claimant：仅 claim WON 的页签执行并回灌`。
- [ ] **Step 2: 逐一运行代次负例。** `代次变化后身份不符快照不写旧缺口`、`代次变化后 reissue 迟到失败不写旧缺口`、`resetSession 迟到回包：不写缺口、零执行`。
- [ ] **Step 3: 对缺失原始 RED 的恢复连接和段序修复做补充故障注入。** 新当前 RED 必须先有具名失败用例，再改最小生产 hunk；不得修改无关发送、设置或导入逻辑。
- [ ] **Step 4: 有生产变化时运行 `yarn typecheck` 和 `yarn build`。** 随后双审并提交任务结果。

### Task 7: 无排除全量、真实故障矩阵与最终交付

**Files:**
- Modify: `docs/superpowers/plans/2026-12-10-ai-authoritative-recovery.md`，只勾选有证据的步骤。
- Create: `docs/verification/AI权威恢复整改验收-2026-12-11.md`
- Modify if required: `docs/delivery/development-standards-review.json`
- Complete execution ledger.

**Interfaces:**
- Consumes: Task 1–6 全部证据和任务级通过结果。
- Produces: 最终范围、全量计数、真实场景结果、冻结项和 NOT_RUN 环境边界。

- [ ] **Step 1: 在最新 main 执行后端无排除全量。** `mvn -B -o -s maven-settings.xml test`，记录真实 Tests/Failures/Errors/Skipped；不 clean、不隐藏残留 class。
- [ ] **Step 2: 分别执行前端 `yarn typecheck`、无排除 `yarn test`、`yarn build`。** 记录文件/用例计数、unhandled 和 timeout；test 红后仍执行 build。
- [ ] **Step 3: 分别执行四个显式真实 Redis IT。** 无对应环境时逐项 NOT_RUN，不以 FakeLeaseRedis 或单机替身代替 Cluster。
- [ ] **Step 4: 执行真实故障矩阵。** 覆盖快照损坏、版本 CAS、缺段/XTRIM、outbox 部分失败、连续刷新、多卡、取消、多页签 claim 和多实例接管；失败返回所属 Task，按严格 TDD 修复，不直接改断言。
- [ ] **Step 5: 按 AGENTS.md 历史方式启动 htax 后端 8081、前端 5202 和 deepseek-flash。** 完成正常对话、知识库、配置查询、草稿、双卡、导出/下载、停止、取消/拒绝、会话过期、不同页面发起及各阶段连续刷新。
- [ ] **Step 6: 形成最终报告。** 分开列原五任务成果、独立批次、全量计数、真实场景、冻结项和 NOT_RUN；全量或关键矩阵仍红时不得宣称全部完成。
- [ ] **Step 7: 独立 DeepSeek 全量报告复核、K3.1 Pro 最终审查后提交推送。** 最终只提交有证据支持的计划勾选和验收文档。
