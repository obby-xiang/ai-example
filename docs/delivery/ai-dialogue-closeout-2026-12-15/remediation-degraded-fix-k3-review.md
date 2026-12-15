# 独立 K3.1 Pro 方案审查：degraded/64 键续期返修

- 审查仓库：`<REPO_ROOT>`
- 审查对象：`remediation-degraded-fix-plan.md`、DS 审查、施工报告及证据日志、01 §3.3–3.7、B0、R34/R36/R37、当前 Snapshot/Event/B1 实现。
- 身份自证：`{"agentId":"agent-1837","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1837","usageModel":"kimi-code/k3.1-pro","usageTime":1797321230319}`。四项身份/模型字段均符合要求；核验时 `usageTime` 距当前时间约 5 分钟，有效。
- 审查方式：只读静态审查；未修改生产/测试，未运行测试或编译，未执行 Git 写操作，未派发子 agent，未使用 CU。本文是唯一写入文件。

## Verdict

**CHANGES_REQUIRED**

阻断项是方案第 2 项：Snapshot GET 全量重新投影的候选及其“物化后 turn 缺失、无新事件仍须立即翻转 degraded”的测试要求，违反 R36 的物化 Snapshot、读侧同拍和 `(version,coveredSeq)` 去重契约，也引入不必要的全历史读取放大。第 1 项还需把“预期非空页为空”明确归为 fail-closed。第 3 项 TTL 修正与第 4 项证据/交付要求可批准。

## 一、Snapshot 同源与性能：明确选择

### 1.1 必须保留物化 Snapshot GET，不得重新投影

本审查明确选择：

1. `AiController.conversationSnapshot` 继续调用 `ConversationEventStore.snapshot`；不得在控制器或 `RedisConversationEventStore.snapshot` 中改调 `ConversationSnapshotProjector.project`，也不得在 GET 中追加全量 `facts.load` 或逐 turn 完整性探测。
2. `RedisConversationEventStore.SNAPSHOT_SCRIPT` 继续一次只读 Lua 读取单个已物化 JSON，并同拍校验 owner/schema/guard/expiry、FINALIZING、`meta.eventSeq/runVersion/activeRunId/runStatus`、Stream 首尾与 eventTrim。当前实现正位于 `backend/src/main/java/com/example/configmgr/ai/run/RedisConversationEventStore.java:341-393`、`:1072-1082`，与 R36 相符。
3. `degraded` 在 B1 `load` 读取时计算，在 canonical Snapshot 物化时进入同一 JSON，并由 `applyCandidate/withPosition/terminal/switch/snapshotTemplate` 保留。Snapshot API 返回的是其 **`(version,coveredSeq)` 所标识时点的 canonical 完整性**，不是对随后任意带外 Redis 键变化的即时担保。
4. `/history` 继续通过当次 B1 `load` 返回当次读取的 `degraded`。两者的“同源”是都以 B1 facts 为事实来源并经同一投影语义产生，不要求一个是物化读取、另一个是实时读取的 API 在带外键删除后仍同时返回相同标志。
5. 性能口径固定为：Snapshot GET 只做常数个 Redis 键/命令检查，不做 O(turns) B1 分页读取；append/replay/heartbeat 保持既有 O(delta) 事件路径；全量 B1 分页只留在 history 和 canonical 物化路径。Snapshot 响应体及其 JSON 编解码成本仍按既有全量 Snapshot 大小计算，不把它误称为响应体 O(1)。

依据是 R36 `docs/delivery/ai-dialogue-architecture-rulings-2026-12-13.md:304-307` 的明确要求：“Snapshot GET 只读单个已物化 JSON”，并且 Snapshot/meta/Stream 失配必须统一 UNAVAILABLE/503。R36 比 01 §3.4 的一般读取规则更晚、且专门约束 B6 Snapshot API；原复核领域 5 也只要求“load/loadTail 检测缺失并传递到 Snapshot/API”，没有要求 GET 每次重读全量 B1。

### 1.2 全量重投影候选会破坏协议正确性

除性能问题外，候选还有两项独立阻断理由：

