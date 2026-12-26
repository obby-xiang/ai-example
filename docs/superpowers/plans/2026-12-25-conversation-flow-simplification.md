# 对话流程三处简化 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax.

**Goal:** 创建路由直接化、长期记忆去宿主内部工具噪声但保留业务事实、导出/预检成功固定短句收尾且零模型调用。

**Architecture:** 提示词单源决策；长期记忆按结构化宿主身份和 toolCallId 成对投影并保留业务事实；本次成功启动在 L2 压缩前分流，经现有终态机制完成。内部 Transcript/pending/ledger 与进行中协议不变。

**Tech Stack:** Java 21、Spring AI、Vue 3、Vitest、真实浏览器/真实模型。

**Spec:** `docs/superpowers/specs/2026-12-25-conversation-flow-simplification-design.md`；事实 `<LOGIC_ITEMS>/conversation-flow-simplification/FACTS.md`。

## Global Constraints

- 不修改 G13 的 Redis/状态保护逻辑；集成最新 main 时保留其全部行为。
- 不按文本识别业务意图；只使用结构化工具身份、确定性 toolCallId、finalFact、任务状态。
- 不单独用 hostIssued 判宿主来源，不删除 Transcript/pending/ledger，不破坏进行中配对，不新增第二份历史。
- 未知、失败、取消、无 finalFact、旧 finalFact、多卡混合不得固定成功；业务事实必须进入后续模型可见输入。
- TDD 聚焦验证，测试仅 DeepSeek 执行；实现后先真实浏览器/模型验收，再做代码审查；返修重测。
- Java 方法 50 行/复杂度 20，注释同步；AI 用例只维护 docs/test-cases/ai-conversation-create-task.md。

## Review Focus

- 无引用/配置泛称直接创建，不目录、不其他摸底、不追问；多配置与条件语义不丢。
- 宿主来源与混合批成对投影，普通模型 pending 被统一 hostIssued 时仍保留。
- jobId、条件、文件、复核事实在实际出站模型请求中仍可见。
- 只认本次 settledInBatch；成功启动无总结模型也无 L2 模型调用，DONE/SSE/Transcript 唯一。

---

### Task 1: 创建提示词路由收敛

**Files:**
- Modify `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`（仅 SYSTEM_PROMPT）
- Modify `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`（仅工具/参数说明）
- Test `PromptRulePacksTest`、`SystemPromptNewTaskCreationTest` 及既有相关提示词测试
- Test docs `docs/test-cases/ai-conversation-create-task.md`

- [ ] 先更新提示词契约测试并取得旧文案 RED；对最终拼接全文做精确断言。
- [ ] 在 create_task 保留简短决策表；无引用直接创建且不目录、不其他只读摸底、不追问。删除 list_config_defs 宽泛创建前校准和重复路由；参数继续保留多配置保序去重、公共条件合并/边界、显式清空、非法条件审计和选择卡语义。禁止行动预告/内部术语。
- [ ] 重跑相关测试并实际编译；真实模型行为由统一真实验收证明。

### Task 2: 长期记忆宿主工具投影与业务事实保留

**Files:**
- Modify `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java` 的长期记忆投影点
- 如实际调用链需要，修改 `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java` 的纯投影 helper，不改进行中协议
- Test `ConvergeMemoryToolCallStatesTest`、`ResumeReasoningMetadataTest`、`AiControllerHistoryTranscriptTest`、混合工具/裁剪直接相关测试
- Test docs `docs/test-cases/ai-conversation-create-task.md`

- [ ] 先写 RED：宿主前缀+hostIssued 的 assistant/ToolResponse 成对省略；混合 assistant/响应批和多工具保留普通工具；普通模型 pending 即使 hostIssued=true 也无宿主前缀必须保留；无孤儿响应；Transcript 不变。
- [ ] 实现仅后续新轮长期记忆投影。按 toolCallId 联合处理 assistant 与响应批；进行中 restore/rebuild/complete 不变。
- [ ] 将既有 finalFact.target/submittedValues/AiContext 投影为内部业务事实文本：导出使用真实 target 的 taskId/jobId/defCodes/configSummary/conditions/conditionSummary（无 files 不得虚构）；预检保留 taskId/jobId/defCodes/configSummary/files/serverFiles，模式仅取 target.mode；选择取 submittedValues.defCodes；复核取 result/responseData 的 reviewerId/reviewerName/reviewStatus/currentStep 加 AiContext.taskId，有效预检由 get_workspace_state 按需定位。实际出站与真实验收逐项断言这些字段，缺失不编造，不新增持久化历史。
- [ ] 重跑相关测试与编译，验证后续查进度、改条件、下载、复核所需事实在实际模型输入中存在。

### Task 3: 导出/预检固定成功收尾且跳过 L2

**Files:**
- Modify `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`（精确批次识别、L2 前分流、交棒参数）
- Modify `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`（固定正文进入现有终态入口）
- Modify 当前语言文案资源/helper（复用现有机制）
- Test `RetryWithSuspendedToolRoundTest`、`SpToolCallingManagerHostStartCallbackTest`、`ResumeContextCompactionTest` 及导出/预检恢复直接测试
- Test docs `docs/test-cases/ai-conversation-create-task.md`

- [ ] 先写 RED：本次精确成功 finalFact 不调用总结或 L2 模型、正文精确短句、DONE/SSE/Transcript 唯一、事实保留；旧成功+无关续跑、失败/取消/无 finalFact、多卡混合不进入。
- [ ] 在 parkResumeIfDue 后、compactResumeHistory 前，以本次 settledInBatch 的 runId/toolCallId/宿主身份/outcome=OK/finalFact 对齐；只接受恰好一个成功宿主启动且无其他协议工作/新挂起卡。
- [ ] 合格批次跳过 compactResumeHistory；completeResumeHandoff 继续原租约/池/驱动并传固定正文；driveResumedScoped 在进入 runAttempts 前只注入一次 Accumulator 并复用 finishSuccess，不进入模型流。
- [ ] 重跑相关测试与 compile；实现完成后立即启动真实服务验收，不先做代码审查。

### 真实验收、审查与交付

- [ ] 按 local-real-model.md 用现有脚本、htax 固定库、8081/5202、ENV deepseek-flash 启动最新代码；检查日志、健康、Redis、keyRef。
- [ ] 既有提示词相关真实用例全部回归，覆盖多配置保序去重、公共条件、显式清空、非法条件审计和续接；新增无引用直接创建卡、不目录、不摸底、不追问。
- [ ] 分别执行真实导出与预检成功：批准启动、页面真实作业、精确短句、无第二次模型或 L2 请求、无长思考、仅一次 DONE/SSE done/终态 Transcript。保存模型请求计数与追踪。
- [ ] 成功后分别执行适用的查进度、改条件、下载、复核；检查后续新轮实际出站消息不含宿主工具对且包含上述业务事实。保留旧 finalFact/混合卡自动化反例。
- [ ] 真实通过后才做独立 DeepSeek 审查和新的 K3.1 Pro 终审；任何返修重跑受影响真实用例。
- [ ] 最终在 main 完成 IDEA Reformat、实际编译、standards/pre-commit、提交推送和批准范围回归；未执行项标 NOT_RUN。
