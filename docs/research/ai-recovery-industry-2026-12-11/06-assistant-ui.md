# assistant-ui runtime / messages / history / stream resumption 深入调研

> 取证时间：2026-12-11（Asia/Shanghai）。本文件只做只读调研，未修改任何项目、测试、服务或 git 状态。
> 版本锚点：GitHub `assistant-ui/assistant-ui` main 提交 `14a370f473e6765ca4beba99894ae9915ca6ed1f`（2026-12-05，"feat(python): runs can emit data parts and provider metadata (#11146)"）；`@assistant-ui/react` 0.15.38、依赖 `@assistant-ui/core` ^0.3.38、`assistant-stream` ^0.3.59（`packages/react/package.json`）。文档站为同名 main 的 `*.md` 页面（无独立版本号），与上述提交同一时间窗口。
> 证据标记：**【E】** = 文档/源码直接可见；**【I】** = 基于证据的推断，未运行验证。
> 行号说明：源文件按 GitHub raw 抓取文本计行，因抓取文本首行含代码围栏，正文行号可能有 ±1 偏差；引用时用「约」标注范围。

---

## 0. 一句话结论

assistant-ui 把「消息的唯一渲染源」收敛到 **runtime 内部的 MessageRepository（树 + head）**；外部 store 只是被单向投影进该 repository，并通过 `setMessages` 回写；history adapter 只负责线程打开时 `load` 与消息生命周期上的 `append/update/delete`；流式 part 通过**同一 assistant message id 的累计内容替换**来更新；**刷新/重连只提供客户端机制（resumeRun / onResume / resumable transport），是否可恢复、恢复字节从哪来、TTL、鉴权、幂等与多页签隔离始终由应用/后端负责**。框架抽象不等于后端可靠性。

---

## 1. 版本、来源与取证方式

| 项 | 值 |
|---|---|
| 仓库 | https://github.com/assistant-ui/assistant-ui |
| main 提交 | `14a370f473e6765ca4beba99894ae9915ca6ed1f`（2026-12-05） |
| `@assistant-ui/react` | `0.15.38`（`packages/react/package.json`） |
| 文档 | https://www.assistant-ui.com/docs（`.md` 为 canonical；索引 https://www.assistant-ui.com/llms.txt） |
| 取证方式 | 直接读取文档 `.md` 页面 + 以提交 SHA 读取 GitHub raw 源文件（未 clone 到任何项目目录；调研用临时 clone 已删除） |

核心源码路径（提交 `14a370f`）：

- `packages/core/src/runtimes/external-store/external-store-thread-runtime-core.ts`（约 67 KB）
- `packages/core/src/runtimes/local/local-thread-runtime-core.ts`（约 68 KB）
- `packages/core/src/runtimes/external-store/external-store-adapter.ts`（约 16 KB）
- `packages/core/src/adapters/thread-history.ts`（约 5.6 KB）
- `packages/core/src/runtime/utils/message-repository.ts`（MessageRepository 树实现）
- `packages/core/src/types/message.ts`（ThreadMessage / parts 类型）
- `packages/ai-sdk/src/transport/AssistantChatTransport.ts`（resumable 传输接线）
- `packages/ai-sdk/src/runtime/useChatThread.ts`（挂载后自动 resume 的客户端逻辑）
- `packages/ai-sdk/src/runtime/AISDKChat.ts`（单线程 resource 包装）
- `packages/react-langgraph/src/LangGraphMessageAccumulator.ts`（目录存在；行为以下文 LangGraph 文档为准，未逐行读该文件）

---

## 2. 组件渲染的唯一消息源

**【E】组件不直接读后端或 store，只读 runtime 状态。** 官方 Runtime 文档明确：`Components never call your backend. They read state from the runtime and send it actions such as send, edit, regenerate and cancel.`（https://www.assistant-ui.com/docs/concepts/runtime）。一个 chat 对应一个 runtime，经 `AssistantRuntimeProvider` 注入。

**【E】渲染的数据结构是 runtime 内的 `MessageRepository`。** `packages/core/src/runtime/utils/message-repository.ts` 实现了一棵以 `parentId` 连接的消息树，`headId` 指向当前可见分支：

