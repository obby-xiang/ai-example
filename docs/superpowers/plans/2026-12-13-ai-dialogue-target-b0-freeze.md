# AI 对话目标方案 B0 规格冻结（2026-12-13）

> **状态：已授权开工。** 用户于 2026-12-13 明确答复“开始吧”，视为对目标方案（`00`/`04`）与本施工计划的开工授权；本文件是 B0 的冻结结果，B1 可据此启动。
> **唯一施工计划**：`docs/superpowers/plans/2026-12-12-ai-dialogue-target-implementation.md`。
> **裁决台账**：`docs/delivery/ai-dialogue-architecture-rulings-2026-12-13.md`（逐项理由与出处）。
> **不作依据**：2026-12-11 completion 设计/计划（仅旧实现审计）、htax SSE 止血方案（仅现网处置）。二者不进入 B0/B1–B8。
> **本文只冻结规格，不含生产代码改动。**

---

## 1. 权威与授权

- 目标规格：`docs/superpowers/specs/2026-12-12-ai-dialogue-target/` 的 `00`–`04`、`06`。
- 本冻结覆盖：24 域 184 用例主责映射、代码落位、B1–B8 依赖、全部数值、D20 规格修正、产品语义、旧实现删除顺序。
- 授权记录：用户“开始吧”（2026-12-13），此后不再以“待批准”作为 B1 前置条件。

---

## 2. 用户最新裁决（覆盖旧草案口径）

以下为 2026-12-13 用户口径，与旧 B0 草案冲突处以本节为准，详见裁决台账：

1. **不做请求限流**：删除“模型调用总并发 10”“每实例共享 10”“摘要占 1/10”等全部并发上限与配额口径；不设请求频率控制、全局限额、单实例配额，不新增限流器/配额器。
2. **配置按租户隔离**：模型配置与知识库配置的读取、写入、缓存、选择均不得跨租户。
3. **AI 数据按租户 + 用户隔离**：会话、transcript、帧、表单、草案、待决、租约与恢复台账全部带租户与用户边界。
4. **容量口径**：约十至十几个 Redis 节点、数十万至数百万 key、服务实例动态伸缩 20 至上百、同时在线 AI 对话用户通常不超过 10；**只用于容量与资源设计，不是限流依据**。
5. **拓扑中性**：单 Redis 单实例与 Redis Cluster 多实例必须同一套代码可运行；禁止 `isCluster`/`isMultiInstance`/节点数/实例数判断与拓扑探测后选择实现或降级。
6. **资源有界**：线程池、连接、队列、定时任务、超时、重试、轮询频率必须有界、可停止、可恢复；AI 对话自身不可用可接受，业务与基础设施不可用不可接受。
7. **无旧兼容**：不保留旧数据/旧协议/旧实现兼容，不打补丁保留坏逻辑；新域验收通过后删除旧链。
8. **整域删除重写**：对不合理旧实现敢于整域删除重写，不做连续补丁、兼容层、双写适配器；禁止新旧活动调用链并存。

---

## 3. 24 域 184 用例 → B1–B8 主责映射（冻结）

每用例只归一个主责批次；其他批次的同名断言只作支撑证据，不重复计数。

