# Redis 生产类直驱压测（P0–P2）

本入口直接实例化并调用生产类/生产 runner，不使用 `redis-protocol` 的候选 Lua 或状态机。Java 代码位于：

```text
backend/src/test/java/com/example/configmgr/perf/production/
```

复用现有 `HarnessConfig / RedisHarness / Manifest / HarnessMetrics / OutputWriter`，输出同名的 `manifest.json`、`results.json`、`protocols.json`、`verify.json`、`cleanup.json`。只连接显式隔离的 Redis；不启动 HTTP 服务、不执行项目测试、不驱动模型。DB 候选、事务、附件和文件依赖使用 Mockito 或场景独立目录隔离，Redis 命令、Lua、runner 和业务断言均由真实生产实现执行。

**静态 `test-compile` 已通过；完整 23/23 场景 standalone、真实 Cluster 与性能达标验收尚未执行（NOT_RUN）。现有真实 standalone 证据仅为两次 dirty 工作区的单场景开发证据（`_perf-b3-run-01/02`，standalone `127.0.0.1:6391`，`coverageStatus=PARTIAL / scenario subset`），不能作为 clean HEAD 验收或性能达标证据。真实 clean HEAD standalone/Cluster 结果必须由下述隔离设备执行产生，不能用静态编译代替实测 PASS，未实测前不得宣称性能或覆盖达标。**

## 终态错误分类与证据边界

本入口只证明生产类直驱场景中实际执行的 Redis 命令、Lua、runner 和业务断言；Mockito 只证明所配置替身边界内的交互，不证明真实数据库或 API 集成。`coverageStatus=COMPLETE` 也仅表示下述 P0–P2 直驱矩阵及必需故障点完整，不表示端到端 API、真实模型、真实业务数据库、真实浏览器或专用规模设备验收完整。

普通业务/模型 `error` 与 typed transcript error 必须独立分类：

| 类别 | 必须保留的事实 | 禁止的归并 |
| --- | --- | --- |
| 普通业务/模型 `error` | 按真实失败记 `runStatus=FAILED`，保留实际业务/模型错误码 | 不得借 transcript 降级名义改写为健康完成 |
| typed transcript error | 保留实际 `runStatus`（可以是 `DONE`）、帧内具体 `code`（包括 `AI_TRANSCRIPT_INCOMPLETE` 或 `AI_TRANSCRIPT_WRITE_FAILED`）、`transcriptDegraded=true`、`historyComplete=false` | 不得强行映射为普通 `FAILED`，也不得忽略降级字段后按健康 `DONE` 通过 |

正常健康 `done/error` 场景一旦出现 `transcriptDegraded=true`、`historyComplete=false` 或上述两个 transcript 错误码，一律判 FAIL；只有专用故障场景可以把 typed transcript error 记为预期降级证据，且不得混入健康 PASS。`DONE` 只表示 run 的权威状态，不等于 transcript 完整。

本入口无 HTTP、无真实模型，且 DB 候选等依赖使用 Mockito，因此无论直驱场景是否 PASS，都**不能外推证明**新的 assistant reasoning 捕获、API history 完整性（同 run 的最终 assistant、reasoning/工具/表单 parts、顺序和最终结局）或 `DONE + transcriptDegraded` 契约。上述三项必须取得真实 HTTP/API/SSE、真实 Redis 键与 TTL、以及真实业务数据库中既有业务结果的对照证据；AI 会话及运行数据仍不得落库，不能用 Mockito、静态编译或本直驱矩阵替代这些运行证据。

## 场景清单（23）

当前 catalog 实际注册 23 个场景：P0 7、P1 8、P2 8。旧清单中已删除的旧场景不恢复，也不作为当前矩阵或覆盖声明。

### P0：删除主事故面与核心写协议（7）

