# Vercel AI SDK Core Compaction 专项调研（一手源码 + 官方文档）

- 调研日期：2026-12-11（Asia/Shanghai）
- 身份：DeepSeek/deepseek-flash，agentId=agent-398（一条式 identity self-check 已通过）
- 边界：只读源码与官方文档；未修改项目/测试/服务/git，未运行 SDK 示例，未派 agent。
- 取证方式：直接读取 `vercel/ai` 指定 commit 的 raw 源码与 `content/docs`，并用官方文档站对照；不使用二手解读。

> 结论先行：AI SDK 的 Compaction **不是**一个“压缩器实现”，而是一组**无状态、可组合的 `ModelMessage[]` 工具函数**（tokenUsage / summary / split / mapToolResults / validate），由应用在 `prepareStep` 或自定义 loop 里编排。它**不持久化**任何压缩结果，也**不负责**刷新恢复、多实例协调、失败回退或 summary 模型成本核算；这些仍是应用责任。

---

## 1. 版本坐标

| 项 | 值 |
| --- | --- |
| 仓库 | `https://github.com/vercel/ai` |
| 调研 commit（main） | `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（2026-12-11T00:55:35Z，“Version Packages (#26117)”） |
| main 源码树 | `https://github.com/vercel/ai/tree/79c87ff7263c3d067cadb7c569d3c21dd70bb15f` |
| npm `ai` latest | `7.1.4`（`https://registry.npmjs.org/ai/latest`） |
| tag `ai@7.1.4` | 指向 `5d87b5fc94f9fb35bb86dd8889ae6727b85759d8`（与 main 不同；本报告以 main 为准，行号绑定 main） |
| 官方文档 | `https://ai-sdk.dev/docs/ai-sdk-core/compaction` |
| 参考文档 | `https://ai-sdk.dev/docs/reference/ai-sdk-ui/prune-messages` |

**说明**：`ai@7.1.4` 的 tag commit 与 main 相差若干提交；本报告引用的文件均以 main `79c87ff` 为准。若要用 tag 复现，需重新核对行号。**未校验** tag 与 npm 发布产物的逐字节一致。

---

## 2. 官方文档给出的能力边界

官方 Compaction 页面（`content/docs/03-ai-sdk-core/22-compaction.mdx`，URL 同上）明确：

- 提供“small, composable, typesafe helpers over `ModelMessage[]`”，可放在 `prepareStep`（`generateText` / `streamText` / `ToolLoopAgent`）或自定义 agent harness 中。
- 每个 helper 都对 `M extends ModelMessage` 泛型，保留消息上的自定义字段。
- 五组能力：`tokenUsage()`、summary messages、exchange-boundary splitting、`mapToolResults`、`validateModelMessages`。
- Prompt caching：`tools` 与 `system`/`instructions` 在压缩后仍保持 cache-warm（保持 `toolOrder` 稳定）；用 summary 替换 `older` 会让消息前缀失效一次，之后 `[summary, ...recent]` 成为新的缓存前缀；建议在大型 tool result 到达时就裁剪（`exchangesFromEnd === 0`），或只在跨过压缩阈值时处理。
- OpenAI `store: true`：客户端执行的 tool call/result 以内联形式发送（不是 `item_reference`），`mapToolResults` 可正常工作；保留的 `recent` assistant 消息保留 `itemId`；`splitMessages` 把前导 `custom` OpenAI compaction item 放在文本 summary 之前。若用 `previousResponseId` 或 `conversation` 串联请求，**切换到客户端压缩历史时应丢弃 `previousResponseId`**（或改用 OpenAI 服务端压缩）。

