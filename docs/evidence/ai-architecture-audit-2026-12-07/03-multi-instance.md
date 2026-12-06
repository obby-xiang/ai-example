# AI 对话多实例审计（只读）

> **文档性质：静态审查证据，不是批准修改清单。文中后续方向仅为审查建议；未经用户明确命令不得修改，部分结论需再次确认。**

- 仓库：`ai-example`，HEAD `cebae613`（审查时工作区干净）。
- 范围：`backend/src/main/java/com/example/configmgr/ai/**` 的非测试代码；排除 `ai/kb/**`、模型配置/DB 配置、业务任务/作业/导出实现及前端。
- 方式：只读静态审查。未修改代码，未运行测试/服务/浏览器/CU/子 agent。行号均为上述 HEAD 的行号。
- 前提：按 10+ 应用实例、共享 Redis、非粘滞入口审查；不以"单实例能跑通"作为通过。

## 结论摘要

**F1-F5 全部确认：F1-F3 为 High，F4 为中高，F5 为条件性 Medium。** 其中 F1-F3 属于需要优先处理的多实例正确性缺口；F4 是发现面/销毁面的中高缺口；F5 仅在"快照不可读但租约仍被持有"的前置条件下成立。

> **说明：本报告中的"最小修复方向"均为审计建议，不是用户裁决，也不代表已批准的设计或施工方案。**

| 编号 | 严重度 | 缺口 | 影响 |
| --- | --- | --- | --- |
| F1 | High（高） | 非 owner 实例的全量快照写绕过租约/fence | 旧 `SUSPENDED` 快照覆盖新 `RUNNING/DONE`，丢消息/回合/终态，可能复活已结束轮次 |
| F2 | High（高） | fenced 写成功后仍回落 plain 重写；acquire 也不推进 fence | 双写、重复工具执行、终帧冲突；plain 重写可在新 fence 之后覆盖更新快照 |
| F3 | High（高） | 续跑/确认触发的新租约在长时间重建/压缩/排队期间没有续租 | 租约 TTL 到期后被另一实例接管，两个执行体同时驱动 |
| F4 | 中高 | 快照后的恢复索引/会话索引是 best-effort，崩溃或单次失败后无修复扫描 | 无后续成功写/用户动作时，自动扫描不会补发现；会话销毁在恢复型 `createIfAbsent`/索引丢失前置下可能漏掉活跃 run |
| F5 | 条件性 Medium | `RunLiveness.isDead` 在 `status == null` 时先判死，早于 `leaseHeld` | 快照缺失但租约仍被持有时，会话门被放行，可能出现同会话并发 |

---

## F1（High）：请求线程用 `RunStore.save` 全量写快照，绕过租约与 fence

### 证据

- `AiController.java:867-870`：`/confirm` 与 `/frontend-tool-result` 共用的 `applyWorkspaceContext` 读取快照、合并页面事实后直接 `this.runStore.save(snapshot)`。调用点在 `AiController.java:1016`（confirm）与 `:1120`（frontend-tool-result），由处理 HTTP 请求的任意实例执行。
- `ConfirmGate.java:1948-1953`：导出草案写失败的回退路径同样从 `this.store.get(runId)` 取快照、改 context 后 `this.store.save(snapshot)`；该路径也在决策提交（请求线程）上。
- `RunStore.java:1654-1702`：`isPersistInScope` 先看 `runLeaseAuthority`，但只有 `LOST/UNAVAILABLE` 才拒绝；`authority == NEVER_HELD` 时继续。
- `LeaseService.java:1005-1024`：`authority` 对"本进程无墓碑、无 held 视图、设施健康"直接返回 `NEVER_HELD`；它不知道 Redis 里租约属于哪个实例。
- `RunStore.java:3467-3488`：`isWritePermitted` 在 `heldEpoch <= 0` 时直接返回 true；`persistInScope` 因此走普通写分支（`RunStore.java:1678-1702`）。
- `RunStore.java:538-558`：普通写脚本 `TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT` 只守 `CANCELLED`，没有 fence、owner 或 `updatedAt` 的 CAS。

### 交错时序

