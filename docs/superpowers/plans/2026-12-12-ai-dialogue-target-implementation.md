# AI 对话目标方案 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**状态：已授权开工（2026-12-13）。** 用户已明确“开始吧”授权按本计划与目标方案施工；B0 规格冻结见 `docs/superpowers/plans/2026-12-13-ai-dialogue-target-b0-freeze.md`，架构裁决见 `docs/delivery/ai-dialogue-architecture-rulings-2026-12-13.md`。压缩按 03 的既定规格**默认启用**（溢出保护），不存在"是否启用"的裁决门。仍待实测校准的只有 04 §5 的数值（预算阈值、`W`/`O` 生效值、缓存参数、TTL 宽限）。执行前必须重新核对 `AGENTS.md` 与 `docs/delivery/development-standards.md`。

**Goal:** 交付一套 Redis-only、24h 滑动、多实例可协调的临时任务型对话能力：五份事实各归其位，模型每轮只读一份投影；业务产物独立于会话生命周期。

**Architecture:** 无状态应用层从 Redis 读取对话事实/执行现场/待决卡/传输游标，结合业务域的只读任务状态与产物引用，构建单轮模型投影；写路径通过 run 身份 claim 单飞，TTL 由单一活动时钟驱动，清理由幂等 sweeper 兜底。持久对话、多会话、长期记忆只保留接口边界，不实现。

**Tech Stack:** Java 21 + Spring Boot（后端）、Spring AI `OpenAiApi` 链路（DeepSeek Chat Completions）、Redis Cluster（AI 会话唯一存储）、SSE（传输）、项目现有前端框架 + Tailwind/lodash（仅按既有工具链，不新增依赖）。不引入新依赖，除非先取得用户明确授权。

**Spec:** `docs/superpowers/specs/2026-12-12-ai-dialogue-target/00-目标方案总览.md`（架构与事实分层）、`01-领域模型与Redis生命周期.md`、`02-运行恢复与交互规格.md`、`03-模型上下文与压缩规格.md`、`04-扩展边界与决策.md`（边界与裁决）、`06-完整测试用例.md`（验收用例）。执行前必须确认 01–03 已存在且与 00/04 术语一致；不一致时先停下对齐，不得按单册自行解释。业界依据以 `docs/research/ai-temporary-dialogue-industry-2026-12-12/00-调研总结.md` 为入口，需要细节时再读同目录 01–05。

## Global Constraints

- **AI 会话数据只落 Redis**：transcript、run 现场、待决卡、租约、guard、游标一律不得读写数据库表；业务表不得被借作会话状态存储（AGENTS 第 25 行）。
- **24h 滑动，不叠加固定保留期**：TTL 只由真实用户活动推进；只增不减（`EXPIRE ... GT`）；裸键必须创建即带 TTL 并显式修复；清理宽限为 `meta/turns/turn:*` +5min、`pending/summary/feedback/artifactRefs` +30min；不设 `createdAt + 固定天数` 上限（AGENTS 第 40 行；01 C4/§3.1；调研 01 §3.1）。
- **多实例 + Redis Cluster**：跨实例操作必须有共享协调、幂等、代次/fence、同槽保证；禁用进程内锁、ThreadLocal、本地文件作为唯一事实源（AGENTS 第 40 行）。
- **模型调用不设并发配额**：按用户裁决删除模型并发上限与一切请求限流/配额；所有直接/间接模型调用（含摘要、重试、后台任务）只受超时、重试、连接与请求队列上限约束（裁决 R2；AGENTS 资源管理条）。
- **业务产物独立**：产物在业务库/对象存储，按业务 TTL；会话只存引用信封，删除互不级联（调研 03 §7 Q3）。
- **压缩默认启用**：按 03 §4–§8 作为溢出保护默认生效；低频按需同步触发（先裁剪大工具结果、再增量摘要）；预算阈值/保留比例是初始参考，待真实负载校准；不设"是否启用"的功能开关。
- **待决项保护**：待决卡/审批记录不进入模型输入、不被摘要；压缩只覆盖已闭合轮次（调研 02 §4.2、§5.3）。
- **无兼容分支**：不保留旧逻辑/旧协议/旧数据格式兼容，不做双读双写（AGENTS 第 5 行）。
- **交互 schema 固定**：只做选择卡 + 筛选卡 + 确认，不回扩为通用筛选/通用表单（AGENTS 第 67 行）。
- **结构化识别**：意图/路由只用工具调用与明确业务状态，禁止关键字/正则/示例值匹配（AGENTS 第 43 行）。
- **序列化边界**：模型协议值用 `ModelOptionsUtils.OBJECT_MAPPER` 派生 reader/writer；展示与非模型状态用 `AiJsonUtils.OBJECT_MAPPER`（AGENTS 第 47 行）。
- **提交门禁**：逐文件逐 hunk 审查、`development-standards` 记录与指纹、格式化/编译证据、中文提交信息；不把 `NOT_RUN` 写成 PASS（AGENTS 第 7–19 行）。
- **不新增依赖**；公共能力复用顺序按 AGENTS 第 27 行。

