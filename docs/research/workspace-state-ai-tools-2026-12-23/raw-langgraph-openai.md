# 原始证据：LangGraph/LangChain、OpenAI 与 Microsoft 365 Copilot 的工作区状态与工具执行

- **调研日期**：2026-12-23
- **调研方式**：仅通过 `FetchURL` 读取公开官方文档页面正文；未登录、未运行代码或服务、未查看任何产品私有实现。以下“关键原文”为页面抽取文本中的英文原句（个别长引用以省略号截断）；导航、图片与交互示例不计。
- **调研主题**：这些有官方依据的 agent 架构/平台把**权威状态**存在哪里、**前端/宿主应用**是否持续上传全量状态、**工具在哪里执行**、**什么时候使用前端工具**。
- **范围**：LangGraph / LangChain、OpenAI Responses/Conversations 与工具调用、Microsoft 365 Copilot（declarative agents / plugins / orchestrator）。Microsoft 侧仅作为对照案例；本次未取得 Excel Copilot 客户端内部实现的官方架构文档。

---

## 一、LangGraph / LangChain

### 1. Graph API overview（LangGraph）

- **URL**：https://docs.langchain.com/oss/python/langgraph/graph-api
- **标题**：Graph API overview — LangGraph Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “LangGraph models agent workflows as graphs built from three parts: State: A shared snapshot of the application. Usually a typed schema; Nodes: Functions that read state, do work, and return updates; Edges: Fixed or conditional transitions...”
  >
  > “LangGraph stores that data in channels... Most channels use last-write-wins. Channels with a reducer combine values instead... Nodes return partial updates. LangGraph applies those updates through each channel's reducer.”
  >
  > “With a checkpointer, LangGraph saves checkpoints at super-step boundaries, not mid-function inside a node. After an interrupt or retry, the affected node runs again from the start... Side effects before the pause run again. Design node logic so re-execution is safe. Prefer idempotency keys...”
  >
  > “`Command(resume=...)` is the only `Command` pattern meant as input to `invoke()` / `stream()`... Any `Command` as input resumes from the latest checkpoint, not from `START`...”
- **可支持结论**：
  - LangGraph 的图状态是应用级共享快照，以 channel/reducer 合并节点返回的**增量更新**；“authoritative state”在图/thread 上，节点不是覆盖整个状态，而是返回 partial updates。
  - checkpointer 在 super-step 边界保存 checkpoint；因此持久化的是图状态检查点，而非节点函数执行中的任意中间内存。
  - 恢复执行以最新 checkpoint 为起点，说明权威进度由后端 checkpointer 决定。
- **无法证明**：
  - 不能证明某个具体前端/IDE 产品不会把全量状态发给后端；这里只说明图状态如何组织和持久化。
  - 不能证明网络层实际传输的全部字段、大小上限或后端存储实现（如具体数据库表结构）。
  - 不能证明重试/恢复对外部副作用的可靠保证；原文反而要求节点自行保证幂等。

### 2. Persistence（LangGraph）

- **URL**：https://docs.langchain.com/oss/python/langgraph/persistence
- **标题**：Persistence — LangGraph Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “Checkpointers persist a thread’s graph state as checkpoints. Use them for short-term, thread-scoped memory, including conversation continuity, human-in-the-loop workflows, time travel, and fault tolerance. Stores persist application-defined data outside the graph state... long-term, cross-thread memory.”
  >
  > “When using the Agent Server, you do not need to implement or configure checkpointers or stores manually. The server handles persistence infrastructure behind the scenes.”
  >
  > “Access pattern: Pass a `thread_id` in graph config”
- **可支持结论**：
  - checkpointer 持久化 thread 级图状态；Store 保存图状态之外的应用自定义数据，包括长期、跨 thread 记忆。二者由后端持久化层管理，但数据范围不同。
  - 使用 Agent Server 时，持久化基础设施由图服务端负责，开发者不必在客户端实现 checkpoint/store。
  - 客户端/调用方通过 `thread_id` 关联到服务端某个 thread 的状态。
- **无法证明**：
  - 原文没有规定前端渲染时是否持有完整状态副本，也没有描述前端到服务端的请求报文内容。
  - 不能证明所有部署都用 Agent Server（本地库也可自管 checkpointer）；具体存储后端取决于配置。
  - 不能证明多客户端并发一致性的行为细节。

### 3. Interrupts（LangGraph）