1. 轮 R 处于 `SUSPENDED`，快照内容为 `C0`；确认卡尚为 `PENDING`。请求实例 B 处理 `/confirm`，在 `applyWorkspaceContext` 读到 R 的 `C0`（状态 `SUSPENDED`）。
2. 驱动实例 A（或同一轮的续跑实例）先完成决策/续跑，写入 `RUNNING`/`DONE` 与新的 `messageJson`、`round`、`inFlightToolCalls`，并把 fence 推进到 epoch N。
3. B 合并请求里的页面事实到它手上的 `C0`，随后 `runStore.save(C0')`。B 从未持有该 run 的租约，`heldEpoch=0`，`authority=NEVER_HELD`，写门放行，普通 `SET` 覆盖 R 的快照为旧 `SUSPENDED`。
4. `afterSnapshotWrite` 还会按旧 `SUSPENDED` 重新写 `session:current` 与恢复/列表索引，使已被 A 收尾的轮次重新出现在"可恢复"面。

即使 B 的写先于 A，A 基于旧快照重建后也可能被 B 的迟到覆盖；`RunStore.save` 没有版本/`updatedAt` CAS，两个写者都能"成功"。

### 影响

- 丢 `messageJson`、`round`、`inFlightToolCalls`，或把 `DONE/FAILED` 回滚为 `SUSPENDED`；后续扫描/续跑可能重复驱动或重复工具调用。
- `target`/台账仍在 Redis，而快照回退会让续跑读到的条目与台账不一致，出现"已执行但快照待决"。
- 同一身份的另一实例可在完全无租约的情况下写任意该 run 的快照；这是"别的东西也能改 owner 的状态"。

### 最小修复方向

- 请求侧不要全量 `save`：为 context 写做同槽 Lua/CAS，只在 `status=SUSPENDED` 且 `updatedAt`/`runEpoch` 仍等于读取值时更新 `context` 字段，否则放弃并让续跑读新值；或把页面事实写到独立的"待合并"键，由持有租约的续跑在重建时合并。
- 至少让 `RunStore.save` 的 `NEVER_HELD` 分支先查 Redis 租约是否存在；存在即拒绝 plain 写（这会把 F1 变成显式拒绝，但仍需 CAS 解决"同一 owner 的并发旧快照"）。

---

## F2（High）：fenced 写成功后仍回落 plain 重写；acquire 也不推进 fence

### 证据

- `RunStore.java:1678-1702`：`isPersistInScope` 的分支是
  `if (epoch > 0L && !persistFenced(...)) return false; else { ... plain 写 ... }`。
  **当 `persistFenced` 返回 true（fenced 写成功）时，整个条件为 false，代码进入 `else`，随即用普通写脚本把同一份快照再写一次**；`warnIfFenceIsAhead` 只记日志，不阻止写。这个 plain 重写没有 fence 检查。
- `RunStore.java:538-558`：普通写脚本只守 `CANCELLED`，没有 fence / owner / `updatedAt` 的 CAS。
- `LeaseService.java:166-190`：`ACQUIRE_SCRIPT` 在无有效租约时 `INCR` 取新 epoch、`SET` 租约，但**没有**把 `KEYS[3]`（`ai:fence:run:*`）抬到新 epoch；脚本只在取号时用 fence 做下界。
- `RunStore.java:3467-3488`：写门判据是 `fence <= 本进程 heldEpoch`；旧 owner 的 held 视图还在时（续租尚未失败）仍是 `HELD`，fence 仍是旧值（例如 5），旧 epoch 5 通过。
- `RunStore.java:666-673`：`CLAIM_EXECUTION` 脚本同样只在 `fence > epoch` 时拒绝；新 owner 尚未写快照时 fence 无法拦住旧 owner 的工具认领。
- `RunStore.java:568-573`：持租的终态/普通快照写也只在 `fence > epoch` 时拒绝。
- `LeaseService.java:676-680`：同 owner 的进程内视图短路直接返回已有 `Lease`，不复查 Redis（这是为热路径保留的缓存，但使旧视图在 TTL 过期后仍能作为 `heldEpoch` 来源）。

### 交错时序（先看 plain 重写，不依赖 acquire）

1. A 以 epoch 5 调 `save`：`persistFenced` 在 t1 成功，写入 S_A 并把 fence 推到 5。
2. 同一个 `isPersistInScope` 调用在 t2 进入 `else`，执行 plain 写脚本；此时它写的是同一份 S_A，本身没有 fence 检查。
3. 若 B 在 t1/t2 之间取得 epoch 6 并写入 S_B（fence=6），A 的 plain 重写仍可能在 t3 后落地，用 S_A 覆盖 S_B。窗口不再受"B 首次推 fence"限制，plain 重写可以在新 fence 之后覆盖更新快照。
4. 即使没有 B，plain 重写也是每次 fenced 成功后的第二笔无 fence 写；任何并发写者都可能被它用旧 S_A 覆盖。

