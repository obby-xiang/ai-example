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

## R29 B3 恢复、卡版本与会话单飞定稿（2026-12-13）

- **恢复接口**：保留 `RecoveryView resume(String conversationId, String runId, @Nullable ResumeCommand cmd)` 为纯只读入口；`cmd=null` 仅展示，非 null 仅做版本与陈旧卡检查。副作用只能经独立 `execute/stop/expire`。`RecoveryView.outcome/code` 明确承载 `VERSION_MISMATCH/SCENE_CHANGED` 与 `STALE_CARD/CARD_REASK_REQUIRED`，不得用异常充当正常业务拒绝。
- **卡版本**：`PendingCardFact.version` 是卡版本唯一权威，`meta.epoch` 仅作事实 CAS。B1 增加 `listPendingFacts` 与五参 `closeCard(...expectedEpoch,expectedVersion)`；原四参仅用于 stop/expiry 系统收口。卡不存在、非 PENDING 或不属于指定 run 都是陈旧卡。精确幂等重放返回原结果，其余终态重复提交按陈旧卡拒绝。`PendingCard` 对模型仍只暴露 id/type/status；恢复专用视图才携带 runId/version。
- **展示边界**：UI 全量消息来自 B1 `load`，B2 十轮有界投影仅供模型与 `/context`，不得充当全量 UI 历史。`resume` 不 touch、不 claim、不创建 run/作业、不调工具；用户主动刷新/查询成功后由控制器走既有活动续期，后台恢复不续期。
- **会话单飞**：每个 conversationId 仅一把 claim，runId/kind 只作诊断，不能分键。键为 `ai:v1:{c:<cid>}:claim`，fence/计数器同槽且独立于 meta.epoch/run fence；Redis 值与续租/释放同时校验 ownerToken+fence。第二次 tryClaim 包括同 owner 重试均返回 empty；UNAVAILABLE 必须失败关闭，不能折成 empty。TTL=60s、执行期续租=20s；expiresAt 由协调器时钟生成，Redis TTL 是失效权威。
- **资源复用**：不新建第二套调度器；`LeaseService.markDriving` 增加可传 renewInterval 的重载，复用现有两线程、1024 项上限、身份传播与有限停机，run 继续使用 30s/10s。
- **安全底座**：会话 claim 管 run/压缩高层单飞；run lease/fence 管执行存活与 fenced write；`(runId,toolCallId)` claim 管工具恰好一次，三者不得合并或互相绕过。删除的是旧恢复调用链，不是 fenced write、终态 CAS、台账幂等和工具认领算法。run/lease/fence/tool-claim/ledger/stream 键迁到 `{c:<cid>}` 同槽，不做旧键兼容、双读或迁移。
- **旧链退出**：chat/恢复/取消收尾改接会话 claim；SessionGate 锁链在 B3 退出。ConfirmGate latch/maybeTriggerResume、StartupResumeRunner 自动执行与 ResumeService 旧恢复入口在调用点迁移后删除；CancelledRunFinalizer 仅保留有界取消收尾。启动、定时扫描与人工 scan 不得创建 run、调用模型或工具。
- **跨域边界**：D06-CTRL-003 只验证业务作业取消不改变 run，不改业务状态机；D19-CLU-003 在 B3 仅提供单 claim 副作用证据，真实 SSE 回放/扇出归 B6。
- **错误代价**：若偏离上述裁决，可能出现展示误建作业、版本冲突漏检、run/压缩并发、CROSSSLOT、旧驱动覆盖终态或工具重复执行。独立依据：DeepSeek 恢复/租约盘点与 K3.1 Pro `agent-1727` 最终 APPROVED；所有实现和测试必须按该映射分批验收。

## R30 B3 基础模块审查返修裁决（2026-12-13）

- **claim 生命周期**：`ClaimCoordinator.release` 必须以 `try/finally` 调 `LeaseService.stopDriving(lease)`，禁止按 key 停别人的任务；`LeaseService.isReleased` 的带 tag 异常分支必须精确 `held.remove(viewKey,lease)` + `stopDrivingExact(viewKey)`，同时保留 UNAVAILABLE 墓碑。仅停任务不够，旧 held 还会让同 owner 重入；不得新增硬编码最大续租时长，B3d 执行方必须 try/finally release。
- **有界 owner 校验**：claim 不得用全量 `load` 做 owner 校验。B1 从 `requireOwned` 抽取共享 meta-only 实现并提供结果型 `ownerAccess`（OWNED/NOT_FOUND/EXPIRED/PURGING），`currentEpoch` 与新读口共用。正常不存在/跨身份/过期/清理中用结果表达且不刷 WARN；schema/基础设施不可确认按 UNAVAILABLE 并 WARN+Throwable。tryClaim 失败关闭，renew 映射 LOST/UNAVAILABLE，release false 且停续租。null token 在 Redis 前抛 IllegalArgumentException。
- **恢复错误与日志**：正常 NOT_FOUND/跨身份不 WARN；DataAccessException/AiStateUnavailableException 映射 UNAVAILABLE 并 WARN+Throwable；EXPIRED/PURGING 保留 B0 的独立 outcome，B3d 映射 410 与 409/425。普通文本和普通 JSON 工具结果不 WARN；只有符合 outcome 文本+retryable 布尔+message 文本三键签名但解析失败的候选信封才 WARN，且回退保留 modelStripped 文本。
- **规范修正**：RecoveryCoordinator 的废弃 StringUtils.equals 改 Objects.equals；tool_call 分隔符用 Strings.CS.contains + StringUtils.substringBefore/After；RecoveryView/mapper 的集合与 Map 判空统一 CollectionUtils/MapUtils，含 toolCalls/toolResponses。
- **边界**：RecoveryView.resultView 不在本返修提前改公开构造；B3d 生产装配必须注入 RecoveryViewMapper.ResultViewResolver 并透传，业务 provider 留在 Web 层。
- **验证**：新增 K3 指定的 B3a/B3b/LeaseService 单方法测试，并逐方法复验全部受影响既有方法；禁止整类、整包、循环或批量。独立复核：DeepSeek 02 `agent-838atjqi`，K3.1 Pro `agent-m1x25ixr`。

## R31 B3c run 同槽键与准备窗口归属定稿（2026-12-13）

