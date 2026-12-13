# AI 对话目标方案：领域模型、Redis 数据与生命周期（2026-12-12）

> 场景：C 端临时对话，24h 滑动过期；AI 对话与运行数据全部在 Redis，除模型配置外不读写业务 DB；业务任务/作业/配置/文件独立生命周期；多实例 Redis Cluster、低并发；未来可持久化与多会话，但本期不实现扩展。
> 本文只定义领域模型、逻辑键与生命周期，不包含代码实现、不绑定物理类名/序列化实现、不修改任何现有代码。
> 证据标注：**【官方事实】**＝官方文档/固定源码原文；**【官方示例】**＝官方默认值或示例，不构成契约；**【项目裁决】**＝本方案为当前场景选定的规则；**【推断】**＝由事实组合出的工程判断；**【待裁决】**＝需产品/主控确认的开放项。
> 本文件是设计规格，不是运行验证结果；未验证边界见 §8。

---

## 0. 文档定位与硬约束

| # | 约束 | 性质 | 依据 |
|---|---|---|---|
| C1 | 对话、turn、message、part、run、tool exchange、pending card、summary、feedback、stream 帧、租约、purge guard 等 AI 数据**全部在 Redis** | 【项目裁决】 | 场景规格；AGENTS.md 第 25 行“AI 对话数据库边界” |
| C2 | 仅模型配置允许读写业务 DB；业务任务/作业/配置/文件表不得承载 AI 会话状态 | 【项目裁决】 | AGENTS.md 第 25 行；场景规格 |
| C3 | 业务任务、作业、配置、文件有独立生命周期；AI 侧只保存引用，不级联删除 | 【项目裁决】 | 场景规格；`03-tool-result-artifacts.md` §7 Q3 |
| C4 | 入口 24h 临时会话滑动过期；到期不可恢复；不叠加固定保留期（固定保留期属未来扩展策略） | 【项目裁决】 | 场景规格；`01-ephemeral-session-ttl.md` §8.1、§9.1 |
| C5 | 多实例 Redis Cluster；所有需要原子续期/决策的会话键同槽 | 【项目裁决】 | AGENTS.md 第 40 行；`01-ephemeral-session-ttl.md` §3.4 |
| C6 | 低并发；同一会话同一时刻最多一个活跃 run | 【项目裁决】 | 场景规格 |
| C7 | 未来可持久化、多会话；本期不实现迁移/双写/长期记忆/向量库 | 【项目裁决】 | 场景规格；`ai-temporary-dialogue-industry-2026-12-12/00-调研总结.md` §9 |
| C8 | 不以 Redis keyspace notifications 作为清理正确性来源 | 【项目裁决】 | `01-ephemeral-session-ttl.md` §3.2–§3.3 |
| C9 | AI 不直接读业务 DB；业务任务状态只通过业务 API/请求上下文投影进入 AI，AI 不缓存其权威副本 | 【项目裁决】 | 场景规格；AGENTS.md 第 25 行；`00-目标方案总览.md` §3 |

**非目标**：长期记忆/跨会话偏好、语义检索、会话分析数仓、业务产物内容存储、多会话并行 UI 的完整实现。以上仅保留扩展缝（§7）。

---

## 1. 领域模型

### 1.1 分层与权威

| 层 | 内容 | 权威（单一事实源） | 与其它层的关系 |
|---|---|---|---|
| F1 对话事实 | conversation、turn、message、part（含 reasoning / tool call / tool result）、feedback | Redis 会话日志 + feedback HASH | 唯一有序对话记录；摘要/投影不得覆盖它 |
| F2 执行现场 | AI run、run 租约、压缩租约、turn 进度；业务任务状态（taskId/step/已选配置/筛选） | AI run/租约在 Redis；业务任务状态在业务域 | 业务状态只通过业务 API/请求上下文投影进入 AI；AI 不直接读业务 DB，也不缓存其权威副本 |
| F3 待决卡 | pendingCard（选择/筛选/确认），绑定 runId/turnId | Redis pending 记录 | 独立可寻址；原始卡片对象/完整结构不进入模型投影，仅 `{id,type,status}` 业务状态文本可投影；不被摘要 |
| F4 业务产物 | 导出文件、作业记录、筛选结果；AI 侧仅保存 `artifactRef` 索引 | 业务任务/作业/文件域 | 引用随会话；产物生命周期独立，删除互不级联 |
| F5 UI/传输 | streamFrame（传输事实）、UI 快照/回放游标 | streamFrame 是传输事实；渲染是展示投影 | 可重建、可压缩；展示投影不回灌模型 |
| 模型投影 | 每次请求真正发给模型的 messages/tools | 由应用从 F1–F4 投影 | 唯一的模型投影，不是事实 |

结论：**五份事实 + 一份模型投影**；feedback 归入 F1，artifactRef 归入 F4，F5 同时保留“传输事实 + 展示投影”两层。该分层与 `00-目标方案总览.md` §3 的五份事实一致，并与 `02-task-agent-context-hitl.md` §5、`ai-recovery-industry-2026-12-11/00-调研总结.md` §3.1、§3.5 的“单一顺序事实/投影分离”一致。【项目裁决 + 推断】

### 1.2 概念定义

| 概念 | 定义 | 稳定 ID | 关键字段 | 生命周期 |
|---|---|---|---|---|
| conversation | 一次临时对话的聚合根；所有会话数据的命名空间；创建与 append 分离（B1 `create` 建 meta，`append` 只写已存在会话，避免用 append 探测他人会话） | `conversationId`（服务端生成，永不复用） | owner、createdAt、lastUserActivityAt、expiresAt、state、schemaVersion、epoch | 创建 → ACTIVE → EXPIRING → PURGED |
| turn | 一次用户输入到本轮终态的完整轮次；顺序与压缩边界的最小单位 | `turnId` | `turnSeq`（会话内单调）、startedAt、status、firstMessageSeq、lastMessageSeq | 随 conversation；终态后只追加不修改 |
| message | 一个 role（user/assistant/tool/system）的完整消息；user 必须最先落 | `messageId` | `messageSeq`（会话内单调）、turnId、role、status（DRAFT/FINAL）、parts | 创建即带 TTL；FINAL 后不可变 |
| part | message 内的有序片段：text、reasoning、tool_call、tool_result、artifact_ref、card_ref、summary_ref、error | `partId` | `partSeq`（message 内单调）、kind、payload/ref | 与 message 同寿；FINAL 后不可变 |
| run | 一次执行尝试；同一 conversation 同时最多一个活跃 run | `runId` | turnId、status（QUEUED/RUNNING/DONE/FAILED/CANCELLED/EXPIRED）、epoch、attempt、errorCode、runDeadline | 短租约 + 运行期心跳续期；终态后保留至会话到期 |
| toolExchange | 一次工具调用与结果的配对（可跨 part 表达） | `toolCallId`（模型提供）+ `runId` | name、argsRef、resultRef、status、startedAt/endedAt | 随 turn；结果可外置为 artifactRef |
| pendingCard | 等待用户决策的卡（选择/筛选/确认）；独立寻址、有版本、绑定 run/turn | `cardId` | runId、turnId、kind、schemaVersion、version、status（PENDING/APPROVED/REJECTED/CANCELLED/EXPIRED）、decision、createdAt | 与会话同寿；决策/取消后收口；按 runId+epoch 恢复 |
| artifact | 业务产物（文件/作业结果）在 AI 侧的**引用**，不是产物本身 | `artifactId`（业务域） | version、sha256、name、mime、size、summary/preview | 产物随业务域；引用随会话 |
| summary | 对一段已闭合历史的**派生视图**；独立存储，不写回 F1，不替代原文 | `summaryId` | summaryCoveredSeq、model、promptVersion、degraded、createdAt | 独立 summary 键；比 transcript 略长（§3.1） |
| feedback | 用户对某条消息的赞同/反对与原因 | `feedbackId` | messageId、rating、reasonCode、createdAt | 与 transcript 同寿 + 短宽限 |
| streamFrame | 某次 run 的可回放帧 | `runId` + `frameSeq` | kind、payload、createdAt | 终态后短保留（§3.1） |