### 交错时序（acquire 不推进 fence 的旧 owner 窗口）

1. A 持有 run 租约 epoch 5，续租线程被长 GC/网络停顿卡住；租约 TTL（默认 30s）到期。
2. B 调 `acquireFenced`：脚本读到无有效租约，`INCR` 得到 6，写 `<6|B>`；fence 仍为 5（B 尚未写快照）。
3. A 的续租拍尚未醒/尚未标记 `LOST`，A 的 `held` 视图仍为 epoch 5。A 写快照、追加台账或 `tryClaimExecution`：
   - 写门见 `fence=5 <= epoch=5`，放行；
   - claim 脚本见 `epoch=5, fence=5`，放行。
4. B 随后以 epoch 6 写快照/认领，fence 推到 6。A 的写入在 B 之前落下，可能已经写了一个终态、工具结果或一条 claim；B 基于自己的读继续驱动。

### 影响

- **plain 重写是独立于 acquire 的结构性缺口**：即便 acquire 把 fence 抬到新 epoch，fenced 成功后的 else 仍会再 plain 写一次；只改 acquire 不能关闭该窗口。必须先消除 fenced 成功后的 plain 分支。
- 旧 owner 在"租约已被 B 拿走"后仍可产生副作用（工具执行、台账、帧、终态），B 也会驱动；这正是 fencing 想消灭的双写窗口。
- 若 A 写 `DONE` 而 B 基于旧 `SUSPENDED` 写 `RUNNING`，终态被回滚；帧侧还可能产生终帧冲突（`TERMINAL_CONFLICT`）或心跳/业务帧交错。
- plain 重写还在每次正常 fenced 写后多写一次，放大"旧快照覆盖新快照"的概率；窗口上限不能只用"B 首次 fence 写"与"A 续租失败"的较小者描述。

### 最小修复方向（建议，非裁决）

- **先消除 plain 重写**：把 `isPersistInScope` 改成 `if (epoch > 0L) { if (!persistFenced(...)) return false; } else { ... plain ... }`，让 fenced 成功路径不再进入 plain 写；这是 F2 的前置修复，不能仅靠 acquire fence。
- 再在**已排除旧驱动存活**后，让 `ACQUIRE_SCRIPT` 在 `created=1` 时把 `KEYS[3]` 抬到新 epoch（同一条 Lua 内完成），使旧 owner 的下一次写/认领立即被 fence 拒绝。
- 由于"acquire 后发现旧驱动还活着再还租"会把旧驱动围栏在外，必须先做现有 `takeoverPreCheck`/存活判据，或引入"先校验存活、后原子 fence 接管"的两段式；不能只改 acquire 一行而不处理该分支。

---

## F3（High）：续跑/确认触发的新租约在长重建、压缩或排队期间没有续租

### 证据

- `ResumeService.java:950`：`resumeWithReason` 先 `store.acquireRunLease(runId)` 拿到新租约（`fresh=created`）。
- `ResumeService.java:970`：接着执行 `resumeInternal`；其内部在 `:1223-1228` 依次重建历史、重建工具、可能执行 `compactResumeHistory`（上下文压缩/摘要可耗时数十秒），最后 `:1230` 才 `completeResumeHandoff`。
- `ResumeService.java:996-998`：只有 `resumeInternal` 返回后，`handleFreshLease` 才对 `ACCEPTED` 调 `leases.markDriving(...)` 开始续租；在此之前没有任何续租任务。
- `ConfirmGate.java:2700-2714`：`triggerResume` 自己 `acquireFenced` 后把任务交给 `resumeTriggerExecutor`；`:3053-3057` 也是在 `ResumeService.resume` 返回后才 `markDrivingGuarded`。排队 + 重建期间同样无人续租。
- 租约 TTL 默认 `app.ai.lease.ttl`（30s）；`compactResumeHistory` 的摘要窗口可超过该值（压缩路径本身按模型调用耗时计）。

### 交错时序

