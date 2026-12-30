# 调研：CopilotKit 上下文与前后端状态

- 调研日期：2026-12-30（Asia/Shanghai）
- 调研范围：仅依据 CopilotKit 官方文档（docs.copilotkit.ai）中 `useCopilotReadable` / `useAgentContext` / context、Frontend Tools、CoAgents / Shared State、LangGraph Human-in-the-Loop / Interrupt、Threads 相关页面；不引用第三方博客作为结论依据。
- 参考本项目分析：`<PROJECT_ANALYSIS>/workspace-state-lifecycle-analysis.md`（仅用于对照本项目问题背景，不作为 CopilotKit 官方事实来源）。
- 版本说明：官方文档明确标注 CopilotKit v1 SDK 已 deprecated，当前推荐 v2；官方迁移表给出 `useCopilotReadable` → `useAgentContext`、`useCoAgent` → `useAgent`、`useCopilotAction` → `useFrontendTool`（官方 URL：<https://docs.copilotkit.ai/migrate/v2>）。下文同时列出 v1 与 v2 事实，避免把 v1 行为直接当成 v2 承诺。

## 一、结论摘要

1. **前端 readable context 的官方模型是“组件生命周期内注册的动态 context 条目，状态变化时在客户端 runtime 刷新，随每次 run 发送给 agent”**：`useAgentContext`（原 `useCopilotReadable`）在组件 mount 时注册、unmount 时移除；`value` 在 React 重渲染变化时刷新；官方说明其“sent to the agent with every run”，并在 AG-UI `RunAgentInput.context` 中以 `{description, value}`（`value` 为 JSON 字符串）送达；LangChain `create_agent` 需 `CopilotKitMiddleware` 加入 prompt，自定义 LangGraph 图从 `state["copilotkit"]["context"]` 读取。官方文档**没有**描述“每次点击/每次 React render 都立即向后台 agent 推一次网络请求”的协议；它描述的是客户端 runtime 的实时注册表 + run 边界发送（run input context）。
2. **后端 agent shared state 与前端 context 是两条不同语义的通道**：CoAgents/LangGraph shared state 是 UI ↔ agent execution 的双向共享状态（`useAgent`/`agent.state` 读取、`agent.setState` 写入，agent 在**下一次 run/turn**读取；agent 的状态变更可通过 `useAgent`/state streaming 实时回到 UI）；`useAgentContext` 是 **UI → agent 的一向只读上下文**（pure inputs，无 setter、无写回工具），在每 turn/run 注入 prompt 或作为 `RunAgentInput.context`/`state.copilotkit.context` 到达 agent。前端 context 不等同于、也不自动覆盖 agent 的自有业务 state；两者可在同一次 run 输入中同时存在，由 agent/框架自行读取。
3. **“工具实时业务读取”在官方文档中靠的是 Frontend Tool 的浏览器 handler（或后端工具自身查询后端数据源），不是把每次 UI 点击实时推给后端**：`useFrontendTool` 的 handler 在浏览器执行，官方明确其可直接访问 component state、browser APIs（localStorage 等）和第三方 UI 库，返回值作为 tool result 回给 agent；后端/agent 工具读取 context/state 的值是本次 run 已携带的 `RunAgentInput.context`/agent state，官方文档没有提供“后端工具执行中按需拉取当前 React 页面状态”的通用机制；业务实时数据需要工具自行调用权威后端接口/数据源，或改用 frontend tool 读取浏览器即时状态。
4. **HITL 恢复时，官方保证的是“服务端暂停并保留 run/agent 上下文，用户答案作为明确 resume payload 返回后继续”**：`useHumanInTheLoop` 是模型调用前端 tool，用户答案作为 tool result 继续；`useInterrupt`（LangGraph `interrupt()` 等）是 agent 代码主动暂停，run server-side 冻结，客户端用 `resolve(payload)` 恢复，payload 成为 `interrupt()` 返回值；`interrupt()` 的 payload 是“pause-time context”。官方没有承诺暂停期间前端 context 会自动覆盖 agent 已有 state；context 的交付仍以 run/turn 输入为准（若 resume 经 `runAgent` 触发，官方说明 run 会带上前端 tools/context）。
5. **页面/任务隔离不是 CopilotKit 的自动业务语义**：官方提供的是 component lifecycle（`useAgentContext` unmount 自动注销）、agent 注册（`agentId`）、thread/threadId（`useAgent` 的 thread-scoped shape、`threadId`）和用户级 thread scope（Intelligence `identifyUser`）等机制；同一 `agentId` 的 `useAgent` 共享同一个 runtime agent，多个 thread 需要 `agentId + runtimeAgentId + threadId` 三者配合；官方没有“页面/任务自动隔离”的内置概念。要在任务/页面维度隔离，需要应用自行按组件挂载范围注册/注销 context、为任务/页面映射独立 agent/thread、并在服务端校验 tenant/workspace/task 身份。官方还明确要求把 context entries 当作 untrusted frontend claims，不能用来证明认证/权限身份。

