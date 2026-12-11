# Vercel AI SDK：消息渲染、持久化与断流/刷新恢复（一手源码 + 官方文档调研）

调研日期：2026-12-11
调研方式：直接读取 `vercel/ai` 仓库指定 commit 的源码与 `content/docs` 官方文档原文，不使用搜索结果摘要、博客或二手解读。

## 1. 调研对象与可复现坐标

| 项 | 值 |
| --- | --- |
| 仓库 | `https://github.com/vercel/ai` |
| 调研 commit | `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（即调研时 `refs/heads/main` 与 `HEAD` 指向的同一 SHA） |
| 源码树浏览 | `https://github.com/vercel/ai/tree/79c87ff7263c3d067cadb7c569d3c21dd70bb15f` |
| 原始文件 | `https://raw.githubusercontent.com/vercel/ai/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/<path>` |
| 版本 | 同仓库 tag 列表末尾为 `ai@7.1.4`（仅确认 tag 名，**未**校验该 tag 是否指向本 SHA，见“局限”） |
| 本地留存 | `<LOCAL_TEMP_DIR>/vercel-ai-79c87ff/`（原始文件副本，用于逐行核对） |

本报告引用的源码文件（路径均为仓库内原始路径，行号对应上述 commit）：

| 文件 | 行数 | 作用 |
| --- | --- | --- |
| `packages/ai/src/ui/chat.ts` | 1564 | 客户端 `Chat` 核心：状态机、发送、resume、断流识别、`onFinish` |
| `packages/ai/src/ui/chat-transport.ts` | 102 | `ChatTransport` 接口（`sendMessages` / `reconnectToStream` / `resumeStreamIsReplay`） |
| `packages/ai/src/ui/http-chat-transport.ts` | 312 | HTTP 实现：POST 发送、GET `/stream` 重连、204 语义 |
| `packages/ai/src/ui/default-chat-transport.ts` | 49 | 默认封装：`resumeStreamIsReplay` 默认 `true` |
| `packages/ai/src/ui/process-ui-message-stream.ts` | 1131 | `UIMessageChunk` → `message.parts` 的流处理与重放重置 |
| `packages/ai/src/ui/ui-messages.ts` | 744 | `UIMessage` / `UIMessagePart` 类型定义 |
| `packages/react/src/use-chat.ts` | 379 | React `useChat`：订阅 `Chat`、暴露快照 |
| `packages/react/src/chat.react.ts` | 194 | `ReactChatState` 实现：唯一的 `#messages` 数组 |
| `content/docs/04-ai-sdk-ui/03-chatbot-resume-streams.mdx` | 435 | 官方《Chatbot Resume Streams》 |
| `content/docs/04-ai-sdk-ui/03-chatbot-message-persistence.mdx` | 658 | 官方《Chatbot Message Persistence》 |
| `content/docs/07-reference/02-ai-sdk-ui/01-use-chat.mdx` | 537 | 官方 `useChat` API 参考 |

官方文档 URL：

- `https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-resume-streams`
- `https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-message-persistence`
- `https://ai-sdk.dev/docs/reference/ai-sdk-ui/use-chat`

---

## 2. 证据与推断分栏

> 约定：**证据**列只写可从上述 commit 的源码/文档原文逐行验证的内容；**推断/边界**列写明这是对证据的解释、适用条件或未验证部分。

### 2.1 客户端权威状态只有一个数组

