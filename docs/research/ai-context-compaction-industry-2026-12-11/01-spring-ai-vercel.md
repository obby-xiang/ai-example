身份自证通过：

```json
{"agentId":"agent-399","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-399","usageModel":"DeepSeek/deepseek-flash","usageTime":1797000964159}
```

目标文件：`<RUNTIME_LOG_DIR>/context-compaction-research-20261211/spring-ai-vercel.md`。本子代理无写文件工具，未创建文件；以下为可直接保存的完整报告正文。

---

# Spring AI 与 Vercel AI SDK：聊天记忆、窗口裁剪、摘要/压缩调研

- 调研日期：2026-12-11
- Spring AI 最新 release：`v2.1.0`（2026-11-20），main 分支 inspected commit：`f6433606e9d6459e409f9300497411d17c94dd87`
- Vercel AI SDK 官方文档/最新 main：`ai@7.0.0-beta.182`（pre-release）；仓库 release 记录中可见 `ai@6.0.105` 6.x 稳定版
- 本项目固定版本：Spring AI **1.1.7**（`backend/pom.xml:22`，enforcer 明确只允许 1.1.7，`:196-207`）；本报告不改变该版本

## 0. 结论摘要

1. **Spring AI 2.1.0 已把 ChatMemory 整体标记为弃用**（2.1.0 弃用、3.0.0 移除），官方替代是 **Session Memory**：`SessionService` + append-only event log + active view + **turn-aware compaction**。压缩是正式内建能力：`TurnCountTrigger`/`TokenCountTrigger`/`CompositeCompactionTrigger` + `WindowCompactionStrategy`（lastEvents/lastTurns/tokenBudget）+ 可选 `ChatModelSummarizer` 滚动摘要。它不是“自动开启”，必须显式配置 trigger/strategy。
2. **Spring AI 1.x 的 ChatMemory 没有官方摘要/压缩**，只有 `MessageWindowChatMemory` 的 message-count 窗口（默认 20）。1.1.7 的窗口是“直接删最老的非 system 消息”，不做 turn 边界对齐；2.1 才加入 turn-boundary eviction，但该 API 已弃用。旧 JDBC/Cassandra/Mongo ChatMemory 还会静默丢弃 tool call/result。
3. **Vercel AI SDK 没有内建“自动记忆/自动压缩服务”**。它提供 `prepareStep` 让调用方在每个 step 前改写 `messages`，并提供 `pruneMessages`（v6/v7 Core）以及 v7 文档中的 composable compaction helpers（`tokenUsage`、`createSummaryMessage`、`extractSummary`、`splitMessages`、`mapToolResults`、`validateModelMessages`）。摘要模型调用、触发时机、持久化和失败处理都由应用自己实现；**不是开箱即用的自动摘要**。
4. **对本项目：不能直接使用 Spring AI 2.1 的 Session API/compaction 类**，因为固定 1.1.7 且升级需评审。可借鉴的是设计语义：turn 边界裁剪、保留完整日志只改 prompt view、摘要失败不改历史、tool call/result 原子性、单会话单压缩、CAS/版本写入、异步 best-effort。不要引入 2.1 依赖或把 Vercel helper 当 Java 能力。

## 1. Spring AI 最新版事实

### 1.1 版本与弃用

**证据：**

- `v2.1.0` release：<https://github.com/spring-projects/spring-ai/releases/tag/v2.1.0>。release notes 明确 “Point the chat memory and tools docs at session memory in Spring AI”。
- main commit `f6433606...`：<https://github.com/spring-projects/spring-ai/commit/f6433606e9d6459e409f9300497411d17c94dd87>。
- `ChatMemory`：`spring-ai-model/src/main/java/org/springframework/ai/chat/memory/ChatMemory.java:34-60`，类注释：`@Deprecated(since = "2.1.0", forRemoval = true)`，替代为 `org.springframework.ai.session.SessionService`，context key 为 `MemoryAdvisor.CONVERSATION_ID`。
- `ChatMemoryRepository`：同目录 `:31-45`，同样 2.1.0 弃用。
- 官方 Chat Memory 文档顶部 WARNING：<https://docs.spring.io/spring-ai/reference/api/chat-memory.html>。

**判断：**

- 如果用 2.1，正确的长期方向是 Session Memory，不是继续扩展 `MessageWindowChatMemory`。
- 1.1.7 项目没有 2.1 的 Session API；不要为了压缩直接升 Spring AI（本项目已冻结 1.1.7）。

### 1.2 旧 ChatMemory（1.x / 2.1 弃用前）能力与限制

**证据：**

- `MessageWindowChatMemory`：`spring-ai-model/src/main/java/org/springframework/ai/chat/memory/MessageWindowChatMemory.java:46-139`
  - `DEFAULT_MAX_MESSAGES = 20`（`:50`）。
  - `process(...)` 先保留 system message；新 system message 会移除所有旧 system message（`:80-95`）。
  - **2.1 版本**在超限时把 cutIndex 前移到最近的 `MessageType.USER`，避免保留 assistant/tool result 而没有其 user 起点（`:116-130`）。
  - **1.1.7 版本**（`v1.1.7` 同路径 `:80-108`）只是从最老的非 system 消息开始删除，**没有 turn 边界对齐**。