- `getMessages(headId?)` 从 head 沿 `prev` 回溯出**一条路径**，即「线程 = 树上的一条路径」（`MessageRepository` 类，`getMessages` / `get headId` / `canonicalHeadId`）。
- `addOrUpdateMessage(parentId, message)` 负责新增或就地更新同一 `message.id`，并维护 `children`、`level`、`head`。
- `export()` / `import()` 以 `{ headId, messages: [{ message, parentId }] }` 往返；乐观消息（`metadata.isOptimistic`）不导出。

**【E】`AssistantRuntime` 暴露的也是这层。** `thread.getMessageById(id)` 返回 `MessageRuntime`（状态含 `id/role/content/index/isLast/branchNumber/branchCount` 等），`thread.getState()` 返回 ThreadRuntimeState（https://www.assistant-ui.com/docs/api-reference/runtimes/assistant-runtime 、https://www.assistant-ui.com/docs/api-reference/runtimes/message-runtime）。`MessageRuntime` 只提供 edit/reload/copy/rate/speak/branch 动作，不提供直接改渲染数组的入口。

**【E】消息本体是 role + 有序 parts。** `ThreadMessage` 的 `content` 是 parts 数组；part 类型包括 `text/reasoning/tool-call/source/image/file/data/generative-ui`（`packages/core/src/types/message.ts`；文档 https://www.assistant-ui.com/docs/concepts/messages）。渲染即按顺序为每个 part 选一个组件（`MessagePrimitive.Parts`）。

**【I】** 因此「唯一消息源」在本框架里是**渲染层的单一投影源**（repository），而不是「全系统只有一份持久化数据」；store/后端仍各有一份权威数据，repository 是它们的运行时投影。

---

## 3. 外部 store 如何避免双源

### 3.1 数据流：store → 转换 → repository

**【E】** `ExternalStoreRuntime` 的 adapter 契约是：调用方提供 `messages`（host 格式）+ 可选 `convertMessage(message, index) => ThreadMessageLike`（`external-store-adapter.ts`；文档 https://www.assistant-ui.com/docs/runtimes/custom/external-store）。运行时在 `__internal_setAdapter`（`external-store-thread-runtime-core.ts` 约 528 行起）中：

1. 若 adapter 变化或 `messages` 引用变化，则 `this._converter.convertMessages(store.messages, …)` 把 host 消息转换成 `ThreadMessage`（约 763–803 行）；
2. `dedupeMessagesById` 对重复 id 保留最后一条并告警（约 805–809 行）；
3. `reconcileHostMessages(this.repository, messages, …)` 把转换结果对账进 repository（约 824–830 行）；
4. 之后组件从 repository 读，不从 `store.messages` 读。

**【E】** 反向回写：runtime 的 append/edit/delete/branch 等动作最终调用 `updateMessages(messages)`，其中 `this._store.setMessages?.(...)` 把转换后的消息交还 host store（约 1880–1895 行；`updateMessages` 定义在文件尾部）。也就是说 host store 仍是持久化/业务状态的 owner，runtime 只是它的**受控投影 + 动作执行器**。

### 3.2 双源风险的控制点

**【E】** 官方文档列出避免双源的实践：immutable updates、在异步 handler 里从 store 的当前值构造下一版而不是捕获旧数组、稳定 handler 引用、`useShallow`（https://www.assistant-ui.com/docs/runtimes/custom/external-store 的 Best practices）。文档也明确 `ExternalStoreRuntime does not use a history adapter directly, since you already own the message array. Persist via your store instead.`（https://www.assistant-ui.com/docs/concepts/adapters）。

**【E】** 工具结果 / 分支等写回也走 host handler：`onAddToolResult`、`onEdit`、`onReload`、`setMessages` 分别对应不同 UI 能力；未提供 handler 时对应能力关闭（同一 external-store 文档的 Handler matrix）。`getExternalStoreMessages` / `bindExternalStoreMessage` 提供「从 ThreadMessage 找回 host 原始消息」的反向绑定；文档警告一个 UI message 可能对应多条 host message（join 后）。

