# AI EXPORT 交互、工具与生成式表单减法实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 AI 对话收敛为仅 EXPORT 的固定双卡流程，删除模型代选、步骤推进、直接导出、在线编辑和表格能力，并把生成式表单缩减为选择配置卡所需的单一契约。

**Architecture:** 模型只负责意图和结构化预选/预填，宿主卡片负责用户决策，现有业务服务负责权威写入。选择提交直接在 GF 结算链调用 `TaskService.selectDefs`；筛选批准直接在现有 claimed execution 叶调用 `ExportLaunchService`，不再经过模型 Tool 注册或 ToolRegistry 回调。

**Tech Stack:** Java 21、Spring Boot 3.5、Spring AI 固定版本、Vue 3、TypeScript、Pinia、Element Plus、Vitest、Maven。

**Spec:** `docs/superpowers/specs/2026-12-06-ai-export-interaction-subtraction-design.md`

## Global Constraints

- 不考虑旧逻辑、旧协议、旧 run 或旧数据兼容；不保留双读、迁移、隐藏兼容分支。
- 不新增依赖、通用状态机、第二权威源、数据库表或 Redis 键；冻结 `AiJsonUtils` 和 Jackson 基线。
- 禁止按自然语言关键字、正则、示例值、测试场景或 `0021` 特判；所有解析走结构化工具和固定 schema。
- 只能逐单方法测试，禁止整类、整文件、批量或循环执行测试；每批允许并必须执行后端 `test-compile` 和前端生产构建。
- DeepSeek 的分析与施工结论必须由独立 K3.1 Pro 复核；K3 不大段重读无关代码、不代替用户裁决。
- 后端只用 IDEA Reformat，禁止 IDEA 格式化前端；中文提交，显式文件清单，禁止绕过 pre-commit。
- 人工 IMPORT、人工 EXPORT、人工编辑器/表格/下载保持不变；UploadHandoff、UI_HANDOFF 和 IMPORT 扩展链不在本批删除。
- 每批 K3 通过后提交推送，重启到对应提交并由 DeepSeek 做真实模型和 Chromium 定向复测；未覆盖项记 NOT_RUN。

## Review Focus

- 选择卡提交的是用户修改后的最终集合，而不是提交前 `TaskSlots`：Task 1 的后端提交值测试锁定。
- 后端已保存但前端同步失败不得包装成保存失败或重复写库：Task 1 的同步失败测试锁定。
- 宿主筛选卡批准执行不得因注册移除退化为 READ/可取消结算：Task 2 的 `respectCancel=false` 与 `createdJobId` 测试锁定。
- 固定筛选共享 FormRenderer 能力不得随 GF 通用能力删除：Task 4 的筛选共享渲染测试锁定。
- 全量目录和完整选择快照不得因 50 项或普通 8KB 结果限额静默消失：Task 4 的大目录/大快照测试锁定。

---

### Task 1: 固定选择提交链并删除代选、步骤推进和任务类型工具

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/resources/ai/tools.yaml`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/FormPurposes.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PromptRulePacks.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/form/TaskTypeForm.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/form/TaskTypeFormTest.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormTaskTypeTest.java`
- Delete: `backend/src/test/java/com/example/configmgr/ai/run/TaskTypeFormResumeTest.java`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/stores/workspace.ts`
- Modify: `frontend/src/utils/frontend-tools.ts`
- Modify: `frontend/src/views/ExportWizardView.vue`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/DefinitionSelectionFormTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsInvocationTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerPendingArgumentsTest.java`（改造现有：删除 `TaskTypeForm` 相关断言，改为无 `type` 固定 `EXPORT`、不挂 TASK_TYPE 卡）
- Test: `frontend/tests/form-lifecycle-refresh.spec.ts`
- Test: `frontend/tests/export-filter-launch-dialog.spec.ts`
- Test: `frontend/tests/form-renderer-definition-selection.spec.ts`
- Test: `frontend/tests/export-wizard-step-outcome.spec.ts`