- `startup_runner_active_scan_1m`（专用百万规模设备外部证据边界，独立属性标注）
- `run_hitl_decision_claim_complete`（保留 HITL 单胜者/取消原子性/旧 epoch fence 与 run ledger/idem 断言）
- `memory_concurrent_cas_and_staging`（legacy-compatible 组件级，不是主链证据）
- `kb_generation_prune_recovery`
- `lease_fenced_takeover_cluster`（run lease 与 B7 compaction lease 单创建者/epoch/takeover/fence 断言）
- `conversation_event_snapshot_terminal`（B6：events/snapshot/replay/gap/trim、terminal attempt/receipt/commit/replay）
- `conversation_recovery_decision_terminal`（B3a/B3d：真实 RunStore/LeaseService/ClaimCoordinator/ConversationFactStore/RedisConversationEventStore/TerminalCommit/ConversationTerminalKernel/RecoveryCoordinator 边界；`ToolPreflightService.inspect` 真实预检；APPROVE/REJECT/CANCEL 三套独立 conversation/run/card/turn fixture；新 run 首次派发前故障注入与重试无重复副作用；受控屏障下观察真实 `RENEW_SCRIPT` 续租刷新 TTL（未按未续租速率衰减）且 fence 保持，再经真实 `ConversationTerminalKernel.tryCommit` + receipt replay + `RunStore.get` 重读完成终态。**覆盖边界仅限恢复协调、租约续租、组合写门、终态提交与幂等**：工具执行入口 `RecoveryTools` 是受控 fixture（只真实调用 `ToolPreflightService.inspect` 与 `RunStore.appendLedger`），不验证模型生成或完整工具执行主链；`ConfirmGate` 仅列为相关类；`ResilientChatService` 仅执行构造器与 `emitterFor`（依赖 ContextBuilder/ToolRegistry/RunRegistry 为受控 mock），未执行 `buildProjection`/`driveResumed`；`SpToolCallingManager` 仅执行父类构造器，生产 `resolvePending` 被 `RecoveryTools` 覆写未执行；屏障释放后的 cleanup 仅作清理证据，不冒充真实恢复驱动执行证据）

### P1：高放大接口、跨实例一致性与资源治理（8）

- `job_watchdog_singleflight`
- `task_delete_slow_redis_lock_hold`
- `task_event_pubsub_fanout`
- `task_event_slow_emitter_saturation`（真实浏览器外部证据边界，独立属性标注）
- `transcript_large_pagination`（legacy-compatible 组件级，不是主链证据）
- `kb_refresh_large_corpus`
- `redis_availability_down_recovery`
- `fact_summary_compaction_lease_cas`（B7：summary publish CAS/coveredHash、compaction lease 单飞/丢失、dry-run/worth、共享有界摘要执行池）

### P2：固定配置、健康、缓存与降级（8）

- `task_event_redis_down_lazy_start`
- `cancel_and_observation_lifecycle`
- `memory_find_ids_scan`
- `kb_cache_outage_fallback`
- `ai_model_catalog_cache`
- `create_task_draft_merge_large`
- `startup_topology_contract`（single-master 定向故障外部证据边界，独立属性标注）
- `health_degradation_observability`

不注册 P3，不重复场景 ID。standalone 与 Cluster 使用完全相同的生产类和业务断言；每场景有独立 namespace/copy，背景键、共享 HASH field、run/purge 索引 member、ZSET member 只处理本工具登记项。

### 场景执行约束与并行边界