### 1.3 稳定 ID 与顺序

> 证据标签：本节 ID/顺序规则除第 3 条特别标注外，均为【项目裁决】；第 3 条的“user 先落/单一有序日志”有官方事实参照（ChatKit、AG-UI/Vercel/LangGraph 对照见 §6）。

**ID 规则**

1. 所有 ID 为不透明字符串（建议 UUID/ULID），服务端生成；**永不复用**，删除后也不回收。
2. `conversationId`、`turnId`、`messageId`、`partId`、`runId`、`cardId`、`summaryId`、`feedbackId` 由服务端生成；`toolCallId` 沿用模型返回值，保证重试/重放可对位。
3. `artifactId` 属于业务域；AI 侧只保存 `artifactId + version + sha256`，不生成业务主键。
4. 外部幂等键：提交用户消息用 `(conversationId, clientRequestId)`；工具结果用 `(runId, toolCallId)`；决策用 `(cardId, expectedVersion)`。重复请求返回同一实体，不新建。

**顺序规则**

1. **顺序只由结构字段决定，不由时间戳决定**：`turnSeq` → `messageSeq` → `partSeq`；时间戳只用于 TTL、展示和审计。
2. `turnSeq` 在 conversation 内单调递增；`messageSeq` 在 conversation 内单调递增（跨 turn 全局有序）；`partSeq` 在 message 内单调递增；`frameSeq` 在 run 内单调递增。
3. **user message 必须先于本轮任何 assistant/tool 条目落库**；不得由终态 relay 事后补写（避免 user 被排到工具之后）。【官方事实 + 推断】ChatKit 在 `respond` 之前先 `store.add_thread_item(user)`（`ai-recovery-industry-2026-12-11/04-openai-chatkit.md` §1.2）。
4. message/part 进入 `FINAL` 后不可变；流式草稿是同一 message/part 的 `DRAFT` 状态，不另建“第二套数组”。
5. 工具调用与结果必须同 turn 配对；`toolCallId` 不得跨 turn 复用；孤儿结果显式标记 `MISSING`，不得静默丢弃；**未配对的 tool call 不得进入模型 messages**。
6. 分页/回放只使用 `seq` 游标；不得使用“客户端本地最大 seq”或“到达顺序”作为全局顺序。`ai-recovery-industry-2026-12-11/00-调研总结.md` §3.4。

### 1.4 单一事实与派生投影

| 类别 | 具体对象 | 是否权威 | 重建来源 | 备注 |
|---|---|---|---|---|
| F1 对话事实 | conversation meta；turn / message / part 日志；feedback | 是 | — | 只追加；FINAL 后不可变；feedback 只引用 messageId |
| F2 执行现场 | run 状态、run 租约、压缩租约、runDeadline | 是 | — | 并发裁决 |
| F3 待决卡 | pendingCard | 是 | — | 原始卡片对象不进入模型投影；仅 `{id,type,status}` 状态文本可投影 |
| F4 业务产物 | artifactRef 索引（引用绑定） | 是（引用本身） | — | 产物权威在业务域；AI 只存引用 |
| F5 UI/传输 | streamFrame | 是（传输事实） | — | 回放来源；可截断/丢弃 |
| 派生 | summary 覆盖视图（独立存储） | 否 | 从原 turn/message 生成；不写回 F1 | 覆盖范围/降级是派生元数据；F1 不含摘要实体 |
| 派生 | 模型上下文投影 | 否 | F1–F4 + summary | 每次请求重建 |
| 派生 | UI transcript / 快照 | 否 | 从 F1/F5 按 seq 重建 | 展示投影，不得成为第二写入口 |
| 派生 | 统计/计数 | 否 | 从事实聚合 | 可重建 |

> F2 中的业务任务状态（taskId/step/已选配置/筛选）不属于 AI 事实表：它由业务域维护，只通过业务 API/请求上下文投影进入，AI 不落库、不缓存权威副本（C9）。

**摘要规则**：summary 是**派生视图**，独立存储在 `summary` 键，**不写回 F1**，message/part 日志中不保留摘要实体；覆盖范围、生成模型/提示词版本、降级标记是摘要元数据。摘要不得替换原始 part。原文到期后，UI 可显示“部分历史已过期”，但不得用摘要冒充原文。【项目裁决】依据 `ai-context-compaction-industry-2026-12-11/00-调研总结.md` §4.4（原始历史不应被摘要破坏）与 `05-compaction-cost-cache.md` §8。

**产物规则**：工具结果是“观察”，可随会话清理；业务产物是“资产”，不随会话 TTL；引用过期只让“再取”失败，不删除产物。【项目裁决】依据 `03-tool-result-artifacts.md` §7 Q3/Q4。

### 1.5 状态机与领域关系

```mermaid
erDiagram
    CONVERSATION ||--o{ TURN : contains
    CONVERSATION ||--o{ RUN : executes
    CONVERSATION ||--o{ PENDING_CARD : waits
    CONVERSATION ||--o{ SUMMARY : derives
    CONVERSATION ||--o{ FEEDBACK : receives
    TURN ||--o{ MESSAGE : orders
    TURN ||--o{ PENDING_CARD : raises
    MESSAGE ||--o{ PART : orders
    TURN ||--o{ RUN : attempts
    RUN ||--o{ PENDING_CARD : blocks
    RUN ||--o{ TOOL_EXCHANGE : invokes
    TURN ||--o{ ARTIFACT_REF : references
    TOOL_EXCHANGE ||--o| ARTIFACT_REF : records
    ARTIFACT_REF }o--|| ARTIFACT : points_to
```

