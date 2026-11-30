# Export Fixed Filter Launch Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将导出配置、固定筛选和启动收敛为预选可改的选择卡与筛选启动合并卡，并把筛选条件从数据库迁到 Redis 运行链。

**Architecture:** 代码配置声明固定筛选项，前端按 schema 渲染四种控件；AI 只预选/预填，用户始终确认。启动时统一校验并冻结 `ExportJobInput`，Runner 只读 Redis 作业快照，删除 `QUERY_COND` 和 `TaskItem.conditionJson` 及旧兼容链。

**Tech Stack:** Java 21、Spring Boot、Spring AI、Jackson、Redis、Vue 3、TypeScript、Vitest、JUnit/Mockito、Playwright。

**Spec:** `docs/superpowers/specs/2026-11-30-export-fixed-filter-launch-design.md`

## Global Constraints

- 项目未上线，明确不保留旧 `QUERY_COND`、`TaskItem.conditionJson`、`set_conditions` 和旧条件协议兼容。
- 不新增依赖，不引入通用规则引擎或独立意图解析器。
- 只允许四种控件：精确文本、模糊文本、单选、多选；动态选项必须由后端白名单 provider 提供。
- AI 预选配置和预填条件不得跳过配置项选择卡或筛选启动卡；用户可修改。
- 空表单表示明确全部数据；schema、选项、校验、冻结或作业输入读取失败不得静默全量执行。
- 每批由 K3.1 Pro 子代理施工，主控逐 hunk 代码复核，DeepSeek 按本批边界做独立真实复测；禁止 CU。
- 测试只允许独立方法/单测试名执行，禁止类级、文件级、批量、循环或全量测试。
- 每批必须执行后端 compile 和前端 typecheck（若该批有前端改动）、IDEA Reformat、暂存区逐 hunk 审查、standards 记录及 `node scripts/ci/check-d6-sync.mjs --standards`，并完成主控代码复核和本批 DeepSeek 真实复测，随后提交并 `git push origin HEAD:main`。
- 施工和方法级单测阶段不启动服务；每批代码与 staged 门禁完成后，按本批场景独立进行真实复测，不得把全部真实验证推迟到计划末尾。

## Review Focus

- 空表单、空多选和明确全部数据的语义混淆 → Task 1/3 的规范化测试。
- 公共筛选只有部分配置支持 → Task 1/4 的 schema 与表单测试。
- 动态选项失败及旧响应覆盖 → Task 1/4 的选项状态测试。
- AI 已知配置/条件却跳过确认 → Task 2/4 的 AI 卡测试。
- Redis 草案存在但作业输入丢失或跨实例不可读 → Task 2/3 的冻结与 Runner 测试。
- 多配置部分保存失败和重复启动 → Task 3 的原子冻结与幂等测试。
- 拒绝/取消误显示已停止、重复点击产生重复作业 → Task 4/6 的终态与幂等测试。
- 误删数据浏览等页面共用的 `ConditionForm` → Task 6 的删除边界检查。

---

