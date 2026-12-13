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

## R18 B2 投影/预算修复裁决（2026-12-13）

- 投影：`pendingTurnIds` 标记待决轮，待决轮及之后工具结果保持原文；text/tool_result 按 part 顺序；最新轮与待决轮优先 `ToolResultView.fullText`；更早轮 summary 或 GraphemeText 安全预览（2048 字符）；tools 原样保序。
- 预算：worthCompacting 使用 03 §4.3 的 q/h/m 完整成本不等式，不再等价于 P>T。
- 生产接线：`ResilientChatService`/`ResumeService` 的 SYSTEM 业务段通过 B1 Store + B2 Projection 生成；历史/记忆链仍由 ChatMemory/MemoryWindow/RunStore 提供，旧链删除未在 B2 完成，登记为后续切换项。

## R19 B2 fix round 2 投影生产接线裁决（2026-12-13）

- B1 `PendingCard` 增加 `turnId`，仅用于投影待决轮保护；模型正文仍只输出 `{id,type,status}`。
- 生产 `workspaceStateText(context, sessionId)` 将 pendingTurnIds 与 tools 传入 ProjectionBuilder，并在 Store/Projection 缺失或异常时 fail-closed，不再静默回退旧 workspace。
- `worthCompacting` 的缓存重建成本仅在原本命中（`h>0`）时计入；`h=0` 且 `compressedTokens>0` 不计该成本。
- B2 投影预览 2048 为**字符**上限，不是 `C_tool_max` 的 8KiB/2048 tokens 口径。
- 历史/记忆仍由 ChatMemory/MemoryWindow/RunStore 提供，完整历史切换与旧链删除未在 B2 完成，登记为未完成项。

## R20 B2 fix round 3 投影入口与主线切换阻塞（2026-12-13）

- 已交付：`ResilientChatService.buildProjection(sessionId, context, toolsAllowed, currentUserMessage)` 作为唯一投影入口，使用 B1 `load/listPending` + `ContextBuilder` taskView + 披露工具名称，返回含 system/facts 历史/current user 的完整 `ModelProjection`；装配缺失、sessionId 空、读取异常均 `AiStateUnavailableException`。`ProjectionBuilder` 将稳定 system 指令与业务现场合并为一条 system message。
- 未交付：`prepareFirstTurn`/`prepareFirstTurnExecution`/`startFirstTurnAttempts` 仍走 `ChatClient` + `ChatMemory`；`ResumeService.restoreResumeHistory` 仍读 `RunSnapshot.messageJson`；`/history`/feedback 仍走 transcript/Redis feedback。
- 阻塞：生产无 `conversationFactStore.append` 调用；B1 append 要求 tool_call/tool_result 相邻配对，Spring AI 多工具调用/批量结果无适配器；70 个测试文件用 `setMessageJson` 构造历史、112 个测试涉及 `ResumeService`；B1 无 `/history` 分页契约；`TerminalOutboxRelay`/`SessionActivityRenewal` 仍依赖 transcript。
- 裁决请求：正式修订 B0 §10/B2 brief，允许分阶段切换（先写适配器/夹具，B3/B6 后切读并删旧链），或将完整历史切换移入 B3/B6。裁决前不执行半切换。

## R21 B2 fix round 4 读写闭环裁决（2026-12-13）

- 新增 `MessageTurnFactAdapter`：Spring AI 历史转 B1 `TurnFact`；多工具按 `toolCallId` 展开为相邻 `tool_call → tool_result`；未决调用不伪造结果，保留 tool_call 并把轮次状态降为 `SUSPENDED`，同时写 PENDING pendingCard；携带 `epoch/clientRequestId`，同一 run 幂等。
- 首轮/重试/续跑统一使用完整 `ModelProjection.messages/tools`，`Prompt(messages, options)` + `chatModel.stream`；旧 `ChatClient` advisor 与 `ChatMemory` 历史读写停止。
- 事实只经 B1 `append/putPending` 写入；`RunStore.messageJson` 历史读写停止，run 状态/lease/outbox 不动；`ResumeService` 不再以 `messageJson` 为历史源。
- `/history`/feedback/outbox 历史确认/活动续期改 B1；transcript 与旧 feedback 不再参与生产读写。
- 兼容性：不为旧测试加生产回退。依赖 ChatClient/ChatMemory/messageJson 的旧测试按设计失败，需删除或按新链重写；B3/B4/B6 职责未扩张。

## R22 B2 fix round 5 事实写入与投影闭环裁决（2026-12-13）

