# AI 对话续跑通知与滚动恢复最小改造方案（2026-12-15，修订版）

## 1. 目标与边界

解决 373 基线的两类恢复问题：

1. 非持租实例收到决策或前端结果后，`LEASE_HELD_ELSEWHERE` 仅有一次默认 35 秒重试。
2. 持租实例崩溃或滚动替换后，已决 SUSPENDED 受 180 秒窗口、defer 和扫描跳过影响而形成恢复空窗。

只做可靠性小修：

- 不新增 v2 索引、`eventVersion`、第二 member 格式、新持久 key 或新 TTL。
- 不改正常 park 放租、RUNNING 的 180 秒窗口、26h TTL、decided/claim/fence/ledger/idem。
- 不删除 `unresolvedEnding`、到期收敛、120 秒 sweep、启动扫描或既有 `retryDispatch`。
- 通知只是调度提示，不是执行事实；只有 Redis 中的 pending、租约、fence、claim 和幂等记录可以驱动执行。

## 2. 决策后立即可恢复

### 2.1 全局 due 先行，身份 due 补偿

系统启动扫描和 sweep 必须能从全局索引恢复完整 `tenantId/userId/runId`，因此全局 `ai:recovery:due` 是接收决策的必备恢复凭据，不能后置为可选优化。

在 `doSubmitDecision`、`submitAcceptedFrontendResult` 和取消/dismiss 接受决策前，先调用 `RunStore.markDecidedSuspendedRecoveryDue(conversationId, runId)` 注册或提前全局 due：

- 全局 `ai:recovery:due` 的 member 必须为 `RunKeyScope.indexMember(tenantId, userId, runId)`。
- 全局注册失败时，本次决策按现有 `AI_REDIS_UNAVAILABLE` 失败关闭，不得返回成功；不得引入容量上限或新的容量型 503。
- 进程在全局注册后、pending 写入前退出时，候选仍是未决状态，不得执行；pending 写入后、响应前退出时，由 decided/claim/fence/idem 保证重放恰好一次。
- 全局 score 取当前时间，已存在时只允许提前；member 缺失时按当前身份校验后补建；沿用现有 26h TTL，不引入其他 TTL 档位。

pending 原子写与回执成功后，再补偿身份 `ai:recovery:due:<tenant>:<user>`：

- 身份 member 仅为 `runId`，不得写入三字段 member。
- 身份补偿失败只记录 WARN，不改变已成功的 POST、回执或 decided 结果；系统扫描可先凭全局索引接管，再由后续补偿修复身份索引。
- 两个索引分别写入，禁止跨槽 Lua。

### 2.2 分离“禁止 defer”与“允许续跑”两个判据

**禁止 defer 判据**：run 快照为 SUSPENDED，且存在非 BACKEND 外部项，不论外部项仍为 PENDING 还是已经决策。

- 该判据用于阻止 `recoveryRun`、后续 SUSPENDED 快照索引写和滚动期旧写者把候选重新推迟到 `now+180s`。
- 它同时封闭“全局先行注册 → 未决扫描 defer → pending 写成功后进程退出”的竞态。
- 外部项包括 KIND_CONFIRM 与 KIND_FRONTEND，必须覆盖多卡片；普通 RUNNING 与没有非 BACKEND 外部项的候选保持原 180 秒逻辑。

**允许续跑判据**：run 快照为 SUSPENDED，且不存在状态为 PENDING 的非 BACKEND 外部项。

- 已决状态包括 APPROVED、REJECTED、FRONTEND_RESULT、FRONTEND_CANCELLED。
- 不能用“单张 FRONTEND 卡已有结果”代替整轮已决。
- leaseHeld、真实本地订阅者、取消、终态、未决外部项和读取失败的既有约束继续生效；未决时必须是 `PENDING_UNRESOLVED`，禁止执行工具。

两个判据不得合并：未决时只禁止 defer，不允许执行；全部已决后才允许恢复或收敛。

### 2.3 全局 due 缺失防护与身份索引补偿

全局 due 先行消除了“决策已接受但系统扫描无法定位身份”的盲区：

- 全局注册失败时决策不得被接受，因此不会产生已接受决策却只有进程内 pending、没有全局恢复凭据的孤儿。
- 全局注册后、pending 写入前进程退出时，扫描仍按禁止 defer 判据阻止候选被重新推迟，并按允许续跑判据阻止未决执行；pending 写入后退出则由 decided/claim/fence/idem 接管。
- 身份 due 补偿失败或 member 缺失时，系统先由全局索引恢复完整身份，再在启动恢复与运行期 sweep 中重读快照和 pending，按允许续跑判据补建或修复身份 member。
- 全局与身份写并发、快照写和 defer 并发时，禁止 defer 判据继续阻止 score 被重新推迟；身份补偿失败只 WARN，不掩盖异常。

不得通过 KEYS、无界 SCAN、臆造租户清单或新增持久索引解决身份发现问题。

## 3. 结果落库后主动通知持租者续跑

### 3.1 专用通知通道

新增独立 `ai:resume-notify:<tenant>:<user>:<runId>` Pub/Sub 频道，不复用 `ai:wake`。`ai:wake` 继续只负责 SSE 补帧。

- 在决策原子写与回执帧成功后发布，载荷只含 runId 或非空调度标记，不含正文、参数或结果。
- 发布失败、订阅缺失或通知丢失只 WARN，不影响已落库决策与 POST 成功。
- 复用现有 Redis Pub/Sub 容器、连接和有界执行器，不新增无界线程池或拓扑分支。

### 3.2 订阅必须绑定 `(runId, owner, epoch)`

新增 `ResumeNotifyListener`：

