# AI Excel 四工具 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `excel-editor` 页面接入 `excel_navigate`、`excel_history`、`excel_find`、`excel_replace` 四个 AI 工具。

**Architecture:** 后端只负责 Schema、D0 上下文、披露与完整结果守卫；实际 Workbook 操作在浏览器执行。前端复用当前任务条目、`switchTo`、SpreadGrid 值读写和现有前端工具挂起，替换/历史使用本地预览确认与 before/after，不新增后端帧、存储或第二套工作簿状态。

**Tech Stack:** Java 21、Spring AI、Vue 3、TypeScript、Spread.Sheets 17.1.5、Vitest、Maven。

**Spec:** `docs/superpowers/specs/2026-12-22-ai-excel-four-tools-design.md`

## Global Constraints

- 四个工具仅在 `excel-editor` 披露和执行；其他页面不披露、直接调用拒绝、卸载失效。
- 不允许 `expectedContentVersion`、跨 Workbook 读写、正则查找、公式/结构写入或其他工具。
- `workbookId=<taskId>:<defCode>`；D0 键固定为 `extra.workbookId` 和 `extra.workbooks: Array<{workbookId,defCode,name}>`，前后端白名单同步。
- `workbookInstanceId` 是每次挂载的 Workbook 随机 ID，不复用 worksheet 级 ID；版本和代次只从当前适配器读取。
- 匹配值、坐标、数量、空结果、旧值、before/after 不得进入模型结果、日志或持久化状态。
- replace 仅当前活动注册数据 sheet 的既有非空记录，替换前后逐记录非空；Range 使用不含表头的数据行 0 基坐标。
- 每一步历史对应一个已确认 AI 编辑计划；UNDO 核对 after，REDO 核对 before，禁止全局 undoManager/fromJSON 代替。
- 本地预览确认复用现有前端工具挂起和 `frontend_tool_result`；不新增 SSE 帧、Redis 键、数据库表或依赖。
- 所有后端/前端模型文案以 `<evidence-dir>/PLAN-REVIEW.md` 第3-5节定稿为准，不得自行改写。

## Review Focus

- 错误 workbookId、旧实例或路由代次变化：拒绝且不得加载/修改其他 Workbook（Task 2-4）。
- Range 越界、表头偏移或替换产生全空记录：整组拒绝（Task 3）。
- 查找无匹配或大量匹配：只本地显示，模型仅得 `completed + localQueryId`（Task 3）。
- 取消/超时/停止/重复确认/迟到续体及部分真实落笔：不得假成功，部分落笔返回 `partially_applied`（Task 3）。
- 历史方向、步数不足、撤销后新编辑及部分引擎失败：整组预检，真实 `appliedSteps`，不得返回 `undone/redone`（Task 4）。

---

