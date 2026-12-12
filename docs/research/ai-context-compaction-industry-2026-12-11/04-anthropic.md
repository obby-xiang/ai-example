# Anthropic 官方：context editing、memory、thinking 与 tool result 清理机制调研

> 取证时间：2026-12-11。只读调研，未修改任何项目、测试、服务或 git 状态。
> 文档抓取自 `platform.claude.com/docs`（Anthropic 官方文档的当前域名）；SDK 以 GitHub tag/commit 为准。
> 标记：**【E】** 官方文档或源码直接可见；**【I】** 基于证据的推断/项目映射，未做运行验证。
> 行号来自 GitHub raw 文本，少量偏差可能来自抓取换行；以文件路径 + 符号名为准。

---

## 0. 核心结论（先看）

1. **两条完全不同的机制**：`context editing`（`clear_tool_uses_20250919` / `clear_thinking_20251015`）是**服务端按规则删除旧内容**，客户端历史保持完整，不改写；`compaction`（threshold/on-demand）是**服务端生成摘要并用 `compaction` block 替换旧历史**；SDK 的 client-side compaction 则是**SDK 注入摘要请求并自行替换本地历史**。三者不能混为一谈。
2. **工具清理是成对/按时间窗口的**：默认输入超过 100,000 tokens 触发，保留最近 3 个 tool use/result 对；可只清 result、可连 tool inputs 一起清（bool 或指定工具列表）、可按工具名 `exclude_tools` 排除、可用 `clear_at_least` 要求一次至少清够多少 token 才值得破坏缓存。被清位置替换为占位文本，客户端仍持有原文。
3. **thinking 清理按 turn 计数**：`keep: {type:"thinking_turns", value:N}` 或 `"all"`；N 包含进行中的 assistant turn 和不含 thinking 的 turn；只含 `tool_result` 的 user message 延续当前 turn，其他 user message 开新 turn。未显式给 `keep` 时默认 `1`；完全不带该策略时按模型默认（新模型 keep-all，旧模型 last-turn-only）。
4. **thinking 默认计费且参与完整性约束**：thinking 按 output tokens 计费并计入 `max_tokens`；回传时必须完整、不可改、不可重排；最新 assistant turn 内连续 thinking block 必须与原始生成一致（含 `redacted_thinking`）。保留的旧 thinking 作为 input 计费；被 API 丢弃的不可读 block 不计费。preserved-thinking 模型有 prefix check：改 `system`/`tools`/更早消息可 400 或按 `prefix_mismatch_behavior` 丢弃，并通过 `input_transformations` 报告。
5. **缓存交互是成本核心**：清 tool result **会使缓存前缀失效**，每次清都产生 cache write；`clear_at_least` 就是为“清得够多才值得失效缓存”而设。thinking **保留**时缓存保持，**清除**时从清除点失效；改 thinking 模式/`budget_tokens`/`effort` 也会使缓存失效。compaction 摘要本身需要一次额外采样（计费 + 占 rate limit），可把 `cache_control` 放在 compaction block 上，并把 system prompt 单独缓存以减少重写。
6. **memory tool 是客户端执行、应用存储**：Claude 只发 `view/create/str_replace/insert/delete/rename` 请求，应用在 `/memories` 前缀下执行并返回 `tool_result`；安全（路径穿越、大小、过期、敏感信息）全在应用侧。它与 context editing 组合时，接近清理阈值会给 Claude 自动警告，让其先把重要信息写入 memory 再被清掉。
7. **失败边界**：context editing 未达到 `clear_at_least` 就不执行；compaction 可能因模型在摘要时调用工具、safeguard 拒绝等返回 `content: null`（此时必须保留原历史，不能当成已压缩）；thread 形式还有“不存储/404”的边界；thinking 中途切换会静默禁用或剥离 block，而不是报错。
8. **对项目（自建 Java/Redis 权威恢复）**：可借鉴“确定性清理（服务端可重放）+ 摘要压缩（显式替换事实）+ 记忆旁路（先持久化再清）+ 缓存感知的批量清理 + 失败保留原文并暴露 applied edits/usage”；但**不要把 Anthropic 的服务端能力当成后端可靠性**——它同样要求客户端保留完整历史、应用自己保证鉴权/TTL/幂等/多实例。

---

## 1. 取证版本与来源