- 场景在单进程内共享故障注入队列（`FaultInjectingConnectionFactory`）和 `PERF_NAMESPACE`；必须串行执行所选场景，不要并发启动多个 harness 进程争用同一故障队列或同一 Redis 时序面。
- KB 三个场景（`kb_generation_prune_recovery`、`kb_refresh_large_corpus`、`kb_cache_outage_fallback`）共享全局键 `KbCache.MANIFEST_KEY / GENERATION_KEY / LOCK_KEY`，必须在同一命名空间内串行执行，并由本场景条件恢复/清理。
- `memory_find_ids_scan` 需要在隔离的小 keyspace 上运行；超过 `PERF_MEMORY_FIND_IDS_MAX_KEYSPACE` 或任一节点 DBSIZE 不可知时不执行 SPI SCAN，记录本次 `coverageLimit` 并如实 PARTIAL；成功走隔离小 keyspace 路径会清除旧的 `coverageLimit` 与历史跳过标记，不因旧 manifest 永久失效。
- `startup_runner_active_scan_1m` 的百万背景只应在专用压力设备上执行；标准直驱运行以独立属性 `evidenceScope=DEDICATED_SCALE_DEVICE_REQUIRED` 标注该外部证据边界，不转成直驱矩阵的永久 `coverageLimit`。
- `task_event_slow_emitter_saturation` 的 `getJob -> onSnapshot` 快照轮询补偿需要真实浏览器；Java 场景只证明后端 pub/sub 与 SSE 写预算，以独立属性 `evidenceScope=EXTERNAL_BROWSER_REQUIRED`、`snapshotPollingCoverage=PARTIAL` 标注外部证据边界，不阻断直驱 `COMPLETE`。
- `task_delete_slow_redis_lock_hold` 使用真实命令边界延迟模拟慢 Redis，避免与同一 Redis 上对时序敏感的其它场景并行，防止互相放大耗时。
- 新 B6/B7 场景使用真实生产 `ConversationFactStore`、`RedisConversationEventStore`、`TerminalCommit`、`LeaseService`、`CompactionPlanner`、`ContextSummaryClient`；其 B1/B6/B7 键、turn key、claim/lease/fence key 与 `ai:v1:due` ZSET member 都纳入 manifest ownership/cleanup/verify。

## 证据与清理

- `results.json`：完整输入、manifest 属性、逐阶段耗时、真实 Lettuce 命令数、失败命令数、SCAN/HSCAN 页数、请求字节、协议断言、覆盖状态及清理结果。
- `verify.json`：生产断言与 retained 控制样本。
- `cleanup.json`：自有键、共享 HASH 自有 field、自有 ZSET member、背景键、run/purge 索引 member 和外部控制样本。
- KB 共享 manifest 仅按本场景发布值条件恢复；generation 仅在当前值仍为本场景最新值时条件恢复/删除，不覆盖其他场景新代次；lease 仅按 token 条件删除。
- 清理不使用 FLUSH、KEYS 或全键 SCAN。单调 generation 不回退到覆盖其他场景的新值，外部 member/新值不回删。
- 所选场景缺 dataset 时 cleanup 返回 `unknown/not generated` 且 `complete=false`。

## 覆盖与故障

默认 `PERF_FAULT_INJECTION=true`、`PERF_FAULT_OPERATIONS=all`。完整 P0–P2 覆盖要求全部 23 场景及以下故障操作启用：

```text
rpush,sadd,rename,cas,staging_discard,hdel,eval,hgetall,set,get,
index_eval,registration_delete,tombstone_set,del,srem,lpush,hget,
ping,subscribe,zrem,AI_FRAME_APPEND,scan,MEMORY_CLEAR,zrangebyscore,pexpire
```

场景子集、关闭故障或故障子集均为显式缩减实验：`coverageStatus=PARTIAL`，最终 verify/exit 为非 PASS，并记录 `coverageReason`。

`coverageStatus` 由 harness 在每次写结果前统一评估（不依赖场景执行期的临时状态）：

1. 任一选中场景在**本次执行**中通过 `ProductionScenario.coverageLimit` 声明限制 ⇒ `PARTIAL`，`coverageReason` 记录场景与限制原因；harness 不再回退读取历史 manifest 的 `coverageLimit` 属性，条件限制必须按本次执行重算。
2. 选中场景不等于完整 23 场景 catalog ⇒ `PARTIAL`（`scenario subset`）。
3. 必需故障操作未全部启用 ⇒ `PARTIAL`（`required fault not enabled`）。
4. 只有完整 23 场景、全部必需 fault 启用且本次没有任何场景级 `coverageLimit` 时才为 `COMPLETE`。

外部证据边界不转成直驱矩阵的永久 `coverageLimit`，而是保留在 manifest dataset 的独立属性中，不阻断直驱矩阵 `COMPLETE`：