| 结论 | 证据（文件:行 + 原文） | 推断 / 边界 |
| --- | --- | --- |
| React 端的消息状态是单一 `UI_MESSAGE[]`，由 `ReactChatState` 私有字段持有 | `packages/react/src/chat.react.ts:27-41`：`class ReactChatState ... { #messages: UI_MESSAGE[]; ... constructor(initialMessages: UI_MESSAGE[] = []) { this.#messages = initialMessages; } }` | 无第二份“历史数组”参与渲染 |
| 读取即返回该数组本身 | `chat.react.ts:71-73`：`get messages(): UI_MESSAGE[] { return this.#messages; }` | 调用方拿到的是同一引用，不是合并视图 |
| 追加只发生在数组末尾 | `chat.react.ts:80-83`：`pushMessage = (message) => { this.#messages = this.#messages.concat(message); ... }` | 新消息永远 append，不按时间戳插入 |
| 替换是按**索引**原位替换，并先做深拷贝快照 | `chat.react.ts:90-97`：`replaceMessage = (index, message) => { this.#messages = [...slice(0,index), this.snapshot(message), ...slice(index+1)] }` | 顺序完全由传入 index 决定；框架不重排 |
| `snapshot` 逐 part 浅拷贝 | `chat.react.ts:99-119`：`parts: message.parts.map(part => ({ ...part }))` | 保证不可变更新，不影响顺序 |
| `Chat` 构造时用初始消息播种状态 | `chat.react.ts:169-176`：`constructor({ messages, ...init }) { const state = new ReactChatState(messages); super({ ...init, state }); }` | `useChat({ messages: initialMessages })` 就是这一条路径 |
| `useChat` 返回的 `messages` 来自对 `chat.messages` 的订阅快照 | `packages/react/src/use-chat.ts:170-180`（`readChatSnapshot` 里 `messages: chat.messages`）、`285`、`333` | 渲染用的就是 `Chat.state.messages`，无额外本地消息 state |
| `setMessages` 直接写回 `Chat` | `use-chat.ts:335-345`：`chat.messages = messagesParam` | 前端“改消息”是整体替换该唯一数组 |
| `Chat` 自身也只暴露一个 messages | `packages/ai/src/ui/chat.ts:381-383`：`get messages() { return this.state.messages; }`；`385-387`：`get lastMessage()` | 无 history/snapshot 双源 |

### 2.2 流式 chunk 如何变成 `parts`（保序 + 按 ID 更新）

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| `UIMessage` 的结构是 `{ id, role, parts[] , metadata? }` | `packages/ai/src/ui/ui-messages.ts:53-75`：`id: string; role: 'system'\|'user'\|'assistant'; parts: Array<UIMessagePart<...>>` | `parts` 是唯一的渲染单元序列 |
| `text-start` 新建 part 并 **push 到末尾** | `process-ui-message-stream.ts:489-500`：构造 `{type:'text', text:'', state:'streaming'}`；`state.activeTextParts[chunk.id] = textPart; state.message.parts.push(textPart)` | part 顺序 = chunk 到达顺序 |
| `text-delta` 按 `chunk.id` 取回同一 part 就地追加 | `:502-518`：`const textPart = state.activeTextParts[chunk.id]; textPart.text += chunk.delta` | 无 id 则抛错，不会静默新建 |
| `text-end` 标记 `state:'done'` 并从活动表移除 | `:520-540` | 同一 part 对象，不产生新顺序 |
| reasoning 走完全对称的一套 | `:553-565`（start push）、`:567-583`（delta 累加）、`:585-600`（end） | reasoning 与 text 在 `parts` 中按真实到达顺序交错 |
| 步骤边界是一个显式 part `step-start` | `:972-976`：`state.message.parts.push({ type: 'step-start' })` | 多步（tool 循环）的顺序也编码在 parts 里 |
| tool 调用按 `toolCallId` 在全量 parts 里回查、或限定在本 step 内 | `:180-200`：先从 `getCurrentStepParts()` 找，找不到再从后往前遍历 `parts` | 工具结果可以更新到早前 step 的 part 上 |
| `reset-step` 会从尾部裁掉本 step 的 part | `:984-999`：`state.message.parts.splice(state.message.parts.length - currentStepParts.length, ...)` | 说明顺序语义是“尾部即当前 step” |
| `createStreamingUIMessageState` 在 `lastMessage.role === 'assistant'` 时**复用同一消息对象** | `:56-79`：`const message = lastMessage?.role === 'assistant' ? lastMessage : {...parts: []}`，并 `findLastIndex(part => part.type === 'step-start')` | 提交/重生成是“续写同一个 assistant 消息”，不是新建第二个并行消息 |