源码：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/content/docs/03-ai-sdk-core/22-compaction.mdx`

---

## 3. Helper 清单与契约（源码）

| Helper | 文件:行 | 契约（证据） |
| --- | --- | --- |
| `tokenUsage()` | `packages/ai/src/messages/token-usage.ts:119-209` | 记录 provider-reported usage；`record` 追加一条（`:124-150`）；`onStepEnd` 绑定回调（`:152-162`）；`last = records.at(-1)`（`:175-177`）；`totals` 累加（`:181-206`）；`toJSON`/`snapshot` 可持久化（`:41-54`、`:168-170`） |
| `createSummaryMessage(content)` | `packages/ai/src/messages/summary-message.ts:23-27` | 返回 `role: 'user'` 且 `summary: true` 的消息 |
| `markSummaryMessage(message)` | 同文件 `:11-18` | 展开原消息并加 `summary: true`，保留自定义字段与 `providerOptions` |
| `isSummaryMessage(message)` | 同文件 `:33-35` | `message.summary === true` |
| `extractSummary(messages)` | 同文件 `:40-83` | 返回最近一条 summary（`summary`）、其下标、以及**移除全部 summary 后**的其余消息 |
| `groupMessageExchanges(messages)` | `packages/ai/src/messages/group-message-exchanges.ts:103-235` | 无损分组为 `'system'` / `'custom'` / `'user'` / `'assistant'` / `'tool-exchange'` |
| `splitMessages(options)` | 同文件 `:316-395` | 切成 `{ system, custom, older, recent }`；支持 `keepRecentExchanges` 或 `maxRecentTokens + countTokens`；`keepCurrentTurn` 默认 `true`（`:240-280`、`:372-385`） |
| `mapToolResults(messages, transform)` | `packages/ai/src/messages/map-tool-results.ts:44-119` | 只改 `tool-result` 的 `output`；回调拿到 `exchangesFromEnd`、`role`、`toolCallId` 等；返回 `undefined` 不改（`:89-101`）；未改消息保持原引用（`:110-112`） |
| `validateModelMessages(options)` | `packages/ai/src/messages/validate-model-messages.ts:391-798` | 同步校验 schema、空消息、tool call/result 配对、toolName 一致性、重复、approval 配对、pending 保留；返回 discriminated union，不抛错 |
| `pruneMessages(options)` | `packages/ai/src/generate-text/prune-messages.ts:17-269` | 删除 reasoning、tool call/result/approval、空消息；保留工具对与 approval 依赖（`:112-154`） |

导出验证：`packages/ai/src/messages/index.ts:1-31` 导出 messages helpers；`packages/ai/src/generate-text/index.ts:52` 导出 `pruneMessages`；`packages/ai/src/index.ts:51-54` 再导出。

源码 URL 前缀：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/`

---

## 4. 深入分析

### 4.1 模型可见历史是否被持久修改？

**结论（证据）：没有。** 压缩只影响“本次调用内后续 step 的 prompt”，不改调用方传入的数组，也不会写回 `result.response.messages`。

- `generateText` 用 `initialMessages` 的拷贝初始化 loop 状态：`generate-text.ts:976-979`。
- `prepareStep` 返回的 `messages` 会被**再拷贝**一次，作为该 step 的 prompt（`:1178-1184`）；注释明确“prepareStep 可能多个 step 返回同一数组，所以要复制”。
- step 结束后，loop 状态变为 `[...stepMessages, ...stepResponseMessages]`（`:1826-1831`），即压缩后的数组只作为后续 step 的基线。
- 最终 `responseMessages` 只包含 `initialResponseMessages + 各 step 的 response.messages`（`:1910-1913`），**不包含** summary user message。
- 官方 cookbook 也写明：“If `prepareStep` returns `messages`, that changed list persists into later steps”（`content/cookbook/00-guides/08-agent-context-compaction.mdx:133-149`）。

**推断**：因此“压缩结果跨请求/刷新仍然有效”不是 SDK 行为；应用必须自己持久化 `[system, custom, summary, ...recent]`（或原生 compaction item），否则下一次请求会从原始历史重新开始。

### 4.2 摘要是否 user role、是否多轮更新？

**证据：**

- `createSummaryMessage` 固定 `role: 'user'`（`summary-message.ts:23-27`），并打 `summary: true`。
- `markSummaryMessage` 可把**任意** `ModelMessage` 标成 summary，同时保留 `providerOptions`（如 prompt cache 控制）（`:11-18`）。
- `summary` 字段不会被转发给 provider：`convertToLanguageModelMessage` 只构造 `role/content/providerOptions`（`packages/ai/src/prompt/convert-to-language-model-prompt.ts:183-232`），没有 spread 原消息；文档也明确“`summary` is never sent to model providers”。
- **多轮更新**：`extractSummary` 返回**最近一条** summary，并把**所有**已标记 summary 从 `messages` 中移除（`summary-message.ts:61-83`）。官方示例把 `previousSummary` 放在 summarization prompt 的第一条，再追加待摘要历史和“Update the conversation summary.”（`22-compaction.mdx` Summary Messages 节；`examples/ai-functions/src/agent/anthropic/compaction-summary-message.ts:23-41`）。
- 新 summary 用 `createSummaryMessage(text)` 生成，替换旧 summary，而不是叠加（同示例）。