## 二、前端 readable context 如何发送/更新

### 2.1 官方 API 与行为（v1 与 v2）

| 项目 | 官方页面 | 官方明确要点 | 能支持的结论 | 不能推出的结论 |
| --- | --- | --- | --- | --- |
| `useCopilotReadable`（v1） | <https://docs.copilotkit.ai/reference/v1/hooks/useCopilotReadable>；<https://docs.copilotkit.ai/reference/hooks/useCopilotReadable> | 接受 `description`、`value`（必需），可选 `parentId`、`categories`、`available`（`enabled`/`disabled`）、`convert(description, value)`；默认 `JSON.stringify`；`available=disabled` 从 Copilot context 移除，切回 enabled 重新加入；“The context is refreshed whenever `description`, `value`, `convert` or `available` change”，可传第二个依赖数组触发重算；v1 页面标注 **v1 SDK deprecated**，建议迁移 v2。 | v1 的 readable context 是 React 组件状态到 Copilot context 的动态注册；值/描述/转换/可用性变化会刷新 context；组件层级可用 `parentId`。 | 不能据此证明每个 render/点击都触发一次后端 HTTP push；页面只说 context 在 hook 依赖变化时刷新，没有描述后端实时接收每一次变化。 |
| `useAgentContext`（v2，v1 的替代） | <https://docs.copilotkit.ai/reference/v2/hooks/useAgentContext>；<https://docs.copilotkit.ai/reference/react-native/hooks/useAgentContext> | 组件 mount 时向 active Copilot runtime 注册动态 context，unmount 时自动移除；React 重渲染中 `value` 变化时自动更新；多个组件/多个 `useAgentContext` 调用同时可见；`value` 必须是可序列化值；非字符串经 `JSON.stringify`，但 AG-UI 协议定义 `value` 在 wire 上是 JSON 字符串（agent 必须 parse）；`useAgentContext` 无返回值（v1 的 parentId ID 语义在 v2 中不再返回）。 | v2 推荐模型是“组件挂载期注册、组件状态变化时更新本地 runtime context 注册表、卸载即注销”；多个页面组件可同时注册多条 context；agent 收到的永远是字符串化值。 | 不能把“React re-render 时 value 变化”解释为“后台 agent 状态立即被覆盖/每次点击发出真实网络写”；官方同页强调 sent with every run，且 shared state 页对写入语义另有明确“next run”说明（见 §3）。 |
| Frontend Data 指南 | <https://docs.copilotkit.ai/direct-to-llm/guides/connect-your-data/frontend> | “provides the Copilot with context-specific, user-specific, and oftentimes realtime data”；`useCopilotReadable` 把数据加入 Copilot context；示例用 React useState，将同事列表交给 Copilot。 | 官方将前端数据定位为 context，可包含实时 UI 数据；组件状态改变时由 hook 维护当前值。 | 不能证明“每次点击都应推送”或“只能在请求时读取”这两句绝对命题；页面是使用指南，未定义逐点击网络协议。 |
| Agent Read-Only Context（官方总览） | <https://docs.copilotkit.ai/shared-state/agent-readonly>；<https://docs.copilotkit.ai/langgraph-python/shared-state/agent-readonly>；<https://docs.copilotkit.ai/langgraph-typescript/shared-state/agent-readonly> | 官方将 `useAgentContext` 定义为 **one-way UI → agent read-only channel**；与 full shared state 对比：values pure inputs，agent sees them on every turn via runtime's context injection，但无 setter、无写回工具；每条 context 在 `value` 变化/React re-render 时刷新、unmount 自动移除、**sent to the agent with every run**；Built-in Agent 加入 system prompt；Python LangChain 需要 `CopilotKitMiddleware`；Microsoft Agent Framework、CrewAI Flows、Pydantic AI 若未接线会静默丢弃；可来自 local state/React Context/Redux/query cache 等；页面末尾警告 entries 是 untrusted claims，不能证明身份，tenant/workspace/auth 等权限事实必须来自服务端并和指令隔离。 | context 是 UI-owned、只读、随 run 注入的输入；每条 context 的 UI 变化在客户端被刷新，runner 在 run 时读取已注册条目；agent 不能写回；context 不是身份/权限证明。 | 不能推出 agent 可以修改 context；不能推出 context 是持久后端业务 state；不能推出所有框架自动消费 context（LangChain/ADK 等需 middleware/instruction provider 显式接线）。 |
| LangGraph 接收方式 | <https://docs.copilotkit.ai/langgraph-python/agent-app-context>；<https://docs.copilotkit.ai/langgraph-python/shared-state/agent-readonly>；<https://docs.copilotkit.ai/ms-agent-python/agent-app-context> | `CopilotKitMiddleware` 在 `create_agent` 中把 entries 加入 prompt；自定义 LangGraph 图需继承 `CopilotKitState` 并读取 `state["copilotkit"]["context"]`（每个 `value` 是 JSON string，需 `json.loads`/`JSON.parse`）；CopilotKit 文档明确“sends them to your LangChain agent on every run”；Microsoft Agent Framework 页面明确 context forwarded in AG-UI `RunAgentInput` as `AGUIContext` entries，由 AG-UI server middleware 读取 `input.Context` 并注入消息。 | 可以确认 context 的 wire 到达点是 AG-UI run input / `state.copilotkit.context`，不是某个后台持久 DB 字段；读取需要 agent 侧 middleware/节点显式消费；每次 run 携带当时注册的 context。 | 不能证明同一 run 已开始后、后端工具执行中会自动再次读取 React 当前状态；文档只说 every run/每次 run input。 |
| v1→v2 迁移 | <https://docs.copilotkit.ai/migrate/v2> | v1 `useCopilotReadable` 对应 v2 `useAgentContext`；`useCoAgent` 对应 `useAgent`；`useCopilotAction` 对应 `useFrontendTool`；v1 SDK deprecated。 | 新项目应采用 v2 `useAgentContext`（及 `useAgent`/`useFrontendTool`），不要把 deprecated v1 行为当作新 API 保证。 | 不能因为 v1 页面仍有旧描述，就推导出现行 v2 的全部运行语义。 |