### 2.3 发送、重连与 resume 的协议

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 发送时把**当前全部消息**交给 transport | `chat.ts:1355-1364`：`this.transport.sendMessages({ chatId: this.id, messages: this.state.messages, ... })` | 客户端不会只发“增量”，除非应用用 `prepareSendMessagesRequest` 自己裁剪（见 2.5） |
| HTTP 默认 POST JSON，body 含 `id/messages/trigger/messageId` | `http-chat-transport.ts:188-213` | `trigger` 为 `submit-message` / `regenerate-message` |
| 重连默认是 `GET {api}/{encodeURIComponent(chatId)}/stream` | `http-chat-transport.ts:266-270`：`appendPathToUrl(this.api, '/${encodeURIComponent(options.chatId)}/stream')`；`:280-285` 用 `method:'GET'` | 可用 `prepareReconnectToStreamRequest` 改 URL |
| 无活动流返回 `204` → `reconnectToStream` 返回 `null` | `http-chat-transport.ts:287-290`：`if (response.status === 204) return null` | 204 是“没什么可恢复”，不是错误 |
| `Chat` 在 resume 前先探测重连 | `chat.ts:1236`：`this.transport.reconnectToStream({ chatId: this.id, ... })` | — |
| `reconnect == null` 时直接回到 `ready` 并清 resume 状态 | `chat.ts:1254-1258` | 不进入 streaming |
| resume 流的来源与普通发送不同 | `chat.ts:1352-1353`：`if (trigger === 'resume-stream') stream = resumeStream!` | resume 不重新 POST 消息 |
| restore：已有 `resumableStreamState` 就复用它 | `chat.ts:1325-1337` | 这是“同一页面内断线”的路径 |
| 否则新建状态，且仅当存在**未完成 tool part** 时以原 assistant 消息为基底 | `chat.ts:1299-1317`：`resumableResponseMessage = ... parts.some(isToolUIPart && (input-streaming \| input-available&&providerExecuted \| approval-responded)) ? this.state.snapshot(responseMessage) : undefined` | 纯文本/推理的中断不会被“接着写”，而是等重放重建（与官方文档 2.4 一致） |
| resume 时的重置开关 | `chat.ts:1419-1424`：`resetStateOnMessageIdChange: trigger === 'resume-stream'`；`resetStateOnFirstMessageStart: trigger === 'resume-stream' && this.transport.resumeStreamIsReplay` | 两个开关分别处理“换了消息 ID”和“同 ID 全量重放” |
| 重放重置的实现是**整体重建空状态** | `process-ui-message-stream.ts:1001-1022`：`shouldReset = (resetStateOnFirstMessageStart && isFirstMessageStart) \|\| (resetStateOnMessageIdChange && chunk.messageId != null && chunk.messageId !== state.message.id)`，然后 `Object.assign(state, createStreamingUIMessageState({ lastMessage: undefined, messageId: ... }), { finishReason: undefined })` | 重置 = `parts` 清空后按重放 chunk 顺序重新 push，所以顺序由重放流决定 |
| `DefaultChatTransport` 默认 full replay | `default-chat-transport.ts:15-30`：`resumeStreamIsReplay = true` 默认值；注释 `Set to false for endpoints that only continue the interrupted response` | 服务端只发剩余 chunk 时必须显式设 `false` |
| `ChatTransport` 接口对该字段的语义说明 | `chat-transport.ts:16-21`：`Whether reconnecting returns the complete response from its beginning. Complete replays must reset the streaming message state before processing the first start chunk.` | 契约落在 transport 上，不在 UI 层 |

