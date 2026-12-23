# 导入预检静默化与 AI 提交复核 Implementation Plan（K3 修订版）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox (`- [ ]`) syntax.
> 修订依据：`K31-PLAN-REVIEW.md` 7 项必须修正；本计划不改变用户规格：预检内部静默写暂存并消费，无独立 IMPORT 页面或作业；复核卡只有 `reviewerId` 单选必填、剔除自己、取消/提交、刷新恢复。
> 修订 3 补充：`JobService.createAndStartPrecheck`/`assertImportUploadReady` 删除 `Task=ACTIVE` 硬条件，复用“未 CANCELLED、没有成功 PUBLISH”终态判据并保留 IMPORT/`UPLOAD`/非空配置项/`launchFactsHash`/在途作业/复核锁校验；Batch C 驳回后新 PRECHECK 必须走 AI 宿主 `start_precheck` 真实链。

**Goal:** 手工向导不再出现独立 IMPORT 阶段，预检内部完成暂存写入与消费；AI 在预检通过后弹出单选复核人表单并支持刷新恢复；后端与手工向导在同一批落地，任何中间提交都不破坏自动导入主流程。

**Architecture:** `PrecheckStagingConsumer` 只提供无独立作业生命周期的“暂存消费阶段”；`PrecheckJobRunner` 独占本次 PRECHECK 的 `markRunning`、每配置 `job_item` 创建、取消判断、指纹写入、回滚收敛和唯一一次 `terminalWriter.complete`。仅当全部预检校验成功且未取消时调用消费阶段，消费与预检共用同一 job/item/progress；校验成功但尚未消费的配置保留 `job_item=RUNNING` 并记录 itemId，消费阶段更新同一 item 的消费进度，最后由 `PrecheckJobRunner` 统一完成 item；消费失败/取消统一收敛到 FAILED/CANCELLED，消费恰一次。删除完整 `ImportJobRunner.run(Job)`、`AsyncJobExecutor` 的 IMPORT 分支及所有 IMPORT 创建入口。复核/发布只绑定 PRECHECK 与输入/暂存快照。AI `start_review` 由宿主在首轮 `SpToolCallingManager` 接点或续跑 `ResumeService` 接点读取最新 PRECHECK 后决定挂 `generative_form(purpose=ASSIGN_REVIEWER)`；ASSIGN_REVIEWER 回灌由 `ConfirmGate` 专用宿主提交 hook 在设置 OK/结果帧/结算之前调用 `ReviewService.assignReviewer`，业务成功才结算。

**Tech Stack:** Java 21、Spring、Vue 3、TypeScript、Redis、Playwright、Maven、yarn。

**Spec:** 用户原话：暂存写入是预检后台任务的一部分、静默处理、不需要界面展示；检查配置页只保留配置项表格与预检按钮/必要状态；AI 提交复核卡只有 reviewerId 单选必填，剔除自己，取消/提交。

## K3 七项修正对照

| K3 修正 | 计划落点 |
|---|---|
| 1 不直接调用完整 `ImportJobRunner.run(Job)` | Task 1 的 `PrecheckStagingConsumer` 复用边界、PrecheckJobRunner 独占生命周期、删除第二执行链 |
| 2 后端与手工向导同批提交 | Batch A（Task 1+2 合并）单一 TDD/审查/提交，先完成前后端后再提交 |
| 3 同时删除两个 review 字段与发布门禁 | Task 1 的 `Task`、迁移、`types/task.ts`、ReviewService/JobService、驳回 `rejectedAt`、PRECHECK 绑定 |
| 4 IMPORT 拒绝完整入口 | Task 1 的 REST 409 + `JOB_TYPE_RETIRED`、JobService fail-closed、AsyncJobExecutor/JobProgressService 清理 |
| 5 手工向导删除范围与发布页 PRECHECK 暂存 | Batch A 中 ImportWizardView 全量清理、发布摘要/明细改用 `reviewPrecheckJobId`、`import-review-flow.spec.ts` |
| 6 AI 接入首轮/续跑宿主接点、ConfirmGate 提交与宿主来源 | Batch B 的 SpToolCallingManager 首轮接点、ResumeService 续跑接点、ConfirmGate 专用宿主提交 hook、ReviewAssignmentForm、purpose 闭集、guard 来源核验、前端各文件 |
| 7 测试矩阵与真实验收 | Task 4 的唯一 job_item/终态/失败取消/来源拒绝/恢复/真实日志健康与真实接口矩阵，Cluster 不外推 |

## Global Constraints

