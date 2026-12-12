# LibreChat 与 Open WebUI：模型上下文压缩 / 裁剪 / 摘要 专项调研

> 取证时间：2026-12-11。只读调研，未修改任何项目、测试、服务或 git 状态。
> 源码取自两个仓库当前上游 `main`（用 `git ls-remote` 复核过本地 HEAD 即上游 HEAD）；LibreChat 的摘要算法在其依赖 `@librechat/agents` 中，按 `package-lock.json` 锁定的 **4.2.27** 单独取 tag 阅读。
> 标记：**【E】** 源码/文档直接可见（附路径:行或 URL）；**【I】** 基于证据的推断或项目映射，未做运行验证。
> 本报告不沿用此前的"刷新恢复"报告；只讨论**模型输入侧的上下文管理**（压缩、裁剪、摘要、token 预算）。

---

## 0. 核心结论（先看）

1. **两家都真的有"模型输入压缩"，而且都不只是标题摘要**。LibreChat 在 agent 端点上默认启用一条分级流水线（fit-to-budget → 80% 观察掩蔽 → 裁剪 → 触发摘要），Open WebUI v0.14 有独立的 `context_compaction` 模块（默认**关闭**，阈值 80000 tokens）。标题生成是另一条完全独立的链路，两者不要混谈。【E】
2. **LibreChat 的触发是"预算比例"**：默认 `threshold=0.85`（`DEFAULT_COMPACTION_THRESHOLD`），在**模型调用边界**上判断 `contextPressure = (prePruneTokens + instructionTokens) / budget ≥ threshold`，每次 run 最多触发一次；若 instructions+tools 本身已超阈值则跳过（摘要也救不回来）。另有 80% 的"观察掩蔽"和 0.8 的溢出误判阈值。【E】
3. **LibreChat 的预算不是 `maxContextTokens` 本身**：`budget = maxContextTokens - reserve(默认 5%) - instructionTokens`；`maxContextTokens` 缺省 32000，实际窗口取 `modelContextTokens ?? 用户配置 ?? 32000`，再减 `maxOutputTokens` 与 Google 的 input limit。【E】
4. **Open WebUI 的触发是"绝对 token 阈值"**：`token_threshold` 默认 80000、`token_cap` 默认等于阈值、`retention_percentage` 默认 40（限制在 10–50）；模型可在自己的参数里设 `compact_token_threshold`，但被全局 cap 截断。计数是"最后一条回复的 provider usage + 其后消息的字符估算（len//4）"，没有真正的 tokenizer。【E】
5. **保留策略不同**：LibreChat 用"最近 N 个 user 回合 + token 上限"的窗口（默认 `turns=2`，token 上限 `min(16000, 16%*budget)`，工具密集时按配对平衡回退），窗口之外全部进摘要；Open WebUI 用"按条数百分比保留尾部"（默认保留 40%），边界强制落在 user 消息或 assistant 的 `tool_calls` 批次上。【E】
6. **system / instructions 都不被摘要**。LibreChat 把 instructions 作为独立的 `instructionTokens` 参与预算（摘要超预算时直接放弃）；Open WebUI 只把**消息数组第 0 条** system 摘出来单独保留，其余历史参与压缩。【E】
7. **摘要注入位置差别很大**。LibreChat 运行中压缩后把 summary 作为 **HumanMessage**（`<summary>…</summary>` + "这是你自己写的 checkpoint"）注入，run 结束后清空图状态；跨 run 的 `initialSummary` 才进 **system prompt**。Open WebUI 把 `[CONVERSATION SUMMARY]\n…` 作为**新的 system 消息追加在消息数组末尾**（`append=True`）。【E】
8. **两家都会改 DB，但都不删历史消息**。LibreChat 把摘要作为消息内容里的 `summary` part（兼容旧的 `summary`/`summaryTokenCount` 字段）持久化，读取时在 checkpoint 处截断，客户端查询还显式排除 `summaryTokenCount`；Open WebUI 把 `contextSummary` + `contextSummaryReplyId` 写在 checkpoint 消息上，前端显示"已压缩"标签，原始消息仍在库里。【E】
9. **工具消息的处理是两家最实质的差异**。LibreChat 有"观察掩蔽"（只掩蔽已被模型消费的 tool 结果，AI 消息永不掩蔽）+ 截断后孤儿修复 + 摘要窗口按工具配对对齐；Open WebUI 只用"边界必须落在 assistant tool_calls 批次" + 摘要时把 `[TOOL CALLS]` JSON 拼进文本 + 发送前 `sanitize_tool_pairs` 删除不配对的 call/result。【E】
10. **失败行为**：LibreChat 区分"摘要无文本 / 只有推理 / 只有工具调用"三类坏结果并抛类型化错误，重试与 fallback provider 都失败后生成**机械 stub**（不发 LLM，只记工具名与条数）；手动压缩失败会持久化 typed failure。Open WebUI 摘要失败时退化为"把被压缩消息截成每条 500 字、总长 4000 字"的确定性摘录；整个压缩过程抛异常时放弃压缩、带完整历史继续请求（可能直接被 provider 拒绝）。【E】
11. **多实例/后台 run**：LibreChat 的"排队压缩"写进 Redis job store（带 `providerExecutionId`，只允许 claim 一次），摘要落 DB；Open WebUI 没有分布式锁，压缩发生在每个请求路径里，只有手动 `/compact` 端点会用 Redis 的活跃 run 集合做 409 拦截。【E】

---

## 1. 取证坐标

| 项 | LibreChat | Open WebUI |
| --- | --- | --- |
| 仓库 | `https://github.com/LibreChat-AI/LibreChat`（旧地址 `danny-avila/LibreChat` 301 至此） | `https://github.com/open-webui/open-webui` |
| HEAD commit | `0587a819f4e5b535166fdb20699fe8c179679426`（2026-12-11T08:18:11-05:00） | `f8e9e6cef585b4bb83029d717ac4bef47ddb2a28`（2026-12-08T03:23:09+04:00，`git describe --tags` = `v0.14.0`） |
| 上游核对 | `git ls-remote origin HEAD` 返回同一 SHA | 同上 |
| tag | 最新 tag 为 `v0.8.9`（浅克隆未拉 tag；**未验证** HEAD 是否等于该 tag，按 SHA 引用） | `v0.14.0` |
| 本地克隆（只读） | `<LOCAL_TEMP_DIR>/industry-research/LibreChat` | `<LOCAL_TEMP_DIR>/industry-research/open-webui` |
| 关键依赖 | `@librechat/agents@4.2.27`（`package-lock.json:9441-9444` 锁定），对应 `librechat-ai/agents` tag `v4.2.27` = `2595fc550f1d4efef41324dc237109cab792f55a` | 无外部摘要库；实现即 `backend/open_webui/utils/context_compaction.py` |