### 2.4 断流识别与“刷新后为什么必须重放”

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 只有 `TypeError` 且消息文本命中特定模式才算 disconnect | `chat.ts:1475-1487`：`fetch` / `network` / `load failed` / `error in input stream` | 其他错误（HTTP 4xx/5xx、解析错误）不算“可恢复断流” |
| disconnect 时把当前 streaming state 存起来供同页 resume | `chat.ts:1489-1490`：`this.resumableStreamState = activeResponse?.state` | 这只存在于内存 |
| 非 disconnect 且未变化则清空 | `chat.ts:1491-1492` | — |
| 非 resume 的新请求会清空 `resumableStreamState` | `chat.ts:1205-1207` | 新 run 不与旧断流混用 |
| 官方明确：页面刷新后内存流状态不存在，只能用 full replay | `03-chatbot-resume-streams.mdx:110-113`：`When a continuation omits the start chunk, the client preserves its interrupted streaming state with either setting. Continuing active text or reasoning parts requires the same chat instance; a page reload does not retain that streaming state, so use a full replay for reloads.` | **这是对“刷新恢复”最关键的一条约束** |
| 默认按 full replay 重置，避免 text/reasoning/step 重复 | 同上 `:95-98` | 若服务端发的是“剩余 chunk”而客户端仍用默认 `true`，会丢掉已渲染内容 |

### 2.5 持久化：官方把“最终消息数组”作为落库单位

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 服务端把历史读出来，**追加新消息**后一起送模型 | `03-chatbot-message-persistence.mdx:172-193`：`const previousMessages = await loadChat(id); const messages = [...previousMessages, message]; ... convertToModelMessages(validatedMessages)` | 顺序 = 数组顺序，无排序逻辑 |
| 落库发生在流结束回调 `onEnd`，保存的是**完整 `messages`** | 同文件 `:195-201`：`toUIMessageStream({ stream: result.stream, originalMessages: messages, onEnd: ({ messages }) => { saveChat({ chatId: id, messages }); } })` | 注意：不是 `onFinish`；官方示例用的是 `toUIMessageStream` 的 `onEnd` |
| 读取时把持久化数组直接作为 `initialMessages` | `:255-262`：`const messages = await loadChat(id); return <Chat id={id} initialMessages={messages} />` | 渲染状态与历史是同一份数据（经 `Chat` 构造播种） |
| 客户端用法是 `useChat({ id, messages: initialMessages })` | `:270-284` | 没有“先渲染快照、再异步合并历史”的两段式 |
| 旧数据要先 `validateUIMessages` 再转换 | `:93-110`、`:176-187` | 校验失败走 `TypeValidationError` 分支（`:216-240`） |
| “只发最后一条消息”是可选优化，且服务端仍会合并历史 | `:532-600` | 客户端裁剪不改变服务端的权威顺序 |
| resume 需要应用自建 `activeStreamId` | `03-chatbot-resume-streams.mdx:154`、`:164-179`、`:299`、`:320`、`:361-405` | 框架不提供存储；`onEnd` 里把 `activeStreamId` 置 `null` |
| GET 端点无活动流返回 204 | 同文件 `:191`、`:208-210`、`:430` | 与 `http-chat-transport.ts:288` 对应 |
| 客户端 abort ≠ 取消后端工作 | `03-chatbot-resume-streams.mdx:291-297`：`that abort is a disconnect signal, not a request to stop generation`、`only closes the current HTTP connection`；`:297` 要求专门 stop endpoint 保存部分响应、取消工作、清记录 | 刷新页面后后端可能仍在写流 |

### 2.6 `onFinish` 的语义

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| `onFinish` 在 `finally` 中调用，正常/中断/错误都会触发 | `chat.ts:1500-1517` | 不只是成功路径 |
| 回调参数含 `message`、`messages`（全部）、`isAbort`、`isDisconnect`、`isError`、`finishReason` | 同上 | `messages` 是 `this.state.messages`，即同一有序数组 |
| 官方 API 文档对 `messages` 的描述 | `01-use-chat.mdx:303-307`：`All messages including the response message` | 与源码一致 |
| 官方 API 文档对 `isDisconnect` 的描述 | `01-use-chat.mdx:314-318`：`True if the server has been disconnected, e.g. because of a network error.` | — |
| `onFinish` 里若想落库，拿到的就是最终顺序 | 推断自 `chat.ts:1512` + 2.5 的 `onEnd` 示例 | 客户端落库与官方服务端 `onEnd` 落库是两条可选路径，官方示例走服务端 |