- `appendTurnFacts`：`RunIdentityScope.open(run.tenantId,userId)` 包住 B1 `load/create/append/putPending`；`clientRequestId` 空回退 `runId`；`STALE_EPOCH` 最多 3 次重读重试；未决 `PendingCardFact` 显式携带 `toolCallId`；非重试写失败抛 `AiStateUnavailableException`，不静默丢事实。
- `buildProjection`：从 B1 parts 构造真实 `ToolResultView`，`recentTurns` 截取最近 10 轮并保留 pending 轮及之后；`ContextBuilder` 仅当前请求业务渲染器，不是第二事实源。
- `SessionActivityRenewal`：删除 `chat:mem:staging` 扫描与续期，B1 `touch` 是唯一会话 TTL 入口。
- 旧字段：删除 `AiController.feedbackStore/transcript`、`ResilientChatService.transcript`；ChatMemory/MemoryWindow 字段与死方法、TerminalOutboxRelay transcript 构造器、ResumeService 压缩死方法仍未删，需随旧测试迁移一并处理。
- 测试：新增/修改用例逐方法 RED→GREEN；`FirstTurnCompactionStageTest`/`ResumeContextCompactionTest` 移 B7，`SessionActivityRenewalTest` 移 B4，`AiControllerHistoryTranscriptTest`/`AiControllerFeedbackTest` 移 B6；标准套件仍有未迁移的 ResumeService/ChatMemory 用例。

## R23 B2 closeout 裁决（2026-12-13）

- 生产删除：`TerminalOutboxRelay` 已去掉 `ConversationTranscriptStore` 注入与 `isAppended/isConfirmed` 死方法，构造器只接收 `RunStore`；历史确认只查 B1 turn。
- 测试处理：`FirstTurnCompactionStageTest`/`ResumeContextCompactionTest` 删除归 B7；`SessionActivityRenewalTest` 删除归 B4；`AiControllerHistoryTranscriptTest`/`AiControllerFeedbackTest` 删除归 B6；相关 `TerminalOutboxRelay` 构造器同步更新。
- 未完成：`ResilientChatService` 的 ChatMemory 字段与旧窗口死方法、`ResumeService` 旧压缩死方法未删；`ResumeService` 恢复类用例与 `TerminalOutboxRelay` transcript 断言未迁 B1 fake，标准套件仍不绿。无 `@Disabled`。
- 证据边界：`test-compile` 与 `compile/checkstyle` 通过；新增核心测试逐方法 GREEN；未跑整类/整包/全量测试，真实模型/Cluster/E2E、PMD NOT_RUN。

## R24 B2 closeout 续（2026-12-13）

- `ResilientChatService`：删除 `chatMemory/chatMemoryRepository` 字段与构造器参数，删除旧窗口死方法（`compactMemoryWindow/compactBeforeRequest/replaceMemoryWindow/memoryWindowSnapshot/isWriteBackMemory/isPersistWindowReplace`）。
- `TerminalOutboxRelay`：删除 transcript 注入、`isAppended/isConfirmed`、相关 imports；构造器只收 `RunStore`。
- 测试支持层：`B1TestFactStore`、`TestChatServices`、`ResumeTestFixture`、`OutboxRelayTestSupport`；48 个 RCS 构造点改用工厂。
- Resume 迁移样本：`KnownInfoHandoffResumeTest`、`ResumeServiceLeaseTest`、`ResumeSystemRestoreTest` 改 B1 fixture，27 tests green；删除旧 messageJson 写回断言。
- 未完成：其余约 34 个 Resume/Confirm/Startup 用例仍 seed messageJson；relay transcript 断言未全部改 B1；`ResumeService` 旧压缩死方法未删；标准套件未全绿。

---

**追溯汇总**：用户授权与口径（2026-12-13 指令，“开始吧”）；B0 映射报告 `agents/main/tasks/agent-75v9ewxj/output.log`；K3 终审 `agents/main/tasks/agent-7nchei1d/output.log`；规范 `docs/delivery/development-standards.md` §6.3/§6.7/§6.8/§6.13；`AGENTS.md` 核心施工红线；B0 冻结 `docs/superpowers/plans/2026-12-13-ai-dialogue-target-b0-freeze.md`。

## R25 B2 最终审查修复裁决（2026-12-13）