源码 URL（pin SHA）：

- `https://github.com/LibreChat-AI/LibreChat/blob/0587a819f4e5b535166fdb20699fe8c179679426/packages/data-provider/src/config.ts`
- `https://github.com/LibreChat-AI/LibreChat/blob/0587a819f4e5b535166fdb20699fe8c179679426/packages/api/src/agents/overflow.ts`
- `https://github.com/LibreChat-AI/LibreChat/blob/0587a819f4e5b535166fdb20699fe8c179679426/packages/api/src/agents/run.ts`
- `https://github.com/LibreChat-AI/agents/blob/2595fc550f1d4efef41324dc237109cab792f55a/src/summarization/node.ts`
- `https://github.com/LibreChat-AI/agents/blob/2595fc550f1d4efef41324dc237109cab792f55a/src/summarization/shared.ts`
- `https://github.com/LibreChat-AI/agents/blob/2595fc550f1d4efef41324dc237109cab792f55a/src/messages/prune.ts`
- `https://github.com/open-webui/open-webui/blob/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28/backend/open_webui/utils/context_compaction.py`
- `https://github.com/open-webui/open-webui/blob/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28/backend/open_webui/utils/middleware.py`

官方文档（非二手博客）：

- LibreChat《Summarization Configuration》：`https://www.librechat.ai/docs/configuration/librechat_yaml/object_structure/summarization`
- LibreChat《Token Usage》：`https://www.librechat.ai/docs/configuration/token_usage`
- LibreChat agents SDK《Summarization & Context Management Behavior》（v4.2.27 仓库内文档）：`https://github.com/LibreChat-AI/agents/blob/2595fc550f1d4efef41324dc237109cab792f55a/docs/summarization-behavior.md`
- Open WebUI《Essentials》：`https://docs.openwebui.com/getting-started/essentials/`
- Open WebUI《Context Window / Prompt Too Long》：`https://docs.openwebui.com/troubleshooting/context-window/`

> 版本边界：SDK 文档在 tag `v4.2.27` 内可直接读到（本报告引用的 `docs/summarization-behavior.md` 即该 tag 的内容）；LibreChat 主仓是 `main`，可能领先于 `v0.8.9`。

---

## 2. LibreChat

### 2.1 设置面：`maxContextTokens`、reserve、阈值

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| `maxContextTokens` 是**模型级参数**，不是全局开关 | `packages/data-provider/src/parameterSettings.ts:113-120`：`maxContextTokens: { key: 'maxContextTokens', type: 'number', optionType: 'model' }` | 每个 model preset / agent 可各自设置 |
| 缺省 32000；实际窗口取"模型已知窗口 ?? 用户配置 ?? 32000" | `packages/api/src/agents/initialize.ts:995`：`DEFAULT_MAX_CONTEXT_TOKENS = 32000`；`:3100`：`Number(agentMaxContextTokens) \|\| DEFAULT_MAX_CONTEXT_TOKENS`；`:3109`：`const contextWindow = modelContextTokens ?? contextLimit ?? DEFAULT_MAX_CONTEXT_TOKENS` | `modelContextTokens` 来自 `getModelMaxTokens(...)`（`:1722`），即 provider/model 元数据 |
| 真正可用的 `baseContextTokens` 还要减输出预留与 provider 输入上限 | `initialize.ts:3110-3114`：`Math.max(0, Math.min(contextWindow - maxOutputTokensNum, sharedInputLimit, contextLimit ?? Infinity))`；Google/Vertex 走 `getGoogleInputTokenLimit` | 这是"预算"而不是"窗口" |
| 摘要预算默认再留 5% reserve；预算低于 1024 时禁用摘要 | SDK `src/messages/prune.ts:87`：`DEFAULT_RESERVE_RATIO = 0.05`；`packages/api/src/agents/run.ts:1906-1909`：`MIN_SUMMARIZATION_CONTEXT_TOKENS = 1024` | 窗口很小的模型不会进入摘要循环 |
| 压缩阈值默认 0.85，可配 `false` 关闭 | `packages/api/src/agents/overflow.ts:8`：`DEFAULT_COMPACTION_THRESHOLD = 0.85`；`:36-44` `resolveCompactionPolicy`：`threshold=false` → 关闭 | 阈值是"预算占比"，不是 token 数 |
| 溢出误判阈值 0.8 | `overflow.ts:13`：`OVERFLOW_PRESSURE_RATIO = 0.8`；`:255` `ratio >= OVERFLOW_PRESSURE_RATIO` | provider 报"400/bad request"这类无原因错误时，只有接近满预算才当作溢出 |

配置结构（`librechat.yaml`）：

```yaml
summarization:
  enabled: true
  provider: "openAI"
  model: "gpt-4o-mini"
  trigger: { type: token_ratio|remaining_tokens|messages_to_refine, value: ... }
  prompt / updatePrompt
  reserveRatio
  maxSummaryTokens
  contextPruning: { enabled, keepLastAssistants, softTrimRatio, hardClearRatio, minPrunableToolChars }
  retainRecent: { turns: 2, tokens: 2000 }
  compaction: { threshold: 0.85, overflowRecovery: true }
```

证据：schema 在 `packages/data-provider/src/config.ts:5405-5463`（`summarizationTriggerSchema` / `contextPruningSchema` / `retainRecentConfigSchema` / `compactionPolicySchema` / `summarizationConfigSchema`）；示例在 `librechat.example.yaml:1950-1963`（含注释 `Compact before a model call once the prompt fills this share of the context budget`）。

### 2.2 是否真有压缩：一条分级流水线

**有，而且是多级**。SDK 官方文档把流程写得很清楚（`docs/summarization-behavior.md:5-20`、`:30-45`、`:60-92`）：