- 不新增第二套状态机、Redis key、业务表、通用表单或永久缓存。
- 预检静默消费只使用现有 PRECHECK `job/itemId/progress`，不得创建独立 IMPORT 作业；无 IMPORT 执行 runner、无第二执行链。
- 复核与发布只使用 PRECHECK 作业、`reviewPrecheckJobId`、任务输入/UPLOAD 指纹与暂存数量；不再读取或构造 IMPORT 快照。
- 分配复核不新增“任务必须 ACTIVE”硬条件：只要求任务类型 IMPORT、未 CANCELLED、没有成功 PUBLISH、未处于 PENDING_REVIEW/APPROVED 锁定，且最新 PRECHECK 成功、输入/UPLOAD 快照有效；PRECHECK 完成后 `Task=COMPLETED` 仍可分配，成功 PUBLISH 后才拒绝新分配，驳回后新 PRECHECK 轮次可再分配。
- PRECHECK 创建（`JobService.createAndStartPrecheck`/`assertImportUploadReady`）不新增“任务必须 ACTIVE”硬条件：复用与复核分配一致的“未 CANCELLED、没有成功 PUBLISH”终态判据，同时保留 IMPORT 类型、`currentStep=UPLOAD`、非空配置项、`launchFactsHash`（`verifyApprovedLaunchFacts`）、在途作业和复核锁（`assertReviewInputUnlocked`）校验；PRECHECK 成功后 `Task=COMPLETED` 可重跑、FAILED 后可重试、驳回后 `UPLOAD` 可创建新 PRECHECK；不得为宿主机重跑新增第二入口，`SpToolCallingManager` 的 `start_precheck` 叶继续调用现有 `createAndStartPrecheck`。
- 删除 `reviewImportJobId` 与 `rejectedImportJobId` 的实体列、JSON 字段、前端类型、迁移和全部读写；驳回轮次以 `rejectedAt` 为唯一时间边界。
- `POST /api/tasks/{taskId}/jobs` 对 `jobType=IMPORT` 固定返回 HTTP 409 + `code=JOB_TYPE_RETIRED`，且不创建 PENDING Job 行；`JobService.createAndStart(..., IMPORT)` 同步 fail-closed。
- AI 表单只有 `reviewerId`，`single_select`、`required=true`；候选人只由宿主 `ReviewService.listReviewers` + 当前 `RequestContextUtils` 身份生成并剔除自己，不信任模型/前端候选清单。
- `ASSIGN_REVIEWER` 仅允许宿主 `ReviewAssignmentForm` 构造；模型自发 GF、错误 run/task/身份/未 `hostIssued` 的卡一律拒绝；仅 `ConfirmGate` 专用宿主提交 hook 在 GF schema guard 通过后、写 `FRONTEND_RESULT/OK`、`tryApplyDecision`、结果帧和 `settleParkedToolCall` 之前调用 `ReviewService.assignReviewer`，业务成功才结算；取消不写任务；`ResumeService` 不再二次调用 `assignReviewer`。
- `SELECT_DEFINITIONS` 保持现有 `defCodes/multi_select/required=true` 与快照契约不变；`ASSIGN_REVIEWER` 的空 options 仅用于无候选展示，提交失败关闭。
- 不修改 `ObjectMapperCustomizers`/`AiJsonUtils`、既有导出/Excel/KB 流程；生产修改只用内置 Read+Edit/Write；禁止脚本/codemod、CU、新依赖、`--no-verify`、强推和其他分支。
- 每个交付批 TDD RED→GREEN，相关后端/前端测试与 compile/Checkstyle/PMD/build；独立 DeepSeek + 新 K3、IDEA Reformat、规范指纹、pre-commit、中文提交并推送 `main`、精确归档。
- AI 对话测试用例只维护 `docs/test-cases/ai-conversation-create-task.md`，旧测试文档不改。

## Review Focus

- 预检开始即删除旧暂存并写入新暂存数据，全部校验成功且未取消后消费同一 PRECHECK 暂存，不创建 IMPORT；同配置只有一个 job_item，消费恰一次，只有一个终态写入者。
- 预检失败/取消/消费失败/消费中取消均不进入复核；重复提交、旧轮次、复核锁定和自提名为复核人均正确拒绝。
- 复核通过/驳回/发布只绑定 PRECHECK，候选人无自选项、无候选、非法候选和跨身份输入均正确；REST IMPORT 拒绝不产生 Job 行。
- 手工向导无 import-import-panel、启动按钮、IMPORT 进度/暂存查询或自动启动逻辑，预检状态与表格不回退；发布页暂存摘要/明细改用绑定 PRECHECK jobId。
- AI 表单提交/取消/刷新/恢复只读态与 `ReviewService` 的 `reviewerName/currentStep/reviewStatus` 一致。

---

## Batch A（Task 1+2 合并）：预检静默消费、复核/发布收敛与手工向导移除 IMPORT

**重要提交边界：** Task 1 与 Task 2 必须作为同一施工批完成、同一审查、同一提交；不得在“后端已拒绝 IMPORT、前端仍自动创建 IMPORT”的中间提交上运行。Batch A 先完成后端和手工向导全部 RED/GREEN 后再提交一次。

### Files

Backend：
- Modify: `backend/src/main/java/com/example/configmgr/job/service/PrecheckJobRunner.java`
- Create: `backend/src/main/java/com/example/configmgr/job/service/PrecheckStagingConsumer.java`（从 `ImportJobRunner` 抽出的暂存消费阶段，只执行消费，不拥有作业生命周期）
- Delete: `backend/src/main/java/com/example/configmgr/job/service/ImportJobRunner.java`（删除完整 `run(Job)`、IMPORT 作业生命周期和第二终态所有者；私有消费逻辑迁移到 `PrecheckStagingConsumer`）
- Modify: `backend/src/main/java/com/example/configmgr/job/service/AsyncJobExecutor.java`
- Modify: `backend/src/main/java/com/example/configmgr/job/controller/JobController.java`
- Modify: `backend/src/main/java/com/example/configmgr/job/service/JobService.java`
- Modify: `backend/src/main/java/com/example/configmgr/common/ErrorCodes.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/ReviewService.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/entity/Task.java`
- Create: `backend/src/main/resources/db/migration/V12__drop_task_review_import_job_ids.sql`（同时 DROP `tasks.review_import_job_id` 与 `tasks.rejected_import_job_id`；不保留兼容读取/双写）
- Modify: 与上述生产改动直接相关的 `JobProgressService`/`JobTerminalWriter`/`ReviewController` 只在清理或接线需要时修改；不得保留 IMPORT 执行分支
- Test: `PrecheckJobRunnerTest`、将 `ImportJobRunnerTest` 重写为 `PrecheckStagingConsumerTest`（或删旧类并新增同名覆盖测试）、`JobControllerTest`、`ReviewServiceTest`、`ReviewControllerTest`、`JobServiceReviewGuardTest`、`TaskRepositoryReviewTest`、`ImportPrecheckTwoStageIntegrationTest`、`HtaxRealExcelExportTest`（回归 EXPORT 不受影响）、相关导入/预检集成测试

Frontend（手工向导，与 Backend 同批）：
- Modify: `frontend/src/views/ImportWizardView.vue`
- Modify: `frontend/src/types/task.ts`（删除 `rejectedImportJobId`、`reviewImportJobId`；保留 `reviewPrecheckJobId`、`rejectedAt`）
- Modify: `frontend/src/utils/card-content.ts`（清理 importJob/IMPORT 结果卡引用）
- Modify: `frontend/src/locales/zh-CN.json`、`frontend/src/locales/en-US.json`（仅清理失效 IMPORT 文案/状态键）
- Test: `frontend/tests/import-wizard.spec.ts`、`frontend/tests/import-review-flow.spec.ts`、`frontend/tests/import-check-status-fidelity.spec.ts`、`frontend/tests/import-precheck-binding-gate.spec.ts`、`frontend/tests/import-publish-confirm.spec.ts`、`frontend/tests/import-review-entry.spec.ts`