| 域 | 用例 | 数量 | 主责 |
|---|---|---:|---|
| D00 基线与边界 | D00-BASE-001..004 | 4 | B8 |
| D01 领域与 Redis | D01-REDIS-001..007 | 7 | B1 |
| D02 TTL/裸键/清理 | D02-TTL-001..012 | 12 | B4 |
| D03 消息顺序/幂等 | D03-MSG-001..006 | 6 | B1 |
| D04 SSE 快照/增量 | D04-SSE-001..007 | 7 | B6 |
| D05 刷新与推进 | D05-REFRESH-001..010 | 10 | B6 |
| D06 断连/停止/取消/拒绝 | D06-CTRL-002,003,004,005,006,008,009,010 | 8 | B3 |
|  | D06-CTRL-001,007 | 2 | B6 |
| D07 创建/双卡/导出/下载 | D07-FLOW-003,006,008,009,010 | 5 | B5 |
|  | D07-FLOW-001,002,004,005,007 | 5 | B6 |
| D08 选择默认/草稿 | D08-SEL-001..007 | 7 | B6 |
| D09 筛选条件 | D09-FILTER-001,008 | 2 | B2 |
|  | D09-FILTER-002..007 | 6 | B6 |
| D10 空数据成功 | D10-EMPTY-001,002 | 2 | B2 |
|  | D10-EMPTY-003,004 | 2 | B6 |
| D11 思考/滚动/输入 | D11-UX-001..006 | 6 | B6 |
| D12 会话过期 | D12-EXP-001,003,004,005 | 4 | B4 |
|  | D12-EXP-002 | 1 | B6 |
| D13 赞踩 | D13-FB-001,002,003,005,006 | 5 | B1 |
|  | D13-FB-004 | 1 | B6 |
| D14 Artifact | D14-ART-001..008 | 8 | B5 |
| D15 上下文预算 | D15-BUD-001..008 | 8 | B2 |
| D16 压缩 | D16-CMP-001..014 | 14 | B7 |
| D17 Prompt cache | D17-CACHE-001..007 | 7 | B2 |
|  | D17-CACHE-008,009 | 2 | B7 |
| D18 真实 DeepSeek | D18-DS-001..008 | 8 | B8 |
| D19 多实例 Redis Cluster | D19-CLU-001,003,004 | 3 | B3 |
|  | D19-CLU-002,005,006,007 | 4 | B4 |
| D20 租户/用户隔离 | D20-ISO-002,003,005,007 | 4 | B1 |
|  | D20-ISO-006 | 1 | B2 |
|  | D20-ISO-004 | 1 | B5 |
|  | D20-ISO-001（修正后） | 1 | B6 |
| D21 多页签边界 | D21-TAB-001..004 | 4 | B6 |
| D22 性能与资源 | D22-PERF-001..007 | 7 | B8 |
| D23 故障注入 | D23-FAULT-001,007,008 | 3 | B4 |
|  | D23-FAULT-002,003,010 | 3 | B3 |
|  | D23-FAULT-009 | 1 | B5 |
|  | D23-FAULT-004 | 1 | B6 |
|  | D23-FAULT-005,006 | 2 | B7 |

**合计（D20 修正后）**：B1 **22** + B2 **20** + B3 **14** + B4 **23** + B5 **15** + B6 **53** + B7 **18** + B8 **19** = **184**。24 域全覆盖，无缺漏、无重复。

---

## 4. D20 规格修正（冻结）

| 用例 | 原描述问题 | 冻结后的验收语义 | 主责 |
|---|---|---|---|
| `D20-ISO-001` | 要求“按租户/用户列出会话”，与本期“无用户会话索引、无多会话列表”冲突 | 改为**不得存在跨会话枚举**：任何接口都不能按租户或用户列出会话；只能通过已授权的当前会话 ID 访问，越权返回 404/不可见 | B6（原 B1 移出） |
| `D20-ISO-005` | 要求 Redis 键前缀包含 tenant/user，与 `ai:v1:{c:<cid>}` 冲突 | 改为验证**所有权与鉴权**：键名不塞 tenant/user；隔离由 `meta.owner` + API 身份校验 + 跨租户/跨用户 404 保证 | B1（保留） |

`06-完整测试用例.md` 的对应条目按上述语义同步（文本收敛属 B0 文档范围；不改变用例数量）。

---

## 5. 数值冻结