| 阶段 | 行为 | 证据（文档 / 代码） |
| --- | --- | --- |
| 1. 预算切分 | `maxContextTokens - reserve(5%) = pruningBudget`；再减 `instructionTokens`（system + tool schemas）= 可用消息预算 | 文档 `:32-45`；代码 `AgentContext.ts:2656-2664` |
| 2. fit-to-budget | 每轮按"最宽的并行工具交换"确定一个会锁定的 tier，把工具结果与工具调用入参截到能装下 | 文档 `:60-68` |
| 3. 80% 观察掩蔽 | 只掩蔽**已被消费**的 ToolMessage（后面存在有实质文本的 AI 消息），压到新 cap 的 10%（下限约 300 字符）；AI 消息永不掩蔽；未被消费的最新工具结果保持原样 | 文档 `:22-28`、`:168-180` |
| 4. 裁剪 | `getMessagesWithinTokenLimit` 从最新往回装，装不下的成为 `messagesToRefine` | 文档 `:69-73`；SDK `src/messages/prune.ts:863`、`:3280` |
| 5. 触发判断 | `shouldTriggerSummarization`：无 trigger 时"只要有被裁掉的消息就摘要"；`token_ratio` 用 `1 - remaining/max >= value`（优先用 pre-prune 数值）；`remaining_tokens` 用 `<= value`；`messages_to_refine` 用条数 `>= value` | SDK `src/summarization/index.ts:74-161` |
| 6. 全量压缩 | 把**整段对话（未掩蔽的原始内容）**交给摘要模型，产出一份结构化 checkpoint；随后图状态被整体清空（`createRemoveAllMessage()`），不留任何消息 | 文档 `:80-90` |
| 7. 重新注入 | 下一轮以 `[SystemMessage(instructions), HumanMessage(summary)]` 重新开始 | 文档 `:92-105`、`:139-148` |
| 8. 溢出恢复 | provider 拒绝 → 若压力 ≥0.8 则打上 `CONTEXT_OVERFLOW` → SDK 压缩并**重试一次**；每次 run 只允许一次模型标记，避免循环 | `overflow.ts:174-270`；文档未见（代码新增） |

触发时机还有一层：`createThresholdClaim` 在**每次模型调用边界**检查，一次 run 最多 claim 一次；`boundary !== 'model'` 或 `ratio < threshold` 或 `overhead >= threshold` 都返回 false（`overflow.ts:59-77`）。"overhead"是 instructions + tool schemas 占预算的比例（`overflow.ts:112-131`）。

**关闭摘要时**：同一套掩蔽继续生效，再叠加"压力分档的 fading tier"（85% 再多降一档、90% 两档、99% 四档，预算按 1/2、1/4、1/16 递减），然后由裁剪直接丢掉最旧消息，并做孤儿修复（`docs/summarization-behavior.md:110-133`）。这就是 LibreChat 的"message trimming"——**有，且是摘要关闭时的兜底**。

### 2.3 token 计数

| 结论 | 证据 |
| --- | --- |
| 本地计数用 bundled tokenizer（`ai-tokenizer`），只有两种编码：`o200k_base` / `claude` | SDK `src/utils/tokens.ts:10`、`:947-952`：`encodingForModel` 按模型名是否含 `claude` 选择 |
| 宿主计数器与接收方编码不一致时，退回 bundled counter（避免跨厂商低估 CJK） | `src/summarization/node.ts:476-501`（注释明确举例：Claude agent 在 GPT 首 agent 的 run 里会被错算 1.9x） |
| 与 provider 实际计数有校准比 `calibrationRatio`，跨 run 通过 `contextMeta` 持久化 | 文档 `:47-58`；`run.ts:2790` 附近参数注释 |
| 溢出信号里的估算有字符兜底 | `overflow.ts:283-292`：`Math.ceil(text.length / 4)` |
| 旧版 BaseClient 有一套 OpenAI cookbook 式计数（每消息 3 tokens、每 name 1 token） | `api/app/clients/BaseClient.js:1515+` |

【I】字符兜底只在"没有 tokenCounter"或计数器抛错时使用，正常路径是 tokenizer + 校准比。

### 2.4 保留什么：最近消息 / SYSTEM / 工具配对

| 结论 | 证据 |
| --- | --- |
| 默认保留最近 **2 个 user 回合** | SDK `src/messages/recency.ts:16`：`DEFAULT_RETAIN_RECENT_TURNS = 2`；`:292-296` `splitAtRecencyBoundary` 的 `turns` 默认 |
| 默认 token 上限 `min(16000, 16% * maxContextTokens)` | `node.ts:1570-1585`：`retainRecent == null` 时 `Math.min(DEFAULT_RETAIN_RECENT_TOKENS=16000, max(1, floor(maxCtx*0.16)))`；SDK `input.ts:10` |
| 回合按"user 消息开头、含其后的 AI 与工具结果"切；**provider 原生的、只含工具结果的 user 消息不另起回合**，避免把工具结果与调用拆开 | `recency.ts:31-48`（`Provider-native HumanMessages containing only tool results remain in the current turn`） |
| 工具密集历史有"回合内回退"：按配对平衡从最早保留回合内部再切；预算取 `retainTokens`（≈窗口 16%，上限 16000） | `recency.ts:17` `DEFAULT_INTRA_TURN_RETAIN_RATIO = 0.16`；`:75-92` |
| 超大单条 user 消息不允许被回合内回退切掉 | `recency.ts:55-62`（注释 `A lone oversized user message is never eligible for that fallback`） |
| system/instructions 从不进入摘要输入 | `node.ts:1717-1742`：先比较 `instructionOverhead >= maxCtx`，超了直接跳过（手动压缩抛 `instructions_exceed_budget`）；摘要只处理 `messagesToRefine`/head |
| 摘要输入里保留原始（未掩蔽）工具结果 | 文档 `:80-84`（un-masked originals from the snapshot） |
| 摘要 prompt 明确要求"工具结果即事实、不要二次判断；显示截断只是上下文管理造成的显示假象" | `shared.ts:36-71`（`Don't second-guess or fact-check anything you did, your tool results reflect exactly what happened...`） |
| 新摘要按"旧摘要 + 本轮"合并，要求保持长度、压缩旧细节 | `shared.ts:74-89`（update prompt）、`:119-137`（`<previous-summary>` 注入） |

