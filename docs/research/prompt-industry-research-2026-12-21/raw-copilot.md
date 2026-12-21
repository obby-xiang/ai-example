# GitHub Copilot 官方 prompt / instructions / agent tools 原始调研

## 0. 范围、日期与证据口径

- 调研日期：**2026-12-21（Asia/Shanghai）**。
- 调研范围：GitHub Copilot 官方文档、Visual Studio Code 官方文档，以及 `microsoft/vscode-copilot-chat` 官方源码中的 prompt engineering、custom instructions / prompt files、agent mode 工具调用、结构化参数与上下文设计。
- 关注事实：任务动词、实体与条件槽位、何时查询定义/知识库、避免过度工具调用。本文只整理官方事实与证据边界，不形成施工方案。
- 实际使用了 `WebSearch` 与 `FetchURL`。原始调用流水见第 1、2 节；事实与原文摘录见第 3～8 节。
- 身份自证输出：`{"agentId":"agent-2026","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-2026","usageModel":"kimi-code/k3.1-pro","usageTime":1797840067645}`。
- 未修改任何仓库、未提交、未派 agent；唯一写入为本报告。

## 1. 原始调用：WebSearch

以下查询均于 2026-12-21 执行。搜索结果的“采用情况”只表示是否用于后文事实，不表示对搜索摘要本身的依赖；采用的页面均另经 `FetchURL` 读取。

