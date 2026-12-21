# 其他业界主流官方资料补充调研（RAW-OTHER）

- 调研日期：2026-12-21（Asia/Shanghai）；环境时间核对：`2026-12-21T16:06:12+08:00`。
- 身份自证：`{"agentId":"agent-2024","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-2024","usageModel":"kimi-code/k3.1-pro","usageTime":1797840068278}`。
- 范围：OpenAI Agents SDK / 官方 function calling 与 prompting 指南、Anthropic 官方 tool use / prompt engineering，以及两家官方 GitHub 源码。优先级资料已覆盖全部主题，因此未再扩展到 LangGraph。
- 来源约束：事实部分只使用官方文档、官方 GitHub。WebSearch 出现的二手文章全部剔除，未 Fetch、未摘录、未作为依据。
- 本文分为“原始调用台账”和“官方事实与原文摘录”两部分；不包含施工方案，不修改任何仓库。

---

## 第一部分：原始调用台账

### 1. WebSearch 调用（均于 2026-12-21 执行）

| ID | 实际查询词 | 工具结果与官方标题 |
|---|---|---|
| WS-01 | `site:openai.github.io/openai-agents-python tools function tools tool descriptions official` | 成功。返回官方 `Tools - OpenAI Agents SDK`（`/tools/`、`/ref/tool/`）、`OpenAI Agents SDK`（`/ref/agent/`）。 |
| WS-02 | `site:platform.openai.com/docs/guides function calling tool descriptions tool choice prompting official` | `No search results found.` |
| WS-03 | `site:platform.openai.com/docs/guides prompt engineering tool use structured inputs retrieval official` | `No search results found.` |
| WS-04 | `site:github.com/openai/openai-agents-python src agents tool.py function_tool` | 成功。返回官方 `openai-agents-python/src/agents/tool.py`、`run_internal/tool_execution.py`、`agent.py`。 |
| WS-05 | `site:openai.github.io/openai-agents-python file search retrieval tool official` | 成功。返回官方 `Agent orchestration`、`Tools`、`Context management`。 |
| WS-06 | `OpenAI official function calling guide tool_choice descriptions parameters` | 返回结果以 arXiv、博客、论坛等二手页面为主，另返回官方 `Tools - OpenAI Agents SDK`；二手结果全部剔除。 |
| WS-07 | `OpenAI official prompt engineering guide function calling tools descriptions` | 返回结果以 arXiv、博客、论坛等二手页面为主，另返回官方 `Tools - OpenAI Agents SDK`；二手结果全部剔除。 |
| WS-08 | `site:docs.anthropic.com/en/docs/agents-and-tools/tool-use implement tool use descriptions input schema official` | 成功。返回官方 `Programmatic tool calling`、`Define tools`、`How tool use works`。 |
| WS-09 | `site:docs.anthropic.com/en/docs/agents-and-tools/tool-use tool choice prompt engineering official` | 成功。返回官方 `Define tools`，摘要含 `tool_choice`。 |
| WS-10 | `site:docs.anthropic.com/en/docs/build-with-claude/prompt-engineering tool use clear ambiguous official` | 成功。返回官方 `Prompting best practices`、`Prompt engineering overview`。 |
| WS-11 | `site:docs.anthropic.com tool use when to use tools retrieval search official Anthropic` | 成功。返回官方 `Tool use with Claude`。 |
| WS-12 | `site:github.com/anthropics/anthropic-sdk-python tool_param.py input_schema description` | 成功。返回官方 `anthropic-sdk-python/tools.md`、`examples/tools.py`；另有 issue 结果，未作为事实来源。 |
| WS-13 | `site:docs.anthropic.com/en/docs/build-with-claude/prompt-engineering "ambiguous" "clarifying"` | `No search results found.` |
| WS-14 | `site:docs.anthropic.com/en/docs/build-with-claude/prompt-engineering "Be clear and direct"` | 成功。返回官方 `Prompting best practices`。 |
| WS-15 | `site:docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use "detailed plain text description"` | 成功。返回官方 `Define tools`，摘要含 description 与 `input_schema`。 |
| WS-16 | `site:docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use "extremely detailed" tool descriptions` | 成功。返回官方 `Define tools`，摘要含 `Provide extremely detailed descriptions`、`input_examples`。 |