**conversation**：`ACTIVE → EXPIRING → PURGING → PURGED`；显式删除或安全终止可直接进入 `PURGING`。`EXPIRING` 期间拒绝新用户消息，只允许收口活跃 run 与读取。
**run**：`QUEUED → RUNNING → DONE | FAILED | CANCELLED | EXPIRED`；终态不可逆；同一会话只允许一个 `RUNNING`。
**pendingCard**：`PENDING → APPROVED | REJECTED | CANCELLED | EXPIRED`；`APPROVED`/`REJECTED` 是用户决定，`CANCELLED` 是 run/会话被取消或中止（不等于用户拒绝），`EXPIRED` 是 TTL 到期；四者均为终态。决策必须携带 `expectedVersion`，版本不匹配返回“现场已变化”，不执行。
**message/part**：`DRAFT → FINAL`；`FINAL` 后不可变。

**模型投影边界**：pendingCard 只允许 `{id,type,status}` 业务状态文本进入模型上下文；原始卡片对象、完整 schema/options、未配对 tool call 不得进入 messages。决策结果通过业务状态和显式恢复动作表达，不把卡片正文回灌为对话历史。

---

## 2. Redis 逻辑模型

### 2.1 命名空间与同槽

- 统一前缀：`ai:v1:`；版本号用于协议/结构演进，不用于在线迁移旧临时数据。
- **会话键统一 hash tag `{c:<conversationId>}`**，确保同一会话的 meta、turn、run、pending、summary、feedback、artifactRef、lease、compaction-lease、throttle 落在同一 slot；多键续期/决策才能在一个 Lua/pipeline 内完成。【项目裁决】依据 Redis Cluster 规范（hash tag）与 `01-ephemeral-session-ttl.md` §3.4。
- 逻辑键只描述角色与数据类型，不限定物理类名、序列化格式或 Spring Bean。
- 本期不定义用户级会话列表索引；多会话列表/切换属于未来扩展（§7），避免派生索引与 meta 的 TTL 漂移。

### 2.2 逻辑键角色

| 角色 | 逻辑键模式 | 类型 | 内容 | TTL（相对 `expiresAt`） |
|---|---|---|---|---|
| 会话元数据 | `ai:v1:{c:<cid>}:meta` | HASH | owner、createdAt、lastUserActivityAt、expiresAt、state、schemaVersion、epoch（唯一代次链，create=1，每次被接受的新事实写入+1）、version（快照版本）、activeRunId、turnSeq、messageSeq；不设独立 fence，purge 复用 epoch | +5min |
| turn 索引 | `ai:v1:{c:<cid>}:turns` | ZSET | member=turnId，score=turnSeq | +5min |
| turn 数据 | `ai:v1:{c:<cid>}:turn:<turnId>` | HASH | turnMeta、`m:<messageId>`（message 信封 + 有序 parts） | +5min |
| run 记录 | `ai:v1:{c:<cid>}:run:<runId>` | HASH | turnId、status、epoch、attempt、errorCode、runDeadline、timestamps | 运行中：每次心跳 `PEXPIRE` 到 `runDeadline + 5min`（GT）；终态 +5min |
| run 租约 | `ai:v1:{c:<cid>}:lease:<runId>` | STRING | `owner:epoch`，PX 30s | 30s（心跳 10s） |
| 压缩租约 | `ai:v1:{c:<cid>}:compaction-lease` | STRING | `owner:token:epoch`，初始 PX 60s | 60s（owner 续租 20s） |
| stream 帧 | `ai:v1:{c:<cid>}:stream:<runId>` | STREAM | frameSeq、kind、payload | 运行中：每次心跳 `PEXPIRE` 到 `lease + 5min`（GT）；终态 +1h |
| pending 卡 | `ai:v1:{c:<cid>}:pending` | HASH | cardId → card 信封（runId、turnId、kind、schemaVersion、version、status、decision） | +30min |
| summary | `ai:v1:{c:<cid>}:summary` | HASH | summaryId → 摘要信封（覆盖范围、模型、promptVersion、degraded） | +30min |
| feedback | `ai:v1:{c:<cid>}:feedback` | HASH | field=messageId → {feedbackId, messageId, rating, reasonCode, createdAt}（每消息一条，改赞覆盖、取消删字段） | +30min |
| artifactRef 索引 | `ai:v1:{c:<cid>}:artifactRefs` | HASH | `artifactId:version` → {artifactId, version, sha256, name, mime, size, summary, preview} | +30min |
| 续期令牌 | `ai:v1:{c:<cid>}:throttle` | STRING | owner:epoch，PX 60s | 60s |
| 清理守卫 | `ai:v1:{c:<cid>}:guard` | STRING | `PURGING|PURGED` + purgeEpoch | +48h（`PX` 毫秒值见 §3.5） |
| 到期索引 | `ai:v1:due` | ZSET | member=conversationId，score=expiresAt | 无 TTL（索引自身由 sweeper 维护） |

说明：
- turn 数据把 message 与 parts **内联**在同一 HASH，目的是把续期键数从“消息/片段级”降到“turn 级”，使 60s 节流后的批量续期有界；这是本方案的存储裁决，不改变领域模型中 message/part 的独立性。
- `ai:v1:due` 是全局索引，跨 slot；sweeper 只做“发现到期会话”，不做跨会话原子操作。
- 所有会话键创建时必须带 TTL；禁止裸键（§3.3）。

### 2.3 同槽与跨槽边界

| 操作 | 涉及键 | 是否同槽 | 策略 |
|---|---|---|---|
| 会话续期 | meta、turns、turn:*、run（若有）、pending、summary、feedback、artifactRefs、throttle | 是（`{c:<cid>}`） | 同 slot pipeline/批量；失败逐键核对 |
| run 心跳续期 | lease、run、stream | 是 | 每 10s 同时 PEXPIRE 三者；**不续会话键** |
| 压缩租约续期 | compaction-lease | 是 | 仅 owner token+epoch 匹配时 `PEXPIRE` 60s；不续会话键 |
| 决策/新建 run | meta.activeRunId、run、pending、turn | 是 | 同槽 CAS/Lua；epoch/fence |
| 清理 | 会话全部键 + guard | 是 | 先 guard，再逐类删除；可分批 |
| 到期发现 | `ai:v1:due` | 否 | sweeper 读取后按会话逐个处理 |

### 2.4 异常输入的边界（原则，不含固定阈值）