## Review Focus

以下五类输入/失败模式最可能伤到使用者，且不是任何单个任务的"顺带产物"；每一条都在指定任务的测试里钉住。

1. **同一会话并发两个请求** → 期望：只允许一个 run/压缩 claim 生效，另一请求不产生第二份摘要或第二套收口（测试在 B3）。
2. **会话键是裸键（无 TTL）** → 期望：创建即带 TTL；续期遇到无 TTL 键返回 0 时走显式修复，而不是静默永久保留（测试在 B4）。
3. **刷新页面/重连** → 期望：只读回放，不触发工具、不重复创建导出作业（测试在 B6）。
4. **待决卡落在压缩/裁剪窗口内** → 期望：待决项不被摘要、不被裁剪；含待决审批的消息被保护（测试在 B7；B2 的投影裁剪测试同时断言裁剪边界不跨过待决轮）。
5. **会话到期/删除** → 期望：只删会话事实与引用，不删业务产物；引用失效返回"不可再取"而不是空内容（测试在 B5）。

---

## 批次依赖与施工时序

```mermaid
flowchart LR
  B0["B0 规格冻结"] --> B1["B1 事实与存储契约"]
  B1 --> B2["B2 投影与预算"]
  B1 --> B3["B3 恢复与单飞"]
  B1 --> B4["B4 TTL / 清扫 / guard"]
  B2 --> B5["B5 Artifact 引用"]
  B2 --> B6["B6 传输与前端交互"]
  B3 --> B6
  B2 --> B7["B7 压缩（默认启用）"]
  B3 --> B7
  B5 --> B7
  B4 --> B8["B8 逐用例复测与收口"]
  B5 --> B8
  B6 --> B8
  B7 --> B8
```

```mermaid
sequenceDiagram
  participant P0 as B0 规格冻结
  participant P1 as B1 事实与存储
  participant P2 as B2 投影与预算
  participant P3 as B3 恢复与单飞
  participant P4 as B4 TTL与清扫
  participant P5 as B5 Artifact
  participant P6 as B6 传输与前端
  participant P7 as B7 压缩（默认启用）
  participant P8 as B8 逐用例复测
  P0->>P1: 词汇表 + 验收矩阵
  P1->>P2: 快照 / 追加 / 摘要视图接口
  P1->>P3: run 现场与 pending 读接口
  P1->>P4: key 规范 + TTL 时钟
  P2->>P5: artifactRef 投影
  P2->>P6: 投影与事件契约
  P3->>P6: 恢复接口
  P2->>P7: 预算决策（含 q/h/m/worthCompacting）
  P3->>P7: 租约 + fence
  P5->>P7: artifactRef 投影
  P4->>P8: 过期与清理场景
  P5->>P8: 引用失效场景
  P6->>P8: 刷新/停止/拒绝场景
  P7->>P8: 压缩场景（默认启用）
```

**可并行关系**：B1 完成后，B2/B3/B4 可三线并行；B5 与 B6 在 B2 接口冻结后并行（B6 另需 B3）；**B7 必须等 B2、B3、B5 三者接口冻结后才启动**，与 B6 并行；B8 必须等全部前序批次收口。并行仅限**资源完全隔离**的用例/批次（06 §2.2 第 3 条）。

**路径说明**：本计划遵守"不读当前产品代码"的约束，**不指定现有实现文件路径**。"Files" 只给未来应交付的**逻辑模块**、**文档**与**测试域**；具体包/目录由执行期按既有工程结构落位，并在此计划获批后补一份"落位映射"（只写模块→路径，不改本计划语义）。