---

## 3. 六个问题的回答

### Q1. 客户端“当前渲染”的唯一权威状态是什么？

**证据结论：** 是 `Chat.state.messages: UIMessage[]`，React 侧实现为 `ReactChatState.#messages`（`chat.react.ts:30`），`useChat` 通过订阅把 `chat.messages` 的引用放进渲染快照（`use-chat.ts:170-180`、`285`、`313-333`）。

**不存在**框架内置的“history 数组 + run snapshot 数组”双源合并：`pushMessage` 只 append（`chat.react.ts:80`），`replaceMessage` 只按 index 原位替换（`:90`），`snapshot` 只做不可变拷贝（`:99`）。

**边界（推断）：** 这是 React/Vue 的 `Chat` 实现；如果应用自己在 `useChat` 之外维护一份 `messages`（例如另起 state 做乐观渲染），那就是应用层引入的第二源，框架不会帮你合并。

### Q2. 流式 parts 如何保序、如何更新？resume 时怎么处理？

**证据结论：**

1. `parts` 是数组；每个 `*-start` chunk 都会 `push` 一个新 part 到**末尾**（text `:497`、reasoning `:562`、tool `:647-658`、`step-start` `:974`、`data-*` `:1116` 等）。
2. 每个 `*-delta` 按 `chunk.id`（或 `toolCallId`）从活动表/全量 parts 中找回**同一个对象**就地累加（text `:511-517`、reasoning `:577-582`、tool `:692+`）。
3. 因此 **parts 顺序 = chunk 到达顺序**，框架不做排序、不按时间戳重排、不按 id 归并。
4. resume 时若判定为 replay（`resumeStreamIsReplay !== false`），第一个 `start` chunk 触发**整体重建**：`Object.assign(state, createStreamingUIMessageState({ lastMessage: undefined, ... }))`（`:1001-1022`），即 `parts` 清空后按重放流重新 push。
5. 若 `resumeStreamIsReplay: false`，则保留已渲染 `parts`，只把后续 chunk 追加/更新上去（`default-chat-transport.ts:20-28` 注释 + `:1001-1006` 的 `shouldReset` 条件）。

### Q3. 刷新/断流恢复有哪几种形态？边界在哪？

**证据结论（按框架能力归类）：**

| 形态 | 触发 | 数据来源 | 证据 |
| --- | --- | --- | --- |
| A. 全量消息快照 | 页面首次加载 / 刷新 | 应用持久层的 `UIMessage[]` → `initialMessages` | `persistence.mdx:255-284` |
| B. 历史消息 | 同上 | 应用 DB 读取 + `validateUIMessages` 转换 | `persistence.mdx:84`、`:176-187` |
| C. 事件流全量回放 | `resume` 开启，GET `/stream` 返回完整流 | 服务端 replayed stream | `resume.mdx:95-98`、`chat.ts:1422-1424` |
| D. 增量续传 | `resumeStreamIsReplay: false` | 服务端只发剩余 chunk | `resume.mdx:100-108`、`default-chat-transport.ts:20-28` |

**边界：**

- 同页断线（未刷新）可以走 D，因为内存里还有 `resumableStreamState`（`chat.ts:1489-1490`、`1325-1337`）。
- **刷新后内存状态丢失，只能走 A + C**（`resume.mdx:110-113` 明确写出）。
- 无活动流时 GET 返回 204，客户端视为“不可恢复”，直接 `ready`（`http-chat-transport.ts:287-290`、`chat.ts:1254-1258`）。
- 持久化、`activeStreamId`、stop endpoint 全部由应用实现（`resume.mdx:299`、`:361-405`）；框架只提供 transport 与流处理。
- 纯文本/推理的中断不会被“接着写”：只有存在未完成 tool part 时才复用原 assistant 消息（`chat.ts:1299-1317`）。

### Q4. 会不会出现“当前 run 一套 history + 另一套 run snapshot”共同组装画面？