### 2. FetchURL 调用（均于 2026-12-21 执行）

| ID | 实际 URL | 工具结果、标题/内容 |
|---|---|---|
| F-01 | https://openai.github.io/openai-agents-python/tools/ | 成功，官方 `Tools - OpenAI Agents SDK`；正文 53,691 字符，完整输出由工具保存，读取了 hosted tools、tool search、Function tools 等段。 |
| F-02 | https://openai.github.io/openai-agents-python/context/ | 成功，官方 `Context management`；读取 local/LLM context、按需 FunctionTool、retrieval/web search 段。 |
| F-03 | https://platform.openai.com/docs/guides/function-calling | 成功，官方 `Function calling`；读取定义、schema、best practices、tool choice、strict mode 等段。 |
| F-04 | https://platform.openai.com/docs/guides/prompt-engineering | 成功，官方 prompting 页面；读取 message roles、Markdown/XML、RAG/context 等段。 |
| F-05 | https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use | 访问失败/内容不可用：返回地区限制文案 `Unfortunately, Claude is only available in certain regions right now...`，未取得技术正文。 |
| F-06 | https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works | 成功，官方 `How tool use works`；读取 tool-use contract、执行位置、agentic loop、何时使用工具。 |
| F-07 | https://docs.anthropic.com/en/docs/build-with-claude/prompt-engineering/claude-4-best-practices | 成功，官方 `Prompting best practices`；读取 clear/direct、XML、Tool usage、parallel calls 等段。 |
| F-08 | https://docs.anthropic.com/en/docs/build-with-claude/tool-use/overview | 成功，官方 `Tool use with Claude`；读取 auto 触发边界、client/server tools、示例。 |
| F-09 | https://platform.claude.com/docs/en/agents-and-tools/tool-use/implement-tool-use | 成功，官方 `Define tools`；取得 tool 定义、详细描述、命名/合并、`input_examples`、`tool_choice` 正文。 |
| F-10 | https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use.md | 成功，取得 Markdown 原文；front matter 标题 `Define tools`，canonical URL 指向 `https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools`。 |
| F-11 | https://platform.claude.com/docs/en/agents-and-tools/tool-use/implement-tool-use.md | 成功，取得同一 `Define tools` Markdown 原文，与 F-10 canonical 内容一致。 |
| F-12 | https://raw.githubusercontent.com/openai/openai-agents-python/main/src/agents/tool.py | 成功，官方 GitHub 源码 `tool.py`；大文件完整输出由工具保存。后续事实固定到 commit，不依赖浮动的 main。 |
| F-13 | https://raw.githubusercontent.com/openai/openai-agents-python/main/src/agents/function_schema.py | 成功，官方 GitHub 源码 `function_schema.py`。后续事实固定到 commit。 |
| F-14 | https://api.github.com/repos/openai/openai-agents-python/commits?path=src/agents/tool.py&per_page=1 | 失败：`Failed to extract meaningful content from the page...`，未取得 commit JSON。 |
| F-15 | https://api.github.com/repos/openai/openai-agents-python/commits?path=src/agents/function_schema.py&per_page=1 | 失败：同上，未取得 commit JSON。 |
| F-16 | https://raw.githubusercontent.com/anthropics/anthropic-sdk-python/main/src/anthropic/types/tool_param.py | 成功，官方 GitHub 源码 `tool_param.py`。后续事实固定到 commit。 |
| F-17 | https://api.github.com/repos/anthropics/anthropic-sdk-python/commits?path=src/anthropic/types/tool_param.py&per_page=1 | 失败：`Failed to extract meaningful content from the page...`，未取得 commit JSON。 |
| F-18 | https://raw.githubusercontent.com/openai/openai-agents-python/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/function_schema.py | 成功，按固定 commit 取得官方源码。 |
| F-19 | https://raw.githubusercontent.com/openai/openai-agents-python/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/tool.py | 成功，按固定 commit 取得官方源码；读取 `FunctionTool` 字段与 docstring/schema 相关实现。 |
| F-20 | https://raw.githubusercontent.com/anthropics/anthropic-sdk-python/bf66a99f6773d0df1946f966f28df46e65737af8/src/anthropic/types/tool_param.py | 成功，按固定 commit 取得官方源码。 |
| F-21 | https://github.com/openai/openai-agents-python/blob/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/function_schema.py | 成功，GitHub 返回 `Repository: openai/openai-agents-python`、`Path: src/agents/function_schema.py`、`Ref: 035b71df3ba5bef27e36aadda8267bbd39b74ca6` 及源码。 |
| F-22 | https://github.com/anthropics/anthropic-sdk-python/blob/bf66a99f6773d0df1946f966f28df46e65737af8/src/anthropic/types/tool_param.py | 成功，GitHub 返回 `Repository: anthropics/anthropic-sdk-python`、`Path: src/anthropic/types/tool_param.py`、`Ref: bf66a99f6773d0df1946f966f28df46e65737af8` 及源码。 |

