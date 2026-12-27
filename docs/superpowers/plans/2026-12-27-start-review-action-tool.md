# `start_review` 实际提交复核动作工具 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 `start_review` 改为 `reviewerId` 参数收集、用户确认和真实审核人分配完成后才成功的动作工具，并同步删除旧纯意图链及更新全部 AI 对话验收。

**Architecture:** 复用现有 `DANGER → KIND_CONFIRM → ToolPreflightService → ConfirmGate → claim/execute` 链，在 `AiTools.startReview` 中调用 `ReviewService.assignReviewer`。前端以专用 `start_review` 确认卡收集参数并展示权威结果；旧独立 `generative_form(ASSIGN_REVIEWER)` 和预检 fallback 整域删除。

**Tech Stack:** Java 21、Spring AI、Spring Boot、Redis/RunStore、Vue 3、TypeScript、Pinia、Vitest、JUnit/Mockito、真实 DeepSeek 与 Playwright。

**Spec:** `docs/superpowers/specs/2026-12-27-start-review-action-tool-design.md`

## Global Constraints

- 只保留新动作链，不保留旧无参工具、独立 `host-review-assign-form-*`、`ASSIGN_REVIEWER` purpose 或兼容分支。
- `reviewerId` 是唯一模型业务入参；任务号只取权威上下文。缺省不预选、合法显式值预填，两种路径均须用户明确提交。
- 未提交、拒绝、取消、停止、预检失效和挂起失败均不得产生成功结果或任务分配。
- 不新增依赖、不扩展通用 `generative_form` purpose、不改变提交后的现行受控续跑规格。
- 每项生产修改先取得旧生产代码上的预期 RED，再做最小 GREEN；非测试代码须实际编译，前端须 typecheck/lint/build。
- 施工 BASE 为当前 A1/A2 与 B1/B2/B3 合入后的最新 `main`；独立 worktree，禁止混合两批未提交 diff。
- B1 前置依赖会提供 `backend/src/main/java/com/example/configmgr/ai/form/HostFormParkFailedException.java`（继承 `IllegalStateException`，构造器 `(String runId, Long taskId, String form, String message)` 及带 `Throwable cause` 的同形重载）以及 `ResumeService` 内 `private ResumeResult parkFailedResume(ResumeState state, HostFormParkFailedException failure)` 和 `resumeStatusWriteRefused`。这些是合入 BASE 的前置文件/签名，不是本计划假设当前 HEAD 已存在，也不在本计划重复创建；若 BASE 未包含它们则停止施工。
- 施工顺序：实现者自检 → 独立 DeepSeek → 新 K3.1 Pro 短实例终审 → DeepSeek 提交推送 main → 范围回归。
- 全量历史与新增真实模型对话用例及真实浏览器验收完成后才进入最终审查；真实模型耗时不得明显劣化，沿用既有基线，本方案不新增数值门槛。多实例/Cluster/滚动不可执行项逐项 `NOT_RUN`，不得纳入“全部通过”。

## Review Focus

- 缺省 `reviewerId`：卡片出现但用户未提交时，任务和工具均不得成功，由 Task 1/3/4 的零分配断言覆盖。
- 卡片打开后输入或 PRECHECK 漂移：提交必须拒绝且不分配，由 Task 1 的批准时重算测试覆盖。
- DB 已分配但 Redis/终帧失败：重试必须幂等返回既有分配，由 Task 2 的恢复测试覆盖。
- 提交与停止/取消竞态：唯一胜者且不得出现矛盾成功，由 Task 1/3/4 的时序测试覆盖。
- 刷新、旧 run 和跨任务/身份：不得重新调用模型或重复分配，由 Task 2/3/4 的恢复测试覆盖。

---