- `startup_runner_active_scan_1m`：`evidenceScope=DEDICATED_SCALE_DEVICE_REQUIRED`（百万背景需专用压力设备；直驱仅覆盖标准设备规模）。
- `task_event_slow_emitter_saturation`：`evidenceScope=EXTERNAL_BROWSER_REQUIRED`、`snapshotPollingCoverage=PARTIAL`（`getJob -> onSnapshot` 快照轮询补偿需真实浏览器；Java 仅证明后端路径）。
- `startup_topology_contract`：`evidenceScope=SINGLE_MASTER_TARGETED_FAULT_NOT_SUPPORTED`、`singleMasterCoverage=PARTIAL`（现有故障代理不能按 slot/master 定向，不能用普通一次 PING 冒充单 master 故障）。
- `memory_concurrent_cas_and_staging` 与 `transcript_large_pagination`：`evidenceScope=LEGACY_COMPONENT_COMPATIBLE`、`mainChainEvidence=false`（保留真实组件断言与键形/清理，但不是主链证据）。当 B6 `conversation_event_snapshot_terminal` 与 B7 `fact_summary_compaction_lease_cas` 同时入选时，legacy 场景不阻断直驱 `COMPLETE`；缺少任一主链场景时才以 `LEGACY_COMPONENT_COMPATIBLE` 限制记为 `PARTIAL`。
- `memory_find_ids_scan`：仅当本次执行因 DBSIZE 超过 `PERF_MEMORY_FIND_IDS_MAX_KEYSPACE` 或不可知而跳过 SPI SCAN 时声明 `coverageLimit` 并记 `PARTIAL`；隔离小键空间成功执行会清除旧 `coverageLimit`（`generate` 也会清理历史跳过标记），执行真实枚举、排序/反转义、故障降级与恢复断言。
- `run_hitl_decision_claim_complete` 继续保留当前有效 run/claim/cancel 键形、同槽断言、HITL 单胜者/取消原子性/旧 epoch fence，以及 run ledger/idem 断言，不因组件级场景标注而删减。

外部浏览器、专用设备与单 master 定向故障验收需要独立证据；直驱矩阵 `COMPLETE` 只表示完整 23 场景与必需故障点执行完整，不得据此外推这些外部路径 PASS，也不得把外部属性改写成直驱结果。

## 性能门禁与覆盖口径（23 场景）

- 23/23 场景的功能断言、provenance 与清理验证都必须通过；`conversation_recovery_decision_terminal` 与其余 21 个真实 Redis 场景必须有 `count>0` 的真实命令延迟样本（`p50/p95/p99/max` 与 `failedCommands` 归因写入 `results.json`）。
- `startup_topology_contract` 是零命令契约场景：显式 `metricStatus=NOT_APPLICABLE`，不得有 Redis 命令样本（不得为凑样本额外发 PING），并以 `topology_binding_emits_no_redis_commands` 为产品断言。
- 性能门禁 `ProductionPerformanceGate` 不提供统一默认阈值；每个真实 Redis 场景必须显式提供正整数的 `PERF_MAX_P95_MS_<SCENARIO>` 与 `PERF_MIN_SAMPLES_<SCENARIO>`（`<SCENARIO>` 为场景 ID 大写）。缺失、非法（非正整数/0/负数/非数字）或样本数不足均进入 `unknown` 且门禁不通过，p95 超限进入失败；`measure`/`verify` 与进程退出码均受影响。`startup_topology_contract` 继续 `NOT_APPLICABLE` 且要求零样本；场景状态为 `null`/非 `ok`、planned fault 零触发（planned != fired）或存在 `unfiredFaults` 均判失败。
- `.env.example` 中上述变量全部留空作为待填写模板，不提供推荐值或默认通过值；上线/验收阈值由执行方按场景容量目标显式填写。
- `verify` 在 cleanup 前核对功能、性能、provenance 与 retained；cleanup 后再次 `verify` 必须 23/23 dataset 均为 `state=cleaned`、`residue=0`、`retainedPresent=true`。`--keep` 或 cleanup dry-run 不得形成“cleanup 后 ok”的证据。
- 预期故障注入按 `scenario/stage/command/expectedFaultId/reason` 恰好记录一次；任何未匹配预期故障规则的失败都会使 verify 失败。

### 每场景性能门禁变量（22 个真实 Redis 场景）