| ID | 查询词（原文） | 结果、标题与 URL | 采用情况 |
| --- | --- | --- | --- |
| WS-01 | `site:docs.github.com Copilot prompt engineering chat task specific context examples avoid ambiguity official` | 返回 [Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)、[Prompt engineering for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/prompt-engineering)、[Managing context for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/context-management) | 三页均读取并采用 |
| WS-02 | `site:docs.github.com GitHub Copilot custom instructions prompt files VS Code official` | 返回 [Your first custom instructions](https://docs.github.com/en/copilot/tutorials/customization-library/custom-instructions/your-first-custom-instructions)、[Adding repository custom instructions for GitHub Copilot](https://docs.github.com/copilot/customizing-copilot/adding-repository-custom-instructions-for-github-copilot)、[Prompt files](https://docs.github.com/en/copilot/tutorials/customization-library/prompt-files) | 读取 Prompt files；其余未作为核心证据 |
| WS-03 | `site:code.visualstudio.com/docs/copilot agent mode tools tool calling context official` | **No search results found** | 无结果，改换查询词 |
| WS-04 | `site:github.com/microsoft/vscode-copilot-chat prompt.tsx toolCallingLoop toolsService.ts` | 返回 [toolCallingLoop.ts](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/intents/node/toolCallingLoop.ts) | 后续按固定 commit 读取 |
| WS-05 | `VS Code Copilot agent mode tools documentation tool calls context` | 返回官方 [Set up a context engineering flow in VS Code](https://code.visualstudio.com/docs/agents/guides/context-engineering-guide)、[Understand AI agents](https://code.visualstudio.com/docs/agents/concepts/agents)、[Use tools with agents](https://code.visualstudio.com/docs/agents/run/tools)、[Understand tools in AI agents](https://code.visualstudio.com/docs/agents/concepts/tools)，另有博客、第三方页面和 issue | 只采用四个官方文档页面 |
| WS-06 | `site:code.visualstudio.com/docs/copilot/chat "agent mode" "tools"` | **No search results found** | 无结果 |
| WS-07 | `site:github.com/microsoft/vscode-copilot-chat "src/extension/tools/node" "inputSchema"` | 返回 [readFileTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/tools/node/readFileTool.tsx) | 后续按固定 commit 读取 |
| WS-08 | `site:github.com/microsoft/vscode-copilot-chat "prompt files" "custom instructions"` | **No search results found** | 无结果 |
| WS-09 | `site:docs.github.com/en/copilot "Prompt files for GitHub Copilot" "frontmatter" "agent" "tools"` | 返回 [Adding repository custom instructions for GitHub Copilot in your IDE](https://docs.github.com/en/copilot/how-tos/copilot-in-your-ide/customize-copilot/configure-custom-instructions/add-repository-instructions-in-your-ide) | 读取并采用 |
| WS-10 | `site:code.visualstudio.com/docs "Prompt files" "description" "argument-hint" "tools"` | 返回 [Use prompt files in VS Code](https://code.visualstudio.com/docs/agent-customization/prompt-files) | 读取并采用 |
| WS-11 | `site:docs.github.com/en/copilot/how-tos "prompt files" VS Code` | 返回 [Using GitHub Copilot code review](https://docs.github.com/en/copilot/how-tos/use-copilot-agents/use-code-review)、[Connecting GitHub Copilot CLI to VS Code](https://docs.github.com/en/copilot/how-tos/copilot-cli/use-copilot-cli/connecting-vs-code)、[Adding repository custom instructions for GitHub Copilot in your IDE](https://docs.github.com/en/copilot/how-tos/copilot-in-your-ide/customize-copilot/configure-custom-instructions/add-repository-instructions-in-your-ide) | 采用仓库指令页 |
| WS-12 | `site:code.visualstudio.com/docs/copilot/customization/prompt-files prompt files` | **No search results found** | 无结果；官方现用路径由 WS-10 给出 |
| WS-13 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/prompts "agent" "instructions" "tool"` | 返回 [defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/prompts/node/agent/defaultAgentInstructions.tsx) | 后续按固定 commit 读取 |
| WS-14 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/prompts/node "You are" "tool"` | 返回 [defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/prompts/node/agent/defaultAgentInstructions.tsx) | 同上 |
| WS-15 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/tools/node "inputSchema" "required" "description"` | 返回 [readFileTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/tools/node/readFileTool.tsx) | 同上 |
| WS-16 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/intents/node/toolCallingLoop.ts "ToolCallingLoop" "toolCalls"` | 返回 [toolCallingLoop.ts](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/intents/node/toolCallingLoop.ts) | 同上 |
| WS-17 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src "customInstructions" "copilot-instructions.md"` | 返回 [planAgentProvider.ts](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/agents/vscode-node/planAgentProvider.ts) | 未采用；改读实际 service / prompt 组件 |
| WS-18 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src "promptFiles" ".prompt.md"` | **No search results found** | 无结果 |
| WS-19 | `site:github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/prompts/node/agent/defaultAgentInstructions.tsx "Keep going" "tools"` | 返回 [defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/main/src/extension/prompts/node/agent/defaultAgentInstructions.tsx) | 采用 |
| WS-20 | `site:github.com/microsoft/vscode-copilot-chat "customInstructionsService" "InstructionMessage"` | **No search results found** | 无结果；通过 import 路径定位实际文件 |
| WS-21 | `site:github.com/microsoft/vscode-copilot-chat "argument-hint"` | 返回 [create-hook.prompt.md](https://github.com/microsoft/vscode-copilot-chat/blob/main/assets/prompts/create-hook.prompt.md)、[Custom Agents (.agent.md)](https://github.com/microsoft/vscode-copilot-chat/blob/main/assets/prompts/skills/agent-customization/references/agents.md) 和一个 issue | 采用官方 prompt file 示例；其余未采用 |
| WS-22 | `site:github.com/microsoft/vscode-copilot-chat "PromptsType" "prompt" "instructions"` | **No search results found** | 无结果；直接读取 `promptTypes.ts` |
| WS-23 | `site:github.com/microsoft/vscode-copilot-chat "isPromptFile(variable"` | **No search results found** | 无结果；直接读取 `chatVariablesCollection.ts` |
| WS-24 | `site:github.com/microsoft/vscode-copilot-chat "parseSlashCommand("` | **No search results found** | 无结果；直接读取 `chatVariablesCollection.ts` |

## 2. 原始调用：FetchURL

以下 URL 均于 2026-12-21 实际请求。固定源码 commit 为 `5863f5a7088958050792b5dccbe8b46c6e13eccc`。

| ID | URL | 结果、标题/路径与状态 |
| --- | --- | --- |
| FU-01 | https://docs.github.com/en/copilot/concepts/prompting-and-context/prompt-engineering | **成功**；Prompt engineering for GitHub Copilot；返回正文 |
| FU-02 | https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions | **成功**；Custom instructions for GitHub Copilot；返回正文 |
| FU-03 | https://docs.github.com/en/copilot/tutorials/customization-library/prompt-files | **成功但内容较简略**；Prompt files；返回示例库概览和若干示例卡片，未返回完整 frontmatter 参考 |
| FU-04 | https://code.visualstudio.com/docs/agents/concepts/agents | **成功**；Understand AI agents；返回正文 |
| FU-05 | https://code.visualstudio.com/docs/agents/concepts/tools | **成功**；Understand tools in AI agents；返回正文 |
| FU-06 | https://code.visualstudio.com/docs/agents/run/tools | **成功**；Use tools with agents；返回正文 |
| FU-07 | https://code.visualstudio.com/docs/agents/guides/context-engineering-guide | **成功**；Set up a context engineering flow in VS Code；返回正文 |
| FU-08 | https://code.visualstudio.com/docs/agent-customization/prompt-files | **成功**；Use prompt files in VS Code；返回完整参考 |
| FU-09 | https://code.visualstudio.com/docs/agent-customization/custom-instructions | **成功**；Use custom instructions in VS Code；返回正文 |
| FU-10 | https://docs.github.com/en/copilot/how-tos/copilot-in-your-ide/customize-copilot/configure-custom-instructions/add-repository-instructions-in-your-ide | **成功**；Adding repository custom instructions for GitHub Copilot in your IDE；抽取正文含多个 IDE 页签内容 |
| FU-11 | https://docs.github.com/en/copilot/concepts/prompting-and-context/context-management | **成功**；Managing context for GitHub Copilot；返回正文 |
| FU-12 | https://api.github.com/repos/microsoft/vscode-copilot-chat/commits/main | **成功**；取得 main commit `5863f5a7088958050792b5dccbe8b46c6e13eccc`，message `Add archive notice (#5120)`，committer date `2026-05-20T10:23:37Z` |
| FU-13 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx | **成功**；返回完整源码 |
| FU-14 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/intents/node/toolCallingLoop.ts | **成功**；返回完整源码；工具结果较大，已分页读取关键段 |
| FU-15 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/readFileTool.tsx | **成功**；返回完整源码 |
| FU-16 | https://api.github.com/repos/microsoft/vscode-copilot-chat/contents/src/platform/customInstructions?ref=5863f5a7088958050792b5dccbe8b46c6e13eccc | **失败**；`Failed to extract meaningful content from the page`，提示页面可能需要 JavaScript；未据此推断目录内容 |
| FU-17 | https://api.github.com/repos/microsoft/vscode-copilot-chat/contents/src/extension/prompts/node/panel?ref=5863f5a7088958050792b5dccbe8b46c6e13eccc | **失败**；同类 `Failed to extract meaningful content`；未据此推断目录内容 |
| FU-18 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/platform/customInstructions/common/customInstructionsService.ts | **成功**；返回完整源码 |
| FU-19 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/panel/customInstructions.tsx | **成功**；返回完整源码 |
| FU-20 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/panel/prompt.tsx | **响应体为空**；不作为源码证据，不推断文件是否存在 |
| FU-21 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/intents.ts | **成功**；返回完整源码 |
| FU-22 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/platform/customInstructions/common/promptTypes.ts | **成功**；返回完整源码 |
| FU-23 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/chatVariablesCollection.ts | **成功**；返回完整源码 |
| FU-24 | https://api.github.com/search/code?q=repo%3Amicrosoft%2Fvscode-copilot-chat+argument-hint | **失败**；HTTP `401 Unauthorized`；未获得 code search 结果 |
| FU-25 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/assets/prompts/create-hook.prompt.md | **成功**；返回官方 prompt file 示例 |
| FU-26 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/panel/userQuery.tsx | **响应体为空**；不作为源码证据，不推断文件是否存在 |
| FU-27 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/codebaseTool.tsx | **成功**；返回完整源码 |
| FU-28 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/findTextInFilesTool.tsx | **成功**；返回完整源码 |
| FU-29 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/searchWorkspaceSymbolsTool.tsx | **成功**；返回完整源码 |
| FU-30 | https://raw.githubusercontent.com/microsoft/vscode-copilot-chat/5863f5a7088958050792b5dccbe8b46c6e13eccc/README.md | **成功**；确认仓库已归档并迁往 `microsoft/vscode` |

## 3. 源码版本固定与永久链接

### 3.1 Commit 与归档状态

- Repo：`microsoft/vscode-copilot-chat`。
- 固定 commit：[`5863f5a7088958050792b5dccbe8b46c6e13eccc`](https://github.com/microsoft/vscode-copilot-chat/commit/5863f5a7088958050792b5dccbe8b46c6e13eccc)，标题 `Add archive notice (#5120)`，committer date `2026-05-20T10:23:37Z`。数据来自 [GitHub Commits API](https://api.github.com/repos/microsoft/vscode-copilot-chat/commits/main)。
- 该 commit 的 [README](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/README.md) 原文：

> This project has been moved into the main VS Code repository and this repository is now archived.
>
> Active development continues at:
> https://github.com/microsoft/vscode

因此，下文源码事实是该仓库在上述固定归档 commit 的实现证据；不把它表述为 2026-12-21 仍在该仓库持续开发的现状。[来源](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/README.md)

### 3.2 本报告采用的 repo/path/permalink

| 主题 | repo/path | 固定永久链接 |
| --- | --- | --- |
| Agent 系统提示与工具选择 | `src/extension/prompts/node/agent/defaultAgentInstructions.tsx` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx) |
| 工具循环、schema 映射、结果收集 | `src/extension/intents/node/toolCallingLoop.ts` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/intents/node/toolCallingLoop.ts) |
| Prompt 上下文字段 | `src/extension/prompt/common/intents.ts` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/intents.ts) |
| 指令读取与来源识别 | `src/platform/customInstructions/common/customInstructionsService.ts` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/platform/customInstructions/common/customInstructionsService.ts) |
| 指令注入 prompt | `src/extension/prompts/node/panel/customInstructions.tsx` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/panel/customInstructions.tsx) |
| Prompt / instruction / agent 文件类型 | `src/platform/customInstructions/common/promptTypes.ts` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/platform/customInstructions/common/promptTypes.ts) |
| Prompt file slash 参数解析 | `src/extension/prompt/common/chatVariablesCollection.ts` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/chatVariablesCollection.ts) |
| 官方 prompt file 示例 | `assets/prompts/create-hook.prompt.md` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/assets/prompts/create-hook.prompt.md) |
| Read file 结构化输入 | `src/extension/tools/node/readFileTool.tsx` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/readFileTool.tsx) |
| 语义工作区检索 | `src/extension/tools/node/codebaseTool.tsx` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/codebaseTool.tsx) |
| 精确文本检索与条件槽位 | `src/extension/tools/node/findTextInFilesTool.tsx` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/findTextInFilesTool.tsx) |
| 工作区符号检索 | `src/extension/tools/node/searchWorkspaceSymbolsTool.tsx` | [permalink](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/searchWorkspaceSymbolsTool.tsx) |

