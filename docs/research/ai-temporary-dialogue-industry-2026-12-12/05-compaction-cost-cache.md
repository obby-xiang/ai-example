# 低频小规模场景的压缩收益与缓存策略：官方机制、成本公式与实测方案（2026-12-12）

> 场景锚点：在线人数少、使用频率低、会话 24 小时临时、多实例部署、模型总并发有限（10）；大量会话可能根本走不到压缩阈值。
> 本文只读上游官方文档与官方源码，**不分析本项目实现**，也不假设本项目已有任何压缩逻辑。
> 标注约定：**【事实】** = 源码或官方文档原文（附路径行号/URL）；**【推断】** = 由事实组合出的判断；**【NOT_RUN】** = 本次未验证。
> 价格约束：本文不写任何具体单价。动态价格只引用官方页面当日规则（附链接与抓取日期），成本一律用符号公式表达。
> 修订说明：本版按独立复核意见返修——成本门槛改为符号式并依赖 `q`（摘要价倍率）、`h`（未来命中率）、`m`（剩余轮次），具体数字示例集中到附录 A 并绑定明示假设；缓存倍率的代际/TTL 差异、同步/异步的推断属性、Vercel 的异步能力等表述均已按复核修正。

---

## 0. 结论摘要

1. **压缩不是"省 token"，而是"用一次摘要调用，换后续若干轮少付一部分 token"。** 净收益 = `m·Δ·ρ_eff·p_in − (S_in·q·p_in + S_out·p_out^S + 重建增量 + λ)`：`q = p_in^S/p_in` 是摘要输入相对主模型输入的价格倍率，`ρ_eff` 是"被移出的 token 在剩余 m 轮里的期望计价倍率"，`m` 是压缩后剩余轮次。任何"该不该压"的判断都必须代入这三个量（`q` 可查、`m` 可估、`ρ_eff` 需按会话间隔与缓存 TTL 估），不能只看当前上下文大小。【推断】

2. **缓存越热，压缩越不划算——但"热"指"剩余 m 轮持续命中"，不是压缩时点的命中率。** 命中时被移出的 token 本来只按 `ρ_r` 计价，压缩省下的也是 `ρ_r`；摘要却要按 `q` 读一遍历史，压缩后新前缀还可能按写价重买一次。门槛与 `1/(α·ρ_eff)` 同阶：冷缓存（`ρ_eff=1`）最低，热缓存（`ρ_eff=ρ_r`）最高；具体倍数取决于摘要模型价 `q`、缓存读/写倍率、以及是否复用前缀。**不要把某个倍率、某个模型代际下的轮数当成通用门槛**——严格假设下的数字示例集中在附录 A，主文只给符号关系。【事实（倍率结构）+ 推断（门槛）】

3. **五家官方实现可以归成同一套骨架**：触发点（阈值/溢出/手动）× 执行位置（模型调用前 / 步骤后 / 后台）× 摘要模型（同模型或更便宜模型）× 缓存处理（是否复用前缀）× 防重复（claim/lock）。Vercel 只提供纯函数 helpers，摘要本身要应用用 `generateText` 自己发；OpenAI 与 Anthropic 把压缩做进服务端，但计费口径不同（Anthropic 的摘要消耗藏在 `usage.iterations`）；Letta 与 LibreChat 是自托管产品，能直接看到"阈值 + 防重复"的工程细节。【事实】

4. **"每 run 只允许一次压缩"是必须的工程约束，不是优化项。** LibreChat 用 Redis Lua 对 `(streamId, createdAt, providerExecutionId)` 做原子 claim，维护 `open/queued/claimed/closed` 多状态；Letta 在 run 终态释放会话级 Redis 锁。多实例下若没有等价机制，两次并发请求会各写一份摘要，既重复计费又互相覆盖历史。【事实 + 推断】

5. **对本场景的直接建议**：默认不压缩；先做"工具结果裁剪"这类无摘要调用的收缩；只有把实测/估计的 `q`、`h`（未来命中率）、`m` 代入盈亏平衡为正时，才做一次阈值压缩；同步与异步是工程权衡——同步的代价是确定的一次摘要耗时（秒级 TTFT + 生成）与 p95 恶化，异步的收益是把这段移出关键路径，代价是快照过期、重复压缩、下一轮仍读旧前缀三类状态。低频场景请求稀疏，异步"省延迟"的用户价值有限，因此本文倾向同步，但这是**工程推断**，不是官方结论或事实。【推断】

6. **先观测，后决策。** 没有 `cache_read / cache_write / 压缩前后 tokens / 摘要调用 tokens（q）/ 会话间隔分布（h）/ 压缩次数 / TTFT` 这几个量，就无法判断"该不该压"，只能凭感觉。最低成本的路径是"只观测不压缩"跑 2–4 周，再做 shadow 决策，最后小流量 A/B。【推断】

---

## 1. 场景假设与问题定义

| 维度 | 假设 | 对压缩决策的影响 |
| --- | --- | --- |
| 在线人数 | 少（个位数到几十） | 压缩带来的 CPU/内存压力可忽略；瓶颈只在模型并发与延迟 |
| 使用频率 | 低（同一会话两次请求间隔常以小时计） | 缓存 TTL 大概率已过期，命中率低；"压缩保缓存"的收益打折 |
| 会话寿命 | 24h 临时，活动驱动滑动过期 | 会话天然有终点，剩余轮次 `m` 有限，压缩回本窗口短 |
| 部署 | 多实例 + Redis | 任何"只做一次"的动作都需要跨实例协调 |
| 模型并发 | 总并发上限 10（所有直接/间接模型调用共享） | 摘要调用会占用一个槽位；突发时压缩会加剧排队 |
| 会话分布 | 大量会话很短，少数很长 | 全局默认压缩会为少数长会话付出全部复杂度，收益集中在长尾 |

**问题定义**：给定会话第 k 轮的上下文规模、缓存命中情况、预计剩余轮次 m，判断"在此刻做一次压缩"的净收益是否为正；并决定压缩放在模型调用前、步骤后还是后台，以及如何防止多实例重复压缩。

**明确不讨论**：模型侧的训练/推理优化、向量检索式记忆、把历史转成结构化业务状态（那是另一条路径，见同目录 02 篇）。

---

## 2. 取证锚点

