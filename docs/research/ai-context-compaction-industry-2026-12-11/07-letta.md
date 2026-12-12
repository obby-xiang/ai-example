# Letta（MemGPT）分层记忆与上下文压缩调研

## 0. 一页结论

**一句话：Letta 的“上下文压缩”只发生在 in-context 消息这一层——把窗口头部的一段消息换成一条 summary 消息，并把 in-context 指针改指向“summary + 尾部保留消息”；原始消息仍在消息表/转录里，可被 `conversation_search` 重新检索，所以“摘要”替换的是窗口视图，不是历史。**

分层边界必须先说清，否则很容易把三种东西混为一谈：

| 层 | 位置 | 是否进上下文 | 何时写入 | 与“压缩”的关系 |
|---|---|---|---|---|
| 上下文窗口（messages） | 模型请求的 messages 数组 | 是 | 每轮追加 | **压缩发生在这里** |
| core memory（memory blocks / MemFS 根文件） | 编译进 system prompt | 是 | agent 调 memory 工具、或编辑并 commit MemFS | 压缩会重编译 system prompt，但不是压缩对象 |
| archival memory（passages + 向量） | 外部 passage 表 | 否，工具检索 | agent 调 `archival_memory_insert` | **检索，不是压缩**；最新版默认工具集已把它标记 deprecated |
| recall / conversation search | `messages` 表 | 否，工具检索 | 每条消息落库即存在 | **检索，不是压缩**；也是压缩后“找回原文”的通道 |

三条最值得记住的工程结论：

1. **触发靠“真实 usage + 预留”，不靠拍脑袋的消息条数**。现行 `letta-code` 用上一次成功响应的 `usage.totalTokens` 加尾部估算，阈值是 `contextWindow - min(16384, 20% * contextWindow)`；V1 服务端用 `usage.total_tokens > 0.9 * context_window`（0.16.8 代码），并在 step 结束后再查一次。
2. **切点必须落在 assistant（或带 tool_calls 的 approval）上，且要等工具结果落地**。两条实现都显式做了这件事，避免把 tool_call / tool_result 拆散；窗口最后一条是待审批请求时禁止在其后切。
3. **失败是分级降级，不是一把梭**。摘要调用本身有“裁剪工具返回 → 中段截断 transcript → 报错”的三级回退；压缩后仍超阈值会从 sliding 退到 all；仍超且 system prompt 就超窗口才抛 `SystemPromptTokenExceededError`；本地实现还有“压不动就丢最旧消息并留 warning”的兜底。

