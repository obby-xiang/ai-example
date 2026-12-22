# Vercel AI SDK：服务端/客户端工具、useChat 状态与消息/数据同步原始证据

- 调研日期：2026-12-23（Asia/Shanghai）
- 调研范围：仅公开官方文档（`ai-sdk.dev`）与 npm 包元数据；未安装/运行 SDK，未操作浏览器，未修改任何生产代码或测试。
- 目的：回答“前端工具能否直接读 UI 工作区、是否需持续把状态发给后端、后端工具何时适合作为权威共享状态”，并保留可复核的版本、URL、关键原文与无法证明项。
- 实际写入文档：`<WORKTREE>/docs/research/workspace-state-ai-tools-2026-12-23/raw-vercel-ai-sdk.md`
- 调研对象 worktree：`<WORKTREE>`（只读代码与文档；仅新增本调研文档）。

## 1. 版本与证据口径（避免旧版 API 混写）

| 项 | 2026-12-23 实际观测 | 说明 |
|---|---|---|
| `ai` npm 包版本观测 | 本次复核时 `7.1.18`（固定证据 URL：`https://unpkg.com/ai@7.1.18/package.json`）；此前施工观测过 `7.0.29`，均只表示各自观测时点 | 不把无版本 URL 的返回值写成长期“当前最新版”；未查证 `@ai-sdk/react` 独立版本号，具体实现以目标项目锁文件为准 |
| 当前官方文档入口 | `https://ai-sdk.dev/docs/...`（无版本前缀，HTML 渲染页与对应 `.md` 文本页） | 文档正文仍会引用“AI SDK 5.0”迁移说明（例如 `useChat` 在 5.0 改为 transport 架构、不再内置 input state），这不是说当前包版本是 5.0 |
| 旧版本页/旧内容（不采用为当前 API） | `/v4/...`、`/v5/...`、`/v6/...` 路径（搜索结果可见）；`https://ai-sdk.dev/cookbook/next/save-messages-to-database` 抓取到 `useChat({ input, handleInputChange, handleSubmit, initialMessages })`、`toDataStreamResponse()`、`appendResponseMessages`、`experimental_resume`、`sendExtraMessageFields` 等旧 API | 旧 cookbook 页面与当前 `chatbot-message-persistence.md`（`toUIMessageStreamResponse`、`validateUIMessages`、`UIMessage[]`、`sendMessage`、`prepareSendMessagesRequest`）明显不同；**旧页不用于当前 API 结论** |
| 官方站内 **HTML 与 `.md` 不一致**（已观测） | 同一路径 `/docs/reference/ai-sdk-ui/use-chat`：HTML 抓取版显示 `dataPartSchemas`、`throttle`、`experimental_queue`、`experimental_queuedMessages`、无 `addToolResult`；`.md` 抓取版显示 `messageMetadataSchema`、`experimental_throttle`、`addToolResult`（标注 Deprecated）且无 `dataPartSchemas`/`throttle`/`experimental_queue` | 不能把两者选项名混写。本文结论只依赖两版**共同稳定项**（`messages`/`status`/`error`、`sendMessage`、`addToolOutput`、`onToolCall`、`sendAutomaticallyWhen`、`setMessages`、`onData`、`resumeStream`、`transport`/`DefaultChatTransport`、`prepareSendMessagesRequest`、`body`）；对版本敏感选项在引文中分别注明抓取形态。实现前必须以目标版本 `node_modules/ai` 类型定义/锁文件为准 |

## 2. 官方页面清单（URL 与访问日期）

以下均访问于 **2026-12-23**：

