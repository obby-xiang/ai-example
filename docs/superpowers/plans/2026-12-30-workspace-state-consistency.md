# AI 工作区状态一致性最小修复计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use subagent-driven development after independent K3.1 Pro approval.

**Goal:** 消除跨任务请求静默沿用旧 context、非 park 同轮提示旧状态和 `get_workspace_state` 口径误导，不新增同步、回滚、发送禁用或恢复机制。

**Architecture:** 保留请求时上报、后端权威读取、run/checkpoint 和任务隔离。跨任务请求复用既有 `ConfirmGate → ResumeService` 把“未执行及原因”交给模型并自然结束，不创建新会话或新业务动作。非 park 仅在 context 实际变化时更新既有 SYSTEM、历史与工具信封。

**Spec:** `<EVIDENCE>/workspace-state-lifecycle-analysis.md`、已推送 `docs/research/调研-AI工作区状态管理主流实践与项目收敛建议-2026-12-30.md`、`<EVIDENCE>/mismatch-exit-analysis.md`。

## Global Constraints

- 基线 `388911e6a8fa3c06f0bf4cd9c82758d3d45cb2a0`；不新增状态机、同步层、回滚机制、发送禁用或恢复机制。
- `/chat` 继续携带最新 context；`/confirm`、`/frontend-tool-result` 同任务携带最新 context。前端把当前 context 仅作为跨任务拒绝证据，后端绝不把它合并/写回旧任务。
- 跨任务时不继续旧任务业务动作、不创建新会话；复用既有结算/续跑让模型知道未执行原因并生成最终assistant后结束，不直接409吞掉模型结果。
- 无挂起工具时不制造结果；正常navigate_to例外、同任务流程和park续跑保持不变。
- 基础设施读取/存储失败不得归为跨任务，沿用原可见失败通道；只有确定的A/B不一致才进入未执行结果链。
- 不修改 `get_workspace_state` 的DB/Redis实时查询逻辑，只澄清page/taskId来自run快照而非实时前端路由。
- 每个实际缺陷先写直接RED再实现；只运行直接测试，不全量扩散；不暗改DB/Redis制造验收状态。
- Task 1与Task 3可并行；Task 2在Task 1提示构造接口确认后施工，避免文件冲突。

## Task 1: 跨任务请求返回明确未执行结果并结束本轮

**Files:**
- Modify: `frontend/src/api/ai.ts`、`AiController.java`、`ConfirmGate.java`、`SpToolCallingManager.java`、`TranscriptEntries.java`（仅既有读侧需要时）、`frontend/src/utils/parts.ts`。
- Test: `frontend/tests/ai-api-workspace-context.spec.ts`、`AiControllerWorkspaceContextTest.java`、`ConfirmGate*`相关直接测试、`SpToolCallingManager*`相关测试、`TranscriptEntriesTest.java`、`frontend/tests/ai-history-phantom-slot-form.spec.ts`。

**既有唯一收尾时序:**
1. 前端在已知归属证据下携带当前context作为拒绝证据；归属未知继续原省略/失败关闭。
2. `AiController.applyWorkspaceContext` 仅对确定的A/B不一致形成结构化信号；存储/解析异常走原可见失败，不写B到A。
3. `/confirm` 与 `/frontend-tool-result` 跳过正常提交，复用 `ConfirmGate` 既有 `tryApplyDecision/isSignalDelivered/settleParkedToolCall/maybeTriggerResume`，把pending单写者结算为 `REJECTED_ARGUMENTS`。
4. pending仅改变：`status=REJECTED_ARGUMENTS`、`outcome="rejected"`、`code=reason="TASK_CONTEXT_MISMATCH"`、`resultText`（明确“未执行/当前任务不同/返回原任务”）、`transcriptSegmentRequired=false`、`executed=false`、`executedBy=null`、`resolvedAtMs>0`；其他字段和A的任务/作业/文件/草稿不变。
5. 不发 `tool_result/frontend_tool_result/confirm_decision` 用户帧；前端 `isSystemRejectPhantom` 同步隐藏，不新增通用失败卡。
6. 既有ResumeService复用resultText但不执行原工具，模型收到未执行原因并生成最终assistant后done；HTTP在结算后返回现有409 TASK_CONTEXT_MISMATCH，避免前端乐观写成功，不新增前端store改造。

