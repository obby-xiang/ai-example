# 临时会话与 TTL 生命周期：Redis / LangGraph / CopilotKit / OpenAI / 开源 Chat UI 调研（2026-12-12）

> 场景锚点：C 端临时对话，入口级 24h 滑动过期；多实例；会话消息、摘要、checkpoint、stream、工具草稿需要同步续期与最终清理；活跃 run 有过期边界；业务任务/作业独立生命周期。
> 本文只读上游官方文档与官方源码，**不分析本项目代码或既有实现**；未运行任何 Redis、MongoDB、LangGraph、CopilotKit 或 OpenAI 实例。
> 标注约定：**【事实】** = 官方文档或固定 tag 源码原文；**【推断】** = 由事实组合出的判断；**【NOT_RUN】** = 本次未验证。

---

## 0. 元信息与证据分级

- 执行者：`agent-370`（DeepSeek/deepseek-flash）
- 目标 worktree：`<RESEARCH_WORKTREE>`
- 该 worktree HEAD：`42b0215878b569d5215a672f188aacb73430337d`
- 本文件：`docs/research/ai-temporary-dialogue-industry-2026-12-12/01-ephemeral-session-ttl.md`
- 抓取时间：2026-12-12（UTC+8）
- 源码固定版本：
  - LibreChat `v0.8.9`，commit `d4e85d2205c78413ee27d631d7e3b7313556f21d`
  - Open WebUI `v0.14.0`，commit `f8e9e6cef585b4bb83029d717ac4bef47ddb2a28`
  - Chainlit `2.12.0`，commit `0565fd0eccb915fce159929598b053ed79f6e0c9`
- 行号均为上述 commit 下 `raw.githubusercontent.com` 原文的行号；文档类页面没有稳定行号，只给章节锚点。
- 证据分级：
  - **事实**：页面/源码原话，附 URL 或 `路径:行号`。
  - **推断**：跨来源归纳，不能当作厂商承诺。
  - **NOT_RUN**：需要真实部署或压测才能确认的内容。

---

## 1. 结论摘要

1. **“入口 24h、关联数据稍长 TTL、访问节流后刷新全部 TTL”在本次样本中未被文档化为主流做法。** 本次调研的 7 组官方材料（Redis、LangGraph、CopilotKit、OpenAI、LibreChat、Open WebUI、Chainlit）中，没有任何一家把它写成默认模型；在本次样本里稳定出现的是另外三类：①**临时会话干脆不落库**（Open WebUI Temporary Chat）；②**按记录/按线程的 TTL 或保留窗口**（LibreChat `expiredAt` + MongoDB TTL、LangGraph `checkpointer.ttl/store.ttl`、OpenAI Responses 至少 30 天）；③**手动生命周期**（CopilotKit archive/delete、OpenAI Conversations 直到删除、Chainlit `delete_thread`）。【事实 + 推断】
2. **“滑动过期”确实存在，但粒度是“单条记录 / 单个 item”，不是“会话级多键同步”。** LibreChat 在**每次保存**时把该记录的 `expiredAt` 往后推；LangGraph 的 `store.ttl` 默认 `refresh_on_read=true`，读 item 就续该 item；LangGraph 的 checkpointer `delete` 策略则**明确不随活动续期**。本次样本的官方材料没有描述“一次访问按节流窗口刷新该会话全部关联键”。【事实】
3. **在本次样本中未发现 24h 默认值。** LibreChat 临时会话默认 **720h（30 天）**，可配 1–8760h；CopilotKit Intelligence 各计划为 **3/5/14 天/自定义**；OpenAI Responses 默认保留 **至少 30 天**。在本次样本中，24h 只见于厂商示例或用户显式配置（例如 LibreChat 示例 `temporaryChatRetention: 24`），不能据此断言行业默认。【事实 + 推断】
4. **厂商务必区分“数据 TTL”和“运行租约 TTL”。** CopilotKit 的线程锁是 Redis 锁：`lockTtlSeconds` 默认 20 秒、`lockHeartbeatIntervalSeconds` 默认 15 秒、上限 1 小时；锁续期靠 heartbeat，数据保留靠计划/手动删除。把 run 心跳当成会话数据续期，会得到“run 活着但用户没回来，数据永不结束”的副作用。【事实 + 推断】
5. **清理不能依赖 Redis keyspace notifications 的 `expired` 事件。** 官方明确：过期事件在“键被删除时”才产生，可能显著晚于 TTL 归零；Pub/Sub 是 fire-and-forget；Cluster 下事件按节点产生，需逐节点订阅。它适合观测，不适合作为唯一清理事实源。【事实】
6. **对本场景的推荐方向**：以“最后一次真实用户活动”为唯一根时钟，所有关联键携带由该时钟推导的 TTL；续期只做**单调延长**（`EXPIRE ... GT`；前提是键已有 TTL，`GT` 不会给裸键补 TTL），按会话级节流窗口最多一次；所有键用同一 hash tag 落同一 slot；删除/清理用 guard + 代次/fence，禁止续期复活已删除数据；活跃 run 只续自己的短租约（并有硬上限），不把会话 TTL 无限拉长。具体模型见 §8。