**【I】** 因此框架层面不存在「runtime 偷偷维护第二份可持久化消息」：临时投影确实存在（store 数组 + repository），但只有 store 是写入目的地；风险转移为**调用方必须保证 store 更新与 runtime 动作一致**（例如流式 token 必须写回同一 host 消息 id，否则会被当成新消息/分支）。

### 3.3 消息顺序与分支

**【E】** 线性 `messages` 数组默认每条消息的 parent 是前一条；需要分支（regenerate/edit 多版本）时用 `ExportedMessageRepository.fromBranchableArray([{ message, parentId }], { headId })` 传入 `messageRepository`，并用 `setMessages` 处理分支切换（external-store 文档 Branching 节）。`unstable_onBranchChange` 只在显式 switchToBranch 后触发，用于持久化选中的 head。

**【E】** 分页加载更早消息时：`onLoadEarlier` 必须把新页**合并进最新 messages**（不是请求开始时的副本），并给每条消息稳定 `id`；有 `messageRepository` 时发布合并后的完整 repository（external-store 文档 Paging earlier messages 节）。

---

## 4. History adapter：何时加载、何时保存

### 4.1 谁使用 history adapter

**【E】** 支持矩阵（https://www.assistant-ui.com/docs/concepts/adapters）：

- `LocalRuntime`：使用 `adapters.history`；
- `ExternalStoreRuntime`：**不直接使用**，由你的 store 负责持久化；
- `ai-sdk`：使用 `adapters.history`，且**必须实现 `withFormat`**（顶层 `load/append` 在 AI SDK 路径不使用，见 https://www.assistant-ui.com/docs/runtimes/ai-sdk/v7 Persisting chat history）；
- `react-langgraph` / `react-google-adk`：通过 `load` 读服务端线程状态；`react-langchain` 通过 `useStream`。

### 4.2 `load` 的时机（LocalRuntime）

**【E】** `local-thread-runtime-core.ts` 的 `__internal_load()`（约 698–793 行）：

- 无 `adapters.history` 直接返回；
- 有则设置 `_isLoading=true`，调用一次 `history.load()`；
- load 成功后：`withoutOrphanedMessages(repo)` 丢掉 parent 缺失的孤儿消息并告警；若 `repo.headId` 不在消息中则告警；`replaceMessageRepository(this.repository, …)` 整体替换内存树（约 726–752 行）；
- 若 `repo.unstable_resume && history.resume`，用 `startRun({ parentId: headId, sourceId: headId }, resume)` 发起续跑（约 758–771 行）；
- `load` 失败会重新抛出，并在 generation/scope 变化时丢弃结果（约 714–724 行）。

**【E】** 线程/作用域切换：`scopeId` 变化会重置 `_historyScopeInitialized`、清空 `_historyWrites` 并重新 load（约 500–542 行）；文档说明 scope 变更会停止上一 scope 的工作、清空内存历史与草稿、丢弃 pending result（https://www.assistant-ui.com/docs/concepts/adapters History adapter 节）。`scopeId` 是 `LocalRuntime` 专属；AI SDK/AG-UI/A2A 等外部历史 runtime 每个 mounted runtime 只 load 一次，scope 变化需 remount。

### 4.3 `append` / `update` / `delete` 的时机

**【E】** `ThreadHistoryAdapter` 类型（`packages/core/src/adapters/thread-history.ts`）：

- `load(): Promise<ExportedMessageRepository & { state?, unstable_resume? }>`；
- `append(item: { parentId, message })`；
- `update?(item)`：就地重写同 id 消息；
- `delete?(items[])`；
- `resume?(options: ChatModelRunOptions): AsyncGenerator<ChatModelRunResult>`；
- `unstable_copy?`、`withFormat` 等可选/实验能力。

**【E】** 文档对时机的描述（https://www.assistant-ui.com/docs/concepts/adapters）：

- `load` 在 thread 打开时运行；
- `append` 在**每条消息完成之后**运行，或在一个 run 仍未关闭、但后续轮次已跟随该消息时提前运行；
- `update` 用于原地重写：让 runtime 能持久化「等待工具审批的暂停 run」和「消息 settled 之后才到达的工具结果」；没有 `update` 时，暂停 run 只能等结束/后续轮次时 append，之后该 run 追加的内容不会存储；
- `delete` 删除消息；文档提醒可能收到同一条消息的第二次 delete（先前 write 与 delete 的时序），删除不存在的条目应当成功。