### 2.5 摘要产物与 prompt 组装

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 摘要请求 = 原对话 + 末尾追加一条 **HumanMessage** 指令（不是 system） | SDK `node.ts:1239`、`:2599`：`messages: [...history, new HumanMessage(instruction)]` | 好处：不依赖 provider 支持多个 system，也不会被 system 优先级规则改写 |
| 摘要正文包装成 `<summary>…</summary>` + 固定"这是你自己写的 checkpoint"指令，作为 **HumanMessage** 注入 | `shared.ts:13-33`：`SUMMARY_CARRIER_INSTRUCTION`、`buildSummaryCarrierText`；`node.ts:480`：`new HumanMessage(buildSummaryCarrierText(summaryText))` | 摘要 token 计数按**包装后**的文本量（`node.ts:476-501`），不是正文 |
| 运行中压缩后图状态清空，下一轮是 `[System, Human(summary)]` | 文档 `:92-105` | 摘要占用消息预算，不占 instruction 预算 |
| 跨 run 的 `initialSummary` 走 **system prompt**（`buildInstructionsString`） | 文档 `:139-148`、`:155-160` | 与运行中注入是两条不同路径 |
| `formatAgentMessages` 在摘要边界前丢弃消息；边界所在消息只保留 summary 之后的部分 | SDK `src/messages/format.ts:2985-3017`（`applySummaryBoundary`，`messageIndex < boundary → null`，边界消息 `content.slice(contentIndex+1)`） | 这就是"读取时截断"的实现 |
| 旧客户端读取同样在 checkpoint 处截断，并把 legacy `summary` 行当 system 消息 | `api/app/clients/BaseClient.js:1268-1315`（`getMessagesForConversation({ summary: true })`）；`packages/api/src/agents/compaction.ts:63-84`（`resolveCheckpointMessage`：`role: 'system'` + `summaryTokenCount`） | 新老两套读法都"停"在 checkpoint，而不删行 |

### 2.6 DB 是否被修改

**是**，但**不删除原始消息**：

| 结论 | 证据 |
| --- | --- |
| 摘要作为消息内容的一部分持久化（`summary` content part），并兼容旧字段 `summary` / `summaryTokenCount` | `packages/data-schemas/src/schema/message.ts:45-60`（`tokenCount` / `summaryTokenCount` / `summary`）；`ContentTypes.SUMMARY = 'summary'`（`packages/data-provider/src/types/runs.ts:14`，摘要 part 类型见 `types/content.ts:220`） |
| 客户端读取显式排除 `summaryTokenCount`（服务端专用） | `packages/data-schemas/src/methods/messageSelect.ts:9`：`'-summaryTokenCount'` |
| 读取在 checkpoint 处停止/切片，原行仍在库 | `compaction.ts:63-84`（sliced row 丢弃 `tokenCount`）；`BaseClient.js:1290-1315` |
| 手动压缩是"挂在分支叶子上的 summarize-only 轮次"，叶子行本身不改 | `client/src/hooks/Chat/useCompactConversation.ts:31-37`；`api/app/clients/BaseClient.js:518-560`（`getCompactionAnchor`：`The row stays in history untouched`） |
| 前端把摘要渲染成"会话已摘要"卡片 | `api/server/controllers/agents/callbacks.js:748-760`（注释提到 reload 后 `Conversation summarized`） |

### 2.7 失败与超限行为

| 场景 | 行为 | 证据 |
| --- | --- | --- |
| 摘要返回空文本 | `validateSummaryResponse` 只拒绝"空文本 **且** 带 tool_calls"的情形（`ToolOnlySummaryError`）；纯空文本不在此函数拒绝，由调用方决定重试/失败 | `node.ts:2233-2261` |
| 只返回推理内容 | 抛 `ReasoningOnlySummaryError` | `node.ts:2235`、`:2260-2270` |
| 摘要输入过大 | `boundSummarizationInput` 先压工具输出，再按预算裁；仍不行抛 `SummarizationInputTooLargeError` | `input.ts:14-60` |
| provider 报错 | 主 provider 失败 → fallback provider；全部失败 → **机械 stub**（不发 LLM，只记工具名/条数） | 文档 `:107-112`；`node.ts:928-946`、`:1280-1310` |
| 手动压缩失败 | 持久化为 `COMPACTION_FAILED` typed failure；跳过原因有 `disabled` / `exhausted` / `instructions_exceed_budget` / `nothing_to_summarize` | `compaction.ts:115-133`；`shared.ts:139-159` |
| 溢出（provider 拒绝） | 压力 ≥0.8 时标记 `CONTEXT_OVERFLOW`，压缩后重试一次；同一 run 不重复标记 | `overflow.ts:174-270` |
| instructions+tools 已超预算 | 跳过摘要（自动路径只记日志；手动路径抛错） | `node.ts:1717-1742` |
| 摘要一直失败 | 用 `markSummarizationTriggered` 记录状态，避免同一状态反复触发 | `node.ts:1680-1700`（注释 `Stopping here bounds that loop`） |

### 2.8 多实例 / 后台 run

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 排队压缩写进 job store（Redis），带 `providerExecutionId` 做拥有者校验 | `packages/api/src/agents/queuedCompaction.ts:24-64`；`api/server/routes/agents/index.js:792-804`（`POST /chat/compact` → `handleQueuedCompactionRequest(..., GenerationJobManager.getJobStore(), ...)`） | 跨副本可排队，但只有持有该 run 的执行者会 claim |
| 每次 run 只允许一次阈值压缩；`claim` 在 model 边界 | `overflow.ts:59-77`（`The SDK honors one claim per run`） | 后台/长 run 不会被反复压缩 |
| 溢出恢复的标记只对"当前 run 的模型调用"生效，避免影响其他并发调用 | `overflow.ts:236-268`（`calls` Map 按 runId，`MAX_TRACKED_CALLS=32`） | 进程内状态；多副本各自独立 |
| 排队压缩的 claim 只在 `terminal`（结束）或下次 model 边界发生 | `queuedCompaction.ts:52-62` | 用户点"压缩"时若正在流式，压缩会等一个边界 |

### 2.9 标题摘要 vs 上下文摘要

**两者都有，且完全独立**：

| 能力 | 入口 | 是否影响模型输入 |
| --- | --- | --- |
| 会话标题 | `titleConvo`（`api/server/controllers/agents/client.js:6117+`），由 `titleConvo` / `titleModel` / `titleEndpoint` 控制（`librechat.example.yaml:1670-1671` 等） | 否，只写标题 |
| 上下文摘要 | `summarization` 配置 + 阈值 claim + 手动压缩 | 是，改变后续请求的消息数组 |

【E】因此"LibreChat 只有标题摘要"的说法不成立。

---

## 3. Open WebUI

### 3.1 设置面：阈值、cap、保留比例、模型级覆盖

