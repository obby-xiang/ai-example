# AI 任务读取与快照失败处理 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 同操作消除重复任务读取，并对两个目录快照消费类的读取异常统一失败关闭。

**Architecture:** 通过显式参数重载传递同操作只读 Task；快照读取异常直接保留并抛出。其他操作和 fresh inspect 继续独立读取。

**Tech Stack:** Java 21、Spring、JUnit、AssertJ、Maven。

**Spec:** `docs/superpowers/specs/2026-12-29-ai-query-efficiency-design.md`

## Global Constraints

- BASE=`6a71770bf30d32b8408008dc84203b56a73e49f8`，只在 `<WORKTREE>` 施工。
- 不跨请求缓存、不写持久化 extra/ThreadLocal、不改变提示词内容、Z2 或其他独立操作。
- Z6 仅 ExportStartForm 挂起操作复用；通用 prepareExport/inspect 原签名与 fresh inspect 保留。
- D-1 同时覆盖 ToolPreflightService 与 ExportFilterConditionValidator，以及执行/超时/续跑调用面；三个单参方法因 `JobController` 仍消费而保留，不扩改 `JobController`。
- 先失败测试再实现，只跑相关测试，BASE 失败逐项对照；禁止 CU、子agent再派、服务/真实模型/浏览器。

## Review Focus

- Task 详情跨装配阶段传递不得改变语言或提示词；Task 1 测试。
- ResumeService 续跑不得遗漏；Task 1 测试。
- 通用 inspect 与 fresh inspect 不得复用旧 Task；Task 2 测试。
- 两个类的执行/超时/续跑失败路径不得逐码回退；Task 3 测试。
- 装配缺失和配置缺失不得被误改成读取异常；Task 3 测试。

### Task 1: Z4 chat 与续跑任务详情复用

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java`（续跑实际读取与 SYSTEM 重建链）
- Modify: `backend/src/main/java/com/example/configmgr/ai/slot/TaskSlotResolver.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/ContextBuilder.java`
- Test: 相关 `TaskSlotResolverTest.java`, `ContextBuilderTest.java`, `ContextBuilderTaskSlotsTest.java` 及新增同操作查询计数测试

- [ ] **Step 1:** 写 chat 与 ResumeService/RunContextRefresher 续跑同操作仅一次 Task 查询、完整 SYSTEM 重建及 fallback 提示词/槽位不变的失败测试；固定无需读取、成功、任务不存在和读取异常的各自语义。
- [ ] **Step 2:** 运行新测试确认当前重复读取失败。
- [ ] **Step 3:** 通过显式参数/重载贯穿请求装配并传递同一 Task；读取异常在原边界抛出，不转成任务不存在或空 Task，不增加缓存或 extra 字段。
- [ ] **Step 4:** 重跑新增与相关测试，保存日志。

### Task 2: Z6 挂起操作内复用 Task

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Test: `ExportStartFormTest.java`, `ToolPreflightServiceTest.java` 及新增调用计数测试

- [ ] **Step 1:** 写挂起操作一次 Task 查询、通用 inspect 原签名自读、fresh inspect 独立新读的失败测试；同时统计 TaskService.findById 和 JobService.findTask，并验证传递的是选择写回后的同一个 readyTask。
- [ ] **Step 2:** 运行确认当前三次读取。
- [ ] **Step 3:** 新增接收 Task 的 prepareExport/inspect 重载，仅 ExportStartForm 使用；其他调用方不改。在 SpToolCallingManager.verifyApprovedReport 真实入口用不同 Task/预检结果证明 fresh inspect 独立新读。
- [ ] **Step 4:** 重跑新增与相关测试，保存日志。

### Task 3: D-1 两类快照读取失败关闭

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterConditionValidator.java`
- Test: `ToolPreflightServiceTest.java`, `ExportFilterConditionValidatorDraftTest.java`, `ExportFilterSchemaServiceTest.java` 及新增失败关闭测试

- [ ] **Step 1:** 写两个类读取异常直接失败且零单参查询测试，覆盖预检、执行、超时对账、续跑落草案；固定装配缺失与配置缺失原语义，并覆盖 configSummaryPart/conditionFieldLabel 不再二次吞异常。
- [ ] **Step 2:** 运行确认当前吞异常并逐码回退。
- [ ] **Step 3:** 删除两个类的 null 回退及摘要/标签二次吞异常，读取异常保留并抛出。单参 schemaFor/displayNameFor/levelFor 因 JobController 仍消费而保留，不扩改 JobController。
- [ ] **Step 4:** 重跑新增与相关测试，保存日志。

### Task 4: 整体审查与提交门禁

- [ ] **Step 1:** 汇总实际 diff、功能逻辑变化和测试证据，DeepSeek 七域自检。
- [ ] **Step 2:** 独立 DeepSeek 审查→新 K3.1 Pro 终审。
- [ ] **Step 3:** 全过后由 DeepSeek 执行 IDEA Reformat、生产编译、逐 hunk standards、`check-d6-sync --standards`、完整 pre-commit，中文提交并推送 main。
- [ ] **Step 4:** 主仓 ff-only 对齐并清理 worktree；DeepSeek 提交后范围回归，真实基础设施 NOT_RUN 如实记录。