**推断/边界**：

- summary 是**普通 user 消息**参与模型上下文；它没有“系统级不可见”特权。若同一 history 里残留多个 summary，`extractSummary` 只保留最后一个，其余会被丢弃——这依赖应用在重写历史时真的用返回值替换原数组。
- `splitMessages` 在判断“当前用户轮”时显式排除 summary user 消息（`group-message-exchanges.ts:372-385`），避免把 summary 当成 active turn。

### 4.3 token 真实用量 vs 估算

**证据：**

- `tokenUsage.record` 读取 `usage.inputTokens/outputTokens/totalTokens`，以及 `inputTokenDetails.cacheReadTokens/cacheWriteTokens`、`outputTokenDetails.reasoningTokens`（`token-usage.ts:124-146`）。
- `totalTokens` 优先用 provider 值，缺失时回退 `input + output`（`:130`）。
- `totals` 对所有记录求和，包括 cache read/write 与 reasoning（`:181-206`）。
- `onStepEnd` 可直接绑定到 `generateText`/`streamText`/`ToolLoopAgent`（`:77-84`、`:152-162`）。
- 测试验证：3 次调用 input 1000 + 120000 + 4000，`usage.totals.inputTokens === 125000`（`compaction-integration.test.ts:149-157`）。
- `splitMessages` 的 `maxRecentTokens` 需要调用方提供 `countTokens`（`group-message-exchanges.ts:263-279`），SDK 不内置 tokenizer；官方 cookbook 用 `JSON.stringify(messages).length / 4` 作示例估算（`content/cookbook/00-guides/08-agent-context-compaction.mdx:56-68`）。

**结论**：**阈值判断可以用真实用量；切分预算只能用调用方估算**。二者不要混用。

**推断/边界**：

- `usage.last` 是“最后一条记录”。若在 `prepareStep` 里调用 summary 并用 `usage.record(..., { label: 'compaction' })` 记录，则 `last` 在**本次 prepareStep 结束到该 step 的 onStepEnd 之前**会指向 summary 调用，而不是上一条主请求。示例的时序通常使下一次 `prepareStep` 看到的是上一步主请求（onStepEnd 已追加），但依赖调用顺序；不要假设 `last` 永远等于“上一次主模型请求”。
- 汇总成本：summary 调用只有显式 `record` 才进入 `totals`；不 record 就会低估。

### 4.4 工具调用/结果/approval 配对与 pending 保护

**分组（`groupMessageExchanges`）证据：**

- system / user 各自单独成组；连续 `tool` 消息合并为一个 `tool-exchange`（`group-message-exchanges.ts:113-161`）。
- assistant 消息先收集本消息内的 pending `toolCallId` 与 `approvalId`（`:59-93`、`:164-172`）；只有存在 tool 活动或下一条是 `tool` 时才进入 `tool-exchange` 合并（`:174-186`），并继续吞并后续 `tool` 消息、以及在仍有 pending 时的后续 assistant 消息（`:192-224`）。
- `providerExecuted === true` 且其结果出现在**更晚**消息的 deferred 调用也被视为 pending（`:73-81`），保证 deferred result 不会被切走。
- `isCustomMessage` 只认“assistant 且所有 part 都是 custom”的消息，作为 `custom` 前缀（`:31-38`、`:135-144`）。

**校验（`validateModelMessages`）证据：**

- 在 user/system 边界遇到未决 tool call 会报 `missing-tool-result`（`:465-505`）。
- `tool-result` 必须有前置 `tool-call`（`:598-609`、`:683-693`）；toolName 必须一致（`:610-618`、`:695-703`）；重复 result 报错（`:628-636`、`:704-712`）。
- client-executed tool 的 result 必须出现在 `tool` 消息，而不是 assistant（`:619-627`）。
- approval：request 必须引用已知 call（`:639-652`）；response 必须有 request（providerExecuted 例外），重复 response 报错（`:715-736`）。
- `previousMessages` 存在时：原 history 中所有 pending client tool call 必须在改写后**仍然 pending**且 `toolName`/`input` 不变（`:752-773`）；改写不得让已完成的 call 重新变成 pending（`:774-783`）。
- 末尾未决 client tool call 默认允许（`allowTrailingPendingToolCalls = true`，`:60-67`、`:741-750`），用于 client 执行或 HITL 暂停。

