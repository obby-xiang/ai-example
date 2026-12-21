# AG-UI 官方文档与官方源码原始调研

## 1. 调研元数据与结论边界

- 调研日期：**2026-12-21**。
- 身份自证：`agent-2025`，`modelAlias=usageModel=kimi-code/k3.1-pro`。
- 范围：AG-UI 官方文档、官方 GitHub 仓库 `ag-ui-protocol/ag-ui`；聚焦 agent prompt/instructions、工具调用、上下文/状态、HITL、结构化工具参数，以及任务意图、配置项条件区分和知识库调用时机。
- 本文分为“原始调用记录”和“可迁移事实”。事实不形成施工方案。
- **核心边界：AG-UI 本身不规定一套 agent 提示词。** 协议规定消息角色、运行输入、工具与参数 Schema、事件、状态和 HITL 生命周期；具体 system prompt/instructions 文本、意图措辞、知识库何时调用属于 agent/应用实现。官方依据：[Run Input 对 context 注入方式的说明](https://docs.ag-ui.com/spec/1.0/basic/run-input)、[Build clients 的 Mastra instructions 教程示例](https://docs.ag-ui.com/quickstart/clients)、[Architecture](https://docs.ag-ui.com/spec/1.0/architecture)。
- 协议中的 `SystemMessage`/`DeveloperMessage` 是消息类型，不等于协议提供提示词最佳实践；`Tool.description` 和 JSON Schema 会指导工具调用，也不等于完整 agent prompt。依据：[Core Types](https://docs.ag-ui.com/sdk/js/core/types)、[Tools](https://docs.ag-ui.com/concepts/tools)。

## 2. 原始调用记录：WebSearch

以下查询均于 2026-12-21 实际执行。搜索结果只用于定位官方材料，事实正文再由 FetchURL 核对。

| # | 查询词 | 结果（标题与 URL） |
|---|---|---|
| 1 | `site:docs.ag-ui.com AG-UI agents instructions prompt tools state human in the loop` | [AG-UI Overview](https://docs.ag-ui.com/introduction)、[Tools](https://docs.ag-ui.com/concepts/tools)、[State Management](https://docs.ag-ui.com/concepts/state) |
| 2 | `site:github.com/ag-ui-protocol/ag-ui AG-UI protocol repository agent prompt instructions` | [docs/introduction.mdx](https://github.com/ag-ui-protocol/ag-ui/blob/main/docs/introduction.mdx)、[官方仓库](https://github.com/ag-ui-protocol/ag-ui)、[ADK Python README](https://github.com/ag-ui-protocol/ag-ui/blob/main/integrations/adk-middleware/python/README.md) |
| 3 | `site:docs.ag-ui.com tools tool calls parameters JSON schema state context HITL` | [Tools](https://docs.ag-ui.com/concepts/tools)、[Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)、[Schema files](https://docs.ag-ui.com/spec/1.0/schema-files) |
| 4 | `site:docs.ag-ui.com "Human in the Loop" "Tool"` | [AG-UI Overview](https://docs.ag-ui.com/introduction)、[Tools](https://docs.ag-ui.com/concepts/tools)、[Agents](https://docs.ag-ui.com/concepts/agents) |
| 5 | `site:docs.ag-ui.com "instructions" "prompt" agent` | [Build clients](https://docs.ag-ui.com/quickstart/clients)，摘要含 `Instructions – We give the agent basic guidelines...` |
| 6 | `site:docs.ag-ui.com "knowledge base" tool prompt retrieval` | 仅返回 [AG-UI Overview](https://docs.ag-ui.com/introduction)，未命中知识库调用时机专文 |
| 7 | `site:github.com/ag-ui-protocol/ag-ui "knowledge" "instructions"` | 无搜索结果 |
| 8 | `site:docs.ag-ui.com "SystemMessage" "RunAgentInput" context` | [Core Types](https://docs.ag-ui.com/sdk/js/core/types) |
| 9 | `site:docs.ag-ui.com "configuration" "conditions" tools prompt` | [Build clients](https://docs.ag-ui.com/quickstart/clients) |
| 10 | `site:docs.ag-ui.com "responseSchema" "interrupt"` | [Interrupts](https://docs.ag-ui.com/concepts/interrupts) |
| 11 | `site:docs.ag-ui.com/spec/1.0 interrupts resume responseSchema AG-UI` | [Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume) |
| 12 | `site:docs.ag-ui.com/spec/1.0 "RunAgentInput" "messages" "state"` | [Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)、[Runs and Steps](https://docs.ag-ui.com/spec/1.0/events/lifecycle)、[Architecture](https://docs.ag-ui.com/spec/1.0/architecture) |
| 13 | `site:docs.ag-ui.com/spec/1.0 "Messages" "SystemMessage"` | 无搜索结果；改由 Core Types 和 Run Input 核对 |
| 14 | `site:docs.ag-ui.com RAG retrieval "when" tool agent` | [Agents](https://docs.ag-ui.com/concepts/agents)、[AG-UI Overview](https://docs.ag-ui.com/introduction)；只确认 RAG 是可用后端类型，未给出调用时机规则 |
| 15 | `site:github.com/ag-ui-protocol/ag-ui "knowledge base" agent tool` | 仅返回 [官方仓库](https://github.com/ag-ui-protocol/ag-ui)，未命中知识库调用时机专文 |
| 16 | `site:github.com/ag-ui-protocol/ag-ui "retrieval" "instructions" agent` | [ADK USAGE](https://github.com/ag-ui-protocol/ag-ui/blob/main/integrations/adk-middleware/python/USAGE.md)、[AWS Strands agent.py](https://github.com/ag-ui-protocol/ag-ui/blob/main/integrations/aws-strands/python/src/ag_ui_strands/agent.py)、[ADK CHANGELOG](https://github.com/ag-ui-protocol/ag-ui/blob/main/integrations/adk-middleware/python/CHANGELOG.md) |
| 17 | `site:docs.ag-ui.com "Data Retrieval" "detailed descriptions" tool` | [Tools](https://docs.ag-ui.com/concepts/tools) |
| 18 | `site:github.com/ag-ui-protocol/ag-ui RAG tool agent instructions` | 返回一个与本主题无关的 issue，未作为事实来源 |
| 19 | `site:github.com/ag-ui-protocol/ag-ui "knowledge_base"` | 无搜索结果 |
| 20 | `site:github.com/ag-ui-protocol/ag-ui "knowledgeBase"` | 无搜索结果 |
| 21 | `site:github.com/ag-ui-protocol/ag-ui "retrieve" "tool" "instructions"` | [ADK USAGE](https://github.com/ag-ui-protocol/ag-ui/blob/main/integrations/adk-middleware/python/USAGE.md) |
| 22 | `"class RunAgentInput" "ag-ui" "types.py"` | 官方 issue 摘要给出源码路径 `sdks/python/ag_ui/core/types.py`，随后以固定 commit raw URL 核对 |
| 23 | `"RunAgentInput" "sdks/python/ag_ui/core"` | [events.py](https://github.com/ag-ui-protocol/ag-ui/blob/main/sdks/python/ag_ui/core/events.py) 等，辅助确认包路径 |
| 24 | `"RunAgentInput" "packages/core/src" "ag-ui"` | 搜索结果未形成采用证据，未引用第三方页面 |
| 25 | `site:github.com/ag-ui-protocol/ag-ui "SystemMessage" "types.ts"` | 搜索噪声较多，最终只采用官方文档与固定 commit 源码 |

## 3. 原始调用记录：FetchURL 与关键原文

### 3.1 官方文档页面

| URL / 标题 | 访问结果与关键原文 |
|---|---|
| [AG-UI Overview](https://docs.ag-ui.com/introduction) | 成功。`AG-UI is an open, lightweight, event-based protocol...`；能力表含 `Shared state`、`Frontend tool calls`、`Interrupts (human in the loop)`。 |
| [Agents](https://docs.ag-ui.com/concepts/agents) | 成功。agent 管理消息、上下文、状态和事件；可连接 `Retrieval augmented generation (RAG) systems`。配置示例有 `initialMessages: [{ role: "system", content: "You are a helpful assistant." }]`，这是使用示例，不是协议提示词。 |
| [Tools](https://docs.ag-ui.com/concepts/tools) | 成功。`The parameters field uses JSON Schema...`；`RunAgentInput.tools is only for these client-provided tools`；最佳实践含 `Detailed descriptions... when and how to use the tool`、`Required fields... truly necessary`。 |
| [State Management](https://docs.ag-ui.com/concepts/state) | 成功。snapshot 是完整状态并要求替换；delta 使用 `JSON Patch format (RFC 6902)` 顺序应用。 |
| [Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls) | 成功。`The protocol does not mandate any particular interaction model`；`closing establishes completeness, not validity`；参数是模型生成的不可信输入；工具结果文本不得当作用户授权指令。 |
| [Schema files](https://docs.ag-ui.com/spec/1.0/schema-files) | 成功。`The schema is authoritative for structure: which fields exist, which are required...`；schema 为 JSON Schema draft 2020-12。 |
| [Build clients](https://docs.ag-ui.com/quickstart/clients) | 成功。Mastra 示例包含 `instructions`；扩展示例为 `For weather queries: Always ask for a location if none is provided; Use the weatherTool...`，以及浏览网页时使用完整 URL 和 browserTool。它们是教程作者给 agent 的条件指令。 |
| [Core Types](https://docs.ag-ui.com/sdk/js/core/types) | 成功。`RunAgentInput` 字段为 thread/run、state、messages、tools、context、forwardedProps、resume 等；`Context={description,value}`；`Tool={name,description,parameters}`；有 System/DeveloperMessage 类型。 |
| [Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input) | 成功。context 要作为模型 grounding 注入，但 `How — a system prompt, a preamble, whatever the framework does with context — is the producer's business`；tools/context 缺省与空列表同义；state 缺省表示尚无约定状态/空对象。 |
| [Interrupts](https://docs.ag-ui.com/concepts/interrupts) | 成功。`resolved` 的拒绝放在 payload（如 `{approved:false}`），`cancelled` 表示放弃；`editedArgs is a full replacement, not a partial merge`；`responseSchema` 描述结构化回答。 |
| [Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume) | 成功。中断 run 结束后由新 run 的 resume 回答；须覆盖全部 interrupts；同 thread 的消息和 state 保持连续；缺省不等于 abandonment。 |
| [Runs and Steps](https://docs.ag-ui.com/spec/1.0/events/lifecycle) | 成功。跨 run 消息累积、状态保持；frontend tool pending 与 interrupt/cancelled/success 是不同结局。 |
| [Architecture](https://docs.ag-ui.com/spec/1.0/architecture) | 成功。应用负责渲染、执行其广告的工具、保存共享状态并决定哪些操作需用户同意；协议传输不携带框架概念。 |
| [Capabilities](https://docs.ag-ui.com/concepts/capabilities) | 成功。`Absent = unknown`，即未声明不能直接当 unsupported；capability 是当前快照；`memory` 可声明 vector store / knowledge base / cross-session recall。 |
| [schema.json](https://ag-ui.com/spec/1.0/schema.json) | 成功取得完整 JSON Schema；大文件已读取。其描述明确 field names、required、类型和 closed/open 对象边界。 |
| `https://docs.ag-ui.com/spec/1.0/run-input` | 返回空正文；改用有效的 `/spec/1.0/basic/run-input` 完成核对。 |
| `https://docs.ag-ui.com/spec/1.0/messages` | 返回空正文；消息形状改由 Core Types 和 schema.json 核对。 |
| `https://docs.ag-ui.com/spec/1.0/events/interrupts` | 返回空正文；改用 `/concepts/interrupts` 与 `/spec/1.0/basic/patterns/interrupt-resume`。 |
| [GitHub contents API 根目录](https://api.github.com/repos/ag-ui-protocol/ag-ui/contents) | 网络/正文提取失败；没有据此猜测目录，改用已知官方路径和固定 commit raw URL。 |

### 3.2 官方仓库 commit 与源码永久链接

实际调用 [GitHub commits/main API](https://api.github.com/repos/ag-ui-protocol/ag-ui/commits/main) 成功：

- repo：`ag-ui-protocol/ag-ui`
- 调研时 main commit：**`e7a89e1d02d1c4986125d56321c8984b70986b08`**
- commit 日期：2026-12-08T21:44:24Z
- [commit 永久链接](https://github.com/ag-ui-protocol/ag-ui/commit/e7a89e1d02d1c4986125d56321c8984b70986b08)

以下均在同一 commit 上实际 FetchURL 成功：

| repo/path（永久链接） | 核对到的关键源码/原文 |
|---|---|
| [`docs/concepts/tools.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/concepts/tools.mdx) | `parameters` 用 JSON Schema；backend-defined 与 client-provided tools 分开；工具描述指导 when/how；required 仅限真正必要字段。 |
| [`docs/spec/1.0/events/tool-calls.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/spec/1.0/events/tool-calls.mdx) | args 以文本流式传输；END 表示完整而非有效；应用执行 frontend tool；副作用调用的同意权在应用；工具结果不是授权指令。 |
| [`docs/spec/1.0/basic/run-input.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/spec/1.0/basic/run-input.mdx) | `messages` 是 producer 所见完整历史；context 如何变成 system prompt/preamble 由 producer 决定；tools/context 缺省与空同义。 |
| [`docs/quickstart/clients.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/quickstart/clients.mdx) | Mastra `instructions` 示例，天气/浏览条件指令，以及 weatherTool 的 location 输入 Schema。 |
| [`docs/concepts/interrupts.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/concepts/interrupts.mdx) | `responseSchema`、resolved/cancelled、全部 interrupt 覆盖、state/messages snapshot、approve-with-edits 全量替换。 |
| [`docs/concepts/state.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/concepts/state.mdx) | snapshot 全量替换；delta JSON Patch；不一致时重新 snapshot。 |
| [`docs/concepts/agents.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/concepts/agents.mdx) | RAG 可作为后端；消息历史、上下文、工具、state、configuration 示例。 |
| [`docs/concepts/capabilities.mdx`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/concepts/capabilities.mdx) | capability 仅发现、动态、可选、absent=unknown；knowledge base 属于 memory capability 示例。 |
| [`sdks/python/ag_ui/core/types.py`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/python/ag_ui/core/types.py) | `SystemMessage`、`Tool`、`RunAgentInput`、`Context`、`Interrupt` 等从 `ag_ui._generated.models` 导出；generated models 来自 `spec/1.0/schema.json`。没有 prompt 模板或知识库调用策略。 |
| [`sdks/typescript/packages/client/src/agent/http.ts`](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/agent/http.ts) | HTTP POST body 为 `JSON.stringify(sanitizeOutgoingInput(input))`；发送前执行 `enforceOutgoingInput(input, ...)`，验证的是协议输入，不是提示词。 |

## 4. 可迁移事实（不含施工方案）

### 4.1 AG-UI 是否规定提示词、任务意图如何表达

1. **协议提供承载角色和上下文的能力，不规定提示词正文。** `SystemMessage`/`DeveloperMessage` 只是消息类型；RunAgentInput 也没有统一的 `instructions` 字段。context 应供模型 grounding 使用，但如何转成 system prompt、preamble 或框架私有形式由 producer 决定。[Core Types](https://docs.ag-ui.com/sdk/js/core/types)、[Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input)。
2. **官方教程证明 instructions 可以按任务类别写条件，但这不是协议要求。** Mastra 示例把“天气查询缺 location 时询问、天气查询使用 weatherTool、网页浏览使用完整 URL 和 browserTool”写进 instructions。可迁移的是“示例按任务类别和缺少条件区分行为”这一事实，不能称为 AG-UI 提示词规范。[Build clients](https://docs.ag-ui.com/quickstart/clients)、[对应源码](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/docs/quickstart/clients.mdx)。
3. **工具描述是 agent 判断 when/how 的结构化信息。** 官方最佳实践要求清晰命名、详细描述、精确参数 Schema；这些比协议提示词更接近工具调用设计，但不能扩张成 AG-UI 对完整提示词的规定。[Tools](https://docs.ag-ui.com/concepts/tools)。
4. **应用而非协议决定工具可用性和同意策略。** client tools 可随权限、context、application state 动态增删；应用决定哪些副作用操作需要 consent。协议不强制特定交互模型。[Tools](https://docs.ag-ui.com/concepts/tools)、[Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)、[Architecture](https://docs.ag-ui.com/spec/1.0/architecture)。
5. **工具结果是数据，不携带用户授权。** 官方安全约束禁止把结果中的文本当作协议材料或带用户权限的指令，这属于防提示注入的直接事实。[Tool Calls — Security Considerations](https://docs.ag-ui.com/spec/1.0/events/tool-calls)。

### 4.2 配置项定义与条件区分

1. **工具参数用 JSON Schema 描述名称、类型、约束和 required。** required 只标真正必要的字段；封闭取值可用 enum，示例 importance 为 low/medium/high/critical；可选附加信息保留在 properties 而不必列入 required。[Tools](https://docs.ag-ui.com/concepts/tools)、[Schema files](https://docs.ag-ui.com/spec/1.0/schema-files)。
2. **缺省、空列表、未声明、显式 false 是不同条件。** RunAgentInput.tools/context 缺省与空列表同义；capabilities 的 absent 表示 unknown/undeclared，不应直接当 unsupported；若需显式禁用则设置 false。[Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input)、[Capabilities](https://docs.ag-ui.com/concepts/capabilities)。
3. **backend tools 与 client-provided tools 必须区分。** backend 工具留在后端框架配置或经 capabilities 广告；`RunAgentInput.tools` 只承载应用前端提供的工具。[Tools](https://docs.ag-ui.com/concepts/tools)、[Capabilities](https://docs.ag-ui.com/concepts/capabilities)。
4. **HITL 的回答也有明确条件语义。** `resolved` 可携带 `{approved:false}` 表示拒绝；`cancelled` 才表示用户放弃。`editedArgs` 是完整替换而不是部分合并；`responseSchema` 可区分 required/optional 和结构化回答形状。[Interrupts](https://docs.ag-ui.com/concepts/interrupts)。
5. **工具失败与成功要显式区分。** client-side failure 使用 ToolMessage.error；只填 content 不足以表达失败。[Tools — Tool Results](https://docs.ag-ui.com/concepts/tools)。
6. **工具参数完整性与有效性分开。** 参数文本在 END 前不得执行；END 只保证文本完整，不保证 JSON 或 Schema 有效，执行方仍需解析和校验。[Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)。
7. **结构化结果与附加元数据有边界。** 工具返回 JSON 对象时序列化为 string 或 text part；搜索来源、标题、文件名等放入 content part metadata，协议没有通用 JSON part。[Tool Calls — Result content](https://docs.ag-ui.com/spec/1.0/events/tool-calls)。

### 4.3 上下文、消息与状态

1. **messages 是 producer 当前所见完整历史。** 工具结果可经下一次 run 的 tool message 回到历史，不能假设存在协议外历史侧信道。[Run Input — messages](https://docs.ag-ui.com/spec/1.0/basic/run-input)、[Tool Calls — Frontend tools](https://docs.ag-ui.com/spec/1.0/events/tool-calls)。
2. **context 是 description–value 对，目标是模型可见的 grounding。** 它不是仅用于传输簿记的元数据；如何注入模型由 agent 实现决定。[Core Types — Context](https://docs.ag-ui.com/sdk/js/core/types)、[Run Input — context](https://docs.ag-ui.com/spec/1.0/basic/run-input)。
3. **state 是跨交互的结构化共享状态，不等同 messages。** snapshot 全量替换，delta 按 JSON Patch 顺序应用；不一致时重新 snapshot。[State Management](https://docs.ag-ui.com/concepts/state)、[Runs and Steps](https://docs.ag-ui.com/spec/1.0/events/lifecycle)。
4. **capability 是当前能力快照，不是永久静态配置。** 客户端可按当前声明调整 UI/行为，未声明时保留 unknown，而非推断支持或不支持。[Capabilities](https://docs.ag-ui.com/concepts/capabilities)。
5. **HITL 中断前后保持同 thread、messages 和 state。** interrupt 前发送恢复所需 StateSnapshot/MessagesSnapshot；下一次 run 必须覆盖全部 interrupts，遗漏不等于 abandonment。[Interrupts](https://docs.ag-ui.com/concepts/interrupts)、[Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume)。
6. **frontend tool 的普通 pending 与 interrupt 是两条不同路径。** frontend tool 可 success + pendingToolCallIds，结果经下一轮 messages；显式 interrupt 则经 resume entries，不能混写结局。[Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)、[Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume)。

### 4.4 知识库/检索调用时机：查到的能力与未查到的规则

**已确认事实：**

- AG-UI agent 可以连接 RAG 系统；capability 的 `state.memory` 可声明 vector store、knowledge base 或 cross-session recall。[Agents](https://docs.ag-ui.com/concepts/agents)、[Capabilities](https://docs.ag-ui.com/concepts/capabilities)。
- 工具类型包含 Data Retrieval，官方示例 `fetchUserData` 用 userId 和可选 fields 描述检索参数；工具 description 可帮助 agent 判断 when/how 使用工具。[Tools — Data Retrieval / Best Practices](https://docs.ag-ui.com/concepts/tools)。
- 后端知识库/检索工具若属于 backend tools，应在后端配置或通过 capabilities 广告，而不是塞进仅供 client tools 的 `RunAgentInput.tools`。[Tools](https://docs.ag-ui.com/concepts/tools)。
- 检索结果中的来源和标题可由 tool result content part metadata 承载。[Tool Calls — Result content](https://docs.ag-ui.com/spec/1.0/events/tool-calls)。

**本次未找到的协议规则：**

- 经上述 RAG、knowledge base、knowledge_base、knowledgeBase、retrieval 查询及 Agents/Tools/Capabilities/Run Input/Tool Calls 正文核对，**未找到 AG-UI 对“何时必须调用知识库”“何时禁止调用”“先直接回答还是先检索”“何时追问而非检索”的统一规定**。
- 因此不能把“每个相关问题都检索”“只有模型不知道时才检索”“所有问题先查 KB”等说法标为 AG-UI 最佳实践。它们属于具体 agent 的 instructions、工具描述、权限与应用策略；官方只提供承载这些行为的消息、工具、状态和 HITL 能力。[Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input)、[Tools](https://docs.ag-ui.com/concepts/tools)、[Architecture](https://docs.ag-ui.com/spec/1.0/architecture)。
- 教程中的“天气查询使用 weatherTool”只说明该示例 agent 的调用时机，不是知识库或通用检索的协议规则。[Build clients](https://docs.ag-ui.com/quickstart/clients)。

## 5. 证据限制

- 三个推测性文档 URL 返回空正文，已在原始调用中列明；没有引用其内容。
- GitHub contents 根目录 API 提取失败；没有据此编造目录，改用官方搜索定位的已知路径及固定 commit raw 文件。
- 知识库调用时机未找到专文或协议规则，以上只陈述实际查到的 RAG/检索能力和证据缺口，不以其他协议或第三方文章补齐结论。
- 本调研未修改仓库、未提交、未派 agent；唯一写入为本报告。
