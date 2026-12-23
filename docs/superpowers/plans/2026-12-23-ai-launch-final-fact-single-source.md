# AI 启动最终事实单源 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 EXPORT/IMPORT 启动后的模型、SSE、恢复、历史、页面与复制都读取同一份最终事实，AI 只输出一段总结。

**Architecture:** 在执行或超时精确对账时一次构造 `HostLaunchFinalFact`，附加到 fresh pending 并随执行台账原子保存。冻结输入同时保存 `conditionsDropped`，正常与超时都能还原四态摘要。各出口只读 DTO；现有 `ResumeService.driveResumed` 不变，AI 根据 DTO 做一次总结，前端仅在该工具段后没有 AI 正文时以 `finalFact.message` 兜底一次。

**Tech Stack:** Java 21、Spring AI 1.1.7、Redis/Redis Cluster、Vue 3、TypeScript、Playwright。

**Spec:** `<logic-items>/DESIGN-V7.md`；设计独立审查：`<logic-items>/K31-DESIGN-V7-REVIEW.md`。

## Global Constraints

- 仅实施 DESIGN-V7 方案 2；用户已明确“开工”，不得改成宿主直接终答或新增第二套状态机。
- 不修改历史 assistant tool_call arguments，不新增 Redis key、永久缓存、帧类型或依赖。
- `finalFact` 只保存在 `PendingToolCall.preflight.finalFact` 与现有 ledger 记录；`resultText == finalFact.message`，OK 缺 DTO、DTO 畸形或文本不一致在所有出口统一转 UNKNOWN。
- 只允许正常 `executeHostStartExport/executeHostStartPrecheck` 返回与 `reconcileTimeoutExactJob` 精确对账时构造 DTO；其他失败、取消或未知路径不得伪造成功事实。
- 现有冻结记录同时保存 `conditionsDropped` 并提供严格读取；缺失、类型错误或无法读取时超时转 UNKNOWN，不得从摘要文本反推。
- `PendingToolCall.jobStatus` 是唯一作业状态存储；启动工具只投影 `target.status`，`check_job_status` 仍投影 `target.jobStatus`，删除 `start_precheck` 固定合成 PENDING 的旧投影。
- IMPORT 对外 DTO 递归禁止 storageKey、digest/sha256、`@Version`/version、reportHash/launchFactsHash/preparationHash；`serverFiles` 仅含 `defCode/fileName/fileType`。
- 保留现有 provider 准入、runtime、取消、压缩、empty-reply、DONE、usage、attempts、Transcript 与 memory convergence。
- 生产修改只用内置 Read+Edit；禁止脚本/codemod、CU、新依赖、--no-verify、强推和其他分支。
- 每批须真实 RED→GREEN、相关测试与编译；提交前执行 IDEA Reformat、逐 hunk 审查、规范指纹和 pre-commit。
- 真实验证固定历史 htax 数据库、后端 8081、前端 5202、Redis 6379、`deepseek-flash/keyRef=ENV`；不得读取或打印 `model.env`。Cluster/多实例使用既有受控验证环境，不以单实例结果外推。
- 真实作业只在批准的专用测试任务上执行；不得批准无关真实导入/导出/发布作业。
- AI 对话测试用例只维护 `docs/test-cases/ai-conversation-create-task.md`，旧测试文档不改。
- 后端 Maven 命令均在 `backend/` 执行，前端 yarn 命令均在 `frontend/` 执行。
- 每批固定交付顺序：子 agent 施工及七域自检 → 独立 DeepSeek → 新短上下文 K3.1 Pro → DeepSeek 逐 hunk/IDEA Reformat/append-only 规范记录与指纹 → `node scripts/ci/check-d6-sync.mjs --standards` 和 pre-commit → 中文提交并推送 `main` → 精确归档运行该批相关测试。

## Review Focus