| 结论 | 证据 |
| --- | --- |
| 总开关默认**关闭** | `backend/open_webui/config.py:2329`：`ENABLE_CONTEXT_COMPACTION = os.getenv('ENABLE_CONTEXT_COMPACTION', 'False').lower() == 'true'` |
| 绝对阈值默认 80000 tokens | `config.py:2344`：`CONTEXT_COMPACTION_TOKEN_THRESHOLD = int(os.getenv(..., '80000'))` |
| cap 默认空（运行时等于阈值）；保留比例默认 40，夹在 10–50 | `config.py:2346-2355`；`context_compaction.py:256-266`（`_clamp_retention_percentage`） |
| 压缩用的模型可单独配置，否则用当前模型 | `config.py:2327`：`CONTEXT_COMPACTION_MODEL`；`context_compaction.py:467-473`：`compaction_model_id = context_compaction_model if ... in models else model_id` |
| 模型可以在自己的参数里设 `compact_token_threshold`，但被全局 `token_cap` 截断 | `utils/payload.py:115`、`:171`（参数类型映射）；`main.py:1217`、`:1233-1234`（model_info 覆盖）；`context_compaction.py:268-271`：`min(configured_threshold or global_threshold, global_cap)` |
| 配置优先从 DB 读（管理员可改），env 只是默认 | `context_compaction.py:234-250`：`Config.get_many('chat.context_compaction.enable', ...)`；`config.py:3400-3405` 把这些 key 注册为可持久化配置 |
| 与模型窗口（`num_ctx`/`context_length`）无联动 | `num_ctx` 仅在 `utils/misc.py:1194`、`utils/payload.py:257` 作为 Ollama 参数映射；`context_compaction.py` 不读它 |

【I】所以 Open WebUI 的"感知上下文"是一个**全局绝对阈值**，不是"模型窗口的百分比"。管理员要按最坏情况（最小窗口的模型）设阈值。

### 3.2 是否真有压缩：split → summarize → checkpoint

**有**。核心文件 `backend/open_webui/utils/context_compaction.py`（673 行），入口在请求处理链 `process_chat_payload` 里。

| 步骤 | 行为 | 证据 |
| --- | --- | --- |
| 1. 拆 system | 只有**消息数组第 0 条**是 system 时摘出来单独保留，其余进入压缩判断 | `context_compaction.py:83-86`（`system_messages = [messages[0]] if messages[0].role == 'system'`） |
| 2. 应用已有 checkpoint | 找到最近一条带 `contextSummary` 的消息（或 tool-loop 输出里的 `open_webui:context_compaction` 标记），把消息数组截到它为止，并返回摘要文本 | `:346-418`（`_apply_latest_summary_checkpoint`） |
| 3. 估 token 并判断阈值 | `_estimate_request_tokens(messages, system_prompt, summary) <= token_threshold` → 不压缩 | `:93-95` |
| 4. 找边界 | 按保留比例切尾；边界必须落在 user 消息或 assistant 的 `tool_calls` 批次上 | `:438-454`（`_find_compaction_boundary`） |
| 5. 生成摘要 | 用压缩模型对"被切掉的整段"生成摘要（见 3.5） | `:456-585`（`_generate_summary`） |
| 6. 写 checkpoint + 发事件 | **仅当边界消息是 user 且会话已保存**时，把摘要写到该消息的 `contextSummary`，并通过 socket 事件通知前端；否则摘要只用于本次请求 | `:128-163`（写入条件在 `:136`） |
| 7. 组装新请求 | `[...system, ...保留尾部]`，再把 `[CONVERSATION SUMMARY]` 作为 system 消息**追加到末尾** | `:165`（返回 `[*system_messages, *split.messages], new_summary, split.compacted`）；`middleware.py:3350-3353` |

边界算法（`_find_compaction_boundary`，`:438-454`）：

```
keep_count = max(2, len(messages) * retention_percentage // 100)
target     = max(1, len(messages) - keep_count)

若存在 role == 'tool' 的消息：
    boundaries = [assistant 且带 tool_calls 的下标][1:]          # 跳过第一个
否则：
    boundaries = [role == 'user' 的下标][1:]                     # 跳过第一个
    target = max(target, min(boundaries, default=0))             # 至少保留"下一个 user 回合"

返回 reversed(boundaries) 中第一个 <= target 的下标，找不到则 0
```

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 工具场景的边界是"assistant 的 tool_calls 消息"，保证一组 call/result 与其后的图片消息不被拆开 | `:441-447` 注释 `Keep each call/result batch and its following image messages together` | 【I】边界落在 call 上，意味着该 call 及其全部 result 都在"保留尾部"里 |
| 非工具场景至少保留一个完整 user 回合 | `:448-451` | 防止把最后一条 user 与其回复拆开 |
| 用户消息被跳过第一个作为边界 | `[1:]` | 【I】第一条 user 通常已在更早的 checkpoint 里；若历史很短则 `boundaries` 为空 → 返回 0 → 不压缩（`split_messages` 还会检查 `messages[:boundary]` 非空） |
| 保留比例是"条数百分比"而不是 token 百分比 | `len(messages) * retention_percentage // 100` | 【I】一条超长消息会让实际保留的 token 远超预期 |

### 3.3 token 计算

| 结论 | 证据 |
| --- | --- |
| 优先用"最后一条带 usage 的回复所报告的 tokens"，再加其后消息的估算 | `context_compaction.py:420-435`：`_estimate_request_tokens` 从后往前找 `_reported_tokens`，`return tokens + _estimate_messages_tokens(messages[idx+1:])` |
| 没有任何 usage 时：`system 估算 + summary 估算 + 全部消息估算` | `:435` |
| 估算规则：每条消息 +4；图片 +1000；其余按 `len(text)//4`（至少 1）；output 元数据键被排除、base64 data URI 被剥离 | `:623-646`、`:648-657`、`:660-673`、`:35-44`、`:26-27` |
| usage 口径兼容 prompt_tokens / prompt_eval_count / input_tokens 与 completion/output/eval 计数 | `:273-288` |
| 没有 tokenizer，也没有校准比 | 全文件无 tiktoken 依赖；`_estimate_tokens` 即 `len//4` |

【I】因此这套判断对中文/代码/JSON 会系统性偏离（CJK 通常 1 字 ≈ 1–1.5 token，`len//4` 明显低估），这是它在小窗口模型上"阈值没到但已经溢出"的根因之一。