| 参数 | 冻结值 | 说明 |
|---|---|---|
| `O`（输出预留） | 8192 tokens | 显式 `max_tokens`，与 `application.yml` 当前值一致 |
| `C_safe` | 8192 tokens | 安全余量 |
| `C_biz` | 8192 tokens（初始） | 业务上下文上限初始值，按 D15-BUD-001 实测校准 |
| `T` | `min(0.8W, B)` | 触发线公式 |
| `R` | `0.16 × (W−O)`，clamp 4096..32768 | 保留窗口 |
| `C_tool_max` | `min(8 KiB, 2048 tokens)` | 单工具结果上限 |
| `q` | 1 | 摘要与主模型同价 |
| `h` | 0 | 冷缓存初始命中率 |
| `m` | 10 | 初始计划剩余轮次估计，**不是并发数**，用真实轮次分布校准 |
| `W` | 部署实际生效窗口 | 由 D15-BUD-001 读取记录，不预填 1e6 |
| **模型并发** | **不设上限/配额** | 按用户裁决删除；资源由超时、重试、连接与队列上限约束（见 §7） |

**TTL 与租约**：会话 24h 滑动（不叠加固定保留期）；`meta/turn/turns` +5min；`pending/summary/feedback/artifactRefs` +30min；guard +48h；run 记录与 stream 终态 1h；run 租约 30s/10s；claim 与压缩租约 60s 初始 / 20s 续租（owner token + epoch + compare-delete）；续期节流 60s（`SET NX PX 60000`）；摘要调用超时 60s（独立于租约）。

**清扫**：`due` 索引 100/批；删除 64/批；续期 64/批；不设固定清扫周期承诺，按 D02 实测收敛；不使用 `SCAN` 与 keyspace notifications。

**重连**：连续 3 次失败转入“恢复失败，可重试”。

---

## 6. 代码落位（冻结：每域一条活动调用链）

| 逻辑模块 | 当前职责位置（worktree 相对路径） | 落位结论 |
|---|---|---|
| `conversation-fact-store` | `backend/src/main/java/com/example/configmgr/ai/fact/ConversationFactStore.java`（B1 目标替换实现）；旧 `ai/run/RunStore.java`、`ai/history/ConversationTranscriptStore.java`、`ai/memory/RedisChatMemoryRepository.java`、`ai/feedback/RedisFeedbackStore.java` | B1 在 `ai.fact` 收敛单一契约并由 B2 接生产；接入前只能用于契约测试，旧链仍是唯一活动链，禁止新旧 Store 同时服务生产。键 `ai:v1:{c:<cid>}`；B2 接线并验收通过后按 §10 删除旧 run/transcript/memory/feedback 路径 |
| `pending-card-registry` | `ai/run/PendingToolCall.java`、`ai/gate/ConfirmGate.java`、`RunStore` 的 pending/req/decided | 保留语义，重写为 conversation 级 pending HASH |
| `projection-builder` | `ai/tool/ContextBuilder.java`、`ai/run/ResilientChatService.java` 的 prompt 组装、`ai/memory/MemoryWindow.java`、`ai/context/*` | 从事实构建单一投影；删除旧“历史数组 + 运行态”双源 |
| `budget-policy` | `ai/context/ContextTrigger.java`、`ContextBreakdown.java`、`ContextEstimator.java`、`ContextMeter.java`、`AiProperties.Context/Memory` | 旧 L1/L2/L3、13k、40 条、48k 口径由 `W/O/B/T` 替换 |
| `recovery-coordinator` | `ai/run/ResumeService.java`、`StartupResumeRunner.java`、`ai/web/AiController` resume/startup 端点、`RunStore` 快照/outbox | 展示恢复只读；执行恢复新 run + cardId/version；旧恢复链删除 |
| `claim-coordinator` | `ai/run/LeaseService.java`、`ConfirmGate` claim/latch、`RunStore` claim/lease/fence | conversation 级 claim 60s/20s；旧 run 租约/latch 链删除 |
| `ttl-policy` / `ttl-sweeper` / `purge-guard` | `ai/session/SessionActivityRenewal.java`、`SessionKeyRegistry.java`、`AiSessionPurgeService.java`、`SessionPurgePendingStore.java`、`SessionPurgeGuard.java`、`RunStore` TTL 路径 | 24h + 5/30min、due+guard、`EXPIRE GT`；guard 值 `PURGING/PURGED:<epoch>:<tenantId>`，purge fence 取 `meta.epoch`，不设独立 `meta.fence`；旧 session 键/TTL 链删除 |
| `artifact-ref` | 业务 `task/service`、`job/service`、`export`、文件/下载服务；`ai/tool/ToolResultLimiter`/`ToolResultShrink` 仅参照 | 会话只存引用信封，不存产物正文；业务服务保留 |
| `transport-stream` | `ai/run/SseChatEmitter.java`、`FrameStore.java`、`RedisFrameStore.java`、`RunRegistry.java`、`AiController` SSE | 会话级 Snapshot/eventSeq/coveredSeq；旧 run 级帧/snapshot 语义删除 |
| `ui-flows` | `frontend/src/stores/ai.ts`、`AiPanel.vue`、`api/sse.ts`、`types/sse.ts`、`utils/parts.ts`、`blocks.ts` | 单会话快照 + 单消息投影；旧双数组/run 级恢复状态删除 |
| `compaction-policy` | `ai/context/ContextCompactor.java`、`RollingSummarizer.java`、`ContextSummaryClient.java`、`CompactionFuse.java`、`ContextStateStore.java`、`RedisContextStateStore.java` | summaryView + summaryCoveredSeq + q/h/m + compaction lease；旧摘要视图/台账链删除 |