- 初始条件从 `create_task` 到最终筛选卡的保留：0021→0031、8848→有效值、`defCodes=[]`，不得丢失或重复写入。
- 冻结 conditions 的空 Map、显式空、全空白、部分非法、全非法、未知字段和畸形输入：拒绝与 dropped 语义不得混淆，正常与超时四态摘要必须逐字一致。
- 公共条件完全相同归并一次；不同值、部分缺失在确认与启动均失败关闭；专属始终带 defCode。
- 正常与超时作业的 PENDING/RUNNING/COMPLETED/FAILED/CANCELLED/UNKNOWN，以及回滚后的幻影 jobId，均不得伪造成 OK/PENDING。
- 工具段前后 AI 文本、空白 delta 与 history 合并：显示和复制均只能有一份最终总结，工具前文本不得丢失。
- IMPORT EXCEL/ZIP 的提交快照、刷新、文件 size 和敏感字段白名单：恢复不能丢提交值，也不能泄漏内部存储或版本字段。
- pending+ledger 跨实例原子写、replay、受控滚动替换与迟到写回：不得出现半状态、终态复活或永久孤儿。

---

### Task 1: 冻结条件、dropped 持久化与共享归一化

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/gate/FrozenExportConditionReader.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/gate/LaunchNormalization.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/gate/LaunchResult.java`
- Modify: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterConditionValidator.java`
- Modify: `backend/src/main/java/com/example/configmgr/export/filter/ExportLaunchService.java`
- Modify: `backend/src/main/java/com/example/configmgr/export/filter/ExportJobInputStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/job/controller/JobController.java`
- Test: 新建 `FrozenExportConditionReaderTest`、`ExportJobInputStoreTest`、`RunContextRefresherTest`；修改 `ToolPreflightServiceAppliedSummaryTest`、`ExportLaunchServiceTest`、`ExportStartFormTest`、`JobControllerTest`、`HtaxRealExcelExportTest`、`SpToolCallingManagerHostStartCallbackTest`、`ToolResourceLockGateTest`

**Interfaces:**
- Consumes: 当前 confirmed/frozen `ExportJobInput`、任务条目、创建阶段 `EXTRA_CREATE_TASK_CONDITIONS`。
- Produces: `LaunchNormalization(List<ExportJobInput.Item> items, boolean conditionsDropped)`、`LaunchResult(Job job, ExportJobInput frozenInput, boolean conditionsDropped)`、严格 fields reader 与含 dropped 的冻结记录；供 Task 2 正常和超时工厂使用。

- [ ] **Step 1: 写失败测试**
  覆盖空 Map/显式空/全空白、部分非法、全非法、未知字段/额外键/非数组/非法 operator/value/重复 defCode、公共完全相同归并、不同值与部分缺失失败关闭、IN 同集合不同顺序；D3 的 0021→0031、8848→有效值、defCodes=[] 和显式空 draft 优先；冻结 dropped 四态严格读写及缺失/类型错误失败；LaunchResult 的所有既有消费者与 REST 返回。

- [ ] **Step 2: 运行测试确认 RED**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=FrozenExportConditionReaderTest,ExportJobInputStoreTest,ToolPreflightServiceAppliedSummaryTest,ExportLaunchServiceTest,ExportStartFormTest,RunContextRefresherTest,JobControllerTest,HtaxRealExcelExportTest,SpToolCallingManagerHostStartCallbackTest,ToolResourceLockGateTest test`
  Expected: 新增严格 reader、dropped 持久化、D3 保留、公共归并与 LaunchResult 消费断言失败；既有正确断言不削弱。

- [ ] **Step 3: 实现共享读取、冻结记录与归一化**
  `FrozenExportConditionReader` 只接受 `{fields:[...]}`，元素只允许 `fieldCode/operator/value`；空 Map 合法，畸形转 UNKNOWN。`ExportLaunchService.validate` 与确认预检共用 `LaunchNormalization`，返回 frozenInput/dropped；`ExportJobInputStore` 在现有记录中严格读写 dropped，不新增 Redis key。`JobController` 改用 `LaunchResult.job()`，同步全部既有 mock/夹具。D3 仅在成功消费创建条件并写 draft 后清 extra，defCodes=[] 且不 clear 时不写空 draft。

- [ ] **Step 4: 运行测试确认 GREEN 与编译**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=FrozenExportConditionReaderTest,ExportJobInputStoreTest,ToolPreflightServiceAppliedSummaryTest,ExportLaunchServiceTest,ExportStartFormTest,RunContextRefresherTest,JobControllerTest,HtaxRealExcelExportTest,SpToolCallingManagerHostStartCallbackTest,ToolResourceLockGateTest test && mvn -o -s maven-settings.xml -DskipTests compile checkstyle:check pmd:check`
  Expected: 全部 PASS、BUILD SUCCESS、Checkstyle 0、PMD 通过。