**【E】** LocalRuntime 的实现细节（`local-thread-runtime-core.ts` 约 246–451 行）：`_historyWrites` 用 `Map<messageId, Promise>` 串行化同一消息的写入；`_persistMessageUpdate` 区分 `append` 与 `update`，无 `update` 时回退 append；写入失败通过 `historyWriteError` 事件上报（文档同节）。

**【E】** AI SDK 路径：`load` 返回行 `{ id, parent_id, format, content }`，`fmt.encode/decode` 负责 `UIMessage` 与存储行互转；`useChatRuntime` 通过 `withFormat(fmt)` 持久化（https://www.assistant-ui.com/docs/runtimes/ai-sdk/v7）。

**【I】** `append` 不是事务性 outbox：框架按消息完成/轮次推进触发，失败重试、乱序、跨实例并发、崩溃恢复需要 adapter 自己保证（文档只承诺调用时机与错误事件，不承诺 exactly-once）。

---

## 5. 流式 part 如何更新同一消息

### 5.1 LocalRuntime：yield 累计内容，替换同一 assistant message

**【E】** 文档明确：`ChatModelAdapter.run` 可以是 async generator，**每次 yield 完整的累计 content，而不是 delta**；`Each yield replaces the previous content. Yield the full state every time, not deltas.`（https://www.assistant-ui.com/docs/runtimes/custom/local-runtime Streaming responses）。工具调用必须在循环外的 `Map` 里累积，否则纯文本 chunk 会冲掉之前的 tool-call part（同页）。

**【E】** 源码：`startRun` 先创建一条 `status: {type:"running"}` 的 assistant message（`local-thread-runtime-core.ts` 约 1162–1199 行），把 id 加入 `_unwrittenMessages`，然后 `_runLoop(parentId, message, runConfig, runCallback)`（约 1201 行起）。`_runLoop` 在初始化/历史 load barrier 之后进入 `performRoundtrip`（约 1273 行起），由 adapter 的 yield 驱动该 message 的 content 更新；同一 id 的 part 数组被替换/增长，因此 UI 看到的是**同一条消息在增长**，而不是新消息。

**【E】** 文档补充了一个关键语义：只有**最后一个** text/reasoning part 会报告 `status.type === "running"`；提前 yield 空的尾部 part 会把前一个 part 提前标记完成（`That makes an empty trailing part destructive`）；应等 part 有内容再出现（同页 "Only the last part streams"）。

### 5.2 ExternalStoreRuntime：host 原地改同一消息 id

**【E】** 文档示例的流式写法是：先向 store 追加一条 `{ id: assistantId, role:"assistant", content:[{type:"text",text:""}] }`，然后每个 chunk 用 `prev.map(m => m.id === assistantId ? { ...m, content: [...] } : m)` **替换同一 id 的 content**（https://www.assistant-ui.com/docs/runtimes/custom/external-store Streaming responses）。runtime 下一次 adapter 更新时重新 convert，`dedupeMessagesById` + `reconcileHostMessages` 把它识别为同一条消息的更新。

**【E】** `reconcileHostMessages` 位于 `packages/core/src/runtimes/external-store/reconcile-host-messages.ts`，在 `__internal_setAdapter` 约 824 行调用；其职责是把 host 的新数组与旧 repository 对账（保留运行中消息的本地状态、处理删除/重排）。

### 5.3 AI SDK / LangGraph

**【E】** AI SDK：`useChat` 自己维护 `UIMessage.parts` 的流式累积，assistant-ui 的 `useAISDKRuntime/useChatThread` 再把 `UIMessage` 转换成 `ThreadMessage` 投影（`useChatThread.ts`；`AISDKChat` 只是 resource 包装，`packages/ai-sdk/src/runtime/AISDKChat.ts`）。框架不重新定义 token 级协议，消费 AI SDK 的 UI message stream。

**【E】** LangGraph：适配器从 `messages/partial` / `messages-tuple` 事件累积消息（`LangGraphMessageAccumulator` + `appendLangChainChunk`），并提供 `onMessageChunk/onValues/onUpdates/onSubgraph*` 等事件（https://www.assistant-ui.com/docs/runtimes/langgraph/streaming）。消息 id 与 part 合并由 accumulator/转换层负责。

