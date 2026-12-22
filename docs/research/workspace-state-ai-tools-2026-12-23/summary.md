# 工作区状态与 AI 工具执行位置：调研总结与项目建议

- 日期：2026-12-23
- 问题：`get_workspace_state` 在后端是否合适？前端工具直接读取工作区是否更好？是否必须持续把状态同步到后端？
- 结论：**按状态权威和执行位置分工，不做持续全量镜像。后端工具保留权威业务事实，前端工具在调用时读取浏览器瞬时状态；按 run/请求边界同步必要的最小上下文。**

## 1. 本次所查官方方案对比

| 方案 | 权威状态与同步 | 工具执行位置 | 对本问题的直接依据 |
| --- | --- | --- | --- |
| AG-UI 1.0 | `RunAgentInput.state/context/tools/messages` 在每次 run 开始传入；`STATE_SNAPSHOT/STATE_DELTA` 从 agent 流向 consumer。规范明确 run 中途没有 consumer→agent 通道，下一次 run 再回传最新 state。 | agent-side 工具同 run 返回；客户端工具由浏览器执行，结果在后续 run 的 tool message 回传。 | 不需要持续推状态。前端工具适合读取浏览器本地状态，但结果是客户端数据，必须校验，不能当权威。 |
| CopilotKit | shared state 在 backend checkpoints 之间更新；`setState` 后 agent 在下一 turn/run 读取，立即执行时才显式 `runAgent`。 | `useFrontendTool` 可访问组件状态、DOM、localStorage；服务端工具由 agent/backend 执行。 | 与 AG-UI 一致：按 turn/run 同步，而非持续全量上传。 |
| Vercel AI SDK | 默认 HTTP transport 下，`useChat` 每轮 POST 当前消息列表；额外上下文可按请求用 `body` 附加。`addToolOutput` 后由自动/手动下一次请求把工具结果带给后端。未发现持续 UI 状态同步 API。 | 无 `execute` 的工具可转客户端，用 `onToolCall`/UI 执行；服务端 `streamText` 模式中带 `execute` 的工具在 API 路由执行。 | 页面本地状态可由前端工具直接读取；权威共享、权限、事务、审计和敏感变更应由后端与权威存储处理。 |
| LangGraph/LangChain | 本文所引后端部署／Agent Server 架构中，图状态和 thread 级 checkpointer 在后端；`useStream` 是后端状态的响应式投影，不是权威源。 | 默认在图/运行时执行；headless tools 用 `interrupt()` 委托前端，前端 `.implement()` 执行后 resume。 | 只有必须发生在用户应用、依赖客户端能力/数据或隐私必须本地时，才委托前端。 |
| OpenAI Function Calling | 无状态模式由调用方按请求提供历史；Conversations/previous_response_id 可由服务端持有会话 items。 | 模型只生成 call 参数，应用执行函数并回传 output；hosted tools 由平台执行。 | 没有“必须持续上传工作区”的通用要求；执行位置由应用架构决定。 |
| Microsoft 365 Copilot 扩展 | Microsoft 托管编排与模型，外部 API/MCP server 负责自身业务状态、授权和业务规则。 | 托管 orchestrator 调 action，实际业务逻辑在外部 API/MCP server。 | 托管模型不等于业务状态也交给模型；业务权威仍由应用侧服务负责。 |

## 2. 本次所查官方方案的共同边界

1. 本次所查官方文档均未把“前端持续全量上传工作区”作为统一标准架构；展示的是 run 开始、工具结果回传、checkpoint、interrupt/resume 或显式状态快照/增量。
2. **模型提供意图和参数，应用执行工具。**前端或后端都可以执行，但选择依据是真实数据和能力在哪里，而不是模型喜欢在哪里。
3. **前端工具适合**：页面实时选择、DOM/浏览器 API、当前 Workbook 实例、选区、loadGeneration、contentVersion、隐私必须留在本地的数据。
4. **后端工具适合**：任务/作业/文件、已保存选择、权限、身份、跨实例恢复、事务、审计、共享 Redis/数据库权威事实。
5. **客户端结果不是天然权威。**需要白名单、结构校验、权限复核、版本/fence 和失败关闭，防止伪造、旧实例和注入。

## 3. 当前项目事实

`raw-current-project.md` 证明：当前 `get_workspace_state` 只读取任务、最近作业、导出文件和已保存选择，并不读取浏览器实时 `selectedDefs/recentActions/workbook`。页面实时状态通过 `/chat`、`/confirm`、`/frontend-tool-result` 在请求边界上送，挂起期可条件写回 run 快照；任务与恢复事实分别由业务服务和 Redis 承担。