### Task 1: 新动作工具、预检与确认执行

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/ConfirmRequest.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/web/ReviewSubmission.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/ReviewService.java`
- Test: `backend/src/test/java/com/example/configmgr/task/service/ReviewServiceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsToolSchemaTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsInvocationTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolDefinitionConvergenceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/ToolPreflightServiceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/ConfirmGateReviewAssignmentTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerReviewAssignmentTest.java`

**Interfaces:**
- Produces: `String startReview(String reviewerId, ToolContext toolContext)`，`@ToolRisk(DANGER)`、`@ToolCategory(W)`、`@ToolScope("task:IMPORT")`。
- Produces: `ReviewService.inspectAssignment(Long taskId, Long reviewerId)` 只读返回 `READY/IDEMPOTENT` 及权威 task/precheck；业务冲突使用既有异常，复用完整幂等判据。
- Produces: `preflight.target.review={taskId,precheckJobId,reviewerId,options:[{value,label}]}`；`options` 来自服务端候选，`reviewerId` 可空。
- Consumes: `/api/ai/confirm` 批准时 `reviewSubmission={reviewerId:string}`；确认后 pending arguments 与批准时 preflight 同步刷新，taskId 不进入该载荷。
- Produces: 成功结果 JSON 含 `taskId/reviewerId/reviewerName/reviewStatus/currentStep/reviewPrecheckJobId`，只来自真实 `ReviewService` 返回。

- [ ] **Step 1: 写工具契约与零分配 RED**

将 schema 测试改为仅允许可选字符串 `reviewerId`、DANGER/W，拒绝额外业务参数。新增“缺参挂起时不调用 assignReviewer、任务不变、工具非 OK”和“用户批准后才执行并返回权威任务字段”测试。无效候选、自提名、旧 PRECHECK、任务锁定、取消和快照漂移分别断言零分配。为首次 READY、既有 IDEMPOTENT、不同 reviewer/提交人冲突分别写 ReviewService 只读查询测试。

- [ ] **Step 2: 运行后端定向测试验证 RED**

Run: `mvn -o -B -s maven-settings.xml test -Dtest='AiToolsToolSchemaTest,AiToolsInvocationTest,ToolDefinitionConvergenceTest,ReviewServiceTest,ToolPreflightServiceTest,ConfirmGateReviewAssignmentTest,SpToolCallingManagerReviewAssignmentTest' -DfailIfNoTests=false`（工作目录 `backend`）。
Expected: 旧无参 READ 工具和固定文本导致预期失败，不得只是夹具编译错误。

- [ ] **Step 3: 实现新工具、只读状态查询与预检分派**

`startReview` 从 `ToolContext` 读取当前 taskId，调用 `reviewService.assignReviewer(taskId, Long.valueOf(reviewerId))` 并返回权威结果；在 AiTools 注入 ReviewService，测试夹具同步调整，缺失任务/身份 fail-closed。`ReviewService.inspectAssignment` 对首次可分配返回 READY，对同提交人+同 reviewer+同绑定 PRECHECK+当前轮次+快照未漂移返回 IDEMPOTENT；其他锁定/冲突继续抛真实异常。
`ToolPreflightService.isSupported` 与 `inspectSpecial` 均增加 START_REVIEW 专用分派，不得加入作业型 `ConfirmTool`。`inspectStartReview` 同时接受 READY/IDEMPOTENT，在 `target.review` 生成 taskId、precheckJobId、reviewerId 和 options；reportHash 材料覆盖这些值及全部影响分配的检查结论，`alreadyAssigned` 展示标志不参与哈希。基础设施工异常不得伪装为 NOT_DUE。

- [ ] **Step 4: 贯通 reviewSubmission 并写回执行参数**

新增 `ReviewSubmission(reviewerId)` 白名单 DTO，贯通 `ConfirmRequest`、`AiController`、`ConfirmGate`；前端只发送同名载荷。`ConfirmGate` 在 `applyPendingDecision` 前校验额外字段、空值、类型、候选、自提名、任务/身份/轮次，写回 pending arguments 并重跑/写回 preflight；失败保持 PENDING 未消费。`AiController` 错误映射保留 REVIEWER_INVALID、REVIEWER_SELF_NOT_ALLOWED、REVIEW_STATE_INVALID、REVIEW_IMPORT_STALE 与基础设施未知分类，不得统一改写为 PRECHECK_STALE。`SpToolCallingManager` 沿用既有批准等待、reportHash 复核、claim 和执行台账，READY 与 IDEMPOTENT 均能到达真实分配/幂等返回，不在 `executeClaimedTool` 增加第二套业务链。

- [ ] **Step 5: 验证 GREEN 与编译**

重跑 Step 2；再运行 `mvn -o -B -s maven-settings.xml -DskipTests compile`。Expected: 新契约及正常/异常路径通过，编译 BUILD SUCCESS；基线既有失败单独记录，不得冒称全绿。

### Task 2: 删除旧独立复核表与恢复旧链

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ReviewAssignmentForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/FormPurposes.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormRules.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/ReviewAssignmentFormTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormPurposeRulesTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormGuardImportTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormContractTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/HostFormParkAllTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerImportPrecheckTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/ResumeServiceReviewAssignmentTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/TerminalFrameRecoveryTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/ReasoningMemoryConvergenceTest.java`
- Test: `backend/src/test/java/org/springframework/ai/openai/ReasoningReplayRequestTest.java`

**Interfaces:**
- Consumes: Task 1 的 KIND_CONFIRM pending、确认参数和权威工具结果。
- Produces: 首轮/续跑只恢复 `start_review` 自身 pending；不再有第二个宿主 generative_form 工具对或 `host-review-assign-form-*` 前缀。