- **URL**：https://docs.langchain.com/oss/python/langgraph/interrupts
- **标题**：Interrupts — LangGraph Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “When an interrupt is triggered, LangGraph saves the graph state using its persistence layer and waits indefinitely until you resume execution.”
  >
  > “The `thread_id` you choose is effectively your persistent cursor. Reusing it resumes the same checkpoint; using a new value starts a brand-new thread with an empty state.”
  >
  > “When you call `interrupt`, here’s what happens: 1. Graph execution gets suspended... 2. State is saved using the checkpointer... 3. Value is returned... 4. Graph waits indefinitely... 5. Response is passed back into the node...”
  >
  > “You must use the same thread ID when resuming... The node restarts from the beginning of the node where the interrupt was called... any code before the interrupt runs again.”
  >
  > “Side effects called before interrupt should (ideally) be idempotent.”
- **可支持结论**：
  - 人工介入/暂停时，权威状态由后端持久化层以 checkpoint 保存；恢复必须带同一个 `thread_id`，响应通过 resume 传回节点。
  - 工具节点也可以在中断点暂停，待人工批准/修改参数后再继续调用工具（页面工具中断章节所述模式）。
  - 恢复会从节点开头重跑，说明节点恢复语义不是“从函数中间继续”。
- **无法证明**：
  - 不能证明暂停期间前端是否/如何轮询或流式展示状态；需结合前端流式 SDK 文档。
  - 不能证明 `interrupt` 的返回内容就是完整图状态；原文只说 value/response 传回节点。
  - 不能证明每个工具都必须走 interrupt；普通工具可直接在图中执行。

### 4. RemoteGraph（LangSmith / LangGraph）

- **URL**：https://docs.langchain.com/langsmith/use-remote-graph
- **标题**：RemoteGraph（Use RemoteGraph）— LangGraph/LangSmith Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “`RemoteGraph` is a client-side interface that allows you to interact with your deployment as if it were a local graph. It provides API parity with `CompiledGraph`... invoke(), stream(), get_state(), etc.”
  >
  > “By default, graph runs ... are stateless, which means that intermediate checkpoints and the final state are not persisted after a run. If you want to preserve the outputs of a run... create a thread and pass its ID through the `config` argument... `RemoteGraph` sends only `recursion_limit`, `tags`, `metadata`, and `configurable` from the config to the deployment, and sends `thread_id` from `configurable` as the run’s thread.”
- **可支持结论**：
  - 远程图客户端是部署的调用接口，不是权威状态存储；调用可无状态，持久化需显式创建 thread 并在 config 传 `thread_id`。
  - 客户端 config 中只有少量字段会被传给部署；`thread_id` 用于把运行关联到部署侧 thread。
- **无法证明**：
  - “sends only … from the config”只针对 config 对象的转发，不代表整个请求体/输入只有这些字段；不能据此断言“前端不上传任何状态”。
  - 不能证明默认无状态模式下的流式输出是否在客户端缓存、缓存多久。
  - 不能证明 `get_state()` 之外的其他状态接口细节。

### 5. Frontend overview（LangChain）

- **URL**：https://docs.langchain.com/oss/python/langchain/frontend/overview
- **标题**：Frontend overview（Overview）— LangChain Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “Every pattern follows the same architecture: a `createAgent` backend streams state to a frontend via the SDK stream API... On the frontend, `useStream` connects to that API and provides reactive state that your React components render: messages, tool calls, interrupts, values, and thread metadata.”
  >
  > “LangChain’s SDKs expose... Durable threads: Reload a page, switch devices, or rejoin a run without losing the conversation state... Checkpoints: Build edit, retry, branch, audit, and time-travel flows from persisted state snapshots.”
  >
  > “These patterns use `@langchain/react` 2.0... Vue, Svelte, and Angular packages are no longer maintained. In those frameworks, use `client.runs.stream` from `@langchain/langgraph-sdk`...”
  >
  > 页面导航中的能力条目：“Headless tools: Run browser and device APIs on the client while keeping typed tool schemas on the agent.”
- **可支持结论**：
  - 典型架构是**后端 agent 持有/持久化状态，并把状态流式投影到前端**；前端 `useStream` 得到的是响应式视图（messages、tool calls、interrupts、values、thread metadata），而非由前端作为权威状态源。
  - “Durable threads / Checkpoints”依赖持久化状态快照，支持刷新页面/切换设备后恢复线程。
  - 前端工具是一个独立模式：typed tool schema 留在 agent（后端），浏览器/设备 API 在客户端执行。