当前规格不为 turns、messages、parts、单键大小或会话总量设定固定数字；任何具体阈值都必须由真实负载测量后裁决（§8.1 Q6），不预留“假精确”数值。系统仍必须有界，遵循以下原则：

1. **单请求有界**：对外部输入（消息、工具结果、表单/筛选）设置可配置上限；超限返回明确错误，不截断后冒充完整。
2. **单会话有界**：当 turn/message 数或字节数接近运维可承受范围时，拒绝新写入并提示新建会话；阈值来自实测，不写死在本规格。
3. **单键有界**：大工具结果外置为 `artifactRef`（§1.4、§3.8），不把无界二进制写入会话键；单键目标大小按实测决定。
4. **stream 有界**：按帧数/字节/时间任一维度截断并保留终态摘要，禁止无界追加；截断值按实测决定。
5. **并发边界**：同一会话同一时刻最多一个活跃 run（§3.6）；这是并发裁决，不是容量配额。
6. **测量口径**：先采集单请求/单键/单会话写入大小分布、turn/message 数分布、续期键数与耗时、Redis 内存；没有测量数据前不设固定上限。

【项目裁决】原则保留；【待裁决】具体阈值与拒绝阈值（§8.1 Q6）。

### 2.5 禁止的存储

- 禁止把对话/运行/pending/summary/feedback 写入任何业务 DB 表（AGENTS.md 第 25 行）。
- 禁止 AI 直接读业务 DB 获取任务状态；业务任务状态只通过业务 API/请求上下文投影进入（C9）。
- 禁止把业务任务/作业/配置/文件内容复制进 AI Redis；只允许 `artifactRef`。
- 禁止无 TTL 的会话键；禁止 `PERSIST` 会话数据。
- 禁止把 Redis keyspace notifications 当作删除/审计事实（§3.5）。

---

## 3. 生命周期与 TTL

### 3.1 时间模型与 TTL 阶梯

**【项目裁决】时间公式**

```
expiresAt = lastUserActivityAt + 24h
```

- `lastUserActivityAt` 只由**真实用户活动**推进：用户发送消息、提交决策、主动刷新/继续会话等用户可见请求；后台读、run 心跳、sweeper、模型回调不推进。【项目裁决】依据 `01-ephemeral-session-ttl.md` §9.3 I2。
- `expiresAt` 是产品可见的到期时间；各键 TTL 在此基础上加“清理宽限”，宽限不延长产品语义。
- **不叠加固定保留期**：当前规格就是真实用户活动驱动的 24h 滑动过期，不设置 `createdAt + 固定天数` 的硬上限。未来若需要固定保留期（例如“最多保留 N 天”），属于独立的扩展策略，另行裁决，不混入当前 TTL 模型。

| 数据 | TTL | 理由 | 性质 |
|---|---|---|---|
| meta / turns / turn:* | `expiresAt + 5min` | 覆盖最后一次写入、时钟偏差与清扫顺序；宽限很短，不改变“24h 到期”的用户感知 | 项目裁决 |
| pending / summary / feedback / artifactRefs | `expiresAt + 30min` | 决策/摘要/反馈/引用可能在边界到达；summary 必须不早于 transcript 消失，避免“正文在、摘要先没” | 项目裁决 |
| stream 帧 | 运行中：心跳续到 `lease + 5min`；终态 +1h | 回放只服务断线重连；终态后不需要跟随后续活动 | 项目裁决（回放窗口） |
| run 记录 | 运行中：心跳续到 `runDeadline + 5min`；终态 +5min | 覆盖长模型/工具调用；1h 执行上限参照 CopilotKit 官方锁上限 | 项目裁决（1h 参照官方事实） |
| run 租约 | 30s（心跳 10s） | 崩溃检测；心跳周期小于租约的 1/2，避免抖动 | 项目裁决（参照 CopilotKit 20s/15s） |
| 压缩租约 | 60s（owner 续租 20s） | 每会话单飞；owner token+epoch fence，崩溃后最多 60s 可接管 | 项目裁决（参照调研 05 §3.5 claim/lease） |
| throttle | 60s | 会话级续期节流窗口 | 项目裁决 |
| guard | `expiresAt + 48h`（`PX` 毫秒值） | 必须比所有数据活得久，覆盖清扫重试与迟到续期；之后只靠“键不存在”判定过期 | 项目裁决（清理重试窗口） |

> 表中 5/30min、48h、1h、30s/10s、60s/20s 均为【项目裁决】；5/30min 是收口与顺序推断，48h 是清理重试窗口，1h 仅参照 CopilotKit 官方上限（`01-ephemeral-session-ttl.md` §5.3），run/压缩租约的秒级值参照调研 05 §3.5 的 claim/lease 实践，不是行业契约。

**为什么“关联数据略长”**：24h 是入口语义；摘要、pending、artifactRef 若与 transcript 同一秒消失，会出现“会话还在、决策/摘要/引用已不可读”的半失效状态。5–30min 的宽限只用于**收口与顺序**，不是延长会话；任何宽限都不得改变 24h 滑动语义，guard 的 48h 只用于清理重试，不延长可读窗口。【项目裁决】【推断】

**为什么当前不叠加固定保留期**：规格要求“真实用户活动驱动 24h 滑动过期”，叠加固定天数上限会把产品语义改成“最多保留 N 天”，需要单独的产品裁决与测量；当前不预留这类假精确数字。本次样本中未发现 24h 默认：LibreChat 默认 720h、CopilotKit 计划 3/5/14 天、OpenAI Responses 至少 30 天（`01-ephemeral-session-ttl.md` §8.1）。【官方事实 + 项目裁决】

### 3.2 创建

1. 生成 `conversationId`，在同一 slot 写入 meta（含 `createdAt`、`lastUserActivityAt=now`、`expiresAt`、`state=ACTIVE`、`epoch`），并设置 TTL。
2. 写用户 message（`DRAFT`→`FINAL`）与 turn 索引；**用户消息先于 run/assistant/tool**。
3. 写 run 记录（TTL 到 `runDeadline + 5min`）、30s 租约与 stream（初始 TTL=`lease + 5min`）；写 `due` 索引（跨槽，幂等）。
4. 任一创建步骤失败：不得留下无 TTL 的键；已写入的键按“未完成创建”路径清理或保持可重试，不返回成功。

**裸键检测**：创建路径必须保证每个键 `TTL > 0`；若发现 `TTL == -1`，不是“GT 会补”，而是创建缺陷，必须显式修复或回滚（§3.3）。【官方事实】Redis `GT` 对无 TTL 键视为无限，有限新值不会设置且返回 0（`01-ephemeral-session-ttl.md` §3.1）。

### 3.3 续期：60s 节流、GT 只增、裸键修复