- [ ] **Step 1: 写旧链删除与恢复 RED**

新增测试：缺参的 start_review 在首轮和续跑中只恢复同一 CONFIRM 卡；不生成 `host-review-assign-form-*`、不进入 precheck fallback、不产生双 assistant 工具对。挂起保存失败保持 SUSPENDED，重复 resume 为 `503 STATE_UNKNOWN/resumed=false`。DB 已成功而 Redis/终帧失败后的重试复用 ReviewService 幂等，不重复分配。HostFormParkAllTest、SpToolCallingManagerImportPrecheckTest、GenerativeFormContractTest、ReasoningMemoryConvergenceTest 等旧引用同步改为新契约。

- [ ] **Step 2: 运行恢复与表单测试验证 RED**

Run: `mvn -o -B -s maven-settings.xml test -Dtest='ReviewAssignmentFormTest,GenerativeFormPurposeRulesTest,GenerativeFormGuardImportTest,GenerativeFormContractTest,HostFormParkAllTest,SpToolCallingManagerImportPrecheckTest,ResumeServiceReviewAssignmentTest,TerminalFrameRecoveryTest,ReasoningMemoryConvergenceTest,ReasoningReplayRequestTest' -DfailIfNoTests=false`。
Expected: 旧独立宿主表和双工具对仍存在而失败。

- [ ] **Step 3: 实现新链 PARK_FAILED 并整域删除旧实现**

在 `SpToolCallingManager.persistSuspendedBatch` 的 START_REVIEW 失败边界复用 `HostFormParkFailedException`：pending 收敛 `BLOCKED/FAILED/HOST_FORM_PARK_FAILED`、`executed=false`，首轮无成功结果、第二卡、precheck fallback 或模型交棒。`ResumeService` 在重建/驱动前识别该持久失败并复用 `parkFailedResume`，返回 `503 STATE_UNKNOWN/resumed=false`，不得再次开放失败卡。
随后删除首轮/续跑的 `parkReviewAssignmentFormIfDue`、成功 start_review 驱动的 precheck fallback、`applyHostReviewAssignment` 和独立宿主绑定校验。移除 `ASSIGN_REVIEWER` purpose、schema/result 分支及 `host-review-assign-form-*` 生成/恢复引用；保留 `SELECT_DEFINITIONS`。`ReviewAssignmentForm` 仅保留新 preflight 使用的候选与权威结果纯函数，不再保留 park、独立 pending、宿主绑定或旧成功判据。

- [ ] **Step 4: 更新记忆、Transcript 与恢复投影**

按新 start_review 工具对记录参数和权威结果；不再合成宿主空 assistant 或独立复核表单条目。删除 `ResilientChatService` 的 `host-review-assign-form-` 前缀和旧 `reviewFactLine` 分支，新原生工具对只投影真实 `taskId/reviewerId/reviewerName/reviewStatus/currentStep/reviewPrecheckJobId`，不得从本地草稿伪造业务事实。手工向导的 `ReviewController`/`ReviewService` 入口保持不变。

- [ ] **Step 5: 验证 GREEN 与编译**

重跑 Step 2 和 Task 1 定向命令，再执行后端 compile。Expected: 无旧引用、正常创建/导出/预检路径不受影响，新增恢复测试通过。

### Task 3: 前端参数卡、提交与权威结果

**Files:**
- Create: `frontend/src/components/AiPanel/StartReviewCard.vue`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/components/AiPanel/FormRenderer.vue`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/utils/parts.ts`
- Modify: `frontend/src/utils/tool-summaries.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Modify: `frontend/src/types/ai.ts`
- Modify: `frontend/src/types/sse.ts`
- Modify: `frontend/src/types/form-schema.ts`
- Test: `frontend/tests/start-review-card.spec.ts`
- Test: `frontend/tests/assign-reviewer-form.spec.ts`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts`
- Test: `frontend/tests/import-review-sync.spec.ts`
- Test: `frontend/tests/pending-card-recovery-fix.spec.ts`

**Interfaces:**
- Consumes: `part.name==='start_review'`、`part.kind2==='CONFIRM'`、`part.preflight.target.review` 和 Task 1 权威结果 JSON。
- Produces: `confirm(toolCallId, approved=true, {reviewerId})`，store 映射为 POST `reviewSubmission={reviewerId}`；成功后复用 `import.syncReview({taskId,toolCallId})` 一次。

- [ ] **Step 1: 写前端 RED**

覆盖缺省不预选、显式合法值预填、空候选禁提交可取消、候选闭集、提交前不分配、提交 reviewSubmission 与 pending arguments 一致、成功后才同步向导一次、重复/409 不覆盖先到值、取消/停止不分配、刷新恢复不重复 start_review。展示测试改为 start_review 自身专用卡，不再断言全状态隐藏或独立 ASSIGN_REVIEWER；类型测试覆盖 reviewSubmission 与 target.review/options 的实时和 history 投影。