- **无法证明**：
  - 原文未逐字声明“前端绝不持续上传全量状态”；只能从“backend streams state to frontend / useStream provides reactive state”推断其方向是后端→前端的状态投影。前端仍会发送用户输入、resume 值、工具结果等。
  - 不能证明底层流式协议每条消息的完整 schema，或具体传输频率/重连语义。
  - 不能证明所有 LangChain 应用都使用 React 包；Vue/Svelte/Angular 的现状已由原文另行说明。

### 6. Headless tools（LangChain）

- **URL**：https://docs.langchain.com/oss/python/langchain/frontend/headless-tools
- **标题**：Headless tools — LangChain Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “Headless tools let your agent call tools whose real execution must happen in the user’s app instead of on the server. The agent still sees a normal tool schema, but the implementation lives in the frontend, where it can access browser APIs like IndexedDB, geolocation, clipboard, canvas, or file pickers. This pattern is especially useful when data should stay local to the device.”
  >
  > “At a high level, headless tools split the tool schema from the browser-only implementation.
  > 1. Register a tool on the agent that immediately calls `interrupt()` to defer execution to the frontend.
  > 2. Mirror the same tool names and argument fields in frontend definitions.
  > 3. Implement the matching tools in the frontend with `.implement(...)` and pass them to `useStream({ tools: [...] })`.
  > 4. When the agent invokes a matching tool, the client handles the action and resumes the interrupted run with the tool result.”
  >
  > “Use headless tools when the work depends on APIs or data that only exist in the client:
  > - Local memory in IndexedDB or `localStorage`
  > - Device APIs like geolocation, clipboard, camera, or file pickers
  > - Canvas, audio, or other browser-only rendering primitives
  > - Privacy-sensitive data that should stay on the user’s device
  > - UI actions that need direct access to in-memory frontend state”
  >
  > “Share definitions, separate implementations. The agent and client should agree on tool names and schemas, but only the client should load browser APIs.”
  >
  > “Return JSON-serializable results. Do not try to return DOM nodes, file handles, or other non-serializable browser objects.”
- **可支持结论**：
  - **何时使用前端工具**：仅当真实执行必须发生在用户应用中（浏览器 API、设备 API、本地存储、仅前端内存中的 UI 状态、需要留在本地的隐私数据）时，才把实现放前端。
  - **工具执行位置与控制流**：schema 注册在后端 agent；后端工具先 `interrupt()` 挂起并保存 checkpoint，客户端执行实现后用工具结果 resume 被中断的 run。即“后端决定调用、后端持有权威 thread 状态、前端只执行本地工具并回传可序列化结果”。
  - **前端不会因为使用前端工具而变成权威状态库**：结果以 JSON-serializable 返回值回传；DOM 节点、文件句柄等不能作为状态回传。
- **无法证明**：
  - 原文展示的是浏览器 SDK/React 模式；不能据此证明桌面端（如 Electron/Tauri）或所有 IDE 客户端的实现。
  - 不能证明前端工具执行期间断线、用户关页时的恢复细节；只能依赖 interrupt/resume 机制推断需重连同一 thread。
  - “只把实现放前端”是设计建议，不排除服务端也保留同名 schema/代理，原文只要求 names/schemas 一致。
  - 不能证明所有敏感数据都适合前端执行；原文只说该模式适用于数据应留在本地的情况，并建议敏感客户端操作配合 human-in-the-loop。

---

## 二、OpenAI

### 7. Function calling（OpenAI API）

- **URL**：https://platform.openai.com/docs/guides/function-calling
- **标题**：Function calling — OpenAI API Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “A function is a specific kind of tool, defined by a JSON schema. A function definition allows the model to pass data to your application, where your code can access data or take actions suggested by the model.”
  >
  > “Tool calling is a multi-step conversation between your application and a model via the OpenAI API. The tool calling flow has five high level steps:
  > 1. Make a request to the model with tools it could call
  > 2. Receive a tool call from the model
  > 3. Execute code on the application side with input from the tool call
  > 4. Make a second request to the model with the tool output
  > 5. Receive a final response from the model (or more tool calls)”
  >
  > “The OpenAI platform also provides built-in tools. These tools enable the model to search the web, run code, access the functionality of an MCP server, and more.”
  >
  > “In the Responses API, `max_tool_calls` limits built-in tool calls in one response. Your application enforces the limits for custom functions across turns.”
  >
  > “For Agents API sessions, use Functions to register functions and handle session action requests.”
