# LangGraph SDK `useStream`：消息状态、历史、重连与断点恢复（一手资料调研）

- 调研日期：2026-12-11（Asia/Shanghai）
- 身份：DeepSeek/deepseek-flash，agentId=agent-398（Node 一条式 self-check 已通过）
- 边界：仅只读联网/源码审阅；未修改项目代码/测试/配置/服务/git，未派 agent。
- 版本锚点（源码）：
  - `langchain-ai/langgraphjs` `main` @ `d4a2ca0463e7b5225e84af4050b7e38d3ab4300e`（2026-12-11 12:00 UTC）；最近发布 `@langchain/langgraph@1.7.9`、`@langchain/react@1.3.1`（2026-12-10）。
  - 对照实现：`vercel/ai` @ `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（2026-12-11 00:55 UTC）；最近发布 `ai@6.0.346`。
- 说明：LangGraph 的 React `useStream` 源码当前位于 `libs/sdk/src/react/`（`@langchain/langgraph-sdk/react`）；v1 包 `@langchain/react` 在其上封装。下文行号均指上述 commit 的文件。

## 0. 一手证据清单（URL / 文件 / 行范围）

| 编号 | 证据 | URL |
|---|---|---|
| S1 | `useStream` 分流 LGP/custom | `libs/sdk/src/react/stream.tsx:26-55` | https://github.com/langchain-ai/langgraphjs/blob/d4a2ca0463e7b5225e84af4050b7e38d3ab4300e/libs/sdk/src/react/stream.tsx |
| S2 | 历史读取：`getState`（limit=false）或 `getHistory(limit=10)` | `libs/sdk/src/react/stream.lgp.tsx:76-85` | https://github.com/langchain-ai/langgraphjs/blob/d4a2ca0463e7b5225e84af4050b7e38d3ab4300e/libs/sdk/src/react/stream.lgp.tsx |
| S3 | 历史读取竞态：latestRead 胜出 | 同上 `:120-166` | 同上 |
| S4 | `getMessages(values)` 从 state 的 `messagesKey` 取消息 | 同上 `:342-347` | 同上 |
| S5 | `historyValues = threadHead.values ?? initialValues`；`values = stream.values ?? historyValues` | 同上 `:410-413`、`:935` | 同上 |
| S6 | `joinStream(runId,lastEventId,{checkpointId})` 调 `client.runs.joinStream` | 同上 `:797-869` | 同上 |
| S7 | `reconnectOnMount`：runId 存 `lg:stream:${threadId}`；历史加载完成后自动 join（带 checkpointId） | 同上 `:878-925` | 同上 |
| S8 | `updates` 只进回调；`values` 整体替换 stream values；`messages` 事件为 tuple | `libs/sdk/src/ui/manager.ts:825-900`、`:927-1035`、`:1040-1102` | https://github.com/langchain-ai/langgraphjs/blob/d4a2ca0463e7b5225e84af4050b7e38d3ab4300e/libs/sdk/src/ui/manager.ts |
| S9 | 消息按 id 落位/删除、REMOVE_ALL sentinel；重放按 id 重置 chunk | 同上 `:705-737`；`libs/sdk/src/ui/messages.ts:115-169` | 同上；https://github.com/langchain-ai/langgraphjs/blob/d4a2ca0463e7b5225e84af4050b7e38d3ab4300e/libs/sdk/src/ui/messages.ts |
| D1 | 官方 stream modes：values=每步完整状态；updates=每步增量（可多条）；messages=token tuple | https://docs.langchain.com/oss/javascript/langgraph/streaming | 同左 |
| D2 | Checkpointer：thread/checkpoint/super-step；`getState` 最新、`getStateHistory` 最新在前；checkpoint_id 决定 resume/replay | https://docs.langchain.com/oss/javascript/langgraph/checkpointers | 同左 |
| D3 | Join & stream：`runs.joinStream(threadID,runId)`；**join 前输出不缓冲**；thread stream 支持 `Last-Event-ID` 续传 | https://docs.langchain.com/langsmith/streaming | 同左 |
| D4 | `useStream` 选项：`fetchStateHistory`（true=10 条/false=仅最新）、`reconnectOnMount`、`thread`、`initialValues` | https://reference.langchain.com/javascript/langchain-langgraph-sdk/react/UseStreamOptions | 同左 |
| D5 | `useStream` 返回：`values`、`messages`、`isLoading`、`joinStream`、`thread state` 等 | https://reference.langchain.com/javascript/langchain-langgraph-sdk/react/useStream | 同左 |
| C1 | 对照：AI SDK `useChat` 单一 `messages` 数组；流式消息写回同一数组 | `packages/react/src/use-chat.ts:164-198,333-361`；`packages/ai/src/ui/chat.ts:381-386,585,1400-1413` | https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/react/src/use-chat.ts；https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/ui/chat.ts |
| C2 | 对照：resume 复用 `resumableStreamState`，重放按 messageId 重置 | `packages/ai/src/ui/chat.ts:1320-1345,1418-1426`；`packages/react/src/use-chat.ts:63-65,348` | 同上 |

## 1. `useStream` 的渲染状态来自哪里

| 结论 | 一手证据 | 推断/边界 |
|---|---|---|
| 渲染状态是**一个 state 对象 + 一个 stream 句柄**的叠加：`values` 优先取当前 stream 的 values，否则取历史 thread head 的 values。 | S5（`stream.lgp.tsx:410-413,935`）；D5 | `values` 不是消息数组的独立副本，而是图状态；`messages` 是由 `values[messagesKey]` 派生。 |
| 历史来源是 thread state：`fetchStateHistory=false` 只取最新 `getState`，true/number 取 `getHistory(limit)`（默认 10）。 | S2；D4 | 历史不是前端自建 transcript，而是服务端 checkpoint 快照。 |
| `messages` 从 `values` 的 `messagesKey`（默认 `messages`）读取；不是另一份数组。 | S4；S5 | 渲染层只消费 `stream.messages`（由 manager 从 values 中 messages 派生）。 |

## 2. 历史与实时 stream 如何汇入同一消息结构

| 结论 | 一手证据 | 推断/边界 |
|---|---|---|
| 历史消息：`getMessages(historyValues)`；实时 token：`messages` 流事件是 `[message_chunk, metadata]` tuple，按 **message id** 累加 chunk。 | S4；S8（`manager.ts:1040-1102`）；S9（`messages.ts:119-169`） | 不是“历史数组 + 实时数组”两套拼接；chunk 管理器只保留按 id 的累积，最终写回 values 的 messages 数组。 |
| 写回方式：按 id 在 messages 数组中查找并 `messages[index] = msgDict`（找不到则追加）；`remove` 按 id 删除；`REMOVE_ALL_MESSAGES` 清空。 | S9（`manager.ts:705-737`） | 位置由 id 决定，不由到达顺序决定；这正是“重复/迟到帧不产生第二张消息卡”的机制。 |
| 重放（reconnect/join 从 run 起点）时，同一 id 的 chunk **先清空再重建**，避免与旧 chunk 拼接。 | S9（`messages.ts:115-145`，`startReplay`/`replaying.delete`） | 若缺少该 reset，重放会把同一消息的 token 追到旧内容后面，形成重复文本。 |
| `metadata` 事件视为新 attempt：重置 replay、把 stream values 回退到 attempt 起点。 | S8（`manager.ts:690-710`） | 用于多次 attempt/重连续传时避免半截 values 污染。 |

## 3. `values` 快照与 `updates` 增量的区别和顺序保障

| 结论 | 一手证据 | 推断/边界 |
|---|---|---|
| `values` = 每步（super-step）后的**完整 state**；`updates` = 每步的**节点增量**，同一步多节点会分别推送。 | D1（Stream modes 表）；S8 | `values` 是权威快照，`updates` 是观察/回调面。 |
| SDK 中 `updates` 只触发 `onUpdateEvent` 回调，不直接覆盖 `values`；`values` 事件才整体替换 stream values。 | S8（`:825-900` vs `:927-1035`） | UI 的 canonical state 只由 values（+ messages 增量投影）驱动，避免用节点增量拼完整状态。 |
| 顺序：收到 `values` 前先 `messages.flush()`，把待重解析的 tool-call 消息落定，避免随后 values 里的 messages 被旧 chunk 覆盖。 | S8（`:927-960` 注释 "Publish any pending re-parse first, so it can't later overwrite the messages in these values"） | 消息增量与 values 快照交汇时，以 values 为准，但先 flush 保证同一 id 的最新内容不被旧解析覆盖。 |
| 多次 attempt：`metadata` 事件出现且已有事件时，重置 messages replay 与 values 起点。 | S8（`:690-710`） | 重连/重试不应把上一 attempt 的半截 values 当作本 attempt 的基线。 |

## 4. 刷新后 `getMessages` / thread state 与 `joinStream` 如何配合

| 结论 | 一手证据 | 推断/边界 |
|---|---|---|
| `reconnectOnMount` 在 onRunCreated 时把 runId 写入 `sessionStorage` 的 `lg:stream:${threadId}`；挂载后若存在且历史已加载，自动 `joinStream(runId, undefined, {checkpointId})`。 | S7（`stream.lgp.tsx:878-925`）；D4 | 刷新后先以 thread state 恢复历史，再按 checkpoint/run 接续；不是先拼一个本地 transcript。 |
| 手动 `joinStream(runId, lastEventId, {checkpointId})` 调 `client.runs.joinStream`；默认 `lastEventId="-1"`，SDK 以 `isReplaying` 标记重放。 | S6（`:797-869`） | checkpointId 用于把 join 锚定在历史 head 对应的检查点。 |
| 官方 REST 语义：`runs.joinStream` **不缓冲** join 前的输出；thread stream 才支持 `Last-Event-ID` 续传（`-` 从头重放）。 | D3 | 因此“刷新后不丢”依赖 thread state/checkpoint 补齐 join 前内容，而不是指望 join 回放全部历史。 |
| Thread state：checkpointer 在每 super-step 存 checkpoint；`getState` 取最新，`getStateHistory` 最新在前；`thread_id + checkpoint_id` 决定新输入、续跑、replay。 | D2 | 恢复的权威基线是 checkpoint，不是前端镜像或到达顺序。 |

## 5. 是否允许“当前 run 由另一套 transcript 消息数组拼接”

| 结论 | 一手证据 | 推断/边界 |
|---|---|---|
| **不允许**作为 canonical 结构。LangGraph 的 messages 由 `values[messagesKey]` 派生，实时 chunk 按 id 写回同一数组；历史/实时/重连共用同一个 messages 列表。 | S4/S5/S9（`manager.ts:705-737`） | 第二套 transcript 只能作为 UI 缓存，必须能无损归并到 canonical messages（按 id），不能并行决定顺序。 |
| 自定义历史（`options.thread`）也要求同形 `ThreadState`（含 `values`），仍是同一 `messagesKey` 契约。 | D4（`thread` 选项）；S5 | “外部 thread”是数据源替换，不是第二套消息结构。 |
| 重放时同一 id 的 chunk 会 reset，而不是追加。 | S9（`messages.ts:115-145`） | 如果项目自己维护第二数组并“按到达顺序追加”，会直接把重复/迟到帧变成重复文本。 |

## 6. 可借鉴与不能直接照搬的边界

**可借鉴（模式级）**
1. **单一 canonical state**：messages 从 `values[messagesKey]` 派生；实时 token 按 id 写回同一数组（S4/S9）。
2. **值/增量分层**：`values` 快照驱动 UI state；`updates` 只作回调/观察，不直接拼状态（S8/D1）。
3. **消息 tuple + id-keyed chunk 管理**：`[chunk, metadata]`，同 id 累积、重放 reset、remove/remove-all 按 id（S8/S9）。
4. **历史— checkpoint—join 三段式**：先读 thread state（最新/历史），再以 checkpointId join run；刷新重连等待历史加载完成（S2/S6/S7/D2/D3）。
5. **runId 持久化到 sessionStorage**：`lg:stream:${threadId}`，挂载自动 join（S7）。

**不能直接照搬**
1. LangGraph Agent Server 协议（threads/runs/checkpoints、SSE 事件名、`messages` tuple）与本项目自有 session/run store 不同，不能整体替换。
2. `runs.joinStream` 不缓冲 join 前输出（D3）：必须自己保证 checkpoint/历史可补齐，不能假设 join 会补全。
3. 依赖服务端稳定 message id 与 checkpoint_id；若本项目 id 不稳定，id-keyed 写回会失效。
4. subagents/branch/time-travel 等能力不是恢复所需，不应为“对齐”引入。
5. 不应把 LangGraph 的“values 里含完整 messages”直接等价成前端再存一份 transcript；其本质仍是单一 state。

## 7. 对当前“双源乱序”的启示

| 启示 | 依据 | 对本项目的含义（推断） |
|---|---|---|
| 快照优先、增量只补快照之后 | S5/S8；D2 | 历史/镜像作为快照整体替换；live 只应用严格大于 coveredSeq 的增量，低号/重复丢弃。 |
| 消息按稳定 id/seq 落位，不按到达顺序 append | S9；D1 | 当前若把 history 与 live 两个数组按到达序拼接，会复现“乱序/重复成两条”的问题。 |
| 重连必须 reset 而非追加 | S9（replay reset） | join/刷新时应从 checkpoint 重建该消息的 chunk，再续接；不能把新帧追到旧半截后。 |
| join 前缺口由 checkpoint 补齐，不指望 join 回放 | D3 | 刷新恢复要先拿权威 thread state/checkpoint，再 join；与“先读历史、后接流”的现有方向一致。 |
| 单一 messages canonical，UI 缓存只能派生 | S4/S5 | 不应保留“第二套 transcript 决定顺序”的路径；镜像/草稿只能是 canonical state 的投影或待合并输入。 |

## 8. 对照实现：Vercel AI SDK `useChat`（一手源码）

| 维度 | 证据 | 观察 |
|---|---|---|
| 消息状态 | `packages/ai/src/ui/chat.ts:381-386`、`:585` | `Chat` 只有一个 `state.messages`；`set messages` 直接替换该数组。 |
| 流式写入 | `chat.ts:1400-1413` | 流式消息通过 `pushMessage`/`replaceMessage` 写回**同一个** messages 数组（按原 assistant message id 替换）。 |
| 恢复 | `chat.ts:1320-1345`、`:1418-1426`；`use-chat.ts:63-65,348` | `resume-stream` 复用 `resumableStreamState`；重放按 messageId 重置状态，不创建第二 transcript。 |
| 结论 | C1/C2 | 与 LangGraph 同构：单一消息数组 + id/状态复用；差异在传输协议与持久化层（AI SDK 依赖 transport 的 resumable stream，而非 thread checkpointer）。 |

## 9. 五条核心结论

1. **渲染状态来自单一 canonical state**：`values` 优先当前 stream，否则历史 thread head；`messages` 从 `values[messagesKey]` 派生（S5/S4）。
2. **历史与实时汇入同一消息结构**：历史 `getMessages(values)`，实时 `messages` tuple 按 message id 累积并写回同一数组；重复/重放按 id reset，不追加（S9）。
3. **values 是权威快照，updates 只是增量回调**：UI state 只由 values（+消息投影）驱动；values 前先 flush messages，避免旧解析覆盖快照（S8/D1）。
4. **刷新恢复 = 历史/checkpoint 先行 + join 续接**：`reconnectOnMount` 存 runId，历史加载后带 checkpointId join；join 前输出不缓冲，缺口靠 thread state/checkpoint 补（S2/S6/S7/D3）。
5. **不允许第二套 transcript 决定顺序**：LangGraph 与 AI SDK 都只有一个 messages 数组；本项目应把镜像/历史当快照、live 当锚点后的增量，按 id/seq 落位，禁止按到达序拼接。

## 10. 限制与未验证

- 官方文档页面随站点更新，未绑定 commit；源码结论均以 `d4a2ca0`/`79c87ff` 为准。
- 未运行任何 LangGraph/AI SDK 代码，未验证本项目实际数据；以上“对本项目含义”均为推断。
- 只补充一个对照实现（AI SDK `useChat`），按要求不扩散数量。
