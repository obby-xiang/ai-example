身份自证输出：

```json
{"agentId":"agent-400","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-400","usageModel":"DeepSeek/deepseek-flash","usageTime":1796999512533}
```

与任务要求一致。以下为对 OpenAI ChatKit 官方文档与官方源码的只读调研正文。

> 说明：本子代理为只读探索角色，没有 Write/Edit 工具，无法在指定路径创建 md 文件；以下正文即待写入 `<RUNTIME_LOG_DIR>/openai-chatkit.md` 的完整内容，请主控落盘。

---

# OpenAI ChatKit 官方模型调研：thread / thread items / 流式事件 / 刷新恢复

## 0. 版本与来源

| 项目 | 版本/提交 | 访问日期 |
|---|---|---|
| `openai/chatkit-js` | `main` = `22613848a656077a408788f028c7727e38d10449`；tag `@openai/chatkit-react@1.6.1`；`@openai/chatkit` 1.9.0 | 2026-12-11 |
| `openai/chatkit-python` | `main` = `abcac0a99aa22e936f24d14d80ddb630f2c1ee3e`；tag `v1.6.6`；`openai-chatkit` 1.6.6 | 2026-12-11 |
| OpenAI Platform Docs | [ChatKit guide](https://developers.openai.com/api/docs/guides/chatkit)、[Run ChatKit on your own server](https://developers.openai.com/api/docs/guides/custom-chatkit)、[List thread items API](https://developers.openai.com/api/reference/resources/beta/subresources/chatkit/subresources/threads/methods/list_items/) | 2026-12-11 |

说明：`chatkit-js` 仓库只有 **TypeScript 类型 + React wrapper**；实际 `<openai-chatkit>` Web Component 由 CDN 脚本加载，仓库中没有其实现源码（[README](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/README.md)、[packages/chatkit/README.md](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit/README.md)）。因此客户端内部状态机只能依据官方类型/事件/方法判断，不能声称已读其内部实现。

---

## 1. 核心结论

### 1.1 唯一渲染模型：有序 thread items

**证据：** ChatKit 的 thread 是“single conversation”，被存储为 **ordered history of thread items**；客户端按 item 流式增量渲染，加载历史时重新渲染同一批持久化 items（[threads.md L3-L50](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/docs/concepts/threads.md#L3-L50)）。`Thread` 是 thread metadata + paginated `items`；`ThreadItem` 是联合类型（[types.py L593-L607, L798-L810](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/types.py#L593-L810)）。

**结论：** 官方公开的渲染/恢复模型就是 **thread → ordered thread items**。没有与 history 并列的第二套“UI snapshot / coveredSeq / parts wholesale”公开模型；`Thread` 的 `items` 页和 `items.list` 就是快照读取面。

### 1.2 用户 / assistant / tool / reasoning 如何排进同一线程

**证据：**

- **user**：`UserMessageItem`（`types.py:648-656`）。`_process_new_thread_item_respond` 在调用 `respond` **之前**先 `store.add_thread_item(user)`，并 yield `ThreadItemDoneEvent(item=user)`（[server.py L817-L833](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L817-L833)）。所以官方路径中 user item 是最先持久化的。
- **assistant**：`AssistantMessageItem`，content 是 `AssistantMessageContent`（text + annotations），不是把 reasoning/tool 塞进同一个 assistant item（`types.py:658-666`）。Responses `response.output_item.added` 为 message 时 yield `ThreadItemAddedEvent(assistant)`；文本通过 `ThreadItemUpdatedEvent(AssistantMessageContentPartTextDelta)` 流式更新；`response.output_item.done` 时 yield `ThreadItemDoneEvent(assistant)`（[agents.py L653-L665, L589-L607, L767-L780](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/agents.py#L653-L780)）。
- **reasoning**：不是 assistant message 的一个 part，而是独立的 `WorkflowItem`（`Workflow(type="reasoning")`）。Responses `output_item.added` 为 reasoning 时先 `ThreadItemAddedEvent(workflow)`；`response.reasoning_summary_text.delta/done` 映射为 `WorkflowTaskAdded/Updated(ThoughtTask)`；assistant message 出现或 run 结束时用 `ThreadItemDoneEvent(workflow)` 收口（[agents.py L640-L650, L699-L760, L529-L540](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/agents.py#L640-L760)）。
- **tool**：官方 ThreadItem 联合里有 `ClientToolCallItem`（status `pending`/`completed`，call_id/name/arguments/output），没有“服务端工具结果”这一通用 item；服务端工具进度通过 `ProgressUpdateEvent`、workflow、widget 等表达（`types.py:668-677`；[custom-chatkit 文档](https://developers.openai.com/api/docs/guides/custom-chatkit)）。`stream_agent_response` 在 run 结束时为 `context.client_tool_call` yield `ClientToolCallItem`（[agents.py L818-L830](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/agents.py#L818-L830)）。
- **其他 item**：`WidgetItem`、`GeneratedImageItem`、`StructuredInputItem`、`TaskItem`、`HiddenContextItem`、`SDKHiddenContextItem`、`EndOfTurnItem`（`types.py:798-810`）。hidden context 不返回客户端；server 在 `_to_thread_response`/`ItemsListReq` 中过滤（`server.py:512, 1051`）。

**结论：** ChatKit 不是“一个 assistant 消息里按 parts 排序”；它是**多个独立 item 按线程顺序排列**。user → reasoning workflow → assistant message →（client tool call / widget / task 等）是典型序列，但具体 item 由 server 的 `respond`/`stream_agent_response` 发出顺序决定。

### 1.3 事件与完整 thread/item 快照的关系

**证据：**

- `ThreadStreamEvent` 是 SSE payload 联合：`thread.created/updated`、`thread.item.added/updated/done/removed/replaced`、`stream_options`、`progress_update`、`client_effect`、`error`、`notice`（[types.py L354-L472](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/types.py#L354-L472)）。
- `ThreadItemAddedEvent` **不持久化**；`ThreadItemDoneEvent`/`ThreadItemReplacedEvent` 才落 store；`ThreadItemUpdatedEvent` 只更新内存中的 pending item；`ThreadItemRemovedEvent` 删除（[thread-stream-events.md L14-L22](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/docs/concepts/thread-stream-events.md#L14-L22)）。
- `ChatKitServer._process_events` 实际执行：`Added` 只 stash pending；`Done` 调 `store.add_thread_item`；`Removed` 调 `delete_thread_item`；`Replaced` 调 `save_item`；`Updated` 只更新 pending（[server.py L837-L915](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L837-L915)）。
- 完整 thread 快照：`Thread`（metadata + `items: Page[ThreadItem]`）；`threads.get_by_id`、`items.list` 读取；`_load_full_thread` 用 `order="asc"`（`server.py:1000+`）；hosted API `list_items` 支持 `order=asc|desc`，以 item ID 做 `after`/`before` 游标（[List thread items](https://developers.openai.com/api/reference/resources/beta/subresources/chatkit/subresources/threads/methods/list_items/)）。

**结论：** 事件是 **增量 item 变更**，不是快照协议。客户端实时看 `added/updated/done`；刷新/重新加载时读 thread/items 快照，只看到已落 store 的 item（主要是 done/replaced）。Added/Updated 是临时状态；没有“把整个事件流重放一遍”的官方恢复模型。

### 1.4 刷新是重新加载 thread，还是重连 run

**证据：**

- 客户端有 `setThreadId(threadId | null)`、`initialThread`、`onThreadChange`、`onThreadLoadStart/End`；官方建议持久化 `threadId` 以便“navigation or reloads”后恢复同一 thread（[OpenAIChatKit methods/types L999-L1101](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit/types/index.d.ts#L999-L1101)、[keep-your-app-in-sync L7-L43](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/docs/guides/keep-your-app-in-sync-with-chatkit.md#L7-L43)）。
- `history.enabled` 时 ChatKit.js 拉取 threads/items；点击历史 thread 会“load its items and continue the conversation”（[browse-past-threads L20-L24, L89](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/docs/guides/browse-past-threads.md#L20-L24)）。
- 没有 `run` 类型/`reconnect run` 方法；JS 方法只有 `setThreadId`、`sendUserMessage`、`fetchUpdates`、`showHistory` 等，没有“resume stream/run”。`fetchUpdates` 是手动同步外部修改后的 thread/items，不是重连流（[index.d.ts L1089-L1101](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit/types/index.d.ts#L1089-L1101)）。
- 服务端 `ThreadsRetryAfterItemReq` 是显式重试：删除 user item 之后的所有 item，再重新 `respond`（[server.py L659-L685](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L659-L685)）。这不是自动 resume，而是用户触发的 retry。
- 客户端断开/取消时，`ChatKitServer` 捕获 `CancelledError`，默认 `handle_stream_cancelled`：把非空 pending assistant message 落库，widget/workflow 不自动保存，并加一条 `SDKHiddenContextItem` 说明取消（[server.py L387-L422, L909-L915](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L387-L422)）。文档明确“这些更新要到 reload 才反映到 UI”（`server.py:401` 注释）。

**结论：** 刷新是 **重新加载 thread/items（或重新打开同一 thread）**，不是重连一个 run/stream。官方没有“刷新后自动续接未完成响应”的保证；只有持久化 item 重放、显式 retry、以及服务端取消清理的 best-effort。

### 1.5 官方恢复保证与限制

**保证（证据）：**

- user item 在 `respond` 前 `add_thread_item` 并 `ThreadItemDoneEvent`，所以正常路径 user 已落库（`server.py:817-833`）。
- assistant/reasoning/tool 等 item 在 `ThreadItemDoneEvent`/`ThreadItemReplacedEvent` 时落库；thread metadata 变更在流结束/检测到变化时 `save_thread`（`server.py:865-884, 897-933`）。
- 历史加载重新渲染已持久化 items（`threads.md:34,50`）。
- 取消时默认保存非空 pending assistant message；widget/workflow 默认不保存（`server.py:387-422`）。

**限制（证据/推断）：**

- `ThreadItemAddedEvent` 不落库；`ThreadItemUpdatedEvent` 只更新内存 pending（`thread-stream-events.md:22`、`server.py:859-884`）。刷新/进程崩溃时，未 done 的 item 可能没有持久化。
- 取消清理只覆盖非空 assistant message，不覆盖 widget/workflow；且“更新要到 reload 才反映”（`server.py:401`）。
- 官方没有 run/stream replay；没有自动 resume；重试是 `retry_after_item` 或 `ErrorEvent.allow_retry` 的显式路径，不是后台续接。
- Store 的持久化/排序由集成方实现；官方 docs 建议 durable storage、JSON blob，但不保证客户端断连/服务崩溃时的 pending 状态。
- `ThreadItemAdded` 到 `Done` 之间，客户端看到的只是内存投影；如果客户端刷新，不能假设这些 update 已存在 thread 快照。

### 1.6 数据所有权

**证据：**

- 自定义 ChatKit：`ChatKitServer` 持 `Store`；`Store` 抽象 `load_thread/save_thread/load_thread_items/add_thread_item/save_item/...`（[store.py L68-L160](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/store.py#L68-L160)）。官方文档要求“Implement chatkit.store.Store to persist threads, messages, and files using your preferred database”；生产使用 durable storage（[custom-chatkit](https://developers.openai.com/api/docs/guides/custom-chatkit)）。
- `ThreadMetadata.metadata` 是服务端状态，不暴露给客户端，但每次 `respond` 可见（[custom-chatkit](https://developers.openai.com/api/docs/guides/custom-chatkit)）。
- 客户端只持有 `threadId`/`control`/事件；`ChatKitControl` 只是 options + handlers + setInstance，没有消息/线程状态对象（[useChatKit.ts L47-L102](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit-react/src/useChatKit.ts#L47-L102)）。
- Hosted 模式：`ChatKitSession` 有 `client_secret`，threads/items 由 OpenAI ChatKit API 提供（[ChatKit API reference](https://developers.openai.com/api/reference/resources/beta/subresources/chatkit)）；但官方当前主推 custom server，数据在你自己的 Store。

**结论：** 数据所有权在**服务端**：custom 模式是你的 `Store`/数据库；hosted 模式是 OpenAI 的 ChatKit 后端。浏览器是 view/controller，不是 thread/items 的事实源。

---

## 2. 对当前 run 双源乱序的启示

**证据对照：**

| ChatKit 官方 | 当前项目现象 |
|---|---|
| thread 是有序 thread items 的单一日志（`threads.md:3,25`） | `history` 的 transcript ZSET 首写顺序与 `uiSnapshot` 的 projector parts 是两套派生源 |
| user item 在 `respond` 前先 `add_thread_item` 并 `Done`（`server.py:817-833`） | user 条目只在终态 `terminalEntries` 生成；工具/assistant 先写，user 由终态 relay 后补 |
| 只有 `Done/Replaced` 落 store；`Added/Updated` 是 pending（`thread-stream-events.md:22`） | transcript 在终态 outbox 追加缺失条目；ZSET 首写顺序固化 |
| 刷新加载 thread/items 快照（`threads.md:34,50`） | `/history` 读 transcript ZSET；`/ui-snapshot` 是另一套 parts；`current` 终态后清理 |
| 历史 item 顺序由 store/`load_thread_items(order)` 提供（`store.py:92`；API `order`） | 顺序由 transcript 首写 ZSET 决定，不是 `turnStartedAtMs`/`created_at` |

**推断（明确标注为推断）：**

1. ChatKit 避免当前 bug 的关键不是“按 timestamp 排序”，而是**单一有序 item 日志 + user 先写 + done 才落库**。当前项目的 transcript 与 uiSnapshot 是双源；user 又缺少轮首先写点，导致终态补写把 user 的 ZSET 首写排在工具之后。
2. 若要对齐 ChatKit：让 transcript（或新的 thread item 表）成为唯一有序源；user 在 turn start/任何 tool assistant 之前先写；assistant/reasoning/tool item 用稳定 item/entry ID 原地更新，done 时落库；uiSnapshot 只作为同一 item 日志的投影，不应有独立排序事实。
3. ChatKit 的 reasoning 是独立 `WorkflowItem`（`ThoughtTask`），不是 assistant message 的 part；当前项目若坚持 parts 模型，至少要保证 parts 的顺序由同一 item 日志派生，不能从另一套 snapshot 反推。
4. ChatKit 不提供“刷新后自动续接未完成 run”的保证；它通过持久化 done items + 取消清理 + 显式 retry 收敛。当前项目若希望恢复未完成回复，必须自己定义 partial item 的持久化/重试语义，不能假设 UI 快照能修复历史。
5. ChatKit 的 `list_items` 使用 `created_at` 顺序 + item ID 游标；这不等于“客户端按 timestamp 全局排序”。`created_at` 相同/同轮多 item 时仍依赖 store/append order 和稳定 ID。当前项目不应把“timestamp 升序”当显然修复。

---

## 3. 不支持 / 未证实

1. **`chatkit-js` 仓库不包含 Web Component 实现**：只有 `packages/chatkit/types`（类型）和 `packages/chatkit-react`（React wrapper）；`<openai-chatkit>` 由 `cdn.platform.openai.com/deployments/chatkit/chatkit.js` 加载（[README](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/README.md)）。因此客户端内部的乐观更新、去重、重连、缓存策略**未证实**；只能依据公开 types/events/methods。
2. **没有自动 run resume/reconnect**：官方公开模型没有 run 类型；刷新通过 thread/items 重载；`retry_after_item` 是显式重试；`fetchUpdates` 是外部修改同步，不是流续接。不要声称 ChatKit 会刷新后自动续上未完成回答。
3. **没有通用 server-tool item**：`ThreadItem` 联合只有 `ClientToolCallItem`；服务端工具进度通过 `ProgressUpdateEvent`、workflow、widget 表达。不要假设存在“server tool result item”。
4. **reasoning 映射依赖 SDK/converter**：`stream_agent_response` 把 Responses reasoning 映射为 `WorkflowItem/ThoughtTask`；自定义 server 可以自行发 item 事件，不能把该映射当成 ChatKit 协议对所有实现的强制要求。
5. **顺序不是全局 timestamp 排序**：hosted `list_items` 支持 `order=asc|desc`（按 creation time）和 item ID 游标；custom `load_thread_items` 由集成方实现。同 timestamp、同轮多 item、分页边界没有“客户端全局排序”的保证。
6. **恢复保证不是“无丢失”**：`ThreadItemAdded/Updated` 不落库；取消清理默认只保存非空 assistant message，widget/workflow 不保存；进程/客户端断连的框架行为未在 docs 中承诺。Store 的 durable 实现是集成方责任。
7. **`chatkit-js` 版本/接口会演进**：本次记录固定 commit/tag；不要把当前 types 当成永久协议。

---

## 4. 关键源码/文档索引

| 内容 | 位置 |
|---|---|
| thread 是有序 items、历史重渲染 | [threads.md L3-L50](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/docs/concepts/threads.md#L3-L50) |
| 事件语义、Added 不持久化、Done/Replaced 持久化 | [thread-stream-events.md L14-L22](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/docs/concepts/thread-stream-events.md#L14-L22) |
| ThreadStreamEvent 联合、ThreadMetadata、ThreadItem 联合 | [types.py L354-L472, L593-L607, L798-L810](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/types.py#L354-L810) |
| User/Assistant/ClientToolCall/Workflow/ThoughtTask | [types.py L648-L677, L765-L795, L948-L1007](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/types.py#L648-L1007) |
| user 先落库再 respond；事件持久化/pending | [server.py L817-L833, L837-L915](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L817-L915) |
| 取消清理、hidden context | [server.py L387-L422, L909-L915](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L387-L422) |
| 显式 retry_after_item | [server.py L659-L685](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/server.py#L659-L685) |
| reasoning→Workflow/ThoughtTask；assistant/tool 事件 | [agents.py L477-L830](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/agents.py#L477-L830) |
| Store 契约/服务端持久化 | [store.py L68-L160](https://github.com/openai/chatkit-python/blob/abcac0a99aa22e936f24d14d80ddb630f2c1ee3e/chatkit/store.py#L68-L160) |
| 客户端 methods/types/events | [index.d.ts L999-L1220](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit/types/index.d.ts#L999-L1220) |
| React control 仅 options/handlers | [useChatKit.ts L47-L102](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit-react/src/useChatKit.ts#L47-L102) |
| React 事件接线 | [ChatKit.tsx L45-L120](https://github.com/openai/chatkit-js/blob/22613848a656077a408788f028c7727e38d10449/packages/chatkit-react/src/ChatKit.tsx#L45-L120) |
| 官方 embedding/custom server/事件参考 | [ChatKit guide](https://developers.openai.com/api/docs/guides/chatkit)、[custom-chatkit](https://developers.openai.com/api/docs/guides/custom-chatkit) |
| item list 的 order/游标 | [List thread items](https://developers.openai.com/api/reference/resources/beta/subresources/chatkit/subresources/threads/methods/list_items/) |

---

## 5. 一句话返回

**核心结论：** ChatKit 的唯一公开渲染模型是“有序 thread items”；user 在 respond 前先落库，assistant/reasoning/tool 作为独立 item 以 added→updated→done 流式推进，只有 done/replaced 才持久化；刷新是重新加载 thread/items，不是重连 run，官方不保证自动恢复未完成流；数据所有权在服务端 Store（custom 是你的，hosted 是 OpenAI）；相对当前双源乱序，ChatKit 的启示是统一单一 item 日志、user 先写、稳定 ID、不要用 timestamp 全局排序。

**路径：** `<RUNTIME_LOG_DIR>/openai-chatkit.md`（因本子代理只读、无写入工具，未实际落盘；以上正文即完整内容）。