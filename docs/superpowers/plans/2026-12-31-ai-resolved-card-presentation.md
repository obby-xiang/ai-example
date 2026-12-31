# 已决卡提示与交互统一实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 用共享展示规则统一所有已决确认卡、表单卡和自动工具结果，去掉卡内解释性提示并保留正确业务结构与权威数据。

**Architecture:** 复用现有只读/未决判据，在共享组件和专用卡中按状态移除提示渲染，不新增状态机或 CSS 掩盖。已受理 unknown 使用中性状态表达；可编辑失败保持原操作。

**Tech Stack:** Vue 3、TypeScript、Pinia、Vitest、Playwright。

**Spec:** `docs/superpowers/specs/2026-12-31-ai-resolved-card-presentation-design.md`

## Global Constraints

- 只改前端展示、必要本地草稿恢复与测试，不改前两批导入/导出数据边界、后端 API 或工作区对账。
- 已决卡不出现原因/结果/影响/错误/技术提示；结构、已受理值和状态标签保留，操作按钮移除。
- 未受理可编辑失败保留错误提示和操作；浏览器未决 unknown 不按已决处理。
- 取消/拒绝/停止不展示未提交数据；已受理失败保留快照；自动工具真实业务结果保留。
- 覆盖 create_task、GF、start_export、start_precheck、start_review、excel_edit/excel_replace/excel_history 与共享自动工具，不按文案匹配。
- 生产与对应测试同批提交；真实结果文档另做小提交，避免大 diff。

## Review Focus

- failed/blocked/PRECHECK_FAILED 已决与可编辑失败的差别：前者无提示，后者可重试；由 Task 1 状态矩阵覆盖。
- 取消/停止/刷新后未提交值不得冒充权威快照；由 Task 1 store/组件测试覆盖。
- unknown 必须三分支：accepted 交互卡中性“结果未知”，浏览器 unknown 无标签可操作，普通自动工具 unknown 无标签但保留真实输出；由 Task 1 三态及负例测试覆盖。
- Excel 三类确认卡与自动工具真实结果不得丢失；待决 Excel 保留 impact，已决移除 impact 及提示；由 Task 1 渲染测试覆盖。
- 各卡实时与历史/刷新必须使用同断言投影，连续多卡不得互相清空提交值；由 Task 1 历史投影测试覆盖。

---

### Task 1: 共享已决展示与专用卡适配

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`、`frontend/src/utils/blocks.ts`、`frontend/src/utils/parts.ts`、`frontend/src/components/AiPanel/cardPresentation.ts` 及实际共享状态/展示位置
- Modify: `ImportPrepareCard.vue`、`StartReviewCard.vue`、`FormRenderer.vue`、`ExportFilterLaunchDialog.vue` 仅已决提示所需位置
- Modify: `frontend/src/stores/ai.ts` 仅未提交值清理/权威恢复所需位置
- Modify: `frontend/src/locales/zh-CN.json`、`frontend/src/locales/en-US.json` 仅 accepted-unknown 中性标签
- Test: 现有 card/status、ai-panel-parts-render、ai-panel-excel-confirm-card、ai-import-flow、accepted-failure-projection、submitted-values-contract、export-filter-ai-panel 等相关测试

**Interfaces:**
- Consumes: 现有 `isReadOnlyCard`、browser unknown、requiresAction、submittedValues/preflight 快照。
- Produces: 共享已决提示判据与中性 accepted-unknown 展示；各卡一致的结构/按钮/数据表现。

- [ ] 先写状态矩阵失败测试：所有卡型的 approved/rejected/cancelled/failed/blocked/expired/mismatch 均不出现原因/影响/错误提示，结构与状态保留；`start_review failed + 无 decision` 及 GF/导入/导出未受理可编辑失败仍显示错误和操作。
- [ ] 运行测试确认当前仍有 ro-reason、GF/导入/复核原因及 consequence 后，直接复用 `isReadOnlyCard` 的受理语义移除渲染，专用卡使用同一判据或由宿主停止传入提示，不按组件 readonly/终态/文案一刀切。
- [ ] 覆盖 unknown 三分支：accepted 交互卡中性“结果未知”；browser unknown 无标签且保留操作；普通自动工具 unknown 无标签且保留真实输出。不得移除全局 unknown 抑制或新增恢复机制。
- [ ] 覆盖取消/停止/刷新未提交值清理、已受理失败快照、各卡实时与历史/刷新同断言和连续多卡；Excel 三类卡待决保留 impact、已决移除 impact 且保留工作簿/工作表/Range/action，自动工具仅去除重复错误行并保留 `tool-output-text`。
- [ ] 运行全部相关定向前端测试与 typecheck，保存 RED/GREEN 日志。

### Task 2: 独立审查、真实回归与提交

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Modify: `docs/delivery/development-standards-review.json`
- Evidence: `<EVIDENCE>/`

- [ ] 独立 DeepSeek 七域审查和 K3.1 Pro 终审后，执行真实模型 + Chromium 的复核、导入、导出及可编辑失败场景，核对卡面、操作、提交值、刷新和日志。
- [ ] 完成 typecheck、必要构建、规范门禁、pre-commit 和独立提交推送；真实结果文档另做小提交。
- [ ] 如实记录未覆盖场景，清理服务与 worktree，不把 fixture 或单测外推为全场景通过。