- [ ] **Step 5: 审查、提交、推送与精确归档**
  生成 diff/stat 和功能逻辑变化清单，按 Global Constraints 的固定顺序完成七域自检、独立 DeepSeek、新 K3、IDEA Reformat/规范指纹/pre-commit、中文提交 `统一启动条件冻结与公共条件归一`、推送 main 和精确归档运行本 Task 测试。

### Task 2: 最终事实 DTO、状态、原子持久化与全部 replay 投影

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/gate/HostLaunchFinalFact.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/gate/HostLaunchFinalFactFactory.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PendingToolCall.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolUnknownReconciler.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/history/TranscriptEntries.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/ToolResultEnvelope.java`
- Test: 新建 `HostLaunchFinalFactFactoryTest`；修改 `SpToolCallingManagerLaunchFactsTest`、`SpToolCallingManagerHostStartCallbackTest`、`ResumeEnvelopeShapeTest`、`TranscriptEntriesTest`、`RunStoreTerminalGuardTest`、`RunStoreJobFactTest`、`TerminalToolPairingTest`、`ToolUnknownReconcilerTest`、`InMemoryRunStoreContractTest`、`ToolResultEnvelopeTest`、`CheckJobStatusStructuredStatusTest` 及 `InMemoryRunStore` 测试替身

**Interfaces:**
- Consumes: Task 1 的 `LaunchResult`、`LaunchNormalization`、严格 fields 与含 dropped 的冻结记录。
- Produces: `HostLaunchFinalFact(Map<String,Object> target, String message)` 存于 `PendingToolCall.preflight.finalFact` 与现有 ledger；供 Task 3 的提示与 Task 4 的显示/复制共同读取。

- [ ] **Step 1: 写失败测试**
  覆盖 EXPORT 最终 config/conditions、IMPORT mode/defCodes/files/serverFiles/configSummary、EXCEL 权威 size、ZIP size 可省略、递归敏感字段为零；五种状态、jobId、resultText 一致性、DTO 畸形转 UNKNOWN、幻影 jobId 清除、fresh pending 原子合并、ledger 往返、UNKNOWN 采用、终态配对与 replay 不丢 DTO；正常与超时四态摘要逐字一致。

- [ ] **Step 2: 运行测试确认 RED**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=HostLaunchFinalFactFactoryTest,SpToolCallingManagerLaunchFactsTest,SpToolCallingManagerHostStartCallbackTest,ResumeEnvelopeShapeTest,TranscriptEntriesTest,RunStoreTerminalGuardTest,RunStoreJobFactTest,TerminalToolPairingTest,ToolUnknownReconcilerTest,InMemoryRunStoreContractTest,ToolResultEnvelopeTest,CheckJobStatusStructuredStatusTest test`
  Expected: DTO、状态、原子保存和全部 replay 投影断言失败。

- [ ] **Step 3: 实现 DTO、工厂与只读出口**
  仅正常返回和超时精确对账调用 factory。正常路径使用 LaunchResult.dropped，超时从同一冻结记录取 dropped 并对 items 做共享一致性校验。fresh pending 保留批准 preflight 并只附加 finalFact；`isExecutionCompletedWithLedger` 原子写 pending+ledger。`modelData`、SSE、resume envelope、Transcript/history/replay、ToolUnknownReconciler 和终态工具配对只读 DTO，不再查 Job 或另算摘要。FAILED/CANCELLED 不构造成功 DTO，畸形/不匹配统一转 UNKNOWN；启动状态只读 `PendingToolCall.jobStatus`。

- [ ] **Step 4: 运行测试确认 GREEN 与编译**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=HostLaunchFinalFactFactoryTest,SpToolCallingManagerLaunchFactsTest,SpToolCallingManagerHostStartCallbackTest,ResumeEnvelopeShapeTest,TranscriptEntriesTest,RunStoreTerminalGuardTest,RunStoreJobFactTest,TerminalToolPairingTest,ToolUnknownReconcilerTest,InMemoryRunStoreContractTest,ToolResultEnvelopeTest,CheckJobStatusStructuredStatusTest test && mvn -o -s maven-settings.xml -DskipTests compile checkstyle:check pmd:check`
  Expected: 全部 PASS、编译与静态检查通过。

- [ ] **Step 5: 审查、提交、推送与精确归档**
  按固定顺序完成独立 DeepSeek + 新 K3、IDEA Reformat/规范指纹/pre-commit、中文提交 `统一启动最终事实与持久化投影`、推送 main 和精确归档运行本 Task 测试。

### Task 3: AI 单次总结提示规则

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PromptRulePacks.java`
- Test: `PromptRulePacksTest`、`SystemPromptNewTaskCreationTest`、`PromptOnlyAlignmentContractTest`、`ResumeProviderGoneTerminalTest`、`ResumeHandoffIdentityTest`、`EmptyReplyTerminalTest`

