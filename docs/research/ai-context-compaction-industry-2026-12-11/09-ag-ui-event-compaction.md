# AG-UI 事件流压缩（compactEvents）与模型上下文边界 —— 独立专项调研

- 取证时间：2026-12-11（本地时区 Asia/Shanghai）
- 调研对象：`ag-ui-protocol/ag-ui` 官方仓库 + 官方文档站 + npm 发布物
- 身份自证：`{"agentId":"agent-371","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-371","usageModel":"DeepSeek/deepseek-flash"}`
- 标注约定：**【E】** = 直接证据（源码/文档/可复现实验）；**【I】** = 推断（含对当前项目的借鉴）
- 全文路径均为仓库相对路径；行号取自固定 commit 的 raw 文本，按整文件计

---

## 0. 核心结论（先看）

1. **`compactEvents` 会改变事件顺序，但不改变"消息的创建顺序"。** 它为每条流（message / reasoning / tool call）在**该流首个事件到达的位置**预留一个槽位，流结束时把内容填回槽位。因此"中途插入的事件"被推到流之后，而不同流之间按**开启顺序**输出。合理解释"为什么仍能生成同序消息"的是三个事实：reducer 在 START 时就创建消息（而不是 END）、delta 语义是**按到达顺序拼接**、verifier 的状态机是**按 id 独立**的（跨流交错不受约束）。

2. **合并的对象只有三类 delta 序列**：`TEXT_MESSAGE_CONTENT*`、`REASONING_MESSAGE_CONTENT*`、`TOOL_CALL_ARGS*` → 各 1 条。START/END 原样保留（metadata 按规则折叠），`TOOL_CALL_RESULT`、`CUSTOM`、`STEP_*`、`REASONING_START/END`、`REASONING_ENCRYPTED_VALUE` 原样透传，只是位置受槽位规则影响。

3. **`STATE_SNAPSHOT`/`STATE_DELTA` 会被处理**（与文档自相矛盾）：按 run 窗口缓冲，折叠为 1 条 `STATE_SNAPSHOT`；窗口内**没有** snapshot 时**不**伪造 snapshot，原样透传；从窗口内**最后一个** snapshot 起算，之前的 delta 直接丢弃。副作用是 state 事件被**位移到 run 边界**（实测：原本夹在两条消息之间的 `STATE_SNAPSHOT` 被移到消息之后）。

4. **`MESSAGES_SNAPSHOT` 是屏障（barrier）**：它之前的已缓冲内容先 flush、它原样留在原位、之后的 delta 开新槽位。**绝不跨 snapshot 合并 delta**。原因：snapshot 是"按 id 整体替换"（规范明确），跨过它合并会把 snapshot 之后的 delta 提前到替换之前，从而被覆盖丢失。

5. **不生成任何消息摘要，也不减少模型上下文。** `compactEvents` 只删掉"帧级冗余"，重建出的 `Message[]` 与原始流逐字段相等（官方测试即以此定义等价，我也实测复现）。因此**存储字节下降 ≠ token 下降**：同一段文本 5,871 字符，压缩前后模型可见字符数完全相同。

6. **可观察等价的定义域很窄**：仅"经 reducer 得到的 messages 数组"。不保证 state 的逐事件可观察性、不保证事件计数、不保证 UI 的流式时序（打字机效果）、不保证 CUSTOM 事件的相对位置。

7. **版本差异是真实的坑**：npm `@ag-ui/client@1.0.2`（2026-10-05）**没有** reasoning 压缩、**没有** snapshot 屏障、且**按 END 顺序**排消息。实测 1.0.2 上：交错 snapshot 会导致内容丢失（`"ab"` → `"a"`），乱序关闭的两条消息在数组里被交换；1.0.5（2026-11-17）两者都已修复、与 main 完全一致。

8. **文档存在三处与实现不一致**（活页面，2026-12-11 抓取）：`/concepts/metadata` 仍写"snapshot 会被重放到消息之后并覆盖"（1.0.5 已修）；`/sdk/js/client/compaction` 说"不修改 state 事件"（实际修改）；`/concepts/serialization` 的示例输出 `MESSAGES_SNAPSHOT` 且声称 `compactEvents` 会规范化 `RUN_STARTED.input`（实际都不会，实测 `input` 原样保留）。

9. **正确的心智模型是两层**：`compactEvents` 属于**存储/回放层**（无损换表示）；模型上下文摘要属于**语义层**（有损、改写内容）。两者不可混称"compaction"；项目里必须分开实现、分开计量。

10. **对当前项目**：Redis Stream 裁剪可借鉴"槽位 + 屏障"（裁剪点只能落在消息边界与 snapshot 之后）；UI 快照可借鉴 `MESSAGES_SNAPSHOT` 的"按 id 原地替换 + 新消息追加 + 缺席即删除（客户端私有除外）"契约；模型压缩不能借鉴本工具，必须另做摘要并接受不可逆语义变化（详见 §11）。

---

## 1. 取证锚点与来源

### 1.1 代码版本【E】

| 项 | 值 |
|---|---|
| 仓库 | `ag-ui-protocol/ag-ui` |
| main commit | `e7a89e1d02d1c4986125d56321c8984b70986b08`（2026-12-08T21:44:24Z） |
| 最近的发布 tag | `release/2026-12-08` → `887c180fc9ef1711f2e48d0268b85a21c72023ea` |
| 关键文件 | `sdks/typescript/packages/client/src/compact/compact.ts`（534 行） |
| 对应 npm 发布 | `@ag-ui/client@1.0.5`（2026-11-17T16:10:20Z），其 sourcemap `sourcesContent` 中的 `compact.ts` 与 main **逐字节相同** |