**Interfaces:**
- Consumes: GF `submittedValues.defCodes: string[]` 和现有 `TaskService.selectDefs(Long, List<String>)`。
- Produces: 选择保存后的权威 `Task`；前端只读同步该任务，不再产生 `host-def-select` 或调用第二次保存。
- `create_task` 模型输入不再含 `type`，执行路径固定 `EXPORT`；不存在 TASK_TYPE 发卡/纠正/回执链，也不存在 AI 侧 IMPORT 创建路径。

- [ ] **Step 1: 写选择提交与工具删除的失败测试**

新增单方法：GF 提交 `["B"]` 时保存 B 而非旧槽位 A；保存成功后才挂筛选卡；保存失败保留可编辑卡且无筛选卡；空数组必填失败；`confirm_step/select_definitions` 不注册；人工 `nextStep/selectDefs` 仍存在；`create_task` 披露/schema 无 `type`；无 `type` 仍创建 `EXPORT` 且不能创建 IMPORT；`host-type-form-` 类型卡与 TASK_TYPE 纠正链不再产生。默认/指定/草稿/三类增量/未提交编辑各写独立前端单方法（`form-renderer-definition-selection.spec.ts`），人工步骤推进正控写在 `export-wizard-step-outcome.spec.ts`。

- [ ] **Step 2: 分别逐方法运行并确认 RED**

后端使用 `-Dtest=Class#method`，前端使用 `-t "方法名"`；每个方法独立命令，预期因旧 `host-def-select`、旧槽位或工具仍存在而失败。

- [ ] **Step 3: 折叠选择结算并删除三个模型入口**

将 GF 实际提交集合直接交给 `TaskService.selectDefs`，使用返回 Task 更新上下文；删除 `host-def-select`、`select_definitions`、`confirm_step` 及 TASK_TYPE 发卡/纠正链，同时删除 `FormPurposes.TASK_TYPE` 常量、`TaskTypeForm` 与其专属测试。所有 EXPORT 创建、续接和页面增量路径都必须出选择卡，已知信息只预选，模型代选、缺导航旧证据或已有 defCodes 不得跳过；宿主导航作为选择卡前置。前端只通过现有任务刷新/镜像同步状态，不二次 REST 保存，不覆盖提交后更新的人工编辑。删除前按 `TaskTypeForm|TASK_TYPE|host-type-form` 检索全部调用点（含 `PromptRulePacks`、`ContextFieldGate`、`ErrorCodes`、`TaskController` 的类型错误映射与恢复链），逐项收敛，不留残留引用。

- [ ] **Step 4: 逐方法验证 GREEN 并执行构建**

覆盖无草稿默认全选、指定配置预选指定、草稿优先/无草稿全选、REPLACE/ADD/REMOVE 最终预选、新卡默认值不覆盖同 id 未提交卡、保存后同步失败不重复写、任务切换旧响应不应用；`create_task` 无 `type` 固定 `EXPORT` 且不挂 TASK_TYPE 卡。运行后端 `test-compile` 和前端 `npm run build`。

- [ ] **Step 5: K3 独立审查、提交推送和真实复测**

K3 只审最终 diff；通过后中文提交。DeepSeek 验证指定/默认/草稿/增量选择、0 项禁提交、保存成功才出筛选卡、无步骤推进工具。

### Task 2: 删除直接导出 Tool 并保留宿主筛选确认执行

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/resources/ai/tools.yaml`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/TaskService.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerHostStartCallbackTest.java`
- Test: `frontend/tests/ai-start-job-sync.spec.ts`

**Interfaces:**
- Consumes: 精确 `KIND_CONFIRM + APPROVED + isHostLaunchPending`、confirmed draft、reportHash、资源锁和 claim。
- Produces: `ExportLaunchService.launch` 的 `createdJobId`、台账/SSE `target.jobId` 和 `export.syncJob`；`start_export` 仅保留为内部业务协议名。
- TIMEOUT 不以"未执行"收口：结算超时先对账台账/认领/作业，对账前不得写确定未执行；命中 Job 保留真实结果；确认无 Job 才按未执行收口。