以下每个场景都需要同时设置 `PERF_MAX_P95_MS_<SCENARIO>` 与 `PERF_MIN_SAMPLES_<SCENARIO>` 两个正整数值；变量缺失或非法时该场景为 `unknown`，整次门禁不通过。`startup_topology_contract` 为 `NOT_APPLICABLE`，无需且不得设置阈值来凑样本。

| 场景 ID | 最小样本变量 | 最大 P95 变量 |
| --- | --- | --- |
| `startup_runner_active_scan_1m` | `PERF_MIN_SAMPLES_STARTUP_RUNNER_ACTIVE_SCAN_1M` | `PERF_MAX_P95_MS_STARTUP_RUNNER_ACTIVE_SCAN_1M` |
| `run_hitl_decision_claim_complete` | `PERF_MIN_SAMPLES_RUN_HITL_DECISION_CLAIM_COMPLETE` | `PERF_MAX_P95_MS_RUN_HITL_DECISION_CLAIM_COMPLETE` |
| `memory_concurrent_cas_and_staging` | `PERF_MIN_SAMPLES_MEMORY_CONCURRENT_CAS_AND_STAGING` | `PERF_MAX_P95_MS_MEMORY_CONCURRENT_CAS_AND_STAGING` |
| `kb_generation_prune_recovery` | `PERF_MIN_SAMPLES_KB_GENERATION_PRUNE_RECOVERY` | `PERF_MAX_P95_MS_KB_GENERATION_PRUNE_RECOVERY` |
| `lease_fenced_takeover_cluster` | `PERF_MIN_SAMPLES_LEASE_FENCED_TAKEOVER_CLUSTER` | `PERF_MAX_P95_MS_LEASE_FENCED_TAKEOVER_CLUSTER` |
| `conversation_event_snapshot_terminal` | `PERF_MIN_SAMPLES_CONVERSATION_EVENT_SNAPSHOT_TERMINAL` | `PERF_MAX_P95_MS_CONVERSATION_EVENT_SNAPSHOT_TERMINAL` |
| `conversation_recovery_decision_terminal` | `PERF_MIN_SAMPLES_CONVERSATION_RECOVERY_DECISION_TERMINAL` | `PERF_MAX_P95_MS_CONVERSATION_RECOVERY_DECISION_TERMINAL` |
| `job_watchdog_singleflight` | `PERF_MIN_SAMPLES_JOB_WATCHDOG_SINGLEFLIGHT` | `PERF_MAX_P95_MS_JOB_WATCHDOG_SINGLEFLIGHT` |
| `task_delete_slow_redis_lock_hold` | `PERF_MIN_SAMPLES_TASK_DELETE_SLOW_REDIS_LOCK_HOLD` | `PERF_MAX_P95_MS_TASK_DELETE_SLOW_REDIS_LOCK_HOLD` |
| `task_event_pubsub_fanout` | `PERF_MIN_SAMPLES_TASK_EVENT_PUBSUB_FANOUT` | `PERF_MAX_P95_MS_TASK_EVENT_PUBSUB_FANOUT` |
| `task_event_slow_emitter_saturation` | `PERF_MIN_SAMPLES_TASK_EVENT_SLOW_EMITTER_SATURATION` | `PERF_MAX_P95_MS_TASK_EVENT_SLOW_EMITTER_SATURATION` |
| `transcript_large_pagination` | `PERF_MIN_SAMPLES_TRANSCRIPT_LARGE_PAGINATION` | `PERF_MAX_P95_MS_TRANSCRIPT_LARGE_PAGINATION` |
| `kb_refresh_large_corpus` | `PERF_MIN_SAMPLES_KB_REFRESH_LARGE_CORPUS` | `PERF_MAX_P95_MS_KB_REFRESH_LARGE_CORPUS` |
| `redis_availability_down_recovery` | `PERF_MIN_SAMPLES_REDIS_AVAILABILITY_DOWN_RECOVERY` | `PERF_MAX_P95_MS_REDIS_AVAILABILITY_DOWN_RECOVERY` |
| `fact_summary_compaction_lease_cas` | `PERF_MIN_SAMPLES_FACT_SUMMARY_COMPACTION_LEASE_CAS` | `PERF_MAX_P95_MS_FACT_SUMMARY_COMPACTION_LEASE_CAS` |
| `task_event_redis_down_lazy_start` | `PERF_MIN_SAMPLES_TASK_EVENT_REDIS_DOWN_LAZY_START` | `PERF_MAX_P95_MS_TASK_EVENT_REDIS_DOWN_LAZY_START` |
| `cancel_and_observation_lifecycle` | `PERF_MIN_SAMPLES_CANCEL_AND_OBSERVATION_LIFECYCLE` | `PERF_MAX_P95_MS_CANCEL_AND_OBSERVATION_LIFECYCLE` |
| `memory_find_ids_scan` | `PERF_MIN_SAMPLES_MEMORY_FIND_IDS_SCAN` | `PERF_MAX_P95_MS_MEMORY_FIND_IDS_SCAN` |
| `kb_cache_outage_fallback` | `PERF_MIN_SAMPLES_KB_CACHE_OUTAGE_FALLBACK` | `PERF_MAX_P95_MS_KB_CACHE_OUTAGE_FALLBACK` |
| `ai_model_catalog_cache` | `PERF_MIN_SAMPLES_AI_MODEL_CATALOG_CACHE` | `PERF_MAX_P95_MS_AI_MODEL_CATALOG_CACHE` |
| `create_task_draft_merge_large` | `PERF_MIN_SAMPLES_CREATE_TASK_DRAFT_MERGE_LARGE` | `PERF_MAX_P95_MS_CREATE_TASK_DRAFT_MERGE_LARGE` |
| `health_degradation_observability` | `PERF_MIN_SAMPLES_HEALTH_DEGRADATION_OBSERVABILITY` | `PERF_MAX_P95_MS_HEALTH_DEGRADATION_OBSERVABILITY` |