- `MessageWindowChatMemory` 默认 builder：`chatMemoryRepository = InMemoryChatMemoryRepository`、`maxMessages = 20`（`:141-160`）。
- 官方 Chat Memory 文档：<https://docs.spring.io/spring-ai/reference/api/chat-memory.html>
  - 明确 `MessageWindowChatMemory` 是 message window，默认 20；2.1 文档描述 turn-boundary eviction，但 API 已弃用。
  - 明确 `JdbcChatMemoryRepository`、`CassandraChatMemoryRepository`、`MongoChatMemoryRepository` **不支持 tool call messages**，保存时静默过滤；要用 tool calling 应改用 Session Memory 的 JDBC repository。
  - 旧 ChatMemory 没有官方摘要/压缩；`MessageWindowChatMemory` 只是淘汰，不是摘要。

**判断：**

- 1.1.7 的 ChatMemory 只有 **message count 窗口**，没有 token 窗口，没有摘要，窗口可能切断 tool call/result 或一轮对话。
- 旧 JDBC/Cassandra/Mongo repository 会静默丢 tool 消息，这是“工具消息完整性”上的硬限制。
- 2.1 的 `MessageWindowChatMemory` 虽有 turn 边界，但已弃用；不应在新设计中把它当长期方案。

### 1.3 Spring AI 2.1 Session Memory：日志、视图、压缩

**证据：**

- `SessionService`：`spring-ai-session/src/main/java/org/springframework/ai/session/SessionService.java:41-208`
  - `appendEvent` / `appendEvents(sessionId, events, expectedVersion)`：追加事件；批量写入是 version-checked CAS（`:109-143`）。
  - `getActiveMessages(sessionId)`：返回 active view 的消息，即发给模型的 context window（`:175`）。
  - `compact(sessionId, trigger, strategy)`：在 active view 上评估 trigger，触发时执行 strategy，并以一次 version-checked append 写入一个 `COMPACTION` boundary + summary events（`:208`）。
- `EventFilter`：`spring-ai-session/src/main/java/org/springframework/ai/session/EventFilter.java:92-200`
  - `EventFilter.active()`：只取 active view 的 `MESSAGE` 事件，不把 compaction 覆盖掉的历史放进 prompt。
  - `lastN(n)`：读取窗口；`applyWindow`（`:162`）会把窗口向前扩展到最近的 turn start，避免以 assistant/tool result 开头。
- `SessionEvent.isTurnStart()`：`spring-ai-session/src/main/java/org/springframework/ai/session/SessionEvent.java:172-180`。turn = 一个 USER message 加上到下一个 USER 之前的 assistant/tool 消息；这是窗口和压缩的原子单位。
- `MessageFilter`：`spring-ai-session/src/main/java/org/springframework/ai/session/MessageFilter.java:85-95`，默认 `skipEmptyMessages()`，跳过无 text、无 tool call、无 media 的 assistant message。
- 官方 Session 文档：<https://docs.spring.io/spring-ai/reference/api/session.html>
- 官方 Event Filter 文档：<https://docs.spring.io/spring-ai/reference/api/session/event-filter.html>
- 官方 ChatClient Integration 文档：<https://docs.spring.io/spring-ai/reference/api/session/chat-client.html>

**判断：**

- 2.1 的核心模型不是“改写历史”，而是 **append-only log + active view**：被压缩的事件仍在 log 里，可 search/recall；只是不再进入 prompt。这一点非常适合“需要历史审计/恢复，但 prompt 必须变短”的场景。
- `lastN` 是读侧窗口；`MessageWindowChatMemory` 是写侧窗口。两者语义不同，不能混用。

### 1.4 压缩触发时机、持久化写点与异步/失败语义

#### 触发时机

**证据：**

- `SessionAdvisors`：`advisors/spring-ai-session-advisor/src/main/java/org/springframework/ai/session/advisor/SessionAdvisors.java:62-120`
  - `compaction(trigger, strategy)` 显式配置；`asyncCompaction(boolean)` 控制是否在回复返回后异步压缩。
- `SessionMemoryAdvisor`：`.../SessionMemoryAdvisor.java:105-340`
  - `DEFAULT_ORDER = HIGHEST_PRECEDENCE + 1000`，位于 tool-calling loop 内，**每个 model round** 的 `before/after` 都会读写 session。
  - `before`（`:178`）：解析并 `findOrCreate` session，读取 active view，构造 prompt，存储请求的 trailing user/tool message。
  - `after`（`:224`）：存储模型回复的 assistant message。
- `SessionTurnAdvisor`：`.../SessionTurnAdvisor.java:111-440`
  - `DEFAULT_ORDER = HIGHEST_PRECEDENCE + 200`，位于 tool loop 外，**每个 ChatClient call（一个 turn）** 一次。
  - `adviseCall`（`:184`）：`findOrCreate`、`answerUnansweredCalls`、`chain.nextCall`、`complete`。
  - `complete`（`:254`）：若 loop 以 returnDirect/limit 结束且没有 model round，补存 tool results；然后 `compactIfTriggered`。
  - `compactIfTriggered`（`:400`）：同步时在返回 reply 前压缩；异步时在 scheduler 上、reply 返回后压缩；同一 session 单飞（`compacting` set）。
  - `compact`（`:438`）：调用 `sessionService.compact`；异常只 WARN，不抛出，回复照常成功；下一次 turn 再试。
