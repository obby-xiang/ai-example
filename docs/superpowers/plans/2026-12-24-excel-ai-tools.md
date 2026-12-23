# Excel AI 工具收敛实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox (`- [ ]`) syntax.

**Goal:** 新增 `excel_state` 提供可信结构与少量样本，新增 `excel_edit` 提供普通数据编辑，现有 navigate/find/replace/history 不回退。

**Architecture:** 结构读取仅当前已挂载 SpreadJS，表头使用可信元数据与有界 getSpans；编辑采用真实工作表坐标、影子预检和统一确认卡，历史按计划保存 before/after。最终设计与审查：`<logic-items>/excel-ai-tools/DESIGN-FINAL.md`、`K31-DESIGN-FINAL-REVIEW.md`。

**Tech Stack:** TypeScript、Vue 3、SpreadJS、Java 21、Spring AI、Playwright。

## Global Constraints

- 仅 `page:excel-editor` 披露，其他流程、工具和业务逻辑不变。
- 不支持公式编辑、插删列、合并拆分、样式、排序、筛选、图表、数字格式或整表输出。
- `excel_state` 只返回合法数据 sheet、可信表头与有界样本；无法解析返回 UNRESOLVED，不猜列名。
- `excel_edit` 使用独立 `ExcelWorksheetRange` 真实 0 基坐标，不复用现有不含表头的 `ExcelRange`。
- 所有写操作 DANGER/FRONTEND 确认链，影子状态顺序预检，部分落笔真实 after，禁止全局 undoManager。
- 生产修改只用内置 Read+Edit/Write，禁止脚本/codemod、CU、新依赖、--no-verify、强推和其他分支。
- 每批 TDD、独立 DeepSeek + 新 K3、IDEA Reformat/规范指纹/pre-commit、推送 main、精确归档。

## Review Focus

- 多行表头、跨行/跨列/同时合并、空锚点、UNRESOLVED、隐藏辅助表。
- 样本 0/1/10/20 行与超限、总单元格/文本/结果大小上限、真实坐标不混用。
- SET_VALUES/CLEAR_VALUES/INSERT_ROWS/DELETE_ROWS/PAD/UPPER/LOWER/FILL_DOWN/COPY_RANGE 的边界与组合。
- 多操作预检、部分落笔、合并相交拒绝、stale、批准/拒绝、刷新恢复、UNDO/REDO。

---

### Task 1: `excel_state` 结构与少量样本

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Create: `frontend/src/utils/excel-state.ts`
- Modify: `frontend/src/types/excel-ai.ts`
- Modify: `frontend/src/utils/excel-ai-tools.ts`
- Modify: `frontend/src/components/SpreadGrid.vue`
- Test: 新增 `excel-state.spec.ts` 与工具披露测试

**Interfaces:**
- Consumes: 当前 Workbook、注册 sheet、可信表头元数据、SpreadJS getSpans、真实 Range 块读取。
- Produces: `excel_state` 的结构、headerPath、mergedRegions、dataStartRow、sample；供 `excel_edit` 列名映射与坐标使用。

- [ ] **Step 1: 写失败测试**
  覆盖单行/多行表头、合并形状、空锚点、UNRESOLVED、隐藏辅助表、样本与输出上限、真实坐标和 VALUE/TEXT/FORMULA 只读。

- [ ] **Step 2: 运行测试确认 RED**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=<披露测试> test`；`cd frontend && yarn test tests/excel-state.spec.ts`

- [ ] **Step 3: 实现结构读取与样本**
  只读当前已挂载实例；可信表头元数据、getSpans、headerPath、合并区域、合法 sheet 过滤、有界样本与真实坐标独立类型。不得整表物化。

- [ ] **Step 4: 运行测试确认 GREEN**
  Run: 同 Step 2，并执行后端 compile/Checkstyle/PMD 与前端 build。

- [ ] **Step 5: 审查提交**
  七域自检、独立 DeepSeek、新 K3、IDEA Reformat/规范指纹/pre-commit、中文提交 `增加Excel结构与列名样本读取工具`、推送 main、精确归档。

### Task 2: `excel_edit` 普通数据编辑与历史

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/AiToolNames.java`
- Create: `frontend/src/utils/excel-edit.ts`
- Modify: `frontend/src/types/excel-ai.ts`
- Modify: `frontend/src/utils/excel-ai-tools.ts`
- Modify: `frontend/src/utils/excel-ai-plans.ts`
- Modify: `frontend/src/components/SpreadGrid.vue`
- Test: 新增 `excel-edit.spec.ts` 与历史/确认卡测试

**Interfaces:**
- Consumes: `ExcelWorksheetRange`、当前实例、影子状态、现有 DANGER/FRONTEND 确认链和编辑计划。
- Produces: SET_VALUES/CLEAR_VALUES/INSERT_ROWS/DELETE_ROWS/PAD/UPPER/LOWER/FILL_DOWN/COPY_RANGE 的真实 after 与通用历史恢复。

- [ ] **Step 1: 写失败测试**
  覆盖普通值/公式拒绝、插行默认追加与指定位置、删行、PAD/UPPER/LOWER/FILL_DOWN/COPY_RANGE、影子预检、部分落笔、合并相交拒绝、stale、批准/拒绝、UNDO/REDO。

- [ ] **Step 2: 运行测试确认 RED**
  Run: `cd backend && mvn -o -s maven-settings.xml -Dtest=<披露测试> test`；`cd frontend && yarn test tests/excel-edit.spec.ts`

- [ ] **Step 3: 实现编辑与历史快照**
  顺序影子预检后统一确认执行；真实 Range、普通值、合并相交拒绝、真实 after 与有界行结构快照；partially_applied 不伪装失败，UNDO/REDO 按计划匹配 before/after。

- [ ] **Step 4: 运行测试确认 GREEN**
  Run: 同 Step 2，并执行后端 compile/Checkstyle/PMD 与前端 build。

- [ ] **Step 5: 审查提交**
  独立 DeepSeek + 新 K3、IDEA Reformat/规范指纹/pre-commit、中文提交 `增加Excel普通数据编辑与历史恢复`、推送 main、精确归档。

### Task 3: 真实验收与测试文档

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Create: 仓外真实验收报告与日志

- [ ] **Step 1: 更新最新测试用例**
  覆盖表头/合并/少量样本、各 edit action、组合操作、确认/拒绝/刷新/历史，旧文档不改。

- [ ] **Step 2: 真实 SpreadJS/浏览器验收**
  验证列名映射、样本上限、普通编辑、追加、PAD、大小写、自动填充、COPY_RANGE、确认/拒绝、刷新与 UNDO/REDO；检查无其他页面工具披露。

- [ ] **Step 3: 全链路审查与精确归档**
  DeepSeek 全 diff 七域审查 → 新 K3 终审 → DeepSeek 中文提交 main 并推送 → 精确归档相关测试；全部 NOT_RUN 单独登记。
