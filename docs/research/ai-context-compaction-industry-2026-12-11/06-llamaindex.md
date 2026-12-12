# LlamaIndex 官方 Memory 架构调研（ChatMemoryBuffer / ChatSummaryMemoryBuffer / 新 Memory）

## 0. 范围、版本与证据边界

| 项 | 值 |
|---|---|
| 调研对象 | `run-llama/llama_index` 官方源码与 `docs.llamaindex.ai` |
| 源码快照 commit | `abf5e30743f8c2c46fce69c9a935091e10423fb9`（main HEAD，2026-12-02） |
| 最新 release tag | `v0.14.26`（2026-11-13，`llama-index-core 0.14.26`） |
| 关键文件 | `llama-index-core/llama_index/core/memory/*`、`memory_blocks/*`、`storage/chat_store/sql.py`、`storage/chat_store/base_db.py`、`utils.py` |
| 只读声明 | 未修改项目/测试/服务/git，未派 agent；仅下载官方源码到仓外研究目录并读取官方文档 |

> 证据口径：下表“源码”行号均指上述 **commit 快照** 的文件行；docs 页面可能与源码快照存在版本差，凡有差异以源码为准。API Reference 的 `FactExtractionMemoryBlock` 页面显示的是“condense 后无条件替换”的旧片段，而 pin 住的源码已有“空/不可解析不覆盖”的保护，见 §4.2。

来源入口：

- 源码树：<https://github.com/run-llama/llama_index/tree/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory>
- docs Memory 页：<https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/>
- docs Memory 源文件：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/docs/src/content/docs/framework/module_guides/deploying/agents/memory.mdx>
- release v0.14.26：<https://github.com/run-llama/llama_index/releases/tag/v0.14.26>

---

## 1. 总览：两代 Memory

| 代际 | 类型 | 定位 | 默认框架地位 |
|---|---|---|---|
| 旧 | `ChatMemoryBuffer`、`ChatSummaryMemoryBuffer`、`VectorMemory`、`SimpleComposableMemory` | 单一 buffer / 摘要 buffer / 向量 memory / 组合 memory | 源码与 docs 均标注 **Deprecated: Please use `llama_index.core.memory.Memory` instead** |
| 新 | `Memory` + `BaseMemoryBlock` + `StaticMemoryBlock` / `FactExtractionMemoryBlock` / `VectorMemoryBlock` | 短期 FIFO（SQL chat store，ACTIVE/ARCHIVED）+ 长期 Memory Block 瀑布 | docs 称“未来版本将替换默认 `ChatMemoryBuffer`”；当前仍默认使用 `ChatMemoryBuffer` |

证据：

