# 上传卡缺失提示展示窗口修正 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox (`- [ ]`) syntax.

**Goal:** 上传中及对账窗口不再把正常过渡状态误报为“以下配置项尚未上传文件”，终态缺失和真实错误继续显示。

**Architecture:** 只在 `ImportPrepareCard.activeErrorKey` 的 `errorMissingDefCodes` 分支增加 `!validation.uploading && busy !== 'upload'` 展示抑制；不改上传、reconcile、校验、提交或状态机。

**Spec:** `<LOGIC_ITEMS>/conversation-flow-simplification/UI-RECOVERY-ANALYSIS.md` §1，以及真实采样 `<LOGIC_ITEMS>/review-refresh-loss/state/upload-card-obs.json`。

## Global Constraints

- 仅改 `ImportPrepareCard.vue`、既有 `import-prepare-card.spec.ts`、最新 AI 用例文档。
- 初始缺失、终态缺失、真实失败、409、未匹配、超限、模式错误、非法文件和预检失败行为不变。
- TDD：先证明当前上传中出现误报，再最小修复；真实浏览器先验收再做代码审查，返修重测。
- 验收结束必须关闭本任务启动的服务和后台命令。

## Task 1: 上传中误报展示抑制

- [ ] 在 `import-prepare-card.spec.ts` 增加：上传中不显示 errorMissingDefCodes；真实 400 失败仍显示真实上传错误；reconcile 后仍缺项继续显示；多配置双 deferred 场景覆盖 `UPLOADED + busy='upload'` 的“成功响应后、reconcile 完成前”窗口也不显示缺失提示，busy 释放后若仍缺项则恢复显示缺失编码且提交保持禁用；多文件/既有校验对照不回归。先运行新断言取得 RED。
- [ ] 在 `activeErrorKey` 的 missing 分支加 `&& !validation.value.uploading && busy.value !== 'upload'`，不改其他条件或注释之外内容。
- [ ] 重跑新断言与既有 ImportPrepareCard 测试，执行前端 typecheck/build/lint 和后端 compile（后端未改时记录范围）。
- [ ] 用真实模型/浏览器完成上传成功、400 失败和终态缺项验证，使用 MutationObserver 记录错误出现次数、真实错误持续性和重挂载；通过后独立 DeepSeek 审查和新 K3.1 Pro 终审。
- [ ] 在 main 完成真实 IDEA Reformat（若有 Java 变更）、standards/pre-commit、提交推送和聚焦回归；关闭全部验收服务与后台进程。