**触发**：真实用户活动（§3.1）。每个活动请求按以下顺序处理：

1. 读取 meta；若不存在：检查 guard；`PURGED` → 返回已过期；`PURGING` → 返回处理中；无 guard → 视为不存在/已过期。
2. 计算 `newExpiresAt = now + 24h`；若 `newExpiresAt <= 当前 expiresAt`，不续期（时钟回拨或重复请求）。
3. 获取节流令牌：`SET throttle <owner:epoch> NX PX 60000`。未获取：本次跳过续期，正常服务请求（避免每个请求都写 Redis）。
4. 获取令牌后，先更新 meta 的 `lastUserActivityAt/expiresAt`（带 epoch 校验），再对续期集合执行 `EXPIRE key <ttl> GT`：
   - 集合：meta、turns、全部 turn:*、run（若有）、pending、summary、feedback、artifactRefs；
   - stream/run lease/compaction-lease 不在此集合：stream/run lease 由 run 心跳按 §3.6 单独续期；compaction-lease 由压缩 worker 按 §3.6 以 owner token+epoch 续租；终态按固定宽限过期；
   - 分批（建议 64 键/批），返回逐键结果；**不得把部分成功当成功**。
5. 逐键校验结果：
   - 返回 1：已延长；
   - 返回 0：键不存在、或新 TTL 不大于当前值、或**裸键**（`TTL=-1`，GT 不会补）；
   - 对裸键：显式 `EXPIRE` 修复并记录告警；对缺失键：不得凭摘要重建，标记会话 degraded 并进入修复/清理流程；
   - 对失败：记录 `renewalDegraded`，下次活动或 sweeper 修复；对外仍按真实状态返回，不伪装成功。
6. 释放令牌：仅当值匹配 `owner:epoch` 才删除（Lua compare-and-delete），避免误删其它实例的令牌。

**GT 的正确语义**【官方事实】：

- 键已有 TTL：新值更大才设置；小于等于当前值返回 0，不会缩短。
- 键无 TTL：视为无限 TTL；有限新值“不大于无限”，`EXPIRE key <finite> GT` **返回 0 且不设置**；裸键保持永久。
- 因此“GT 只增”只适用于已有 TTL 的键；**裸键必须单独检测/修复**，不能依赖 GT 兜底。依据 `01-ephemeral-session-ttl.md` §3.1、§9.3 I3。

**60s 节流的理由**：同一会话在窗口内多次活动只续一次，降低写放大与多实例竞争；低并发下 60s 对用户体验无感，却能把 N 次请求压成 1 次续期。节流令牌本身必须短 TTL 且 owner 校验，避免死锁与误删。【项目裁决】

### 3.4 到期与读取语义

- `now >= expiresAt`：进入 `EXPIRING`；拒绝新用户消息与新 run；允许读取已 FINAL 内容与收口活跃 run。到期后不再接受任何续期；guard 存在时拒绝重建（§3.3、§3.5）。
- 读取：
  - meta 不存在且 guard=`PURGED`：返回“会话已过期”（建议 410 + 稳定错误码）；
  - guard=`PURGING`：返回“会话正在清理/稍后重试”（建议 409/425，禁止新建同 id）；
  - 从未存在：404；
  - 部分 key 缺失但 meta 存在：返回 `degraded` 标记与已有内容，不得用空内容冒充完整历史。
- **到期不是“24h 整点删除”**：Redis 过期是惰性 + 抽样删除，实际删除可能晚于 TTL；产品文案与对账必须按“到期 + 实际清理”两段描述。依据 `01-ephemeral-session-ttl.md` §3.2。

### 3.5 清理 sweeper

**原则**：幂等、可重试、以 `due` 索引 + guard 为事实；不依赖 `expired` 事件；多实例下同一会话只允许一个 sweeper 胜者。【项目裁决】依据 `01-ephemeral-session-ttl.md` §3.3、§9.3 I8/I9。

**流程**：

1. 从 `ai:v1:due` 取 `score <= now` 的会话（分批，建议 100/批）。
2. 对每个会话尝试取得清理守卫：`guardDeadline = expiresAt + 48h`；执行 `SET guard PURGING:<epoch>:<tenantId> NX PX <毫秒数：max(1, (expiresAt + 48h) - now)>`；未获取且为同 epoch/tenant 可续，否则跳过（IN_PROGRESS）。若 `guardDeadline` 已过，按最小可执行值设置并记录 overdue。purge fence 直接取 `meta.epoch`，不设独立 `meta.fence`，获取 guard 不推进 epoch。
3. 检查活跃 run/lease：有活跃 run 时，推迟到 `min(run 租约到期, expiresAt + 5min)` 的收口窗口；窗口结束仍未终态则终止 run（显式 `EXPIRED`），再清理；无活跃 run 直接清理。
4. 删除顺序：stream → lease → compaction-lease → run → pending → summary → feedback → artifactRefs → turn:* → turns → meta → due；随后把 guard 置为 `PURGED:<epoch>:<tenantId>`：Redis 5.0 兼容用 `PTTL guard` 读取剩余 TTL，再 `SET guard PURGED:<epoch>:<tenantId> XX PX <剩余 TTL>`（不使用 KEEPTTL/GT）；due 经 ZSCORE+ZREM+ZSCORE 核对后才完成。
5. 从 `due` 移除；失败保留并重试（指数退避），记录 `conversationId`、阶段、错误码。
6. 清理完成后，迟到请求命中 guard=`PURGED` 返回过期，不再创建同名键。

**为什么不用 SCAN/keyspace notifications**：SCAN 在大 keyspace 下不可控；notifications 会丢、会延迟、Cluster 按节点且不广播。`due` 索引是本方案的清理事实源。【项目裁决】依据 Redis 通知文档与 `01-ephemeral-session-ttl.md` §3.3。

### 3.6 run 租约、压缩租约与活跃边界

- **租约与运行期续期**：run 心跳每 10s 同时执行：`PEXPIRE lease 30000`；`PEXPIRE run <runDeadline+5min 的剩余毫秒> GT`；`PEXPIRE stream <lease+5min 的毫秒> GT`。三者都**不续会话 TTL**；避免“run 活着但用户没回来，数据永不过期”。【项目裁决】依据 CopilotKit 锁 20s/15s 心跳/1h 上限的参照（`01-ephemeral-session-ttl.md` §5.3）。
- **单活跃 run**：meta 保存 `activeRunId + epoch`；启动新 run 用同槽 CAS；旧 epoch 的写入（消息/工具结果/终态）必须被拒绝（fence）。
- **run 最长 1h**：`runDeadline = startedAt + 1h`；达到上限进入 `EXPIRED`，显式终态；不得无限续租。【项目裁决；1h 参照 CopilotKit 官方上限】
- **会话到期时 run 仍活跃**：进入 `EXPIRING`，停止接受新消息；run 可在 `min(租约到期, expiresAt + 5min)` 内收口；到点强制 `CANCELLED/EXPIRED`，随后清理。不得用 run 心跳续会话 TTL，也不得因 run 活跃而无限推迟清理。
- **崩溃恢复**：租约过期后，新实例可接管；接管前必须校验 epoch/状态，旧实例的迟到写入按 epoch 拒绝。