### Task 1: 固定筛选 schema、公共定义与选项服务

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterControl.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterDefinition.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterSchemaService.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterOptionService.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterOptionProvider.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/StaticExportFilterOptionProvider.java`
- Test: `backend/src/test/java/com/example/configmgr/export/filter/ExportFilterSchemaServiceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/export/filter/ExportFilterOptionServiceTest.java`

**Interfaces:**
- Consumes: 现有 `DefinitionCatalog`、`ConfigDefinition`、`ConfigField` 和已有业务选项服务。
- Produces: `ExportFilterControl {EXACT_TEXT,FUZZY_TEXT,SINGLE_SELECT,MULTI_SELECT}`；`ExportFilterDefinition {key,label,control,optionProvider,required}`；`schemaFor(defCode)`、`defaultDefCodes()`、`options(providerKey)`。

- [ ] **Step 1: 写失败测试**

覆盖：仅声明字段开放；公共筛选可复用且不支持配置不显示；无筛选项返回空列表；默认配置集合；静态/服务选项；未知 provider 失败关闭；加载失败不返回空集合。

- [ ] **Step 2: 逐方法运行并确认 RED**

```bash
mvn -o -Dtest=ExportFilterSchemaServiceTest#declaresOnlySupportedAndCommonFilters test
mvn -o -Dtest=ExportFilterOptionServiceTest#failsClosedWhenProviderIsUnknownOrFails test
```

- [ ] **Step 3: 实现最小声明模型和 provider 白名单**

公共定义只写一次，配置按 key 引用；无筛选项为合法空列表。provider 不接受任意 URL，选项失败保留异常，不伪造空选项。

- [ ] **Step 4: 逐方法运行并确认 GREEN、编译及门禁**

重复上述单方法命令；执行 `mvn -o -DskipTests compile`、IDEA Reformat、暂存审查和 standards 检查。

- [ ] **Step 5: 提交并推送本批**

```bash
git commit -m "feat: add declarative export filter schemas"
git push origin HEAD:main
```

### Task 2: Redis 草案、确认冻结与作业输入快照

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportJobInput.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterDraftStore.java`
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportJobInputStore.java`
- Test: `backend/src/test/java/com/example/configmgr/export/filter/ExportFilterDraftStoreTest.java`
- Test: `backend/src/test/java/com/example/configmgr/export/filter/ExportJobInputStoreTest.java`

**Interfaces:**
- Consumes: Task 1 schema、现有租户键、会话 TTL、作业心跳和清理边界。
- Produces: `ExportJobInput {taskId,items[{defCode,conditions}],revision,fingerprint}`；草案 read/write/delete、freeze/read job input。

- [ ] **Step 1: 写失败测试**

验证会话/run/toolCall 归属、revision 单调、完整多配置快照、跨实例读取、TTL 刷新、读取失败 fail-closed、终态回收和禁止永久键。

- [ ] **Step 2: 逐方法运行并确认 RED**

```bash
mvn -o -Dtest=ExportFilterDraftStoreTest#keepsRunOwnedDraftAndRevision test
mvn -o -Dtest=ExportJobInputStoreTest#freezesCompleteInputAndRenewsWithJobHeartbeat test
```

- [ ] **Step 3: 实现 Redis 三层状态**

草案按 session/run；确认草案按 run/toolCall；作业输入按 tenant/user/jobId。一次写入完整 `ExportJobInput`，冻结后不可变；使用现有 TTL/清理机制，不新增数据库访问。

- [ ] **Step 4: 逐方法 GREEN、编译及门禁**

重复上述单方法命令，执行 compile、IDEA Reformat 和 standards 检查。

- [ ] **Step 5: 提交并推送本批**

```bash
git commit -m "feat: freeze export launch inputs in redis"
git push origin HEAD:main
```

### Task 3: 统一启动服务与 Runner 改读作业快照

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/export/filter/ExportLaunchService.java`
- Modify: `backend/src/main/java/com/example/configmgr/job/service/JobService.java`
- Modify: `backend/src/main/java/com/example/configmgr/job/service/ExportJobRunner.java`
- Test: `backend/src/test/java/com/example/configmgr/export/filter/ExportLaunchServiceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/job/service/ExportJobRunnerTest.java`

**Interfaces:**
- Consumes: Task 1 schema、Task 2 快照、现有作业互斥、任务 items 和文件链。
- Produces: `launch(ExportJobInput)`；Runner 仅从 `ExportJobInputStore` 获取条件。

- [ ] **Step 1: 写失败测试**

覆盖：空表单=`{}` 全量；空多选仅表示未使用该字段，不得解释为全选/匹配全部值；多配置一次冻结；非法配置/字段/选项拒绝；重复请求不重复作业；Runner 不读 `TaskItem.conditionJson`；作业输入不可读时失败而不全量。

- [ ] **Step 2: 逐方法运行并确认 RED**

```bash
mvn -o -Dtest=ExportLaunchServiceTest#freezesAndStartsExactlyOneJobWithCurrentValues test
mvn -o -Dtest=ExportJobRunnerTest#readsOnlyFrozenJobInput test
```

- [ ] **Step 3: 实现统一启动与 Runner 快照读取**