**测试执行规则（全局，遵循 06 §2.2）**：每个用例按单点执行——一条命令/一次操作只覆盖一个用例 ID；禁止整包、整域、整目录批量或全量回归脚本。下文"运行测试域 X"均指**逐用例单独运行并各自生成证据包**。不同用例可并行，但共享 Redis/端口/浏览器/业务数据时必须隔离（独立 DB index、端口、profile、租户、会话）；真实模型、压缩、故障注入用例默认单并发。某域 P0 失败即停该域，不影响其他域继续取证。

---

### Task B0: 规格冻结与验收矩阵

**Files:**
- Modify: `docs/superpowers/specs/2026-12-12-ai-dialogue-target/00-目标方案总览.md`（如需补词汇）
- Modify: `docs/superpowers/specs/2026-12-12-ai-dialogue-target/04-扩展边界与决策.md`（回填校准结果）
- Modify: `docs/superpowers/specs/2026-12-12-ai-dialogue-target/06-完整测试用例.md`（追加"验收矩阵"一节；不新建平行文档）

**Interfaces:**
- Consumes: 00/04 的术语（五份事实、模型投影、会话租约、引用信封）。
- Produces: 一份"06 域/用例 → 批次"的完整映射；后续所有批次按映射领取验收项。

**域 → 批次映射（覆盖 06 全部 24 域、184 用例）**

| 06 域 | 主题 | 主责批次 |
| --- | --- | --- |
| D00 | 基线与边界 | B0、B8 |
| D01 | 领域与 Redis | B1、B4 |
| D02 | TTL/裸键/清理 | B4 |
| D03 | 消息顺序/幂等 | B1 |
| D04 | SSE 快照/增量 | B6 |
| D05 | 刷新与推进 | B6 |
| D06 | 断连/停止/取消/拒绝 | B3、B6 |
| D07 | 创建/双卡/导出/下载 | B6、B5 |
| D08 | 选择默认/草稿 | B6 |
| D09 | 筛选条件 | B6、B2 |
| D10 | 空数据成功 | B2、B6 |
| D11 | 思考/滚动/输入 | B6 |
| D12 | 会话过期 | B4、B6 |
| D13 | 赞踩 | B1（feedback 存储）、B6（展示） |
| D14 | Artifact | B5 |
| D15 | 上下文预算 | B2 |
| D16 | 压缩 | B7 |
| D17 | prompt cache | B7、B2 |
| D18 | 真实 DeepSeek | B8 |
| D19 | Cluster | B3、B4 |
| D20 | 租户/用户隔离 | B1、B6 |
| D21 | 多页签边界 | B6 |
| D22 | 性能与资源 | B8 |
| D23 | 故障注入 | B3、B4、B7、B8 |

- [ ] **Step 1: 写验收矩阵（先失败）**

在 06 追加矩阵：逐域列出 `域 / 用例 ID / 期望 / 主责批次`，必须覆盖 D00–D23 共 **24 域、184 用例**；不得只列场景摘要。此时有域尚未映射，自检应报"缺口"。

- [ ] **Step 2: 运行矩阵自检，确认失败**

Run: 按 06 文档约定执行覆盖自检（无自动化时用人工核对表）。
Expected: FAIL——存在未映射用例/域。

- [ ] **Step 3: 补齐缺口与术语**

逐条补齐 184 个用例的批次归属（双卡、选择草稿、筛选、空数据、思考输入、赞踩、预算、缓存、真实 DeepSeek、隔离、性能、多页签边界均需有归属）；统一术语（"待决卡"、"artifactRef"、"会话租约"、"投影"、"summaryCoveredSeq"）。

- [ ] **Step 4: 运行自检，确认通过**

Expected: PASS——24 域、184 用例全部有批次归属，无孤儿用例。

- [ ] **Step 5: 文档审查与提交门禁**

更新 04 §5 的校准状态；独立审查本批文档；按 AGENTS 记录 `development-standards` 并中文提交。

---

### Task B1: 事实模型与存储契约

**Files:**
- 逻辑模块：`conversation-fact-store`、`pending-card-registry`
- 文档：`01-领域模型与Redis生命周期.md`（键规范、TTL 时钟、状态机）
- 测试域：`conversation-fact-store`（契约/并发）、`pending-card-registry`