- **可支持结论**：
  - 模型只生成 tool call 及其参数；**自定义 function 的实际执行在应用侧**（“Execute code on the application side”），执行结果以 `function_call_output` 回传模型。
  - OpenAI 平台另提供 hosted/built-in tools（web search、run code、MCP 等）；这类内置工具与应用自定义函数在执行责任上需要区分。
  - 即便使用 Agents API 托管 agent loop，注册/处理函数动作仍由应用侧承担（原文“use Functions to register functions and handle session action requests”）。
- **无法证明**：
  - “application side”不等于“浏览器前端”：应用侧可以是本地进程、服务端或边缘服务，原文未规定自定义函数必须在何处执行。
  - 不能证明所有 built-in tools 的执行环境细节；本页只列举平台提供内置工具，具体托管/沙箱边界需看各工具页。
  - 不能证明客户端是否需要/如何缓存工具输出；示例只展示应用把输出加入下一次请求输入。

### 8. Conversation state（OpenAI API）

- **URL**：https://platform.openai.com/docs/guides/conversation-state
- **标题**：Conversation state — OpenAI API Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “While each text generation request is independent and stateless, you can still implement multi-turn conversations by providing additional messages as parameters to your text generation request.”
  >
  > “To manually share context across generated responses, include the model’s previous response output as input, and append that input to your next request.”
  >
  > “The Conversations API works with the Responses API to persist conversation state as a long-running object with its own durable identifier. After creating a conversation object, you can keep using it across sessions, devices, or jobs. Conversations store items, which can be messages, tool calls, tool outputs, and other data.”
  >
  > “Another way to manage conversation state is to share context across generated responses with the `previous_response_id` parameter. This parameter lets you chain responses and create a threaded conversation.”
  >
  > “Response objects are saved for 30 days by default. They can be viewed in the dashboard logs page or retrieved via the API. You can disable this behavior by setting `store` to `false` when creating a Response. Conversation objects and items in them are not subject to the 30 day TTL.”
  >
  > “If an uncached ID cannot be resolved, send a new turn with `previous_response_id` set to `null` and pass full input context.”
  >
  > “Even when using `previous_response_id`, all previous input tokens for responses in the chain are billed as input tokens in the API.”
- **可支持结论**：
  - OpenAI API 的默认文本生成请求是独立的、**无状态**的；无状态模式下，应用/客户端需要在每次请求中携带完整对话输入（即“随请求上传历史上下文”是合法且常见的模式，但这不等同于“持续上传本地工作区全量状态”）。
  - 若使用服务端托管状态，有两种官方方式：Conversations API（服务端 durable conversation object，存 messages、tool calls、tool outputs 等 items）或 `previous_response_id`（按 response id 链式延续）。
  - 服务端保存的 response 对象默认有 30 天保留期，`store: false` 可关闭；Conversation 对象及其 items 不受 30 天 TTL 限制。说明托管状态的权威位置可为 OpenAI 服务端，生命周期由 API 配置决定。
- **无法证明**：
  - 不能证明 Conversations API 内部存储位置、加密/分片/地域细节，也不能证明所有套餐都默认开启或相同保留策略。
  - “无状态”指 API 请求生成层面；不能据此推断某个桌面应用不会在本地保存文件或工作区状态。
  - 不能证明 `previous_response_id` 链式上下文与会话对象在并发写入、分支时的合并语义。
  - 不能证明客户端发送的“全量输入”具体包含哪些产品级状态；这里只说明多轮上下文如何传递。

### 9. Tools（OpenAI API）

- **URL**：https://platform.openai.com/docs/guides/tools
- **标题**：Tools — OpenAI API Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “When generating model responses or building agents, you can extend capabilities using built‑in tools, function calling, Programmatic Tool Calling, tool search, and remote MCP servers.”
  >
  > “Shell: Run shell commands in hosted containers or in your own local runtime.”
  >
  > “Function calling: Call custom code to give the model access to additional data and capabilities.”
  >
  > “The Agents API runs the agent loop for you. Configure tools in `agent.tools`, handle function calls in your application, and connect a sandbox when the tools need an execution environment.”
  >
  > “In the Agents SDK, the tool semantics stay the same, but the wiring moves into the agent definition and workflow design rather than a single Responses API request.”
  >
  > “Keep shell, apply patch, and computer-use harnesses in your runtime even when the SDK models the tool decision.”
