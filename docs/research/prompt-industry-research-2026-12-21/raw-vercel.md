# RAW-VERCEL：Vercel AI SDK 官方文档与官方源码调研原始记录

- 调研执行者身份（初始自证输出）：`{"agentId":"agent-335","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-335","usageModel":"DeepSeek/deepseek-flash","usageTime":1797840055133}`
- 调研日期：2026-12-21（Asia/Shanghai）；第一批调用起点时间 `2026-12-21T16:01:01+08:00`（其余调用仅记录到日期同日，未单独记录时刻）
- 调研范围：仅使用 `WebSearch` 与 `FetchURL` 访问官方页面 `ai-sdk.dev/docs/**` 与官方 GitHub 仓库 `github.com/vercel/ai`（API / raw 源码）。未使用二手博客，未凭记忆补充事实，未修改仓库、未提交、未派发 agent；唯一写入文件为本报告（入库文档即本文件 [`raw-vercel.md`](./raw-vercel.md)）。
- 官方源码基准 commit：`vercel/ai` @ `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（`commit.author.date` = `2026-12-11T00:55:35Z`，提交信息 `Version Packages (#26117)`，tree SHA `4fab9868b75ac5e8d58a4f6a0a1d87fb956c3faa`；来源：`https://api.github.com/repos/vercel/ai/commits/main`，对应网页 `https://github.com/vercel/ai/commit/79c87ff7263c3d067cadb7c569d3c21dd70bb15f`）。

> 说明：本文件严格分为「一、原始调用日志」与「二、已核实事实」「三、与关注点的官方事实对应」「四、失败记录与限制」。第一部分只记调用与原始返回；第二、三部分的事实均逐条附官方 URL / 源码永久链接。

---

## 一、原始调用日志

### 1.1 WebSearch 原始调用

所有 WebSearch 日期均为 2026-12-21。WebSearch 工具返回形式为结果列表（Title / Site / URL / Snippet），无独立 HTTP 状态码。

#### WS-1
- 工具：`WebSearch`
- 查询词：`site:ai-sdk.dev/docs prompts system instructions tools tool calling`
- 结果：返回 3 条，均为 `ai-sdk.dev` 官方页面：
  1. Title: `Prompts` — URL: `https://ai-sdk.dev/docs/foundations/prompts`
     Snippet: "System prompts are the initial set of instructions given to models that help guide and constrain the models' behaviors and responses."
  2. Title: `Tool Calling` — URL: `https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
     Snippet: "As covered under Foundations, tools are objects that can be called by the model to perform a specific task. Function tools and dynamic tools contain several ..."
  3. Title: `Prompt Engineering` — URL: `https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`
     Snippet: "You can include example input/outputs of tool calls in your prompt to help the model understand how to use the tools."

#### WS-2
- 工具：`WebSearch`
- 查询词：`site:ai-sdk.dev/docs toolChoice activeTools prepareStep agents`
- 结果：返回 10 条（含重复/带参数 URL 条目）。关键条目：
  1. Title: `WorkflowAgent | AI SDK` — URL: `https://ai-sdk.dev/docs/agents/workflow-agent`
     Snippet 含：`prepareStep: ({ stepNumber, experimental_sandbox }) => { if (stepNumber > 5) { return { toolChoice: 'none' }; // Fo...`
  2. Title: `Loop Control | AI SDK` — URL: `https://ai-sdk.dev/docs/agents/loop-control`
     Snippet: "Prepare Step Tool Selection Control which tools are available at each step... `prepareStep: async ({ stepNumber, steps }) => { // Search phase (steps 0-2...`"
  3. Title: `Migrate AI SDK 4.x to 5.0` — URL: `https://ai-sdk.dev/docs/migration-guides/migration-guide-5-0`
     Snippet 提及 `prepareStep` 不再 experimental、`return { activeTools: ['w...`。
  4. Title: `Migrate AI SDK 4.0 to 5.0` — URL 显示为 `https://ai-sdk.dev/docs/reference/ai-sdk-ui/append-response-messages`（搜索结果标题与 URL 不一致，按原样记录）
  5. Title: `generateText | AI SDK` — URL: `https://ai-sdk.dev/docs/reference/ai-sdk-core/generate-text`
     Snippet: "parameters: instructions: Instructions | undefined ... tools ..."
  6. 同上页面带 `?from=graph&...` 参数条目
  7. Title: `streamText | AI SDK` — URL: `https://ai-sdk.dev/docs/reference/ai-sdk-core/stream-text`
     Snippet: "toolChoice?: ToolChoice Optionally set which tool the model must call... activeTools?: ActiveTools If provided, only these tools are enabled/available for this step... toolOrder?: ToolOrder ... instructions?: Instructions Optionally override the instructions sent to the model for this step..."
  8. 同 `streamText` 页带 `?source=juhe&...` 参数的重复条目
  9. Title: `Loop Control` — URL: `https://ai-sdk.dev/docs/agents/loop-control.md`
     Snippet: loop continues until finish reason other than tool-calls / tool without execute / approval / stop condition；`stopWhen` 与 `prepareStep`。

#### WS-3
- 工具：`WebSearch`
- 查询词：`site:ai-sdk.dev/docs generating structured data output schema tool inputSchema`
- 结果：返回 10 条。关键条目：
  1. Title: `Generating Structured Data | AI SDK` — URL: `https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`
     Snippet 提及 "Generating Structured Outputs with Tools ... combine it with tool calling"，示例含 `tool({ description: 'Get the weather for a location', inputSchema: z.object({ location: z.string() }), ...`
  2. 同页带 `?from=graph...` 的重复条目
  3. Title: `Tool calling with structured outputs | AI SDK` — URL: `https://ai-sdk.dev/docs/troubleshooting/tool-calling-with-structured-outputs`
     Snippet: "When using `output` with tool calling, the structured output generation counts as an additional step ... adjust your `stopWhen` condition..."
  4. Title: `AI SDK 6` — URL: `https://ai-sdk.dev/docs/announcing-ai-sdk-6-beta`（标注 Date 2025-12-22）
     Snippet: "Tool Calling with Structured Output ... AI SDK 6 unifies `generateObject` and `generateText` to enable multi-step tool calling loops with structured output generation at the end."
  5. Title: `AI SDK 6 Beta` — URL: `https://ai-sdk.dev/docs/introduction/announcing-ai-sdk-6-beta`
  6. Title: `Tool Calling | AI SDK` — URL: `https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
     Snippet 提及 Tool Call Repair 示例与 structured outputs repair。
  7. Title: `generateText | AI SDK` — URL: `https://ai-sdk.dev/docs/reference/ai-sdk-core/generate-text`
     Snippet 提及 `inputSchema: (options: { toolName: string }) => JSONSchema7` 与 `output?: Output` 规格。
  8. Title: `Prompt Engineering | AI SDK` — URL: `https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`
     Snippet: "Tool & Structured Data Schemas Optional Parameters ... optional parameters should use `.nullable()` instead of `.optional()`"
  9. Title: `valibotSchema` — URL: `https://ai-sdk.dev/docs/reference/ai-sdk-core/valibot-schema`
  10. （其余条目未在上下文保留完整列表）

#### WS-4
- 工具：`WebSearch`
- 查询词：`site:github.com/vercel/ai packages/ai/src tool description inputSchema prepareStep activeTools`
- 结果：返回官方 GitHub 仓库 issue 搜索结果（非文档规范正文）：
  1. `streamText fails silently when prepareStep forces a tool not in activeTools (on subsequent steps)` — `https://github.com/vercel/ai/issues/11987`（2026-01-23）
  2. `WorkflowAgent treats activeTools: [] as all tools` — `https://github.com/vercel/ai/issues/20066`（2026-08-31）
  3. `[SDK V5][Amazon Bedrock] Hitting "The toolConfig field must be defined..." when setting toolChoice: 'none'` — `https://github.com/vercel/ai/issues/7528`
  4. `activeTools still executes disabled tools and breaks ...` — `https://github.com/vercel/ai/issues/13448`
  5. `` `ToolLoopAgent.prepareStep` activeTools changes bust ... `` — `https://github.com/vercel/ai/issues/14170`
  6. `activeTools filtering allows execution of tool calls not in ...` — `https://github.com/vercel/ai/issues/8653`

#### WS-5
- 工具：`WebSearch`
- 查询词：`site:github.com/vercel/ai "ToolLoopAgent" instructions prepareStep activeTools toolChoice module`
- 结果：返回官方仓库 issue / CHANGELOG 搜索结果：
  1. issue `https://github.com/vercel/ai/issues/14170`
  2. issue `https://github.com/vercel/ai/issues/20120`（`WorkflowAgent parity and durable-boundary follow-ups`）
  3. issue `https://github.com/vercel/ai/issues/18518`（`ToolLoopAgent: prepareCall types also omit toolChoice...`）
  4. issue `https://github.com/vercel/ai/issues/20066`
  5. `ai/packages/ai/CHANGELOG.md at main` — `https://github.com/vercel/ai/blob/main/packages/ai/CHANGELOG.md`
  6. issue `https://github.com/vercel/ai/issues/18021`（`Design a unified tool registry and availability API before graduating filterActiveTools`）

#### WS-6
- 工具：`WebSearch`
- 查询词：`site:ai-sdk.dev/docs tool search deferLoading toolSearch`
- 结果：返回 4 条：
  1. Title: `Code Mode | AI SDK` — `https://ai-sdk.dev/docs/ai-sdk-core/code-mode`
     Snippet: "Using Code Mode with `generateText` Searching Deferred Tools Use `toolSearch()` with `deferLoading: true` to expose tools only when the model needs them. With `toolDiscovery: 'conversation'`, discovered definitions arrive in user messages, preserving the tool-definition cache ... See Tool Search for direct-calling and code mode examples."
  2. Title: `Tool Search | AI SDK` — `https://ai-sdk.dev/docs/ai-sdk-core/tool-search`
     Snippet: "AI SDK Core `toolSearch()` lets a model find the tools it needs without loading every tool's definition into its initial context. Register tools with `deferLoading: true`; search matches their names and descriptions and makes them available on the next model step. Use it with `generateText`, `streamText`, `ToolLoopAgent`, or `WorkflowAgent` from `@ai-sdk/workflow`. The model supplies a search query; the factory optionally accepts an application-defined `search` callback and a `maxResults` limit."
  3. Title: `dynamicTool | AI SDK` — `https://ai-sdk.dev/docs/reference/ai-sdk-core/dynamic-tool`
     Snippet: `description?: string | ((options: { context: Context; experimental_sandbox?: Experimental_SandboxSession }) => string)` ... `deferLoading?: boolean`
  4. Title: `tool | AI SDK` — `https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
     Snippet: `description?: string | ((options: { context: CONTEXT; experimental_sandbox?: Experimental_SandboxSession }) => string) Information about the purpose of the tool including details on how and when it can be used by the model...` `deferLoading?: boolean Keep this tool out o...`

### 1.2 FetchURL 原始调用（文档页面）

#### F-1
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/foundations/prompts`
- 工具结果：成功；官方页面标题 `Prompts`
- 关键原文摘录：
  - "Prompts are instructions that you give a large language model (LLM) to tell it what to do."
  - "System prompts are the initial set of instructions given to models that help guide and constrain the models' behaviors and responses. You can set system prompts using the `instructions` property."
  - "System messages in `prompt` or `messages` are rejected by default; use the `instructions` property for system instructions, or set `allowSystemInMessages: true`..."
  - "Opting in with `allowSystemInMessages` can create a prompt injection risk where users can override or set the system prompt by injecting system messages. In most cases, only trusted server-side code should set system instructions via the `instructions` property."
  - 示例：`instructions: 'You help plan travel itineraries...'`。
  - Messages 支持 `user/assistant/tool` 角色；assistant 可含 `tool-call` parts，tool 可含 `tool-result`；一个 assistant 可含多个 tool calls，一个 tool message 可含多个 tool results。
  - 同页 `System Messages` 段再次说明 `instructions` 或 `allowSystemInMessages: true`。

#### F-2
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
- 工具结果：成功；官方页面标题 `Tool Calling`；返回内容 55,664 字符，完整输出由工具保存于会话工具结果目录（仓外临时目录，未随文档入库）
- 关键原文摘录：
  - 核心元素：
    - "**`description`**: An optional description of the tool that can influence when the tool is picked. It can be a string or a function that derives the description from the tool's context and experimental sandbox."
    - "**`inputSchema`**: A Zod schema or a JSON schema that defines the input parameters. The schema is consumed by the LLM, and also used to validate the LLM tool calls."
    - "**`execute`**: An optional async function ... It is optional because you might want to forward tool calls to the client or to a queue instead of executing them in the same process."
    - "**`strict`**: optional boolean — Enables strict tool calling when supported by provider."
  - `tools` 参数对象 key 为工具名，value 为 tool；示例 `z.object({ location: z.string().describe('The location to get the weather for') })`。
  - `## Dynamic Descriptions`：
    - "Tool descriptions can be fixed strings or functions. Use a function when the description sent to the model should depend on the current tool context or experimental sandbox, such as a tenant, project, environment, or workspace. The description function is resolved before the tool definition is sent to the model for each generation step... If `prepareStep` updates `toolsContext` ... next step uses those updated values."
    - 示例 `description: ({ context, experimental_sandbox }) => [...]`。
  - `## Strict Mode`：
    - "providers that support strict tool calling will only generate tool calls that are valid according to your defined `inputSchema` ... not all schemas may be supported ... depends on provider. By default, strict mode is disabled. You can enable it per-tool by setting `strict: true`..."
  - `## Input Examples`（保存文件约 122–146 行）：
    - "You can specify example inputs for your tools to help guide the model on how input data should be structured. When supported by providers, input examples can help when JSON schema itself does not fully specify the intended usage or when there are optional values."
    - 示例 `inputExamples: [{ input: { location: 'San Francisco' } }, { input: { location: 'London' } }]`。
    - 原文："Only the Anthropic providers supports tool input examples natively. Other providers ignore the setting."
  - `## Multi-Step Calls (using stopWhen)`（约 385–470 行）：
    - "With the `stopWhen` setting, you can enable multi-step calls ... When `stopWhen` is set and the model generates a tool call, AI SDK will trigger a new generation passing in the tool result until there are no further tool calls or the stopping condition is met."
    - 内置条件：`isStepCount(count)`（`generateText`/`streamText` 默认 `isStepCount(1)`）、`hasToolCall(...toolNames)`、`isLoopFinished()`。
    - "`stopWhen` conditions are only evaluated when the last step contains tool results."
    - 比喻原文："if the person does not have the requisite knowledge in their common knowledge (a model's training data), the person may need to look up information (use a tool) before they can provide you with an answer. In the same way, the model may need to call a tool to get the information it needs to answer your question where each generation (tool call or text generation) is a step."
  - `### prepareStep callback`（约 563–607 行）：
    - "called before a step is started"；参数含 `model`、`stopWhen`、`stepNumber`、`steps`、`instructions`、"The instructions that will be sent to the model for the current step. If `prepareStep` returns an `instructions` override, those instructions carry forward as the default for later steps."、`initialInstructions`、`messages`、`initialMessages`、`responseMessages`、`runtimeContext`、`toolsContext`、`experimental_sandbox`。
    - 示例 `return { model, toolChoice: { type: 'tool', toolName: 'tool1' }, activeTools: ['tool1'] }`。
    - "If you return `instructions`, those instructions carry forward to later steps until `prepareStep` returns another `instructions` or `system` override. Use `initialInstructions` when you need to restore or compare against the top-level instructions from the original call."
  - `## Dynamic Tools`（约 703–768 行）：`dynamicTool({ description, inputSchema, execute })`；input 类型为 `unknown`，需运行时验证；`toolCall.dynamic` 标志；用于 MCP / runtime-defined / externally loaded tools。
  - `## Tool Choice`（约 803–843 行）：
    - `auto`（默认）：模型可选择是否调用及调用哪个工具。
    - `required`：模型必须调用工具，可自行选择哪个。
    - `none`：模型不得调用工具。
    - `{ type: 'tool', toolName: string (typed) }`：模型必须调用指定工具。
    - "When `toolChoice` is `'none'`, the SDK prevents local tool execution even if model returns a tool call. Such responses produce a `ToolChoiceViolationError`." streamText 会隐藏 tool parts；被拒绝调用的 repair/refinement 被跳过。
  - `## Active Tools`（约 1373–1393 行）：
    - "Language models can only handle a limited number of tools at a time, depending on the model. To allow for static typing using a large number of tools and limiting the available tools to the model at the same time, the AI SDK provides the `activeTools` property. It is an array of tool names that are currently active. By default, value is `undefined` and all tools are active."
    - 示例 `activeTools: ['firstTool']`。
  - `## Tool Order`（约 1394–1423 行）：
    - "Some providers include tool definitions in the cached portion of a request. If the order of those definitions changes ... provider may not reuse cached prefix ... Use `toolOrder` ... list can be partial: tools listed are sent first in that order, any remaining afterwards alphabetical."
    - "`toolOrder` controls only order ... does not force model to call a tool. Use `toolChoice` to control tool selection, and `activeTools` when you want to limit which tools are available. When both provided, `activeTools` filters first and `toolOrder` orders remaining tools."
  - 保存文件中其他可见章节（标题记录，未逐条摘录）：Tool Execution Approval（147–384 行）、Tool call execution concurrency（496+ 行）、lifecycle callbacks（526+ 行）、Response Messages（676+ 行）、Preliminary Tool Results（769+ 行）、Tool Execution Options / experimental sandbox / runtime context（844–1080 行）、Tool Input Lifecycle Hooks（1081+ 行）、Types（1124+ 行）、Handling Errors（1175+ 行）、Tool Call Repair（1252+ 行）、Multi-modal Tool Results（1424+ 行）、末尾 MCP 对比表（AI SDK Tools: "Prompt Control: Full control over descriptions and schemas", "Schema Control: You define and optimize for your model", "Best For: Production applications requiring control and performance"；MCP Tools: "Controlled by MCP server owner", "Best For: Development iteration, user-provided tools"）。

#### F-3
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`
- 工具结果：成功；官方页面标题 `Prompt Engineering`（`AI SDK Core / Tips`）
- 关键原文摘录：
  - `### Prompts for Tools`："When you create prompts that include tools, getting good results can be tricky as the number and complexity of your tools increases." 七条 tips：
    1. "Use a model that is strong at tool calling, such as `gpt-6-astra` or `claude-sonnet-5-5`. Weaker models will often struggle to call tools effectively and flawlessly."
    2. "Keep the number of tools low, e.g. to 5 or less."
    3. "Keep the complexity of the tool parameters low. Complex Zod schemas with many nested and optional elements, unions, etc. can be challenging for the model to work with."
    4. "Use semantically meaningful names for your tools, parameters, parameter properties, etc. The more information you pass to the model, the better it can understand what you want."
    5. "Add `.describe("...")` to your Zod schema properties to give the model hints about what a particular property is for."
    6. "When the output of a tool might be unclear to the model and there are dependencies between tools, use the `description` field of a tool to provide information about the output of the tool execution."
    7. "You can include example input/outputs of tool calls in your prompt to help the model understand how to use the tools. Keep in mind that the tools work with JSON objects, so the examples should use JSON."
    - "In general, the goal should be to give the model all information it needs in a clear way."
  - `### Tool & Structured Data Schemas`：
    - Zod Dates：模型返回日期为字符串，使用 `z.string().datetime()` / `.date()` + transform。
    - `#### Optional Parameters`："For maximum compatibility, optional parameters should use `.nullable()` instead of `.optional()`"（提及严格 schema 校验与 OpenAI structured outputs strict mode）。
    - `#### Temperature Settings`："For tool calls and object generation, it's recommended to use `temperature: 0` to ensure deterministic and consistent results... Lower temperature values reduce randomness... particularly important when model needs to: Generate structured data with specific formats / Make precise tool calls with correct parameters / Follow strict schemas consistently."
  - Debugging：warnings、请求消息（`include: { requestMessages: true }`）、原始 HTTP 请求体（`result.finalStep.request.body`）。

#### F-4
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/agents/loop-control`
- 工具结果：成功；官方页面标题 `Loop Control`
- 关键原文摘录：
  - 循环继续条件直到：finish reasoning 不是 tool-calls / 调用的工具没有 `execute` / 工具调用需要 approval / 满足 stop condition；steering/queued messages 可让循环继续。
  - `stopWhen`：`ToolLoopAgent` 默认 20 步（`isStepCount(20)`）；`WorkflowAgent.stream()` 无默认上限，`WorkflowAgent.generate()` 默认 20。
  - 内置：`isStepCount(count)`、`hasToolCall(...toolNames)`、`isLoopFinished()`。
  - `prepareStep` 每步开始前运行；接收 `messages`、`initialMessages`、`responseMessages`；可覆盖 `model`、settings（`temperature`、`maxOutputTokens` 等）、messages（配合 `pruneMessages` 做 compaction）、Tool Selection、`experimental_sandbox`。
  - `### Tool Selection` 示例原文：
    ```
    prepareStep: async ({ stepNumber, steps }) => {
      // Search phase (steps 0-2)
      if (stepNumber <= 2) {
        return { activeTools: ['search'], toolChoice: 'required' };
      }
      // Analysis phase (steps 3-5)
      if (stepNumber <= 5) {
        return { activeTools: ['analyze'] };
      }
      // Summary phase (step 6+)
      return { activeTools: ['summarize'], toolChoice: 'required' };
    },
    ```
    另："You can also force a specific tool to be used": step 0 用 `toolChoice: { type: 'tool', toolName: 'search' }`，step 5 用 summarize。
  - `### Access Step Information`：`prepareStep` 接收的 `steps` 含此前 tool calls/results；示例：
    `const previousToolCalls = steps.flatMap(step => step.toolCalls); const previousResults = steps.flatMap(step => step.toolResults); if (previousToolCalls.some(call => call.toolName === 'dataAnalysis')) return { toolChoice: { type: 'tool', toolName: 'reportGenerator' } };`
  - `## Forced Tool Calling`：
    - "You can force the agent to always use tools by combining `toolChoice: 'required'` with a `done` tool that has no `execute` function. This pattern ensures the agent uses tools for every step and stops only when it explicitly signals completion."
    - 示例 `done: tool({ description: 'Signal that you have finished your work', inputSchema: z.object({ answer: z.string().describe('The final answer') }) })`（无 execute），配合 `toolChoice: 'required'`；结果取自 `result.staticToolCalls[0].input.answer`。
    - "Key aspects: `toolChoice: 'required'` forces model to call a tool every step instead of generating text directly. This ensures the agent follows a structured workflow. `done` tool without `execute` acts as termination signal. ... useful when you want the agent to always use specific tools for operations (like code execution or data retrieval) rather than attempting to answer directly."
  - Steering/Queueing（experimental）、Manual Loop Control（自行用 `generateText` 循环、push `result.responseMessages`、`result.text` 有值时 break）。
  - Read more 链接：Memory、Policy-Based Tool Approvals、Subagents、Tool Approvals。

#### F-5
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`
- 工具结果：成功；官方页面标题 `Generating Structured Data`
- 关键原文摘录：
  - Intro："While text generation can be useful, your use case will likely call for generating structured data. For example, you might want to extract information from text, classify data, or generate synthetic data."
  - "AI SDK standardizes structured object generation across model providers using the `output` property on `generateText` and `streamText`. You can use Zod schemas, Valibot, or JSON schemas ... AI model will generate data that conforms to that structure."
  - "Structured output generation is part of the `generateText` and `streamText` flow. This means you can combine it with tool calling in the same request."
  - Output 类型：`Output.text()`、`Output.object({ schema })`、`Output.array({ element, minItems, maxItems })`、`Output.choice({ options })`、`Output.json()`。
    - `Output.choice`："Use ... when you expect the model to choose from a specific set of string options, such as for classification or fixed-enum answers." 示例 options `['sunny','rainy','snowy']`；非法值会校验报错。
  - "When combining with tools, account for this in your `stopWhen` configuration"；"structured output generation counts as a step"。
  - `## Generating Structured Outputs with Tools`：示例组合 `tools: { weather: tool(...) }` + `output: Output.object({ schema: z.object({ summary: z.string(), recommendation: z.string() }) })` + `stopWhen: isStepCount(5)`。
  - `## Property Descriptions`："You can add `.describe("...")` to individual schema properties to give the model hints about what each property is for. This helps improve the quality and accuracy of generated structured data"；"Property descriptions are particularly useful for: Clarifying ambiguous property names; Specifying expected formats or conventions; Providing context for complex nested structures."
  - `## Output Name and Description`：可选 `name`、`description`；"These are used by some providers for additional LLM guidance, e.g. via tool or schema name." 适用于 Output.object/array/choice/json。
  - 错误处理：`AI_NoObjectGeneratedError` / `AI_NoOutputGeneratedError`；保留 `text`、`response`、`usage`、`cause`；若最后一步以 `tool-calls` 结束而非 stop，则不产生 output。

#### F-6
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/agents/workflow-agent`
- 工具结果：成功；官方页面标题 `WorkflowAgent`；返回内容 50,713 字符，完整输出由工具保存于会话工具结果目录（仓外临时目录，未随文档入库）
- 关键原文摘录：
  - "The `WorkflowAgent` from `@ai-sdk/workflow` is designed for building **durable, resumable agents** ... runs a tool loop like `ToolLoopAgent` and adds automatic state persistence, tool schema serialization, and tool approval flows that survive workflow step boundaries."
  - "Why Durable Agents? ... A standard `ToolLoopAgent` runs entirely in memory — if the process crashes, all progress is lost. For production agents that make multiple tool calls, this creates problems: Statefulness ... Resumability ... Human-in-the-loop ... Observability — Each tool call runs as a discrete workflow step, visible in dashboards."
  - ToolLoopAgent vs WorkflowAgent 对比表：Package `ai` vs `@ai-sdk/workflow`；Runtime In-memory vs Workflow；Durability Lost on crash vs Survives restarts；Tool retries Manual vs Automatic (via workflow steps)；Human approval Built-in vs Built-in + survives suspension；`generate()` Available vs Available with durable non-streaming model calls；`stream()` Available vs Primary API；Stream output `streamText` return value vs `writable` 参数 `ModelCallStreamPart`。
  - "For simpler use cases that don't need durability, use `ToolLoopAgent` from `ai` package."
  - 创建示例：`new WorkflowAgent({ model, instructions: 'You are a helpful assistant.', tools: { weather: tool({...}) } })`；model 可为 Gateway string / provider instance / step function；工具等需可序列化。

#### F-7
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling#active-tools`
- 工具结果：成功；官方页面标题 `Tool Calling`；55,229 字符，完整输出由工具保存于会话工具结果目录（仓外临时目录，未随文档入库）；内容与 F-2 相同。

#### F-19（新增，工具发现专题）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`
- 工具结果：成功；官方页面标题 `Tool Search`（`AI SDK Core`）
- 关键原文摘录：
  - "`toolSearch()` lets a model find the tools it needs without loading every tool's definition into its initial context. Register tools with `deferLoading: true`; search matches their names and descriptions and makes them available on the **next model step**."
  - "Use it with `generateText`, `streamText`, `ToolLoopAgent`, or `WorkflowAgent` from `@ai-sdk/workflow`. The model supplies a search query; the factory optionally accepts an application-defined `search` callback and a `maxResults` limit. `WorkflowAgent` supports direct tool calling; the other APIs also support cache-preserving code mode."
  - Direct Tool Calling："The model initially sees only `search`. After searching, matching definitions are added to the provider's tool list and the model calls those tools directly. This changes the tool definitions and can invalidate the cached prompt prefix."
  - 示例：
    ```
    const weather = tool({
      deferLoading: true,
      description: 'Get the weather forecast for a city.',
      inputSchema: z.object({ city: z.string() }),
      execute: async ({ city }) => ({ city, forecast: 'Rain tomorrow.' }),
    });

    const result = await generateText({
      model: "anthropic/claude-sonnet-5.5",
      tools: { search: toolSearch(), weather },
      stopWhen: isStepCount(5),
      prompt: 'Will it rain in Bangalore tomorrow?',
    });
    ```
  - Code Mode："Set `toolDiscovery: 'conversation'` to announce discovered definitions in user messages while keeping the provider-visible code tool unchanged. **This preserves the tool-definition cache as tools are discovered.** Actual prompt-cache reuse depends on the provider."
  - "In both modes, search loads up to five matches by default, respects `activeTools` and caller routing, and keeps discovered tools available for the rest of the generation. MCP client tools work too: add `deferLoading: true` to the tools returned by `client.tools()`."
  - "Set `maxResults` to change the number of matching tools loaded per search ... `maxResults` must be a positive safe integer. A larger limit can load related tools in one search, but also adds more tool definitions to the model context. It does not change keyword matching or ranking."
  - `## Custom Search`："Provide a `search` callback when your application needs different matching or ranking. It receives the query and all eligible deferred tool names and resolved descriptions, and returns ranked names. It can be synchronous or asynchronous." 示例按 `/\bgmail\b/i` 返回 `['gmail_list_messages', 'gmail_get_message']`。
  - "The SDK filters unknown names and duplicates before keeping the first `maxResults` valid results (five by default). Tools excluded by `activeTools` or caller routing remain unavailable. Discovery still takes effect on the next model step."

#### F-20（新增，tool 参考页）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
- 工具结果：成功；官方页面标题 `tool`（API Reference）
- 关键原文摘录：
  - "`Tool` type is a union of four tool kinds: `FunctionTool` ... `DynamicTool` ... `ProviderDefinedTool` ... `ProviderExecutedTool` ..."
  - 示例：
    ```
    export const weatherTool = tool({
      description: 'Get the weather in a location',
      inputSchema: z.object({
        location: z.string().describe('The location to get the weather for'),
      }),
      execute: async ({ location }) => ({
        location,
        temperature: 72 + Math.floor(Math.random() * 21) - 10,
      }),
    });
    ```
  - `description?`："Information about the purpose of the tool including details on how and when it can be used by the model. Provide a string for a fixed description, or a function to derive the description from the tool-specific context and optional experimental sandbox before each model call."
  - `deferLoading?`："Keep this tool out of the model context until toolSearch discovers it. Supports direct calling or code mode with toolDiscovery: 'conversation'. Discovered tools become available on the next model step. Defaults to false."
  - `inputSchema`："The schema of the input that the tool expects. The language model will use this to generate the input. It is also used to validate the output of the language model. Use descriptions to make the input understandable for the language model. You can either pass in a Zod schema or a JSON schema (using the `jsonSchema` function)."
  - `inputExamples?`："An optional list of input examples that show the language model what the input should look like."
  - `strict?`："Strict mode setting for the tool. Providers that support strict mode will use this setting to determine how the input should be generated. Strict mode will always produce valid inputs, but it might limit what input schemas are supported."
  - `execute?`："An async function that is called with the arguments from the tool call and produces a result or a results iterable. ... If not provided, the tool will not be executed automatically."
  - `contextSchema?`："An optional schema that describes the tool-specific context expected by the tool..."
  - `replay?`："'never' | 'safe' — Whether a durable executor may run the tool again after an execution was interrupted without recording its outcome..."

### 1.3 FetchURL 原始调用（GitHub API / 官方源码）

#### G-1（成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://api.github.com/repos/vercel/ai/commits/main`
- 工具结果：成功（JSON）；完整输出由工具保存于会话工具结果目录（仓外临时目录，未随文档入库）
- 原始关键字段：
  - `sha`: `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`
  - `commit.author.date`: `2026-12-11T00:55:35Z`
  - `commit.message`: `Version Packages (#26117)`
  - `tree.sha`: `4fab9868b75ac5e8d58a4f6a0a1d87fb956c3faa`
  - `html_url`: `https://github.com/vercel/ai/commit/79c87ff7263c3d067cadb7c569d3c21dd70bb15f`
  - `parents[0].sha`: `409f5d409b25265594b1a56e0947e2d380dc0efd`

#### G-2（失败）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/main/packages/ai/src/tool/tool.ts`
- 工具结果：失败——返回正文为空：`The response body is empty.`

#### G-3（成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/main/packages/ai/src/agent/tool-loop-agent.ts`
- 工具结果：成功；官方 TypeScript 源码；repo `vercel/ai`，path `packages/ai/src/agent/tool-loop-agent.ts`，main 对应 commit `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`；永久链接：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/agent/tool-loop-agent.ts`
- 关键原文：
  - Class JSDoc：
    ```
    /**
     * A tool loop agent is an agent that runs tools in a loop. In each step,
     * it calls the LLM, and if there are tool calls, it executes the tools
     * and calls the LLM again in a new step with the tool results.
     *
     * The loop continues until:
     * - A finish reasoning other than tool-calls is returned, or
     * - A tool that is invoked does not have an execute function, or
     * - A tool call needs approval via `toolApproval` or tool-level `needsApproval`, or
     * - A stop condition is met (default stop condition is isStepCount(20))
     */
    ```
  - `export class ToolLoopAgent<...> implements Agent { readonly version = 'agent-v1'; ... }`
  - Constructor 存储 `settings` 与 `onEnd`；getters `id` / `tools`。
  - `prepareCall`：若设置 `callOptionsSchema` 则校验；剥离 callbacks；`baseCallArgs = { ...settingsWithoutCallbacks, stopWhen: settings.stopWhen ?? createDefaultStopCondition(20), ...options }`；`await this.settings.prepareCall?.(...) ?? baseCallArgs`；解构 `instructions, allowSystemInMessages, messages, prompt, runtimeContext`；装配 `promptArgs` 并传 `runtimeContext`；`agentHeaders` 使用 `withUserAgentSuffix(..., 'ai-sdk-agent/tool-loop')`。
  - `generate` / `stream` 调用 `this.prepareCall`，然后以回调合并及 headers 调用 `generateText` / `streamText`。

#### G-4 ~ G-7（首次调用，结果在上下文压缩中省略）
- 工具：`FetchURL`；日期：2026-12-21
- URL（均为 commit-pinned raw）：
  1. `https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`
  2. `https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/prompt/prompt.ts`
  3. `https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/types/language-model.ts`
  4. `https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
- 工具结果：调用已发起，但原始返回内容在上下文压缩中被省略，未能保留。随后已按相同 URL 重新 Fetch 成功，原文见 G-22 ~ G-25。

#### G-8（成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/agent/tool-loop-agent-settings.ts`
- 工具结果：成功；官方 TS 源码；永久链接：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/agent/tool-loop-agent-settings.ts`
- 关键原文：
  - imports 含 `ActiveTools`（`../generate-text/active-tools`）、`PrepareStepFunction`（`../generate-text/prepare-step`）、`Instructions, Prompt`（`../prompt/prompt`）、`ToolChoice`（`../types/language-model`）、`Output`、`ToolSet` 等。
  - JSDoc/选项声明：
    - `instructions?: Instructions;` — "The instructions for the agent. It can be a string, or, if you need to pass additional provider options (e.g. for caching), a `SystemModelMessage`."
    - `allowSystemInMessages?: boolean;` — 默认 false；"When disabled, system messages must be provided through the `instructions` option."
    - `toolChoice?: ToolChoice<NoInfer<TOOLS>>;` — "The tool choice strategy. Default: 'auto'."
    - `stopWhen?: Arrayable<StopCondition<...>>;` — 默认 `isStepCount(20)`。
    - `activeTools?: ActiveTools<NoInfer<TOOLS>>;` — "Limits the tools that are available for the model to call without changing the tool call and result types in the result."
    - `toolOrder?: ToolOrder<NoInfer<TOOLS>>;` — partial list；未列出的按字母序追加；可改善 provider caching。
    - `toolCallConcurrency?: number;` — 默认全部并发；设为 1 串行。
    - `output?: OUTPUT;` — structured outputs。
    - `runtimeContext?: RUNTIME_CONTEXT;` — 视为不可变；在 prepareStep 更新。
    - `prepareStep?: PrepareStepFunction<...>;` — "Optional function that you can use to provide different settings for a step."
    - `repairToolCall?: ToolCallRepairFunction<...>;`
    - `experimental_refineToolInput?: ToolInputRefinement<...>;`
  - 另有各类回调与 `prepareCall` 文档（Pick 包含 `instructions`、`activeTools`、`toolOrder` 等）。

#### G-9（失败）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://api.github.com/repos/vercel/ai/contents/packages/ai/src/tool?ref=79c87ff7263c3d067cadb7c569d3c21dd70bb15f`
- 工具结果：失败——返回正文为空（empty response body）。

#### G-10（失败）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://api.github.com/repos/vercel/ai/contents/packages/ai/src/prompt?ref=79c87ff7263c3d067cadb7c569d3c21dd70bb15f`
- 工具结果：失败——`Failed to fetch URL due to network error: ... Failed to extract meaningful content from the page. The page may require JavaScript to render.`

#### G-11（失败）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://api.github.com/repos/vercel/ai/contents/packages/ai/src/generate-text?ref=79c87ff7263c3d067cadb7c569d3c21dd70bb15f`
- 工具结果：失败——同 G-10 的网络/内容提取错误。

#### G-22（重新 Fetch，成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`
- 工具结果：成功；官方 TS 源码；永久链接：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`
- 关键原文：
  - `PrepareStepFunction` JSDoc：
    "Function that you can use to provide different settings for a step. ... @param options.steps - The steps that have been executed so far. @param options.stepNumber - The number of the step that is being executed. @param options.model - The model that is being used. @param options.instructions - The instructions that will be sent to the model for the current step. @param options.initialInstructions - The initial instructions that were passed into generateText or streamText. @param options.messages - The messages that will be sent to the model for the current step. If you return a `messages` override, those messages carry forward to later steps. @param options.initialMessages - ... @param options.responseMessages - The response messages that have been accumulated from previous steps. @param options.experimental_steeringMessages - The steering messages that were added to `messages` for the current step. @param options.runtimeContext - The user-defined runtime context. @returns An object that contains the settings for the step. If you return undefined (or for undefined settings), the settings from the outer level will be used."
  - 参数类型包含：`steps`、`stepNumber`、`model`、`instructions`、`initialInstructions`、`messages`、`initialMessages`、`responseMessages`、`experimental_steeringMessages?`、`toolsContext`、`runtimeContext`、`experimental_sandbox?`。
  - `PrepareStepResult` 注释："The result type returned by a PrepareStepFunction, allowing per-step overrides of model call settings, model, tools, instructions, or messages. Model call setting overrides apply only to the current step. Undefined settings fall back to the outer call settings."
  - 返回字段与注释：
    - `model?: LanguageModel;` — "Optionally override which LanguageModel instance is used for this step."
    - `toolChoice?: ToolChoice<...>;` — "Optionally set which tool the model must call, or provide tool call configuration for this step."
    - `activeTools?: ActiveTools<...>;` — "If provided, only these tools are enabled/available for this step."
    - `toolOrder?: ToolOrder<...>;` — "Optionally override the order in which tools are sent to the provider for this step."
    - `instructions?: Instructions;` — "Optionally override the instructions sent to the model for this step. The override carries forward to later steps."
    - `system?: Instructions;` — `@deprecated Use instructions instead.`
    - `messages?: Array<...>;` — "Optionally override the full set of messages sent to the model for this step. The override carries forward to later steps."
    - `toolsContext?: InferToolSetContext;` — "Changing the toolsContext will affect the toolsContext in this step and all subsequent steps. The toolsContext is passed into tool execution."
    - `runtimeContext?: RUNTIME_CONTEXT;` — "Changing the runtimeContext will affect the runtimeContext in this step and all subsequent steps."
    - `experimental_sandbox?: SandboxSession;` — "Changing the sandbox will affect tool execution in this step only."
    - `providerOptions?: ProviderOptions;` — "Additional provider-specific options for this step. Can be used to pass provider-specific configuration such as container IDs for Anthropic's code execution."
    - 并与 `LanguageModelCallOptions` 相交（`& LanguageModelCallOptions`），整体可为 `undefined`。

#### G-23（重新 Fetch，成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/prompt/prompt.ts`
- 工具结果：成功；官方 TS 源码；永久链接：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/prompt/prompt.ts`
- 关键原文：
  - `Instructions` 类型：
    ```
    /**
     * Instructions to include in the prompt. Can be used with `prompt` or `messages`.
     */
    export type Instructions =
      | string
      | SystemModelMessage
      | Array<SystemModelMessage>;
    ```
  - `Prompt` 类型：
    - `instructions?: Instructions;` — "Instructions to include in the prompt. Can be used with `prompt` or `messages`."
    - `system?: Instructions;` — `@deprecated Use instructions instead.`
    - `allowSystemInMessages?: boolean;` — JSDoc:
      "Whether system messages are allowed in the `prompt` or `messages` fields. When disabled, system messages must be provided through the `instructions` option. @default false"
    - 联合约束：`prompt: string | Array<...>`（此时 `messages?: never`）或 `messages: Array<...>`（此时 `prompt?: never`）；"You can either use `prompt` or `messages` but not both."

#### G-24（重新 Fetch，成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/types/language-model.ts`
- 工具结果：成功；官方 TS 源码；永久链接：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/types/language-model.ts`
- 关键原文：
  - `FinishReason` 文档：`stop` / `length` / `content-filter` / `tool-calls` / `error` / `interrupted` / `other`。
  - `ToolChoice` 类型：
    ```
    /**
     * Tool choice for the generation. It supports the following settings:
     *
     * - `auto` (default): the model can choose whether and which tools to call.
     * - `required`: the model must call a tool. It can choose which tool to call.
     * - `none`: the model must not call tools
     * - `{ type: 'tool', toolName: string (typed) }`: the model must call the specified tool
     */
    export type ToolChoice<TOOLS extends ToolSet> =
      | 'auto'
      | 'none'
      | 'required'
      | { type: 'tool'; toolName: Extract<keyof TOOLS, string> };
    ```

#### G-25（重新 Fetch，成功）
- 工具：`FetchURL`；日期：2026-12-21
- URL：`https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
- 工具结果：成功；官方 TS 源码；永久链接：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
- 关键原文：
  - `BaseTool` 字段：
    - `deferLoading?: boolean;` — "Defer exposing this tool until it is discovered by `toolSearch`. Supports direct calls and local callers that announce tools in conversation messages (code mode with `toolDiscovery: 'conversation'`). Discovered tools become available on the next model step."
    - `inputSchema: FlexibleSchema<INPUT>;` — "The schema of the input that the tool expects. The language model will use this to generate the input. It is also used to validate the output of the language model. You can use descriptions on the schema properties to make the input understandable for the language model."
    - `contextSchema?: FlexibleSchema<CONTEXT>;` — "An optional schema describing the context that the tool expects. The context is passed to execute function as part of the execution options."
    - `metadata?: JSONObject;` — "Unlike providerOptions, this metadata is not sent to the language model..."（动态工具来源等）。
    - `outputSchema?` / `execute` 联合（`ToolOutputProperties`）：`execute` 存在时 `outputSchema?` 可选；无 `execute` 时必须提供 `outputSchema`；"If not provided, the tool will not be executed automatically."
    - `toModelOutput?` — 转换工具结果给模型；未提供时以 JSON object 发送。
  - `BaseFunctionTool` 字段：
    - `description?: string | ((options: { context: NoInfer<CONTEXT>; experimental_sandbox?: SandboxSession }) => string);` — JSDoc:
      "Optional description of what the tool does. Included in the tool definition sent to the language model so it can decide when and how to call the tool. Provide a string for a fixed description, or a function that returns a string from the current `context` (and optional `experimental_sandbox`) when the description should vary per call."
    - `strict?: boolean;` — "Strict mode setting for the tool. Providers that support strict mode will use this setting to determine how the input should be generated. Strict mode will always produce valid inputs, but it might limit what input schemas are supported."
    - `inputExamples?: Array<{ input: NoInfer<INPUT> }>;` — "An optional list of input examples that show the language model what the input should look like."
  - 工具种类：`FunctionTool`、`DynamicTool`（`type: 'dynamic'`，运行时定义、input/output 未知，例如 MCP tools）、`BaseProviderTool` / `ProviderDefinedTool` / `ProviderExecutedTool`（`type: 'provider'`）；`export type Tool<...> = FunctionTool | DynamicTool | ProviderDefinedTool | ProviderExecutedTool;`
  - `export function dynamicTool(tool: Omit<DynamicTool, 'type'>): DynamicTool`。

---

## 二、已核实事实（按主题；结论均附官方 URL / 源码永久链接）

### 2.1 提示词与 system instructions

1. 官方将 prompt 定义为："Prompts are instructions that you give a large language model (LLM) to tell it what to do."
   - 来源：`https://ai-sdk.dev/docs/foundations/prompts`
2. 系统提示词通过 `instructions` 属性设置；官方表述："System prompts are the initial set of instructions given to models that help guide and constrain the models' behaviors and responses. You can set system prompts using the `instructions` property."
   - 来源：`https://ai-sdk.dev/docs/foundations/prompts`
3. 默认拒绝在 `prompt` / `messages` 中放置 system 消息："System messages in `prompt` or `messages` are rejected by default; use the `instructions` property for system instructions, or set `allowSystemInMessages: true`..."；开启 `allowSystemInMessages` 可能带来 prompt injection 风险，官方建议通常仅由可信服务端代码通过 `instructions` 设置系统指令。
   - 来源：`https://ai-sdk.dev/docs/foundations/prompts`
4. 源码类型层面：`Instructions = string | SystemModelMessage | Array<SystemModelMessage>`；`Prompt` 中 `system?: Instructions` 已 deprecated（`Use instructions instead`），`allowSystemInMessages` 默认 false；`prompt` 与 `messages` 二选一，不能同时使用。
   - 源码：`vercel/ai` @ `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`，`packages/ai/src/prompt/prompt.ts`，`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/prompt/prompt.ts`
5. Agent 设置中 `instructions` 可为字符串，或在需要附加 provider options（如 caching）时为 `SystemModelMessage`；`allowSystemInMessages` 关闭时 system messages 必须经 `instructions` 提供。
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/agent/tool-loop-agent-settings.ts`
6. `prepareStep` 可覆盖 `instructions`（以及已弃用别名 `system`），且该覆盖会向后延续："The override carries forward to later steps."；`initialInstructions` 可用于恢复或对比初始 instructions。
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`
   - 文档：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/agents/loop-control`

### 2.2 工具定义（description / inputSchema / execute / strict / 动态描述 / 示例）

1. `inputSchema` 同时被 LLM 使用和用于校验 LLM 工具调用："A Zod schema or a JSON schema that defines the input parameters. The schema is consumed by the LLM, and also used to validate the LLM tool calls."；可用 Zod schema 或 JSON schema（`jsonSchema`）。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
2. `description` 会影响工具何时被选中；可为固定字符串，也可为函数，在每个生成步骤发送工具定义前从上下文解析：
   - 官方文档："An optional description of the tool that can influence when the tool is picked. It can be a string or a function that derives the description from the tool's context and experimental sandbox."
   - `Dynamic Descriptions`："Use a function when the description sent to the model should depend on the current tool context or experimental sandbox, such as a tenant, project, environment, or workspace. The description function is resolved before the tool definition is sent to the model for each generation step... If `prepareStep` updates `toolsContext` ... next step uses those updated values."
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
   - 源码 JSDoc："Included in the tool definition sent to the language model so it can decide when and how to call the tool." `https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
   - 参考页：`description?` "Information about the purpose of the tool including details on how and when it can be used by the model." `https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
3. `execute` 可选："It is optional because you might want to forward tool calls to the client or to a queue instead of executing them in the same process."；若未提供 execute，工具不会自动执行（且未提供 execute 时源码要求提供 `outputSchema`）。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
4. `strict` 可选，默认关闭；支持 strict tool calling 的 provider 只生成符合 `inputSchema` 的调用，但可能限制可支持的 schema："By default, strict mode is disabled. You can enable it per-tool by setting `strict: true`..."
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
5. `inputExamples` 可提供示例输入，帮助模型了解输入结构，尤其在 JSON schema 未充分说明用法或存在可选值时；官方明确："Only the Anthropic providers supports tool input examples natively. Other providers ignore the setting."
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`（`## Input Examples`）、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`
6. `dynamicTool` 用于运行时定义、input/output 类型未知的工具（例如 MCP）；input 为 `unknown`，需运行时验证；`toolCall.dynamic` 标志。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`
7. 官方 Prompt Engineering 的 7 条工具提示词建议（原文见 F-3）：模型选择、工具数量保持少（"e.g. to 5 or less"）、降低参数 schema 复杂度、语义化命名、为 Zod 属性加 `.describe("...")`、用工具 `description` 说明输出及工具间依赖、在提示词中包含 JSON 格式的 tool call 输入/输出示例；总原则是"give the model all information it needs in a clear way."
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`
8. 官方文档将 AI SDK Tools 与 MCP Tools 对比：AI SDK Tools 为 "Prompt Control: Full control over descriptions and schemas"、"Schema Control: You define and optimize for your model"、"Best For: Production applications requiring control and performance"；MCP Tools 为 "Controlled by MCP server owner"、"Best For: Development iteration, user-provided tools"。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling` 末尾对比表
9. `metadata` 字段明确不发送给语言模型：`Unlike providerOptions, this metadata is not sent to the language model. Instead, it is propagated onto the resulting tool call's toolMetadata...`（用于 MCP 等动态工具标识来源）。
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`

### 2.3 结构化输入与结构化输出

1. Structured output 使用 `generateText` / `streamText` 的 `output` 属性，可使用 Zod、Valibot 或 JSON schema；并与 tool calling 在同一请求中组合。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`
2. Output 类型：`Output.text()`、`Output.object({ schema })`、`Output.array({ element, minItems, maxItems })`、`Output.choice({ options })`、`Output.json()`；`Output.choice` 用于从固定字符串选项中选择（classification / fixed-enum answers）。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`
3. 与 tools 结合时，structured output 生成计作一个额外 step，需要在 `stopWhen` 中计入（示例 `stopWhen: isStepCount(5)`）；若最后一步以 `tool-calls` 结束而非 stop，会得到 no-output error。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`、`https://ai-sdk.dev/docs/troubleshooting/tool-calling-with-structured-outputs`（后者仅经 WS-3 搜索摘要确认，标题/URL 见 WS-3）
4. 属性级 `.describe("...")` 可给模型提示属性用途，官方特别推荐用于：澄清含糊属性名、指定期望格式或约定、为复杂嵌套结构提供上下文。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`
   - 同样原则见 `https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`（为 Zod schema 属性加 `.describe`）
5. 可选参数为最大兼容性应使用 `.nullable()` 而不是 `.optional()`；官方指出与严格 schema 校验/OpenAI structured outputs strict mode 相关。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`（`Tool & Structured Data Schemas / Optional Parameters`）
6. `output` 可配置可选 `name` 与 `description`，部分 provider 会通过 tool 或 schema name 用作额外 LLM 引导。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`
7. 官方建议 tool calls 和 object generation 使用 `temperature: 0` 以获取确定、一致结果，尤其当模型需要按指定格式生成结构化数据、以正确参数调用工具或持续遵循严格 schema 时。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`
8. 参数示例层面：`inputExamples` 用于向模型展示输入长什么样；工具 `description` 在输出可能不清晰或工具间存在依赖时说明工具执行的输出。
   - 来源：`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`、`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`

### 2.4 工具选择、工具可用性与任务流

1. `ToolChoice` 四种取值（文档与源码一致）：
   - `auto`（默认）：模型可选择是否调用及调用哪个工具；
   - `required`：模型必须调用工具，可自行选择哪个；
   - `none`：模型不得调用工具；
   - `{ type: 'tool', toolName: string (typed) }`：模型必须调用指定工具。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`（`## Tool Choice`）、`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/types/language-model.ts`
2. 当 `toolChoice: 'none'` 时，AI SDK 阻止本地执行工具，即使模型返回 tool call，也会产生 `ToolChoiceViolationError`；streamText 隐藏 tool parts，且跳过被拒调用的 repair/refinement。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
3. `activeTools` 是由工具名构成的数组，用于在同一工具集合中限制本步对模型可用的工具；默认 `undefined`（全部工具 active）；官方提示语言模型一次只能处理有限数量的工具，可用 `activeTools` 在大工具集下做静态类型同时限制模型可见工具。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`（`## Active Tools`）、`https://ai-sdk.dev/docs/agents/loop-control`
4. 源码 `activeTools` 对应使用 "If provided, only these tools are enabled/available for this step."（`prepare-step.ts`）；`tool-loop-agent-settings.ts` 中为 "Limits the tools that are available for the model to call without changing the tool call and result types in the result."
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`、`.../packages/ai/src/agent/tool-loop-agent-settings.ts`
5. `toolOrder` 仅控制发送给 provider 的工具顺序（影响缓存前缀复用），不强制调用工具；与 `activeTools` 同用时先由 `activeTools` 过滤，再由 `toolOrder` 排序。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`（`## Tool Order`）
6. `stopWhen` 多步调用：
   - 设置后模型生成 tool call 时会触发新的 generation 并传入 tool result，直到无更多 tool call 或满足停止条件；
   - 内置条件：`isStepCount(count)`（`generateText` / `streamText` 默认 `isStepCount(1)`）、`hasToolCall(...toolNames)`、`isLoopFinished()`；
   - 停止条件仅当最后一步包含 tool results 时评估。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`（`## Multi-Step Calls (using stopWhen)`）
7. `prepareStep`：
   - 每步开始前调用，可基于 `stepNumber` / `steps` 覆盖 `model`、调用设置、`messages`、`toolChoice`、`activeTools`、`toolOrder`、`instructions`、`toolsContext`、`runtimeContext`、`experimental_sandbox`、`providerOptions`。
   - 文档给出分阶段 Tool Selection 示例：steps 0–2 `activeTools: ['search'], toolChoice: 'required'`；steps 3–5 `activeTools: ['analyze']`；step 6+ `activeTools: ['summarize'], toolChoice: 'required'`；也可在特定 step 用 `toolChoice: { type: 'tool', toolName: 'search' }` 强制指定工具。
   - 可根据之前的工具调用决定下一步，例如 `steps.flatMap(step => step.toolCalls)` 中若有 `dataAnalysis` 则返回 `toolChoice: { type: 'tool', toolName: 'reportGenerator' }`。
   - 来源：`https://ai-sdk.dev/docs/agents/loop-control`、`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`（`### prepareStep callback`）
   - 源码返回字段注释：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`
8. 强制工具调用的终止信号模式：`toolChoice: 'required'` + 无 `execute` 的 `done` 工具（示例 `inputSchema: z.object({ answer: z.string().describe('The final answer') })`），确保每一步都调用工具，并且只有显式调用 `done` 才停止；结果取 `result.staticToolCalls[0].input.answer`。
   - 来源：`https://ai-sdk.dev/docs/agents/loop-control`（`## Forced Tool Calling`）
9. 循环终止条件（文档 + 源码）：
   - 文档：finish reasoning 不是 tool-calls / 调用的工具没有 `execute` / 工具调用需要 approval / 达到 stop condition；
   - `ToolLoopAgent` 源码类注释："The loop continues until: A finish reasoning other than tool-calls is returned, or A tool that is invoked does not have an execute function, or A tool call needs approval via `toolApproval` or tool-level `needsApproval`, or A stop condition is met (default stop condition is isStepCount(20))"。
   - 默认步数：`ToolLoopAgent` 20；`WorkflowAgent.stream()` 无默认上限、`WorkflowAgent.generate()` 默认 20。
   - 来源：`https://ai-sdk.dev/docs/agents/loop-control`、`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/agent/tool-loop-agent.ts`
10. `ToolLoopAgent` 的 `prepareCall` 在源码中校验 `callOptionsSchema`、剥离回调、以 `stopWhen ?? createDefaultStopCondition(20)` 建立基础参数、允许 `prepareCall` 覆盖并解构 `instructions, allowSystemInMessages, messages, prompt, runtimeContext`，随后调用 `generateText`/`streamText`。
    - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/agent/tool-loop-agent.ts`
11. 多步循环的工作方式官方比喻："if the person does not have the requisite knowledge in their common knowledge (a model's training data), the person may need to look up information (use a tool) before they can provide you with an answer. In the same way, the model may need to call a tool to get the information it needs to answer your question where each generation (tool call or text generation) is a step."
    - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
12. `WorkflowAgent` 与 `ToolLoopAgent` 的差异：`ToolLoopAgent` 完全在内存中运行，进程崩溃会丢失进度；`WorkflowAgent`（`@ai-sdk/workflow`）用于 durable、resumable agents，自动持久化状态、序列化 tool schema、让 tool approval 跨 workflow step suspension 存活；更简单、不需要持久化的场景用 `ToolLoopAgent`。
    - 来源：`https://ai-sdk.dev/docs/agents/workflow-agent`

### 2.5 工具定义的按需加载与工具发现（Tool Search）

1. `toolSearch()` 让模型无需把所有工具定义载入初始上下文即可找到所需工具；用 `deferLoading: true` 注册的工具会在搜索匹配其**名称和描述**后，在**下一个模型步骤**可用。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`（`deferLoading?`）
2. Direct Tool Calling 模式下模型最初只看到 `search` 工具；搜索后匹配的定义被加入 provider 的 tool list，模型直接调用这些工具；这会改变工具定义并可能使缓存 prompt 前缀失效。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`
3. Code Mode 下设置 `toolDiscovery: 'conversation'` 可将发现的定义公布在 user messages 中、保持 provider 可见的 code tool 不变，从而保留 tool-definition cache（实际 prompt-cache 复用取决于 provider）。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`、`https://ai-sdk.dev/docs/ai-sdk-core/code-mode`（经 WS-6 搜索摘要确认，页面未单独 Fetch）
4. 默认每次搜索最多加载 5 个匹配；`maxResults` 可调整；搜索尊重 `activeTools` 与 caller routing；已发现工具在本 generation 剩余步骤保持可用；MCP client tools 也可对 `client.tools()` 返回的工具加 `deferLoading: true`。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`
5. 可传入自定义 `search` 回调做匹配/排序：接收 query 与所有合格 deferred tool 的名称及已解析描述，返回排序后的名称；SDK 会过滤未知名称与重复项并截取前 `maxResults` 个有效结果；被 `activeTools` 或 caller routing 排除的工具仍不可用；发现仍从下一个模型步骤生效。
   - 来源：`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`
6. 源码中 `deferLoading` 的 JSDoc："Defer exposing this tool until it is discovered by `toolSearch`. Supports direct calls and local callers that announce tools in conversation messages (code mode with `toolDiscovery: 'conversation'`). Discovered tools become available on the next model step."
   - 源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`

---

## 三、与调研关注点的官方事实对应（仅事实映射，不形成项目施工方案）

> 本部分把用户列出的关注点映射到上面已核实的官方文档/源码事实；每行只陈述官方材料说了什么，不推导本项目实现方案。

| 关注点 | 对应的官方事实（附 URL） |
| --- | --- |
| 任务动词优先 | 官方 Prompt Engineering 建议 "Use semantically meaningful names for your tools, parameters, parameter properties, etc. The more information you pass to the model, the better it can understand what you want."（`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`）。`ToolChoice` 支持 `required`（必须调用工具）与 `{ type: 'tool', toolName }`（必须调用指定工具）（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/types/language-model.ts`）。`toolChoice: 'required'` + 无 `execute` 的 `done` 工具被官方称为确保 agent 遵循结构化 workflow、并以 `done` 作为终止信号的模式（`https://ai-sdk.dev/docs/agents/loop-control`）。`prepareStep` 可按 `stepNumber` 定义阶段并用 `activeTools` + `toolChoice` 控制每步工具（`https://ai-sdk.dev/docs/agents/loop-control`）。 |
| 配置项名 vs 筛选条件 | 官方建议语义化命名工具、参数、参数属性，并用 `.describe("...")` 给 Zod 属性加提示（`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`）；`inputSchema` 被 LLM 用于生成输入并用于校验（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`）；结构化输出属性 `.describe` 尤其用于 "Clarifying ambiguous property names; Specifying expected formats or conventions; Providing context for complex nested structures"（`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`）；`inputExamples` 可在 schema 未充分说明用法或存在可选值时帮助模型（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`）；`description` 可说明工具输出及工具间依赖（`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`）；`output` 的 `name`/`description` 可被部分 provider 用作额外 LLM 引导（`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`）。 |
| 何时列定义 | 官方建议工具数量保持低（"e.g. to 5 or less"），并指出语言模型一次只能处理有限数量工具、`activeTools` 可限制当步对模型可用的工具（`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`、`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`）；`toolSearch()` 明确用于不把每个工具定义加载进初始上下文：`deferLoading: true` 的工具初始不暴露，搜索按名称和描述匹配后在下一步可用，默认加载最多 5 个匹配（`https://ai-sdk.dev/docs/ai-sdk-core/tool-search`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`）。`description` 可为函数，按 context（tenant、project、environment、workspace 等）在每个 generation step 发送工具定义前解析（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/provider-utils/src/types/tool.ts`）。`prepareStep` 可按阶段切换 `activeTools` 从而改变每一步列给模型的工具集合（`https://ai-sdk.dev/docs/agents/loop-control`、`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts`）。 |
| 何时查知识库 | 官方在解释 multi-step calls 时明确：若缺少回答所需知识（模型的训练数据/常识），模型可能需要先调用工具获取信息再回答（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`）。循环由 `stopWhen`（`isStepCount`、`hasToolCall`、`isLoopFinished`）控制，且停止条件只在最后一步包含 tool results 时评估（同上）；`prepareStep` 的示例用 `steps` 中是否已有某工具调用来决定下一步强制调用报表生成工具（`https://ai-sdk.dev/docs/agents/loop-control`）。若组合 structured output 与 tools，官方提示 structured output 生成计作一个额外 step，需要相应调整 `stopWhen`（`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`、`https://ai-sdk.dev/docs/troubleshooting/tool-calling-with-structured-outputs`）。 |
| 结构化槽位 | `inputSchema`（Zod 或 JSON schema）由 LLM 生成输入并校验；属性可加 `.describe`（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`、`https://ai-sdk.dev/docs/reference/ai-sdk-core/tool`）；可选参数官方推荐 `.nullable()` 而非 `.optional()`（`https://ai-sdk.dev/docs/ai-sdk-core/prompt-engineering`）；`strict: true` 可让支持的 provider 只生成符合 schema 的调用（同上）；`inputExamples` 提供示例输入（`https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`）；结构化输出提供 `Output.object/array/choice/json`，其中 `Output.choice` 适合限定固定枚举/分类答案（`https://ai-sdk.dev/docs/ai-sdk-core/generating-structured-data`）；无 `execute` 的 `done` 工具以 `inputSchema: z.object({ answer: z.string().describe('The final answer') })` 作为结构化终止槽位（`https://ai-sdk.dev/docs/agents/loop-control`）。 |

---

## 四、失败记录与限制

1. **无法访问 / 空响应**
   - `https://raw.githubusercontent.com/vercel/ai/main/packages/ai/src/tool/tool.ts`：`The response body is empty.`（`packages/ai/src/tool/tool.ts` 实际未读到；后续成功定位到 `Tool` 类型源码位于 `packages/provider-utils/src/types/tool.ts`）。
   - `https://api.github.com/repos/vercel/ai/contents/packages/ai/src/tool?ref=79c87ff...`：正文为空。
   - `https://api.github.com/repos/vercel/ai/contents/packages/ai/src/prompt?ref=79c87ff...`：网络错误 / `Failed to extract meaningful content from the page. The page may require JavaScript to render.`
   - `https://api.github.com/repos/vercel/ai/contents/packages/ai/src/generate-text?ref=79c87ff...`：同上。
2. **上下文压缩导致的记录限制**
   - G-4 ~ G-7 四个 commit-pinned raw 文件首次 Fetch 的原始返回在上下文压缩中被省略；之后已按相同 URL 重新 Fetch 成功（G-22 ~ G-25），本报告中的源码原文摘自重新 Fetch 的结果。
   - F-2、F-6、F-7 的超长页面输出已由工具保存到会话工具结果目录（仓外临时目录，未随文档入库；对应条目已注明）；本报告仅摘录其中已确认的片段，未逐行全文收录。F-7 保存文件名后缀在压缩中省略，仅保留前缀。
   - 所有 FetchURL 结果都是工具抽取的页面主文本（不是浏览器渲染原始 DOM）；官方文档页面中引用的某些内部进一步链接（如 Tool Search reference 页、Code Mode 页正文、troubleshooting 页正文、`generateText` / `streamText` 参考页正文、迁移指南正文）未逐一 Fetch，仅在 WebSearch 结果中有官方标题与摘要。
3. **时间与版本**
   - 除第一批调用起点 `2026-12-21T16:01:01+08:00` 外，其余调用只记录日期 2026-12-21，未单独记录精确时刻。
   - 官方文档为调研当日（2026-12-21）ai-sdk.dev 所呈现的页面；页面中出现的模型示例名（如 `gpt-6-astra`、`claude-sonnet-5-5`、`anthropic/claude-sonnet-5.5`）及 AI SDK 6 Beta 公告日期均按官方页面原文/搜索结果原样记录，未做改写。
   - 官方 GitHub 源码以 commit `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（2026-12-11）为基准；`main` 分支 raw 调用（G-3）在调研时对应同一提交。
4. **来源性质区分**
   - 本报告的事实依据为 `ai-sdk.dev/docs/**` 官方文档与 `github.com/vercel/ai` 官方源码 API/raw；WS-4、WS-5 返回的是官方仓库 issue / CHANGELOG 搜索结果，并非官方规范正文，本报告仅将其列为原始调用记录，未用于推导规范事实。
   - 未访问任何二手博客、社区文章或非官方汇总；未修改仓库、未执行 git 提交、未派发 agent。