| 系统 | 仓库 / 文档 | 本次核对的 commit 或版本 | 日期 | 主要证据文件 |
| --- | --- | --- | --- | --- |
| Vercel AI SDK | `vercel/ai` | `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（npm `ai@7.1.4`） | 2026-12-11 | `packages/ai/src/messages/token-usage.ts`、`messages/summary-message.ts`、`generate-text/prepare-step.ts`、`generate-text/generate-text.ts`、`generate-text/prune-messages.ts` |
| OpenAI | platform 文档（无源码可读） | 文档无版本号 | 抓取于 2026-12-12 | Compaction 指南、Prompt caching 指南 |
| Anthropic | platform 文档（无源码可读） | beta 头 `compact-2026-09-04`、`compact-2026-01-12` | 抓取于 2026-12-12 | Compaction / Compaction on demand / Compaction threshold / Prompt caching / Pricing |
| Letta（V1 Python 服务端，已归档） | `letta-ai/letta` | `56ba9c25552605eec89de8ed3dc6394b625c1993`（归档提交 `87fd37a` 的父提交） | 2026-08-16 归档 | `letta/services/summarizer/*`、`letta/agents/letta_agent.py`、`letta/agents/letta_agent_v3.py`、`letta/services/run_manager.py` |
| Letta Code（TS，当前主线） | `letta-ai/letta-code` | `1106798f7eeb3a6672d96341921c0bad6cfb10ef` | 2026-12-12 | `src/backend/local/compaction.ts` |
| LibreChat | `danny-avila/LibreChat` | `0587a819f4e5b535166fdb20699fe8c179679426` | 2026-12-11 | `packages/api/src/agents/queuedCompaction.ts`、`packages/api/src/stream/implementations/RedisJobStore.ts`、`packages/data-provider/src/config.ts`、`librechat.example.yaml` |

**关于 Letta 的取证边界【事实】**：`letta-ai/letta` 的 `main` 分支在 2026-08-16 之后只剩 README/协议文件，README 明确"当前源码在 `letta-ai/letta-code`"，Python V1 服务端已移入 `archive` 分支。因此本文中 Letta 的**阈值、重试、锁**行号全部来自归档前的最后一个含源码提交 `56ba9c2`；`letta-code` 只用于核对"模式与默认比例是否延续"（`LOCAL_DEFAULT_SLIDING_WINDOW_PERCENTAGE = 0.3`，`src/backend/local/compaction.ts:50`）。两者不可混引。

官方 URL 清单见第 10 节。

---

## 3. 官方机制事实

### 3.1 Vercel AI SDK：只给纯函数，策略与记账都由应用承担

**压缩是消息数组上的纯函数集合，不是运行时状态机。【事实】**
- `summary-message.ts` 提供 `markSummaryMessage`、`createSummaryMessage`、`isSummaryMessage`、`extractSummary`（`packages/ai/src/messages/summary-message.ts:11,23,33,61`）。摘要就是一条带 `summary: true` 标记的 user 消息，可以被重新放回 `ModelMessage[]`。
- `generate-text/prune-messages.ts` 提供裁剪（按工具调用/结果、按位置），属于"不发摘要调用"的收缩手段。
- 官方指南里的可组合 helpers 是 `pruneMessages`、summary-message 的四个函数、`splitMessages`（按 exchange 切分）、`mapToolResults`、`validateModelMessages`；**没有名为 `summarize` 的 helper**——摘要本身要应用自己用 `generateText` 发一次请求，再把结果包装成 summary 消息（见 `packages/ai/src/messages/`，其中只有 `summary-message.ts`，无 summarize 实现）。【事实】

**`prepareStep` 是 step 之前的同步 await，不是后台机制。【事实 + 推断】**
官方示例在 `prepareStep` 内 `await generateText(...)` 做摘要，因此摘要耗时会直接加在该 step 的模型调用之前（阻塞后续 step）；Vercel 不提供内建的后台压缩任务，真正的"异步后台"必须由应用在 `prepareStep` 之外自行起任务，并自己处理快照过期与防重复。

**`prepareStep` 的 messages override 只对"本次及后续 step"生效。【事实】**
> "Optionally override the full set of messages sent to the model for this step. The override carries forward to later steps." —— `generate-text/prepare-step.ts:157-161`

实现上，每次 step 会先拷贝 `prepareStepResult.messages` 再发请求（`generate-text/generate-text.ts:1178-1184`），step 结束后把 `[...stepMessages, ...stepResponseMessages]` 作为下一步的基底（`generate-text/generate-text.ts:1826-1831`）。**含义**：在 `prepareStep` 里做压缩，会影响"本次及后续 step"的提示词构造；压缩结果不会自动写回调用方持有的原始消息数组，下一轮请求必须由应用自己把"摘要 + 保留尾部"重新传进来，否则会重算一遍。【事实 + 推断】

**`tokenUsage` 只聚合"被记录的请求"。【事实 + 推断】**
- `tokenUsage()` 聚合 provider 上报的 usage，提供 `record`、`onStepEnd`、`last`、`totals`（`messages/token-usage.ts:113-181`）。`TokenUsageRecord` 上的缓存字段是 `cachedInputTokens` 与 `cacheWriteTokens`，它们分别取自 provider 的 `usage.inputTokenDetails.cacheReadTokens` / `cacheWriteTokens`（同文件 `:128-132`）。
- 它不会自动发现"你在外面另发了一次摘要请求"；摘要调用的 usage 需要调用方显式 `record`（或用 `onStepEnd` 挂到同一聚合器）。**这是做成本观测时最容易漏账的地方。**

**官方缓存指导（与压缩直接相关）【事实】**：保持 `tools`、`system`/`instructions`、工具顺序稳定；一旦替换 older messages，前缀缓存会失效一次，之后 `[summary, ...recent]` 成为新前缀。官方建议**在 tool result 到达时就裁剪**，或**只在阈值处压缩**，而不是每轮重排消息。

### 3.2 OpenAI：服务端压缩 + 自动前缀缓存，计费按"总输入"比较

**Compaction【事实】**
- 服务端形态：请求里带 `context_management: [{ type: 'compaction', compact_threshold }]`，响应流返回一个加密的 `compaction` item；也可显式发 `compaction_trigger`，或用独立端点 `/responses/compact` 做一次压缩。
- `compaction` item 是加密的、opaque 的，官方明确"不可人工解释"；"不可局部编辑/不能改其中某个片段"是由"必须原样回传 + 不可解释"推出的结论。【事实 + 推断】
- 后续请求可以只传"compaction item + 新消息"；用 `previous_response_id` 链式时只传新用户消息。【事实】
- 官方明确提示：压缩会改变前缀，**可能降低缓存复用**；判断是否值得要看"压缩前后总输入成本"，即使命中率下降也可能更省。

**Prompt caching【事实】**
- 默认开启，无需声明；匹配要求**整段渲染前缀完全一致**；`tools`、`model`、`parallel_tool_calls`、`text.format`、`reasoning.effort`、`context_management` 等变化都会影响前缀。
- 最小可缓存长度按模型不同（官方页面当日：GPT-5.6+ 为 1024 tokens）。
- 缓存读写倍率**按模型代际与 TTL 分档**：官方页面当日，GPT-5.6+ 的短档 TTL 写 1.25×、长档（12h）写 2.5×，读 0.1×（部分新模型 0.05×）；**更早的 OpenAI 模型没有额外的 cache-write 溢价（写 token 按普通输入价 1.0× 计，不是免费、也不是按读价），读倍率按模型不同（不是 0.1×）**。因此下文凡出现 1.25/2.5/0.1 的推导，都只对"GPT-5.6+ 代际"成立；换代际必须替换 `ρ_r/ρ_w` 重算。**这些是动态价格，引用时必须附页面链接与抓取日期，不得写成常量。**
- 缓存是机器本地、组织/区域隔离的；高流量路由会影响命中；低频场景缓存很可能在下次请求前就过期。
- 官方给出的成本写法是"未命中输入 + 命中输入×命中倍率 + 写入×写入倍率"的求和，并给出"扩展到最小可缓存长度是否值得"的盈亏平衡式——可以直接改写成本文的符号形式。

### 3.3 Anthropic：两种压缩（按需 / 阈值），摘要计费藏在 `usage.iterations`

**按需压缩（on-demand）【事实】**
- 请求里带 `compaction: { type: 'summarize' }`，beta 头 `compact-2026-09-04`；响应返回**单个 `compaction` block**（summary + signature）。
- 后续请求必须**原样**放回该 block，不能改签名或内容；改了就等价于换了一份上下文。
- 摘要调用按**普通请求**计费与限流；`usage.iterations` 中会出现 `type: 'compaction'` 的一行，顶层 `input_tokens/output_tokens` 为 0（因为顶层只对应"非压缩迭代"）。**总消耗必须累加 iterations，只看顶层会漏账。**
- 可以在 `compaction` block 上加 `cache_control`；在 system prompt 末尾加缓存断点，可以让 system 段在压缩后继续命中，只写 summary 这一段新缓存。
- 摘要使用**请求的同一模型**，不能换更便宜模型；`max_tokens` 要留够，否则摘要被截断。
- **支持后台压缩（background）**：当对话不能暂停等待摘要时，请求可以继续工作，`compaction` block 到达后再替换进上下文。官方 Compaction 概览把 on-demand 的 "Runs in the background" 标为 Yes。【事实】

**阈值压缩（threshold）【事实】**
- `context_management.edits: [{ type: 'compact_20260112' }]`，beta 头 `compact-2026-01-12`；默认触发 150,000 input tokens，最小可配 50,000；可选 `pause_after_compaction`、`instructions`。
- 压缩需要**额外一次 sampling step**，计入限流与计费；`usage.iterations` 同时出现 `compaction` 与 `message` 两类行，顶层 usage 只对应非压缩迭代（通常是最后的 message）。
- 压缩后的 block 放在 assistant 响应开头；后续请求 API 自动丢弃 block 之前的内容。
- 带 `tools` 时摘要可能误触发工具调用，导致 `content: null`；官方建议在 `instructions` 里明确禁止调用工具。

**Prompt caching【事实】**
- TTL 5 分钟 / 1 小时；写入 1.25× / 2×，读取 0.1×（部分新模型 0.05×/0.025×，以页面当日为准）。**5m 与 1h 是不同价位**：本文附录 A 中标注 1.25× 写的示例只对应 5m 档；低频场景若用 1h 档，写倍率为 2×，门槛要按公式重算（见附录 A 表 A2）。
- 最小可缓存长度按模型 512 / 1024 / 2048 / 4096 tokens。
- 缓存层级为 `tools → system → messages`：改 tools 全部失效，改 system 失效 system+messages；有 20-block lookback 限制。
- 低频率下 5 分钟缓存大概率过期；1 小时缓存写入更贵，官方建议按复用频率选择。

### 3.4 Letta：阈值 + 溢出重试 + 显式接口，摘要模型分两条路线

**触发方式有三条【事实】**
1. **步骤后阈值检查**：`letta_agent_v3.py:1439-1500`，每步消息产出后比较 `self.context_token_estimate` 与 `compaction_trigger_threshold`，超了就 `await self.compact(...)`；事件标记为 `post_step_context_check`。压缩发生在**本轮可见输出之后**，不阻塞用户看到回答，但仍阻塞 run 完成与下一轮。
2. **上下文溢出兜底**：`letta_agent.py:1426-1462` 在 `max_summarization_retries`（默认 3）内循环；捕获 `ContextWindowExceededError` 后走 `_handle_llm_error` → `_rebuild_context_window`，`force=True` 压缩并重试（`letta_agent.py:1560-1610`）。
3. **显式接口**：`POST /v1/agents/{agent_id}/summarize`（`letta/server/rest_api/routers/v1/agents.py:2430-2500`）；若压缩后消息数没减少，返回 400 而不是假装成功。

**阈值是 context_window 的比例【事实】**：`get_compaction_trigger_threshold()` 返回 `int(llm_config.context_window * SUMMARIZATION_TRIGGER_MULTIPLIER)`（`letta/services/summarizer/thresholds.py:27-41`），而 `SUMMARIZATION_TRIGGER_MULTIPLIER = 0.9`（`letta/constants.py:81-83`，注释写明"用 0.9 而不是 1.0 以避免 too many tokens 回退"）。注意：函数文档字符串提到"GPT-5 家族 90%、其他模型 100%"，但实现里对所有模型都返回同一个 0.9 乘积——**文档与实现不一致，以实现为准**。

**压缩策略与默认值【事实】**
- 模式：`sliding_window`（默认）、`all`、`self_compact_sliding_window`、`self_compact_all`（`summarizer_config.py:55-89`；`letta-code` 同名常量见 `src/backend/local/compaction.ts:50-58`）。
- `sliding_window_percentage` 默认 0.30：摘要约 30%、保留约 70%；不够小时以 10% 步长继续扩大被摘要部分（官方文档原文）。
- 摘要长度上限 `clip_chars` 默认 50,000 字符。
- 摘要模型：**非 self 模式**（`sliding_window`/`all`）默认按 provider 换便宜档——Anthropic `claude-haiku-4-5`、OpenAI `gpt-5-mini`、Google `gemini-2.5-flash`，未知 provider 回退到 agent 自己的模型（`summarizer_config.py:24-30`；`compact.py:42-130`）。**这是成本模型里 `q = p_in^S/p_in < 1` 的现实依据。**
- **`self_compact_*` 是另一条路线**：它把摘要请求放进 agent 自己的上下文，因此用的是 **agent 的模型**（`self_summarizer.py:24-27` 的签名、`:104`/`:124` 的 `agent_llm_config` 传参、`:154-157` 的 sliding window 版本、`:247` 的调用），不是便宜摘要模型。【事实】两条路线**不可叠加**：便宜模型走自己的计价与自己的缓存，拿不到主模型的前缀缓存；self 模式能复用主前缀，但按主模型价计费。二者的成本比较见 4.3 与附录 A。
- 旧版 `_partial_evict_buffer_summarization` 是**按消息条数**而不是 token 数驱逐（`summarizer.py:136-243`），且 `force=False` 时直接返回（`:156-158`）；docstring 明确"这一步不能做成异步，因为要等摘要注入上下文"（`:145-153`）。设置项见 `settings.py:74-111`（`message_buffer_limit=60`、`enable_summarization=True`、`max_summarization_retries=3`、`memory_warning_threshold=0.75`、`desired_memory_token_pressure=0.3`）。

**缓存感知是显式设计目标【事实】**
- `self_compact_*` 模式把 agent 的 system prompt 与工具定义一起放进摘要请求，"keeps the prompt prefix identical to normal agent requests, improving cache hit rates"（官方文档原文）。
- 源码注释两处写明"compaction 前不再刷新 system prompt，以便 self 模式复用缓存"（`letta_agent_v3.py:1238`、`:1461`），并把工具 schema 一起传入"for cache compatibility"（`:2120`）。
- 压缩后仍会 `rebuild_system_prompt_async(..., force=True)` 再刷新消息（`:1478-1485`），即"为了压缩复用缓存"和"压缩后必须重建系统提示"是两件事，前者只影响摘要请求本身。

**防重复【事实 + 推断】**：`run_manager.py:384-396` 在 run 进入终态时释放 `redis_client.release_conversation_lock(conversation_id)`——即会话粒度的 Redis 锁随 run 生命周期持有/释放。【事实】由此推断"同一会话的并发 run 不会同时压缩"【推断：未逐行确认锁的获取点】。未见"摘要任务级别的 lease/心跳"机制【NOT_RUN】。

### 3.5 LibreChat：阈值策略 + 原子 claim + 工具结果渐进裁剪

**配置面【事实】**（`packages/data-provider/src/config.ts:5405-5463`）
- `summarization.trigger` 是三选一：`token_ratio`（0–1）、`remaining_tokens`（正整数）、`messages_to_refine`（正整数）；不配 trigger 时"只要裁剪掉了任何消息就触发摘要"（官方文档）。
- `summarization.compaction.threshold`：0–1 或 `false`，语义是"**在下次模型调用前**，上下文占 agent 预算的比例达到该值就压缩"（`config.ts:5433-5438` 注释原文）；示例配置给 0.85（`librechat.example.yaml:1950-1963`），**这是示例值，schema 未给默认值，不能当成框架默认**。`overflowRecovery`：把"接近满上下文时 provider 返回的通用拒绝"识别为溢出，压缩后重试一次。
- `retainRecent.turns`（0–20）/ `tokens`：摘要之外原样保留的最近内容；`reserveRatio` 默认 0.05；`maxSummaryTokens`。
- `contextPruning`：按位置渐进降级**旧消息里的大工具结果**——`softTrimRatio` 后保留首尾截断，`hardClearRatio` 后替换为占位符，`keepLastAssistants` 保护最近若干轮，`minPrunableToolChars` 设最小字符门槛（`config.ts:5420-5426`；官方文档）。
- 摘要可以指向**另一个 provider/model**（`run.ts:588-589` 的 per-agent 覆盖；官方文档 "provider/model 省略时用 agent 自己的"），这与 Letta 的"默认便宜档"是同一个成本杠杆。

**每 run claim 是显式的原子状态机【事实】**
- `queuedCompaction.ts:12-15` 定义 `{ enable, claim(boundary: 'model' | 'terminal') }`；`createQueuedCompactionControl` 把 `claim('terminal')` 映射为 `close`、`claim('model')` 映射为 `claim`（`:33-60`）。
- `queueCompaction` 校验 run 身份三元组：`conversationId`、`generationCreatedAt`（必须等于 job 的 `createdAt`，否则 409 `RUN_REPLACED`）、`providerExecutionId`；校验通过后写 `'queue'`，返回 202（`:73-124`）。
- 真正的互斥在 Redis Lua 里：`QUEUED_COMPACTION_LUA`（`RedisJobStore.ts:716-745`）原子地比对 `createdAt` 与 `providerExecutionId`（即脚本的 owner 参数），维护 `open/queued/claimed/closed` 多个状态——`close` 可把 `open` 迁到 `closed`，`claim` 在 `closed` 上还能重开为 `open`，**不是单向流水线**；核心保证是这两个值（而不是三个独立字段）不匹配就返回 0。`updateQueuedCompaction` 只在脚本返回 1 时认账（`:2662-2678`）。**这就是"同一个 run 只允许一次压缩"的可移植实现。**
- 另有一套通用 claim/CAS 模式用于后台工具结果的恰好一次投递（`backgroundClaims.ts:1-84`，含 `claimId`、`release`、`confirm`），说明"claim + 释放 + 对账"在该项目里是成熟套路。

**压缩结果的持久化与结算【事实】**：`compaction.ts` 负责压缩轮次的落库与失败/中止结算（`persistFinalizedCompactionTurn:881`、`resolveFinalizedCompactionTurn:936`、`markCompactionOutcome:994`），包括"摘要不可用时丢掉摘要片段并保持 token 计数对齐"（`:1067-1087`）。这说明压缩不是"改一下请求"就完事，它产生了一条需要与消息表、token 计数、分支状态对齐的**持久事实**。

**缓存感知【事实】**：官方文档写明启用 context pruning 后"保留每个 agent 选定的自适应降级层级并注入后续 run，使 provider-only 投影在轮次、HITL 恢复、停止、分支、副本切换之间保持稳定，**improves Anthropic prompt-cache reuse**"；被裁剪的投影不写回规范历史。

### 3.6 机制对照

| 维度 | Vercel AI SDK | OpenAI | Anthropic | Letta | LibreChat |
| --- | --- | --- | --- | --- | --- |
| 压缩由谁执行 | 应用（纯函数） | 服务端 | 服务端 | 运行时（run 内） | 运行时（SDK）+ 服务端编排 |
| 触发 | 应用自定（helpers + `prepareStep`） | `compact_threshold` / 显式 trigger / `/responses/compact` | 阈值（默认 150k）或按需 `compaction` | 0.9×window 步骤后检查；溢出强制；`/summarize` | `trigger`（ratio/remaining/messages）+ `compaction.threshold` + 手动 |
| 执行位置 | 任意（通常在 step 前） | 服务端，响应内完成 | threshold：请求内（额外 sampling step）；on-demand：可后台，block 到达后替换 | 步骤后（可见输出之后） | 下次模型调用前 + 手动"Compact context" |
| 摘要模型 | 应用自选 | 服务端内部（不可选） | 同请求模型（不可换便宜档） | 非 self 模式默认便宜档、可配置；`self_compact_*` 用 agent 模型 | 可配不同 provider/model |
| 摘要计费可见性 | 需显式 `record` | 计入响应 usage（【推断】：文档未给类似 `usage.iterations` 的明细） | 藏在 `usage.iterations` | 普通请求计费 | 单独记账（官方文档："summarizer 的 token 用量单独记录"） |
| 缓存处理 | 应用保前缀稳定 | 自动缓存，压缩会改前缀 | `cache_control` 可加在 compaction block；system 断点保 system 段 | `self_compact_*` 复用 system+tools 前缀 | pruning 投影稳定以复用 Anthropic 缓存 |
| 防重复 | 应用自负 | 服务端状态 | 服务端状态 | 会话级 Redis 锁在 run 终态释放 | Redis Lua 原子 claim（per run） |
| 失败兜底 | 应用自负 | 服务端 | `pause_after_compaction` 等 | 重试 3 次；压缩后仍超阈值则回退（`compact.py:351-412`） | `overflowRecovery` 重试一次；摘要失败保持原上下文 |

---

## 4. 成本模型

### 4.1 符号

| 符号 | 含义 |
| --- | --- |
| `p_in`, `p_out` | 主模型输入/输出单价（每 token） |
| `ρ_r`, `ρ_w` | 缓存读/写相对 `p_in` 的倍率（官方当日规则，见 3.2/3.3） |
| `p_in^S`, `p_out^S` | 摘要模型的输入/输出单价（可与主模型不同） |
| `I_t`, `O_t` | 第 t 轮请求的输入/输出 token |
| `R_t`, `W_t` | 第 t 轮输入中命中缓存 / 新写入缓存的 token（`R_t + W_t ≤ I_t`） |
| `S_in`, `S_out` | 摘要调用的输入/输出 token（`S_in` 通常≈压缩前上下文 + 摘要提示） |
| `q` | 摘要输入价相对主模型输入价：`q = p_in^S / p_in`；同价摘要 `q=1`，便宜摘要 `q<1` |
| `Δ` | 压缩移出上下文的 token 数；`α = Δ / I_k` 为移出比例 |
| `I'_k` | 压缩后的上下文规模：`I'_k = I_k − Δ = (1−α)·I_k` |
| `m = N − k` | 压缩后剩余轮次 |
| `h` | 未来 m 轮中"被移出的 token 仍命中缓存"的期望比例（0–1） |
| `ρ_eff` | 期望计价倍率：`ρ_eff = h·ρ_r + (1−h)`（`h=0` 冷缓存，`h=1` 每轮都命中） |

### 4.2 四个账户

**① 原始输入账户（无压缩基线）**

```
C_t = (I_t − R_t − W_t)·p_in + R_t·ρ_r·p_in + W_t·ρ_w·p_in + O_t·p_out
C_base = Σ_{t=1..N} C_t
```

**② 摘要账户**

```
C_sum = S_in·p_in^S + S_out·p_out^S
```

注意两种常见漏账：
- Anthropic 的 `S_in/S_out` 在 `usage.iterations` 里，不是顶层 usage（3.3）。
- Vercel 的摘要调用必须显式 `record`，否则 `totals` 里没有（3.1）。
- 若摘要模型更便宜（Letta/LibreChat 可配），`q < 1`；若必须同模型（Anthropic、Letta 的 `self_compact_*`），则 `q = 1`。

**③ 缓存重建账户（增量）**

压缩把前缀从 `P = [history]` 换成 `P' = [summary, ...recent]`。**只算增量，不算绝对成本**：

```
C_rebuild^inc ≈ I'_k·(ρ_w − ρ_r)·p_in     （原本命中：新前缀要按写价重写一次）
C_rebuild^inc ≈ 0                          （原本冷缓存：没有可破坏的缓存）
```

严格地说，基线那一轮是对 `I_k` 付读价、压缩后是对 `I'_k` 付写价，增量应为 `ρ_w·I'_k − ρ_r·I_k`；本文写成 `(ρ_w−ρ_r)·I'_k` 是**保守近似**（多算 `ρ_r·Δ`，`ρ_r=0.1`、`α=0.3` 时约 4%），用于让公式保持线性、便于代入。

冷缓存时 `I'_k·p_in` 只是压缩后第一次请求的**绝对**输入成本；无压缩基线那一轮本来也要付 `I_k·p_in`，差额已由收益项 `Δ·p_in` 体现，**把 `I'_k·p_in` 再加进盈亏平衡式就是重复计费**。

若压缩后前缀**部分未命中**（摘要段是新的、system 段仍命中），只有未命中段按上述差额计；若完全未命中（system 也变了），差额变为 `ρ_w·I'_k − ρ_r·I_k`。**这一项是"压缩破坏缓存"的直接代价，与摘要成本同量级时，压缩的净收益会被吃掉。**

**④ 时延账户**

```
T_extra ≈ TTFT_S + S_out / v_S + T_rebuild
```

`TTFT_S` 是摘要模型首字延迟，`v_S` 是其生成速度，`T_rebuild` 是压缩后重建系统提示/重新组装的本地开销（Letta 会 `rebuild_system_prompt_async` 再刷新消息）。在十万级 token 的上下文上，这一项通常是**秒级到十几秒**，不是毫秒级；把它写成 `T_extra` 正是为了提醒：同步压缩的代价是用户可感知的等待。【推断（量级）+ 事实（公式构成）】

### 4.3 盈亏平衡（只算增量）

先约定口径：**只比较增量**。无压缩基线已经付过的钱不算"压缩的成本"；`I'_k·p_in` 是压缩后首次请求的绝对成本，基线里对应的是 `I_k·p_in`，差额已经体现在收益项里（见 4.2 ③）。

通用式（`Δ_t ≈ Δ = α·I_k`、`S_in ≈ I_k`）：

```
m·Δ·ρ_eff·p_in  >  S_in·q·p_in + S_out·p_out^S + I'_k·(ρ_w − ρ_r)·p_in·1[原本命中] + λ
```

两侧同除 `α·I_k·p_in`，并用 `I'_k=(1−α)·I_k`：

```
m  >  [ q + (S_out·p_out^S)/(I_k·p_in) + (1−α)(ρ_w−ρ_r)·1[原本命中] + λ/(I_k·p_in) ] / (α·ρ_eff)
```

主文只保留这一条与三个方向性结论：
- `ρ_eff` 越小（缓存越冷），门槛越低；
- `q` 越小（摘要越便宜），门槛越低；
- `ρ_w − ρ_r` 越大（写比读贵得越多）且原本命中，门槛越高。

忽略输出项与 `λ` 后的两个端点（**不是通用常数，只是端点形式**）：

| 情形 | 门槛 | 备注 |
| --- | --- | --- |
| 冷缓存 `ρ_eff=1` | `q/α` | 同价摘要 `q=1` 时才是 `1/α`；便宜摘要 `q=0.1` 时是 `0.1/α` |
| 热缓存 `ρ_eff=ρ_r` | `[q + (ρ_w−ρ_r)(1−α)]/(α·ρ_r)` | 同价、`ρ_w=1.25`、`ρ_r=0.1` 时化为 `(1+1.15(1−α))/(0.1α)` |

**两条摘要路线互斥，必须分别代公式**（见 3.4）：

| 路线 | `q` | 摘要能否复用主前缀 | 冷门槛 | 热门槛 |
| --- | --- | --- | --- | --- |
| 便宜摘要模型（非 self 模式） | `q<1`（可查） | 否——缓存按模型隔离 | `q/α` | `[q+(ρ_w−ρ_r)(1−α)]/(α·ρ_r)` |
| `self_compact_*`（agent 模型） | `1` | 能（system+tools 前缀一致） | `1/α`（冷缓存无前缀可复用） | `[ρ_r+(ρ_w−ρ_r)(1−α)]/(α·ρ_r)` |

两者的热门槛**只有 `q ≈ ρ_r`（例如都为 0.1）时数值相同**，此时"便宜到 0.1×"与"命中到 0.1×"在代数上恰好对齐；`q` 与 `ρ_r` 一般不可互换（`q` 是加性项，`ρ_r` 同时在分母与重建项里）。成因也不同：前者省在**摘要单价**，后者省在**缓存命中**；冷缓存下前者占优，热缓存下按两式分别计算，**不能笼统说"优先前缀复用"**。

**具体轮数示例见附录 A**。主文不写死任何轮数，因为 `q`、`ρ_r/ρ_w`、`h`、`m` 任一变化都会改变结论；附录 A 的全部数字都绑定一组明示假设，不可外推。

### 4.4 每轮都压缩：只对"同价摘要"必然亏

"每轮都重写摘要"（滚动摘要）的每轮成本是 `S_in·q·p_in + S_out·p_out^S`，每轮收益是 `Δ·ρ_eff·p_in`。忽略输出项，条件为：

```
Δ·ρ_eff > S_in·q
```

由于 `Δ ≤ I_k ≈ S_in`（设 `Δ=α·I_k`）：
- **同价摘要（`q=1`）**：要求 `ρ_eff > 1`，不可能——所以"每轮都压"在同价摘要下必亏，与缓存冷热无关。
- **便宜摘要（`q<1`）**：冷缓存（`ρ_eff=1`）下仅当 `q < α` 时才可能成立（`α·I_k·1 > I_k·q`）；且第一轮之后 `Δ` 会变小、`S_in` 仍接近全量，必须按逐轮的 `α_t` 核算，不能用一个静态门槛。
- **self_compact（`q=1` 但有前缀缓存）**：热缓存下 `ρ_eff=ρ_r=0.1 < 1`，仍不成立；冷缓存下 `ρ_eff=1` 与 `q=1` **至多打平**（`Δ<I_k` 时实为净亏），没有净收益。

结论：**滚动摘要只在"摘要显著便宜（`q` 小）且每轮新增内容确实需要保留"时才有意义**，低频短会话不适用。

### 4.5 时延怎么比

| 执行位置 | 用户可见影响 | 真正代价 |
| --- | --- | --- |
| 模型调用前同步（LibreChat `compaction.threshold`） | 本轮 TTFT 直接加上 `T_extra` | p95 恶化；阈值附近"每轮都可能触发"抖动 |
| 步骤后（Letta `post_step_context_check`） | 本轮回答已流出，用户通常无感（【推断】） | run 完成变慢；下一轮开始前必须压缩完 |
| 异步后台（Letta `fire_and_forget`；Anthropic on-demand background；Vercel 无内建，需应用在 `prepareStep` 之外自建） | 关键路径无额外等待（【推断】） | 摘要可能基于过期快照；需要 claim 防重复；下一轮可能仍读旧前缀（白压一次） |

在并发上限 10 的前提下，一次摘要调用占一个槽位；低频时无所谓，但"阈值集中触发"（例如同一时刻多个长会话）会与用户请求争抢。步骤后/异步把这段耗时挪出关键路径，但不减少总占用量。

---

## 5. 策略对照

| # | 策略 | 代表实现 | 触发点 | 时延位置 | 缓存影响 | 复杂度 | 适用条件 | 主要失败模式 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | **不压缩** | 任意 | 无 | — | 前缀最稳定 | 最低 | 会话短、`m` 低于门槛、未来命中率高（`h` 高）、观测不足 | 极少数超长会话撞上下文上限（用溢出兜底即可） |
| 2 | **每轮/同步阈值** | LibreChat `compaction.threshold`（示例 0.85，非默认）；Anthropic `compact_20260112`（默认 150k）；OpenAI `compact_threshold` | 占预算比例 | 模型调用前 | 每次压缩重建前缀 | 低 | 轮次多、上下文线性增长、延迟不敏感 | 阈值附近反复触发；压缩后仍超阈值 |
| 3 | **步骤后压缩** | Letta V3 `post_step_context_check`（0.9×window） | 步骤后估算 tokens | 可见输出之后 | 同 #2 | 中 | 工具调用多、单轮内多 step | 压缩慢拖住 run 完成；估算偏差 |
| 4 | **异步后台** | Letta `fire_and_forget`（`summarizer.py:124-134`）；Anthropic on-demand background（请求继续、block 到达后替换）；Vercel 需在 `prepareStep` 之外由应用自建；OpenAI 在响应内完成 | 阈值命中或显式触发后投递 | 移出请求关键路径（Anthropic on-demand / Letta / 应用自建） | 可能压了却没用上 | 高 | 请求密集、p95 敏感 | 快照过期、重复压缩、下一轮仍读旧前缀 |
| 5 | **每 run claim / 单飞** | LibreChat Redis Lua（`RedisJobStore.ts:716-745`）；Letta 会话锁（`run_manager.py:384-396`） | 压缩动作入口 | 与 #2/#4 组合 | 无直接影响 | 中 | **多实例**下任何自动压缩 | 锁泄漏、租约过期、claim 后崩溃导致永不压缩 |
| 6 | **缓存感知压缩** | Letta `self_compact_*`；Anthropic `cache_control` on compaction block + system 断点；OpenAI/Vercel 前缀稳定 | 同 #2 | 同 #2 | **刻意保住 system+tools 前缀** | 中高 | system/tools 前缀稳定、摘要输入很大（复用收益绝对值大）；是否回本仍按 4.3 算 | 摘要请求与被摘要内容互相污染；签名/前缀一变全失效 |
| 7 | **只裁剪工具结果** | Vercel `pruneMessages`/`mapToolResults`；LibreChat `contextPruning`（soft-trim / hard-clear） | 结果到达时或按位置 | 无额外调用 | 也改前缀，但省掉摘要调用 | 低 | **首选**：上下文膨胀主要来自工具输出 | 裁掉后续要用的证据；需要"最近 N 轮不裁"保护 |

**同步 vs 异步 vs 每轮 vs 阈值的取舍**（以下三条均为**工程推断**，不是官方结论）
- **阈值 vs 每轮**：阈值把"压缩次数"从 N 降到 O(1)；每轮滚动摘要在同价摘要下必亏（4.4），便宜摘要下才可能成立，需按 `q` 与逐轮 `α_t` 核算。
- **同步 vs 异步**：同步的代价是确定的一次 `T_extra`（摘要 TTFT + 生成，通常秒级）与 p95 恶化，收益是下一轮一定用上新前缀；异步的代价是概率性的（可能白压、可能需要重压），收益是把这段耗时移出请求路径。**低频场景请求稀疏，异步"省延迟"的用户价值有限，却引入 claim/过期/竞态三类问题**——除非 p95 已是硬指标，否则本文倾向同步。
- **claim 与策略正交**：无论选 #2 还是 #4，只要多实例且自动触发，就必须有 #5；否则两个实例会各写一份摘要并互相覆盖。

---

## 6. 什么条件下不压缩更优

按强度排序，命中任意一条就应先考虑"不压"或"只裁剪"：

1. **剩余轮次不足**：`m` 低于按 `q`、`ρ_eff` 算出的门槛（冷缓存 `q/α`；热缓存 `[q+(ρ_w−ρ_r)(1−α)]/(αρ_r)`）。24h 临时会话接近尾声时这是常态。
2. **未来 m 轮预计持续命中**：用"会话间隔分布 + 缓存 TTL"估计未来每轮命中率 `h`，`ρ_eff = h·ρ_r + (1−h)`；`ρ_eff` 越小，压缩越不划算。**压缩时点的 `cache_read/input` 只是 `h` 的上界，不能直接当判据**——当前命中的前缀不代表下一小时、下一轮仍命中。
3. **压缩会打破稳定前缀**：system prompt 里含动态内容（时间戳、内存块、工具列表顺序不稳），压缩后前缀重建罚金 `I'_k·(ρ_w−ρ_r)` 与摘要成本同量级。
4. **上下文远未到阈值**：为了"整齐"而压缩，摘要输入是全量历史，收益只有 `Δ`，`m` 又小，净亏。
5. **待决项/关键证据在窗口内**：待确认的卡片、最近一次工具结果、用户刚给的约束——压缩会丢。这类内容应当放在历史之外（见 02 篇），而不是靠压缩时"小心保留"。
6. **延迟敏感且并发紧张**：同步摘要把 `T_extra` 加到 TTFT 上，同时占用 10 个并发槽位之一。
7. **没有观测数据**：无法估计 `α`、`q`、`h`、`m` 时，任何"默认开启压缩"都是在赌。

反过来，**以下情况压缩更可能划算**：`m` 大（长会话）、未来命中率 `h` 低（缓存已过期）、工具输出占上下文主体（`α` 大）、摘要价 `q` 小（便宜模型）且会话本身不需要主前缀缓存、或 `self_compact_*` 能保住 system+tools 前缀（#6）。这些条件要用实测的 `q/h/m` 代入 4.3 的式子验证，不能只凭其中一条下结论。

---

## 7. 最小观测指标与实测方案

### 7.1 最小指标集（缺一不可）

| # | 指标 | 采集点 | 用途 |
| --- | --- | --- | --- |
| 1 | `input_tokens` / `output_tokens` | provider 响应 usage | 上下文规模与输出成本 |
| 2 | `cachedInputTokens` / `cacheWriteTokens`（Vercel `TokenUsageRecord`；Anthropic 为 `cache_read_input_tokens`/`cache_creation_input_tokens`） | 同上 | 算 `ρ_eff` 的实测输入；判断缓存是否真的热 |
| 3 | 会话间隔分布 + 缓存 TTL 档位 | 会话时间戳与配置 | 估计未来 m 轮**逐轮**命中概率 `h`；不是当前命中率 |
| 4 | 摘要调用独立记账：次数、`S_in`、`S_out`、模型、耗时、成败 | 摘要调用处显式记录（Vercel 必须 `record`；Anthropic 必须累加 `usage.iterations`） | 算 `C_sum` 与 `q`，防止漏账 |
| 5 | 压缩前后 tokens 与 `α` | 压缩执行点 | 验证"移出比例"是否符合预期（Letta 默认 0.3） |
| 6 | 压缩次数 / 会话、触发原因 | 压缩入口 | 识别"阈值抖动"与"重复压缩" |
| 7 | TTFT p50/p95、压缩额外耗时 | 网关/客户端埋点 | 算 `T_extra` 的实际代价（摘要通常秒级，不是毫秒级） |
| 8 | 质量抽检：关键事实保留率、压缩后 3 轮内重问率/报错率 | 人工抽检 + 会话日志 | 估 `λ`；这是唯一不能自动算的项 |

### 7.2 实测方案（低频小规模，四阶段）

**阶段 0：只观测，不压缩（2–4 周）**
- 记录每轮 `I_t`、`O_t`、缓存读写、会话轮次分布、`I_t` 的 P50/P90/P99、以及同一会话相邻请求的间隔分布。
- 产出四个数：**有多少会话会达到阈值**、**达到阈值时平均还剩几轮 `m`**、**间隔分布对照 TTL 推出的 `h`**、**当前命中率（只作上界）**。这四个数直接决定后面还要不要做压缩。

**阶段 1：shadow 决策（2 周）**
- 在阈值点计算"若压缩"的 `α`、`S_in·q`、预估节省、重建增量，只记日志不执行。
- 对比"公式预测的净收益"与"事后真实的 token 变化"，校准 `h`（不是用当前命中率代替）与 `α`。这一步能在不冒质量风险的前提下证伪成本模型。

**阶段 2：小流量 A/B（≥ 2 周）**
- 按会话 ID 哈希分流（同一会话始终在同一组，避免前缀被两套策略来回改），或按租户分流。
- 低频场景样本量小，窗口要覆盖完整的 24h 会话生命周期；以"每会话成本"和"p95 TTFT"为主指标，"每轮成本"为辅（避免长会话主导均值）。

**阶段 3：条件化开启**
- **冷缓存路径（`h` 接近 0）**：同价摘要的盈亏平衡是 `1/α`；工程上取 `2/α` 作为安全系数（**人为系数，不是公式推导**，用于吸收输出项与 `λ`）。若用便宜摘要（`q<1`），门槛是 `q/α`，仍需同样的安全系数。
- **热缓存路径（`h` 接近 1）**：门槛按 `[q+(ρ_w−ρ_r)(1−α)]/(αρ_r)` 计算，**不能套用 2/α**；两条路径的门槛差一个数量级，必须先用 `h` 判断走哪条。
- 无论哪条路径，只在"预测净收益 > 0 且 `m` 超过对应门槛"时执行一次阈值压缩；压缩后记录实际节省，形成闭环。

**采集注意**
- 用 provider 上报的 usage，不要用本地 tokenizer 估算（估算误差会直接淹没 `α=0.3` 这种量级的差异）。
- 区分**绝对成本**与**增量成本**：压缩后首次请求的输入是绝对成本，基线里也有；只有"新前缀重写 − 原本命中"的差额才是压缩的增量代价。
- 缓存 TTL 必须纳入分析：同一会话两次请求间隔的分布，决定 `h` 与 `ρ_eff` 的期望值。
- 任何"压缩后成本下降"的结论，必须同时给出"摘要成本"和"重建增量"，否则只是把账挪到了另一栏。

---

## 8. 当前场景建议

前提：在线人数少、频率低、24h 临时会话、多实例、总并发 10、**很多会话不需要压缩**、要简单可靠。

1. **默认不压缩。** 先只做观测（阶段 0）。用数据回答"有多少会话真的会到阈值"，而不是先上机制再找理由。
2. **第一优先级是裁剪，不是摘要。** 上下文膨胀通常来自工具结果/长文档；按位置裁剪旧工具结果（保留首尾、最近 N 轮不动）不产生摘要调用、不改变语义边界，收益/复杂度比最高（Vercel `pruneMessages`、LibreChat `contextPruning` 都是这个思路）。
3. **需要摘要时，只做"阈值 + 一次性"**：阈值可取 `0.85 × 可用上下文`（LibreChat 示例口径；Letta 用 0.9；**0.85 不是框架默认值**）。执行前先判两件事：① 用 `h` 判断走冷路径还是热路径；② `m` 是否超过对应门槛——冷路径同价摘要 `1/α`、工程上取 `2/α`（人为安全系数）；热路径按 4.3 的式子算，**不能套 2/α**。只有"净收益 > 0 且 `m` 过门槛"才压；压缩后本会话不再重复压缩。
4. **同步与异步是权衡，本文倾向同步（工程推断）。** 同步的代价是确定的一次摘要耗时（秒级 TTFT + 生成，见 4.5）与 p95 恶化；异步把这段移出请求路径，但要引入"快照过期 + 重复压缩 + 下一轮仍读旧前缀"三类状态。各家能力不同：OpenAI 在响应内完成；Anthropic threshold 在请求内、on-demand 支持后台；Vercel 无内建、需应用自建；Letta 有 `fire_and_forget`。低频场景请求稀疏，异步的用户价值有限。
5. **摘要模型两条路线，按 `q` 与 `h` 选，不要笼统"优先前缀复用"。** ① 便宜模型（Letta 非 self 模式、LibreChat 可配 provider+model）：`q<1`，冷门槛 `q/α`，但拿不到主模型的前缀缓存；② `self_compact_*`：使用 agent 模型、能复用 system+tools 前缀，冷门槛 `1/α`、热门槛 `[ρ_r+(ρ_w−ρ_r)(1−α)]/(αρ_r)`。两者不可叠加；冷缓存下便宜模型占优，热缓存下**仅当 `q≈ρ_r` 时两者接近，否则按 4.3 两式分别算**，再按实测 `q/h` 选择。
6. **压缩产物不长期保留。** 24h 临时会话里，摘要只是"这一小时的上下文压缩"，不是用户资产；会话过期即丢弃，避免摘要成为第二份需要维护的事实。
7. **多实例只在"确实自动压缩"时才引入 claim。** 用会话级 Redis 原子 CAS（LibreChat 的 Lua 脚本是现成范式：比对 `createdAt` + `providerExecutionId`（即 Lua 里的 owner），维护 `open/queued/claimed/closed` 多状态），不要用进程内锁或 ThreadLocal。若压缩是"用户手动触发"，仍需要 claim——用户可能连点两次。
8. **兜底用溢出重试，不要用预估。** 估算 token 永远有偏差；像 LibreChat `overflowRecovery`、Letta `ContextWindowExceededError → force 压缩重试 3 次` 那样，把"provider 报上下文超限"当作权威信号，压缩后重试一次即可。
9. **待决项一律放在历史之外。** 需要用户确认的卡片/选项/结果不要进入被压缩的消息序列；压缩只处理"已闭合轮次"。否则无论摘要多小心，都可能把待决项压没。
10. **缓存前缀保持稳定**：system/tools 顺序固定、不要在 system 里塞时间戳、摘要固定插入位置（例如 system 之后、最近消息之前）。这比任何压缩策略都更省钱。

---

## 9. 事实 / 推断 / NOT_RUN

**事实（有源码行号或官方文档原文支撑）**
- Vercel：`tokenUsage` 只聚合被记录请求，记录上的缓存字段是 `cachedInputTokens`/`cacheWriteTokens`（取自 provider usage 的 `cacheReadTokens`/`cacheWriteTokens`）；`prepareStep.messages` override 向后传递；**`prepareStep` 是 step 前的同步 await（官方示例在内部 `await generateText`）**；helpers 为 `pruneMessages`、summary-message 四函数、`splitMessages`、`mapToolResults`、`validateModelMessages`，**没有 `summarize` helper**。
- OpenAI：`context_management` compaction item 加密/opaque、官方称不可人工解释；`/responses/compact`；prompt caching 默认开启、前缀全等匹配、压缩会改前缀、官方建议比较总输入成本；GPT-5.6+ 的当日倍率与最小可缓存长度（附链接）。
- Anthropic：按需 `compaction: {type:'summarize'}`（beta `compact-2026-09-04`）、**on-demand 支持后台（请求继续、block 到达后替换）**、阈值 `compact_20260112`（beta `compact-2026-01-12`，默认 150k/最小 50k，在请求内完成）、`usage.iterations` 计费口径、compaction block 可加 `cache_control`、system 断点保 system 缓存、摘要不可换模型；缓存 5m 写 1.25×、1h 写 2×。
- Letta：0.9×context_window 阈值、步骤后检查、溢出强制重试（3 次）、`/summarize` 接口、**非 self 模式**默认便宜摘要模型、**`self_compact_*` 使用 agent 模型**（`self_summarizer.py:24-27,104,124,154-157,247`）、run 终态释放会话锁、`alpha=0.3` 默认移出比例。
- LibreChat：`trigger` 三种类型、`compaction.threshold` 语义（下次模型调用前）、`overflowRecovery`、`contextPruning` 两阶段、Redis Lua 的 per-run claim（多状态 + 原子比对）、摘要可换 provider/model。

**推断（由事实组合，未经独立验证）**
- 4.3 的门槛式由理想化假设（`S_in ≈ I_k`、`Δ_t` 恒定、忽略输出项、缓存行为在 m 轮内可用单一 `ρ_eff` 概括）推出；真实值会因摘要长度、缓存分段、逐轮 `Δ_t` 变化而偏移。附录 A 的数字只对应其表头明示的那组假设。
- "缓存越热越不划算"依赖"被移出的 token 在剩余 m 轮持续命中"；当前 `cache_read/input` 只是 `h` 的上界，不能替代未来命中率。
- "便宜摘要（`q` 小）"与"前缀复用（`ρ_eff=ρ_r`）"只在 `q≈ρ_r` 时数值相同；一般不等价，不能互换使用。
- "低频场景缓存大概率过期"依据官方 TTL 与"低频"的定义，未在本项目实测。
- "同步优于异步"是工程判断（低频下异步的用户价值有限），不是官方结论；"步骤后/异步对用户无感"同样是推断。
- LibreChat 的 0.85 是示例配置，schema 未给默认值；本文只把它当起点。
- Letta `thresholds.py` 文档字符串（GPT-5 90%、其他 100%）与实现（统一 0.9）不一致，本文按实现表述。

**NOT_RUN**
- 未运行任何框架、未调用任何真实模型、未做任何成本实测；文中所有金额关系都是符号推导。
- 未验证 OpenAI `/responses/compact` 与 `compaction_trigger` 的具体计费明细（官方页面只给规则与示例，未给单价）。
- OpenAI "更早模型无额外 cache-write 溢价（写按普通输入 1.0×）、读倍率按模型（如 0.5×/0.25×）"来自复核报告，**本次未重新抓取页面逐项核对**；正文只把它当作"换代际必须重算"的提醒，未据此给门槛。
- 未验证 OpenAI 摘要调用是否体现在响应 usage（正文标【推断】）。
- 未验证 Anthropic 流式响应下 `usage.iterations` 的累计方式，以及 `pause_after_compaction` 的重入细节。
- 未验证 `self_compact_*` 的摘要请求在真实 provider 上是否**必然**命中主前缀（取决于缓存实现、system 稳定性与 TTL），只按官方"improving cache hit rates"的表述与源码传参推断。
- 未逐行确认 Letta 会话锁的**获取**位置与超时/续租策略（只确认了终态释放，`run_manager.py:384-396`）。
- 未阅读 `letta-code` 的**自动触发**阈值（只核对了本地压缩的模式常量与滑动窗口规划，`src/backend/local/compaction.ts:50,613-660`）；本文 Letta 阈值结论仅适用于归档的 Python V1。
- 未验证 LibreChat 的压缩实际由 `@librechat/agents` SDK 在何处、以何种精度执行（阈值语义来自仓库内配置注释与官方文档，未读 SDK 源码）。
- 未做故障注入（摘要失败、claim 后崩溃、压缩后仍超阈值），相关"失败模式"为基于源码分支的推断。

---

## 10. 官方 URL 清单（访问日期 2026-12-12）

**Vercel AI SDK**
- Compaction 指南：https://ai-sdk.dev/docs/ai-sdk-core/compaction
- 源码：https://github.com/vercel/ai/tree/79c87ff7263c3d067cadb7c569d3c21dd70bb15f
- `token-usage.ts`：https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/messages/token-usage.ts
- `prepare-step.ts`：https://github.com/vercel/ai/blob/79c87ff7263c3d067cadb7c569d3c21dd70bb15f/packages/ai/src/generate-text/prepare-step.ts

**OpenAI**
- Compaction：https://platform.openai.com/docs/guides/compaction
- Prompt caching：https://platform.openai.com/docs/guides/prompt-caching

**Anthropic**
- Compaction 概览：https://platform.claude.com/docs/en/build-with-claude/compaction
- 按需压缩：https://platform.claude.com/docs/en/build-with-claude/compaction-on-demand
- 阈值压缩：https://platform.claude.com/docs/en/build-with-claude/compaction-threshold
- Prompt caching：https://platform.claude.com/docs/en/build-with-claude/prompt-caching
- 价格：https://platform.claude.com/docs/en/about-claude/pricing

**Letta**
- 压缩说明（模式、默认模型、缓存动机）：https://docs.letta.com/v1-sdk/messages/compaction/
- 归档前源码：https://github.com/letta-ai/letta/tree/56ba9c25552605eec89de8ed3dc6394b625c1993
- 当前主线：https://github.com/letta-ai/letta-code/tree/1106798f7eeb3a6672d96341921c0bad6cfb10ef

**LibreChat**
- summarization 配置文档：https://www.librechat.ai/docs/configuration/librechat_yaml/object_structure/summarization
- 源码：https://github.com/danny-avila/LibreChat/tree/0587a819f4e5b535166fdb20699fe8c179679426
- `queuedCompaction.ts`：https://github.com/danny-avila/LibreChat/blob/0587a819f4e5b535166fdb20699fe8c179679426/packages/api/src/agents/queuedCompaction.ts
- `RedisJobStore.ts`：https://github.com/danny-avila/LibreChat/blob/0587a819f4e5b535166fdb20699fe8c179679426/packages/api/src/stream/implementations/RedisJobStore.ts

---

## 附录 A　严格假设下的数字示例（不可外推）

### A.0 共同假设（任一改变都必须重算）

1. `S_in ≈ I_k`（摘要输入≈压缩前上下文），忽略 `S_out`、`λ` 与本地重建耗时；
2. `Δ_t = α·I_k` 在剩余 m 轮保持不变；
3. 缓存行为用单一 `h∈{0,1}` 概括（全不命中 / 每轮都命中），`ρ_eff = h·ρ_r + (1−h)`；
4. 倍率取官方页面 2026-12-12 规则；A.1 固定 GPT-5.6+ 短 TTL / Anthropic 5m 口径（`ρ_r=0.1`, `ρ_w=1.25`）；
5. 摘要同价 `q=1`，除标注 `q=0.1` 的行；`q=0.1` 只是"便宜一个数量级"的示例档位，实际按所选模型查价；
6. 门槛单位是**压缩后剩余请求数 m**，不是会话总长。若会话在撞窗口前就结束，收益窗口应取 `min(m, 撞窗口前轮数)`。

### A.1 门槛（轮）

| α | 冷 `q=1`：`1/α` | 冷 `q=0.1`：`q/α` | 热 `q=1` 不计重建：`1/(αρ_r)` | 热 `q=1` 计重建：`(1+1.15(1−α))/(0.1α)` | 热 `q=0.1`（摘要无主缓存）：`(q+1.15(1−α))/(0.1α)` | 热 self（`q=1`+前缀复用）：`(0.1+1.15(1−α))/(0.1α)` |
| --- | --- | --- | --- | --- | --- | --- |
| 0.2 | 5 | 0.5 | 50 | 96 | 51 | 51 |
| 0.3 | 3.3 | 0.33 | 33 | 60 | 30 | 30 |
| 0.5 | 2 | 0.2 | 20 | 31.5 | 13.5 | 13.5 |
| 0.8 | 1.25 | 0.125 | 12.5 | 15.4 | 4.1 | 4.1 |

> "热 self" 列与 "热 `q=0.1`" 列数值相同：这是 `q=0.1` 与 `ρ_r=0.1` 在公式中的代数等价，不是巧合，也不代表两条路线可以叠加——它们的成本来源不同（单价 vs 命中），冷缓存下差别很大（`q/α` vs `1/α`）。

### A.2 缓存口径换档（α=0.3，同价摘要）

热门槛统一用 `[1 + (ρ_w−ρ_r)(1−α)]/(α·ρ_r)`（`q=1`）：

| 口径（示例） | `ρ_r` | `ρ_w` | 热门槛（轮） | 备注 |
| --- | --- | --- | --- | --- |
| GPT-5.6+ 短 TTL（30m） | 0.1 | 1.25 | 60 | 正文 1.25× 的出处 |
| Anthropic 5m | 0.1 | 1.25 | 60 | 与上一行同值 |
| Anthropic 1h | 0.1 | 2 | 78 | 低频更现实，但写更贵 |
| OpenAI 长 TTL（12h） | 0.1 | 2.5 | 89 | 写最贵 |
| 早期模型示例（`ρ_r=0.5`，无额外写溢价：写按普通输入 1.0×） | 0.5 | 1.0 | 9 | 换代际必须重算 |
| 早期模型示例（`ρ_r=0.25`，写按普通输入 1.0×） | 0.25 | 1.0 | 20.3 | 同上 |

> 上表后两行的倍率来自复核报告的代际差异描述，**本次未重新抓取页面逐项核对**（见 §9 NOT_RUN）；它们只用来说明"门槛随代际/档位变化可达一个数量级"，不作为任何决策依据。早期模型"无额外 cache-write 溢价"指写 token 按普通输入价（1.0×）计，**不是按 cached read 价计**；把 `ρ_w` 当成 `ρ_r` 会得出"新前缀仍按读价命中"的错误低门槛。

### A.3 读法

- **冷/热差 `1/ρ_eff` 倍**：任何"压缩很划算/很不划算"的结论，先确认自己在哪一侧。
- **摘要便宜 `q` 与缓存命中 `ρ_r` 只在 `q≈ρ_r` 时数值相同，一般不可互换**（`q` 是加性项，`ρ_r` 同时在分母与重建项里）；冷门槛只受 `q` 影响，`q` 小在冷缓存下收益最大。
- **重建项**（`1.15(1−α)`）在热缓存下会把门槛抬高约 1.2–1.9 倍（α 越小越明显），这是"压缩破坏缓存"的代价，不能忽略。
- **本附录数字不能直接用于决策**：必须用实测 `α`、`q`、`h`、`m` 代入 4.3 的式子；若 `h` 介于 0 与 1 之间，用 `ρ_eff = hρ_r + (1−h)` 插值，而不是在冷/热两列里二选一。
