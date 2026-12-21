# AI 导入/创建卡最小修复交付摘要（2026-12-21）

## 范围

按 `K31-FINAL.md`（K3.1 Pro 终审 CHANGES_REQUIRED，§2 阻断项）与 `K31-REREVIEW.md`（APPROVED），仅提交 5 个生产文件、5 个测试文件、v4 审查记录与本交付摘要，不夹带上传卡 demo 或正式样式改造。已集成 `origin/main` 的 `7183b403`（导出筛选英文兜底、EXPORT 续接英文冠词）与 `8bd72287`（AI 导入导出提示词与工具描述契约），保留其全部提示词与导出文案改动。

- 生产：`backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`、`frontend/src/components/AiPanel/AiPanel.vue`、`frontend/src/components/AiPanel/ImportPrepareCard.vue`、`frontend/src/locales/zh-CN.json`、`frontend/src/locales/en-US.json`
- 测试：`backend/src/test/java/com/example/configmgr/ai/gate/ToolPreflightImportCreateTest.java`、`frontend/tests/ai-import-flow.spec.ts`、`frontend/tests/ai-panel-create-task-card.spec.ts`、`frontend/tests/i18n-bootstrap.spec.ts`、`frontend/tests/import-prepare-card.spec.ts`
- 同批：`docs/delivery/development-standards-review.json` v4 记录、本交付摘要。

## 功能逻辑变化

1. **创建任务确认卡任务类型单行**：`create_task` 合并预检 target 前先识别工具参数已有 `type`/`taskType`/`task` 行，存在时跳过 target 的重复 `type` 行；以工具 `taskType` 为权威保留 EXPORT/IMPORT 本地化值，其它参数行与其它工具卡片不变。
2. **IMPORT 创建卡摘要与后果文案**：后端 IMPORT 的 `conditionSummary` 返回 `null`；IMPORT 新建空配置、或续接当前 items 为空且本次省略/空 `defCodes` 且未明确清空时 `configSummary` 返回 `null`，真实候选与明确清空 `（空）`/`(empty)` 保留，EXPORT 不变。前端仅对 `create_task` IMPORT 隐藏条件行与精确等于完整/带 `当前：`/`Current: ` 前缀占位的配置摘要，真实候选与明确清空摘要保留；仅 EXPORT 保留创建后果句，删除中英文 `ai.hitl.createTaskConsequence.IMPORT` 无用 key，未新增文案。
3. **准备配置卡单配置 ZIP**：移除模式切换的 `isMultiDef` 条件，单配置可选择 EXCEL 或 ZIP（均仅单文件）；多配置 EXCEL 可多选、ZIP 单文件不变。前端无解压或 ZIP 内容匹配，后端上传/ZIP 校验未改。

## 验证与边界

- TDD 与逐文件定向验证：`ToolPreflightImportCreateTest` 16/16；`ai-import-flow.spec.ts` 4/4；`import-prepare-card.spec.ts` 27/27；`ai-panel-create-task-card.spec.ts` 8 passed / 2 failed（2 条为未改动的既有基线卡头标题断言，已在 RED 阶段复现并如实记录）。
- 前端 `vue-tsc --noEmit`、定向 ESLint、`npm run build` 通过；后端 `test-compile`、`checkstyle:check`（0 violations）、`pmd:check` BUILD SUCCESS。
- 干净 archive 重跑结果、提交与推送实际输出、IDEA Reformat 边界及 NOT_RUN 详见仓外交付报告 `DELIVERY.md`；未将未运行的全量测试、真实服务/模型/浏览器/ZIP 上传写成通过。