1. A 在 t0 为挂起轮 R 取得新租约 epoch 6，进入 `resumeInternal`；此时没有续租任务。
2. t0+30s lease 过期。B 的启动扫描/确认触发在 t0+31s `acquireFenced` 得到 epoch 7，开始自己的 `resumeInternal`。
3. A 在 t0+35s 完成重建/压缩，`handleFreshLease` 尝试 `markDriving`（第一拍可能立即失败并留下 LOST），但 `state.handedOff=true` 已经把驱动任务提交到 `suspendExecutor`；`driveResumedTask` 仍会调用 `chatService.driveResumed`。
4. B 也在驱动；A 的模型调用/帧/工具在租约失效后才会被写门逐步拦住，但模型调用本身可能已经发出，出现重复生成、重复工具尝试或两条终帧竞争。

### 影响

- 在"准备阶段"没有 fencing 写，租约过期不会被 A 自身发现；双驱动的窗口是完整的 TTL 过期到 `markDriving` 失败之间的时间。
- 同理，`ConfirmGate` 触发池排队时间也未被租约续租覆盖；触发池饱和/排队时租约可能已经无主。

### 最小修复方向

- 取得 fresh 租约后**立即** `markDriving`，存活判据用"本次 resume 尚未结束"（例如在 `resumeInternal` 之前登记 `resuming`/一个本调用内的 active 标记），不要等到 `ACCEPTED`。
- `ConfirmGate` 在 `dispatchResume` 之前对 fresh 租约起续租；续租存活判据覆盖"排队 + 重建 + 已交棒"。
- 在 `completeResumeHandoff` 提交驱动前再 `verifyHeld(lease)` 一次；失败则不再提交，避免"准备期间已换主"的驱动任务进入池。

---

## F4（中高）：恢复/会话索引是快照后的 best-effort 写，失败或崩溃后没有修复扫描

### 证据

- `RunStore.java:1747-1768`：快照 Lua 写成功后，`afterSnapshotWrite` 才调用 `registerSessionRunIndexBestEffort` 与 `addRunIndexBestEffort`。
- `RunStore.java:1900-1912`：`registerSessionRunIndexBestEffort` 失败只 WARN，"later writes self-heal"；没有重试队列。
- `RunStore.java:1915-1938`：`addRunIndexBestEffort` 失败也同样只 WARN；`ai:recovery:due` 的 ZADD 在其中。
- `RunStore.java:217-226`：`ZSET_MEMBER_PEXPIRE_SCRIPT` 只有在 `ZSCORE` 已存在时才 `PEXPIRE`，不存在就返回 0；**不会 ZADD 补成员**。
- `RunStore.java:5682-5698`：`touchActiveRun` 的 `renewActiveRunIndexes` 只调用上述 member-PEXPIRE；`RunStore.java:5715-5726` 的读侧 touch 因此不会补建恢复/列表索引。
- `RunStore.java:960-976`：`SESSION_RUNS_RENEW_SCRIPT` 仅 `SISMEMBER` 后 `PEXPIRE`，成员缺失返回 0；`RunStore.java:2600-2610` 的 `renewSessionRunsIndex` 不会 SADD。读侧 touch 也不会补会话→run 索引。
- `RunStore.java:3683-3705`：启动/运行期恢复只读 `ai:recovery:due`（`recoveryDueRecords`）；`ResumeService.java:563-570` 的 `discoverRecoveryRuns` 也只遍历该索引。
- `AiSessionPurgeService.java:622-650`：会话销毁的 run 枚举同样只从 `sessionRunIds`（会话→run 索引）开始，加上 gate/current run；没有按 run 键或全局列表反查。
- 会话销毁守卫的消费面只有 `RedisChatMemoryRepository.java:503/575/735`、`ConversationTranscriptStore.java:354/393/504`、`SessionActivityRenewal.java:309`；`RunStore`（快照/context/帧/台账）不在守卫面内。

### 交错时序（恢复）

1. 首轮/恢复创建 R 的快照 Lua 成功；随后 `addRunIndexBestEffort` 因 Redis 抖动失败（或进程在两步之间被杀）。
2. R 进入 `SUSPENDED`，该次 `save` 是低频状态写，本身也会再尝试 `addRunIndexBestEffort`；若这次仍失败/进程已死，之后没有周期性 save（挂起轮不产生快照写），"later writes self-heal" 不会发生。
3. 新实例启动扫描只读 `ai:recovery:due`，看不到 R。**若没有后续成功写或用户显式动作**（重挂、决策、显式 resume、按 runId 查询等），自动扫描不会补发现；这不等于"所有入口都不可见"——`ai:runs` 列表索引、会话索引或已知 runId 的用户动作仍可能触达该轮。读侧 `touchActiveRun` 只续已有 member，不会补缺失索引（见上）。