- **可支持结论**：
  - 工具并非都执行在同一位置：OpenAI 平台有 hosted/built-in 工具；自定义 function 仍需应用处理；shell 可运行在 hosted containers 或调用方自己的 local runtime；Agents API 虽托管 agent loop，仍要求应用处理 function calls。
  - 即使由 SDK 决定/编排 tool call，shell、apply patch、computer-use 等执行 harness 仍留在调用方 runtime（“Keep … in your runtime even when the SDK models the tool decision”）。这支持“模型/编排层与执行环境分离”的架构。
- **无法证明**：
  - 不能证明 built-in hosted tool 的完整执行基础设施边界；本页只是概览。
  - 不能证明桌面/浏览器前端一定不执行任何 OpenAI hosted tool；只能说明自定义 function 与 shell harness 的官方责任划分。
  - 不能证明 Programmatic Tool Calling 具体在何处运行 JS 编排代码；页面未展开。

### 10. Web search（OpenAI API）

- **URL**：https://platform.openai.com/docs/guides/tools-web-search
- **标题**：Web search — OpenAI API Docs
- **访问日期**：2026-12-23
- **关键原文**：
  > “Use the hosted `web_search` tool.”
  >
  > “For new Responses API integrations, use `{ "type": "web_search" }`.”
  >
  > “For long-running multi-search tasks, use background mode (`background: true`) so the request can keep running asynchronously and you can retrieve the final response later.”
  >
  > “A `web_search_call` output item with the ID of the search call, along with the action taken in `web_search_call.action`.”
- **可支持结论**：
  - web search 是 OpenAI 托管的 hosted tool，搜索在服务端执行并以 `web_search_call` 输出项返回结果/引用；应用无需自己执行搜索。
  - 长任务可用 background mode 在服务端异步运行并稍后取回最终响应，说明执行与生命周期可独立于单次前端请求连接。
- **无法证明**：
  - 不能证明搜索抓取/索引的内部实现、缓存时效、数据留存细节。
  - 不能证明 background 响应的中间状态如何在所有 SDK 中持久化；本页只说可稍后取回。
  - 不能证明其他 hosted tool 都具有相同执行语义。

---

## 三、Microsoft 365 Copilot（对照案例）

### 11. How the Microsoft 365 Copilot orchestrator chooses actions

- **URL**：https://learn.microsoft.com/en-us/plugins/orchestrator
- **标题**：How the Microsoft 365 Copilot orchestrator chooses actions — Microsoft Learn
- **访问日期**：2026-12-23
- **关键原文**：
  > “The Microsoft 365 Copilot orchestrator coordinates the language model, available context, and capabilities it uses to respond to a user request. For declarative agents, those capabilities can include knowledge retrieval, built-in capabilities, and actions provided by MCP or API plugins.”
  >
  > “You provide instructions, tool definitions, and external services; Microsoft manages the conversational runtime.”
  >
  > “1. **Interpret the request.** Copilot uses the prompt, agent instructions, conversation history, and available app context to identify the user's task...
  > 2. **Select relevant capabilities.** Copilot determines whether configured knowledge or tools can help...
  > 3. **Determine inputs and invoke the tool.** Copilot maps available information to the tool's parameters... External calls use the configured authentication and confirmation behavior.
  > 4. **Interpret the result.** Copilot uses the returned data or error to determine the next step...
  > 5. **Respond to the user.** Copilot generates a response using the available context and results.”
  >
  > “Platform protections and user confirmations don't replace authorization or business-rule checks in your external service.”
- **可支持结论**：
  - Microsoft 管理对话运行时/编排与模型； orchestrator 决定是否检索知识或调用 MCP/API 工具，并将请求参数映射后调用外部工具。
  - 工具的**实际执行/业务逻辑在外部服务**（API 或 MCP server）中，外部调用使用配置的认证与确认行为；平台保护/确认不能替代外部服务自身授权。
  - 请求理解会使用 prompt、instructions、conversation history 和“available app context”，说明宿主应用上下文会进入请求决策。
- **无法证明**：
  - 不能证明“available app context”具体包含哪些字段、是否全量文档内容、是否每轮上传或本地缓存。
  - 不能证明 Excel 客户端的本地工具执行细节；本页是 declarative agent 的 orchestrator 通用说明。
  - 不能证明外部服务执行一定在哪个地域/租户，也不能证明模型外推理过程的内部状态存储。

### 12. Ways to extend Microsoft 365 Copilot