因此当前问题不是“所有状态都放后端”或“所有状态都放前端”，而是两类事实混在一个概念里：

- **后端权威域**：任务类型/状态/步骤、已保存选择、作业、文件、身份、权限、Run 生命周期、租约/fence。
- **浏览器瞬时域**：当前路由、未提交选择、recentActions、当前 Workbook/sheet/选区、实例与内容版本、本地查询和恢复点。

另有一个并行 worktree 正在实现 Excel 四工具，基线 `343834a6` 尚未包含这些实现；项目建议按该实现所用的前端工具、D0 白名单和本地预览确认方向复核，而不是把基线缺失误当最终设计。

## 4. 推荐的项目架构

### 4.1 保留后端 `get_workspace_state`

继续由它提供任务、作业、文件和已保存选择，不扩成包含所有 UI 状态的“万能快照”。这符合 LangGraph 后端权威状态、Vercel 服务端工具及 Microsoft 外部业务服务权威的模式。

页面字段需要注明是请求边界/运行快照中的页面，不冒充实时路由。任务权威字段仍按现有 TaskService/JobService 新鲜读取。

### 4.2 浏览器瞬时事实由前端工具按需读取

页面实时选择、recentActions、Workbook/sheet/选区、实例和版本应由前端执行器在调用时读取。AG-UI/CopilotKit 的客户端工具、Vercel client tools 和 LangChain headless tools 都提供了直接依据。

前端工具只存在于对应页面，离页/卸载即失效；恢复轮或页面不存在时返回 `unavailable/stale`，不能用旧快照代替。

### 4.3 保留请求边界同步，砍掉持续镜像冲动

当前 `/chat`、`/confirm`、`/frontend-tool-result` 的事件点同步与 AG-UI 的 run 输入、Vercel 的按请求消息/附加上下文一致，不需要改成高频持续上传。

`buildContext` 只保留工具披露、任务归属和槽位判断所必需的最小字段。不要新增单元格矩阵、完整 Workbook JSON、旧值、匹配结果或恢复点到 `extra`、Redis 或日志。

### 4.4 Excel 四工具走前端执行，不走持续状态上送

`excel_navigate/history/find/replace` 直接操作当前 Spread.Sheets 实例，符合“真实执行必须发生在用户应用中”的 headless tools 条件。执行时读取实例和版本，避免 run 快照过期后写错 sheet。

查找结果、匹配数量/坐标、旧值、before/after 与恢复点只留浏览器；工具结果仅返回白名单状态和计划元数据。写入先本地预览确认，取消/超时/离页/实例变化不得落笔。

### 4.5 后端做协议与结果守卫，浏览器负责实际写入与恢复

前端工具结果经过现有 `/frontend-tool-result` 回灌时，后端按工具名/status 校验完整 JSON 白名单，并负责协议、权限、身份、任务事实和运行记录，避免把客户端自报结果当权威。实际单元格写入、执行/撤销及本地恢复仍由浏览器中的当前 Workbook 实例负责，恢复点不进入后端。这与 AG-UI“客户端数据需校验”和 Vercel 服务端校验/持久化原则一致。

## 5. 不建议的做法

- 把 `get_workspace_state` 整体搬到前端，导致任务/作业/文件失去后端权威。
- 每次单元格变化都写 run 快照或 `extra`，形成高频、易过期、含敏感内容的第二事实源。
- 让模型通过连续查询获得真实旧值、匹配结果或布尔答案，形成数据推断通道。
- 为 Excel 增加后台隐藏 Workbook 执行器，绕过当前页面生命周期和实例校验。
- 让前端工具在离页后继续执行，或让旧异步续体覆盖新 Workbook。

## 6. 落地顺序建议

1. 保持后端 `get_workspace_state` 不变，先明确字段权威分类。
2. Excel 四工具按前端执行器 + 本地预览确认 + 后端结果守卫完成审查。
3. 后续再逐步减少 `buildContext` 中非必要副本，不一次性改写所有上下文协议。
4. 若长期支持更多页面工具，再按“后端权威域/浏览器瞬时域”统一契约，而不是为每个工具新增一套状态通道。

## 7. 证据索引

- AG-UI/CopilotKit 原始证据：`raw-agui-copilotkit.md`
- Vercel AI SDK 原始证据：`raw-vercel-ai-sdk.md`
- LangGraph/OpenAI/Microsoft 原始证据：`raw-langgraph-openai.md`
- 当前项目状态链原始证据：`raw-current-project.md`

所有结论只代表上述官方文档能够支持的范围；未运行这些 SDK，也未声称它们与项目现有协议逐字段相同。