**推断/边界**：

- `previousMessages` 的 pending 集合只统计 `!providerExecuted` 的 call（`:363-372`），所以 provider-executed deferred call 不受“必须保持 pending”的检查；但 `groupMessageExchanges` 会把它与后续 result 绑在一起，避免切分。
- 若压缩把 pending call 的 input 改写成“等价但不同”的对象，严格深比较会判失败（`:752-773` + `areValuesEqual` `:88-165`）。压缩应原样保留 pending part。

### 4.5 压缩调用失败与 validate 失败的行为

**证据：**

- `validateModelMessages` **不抛错**，返回 `{ valid: false, issues }`（`:786-797`）；成功时返回 `{ valid: true, messages: [...messages] }`（浅拷贝，`:793-796`）。
- 官方示例在 `valid === false` 时**由调用方抛错**（`22-compaction.mdx` Putting It Together；`examples/.../compaction.ts:94-105`、`compaction-integration.test.ts:132-139`）。
- summary 调用就是一个普通 `generateText`；示例没有 try/catch、没有重试、没有回退到原始 messages（同上）。
- SDK 的 helpers 里没有 fallback/retry/降级逻辑（`summary-message.ts`、`group-message-exchanges.ts`、`map-tool-results.ts`、`prune-messages.ts` 全文均无 catch）。

**推断**：

- summary 模型报错 → `prepareStep` 的 promise reject → 本次 `generateText`/`streamText` 失败；除非应用自己在 `prepareStep` 外层捕获并返回原 `messages`。
- validate 失败不会自动修复；应用必须选择“抛错中止”“回退原历史”“降级为只修剪 tool result”。
- 因为压缩只影响 loop 内状态，失败不会污染已持久化历史；但也不会自动继续——是否继续由应用决定。

### 4.6 summary model 的额外成本

**证据：**

- 官方模式是单独指定 `__SUMMARY_MODEL__` / `claude-haiku-4-5` 等较小模型，调用 `generateText` 生成摘要（`22-compaction.mdx`；`examples/.../compaction.ts:77-87`）。
- 这次调用与主循环完全独立；只有 `usage.record(summaryResult.usage, { label: 'compaction' })` 才会计入聚合（`:87`；文档 `usage.record` 说明）。
- Anthropic 原生压缩：`iterations` 数组包含 `type: 'compaction'` 的行，注释写明“billed at executor rates”（`packages/anthropic/src/anthropic-message-metadata.ts:4-20`、`:126-130`）；`contextManagement.appliedEdits` 也会带上 `compact_20260112`（`:170-236`）。
- OpenAI 服务端压缩：文档没有给出独立的 compaction 计费行；响应 usage 是否包含压缩成本，仓库内**未找到**明确说明。

**推断**：

- 客户端 summary 是“第二次模型调用”，成本 = summary 模型单价 × 摘要输入/输出；`tokenUsage.totals` 默认**不包含**它，除非应用 record。
- 原生 Anthropic 压缩由服务端执行，成本体现在 `iterations` 与（可能）顶层 usage；若要精确核算，应读 `providerMetadata.anthropic.iterations`，不要只看顶层 `usage`。
- 压缩频率越高，summary 成本越高；用真实 `usage.last.inputTokens` 触发比每步都压缩更省。

### 4.7 多步 loop 与刷新恢复的关系

**证据：**

- `prepareStep` 每个 step 都运行；返回的 `messages` 只对当前 step 及其后续 step 生效（`prepare-step.ts:26-27`、`:65-69`、`:157-161`；`generate-text.ts:1178-1184`、`:1826-1831`）。
- loop 结束后，`result.response.messages` 不含 summary（`generate-text.ts:1910-1913`）。
- 官方 cookbook 把“what persists”限定为“into later steps”，并给出用 `initialMessages + responseMessages` 重建 step 的替代方式（`08-agent-context-compaction.mdx:133-149`）。
- SDK 没有 compaction checkpoint/resume API；刷新恢复属于 UI/传输层（另见 AI SDK 的 resume streams 文档），与 Compaction helpers 无直接耦合。