- **URL**：https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/overview
- **标题**：Ways to extend Microsoft 365 Copilot — Microsoft Learn
- **访问日期**：2026-12-23
- **关键原文**：
  > “Build a plugin: Package skills, tools (MCP servers, connectors) and agents as a plugin, then publish it through the plugin registry.
  > Build Copilot into your own app: Build Copilot capabilities into an app you own with APIs, SDKs, Microsoft Graph and Work IQ app guidance.”
  >
  > “A shared package doesn't mean an identical experience everywhere. Supported capabilities, availability and required setup vary by product, publishing route and rollout.”
  >
  > “Unlike a GitHub pull request... publishing a plugin doesn't host its remote MCP server or finish customer consent and connection setup.”
  >
  > “An API action in a declarative agent isn't the same as an app calling a Microsoft 365 Copilot API.”
- **可支持结论**：
  - Microsoft 提供两条不同路径：扩展受支持的 Copilot 体验（插件）与在自己的应用中集成 Copilot 能力（app path）；运行时与宿主责任归属不同。
  - 插件发布不托管远程 MCP server 或完成连接配置，说明外部工具/服务由开发者独立托管，执行环境与 Copilot 编排平台分离。
  - 能力/可用性依产品和发布路径而异，不应把某产品的行为直接外推到其他产品。
- **无法证明**：
  - 不能证明 Excel 具体属于哪条集成路径、其插件/动作由谁执行。
  - 不能证明“App path”中 Copilot 能力调用发生在客户端还是服务端。
  - “A shared package doesn't mean an identical experience everywhere”明确限制了跨产品外推，因此不能用本页证明 Excel 的具体行为。

### 13. What Is a Microsoft 365 Copilot Plugin?（Plugins overview）

- **URL**：https://learn.microsoft.com/en-us/plugins/overview
- **标题**：What Is a Microsoft 365 Copilot Plugin?（Plugins overview）— Microsoft Learn
- **访问日期**：2026-12-23
- **关键原文**：
  > “A plugin is an installable package that adds new capabilities to Microsoft 365 Copilot and other Microsoft AI experiences.”
  >
  > “A **Microsoft 365 Copilot plugin** is an installable package. An **API plugin** or **MCP plugin** is an integration that provides actions to a declarative agent. When a plugin package includes that agent, its API and MCP actions remain available through the agent; they don't become independently available capabilities of the package. The API or MCP server runs separately.”
  >
  > “The manifests describe different levels of the solution...”
- **可支持结论**：
  - API plugin / MCP plugin 是给 declarative agent 提供 action 的集成；**API 或 MCP server 单独运行**，不由插件包本体承载。
  - 插件包是配置与分发单元（manifest 描述 agent instructions/knowledge/actions 与外部连接），不是权威运行状态的声明。
- **无法证明**：
  - 不能证明 API/MCP server 运行在客户侧还是云端；原文只说 runs separately。
  - 不能证明插件机制如何处理对话状态持久化、本地文档缓存或上下文上传。
  - 不能证明 Excel 客户端插件执行位置。

### 14. Declarative agent architecture

- **URL**：https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/declarative-agent-architecture
- **标题**：Declarative agent architecture — Microsoft Learn
- **访问日期**：2026-12-23
- **关键原文**：
  > “Declarative agents run on Microsoft 365 Copilot's managed orchestration and language-model infrastructure. You configure the agent's instructions, knowledge sources, and supported capabilities rather than implementing and hosting your own conversational runtime.”
  >
  > 组件责任表：
  > - “**Client**: Hosts conversations in supported Microsoft 365 experiences.”
  > - “**Infrastructure**: Hosts the Copilot orchestration and model runtime.”
  > - “**Orchestrator and language model**: Selects and invokes capabilities and generates responses.”
  > - “**Tool calling**: Invokes configured MCP or API actions through the supported integration.” / “Define tool inputs and outputs, configure authentication and confirmations, and implement reliable service behavior.”
  >
  > “Receive a request. The user submits a prompt in a supported experience. Conversation history and available app context can contribute to the request.”
  >
  > “For large data sets, design APIs to filter, aggregate, or return the relevant subset rather than sending all records into a conversation. When a scenario needs document content, test the supported host experience: declarative agents can access the entire open document in Word and PowerPoint, subject to the document-format considerations.”
  >
  > “Managed orchestration: You influence behavior through supported configuration rather than controlling every runtime decision.”
