# DeepSeek 官方上下文协议专项调研

> 范围：只研究 DeepSeek 官方 API 协议、官方开源 tokenizer 与官方开源客户端示例；**不分析本项目配置、代码或既有实现**。本文所有“官方”结论均给出 URL；无法从官方材料证明的内容统一标注为“未公开/未验证”，不以 OpenAI 或 Anthropic 的规则替代 DeepSeek 规则。

## 0. 元信息与证据分级

- 执行者：`agent-384`（DeepSeek/deepseek-flash）
- 目标 worktree：`<RESEARCH_WORKTREE>`
- 本文件：`docs/research/ai-temporary-dialogue-industry-2026-12-12/04-deepseek-context-protocol.md`
- 资料抓取时间：2026-12-12（UTC+8）
- 官方文档站点未在页面中暴露“最后更新时间”字段；可获得的版本信号见 §2。
- 证据分级：
  - **FACT**：官方文档/官方源码原文直接支持。
  - **INFERENCE**：由官方字段、价格表或实现推导，未逐字写明。
  - **NOT_RUN**：需要真实调用或压测才能确认，本次未执行。
  - **未公开**：官方材料未给出该事实。

## 1. 结论摘要

| 问题 | 结论 | 级别 |
|---|---|---|
| 当前模型与窗口 | `deepseek-flash` = `DeepSeek-V4.1-Flash-1017`；上下文 **1,000,000** tokens（输入+输出合计）；单次输出上限 **384K**（393,216） | FACT |
| 默认输出预算 | 非思考 8K；思考 64K；`reasoning_effort=max` 时 128K | FACT |
| usage 缓存字段 | `prompt_cache_hit_tokens`、`prompt_cache_miss_tokens`、`prompt_tokens_details.cached_tokens`；且 `prompt_tokens = hit + miss` | FACT |
| 缓存计费 | 缓存命中输入价约为未命中的 **2%**（flash：off-peak 0.003 vs 0.15 美元/1M；peak 0.006 vs 0.3） | FACT（比值为计算） |
| 工具调用 history | Chat Completions 中 assistant `tool_calls` 后必须紧跟每个 call 对应的 `tool` 消息，`tool_call_id` 匹配；API 校验配对并拒绝重复 ID | FACT |
| tools 与缓存 | Chat Completions 无延迟加载；每次请求都要重发完整 `tools`；改变顶层 `tools` 会改变前导 prompt，可能使既有缓存前缀失配 | FACT |
| reasoning 回传 | 请求带 `tools`：历史所有轮次的 `reasoning_content` 必须完整回传，否则 400；请求不带 `tools`：无需回传，传了也被忽略且不拼入上下文 | FACT |
| 官方托管会话 | 无。Chat Completions 明确为 stateless；Responses 的 `previous_response_id` / `conversation` / `store` / `truncation` / `context_management` 均不支持 | FACT |
| 官方托管压缩 | 无。官方只提供自动前缀缓存；客户端压缩由官方开源 harness 自行实现 | FACT + 官方示例 |
| 输入超限 | Responses/网页工具：超过模型上限返回 **400**；Chat Completions 仅有 `finish_reason=length` 的“对话超过最大上下文长度、内容可能被截断”描述，具体 HTTP 错误文案 **未公开** | FACT + 未公开 |
| 官方 tokenizer | 有：`deepseek_v4_tokenizer.zip`（2026-08-28，SHA-256 见 §10） | FACT |
| 推荐预算起点 | 以 1,000,000 为 W，显式设置 O，采用 `trigger=min(0.8W, W−O−65,536)`、保留最近 `0.16×(W−O)`（来自官方 harness 默认值） | FACT（官方示例默认值）+ 建议 |

## 2. 官方资料与版本

| 资料 | URL | 可获得的版本/日期 |
|---|---|---|
| 模型与价格 | https://api-docs.deepseek.com/quick_start/pricing/ | 模型版本 `DeepSeek-V4.1-Flash-1017`；更新日志 2026-10-17 条目 |
| 更新日志 | https://api-docs.deepseek.com/updates/ | 最新条目 **2026-11-13**（应用 API 全量开放）；2026-10-17（V4.1-Flash-1017）；2026-09-10（V4.1-Flash） |
| 思考模式 | https://api-docs.deepseek.com/guides/thinking_mode/ | 无页面日期；规则为当前版本 |
| 多轮对话 | https://api-docs.deepseek.com/guides/multi_round_chat/ | 无页面日期 |
| 工具调用 | https://api-docs.deepseek.com/guides/tool_calls/ | 含 Deferred Tool Loading、插入工具调用等当前内容 |
| Chat Completions API | https://api-docs.deepseek.com/api/create-chat-completion/ | 含 `max_tokens` 384K、usage 字段 |
| Context Caching | https://api-docs.deepseek.com/guides/kv_cache/ | 含 Sliding Window Attention 口径 |
| Responses API 兼容 | https://api-docs.deepseek.com/guides/responses_api/ | 含不支持参数清单 |
| 网页工具 | https://api-docs.deepseek.com/guides/web_tools/ | 含多轮回传与 400 行为 |
| Token 用量 | https://api-docs.deepseek.com/quick_start/token_usage/ | 提供官方 tokenizer zip |
| 错误码 | https://api-docs.deepseek.com/quick_start/error_codes/ | 400/401/402/408/413/422/429/500/503/504 |
| 限流与隔离 | https://api-docs.deepseek.com/quick_start/rate_limit/ | 并发 2500/500；`user_id` 缓存隔离 |
| List Models API | https://api-docs.deepseek.com/api/list-models/ | `context_window`、`max_output_tokens`、`system_prompt_update`、`tool_update` |
| 官方 tokenizer | https://cdn.deepseek.com/api-docs/deepseek_v4_tokenizer.zip | 包内文件时间 2026-08-28；SHA-256 见 §10 |
| 官方 chat-demo | https://github.com/deepseek-ai/chat-demo | `main` = `cdf9617c5f265d58e0e1805635b2c10a3d41284d`（2026-11-24），MIT |
| 官方 harness | https://github.com/deepseek-ai/deepseek-harness | `master` = `741a7ae1a55f760398cf93ae3fd9dbd97cb07e90`（2026-12-11），MIT |