### 2.2 “刷新”“发送”“更新”的官方语义边界

官方文本同时使用三个层面的说法，需要区分：

1. **React/客户端 runtime 层刷新**：`useAgentContext`/`useCopilotReadable` 在 `value` 等变化时更新本地 context 注册表；`useAgentContext` 在 mount 时注册、unmount 时移除；多个 context 同时可见（见上表官方页面）。这是客户端内存注册表行为。
2. **Run/Turn 交付层**：官方反复写明 context “**sent to the agent with every run**”/“on every turn”；agent 侧从 `RunAgentInput.context`、`state["copilotkit"]["context"]` 或注入 prompt 读取；`value` 在 AG-UI wire 上是 JSON 字符串（见 `<https://docs.copilotkit.ai/shared-state/agent-readonly>`、`<https://docs.copilotkit.ai/langgraph-python/agent-app-context>`、`<https://docs.copilotkit.ai/ms-agent-python/agent-app-context>`）。
3. **后端正向推送层**：官方 context 文档没有定义“每次点击/每次 state change 触发一次 HTTP/WebSocket 请求更新后端 agent state”的 API；相反，官方在 shared state 页面明确写：`agent.setState(...)` 后“**The agent reads the new state on its next run.** To run it right away, call `copilotkit.runAgent({ agent })` … Running through `copilotkit` also sends your frontend tools and context with the run.”（见 `<https://docs.copilotkit.ai/coagents/advanced/state-streaming>`/共享状态页面）。这句话只能直接证明 shared state 的 next-run 语义和 runAgent 的“带 context 启动 run”，可作为“上下文随 run 发送”的官方强证据，不能扩展成“每一步点击都自动推送”。

因此，按官方资料，最稳妥的表述是：**前端 context 在客户端随组件状态保持最新，并在每次 run/turn 的输入中发送；官方没有承诺或要求“每次点击都推送”，也没有证明“只在用户请求时同步一次”足以覆盖所有场景（尤其运行中 HITL/长时间工具执行期间的前端变化）**。这两个绝对命题都不能由官方文档单独证明。

