# AI 导出提示词与编辑确认框整改实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让自然语言导出请求可靠进入现有双卡流程、启动成功后不再自动查询作业，并用项目对话框替换浏览器原生编辑确认框。

**Architecture:** 导出整改只调整系统提示、工具描述和 KB 使用边界，不改变工具注册、参数解析、状态机或宿主流程。编辑确认复用项目现有 Element Plus `ElMessageBox.confirm`，保留原覆盖保护语义。

**Tech Stack:** Java 字符串常量与注解、YAML、Vue 3、TypeScript、Element Plus、Vitest。

**Spec:** 用户在当前会话明确批准“提示词/工具描述整改”和“编辑确认框修改”；不处理任务复用、停止日志或架构审查项。

## Global Constraints

- 仅 Read + Edit 精确修改；禁止脚本、正则替换、replace_all、codemod、IDEA apply_patch。
- 后端仅提交前 IDEA Reformat；前端禁止 IDEA 格式化。
- 每次测试只能一个方法或一个 `it`，禁止整类、整 spec、批量和循环。
- 不新增关键词意图识别、工具、卡片、依赖、API 或第二套状态机。
- 每片均须功能逻辑变化清单、独立 DeepSeek 复审和 K3 终审。

## Review Focus

- “导出税则和税区配置”与“导出0021税则和税区配置”应直接进入现有创建确认及双卡流程。
- 作业启动成功后直接收尾，不自动查询、轮询或等待终态。
- 简称和条件识别失败只能影响预选/预填，不得成为不创建任务的理由。
- 空输入编辑不弹框；非空输入取消保留原文，确认才回填并聚焦。
- 对话框取消、关闭和 Esc 不得产生未处理异常或误覆盖。

---

### Task 1: 导出提示词与工具描述

**Files:**
- Modify: `backend/src/main/resources/ai/tools.yaml`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PromptRulePacks.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/kb/KbPromptSection.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/kb/KbTools.java`

**Interfaces:** 保持所有工具名、参数、返回、注册和披露条件不变；仅改变模型可见文案。

- [x] **Step 1:** 固定精确文案：导出/筛选/下载配置动作直接 create_task；简称或多配置不先澄清；创建前的只读查询边界一致；启动成功立即收尾；check_job_status 仅用户询问进度或排查时使用。
- [x] **Step 2:** 逐文件同步主提示、能力规则、YAML、KB 段和 Java 描述，消除“创建前禁止查”与“编码未知先查”的冲突。
- [x] **Step 3:** 后端 test-compile；不运行业务逻辑测试，因为无执行逻辑变化。（本轮 `test-compile` EXIT=0）
- [ ] **Step 4:** 独立 DeepSeek 与 K3 对全部文案 hunk 复审，确认无逻辑变化后交付。（待独立复审，本轮未提交）
- [ ] **Step 5:** 在最新服务逐个真实验证两个用户例句和启动后不自动查状态。（NOT_RUN：本轮未运行模型/服务）

### Task 2: 编辑确认框

> **本片未实施，另行处理。** 本轮 K3 批准范围仅限导出提示词/工具描述的 6 个后端文件 + 本计划文档；不改前端 `AiPanel.vue`，以下步骤保持未勾选且范围不变。

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts` 或现有编辑消息测试文件（施工前确认精确位置）

**Interfaces:** `editMessage` 可改为异步；空输入直接回填，非空输入经 `ElMessageBox.confirm` 返回布尔决定；沿用 `ai.panel.overwriteConfirm`、`common.action.confirm/cancel`。

- [ ] **Step 1:** 在现有编辑消息用例中增加非空输入确认/取消两个最小断言，分别单 `it` 验证旧实现或桩行为。
- [ ] **Step 2:** 用项目现有 `ElMessageBox.confirm` 替换 `window.confirm`，安全取消优先，异常可观测且不得误覆盖；更新旧注释。
- [ ] **Step 3:** 分别单跑确认和取消用例，再运行 typecheck、lint、build。
- [ ] **Step 4:** 独立 DeepSeek 与 K3 逐 hunk 审查后交付，并在浏览器验证空输入、确认、取消和 Esc。