**Interfaces:**
- Consumes: 当前 PRECHECK 的 Excel、任务项、暂存表、`JobProgressService`、`JobTerminalWriter`、`ReviewService`、手工向导预检/复核状态、发布页暂存接口。
- Produces: 同一 PRECHECK 完成暂存写入与消费；复核/发布只使用 PRECHECK 绑定；手工向导无独立 IMPORT 流程；REST/Service 对 IMPORT 失败关闭且无 PENDING 行。

### Step 1: 写失败测试（先 RED）

- **PrecheckJobRunner / PrecheckStagingConsumer：**
  - `PrecheckJobRunnerTest`：同一 PRECHECK 每配置只创建一个 `job_item`（`progressService.startItem` 恰一次/配置，获得唯一 itemId）；校验成功的配置先保留 `job_item=RUNNING` 并记录 itemId，不提前完成 item；全部校验成功未取消后消费阶段才更新同一 item 的消费进度，最后由 `PrecheckJobRunner` 统一完成各 item；只有 `PrecheckJobRunner` 调用 `terminalWriter.complete` 一次；无 IMPORT 作业。
  - 进度时序断言：消费阶段的进度更新实际生效（`JobProgressService.isItemUpdated/isItemFinished` 等对 RUNNING item 返回成功、最终 item 进度与暂存读取结果一致），不是只断言 `startItem` 次数；每个 item 最终状态唯一，无开放 RUNNING 条目，也不得用父 PRECHECK COMPLETED 掩盖开放/失败 item。
  - 消费失败：消费抛出/返回失败时最终唯一终态为 FAILED，所有仍开放 item 统一收敛为 FAILED，触发既有回滚收敛，不进入复核（`ReviewService.assignReviewer` 拒绝）；消费中取消：最终唯一终态为 CANCELLED，不消费剩余配置、所有开放 item 收敛为 CANCELLED、不进入复核；预检校验失败/预检取消：不调用消费阶段，已校验成功但未消费的 RUNNING item 必须收敛为 FAILED/CANCELLED；部分配置成功校验后另一配置失败/取消同样覆盖。
  - 消费恰一次：重复触发/重复对账不产生第二批 job_item、不重复暂存读取、不产生第二 `complete`；消费失败/取消不写入正式表、不产生父 COMPLETED；断言改为暂存读取次数、任务项/进度结果及 PUBLISH 前正式表不变（不为通过断言新增提前发布行为）。
  - `ImportJobRunnerTest` 删除后不再有完整 IMPORT `run(Job)` 入口；`PrecheckStagingConsumer` 只依赖暂存/配置消费所需仓库与 itemId，不依赖 `ImportJobRunner`/`JobTerminalWriter`。
- **IMPORT 拒绝与清理：**
  - `JobControllerTest`：`POST /api/tasks/{id}/jobs` 的 `jobType=IMPORT` 返回 HTTP 409 + `code=JOB_TYPE_RETIRED`，响应对应业务错误，不创建 Job/PENDING 行、不创建 job_item、不触发异步执行；`PRECHECK`（宿主入口）、`EXPORT`、`PUBLISH`（复核通过路径）正常路径保持。
  - `JobServiceReviewGuardTest`/`JobServiceTest`：`JobService.createAndStart(taskId, IMPORT)` 直接抛 `ConflictException(JOB_TYPE_RETIRED)`，不写 Job/PENDING、不加 runner/取消注册；原期待 IMPORT 返回 `REVIEW_LOCKED` 等用例按新契约重写；`AsyncJobExecutor` 无 `importJobRunner`/`IMPORT` case。
  - **PRECHECK 创建终态与重跑（`JobServiceReviewGuardTest` 与/或 `ImportPrecheckTwoStageIntegrationTest`）：** `JobService.createAndStartPrecheck`/`assertImportUploadReady` 删除 `Task=ACTIVE` 硬条件，复用“未 CANCELLED、没有成功 PUBLISH”终态判据；保留 IMPORT 类型、`UPLOAD` 步、非空配置项、`launchFactsHash`/`PRECHECK_STALE` 校验、同任务同类型在途作业校验和复核锁校验，不为 AI 宿主新增第二入口。
  - PRECHECK 重跑正例：PRECHECK 成功使 `Task=COMPLETED` 后（回到 `UPLOAD`、输入有效）可再次创建 PRECHECK；PRECHECK `FAILED` 后可重试；驳回后任务处于 `UPLOAD` 可创建新 PRECHECK，随后新 PRECHECK 成功并可分配复核。
  - PRECHECK 重跑拒绝且无 PENDING 行：`CANCELLED`、已有成功 `PUBLISH`、复核锁定、输入/UPLOAD/`launchFactsHash` 快照漂移均拒绝；拒绝在作业落库前发生，不创建 PENDING Job 行。
- **复核、驳回、发布与迁移：**
  - `ReviewServiceTest`：分配复核只要求任务类型 IMPORT、未 CANCELLED、无成功 PUBLISH、未处于 PENDING_REVIEW/APPROVED 锁定，最新 PRECHECK=COMPLETED、errorCount=0、未取消且输入/UPLOAD 快照有效；不得要求 Task=ACTIVE（`TaskService.applyJobOutcome` 在 PRECHECK COMPLETED 后会把 Task 写为 COMPLETED，仍必须可分配）；成功 PUBLISH 后拒绝新分配；`rejectedAt` 之后的 PRECHECK 才可作为新轮次，旧 PRECHECK/空 PRECHECK 拒绝；明确断言 PRECHECK 成功后 Task=COMPLETED 可分配、成功 PUBLISH 后拒绝、驳回后新 PRECHECK 轮次可再次分配；绑定 `reviewPrecheckJobId` 后 PRECHECK 漂移/任务项或 UPLOAD 指纹变化拒绝 approve/publish；发布前门禁只读绑定 PRECHECK、任务项、UPLOAD 指纹和暂存数量，不再读取 `reviewImportJobId`/`rejectedImportJobId`。
  - `TaskRepositoryReviewTest`/迁移测试：实体、JSON、前端类型、仓库/服务、测试夹具中无 `reviewImportJobId`/`rejectedImportJobId`；迁移 V12 同时删除两列，`rejectedAt`/`reviewPrecheckJobId` 保留。
  - `ImportPrecheckTwoStageIntegrationTest` 等集成测试改为一个 PRECHECK 完成校验+消费、无 IMPORT 行、复核/驳回/发布全链。