**Interfaces:**
- Consumes: B0 的术语与矩阵。
- Produces（后续批次只依赖这些签名）：
  - `ConversationSnapshot load(String conversationId)`——按 turns ZSET 顺序游标每批 64 读取；先记 ZCARD/version，读完核 version，变化返回版本冲突，不静默截断
  - `void create(String conversationId, Instant createdAt)`——只建 meta/owner/TTL，epoch=1/version=0/序号=0；创建与 append 分离
  - `long append(String conversationId, TurnFact turn)`——只写已存在会话；`TurnFact` 必须显式携带当前 epoch（0 非法）；被接受的新事实在 Lua 内校验 requestedEpoch==meta.epoch 并原子+1，返回实际 epoch；`(conversationId, clientRequestId)` 幂等重放返回原 epoch，不推进；服务端按 `turnSeq→messageSeq→partSeq` 定序，并校验 tool_call/tool_result 配对
  - `long putSummaryView(String conversationId, SummaryView view, long expectedEpoch)`——摘要**派生视图**，独立键；`summaryCoveredSeq` 只增，接受写入推进 epoch
  - `long advanceSummaryCoveredSeq(String conversationId, long summaryCoveredSeq, long expectedEpoch)`——单调前进；summary view 不存在时拒绝；无变化不推进 epoch
  - `long putFeedback(String conversationId, FeedbackFact feedback, long expectedEpoch)`；`long cancelFeedback(String conversationId, String messageId, long expectedEpoch)`——按 message 改赞/取消/幂等，失败保留旧值；幂等/无变化不推进 epoch
  - `void touch(String conversationId, Instant activityAt)`——只延长不缩短，60s 节流；不推进 epoch
  - `PurgeResult delete(String conversationId, long expectedEpoch)`——B4 系统 purge，不要求用户上下文；第二参数是当前 meta.epoch，系统身份 + epoch 授权；purge 不推进 epoch，分批删除，部分失败保留 PURGING
  - `List<PendingCard> listPending(String conversationId)`；`long closeCard(String conversationId, String cardId, PendingStatus status, long expectedEpoch)`，`PendingStatus ∈ {PENDING, APPROVED, REJECTED, CANCELLED, EXPIRED}`；同槽 CAS，首个终态优先
  - `long putPending(String conversationId, PendingCardFact card, long expectedEpoch)`；`long currentEpoch(String conversationId)`
  - `void putPending(String conversationId, PendingCardFact card)`——待决卡创建入口，初始状态必须 PENDING
  - 键规范：所有会话键同槽 `{c:<conversationId>}`，创建即带 TTL；`epoch` 为单调代次，purge fence 直接取 `meta.epoch`（不设独立 `meta.fence`）；不设跨槽 card 索引。

- [ ] **Step 1: 写失败测试（契约）**

断言：`load` 未知会话返回空快照；`append` 后 `load` 可见且顺序稳定；`putSummaryView` **不改变** 任何 turn/message，且 `summaryCoveredSeq` 只能前进；`putFeedback` 只进入 feedback HASH、不出现在 `messages`；`touch` 只延长不缩短；`delete` 后 `load` 为 EXPIRED 且同 epoch 的 `touch` 被拒绝。测试名：`fact_store_contract_*`。

- [ ] **Step 2: 运行，确认 RED**

Run: 后端测试域 `conversation-fact-store`（逐用例单点执行）。
Expected: FAIL（接口不存在 / 行为未实现）。

- [ ] **Step 3: 实现最小契约**

只实现上述语义；摘要视图与历史分开存储；键创建统一走"带 TTL 创建"，不提供无 TTL 入口；`delete` 写 guard/tombstone 后再删数据。

- [ ] **Step 4: 运行，确认 GREEN**

Expected: PASS（契约全绿）。

- [ ] **Step 5: 待决卡状态与投影测试**

断言：`closeCard` 分别产生 `APPROVED/REJECTED/CANCELLED/EXPIRED`，四者互不混同（`EXPIRED` 与 `CANCELLED`、`REJECTED` 均不同）；`listPending` 返回 `{id,type,status}`，不含原始 `tool_call` 参数。Run 后 Expected: PASS。

- [ ] **Step 6: 并发测试（为 B3 的单飞测试打底）**

测试：同 `conversationId` 两线程同时 `append` + `touch`，断言序号不重复、TTL 不缩短、无异常。Run 后 Expected: PASS。