- **runId**：采用 `<cid>.<canonical-lowercase-uuid>`，以最后一个 `.` 分隔；cid 用 SessionKeyCodec.requireId，UUID 必须 canonical lowercase，裸 UUID/大写/缩写/后缀均非法。RunSnapshot.sessionId 仍是 conversationId，创建时二者必须一致，不新增反向索引、扫描或重复字段。
- **键形**：run/lease/fence/tool-claim/ledger/stream/cancel/xack/xtrim 统一 `prefix + {c:<escaped-cid>} + ":" + runId`。beat/activity/observed、session current/active/runs、ai:creq 保持 tenant/user 单键边界；recovery due/runs 索引不变。
- **计数器**：LeaseService.epochKeyFor 使用 tag+完整后缀；run 为 `ai:lease:epoch:{c:<cid>}:<runId>`，会话 claim 为 `...:{c:<cid>}:claim`。deleteRun 仍为 16 键原子 DEL。B4 仅登记 claim/claim:fence/claim epoch 三会話键的清理/TTL责任，B3c 不实现 purge。
- **准备窗口归属**：快照存在时核对 RunSnapshot.tenantId/userId；快照未建时仅接受当前身份的 `sessionGate.currentRunIdStrict(RunIds.conversationIdOf(runId)) == runId` 作为证明。两者都缺失或 runId 非法统一 404，hasOwnArchive 不再证明归属；cancel/client-request 保持 ClientRequestRegistry 身份映射。
- **create 防覆盖**：使用现有原子 create-if-absent；已有快照不覆盖，只有 created=true 才 afterSnapshotWrite/登记索引。created<=0 不得用调用方快照盲补索引；如需自愈只能读取实际记录并校验 owner。get(String) 显式 require 身份，get(runId,t,u) 保留记录身份复核。
- **fixture**：新增 TestRunIds.of(conversationId,seed)，用 UUID.nameUUIDFromBytes 生成确定性合法 runId。先共享夹具、再键断言、再跨身份入口；纯 mock/DTO/InMemoryRunStore 不改。每文件 Read+Edit，禁止全局替换、兼容双键及“同一 runId 两身份”旧前提。
- **顺序**：RunIds→RunKeyScope→RunStore/create→epoch/SessionKeyRegistry→AiController 两级归属→其他编译适配→夹具与逐方法验证；不接 B3d 执行链、不做 B4 清理。
- **验证**：新增及复验方法以 K3 `agent-fixl4jld` 输出为完整清单。错误代价包括错误槽位/键碰撞、run/claim fence 串线、跨身份取消或帧泄漏、非原子覆盖快照和索引。

## R32 B3d 执行恢复与旧链退出定稿（2026-12-13）

- **APPROVE**：取得会话 claim并校验后，以原 run/toolCall 经 resolvePending 恰好一次结算，卡 APPROVED、工具结果写回原 B1 turn；旧执行尝试满足终态栅栏后 DONE。随后创建具有业务幂等键的新 run，继承原 turnId/requestText/冻结参数/context，只从 B1 投影继续模型，不重放旧工具。REJECT 写结构化结果后旧 run DONE且不建新 run；CANCEL 旧 run CANCELLED。RunSnapshot 增加 turnId，目标状态不使用 SUSPENDED，不新增 SUPERSEDED。
- **同 turn 事实**：ResilientChatService 的 adapt/loadTail/user 检测/pending 关联全面按 turnId，不按新 runId 建第二 turn；currentTurn 仍定位原真实 user，新 run 不重复 user/tool_call，最终 replaceTurn 同一 turn。
- **首轮与写门**：/chat 先幂等 ConversationFactStore.create 再 tryClaim，NOT_FOUND 不得放行。新增 RunExecutionContext={conversationId,runId,turnId,claimToken} 显式传播；RunStore.isWritePermitted 同时检查 run lease 与 claim，快照/终态/stream/tool claim/ledger/decision/B1写回的原子 Lua 同槽校验 claim owner+fence，LOST/UNAVAILABLE 全拒写，不只靠 Java 预检或停续租。
- **REJECT**：五参 closeCard(REJECTED) 后，对原 pending 走 resolvePending 的非执行分支，取得 ToolOutcome.REJECTED 结构化 tool_result 并写回原 turn；不执行工具、不建任务/作业、不调用模型，下一次用户显式发消息由 B2 自然投影。
- **端点**：ConfirmRequest 改 {conversationId,runId,cardId,decision,expectedVersion,reason?,input?,context?}；APPROVE 202，REJECT/CANCEL 200，响应 RecoveryExecutionResult。POST /runs/{runId}/resume 与前端 resumeRun/自动调用同批删除，不做薄适配或双协议；显式继续走普通 /chat，内部宿主轮走 continuation。
- **展示与装配**：抽取 ai/web/HistoryResultViewResolver 为独立 Bean，controller 与 RecoveryCoordinator 共用，禁止 controller 循环依赖。resume 先校验 run，再读 B1；授权活动 run 无事实仍 READY 空消息/卡，终态缺必要事实 UNAVAILABLE。scene 只用有界白名单，不含 assistantContent/finalText/error 正文。
- **读模型**：新增 RunQueryService 唯一承接 ResumeService.listRuns/describe/RunPage/helpers，使用 RunRef，列表项携带 conversationId，不复制进 RecoveryCoordinator。
- **continuation**：新增非 HTTP executeContinuation(conversationId,runId,cause)，cause 仅 FRONTEND_RESULT/FRONTEND_TIMEOUT；只允许 ConfirmGate 原子结算胜者调用，同 run/turn 结算并 driveResumed，finally release。宿主超时保留 UNKNOWN，不写 EXPIRED；启动/扫描/history/reattach/refresh 禁止调用，旧 maybeTriggerResume/runResume 删除。
- **删除与保留**：删除 StartupResumeRunner、/startup-resume*、启动/扫描配置及健康字段；保留 triggerPoolSize=2/triggerQueueCapacity=16。新链证据齐全后删除 ConfirmGate latch/自动 resume、ResumeService旧恢复入口、SessionGate，不保留开关双链；CancelledRunFinalizer有界重试/monitor/forget/取消优先与工具恰好一次保留。
- **前置与验证**：可先抽 resolver、做活动 run 空事实展示与失败测试；组合写门、execute/stop/expire/continuation、端点与旧链删除必须等 B3c 完成。完整新增/复验矩阵以 K3 `agent-0l4vprsv` 为准，逐方法执行。

## R33 B3 基础模块残留修复与冲突裁决（2026-12-13）