### 交错时序（会话销毁）

1. 会话→run 索引缺失；R 仍活跃。该缺口有明确前置：**恢复型 `createIfAbsent` 或索引键丢失/淘汰**。首轮 `create` 在快照前 `registerSessionRun` 失败会中止（不会出现缺索引），但 `createIfAbsent` 恢复路径只在快照后 best-effort 写会话索引（`RunStore.java:1576-1580`），失败即成该形态。
2. 用户销毁会话：`enumerateCandidates` 只拿到其他已登记 run（或 gate/current），没有 R；`deleteAllTargets` 删除会话记忆/transcript/索引，不把 R 作为 active 延后。
3. R 的驱动线程继续；`RunStore.save` 的 `afterSnapshotWrite` 重新写 `session:current` 与会话→run 索引，`RunStore`/context 写没有 purge guard，销毁后会话部分状态被重新创建；memory/transcript 写被 guard 拒绝，但"会话已销毁"不再成立，后续用户请求可能读到残留 run/上下文。

### 影响

- 恢复发现面丢一条后，**在没有后续成功写或用户动作时，自动扫描不会补发现**；这不是"所有入口都不可见"，也不是"晚一拍"——列表索引、会话索引或已知 runId 的用户动作仍可能触达，但自动恢复不会自行修复。
- 会话销毁的"完整销毁"承诺在活跃 run 未被枚举时不成立；该缺口以恢复型 `createIfAbsent` 或索引键丢失/淘汰为前置，不是所有首轮 run 都会出现；R 的后续写可重建索引/当前轮，形成残留。

### 最小修复方向

- 将索引写纳入快照写的前置/同槽原子步骤：至少在写快照前先写 `ai:recovery:due`（失败则不写快照），或同槽记录"索引待补"标记并由可枚举的扫描器补偿；不能保持"快照成功、索引尽力"。
- 提供一个从 `ai:runs`/session 索引/session-run 键反向修复 `ai:recovery:due` 的有界对账器；`reconcileRecoveryIndexThrottled` 目前只 prune，不补写。
- 会话销毁必须按 session 的 run 键/run 索引反查，不只依赖可能缺失的 session→run 索引；并在删除后复核 run/context/帧键，`RunStore` 写口需消费 purge guard 或拒绝在销毁中的写。

---

## F5（条件性 Medium）：`RunLiveness.isDead` 先看 `status == null`，后看 `leaseHeld`

### 证据

- `RunLiveness.java:42-56`：`status == null` 立即返回 `true`；`leaseHeld || liveInProcess` 的判断在其后。也就是说，只要快照读不到，租约仍被持有的"有人负责"证据被忽略。
- `AiController.java:1692-1718`：`isDeadRound` 先读快照、再读 `isHeldStrict`，把 `leaseHeld` 传给 `RunLiveness.isDead`。
- `AiController.java:522-528`：`isDeadRound` 为真时 `sessionGate.releaseDeadHeld(sessionId, busy.runId())`，随后允许新 run 取得同一会话门。

### 交错时序

1. run R 的驱动仍存活并持有 run 租约，但快照键因 Redis 淘汰/误删/部分销毁流程暂时不可读（`get` 返回 null，而非抛错）。
2. 用户对同一 session 发起新请求；会话门仍指向 R，`isDeadRound` 读到 `status=null`，在检查 `leaseHeld=true` 之前返回 dead。
3. `releaseDeadHeld` 放行新 run；R 的驱动继续持有租约并可能继续写/收尾。两个 run 在同一会话并发。

### 影响

- 同会话并发两个 run，破坏会话门串行化；若 R 仍在写快照/帧，会与新 run 竞争。
- 该路径需要"快照缺失但租约仍在"的前置条件；正常 TTL 下快照（24h）长于租约（30s），但 Redis 淘汰、运维删除、`deleteRun` 后释放租约失败都可能制造该条件。

### 最小修复方向

- 在 `RunLiveness.isDead` 中先判 `leaseHeld`：租约仍被持有时一律视为"有人负责"（至少返回 not-dead/unknown），不要让 `status == null` 短路。
- 若确实要处理"快照已删但租约未释放"的残留，应由租约 TTL/显式释放收敛，而不是在会话门判死时乐观放行。

---

## 各审查域核对（含未发现问题的依据）