- **同一去重键出现不同 canonical 内容。** R36 与当前前端都以 `(version,coveredSeq)` 去重；相同二元组直接不应用，见 `frontend/src/stores/ai.ts:5503-5515`。无新事件时 version/coveredSeq 均不推进，重新投影却改变 `degraded` 或减少 messages，就会形成“同一去重键、不同快照内容”，且已应用旧快照的页签会拒绝新结果。不能用 GET 内重投影绕过该协议。
- **绕过既有读侧同拍栅栏。** 直接返回 `project()` 结果不再经过 `SNAPSHOT_SCRIPT` 对 FINALIZING、Snapshot/meta/Stream 的同拍校验，可能交付 R36 明确禁止的旧 Snapshot + 新状态混合视图。

性能上，当前 `ConversationSnapshotProjector.project` 在稳定首轮也会先在 `:64` 全量 `facts.load`，再在 `projectOnce` 的 `:119` 第二次全量 `facts.load`，另读 pending 和活动 run 事件；重试时还会增加全量读取。它本应只用于物化/重建，不能放到首屏、刷新、gap/resnapshot 共用的 GET 热路径。方案所写“显式用户 Snapshot API”也无法消除问题：当前同一 GET 同时服务 R36 的首屏与重拉 Snapshot 流程，并未形成可区分的两类端点或契约。

### 1.3 方案及测试必须这样修改

1. 删除方案第 2 项的全量重投影候选，也删除以“同会话事实有界完整性校验”为名的 GET 全量/逐 turn 探测替代项；两者都不是 R36 下的最小修复。
2. 将方案第 2 项改写为：保证**物化时** B1 degraded 进入 canonical Snapshot，并在后续 delta/terminal/switch 中不丢失；GET 保持单物化 JSON 和既有同拍校验。
3. 删除“物化后 turn 缺失、无新事件，Snapshot API 立即 degraded=true”的新增测试要求。该场景若被要求即时可见，就需要先正式修订 R36 的 Snapshot 版本/事件推进、去重和读侧同拍协议，再独立审查；不得在本批以补丁实现。
4. 保留并补强真实链测试：在**物化前**构造索引有 turn id、对应 HASH/fact 缺失，经过 B1 → projector → 事件库物化 → Snapshot API，断言 `degraded=true` 且幸存 messages 保留；完整事实为 false。另补 GET 不调用 `ConversationFactStore.load`、不新增事件、不改变 `(version,coveredSeq)` 的读取预算/协议测试，避免以后把全量投影误接进热路径。
5. 既有 `AiControllerConversationSnapshotDegradedTest` 只 mock `events.snapshot`，只能证明 API 序列化，不能替代上述真实物化链证据。

## 二、null、空页与内容缺失：方向批准，边界需补齐

DS 对当前代码的事实判断成立：

- `ConversationFactStore.java:774-778` 把 `zCard == null` 折成 degraded 成功；
- `:2077-2085` 把 `range == null` 或预期非空页提前为空折成部分 degraded；
- `:2093-2097` 把 `reverseRange == null` 折成 degraded；
- `:2113-2135` 把 pipeline null/短结果折成 degraded。

这些都不是“索引明确给出 turn id，但该 turn HASH/fact 不存在”，必须 fail-closed。方案第 1 项的主方向正确，施工前应再固定以下边界：

1. `zCard/range/reverseRange/executePipelined` 整体 null、pipeline 短结果、损坏 JSON、Redis/guard/owner 异常均抛真实读取失败，不返回空历史或 degraded 成功。
2. 当已读 `count` 表明后续页应存在时，`range` 空页同样 fail-closed；它没有给出可判定缺失内容的 turn id，不能按内容缺失处理。真实零 turn 的空索引仍是合法空历史。
3. pipeline 单项不是预期 List、空 List 或字段形状不可解析时按损坏/读取失败处理；只有索引给出的确定 turn id 对应 HMGET 正常返回且 `fact` 值不存在，才允许保留其他 turns 并置 `degraded=true`。
4. owner mismatch 继续维持既有不可见契约，不得改写为 degraded；guard 异常与版本变化继续 fail-closed。
5. 测试须分别覆盖整体 null、预期非空页为空、短 pipeline、单项畸形、缺 HASH、缺 fact、损坏 JSON、Redis 异常、owner/guard 异常和版本冲突，不能用缺 HASH 用例代替其他分支。

## 三、零 turn 的 turns 键 TTL：批准

方案第 3 项符合 B0/R12/R34：`meta/turn/turns` 为 `expiresAt + 5min`，`pending/summary/feedback/artifactRefs` 为 `expiresAt + 30min`。