- `DefaultSessionService.compact`：`spring-ai-session/src/main/java/org/springframework/ai/session/DefaultSessionService.java:184-268`
  - 先读 event version、最新 boundary、active view，构造 `CompactionRequest`；trigger 不触发则 `unchanged`。
  - 触发后执行 strategy；结果通过 `appendEvents(session.id(), result.toEvents(session.id()), version)` 一次 CAS 写入（`:218`）。
  - 并发 append 覆盖：最多重基 `MAX_REBASES=2`（`:53`）；如果另一个 compaction boundary 先落，返回 unchanged；如果只是新消息，保留新消息并重试同一 summary（`:220-260`）。
- `WindowCompactionStrategy`：`spring-ai-session/src/main/java/org/springframework/ai/session/compaction/WindowCompactionStrategy.java:69-240`
  - 默认 window `lastEvents(20)`（`:69`）；`compact`（`:95`）；`rawCut`（`:151`）；`result`（`:206`）。
  - 固定规则：最新 stored system message pinned；第一个 turn 前的 preamble pinned；无 summarizer 时旧 summary pinned 传递；cut 落在 turn start；cut 覆盖全部时回退到最新 turn，保证“最新 turn 永不压缩”；tokenBudget 先扣除 pinned tokens，保留连续后缀。
- `CompactionWindow`：`.../CompactionWindow.java:40-70`，`lastEvents(n)` / `lastTurns(n)` / `tokenBudget(maxTokens)`。
- `TokenCountTrigger`：`.../TokenCountTrigger.java:55-65`，按 `EventText` 用 JTokkit 估算 active view 的 tokens（pinned system + summary + conversation）。
- `TurnCountTrigger`：`.../TurnCountTrigger.java:45-50`，按非 synthetic USER message 数（turn 数）判断。
- `CompactionRequest`：`.../CompactionRequest.java:34-45`，`currentTurnCount` 只计非 synthetic 的 USER。
- `ChatModelSummarizer`：`.../ChatModelSummarizer.java:57-155`
  - `DEFAULT_OVERLAP_SIZE=2`（`:57`）；默认 system prompt（`:62`）；`summarize`（`:105`）。
  - prior summary 作为上下文；covered events 送给模型；preserved 的前 N 个事件作为 continuity 引用但不总结。
  - 返回 synthetic user shadow prompt + assistant summary 两条消息，保持 user/assistant 交替。
  - 模型调用失败或 summary 为 null/blank：WARN、调用 failure callback、返回空 list；`WindowCompactionStrategy` 得到空 summary 后返回 `unchanged`，**历史视图不变**。

#### 持久化写点

**证据：**

- `SessionMemoryAdvisor.before` 存储 trailing user/tool message；`after` 存储 assistant reply。
- `SessionTurnAdvisor.complete` 存 returnDirect/limit 的 tool results；`answerUnansweredCalls` 在下一 turn 开始前给未回答 tool calls 写 `UNANSWERED_TOOL_RESULT`（`SessionTurnAdvisor.java:122,286`）。
- `DefaultSessionService.compact` 写一个 `COMPACTION` boundary + 每个 summary message 的 synthetic MESSAGE event；**原事件从不修改**。
- `CompactionResult.toEvents`：`.../CompactionResult.java:108-140`，boundary + summary events 同一次 append，boundary 记录 pinned/summary/preserved ids、covered count、tokensEstimatedSaved、strategy。
- `CompactionBoundary.project`：`.../CompactionBoundary.java:155-190`，从最新 boundary 重建 view：pinned → summary → preserved → boundary 之后新事件；旧 boundary 自身不进入 view。
- `SessionService.appendEvents` 是 CAS；`DefaultSessionService` 通过 `expectedVersion` 保证并发下只有一个 compaction 落。

**判断：**

- 写入粒度是 **event/message**，不是整个 turn 事务；一个 turn 可能暂时留下未回答 tool call，由 turn advisor 下一 turn 补占位结果。
- 压缩写入是“boundary + summary 的原子批次”，不是改写老消息；并发用版本 CAS，失败不破坏历史。
- 摘要调用本身不计入 session log（direct ChatModel，无 advisor），但属于一次真实模型调用，应计入项目总并发/成本。

#### 异步/失败语义

**证据：**

- `SessionTurnAdvisor.compactIfTriggered`：同步时在 reply 返回前 compact；异步时 schedule 到 scheduler，reply 先返回；失败 WARN，下一次 turn 重试；同一 session 只允许一个压缩在跑。
- `ChatModelSummarizer`：模型调用异常/空摘要 → WARN + failure callback + view unchanged；`SessionService.compact` 不写任何东西。
- `DefaultSessionService.compact`：并发 append 导致 CAS 失败时重基最多 2 次；另一个 compaction boundary 先落则放弃； busy session 最终可能 unchanged，下一轮再试。
- 官方 Compaction 文档：<https://docs.spring.io/spring-ai/reference/api/session/compaction.html>
  - 明确 “A failed model call or a null or blank reply is logged at WARN, the failure callback is called, and the view is unchanged.”
  - 明确 “An exception from the model call propagates out of SessionService.compact; the SessionTurnAdvisor catches and logs it, so the user's call still succeeds.”
  - 明确 summarizer 是 opt-in；无 summarizer 时只是窗口淘汰，不加摘要。