- **手工向导：**
  - `import-wizard.spec.ts`：无 `import-import-panel`、启动 IMPORT 按钮、IMPORT 进度/结果/暂存表、`startImport/canStartImport/importJob/importIssues/maybeAutoStartImport` watcher；PRECHECK 成功直接打开复核弹窗；PRECHECK 失败/取消/绑定漂移/刷新不误开；检查配置页仅配置表格、预检按钮与必要状态。
  - `import-review-flow.spec.ts`：驳回后新 PRECHECK 轮次、复核通过、发布、发布页暂存摘要/明细使用当前绑定 `reviewPrecheckJobId` 调 `/diff` 与 `/diff/rows`，刷新恢复；全程无 IMPORT 作业/区块。
  - 现有 `import-check-status-fidelity.spec.ts`、`import-precheck-binding-gate.spec.ts`、`import-publish-confirm.spec.ts`、`import-review-entry.spec.ts` 同步断言新契约。

### Step 2: 运行测试确认 RED

Run（backend）：
`cd backend && mvn -o -s maven-settings.xml -Dtest=PrecheckJobRunnerTest,PrecheckStagingConsumerTest,JobControllerTest,ReviewServiceTest,ReviewControllerTest,JobServiceReviewGuardTest,TaskRepositoryReviewTest,ImportPrecheckTwoStageIntegrationTest test`

Run（frontend）：
`cd frontend && yarn test tests/import-wizard.spec.ts tests/import-review-flow.spec.ts tests/import-check-status-fidelity.spec.ts tests/import-precheck-binding-gate.spec.ts tests/import-publish-confirm.spec.ts tests/import-review-entry.spec.ts`

### Step 3: 实现预检消费阶段、IMPORT fail-closed、复核/发布收敛与手工向导

1. **预检生命周期与消费阶段：**
   - `PrecheckJobRunner.run(Job)` 是唯一生命周期拥有者：`registerRollbackConvergence(job)`、`progressService.markRunning`、每配置 `progressService.startItem`（复用结果中的 itemId，不重复建 item）、校验成功的配置保持 `job_item=RUNNING` 并记录 itemId、校验结束时不得提前 `isItemFinished(..., "COMPLETED")`、取消检查、指纹摘要写入、`referenceIndexService` 清理、唯一一次 `terminalWriter.complete(job, status, ...)`。
   - `PrecheckStagingConsumer.consume(Job job, List<PrecheckItemRef> items, ...)` 只执行暂存消费：使用 PrecheckJobRunner 已创建/校验的 itemId 和进度状态（item 此时仍为 RUNNING），消费阶段只通过既有进度服务更新同一 item 的消费进度和暂存读取结果，不调用 `markRunning`、`startItem`、`registerRollbackConvergence`、`terminalWriter.complete`，不注册第二终态回调；不创建第二 item，不设置父终态；返回成功/失败/已取消结果由 PrecheckJobRunner 统一映射。
   - PrecheckJobRunner 在 `totalErrors == 0 && !state.cancelled` 且唯一终态写入前调用消费阶段恰一次；消费异常/失败将本次结果置 FAILED，保留消费进度并把所有仍开放 item 收敛为 FAILED、执行既有回滚收敛；消费期间发现取消置 CANCELLED，把所有开放 item 收敛为 CANCELLED，不写 COMPLETED；预检校验失败/取消时任何已校验成功但尚未消费的 RUNNING item 也统一收敛为 FAILED/CANCELLED，不得留 RUNNING；任何失败/取消均不进入复核。删除 `ImportJobRunner.java` 的完整 `run(Job)` 及生命周期代码。
2. **IMPORT 全入口拒绝与第二执行链清理：**
   - `ErrorCodes` 增加 `JOB_TYPE_RETIRED = "JOB_TYPE_RETIRED"`（对外稳定码）。
   - `JobController.createJob` 在读取/创建任何作业前对 `Job.JobType.IMPORT` 抛出 `ConflictException(ErrorCodes.JOB_TYPE_RETIRED, ...)`，HTTP 409，无 Job/PENDING 行；`JobService.createAndStart`/`createAndStartLocked` 对 IMPORT 同步 fail-closed（即使绕过 REST 也不创建）。
   - 删除 `AsyncJobExecutor` 的 `ImportJobRunner` 字段与 `case IMPORT`；清理 `JobService` 中 `assertReviewAllowed`、`precheckConflict`、`importFingerprintConflict` 等已无生产消费者的 IMPORT 分支（保留 PUBLISH 必要门禁）；全仓搜索 `JobType.IMPORT`，删除生产创建/查询/调度引用并同步测试夹具；不得只拒绝 REST 而保留服务入口。
   - 验证 `PRECHECK`、`EXPORT`、`PUBLISH`（经 `ReviewService.approve` 创建）路径不回退。
   - `JobService.createAndStartPrecheck`/`assertImportUploadReady` 删除 `Task=ACTIVE` 硬条件，复用与复核分配一致的“任务未 CANCELLED、没有成功 PUBLISH”终态判据；保留 IMPORT 类型、`UPLOAD` 步、非空配置项、`verifyApprovedLaunchFacts` 的 `launchFactsHash`/`PRECHECK_STALE` 校验、`createAndStartLocked` 的在途作业校验和 `assertReviewAllowed`/`assertReviewInputUnlocked` 复核锁校验；拒绝路径在作业落库前返回、不产生 PENDING 行。`SpToolCallingManager` 的宿主 `start_precheck` 叶继续调用现有 `createAndStartPrecheck`，不新增第二入口。