> 说明：官方文档站未显示“Last updated”时间戳，本文以“抓取日期 + 更新日志最新条目 + 源码 commit”作为版本锚点。若后续文档变更，应以重新抓取为准。

## 3. 模型与硬限制

价格页模型表（原文）：

| 项目 | deepseek-flash | deepseek-v4-pro |
|---|---|---|
| Model version | DeepSeek-V4.1-Flash-1017 | DeepSeek-V4-Pro-0813 |
| Context length | 1M | 1M |
| Max output | MAXIMUM: 384K | MAXIMUM: 384K |
| Thinking mode | 支持非思考/思考，默认思考 | 同左 |
| Tool calls | ✓ | ✓ |
| Responses API | ✓ | ✓ |
| Anthropic API | ✓ | ✓ |
| Chat Prefix Completion (Beta) | ✓ | ✓ |
| Concurrency limit | 2500 | 500 |

Chat Completions 的 `max_tokens`（原文）：

> The value must be between 1 and 384K (393216). When not set, the default is 8K in non-thinking mode, 64K in thinking mode (128K with `reasoning_effort` set to `max`).

> The total length of input tokens and generated tokens is limited by the model's context length.

思考模式相关限制（原文）：

> Thinking mode does not support the `temperature`, `presence_penalty`, or `frequency_penalty` parameters. ... setting these parameters will not trigger an error but will also have no effect.

> `deepseek-flash`: only takes effect in thinking mode, where the effective range is `0.95`–`1.0`; values below `0.95` are treated as `0.95`. In non-thinking mode it is fixed at `1.0` and your value is ignored.

> `required` and named tool choices are not supported in thinking mode; the API returns a `400` error.

`finish_reason` 取值（原文）：`stop`、`length`、`content_filter`、`tool_calls`、`insufficient_system_resource`、`aborted`。

**预算含义（INFERENCE，依据上述原文）**：W=1,000,000 是输入+输出总和；若请求设置 `max_tokens=O`，可用输入预算应至少预留 O，即有效输入上限约 `W−O`。服务端是否严格按 `W−O` 拒绝输入，见 §9 的未公开项。

## 4. usage 字段与计费口径

### 4.1 Chat Completions

官方 schema（原文）：

| 字段 | 含义 |
|---|---|
| `prompt_tokens` | Number of tokens in the prompt. **It equals prompt_cache_hit_tokens + prompt_cache_miss_tokens** |
| `prompt_tokens_details.cached_tokens` | Number of tokens in the prompt that hit the context cache. **Same as `prompt_cache_hit_tokens`** |
| `prompt_cache_hit_tokens` | 命中上下文缓存的输入 token 数 |
| `prompt_cache_miss_tokens` | 未命中上下文缓存的输入 token 数 |
| `completion_tokens` | 生成 token 数 |
| `completion_tokens_details.reasoning_tokens` | 思维链 token 数（nested 在 completion 明细中） |
| `total_tokens` | prompt + completion |
| `completion_tokens_details.safety_tokens` | 安全审核 token，已包含在 `completion_tokens` 中；仅 `safety_check=high` 时出现 |

流式（原文）：

> If set to `true`, all chunks in the stream will include a `usage` field, whose value is `null` on every chunk except the last one. ... the last chunk before the `data: [DONE]` message carries the token usage statistics for the entire request in its `usage` field. Note that no separate usage-only chunk is emitted.

### 4.2 Responses API

原文：

> `input_tokens`: number of input tokens, where `input_tokens_details.cached_tokens` is the number of tokens hitting the context cache
> `output_tokens`: number of output tokens, where `output_tokens_details.reasoning_tokens` is the number of chain-of-thought tokens

### 4.3 Anthropic API

网页工具页给出的 usage（原文）：

| 字段 | 含义 |
|---|---|
| `input_tokens` | 未命中缓存输入 |
| `cache_read_input_tokens` | 命中缓存输入 |
| `output_tokens` | 输出 |
| `output_tokens_details.thinking_tokens` | 思考 token |
| `cache_creation_input_tokens` | **Always `0`** |
| `server_tool_use.*` | 搜索/抓取次数 |

### 4.4 计费口径

价格页（原文）：

> We bill model usage based on the total number of input and output tokens by the model.

flash 价格（每 1M tokens）：

| 项目 | Off-peak | Peak |
|---|---|---|
| 输入（cache hit） | $0.003 | $0.006 |
| 输入（cache miss） | $0.15 | $0.3 |
| 输出 | $0.6 | $1.2 |

Peak 时段（原文）：`01:00 - 04:00 and 06:00 - 10:00 UTC, Monday through Friday, excluding Chinese public holidays`；其余时间为 off-peak，off-peak 价格为 peak 的一半。

**推导（INFERENCE）**：

- flash 缓存命中价 / 未命中价 = 0.003/0.15 = **2.0%**（peak 同为 2.0%）。
- 输出价 / 未命中输入价 = 0.6/0.15 = **4×**。
- `reasoning_tokens` 位于 `completion_tokens_details` 下，且 `completion_tokens` 是计费的输出 token，因此 **reasoning tokens 按输出价计费**；官方未单独写一句“reasoning 按输出计费”，故标为 INFERENCE（高置信）。
- `safety_tokens` 已包含在 `completion_tokens` 中（原文），不会二次计费。

## 5. Prompt cache（上下文硬盘缓存）

### 5.1 机制（FACT）

官方原文要点：

> The DeepSeek API Context Caching on Disk Technology is enabled by default for all users, allowing them to benefit without needing to modify their code.

> A cache hit requires that the corresponding prefix has already been "persisted" ... Due to the Sliding Window Attention mechanism, the storage and matching of cached prefixes differs from before. Each cached prefix is an independent, complete unit. A subsequent request can only hit the cache if it **fully matches** a **cache prefix unit**.

缓存前缀单元的落盘时机（原文）：

1. **请求结束位置落盘**：每次请求的“用户输入结束位置”和“模型输出结束位置”各产生一个缓存前缀单元；后续请求完整匹配即可命中。
2. **公共前缀检测落盘**：系统检测到多次请求存在公共前缀时，把该公共前缀作为独立单元落盘。
3. **按固定 token 间隔落盘**：长输入/长输出中按固定 token 间隔截取缓存前缀单元，避免长前缀永远无法命中。