### 3. GitHub commit 固定调用

GitHub API 的 F-14/F-15/F-17 未能提取内容，因此使用 GitHub 官方远端读取 main HEAD，再用上述 F-18 至 F-22 按 commit 验证源码。

| ID | 实际命令 | 工具结果 |
|---|---|---|
| G-01 | `git ls-remote https://github.com/openai/openai-agents-python.git refs/heads/main` | `035b71df3ba5bef27e36aadda8267bbd39b74ca6	refs/heads/main` |
| G-02 | `git ls-remote https://github.com/anthropics/anthropic-sdk-python.git refs/heads/main` | `bf66a99f6773d0df1946f966f28df46e65737af8	refs/heads/main` |

---

## 第二部分：官方事实与关键原文摘录

以下“事实”均直接来自上述官方页面或固定 commit 源码；引号内为关键原文。没有加入项目施工建议。

### A. 任务意图如何成为结构化工具输入

#### A-1. OpenAI 将“模型选择调用”与“应用执行”分开，函数输入由 JSON Schema 定义

来源：[OpenAI Function calling](https://platform.openai.com/docs/guides/function-calling)

- 官方流程是：请求携带 tools → 模型返回 tool call → 应用执行 → 工具输出回传 → 模型生成后续回答。原文：`Execute code on the application side with input from the tool call`。
- 函数字段中，`description` 是 `Details on when and how to use the function`，`parameters` 是 `JSON schema defining the function’s input arguments`。
- 官方示例把用户问题 `what is the weather in Paris?` 映射为 `get_weather` 的结构化参数 `location: Paris`；模型不直接执行天气函数。

#### A-2. Anthropic 明确把 tool use 描述为模型与应用之间的结构化契约

来源：[Anthropic How tool use works](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works)

> `Tool use is a contract between your application and the model. You specify what operations are available and what shape their inputs and outputs take; Claude determines when and how to call them. The model never runs anything on its own. It emits a structured request, your code (or Anthropic’s servers) runs the operation, and the result flows back into the conversation.`

- client tool 返回的 `tool_use` 含工具名和 JSON 参数，应用执行后以 `tool_result` 回传。
- 官方直接指出自由文本解析与结构化意图的关系：`if you’re writing a regex to extract a decision from model output, that decision should have been a tool call. Parsing free-form text to recover structured intent is a sign the structure belongs in the schema.`

#### A-3. OpenAI Agents SDK 从 Python 函数签名、类型和 docstring 生成工具输入 schema

来源：[OpenAI Agents SDK Tools](https://openai.github.io/openai-agents-python/tools/)

> `The name of the tool will be the name of the Python function (or you can provide a name)`  
> `Tool description will be taken from the docstring of the function (or you can provide a description)`  
> `The schema for the function inputs is automatically created from the function's arguments`  
> `Descriptions for each input are taken from the docstring of the function, unless disabled`

页面还说明其实现使用 `inspect` 提取签名、`griffe` 解析 docstring、`pydantic` 创建 schema。

### B. 工具选择指导与触发控制

#### B-1. OpenAI 官方把“何时/何时不用”放入 system prompt，并要求名称、参数和输出描述清楚

来源：[OpenAI Function calling — Best practices for defining functions](https://platform.openai.com/docs/guides/function-calling#best-practices-for-defining-functions)

> `Write clear and detailed function names, parameter descriptions, and instructions.`  
> `Explicitly describe the purpose of the function and each parameter (and its format), and what the output represents.`  
> `Use the system prompt to describe when (and when not) to use each function. Generally, tell the model exactly what to do.`

- namespace 用于按领域组织工具，官方举例 `crm`、`billing`、`shipping`，并指出它有助于模型区分不同系统或用途的搜索工具。
- 工具较多时，`tool_search` 可延后加载；官方称 `Keep the number of initially available functions small for higher accuracy`，`fewer than 20` 是 soft suggestion 而非硬限制。
- `tool_choice` 默认是 `auto`，模型自行决定调用零个、一个或多个工具；另有 `required`、指定 function、`allowed_tools`、`none`。来源同上：[Tool choice](https://platform.openai.com/docs/guides/function-calling#tool-choice)。

#### B-2. Anthropic 默认依据用户请求、工具描述和当前上下文决定是否调用

来源：[Anthropic Tool use with Claude — When Claude uses tools](https://docs.anthropic.com/en/docs/build-with-claude/tool-use/overview#when-claude-uses-tools)

> `With the default tool_choice of {"type": "auto"}, Claude determines on each turn whether to call a tool or respond directly. It calls a tool when the request maps to that tool’s described capability and the answer isn’t already in context. It responds directly for stable knowledge, creative tasks, and conversational turns.`

- 官方给出三种 prompt 强度示例：`Use the tools to investigate before responding.`、`Always call a tool first before responding.`、`Use your judgment about whether to call a tool or respond directly.`
- 如需强制而非 prompt 引导，可使用 `tool_choice`；`auto`、`any`、指定 `tool`、`none` 的语义见 [Define tools — Tool choice options](https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools#tool-choice-options)。

#### B-3. Anthropic 将详细 description 视为工具性能的首要因素，并用命名与合并减少选择歧义

来源：[Anthropic Define tools — Best practices for tool definitions](https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools#best-practices-for-tool-definitions)

> `Provide extremely detailed descriptions. This is by far the most important factor in tool performance.`

官方要求描述涵盖：工具做什么、何时用/不用、每个参数的含义及行为影响、限制与不返回的信息；给出的篇幅口径是 `Aim for at least 3–4 sentences for each tool description, more if the tool is complex.`

同一节还明确：

- `Consolidate related operations into fewer tools.` 较少且更聚合的工具可 `reduce selection ambiguity`。
- `Use meaningful namespacing in tool names.` 例如 `github_list_prs`、`slack_send_message`，使工具库增长后选择仍明确。
- 复杂、嵌套或格式敏感输入可用经过 schema 校验的 `input_examples` 展示合法输入。

### C. 检索工具何时调用

#### C-1. OpenAI Agents SDK：数据可在对话中直接提供，也可由 FunctionTool 或 retrieval/web search 按需获取

来源：[OpenAI Agents SDK Context management](https://openai.github.io/openai-agents-python/context/)

- 官方先限定模型可见信息：`When an LLM is called, the only data it can see is from the conversation history.`
- 数据可通过 instructions、Runner input、模型按需调用 FunctionTool，或 retrieval/web search 加入。
- 对检索的原文说明：`These are special tools that are able to fetch relevant data from files or databases (retrieval), or from the web (web search). This is useful for "grounding" the response in relevant contextual data.`

[OpenAI Agents SDK Tools](https://openai.github.io/openai-agents-python/tools/) 进一步区分：`WebSearchTool` 用于 web 搜索，`FileSearchTool` 用于从 OpenAI Vector Stores 检索；tool search 则是在运行时按当前 turn 加载所需工具子集，和数据检索本身是不同能力。

#### C-2. OpenAI prompting 指南把外部/专有数据列为 RAG 上下文的用途

来源：[OpenAI Prompt engineering — Include relevant context information](https://platform.openai.com/docs/guides/prompt-engineering#include-relevant-context-information)

- 官方列出的目的包括：让模型接触训练集之外的专有数据，以及把回答约束在指定资源上。
- 页面明确列出两种实现形式：查询向量数据库并将文本加入 prompt，或使用内置 file search 基于上传文档生成内容。

#### C-3. Anthropic：需要新鲜/外部数据或系统动作时适合工具；训练知识足够时可不调用

来源：[Anthropic How tool use works — When to use tools (and when not to)](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works#when-to-use-tools-and-when-not-to)

适合工具的官方类别包括：

- `Actions with side effects.`
- `Fresh or external data.` 例如当前价格、当天天气、数据库内容。
- `Structured, guaranteed-shape outputs.`
- `Calling into existing systems.`

不适合工具的官方情形包括：模型可凭训练知识回答、一次问答且无副作用、简单回答的调用延迟占比过高。`auto` 模式下“回答已在 context 中则可直接回答”的边界另见 [When Claude uses tools](https://docs.anthropic.com/en/docs/build-with-claude/tool-use/overview#when-claude-uses-tools)。

### D. 避免歧义槽位/参数填写的官方实践

#### D-1. OpenAI：用 enum 和对象结构排除无效状态，用“实习生测试”发现未说明问题

来源：[OpenAI Function calling — Best practices for defining functions](https://platform.openai.com/docs/guides/function-calling#best-practices-for-defining-functions)

> `Use enums and object structure to prevent invalid states. For example, toggle_light(on: bool, off: bool) allows for invalid calls.`  
> `Pass the intern test. Can an intern/human correctly use the function given nothing but what you gave the model? (If not, what questions do they ask you? Add the answers to the prompt.)`

- 已知值不让模型重复填写：`Don’t make the model fill arguments you already know.` 官方例子是代码已经知道 `order_id` 时，不再暴露该参数。
- 对总按固定顺序调用的函数，官方说明可在代码内合并，避免模型协调不必要的槽位。
- strict mode 的官方说明为 `Setting strict to true will ensure function calls reliably adhere to the function schema, instead of being best effort. We recommend always enabling strict mode.`；对象需 `additionalProperties: false`，所有 properties 需进入 required，可空值通过类型中加入 `null` 表达。来源：[Strict mode](https://platform.openai.com/docs/guides/function-calling#strict-mode)。

#### D-2. OpenAI prompting 指南用 developer/user 分工与 XML 边界减少指令和输入混淆

来源：[OpenAI Prompt engineering](https://platform.openai.com/docs/guides/prompt-engineering)

- 官方把 developer message 比作系统规则和业务逻辑，把 user message 比作输入和配置。
- Markdown 标题/列表表达层次，XML tags 用来界定参考资料等内容的起止；instructions 段也可包含 `how the model should call custom functions`。

#### D-3. Anthropic：要求指令清晰，并明确禁止猜测缺失参数

来源：[Anthropic Prompting best practices](https://docs.anthropic.com/en/docs/build-with-claude/prompt-engineering/claude-4-best-practices)

- 清晰性检查：`Show your prompt to a colleague with minimal context on the task and ask them to follow it. If they’d be confused, Claude will be too.`
- XML 可将 `<instructions>`、`<context>`、`<input>` 分开，官方称这能 `parse complex prompts unambiguously`。
- 并行工具调用示例规则的最后一句明确：`Never use placeholders or guess missing parameters in tool calls.` 同段还区分独立调用可并行、依赖前次参数值的调用应顺序执行。
- 对意图不清，官方给出两种不同行为取向的示例，而非同一规则：`default_to_action` 示例倾向于用工具发现缺失细节；`do_not_act_before_instructions` 示例则在歧义时默认提供信息、调研和建议，只有明确请求才修改。二者是可选行为口径，不能当作无条件要求。

#### D-4. Anthropic 工具 schema 与示例共同约束参数形状

来源：[Anthropic Define tools](https://platform.claude.com/docs/en/agents-and-tools/tool-use/define-tools)

- `input_schema` 是 `A JSON Schema object defining the expected parameters for the tool.`
- `input_examples` 展示合法输入，官方要求调用方先按 schema 验证每个示例；复杂输入可借此说明 optional 参数、格式和嵌套结构。
- strict 与强制调用的关系：`To guarantee both a tool call and inputs that match your schema, combine any with strict tool use (strict: true on your tool definitions).` 页面同时列出部分新模型不接受 forced tool use 的可用性限制，不能把该句外推到所有模型。

### E. 官方 GitHub 源码核对（固定 commit）

#### E-1. OpenAI Agents SDK：`function_schema.py`

- Repo：`openai/openai-agents-python`
- Path：`src/agents/function_schema.py`
- Commit：`035b71df3ba5bef27e36aadda8267bbd39b74ca6`
- 永久链接：https://github.com/openai/openai-agents-python/blob/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/function_schema.py
- 固定源码原文：https://raw.githubusercontent.com/openai/openai-agents-python/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/function_schema.py

源码事实：

- `FuncSchema` 含 `name`、`description`、`params_pydantic_model`、`params_json_schema`、`signature` 等字段。
- `strict_json_schema` 默认 `True`，源码注释：`as it increases the likelihood of correct JSON input`。
- `generate_func_documentation` 从 docstring 提取函数 description 和 `param_descriptions`；`_build_function_schema` 同时读取 `Annotated` 字符串元数据，并用 `Field(..., description=field_description)` 构造参数，再经 Pydantic model 生成 JSON schema。

#### E-2. OpenAI Agents SDK：`tool.py`

- Repo：`openai/openai-agents-python`
- Path：`src/agents/tool.py`
- Commit：`035b71df3ba5bef27e36aadda8267bbd39b74ca6`
- 永久链接：https://github.com/openai/openai-agents-python/blob/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/tool.py
- 固定源码原文：https://raw.githubusercontent.com/openai/openai-agents-python/035b71df3ba5bef27e36aadda8267bbd39b74ca6/src/agents/tool.py

源码事实：`FunctionTool` dataclass 直接包含：

- `name: str` — `The name of the tool, as shown to the LLM.`
- `description: str` — `A description of the tool, as shown to the LLM.`
- `params_json_schema: dict[str, Any]` — `The JSON schema for the tool's parameters.`
- `on_invoke_tool` — 接收 context 与参数并执行具体调用的 callback。

这与文档中“名称/描述/schema 展示给模型，应用执行调用”的分工一致。

#### E-3. Anthropic Python SDK：`tool_param.py`

- Repo：`anthropics/anthropic-sdk-python`
- Path：`src/anthropic/types/tool_param.py`
- Commit：`bf66a99f6773d0df1946f966f28df46e65737af8`
- 永久链接：https://github.com/anthropics/anthropic-sdk-python/blob/bf66a99f6773d0df1946f966f28df46e65737af8/src/anthropic/types/tool_param.py
- 固定源码原文：https://raw.githubusercontent.com/anthropics/anthropic-sdk-python/bf66a99f6773d0df1946f966f28df46e65737af8/src/anthropic/types/tool_param.py

源码事实：

- `ToolParam.input_schema` 是 `Required[InputSchema]`，其 docstring 为 `This defines the shape of the input that your tool accepts and that the model will produce.`
- `description` 的源码说明：`Tool descriptions should be as detailed as possible... You can use natural language descriptions to reinforce important aspects of the tool input JSON schema.`
- `strict` 的源码说明：`When true, guarantees schema validation on tool names and inputs`。
- `defer_loading` 表示工具不进入初始 system prompt，而是在 tool search 返回 `tool_reference` 后加载。

---

## 访问失败与证据边界

1. F-05 的旧 Anthropic `docs.anthropic.com/.../implement-tool-use` 返回地区限制，没有将其当作技术文档内容；随后通过官方 `platform.claude.com` 和官方 `.md` 成功取得 `Define tools` 正文。
2. F-14、F-15、F-17 的 GitHub API commit 查询均未能提取内容；没有编造 commit。G-01/G-02 从官方 Git 远端取得 HEAD，F-18 至 F-22 又用固定 commit 的 raw/blob 页面核实 repo、path、ref 和源码。
3. WS-02、WS-03、WS-13 无结果；WS-06、WS-07 出现的二手文章没有采用。所有事实性结论均可回溯到本报告列出的官方 URL。
4. 本报告只记录官方资料及原文，不对当前项目作适配、优先级裁决或施工设计。