3. **复核/发布快照收敛与两列删除：**
   - `Task.java` 删除 `rejectedImportJobId`、`reviewImportJobId` 字段、列映射和 `@JsonProperty`；新增 V12 迁移同时 `DROP COLUMN` 两列；`frontend/src/types/task.ts` 删除两字段；全局搜索清除两字段所有读写/夹具/文案。
   - `ReviewService.assignReviewer` 只校验任务类型 IMPORT、未 CANCELLED、没有成功 PUBLISH、未处于 PENDING_REVIEW/APPROVED 锁定，最新 PRECHECK（同任务、COMPLETED、`errorCount == 0`、未取消、未过期/未锁定、输入/UPLOAD 指纹有效）；不得新增“任务 ACTIVE”硬条件，不为本需求改写全局任务状态机（PRECHECK 完成后 Task=COMPLETED 仍可分配）；`rejectedAt != null` 时要求最新 PRECHECK 的创建/完成时间严格晚于 `rejectedAt`（统一一个新鲜轮次判据，不复用旧 IMPORT 顺序）；分配只写 `reviewPrecheckJobId`。
   - `ReviewService.reject` 只写 `rejectedAt`/`rejectReason`/复核状态；`approve` 只复核绑定的最新 PRECHECK、任务项、UPLOAD 指纹和暂存数量，不再读取/构造 IMPORT 快照；`JobService` 发布门禁只绑定最新 PRECHECK 与输入/暂存，不查 `reviewImportJobId`/最新 IMPORT；沿用稳定错误码语义（不新造兼容状态）。
   - 重复分配/重复 approve/旧轮次/复核锁定/输入漂移/发布漂移均失败关闭并更新测试。
4. **手工向导删除与发布页暂存：**
   - `ImportWizardView.vue` 删除 `import-import-panel`、`startImport`、`canStartImport`、`importJob`、`importIssues`、`maybeAutoStartImport`、IMPORT busy/owner/kind、IMPORT 结果状态、自动导入去重状态及相关 issue/request watcher；保留配置表格、预检按钮/状态、PRECHECK/PUBLISH watcher。
   - 复核就绪只由当前轮 PRECHECK 成功、绑定新鲜与 `rejectedAt` 判据组成；PRECHECK 成功后直接打开原复核弹窗；失败/取消/绑定漂移/刷新不误开。
   - 发布页暂存摘要与明细改为当前绑定的 `reviewPrecheckJobId` 调用 `/diff` 与 `/diff/rows`（`JobController` 已按该 job 的 taskId 查询），刷新后仍可读取；移除独立 IMPORT 结果展示；清理 `card-content.ts`/locales 中失效引用。
   - `import-review-flow.spec.ts` 纳入 RED/GREEN，覆盖驳回重跑、复核通过、发布、发布页暂存摘要/明细和全程无 IMPORT。

### Step 4: 运行测试确认 GREEN 与构建

Run（backend）：
`cd backend && mvn -o -s maven-settings.xml -Dtest=PrecheckJobRunnerTest,PrecheckStagingConsumerTest,JobControllerTest,ReviewServiceTest,ReviewControllerTest,JobServiceReviewGuardTest,TaskRepositoryReviewTest,ImportPrecheckTwoStageIntegrationTest,HtaxRealExcelExportTest test && mvn -o -s maven-settings.xml -DskipTests compile checkstyle:check pmd:check`

Run（frontend）：
`cd frontend && yarn test tests/import-wizard.spec.ts tests/import-review-flow.spec.ts tests/import-check-status-fidelity.spec.ts tests/import-precheck-binding-gate.spec.ts tests/import-publish-confirm.spec.ts tests/import-review-entry.spec.ts && yarn build`

### Step 5: Batch A 单一审查、提交与归档

七域自检 → 独立 DeepSeek → 新 K3 → IDEA Reformat（纳管生产 Java）/规范指纹/pre-commit → 中文提交 `预检静默消费与手工向导收敛` → 推送 `main` → 精确归档运行本批后端/前端测试与静态检查。Batch A 提交前必须确认没有“前端仍创建 IMPORT 而后端已拒绝”的中间状态。

---

## Batch B（Task 3 独立批）：AI 提交复核单选表单、宿主接入与刷新恢复

### Files

Backend：
- Create: `backend/src/main/java/com/example/configmgr/ai/form/ReviewAssignmentForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/FormPurposes.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormRules.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/HostForm.java`（仅在共享挂起/回灌 hook 必须抽取时；不改变其他表单行为）
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`（首轮/新 chat 的已结算 `start_review` 批间交棒点接入同一宿主挂起逻辑）
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`（续跑接点只挂起/恢复，不再二次调用 `assignReviewer`）
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`（ASSIGN_REVIEWER 专用宿主提交 hook，在 OK/结果帧/结算前执行 `ReviewService.assignReviewer`）
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/ReviewService.java`（仅新增/复用 `listReviewers`/`assignReviewer` 幂等与冲突口径；不改变 Batch A 的 PRECHECK 快照语义）
- Test: 新增/修改 `ReviewAssignmentFormTest`、`SpToolCallingManagerReviewAssignmentTest`、`ResumeServiceReviewAssignmentTest`、`ConfirmGateReviewAssignmentTest`、`GenerativeFormPurposeRulesTest`、`GenerativeFormGuardImportTest`、`GenerativeFormContractTest`、`ReviewServiceTest`、`AiToolsToolSchemaTest`、`AiToolsInvocationTest`、`ResumeHandoffIdentityTest`、`ResumeContextCompactionTest`、相关生成式表单/控制器测试