**保留不替换**：模型配置 DB（`AiConfig*`，按租户隔离）、provider registry/`OpenAiApi`/`ReasoningAware`（D16/D18 复核）、`AiJsonUtils`/`ModelOptionsUtils`、`GraphemeText`、`LogSampling`、tenant/identity、业务任务/作业/导出/文件服务、前端业务卡片与导出组件、SSE HTTP 底座。

**冻结纪律**：每个事实、传输、压缩域只允许一条活动调用链；不得新建平行 Store、双写适配器或第二套恢复链；未列出的新包创建视为偏离方案。

---

## 7. B1–B8 依赖与边界

```text
B0（本文件）
 └─ B1 会话事实/pending/feedback/隔离  —(事实与键就绪)—┐
     ├─ B2 投影与预算（只读 B1 快照）                  │
     ├─ B3 claim/恢复（单会话单活跃 run）              │
     └─ B4 TTL/清扫/guard（依赖 B1 键规范）            │
         ├─ B5 artifact 引用与业务边界                  │
         ├─ B6 传输/UI（依赖 B1+B2+B3）                 │
         └─ B7 压缩（依赖 B2+B3+B5）                    │
B8 全量 184 用例 + 真实 DeepSeek + 性能基线（依赖 B1–B7）
```

- 每批只依赖其箭头来源；跨批用例的支撑断言不得替代主责批次验收。
- B1 只交 `ai.fact` 契约与测试，不接生产；B2 负责把调用链切到该实现。接入前旧链是唯一活动链，禁止双链同时服务生产。`create` 与 `append` 分离：`append` 只写已存在会话，未知 id 与他人 id 统一 NOT_FOUND，不作为存在性探针。
- 资源约束（全批）：线程池/连接/队列/定时任务/超时/重试/轮询频率有界、可停止、可恢复；无请求限流与配额；`due` 是唯一跨槽索引；不引入用户会话索引、全库 `SCAN`、`KEYS`、`FLUSH*`。
- 模型调用：不设并发配额；以单请求超时、重试次数、连接池与请求队列上限约束；摘要与主对话共享同一套资源规则，不允许因摘要挤占业务资源。

---

## 8. 产品语义（冻结）