- [ ] **Step 2: 运行前端定向测试验证 RED**

Run: `npx vitest run tests/start-review-card.spec.ts tests/assign-reviewer-form.spec.ts tests/ai-panel-parts-render.spec.ts tests/import-review-sync.spec.ts tests/pending-card-recovery-fix.spec.ts`（工作目录 `frontend`）。
Expected: 旧独立 generative_form 提交和隐藏规则导致预期失败。

- [ ] **Step 3: 实现专用确认卡**

StartReviewCard 复用现有审核人单选视觉与 i18n，只读 `preflight.target.review`，未选择禁止提交；提交调用既有 CONFIRM `decide/confirm` 链，不调用 `submitGenerativeForm`。AiPanel 对 start_review 渲染该卡及权威结果，其他 CONFIRM 与 SELECT_DEFINITIONS 不变。

- [ ] **Step 4: 收口 store、类型、恢复与旧 purpose**

`types/ai.ts` 增加 `reviewSubmission` 白名单请求类型，`types/sse.ts` 增加 `target.review/options` 的权威 preflight 类型；store 仅对 start_review 将 `{reviewerId}` 映射为 `reviewSubmission`，防重和 409 沿用现有 guard。权威 submittedValues 只来自工具结果。成功/幂等受理后调用 `import.syncReview` 一次，失败/取消/停止不得触发。删除 FormRenderer、`types/form-schema.ts`、parts 和记忆恢复中的 ASSIGN_REVIEWER purpose 与消费分支，保留 SELECT_DEFINITIONS，不保留旧 purpose 文案。

- [ ] **Step 5: 验证 GREEN 与静态门禁**

重跑 Step 2，并运行相关 AiPanel/导航/停止回归、`yarn typecheck`、`yarn lint`、`yarn build`。Expected: 新卡与恢复通过，静态门禁退出 0；BASE 既有失败逐项对照记录。

### Task 4: 用例文档、真实验收与交付

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Modify: `docs/research/调研-提交复核与工具审批交互-2026-12-27.md`
- Modify: `docs/research/提交复核交互方案与业界依据-2026-12-27.md`
- Modify: `docs/superpowers/specs/2026-12-25-start-review-card-fallback-design.md`（仅标记被新设计取代并链接）
- Modify: `docs/superpowers/plans/2026-12-25-start-review-card-fallback.md`（仅标记历史计划，不再作为施工依据）

- [ ] **Step 1: 同步全部复核用例**

按 `review-action-test-inventory.md` 的 §10/§11/§20/§22/§23/§24/§29/§31/§33 清单逐项修订。每条明确输入、工具参数、卡片状态、提交前零分配、真实 DB 结果、成功时机、续跑和证据；旧真实 PASS 标为历史，不能作为新链证据。研究文档统一为动作工具方案，业界资料不得再用于支持纯意图保留。

- [ ] **Step 2: 运行全部相关自动化回归**

执行 Task 1–3 的定向命令与必要相邻回归，后端 compile、前端 typecheck/lint/build。Expected: 本批新增/修改测试通过；既有失败用 BASE 同命令证据逐项分类。

- [ ] **Step 3: 执行真实模型与浏览器验收**

按 `docs/delivery/local-real-model.md` 固定 htax DB、8081/5202、ENV/deepseek-flash。执行历史已有与新增全部真实模型对话用例，至少覆盖：缺省 reviewerId、显式合法/非法 reviewerId、空候选、有效/失效预检、提交前零分配、真实分配后成功、navigate_to→start_review、重复提交、取消/拒绝/停止、参数卡刷新恢复、提交后刷新、跨任务/身份、续跑与 Transcript。保存页面、SSE、pending、任务、作业、history 和日志证据。

- [ ] **Step 4: 多实例与故障边界**

分别验证真实 Redis 双实例并发提交、DB 成功 Redis 失败、跨实例 resume/cancel、Cluster 同槽和受控滚动。环境不可承载逐项 `NOT_RUN`，不得以单实例或 mock 冒充通过。验收结束停止本任务启动的服务并确认 8081/5202 释放。

- [ ] **Step 5: 独立审查、提交与回归**

实现者完成七域自检和功能逻辑变化清单；独立 DeepSeek 审查实际 diff/原始证据，随后新 K3.1 Pro 短实例终审。通过后由 DeepSeek 执行 IDEA Reformat（后端）、逐 hunk standards 记录、`check-d6-sync --standards`、pre-commit、中文提交和 main 推送；主仓 ff-only 对齐并清理 worktree，再做批准范围回归。