示例（原文）：

- 第一轮 `A + B`，第二轮 `A + B + C` → 第二轮完整匹配 `A + B`，命中。
- 第一轮 `A + B`，第二轮 `A + C` → 不能命中；系统识别公共前缀 `A` 并落盘，第三轮 `A + D` 可命中 `A`。

其他官方说明：

> The cache system works on a "best-effort" basis and does not guarantee a 100% cache hit rate.

> Cache construction takes seconds. Once the cache is no longer in use, it will be automatically cleared, usually within a few hours to a few days.

> The hard disk cache only matches the prefix part of the user's input. The output is still generated through computation and inference, and it is influenced by parameters such as `temperature`, introducing randomness.

### 5.2 对请求形状的硬约束（FACT）

- 前缀必须**逐 token 完全一致**才能命中；任何早于目标位置的重写都会使该位置之后的缓存失效。
- Chat Completions 的 `tools` 位于前导 prompt：官方在 Deferred Tool Loading 一节明确：

> changing the set of non-deferred tools in the top-level `tools` array changes the leading prompt and can prevent the previous cached prefix from matching.

- Chat Completions **不支持**延迟工具加载：

> The Chat Completion API has no deferred loading. Every tool in `tools` is available to the model from the start of the request. To change the available tools, send the complete new `tools` array with the next request; the conversation history does not record tool definitions.

- Responses API 的 `prompt_cache_key` / `prompt_cache_retention` **不支持**：

> `prompt_cache_key` / `prompt_cache_retention` | Not supported. Context caching is managed automatically.

- 多租户隔离：`user_id` 用于 KVCache 隔离（原文）：

> `user_id` can be used for KVCache isolation for privacy management.

> For a given account, API requests within the concurrency limit will receive a response; when the concurrency limit is exceeded, you will receive an HTTP 429 error code.

### 5.3 计费含义（FACT + 计算）

- 缓存命中输入按 hit 价计费，未命中按 miss 价计费；`prompt_tokens` 同时包含两者。
- 以 flash off-peak 为例，命中部分成本是未命中的 2%，因此“稳定前缀 + 只追加”对长对话成本影响极大。
- 缓存构建需要“秒级”，且过期时间为“几小时到几天”，所以：
  - 同一会话的连续轮次通常能命中；
  - 隔很久后重新打开会话，首个请求可能是 miss；
  - 改 system / 改 tools / 重排历史后，首个请求通常/很可能 miss（官方措辞为 can prevent，缓存本身是 best-effort）。

## 6. 工具调用 history 契约

### 6.1 Chat Completions 的消息形状（FACT）

官方工具调用页原文：

> In the Chat Completion API: an assistant message with `tool_calls` must be followed immediately by one `tool` message per call, with matching `tool_call_id` values. The API validates the pairing and rejects duplicate IDs, but does not verify that the calls were generated by the model or that the tools are declared in `tools`.

示例（官方）：

```python
messages.append(message)  # assistant with tool_calls
messages.append({"role": "tool", "tool_call_id": tool.id, "content": "24℃"})
```

补充规则（FACT）：

- 允许在历史中插入并非模型生成的工具调用及其结果；但 Chat Completions 中模型只能调用顶层 `tools` 里声明的工具，插入调用不会“声明/加载”工具。
- 支持在对话中间插入 `system` 消息；**system 消息不能把工具调用与其结果拆开**。
- Chat Completions 的历史**不记录工具定义**；每次请求必须重发完整 `tools`。
- 思考模式下，`tool_choice=required` 或指定具体工具会返回 **400**；`none` 会关闭工具调用。

### 6.2 服务端网页工具（FACT）

- Chat Completions 的网页工具调用放在 `message.server_tool_calls`，必须**原样回传**：

> Pass the assistant message back with `server_tool_calls` unchanged ... If a framework or gateway drops `server_tool_calls`, the request still succeeds, but the pages read earlier are no longer in the context.

- 网页工具的多轮规则：

> Search results, opened pages and the thinking of earlier rounds are not added to the context of later rounds; only the answer text is.

> A page read from a link is restored from its `signature` ... Without a valid `signature`, the page is not added and the request still succeeds.

**含义（INFERENCE）**：服务端网页工具自身会在轮次之间丢弃搜索结果/页面正文/思考，只保留回答正文；这不是通用压缩，而是该工具的既定协议。客户端若要保留网页内容，必须回传带 `signature` 的块。

### 6.3 工具结果保留的官方边界

- **没有公开的单个 tool 消息大小上限**（未公开）。官方只给出整体上下文上限与 400 行为。
- 工具定义、工具结果、思考都属于请求 token；缓存命中只降低单价，不减少 token 占用。
- Chat Completions 不能像 Responses/Anthropic 那样延迟加载工具；大工具目录会一直占用前导 prompt（但稳定时可被缓存）。

## 7. reasoning_content 的保留与清理

这是 DeepSeek 与 OpenAI/Anthropic 差异最大的部分，必须按官方规则分支处理。

### 7.1 官方规则（FACT）

思考模式页原文：

> In thinking mode, the chain-of-thought content is returned via the `reasoning_content` parameter, at the same level as `content`. In subsequent requests, whether `reasoning_content` should be passed back and whether it will be concatenated into the context depends on whether the request carries the `tools` parameter:

> - If the request **carries the `tools` parameter**: the `reasoning_content` of all previous turns should be passed back to the API and will be concatenated into the context.
> - If the request **does not carry the `tools` parameter**: `reasoning_content` does not need to be passed back; even if passed to the API, it will be ignored and will not be concatenated into the context.

工具调用页进一步明确（原文）：

> for requests carrying the `tools` parameter, the `reasoning_content` must be fully passed back to the API in all subsequent requests — even for turns where the model did not perform a tool call. If your code does not correctly pass back `reasoning_content`, the API will return a 400 error.

官方样例的关键点（原文）：

```python
messages.append(response.choices[0].message)
# 等价于
messages.append({
    'role': 'assistant',
    'content': response.choices[0].message.content,
    'reasoning_content': response.choices[0].message.reasoning_content,
    'tool_calls': response.choices[0].message.tool_calls,
})
```

