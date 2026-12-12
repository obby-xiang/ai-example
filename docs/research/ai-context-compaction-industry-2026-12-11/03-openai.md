身份核对通过：

```
{"agentId":"agent-405","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-405","usageModel":"DeepSeek/deepseek-flash","usageTime":1797000954192}
```

**关于落盘**：本 agent 为只读调研角色（无 Write/Edit 工具，规则亦禁止用 Bash 写文件），因此无法直接生成 `<RUNTIME_LOG_DIR>/context-compaction-research-20261211/openai.md`。下面给出**该文件的完整正文**，请主控原样落盘到该路径。

> 取证注记：GitHub REST API 本轮配额用尽（`/rate_limit` remaining=0），故**拿不到 tag 的 commit SHA**；源码均按 **tag** 拉取 raw 文件（可复现），行号为该 tag raw 文件内行号。文档站正文按 2026-12-11 抓取。

---

# OpenAI Responses / Agents SDK：conversation state、truncation、compaction、session/context 管理

- 取证时间：2026-12-11
- 版本：`openai/openai-python` **v3.66.0**（release 2026-12-07）、`openai/openai-agents-python` **v0.27.0**（2026-12-09）、`openai/openai-agents-js` **v0.23.2**（2026-12-09）
- 只依据：OpenAI 官方文档 + 上述三个官方仓库 tag 下源码。**未**参照第三方博客/论坛
- 约定：`【证据】`= 文档或源码直读；`【推断】`= 由代码路径推导，未实机验证

## 0. 核心结论（先给答案）

1. **Responses 的"托管状态"有三条路**【证据】：`previous_response_id`（链式）、`conversation`（Conversations API，durable 对象）、或完全自管 input 数组。`previous_response_id` 与 `conversation` **互斥**（SDK docstring 明写）。
2. **`truncation` 只有两值**：`auto` / `disabled`（默认 disabled）。`auto` = 超上下文窗时**从对话开头丢 items**；部分模型因"输入上限已扣掉最大输出额度"会更早开始修剪。这是**服务端丢历史**，不是摘要、不是压缩。【证据】
3. **已有真正的 server-side compaction**【证据】：
   - 自动：`POST /v1/responses` 带 `context_management: [{type:"compaction", compact_threshold:<tokens>}]`，跨阈值时服务端压缩并在同一流里产出 `compaction` item（**无需**单独调用），`store=false` 时 ZDR-friendly；
   - 显式触发：最后一条 input 追加 `{"type":"compaction_trigger"}`；
   - 独立端点：`POST /v1/responses/compact`（SDK `client.responses.compact(...)`），**无状态**、ZDR-friendly，返回 `response.compaction` 对象（`output` = 用户消息 + 单个 compaction item），把返回值当作**下一个 canonical window**，**不得再裁剪**。
4. **prompt cache 不是压缩**：它缓存 KV 前缀（隐式/显式断点、ttl 30m/12h、`prompt_cache_key`、`cached_tokens`），只影响成本/延迟；压缩会**改写前缀**导致缓存命中下降——官方明确把"压缩改变前缀"列为缓存常见陷阱。【证据】本文不把 cache 当 compaction。
5. **Agents SDK 的 session 是"条数窗口"，不是 token 预算**：`SessionSettings.limit`/`get_items(limit)` 只按**item 条数**裁剪；`SQLiteSession` 取最新 N 条（跳过坏行），`OpenAIConversationsSession` 走服务端 Conversations API（limit 时 desc 分页后反转）。**没有**基于 token 的裁剪。【证据】
6. **工具配对由上层显式修复/保护**：`drop_orphan_function_calls` 删除无输出的 call 与无 call 的 output，并连带删除"紧邻被删 call 之前"的 reasoning（API 会拒绝孤立 reasoning）；compaction session 还会拒绝在"工具/程序组被切断""MCP 审批请求/响应不成对""本地工具输出未落"时压缩，且压缩窗口边界对齐到用户消息。【证据】
7. **reasoning 是加密状态**：reasoning item 默认带 `encrypted_content`（流式要用 `response.output_item.done` 里的完整值）；stateless/ZDR 场景必须回放；`reasoning.context` 支持 `auto|current_turn|all_turns`（gpt-5.6 族默认 `all_turns`）。【证据】
8. **没有"流式断点续传"这种能力**：本文核对范围内，Responses 的 state/compaction 都是"历史窗口管理"；WebSocket 模式的 `previous_response_id` 说明里也只讲"缓存不到就 `null` + 全量 input"，不涉及补帧。【证据+推断】