### 3.4 保留什么：SYSTEM / 工具 / 尾部

| 结论 | 证据 |
| --- | --- |
| system 只保第 0 条，且不参与摘要 | `:83-86` |
| 摘要注入是**追加一条新的 system 消息**在末尾（`append=True`），不是替换原 system | `middleware.py:2521-2526`、`:3350-3353`；`add_or_update_system_message(..., append=True)` |
| 被压缩的消息从**本次请求**中移除（原始消息行不删） | `middleware.py:3338-3348`：`form_data['messages'] = [m for m in ... if id(m) not in compacted_ids]` |
| 工具调用在摘要 prompt 里以 `[TOOL CALLS] {json}` 形式拼进 content（因为文本格式化会丢工具名/参数） | `context_compaction.py:495-510` |
| 发送前再做一次工具配对净化：未被配对的 assistant tool_calls 被删除、未被配对的 tool 消息被删除 | `middleware.py:2329-2347`（`sanitize_tool_pairs`） |
| 摘要生成时把"保留的最近消息"也一起给模型看（`{{RECENT_MESSAGES}}`），避免摘要与保留段脱节 | `:47-73`（默认 prompt 的三个占位符）、`:523-535`（渲染） |

### 3.5 摘要生成：模型、prompt、缓存友好路径、失败兜底

| 结论 | 证据 |
| --- | --- |
| 默认 prompt 要求：保留决策/偏好/约束、文件与工具结果、当前任务与下一步；不编造 | `context_compaction.py:47-73` |
| prompt 有三个可变区：`{{PREVIOUS_SUMMARY}}`、`{{COMPACTED_MESSAGES}}`、`{{RECENT_MESSAGES}}` | 同上；`:526-535` |
| **缓存友好路径**：当压缩模型 == 当前模型、且边界前缀在请求里唯一时，直接把**原始请求消息** + 一条"从某前缀开始之前/之后"的 user 指令发出去，让 provider 的 prompt cache 命中 | `:537-570`（`Replaying the chat request unchanged lets the provider read the history from its prompt cache`） |
| 缓存路径失败/不适用时，退化为"单条 user prompt + 渲染后的模板" | `:572-580` |
| 摘要响应为空时，退化为**确定性摘录**：`- role: content[:500]` 逐条拼接，截断到 4000 字符 | `:582-585` |
| 响应里若是 `tool_calls` 只有、没有文本，`_response_text` 返回空 → 走上面的兜底 | `:595-620`（`if message.get('tool_calls'): return ''`） |
| 没有"摘要必须是散文/不能是标记"的校验 | 全文件无对应校验 |

【E】+【I】社区在 v0.13.5 报告过"把 tool-call 标记当摘要存下、永久丢掉上下文"（`https://github.com/open-webui/open-webui/issues/35474`，2026-12-01）。在本次 commit 的代码里，**纯 tool_calls 响应**已被 `_response_text` 判空并走兜底；但"文本里夹带工具标记"仍不会被拒。该 issue 未在本地复现，仅作外部线索。

### 3.6 prompt 组装与 DB

| 结论 | 证据 |
| --- | --- |
| 组装结果 = `[system] + 保留尾部`，再加一条末尾 system：`[CONVERSATION SUMMARY]\n...` | `middleware.py:3350-3353`；`:2523-2526`（filter 路径同样） |
| 压缩在**模型调用前**发生；被压缩消息从本次请求移除 | `middleware.py:2505-2530`（filter/pipeline/legacy 路径立即压）、`:3315-3355`（普通路径延后到消息处理完再压） |
| DB 写入：checkpoint 消息的 `contextSummary` + `contextSummaryReplyId`，条件是边界消息 `role == "user"`、有 message id、且会话已保存 | `context_compaction.py:133-141`：`if checkpoint.get('role') == 'user' and is_saved_chat_id(chat_id) and checkpoint_message_id: await Chats.upsert_message_to_chat_by_id_and_message_id(...)` |
| 手动压缩也用同一字段 | `:222`：`upsert(..., {'contextSummary': new_summary, 'contextSummaryReplyId': None}, touch=False)` |
| 存储层有对应列 | `backend/open_webui/models/chat_messages.py:199`：`context_summary = Column(Text, nullable=True)`；序列化映射 `:425`：`'context_summary': 'contextSummary'` |
| tool-loop 期间摘要还会写进输出标记 | `context_compaction.py:341-410`（`open_webui:context_compaction` 项，含 `call_id`/`summary`） |
| 前端显示"已压缩"标签，不删消息 | `src/lib/components/chat/Messages/ResponseMessage.svelte:799-800`、`UserMessage.svelte:200-201`；事件更新在 `Chat.svelte:2122-2124` |
| 原始消息不删除 | 未被压缩路径移除；`compact_chat_branch` 只读 `messages_map` 并写 checkpoint |
| `chats.summary` 列存在，但在当前后端路由/服务里**未找到写入点**（只出现在模型定义与迁移中） | `models/chats.py:217`、`:271`、`:356`；对 `backend/open_webui`（排除 `migrations/`、模型定义）grep `summary` 未命中写入 |

【I】`chats.summary` 更像是历史遗留/预留字段；真正的上下文摘要用 `contextSummary`。这一点建议后续用运行时确认（见 §7）。

### 3.7 失败与超限

| 场景 | 行为 | 证据 |
| --- | --- | --- |
| 摘要模型报错（缓存路径） | 捕获异常 → `response = None` → 走普通 prompt 路径 | `:566-568` |
| 摘要模型报错（普通路径） | 异常向上抛 → `compact_history` 抛 → `middleware` 捕获并 `log.exception('Context compaction failed; continuing with full chat history')` | `middleware.py:2511-2529`、`:3348-3349` |
| 摘要为空 | 确定性摘录兜底（每条 500 字、总 4000 字） | `:582-585` |
| 摘要模型不存在 | `raise ValueError('No available model for context compaction')` | `:474-475` |
| 压缩后仍然超模型窗口 | **没有二级裁剪**；请求带压缩后的历史直接发给 provider，溢出由 provider 报错 | 【E】代码里无"压缩后再裁剪"的分支 |
| 压缩原子性 | 先算边界、再调用模型、最后写 DB；模型调用失败时不会写 checkpoint（DB 不被改） | `:100-166` 的顺序 |
| 摘要质量 | 没有"摘要必须是散文"的校验；空串也会被写入（`parts` 为空时返回 `''`） | `:582-585` |

