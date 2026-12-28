# 三项模型工具整域删除 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 删除 `get_config_def`、`list_tasks`、`check_job_status` 及其直接消费者和空 ResultView 协议，并同步全部现行 AI 对话验收，保持创建、选择、筛选、预检、复核、下载和当前工作区查询不变。

**Architecture:** 以 `AiToolNames.ALL` 和实际引用为边界整域删除模型工具、专用结果投影、空 ResultView 协议和测试。保留 `list_config_defs` 的内部目录校准、`get_workspace_state` 的当前工作区事实及 `parsePublishConflicts` 旧冲突表。未登记名称在 `SpToolCallingManager` 的管理边界前置拒绝，host 内部协议名显式豁免。`start_review` 保持 070 宿主审核人契约：模型工具无任何业务参数、消息中的审核人 ID/姓名不生效、复核卡默认空、审核人只由宿主复核表单 `reviewSubmission` 人工选择并提交，不复引入显式 `reviewerId`、预填或预检 fallback。

**Tech Stack:** Java 21、Spring AI、Vue 3、TypeScript、JUnit、Vitest、真实 DeepSeek 与 Playwright。

**Spec:** `docs/superpowers/specs/2026-12-28-prune-config-task-job-tools-design.md`

## Global Constraints

- 三个工具整域删除，不保留兼容名称、旧协议映射或双轨实现；最终模型工具数为 17。
- `DefinitionSlotCatalog`、`DefinitionCatalog`、`list_config_defs`、`get_workspace_state` 及其他业务工具必须保留。
- 删除唯一生产者后的 ResultView 后端/前端空壳协议，保留 `parsePublishConflicts` 与旧冲突表回退。
- 未登记名称必须在 `preparePending` 和续跑 `executeOnce` 前失败关闭，不得写 PENDING 快照、claim 或台账；`start_export`/`start_precheck` 显式豁免。
- `start_review` 保持宿主审核人当前契约：模型无任何业务参数，消息中的审核人 ID 不生效，复核卡始终默认空，只有宿主表单 `reviewSubmission` 人工选择审核人后经 `/api/ai/confirm` 提交才分配；不保留旧显式 `reviewerId` 参数、预填或预检 fallback。
- 共享 REST、KB、Excel、ToolRegistry 通用披露和跨身份权限问题不在本批修改；不得宣称数据隔离已修复。
- 每项生产修改先取得旧代码上的预期 RED，再做最小 GREEN；后端 compile、前端 typecheck/lint/build 必须实际通过。
- 唯一现行 AI 对话用例文档为 `docs/test-cases/ai-conversation-create-task.md`；不重写历史研究/演示文档。
- 施工顺序：实现者自检 → 独立 DeepSeek → 新 K3.1 Pro 短实例终审 → DeepSeek 提交推送 main → 范围回归。
- 真实模型只验证受影响场景和必要的全量历史+新增用例；NOT_RUN 不得冒称通过。

## Review Focus

- 删除后启动校验和披露工具数：由 Task 1 的注册表/契约测试覆盖。
- 未登记工具在 pending/claim 前拒绝：由 Task 1 的失败关闭断言覆盖，无 PENDING、claim、台账或业务写入，host 协议不被误拦。
- ResultView 空壳删除与旧冲突表保留：由 Task 2/3 的后端投影和前端 blocks/i18n 测试覆盖。
- 技术 schema 问法：由 Task 4 的 S-QA-01 负向边界覆盖，仅允许 `kb_search`/`kb_read_doc`/`kb_lookup_term`，禁止目录/流程/已删除工具，不编造字段并引导配置定义管理侧。
- 当前任务作业进度：由 Task 4 的 `get_workspace_state` 实时字段覆盖；其他任务先导航再读取。

---