**判断：**

- 这是“best-effort compaction”：延迟/失败不阻塞回复，但下一次 turn 会重试；失败不会丢历史，也不会产生半截摘要。
- 异步压缩会带来“prompt view 暂时未压缩”的窗口；对成本/上下文限制是最终收敛，不是强同步。
- 摘要调用可能增加一次模型调用延迟；异步模式把这个延迟移出回复路径，但仍占用总并发。

### 1.5 工具消息与 reasoning 完整性

**证据：**

- 官方 ChatClient Integration 文档 “Tool-call integrity”：<https://docs.spring.io/spring-ai/reference/api/session/chat-client.html>
  - 读侧：`lastN` 窗口扩展到 turn start；read guard 丢弃“assistant tool call 未被后续 tool messages 全部回答”或“tool message 没有前置 call”的消息；WARN 提示可能原因。
  - 写侧：tool calls 和 tool results **无论 MessageFilter 如何都存储**；returnDirect/limit 结束的 loop 由 `SessionTurnAdvisor` 补存结果；上一 turn 遗留的未回答 call 由 `UNANSWERED_TOOL_RESULT` 占位。
  - 限制：**一个 session 一次只能有一个 call**；新输入会关闭 pause；请求只带部分 open calls 的 results 时整体不处理，read guard 会丢弃该 reply 和 results。
- `SessionMemoryAdvisor.shouldPersist`（`:317`）：`ToolResponseMessage` 或带 tool calls 的 `AssistantMessage` 总是返回 true；其他消息由 `MessageFilter` 决定。
- `MessageFilter.skipEmptyMessages`（`:85-95`）：跳过无 text、无 tool calls、无 media 的 assistant message。
- `EventText.of`：`.../compaction/EventText.java:43-70`
  - 普通消息渲染 `Role: text`；
  - assistant with tool calls 渲染 `Assistant [tool calls: name(args)]`；
  - `ToolResponseMessage` 渲染 `Tool [responses: name -> data]`；
  - **没有针对 reasoning part 的分支**。

**判断（需在目标版本验证）：**

- 工具 exchange 的原子性在 2.1 设计得较完整：窗口/压缩按 turn 切，read guard 防孤儿，未回答 call 补占位。这是本项目最值得借鉴的部分。
- **reasoning 是薄弱点**：`EventText` 不渲染 reasoning，`ChatModelSummarizer` 的摘要 prompt 很可能不包含 reasoning；`MessageFilter.skipEmptyMessages` 只检查 text/tool calls/media，理论上可能把“只有 reasoning、无 text/tool call/media”的 assistant message 当作空消息跳过。完整 session view 可能仍保留 reasoning parts，但摘要视图不保证。该结论来自源码静态阅读，属于**推断**，使用前应在目标版本用 reasoning 消息实测。

### 1.6 Spring AI 2.1 压缩的适用边界/限制

**证据与判断：**

- **不是自动开启**：必须 `SessionAdvisors.builder(...).compaction(trigger, strategy)` 或显式 `sessionService.compact(...)`；`SessionMemoryAdvisor` 单独只做历史，不做压缩。
- **turn 是原子单位**：窗口/压缩不会切 turn；最新 turn 永远保留，即使它单独超过窗口。
- **pinned 事件不占窗口 slot，但占 token budget**：system prompt/preamble 先扣 token；tokenBudget 要留出空间，或不要把 system prompt 存进 session。
- **token 是估算**：默认 JTokkit 对 `EventText` 估算，不是 provider 精确 tokenizer；与真实计费/上下文上限可能有偏差。
- **摘要是有损的**：covered events 被 summary 替代；被覆盖事件仍在 log 可 recall，但 prompt 只看到 summary。
- **单会话单压缩**：`SessionTurnAdvisor` 同一 session 只允许一个异步压缩；并发调用/多实例需要应用层串行化。
- **存储限制**：2.1 官方 Session repository 主要是 in-memory/JDBC（PG/MySQL/MariaDB/SQLServer/H2）；Redis/Cassandra/Neo4j/Mongo 的 session store 计划在 3.0 前补齐。直接替换现有 Redis 记忆并不现实。
- **旧 ChatMemory**：JDBC/Cassandra/Mongo 静默丢 tool 消息；1.1.7 窗口可能切断 turn；无摘要。
- **reasoning**：源码未在 compaction prompt 中显式保留 reasoning；需要单独验证/设计。

## 2. Vercel AI SDK：prepareStep/messages 与“内建压缩”

### 2.1 没有内建自动记忆/自动压缩

**证据：**

- AI SDK Core 官方 Loop Control：<https://ai-sdk.dev/docs/agents/loop-control>
  - `prepareStep` 在每一步前运行；返回的 `messages` 覆盖会作为后续步骤的 base；`initialMessages`/`responseMessages` 用于重建。
  - 明确 “Use `prepareStep` to mutate the message state... This is useful for compaction, and **you decide when compaction should happen**.”
