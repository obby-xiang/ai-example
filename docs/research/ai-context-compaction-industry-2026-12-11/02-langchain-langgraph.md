身份自证输出：

```json
{"agentId":"agent-400","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-400","usageModel":"DeepSeek/deepseek-flash","usageTime":1797000955714}
```

与任务要求一致。以下为对 LangChain / LangGraph 官方源码与文档的只读调研正文。

> 说明：本子代理为只读探索角色，没有 Write/Edit 工具，无法在指定路径创建 md 文件；以下正文即待写入 `<RUNTIME_LOG_DIR>/context-compaction-research-20261211/langchain-langgraph.md` 的完整内容，请主控落盘。

---

# LangChain / LangGraph 摘要中间件、trim_messages 与 checkpoint 上下文压缩调研

## 0. 版本与来源

| 项目 | 版本/提交 | 访问日期 |
|---|---|---|
| `langchain-ai/langchain` Python | `master` = `8026ff076cee81e111c2deea4ab9e20d5c254fa7`；`langchain` 1.6.0（`libs/langchain_v1/pyproject.toml`） | 2026-12-11 |
| `langchain-ai/langgraph` Python | `main` = `bc56b63c56c1138c2e0c27620737eb2cc645306e`；`langgraph` 1.3.0（`libs/langgraph/pyproject.toml`） | 2026-12-11 |
| `langchain-ai/langchainjs` | `main` = `f8879c4b43152a82ca5282306b19df1b84b3dd65`；`langchain` 1.6.8（`libs/langchain/package.json`）；tag 列表含 `langchain@1.6.11`，未将其强行映射到该 commit | 2026-12-11 |