| 对象 | 版本/提交 | 说明 |
|---|---|---|
| Anthropic 文档 | `platform.claude.com/docs`（2026-12-11 抓取） | 当前官方文档；页面含 2026 年模型（Opus 5.5 / Sonnet 5.5 等），与当前日期一致 |
| `anthropic-sdk-python` | tag **v1.10.0**（target commit `6c3e94b1208ae016fc992ffb4ae46ebf7fab706c`，2026-09-30） | 类型与 memory helper |
| `anthropic-sdk-typescript` | **1.6.0**，main commit `590e9494f0214710614c1d6b929b07666f1e3080`（2026-11-05） | 类型与 memory helper 目录 |
| `claude-agent-sdk-python` | main `8411d8eae17fd9531805be343123692d11f23b56`（2026-12-09） | 仅用于对照 harness 侧行为 |
| `claude-agent-sdk-typescript` | CHANGELOG 0.3.339，main `9ca737554f4be58a54fc2f8cf55dd57d5c10a273`（2026-12-07） | 仅用于对照 harness 侧行为 |

主要文档 URL：

- Context editing：https://platform.claude.com/docs/en/build-with-claude/context-editing
- Compaction 概览：https://platform.claude.com/docs/en/build-with-claude/compaction
- Threshold compaction：https://platform.claude.com/docs/en/build-with-claude/compaction-threshold
- Thinking：https://platform.claude.com/docs/en/build-with-claude/thinking
- Preserved thinking：https://platform.claude.com/docs/en/build-with-claude/preserved-thinking
- Extended thinking（manual/adaptive）：https://platform.claude.com/docs/en/build-with-claude/extended-thinking
- Prompt caching：https://platform.claude.com/docs/en/build-with-claude/prompt-caching
- Memory tool：https://platform.claude.com/docs/en/agents-and-tools/tool-use/memory-tool

主要源码路径：

- `anthropic-sdk-python/src/anthropic/types/beta/beta_context_management_config_param.py`
- `.../beta_clear_tool_uses_20250919_edit_param.py`
- `.../beta_clear_thinking_20251015_edit_param.py`
- `.../beta_compact_20260112_edit_param.py`
- `.../src/anthropic/lib/tools/_beta_builtin_memory_tool.py`
- `anthropic-sdk-typescript/src/resources/beta/messages/messages.ts`
- `anthropic-sdk-typescript/src/tools/memory/node.ts`

---

## 2. 三种“上下文管理”机制对比

**【E】** 官方 context-editing 页给出的分类：

| 机制 | 运行位置 | 策略 | 行为 |
|---|---|---|---|
| Server-side context editing | API | `clear_tool_uses_20250919`、`clear_thinking_20251015` | 在 prompt 到达 Claude **之前**，从历史中清除特定内容；客户端历史不改 |
| Server-side compaction | API | `compact_20260112`（threshold）；另有 on-demand | 生成摘要，用 `compaction` block 替换旧历史 |
| Client-side compaction | SDK（TypeScript/Ruby 的 `tool_runner`） | `compaction_control` | SDK 监控 token，注入摘要请求，**用摘要替换完整历史** |

**【E】** context-editing 文档明确：`Compaction is an SDK feature ... Unlike server-side context editing strategies that clear content, compaction instructs Claude to summarize the conversation history, then replaces the full history with that summary.`（https://platform.claude.com/docs/en/build-with-claude/context-editing）

**【I】** 三者的关键区别不在“省 token”，而在**客户端历史是否被改写**：
- context editing：客户端保存**完整原文**，服务端每次请求按同一规则重新裁剪（可重放、可审计，但如果客户端自己先删了，结果会不同）。
- server compaction：客户端必须把 `compaction` block 回传，服务端在后续请求中丢弃 block 之前的内容；客户端历史变成“摘要 + 后续消息”。
- client compaction：SDK 直接改写客户端 message 数组。

---

## 3. `clear_tool_uses_20250919`：工具结果清理

### 3.1 参数（文档 + 两套 SDK 一致）

**【E】** 文档配置表（https://platform.claude.com/docs/en/build-with-claude/context-editing）：

| 参数 | 默认 | 含义 |
|---|---|---|
| `trigger` | 100,000 input tokens | 何时激活；类型可为 `input_tokens` 或 `tool_uses` |
| `keep` | 3 tool uses | 清理后保留最近多少个 tool use/result 对；从最旧的开始清 |
| `clear_at_least` | 无 | 每次激活至少清多少 token；达不到就不执行（用于判断是否值得破坏缓存） |
| `exclude_tools` | 无 | 这些工具的 use/result 永不清除 |
| `clear_tool_inputs` | `false` | 是否连 tool call 参数一起清；默认只清 result，保留 Claude 原始调用可见 |