启动前重新校验当前提交值并计算 fingerprint；冻结后创建作业。此批只切换新启动链和 Runner，不提前删除 `TaskItem.conditionJson`、条件 PUT 或 `QUERY_COND`，避免 Task 4/5 新读链尚未完成时破坏编译；旧字段、步骤及全部剩余消费者在 Task 6 同批清理，禁止旧字段双读或静默全量回退。

- [ ] **Step 4: 逐方法 GREEN、编译及门禁**

重复上述单方法命令，执行 compile、IDEA Reformat 和 standards 检查。

- [ ] **Step 5: 提交并推送本批**

```bash
git commit -m "refactor: launch exports from frozen inputs"
git push origin HEAD:main
```

### Task 4: AI 配置项选择卡与筛选启动合并卡

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/ConfirmRequest.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/ExportStartFormTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/CreateEntryCorrectionHitlTest.java`

**Interfaces:**
- Consumes: Task 1/2/3；现有 create_task 草案、选择确认、HITL、pending 和 correction。
- Produces: 始终显示的选择卡；含固定筛选及当前值的启动卡；确认时调用 `ExportLaunchService.launch`。

- [ ] **Step 1: 写失败测试**

验证：明确配置替换默认；未明确使用默认；已知 CURRENCY 仍弹选择卡；CNY 预填但可改；空配置禁止启动；确认时使用当前编辑值和最新 fingerprint；拒绝/取消无作业且不误 stopped。

- [ ] **Step 2: 逐方法运行并确认 RED**

```bash
mvn -o -Dtest=ExportStartFormTest#alwaysPrefillsEditableFilterForm test
mvn -o -Dtest=CreateEntryCorrectionHitlTest#missingActionWithKnownDefinitionsAndEmptyConditionsParksForConfirmation test
```

- [ ] **Step 3: 实现合并卡和确认输入**

选择卡始终显示。`start_export` pending 携带 schema、当前值和 revision；`ConfirmRequest` 携带用户刚编辑的完整输入，`AiController` 原样传给 `ConfirmGate`，由 gate 将批准时的当前值写回同一 pending。`SpToolCallingManager` 续跑批准执行时只以该 pending 的当前输入调用 Task 3 `ExportLaunchService.launch`，`AiTools.startExport` 不再走 `jobService.createAndStart` 的旧条件启动链；批准时重新校验并计算最新 fingerprint，不读取任务旧条件或编辑前摘要。

- [ ] **Step 4: 逐方法 GREEN、编译及门禁**

重复上述单方法命令，执行 compile、IDEA Reformat 和 standards 检查。

- [ ] **Step 5: 提交并推送本批**

```bash
git commit -m "feat: merge export filtering into start confirmation"
git push origin HEAD:main
```

### Task 5: 前端固定控件、AI 合并卡与人工弹窗

**Files:**
- Create: `frontend/src/components/export/ExportFilterFields.vue`
- Create: `frontend/src/components/export/ExportFilterLaunchDialog.vue`
- Create: `frontend/src/types/export-filter.ts`
- Create: `frontend/src/api/export-filter.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/api/ai.ts`
- Modify: `frontend/src/types/ai.ts`
- Modify: `frontend/src/types/sse.ts`
- Modify: `frontend/src/views/ExportWizardView.vue`
- Modify: `frontend/src/types/task.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Test: `frontend/tests/export-filter-fields.spec.ts`
- Test: `frontend/tests/export-filter-launch-dialog.spec.ts`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts`

**Interfaces:**
- Consumes: Task 1 schema/options、Task 4 AI 卡、Task 3 启动接口。
- Produces: 四控件共用草稿、逐字段错误、选项 requestSeq、单一保存/启动 owner；AI 和人工共用输入形状。

- [ ] **Step 1: 写失败测试**

覆盖：AI 预填可编辑；默认全部数据；公共字段按配置显隐；动态选项 loading/error/retry；旧响应不覆盖；非法值保留输入；多配置一次提交；重复点击只启动一次；完成页无筛选节点。

- [ ] **Step 2: 逐测试名运行并确认 RED**

```bash
npm test -- tests/export-filter-fields.spec.ts -t "keeps AI prefill editable and supports common fields"
npm test -- tests/export-filter-launch-dialog.spec.ts -t "preserves inputs when option loading or launch fails"
```

- [ ] **Step 3: 实现统一弹窗和卡片**

仅实现四控件，不恢复通用操作符选择。AI 卡使用合并卡，人工页面使用弹窗；`types/sse.ts` 承接 pending 的 schema/currentValues/revision，`types/ai.ts` 保留编辑态，`api/ai.ts` 在确认时提交当前完整输入而不只提交 approved。保存失败不关闭、不清空；完成后仅保留进度结果。

- [ ] **Step 4: 逐测试名 GREEN、typecheck 及门禁**

重复上述命令，执行 `npm run typecheck`、IDEA Reformat 和 standards 检查。

- [ ] **Step 5: 提交并推送本批**

```bash
git commit -m "feat: add fixed export filter launch forms"
git push origin HEAD:main
```

### Task 6: 删除旧链并完成场景化审查

**Files:**
- Delete: `backend/src/main/java/com/example/configmgr/ai/form/ConditionsForm.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/form/ConditionDraftProjectionService.java`
- Create: `backend/src/main/resources/db/migration/V5__drop_task_item_condition_json.sql`
- Modify: `backend/src/main/java/com/example/configmgr/task/entity/TaskItem.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/controller/TaskController.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/TaskSteps.java`
- Modify: `backend/src/main/java/com/example/configmgr/task/service/TaskService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/ToolRegistry.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/slot/TaskSlotResolver.java`
- Modify: `frontend/src/api/tasks.ts`
- Modify: `frontend/src/utils/frontend-tools.ts`
- Modify: `docs/delivery/development-standards-review.json`
- Test: `backend/src/test/java/com/example/configmgr/ai/form/ExportStartFormTest.java`
- Test: `frontend/tests/export-filter-launch-dialog.spec.ts`

**Interfaces:**
- Consumes: Task 1-5 全部新链。
- Produces: 无 `QUERY_COND`、`set_conditions`、`TaskItem.conditionJson` 及旧兼容读取的单一导出启动链。

- [ ] **Step 1: 写失败测试**

验证旧工具不再披露、旧条件 PUT 不可达、旧步骤不可达；创建确认仍只创建任务，配置项选择与筛选启动确认仍能冻结当前输入，不重复创建或重复启动；数据浏览共用 `ConditionForm` 组件及条件能力仍存在。

- [ ] **Step 2: 逐方法运行并确认 RED**

```bash
mvn -o -Dtest=ExportStartFormTest#legacyConditionStepAndSetConditionsAreNotDisclosed test
npm test -- tests/export-filter-launch-dialog.spec.ts -t "does not call legacy condition endpoint"
```

- [ ] **Step 3: 删除旧链和死状态**

先沿生产引用图移除所有导出旧消费者对 `ConditionsForm` 的依赖（包括 run/resume、SpToolCallingManager 和旧草案投影），确认无生产引用后再删除该类；不得删除数据浏览共用的前端 `ConditionForm` 或其条件能力。Task 3 新启动与 Task 4/5 新读链均已接通后，才在同批删除 `TaskItem.conditionJson`、条件 PUT、`QUERY_COND` 和 V5 列，禁止兼容委托、旧字段双读或静默全量回退。

- [ ] **Step 4: 逐方法 GREEN、编译/typecheck 及门禁**

重复上述命令，执行 `mvn -o -DskipTests compile`、`npm run typecheck` 和 standards 检查。

- [ ] **Step 5: 完成本批主控代码复核和 DeepSeek 真实复测后提交并推送**

```bash
git commit -m "refactor: remove legacy export condition workflow"
git push origin HEAD:main
```

## Self-Review

- 固定少数字段、公共定义、动态选项：Task 1/5。
- 配置项始终确认、AI 预选可改、默认选择：Task 4/5。
- 筛选启动合并卡、AI 预填可改：Task 4/5。
- 不存数据库、Redis 草案/冻结/作业输入：Task 2/3。
- 三个指定场景、失败恢复、幂等和取消：Task 3-6。
- 删除旧逻辑且无兼容：Task 3/6。
- 本计划未执行任何生产修改、服务或测试；真实复测按单独测试方案执行。
