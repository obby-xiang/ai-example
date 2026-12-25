# 导入选择卡卡内标题修正 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox (`- [ ]`) syntax.

**Goal:** 导入选择卡内显示“选择要导入的配置项”，与导出“选择要导出的配置项”对齐；卡头和选择组件不变。

**Architecture:** 仅将 ImportDefinitionSelectionForm.TITLE 从“选择配置项”改为“选择要导入的配置项”。现有 formBodyTitle 因它与卡头“选择配置项”不同而显示卡内 fullTitle，无需新增渲染逻辑。

**Tech Stack:** Java、Vue、JUnit、Vitest。

**Spec:** 用户 2026-12-25 明确指定卡内文案“选择要导入的配置项”。

## Global Constraints

- 只改 ImportDefinitionSelectionForm.java、ImportDefinitionSelectionFormTest.java、frontend/tests/ai-import-flow.spec.ts 和最新 AI 用例文档。
- 不改卡头、FormRenderer、DefSelector、选择逻辑或其他导入导出流程。
- TDD：先改断言取得 RED，再改生产常量取得 GREEN；测试与提交由 DeepSeek 执行。

## Task 1: 卡内标题修正

- [ ] 只将后端 title 断言改为“选择要导入的配置项”并新增前端卡内 `gf-full-title` 精确断言；前端选择表单夹具在此阶段保留旧 title，确保它能暴露当前生产缺失。更新最新 AI 用例文档，记录真实浏览器 NOT_RUN。
- [ ] 在未改生产常量时运行后端 ImportDefinitionSelectionFormTest 与前端 ai-import-flow 相关场景，确认因卡内无目标标题而 RED；若前端整文件有既有失败，保留 BASE 对照。
- [ ] 修改 ImportDefinitionSelectionForm.TITLE，并在生产常量修正后同步前端夹具 title，重跑相同测试取得 GREEN；不改其他生产代码。
- [ ] 重跑相同测试取得目标 GREEN，执行后端 compile、前端 typecheck/build/lint；真实浏览器由后续验收执行。
- [ ] 独立 DeepSeek 审查、新 K3.1 Pro 终审通过后，在 main 执行真实 IDEA Reformat、standards/pre-commit，提交推送并做批准范围回归。