执行 `./run.sh all --execute` 前必须提供全部适用变量，否则 `measure`/`verify` 的 gate 决策为 `unknown`/失败并返回非零退出码。每个变量的值必须是正整数；`.env.example` 中它们全部为空占位，不提供推荐值或默认通过值。

**Cluster clean HEAD 与 SHA 一致性**：最终 standalone 与 Cluster 证据必须来自同一已提交 clean HEAD（`git status --porcelain` 为空，HEAD 与 standalone 证据提交一致），且两份 provenance 的 `class/source/Lua SHA` 必须逐项一致；任何 SHA 缺失、`unavailable`、`error` 或不一致均使 verify 失败。本地 dirty 工作区只允许作为带 `dirty=true` 标记的开发证据，不能作为 clean HEAD 验收证据。
- 新综合场景只登记并清理本场景 owned 键：old/new run 的 run/runstate/pending/claim/ledger/idem/seq/xevents/lease/fence/epoch/req/decided/xack/xtrim/receipt/attempt/ack、会话 meta/turns/turn/pending/summary/feedback/artifactRefs/guard/throttle/claim/claimFence/claimEpoch/events/snapshot/trim、session current/active/runs 索引以及 `ai:v1:due`、`ai:recovery:due` 成员；继续只用精确 `DEL/HDEL/ZREM`，不引入 `KEYS/FLUSH/SCAN` 清理。

## 证据边界与不在本矩阵范围

