# 对话流程三处简化设计

## 目标

消除无配置引用创建时的冗余思考/目录读取、宿主内部工具历史对模型的干扰，以及导出/预检成功后的模型收尾与 L2 摘要调用。保持任务、配置、条件、作业、预检和复核事实连续可用。

## 1. 创建路由单源

create_task 工具描述承载简短决策表：无具体配置引用（含“配置”泛称）直接创建；准确编码直接创建；一个或多个名称/简称/别名/模糊描述只做一次定向目录校准。不得借 list_config_defs 或其他只读工具摸底，不因配置或可选条件未确定而追问。

系统提示只保留通用直接行动原则。list_config_defs 删除宽泛“创建前配置校准”。参数说明不重复路由，但必须保留多配置保序去重、公共条件合并与边界、显式清空、非法条件审计、选择卡等既有业务语义。工具前不写行动预告，不向用户使用“宿主”等内部术语。

## 2. 长期记忆去内部化但保留业务事实

### 宿主来源

不得单独使用 hostIssued：现有实现可能给模型工具 pending 也统一写该标记。宿主工具必须由 hostIssued 与现有确定性 toolCallId 前缀共同确认，覆盖 `host-def-form-`、`host-import-def-form-`、`host-review-assign-form-`、`host-start-export-`、`host-start-precheck-`、`host-nav-`。普通模型工具即使 hostIssued=true 但无宿主前缀也必须保留。

### 成对投影

只在写入后续新轮使用的长期记忆时投影：从 assistant 移除宿主 ToolCall，并按同一 toolCallId 移除对应 ToolResponse；混合 assistant、混合响应批和多工具批中普通模型工具及其配对完整保留。不得产生孤儿 tool response。进行中 restoreResumeHistory/rebuildResumeTools/completeToolRebuild、pending、ledger、Transcript 与快照不变。

### 模型可见业务事实契约

省略工具对时，将既有结果投影为内部记忆中的业务事实文本（不是 UI、不是第二份持久化历史），并继续提供当前权威 AiContext：

- 导出：finalFact.target 实际存在的 taskId/jobId、defCodes/configSummary、conditions/conditionSummary；当前配置同时由 AiContext 任务/页面选择提供。导出 target 没有 files，不得虚构。
- 预检：finalFact.target 的 taskId/jobId、defCodes/configSummary，并分别保留 files 与 serverFiles；导入模式只从 target.mode 映射，不依赖 AiContext.importMode。
- 选择：最终 submittedValues.defCodes；审核：宿主结果 result/responseData 的 reviewerId/reviewerName、reviewStatus、currentStep，加 AiContext.taskId；有效预检作业由 get_workspace_state 按需定位最新作业。
- 后续查进度、改条件、下载、复核仍可使用当前任务与最新作业工具。缺失值保持未知，不编造。

因此“固定短句没有 id”不等于事实丢失：短句给用户看，结构化事实投影给后续模型使用。

## 3. 固定成功收尾

在 `resumeInternal` 的 `parkResumeIfDue` 之后、`compactResumeHistory` 之前识别本次精确完成批次：

- 以本次 `rebuildResumeTools` 产生的 `settledInBatch` 为唯一候选，按 runId、toolCallId、宿主工具身份、outcome=OK 和非空 finalFact 对齐。
- 只接受本次恰好一个成功宿主 start_export/start_precheck，且没有仍需模型协议处理的其他工具或新挂起表单。旧成功+无关续跑、失败/取消/无 finalFact、多卡混合均不得进入。
- 合格批次跳过 `compactResumeHistory`，因此本轮不发生 L2 RollingSummarizer 模型调用；`completeResumeHandoff` 继续复用租约、池和驱动机制，并把固定正文传到现有终态入口。
- `driveResumedScoped` 在进入 runAttempts 前使用该固定正文，只注入一次 Accumulator，并复用 finishSuccess 完成 DONE、SSE、Transcript、长期记忆与清理；不进入模型流。

文案：导出“导出作业已提交，进度请在当前页面查看。”；预检“预检作业已提交，结果请在当前页面查看。”；按当前语言提供对应文案，不解释“不自动查询”。

## 不变与边界

不修改卡面结构、业务状态机、工具授权、pending/ledger、冻结输入或 G13 Redis 守卫。未知/失败/取消不得包装成成功。当前 run 任意旧 finalFact 不得作为本次成功依据。

## 验证顺序

先完成实现及必要聚焦单测/编译，然后**不先做代码审查**，立即按历史方式启动真实服务并执行真实浏览器、真实模型用例。真实通过后再做独立 DeepSeek/K3 审查；审查若有修改，必须重跑受影响的真实用例。