## 三、后端 agent state 与前端 context 的关系

### 3.1 两个不同通道

| 维度 | 前端只读 context | Agent shared state（CoAgents/LangGraph） |
| --- | --- | --- |
| 官方页面 | <https://docs.copilotkit.ai/shared-state/agent-readonly>、<https://docs.copilotkit.ai/langgraph-python/agent-app-context>、<https://docs.copilotkit.ai/coagents/concepts/coagent-state> | <https://docs.copilotkit.ai/coagents/concepts/coagent-state>、<https://docs.copilotkit.ai/coagents/advanced/state-streaming>（现行 shared-state 页面内容）、<https://docs.copilotkit.ai/langgraph-python/shared-state> |
| 方向/所有权 | **one-way UI → agent**；UI-owned、read-only；agent 无 setter、无写回工具（`shared-state/agent-readonly` 页面明确）；入口 `useAgentContext`（v1 `useCopilotReadable`） | **two-way UI ↔ agent execution**；由 agent 执行状态维护，LangGraph state 为基础；`useAgent` 读取 `agent.state`，`agent.setState` 从 UI 写入；agent 节点/工具可更新 state，前端可订阅回显 |
| 进入 agent 的形态 | `RunAgentInput.context`（`AGUIContext` entries，`description`+JSON string `value`）；LangGraph custom graph 位于 `state["copilotkit"]["context"]`；`CopilotKitMiddleware`/agent 指令负责注入 prompt；未接线框架可静默丢弃 | `agent.state`/LangGraph state；UI `setState` 写入的 state 通过 run input state 送达，agent 在“next run”读取（官方 shared-state 页面）；agent 可修改并在运行中同步回 UI |
| 典型内容 | 当前页面/当前用户/选中项/最近活动等“用户在做什么/看什么”的 UI 事实（官方示例：userName、timezone、recentActivity、colleagues、selected record） | Agent 自己的任务状态、进度、中间结果、需要 UI 展示/交互的工作数据（官方示例：planner/notes/document、state streaming 的 `document` 等） |
| 安全语义 | 官方明确 entries are **untrusted input**：不能证明请求者身份；认证用户、workspace、tenant 等权限事实必须由服务端提供并和指令隔离（`shared-state/agent-readonly`） | 由 agent/后端持久化/运行时管理；是否持久化取决于 framework checkpointer / CopilotKit Intelligence 等（见 `<https://docs.copilotkit.ai/threads-lifecycle.md>`） |

### 3.2 关系结论

- **不是同一份数据**：context 是 UI 提供给 agent 的只读输入；shared state 是 agent 的执行/业务状态。官方没有说 `useAgentContext` 会写入或替换 `agent.state`，也没有说 `agent.setState` 会自动变成 frontend context；二者需要在 agent 代码/中间件中各自读取/合并（`shared-state/agent-readonly`：context has no setter/no tool to write back；shared-state 页面：UI writes with `agent.setState`, agent reads next run）。
- **在 LangGraph 运行时对象里可同居但语义不同**：自定义 LangGraph 图继承 `CopilotKitState` 后，前端 context 作为 `state["copilotkit"]["context"]` 进入 state 对象；这并不把它变成 agent 可写业务状态，也不代表 context 与业务 state 同一生命周期或同一所有权；它仍是每次 run 携带的 UI 只读输入（`shared-state/agent-readonly`、`agent-app-context`）。`create_agent` + `CopilotKitMiddleware` 的情况下则把 entries 加进 prompt，而不是取代 agent 自己的 state（`agent-app-context`）。
- **更新时机不同**：UI context 由 React 状态驱动注册表，随每次 run 发送（官方 “sent with every run”）；shared state UI 写入官方明确“agent reads the new state on its next run”，要立即运行需 `copilotkit.runAgent({ agent })`（shared-state 页面）。两者都不是“点击即无条件修改后端正在进行的模型调用/持久状态”的承诺。

## 四、工具实时业务读取

### 4.1 Frontend Tool：官方明确可以读取即时浏览器/组件状态