- **滚动部署不在本矩阵声明**：多实例滚动升级、浏览器多页签/刷新与连接恢复由 cluster3 多实例/浏览器验收承担，本直驱矩阵不覆盖、也不宣称覆盖。
- **税则/税码/税区及页面刷新 E2E 不在本矩阵**：这些业务页面与浏览器交互属于另一 E2E 矩阵，不向 Redis 低层性能场景硬塞。
- **ConfirmGate 不在恢复综合场景的已执行路径**：`conversation_recovery_decision_terminal` 的决策路径不经过 `ConfirmGate`，仅作为相关类记录，不写为已执行类。
- **恢复综合场景不声明模型生成/完整工具主链**：该场景的真实执行类只包含存储/租约/claim/协调器/kernel/预检；`ResilientChatService` 仅真实执行构造器与 `emitterFor`（依赖 `ContextBuilder`/`ToolRegistry`/`RunRegistry` 为受控 mock），未执行 `buildProjection`/`driveResumed`，既不属于“未执行”也不属于受控 fixture；`SpToolCallingManager` 仅执行父类构造器，生产 `resolvePending` 被 `RecoveryTools` 覆写未执行；`ConfirmGate` 仅列为相关类；`ContextBuilder`、`ToolRegistry`、`RunRegistry` 与工具执行入口 `RecoveryTools` 均属受控 fixture，不写为已执行生产主链。屏障释放时新 run 已由真实 kernel 提交终态，恢复驱动会因非 RUNNING 跳过，因此 barrier 后只证明 context/claim/lease 清理，不证明真实恢复驱动执行。场景覆盖范围仅为恢复协调、续租、组合写门、终态提交与幂等。
- **续租证据口径**：受控屏障观察的是真实 `RENEW_SCRIPT` 刷新 TTL 且未按未续租的 500ms 速率衰减、lease 值与 fence 保持不变，不宣称 TTL 单调增加；现有开发证据 Run 1 为 `2982→2938`、Run 2 为 `2851→2889`，两次 fence 均保持为 `2`。
- **clean HEAD 与 SHA 一致性**：最终 standalone 与 Cluster 若声称验证同一实现，必须在同一 clean HEAD 基线上执行；Cluster 命令先检查工作区干净，并要求 `class/source/Lua SHA` 与最终 standalone 证据逐项一致。本地 dirty 工作区只能作为带明确 dirty 标记的开发证据，不能作为 clean HEAD 验收证据；dirty 结果只有在所有 class/source/Lua SHA 全部吻合并明确标记 `dirty=true` 时才允许记录。
- 每批提交只能纳入本批批准文件，不得夹带无关 dirty 变更；本轮新增批准文件为场景类、catalog、gate 与 README（provenance 类清单如主控要求需单独补入批次文件，不在本批擅自修改）。

## standalone 6391 设备执行命令

```bash
cd <repo>/scripts/perf/redis-production
export MVN=/path/to/apache-maven/bin/mvn
export PERF_MVN_MODE=offline
export REDIS_MODE=standalone
export REDIS_HOST=127.0.0.1
export REDIS_PORT=6391
export REDIS_DB=0
export PERF_ISOLATED_ENV=true
export PERF_NAMESPACE=prod-sa-smoke-001
export PERF_OUTPUT_DIR=./out-sa-smoke-001
export PERF_PROFILE=smoke
export PERF_SCENARIOS=                    # 空 = 全部 23 场景，串行执行
# 必须显式设置全部适用场景的 PERF_MAX_P95_MS_<SCENARIO> 与 PERF_MIN_SAMPLES_<SCENARIO> 正整数值（见上表）

./run.sh doctor
./run.sh all --execute

# 也可分阶段复核同一证据链（generate→measure→verify→cleanup→再次 verify）：
./run.sh generate --execute
./run.sh measure --execute
./run.sh verify
./run.sh cleanup                      # dry-run，只列计划
./run.sh cleanup --execute
./run.sh verify
```

## 配置

模板见 `.env.example`。安全默认值不变：`PERF_ISOLATED_ENV=false`、全局写门禁关闭、非默认 DB/远程需显式确认、cleanup 默认 dry-run。`PERF_NAMESPACE` 必须显式指定。

规模与专项输入：

