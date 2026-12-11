# CopilotKit / AG-UI 消息快照、事件流与刷新/重连恢复调研

> 调研日期：2026-12-11。只读官方仓库与官方文档，未修改任何项目代码/测试/配置，未运行测试，未派 agent。
>
> 一手代码版本：
> - `CopilotKit/CopilotKit` @ `e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe`（2026-12-11，main；无 tag 引用）
> - `ag-ui-protocol/ag-ui` @ `e7a89e1d02d1c4986125d56321c8984b70986b08`（2026-12-08，release/next 合入；无 tag 引用）
>
> 说明：以下“文件:行范围”均指上述 commit 的 GitHub 文件；官方文档链接为 2026-12-11 实际抓取页面。

## 0. 结论速览

| # | 问题 | 一手结论 |
|---|---|---|
| 1 | `MESSAGES_SNAPSHOT` 与增量事件如何维护同一消息数组 | 只有一份 `agent.messages`；文本/工具事件按 `messageId`/`toolCallId` 增量写入；`MESSAGES_SNAPSHOT` 作为**事件**按 id 合并/补齐/替换，不是第二份数组 |
| 2 | 当前消息渲染是否直接消费该数组 | 是。`CopilotChat` 用 `useAgent` 绑定 `agent.messages` 到视图；`useAgent` 在 messages 变化时触发重渲染 |
| 3 | 刷新/重连是权威快照还是 history/event replay，如何防重/保序 | CopilotKit/Intelligence 走**AG-UI 事件历史 replay**（`connectAgent`），不是独立“读快照”接口；fresh thread 清空后全量 replay，同 thread churn 保留本地并用 `lastSeenEventId` 追赶；事件按到达顺序单队列应用，按 message id 合并、tool result 重配 |
| 4 | `STATE_SNAPSHOT` 与 `MESSAGES_SNAPSHOT` 职责是否不同 | 完全不同：前者替换 `agent.state`（后接 `STATE_DELTA` JSON Patch），后者更新 `agent.messages`；回调与数据结构均分开 |
| 5 | 官方是否已有中断恢复，还是只有协议基础 | 协议层已定义 interrupt/resume（`RUN_FINISHED` interrupt outcome + 新 run 的 `resume` 数组）；CopilotKit 有 connect/replay 参考实现与 Intelligence 持久化，但“进程重启后恢复执行”仍依赖框架持久化，replay 不等于恢复执行 |
| 6 | 对当前 run 被 history 与 uiSnapshot 双源影响的启示 | 不应让两个独立读口同时拥有同一 run 的权威 parts；应像 AG-UI 一样只有一份消息事实 + 一个 cursor/合并语义，snapshot 作为事件/覆盖点而非第二事实源 |

---

## 1. MESSAGES_SNAPSHOT 与增量事件如何维护同一消息数组

### 一手证据