**【I】** 三种路径的共同点：**消息身份（assistant message id）是稳定 join key**；part 是消息内容数组的成员，流式更新靠替换该数组/增量合并，而不是「每帧一条新消息」。Part 级 id/位置只影响 React key 与局部状态，不改变消息身份。

---

## 6. 刷新/重连：框架负责什么，应用负责什么

### 6.1 LocalRuntime：`resumeRun` 需要应用提供 stream

**【E】** `resumeRun({ stream, ...startConfig })`，若没有 `stream` 直接抛 `You must pass a stream parameter to resume runs.`，然后委托 `startRun(startConfig, stream)`（`local-thread-runtime-core.ts` 约 1132–1136 行）。文档给出的模式是：应用在 mount 时检查后端是否仍在跑（`fetch('/api/status/...')`），若在跑则 `aui.thread.resumeRun({ parentId, stream: () => streamFromBackend(threadId) })`（https://www.assistant-ui.com/docs/runtimes/custom/local-runtime Resuming a run）。

**【I】** 框架只提供「把外部异步生成器接到某条消息上」的入口；**它不知道后端是否真的还有这个 run，也不保存 checkpoint 字节**。判断、重连 URL、鉴权、断点位置全是应用责任。

### 6.2 ExternalStoreRuntime：`onResume`/`canResume` 是应用契约

**【E】** `ExternalStoreAdapter` 有 `onResume?(config)` 与 `canResume?: boolean`；文档明确：`A cancellation is not necessarily resumable. Set canResume: true only when your backend retains a checkpoint for the current run, and supply onResume to reconnect to that checkpoint.` 且 `onResume` 必须继续**同一条 assistant message 与 tool state**，不能用 append/reload/空 user message 实现（https://www.assistant-ui.com/docs/runtimes/custom/external-store Resuming an interrupted run）。

**【E】** 源码：`resumeRun` 在无 `onResume` 时抛错；`canResume === true` 时用 `_pendingResume` 做**单飞**（重复点击/并发调用共享同一个 promise），并在 reset/import/branch 切换/换 repository 时清掉 pending（`external-store-thread-runtime-core.ts` 约 1525–1558 行；`canResume` getter 约 181–186 行）。文档还说明 runtime 会抑制同一线程上重复的 Resume 点击、保留非空草稿，失败时重新启用控件（同节）。

**【I】** 框架保证的是「同时只有一个 resume 尝试 + UI 去重」；checkpoint 的创建、过期、消费、错误状态、后端是否继续生成，都不是框架能保证的。

### 6.3 AI SDK：resumable transport 负责「发现并重放字节」

**【E】** 服务端：`assistant-stream/resumable` 提供 `ResumableStreamContext` + store（内存 / Redis / 自定义），POST 路由用 `ctx.run(streamId, () => sourceBody)` 成为 producer，GET resume 路由 `ctx.resume(streamId)` 重放已持久化字节；`status/delete` 管理生命周期。生产要求包括：resume 路由鉴权并绑定 streamId 与用户、serverless 用 `waitUntil` 保住 producer、TTL（默认 24h）、streamId 格式校验（https://www.assistant-ui.com/docs/guides/resumable-streams）。

**【E】** 客户端：`AssistantChatTransport` 的 `resumable` 选项捕获响应头 `x-resumable-stream-id`，按 threadId 存入 `ResumableClientStorage`；重连时把 `chat.resumeStream()` 指向 `resumeApi(streamId)`；收到 `finish` 事件或 204/404 清除 checkpoint（`packages/ai-sdk/src/transport/AssistantChatTransport.ts` 中 `wrapFetchWithResumable` / `wrapPrepareReconnect`）。

**【E】** 自动恢复：`useChatThread.ts` 用 `useSyncExternalStore` 订阅 resumable storage 的 pending streamId；当存在 pending 且 chat 未在跑、历史未在 load 时，调用 `resumeStream()`；`canResume` 需要 `pendingStreamId && !isChatRunning`。`resumeStream` 失败时调用 `onResumeError`，非 `canResume` 模式下清除 streamId。