**压缩租约（每会话单飞，独立于 run 租约）**

- **启动**：`SET ai:v1:{c:<cid>}:compaction-lease <owner:token:epoch> NX PX 60000`；未获得则不压缩并记录可观测跳过，不得使用进程内锁或本地 Map。
- **续租**：持有者每 20s 仅在 value 的 owner/token/epoch 仍匹配时 `PEXPIRE ... 60000`；token 唯一，epoch 作为 fence，旧 epoch 不得写摘要或覆盖区间。
- **释放**：compare-and-delete；崩溃后最多 60s 自动失效，下一 worker 可接管；续租/释放失败必须 WARN 且不得静默继续。
- **写入边界**：写摘要或覆盖区间前必须校验会话未过期且 guard 不存在；会话到期或清理中则放弃压缩，不复活数据。
- **与 run 租约区分**：run `lease:<runId>` 为 30s/心跳 10s，只证明 run 进程活着；`compaction-lease` 为 60s/20s 续租，只保证每会话一个压缩者。两者互不续期，都不续会话 TTL。

### 3.7 反馈

- 每个 conversation 一个 feedback HASH：field=`messageId`，value=`{feedbackId, messageId, rating, reasonCode, createdAt}`；同一消息改赞覆盖、取消删字段、重复提交幂等；不复制消息正文。【项目裁决】
- TTL 与 transcript 同寿 + 30min；会话清理时一并删除。
- 反馈提交必须在会话 `ACTIVE/EXPIRING` 内；过期后返回“会话已过期”，不新建 feedback。
- 若未来需要跨会话质量分析，属于§7 的扩展边界：先聚合/脱敏到独立分析域，不得把 feedback HASH 变成永久 Redis 数据。

### 3.8 取消、删除与业务产物

- 取消 run 是 run 终态（`CANCELLED`），不是删除消息；已提交的工具结果/产物保留到会话到期或业务域生命周期。
- 用户删除会话：进入 `PURGING`，按 §3.5 清理；**不删除业务产物**，只让引用失效。
- 业务任务/作业/文件删除：AI 侧引用变为悬空；读取时返回“结果不可再取”（410/404 + 说明），不得重新执行工具或重建产物。依据 `03-tool-result-artifacts.md` §7 Q4/Q5。

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: 创建（24h idle）
    ACTIVE --> ACTIVE: 用户活动（60s 节流 + GT 续期）
    ACTIVE --> EXPIRING: now >= expiresAt
    EXPIRING --> EXPIRING: 活跃 run 收口（短窗口）
    EXPIRING --> PURGING: sweeper 取得 guard
    ACTIVE --> PURGING: 显式删除 / 安全终止
    PURGING --> PURGED: 幂等删除完成
    PURGED --> [*]
```

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as API
    participant R as Redis
    participant W as Run Worker
    U->>A: 发送消息 / 提交决策
    A->>R: 读 meta，检查 guard
    A->>R: SET throttle owner:epoch NX PX 60000
    alt 获得令牌
        A->>R: 更新 meta.lastUserActivityAt/expiresAt
        A->>R: EXPIRE meta/turns/turn:*/run/pending/summary/feedback/artifactRefs ... GT
        R-->>A: 逐键结果（含裸键/缺失）
        A->>R: 修复裸键或标记 degraded
        A->>R: 删除 throttle（值匹配才删）
    else 未获得令牌
        A->>A: 跳过续期，继续服务
    end
    A->>R: 写 user message/turn（先于 assistant/tool）
    A->>W: 启动 run（lease 30s）
    W->>R: 每 10s 续 lease + run + stream（不续会话）
    W->>R: 压缩任务 SET compaction-lease NX PX 60000（owner:token:epoch）
    W->>R: 每 20s 按 owner/token/epoch 续租 compaction-lease
    W->>R: 追加 stream 帧
    W->>R: 写 FINAL message/part + run 终态
```

```mermaid
sequenceDiagram
    participant S as Sweeper
    participant R as Redis
    S->>R: ZRANGE ai:v1:due <= now（分批）
    S->>R: SET guard PURGING:<epoch>:<tenantId> NX PX <max(1, (expiresAt+48h)-now) 毫秒>
    S->>R: 读 run/lease
    alt 有活跃 run（收口窗口内）
        S->>S: 推迟到 min(lease 到期, expiresAt+5min)
    else 可清理
        S->>R: DEL stream/lease/compaction-lease/run/pending/summary/feedback/artifactRefs
        S->>R: DEL turn:* / turns / meta
        S->>R: PTTL guard + SET guard PURGED:<epoch>:<tenantId> XX PX <ttl>
        S->>R: ZREM due
    end
```

---

## 4. 不变量

| # | 不变量 | 违反时的处理 |
|---|---|---|
| I1 | 会话命名空间内所有键创建即带 TTL；禁止裸键 | 创建失败回滚；续期发现裸键显式修复并告警 |
| I2 | 所有 TTL 由同一个 `lastUserActivityAt` 推导 | 拒绝各子系统自建时钟；以 meta 为准 |
| I3 | 续期只增不减；已有 TTL 用 `GT` | 旧实例/旧请求不能缩短；`GT` 返回 0 时记录并核对 |
| I4 | 同一会话每 60s 最多续期一次 | 令牌 `SET NX PX`；owner 校验释放 |
| I5 | 续期集合覆盖全部随会话续期的键（不含 stream/run lease/compaction-lease/guard）；漏键即“半条命” | 集合变更与代码同批；失败标记 degraded |
| I6 | 删除优先于续期；guard 存在时拒绝续期/重建 | 同槽检查 guard；删除后不得复活 |
| I7 | run 租约/运行期 run/stream 续期与会话 TTL 分离；心跳不续会话 | 长 run 用明确终态/收口窗口，不无限拖长 |
| I8 | 清理幂等、可重试、有代次/fence | 重复 sweeper 安全；部分失败可重放 |
| I9 | 清理正确性不依赖 keyspace notifications | 以 due 索引 + guard 为准；事件仅观测 |
| I10 | 需要原子续期/决策的键同槽 | 统一 `{c:<cid>}`；跨槽只做幂等独立更新 |
| I11 | 顺序只由 `turnSeq/messageSeq/partSeq` 决定 | 禁止按时间戳/到达顺序排序 |
| I12 | user message 先于 assistant/tool 落库 | 终态补写视为缺陷；修复/迁移需显式 |
| I13 | FINAL message/part 不可变 | 只能追加新 part/message；改写走新 turn |
| I14 | summary 是派生视图、独立存储，不写回 F1；记录覆盖范围与降级 | 原文过期时标注“部分历史已过期” |
| I15 | 业务产物不随会话 TTL；引用过期不级联删除 | 返回“不可再取”，不重跑工具/不重建产物 |
| I16 | 同一会话同时最多一个活跃 run | meta CAS + epoch fence；旧 run 写入拒绝 |
| I17 | 每会话同时最多一个压缩任务；`compaction-lease` 以 owner token + 60s 初始/20s 续租 + epoch fence 单飞 | 未获租约不压缩；旧 epoch 不得写摘要或覆盖区间；禁止进程内锁 |