- 官方 Frontend Tools 页面：<https://docs.copilotkit.ai/frontend-tools>（另有 `agent-spec/frontend-tools`）。
  - `useFrontendTool` 注册的 handler **在用户浏览器执行**；“Because the handler runs in the browser, it has direct access to component state, browser APIs, and any third-party UI library the page already uses”，可读取/修改 React state、localStorage/sessionStorage/cookies、触发 UI 更新等。
  - 官方使用场景明确列出“Read or modify React component state”“Access browser APIs like localStorage, sessionStorage, or cookies”等。
  - handler 的返回值会作为 tool result 发给 agent（“Its return value is sent back to the agent as the tool result so the model can reason about what happened”）。
  - 能支持的结论：**如果工具本身是 frontend tool**，它在被 agent 调用的那一刻在浏览器运行，可以即时读取当时组件状态/浏览器状态，不需要每次点击都把全量状态推给后端。
  - 不能推出：frontend tool 读取的值会自动进入后端 agent state 或持久化；也不能推出所有工具都是 frontend tool。

### 4.2 后端/agent 工具与 context 的边界

- 官方 context 文档说明的是“context 随 run 交付给 agent”（`RunAgentInput.context`、`state.copilotkit.context` 或 prompt），并要求 agent/middleware 在 run 中消费它（`agent-app-context`、`shared-state/agent-readonly`）。官方文档**没有**提供“后端工具执行中实时回调/拉取当前 React 页面状态”的通用客户端 context 查询 API；没有“每次 UI 点击都向后端工具推送”的机制描述。
- 官方 shared state 页面也明确了 run 语义：UI 写 `agent.setState` 的值“agent reads the new state on its next run”；要立即触发新 run 需 `copilotkit.runAgent({ agent })`，且 runAgent 会带上前端 tools 和 context（<https://docs.copilotkit.ai/coagents/advanced/state-streaming>；programmatic-control 页面同样说明 runAgent 是 chat 和代码触发的同一入口）。
- 因此，若一个后端工具要读取“实时业务数据”，官方文档能支持的做法是：在工具中调用业务后端/API/数据库等权威数据源（这是工具实现自己的职责，CopilotKit 文档不定义业务读取器）；或者将读取浏览器即时状态的逻辑做成 frontend tool（handler 直接访问浏览器状态）；**不能只靠“前端 `useAgentContext` 会实时刷新”推导出后端工具在任意执行时刻都能看到最新 UI 状态**，因为 context 的官方交付口径是每次 run 的 input，而同一 run 中的后端工具不会自动重新拉取前端组件状态。

## 五、HITL 恢复上下文

### 5.1 官方两种 HITL 模式的上下文语义

来源：<https://docs.copilotkit.ai/langgraph-python/human-in-the-loop>、<https://docs.copilotkit.ai/langgraph-python/human-in-the-loop/interrupt-flow>、<https://docs.copilotkit.ai/langgraph-python/programmatic-control>。

| 模式 | 谁触发暂停/流程 | resume 与上下文语义 | 能/不能支持 |
| --- | --- | --- | --- |
| `useHumanInTheLoop`（tool-based） | **LLM** 调用前端注册的 HITL tool；前端 `render` 展示组件并调用 `respond(user answer)`；agent 看到用户答案作为 tool result 后继续 | 官方：“When the LLM calls that tool, CopilotKit routes the call through your `render` function, which shows a custom component and calls `respond` with the user's answer. The agent sees the answer as the tool result and continues from there.”（HITL Overview） | 能支持：暂停点是前端 tool，用户答案是明确 tool result，agent 原有对话/执行状态继续；不要求把 UI 每个点击都推到后端。不能支持：用户答案会自动覆盖 agent 的任意业务 state（它是 tool result，由 agent 代码决定如何使用）。 |
| `useInterrupt`（agent-paused，LangGraph `interrupt()`） | **agent 代码**在节点/工具中调用 `interrupt(payload)`；run 在服务端暂停/冻结；客户端 `useInterrupt` 渲染 `render`，调用 `resolve(payload)` 恢复 | 官方 interrupt-flow：“The run is frozen server-side until the client resolves the interrupt with a payload. Then the run resumes, and the agent receives that payload as the answer.”；`interrupt()` 的 payload 是“pause-time context the UI needs to render”；`resolve(result)` 的返回值回到 `interrupt()` 返回值（或标准 AG-UI interrupt 的 resume payload）；标准 flow 的 `resolve/cancel` 不带 metadata；custom-event flow 通过 `forwardedProps.command.resume` 恢复；多 interrupt 累积到全部解决才提交 resume | 能支持：HITL 暂停期间服务端保留 run 的既有上下文；恢复用**显式用户 payload**，前端 UI 渲染依赖 interrupt payload（pause-time context）；不需要用户每次点击都重启一个后端 run。不能支持：官方没有说暂停期间前端 `useAgentContext`/`agent.state` 的新值会自动替换/合并到已冻结的 agent state；context 仍按 run 输入携带（若 resume 走 `copilotkit.runAgent`，官方 programmatic-control/shared-state 页面说明 run 会携带前端 tools/context）。 |