**推断**：

- 压缩状态的生命周期 = 一次 `generateText`/`streamText`/`ToolLoopAgent` 调用。
- 刷新后要沿用压缩结果，应用必须把 summary（及 `custom` 原生项、`recent`）持久化，并在下一次请求作为 `messages` 传入；否则会回到原始历史。
- 多实例下，压缩结果是“每请求本地状态”，不存在跨实例共享；若要多实例一致，需要应用自己的存储/租约/版本。

### 4.8 Provider native compaction

#### OpenAI Responses

**证据：**

- 请求选项：`contextManagement: [{ type: 'compaction', compactThreshold }]`（`packages/openai/src/responses/openai-responses-language-model-options.ts:269-279`），映射为 `context_management: [{ type, compact_threshold }]`（`openai-responses-language-model.ts:703-709`）。
- 另有 `compactionTrigger: true`，在完整 prompt 之后追加 `{ type: 'compaction_trigger' }`，注释明确“A compaction trigger is a request control, not conversation history”（`openai-responses-language-model.ts:563-568`；选项 `openai-responses-language-model-options.ts:281-285`）。
- 响应中的 `compaction` item 被映射为 `custom` part：`kind: 'openai.compaction'`，`providerMetadata.openai = { type:'compaction', itemId, encryptedContent }`（`openai-responses-language-model.ts:1582-1595`；流式同 `:2728-2739`）。
- 回传时（`convert-to-openai-responses-input.ts:1454-1480`）：
  - 有 `conversation` 且有 `itemId` → **跳过**（服务端已有，避免 duplicate）；
  - `store && itemId` → `{ type: 'item_reference', id }`；
  - 否则 → `{ type: 'compaction', id, encrypted_content }`。
- `conversation` 与 `previousResponseId` 互斥（`openai-responses-language-model-options.ts:28-34`、`:102-106`）。
- 带 `conversation` 时，普通 text item 有 `itemId` 也会跳过，避免 “Duplicate item found”（`convert-to-openai-responses-input.ts:825-828`）；`store` 时优先 `item_reference`（`:830-840`）。

**推断**：

- OpenAI 服务端压缩的“摘要”不是一条普通文本消息，而是**加密的 compaction item**；应用必须原样保存 `itemId` + `encryptedContent`（或依赖 `store/conversation` 的服务端状态），否则无法复用。
- 切换到客户端压缩历史时，文档要求丢弃 `previousResponseId`；否则服务端旧前缀与客户端新 `[summary, ...recent]` 会冲突/重复。
- `store: false` 时，客户端 tool call/result 内联发送，`mapToolResults` 可用；`store: true` 时部分项走 `item_reference`，压缩时要保留 `itemId`。

#### Anthropic

**证据：**

- 请求选项：`contextManagement.edits` 支持 `clear_tool_uses_20250919`、`clear_thinking_20251015`、`compact_20260112`（`packages/anthropic/src/anthropic-language-model-options.ts:468-527`）；`compact_20260112` 支持 `trigger.input_tokens`、`pauseAfterCompaction`、`instructions`（`:513-523`）。
- 另有 on-demand `compaction: { type: 'summarize', instructions? }`，与 `contextManagement` 互斥，且自动加 `compact-2026-09-04` beta（`:455-466`；冲突检查 `anthropic-language-model.ts:670-679`）。
- 请求映射：`compaction` → `compaction`，`contextManagement` → `context_management.edits`（`anthropic-language-model.ts:1097-1158`）。
- 响应中的 `compaction` content block → `text` part + `providerMetadata.anthropic = { type:'compaction', signature? }`（`anthropic-language-model.ts:1711-1729`）。
- 回传时，`providerMetadata.anthropic.type === 'compaction'` 的 text part 会变回 `{ type: 'compaction', content, signature }`，有 signature 时加 beta（`convert-to-anthropic-prompt.ts:941-968`）。
- 响应 metadata：`iterations` 含 `type: 'compaction'`（`anthropic-language-model.ts:2176-2177`；类型 `anthropic-message-metadata.ts:4-20`）；`contextManagement.appliedEdits` 含 `compact_20260112`（`:170-236`）。
- message threads 不支持 compaction/context editing（`clear_thinking_20251015 keep:'all'` 除外）（`anthropic-language-model.ts:688-701`）。