> In each sub-request of Turn 1, the `reasoning_content` generated during that turn is sent to the API ... Additionally, in the Turn 2 request, we still pass the `reasoning_content` generated in Turn 1 to the API.

### 7.2 决策矩阵

| 请求是否带 `tools` | 历史 `reasoning_content` | 官方要求 | 不遵守的后果 |
|---|---|---|---|
| 否 | 任意轮次 | 不需要回传；回传也被忽略、不拼上下文 | 无（但白占请求体积，建议丢弃） |
| 是 | 所有历史轮次（含未调用工具的轮次） | **必须完整回传** | **400** |
| 是 | 只回传部分轮次 / 截断 reasoning | 不符合“fully passed back” | 400（FACT） |
| 是 | 工具循环内的每一子请求 | 该轮已产生的 reasoning 要随 assistant 消息回传 | 400 / 推理不连续 |

### 7.3 流式与持久化

- 流式增量：`delta.reasoning_content`；官方样例按 chunk 累加后再放入下一轮 assistant 消息。
- 非流式：`choices[0].message.reasoning_content`。
- 客户端应把 `reasoning_content` 作为 assistant 消息的一部分持久化，且与 `content`、`tool_calls` 同一条消息保存；**不能在带 tools 的会话中清理它**。
- 展示层是否向用户显示 CoT 是产品选择，不是协议要求；协议要求是“回传时不丢”。

### 7.4 Responses / Anthropic 的差异（FACT）

- Responses API：`reasoning` input item 受支持；官方在延迟加载一节写：

> With thinking enabled, pass back the model's `reasoning` output items as well, or reuse the exact `call_id` returned by the API so the service can recover the reasoning.

- Anthropic API：官方 chat-demo 的实现注释写“历史思考及其签名不回传；开启思考时续写只保留本轮非空白思考及其签名”。这是**官方 demo 的客户端策略**，不是 DeepSeek Chat Completions 的规则；两者不能混用。

**结论（FACT）**：如果客户端使用 Chat Completions + 工具，必须选择“全程保留 reasoning”策略；如果产品不希望承担这部分 token，应改用“不带 tools 的纯对话”或改用非思考模式，而不是在带 tools 的会话中删除 reasoning。

## 8. 是否存在官方托管会话/上下文压缩

### 8.1 托管会话：无（FACT）

多轮对话页原文：

> The DeepSeek `/chat/completions` API is a "stateless" API, meaning the server does not record the context of the user's requests. Therefore, the user must **concatenate all previous conversation history** and pass it to the chat API with each request.

Responses API 兼容表（原文）：

| 参数 | 支持状态 |
|---|---|
| `previous_response_id` | **Not supported (stateless API)** |
| `conversation` | **Not supported (stateless API)** |
| `store` | **Not supported. The response always carries `store: false`** |
| `truncation` | **Not supported. Requests exceeding the context window return a `400` error** |
| `context_management` | **Not supported** |
| `prompt_cache_key` / `prompt_cache_retention` | **Not supported. Context caching is managed automatically** |
| `background` | Not supported |
| `metadata` | Not supported |

### 8.2 托管压缩：无（FACT）

- 官方没有任何“服务端自动摘要/上下文编辑/压缩”参数；Responses 的 `context_management` 明确不支持。
- 官方唯一的“服务端减少上下文”行为是**网页工具的多轮丢弃**（搜索结果/页面正文/思考不进后续轮次，只留回答正文），且只适用于该工具。
- 官方 `Conversation Title` 只返回标题，不保存/压缩上下文；Files API 保存文件，不保存会话。
- 因此：**会话历史、压缩、摘要、裁剪都必须由客户端实现**。

### 8.3 官方开源客户端确实实现了压缩（官方示例）

`deepseek-harness` 是 DeepSeek 官方开源的 agent harness（MIT），其 `dsh-compaction-basic` 与 `dsh-compaction-tool-result-pruner` 实现了完整的客户端压缩；详见 §11。它证明“官方推荐做法”存在，但**不是 API 契约**，默认值会随版本变化，必须锁定 commit。

## 9. 输入超限与错误行为

### 9.1 官方明确的 400（FACT）

- 网页工具页（Chat Completions/Responses/Anthropic 通用错误段）：

> An input blocked by content review returns `400 Content Exists Risk`. A request whose context exceeds the model limit returns `400`.

- Responses API：

> `truncation` | Not supported. Requests exceeding the context window return a `400` error

- Chat Completions 的 `finish_reason=length`（中文原文）：

> `length`：输出长度达到了模型上下文长度限制，或达到了 `max_tokens` 的限制。

- JSON Output 段的英文原文：

> the message content may be partially cut off if `finish_reason="length"`, which indicates the generation exceeded `max_tokens` or the conversation exceeded the max context length.

### 9.2 仍属未公开/未验证

- Chat Completions **输入本身**超过上下文时，具体 HTTP 状态与 `error.code`/`error.message` 文案：官方未单独给出（**未公开**）。按 Responses/网页工具行为推断应为 400，但必须实测（**NOT_RUN**）。
- 输入恰好等于 `W−O`、或 `W−O+1` 时的边界行为：**未公开**。
- 生成中途达到上下文上限时，是返回 `finish_reason=length` + 部分内容，还是 400：官方文字偏向 `length` + 截断，但未给出 Chat Completions 的完整示例（**INFERENCE**）。
- 生成已经开始后发生错误时，HTTP 可能仍是 200，错误在响应体：

> If an error occurs after the answer has started to generate, such as an inference timeout or interruption, the HTTP status is already `200`. ... Chat Completions: The last chunk carries `error` with empty `choices`, and no `[DONE]` follows.

**客户端必须检查响应体/最后一个 chunk，而不能只看 HTTP 200。**

## 10. 官方 tokenizer 与离线计量

### 10.1 官方包（FACT）

- URL：https://cdn.deepseek.com/api-docs/deepseek_v4_tokenizer.zip
- 大小：1,911,504 bytes
- SHA-256：`e7310d1dafe0a86d8a5629fe78a7c763760f651db9b8682718a1781dcd6fe495`
- 包内文件（时间均为 2026-08-28 11:42）：