### 5.2 对“恢复上下文”的准确说法

- 可以确认：`useInterrupt` 的 run 是 server-side frozen，agent 的既执行上下文保留；用户答案通过 `resolve(payload)` 明确送回；`interrupt()` 的 payload 只承诺作为“pause-time context”给前端渲染，不保证是整个 agent state。
- 可以确认：`useHumanInTheLoop` 把用户答案作为 tool result 回给 agent，后续继续遵循同一 agent 执行链路。
- 不能确认/不能过度推断：
  - 官方没有声称“暂停期间前端任何组件状态变化会自动实时同步到该暂停 run 的服务端上下文”；context 文档的交付单位是每次 run 的 context input。
  - 如果应用在 HITL 恢复时通过 CopilotKit 触发新 run，官方说明 run 会带上前端 tools/context（shared-state/programmatic-control）；但具体恢复是否重新读取 `useAgentContext` 取决于恢复路径/框架接线，官方没有给出所有框架统一的“resume 自动合并最新 UI context”契约；应用若需要最新业务事实，仍应在 resume 或 agent 工具中显式读取/校验权威数据源。

## 六、页面/任务隔离

官方相关资料：<https://docs.copilotkit.ai/reference/v2/hooks/useAgent>、<https://docs.copilotkit.ai/teams/langgraph-python/headless-threads>、<https://docs.copilotkit.ai/threads-lifecycle.md>、<https://docs.copilotkit.ai/reference/v2/hooks/useAgentContext>、<https://docs.copilotkit.ai/shared-state/agent-readonly>。

1. **组件/页面生命周期隔离**：`useAgentContext` 在组件 mount 时注册、unmount 时自动移除（官方 “automatically removed when the component unmounts”）；“current record context disappears when you leave the page”是官方列出的使用场景之一。多个 `useAgentContext` 调用可来自不同组件且同时可见。能支持：页面/组件卸载可自动撤销该组件注册的 context；能限制到该页面组件的 context 生命周期。不能支持：卸载/切换本身对所有历史消息、旧 run 的上下文或后台持久化状态做业务隔离；官方没有“页面切换自动清理后端 agent state/旧 context”的承诺。
2. **agentId 隔离**：`useAgent` 同一 `agentId` 的调用共享一个 runtime agent；“Every `useAgent` call with the same `agentId` shares one runtime agent. If each call sets its own `threadId` on that agent, the calls overwrite each other's thread.”；同一 provider 下不同 `agentId` 可对应不同 runtime agent；`useInterrupt` 的 `agentId` 必须匹配注册 agent，否则 interrupt 不会触发。
3. **thread/threadId 隔离**：需要多个线程实例时，`useAgent({agentId, runtimeAgentId, threadId})` 三者必须同时提供；官方说明这是 per-thread private proxied agent，适用于“one open tab per thread”；部分组合是类型错误，因为 runtime agent 是 singleton，直接在同一个 agentId 上挂不同 threadId 会互相覆盖。`threads-lifecycle.md` 说明 thread 持有独立 `threadId`/事件历史；CopilotKit threads 与 LangGraph checkpointer 是两层不同持久化，仅通过 `threadId` 关联，CopilotKit rename/archive/delete 不自动改框架 store。
4. **用户/租户隔离**：Intelligence 的 threads 通过服务端 `identifyUser(request)` 绑定认证用户；官方警告静态 `identifyUser` 只适合单用户 demo，多用户必须每请求解析认证用户，否则共享 thread scope（`threads-lifecycle.md`）。这是 thread 层的身份/用户隔离，不是“业务任务隔离”本身。
5. **未内置“任务/页面”语义**：官方文档中没有 task/page 这类业务对象的内置隔离契约；要实现“不同任务/页面各自上下文、不串任务”，应用需自行：
   - 以组件挂载范围注册/注销页面级 `useAgentContext`（卸载自动移除）；
   - 为任务/页面映射独立 agentId/threadId（按官方 `useAgent`/thread 规则，避免同一 runtime agent 多 thread 相互覆盖）；
   - 在服务端对 task/tenant/workspace 权限做校验，不要依赖 frontend context 证明身份（官方明确 entries untrusted，tenant/workspace/auth 以服务端为准）。