- AG-UI 客户端只有一个消息数组：`AbstractAgent.messages`（[agent.ts:121](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/agent/agent.ts#L121-L121)）。
- 事件应用器把 `agent.messages` 复制成工作数组 `messages`，所有事件在这一份数组上归约（[apply/default.ts:698-712](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L698-L712)）；应用完成后把 mutation 的 `messages` 赋回 `agent.messages` 并触发 `onMessagesChanged`（[agent.ts:583-605](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/agent/agent.ts#L583-L605)）。
- 文本增量：
  - `TEXT_MESSAGE_START` 按 `messageId` 找已有消息；不存在则创建并 push（[default.ts:839-907](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L839-L907)）。
  - `TEXT_MESSAGE_CONTENT` 把 `delta` 追加到同 id 消息的 `content`（[default.ts:909-956](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L909-L956)）。
  - `TEXT_MESSAGE_END` 合并末帧元数据并触发 `onNewMessage`（[default.ts:957-1010](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L957-L1010)）。
- 工具调用增量：
  - `TOOL_CALL_START` 通过 `parentMessageId` 找父 assistant 消息；找不到/冲突时创建新 assistant 消息，再把 tool call 挂到父消息或独立消息（[default.ts:1015-1116](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1015-L1116)）。
  - `TOOL_CALL_ARGS` 追加参数字符串；同一 tool call 的重复/后续流有替换语义（[default.ts:1117-1183](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1117-L1183)）。
  - `TOOL_CALL_END` 完成并合并元数据（[default.ts:1184-1256](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1184-L1256)）。
- `MESSAGES_SNAPSHOT` 不是“整段替换数组”：
  - 对快照消息先 `structuredClone`，按 `messageId` 建 map（[default.ts:1462-1490](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1462-L1490)）。
  - 匹配 id 的消息**更新已有条目**；快照中新增 id 追加；客户端独有的 `activity`/`reasoning` 在快照未声明对应角色时保留；快照显式携带该角色时按该角色权威替换（[default.ts:1490-1564](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1490-L1564)）。
  - tool result 与 tool call 的配对经 `snapshotToolCallPlacements` 与 `keepToolResultsWithCalls` 修复/保序（[default.ts:191-419](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L191-L419)）。
- `MessageLookup` 用 message id / toolCallId 建索引，事件按 id 定位而不是每次全量扫描（[message-lookup.ts:1-159](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/message-lookup.ts#L1-L159)）。
- 官方文档明确定义 `MESSAGES_SNAPSHOT` 是“完整消息历史”，用于初始化/断连后同步；增量事件是 Start→Content→End 的流式路径（[Messages](https://docs.ag-ui.com/concepts/messages)）。

### 推断/要点

- `MESSAGES_SNAPSHOT` 与增量事件不是两套状态：快照和增量都作用在同一 `messages` 数组，靠稳定 `messageId`/`toolCallId` 对齐。
- 快照的“完整”不等于“无条件清空本地”：客户端独有 role（activity/reasoning）有专门保留规则；tool result 会重新配对。实现语义比“replace all”更细。
- 这解释了为什么 AG-UI 客户端不需要“history 数组 + snapshot 数组”的双读：只有一个数组和一个 reducer。

---

## 2. 当前消息渲染是否直接消费该数组

### 一手证据

- CopilotKit `CopilotChat` 文档：组件在 mount 时调用 `useAgent`，并把 agent 的 `messages`、`isRunning`、suggestion 状态绑定到 `CopilotChatView`（[CopilotChat](https://docs.copilotkit.ai/reference/v2/components/CopilotChat)）。
- `useAgent` 文档：返回 AG-UI `AbstractAgent`，在 agent 的 state、messages、执行状态变化时触发重渲染；示例直接读取 `agent.messages.length`（[useAgent](https://docs.copilotkit.ai/reference/v2/hooks/useAgent)）。
- CopilotKit Thread 文档：读取当前对话用 `useAgent().agent.messages`，修改用 `agent.setMessages(...)`/`agent.addMessage(...)`（[Thread & History Lifecycle](https://docs.copilotkit.ai/threads-lifecycle)）。
- AG-UI 客户端把 reducer 产生的 `messages` 赋回 `agent.messages` 并触发 `onMessagesChanged`（[agent.ts:583-605](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/agent/agent.ts#L583-L605)）。

### 推断/要点

- 官方参考渲染路径直接消费 `agent.messages`，没有再维护一份独立的“展示消息数组”作为事实源。
- 因此 `MESSAGES_SNAPSHOT` 只要正确更新 `agent.messages`，UI 自然重渲染；不需要也不应该再引入第三个消息源。

---

## 3. 刷新/重连：权威快照还是 history/event replay，如何防重复和保序

### 一手证据

- CopilotKit `connectAgent` 的 hydration 入口调用 `agent.connectAgent(...)`；文档明确：传入 explicit `threadId` 时，客户端设置 `agent.threadId` 并调用 `connectAgent()`，把该 thread 的持久化**事件历史** replay 到 UI（[Thread & History Lifecycle](https://docs.copilotkit.ai/threads-lifecycle)）。
- `run-handler.ts` 明确区分：
  - **fresh thread restore**（threadId 变化）：清空 `agent.messages`/`agent.state`，清 replay/reconnect cursor，然后全量 replay（[run-handler.ts:659-687](https://github.com/CopilotKit/CopilotKit/blob/e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe/packages/core/src/core/run-handler.ts#L659-L687)）。
  - **same-thread churn reconnect**：保留本地 messages/state，gateway 从 `lastSeenEventId` 继续，而不是重放完整历史（[run-handler.ts:652-660](https://github.com/CopilotKit/CopilotKit/blob/e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe/packages/core/src/core/run-handler.ts#L652-L660)）。
- Intelligence 文档：按 AG-UI **事件**记录 thread；reconnecting client 用 replay cursor 追赶 missed events；后台 run 不因浏览器断连自动停止；重开 thread 可继续接收 replay 后的新事件。它明确选择“event replay”而不是“只存 message snapshot”，理由是 catch-up 和交互历史重建（[AG-UI Streams & Framework Threads](https://docs.copilotkit.ai/intelligence/threads-explained)）。
- `connect-replay.ts` 的 `connect()` 是 thread 历史 replay 路径：可连续包含多个历史 run（含历史 `RUN_ERROR` 后再 `RUN_STARTED`），因此**刻意不做单 run 的 `verifyEvents`**；用 `coalesce` 把大量 replay 事件合并为一次更新（[connect-replay.ts:100-248](https://github.com/CopilotKit/CopilotKit/blob/e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe/packages/core/src/utils/connect-replay.ts#L100-L248)）。
- `ReplayHold` 把 replay 事件先缓存，再按**到达顺序**同步一次性释放，避免长 thread 逐事件渲染（[replay-hold.ts:1-78](https://github.com/CopilotKit/CopilotKit/blob/e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe/packages/core/src/utils/replay-hold.ts#L1-L78)）。
- 顺序/幂等：
  - `applyInOrder` 用单队列按到达顺序串行应用事件（[apply-in-order.ts:1-94](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/apply-in-order.ts#L1-L94)）。
  - 消息按 `messageId` 定位/更新；快照按 id 合并；tool result 通过 `keepToolResultsWithCalls` 重新配对；`MessageLookup` 提供 id 索引。
  - 客户端没有“消息 seq 取 max”的全局锚点；reconnect cursor 是 transport 层的 `lastSeenEventId`（[run-handler.ts:321](https://github.com/CopilotKit/CopilotKit/blob/e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe/packages/core/src/core/run-handler.ts#L321-L321)）。

### 推断/要点

- 官方路径是 **event replay + cursor catch-up**，不是“另开一个 GET 快照接口并把它当权威”。
- 防重复靠稳定 id 合并/替换 + 单队列顺序 + `keepToolResultsWithCalls` 重配；fresh 与 same-thread 有明确分界，避免每次 reconnect 都清空重放。
- `MESSAGES_SNAPSHOT` 可以是 replay 流中的事件，但 replay 本身是历史事件流，不是独立快照存储。

---

## 4. STATE_SNAPSHOT 与 MESSAGES_SNAPSHOT 职责是否不同

### 一手证据

- `STATE_SNAPSHOT` 事件：用 `snapshot` **整体替换** `agent.state`（[default.ts:1392-1420](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1392-L1420)）。
- `STATE_DELTA`：对 `agent.state` 应用 RFC 6902 JSON Patch（[default.ts:1421-1461](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1421-L1461)）。
- `MESSAGES_SNAPSHOT`：按 id 更新/追加/保留 `agent.messages`（[default.ts:1462-1564](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/apply/default.ts#L1462-L1564)）。
- 订阅回调分开：`onStateSnapshotEvent` 与 `onMessagesSnapshotEvent`（[subscriber.ts:161-169](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/agent/subscriber.ts#L161-L169)）。
- 官方 Events 文档：`StateSnapshot` 是 agent state 的完整快照；`MessagesSnapshot` 是“conversation transcript”的完整历史，明确“Unlike the general state snapshot”（[Events](https://docs.ag-ui.com/concepts/events)）。

### 推断/要点

- `STATE_SNAPSHOT`/`STATE_DELTA` 管 **agent state**（任意 JSON 业务状态），`MESSAGES_SNAPSHOT` 管 **消息数组**；两者不能互相替代。
- 因此不能把“messages snapshot”当成“state snapshot”或反之；也不能用 state 的 JSON 承载消息数组来绕开 `MESSAGES_SNAPSHOT`。
- 对自研协议的直接含义：如果既有 `uiSnapshot` 又另有 `history`，需要明确它们分别对应“projection/state”还是“messages”，不能都叫“权威快照”。

---

## 5. 官方是否已有中断恢复，还是只有协议基础

### 一手证据

- AG-UI 规范已定义 **interrupt/resume**：
  - `RUN_FINISHED` 可带 `outcome: { type: "interrupt", interrupts: [...] }`；interrupted run 是已关闭的 run，继续要靠**新 run**，其 `RunAgentInput.resume` 数组逐条回答 interrupt（[Interrupts and Resume](https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume)）。
  - consumer 必须覆盖所有 interrupt；新 run 保持同 `threadId`、累积消息和 state（同上）。
- 客户端实现有 interrupt 状态和 `resume` 转发：`pendingInterrupts`、`onInitialize` 校验 resume 覆盖（[agent.ts:660-700](https://github.com/ag-ui-protocol/ag-ui/blob/e7a89e1d02d1c4986125d56321c8984b70986b08/sdks/typescript/packages/client/src/agent/agent.ts#L660-L700)）；CopilotKit `runAgent` 把 `resume: ResumeEntry[]` 透传给 `agent.runAgent`（[run-handler.ts:950-1015](https://github.com/CopilotKit/CopilotKit/blob/e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe/packages/core/src/core/run-handler.ts#L950-L1015)）。
- 但 **reconnect/replay 不等于 resume execution**：Intelligence 文档明确“Replaying recorded AG-UI history does not resume framework execution from a checkpoint. Your framework still handles that recovery.”；runtime 崩溃后也不保证恢复（[AG-UI Streams & Framework Threads](https://docs.copilotkit.ai/intelligence/threads-explained)）。
- 序列化文档支持“restore after reloads or reconnects / attach to running agents”，但它是事件流的存储/压缩/恢复机制，需要持久化存储；不是自动的进程级恢复（[Serialization](https://docs.ag-ui.com/concepts/serialization)）。

### 推断/要点

- 官方有**协议级 interrupt/resume**，也有 **CopilotKit/Intelligence 的 connect/replay + cursor 追赶**参考实现；但没有“进程崩溃后自动恢复 agent 执行”的通用产品能力，后者仍由框架 checkpointer/runner 负责。
- “刷新/重连”与“HITL interrupt resume”是两条不同机制：
  - 刷新/重连：把已记录事件 replay 回同一条消息数组，必要时用 cursor 追赶；
  - interrupt resume：旧 run 已关闭，携带 `resume` 答案开启新 run。
- 不应把 reconnect 实现成“新建 run + resume”，也不应把 interrupt 当作普通重连。

---

## 6. 对我们当前 run 被 history 和 uiSnapshot 双源影响的直接启示

> 本节是**推断**，不是官方直接陈述；依据是上面 AG-UI/CopilotKit 的一手实现与文档。

### 直接启示

1. **只保留一个消息事实源。** AG-UI 只有一个 `agent.messages`，`MESSAGES_SNAPSHOT` 是同一数组上的事件式合并；不应让 `history` 和 `uiSnapshot` 各自拥有同一 run 的权威 parts。建议明确 `uiSnapshot`（含 `coveredSeq`）是当前 run 的 UI/消息投影权威；`history` 只用于会话列表、历史轮次或“无快照时”的兜底，不得重写当前 run 已在屏的 parts。
2. **快照应参与合并，而不是作为第二读口。** 若要保留两个读口，至少规定：快照按稳定 id/seq 合并到同一消息数组，`history` 不得覆盖同一 run 的当前 parts；任何冲突必须显式记录/暴露，而不是静默选择一方。
3. **cursor 只能取 coveredSeq，不得 max(local, coveredSeq)。** AG-UI 用 transport cursor `lastSeenEventId` 做 catch-up；客户端消息没有“本地最大 seq 抬高锚点”的做法。我们当前“本地已应用序号高于 coveredSeq 仍从 coveredSeq 重放”的测试方向与之一致，应保持。
4. **区分 fresh restore 与 same-run reconnect。** CopilotKit fresh thread 清空后全量 replay，同 thread churn 保留本地并 cursor 追赶。我们刷新若既读 history 又读 uiSnapshot，必须明确是“新会话/新 run”还是“同一 run 重连”；同一 run 不应因 history 重新水合而清空/重建 parts。
5. **HITL resume 与 reconnect 分开。** 我们的“决策后续跑”对应 AG-UI interrupt/resume（旧 run 关闭、新 run 带答案）；`lastSeq` 重挂/刷新恢复对应 event replay。两条路径的幂等键、游标和终态判据不能混用。
6. **双源若短期无法消除，至少加不变量与可观测性。** 例如：同一 run 的 `history` 只读、`uiSnapshot` 写；所有合并按 id/seq 幂等；`coveredSeq`/event replay 的缺口显式标记；冲突时 fail-closed 并记录，而不是静默合并。

### 与我们当前架构的对照

| 我们的对象 | AG-UI/CopilotKit 对应 | 启示 |
|---|---|---|
| `history`（消息历史） | replay 的持久事件历史 / `agent.messages` 的历史来源 | 不应与实时投影并列成为当前 run 的第二权威 |
| `uiSnapshot`（parts/pending/coveredSeq） | `MESSAGES_SNAPSHOT` + `STATE_SNAPSHOT` 的合并结果 | 快照应作为事件式覆盖点/合并输入，而不是独立“快照 API 事实源” |
| `lastSeq` / `coveredSeq` 重挂 | `lastSeenEventId` cursor catch-up | 用 cursor 追赶；不要用本地最大值抬高锚点 |
| HITL 决策后续跑 | interrupt/resume 新 run | 与 reconnect 分开，按 resume 答案开启新 run |
| `run` 终态/收流 | `RUN_FINISHED`/`RUN_ERROR` + replay 的多 run 历史 | replay 可包含多个历史 run；不能按单 run 生命周期校验整段历史 |

---

## 7. 证据与推断分栏汇总

| 结论 | 证据（一手） | 推断/边界 |
|---|---|---|
| 单一消息数组 | `agent.messages`、`apply/default.ts` 的 working `messages`、`processApplyEvents` 回写 | 官方实现没有第二份展示数组 |
| 快照按 id 合并 | `MESSAGES_SNAPSHOT` 的 map/更新/追加/保留逻辑 | “完整快照”不是无条件清空；client-only role 有例外 |
| 渲染直接消费数组 | `CopilotChat`/`useAgent` 文档 + `onMessagesChanged` | UI 不需要额外聚合层 |
| 重连是 event replay | `connectAgent`、Intelligence 文档、`connect-replay.ts`、`ReplayHold` | fresh 与 same-thread 行为不同；不是独立快照 GET |
| state 与 messages 分离 | `STATE_SNAPSHOT`/`STATE_DELTA` 与 `MESSAGES_SNAPSHOT` 分开、回调分开 | 不能互相替代 |
| interrupt/resume 是协议能力 | interrupt-resume 规范、`resume` 转发 | 进程级恢复仍依赖框架持久化；replay ≠ resume |
| 双源风险 | 上述单一事实源/合并/cursor 语义 | 我们的 history+uiSnapshot 需要明确唯一权威与优先级 |

---

## 8. 一手 URL 清单

- AG-UI 代码（commit `e7a89e1d02d1c4986125d56321c8984b70986b08`）：
  - `sdks/typescript/packages/client/src/apply/default.ts`
  - `sdks/typescript/packages/client/src/apply/apply-in-order.ts`
  - `sdks/typescript/packages/client/src/apply/message-lookup.ts`
  - `sdks/typescript/packages/client/src/agent/agent.ts`
  - `sdks/typescript/packages/client/src/agent/subscriber.ts`
  - `sdks/typescript/packages/core/src/generated/types.ts`
- CopilotKit 代码（commit `e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe`）：
  - `packages/core/src/core/run-handler.ts`
  - `packages/core/src/utils/connect-replay.ts`
  - `packages/core/src/utils/replay-hold.ts`
- 官方文档：
  - https://docs.ag-ui.com/concepts/events
  - https://docs.ag-ui.com/concepts/messages
  - https://docs.ag-ui.com/concepts/serialization
  - https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume
  - https://docs.copilotkit.ai/threads-lifecycle
  - https://docs.copilotkit.ai/intelligence/threads-explained
  - https://docs.copilotkit.ai/reference/v2/components/CopilotChat
  - https://docs.copilotkit.ai/reference/v2/hooks/useAgent

## 9. 功能逻辑变化清单

**无功能逻辑变化。** 本轮为只读调研，未修改任何项目代码、测试、配置、服务或 git 状态；未运行测试；未派 agent。