- **released=0**：LeaseService.isReleased 复用同一个 `removed=held.remove(viewKey,lease)`；released>0 清 ended 不变，released=0/null 仅在 removed=true 且带 tag 时写 LOST/UNAVAILABLE。旧 lease 未移除本地 held 时不得毒化同 owner 新 epoch；R30 异常分支不动。新增 `lateReleasedZeroDoesNotPoisonNewEpoch`，并复验异常分支。
- **非法 JSON 分类**：RecoveryViewMapper 在 Jackson 前先检查 `"outcome"/"retryable"/"message"` 三个字段名是否同现；不同现按普通结果，无 Jackson/catch/WARN。同现但语法非法按损坏候选 WARN+Throwable并保留 modelStripped；语法合法后再校验 outcome文本/retryable布尔/message文本，类型不符按普通结果不WARN；签名满足但 fromJson 失败继续 WARN。字段名预检只用于日志分类，不代替业务反序列化。
- **currentEpoch 冲突**：后续审查提出的 `currentEpochRejectsPurgingAndPurgedGuard` 不予采用，因为它与此前 `currentEpoch` 只读 meta 的既有语义和 K3 静态终审直接冲突。最终口径：currentEpoch 不新增 guard 拒绝；ownerAccess 才返回 OWNED/NOT_FOUND/EXPIRED/PURGING，写路径继续由原 Lua guard 强制。ownerMeta 用 MapUtils.isEmpty，guard状态比较用 Objects.equals。新增 currentEpochKeepsLegacyGuardSemantics 与 ownerAccessReturnsGuardStateWithoutReadingTurns，不新增 guard拒绝测试。
- **验证**：所有新增/受影响方法仍逐方法独立执行。错误代价：released=0 毒化会使新执行错误只读；提前 WARN 会把普通用户结果变成故障噪声；currentEpoch 擅自加 guard 会破坏现有只读调用契约。

## R34 B4 生命周期、due 与 purge 职责定稿（2026-12-13）

- **Redis 5 GT**：续期统一同槽 Lua PTTL 比较；-2=MISSING、-1=REPAIRED_NAKED+WARN、已有TTL仅更大时PEXPIRE；每批64逐键结果，禁止字面EXPIRE GT/KEEPTTL。due前移用单键ZSCORE+比较+ZADD，禁止ZADD GT。所有到期判断使用Redis TIME。
- **due**：B4 SessionDueIndex拥有注册/前移/查询/删除/孤儿回收；create/touch成功后调用，失败可观测并释放throttle。最终顺序为事实删除→guard PTTL+SET PURGED XX PX→due ZSCORE/ZREM/复核；guard finish失败保留due，PURGED遗留due下轮幂等清理。此裁决替代旧R15“due核对后才PURGED”的顺序，01同步。
- **purge职责**：B4拥有编排与guard；B1 delete仅删pending→summary→feedback→artifactRefs→turn:*→turns→meta，不操作guard/due/claim/run。B4顺序为活跃run收口→PURGING→stream→lease→compaction-lease→RunStore.deleteRun→claim三键→B1事实→PURGED→due。
- **活动**：唯一SessionActivityService.recordUserActivity；主动发送/决策/取消/反馈/刷新/查询成功后续期，后台replay/reattach/polling/SSE/心跳/sweeper不续期，存储读取不自行续期。run记录随活动，stream/run lease/compaction-lease不随活动。
- **依赖**：B3c提供ClaimCoordinator.claimEpochKey，三键为两个ai:v1键+一个ai:lease:epoch键；B3d提供幂等expire，B4只算deadline并编排；B3d/B6区分用户动作与后台动作。依赖未齐不得以跳过活跃run或NOT_RUN冒充完成。
- **DELETE与旧链**：显式DELETE归B4，与sweeper共用ConversationPurgeService，先用户owner校验再系统purge。验收后删除旧session/TTL六类及旧调度，引用未清不得宣称完成，SessionGate归B3d。
- **资源**：复用现有purge调度，不新增第二套线程池/固定周期；due100/批、删除续期64/批、run枚举有界，全局sweep lease，loser不扫描，无SCAN/KEYS/FLUSH。完整测试矩阵以新建K3 `agent-uacm5lzb`为准。

## R35 B5 Artifact 引用、投影与业务所有权定稿（2026-12-13）

- **信封**：ArtifactRef=(artifactId,version,sha256,name,mime,size,summary,preview)。sha256仅该名，64位小写可验证；缺失标UNVERIFIABLE，非法输入拒绝。name/mime/summary必填，size取digest真实字节，preview按GraphemeText 2048；禁止正文/URL/path/token。toolCallId只在ToolResultView/partId，不进ref；part payload仅{artifactId,version}。
- **存储**：沿用ConversationFactStore.artifactRefs，field=artifactId:version只构造不解析，value八字段ProtocolJson。put单条同槽Lua校验owner/schema/guard/expires/epoch，TTL=expiresAt+30min-now，精确重放幂等、字段不同冲突，推进新事实epoch/version，不推进用户活动。只提供单个/窗口keys批量读，禁止HGETALL/list。
- **投影**：仅ToolResultView增加artifactRef，其他投影对象不增加第二列表。ProjectionBuilder遇ref只渲染八字段+verifiable，禁止回退fullText；普通tool_result逻辑不变。append/replace把artifact_ref当完成tool result配对；RCS只按有界窗口keys HMGET，缺引用/故障fail-closed，先putRef再append part。
- **版本与hash**：(artifactId,version,sha256)不可变，version是业务行版本、hash是该版字节指纹，必须同时匹配；内容变化必须推进TaskFile.version，旧version不得按最新或hash相同接受。
- **Resolver**：唯一com.example.configmgr.task.service.ArtifactRefResolver，不新增Reader端口/新包。register从已有TaskFile/digest登记；resolve(conversationId,artifactId,version)依次校验会话owner与引用、TaskFile→Task业务owner、version/hash/size。Gone为正常sealed结果（REFERENCE_MISSING/ARTIFACT_MISSING/UNVERIFIABLE/VERSION_MISMATCH/HASH_MISMATCH/METADATA_MISMATCH），依赖故障不是Gone；后续统一404+RESOURCE_NOT_FOUND，会话过期仍410。
- **业务所有权（P0）**：tasks增加tenant_id/user_id，task_files通过task继承；普通与AI幂等创建写身份，幂等查询/唯一约束带身份。findAll/search/findById/getFiles只返回当前身份，FileController读写下载先owner校验，他人/不存在404，无owner历史行fail-closed。H2/PostgreSQL新增下一版迁移，不改任务/作业状态机，不把AI会话写业务表。
- **边界**：B5不包含通用大结果外置生产者，不改ToolResultLimiter/Shrink、C_tool_max、SSE/UI；D07/D14/D20-ISO-004/D23-FAULT-009仍归B5。文档同步02 ToolResultView、03信封、04 Resolver/Gone/鉴权。完整矩阵以新建K3 `agent-ltit0vtc`为准。

## R36 B6 传输、版本代次与同槽终态定稿（2026-12-14）