- **可支持结论**：
  - 权威编排/模型运行时在 Microsoft 托管基础设施；客户端只“hosts conversations in supported Microsoft 365 experiences”。
  - 工具调用由托管平台按配置调用 MCP/API actions，外部服务开发者负责实现可靠服务行为；执行责任在外部服务侧，而编排/选择在托管平台。
  - 宿主应用上下文可作为请求输入；官方明确在 Word/PowerPoint 场景中 declarative agents 可访问整个打开的文档（受格式限制）。这说明 Office 宿主文档内容可进入 agent 可用上下文，但原文并未说是客户端持续把全量文档上传到服务端，也未说明存储副本位置。
  - 官方建议大数据集不要把所有记录塞进对话，而让 API 过滤/聚合/返回相关子集，说明上下文是按需选取而非把整个数据源作为权威状态传入。
- **无法证明**：
  - 本页只点名 Word 和 PowerPoint，**未点名 Excel**；不能据此证明 Excel Copilot 的上下文或执行位置。
  - 不能证明“access the entire open document”是通过客户端上传、服务端同步副本还是宿主本地桥接实现。
  - 不能证明对话历史/状态的持久化位置与保留期限；页面只说明客户端承载对话、平台托管编排。
  - 不能证明客户端是否缓存完整文档或持续上传增量。

---

## 四、横向对比

| 项目 | 权威状态在哪里 | 前端/调用方是否持续上传全量状态 | 工具在哪里执行 | 何时使用前端/客户端工具 |
|---|---|---|---|---|
| LangGraph（含 Agent Server） | 后端 thread 的 checkpointer；长期数据在 Store；`thread_id` 是持久游标；Agent Server 由服务端托管持久化 | 文档未描述前端持续上传全量状态；架构是后端通过 SDK stream API 把状态流给前端 `useStream` 渲染。恢复/中断需传同一 `thread_id` 与 resume 响应 | 图节点/工具在 LangGraph 运行时执行；工具中断时先把状态存入 checkpointer，恢复后再继续 | 普通工具不需要前端；只有 headless tools 显式 `interrupt()` 把执行委托前端时，才由 `useStream({tools})` 在客户端执行并回传结果 |
| LangChain 前端模式 | 后端 `createAgent` + 持久化 threads/checkpoints；前端是响应式投影（messages/tool calls/interrupts/values/thread metadata） | 本次所查文档未描述前端持续上传全量状态；状态从 backend stream 到 frontend。前端提交用户输入/工具结果/resume 值，不承担权威状态存储 | 默认为后端；headless tools 例外 | 当真实执行依赖仅在客户端存在的 API/数据：IndexedDB/localStorage、geolocation/clipboard/camera/file pickers、canvas/audio、隐私数据留本地、直接访问前端内存 UI 状态 |
| OpenAI Responses / Conversations | 无状态模式：调用方自行维持并每次请求传入历史；托管模式：OpenAI 服务端 Conversation object（messages/tool calls/tool outputs 等）或按 `previous_response_id` 链式关联；response 默认存 30 天，`store:false` 可关闭，Conversation 不受 30 天 TTL | 无状态模式下调用方每次请求携带所需完整输入历史（这是 API 设计，不等于上传整份工作区）；托管模式只需 conversation id / previous_response_id，由服务端保存 items | 自定义 function：模型只生成 call，应用侧代码执行并回传 `function_call_output`；hosted/built-in tools（如 web search）由平台侧托管；shell 可在 hosted container 或调用方 local runtime；Agents SDK 中 shell/apply patch/computer-use harness 留在调用方 runtime | OpenAI 公开 API 不提供“浏览器/设备 API 前端工具”这一类通用模式；官方指南将自定义 function 的执行归于“application side”，未规定是浏览器还是服务端 |
| Microsoft 365 Copilot declarative agents | Microsoft 365 Copilot 托管编排与模型基础设施；客户端承载对话；对话历史可用作请求上下文；外部 API/MCP server 自行管理各自服务数据 | 未说明持续全量上传；官方只说请求会使用 conversation history 与 available app context；Word/PowerPoint 可访问整个打开文档（实现方式未说明）；建议 API 只返回相关子集而非发送全部记录 | 托管 orchestrator 选择并调用 MCP/API actions；实际服务逻辑/业务规则/认证在外部 API 或 MCP server；插件发布不托管远程 MCP server | 官方文档未定义面向 Excel 的客户端工具执行模式；可确定的是能力/宿主支持依产品而变，外部服务负责工具执行 |

---

## 五、按四个问题归纳