- [ ] **Step 7: 文档 + 审查 + 提交门禁**

在 01 写键规范与状态机；独立审查；`development-standards` 记录；中文提交。

---

### Task B2: 模型投影与预算策略

**Files:**
- 逻辑模块：`projection-builder`、`budget-policy`
- 文档：`02-运行恢复与交互规格.md`（投影字段）、`03-模型上下文与压缩规格.md`（预算）
- 测试域：`projection-builder`、`budget-policy`

**Interfaces:**
- Consumes: B1 的 `ConversationSnapshot`、`List<PendingCard>`。
- Produces:
  - `ModelProjection build(ProjectionInput in)`；`ProjectionInput = {systemRules, taskView, pendingCards, recentTurns, toolResults}`；`PendingCardView = {id, type, status}`
  - `BudgetDecision evaluate(UsageAnchor usage, BudgetConfig cfg)`；`BudgetDecision = {P, T, B, q, h, m, worthCompacting, shouldCompact}`；`T = min(0.8W, B)`，`B` 为显式扣减后的可用预算
  - 投影中待决卡只以 `{id,type,status}` 业务文本出现；**原始未完成 `tool_call` 不进入 `messages`**。

- [ ] **Step 1: 写失败测试（投影）**

断言：投影包含 system、最近 N 轮、当前 taskView；待决卡只出现 `{id,type,status}`，**不含原始未完成 `tool_call`**、不含卡片正文；工具结果按"最近一轮原文、更早摘要/预览"裁剪，且**裁剪边界不跨过待决卡所在轮次**；字段顺序稳定（便于前缀缓存）。

- [ ] **Step 2: 运行，确认 RED**

Expected: FAIL。

- [ ] **Step 3: 实现投影构建**

最小实现：按输入组装 `messages/tools/system`；不做摘要、不发模型调用。

- [ ] **Step 4: 运行，确认 GREEN**

Expected: PASS。

- [ ] **Step 5: 写失败测试（预算与决策对象）**

断言：`T = min(0.8W, B)`；`BudgetDecision` 必含 `q/h/m` 与 `worthCompacting`；`P ≤ T` 时 `shouldCompact=false`；缺 usage 锚点时返回"需重估"而不是猜测；未定义 `S` 不得出现。

- [ ] **Step 6: 实现 `BudgetPolicy` 并转 GREEN**

Run: 测试域 `budget-policy`（逐用例单点）。Expected: PASS。

- [ ] **Step 7: 文档 + 审查 + 提交门禁**

在 02/03 写投影字段与预算口径；独立审查；记录；提交。

---

### Task B3: 恢复、待决项与单飞

**Files:**
- 逻辑模块：`recovery-coordinator`、`claim-coordinator`
- 文档：`02-运行恢复与交互规格.md`（刷新/停止/拒绝/恢复）
- 测试域：`recovery-coordinator`、`claim-coordinator`

**Interfaces:**
- Consumes: B1 的 `load`/`currentEpoch`/`listPending`/`closeCard(conversationId, cardId, status, expectedEpoch)`；B2 的 `build`（只读展示）。
- Produces:
  - `RecoveryView resume(String conversationId, String runId, ResumeCommand cmd)`；`ResumeCommand = {cardId, decision, expectedVersion}`
  - `Optional<ClaimToken> tryClaim(ClaimRequest req)`；`ClaimRequest = {conversationId, runId, kind, ownerToken}`；`ClaimToken = {ownerToken, fence, expiresAt}`
  - 租约：每 `conversationId` 一把，`SET key <ownerToken> NX PX 60000`；执行期每 20s 用 Lua 比较 `GET==ownerToken` 续租；释放必须 compare-and-delete。

- [ ] **Step 1: 写失败测试（展示 vs 执行）**

断言：`resume` 只返回 `RecoveryView`（消息、现场、待决卡），**不产生**工具调用或作业创建；版本不匹配返回"现场已变化"；陈旧 card 返回"需重新询问"。

- [ ] **Step 2: 运行，确认 RED**

Expected: FAIL。

- [ ] **Step 3: 实现 `recovery-coordinator`**

只读重建；执行入口单独存在，且必须携带 `cardId+decision+version`；`stop→CANCELLED`、`reject→REJECTED`、到期未决→`EXPIRED`，三者不得合并。

