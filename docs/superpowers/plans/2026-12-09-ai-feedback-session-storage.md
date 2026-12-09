# AI Feedback Session Storage Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在同一页签刷新时无闪烁地恢复 AI 消息赞/踩状态。

**Architecture:** 在现有评价工具模块中提供按租户、用户、会话隔离的 `sessionStorage` 读写；`AiPanel.vue` 的评价 Map 继续作为唯一覆盖层，在身份/会话确定时恢复缓存，点击与失败回滚时同步缓存。Redis 历史回读保持不变。

**Tech Stack:** Vue 3、TypeScript、Vitest、浏览器 `sessionStorage`。

**Spec:** `docs/superpowers/specs/2026-12-09-ai-feedback-session-storage-design.md`

## Global Constraints

- 只修改前端评价相关代码、对应用例和本设计/计划文档。
- 代码修改只能使用 Read + Edit 精确替换；禁止脚本、正则批量修改和 IDEA 格式化前端。
- 每次只能运行一个 `it/test`；禁止整文件、整类、循环或全量测试。
- 上报失败静默恢复点击前状态，不展示评价失败提示。

## Review Focus

- 同页签刷新在历史返回前恢复选中态：由缓存恢复用例覆盖。
- 不同身份或会话的相同消息展示 ID 不串评价：由缓存键隔离断言覆盖。
- 取消评价的 `0` 刷新后不回跳：由缓存恢复用例覆盖。
- 上报失败不能残留未保存的评价或错误提示：更新既有失败用例并单独运行。
- 缓存无效或不可用不得影响对话：由评价工具的最小解析与异常保护保证。

---

### Task 1: 评价状态页签缓存

**Files:**
- Modify: `frontend/src/utils/feedback.ts`
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/stores/ai.ts`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts`

**Interfaces:**
- Produces: 按当前身份和会话读写 `1 | -1 | 0` 评价 Map 的工具；面板继续使用 `feedbackMessageId(message)` 作为消息键。

- [ ] **Step 1: 写一个刷新缓存恢复用例**

在 `ai-panel-parts-render.spec.ts` 新增一个具名 `it`：同一身份和会话先点击赞并卸载面板，再模拟历史尚未返回的消息挂载，断言赞立即选中；切换会话后断言不继承；取消评价的 `0` 在重新挂载后不恢复旧赞。

- [ ] **Step 2: 单独运行新用例并确认先失败**

Run: `npm test -- tests/ai-panel-parts-render.spec.ts -t "<新用例完整名称>"`
Expected: 新用例因刷新后没有缓存恢复而 FAIL。

- [ ] **Step 3: 实现最小缓存读写并接入评价 Map**

在 `feedback.ts` 提供类型安全的单会话读写，键包含 tenantId、userId、sessionId；无效 JSON、非法评分及存储异常只降级为内存态。`AiPanel.vue` 在现有身份/会话 watch 中改为加载目标缓存并启用 immediate，点击和失败回滚后写缓存。删除失败提示调用及不再使用的国际化文案，刷新相关注释和 store 中“面板给提示”的旧描述。

- [ ] **Step 4: 单独运行新用例并确认通过**

Run: `npm test -- tests/ai-panel-parts-render.spec.ts -t "<新用例完整名称>"`
Expected: PASS。

- [ ] **Step 5: 更新并单独运行失败回滚用例**

将 `T3（L-80）` 用例改为断言失败回滚、缓存不残留且没有评价失败提示。
Run: `npm test -- tests/ai-panel-parts-render.spec.ts -t "T3（L-80）"`
Expected: PASS。

- [ ] **Step 6: 构建与审查**

Run: `npm run build`
Expected: PASS。随后由独立 DeepSeek 和 K3.1 Pro 依次审查当前实际 diff，重点核对功能逻辑变化清单；双审通过后使用中文提交信息提交并推送。