- **版本代次（主控裁决）**：`Snapshot.version`/`Delta.version` 仅表示**活动 run 代次**，只在活动 run 切换时单调 +1；普通 Delta、连续刷新、归档裁剪均不推进 version。快照去重键改为 `(version, coveredSeq)`：同一二元组只应用一次；旧 version 或同 version 但更低 coveredSeq 的迟到响应丢弃；同 version 更高 coveredSeq 的 gap/刷新快照允许应用。每个页签独立保存 `(version, activeRunId, cursor)`，不设全局共享 cursor，不存在“每次 GET snapshot 推进 version”的全局写规则；活动 run 切换仍先应用新会话快照，再以该快照 coveredSeq 设 cursor，不比较 run 局部序号。02 §4.2/§6.1、06 术语基线/D04/D05 同步，不再保留“每次 GET 推进 version”或“同一 version 快照只应用一次”旧义。
- **会话级 eventSeq 与发号**：新建唯一会话事件写口 `append(ConversationEventCandidate)->AppendResult`、`replay(conversationId,cursor,limit)->ReplayPage`、`snapshot(conversationId)->Snapshot`；候选含 conversationId/runId/runEpoch/eventId/version/kind/payload/replay/baseCoveredSeq，runId 由服务端 RunSnapshot/RunIds 复核。键 `ai:v1:{c:<cid>}:events`（entry ID `<eventSeq>-0`）、`:snapshot`、`:eventTrim`（lowSeq：Stream 不存在/为空时取本次首个 XADD 的 next，仅会话首个事件自然为 1；重建时为 N+1 并覆盖旧 eventTrim；后续裁剪只在幸存首条真实前移时推进）、`meta.eventSeq`（不推进 B1 epoch/version）、`meta.runVersion`；幂等 ack field=稳定 eventId，value 含 eventSeq 与精确帧体指纹，全部同 `{c:<cid>}` 槽。同 Lua 顺序：校验 owner/schema/guard、run lease/fence、会话 claim、活动 run 代次、baseCoveredSeq、eventId 幂等 → 读本 run 的 run/runstate/terminal 标记（不得读全局 Stream 末帧）→ `next=max(meta.eventSeq, Stream 幸存末号)+1` → 先 `XADD <next>-0`，再写 `meta.eventSeq`、canonical Snapshot 与低水位（Stream 不存在/为空时以本次 next 写 lowSeq 并覆盖旧 eventTrim）→ 禁止先 INCR 再失败 XDEL 补偿、禁止进程内降级计数；返回实际归档字节供实时扇出与 wake，未知结局返回 UNAVAILABLE 并以同一 eventId 重试对账。并发验收覆盖两实例、同 run 并发、旧/新 run 交错、stale 候选、未知回包重试、旧 run 迟写、进程替换，成功记录严格 1..N；Stream 重建与低水位用例覆盖 `meta.eventSeq=N/Stream 缺失/Snapshot 存在`、`旧 eventTrim=1`、`旧 cursor<N` 与 `cursor=N`、`Snapshot 也过期重建`，以及 `meta.eventSeq=N+空 Stream+旧 trim=1` 在下一条 XADD 尚未发生时 replay 按有效 `lowSeq=highSeq+1` 判定（`cursor=N-1` 为 ARCHIVE_GAP、`cursor=N` 为 OK 空页、trim 缺失结果不变），下帧后 `eventSeq=N+1`、持久 `lowSeq=N+1` 且 `cursor=N` 连续读取 N+1/N+2。
- **会话级投影与原子 Snapshot**：新建 `ConversationSnapshotProjector`；B0 冻结要求验收后删除 `UiRunProjector`、`UiRunSnapshot`、run 级 replay/terminal grace、`TerminalOutbox` 与 relay，禁止把 per-run 投影写成复用。Snapshot.messages 已完成轮来自 B1 `ConversationFactStore.load`（展示映射复用 `RecoveryViewMapper/ResultViewResolver` 规则），活动 run 未落 B1 的进行中 parts 来自同一会话事件投影；pendingCards 展示事实源只 B1 `listPendingFacts`（RunStore.pending 仅 B3d 执行证据，不作第二 UI pending 源），保留会话全部卡，本 run 清空仅把该 run PENDING 收口、其他 run 不变。activeRunId/runStatus/version/coveredSeq/messages/pendingCards 是同一 Snapshot JSON 同次物化，禁止分键拼装；Snapshot GET 只读单个已物化 JSON，且须满足后文稳态不变量。正常事件候选 Snapshot+XADD+coveredSeq+低水位同 Lua；baseCoveredSeq stale 不取号不归档。活动 run 切换须在新 run 成为活动写者前完成旧 run 合法终态提交，切换脚本原子推进 meta.runVersion/activeRunId/新 Snapshot，旧 run 后续写一律 stale；读 B1+run 重建 Snapshot 后须复核 B1 version/runVersion/coveredSeq 未变，有界重试仍不稳返回 503。
- **唯一 TerminalCommit 与 FINALIZING 标记**：现有两阶段 outbox 不满足 §6（commitTerminal 仅写 run/runstate/uisnap/uiver/termout，TerminalOutboxRelay 之后才确认 B1 turn，ResilientChatService 先 commit 后 relay，RecoveryCoordinator 分步 replaceTurn/closeCard/persistTerminal）。改为持久同槽 `terminalAttempt(FINALIZING)` 标记 + 唯一同槽 TerminalCommit：发起前先以同槽原子写持久化该标记（字段含 runId/runEpoch/claimFence/terminalEventId/terminalOutcome/createdAt；TTL 不短于 run 记录生命周期，成功同拍删除，run 删除/purge 清理；它不是终态、不计入四件）；Snapshot/events 读到该标记统一 503+Retry-After，不得把旧 RUNNING 当普通生成中。TerminalCommit 同一同槽 Lua 至少完成：①校验 terminalAttempt/fence/claim/runEpoch 并把本 run 迁移到首个合法终态（取消优先）②最终消息与 canonical Snapshot 更新 ③本 run 所有 PENDING 卡收口为真实终态（维护 `cardClosedEpoch:<cardId>` 与 expectedVersion 精确幂等；其他 run 的卡和 pendingTool 不动）④B1 同 turn 最终 transcript 替换及 turns/meta 必要序号推进（`snapshotBase` 必须携带 `expectedFactEpoch` 与 `expectedFactVersion` 并在 Lua 内精确 CAS，不得以 runEpoch 代替 B1 epoch；保留 `FACT_REPLACE` 的 turnSeq 复用、messageSeq/partSeq 重排、tool_call/tool_result 相邻配对、跨 turn toolCallId 校验与 `pendingTool:<toolCallId>` 清理；`meta.eventSeq/meta.runVersion` 与 B1 `meta.epoch/meta.version` 分字段分别推进、互不赋值）⑤终态 Delta XADD、eventSeq/coveredSeq 与 Snapshot 同拍物化，并在同一拍清除 terminalAttempt 标记。以 `(runId, terminalOutcome)` 与稳定 terminal eventId 精确幂等：同终态重放原结果，不同终态冲突；未知/崩溃保留标记并以同一 terminalEventId 有界对账，未解决前不得激活新 run。终态未确认期间读取统一 503+Retry-After，前端自动重试一次仍失败显示“正在收尾，可稍后刷新”，不得用 202/空 Snapshot/合成成功/普通 error。新链验收后同批删除 TerminalOutbox/TerminalOutboxRelay、旧 `RunStore.commitTerminal/commitCancelledTerminalRepair` 及 due/index 簿记；B3d RecoveryCoordinator/ClaimCoordinator/ConfirmGate 的执行协调与恰好一次算法复用，persistTerminal/doneWithOutcome 出口改接 TerminalCommit。
- **ReplayPage、读侧同拍与失败关闭**：固定 `ReplayPage={status: OK|ARCHIVE_GAP|CURSOR_AHEAD|VERSION_MISMATCH|RUN_SWITCH|UNAVAILABLE, events[], highSeq, lowSeq}`。OK 时 events 严格从 cursor+1 连续，空页只允许 cursor==highSeq；ARCHIVE_GAP（cursor+1<lowSeq）重拉 Snapshot；CURSOR_AHEAD（cursor>highSeq）按协议异常重拉；VERSION_MISMATCH/RUN_SWITCH 先拉 Snapshot；UNAVAILABLE（读失败/低水位损坏/失配/无法证明连续）不得吞成空页。低水位：Stream 不存在或为空时，本次首个 XADD 的 next 即 lowSeq（仅会话首个事件自然为 1）；Stream 过期/删除重建时为 N+1 并覆盖旧 eventTrim；后续裁剪只在幸存首条真实前移时推进；Stream 已过期且下一条 XADD 尚未发生时，replay 本次读判定使用有效 `lowSeq=highSeq+1`（`highSeq=meta.eventSeq/Snapshot.coveredSeq`），不得沿用旧 `eventTrim=1`，该有效 lowSeq 只用于本次读判定、不写键；此时 `cursor+1<lowSeq`（即 cursor<highSeq）返回 ARCHIVE_GAP，`cursor==highSeq` 返回 OK 空页，`cursor>highSeq` 返回 CURSOR_AHEAD；仅 `cursor+1<lowSeq` 判裁剪，`cursor+1==lowSeq` 首条仍幸存；已有非空 Stream 而低水位缺失/非法=UNAVAILABLE；裁剪与 XADD/Snapshot/低水位同 Lua。ReplayPage 必须一次只读 Lua 同拍读取 `meta.eventSeq`、`eventTrim`、`Snapshot.coveredSeq/version` 与所需事件页并判定状态，不推进游标、不写 TTL。成功可读稳态必须满足 `Snapshot.coveredSeq == meta.eventSeq == Stream 幸存末号`（Stream 不存在/为空/已过期时使用 meta/Snapshot 高水位），且 Snapshot.version 与 `meta.runVersion` 的活动代次一致；任一失配、读取失败或无法证明连续，Snapshot GET 与 ReplayPage 统一返回 UNAVAILABLE/503，不交付旧 Snapshot + 新 Delta 混合视图；同一 eventId 修复前禁止混合交付，修复不得 XDEL、不得重发 eventSeq、不得把已归档事件当未发生（覆盖 Stream N+1/meta N、Stream+meta N+1/Snapshot N、Snapshot 更新/eventTrim 未更新等部分失败态）。`replay:"full"|"delta"` 是消息级而非连接级：full 仅当服务端从某 messageId 首段重发，只清空该消息 parts 重建；delta 仅重置末尾未闭合 part 临时 buffer；不得把一次 reattach 所有归档帧标 full；消息/part 帧必须带 `messageId/partId/open/closed/replay` 且 `replay` 必填（无“未声明时回退推断”，无消息/part 语义帧不带这些字段）；full 完成前该消息恢复中，delta 不清已确认正文。前端重连只从 Snapshot.coveredSeq 追赶，严格连续后才推进 cursor 到该 eventSeq，禁止 max()/猜测/按已见最高帧抬高；单飞 resnapshot 期间缓存后续 Delta，Snapshot 到达后只回放 coveredSeq 之后且 version/run 匹配者。
- **刷新只读与 reissue 全链删除**：首屏固定 `sessionStatus(只读) -> Snapshot + feedback 只读并行 -> 按 Snapshot.coveredSeq 建事件连接 -> 可选 context 只读`；不再 mount 依次 loadHistory -> runs/current -> ui-snapshot，`/history` 若保留仅供其他消费者，不参与本面板首屏消息恢复。刷新/回放/切页签不得调用 reissue、frontend-tool-claim、frontend-tool-result、confirm、cancel 或任何业务 POST；只有 Snapshot 后新实时连接经 version/run/eventSeq 闸门的实时 frontend_tool_request 或用户显式动作才进入执行链；归档 replay/full/delta 只渲染。后端同批删除 `AiController` reissue endpoint、`FrontendToolReissueRequest`、`ConfirmGate.reissueFrontendRequests` 及只服务 reissue 的令牌/RunStore/SseChatEmitter 分支；B3d 实时 claim/result 与恰好一次执行保留。
- **feedback 去正文与只读校正**：删除旧 `RedisFeedbackStore` 及 `ai:fb` 登记/清理项；前后端 feedback 请求/存储 DTO 去 excerpt，统一 `messageId/rating/reasonCode`（Redis HASH 键 `ai:v1:{c:<cid>}:feedback`，键名不含 tenant/user，隔离由 `meta.owner` + API 鉴权保证；value 含 `{feedbackId,messageId,rating,reasonCode,createdAt}`，不含 excerpt/正文摘录）；增加会话级只读 feedback 查询（`messageId→rating`，B1 唯一事实源），不为首屏评分读整份 history；`ExcerptGuard` 仍用于 `ResilientChatService` 错误正文脱敏，保留。02 §12、06 D13 同步。
- **B4 TTL/purge 责任**：`meta.eventSeq/meta.runVersion` 随 meta 生命周期，不推进 B1 事实 epoch/version；Stream 续期遵守 R34“stream 不随真实活动续期”，不得借 B6 自建 TTL；Stream 已过期而 meta/Snapshot 仍存时按 lowSeq=N+1 重建并覆盖旧 eventTrim。Snapshot/eventTrim 及 terminalAttempt 标记的创建即带 TTL、裸键修复、GT 续期、purge 删除、写后 TTL 核验纳入 B1/B4 既有键清单（terminalAttempt TTL 不短于 run 记录生命周期，成功同拍删除；过期/缺失而 run/终态不一致时读侧仍 fail-closed）；可选键与必需键缺失分别处理。仅用户主动刷新/查询成功后 Controller 调一次活动入口，后台 replay/reattach/poll/SSE/heartbeat/sweeper 不续期。purge 顺序覆盖新 Snapshot/trim/ack/terminalAttempt/会话 Stream，不留可复活高水位或旧帧。Cluster 所有读写/Lua 同槽，随机路由实例 B 读到同一 eventSeq/version/Snapshot，禁止本地锁/拓扑分支。需修改 `ConversationFactStore`、B4 purge/键登记实现及测试，不能只写“B4 复用”。
- **批次与删除顺序**：按 Batch0 规格/契约冻结（含 02 交互矩阵、53 个 B6 用例 ID 映射）→ Batch1 新内核不接生产 → Batch2A 后端/2B 前端并行但不得分别提前合并删除旧 API → Batch3 前后端联合验收后同批切流并删除 `UiRunProjector/UiRunSnapshot`、`TerminalOutbox/TerminalOutboxRelay`、旧 `commitTerminal`、per-run ui-snapshot/runs-current/events-lastSeq/probe/reissue、run 级 seq/xevents、`RedisFeedbackStore`、前端 runSeq/双数组/旧恢复状态 → Batch4 真实验收（Vitest/typecheck/lint、后端编译/Checkstyle/相关测试；真实 Chromium；双 JVM+真实 Redis Cluster A 写 B 读/随机路由/并发序号/run 切换/裁剪/终态栅栏/purge/TTL；受控滚动覆盖模型输出/工具执行/确认/前端结果回灌/终态提交各阶段替换实例，稳态双实例不能替代）。不保留双链兼容；删除旧测试仅因旧协议消失，业务断言迁移保留；不误删 B3d claim/fence/决策、B5 resultView/artifactRef、ExcerptGuard。验收矩阵按 B0 B6 53 个用例 ID 建“契约→生产路径→断言→证据”表，补齐 D04/D05/D06/D07-D10/D11/D12/D13/D20/D21/D23。
- **错误代价与依据**：若保留“每次 GET 推进 version”或“同一 version 快照只应用一次”，多页签会互相使 Delta 失效并阻断 gap/刷新快照；若仅改 key prefix 而沿用共享流末帧判 terminal、先 INCR 后 XDEL 补偿或进程内降级计数，会跨 run 误锁终态、消耗号段、产生跳号/重号；若 Stream 过期重建仍写 lowSeq=1，会掩盖旧裁剪并把 ARCHIVE_GAP 误判；若缺少 FINALIZING 持久标记，终态脚本前失败/跨实例读取无法进入 503 栅栏；若 TerminalCommit 不携带 B1 expectedFactEpoch/version 与配对不变量，会绕过 B1 CAS 或破坏 tool/pending 配对；若 ReplayPage 多次读取或部分失败不 fail-closed，会交付旧 Snapshot+新 Delta 混合视图；若沿用 outbox 两阶段或分步终态，终态四件不在同一提交边界且终态快照/终帧可能分属两个可见点；若前后端分批删除旧 API 或保留双链，会产生不可工作的中间态和旧链复活；若反馈仍携带正文或首屏读整份 history，会违反无正文边界与首屏只读。依据：K3 设计复核 `<B6_LOGS>/k3-design.md`、`<B6_LOGS>/k3-design-final-review.md`、inventory `<B6_LOGS>/inventory.md`、B0 冻结与主控按用户“规格变化由主控最佳裁决并记录”授权；本文只冻结文档，不改代码/测试，相关编译/测试/Cluster/浏览器验收均 NOT_RUN，实现见 `task-B6-implementation.md`。
- **复审修订（2026-12-14）**：修正 Stream 过期重建 lowSeq=N+1 并覆盖旧 eventTrim；补齐 Stream 已过期且下一条 XADD 尚未发生时 replay 有效 lowSeq=highSeq+1（cursor<highSeq 为 ARCHIVE_GAP、cursor==highSeq 为 OK 空页、cursor>highSeq 为 CURSOR_AHEAD，不沿用旧 eventTrim=1）；下一条 XADD 的 next=highSeq+1 并持久覆盖 eventTrim=next；TerminalCommit 增加同槽带 fence/claim 的 terminalAttempt(FINALIZING) 标记及 TTL/清理、snapshotBase expectedFactEpoch/version 与 FACT_REPLACE/pendingTool/cardClosedEpoch 不变量；ReplayPage 固定一次只读 Lua 同拍及 Snapshot/meta/Stream 失配统一 UNAVAILABLE/503；同步 02 Delta wire/tabState/feedback 键/§18 B6 交互矩阵与 06 D04-SSE-001/D04-SSE-007/D13。依据 `<B6_LOGS>/k3-design-final-review.md`、`<B6_LOGS>/k3-design-approved.md`。