| 域 | 结论 | 依据/说明 |
| --- | --- | --- |
| AI 会话/run 唯一驱动 | 基本成立，受 F1/F2/F3 影响 | `SessionGate` 以 Redis 单键 Lua 取门/续期/释放（`SessionGate.java:158-230`），同 run 接管用 token；`ResumeService.resuming`（`ResumeService.java:319`）仅进程内，跨实例由 run 租约 + `verifyHeld`（`:1236-1249`）把关。F3 的准备期无续租是缺口。 |
| 租约/epoch/fence | 结构成立，F2 是窗口 | 三键同槽 `ACQUIRE_SCRIPT`（`LeaseService.java:166-190`）、`FENCED_SET`、`CLAIM_EXECUTION`、`RunStore.isWritePermitted` 同源；缺陷是 fenced 成功仍进入 plain 重写，且 acquire 不推进 fence。 |
| 锁续期 | 首轮成立，续跑准备期不成立（F3） | 首轮 `takeDriveOwnership` 取得租约后立即 `markDriving`（`ResilientChatService.java:996-1015`）；续跑在 `resumeInternal` 返回后才 `markDriving`（`ResumeService.java:996`）。 |
| pending 认领 | 原子认领成立 | `CLAIM_EXECUTION_SCRIPT`（`RunStore.java:666-697`）同槽校验 cancel/fence/status/claim，认领胜者唯一；F2 的旧 owner 仍可能通过 fence 窗口。 |
| 确认/取消恰好一次 | 决策/结算面成立 | `ConfirmGate.doSubmitDecision` 以 `tryApplyDecision` 的 `ai:decided` HSETNX 为唯一写者（`ConfirmGate.java:1880-1935`）；`SettlementObservationStore` 用 Redis HSETNX 仲裁 `tool_call_end`（`SettlementObservationStore.java` 的 `OBSERVE_SCRIPT`）；`CancellationRegistry` Redis 旗标为权威（`CancellationRegistry.java:30-60`）。F1/F2 可让状态被旧写覆盖，但不是确认门自身的重复决策。 |
| 恢复扫描 | 单飞/租约成立，发现索引有 F4 | `StartupResumeRunner` 用 `ai:lock:resume-scan` 租约 + 进程内 `ReentrantLock`（`StartupResumeRunner.java:219,1090-1130`），发现源 `listRunsForRecovery` 只读 due 索引（`ResumeService.java:563-570`）。 |
| 死轮接管 | 判活三条件大体成立，F5 是条件性缺陷 | `RunLiveness.java` 租约/订阅/业务活动；`StartupResumeRunner.isDeadWithoutDriver` 对租约读异常 fail-closed（`:1490-1525`）。 |
| 会话销毁 | 守卫/pending 设计成立，F4 是发现面缺口 | `SessionPurgeGuard` 用 Redis 锚点 + pending，写口 fail-closed；`AiSessionPurgeService` 先枚举/装守卫/H2/取消/删除。缺的是未枚举 run 的发现与销毁后写回复核。 |
| SSE 跨实例重挂 | 成立 | 连接层无状态：`RunRegistry` 本进程 emitter 仅承载连接；帧在 `RedisFrameStore` 归档，`events` 任意实例 `replayAndAttach`；`FrameWakeListener` Pub/Sub 只是加速，`SseChatEmitter.reconcileArchiveIfDue` 用归档对账补丢失唤醒（`SseChatEmitter.java:1000-1015`）。 |
| 帧序/台账 | 生产路径成立 | 生产出帧走 `RedisFrameStore.appendAndAllocateSeq` 的原子 Lua（`RedisFrameStore.java:930-1045`，KEYS 七键同槽，INCR+XADD+终局门+fence）；`nextSeq` 的进程内 fallback 只服务 `FrameStore.default` 非生产路径。台账 `IDEM_PUSH_SCRIPT`/`COMPLETE_EXECUTION_WITH_LEDGER_SCRIPT` 与 fence 同源（`RunStore.java:4510-4620`）。F2 的旧 owner 仍可在 fence 未推进时写。 |
| 前端提交幂等 | 成立 | `ClientRequestRegistry` 用会话 HASH 的 `RUN/DONE/CANCELLED` 状态机，claim/cancel 单键 Lua（`ClientRequestRegistry.java:1-120`）；重复 `clientRequestId` 返回 409，取消墓碑先于 run 创建收敛。 |
| 会话门 | 成立 | `SessionGate` 取门/接管/续期/释放全部单键 Lua（`SessionGate.java:158-230`），按 token 精确释放；本地 `inProcess` 只是同实例快路径，Redis 失败抛 `AiStateUnavailableException`，不以本地锁冒充跨实例。 |

