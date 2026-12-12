# CopilotKit / Intelligence 的模型上下文压缩与用户可见历史分层调研

## 0. 版本、对象与证据边界

| 项 | 值 |
|---|---|
| CopilotKit 源码 pin | tag `v1.92.0`，commit `cd8680d0b02e6b565d1cb4039b19f68c6ead941d`（2026-12-09） |
| AG-UI 源码/包 pin | tag `release/2026-12-08`；`@ag-ui/client@1.0.5`（npm 源图内 `src/compact/compact.ts`） |
| CopilotKit 官方文档 | `docs.copilotkit.ai`（Intelligence / AG-UI Streams / Threads） |
| AG-UI 官方文档 | `docs.ag-ui.com`（Stream compaction） |
| 只读声明 | 未修改项目/测试/服务/git，未派 agent；仅下载官方源码/包到仓外研究目录并读取官方文档 |

> 说明：GitHub `releases/latest` API 返回的 `v1.51.3` 是较旧的 release 元数据；tag 列表中 `v1.92.0`（commit `cd8680d0…`，2026-12-09）更新，本文以 **v1.92.0** 为源码快照。凡“源码”行号均指该 tag；文档与源码若有版本差，以源码为准。

---

## 1. 核心结论（先给答案）

1. **CopilotKit 不提供模型上下文压缩/摘要算法，而是委托框架。**
   - Runtime 把客户端传入的 `input.messages` 原样 `agent.setMessages(...)`，随后 `agent.runAgent(request.input)`；没有 token 计数、裁剪或摘要。
   - 官方文档明确：framework thread / ADK session 负责“agent conversation, model context, framework-specific execution state”；Intelligence 的 AG-UI stream 只负责“recorded interaction events, replay, catch-up, delivery”。
   - 文档原文：“Model-context compaction and user-visible history serve different purposes … Your framework’s model-context compaction and Intelligence’s event replay serve different purposes.”

2. **用户可见历史由 Intelligence 的 AG-UI 事件流负责，但它不是框架记忆，也不自动等于模型上下文。**
   - Intelligence 记录“通过它交付的 AG-UI 事件”，并构造 replay；replay 可能压缩事件（`compactEvents`），不保证每个原始事件原样重发。
   - Intelligence 的 thread 与 LangGraph checkpointer / ADK session 是分离的；replay 不会从框架 checkpoint 恢复执行。
   - 本地 in-memory runner 还会按 `maxRunsPerThread`/`maxBytes` 做保留上限；用户可见历史在本地 fallback 下不是无限完整。

3. **每次 run 的模型输入仍是完整 `messages`；token 上限由框架/模型提供方处理。**
   - 客户端发送完整 `messages`；Runtime `agent.setMessages(input.messages)`；Intelligence runner `agent.runAgent(request.input)` 把同一份完整 messages 交给 agent。
   - 只有“持久化到 Intelligence”的输入被过滤为 `persistedInputMessages`（去掉 thread 中已存在的消息 id），这是事件存储去重，不是模型上下文裁剪。
   - CopilotKit 的 runtime 没有输入 token 预算；内置 agent 只暴露 `maxOutputTokens`（生成上限），没有 `input token limit`/trim 逻辑。

4. **事件回放压缩不改变模型上下文，但会改变“用户看到的事件粒度/状态快照”。**
   - `compactEvents` 把 text/reasoning/tool 的 START→CONTENT*→END 合并，state 事件合并为最终 STATE_SNAPSHOT；它只做事件语义等价压缩，不做 token 预算裁剪。
   - replay 是给客户端的；不会恢复框架执行，也不会自动把压缩后的事件作为模型输入。只有客户端下一次 run 重新发送 messages 时，才进入模型上下文。

5. **LangGraph / ADK 接入时，摘要/checkpoint 由框架负责。**
   - 文档：保留 durable LangGraph checkpointer / ADK session service；Intelligence replay 不 resume framework execution。
   - CopilotKit 只是把 `threadId` 映射/传给 agent（`agent.threadId = backendThreadId`），不接管框架 checkpoint。
   - `intelligence-langgraph` 适配器只是 skills middleware，明确“wrapper owns invocation state outside LangGraph checkpoints”；ADK 适配器明确“stores no UUID, snapshot, or lock in session state”。