## 1. 版本与取证路径

| 仓库 | tag | 关键路径 |
|---|---|---|
| openai-python | `v3.66.0` | `src/openai/resources/responses/responses.py`、`src/openai/types/responses/response_create_params.py`、`types/responses/compacted_response.py`、`types/responses/response_reasoning_item.py`、`types/shared/reasoning.py` |
| openai-agents-python | `v0.27.0` | `src/agents/memory/{session.py,session_settings.py,sqlite_session.py,openai_conversations_session.py,openai_responses_compaction_session.py}`、`src/agents/run_internal/{session_persistence.py,items.py}`、`src/agents/run.py`、`src/agents/model_settings.py`、`src/agents/models/openai_responses.py` |
| openai-agents-js | `v0.23.2` | `packages/agents-core/src/memory/{session.ts,memorySession.ts,historyMutations.ts}` |

## 2. 托管状态：`previous_response_id` / `conversation` / 自管

### 2.1 API 形状【证据】

- `previous_response_id`：`response_create_params.py:161-166` — "The unique ID of the previous response… **Cannot be used in conjunction with `conversation`**"
- `conversation`：`response_create_params.py:137`（类型 `Conversation = Union[str, ResponseConversationParam]`，`:410`）
- 两者在 `responses.create` 都是可选参数：`responses.py:137/148`、`:185/196`、`:232/243`（同步/流式重载）
- Agents SDK 的 `ModelSettings` 侧同样暴露 `truncation/store/prompt_cache_retention/prompt_cache_options`：`model_settings.py:123/144/150/198`，并透传到请求体：`models/openai_responses.py:1057-1078`

### 2.2 文档语义【证据】