【I】最后一行是潜在缺陷：`_generate_summary` 的兜底是"逐条拼 content"，而带 tool_calls 的消息会先被拼上 `[TOOL CALLS]` 文本，所以"只有工具调用"不会产生空串；但如果 `compacted` 全部是既无 content、也无 tool_calls 的消息（例如纯图片/附件消息），`parts` 可能为空 → 返回 `''` → checkpoint 写入空摘要，下一次读取会把历史截到该 checkpoint。是否可触发取决于消息形态，未实测。

### 3.8 多实例 / 后台 run

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 压缩在**请求路径**里，每个实例各算各的 | `middleware.py:2505-2530`、`:3315-3355` | 两个并发请求可能各自生成一份摘要，后写覆盖先写；没有分布式锁 |
| 手动压缩端点用 Redis 活跃 run 集合做 409 拦截 | `routers/chats.py:1450-1467`：`if await has_active_runs(request.app.state.redis, id): raise 409 'Wait for the current response to finish before compacting.'` | 只保护手动路径 |
| tool-loop 期间摘要靠 `metadata['context_summary']` 传递 | `middleware.py:3355`：`metadata['context_summary'] = context_summary`；`context_compaction.py:92-93`：`summary = summary or metadata.get('context_summary')` | 同一请求内的多轮工具调用共享摘要 |
| 后台/其他实例的 run 不受本实例压缩影响 | 摘要写 DB；其他实例下次读 chat 时会看到 `contextSummary` | 【I】没有"通知其他实例"的机制，靠读时生效 |

### 3.9 标题摘要 vs 上下文摘要

**两者都有，且独立**：

| 能力 | 入口 | 是否影响模型输入 |
| --- | --- | --- |
| 会话标题 | `routers/system_model.py:162` `generate_title`（任务模型 `/api/task/...`） | 否 |
| 上下文压缩 | `context_compaction.py` + `middleware` | 是 |

【E】因此"Open WebUI 只有标题摘要"在 v0.14.0 不成立。更早版本是否具备该能力，本报告未核验。

---

## 4. 对照表（只对照事实）

| 维度 | LibreChat `0587a81` + SDK `4.2.27` | Open WebUI `v0.14.0` |
| --- | --- | --- |
| 是否有输入压缩 | 有：fit-to-budget → 80% 掩蔽 → 裁剪 → 摘要（或关闭摘要时的分档裁剪） | 有：阈值触发 → 按比例切尾 → 摘要 → checkpoint |
| 默认是否开启 | 摘要默认开启（`enabled !== false` 且 provider/model 可解析） | 默认**关闭**（`ENABLE_CONTEXT_COMPACTION=False`） |
| 触发阈值 | 预算占比，默认 0.85；另有 0.8 溢出误判 | 绝对 tokens，默认 80000；模型级 `compact_token_threshold`，被 cap 截断 |
| 预算口径 | `maxContextTokens - reserve(5%) - instructionTokens`；`maxContextTokens` 默认 32000 | 直接对"整段请求估算值"设阈值；无 5% reserve 概念 |
| token 计数 | bundled tokenizer（o200k_base/claude）+ provider 校准比 + 字符兜底 | 最后一条回复的 usage + `len//4` 估算；无 tokenizer |
| 保留策略 | 最近 2 个 user 回合 + token 上限（min(16000, 16% 预算)），工具密集时回合内配对平衡回退 | 保留条数的 40%（10–50 可调），边界在 user 或 tool_calls 批次 |
| SYSTEM | 不进摘要；instructions 单独计预算；超预算直接跳过 | 只保第 0 条 system；摘要作为新的 system 追加在末尾 |
| 工具配对 | 掩蔽只针对"已消费"的 tool 结果；摘要窗口按配对平衡；发送前孤儿修复 | 边界落在 tool_calls 批次；摘要 prompt 拼 `[TOOL CALLS]`；发送前 `sanitize_tool_pairs` |
| 摘要注入 | 运行中：`HumanMessage(<summary>…)`，图状态清空；跨 run：进 system prompt | 新 system 消息追加在消息数组末尾 |
| 摘要触发时机 | 模型调用边界（每次 run 最多一次）；另有手动/排队压缩 | 每次请求前；另有 `POST /chats/{id}/compact` 手动 |
| 是否改 DB | 是：`summary` content part / legacy 字段；不删行；读时截断 | 是：`contextSummary` + `contextSummaryReplyId`；不删行 |
| 摘要失败 | 类型化错误 + 重试 + fallback provider + 机械 stub；手动压缩持久化 typed failure | 确定性摘录兜底；整体异常则放弃压缩、带全量历史继续 |
| 超限后 | 溢出恢复（压缩+重试一次）；再失败报错 | 无二级裁剪；直接交给 provider |
| 多实例 | 排队压缩经 Redis job store + `providerExecutionId` claim | 无锁；仅手动端点用 Redis 活跃 run 做 409 |
| 标题生成 | `titleConvo` / `titleModel`，独立 | `generate_title` 任务模型，独立 |

---

## 5. 对本项目的可借鉴点（仅推断）

> 本项目 = Spring Boot(JDK21, H2) + Vue3 的单实例 agent 向导，SSE 推送。以下每条都先写“可直接验证的机制”，再写“映射到本项目的判断”。