6. **安全边界**：`shared-state/agent-readonly` 官方警告：每条 entry 只是前端声称（“a claim your frontend made, and a user can change it... never proves who is making the request”）；授权事实（authenticated user、workspace、tenant）必须取自服务端，若构建 prompt，需与自身指令隔离，防 prompt injection。对页面/任务隔离而言，前端 context 只能作为 UI 提示性事实，不能作为跨任务访问授权或隔离的唯一依据。

## 七、是否证明“每次点击都应推送”或“只需请求时同步”？

### 7.1 对两个命题的逐条判定

| 命题 | 官方文档能支持的部分 | 官方文档不能支持/未规定的部分 | 判定 |
| --- | --- | --- | --- |
| A. “每次点击/每次 UI 变化都应立即推送到后端 agent” | `useAgentContext`/`useCopilotReadable` 的值变化会刷新客户端 runtime context；官方要求 context 在每次 run 发送；`useFrontendTool` handler 能在调用时读取浏览器即时状态；`useAgent.setState` 可写共享状态 | 没有“每次点击/每次 render 发一次 HTTP/WebSocket 请求”的通用协议或要求；shared state 页面明确 `setState` 的更新由 agent 在 **next run** 读取，要立即 run 需显式 `runAgent`；HITL 暂停期间也无“每点击推送”的官方保证；官方只把 context 定义为 run input 的条目 | **不能证明**。官方支持“客户端 context 保持最新、每次 run 携带”，不支持“每次点击都必须实时推送后端”。 |
| B. “只需用户发起请求时同步即可” | context 的官方交付单位是 run/turn input（“sent with every run”；`RunAgentInput.context`）；`agent.setState` 明确 next run 才被 agent 读取；`useAgentContext` 在组件生命周期内持有值，run 时读取当前注册条目 | 官方未说“只在第一次请求时同步一次就够”；每次 run 会重新携带当前注册 context；HITL/长任务中途如果用户改变页面/组件状态，该变化只保证在**下一次 run** 输入中被携带（是否在该 run 中需要取决于应用/框架接线）；官方没有“运行中自动同步前端变化到后端”的通用承诺 | **不能证明“只在首次请求同步一次足够”**；更准确是**run/请求边界发送**（每次 run 带当前 context），而非“只在某一次请求时同步”。 |
| C. 官方明确能够证明的折中结论 | 官方模型 = **客户端动态注册/刷新（组件生命周期内）；每次 run/turn 携带当前已注册 context；shared state UI 写入 next run 生效，显式 runAgent 可立即触发；frontend tool 可在被调用时读取浏览器当前状态；HITL 通过显式用户答案 resume，服务端 run 冻结保留上下文** | 不能把客户端“reactive update”字样夸大为“后端实时推送协议”；不能把 HITL 的 pause-time payload 夸大为“全量 UI context 自动合并”；不能把 context 当作授权/任务隔离事实 | **官方支持“run/请求边界同步 + 客户端组件生命周期管理”，不支持“每次点击必推”；也不支持把“仅首次请求同步”当作通用合同。** |

### 7.2 不可过度推断的边界

- `useAgentContext` 参考页写“the agent immediately sees the updated value”，但同页及 read-only context 页把交付定义为“sent to the agent with every run”；官方没有给出事件级（per click/per state mutation）网络传输保证。因此不能引用这句话证明“每次点击都必须实时推送”。
- 官方 shared state 页面写 `agent.setState` “agent reads the new state on its next run”；这句话**仅直接适用于 shared state 写入**，不能反过来否定 `useAgentContext` 在 run input 中每次附带当前 context，也不能证明 context 是持久后端状态。
- LangChain `CopilotKitMiddleware`、ADK instruction provider 等是框架接线；官方明确列出的“未接线时 context 可能被静默丢弃”的框架（Microsoft Agent Framework/CrewAI Flows/Pydantic AI）说明 context 不是自动全局生效，应用必须核对 agent 实际读取路径。
- HITL 的 `interrupt()` payload 是“pause-time context”给 UI 渲染；用户 `resolve(payload)` 是应用自定义的 return-side contract；官方不保证 payload 会包含/替代完整 agent state，也不保证前端当前所有 context 在暂停期间自动进入该 run。

## 八、对本项目的简短启示

