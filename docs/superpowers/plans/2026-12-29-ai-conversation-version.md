# AI 对话主版本停止写入 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在新版本实例中，让旧主版本 AI 会话保留只读历史，同时阻断用户和后台的一切继续对话业务写入，并允许手动新建和 purge。

**Architecture:** 以现有会话锚点中的 `conversationVersion` 为唯一事实源，通过 `AiConversationVersionGuard` 在外部请求、服务入口和后台候选准入处判定。已准入 CURRENT 的下游不再重复检查；读取去掉旧版续期/清理副作用，purge 保持完整清理例外。滚动混跑窗口按用户决定不额外治理。

**Tech Stack:** Java 21、Spring Data Redis、JUnit、AssertJ、Maven、Vue 3、TypeScript、Playwright/Vitest。

**Spec:** `docs/superpowers/specs/2026-12-29-ai-conversation-version-design.md`

## Global Constraints

- 当前基线 `6a71770bf30d32b8408008dc84203b56a73e49f8`；只在 `<WORKTREE>` 施工。
- 硬编码唯一 `CURRENT = 1L`；版本只存会话锚点，不新增第二版本事实源、迁移、回填、双读或兼容层。
- 支持滚动部署，但不处理混跑窗口；不得新增 Redis 全局版本、发布状态机或停实例要求。
- 不修改 `AiReleaseCacheVersion` 或模型/知识库缓存；不自动新建或重发。
- Guard 必须区分 CURRENT/UNSUPPORTED/INVALID/NOT_FOUND/UNAVAILABLE/PURGING；禁止以 boolean 折叠未知状态或 fail-open。
- 版本门只放在用户、服务和后台准入边界及只读副作用点；不塞进 purge 共享低层，不给每个 Lua/数据类型加版本。
- 旧版已 claim work 不得写 complete/handoff/retry/release；无 snapshot、非法 member、不可知身份不写不删。
- 每批先写失败测试再实现；只跑本批及相关测试，失败必须与 BASE 对照，禁止冒称全绿。
- 禁止 CU、子agent再派、服务启动、真实模型/浏览器，除非用户后续另行要求；提交前遵守项目完整门禁。

## Review Focus

- 首版无版本锚点必须 INVALID，后续合法旧版才 UNSUPPORTED；由 Task 1 固定。
- resume 不得先写 lease 再读版本；由 Task 2 固定。
- 只读 history/context/current/runs 不得续期或清索引；由 Task 3 固定。
- 已 claim 旧 work 不能通过普通完成/失败收尾产生写；由 Task 4 固定。
- purge 与普通 cancel 共用低层不得被误伤或成为旁路；由 Tasks 2/4 固定。
- 前端 status、history、自动重连顺序及直接 409 必须统一只读；由 Task 5 固定。

---

### Task 1: 会话锚点、Guard 与 status

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/session/AiConversationVersionGuard.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/session/AiConversationVersionException.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/AiSessionService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/SessionPurgeGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiSessionController.java`
- Modify: `backend/src/main/java/com/example/configmgr/common/ErrorCodes.java`
- Modify: `backend/src/main/java/com/example/configmgr/common/GlobalExceptionHandler.java`
- Modify: `backend/src/main/resources/messages_zh.properties`, `messages_en.properties`
- Test: `backend/src/test/java/com/example/configmgr/ai/session/AiConversationVersionGuardTest.java`, `AiSessionServiceStatusTest.java`, `AiSessionServiceRegistrationUnavailableTest.java`, `AiSessionCollisionProtectionTest.java`, `AiSessionTenantIsolationTest.java`, `backend/src/test/java/com/example/configmgr/ai/web/AiSessionControllerTest.java`

**Interfaces:**
- Produces: `AiConversationVersionGuard.CURRENT = 1L`、`VersionDecision evaluate(...)`、`requireCurrent(...)`，状态为 CURRENT/UNSUPPORTED/INVALID/NOT_FOUND/UNAVAILABLE/PURGING。
- Produces: 409 `AI_CONVERSATION_VERSION_UNSUPPORTED` 与 503 `AI_CONVERSATION_VERSION_INVALID`。
- Produces: 锚点 JSON 的不可变整数 `conversationVersion`。

- [ ] **Step 1:** 写失败测试，覆盖 CURRENT、合法旧版、无版本、非整数/坏JSON、缺锚点、Redis异常、purge优先；新建写版本、EXISTED不覆盖不续期、存在性读取不隐式创建。
- [ ] **Step 2:** 运行 `mvn -f backend/pom.xml -Dtest=AiConversationVersionGuardTest,AiSessionServiceStatusTest,AiSessionServiceRegistrationUnavailableTest,AiSessionCollisionProtectionTest,AiSessionTenantIsolationTest,AiSessionControllerTest test`，确认因版本能力不存在或旧断言与新规格冲突而失败。
- [ ] **Step 3:** 实现 Guard、锚点字段和错误映射；`registerInternal` 已有锚点直接 EXISTED，不 refresh；`hasExistingSession/hasSession` 不再隐式登记或续期；purge 合并保留版本。
- [ ] **Step 4:** 重跑同一命令，预期全过；保存日志。

### Task 2: 用户写入口与服务内二次准入

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`（强制持有 Guard 并提供准入委托，不在共享写口加门）
- Test: 新建 `backend/src/test/java/com/example/configmgr/ai/web/AiControllerConversationVersionTest.java`
- Test: 新建 `backend/src/test/java/com/example/configmgr/ai/run/ResumeServiceConversationVersionTest.java`
- Test: 相关 `AiControllerChatGateTest.java`, `AiControllerConfirmStateUnavailableTest.java`, `AiControllerFrontendResultTest.java`, `AiControllerSessionExpiryTest.java`, `AiControllerResumeOutcomeMappingTest.java`