实现必须把两个维度分开：

- **是否允许缺失**：零 turn 时 turns 可缺失；optional 内容键按既有首批规则可缺失。
- **存在时的 TTL 档位**：turns 只要存在，无论 turnCount 是否为零，都使用 meta/turn/turns 的 +5min；裸 turns 修复也只写 +5min，不得进入 +30min contentGrace。

因此应删除 `(i == 2 and turnCount == 0)` 对 TTL 分类的影响，以独立的 missing-allowed 判断保留零 turn 可缺失语义。测试至少覆盖零 turn turns 存在、零 turn turns 缺失、零 turn 裸 turns、非零 turn turns 缺失，以及 optional 存在/缺失/裸键，逐项核对 PTTL 只增不减和档位。施工报告与 `specChanges` 必须如实写明旧公式曾把零 turn turns 错分到 +30min，不能继续称旧公式“保持不变”。

## 四、DS 证据与完整交付要求

已独立核对的关键证据边界：

- `real-redis-not-run.log` 为 **9 found / 9 aborted / 0 successful**，真实 Redis 只能记 **NOT_RUN**。
- `green-final-targeted2.log` 为 **39/39 successful**，只证明其 Mockito/mock/API 接线覆盖范围，不证明真实 Lua。
- `green-history-payload.log` 为 **26 found / 22 successful / 4 failed**，4 项消息身份断言失败不得算通过或外推全量。
- `remediation-degraded.stat` 仅列 11 个已跟踪文件；DS 所述 3 个未跟踪新测试及 26 个机械构造迁移文件必须进入最终审查/暂存范围，不能只凭当前 stat 交付。

批准方案第 4 项的交付门槛，并要求完整执行：

1. 优先确认隔离 Redis `6391` PONG 后，运行 `ConversationFactStoreRealRedisTest` 以及分批、optional/零 turn turns、裸键和并发 `-8` 的真实 Lua 用例；不可用则逐项 NOT_RUN，禁止使用 6379。
2. 重跑全部受影响测试与实际编译，覆盖生产代码和全部构造迁移；其他并行域失败逐项归类，不把定向绿外推为全量绿。
3. 最终审查包补齐 3 个原未跟踪新测试、此次新增负向/真实链测试和 26 个机械迁移文件；提交前对最终暂存集合逐文件、逐 hunk 审查并核对 standards 指纹。
4. 保持方案末条范围约束：不改已确认的 64 键/expectedTotal/逐键结果/失败页不推进机制，不扩展到 append CAS 或消息身份。

## 最终放行条件

只有在方案第 2 项按第一节改为“物化时同源 + GET 单物化读取”，删除相冲突的即时重投影测试，并补齐第 1 项空页/畸形响应 fail-closed 语义后，才可重新提交独立 K3 审查。TTL 与证据/交付章节可沿本报告口径保留。

**最终结论：CHANGES_REQUIRED**


---

## Scoped re-review：修订稿闭合核对

- 复审身份自证：`{"agentId":"agent-1837","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1837","usageModel":"kimi-code/k3.1-pro","usageTime":1797321880682}`。身份、模型及 usage 字段均符合要求，时间有效。
- 复审范围：仅核对 `remediation-degraded-fix-plan.md` 修订稿是否闭合上次报告所列条件；只读静态复审，未修改生产/测试，未运行测试或编译，未执行 Git 写操作，未使用 CU。