| 文件 | 大小 | 说明 |
|---|---|---|
| `deepseek_v4_tokenizer/deepseek_tokenizer.py` | 277 B | 用 `transformers.AutoTokenizer.from_pretrained(..., trust_remote_code=True)` 加载并 `encode("Hello!")` |
| `deepseek_v4_tokenizer/tokenizer_config.json` | 3,128 B | `tokenizer_class: LlamaTokenizerFast`，含 DeepSeek chat template |
| `deepseek_v4_tokenizer/tokenizer.json` | 6,367,096 B | 词表/合并规则 |

`tokenizer_config.json` 关键字段（原文）：

```json
{
  "add_bos_token": false,
  "add_eos_token": false,
  "bos_token": {"content": "<｜begin▁of▁sentence｜>"},
  "eos_token": {"content": "<｜end▁of▁sentence｜>"},
  "model_max_length": 16384,
  "tokenizer_class": "LlamaTokenizerFast"
}
```

### 10.2 重要警告

- `model_max_length: 16384` 是 tokenizer 配置里的默认字段，**不是**当前 API 的上下文窗口（1M）。不得用它做预算。
- chat template 里可以看到工具调用/工具输出的序列化方式（`<｜tool▁calls▁begin｜>`、`<｜tool▁output▁begin｜>` 等），但**服务端实际 tokenization/模板是否与离线包逐字节一致，官方未承诺**（**未公开**）。
- 官方文档明确“实际 token 数以模型返回的 usage 为准”：

> The actual number of tokens processed each time is based on the model's return, which you can view from the usage results.

**建议**：离线 tokenizer 只用于“估算增量/做预算水位”，账单与硬门控以 `usage.prompt_tokens` 为准。

### 10.3 官方经验比例（FACT）

> 1 English character ≈ 0.3 token.
> 1 Chinese character ≈ 0.6 token.

这只是粗略比例，代码、JSON、工具 schema 会显著偏离。

## 11. 官方开源客户端的压缩实现（deepseek-harness）

> 性质：官方开源实现（MIT），可作为“官方推荐工程实践”的证据；**不是 API 协议**。以下默认值以 `master@741a7ae`（2026-12-11）的 README/源码为准，版本升级可能变化。

### 11.1 上下文容量与压力

`docs/subsystems` 与架构 note 原文：

> The built-in model entries each declare a 1,000,000-token context capacity.

> `thresholdRatio` defaults to `0.8`, and retention defaults to `retainRatio: 0.16`.

> The trigger is `floor(min(W × thresholdRatio, W − O − headroomTokens))`, with default headroom of 65,536 tokens.

> Retention scales `W − O` independently. `O` is the effective envelope’s `maxTokens`, else the adapter’s per-request default, else zero.

### 11.2 compaction-basic 默认配置（当前 README，FACT）

| 字段 | 默认值 | 含义 |
|---|---|---|
| `thresholdRatio` | `0.8` | 触发阈值占窗口比例 |
| `headroomTokens` | `65536` | 在输出预留之外的额外余量 |
| `retainRatio` | `0.16` | 保留最近 `W−O` 的 16% 原文 |
| `retainTokens` | — | 绝对保留量，与 `retainRatio` 互斥 |
| `summarizationProvider/Model` | `''` | 默认用最近一次回答的模型/路由 |
| `maxTokens`（摘要输出） | `headroomTokens`（65,536） | 摘要输出上限，含 reasoning token |
| `compactionRetries` | `1` | 压力仍高时的额外尝试 |
| `maxOverflowRetries` | `1` | 确认 overflow 后的最大重试；0 只关闭恢复 |
| `auto` | `true` | 自动压缩 + overflow 恢复 |

> 注：历史 note 曾记录摘要 `maxTokens: 8192`；当前 README 已改为跟随 `headroomTokens`。这正说明“默认值随版本变化”，落地时应锁定版本/自行显式配置。

### 11.3 工具结果裁剪（tool-result pruner，FACT）

README 原文：

> Every tool result whose text exceeds the threshold is replaced by a trimmed version: the configured head, a short "middle pruned" marker, and the configured tail.

| 字段 | 默认值 | 含义 |
|---|---|---|
| `thresholdChars` | `8192` | 文本超过 8,192 个 Unicode code point 才裁剪 |
| `headChars` | `4096` | 保留前 4,096 code points |
| `tailChars` | `1024` | 保留后 1,024 code points |

其他规则：

- 仅在压缩触发后运行；低于压力不裁剪。
- 只改 text 内容；工具调用、步骤、错误、元数据、图片/结构化块顺序保留。
- 完整原始结果保留在 session log，模型可见的是替换后的投影。
- 裁剪本身不发模型调用，可能直接解除压力而跳过摘要。
- 字符数只是近似；是否真正减压由 token meter 决定。

### 11.4 摘要调用如何复用缓存（FACT）

bug-fix note 原文要点：

> The summarization directive moves from the **front** of the request (a fresh `system` prompt) to the **end** of the conversation (the final `user` message). The auxiliary call now reproduces the last routed request's prefix verbatim and appends one trailing instruction, so it is a genuine prefix-extension of the warm request and the provider reuses the cached tokens.

> `SummarizationInput` carries `{ system?, tools?, messages }` ... `summarizeWithLlm` forwards `system` and `tools` ... and sends `[...input.messages, { role: 'user', content: COMPACTION_INSTRUCTION }]`.

> `tools` ride along even though the summarizer never calls one: dropping them would shorten the token sequence and break alignment with the cached request.

**含义**：压缩请求本身也应尽量命中缓存：保持 system/tools/历史前缀不变，把“请总结”指令追加到末尾，而不是换一个总结专用 system prompt。

### 11.5 溢出恢复（FACT）

- 只有“provider 确认的上下文溢出”才走 overflow 恢复；分类由 adapter 归一化为 `CONTEXT_WINDOW_EXCEEDED`。
- 恢复顺序：先裁剪工具结果 → 再选择最大可压缩区间 → 摘要；只有 surface 真正变化（`replaceGeneration` 前进）才允许重试。
- 默认最多重试 1 次；不能用无限重试掩盖问题；无法证明进展时保留原始 provider 错误。

### 11.6 Token meter（FACT）

官方 `docs/subsystems/token-meter.md` 原文要点：