- AI SDK Core Compaction 文档：<https://ai-sdk.dev/docs/ai-sdk-core/compaction>
  - 明确 “Rather than locking you into a single monolithic compaction algorithm, AI SDK Core provides small, composable, typesafe helpers over `ModelMessage[]`”。
  - 提供 `tokenUsage`、`createSummaryMessage`/`markSummaryMessage`/`isSummaryMessage`/`extractSummary`、`groupMessageExchanges`/`splitMessages`、`mapToolResults`、`validateModelMessages`。
  - “Putting It Together” 示例中，**应用自己**调用 `generateText` 生成 summary，再把 summary 拼回 messages；SDK 不自动调用模型做摘要。
- Compaction cookbook：<https://ai-sdk.dev/cookbook/guides/agent-context-compaction>
  - `prepareStep` 内用 `pruneMessages` 或任意自定义逻辑；`pruneMessages` 只是其中一种压缩方式。
- AI SDK 不是持久化会话层：`messages` 是调用方传入的数组；`useChat`/你的存储负责保存；没有内建 memory repository/compaction service。

**判断：**

- Vercel AI SDK 有**内建压缩工具箱**（pruneMessages；v7 文档的 summary/split/validate helpers），但**没有内建自动摘要/自动触发/持久化记忆服务**。
- 如果问“是否有像 Spring AI Session 那样的自动 compaction”，答案是 **没有**；需要应用在 `prepareStep` 或自己的 agent loop 中实现触发、摘要调用、存储和失败处理。

### 2.2 prepareStep 的实际语义

**证据：**

- 源码：`packages/ai/src/generate-text/prepare-step.ts:36-170`
  - `PrepareStepFunction` 接收 `steps`、`stepNumber`、`model`、`instructions`、`messages`、`initialMessages`、`responseMessages`、`runtimeContext`、`toolsContext` 等。
  - 返回 `messages?: Array<ModelMessage>`；注释明确 “The override carries forward to later steps.”
- 源码：`packages/ai/src/generate-text/generate-text.ts:1097-1167`，每个 step 调用 `prepareStep?.({...})`，并使用返回的 model/instructions/tools/toolChoice 等。
- 官方 Stream Text 参考：<https://ai-sdk.dev/docs/reference/ai-sdk-core/stream-text>（`prepareStep` 参数：可修改 model、call settings、tool choice、active tools、instructions、input messages）。
- 官方 Loop Control 文档：<https://ai-sdk.dev/docs/agents/loop-control>
  - `messages` 是 loop 当前消息状态；返回覆盖后，后续步骤以它为基础；新的 assistant/tool response 继续追加。
  - `messages` 包含 steering messages；如果覆盖时重建 messages，需要自己把 steering messages 加回。

**判断：**

- `prepareStep` 是**每步拦截器**，不是压缩器；它让应用有机会改写 messages，但不判断“何时该压缩”、不调用摘要模型、不持久化。
- 覆盖 `messages` 会影响后续 steps，所以一旦删掉某段历史，后续步骤也看不到；调用方必须保留 system/tool 配对等不变量。

### 2.3 pruneMessages 与 compaction helpers

**证据：**

- `pruneMessages` 源码：`packages/ai/src/generate-text/prune-messages.ts:17-65+`
  - `reasoning: 'all' | 'before-last-message' | 'none'`，删除 assistant message 中的 reasoning/reasoning-file parts。
  - `toolCalls` 支持 `'all' | 'before-last-message' | 'before-last-N-messages' | 'none' | Array<{type, tools?}>`。
  - `emptyMessages: 'keep' | 'remove'`。
  - 实现会保留被最后 N 条消息引用的 tool call/result 和 approval request/response，避免孤儿；对 reasoning 组有“删除后续内容时整组删除”的处理。
- 官方 Compaction 文档：`splitMessages` 按 exchange 边界分组（system/custom/user/assistant/tool-exchange），支持 `keepRecentExchanges` 或 `maxRecentTokens`；`keepCurrentTurn` 默认 true；`mapToolResults` 截断/替换大 tool result；`validateModelMessages` 检查 tool-call/result、approval 配对、空消息、pending client tool calls。
- cookbook 示例：`pruneMessages({ reasoning:'all', toolCalls:'before-last-3-messages', emptyMessages:'remove' })`。

**判断：**

- `pruneMessages` 是**同步、零模型调用**的删除/裁剪工具；不是摘要。
- `splitMessages`/`validateModelMessages` 是 v7 文档中的 composable helpers；它们解决“在哪儿切”和“切完是否合法”，但仍不自动摘要。
- 文档中的 `createSummaryMessage`/`extractSummary` 只是“摘要消息标记/提取”工具；摘要内容仍由应用调用 `generateText` 生成。
- **版本注意**：当前 main `packages/ai/src/index.ts` / `generate-text/index.ts` 只明确导出 `prepareStep` 类型和 `pruneMessages`；我没有在源码 index 中找到 `createSummaryMessage`/`splitMessages` 的导出（文档已描述）。使用前必须按目标 `ai` 版本核实这些 helper 是否可用，不能假定稳定版 6.x 有。

### 2.4 Vercel 的异步/失败语义

**证据：**

- 官方文档没有内建 compaction 的异步调度、重试、CAS 或 failure callback；这些由应用实现。
- `prepareStep` 可以是 async；它会在该 step 的模型调用前执行，若内部调用摘要模型，会增加该 step 延迟；异常按调用方逻辑传播。
- 没有内建 memory repository；消息持久化/恢复由 `useChat` 或应用存储负责。

