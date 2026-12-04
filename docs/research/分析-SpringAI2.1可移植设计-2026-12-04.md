# 分析：Spring AI 2.1 可移植设计（2026-12-04）

> 本文只沉淀源码/静态研究结论，不代表已实施或已验证。未修改代码、未升级依赖、未复制库源码。
>
> - 当前固定：Spring Boot **3.5.14**、Spring AI **1.1.7**（`backend/pom.xml:9-22`，enforcer 只允许 1.1.7）。
> - 官方最新：Spring AI **2.1.0 GA**（2026-11-20，tag `v2.1.0`）；2.1 构建于 Spring Boot 4.2，不升级。
> - 证据：[2.1.0 发布公告](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/) · [v2.1.0 Release](https://github.com/spring-projects/spring-ai/releases/tag/v2.1.0)
> - 1.1.x 最新补丁 v1.1.8 未回移 2.1 的 turn-aware 裁剪/parts 模型，升级 1.1.8 不能替代本文结论。
> - **NOT_RUN**：真实模型、真实上游 SSE、Redis/Cluster、编译、测试、启动、动态等价验证全部未执行。

## 0. 决策总表

| 主题 | 结论 | 关键理由 |
|---|---|---|
| 压缩摘要 pin + USER 切口 | **建议融入** | 记忆一致性：摘要不得被裁，切口对齐 `USER`；无后续 `USER` 时保留 tool-pair 安全退路 |
| `finish_reason=length` 时工具调用禁止交付 | **建议融入** | 在 `finish` 边界整响应拒绝；length 下即使 `{}`/完整 JSON 也禁止，不做可解析性判断 |
| 空/空白工具参数归一 `{}` | **需真实证据，默认不动** | 会把缺参/截断伪装成合法调用 |
| 退避常量/公式单点化 | **建议融入（独立低优先维护项）** | 只共享常量/纯函数；两套策略外壳、预算、Retry-After 保留 |
| 提前 barrier（`tool_calls` 即收口） | **需真实证据，默认不做** | 取消、迟到 reasoning/usage、重入风险未验证 |
| 缺 id/index 的工具续帧容错 | **明确不做（钉住现状）** | `resolveToolCall` 已覆盖有 id 无 index 与无 id/index 续帧；首帧无身份/并行冲突继续 fail-closed |
| native usage 明细保留 | **需真实证据，默认不动** | 避免累计三维与单轮 native 混口径 |
| Session API / JDBC session | **明确不做** | 2.x 新模块；JDBC 与项目 AI 数据库边界冲突；TTL 60 天不符 |
| MessagePart / 2.1 MessageAggregator | **明确不做** | 1.1.7 无 parts 模型，无法编译/移植 |
| ToolCallDecisions / 批量原子暂停 | **明确不做（待产品）** | 改变“逐条执行、逐条等待”的现有语义 |
| actuator / Micrometer registry | **明确不做** | 新依赖/新平台，超出范围 |
| 压缩 CAS 冲突 rebase | **明确不做（本批）** | 当前 5 次重读重算已正确；rebase 需稳定事件 id |
| 双订阅隔离 | **只补回归测试** | `Flux.defer` 已每订阅新建独立状态，不记生产缺陷 |
| CAS / generation / fence / HITL / RunStore | **当前已更强，保留** | 比 2.1 ChatMemory 线更完整，不能替换 |
| 两个 OpenAI 补丁类 | **1.1.7 必须保留** | 2.1 替代依赖 Boot 4.2/parts/SDK，不能提前删 |

## 1. 建议融入

### 1.1 压缩摘要 pin + USER 切口（对话存储与压缩）

**当前代码位置**

- 摘要产物：`context/RollingSummarizer.java:281-294`（`compacted=true` 的 `UserMessage`，放在 system 后、保留 turns 前）。
- 写路径裁剪：`memory/RunMemoryMerge.java:285-305`（`trimKeepingToolPairs` 只跳过 `TOOL`，不保护摘要，也不保证从 `USER` 开始）。
- 读路径裁剪：`context/MemoryWindow.java:220-247`（`dropOldestTurns` 把摘要当普通 turn，可整段淘汰）。
- 硬截断：`context/HardTrim.java:68-77`（同样把摘要作为最旧 turn 丢弃）。
- turn 工具：`context/ConversationTurns.java:43-58`（已有按 `UserMessage` 切段能力）。

**官方 2.1 机制（tag `v2.1.0`）**

- [`WindowCompactionStrategy`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/compaction/WindowCompactionStrategy.java)：pin 最新 stored system、preamble、prior summary；pinned 先占 token 预算、不占 event/turn 槽位；cut 对齐 turn start；最新 turn 永不裁。
- [`MessageWindowChatMemory`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/MessageWindowChatMemory.java) 与 [`EventFilter.lastN`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/EventFilter.java)：切口对齐 `USER`，窗口向前扩展到 turn 起点。

**兼容 1.1.7 的最小设计**

- 统一识别摘要：复用 `RunMemoryMerge.isCompactionDigest` 或 `SyntheticMessages.isCompactionSummary`。
- 三处裁剪把摘要作为 pinned：不进入可裁 body；`maxMessages` 和 turn 数只算非 pinned 正文，token 预算必须包含 pinned 摘要；摘要自身超预算时保留摘要并如实 `stillOverBudget`。
- `trimKeepingToolPairs` 用 `ConversationTurns.split` 把 cut 对齐 `USER` 段起点；无后续 `USER` 时保留 tool-pair 安全退路（不拆 `TOOL` 配对），禁止裁出空窗。活跃 run 按 `protectedRunIds` 保留；`MemoryWindow`/`HardTrim` 的 HITL 按 `protectedToolCallIds` 保留，`trimKeepingToolPairs` 不虚构 HITL id 参数。
- 不新增依赖、不复制 2.1 代码。

**价值 / 风险**

- 价值：摘要与 turn 切口一致，避免同一 turn 被拆开、摘要被边界挤掉，造成记忆前后不一致。
- 风险：保留更多消息可能更早触顶（L1 压缩或上游 400）；需补“摘要 + 40 条 + L3”用例，实际触发频率待真实长会话验证。
- 本项定位为记忆一致性修正，不宣称当前实现必然触发上游 400。

### 1.2 `finish_reason=length` 时整响应工具调用禁止交付/执行（流式工具）

**当前代码位置**

- `ResponseBoundOpenAiApi.java:318-337`：`finish()` 在流结束无条件补发聚合后的工具调用，不判断 `finishReason`。
- `ResponseBoundOpenAiApi.java:412-423`：`validateCompletion` 只要求 id/type/name 非空及 `arguments != null`；空串和空白串仍可通过。
- `ai/gate/SpToolCallingManager.java:1474-1485`、`:1513-1523`：工具回调解析失败会进入错误文本回模型，仍计入步数/追踪。

**官方 2.1 机制**

- [`AssistantMessage`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/AssistantMessage.java) / [`ToolCallPart`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/part/ToolCallPart.java)：partial tool call 在类型层就不是 tool call，`getToolCalls()` 跳过。
- [`DefaultToolCallingManager`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)：只有完整调用才进入执行。

**兼容 1.1.7 的最小设计**

- 在 `ResponseBoundOpenAiApi.finish()` 边界判定终端 `finishReason`：为 `LENGTH` 时，该响应累计的任何工具调用一律不交付、不执行；正文/推理按现有补帧语义处理。
- 不做“参数是否可解析”判断：`length` 下即使参数是完整合法 JSON（含 `{}`）也禁止，避免把截断伪装成可用调用。
- 不改 `SpToolCallingManager` 参数契约，不在该框架补丁类引入 Jackson/`ObjectMapper` 反向依赖；判断只依赖 `finishReason`。
- 其他 `finish_reason`（`tool_calls`/`stop`）行为不变。

**价值 / 风险**

- 价值：截断响应不再触发工具执行、计步或错误回填。
- 风险：极少数上游以 `length` 结尾但工具调用实际完整可用的场景会被拒绝；需真实上游形态确认。

### 1.3 退避常量/公式单点化（请求与重试）

**当前代码位置**

- `ai/config/AiRetryDefaults.java:44-108`：`MAX_ATTEMPTS=3`、`INITIAL_BACKOFF_MS=500`、`MAX_BACKOFF_MS=5000`、`JITTER_RATIO=0.25`、`MULTIPLIER=2`。
- `ai/run/RetryBackoff.java:29-56`：同一组 `BASE_MS=500`、`MAX_MS=5000`、`JITTER_RATIO=0.25`，另有预算收缩。
- 两套都用于真实路径，不是重复官方，而是内部两份数学。

**官方 2.1 机制**

- [`RetryUtils`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-retry/src/main/java/org/springframework/ai/retry/RetryUtils.java) 改用 Spring Framework 7 retry，默认 10 次/2s×5/3min；[`OpenAiChatOptions.maxRetries`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatOptions.java) 只交给 SDK 客户端。
- 官方没有“抖动 + 预算收缩 + Retry-After”的现成策略，不能直接替换。

**兼容 1.1.7 的最小设计**

- 提取包内 `BackoffMath`：只共享常量与纯函数（base/max/multiplier/jitter、指数、clamp）。
- 保留 `AiRetryDefaults`/`RetryBackoff` 两套策略外壳：各自预算收缩、`Retry-After`、停止条件不动。
- 加一条测试断言两处常量/公式一致；不新增重试层。

**价值 / 风险**

- 价值：调参单点，防漂移。
- 风险：低；独立低优先维护项，不阻塞功能批次。

## 2. 需真实证据后评估

### 2.1 提前 barrier：`finish_reason=tool_calls` 即收口

**当前实现**

- `ResponseBoundOpenAiApi.java:318-337`：barrier 流结束才发补帧；`:101-107` 每订阅 `ResponseState`。
- `ResilientChatService.java:1386-1408`：看门狗/`settled` 负责流结束。

**官方 2.1 机制**

- [`OpenAiChatModel`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java) 的 `toStreamedChatResponses`/`ChunkMerger.toolCallsDone`：`finish_reason=tool_calls` 时立即合并发送完整 tool call；流中途结束（如 `length`）再 flush。

**最小设计（若证据支持）**

- 在 `ResponseState.emitLive` 检测 `finishReason=TOOL_CALLS` 且单一有效 choice：立即幂等发补帧、清空 tool aggregate；后续只透传普通分片。
- 必须定义 finish 之后 reasoning/usage 的归属；不要重复发全量文本。

**证据缺口 / 风险**

- 需真实上游确认是否存在“finish 后仍发 reasoning/usage”以及延迟关流。
- 取消：收口后上游取消/客户端取消的迟到帧顺序未验证，可能产生补帧与取消竞态。
- 迟到 reasoning/usage：提前收口会改变其归属，当前“尽量保留”语义可能丢失。
- 重入：`toolAggregateFinished` 后再次出现工具调用会走 `startIndependentToolCalls`，提前收口需明确该路径。
- **未验证，默认不做。**

### 2.2 空/空白工具参数归一 `{}`

**当前实现**

- `ai/run/PendingToolCall.java` 的 `arguments` 可为 null；`ai/gate/SpToolCallingManager.java:4164-4181` 的 `newPendings` 直接复制 `call.arguments()`。
- 工具执行入口在 `SpToolCallingManager.java:1474-1485` 附近解析参数。

**官方 2.1 机制**

- [`DefaultToolCallingManager`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)：空白参数归一为 `"{}"`，用于零参工具/流式 null 参数容错。

**最小设计（若证据支持）**

- 仅在入口把空白/缺失参数归一为 `"{}"`，不改变已有非空参数。

**证据缺口 / 风险**

- 会把“模型未发参数”“参数被截断”“上游漏传”伪装成合法零参调用，无法与真正的零参调用区分。
- **未验证，默认不动**；需先抓到真实上游零参形态再决定。

### 2.3 native usage 明细保留

**当前实现**

- `ai/context/ContextMeter.java:97-141`：R1 空帧忽略、R2 重复去重、R3 最后非空采纳、R4 prompt 回退判脏；`:140` 直接用 `usage.getNativeUsage()` 覆盖。
- `ai/run/UsageDetails.java:44-76`：从 native usage 提取 cached/reasoning tokens。
- 1.1.7 `UsageCalculator.getCumulativeUsage` 产出的 `DefaultUsage` 丢失 nativeUsage；后续累计帧可能把已有明细覆盖成 null。

**官方 2.1 机制**

- [`OpenAiChatModel`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java) `currentUsage`：`CompletionUsage` → `DefaultUsage`，含 `cacheRead`。
- [`UsageAccumulator`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/UsageAccumulator.java)：跨工具轮累计；末轮无 usage 时补 usage-only 帧。

**最小设计（若证据支持）**

- `ContextMeter.accept`：`usage.getNativeUsage()` 为 null 时保留已有非空 nativeUsage；只有非空 native 才覆盖。只影响 observability 字段。
- 不引入 `UsageAccumulator` 结构。

**证据缺口 / 风险**

- `UsageCalculator.getCumulativeUsage` 是累计三维（prompt/completion/total），与单轮 `nativeUsage` 明细不是同一口径；直接保留或覆盖会混口径。
- 需确认真实上游是否返回 cached/reasoning tokens，以及累计帧出现顺序；无证据前默认不动。

## 3. 明确不做

1. **Session API / SessionRepository / JDBC session**：2.1 新 `spring-ai-session` 模块（[`DefaultSessionService`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/DefaultSessionService.java)）；新增依赖被禁止，JDBC 落库违反项目 AI 数据库边界，默认 60 天 TTL 不符合 24h 规则。
2. **MessagePart / 2.1 MessageAggregator**：依赖 2.x parts 模型（[`AssistantMessage`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/AssistantMessage.java)、[`MessageAggregator`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/model/MessageAggregator.java)）；1.1.7 无法编译，重写等于复制框架。
3. **缺 id/index 的工具续帧“容错”**：当前 `ResponseBoundOpenAiApi.resolveToolCall`（`:282-305`）已支持有 id 无 index 的单帧，以及无 id/index 的续帧归入 `lastToolCall`；首帧无身份、id/index 冲突、并行多工具继续 fail-closed。只钉住现状并补回归测试，不新增“猜上一条”的推断分支。
4. **ToolCallDecisions / 批量原子暂停**：2.1 [`ToolCallDecisions`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/ToolCallDecisions.java) 语义是“一条需确认则整批不跑”；当前项目逐条执行/逐条 park，改变会牺牲“边跑边等”，需产品决策，不在本批。
5. **压缩 CAS 冲突 rebase**：2.1 [`DefaultSessionService.compact`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/DefaultSessionService.java) 在 append 冲突时保留摘要、重放新事件，最多 2 次；当前 `compactBeforeRequest` 已 5 次重读重算，rebase 需要稳定事件 id，当前没有，风险高、收益有限。
6. **ToolCallLimits 40/150**：2.1 [`DefaultToolCallingManager`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)；当前 `max-tool-steps=25` 是跨挂起累计的步数笼，语义不同，不能替换。
7. **多 choice 工具执行**：当前“多 choice + 工具调用直接失败关闭”比 2.1“只执行第一个带调用 choice”更安全，保持。
8. **actuator / Micrometer registry**：2.1 观测基于 Micrometer（[observability 文档](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-docs/src/main/antora/modules/ROOT/pages/observability/index.adoc)）；新增依赖/平台，当前 `ObservationRegistry.NOOP` + `AiTrace` 足够。
9. **StructuredOutput / ChatClient.entity**：2.1 结构化输出面向模型 DTO，与当前自然语言+工具协议无关，不引入。
10. **升级 Spring AI / Spring Boot**：2.1 需要 Boot 4.2；当前 Boot 3.5.14 + AI 1.1.7 固定，不在本次范围。

## 4. 当前已更强、无需替换

### 4.1 CAS / generation / fence / run 块

- 当前：`RedisChatMemoryRepository.upsertRun` 按 run 块合并 + version CAS + generation tombstone（`:556-600`）；`replaceWindow` 一次 CAS、冲突放弃（`:709-756`）；`LeaseService`/`RunStore` 提供 run 租约与 fence。
- 2.1：[`DefaultSessionService.appendEvents`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/DefaultSessionService.java) 版本 CAS；ChatMemory 线仍无 CAS。
- 结论：保留；当前 generation tombstone 更适合“清空后不复活”。

### 4.2 HITL / 恢复 / RunStore

- 当前：`ConfirmGate.java:714` 确认门无上限；`SpToolCallingManager.java:832-862` park；`RunStore` 快照/pending/台账；`ResumeService.java:1113` 带租约续跑；`StartupResumeRunner` 扫描。
- 2.1：[`ToolCallDecisions`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/ToolCallDecisions.java) + [`ToolCallingAdvisor`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java) 无状态暂停；框架不保存等待状态。
- 结论：保留现有逐条模型；2.1 只借“allow/deny、awaiting key、恢复即普通请求”的术语，不替换。

### 4.3 流式 barrier / 正文与 reasoning 拼接

- 当前：`ResponseBoundOpenAiApi` 的 `ChoiceText` 自行累加正文/推理，补帧注入；绕开 1.1.7 `OpenAiStreamFunctionCallingHelper.merge` 的 last-wins 缺陷。
- 2.1：[`OpenAiChatModel`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java) `ChunkMerger` 显式拼接 content/reasoning；parts 聚合。
- 结论：保持现状；不要为“少一条补帧”改成只补 reasoning。

### 4.4 多 choice / 多工具 / 每订阅状态

- 多 choice + 工具：当前 fail-closed（`ResponseBoundOpenAiApi.java:241-255`）；2.1 只执行第一个带调用 choice。当前更安全，保持。
- 多工具：当前 `executeBatch` 顺序逐条隔离 + `max-tool-steps=25`；2.1 顺序 + 40/150 限额。语义不同，保持。
- 双订阅：`deferToolCalls` 用 `Flux.defer` 每订阅新建 `ResponseState`（`ResponseBoundOpenAiApi.java:101-107`），`ResilientChatService` 每 attempt 新建 `Accumulator`，已每订阅隔离；2.1 `MessageAggregator`/`StreamAccumulator` 同样按订阅创建。只补一条“同一 Flux 双订阅不串状态”的回归测试，不记生产缺陷、不改生产代码。

### 4.5 观测 / 工具结果边界

- 当前：`AiTrace` MDC + 单行事件；`ObservationRegistry.NOOP`；`ToolResultEnvelope` + `ResultViews` 双通道。
- 2.1：Micrometer observation（需 actuator）；无 UI 结果视图/结果裁剪。
- 结论：互补，保留；不接平台、不替换结果卡契约。

## 5. 1.1.7 必须保留的两个 OpenAI 补丁类

1. `backend/src/main/java/org/springframework/ai/openai/api/ResponseBoundOpenAiApi.java`
   - 1.1.7 的响应边界/工具分片聚合补丁；2.1 对应 `OpenAiChatModel` 的 `StreamAccumulator`/`ChunkMerger`（[源码](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java)）。
   - 1.1.7 不能删除；删除会失去 barrier 与 reasoning/正文累加，半截 tool call 可能进入执行。
2. `backend/src/main/java/org/springframework/ai/openai/ReasoningAwareOpenAiChatModel.java`
   - 1.1.7 的 reasoning_content 回放补丁；2.1 对应 `OpenAiChatOptions.replayReasoningContent`（[源码](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatOptions.java)）。
   - 1.1.7 不能删除；只有升级 2.x 并完成动态等价验证后才删除整类。

## 6. 证据索引

- 2.1.0 Release：<https://github.com/spring-projects/spring-ai/releases/tag/v2.1.0>
- 2.1.0 公告：<https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/>
- Session Memory 文档：<https://docs.spring.io/spring-ai/reference/2.1/api/session.html>
- 记忆/压缩：
  - [`MessageWindowChatMemory`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/MessageWindowChatMemory.java)
  - [`ChatMemoryRepository`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/memory/ChatMemoryRepository.java)
  - [`DefaultSessionService`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/DefaultSessionService.java)
  - [`EventFilter`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/EventFilter.java)
  - [`WindowCompactionStrategy`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-session/src/main/java/org/springframework/ai/session/compaction/WindowCompactionStrategy.java)
- 流式/工具：
  - [`OpenAiChatModel`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java)
  - [`OpenAiChatOptions`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatOptions.java)
  - [`MessageAggregator`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/model/MessageAggregator.java)
  - [`AssistantMessage`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/AssistantMessage.java)
  - [`ToolCallPart`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/part/ToolCallPart.java)
  - [`DefaultToolCallingManager`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)
  - [`ToolCallDecisions`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/ToolCallDecisions.java)
  - [`ToolCallingAdvisor`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java)
  - [`UsageAccumulator`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/UsageAccumulator.java)
- 重试/观测：
  - [`RetryUtils`](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-retry/src/main/java/org/springframework/ai/retry/RetryUtils.java)
  - [Observability 文档](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-docs/src/main/antora/modules/ROOT/pages/observability/index.adoc)

## 7. 边界与 NOT_RUN

- 本文全部为研究结论，**未施工**；所有“2.1 行为”来自官方 tag 源码/文档静态阅读，项目侧结论来自工作区源码静态阅读。
- **NOT_RUN**：真实模型、真实上游 SSE、Redis/Cluster、编译、测试、服务启动、浏览器、动态等价、性能/容量验证。
- 建议中的“做”均为项目自有代码内最小改动，不包含升级 Spring AI/Boot、不新增依赖、不复制库源码。
- 标注“需真实证据”的项默认不动；未验证前不得视为已修复。