`compact.ts` 的提交史（GitHub API，按路径）：

| commit | 日期 | 主题 |
|---|---|---|
| `5618fb896a` | 2026-11-10 | fix(client): keep message order and snapshot boundaries when compacting |
| `6f6b5cb5c2` | 2026-11-06 | fix(client): keep events between overlapping streams in their arrival order |
| `dd89c36ff0` | 2026-11-02 | feat(client): compact reasoning message deltas in compactEvents |
| `817317fcc2` | 2026-10-16 | fix(client): preserve pending cross-type order at end of input |
| `0f82fa88ca` | 2026-09-23 | fix(client): flush incomplete streams before run terminals |
| `4eab851318` | 2026-04-16 | feat(client): compact state snapshots and deltas per run in compactEvents (#1535) |

npm 发布时间线（用于判断"哪个版本有哪些行为"）：

| 版本 | 时间 | 含 reasoning 压缩 | 含 snapshot 屏障 / 开启序 |
|---|---|---|---|
| 1.0.2 | 2026-10-05 | ✗ | ✗ |
| 1.0.3 | 2026-10-16 | ✗ | ✗ |
| 1.0.4 | 2026-11-05 | ✓ | ✗ |
| 1.0.5 | 2026-11-17 | ✓ | ✓ |

### 1.2 文档【E】

- `https://docs.ag-ui.com/sdk/js/client/compaction`（活页面，2026-12-11 抓取，4,711 B）
- `https://docs.ag-ui.com/concepts/serialization`
- `https://docs.ag-ui.com/concepts/metadata`
- `https://docs.ag-ui.com/spec/1.0/events/text-messages`
- `https://docs.ag-ui.com/spec/1.0/events/reasoning`
- `https://docs.ag-ui.com/spec/1.0/events/tool-calls`
- `https://docs.ag-ui.com/spec/1.0/events/state`

> 注意：本报告的"文档"结论全部来自**活页面重新抓取**，与工作目录里更早的缓存副本有差异（缓存副本是 1.0.4 时代的描述）。凡出现"文档说 X、代码做 Y"的判断，均以活页面原文 + 固定 commit 源码双向核对。

### 1.3 实验环境【E】

- Node v24.22.1；`<LOCAL_TEMP_DIR>/_agui-run` 安装 `@ag-ui/client@1.0.5` + `@ag-ui/core@1.0.5`；`<LOCAL_TEMP_DIR>/_agui-run102` 安装 `@ag-ui/client@1.0.2` 对照
- 实验脚本：`exp.mjs`（规模/等价）、`ord.mjs`（消息顺序）、`dbg5.mjs`（snapshot 交错）、`idem.mjs`（幂等/state 位移）、`inputnorm.mjs`（input 规范化）
- 全部只读项目，写入仅限 `<LOCAL_TEMP_DIR>/**` 与报告文件

---

## 2. 先立坐标系：AG-UI 里"压缩"其实有三个层次

调研中最容易出错的地方，是把三种东西都叫 compaction。它们的目标、可逆性、服务对象完全不同。

| 层次 | 代表机制 | 作用对象 | 是否丢信息 | 影响模型 token |
|---|---|---|---|---|
| L1 帧级压缩 | `compactEvents` | 事件数组（SSE 帧 / 存储行） | 不丢消息语义；丢事件粒度与时序 | **否**（消息内容逐字相同） |
| L2 消息快照 | `MESSAGES_SNAPSHOT` | 会话消息集合（UI 渲染源） | 有损：缺席的消息被删除 | **是**（消息集合变了） |
| L3 模型上下文摘要 | 协议外（应用/框架自己做） | 送进 LLM 的 prompt | 有损：内容被改写为摘要 | **是，且是目的** |

【E】L1 的定义见文档 `sdk/js/client/compaction` 首段："reduces verbose streaming sequences in an event array while preserving semantics"；L2 的定义见规范 `spec/1.0/events/state` 的 `MESSAGES_SNAPSHOT`（"The complete set of messages the producer owns, in order"）；L3 在 AG-UI 协议内**没有任何对应 API**（全站搜索 `llms.txt` 无 context/token 相关条目）。

【I】所以"AG-UI 事件流压缩"这个说法本身需要限定：它压缩的是**表示**，不是**上下文**。项目里如果只引入 `compactEvents` 就期待上下文变短，会得到"存储小了、token 没变"的结果。

---

## 3. `compactEvents` 算法：槽位（slot）模型

### 3.1 数据结构与主循环【E】

`compact.ts:92` 起。核心是 `output: Array<BaseEvent | BaseEvent[]>`——一个"预留槽位"的数组：

```ts
// compact.ts:98-102
const reserveSlot = (): BaseEvent[] => {
  const slot: BaseEvent[] = [];
  output.push(slot);
  return slot;
};
```

三张按 id 索引的挂起表（`compact.ts:104-133`）：`pendingTextMessages` / `pendingReasoningMessages` / `pendingToolCalls`，每项持 `slot?`、`start?`、`contents[]`（或 `args[]`）、`end?`、`postStartMetadata?`。

取槽逻辑（`compact.ts:137-151`）：

```ts
const pendingFor = (pendingById, id, create) => {
  let pending = pendingById.get(id);
  if (!pending) { pending = create(); pendingById.set(id, pending); }
  if (!pending.slot) { pending.slot = reserveSlot(); }   // 首次出现即占位
  return pending;
};
```

也就是说：**槽位在流的第一条事件到达时分配**，而不是在 END 时。这一点是 1.0.5 与 ≤1.0.4 的分水岭（老版本在 END 时才 push）。

主循环（`compact.ts:206-317`）按事件类型分支，末尾统一展平（`compact.ts:325-333`）。

### 3.2 顺序到底怎么变：精确清单【E】

| 事件 | 处理 | 位置变化 |
|---|---|---|
| `TEXT_MESSAGE_START` | 记入 pending；若已有 content（HITL 重放）则 `replaceStartFields` 并暂存其 metadata | 被提升到该流槽位（即该 message 首事件处） |
| `TEXT_MESSAGE_CONTENT` | 追加到 `contents[]` | 合并为 1 条，位于槽位内 START 之后 |
| `TEXT_MESSAGE_END` | 触发 `flushTextMessage`，从表中删除 | 留在槽位末尾 |
| `REASONING_MESSAGE_START/CONTENT/END` | 与 text 完全同构（`compact.ts:237-266`, `373-405`） | 同上 |
| `TOOL_CALL_START/ARGS/END` | 与 text 同构，按 `toolCallId`（`compact.ts:267-290`, `407-442`） | 同上 |
| `STATE_SNAPSHOT` / `STATE_DELTA` | 推入 `stateEvents` 缓冲（`compact.ts:306-308`） | **被位移到 run 边界**（见下） |
| `RUN_STARTED` | 先 flush `stateEvents`（run 前/run 间），再原样输出（`compact.ts:291-295`） | 位置不变；其前的 state 被吸到它前面 |
| `RUN_FINISHED` / `RUN_ERROR` | 先 `flushPendingStreams()`（未完流），再 flush state，再输出终态（`compact.ts:296-305`） | 终态保持在最后 |
| `MESSAGES_SNAPSHOT` | `splitPendingStreams()` 后原样输出（`compact.ts:309-311`） | **屏障**：位置不变，前后的流被切断 |
| 其它（`CUSTOM`、`TOOL_CALL_RESULT`、`STEP_*`、`REASONING_START/END`、`REASONING_ENCRYPTED_VALUE`…） | 直接 `output.push(event)`（`compact.ts:312-316`） | 落在"它到达时已开启的流之后" |

**关键点：这不是"把事件排序成 START 顺序"，而是"每条流占一个坑，谁先开谁在前"。** 中途到达的普通事件因此被推后（官方测试 `compact.test.ts:32-55` 明确断言 CUSTOM 被移到消息之后）。

实测位移示例（`idem.mjs`，1.0.5）：

```
输入 : RUN_STARTED > TM_START > TM_CONTENT > STATE_SNAPSHOT > STATE_DELTA > TM_CONTENT > TM_END > RUN_FINISHED
输出 : RUN_STARTED > TM_START > TM_CONTENT > TM_END > STATE_SNAPSHOT > RUN_FINISHED
```

`STATE_SNAPSHOT` 从"夹在消息中间"变成"消息之后、RUN_FINISHED 之前"，且两条 state 事件折叠成一条。

### 3.3 为什么"顺序变了"却仍生成"同序消息"【E + I】

四个支柱，缺一不可：

1. **消息在 START 时创建，不是 END 时。**
   【E】reducer：`default.ts:883-897` 在 `TEXT_MESSAGE_START` 时 `messages.push(newMessage)`；`default.ts:1078-1106` 在 `TOOL_CALL_START` 时 `targetMessage.toolCalls.push(newToolCall)`。
   【I】因此消息/工具调用在数组中的次序 = START 到达次序 = 槽位分配次序。只要槽位按首事件分配（1.0.5 行为），压缩后重建的次序与原始一致。

2. **delta 是纯追加语义。**
   【E】规范 `spec/1.0/events/text-messages:45-46`："`delta` carries the next piece of the message's text; deltas concatenate in arrival order."；tool calls 同（`spec/1.0/events/tool-calls:47-48`）。
   【E】reducer：`default.ts:949` `targetMessage.content = \`${existingContent}${delta}\``；`default.ts:1175` `targetToolCall.function.arguments += delta`。
   【I】拼接满足结合律，所以"多条 delta 合成一条等值字符串"在数学上与顺序无关——但**流内 delta 的相对顺序必须保持**，代码用 `contents.push` + `map(...).join("")` 保证。

3. **协议校验器按 id 独立，不约束跨流交错。**
   【E】`verify.ts:384-415`：`TEXT_MESSAGE_START` 只检查"同 id 是否已在进行中"；`verify.ts:420-431`：`CONTENT` 只要求"该 id 有活跃消息"；`REASONING_MESSAGE_START` 同理（`verify.ts:698-706`）。没有"同一时刻只允许一条流"的全局约束。
   【I】所以把 A 流的 content 与 B 流的 content 重新排列，只要每条流内部 START<CONTENT<END 成立，校验照样通过。

4. **metadata 折叠与到达顺序一致（last-write-wins）。**
   【E】`core/src/metadata.ts:37-64`；`compact.ts:41-75`（`carryStartMetadata` / `replaceStartFields` / `collapseMetadata`）。
   【I】每个合并目标唯一（每条 message 一个、每个 tool call 一个），因此"合并到同一目标的两个事件"永远不会被相互重排——这是 metadata 不引入**新的**顺序敏感性的原因（`compact.ts:34-39` 注释原文）。

一句话：**压缩改变的是"帧的顺序"，保住的是"每帧内部因果 + 每条流开启次序 + 每个合并目标的相对次序"**，而 reducer 只依赖后三者。

---

## 4. 可观察等价：定义、验证、成立条件

### 4.1 官方如何定义等价【E】

`compact.reasoning.test.ts:251-257`：

```ts
async function expectSameReplay(events: BaseEvent[]) {
  await expect(verify(events)).resolves.toHaveLength(events.length);      // 原始流合法
  const compacted = compactEvents(events);
  await expect(verify(compacted)).resolves.toHaveLength(compacted.length); // 压缩流合法
  expect(await applyToMessages(compacted)).toEqual(await applyToMessages(events)); // 消息深相等
  return compacted;
}
```

`applyToMessages`（同文件 `:20-35`）用真实的 `defaultApplyEvents` 跑一遍，取最后一次含 `messages` 的 mutation。

【I】等价的定义域因此非常明确：**`Message[]` 深相等**（含 `content`、`toolCalls`、`metadata`）。不含：State、事件条数、时间戳、UI 动画、CUSTOM 事件的相对位置。

### 4.2 成立条件【E/I】

| 条件 | 证据 | 违反后果 |
|---|---|---|
| 每个 message/toolCall 的 id 稳定 | `compact.ts:104-133` 以 id 为键 | id 复用会把两条流并进一条 |
| 流内 delta 顺序即语义 | 规范 45-46 行、reducer 949/1175 | 重排 delta 会改变文本 |
| 不跨 `MESSAGES_SNAPSHOT` 合并 | `compact.ts:169-201` | 见 §8 实测：内容被 snapshot 覆盖丢失 |
| 不在流未结束时插入会"重置"内容的事件 | 同上 | 同上 |
| 消息只在 START 时创建 | `default.ts:883-897`, `1078-1106` | 若某消费者改为 END 时创建，顺序会变 |

### 4.3 明确**不**保证的维度【E + I】

- **State 的逐事件可观察性**：delta 被折叠，中间的 `STATE_DELTA` 消失（`compact.ts:461-534`）。若消费方做撤销/审计/回放动画，语义已变。
- **事件计数与时序**：300 条 delta 变 1 条，任何"按事件数计费/限流/进度"的逻辑都会变。
- **UI 流式效果**：压缩后的流一次吐出全文，打字机效果消失。文档也把用途限定在"persistence / export / debugging"（`sdk/js/client/compaction:84-88`）。
- **CUSTOM 事件位置**：被移到流之后，与正文的对应关系丢失。

---

## 5. `MESSAGES_SNAPSHOT` 边界

### 5.1 规范语义：为什么它是屏障【E】

`spec/1.0/events/state:31-47`：

> The complete set of messages the producer owns, in order. … A message in the snapshot replaces the consumer's copy with the same id — *in place* … A consumer-held message *absent* from the snapshot is dropped … **except** client-only material (activity / reasoning).

三点推论：
1. snapshot 是**按 id 整体替换**，不是增量；
2. 它**删除**它不包含的消息（UI 侧就是"列表被重置"）；
3. 它是**会话级**的，没有 `subagentRunId`，会重建所有权。

### 5.2 代码如何把它当屏障【E】

`compact.ts:169-201`（`splitPendingStreams`）：对每条已开启的流，先把已缓冲内容 flush 到原槽位，然后清空 `slot` / `start` / `postStartMetadata` / `contents`。之后同一 id 再有事件，`pendingFor` 会**新开一个槽位**（在 snapshot 之后）。

```ts
// compact.ts:173-188（节选）
for (const [id, pending] of pendingTextMessages) {
  if (!pending.slot) continue;
  flushTextMessage(id, pending, pending.slot);
  split(pending);            // slot/start/metadata 置空
  pending.contents = [];     // 后续 delta 从空开始
}
```

官方测试直接锁定该行为：`compact.reasoning.test.ts:290-302`（"does not combine $kind deltas across a messages snapshot"，覆盖 text / reasoning / tool call 三类），注释写明"Combined into one delta ahead of the snapshot, `b` is lost"。

### 5.3 边界之外的限制【I】

屏障只保证"**不跨** snapshot 合并"，不保证"**snapshot 的内容是新的**"。如果生产者的 snapshot 漏掉了流已投递的内容，原始流与压缩流会**同样**丢失——这是协议使用方的错，不是压缩的错。我实测验证过这一点（1.0.5 上 `exp2.mjs` 的 stale 用例：original 与 compacted 都得 `"b"`，一致），所以不能把它算作压缩的反例。

---

## 6. `STATE_SNAPSHOT` / `STATE_DELTA` 到底处不处理

答案：**处理**，且分三段（`compact.ts:203-204`, `291-308`, `461-534`）。

### 6.1 缓冲与 flush 点【E】

- 收到 `STATE_*` → 进 `stateEvents` 缓冲，不立即输出；
- `RUN_STARTED` → 先 flush（run 前/run 间的散落 state），清空；
- `RUN_FINISHED` / `RUN_ERROR` → flush（run 内 state）；
- 输入结束 → 兜底 flush（`compact.ts:322-323`）。

### 6.2 折叠规则（`flushState`）【E】

1. 从后往前找**最后一个** `STATE_SNAPSHOT`（`compact.ts:488-494`）。找不到 → **原样透传所有 delta**（`compact.ts:495-498`），注释解释得很清楚：没有 snapshot 时以 `{}` 为种子合成 snapshot，等于**伪造**"其他状态都不存在"，回放会擦掉消费方已有的状态。
2. 有 snapshot → 从它开始 `structuredClone` 快照，然后依次 `fast-json-patch.applyPatch`（`compact.ts:505-523`）。
3. 单条 patch 应用失败：捕获 + `console.warn`（可用 `SUPPRESS_TRANSFORMATION_WARNINGS` 关闭，`compact.ts:450-459`），**保留已成功部分**继续。
4. 最后输出 1 条 `STATE_SNAPSHOT`，metadata 用 `collapseMetadata` 折叠（last-write）。

对应测试：`compact.state-window.test.ts:41-152`（无 snapshot 不伪造 / 有 snapshot 折叠 / 从最后一个 snapshot 起算 / 坏 patch 不崩）。

### 6.3 语义代价【E + I】

【E】实测（`idem.mjs`）：state 事件被**位移**到 run 边界，原本"消息中间"的位置消失；中间 delta 全部消失，只剩终态。
【I】因此：
- 对"只关心最终 state"的消费方（绝大多数 UI）——无损；
- 对"把 state delta 当操作日志/审计/协同编辑"的消费方——**有损**，且是静默的。

---

## 7. metadata 的 last-write 语义

### 7.1 规则【E】

`core/src/metadata.ts:37-64`：

> Folds `incoming` metadata into `existing`, key by key, with the last write winning. … A key's value is replaced outright. This never recurses, so an array or object under any key … is replaced wholesale.

即：浅合并、键级覆盖、整值替换、不深合并。

### 7.2 压缩时拆到哪去【E】

`compact.ts` 的策略很细（这也是 2026-08 那次 `feat(client): merge event metadata into the thing it builds` 的产物）：

| metadata 来源 | 去往 |
|---|---|
| 首次 `*_START` 上的 | 留在 START 事件上（`carryStartMetadata`, `:214`） |
| delta 上的 | 合并进**折叠后的那一条** delta（`postStartMetadata`, `:227`, `:258`, `:281`） |
| **重放**的 START（HITL 重同步，出现在 delta 之后） | 字段覆盖 START（`replaceStartFields`），metadata 则**暂存**并随折叠 delta 走，以保持到达顺序（`:216-220` 注释） |
| `*_END` 上的 | 原样保留，不参与折叠（`:368-370`） |
| state 事件上的 | 折叠进合成后的 `STATE_SNAPSHOT`（`collapseMetadata`, `:525-531`） |

对应测试：`compact-metadata.test.ts:23-167`（逐条合并、无 metadata 时不产出空对象、整值替换、START/END 不被修改）、`:204-408`（重放 START 的各种到达顺序）、`:409-475`（压缩回放与原流最终 metadata 相等）。

### 7.3 边界【I】

- 合并目标唯一 ⇒ 不会因为"两个事件合并到同一处"而引入新的顺序敏感性（`compact.ts:34-39`）。
- 但如果**两个不同事件的 metadata 本就互相依赖**（例如 A 的 `traceId` 只在 B 的分片里有意义），折叠后就只剩最后一个值——这是 last-write 的固有信息损失，压缩只是让它**一次发生**而不是分多次。

---

## 8. 反例、限制与版本差异（含实测）

### 8.1 反例清单

| # | 反例 | 类型 | 证据 |
|---|---|---|---|
| 1 | 把压缩流喂给**实时 UI**：打字机/逐 token 渲染消失 | 用途错配 | 文档限定 persistence/export（compaction:84-88） |
| 2 | 依赖 `CUSTOM`/`STEP_*` 与正文的**相对位置**（进度点、审计锚点） | 顺序敏感 | `compact.test.ts:32-55` 断言 CUSTOM 被移到消息之后 |
| 3 | 把 `STATE_DELTA` 当**操作日志**（撤销、协同） | 信息丢失 | `flushState` 只留终态（`compact.ts:461-534`） |
| 4 | 统计"事件条数"做计费/进度 | 粒度丢失 | 实测 796 → 19 |
| 5 | 依赖空 delta（`delta: ""`）作为心跳 | 事件被吞 | `compact.test.ts:112-125`（空串被合并掉） |
| 6 | 用 `TEXT_MESSAGE_CHUNK` / `REASONING_MESSAGE_CHUNK` 的紧凑写法 | **完全不压缩** | `compact.ts` 中 `CHUNK` 出现 0 次（grep 实证） |
| 7 | 期待 `compactEvents` 规范化 `RUN_STARTED.input.messages` | 文档与实现不符 | `inputnorm.mjs` 实测 input 原样；`compact.ts` 无 `.input` 引用 |
| 8 | 期待压缩"缩短模型上下文" | 目标错配 | 实测模型可见字符 5,871 → 5,871 |
| 9 | `RUN_FINISHED` 前有未关闭流 | 压缩**不能**修复 | `compact.terminal-boundary.test.ts:203-212`：原始流被 verify 拒绝，压缩后仍不合法 |

### 8.2 版本差异（这是最容易被踩的坑）【E：实测】

用例 A —— 两条消息，第二条先 END（`ord.mjs`）：

```
输入 START 序：first, second   （second 先 END）
1.0.5 压缩后 START 序：first, second   messages 深相等 = true
1.0.2 压缩后 START 序：second, first   messages 深相等 = false
```

【I】1.0.2 在 END 时才 push，所以消息数组顺序 = **END 顺序**。这不是"压缩比"的问题，而是**模型输入顺序变了**——同样的 token 数、不同的语义。

用例 B —— `MESSAGES_SNAPSHOT` 夹在流中间（`dbg5.mjs`，每次独立进程 + 独立 clone）：

```
原始流（fresh 快照，快照内容 "a"）: START → CONTENT("a") → SNAPSHOT(a) → CONTENT("b") → END ⇒ messages = ["ab"]

1.0.5 压缩（arr.mjs 实测）:
  RUN_STARTED > TM_START > TM_CONTENT("a") > MESSAGES_SNAPSHOT > TM_CONTENT("b") > TM_END > RUN_FINISHED
  ⇒ messages = ["ab"]（与原始相等）

1.0.2 压缩（arr.mjs 实测）:
  RUN_STARTED > TM_START > TM_CONTENT("ab") > TM_END > MESSAGES_SNAPSHOT > RUN_FINISHED
  ⇒ messages = ["a"]（"b" 被 snapshot 覆盖丢失）
```

【E】1.0.2 的输出把 snapshot 之后的 delta 合并进了 snapshot **之前**的那条 CONTENT，回放时被 snapshot 覆盖。这正是活文档 `/concepts/metadata:241-246` 描述的旧行为；而 `/sdk/js/client/compaction:99-106` 已更新为新的屏障描述——**同一站点的两页互相矛盾**，分别对应 1.0.4 前后两代实现。

【I】实践含义：**锁定 `@ag-ui/client ≥ 1.0.5`**，否则"事件压缩 + 快照"组合会静默丢内容/换顺序。若必须留在 1.0.4 及以下，则禁止在流未结束时出现 `MESSAGES_SNAPSHOT`（与旧文档建议一致）。

### 8.3 幂等性【E】

`idem.mjs`：`compactEvents(compactEvents(x))` 与 `compactEvents(x)` 深相等（该用例）。原因：输出已是"每条流 1 条 CONTENT/ARGS"，再压缩没有可合并项。**但这只是该用例**，不构成全称保证。

---

## 9. 实测数据：存储字节 vs 模型 token

### 9.1 合成流（`exp.mjs`，1.0.5）【E】

构造：1 条 300-delta 的 assistant 消息 + 120-delta 的 reasoning + 2 个并行 tool call（各 150 delta，交错、END 逆序）+ `STATE_SNAPSHOT`+60 `STATE_DELTA` + 1 条含 CUSTOM 穿插的短消息。

| 指标 | 压缩前 | 压缩后 | 变化 |
|---|---|---|---|
| 事件条数 | 796 | 19 | −97.6% |
| `JSON.stringify` 字节 | 53,787 | 7,292 | −86.4% |
| 平均每帧字节 | 67.6 B | 383.8 B | — |
| **消息深相等** | — | — | **true** |
| **模型可见字符数**（content + tool args） | **5,871** | **5,871** | **0** |
| 终态 state | `{n:60,list:[]}` | `{n:60,list:[]}` | 相同 |

压缩后事件序列：

```
RUN_STARTED
TEXT_MESSAGE_START / CONTENT / END
REASONING_MESSAGE_START / CONTENT / END
TOOL_CALL_START / ARGS / END        (c1)
TOOL_CALL_START / ARGS / END        (c2)
TEXT_MESSAGE_START / CONTENT / END  (a2)
CUSTOM
STATE_SNAPSHOT
RUN_FINISHED
```

注意最后三条：`CUSTOM` 原本插在 a2 的两个 delta 之间，`STATE_*` 原本在 a2 **之前**，压缩后都在 a2 之后——顺序确实变了，但消息相等。

### 9.2 为什么"字节降、token 不降"是必然【E + I】

- 【E】字节 = Σ(每帧固定字段开销) + 内容长度。每帧固定开销实测约 68 B（`{"type":"TEXT_MESSAGE_CONTENT","messageId":"a1","delta":""}` ≈ 66 B），压缩把它摊到 1 次。
- 【E】token 只由 `Message[]` 的 `content` / `toolCalls[].function.arguments` 决定（reducer 拼出的字符串）。
- 【I】拼接前后字符串完全相同 ⇒ 同 tokenizer 下 token 数完全相同（±0）。因此 **compactEvents 的收益上限是"帧开销 × 被合并帧数"，与上下文窗口无关**。
- 【I】压缩比随"每消息 delta 数"线性增长；一旦历史已经是"每条消息 3 个事件"，收益趋近 0。真实会话里长尾来自流式 token，因此首轮收益大、越往后越接近"每轮 3 帧"的下限。

### 9.3 一个容易忽略的推论【I】

`MESSAGES_SNAPSHOT` 会让**消息集合本身**变小（缺席即删除），那才是真正减少模型上下文的协议机制——但它要求生产者主动重写历史（通常是先摘要成一条 message 再快照）。`compactEvents` 永远不会生成 `MESSAGES_SNAPSHOT`（源码只在一处引用它：`compact.ts:309` 的屏障分支；grep 实证）。

---

## 10. 事件压缩 vs 模型上下文摘要：如何组合而不混淆

### 10.1 职责边界【E + I】

| | `compactEvents`（L1） | 模型摘要（L3） |
|---|---|---|
| 输入 | 事件数组 | `Message[]` / prompt |
| 输出 | 事件数组 | 新的（更短的）`Message[]` |
| 可逆 | 语义上可逆（消息等价） | 不可逆 |
| 幂等 | 基本幂等 | 不幂等（每次摘要都再损失） |
| 计量 | 帧数、字节 | token |
| 失败模式 | 顺序/粒度变化 | 事实丢失、幻觉、指令漂移 |
| 触发点 | 落库前、导出前 | 接近上下文上限前 |

### 10.2 推荐的组合顺序【I】

```
实时流（原始事件）
   │  ① 原样广播给 UI（不要压缩，保留打字机与时序）
   ├──► UI 直连：原始事件
   │
   ├──► 持久化：② compactEvents → 追加写（字节少、回放等价）
   │
   └──► 上下文装配：
          ③ Message[] = reduce(events)
          ④ 若 token 超限：另做摘要 → 生成一条摘要 message
          ⑤ 需要 UI 重置时：发 MESSAGES_SNAPSHOT（这一步才真正裁剪消息集合）
```

三条硬规则【I】：
1. **压缩后的流只能用于"重放/存储"，不能替换实时流**（否则 UI 时序丢失）。
2. **摘要必须发生在 `Message[]` 上，且必须显式标注为有损**；不要把它命名为 compact，否则会与 L1 混淆，导致"以为无损、实际丢事实"。
3. **`MESSAGES_SNAPSHOT` 是唯一合法的"消息集合裁剪"信号**；发它之前必须确认快照内容包含所有要保留的消息（含流式已投递部分），因为它按 id 整体替换、缺席即删除。

### 10.3 组合时的顺序陷阱【E + I】

- 先压缩后摘要：安全（压缩对消息无损）。
- 先摘要后回放压缩流：危险——摘要改变了 message 内容/数量，而压缩流里可能还有 `MESSAGES_SNAPSHOT` 会把摘要覆盖回原文。
- 【I】建议：把"摘要"实现为**新的一条 assistant/system message + 一次 MESSAGES_SNAPSHOT**，而不是改写历史事件。

---

## 11. 对当前项目的借鉴（仅推断）【I】

前提：当前项目 = Java 后端 + Redis Stream 事件日志 + 前端 UI 快照 + 独立模型上下文装配。以下全部是**类比推断**，未在本项目验证。

### 11.1 Redis Stream 裁剪

- **借鉴"槽位"思想**：裁剪点只能落在"消息边界"（同一 `messageId` 的 START..END 之间不可切）。可用 `compactEvents` 的判定：流未结束（无 END）时不能删前段，否则新读者拿不到 START，reducer 会告警 `No message found with ID`（`default.ts:914-916`）。
- **借鉴"屏障"**：若日志里存在"快照类"事件（全量重述），裁剪必须**以快照为界**：快照之前的事件全部可删（快照已重述），之后不可跨快照合并。
- **借鉴"没有 snapshot 就不要伪造"**：若裁剪后只剩增量，**不要**合成一个全量快照塞给新读者——那会伪造"其余数据不存在"。要么保留原增量，要么从上游取真快照。
- **借鉴"从最后一个快照起算"**：全量事件之前的部分不可观察，可直接丢。
- **不要借鉴的部分**：`compactEvents` 是"整数组一次性重写"，而 Redis Stream 是追加日志。落地时应是"写入时合并 + 标记旧区间可回收"，而不是原地重写。

### 11.2 UI 快照

- `MESSAGES_SNAPSHOT` 的三条契约值得直接照搬：**按 id 原地替换**（保持位置）、**新 id 追加**、**缺席即删除但保留客户端私有消息**（activity/reasoning 的特例见 `spec/1.0/events/state:39-47` 与 `default.ts:1498-1532`）。
- 特别值得抄的是"**自撤销例外**"：一旦快照本身包含了某类私有消息，就视为"该类全量声明"，本地未包含的同类消息也要删（否则本地副本永远删不掉）。这是"客户端私有数据"与"服务端权威快照"共存的关键细节。
- 【I】若当前 UI 快照是"整表覆盖"，会丢失客户端本地消息（草稿、临时提示）；若"只增不删"，则删除永远不同步。AG-UI 的折中规则可直接用。

### 11.3 模型压缩

- **不要把 `compactEvents` 当成上下文压缩**：它对 token 零收益（§9）。
- 可借鉴的只有两条**思路**（不是代码）：
  1. **区分"无损表示压缩"与"有损语义摘要"两条流水线**，分别埋点、分别告警；
  2. **有损操作必须留可观测痕迹**：AG-UI 用 `applied_edits` 式的显式报告（本项目可对应"摘要生成了哪条 message、覆盖了哪些 id"），而不是静默替换。
- 【I】若要在本项目实现"上下文压缩"，正确对象是 `Message[]`：保留最近 N 轮 + 系统提示 + 一条"历史摘要"消息；并且**必须保证 tool_use/tool_result 配对不被切断**（这是 AG-UI 事件模型之外、但同类的问题）。

### 11.4 不建议借鉴的

- 把 `compactEvents` 的"流内合并"用于**审计日志**（会丢事件粒度）。
- 把 state 折叠用于**协同编辑/撤销**（会丢中间态）。
- 用 `CUSTOM` 事件承载"必须与正文严格对齐"的语义（会被位移）。

---

## 12. 证据 / 推断分栏

| # | 陈述 | 类型 | 来源 |
|---|---|---|---|
| 1 | `compactEvents` 在流的首事件处预留槽位，END 时回填 | E | `compact.ts:98-102`, `137-151`, `154-167` |
| 2 | 交错事件被移到流之后 | E | `compact.ts:312-316`；测试 `compact.test.ts:32-55` |
| 3 | 消息在 START 时创建 | E | `default.ts:883-897`, `1078-1106` |
| 4 | delta 按到达顺序拼接 | E | 规范 `text-messages:45-46`；`default.ts:949`, `1175` |
| 5 | verifier 按 id 独立校验，无跨流约束 | E | `verify.ts:384-431`, `698-706` |
| 6 | 等价性只断言 `Message[]` 深相等 | E | `compact.reasoning.test.ts:20-35`, `251-257` |
| 7 | `MESSAGES_SNAPSHOT` 是屏障，不跨它合并 | E | `compact.ts:169-201`, `309-311`；测试 `compact.reasoning.test.ts:290-302` |
| 8 | snapshot 按 id 原地替换、缺席删除（保留客户端私有） | E | `spec/1.0/events/state:31-47`；`default.ts:1494-1532` |
| 9 | state 折叠为 1 条 snapshot；无 snapshot 时透传 | E | `compact.ts:461-534`；测试 `compact.state-window.test.ts:41-152` |
| 10 | state 事件被位移到 run 边界 | E | 实测 `idem.mjs`（输出序列） |
| 11 | metadata 浅合并、last-write、整值替换 | E | `core/src/metadata.ts:37-64` |
| 12 | metadata 拆分去向（START/delta/END/state） | E | `compact.ts:41-75`, `214-220`, `355-361`, `525-531` |
| 13 | 1.0.2 无 reasoning 压缩 | E | `compact-1.0.2.ts` 中 `REASONING` 出现 0 次（sourcemap 提取） |
| 14 | 1.0.2 按 END 顺序排消息 → 顺序交换 | E | 实测 `ord.mjs`（second,first vs first,second） |
| 15 | 1.0.2 交错 snapshot 丢内容（"ab"→"a"） | E | 实测 `dbg5.mjs` |
| 16 | 1.0.5 与 main 的 compact.ts 逐字节相同 | E | sourcemap `sourcesContent` diff = identical |
| 17 | 压缩不改变模型可见字符数 | E | 实测 `exp.mjs`：5,871 → 5,871 |
| 18 | 796 事件 / 53,787 B → 19 事件 / 7,292 B | E | 实测 `exp.mjs` |
| 19 | 不处理 `*_CHUNK`；不处理 `RUN_STARTED.input` | E | `compact.ts` grep：`CHUNK` 0 次、`.input` 0 次；实测 `inputnorm.mjs` |
| 20 | 活文档 `/concepts/metadata` 仍在描述旧行为 | E | 2026-12-11 抓取，第 241-246 行 |
| 21 | 活文档 `/sdk/js/client/compaction` 说"不修改 state" | E | 同页第 108-111 行（与代码矛盾） |
| 22 | 活文档 `/concepts/serialization` 示例输出 `MESSAGES_SNAPSHOT` | E | 同页第 120-146 行（与代码矛盾） |
| 23 | "同序消息"成立的原因是 START 建消息 + 拼接 + per-id 校验 | I | 由 1/3/4/5 组合推出 |
| 24 | 压缩收益随每消息 delta 数增长，最终趋近于 0 | I | 由 9.1 数据与 §9.2 推导 |
| 25 | 模型摘要应实现为"新消息 + MESSAGES_SNAPSHOT" | I | 协议无其他裁剪机制 |
| 26 | 项目 Redis 裁剪/UI 快照的借鉴结论 | I | §11 全部为推断 |

---

## 13. NOT_RUN / 限制

1. **未读 Python / .NET SDK 的 compaction 实现**。本报告只覆盖 TypeScript `@ag-ui/client`（官方主实现）。文档显示 .NET 侧有 `EventStreamConverter`，但未验证其是否等价。
2. **未跑官方测试套件**（需 pnpm workspace）。我用等价的手写用例调用真实 `compactEvents` + `defaultApplyEvents` 验证，覆盖顺序、屏障、幂等、state 位移，但未覆盖官方全部断言。
3. **未测 SSE/protobuf 传输层**的开销（`data:` 前缀、protobuf 编码）。§9 的字节数只算 JSON 载荷，真实网络上压缩收益会更高（每帧另加 framing 开销）——此为【I】，未实测。
4. **未验证 token 数**（没有跑 tokenizer）。"token 不变"是"字符不变 + 同 tokenizer"的推论，对 `content` 成立；对 `toolCalls[].function.arguments` 同理，但未用真实模型 tokenizer 计量。
5. **行号可能 ±1**：raw 文本按整文件计行，`compact.ts` 采用 534 行版本。引用时同时给了符号名（`reserveSlot` / `splitPendingStreams` / `flushState` 等），以符号为准。
6. **`@ag-ui/client` 1.0.5 的 `index.mjs.map` 含 `sourcesContent`**，我用它提取了 1.0.2 / 1.0.5 的 `compact.ts` 原文；这是发布物证据，但严格说不等于 git 标签内容（1.0.5 与 main 已实测逐字节相同，可交叉佐证）。
7. **文档页面内容可能在报告写完后变化**。所有"文档说"均标注抓取时间 2026-12-11。
8. **未评估性能**（CPU/内存）。算法是 O(n) 遍历 + 字符串 join，未见明显风险，但未基准测试。