**【E】** Python SDK 类型（`beta_clear_tool_uses_20250919_edit_param.py`）：
```python
type: Required[Literal["clear_tool_uses_20250919"]]
clear_at_least: Optional[BetaInputTokensClearAtLeastParam]
clear_tool_inputs: Union[bool, SequenceNotStr[str], None]
exclude_tools: Optional[SequenceNotStr[str]]
keep: BetaToolUsesKeep
trigger: Union[BetaInputTokensTriggerParam, BetaToolUsesTriggerParam]
```
- `Trigger` 是 `input_tokens` 或 `tool_uses` 的联合（`Value` 为 number）。
- `clear_tool_inputs` 在 SDK 里还支持**指定工具名列表**（文档只写了 bool，但类型明确 `bool | list[str]`；TS SDK 同：`boolean | Array<string>`，`messages.ts` 约 3375–3403 行）。【E】

### 3.2 行为与完整性

**【E】** 文档：
- 触发后 API **按时间顺序清最旧的 tool results**，每个被清结果替换为占位文本，告知 Claude 该内容已被移除。
- 默认只清 result；`clear_tool_inputs=true` 时连同 tool use 参数一起清；`exclude_tools` 可按工具名豁免。
- 响应里的 `context_management.applied_edits[]` 返回 `cleared_tool_uses` 与 `cleared_input_tokens`，流式响应在最后一个 `message_delta` 里返回。
- 客户端无需同步：`Your client application maintains the full, unmodified conversation history.`

**【I】** 完整性含义：
- 清理以“tool use/result 对”为单位保留最近 N 对，避免出现“只有 result 没有 use”或反过来的半对；但**如果历史本身存在不配对**（例如工具执行中断、只有 tool_use 没有 result），API 的行为文档未展开——应用应自己保证进入清理前消息对是完整的。
- `exclude_tools` 适合保留关键证据（例如当前任务的计划、审批记录）；被排除的工具不会进入清理候选，因而也不会因为 `clear_at_least` 而被“凑数”清掉。

### 3.3 成本/缓存

**【E】** 文档明确：
- Tool result clearing **会使缓存的 prompt 前缀失效**；`clear_at_least` 用来确保一次清够 token，值得 cache 失效与重写；每次清理会产生 cache write，后续请求可复用新前缀。
- 清理发生在服务端，**不改变客户端的 token 计费事实**：实际发送给模型的 prompt 是清理后的版本；响应 usage 反映清理后的输入。

---

## 4. `clear_thinking_20251015`：thinking 清理

### 4.1 默认与参数

**【E】** 文档配置表：

| 参数 | 默认 | 含义 |
|---|---|---|
| `keep` | `{type:"thinking_turns", value:1}`（**带策略但省略 keep 时**） | 保留最近多少个 assistant turn 的 thinking；`"all"` 保留全部 |

**【E】** 不带该策略时按模型类别默认：

| 模型类 | 保留全部旧 thinking | 只保留进行中 turn |
|---|---|---|
| Opus | Claude Opus 4.5 及以后 | Opus 4.1 及以前 |
| Sonnet | Claude Sonnet 4.6 及以后 | Sonnet 4.5 及以前 |
| Haiku | Claude Haiku 5.5 及以后 | Haiku 4.5 及以前 |
| Fable / Mythos | 全部 | （无） |

**【E】** 计数规则（文档）：
- `N` 包含**进行中的 assistant turn**，也包含**不含 thinking block 的 turn**。
- “只含 `tool_result` 的 user message”延续当前 turn；**任何其他 user message 开新 turn**。
- 若请求以“开新 turn 的 user message”结束，`value: 1` 会清掉所有更早 assistant turn 的 thinking。

**【E】** SDK 类型（`beta_clear_thinking_20251015_edit_param.py`）：`keep` 为 `{type:"thinking_turns", value:N} | {type:"all_thinking_turns"} | "all"`（SDK 还定义了 `BetaAllThinkingTurnsParam`）。

### 4.2 与缓存的交互

**【E】** 文档：
- thinking block **被保留**时，prompt cache 保持，后续可命中，降低 input 成本；
- thinking block **被清除**时，缓存从清除点开始失效；
- 因此 `keep` 的选择是“缓存性能 vs 上下文空间”的权衡。

---

## 5. Extended thinking 与 preserved thinking：保留规则

### 5.1 计费与形态

