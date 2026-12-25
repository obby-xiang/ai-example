# 内部工具卡与表单自由文本修正设计

## 目标

1. `start_review` 是后端结构化意图工具，不是面向用户的普通操作卡；前端不得再把它或任何未登记通用工具包装成“其他操作”。真正的复核交互只由 `ASSIGN_REVIEWER` 专用表单承担。
2. 导出启动卡、导入预检卡不直接展示 `HostLaunchFinalFact.message` 等自由文本结果；结构化配置项、筛选、任务/作业事实保持原样。选择配置项卡与审核人卡正常状态本就不展示，无需增加逻辑。

## 已选方案

### 内部工具与通用兜底

在展示层收口：`start_review` 全状态不生成普通工具卡；未登记通用工具（含通用 CONFIRM/HITL）不生成通用卡，标题与摘要不再回退为“其他操作”；删除中英文 `tool.unknown` 与 `tool.fallback`。

既有专用表单按 `cardTypeOf(part) === 'form'` 豁免“未登记名称”过滤，尤其是没有通用标题的 `start_precheck / ImportPrepareCard`；不得豁免所有 CONFIRM。已登记工具、专用 HITL、工具段持久化和轮次错误卡不变。

过滤只发生在可见块投影，不删除 ToolPart、不修改 status/result，也不改变 store 的错误判定；失败/未知轮仍由消息独立的既有错误卡呈现。

### 表单自由文本与复制解耦

删除 AiPanel 向 `ExportFilterLaunchDialog`、`ImportPrepareCard` 传递 `finalFactMessage` 的入口，并删除两个组件的对应文本区、prop 与派生计算。后端 `HostLaunchFinalFact.message`、SSE、ToolPart.result、历史 responseData 和模型总结输入不变。

复制资格使用独立谓词，保持本轮修改前的复制过滤规则，不复用新的“未登记即隐藏”显示规则。`startLaunchCopyContribution` 与 `startLaunchResultMessage` 保留；`start_export`、专用 `start_precheck` 的 finalFact 复制规则不变。未登记通用工具不再复制已删除的“其他操作”兜底文案，这不影响任何业务事实。

仅删除失去卡面消费者的 `shouldShowStartLaunchFinalFact` 与 AiPanel 私有读取函数；同步清理只服务卡面显示的 memo 依赖和注释，保留复制链消费者。

## 范围与约束

仅修改前端展示层、复制资格适配、文案和测试。不得修改后端 `start_review`、HostLaunchFinalFactFactory、复核挂起条件、审核人分配或业务状态；不得借本批处理上传文件缺失、Redis G13 或筛选总结问题。

## 验收

- running/succeeded/failed/cancelled/unknown 的 `start_review` 均不出现普通工具卡，历史与实时路径一致。
- 未登记通用工具不出现“其他操作”、空白标题或内部工具名；其数据段与既有轮次错误卡仍在。
- 已登记普通工具、专用 HITL、`ASSIGN_REVIEWER` 与 `start_precheck / ImportPrepareCard` 正常显示。
- 导出/导入专用卡在成功只读、工具前后有/无 AI 正文、历史恢复时均无 final-fact 文本区；结构化字段不变。
- `start_export` 与 `start_precheck` 的复制内容仍按原规则包含有/无后续 AI 正文两种情形；part.result、responseData 不丢。
- 先取得旧生产代码上的预期 RED，再实施并运行相关测试、类型检查和构建。