- `acquireFenced` 成功、恢复自抢、交棒接管和续租登记均必须保证订阅已建立；不得只依赖 `markDriving` 的同 owner/epoch 早退分支建立订阅。
- 同一 `(tenant,user,runId,owner,epoch)` 重入注册幂等。
- 新 epoch 建立后，旧 epoch 的迟到退订或回调不得移除或影响新 epoch。
- 交棒离开、LOST、主动释放、终态、删除和停机按 owner+epoch 精确退订；UNAVAILABLE 属于未知，不得按已丢租处理。
- 订阅建立失败只记录并进入其他恢复路径，不阻塞取租。

回调固定行为：

1. 按通知身份开启 `RunIdentityScope`。
2. 通过 Redis `verifyHeld` 等真值复核当前 owner/epoch/fence，旧代次直接失效。
3. 重读 run 快照和 pending，按统一已决判据确认。
4. 未执行本地 latch `signal` 时，调用 `triggerResume(runId, false, true)`；第二参必须为 `woke=false`，禁止写成 `triggerResume(runId, true, true)` 导致直接跳过。
5. 监听线程不得执行模型、长重建或长重试，只负责有界派发。

## 4. 覆盖租约 TTL 的有界重试

仅针对 `LEASE_HELD_ELSEWHERE`，将一次固定 35 秒改为现有单线程 `retryScheduler` 上的 6 次探测：1s、2s、4s、8s、16s、32s。

- 总窗口 63 秒，覆盖当前 30 秒租约 TTL 和必要余量；正常通知路径仍为秒级，崩溃/通知丢失时才进入该链。
- 每次只能经 `acquireFenced` 抢租，禁止删除他人租约或绕过 fence。
- 耗尽后不再自行 rearm，交由 recovery due、120 秒 sweep 和启动扫描兜底。
- 不阻塞调度线程，不 back-to-back 补跑，不增加共享 retryKey 或 Redis 计数。
- 既有 `retryDispatch` 的 15 次、2–30 秒和耗尽一次 `unresolvedEnding` 不变。

启动扫描遇到 `LEASE_HELD_ELSEWHERE` 或单飞让位时：

- 创建携带完整身份的异步、有界后续任务，不得在 `ScanFlight` 或单线程 `sweepExecutor` 内 sleep/等待。
- 每拍重读快照、pending 和租约，经既有恢复入口执行，不阻塞其他候选和到期收敛。

同时在 `ResumeService` 增加只读 `isResuming(runId)`，供 `ConfirmGate.isStillDriving` 复核本进程执行体，避免执行体已消失却仍持续续租。

## 5. 实施步骤

### 批次 A：统一已决判据与恢复补偿

1. 分离禁止 defer 与允许续跑判据，覆盖多卡片、PENDING 和全部已决状态，封闭先行注册后的未决扫描 defer 竞态。
2. 全局 due 先行注册，失败则决策失败关闭；pending 成功后补偿身份 due，身份失败只 WARN。
3. 由全局索引恢复完整身份并补偿身份 member，覆盖身份缺失、身份写失败和决策后退出。
4. 已决候选不做年龄等待或 defer，普通 RUNNING 保持 180 秒。
5. 补测试：双 member 格式、全局注册失败不接收决策、先行注册后未决扫描不得 defer、身份缺失/失败补偿、决策后退出、快照写并发、普通 RUNNING 不变。

### 批次 B：续跑通知

1. 新增专用通知总线与监听者，复用现有 Pub/Sub 基础设施。
2. 决策原子写和回执成功后发布，失败不影响 POST。
3. 按 owner+epoch 注册/退订，覆盖取租、交棒、丢租、释放、终态、删除和停机。
4. 回调复核 Redis owner/epoch/fence 后调用 `triggerResume(runId, false, true)`。
5. 补测试：非持租实例落库后持租者实际派发、发布失败不影响 POST、旧 epoch 拒绝、重入幂等、精确退订。

### 批次 C：覆盖 TTL 的重试与滚动接管

1. HELD_ELSEWHERE 改为 1/2/4/8/16/32 秒六次有界重试。
2. 启动扫描使用异步有界后续任务，不占用扫描单飞。
3. 增加 `isResuming` 只读判据，避免无执行体续租。
4. 保留 120 秒 sweep、启动扫描、到期收敛和 unresolvedEnding。
5. 补测试：通知全丢、holder 刚续租即死亡、耗尽前后接管、启动重试不占扫描、恰好一次。

## 6. 必须通过的验证

- 单元/集成：统一已决判据、双索引、通知订阅、短重试、defer、防重与收流。
- 真实 Redis 6391：非持租实例落库、持租者实际续跑、通知丢失、member 缺失、单侧失败、决策后退出、短链耗尽前后接管、并发同结果恰好一次。
- 多实例与滚动：holder 强杀、替换、迟到回调、通知丢失和回滚，不得永久孤儿、重复执行或终态复活。
- 原有 `ConfirmGateLeaseTest`、park、resume、recovery、timeout、frontend result 和 unresolved 测试不得回归。
- 真实 Cluster/多实例/滚动不可用时逐项标记 NOT_RUN，不得用 standalone 或单测冒充。

## 7. 滚动与回滚边界

- 保持相同 member、TTL、pending/snapshot 字段和持久 key，保证双向数据兼容。
- 混合滚动期旧 pod 仍执行旧 35 秒/180 秒逻辑，也可能暂时 defer 新 score；加速保证只适用于执行新代码的路径或旧实例全部退出后。
- 新实例通过决策、启动扫描和运行期补偿再次发现候选，不要求旧实例理解通知。
- 回滚验证必须覆盖旧写者 defer 后新代码仍能再次发现，不能宣称混合期已消除全部旧延迟。