- [Conversation state](https://developers.openai.com/api/docs/guides/conversation-state)：
  - 自管：把上一轮 `response.output` 追加进 `input`；stateless reasoning 场景要求**保留 output 数组里的每个 item**（含加密 reasoning）；
  - Conversations API：`openai.conversations.create()` 得到 durable id，跨 session/设备/job 复用，随后 `responses.create(conversation=conv.id)`；
  - `previous_response_id`：链式，`developer` 消息会留在链里，**顶层 `instructions` 只对当次请求生效**；
  - **计费**：即使使用 `previous_response_id`，链上所有历史 input tokens 仍按输入计费；
  - **保留期**：response 对象默认存 30 天（`store=false` 可关）；**conversation 及其 items 不受 30 天 TTL 限制**；
  - WebSocket 模式的 `previous_response_id`：连接内有本地缓存；缓存不到时"把 `previous_response_id` 置 `null` 并传完整 input"。

### 2.3 Agents SDK 的"谁管历史"【证据】

`run.py:729-796`：
```
server_manages_conversation = conversation_id is not None or previous_response_id is not None or auto_previous_response_id
```
- 为真时：`prepare_input_with_session(..., include_history_in_prepared_input=False)` —— **session 历史不进模型输入**（服务端有状态），且 `session_persistence_enabled = session is not None and server_conversation_tracker is None`，即**不再把 session 当历史源**；
- 为假时：session 历史 + 新输入一起进模型。
- 【推断】因此"session（自管）+ previous_response_id（托管）"混用会得到"session 仍被写但不被读"的半状态，属于要避免的组合。

## 3. Truncation（`auto` / `disabled`）

【证据】`response_create_params.py:341-348`：

- `auto`：输入超过模型上下文窗时，**从对话开头丢 items** 以适配窗口；部分模型会更早开始修剪，因为 API 已经把"模型最大输出额度"从输入上限里扣掉（即使你设了更小的 `max_output_tokens`）。
- `disabled`（默认）：超窗直接 **HTTP 400**。

要点：
- 这是**静默丢历史**，没有摘要、没有占位 item，也不保证保留 tool 配对；
- 与 compaction 的区别：truncation 是"裁掉开头"，compaction 是"生成不透明压缩项替换前缀"；
- 【推断】`truncation=auto` + 工具密集对话会切到 `function_call`/`function_call_output` 中间，需要调用方自己保证配对（见 §6 SDK 的 `drop_orphan_function_calls`）。

## 4. Server-side compaction（已存在，三种入口）

### 4.1 自动压缩：`context_management` + `compact_threshold`【证据】

- SDK 类型：`response_create_params.py:402-407`
  - `type: Required[str]` —— "Currently only **'compaction'** is supported"
  - `compact_threshold: Optional[int]` —— "Token threshold at which compaction should be triggered"
- 位置：`responses.create(..., context_management=[{...}])`（`responses.py:136/184/231`，请求体 `:277/:431/:1444`）
- 文档（[Compaction](https://developers.openai.com/api/docs/guides/compaction)）：
  - 渲染后的 token 数跨过阈值即服务端压缩；
  - **不需要**单独调 `/responses/compact`；
  - 响应流里出现一个**加密的 compaction item**；
  - **ZDR**：`store=false` 时服务端压缩仍 ZDR-friendly；
  - 压缩项是"不透明、非人读"的，承载前序状态与 reasoning 的浓缩；
  - 若历史里有 `configuration_update` items，压缩后会紧跟**一条新的 `configuration_update`**，携带最新的 `reasoning.effort` / `text.format`；无更新则不发；
  - `additional_tools`（开发者中途加的工具）会被存进压缩项，跨多次自动压缩保留；
  - 延迟建议：自管 input 数组时，可以把"最近一次 compaction item 之前"的 items 丢掉；**用 `previous_response_id` 链式时不要手动裁剪**。

### 4.2 显式触发：`compaction_trigger` 输入项【证据】

- 文档：在 `POST /v1/responses` 的 input **最后**追加 `{"type":"compaction_trigger"}`；保留早先的 `configuration_update`（其设置在生成摘要时生效）；返回 `compaction` item（且**不带**新的 `configuration_update`——需要自己补一条）；
- 注意：显式触发产生的 compaction item **不携带** `additional_tools` 声明；续跑时需要重新在 `tools` 里给，或追加新的 `additional_tools`。

### 4.3 独立端点：`POST /v1/responses/compact`【证据】

- SDK：`responses.py:1755` `def compact(...)`；请求体关键参数 `:1883-1892`：`image`、`input`、`instructions`、`previous_response_id`、`prompt_cache_key`、`prompt_cache_options`、`prompt_cache_retention`、`safety_identifier`、`service_tier`；路径 `:2048` `"/responses/compact"`
- 返回：`CompactedResponse`（`compacted_response.py`）——`object: Literal["response.compaction"]`、`output: List[ResponseOutputItem]`（docstring："**all user messages, followed by a single compaction item**"）、`usage`、`image`
- 文档：
  - **完全无状态**、ZDR-friendly；
  - 送入的 window **本身必须仍然落在模型上下文窗内**；
  - 返回的是**下一个 canonical window**，**不要再裁剪**；
  - 会拒绝含 `configuration_update` 的历史（包括通过 `previous_response_id` 继承的更新）——需要先剥掉更新项，压缩后再补一条新的；
  - 工具图片场景要注意 `image.context_compression`（默认 `auto`）在 WS/HTTP 间可能解析不同，沿用旧响应的 `enabled/disabled` 有助于复用缓存前缀。
- 【推断】"output = 用户消息 + 单个 compaction item" 意味着：**压缩后助手文本/工具输出全部被摘要吸收**，只有用户消息与不透明压缩项保留；这解释了为什么"压缩后必须整窗使用"。

### 4.4 与 prompt cache 的关系（不要混淆）【证据】

[Prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching) 明确把"压缩"列为影响缓存命中的因素：
- 缓存的单位是**前缀 KV**（非 token 文本），命中要求前缀逐字节一致；
- 压缩会替换先前上下文 → 前缀改变 → **压缩后第一个请求只能复用更少缓存**；
- 建议"让可复用指令/参考资料保持不变，压缩上下文接在后面"，并对比压缩前后的总输入成本。
- 缓存本身：`prompt_cache_options`（`response_create_params.py:460-500`）：`mode: implicit|explicit`、`prewarm`、`ttl: 30m|12h`（`comparison_response_id` 用于诊断）；`prompt_cache_key` 用于分桶计费/路由；`usage.input_tokens_details.cached_tokens` / `cache_write_tokens` 是唯一可信指标。

## 5. Reasoning 的加密状态与回放约束

【证据】

- `ResponseReasoningItem`（`response_reasoning_item.py:36-60`）：`id`、`summary`、`content?`、**`encrypted_content?`**、`status?`；docstring：
  - `encrypted_content` 由 `POST /v1/responses` 与 WebSocket `response.create` **默认填充**；
  - **流式**必须用 `response.output_item.done` 里的完整值（`output_item.added` 可能不完整）；
  - `store=false` 或 ZDR 场景尤其重要。
- `include` 可选 `reasoning.encrypted_content`（`response_create_params.py:94-98`）。
- `reasoning.context`（`types/shared/reasoning.py:18-26`）：`auto | current_turn | all_turns`；`auto` 时由模型决定，**gpt-5.6 族默认 `all_turns`**，更早模型默认 `current_turn`；响应里回显的是本次生效值。
- 回放约束：孤立的 reasoning item 会被 API 拒绝（"reasoning item provided without its required following item"）——Agents SDK 因此在删 call 时**连带删掉紧邻其前的 reasoning**（`run_internal/items.py:218-226`）。
- 对话状态指南：stateless 自管时"保留 output 数组里的每一项"；`reasoning.context: all_turns` 让更早轮次的 reasoning 被渲染进下一次采样。

## 6. Agents SDK 的 Session / 裁剪 / 工具配对

### 6.1 Session 契约：**条数**上限【证据】

- `memory/session.py`：`Session` 协议 `get_items(limit: int | None = None)`（"latest N items in chronological order"）、`add_items`、`pop_item`、`clear_session`；`session_settings: SessionSettings | None`
- `memory/session_settings.py`：`SessionSettings.limit: int | None`；`resolve_session_limit(explicit, settings)`：显式优先，否则 settings；`None` = 不限；0/负数 = 返回空（语义保留）
- 【证据】**没有任何 token 预算字段**——SDK 的 session 是"条数窗口"，token 控制靠 API 侧（truncation/compaction/context window 报错）。

### 6.2 `SQLiteSession`：取最新 N 条【证据】

`memory/sqlite_session.py:286-358`：
- `limit is None` → 全量 `ORDER BY id ASC`
- `limit > 0` → `ORDER BY id DESC LIMIT window`，反转成时间序；**跳过坏 JSON 行**；若有效条数不足则 window 翻倍重取，直到够 `limit` 或取尽；返回 `items[-limit:]`
- `limit <= 0` → 保留 SQLite 旧语义（0 = 空；负数 = 不限）
- 结论：**纯条数窗口，无 token 估算，无配对感知**（边界可能落在 call/output 之间）。
- 另有 `_get_compaction_snapshot(limit)`（`:366+`）：在 `BEGIN IMMEDIATE` 内比对"当前尾部"与快照，只有完全一致才替换（CAS），支持 `prune_prefix` → 压缩替换是**原子后缀替换**，避免并发写覆盖。

### 6.3 `OpenAIConversationsSession`：服务端 Conversations【证据】

`memory/openai_conversations_session.py:88-118`：
- `get_items(None)`：`conversations.items.list(order="asc")` 全量
- `get_items(limit)`：`order="desc"` 分页、累积到 `>= limit` 即停，再 `reverse()` → 最新 N 条时间序；`limit == 0` 直接 `[]`
- `add_items`：按 **20 条一批** `conversations.items.create`
- 历史**存在服务端**（conversation object），本地只保留 id；`pop_item` = 取 1 条后 delete。

### 6.4 `OpenAIResponsesCompactionSession`：把 `responses.compact` 接进 session【证据】

`memory/openai_responses_compaction_session.py`：
- 定位：`Session` **装饰器**，包住底层 session（SQLite/Conversations），历史增长时调 `responses.compact` 并用压缩窗替换存储
- 触发（默认）：`DEFAULT_COMPACTION_THRESHOLD = 10`，`default_should_trigger_compaction` = **候选 items ≥ 10**（`select_compaction_candidate_items` 排除 user message 与已有 compaction item）→ 注意：**触发是条数启发式**，真正的压缩由 API 的 token 阈值/摘要完成
- 模式：`auto | previous_response_id | input`；`_resolve_compaction_mode`（`:1008-1020`）：`auto` + `store=False` → `input`；`auto` + 无 response_id → `input`；否则 `previous_response_id`
- 保护（缺一即**跳过压缩并保留历史**）：
  - 完整历史必须能与"最近一次模型交换"逐条匹配（digest 比对），否则跳过；
  - 窗口边界对齐到**用户消息**，保证 reasoning 与其后的 model-emitted item 不被拆开；
  - `drop_orphan_function_calls(session_items, output_pruning_indexes=all) != session_items` → 跳过（工具/程序组会被切断就不压）；
  - hosted MCP：`mcp_approval_request` 与 `mcp_approval_response` 的 request id 集合必须相等，否则跳过；
  - 若有**本地工具输出未落**，runner 会**推迟**压缩（`run_internal/session_persistence.py:800-830` 的 `has_local_tool_outputs` → `_defer_compaction`）
- 手动 `run_compaction()`：**替换完整存储历史**（即使底层默认只暴露部分 items），并受 `max_rollback_items` 回滚预算约束；溢出则历史不变
- 【推断】这套设计的核心不是"压缩算法"，而是**"压缩必须是可证明安全的后缀替换"**：不完整/不匹配/会拆组，一律不压。

### 6.5 Runner 侧：窗口 + 配对修复【证据】

`run_internal/session_persistence.py`：
- `prepare_input_with_session`（`:444+`）：
  - 有 `SessionSettings.limit` → `get_items(limit)`；否则允许 session 自己做窗口（`_HistoryWindow`）；
  - 历史 + 新输入合并后，**`drop_orphan_function_calls(prepared, pruning_indexes=<history idx>, output_pruning_indexes=<history idx>)`**（`:612-618`）——即：窗口裁剪后，**孤儿 call 与孤儿 output 都被删除，并连带删除紧邻的 reasoning**；
  - 当历史长度恰好等于窗口上限时，调用 `_omit_boundary_assistant_message_ids`（`:1943-1954`）：把首条 assistant 的 `msg_...` id 去掉，**按值重放**该片段（避免"窗口切掉了它的 reasoning 却带着服务端 id 重放"导致 404/校验失败）
- `drop_orphan_function_calls`（`run_internal/items.py:211-233`）：删除无输出的 call、删除无 call 的 output；`preserve_pending_async_calls` 可保留待决异步调用；程序（program）与 hosting/MCP 有各自的配对规则。

## 7. 托管 vs 自管：对比与边界

| 维度 | 托管（conversation / previous_response_id） | 自管（input 数组 / Agents session） |
|---|---|---|
| 历史存放 | 服务端；conversation items **无 30 天 TTL**，response 默认 30 天 | 你的 DB/Redis/SQLite |
| 每轮发送 | 只发新输入（`previous_response_id`/`conversation`） | 全量或窗口后的 items |
| 计费 | 链上历史仍按输入计费 | 同左（你发多少算多少） |
| 裁剪 | `truncation=auto`（服务端丢开头）或 compaction | session `limit`（条数）+ 自己配对修复 |
| 压缩 | `context_management`（自动）/ `compaction_trigger`（显式）；链式**不要手动裁剪** | `responses.compact` 独立端点 + 自己替换窗口；**不得再裁剪返回值** |
| ZDR | `store=false` + 加密 reasoning；服务端压缩 `store=false` 也 ZDR-friendly | 同左；compact 端点本身无状态 |
| 断流/恢复 | 仅"历史 + id 链"；缓存丢失时置 null + 全量 input | 完全靠你 |

【推断】托管路线的隐含代价：**历史不归你控制**（30 天/压缩时机/裁剪点），排查"模型为什么忘了"需要 provider 侧支持；自管路线的隐含代价：**你必须自己保证配对、窗口边界、reasoning 回放**。

## 8. 工具输出、reasoning、恢复/失败边界

**工具输出**
- 自动压缩会把 `additional_tools` 声明存进压缩项（跨多次压缩保留）；`tool_choice` 指向不存在的函数 → 400；hosted MCP 只保 `server_label`，凭据需下轮再给【证据：compaction 文档】
- 独立 compact：**不恢复** `additional_tools`；含 `configuration_update` 会被拒【证据】
- Agents SDK：压缩前做**组完整性**检查（call/output、program、MCP approval）；本地工具输出未落则**推迟**压缩【证据】

**Reasoning**
- 加密 reasoning 可回放（stateless/ZDR 必需）；流式取 `output_item.done`；孤立 reasoning 会被 API 拒绝 → SDK 删 call 时连带删 reasoning；压缩窗口边界对齐用户消息以保住"reasoning + 其后续 item"【证据】

**恢复/失败边界**
- response 30 天保留；conversation 无 TTL；WS 缓存不到时"`previous_response_id=null` + 全量 input"【证据】
- compact 端点：输入窗必须先装得下；返回窗是 canonical，不得裁剪；含 `configuration_update` → 拒绝【证据】
- Agents compaction：不完整/不匹配/会拆组/本地输出未落 → **跳过并保留历史**（不会半压）；手动压缩受 `max_rollback_items` 预算约束；并发用 `_mutation_lock` + CAS 后缀替换【证据】
- 【未验证】失败重试策略、压缩请求本身失败后的重试/退避：本次未在源码中系统核对，标注为未验证。

## 9. 对本项目的启示

1. **压缩产物应是"不透明项 + 尾部原文"，而不是自由文本摘要**：OpenAI 的 `compaction` item 不可人读、可重放、可跨多次压缩累积（含 `additional_tools`/`configuration_update`）。我们的"压缩摘要 + 保留最近 N 轮"可以借鉴：**摘要项要带类型与顺序位，禁止下游再改写/再裁剪**。
2. **双阈值**：服务端用 **token 阈值**（`compact_threshold`）；SDK 兜底用**条数**（≥10 候选）。我们的预算批可以照此：主判据 token，条数只做"太小不值得压"的下限。
3. **压缩必须"整组"**：工具 call/output、审批 request/response、reasoning + 其后续 model item，三者任一被切断就**不压**。这正好对应我们 `tool_use/tool_result` 配对与 HITL 保护的既有不变量。
4. **压缩要可证明安全**：完整历史匹配 + 原子后缀替换（CAS）+ 回滚预算 + 有并发锁。我们已有 run 快照/写门/fence，可以把"压缩替换"做成同等级别的受保护写，而不是"读-改-写"。
5. **区分三种"状态"**：托管历史（conversation/previous_response_id）、窗口裁剪（truncation/limit）、压缩（compaction）。三者语义不同、代价不同；**都不要与"生成级续跑/断点续传"混谈**——OpenAI 这些能力都不提供"补帧"。
6. **不要把 prompt cache 当压缩**：cache 只省成本/延迟，且压缩会破坏前缀、降低命中；评估压缩效果要用"总输入 token + 质量"，不能用 `cached_tokens`。
7. **reasoning 回放要按值**：若我们未来接 reasoning 模型，需保存加密 reasoning 并**与其后续 item 绑定**；窗口切到中间时要像 SDK 一样"去掉边界 id、按值重放"。

## 10. 证据 / 推断分栏

| 主张 | 类型 | 依据 |
|---|---|---|
| `previous_response_id` 与 `conversation` 互斥 | 证据 | `response_create_params.py:161-166` |
| `truncation` 仅 `auto/disabled`，auto 从头丢 items，disabled 400 | 证据 | `response_create_params.py:341-348` |
| 自动压缩 `context_management[type=compaction].compact_threshold`（token） | 证据 | `response_create_params.py:402-407`；compaction 文档 |
| 自动压缩不需单独调用、流内产出加密 compaction item、`store=false` 仍 ZDR-friendly | 证据 | compaction 文档 |
| 显式触发 = input 末尾 `{"type":"compaction_trigger"}`；不携带 `additional_tools` | 证据 | compaction 文档 |
| 独立端点 `POST /responses/compact`（无状态、output=用户消息+单个 compaction item、拒 `configuration_update`、不得再裁剪） | 证据 | `responses.py:1755/2048`；`compacted_response.py`；compaction 文档 |
| prompt cache = KV 前缀，非压缩；压缩会降低命中 | 证据 | prompt-caching 文档 |
| reasoning 默认带 `encrypted_content`，流式取 `output_item.done`；`reasoning.context` 三值 | 证据 | `response_reasoning_item.py:47-56`；`shared/reasoning.py:18-26` |
| Session 只按条数裁剪（`SessionSettings.limit`） | 证据 | `session_settings.py`；`session.py` |
| SQLiteSession 取最新 N、跳坏行、无 token/配对逻辑 | 证据 | `sqlite_session.py:286-358` |
| ConversationsSession 服务端存储，limit 时 desc 分页再反转，add 20/批 | 证据 | `openai_conversations_session.py:88-118` |
| 压缩 session：≥10 候选触发、排除 user/compaction、组完整性/MCP 配对/本地输出推迟、边界对齐用户消息、CAS 后缀替换 | 证据 | `openai_responses_compaction_session.py:40-70/330-440/1008-1020`；`session_persistence.py:800-830` |
| Runner 窗口裁剪后 `drop_orphan_function_calls` 连带删 reasoning，边界 assistant id 按值重放 | 证据 | `session_persistence.py:612-621/1943-1954`；`run_internal/items.py:211-233` |
| 托管对话时 session 历史不进模型输入 | 证据 | `run.py:729-796` |
| "没有流式断点续传" | 推断（基于文档/源码范围） | 文档只描述历史/窗口/压缩；未见补帧机制 |
| compact 失败重试/退避未系统核对 | 未验证 | — |
| JS SDK 无 SQLite/compaction 具体实现（仅有接口与 MemorySession） | 证据（有限） | `packages/agents-core/src/memory/{session.ts,memorySession.ts}`；扩展包目录未见 sqlite/compaction |

## 11. 参考

**文档**
- [Conversation state](https://developers.openai.com/api/docs/guides/conversation-state)
- [Compaction](https://developers.openai.com/api/docs/guides/compaction)
- [Prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching)
- [Responses API reference](https://developers.openai.com/api/docs/api-reference/responses/create)

**源码（tag 固定）**
- openai-python `v3.66.0`
  - `https://raw.githubusercontent.com/openai/openai-python/v3.66.0/src/openai/resources/responses/responses.py`（:137/148/165、:136/184/231、:1755 compact、:1883-1892 compact 参数、:2048 路径）
  - `.../types/responses/response_create_params.py`（:94-98 include、:341-348 truncation、:402-407 ContextManagement、:410 Conversation、:460-500 PromptCacheOptions）
  - `.../types/responses/compacted_response.py`
  - `.../types/responses/response_reasoning_item.py`
  - `.../types/shared/reasoning.py`
- openai-agents-python `v0.27.0`
  - `.../src/agents/memory/session.py`、`session_settings.py`、`sqlite_session.py`（:286-358、:366+）、`openai_conversations_session.py`（:88-118）、`openai_responses_compaction_session.py`（:40-70、:216-233、:330-440、:1008-1020）
  - `.../src/agents/run_internal/session_persistence.py`（:278-320、:444-560、:612-621、:800-855、:1943-1954）、`run_internal/items.py`（:211-233）
  - `.../src/agents/run.py`（:729-796）、`model_settings.py`（:123/144/150/198）、`models/openai_responses.py`（:1057-1078）
- openai-agents-js `v0.23.2`
  - `.../packages/agents-core/src/memory/session.ts`（:28-74、:205-240）、`memorySession.ts`（:51-66）

**版本元数据**
- Releases：`https://github.com/openai/openai-python/releases/tag/v3.66.0`、`https://github.com/openai/openai-agents-python/releases/tag/v0.27.0`、`https://github.com/openai/openai-agents-js/releases/tag/v0.23.2`
- commit SHA：**未取到**（GitHub API 配额耗尽；tag 已足够复现）

---

### 附：未验证清单

1. 未实机调用 `context_management`/`responses.compact`/Conversations API，行为均以文档+SDK 类型为准；
2. compact 失败后的重试/退避与幂等键，本次未在源码中系统核对；
3. agents-js 的 SQLite/compaction 具体实现未逐一枚举（仅核对 `memory` 目录与接口）；
4. `drop_orphan_function_calls` 对"program/hosted MCP"的完整分支只读到摘要与部分实现（`items.py:211-263`）；
5. commit SHA 缺失见 §11。

**建议落盘路径**：`<RUNTIME_LOG_DIR>/context-compaction-research-20261211/openai.md`（正文即上文，从一级标题开始）。