### Task 1: 后端注册、提示词与未登记边界

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PromptRulePacks.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolDefinitionConvergenceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolRegistryNameRegistryConsistencyTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolRegistryWiringTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/ToolRegistryDisclosureTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsToolSchemaTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/PromptRulePacksTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/PromptOnlyAlignmentContractTest.java`
- Create: `backend/src/test/java/com/example/configmgr/ai/gate/UnregisteredModelToolFailClosedTest.java`
- Modify: 使用 `ToolRegistry` mock 的直接相关测试夹具

**Interfaces:**
- Produces: 注册表和模型披露面只剩 17 个工具，不含 `GET_CONFIG_DEF`、`LIST_TASKS`、`CHECK_JOB_STATUS`。
- Produces: `list_config_defs` 仅用于目录校准；`get_workspace_state` 统一承载当前任务与最新作业事实。
- Produces: `preparePending`/`executeOnce` 对未登记名称返回 `BLOCKED + FAILED + TOOL_EXECUTION_FAILED + executed=false`，无 PENDING 快照、claim 或台账；`start_export`/`start_precheck` 豁免。

- [ ] **Step 1: 写注册与失败关闭 RED**

将工具总数改为 17，断言三个名称不存在。参数化覆盖三个旧名称和通用未知名称：必须形成上述结构化失败，且 `saveSuspended`/`tryClaimExecution`/`appendLedger` 均无调用，业务服务无交互。覆盖首轮、旧 PENDING 续跑、已登记工具正控和 `start_export`/`start_precheck` host 豁免。

- [ ] **Step 2: 运行契约测试验证 RED**

Run: `mvn -o -B -s maven-settings.xml test -Dtest='ToolDefinitionConvergenceTest,ToolRegistryNameRegistryConsistencyTest,ToolRegistryWiringTest,ToolRegistryDisclosureTest,AiToolsToolSchemaTest,PromptRulePacksTest,PromptOnlyAlignmentContractTest,UnregisteredModelToolFailClosedTest' -DfailIfNoTests=false`（工作目录 `backend`）。
Expected: 旧注册表仍含三个工具，且未登记名称仍进入 pending/claim 而失败。

- [ ] **Step 3: 删除工具定义并实现管理边界**

删除 `AiToolNames` 三个常量及 ALL 项、`AiTools` 三个方法、仅为这些方法服务的私有函数/构造注入与提示文本。保留 `DefinitionSlotCatalog` 和其他消费者；`list_config_defs` 描述不再引用 `get_config_def`。
在 `preparePending` 加入 `state.suspended` 前和续跑 `executeOnce` 的台账重放/host gate 前，使用 `toolRegistry.getCallback(name)` 判定未登记并统一收敛为既有 `BLOCKED + FAILED + TOOL_EXECUTION_FAILED + executed=false`。`start_export`/`start_precheck` 显式豁免并继续原 host gate。不得改变 `ToolRegistry.isContextMatched`、KB 开关或已登记工具路径。
同步为测试夹具中的已注册替身 stub 非空 callback，避免 Mockito 默认 null 误拦正常工具；不得利用未登记替身穿透新闸。

- [ ] **Step 4: 验证 GREEN**

重跑 Step 2。Expected: 注册表/契约通过，工具数为 17，未登记名称无 PENDING/claim/台账，host 与正常工具路径保持。

### Task 2: 后端 ResultView 与死代码删除

**Files:**
- Delete: `backend/src/main/java/com/example/configmgr/ai/tool/CheckJobStatusResult.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/resultview/`（含 Provider、接口、model、枚举和工具类）
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PendingToolCall.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ToolResultEnvelope.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/TaskService.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/repo/TaskRepository.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerJobStatusTest.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/run/CheckJobStatusStructuredStatusTest.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsCheckJobStatusTest.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/resultview/`
- Modify: 直接引用三工具/ResultView 的其他现有后端测试

**Interfaces:**
- Consumes: Task 1 的 17 工具注册表和未登记管理边界。
- Produces: 不再生成三工具的 `target.code`、任务列表结果视图、ResultView 键或 `target.jobStatus`；普通 toolResult 与其他业务字段保持。

- [ ] **Step 1: 写结果投影与死代码 RED**

新增/更新测试：三工具专用 DTO/Provider 不存在；结果中不再输出其专用 target/jobStatus/resultView；历史工具项不含 resultView；`parsePublishConflicts` 仍能还原旧冲突表。保留正常工具结果和其他任务/作业 REST 行为。

- [ ] **Step 2: 运行直接后端测试验证 RED**

Run: 相关 `SpToolCallingManager`、RunStore、Transcript、AiToolsInvocation、AiController history、结果投影及现有直接引用类，保存日志。Expected: 旧 DTO/ResultView 分支仍存在而失败。

- [ ] **Step 3: 整域删除生产与专用测试**

删除专用 DTO、ResultView 目录和三类专用测试。清理 `PendingToolCall`、`ToolResultEnvelope`、`SseChatEmitter`、`ResilientChatService` 的专用字段/分支，以及 `SpToolCallingManager` provider 注入/实时/历史/续跑补偿和 `AiController` 历史挂载。`TaskService.findAll()` 与 `TaskRepository.findAllOrdered()` 仅在确认无其他生产消费者后删除；不得误删共享 REST 的 search 能力。

- [ ] **Step 4: 验证 GREEN 与编译**

重跑 Step 2，再执行 `mvn -o -B -s maven-settings.xml -DskipTests clean compile`。Expected: 无旧引用、编译 BUILD SUCCESS；既有 BASE 失败单列。

### Task 3: 前端 ResultView、失败卡与测试

**Files:**
- Delete: `frontend/src/components/AiPanel/resultview/`
- Delete: `frontend/src/types/resultview.ts`
- Delete: `frontend/src/utils/resultview.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/utils/tool-summaries.ts`
- Modify: `frontend/src/types/tools.ts`
- Modify: `frontend/src/types/ai.ts`
- Modify: `frontend/src/types/sse.ts`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/utils/parts.ts`
- Modify: `frontend/src/utils/blocks.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Modify: `frontend/src/utils/frontend-tools.ts`
- Modify: `frontend/src/views/ExportWizardView.vue`
- Modify: `scripts/ci/stub-routes.json`
- Modify: `scripts/verify-e2e.ps1`
- Delete: `frontend/tests/resultview-renderer.spec.ts`
- Delete: `frontend/tests/resultview-utils.spec.ts`
- Delete: `frontend/tests/publish-conflict-resultview.spec.ts`
- Modify: `frontend/tests/tool-i18n-coverage.spec.ts`
- Modify: `frontend/tests/export-filter-ai-panel.spec.ts`
- Modify: `frontend/tests/ai-panel-parts-render.spec.ts`
- Modify: `frontend/tests/ai-import-flow.spec.ts`
- Modify: `frontend/tests/blocks.spec.ts`
- Modify: 直接引用三工具/ResultView 的其他现有前端/E2E 测试与支持文件