---

## 5. 失败模式与多实例风险

| 风险 | 触发 | 结果 | 对策 |
|---|---|---|---|
| 裸键 | 创建漏设 TTL；旧数据 | GT 返回 0，键永久 | 创建即 TTL；续期显式检测 `TTL=-1` 并修复；sweeper 兜底 |
| TTL 回退 | 旧实例用更短 TTL | 数据提前消失 | `GT`；epoch；拒绝缩短 |
| 部分续期 | 批量中某些键失败 | 会话“半条命” | 逐键核对；degraded 标记；下轮/清扫修复 |
| 节流令牌误删 | 释放不校验 owner | 其他实例重复续期 | compare-and-delete；token 带 owner/epoch |
| 跨槽批量 | 键不带 hash tag | CROSSSLOT | 统一 `{c:<cid>}`；`due` 独立更新 |
| 删除被复活 | 续期与 purge 并发 | 已删数据被重建 | guard 先行；续期同槽检查 guard；删除后拒绝创建 |
| 清扫重复 | 多实例同时扫 | 重复删除/指标失真 | guard 抢占（PX 毫秒）+ 幂等删除 + 代次 |
| 压缩并发/租约串代 | 多实例同时压缩或旧 worker 迟到写 | 重复摘要、覆盖新视图 | `compaction-lease` owner token+epoch；旧 epoch 拒绝写摘要/覆盖区间 |
| run 心跳拖长会话 | 把 lease 当会话 TTL | 数据永久 | 租约分离；心跳不续会话；到期收口窗口 |
| run/stream 中途过期 | 心跳只续 lease | 当前 run 不可恢复/回放丢失 | 每 10s 同时续 lease/run/stream（§3.6） |
| 活跃 run 被过期 | 会话 TTL 到点 | 生成中断/丢结果 | EXPIRING 收口；显式 `EXPIRED`；保留已 FINAL 内容 |
| replica 读到过期 | 读写分离 | 短暂旧数据 | 会话存在性/续期读 master；接受短暂窗口并记录 |
| notifications 丢事件 | 断线/Cluster 节点 | 漏清理 | due 索引 + sweeper；事件只观测 |
| 产物悬空 | 业务删除/过期 | 引用不可取 | 返回 410/404 + 说明；不重跑、不重建 |
| 摘要冒充原文 | 原文过期后只读摘要 | 误导用户/审计 | 标注覆盖与降级；原文不可恢复时明确提示 |

---

## 6. 业界依据与项目裁决对照

> 本节把每个关键决策对应到官方材料与本地调研章节；**官方事实/官方示例/项目裁决/推断**分开标注。

| 决策 | 业界实践与依据 | 官方 URL | 本地调研 | 性质 |
|---|---|---|---|---|
| 每键 TTL、`EXPIRE ... GT` 只增 | `GT` 仅在新值更大时设置；无 TTL 视为无限，有限新值返回 0 | <https://redis.io/docs/latest/commands/expire/> | `01-ephemeral-session-ttl.md` §3.1、§9.3 I3 | 官方事实 |
| 裸键必须显式修复 | 同上；GT 不会补 TTL | 同上 | 同上 §3.1、§9.3 I1 | 官方事实 |
| 同槽/hash tag | Cluster 多键必须同 slot；hash tag 强制同槽 | <https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/> | `01-ephemeral-session-ttl.md` §3.4 | 官方事实 |
| 续期节流 60s | 无官方“会话级全键节流”标准；LibreChat 写时续期、LangGraph store 读续期均无节流 | <https://www.librechat.ai/docs/configuration/data_retention>、<https://docs.langchain.com/langsmith/configure-ttl> | `01-ephemeral-session-ttl.md` §7.1、§4.2、§8.1 | 官方事实 + 项目裁决 |
| 24h 滑动（不叠加固定保留期） | 本次样本无 24h 默认；LibreChat 默认 720h，CopilotKit 3/5/14 天，OpenAI Responses ≥30 天 | <https://www.librechat.ai/docs/configuration/data_retention>、<https://docs.copilotkit.ai/intelligence/threads-explained>、<https://developers.openai.com/api/docs/guides/your-data> | `01-ephemeral-session-ttl.md` §8.1 | 官方事实/官方示例 + 项目裁决 |
| 关联数据 5–30min 宽限 | 无厂商规定“入口 24h + 关联更长”；本方案按收口顺序定义 | — | `01-ephemeral-session-ttl.md` §9.1、§9.6 | 项目裁决 + 推断 |
| 清理用 sweeper，不靠通知 | `expired` 事件在删除时产生，可能延迟；Pub/Sub 会丢；Cluster 按节点 | <https://redis.io/docs/latest/develop/pubsub/keyspace-notifications/> | `01-ephemeral-session-ttl.md` §3.2–§3.3、§9.3 I9 | 官方事实 |
| run 租约 30s/心跳 10s/上限 1h；心跳同时续 run/stream | CopilotKit 锁 20s、心跳 15s、上限 1h（官方文档） | <https://docs.copilotkit.ai/intelligence/threads-explained> | `01-ephemeral-session-ttl.md` §5.3 | 官方事实（参照） + 项目裁决 |
| 压缩单飞 60s/20s + owner token/epoch | LibreChat Lua claim、Letta 会话锁；同一会话只允许一个压缩者 | — | `05-compaction-cost-cache.md` §3.5、§8 | 官方源码/项目裁决 |
| artifactRef 索引随会话（+30min） | ADK artifact 独立于 session；引用只存 id/hash/summary | <https://google.github.io/adk-docs/artifacts/> | `03-tool-result-artifacts.md` §7 Q3/Q4 | 官方事实 + 项目裁决 |
| 单一有序消息日志、user 先落 | ChatKit thread 是有序 items；user 在 respond 前落库；多项目只有一份顺序事实 | <https://developers.openai.com/api/docs/guides/chatkit>、<https://docs.ag-ui.com/concepts/events> | `ai-recovery-industry-2026-12-11/00-调研总结.md` §3.1、§5.1；`04-openai-chatkit.md` §1.1–§1.2 | 官方事实 + 推断 |
| 事实/派生分离；summary 是独立派生视图 | 成熟实现摘要只改模型视图/派生 checkpoint，原始历史保留 | <https://docs.langchain.com/oss/python/langchain/context-engineering>、<https://www.librechat.ai/docs/configuration/librechat_yaml/object_structure/summarization> | `ai-context-compaction-industry-2026-12-11/00-调研总结.md` §4.4、§6.1；`05-compaction-cost-cache.md` §8 | 官方事实 + 推断 |
| 待决卡仅 `{id,type,status}` 文本可投影；原始对象/未配对 tool call 不进 messages | HITL 保护是跨实现共同原则 | <https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume> | `02-task-agent-context-hitl.md` §5；`ai-context-compaction-industry-2026-12-11/00-调研总结.md` §4.2 | 官方事实 + 推断 |
| 工具结果 vs 业务产物双 TTL | ADK artifact 独立于 session；OpenAI file_id 是平台对象 | <https://google.github.io/adk-docs/artifacts/>、<https://developers.openai.com/api/docs/guides/your-data> | `03-tool-result-artifacts.md` §7 Q3/Q4 | 官方事实 + 推断 |
| 反馈存每会话 Redis HASH | 厂商无统一“临时会话反馈”标准；本项目既有边界要求 | — | AGENTS.md 第 25 行 | 项目裁决 |
| 低并发/单活跃 run | CopilotKit 同 thread 409；本场景选择单 run | <https://docs.copilotkit.ai/intelligence/threads-explained> | `01-ephemeral-session-ttl.md` §5.3 | 官方事实 + 项目裁决 |