**判断：**

- Vercel 方案灵活、无侵入，但把触发、并发、持久化、失败恢复全部交给应用；不适合直接当“自动压缩”能力。
- 对本项目（Java/Spring AI）只能借鉴“在调用前改写 prompt view”“按 exchange 边界切”“校验 tool pairing”的思想，不能引入 TS 库。

## 3. 对照表

| 维度 | Spring AI 2.1 Session | Spring AI 1.1.7 ChatMemory | Vercel AI SDK (v7 docs / Core) |
|---|---|---|---|
| 记忆模型 | append-only event log + active view | 消息列表 + `ChatMemoryRepository` | 调用方传入 `messages`，无内建持久化 |
| 窗口 | `EventFilter.lastN`（读侧，turn-aware）+ compaction window | `MessageWindowChatMemory` message-count（默认 20） | `prepareStep` 返回 messages；`pruneMessages`/`splitMessages` 自定义 |
| token 窗口 | `tokenBudget` / `TokenCountTrigger`（JTokkit 估算） | 无内建 token 窗口 | `tokenUsage`（实际 usage）或自定义估算；文档示例 JSON 长度/4 |
| 摘要 | **有**：`ChatModelSummarizer`（可选）+ rolling summary | **无** | **无自动**；文档提供 summary 消息 helper，摘要调用由应用写 |
| 自动触发 | 需显式 `compaction(trigger,strategy)`；每 turn 后检查 | 无 | 无；应用在 `prepareStep` 判断 |
| 持久化写点 | advisor before/after + turn advisor + compact CAS append | advisor `chatMemory.add` / repository saveAll | 无；应用存储 |
| 失败语义 | 摘要失败 view unchanged；compaction 失败 WARN，下一 turn 重试 | 无压缩；窗口直接淘汰 | 应用自行处理；无内建 fallback |
| 异步 | `asyncCompaction(true)` scheduler；单 session 单飞 | 无 | 应用自行异步；`prepareStep` 本身可 async 但阻塞 step |
| tool 完整性 | 读写 guard + 未回答 call 占位 + turn 边界 | 1.1.7 窗口可能切断；JDBC/Cassandra/Mongo 丢 tool 消息 | `pruneMessages`/`splitMessages`/`validateModelMessages` 提供工具配对保护 |
| reasoning | 完整 view 保留；compaction prompt 不显式渲染（推断） | 取决于 message 存储；无摘要 | `pruneMessages` 可显式删除 reasoning；摘要由应用处理 |
| 适用 | 新 2.1 应用、JDBC session、需要审计/recall | 旧 1.x 简单记忆 | 自定义 TS agent loop；无自动记忆 |

## 4. 本项目（固定 Spring AI 1.1.7）可借鉴点

### 4.1 不能做什么

- 不能直接引入 `spring-ai-session` / `spring-ai-session-advisor` 的 2.1 类，也不能升级 Spring AI：`backend/pom.xml:22` 固定 1.1.7，enforcer `:196-207` 明确只允许 1.1.7（`ReasoningAwareOpenAiChatModel` 冻结该版语义）。升级需先评审，不能作为本批上下文压缩的顺手改动。
- 不能把 Vercel 的 `prepareStep`/`pruneMessages` helper 当 Java 库使用；只能借鉴语义。
- 不能把 AI 会话/pending/摘要写进数据库表：项目 AGENTS 明确 AI 会话数据不得借数据库表存储；Spring AI 2.1 的 JDBC Session 也不是本项目的合规存储。

### 4.2 可借鉴的设计

1. **完整日志 + 派生 prompt view**
   - 保留完整消息/事件（现有 transcript/Redis 运行态），压缩只影响“发给模型的视图”，不删除原始历史；这样失败可回退、可审计、可 recall。
   - Spring AI 2.1 的 `CompactionBoundary.project` 是参考：view = pinned + summary + preserved + 新事件；本项目可以在现有存储上实现等价“视图选择”，不需要改历史格式。

2. **turn 边界裁剪**
   - 任何窗口/压缩都以 USER message 为起点，保留 tool call + tool result 的完整 exchange；不要从 assistant/tool result 开始。
   - 最新 turn 永远保留；如果单 turn 超预算，也要保留，不能切一半。
   - 1.1.7 的 `MessageWindowChatMemory` 不具备该语义；需要在项目自己的上下文组装层实现，不能依赖它。

3. **触发条件用“实际/估算 token + turn 数”**
   - 不要只按 message count；系统提示词、工具 schema、tool results 都占 token。
   - 可以用 provider usage（如果项目已有）或统一估算；阈值应留出 pinned system/tool schema 的空间。
   - 参考 Spring AI `TurnCountTrigger`/`TokenCountTrigger`/`CompositeCompactionTrigger`。

4. **摘要失败必须保留旧视图**
   - 摘要模型调用失败/空结果时，继续使用旧 view，不删除历史，不写半截摘要；记录可观测失败并下一轮重试。
   - 参考 `ChatModelSummarizer` 的 `declined` 与 `CompactionResult.unchanged`；不要“为了成功”用空摘要覆盖。
   - 摘要作为 synthetic user/assistant 对（shadow prompt + summary）还是项目现有摘要消息格式，应沿用项目协议，不新增隐藏状态。