Frontend：
- Modify: `frontend/src/types/form-schema.ts`
- Modify: `frontend/src/components/AiPanel/FormRenderer.vue`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/types/ai.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`（仅 GF 结果/只读恢复投影需要处）
- Modify: `frontend/src/locales/zh-CN.json`、`frontend/src/locales/en-US.json`
- Test: 新增 `frontend/tests/assign-reviewer-form.spec.ts`；修改 `frontend/tests/form-renderer-definition-selection.spec.ts`、`frontend/tests/form-renderer-readonly-selection.spec.ts`、`frontend/tests/form-lifecycle-refresh.spec.ts`、`frontend/tests/ai-form-unsubmitted-draft.spec.ts`、`frontend/tests/aie2e-refresh-forms.spec.ts`、`frontend/tests/gf-form-queue.spec.ts` 及受影响的 AI 面板/恢复 spec

**Interfaces:**
- Consumes: Batch A 的 PRECHECK 成功/绑定/`rejectedAt` 状态、当前 run/task、`ReviewService.listReviewers` 与当前 `RequestContextUtils` 身份。
- Produces: 结构化 `start_review` 在首轮 `SpToolCallingManager` 接点或续跑 `ResumeService` 接点由宿主读取最新 PRECHECK 后挂 `purpose=ASSIGN_REVIEWER`（同一 `ReviewAssignmentForm` 校验与确定性 toolCallId 去重）；GF 只有 `reviewerId` 单选必填；ASSIGN_REVIEWER 回灌由 `ConfirmGate` 专用宿主提交 hook 在 OK/结果帧/结算前调用 `ReviewService.assignReviewer`，成功才结算，`ResumeService` 不二次分配；取消/重复/恢复/业务拒绝口径明确；刷新按 pending/submittedValues 只读恢复。

### Step 1: 写失败测试（先 RED）

- **后端 AI/Resume/ConfirmGate 测试：**
  - `ReviewAssignmentFormTest`：只构造 `purpose=ASSIGN_REVIEWER`、唯一 `reviewerId/single_select/required=true`；候选人来自 `ReviewService.listReviewers()` 并剔除当前 `RequestContextUtils` 用户；不信任模型/前端候选；空候选仍可展示但无合法提交；`start_review` 只有在当前任务最新 PRECHECK 同任务、COMPLETED、零错误、未取消、未过期、未处于复核锁定且输入快照仍有效时才挂 GF；未通过/失败/取消/过期不挂；已有有效复核绑定/重复挂起按幂等口径。
  - `SpToolCallingManagerReviewAssignmentTest`：预检完成后新 `/chat` 首轮模型调用 `start_review`，在已结算工具结果后的批间交棒点走与续跑相同的 `ReviewAssignmentForm` 校验并弹复核 GF；PRECHECK 未通过/失败/取消/漂移/过期时不挂卡；首轮与续跑使用同一确定性宿主 toolCallId 去重，不重复弹卡。
  - `ResumeServiceReviewAssignmentTest`：宿主导入预检后续跑中已结算 `start_review` 到批间交棒点后重新读取最新 PRECHECK 再挂 GF（无新增轮询/调度器）；失败/取消/漂移/过期不挂；`ResumeService` 只负责挂起/恢复，不再调用 `ReviewService.assignReviewer`；重复恢复不重复弹卡、不重复写任务；崩溃恢复后 pending/submitted 状态一致。
  - `ConfirmGateReviewAssignmentTest`：对 `hostIssued+purpose=ASSIGN_REVIEWER` 的回灌，在现有 GF schema guard 通过后、设置 `FRONTEND_RESULT/OK`、`tryApplyDecision`、结果帧和 `settleParkedToolCall` 之前调用 `ReviewService.assignReviewer(taskId, reviewerId)`；业务拒绝（自提名、过期、非法候选、已锁定、PRECHECK 漂移、跨身份）保持 pending 未消费、不写 OK pending、不发成功结果帧、无 `tool_call_end`，返回真实安全错误且不写任务；业务成功才写 OK 并唯一结算一次；取消路径不调用该 hook；SELECT_DEFINITIONS 和其他 GF 的既有结算顺序不变；同任务/提交人/reviewerId/绑定 PRECHECK 且快照未漂移的重复调用幂等返回既有成功且不重复写，不同提交人/复核人/轮次或后续状态一律冲突。
  - `GenerativeFormPurposeRulesTest` / `GenerativeFormGuardImportTest` / `GenerativeFormContractTest`：`SELECT_DEFINITIONS` 原 `defCodes/multi_select/required=true` 与快照契约保持；模型自发 `generative_form(purpose=ASSIGN_REVIEWER)` 拒绝；仅宿主 `ReviewAssignmentForm` 可构造 ASSIGN_REVIEWER；回灌核验 `hostIssued`、run、toolCallId、purpose、当前任务，任一不匹配/伪造/跨 run/跨任务/跨身份拒绝；ASSIGN_REVIEWER 单字段单值、无额外字段、无 `definitionDisplaySnapshot`；空 options 仅宿主显示允许、提交失败关闭。
- **前端测试：**
  - `assign-reviewer-form.spec.ts`：`purpose=ASSIGN_REVIEWER` 单字段 `single_select` 必填渲染；候选无当前用户；单选值提交；空候选显示无可用复核人提示并禁用提交，取消仍可用；pending 刷新恢复表单；已提交/历史只读恢复 `submittedValues/reviewerName/currentStep/reviewStatus` 一致；过期/取消/业务拒绝不复活可提交卡；`SELECT_DEFINITIONS` 回归不变。
  - `form-renderer-definition-selection.spec.ts`、`form-renderer-readonly-selection.spec.ts`、`form-lifecycle-refresh.spec.ts`、`ai-form-unsubmitted-draft.spec.ts`、`aie2e-refresh-forms.spec.ts`、`gf-form-queue.spec.ts` 增加/保留用途分流、只读恢复、队列恢复和错误结果展示断言。

### Step 2: 运行测试确认 RED

Run（backend）：
`cd backend && mvn -o -s maven-settings.xml -Dtest=ReviewAssignmentFormTest,SpToolCallingManagerReviewAssignmentTest,ResumeServiceReviewAssignmentTest,ConfirmGateReviewAssignmentTest,GenerativeFormPurposeRulesTest,GenerativeFormGuardImportTest,GenerativeFormContractTest,ReviewServiceTest,AiToolsToolSchemaTest,AiToolsInvocationTest,ResumeHandoffIdentityTest,ResumeContextCompactionTest test`

Run（frontend）：
`cd frontend && yarn test tests/assign-reviewer-form.spec.ts tests/form-renderer-definition-selection.spec.ts tests/form-renderer-readonly-selection.spec.ts tests/form-lifecycle-refresh.spec.ts tests/ai-form-unsubmitted-draft.spec.ts tests/aie2e-refresh-forms.spec.ts tests/gf-form-queue.spec.ts`

### Step 3: 实现宿主接入、表单闭集与恢复

1. **start_review 宿主接点（首轮 + 续跑）：**
   - `SpToolCallingManager` 首轮/新 `/chat` 接点：已结算结构化 `start_review` 到达首轮工具结果后的批间交棒点时，复用与 `ResumeService` 完全相同的 `ReviewAssignmentForm` 校验/候选人/最新 PRECHECK/任务/身份判据与确定性宿主 toolCallId 去重，满足才挂起 `generative_form(purpose=ASSIGN_REVIEWER)`；失败/未通过/取消/漂移/过期不挂卡；不新增轮询/调度器/第二状态机。
   - `ResumeService.parkResumeIfDue` 续跑接点：保留 `parkReviewAssignmentForm`，在续跑/恢复到达批间交棒后重新读取当前任务最新 PRECHECK，使用同一 `ReviewAssignmentForm` 校验与同一确定性 toolCallId 去重；与首轮入口不得重复弹卡；不满足直接交回模型正常路径。`ResumeService` 不再调用 `ReviewService.assignReviewer`，只负责 `start_review` 挂起与恢复。
2. **ConfirmGate 专用宿主提交 hook：**
   - `ConfirmGate.submitAcceptedFrontendResult` 对 `hostIssued + purpose=ASSIGN_REVIEWER` 的回灌，在现有 GF schema guard 通过后、设置 `FRONTEND_RESULT/OK`、`tryApplyDecision`、结果帧和 `settleParkedToolCall` 之前，调用专用宿主提交 hook 执行 `ReviewService.assignReviewer(taskId, reviewerId)`。
   - 业务拒绝（自提名、过期、非法候选、已锁定、PRECHECK 漂移、跨身份）保持原 pending 未消费并返回真实安全错误，不写 OK pending、不发成功结果帧、无 `tool_call_end`；业务成功才写 OK 和结算；取消路径不得调用 hook；`SELECT_DEFINITIONS` 与其他 GF 既有结算顺序不变。
   - 提交 hook 以当前任务/提交人/复核人/绑定 PRECHECK/快照为输入；成功结果唯一，重复提交/恢复走下述幂等口径，`ResumeService` 不二次写。
3. **候选人、闭集、来源与分配幂等：**
   - `ReviewAssignmentForm` 只通过 `ReviewService.listReviewers()` 生成候选并剔除当前 `RequestContextUtils` 用户；不读取模型/前端传入候选；空候选仍构造单字段 schema（options 空）并带无候选状态，提交时服务端失败关闭。
   - `GenerativeFormRules` 按 purpose 分支：`SELECT_DEFINITIONS` 保持原 `defCodes/multi_select/required=true`、options/defaultValue/展示快照；`ASSIGN_REVIEWER` 恰好一个 `reviewerId`、`single_select`、`required=true`、单字符串值、禁止额外字段与 `definitionDisplaySnapshot`；只有宿主 schema 允许空 options；提交值必须命中候选、非当前用户、任务/PRECHECK 仍有效。
   - `GenerativeFormGuard` 继续只允许模型自发 GF 的 `SELECT_DEFINITIONS`；`ASSIGN_REVIEWER` 只能由宿主 `ReviewAssignmentForm` 构造，并在 guard 与回灌两处核验 `hostIssued`、run、toolCallId、purpose、当前任务；模型/前端伪造、跨 run、跨任务、跨身份、错误 toolCallId 一律拒绝。
   - `ReviewService.assignReviewer` 在任务行锁内重新校验候选人、自提名、任务状态/复核锁定、最新 PRECHECK 与输入/UPLOAD 指纹、`rejectedAt` 轮次；成功写 reviewerId/reviewerName/currentStep/reviewStatus；仅当同任务、同当前提交人、同 reviewerId、同绑定 PRECHECK 且快照未漂移时，重复调用幂等返回既有成功且不重复写；不同提交人、不同复核人、不同轮次或后续状态一律冲突。`ReviewService.listReviewers` 保持唯一候选人事实源。
   - `AiTools`/`AiToolNames` 增加结构化 `start_review` 工具与名称，无候选人参数、不创建业务数据；仅结构化工具调用和当前业务状态触发，不按自然语言/文案路由。保持 `SELECT_DEFINITIONS` schema 与既有工具协议不变。
3. **前端 GF 渲染、提交、只读恢复与 i18n：**
   - `types/form-schema.ts` 支持 `ASSIGN_REVIEWER` 与 `single_select`（仅该 purpose），校验单字段 `reviewerId/required=true`、选项 `{value,label}` 或空数组仅展示、禁止快照/额外字段；`SELECT_DEFINITIONS` parser 保持原契约。
   - `FormRenderer.vue` 支持 `single_select` 单值控件；空候选显示无可选复核人提示并禁用提交，取消按钮可用；提交前校验必填与选项成员；不显示/提交 `definitionDisplaySnapshot`；结果为空/业务失败时展示稳定拒绝信息不伪装成功。
   - `stores/ai.ts` 与 `types/ai.ts`/`AiPanel.vue` 处理 GF pending、提交中、submittedValues、history 只读恢复：刷新后按真实 pending/submitted 结果恢复 reviewerId/reviewerName/currentStep/reviewStatus；过期/取消/拒绝不复活；不改变 SELECT_DEFINITIONS/其他表单恢复。
   - `zh-CN.json`/`en-US.json` 增加复核卡标题、字段、无候选提示、取消/提交与错误文案；复用既有 i18n 插值，不硬编码页面逻辑。

### Step 4: 运行测试确认 GREEN 与构建

Run（backend）：
`cd backend && mvn -o -s maven-settings.xml -Dtest=ReviewAssignmentFormTest,SpToolCallingManagerReviewAssignmentTest,ResumeServiceReviewAssignmentTest,ConfirmGateReviewAssignmentTest,GenerativeFormPurposeRulesTest,GenerativeFormGuardImportTest,GenerativeFormContractTest,ReviewServiceTest,AiToolsToolSchemaTest,AiToolsInvocationTest,ResumeHandoffIdentityTest,ResumeContextCompactionTest test && mvn -o -s maven-settings.xml -DskipTests compile checkstyle:check pmd:check`

Run（frontend）：
`cd frontend && yarn test tests/assign-reviewer-form.spec.ts tests/form-renderer-definition-selection.spec.ts tests/form-renderer-readonly-selection.spec.ts tests/form-lifecycle-refresh.spec.ts tests/ai-form-unsubmitted-draft.spec.ts tests/aie2e-refresh-forms.spec.ts tests/gf-form-queue.spec.ts && yarn build`

### Step 5: 审查提交

七域自检 → 独立 DeepSeek → 新 K3 → IDEA Reformat（纳管生产 Java）/规范指纹/pre-commit → 中文提交 `增加AI提交复核单选表单与恢复` → 推送 `main` → 精确归档运行本批后端/前端测试、静态检查与 build。

---

## Batch C（Task 4）：联合真实验收、测试用例与证据

### Files

- Modify: `docs/test-cases/ai-conversation-create-task.md`（只在固定维护文件新增/更新 AI 对话复核卡与预检验收用例）
- Create: 仓外验收报告与启动/运行/接口日志

### Step 1: 更新测试用例与验收矩阵

`docs/test-cases/ai-conversation-create-task.md` 增加：预检开始写暂存且静默消费、无独立 IMPORT 页面/作业、复核人单选/剔除自己/无候选、取消/提交/刷新恢复、驳回新轮次、复核通过/发布只绑定 PRECHECK、Task=COMPLETED 后仍可分配、PRECHECK 成功使 Task=COMPLETED 后可重跑/FAILED 后可重试、驳回后 `UPLOAD` 可创建新 PRECHECK、首轮与续跑 `start_review` 都能弹卡、业务拒绝无 OK/无 `tool_call_end`、AI 模型自发 purpose 被拒等用例。其中驳回后新 PRECHECK 必须经 AI 宿主 `start_precheck` 真实链创建，不得只以手工 REST 重跑替代。不得只凭页面无 IMPORT 区块推断后端静默消费成功。

### Step 2: 后端与前端联合验收

- 按 `docs/delivery/local-real-model.md` 固定方式启动：历史 htax 数据库、后端 8081、前端 5202、Redis 6379、AI provider `ENV` 模式（禁止从数据库读取 provider 密钥配置）；不得读取或打印 `model.env`。
- 检查后端/前端启动日志、运行日志、健康检查、AI 健康、Redis 可用和代理状态；逐条分析错误/告警/异常堆栈，不以端口存活替代日志验收。
- 真实模型与真实浏览器链路证据至少包括：
  - 预检开始后暂存行已写入；同一 PRECHECK 的进度/`job_item` 完成消费且每配置仅一个 item；校验成功但未消费的 item 保持 RUNNING、消费更新真实生效、最终 item 状态唯一且无开放 RUNNING；失败/取消/部分成功收敛正确；作业列表无 IMPORT 作业；任务项、复核绑定、驳回 `rejectedAt` 与新轮次、发布结果正确。
  - 复核分配：PRECHECK COMPLETED 后即使 Task=COMPLETED 仍可分配；成功 PUBLISH 后拒绝新分配；驳回后新 PRECHECK 轮次可再分配。
  - PRECHECK 重跑与终态：PRECHECK 成功使 Task=COMPLETED 后回到 `UPLOAD` 可再次创建 PRECHECK；PRECHECK FAILED 后可重试；驳回后 `UPLOAD` 可创建新 PRECHECK；`CANCELLED`、成功 PUBLISH、复核锁定及输入/UPLOAD/`launchFactsHash` 快照漂移均拒绝且不产生 PENDING 行。
  - 驳回后新 PRECHECK 的 AI 宿主链：必须通过 AI 宿主 `start_precheck` 真实链（准备卡批准到宿主 `createAndStartPrecheck` 与作业/预检执行）创建成功并随后分配复核，不得只以手工 REST 重跑结果替代；验收报告记录真实 AI 宿主执行与作业证据。
  - AI 入口：新 `/chat` 首轮 `start_review` 与宿主导入续跑 `start_review` 都能在预检有效时弹复核卡，失败/取消/漂移/过期均不弹且不重复弹卡；业务分配拒绝时 pending 未消费、无 OK 帧、无 `tool_call_end`，成功才结算；`ResumeService` 不再二次分配。
  - GF run/pending/submittedValues 状态及 TTL 在提交、取消和刷新后一致；无候选禁用提交且有提示；取消不写任务；业务拒绝不伪装 OK；重复 POST/恢复不重复写入。
  - 浏览器分别验收取消、提交、刷新恢复、无候选禁用、驳回后新轮次、复核通过和发布；手工检查页无独立 IMPORT 区块且发布页暂存摘要/明细读取绑定 PRECHECK。
- 在验收报告逐项记录实际结果与 `NOT_RUN`；单实例结果不得外推 Redis Cluster/多实例；Cluster/多实例按既有受控验证环境另行验证并记录实例、键/TTL、滚动期间状态。

### Step 3: 全链路审查与精确归档

Batch B/C 全 diff 逐文件逐 hunk 七域审查（独立 DeepSeek → 新 K3）→ IDEA Reformat/规范指纹/pre-commit → 中文提交 `导入预检静默化与AI复核验收`（仅文档/证据变更时按规则处理；生产变更已归入 Batch A/B）→ 推送 `main` → 精确归档运行相关测试与构建；交付完整 NOT_RUN 与真实证据边界。

---

## 变更文件/测试清单边界

- Batch A 生产/迁移/镜像文件：`PrecheckJobRunner`、`PrecheckStagingConsumer`、删除 `ImportJobRunner`、`AsyncJobExecutor`、`JobController`、`JobService`、`ErrorCodes`、`ReviewService`、`Task`、`V12__drop_task_review_import_job_ids.sql`、`ImportWizardView`、`types/task.ts`、`card-content.ts`、两语言 locales；测试按各 Task 的 Files/Step 列出范围执行，不保留 IMPORT 运行/旧审核字段兼容测试。
- Batch B 生产文件：`ReviewAssignmentForm`、`FormPurposes`、`GenerativeFormRules`、`GenerativeFormGuard`、`HostForm`（仅必要 hook）、`SpToolCallingManager`（首轮 start_review 接点）、`ResumeService`（续跑接点与挂起/恢复，不再二次 assign）、`ConfirmGate`（ASSIGN_REVIEWER 专用宿主提交 hook）、`AiTools`、`AiToolNames`、`ReviewService`（复核提交接线/幂等）、`types/form-schema.ts`、`FormRenderer.vue`、`stores/ai.ts`、`types/ai.ts`、`AiPanel.vue`（仅必要只读投影）、两语言 locales；测试按 Batch B Files/Step 执行。
- 不得夹带 object mapper、导出/Excel/KB、其他页面、无关向导或 Task 2 之外新状态机；所有文件改动须有对应 RED/GREEN 测试与规范记录。

## NOT_RUN（计划本身）

- 本文件为计划修订，未运行任何测试、构建、服务、真实模型、浏览器、Redis/Cluster 或多实例验证；所有测试/真实验收结论均为计划步骤与预期，不代表已通过。
- 真实模型、8081/5202/6379/ENV provider 验收按 `docs/delivery/local-real-model.md` 后续执行并记录。
