# AG-UI 与 CopilotKit：共享状态、前端/后端工具与 HITL 同步原始证据

- 调研日期：2026-12-23（Asia/Shanghai）
- 调研范围：仅公开官方文档（`docs.ag-ui.com`、`docs.copilotkit.ai`）与 npm 包元数据（`unpkg.com`）；未安装/运行 SDK，未操作浏览器，未修改任何生产代码、测试或文档索引（仅新增本文件）。
- 目的：回答“`get_workspace_state` 放在后端工具还是前端工具、前端是否需持续刷状态”，以及 AG-UI 的 `STATE_SNAPSHOT`/`STATE_DELTA`、事件/工具/人协同与 CopilotKit 的 `useCoAgent`/shared state/`useFrontendTool`/远程 agent 各自负责什么；区分**后端 agent 权威状态、前端 UI 本地状态、工具执行位置、同步方向与时机**，并保留可复核的版本、URL、关键原文与无法证明项。
- 实际写入文档：`<WORKTREE>/docs/research/workspace-state-ai-tools-2026-12-23/raw-agui-copilotkit.md`
- 调研对象 worktree：`<WORKTREE>`（只读代码与文档；仅新增本调研文档）

## 1. 版本与证据口径（避免旧版 API 混写）

| 项 | 2026-12-23 实际观测 | 说明 |
|---|---|---|
| AG-UI 协议规范版本 | 文档站分 `spec/1.0/`（行为规范，1.0）与 `spec/draft/`（草案）；`https://docs.ag-ui.com/llms.txt` 同时列出两者 | 本文结论优先取 **spec 1.0** 的 MUST/MUST NOT 措辞；`concepts/` 页属解释性文档，单独标注；draft 页未采用为结论 |
| `@ag-ui/core` npm | `1.0.6`，`package.json` 内含 `"agui": {"protocolVersion": "1.0"}`（`https://unpkg.com/@ag-ui/core/package.json`） | 与 spec 1.0 对齐 |
| `@ag-ui/client` npm | `1.0.6`，同样声明 `protocolVersion: "1.0"`；依赖 `@ag-ui/core 1.0.6`、`fast-json-patch ^3.1.1`（`https://unpkg.com/@ag-ui/client/package.json`） | 客户端 SDK 版本基准 |
| `@copilotkit/react-core` npm | `1.93.1`；`exports` 同时含 v1 根入口与 `./v2`（`./v2`、`./v2/headless`、`./v2/generative-ui` 等）；依赖 `@ag-ui/client 1.0.5`、`@ag-ui/core 1.0.5`（`https://unpkg.com/@copilotkit/react-core/package.json`） | 当前文档主推 **v2 hooks**（`useAgent`、`useFrontendTool`、`useAgentContext` 等，均从 `@copilotkit/react-core/v2` 导入）；v1 的 `useCopilotAction`、`useCoAgent` 仍在文档中 |
| CopilotKit 旧版 hook | `useCoAgent` 参考页（`/reference/hooks/useCoAgent`）明确标注 **v1**：“`useCoAgent` is still supported, but we recommend migrating to `useAgent` from the v2 API.” | 本文凡涉及 `useCoAgent` 处均按 v1 口径记录；不把 v1 与 v2 行为混写 |
| AG-UI 概念页里的 CopilotKit 示例属旧写法 | `concepts/state` 的 “CopilotKit Implementation” 段使用 `useCoAgent({ name, initialState })` + `copilotkit_emit_state(config, tool_state)` | 这是概念页的示意代码（v1 命名），不能当作当前 v2 的 API 契约；当前 v2 用 `useAgent` + `agent.setState`（见 §3.5） |
| CopilotKit 文档入口 | `https://docs.copilotkit.ai/llms.txt` 列出 curated 索引；关键页：`/shared-state`、`/frontend-tools`、`/server-tools`、`/human-in-the-loop`、`/concepts/which-hook`、`/concepts/architecture`、`/agentic-protocols/ag-ui`、`/backend/self-managed-agents` | 见 §2 完整清单 |
| 文档形态差异 | `docs.ag-ui.com` 每页同时提供渲染页与 `.md` 文本页（本次部分抓 `.md` 原文）；`docs.copilotkit.ai` 本次抓渲染页文本 | 所有摘录均为 **2026-12-23** 抓取结果；文档会变动，引用须带日期 |

## 2. 官方页面清单（URL 与访问日期）

以下均访问于 **2026-12-23**。

**AG-UI（`docs.ag-ui.com`）**