| 核对项 | 修订稿位置 | 结论 |
|---|---|---|
| Snapshot GET 单物化 JSON、既有同拍校验 | 第 2 项第 1 条 | 已闭合：继续走 `ConversationEventStore.snapshot`，保留 owner/schema/guard/expiry/FINALIZING/meta/Stream 校验。 |
| 物化时 degraded 同源及传播 | 第 2 项第 2 条 | 已闭合：明确对应 `(version,coveredSeq)` 时点，覆盖 applyCandidate/withPosition/terminal/switch/snapshotTemplate，history 保持当次 B1 读取。 |
| 禁止全量重投影或逐 turn 探测、保持读取预算 | 第 2 项第 1、3 条 | 已闭合：两种探测均明确禁止；同一去重键不得出现不同 canonical 内容，GET 为常数个 Redis 检查，事件路径保持 O(delta)。 |
| Snapshot 真实链及预算测试 | 第 2 项第 4 条 | 已闭合：覆盖物化前缺失传播、幸存 messages、完整事实 false、GET 不读全量 B1/不新增事件/不改变位置，并删除即时翻转要求。 |
| 预期非空页、单项畸形及其他读取故障 fail-closed | 第 1 项全部 | 已闭合：整体 null、预期非空页为空、短 pipeline、单项畸形、损坏 JSON、Redis/guard/owner 异常均失败关闭；仅正常 HMGET 证明确定 turn 的 HASH/fact 缺失才 degraded，测试边界完整。 |
| 零 turn turns 可缺失与 +5min 分档分离 | 第 3 项全部 | 已闭合：存在及裸键修复均为 +5min，不进入 +30min；存在/缺失/裸键、非零 turn 缺失、optional 与 PTTL 只增不减及报告口径均覆盖。 |
| 真实 Redis 与完整交付 | 第 4 项全部 | 已闭合：6391 PONG、真实 Lua、禁止 6379、NOT_RUN 边界、受影响测试/实际编译、全部构造迁移、完整审查包、逐 hunk 与 standards 指纹均明确。 |

上次两项阻断及全部关联条件均已按原审查口径修订，没有残留的方案歧义或新增范围。

**Scoped verdict：DESIGN_APPROVED**

本结论仅批准修订设计。真实 Redis、受影响测试、实际编译和最终暂存审查仍须按方案第 4 项形成施工后证据，不因本次设计批准而视为已通过。


---

## 补充裁决：Snapshot 投影读取预算与 R34 活动续期分账

- 补充审查身份：`{"agentId":"agent-1837","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1837","usageModel":"kimi-code/k3.1-pro","usageTime":1797323805575}`，身份、模型及 usage 字段符合要求。
- 范围：仅审查修订方案第 2 项的 Snapshot GET 预算表述，对照 R34/R36、DS `agent-9nwqo7lx` 证据和当前生产调用顺序；只读静态审查，未运行测试，未执行 Git 写操作或 CU。

DS 事实成立：`AiController.conversationSnapshot` 在 `events.snapshot` 成功后调用 `renewSessionActivity`（`backend/src/main/java/com/example/configmgr/ai/web/AiController.java:3243-3245`），后者经 R34 活动链执行 `ZCARD`、64 键分页和分批 Lua。因此不能把**整个 HTTP GET 请求**描述为常数个 Redis 命令。

修订方案第 2 项现在的两阶段口径与 R34/R36 一致：

1. **Snapshot 投影读取阶段**：`ConversationEventStore.snapshot` 只读单个物化 JSON 并做既有同拍校验，不做全量投影、B1 正文读取或逐 turn 探测，保持常数个 Redis 键/命令检查。
2. **真实用户主动刷新成功后的活动续期阶段**：Controller 独立调用一次既有 R34 活动入口；`ZCARD + ZRANGE 64/批 + 分批 Lua` 属于续期预算，按 turn 数计量，不占 Snapshot 投影读取预算。该链读取 turn id、检查/更新 TTL 和 meta，不读取 turn `fact` 正文。R34 要求刷新/查询成功后续期，R36 也明确由 Controller 在用户主动刷新/查询成功后调用一次活动入口，因此不得为实现整个 GET 的常数命令而删除续期。
3. R34 的 60s 节流、64 键有界批次、逐键失败关闭和只增不减语义继续适用；后台 replay/reattach/polling/SSE/heartbeat/sweeper 不续期的既有边界不变，存储读取本身也不得自行续期。

**生产改动裁决：本预算/续期问题不需要生产逻辑改动。** 当前 `events.snapshot` 成功后再由 Controller 调活动入口的顺序已经符合上述分工；不得删除该调用，也不得把续期移入 `RedisConversationEventStore.snapshot`。本项只需保留修订后的方案与报告分账表述。

测试和报告也应按两阶段断言：投影预算验证不得读取 `load/loadTail`/turn fact、不得重投影或推进事件；R34 续期单独验证既有分批与 TTL 行为。不能再以整个生产 GET 对 `ConversationFactStore` 完全零交互作为投影预算断言，因为真实活动续期合法调用该 Store；同时不得把续期的 O(turns) 分批命令写成 Snapshot 投影读取成本。

**补充 verdict：DESIGN_APPROVED**