## 合理本地缓存 / 非违规项（明确不列为缺陷）

以下均在代码中表现为"加速/观测/单进程等待"，不承担跨实例最终事实源；没有把它们误列为违规：

- `RunRegistry.emitters`（`RunRegistry.java:57`）：本进程 SSE 连接与写出器；跨实例回放依赖 `FrameStore`。
- `ConfirmGate.latches` / `armedKeys` / `suspensionStartedAtMs`（`ConfirmGate.java:212-225`）：本地唤醒与指标；决策状态在 `ai:decided`/pending。
- `SettlementObservationStore.observed`（`SettlementObservationStore.java:104`）：仅 `redis == null` 的轻装配退化面；生产走 Redis HSETNX。
- `SessionGate.inProcess`（`SessionGate.java:225`）：同实例快路径，取门仍执行 Redis 脚本；本地占用不会让跨实例互斥失效。
- `StartupResumeRunner.scanCursors`（`StartupResumeRunner.java:246`）：扫描轮转公平性，不是候选事实源；候选来自 Redis due 索引。
- `ResilientChatService.compactionLevels`（`ResilientChatService.java:6872`）：同一进程内 ResumeService→驱动侧的压缩级别交接；不参与所有权/执行判定。
- `ToolActivityBeacon`（`ToolActivityBeacon.java:51-107`）：本进程工具活动/看门狗/观测；跨实例死轮判据另取 Redis 租约与业务活动锚点。
- `RunStore.runIndexRepairAtMs`（`RunStore.java:483`）：仅节流索引补写，不是索引真值；索引本身在 Redis。
- `ConfirmGate.dispatchRetries`（`ConfirmGate.java:292`）与 `CancelledRunFinalizer.attempts`（`CancelledRunFinalizer.java:120`）：进程内有界重试预算；重试不获得执行权，实际驱动仍受租约/认领/会话门限制。
- `RedisFrameStore.runStates`（`RedisFrameStore.java:614`）：帧容量/降级号/告警节流的进程内簿记；生产帧号/归档由 Lua 在 Redis 内完成。
- `FrameWakeBus`/`FrameWakeListener` 的本地订阅与发布状态：Pub/Sub 只是加速，`reconcileArchiveIfDue` 以归档对账兜底。

## 未验证 / 证据边界

- 本报告是静态审查，未运行任何测试、服务或真实 Redis Cluster 故障注入；F1/F2/F3/F4/F5 的时序是代码可达的交错，不是已复现的运行时故障。
- F1 需要"请求落在非 owner 实例"；F2 的 plain 重写分支是确定的结构问题（每次 fenced 成功都会走 else），其覆盖后果需要并发写者；F3 需要压缩/重建/触发池排队超过 lease TTL；F4 需要快照写成功但索引写失败或进程在该窗口退出；F5 需要快照不可读但租约仍持。概率/触发条件如上，未做真实故障注入。
- 未审 `ai/kb/**`、模型配置/DB 连接、导出/导入业务执行、前端；这些不在本次范围。
- 以上修复方向均为审计建议，不是用户裁决；本报告不构成已批准的设计或施工方案。

---

## K3 复核记录

- 复核：K3 agent-1489，2026-12-07。
- 结论：**F1-F5 全部确认**；F1-F3 为 High，F4 为中高，F5 为条件性 Medium。
- 按复核意见已更正：
  - F2 补充 `RunStore.isPersistInScope` 在 fenced 写成功后仍进入 `else` 执行 plain 重写的结构问题；明确窗口不止"新 owner 首次推 fence"，并写明应先消除 plain 重写、再讨论 acquire fence。
  - F4 将"永久丢恢复"改为"无后续成功写/用户动作时，自动扫描不会补发现"，不再表述为所有入口不可见；补充 `touchActiveRun` 因续期脚本缺成员返回 0 而不补索引；会话销毁缺口明确以恢复型 `createIfAbsent`/索引丢失为前置。
  - F5 严重度统一为条件性 Medium。
  - 修复方向全文标注为建议，不是用户裁决。
- 本轮仅更正报告，未修改代码/测试/配置，未运行测试或服务。
