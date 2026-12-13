# AI 对话架构裁决台账（2026-12-13）

> 本文件逐项记录本批架构裁决的**结论、理由、影响与出处**，用于施工与审查追溯。所有条目均已生效，不含“待议/待定”。
> 目标方案：`docs/superpowers/specs/2026-12-12-ai-dialogue-target/00`–`04`、`06`。
> 施工计划：`docs/superpowers/plans/2026-12-12-ai-dialogue-target-implementation.md`。
> B0 冻结：`docs/superpowers/plans/2026-12-13-ai-dialogue-target-b0-freeze.md`。

---

## R1 开工授权

- **裁决**：用户以“开始吧”授权按目标方案开工；B0 起不再以“待批准”为前置。
- **理由**：用户明确开工意图；此前的待批准状态只用于阻止未经授权的施工。
- **影响**：B1 可启动；旧 completion 文档与 htax 止血方案仍不作目标依据。
- **出处**：用户 2026-12-13 指令；B0 报告 `agent-75v9ewxj`；K3 终审 `agent-7nchei1d` 第 3 节。

## R2 删除请求限流与一切配额

- **裁决**：删除“模型调用总并发 10”“每实例共享 10”“摘要占 1/10”等全部并发上限、全局限额、单实例配额与请求频率控制；不新增限流器、配额器、准入队列。
- **理由**：用户明确“不做请求频率控制、不做全局限额或单实例配额”；并发上限不是本项目的资源管理手段；在线对话用户通常不超过 10，人为配额只会制造无意义的拒绝路径。
- **影响**：
  - 规范侧：`AGENTS.md` 原并发条被替换为资源管理条；`development-standards.md` §6.3 重写为“模型调用资源边界”；§1.5 硬门槛改为资源管理上限；§6.13 增加“不做请求限流或配额”。
  - 方案侧：B0 冻结不再包含并发数值；摘要与主对话共享同一套超时/重试/连接/队列规则，不设“摘要占槽位”。
  - 验收侧：D22-PERF 只记录延迟与资源指标，不断言配额行为。
- **出处**：用户 2026-12-13 指令（无请求限流）；K3 终审第 1 节（并发口径必须裁决）；B0 报告 §3、§4（原“每实例共享 10”已废止）。

## R3 模型配置与知识库配置按租户隔离

- **裁决**：模型配置与知识库配置的读取、写入、缓存与选择都必须在合法租户边界内完成，禁止跨租户复用 provider、model、KB 索引或缓存条目。
- **理由**：用户要求配置按租户隔离；跨租户复用会泄漏配置与知识库内容。
- **影响**：`AGENTS.md` 新增租户隔离红线；`development-standards.md` §6.8 增加配置隔离条、§6.13 增加租户隔离条；B1 的存储与 B2 的投影必须显式携带 tenant。
- **出处**：用户 2026-12-13 指令；规范 §6.8/§6.13。

## R4 AI 对话数据按租户 + 用户隔离

- **裁决**：会话、transcript、帧与序号、表单、草案、待决、租约与恢复台账全部同时带租户与用户边界；禁止跨租户或跨用户读写、覆盖与清理。
- **理由**：用户要求数据双重隔离；AI 对话是最敏感的用户私有数据。
- **影响**：D20 全组验收；键名采用 `ai:v1:{c:<cid>}` 时不把 tenant/user 塞回键名，隔离由 `meta.owner` + API 身份校验 + 跨租户/跨用户 404 保证（见 R9）。
- **出处**：用户 2026-12-13 指令；规范 §6.8/§6.13；B0 报告 §5.2 第 9 条。

## R5 容量口径与用途

- **裁决**：容量按**约十至十几个 Redis 节点、数十万至数百万 key、服务实例动态伸缩 20 至上百、同时在线 AI 对话用户通常不超过 10** 设计；这些数字**只用于容量与资源设计，不是限流依据**。
- **理由**：用户给出真实部署规模，并明确这些数字不用于限流；容量设计必须按多实例与租户放大核算，避免每实例重复工作。
- **影响**：`AGENTS.md` 性能条、规范 §6.8/§6.13 三处口径一致；`due` 仍是唯一跨槽索引；禁止用户会话索引与全库扫描；调度与清扫按实际工作量去重，不按“租户数 × 实例数”放大。
- **出处**：用户 2026-12-13 指令；规范 §6.8/§6.13；B0 报告 §4。