- `PERF_STARTUP_BACKGROUND_KEYS`：默认 smoke=2000、full=100000、stress=1000000；超过 10000 需 `PERF_ALLOW_LARGE_SCALE=true`，超过 100000 还需 `PERF_ALLOW_BACKGROUND_MILLION=true`。
- `PERF_STARTUP_EXTERNAL_ACTIVE_KEY` / `PERF_STARTUP_EXTERNAL_REMOTE_KEY` / `PERF_STARTUP_EXTERNAL_INVALID_KEY`：仅登记已存在的外部控制键，不创建、不删除。
- `PERF_MEMORY_MESSAGE_BYTES` 默认 16384；`PERF_MEMORY_CONCURRENT_RUNS` 默认 4；`PERF_LEASE_CONCURRENT_OWNERS` 默认 8（2..64）。
- `PERF_MEMORY_FIND_IDS_MAX_KEYSPACE` 默认 200000；仅限制诊断 SPI 压测是否在执行前继续，不改变生产 `SCAN COUNT`，也不是生产超时或场景成功替代物。
- `PERF_KB_CORPUS_DOCS` 默认 130（65..256，小样本，不生成一万文档）；`PERF_KB_CORPUS_BODY_BYTES` 默认 256（64..2048）。
- `PERF_TASK_EVENT_SATURATION_FRAMES` 默认 32（8..256）。
- `PERF_TASK_REDIS_DELAY_MS` 默认 80（1..2000），用于任务删除边界延迟/失败与恢复验证。

故障注入发生在真实 Redis 命令/生产 Lua 调用边界，不复制或替换脚本。manifest 在任何场景写操作前先保存占位，失败时保存同一对象的部分键面；后台 ticker 在 `finally` 停止，cleanup 不因场景失败跳过。

## Cluster 设备执行命令

> 前置：必须在待验收的 **clean HEAD** 基线上执行（`git status --porcelain` 为空，HEAD 与 standalone 证据的提交一致）；本机 dirty 工作区只能产出带明确 `dirty=true` 标记的开发证据。同一实现的前置由主控把批准变更提交到同一基线后满足，本批不夹带无关 dirty 变更。Cluster 证据必须与最终 standalone 证据的 `class/source/Lua SHA` 逐项一致；任何 SHA 缺失、`unavailable`、`error` 或不一致都使 verify 失败。滚动部署与税则页面 E2E 不在本矩阵声明范围。

```bash
cd <repo>/scripts/perf/redis-production
git status --porcelain                  # 必须为空（clean HEAD）
export MVN=/path/to/apache-maven/bin/mvn
export PERF_MVN_MODE=offline             # 新设备缺依赖时改 online
export REDIS_MODE=cluster
export REDIS_CLUSTER_NODES=10.0.0.11:6379,10.0.0.12:6379,10.0.0.13:6379
export REDIS_DB=0
export PERF_ISOLATED_ENV=true
export PERF_CONFIRM_REMOTE=true
export PERF_NAMESPACE=prod-cl-smoke-001
export PERF_OUTPUT_DIR=./out-cl-smoke-001
export PERF_PROFILE=smoke
export PERF_SCENARIOS=                    # 空 = 全部 23 场景
# 必须显式设置全部适用场景的 PERF_MAX_P95_MS_<SCENARIO> 与 PERF_MIN_SAMPLES_<SCENARIO> 正整数值（见上表）

./run.sh doctor
./run.sh all --execute

# 也可分阶段复核同一证据链：
./run.sh generate --execute
./run.sh measure --execute
./run.sh verify
./run.sh cleanup                      # dry-run，只列计划
./run.sh cleanup --execute
./run.sh verify
```

百万启动背景（专用设备、单场景，结果仍为 PARTIAL）：

```bash
export PERF_NAMESPACE=prod-cl-startup-1m-001
export PERF_OUTPUT_DIR=./out-cl-startup-1m-001
export PERF_PROFILE=stress
export PERF_STARTUP_BACKGROUND_KEYS=1000000
export PERF_ALLOW_LARGE_SCALE=true
export PERF_ALLOW_BACKGROUND_MILLION=true
export PERF_SCENARIOS=startup_runner_active_scan_1m
./run.sh all --execute
```

Windows CMD 使用相同环境变量并执行 `run.cmd`。外部证据边界（真实浏览器、专用百万设备、单 master 定向故障、legacy 组件兼容场景）保留为 manifest dataset 的独立属性，不作为直驱矩阵的永久 `coverageLimit`；完整 Java 直驱矩阵只有在全部 23 场景、全部必需故障点都执行且本次没有任何场景级 `coverageLimit` 时 `coverageStatus=COMPLETE` 才成立，`COMPLETE` 不代表这些外部路径验收通过。未实测前不得宣称性能或覆盖达标。