| # | 借鉴点 | 依据 | 性质 |
| --- | --- | --- | --- |
| 1 | **把“预算计算”和“压缩策略”拆开**：预算 = 窗口 − 输出预留 − system/tools 开销；策略只拿“可用消息预算”做判断 | LibreChat `AgentContext.ts:2656-2664`、`initialize.ts:3110-3114`；Open WebUI 只有绝对阈值（反例） | 证据 + 推断 |
| 2 | **阈值用“比例”，并给一个“执行预留”**：0.85 在模型调用前触发，避免“刚好超一点”时每轮都压 | `overflow.ts:8`、`:59-77` | 证据 + 推断 |
| 3 | **两级降级**：先做无损/低损压缩（工具输出掩蔽、head+tail），再考虑摘要；摘要不可用时退回确定性裁剪 | LibreChat 流水线（文档 `:30-45`）；Open WebUI 摘要失败退回摘录 | 证据 + 推断 |
| 4 | **摘要要落在“消息”上而不是旁路表**：一条带标记的消息（`summary` part / `contextSummary`），读取时在 checkpoint 截断 | LibreChat `format.ts:2985-3017`；Open WebUI `context_compaction.py:346-418` | 证据 |
| 5 | **永不删除用户可见历史**：两家都只在“提供给模型的视图”里截断，DB 行保留 | LibreChat `BaseClient.js:1290-1315`；Open WebUI 只写 checkpoint | 证据 |
| 6 | **工具配对优先于“保留最近 N 条”**：边界必须按 call/result 批次对齐，且发送前做 orphan 修复 | LibreChat `recency.ts:31-48`；Open WebUI `:438-454` + `middleware.py:2329-2347` | 证据 |
| 7 | **system/instructions 不参与压缩**，但必须计入预算；instructions 本身超预算时，摘要无意义 | LibreChat `node.ts:1717-1742` | 证据 + 推断 |
| 8 | **摘要请求本身要能被缓存**：Open WebUI 的“原样重放请求 + 边界指令”是让 provider prompt cache 命中的实用技巧 | `context_compaction.py:537-570` | 证据 + 推断 |
| 9 | **失败要有确定性兜底，且绝不写入空摘要**：LibreChat 的机械 stub、Open WebUI 的 500 字摘录都可借鉴；但“空串写入 checkpoint”要显式禁止 | `node.ts:1280-1310`；`context_compaction.py:582-585`（反例） | 证据 + 推断 |
| 10 | **压缩动作要可排队、可 claim**：长 run 中不要并发压两次；用 job store 的一次性 claim 代替锁 | `queuedCompaction.ts:24-64`；`overflow.ts:59-77` | 证据 + 推断 |
| 11 | （反面）**不要照搬“摘要作为 HumanMessage / 作为末尾 system”而不评估指令优先级**：前者可能被后续 user 指令覆盖，后者可能被 provider 当成新指令；本项目应在自己的 prompt 模板里显式定义摘要段的位置和权威级别 | LibreChat `node.ts:480`；Open WebUI `middleware.py:3350-3353` | 推断 |
| 12 | （反面）**不要用 `len//4` 做预算判断**：Open WebUI 的估算对 CJK/JSON 会低估；本项目若已有 tokenizer，应统一用它并保留 provider 校准比 | `context_compaction.py:660-673`；LibreChat 文档 `:47-58` | 证据 + 推断 |

---

## 6. 证据 / 推断汇总

| # | 结论 | 证据 | 性质 |
| --- | --- | --- | --- |
| 1 | LibreChat 摘要默认开启、阈值 0.85、预算扣 5% reserve 与 instructions | `run.ts:1877-1888`；`overflow.ts:8`；`prune.ts:87`；`AgentContext.ts:2656-2664` | 【E】 |
| 2 | LibreChat 关闭摘要时仍有分档裁剪与孤儿修复 | `docs/summarization-behavior.md:110-133` | 【E】 |
| 3 | LibreChat 摘要注入：运行中 HumanMessage，跨 run system prompt | `node.ts:480`、`:1239`；文档 `:139-148` | 【E】 |
| 4 | LibreChat 保留最近 2 回合 / 16% token / 回合内回退 | `recency.ts:16-17`、`:292-296`；`node.ts:1570-1585` | 【E】 |
| 5 | LibreChat 读时在 checkpoint 截断、不删行 | `format.ts:2985-3017`；`BaseClient.js:1290-1315` | 【E】 |
| 6 | LibreChat 排队压缩经 job store claim | `queuedCompaction.ts:24-64`；`agents/index.js:792-804` | 【E】 |
| 7 | Open WebUI 压缩默认关闭、阈值 80000、保留 40%（10–50） | `config.py:2329`、`:2344-2355`；`context_compaction.py:256-266` | 【E】 |
| 8 | Open WebUI 边界在 user 或 tool_calls 批次 | `context_compaction.py:438-454` | 【E】 |
| 9 | Open WebUI 摘要写入 checkpoint 消息（仅 user 边界 + 已保存会话）、追加 system 到末尾 | `context_compaction.py:136-141`；`middleware.py:3350-3353` | 【E】 |
| 10 | Open WebUI 估算：usage + `len//4`，无 tokenizer | `context_compaction.py:420-435`、`:660-673` | 【E】 |
| 11 | Open WebUI 摘要失败退化为 4000 字摘录 | `context_compaction.py:582-585` | 【E】 |
| 12 | 两家都有独立标题生成，不等于上下文摘要 | LibreChat `client.js:6117+`；Open WebUI `routers/system_model.py:162` | 【E】 |
| 13 | Open WebUI `chats.summary` 列无写入点 | 模型定义 `models/chats.py:217`；backend grep 仅迁移/模型 | 【E】+【I】（建议运行时复核） |
| 14 | Open WebUI 并发请求可能重复压缩（无锁） | `middleware.py:2505-2530`、`:3315-3355`；无锁代码 | 【I】 |

---

## 7. NOT_RUN / 限制

1. **没有运行任何代码**：未启动 LibreChat（需 Mongo/Redis）或 Open WebUI（需 Python + Redis），也没有构造"跨阈值 → 压缩 → 下一轮"的实际请求。所有行为来自源码与官方文档。
2. **浅克隆**：两仓库均为 `--depth 1`，无法 `git blame`；LibreChat 的 tag `v0.8.9` 与 HEAD 的关系未验证；SDK 按 `4.2.27` tag 阅读（`package-lock.json` 锁定值），而 SDK 文档在 `main` 可能已变化（本报告引用的是 tag 内文档）。
3. **Open WebUI 的 `chats.summary` 写入点**只做了静态 grep，未做运行时追踪；结论“无写入点”需要一次真实压缩后查库确认。
4. **未验证社区 issue**（`open-webui#35474`，v0.13.5 报告“tool-call 标记被当摘要”）：本 commit 的 `_response_text` 已对纯 `tool_calls` 判空，说明至少该路径已覆盖；但“文本中夹带标记”的情形未实测。
5. **未验证多副本并发压缩**：LibreChat 的 claim 语义按代码与文档推断；Open WebUI 无锁是代码事实，但实际竞态窗口与影响未压测。
6. **未覆盖**：LibreChat 的 Assistants/Responses 端点、子代理各自的 compaction；Open WebUI 的 temporary chat、共享聊天、filter/pipeline 下压缩顺序的全部组合。
7. **未验证 tokenizer 差异的实际数值**：LibreChat 声称 `o200k_base`/`claude` 两种编码，Open WebUI 用 `len//4`；两者对中文/JSON 的偏差未做量化实验。