**推断**：

- Anthropic 原生压缩的摘要以 **assistant 消息中的 compaction block** 形式回到客户端；要跨请求复用，必须保留该 part 的 `text` 与 `signature`（signature 缺失会失去 beta 语义/可能被服务端拒绝）。
- `pauseAfterCompaction` 可用于“压缩后暂停、等待应用处理”，但不是 SDK 的持久化/HITL 机制；暂停后的恢复仍由应用负责。
- 原生压缩与客户端 summary 是两条路：不要同时用 `compaction` 与 `contextManagement`（源码直接抛 `InvalidArgumentError`）。

### 4.9 Prompt caching

**证据：**

- 文档：压缩后 `tools`/`system`/`instructions` 仍 cache-warm（保持 `toolOrder` 稳定）；替换 `older` 会失效一次前缀，之后 `[summary, ...recent]` 成为新前缀；建议在 tool result 到达时裁剪或只在阈值处压缩（`22-compaction.mdx` Prompt Caching 节）。
- `markSummaryMessage` 保留 `providerOptions`（`summary-message.ts:11-18`），所以 summary 消息可以携带 cache control。
- Anthropic：`cacheControl: { type:'ephemeral', ttl:'5m'|'1h' }` 可按 message/part 设置（`anthropic-language-model-options.ts:261-270`）；转换时 part/message 级 cache control 会被读取（`convert-to-anthropic-prompt.ts:926-939`）。
- OpenAI：`promptCacheKey`（`openai-responses-language-model-options.ts:108-111`）、`promptCacheOptions`（`mode`/`ttl`/`prewarm`/`comparisonResponseId`，`:113-126`）、`promptCacheRetention`（deprecated，`:128-138`）；请求映射见 `openai-responses-language-model.ts:690-699`。
- `pruneMessages` 文档警告：OpenAI Responses 可能在编辑前文后丢弃 reasoning items，修剪更早历史可能增加 reasoning 工作量；`emptyMessages:'remove'` 会删除承载 positioned configuration 的空 system 消息，需保留（`https://ai-sdk.dev/docs/reference/ai-sdk-ui/prune-messages`）。

**推断**：

- 压缩的最佳位置是“前缀稳定段之外”：system/custom 前缀保持不动，只替换 `older`；每次 step 都改 `recent` 会持续打破缓存。
- summary 消息应尽量稳定（同一对象/同一内容），否则每次重写都会失效缓存。
- 原生 OpenAI compaction item 放在 `custom` 前缀，文本 summary 放在其后，正是为了不让文本 summary 顶到原生前缀之前（`splitMessages` 的 `custom` 保序）。

### 4.10 `previousResponseId` / `conversation` 切换

**证据：**

- `conversation` 与 `previousResponseId` 互斥（`openai-responses-language-model-options.ts:28-34`、`:102-106`）。
- `conversation` 模式下，客户端带 `itemId` 的 text/custom 项会被跳过，避免 duplicate（`convert-to-openai-responses-input.ts:825-828`、`:1454-1462`）。
- `store: true` 且无 `conversation` 时，带 `itemId` 的项优先发 `item_reference`（`:830-840`、`:1464-1467`）。
- 文档：用 `previousResponseId`/`conversation` 串联时，切换到客户端压缩历史要丢弃 `previousResponseId`（`22-compaction.mdx` Prompt Caching and OpenAI store:true 节）。

**推断**：

- 三条路径不能混用：
  1. **服务端会话**（`conversation`）：历史由 OpenAI 持有，客户端压缩项应跳过；
  2. **previousResponseId 链**：服务端持有前缀，客户端再发完整历史容易重复；
  3. **客户端全量历史 + 客户端压缩**：应丢弃 `previousResponseId`，只发 `[summary, ...recent]`，并用 `store:false` 或 `item_reference` 二选一。
- 切换时必须保证“同一逻辑消息”的 `itemId` 不被重复发送；否则会出现 duplicate item 或重复上下文。

---

## 5. 官方提供 vs 应用负责