---

## 2. 范围与方法

覆盖对象与问题：

| 对象 | 关注点 |
|---|---|
| Redis 官方 | `EXPIRE`/`PERSIST` 语义、过期执行方式、复制/AOF、keyspace notifications、Cluster 多键约束 |
| LangGraph / LangSmith Deployment | checkpoint 与 store 的 TTL 配置、delete/keep_latest 策略、读续期、清扫周期、是否回溯 |
| CopilotKit Intelligence | thread 的 archive/delete、replay、run 锁 TTL、计划级保留期、临时交互建议 |
| OpenAI | Responses 应用状态至少 30 天、Conversations/items 的删除语义、ZDR 与保留例外 |
| LibreChat | 临时会话保留、`expiredAt` + MongoDB TTL、逐条记录续期、文件清扫 |
| Open WebUI | Temporary Chat 不落库的实现、是否存在 TTL、手动删除的级联范围 |
| Chainlit | 数据层 `delete_thread`、级联与文件删除、是否有 TTL、项目维护状态 |

方法：官方文档用 WebSearch/FetchURL；源码用 `raw.githubusercontent.com` 固定 tag/commit 拉取后 `grep -n`/`sed -n` 定位。**未**把训练记忆当作依据；无法从官方材料确认的，统一进 §9 证据缺口。

---

## 3. Redis 官方：TTL 原语与过期事实

### 3.1 EXPIRE / PERSIST 的确定性语义【事实】