| 场景 | 语义 |
|---|---|
| 会话已过期 | HTTP 410 |
| 会话清理中（PURGING） | 409 / 425 |
| 会话从未存在或不属于当前身份 | 404 / 不可见 |
| 刷新、重连 | 只读回放，不触发工具、不重复创建作业、不重复提交 |
| TTL 续期 | 只有用户可见的主动继续算活动；纯后台重连不续期 |
| feedback | 随会话 +30min，不做长期分析 |
| 活跃 run 收口窗口 | `min(租约到期, expiresAt + 5min)` |
| 重连连续失败 | 3 次后进入“恢复失败，可重试” |
| 待决卡 | 不进入模型输入、不被摘要、不被裁剪；压缩只覆盖已闭合轮次 |
| 产物 | 会话只存引用；删除会话不级联删业务产物；引用失效返回“不可再取” |

---

## 9. 阈值：先采集，后裁决

- B0 不预填单请求、单会话、单键、stream 的绝对拒绝阈值；由 D15/D22 采集真实分布（p50/p95、TTFT、命令数、单键大小、stream 长度）。
- B0–B7 使用既有上限保护（超时、重试、单键/stream 上限、批次上限），不新增硬编码阈值。
- 采集数据在 B8 前提交用户裁决唯一阈值；裁决前不得以“经验值”替代。
- 性能无绝对 SLA：先记录基线，SLA 由用户另行裁决。

---

## 10. 旧实现删除顺序（新域验收后删除）

| 顺序 | 触发条件 | 删除范围 |
|---|---|---|
| 1 | B2 接线并验收通过（B1 只交 `ai.fact` 契约） | 旧 `RunStore` run/transcript/memory/feedback 路径、旧键与 `ConversationTranscriptStore` 旧契约 |
| 2 | B3 验收通过 | `ConfirmGate` latch/resume 旧分支、`LeaseService` 旧 run 租约链、`ResumeService`/`StartupResumeRunner`/`CancelledRunFinalizer` 旧恢复链 |
| 3 | B4 验收通过 | `SessionKeyRegistry`、`SessionActivityRenewal`、`SessionGate`、`AiSessionPurgeService`、`SessionPurgePendingStore`、`SessionPurgeGuard` 的旧 session 键/TTL 链 |
| 4 | B6 验收通过 | `UiRunProjector`、`UiRunSnapshot`、`SseChatEmitter` run 级快照/replay/terminal grace、`FrameStore`/`RedisFrameStore` 旧 `xevents/seq/uisnap`、`TerminalOutbox` 与 relay、前端旧双数组/恢复状态机 |
| 5 | B7 验收通过 | `ContextCompactor`、`RollingSummarizer`、`ContextTrigger`、`ContextStateStore`/`RedisContextStateStore`、`ContextSummaryClient`、`MemoryWindow`、`HardTrim`、`ToolResultClearing`/`ToolResultShrink` 旧链（纯观测指标可保留重接） |
| 6 | B8 验收通过 | 全仓扫描确认无新旧活动调用链并存；删除残留旧测试与旧键文档 |

**纪律**：不迁移旧 key、不双写、不双读、不保留兼容适配器；旧 Redis key 由 TTL 到期或运维清空；旧代码只在新域用例通过后删除，禁止提前删除导致活动链断裂。

---

## 11. B0 开工条件（已满足）

- [x] 目标权威与开工授权：用户“开始吧”（2026-12-13）。
- [x] 24 域 184 用例主责映射冻结（含 D20 修正后 22/20/14/23/15/53/18/19=184）。
- [x] 全部数值冻结（§5），模型并发上限按裁决删除。
- [x] 代码落位与保留/替换/删除标记冻结（§6）。
- [x] 产品语义与 HTTP 状态冻结（§8）。
- [x] 旧实现删除顺序冻结（§10）。
- [x] 阈值采集后裁决的边界明确（§9）。
- [x] 本文件与裁决台账已落盘；**未改生产代码**。

**结论：B0 具备开工条件，B1 可启动。**