## R37 B7 上下文压缩定稿裁决（2026-12-14）

- **A. `summaryCoveredSeq` 定义（主控裁决）**：`summaryCoveredSeq` 明确定义为摘要视图覆盖到的**最后一个 `TurnFact.turnSeq`（包含式高水位）**，不是“会话级非 reasoning 内容事件序号”，不新增全局 content event seq。其语义是覆盖该范围内完整 turn 的**可选非 reasoning parts**，不删除 turn；每个被覆盖 turn 的 role、消息顺序、assistant metadata/`reasoning_content`、`tool_calls` 与 `tool_result` 配对骨架都保留，只把被覆盖的非 reasoning 可选 parts 替换为摘要/引用/占位。“摘要输入区间无 reasoning”指送入摘要器的 parts 不含 reasoning，而不是 canonical turn 内不存在 reasoning。`coveredHash` 覆盖 ACTIVE 摘要所代表的全量 canonical 非 reasoning part id/内容哈希（不含 reasoning），用于精确覆盖校验。`summaryCoveredSeq` 与 SSE `Snapshot.coveredSeq` 仍是两个独立量，不得互赋值或互比。错误代价：若沿用“非 reasoning 内容事件序号”字面定义，B1 必须新增全局事件序号及迁移契约，且单条 assistant 兼具正文与 reasoning 时无法表达；若误把一个 turn 整体当可删除单位，会丢 reasoning、拆散 tool 配对或产生半个 turn。
- **B. 步骤 1 普通 tool result 的引用边界（主控裁决）**：03/06 步骤 1 改为：已有 B5 `ArtifactRef` 的条目渲染“摘要/既有 summary + 八字段引用 + 可选 preview”；普通 `tool_result` 只使用既有 `summaryText` 或按 grapheme 安全的有界 preview，并保留 `toolCallId` 配对引用。不得为普通大结果伪造 `artifactId/version`，不得在 B7 新建产物正文 store 或把全文写入新 Redis key/第二事实源。`C_tool_max=min(8 KiB, 2048 tokens)` 的 8 KiB 指 UTF-8 字节（8192）、2048 tokens 指 token 估算，原结果任一超限即进入步骤 1；2048 字符预览不是该阈值的替代品。错误代价：若强求每个超限普通结果都有八字段引用，必须另行授权 B5 业务产物创建能力；若伪造引用会导致产物解析越权或指向不存在/错误版本的业务文件。
- **C. `/context` 台账字段删除与审计出口（主控裁决）**：删除 `/context` 的 `ledger` 查询参数及响应中的 ledger 字段；保留预算、窗口、来源、分项与 compaction 标量观测（未知 usage 显示估算/未知，不伪造 measured）。摘要 `inputTokens/outputTokens`、`q/h/m`、cache hit/miss、`originallyCached`、跳过原因（含 `NOT_WORTH`、租约未得）与失败原因（`outcome=FAILED` + 安全原因码）一律走**有界白名单结构化日志**，不重建 Redis 台账、不新增数据库审计或第二事实源。错误代价：保留可查询旧台账会违反“删除旧台账链且不新增第二事实源”；若把审计只藏在进程内或静默丢弃，则无法追踪成本与未知结局。
- **全量历史 reasoning 与确定性覆盖投影**：实际模型调用与压缩候选规划必须读取全部 B1 turns（沿用每批 64 分页与读后 meta version 校验；`ProjectionBuilder` 保持纯输入函数、不直连 Redis），不得只读最近 10 轮；以最早 pending turn 为硬边界，只有其之前的已闭合 turn 可选，最新完整闭合 turn 的非 reasoning 内容始终保护；按整个 turn 从最老开始选择非 reasoning 估算量并保留最近 `R`，不得删半个 turn 或 reasoning。ACTIVE 摘要渲染在业务现场之后、全量历史之前；覆盖 turn 的 role/顺序/metadata/tool 配对骨架保留，仅替换被覆盖的非 reasoning 可选 parts。每次投影重算核对 ACTIVE `coveredHash` 与 canonical 覆盖集合，不一致、摘要损坏、状态非法或读取失败一律 fail-closed，不得回退“旧原文+摘要一起发”。新摘要请求必须携带旧 ACTIVE 摘要内容与本次新增 delta 合并成新的五段 ACTIVE 摘要，禁止只发 delta 就替换旧 ACTIVE 或重新摘要旧覆盖区间的 canonical 原文；`summaryCoveredSeq` 只随成功发布前进，步骤 1 的低损收缩不产生版本、不推进游标。错误代价：10 轮截断或只发 delta 会使更早内容/全量 reasoning 永久丢失，违反带 tools 的 DeepSeek 回传要求并触发 400/答案缺上下文。
- **稳定 system/tools 与摘要请求复用前缀**：模型投影第一条必须是逐字稳定的 `systemRules`；业务现场（末尾附 `{id,type,status}` pendingCard 文本）作为其后的独立段；摘要块再后；随后全量历史轮与当前输入。不得把动态业务、pending 或摘要塞进稳定 system，也不得插到稳定前缀之前。tools 名称/顺序/描述/schema 使用本次主请求同一有序快照；`promptVersion/toolsVersion` 变化按缓存失效处理，禁止按场景排序或增删。`ContextSummaryClient` 不得再清空 tools（旧 `setToolCallbacks(List.of())`/`setToolNames(Set.of())` 删除）；摘要请求必须保留相同 system+tools schema 与 options、关闭内部工具执行，消息为“相同稳定 system+tools + 当前业务/投影前缀 + 旧 ACTIVE 摘要 + 新增非 reasoning 输入 + 末尾摘要指令”，不得送入 pending 原始卡、未配对 call 或任何 reasoning；模型返回 tool call、空正文、截断或非五段格式一律失败。摘要仍直接使用本轮 `ProviderRuntime.chatModel()`、不挂 memory advisor、不新建 provider/model、不读全局默认；返回值由字符串扩为含正文、实际 model、`inputTokens/outputTokens`、cache usage 的结果对象。错误代价：动态业务并入 system 会使每次压缩/业务变化都击穿 system+tools 稳定前缀，清空 tools 则摘要请求无法复用原前缀缓存并可能产生不合法请求。
- **`q/h` 类型、`originallyCached` 与成本公式**：`BudgetPolicy` 的 `q`、`h` 改为 `double`（校验 `q>=0`、`0<=h<=1`、`m>=0` 整数），`UsageAnchor` 必须同时携带最近一次真实 `prompt_tokens` 与 `cachedTokens`/`originallyCached`；缓存重建项 `I'_k*(rho_w-rho_r)` 只由 `originallyCached` 触发，不得再用 `h>0` 代替“本次原本命中”。生产公式为 `m*delta*rho_eff > S_in*q + S_out*summaryOutputPriceRatio + I'_k*(rho_w-rho_r)*originallyCached + fixedCost`，`rho_eff=h*rho_r+(1-h)`。`Cost.defaults()` 演示值（`movedTokens=10000` 等）不得进入生产；`delta/S_in/S_out/I'_k/rho_r/rho_w/摘要输出价比/lambda` 必须来自候选 dry-run、显式可审计价格配置或实测，缺价格/锚点记录 `RECALIBRATION_REQUIRED`/`NOT_WORTH`，不得猜测后压缩。执行顺序必须先算 `B/T/P` 并做无模型调用的步骤 1 与候选选段得到真实 `delta/S_in/I'_k` 与保守 `S_out`，再算 `worthCompacting`；禁止先用演示成本得出 `shouldCompact=true` 再补计划。`P` 以最近真实 prompt_tokens 为锚点只估算增量/减量并含 system/tools/业务pending/摘要/全量历史 reasoning/当前输入/新增工具结果，无锚点保持 `needsRecalibration=true`；步骤 1 与发布后 `P'` 重新计算，最终 `P > W-O` 或 `B<=0` 拒绝，不无限循环。冻结初值 `q=1,h=0,m=10` 不变。错误代价：整数 `h` 无法表达缓存概率/价格比，`h>0` 误触发重建费会高估成本、阻止本应压缩的会话；演示成本会凭空制造 `shouldCompact=true`。
- **SummaryView、同键版本与发布 CAS/fence/幂等**：`SummaryView` 为显式 `@JsonProperty` 的 record：`summaryId, version, summaryCoveredSeq, coveredHash, model, promptVersion, status(ACTIVE/SUPERSEDED；存储只允许这两态，其他状态非法并失败关闭；失败仅记结构化日志，不落 FAILED 版本), inputTokens, outputTokens, createdAt, reason(AUTO/MANUAL/OVERFLOW), content`；删除旧 `degraded/withCoveredSeq` 与独立 `advanceSummaryCoveredSeq` 写口，不做旧 JSON/旧构造兼容；摘要 JSON 因重新进入模型投影继续用 `ProtocolJson`。同一 `summaryKey(cid)` HASH 内只存 `activeId` 与 `v:<summaryId>`（每版 JSON），不再另存可漂移的 `coveredSeq` 字段；旧版本原地改 `SUPERSEDED` 并保留到同键 TTL，投影只认 ACTIVE；失败只记结构化日志 `outcome=FAILED` + 安全原因码，不追加半成品/FAILED 版本，旧 ACTIVE/coveredSeq 不变。唯一发布口 `publishSummary(conversationId, view, expectedVersion, expectedEpoch, ClaimToken)` 用单条同槽 Lua，**判定顺序固定为**：(1) 校验 meta owner/schema/expiresAt/guard 以及 compaction lease 现值等于 `<fence>|<ownerToken>` 且 compaction fence 等于 `token.fence()`；(2) 读取 `v:<summaryId>`，若已存在则**只比较不可变身份与内容字段**（`summaryId/version/summaryCoveredSeq/coveredHash/model/promptVersion/inputTokens/outputTokens/createdAt/reason/content`）与存储值；`status` 是发布生命周期字段，不参与候选内容相等判断，但存储状态只允许 `ACTIVE` 或 `SUPERSEDED`，其他状态非法并失败关闭。不可变字段全部一致时，无论存储为 `ACTIVE` 还是 `SUPERSEDED`，都直接幂等返回已存结果，不改变 `activeId`、版本、meta epoch、coveredSeq、TTL 或任何旧版状态（即使请求仍携带发布前的原始 `expectedVersion/expectedEpoch` 也不得进入新发布 CAS；已 `SUPERSEDED` 的 v1 用原始 `ACTIVE` 候选和原始参数重放也不重新激活）；任何不可变字段不同则返回 `CONFLICT`；(3) 仅当 `v:<summaryId>` 不存在时才执行新发布 CAS：`meta.epoch==expectedEpoch`、当前 ACTIVE version 等于 expectedVersion（无 ACTIVE 为 0）、新 `summaryCoveredSeq` 严格大于旧值、`version=expectedVersion+1`、`coveredHash/content` 非空、status=ACTIVE。成功后原子完成旧版 SUPERSEDED、写新版、置 activeId、推进 meta epoch/version 与 summary TTL，返回 `nextEpoch/nextVersion`；发布后丢弃旧预算快照并重读投影。该顺序保证使用原 `expectedVersion/expectedEpoch` 的精确重放不会误进新发布 CAS、已 `SUPERSEDED` 的同 id 精确重放不会重新激活；CAS/owner/fence/expiry/guard/脚本 null 分别有明确失败关闭结局，旧 ACTIVE 不变。`load/loadTail` 必须把 ACTIVE 摘要读取纳入同一 meta version 校验窗口，避免“旧 turns + 新 summary”混合快照。错误代价：缺版本/幂等/旧版保留会导致两实例覆盖、CAS 冲突后旧摘要丢失、重启后无法区分已发布与半成品；若先做 version/epoch CAS 再判幂等，原参数重放必被拒绝导致幂等承诺失效。
- **每 run 两类持久次数与首轮时序**：“常规阈值压缩每 run 最多 1 次、溢出压缩额外 1 次”是摘要尝试预算（步骤 1 不计数，手动不计频但仍受租约/CAS）。在 `RunSnapshot` 增加 `autoCompactionAttempts`、`overflowCompactionAttempts`，由 `RunStore` 提供同槽、带 run fence + conversation claim 的原子 `tryConsume...`（尝试前检查 `<1` 并递增，两类互不混计）；取得压缩租约且即将发摘要时消耗，失败保留旧视图且本 run 后续常规步骤不再反复发摘要，下一 turn/new run 可重试，溢出仍有独立一次。首轮必须把 RunSnapshot 创建移到首次摘要尝试之前，或在该创建边界初始化并消费预算；不得另建计数 key 规避时序。跨实例接管同一 run 读取同一计数；恢复创建 new run 时获得新预算。崩溃在发布前保留旧视图，发布后由新投影读取已发布 ACTIVE，不恢复旧 `pendingCompaction` 台账/启动扫描。错误代价：仅进程内计数在随机路由/接管时重复压缩，或首轮创建时序导致无法持久扣减。
- **压缩租约与三键销毁**：key 为 `ConversationFactStore.compactionLeaseKey(cid)`；新增同槽 `compactionLeaseFenceKey(cid)=...:compaction-lease:fence`；epoch 计数器由 `LeaseService.epochKeyFor(compactionLeaseKey)` 推导。owner 每次尝试唯一，只有 `created=true` 才接受；可复用 `ClaimToken`，绝不得占用 run 的 `ClaimCoordinator.claimKey(cid)`。初始/续租 TTL 60s、调度间隔 20s（续租恢复 60s）、compare-delete 释放；续租 LOST/不可确认时不得发布，发布前以 Lua 校验 fence，不依赖进程内 held 视图；优雅停机停止续租并有界释放，崩溃由 TTL 收敛。`ConversationPurgeService.deleteRuntimeKeys` 必须把 compaction lease、fence、epoch 三键纳入同一销毁清单与残余核验，撤销 inventory “B4 不修改”的表述。错误代价：只删 lease 会留下 fence/epoch 孤儿与残余校验失败/同槽污染，复用 run claim key 会阻断正常运行轮。
- **旧链删除与 `TranscriptEntries` 占位能力迁移**：重写 `ContextCompactor`/`ContextSummaryClient` 为新链，不保留旧 L1/L2/L3 分支；删除旧 70/80/95、`ai:ctx:*` 状态/台账/熔断/递归摘要/硬截断/工具清除实现及对应测试；保留并重接 `ContextEstimator`、`ContextMeter`、`ContextLimitResolver`、`ContextOverflow`（仅作通用溢出分类，不恢复文本规则触发链）、`SyntheticMessages` 非摘要用途。`TranscriptEntries` 仍依赖 `ToolResultClearing.isAlreadyCleared` 过滤技术占位符，B7-D 必须先把该展示能力迁到 `ai/tool/ToolResultPlaceholders`（仅常量与判定），更新 `TranscriptEntries`，再删除 `ToolResultClearing` 的 L1 plan 全部机器；不得保留整个旧类。`ContextBreakdown/ContextBreakdownService`、`AiController` `/health` 与 `/context`、`done.context` 改读新预算/投影/SummaryView 白名单标量。新增共享 `prepareModelCall` 编排供首轮、普通重试、续跑、工具 loop 每跳与 provider overflow 使用，`buildProjection` 保持纯投影不隐式压缩；不新增手工压缩 API/UI/第二后台任务/启动扫描/本地锁表/DB 审计。错误代价：直接删 `ToolResultClearing` 会使 `TranscriptEntries` 编译/展示语义断裂；旧链残留会造成新旧双写与无法判定活动链。
- **测试与验证边界**：按项目现行标准命令允许方法/类/包/全量批量执行，证据必须写实际范围并逐项检查失败；B7 只做离线/受控单测与必要 Fake Redis 契约验证，真实 DeepSeek（reasoning 回传 400/缓存命中/usage/溢出与超时）、真实 Redis Cluster、多实例 E2E、性能基线留给 B8，未执行项一律 `NOT_RUN`，不得以 mock 冒充。依据：K3 设计审查 `<B7_LOGS>/k3-design.md`、inventory `<B7_LOGS>/inventory.md`、B0 冻结、03/06 规格；本裁决只同步文档并新建 `task-B7-implementation.md`，不改代码/测试，相关编译/测试/Cluster/真实模型均未运行。