- `pressureTokens`：最近一次 provider 报告的 prompt 大小（未缓存 + 缓存读/写），不含输出。
- `projectedTokens`：`pressureTokens` + 自那次采样以来 surface 增删的启发式重定价。
- `contextWindow`：adapter 声明的最新路由容量。
- 只有在“最近一次成功调用的请求 envelope 与当前请求一致”时才复用 provider usage 作为锚点，否则整体重估。

**对客户端的启示**：用 `usage.prompt_tokens` 做锚点，只对增量做估算，比“全量离线 tokenizer 估算”更稳。

## 12. 对客户端预算与压缩的确定建议

以下建议区分“官方事实”与“工程建议”；默认值参考官方 harness，但落地时应显式配置并锁定版本。

### 12.1 预算参数

1. **W = 1,000,000**（flash）；若切 `deepseek-v4-pro` 同为 1M。
2. **显式设置 `max_tokens=O`**，不要依赖默认值：
   - 非思考：默认 8K；
   - 思考：默认 64K；
   - `reasoning_effort=max`：默认 128K；
   - 上限 384K。
3. **输入预算 = W − O**；不要把 1M 全部用于输入。
4. **触发水位**（建议采用官方 harness 默认）：
   `trigger = floor(min(0.8 × W, W − O − 65,536))`
5. **保留最近原文**：`retain = 0.16 × (W − O)`。
6. **摘要输出上限**：建议显式设为 32K–64K；官方 harness 当前默认 65,536。摘要本身也消耗输出 token，且可能包含 reasoning。

按 flash 计算的示例（INFERENCE，套用官方公式）：

| O（max_tokens） | W−O | trigger | retain（0.16×(W−O)） |
|---|---|---|---|
| 8,192（非思考默认） | 991,808 | 800,000 | ≈158,689 |
| 65,536（思考默认） | 934,464 | 800,000 | ≈149,514 |
| 131,072（max effort 默认） | 868,928 | 800,000 | ≈139,028 |
| 393,216（384K 上限） | 606,784 | 541,248 | ≈97,085 |

> 解释：当 O 较小时，0.8W 是更紧的约束；当 O=384K 时，`W−O−headroom` 成为更紧的约束。若产品更在意成本/延迟，可把 thresholdRatio 降到 0.7–0.75；若更在意保留更多历史，可提高，但不要接近 1.0。

### 12.2 计数与观测

必须逐请求记录：

- `prompt_tokens`、`prompt_cache_hit_tokens`、`prompt_cache_miss_tokens`、`prompt_tokens_details.cached_tokens`
- `completion_tokens`、`completion_tokens_details.reasoning_tokens`
- `total_tokens`、`finish_reason`
- 每次请求的 `model`、`system_fingerprint`
- 压缩事件：被 shadow 的区间、释放 token 估算、摘要调用的 usage
- 错误：HTTP 状态、`error.code`、`error.message`、是否 200+error body

建议指标：

- 缓存命中率 = `Σhit / Σprompt_tokens`；
- 每轮成本 = `hit×hit价 + miss×miss价 + output×output价`；
- 触发压缩时的 `prompt_tokens / (W−O)` 分布；
- 压缩后首请求的 miss token（压缩重写前缀的代价）；
- 溢出率与恢复成功率。

### 12.3 缓存友好的消息布局

推荐顺序（从最稳定到最易变）：

1. system prompt（稳定，不随轮次改写）
2. `tools`（稳定、顺序固定、schema 不变）
3. 长期上下文/初始资料（稳定）
4. 历史消息（只追加，不重写）
5. 最新 user 消息
6. 动态提醒/时间等（放在尾部；不要回写旧提醒）

硬规则：

- 不要在后续请求中修改早于目标位置的任何消息（包括把旧提醒替换成新提醒）。
- 不要重排 `tools`，不要在中途增删工具（Chat Completions 没有 deferred loading）。
- 多租户时传稳定的 `user_id`，以隔离 KVCache；不要把不同用户混在同一 `user_id`。
- 压缩摘要请求也保持同一 system/tools/前缀，把总结指令追加到末尾（§11.4）。

### 12.4 工具结果保留策略

1. **永不拆散 call/result 对**：assistant `tool_calls` 后紧跟每个 call 的 `tool` 消息；`tool_call_id` 一一匹配；不重复 ID。
2. **大结果裁剪**（建议采用官方 pruner 默认）：
   - 超过 8,192 Unicode code points 的文本结果；
   - 保留前 4,096 + 标记 + 后 1,024；
   - 仅在压力触发后裁剪；
   - 原始结果保留在客户端持久层，模型可见的是投影；
   - 工具调用、错误、元数据、结构化块不丢。
3. **服务端网页工具**：`server_tool_calls` 原样回传；不要丢 `signature`，否则页面内容不再进入上下文（请求仍成功）。
4. **长结果优先“结构化摘要 + 原文引用”**：把大 JSON/表格转成模型需要的字段摘要，原文存客户端；不要指望服务端压缩。
5. **不要在带 tools 的会话中删除 reasoning_content**（§7）。

### 12.5 压缩算法建议

顺序：

1. **确认触发**：用 `usage.prompt_tokens` 锚点 + 增量估算，达到 `trigger` 才压缩。
2. **先裁剪工具结果**（无模型调用）：按 §12.4 的 head/tail 规则；裁剪后重新计量。
3. **仍超阈值再摘要**：
   - 选择“最老的、工具配对平衡的连续区间”；
   - 保留最近 `retain` 原文；
   - 不压缩 system、tools、初始前缀；
   - 摘要请求复用原前缀 + 末尾指令（§11.4）；
   - 摘要输出上限显式设置。
4. **写回**：用一条摘要消息替换被 shadow 的区间；保留原始事件/消息在持久层，支持审计与重放。
5. **溢出兜底**：仅在 provider 明确返回上下文溢出时触发；最多重试 1 次；只有 surface 真正变化才重试；否则保留原错误。
6. **不可压缩单元**：单个巨大工具调用/结果、超长 system/tools 无法靠摘要解决；只能裁剪工具结果或更早拒绝请求。

### 12.6 错误与重试