5. **压缩写入用版本/CAS + 单会话单飞**
   - 多实例/并发下，摘要写入必须带 fence/version，旧摘要不能覆盖新视图；失败不能破坏旧视图。
   - 同一 session 同时只允许一个压缩；参考 `SessionTurnAdvisor` 的 `compacting` set 与 `DefaultSessionService` 的 `expectedVersion`/`MAX_REBASES`。
   - 本项目默认多实例 Redis Cluster；不能用进程本地锁当唯一协调。

6. **异步 best-effort**
   - 摘要模型调用会占用项目“所有模型调用总并发 10”的额度；必须计入统一并发，不能开旁路。
   - 可把压缩放到回复返回后异步执行，但失败只 WARN/重试，不阻塞回复；同时保证单会话单飞、有界队列/拒绝策略。
   - 不要在请求路径上做无界摘要；不要在失败时静默把历史当作已压缩。

7. **工具完整性**
   - 裁剪/摘要时保留 tool call + tool result 原子 exchange；不要产生孤儿 tool result 或未回答 tool call。
   - 对未回答的 tool call（HITL 暂停、失败中断）：要么保留 call+占位 result，要么整组移出 prompt；不能只留一半。
   - 参考 Spring AI 的 read guard / `UNANSWERED_TOOL_RESULT` / `NOT_RUN_TOOL_RESULT` 语义，但使用项目自己的 pending/confirm 状态，不照搬英文占位文案。

8. **reasoning 需要单独决策**
   - Spring AI 2.1 的完整 view 保留 Message parts，但 `EventText`/摘要 prompt 未显式渲染 reasoning；`skipEmptyMessages` 也可能把 reasoning-only assistant 当空消息。**推断**，需实测。
   - 本项目如果产品依赖推理内容（展示/记忆），应在压缩前明确：reasoning 是否进入摘要、是否原样保留、是否只保留最近 turn；不要把 reasoning 当普通 text 静默丢弃。

### 4.3 最小落地建议（概念层，不执行）

- 在现有上下文组装处增加一个 `PromptView` 选择器：
  - `maxTurns` / `maxTokens` 触发；
  - 从最新 USER 向前保留完整 turn；
  - system/tool schema 单独计入预算；
  - 超出部分生成 summary（一次模型调用，受总并发 10 约束），失败回退旧 view；
  - summary 写入带版本/fence，单会话单飞。
- 不要改 `MessageWindowChatMemory` 或升级 Spring AI；不要新增数据库表；不要照搬 2.1 的 `SessionRepository` 接口。
- 先做离线/单测：turn 边界、tool pair 完整、summary 失败不改 view、并发 CAS、重复触发不重复摘要；再做真实模型/Redis 多实例验证。
- 如果只是要“短期止血”，先实现 **turn-aware hard window**（无摘要），比“有损摘要但可能丢 tool/reasoning”风险更低；摘要作为第二阶段。

## 5. 证据 / 推断分栏

| # | 证据（官方源） | URL | 推断/边界 |
|---|---|---|---|
| 1 | Spring AI 2.1.0 发布；ChatMemory 2.1 弃用、3.0 移除；Session Memory 为替代 | <https://github.com/spring-projects/spring-ai/releases/tag/v2.1.0>；<https://docs.spring.io/spring-ai/reference/api/chat-memory.html> | 本项目 1.1.7 不能直接使用 2.1 Session API；升级需评审 |
| 2 | `MessageWindowChatMemory` 默认 20，system 保留；2.1 有 turn-boundary，1.1.7 直接删最老非 system | `spring-ai-model/.../MessageWindowChatMemory.java:46-139`（v2.1.0）；`v1.1.7` 同路径 `:80-108` | 1.1.7 窗口可能切断 tool exchange；不能当 turn-aware |
| 3 | 旧 JDBC/Cassandra/Mongo ChatMemory 不支持 tool messages，静默过滤 | <https://docs.spring.io/spring-ai/reference/api/chat-memory.html> | 旧 ChatMemory 的工具完整性不足 |
| 4 | SessionService `compact` + `appendEvents` CAS + active view | `spring-ai-session/.../SessionService.java:109-208`；`DefaultSessionService.java:184-268` | 压缩是“append boundary + summary”，不改历史；适合审计/回退 |
| 5 | `WindowCompactionStrategy` 支持 lastEvents/lastTurns/tokenBudget；cut 在 turn start；最新 turn 保留 | `.../WindowCompactionStrategy.java:69-240`；`CompactionWindow.java:40-70` | 窗口裁剪不能切 turn；token budget 需扣 pinned |
| 6 | `ChatModelSummarizer` 滚动摘要；失败/空摘要 view unchanged；WARN + callback | `.../ChatModelSummarizer.java:57-155`；<https://docs.spring.io/spring-ai/reference/api/session/compaction.html> | 摘要失败不丢历史；摘要是有损的；调用是真实模型调用 |
| 7 | `SessionTurnAdvisor` 在 ChatClient call 后触发；async 可后置；失败 WARN 重试；单 session 单飞 | `.../SessionTurnAdvisor.java:111-440`；<https://docs.spring.io/spring-ai/reference/api/session/chat-client.html> | 压缩不是自动开启；异步是最终收敛，不是强同步 |
| 8 | tool call/result 总是存储；read guard 丢孤儿；未回答 call 补 `UNANSWERED_TOOL_RESULT`；一 session 一次一个 call | <https://docs.spring.io/spring-ai/reference/api/session/chat-client.html>；`SessionMemoryAdvisor.java:317` | 工具完整性值得借鉴；并发调用要串行化 |
| 9 | `EventText` 只渲染 user/assistant/tool（含 tool calls/results），无 reasoning 分支；`skipEmptyMessages` 只看 text/tool calls/media | `.../compaction/EventText.java:43-70`；`.../MessageFilter.java:85-95` | **推断**：reasoning 可能不进入摘要/被当空消息；需目标版本实测 |
| 10 | Vercel `prepareStep` 可覆盖 `messages`，覆盖向后传递；每 step 前执行 | `packages/ai/src/generate-text/prepare-step.ts:36-170`；<https://ai-sdk.dev/docs/agents/loop-control> | 是每步拦截器，不是自动压缩器；删掉的消息后续步骤也看不到 |
| 11 | `pruneMessages` 删除 reasoning/tool calls/empty messages，保留最后 N 条相关 tool pair | `packages/ai/src/generate-text/prune-messages.ts:17-65`；<https://ai-sdk.dev/cookbook/guides/agent-context-compaction> | 零模型调用裁剪；不是摘要；v6/v7 可用性需按版本核实 |
| 12 | v7 Compaction 文档：tokenUsage、summary message helpers、splitMessages、mapToolResults、validateModelMessages；摘要调用由应用写 | <https://ai-sdk.dev/docs/ai-sdk-core/compaction> | **无自动摘要服务**；helpers 文档与当前 main 导出需核对 |
| 13 | 本项目固定 Spring AI 1.1.7，enforcer 只允许该版本 | `backend/pom.xml:22,196-207` | 不得升级/引入 2.1；只能借鉴设计 |