**【E】** Thinking 文档（https://platform.claude.com/docs/en/build-with-claude/thinking）：
- thinking tokens **按 output tokens 计费**，即使 thinking 文本不返回给你；它们计入 `max_tokens`。
- 返回的 thinking block 文本是**摘要**，不是原始 chain of thought；`display: "omitted"` 时 thinking 字段为空，但 `signature` 仍携带加密的完整推理，供多轮/工具调用回传。
- `signature` 必须原样回传；服务端解密后重建原始 thinking。对 omitted block，回传时写进 `thinking` 字段的文本会被忽略。

**【E】** Extended thinking（manual）：
- `budget_tokens` 必须 ≥ 1,024 且小于 `max_tokens`；thinking 计入 `max_tokens`（interleaved manual 例外可超过）。
- 不能与 `max_tokens: 0` 的 cache pre-warming 组合。
- 实际用量看 `usage.output_tokens_details.thinking_tokens`；流式只在最终 `message_delta` 给出。

### 5.2 回传完整性

**【E】** Thinking 文档（Preserving thinking blocks）：
- 工具结果返回时，必须把 assistant message 的 thinking blocks **完整、未修改**地传回。
- 在最新 assistant message 内，连续 thinking blocks 的序列必须与原始生成一致：**不能重排、编辑或部分丢弃**，包括 `redacted_thinking`。
- 在工具使用之外，可以省略先前 turn 的 thinking，但**不能省略两个被保留 block 之间的 block**。
- 不需要自己修剪旧 thinking：把全部 thinking 回传，API 会按模型自动过滤，只对实际展示给 Claude 的 block 计 input。

### 5.3 按模型的保留默认

**【E】** Thinking 文档（Thinking block preservation by model）：
- **keep only last turn**：早期 Opus/Sonnet，以及到 Haiku 4.5 的所有 Haiku；回传旧 thinking 会被 API 自动剥离。
- **keep-all**：较新的模型保留旧 thinking，并作为 input 计费。
- 可被 `clear_thinking_20251015` 覆盖。
- 切换模型时**不要剥离 thinking**：API 会丢弃目标模型读不了的 block 且不计费；剥离会丢失 fallback credit（要求 body 不变）。

### 5.4 preserved thinking 的 prefix check

**【E】** Preserved thinking 文档（https://platform.claude.com/docs/en/build-with-claude/preserved-thinking）：
- 在 preserved-thinking 模型上，每个带 thinking 的请求会做 prefix check；改动 `system`、`tools` 或**更早的 message**，会让该改动之后的所有 thinking block 失败。
- `prefix_mismatch_behavior` 决定是 400 还是丢弃失败 block；响应的 `input_transformations` 列出被丢弃/放行的 block。
- 被丢弃的 block **不计费**；只有目标模型能读的 block 才会被读取。
- thinking block 绑定“之前的内容 + 模型 + account”；切换 account/平台同样可能被丢弃。
- 最新 assistant turn 的 thinking 顺序不可改；secret/PII 清理要连同其后的所有 thinking 一起移除。

**【E】** Prompt caching 文档补充：
- thinking block 不能直接用 `cache_control` 标记，但会随 assistant turn 一起被缓存；从缓存读出时仍计 input。
- 改 thinking 模式/`budget_tokens`/`effort` 会使 message 级缓存失效，某些模型连 tool/system 缓存也失效。
- 被 API 丢弃的 thinking block 会改变从该位置起的缓存前缀。

---

## 6. Memory tool：应用侧持久记忆

### 6.1 机制

**【E】** 官方 memory-tool 文档（https://platform.claude.com/docs/en/agents-and-tools/tool-use/memory-tool）：
- `tools` 里加 `{"type":"memory_20250818","name":"memory"}` 即可；无需 input schema。
- **client-side**：Claude 只发出 `tool_use` 请求，应用执行并把结果放进 `tool_result`；`/memories` 只是前缀，映射到应用自己的存储（按用户目录、数据库 key 等）。
- Claude 在开始任务前会自动检查 memory 目录；工作中把学到的东西写入文件，后续会话读取。
- 文档明确：memory 完全在应用中；同一 `tools` 条目 + 同一存储即可跨会话延续。

### 6.2 命令与约束