- `finish_reason=length`：输出被截断，或总上下文耗尽；不要把它当成功。
- 200 + error body（生成中途失败）：必须解析 body/最后一个 chunk，不能只看 HTTP。
- 429：并发/限流；flash 并发上限 2500，按账号计算；`user_id` 可做隔离与单用户限流。
- 400：请求格式、上下文超限、thinking 下 `tool_choice=required`、reasoning 未回传等；不要盲目重试，先分类。
- 500/503/504：可重试；但要区分“已产生副作用”的场景（工具执行）。
- 请求 keep-alive：非流式可能返回空行，流式有 `: keep-alive`；10 分钟未开始推理服务端会断开。

## 13. 待实测清单

> 以下均为本次未执行的真实 API 验证（NOT_RUN）。建议在独立测试账号、固定 `user_id`、记录完整请求/响应与 usage 的条件下执行。

1. **Chat Completions 输入超限边界**：构造接近 `W−O` 的输入，逐步 +1 token，记录 HTTP 状态、`error.code/message`、是否 400、是否有 `finish_reason=length`。
2. **缺失 reasoning 的 400**：带 `tools` + 思考，故意不回传上一轮 `reasoning_content`；记录状态码与错误文案；再测试“只回传部分轮次”。
3. **reasoning 与 max_tokens**：小 `max_tokens` + 高 effort，观察 `completion_tokens`、`reasoning_tokens`、`finish_reason`，确认 reasoning 是否计入输出上限。
4. **缓存命中**：固定 system/tools，连续追加 5 轮，记录每轮 `prompt_cache_hit_tokens/miss`；再测试改 tools 顺序、改 system、重排历史，比较命中率。
5. **缓存 TTL**：同一前缀在 1 分钟、10 分钟、1 小时、数小时后重放，记录是否命中。
6. **`user_id` 隔离**：相同前缀、不同 `user_id`，确认是否互相命中。
7. **缓存前缀单元间隔**：长输入（数十万 token）下改变尾部，观察命中边界，推断固定间隔。
8. **工具消息大小**：单个 tool 结果从 8K 到数百万字符，记录是否 400、是否有隐式截断。
9. **工具配对错误**：缺失 tool 消息、重复 `tool_call_id`、call/result 顺序错乱，记录错误码。
10. **插入工具调用**：插入非模型生成的 call/result，确认 API 接受；确认未声明工具时模型不能调用。
11. **server_tool_calls 丢弃**：回传时删掉 `server_tool_calls`，确认请求成功但页面内容丢失（官方已述，实测确认）。
12. **摘要前缀缓存**：用相同前缀 + 末尾指令做摘要，比较摘要请求的 hit tokens 与“独立 system prompt”方案。
13. **压缩边界**：压缩区间恰好切在 tool call/result 之间，确认客户端校验能阻止；服务端是否报错（若客户端错误发送）。
14. **1M 上下文实际接受度**：用合成文本逼近 1M，记录是否 400、延迟、内存；不建议在生产账号做。
15. **tokenizer 对齐**：对英文、中文、代码、JSON、工具 schema 分别比较离线 tokenizer 与 `usage.prompt_tokens` 的偏差。
16. **图片 token**：用官方 Image Token Calculator 估算 vs `usage` 实际值（flash 支持图片）。
17. **thinking 默认值**：不传 `max_tokens` / `reasoning_effort`，分别测非思考、思考、max 的实际输出上限与 `finish_reason`。
18. **200+error body**：模拟生成中断/超时，确认 Chat Completions 最后 chunk 的 `error` 形状与 SDK 行为。
19. **429 边界**：并发 2500 附近压测（谨慎），确认 429 与 `user_id` 限流。
20. **Anthropic vs OpenAI reasoning**：同一对话分别用两种协议，确认历史 thinking 的回传要求差异（官方 demo 与 Chat Completions 文档不同）。

## 14. 事实 / 推断 / NOT_RUN 汇总

| 结论 | 级别 | 依据 |
|---|---|---|
| flash 上下文 1M、输出上限 384K | FACT | 价格页 |
| 默认 8K/64K/128K | FACT | Chat Completions API |
| `prompt_tokens = hit + miss` | FACT | API schema |
| 缓存命中价约为未命中 2% | FACT（价格）+ 计算 | 价格页 |
| 缓存前缀必须完整匹配 | FACT | kv_cache |
| 缓存 best-effort、秒级构建、几小时到几天清除 | FACT | kv_cache |
| Chat Completions tools 必须每次重发、变更破坏缓存 | FACT | tool_calls / deferred loading |
| `user_id` 隔离 KVCache | FACT | rate_limit |
| 带 tools 必须完整回传 reasoning，否则 400 | FACT | thinking_mode / tool_calls |
| 不带 tools 时 reasoning 被忽略 | FACT | thinking_mode |
| Chat Completions stateless | FACT | multi_round_chat |
| Responses 不支持 previous_response_id/conversation/store/truncation/context_management | FACT | responses_api |
| 无官方托管压缩 | FACT（无参数）+ 推断 | responses_api / 文档全集 |
| Responses/网页工具超限 400 | FACT | responses_api / web_tools |
| Chat Completions 输入超限的具体错误文案 | 未公开 | 文档未单列 |
| Chat Completions 输入超限实际为 400 | INFERENCE | 由其他协议行为推断 |
| reasoning token 按输出计费 | INFERENCE（高置信） | usage 结构 + 计费口径 |
| 官方 harness 默认 0.8/0.16/65,536 | FACT（官方示例） | harness README/note |
| 工具结果裁剪默认 8192/4096/1024 | FACT（官方示例） | pruner README |
| 摘要复用前缀缓存 | FACT（官方示例） | harness bug-fix note |
| 离线 tokenizer 与服务端逐字节一致 | 未公开 | 官方未承诺 |
| `model_max_length=16384` 可当上下文上限 | 错误用法 | tokenizer 配置 artifact |
| 1M 输入实际可接受 | NOT_RUN | 未压测 |
| 缺失 reasoning 的 400 具体文案 | NOT_RUN | 未实测 |
| 单 tool 消息大小上限 | 未公开 | 文档未给 |

## 15. 与 OpenAI / Anthropic 兼容差异（仅对照，不替代 DeepSeek 规则）