**证据结论：不会。** 框架层面只有一个 `messages` 数组：

- `ReactChatState` 只有一个 `#messages`（`chat.react.ts:30`）；
- 流处理只对“当前 assistant 消息”做 `replaceMessage(index)` 或 `pushMessage`（`chat.ts:1390-1414`）；
- resume 只针对 `resumableResponseMessage` / `resumableStreamState` 这一个消息（`chat.ts:1293-1317`）；
- 没有按 `runId`、`createdAt`、`sequence` 合并两个数组的代码路径。

**例外（推断/边界）：** 如果应用自己维护第二份数组（例如“transcript history”独立 state），并在渲染时 `concat` 两份，那是应用层行为，框架既不知情也不纠正。这正是“双源分叉”的唯一可能来源。

### Q5. 哪些是框架提供，哪些必须应用自建？

| 能力 | 归属 | 证据 |
| --- | --- | --- |
| `Chat` / `useChat` 状态机（`submitted/streaming/ready/error`） | 框架 | `chat.ts:347-375` |
| `UIMessage`/`parts` 类型与 chunk→parts 处理 | 框架 | `ui-messages.ts:53-75`、`process-ui-message-stream.ts` 全文 |
| `sendMessages`（POST 全量 messages） | 框架 | `chat.ts:1355-1364`、`http-chat-transport.ts:158-230` |
| `reconnectToStream`（GET `/stream`，204→null） | 框架 | `http-chat-transport.ts:232-307` |
| replay vs 增量（`resumeStreamIsReplay`） | 框架（可配） | `default-chat-transport.ts:15-30` |
| 断流识别（`TypeError` 白名单） | 框架 | `chat.ts:1475-1487` |
| `onFinish` 回调（含 `isDisconnect`） | 框架 | `chat.ts:1500-1517` |
| 消息持久化（DB/Redis/文件） | **应用** | `persistence.mdx:78-90`（`loadChat` 是应用实现） |
| `activeStreamId` 记录与清理 | **应用** | `resume.mdx:154`、`:179`、`:243`、`:299` |
| resume GET endpoint + `resumeExistingStream` | **应用** | `resume.mdx:191-218` |
| stop endpoint（取消后端工作） | **应用** | `resume.mdx:361-405` |
| 历史加载与 `validateUIMessages` | **应用**（SDK 提供校验函数） | `persistence.mdx:93-110` |
| 鉴权、租户隔离、业务卡状态 | **应用** | 官方文档未涉及 |

### Q6. 对“DONE UI snapshot 顺序正确、但 transcript history 当前 run 顺序错误并影响刷新”的启示

**证据支撑的部分：**

1. 框架的渲染顺序**只**由 `parts` 数组顺序决定（Q2）。因此“UI snapshot 顺序正确”说明当时那份 `parts` 顺序是对的。
2. 框架持久化/恢复时**不会重排**：`saveChat({ messages })` 原样存（`persistence.mdx:199-201`），`loadChat` 原样取（`:84`），`initialMessages` 原样播种（`:255-262`）。所以刷新后画面 = 落库时的数组顺序。
3. 框架在 resume 时，如果走 full replay，会**清空并按重放流重建** `parts`（`process-ui-message-stream.ts:1001-1022`）。因此重放流的 chunk 顺序会直接决定刷新后的顺序；如果重放内容来自“另一套拼接逻辑”，刷新后就会分叉。

**推断（需在项目内验证）：**

- 若 transcript history 是**第二套拼接**（不复用 UI 的那份 ordered `UIMessage`），则它一旦顺序错误，会出现两类症状：
  - 刷新后 `initialMessages` 顺序错误（因为落库的是第二套）；
  - 下一次请求把错误顺序发给模型（`chat.ts:1355-1364` 发的是 `state.messages`，若应用在 `prepareSendMessagesRequest` 里替换为 transcript，则模型看到的是第二套）。
- 正确做法（推断，非框架强制）：**让 transcript history 直接消费同一份有序 `UIMessage[]`**，不要重新按事件/时间戳拼装；落库与读取都走同一份 `messages`；若必须派生出 transcript 文本，应作为该数组的纯函数投影，而不是独立累积。