1. [Core architecture](https://docs.ag-ui.com/concepts/architecture) — 概念层：组件、RunAgentInput 与事件流
2. [Events](https://docs.ag-ui.com/concepts/events) — 事件类型总表、StateSnapshot/StateDelta/MessagesSnapshot
3. [State Management](https://docs.ag-ui.com/concepts/state) — 状态同步方法、JSON Patch、HITL 协作
4. [Tools](https://docs.ag-ui.com/concepts/tools) — 后端定义工具 vs 客户端定义工具、Tool Call 生命周期
5. [Interrupts](https://docs.ag-ui.com/concepts/interrupts) — interrupt 生命周期、resume 契约、server-owned tool execution
6. [Spec 1.0 · Architecture](https://docs.ag-ui.com/spec/1.0/architecture.md) — run 为交互单位、唯一通道
7. [Spec 1.0 · Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input.md) — `RunAgentInput` 各字段义务（`messages`/`tools`/`context`/`state`/`resume`）
8. [Spec 1.0 · State](https://docs.ag-ui.com/spec/1.0/events/state.md) — `STATE_SNAPSHOT`/`STATE_DELTA`/`MESSAGES_SNAPSHOT` 与跨 run 行为
9. [Spec 1.0 · Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls.md) — 工具调用事件、frontend tools 的跨 run 往返
10. [Spec 1.0 · Snapshots and Deltas](https://docs.ag-ui.com/spec/1.0/basic/patterns/snapshots.md) — snapshot/delta 通用模式与补丁失败处理
11. [Spec 1.0 · Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume.md) — 中断—恢复契约、状态连续性、stateless producer
12. [JS SDK · Core Types](https://docs.ag-ui.com/sdk/js/core/types) — `RunAgentInput`、`Tool`、`Context`、`State`、`AgentCapabilities`
13. [AG-UI llms.txt](https://docs.ag-ui.com/llms.txt) — 文档全量索引
14. [@ag-ui/core package.json](https://unpkg.com/@ag-ui/core/package.json)、[@ag-ui/client package.json](https://unpkg.com/@ag-ui/client/package.json) — 版本证据

**CopilotKit（`docs.copilotkit.ai`）**

15. [Shared state](https://docs.copilotkit.ai/shared-state) — `useAgent` 读写共享状态、state 工具、`useAgentContext`
16. [Frontend Tools](https://docs.copilotkit.ai/frontend-tools) — `useFrontendTool` / `useFrontendTools`，浏览器内执行
17. [Server Tools](https://docs.copilotkit.ai/server-tools) — 后端工具 `defineTool` + `execute`，执行与渲染分离
18. [Human-in-the-loop](https://docs.copilotkit.ai/human-in-the-loop) — `useHumanInTheLoop`（工具式）与 `useInterrupt`（agent 中断式）
19. [Architecture](https://docs.copilotkit.ai/concepts/architecture) — frontend / runtime / agent 三层与 AG-UI
20. [Hook Selection Guide](https://docs.copilotkit.ai/concepts/which-hook) — v2 hooks 分工表
21. [AG-UI Integration](https://docs.copilotkit.ai/agentic-protocols/ag-ui) — CopilotKit 如何使用 AG-UI（工具调用、状态管理）
22. [Self-Managed Agents](https://docs.copilotkit.ai/backend/self-managed-agents) — 远程/自托管 AG-UI agent 直连（`selfManagedAgents`、`HttpAgent`）
23. [useAgent（参考）](https://docs.copilotkit.ai/reference/hooks/useAgent) — v2 agent 实例、state 订阅、`setState`
24. [useCoAgent（参考，v1）](https://docs.copilotkit.ai/reference/hooks/useCoAgent) — v1 共享状态 hook
25. [useFrontendTool（参考）](https://docs.copilotkit.ai/reference/hooks/useFrontendTool) — 前端工具注册生命周期、卸载后调用行为
26. [useAgentContext（参考）](https://docs.copilotkit.ai/reference/hooks/useAgentContext) — 只读上下文（值为 JSON 字符串）
27. [Vue Frontend](https://docs.copilotkit.ai/vue) — `@copilotkit/vue` 存在性与基本接线
28. [CopilotKit llms.txt](https://docs.copilotkit.ai/llms.txt) — 文档索引
29. [@copilotkit/react-core package.json](https://unpkg.com/@copilotkit/react-core/package.json) — 版本证据

## 3. 原始原文摘录与逐项事实

### 3.1 同步方向与时机：AG-UI 只有一个反向消息（run 开始时发一次）

来源：[Spec 1.0 · Architecture](https://docs.ag-ui.com/spec/1.0/architecture.md)

> "AG-UI connects agents to user-facing applications through one channel: an ordered stream of typed events, answered to a single request. Everything the user sees of the agent — text, tool calls, reasoning, state, progress — is in the stream; there is no side channel."

> "The unit of interaction. A consumer opens an exchange with one `RunAgentInput`; the producer answers with events bracketed by the run lifecycle — the requested run, possibly preceded by replayed history; the conversation is a thread of such runs, accumulating messages and state."

同页时序图：`Application->>Agent: RunAgentInput (threadId, runId, messages, tools, state)` → `RUN_STARTED` → … → `RUN_FINISHED (outcome, usage)` → `Application->>Agent: next RunAgentInput (same threadId)`。

来源：[Spec 1.0 · Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input.md)

> "Events flow from producer to consumer. Exactly one message flows the other way: `RunAgentInput`, sent once to open each exchange. Everything the producer knows about the conversation arrives through it."

字段义务（同页）：

- `messages`：**REQUIRED**，"The conversation so far, in order. A producer MUST treat it as the complete history it is being shown — the protocol has no side channel through which earlier turns arrive."
- `tools`："OPTIONAL. The application's own tools — *frontend tools* — offered to the agent for this run: name, description and, where the tool takes arguments, a parameter schema. The application executes them, not the agent; calling one hands control back across the run boundary…"
- `context`："OPTIONAL. Information the application wants in the agent's context, as description–value pairs. It exists to be *injected*: a producer SHOULD make every entry available to the model as part of the run's grounding…"
- `state`："OPTIONAL. The state the run starts from — the consumer's last agreed value, typically what the previous run's state events left behind. An absent `state` means the empty object: nothing has been agreed, and `{}` is nothing. A producer that emits state deltas MUST compute them against this value until its own first snapshot replaces it."
- `forwardedProps`："An application-specific channel passed through to the agent untouched…"

**可支持的事实**：客户端到 agent 之间**没有流式/持续通道**；每次交互只发一条 `RunAgentInput`，`state`、`context`、`tools`、`messages` 都是它的字段，在**开启一次 run 时**一并送达。

### 3.2 `STATE_SNAPSHOT` / `STATE_DELTA` / `MESSAGES_SNAPSHOT` 是 agent→client 的事件

来源：[Spec 1.0 · State](https://docs.ag-ui.com/spec/1.0/events/state.md)

> "State is the value an agent and an application keep in sync — a plan, a form, a document under construction. It travels by the snapshot–delta pattern…"

- `STATE_SNAPSHOT`："Replaces the agent state wholesale. Sent when a delta cannot express the change, or to resynchronise a consumer. A consumer MUST replace its state with `snapshot` — no merging."
- `STATE_DELTA`："Amends the current state with an RFC 6902 patch. The baseline is the consumer's current state: at the start of a run, the input's `state`; after that, whatever the run's own snapshots and deltas have made of it."
- `MESSAGES_SNAPSHOT`："The complete set of messages the producer owns, in order." 并对账规则：同 id 消息原位替换、未见过的消息按 snapshot 顺序追加、snapshot 缺席的 consumer 持有消息被丢弃（**除** activity / reasoning 两类客户端本地材料，且该例外按角色自撤销）。
- 跨 run："State persists across runs on a thread until an event replaces it, and the next run's input carries it back as the starting value — the loop that keeps both sides agreed."
- 消息流（原文 Mermaid）：

```
Agent->>Application: STATE_SNAPSHOT {"draft": {"sections": []}}
Agent->>Application: STATE_DELTA (add /draft/sections/0)
Agent->>Application: STATE_DELTA (replace /draft/sections/0/status)
Agent->>Application: RUN_FINISHED
Application->>Agent: next RunAgentInput (state: the current value)
```

- 安全（原文）："State events are remote writes into application state. An application MUST validate what it reads out of state before acting on it — rendering it, executing it, granting anything because of it — exactly as it would validate any other input that crossed a trust boundary. A producer, in turn, SHOULD NOT put secrets in state: it round-trips through the consumer and back on every run."

来源：[Spec 1.0 · Snapshots and Deltas](https://docs.ag-ui.com/spec/1.0/basic/patterns/snapshots.md)

> "A snapshot carries the whole value. A consumer MUST replace its copy with the snapshot's content — a snapshot is not a merge… Whatever deltas came before it are spent: the snapshot, applied or declined, is the new baseline moment."

> "A producer MAY send a snapshot at any time, and SHOULD send one whenever it cannot guarantee that the consumer's baseline matches its own — after an error, after content a delta cannot express, or at the start of a run that continues an old thread."

> "A delta applies against the consumer's current value: the last snapshot as amended by every delta since. For state, the value a run starts from is the input's `state`, or the empty object when the input carried none."
> "A producer MUST NOT send a delta for a value it has given the consumer no baseline for."
> "The consumer MUST NOT keep a partially applied result — RFC 6902 application is atomic."；失败要告警并"MAY continue with its prior value rather than failing the run"；`test` 失败同属此类；之后由 producer 用 snapshot 重新同步。

来源：[Concepts · State Management](https://docs.ag-ui.com/concepts/state)（解释性）

> "State management is a core feature of the AG-UI protocol that enables real-time synchronization between agents and frontend applications."
> "In AG-UI, state is a structured data object that: 1. Persists across interactions with an agent 2. Can be accessed by both the agent and the frontend 3. Updates in real-time as the interaction progresses…"
> "This shared state architecture creates a bidirectional communication channel where: - Agents can access the application's current state to make informed decisions - Frontends can observe and react to changes in the agent's internal state - Both sides can modify the state, creating a collaborative workflow"
> "When a frontend receives a `STATE_SNAPSHOT` event, it should replace its existing state model entirely with the contents of the snapshot."
> "Frontends should apply these patches in sequence to maintain an accurate state representation. If inconsistencies are detected after applying patches, the frontend can request a fresh `STATE_SNAPSHOT`."
> 最佳实践："1. **Use snapshots judiciously**… 2. **Prefer deltas for incremental changes**… 3. **Structure state thoughtfully**… 4. **Handle state conflicts**: Implement strategies for resolving conflicting updates from agent and frontend. 5. **Include error recovery**… 6. **Consider security implications**: Avoid storing sensitive information in shared state."

**可支持的事实**：
- `STATE_SNAPSHOT`/`STATE_DELTA`/`MESSAGES_SNAPSHOT` 由 **agent（producer）→ 前端（consumer）** 发出；前端收到 snapshot 是**整体替换**、收到 delta 是在**当前值**上打补丁。
- 前端对状态的改动**没有对应的客户端→agent 状态事件**；按规范只能随**下一次 `RunAgentInput.state`** 回传（"the loop that keeps both sides agreed"）。
- 概念页说 "Both sides can modify the state"，但规范层把"前端修改"落成下一轮 input 的 `state` 字段——不是 run 中途实时上报。

### 3.3 工具：后端 agent 工具 vs 前端（client-provided）工具

来源：[Concepts · Tools](https://docs.ag-ui.com/concepts/tools)（解释性）

> "AG-UI distinguishes between tools that are defined by the agent backend and tools that are provided by the client at runtime. Backend-defined tools stay in the backend agent or framework configuration. Client-defined tools are passed in `RunAgentInput.tools` so the agent can call back into application-specific frontend behavior, such as UI actions, approvals, or user-mediated workflows."

> "`RunAgentInput.tools` is only for these client-provided tools. It is not intended to contain every tool available to the backend agent. If your integration has backend tools, define them in the backend framework or advertise them through agent capabilities instead of sending their schemas from the client."

工具调用生命周期（同页）：`TOOL_CALL_START`（toolCallId/toolCallName）→ `TOOL_CALL_ARGS`（delta 片段）→ `TOOL_CALL_END`；"The frontend accumulates these deltas to construct the complete tool call arguments. Once the tool call is complete, the frontend can execute the tool and provide results back to the agent."；工具结果以 `role: "tool"`、`toolCallId` 绑定的消息回给 agent；失败用 `error` 字段标记。

来源：[Spec 1.0 · Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls.md)（规范层）

> "A tool call is the agent asking for something to be done. When the tool is one the application advertised in its run input, the application executes it — which makes tool calls the protocol's human-in-the-loop core: the agent proposes, the application disposes."

> "A result MAY arrive in the same run as its call — an agent-executed tool — or never arrive in the stream at all: a client-executed tool's result returns to the producer as a tool message in the next run's input instead."

**Frontend tools 一节（原文）**：

> "The `tools` list in run input is the application's: the agent proposes a call, the application executes it. The protocol has no mid-run channel from the consumer, so the answer can only cross a run boundary — which gives the round-trip its shape:"
>
> - "A producer that calls a frontend tool MUST NOT answer it: no `TOOL_CALL_RESULT`, no fabricated tool message. The result is the application's to produce."
> - "The producer finishes the run with the call unanswered. It MUST use the success outcome, or none, and MUST NOT report the run as interrupted — and it SHOULD finish promptly once nothing remains that does not depend on the result. Several frontend calls MAY be left unanswered by one run; the application answers them all at once."
> - "The success outcome's `pendingToolCallIds` names the calls left unanswered, in the order they were made… `RUN_FINISHED` alone does not say whether a run left work for the application… a consumer that needs to know derives it from the stream… and MUST NOT read absence as 'nothing pending'."
> - "After the run finishes, the application disposes of each unanswered frontend call — executing it, or declining it, with whatever consent its own rules require. A thread that continues MUST answer every one of them first: the next run's `messages` carry a tool message per call, keyed by `toolCallId` — a failure is still an answer, as a tool message with `error` set, and a call the user declined is answered by saying so. … An unanswered call leaves the agent mid-thought, and a history with a dangling call is one many models reject outright. Abandoning the thread answers nothing and violates nothing…"

> "A producer SHOULD call frontend tools only from the advertised list; a call naming a tool the input did not advertise is not by itself a protocol violation — what to do with it is the consumer's decision. The producer's own tools, executed agent-side, never needed advertising and answer in-stream via `TOOL_CALL_RESULT`."

> 提示框："A run that stops on a frontend tool call is a completed run, not an interrupted one, and it is not a third kind of ending either."

Security（同页）：

> "Arguments are model-generated and MUST be treated as untrusted input: validated against the tool's declared parameter schema where one was advertised, scrutinised like any untrusted payload where none was…"
> "Applications SHOULD obtain user consent before executing a side-effectful tool call, and MUST NOT represent a call as user-approved when it was not."
> "Tool results are data from wherever the tool got them. A consumer MUST NOT treat text inside a result as protocol material or as instructions carrying the user's authority."

**可支持的事实**：
- 工具分两类：**agent-side（后端）** 与 **client-provided（frontend）**；后者只能经 `RunAgentInput.tools` 广告，前者留在后端的框架/配置里（规范说可经 agent capabilities 广告，不走 `RunAgentInput.tools`）。
- **执行位置不同**：后端工具由 agent 执行、**同一 run 内 in-stream 返回 `TOOL_CALL_RESULT`**；前端工具由应用（浏览器）执行、**结果只能在下一个 run 的 `messages` 里作为 tool message 返回**，中间必然隔一个 run 边界（run 以 success 结束并可选带 `pendingToolCallIds`）。
- 前端工具的执行结果属于客户端数据；规范要求对模型生成参数按 untrusted 校验，且对副作用工具先征得用户同意。

### 3.4 人协同：interrupt / resume 与 server-owned tool

来源：[Concepts · Interrupts](https://docs.ag-ui.com/concepts/interrupts)

> "Agents sometimes need to pause: to get human approval before executing a sensitive action, to request structured input, to wait on an out-of-band policy decision. AG-UI exposes this as an **interrupt-aware run lifecycle** — a terminal model where the run ends with an interrupt outcome, and the client starts a new run carrying per-interrupt responses."

- `RunFinished` 的 `outcome`：省略（旧版，按正常完成）/ `{ type: "success" }` / `{ type: "interrupt", interrupts: [...] }`。
- `Interrupt` 字段：`id` / `reason` / `message?` / `toolCallId?` / `responseSchema?` / `expiresAt?` / `metadata?` / `subagentRunId?`。
- 恢复："The next `RunAgentInput` on the same thread carries a `resume` array"，每项 `{ interruptId, status: "resolved" | "cancelled", payload?, metadata? }`。
- "State at the interrupt boundary"："At the moment of interrupt, the agent must emit any state required for resume via `StateSnapshot` and `MessagesSnapshot` events **before** the `RunFinished` event that carries the interrupt."
- **Server-owned tool execution**（原文）：

> "A producer can mark a tool-bound interrupt with `metadata: { "ag-ui:tool-execution": "server" }` to explicitly identify a server-owned tool. Clients send the user's approval or rejection in `resume` and must not synthesize a tool-result message from that decision. The server provides the actual execution outcome against the original `toolCallId`. The .NET adapter emits this marker for native tool approval requests. Keep this metadata when persisting or restoring pending interrupts. Its absence does not establish tool ownership; existing frontend completion contracts remain unchanged. The marker describes execution ownership to clients and is not an authorization credential: servers must still validate decisions and reject client-supplied results for server-owned tools."

来源：[Spec 1.0 · Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume.md)

> "A run sometimes needs something only the outside world can give it — an approval, a credential, a choice. The protocol has no mid-run channel from the consumer, so the run does not wait: it ends, saying what it is waiting for, and the run that continues from it carries the answers."

> "A run that stopped by calling a frontend tool is the other, ordinary path: it finishes as success, naming the unanswered calls in the success outcome's `pendingToolCallIds`, and the answer rides the next input's messages. A run that stopped because it was *told to* is neither: it ends with the cancelled outcome and asks for nothing."

- 覆盖规则："The resume list MUST cover every interrupt of the run being continued… Coverage is the *consumer's* rule to enforce…"；生产者：`expiresAt` 过期后不能再被"回答"但可被 `cancelled` 放弃。
- 连续性："Thread and state continuity hold across the gap: the resuming run carries the same `threadId`, the accumulated messages, and the state the interrupted run left behind, exactly as any sequential run does."
- producer 可无状态："A producer receiving resume entries treats them as the answers it stopped for. … it is not required to remember the interrupts of a prior run, to compare the list against them, or to keep any state between runs for that purpose. A producer that carries nothing across the gap is conformant."

**可支持的事实**：人协同有两种终点形态——**interrupt outcome**（agent 主动停、等 resume）与**普通成功 run + 未回答的前端工具**（工具式 HITL）；两者都把"人的决定"通过**下一次 run 的 input**（`resume` 或 `messages` 中的 tool message）带回，没有 run 中途的客户端通道。

### 3.5 CopilotKit 共享状态：`useAgent`（v2）/ `useCoAgent`（v1）/ `useAgentContext`

来源：[CopilotKit · Shared state](https://docs.copilotkit.ai/shared-state)

> "Agentic Copilots maintain a shared state that connects your UI with the agent's execution. This shared state lets you: Display the agent's current progress and intermediate results; Update the agent's state through UI interactions; React to state changes in real-time across your application"

> "Use shared state when you want the agent and the user to collaborate through the same application state. The UI shows what the agent writes. The agent reads what the user changes in the UI."

- 读侧（config 模式）："A `BuiltInAgent` built from configuration gets two state tools on every run, `AGUISendStateSnapshot` and `AGUISendStateDelta`. When the model calls one, the runtime sends the update to the frontend, and `useAgent` re-renders."
- 种子："The agent adds the current state to its system prompt only when the state is not empty. Set a starting value from the UI, so the model knows the keys and the shape of each item before its first update:"
- 订阅：`const { agent } = useAgent({ agentId: "…", updates: [UseAgentUpdate.OnStateChanged] });`；"Any time the agent mutates its state, for example via a tool call, the hook fires and your UI re-renders with the new values."
- 写侧（原文）：

> "The same `agent` object exposes a `setState` setter. Calling it from a UI event handler pushes the new value into shared state, and the agent reads it back on its next turn. The UI's writes visibly steer the model."

> "This makes shared state two-way. The UI can also send the agent new inputs, such as preferences, selections, or partial work. These inputs do not go through the chat."

> "The agent reads the new state on its next run. To run it right away, call `copilotkit.runAgent({ agent })` (from `useCopilotKit`) after `setState`. Running through `copilotkit` also sends your frontend tools and context with the run."

- 更新时机与流式（原文）：

> "By default, agent state only updates *between* backend checkpoints, so a long-running tool call appears as one big burst at the end. State streaming copies one tool argument into a state key while the model writes it. The UI shows the answer token by token."
> "State streaming isn't available on this framework yet. The UI gets the agent's state between checkpoints."

- 只读上下文（原文）：

> "When the value is **UI-owned** and the agent should read it but never write it back, such as current user, selected record, or scroll position, reach for `useAgentContext` instead of full shared state. It publishes values as a one-way UI-to-agent channel that auto-unregisters on unmount."

来源：[CopilotKit · useAgent 参考](https://docs.copilotkit.ai/reference/hooks/useAgent)

> "`useAgent` is a React hook that returns an AG-UI `AbstractAgent` instance. The hook subscribes to agent state changes and triggers re-renders when the agent's state, messages, or execution status changes."

> "State Synchronization: State updates via `setState()` are immediately available to both app and agent"

> "Readiness: While the runtime connects, `agent` is a provisional instance and `isReady` is `false`. When the runtime syncs, `agent` changes to the real instance and `isReady` becomes `true`."

来源：[CopilotKit · useCoAgent（v1）](https://docs.copilotkit.ai/reference/hooks/useCoAgent)

> "The `useCoAgent` hook allows you to share state bidirectionally between your application and the agent."
> "`useCoAgent` is still supported, but we recommend migrating to `useAgent` from the v2 API."
> 返回成员：`name` / `nodeName` / `state` / `setState` / `running` / `start` / `stop` / `run`。
> "This reactivity is bidirectional, meaning that changes to the state from the agent will be reflected in the UI and vice versa."

来源：[CopilotKit · useAgentContext 参考](https://docs.copilotkit.ai/reference/hooks/useAgentContext)

> "`useAgentContext` registers a dynamic context object with the active Copilot runtime for the lifetime of the component. The hook adds the context on mount and removes it on unmount, so the agent always sees an up-to-date snapshot of your application state without manual cleanup."

> "Every registered entry reaches the agent as `{ description, value }`, and `value` is a **JSON string** -- not the object or array you passed. The AG-UI protocol types it as a string…"

> "Reactive updates: When the `context` object changes between renders, the agent immediately sees the updated value."

**可支持的事实**：
- CopilotKit 共享状态就是 AG-UI 的 `STATE_SNAPSHOT`/`STATE_DELTA`（agent→UI）加 `RunAgentInput.state`（UI→agent）的封装：UI 侧 `agent.setState(...)` 更新本地 agent 实例的 state；**agent 在下一轮 run 时读到**；要立刻触发就 `copilotkit.runAgent({ agent })`，且该调用会一并发送 frontend tools 与 context。
- 只读的 UI-owned 值建议用 `useAgentContext`（单向、随下一次请求的 context 送达）；其"立即看到"的表述与 AG-UI 只有 run input 通道之间存在时点张力（见 §5）。

### 3.6 CopilotKit 前端工具 / 后端（server）工具 / HITL / hook 分工

**Frontend Tools**（[Frontend Tools](https://docs.copilotkit.ai/frontend-tools)）：

> "A frontend tool is a function that you register in the browser. Your agent can call it, and the function runs in the user's browser. Because the handler runs in the browser, it has direct access to component state, browser APIs, and any third-party UI library the page already uses. That's how an agent can 'reach into' the app: update React state, trigger animations, read `localStorage`, pop a toast, or steer the user's view."

> "The handler receives the parsed, type-safe parameters and can do anything the browser can: update state, call an API, touch the DOM. Its return value is sent back to the agent as the tool result so the model can reason about what happened."

- config 模式："A `BuiltInAgent` built from configuration merges the request's tool definitions into the tool list it hands the model, so the agent declares none of its own. A tool registered with `useFrontendTool`, or a component registered with `useComponent`, reaches the model by name with no extra wiring."
- 命名冲突："Keep the `useComponent` name distinct from every tool in `config.tools`. The runtime layers the configured tools over the forwarded ones, so a shared name resolves to the backend tool and the component never renders."
- 动态列表：`useFrontendTools(list, deps)`——"A tool that leaves the array is unregistered. A tool that joins the array is registered. A re-render that produces an equal list does not re-register anything."

**useFrontendTool 参考**（[参考页](https://docs.copilotkit.ai/reference/hooks/useFrontendTool)）：

> "`useFrontendTool` registers a client-side tool with CopilotKit at component scope. When the agent decides to call the tool, the provided `handler` function executes in the browser."
> "Mount/Unmount lifecycle: The tool and its optional render component are registered on mount. On unmount, the hook removes the tool. The render component stays registered, so past tool calls still render in the chat history."
> "Calls after unmount: If the agent calls the tool after it was removed (for example, the component unmounted while the run was in flight), CopilotKit answers the call with a `Tool not found` error result and reports a `TOOL_NOT_FOUND` error, so the conversation can continue. This applies only to tools that were sent to the agent for that run…"
> 条件可用：`available: isAdmin`（示例："Conditionally Available Tool"）。

**Server Tools**（[Server Tools](https://docs.copilotkit.ai/server-tools)）：

> "Server tools are functions that run on your backend that the Built-in Agent can invoke."

> "`execute` runs on your server, so it can reach secrets, a database, or an internal service. It cannot touch the DOM, component state, or anything else in the page. When the action itself belongs in the browser, register it as a frontend tool instead."

> "Rendering is separate from executing. A server tool's call still streams to the browser, so you can give it UI with a render-only registration under the same tool name while `execute` keeps running on the server."

> "A server tool also wins any name collision with a frontend tool: define `getWeather` on both sides and the model only ever sees the server one, so the frontend handler never fires. Give each side a distinct name when both need their own."

> "`AGUISendStateSnapshot` and `AGUISendStateDelta` are injected for you whenever the Built-in Agent makes the model call itself. If you define a tool with either name, the built-in tool replaces it, and your `execute` never runs."

**HITL**（[Human-in-the-loop](https://docs.copilotkit.ai/human-in-the-loop)）：

| Pattern | "Who decides to pause?" | Backend surface |
|---|---|---|
| `useHumanInTheLoop` | "The **LLM**, by calling a registered client-side tool" | "A frontend-only tool description (Zod schema + `render`)" |
| `useInterrupt` | "Your **agent code**, at a step that must stop for a person" | "An interrupt your agent emits, for example LangGraph `interrupt()` or Mastra `suspend()`" |

> "Pick `useHumanInTheLoop` when the pause is an *agent-initiated* decision (the model chose to ask the user)… Pick `useInterrupt` when the pause is a checkpoint in your agent code…"

**Hook 分工**（[Hook Selection Guide](https://docs.copilotkit.ai/concepts/which-hook)）：

| Hook | 用途（原文摘要） |
|---|---|
| `useFrontendTool` | "Give the agent a client-side tool to call (run logic in the browser), with optional inline UI." |
| `useRenderTool` | "Render the UI for a specific tool call by name (typed), without defining the tool's handler." |
| `useDefaultRenderTool` | "Provide one wildcard renderer for any tool call that has no specific renderer." |
| `useComponent` | "Register a React component as a frontend tool that the agent calls to show it." |
| `useHumanInTheLoop` | "Pause the agent on a tool call and wait for the user to approve, edit, or supply input." |
| `useInterrupt` | "Handle an agent-initiated interrupt and resume execution once the user responds." |
| `useRenderToolCall` | "Get a render function for tool calls to drive your own custom chat surface (headless)." |

> "The tool call can come from your frontend or from the agent. So you can pair a backend tool with `useRenderTool` and never write a handler on the client."

**可支持的事实**：前端工具运行在浏览器、可直接触达组件状态与浏览器 API，但 handler 只存在于注册它的组件生命周期内（卸载即注销）；后端工具在服务端 `execute`、可触达密钥/数据库/内部服务，但不能触达 DOM/组件状态；执行与渲染解耦（后端工具也能用 `useRenderTool` 渲染）。

### 3.7 CopilotKit 架构与远程 agent

来源：[CopilotKit · Architecture](https://docs.copilotkit.ai/concepts/architecture)

> "CopilotKit is a three-layer stack (frontend, runtime, agent) connected by the open AG-UI event protocol."
> "Runtime. A request handler mounted in your app server… Brokers auth, tool calls, and the AG-UI stream."
> "Bidirectional: users send input, agents respond, agents pause for human-in-the-loop input, frontends expose frontend tools the agent can invoke."
> 端到端流程："The frontend agent API posts to your runtime endpoint. / Runtime opens an AG-UI session with the configured agent. / Agent emits text, tool calls, and state updates as AG-UI events. / Runtime streams the events back; the frontend renders them in real time. / If the agent calls a frontend tool, the runtime relays the request, your browser handler runs, and the result flows back to the agent."

来源：[CopilotKit · AG-UI Integration](https://docs.copilotkit.ai/agentic-protocols/ag-ui)

> "CopilotKit uses AG-UI to abstract the connection between your applications and the AI Agents that power your copilots."
> "Frontend Tool Calls: When an agent needs to use a tool that's integrated into the frontend application, AG-UI events handle this interaction."
> "State Management: The AG-UI protocol includes events for managing shared state between the frontend and the agent. CopilotKit can then use these events to keep the application's UI and the agent's state synchronized in real-time."

来源：[CopilotKit · Self-Managed Agents](https://docs.copilotkit.ai/backend/self-managed-agents)

> "If you host and secure your own AG-UI agent, the frontend can call it directly, without the CopilotKit runtime. Use `selfManagedAgents` in production."
> 示例：`new HttpAgent({ url: "https://agents.example.com/support" })` 放入 `<CopilotKit selfManagedAgents={{ "support-agent": supportAgent }}>`。
> "Because the requests don't pass through the CopilotKit runtime, the runtime's server-side auth, middleware, and routing do not apply. Your agent endpoint must authenticate and authorize every request."
> 对照表：`selfManagedAgents`（生产、自管 agent、Auth 自负、不经 runtime 中间件）vs `agents__unsafe_dev_only`（本地开发/原型）；"`selfManagedAgents` wins on a key collision"。

来源：[CopilotKit · Vue Frontend](https://docs.copilotkit.ai/vue)

> "`@copilotkit/vue` provides Vue 3 components and composables for CopilotKit."（示例使用 `CopilotKitProvider` / `CopilotChat`，从 `@copilotkit/vue/v2` 导入；runtime 独立进程、通过 `runtime-url` 连接）

**可支持的事实**：CopilotKit 把 agent 连接统一抽象到 AG-UI；runtime 在中间转发（含前端工具调用与 AG-UI stream），而 `selfManagedAgents` 让浏览器直连自托管的 AG-UI agent（`HttpAgent`），此时 runtime 的鉴权/中间件/路由不生效、由 agent 端点自己认证授权。

## 4. 直接回答

### 4.1 权威状态、UI 本地状态与同步方向/时机

**可支持结论（规范层直接支持）**：

- **AG-UI 的“状态”是双方约定的共享值，agent 读到的起点是“consumer's last agreed value”**：
  > "The state the run starts from — the consumer's last agreed value, typically what the previous run's state events left behind. An absent `state` means the empty object…"
- **agent→前端**：`STATE_SNAPSHOT`（整体替换）/ `STATE_DELTA`（RFC 6902 补丁，基线=consumer 当前值）/ `MESSAGES_SNAPSHOT`（对话快照）。
- **前端→agent**：没有对应的状态事件；按规范“Exactly one message flows the other way: `RunAgentInput`, sent once to open each exchange”。前端的修改只在**下一次 run 的 input.state** 回到 agent；`spec/1.0/events/state` 的时序图直接画出 `Application->>Agent: next RunAgentInput (state: the current value)`。
- **安全性由 consumer 承担校验**：state 事件是“remote writes into application state”，应用必须校验后再渲染/执行/授权；producer 不应把 secrets 放 state（它每一轮都要经客户端往返）。
- **CopilotKit v2**：UI 通过 `useAgent().agent.setState(...)` 写共享状态；"the agent reads it back on its next turn"；要立刻跑则 `copilotkit.runAgent({ agent })`（该调用同时发送 frontend tools 与 context）。默认状态更新只发生在“backend checkpoints between”，state streaming 视框架而定（文档示例页明确说该框架尚不可用）。
- **只读的 UI-owned 值**用 `useAgentContext`（单向 UI→agent，随请求的 `context` 送达；AG-UI 的 `Context` 类型为 `{ description: string, value: string }`，CopilotKit 会把值序列化成 JSON 字符串）。

**无法证明 / 需注意的张力**：`useAgent` 参考页写 "State updates via `setState()` are immediately available to both app and agent"，而 Shared state 页写 "the agent reads it back on its next turn" / "The agent reads the new state on its next run"；`useAgentContext` 页写 "the agent immediately sees the updated value"。这些“immediately”在 AG-UI 规范层没有对应的 run 中途通道，**只能理解为在下一轮 run 的 input 中生效**（或由 CopilotKit 内部实现额外触发），本文未查源码、未实测，列为无法证明项（§5）。

### 4.2 `get_workspace_state` 放后端工具还是前端工具？

**证据支持的对照（按 AG-UI 规范）**：

| 维度 | 后端（agent-side）工具 | 前端（frontend / client-provided）工具 |
|---|---|---|
| 定义位置 | 后端 agent / 框架配置；规范："`RunAgentInput.tools` is only for these client-provided tools… backend tools, define them in the backend framework or advertise them through agent capabilities" | 前端注册、随 `RunAgentInput.tools` 广告（CopilotKit：`useFrontendTool` / `useFrontendTools`） |
| 执行位置 | agent 服务端 | 浏览器（handler 可直接访问组件状态、`localStorage`、DOM、第三方 UI 库） |
| 能读什么 | 后端资源（数据库/服务/密钥）；**不能**触达 DOM / 组件状态 | 当前页面/组件的本地状态（含未提交编辑）；能调 API 但要受浏览器权限约束 |
| 结果如何回到模型 | **同一 run 内**以 `TOOL_CALL_RESULT` 事件返回 | **不能同 run 返回**："a client-executed tool's result returns to the producer as a tool message in the next run's input instead"；本轮 run 以 success 结束并可用 `pendingToolCallIds` 标明未答；下一次 run 的 `messages` 必须逐条回答（失败也要以带 `error` 的 tool message 回答） |
| 结果的数据性质 | 服务端产生 | 客户端数据；参数是模型生成（untrusted），结果不得被当成协议指令，服务端不得无条件信任 |
| 审批/人协同 | 用 interrupt（`reason: "tool_call"`）或 `ag-ui:tool-execution: server` 标记的 server-owned tool；客户端只回 resume 决定，**不得伪造 tool-result** | 前端工具调用本身可作为 HITL 载体（CopilotKit `useHumanInTheLoop`）；规范："Applications SHOULD obtain user consent before executing a side-effectful tool call" |
| 生命周期 | 由后端 agent 持有 | 注册随组件挂载/卸载（`useFrontendTool` 卸载即注销；已发出的 run 若在卸载后被调用，CopilotKit 回 `Tool not found` / `TOOL_NOT_FOUND`） |

**可支持结论**：

- 若 `get_workspace_state` 的目标是"读后端已保存的事实"（任务/作业/文件/已保存选择），**后端工具**可在**同一 run 内**直接回答并让模型继续，不需要跨 run；这条路径也天然落在后端权威存储上。
- 若目标是"读前端当前的、未提交的 UI 本地状态"（实时选中、未保存编辑、DOM 可见信息），**前端工具**能直接读，但按 AG-UI 规范其**结果要到下一轮 run 的 `messages`** 才能被模型看到（run 边界往返），且结果属于客户端提供的数据，后端要做校验/授权，不能把它当权威事实。
- 若只是"让模型在需要时看到最新工作区摘要"，不必改成前端工具：**按每轮 `RunAgentInput` 携带 `context` / `state` 即可**（见 4.3）。

### 4.3 前端是否需要“持续刷状态”？

**可支持结论（规范层）**：

- **不需要、也不是 AG-UI 的机制**。AG-UI 明确：
  > "The protocol has no mid-run channel from the consumer, so the answer can only cross a run boundary…"（Tool Calls）
  > "…the protocol has no mid-run channel from the consumer, so the run does not wait: it ends…"（Interrupts and Resume）
  每次交互只由客户端发**一条** `RunAgentInput`；前端状态只能作为该 input 的 `state`/`context`/`tools`/`messages` 之一，在**开启一次 run 时**送出。不存在“后台持续推送 UI 状态”的协议通道。
- **同步时机**：
  1. run 开始：前端把当前 `state` / `context` / `tools` / `messages` 放进 `RunAgentInput`；
  2. run 进行中：状态只由 **agent→前端** 单向更新（`STATE_SNAPSHOT`/`STATE_DELTA`）；
  3. run 结束后：前端若要更新状态，用下一次 `RunAgentInput.state` 带回（或由应用按 CopilotKit 的 `setState` + `runAgent` 立即触发新一轮）。
- **CopilotKit 语义**：`setState` 更新本地 agent 实例的 state；"the agent reads it back on its next turn"；"The agent reads the new state on its next run. To run it right away, call `copilotkit.runAgent({ agent })` after `setState`. Running through `copilotkit` also sends your frontend tools and context with the run."；默认 "agent state only updates between backend checkpoints"（不是逐键实时流）。
- **只读的 UI 状态**：`useAgentContext` 把它作为 `context` 随运行发送（挂载注册、卸载移除；值序列化为 JSON 字符串）；同样只在**下一次请求**里可见（"immediately" 的时点见 §4.1 注）。

**无法证明 / 边界**：

- 官方文档没有"前端持续把 UI 状态流式推给 agent"的机制；也未查到 AG-UI 客户端向 producer 发送任意 state 事件的 API（`RunAgentInput` 是唯一反向消息）。
- 若产品要求"run 执行中途 agent 立刻感知前端每次改动"，在 AG-UI 1.0 规范内**无对应通道**：只能等下一轮 run，或在 run 中途由 agent 发起前端工具调用（但该工具的结果仍要跨 run 边界才能回答，见 §3.3）。

### 4.4 CopilotKit hook 快速对照

| Hook / 概念 | 作用 | 执行/数据位置 | 备注 |
|---|---|---|---|
| `useAgent`（v2） | 拿到 AG-UI `AbstractAgent` 实例；订阅 state/messages/状态变化；`agent.state` 读、`agent.setState` 写 | 前端本地 agent 实例；state 随下一次 run 送入 | 参考页："State updates via `setState()` are immediately available to both app and agent"（时点张力见 §4.1） |
| `useCoAgent`（v1） | v1 的共享状态 hook（`name`/`initialState`/`state`/`setState`/`run` 等） | 前端 ↔ agent | 文档："still supported, but we recommend migrating to `useAgent` from the v2 API" |
| `useAgentContext` | 只读 UI→agent 上下文（`{description, value}`，value 为 JSON 字符串） | 注册在前端、随 run 的 `context` 发送 | 挂载注册、卸载移除；不要按注册时的对象类型做 `Array.isArray` 检查（线上是字符串） |
| `useFrontendTool` | 注册浏览器内执行的工具（+ 可选 `render`） | 浏览器 handler；结果回给 agent | 卸载即注销；卸载后调用由 CopilotKit 回 `TOOL_NOT_FOUND` |
| `useFrontendTools` | 动态工具列表（随数组增删注册/注销） | 浏览器 | 每次 render 比较；等值列表不重注册 |
| `useComponent` | 把 React 组件注册为前端工具（包装 `useFrontendTool`） | 浏览器渲染 | 与 `config.tools` 同名会被后端工具遮盖 |
| `useHumanInTheLoop` | 工具式 HITL：LLM 调前端工具，`render` 展示 UI，用户 `respond` 后作为工具结果 | 前端工具（Zod schema + render） | 对应 AG-UI 的 frontend tool 往返 |
| `useInterrupt` | agent 中断式 HITL：agent 代码发 interrupt，用户回答后 resume | 后端 interrupt + 前端渲染 | 对应 AG-UI `RunFinished.outcome=interrupt` + 下一轮 `resume` |
| `useRenderTool` / `useDefaultRenderTool` / `useRenderToolCall` | 只渲染工具调用，不定义 handler | 前端 | "pair a backend tool with `useRenderTool` and never write a handler on the client" |
| `defineTool` + `execute`（Server Tools） | 后端工具，服务端执行 | 服务端 | 不能触达 DOM/组件状态；与前端工具同名时服务端工具优先 |
| `selfManagedAgents` / `HttpAgent` | 浏览器直连自托管 AG-UI agent | 不经 CopilotKit runtime | 鉴权/中间件/路由不生效，端点自负认证授权 |

## 5. 无法证明项 / 未覆盖项（明确边界）

1. **没有真实 SDK 运行验证**：仅抓取官方文档与 npm 元数据，未安装 `@ag-ui/*` / `@copilotkit/*`、未运行任何示例，也未查看源码实现；所有行为结论均为文档层。
2. **“立即”的时点未裁**：`useAgent` 参考页的 "State updates via `setState()` are immediately available to both app and agent" 与 Shared state 页的 "the agent reads it back on its next turn" / "next run"、`useAgentContext` 的 "the agent immediately sees the updated value" 存在表述张力。规范层只有一个反向消息 `RunAgentInput`（每次 run 发一次），因此“立即”只能确认到“客户端本地 agent 状态立即变”，agent 侧何时读到需查 CopilotKit 源码或实测——本文不推断。
3. **state streaming 的可用范围**：Shared state 页写 "State streaming isn't available on this framework yet"，这是该页示例所用后端框架的状态，**不能外推**到其他框架或本仓技术栈；且 state streaming 指 agent→UI 的逐 token 状态展示，不是 UI→agent 持续推送。
4. **CopilotKit 内部实现细节**：Built-in agent 如何把请求里的 tools 合并、state 如何注入 system prompt（页面只说 "adds the current state to its system prompt only when the state is not empty"）、state 工具 `AGUISendStateSnapshot` / `AGUISendStateDelta` 的确切 schema 与调用时机，均未在文档中穷尽，未读源码。
5. **`RunAgentInput.tools` 与“后端工具广告”的映射**：AG-UI 概念页说后端工具 "advertise them through agent capabilities"，但本文未取证 capabilities 的完整 schema 与各框架实现；不能据此断言某种后端工具披露机制等价于 `RunAgentInput.tools`。
6. **跨实例 / 多标签 / 冲突合并**：协议只有 snapshot/delta 与 "Handle state conflicts" 的建议；没有 CRDT、合并语义、跨实例实时一致性保证。
7. **多客户端同 thread 的并发**：规范未给出两个消费者并发写同一 thread state 的冲突解决算法；`RunAgentInput.state` 是“last agreed value”，并发覆盖的仲裁不在协议范围。
8. **远程 agent 的鉴权/授权细节**：`selfManagedAgents` 页只说明 runtime 中间件不生效、端点自负认证授权；具体认证协议、超时/重试、与 AG-UI transport（SSE / protobuf）的组合未展开。
9. **HITL 语义细节**：`ag-ui:tool-execution: server` 标记只说明执行归属、明确 "not an authorization credential"；服务端如何校验 resume 决定、幂等与过期策略本文只引规范条款，未验证实现。
10. **Vue 等价性**：`@copilotkit/vue` 文档只给到安装、Provider/Chat 接线与"下一站"链接（Vue API reference 提到 composables、interrupts 等）；本文引用的 `useAgent` / `useFrontendTool` / `useAgentContext` 细节来自 React 文档，**未证明 Vue 包提供同名同语义 composable**。
11. **AG-UI 版本漂移**：文档同时存在 `spec/1.0` 与 `spec/draft`；draft 中出现的新事件（如 Meta Events 等）未纳入本文结论；抓取日期 2026-12-23，后续可能变化。
12. **官方页面示例中的模型名/框架名只作示例**（如 `openai:gpt-6-luna`、LangGraph/Mastra 等），不构成本项目选型结论。

## 6. 对本项目“工作区状态 × AI 工具”的直接含义（证据支撑的结论）

> 以下第 1 条是本仓只读观察（工作树 `workspace-state-research` 的现状锚点，非规范内容）；第 2–6 条是按 §3/§4 官方原文推出的结论，并明确标注哪些是工程推断。

1. **本仓现状（只读观察，2026-12-23）**：
   - `get_workspace_state` 是**后端 `@Tool`**（`backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java:318`–`:341`），读取后端持久数据（任务/最近作业/导出文件/已保存选择），其工具描述明确声明"结果不含 storagePath、全部历史作业、文件内容或**页面实时未提交选择**"。
   - 页面实时上下文由前端 `buildContext()` 在**每轮请求**里上报（`frontend/src/stores/workspace.ts:383`–`:416`，含 `selectedDefs`、`selectionSynced`、`importMode`、`recentActions` 等 `extra` 键），后端 `ContextBuilder` 注入 `<workspace_state>` 段；即现状是"**每轮随请求带上实时摘要**"而不是前端持续推流。
   - 类型表也把 `get_workspace_state` 标为后端工具：`frontend/src/types/tools.ts:14`（`| get_workspace_state | * | READ | BACKEND |`）。
2. **若改成前端工具会怎样（规范层结论）**：前端工具确实能读到浏览器里的**未提交 UI 本地状态**（`useFrontendTool` 文档："direct access to component state, browser APIs"），但按 AG-UI 规范其**结果必须在下一轮 run 的 `messages` 里作为 tool message 返回**（本轮 run 以 success 结束，可用 `pendingToolCallIds` 标明未回答）；本轮模型看不到这个结果。并且工具参数是模型生成（untrusted）、结果是客户端数据，服务端不得未经校验当权威。
3. **若保留后端工具（规范层结论）**：同一 run 内以 `TOOL_CALL_RESULT` 回答，模型可立刻继续；代价是它只能看到后端已有事实——本仓现状正是"已保存选择 + 由每轮 context 送来的工作区摘要"，而**页面实时未提交选择**不在后端工具里，只能靠请求上下文。
4. **“前端是否需持续刷状态”的答案（规范层结论）**：**不需要**。AG-UI 没有 consumer→producer 的 run 中途通道；同步时机 = 每次 run 开始的 `RunAgentInput.state` / `context` / `tools` / `messages`。与本仓"每轮请求携带工作区上下文"的现状方向一致；不需要为 AI 面板另建持续推送 UI 状态的机制。
5. **权威状态边界（规范层结论）**：AG-UI 把 state 定义为 "the consumer's last agreed value" 并在每轮随 input 回传，同时要求 consumer 校验 state 读入、要求 producer 不放 secrets；因此**后端权威事实（任务、作业、文件、已保存选择）应继续由后端工具/后端存储提供**，前端只上报必要视图/上下文，后端做校验与授权（本仓现有 `<workspace_state>` 白名单 + `ContextFieldGate` + 工具预检与授权即是这一方向）。
6. **工程推断（非官方规定）**：若后续要让模型在推理中按需读取“浏览器实时状态”，有两条官方路径可选：
   - **上下文/共享状态**：把需要让模型每轮知道的值放 `context`（只读，`useAgentContext` 等价物）或共享状态；成本是每轮请求都要带上、且只在下一轮生效；
   - **前端工具**：能读任意本地 UI 状态，成本是跨 run 边界往返（两次 run）且结果属客户端数据需后端校验；
   若目标只是 `get_workspace_state` 的语义（"后端已保存的工作区快照"），按官方能力边界**保持后端工具**是更贴合契约的选择；如果未来把它拆成"后端已保存快照（后端工具）+ 页面实时未提交状态（每轮上下文或前端工具）"两件事，需分别承担上述各自代价。此条为工程推论，不构成裁决。

## 7. 复核索引（本文引用的关键 URL，均访问于 2026-12-23）

AG-UI：

- `https://docs.ag-ui.com/llms.txt`
- `https://docs.ag-ui.com/concepts/architecture`
- `https://docs.ag-ui.com/concepts/events`
- `https://docs.ag-ui.com/concepts/state`
- `https://docs.ag-ui.com/concepts/tools`
- `https://docs.ag-ui.com/concepts/interrupts`
- `https://docs.ag-ui.com/spec/1.0/architecture.md`
- `https://docs.ag-ui.com/spec/1.0/basic/run-input.md`
- `https://docs.ag-ui.com/spec/1.0/events/state.md`
- `https://docs.ag-ui.com/spec/1.0/events/tool-calls.md`
- `https://docs.ag-ui.com/spec/1.0/basic/patterns/snapshots.md`
- `https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume.md`
- `https://docs.ag-ui.com/sdk/js/core/types`
- `https://unpkg.com/@ag-ui/core/package.json`（`1.0.6`，`agui.protocolVersion: "1.0"`）
- `https://unpkg.com/@ag-ui/client/package.json`（`1.0.6`）

CopilotKit：

- `https://docs.copilotkit.ai/llms.txt`
- `https://docs.copilotkit.ai/shared-state`
- `https://docs.copilotkit.ai/frontend-tools`
- `https://docs.copilotkit.ai/server-tools`
- `https://docs.copilotkit.ai/human-in-the-loop`
- `https://docs.copilotkit.ai/concepts/architecture`
- `https://docs.copilotkit.ai/concepts/which-hook`
- `https://docs.copilotkit.ai/agentic-protocols/ag-ui`
- `https://docs.copilotkit.ai/backend/self-managed-agents`
- `https://docs.copilotkit.ai/reference/hooks/useAgent`
- `https://docs.copilotkit.ai/reference/hooks/useCoAgent`（v1）
- `https://docs.copilotkit.ai/reference/hooks/useFrontendTool`
- `https://docs.copilotkit.ai/reference/hooks/useAgentContext`
- `https://docs.copilotkit.ai/vue`
- `https://unpkg.com/@copilotkit/react-core/package.json`（`1.93.1`）

本仓只读锚点（非官方资料）：

- `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java:318`–`:341`（`get_workspace_state` 后端工具）
- `frontend/src/stores/workspace.ts:383`–`:416`（`buildContext()` 每轮上报的工作区上下文）
- `frontend/src/types/tools.ts:14`（`get_workspace_state` 标注 BACKEND）