1. [Chatbot Tool Usage](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage)（HTML 与 `.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage.md`）
2. [useChat 参考](https://ai-sdk.dev/docs/reference/ai-sdk-ui/use-chat)（HTML 与 `.md`：`https://ai-sdk.dev/docs/reference/ai-sdk-ui/use-chat.md`；两者存在第 1 节所述差异）
3. [Chatbot](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot)（HTML：`https://ai-sdk.dev/docs/ai-sdk-ui/chatbot`）
4. [Chatbot Message Persistence](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-message-persistence)（`.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-message-persistence.md`）
5. [Chatbot Resume Streams](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-resume-streams)（`.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-resume-streams.md`）
6. [Streaming Custom Data](https://ai-sdk.dev/docs/ai-sdk-ui/streaming-data)（HTML 与 `.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/streaming-data.md`）
7. [Message Metadata](https://ai-sdk.dev/docs/ai-sdk-ui/message-metadata)（HTML 与 `.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/message-metadata.md`）
8. [Stream Protocols](https://ai-sdk.dev/docs/ai-sdk-ui/stream-protocol)（HTML 与 `.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/stream-protocol.md`）
9. [Transport](https://ai-sdk.dev/docs/ai-sdk-ui/transport)（`.md`：`https://ai-sdk.dev/docs/ai-sdk-ui/transport.md`）
10. [Tool Calling（Tools and Tool Calling）](https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling)（HTML 抓取；完整抓取文本曾截断，本文仅引用已实际取得的片段）
11. [Tool Invocation Missing Result Error](https://ai-sdk.dev/docs/troubleshooting/tool-invocation-missing-result)（`.md`/HTML 同一路径）
12. [Save Messages to Database（旧 cookbook）](https://ai-sdk.dev/cookbook/next/save-messages-to-database) —— 仅用于记录“旧 API 不采用”的对照证据
13. [ai package.json (unpkg)](https://unpkg.com/ai/package.json) —— 版本证据
14. [AI SDK 文档索引 llms.txt](https://ai-sdk.dev/llms.txt) —— 文档入口说明；站内搜索接口 `https://ai-sdk.dev/api/search-docs?q=...` 本次返回空响应体，未作为依据

> 注：官方文档可能随版本持续变化；本文所有原文摘录均为 2026-12-23 抓取结果。未查阅/未取得的内容不推断为官方契约。

## 3. 原始原文摘录与逐项事实

### 3.1 工具执行模式：服务端工具 / 客户端工具 / 人工交互

来源：[Chatbot Tool Usage](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage)

> "The AI SDK supports three tool execution patterns in this context:
> 1. Automatically executed server-side tools
> 2. Automatically executed client-side tools
> 3. Tools that require user interaction, such as confirmation dialogs"

> "4. All tool calls are forwarded to the client.
> 5. Server-side tools are executed using their `execute` method and their results are forwarded to the client.
> 6. Client-side tools that should be automatically executed are handled with the `onToolCall` callback.
>    You must call `addToolOutput` to provide the tool result.
> 7. Client-side tools that require user interactions can be displayed in the UI.
>    The tool calls and results are available as tool invocation parts in the `parts` property of the last assistant message.
> 8. When the user interaction is done, `addToolOutput` can be used to add the tool result to the chat.
> 9. The chat can be configured to automatically submit when all tool results are available using `sendAutomaticallyWhen`.
>    This triggers another iteration of this flow."

> "The tool calls and tool executions are integrated into the assistant message as typed tool parts.
> A tool part is at first a tool call, and then it becomes a tool result when the tool is executed."

> "For tools that need to run in the browser (updating UI state, accessing browser APIs), use client-side tools instead."

来源：[Tools and Tool Calling](https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling)（已抓取片段）

> "**`execute`**: An optional async function that is called with the inputs from the tool call. It produces a value of type `RESULT` (generic type). It is optional because you might want to forward tool calls to the client or to a queue instead of executing them in the same process."

> "**`toolApproval`** ... The older `needsApproval` property on `tool()` definitions is deprecated."（工具审批改用 `toolApproval`；旧 `needsApproval` 不用于新代码）

来源：[Tool Invocation Missing Result Error](https://ai-sdk.dev/docs/troubleshooting/tool-invocation-missing-result)

> "Each time a tool is invoked, the model expects to receive a result before continuing the conversation. Without a result, the model cannot determine if the tool call succeeded or failed and the conversation state becomes invalid."

> "Whether handling tools on the server or client, each tool call must have a corresponding result before the conversation can continue."

### 3.2 `onToolCall`、`addToolOutput`、`sendAutomaticallyWhen`

来源：[Chatbot Tool Usage](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage)

> "The `onToolCall` callback is used to handle client-side tools that should be automatically executed."

> "You call `addToolOutput` to provide the result (without `await` to avoid potential deadlocks)."

> "Always check `if (toolCall.dynamic)` first in your `onToolCall` handler."

> "The `sendAutomaticallyWhen` option with `lastAssistantMessageIsCompleteWithToolCalls` helper automatically submits when all tool results are available."

> "Tool result submission can be configured using the `sendAutomaticallyWhen` option. You can use the `lastAssistantMessageIsCompleteWithToolCalls` helper to automatically submit when all tool results are available."

> Client-side tool error path：使用 `addToolOutput` 的 `state: 'output-error'` 与 `errorText`（而不是 `output`）。

来源：[useChat 参考 HTML 抓取版](https://ai-sdk.dev/docs/reference/ai-sdk-ui/use-chat)

> `onToolCall?: ({toolCall: ToolCall}) => void | Promise<void>` —— "Optional callback function that is invoked when a tool call is received. You must call addToolOutput to provide the tool result."

> `sendAutomaticallyWhen?: (options: { messages: UIMessage[] }) => boolean | PromiseLike<boolean>` —— "When provided, this function will be called when the stream is finished or a tool call is added to determine if the current messages should be resubmitted. You can use the lastAssistantMessageIsCompleteWithToolCalls helper for common scenarios."

> `addToolOutput` —— "Function to add a tool result to the chat. This will update the chat messages with the tool result. If sendAutomaticallyWhen is configured, it may trigger an automatic submission."

> `addToolApprovalResponse` —— "Function to respond to a tool approval request. The id should match the approval id from the tool call. If sendAutomaticallyWhen is configured, it may trigger an automatic submission."

> 审批完成后："If nothing happens after you approve a tool execution, make sure you either call `sendMessage` manually or configure `sendAutomaticallyWhen` on the `useChat` hook."（`lastAssistantMessageIsCompleteWithApprovalResponses`）

### 3.3 `useChat` 状态与生命周期

来源：[useChat 参考 HTML 抓取版](https://ai-sdk.dev/docs/reference/ai-sdk-ui/use-chat) 与 [Chatbot](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot)

> useChat 概述："It enables the streaming of chat messages from your AI provider, manages the chat state, and updates the UI automatically as new messages are received."

> `messages: UIMessage[]` —— "The current array of chat messages."；`UIMessage` 含 `id`、`role`、`parts`（"Use this for rendering the message in the UI."）、可选 `metadata`。

> `status` —— `'submitted' | 'streaming' | 'ready' | 'error'`；"The current status of the chat: 'ready' (idle), 'submitted' (request sent), 'streaming' (receiving response), or 'error' (request failed)."

> Chatbot 页面状态说明："The `useChat` hook returns a `status`. It has the following possible values:
> - `submitted`: The message has been sent to the API and we're awaiting the start of the response stream.
> - `streaming`: The response is actively streaming in from the API, receiving chunks of data.
> - `ready`: The full response has been received and processed; a new user message can be submitted.
> - `error`: An error occurred during the API request, preventing successful completion."

> `error` —— "The error object if an error occurred."；`clearError` —— "Clears the error state."

> `setMessages` —— "Function to update the messages state locally without triggering an API call. Useful for optimistic updates."

> `sendMessage` —— "Function to send a new message to the chat. This will trigger an API call to generate the assistant response. If a messageId is provided, the message will be replaced (useful for editing). If no message is provided, resubmits the current messages (useful after adding tool outputs)."

> 初始消息：`messages?: UIMessage[]` —— "Initial chat messages to populate the conversation with."；`id?: string` —— chat ID。

> `resumeStream` —— "Function to resume an interrupted streaming response. Useful when a network error occurs during streaming."；`stop` —— "Function to abort the current streaming response from the assistant."；`regenerate` —— 重新生成最后/指定消息。

> 渲染建议（Chatbot）："The UI messages have a new `parts` property that contains the message parts. We recommend rendering the messages using the `parts` property instead of the `content` property. The parts property supports different message types, including text, tool invocation, and tool result..."

> 节流（HTML 版）：`throttle?: number`；"Positive values reduce UI update frequency without delaying stream processing or callbacks, and the latest messages are published before a ready or error status."（`.md` 版此选项名为 `experimental_throttle`；不混用）

### 3.4 请求体、消息历史与状态同步

来源：[Chatbot](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot)

> "By default, the `useChat` hook sends an HTTP POST request to the `/api/chat` endpoint with the message list as the request body. You can customize the request in two ways..."

> `DefaultChatTransport` 选项：`api`（默认 `/api/chat`）、`headers`、`body`（"Extra body object to send with requests."）、`credentials`、`fetch`（可用作请求拦截/测试中间件）。

> 请求级配置：`sendMessage({ text, ... }, { headers, body, metadata })`；"The request-level options are merged with hook-level options, with request-level options taking precedence."；服务端可解构：`const { messages, customKey } = await req.json();`

> Transport 示例（只发最后一条/改请求体）：`prepareSendMessagesRequest: ({ id, messages }) => ({ body: { id, message: messages[messages.length - 1] } })`；对应服务端："Load existing messages and add the new one" 后交给 `streamText`。

来源：[Transport](https://ai-sdk.dev/docs/ai-sdk-ui/transport)

> "By default, `useChat` uses HTTP POST requests to send messages to `/api/chat`"

> `prepareSendMessagesRequest: ({ id, messages, trigger, messageId }) => ({ headers..., body: { messages: messages.slice(-10), trigger, messageId } })` —— 支持只发送最近 N 条、附自定义 body/header。

> Transport 页还列出 `WebSocketChatTransport`、`DirectChatTransport`（进程内直接调用 Agent，无 HTTP）、`WorkflowChatTransport`（自动重连）等可选传输；默认 HTTP 行为不变。

来源：[Chatbot Tool Usage](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage)

> "In the `useChat` pattern, the client sends the full message history to the server each turn. Without additional protection, a modified client could fabricate an approval response. For tools that perform sensitive operations, add `experimental_toolApprovalSecret` to your `streamText` call so the server cryptographically verifies that it issued the approval:"

> "The UI messages are sent back to the model on the next request, so they keep the text that the model's reasoning and answers are based on."

来源：[Chatbot Message Persistence](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-message-persistence)

> "`useChat` sends the chat id and the messages to the backend."

> "The `useChat` message format is different from the `ModelMessage` format. The `useChat` message format is designed for frontend display, and contains additional fields such as `id` and `createdAt`. We recommend storing the messages in the `useChat` message format."

> "By default, message IDs are generated client-side: User message IDs are generated by the `useChat` hook on the client; AI response message IDs are generated by `streamText` on the server. ... for persistence, you need server-side generated IDs to ensure consistency across sessions and prevent ID conflicts when messages are stored and retrieved."

> "Storing messages is done in the `onFinish` callback of the `toUIMessageStreamResponse` function. `onFinish` receives the complete messages including the new AI response as `UIMessage[]`."

> "When loading messages from storage that contain tools, metadata, or custom data parts, validate them using `validateUIMessages` before processing..."

> 只发最后一条：`prepareSendMessagesRequest({ messages, id }) { return { body: { message: messages[messages.length-1], id } }; }`，服务端加载历史并 `validateUIMessages`，再 `convertToModelMessages(validatedMessages)`。

来源：[Chatbot Resume Streams](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-resume-streams)

> "Stream resumption requires persistence for messages and active streams in your application. The AI SDK provides tools to connect to storage, but you need to set up the storage yourself."

> "The AI SDK provides: A `resume` option in `useChat` that automatically reconnects to active streams; Access to the outgoing stream through the `consumeSseStream` callback; Automatic HTTP requests to your resume endpoints. You build: Storage to track which stream belongs to each chat; Redis to store the UIMessage stream; Two API endpoints: POST to create streams, GET to resume them; Integration with `resumable-stream`..."

> "In a resumable stream setup, client-side aborts are treated as disconnects. Closing a tab, refreshing the page, or calling `stop()` only closes the current HTTP connection and should not cancel the underlying generation. To let users stop generation, add a dedicated stop endpoint that persists the partial response, cancels the active work, and clears the active stream."

> "The `activeStreamId` can identify replay state, producer state, or both. If those are separate in your system, store enough information with the chat to cancel the producer that writes to the stream."

来源：[Stream Protocols](https://ai-sdk.dev/docs/ai-sdk-ui/stream-protocol)

> "The data stream protocol uses Server-Sent Events (SSE) format for improved standardization, keep-alive through ping, reconnect capabilities, and better cache handling."

> 前端默认使用 data stream protocol；后端 `streamText` 结果通过 `toUIMessageStream` + `createUIMessageStreamResponse` 返回。

> 流 parts 包含：`start`（可带 `messageId`、`messageMetadata`）、`text-start/delta/end`、`reasoning-*`、`source-*`、`file`、`custom`、`data-*`、`error`、`tool-input-start/delta/available`、`tool-approval-request/response`、`tool-output-available/denied`、`start-step`、`finish-step`、`reset-step`、`finish`、`message-metadata`、`abort`，以 `data: [DONE]` 终止。

### 3.5 Data parts 与 Message metadata

来源：[Streaming Custom Data](https://ai-sdk.dev/docs/ai-sdk-ui/streaming-data)

> "The AI SDK provides several helpers that allows you to stream additional data to the client and attach it to the `UIMessage` parts array: `createUIMessageStream` ... `createUIMessageStreamResponse` ... `pipeUIMessageStreamToResponse` ... The data is streamed as part of the response stream using Server-Sent Events."

> "Regular data parts are added to the message history and appear in `message.parts`"；示例：`writer.write({ type: 'data-weather', id: 'weather-1', data: { ... } })`。

> "Transient parts are sent to the client but not added to the message history. They are only accessible via the `onData` useChat handler."

> "When you write to a data part with the same ID, the client automatically reconciles and updates that part."

> "Data parts are best for streaming dynamic arbitrary data: Added to the message parts array via `message.parts`; Streamed using `createUIMessageStream` and `writer.write()`; Can be reconciled/updated using the same ID; Support transient parts that don't persist; Ideal for: dynamic content, loading states, interactive components."

来源：[Message Metadata](https://ai-sdk.dev/docs/ai-sdk-ui/message-metadata)

> "Message metadata allows you to attach custom information to messages at the message level. This is useful for tracking timestamps, model information, token usage, user context, and other message-level data."

> "Message metadata differs from data parts in that it's attached at the message level rather than being part of the message content. While data parts are ideal for dynamic content that forms part of the message, metadata is perfect for information about the message itself."

> 服务端用 `toUIMessageStream({ messageMetadata: ({ part }) => ... })` 在 `start`/`finish` 等阶段返回 metadata；客户端通过 `message.metadata` 读取。

> "For streaming arbitrary data that changes during generation, consider using data parts instead."

来源：[Stream Protocols](https://ai-sdk.dev/docs/ai-sdk-ui/stream-protocol)

> "Metadata from `start`, `message-metadata`, and `finish` parts is merged into `message.metadata` on the client instead of replacing it. If you pass a `messageMetadataSchema` to `useChat`, the merged metadata is validated against it."

### 3.6 工具执行审批（server-side 工具的审批不是客户端执行）

来源：[Chatbot Tool Usage](https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage)

> "Tool execution approval lets you require user confirmation before a server-side tool runs. Unlike client-side tools that execute in the browser, tools with approval still execute on the server—but only after the user approves."

> "Enable approval with `toolApproval` on `streamText`. The older `needsApproval` property on tools is deprecated."

> "Use tool execution approval when you want to: Confirm sensitive operations (payments, deletions, external API calls); Let users review tool inputs before execution; Add human oversight to automated workflows."

> "For tools that need to run in the browser (updating UI state, accessing browser APIs), use client-side tools instead."

> "For manual approval requests, the reason for requiring approval is available as `part.approval.requestReason`."；`addToolApprovalResponse` 仅用于 manual approvals；自动审批通过流状态呈现。

## 4. 直接回答

### 4.1 前端工具能否直接读 UI 工作区？

**可支持结论（官方文档直接支持）：**

- **能。** 客户端工具（在服务端 `streamText` 中定义但不提供 `execute` 的工具）会被流式转发到浏览器，由 `useChat` 的 `onToolCall` 回调或用户交互 UI 在浏览器执行。官方原文明确将“更新 UI 状态、访问浏览器 API”列为使用客户端工具的场景：
  > "For tools that need to run in the browser (updating UI state, accessing browser APIs), use client-side tools instead."
- 客户端执行结果通过 `addToolOutput` 以工具结果消息的形式写回浏览器侧 `useChat` 的 `messages`（工具 part），然后由 `sendAutomaticallyWhen` 或手动 `sendMessage` 触发下一轮请求；模型侧只拿到客户端提交的工具结果，而不是自动读取浏览器内存。
  > "Client-side tools that should be automatically executed are handled with the `onToolCall` callback. You must call `addToolOutput` to provide the tool result."
  > "The chat can be configured to automatically submit when all tool results are available using `sendAutomaticallyWhen`. This triggers another iteration of this flow."
- 因此，对同页面内的普通 DOM/前端 store/局部 UI 状态，客户端工具处理器可以作为页面 JavaScript 直接读取这些状态并把所需结果放进 `addToolOutput`；这是浏览器内执行带来的通用能力，不需要先由 SDK 把 UI 状态自动同步到服务端。

**无法证明 / 边界（官方文档未覆盖或未承诺）：**

- 官方文档没有“UI 工作区”这一术语，也没有承诺任何具体工作台/iframe/跨源 iframe/多页面工作区可直接访问；能否读取只取决于页面同源与浏览器权限，不是 AI SDK 的契约。
- 官方文档只描述 `onToolCall` 收到的是 `toolCall`（工具名、输入、`toolCallId` 等），没有提供“让服务端工具直接读取客户端 DOM/状态”的 API。
- 客户端工具的 `inputSchema` 只约束模型生成的输入；客户端任意读取的本地状态不会被自动纳入工具结果，必须由应用显式返回。

### 4.2 是否需持续把 UI 状态发给后端？

**可支持结论：完成一次客户端工具调用/让模型继续推理，不需要“持续”推流，但需要在请求时机把工具结果（及必要上下文）作为请求体发送出去。**

- `useChat` 默认在每次发送时把**当前消息列表**作为 HTTP POST 请求体（`/api/chat`）发给后端；每轮模型交互是请求-响应式，不是客户端状态的后台持续同步。
  > "By default, the `useChat` hook sends an HTTP POST request to the `/api/chat` endpoint with the message list as the request body."
  > "In the `useChat` pattern, the client sends the full message history to the server each turn."
- 客户端工具结果必须通过 `addToolOutput` 写回本地消息 part；当 `sendAutomaticallyWhen` 判定所有工具结果就绪（如 `lastAssistantMessageIsCompleteWithToolCalls`）或用户/代码调用 `sendMessage` 时，才触发新的 POST，把包含工具结果的消息历史发给服务端。
  > "If no message is provided, resubmits the current messages (useful after adding tool outputs)."
- 如果需要把额外上下文随请求发给后端，官方提供 `transport` 的 `body`（静态或函数）、`sendMessage` 的 request-level `body`/`metadata`、`DefaultChatTransport` 的 `prepareSendMessagesRequest`（可改请求体，例如只发最后一条或附加字段）；服务端从 `req.json()` 读取。**这是按请求发送，不是持续推送**。
- 服务端→客户端的数据流（tool parts、`data-*` parts、`messageMetadata`）走 SSE `UIMessage` stream；持久 data parts 进入 `message.parts`，transient data parts 仅通过 `onData` 回调、不进入消息历史；`messageMetadata` 按消息级合并到 `message.metadata`。客户端→服务端没有对应的通用“持续 data part 上传”API（见下）。
- 消息持久化/恢复由应用负责：官方 `useChat` 本身管理客户端消息状态（`messages`/`setMessages` 仅本地、不触发 API）；应用在服务端 `onFinish` 保存 `UIMessage[]`，或通过 `messages` 初值/加载接口恢复；断线续传需要应用自己准备 Redis/stream 存储并实现 `resume` 的 GET 端点（`resumable-stream`）。这不是 SDK 自动同步 UI 状态。

**无法证明 / 边界：**

- 官方文档没有“客户端状态持续同步到服务端”的内置机制；未发现 `useChat` 提供从浏览器持续推送任意 UI state 的 data stream 接口（本次查到的 data parts/stream 都是服务端→客户端响应流；客户端→服务端只有 HTTP/WebSocket transport 的请求体）。
- `resume`、`resumeStream` 解决的是**服务端响应流的断线续传**，不是客户端本地 UI 状态同步；`stop()` 在 resumable 场景被视为断连，应用需另设 stop 端点才能真正取消后端工作。
- 若 UI 工作区状态需要跨标签页/跨设备/跨实例一致，文档没有提供自动同步机制；必须由应用把它放进持久化存储或随请求发送，并由服务端按信任边界校验（文档特别提示客户端可伪造审批响应，需 `experimental_toolApprovalSecret` 等保护）。

### 4.3 后端工具何时适合作为权威共享状态？

**可支持结论：**

- **服务端工具 = 在服务端 API route 中通过 `execute` 执行、结果经数据流回传客户端并可参与同一 `streamText` 多步调用。** 来源摘录：
  > "Server-side tools are executed using their `execute` method and their results are forwarded to the client."
  > "With the `stopWhen` setting, you can enable multi-step calls in `generateText` and `streamText`. When `stopWhen` is set and the model generates a tool call, the AI SDK will trigger a new generation passing in the tool result until there are no further tool calls or the stopping condition is met."（[Tools and Tool Calling](https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling)）
- 因此后端工具/服务端状态适合以下场景（基于官方能力边界的工程归纳，**不是官方逐字规定**）：
  1. 状态必须跨用户/跨浏览器/跨服务实例共享或持久保存（服务端数据库/Redis/业务服务是唯一权威），需要事务、权限、审计或一致性校验；
  2. 敏感操作/变更（支付、删除、外部 API）：官方指引把审批放在服务端工具上并执行在服务端；并明确客户端历史可被篡改，敏感场景需服务端校验（`experimental_toolApprovalSecret`），不能信任客户端本地状态作为权威；
  3. 需要服务端多步推理/工具链（`stopWhen`）且所有调用工具都有 `execute`，避免每步都依赖客户端往返；
  4. 需要跨会话恢复/防丢失：服务端是持久事实来源，客户端只提交必要输入/ID/快照；官方消息持久化由应用在服务端 `onFinish` 等保存，并建议 `validateUIMessages` 后再进入模型。
- 后端工具**不必**接管所有 UI 状态：纯局部、临时的 UI 状态（只影响当前页面显示/交互、无需持久化或跨端共享）可由客户端工具直接读取并返回结果；只有需要成为权威共享状态时才放到后端工具/后端存储，避免把整份 UI 工作区每轮“镜像”到后端。

**可支持结论（防止把“权威状态”误设计为无校验同步）：**

- 官方明确 `useChat` 模式每轮由客户端发送完整消息历史，客户端可能被修改；对于需要权威判定的操作，服务端必须自己校验（审批、消息 schema、业务规则）。客户端工具 `addToolOutput` 的结果是客户端提供的数据，不应未经服务端校验就作为权威共享状态。
- 官方建议持久化消息在服务端 `onFinish` 保存，加载时 `validateUIMessages`（可传 `tools`/`dataPartsSchema`/`metadataSchema`）；消息 ID 在持久化场景应由服务端生成，避免跨会话冲突。

## 5. 无法证明项 / 未覆盖项（明确边界）

1. **没有真实 SDK 运行验证**：本文仅抓取官方网页与 npm 元数据，未安装 `ai@7.0.29` 实际运行，也未验证 TypeScript 签名在运行时的具体行为。
2. **官方 HTML 与 `.md` 的 `useChat` 选项差异未裁决**：本文只把两版共同稳定项作为结论依据；`throttle` vs `experimental_throttle`、`dataPartSchemas`、`experimental_queue`、`messageMetadataSchema`、`addToolResult`（Deprecated）的具体目标版本可用性需以实际安装版本的类型/变更日志为准。未查变更日志与 GitHub 源码（避免引入非官方/未核对内容）。
3. **“前端工具直接读 UI 工作区”的实际边界**：文档只说明客户端工具可在浏览器运行、用于更新 UI 状态和访问浏览器 API；没有覆盖跨源 iframe、浏览器扩展、多窗口、Shadow DOM、框架 store 等本项目具体工作区形态；这些需要按普通浏览器安全模型验证。
4. **没有客户端→服务端持续状态同步 API 的证据**：已查页面只给出请求体/transport（HTTP/WebSocket）与工具结果回传；未查到 SDK 提供的通用客户端状态持续推送/订阅接口。未查阅的章节（如未来版本/实验特性）不能推断存在或不存在。
5. **没有多实例/实时协作/冲突合并语义**：文档的 resumable streams 只解决响应流重连，需要应用自行准备 Redis/存储和端点；文档不提供 CRDT、多客户端工作区状态合并或跨实例一致性保证。
6. **没有安全审计或生产部署保证**：`experimental_toolApprovalSecret` 仅为文档提到的敏感工具审批保护；消息校验、身份认证、授权、限流、参数签名等仍需应用实现。文档明确示例“不覆盖 authorization/error handling/其他 real-world considerations”。
7. **非 Next/自定义后端**：Stream Protocols 页面说明可自定义后端（如 Python/FastAPI）实现 data stream protocol（需 `x-vercel-ai-ui-message-stream: v1`），但未证明服务端工具的执行/审批/多步语义在任意后端框架的等价细节；需按协议实现验证。
8. **官方文档正文引用的模型名（如 `anthropic/claude-sonnet-5.5`）仅为示例，不属于本调研的模型/供应商结论。**

## 6. 对本项目“工作区状态 × AI 工具”的直接含义（证据支撑的结论）

1. **UI 工作区由客户端工具读取是可行的**：`onToolCall` 在浏览器执行，官方明确客户端工具适用于“updating UI state, accessing browser APIs”；客户端工具可读取同页面状态，把所需结果通过 `addToolOutput` 填回工具 part，再触发后续请求。
2. **不需要为“让前端工具读状态”而持续把整个工作区发给后端**：只需在工具调用结果/下一次请求时把必要结果或上下文放进消息/请求体；默认 `useChat` 本来就每轮发送 messages，可通过 `prepareSendMessagesRequest` 精简或增加自定义 body 字段。持续推流不是默认/内置行为。
3. **需要权威共享状态时用后端工具/后端存储**：涉及跨实例、跨客户端、持久化、权限/审计/敏感变更的状态，应由服务端工具 `execute` 读写权威存储并返回结果；客户端只发送必要输入/ID/受校验的快照，服务端按 `validateUIMessages`/业务规则校验；审批也要服务端校验（客户端历史可伪造，需 `experimental_toolApprovalSecret` 等）。
4. **恢复与持久化仍是应用责任**：`useChat` 只管理本地消息状态；消息持久化在服务端 `onFinish`（推荐 `UIMessage` 格式、服务端生成 ID、加载时 `validateUIMessages`）；`resume`/Redis stream 仅用于响应流断线续传，不等于工作区状态同步。
5. **前后端职责建议（工程推论）**：如果工作区状态是临时的每页签 UI 态 → 客户端工具直接读，结果作为 tool output 回传；如果工作区状态是共享/持久/权威事实 → 后端工具执行变更并持久化，前端只同步必要视图数据，且不要把“前端每轮镜像全部状态”当作权威同步机制。

## 7. 复核索引（本文引用的关键 URL）

- `https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-tool-usage`（及 `.md`）
- `https://ai-sdk.dev/docs/reference/ai-sdk-ui/use-chat`（HTML 与 `.md`，注意差异）
- `https://ai-sdk.dev/docs/ai-sdk-ui/chatbot`
- `https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-message-persistence`（`.md`）
- `https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-resume-streams`（`.md`）
- `https://ai-sdk.dev/docs/ai-sdk-ui/streaming-data`（HTML 与 `.md`）
- `https://ai-sdk.dev/docs/ai-sdk-ui/message-metadata`（HTML 与 `.md`）
- `https://ai-sdk.dev/docs/ai-sdk-ui/stream-protocol`（HTML 与 `.md`）
- `https://ai-sdk.dev/docs/ai-sdk-ui/transport`（`.md`）
- `https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling`
- `https://ai-sdk.dev/docs/troubleshooting/tool-invocation-missing-result`
- `https://unpkg.com/ai@7.1.18/package.json`（本次复核时的固定版本证据）
- `https://ai-sdk.dev/llms.txt`
- 旧 API 对照（不采用）：`https://ai-sdk.dev/cookbook/next/save-messages-to-database`