---

## 4. 五条核心结论

1. **单一数组是唯一权威。** Vercel AI SDK 的客户端渲染状态就是 `Chat.state.messages: UIMessage[]`（React 侧 `ReactChatState.#messages`），`useChat` 只是订阅它；框架没有任何“历史数组 + 运行快照”的合并机制（`chat.react.ts:30/71/80/90`、`use-chat.ts:170-180`）。
2. **顺序 = parts 数组顺序 = chunk 到达顺序。** 每个 `*-start` 向末尾 push，`*-delta` 按 id 就地累加，框架不排序、不按时间归并（`process-ui-message-stream.ts:489-600`、`:972-976`）。
3. **刷新恢复只能靠“持久化消息 + 全量重放”。** 内存中的 `resumableStreamState` 刷新即失效，官方明确要求 reload 场景使用 full replay（`resume.mdx:110-113`、`chat.ts:1489-1490`、`process-ui-message-stream.ts:1001-1022`）。
4. **持久化与恢复编排属于应用，不属于框架。** 框架只给 `onEnd`/`onFinish` 回调和 transport；`saveChat`、`activeStreamId`、resume GET、stop endpoint 全部要应用自建（`persistence.mdx:195-201`、`resume.mdx:299-405`）。
5. **“两套顺序”只可能来自应用层。** 框架不会合并两个来源；一旦 transcript history 与 UI snapshot 各自拼装，落库/刷新/下一次请求三处都会分叉。修复方向是让两者共享同一份有序 `UIMessage[]`（第 5 条后半为推断）。

---

## 5. 对当前项目的直接建议（区分证据与推断）

| 建议 | 性质 | 依据 |
| --- | --- | --- |
| 以一份有序 `UIMessage`/`parts` 作为唯一权威，UI 与 transcript 都从它投影 | 推断（工程结论） | 由 Q1/Q2/Q4 的证据推出 |
| 落库时机放在终态（`onEnd` 或 `onFinish`），存**完整 messages 数组**而非分片事件 | 证据（官方做法） | `persistence.mdx:195-201` |
| 刷新读取同一份数组，直接作为初始消息，不做二次排序/合并 | 证据（官方做法） | `persistence.mdx:255-284` |
| 若 transcript history 目前是独立拼装，改成消费同一 ordered 数组；这是修复“刷新后顺序错”的关键 | 推断 | Q4 的“唯一例外” |
| 若使用 resume，明确服务端是 full replay 还是增量，并据此设置 `resumeStreamIsReplay` | 证据（契约） | `default-chat-transport.ts:15-30`、`chat-transport.ts:16-21` |
| 用 `isDisconnect` 而非所有错误来触发恢复逻辑 | 证据 | `chat.ts:1475-1487`、`01-use-chat.mdx:314-318` |

---

## 6. 局限与未验证项

1. **仅静态阅读源码与文档**，未运行 SDK 示例、未启动 Next.js demo、未构造真实断流/刷新复现实验。因此“顺序在运行时如何表现”属于源码推演，不是实测。
2. **未校验 tag `ai@7.1.4` 的 commit SHA**；本报告所有行号绑定 `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`，不保证与其他 tag/版本一致。
3. **未覆盖 Vue/Svelte/Solid 适配层**；`use-chat.ts` 与 `chat.react.ts` 是 React 实现，其他框架可能有各自的 state 适配，但 `Chat`/`process-ui-message-stream` 是共享核心。
4. **`resume.mdx:293-299`（客户端 abort ≠ 取消后端）与 `:361-405`（stop endpoint）为文档描述**，未逐行核对其中示例代码是否可编译。
5. **未检查 `packages/ai/src/ui-message-stream/` 中 chunk schema 的全部字段**；本报告只依赖 chunk `type` 与 `id`/`toolCallId` 的分支行为。
6. 报告中的“推断”均已标注；未标注者可在上表“证据”列逐行复核。