### Task 1: 四工具 Schema、D0 上下文与完整结果守卫

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/ContextBuilder.java`
- Create: `backend/src/main/java/com/example/configmgr/ai/excel/ExcelToolGuard.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/excel/ExcelToolGuardTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolDefinitionConvergenceTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tools/ToolRegistryDisclosureTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ContextBuilderTest.java`

**Interfaces:**
- Produces: 四个 FRONTEND 哨兵工具，`page:excel-editor` 披露；Range/查找 record 仅含规格字段。
- Produces: `extra.workbookId/workbooks` 两个 D0 键及 `ExcelToolGuard implements FrontendToolGuard`。

- [ ] **Step 1: 写失败测试**
  - 对四个 @Tool/@ToolParam 定稿全文、required/default、Range 和结果 JSON 白名单做精确断言。
  - `expectedContentVersion` 不在 Schema 且原文传入被拒绝；非法 action/steps/range/枚举和任何 D3/D4 字段被拒绝。
  - navigate/find/replace/history 的全部规格 status 组合及未知字段均覆盖；D0 当前 ID 和完整任务条目列表进入模型载荷。
- [ ] **Step 2: 运行 RED**
  - `mvn -o -s maven-settings.xml -Dtest=ExcelToolGuardTest,ToolDefinitionConvergenceTest,ToolRegistryDisclosureTest,ContextBuilderTest test`
- [ ] **Step 3: 实现**
  - `AiToolNames.ALL` 同步；`AiTools` 使用定稿 description 和 FRONTEND_STUB；navigate/find 标 READ，replace/history 标 WRITE。
  - `ContextBuilder` 增加页面与 D0 白名单；守卫按工具名/status 精确校验完整 JSON，不新增结果字段。
- [ ] **Step 4: 运行 GREEN 与编译**
  - 上述测试通过；`mvn -o -s maven-settings.xml -DskipTests compile`。
- [ ] **Step 5: 保存证据**
  - `<evidence-dir>/task-1/`，含功能逻辑清单和七域。

### Task 2: Workbook 级身份、D0 载荷与跨重挂导航

**Files:**
- Modify: `frontend/src/types/tools.ts`
- Modify: `frontend/src/types/workspace.ts`
- Modify: `frontend/src/stores/workspace.ts`
- Modify: `frontend/src/views/ExcelEditorView.vue`
- Modify: `frontend/src/components/SpreadGrid.vue`
- Modify: `frontend/src/utils/sheet-tools.ts`
- Create: `frontend/src/types/excel-ai.ts`
- Create: `frontend/src/utils/excel-ai-tools.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Test: `frontend/tests/excel-ai-navigation.spec.ts`
- Test: `frontend/tests/sheet-grid-rebuild.spec.ts`
- Test: `frontend/tests/spread-grid-selection.spec.ts`
- Test: `frontend/tests/ai-tool-registry.spec.ts`
- Test: `frontend/tests/sheet-tools-registry.spec.ts`
- Test: `frontend/tests/tool-i18n-coverage.spec.ts`

**Interfaces:**
- Produces: `WorkbookRef/WorkbookContext/Range`、Workbook 级随机 `workbookInstanceId` 和 `registerExcelAiTools(...)`。
- Produces: SpreadGrid 上下文、活动 sheet 切换与 Range 定位窄接口。

- [ ] **Step 1: 写失败测试**
  - D0 列表仅含完整任务条目；Workbook 级 ID 与 worksheet 级 ID 不混用。
  - navigate 跨 `switchTo` 重挂后等待 `whenLoaded()`、完成 sheet/Range 定位并返回新上下文。
  - 错误 ID、sheet/Range、路由代次变化均拒绝；旧执行器/异步续体不能落笔；导航不增加数据 contentVersion。
  - 未实现执行器必须 fail-closed；四工具注册和定稿 i18n 完整。
- [ ] **Step 2: 运行 RED**
  - `npx vitest run tests/excel-ai-navigation.spec.ts tests/sheet-grid-rebuild.spec.ts tests/spread-grid-selection.spec.ts tests/ai-tool-registry.spec.ts tests/sheet-tools-registry.spec.ts tests/tool-i18n-coverage.spec.ts`
- [ ] **Step 3: 实现**
  - `workspace.enterPage/buildContext` 提供 D0 当前 ID 与列表；执行器属于 ExcelEditorView 页面代次。
  - navigate 只接受列表目标并复用 `switchTo(defCode)`；旧 grid 查询、预览、恢复资格和异步续体全部失效。
- [ ] **Step 4: 运行 GREEN、vue-tsc 与生产 eslint**
  - 上述测试通过；`npx vue-tsc --noEmit`。
- [ ] **Step 5: 保存证据**
  - `<evidence-dir>/task-2/`。

### Task 3: 本地查找、替换及完整确认生命周期

**Files:**
- Create: `frontend/src/utils/excel-ai-plans.ts`
- Modify: `frontend/src/utils/excel-ai-tools.ts`
- Modify: `frontend/src/components/SpreadGrid.vue`
- Modify: `frontend/src/utils/sheet-tools.ts`
- Modify: `frontend/src/views/ExcelEditorView.vue`
- Test: `frontend/tests/excel-ai-find-replace.spec.ts`
- Test: `frontend/tests/ai-frontend-tool-abandon-writes.spec.ts`