主要文档：[Short-term memory](https://docs.langchain.com/oss/python/langchain/short-term-memory)、[Context engineering](https://docs.langchain.com/oss/python/langchain/context-engineering)、[Built-in middleware](https://docs.langchain.com/oss/python/langchain/middleware/built-in)、[Persistence](https://docs.langchain.com/oss/python/langgraph/persistence)、[Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers)。

---

## 1. 核心结论

1. **`SummarizationMiddleware` 是持久化状态改写，不是临时裁剪。** 它在 `before_model` 中返回 `RemoveMessage(REMOVE_ALL_MESSAGES)` + 新 summary HumanMessage + 保留的近期消息；这个 `messages` 更新进入 graph state，随后被 checkpointer 快照保存（[summarization.py L479-L516](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L479-L516)、[context-engineering](https://docs.langchain.com/oss/python/langchain/context-engineering)）。
2. **`trim_messages` 本身是纯函数，是否持久化取决于调用位置。** 放在 `wrap_model_call` 里只改本次模型请求（transient）；放在 `before_model` 里配合 `RemoveMessage` 才会改 canonical state（persistent）。`max_tokens` 是 `trim_messages` 的参数，不是当前 `SummarizationMiddleware` 的 state 保留参数；`messages_to_keep` 已弃用，改用 `keep=("messages", n)`。
3. **tool call / AI-Tool 配对由 cutoff 逻辑保护，不由 `trim_messages` 自动保证。** `_find_safe_cutoff_point` 在 cutoff 落在 `ToolMessage` 时向前找对应 `AIMessage`，把 cutoff 移回到 AI；找不到匹配时向后越过 ToolMessages；`trim_messages` 的 `start_on="human"` 用于 summary 输入，但不是 canonical state 的配对保证（[summarization.py L862-L910](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L862-L910)、`utils.py:1191-1287`）。
4. **没有“existing summary 原地更新”专用机制。** summary 只是一个带 `lc_source="summarization"` 的 `HumanMessage`；下一次摘要会把旧 summary 当作普通历史（若在被摘要的前缀内）再次摘要，或若落在保留后缀则原样保留。Python 没有单独的 summary 字段；JS 复用第一条消息的 id 让投影看起来像更新，但仍是 `RemoveMessage` + 新 summary（[summarization.py L836-L843](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L836-L843)、[JS summarization.ts L457-L468](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L457-L468)）。
5. **故障语义 Python 与 JS 不同。** Python 用 `model.with_retry`（默认最多 3 次尝试），`ContextOverflowError` 额外用“切掉中间”的 prompt 重试一次；仍失败则异常上抛，`before_model` 不返回 state update，canonical history 不被替换。JS 的 `createSummary` 捕获异常并返回 `"Error generating summary: ..."` 字符串，随后仍替换历史——这是 fail-open，不是 Python 的 fail-closed（[summarization.py L267-L279, L430](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L267-L430)、[JS summarization.ts L906-L980](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L906-L980)）。
6. **checkpoint 保存的是 summary + 保留消息，不是单独 summary key。** 当前 thread 的最新 state 里原件被摘要替换；更早的 checkpoint 仍保留原始 messages，可用 `get_state_history()` / time travel 查看或回放，但**默认恢复最新 state 时模型看到的是摘要**（[checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers)、[checkpoint base L101-L133](https://github.com/langchain-ai/langgraph/blob/bc56b63c56c1138c2e0c27620737eb2cc645306e/libs/checkpoint/langgraph/checkpoint/base/__init__.py#L101-L133)）。
7. **`count_tokens_approximately` 只是近似值。** Python 默认 chars/4、每消息 +3 token、工具调用/schema 计入、图片固定 85 token，并可选按 usage_metadata 缩放；Anthropic 路径用 3.3 chars/token。它不是 provider 精确 tokenizer（[utils.py L2307-L2435](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/core/langchain_core/messages/utils.py#L2307-L2435)、[summarization.py L252-L260](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L252-L260)）。

---

## 2. 机制与源码逐项

### 2.1 `before_model` 与 canonical state

**证据：**

- `SummarizationMiddleware.before_model(state, runtime)`（sync，`summarization.py:479-516`）和 `abefore_model`（async，`:520-556`）：
  1. 读取 `state["messages"]`，补全缺失 message id；
  2. 计算 token；
  3. `_should_summarize` 命中后 `_determine_cutoff_index`；
  4. `_partition_messages` 分成 `messages_to_summarize` / `preserved_messages`；
  5. `_create_summary` / `_acreate_summary`；
  6. 返回：
     ```python
     {"messages": [
         RemoveMessage(id=REMOVE_ALL_MESSAGES),
         *new_messages,   # 一条 summary HumanMessage
         *preserved_messages,
     ]}
     ```
- `_build_new_messages` 生成 `HumanMessage(content="Here is a summary of the conversation to date:\n\n{summary}", additional_kwargs={"lc_source": "summarization"})`（`:836-843`）。
- 官方 context engineering 文档明确：summarization **persistently updates state**，“permanently replacing old messages with a summary that’s saved for all future turns”；与 `wrap_model_call` 的 transient 修改相对（[Context engineering](https://docs.langchain.com/oss/python/langchain/context-engineering)）。

**结论：** `SummarizationMiddleware` 改变 canonical history；不是只改模型可见视图。模型可见历史与持久化历史在**这次 hook 上不分离**。

### 2.2 trigger / keep / max_tokens / messages_to_keep

**证据：**

- 当前构造：`trigger`、`keep=("messages", 20)`、`token_counter=count_tokens_approximately`、`summary_prompt`、`trim_tokens_to_summarize=4000`、`summarizer`（`summarization.py:282-292`）。
- `trigger` 支持 `("tokens", n)`、`("fraction", f)`、`("messages", n)`、AND 形式的 dict、OR 形式的 list；不提供 `trigger` 则不会自动摘要（`summarization.py:282-350`；[Built-in middleware: Summarization](https://docs.langchain.com/oss/python/langchain/middleware/built-in)）。
- `keep` 默认最近 20 条消息；也可按 token/fraction 保留（`summarization.py:287, 740-850`）。
- `max_tokens_before_summary` 已弃用，映射到 `trigger=("tokens", value)`；`messages_to_keep` 已弃用，映射到 `keep=("messages", value)`（`summarization.py:400-422`）。
- `max_tokens` 是 `trim_messages` 的参数（`utils.py:1191-1194`），用于 **summary 输入裁剪**的上限；`trim_tokens_to_summarize=4000` 是 middleware 对该上限的默认值（`summarization.py:290`）。
- JS 的 `maxTokensBeforeSummary` / `messagesToKeep` 也已弃用，改用 `trigger` / `keep`；`trimTokensToSummarize` 默认 4000（[JS summarization.ts L65-L66, L190-L200](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L65-L200)）。

**结论：** 不要把 `max_tokens` 当作“保留多少 canonical history”；当前 API 的 state 保留是 `keep`，`max_tokens`/`trim_tokens_to_summarize` 只控制摘要调用的输入大小。

### 2.3 Summary prompt 与 existing summary

**证据：**

- Python `DEFAULT_SUMMARY_PROMPT`（`summarization.py:55-110`）要求结构化输出：
  - `## SESSION INTENT`
  - `## SUMMARY`（choices/conclusions/strategies、rejected options）
  - `## ARTIFACTS`（files/resources created/modified/accessed）
  - `## NEXT STEPS`
  - 并明确“context will overwrite the conversation history”。
- JS `DEFAULT_SUMMARY_PROMPT`（`summarization.ts:36-64`）更简短，没有上述四个 section；`summaryPrefix` 默认 `"Here is a summary of the conversation to date:"`（`L65`）。
- Python `_build_new_messages` 每次新建一条 `HumanMessage`；没有查找旧 summary 的逻辑（`:836-843`）。
- `_partition_messages` 直接 `messages[:cutoff]` / `messages[cutoff:]`（`:852-860`）。如果旧 summary 在 `messages_to_summarize` 内，它会被再次送入 summary prompt；如果它在 `preserved_messages` 内，则原样保留。
- JS `partitionMessages` 会把 `SystemMessage` unshift 到 `messagesToSummarize` 以“capture previous summaries”；`summaryMessage` 复用 `conversationMessages[0].id`，但仍是新 `HumanMessage`，外层仍 `RemoveAll`（[JS summarization.ts L506-L525, L457-L468](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L506-L525)）。

**结论：** LangChain 没有“summary 对象原地更新”机制；旧 summary 是普通消息，可能被再次摘要，也可能被保留。若需要增量维护 summary，必须自行实现显式 summary item/key、稳定 ID 和 prompt 合并规则。

### 2.4 Tool calls / AI-Tool 配对

**证据：**

- `_find_safe_cutoff`（`:862-876`）先按 `keep` 得到目标 cutoff；`_find_safe_cutoff_point`（`:878-910`）：
  - 如果 `messages[cutoff]` 是 `ToolMessage`，收集连续 ToolMessages 的 `tool_call_id`；
  - 向前找带匹配 `tool_calls` 的 `AIMessage`，找到则把 cutoff 移到该 AI；
  - 找不到匹配 AI 时，向后越过这些 ToolMessages，避免保留孤立的 tool 结果。
- 如果 cutoff 落在 `AIMessage`（含 tool_calls），保留后缀从该 AI 开始，AI + 后续 Tool 都保留；不会拆分。
- `trim_messages` 自身不保证 AI/Tool 配对；`_last_max_tokens` 只按 token 和 `start_on`/`include_system`/`end_on` 处理（`utils.py:2149-2200`），`start_on="human"` 会丢掉保留窗口之前的非 human 消息。middleware 在 canonical cutoff 上用 `_find_safe_cutoff_point`，summary 输入裁剪再用 `trim_messages`（`:1022-1040`）。
- JS 的 `isSafeCutoffPoint` 额外检查 cutoff 是否落在带 tool calls 的 AI、以及 cutoff 前后 `SEARCH_RANGE_FOR_TOOL_PAIRS=5` 范围内是否存在被拆开的 AI/Tool 对；比 Python 更保守（[JS summarization.ts L762-L826](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L762-L826)）。

**结论：** canonical state 的 AI/Tool 配对由 middleware cutoff 逻辑保护；`trim_messages` 本身不是配对安全器。若在本项目直接使用 `trim_messages` 裁剪 canonical history，必须自己补 AI/Tool 配对保护。

### 2.5 `trim_messages` 与 `count_tokens_approximately`

**证据：**

- `trim_messages(messages, *, max_tokens, token_counter, strategy="last", allow_partial=False, end_on=None, start_on=None, include_system=False, text_splitter=None)`（`utils.py:1191-1210`）。
  - `strategy="last"` 保留最后 ≤max_tokens；
  - `start_on="human"` 在裁剪后丢弃第一个 human 之前的消息，确保模型历史通常从 human/system+human 开始；
  - `include_system=True` 保留 index 0 的 SystemMessage；
  - `allow_partial=True` 允许拆分单条消息内容（用于 summary 输入；不是 canonical state 的完整消息语义）。
- middleware summary 输入（`:1022-1040`）：`max_tokens=trim_tokens_to_summarize`、`token_counter=self.token_counter`、`start_on="human"`、`strategy="last"`、`allow_partial=True`、`include_system=True`；异常时回退最后 15 条（`_DEFAULT_FALLBACK_MESSAGE_COUNT`）。
- `count_tokens_approximately`（`utils.py:2307-2435`）：
  - content chars / `chars_per_token`（默认 4.0）；
  - 每消息 `extra_tokens_per_message=3.0`；
  - AI tool_calls、tool_call_id、tools schema 计入；
  - 图片固定 `tokens_per_image=85`；
  - `use_usage_metadata_scaling=True` 时，用最近 AI message 的 `usage_metadata.total_tokens` 对近似值做 1.0–1.25 缩放；
  - 文档明确“simple approximation, may not match exact token count”。
- middleware 的缩放策略：Anthropic `chars_per_token=3.3`；其他模型 `use_usage_metadata_scaling=True`；`_partial_token_counter` 在二分查找 cutoff 时关闭 usage scaling（`summarization.py:252-260, 440-451, 752-800`）。

**结论：** trigger 的 token 数可能是“近似 + usage 缩放”，cutoff 的 token 数用未缩放近似；两者口径不完全相同。硬上下文限制应使用 provider tokenizer，不应把 `count_tokens_approximately` 当精确值。

### 2.6 失败与重试

**证据（Python）：**

- `self._summary_model = self.model.with_retry(retry_if_exception_type=default_retry_on)`（`:430`）；如果 `summarizer` 是 `BaseChatModel`，也走 `with_retry`（`:461`）；如果 `summarizer` 是普通 Runnable/callable，则只在 `_create_summary` 中 `self.summarizer.invoke(...)`，**没有** `with_retry`（`:913-946`）。
- `Runnable.with_retry` 默认 `max_attempt_number=3`（`langchain_core/runnables/retry.py:126`）；`default_retry_on` 对非 `ModelError` 返回 True，对 `ModelError` 只按其 `is_retryable`（`_retry.py:69-77`）。
- `_create_summary` 捕获 `ContextOverflowError`，用 `_overflow_retry_prompt` 切掉历史中间部分（保留头/尾，预算约一半 token / summary 模型 max_input 的 40%）再调用一次；若 `_overflow_retry_prompt` 返回 None 或再次失败，异常上抛（`:913-946, 989-1020`）。
- 最终失败时 `before_model` 没有返回 state update；异常沿 agent 执行链上抛，canonical history 不被替换。空历史/trim 后为空时返回固定字符串 `"No previous conversation history."` / `"Previous conversation was too long to summarize."`，这是正常返回，会被当 summary 写入。
- JS：`createSummary` 的 `try/catch` 捕获所有异常，返回 `Error generating summary: ${e}`（`:906-980`）；没有 `with_retry`；随后 `beforeModel` 仍返回 `RemoveAll + summaryMessage + preserved`，即**把错误字符串当 summary 持久化**（fail-open）。

**结论：** Python 的失败语义是 fail-closed（重试后仍失败则不写 summary/不改 state）；JS 是 fail-open（写错误摘要并替换历史）。若本项目需要 canonical history 不被污染，不能照搬 JS 行为。

### 2.7 checkpoint 是否保存 summary

**证据：**

- `SummarizationMiddleware.before_model` 返回的 `messages` 是 graph state 的更新；`RemoveAll` + summary + preserved 通过 `add_messages` reducer 进入 `AgentState["messages"]`（`summarization.py:479-516`）。
- LangGraph checkpointer 在**每个 super-step** 保存 graph state 快照；`Checkpoint.channel_values` 就是各 channel 的当前值（[Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers)、[checkpoint base L101-L133](https://github.com/langchain-ai/langgraph/blob/bc56b63c56c1138c2e0c27620737eb2cc645306e/libs/checkpoint/langgraph/checkpoint/base/__init__.py#L101-L133)）。
- `BaseCheckpointSaver.put/put_writes` 负责持久化 checkpoint 与 per-task writes（`checkpoint base L309-L330`；docs “checkpoint at each super-step”）。
- 官方 context engineering 文档明确 summary “permanently replacing old messages with a summary that’s saved for all future turns”；短时记忆文档说 state 由 checkpointer 持久化，每次 invoke/step 更新（[Short-term memory](https://docs.langchain.com/oss/python/langchain/short-term-memory)）。

**结论：** summary 不以独立 key 保存，而是作为 `messages` channel 中的一条 `HumanMessage` 被 checkpoint 保存。当前最新 state/checkpoint 只有 summary + 保留消息；更早 checkpoint 仍保留原始对话，可用于 time travel/审计，但默认 resume 读取的是最新 state（摘要后）。

---

## 3. 证据 / 推断分栏

| 主题 | 证据（官方源码/文档） | 推断（对本项目） |
|---|---|---|
| canonical history | `before_model` 返回 `RemoveAll + summary + preserved`（`summarization.py:479-516`）；context engineering 说 persistent update | 这是“压缩后写回 canonical”，不是只改模型视图；若本项目有 history 与 uiSnapshot 双源，必须明确哪个是 canonical，不能只改一边 |
| summary 表示 | summary 是 `HumanMessage` + `lc_source=summarization`（`:836-843`）；无独立 summary 字段 | 若要审计/更新 summary，需显式 summary item/key；不要假设框架会自动 merge 旧 summary |
| trim_messages | 纯函数，参数 `max_tokens`/`strategy`/`start_on`/`include_system`（`utils.py:1191-1287`） | 放在 `wrap_model_call` 是 transient；放在 `before_model` 并 RemoveAll 才是 persistent；`max_tokens` 不是 state 保留量 |
| token 计数 | `count_tokens_approximately` 近似 + usage scaling（`utils.py:2307-2435`） | 不能作为硬上下文保证；trigger 与 cutoff 口径不同；需 provider tokenizer 校验 |
| AI/Tool 配对 | `_find_safe_cutoff_point` 回退到 AI（`:862-910`）；JS 额外窗口检查 | 若本项目自己裁剪，必须复制这套“cutoff 回退 AI / 不拆对”逻辑；`trim_messages` 不够 |
| 失败 | Python retry 3 次 + overflow 一次切中间，失败上抛不写 state（`:430, 913-946`）；JS 写错误摘要（`JS L906-980`） | 本项目应选择 fail-closed，保留原文并标记降级；不要持久化错误摘要当事实 |
| checkpoint | 每个 super-step 快照；`Checkpoint.channel_values`（`checkpoint base L101-L133`）；summary 在 messages | 最新 resume 看到摘要，旧 checkpoint 才有全文；若需要“压缩但可回查”，要保留 checkpoint/time travel 或外部 audit log |
| HITL | checkpointer 是 interrupt/resume 前提（[Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers)）；summary 持久化 | 中断前若已摘要，批准/恢复看到的是摘要；应在 pending interrupt 时跳过摘要或固定保留工具对 |
| 并行 | 官方文档未定义同一 thread 上并发摘要的 exactly-once/锁语义；checkpoint 按 thread/superstep | 不要假设 middleware 有分布式锁；同一 thread 的摘要应串行化，避免 `RemoveAll` 覆盖并行分支消息 |

---

## 4. 并行、失败、HITL 语义

### 4.1 并行

- `before_model` 是每个模型调用前的 state hook；`SummarizationMiddleware` 没有跨进程锁，也不在文档中承诺同一 thread 的并发摘要安全。LangGraph checkpoint 以 `thread_id` 为主键、按 super-step 保存；并行 branch 共享 `messages` channel 时，`RemoveAll` 是全局替换，若两个摘要同时发生可能互相覆盖。
- AI/Tool 配对保护是按单次 `messages` 列表的 cutoff 做的，不是跨 branch 协调。
- **推断：** 同一 thread 的摘要应串行化（例如由单一调度器/租约保证），不要在多个并行模型节点同时触发。

### 4.2 失败

- Python：summary 模型失败 → 3 次尝试（可重试错误）→ 若 `ContextOverflowError` 用中间截断再试一次 → 仍失败则异常上抛，`before_model` 不返回 state update；canonical history 保持原样，agent 运行失败（除非上层捕获）。
- 自定义 `summarizer` Runnable/callable **没有** `with_retry`；只有 `BaseChatModel` 分支有。需要自己包 retry。
- JS：捕获所有异常 → 返回错误字符串 → 仍替换历史；这是 fail-open，可能把“摘要失败”持久化成一条错误 summary。
- 空历史/trim 后为空：返回固定占位字符串并持久化；这不是失败，但会替换历史，应视为降级事实。

### 4.3 HITL

- HITL 依赖 checkpointer 保存/恢复 thread state（[Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers)）。摘要发生在 `before_model`，属于 state 更新；interrupt/resume 读取最新 state 时会看到摘要后的 messages。
- 旧 checkpoint 仍保留原始 messages，`get_state_history()` 可查看；但默认 resume 不是“回到摘要前”，除非显式使用旧 checkpoint/time travel。
- 若摘要发生在 tool approval interrupt 之前，审批/恢复的模型上下文可能已被压缩；`_find_safe_cutoff_point` 只保证不拆 AI/Tool 对，不保证旧的 pending tool call 一定被保留。**推断：** 有 pending interrupt 时应跳过摘要，或把 pending tool call 固定在保留后缀。

---

## 5. 对本项目的可借鉴点

1. **明确 canonical vs model-visible**：LangChain 用 `before_model` 持久化摘要，用 `wrap_model_call` 做 transient trim。本项目若同时有 history/UI snapshot，必须指定唯一 canonical 源；摘要只能改 canonical 或只改模型视图，不能两边各改一半。
2. **summary 是消息，不是旁路缓存**：用稳定 ID 的 summary 消息进入同一有序消息/线程日志；旧原文放审计日志/旧 checkpoint，不要只存在另一个 UI snapshot 里。
3. **AI/Tool 配对**：cutoff 落在 ToolMessage 时回退到 AI；不要在 Tool 结果和 tool call 之间切；`trim_messages` 自身不保证，需自己实现。
4. **existing summary**：LangChain 没有原地更新；旧 summary 会被再次摘要或保留。若本项目需要增量摘要，定义显式 summary item、稳定 ID 和 merge prompt；否则接受“每次重新摘要旧 summary”。
5. **失败关闭**：参考 Python：重试有限次、overflow 单独降级、最终失败不写 canonical；不要学 JS 把 `"Error generating summary"` 当 summary 持久化。若必须降级，明确 `degraded` 标记并保留原文。
6. **checkpoint/审计**：摘要进入 state 后，最新 checkpoint 没有全文；旧 checkpoint 有。若产品要求“压缩但可回查”，保留 checkpoint 历史或独立原文归档；不要把摘要当唯一副本。
7. **token 计数**：`count_tokens_approximately` 只用于触发/估算；硬限制用 provider tokenizer；trigger 与 cutoff 的缩放口径不同，测试要覆盖。
8. **HITL/并行**：pending interrupt 时不要摘要过界；同一 thread 摘要串行化；不要假设 middleware 有跨实例锁。

---

## 6. 不支持 / 未证实

- 没有“独立 summary 字段/原地更新”官方机制；summary 是 `HumanMessage`，旧 summary 可能被再次摘要。
- `trim_messages` 不保证 AI/Tool 配对；它可能产生模型不接受的历史，官方文档要求调用方自己保证有效性。
- `count_tokens_approximately` 不是精确 tokenizer；不能作为硬上下文上限的唯一依据。
- 官方文档没有承诺同一 thread 的并发摘要 exactly-once/无竞态；LangGraph checkpointer 只提供 thread/superstep 持久化，不提供摘要锁。
- HITL + summarization 的组合没有专门保证；摘要可能改变审批/恢复时模型看到的历史。
- Python 的 `Runnable.with_retry` 默认 3 次尝试；自定义 `summarizer` 不在 retry 包装内（只有 BaseChatModel 分支）。
- JS 与 Python 行为不完全一致：JS 摘要失败会写错误摘要（fail-open），Python 失败会抛异常（fail-closed）；JS prompt 也没有 Python 的四段结构。
- tag 映射未完全解析：记录的是 commit + package version；JS tag 列表的最新 tag 与本次 commit 的 package version 未强行对应。

---

## 7. 关键索引

| 内容 | 位置 |
|---|---|
| `SummarizationMiddleware` 定义/构造 | [summarization.py L263-L475](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L263-L475) |
| `before_model` / `abefore_model`、RemoveAll | [summarization.py L479-L556](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L479-L556) |
| 默认 prompt（SESSION INTENT/SUMMARY/ARTIFACTS/NEXT STEPS） | [summarization.py L55-L110](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L55-L110) |
| trigger/keep/deprecated aliases | [summarization.py L282-L422](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L282-L422) |
| cutoff/AI-Tool 配对 | [summarization.py L740-L910](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L740-L910) |
| summary 生成/overflow retry/trim | [summarization.py L913-L1040](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/summarization.py#L913-L1040) |
| `trim_messages` | [utils.py L1191-L1287](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/core/langchain_core/messages/utils.py#L1191-L1287) |
| `_last_max_tokens` | [utils.py L2149-L2200](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/core/langchain_core/messages/utils.py#L2149-L2200) |
| `count_tokens_approximately` | [utils.py L2307-L2435](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/core/langchain_core/messages/utils.py#L2307-L2435) |
| retry 默认 3 次 | [retry.py L126](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/core/langchain_core/runnables/retry.py#L126)、[`_retry.py`](https://github.com/langchain-ai/langchain/blob/8026ff076cee81e111c2deea4ab9e20d5c254fa7/libs/langchain_v1/langchain/agents/middleware/_retry.py) |
| Checkpoint 定义/put | [checkpoint base L101-L133, L207-L330](https://github.com/langchain-ai/langgraph/blob/bc56b63c56c1138c2e0c27620737eb2cc645306e/libs/checkpoint/langgraph/checkpoint/base/__init__.py#L101-L330) |
| JS summarization | [summarization.ts L280-L980](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L280-L980) |
| JS `createSummary` fail-open | [summarization.ts L906-L980](https://github.com/langchain-ai/langchainjs/blob/f8879c4b43152a82ca5282306b19df1b84b3dd65/libs/langchain/src/agents/middleware/summarization.ts#L906-L980) |
| 官方 short-term memory / context engineering / checkpointers | [Short-term memory](https://docs.langchain.com/oss/python/langchain/short-term-memory)、[Context engineering](https://docs.langchain.com/oss/python/langchain/context-engineering)、[Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers)、[Persistence](https://docs.langchain.com/oss/python/langgraph/persistence) |

---

**核心结论一句话：** LangChain 的 `SummarizationMiddleware` 在 `before_model` 用 `RemoveAll + summary HumanMessage + 保留消息` **持久化改写 canonical messages**，checkpoint 保存的是摘要后的 state（旧全文只在旧 checkpoint）；`trim_messages` 本身是纯函数，可作为 transient 视图或配合 RemoveAll 持久化；AI/Tool 配对由 cutoff 逻辑保护；Python 摘要失败 fail-closed 并重试 3 次，JS 失败会写错误摘要（fail-open）；HITL/并行下摘要会影响恢复上下文，应串行化并避免跨 pending interrupt。

**路径：** `<RUNTIME_LOG_DIR>/context-compaction-research-20261211/langchain-langgraph.md`（本子代理只读、无写入工具，未实际落盘；以上正文即完整内容）。