**Interfaces:**
- Consumes: Task 1 Guard 与版本错误。
- Produces: chat/confirm/frontend-tool-result/resume/cancel/client-request/非probe events 在首个副作用前拒绝旧版；resume 在 lease 前只读判定。

- [ ] **Step 1:** 为每个入口写旧版零写入测试，验证 SessionGate、clientRequest、context、pending、取消旗标、lease、queue、业务工具均未调用；补 snapshot/sessionId 不可知、Redis异常、当前版本正常路径。
- [ ] **Step 2:** 运行上述新测试，确认旧版仍可进入写链而失败。
- [ ] **Step 3:** 在 Controller 首个副作用前接入 Guard；在 ResilientChatService.chat 二次校验；ResumeService 在 acquireRunLease 前只读解析，并在 resume(Lease)/resumeInternal 首个写前复核。
- [ ] **Step 4:** 重跑新测试及相关回归，保存计数与日志。

### Task 3: 合法旧版只读且零副作用

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/AiSessionService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/SessionActivityRenewal.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/context/RedisContextStateStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/history/ConversationTranscriptStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Test: 新建 `SessionActivityRenewalConversationVersionTest.java`, `RedisContextStateStoreConversationVersionTest.java`, `ConversationTranscriptStoreConversationVersionTest.java`, `RunStoreConversationVersionReadTest.java`
- Test: 相关 `SessionActivityRenewalTest.java`, `ConversationTranscriptStoreTest.java`, `RunStoreTouchTest.java`, `RunStoreRunIndexPruneTest.java`, `AiControllerRunsCurrentTest.java`, `AiControllerHistoryTranscriptTest.java`, `AiControllerContextEndpointTest.java`

**Interfaces:**
- Produces: 合法旧版只读投影保留；所有普通 renewal、touch、run-list/recovery 清理对非 CURRENT 和不可知状态跳过。

- [ ] **Step 1:** 写旧版及锚点缺失时 history/context/runs/current 读取成功但 TTL/索引不变的失败测试；覆盖 throttle SET NX 前停止、无 renewal 的直接 EXPIRE、snapshot缺失/非法member不ZREM。非法 sessionId 必须沿用统一校验失败，禁止通过号形或有无锚点绕过版本判定。
- [ ] **Step 2:** 运行新增测试并确认失败。
- [ ] **Step 3:** 在各续期/清理副作用前接入 Guard；不改变读取投影，不把跳过清理写成清理成功。
- [ ] **Step 4:** 重跑新增及相关测试，保存日志。