**Interfaces:**
- Produces: 仅内存的 `LocalQuerySnapshot` 与 `LocalEditPlan`，保存目标身份、Range、before/after 和前后内容版本。
- Produces: 本地预览 Promise 挂起、单次确认、真实 writeCells 结局。

- [ ] **Step 1: 写失败测试**
  - find 全条件与 0 匹配仅返回 `completed + localQueryId`；D3/D4 不进入结果或日志。
  - replace 使用 find 条件 + replacement，允许空 replacement；确认前零写入，确认后再次核对身份/版本/Range/记录。
  - 替换前后记录非空、公式/结构写入拒绝；取消、超时、停止、卸载、切换、重复确认和迟到续体均不落笔。
  - writeCells 部分落笔返回 `partially_applied` 并保留恢复现场，不得返回 succeeded/rejected。
- [ ] **Step 2: 运行 RED**
  - `npx vitest run tests/excel-ai-find-replace.spec.ts tests/ai-frontend-tool-abandon-writes.spec.ts`
- [ ] **Step 3: 实现**
  - 本地搜索生成快照和预览；快照按实例、loadGeneration、contentVersion、sheet、Range 失效并彻底清理。
  - 确认仅一次；replace 仅当前活动注册数据 sheet，复用 writeCells，读取真实 applied/error 并做后置核对。
- [ ] **Step 4: 运行 GREEN、vue-tsc 与生产 eslint**
  - 上述测试及 Task 2 测试通过。
- [ ] **Step 5: 保存证据**
  - `<evidence-dir>/task-3/`。

### Task 4: 多步 UNDO / REDO 与整体验收

**Files:**
- Modify: `frontend/src/utils/excel-ai-plans.ts`
- Modify: `frontend/src/utils/excel-ai-tools.ts`
- Modify: `frontend/src/views/ExcelEditorView.vue`
- Test: `frontend/tests/excel-ai-history.spec.ts`
- Test: `frontend/tests/excel-ai-tools.spec.ts`

**Interfaces:**
- Produces: `excel_history({action,steps=1}) -> {status,appliedSteps,contentVersion,canUndo,canRedo}`。
- LocalEditPlan 增加 `beforeContentVersion/afterContentVersion` 和真实状态。

- [ ] **Step 1: 写失败测试**
  - UNDO 当前值匹配 after 才恢复 before，REDO 当前值匹配 before 才恢复 after，分别后置核对。
  - 多步整组预检、单次确认、同一同步执行段；步数不足、撤销后新编辑、身份/版本变化在落笔前整组拒绝。
  - 部分引擎失败返回 rejected 与真实 appliedSteps，不得返回 undone/redone；结果无 before/after/坐标/旧值。
- [ ] **Step 2: 运行 RED**
  - `npx vitest run tests/excel-ai-history.spec.ts tests/excel-ai-tools.spec.ts`
- [ ] **Step 3: 实现**
  - UNDO 逆序、REDO 正序；确认后复核 lifetime/实例/版本，逐步 writeCells 和后置核对。
  - appliedSteps 仅统计逆操作和核对均成功的计划；Workbook 切换/销毁清除恢复资格和敏感快照。
- [ ] **Step 4: 运行四工具全部相关检查**
  - 前端 Task 2-4 测试、`npx vue-tsc --noEmit`、生产 eslint；后端 Task 1 测试与 compile。
- [ ] **Step 5: 整批报告**
  - `<evidence-dir>/IMPLEMENTATION.md`、diff/stat、功能逻辑清单、七域和 NOT_RUN，送独立 DeepSeek 与 K3 审查。

## 确认交互纠偏（CONFIRM-CARD）

Task1 增加两个写工具 DANGER+FRONTEND、D0/D2 预检与批准后 CONFIRM+APPROVED→FRONTEND+PENDING 原子交接（清旧 ai:req、禁止 FRONTEND_STUB）；Task3/4 删除 host.confirm/ElMessageBox/ExcelPreviewRequest 与本地预览确认，批准后直接执行既有计划矩阵、非空记录、版本/实例复核、部分落笔与恢复现场；AiPanel 复用现有确认卡拒绝/批准按钮展示 D0/D2。