- [ ] **Step 1: 写宿主直接执行与非宿主拒绝的 RED 用例**

断言宿主 APPROVED 在 SELECT_DEFS 创建 Job，非宿主同名不执行，PENDING/拒绝/取消不执行，台账命中不重复 launch，已有 `createdJobId` 和 `respectCancel=false` 不丢失。另写 TIMEOUT 对账三方法：对账前不写成未执行；对账命中 Job 保留真实 `jobId` 与执行结果；对账确认无 Job 才未执行。

- [ ] **Step 2: 逐方法运行并确认旧注册路径不再满足新契约**

- [ ] **Step 3: 在现有 claimed execution 叶直接调用 ExportLaunchService**

保持 confirmed draft→reportHash→target→锁→取消复核→claim→launch→结算顺序；删除 `@Tool/ALL/YAML`、callback 补注和模型直调恢复叙事。通用 `goToStep(SELECT_DEFS→EXPORT)` 必须拒绝，EXPORT 步只允许真实 Job 创建后的既有 JobService 域路径写入。不得把 launch 移入批准接口或新建执行链。TIMEOUT 分支接入既有台账/认领/作业查询做对账：对账完成前保持"结局未知"，不得回填"未执行"；命中 Job 时保留真实结果；确认无 Job 后才写未执行。

- [ ] **Step 4: 逐方法 GREEN、后端编译和前端构建**

- [ ] **Step 5: K3 审查、提交推送和真实 EXPORT 主链复测**

验证无 `No ToolCallback`、无模型直接导出、真实 Job 后才 EXPORT、拒绝/取消无 Job、页面跟踪正常。真实受控 TIMEOUT 无法自然构造时记 NOT_RUN；自动化对账方法通过不得替代真实 TIMEOUT 结论。

### Task 3: 删除 AI 在线编辑器和九个表格工具

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/resources/ai/tools.yaml`
- Modify: `backend/src/main/java/com/example/configmgr/ai/context/SheetSwitches.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/stores/workspace.ts`
- Modify: `frontend/src/utils/frontend-tools.ts`
- Modify: `frontend/src/utils/sheet-tools.ts`
- Modify: `frontend/src/utils/parts.ts`
- Modify: `frontend/src/types/tools.ts`
- Modify: `frontend/src/views/ExportWizardView.vue`
- Delete: `frontend/src/components/AiPanel/SheetPreviewCard.vue`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/ToolRegistryDisclosureTest.java`
- Test: `frontend/tests/sheet-tools-registry.spec.ts`
- Test: `frontend/tests/ai-start-job-sync.spec.ts`
- Test: `frontend/tests/ai-upload-handoff.spec.ts`

**Interfaces:**
- Consumes: Task 2 保留的真实 `jobId` 和人工导出文件。
- Produces: AI 不再披露 `open_export_file_editor/read_sheet_summary/aggregate_sheet/inspect_columns/review_cells/find_rows/normalize_column/replace_values/update_rows/undo_last_sheet_edit`；人工 SpreadGrid、编辑、标签和下载不变。

- [ ] **Step 1: 写工具缺席与人工能力保留的 RED 单方法**

- [ ] **Step 2: 删除 AI 注册、执行器、预览卡、page handler 和共享钩子**

只删除 AI 面；UploadHandoff、人工 SpreadGrid、人工编辑/下载、通用 validation_issue resultView 不删。YAML 描述、前端执行器与 page handler、`sheet-tools.ts`/`parts.ts`/`types/tools.ts` 中的表格专属分支须同步清理；按 `open_export_file_editor|read_sheet_summary|aggregate_sheet|inspect_columns|review_cells|find_rows|normalize_column|replace_values|update_rows|undo_last_sheet_edit|SheetPreviewCard|SHEET_PREVIEW_TOOLS` 检索并清除残留注册、披露或副作用。另检索 `UI_HANDOFF_TOOLS` 仅确认上传交接扩展链未受误伤并继续保留，不要求零引用。