**【E】** 文档特别强调 AI SDK 7 的 resume 契约：resume 从**新的消息状态**开始，服务器必须从头重放完整消息且保留原始 `start.messageId`；否则会追加第二条回答或丢失已收到内容。手动 Resume 还必须由应用显式开启（`canResume: true`），不能只凭有 streamId（同 resumable-streams 文档 "Stop and resume in the composer"）。

### 6.4 LangGraph：checkpoint 在服务端

**【E】** `load` 返回 `messages` 和 `interrupts`；恢复用 `useLangGraphSendCommand` 发 `config.command`；消息编辑/重生成必须提供 `getCheckpointId` 从服务端历史找回 checkpoint，否则不显示编辑/重生成按钮（https://www.assistant-ui.com/docs/runtimes/langgraph/interrupts）。框架把 command/checkpoint 转发给 LangGraph SDK；checkpoint 的持久化、TTL、跨实例一致性是 LangGraph 服务端的责任。

### 6.5 责任边界（小结）

| 能力 | 框架提供 | 应用/后端必须提供 |
|---|---|---|
| 发现「有未完成流」 | AI SDK：storage + pending streamId；External：`canResume`；Local：应用自己查 | 真实的 run/checkpoint 状态、查询接口 |
| 重放/续传字节 | AI SDK：transport 包装 resume URL；Local：接收 `stream` generator | 持久化字节、producer 存活、TTL、鉴权、同一 messageId |
| UI 去重/单飞 | External：`_pendingResume`；AI SDK：resumedStreamIds 去重；Composer 抑制重复点击 | — |
| 消息身份 | 以 messageId 为 join key 的 repository | 跨重连保持同一 id |
| 副作用幂等 | 不负责（工具执行/业务写回是应用） | claim/token/fence、幂等键、去重 |
| 多页签/多实例 | 单线程内 pending 去重；storage 需按 thread 分 key | 跨页签/跨实例协调、租约、共享存储 |
| 数据生命周期 | adapter 调用时机 | 存储 schema、TTL/GC、清理、审计 |

---

## 7. 对项目（Java 后端 + Vue 前端）的启示

> 项目现状：后端自建 SSE/Redis 权威恢复（run 快照、coveredSeq、claim/token、pending、purge/租约），前端 Vue 3 + Element Plus。assistant-ui 是 React 优先的客户端框架，**不能直接替换现有前端**；可迁移的是架构约束与验收口径。以下为【I】。

1. **保留「唯一投影 + 树/路径」思路。** assistant-ui 把 messages 树、head、分支、乐观消息、导出/导入统一在 `MessageRepository`；项目已有 `UiRunProjector`/`UiRunSnapshot`（parts + coveredSeq），方向一致。继续保证：组件只从一份投影读、分支/可见路径有唯一 head、乐观消息不持久化。
2. **外部 store 的写入必须收敛为单入口。** assistant-ui 用 `setMessages` 回写、用 `onNew/onEdit/onReload` 表达动作；项目应保持「前端 store → 唯一发送/恢复入口 → 后端权威快照」的回流，禁止组件直接改消息数组或双写本地缓存。
3. **history/adapter 的时机语义值得借鉴，但不能替代后端事务。** `load` 在线程打开时一次、`append` 在消息完成/后续轮次时、`update` 用于暂停审批与迟到工具结果、`delete` 可重入；项目的快照写回/outbox/relay 应继续保证原子、幂等、可重入，不能因为框架有 `append` 就假设 exactly-once。
4. **流式 part 更新应以 messageId 为稳定键。** 项目已有 `toolCallId`/segment 合并；继续避免「每帧新消息」或「用局部索引当身份」。assistant-ui 的「只有最后一个 text/reasoning part 是 running」「空尾部 part 会提前结束前一段」是值得纳入前端渲染验收的细节。
5. **刷新/重连必须继续由应用掌握 checkpoint 与生命周期。** assistant-ui 的 `resumeRun`/`onResume`/resumable transport 都只是客户端接线；项目已有服务端快照、coveredSeq、租约/claim、TTL/purge，应继续保持：重连前查权威状态、按 coveredSeq 续传、同一 messageId 重放、stream/purge 的 TTL 与鉴权、跨页签/跨实例的单一胜者。**不要把「框架支持 resume」等同于「后端可靠」。**
6. **明确哪些能力不能外包给 UI 框架：** Redis/Stream 持久化、coveredSeq 单调与 CAS、pending/回执/草稿边界、工具执行幂等与 token/fence、会话销毁与 TTL、多实例一致性。这些是项目自己的可靠性资产，assistant-ui 不提供。
7. **若未来引入 assistant-ui（React 或 Vue 版本），先做适配层评估：** 现有后端协议（SSE 帧、快照 JSON、claim/reissue）需要映射到 `ChatModelAdapter`/`ExternalStoreAdapter`/`ThreadHistoryAdapter`；Vue 版本 API 与 React 版不完全相同（本项目未验证 Vue 包源码），迁移成本应按「重写适配层 + 保留后端协议」估算，而不是替换后端。