- P0-1：`MessageTurnFactAdapter.currentTurn(history,requestText)` 统一截取当前轮；RCS `appendTurnFacts` 与 `SpToolCallingManager.appendHistoryFacts` 共用，避免跨轮 tool_call 触发 B1 `-7`。
- P0-2：`RunStore.readSnapshotEvidence` 不再读 `messageJson`，改从本轮 `PendingToolCall.resultText` 的 `"truncated":true` 取证据。
- P1：`ProjectionMessages.toSpringMessages` 统一转换并保留 assistant toolCalls；pending cardId 统一 `tool:<toolCallId>`；B1 `loadTail` 有界投影；`/context` 改 B1 projection 且 `memoryBackend=b1-conversation-facts`；`AiProviderRegistry` 不再挂 memory advisor；预览省略号计入 2048；`/history` 复用 `snapshot.feedback()`；`B1TestFactStore.append` 按 clientRequestId 幂等。
- 未完成：54 个 `setMessageJson`、21 个 `getMessageJson` 测试文件未迁移，标准套件不绿；过时 Javadoc 未全部清理；`read_tool_result` 证据无独立 RED/GREEN；逐方法日志不完整。

## R26 reasoning 事实与投影往返补齐裁决（2026-12-13）

- 缺口：`PartFact` 虽预留 `reasoning` kind，但 `MessageTurnFactAdapter`/`ProjectionBuilder`/`ProjectionMessages` 不承载 assistant metadata；B1 收敛后 `reasoning_content`、`stopped`、`errorCode`、`truncated` 全部丢失，带 tools 的下一轮请求无法回放 reasoning（DeepSeek 400 风险），L-98 写入面失效。
- 结构：`MessageFact` 增加 `Map<String,Object> metadata`。`PartFact` 的 payload 是字符串，承载类型化 metadata 只能字符串化，会损失 Boolean/数值/键结构，故采用消息级等价结构；保留 5 参构造兼容既有事实构造。`MessageTurnFactAdapter` 原样搬运 assistant metadata（不筛选、不改写），一个 assistant 拆成多个 tool_call 事实时只随第一条落盘，避免回放重复。`ProjectionMessage` 增加 `metadata` 并保留既有构造重载；`ProjectionBuilder` 原样下传；`ProjectionMessages` 用 `AssistantMessage.builder().properties(...)` 恢复。
- JSON 契约：`MessageFact` 经 ProtocolJson 序列化/反序列化；append Lua 只重写 `messageSeq`/`partSeq`，metadata 原样保留；空 metadata 归一为 `Map.of()`，不影响既有事实读取。
- 测试：`ReasoningMemoryConvergenceTest` 7 个用例全部迁到 B1：记忆读取改为服务真实 `b1History` 投影（去掉 system），落盘断言改为 `TestChatServices.factsOf(service)` 的最后一个 assistant 事实；`convergeMemoryKeepsPreviousRoundsReasoning...` 的上一轮 seed 由 messageJson 改为 `seedHistory`，并设置 `snapshot.requestText` 以按当前轮截取，避免跨轮重复落盘。7 个方法逐方法 RED→GREEN；positive 5 个在临时回退 metadata 承载时 RED，两个“不得伪造/不得误标”负向断言保持 GREEN（缺 metadata 不会触发它们，这是断言语义而非弱化）。
- 断言替换边界：删除 `lastSnapshotAssistant()`（run 快照不再保存 messageJson）；“快照与记忆同源”替换为“B1 事实与投影同源”（同一 metadata 既出现在落盘事实、又出现在 `b1History` 投影中）。reasoning/stopped/errorCode/truncated 断言全部保留，未删除或放宽。
- 证据边界：`test-compile` 与 `compile/checkstyle` 通过；未跑全量/整包/真实 Cluster/E2E，PMD 为 NOT_RUN。

## R27 B2 生产阻断修复裁决（2026-12-13）

