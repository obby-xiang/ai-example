# 业界 prompt / tool calling 调研汇总

## 1. 范围与证据口径

- 日期：2026-12-21。
- 本文汇总四份已完成的官方调研：[RAW-VERCEL.md](./raw-vercel.md)、[RAW-AG-UI.md](./raw-ag-ui.md)、[RAW-COPILOT.md](./raw-copilot.md)、[RAW-OTHER.md](./raw-other.md)，并以 `INITIAL-ANALYSIS.md`（仓外研究输入，未随本组文档入库）作为项目现状的独立事实来源。
- 项目初步分析基线为 `9fcc6c493d69248f5836c012540eeba908730604`。项目现状来自该提交树的静态阅读，不是由业界资料推导得出。
- 下文区分：
  1. **协议/框架能力**：消息、工具 schema、工具选择、状态、结构化输出等可由实现调用的能力；
  2. **提示词建议**：官方文档或源码中用于引导模型行为的自然语言写法与工具描述实践。
- 业界能力不自动等于本项目现有能力，官方提示词建议也不自动等于本项目业务结论。本文不形成施工方案。

## 2. 协议与框架能力事实

### 2.1 AG-UI：提供承载协议，不规定 agent 提示词或 KB 调用策略

- `RunAgentInput` 可携带 `messages`、`tools`、`context`、`state` 等；`Context` 是 `description/value`，`Tool` 包含 `name/description/parameters`，参数使用 JSON Schema。[Core Types](https://docs.ag-ui.com/sdk/js/core/types)、[Tools](https://docs.ag-ui.com/concepts/tools)
- `context` 应用于模型 grounding，但如何转成 system prompt、preamble 或框架私有形式由 producer 决定。[Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input)
- `SystemMessage` / `DeveloperMessage` 是消息类型，不是 AG-UI 提供的提示词模板。教程中的 `instructions` 和“天气查询缺 location 时询问”属于具体 agent 示例，不是协议规则。[Build clients](https://docs.ag-ui.com/quickstart/clients)
- 工具参数文本结束只表示完整，不表示 JSON 或 schema 有效；模型生成参数仍是不可信输入。工具结果文本也不构成用户授权指令。[Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)
- AG-UI 可连接 RAG，capability 可声明 knowledge base，但官方没有统一规定何时必须、禁止或优先调用 KB。[Agents](https://docs.ag-ui.com/concepts/agents)、[Capabilities](https://docs.ag-ui.com/concepts/capabilities)、[Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input)

### 2.2 Vercel AI SDK：instructions、工具 schema 与多步控制是不同能力层

- `instructions` 用于设置系统提示；默认不允许在 `prompt/messages` 中直接放 system 消息，除非显式开启相应选项。[Prompts](https://ai-sdk.dev/docs/foundations/prompts)、[prompt.ts 固定源码](https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/prompt/prompt.ts)
- 工具 `description` 可影响工具何时被选择；`inputSchema` 同时供模型生成输入和校验调用；`execute` 是应用侧执行函数。[Tool Calling](https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling)、[tool API](https://ai-sdk.dev/docs/reference/ai-sdk-core/tool)
- `toolChoice` 支持自动、必须、禁止及指定工具；`activeTools` 控制当前步骤可见工具；`toolOrder` 只控制定义顺序，不强制调用。[Tool Calling](https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling)、[language-model.ts 固定源码](https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/types/language-model.ts)
- `stopWhen`、`prepareStep` 可控制多步循环、逐步 instructions、工具集合和上下文。它们是代码级调度能力，不是提示词文本自身的能力。[Loop Control](https://ai-sdk.dev/docs/agents/loop-control)、[prepare-step.ts 固定源码](https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts)
- `toolSearch` / `deferLoading` 支持按需披露工具定义，发现后在后续模型步骤生效；这与业务数据检索不是同一能力。[Tool Search](https://ai-sdk.dev/docs/ai-sdk-core/tool-search)
- 结构化输出由 `output` 和 schema 表达，可与工具调用组合，且会占用额外的生成步骤。[Generating Structured Data](https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data)

### 2.3 OpenAI / Anthropic：模型发出结构化请求，应用负责执行

- OpenAI function calling 的基本分工是：模型返回 tool call，应用以调用参数执行函数，再把输出回传模型；`description` 描述何时/如何使用，`parameters` 用 JSON Schema 定义输入。[Function calling](https://platform.openai.com/docs/guides/function-calling)
- Anthropic 将 tool use 定义为应用与模型之间的契约：模型产生结构化请求，应用或 Anthropic 服务器执行，结果回到对话；模型并不自行运行应用函数。[How tool use works](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works)
- 两者均提供工具选择及 schema/strict 等机制，但具体支持范围取决于 provider 和模型，不能把某一家的 strict 语义外推到所有环境。[OpenAI Function calling](https://platform.openai.com/docs/guides/function-calling)、[Anthropic Define tools](https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools)
- OpenAI Agents SDK 可从函数签名、类型和 docstring 生成工具描述及输入 schema；这是框架生成能力，不是自然语言路由规则。[Agents SDK Tools](https://openai.github.io/openai-agents-python/tools/)、[function_schema.py 固定源码](https://github.com/openai/openai-agents-python/blob/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/function_schema.py)

### 2.4 Copilot 官方源码：工具定义进入模型 function 参数，结果回到后续上下文

- 固定归档源码将 `LanguageModelToolInformation` 映射为 `{name, description, parameters: inputSchema}`，再发送给模型；工具结果按 `toolCallId` 收集并用于后续 prompt。[toolCallingLoop.ts 固定源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/intents/node/toolCallingLoop.ts)
- 上下文包含 query、history、chatVariables、availableTools、toolCallRounds 和 toolCallResults。[intents.ts 固定源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/intents.ts)
- 这些事实说明工具描述与结构化上下文可以影响模型选择，但不证明任意自然语言规则都能成为确定性调度。[Understand AI agents](https://code.visualstudio.com/docs/agents/concepts/agents)、[Understand tools in AI agents](https://code.visualstudio.com/docs/agents/concepts/tools)

## 3. 提示词与工具描述建议事实

### 3.1 任务、实体和条件应明确

- GitHub 建议先描述目标，再列具体要求，避免 `this` 之类不确定指代，并直接陈述输出规则。[Prompt engineering for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/prompt-engineering)
- VS Code 将请求意图区分为 Understand / Plan / Implement，并要求描述目标、约束和验证方式；这属于任务表达指导，不改变实际工具权限。[Understand AI agents](https://code.visualstudio.com/docs/agents/concepts/agents)
- OpenAI 建议使用清楚的函数名、参数说明和系统提示，并通过 enum 与对象结构排除无效状态；已知参数不应让模型重复填写。[Function calling best practices](https://platform.openai.com/docs/guides/function-calling#best-practices-for-defining-functions)
- Anthropic 建议明确指令、区分独立与依赖调用，并禁止猜测缺失参数。[Prompting best practices](https://docs.anthropic.com/en/docs/build-with-claude/prompt-engineering/claude-4-best-practices)

### 3.2 工具描述应解释何时用、何时不用以及参数语义

- OpenAI 明确建议用 system prompt 描述每个函数何时及何时不使用，并说明输出代表什么。[Function calling best practices](https://platform.openai.com/docs/guides/function-calling#best-practices-for-defining-functions)
- Anthropic 将详细 description 视为工具性能的重要因素，建议覆盖用途、触发/排除条件、参数含义、限制和不返回的信息。[Define tools](https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools#best-practices-for-tool-definitions)
- Vercel 建议降低参数复杂度、使用语义化名称、给属性加描述，并在工具间存在依赖时用 description 说明输出。[Prompt Engineering](https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering)
- AG-UI 的工具最佳实践同样要求描述 when/how，并只把真正必要的字段列为 required。[Tools](https://docs.ag-ui.com/concepts/tools)

### 3.3 自动指令、手动任务模板和路径上下文应分层

- Copilot custom instructions 自动应用，prompt files 由用户手动调用；path-specific instructions 用于避免全局指令过载。[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)、[Use prompt files in VS Code](https://code.visualstudio.com/docs/agent-customization/prompt-files)
- 自动指令应短、独立并广泛适用；不同客户端可能合并指令而没有统一优先级，因此要避免互相冲突。[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)
- Markdown 链接本身不保证链接内容进入模型上下文，需要附加或读取并核实实际包含情况。[Context engineering guide](https://code.visualstudio.com/docs/agents/guides/context-engineering-guide)

## 4. 检索与 KB 调用时机的官方事实

- Anthropic 在 `auto` 模式下说明：请求映射到工具能力且答案尚不在上下文时，模型倾向于调用工具；稳定知识、创作和对话可直接回答。需要新鲜/外部数据或调用既有系统时适合工具。[When Claude uses tools](https://docs.anthropic.com/en/docs/build-with-claude/tool-use/overview#when-claude-uses-tools)、[How tool use works](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works#when-to-use-tools-and-when-not-to)
- OpenAI 将专有数据、训练集之外的信息及限制回答资源列为 RAG/检索上下文的用途。[Prompt engineering — relevant context](https://platform.openai.com/docs/guides/prompt-engineering#include-relevant-context-information)、[Agents SDK Context management](https://openai.github.io/openai-agents-python/context/)
- Copilot 源码提示区分：高层概念或不知道精确字符串时用语义 codebase search；精确代码标识符用 workspace symbols；精确关键词用文本搜索。如果不明确问题是否涉及当前 workspace，则避免代码搜索。[defaultAgentInstructions.tsx 固定源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx)
- GitHub 的 organization instruction 示例允许写“安全问题使用 Security Docs Knowledge Base”，证明可以按主题写 KB 指令；该示例不是“所有请求先查 KB”的规则。[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)
- AG-UI 没有统一的 KB 调用时机规范，其他资料也没有给出可外推到所有业务目录的“先查定义/先查 KB” universal rule。[AG-UI Run Input](https://docs.ag-ui.com/spec/1.0/basic/run-input)、[AG-UI Tools](https://docs.ag-ui.com/concepts/tools)

## 5. 避免过度工具调用的官方事实

- Copilot 明确建议：已在上下文中的文件无需重读；一个工具足以满足请求时不运行额外工具；确定性搜索不要以相同参数重复调用。[defaultAgentInstructions.tsx 固定源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx)
- VS Code 指出每个启用工具都会增加 prompt 中的定义，大工具结果会消耗上下文；工具集合应聚焦任务。[Understand tools in AI agents](https://code.visualstudio.com/docs/agents/concepts/tools)
- GitHub 说明 system instructions、工具定义、调用及结果都占上下文窗口，大文件和大命令输出尤其容易放大上下文。[Managing context for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/context-management)
- Anthropic 区分独立调用与依赖前次结果的调用，前者可并行，后者需等待；这不是“所有工具都应并行”的规则。[Prompting best practices](https://docs.anthropic.com/en/docs/build-with-claude/prompt-engineering/claude-4-best-practices)

## 6. 对本项目的可用与不可用结论边界

以下是证据边界，不是项目施工结论：

1. **可以借鉴的是表达方式**：按任务结果区分动作与知识问答，明确实体、条件和排除条件，在系统提示与工具描述中保持同一语义，并减少无信息增益的重复调用。[OpenAI](https://platform.openai.com/docs/guides/function-calling#best-practices-for-defining-functions)、[Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/prompt-engineering)
2. **不能借协议名直接引入能力**：`prepareStep`、`activeTools`、`toolSearch`、structured output、AG-UI state/HITL 等是否存在，必须由本项目代码事实证明，不能因官方支持就写入提示词-only 方案。[Vercel Loop Control](https://ai-sdk.dev/docs/agents/loop-control)、[AG-UI Architecture](https://docs.ag-ui.com/spec/1.0/architecture)
3. **提示词不是确定性调度器**：模型仍可能选错工具或参数；schema 校验也不等于业务语义正确。需要确定性保证时必须由现有宿主机制提供，不能声称仅靠文字即可实现。[AG-UI Tool Calls](https://docs.ag-ui.com/spec/1.0/events/tool-calls)、[Anthropic How tool use works](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works)
4. **项目当前结构独立成立**：初步分析显示，当前 `create_task` 只有 `defCodes`、`conditions.fields` 等现有参数，没有 `levels/level`；`list_config_defs` 无入参但返回层级元数据。该事实来自 `INITIAL-ANALYSIS.md`（仓外研究输入，未随本组文档入库）对 `9fcc6c49` 的静态阅读，不是任何官方 SDK 的能力推导。
5. **层级与 KB 是项目领域规则**：官方资料支持“按任务相关性检索”和“按主题使用 KB”，但并未规定本项目的配置目录、国家/计税单元/全局层级、公共计税单元字段或 KB 样例应如何使用。这些只能依据项目现有枚举、schema 和工具契约审视，不能借业界资料扩张业务规格。
6. **不把官方示例中的数量写成项目限制**：本文只保留“减少无效调用、减少选择歧义”的事实，不将任何官方示例中的工具数、步数或调用次数作为本项目新限制。[Vercel Prompt Engineering](https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering)、[Copilot tools](https://code.visualstudio.com/docs/agents/concepts/tools)

## 7. 原始证据索引

- [RAW-VERCEL.md](./raw-vercel.md)
- [RAW-AG-UI.md](./raw-ag-ui.md)
- [RAW-COPILOT.md](./raw-copilot.md)
- [RAW-OTHER.md](./raw-other.md)
- `INITIAL-ANALYSIS.md`（仓外研究输入，未随本组文档入库）

各来源的访问失败、源码 commit、原文摘录及未覆盖范围以原始报告为准。