- [ ] **Step 4: 运行，确认 GREEN**

Expected: PASS。

- [ ] **Step 5: 写失败测试（单飞，Review Focus #1）**

测试：同 `(conversationId, runId, kind)` 两次 `tryClaim`，断言只有第一次成功、第二次返回 empty；不同 `ownerToken` 不能续持/释放；租约过期后可再 claim；续租失败即视为丢失。

- [ ] **Step 6: 实现 `claim-coordinator`（Redis 原子 + 续租）并转 GREEN**

Run: 测试域 `claim-coordinator`（逐用例单点，含并发）。Expected: PASS。

- [ ] **Step 7: 文档 + 审查 + 提交门禁**

在 02 写"展示只读、执行显式"与状态区分；独立审查；记录；提交。

---

### Task B4: TTL 续期、清扫与 guard

**Files:**
- 逻辑模块：`ttl-policy`、`ttl-sweeper`、`purge-guard`
- 文档：`01-领域模型与Redis生命周期.md`（续期、清扫、回收）
- 测试域：`ttl-policy`、`ttl-sweeper`、`purge-guard`

**Interfaces:**
- Consumes: B1 的键规范与 `touch`/`delete`。
- Produces:
  - `Instant nextDeadline(Instant lastActivityAt)`
  - `SweepResult sweepOnce(int limit)`；结果含 `scanned/purged/skippedByGuard/failed`
  - `boolean isPurgeAllowed(String conversationId, long expectedEpoch)`——实现使用 B1 `currentEpochForSystem` 读取 meta/guard 的 epoch

- [ ] **Step 1: 写失败测试（裸键，Review Focus #2）**

断言：对无 TTL 的会话键执行续期，返回"需修复"且不静默成功；修复后 TTL 存在；`GT` 不允许缩短。

- [ ] **Step 2: 运行，确认 RED**

Expected: FAIL。

- [ ] **Step 3: 实现 `ttl-policy` 与修复路径**

创建即带 TTL；续期前检测 TTL；无 TTL 走显式修复并记录结构化错误。

- [ ] **Step 4: 运行，确认 GREEN**

Expected: PASS。

- [ ] **Step 5: 写失败测试（清扫与 guard）**

断言：到期会话被保洁一次；重复清扫幂等；删除开始后 `touch` 被 guard 拒绝；清扫失败不吞错、可重试；**续期结果就是 `now+24h`，不出现 `createdAt+固定天数` 上限**。

- [ ] **Step 6: 实现 `ttl-sweeper`/`purge-guard` 并转 GREEN**

Run: 测试域。Expected: PASS。

- [ ] **Step 7: 文档 + 审查 + 提交门禁**

在 01 写状态机与清扫顺序；独立审查；记录；提交。

---

### Task B5: Artifact 引用与产物边界

**Files:**
- 逻辑模块：`artifact-ref`（信封、解析、失效）
- 文档：`03-模型上下文与压缩规格.md`（信封与取回）、`04-扩展边界与决策.md`（产物 TTL 引用处）
- 测试域：`artifact-ref`

**Interfaces:**
- Consumes: B2 的投影（`artifactRef` 字段）、业务域的任务/产物只读接口。
- Produces:
  - `ArtifactRef ref(String artifactId, String hash, long version, String summary)`——`artifactRef` 归业务产物（F4），会话只存引用
  - `ResolvedArtifact resolve(ArtifactRef ref)`；失败返回 `Gone`（不是空内容）
  - 取回一律走业务鉴权，引用不带凭据。

- [ ] **Step 1: 写失败测试（信封投影）**

断言：投影只含 `artifactId/hash/version/summary/preview`，不含正文/签名 URL；缺失 hash 时标记"引用不可验证"。

- [ ] **Step 2: 运行，确认 RED**

Expected: FAIL。

- [ ] **Step 3: 实现信封与解析**

最小实现：按 id+hash 解析；hash 不匹配返回 `Gone`；不触发任何工具。

- [ ] **Step 4: 运行，确认 GREEN**

Expected: PASS。

- [ ] **Step 5: 写失败测试（Review Focus #5）**

断言：删除会话只删引用，产物仍可解析；引用过期返回 `Gone`；恢复路径不重新创建作业。

- [ ] **Step 6: 转 GREEN 并补文档**