## R6 拓扑中性

- **裁决**：同一套实现必须能在单 Redis、单服务实例上运行，也能在 Redis Cluster 与多服务实例上运行；禁止 `isCluster`/`isMultiInstance`、节点数、实例数等拓扑判断与分支，禁止拓扑探测后选择实现、单机兜底或降级。
- **理由**：用户要求两种拓扑同代码可运行且不增加特殊处理；拓扑分支会让测试与生产分叉。
- **影响**：`AGENTS.md` 多实例条与新拓扑条、规范 §6.7 第 2 条与 §6.13 拓扑中性条；跨实例协调仍走 Redis/数据库共享机制。
- **出处**：用户 2026-12-13 指令；规范 §6.7/§6.13；B0 报告 §5.2 第 8 条。

## R7 资源有界与失败边界

- **裁决**：线程池、连接、队列、定时任务、超时、重试、轮询频率必须有明确上限，可停止、可恢复；AI 对话自身不可用可接受，业务与基础设施不可用不可接受。
- **理由**：用户要求资源管理不得拖垮业务、Redis、DB；对话是增强能力，不能让基础设施陪葬。
- **影响**：`AGENTS.md` 资源条；规范 §6.3（模型调用资源边界）、§6.13（资源管理有界）；B0 冻结中所有租约、超时、批次值按此约束。
- **出处**：用户 2026-12-13 指令；规范 §6.3/§6.13。

## R8 无旧兼容、整域删除重写

- **裁决**：不保留旧数据/旧协议/旧实现兼容，不以补丁保留已知坏逻辑；对不合理旧实现整域删除重写，不做连续补丁、兼容层、双写适配器；新域验收通过后立即删除旧链，禁止新旧活动调用链并存。
- **理由**：用户要求直接把旧实现换成正确实现；双链并存会让问题长期存在且无法判断哪条链生效。
- **影响**：`AGENTS.md` 新增删除重写红线；B0 冻结给出逐批删除顺序（B1/B3/B4/B6/B7/B8）；旧 key 不迁移、不双写，由 TTL 或运维清空。
- **出处**：用户 2026-12-13 指令；AGENTS 无旧兼容原则；B0 报告 §5.3。

## R9 D20-ISO-001 / D20-ISO-005 规格修正

- **裁决**：
  - `D20-ISO-001` 改为“不得存在跨会话枚举，只能访问当前授权会话”，主责由 B1 移到 **B6**；
  - `D20-ISO-005` 改为验证“`meta.owner` + API 鉴权 + 跨租户/跨用户 404”，键名不塞 tenant/user，保留在 **B1**。
- **理由**：原用例要求按租户/用户列出会话、要求键前缀含 tenant/user，均与本期“无用户会话索引、键为 `ai:v1:{c:<cid>}`”冲突。
- **影响**：批次计数调整为 B1 22、B6 53，总数仍 184；`06-完整测试用例.md` 对应条目按此语义同步。
- **出处**：K3 终审第 1 节第 2 条；B0 报告 §1；规范 §6.8。

## R10 `C_biz=8192` 与 `m=10` 的性质

- **裁决**：`C_biz=8192` 为业务上下文初始上限，`m=10` 为初始计划剩余轮次估计；两者都是**经验初始值**，不是并发或配额，按 D15-BUD-001 与真实轮次分布校准。
- **理由**：K3 指出两项属新增经验值需明确性质；用户已授权开工并接受初始值。
- **影响**：只影响压缩收益判断与投影预算，不改变任何限流或拓扑行为；校准时只改数值，不改公式 `T=min(0.8W,B)`。
- **出处**：K3 终审第 1 节第 5 条、第 2 节；B0 报告 §3。

## R11 阈值先采集后裁决