**Steps:**
- [ ] 先写RED：A挂起+当前B时，两个端点均返回明确未执行原因、最终assistant和done；pending精确终态符合上述不变量，A不变、B未写入A、无新会话、无业务执行、无用户失败卡。非法证据/存储异常不得生成TASK_CONTEXT_MISMATCH。
- [ ] 增加完整续跑链直接测试，实际覆盖 `ResumeService → role:tool（含outcome/rejected/code/reason/resultText）→ 最终assistant → done → 下一轮历史`，不得只验证controller、ConfirmGate或HTTP 409。
- [ ] `frontend/src/api/ai.ts` 携带拒绝证据并更新旧“跨任务不附带B context”断言；同任务仍只合并一次。
- [ ] `AiController` 拆开确定不一致与基础设施异常；`ConfirmGate` 新增薄入口仅复用上述既有件，不改doSubmitDecision/submitFrontendResult/dismiss行为。
- [ ] `SpToolCallingManager` 的内部静默分类仅扩TASK_CONTEXT_MISMATCH，非park `awaitConfirm`兜底帧同步加守卫；历史canonical与pending不删除。
- [ ] `frontend/src/utils/parts.ts` 的幻影判据同步扩展，连续刷新无卡复活；合法navigate_to例外不受影响。
- [ ] 运行直接后端/前端测试和typecheck，记录RED/GREEN与NOT_RUN。

## Task 2: 非 park 同轮提示、持久历史与工具信封一致

**Files:**
- Modify: `SpToolCallingManager.java`、`ResilientChatService.java`（仅复用既有提示构造入口所需）。
- Test: `ModelLoopHopToolDisclosureTest.java`、`SpToolCallingManagerDynamicDisclosureTest.java`、`ResumeContextRefreshTest.java`。

**Steps:**
- [ ] 先写RED：park=false且context实际变化后，下一发真实上游请求的SYSTEM为B，下一工具执行的options.toolContext信封page/taskId也为B；modelHistory与persistedHistory同步，非SYSTEM历史顺序不变。
- [ ] 使用同一权威SYSTEM构造入口更新首条SYSTEM与工具信封，不另写第二套拼接；context未变化时SYSTEM与信封均不重写，park=true既有rewrite不重复。
- [ ] 刷新失败不得形成“快照B、提示/信封A”的混合视图；无法确认新context时保持旧一致视图，确认后派生失败则停止下一跳，不新增回滚。
- [ ] 用ModelLoopHopToolDisclosureTest验证真实第二发请求，DynamicDisclosureTest验证双历史同步，ResumeContextRefreshTest验证park路径不变。
- [ ] 运行直接后端测试并记录RED/GREEN与NOT_RUN。

## Task 3: 澄清 `get_workspace_state` 事实来源

**Files:**
- Modify: `AiTools.java` 的 `get_workspace_state` 工具描述。
- Test: `AiToolsToolSchemaTest`、`ToolDefinitionConvergenceTest`、`KnownInfoToolDescriptionsTest`、`PromptOnlyAlignmentContractTest`。

**Steps:**
- [ ] 先写RED：描述必须明确page/taskId来自当前run绑定快照而非实时前端路由；任务/作业/文件/已保存结果按taskId实时读取；不含页面未提交选择。
- [ ] 仅修改描述，不改实现、返回结构或调用规则。
- [ ] 运行直接契约测试并记录RED/GREEN与NOT_RUN。

## Final Verification and Delivery

- [ ] 更新 `docs/test-cases/ai-conversation-create-task.md` 的跨任务请求、非park一致性和工具口径用例。
- [ ] 独立DeepSeek审查、整体DeepSeek与新K3.1 Pro终审；IDEA格式化、编译、standards/pre-commit，中文提交推送main。
- [ ] 与已批准三组修复统一回归：同任务、跨任务、正常navigate_to、失败/超时、刷新恢复、连续3次刷新；保存真实模型工具序列、assistant最终回复、下一轮历史、业务状态和日志，不额外创建恢复流程。