## 6. 参考链接

**Spring AI：**

- v2.1.0 release：<https://github.com/spring-projects/spring-ai/releases/tag/v2.1.0>
- main commit：<https://github.com/spring-projects/spring-ai/commit/f6433606e9d6459e409f9300497411d17c94dd87>
- ChatMemory：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/ChatMemory.java>
- MessageWindowChatMemory：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/MessageWindowChatMemory.java>
- ChatMemoryRepository：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/ChatMemoryRepository.java>
- SessionService：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/SessionService.java>
- DefaultSessionService：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/DefaultSessionService.java>
- EventFilter：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/EventFilter.java>
- SessionEvent：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/SessionEvent.java>
- MessageFilter：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/MessageFilter.java>
- WindowCompactionStrategy：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/compaction/WindowCompactionStrategy.java>
- ChatModelSummarizer：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/compaction/ChatModelSummarizer.java>
- CompactionBoundary/Result/Request/Window/Triggers：同目录
- SessionMemoryAdvisor：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-session-advisor/src/main/java/org/springframework/ai/session/advisor/SessionMemoryAdvisor.java>
- SessionTurnAdvisor：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-session-advisor/src/main/java/org/springframework/ai/session/advisor/SessionTurnAdvisor.java>
- SessionAdvisors：<https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-session-advisor/src/main/java/org/springframework/ai/session/advisor/SessionAdvisors.java>
- 官方文档 Chat Memory：<https://docs.spring.io/spring-ai/reference/api/chat-memory.html>
- 官方文档 Session：<https://docs.spring.io/spring-ai/reference/api/session.html>
- 官方文档 Compaction：<https://docs.spring.io/spring-ai/reference/api/session/compaction.html>
- 官方文档 Event Filter：<https://docs.spring.io/spring-ai/reference/api/session/event-filter.html>
- 官方文档 ChatClient Integration：<https://docs.spring.io/spring-ai/reference/api/session/chat-client.html>
- 1.1.7 MessageWindowChatMemory：<https://github.com/spring-projects/spring-ai/blob/v1.1.7/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/MessageWindowChatMemory.java>

**Vercel AI SDK：**

- Stream Text 参考：<https://ai-sdk.dev/docs/reference/ai-sdk-core/stream-text>
- Loop Control：<https://ai-sdk.dev/docs/agents/loop-control>
- Compaction：<https://ai-sdk.dev/docs/ai-sdk-core/compaction>
- Compaction cookbook：<https://ai-sdk.dev/cookbook/guides/agent-context-compaction>
- `prepare-step.ts`：<https://github.com/vercel/ai/blob/main/packages/ai/src/generate-text/prepare-step.ts>
- `prune-messages.ts`：<https://github.com/vercel/ai/blob/main/packages/ai/src/generate-text/prune-messages.ts>
- `generate-text.ts`：<https://github.com/vercel/ai/blob/main/packages/ai/src/generate-text/generate-text.ts>
- `packages/ai/package.json`：<https://github.com/vercel/ai/blob/main/packages/ai/package.json>

---

**功能逻辑变化：无（仅只读调研，未修改项目/测试/服务/git，未派 agent）。** 目标文件路径为 `<RUNTIME_LOG_DIR>/context-compaction-research-20261211/spring-ai-vercel.md`；本子代理无写文件工具，未实际创建该文件。