- [ ] **Step 3: 逐方法 GREEN 并完成前后端构建**

- [ ] **Step 4: K3 审查、提交推送和真实人工回归**

验证 AI 无编辑器/表格入口，人工 EXPORT 结果表格和下载可用，人工 IMPORT 页面不受影响。

### Task 4: 收缩生成式表单并保留完整目录、快照和筛选共享渲染

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormRules.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/FormPurposes.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormAttachmentController.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/form/FormAttachmentStore.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/form/RedisFormAttachmentStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/session/AiSessionPurgeService.java`
- Modify: `frontend/src/components/AiPanel/FormRenderer.vue`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/components/export/ExportFilterForm.vue`
- Modify: `frontend/src/utils/export-filter-form.ts`
- Modify: `frontend/src/types/form-schema.ts`
- Modify: `frontend/src/api/ai.ts`
- Modify: `frontend/src/stores/ai.ts`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormPurposeRulesTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormSchemaRulesTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/DefinitionSelectionFormTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/GenerativeFormCreateEntryGuardTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/DefinitionOptionSourceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/DefinitionFieldOptionSourceTest.java`
- Test: `frontend/tests/gf-schema-rules.spec.ts`
- Test: `frontend/tests/form-renderer-definition-selection.spec.ts`
- Test: `frontend/tests/export-filter-form.spec.ts`

**Interfaces:**
- Produces: GF 仅 `purpose=SELECT_DEFINITIONS`，恰好一个 `defCodes/multi_select/required=true` 字段，options 为当次完整目录，defaultValue 为其非重复子集。
- 提交为 `defCodes` 非空去重成员集合 + 全量 `definitionDisplaySnapshot`；普通字段仍受原 8KB 限额，快照按行数、字段上限和 JSON 开销独立校验。
- 共享 FormRenderer 保留筛选的 text/enum/radio/multi_select/tax-units/optionLoader/sections。

- [ ] **Step 1: 写最小 GF 契约、大目录和大快照 RED 用例**

覆盖完整目录 51 项仍发卡（宿主 `DefinitionSelectionFormTest`）、51 行快照含未选行可提交且只读恢复（前端 `form-renderer-definition-selection.spec.ts`）、普通结果超 8KB 仍拒绝、快照异常超限拒绝、定义变化后快照不变（前端）、defCodes 错字段/空数组/越权选项拒绝（Rules 只验形状/成员/大小）。

- [ ] **Step 2: 删除通用 GF 能力和附件全链**

删除 GENERAL_CLARIFY、GF text 家族、number/boolean/date、attachment/controller/store/purge/回收、三联动、defaultFrom、GF optionsFrom、scenario、min/maxItems、flat/showHeader、unsupportedType、checkFormValues 和 test-only helpers，并删除 `FormPurposes.GENERAL_CLARIFY` 常量。删除 scenario 与死 props 时同步清理 `utils/export-filter-form.ts`（`scenario:'FILTER'`）、`ExportFilterForm.vue`、`AiPanel.vue` 及相关传参调用点；按 `scenario|minItems|maxItems|showHeader|flat|unsupportedType|checkFormValues|defaultFrom` 检索并清除残留类型、模板分支或 i18n 键引用。另检索 `optionsFrom`，只清除 GF 的 map/sourceId 方言和通用选项源端点，固定筛选共享 FormRenderer 的本地 `optionsFrom.sourceId='tax-units' + optionLoader` 明确保留，不要求全仓零引用。保留筛选 option-source registry/source 与共享渲染；完整目录不得被旧 50 上限截断。

- [ ] **Step 3: 逐方法 GREEN 并执行前后端构建**

固定筛选 text/enum-radio/multi_select/tax-units/sections 必须另有单方法保持通过；选择草稿、队列、取消、未知结局和只读快照不得回退。

- [ ] **Step 4: K3 审查、提交推送和真实大表单/筛选回归**

真实目录不足以覆盖 51 项时保留自动化证据并标真实大目录 NOT_RUN，不改生产数据凑数。

### Task 5: 固定条件解析、摘要和取消停止语义并刷新规范

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/CreateTaskReferenceResolver.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterConditionValidator.java`
- Modify: `frontend/src/utils/blocks.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Modify: `AGENTS.md`
- Modify: `docs/delivery/development-standards.md`
- Modify: `docs/superpowers/specs/2026-12-06-ai-full-stage-refresh-interaction-matrix.md`
- Modify: `docs/superpowers/specs/2026-12-06-ai-prompt-interaction-remediation-inventory.md`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/CreateTaskReferenceResolverTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/ToolPreflightServiceTest.java`
- Test: `frontend/tests/blocks.spec.ts`