Run: 测试域 `artifact-ref`。Expected: PASS。更新 03/04；独立审查；记录；提交。

---

### Task B6: 传输与前端交互（刷新/停止/拒绝）

**Files:**
- 逻辑模块：`transport-stream`（SSE、回放游标）、`ui-flows`（刷新/停止/拒绝/恢复/赞踩）
- 文档：`02-运行恢复与交互规格.md`（交互矩阵）
- 测试域：`transport-replay`、`ui-refresh-stop-reject`、`feedback`

**Interfaces:**
- Consumes: B2 的 `ModelProjection`、B3 的 `RecoveryView`、B1 的 feedback 存储。
- Produces:
  - `ReplayPage replay(String conversationId, String cursor)`；`void emit(String conversationId, StreamEvent event)`
  - `void submitFeedback(String conversationId, FeedbackFact feedback)`（赞踩，归对话事实；UI 只做展示缓存）
  - 前端动作契约：`refresh（只读）`、`stop（run→CANCELLED）`、`reject（card→REJECTED，携带 cardId）`、`confirm（携带 cardId+version）`。

- [ ] **Step 1: 写失败测试（刷新只读，Review Focus #3）**

断言：`refresh` 路径不产生工具调用、不创建作业、不写 transcript；重复刷新结果稳定（幂等）。

- [ ] **Step 2: 运行，确认 RED**

Expected: FAIL。

- [ ] **Step 3: 实现只读回放与游标**

按 `lastSeenEventId` 续传；换会话走全量回放；不改变事实。

- [ ] **Step 4: 运行，确认 GREEN**

Expected: PASS。

- [ ] **Step 5: 写失败测试（停止/拒绝/恢复 + 状态区分）**

断言：`stop` 使 run→`CANCELLED` 并保留已提交产物；`reject` 使 card→`REJECTED`（与 `CANCELLED` 不同状态）；`confirm` 版本不匹配返回"现场已变化"；三者都不重复创建作业。

- [ ] **Step 6: 写失败测试（赞踩归属）**

断言：赞踩写入该 `conversationId` 的 feedback HASH（`messageId/rating/reasonCode`），不写业务表、不复制消息正文；跨用户不可见。

- [ ] **Step 7: 实现并转 GREEN**

Run: 测试域 `ui-refresh-stop-reject`、`feedback`（逐用例单点）。Expected: PASS。

- [ ] **Step 8: 文档 + 审查 + 提交门禁**

在 02 写交互矩阵；独立审查；记录；提交。

---

### Task B7: 压缩（默认启用，溢出保护）

**Files:**
- 逻辑模块：`compaction-policy`（触发、选段、摘要、发布）
- 文档：`03-模型上下文与压缩规格.md`（压缩流程与收益）
- 测试域：`compaction-policy`、`compaction-guard`

**Interfaces:**
- Consumes: B2 的 `BudgetDecision`（含 `q/h/m`、`worthCompacting`）、B3 的 `ClaimToken`（续租/compare-and-delete）、B5 的 `artifactRef` 投影。
- Produces:
  - `Optional<CompactionPlan> plan(BudgetDecision d, ConversationSnapshot s)`；`CompactionPlan = {P, T, B, fromSeq, toSeq, keepTail, summaryCoveredSeq, q, h, m, worthCompacting, summaryRequest}`
  - `void apply(CompactionPlan p, ClaimToken token)`——只写 `summaryView` 并推进 `summaryCoveredSeq`，**不修改/替换任何历史消息**。
  - 次数：每 run 常规阈值压缩最多 1 次；确认 overflow 另允许 1 次；均由同一会话租约 + fence 保护。

- [ ] **Step 1: 核对规格版本**

核对 03 §4–§8（触发、裁剪、摘要、溢出）与初始参数，按规格实现；**不设"是否启用"开关**，压缩作为溢出保护默认生效。

- [ ] **Step 2: 写失败测试（待决项保护，Review Focus #4）**

断言：`plan` 的区间不覆盖 pending 卡所在消息；含待决审批的消息被排除；压缩后 token 估算低于 `T`；**所有轮次 `reasoning_content` 逐字保留**。

- [ ] **Step 3: 运行，确认 RED**

Expected: FAIL。

- [ ] **Step 4: 写失败测试（超出阈值但不划算）**