### Task 4: 后台恢复、通知与取消准入

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/StartupResumeRunner.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`（恢复发现 `appendDiscovered → recoveryRun → reconcileRecoveryDue/reconcileTerminalRecoveryCandidate` 准入）
- Modify: `backend/src/main/java/com/example/configmgr/ai/recovery/RedisRecoveryWorkQueue.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeNotifyListener.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/CancelledRunFinalizer.java`
- Test: 新建对应 `*ConversationVersionTest.java`
- Test: 相关 `StartupResumeRunnerFrontendExpiryTest.java`, `StartupResumeRunnerRuntimeSweepTest.java`, `StartupResumeRunnerCanceledRunTest.java`, `ConfirmGateExternalCycleSingleFlightTest.java`, `ConfirmGateRecoveryNotificationTest.java`, `ResumeNotifyListenerTest.java`, `CancelledRunFinalizerIdentityTest.java`

**Interfaces:**
- Produces: 所有后台候选在首个业务写前判定；旧版已 claim work 本地有界丢弃，不写 complete/handoff/retry/release，不进入失败重排；全局 scan 协调锁保留。

- [ ] **Step 1:** 为 offer、claim、reconcile、startup expiry/terminal/cancel/resume、ConfirmGate direct dispatch、notify、finalizer 写零写入测试；明确已 claim 旧 work 无完成/失败/释放写，无 snapshot/非法member不清理。扩展 `ResumeServiceConversationVersionTest`：恢复发现旧版终态候选不得取得 emitter 补帧，不得 remove/defer/advance/ensure；CURRENT 保持恢复，INVALID/UNAVAILABLE/snapshot缺失均零写入。
- [ ] **Step 2:** 运行新增测试并确认失败。
- [ ] **Step 3:** 在候选和公开服务准入处接 Guard；`ResumeService.appendDiscovered` 在 snapshot/context 校验后、进入 recoveryRun 前逐候选判定；不得下沉到 purge 共享低层；普通 finalizer 拒绝，purge 直接 cancelConfirmed 保持允许。
- [ ] **Step 4:** 重跑新增及相关测试，保存日志。

### Task 5: 前端 versionStopped 与恢复顺序

**Files:**
- Modify: `frontend/src/types/api.ts`
- Modify: `frontend/src/api/ai.ts`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/locales/zh-CN.json`, `frontend/src/locales/en-US.json`
- Test: 新建 `frontend/tests/ai-conversation-version.spec.ts`
- Test: 相关 `session-purged-recovery.spec.ts`, `session-expiry-runtime-fix.spec.ts`, `ai-panel-session-expiry.spec.ts`, `ai-session-status-envelope.spec.ts`, `ai-store-recovery-fix.spec.ts`

**Interfaces:**
- Produces: 独立 versionStopped 与统一只读判断；在 loadHistory 或共用 store 恢复准入中执行 status-first，覆盖 enterIdentity 持久指针和非组件恢复；历史和手动新建保留，不自动重发。

- [ ] **Step 1:** 写失败测试：409版本码进入只读、其他409/503/网络错误不冒充；组件挂载、enterIdentity 持久指针及至少一条非组件 loadHistory 路径均先等待版本检查，版本停止时 history/context/runs-current/resume 均未发出；所有动作短路；直接409收敛；连续刷新/pageshow；手动新建新id且不重发。
- [ ] **Step 2:** 运行新测试确认失败。
- [ ] **Step 3:** 在 loadHistory 或所有恢复路径共用的单一 store 准入函数中实现 status-first，组件挂载/pageshow复用同一检查；实现集中只读状态、各写动作与迟到帧短路、独立文案；不改子表单组件内部实现。
- [ ] **Step 4:** 重跑新测试及相关前端回归，保存日志。

### Task 6: 测试用例文档与最终门禁

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Modify: `docs/delivery/development-standards-review.json`（提交门禁生成）
- Modify: `frontend/src/stores/ai.ts`（仅删除已无生产调用的 `checkSessionExpiryOnReconnect`）
- Modify: `frontend/tests/ai-form-unsubmitted-draft.spec.ts`, `frontend/tests/ai-r06-session-expiry-state.spec.ts`（既有重连场景改走新的共用准入路径，保留原覆盖强度）

- [ ] **Step 1:** 在统一 AI 对话用例文档登记 CURRENT、合法旧版、无版本、存储未知、后台零写入、purge、连续刷新、手动新建及滚动混跑不承诺边界。删除已确认无生产消费者的重连函数；既有 EXPIRED/PURGED 重连提示、去重及清空后再次提示测试改走 `admitSessionAccess`，不得删除场景或降低断言。
- [ ] **Step 2:** 汇总各批实际测试，不执行无差别全量；对失败逐项与 BASE 对照。
- [ ] **Step 3:** DeepSeek施工七域自检→独立DeepSeek审查→新K3.1 Pro终审。
- [ ] **Step 4:** 全过后由DeepSeek执行IDEA Reformat（optimizeImports=false）、生产编译、逐hunk standards、`check-d6-sync --standards`、完整pre-commit，中文提交并推送 `origin HEAD:main`；主仓ff-only对齐并清理worktree。
- [ ] **Step 5:** DeepSeek按批准范围做提交后回归，如实记录真实Redis/Cluster、多实例、真实模型/浏览器NOT_RUN边界。