- `ChatMemoryBuffer` 类注释 Deprecated：源码 [chat_memory_buffer.py#L19-L25](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L19-L25)。
- `ChatSummaryMemoryBuffer` Deprecated：源码 [chat_summary_memory_buffer.py#L26-L30](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L26-L30)。
- docs 明确“`ChatMemoryBuffer` is deprecated … future release default will be replaced with `Memory`”：[docs Memory](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/)。
- 新 `Memory` 类注释“FIFO queue + memory blocks + waterfall”：源码 [memory.py#L188-L204](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L188-L204)。

---

## 2. ChatMemoryBuffer（legacy）

### 2.1 数据结构与 token_limit

| 项 | 事实（证据） | 推断/边界 |
|---|---|---|
| 基类 | `BaseChatStoreMemory`：`chat_store` + `chat_store_key`，默认 `SimpleChatStore` / `"chat_history"` | 持久化完全委托 chat store；内存对象只是读/裁视图 |
| 默认上限 | 有 LLM：`int(context_window * 0.75)`；否则 `DEFAULT_TOKEN_LIMIT=3000` | 0.75 是硬编码比例，不区分模型 tokenizer/预留输出 |
| token_limit 校验 | 必须 ≥1，否则 `ValueError` | 构造期失败，不是运行期降级 |
| tokenizer_fn | 默认 `get_tokenizer()`；可注入 `Callable[[str], List]` | 默认 tiktoken `gpt-3.5-turbo` 编码，不是按实际模型解析 |
| `initial_token_count` | `get()` 参数，直接加到 token 计数；`> token_limit` 抛 `ValueError` | 供调用方把 system prompt 等“未出现在 chat_history 的 token”计入预算 |

源码：[chat_memory_buffer.py#L15-L16](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L15-L16)、[#L26-L50](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L26-L50)、[#L53-L82](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L53-L82)、[#L114-L126](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L114-L126)。

### 2.2 `get()` 裁剪算法（含工具消息）

固定流程（源码 [chat_memory_buffer.py#L114-L153](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L114-L153)）：

1. `chat_history = get_all()`（chat store 全量）；
2. `initial_token_count > token_limit` 直接抛错；
3. 从全量开始，`message_count` 递减；
4. 若减一后队首是 `TOOL` 或 `ASSISTANT`，继续递减，直到队首不是 tool/assistant；
5. 重新计算 `token_count = tokenizer(join(content)) + initial_token_count`；
6. 若最终仍超限或 `message_count<=0`，返回**最后一条消息**（让 LLM 自己报错，而不是静默截断/空历史）；
7. 否则返回最后 `message_count` 条。

关键点：

- **保留的是“最近的一段连续窗口”**，不是按 turn 等长裁剪；通过“队首不能是 assistant/tool”来避免孤立的工具响应；
- **一次只减 1 条，但内层会一次跳过连续 assistant/tool 前缀**；不保证任意位置的 assistant/tool 成对，只保证窗口起点不是它们；
- 如果历史全是 assistant/tool，`message_count > 1` 的边界防止负索引死循环；这是 2026-03-10 的修复提交 [`4828b1a`](https://github.com/run-llama/llama_index/commit/4828b1a02e07f1d0a2541d5e838603a718424cf0)（PR #20914）所修问题；
- **`get()` 不写 store**：裁剪只发生在返回视图，全量历史仍保留在 chat_store；下次 get 重新从全量算。

### 2.3 chat_history 写点

- `put(message)` → `chat_store.add_message(key, message)`；`put_messages` 逐条 put；
- `set(messages)` → `chat_store.set_messages`；`reset()` → `chat_store.delete_messages`；
- 这些都继承自 `BaseChatStoreMemory`：源码 [types.py#L82-L153](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/types.py#L82-L153)；
- `ChatMemoryBuffer` 自身只重写 `get/aget/from_defaults/序列化`，不重写 put/set。

### 2.4 同步/异步

- `get()` 同步；`aget()` 显式 `asyncio.to_thread(self.get, ...)`（源码 [#L155-L161](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L155-L161)）；
- `put/set/reset` 的异步版本由 `BaseMemory`/`BaseChatStoreMemory` 提供（`asyncio.to_thread` 或 chat store 原生 async）；
- 注意：`aget` 只是把同步算法丢线程，算法本身没有异步 I/O。

### 2.5 token 估算

```python
msg_str = " ".join(str(m.content) for m in messages)
return len(self.tokenizer_fn(msg_str))
```

源码 [#L163-L168](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L163-L168)。

- 只数 `content` 字符串；**不计** `additional_kwargs`、structured tool calls、tool results、图片/文档块；
- 每条消息之间用空格连接，没有 role 前缀、消息边界 token、模板/工具 schema 开销；
- 默认 tokenizer 是 tiktoken `encoding_for_model("gpt-3.5-turbo")`，见 [utils.py#L153-L182](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/utils.py#L153-L182)。

### 2.6 持久化/恢复

- `to_dict()` 序列化 `chat_store` + `chat_store_key` + `token_limit`；`from_dict()` 兼容旧字段 `chat_history`，并支持 `chat_store` 反序列化：源码 [#L84-L112](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L84-L112)。
- 恢复后 `get()` 重新从全量 chat history 裁剪，**不会丢失原始历史**（除非 chat_store 本身被清理）。
- `tokenizer_fn` 被 `Field(exclude=True)`，不进入序列化；恢复时若缺失会回落到默认 tokenizer（源码 #L28-L31、#L45-L50）。

### 2.7 失败边界

| 边界 | 行为 | 证据 |
|---|---|---|
| `initial_token_count > token_limit` | 抛 `ValueError` | #L120-L121 |
| 单条消息本身超限 | 返回最后一条，让 LLM 报错 | #L147-L151 |
| tokenizer 抛错 | 直接向上传播（无捕获） | #L163-L168 |
| chat_store 读失败 | 向上传播（无捕获） | #L118 |
| 历史全为 assistant/tool | `message_count > 1` 防死循环；最终可能返回最后一条 | #L128-L140、#L150-L153 |

---

## 3. ChatSummaryMemoryBuffer（legacy）

### 3.1 结构与预算

| 项 | 事实（证据） | 推断/边界 |
|---|---|---|
| 基类 | `BaseMemory`，自带 `chat_store` + `chat_store_key`，默认 `SimpleChatStore` | 与 ChatMemoryBuffer 不同，不复用 BaseChatStoreMemory |
| 默认上限 | 有 LLM：`int(context_window * 0.75)`；否则 `DEFAULT_TOKEN_LIMIT=2000` | 与 ChatMemoryBuffer 的 3000 不同 |
| `count_initial_tokens` | 默认 `False`；为 True 时把 `initial_token_count` 计入预算 | 默认忽略 system prompt 的 token |
| `llm` | 用于摘要，`SerializeAsAny[LLM]` | 摘要必须同步调用 `llm.chat` |
| `summarize_prompt` | 默认一句英文 SUMMARY prompt | 可覆盖 |
| `_token_count` | 私有字段，记录当前预算占用 | `get_token_count()` 返回它 |

源码：[chat_summary_memory_buffer.py#L18-L58](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L18-L58)、[#L84-L125](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L84-L125)。

### 3.2 `get()`：摘要生成与 **全量历史是否保留**

源码 [chat_summary_memory_buffer.py#L167-L199](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L167-L199)：

1. `chat_history = get_all()`；
2. 若 `count_initial_tokens`，把 `initial_token_count` 设为 `_token_count`；
3. `_split_messages_summary_or_full_text` 从**最新往回**装入 full-text，直到再加一条就超 `token_limit`；剩余旧消息进入 `to_be_summarized`；
4. 若 `llm is None` 或没有待摘要消息：`updated_history = full_text`（旧消息**直接丢弃**）；
5. 否则：`updated_history = [summarize(to_be_summarized), *full_text]`；
6. **`reset()` 删除 store 中原有的全部消息**；
7. `_token_count=0`；
8. `set(updated_history)` 把“摘要 SYSTEM + 最近 full-text”写回同一个 chat_store_key；
9. 返回 `updated_history`。

因此：

- **全量原始历史不保留在 `ChatSummaryMemoryBuffer` 内**；`get_all()` 之后返回的是摘要 + 最近窗口，旧原文已被 reset/set 覆盖；
- 摘要结果是一条 `MessageRole.SYSTEM` 消息，放在最前；
- 每次 `get()` 都可能再次摘要（把当前 full-text 之外的旧消息再压缩）；摘要会迭代，而不是追加多份摘要；
- **`get()` 是破坏性读**：读操作会改写底层 chat store，这与 ChatMemoryBuffer 的“只读裁剪”有本质差异。

### 3.3 摘要生成细节

源码 [#L234-L295](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L234-L295)：

- `_split_messages_summary_or_full_text` 用 `get_token_count()`（含 initial，如果启用）作起点，从尾部逐条累加到 `token_limit`；剩余为待摘要；
- `_handle_assistant_and_tool_messages` 把 full-text 队首的 `ASSISTANT`/`TOOL` 移到待摘要，保证 full-text 第一条不是 assistant/tool（[#L323-L341](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L323-L341)）；
- `_summarize_oldest_chat_history` 构造两条消息：SYSTEM=`summarize_prompt`，USER=`_get_prompt_to_summarize(待摘要)`；调用 `self.llm.chat(...)`；返回 SYSTEM=`r.message.content`；
- 唯一例外：待摘要只有一条 SYSTEM 时，直接返回该 SYSTEM，不再调用 LLM（[#L271-L276](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L271-L276)）。

摘要 prompt 的 transcript 拼接（[#L297-L321](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L297-L321)）：

- 只处理 `content` 是 `str` 的消息；非字符串 content 直接 `continue`（多模态块被跳过）；
- 若 content 为空，则从 `additional_kwargs["tool_calls"]` 生成 `Calling a function: {call}` 文本；
- 结果是一个扁平文本 transcript，**工具调用/结果的结构化配对被文本化**。

### 3.4 同步/异步

- `get()` 同步；摘要用同步 `self.llm.chat`；
- `aput()` 是显式 async（`chat_store.async_add_message`）；
- 没有重写 `aget()`，因此继承 `BaseMemory.aget()`：`asyncio.to_thread(self.get)`，摘要仍在工作线程里同步执行（[types.py#L34-L39](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/types.py#L34-L39)）；
- `set/reset` 只有同步实现，异步版本由 BaseMemory 的 `aset/areset` 包线程。

### 3.5 token 估算

与 ChatMemoryBuffer 相同：`" ".join(str(m.content))` 后 tokenizer 计数（[#L226-L232](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L226-L232)）。同样不计 tool calls、additional kwargs、多模态块。

补充：`get_token_count()` 返回 `_token_count`，而成功 `get()` 末尾会把 `_token_count` 清零（[#L195-L197](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L195-L197)、[#L222-L224](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L222-L224)）。因此 `get()` 之后 `get_token_count()` 返回 0，它不是“当前历史 token 数”的稳定查询口，而是 split 过程中的内部计数器。

### 3.6 持久化/恢复

- `to_dict/from_dict` 序列化 `chat_store`；`from_dict` 兼容旧 `chat_history`；**`llm` 会被 pop 掉，必须由调用方通过 kwargs 重新注入**（源码 [#L146-L165](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L146-L165)）。
- 持久化的状态是“摘要 + 最近 full-text”，不是原始全量；恢复后继续 get 会基于该状态再摘要。
- 如果摘要 LLM 在恢复后不可用，`get()` 会抛异常（llm 不为 None 但调用失败）或直接丢旧消息（llm 为 None）。

### 3.7 失败边界

| 边界 | 行为 | 证据 |
|---|---|---|
| `count_initial_tokens=True` 且 initial > limit | 抛 `ValueError` | #L176-L179 |
| `llm is None` 且有待摘要消息 | **静默丢弃**旧消息，只保留 full-text | #L186-L188 |
| `llm.chat` 抛异常 | 向上传播；`reset/set` 尚未执行，store 保留原历史 | #L186-L197 |
| 摘要返回空/None | 生成 SYSTEM 消息 content 为 None/空；无校验 | #L291-L295 |
| 摘要成功后 `set` 失败 | `reset` 已删原历史，可能留下空/部分状态；无事务 | #L195-L197 |
| 摘要过程中 `_token_count` 已累加、随后异常 | `_token_count` 可能保留旧值；下一次 get 若 `count_initial_tokens=False` 会带脏计数 | 推断：`_split` 修改 `_token_count`（#L245-L253），`get` 只在成功路径清零（#L196） |

> 说明：上表最后一行是**推断**（源码未显式重置异常路径），不是官方文档承诺。

---

## 4. 新 Memory 架构

### 4.1 `Memory` 的短期/长期分层

`Memory` 由三部分组成（源码 [memory.py#L188-L260](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L188-L260)）：

1. **短期 FIFO**：`AsyncDBChatStore`（默认 `SQLAlchemyChatStore`，表 `llama_index_memory`），消息有 `ACTIVE` / `ARCHIVED` 状态；
2. **长期 Memory Blocks**：`List[BaseMemoryBlock]`，按 `priority` 排序参与读取与裁剪；
3. **预算参数**：
   - `token_limit` 默认 **30000**（短期 + 长期总量）；
   - `chat_history_token_ratio` 默认 **0.7**（短期历史最多占 70%）；
   - `token_flush_size` 默认 **3000**（= 30000 的 10%）；
   - `insert_method` 默认 `SYSTEM`（长期块注入 system 或最新 user）；
   - 多模态估算：image/audio/video=256，document=2048。

docs 对应说明：[Memory docs · Short-Term Memory](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/)；API 参数表：[Memory API Reference](https://docs.llamaindex.ai/en/stable/api_reference/memory/memory/)。

### 4.2 写入路径：`put` → FIFO → 瀑布到 blocks

源码 [#L811-L829](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L811-L829)、[#L672-L809](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L672-L809)：

1. `aput(message)`：`sql_store.add_message(session_id, message, ACTIVE)`；
2. 立即 `_manage_queue()`；
3. `_manage_queue` 读取所有 ACTIVE 消息，计算 token；
4. 短期预算 `token_limit * chat_history_token_ratio`（默认 30000*0.7=21000）；
5. 超预算时从最旧开始，按 `token_flush_size` 批量取出；
6. 保持完整对话轮：剩余队列第一条必须是 `user`；必要时把“最近一轮 user + assistant/tool”放回；
7. `sql_store.archive_oldest_messages(session_id, n=len(messages_to_flush))`：把最旧 ACTIVE 标成 **ARCHIVED**（不是删除）；
8. `asyncio.gather([block.aput(messages_to_flush, from_short_term_memory=True, session_id=...)])`：把已归档批次瀑布给每个 block；
9. 重算剩余 token；若没有可 flush 的消息则 break（即使仍超限）。

要点：

- **“归档”不是删除**：原始消息仍在 SQL 表里，只是 `status=archived`；`aget_all(status=None)` 可取全量；
- **先 archive，再 block.aput**：两者不在一个事务里；blocks 失败时，active 队列已收缩；
- `BaseMemoryBlock.aput` 在 `from_short_term_memory=True` 且 `accept_short_term_memory=False` 时直接 return（[memory.py#L151-L165](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L151-L165)）；
- 对注入的 messages 会写入 `additional_kwargs["session_id"]`（同段代码），这是**对消息对象的副作用**。

### 4.3 读取路径：`get` → blocks → 合并 → 注入

源码 [#L624-L670](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L624-L670)：

1. 读 ACTIVE 短期历史；
2. 估算历史 token；
3. 按 `priority` 从高到低调用每个 block 的 `aget`（`_get_memory_blocks_content`，[#L446-L479](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L446-L479)）；
4. 估算 blocks token；
5. 若 blocks + history > `token_limit`，按 `priority` 从低到高调用 `atruncate`；`priority=0` 的 block 不裁剪；仍超限则整块移除（[#L481-L544](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L481-L544)）；
6. 将 block 内容格式化为 `<memory><block_name>...</block_name></memory>` 模板；返回 `List[ChatMessage]` 的 block 会作为消息直接前置（`_format_memory_blocks`，[#L546-L572](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L546-L572)）；
7. 按 `insert_method` 注入：`SYSTEM` 时更新已有 system blocks 或新建 system；`USER` 时更新最新 user blocks 或追加 user（[#L574-L622](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L574-L622)）。

边界/推断：

- `priority=0` 的 block 永不裁剪，因此 **总 token 可能超过 `token_limit`**（源码明确 skip priority 0）；这是设计选择，不是 bug，但调用方要接受；
- `List[ChatMessage]` 类型的 block 返回会被直接前置，理论上可产生“assistant 在 system 前”的顺序；默认三个 block 都不返回 ChatMessage，只有自定义 block 会触发（推断）；
- **`aget` 不会重新裁剪短期历史**：它只读 ACTIVE、估算、裁剪 blocks；`_manage_queue` 只在 `aput/aput_messages` 里调用。`from_defaults(chat_history)` 和 `aset` 直接 `set_messages`，也绕过队列管理（[#L289-L341](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L289-L341)、[#L831-L835](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L831-L835)）。若初始/set 历史超过 `chat_history_token_ratio` 预算，`get` 不会裁剪历史，只会尝试裁剪 blocks，可能超过 `token_limit`（推断，源码路径明确）；
- `_estimate_token_count` 对 `ToolCallBlock`/`CachePoint` 不计 token（见 §6.3），工具调用密集场景会低估。

### 4.4 `BaseMemoryBlock` 契约

源码 [memory.py#L103-L186](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L103-L186)：

- 字段：`name`（唯一）、`description`、`priority`（0=永不裁剪，1+=裁剪顺序）、`accept_short_term_memory`（是否接收短期淘汰消息）；
- 必须实现 async `_aget` / `_aput`；可选 `atruncate`（默认返回 None = 整块删除）；
- `aget` 返回 `str | List[ContentBlock] | List[ChatMessage]`；`aput` 默认加 session_id 并可按 `accept_short_term_memory` 拒绝；
- **没有同步 block API**；同步 `Memory` 通过 `asyncio_run` 包整个异步链（[#L849-L872](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L849-L872)）。

### 4.5 三种内置 block

#### StaticMemoryBlock

- 固定 `static_content`（str 或 `List[ContentBlock]`），`_aget` 原样返回，`_aput` no-op；
- 默认 `name="StaticContent"`；继承 `priority` 默认 0 ⇒ 永不裁剪；
- 适合 system 人设、固定规则、用户画像等；
- 源码 [memory_blocks/static.py#L8-L39](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/static.py#L8-L39)。

#### FactExtractionMemoryBlock

- `facts: List[str]`，`max_facts` 默认 50；
- `_aput`：把“现有 facts + 新消息”交给 `llm.achat`，解析 `<fact>` XML；新 fact 按**精确字符串**去重后 append；
- 超过 `max_facts` 时再用 LLM condense；**只有解析出非空 facts 才整表替换**，空/不可解析响应不会清空旧 facts（源码保护，[fact.py#L149-L166](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/fact.py#L149-L166)）；
- `_aget` 输出 `<fact>...</fact>` 文本；
- 事实抽取是 LLM 调用，失败会抛异常并中断 waterfall；facts 本身是内存字段，若进程重启且未外部持久化，会丢失（推断，源码无持久化）。
- 源码 [memory_blocks/fact.py#L67-L182](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/fact.py#L67-L182)。

#### VectorMemoryBlock

- 每个 flushed batch 作为一个 `TextNode` 写入 vector store；节点 metadata 带 `session_id`；
- `_aget` 用最近 `retrieval_context_window` 条消息（默认 5，若历史不足则全部）拼 query，embedding 后 top_k（默认 2）检索；可加 `node_postprocessors`；
- 只拼接 `TextBlock` 文本；非文本块/工具调用参数不会进入 query 文本（推断：`_get_text_from_messages` 只处理 TextBlock，[vector.py#L89-L98](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/vector.py#L89-L98)）；
- `_aput` 把每条消息文本包成 `<message role='...'>`，并追加 `additional_kwargs`；会 `pop("session_id")`（副作用）；整批一个 node，`async_add`；
- 源码 [memory_blocks/vector.py#L29-L201](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/vector.py#L29-L201)。

### 4.6 旧 `VectorMemory` / `SimpleComposableMemory`

- `VectorMemory`（Deprecated）：`get(input)` 从 vector index 检索相似消息；`get_all()` **直接 raise ValueError**；`put` 按 user message 分批，每次 `delete_nodes` + `insert_nodes`（非原子）；`set` 先 reset 再逐条 put；无顺序保证；
  源码 [vector_memory.py#L48-L204](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/vector_memory.py#L48-L204)。
- `SimpleComposableMemory`（Deprecated）：primary memory + secondary sources；secondary 结果格式化成文本插入 system；`put` 同时写 primary 和 secondary；`set` 对 secondary 用 `put_messages` 而非 `set`；`get_all` 只返回 primary；
  源码 [simple_composable_memory.py#L14-L163](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/simple_composable_memory.py#L14-L163)。

---

## 5. 同步/异步对照

| 类型 | 读 | 写 | 摘要/块处理线程 |
|---|---|---|---|
| `ChatMemoryBuffer` | `get` 同步；`aget` = `to_thread(get)` | `put` 同步；`aput` 走 chat store async 或 BaseMemory 包线程 | 无 |
| `ChatSummaryMemoryBuffer` | `get` 同步，摘要同步 `llm.chat`；`aget` 继承 BaseMemory → `to_thread(get)` | `aput` 显式 async；`put` 同步 | 摘要运行在调用线程/工作线程，不在独立后台 |
| `Memory` | `aget` 原生 async；`get` = `asyncio_run(aget)` | `aput` 原生 async；`put` = `asyncio_run(aput)` | 所有 block `_aget/_aput` 都是 async；`_manage_queue` 在 `aput` 内 await |
| `VectorMemory` | `get` 同步；async 由 BaseMemory 包线程 | `put` 同步；async 包线程 | 无 |

结论：**新 Memory 是 async-first**；旧 ChatSummary 的摘要发生在 `get()` 内，是“读时压缩”，不是后台任务。

---

## 6. 工具消息、token 估算与失败边界（横向）

### 6.1 工具消息

| 类型 | 工具消息处理 | 风险/边界 |
|---|---|---|
| ChatMemoryBuffer | 裁剪时若队首是 TOOL/ASSISTANT 继续向前删，避免窗口以 assistant/tool 开头；注释要求 tool 与 assistant 成对 | 只保证“起点不是 tool/assistant”，不验证任意位置的 tool 是否有前置 assistant；全 tool 历史靠边界防死循环 |
| ChatSummaryMemoryBuffer | full-text 队首的 assistant/tool 移到摘要；摘要 prompt 对空 content 的 tool_calls 生成 `Calling a function: ...`；非 str content 跳过 | 摘要把结构化工具调用/结果压成文本，**丢失配对结构**；多模态/工具参数可能被跳过 |
| Memory._manage_queue | 保持完整轮：剩余队列第一条必须是 user；必要时把 user→assistant→tool→assistant 整轮放回 | 只按 `role=="user"` 判断，依赖调用方正确设置 role；工具调用 token 不计入 `_estimate_token_count`（见 6.3） |
| VectorMemoryBlock | 只把 TextBlock 文本写入/查询；工具调用块不是 TextBlock | 工具调用参数可能不进向量记忆，除非在 additional_kwargs 里 |

证据：ChatMemoryBuffer #L128-L140；ChatSummary #L297-L341；Memory #L672-L809；VectorMemoryBlock #L89-L98、#L170-L201。

### 6.2 默认 tokenizer

`get_tokenizer(model_name="gpt-3.5-turbo")` 用 tiktoken `encoding_for_model(model_name)`，缓存全局 tokenizer；`allowed_special="all"`。源码 [utils.py#L153-L182](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/utils.py#L153-L182)。

推断/边界：

- 默认按 GPT-3.5 编码估算，不是按实际部署模型（DeepSeek/Qwen 等）的 tokenizer；
- 可注入 `tokenizer_fn` 修正；但旧类只数 content，新类只数文本块 + 固定多模态估算；
- 模板/工具 schema/role 边界 token 未统一计入。

### 6.3 新 Memory 的 `_estimate_token_count`

源码 [memory.py#L343-L444](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L343-L444)：

- `ChatMessage`：`additional_kwargs` token 化；遍历 `blocks`，**排除 `CachePoint` 和 `ToolCallBlock`**；TextBlock 按 tokenizer；Image/Video/Audio=固定 256；Document=2048；
- `List[ChatMessage]`：把所有消息的 blocks 合并后同样处理，并累加每个消息的 additional_kwargs；
- `str`：按 TextBlock；
- 其他类型抛 `ValueError`。

关键边界：**工具调用块（ToolCallBlock）被排除在 token 估算外**；工具调用密集时预算会低估，可能超过真实模型上下文。这是源码事实，不是推断。

补充：类型提示允许 `CitableBlock/CitationBlock/ThinkingBlock`，但实际 token 循环只处理 Text/Image/Video/Audio/Document，thinking/citation 没有计数分支（源码 [#L343-L444](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L343-L444)）；因此 reasoning/thinking token 也可能被低估（推断）。

### 6.4 持久化/恢复

| 类型 | 存储 | 全量历史 | 恢复注意 |
|---|---|---|---|
| ChatMemoryBuffer | `chat_store` + key，默认 `SimpleChatStore` | 保留（get 只读裁剪） | `to_dict/from_dict`；兼容旧 `chat_history`；tokenizer 不序列化 |
| ChatSummaryMemoryBuffer | 同一 `chat_store`，但 get 会 reset/set | **不保留**（摘要+最近窗口覆盖） | `from_dict` 会 pop `llm`，必须重新注入；摘要状态随 chat_store 持久化 |
| Memory | 默认 `SQLAlchemyChatStore`，`sqlite+aiosqlite:///:memory:`；可换 DB URI/engine/自定义 `AsyncDBChatStore` | SQL 表保留 ACTIVE+ARCHIVED；`aget` 只读 ACTIVE，`aget_all(status=None)` 全量 | `session_id` 为键；默认内存 SQLite 进程重启即丢；docs 明确 Memory 除默认外不可序列化，长期 blocks 需自行持久化 |
| VectorMemory | vector index | 不保留顺序；`get_all` raise | 依赖 vector store；delete+insert 非原子 |

证据：

- Memory 默认 store 字段：[memory.py#L250-L260](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L250-L260)；`from_defaults` 可传 `async_database_uri/async_engine/chat_store`：[#L289-L341](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L289-L341)。
- SQL 默认 URI/表：[sql.py#L31-L35](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/sql.py#L31-L35)、[#L49-L75](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/sql.py#L49-L75)。
- ACTIVE/ARCHIVED 语义：[base_db.py#L9-L16](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/base_db.py#L9-L16)；`archive_oldest_messages` 更新 status：[sql.py#L372-L405](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/sql.py#L372-L405)。
- docs “默认 in-memory SQLite / 可换 remote DB / Memory 不可序列化”：[Memory docs · Remote Memory / Memory vs Workflow Context](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/)。

### 6.5 失败边界汇总

| 类型 | 失败点 | 行为 | 证据 |
|---|---|---|---|
| ChatMemoryBuffer | initial > limit | raise | #L120-L121 |
| ChatMemoryBuffer | 单条超限 | 返回最后一条（显式让 LLM 报错） | #L147-L151 |
| ChatMemoryBuffer | tokenizer/store 异常 | 向上传播 | #L118、#L163-L168 |
| ChatSummary | llm=None | 静默丢旧消息 | #L186-L188 |
| ChatSummary | 摘要 LLM 异常 | 向上传播；store 尚未 reset | #L186-L197 |
| ChatSummary | 摘要成功后 set 失败 | 原历史已 reset；无事务回滚 | #L195-L197 |
| ChatSummary | 摘要异常后 `_token_count` | 可能残留脏计数 | 推断 #L245-L253 vs #L196 |
| Memory | block `aget` 异常 | 向上传播（无 fallback） | #L637、#L446-L479 |
| Memory | archive 后 block `aput` 异常 | 消息已 ARCHIVED，active 队列已收缩；gather 部分失败无回滚 | #L783-L797 |
| Memory | priority=0 block 过大 | 不裁剪，总 token 可超 `token_limit` | #L481-L544 |
| Memory | 无可 flush 消息仍超限 | break，保留超限队列 | #L807-L809 |
| Memory | 默认内存 SQLite | 重启丢失 | sql.py #L31；docs |
| VectorMemory | `get_all` | 恒 raise ValueError | vector_memory.py #L153-L160 |
| VectorMemory | put delete+insert | 非原子，insert 失败可能丢上一批 | vector_memory.py #L166-L193（推断） |

---

## 7. 证据 / 推断分栏

| 结论 | 证据（源码/文档） | 推断/边界 |
|---|---|---|
| ChatMemoryBuffer 只读裁剪，全量历史保留 | [source #L114-L161](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L114-L161)；[types.py #L109-L120](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/types.py#L109-L120) | 恢复后重新裁剪；不保留摘要 |
| ChatSummary 的 get 会改写 store，旧原文不保留 | [source #L167-L203](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L167-L203) | 摘要+最近 full-text 成为新状态；原始 transcript 需另存 |
| ChatSummary 摘要同步调用 LLM | [source #L262-L295](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L262-L295)；[types.py #L34-L39](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/types.py#L34-L39) | `aget` 只是包线程，不是后台任务 |
| 新 Memory 短期 FIFO + 长期 blocks | [memory.py #L188-L260](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L188-L260)；[docs](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/) | — |
| 新 Memory 归档不删除，保留 ARCHIVED 全量 | [sql.py #L372-L405](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/sql.py#L372-L405)；[base_db.py #L9-L16](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/base_db.py#L9-L16) | `aget_all(status=None)` 可读全量 |
| 新 Memory 默认 in-memory SQLite | [sql.py #L31](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/sql.py#L31)；[docs Remote Memory](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/) | 生产必须显式 DB/engine/chat_store |
| 新 Memory 估算排除 ToolCallBlock | [memory.py #L343-L444](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L343-L444) | 工具密集会低估 |
| 旧类 token 只数 content | [chat_memory_buffer.py #L163-L168](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py#L163-L168)；[chat_summary #L226-L232](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py#L226-L232) | 工具/多模态不计 |
| Static/Fact/Vector 三种 block | [static.py #L8-L39](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/static.py#L8-L39)；[fact.py #L67-L182](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/fact.py#L67-L182)；[vector.py #L29-L201](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/vector.py#L29-L201) | Fact 的 facts 为内存字段，重启需外部持久化 |
| priority=0 永不裁剪 | [memory.py #L481-L544](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py#L481-L544)；[docs Priority](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/) | 总 token 可能超过上限 |
| Fact condense 空结果不覆盖 | [fact.py #L149-L166](https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/fact.py#L149-L166) | API Reference 旧片段显示无条件替换，已与源码不一致 |
| ChatMemoryBuffer 全 tool 历史死循环修复 | [commit 4828b1a](https://github.com/run-llama/llama_index/commit/4828b1a02e07f1d0a2541d5e838603a718424cf0) | 修复为 `message_count > 1` 边界 |
| docs 明确旧类 deprecated / 新 Memory 默认替换计划 | [docs Memory](https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/) | 当前框架默认仍是 ChatMemoryBuffer |

---

## 8. 对本项目（Java / Spring AI 权威恢复）的可借鉴点

> 以下为**建议/推断**，不是 LlamaIndex 官方承诺。

1. **短期/长期显式分层，而不是单一裁窗**
   - LlamaIndex 新 `Memory` 把“短期 FIFO（比例 0.7）+ 长期 blocks（剩余预算）”分开，并用 `priority` 决定裁剪顺序。
   - 本项目已有 `MemoryWindow` 的 turn 级裁剪；可借鉴“固定 system/关键块 priority=0、其余按优先级裁剪”的显式预算模型，避免所有消息同权被裁。

2. **保留全量原始历史，摘要只做派生**
   - ChatSummary 的 `get()` 是破坏性：摘要+最近窗口覆盖原历史；新 Memory 用 ACTIVE/ARCHIVED 状态保留全量。
   - 本项目已有 transcript/snapshot 与 outbox；建议继续把“原始 transcript”作为权威事实，摘要/长期块只做派生视图，绝不因压缩删除原始记录。

3. **压缩边界按完整 turn 与工具配对**
   - ChatMemoryBuffer 只保证窗口起点不是 assistant/tool；新 Memory 的 `_manage_queue` 保持“user 开头 + 完整轮 + 工具调用链”。
   - 本项目应沿用/强化“不在 tool_call 与 tool_result 之间切断”的规则；LlamaIndex 的摘要会把工具调用文本化，不能作为结构化配对的替代。

4. **token 估算必须覆盖工具与多模态**
   - 旧类只数 `content`；新 Memory 把 `ToolCallBlock` 排除在外；两者都会低估工具密集上下文。
   - 本项目应使用实际模型 tokenizer，并把 tool schema、tool_calls、tool results、图片/文档等计入预算；不要用字符数或单一 content 估算。

5. **长期块写入失败不能丢短期消息**
   - 新 Memory 先 `archive_oldest_messages` 再 `block.aput`，两者不在一个事务；block 失败时 active 已收缩。这是可借鉴的**反例**。
   - 本项目应让压缩/长期写入幂等，并以 outbox/claim/fence 保证“写入成功后才推进删除/归档”；失败保留原窗口与可重入状态。

6. **摘要/事实抽取的 LLM 失败必须可观测、可重试**
   - ChatSummary 摘要异常向上传播；llm=None 时静默丢旧消息；摘要成功后 set 失败无回滚。
   - 本项目应把摘要失败记为显式失败/降级状态，保留原始历史与重试入口，不把“摘要未完成”包装成成功。

7. **持久化默认值不能是进程内内存**
   - 新 Memory 默认 `sqlite+aiosqlite:///:memory:`，生产必须显式 DB/engine/chat_store；Memory 对象默认之外不可序列化。
   - 本项目已使用 Redis/权威快照；可借鉴“session_id + ACTIVE/ARCHIVED + 外部存储”的恢复模型，但必须显式 TTL、跨实例一致性和恢复幂等。

8. **摘要版本与 coveredSeq 绑定**
   - LlamaIndex 没有把摘要与“已覆盖消息序号/版本”绑定，ChatSummary 只保留摘要+最近窗口。
   - 本项目可把摘要版本、覆盖到的 transcript/seq、快照版本绑定，避免重复摘要、重复计数或恢复后摘要与增量错位。

9. **异步压缩不要在请求读路径里同步做**
   - ChatSummary 在 `get()` 内同步调用 LLM；新 Memory 的 block 也是 async，但 `_manage_queue` 在 `aput` 内 await。
   - 本项目已有异步驱动/终态链路；建议摘要/事实抽取走有界执行器、可取消、幂等，读路径只读取已提交结果。

10. **优先级 0 的固定块要有明确预算**
    - LlamaIndex 设计 `priority=0` 永不裁剪；若 static 块很大，总量可超 `token_limit`。
    - 本项目若引入“固定 system/规则块”，应在预算中预留硬上限，或对超限显式失败/告警，而不是静默超限。

---

## 9. 核心结论（一句话版）

- **ChatMemoryBuffer** 是“只读裁剪视图”：按 0.75 上下文窗口或 3000 上限，从全量 chat_history 尾部保留窗口；token 只数 content；裁剪避免窗口以 assistant/tool 开头；全量历史仍留在 chat_store。
- **ChatSummaryMemoryBuffer** 是“读时破坏性摘要”：把放不下的旧消息用同步 LLM 摘要成一条 SYSTEM，然后 reset/set 覆盖原历史；**原始全量历史不再保留**；摘要失败/无 LLM 时有静默丢旧消息或异常边界。
- **新 Memory** 是“短期 FIFO + 长期 blocks 瀑布”：短期 70% 预算、超限按 flush size 归档（ARCHIVED 不删除）并瀑布给 blocks；长期 blocks 按 priority 读取/裁剪，Static/Fact/Vector 三种内置；async-first，默认内存 SQLite，生产需显式持久化。
- 三者共同短板：**token 估算不覆盖结构化工具调用/多模态**；**长期写入与短期归档缺少事务/幂等**；**摘要类 memory 会破坏原始历史**。本项目应保留权威原始历史、显式预算与工具配对，并用 outbox/版本/coveredSeq 保证压缩与恢复的一致性。

---

## 10. 参考 URL 汇总

源码（pin commit `abf5e307…`）：

- ChatMemoryBuffer：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_memory_buffer.py>
- ChatSummaryMemoryBuffer：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/chat_summary_memory_buffer.py>
- 新 Memory / BaseMemoryBlock：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory.py>
- BaseMemory / BaseChatStoreMemory：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/types.py>
- StaticMemoryBlock：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/static.py>
- FactExtractionMemoryBlock：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/fact.py>
- VectorMemoryBlock：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/memory_blocks/vector.py>
- 旧 VectorMemory：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/vector_memory.py>
- SimpleComposableMemory：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/memory/simple_composable_memory.py>
- SQL chat store：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/sql.py>
- MessageStatus / AsyncDBChatStore：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/storage/chat_store/base_db.py>
- 默认 tokenizer：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/llama-index-core/llama_index/core/utils.py>
- 全 tool 历史死循环修复提交：<https://github.com/run-llama/llama_index/commit/4828b1a02e07f1d0a2541d5e838603a718424cf0>

官方文档：

- Memory 指南：<https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/>
- Memory 指南源文件：<https://github.com/run-llama/llama_index/blob/abf5e30743f8c2c46fce69c9a935091e10423fb9/docs/src/content/docs/framework/module_guides/deploying/agents/memory.mdx>
- ChatMemoryBuffer API：<https://docs.llamaindex.ai/en/stable/api_reference/memory/chat_memory_buffer/>
- Memory API：<https://docs.llamaindex.ai/en/stable/api_reference/memory/memory/>
- release v0.14.26：<https://github.com/run-llama/llama_index/releases/tag/v0.14.26>