### 1. 权威状态存在哪里？
- **LangGraph/LangChain**：后端图状态 + thread 级 checkpointer（Agent Server 时服务端托管）；长期数据在 Store。`thread_id` 是持久游标；前端 `useStream` 是持久状态的响应式视图。
- **OpenAI**：两条路——调用方自管（无状态，每轮传历史）或 OpenAI 服务端托管（Conversations API 的 durable conversation object / `previous_response_id` 链）。OpenAI 明确区分“请求独立无状态”与“服务端保存 response/conversation”。
- **Microsoft 365 Copilot**：托管编排与模型运行时在 Microsoft 侧；客户端承载对话；外部 API/MCP server 单独运行并负责自身业务状态/授权。对话历史与宿主 app context 参与请求，但官方未披露其持久化实现细节。

### 2. 前端是否会持续上传全量状态？
- 找到的官方文档都**没有**把“前端持续上传全量工作区状态”描述为标准架构：
  - LangChain/LangGraph 的官方架构是 backend 将 state 流式提供给 frontend，并用持久化 thread/checkpoint 支持重载与恢复。
  - OpenAI 无状态模式下由应用在请求中提供历史输入（这是上下文传递，不必然是“全量工作区状态”）；使用 Conversations/`previous_response_id` 时由服务端持有会话 items。
  - Microsoft 仅说明请求可利用 conversation history 与 available app context，并指出 Word/PowerPoint 可访问打开文档；未说明客户端持续上传全量文档。
- **边界**：这只能证明官方描述的方向与职责划分，**不能证明任何真实产品的前端绝不发送大体积状态**，也不能证明其报文里没有冗余/缓存同步字段。

### 3. 工具在哪里执行？
- **LangGraph/LangChain 默认**：后端 agent/图中执行；只有 headless tools 通过 `interrupt()` 将执行委托到前端。
- **OpenAI**：自定义 function 由应用侧执行（模型不执行自定义函数，只产出 call 参数）；平台内置/hosted 工具（如 web search）由 OpenAI 托管；shell 等可在 hosted container 或本地 runtime；Agents SDK 中执行 harness 仍留在调用方 runtime。
- **Microsoft 365 Copilot**：托管 orchestrator 选择并调用 MCP/API 插件动作，实际业务执行在外部 API/MCP server，外部服务自行做授权与业务规则检查。

### 4. 什么时候使用前端/客户端工具？
- **LangChain headless tools 给出最明确条件**：工具真实执行必须发生在用户应用中，或依赖只有客户端才有的 API/数据（IndexedDB/localStorage、geolocation/clipboard/camera/file pickers、canvas/audio、隐私数据留本地、访问前端内存 UI 状态）。
- 机制上必须显式设计：后端注册 schema 并在工具中 `interrupt()`；客户端用 `.implement()` 实现，经 `useStream({ tools })` 挂载；客户端执行后以 JSON-serializable 结果 resume 被中断的 run。
- **OpenAI** 没有对应的公开“前端工具”通用协议；其文档只划分应用侧 function 与平台 hosted tools。
- **Microsoft 365 Copilot** 文档未给出 Excel/客户端工具执行规范；不应用其他产品行为外推。

---

## 六、未知与不可外推项

1. 本次仅阅读公开文档，**未实测**任何网络请求/状态传输；前端实际报文大小、频率、重试、断线恢复细节无运行证据。
2. 未获取任何产品的私有实现；文档中的“状态持久化”不等于已证明其存储介质、加密方式、租户隔离或 TTL 细节（OpenAI 仅公开 response 默认 30 天、Conversation 不受该 TTL 限制；LangGraph 仅公开 checkpointer/Store 角色；Microsoft 未公开对话状态持久化细节）。
3. 不能从 LangChain/LangGraph 的公开框架文档推断某个具体 IDE/客户端（例如本项目所调研的工作区应用）的实现；只能证明该框架官方提供的推荐架构与 headless tools 条件。
4. 不能证明 Microsoft Excel Copilot 的工具执行位置或状态存储；已取得的官方材料只覆盖 declarative agents / plugins / orchestrator 一般架构，且 Word/PowerPoint 文档上下文访问的说明未包括 Excel。
5. “前端不上传全量状态”不能被绝对化：各平台都允许调用方传递输入、上下文、工具结果或 resume 数据；OpenAI 无状态模式甚至要求每轮随请求提供完整对话输入。可可靠支持的是：官方架构把**权威会话/图状态**放在后端持久化层或由服务端对象管理，前端/客户端主要是交互、渲染与本地工具执行界面。
6. 访问日期为 2026-12-23；官方文档可能随后更新，引用以该日抓取正文为准。