**Interfaces:**
- Consumes: Task 2 的 `finalFact` 与现有 `driveResumed` 工具结果。
- Produces: 模型只依据 finalFact 输出一段简洁总结；不改工具 schema 或续跑接口。

- [ ] **Step 1: 写失败测试**
  断言 finalFact 覆盖初始 defCodes/conditions/conditionSummary、选择卡/筛选卡覆盖初值、只总结 jobId/status/配置/条件/文件、不得补回未采用值或自动查询下载；现有 provider/empty-reply/DONE 行为不变。

- [ ] **Step 2: 运行测试确认 RED**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=PromptRulePacksTest,SystemPromptNewTaskCreationTest,PromptOnlyAlignmentContractTest,ResumeProviderGoneTerminalTest,ResumeHandoffIdentityTest,EmptyReplyTerminalTest test`
  Expected: 新 finalFact 优先规则断言失败。

- [ ] **Step 3: 实现最小提示修改**
  仅修改系统提示与共享规则包，不新增宿主终答、provider 旁路、特殊 usage/turn_end/attempts 或第二次总结。

- [ ] **Step 4: 运行测试确认 GREEN**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=PromptRulePacksTest,SystemPromptNewTaskCreationTest,PromptOnlyAlignmentContractTest,ResumeProviderGoneTerminalTest,ResumeHandoffIdentityTest,EmptyReplyTerminalTest test && mvn -o -s maven-settings.xml -DskipTests compile checkstyle:check pmd:check`
  Expected: 全部 PASS、编译与静态检查通过。

- [ ] **Step 5: 审查、提交、推送与精确归档**
  按固定顺序完成独立 DeepSeek + 新 K3、IDEA Reformat/规范指纹/pre-commit、中文提交 `约束AI按最终事实单次总结`、推送 main 和精确归档运行本 Task 测试。

### Task 4: 前端提交恢复、总结去重与复制

**Files:**
- Modify: `frontend/src/types/sse.ts`
- Modify: `frontend/src/utils/blocks.ts`
- Modify: `frontend/src/utils/parts.ts`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/components/export/ExportFilterLaunchDialog.vue`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/components/AiPanel/ImportPrepareCard.vue`
- Test: `frontend/tests/export-filter-launch-dialog.spec.ts`、`frontend/tests/export-filter-ai-panel.spec.ts`、`frontend/tests/import-prepare-card.spec.ts`、`frontend/tests/ai-panel-readonly-values.spec.ts`、`frontend/tests/ai-panel-parts-render.spec.ts`、`frontend/tests/gate-matrix.spec.ts`、`frontend/tests/ai-replay-snapshot-tool-gate.spec.ts`、`frontend/tests/a10-copy-closure.spec.ts`、`frontend/tests/ai-copy-evidence-boundary.spec.ts`

**Interfaces:**
- Consumes: Task 2 的 `finalFact.message`、现有 preflight submission、submittedValues 与段序。
- Produces: `importPreflightSubmission`、`followingAiSummaryText(message, toolCallId)` 及统一显示/复制选择规则；不改变标准 EXPORT 筛选卡或 IMPORT submission schema。

- [ ] **Step 1: 写失败测试**
  覆盖提交三态、runs/current/history 快照、完整 preflight 合法/非法 submission、Summary 无 submission、工具前有文/后空、后非空、前后均空、空白 delta、流式切换、history 同 run 合并、复制保留工具前文本、非 OK 不兜底、文件名含 Error:/.java 不进入内部诊断；两个启动工具 history 补 outcome，一个非启动工具不补 outcome 的边界。