---

## 8. 证据 / 推断分离

| 结论 | 类型 | 证据 |
|---|---|---|
| 组件只读 runtime，不直连后端 | 【E】 | https://www.assistant-ui.com/docs/concepts/runtime |
| 渲染消息来自 MessageRepository 的 head 路径 | 【E】 | `packages/core/src/runtime/utils/message-repository.ts`（`getMessages`/`headId`/`addOrUpdateMessage`） |
| ExternalStore 把 store.messages 转换并对账进 repository，再经 setMessages 回写 | 【E】 | `external-store-thread-runtime-core.ts` 约 528–830、1880–1895 行 |
| ExternalStore 不使用 history adapter，由 store 持久化 | 【E】 | https://www.assistant-ui.com/docs/concepts/adapters |
| LocalRuntime `load` 在 `__internal_load` 一次，替换 repository，可触发 `unstable_resume` | 【E】 | `local-thread-runtime-core.ts` 约 698–793 行 |
| `append` 在消息完成/后续轮次时，`update` 用于暂停审批与迟到工具结果 | 【E】 | https://www.assistant-ui.com/docs/concepts/adapters History adapter 节；`thread-history.ts` 类型注释 |
| 流式 yield 是累计内容替换，不是 delta | 【E】 | https://www.assistant-ui.com/docs/runtimes/custom/local-runtime |
| 只有最后一个 text/reasoning part 报告 running；空尾部 part 有害 | 【E】 | 同上 "Only the last part streams" |
| LocalRuntime.resumeRun 必须由应用传 stream | 【E】 | `local-thread-runtime-core.ts` 约 1132–1136；local-runtime 文档 Resuming a run |
| ExternalStore resume 需要 onResume/canResume，且单飞去重 | 【E】 | `external-store-thread-runtime-core.ts` 约 181–186、1525–1558；external-store 文档 |
| AI SDK resumable 捕获/清除 streamId、自动 resume、要求同一 messageId 重放 | 【E】 | `AssistantChatTransport.ts`、`useChatThread.ts`；https://www.assistant-ui.com/docs/guides/resumable-streams |
| LangGraph 依赖服务端 checkpoint，恢复走 command | 【E】 | https://www.assistant-ui.com/docs/runtimes/langgraph/interrupts |
| 框架不保证后端持久化/幂等/多实例一致性 | 【I】 | 由上述「应用负责」描述与源码边界推断；未做故障注入验证 |
| 项目应保留哪些应用层能力 | 【I】 | 基于项目现状（Java/Redis 权威恢复）与框架边界映射；未运行集成验证 |

---

## 9. NOT_RUN / 限制

- 未运行 assistant-ui 任何示例、测试或构建；未验证 React/Vue 包在项目技术栈中的实际集成。
- 未逐行阅读 `packages/react-langgraph/src/LangGraphMessageAccumulator.ts`，LangGraph 结论以官方文档为主。
- 文档站无独立版本号，按 2026-12-11 抓取内容与 main 提交 `14a370f` 对齐；未来文档可能变化。
- 行号受抓取文本围栏影响可能有 ±1 偏差；引用以路径 + 方法名为主。
- 未评估 assistant-ui 的 Vue 版本 API 差异（仅知文档存在 Vue 章节，未读包源码）。