## 4. 事实：任务动词、实体与条件槽位

### 4.1 任务目标与约束需要具体化

官方 prompt engineering 文档要求先描述目标，再列具体要求，并避免指代不明的实体：

> When writing a prompt for Copilot, first give Copilot a broad description of the goal or scenario. Then list any specific requirements. Put your most important requirements first.

> Avoid ambiguous terms. For example, don’t ask "what does this do" if "this" could be the current file, the last Copilot response, or a specific code block.

> State rules and requirements directly rather than as meta-instructions. For example, write "Return the result as JSON" instead of "Remember to always return JSON."

同一文档还明确给出输入/输出示例、拆分复杂任务、提供相关上下文和保持历史相关的做法。[Prompt engineering for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/prompt-engineering)

VS Code 将请求意图区分为 **Understand / Plan / Implement**，示例动词分别是 `Explain`、`Propose`、`Add`；同时要求描述目标、约束及成功验证方式：

> Describe your goal, constraints, and how to verify success.

文档还说明，`explain without making changes` 是模型行为指引，但不会自动改变可用工具或权限。[Understand AI agents](https://code.visualstudio.com/docs/agents/concepts/agents)

### 4.2 Prompt file 把任务模板、参数提示和工具范围放在独立 Markdown 中

官方定义：prompt file 是可手动调用的 Markdown 任务模板；custom instructions 则自动应用。`.prompt.md` 的可选 YAML frontmatter 包括 `description`、`name`、`argument-hint`、`agent`、`model`、`tools`，正文承载具体任务指令。[Use prompt files in VS Code](https://code.visualstudio.com/docs/agent-customization/prompt-files)、[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)

官方示例直接把实体参数提示写为：

```yaml
---
name: review-api-security
agent: agent
description: Review a REST API implementation for common security risks
argument-hint: [API folder or file]
---
```

正文还包含缺失参数时询问路径、检查项、输出格式和证据要求。[Use prompt files in VS Code](https://code.visualstudio.com/docs/agent-customization/prompt-files)

固定 commit 的官方 `create-hook.prompt.md` 也实际使用 `name`、`description`、`argument-hint`、`agent`，正文先检查对话、抽取触发事件/动作/上下文，再在需求不清楚时澄清。[源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/assets/prompts/create-hook.prompt.md)

源码层面，`promptTypes.ts` 将 `prompt`、`instructions`、`agent`、`skill` 区分为不同类型，并定义 `.prompt.md`、`.instructions.md`、`.agent.md` 扩展名。[源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/platform/customInstructions/common/promptTypes.ts)

`chatVariablesCollection.ts` 的 `ParsedSlashCommand` 明确包含 `command` 和尾随 `args`；`parseSlashCommand` 将 `/command args...` 匹配到 prompt file，并保留额外参数文本：

```ts
export interface ParsedSlashCommand {
    readonly promptFile: PromptFileSlashCommandId;
    readonly variable: PromptVariable;
    readonly command: string;
    readonly args: string;
}
```

[源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/chatVariablesCollection.ts)

### 4.3 工具参数把实体和条件拆成显式槽位

`readFileV2Description.inputSchema` 是 `type: 'object'`，必填 `filePath`，可选 `offset`、`limit`；`filePath` 描述为绝对路径，后两者用于大文件分段。系统提示同时要求遵守 JSON schema 并包含全部必填属性。[readFileTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/readFileTool.tsx)、[defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx)

精确文本工具的参数类型把查询与限制条件拆开：`query`、`isRegexp`、`includePattern`、`maxResults`、`includeIgnoredFiles`。实现将 `maxResults` 上限设为 200，默认 20，并把 include glob 解析为搜索范围。[findTextInFilesTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/findTextInFilesTool.tsx)

工作区符号工具的输入是单一 `symbolName`，语义 codebase 工具的输入是 `query`，另有内部目录范围 `scopedDirectories`。这些是不同检索语义下的实体/条件表达，而不是共用一个无结构文本槽。[searchWorkspaceSymbolsTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/searchWorkspaceSymbolsTool.tsx)、[codebaseTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/codebaseTool.tsx)

## 5. 事实：custom instructions 的作用域与注入

### 5.1 自动指令与手动 prompt file 的边界

GitHub 官方说明，custom instructions 用于避免反复添加相同上下文；prompt file 则由用户选择何时使用。仓库指令分为 repository-wide、path-specific 和 agent instructions；path-specific 文件可避免把只适用于部分文件的内容塞入全局指令。[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)

官方写作约束是短、独立、广泛适用：

> The instructions you add to your custom instruction file(s) should be short, self-contained statements ...

> Because the instructions are sent with every chat message, they should be broadly applicable to most requests you will make in the context of the repository.

文档还提示不同客户端可能合并指令而没有统一优先级，应避免冲突；指令不保证模型始终遵守。[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)、[Use custom instructions in VS Code](https://code.visualstudio.com/docs/agent-customization/custom-instructions)

### 5.2 链接不等于内容已进入上下文

VS Code 的 context engineering 文档明确：

> Markdown links don't automatically load linked files into the model's context. For a task that needs a supporting document, attach it or ask the agent to read it, then verify inclusion and behavior.

同一文档要求从少量关键上下文开始，避免 context dumping 和过度 agent/tool chain。[Set up a context engineering flow in VS Code](https://code.visualstudio.com/docs/agents/guides/context-engineering-guide)

### 5.3 固定源码中的实际注入方式

`customInstructionsService.ts` 的 `getAgentInstructions()` 在每个 workspace folder 查找 `.github/copilot-instructions.md`；`readInstructionsFromFile` 读取、trim，并保留 `reference`。service 还维护 external instruction / skill 文件识别与扩展 prompt file 缓存。[源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/platform/customInstructions/common/customInstructionsService.ts)

`customInstructions.tsx` 收集 customizations index、instruction file 和 settings 指令，按 URI 与内容去重，将文件内容放进 `<attachment filePath=...>`，外层放入 `<instructions>`；如果引用带 tool references，会先调用 `resolveToolReferencesInPrompt`。多 root 时还会附加 workspaceFolder 属性。[源码](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/panel/customInstructions.tsx)

## 6. 事实：何时做定义/语义/知识检索

### 6.1 概念未知、精确标识符、精确关键词是不同查询条件

固定 commit 的 agent prompt 明确区分：

> Use ... Codebase ... for high level concepts or descriptions of functionality ... if you don't know where to look or the exact strings found in the codebase.

> Prefer ... SearchWorkspaceSymbols ... when you have precise code identifiers to search for.

> Prefer ... FindTextInFiles ... when you have precise keywords to search for.

同一段还说明，如果不清楚问题是否与当前 workspace 有关，应避免 code search 并直接回答；如果问题可用一个工具满足，不要运行额外工具。[defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx)

`codebaseTool.tsx` 证实 codebase 查询走 semantic workspace search，并在不可用时返回 `Semantic workspace search is not currently available`；`searchWorkspaceSymbolsTool.tsx` 直接按 `symbolName` 调 `getWorkspaceSymbols`；`findTextInFilesTool.tsx` 直接按 query / regex / glob 等条件搜索文本。[codebaseTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/codebaseTool.tsx)、[searchWorkspaceSymbolsTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/searchWorkspaceSymbolsTool.tsx)、[findTextInFilesTool.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/tools/node/findTextInFilesTool.tsx)

### 6.2 知识库指令的官方例子是按主题定向，而非每轮必查

GitHub custom instructions 文档给出的 organization instruction 示例是：

> For questions related to security, use the Security Docs Knowledge Base.

该示例证明官方支持用指令表达“特定主题使用特定知识库”的规则；它并不表述为所有请求都必须查询知识库。[Custom instructions for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)

官方资料给出的通用检索依据是任务相关性、现有上下文是否足够、概念/标识符/关键词的明确程度，以及外部知识是否由指令或任务需要指定。本文所读官方来源没有给出“所有业务定义必须先查目录”或“所有任务必须查询内部知识库”的统一规则；业务定义目录与内部 KB 的具体触发条件属于这些官方资料之外的领域规则。[Prompt engineering](https://docs.github.com/en/copilot/concepts/prompting-and-context/prompt-engineering)、[defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx)、[Custom instructions](https://docs.github.com/en/copilot/concepts/prompting-and-context/custom-instructions)

## 7. 事实：agent mode 工具循环与结构化上下文

### 7.1 官方文档中的循环

VS Code 文档将 agent loop 描述为 Request → Context and reasoning → Tool action → Validation → Review；工具输出返回模型，成为下一步上下文。[Understand AI agents](https://code.visualstudio.com/docs/agents/concepts/agents)

工具文档进一步说明，agent 默认根据请求与当前上下文选择工具，用户不必为每一步指定工具；`#` 引用可显式定向到某个可用工具或附加上下文。[Understand tools in AI agents](https://code.visualstudio.com/docs/agents/concepts/tools)、[Use tools with agents](https://code.visualstudio.com/docs/agents/run/tools)

### 7.2 固定源码中的上下文结构

`IBuildPromptContext` 包含 `query`、`history`、`chatVariables`、`tools.toolReferences`、`tools.availableTools`、`toolCallRounds`、`toolCallResults`，以及 request、conversation 等字段。`IToolCall` 的结构为 `name`、`arguments`、`id`。[intents.ts](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompt/common/intents.ts)

`ToolCallingLoop.createPromptContext` 将当前 query、过滤后的 history、累计 toolCallResults / toolCallRounds、chatVariables 和 availableTools 装入上下文。[toolCallingLoop.ts](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/intents/node/toolCallingLoop.ts)

发送模型前，每个 `LanguageModelToolInformation` 被映射为 function 定义：

```ts
{
    name: toolInfo.name,
    description: toolInfo.description,
    parameters: toolInfo.inputSchema,
} satisfies OpenAiFunctionDef;
```

空参数 schema 在请求中被省略。工具结果由 `buildPrompt2` 从 `ToolResultMetadata` 取出并按 `toolCallId` 写入 `toolCallResults`，供后续 prompt 使用。[toolCallingLoop.ts](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/intents/node/toolCallingLoop.ts)

## 8. 事实：避免过度工具调用与上下文膨胀

### 8.1 官方文档的工具范围与成本

VS Code 明确建议只启用与任务相关的能力：

> Limit enabled tools to the capabilities that are relevant to your task. Every enabled tool adds its definition to the prompt, and large tool results consume space in the context window. A focused set helps the agent choose appropriate tools, reduces the chance of unnecessary actions, and keeps prompt definitions stable for prompt caching.

[Understand tools in AI agents](https://code.visualstudio.com/docs/agents/concepts/tools)

GitHub context 文档也明确：system instructions、tool definitions、每次 tool call 及其 result 都占 context window；长文件和大命令输出尤其容易放大上下文。[Managing context for GitHub Copilot](https://docs.github.com/en/copilot/concepts/prompting-and-context/context-management)

### 8.2 固定源码中的直接反过度调用规则

`defaultAgentInstructions.tsx` 包含以下原始规则：

> If the user is requesting a code sample, you can answer it directly without using any tools.

> You don't need to read a file if it's already provided in context.

> Keep your search focused on the developer's request, and don't run extra tools if the developer's request clearly can be satisfied by just one.

> Don't make assumptions about the situation. Gather enough context to address the developer's request without going overboard.

> The tools ... FindTextInFiles ... and ... GetScmChanges are deterministic and comprehensive, so do not repeatedly invoke them with the same arguments.

同时，prompt 偏好读取较大且有意义的片段以减少连续小读取，允许多个独立工具并行，但明确限制某些工具并行；这些是按工具语义设置的约束，不是“所有调用都并行”。[defaultAgentInstructions.tsx](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/src/extension/prompts/node/agent/defaultAgentInstructions.tsx)

### 8.3 减少 round trip 是独立实验能力，不等于取消工具约束

VS Code 文档说明，默认每次工具调用后都会返回语言模型；实验性的 programmatic tool calling 可用受限 JavaScript 串联依赖调用、过滤大结果，再将最终结果返回模型，以减少 round trips 和 context noise。程序内的每次工具调用仍遵循原有审批、权限、hooks 和 sandbox。[Use tools with agents](https://code.visualstudio.com/docs/agents/run/tools)

## 9. 证据边界

- 官方文档是 2026-12-21 实际访问内容；官方源码事实固定在归档 commit `5863f5a...`，版本性质见 [README](https://github.com/microsoft/vscode-copilot-chat/blob/5863f5a7088958050792b5dccbe8b46c6e13eccc/README.md)。
- FU-16、FU-17 的目录 API 页面提取失败，FU-20、FU-26 返回空响应体，FU-24 代码搜索 API 返回 401；这些调用均未形成事实依据，具体 URL 与错误已记录在原始流水中。
- 多次 WebSearch 无结果也已如实记录；未用第三方博客、论坛、issue 或搜索摘要替代官方正文/源码。
- 本报告未运行 Copilot、未构造模型请求、未执行工具循环，结论限于官方文档和固定源码的静态证据。