- [ ] **Step 2: 运行相关前端测试确认 RED**
  Run: `cd frontend && yarn test tests/export-filter-launch-dialog.spec.ts tests/export-filter-ai-panel.spec.ts tests/import-prepare-card.spec.ts tests/ai-panel-readonly-values.spec.ts tests/ai-panel-parts-render.spec.ts tests/gate-matrix.spec.ts tests/ai-replay-snapshot-tool-gate.spec.ts tests/a10-copy-closure.spec.ts tests/ai-copy-evidence-boundary.spec.ts`
  Expected: 新增段级总结、submission 恢复、窄量 outcome 与复制断言失败。

- [ ] **Step 3: 实现三态恢复与唯一段级判据**
  `isReadOnlyCard` 窄分支保持“提交中”组件；confirm POST 前只写 gateSubmissions；receipt/runs/current/history 恢复有效快照。按 toolCallId 定位当前启动工具段，仅检查后续 TextPart：后续非空隐藏 finalFact.message，后续空白仅兜底一次；复制同判据且不丢工具前文本。`buildHistoryMessages` 仅对 start_export/start_precheck 补回 `state.outcome`，不扩成通用历史 outcome 修复。

- [ ] **Step 4: 运行前端测试与构建确认 GREEN**
  Run: `cd frontend && yarn test tests/export-filter-launch-dialog.spec.ts tests/export-filter-ai-panel.spec.ts tests/import-prepare-card.spec.ts tests/ai-panel-readonly-values.spec.ts tests/ai-panel-parts-render.spec.ts tests/gate-matrix.spec.ts tests/ai-replay-snapshot-tool-gate.spec.ts tests/a10-copy-closure.spec.ts tests/ai-copy-evidence-boundary.spec.ts && yarn build`
  Expected: 全部 PASS、构建成功、TypeScript 无新增错误。

- [ ] **Step 5: 审查、提交、推送与精确归档**
  按固定顺序完成独立 DeepSeek + 新 K3、IDEA Reformat/规范指纹/pre-commit、中文提交 `统一启动提交恢复与总结展示复制`、推送 main 和精确归档运行本 Task 测试与构建。

### Task 5: 联合真实验收、Cluster/滚动、测试文档与交付回归

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Create: 仓外真实验收报告、构建/测试日志、最终 diff/stat
- No production changes.

**Interfaces:**
- Consumes: Tasks 1–4 的完整实现。
- Produces: 可审查、可提交、可归档复现的交付证据。

- [ ] **Step 1: 更新最新测试用例文档**
  仅追加/更新 finalFact、初始条件覆盖、最终条件四态、IMPORT 文件提交、AI 单次总结、刷新与复制去重、状态与幻影 jobId、跨实例 replay 与受控滚动用例；旧测试文档不改。

- [ ] **Step 2: 执行相关后端/前端回归**
  覆盖 Tasks 1–4 测试、后端 compile/Checkstyle/PMD、前端测试与 build；逐项记录失败，不以静态检查替代真实场景。

- [ ] **Step 3: 真实模型/浏览器联合验收**
  按历史启动方式验证：0021→0031、8848→有效值、明确空筛选、公共/专属、多配置、IMPORT EXCEL/ZIP、刷新恢复与复制；每次成功启动仅一段 AI 总结，无第二次总结或额外工具调用。核查最终 DTO、pending/ledger、Redis、history、SSE 和页面一致，真实 FAILED/CANCELLED/UNKNOWN 不伪造成功。

- [ ] **Step 4: Cluster/多实例与受控滚动在飞验收**
  使用既有受控环境证明：实例 A 写 finalFact 后实例 B 可读取/恢复/replay且 DTO/resultText/status 一致；同一 toolCallId 不重复执行，旧实例迟到写回不覆盖新代次，pending+ledger 不出现半状态；Cluster 同槽原子写成功、无 CROSSSLOT，滚动替换期间无 DTO 丢失、终态复活或永久孤儿。记录实例身份、替换时点、epoch/fence、真实 Redis 键/TTL/post 状态及当次日志，不以单实例结果外推。

- [ ] **Step 5: 全链路审查、提交推送与精确归档**
  DeepSeek 全 diff 七域审查 → 新短上下文 K3 终审 → DeepSeek 中文提交 main 并推送 → 精确归档运行 Tasks 1–4 相关测试。只有全部通过才交付；任何失败原样保留并返修。最终本地 main/origin/main 一致且工作区干净，worktree 清理，交付提交 hash、测试统计、真实场景结果和全部 NOT_RUN。