- **裁决**：单请求、单会话、单键、stream 的绝对拒绝阈值不在 B0 预填；由 D15/D22 采集真实分布后，在 B8 前提交用户裁决唯一阈值。B0–B7 使用既有上限保护，不新增硬编码阈值。性能只记录 p50/p95/TTFT 基线，不预填绝对 SLA。
- **理由**：无真实分布的经验阈值会制造假精确；K3 与 B0 均要求先采集。
- **影响**：B8 验收包含分布数据；裁决前不得以“经验值”替代，也不得因此阻塞 B1–B7。
- **出处**：K3 终审第 2 节；B0 报告 §3（输入/单会话/单键/stream 阈值行）、§6 第 6 条。

## R12 数值与 TTL 冻结

- **裁决**：`O=8192`、`C_safe=8192`、`C_biz=8192`（初始）、`T=min(0.8W,B)`、`R=0.16×(W−O)` clamp 4096..32768、`C_tool_max=min(8KiB,2048 tokens)`、`q=1`、`h=0`、`m=10`、`W` 取部署实际生效值；会话 24h 滑动；`meta/turn/turns` +5min；`pending/summary/feedback/artifactRefs` +30min；guard +48h；run 记录与 stream 终态 1h；run 租约 30s/10s；claim 与压缩租约 60s/20s；续期节流 60s；摘要超时 60s；`due` 100/批、删除 64/批、续期 64/批；重连连续失败 3 次。
- **理由**：这些值来自 01/03/04 规格与 K3 复核，是可施工的最小完整集合。
- **影响**：B0 冻结即按此实现；校准只允许改数值，不允许改变语义（滑动、GT、不叠加固定保留期）。
- **出处**：B0 报告 §3；K3 终审第 2 节；规范 §6.2。

## R13 单一活动调用链

- **裁决**：每个事实、传输、压缩域只允许一条活动调用链；不得新建平行 Store、双写适配器或第二套恢复链；代码落位按 B0 冻结表的模块 → 类/方法/包执行。
- **理由**：K3 要求防止新旧类并存形成第二套架构；双链并存会掩盖缺陷并放大资源。
- **影响**：B1–B7 每批完成即删对应旧链（R8 的顺序表）；B8 做全仓扫描确认无并存。
- **出处**：K3 终审第 1 节第 3 条、第 3 节；B0 报告 §2。

## R14 B1 修复轮结构裁决（2026-12-13）

- **ai.fact 落位**：允许 `ai.fact` 作为唯一目标替换实现；B1 只交契约与测试，B2 才接生产。接入前旧链仍是唯一活动链，禁止新旧 Store 同时服务生产；B0 §6 已同步。
- **无跨槽 card 索引**：删除 `ai:v1:card:<cardId>`；`closeCard(conversationId, cardId, status)` 只操作同槽 pending，并以 CAS 保证仅 PENDING 可被首次终态关闭。
- **delete 语义**：定义为 B4 系统 purge，不要求用户请求上下文；只按 `meta.owner` 与 fence 授权。按 `stream→lease→compaction-lease→run→pending→summary→feedback→artifactRefs→turn:*→turns→meta→due` 分批；B1 负责事实键部分，部分失败保留 PURGING，不置 PURGED。
- **feedback 富结构**：以 01 为准，field=messageId、value 含 feedbackId/messageId/rating/reasonCode/createdAt；支持改赞、取消、幂等，失败保留旧值；06 已同步。
- **D03 全归 B1**：服务端按 `turnSeq→messageSeq→partSeq` 定序；`(conversationId, clientRequestId)` 幂等返回原实体或冲突；epoch 单调，旧 epoch 拒绝。
- **load/delete 有界**：load 以 turns ZSET 每批 64 游标读取，记录 ZCARD/epoch 并在读后核对；delete 每轮取首页 64 个 turn，逐批核对 DEL 结果，不静默截断、不无界读取。

## R15 B1 fix round 2 结构裁决（2026-12-13）