6. **CopilotKit 的 “User Memories” 不是自动上下文压缩。**
   - 它是 `topical/episodic/operational`、`user/project` 维度的 memory CRUD + `recall` API；运行时通过 MCP middleware 把 Memory 工具挂给 agent，由模型决定是否 recall/store。
   - 没有看到自动把 memories 注入 system prompt、自动摘要历史或自动裁剪 messages 的代码路径。

7. **哪些是代码支持、哪些是架构边界：**
   - 代码支持：完整 messages 转发、持久化只发新增消息、replay cursor/dedupe、`compactEvents`、in-memory 保留上限、`threadId` 透传、Memory MCP 工具。
   - 架构边界/文档承诺：框架负责 model-context compaction/checkpoint；Intelligence 服务端负责持久化/保留策略；具体 LangGraph/ADK 摘要算法不在本仓库。
   - “CopilotKit 没有摘要算法”是**基于当前 v1.92.0 runtime/core 代码检索的结论**，不是对服务端闭源代码的证明；服务端是否另有压缩未公开。

---

## 2. 两层模型：framework thread vs Intelligence AG-UI stream

官方文档给出清晰分工（[AG-UI Streams & Framework Threads](https://docs.copilotkit.ai/vue/intelligence/threads-explained)、[AG-UI Streams](https://docs.copilotkit.ai/AG-UI-Streams)）：

| 概念 | 责任 |
|---|---|
| Framework thread / ADK session | Agent conversation、model context、framework-specific execution state |
| Intelligence AG-UI stream | Recorded interaction events、replay、catch-up、delivery |
| Channel thread | Slack / Teams 原生会话 |

文档关键句（证据）：

- “Framework threads manage an agent’s conversation and model context. Intelligence’s **AG-UI streams** record and deliver the interaction to your users.”
- “Model-context compaction and user-visible history serve different purposes. Intelligence records the AG-UI events delivered through it independently of the framework’s context store.”
- “Threads in Intelligence are separate from native framework session or checkpoint stores.”
- “Replaying recorded AG-UI history does not resume framework execution from a checkpoint. Your framework still handles that recovery.”
- “Keep your durable LangGraph checkpointer or deployment configured. For ADK, keep your durable session service configured.”
- “This is not execution recovery after a server failure.”

来源：[Threads explained](https://docs.copilotkit.ai/vue/intelligence/threads-explained)、[AG-UI Streams](https://docs.copilotkit.ai/AG-UI-Streams)、[Intelligence overview](https://docs.copilotkit.ai/intelligence/overview)。

**推断/边界**：这些话是官方架构承诺；具体“框架如何压缩模型上下文”取决于 LangGraph/ADK/自定义 agent，CopilotKit 代码不实现。

---

## 3. 每次 run 的 message-history 输入

### 3.1 代码路径（事实）

| 位置 | 事实 |
|---|---|
| `handle-run.ts:126` | `agent.setMessages(input.messages)`：把客户端 `RunAgentInput.messages` 完整设给 agent |
| `handle-run.ts:137-147` | 普通路径 `handleSseRun` / Intelligence 路径 `handleIntelligenceRun` 分支；两条都基于同一个 agent + input |
| `runner_intelligence.ts:764-769` | `request.agent.runAgent(request.input, ...)`：agent 收到完整 `input`（含完整 messages） |
| `runner_intelligence.ts:729-753` | `RUN_STARTED.input.messages` 用 `request.persistedInputMessages ?? request.input.messages`，即**发往 Intelligence 持久化的事件**只带新增消息；agent 执行仍用完整 input |
| `handlers/intelligence/run.ts:291-318` | `canonicalInput = {...input, threadId, runId}`；再用 `ɵgetThreadMessageIds` 过滤出 `persistedInputMessages`（只保留 thread 中不存在的 message.id） |
| `handlers/intelligence/run.ts:381-397` | `AgentRunnerRunRequest { input: canonicalInput, persistedInputMessages }` 交给 runner |
| `runtime-agent-index.ts:1463-1540` | 内置 LLM agent 把 `input.messages` 转成模型 messages 后 `streamText({ messages, maxOutputTokens })`；没有 messages 裁剪 |

源码链接：

- [handle-run.ts#L126](https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/handlers/handle-run.ts#L126)
- [runner_intelligence.ts#L729-L753](https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/runner/intelligence.ts#L729-L753)
- [runner_intelligence.ts#L764-L769](https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/runner/intelligence.ts#L764-L769)
- [intelligence/run.ts#L291-L318](https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/handlers/intelligence/run.ts#L291-L318)
- [runtime agent index#L1463-L1540](https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/agent/index.ts#L1463-L1540)

### 3.2 结论

- **模型输入 = 客户端发送的完整 messages**（由 agent 框架自行决定如何使用）。
- **Intelligence 持久化输入 = 新增消息**（按 message.id 去重），避免每轮把整段历史重复写进事件库；这不是模型上下文裁剪。
- **token 上限**：CopilotKit runtime 不计算/裁剪输入 token；由模型提供方或 agent 框架处理。内置 agent 只设置 `maxOutputTokens`（输出上限），没有输入 token budget/trim。

**推断**：如果客户端自己只发送部分历史，模型上下文就会缺；CopilotKit 不会替客户端补齐（除 replay 用于 UI 重建）。

---

## 4. 事件回放与 cursor

### 4.1 IntelligenceAgent 的 replay 机制（事实）

`intelligence-agent.ts`：

| 位置 | 事实 |
|---|---|
| `:119-126` | shared state：`lastSeenEventIds`（per thread）、`lastSeenEventSeqs`（per run `cpki_event_seq`） |
| `:139-151` | `ThreadSessionCursorState`：`latest` durable cursor + `delivered` 去重集合；rejoin 从 cursor 继续 |
| `:164-172` | delivered events 用 per-run 连续区间 + 少量 above/below + unnumbered id 集合，控制内存 |
| `:592-619` | `connect` join 请求带 `lastSeenEventId`（replayCursor） |
| `:924-930` | `reconnectCursor = readDurableEventId(replayCursor ?? getReconnectCursor(input))` |
| `:989-1056` | `ReplayHold` 在 replay 期间暂存事件；`replay_complete` 释放；`replay_failed` 丢弃并恢复 cursor、重试 |
| `:1340-1357` | connect 参数：`stream_mode: "connect"`, `last_seen_event_id` |
| `:1363-1377` | `getReconnectCursor` / `clearReconnectCursor`：同 thread churn 保留 cursor；thread switch 清空以全量 replay |

- replay 是 **event/connection 级** 的：按 durable event id 续传，gateway 决定 replay 内容；客户端按 run/seq 去重。
- `connectAgent` 明确移除 `verifyEvents`，因为 replay 可能跨多个 run、缺 RUN_STARTED/RUN_FINISHED（`:365-398`）。
- `replay_failed` 会丢弃已收到的部分 replay、恢复 cursor、最多重试 3 次（`:90-93`、`:1000-1035`）。
- `ReplayHold` 在 `detachActiveRun` 时丢弃未释放事件，cursor 只对已交付事件前进（`:400-408`）。

### 4.2 回放是否改变模型上下文？

**不直接改变。** 依据：

- Replay 是 IntelligenceAgent 的 connect/UI 路径，不是 `agent.runAgent` 的模型输入路径；模型输入来自下一次 run 的 `input.messages`。
- 官方文档明确 replay 不 resume framework execution、不替换框架 checkpoint。
- `compactEvents` 只压缩事件语义（见 §5），不做 token 裁剪；它也不生成新的“模型 messages”（`MESSAGES_SNAPSHOT` 是 replay 注入的 UI 消息快照）。

**边界/推断**：如果客户端用 replay 重建本地 messages 并在下一轮原样发送，压缩后的 messages 语义应与原始一致；但事件粒度、state 快照形态可能改变。若客户端错误地把压缩后的事件当成“完整历史”或丢掉旧消息，可能间接影响模型上下文；这不是 CopilotKit 的模型压缩算法。

---

## 5. AG-UI `compactEvents`：事件压缩，不是模型 token 压缩

官方文档：[Stream Compaction](https://docs.ag-ui.com/sdk/js/client/compaction)

事实（文档 + `@ag-ui/client@1.0.5` 源图 `src/compact/compact.ts`）：

- `compactEvents(events: BaseEvent[]): BaseEvent[]`：把 `TEXT_MESSAGE_START → TEXT_MESSAGE_CONTENT* → TEXT_MESSAGE_END` 合并为一个 `TEXT_MESSAGE_CONTENT`（delta 拼接）；reasoning 消息同理；tool call args 同理。
- 交错事件会移动到流结束之后，保持每个 stream 在其开始位置；不跨 `MESSAGES_SNAPSHOT` 合并 delta。
- 源码头注释还写明 state：`STATE_SNAPSHOT`/`STATE_DELTA` 会对一个 run 合并为最终 `STATE_SNAPSHOT`（`compact.ts:80-83`、`:203-204`、`:490-528`）。
- 它是“store fewer frames with same meaning”，用于持久化/导出/测试降噪；不做 token 计数、不删消息、不做摘要。

**证据差异**：AG-UI 文档 Compaction 页的 Notes 写“does not modify state events”，但 `@ag-ui/client@1.0.5` 源图实现与头注释明确会合并 state 为最终 snapshot。两者存在版本/文档偏差；本文以包源图为准，并标注该差异。

**结论**：`compactEvents` 改变的是“事件流表示”，不是“模型上下文长度”。它不能替代框架的 token 预算/摘要。

---

## 6. 用户历史是否完整保留？

### 6.1 Intelligence 托管路径（文档）

- Intelligence 记录“通过它交付的 AG-UI 事件”，用于 replay/catch-up；文档明确 “does not imply unlimited retention or recovery of history that was never recorded.”
- Thread 支持 archive（软删除）/ delete（永久删除）；delete 会移除 thread 和 history。
- Replay 可能压缩事件，不保证每个原始事件原样发送。
- 框架自己的历史/checkpoint 不被复制成 ongoing replication；历史导入是一次性 adoption，不是双写。

来源：[Threads explained](https://docs.copilotkit.ai/vue/intelligence/threads-explained)、[AG-UI Streams](https://docs.copilotkit.ai/AG-UI-Streams)、[Intelligence overview](https://docs.copilotkit.ai/intelligence/overview)。

**推断**：Intelligence 的“完整”只对“已记录且在保留期内的事件”成立；它不是框架完整历史的镜像，也不是模型上下文的完整副本。具体 TTL/配额未在公开文档给出，属于服务端策略/架构边界。

### 6.2 本地 InMemoryAgentRunner（代码，明确有上限）

`runner_in-memory.ts`：

- `maxThreads`：LRU thread 上限。
- `maxRunsPerThread`：每 thread 保留 run 的 FIFO 上限；**一个 stored message 若在最近 N 个 run 中既未被发送也未被产生，会随 run 一起被丢弃**（`:30-35`、`:1295-1345`、`:435-455`）。
- `maxBytes`：跨 thread 的近似字节上限，只通过驱逐其他 LRU 非运行 thread 实现；**不会裁剪当前/刚追加 thread 自身**（`:36-53`、`:620-644`）。
- `messagesSnapshot` 是 thread 级合并历史，独立于 run FIFO；`appendRun` 把它与 run 事件解耦（`:669-697`）。
- replay 时把 `compactEvents(allHistoricEvents)` 后，在最后一个 terminal 前插入 `MESSAGES_SNAPSHOT`（先清空普通 messages，再放 snapshot），保证 replay 的消息顺序与存储历史一致（`:1305-1339`）。

结论：**本地 fallback 的用户历史有明确上限，不是无限完整**；Intelligence 托管路径的保留策略由其服务端决定，公开文档只承诺“记录并 replay 已记录事件”。

---

## 7. 框架 checkpointer / session 与 CopilotKit 的责任边界

### 7.1 官方文档（事实）

- “Keep your durable LangGraph checkpointer or deployment configured. For ADK, keep your durable session service configured.”
- “Replaying recorded AG-UI history does not resume framework execution from a checkpoint.”
- “Threads in Intelligence are separate from native framework session or checkpoint stores.”
- “CopilotKit thread lifecycle actions do not mutate the native ADK session store.”

### 7.2 代码证据

- `handlers/intelligence/run.ts` 只做 CopilotKit thread 的 `getOrCreateThread`、thread lock（Redis 锁）、join token、`backendThreadId`；把 `agent.threadId = backendThreadId` 交给 agent（`runner_intelligence.ts:764-769`）。没有 checkpointer/session 读写。
- `intelligence-langgraph` 适配器：README 明确 “wrapper owns invocation state outside LangGraph checkpoints”；`middleware.ts:14` 注释同上。它只注入 skills catalog/tools，不接管 LangGraph state/checkpoint。
- `intelligence-adk-python` README：adapter “stores no UUID, snapshot, or lock in session state or event deltas”；completed tool output is ordinary model history and can be persisted by host framework. It only adds skills tools.

**结论**：LangGraph/ADK 的摘要、checkpoint、session 恢复由框架负责；CopilotKit 只传 `threadId`/events，不替框架做上下文压缩或 checkpoint 恢复。

---

## 8. CopilotKit 的 “User Memories” 是什么

`packages/core/src/memory.ts` 是 **Intelligence User Memories** 的客户端，不是模型上下文压缩器：

- `MemoryKind = "topical" | "episodic" | "operational"`；`MemoryScope = "user" | "project"`（`:76-79`）。
- `recall(query, {limit, scope})` 调 `POST {runtimeUrl}/memories/recall`，返回带 relevance score 的 memories（`:573-580`、`:844-850`）。
- 支持 list/subscribe/realtime、create/update/delete；runtime 侧 `/memories` 路由映射到 app-api `/api/memories`（`:40-60`）。
- Runtime 通过 `attachIntelligenceEnterpriseLearning` 把 **MCP Memory 工具**挂到 agent（`shared/agent-utils.ts:240-319`）；由模型决定是否调用 recall/store。
- 没有自动把 memories 拼进 system prompt、自动摘要对话或裁剪 messages 的代码。

**结论**：User Memories 是“长期用户/项目记忆的显式工具面”，不是自动 model-context compaction；它可能间接影响模型上下文，但只在模型主动调用工具时。

---

## 9. 证据 / 推断分栏

| 结论 | 证据（源码/文档） | 推断/边界 |
|---|---|---|
| CopilotKit runtime 把完整 input.messages 交给 agent | `handle-run.ts:126`；`runner_intelligence.ts:764-769` | 模型是否用完由 agent 框架决定；CopilotKit 不裁剪 |
| Intelligence 只持久化新增消息 | `intelligence/run.ts:291-318`；`runner_intelligence.ts:729-753` | message.id 去重；不是模型上下文裁剪；若客户端只发部分历史，持久化也只看到部分 |
| CopilotKit 没有输入 token 预算/trim | `runtime-agent-index.ts:1463-1540`（仅 `maxOutputTokens`）；全 runtime grep 无 trim/token budget 逻辑 | “没有”基于 v1.92.0 源码检索；服务端闭源策略未知 |
| 模型上下文压缩由框架负责 | 官方 Threads/AG-UI Streams 文档明确；LangGraph/ADK 文档要求保留 checkpointer/session | CopilotKit 代码只透传 threadId/events；具体摘要算法在框架 |
| 用户可见历史由 Intelligence 事件流负责 | 文档：AG-UI stream 记录/replay；`intelligence-agent.ts` replay cursor | 记录的是“已交付事件”；保留期/配额是服务端策略，公开文档未给 TTL |
| replay 可压缩事件、不保证原始事件逐字重发 | 文档明说；`compactEvents` 源码 `ag-ui-compact.ts:92+`；`runner_in-memory.ts:1311-1339` | 压缩语义等价；不直接改模型上下文 |
| `compactEvents` 不做 token 裁剪/摘要 | 源码只合并 START/CONTENT/END、state snapshot；没有 tokenizer/summary | 文档 Notes 关于 state 的说法与 1.0.5 源图不一致，需版本注意 |
| 本地 in-memory 历史有上限 | `runner_in-memory.ts:28-53`、`:435-455`、`:620-697` | `maxRunsPerThread` 会丢旧消息；`maxBytes` 只驱逐其他 thread |
| LangGraph checkpoint 由框架负责 | 文档；`intelligence-langgraph` README:34；`middleware.ts:14` | CopilotKit skills middleware 不接管 graph state |
| ADK session 由框架负责 | 文档；ADK README:33-35 | 适配器不写 session snapshot/lock |
| User Memories 不是自动压缩 | `memory.ts:76-79/573-580`；`shared/agent-utils.ts:240-319` | 通过 MCP 工具显式调用；模型不调用就不进入上下文 |
| replay 不 resume framework execution | 文档明确 | 代码只 replay 事件；框架恢复需自己的 checkpoint |
| 用户历史“完整” | 文档：记录已交付事件、archive/delete、replay 压缩；本地 runner 有上限 | “完整”不是无限保留/框架历史镜像；服务端保留策略未知 |

---

## 10. 对当前项目（模型记忆压缩与 UI 历史分离）的可借鉴点（推断）

> 以下是基于本调研的工程建议，不是 CopilotKit 官方承诺。

1. **明确三层职责**：模型上下文（谁压缩、预算多少）、用户可见事件历史（谁持久化/replay）、框架执行状态（checkpoint/session）。CopilotKit 的分层是“框架管模型上下文，Intelligence 管事件交付”，本项目可沿用同样的边界，避免把 UI 历史压缩当成模型记忆压缩。

2. **不要让 UI 事件压缩改变模型输入语义**：`compactEvents` 只合并流事件、生成 state 快照；本项目若做事件压缩，应保证 messages/parts 的语义与顺序不变，并明确它不影响 token 预算。

3. **每次 run 的模型 messages 与持久化 messages 分开**：CopilotKit 用 `input.messages`（完整）给 agent，用 `persistedInputMessages`（新增）写平台。本项目已有 transcript/outbox 与模型记忆，可借鉴“模型输入完整、持久化去重”的双通道，避免重复写历史。

4. **replay cursor 与事件 id 独立于模型上下文**：用 durable event id / seq 做 replay 续传与去重；不要用模型 token 或消息数当 replay 游标。CopilotKit 的 `lastSeenEventId` + per-run `cpki_event_seq` 是清晰范例。

5. **框架 checkpoint 不外包**：如果接入 LangGraph/ADK，保留其 checkpointer/session；UI 历史 replay 只恢复展示，不承担执行恢复。本项目的权威快照/outbox 与框架 checkpoint 应明确分工，避免“replay 即恢复”的误解。

6. **用户记忆用显式工具/检索，不自动塞上下文**：CopilotKit User Memories 通过 MCP 工具让模型主动 recall；本项目若引入长期记忆，建议显式检索 + 可控注入，而不是每轮自动拼接全部记忆导致 token 膨胀。

7. **本地 fallback 必须有明确保留上限**：CopilotKit in-memory runner 用 `maxThreads/maxRunsPerThread/maxBytes`；本项目若有无外部存储的本地模式，也应明确上限与淘汰语义，不能宣称“完整历史”。

8. **版本差异要写清**：AG-UI 文档与 1.0.5 源图在 `compactEvents` 对 state 的处理上不一致；本项目引用外部协议/库时应 pin 版本并把“源码行为 vs 文档承诺”分开记录。

---

## 11. 参考 URL 汇总

CopilotKit 源码（tag `v1.92.0`）：

- Runtime run 入口：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/handlers/handle-run.ts>
- Intelligence run：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/handlers/intelligence/run.ts>
- Intelligence runner：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/runner/intelligence.ts>
- In-memory runner：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/runner/in-memory.ts>
- Intelligence agent / replay：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/core/src/intelligence-agent.ts>
- User Memories：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/core/src/memory.ts>
- Memory 附加策略：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/runtime/src/v2/runtime/handlers/shared/agent-utils.ts>
- LangGraph Intelligence：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/intelligence-langgraph/src/middleware.ts>
- ADK Intelligence README：<https://github.com/CopilotKit/CopilotKit/blob/v1.92.0/packages/intelligence-adk-python/README.md>

AG-UI：

- Compaction 文档：<https://docs.ag-ui.com/sdk/js/client/compaction>
- `@ag-ui/client@1.0.5` 包：<https://unpkg.com/@ag-ui/client@1.0.5/>
- 源图（内含 `src/compact/compact.ts`）：<https://unpkg.com/@ag-ui/client@1.0.5/dist/index.js.map>
- AG-UI release `release/2026-12-08`：<https://github.com/ag-ui-protocol/ag-ui/releases/tag/release/2026-12-08>

CopilotKit 文档：

- Intelligence overview：<https://docs.copilotkit.ai/intelligence/overview>
- AG-UI Streams：<https://docs.copilotkit.ai/AG-UI-Streams>
- AG-UI Streams & Framework Threads：<https://docs.copilotkit.ai/vue/intelligence/threads-explained>

---

## 12. 一句话总结

**CopilotKit 不做模型上下文压缩：它把完整 messages 交给框架/模型，自己只负责 AG-UI 事件的持久化、replay 和用户可见历史；Intelligence 的事件压缩（`compactEvents`）是语义等价的事件表示压缩，不是 token 摘要；LangGraph/ADK 的摘要、checkpoint、session 仍由框架负责。**