**Interfaces:**
- Consumes: 后端无三工具及 ResultView 投影。
- Produces: 无三工具摘要、ResultView 或空白标题；导航失败提示不再要求使用 `list_tasks`；旧冲突表继续渲染。

- [ ] **Step 1: 写前端 RED**

删除三工具的 locale/summary 断言和仅由 `check_job_status + target.jobStatus` 驱动的 8 组失败卡用例；删除 ResultView 类型/renderer 断言，保留 `parsePublishConflicts` 与旧冲突表。导航失败文案不得要求 `list_tasks`；历史条目不得显示空白“其他操作”。

- [ ] **Step 2: 运行前端定向测试验证 RED**

Run: `npx vitest run tests/tool-i18n-coverage.spec.ts tests/export-filter-ai-panel.spec.ts tests/ai-panel-parts-render.spec.ts tests/ai-import-flow.spec.ts tests/blocks.spec.ts`（工作目录 `frontend`）。
Expected: 旧摘要/ResultView/失败卡/提示仍存在而失败。

- [ ] **Step 3: 删除前端专用展示与空协议**

清理 AiPanel ResultViewRenderer 引用、专用失败卡派生、工具摘要、工具类型、ResultView 类型与 store/parts/blocks 分支、locales 的 resultview 块和导航提示；保留其他任务/作业状态展示、共享 REST 和旧冲突表。删除 stub 路由及 verify-e2e 专用断言，不修改业务接口。

- [ ] **Step 4: 验证 GREEN 与静态门禁**

重跑 Step 2，并运行相关 AiPanel/导航/blocks 测试、`yarn typecheck`、`yarn lint`、`yarn build`。Expected: 退出 0，既有 BASE 失败逐项对照。

### Task 4: AI 对话用例与真实验收

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Modify: `scripts/verification/semantic-natural-language-26/manifest.json`
- Modify: `scripts/verification/semantic-natural-language-26/run-semantic-26.mjs`
- Modify: `<LOGIC_ITEMS>/semantic-real-model/implementation/converge-remaining/scripts/` 下直接引用三工具的当前验收脚本
- Modify: `<LOGIC_ITEMS>/semantic-real-model/implementation/converge-remaining/import-precheck/` 下直接引用三工具的当前验收脚本

**Interfaces:**
- Produces: `S-QA-01` 为技术 schema 不开放边界（仅允许只读 KB 工具，禁止目录/流程/已删除工具，不编造字段并引导配置定义管理侧）；进度与下载只使用 `get_workspace_state`；新增 26 条总数不变。

- [ ] **Step 1: 同步真实用例**

S-QA-01 保持仅允许只读 KB 工具（`kb_search`/`kb_read_doc`/`kb_lookup_term`），禁止目录/流程/已删除工具，不得编造字段并引导配置定义管理侧；phase-e 改用筛选/作业/导出文件与下载流程长文；S-QA-02 清理 `get_config_def` 期望。进度、其他任务与下载只走 `get_workspace_state`，其他任务先导航，不再要求任意/历史 jobId 直查或 `noNewWorkspaceRead`。更新唯一用例文档的当前规格和证据边界。

- [ ] **Step 2: 运行后端与前端相关回归**

执行 Task 1–3 定向测试、后端 compile、前端 typecheck/lint/build。Expected: 新增/修改测试通过；BASE 既有失败单独记录。

- [ ] **Step 3: 执行受影响真实模型用例**

固定 htax DB、8081/5202、ENV/deepseek-flash，运行 S-QA-01、phase-e、phase-d1、newturn-export、dual-task、S-DL-01/02、完整创建/选择/筛选/导入导出与 KB 边界。保留工具调用、参数、任务、作业、历史和无旧工具证据；失败不重试隐藏。完成后停止本轮服务并确认端口释放。

- [ ] **Step 4: 历史与新增全量复核**

按既定要求运行历史主套件、独立流程、§10、§23–25、§33 和新增 26 条；逐项记录 PASS/FAIL/NOT_RUN、耗时和原始证据。多实例/Cluster/滚动、真实 DB 成功 Redis 失败与跨身份 REST 隔离逐项 NOT_RUN，不外推。

- [ ] **Step 5: 审查与交付**

完成七域自检和功能逻辑变化清单；独立 DeepSeek 审查后由新 K3.1 Pro 短实例终审。通过后由 DeepSeek 执行后端 IDEA Reformat、standards 记录、`check-d6-sync --standards`、完整 pre-commit、中文提交、推送 main、主仓 ff-only 对齐及范围回归。