来源：[EXPIRE](https://redis.io/docs/latest/commands/expire/)、[PERSIST](https://redis.io/docs/latest/commands/persist/)

- `EXPIRE key seconds [NX | XX | GT | LT]`；`NX/XX/GT/LT` 自 **Redis 7.0.0** 加入。
  - `NX`：仅当键没有过期时间时设置。
  - `XX`：仅当键已有过期时间时设置。
  - `GT`：仅当新过期时间**大于**当前值才设置；**非 volatile 键在 GT 语义下视为无限 TTL**。
  - `LT`：仅当新过期时间小于当前值才设置；非 volatile 键同样视为无限。
- `EXPIRE` 只改变 TTL，不改变值；`INCR`、`LPUSH`、`HSET` 这类“改值不换键”的操作**不会清除 TTL**；`DEL`、`SET`、`GETSET`、`*STORE` 会清除或重置 TTL。
- `PERSIST` 移除 TTL，把键变回持久键；键不存在或本就没有 TTL 时返回 0。
- `RENAME` 会把 TTL 带到新键名。
- 非正 TTL（或已过去的 `EXPIREAT`）会**删除键**，此时产生的是 `del` 事件，不是 `expired` 事件。

【推断】对“同一会话多键续期”，`GT` 是最贴合的原语：它天然避免“旧实例用更短 TTL 把新实例刚延长的键又缩短”的回退问题。但必须注意：无 TTL 的键在 `GT` 语义下被视为**无限 TTL**，有限的新 TTL 不可能“大于无限”，因此 `EXPIRE key <finite> GT` 会**返回 0 且不设置**——裸键会一直保持永久，而不是被静默补上 TTL。所以必须显式检测并修复裸键，坚持“创建即带 TTL”的不变量。

### 3.2 过期如何执行：不是精确定时器【事实】

同页 “How Redis expires keys” 与 “How expires are handled in the replication link and AOF file”：

- Redis 用两种方式过期：**访问时惰性删除**，以及**后台增量随机抽样**清理那些再也不会被访问的键。
- `expired` 事件在键**被删除时**产生；若键很少被访问、TTL 键很多，TTL 归零与实际删除之间**可能有明显延迟**。
- 键过期时，master 会合成一条 `DEL` 写入 AOF 并传播给 replica；**replica 不独立过期**，而是等 master 的 `DEL`。replica 被提升为 master 后，才按自身保存的过期元数据独立过期。
- Cluster 只支持 database 0。

【推断】
- “24h 到期”在 Redis 语义下是“**至少** 24h 后、且在被访问或被抽样时删除”，不是“24h 整点消失”。对账、审计、合规口径必须按“TTL 到期 + 实际删除”两段描述。
- 多实例部署下，过期删除由 master 驱动；读写分离时，replica 可能短暂返回已到期但尚未收到 `DEL` 的键。会话存在性判断应读 master，或接受这一短暂窗口。

### 3.3 Keyspace notifications：可观测，不可当清理事实源【事实】

来源：[Redis keyspace notifications](https://redis.io/docs/latest/develop/pubsub/keyspace-notifications/)

- 默认关闭；需配置 `notify-keyspace-events`，至少包含 `K` 或 `E`；`x` 表示 expired 事件。
- Pub/Sub 是 **fire and forget**：订阅端断线重连期间的事件**全部丢失**。
- `expired` 事件“在键被 Redis 删除时产生，而不是 TTL 理论归零时产生”，因此**不保证在 TTL=0 的时刻送达**；键多且少访问时可能显著延迟。
- Cluster 下事件**不广播**到所有节点，是 **node-specific**；要收全量事件必须逐节点订阅。

【推断】清理正确性不能建立在“收到 expired 事件”上；事件只能用于指标、告警和“补偿清扫”的触发器。真正的清理应由**幂等 sweeper + 到期索引/扫描**兜底。

### 3.4 Cluster 多键约束：续期“全部关联键”的硬边界【事实】

来源：[Redis cluster specification](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)

- 多键操作要求所有 key 落在同一 hash slot；Cluster 提供 **hash tags**：key 中含 `{...}` 时只对花括号内子串做 CRC16 取模，从而强制同槽。
- Cluster 只有 database 0。

【推断】“一次访问刷新该会话全部 TTL”在 Cluster 下只有两条路：①所有会话键使用 `{sessionId}` 同槽，才能在一个 Lua/pipeline 里批量续期；②逐键发命令，接受部分成功与更高的 RTT。若采用 ①，同槽也意味着该会话的读写集中在一个分片，需要评估热点。

---

## 4. LangGraph / LangSmith Deployment：checkpoint 与 store 的 TTL

来源：[Configure TTL](https://docs.langchain.com/langsmith/configure-ttl)（LangSmith Deployment 的 `langgraph.json` 配置；页面未给出独立版本号，抓取日 2026-12-12）

### 4.1 `checkpointer.ttl`【事实】

```json
{
  "checkpointer": {
    "ttl": {
      "strategy": "delete",
      "sweep_interval_minutes": 60,
      "default_ttl": 43200
    }
  }
}
```

- `strategy`：`delete`（默认）或 `keep_latest`。
  - `delete`：TTL 到期删除**整个 thread**，包括全部 run 与 checkpoint 数据。
  - `keep_latest`：保留 thread 和最新 checkpoint，删除后续 run 不再需要的旧 checkpoint。
- `sweep_interval_minutes`：默认 5 分钟；`sweep_limit` 在 Agent server v0.8+ 限制单轮清扫线程数（默认 10000 / v0.12+，1000 / v0.8–0.11）。
- `default_ttl`：分钟；省略则 thread **默认不过期**。
- **关键语义**：
  - `delete` 的窗口“**从 TTL 被应用时开始，不随活动刷新**”。
  - `keep_latest` 的窗口“**在 run 结束或 thread state 更新时刷新**”。
- 全局 TTL 只对**新 thread** 生效；`delete` 策略**不回溯**已有 thread；`keep_latest` 在已有 thread 下次 run 结束/state 更新后才开始适用。
- 支持 per-thread `ttl: {strategy, ttl}` 覆盖默认值。

### 4.2 `store.ttl`【事实】

```json
{
  "store": {
    "ttl": {
      "refresh_on_read": true,
      "sweep_interval_minutes": 120,
      "default_ttl": 10080
    }
  }
}
```

- `refresh_on_read` 默认 `true`：通过 `get`/`search` 访问 item 会重置其过期计时；`false` 时只在 `put` 时刷新。
- `sweep_interval_minutes` 默认 5；`default_ttl` 为分钟（示例 10080 = 7 天），**只对配置部署后新建的 item 生效**，旧 item 不变。
- 运行时可对 `put` 传 `ttl`、对 `get/search` 传 `refresh_ttl` 覆盖。

### 4.3 对本场景的含义【推断】

- LangGraph 已经证明“**读续期**”是可产品化的（store 的 `refresh_on_read`），但它是**逐 item**、**无节流**的：每个 item 被读就续自己。这与“入口 24h、整会话关联键一起续”不是同一模型。
- checkpointer 的 `delete` 策略反而是**反例**：明确不随活动续期。官方没有掩盖这个风险——活跃 thread 若没有新 run/state 更新，会在 TTL 到点被整线程删除。选型时必须显式决定“活动是否续期”，不能假设平台会替你做。
- 清扫是**周期 + 上限**的批处理：到期与删除之间存在 `sweep_interval_minutes` 量级的延迟；对账要按“到期时间”和“实际删除时间”分开记录。

---

## 5. CopilotKit Intelligence：事件日志、archive/delete、计划保留期

来源：
- [Threads explained](https://docs.copilotkit.ai/intelligence/threads-explained)
- [Thread & History Lifecycle](https://docs.copilotkit.ai/threads-lifecycle)
- [Enterprise Intelligence 发布博客（2026-05-14）](https://www.copilotkit.ai/blog/copilotkit-enterprise-intelligence-platform)

### 5.1 生命周期操作【事实】

- thread 是 AG-UI 事件的持久容器；run 是线程内的一次执行；replay 从服务端事件日志构造。
- **Archive 是软删除**：thread 仍在存储中，只是从默认列表消失；可用 `includeArchived: true` 显示，可 unarchive 恢复。
- **Delete 是永久且不可逆**：thread 及其历史被整体删除。
- 两种操作都**没有内置确认对话框**，由应用自己实现。
- rename/archive/unarchive/delete 只作用于 CopilotKit Intelligence 的记录，**不会**改名/归档/删除原生框架（如 LangGraph checkpointer）里的数据；两层只靠 `threadId` 关联。
- 没有服务端持久层时（默认 in-memory runner），重启或换实例会丢失历史；“Durable replay requires a server-side store”。

### 5.2 计划级保留期【事实，但来源为博客】

博客列出的计划：

| 计划 | threads | retention | storage |
|---|---:|---|---:|
| Developer | 200 | **3 天** | 1GB |
| Pro | 5,000 | **5 天** | 10GB |
| Team | 25,000 | **14 天** | 100GB |
| Enterprise | 不限 | **自定义** | 自定义 |

同一博客称“Full breakdown on the pricing page”，但抓取日的 [定价页](https://www.copilotkit.ai/pricing) **没有列出 retention**。因此只能确认“厂商曾公开按计划给出 3/5/14 天/自定义保留期”，**不能**确认当前定价页仍一致。【事实 + 证据缺口】

### 5.3 活跃 run 的边界：锁 TTL + heartbeat【事实】

- 同一 thread 已有活跃 run 时，新 run 返回 **409 Conflict**；runtime 在 run 期间持有 **Redis-backed lock**。
- 可调参数：`lockTtlSeconds` 默认 **20**，最大 **3600**；`lockHeartbeatIntervalSeconds` 默认 **15**，最大 **3000**（50 分钟）。
- run 正常完成立即释放锁；TTL 是 runtime 崩溃未释放时的安全网。

【推断】这是“**运行租约短 TTL + 心跳续租**”的清晰范例：锁的续期只证明“进程还活着”，不证明“用户还在”。把它与会话数据 TTL 分开，是避免“后台 run 把临时会话变成长期存储”的关键。

### 5.4 对临时交互的建议【事实】

文档在“When threads are the wrong tool”中明确：**一次性/临时交互不要用 thread**，直接用不带 `threadId` 的 `CopilotChat`，消息留在前端状态或 localStorage。也就是说，CopilotKit 对“临时”的首选答案是**不持久化**，而不是“持久化 + 24h TTL”。

---

## 6. OpenAI：Responses 至少 30 天 vs Conversations 直到删除

来源：
- [Data controls](https://developers.openai.com/api/docs/guides/your-data)
- [Conversation state](https://developers.openai.com/api/docs/guides/conversation-state)

### 6.1 事实

- `/v1/responses`：应用状态在默认情况下（`store` 省略，或显式 `store=true`）保留 **至少 30 天**；`store=false` 可关闭。ZDR 组织下 `store` 一律按 `false` 处理。
- 后台模式（默认完成窗口）会把响应数据落盘约 **10 分钟**以便检索；音频输出应用状态保留 **1 小时**以便多轮。
- `/v1/conversations` 与 `/v1/conversations/items`：应用状态与滥用监控日志均为 **“Until deleted”**，且 **ZDR 不适用**（即启用 ZDR 也不能让 Conversations 免于保留）。
- 官方 conversation-state 页面明确：**“Conversation objects and items in them are not subject to the 30 day TTL. Any response attached to a conversation will have its items persisted with no 30 day TTL.”**
- 删除需要显式调用 API/控制台；没有自动 24h 过期。

【推断】OpenAI 把“单次响应”和“会话容器”分成两种保留语义：前者在默认/`store=true` 下保留**至少 30 天**后清理，后者**显式删除才消失**。这与“入口 24h 滑动”相反：会话容器是长期对象，临时性由产品层（或不创建 conversation）保证。

---

## 7. 开源 Chat UI 的实际清理实现

### 7.1 LibreChat：逐记录 `expiredAt` + MongoDB TTL 索引

官方文档：[Data Retention](https://www.librechat.ai/docs/configuration/data_retention)。源码固定 `v0.8.9` / `d4e85d2`。

**配置事实**（文档）：

- `interface.retentionMode`：`temporary`（默认）/`all`/`ephemeral`。
- `temporaryChatRetention`：小时，默认 **720（30 天）**，范围 **1–8760**；`generalChatRetention` 用于 `all` 模式；`retainAgentFiles` 控制 agent 资源文件是否豁免。
- `temporary`：只有用户标记为临时的会话在 `temporaryChatRetention` 后删除；普通会话不过期。
- `all`：每个会话/消息都带到期日，到期前仍在历史与搜索中可见。
- `ephemeral`：所有会话都临时，隐藏于历史/搜索，到期删除，客户端无法改回永久。
- **“The deadline is set when a record is saved. Each save of a conversation moves its deadline forward, so a chat in active use is not deleted. Each message keeps the deadline it got when it was saved.”**
- 删除由 **MongoDB TTL index on `expiredAt`** 完成，“usually within about a minute”；文件由 LibreChat 的周期 sweep 删除。
- 改模式/改时长**只影响之后保存的记录**，不重写既有 deadline。

**源码事实**：

| 位置 | 内容 |
|---|---|
| `packages/data-schemas/src/schema/convo.ts:400-402` | `expiredAt: { type: Date }` |
| `packages/data-schemas/src/schema/convo.ts:438` | `convoSchema.index({ expiredAt: 1 }, { expireAfterSeconds: 0 })` |
| `packages/data-schemas/src/schema/message.ts:322-324` | `expiredAt: { type: Date }` |
| `packages/data-schemas/src/schema/message.ts:337` | `messageSchema.index({ expiredAt: 1 }, { expireAfterSeconds: 0 })` |
| `packages/data-schemas/src/utils/tempChatRetention.ts:8,13,18` | 默认 `24*30` 小时；最小 1；最大 8760 |
| `packages/data-schemas/src/utils/tempChatRetention.ts:75-77` | `createTempChatExpirationDate = new Date(Date.now() + hours*3600*1000)` |
| `packages/data-schemas/src/methods/conversation.ts:2366-2398` | 保存/强制临时时补 `expiredAt`；`isTemporary` 转换与条件更新 |
| `packages/data-schemas/src/methods/message.ts:1266-1286` | 每条消息在保存时计算 `expiredAt`；`delete update.expiredAt` 后按模式重算 |

**判断**【推断】：

- LibreChat 的“滑动”是**写驱动**：保存会话把会话 deadline 后移；消息各自保留自己保存时的 deadline。它不是“访问驱动”，也不保证消息与会话同一时刻消失——因此文档要求历史/搜索先过滤已过期记录，再等 TTL 物理删除。
- 这正是“**关联数据 TTL 可以不同，但语义要能解释**”的实例：会话壳可能比最后一条消息活得久（或反之），产品层必须定义“部分过期”的展示与恢复行为。
- TTL 物理删除依赖 MongoDB 后台监控，**没有精确时点**；与 Redis 一样，清理对账要区分“到期”和“已删除”。

### 7.2 Open WebUI：Temporary Chat 不落库；没有聊天 TTL

来源：[Chat 文档](https://docs.openwebui.com/features/chat/)、源码 `v0.14.0` / `f8e9e6c`。

**文档事实**：

> “A temporary chat is not saved: it never appears in your chat list or search, and it is gone when you leave it.”

**源码事实**：

| 位置 | 内容 |
|---|---|
| `src/lib/utils/chatId.ts:3-16` | 临时会话 id 前缀 `temporary:`（兼容旧 `local:`）；`isTemporaryChatId` 判定 |
| `src/lib/components/chat/Chat.svelte:6111-6123` | `saveChatHandler` 在 `$temporaryChat` 为真时**不调用** `updateChatById` |
| `src/lib/components/chat/Chat.svelte:6126-6134` | 参数/控制保存同样跳过临时会话 |
| `backend/open_webui/routers/chats.py:1940-1990` | `DELETE /{id}`：先取消在途 LLM 任务，再删除 chat，并级联删除内部子 chat |
| `backend/open_webui/models/chats.py:2953-2991` | 删除 `AutomationRun` 关联、comments、`ChatMessage`、tags、`ChatViewState`、`Chat`、共享链接；**该路径没有删除文件存储** |
| `backend/open_webui/config.py:1011,2664-2665` | 只有 `ENABLE_KNOWLEDGE_FILE_RETENTION`、JWT/SESSION 过期；**没有聊天保留/TTL 配置** |

**判断**【推断】：

- Open WebUI 对“临时”的答案是**不持久化**：消息不写库，离开即消失；这不是 TTL 方案，也没有“入口 24h”的滑动。
- 手动删除是**行级级联**，但文件对象不在该删除路径内。社区 issue/discussion 也报告过“删 chat 后关联文件仍占用存储”（[#8875](https://github.com/open-webui/open-webui/discussions/8875)）与“临时会话文件仍可能落盘”（[#15109](https://github.com/open-webui/open-webui/discussions/15109)）。这些是用户报告，**未在本次源码运行中复现**（NOT_RUN）。
- 另有“可配置聊天保留/自动清理”的功能请求（[#21027](https://github.com/open-webui/open-webui/discussions/21027)），反向说明当前版本没有内建 TTL 保留。

### 7.3 Chainlit：`delete_thread` 手动删除；无 TTL；项目已归档

来源：[Custom Data Layer](https://docs.chainlit.io/api-reference/data-persistence/custom-data-layer)、[SQLAlchemy Data Layer](https://docs.chainlit.io/data-layers/sqlalchemy)、源码 `2.12.0` / `0565fd0`。

**源码事实**：

| 位置 | 内容 |
|---|---|
| `backend/chainlit/data/chainlit_data_layer.py:438-454` | `delete_thread`：先查出该 thread 的 elements，逐个删除 `storage_client` 中的 `objectKey` 文件，再 `DELETE FROM "Thread" WHERE id=$1` |
| `backend/chainlit/data/chainlit_data_layer.py:456-466` | `list_threads` 过滤 `t."deletedAt" IS NULL`（软删除语义的读取口径） |
| `docs.chainlit.io/data-layers/sqlalchemy` | 官方 schema：`steps/elements/feedbacks` 对 `threads` 使用 `ON DELETE CASCADE` |

**事实补充**：GitHub API `repos/Chainlit/chainlit` 返回 `archived: true`，`pushed_at` 为 `2026-09-18`（抓取日）。官方 SQLAlchemy 页也标注该项目已归档、不再维护。

**判断**【推断】：

- Chainlit 提供的是**手动删除 + 存储对象清理**，没有 TTL/保留期配置；删除的完整性依赖数据层实现（自定义层可以只删行不删对象）。
- 由于项目已归档，不适合作为“长期演进的生命周期模型”参照；可作为“删除必须含外部对象存储”的反例检查项。

### 7.4 对照表

| 维度 | LibreChat | Open WebUI | Chainlit | LangGraph | CopilotKit | OpenAI |
|---|---|---|---|---|---|---|
| 临时会话默认 | 用户标记临时；默认保留 30 天 | 不落库，离开即消失 | 无临时概念 | thread + checkpointer | 建议临时交互不用 thread | 单次响应至少 30 天；Conversation 直到删除 |
| 自动过期 | 有（Mongo TTL） | **无** | **无** | 有（checkpointer/store TTL） | 计划级保留期（博客） | Responses 至少 30 天；Conversations 无 |
| 滑动续期 | **写驱动**：保存记录时后移 deadline | 不适用 | 不适用 | store：**读续期**（默认开）；checkpointer delete：**不续期** | 未见数据 TTL 续期文档；锁有心跳 | 未见滑动 |
| 清理执行 | MongoDB TTL 监控 + 文件 sweep | 手动删除（行级级联） | 手动 `delete_thread` | 周期 sweeper（默认 5 分钟） | archive 软删 / delete 永久 | 显式删除 |
| 多实例注意 | Mongo TTL 由 DB 执行 | 删除需处理在途任务与子 chat | 删除需外部存储 | 清扫上限/周期；全局配置不回溯 | 无持久层则换实例丢历史；锁靠 Redis | 服务端托管 |

---

## 8. 行业是否真有“入口 24h + 关联数据稍长 + 节流刷新全部 TTL”的主流实践？

### 8.1 事实层面

- 本次调研的官方材料中，**没有**任何一家把该三段式写成默认或推荐模型。
- 出现的相近机制只有：
  1. **写时滑动**：LibreChat 每次保存把该记录 `expiredAt` 后移；消息保留自己的 deadline。
  2. **读时刷新**：LangGraph `store.ttl.refresh_on_read` 默认 true，逐 item 刷新；`put` 也刷新；可运行时 `refresh_ttl` 覆盖。
  3. **短租约心跳**：CopilotKit run 锁 20s TTL、15s 心跳、上限 1 小时。
  4. **周期清扫**：LangGraph sweeper 默认 5 分钟；MongoDB TTL 监控约 1 分钟（LibreChat 文档口径）。
  5. **不持久化**：Open WebUI Temporary Chat；CopilotKit 对一次性交互建议不用 thread。
- **本次样本中未发现 24h 默认**：LibreChat 默认 720h；CopilotKit 计划 3/5/14 天；OpenAI Responses 至少 30 天。24h 是产品选择或用户配置。

### 8.2 推断

- “入口 24h、关联数据稍长”属于**应用级数据分类与合规策略**：厂商要么避免产生关联数据（不落库），要么给整个 thread 一个统一保留窗口；把同一会话拆成多个不同 TTL 的键，是自建存储才会面对的问题。
- “访问节流刷新全部 TTL”更像**自建会话存储的工程优化**：它同时解决写放大、多实例竞争和 TTL 回退；厂商文档没有动机暴露这种内部实现，因此“没找到”不等于“没人做”，但**不能作为行业惯例引用**。
- 如果产品要求“用户一回来，历史/摘要/断点/草稿都还在”，那么“同一活动时钟推导所有 TTL”比“每个子系统各自续期”更可控；如果只要求“消息还在”，则不需要把摘要/checkpoint 拉成更长 TTL。

### 8.3 证据缺口（详见 §9）

- 没有官方材料描述“节流窗口 + 全键刷新”的组合；最接近的只是 LangGraph store 的逐 item 读续期与 CopilotKit 的锁心跳。
- CopilotKit 的保留期只出现在博客，定价页未列；当前是否仍按 3/5/14 天执行未知。
- OpenAI Conversations 的删除/保留细节（删除后是否立即物理清除、审计日志关系）官方页面未展开。
- LibreChat 文件 sweep 的具体源码路径本次未定位，只有官方文档描述。
- Open WebUI 临时会话文件落盘只有社区报告，未实测。
- 所有 TTL/清扫/多实例行为均未运行验证（NOT_RUN）。

---

## 9. 可参考的生命周期模型（面向本场景的建议）

> 以下是**设计建议**，不是对任何厂商实现的照搬；数值是起点，不是规格。

### 9.1 实体与 TTL 阶梯

| 实体 | 作用 | 建议 TTL | 续期触发 | 说明 |
|---|---|---|---|---|
| 会话活动时钟 `lastActivityAt` | 唯一根事实 | 与会话同寿 | 真实用户请求（非后台读） | 所有 TTL 由它推导，避免多时钟漂移 |
| transcript / 消息 | 对话正文 | 空闲 24h | 用户活动（节流后） | 到期即不可恢复 |
| 摘要 / checkpoint | 恢复与上下文压缩 | 24h + 10–15min 宽限 | 用户活动 | 不得短于 transcript，避免“正文在、摘要先没” |
| stream 帧归档 | 断线重放 | 24h；终态后可更短（如 1h） | 用户活动 / run 终态 | 终态后只读，不必跟随后续活动 |
| 工具草稿 / pending | HITL 恢复 | 24h 或 run 租约 + 宽限 | 用户活动 / 决策 | 决策完成后尽快收口 |
| run 租约 | 防并发/崩溃 | 30–60s | run 心跳（10–20s） | **不等于**会话 TTL；有硬上限 |
| 续期节流令牌 | 多实例去重 | 60s | `SET NX PX` | 同一会话窗口内只允许一个实例续期 |
| purge guard / tombstone | 防复活 | ≥ 数据 TTL + 余量 | 不续期 | 删除开始后必须活得比所有数据久 |
| 会话索引 | 列表/存在性 | ≥ transcript TTL | 用户活动 | 避免索引先消失导致“有数据但查不到” |
| 会话级硬上限 | 防无限续 | 例如 7 天 | 不续期 | 达到后必须显式结束，不能静默延长 |

### 9.2 状态机

```
Active ──(空闲到 TTL)──> Expiring ──(清扫/惰性删除)──> Purged
   │                        │
   │ (用户活动, 节流通过)     │ (用户活动, 未过 guard)
   └──── 续期(GT) <──────────┘
   │
   └──(达到硬上限)──> Terminated(显式结局) ──> Purged
```

- **Active**：有真实用户活动；TTL 可被延长。
- **Expiring**：TTL 已到期或接近到期；读路径应返回“已过期/需新建”，不再触发续期。
- **Purged**：数据与索引、派生数据全部删除；guard 保留到确认无在途续期。
- **Terminated**：达到硬上限或安全策略强制结束；与自然过期区分，便于观测。

### 9.3 续期不变量（建议写成代码约束与测试断言）

1. **I1 无裸键**：会话命名空间内任何键创建时必须带 TTL；禁止 `PERSIST` 会话数据。
2. **I2 同源时钟**：所有 TTL 从同一个 `lastActivityAt` 推导；不允许各子系统用各自 `now()` 续期。
3. **I3 只增不减**：续期用 `EXPIRE key ttl GT`（或同槽 Lua 内比较），防止旧实例/旧请求把 TTL 缩短。`GT` **不会给无 TTL 的键补 TTL**（无 TTL 视为无限，有限新值设置失败并返回 0）；无 TTL 键会一直持久，必须显式检测/修复，不能依赖续期路径兜底。
4. **I4 节流**：同一会话在窗口（如 60s）内最多续期一次；令牌用 `SET key token NX PX window`，释放时校验 owner，避免 A 实例删掉 B 实例的令牌。
5. **I5 全量集合**：续期集合必须包含 transcript、摘要、checkpoint、stream、草稿、索引；漏一个就会产生“半条命”会话。集合变更必须与代码同批发布并测试。
6. **I6 删除优先**：续期前在同一原子单元内检查 purge guard / 代次；删除开始后任何续期都必须失败，不得复活数据。
7. **I7 租约分离**：run 心跳只续 run 租约；会话 TTL 只由用户活动续。长 run 超过空闲 TTL 时，要么用短 TTL 的 pin（有硬上限）保住活跃 run，要么以明确的 `CANCELLED/EXPIRED` 结局终止。
8. **I8 幂等清理**：清扫可重复执行；删除顺序为“标记 guard → 删派生数据 → 删正文/索引 → 释放 guard”；部分失败可重试。
9. **I9 不以通知为准**：清理正确性由 sweeper/到期索引保证；`expired` 事件只做观测。
10. **I10 时间来源**：TTL 计算用 Redis `TIME` 或服务端统一时钟，避免多实例时钟偏差造成“刚续期就过期”或“过期后仍可续”。

### 9.4 一次用户活动的建议流程（伪步骤）

1. 网关完成身份与会话校验，读到 `lastActivityAt`。
2. 尝试获取节流令牌（同槽 `SET NX PX 60s`）。未获得：本次不续期，直接服务请求。
3. 获得令牌后：先逐键校验 `TTL > 0`（`GT` 不会给裸键补 TTL，裸键必须走修复路径）；然后在同一 slot（`{sessionId}` hash tag）内批量执行 `EXPIRE ... GT`，覆盖 §9.1 的键集合；返回每个键的结果。
4. 若任一键不存在/无 TTL/续期失败：记录结构化错误；按策略修复（重建索引/补 TTL）或将该会话标记为降级；**不得**把“部分成功”当成功。
5. 更新 `lastActivityAt`（同一原子单元或紧随其后，带代次校验）。
6. 释放令牌（校验 owner）。
7. 观测：续期耗时、键数、失败键、被 guard 拒绝次数、临近硬上限会话数。

### 9.5 多实例风险清单

| 风险 | 机制 | 建议 |
|---|---|---|
| 跨 slot 批量失败 | Cluster 多键需同槽 | 所有会话键 `{sessionId}`；或逐键命令并处理部分成功 |
| 续期写放大 | 每请求 N 键 | 会话级节流；批量 pipeline；只续必要键 |
| TTL 回退 | 旧实例用更短 TTL | `GT`；版本/代次；拒绝缩短 |
| 令牌误删 | 释放不校验 owner | compare-and-delete；token 带实例 id |
| 时钟漂移 | 各实例本地时间 | Redis `TIME` / 统一时钟；TTL 用相对秒 |
| 删除被复活 | 续期与 purge 竞态 | guard 先写；续期脚本内检查 guard；删除后拒绝续期 |
| failover 丢事件 | notifications 不复制 | 不用事件做清理事实；sweeper 扫描 |
| replica 读到过期 | replica 等 master DEL | 会话存在性读 master，或接受短暂窗口 |
| 清扫重复 | 多实例都跑 sweeper | 幂等删除 + 分布式锁/代次；限制单轮批量 |
| 活跃 run 被过期 | 数据 TTL 与 run 无关 | run pin（短 TTL+硬上限）或显式终止；不要用无限心跳续数据 |

### 9.6 不建议照搬的模式

- **长期记忆 TTL**：LangGraph `store` 示例 7 天、CopilotKit 计划 14 天，面向“跨会话记忆”；临时对话不应复用。
- **固定保留窗口**（OpenAI Responses 至少 30 天 / LibreChat 默认 720h）：这是产品策略，不是临时会话语义。
- **逐消息独立 deadline**：LibreChat 的 message-level TTL 会造成“会话壳与消息不同时消失”，需要额外的展示/恢复规则；临时会话更适合“整会话一个时钟”。
- **archive 当删除**：CopilotKit archive 是软删除，数据仍在；临时场景的“删除”必须是真删（含派生数据与外部对象）。
- **“直到删除”**：OpenAI Conversations 的模型要求应用自己负责生命周期；对 C 端临时对话，默认无过期会留下长期数据。
- **用 keyspace notifications 驱动清理**：事件会丢、会延迟、Cluster 不广播。

---

## 10. 证据清单与 NOT_RUN

### 10.1 官方 URL

- Redis：<https://redis.io/docs/latest/commands/expire/>、<https://redis.io/docs/latest/commands/persist/>、<https://redis.io/docs/latest/develop/pubsub/keyspace-notifications/>、<https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/>
- LangGraph：<https://docs.langchain.com/langsmith/configure-ttl>
- CopilotKit：<https://docs.copilotkit.ai/intelligence/threads-explained>、<https://docs.copilotkit.ai/threads-lifecycle>、<https://www.copilotkit.ai/blog/copilotkit-enterprise-intelligence-platform>、<https://www.copilotkit.ai/pricing>
- OpenAI：<https://developers.openai.com/api/docs/guides/your-data>、<https://developers.openai.com/api/docs/guides/conversation-state>
- LibreChat：<https://www.librechat.ai/docs/configuration/data_retention>；源码 <https://github.com/LibreChat-AI/LibreChat/tree/v0.8.9>
- Open WebUI：<https://docs.openwebui.com/features/chat/>；源码 <https://github.com/open-webui/open-webui/tree/v0.14.0>
- Chainlit：<https://docs.chainlit.io/api-reference/data-persistence/custom-data-layer>、<https://docs.chainlit.io/data-layers/sqlalchemy>；源码 <https://github.com/Chainlit/chainlit/tree/2.12.0>

### 10.2 固定源码路径与行号

- LibreChat `d4e85d2`：
  - `packages/data-schemas/src/schema/convo.ts:400-402,438`
  - `packages/data-schemas/src/schema/message.ts:322-324,337`
  - `packages/data-schemas/src/utils/tempChatRetention.ts:8,13,18,75-77`
  - `packages/data-schemas/src/methods/conversation.ts:2366-2398`
  - `packages/data-schemas/src/methods/message.ts:1266-1286`
- Open WebUI `f8e9e6c`：
  - `src/lib/utils/chatId.ts:3-16`
  - `src/lib/components/chat/Chat.svelte:6111-6123,6126-6134`
  - `backend/open_webui/routers/chats.py:1940-1990`
  - `backend/open_webui/models/chats.py:2953-2991`
  - `backend/open_webui/config.py:1011,2664-2665`
- Chainlit `0565fd0`：
  - `backend/chainlit/data/chainlit_data_layer.py:438-454,456-466`

### 10.3 NOT_RUN

- 未启动 Redis/MongoDB/LangGraph/CopilotKit/OpenAI 实例，未验证任何 TTL 的真实到期时点、清扫延迟、replica 行为、failover 行为。
- 未复现 LibreChat 的 MongoDB TTL 删除与文件 sweep；文件 sweep 的具体源码路径本次未定位（只有官方文档描述）。
- 未复现 Open WebUI 临时会话的附件落盘问题；仅引用社区报告。
- 未验证 CopilotKit 计划保留期的当前实际执行；定价页未列 retention。
- 未验证 OpenAI Conversations 删除后的物理清除时点与审计日志关系。
- 未做多实例/Cluster 压测，未验证 `GT` 续期在并发下的表现，也未实测 `GT` 对无 TTL 键返回 0、裸键保持持久的行为。