构造 `P > T` 且 `worthCompacting=false`（`q/h/m` 判定不划算）：断言不发起摘要调用、不产生新 `summaryView`、`summaryCoveredSeq` 不变、当前视图保持旧值。测试名：`compaction_not_worth_keeps_view`。

- [ ] **Step 5: 运行，确认 RED**

Expected: FAIL（实现尚未按 `worthCompacting` 短路）。

- [ ] **Step 6: 实现选段与发布**

先裁剪工具结果；仍超阈值且 `worthCompacting=true` 才摘要；摘要请求复用原前缀 + 末尾指令；发布只写派生 `summaryView` + 单调推进 `summaryCoveredSeq`，原始事件与历史不动。

- [ ] **Step 7: 运行，确认 GREEN**

Run: 测试域 `compaction-policy`（逐用例单点）。Expected: PASS。

- [ ] **Step 8: 失败降级与租约测试**

断言：摘要失败保留旧视图；租约丢失/续租失败放弃发布；压缩后仍超阈值回退；provider 溢出才触发恢复；重试最多 1 次（常规与溢出不混计）。

- [ ] **Step 9: 文档 + 审查 + 提交门禁**

更新 03；独立审查；记录；提交。

---

### Task B8: 逐用例复测与收口（单点执行）

**Files:**
- 文档：`06-完整测试用例.md`（结果回填）、`00`/`04`（状态更新）
- 测试域：`e2e-scenario-suite`、`multi-instance-consistency`

**Interfaces:**
- Consumes: B1–B7 的全部接口。
- Produces: 一份"用例 ID → 证据（日志/断言/截图路径）"的验收记录；覆盖 06 全部 **24 域、184 用例**；未通过项标 `NOT_RUN` 或失败原因。

- [ ] **Step 1: 按 B0 映射逐用例单点复测**

按 B0 的"域 → 批次"映射，逐个执行 06 的 184 个用例（D00–D23）：每条一条独立命令/一次独立操作、各自证据包；**禁止整包、整域、全量回归脚本**（06 §2.2）。重点逐条覆盖：双卡（D07）、选择草稿（D08）、筛选（D09）、空数据（D10）、思考输入（D11）、赞踩（D13）、Artifact（D14）、预算（D15）、压缩（D16）、缓存（D17）、真实 DeepSeek（D18）、Cluster（D19）、隔离（D20）、性能（D22）、故障注入（D23）。

- [ ] **Step 2: 多实例一致性复测（逐用例、隔离资源）**

同会话并发请求、并发续期、并发清扫、claim 竞争，各自作为独立用例执行；共享 Redis/端口时串行或使用独立 DB index/租户；断言无双份 `summaryView`、无 TTL 回退、无复活。

- [ ] **Step 3: 真实模型回归（按 AGENTS 启动方式）**

按 AGENTS 的 jar/端口/日志/健康检查口径启动；核对 `provider=deepseek model=deepseek-flash`、`redis.available:true`；记录日志路径。

- [ ] **Step 4: 失败项处理**

只修真实失败；不把 `NOT_RUN` 写成 PASS；不通过降级/采样掩盖。修复后重跑对应场景。

- [ ] **Step 5: 文档收口**

回填 06 结果；更新 00/04 的边界状态（仍未实现项保持"不实现"）；列出剩余风险。

- [ ] **Step 6: 最终审查与提交门禁**

独立审查全量 diff 与证据；`development-standards` 记录；中文提交；提交后核对 `check-d6-sync`（若适用）。

---

## 批次完成定义（DoD）

1. 该批每个用例**单点通过**，且失败测试曾真实经历 RED；证据包按用例独立生成。
2. 对应文档已更新（00/01/02/03/04/06 中至少一处），术语与 00 一致。
3. 独立审查通过；`development-standards` 记录指纹与最终暂存一致。
4. 提交信息为中文，说明"变更前 → 变更后"。
5. 未引入本计划外的能力（尤其 04 §2 清单）。

## 不做什么（计划层重申）

- 不实现长期记忆、向量库、多会话 UI、持久化迁移、复杂后台（04 §2）。
- 不为"以后可能持久化"预埋双写或兼容分支。
- 不在本计划中指定现有实现文件路径；执行期落位映射另行补充，且不得改变本文语义。
- 本计划不构成开工指令；开始前必须有 00/04 批准，且 04 §5 的数值校准计划已明确（不改变规格语义）。