| 能力 | 归属 | 证据 |
| --- | --- | --- |
| token 聚合、真实用量读取 | SDK | `token-usage.ts` 全文 |
| summary 消息创建/标记/提取 | SDK | `summary-message.ts` |
| 原子 exchange 分组、按边界切分 | SDK | `group-message-exchanges.ts` |
| tool result 原地改写 | SDK | `map-tool-results.ts` |
| 历史结构/配对/pending 校验 | SDK | `validate-model-messages.ts` |
| 按规则裁剪 reasoning/tool/空消息 | SDK | `prune-messages.ts` |
| 何时压缩、阈值、summary 模型与提示词 | 应用 | 文档示例；`compaction.ts:21-106` |
| 调用 summary 模型并记录成本 | 应用 | `compaction.ts:77-87` |
| 压缩失败的回退/重试/降级 | 应用 | helpers 无 catch；示例直接 throw |
| 跨请求/刷新持久化 summary 与 recent | 应用 | `generate-text.ts:1910-1913`；cookbook `:133-149` |
| 多实例协调、TTL、版本、鉴权 | 应用 | SDK 无相关 API |
| 原生 compaction item 的保存/回传 | 应用（SDK 只做映射） | OpenAI `itemId/encryptedContent`；Anthropic `signature` |
| prompt cache 策略/断点 | 应用（provider options） | `cacheControl`、`promptCacheKey/Options` |

---

## 6. 对当前项目 `ContextCompactor` 的可借鉴点（仅推断，不施工）

> 以下均为基于上述证据的工程判断，不是官方结论，也不代表已批准方案。

1. **把“压缩算法”与“压缩结果的生命周期”分开**：AI SDK 的 helpers 只做纯函数变换；本项目若把压缩、持久化、刷新恢复揉在一个组件里，建议拆成“纯变换 + 显式持久化边界”。
2. **summary 用 user role + 稳定标记**，并保证同一 history 只保留一条 summary；重写时用“提取旧 summary → 折叠 → 生成新 summary → 替换”的幂等路径，避免多份 summary 叠加。
3. **按 exchange 边界切分，而不是按消息条数**：tool-call/result、approval-request/response 必须原子；`splitMessages` 的 `keepCurrentTurn` 思路可用于保护“当前用户轮”。
4. **pending 保护要覆盖“改写前后”**：不仅校验结构，还要校验“原 pending 仍 pending 且参数未变、没有新 pending”。这比只校验配对更严格。
5. **压缩阈值用真实 usage，切分预算用估算**：不要把 `JSON.stringify/4` 的估算当成 provider 真实 token；也不要把真实 `inputTokens` 当成“切分后预算”。
6. **失败路径显式化**：summary 失败/validate 失败时，至少要有“回退原历史并继续”“中止并保留现场”两种明确策略；不要静默吞掉。
7. **summary 成本单独计量**：把 summary 调用作为独立 `label` 记录，避免总成本被低估；如果未来做多实例配额，summary 调用也要计入。
8. **原生 compaction item 必须原样持久化**：OpenAI 的 `itemId/encryptedContent`、Anthropic 的 `signature` 丢失后无法复用；不要把它们当普通文本摘要。
9. **缓存友好**：system/custom 前缀保持稳定，只在跨阈值时替换 `older`；避免每步重写 `recent`。
10. **不要把 SDK 的 `prepareStep` 当成恢复机制**：它只影响当前 loop；刷新恢复、跨实例续跑仍需本项目自己的快照/游标/租约。

---

## 7. 证据 / 推断分栏汇总