**【E】** 必须实现的命令：
- `view`：目录列表（最多 2 层、排除隐藏项与 node_modules）或文件内容（带行号；`view_range` 支持 `[start,-1]`）；文件超过 999,999 行报错；工具描述说文本视图超过 16,000 字符会截断（模型侧描述，不是 API 强制）。
- `create`：创建文件；已存在返回错误（文档说工具描述写的是“create or overwrite”，返回错误是参考实现，覆盖也是合法实现）。
- `str_replace`：替换唯一出现的文本；`new_str` 可省略表示删除；多处出现返回错误并列出行号。
- `insert`：在指定行后插入；`0` 表示文件开头；越界报错。
- `delete`：删除文件/目录（递归）；拒绝删除 `/memories` 根。
- `rename`：重命名/移动；目标已存在报错；拒绝重命名 `/memories` 根。
- 出错时把 `is_error: true` 放在 `tool_result` 上。

**【E】** 安全责任在应用：
- 路径必须以 `/memories` 开头；解析到 canonical 形式并确认仍在根内；拒绝 `../`、`..\`、URL 编码穿越；使用语言内置路径安全工具。
- 限制文件大小、`view` 返回长度、定期过期未访问 memory；敏感信息写入前过滤。
- Claude 通常拒绝把敏感信息写入 memory，但应用应自己校验。

### 6.3 SDK 本地实现（证据）

**【E】** Python `_beta_builtin_memory_tool.py`：
- `BetaLocalFilesystemMemoryTool` 的 `_validate_path`：检查 `/memories` 前缀、`resolve()` 后仍在 `memory_root` 内、`_validate_no_symlink_escape` 防 symlink 逃逸。
- `_secure_mkdir`：逐级创建缺失目录并 `chmod`，避免 permissive umask 造成 world-writable；文件创建模式 `0o600`，目录 `0o700`。
- `_atomic_write_file`：临时文件 + `fsync` + `os.replace`，避免半写。
- `view` 检查 `MAX_LINES = 999999`；`delete` 明确拒绝 `/memories` 根；`rename` 拒绝覆盖已存在目标。
- `BetaAbstractMemoryTool` / `BetaAsyncAbstractMemoryTool` 只需实现 6 个命令；`to_dict()` 返回 `{"type":"memory_20250818","name":"memory"}`，可带 `cache_control`。

**【E】** TypeScript `src/tools/memory/node.ts` 提供 `betaMemoryTool` 的 Node 实现（目录存在；本文未逐行读取该文件，仅确认路径与 SDK 文档一致）。

### 6.4 与 context editing / compaction 的配合

**【E】** 文档：
- 与 context editing 组合时，接近清理阈值，Claude 会收到**自动警告**，可在工具结果被清掉前把重要信息写入 memory；之后可按需从 memory 读取。
- 与 compaction 组合：compaction 在服务端摘要整个对话，memory 保留必须跨摘要存活的信息；两者可同时使用。
- 文档建议的多会话开发模式：初始化会话写 progress/feature checklist/启动脚本引用；后续会话先读 memory；结束前更新进度；一次只做一个 feature，端到端验证后才标记完成。

---

## 7. 服务端自动编辑 vs 应用摘要（必须分清）

| 维度 | Server-side context editing | Server-side threshold compaction | SDK/client-side compaction | 应用自己的摘要 |
|---|---|---|---|---|
| 谁决定 | 你配置策略，API 每次请求执行 | 你设 trigger，API 在请求内执行 | SDK 监控 token 并注入摘要请求 | 你的代码 |
| 客户端历史 | **不变**（保留完整原文） | 回传 `compaction` block；block 之前被 API 忽略 | SDK **替换**完整历史 | 你替换 |
| 内容形态 | 删除/占位 | 摘要 block | 摘要 | 摘要/自定义 |
| thinking | 可按策略清；保留时缓存友好 | block 之前的 thinking 不保留；保留近期 turn 时需处理 thinking 绑定 | 摘要会丢失 thinking 细节 | 自定 |
| 失败边界 | `clear_at_least` 不满足则不执行；`applied_edits` 为空 | 可能 `content: null`（无摘要/拒绝/工具调用），必须保留原历史 | SDK 回退/报错；工具在途时移除 tool use 再摘要 | 自定 |
| 缓存 | 清 result 失效前缀；清 thinking 失效；`clear_at_least` 缓解 | 摘要需重写缓存；可在 block 上设 breakpoint，system 单独缓存 | 摘要整体替换，缓存重建 | 自定 |
| 计费 | 清理后的输入；cache write | 额外一次摘要采样（iterations 计费/限流） | 摘要采样 + 替换后上下文 | 你的摘要调用 |

**【E】** Threshold compaction 细节（https://platform.claude.com/docs/en/build-with-claude/compaction-threshold）：
- `compact_20260112`；`trigger` 默认 `150000`，最小 `50000`；`pause_after_compaction`；`instructions` **完全替换**默认摘要 prompt。
- 触发后：检测阈值 → 生成摘要 → 在 assistant 响应开头放 `compaction` block → 继续用压缩后的上下文回答。
- 后续请求把响应 append 回 messages；API 自动丢弃 `compaction` block 之前的所有内容；也可以手动只保留 block 之后。
- **没有摘要时**（模型调用工具、safeguard 拒绝等）`content: null`；API 忽略该 block，什么都不压缩，必须保留原消息；`stop_reason` 可能是 `refusal` 而非 `compaction`，所以要看 block 而不是只看 stop_reason。
- 摘要 block 之前的 thinking 不保留；摘要就是模型对早期工作的全部记忆。
- 摘要采样计入 usage/rate limit；响应的 `iterations` 数组分别给出 compaction 与 message 两个 iteration 的 token。
- 同一模型做摘要，不能换更便宜模型。
- 请求含 `tools` 时，模型可能在摘要步骤调用工具而非写摘要 → `content: null`；可用 `instructions` 明确禁止调用工具。
- 缓存：可给 `compaction` block 加 `cache_control`；把 system prompt 单独设 breakpoint，避免压缩时把 system 也重写。
- 与 message threads 组合时有额外限制（`pause_after_compaction=true`、无 `instructions`；压缩响应不被存储，需用摘要新建 thread；否则 404）。

**【E】** Client-side compaction（SDK tool_runner）：
- 阈值计算是 `input_tokens + cache_creation_input_tokens + cache_read_input_tokens + output_tokens`；超过阈值注入摘要请求，摘要包在 `<summary></summary>`，SDK 提取并替换全部历史。
- 默认阈值 100,000；可指定摘要模型、summary prompt。
- 局限：server-side tools 会让 `cache_read_input_tokens` 包含多次内部调用的累计，导致 token 被高估、过早压缩；工具使用在途时，SDK 会先移除 tool use block 再摘要，恢复后 Claude 若仍需要会重新发起工具调用。

---

## 8. 工具消息 / reasoning 完整性、恢复与失败边界

| 场景 | 官方行为 | 应用必须注意 |
|---|---|---|
| 工具结果清理 | 按时间清最旧；保留最近 N 对；默认只清 result；可用 `exclude_tools`；`clear_tool_inputs` 可清参数 | 保证 tool_use/result 成对；关键工具排除；不要把“已清 result”误判为“工具未执行” |
| 工具结果清理未达阈值 | `clear_at_least` 不满足则策略不执行 | 不要假设每次请求都会清；看 `applied_edits` |
| thinking 清理 | 按 assistant turn 计数；`tool_result` user message 延续 turn；其他 user message 开新 turn | 计数包含进行中/无 thinking 的 turn；不要用“消息条数”代替 turn |
| thinking 回传 | 最新 assistant turn 内连续 block 必须原样；不可重排/编辑/部分丢弃；`signature` 必须保留 | 任何历史编辑（删消息、改 tool result、改 system/tools）都可能使后续 thinking 失效 |
| thinking prefix check | 失败时 400 或按 `prefix_mismatch_behavior` 丢弃；`input_transformations` 报告 | 不要在每个请求重建 system/tools；不要把“丢弃”当成“模型没想” |
| 中途切换 thinking | 不报错；可能静默禁用 thinking 或剥离 block | 需要确认 thinking 是否生效，检查响应是否有 thinking block |
| compaction 无摘要 | `compaction` block `content:null`；API 视为 no-op；必须保留原历史 | 不能把 null block 当作“已压缩”；继续请求时可保留原消息 |
| compaction 摘要失败（tools） | 模型可能在摘要时调用工具 → null | 自定义 `instructions` 禁止调用工具；失败时保留原文 |
| compaction 与 thread | 压缩响应不存储；continue 可能 404；需用摘要建新 thread | 客户端要能处理 404 并从 block 重新开始 |
| memory 操作失败 | 返回 `is_error:true` 的 tool_result；Claude 继续 | 路径穿越/symlink/权限/大小必须应用侧拦截；失败不能污染存储 |
| 流式/连接中断 | thinking/compaction 各有自己的流式事件；compaction block 一次性 delta | 不能用“收到半截”重建最终消息；用 SDK 的 final message/accumulator |

**【E】** Claude Agent SDK（harness 侧，区别于 Messages API）：
- 官方 Agent SDK 文档称其提供“same tools, agent loop, and context management that power Claude Code”（https://code.claude.com/docs/en/agent-sdk/overview）。
- TypeScript Agent SDK CHANGELOG 0.3.339（commit `9ca7375`，`CHANGELOG.md` 顶部）修复：连接中断且无重试完成时，已部分流出的文本不再丢失，而是保留为 `aborted: true` 的 assistant message。
- **【I】** 这说明 harness 层有自己的“中断/恢复/压缩”策略，与 Messages API 的 `context_management` 不是同一层；不要把 Agent SDK 的行为当作 API 契约。

---

## 9. Token 计费与缓存交互（数字与规则）

| 项 | 规则 | 来源 |
|---|---|---|
| thinking 计费 | 按 output tokens；即使 `display:"omitted"` 也计费；计入 `max_tokens` | thinking 文档 |
| thinking 明细 | `usage.output_tokens_details.thinking_tokens`；流式最终 `message_delta` 才有 | extended-thinking 文档 |
| 保留的旧 thinking | 作为 input 计费（keep-all 模型） | thinking 文档 |
| 被丢弃的 thinking | 目标模型读不了/prefix 失败被丢弃时**不计费** | preserved-thinking / thinking 文档 |
| context editing 清理 | 清 result 使缓存前缀失效；每次清产生 cache write；`clear_at_least` 保证清够 | context-editing 文档 |
| thinking 清理 | 保留则缓存命中；清除则从清除点失效 | context-editing 文档 |
| compaction | 额外摘要采样，计入 usage 与 rate limit；`iterations` 分项 | threshold compaction 文档 |
| prompt cache 写/读 | 5m write = 1.25× base input；1h write = 2×；hit/refresh = 0.1×（部分新模型 0.025×/0.05×） | prompt-caching 文档价格表 |
| cache 最小长度 | 512 / 1,024 / 2,048 / 4,096 tokens（按模型/平台） | prompt-caching 文档 |
| cache lookback | 20 blocks；tool_use/tool_result 连续块各算一个位置 | prompt-caching 文档 |
| cache 失效 | 改 tools 全部失效；改 system 使 system+messages 失效；改 thinking 模式/预算/effort 使 messages（有时 tools/system）失效 | prompt-caching 文档 |
| cache 生命周期 | 默认 5 分钟，从请求开始计；1h 可选；使用会免费刷新 | prompt-caching 文档 |

**【I】** 成本上的实践含义：
- 频繁、小量地清 tool result 会“省 token 但打破缓存”，可能更贵；`clear_at_least` + 批量清理更合理。
- 保持 thinking 配置稳定（模式、budget、effort）可避免缓存整体失效。
- compaction 的摘要采样本身有成本；阈值不能设得太低。
- memory tool 的文件读取是普通 tool result token；只有被 `view` 读入上下文才计费，适合把“不常用但必须保留”的信息移出上下文。

---

## 10. 对项目的可借鉴点（Java/Redis 自建权威恢复）

> 以下为 **【I】**，是把 Anthropic 的机制映射到项目现状，不代表项目必须照搬。

1. **把“确定性裁剪”与“摘要压缩”分成两条路径。**
   - 确定性裁剪（类似 context editing）：服务端每次从**完整权威历史**重算要清哪些 tool result/thinking，输出“清除清单 + 占位符”，客户端历史不变；可重放、可审计、失败不影响原文。
   - 摘要压缩（类似 compaction）：生成摘要并**显式替换**历史；必须持久化摘要事实、记录被替换范围、失败时保留原文。
   - 不要让“摘要”悄悄覆盖权威历史而不留痕。
2. **tool result 清理按“对 + 最近窗口”做，并允许排除关键工具。**
   - 保留最近 N 个 tool use/result 对；默认只清 result，保留调用参数用于审计；必要时才清参数。
   - `exclude_tools` 思路可直接用于项目：审批、计划、当前任务关键证据不参与清理。
   - 清理前校验 tool_use/result 配对，避免产生孤儿结果。
3. **reasoning/thinking 完整性要作为硬约束。**
   - 不修改、不重排当前轮 reasoning；历史编辑（删消息、改 tool result、改 system/tools）后，后续 reasoning 要么整段丢弃并显式标记，要么整体失效；不能“部分保留”。
   - 如果项目保存 reasoning 摘要/加密签名，回传必须原样；不要把展示摘要当原始推理。
4. **缓存感知的清理策略。**
   - 设置“至少清多少 token 才值得清”的门槛；批量清理而不是每轮小清；保持 system/tools/模型配置稳定。
   - 记录 cache read/write 与清理量，评估净收益（token 省了但 cache miss 可能更贵）。
5. **memory 作为“清理前的事实旁路”。**
   - 清理/压缩前，把必须跨上下文存活的状态写入应用侧持久存储（项目已有 task/run 快照、任务状态）；读取按需注入，而不是常驻上下文。
   - 应用侧负责 TTL、鉴权、大小、路径安全、敏感信息过滤；参考 memory tool 的 `/memories` 边界与 SDK 的原子写/权限/防穿越实现。
6. **失败与恢复边界要显式。**
   - 清理未达门槛 → 不执行，并暴露“未清理”事实；摘要失败（空/拒绝/工具调用）→ 保留原文，标记失败，不半替换；流式中断 → 保留已确认部分并标记 aborted，不用半截重建。
   - 对外暴露 applied edits / cleared tokens / summary usage / cache 命中等可观测字段，便于定位“为什么模型忘了”。
7. **恢复语义要区分“客户端历史”与“服务端投影”。**
   - Anthropic 的 context editing 之所以可重放，是因为客户端保留完整历史、服务端每次重算；项目的权威快照/coveredSeq 同样应支持“按完整历史重算裁剪”，而不是把裁剪结果当唯一事实。
   - compaction 则需要把“摘要 + 后续消息”作为新的权威历史，并保证替换是原子的、可回滚/可审计。

---

## 11. 证据 / 推断分栏

| 结论 | 类型 | 证据 |
|---|---|---|
| context editing 在服务端执行，客户端历史不变 | 【E】 | context-editing 文档 “Context editing occurs server-side…” |
| tool result 清理默认 100k 触发、保留 3 对、可清 inputs、可 exclude | 【E】 | context-editing 配置表；Python/TS SDK 类型 |
| `clear_at_least` 用于避免不值得的缓存失效 | 【E】 | context-editing 文档 |
| thinking 清理按 assistant turn 计数，tool_result 延续 turn | 【E】 | context-editing 文档 |
| thinking 按 output 计费，计入 max_tokens；保留的旧 thinking 计 input | 【E】 | thinking / extended-thinking 文档 |
| 最新 turn 的 thinking 序列必须原样，不能重排/部分丢弃 | 【E】 | thinking 文档 Preserving thinking blocks |
| preserved-thinking 模型有 prefix check，可 400 或丢弃并报告 | 【E】 | preserved-thinking 文档 |
| 清 tool result 会使缓存失效；`clear_at_least` 缓解 | 【E】 | context-editing 文档 |
| thinking 保留则缓存有效，清除则失效 | 【E】 | context-editing / prompt-caching 文档 |
| compaction 用 `compaction` block 替换旧历史；null 表示无摘要 | 【E】 | compaction-threshold 文档；TS SDK `BetaCompactionBlock` 注释 |
| compaction 摘要采样额外计费/限流；`iterations` 分项 | 【E】 | compaction-threshold 文档 |
| client-side compaction 用 input+cache+output 估算阈值 | 【E】 | context-editing 文档 Client-side compaction |
| memory tool 客户端执行、应用存储、`/memories` 前缀 | 【E】 | memory-tool 文档 |
| memory SDK 本地实现有路径/符号链接/权限/原子写保护 | 【E】 | `_beta_builtin_memory_tool.py` |
| Agent SDK 有自己的 context management（Claude Code 同源） | 【E】 | Agent SDK overview；CHANGELOG 0.3.339 |
| “频繁小清可能更贵”“项目应分两条路径” | 【I】 | 基于上述计费/缓存规则与项目自建快照结构的推断 |
| 本项目应保留哪些具体实现 | 【I】 | 未在项目中运行验证；需结合现有 Java/Redis 设计评审 |

---

## 12. NOT_RUN / 限制

- 未调用 Anthropic API，未运行任何 SDK 示例或测试；所有数字来自官方文档，不是本项目实测。
- 未逐行阅读 `anthropic-sdk-typescript/src/tools/memory/node.ts`（仅确认路径与目录），TS memory helper 的行为以 Python 参考实现 + 文档为准。
- Claude Agent SDK 只做了官方 overview 与 CHANGELOG 级对照，未读其内部压缩实现；其“context management”具体算法未验证。
- 文档中的模型名/默认值（Opus 5.5、Sonnet 5.5、trigger 150k 等）是 2026-12-11 抓取时的官方内容，未来可能变化。
- 行号可能因 raw 抓取换行有少量偏差；以路径 + 符号名为主。