结合本项目 `<PROJECT_ANALYSIS>/workspace-state-lifecycle-analysis.md` 的现状（前端 `workspace.buildContext()` 在 `/chat`、匹配归属的 `/confirm`、`/frontend-tool-result` 发送时附带；页面/任务本地状态不实时发送；每轮 SYSTEM 在轮首构造；`get_workspace_state` 以 run 绑定 context 的 taskId/page + 实时 DB/Redis 读取）：

1. **“请求/轮次边界同步 workspace context”是主流且可辩护的默认设计**：CopilotKit 官方同样把 UI context 作为每次 run 的输入，而不是定义每次点击推送协议；本项目无需要求每次页面点击都向后端推送。当前真正需要审视的是“上下文变化后下一次 run/turn 是否拿到最新 context”，而不是“每次点击有没有发请求”。
2. **必须区分“前端只读 context”与“后端 agent/run 私有状态”**：前端 context 只能作为 UI 事实提示，且是 untrusted；任务/租户/权限、已保存/已确认事实应从后端权威来源读取（本项目 `get_workspace_state` 用 DB/Redis 查询业务事实的方向正确；但它读取的 taskId/page 来自 run context，若 run context 陈旧，需在刷新/切换/恢复路径刷新或重新读取，不能把前端 context 当作权威事实或授权依据）。
3. **HITL/挂起恢复要显式处理上下文与决议**：暂停/恢复应保留服务端 run 上下文，用明确用户裁决 payload 恢复；如果恢复后页面/任务可能已变化，应在恢复入口重新核对服务端权威任务/页面事实（或通过本次恢复请求携带并校验当前 workspace context），不要假定暂停期间的每次 UI 变化都已实时进入旧 run。
4. **页面/任务隔离应由应用显式建模**：CopilotKit 只提供组件注册/注销、agentId、threadId/用户 thread scope 等机制；若参照其设计，需用组件挂载范围注册 context、按任务/会话映射独立 run/agent/thread、服务端校验身份，不能依赖全局 context 列表或前端字段实现隔离。
5. **工具读取实时业务数据要按工具位置选择权威来源**：浏览器即时状态适合用 frontend tool handler 读取；后端工具要读业务实时数据应调用后端权威 API/数据源；不要把“每次 run 携带的 context（运行开始时的快照）”当作运行中任意时刻的后端实时查询结果。

## 九、官方资料清单

1. `useCopilotReadable`（v1，deprecated）：<https://docs.copilotkit.ai/reference/v1/hooks/useCopilotReadable>、<https://docs.copilotkit.ai/reference/hooks/useCopilotReadable>
2. `useAgentContext`（v2）：<https://docs.copilotkit.ai/reference/v2/hooks/useAgentContext>、<https://docs.copilotkit.ai/reference/react-native/hooks/useAgentContext>
3. Frontend Data 指南：<https://docs.copilotkit.ai/direct-to-llm/guides/connect-your-data/frontend>
4. Agent Read-Only Context：<https://docs.copilotkit.ai/shared-state/agent-readonly>、<https://docs.copilotkit.ai/langgraph-python/shared-state/agent-readonly>、<https://docs.copilotkit.ai/langgraph-typescript/shared-state/agent-readonly>
5. Agent App Context：<https://docs.copilotkit.ai/langgraph-python/agent-app-context>、<https://docs.copilotkit.ai/ms-agent-python/agent-app-context>
6. CoAgents / Shared State / State Streaming：<https://docs.copilotkit.ai/coagents/concepts/coagent-state>、<https://docs.copilotkit.ai/coagents/advanced/state-streaming>、<https://docs.copilotkit.ai/langgraph-python/shared-state>
7. Frontend Tools：<https://docs.copilotkit.ai/frontend-tools>、<https://docs.copilotkit.ai/agent-spec/frontend-tools>
8. Human-in-the-Loop Overview / Interrupt Flow / Programmatic Control：<https://docs.copilotkit.ai/langgraph-python/human-in-the-loop>、<https://docs.copilotkit.ai/langgraph-python/human-in-the-loop/interrupt-flow>、<https://docs.copilotkit.ai/langgraph-python/programmatic-control>
9. `useAgent` / Threads：<https://docs.copilotkit.ai/reference/v2/hooks/useAgent>、<https://docs.copilotkit.ai/teams/langgraph-python/headless-threads>、<https://docs.copilotkit.ai/threads-lifecycle.md>
10. v1 → v2 迁移指南：<https://docs.copilotkit.ai/migrate/v2>