- **purge 版本兼容**：目标 Redis 5.0.14；完成 guard 用 `PTTL` + `SET PURGED:<fence>:<tenantId> XX PX <ttl>`，禁止 `KEEPTTL`/`PEXPIRE GT`。
- **purge 授权**：仅 B4 系统入口；调用方必须处于 `RunIdentityScope.open(tenantId, TenantUser.SYSTEM_USER_ID)`，fence 必须等于 `meta.fence`；guard 值记录 `PURGING:<fence>:<tenantId>`。
- **guard 单胜者**：首次 `PURGING` 用 `SET NX PX`；已存在 PURGING 仅同 fence+tenant 可续，其他（含高 fence）返回 IN_PROGRESS；PURGED 仅同 fence+tenant 幂等完成。
- **meta 已删恢复**：从 guard 取 fence+tenant，重建系统身份并继续同 fence 清理；due 核对成功后才 PURGED。
- **创建与 append 分离**：`create` 建 meta；`append` 只写已存在会话；未知/他人 id 统一 NOT_FOUND，避免 append 成为存在性探针。
- **schema/epoch/load/touch**：append/touch/listPending 全部 schema fail-closed；epoch=0 不得绕过；load 检查 guard 并对 meta 消失返回 typed EXPIRED/PURGING；touch 按 64 分批覆盖全部 turn。

## R16 B1 fix round 3 代次与配对裁决（2026-12-13）

- **唯一 epoch 链**：create epoch=1/version=0/序号=0；所有被接受的新事实写入在 Lua 内要求 `requestedEpoch == meta.epoch` 并原子 +1；幂等重放、读取、touch、失败写入不推进；0 永远非法；删除 `TurnFact` 五参构造。
- **purge fence 复用 epoch**：`delete(conversationId, expectedEpoch)` 第二参数是当前 `meta.epoch`；系统身份 + epoch 精确匹配；purge 获取 guard 不推进 epoch；删除独立 `meta.fence`。
- **guard 值** `PURGING:<epoch>:<tenantId>`；PURGING 同 epoch+tenant 可续，其他（含更高 epoch）IN_PROGRESS；PURGED 同 epoch+tenant 幂等。
- **删除核对**：due 用 ZSCORE+ZREM+ZSCORE；turn ZREM 后逐个 ZSCORE 确认，已删除幂等、残留立即 partial。
- **D03 全部 B1**：tool_call/tool_result 以 partId 配对，拒绝孤儿/重复/未配对/跨 turn 复用；clientRequestId 重放返回原 epoch 且不增加 turnSeq/version/tool part；两个客户端都从 epoch=1 开始，首个推进 2，第二个携 1 拒绝。

## R17 B1 fix round 4 系统 epoch 与配对裁决（2026-12-13）

- **currentEpochForSystem**：只读 meta.tenantId/epoch 或 guard 的 epoch/tenantId，不读正文；方法内部 `RunIdentityScope.open(tenantId, SYSTEM_USER_ID)` 并校验当前为系统账号；meta/PURGING/PURGED 可读，absent 返回 null；delete 二次核对 expectedEpoch、meta/guard 与系统身份。
- **D03-002 相邻配对**：每个 tool_result 前一个 part 必须是同 partId 的 tool_call；`call A,result A,call B,result B` 合法，交错非法；未配对 tool_call 仅在有对应 PENDING pendingCard（meta `pendingTool:<id>`）时豁免结果要求。
- **D03-004 重放**：同一 clientRequestId 返回原实体，turn/messages/tool parts/turnSeq/epoch/version 均不增加；业务任务/作业计数归 B3，不作为 B1 替代证据，B1 不读业务 DB。
- **文档统一**：epoch 为唯一单调代次；purge fence 取 meta.epoch；delete 第二参数 expectedEpoch；不设独立 meta.fence；guard `PURGING/PURGED:<epoch>:<tenantId>`。
- **模型约束**：项目约束 DeepSeek 施工、K3 独立审查优先；round4 未更换模型，实际 coder 仍为 agent-398/DeepSeek/deepseek-flash，不声称升级，不降低审查与验收标准。

---

**追溯汇总**：用户授权与口径（2026-12-13 指令，“开始吧”）；B0 映射报告 `agents/main/tasks/agent-75v9ewxj/output.log`；K3 终审 `agents/main/tasks/agent-7nchei1d/output.log`；规范 `docs/delivery/development-standards.md` §6.3/§6.7/§6.8/§6.13；`AGENTS.md` 核心施工红线；B0 冻结 `docs/superpowers/plans/2026-12-13-ai-dialogue-target-b0-freeze.md`。