| 维度 | DeepSeek Chat Completions | OpenAI 兼容点 | 注意 |
|---|---|---|---|
| 会话状态 | stateless，客户端拼历史 | 同为 stateless | DeepSeek 无 `previous_response_id`（Responses 也不支持） |
| reasoning 回传 | 带 tools 必须回传；不带 tools 忽略 | OpenAI reasoning 模型通常不回传 reasoning | **不能照搬 OpenAI 的“丢弃 reasoning”做法** |
| 工具历史 | assistant `tool_calls` + 每个 call 一条 `tool` | 同 OpenAI 形状 | DeepSeek 明确校验配对、拒绝重复 ID |
| tools 变更 | 每次重发完整数组；变更影响缓存 | 同 | Chat Completions 无 deferred loading |
| 缓存 | 自动前缀缓存，hit/miss 计费 | OpenAI 有自动缓存但字段/价格不同 | 字段名以 DeepSeek 为准 |
| 上下文压缩 | 无服务端压缩 | OpenAI 有 truncation/context_management（Responses） | DeepSeek 明确不支持 |
| Anthropic 协议 | 支持 `/anthropic`，thinking 有 signature | Anthropic 原生 | 官方 chat-demo 对历史 thinking 的策略与 Chat Completions 不同，勿混用 |

## 16. 关键证据原文摘录

### 16.1 多轮/无状态

> The DeepSeek `/chat/completions` API is a "stateless" API, meaning the server does not record the context of the user's requests. Therefore, the user must **concatenate all previous conversation history** and pass it to the chat API with each request.
>
> — https://api-docs.deepseek.com/guides/multi_round_chat/

### 16.2 reasoning 回传

> If the request **carries the `tools` parameter**: the `reasoning_content` of all previous turns should be passed back to the API and will be concatenated into the context.
>
> If the request **does not carry the `tools` parameter**: `reasoning_content` does not need to be passed back; even if passed to the API, it will be ignored and will not be concatenated into the context.
>
> — https://api-docs.deepseek.com/guides/thinking_mode/

> for requests carrying the `tools` parameter, the `reasoning_content` must be fully passed back to the API in all subsequent requests — even for turns where the model did not perform a tool call. If your code does not correctly pass back `reasoning_content`, the API will return a 400 error.
>
> — https://api-docs.deepseek.com/guides/thinking_mode/

### 16.3 工具配对

> In the Chat Completion API: an assistant message with `tool_calls` must be followed immediately by one `tool` message per call, with matching `tool_call_id` values. The API validates the pairing and rejects duplicate IDs, but does not verify that the calls were generated by the model or that the tools are declared in `tools`.
>
> — https://api-docs.deepseek.com/guides/tool_calls/

### 16.4 缓存规则

> A cache hit requires that the corresponding prefix has already been "persisted" (written to the disk cache). Due to the Sliding Window Attention mechanism, the storage and matching of cached prefixes differs from before. Each cached prefix is an independent, complete unit. A subsequent request can only hit the cache if it **fully matches** a **cache prefix unit**.
>
> — https://api-docs.deepseek.com/guides/kv_cache/

> The cache system works on a "best-effort" basis and does not guarantee a 100% cache hit rate.
>
> Cache construction takes seconds. Once the cache is no longer in use, it will be automatically cleared, usually within a few hours to a few days.
>
> — https://api-docs.deepseek.com/guides/kv_cache/

### 16.5 无托管会话/压缩

> `previous_response_id` | Not supported (stateless API)
> `conversation` | Not supported (stateless API)
> `store` | Not supported. The response always carries `store: false`
> `truncation` | Not supported. Requests exceeding the context window return a `400` error
> `context_management` | Not supported
>
> — https://api-docs.deepseek.com/guides/responses_api/

### 16.6 超限 400

> An input blocked by content review returns `400 Content Exists Risk`. A request whose context exceeds the model limit returns `400`.
>
> — https://api-docs.deepseek.com/guides/web_tools/

### 16.7 官方 harness 压缩默认值

> With context window `W`, effective request output cap `O`, and headroom `B`, the default trigger is `floor(min(W × 0.8, W − O − B))`, where `B = 65,536` tokens. Retention keeps the newest 16% of `W − O` verbatim.
>
> — https://github.com/deepseek-ai/deepseek-harness/blob/master/packages/compaction/compaction-basic/README.md

> The defaults trim any result with more than 8,192 text characters to its first 4,096 plus its last 1,024, joined by the marker.
>
> — https://github.com/deepseek-ai/deepseek-harness/blob/master/packages/compaction/compaction-tool-result-pruner/README.md

> The summarization directive moves from the **front** of the request (a fresh `system` prompt) to the **end** of the conversation (the final `user` message). The auxiliary call now reproduces the last routed request's prefix verbatim and appends one trailing instruction, so it is a genuine prefix-extension of the warm request and the provider reuses the cached tokens.
>
> — https://github.com/deepseek-ai/deepseek-harness/blob/master/.agents/notes/archived/bug-fix/2026-07-21-compaction-summary-prefix-cache-reuse.md

## 17. 参考链接

- 模型与价格：https://api-docs.deepseek.com/quick_start/pricing/
- 更新日志：https://api-docs.deepseek.com/updates/
- 思考模式：https://api-docs.deepseek.com/guides/thinking_mode/
- 多轮对话：https://api-docs.deepseek.com/guides/multi_round_chat/
- 工具调用：https://api-docs.deepseek.com/guides/tool_calls/
- Chat Completions API：https://api-docs.deepseek.com/api/create-chat-completion/
- List Models：https://api-docs.deepseek.com/api/list-models/
- 上下文硬盘缓存：https://api-docs.deepseek.com/guides/kv_cache/
- Responses API：https://api-docs.deepseek.com/guides/responses_api/
- 网页工具：https://api-docs.deepseek.com/guides/web_tools/
- Token 用量：https://api-docs.deepseek.com/quick_start/token_usage/
- 错误码：https://api-docs.deepseek.com/quick_start/error_codes/
- 限流与隔离：https://api-docs.deepseek.com/quick_start/rate_limit/
- 官方 tokenizer：https://cdn.deepseek.com/api-docs/deepseek_v4_tokenizer.zip
- 官方 chat-demo：https://github.com/deepseek-ai/chat-demo
- 官方 harness：https://github.com/deepseek-ai/deepseek-harness
- harness compaction 文档：https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/subsystems/compaction.md
- harness token-meter 文档：https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/subsystems/token-meter.md
