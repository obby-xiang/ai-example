# AI Composer, Card and Session Expiry Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 统一输入覆盖与新建草稿行为，停止后保留卡片布局和草稿，并对过期会话提供无丢失的发送保护。

**Architecture:** 前端复用现有 composer 镜像、表单段和 `ElMessageBox`；未提交展示值独立于提交值。会话过期由后端只读状态和 `/chat` 过期响应提供事实，前端只保存展示状态，不建立第二套状态机。

**Tech Stack:** Vue 3、TypeScript、Pinia、Element Plus、Vitest。

**Spec:** `docs/superpowers/specs/2026-12-08-ai-composer-card-expiry-design.md`

## Global Constraints

- 所有生产修改使用 Read + Edit 精确替换，禁止脚本、正则批量替换和 IDEA 前端格式化。
- 每个测试一次只运行一个 `it/test`，先 RED 后 GREEN；禁止整 spec、多方法或循环运行。
- 不自动重发、不高频轮询、不用历史为空推断过期、不把网络/Redis异常归为过期。
- 真实浏览器/E2E 若未运行必须标记 NOT_RUN。

## Review Focus

- 覆盖弹窗取消后原输入不变；Task 1 增加取消单点。
- 新建会话发号失败仍保留草稿；Task 1 增加失败单点。
- 未提交停止的选择卡保持表格且不默认全选；Task 2 更新旧断言并增加停止单点。
- 发送检查与 `/chat` 之间过期不得产生乐观消息或清草稿；Task 3 增加响应兜底单点。
- 状态检查网络失败不得显示过期；Task 3 增加 UNKNOWN 单点。

### Task 1: Composer 覆盖与新建草稿

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts` 或现有 composer 专项测试

**Interfaces:**
- Produces: `confirmComposerOverwrite(nextText: string): Promise<boolean>`；新建草稿复用现有 `setComposerDraft` 和首次发号继承。

- [ ] 写快捷消息覆盖已有输入、同文不弹、取消保留原文、新建成功/失败保留草稿的单点并分别观察 RED。
- [ ] 实现统一 guard，`fillPreset`/`editMessage` 接入；新建与覆盖确认统一 `ElMessageBox.confirm`。
- [ ] 修改 `resetSession`，在 `adoptFreshSession()` 后立即恢复草稿再 `ensureSession()`。
- [ ] 分别运行上述单点观察 GREEN，并执行 typecheck/lint/build。

### Task 2: 停止后的卡片与未提交展示值

**Files:**
- Modify: `frontend/src/types/ai.ts`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/components/AiPanel/FormRenderer.vue`
- Test: `frontend/tests/form-renderer-definition-selection.spec.ts`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts`

**Interfaces:**
- Produces: 未提交展示草稿字段及提交/取消意图区分；只读选择卡始终以 `DefSelector` 展示。

- [ ] 先修改旧“无快照只读=复选框”断言并增加停止、显式取消、队列取消、取消未知、筛选草稿单点，分别观察 RED。
- [ ] 保存未提交展示草稿，取消先取值再清存储；提交入口同步本次 values；取消未知不得写 submittedValues。
- [ ] 只读选择字段始终走 `DefSelector`，快照缺失由 options 派生；无草稿显式空选择；筛选卡回退 exportFilterDraft。
- [ ] 分别运行修改单点观察 GREEN，并执行 typecheck/lint/build。

### Task 3: 会话过期前端交互

**Files:**
- Modify: `frontend/src/api/ai.ts`
- Modify: `frontend/src/types/api.ts`
- Modify: `frontend/src/stores/ai.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Test: 现有 session/send/recovery 专项测试

**Interfaces:**
- Consumes: `GET /api/ai/session/{sessionId}/status` 返回 `ALIVE | EXPIRED | PURGED`，异常为 UNKNOWN；`/chat` 可返回 `SESSION_EXPIRED`。
- Produces: 面板过期提示、发送前检查、统一新建弹窗；不自动重发。

- [ ] 写打开/回前台过期提示、发送前过期不清输入、响应竞态过期、UNKNOWN 不误报、新建不自动发送单点并观察 RED。
- [ ] 接入只读状态 API，在打开/刷新/pageshow/重连检查；发送清空输入和乐观消息前检查。
- [ ] 增加过期提示与统一弹窗，确认/表单/赞踩继续会话操作复用拦截；新建复用 Task 1 草稿机制。
- [ ] 分别运行新增单点观察 GREEN，并执行 typecheck/lint/build。

### Task 4: 最终复核

- [ ] 核对实际 diff 仅覆盖规格，功能逻辑变化清单与每个 RED/GREEN 日志一致。
- [ ] 独立 DeepSeek 逐 hunk 审查后由 K3.1 Pro 终审；真实浏览器和 E2E 未运行则明确 NOT_RUN。