**边界**：以上对照只说明“有依据/无依据”，不把任何厂商默认值写成产品契约；“本次样本未见”不等于行业不存在（`ai-temporary-dialogue-industry-2026-12-12/00-调研总结.md` §11）。

---

## 7. 持久化与多会话扩展边界

**本期（不实现）**

- Redis 是唯一存储；无 DB 写入、无长期记忆、无向量库、无跨会话检索。
- 单会话视图；多会话列表/切换 UI 不在本期范围，也不定义用户会话索引。

**保留的扩展缝**

1. **稳定 ID**：`conversationId/turnId/messageId/partId/runId/cardId/artifactId` 已足以支撑未来迁移；ID 不复用、不依赖 Redis 键名。
2. **只追加日志语义**：turn/message/part 以 `seq` 追加，FINAL 不可变；未来可落到持久化 append-only 存储，Redis 退化为缓存/租约。
3. **摘要覆盖范围**：`summaryCoveredSeq + promptVersion` 使未来可重建模型视图，不依赖 Redis 键布局。
4. **产物引用**：`artifactId + version + sha256` 已与业务域解耦；未来持久化不复制产物内容。
5. **多会话**：未来以 `conversationId` 分区、`{c:<cid>}` 同槽；新增用户级索引属于扩展，必须与 meta TTL/清理策略一起设计，避免“列表有、详情无”的漂移。

**明确的非目标/禁止**

- 本期不做“Redis + DB 双写”、不做旧数据迁移、不做兼容分支（项目尚未发布，AGENTS.md 第 5 行）。
- 未来若持久化：先定义新的存储契约与迁移方案，再切换；不得在现有代码中预埋双读双写。
- 长期记忆/语义检索不因“未来可持久”而提前引入；需要时单独评审（`ai-temporary-dialogue-industry-2026-12-12/00-调研总结.md` §9）。

---

## 8. 待裁决与未验证边界

### 8.1 待裁决（产品/主控）

| # | 问题 | 影响 | 当前建议 |
|---|---|---|---|
| Q1 | 24h 滑动是否为唯一到期规则？固定保留期是否明确排除在本期之外？ | 决定“回来还能不能继续” | 仅 24h 滑动；固定保留期不进入本期 |
| Q2 | 关联数据宽限取 5/30min 是否可接受？ | 影响半失效窗口与存储 | 按 §3.1 阶梯 |
| Q3 | 到期读取返回 410 还是 404？清理中返回什么？ | 前端文案与重试 | 已过期 410；清理中 409/425；从未存在 404 |
| Q4 | 用户“刷新/重连”是否算真实活动？ | 决定 TTL 是否被刷新放大 | 只算用户可见的主动继续；纯后台重连不算 |
| Q5 | 反馈是否需要超过会话生命周期？ | 影响 feedback TTL 与合规 | 本期随会话；分析需求走独立扩展 |
| Q6 | 异常输入边界的具体阈值（单请求/单会话/单键/stream）如何定？ | 影响长会话可用性与内存 | 先按 §2.4 原则采集真实分布，再裁决阈值 |
| Q7 | 会话到期时活跃 run 的收口窗口取 5min 是否足够？ | 影响结果完整性 | `min(租约到期, expiresAt+5min)` |

### 8.2 未验证边界（NOT_RUN）

- 未启动 Redis/Cluster，未验证 TTL 到期时点、清扫延迟、replica 行为、failover。
- 未验证 `EXPIRE ... GT` 在并发/裸键下的真实返回；未做多实例续期与 purge 竞态测试。
- 未验证 60s 节流对用户体验与写放大的实际影响；未做压测。
- 未测量单请求/单会话/单键/stream 的实际分布，因此未设定固定阈值；未验证边界拒绝路径。
- 未实现任何代码；本文所有规则是设计裁决，不是运行结果。

---

## 附：术语与键角色速查

| 术语 | 一句话 |
|---|---|
| 事实 | 五份：F1 对话（conversation/turn/message/part/feedback）、F2 执行现场（run/lease）、F3 待决卡、F4 业务产物（artifactRef）、F5 UI/传输（streamFrame） |
| 投影 | 从事实重建的视图（summary 覆盖视图/模型上下文/UI 展示投影） |
| `expiresAt` | `lastUserActivityAt + 24h`，产品可见到期；不叠加固定保留期 |
| 宽限 | 键 TTL 相对 `expiresAt` 的额外分钟数，只用于收口/顺序 |
| 裸键 | `TTL=-1` 的会话键；GT 不会补 TTL，必须显式修复 |
| 同槽 | 同一 `{c:<conversationId>}` hash tag 下的键落在同一 Cluster slot |
| guard | 每会话的清理守卫；`PURGING/PURGED`，比数据活得更久 |
| 收口窗口 | 会话到期后允许活跃 run 结束/终止的短窗口 |