- 问题 A（工具批缺当前 user）：`SpToolCallingManager.b1History` 在返回前按“当前 run 是否已有 user 事实”补 `UserMessage(requestText)`（新增 `appendCurrentRequestUserIfAbsent`）；`MessageTurnFactAdapter.currentTurn` 增加 `!SyntheticMessages.isSynthetic(message)`。效果：`settleBatch`/`persistSuspendedBatch` 的持久历史从本轮 user 起截取，上一轮 `tool_call` 不再被再次适配，消除 B1 `-7` 与旧轮重复写入。保持不变：同一 run 后续工具跳不重复追加；B1 append/配对脚本未改。
- 问题 B（截断证据）：`PendingToolCall` 新增 `resultTruncated`（现有 pending/ledger JSON 字段，不新增 Redis 键）；`RunStore.ledgerWrite` 写入该字段；`freshForSettlement` 在原子写前用 `ToolResultLimiter.Truncation` 置 flag，`modelData` 复用同一 `Truncation` 生成模型信封（`toModelJsonWith`），`replayLedger` 从 ledger 回填；`RunStore.isPendingTruncated` 改为 pending 字段优先、ledger 字段兜底（去掉对 `resultText` 的 `"truncated":true` 文本匹配）。`read_tool_result` 语义不变：未截断仍拒绝回读。
- 问题 C（pending 轮越界）：`ConversationFactStore.loadTail(conversationId, maxTurns, requiredTurnIds)` 按 id 补读，读取上界 `maxTurns + ids`，不新增键/命令类型；`ResilientChatService.buildProjection`/`workspaceTaskView`、`SpToolCallingManager.b1History`、`AiController.context` 传 `pendingTurnIds`；`appendHistoryFacts` 用 `loadTail(sessionId,1)` 取代全量 `load`。`B1TestFactStore` override 3 参读口；`FakeFactRedis` 补 `reverseRange` 仿真。
- 测试：新增 `SpToolCallingManagerHistoryTest`(5)、`PendingToolCallJsonRoundTripTest`(1)、`SpToolCallingManagerTruncationPersistenceTest`(2)、`RunStoreToolResultReadBackTest`(2)；`ConversationFactStoreTest` 增 `loadTailWithRequiredTurnIncludesTurnOlderThanTail`；`ResilientChatServiceProjectionWiringTest` 四个投影用例改 stub 3 参 `loadTail` 并断言 pending ids。逐方法 RED→GREEN：A 组 3 个 RED（`DoesNotDuplicate` 为负向守卫，缺修复也 GREEN）、截断回读 RED、结算 flag RED、loadTail RED、b1History pending 轮 RED；恢复后全部复验 GREEN。
- 证据边界：`test-compile` 与 `compile/checkstyle` 通过；未跑全量/整包/真实 Cluster/E2E，PMD 为 NOT_RUN。剩余：`writePendingFacts` 仍全量 `load`；`ConversationFactStoreTest#listPendingProjectsOnlyIdTypeStatus` 为既有无关红；真实 Redis Cluster 的 `ZREVRANGE + id 补读` 未实测。

## R28 B1 同轮写入幂等裁决（2026-12-13）

- 缺陷：同一 run 存在两个 TurnFact 写入点——`SpToolCallingManager.appendHistoryFacts` 以 `clientRequestId=runId` 写，`ResilientChatService.appendTurnFacts` 以 `run.getClientRequestId()` 写同一 `turnId=runId`。`APPEND_SCRIPT` 对 `tool:<partId>` 的 `priorTurn != clientRequestId` 返回 `-7`，同 clientRequestId 又幂等短路不更新；工具批与最终终态无法收敛到同一条 turn。
- 修复：新增 `ConversationFactStore.replaceTurn(conversationId, turn)` 与 `FACT_REPLACE` 脚本：同 `turnId` 完整替换；owner/epoch/status/schema/guard 与 turn 内 tool_call→tool_result 配对校验保持；`turnSeq` 复用既有 turn 的序号、不递增；epoch/version 单调；不再按 `clientRequestId` 短路，也不再拒绝同 turn 的 tool_call；不新增 Redis 键。`append` 原语义保留给其它调用方。
- 调用点：`SpToolCallingManager.appendHistoryFacts` 与 `ResilientChatService.appendTurnFacts` 统一 `replaceTurn`，clientRequestId 统一 `defaultIfBlank(run.getClientRequestId(), runId)`；`writePendingFacts` 改 `loadTail(sessionId,1)`。
- 测试：`ConversationFactStoreTest` 新增 3 个 `replaceTurn*` 单测；新增 `SpToolCallingManagerB1WriteTest#toolBatchAndFinalAppendProduceSingleTurnFact`；`ResilientChatServiceProjectionWiringTest` 两个写入用例改 `replaceTurn`。逐方法 RED→GREEN：同 turn 替换/重复替换/工具批+最终 3 个 RED，配对校验为负向守卫；恢复后全部 GREEN。
- 证据边界：`test-compile` 与 `compile/checkstyle` 通过；未跑全量/整包/真实 Cluster/E2E，PMD 为 NOT_RUN。剩余：复核列出的 47 个 `getMessageJson` 测试文件仍未迁移，标准套件不绿；`replaceTurn` 的真实 Redis/Cluster Lua 未实测；`AiController.appendFailureFacts` 仍用 `append` + clientRequestId=runId，环外失败仍可能幂等短路，未纳入本批。