**Interfaces:**
- Produces: 创建阶段仅展示解析，不校验；未指定字段默认公共计税单元，指定配置匹配固定字段，不匹配丢弃，失败按无条件，均不阻断。
- 摘要明确配置显示编码+名称，明确条件显示条件，否则暂未确定；取消/拒绝停止且不自动重弹。

- [ ] **Step 1: 写条件解析和摘要 RED 单方法**

覆盖公共默认值、配置专属匹配、无匹配丢弃、解析失败空条件、未指定不显示全部、未识别不生成 CREATE_ENTRY_CLARIFICATION_REQUIRED。

- [ ] **Step 2: 删除创建纠正错误通道并统一固定字段解析**

筛选草案不可构造不得永久吞卡；选择完成后按固定 schema 重建草案并出筛选卡。取消/拒绝立即终止当前流程且不得自动重发宿主卡，用户新的明确 EXPORT 请求在新 run 中重新走双卡；不得保留任务级终身去重。真实系统执行失败仍按既有错误语义处理。

- [ ] **Step 3: 刷新规范和文档状态**

K3 建议不得写成用户裁定；文档不明/冲突停止问用户；上传交接和在线工作簿移出本批；固定筛选不得回扩通用能力；DeepSeek 结论须 K3 复核。

- [ ] **Step 4: 逐方法 GREEN、构建、K3 审查、提交推送和真实定向复测**

逐方法 GREEN 后运行后端 `test-compile` 与前端生产构建；K3 审查最终 diff 通过后中文提交推送，重启到该提交并由 DeepSeek 用真实 `deepseek-flash` + 真实 Chromium 定向复测条件解析、摘要与取消/拒绝/停止语义；未执行项记 NOT_RUN。

### Task 6: 整体验收与交付收口

**Files:**
- Modify: `docs/verification/AI真实回归与审查问题汇总-2026-12-05.md`
- Modify: `docs/verification/AI导出交互减法验证方案-2026-12-06.md`

- [ ] **Step 1: 对最终 HEAD 执行后端 test-compile、package 和前端生产构建**

- [ ] **Step 2: 按验证方案逐项执行真实 EXPORT 全场景矩阵**

覆盖创建/指定/默认/草稿/增量/条件解析/双卡/保存/取消/拒绝/刷新/无镜像/真实 Job/下载；记录 session/run/task/job/toolCallId、DOM、history 和网络。

- [ ] **Step 3: 验证人工 EXPORT、人工 IMPORT 和保留工具**

人工编辑/表格/下载不回归；`list_config_defs/get_config_def/list_tasks/get_workspace_state/check_job_status/read_tool_result/download_export_files/KB` 正常。

- [ ] **Step 4: 追加真实报告、K3 审查并提交推送**

所有未覆盖项写 NOT_RUN；不得以构建、静态审查或旧真实证据替代当次结果。最终文档与报告提交前必须经独立 K3 审查最终文档 diff（核对与设计/计划口径一致、无未确认项、无本机路径与敏感信息），通过后再中文提交推送。