> 版本提醒：`github.com/letta-ai/letta` 的 `main` 现在**只有一个 README 等 10 个文件**，README 明确说源码已迁到 [`letta-ai/letta-code`](https://github.com/letta-ai/letta-code)，V1 Python server 在 `archive` 分支。任何仍按“letta 主仓 main 有 `letta/agent.py`”做的分析都会落空，详见 §1。

---

## 1. 版本基线与仓库现状

| 项 | 值 |
|---|---|
| 现行 harness 仓库 | `letta-ai/letta-code`，`main` @ `c00e3e6a51b7b095419c31a1104a972bfbcd8695` |
| V1 Python server 仓库 | `letta-ai/letta`，`archive` @ `56ba9c25552605eec89de8ed3dc6394b625c1993` |
| 最新 GitHub release（主仓） | tag `0.16.8`，commit `1131535716e8a31c9a437f8695e25ac98f203a24`，2026-05-14 |
| 主仓 `main` | `8816d3a8516893bfdc0fa14bfb1235226012e295`，仅剩 README/AGENTS/AI_POLICY 等 |
| 本地只读快照 | `<LOCAL_CLONE_DIR>/letta-0168`（`git clone --depth 1 --branch 0.16.8`，33MB）、`<LOCAL_CLONE_DIR>/lc`（letta-code 关键文件）、`<LOCAL_CLONE_DIR>/letta-v1`（archive 关键文件） |
| 只读声明 | 未修改项目/测试/服务/git，未派 agent；只读官方源码与 docs，所有下载都在 D 盘仓外目录 |

主仓 README 的原文：

> “Letta (f.k.a. MemGPT) is actively developed. The current source code lives in `letta-ai/letta-code` … The `archive` branch contains the retired Letta V1 API server.”

来源：

- 主仓根目录文件清单（10 项）：<https://github.com/letta-ai/letta/tree/main>
- README：<https://github.com/letta-ai/letta/blob/main/README.md>
- 现行源码：<https://github.com/letta-ai/letta-code/tree/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src>
- 0.16.8 tag：<https://github.com/letta-ai/letta/releases/tag/0.16.8>

**一个必须记录的证据瑕疵**：`archive` 分支 tip 的 `letta/agent.py` 仍 `from letta.llm_api.helpers import calculate_summarizer_cutoff`，但该分支的 `letta/llm_api/helpers.py` 里**已经没有这个函数**（本地 `grep` 零命中）。说明 `archive` 是一个“已退役、不再保证可构建”的分支。因此本报告的 V1 行为一律以 **tag 0.16.8** 为准，`archive` 只用于看更晚但未发布的 v1 agent 变体。

---

## 2. 分层记忆模型

### 2.1 官方给出的四个抽象

docs 的 context hierarchy 页把“往上下文里放什么”分成四档，并给了推荐上限：

| | 访问方式 | 在上下文中 | 工具 | 单条/单块上限 | 数量上限 |
|---|---|---|---|---|---|
| Memory Blocks（core memory） | 可编辑（可只读） | **是，常驻** | `memory_rethink` / `memory_replace` / `memory_insert` 及自定义 | 推荐 < 50k 字符 | 推荐 < 20 块/agent |
| Files（MemFS） | 只读 | 部分（可 open/close） | `open` / `close` / `semantic_search` / `grep` | 5MB | 推荐 < 100 文件/agent |
| Archival Memory | 读写 | **否** | `archival_memory_insert` / `archival_memory_search` | 推荐 300 tokens/条 | 无限 |
| External RAG | 读写 | 否 | 自定义工具 / MCP | 无限 | 无限 |

来源：[Context hierarchy](https://docs.letta.com/v1-sdk/memory/context-hierarchy/)。

这张表本身就是 Letta 的取舍声明：**“重要且总要用”放块里常驻，“量大且按需”放文件/归档/外部库**。

### 2.2 core memory：就是 system prompt 里的一段 XML

docs 直接展示模型看到的样子：

```xml
<memory_blocks>
<persona>
<description>...</description>
<metadata>
- chars_current=128
- chars_limit=5000
</metadata>
<value>I am a helpful assistant named Sam...</value>
</persona>
<human>...</human>
</memory_blocks>
```

来源：[Memory blocks](https://docs.letta.com/v1-sdk/memory/memory-blocks/)。

源码侧的关键事实：

- 块有 `label / description / value / limit` 四个字段，`limit` 是**字符**上限；默认 `CORE_MEMORY_BLOCK_CHAR_LIMIT = 100000`，persona/human 另有 20000 的常量。
  证据：[block.py#L20](https://github.com/letta-ai/letta/blob/0.16.8/letta/schemas/block.py#L20)、[constants.py#L433-L435](https://github.com/letta-ai/letta/blob/0.16.8/letta/constants.py#L433-L435)。
- 块被“编译”进 system message：`Memory.compile(...)` 负责渲染 memory blocks / tool rules / sources / skills；`git_enabled` 时走 `_render_memory_blocks_git`，即块由 MemFS 的 git 文件投影而来。
  证据：[memory.py#L688-L716](https://github.com/letta-ai/letta/blob/0.16.8/letta/schemas/memory.py#L688-L716)。
- 改块后**不新建 system 消息，而是原地更新同一条消息的 ID**：`rebuild_system_prompt` 先算 diff，有 diff 才 `update_message_by_id(message_id=curr_system_message.id, ...)`，然后 `set_in_context_messages` 保持 `message_ids` 不变。
  证据：[agent_manager.py#L1445-L1520](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/agent_manager.py#L1445-L1520)。
- 这条设计有一个明确的代价（源码注释自己写了）：只有 core memory 变化才重建 system prompt，**archival/recall 的统计数字可能过期**；反过来，`archival_memory_insert` 会 `force=True` 重建 system prompt 以刷新 archival 计数，于是每次归档写入都可能动到 prompt 前缀、伤前缀缓存。
  证据：[agent_manager.py#L1470-L1475](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/agent_manager.py#L1470-L1475)、[core_tool_executor.py#L307-L317](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/tool_executor/core_tool_executor.py#L307-L317)。

**MemFS 是 core memory 的新形态**：agent 的记忆是一个 git 仓库，根目录的 Markdown 文件每轮都进 system prompt；带自己 `MEMORY.md` 索引的子目录默认不进上下文，靠目录/文件名做“路标”按需打开；每次编辑都 commit，云上 agent 还会 push，从而在别的机器上被投影出来。

来源：[MemFS](https://docs.letta.com/concepts/memfs/)。

这解释了一个容易误读的现象：**“core memory 有上限”不是为了压缩，而是为了不让常驻部分吃掉窗口**。`letta-code` 在发请求前甚至会做一个硬检查：system prompt + 工具定义如果本身就超过窗口，直接报错，理由是“引擎会静默截断 prompt，把 memory 和 persona 丢掉”。

证据：[pi-stream-adapter.ts#L151-L176](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L151-L176)。

### 2.3 archival memory：passages + embedding + tags

- 写入：`archival_memory_insert(content, tags)` → `passage_manager.insert_passage(...)`；向量按 `MAX_EMBEDDING_DIM` 补齐（pgvector）。tags 双写：JSON 列 + `PassageTag` 关联表（便于 DISTINCT/过滤）。
  证据：[core_tool_executor.py#L307-L317](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/tool_executor/core_tool_executor.py#L307-L317)、[passage_manager.py#L49-L85](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/passage_manager.py#L49-L85)（tag 文件；archive 分支结构相同）。
- 检索：语义相似 + tags（`any`/`all`）+ 时间窗 + `top_k`（默认 10）。
  证据：[base.py#L194-L230](https://github.com/letta-ai/letta/blob/0.16.8/letta/functions/function_sets/base.py#L194-L230)。
- **0.16.8 已把 archival 工具从默认基础工具集里剔除**：`DEPRECATED_LETTA_TOOLS = ["archival_memory_insert", "archival_memory_search"]`，`calculate_base_tools()` 用 `set(BASE_TOOLS) - set(DEPRECATED_LETTA_TOOLS)`。
  证据：[constants.py#L115-L116](https://github.com/letta-ai/letta/blob/0.16.8/letta/constants.py#L115-L116)、[agent_manager_helper.py#L1297-L1302](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/helpers/agent_manager_helper.py#L1297-L1302)。

推断（非源码直述）：这是从“专用向量库记忆”转向“MemFS 文件 + 搜索”的迁移信号；docs 仍保留 archival 页面，是因为 V1 API/云上老 agent 还要兼容。

### 2.4 recall：不是独立存储，而是“消息历史搜索”

docs 把 archival 和 conversation search 明确区分：

> “Archival memory is for **intentional** storage … Conversation search is for **historical** retrieval: searches through actual past messages … Automatic - no agent curation needed.”

来源：[Archival memory](https://docs.letta.com/v1-sdk/memory/archival-memory/)。

源码里 `conversation_search` 直接查 `messages` 表（hybrid：文本 + 语义），支持 roles / 时间范围 / limit。
证据：[base.py#L87-L149](https://github.com/letta-ai/letta/blob/0.16.8/letta/functions/function_sets/base.py#L87-L149)。

**所以“recall memory”在 Letta 里不是一个可写入的向量库，而是“消息全量留存 + 搜索工具”**。这一点是理解“压缩后原文还在不在”的关键。

### 2.5 边界澄清：检索 ≠ 压缩

| 常见误读 | 事实 | 证据 |
|---|---|---|
| “archival memory 是上下文压缩” | archival 从不进上下文，除非被工具检索后作为 tool return 进入；它是外部存储 | docs context hierarchy；`archival_memory_search` 返回 tool 结果 |
| “summary 会删除旧消息” | 旧消息保留在 `messages` 表 / JSONL 转录，只有 in-context 标记被翻转 | §4 |
| “core memory 是摘要结果” | core memory 由 agent 显式编辑或 MemFS commit 写入，压缩不会自动往里写 | §2.2 |
| “conversation search 是 recall 存储” | 它是对消息表的检索接口，没有独立写入路径 | §2.4 |

---

## 3. 压缩触发与 token 计算

### 3.1 现行实现（letta-code，本地后端）

#### 3.1.1 阈值公式

```ts
const LOCAL_CONTEXT_COMPACTION_RESERVE_TOKENS = 16_384;
const LOCAL_SMALL_CONTEXT_COMPACTION_RESERVE_RATIO = 0.2;

reserveTokens = min(16384, max(1, floor(contextWindow * 0.2)))
threshold     = max(0, contextWindow - reserveTokens)
shouldCompact = contextTokens > threshold     // 严格大于
```

证据：[provider-turn-executor.ts#L38-L39](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/provider-turn-executor.ts#L38-L39)、[#L220-L251](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/provider-turn-executor.ts#L220-L251)。

含义：大窗口模型固定留 16k 给“下一轮输出 + 工具 schema 波动”；小窗口（< 82k）按 20% 留，避免预留把可用空间吃光。

#### 3.1.2 contextTokens 怎么算

优先级是“真实 usage + 尾部增量”，不是纯字符估算：

1. 从后往前找最近一条 **非 aborted/error、且时间戳晚于最近一条 compaction 消息** 的 assistant 消息；
2. 取其 `usage.totalTokens`；没有则 `input + output + cacheRead + cacheWrite`；
3. 加上该消息之后所有消息的估算值；
4. 若找不到可用 usage（例如刚压缩完、或历史全是失败响应），退化为全量估算。

证据：[local-context-estimate.ts#L99-L168](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-context-estimate.ts#L99-L168)。

估算规则：所有文本/JSON 按 `chars / 4` 向上取整；图片按 1200 tokens 计（再乘 4 折成字符）。
证据：[local-context-estimate.ts#L4-L97](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-context-estimate.ts#L4-L97)。

预检（preflight）时还会把 system prompt 与 client tools 的序列化长度/4 加进去（当没有 usage 可用时）。
证据：[provider-turn-executor.ts#L194-L218](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/provider-turn-executor.ts#L194-L218)。

#### 3.1.3 触发点：请求前预检 + 溢出后重试

- **请求前**：`compactBeforeProviderCall` 先估算，超阈值就压缩，然后 `continue` 重新走一遍，压缩完才真正发请求。
  证据：[pi-stream-adapter.ts#L300-L329](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L300-L329)、[#L525-L540](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L525-L540)。
- **溢出后**：捕获 context overflow（字符串/错误对象特征匹配 13 种 marker），压缩后重试；**每轮最多 3 次**溢出压缩。
  证据：[context-window-overflow.ts#L41-L58](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/context-window-overflow.ts#L41-L58)、[pi-stream-adapter.ts#L61](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L61)、[#L551-L571](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L551-L571)。

测试直接验证了顺序与效果：

- “persists preflight compaction before dispatching the provider request”：provider 只被调用一次，且第一次收到的就是压缩后的 user 消息，同时流出 `event_message(compaction)` 与 `summary_message`。
  证据：[local-backend-context-pressure.test.ts#L57-L122](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local-backend-context-pressure.test.ts#L57-L122)。
- “waits for the tool results before compacting”：assistant 发出 tool call、阈值已超时不压；等 tool result 回来后压一次，压缩 transcript 里同时含原 user 文本和工具输出，压缩后 provider 请求只剩 summary。
  证据：[local-preflight-compaction.test.ts#L225-L253](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local-preflight-compaction.test.ts#L225-L253)。

#### 3.1.4 模式与默认参数

| 参数 | 默认 | 说明 |
|---|---|---|
| `mode` | `sliding_window` | 另有 `all`、`self_compact_all`、`self_compact_sliding_window` |
| `sliding_window_percentage` | `0.3` | `<=0` 归一成 `0.1`，`>1` 截到 `1` |
| `clip_chars` | `50000` | 摘要字符上限，超出加 `... [summary truncated to fit]` |
| 摘要字数 | all ≤ 500 words，sliding ≤ 300 words | prompt 里硬编码 |
| 摘要模型 | 默认用 agent 自己的模型 | 例外：`claude-fable-5` 走 `anthropic/claude-opus-4-8` 兜底 |

证据：[compaction.ts#L29-L50](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L29-L50)、[#L593-L600](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L593-L600)、[#L526-L531](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L526-L531)、[compaction-settings.ts#L70-L124](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction-settings.ts#L70-L124)。

注意一个“声明了但没接线”的字段：`ResolvedLocalCompactionSettings` 有 `maxMessageTokens?`，但 `resolveLocalCompactionSettings()` 从不返回它；压力预算走的是 `threshold - fixedTokens`（见下）。这属于当前代码的冗余声明。

### 3.2 V1 服务端（0.16.8）

#### 3.2.1 触发阈值

```python
# letta/constants.py
SUMMARIZATION_TRIGGER_MULTIPLIER = 0.9  # 注释：避免 "too many tokens in prompt" 回退

def get_compaction_trigger_threshold(llm_config, *, force_proactive=False) -> int:
    return int(llm_config.context_window * SUMMARIZATION_TRIGGER_MULTIPLIER)
```

证据：[constants.py#L82-L83](https://github.com/letta-ai/letta/blob/0.16.8/letta/constants.py#L82-L83)、[thresholds.py#L27-L41](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/thresholds.py#L27-L41)。

**这里有一个代码与注释不一致的地方，值得记录**：`thresholds.py` 的 docstring 说“GPT-5 家族在 90% 主动压缩，其他模型在 100%”，但函数体**无条件**返回 `context_window * 0.9`；`is_gpt5_model_family()` 与 `force_proactive` 参数都没有被用到。也就是说 0.16.8 的实际行为是**所有模型都在 90% 触发**。这是“文档/注释漂移”的典型样本，做对照实现时不要照抄 docstring。

`context_token_estimate` 的来源是 **provider 返回的 `usage.total_tokens`**，不是本地估算：

```python
self.context_token_estimate = llm_adapter.usage.total_tokens
```

证据：[letta_agent_v3.py#L1306](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1306)。

#### 3.2.2 两个触发时机

1. **LLM 调用抛 `ContextWindowExceededError`**：压缩后重试，最多 `max_summarizer_retries = 3` 次；超过则抛错并带 `num_in_context_messages`、token counts 明细。
   证据：[letta_agent_v3.py#L1218-L1284](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1218-L1284)、[settings.py#L96](https://github.com/letta-ai/letta/blob/0.16.8/letta/settings.py#L96)。
2. **step 结束后检查** `context_token_estimate > compaction_trigger_threshold`：主动压缩，事件 trigger 记为 `post_step_context_check`。
   证据：[letta_agent_v3.py#L1438-L1495](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1438-L1495)。

压缩完成后会 `rebuild_system_prompt_async(force=True)` 并 `_refresh_messages(force_system_prompt_refresh=True)`，保证下一轮从 `message_ids[0]` 加载的是“修复后的 system + memory”。
证据：[letta_agent_v3.py#L1253-L1262](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1253-L1262)、[#L1476-L1485](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1476-L1485)。

#### 3.2.3 旧版 v1 agent 的阈值不同

`letta/agents/letta_agent.py`（v1）走的是 buffer 计数路线：`force or (total_tokens and total_tokens > llm_config.context_window)` 才强制清空/摘要，也就是**100% 触发**，而不是 90%。
证据：[letta_agent.py#L1568-L1602](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent.py#L1568-L1602)。

同一 release 里存在两代压缩实现，这本身就是“不要照抄 Letta 配置”的理由：

| 代际 | 入口 | 触发依据 | 摘要消息 role | 窗口替换方式 |
|---|---|---|---|---|
| v1/v2/voice（legacy `Summarizer`） | `letta/services/summarizer/summarizer.py` | 消息条数：`partial_evict`（默认，按 30% 比例）或 `static_buffer`（limit 60 / min 15）；触发条件仍是 100% tokens 或 overflow | `user` | 把 `message[1]` 换成 recap summary，保留 `message[0]` 与尾部 |
| v3（`compact_messages`） | `letta/services/summarizer/compact.py` | `usage.total_tokens > 0.9 * window` | `summary`（新）或 `user`（legacy 参数） | `[system, summary, ...kept]` |

证据：[settings.py#L74-L111](https://github.com/letta-ai/letta/blob/0.16.8/letta/settings.py#L74-L111)、[summarizer.py#L136-L242](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer.py#L136-L242)、[compact.py#L426-L470](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/compact.py#L426-L470)。

补充：legacy `Summarizer` 的默认模式是 `PARTIAL_EVICT_MESSAGE_BUFFER`（`settings.py` 第 78 行），按 `partial_evict_summarizer_percentage = 0.30` 从消息条数上切；`static_message_buffer` 才用 60/15 的 buffer 上下限。两条 legacy 路径都会把 summary 作为一条 `role=user` 的消息写库，然后返回 `[system, summary, *tail]`。
证据：[settings.py#L77-L86](https://github.com/letta-ai/letta/blob/0.16.8/letta/settings.py#L77-L86)、[summarizer.py#L211-L242](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer.py#L211-L242)。

---

## 4. 摘要写点：替换的是窗口视图，不是历史

### 4.1 letta-code：写一条 summary 消息 + 追加一条 compaction 转录条目

**summary 消息长这样**（`compactConversationAll`）：

```ts
summaryMessage = {
  id: nextLocalMessageId(),        // ui-msg-N，进程内单调
  role: "user",
  metadata: {
    created_at, updated_at, agent_id, conversation_id,
    compaction: { summary, stats }   // 原始摘要文本 + 统计
  },
  content: [{ type: "text", text: packedSummary }],
  timestamp,
}
```

`packedSummary` 不是纯文本，而是一段 JSON 字符串：

```json
{"type":"system_alert","message":"Note: prior messages have been hidden from view due to conversation memory constraints.\nThe following is a summary of the previous messages:\n ...","time":"...","compaction_stats":{...}}
```

证据：[local-store.ts#L1104-L1168](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L1104-L1168)、[compaction.ts#L712-L738](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L712-L738)、[local-message.ts#L42-L52](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-message.ts#L42-L52)。

**窗口指针被整体替换**：

```ts
const compactedMessages = [summaryMessage, ...remainingMessages];
const inContextIds = compactedMessages.map(m => m.id);
conversation.in_context_message_ids = inContextIds;
this.setResidentConversationMessages(key, compactedMessages);
```

证据：[local-store.ts#L1141-L1148](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L1141-L1148)。

**转录只追加、不改写**：

```ts
{ type: "compaction", id, parentId, timestamp,
  summary, firstKeptEntryId, tokensBefore, message: summaryMessage,
  details: { stats } }
```

证据：[local-store.ts#L2905-L2932](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L2905-L2932)。

**加载时**用 `conversation.in_context_message_ids` 选出窗口，再做读修复：

1. 只读 `inContextIds` 对应的历史；
2. `removeOrphanLocalToolResults` 删掉没有配对 tool_call 的 toolResult；
3. `clipOversizedLocalToolResults` 把超长工具输出中段截断（默认 40000 字符）；
4. 若删过消息，过滤 `in_context_message_ids`；若原本为空，则退回“全部消息”。

证据：[local-store.ts#L2039-L2097](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L2039-L2097)、[local-message-projection.ts#L389-L432](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-message-projection.ts#L389-L432)、[#L466-L509](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-message-projection.ts#L466-L509)、[#L14](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-message-projection.ts#L14)。

注意（推断）：**compaction 转录条目本身不参与窗口重建**。重建窗口只认 `conversation.json` 里的 `in_context_message_ids`；compaction 条目是审计/迁移用的边界记录（记录了 `firstKeptEntryId` 与 `tokensBefore`）。这是“append-only 日志 + 可覆盖的视图指针”结构，不是“日志即真相”。依据是加载路径只见 `inContextIds`，未见按 compaction 条目回溯的代码。

### 4.2 V1：role=summary 的消息 + `in_context` 布尔标记

`compact_messages` 组装最终窗口：

```python
final_messages = [compacted_messages[0], summary_message_obj]   # system + summary
if len(compacted_messages) > 1:
    final_messages += compacted_messages[1:]                    # + 尾部保留
```

证据：[compact.py#L462-L470](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/compact.py#L462-L470)。

summary 消息的 role 是 `summary`（新行为）或 `user`（`use_summary_role=False` 的兼容路径）：

```python
Message(role=MessageRole.summary, content=[TextContent(text=packed)], agent_id=..., run_id=..., step_id=...)
```

证据：[compact.py#L434-L460](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/compact.py#L434-L460)、`MessageRole` 枚举含 `summary`：[enums.py#L110-L117](https://github.com/letta-ai/letta/blob/0.16.8/letta/schemas/enums.py#L110-L117)。

**持久化是“只加不删”**：`_checkpoint_messages` 是**唯一**写消息表的地方，它做三件事：

1. 把新消息写进 `messages` 表；
2. 会话模式：`ConversationManager().add_messages_to_conversation(...)`，再 `update_in_context_messages(...)`；
3. 默认模式：`agent_manager.update_message_ids_async(...)`。

`update_in_context_messages` 把该会话所有消息的 `in_context` 置 True/False，并按传入顺序重排 `position`：

> “Sets `in_context=True` for messages in the list, False for others … when summarization inserts a summary message that needs to appear before an approval request, the positions must reflect the intended order.”

证据：[letta_agent_v3.py#L758-L812](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L758-L812)、[conversation_manager.py#L752-L792](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/conversation_manager.py#L752-L792)。

`trim_older_in_context_messages`（旧版）同样的语义：只改 `agent.message_ids = [message_ids[0], *message_ids[num:]]`，不删数据库行。
证据：[agent_manager.py#L1627-L1630](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/agent_manager.py#L1627-L1630)。

`reset_messages_async` 的 docstring 把这件事说得最直白：

> “Note: This only clears messages from the agent's context, it does not delete them from the database.”

证据：[agent_manager.py#L1671-L1690](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/agent_manager.py#L1671-L1690)。

### 4.3 结论

| 问题 | 答案 | 证据 |
|---|---|---|
| 摘要在哪写？ | 作为一条新消息插到 `system` 之后、保留消息之前 | §4.1 / §4.2 |
| 是否原地替换 `messages` 数组？ | 对“发给模型的视图”是；对存储不是 | `in_context_message_ids` / `in_context` 标记 |
| 原始消息是否保留？ | 保留（表 + 转录） | `_checkpoint_messages` 注释 “ONLY place where messages are persisted”；reset docstring |
| 能否找回被摘要的原文？ | 能，`conversation_search` 查消息表 | docs conversations / `conversation_search` |
| 摘要会递归压缩旧摘要吗？ | 会，prompt 明确要求“如果 transcript 里有旧 summary，要把它纳入新 summary” | `LOCAL_ALL_COMPACTION_PROMPT` §1/§2；V1 `ALL_PROMPT` 同句 |

docs 对用户侧的表述与此一致：

> “A compaction summary can omit exact wording or provenance. The message history remains available, and the agent can use conversation search to recover relevant earlier context.”

来源：[Conversations](https://docs.letta.com/concepts/conversations/)。

---

## 5. 切点算法、工具配对与 HITL

### 5.1 sliding window 切点（两条实现几乎同构）

letta-code：

1. 少于 4 条消息直接拒绝压缩；
2. 若最后一条是带 toolCall 的 assistant，`maximumCutoffIndex = len - 2`（不能把待执行工具调用切走）；
3. `goalTokens = (1 - percentage) * contextWindow`；
4. 从 `percentage` 开始，每次 `+0.1`，取 `round(evictionPercentage * len)`，从该位置向前找**最近的 assistant 消息**作为 cutoff；
5. 保留 `messages.slice(cutoff)` 并重新估算，直到 `< goalTokens` 或比例到 1.0；
6. cutoff 必须 `> 0` 且 `< maximumCutoffIndex`，否则抛规划错误（不硬压）。

证据：[compaction.ts#L602-L679](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L602-L679)。

V1 0.16.8：

1. 最后一条是 `approval` 时 `maximum_message_index = len - 2`（“cannot evict a pending approval request (will cause client-side errors)”）；
2. 合法 cutoff 是 assistant，或**带 tool_calls 的 approval**；
3. goal 同样是 `(1 - percentage) * context_window`，每次 +10%；
4. 用真实 tokenizer 计 `[system, *messages[cutoff:]]`（近似计数器再乘 1.3 安全系数）；
5. cutoff 落在末尾则抛错，交给上层退到 all 模式。

证据：[summarizer_sliding_window.py#L119-L199](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer_sliding_window.py#L119-L199)、[#L24-L42](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer_sliding_window.py#L24-L42)。

**为什么必须是 assistant**：被摘要段是 `messages[1:cutoff]`，保留段从 cutoff 开始。只要 cutoff 是 assistant，就不会出现“toolResult 在保留段、对应 toolCall 被摘走”的孤儿；反之如果从 toolResult 切，保留段第一条就是 tool 消息，模型 API 会拒绝。V1 允许 approval 作为 cutoff，是因为 approval 消息本身携带 `tool_calls`，等价于“assistant 的另一种形态”。

### 5.2 工具配对的四道保护

| 保护 | letta-code | V1 |
|---|---|---|
| 不切待执行 toolCall | `hasPendingLocalToolCall(last)` → cutoff 上限 `len-2` | approval 尾部保护 + cutoff 只认 assistant/approval |
| 不切待审批 | 同上（approval 以 assistant toolCall 形式存在） | 显式 `MessageRole.approval` 检查 |
| 加载时修孤儿 | `removeOrphanLocalToolResults` | 依赖 DB 中 `tool_call_id` 关联与 API 校验 |
| 超长工具输出 | 读修复时 40000 字符中段截断 | 摘要 transcript 里 `TOOL_RETURN_TRUNCATION_CHARS` 截断（回退 A） |

证据：[local-message-projection.ts#L389-L432](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-message-projection.ts#L389-L432)、[summarizer.py#L570-L575](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer.py#L570-L575)。

### 5.3 HITL 状态在压缩中的位置

- 工具需要审批时，服务端**暂停执行**并返回 `approval_request_message`（带 `tool_call`、`tool_call_id`、消息 `id`、`stop_reason="requires_approval"`）；客户端用 `tool_call_id` 回复 approve/deny，deny 的 reason 会作为错误返回给 agent。
  来源：[Human-in-the-loop](https://docs.letta.com/v1-sdk/tools/human-in-the-loop/)。
- 压缩侧的保护是“**不把待审批请求切出窗口**”：sliding window 的 `maximum_message_index` 与 `hasPendingLocalToolCall` 都是为此。
- 压缩后 summary 的位置必须“在 approval 请求之前”，否则客户端按顺序渲染会错位——`update_in_context_messages` 的 docstring 专门点了这个场景。
- 审批恢复：`letta-code` 会重新拉取 `pendingApprovals`，把**陈旧审批**用 `STALE_APPROVAL_RECOVERY_DENIAL_REASON` 批量 deny 后重试；会话忙时按 `run_id` 轮询（5s 间隔，最多 5 分钟），并可用 `otid` 重放流。
  证据：[approval-recovery.ts#L17-L27](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/agent/approval-recovery.ts#L17-L27)、[#L121-L203](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/agent/approval-recovery.ts#L121-L203)、[#L332-L352](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/agent/approval-recovery.ts#L332-L352)。

**未在源码中看到“压缩会取消/重发待审批请求”的逻辑**：两条实现都是“避开窗口边界”，而不是“迁移审批状态”。推断：如果外部在压缩窗口内丢失了 approval 请求（例如客户端重连且没有持久化 run），需要靠 `pendingApprovals` 重新同步，而不是靠 summary 恢复。

---

## 6. 失败、重试、并发与崩溃恢复

### 6.1 letta-code 的重试阶梯

| 层 | 策略 | 证据 |
|---|---|---|
| provider 调用 | `maxRetries: 0`（自己做重试，不用 SDK 的） | [pi-stream-adapter.ts#L373-L382](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L373-L382) |
| 瞬时传输错误 | 最多 3 次，指数退避（上限 60s），只在“还没吐出模型输出”时重试 | [#L58-L60](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L58-L60)、[#L643-L673](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L643-L673) |
| 超大 payload | 判定为“请求体超限”的传输失败时先剥图片；瞬时重试累计到 2 次仍失败则放宽条件再剥一次 | [#L574-L641](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L574-L641) |
| context overflow | 压缩后重试，最多 3 次 | [#L61](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L61) |
| 压不动 | `LocalIrreducibleContextError`；压力压缩路径返回 `null`，让调用方继续 | [compaction.ts#L85-L129](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L85-L129)、[#L216-L225](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L216-L225) |
| overflow 时仍压不动 | all 模式退化为“从最旧开始丢，直到装得下，保留最近一轮”，并发 `system_alert` warning | [compaction.ts#L156-L213](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L156-L213) |
| 摘要本身溢出 | transcript 长度从 120k 逐级降到 2k 重试 | [compaction.ts#L36-L48](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L36-L48)、[#L534-L574](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L534-L574) |
| system prompt 本身超窗 | 直接拒绝请求，提示“引擎会静默截断，丢掉 memory/persona” | [pi-stream-adapter.ts#L151-L176](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L151-L176) |

摘要生成还有 self / transcript 两条路径：

- `self_compact_*`：把 agent 的 system prompt + tools 原样作为请求上下文，把压缩指令**追加到最后一条 user 消息后面**（或新建一条 user），以最大化前缀缓存命中；
- 普通模式：把消息格式化成 `<start_transcript>...<end_transcript>` 单独发一次摘要请求。

证据：[compaction.ts#L461-L506](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L461-L506)、[#L508-L532](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L508-L532)。

### 6.2 V1 的失败处理

1. **模式降级链**：`self_compact_all` 失败 → `self_compact_sliding_window` → `all`；`self_compact_sliding_window` 失败 → `all`；`sliding_window` 失败 → `all`。
2. **摘要后仍超阈值**：sliding 再退 all；仍超则检查“是不是 system prompt 一个人就超窗”，是则抛 `SystemPromptTokenExceededError`，否则记 critical 日志但不把 agent 弄死。
3. **摘要请求本身超窗**：回退 A 截断工具返回；回退 B 按“窗口 60% × 4 字节”预算中段截断 transcript（保留头 30%、尾 30%）；仍失败才抛。
4. **重试次数**：`max_summarizer_retries = 3`，超过抛 `ContextWindowExceededError` 并附明细。

证据：[compact.py#L192-L348](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/compact.py#L192-L348)、[#L359-L412](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/compact.py#L359-L412)、[summarizer.py#L562-L651](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer.py#L562-L651)、[letta_agent_v3.py#L1218-L1284](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1218-L1284)。

### 6.3 并发与跨实例

**V1（服务端）**：

- 消息、run、step 都在数据库里；run 有 `created/running/pending/completed/failed/cancelled/expired` 状态。并发请求会撞 `conversation busy`，客户端按 run 状态轮询等待。
- 压缩是“读当前 `message_ids` → 算 → 写回”，源码里**没有看到针对压缩的显式行锁/乐观锁**（`_checkpoint_messages` 只是普通写）。推断：并发压缩同一会话存在后写覆盖先写的风险，实际由“单会话单活跃 run”的运行模型规避。
- 崩溃恢复靠 checkpoint：消息只在“step 成功”后由 `_checkpoint_messages` 落库，in-context 指针同事务写入（同一 async session 调用序列，未见跨表事务包装——属于推断边界）。

**letta-code（本地）**：

- 会话状态 = `conversations/<key>/conversation.json`（含 `in_context_message_ids`）+ `messages.jsonl`（append-only）+ 每消息 `ui-msg-N`、每转录条目 8 位 UUID。
- 序列号在加载/修复时用 `numericSuffix` 回填，保证重启后不撞 ID。
- **写入顺序是“先 conversation.json，后 transcript 追加”**：`persistConversationState` 先 `writeFileSync(conversation.json)`，再 `appendConversationSessionCompactionEntry`。若在两步之间崩溃，会出现“指针指向一条转录里不存在的 summary 消息”。源码没有事务/临时文件 rename，也没有跨进程锁（全文件 `grep` 无 lock/flock）。推断：这是单进程单写者的设计假设；多实例共享同一 storageDir 不安全。
  证据：[local-store.ts#L2732-L2777](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L2732-L2777)、[#L2905-L2949](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L2905-L2949)、[#L2104-L2109](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L2104-L2109)。
- 跨实例共享的是**记忆**而不是会话：MemFS 是 git 仓库，编辑 commit 后可 push，另一台机器投影同一仓库；会话本身是本地文件。
  来源：[MemFS](https://docs.letta.com/concepts/memfs/)。

---

## 7. 工具调用与 agent loop（压缩在循环中的位置）

V1 v3 agent 的循环要点（0.16.8）：

- 默认 `DEFAULT_MAX_STEPS = 50`；每步最多一次 LLM 调用 + 一批工具执行。
- 工具规则（tool rules）决定是否继续：terminal tool 停、children tool 继续、continue tool 继续、required tools 未调用则继续；到 `max_steps` 硬停，`stop_reason = max_steps`。
- 需要审批的工具或客户端工具：不执行，生成 approval 请求并暂停；收到 approval 后只执行被批准的子集，deny 的作为 `ToolCallDenial` 回给模型。
- 压缩在两个位置发生：LLM 抛 overflow 时（步内重试）与步结束后（主动阈值检查）。

证据：[letta_agent_v3.py#L2010-L2036](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L2010-L2036)、[#L973-L1022](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L973-L1022)、[#L1686-L1690](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1686-L1690)、[constants.py#L75](https://github.com/letta-ai/letta/blob/0.16.8/letta/constants.py#L75)。

letta-code 侧：LLM 输出 `toolcall_end` 时直接转为 `approval_request_message`（即使不需要人工审批，也走同一条“工具请求”通道），`stop_reason` 为 `requires_approval`；工具结果通过 `{type:"approval", approvals:[{type:"tool", tool_call_id, status, tool_return}]}` 回到下一轮。
证据：[provider-turn-executor.ts#L465-L502](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/provider-turn-executor.ts#L465-L502)、[local-preflight-compaction.test.ts#L200-L218](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local-preflight-compaction.test.ts#L200-L218)。

**一个值得借鉴的细节**：工具调用与结果不是靠“消息数组里的相邻关系”保证的，而是靠 `tool_call_id`；压缩切点只是“不去破坏这种关系”的第一道防线，加载时的孤儿清理是第二道。

---

## 8. 证据 / 推断分栏

> 口径：`源码` = pinned commit/tag 的代码；`文档` = docs.letta.com 现行页面；`推断` = 基于代码结构但没有直接断言的行为结论。

| # | 结论 | 类型 | 来源 |
|---|---|---|---|
| 1 | 主仓 `main` 已是 stub，源码迁到 `letta-code`，V1 在 `archive` | 文档+源码 | [README](https://github.com/letta-ai/letta/blob/main/README.md)、[tree](https://github.com/letta-ai/letta/tree/main) |
| 2 | 0.16.8 的 v3 触发阈值是无条件 90%，与 docstring 的“GPT-5 才 90%”不符 | 源码 | [thresholds.py#L27-L41](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/thresholds.py#L27-L41) |
| 3 | V1 触发依据是 `usage.total_tokens`，不是本地估算 | 源码 | [letta_agent_v3.py#L1306](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L1306) |
| 4 | letta-code 阈值 = window − min(16384, 20%·window)，严格大于才压 | 源码 | [provider-turn-executor.ts#L220-L251](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/provider-turn-executor.ts#L220-L251) |
| 5 | letta-code 的 contextTokens = 最近成功 usage + 尾部估算；压缩后旧 usage 作废 | 源码 | [local-context-estimate.ts#L99-L168](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-context-estimate.ts#L99-L168) |
| 6 | 默认 sliding 30%，摘要 ≤ 500/300 words，clip 50k 字符 | 源码+文档 | [compaction.ts#L29-L50](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L29-L50)、[Compaction docs](https://docs.letta.com/v1-sdk/messages/compaction/) |
| 7 | 切点只落在 assistant（或带 tool_calls 的 approval），且避开末尾待执行工具 | 源码 | [compaction.ts#L602-L679](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts#L602-L679)、[summarizer_sliding_window.py#L119-L199](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer_sliding_window.py#L119-L199) |
| 8 | 压缩前要等工具结果落地（测试直接覆盖） | 源码（测试） | [local-preflight-compaction.test.ts#L225-L253](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local-preflight-compaction.test.ts#L225-L253) |
| 9 | summary 既是一条消息，也是一段 `system_alert` JSON 载荷 | 源码 | [local-store.ts#L1125-L1140](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L1125-L1140) |
| 10 | 压缩替换的是 `in_context_message_ids` / `in_context` 标记，不删消息 | 源码 | [local-store.ts#L1141-L1148](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L1141-L1148)、[conversation_manager.py#L752-L792](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/conversation_manager.py#L752-L792) |
| 11 | 原始消息保留，可用 `conversation_search` 找回 | 文档 | [Conversations](https://docs.letta.com/concepts/conversations/)、[Archival vs search](https://docs.letta.com/v1-sdk/memory/archival-memory/) |
| 12 | “唯一持久化消息的地方”是 `_checkpoint_messages` | 源码（注释+实现） | [letta_agent_v3.py#L758-L812](https://github.com/letta-ai/letta/blob/0.16.8/letta/agents/letta_agent_v3.py#L758-L812) |
| 13 | core memory 改块只更新同一条 system 消息 ID | 源码 | [agent_manager.py#L1445-L1520](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/agent_manager.py#L1445-L1520) |
| 14 | archival 写入会强制重建 system prompt（刷新计数） | 源码 | [core_tool_executor.py#L307-L317](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/tool_executor/core_tool_executor.py#L307-L317) |
| 15 | 0.16.8 默认基础工具集已剔除 archival 工具 | 源码 | [agent_manager_helper.py#L1297-L1302](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/helpers/agent_manager_helper.py#L1297-L1302) |
| 16 | MemFS 是 core memory 的现行形态（git 仓库投影为文件） | 文档 | [MemFS](https://docs.letta.com/concepts/memfs/) |
| 17 | 摘要失败有“截断工具返回 → 中段截断 transcript → 抛错”三级回退 | 源码 | [summarizer.py#L562-L651](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer.py#L562-L651) |
| 18 | 压缩后仍超阈值会 sliding→all→system prompt 检查 | 源码 | [compact.py#L359-L412](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/compact.py#L359-L412) |
| 19 | letta-code 每轮最多 3 次溢出压缩、3 次瞬时重试，SDK 层 `maxRetries=0` | 源码 | [pi-stream-adapter.ts#L58-L61](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L58-L61)、[#L373-L382](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/dev/pi-stream-adapter.ts#L373-L382) |
| 20 | 审批请求以 `approval_request_message` + `stop_reason=requires_approval` 暂停 | 文档 | [HITL](https://docs.letta.com/v1-sdk/tools/human-in-the-loop/) |
| 21 | 压缩窗口必须避开待审批请求，summary 位置要排在 approval 之前 | 源码 | [summarizer_sliding_window.py#L133-L137](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/summarizer/summarizer_sliding_window.py#L133-L137)、[conversation_manager.py#L758-L771](https://github.com/letta-ai/letta/blob/0.16.8/letta/services/conversation_manager.py#L758-L771) |
| 22 | 陈旧审批会被批量 deny 后重试；会话忙按 run 轮询 5 分钟 | 源码 | [approval-recovery.ts#L25-L27](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/agent/approval-recovery.ts#L25-L27)、[#L332-L352](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/agent/approval-recovery.ts#L332-L352) |
| 23 | 本地会话无跨进程锁，先写 record 后写 transcript | 源码（结构）+ 推断（并发风险） | [local-store.ts#L2732-L2777](https://github.com/letta-ai/letta-code/blob/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/local-store.ts#L2732-L2777) |
| 24 | 没有“压缩迁移审批状态”的逻辑，只有“避开边界 + 事后重同步” | 推断 | §5.3 |
| 25 | `archive` 分支 tip 的 `agent.py` 引用了不存在的 `calculate_summarizer_cutoff` | 源码（grep 验证） | `<LOCAL_CLONE_DIR>/letta-v1/letta_agent.py:35` 与该目录 `letta_llm_api_helpers.py` 对照 |

---

## 9. 对本项目的借鉴 / 不应引入的复杂度

### 9.1 值得借鉴（按性价比排序）

1. **“真实 usage + 尾部估算 + 压缩后作废旧 usage”**。只信 provider 的 `total_tokens` 会在压缩后失真；只信本地估算会在长工具输出上严重偏差。两者结合的规则简单且可测。
2. **预留而不是顶满**：`min(16k, 20%)` 的 reserve 让“下一轮输出 + 工具 schema”有空间，避免每轮都在溢出边缘重试。
3. **切点约束写成显式断言**：assistant / approval-with-tool-calls、`index > 0`、`index < max`、末尾有待执行工具时 `len-2`。这比“按条数切”稳健得多，而且失败是“拒绝压缩”而不是“产生非法请求”。
4. **summary 作为一等消息，带 `metadata.compaction` + `stats`**：可审计（before/after token、消息数、trigger、summary_source），也方便 UI 折叠/回放。
5. **“视图指针”与“存储”分离**：`in_context_message_ids` / `in_context` 标记是最小侵入的压缩写点，原文永远可检索。
6. **压缩前等工具结果**：把“本轮工具调用未闭合”作为压缩的硬前置条件，避免 summary 里出现“调用了工具但没有结果”的半截叙事。
7. **失败分级**：摘要请求溢出 → 截断输入；压缩不够 → 换更强模式；仍不够 → 明确报错（system prompt 超窗）或丢最旧消息 + warning。每一级都有可观测信号。
8. **`system_alert` 包装**：让模型明确知道“前面被隐藏了”，同时把结构化 stats 放在同一 JSON 里，模型与 UI 都能读。

### 9.2 不应引入的复杂度

1. **双代压缩实现并存**（legacy `Summarizer` + `compact_messages`，v1/v2/v3 agent 各走一套）。维护成本高，行为不一致（100% vs 90%、user vs summary role）。
2. **provider 特例常量散落在压缩主流程**（`claude-fable-5` → `claude-opus-4-8`、1M 窗口、128k max tokens）。这类 fallback 应放在模型解析层，不该污染压缩算法。
3. **未接线的配置字段**（`maxMessageTokens` 声明但从不赋值；`force_proactive`/`is_gpt5_model_family` 未使用）。会让读者误以为有开关。
4. **注释与代码不一致的“文档债”**（thresholds docstring vs 无条件 0.9）。如果照抄注释实现，会得到完全不同的触发频率。
5. **用“消息条数”做 legacy buffer 压缩**（60/15）。在工具调用密集的会话里，条数与 token 完全脱钩，容易压过头或压不动。
6. **“先写指针、后写日志”的非原子持久化**。若要支持多实例或强崩溃一致性，应改成“日志先行 + 指针可重建”，或使用临时文件 + rename / 单写者锁。
7. **让 archival 计数进入 system prompt 并强制重建**。每次归档写入都可能击穿前缀缓存；如果本项目把“长期记忆”放在外部库，建议计数只进 UI，不进 prompt。

### 9.3 一句话总结

**Letta 的压缩是“窗口级的、可审计的、可回退的摘要替换”：它把最旧的一段对话折叠成一条带元数据的 summary 消息，保留尾部工具闭环与待审批边界，原文留在消息历史里供检索；真正值得学的是触发/切点/降级这三个约束，而不是它的多代实现和 provider 特例。**

---

## 10. 未核实项与风险

| 项 | 状态 | 说明 |
|---|---|---|
| 云上 Letta 的压缩是否与 `letta-code` 本地实现完全一致 | 未核实 | 本地 harness 与云端 API 是两套运行时；docs 描述一致，但没有云端源码可读 |
| 并发压缩的锁/事务边界 | 仅推断 | 源码未见显式锁；`_checkpoint_messages` 的多表写入是否在同一事务内，取决于 `db_registry.async_session` 的调用方式，未逐层追 |
| `calculate_summarizer_cutoff` 的精确策略 | 未取得 | `archive` 分支缺该函数；0.16.8 用 sliding window 的新实现，不再走这个 cutoff |
| docs 与 0.16.8 的版本差 | 存在 | docs 的 `/v1-sdk/*` 可能对应更晚的云版本；本报告以 0.16.8 源码为准，凡差异已标注 |
| 摘要质量评估 | 未做 | 本次只做机制调研，没有跑基准或对比摘要保真度 |
| `letta-code` 的 `maxMessageTokens` 是否在别处注入 | 未发现 | 全量 `grep` 只见声明与断言参数默认值，未见赋值路径 |

**复现入口**（只读）：

```bash
# V1 0.16.8 快照
git clone --depth 1 --branch 0.16.8 --single-branch https://github.com/letta-ai/letta.git

# 现行 harness 关键文件
curl -s https://raw.githubusercontent.com/letta-ai/letta-code/c00e3e6a51b7b095419c31a1104a972bfbcd8695/src/backend/local/compaction.ts
```