| 结论 | 类型 | 证据 |
| --- | --- | --- |
| Compaction 是 `ModelMessage[]` 纯函数 helpers，不是内置压缩器 | 证据 | `22-compaction.mdx`；`messages/index.ts` |
| `prepareStep` 的 messages override 只影响当前及后续 step | 证据 | `prepare-step.ts:26-27,157-161`；`generate-text.ts:1178-1184,1826-1831` |
| 调用方原数组不被修改 | 证据 | `generate-text.ts:976-979`（拷贝初始化）、`:1178-1184`（再拷贝） |
| 压缩结果不在 `result.response.messages` 中 | 证据 | `generate-text.ts:1910-1913` |
| summary 是 user 消息且 `summary` 字段不发给 provider | 证据 | `summary-message.ts:23-27`；`convert-to-language-model-prompt.ts:183-232` |
| 多轮只保留最近一条 summary | 证据 | `summary-message.ts:61-83` |
| tokenUsage 用 provider 真实用量，不做估算 | 证据 | `token-usage.ts:124-150`；文档 |
| `splitMessages` 的 token 预算需调用方 `countTokens` | 证据 | `group-message-exchanges.ts:263-279` |
| pending client tool call 改写前后必须保持 | 证据 | `validate-model-messages.ts:752-783` |
| validate 返回结构体，不抛错 | 证据 | `validate-model-messages.ts:786-797` |
| helpers 无失败回退/重试 | 证据 | 各 helper 全文无 catch；示例直接 throw |
| OpenAI 原生 compaction 是加密 item + `custom` part | 证据 | `openai-responses-language-model.ts:1582-1595`；`convert-to-openai-responses-input.ts:1454-1480` |
| Anthropic 原生 compaction 是 compaction block + signature | 证据 | `anthropic-language-model.ts:1711-1729`；`convert-to-anthropic-prompt.ts:941-968` |
| Anthropic compaction 成本按 executor rates 单独列在 iterations | 证据 | `anthropic-message-metadata.ts:4-20` |
| 压缩后缓存前缀失效一次，之后 `[summary,...recent]` 为新前缀 | 证据（文档） | `22-compaction.mdx` Prompt Caching 节 |
| 切到客户端压缩历史应丢弃 `previousResponseId` | 证据（文档） | 同上 |
| summary 模型成本默认不计入 totals | 推断 | `token-usage.ts` 只统计显式 record 的条目；文档要求 `usage.record` |
| 刷新后压缩结果不自动保留 | 推断 | 由“仅 loop 内状态 + response.messages 不含 summary”推出 |
| 原生 Anthropic/OpenAI 压缩的顶层 usage 是否包含压缩成本 | 未验证 | 仓库未给出明确计费映射 |

---

## 8. 未验证 / 局限

1. **未运行**任何 AI SDK 示例、测试或构建；未实际调用 Anthropic/OpenAI 原生压缩。
2. **未校验** tag `ai@7.1.4`（`5d87b5f`）与 main `79c87ff` 的逐文件差异；本报告行号绑定 main。
3. OpenAI 服务端压缩的计费口径（顶层 `usage` 是否含 compaction）仓库内未找到明确说明；Anthropic 的 `iterations` 与顶层 usage 的关系也只读到“单独列行”的注释。
4. `pruneMessages` 对 OpenAI reasoning item 的影响来自参考文档警告，未实测。
5. 未覆盖 `streamText` 的完整流式事件路径（只读了 compaction 相关映射与示例）。
6. 未评估多实例/持久化场景；所有“应用负责”的判断来自 SDK 缺少对应 API，而非运行验证。

---

## 9. 关键 URL 索引

**官方文档**

- Compaction：https://ai-sdk.dev/docs/ai-sdk-core/compaction
- `pruneMessages` 参考：https://ai-sdk.dev/docs/reference/ai-sdk-ui/prune-messages

**源码（commit `79c87ff`）**

- `content/docs/03-ai-sdk-core/22-compaction.mdx`
- `content/cookbook/00-guides/08-agent-context-compaction.mdx`
- `packages/ai/src/messages/{summary-message,token-usage,group-message-exchanges,map-tool-results,validate-model-messages,index}.ts`
- `packages/ai/src/generate-text/{prune-messages,prepare-step,generate-text}.ts`
- `packages/ai/src/prompt/convert-to-language-model-prompt.ts`
- `packages/openai/src/responses/{openai-responses-language-model-options,openai-responses-language-model,convert-to-openai-responses-input}.ts`
- `packages/anthropic/src/{anthropic-language-model-options,anthropic-language-model,anthropic-message-metadata,convert-to-anthropic-prompt}.ts`
- `packages/ai/src/messages/compaction-integration.test.ts`
- `examples/ai-functions/src/agent/anthropic/compaction*.ts`
- `examples/ai-functions/src/generate-text/openai/compaction.ts`
- `examples/ai-functions/src/generate-text/anthropic/context-management-compaction.ts`

GitHub 链接模板：`https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/<path>#L<a>-L<b>`
