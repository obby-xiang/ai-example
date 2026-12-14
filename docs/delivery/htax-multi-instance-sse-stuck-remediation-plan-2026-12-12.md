# htax 多实例 SSE 卡顿整改方案（2026-12-12，最终七项修复）

> **文档性质**：方案定稿，不是施工记录，也不是验收证据。本仓基线 `HEAD = 67bba627`；当前仓只改本文档，未改任何生产代码、未运行测试、未提交。
> **适用范围**：htax 环境的 `SseChatEmitter` / `ResilientChatService` / `ResumeService` / `ConfirmGate`（同名类、同名方法）。
> **定位口径**：htax 源码根目录：`<HTAX_REPO>`（由施工人员在本机替换为实际路径），下文 htax 文件均以该根下的同名类/方法定位；主仓对应文件与行号**只作阅读参考**，htax 实际行号以对方源码为准。
> **结论口径**：本方案是"原五项帧投递修复 + 第六项跨实例续跑通知与快速接管 + 第七项部署滚动孤儿恢复"的定稿；原十个必验场景、租约 8 个单点测试、replay 缓冲 6 个单点测试继续有效，第六、七项分别按第 11、12 节验收。第七项是独立追加项，不替代原五项或第六项；第 8 节矩阵第 28 行与第 12.5/12.6 节共同构成总发布门禁。不承诺系统绝对不出错，已知事实边界见第 10.3 节。

---

## 1. 目标

原五项在不改协议、不改 Redis 键、不引入新线程/配置/退避框架、不新增状态机的前提下，消除五类"连接还在、业务帧不来"或"驱动已死、租约仍续"的状态缺陷：

1. **唤醒订阅首订失败后无周期重试**：非驱动实例的 attach 连接永久退化为 30s 对账批补。
2. **`drivingHere` 只置位不复位**：曾驱动过该 run 的实例，在真实驱动退出后仍抑制 5s 本地保活与 30s 对账。
3. **租约续租缺少"本进程仍有续跑执行体"判据**：派发后进入续租的实例即使续跑执行体已退出，仍按快照非终态与 epoch 继续续租，形成"无 `resuming` 的死驱动仍续租"。
4. **订阅静默丢失**：Redis 频道订阅在容器内部失效（`isRegistered` 仍为 true、桶状态仍为 `SUBSCRIBED`），但本实例不再收到 wake，业务帧只能等 30s 对账批量补；必须用"有订阅者 + 未读帧 + 10s 无 wake"识别并强制重订。
5. **replay 期间实时业务帧无缓冲**：`replayActive=true` 时业务帧只 `kickDrain` 不入队，回放已读到底后到达的实时帧既不在回放页也不在队列，静默丢帧；必须给每个订阅增加 replay 专用有界缓冲，回放结束后按 seq 升序、`wakeFloor` 去重补发后再恢复直投。

目标状态：跨实例业务帧回到唤醒实时投递；曾经驱动的实例在驱动退出后恢复保活与对账；续租只在"快照非终态 + epoch 匹配 + 本进程确实仍有该 run 的续跑执行体"三者同时成立时继续；静默丢失只在“曾真实收到 wake + 非 SUSPENDED + 有未读帧 + 10s 无 wake + 60s 间隔”时强制重订，首订失败走有界退避、A 发布失败走 A 侧有界重试，重订期间 5s 对账兜底，真实 wake 恢复后回到 30s；replay 期间业务帧进入订阅私有有界缓冲，心跳继续直入队列，回放结束后按 seq 升序 + `wakeFloor` 去重补发并恢复直投，溢出显式摘除；30s 对账与 30s TTL 继续作为既有兜底而非主路径。

---

## 2. 证据与根因边界

### 2.1 已由接口/Redis 证据确认

1. 归档、回放与 seq 续号正常：`lastSeq` 重挂后区间连续、无洞无重；`archive-from/to` 未被裁剪。
2. 业务帧退化为约 30s 的批量到达，与源码常量 `ARCHIVE_RECONCILE_INTERVAL_MILLIS = 30_000` 吻合。
3. 5s heartbeat 持续，说明该连接所在写出器处于"非驱动方保活"路径。

### 2.2 源码层面的事实（htax 需按同名方法复核）

1. `wakeRegistered` 在登记失败时被回退为 `false`，但 5s attach 节拍**不重试**；只有新的 attach/replay 调用 `ensureWakeSubscribed()` 才会再试。
2. `drivingHere` 全类只有 `set(true)`（`beginDrive()`），无 `set(false)`；真实驱动退出后仍为 `true`。
3. `isAttachKeepaliveNeeded()` 以 `!drivingHere` 为前提，`attachKeepaliveBeat()` 同时承担 5s 本地心跳与 30s 对账触发 —— 因此曾驱动实例上两条兜底同时被抑制。
4. `ConfirmGate.markDrivingForDispatch` 的续租条件为 `dispatchInFlight || hasActiveLatch || isStillDriving`；其中 `isStillDriving` 只检查"快照非终态"与"heldRunEpoch 等于租约 epoch"，**不检查本进程是否仍有该 run 的续跑执行体**，因此执行体退出后仍可能继续续租。
5. `ResumeService.resuming` 是本进程续跑执行体的既有登记表（键为身份 + runId，`resumeInternal` 准入时 `putIfAbsent`，交棒后保留，`driveResumedTask` 的 `cleanupAfterDrive` 清理，`finishResume` 只在未交棒时清理），具备做"本进程仍有执行体"判据的现成数据源。
6. `FrameWakeListener.isRegistered` 的 `SUBSCRIBED` 分支只看桶状态，不看句柄是否仍有效；`FrameWakeBus.Subscription` 静默失效后桶仍为 `SUBSCRIBED`，`wakeRegistered=true` 阻止任何重订。`lastSeqIfKnown()` 可能返回 `null`，未知/读失败不得当作丢失。
7. `RedisFrameWakeBus.publishNow` 失败当前只 WARN 丢弃，没有同一合流波次内的有界重试；A 侧发布失败会让 B 长期收不到 wake。
8. `ensureWakeSubscribed` 首订失败当前没有退避，5s 节拍会每拍重试；需改为 5/10/20/40/60s 有界退避，且首订失败永不进入 force。
9. `Subscription.queue` 是单条 FIFO；`replayActive=true` 时 `fanOutToSubscribers`/`processWakePage`/`deliverReconciledPage` 对业务帧只 `kickDrain` 不入队（心跳例外），回放读到底后到达的实时帧既不在回放页也不在队列，形成静默丢帧；直接追加到现有 `queue` 会破坏 seq 顺序。

### 2.3 明确不在本方案范围

现有证据不指向回放分页、seq 与归档裁剪、身份体系、终态合成、全局 reconcile 周期或 latch 语义；这些一律不改（理由见第 10 节）。第五项只关闭“replay 期间实时帧不入队”这一条路径，不改 `replayPending`/`replayMorePages`/`replayCursor` 分页语义、不改回放内容与页边界。原五项不引入跨实例 pending 通知、不改变 30s TTL、不增加第二次 35s 重试、不清理 latch、不改 `PENDING_UNRESOLVED`；第六项则根据新证据单独引入 resume-notify、10s TTL 和有界接管，详见第 11 节，不得套回原五项禁令。全方案不使用 `PUBSUB NUMSUB`、不读 `RedisMessageListenerContainer` 内部订阅状态、不新增健康探针或拓扑分支。

---

## 3. 修改点 1：首订失败的有界退避

- **文件与方法**：htax `<HTAX_REPO>\…\SseChatEmitter.java` 的 `attachKeepaliveBeat()` / `ensureWakeSubscribed()`。
- **位置**：`attachKeepaliveBeat()` 内，`flushWakeSyncIfUnlocked()` 之后、`reconcileArchiveIfDue()` 之前，`emitLock` 外。
- **新增字段**：`AtomicInteger wakeSubscribeFailures`、`AtomicLong nextWakeSubscribeRetryAtMs`。
- **必改代码**：

```text
if (!wakeRegistered.get() && now() >= nextWakeSubscribeRetryAtMs.get()) {
  try { ensureWakeSubscribed(); }
  catch (RuntimeException e) {
    wakeRegistered.set(false);
    failures = wakeSubscribeFailures.incrementAndGet();
    nextWakeSubscribeRetryAtMs.set(now() + min(5000 << min(failures-1, 4), 60000));
    // 稳定 key sse-wake-retry；runId + 异常对象最后参数
    warnSampled("sse-wake-retry", runId, e);
  }
}
reconcileArchiveIfDue();   // 异常后仍执行，节拍不得终止
```

- `ensureWakeSubscribed` 成功：`wakeSubscribeFailures=0`、`nextWakeSubscribeRetryAtMs=0`；**不得更新 `lastWakeReceivedAtMs`**。
- 失败/异常/身份不可确认：`failures++`；`next = now + min(5s << min(failures-1,4), 60s)`；`wakeRegistered=false`。序列固定 5/10/20/40/60s 封顶，不新增线程/配置/退避框架。
- 首订失败**只**走 `ensureWakeSubscribed` 与 reconcile，不得调用 `resubscribe`、不得进入 force。
- 显式 attach/replay 直接调用 `ensureWakeSubscribed` 时不受 `nextWakeSubscribeRetryAtMs` 限制；退避只约束 5s 节拍重试。
- **测试**：第 7.1A 场景 8、第 8 节指标 2。

---

## 4. 修改点 2：驱动令牌与 `drivingHere` 复位

- **文件与方法**：htax `<HTAX_REPO>\…\SseChatEmitter.java` 的 `beginDrive()` / 新增 `endDrive(long)`；htax `…\ResilientChatService.java` 的 `chat()` / `driveResumed()`（主仓参考：`backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`、`.../ResilientChatService.java`）。精确代码见 4.1–4.3 与第 6 节"修改 2"。

### 4.1 `beginDrive()` 在临界区内取令牌（K3 修正 2）

- 在 **`emitLock` 同一临界区**内完成：`drivingHere.set(true)`、`driveGeneration.incrementAndGet()`，并把递增后的值保存为本地 `token` 返回。
- 方法签名由 `void` 改为返回 `long`（驱动令牌）。**不得**在解锁后再 `get()` 代次——并发 `beginDrive` 会让旧驱动拿到新代次。
- 现有调用点均为语句调用，忽略返回值即可编译；无接口、无方法引用依赖。

### 4.2 新增 `endDrive(long token)`

- `emitLock` 内判断：仅当 `driveGeneration == token` **且仍处于驱动态**时才 `drivingHere.set(false)`；代次不匹配或已非驱动态直接返回，**绝不旧代次清新代次**。
- 不递增 `driveGeneration`；只把它当作既有驱动令牌使用。
- **解锁后**调用现有 `syncAttachKeepalive()`，否则仅清标志不会把 5s 节拍重新排上。

### 4.3 两个调用点使用嵌套 finally（K3 修正 3）

- `ResilientChatService.chat()`：捕获 token 后写成 `try { finishTurn(...); } finally { out.endDrive(token); }`。**不能**把 `endDrive` 简单放在 `finishTurn` 之后——`finishTurn` 抛异常时会漏复位。
- `ResilientChatService.driveResumed()`：按 `out != null` 捕获 token，在现有 `finally` 中**空安全**调用 `endDrive(token)`。
- 覆盖 `complete` / `park(suspend)` / `error` / `cancel` / 异常退出五类出口。
- **不在** `complete()`、`suspended()`、`error()` 等终态方法里分散复位：`suspended()` 发帧时驱动可能仍在 park/await，`complete()` 也可能由订阅关闭触发，都不是"真实驱动退出"。
- **禁止修改点**：不递增 `driveGeneration` 做"纪元推进"、不在解锁后读取代次、不在终态方法里复位、不伪造业务成功终帧（真实 `unconfirmed` 终帧仅由第七项耗尽路径产生，按实际计数且必须唯一）、不引入业务静默超时、不缩短 30s 对账、不改身份/Redis 键/SSE 协议、不新增看门狗或状态机。
- **测试**：第 7 节场景 2–4，单点断言见第 8 节指标 5–8。

---

## 5. 修改点 3：续租补"本进程仍有续跑执行体"判据

- **文件与方法**：htax `<HTAX_REPO>\…\ResumeService.java`（新增 public `isResuming`）；htax `<HTAX_REPO>\…\ConfirmGate.java`（只改 `isStillDriving` 方法体，签名不变）。主仓参考：`backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`、`backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`。

### 5.1 `ResumeService.isResuming(String, TenantUser)`

放在 public 续跑入口组，`resume(String runId, boolean forceTakeover, LeaseService.Lease lease)` 之后、`resumeStatusWriteRefused` 之前：

```java
/**
 * 本进程是否仍有该 run 的续跑执行体（{@link #resuming} 表命中）。
 *
 * <p>键与续跑互斥一致：身份 + runId（{@link LocalRunKey}）；身份或 runId 不可确认时返回 false。
 * 本方法只读，不注册、不清理 {@code resuming}。
 */
public boolean isResuming(String runId, TenantUser identity) {
    return runId != null && identity != null
            && this.resuming.containsKey(LocalRunKey.of(identity, runId));
}
```

- **键构造**：`LocalRunKey.of(identity, runId)`（即 `RunKeyScope.tag(identity, runId)`），与 `resumeInternal` 的 `LocalRunKey.of(identity, runId)` 及 `resuming.putIfAbsent` 使用的键完全一致。
- **空值语义**：`identity == null` 或 `runId == null` 返回 `false`，不抛异常、不伪造默认身份。
- **只读**：只调用 `containsKey`，不改变 `resuming`；表值恒为 `Boolean.TRUE`，不读 value。
- **禁止修改点**：不改 `resuming` 的 `putIfAbsent` 登记与 `remove` 清理，不动 `resumeInternal` / `finishResume` / `cleanupAfterDrive` / `cancelConfirmed` 的时序，不新增字段。

### 5.2 `ConfirmGate.isStillDriving`（方法体整体替换，签名不变）

```java
private boolean isStillDriving(String runId, LeaseService.Lease lease, TenantUser identity) {
    try {
        if (!this.store.isSnapshotNotTerminal(runId, identity)) {
            return false;
        }
        if (this.store.heldRunEpoch(runId) != lease.epoch()) {
            return false;
        }
        ResumeService service = this.resumeServiceProvider == null
                ? null : this.resumeServiceProvider.getIfAvailable();
        if (service == null || identity == null) {
            return true;
        }
        return service.isResuming(runId, identity);
    } catch (Exception ex) {
        log.warn("could not verify driving lease state; assuming the run is still driving runId={}", runId, ex);
        return true;
    }
}
```

**返回值判断顺序（不得调整）**：

1. 快照不存在或已终态 → `false`。
2. `heldRunEpoch(runId) != lease.epoch()` → `false`。
3. `resumeServiceProvider == null` 或 `getIfAvailable() == null`（服务缺席）→ `true`。
4. `identity == null` → `true`。
5. `service.isResuming(runId, identity)` 为 `true` → `true`；为 `false` → `false`。
6. 上述读取/调用抛出任何 `Exception` → `true`（保留现有保守续租语义，WARN 文案与级别不变）。

### 5.3 `markDrivingForDispatch` 保留全部原有条件

以下代码原样保留，不删除任何条件：

```java
holder.markDriving(lease, () -> dispatchInFlight.get() || hasActiveLatch(runId)
        || isStillDriving(runId, lease, identity), identity);
```

真实 latch 等待方的 `hasActiveLatch` 保护仍生效；`runResume` 的 activeLatch 放弃/不还租保持原样；`triggerResume` 的 `hasActiveLatch` 跳过保持原样。

### 5.4 本项不修改清单

- `ResumeService`：`resumeInternal`、`registerFreshLeaseRenewal`、`finishResume`、`cleanupAfterDrive`、`cancelConfirmed`、`resuming` 的登记/清理、`verifyResumeLease`、`completeResumeHandoff`、`Outcome.releasesLease`、`PENDING_UNRESOLVED` 判据。
- `ConfirmGate`：`markDrivingForDispatch`（保留 `dispatchInFlight || hasActiveLatch || isStillDriving`）、`runResume`、`triggerResume` / `maybeTriggerResume`、`scheduleLeaseRetry`、`handleResumeOutcome`、`releaseCreatorLease` / `switchParkedLifecycle`、`hasActiveLatch` / `signal`、`dispatchResume`。
- `LeaseService.markDriving` / `renewTickInScope` / `release`；`StartupResumeRunner.isDeadWithoutDriver`；`RunLiveness.isDead`。
- **边界**：`hasActiveLatch` 保留意味着残留 latch 仍被当作活跃保护；本次不清理 latch、不区分真实与残留 latch，只关闭"无 `resuming` 的死驱动仍续租"这一条路径。

### 5.5 必改代码边界

- 只新增一个 public 只读方法 `isResuming`，只替换 `isStillDriving` 方法体，其他文件与方法零改动。
- 第三项自身**不新增**跨实例 pending 通知、Redis 键、线程或状态机；其租约 TTL 保持 30s，不增加第二次 35s 重试，不清理 latch，不改 `PENDING_UNRESOLVED`。第六项的 resume-notify、10s TTL 和有界重试属于独立后续修正，按第 11 节执行，不受本项边界限制。
- **测试**：第 7.2 节的 8 个单点测试（每个方法单独运行）。

---

## 5A. 修改点 4：订阅静默丢失的强制重订

- **文件与方法**：htax `<HTAX_REPO>\…\FrameWakeListener.java` 新增 `public boolean resubscribe(String runId, WakeTarget target)`；`<HTAX_REPO>\…\SseChatEmitter.java` 新增 `checkWakeLivenessIfDue/checkWakeLiveness/forceWakeResubscribe/enterFastReconcile/leaveFastReconcile`；`<HTAX_REPO>\…\RedisFrameWakeBus.java` 的私有 `PublishState/drainPublish/publishNow` 增加有界重试。
- **唯一签名**：`public boolean resubscribe(String runId, WakeTarget target)`。`true` = 新句柄已安装、旧句柄已清理、桶仍 `SUBSCRIBED`；`false` = 未安装新句柄，桶/目标/登记保留、`Bucket.subscription = null`，由 60s force 闸或 reconcile 重试。
- **前置校验（锁内）**：登记存在且 `runId` 匹配、桶存在且目标仍在、`bucket.state == SUBSCRIBED`、`!bucket.resubscribing`；否则返回 `false` 且不改状态。通过后 `resubscribing=true`、`previous=subscription`、`subscription=null`、`generation++`。

### 5A.0 强制重订的唯一闸门（顺序不可变）

| 顺序 | 条件 | 不满足 |
|---|---|---|
| 1 | `isAttachKeepaliveNeeded()` | 返回 |
| 2 | `from = minDeliveredSeq()` 且 `from >= 0` | 返回 |
| 3 | `OptionalLong head = frames.lastSeqIfKnown(runId)`；`head != null && !head.isEmpty() && head.getAsLong() > from` | 返回；读失败/未知不是丢失 |
| 4 | `wakeRegistered.get() == true` | `enterFastReconcile(now)` 后返回；首订/登记失败只走 `ensureWakeSubscribed`，不 force |
| 5 | `lastWakeReceivedAtMs.get() > 0` | `enterFastReconcile(now)` 后返回；A 从未发 wake、B 从未收到 wake，不 force |
| 6 | `now - lastWakeReceivedAtMs.get() >= 10_000L` | 返回（订阅可能正常，只是暂时无帧） |
| 7 | `enterFastReconcile(now)` | — |
| 8 | `TenantUser identity = deliveryIdentity();` 非 null；在 `RunIdentityScope.open(identity)` 内 `snapshot = store.get(runId, identity.tenantId(), identity.userId())`；`snapshot != null` 且状态**既非 `SUSPENDED` 也非终态** | `identity == null`、`snapshot == null`、读取异常按未知：保持 5s reconcile 后返回，不 force；`SUSPENDED` 保持 5s reconcile 后返回，不 force；终态返回 |
| 9 | `now - lastForceResubscribeAtMs.get() >= 60_000L` | 返回；5s reconcile 继续 |
| 10 | `forceWakeResubscribe(now, from, head.getAsLong())` | — |

- 字段：`lastWakeReceivedAtMs`、`lastForceResubscribeAtMs`；删除 `lastWakeEvidenceAtMs/markWakeEvidence`。`lastWakeReceivedAtMs` **只在 `onWake` 更新**；订阅成功、首订成功、force 成功都不更新。
- `lastForceResubscribeAtMs` 在 `forceWakeResubscribe` 实际进入时置 `now`；失败也占用 60s 窗口。身份不可确认时不置，下一拍身份恢复后可立即判。

### 5A.1 旧 handle 先关后订（唯一顺序）

- 锁外先 `closeSubscription(previous)`，再在登记身份作用域内 `bus.subscribeHandle(runId, nextGeneration, …)`；**不得先订后关**。
- 重新进锁仅当桶仍是同一对象、目标仍在、状态 `SUBSCRIBED` 时安装 `fresh`；否则 close `fresh` 并返回 `false`。
- `Bucket.resubscribing` 单飞；`unregister` 摘桶时 close 新句柄，不泄漏。
- 失败保留桶/目标，`subscription=null`，`isRegistered` 返回 `false`，但 **emitter 侧 `wakeRegistered` 保持 true**；置 false 会让 5s ensure 只看到“桶存在但句柄为空”而无法重建。`isRegistered` 的 `SUBSCRIBED` 分支要求 `subscription != null && !resubscribing`；`subscribedRuns()` 只统计有效句柄。

### 5A.2 5s 检查的位置与线程

- `attachKeepaliveBeat()` 内、`flushWakeSyncIfUnlocked()` 后、`reconcileArchiveIfDue()` 前调用 `checkWakeLivenessIfDue()`。
- 节拍线程只取 `from=minDeliveredSeq()`；`lastSeqIfKnown`、`deliveryIdentity`、`RunIdentityScope`、`store.get`、`resubscribe` 全在既有有界 `deliveryExecutor`，`wakeLivenessCheckInFlight` 单飞。不新增线程/调度器/Redis 键。

### 5A.3 onWake 时间戳与恢复

- `onWake` 在 `runId` 匹配后、`deliveryIdentity()` 与补帧前执行：`long now=System.currentTimeMillis(); lastWakeReceivedAtMs.set(now); leaveFastReconcile(now);`。真实 wake 是唯一恢复 30s 的入口；force/ensure 成功不得调用 `leaveFastReconcile`。
- `SUSPENDED` 稳态是 5s；真实 wake 先回 30s，下一拍若仍 `SUSPENDED` 且有未读帧，再按 5A.0 第 7 步切回 5s。

### 5A.4 force 流程

```java
private void forceWakeResubscribe(long now, long from, long head) {
    TenantUser identity = deliveryIdentity();
    if (identity == null) { warnOnce(..., "frame wake force skipped runId={} (identity unconfirmed)", this.runId); return; }
    this.lastForceResubscribeAtMs.set(now);
    enterFastReconcile(now);
    boolean installed;
    try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
        installed = this.wakeListener != null
                && this.wakeListener.resubscribe(this.runId, this.wakeTarget);
    } catch (Exception ex) {
        warnOnce(this.wakeSubscriptionWarned, "frame wake force failed runId={}", this.runId, ex);
        installed = false;
    }
    if (installed) {
        log.warn("frame wake resubscribed after silence runId={} from={} head={} silentMs={}",
                this.runId, from, head, now - this.lastWakeReceivedAtMs.get());
        return;
    }
    log.warn("frame wake force not installed runId={} from={} head={} "
            + "(wakeRegistered kept true; 60s force gate + 5s reconcile)", this.runId, from, head);
}
```

### 5A.5 A 侧 publish 有界重试（`RedisFrameWakeBus` 私有）

- 公共 `FrameWakeBus.publish` 签名不变；`publishNow` 改返回 `boolean`；`PublishState` 增加 `attempts`、`retryAtMs`、`attemptedSeq`。
- `drainPublish`：锁内取 `pendingSeq/terminal`；到 `retryAtMs` 后调 `publishNow(channel, seq, attempts+1)`；成功清 `attempts/retryAtMs/terminal`；失败且 `attempts < 2` 时 `attempts++`、`pendingSeq=max(pendingSeq,seq)`、`terminal|=term`、`retryAtMs=now+BACKOFF[attempts-1]`，继续；失败且 `attempts == 3` 时，**仅当 `pendingSeq > attemptedSeq`** 才重置 `attempts/retryAtMs` 并作为新波次继续，否则清除 `running`、移除 `publishStates` 条目并停止。
- 每次成功/失败都把本次 `seq` 保存为 `attemptedSeq`；禁止用 `pendingSeq > 0` 判断是否开新波次（失败恢复会把本次 seq 写回 `pendingSeq`，条件恒真，会无限重试）。
- 每波最多 3 次（首次 + 2 重试），退避 50/150ms，总等待 ≤200ms；连续业务帧合流到同一波次；`closed`/心跳/`identity==null`/`wakeBus==null` 不进入重试。B 的 force 不是 A 的发布修复。

### 5A.6 测试

1. `FrameWakeListenerResubscribeTest.resubscribeReplacesSilentlyLostHandleAndDeliversWake`：旧 `unsubscribe:1` 后 `subscribe:2`，新句柄收到 wake。
2. `resubscribeFailureKeepsBucketAndWakesRegisteredForSixtySecondRetry`：失败返回 false，桶/目标/登记仍在，`wakeRegistered` 保持 true；60s 内不再 force，60s 后允许再次 `resubscribe`。
3. `resubscribeIsSingleFlightAndDoesNotDuplicateWakes`：并发第二方立即 false，`subscribeCalls` 不增加，wake 只投一次。
4. `SseChatEmitterWakeSilenceTest.neverReceivedWakeNeverForcesResubscribe`：A 发帧但 publish 失败/从未发 wake；B `lastWakeReceivedAtMs=0`、`head>from`；`resubscribe` 调用 0，reconcile 5s，只有 ensure/reconcile。
5. `normalSuspendDoesNotForceResubscribe`：`SUSPENDED`、10s 无 wake、`head>from`；`resubscribe` 0，reconcile 5s；真实 `onWake` 后 30s。
6. `firstSubscribeFailureBacksOffCappedAndNeverForces`：`subscribeHandle` 持续失败；ensure 重试 5/10/20/40/60s 封顶，`resubscribe` 0，reconcile 5s。
7. `forceResubscribeIsAtMostOncePerSixtySeconds`：首次 force 后 59s 内不再 force，60s 后才允许第二次。
8. `RedisFrameWakeBusPublishRetryTest.publishRetriesTwiceThenDelivers`：前两次抛异常、第三次成功；调用 3 次、同一波次、无新线程。
9. `RedisFrameWakeBusPublishRetryTest.thirdFailureWithoutNewSeqStopsState`：连续 3 次失败且 `pendingSeq == attemptedSeq`，state 被移除、不再调用；测试断言无新帧时停止。
10. `RedisFrameWakeBusPublishRetryTest.thirdFailureWithLargerSeqStartsNewWave`：第三次失败后出现更大 `seq`（`pendingSeq > attemptedSeq`），开启新波次并继续；断言不是无限重试、有界。
11. `recoveredWakeRestoresThirtySecondReconcileWithoutDuplicatingHitlCard`：真实 wake 后 30s；HITL `tool_start` 只出现一次。

### 5A.7 实施与回滚

1. 先落 `FrameWakeListener.resubscribe`/`isRegistered/subscribedRuns` 与测试 1–3。
2. 再落 `SseChatEmitter` 闸门（`lastWakeReceivedAtMs>0`、非 `SUSPENDED`、60s、identity 作用域）、首订退避、`onWake` 时间戳、5s/30s；跑测试 4–7、11。
3. 落 `RedisFrameWakeBus` 有界重试与 `attemptedSeq`；跑测试 8–10。
4. 回归 `FrameWakeListener*`、`SseChatEmitter*Wake*`、`SseChatEmitterCrossInstanceWakeTest`、`SseChatEmitterWakeFloorTest`、`SseChatEmitterDeliveryTest`、`RedisFrameWakeBus*`。
5. 回滚只回退 `FrameWakeListener`/`SseChatEmitter`/`RedisFrameWakeBus` 及测试；无 Redis 键/数据清理，重启即消失；回滚后回到 30s reconcile + 客户端 `?lastSeq` 兜底。

---

## 5B. 修改点 5：replay 期间实时帧的独立缓冲与补发

- **缺陷路径**：`SseChatEmitter` 的 `Subscription.queue` 是单条 FIFO。回放页由 `replayPending` 分页入队；`replayActive=true` 时 `fanOutToSubscribers`、`processWakePage`、`deliverReconciledPage` 对业务帧只 `kickDrain` 不入队，心跳例外直入队列。若回放已在实时帧到达前读到归档尾/读到底，`replayActive` 转 false 后该帧既不在回放页也不在队列，形成静默丢帧。**不能**把实时帧直接追加到现有 `queue`：回放未来页仍是更早/更小的 seq，会造成大号排在小号之前、破坏 seq 顺序。
- **文件与方法**：htax `<HTAX_REPO>\…\SseChatEmitter.java` 的 `fanOutToSubscribers`、`processWakePage`、`deliverReconciledPage`、`refreshReplayActive`、`finishDegradedReplay`、`abortReplayLocked`、`closeSubscription`；诊断口 `replayLiveBufferedCount`。
- **缓冲类型与字段**：`Subscription` 新增 `final ArrayDeque<ReplayLiveFrame> replayLivePending`（guarded by `SseChatEmitter.emitLock`，不是 `LinkedBlockingQueue`）；`ReplayLiveFrame` 为 `SseChatEmitter` 静态嵌套私有类，精确字段 `long seq`、`String payload`、`boolean terminal`（`true` = `done/error`）。心跳不入该缓冲，仍走现有 `isEnqueueLive` 直接入队。
- **容量**：帧数上限复用 `queueCapacity`，不新增配置项；入缓冲前判 `sub.liveQueued.get() + sub.replayLivePending.size() >= queueCapacity` ⇒ `evict`，显式摘除 + complete，前端带 `lastSeq` 重挂补差量，不静默覆盖。字节上界由 `queueCapacity × maxFrameBytes` 自然约束，不新增第二套字节配置。
- **诊断口**：包内可见 `int replayLiveBufferedCount()`，在 `emitLock` 内汇总 `subscribers` 各订阅 `replayLivePending.size()`；仅测试/诊断，不改变公共 API。

### 5B.1 三条入缓冲路径

- `fanOutToSubscribers(byte[] payloadBytes, long liveSeq, String frameType)` 增加 `frameType` 参数；调用点：`attachKeepaliveBeat()` 传 `RunStore.HEARTBEAT_TYPE`，`archiveAndFanOut(...)` 传真实帧类型。
- `fanOutToSubscribers` 的心跳分支保持在前：`liveSeq <= 0L` 仍走 `isEnqueueLive` 直入队（失败 `evict(sub, "live queue overflow ...")`）；`replayActive` 分支改为 `bufferReplayLiveLocked(sub, liveSeq, payload, isTerminalType(frameType)); kickDrain(sub); continue;`。
- `processWakePage(...)` 与 `deliverReconciledPage(...)` 的 `replayActive` 分支统一改为 `bufferReplayLiveLocked(sub, next.seq(), next.payload(), isTerminalType(next.type())); kickDrain(sub); continue;`。

```text
bufferReplayLiveLocked(sub, seq, payload, terminal):
  if (sub.closed || seq <= 0) return;
  if (sub.liveQueued.get() + sub.replayLivePending.size() >= queueCapacity) {
    evict(sub, "replay live buffer overflow (capacity " + queueCapacity + ")"); return;
  }
  sub.replayLivePending.addLast(new ReplayLiveFrame(seq, payload, terminal));
```

- 溢出即显式摘除 + complete，前端重挂补差量；`evict` 走 `closeSubscription`，同点清空缓冲，不泄漏。

### 5B.2 唯一补发收口

- `refreshReplayActive(Subscription)` 由 `private static` 改为实例方法：`sub.replayActive = sub.replayMorePages || CollectionUtils.isNotEmpty(sub.replayPending)`；false 时在**同一把 `emitLock`** 内调用 `flushReplayLiveLocked(sub)`。现有调用点（`applyReplayStartLocked`、`recheckReplayTailAfterAttach`、`enqueueReplayPendingLocked`、`flushReplayPendingLocked`、`isAdvanceReplay`、`isMergeReplayPageLocked`）均已在 `emitLock` 内，无需新增锁。
- 补发规则：拷贝 `replayLivePending` 后清空，按 `seq` 升序排序；逐帧 `if (frame.seq <= sub.wakeFloor || frame.seq == lastSeq) continue;`；`isEnqueueLive` 成功后才 `sub.wakeFloor = Math.max(sub.wakeFloor, frame.seq)` 并记录 `lastSeq`；`terminal` 帧额外置 `replayTerminalSeen=true`、`terminating=true`、`terminalFrameSeen.set(true)`；最后 `kickDrain(sub)`。
- **`wakeFloor` 只在本帧实际入队后推进**；回放已入队/已读帧 seq ≤ `wakeFloor` 全部跳过；同 seq 重复只保留一条。
- 补发追加在回放队列之后；回放帧 seq ≤ `replayCursor`，补发帧 seq > `wakeFloor`（≥ 回放已入队最大号），FIFO 仍是 seq 升序。`kickDrain` 在 `emitLock` 内只 CAS `draining` 并提交既有 `deliveryExecutor`，不阻塞、不重入。
- 补发完成后 `replayActive` 保持 false，后续 `fanOutToSubscribers`/`processWakePage`/`deliverReconciledPage` 立即恢复实时直投；不存在“先恢复实时、后补缓冲”的乱序窗口。

```text
refreshReplayActive(sub):                       // emitLock 内
  sub.replayActive = sub.replayMorePages || !sub.replayPending.isEmpty();
  if (!sub.replayActive) flushReplayLiveLocked(sub);

flushReplayLiveLocked(sub):
  frames = copy(sub.replayLivePending); clear; sortBy(seq); lastSeq = -1; enqueued = false
  for frame in frames:
    if (frame.seq <= sub.wakeFloor || frame.seq == lastSeq) continue;
    if (!isEnqueueLive(sub, frame.payload)) { evict(sub, "replay live flush overflow"); return; }
    sub.wakeFloor = max(sub.wakeFloor, frame.seq); lastSeq = frame.seq; enqueued = true
    if (frame.terminal) { replayTerminalSeen = terminating = true; terminalFrameSeen.set(true); }
  if (enqueued) kickDrain(sub)
```

### 5B.3 降级、溢出、取消与关闭

- **降级/失败**（`finishDegradedReplay(sub, plan)`）：先 `flushReplayPendingLocked(sub)`，置 `replayMorePages=false`、`replayActive=false`，再 `flushReplayLiveLocked(sub)`；随后仅当 `!plan.terminalFrame() && !sub.replayTerminalSeen` 才追加现有 typed error 帧（帧构造与入队不变）；`sub.terminating=true` 后 `kickDrain(sub)`。缓冲业务帧先于 typed error 交付，error 仍是最后一帧；若缓冲已有 `done/error`，`replayTerminalSeen` 已置位，不再补合成 error；若补发因溢出 `evict`，`sub.closed=true` 直接返回，不向已关闭队列追加 error。
- **缓冲溢出**：入缓冲时占用 ≥ `queueCapacity` 或补发时 `isEnqueueLive` 失败，均 `evict` 并 complete（`replay live buffer overflow ...` / `replay live flush overflow ...`）；`evict` 只执行一次（`evicted` CAS），`closeSubscription` 清空 `replayLivePending` 与 `queue`，无内存泄漏。
- **取消/关闭/身份失败**：`abortReplayLocked(sub)` 增加 `sub.replayLivePending.clear()`；`closeSubscription`（生命周期 onCompletion/onTimeout/onError、evict、completeOne）保留既有 `queue.clear()`/`liveQueued.set(0)` 并在同点清空缓冲；`isAdvanceReplay` 身份不可确认时先记录 `dropped = sub.replayLivePending.size()` 再 abort，并按既有 WARN 采样口径记录“回放中止，N 条缓冲实时帧丢弃，客户端重挂补差量”，不静默。
- **一次性 replay**：`replayToWithStatus` 的 `Subscription` 不在 `subscribers` 中，`fanOut` 不会触及；缓冲字段恒空，不影响现有一次性回放。

### 5B.4 不新增资源与不修改面

- 不新增线程（补发只 `kickDrain`，复用既有 `deliveryExecutor`）、不新增 Redis 键/频道（缓冲是 `Subscription` 内存字段）、不新增配置（容量复用 `queueCapacity`）、不新增拓扑分支（无 `isCluster`/实例数判断）。
- 不改 `Subscription.queue` 单 FIFO、`QueuedFrame` 字段、`drainFrames`/`finishDrain`/`completeWhenDrained` 收尾顺序；不改 `replayPending`/`replayMorePages`/`replayCursor` 分页语义；不改心跳路径与 `isEnqueueLive` 实时容量口径（回放批豁免不变）；不改变 typed error 帧形态、HITL 卡协议、终帧唯一性。

### 5B.5 实施步骤（唯一顺序）

1. `Subscription` 增加 `replayLivePending` 与 `ReplayLiveFrame`；增加 `replayLiveBufferedCount()` 诊断口。
2. `fanOutToSubscribers` 增加 `frameType` 参数并更新两个调用点；`replayActive` 分支改为 `bufferReplayLiveLocked`。
3. `processWakePage`、`deliverReconciledPage` 的 `replayActive` 分支改为 `bufferReplayLiveLocked`。
4. `refreshReplayActive` 改为实例方法；false 分支调用 `flushReplayLiveLocked`。
5. 实现 `bufferReplayLiveLocked`、`flushReplayLiveLocked`、`isTerminalType`；`finishDegradedReplay` 增加“先 flush 缓冲、再 typed error、terminal 时跳过 error”。
6. `abortReplayLocked` 清空 `replayLivePending`；`closeSubscription` 同点清空。
7. 按第 7.3 节新增 6 个单点测试，每个测试按项目标准命令执行 RED→GREEN（可按方法/类/包/全量批量执行），记录实际执行范围并逐项检查失败/错误；回归 `SseChatEmitterDeliveryTest`、`SseChatEmitterDeliveryInvariantTest`、`SseChatEmitterCrossInstanceWakeTest`、`SseChatEmitterWakeFloorTest`、`SseChatEmitterAttachKeepaliveTest`。

### 5B.6 回滚

- 只回退第五项：删除 `ReplayLiveFrame`/`replayLivePending`/`replayLiveBufferedCount`，三条路径恢复“replayActive 只 kickDrain 不入队”，`refreshReplayActive` 恢复静态方法，`finishDegradedReplay`/`abortReplayLocked` 去掉缓冲调用。
- 缓冲是进程内状态，无 Redis 键、无持久化数据，回滚零清理；回滚后回到现有“回放页 + 30s 对账 + 客户端 `?lastSeq` 重挂”兜底。

---

## 6. 伪代码（每项 ≤10 行）

```text
// 修改 1：首订有界退避（5s 节拍，emitLock 外）
if (!wakeRegistered.get() && now() >= nextWakeSubscribeRetryAtMs.get()) {
  try { ensureWakeSubscribed(); }
  catch (RuntimeException e) {
    wakeRegistered.set(false);
    failures = wakeSubscribeFailures.incrementAndGet();
    nextWakeSubscribeRetryAtMs.set(now() + min(5000 << min(failures-1,4), 60000));
    warnSampled("sse-wake-retry", runId, e);
  }
}
reconcileArchiveIfDue();

// 修改 2：驱动边界
long token = out.beginDrive();                  // lock: drivingHere=true; gen++; return gen
try { finishTurn(...); } finally { out.endDrive(token); }
// endDrive: lock{ if (gen != token || !drivingHere.get()) return; drivingHere=false; } syncAttachKeepalive();

// 修改 3：续租判据（ConfirmGate.isStillDriving，顺序不可变）
// 快照终态 -> false；heldRunEpoch != lease.epoch -> false；
// service 缺席 || identity == null -> true；
// 否则 return resumeService.isResuming(runId, identity)；异常 -> true
// markDrivingForDispatch 条件不变：dispatchInFlight || hasActiveLatch || isStillDriving

// 修改 4：5s 节拍，reconcile 之前
flushWakeSyncIfUnlocked(); checkWakeLivenessIfDue(); reconcileArchiveIfDue();
// checkWakeLiveness(from)
if (!isAttachKeepaliveNeeded() || from < 0) return;
head = frames.lastSeqIfKnown(runId);
if (head == null || head.isEmpty() || head.getAsLong() <= from) return;
if (!wakeRegistered.get()) { enterFastReconcile(now); return; }
if (lastWakeReceivedAtMs.get() <= 0) { enterFastReconcile(now); return; }
if (now - lastWakeReceivedAtMs.get() < 10000) return;
enterFastReconcile(now);
identity = deliveryIdentity();
if (identity == null) return;                  // 不 force，保持 5s reconcile
try (scope = RunIdentityScope.open(identity)) {
  snapshot = store.get(runId, identity.tenantId(), identity.userId());
} catch (Exception e) { return; }               // 未知，不 force
if (snapshot == null || SUSPENDED.equals(snapshot.getStatus())
        || RunSnapshot.isTerminal(snapshot.getStatus())) return;
if (now - lastForceResubscribeAtMs.get() < 60000) return;
forceWakeResubscribe(now, from, head.getAsLong());
// force: identity null -> return; lastForceResubscribeAtMs.set(now); enterFastReconcile;
//        listener.resubscribe; 失败保持 wakeRegistered=true，60s 后再试
// onWake: lastWakeReceivedAtMs.set(now); leaveFastReconcile(now);  // 只认真实 wake 回 30s

// A 侧 publish 重试（RedisFrameWakeBus.drainPublish）
MAX=3; BACKOFF={50,150}; attemptedSeq=seq on each attempt;
publishNow -> boolean; 失败 attempts++、pendingSeq=max、retryAt=now+BACKOFF[attempts-1];
attempts==3: if (pendingSeq > attemptedSeq) reset as new wave; else remove state and stop.

// 修改 5：replay 期间实时帧缓冲（全部在 emitLock 内）
// fanOut/processWake/deliverReconciled 的 replayActive 分支：
bufferReplayLiveLocked(sub, seq, payload, isTerminalType(type)); kickDrain(sub); continue;
// 容量：liveQueued + replayLivePending.size() >= queueCapacity -> evict；否则 addLast
// refreshReplayActive: replayActive=false 的同一拍 -> flushReplayLiveLocked(sub)
// flush: sort(seq); skip seq<=wakeFloor || seq==lastSeq; isEnqueueLive 成功后 wakeFloor=max(...)
// terminal -> replayTerminalSeen/terminating/terminalFrameSeen; 末尾 kickDrain
// finishDegradedReplay: flushPending -> replayActive=false -> flushLive -> (无终帧时) typed error
// abort/close: replayLivePending.clear()
```

---

## 7. 验收：十个必验场景 + 租约 8 个单点测试 + replay 缓冲 6 个单点测试

### 7.1 前两项的四个必验场景

### 场景 1：唤醒首订失败恢复（覆盖返回 false 与抛异常两种）

A 驱动、B attach。分别构造 B 首次 `ensureWakeSubscribed()` ① 登记返回 false；② 抛 `RuntimeException`。保持 B 连接，A 发业务帧。

预期：两种情形都在下一 5s 拍重试；`wakeRegistered` 由 false 转 true；业务帧实时到达（≤5s，不等 30s）；异常情形有且仅有采样 WARN（含 `runId` 与 Throwable），5s 节拍未死、30s 对账照常执行；无重复订阅。

### 场景 2：A 驱动、B 连接实时帧

A 驱动、B 跨实例 attach，A 连续发非心跳业务帧。

预期：B 经唤醒实时收到（目标 ≤5s 或即时），不依赖 30s 对账；B 的 5s 本地心跳持续；seq 顺序与数量无异常。

### 场景 3：B 曾驱动后 A 接管

B 曾驱动该 run，分别经 complete / suspend / error / cancel / 异常退出；B 保留或新建 attach，A 接管驱动。

预期：B 的 `drivingHere` 已复位，5s 心跳与 30s 对账恢复；A 的业务帧实时到达 B；若 B 旧驱动退出晚于新驱动开始，旧 `endDrive(token)` 因代次不匹配不得清新驱动的 `drivingHere`。

### 场景 4：HITL confirm 及多次刷新

run 挂起、驱动退出；同一实例多次刷新/重挂；confirm 恢复新驱动，再经 complete/error/cancel 退出。

预期：驱动活跃期间 `drivingHere=true`，真实退出后为 false；SUSPENDED 期间 5s 本地心跳恢复、confirm 后由驱动侧心跳接管；SUSPENDED 不被伪造成终态；seq 无洞无重；重复刷新不残留 `drivingHere=true` 或重复唤醒订阅。

### 7.1A 订阅静默丢失的六个必验场景

### 场景 5：曾收到真实 wake 的订阅静默丢失

A 驱动、B attach；B 曾收到真实 wake（`lastWakeReceivedAtMs>0`），随后订阅在容器内部失效；A 继续发业务帧。

预期：B 在“`head > minDeliveredSeq` + 10s 无 wake + 非 `SUSPENDED` + 60s 间隔”后 10–15s 内出现一次 `frame wake resubscribed after silence`；reconcile 切 5s；新 wake 到达后 `frame wake recovered`、reconcile 回 30s；业务帧不重复、seq 无洞。

### 场景 6：A 发帧但从未成功发出 wake

A 持续发业务帧，但 `publish` 全部失败/从未执行；B 的 `lastWakeReceivedAtMs==0`。A 侧每波最多 3 次、50/150ms 退避重试。

预期：B **不**出现 `forceWakeResubscribe`、`resubscribe` 调用数为 0；B 以 5s reconcile 交付未读帧；A 的 publish 重试成功或下一帧恢复后，B 收到真实 wake，reconcile 回 30s。不得把 B 的重订当作 A 的发布修复。

### 场景 7：正常 SUSPENDED 不误重订

run 状态为 `SUSPENDED`，存在未读的挂起/HITL 帧，10s 内没有新 wake。

预期：`resubscribe` 为 0；reconcile 为 5s；真实 wake 到达后先回 30s，下一拍若仍 `SUSPENDED` 且有未读帧再切 5s；快照仍为 `SUSPENDED`，不得被伪造终态；伪造业务成功终帧 = 0，真实 `unconfirmed` 终帧按实际计数且必须唯一。

### 场景 8：首订从未成功的有界退避

`subscribeHandle` 持续返回 `false` 或抛异常，`wakeRegistered=false`。

预期：只走 `ensureWakeSubscribed`，重试间隔 5/10/20/40/60s 封顶；`resubscribe` 调用数为 0；5s reconcile 持续交付；身份/异常每次采样 WARN，5s 节拍不死。

### 场景 9：强制重订 60s 上限

首次 force 成功或失败后，仍存在未读帧且 10s 无 wake。

预期：59s 内不再调用 `resubscribe`；60s 后最多再调用一次；期间 reconcile 保持 5s；不因每 5s 检查而反复重订。

### 场景 10：A 侧 publish 失败恢复

`RedisFrameWakeBus.publishNow` 前两次抛异常、第三次成功；或连续三次失败后下一帧重新发布。

预期：同一波次最多 3 次调用、退避 50/150ms、总等待 ≤200ms；成功后 wake 正常到达；第三次失败后若 `pendingSeq == attemptedSeq`，state 被移除并停止，不无限重试；若出现更大 `seq`（`pendingSeq > attemptedSeq`），开启新波次；无新增线程/键。

### 7.2 租约修复的 8 个单点测试

使用项目标准测试命令执行 RED→GREEN，可按方法、类、包或全量批量运行；记录实际执行范围并逐项检查失败/错误，不得用合并日志掩盖失败。

1. `ResumeServiceIdentityMutexTest#isResumingIsIdentityScopedAndClearsAfterDriveCleanup`：A 身份为 `true`、B 身份为 `false`、`identity == null` 为 `false`、`runId == null` 为 `false`；运行捕获的驱动任务后 A 变为 `false`。
2. `ConfirmGateLeaseTest#isStillDrivingFallsBackToSnapshotAndEpochWhenResumeServiceAbsent`：服务缺席且快照 `SUSPENDED`、epoch 匹配时为 `true`；快照 `DONE` 后为 `false`。
3. `ConfirmGateLeaseTest#isStillDrivingReturnsTrueWhenStateReadFails`：快照读取或 epoch 读取抛异常时为 `true`，记录 WARN，不释放租约。
4. `ConfirmGateLeaseTest#dispatchedRenewalFollowsResumingAndStopsAfterDriveExit`：`isResuming=true` 时续租继续（`renewCalls` 增加、租约键存在）；改为 `false` 后下一拍停止续租（`renewCalls` 不再增加、租约键为 null、`heldRunEpoch == 0`、`activeCount == 0`），且快照仍为 `SUSPENDED`（证明不是靠终态停止）。
5. `ConfirmGateLeaseTest#dispatchRenewalKeepsRunningForRealLatchWithoutResuming`：真实 latch 存在且 `isResuming=false` 时，`isStillDriving` 为 `false` 但外层 `hasActiveLatch` 使续租继续（`renewCalls` 增加、租约键存在、`activeCount == 1`）。
6. `ResumeServiceLeaseTest#pendingCardReleasesFreshLeaseWithoutDriving`：同 run 两张卡一张已决一张仍 `PENDING` 时，outcome 为 `PENDING_UNRESOLVED`，`driveResumed` 从未调用，快照仍 `SUSPENDED`，fresh 租约按 `releasesLease` 白名单释放。
7. `MultiCardParkResumeTest#oneStillPendingCardKeepsTheRunSuspended`（保留现有单点）：`PENDING_UNRESOLVED`、快照 `SUSPENDED`、`driveResumed` 从未调用。
8. `ConfirmGateLeaseTest#staleDriverStopsRenewalAndOtherInstanceDispatchesOnce`：A 实例停止续租后（租约键 null、`activeCount == 0`），B 实例提交同一 run 的决策/触发；B 的 `dispatchedOnB` 恰好 1 次、`resume` 恰好 1 次，无第二次重试或重派，B 的 epoch 严格大于 A 的 epoch，**A/B 接管不得重复执行**。

### 7.3 replay 实时帧缓冲的 6 个单点测试

使用项目标准测试命令执行 RED→GREEN，可按方法、类、包或全量批量运行；记录实际执行范围并逐项检查失败/错误，不得用合并日志掩盖失败。测试文件 `<HTAX_REPO>/backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterDeliveryTest.java`（复用 `TerminalSemanticsEmitter` 阻塞首写、`FrameWire`、`InMemoryFrameStore`；降级用局部 `BlockingThenFailingFrameStore`）。

1. `replayBuffersLiveBusinessFramesAndFlushesThemAfterReplayInSeqOrder`：归档 3000 帧后 `replayAndAttach(slow.emitter())` 并阻塞首写；replay 期间调用 `out.heartbeat(...)` 与 `out.delta("实时")`。断言 `replayLiveBufferedCount()==1`（只有业务帧，心跳不在缓冲）、`slow.completes()==0`、`subscriberCount()==1`；`slow.release()` 后回放 seq 1..3000 升序，实时 delta 的 seq=3001 且只出现一次，心跳出现，总帧数 3002，`replayLiveBufferedCount()==0`。
2. `replayLiveBufferDropsDuplicateSeqAlreadyDeliveredByReplay`：归档 3000；replay 阻塞期间 `out.delta("实时")` 产生 seq=3001，释放后回放继续读到 3001。断言交付序列中 seq=3001 恰好一次，不存在“回放 3001 + 缓冲 3001”两条，`replayLiveBufferedCount()==0`。
3. `replayLiveBufferOverflowEvictsSubscriberInsteadOfDropping`：`emitter(..., queueCapacity=8)`；3000 帧回放且首写阻塞；连续 `out.delta` 9 次（期间不释放）。断言 `slow.completes()==1`、`subscriberCount()==0`、日志/事件含 `replay live buffer overflow`；不得出现“缓冲静默丢弃但订阅者仍在”。
4. `degradedReplayFlushesBufferedLiveFramesBeforeTypedError`：使用 `BlockingThenFailingFrameStore`（首页成功，第二页阻塞后抛读异常）；replay 阻塞期间 `out.delta("实时")`，释放后触发 `finishDegradedReplay`。断言已缓冲 delta 在 typed error 之前交付、error 是最后一帧、delta 只出现一次、`error.code=AI_REDIS_UNAVAILABLE`、`degraded=true`、订阅者最终完成/摘除。
5. `closingDuringReplayClearsBufferedLiveFrames`：replay 阻塞期间 `out.delta("实时")`，断言 `replayLiveBufferedCount()==1`；触发 `slow.fireCompletion()`。断言 `replayLiveBufferedCount()==0`、`queue` 为空、`subscriberCount()==0`、释放后不再写出任何帧、无内存残留。
6. `replayLiveBufferKeepsSingleHitlToolStart`：replay 阻塞期间 `out.toolStart(pending(KIND_CONFIRM, "call-hitl"))`；释放后回放/补发完成。断言 `tool_start` 帧恰好一条、`toolCallId="call-hitl"`、位于回放帧之后、心跳与业务帧顺序无重复、HITL 卡不被回放与缓冲各投一次。

---

## 8. 可量化验收矩阵

| # | 指标 | 判定 |
|---|---|---|
| 1 | 跨实例业务帧延迟（唤醒正常时） | p95 ≤ 5s；不得依赖 30s 对账 |
| 2 | 首订失败后的恢复 | 5s 首次重试，随后 10/20/40/60s 封顶；`wakeRegistered` 仅在实际登记成功时为 true；`resubscribe` 调用数 = 0 |
| 3 | 重复订阅 | 同 run 同实例同时刻监听器数 = 1 |
| 4 | 节拍存活 | 注入一次 `RuntimeException` 后，5s 心跳与 30s 对账继续运行；WARN 采样数 ≥ 1 且含 runId |
| 5 | `drivingHere` 生命周期 | 仅在真实驱动期间为 true；complete/suspend/error/cancel/异常退出后为 false |
| 6 | 代次隔离 | 旧驱动 `endDrive` 在新驱动开始后不得清位（用例断言 `drivingHere` 保持 true） |
| 7 | seq 完整性 | 无洞、无重、无乱序；`lastSeq` 重挂与归档行为不变 |
| 8 | 终态真实性 | 伪造业务成功终帧 = 0；真实 `unconfirmed` 终帧按实际计数且必须唯一；SUSPENDED 保持 SUSPENDED 且不得被伪造终态 |
| 9 | 续租停止 | 快照非终态、epoch 匹配但 `isResuming=false` 时，下一拍停止续租：续租调用不再增加、租约键为 null、`heldRunEpoch == 0`、`activeCount == 0` |
| 10 | 保守回退 | 服务缺席、`identity == null` 或状态读取抛异常时 `isStillDriving` 为 true（继续续租）；读异常记录 WARN |
| 11 | 真实 latch 保护 | `hasActiveLatch == true` 且 `isResuming == false` 时续租仍继续（外层条件原样生效） |
| 12 | A/B 接管 | 旧驱动停止续租后由另一实例接管：派发 1 次、resume 1 次、无第二次重试/重派、epoch 递增、无重复执行 |
| 13 | 原五项变更面 | 原五项新增线程 0、新增配置 0、新增 Redis 键 0、新增状态机 0、跨实例 pending 通知 0；原五项租约 TTL 为 30s、对账周期不变、latch 未清理、`PENDING_UNRESOLVED` 未改；第六项按第 11 节、第七项按第 12 节单独验收，两节共享唯一 Redis retry 状态 |
| 14 | 静默丢失识别 | 必须同时满足：`wakeRegistered=true`、`lastWakeReceivedAtMs>0`、`head>from`、10s 无 wake、非 `SUSPENDED`；首订失败/A 从未 wake 不重订；`lastSeqIfKnown()` null/空/读失败不重订；快照读取前 `deliveryIdentity()` 非 null 并在该身份作用域 `store.get` |
| 15 | 重订单飞 | 同一桶并发重订第二方立即 false；`subscribeCalls` 不重复；旧句柄先 `unsubscribe` 后 `subscribe` |
| 16 | 恢复时延 | 真实 wake 后 reconcile=30s；`SUSPENDED`、首订失败、从未 wake 且有未读帧时 reconcile=5s；force 成功不改变 30s，只有真实 wake 恢复 30s |
| 17 | 无新资源 | 新增线程 0、Redis 键 0、NUMSUB 0、拓扑分支 0、新状态机 0；HITL 卡不重复 |
| 18 | 强制重订频率 | 任意两次 `forceWakeResubscribe` 间隔 ≥60s；59s 内即使条件再次满足也不调用 `resubscribe` |
| 19 | A 侧 publish 重试 | 每波最多 3 次，退避 50/150ms，总等待 ≤200ms；第三次失败且 `pendingSeq == attemptedSeq` 时移除 state 停止；`pendingSeq > attemptedSeq` 时开新波次；无新增线程 |
| 20 | SUSPENDED 真实性 | `SUSPENDED` 期间 `resubscribe` 调用数 = 0；快照仍为 `SUSPENDED`；SUSPENDED 不得被伪造终态；伪造业务成功终帧 = 0，真实 `unconfirmed` 终帧按实际计数且必须唯一（不得由 SUSPENDED 产生） |
| 21 | replay 缓冲隔离 | `replayActive=true` 期间业务帧进入 `Subscription.replayLivePending`，心跳仍直入 `queue`；`replayLiveBufferedCount()` 只统计业务帧；缓冲大小 ≤ `queueCapacity` |
| 22 | 补发顺序与去重 | 补发按 seq 升序；`seq <= wakeFloor` 与同 seq 重复被跳过；`wakeFloor` 仅在本帧实际入队后推进；交付无洞、无重、无乱序 |
| 23 | 溢出显式摘除 | 入缓冲或补发溢出均 `evict` 并 complete；`subscriberCount()==0`；日志含 `replay live buffer overflow`/`replay live flush overflow`；不得静默丢弃 |
| 24 | 降级顺序 | 缓冲业务帧先于 typed error 交付；error 为最后一帧；缓冲已有终帧时不再合成 error；`degraded=true`、`AI_REDIS_UNAVAILABLE` 保持 |
| 25 | 关闭清理 | 取消/关闭/abort 后 `replayLiveBufferedCount()==0`、`queue` 为空、订阅者摘除；释放后不再写出任何帧 |
| 26 | HITL 唯一 | replay 缓冲 + 补发后 `tool_start` 只一条，`toolCallId` 不变，HITL 卡不被回放与缓冲各投一次 |
| 27 | replay 缓冲资源面 | 新增线程 0、Redis 键 0、配置项 0、拓扑分支 0；容量复用 `queueCapacity`；不改 `QueuedFrame` 与 `Subscription.queue` 单 FIFO |
| 28 | 第六项 + 第七项联合接管 | 通知秒级；共享 retry 仅扫描实际 `acquireFenced` 后派发失败才 `INCR`（≤6，2/4/6/8/10/12s；tombstone 后不再 `INCR`、无 8/9/10、无 `triggerResume`，耗尽仅幂等发 `unconfirmed` 终帧并关流，伪造业务成功终帧=0）；任务 1–4 为同一待发布完整实现，单点/故障注入/20 次真实 Redis Cluster 滚动先通过；生产阶段 1 兼容 legacy 写扫（TTL 只增+prune 保护新 member，不写 v2），全量替换后同一开关同时开启 v2 写+扫（无 v2 只写不扫）；启动异步 `recoverDue("startup")`、周期 `scheduleWithFixedDelay(0,5s)` 无 back-to-back；leader `SET NX PX 5000`；每批 legacy≤50+v2≤50 合计≤100、v2 容量 10000、TTL 只增且 newTTL<=0 拒绝；list 返回原始 RecoveryMember；保留出口均写下一 score（lease expiry/expiresAt/10-30-60-300s cap300，不 INCR）；仅 `TERMINAL`/`PARKED_CONSUMED` 清理，缺失事实不清理；`SUSPENDED`/HITL 不按 >1h 误 `EXPIRED`，仅 stale RUNNING 按权威时间 expire；claimedBy active/completed/stale/UNKNOWN 按精确真值表；同一 `recoverDue` 承接 `TIMEOUT`；`prepareRecoveryIndex` null/索引失败禁写 pending、返回 UNAVAILABLE/503；无 CROSSSLOT |

---

## 9. 上线顺序与回滚

**上线（后续施工时，按此顺序）**

1. **先落修改点 1（首订有界退避）**：补单点用例覆盖"登记返回 false"与"登记抛异常"；验证重试间隔 5/10/20/40/60s 封顶、`wakeRegistered` 由 false 转 true、节拍存活、无重复订阅、`resubscribe` 调用数为 0。
2. **再落修改点 2（`drivingHere` 令牌复位）**：补单点用例覆盖旧代次不复位新代次、`finishTurn` 抛异常仍复位；验证五类出口后 `drivingHere` 为 false。
3. **落修改点 3（续租判据）**：先落 `ResumeService.isResuming`，再替换 `ConfirmGate.isStillDriving` 方法体，`markDrivingForDispatch` 条件原样保留；逐个运行第 7.2 节 8 个单点测试。
4. **落修改点 4（订阅静默丢失）**：先落 `FrameWakeListener.resubscribe`/`isRegistered`/`subscribedRuns` 与测试 1–3；再落 `SseChatEmitter` 强制闸门（`lastWakeReceivedAtMs>0`、非 `SUSPENDED`、60s 间隔、`deliveryIdentity` + 身份作用域 `store.get`）、首订退避、`onWake` 时间戳与 5s/30s，跑测试 4–7、11；再落 `RedisFrameWakeBus` 有界重试与 `attemptedSeq`，跑测试 8–10。
5. **落修改点 5（replay 实时帧缓冲）**：按 5B.5 的顺序先落 `replayLivePending`/`ReplayLiveFrame`/`replayLiveBufferedCount()`，再改三条入缓冲路径、`refreshReplayActive`/`flushReplayLiveLocked`、`finishDegradedReplay`、`abortReplayLocked`/`closeSubscription`；逐个运行第 7.3 节 6 个单点测试，再回归 5B.5 列出的 5 个既有类。
6. **联合验收**：单实例 + 双实例 A/B 环境跑完第 7.1/7.1A 节十个场景，并复跑第 7.2 节 8 个单点测试与第 7.3 节 6 个单点测试；观察唤醒重试、`drivingHere`、attach 保活、静默重订、首订退避、A 侧发布重试、续租停止、A/B 接管（派发与 resume 各 1 次）、replay 缓冲计数与补发顺序、30s 对账、seq、租约键与 epoch。
7. **落第六项与第七项（跨实例通知 + 滚动孤儿恢复）**：第六项严格按第 11.6 节四步实施（保持不变），使用项目标准命令验证通知、epoch、single-flight、恰好一次和 TTL 接管（可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误）；第七项（部署滚动孤儿恢复）**必须先修正 htax 现有未提交第六/七项实现再验收**，严格按第 12.5 节六个施工任务实施（任务 1–4 为同一待发布完整实现；测试使用项目标准命令，可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误；任务 5 单点/故障注入与任务 6 的 20 次真实 Redis Cluster 多实例滚动先在测试环境全部通过）：任务 1 兼容写扫与回滚保护 → 任务 2 legacy/v2 索引、原始 member 与公平迁移 → 任务 3 恢复/TIMEOUT/stale claim/耗尽终帧 → 任务 4 retry/score/调度时间口径 → 任务 5 单点测试矩阵 → 任务 6 20 次真实 Cluster 滚动与发布顺序。当前线上旧索引 `ZCARD=470`/前 200 旧 member 是部署阻塞，禁止跳过兼容与迁移直接滚动。第七项与第六项共用同一共享 Redis `retryDispatch`，不得形成第二组六连重试。
8. **发布（唯一顺序）**：当前线上旧索引 `ZCARD=470`/前 200 旧 member 已构成部署阻塞，**禁止直接兼容滚动上线**；必须按第 12.5 节任务 6：测试环境全部验收（单点/故障注入/20 次真实 Redis Cluster 多实例滚动）→ 兼容版本 canary → 兼容版本全量替换（TTL 只增、`pruneRecoveryMembers` 保护新 member、失败关闭、legacy mark 拒绝 `newTTL<=0`，仅兼容 legacy 写扫，**不写 v2、不开启 v2 扫描**）→ 受控开启 v2 写扫（同一开关停止 legacy 新写并同时开启 v2 写入与 v2 扫描，不可分离，任何时刻不得 v2 只写不扫；旧 2 分钟 sweep 保留至 legacy 清空后移除）→ 全量观察；不得在全量替换或受控切换之后再安排 canary。回滚只能回到兼容版本：先停 v2 新写并切回 legacy，**保持 v2 扫描/消化**直至 v2 `ZCARD=0` 后才停扫，drain 失败或仍非空继续扫描并告警；回滚期间持租 pod 死亡由仍运行的 v2 扫描有界接管，无需再次上线/刷新；不得回退到任意旧 HEAD；无数据库变更。
9. **发布后监控**：首订退避 5/10/20/40/60s、`frame wake force skipped`、`frame wake resubscribed after silence`、`frame wake force not installed`、`frame wake publish failed ... attempt`、`forceResubscribe` 间隔是否 ≥60s、`attemptedSeq` 停止/新波次、`replayLiveBufferedCount`、`replay live buffer overflow`/`replay live flush overflow`、补发 seq 是否升序且无重复、reconcile 5s/30s 切换、A/B 重复派发计数（应为 0）、跨实例帧延迟、伪造业务成功终帧计数（必须为 0）、真实 `unconfirmed` 终帧按实际计数且必须唯一、SUSPENDED 不得被伪造终态单列、seq 缺口/重复，以及 resume-notify 失败、旧 epoch 退订、重试耗尽、租约接管耗时、共享 retry 计数与 tombstone 命中（最大计数 ≤6，无 8/9/10，tombstone 无 `triggerResume`）、`recoverDue("startup"/"periodic")` 执行、`scheduleWithFixedDelay` 5s 间隔与 back-to-back 计数、leader 5s 获取失败与换实例、legacy/v2 `ZCARD`/`PTTL`（只增）、每批 legacy≤50/v2≤50 与不足互补计数、保留退出原因与 score 退避分布（lease expiry/expiresAt/10-30-60-300s cap300，原 score 留队首必须为 0）、eventVersion 补写数与并发一致数、TIMEOUT 形成数、claimedBy active/completed/stale/UNKNOWN 数、`1h` SUSPENDED/HITL 保留与 stale RUNNING EXPIRED 数、伪造业务成功终帧=0 与真实 `unconfirmed` 终帧实际计数/关流数、`prepareRecoveryIndex` null/失败数、503 数与有界回收数、`newTTL<=0` 拒绝数、`CROSSSLOT` 失败数（必须 0）、v2 只写不扫时段数（必须 0）、`TERMINAL`/`PARKED_CONSUMED` 清理结果、R7 回归计数。

**回滚**

- 原五项均为进程内逻辑，无数据迁移；直接回退到上一版本二进制即可，无需清理 Redis 键、归档或租约。第六项订阅与第七项恢复索引单独回滚，见第 12.6 节；第七项只能回退到兼容版本，不得回退到任意旧 HEAD，也不得与原五项捆绑回退。
- 若只回退第五项：删除 `ReplayLiveFrame`/`replayLivePending`/`replayLiveBufferedCount`，三条路径恢复“replayActive 只 kickDrain 不入队”，`refreshReplayActive` 恢复静态方法；缓冲无持久状态，重启即消失，回到“回放页 + 30s 对账 + 客户端 `?lastSeq`”兜底。
- 若只回退第四项：`FrameWakeListener.resubscribe` 与 `SseChatEmitter` 的静默检测/5s 切换恢复旧实现，回到“30s reconcile + 客户端 `?lastSeq` 重连”兜底；桶与订阅随进程重启消失，无遗留状态。
- 若只回退第三项：`isResuming` 与 `isStillDriving` 恢复旧实现即回到"快照 + epoch"口径，续租行为随二进制回滚，无遗留状态。
- 在飞轮次沿用现有 resume/reattach 恢复；原五项不持久化新状态，回滚不产生孤儿数据。第七项恢复索引回滚：先停 v2 新写并切回 legacy，**保持 v2 扫描/消化继续运行**，有界 drain 至 v2 `ZCARD=0` 后才停扫，drain 失败/仍非空则继续扫描并告警；保留全部事实（`...:recovery:due`、`...:recovery:due:v2`）并按实际 `PTTL` 自然回收；回滚期间持租 pod 死亡时由仍运行的 v2 扫描在 `takeoverReadyAt=max(now,runLeaseExpiry)` 之后下一合格批次有界接管，无需再次上线或用户刷新；再次上线先做有界权威复核/重建，不伪造完成；回滚目标必须是具备 TTL 只增、`pruneRecoveryMembers` 保护新 JSON 与兼容 legacy 写扫的兼容版本，由既有恢复链和人工重试收敛。
- 兼容版本 canary 若异常，仅回退 canary 实例并停止推进全量替换，无需改配置或清缓存。

---

## 10. 为什么原五项、第六项与第七项相互独立

### 10.1 原五项各自关闭一条独立路径（不含第六/第七项）

1. **首订退避**：首订失败后无周期重试 ⇒ 非驱动连接只能靠 30s 对账；5s 节拍内按 5/10/20/40/60s 有界退避重试，首订失败永不 force。
2. **`drivingHere` 复位**：曾驱动实例在真实退出后仍为 true ⇒ 5s 保活与 30s 对账同时被抑制；令牌复位让该实例恢复两条兜底（修改 1 在该实例上才有执行机会）。
3. **续租判据**：`isStillDriving` 只看快照与 epoch ⇒ 续跑执行体退出后仍续租，形成死驱动占租约、其他实例无法干净接管或重复驱动；补 `isResuming` 后，续租与"本进程是否仍有执行体"绑定，`hasActiveLatch` 仍保护真实等待方。
4. **订阅静默丢失**：`isRegistered` 只看桶状态 ⇒ 句柄失效后仍返回 true。force 只处理“曾真实收到 wake + 非 `SUSPENDED` + 有未读帧 + 10s 无 wake + 60s 间隔”的已建立订阅；首订失败只走 ensure 有界退避，A 从未发 wake 不 force；A 侧 publish 失败在 `RedisFrameWakeBus` 内做有界重试。
5. **replay 期间实时帧缓冲**：`replayActive=true` 时业务帧只 `kickDrain` 不入队 ⇒ 回放读到底后的实时帧静默丢失；给每个订阅增加 `replayLivePending`（`ArrayDeque`，容量 `queueCapacity`，guarded by `emitLock`），心跳仍直入队列，`replayActive` 转 false 的同一拍按 seq 升序、`wakeFloor` 去重补发并恢复直投，溢出显式 `evict`，降级先补业务帧再 typed error，取消/关闭/abort 清空缓冲。

### 10.2 明确不改

- 原五项不增加跨实例 pending 通知，不新增 Redis 键、线程、状态机，租约 TTL 保持 30s，不增加第二次 35s 重试，不清理 latch，不改 `PENDING_UNRESOLVED`。第六项的新证据要求新增独立 resume-notify、10s TTL 和有界接管，具体修改只能落在第 11.6 节列出的文件与步骤，不得借此改动其他领域。第七项新增 v2 恢复索引 `...:recovery:due:v2`、leader、5s 固定延迟扫描、legacy≤50+v2≤50 公平消化、原始 `RecoveryMember` 列表与 score 退避、共享 retry 状态，只能落在第 12.3 节文件与第 12.5 节六个任务；兼容阶段仍 legacy 写扫不写 v2，受控切换同时开启 v2 写+扫；旧 2 分钟 sweep 保留至 legacy 清空；第六项与第七项共享唯一 `retryDispatch`，但都不得改动原五项的回滚边界。
- 归档/回放分页/seq/归档裁剪正常 → 不改 `replayPending`/`replayMorePages`/`replayCursor` 分页语义、归档与序号；第五项只增加 replay 期间的实时帧缓冲与补发，不改回放内容与页边界。正常 30s 对账周期不变，仅静默、首订失败/从未 wake、`SUSPENDED` 且有未读帧时切 5s，真实 wake 后回 30s；5s 心跳机制正常 → 不新增心跳。
- 公共 `FrameWakeBus.publish` 签名不变；允许 `RedisFrameWakeBus` 内部 `PublishState/drainPublish/publishNow` 增加有界重试（private 方法可返回 boolean），不改频道、键、线程、容器生命周期。
- 身份、终态合成、SSE 协议、Redis 键均无证据指向问题 → 不改；不引入业务静默超时；不伪造业务成功终帧，真实 `unconfirmed` 终帧仅由第七项耗尽路径产生并按实际计数且必须唯一。
- 不在终态方法分散复位 `drivingHere`；不区分真实 latch 与残留 latch。

### 10.3 已知事实边界（不作为新增工作）

1. `wakeRegistered=true` 但底层注册静默丢失：只有曾真实收到 wake 的订阅才进入 force；首订失败和 A 从未发 wake 不会 force。B 无法仅凭本地证据区分“B 订阅丢失”和“A 发布失败”，因此 60s force 间隔是有界安全网，A 侧 publish 有界重试才是发布修复。不使用 NUMSUB，不保证容器内部状态可见。
2. 驱动线程永不返回：`finally` 不执行，`endDrive` 不会复位。
3. 残留 latch：`hasActiveLatch` 保留意味着残留 latch 仍按活跃保护，可能多续租若干拍，直到 latch 自然消失。
4. 服务缺席、`identity == null` 或状态读取异常：`isStillDriving` 保守返回 true，可能延长"无执行体仍续租"的窗口，直到上述条件恢复。
5. replay 缓冲溢出：业务帧在 replay 期间超过 `queueCapacity` 时显式 `evict` 并断开，差量由前端带 `lastSeq` 重挂补齐；这是显式丢弃连接而非静默丢帧，不承诺连接永不中断。

以上边界由第 8 节指标 1、3、5、9、10、21–28 观测；超出阈值时另立证据处理。

---

## 附：时序（示意）

```mermaid
sequenceDiagram
  participant A as 驱动实例 A
  participant R as Redis STREAM/唤醒
  participant B as attach 实例 B
  A->>R: 业务帧 append + seq
  A->>R: PUBLISH wake(runId, upperSeq)
  R-->>B: onWake
  B->>R: XRANGE 读增量
  B-->>B: 实时投递（≤5s）
  Note over B: 首订失败 → 5s 节拍重试；仍失败则 30s 对账兜底
  Note over B: 静默丢失 → 有订阅者+未读帧+10s 无 wake → 强制重订；失败 5s 对账，真实 wake 回 30s
  Note over B: replayActive 期间业务帧进 replayLivePending；心跳直入队列；回放结束按 seq 升序 + wakeFloor 去重补发后恢复直投
  Note over A: 驱动退出后 endDrive 清 drivingHere；续租仅在快照非终态 + epoch 匹配 + isResuming=true 时继续
```


---

## 11. 第六项：跨实例续跑通知与快速接管（2026-12-14 定稿）

> 本节是原五项之后的独立第六项，解决另一类 35s 空白。原五项只修帧订阅、回放、驱动标志和续租判据，不能覆盖“结果落到非持租实例后只能等待租约重试”的路径。新增内容不得解释为原五项的替代或回滚。

### 11.1 证据与根因

样本 `runId=0b29bda2-a12b-4e99-acae-910ea4b88d7d`：

- `seq79 → seq80 = 35209ms`，挂起实例 `txvxv` 与续跑实例 `mlbfr` 不同。
- 空白期间 A 侧没有业务帧可发，因此不是 wake 未订阅、未发布、未送达，也不是模型生成慢或 reconcile 批补。
- `ConfirmGate.maybeTriggerResume` 在 `LEASE_HELD_ELSEWHERE` 下只执行一次性 `scheduleLeaseRetry`，默认 `lease.retry-delay=35s`。
- 生产 `park.enabled=true`，挂起后没有等待线程做 2s 轮询；SSE wake 只补帧，不读取 pending、不触发续跑。

结论：根因是**缺少 pending 变更后通知持租实例立即续跑的通道**，不是原五项失效。

### 11.2 不可变设计约束

1. 决策和结果必须先原子落 Redis，再发通知；通知只负责加速，绝不能成为消费凭据。
2. decided guard、执行 claim、fence、ledger、idem 继续负责恰好一次，禁止新增第二份 pending 消费事实。
3. 单 Redis/单实例和 Redis Cluster/多实例共用同一实现，禁止 `isCluster/isMultiInstance` 等分支、会话亲和假设、限流和无界任务。
4. 不新增线程池，复用现有有界发布/订阅执行器、`aiResumeTrigger` 与 `retryScheduler`。
5. 通知载荷只含 `toolCallId`，禁止携带结果正文、参数、URL、token 或敏感信息。
6. 发布失败不得把已持久化的 POST 改成失败；必须 WARN 留痕并保留兜底。发布成功也不代表订阅者已经收到，兜底不得取消。

### 11.3 通知协议与唯一顺序

新增独立频道，原 SSE wake 频道及语义完全不变：

```text
tax-config-assistant-ai:resume-notify:<tenantId>:<userId>:<runId>
```

唯一顺序：

```text
原子写决策/pending
  -> 写回执帧
  -> PUBLISH resume-notify(toolCallId)
  -> 当前实例本地续跑尝试
  -> 持租实例收到通知后重读 pending 并续跑
```

新增 API：

```java
void RedisFrameWakeBus.publishResumeNotification(String runId, String toolCallId)
void ResumeNotifyListener.register(String runId, long ownerEpoch, ResumeNotificationHandler handler)
void ResumeNotifyListener.unregister(String runId)
```

`ResumeNotificationHandler` 收到通知后必须按以下顺序执行：

1. 复核本实例仍持有该 run 的同一 `ownerEpoch/fence`；不匹配则直接退订并返回，禁止旧代次 signal/trigger。
2. 执行 `ConfirmGate.signal(runId, toolCallId)` 唤醒本进程 latch。
3. 执行 `triggerResume(runId, false, true)`，以 Redis pending、快照、租约和 fence 为准，不得直接消费通知载荷中的结果。
4. 现有 `hasActiveLatch`、`dispatchInFlight`、`resuming` 必须合并为 single-flight，禁止 latch 与显式触发形成两路驱动。

通知按 `tenantId/userId/runId/toolCallId` 有界去重，记录最长保留 60s；即使去重记录被淘汰，仍由 decided/claim/fence/idem 保证恰好一次。

### 11.4 订阅生命周期（逐项绑定）

| 时机 | 必须动作 |
|---|---|
| `markDrivingGuarded` | 注册或复用绑定当前 epoch 的订阅 |
| `markDrivingForDispatch` | 同上，重复调用不得重复订阅 |
| `handOffLease` | 代次不变则复用；代次变化先退旧再注册新 |
| `renewLost/fenceLost` | 立即退订，禁止旧代次回调 |
| `releaseLeaseQuietly` | 精确退订 |
| `stopQueuedRenewal` | 精确退订 |
| `clearRunState` | 精确退订并清理通知去重记录 |
| 进程 `@PreDestroy` | 关闭全部订阅和重试状态 |

回调线程必须按现有 `RunIdentityScope` 重建租户+用户身份，不得把 ThreadLocal 当作跨请求事实源。无有效租约时直接由现有 `acquireFenced` 接管，**不新增 owner 查询 API**。

### 11.5 TTL 与有界重试的确定数值

| 配置 | 定稿值 | 用途 |
|---|---:|---|
| `lease.ttl` | 10s | 持有者死亡后的 lease 到期上界；成功接管还需加下一拍≤5s 与实际取租/身份重建，不是无条件接管上界 |
| `lease.renew-interval` | 2s | 存活持有者续租 |
| `retryDispatch` 共享键 | 与 `RecoveryKey` 相同的 canonical JSON 数组（tenantId,userId,runId,toolCallId,eventVersion；不含 fence） | 通知、扫描、回调与失败出口共用同一 Redis 计数与 6 次预算，禁止第二套重试；非法身份不构造键 |
| 延迟重试次数 | 6 次 | 时点 2/4/6/8/10/12s；同槽 Lua `INCR` ≤6 才派发，耗尽保留 tombstone，不因来源不同重置 |
| 重试计数 TTL | runDeadline+48h | 共享计数键 TTL 只增不减；fence 变化、跨 pod、重启不重置；每实例本地待派发上限 1024 |
| 通知去重保留 | 60s | 超时后仍由现有幂等机制防重 |

全方案只有一套 `retryDispatch`：按与 `RecoveryKey` 相同的 canonical JSON 数组（tenantId,userId,runId,toolCallId,eventVersion；不含 fence）去重，计数与耗尽事实存放共享 Redis 单键（同槽 Lua 原子 `INCR`，≤6 才派发，TTL=`runDeadline+48h`，耗尽保留 tombstone），通知、扫描、回调与失败出口共用，fence 变化、跨 pod、重启都不重置；身份字段缺失/非法时不构造 retry key、不派发并 WARN，禁止共用默认键或空键。原 `lease.retry-delay=35s` 单路径由该统一重试取代并删除。本地 map 只加速去重，不是预算事实；每实例本地待派发上限 1024，满时拒绝新增并 WARN。发布成功不等于已被消费；同一 retryKey 的驱动仍由 decided/claim/fence/idem 保证恰好一次。第 6 次仍失败 ERROR 并保留持久索引；耗尽后按第七项执行权威 `endUnresolvedStream`（或等价）发送持久 `unconfirmed` 终帧并关流，落档失败保留索引/ERROR，不得再调用 `retryDispatch` 或 `triggerResume`、不得出现 8/9/10，也不得无界重试。

正常通知目标为秒级。持有者死亡时，在调度器存活、无异常排队/积压条件下，定义 `takeoverReadyAt=max(now,runLeaseExpiry)`，成功接管时刻=`takeoverReadyAt 之后下一合格批次开始（含 fixed-delay 5s 与当前批剩余耗时）+leader 等待+实际取租和启动执行耗时`，不得承诺无条件 `≤10s` 或 `10–12s`；重试进程同时死亡或 Redis 短暂不可用时，由第七项 `recoverDue("periodic")`（`scheduleWithFixedDelay(0,5s)` 的 5s 固定间隔共享扫描）与旧 2 分钟 sweep（保留至 legacy 清空）最终接管，扫描不得成为正常存活实例的等待路径。

成功、终态、预算耗尽和进程关闭必须精确清理本地定时任务与本地表；共享计数键不因成功/终态提前删除（由 TTL 回收或保留 tombstone 防重建）；成功/终态后也删除通知去重记录。retry 清理不等同于恢复索引清理，索引仍按第 12.4 节 `TERMINAL`/`PARKED_CONSUMED` 清理。

### 11.6 施工文件与明确步骤

#### 第 1 步：独立通知基础设施

文件：

- `htax-tax-infrastructure/src/main/java/com/huawei/erp/htax/tax/infrastructure/configassistant/ai/run/RedisFrameWakeBus.java`
- 新建同包 `ResumeNotifyListener.java`
- 新建 `ResumeNotifyListenerTest`

操作：

1. 增加 `RESUME_NOTIFY_CHANNEL_PREFIX` 与 `publishResumeNotification`，复用现有 container、发布池和 `convertAndSend`，不新增线程池。
2. 实现带 epoch 的注册、精确退订、末目标关闭和 `@PreDestroy`。
3. 先写失败测试：重复注册只有一条订阅、代次不符不回调、unregister 只移除当前实例目标、末目标关闭句柄、发布失败可观测；使用项目标准测试命令执行 RED→GREEN，可按方法/类/包/全量批量运行，记录实际范围并逐项检查失败/错误。

#### 第 2 步：决策与前端结果即时续跑

文件：`.../gate/ConfirmGate.java`

操作：

1. 在 `doSubmitDecision`、`submitAcceptedFrontendResult`、`dismiss` 的“原子写决策 + 回执帧”之后接入发布，禁止在 guard 之前发布。
2. 在 `markDrivingGuarded`、`markDrivingForDispatch`、`handOffLease` 注册订阅，在第 11.4 节列出的出口退订。
3. 回调按第 11.3 节顺序验证 epoch、signal、trigger；禁止直接执行通知结果。
4. 回调先 `signal` 唤醒本地等待方，再严格复核 snapshot/pending；latch 存在与否都不是跳过依据，等待方与显式触发方由现有 single-flight 只选一个驱动，禁止“无 latch 才派发”的第二套口径。
5. 测试“A 持租、B 收到结果”：A 在同一有界执行拍内续跑，未调用 35s `scheduleLeaseRetry`。

#### 第 3 步：有界 TTL 与接管

文件：`.../config/AiProperties.java`、`.../gate/ConfirmGate.java`

操作：

1. 把一次性 35s `scheduleLeaseRetry` 改为第 11.5 节的 6 次有界重试，不允许只改数值而保留悬挂。
2. 发布成功也保留独立兜底；发布异常只 WARN，不额外放大任务数。
3. 实现通知去重、重试表容量、成功/终态/耗尽/关闭清理。
4. 验证通知丢失但持有者存活时不抢租、不双驱；TTL 到期后才由 fence 接管。

#### 第 4 步：防重与联合验收

新增 `ConfirmGateResumeNotificationTest`、`LeaseRetryPolicyTest`，使用项目标准测试命令执行（可按方法/类/包/全量批量运行，记录实际范围并逐项检查失败/错误）：

1. 非持租实例收到结果，持租实例秒级续跑。
2. 无有效租约时发布方立即接管，不新增 owner 查询。
3. 通知丢失时 TTL 内不抢占，死亡后 fence 接管，最后一次重试覆盖第 12s。
4. 重复、乱序、跨实例重复通知仍恰好一次。
5. 旧 epoch 回调直接退订，不 signal、不 trigger。
6. latch 与显式 trigger 不形成双驱动。
7. 发布失败不改变已持久化 POST 成功，WARN 与兜底均存在。
8. 执行器饱和不同步跑完整模型，进入有界重试并保留真实结局。
9. 正常 park、释放、终态、进程关闭后无残留订阅或重试状态。
10. 同 `toolCallId` 不同 run/租户/用户完全隔离。
11. 既有 decided/claim/fence/idem 回归通过。

真实多实例验收：连续至少 20 次将结果经 LB 落到非持租实例，下一动作不得再出现固定约 35s 空白；观察 xevents、run 快照、claim 与 ledger，确认没有重复执行、重复卡片或双驱动。

### 11.7 上线与回滚

上线顺序固定为：通知基础设施 → 决策/结果接线 → TTL 与重试 → 单点回归 → 双实例联合验收 → canary → 滚动。先确认原五项测试仍通过，再进入第六项验收。

回滚只回退第六项代码和配置：删除 `resume-notify` 发布/订阅与新增重试逻辑，恢复原 `lease.ttl=30s`、`renew-interval=10s`、`retry-delay=35s`。删除订阅与重试表并重启实例即可，无 Redis 数据迁移或清理。原五项不得随第六项回滚。

### 11.8 独立复核结论

K3 初审提出两项必须修正：兜底必须覆盖 TTL 后的第 12 秒；订阅必须绑定 `ownerEpoch/fence` 并防止旧代次驱动。两项均已纳入本定稿。K3 同时确认：在现有 fenced acquire/write 前提下，`TTL=10s、renew=2s` 不破坏正确性；无需新增 owner 查询 API。

---

## 12. 第七项：部署滚动孤儿恢复（2026-12-14 取证修订定稿）

> 第六项保持第 11 节原样，负责“结果已落库后，正常存活实例之间秒级通知与接管”；第七项负责“持租实例死亡、滚动替换、通知丢失或首批重试失败后，仍能确定性恢复”。两节共享同一恢复执行器、同一可消费真值表、同一 `retryDispatch` 与同一权威终态依据；Pub/Sub、单实例重试表、本地 latch 与旧索引都不是恢复事实源。
>
> **文档口径（2026-12-14 取证修订定稿）**：本节依据 `E:/temp/_htax-logs/fix7-evidence.md` 的只读取证重写。施工对象是 htax 现有**未提交的第六/七项实现**（htax HEAD=`8bf9945ce0`，工作区含未提交实现；线上当前仅部署第六项，第七项未部署）。必须先按本节完成兼容与实现修正、再执行单点与滚动验收；本节不声称生产代码已修改或测试已通过。

### 12.1 已确认取证与部署阻塞

滚动样本 `s2r8` 仍作为第七项立项背景：`seq89` 选择结果于 12:33:58 落库，新实例直到 12:58:13 才产生启动卡（间隔 24.3 分钟，`epoch=3`、`lease=None`），属于部署滚动孤儿 + 恢复扫描空窗。2026-12-14 只读取证进一步确认：

1. **部署阻塞**：线上旧全局索引 `tax-config-assistant-ai:recovery:due` 的 `ZCARD=470`、`PTTL≈26h`；`ZRANGE` 前 200 条全部为旧三字段 member 且全部 due，证明旧 member 已超过单批 100 的饿死阈值。当前**不能**声称“直接兼容滚动”；必须采用 v2 新索引并先做兼容与旧 member 消化，旧索引未清空前保留旧 2 分钟 sweep。
2. **R1**：`listRecoveryDue` 按 score 升序 `LIMIT 100`；旧三字段 member 解析返回 `null` 后 WARN 保留但占满读取窗口，新五字段 member 不可达（饿死）。
3. **R2**：`addRunIndexBestEffort`、`renewZsetIndexMember`、`isRecoveryCandidateDeferred` 仍无条件 `PEXPIRE≈26h`，可覆盖 `markRecoveryDue` 写入的 `runDeadline+48h`；混合滚动时旧写者同样会缩短 TTL。身份索引键从未被新 mark 写 49h，不得与全局恢复索引混淆。
4. **R3+R8**：超龄判定只看 `turnStartedAtMs/createdAtMs`，`>1h` 非终态在真值表前保留不驱动；`endUnresolvedStream`/`resumeUnresolvedMessage` 已被删除，6 次重试耗尽只 `ERROR+finishRetry`、没有终帧；用户 `>1h` 确认且直接触发与重试均失败时 SSE 无结局。
5. **R4**：新扫描没有承接 `convergeExpiredParkedFrontend`，`TIMEOUT` 不可消费；旧 2 分钟 sweep 为死路径，持租 pod 死亡后只剩重挂/启动/手工 scan。
6. **R5**：索引容量 10000 含旧 member；满时 `markRecoveryDue` 失败→HTTP 503 且不写 pending；`prepareRecoveryIndex` 无身份返回 `null` 后调用方仍可能 `tryApplyDecision` 写 pending，违反索引先行。
7. **R7**：`isParkedConsumed` 只按结构判断，没有独立 consumed 正证据；但报告所述“迟到未消费结果误删”竞态 **NOT_CONFIRMED**——未决卡准入、整批结算、`DUPLICATE` 三重守卫已阻断。不得为此新增 consumed 状态机，只补回归。
8. **U1–U5**：旧 pending 无 `eventVersion`、`notificationRetryContext` 为 `null`、旧 member 解析为 `null`，旧 sweep 停止后只剩启动/手工/交互兜底（U1）；回滚到旧 `pruneRecoveryMembers` 无新 JSON 守卫会删除新 member，再上线无重建路径（U2）；`claimedBy` 非空一律不可消费、无 stale 判定（U3）；`toolCallId` 为空时空唤醒但 2s 轮询可自愈（U4，不阻塞）；`stop→start` 无外部生产调用（U5，低危契约缺口）。
9. **性能与成本**：健康轮每 5s 约 4 次 snapshot `GET` + pending pipeline + 2–3 次 `HGET` + 可能 `acquireFenced`；失败出口 `INCR`。耗尽后下一拍会新建链继续 `INCR` 到 8/9/10。`scheduleAtFixedRate` 长批后补跑（back-to-back），single-flight 不能阻止已结束批次的补跑。单一全局 ZSET 上存在决策 mark、save `ZADD`、touch、defer 等写点。
10. **恰好一次/双驱**：未发现破坏；`decided`/`claim`/`fence`/`ledger`/`idem` 仍是最终依据。

主控裁定：第七项暂停部署/验收并修订；兼容先行（TTL 只增、旧清理保护新 member、旧 pending 补 `eventVersion`、旧 member 消化）→ 全量替换旧写者 → 受控切换同时开启 v2 写入与 v2 扫描（任何时刻不得 v2 只写不扫）；无身份/索引失败禁止写 pending；`SUSPENDED`/HITL 不得按 1h 快照年龄误杀，只有 stale `RUNNING` 按权威期限 `EXPIRED`；耗尽必须真实终帧收流且不得再有 `triggerResume` 旁路；周期扫描承接前端 `TIMEOUT`；采用独立 v2 索引与公平有界 legacy 消化，不新增第二恢复执行链；无法解析/不可迁移/未知 member 保留在所属索引按 score 有界退避并 WARN，不引入第二生命周期/回迁/到期丢失；R7 只补回归，不新增 consumed 状态机。

### 12.2 定稿目标、索引模型与不变量

> 本节复用同一恢复执行器（`OrphanRecoveryService.recoverDue`）、同一可消费真值表与同一 `retryDispatch`；legacy/v2 只是索引与迁移机制，不是第二业务链，也不新增第二调度器。不引入第三索引、第二生命周期、人工回迁或到期丢失路径。

1. **新索引与发布顺序**：新增 v2 索引 `tax-config-assistant-ai:recovery:due:v2`（member 为 canonical JSON 的 `RecoveryKey(tenantId,userId,runId,toolCallId,eventVersion)`，容量 10000，`ZADD+PEXPIRE` 同一 Lua，TTL=`max(当前 PTTL, runDeadlineMs+48h-now)` 只增不减）。发布顺序唯一固定：**测试环境全部验收（单点/故障注入/20 次真实 Redis Cluster 多实例滚动）→ 兼容版本 canary → 兼容版本全量替换 → 受控开启 v2 写扫 → 全量观察**，不得在全量切换后再插入 canary。兼容版本阶段继续 legacy 写扫（TTL 单调、`pruneRecoveryMembers` 保护新 member、失败关闭、legacy mark 拒绝 `newTTL<=0`），仍不写 v2；**全量替换完成后在同一受控切换**停止 legacy 新写并**同时开启 v2 写入与 v2 扫描**（单一开关同时控制写入目标与扫描目标），任何时刻不得出现“v2 只写不扫”；旧 2 分钟 sweep 保留至 legacy 清空。回滚只能回退到兼容版本：先停 v2 新写并切回 legacy，**保持 v2 扫描/消化继续运行**，有界 drain 至 v2 `ZCARD=0` 后才停扫，drain 失败或仍非空则继续扫描并告警。
2. **公平有界批**：每批固定上限：legacy 最多 50 条 + v2 最多 50 条，合计 ≤100；一类不足 50 条时由另一类补足（仍不超总计 100）；本批处理期间新产生/新到达的 member 不追加到当批，留待下一批；不依赖本地奇偶状态或“上一批所选类型”，两类均非空、leader 死亡换实例、长批/跳拍时仍按 50/50 配额公平。leader 为 `tax-config-assistant-ai:resume:sweep:leader`，`SET NX PX 5000`、随机 token、每批及每项派发前复核、`finally` compare-and-delete，仅作单拍互斥。
3. **legacy member 迁移**：`listRecoveryDue` 返回原始 `RecoveryMember(index, rawMember, score)`，逐项识别后才构造 `RecoveryKey`，不得在 list 阶段因解析失败返回 `null` 或丢弃原始值。逐项严格读取 snapshot/pending/decided/claim；缺 `eventVersion` 时由 Java `UUID.randomUUID()` 生成候选值，经 pending/run 所在槽的 Lua 原子“缺失则写入、已存在则返回既有值”，调用方持久使用返回值（两实例并发补写得到同一 UUID）；缺 `toolCallId` 从唯一 pending 确认；无法唯一确认或读取失败一律保留 legacy 并按 10/30/60/300s 有界退避改写 score（cap 300s）并 WARN，不消耗 retry `INCR`。确认后先执行 v2 Lua（先 `ZSCORE`，仅新增 member 且容量达 10000 拒绝；`newTTL<=0` 先拒绝，不写 v2、不删 legacy；成功后同一 Lua 内确认 member 仍存在），成功后再 `ZREM` legacy；两者之间崩溃允许同 eventVersion 在两类并存并被重复处理，由 decided/claim/fence/idem 保证幂等、不得丢失；v2 写入失败（容量满/TTL 非正/脚本失败）保留 legacy 并 ERROR 告警，下一拍继续（不驱逐、不绕过）。
4. **保留与退避**：原始无法解析、不可迁移、读取失败/未知状态的 member 保留在所属 legacy 或 v2 索引，不删除、不迁移到第三索引；按归属处理出口改写**下一次复核 score**：活跃 lease→lease expiry；未决前端→pending `expiresAt`（缺失则 now+60s）；临时读取失败/不可迁移/无法解析→10/30/60/300s 有界退避（cap 300s）；均不得原 score 留在队首，不消耗 retry `INCR`，并按原因 WARN。活跃容量满仍按失败关闭并告警，不静默删除、不挤掉活跃项。
5. **TTL 单调与写者替换**：全局索引、legacy 索引及所有旧写点（save/touch/defer、`addRunIndexBestEffort`、`renewZsetIndexMember`、`isRecoveryCandidateDeferred`）的 `PEXPIRE` 统一只增不减：`newTTL=max(当前 PTTL, runDeadlineMs+48h-now)`（PTTL=-2 按 0、-1 按 candidate）；**legacy 与 v2 的所有 mark/prepare Lua 均先计算并拒绝 `newTTL<=0`**（失败不得写 pending/decision/回执/通知，成功前同一 Lua 内确认目标 member 存在）。`pruneRecoveryMembers` 必须识别并保留 canonical JSON 新 member，只清理旧格式；回滚只能回退到具备 TTL 只增、prune 保护新 member 与保持 v2 扫描至 `ZCARD=0` 的兼容版本，不得回退到任意旧 HEAD；回滚期间 v2 扫描继续消化既有 v2 due member，持租 pod 死亡时在 `takeoverReadyAt` 后下一合格批次有界接管，无需再次上线或用户刷新；再次上线先做有界权威复核，可重建的 member 按权威 pending/snapshot 重建（有界、幂等），不可重建的保留到 TTL，不伪造完成。
6. **索引先行与失败关闭**：`prepareRecoveryIndex` 返回 `null`、或任何 `markRecoveryDue`（v2 容量/TTL/脚本失败）失败时，所有 decision/frontend/cancel 回灌一律禁止写 pending、禁止成功回执/通知，返回真实 `UNAVAILABLE`（HTTP 503），不得 `tryApplyDecision` 继续写；mark Lua 先 `ZSCORE`，仅新增 member 且 `ZCARD>=10000` 拒绝，既有 member 的 score/TTL 幂等更新允许；容量满时先仅按 `TERMINAL`/`PARKED_CONSUMED` 做有界回收（≤100/拍、严格读取成功才删），仍满则 503，禁止绕过索引或挤掉活跃项。
7. **恢复、TIMEOUT 与过期**：同一 `recoverDue` 承接 `convergeExpiredParkedFrontend`：依据 pending `expiresAt`/lease/fence 幂等形成 `TIMEOUT` 结构化结果，再进入同一真值表驱动，不新增第二调度器；`claimedBy` 按第 12.4 节精确真值表分 active/completed/stale/UNKNOWN。不得按 `>1h` snapshot 年龄对 `SUSPENDED`/HITL 统一 `EXPIRED`；只有 stale `RUNNING` 按权威活动时间调用 expire；用户 `>1h` 确认仍可续跑。重试耗尽必须恢复/实现权威 `endUnresolvedStream` 或等价持久 `unconfirmed` 终帧并关流；落档失败保留索引并 ERROR，不伪造成功、不无界重试。
8. **retry/score/耗尽**：索引 score 是“下一次需权威复核时间”。所有保留/等待出口都改写下一 score（见第 12.4 节）。健康运行或 `HELD_ELSEWHERE` 不 `INCR`；只有扫描实际 `acquireFenced` 后派发失败（执行器饱和/派发失败）才消耗共享 6 次预算。retry Lua 在 `count>=6` 时直接返回 tombstone，不再 `INCR`；耗尽后**彻底删除 `triggerResume` 旁路**，唯一动作是幂等持久化非成功 `unconfirmed` 终帧、关流并按真值表清理；终态吸收后不得出现模型/工具调用、`done` 或业务成功状态，重复扫描/迟到完成无第二终帧；计数保持 6，不得出现 8/9/10。共享 retryKey 不含 fence、与 RecoveryKey 同一 canonical JSON 数组、通知/扫描/回调共用，TTL=`max(PTTL,runDeadline+48h)` 只增不减；本地表仅加速去重，每实例上限 1024；正常通知秒级路径不变（第 11 节）。
9. **调度与时间口径**：`StartupResumeRunner` 依赖装配完成后异步立即执行一次 `recoverDue("startup")`（不阻塞就绪）；周期使用 `scheduleWithFixedDelay(初始 0, 5s)` 在同一 `sweepExecutor` 执行 `recoverDue("periodic")`：上一批结束后至少 5s 才启动下一批，无 back-to-back、无补跑；single-flight 跳过重叠提交并计数 WARN；executor 拒绝只 WARN 且保留索引；保存并取消调度句柄，关闭后不提交。单批 legacy≤50+v2≤50（合计≤100）、leader 5s、本地 1024、v2 容量 10000、共享 6 次（2/4/6/8/10/12s）保持不变。时间口径统一：以第一批开始为 t0，N 批发现/首次处理完成=`Σ各批实际耗时 + (批次数-1)×5s`；无积压发现/开始处理=`启动（或当前批结束）+ 下一合格批次开始（含 fixed-delay 5s 与当前批剩余耗时）+ 实际读取耗时`。定义 `takeoverReadyAt=max(now, runLeaseExpiry)`：成功接管时刻=`takeoverReadyAt 之后下一合格批次开始（含 fixed-delay 与当前批剩余耗时）+ leader 等待 + 实际取租/身份重建/派发耗时`。定义 `timeoutReadyAt=max(pendingExpiresAt, runLeaseExpiry)`：TIMEOUT 形成时刻=`timeoutReadyAt 之后下一合格批次开始（含 fixed-delay 与当前批剩余耗时）+ leader 等待 + 实际 TIMEOUT 处理耗时`。两者均用 `max` 而非相加。以上均以调度器存活、无异常排队/积压为前提，不写裸 `≤10s` 或“下一扫描周期”承诺。积压公式仅约束首次权威处理完成时间，合法保留项单列、不计入排空；监控与测试使用同一公式。
10. **R7 与容量治理**：报告所述迟到旧结果误删竞态已由三重守卫排除（未决卡准入、整批结算、`DUPLICATE`），只补“他卡重建再 park + 迟到旧结果”回归测试，不新增 consumed 状态机；败方 `mark` 死 member 归容量治理（有界回收/保留/TTL），不做第二套消费事实。decided/claim/fence/ledger/idem 仍是恰好一次最终依据；重复通知、重复扫描、重复回灌不得重复驱动模型或工具。
11. **拓扑与资源**：单 Redis、单实例、Redis Cluster、多实例共用同一实现；禁止拓扑判断、会话亲和、限流器、无界 SCAN、无界 Lua、无界队列与新增线程池；同槽操作不得跨槽。真实 Redis Cluster 验收必须逐脚本记录 key/slot 并断言无 `CROSSSLOT`。

### 12.3 施工文件与唯一职责

| 文件 | 必改职责 |
|---|---|
| `.../run/StartupResumeRunner.java` | 启动就绪后异步执行一次 `recoverDue("startup")`；同一 `sweepExecutor` 使用 `scheduleWithFixedDelay(0,5s)` 执行 `recoverDue("periodic")`，上一批结束≥5s 后再下一批、无 back-to-back、无补跑；single-flight 跳过重叠并 WARN；executor 拒绝只 WARN、保留索引；保存并取消调度句柄，关闭后不提交。 |
| 新建或现有 `.../run/OrphanRecoveryService.java` | leader 5s、每批 legacy≤50+v2≤50（合计≤100，不足互补、无本地奇偶状态）、原始 `RecoveryMember` 识别后构造 `RecoveryKey`、legacy 迁移（Java `UUID.randomUUID()` 候选 + pending/run 同槽 Lua 缺失则写存在返回既有、先 v2 后清 legacy）、保留出口按 score 有界退避（活跃 lease=leaseExpiry、未决前端=expiresAt、临时/不可迁移/无法解析=10/30/60/300s cap300，不消耗 retry `INCR`）、身份重建、`convergeExpiredParkedFrontend`、真值表、`claimedBy` 精确 stale 判定、`TERMINAL`/`PARKED_CONSUMED` 清理、`retryDispatch`/score、耗尽仅幂等持久 `unconfirmed` 终帧+关流（彻底删除 `triggerResume` 旁路）、失败留痕的唯一实现。 |
| `.../run/RunStore.java` | v2 索引 `...:recovery:due:v2` 完整 member 与 10000 容量/TTL 单调 Lua（先 `ZSCORE`，仅新增超容量拒绝、既有 member 幂等更新允许；`newTTL<=0` 拒绝）；`listRecoveryDue` 返回 `RecoveryMember(index, rawMember, score)`；`ensureEventVersion` 同槽 Lua 缺失则写/存在返回既有；legacy 索引写点（save/touch/defer、`addRunIndexBestEffort`、`renewZsetIndexMember`、`isRecoveryCandidateDeferred`）TTL 只增不减；`pruneRecoveryMembers` 识别并保留 canonical JSON 新 member；所有保留出口改写下一 score（活跃 lease/未决前端/10-30-60-300s 退避）；legacy 迁移与先 v2 后删；`prepareRecoveryIndex` 失败关闭、有界回收、严格 pending/snapshot/decided/claim 读取；不新增第二份 run 事实，不新增第三索引。 |
| `.../gate/ConfirmGate.java` | latch 先 signal 再严格复核；统一 `retryDispatch`（`count>=6` 返回 tombstone 不再 INCR，且不得触发 `triggerResume`）；索引先行后写 pending/decision，`prepareRecoveryIndex` null/失败时禁止写 pending/成功回执/通知并返回 `UNAVAILABLE`/503；执行器饱和/派发失败保留索引；`claimedBy` 按第 12.4 节 active/completed/stale/UNKNOWN 真值表处理。 |
| `.../run/SseChatEmitter.java`（或等价终帧出口） | 重试耗尽唯一动作：幂等持久化非成功 `unconfirmed` 终帧并关流；终态吸收后不得出现 `done`/业务成功帧/模型或工具调用，重复扫描与迟到完成不产生第二终帧；落档失败保留索引并 ERROR；不得伪造成功。 |
| `.../config/AiProperties.java` | 扫描 `scheduleWithFixedDelay` 5s 固定值（若有配置，合法值必须 ≤5s，非法/过大回退 5s 并 WARN）；v2 容量 10000/TTL 48h 余量、保留退避 10/30/60/300s（cap300s）、共享 retry 6 次、本地 1024 上限，不设拓扑分支；不新增第三索引配置。 |
| `OrphanRecoveryServiceTest`、`RunStoreRecoveryIndexTest`、`RunStoreLegacyDrainTest`、`ConfirmGateResumeNotificationTest`、`LeaseRetryPolicyTest`、`SseChatEmitterUnresolvedTest` | 使用项目标准测试命令执行 RED→GREEN（可按方法/类/包/全量批量运行，记录实际范围并逐项检查失败/错误）；覆盖第 12.5 节任务 5 测试矩阵。 |

路径中的 `...` 与第 11 节相同，均指 `htax-tax-infrastructure/src/main/java/com/huawei/erp/htax/tax/infrastructure/configassistant/ai/`。

### 12.4 确定键、API 与处理规则

键与编码：

- 仅两个活跃索引：legacy `tax-config-assistant-ai:recovery:due`（存量旧格式，清空前由旧 2 分钟 sweep 与兼容扫描消费）；v2 `tax-config-assistant-ai:recovery:due:v2`（新格式，受控切换后唯一新增写入目标）。**不新增第三索引**。
- `RecoveryKey(tenantId,userId,runId,toolCallId,eventVersion)` 与 retryKey 使用同一 canonical JSON 字符串数组（`AiJsonUtils.OBJECT_MAPPER`，固定顺序 tenantId、userId、runId、toolCallId、eventVersion）；各字段非空、eventVersion 为 UUID 字符串；解析失败或字段非法 WARN 并保留原始 member（按 score 有界退避），不得在错误身份下读取或清理。`attemptId` 仅用于日志与清理本 attempt 本地在飞/重试状态，不进入 member/retryKey。
- retry 共享键：`tax-config-assistant-ai:resume:retry:` + canonical JSON（不含 fence）；同槽 Lua 原子 `INCR` 仅当 `count<6` 时自增并设置/单调延长 TTL，`count>=6` 直接返回 tombstone 且不自增。
- leader：`tax-config-assistant-ai:resume:sweep:leader`，`SET NX PX 5000`。

```java
public final class OrphanRecoveryService {
    public void recoverDue(String reason); // startup|periodic：leader→legacy≤50+v2≤50→逐项(原始member识别→身份重建→迁移/超时承接→真值表→派发/清理/score退避)
}

public enum RecoveryIndex { LEGACY, V2 }
public record RecoveryMember(RecoveryIndex index, String rawMember, double score) {}

public final class RunStore {
    public RecoveryIndexMark prepareRecoveryIndex(RecoveryKey key, long dueAtMs, long runDeadlineMs); // 失败返回 null/UNAVAILABLE 语义，调用方不得写 pending
    public void markRecoveryDue(RecoveryKey key, String attemptId, long dueAtMs, long runDeadlineMs);  // v2: ZSCORE→容量(仅新增)→ZADD→PEXPIRE(newTTL<=0拒绝)→确认member存在
    public void removeRecoveryDue(RecoveryKey key, RecoveryCleanupCause cause, String currentFence, String expectedEventVersion);
    public List<RecoveryMember> listRecoveryDue(RecoveryIndex index, long nowMs, int limit); // 返回原始member，limit 1..100，不得返回null或丢弃
    public String ensureEventVersion(String tenantId, String userId, String runId, String toolCallId, UUID candidate); // pending/run同槽Lua：缺失则写candidate，存在返回既有
    public DeferResult deferMember(RecoveryIndex index, String rawMember, double expectedScore, long nextScore); // 同键Lua：先ZSCORE，XX且仅当当前score==expectedScore且nextScore>当前score才更新，TTL单调；member不存在返回未更新，禁止复活/覆盖新score
    public RecoveryLegacyDrainResult drainLegacyMember(RecoveryMember member, long nowMs); // 严格读→确保eventVersion→v2→清legacy
}
```

实现约束：

1. `markRecoveryDue`/`prepareRecoveryIndex` 必须在 pending/decision 写入前执行：**legacy 与 v2 的所有 mark/prepare Lua 均先计算 `ttlCandidate=runDeadlineMs+48h`、`newTTL=max(当前 PTTL, ttlCandidate-now)`（PTTL=-2 按 0、PTTL=-1 按 candidate），并先拒绝 `newTTL<=0`**；v2 Lua 先 `ZSCORE`，仅新增 member 且 `ZCARD>=10000` 拒绝，既有 member 幂等更新允许；随后 `ZADD`（score=下一次权威复核时间）与 `PEXPIRE`；`newTTL<=0`、脚本失败或容量满一律返回 `UNAVAILABLE`/`ERROR`，**不得写 pending/decision/回执/通知**（空 legacy 或空 v2 + 过期 deadline 反例同样拒绝），不得删 legacy/清成员，成功返回前同一 Lua 内确认目标 member 仍存在。`prepareRecoveryIndex` 返回 `null` 时任何调用方不得继续写 pending/decision/回执/通知。禁止跨槽 Lua/事务；已终态不写；`attemptId` 不作索引删除条件。
2. 容量治理：容量满时先仅按 `TERMINAL`/`PARKED_CONSUMED` 做有界回收（每批 ≤100，严格读取成功才删），仍满则 503，不驱逐活跃项、不绕过索引；`pruneRecoveryMembers` 必须识别并保留 canonical JSON 新 member，只清理旧格式。
3. `removeRecoveryDue` 只允许两种原因：`TERMINAL`——权威 run 已终态或 `EXPIRED`，凭完整 member 直接 `ZREM`，不要求当前 fence；`PARKED_CONSUMED`——当前 fence 与 eventVersion 严格匹配，严格读取确认旧结果已消费、`RunSnapshot.SUSPENDED` 且存在新未决卡。旧 fence/旧事件不得删除新 eventVersion；接管开始、任务提交、模型启动、通知发布、pending 写失败或任何异常都不等于清理成功；除此之外一律保留，不得以 attempt 成败或“缺失事实”为由删除；原 attempt 只可按 attemptId 清理自身本地在飞/重试状态。
4. `listRecoveryDue` 与原始 member：返回 `RecoveryMember(index, rawMember, score)`，逐项识别格式后才构造 `RecoveryKey`；解析失败项保留原始 member 并按第 6 项退避；legacy 缺字段项进入迁移；不得在 list 阶段 parse 为 `null` 丢弃或让坏 member 阻塞后续读取。
5. legacy 迁移：缺 `eventVersion` 时用 Java `UUID.randomUUID()` 生成候选，经 `ensureEventVersion` 的 pending/run 同槽 Lua“缺失则写、存在返回既有”，持久化返回值（两实例并发补写同一旧 pending 必须得到同一 UUID）；缺 `toolCallId` 从唯一 pending 确认；无法唯一确认或读取失败保留 legacy 并按 10/30/60/300s（cap300s）退避 score、WARN、不 `INCR`；确认后先执行 v2 Lua（含 `newTTL<=0` 拒绝与容量规则），成功后再 `ZREM` legacy；两者之间崩溃或 `ZREM` 失败允许同 eventVersion 在两类并存并重试清理，decided/claim/fence/idem 保证幂等、不得丢失、至少一份索引存在；v2 写入失败保留 legacy 并 ERROR；过期 `runDeadline` 走权威终态/生命周期处理，不按成功迁移清理 legacy。
6. 保留出口与 score 退避：所有保留/等待路径必须改写**下一次复核 score**，不得以原 score 留在队首；`deferMember` 必须为同一单键 Lua：先 `ZSCORE` 读取当前 score，使用 `ZADD XX` 且仅当当前 score 等于 `expectedScore` 且 `nextScore>当前 score`（允许的预期后移）才更新 score，并单调延长 TTL；member 已不存在时返回未更新（禁止普通 `ZADD` 复活），由调用方按权威状态决定是否重建；旧 defer 晚到或并发 defer 不得覆盖更新的 score，不得把已由迁移/终态 `ZREM` 的 member 复活；不消耗 retry `INCR`：
   - 活跃 lease（run lease 有效）→ `nextScore = leaseExpiry`；
   - 未决前端等待 `expiresAt` → `nextScore = pending.expiresAt`（缺失则 `now+60s`）；
   - 临时读取失败、不可迁移、无法解析、未知状态 → 10/30/60/300s 有界退避（cap 300s），WARN；
   - 100 条不可处理/不可迁移 + 1 条可处理时，前者按退避离开队首，后者在后续批次被实际处理；活跃容量满仍返回失败/503 并告警，不静默删除、不挤掉活跃项。
7. 超时承接：每项在进入真值表前调用 `convergeExpiredParkedFrontend(run,pending,lease,fence,now)`，依据 pending `expiresAt`、lease、fence 幂等形成 `TIMEOUT` 结构化结果（写 decided/guard/结果事实；写失败保留索引并退避 WARN/ERROR，不得当成成功）；形成后进入同一真值表；不新增第二调度器。
8. 唯一可消费谓词 `isConsumable(run,pending,decided,claim,ledger,idem)`：由 latch、通知、本地 retry 与共享扫描共同调用；`decided guard` 与 run 快照必须同时有效，任一读取失败即不可消费并保留退避。真值表：
   - 未决 `PENDING`/`PENDING_UNRESOLVED` → 不驱动（仅超时承接命中后转 `TIMEOUT` 才可消费）并退避至 `expiresAt`；`FRONTEND_RESULT`/`FRONTEND_CANCELLED` → 仅 `continuationId` 为空或已 stale 才可驱动，指向仍活跃未决卡时视为旧结果已消费、不驱动；HITL 决策 → `decided` 存在且为允许值（APPROVED/REJECTED）才可驱动。
   - `claimedBy` 真值表：已完成 `ledger`/`idem` → 不驱动；`claimedEpoch`/`claimedAtMs` 缺失或读取失败 → **UNKNOWN**，保留并 defer，不猜 active/stale；epoch/fence 与当前不匹配（旧 epoch/异 fence）**不得按旧 claim 直接执行**，但必须转入**当前权威 lease/fence** 复核：当前 lease 活跃→defer 到 lease expiry；当前 lease 缺失或已过期→旧 claim 判 **stale**，仅调用一次 `acquireFenced`，新 fence 接管恰好一次；epoch/fence 匹配且任务未完成、关联 run lease 已过期且 Redis `TIME >= claimedAtMs + 当前 run.lease.ttl` → **stale**，可按 RUNNING 到期规则 `acquireFenced` 一次；关联 lease 有效或未到 `claimedAtMs+lease.ttl` 均判 **active**，不驱动并 defer 到 lease expiry/claim 到期点；mismatch 本身不得成为永久保留原因。
   - `RunSnapshot.SUSPENDED` 且 `isConsumable` 为真：调用 `triggerResume(runId,false,true)`（`retryDispatch` 允许的驱动路径，不含耗尽后旁路）；`PARKED` 定义为 `RunSnapshot.SUSPENDED` 且存在新未决卡、旧结果已消费：按 `PARKED_CONSUMED` 清理，不得再次驱动。
   - `RUNNING`：严格读取权威 lease/fence；活跃 lease 不抢占，只将 score 推迟到 lease expiry（不 `INCR`），不得以“即将到期”为由提前 `acquireFenced`；确认到期后只调用一次 `acquireFenced`，成功才把取得的 lease/fence 传入续跑链，未抢到或异 fence 保留索引并退避，下一批处理；成功接管时间口径见第 12.2 节第 9 项；lease/fence 读取失败保留索引并 10/30/60/300s 退避。
   - 超时/过期：不得按 `>1h` snapshot 年龄对 `SUSPENDED`/HITL 统一 `EXPIRED`；只有 stale `RUNNING` 按权威活动时间（`turnStartedAtMs`/`createdAtMs`）调用 `ResumeService.expire(conversationId,runId)` 并确认真实迁移为 `EXPIRED`；用户 `>1h` 确认且凭据有效仍可续跑。真实终态/`EXPIRED` 按 `TERMINAL` 以完整 member 清理，不要求当前 fence。
   - 其他状态（缺失/未知事实、RUNNING 活跃、读取未知、空 Lua 结果、处理失败、解析失败、retry 耗尽且不可消费）：保留索引并按第 6 项退避，不伪造成功、不触发工具，WARN/ERROR 留痕。
9. retry/score/耗尽：score 是下一次权威复核时间；健康运行或 `HELD_ELSEWHERE` 不 `INCR`；活跃 lease 仅把 score 推迟到 lease expiry（不 `INCR`）；只有扫描实际 `acquireFenced` 后派发失败才消耗共享 6 次预算（`count<6` 时 `INCR`，第 n 次失败 score=`now+delay[n]`，时点 2/4/6/8/10/12s）；`count>=6` 时 Lua 直接返回 tombstone，不再 `INCR`、不再创建 retry 链。**耗尽后彻底删除 `triggerResume` 旁路**：唯一动作是幂等持久化非成功 `unconfirmed` 终帧、关流并按真值表清理；终态吸收后重复扫描/迟到完成不得产生第二终帧、`done`、业务成功帧或任何模型/工具调用；发送/落档失败保留索引并 ERROR，后续只重试收流，不再 `INCR`、不再驱动模型，计数保持 6，不得出现 8/9/10。正常通知秒级路径不变。
10. decided guard、执行 claim、fence、ledger、idem 仍是恰好一次的最终依据；恢复扫描和通知只提供触发，不直接执行结果载荷。条件清理前必须严格复核完成事实；空 Lua 结果、脚本失败、解析失败一律拒写并保留索引。监控指标必须区分“伪造业务成功终帧=0”与“真实 `unconfirmed` 终帧按实际计数”。

### 12.5 六个施工任务

> 每项测试必须先证明旧行为失败（RED）再修生产并复跑（GREEN）；使用项目标准测试命令执行，可按方法/类/包/全量批量运行，记录实际执行范围并逐项检查失败/错误。施工对象为 htax 现有未提交第六/七项实现，以下为必须修正项。**任务 1–4 属于同一个待发布完整实现，必须全部完成并通过任务 5 单点/故障注入与任务 6 的 20 次真实 Cluster 滚动验收后，才进入生产发布。**

#### 任务 1：兼容写扫与回滚保护（生产阶段 1 唯一内容）

- 文件：`.../run/RunStore.java`、`.../run/StartupResumeRunner.java`、`.../gate/ConfirmGate.java`、`.../config/AiProperties.java`。
- 接口/行为：
  1. 所有旧索引写点（save/touch/defer、`addRunIndexBestEffort`、`renewZsetIndexMember`、`isRecoveryCandidateDeferred`）的 `PEXPIRE` 改为同槽 Lua 只增不减：`newTTL=max(当前 PTTL, runDeadlineMs+48h-now)`，不得再用无条件约 26h 覆盖；legacy 与 v2 的所有 mark/prepare Lua 均先拒绝 `newTTL<=0`（失败不写 pending/decision/回执/通知、不删 legacy，成功前确认 member 存在）。
  2. 生产阶段 1 只做兼容写者替换：先兼容版本 canary 再全量替换；继续 legacy 写扫（写入仍写 legacy，扫描仍消费 legacy；兼容扫描支持原始 member 识别），**仍不写 v2、不开启 v2 扫描**；单一受控切换开关同时控制“写入目标切换到 v2”和“开启 v2 扫描”，二者不可分离，任何时刻不得 v2 只写不扫。
  3. 旧 `pruneRecoveryMembers` 先解析 member：canonical JSON 新 member 必须保留；旧格式仅在严格读取确认终态/可清时删除，无法确认保留。
  4. `prepareRecoveryIndex` 返回 `null` 或任何 `markRecoveryDue` 失败时，所有 decision/frontend/cancel 回灌禁止写 pending、禁止成功回执/通知，返回真实 `UNAVAILABLE`/503；不得 `tryApplyDecision`。
  5. 容量满先仅按 `TERMINAL`/`PARKED_CONSUMED` 有界回收（≤100/拍、严格读取成功才删），仍满 503，不驱逐活跃项、不绕过索引。
- RED→GREEN 测试（项目标准命令，可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误）：`writePointsNeverShortenIndexTtl`、`pruneKeepsCanonicalMember`、`compatStageWritesLegacyOnlyNotV2`、`singleSwitchEnablesV2WriteAndScanAtomically`、`prepareNullBlocksPendingReceiptNotify`、`markFailureBlocksPendingAndReturns503`、`capacityFullReclaimsOnlyTerminalOrParkedThen503`、`rollbackCompatPruneKeepsNewMember`、`reonlineRebuildsFromAuthorityBounded`、`emptyLegacyExpiredDeadlineMarkRejected`。
- 通过标准：阶段 1 期间不出现任何 v2 写入/扫描；旧写点 PTTL 单调不减；无身份/索引失败零 pending、零回执、零通知；回滚到兼容版本后新 member 不被删，再上线按权威状态有界重建且不伪造完成。

#### 任务 2：legacy/v2 索引、原始 member 与公平迁移

- 文件：`.../run/RunStore.java`、`.../run/OrphanRecoveryService.java`、`.../run/StartupResumeRunner.java`、`.../config/AiProperties.java`。
- 接口/行为：
  1. v2 索引容量 10000、canonical JSON member、单次 Lua：先 `ZSCORE`（仅新增 member 且 `ZCARD>=10000` 拒绝，既有 member 幂等更新允许）→ `ZADD` → `PEXPIRE`（`newTTL<=0` 先拒绝；成功后同 Lua 确认 member 存在）；`listRecoveryDue(index, now, limit)` 返回原始 `RecoveryMember(index, rawMember, score)`，不得在 list 阶段因 parse 失败返回 `null` 或丢弃。
  2. 每批 legacy ≤50 + v2 ≤50，合计 ≤100；一类不足 50 由另一类补足；本批新到 member 留待下一批；不保存本地奇偶/上一批状态；两类均非空且 leader 换实例仍公平。leader 5s 仍保留，legacy 旧 2 分钟 sweep 保留至 `ZCARD=0`。
  3. legacy 迁移：逐项严格读 snapshot/pending/decided/claim；缺 `eventVersion` 由 Java `UUID.randomUUID()` 生成候选，经 pending/run 同槽 Lua“缺失则写、存在返回既有”并持久化返回值（两实例并发得到同一 UUID）；缺 `toolCallId` 从唯一 pending 确认；无法唯一确认/读取失败保留 legacy 并按 10/30/60/300s（cap300s）退避 score、WARN、不 `INCR`；确认后先 v2 Lua 成功再 `ZREM` legacy；崩溃并存重复处理幂等、不丢、至少一份索引存在；v2 满/TTL 非正保留 legacy 并 ERROR；过期 deadline 走权威终态/生命周期，不按成功迁移清理。
  4. 原始无法解析/不可迁移/未知 member 保留在所属 legacy 或 v2 索引（不新增第三索引/不删除），按 score 退避（10/30/60/300s cap300s，WARN，不消耗 retry `INCR`）；活跃容量满仍失败关闭并告警，不静默删除。
  5. 全量兼容版本就绪后，才通过任务 1 的同一受控开关同时开启 v2 写入与 v2 扫描；不存在 v2 只写不扫。
- RED→GREEN 测试（项目标准命令，可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误）：`listReturnsRawRecoveryMemberWithoutDroppingBadEntry`、`legacyFiftyPlusV2FiftyFairnessAcrossLeaderChangeAndSameSlot`、`hundredUnprocessablePlusOneProcessableProcessedLater`、`hundredLegacyPlusOneV2Processed`、`mixedTtlOnlyIncreases`、`legacyMissingEventVersionTwoInstancesSameUuid`、`expiredDeadlineNotMigratedOrCleared`、`v2NewTtlNonPositiveRejectedKeepsLegacy`、`v2CapacityFullAllowsExistingMemberIdempotentUpdate`、`crashAfterV2AddBeforeLegacyRemoveKeepsAtLeastOneIndex`、`legacyRemoveFailureRetryIdempotent`、`deferWritesNextScoreNoRetryIncrement`、`legacySweepStopsAfterLegacyEmpty`。
- 通过标准：100 条不可迁移/不可解析 + 1 条可处理在后续批次实际处理；legacy/v2 50/50 公平不依赖本地状态；并发补写 UUID 一致；空 v2+过期 deadline 不删 legacy；v2=10000 时既有 member 幂等更新成功且容量不增；迁移崩溃/remove 失败至少一份索引存在、不重驱。

#### 任务 3：恢复、TIMEOUT 承接、过期、stale claim 与耗尽终帧

- 文件：`.../run/OrphanRecoveryService.java`、`.../gate/ConfirmGate.java`、`.../run/SseChatEmitter.java`（或等价终帧出口）、`.../run/RunStore.java`、`.../ResumeService`（或等价 expire/终帧权威实现）、`.../run/CancelledRunFinalizer.java`（如涉及收流）。
- 接口/行为：
  1. 同一 `recoverDue` 在真值表前调用 `convergeExpiredParkedFrontend`：依据 pending `expiresAt`、lease、fence 幂等形成 `TIMEOUT` 结构化结果（写 decided/guard/结果事实，失败保留索引并退避 WARN/ERROR），再进入同一真值表；不新增第二调度器。
  2. 取消 `>1h` snapshot 年龄对 `SUSPENDED`/HITL 的统一 `EXPIRED`；仅 stale `RUNNING` 按权威活动时间调用 expire 并确认真实 `EXPIRED`；用户 `>1h` 确认且凭据有效仍可续跑。
  3. `claimedBy` 按第 12.4 节精确真值表：completed（ledger/idem）不驱动；`claimedEpoch`/`claimedAtMs` 缺失/读取失败=UNKNOWN 保留 defer；旧 epoch/异 fence 不得按旧 claim 直接执行，但转入当前权威 lease/fence 复核：当前 lease 活跃则 defer 到 lease expiry，当前 lease 缺失/过期则旧 claim 判 stale 并仅一次 `acquireFenced` 由新 fence 接管恰好一次；epoch/fence 匹配且未完成、run lease 已过期且 Redis `TIME>=claimedAtMs+当前 run.lease.ttl` 才 stale 可接管；lease 有效或未到期均 active；mismatch 不得永久保留。
  4. 重试耗尽彻底删除 `triggerResume` 旁路，唯一动作是幂等持久化非成功 `unconfirmed` 终帧、关流并按真值表清理；终态吸收后重复扫描/迟到完成无第二终帧、无 `done`/成功帧/模型工具调用；落档失败保留索引、ERROR、不无界重试。
  5. R7 只补“他卡重建再 park + 迟到旧结果”回归，不新增 consumed 状态机。
- RED→GREEN 测试（项目标准命令，可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误）：`suspendedHitlOlderThanOneHourNotExpiredAndLateConfirmResumes`、`staleRunningOlderThanOneHourExpiresByAuthority`、`podDeathTimeoutConvergedByScanNotImmediate`、`timeoutBoundIncludesPendingExpiresAtAndLeaseRemaining`、`timeoutConvergenceIdempotentAndSingleScheduler`、`claimedByActiveCompletedStaleUnknown`、`staleClaimExactBoundaryByRedisTimeAndLeaseTtl`、`staleClaimOldEpochOrForeignFenceNotDirectlyDrivenButTakeoverAfterLeaseExpiry`（同时断言旧 claim 不直接驱动、当前 lease 活跃时 defer、lease 到期/缺失后新 fence 接管恰好一次）、`staleClaimMissingFieldsUnknownDeferred`、`exhaustedRetryEmitsSingleUnconfirmedTerminalAndCloses`、`exhaustedNoTriggerResumeNoSecondTerminalNoDone`、`terminalArchiveFailureKeepsIndexAndErrors`、`r7RebuiltOtherCardThenLateOldResultNoDuplicate`。
- 通过标准：`>1h` 的 `SUSPENDED`/HITL 保留且用户确认可续跑；TIMEOUT 只在 pending expiresAt 与 lease 均到期后形成且幂等；stale claim 恰好到期/旧 epoch/异 fence/缺字段均按真值表；耗尽后无 `triggerResume`、无第二终帧、无成功帧/模型调用，终态吸收。

#### 任务 4：retry、score 与调度时间口径

- 文件：`.../run/OrphanRecoveryService.java`、`.../run/StartupResumeRunner.java`、`.../run/RunStore.java`、`.../gate/ConfirmGate.java`、`.../config/AiProperties.java`。
- 接口/行为：
  1. score=下一次权威复核时间；健康运行与 `HELD_ELSEWHERE` 不 `INCR`；活跃 lease 仅将 score 推迟到 lease expiry（不 `INCR`）；所有保留出口按第 12.4 节第 6 项写下一 score（活跃 lease=leaseExpiry；未决前端=expiresAt 缺失 now+60s；临时/不可迁移/无法解析=10/30/60/300s cap300），不消耗 retry `INCR`、不原 score 留队首。
  2. 只有扫描实际 `acquireFenced` 后派发失败才消耗共享 6 次预算（`count<6` 时 `INCR`，失败时点 2/4/6/8/10/12s 设置下一 score）；`count>=6` 返回 tombstone 且不再 `INCR`；耗尽后无 8/9/10、无 `triggerResume`；正常通知秒级路径不变。
  3. 调度为 `scheduleWithFixedDelay(初始 0, 5s)`；启动装配完成后异步立即 `recoverDue("startup")`；上一批结束≥5s 才下一批，无 back-to-back、无补跑；single-flight 跳过并 WARN；executor 拒绝 WARN 保索引；关闭取消句柄不再提交。
  4. 时间口径按第 12.2 节第 9 项：t0=第一批开始，N 批发现/首次处理完成=`Σ各批耗时+(批次数-1)×5s`；无积压发现=`启动/当前批结束+下一合格批次开始（含 fixed-delay 5s 与当前批剩余耗时）+实际读取`；`takeoverReadyAt=max(now,runLeaseExpiry)`，成功接管=`takeoverReadyAt 后下一合格批次开始+leader等待+实际取租/身份重建/派发`；`timeoutReadyAt=max(pendingExpiresAt,runLeaseExpiry)`，TIMEOUT=`timeoutReadyAt 后下一合格批次开始+leader等待+实际 TIMEOUT 处理`；两者用 max 不相加；适用条件为调度器存活、无异常排队/积压；不写裸 `≤10s`。
- RED→GREEN 测试（项目标准命令，可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误）：`healthyAndHeldElsewhereDoNotIncrementRetry`、`activeLeaseDefersScoreToLeaseExpiryWithoutIncrement`、`allRetentionExitsWriteNextScoreNotHead`、`deferMemberConditionalNoResurrectNoRegression`、`unparseableDeferBackoff10_30_60_300Cap300NoIncrement`、`dispatchFailureConsumesSharedRetryUpToSix`、`exhaustedCountStaysSixNeverIncrementsToEightNineTen`、`tombstoneHasNoTriggerResumePath`、`longBatchNextStartAtLeastFiveSecondsAfterEnd`、`startupScanRunsImmediatelyAsyncBeforePeriodic`、`leaderLossStopsBatchAndNextBatchReelects`、`executorRejectWarnsAndKeepsIndex`、`timeBoundFormulaUsesFirstBatchT0AndBatchCountMinusOne`、`takeoverReadyAtAndTimeoutReadyAtUseMaxAndNextEligibleBatch`。
- 通过标准：健康/持有租约不消耗预算；保留出口均离开队首；耗尽计数恒为 6；长批无 back-to-back；启动即扫；时间公式与监控一致且无裸 10s。

#### 任务 5：单点测试矩阵（项目标准测试命令；可按方法/类/包/全量批量执行，记录实际范围并逐项检查失败/错误）

必须覆盖且全部 RED→GREEN：
1. `hundredUnprocessablePlusOneProcessableProcessedLater`：100 条不可处理（不可迁移/不可解析/永久保留）+ 1 条可处理，前者按 score 退避离开队首，后者在后续批次实际处理；同样覆盖 100 条永久保留 v2 + 1 条可消费 v2。
2. `hundredLegacyPlusOneNewBothProcessed`：100 旧 + 1 新按 50/50 配额公平，两类均非空且 leader 换实例/连续同槽仍公平；第 101 条下一批实际处理。
3. `mixedTtlOnlyIncreases`：save/touch/defer/mark 混合写 PTTL 只增不减，不出现 26h 覆盖 49h。
4. `legacyMissingEventVersionTwoInstancesSameUuid`：旧 pending 无 eventVersion，两实例并发 `UUID.randomUUID()` 候选经同槽 Lua 缺失则写/存在返回既有，最终 eventVersion 完全相同、重试沿用同一 UUID。
5. `expiredDeadlineNotMigratedOrCleared`：空 v2 + `runDeadlineMs+48h-now<=0`，Lua 拒绝 `newTTL<=0`，legacy 保留且无 pending 孤儿；过期 deadline 走权威生命周期。
6. `crashAndRemoveFailureKeepAtLeastOneIndex`：含 v2 add 后 legacy remove 前崩溃、legacy remove 失败重试、重复处理不驱重，至少一份索引存在、幂等清理精确匹配。
7. `v2CapacityFullAllowsExistingMemberIdempotentUpdate`：v2=10000 时既有 member 的 score/TTL 更新成功且容量不增；新增第 10001 个拒绝且不写 pending。
8. `v2NewTtlNonPositiveRejected` + `emptyLegacyExpiredDeadlineMarkRejected`：legacy 与 v2 的 mark/prepare Lua 均先拒绝 `newTTL<=0`，不写 pending/decision/回执/通知、不删 legacy/不写 v2；空 legacy + 过期 deadline 的阶段 1 mark 反例同样拒绝且无 pending 孤儿；成功前同 Lua 确认 member 存在。
9. `listReturnsRawRecoveryMemberWithoutDroppingBadEntry`：`listRecoveryDue` 返回原始 `RecoveryMember`，坏 member 不丢弃不阻塞后续。
10. `deferWritesNextScoreNoRetryIncrement` + `deferMemberConditionalNoResurrectNoRegression`：所有保留出口（活跃 lease、未决前端 expiresAt/缺失 now+60s、临时/不可迁移/无法解析 10/30/60/300s cap300）写下一 score、不 `INCR`、不留原 score 队首；`deferMember` 同键 Lua `ZSCORE`+`ZADD XX`，仅 `expectedScore` 匹配且 `nextScore>当前score` 才更新、TTL 单调；member 不存在返回未更新不复活；defer 与 `ZREM`/迁移并发、旧 defer 晚于新 score 均不复活、不回退。
11. `singleSwitchEnablesV2WriteAndScanAtomically`：兼容阶段仅 legacy 写扫不写 v2；受控切换同时开 v2 写与扫；无“v2 只写不扫”状态。
12. `stage1KillPodThenSwitchV2BoundedTakeover`：阶段 1 杀持租 pod 后切换 v2，v2 member 有界接管。
13. `suspendedHitlOlderThanOneHourNotExpiredAndLateConfirmResumes` + `staleRunningOlderThanOneHourExpiresByAuthority`。
14. `podDeathTimeoutConvergedByScanNotImmediate` + `timeoutBoundIncludesPendingExpiresAtAndLeaseRemaining` + `timeoutConvergenceIdempotentAndSingleScheduler`：TIMEOUT 只在 pending expiresAt 与 lease 均到期后形成，由同一 `recoverDue` 幂等形成。
15. `claimedByActiveCompletedStaleUnknown`：含恰好到期、到期前后、旧 epoch、异 fence、缺 `claimedEpoch`/`claimedAtMs`、读取失败=UNKNOWN 保留 defer；旧 epoch/异 fence 同时断言不直接驱动、当前 lease 活跃时 defer、lease 到期或缺失后仅一次 `acquireFenced` 由新 fence 接管恰好一次。
16. `v2Capacity10000PlusOne`：10000+1 并发不超容量；满时有界回收 `TERMINAL`/`PARKED_CONSUMED`，仍满 503。
17. `prepareNullNoIdentityBlocksAllWrites`：无身份/索引失败时 decision/frontend/cancel 禁写 pending、无成功回执/通知，真实 `UNAVAILABLE`。
18. `rollbackCompatAndReonlineRebuild` + `rollbackWithV2DueAndLeaseHolderDeathTakesOverBounded`：回滚先停 v2 新写切回 legacy，保持 v2 扫描并按有界批次 drain 至 v2 `ZCARD=0` 后才停扫；drain 失败或仍非空必须继续扫描并告警；v2 仍有 due 且持租 pod 死亡时，无需再次上线/用户刷新，由仍运行的 v2 扫描在 `takeoverReadyAt=max(now,runLeaseExpiry)` 后下一合格批次有界接管；prune 保留新 JSON；再上线有界权威复核/重建，不伪造完成。
19. `exhaustedCountStaysSixAndEmitsSingleUnconfirmedTerminal`：6 次耗尽后重复扫描/派发失败/迟到完成不再 `INCR`（无 8/9/10）、无 `triggerResume`、无第二终帧、无 `done`/成功帧/模型工具调用；发持久 `unconfirmed` 终帧并关流；落档失败保留索引/ERROR。
20. `longBatchNoBackToBack` + `timeBoundFormulaUsesFirstBatchT0` + `takeoverReadyAtAndTimeoutReadyAtUseMaxAndNextEligibleBatch`：长批结束到下一批开始 ≥5s（含 fixed-delay 5s 与当前批剩余耗时）、无补跑；`startup` 先于首个周期异步执行；时间公式按第一批开始 t0 与 `(批次数-1)×5s`；`takeoverReadyAt=max(now,runLeaseExpiry)`、`timeoutReadyAt=max(pendingExpiresAt,runLeaseExpiry)`，接管/TIMEOUT 均为 readyAt 之后下一合格批次开始+leader 等待+实际处理，二者用 max 不相加。
21. `r7RebuiltOtherCardThenLateOldResult`：他卡重建再 park + 迟到旧结果，三重守卫阻断误删，无重复驱动，不引入 consumed 状态机。
22. `retryScoreSemantics`：健康/`HELD_ELSEWHERE` 不 `INCR`，活跃 lease 只推迟 score；仅实际 `acquireFenced` 后派发失败消耗 6 次（2/4/6/8/10/12s）。
23. `legacyEmptyStopsOldSweep`：legacy `ZCARD=0` 后旧 2 分钟 sweep 退出，v2 独立运行。

#### 任务 6：20 次真实 Redis Cluster 滚动与发布顺序

- **发布前置与唯一顺序（C1/C2/I-5）**：任务 1–4 是同一个待发布完整实现，不得拆分先上扫描器；任务 5 单点测试、故障注入与下述 20 次真实 Redis Cluster 多实例受控滚动必须先在测试环境全部通过。生产发布顺序唯一固定：**测试环境全部验收 → 兼容版本 canary → 兼容版本全量替换 → 受控开启 v2 写扫 → 全量观察**；不得在全量替换或受控切换之后再安排 canary。
  1. **兼容版本 canary → 全量替换**：先 canary 兼容版本（TTL 只增、`pruneRecoveryMembers` 保护新 member、失败关闭、容量回收、legacy mark 拒绝 `newTTL<=0`），通过后全量替换所有实例；期间继续 legacy 写扫，不写 v2、不开启 v2 扫描；含“兼容阶段杀持租 pod → 受控切换 v2 → 有界接管”的切换验收。
  2. **受控开启 v2 写扫**：确认全量替换后，在**同一受控切换**中停止 legacy 新写并同时开启 v2 写入与 v2 扫描（同一开关，不可分离），旧 2 分钟 sweep 保留至 legacy 清空后移除。任何时刻不得出现 v2 只写不扫。
  3. **全量观察**：观察无异常后进入稳态；回滚只能回到兼容版本并按第 12.6 节保持 v2 扫描直至 v2 `ZCARD=0`。
- **20 次受控滚动**必须在**真实 Redis Cluster、多实例拓扑**执行，逐脚本记录所操作的 key 与 slot 并断言无 `CROSSSLOT`（含 legacy/v2 索引、retry 键、leader、pending/run 同槽 Lua）。矩阵至少覆盖：非持租实例先落库、结果落库后通知前杀 pod、retry 中实例被杀、leader 持锁死亡/换实例、100 旧 +1 新、100 不可处理 +1 可处理、legacy 50+v2 50 公平、100 个永久保留 v2 +1 可消费、混合 TTL、legacy 迁移崩溃（v2 add 后 remove 前）与 remove 失败重试、`newTTL<=0` 空 v2 反例、容量 10000+1 含既有 member 幂等更新、无身份、`>1h` HITL 确认续跑、stale RUNNING 过期、claimedBy 恰好到期/旧 epoch/异 fence/缺字段、pod 死亡后 TIMEOUT（pending expiresAt/lease 未到期时不提前形成）、耗尽计数不增且只发单条 `unconfirmed` 终帧并关流、阶段 1 杀 pod 后切换 v2 有界接管、回滚时 v2 仍有 due + 持租 pod 死亡无需再次上线/刷新即有界接管、回滚 drain 失败保持 v2 扫描并告警、回滚兼容版本再上线、R7 回归。
- 每轮读取真实 Redis：`...:recovery:due` 与 `...:recovery:due:v2` 的 member/`ZCARD`/`PTTL`、`tax-config-assistant-ai:resume:sweep:leader`、retry 键、run/pending/decided/claim/ledger 与 post 状态；记录结果落库→发现/开始处理、就绪→成功接管（按第 12.2 节第 9 项：`takeoverReadyAt=max(now,runLeaseExpiry)` 之后下一合格批次开始（含 fixed-delay 5s 与当前批剩余耗时）+leader 等待+实际取租/身份重建/派发）、接管→真实 `PARKED`/终态、TIMEOUT 形成（`timeoutReadyAt=max(pendingExpiresAt,runLeaseExpiry)` 之后下一合格批次开始（含 fixed-delay 与当前批剩余）+leader 等待+实际 TIMEOUT 处理，max 不相加）、legacy 消化计数、v2 计数、score 退避原因与次数（活跃 lease/未决前端/10-30-60-300s）、共享 retry 最大计数（必须 ≤6）、终帧是否 `unconfirmed`（按实际计数，伪造业务成功终帧必须为 0）、WARN/ERROR 逐条分析。
- 通过标准：无重复任务/作业/卡片/模型调用/工具执行/双驱动；无 lost member、无 pending 已存在而索引缺失；计数不出现 8/9/10；无 back-to-back；无 `CROSSSLOT`；至少一份索引存在；legacy 最终清零且旧 sweep 退出；v2 无只写不扫时段；库内无无 TTL 索引；保留 300 轮稳态零异常结果。

### 12.6 监控与回滚

监控必须包含：`recoverDue("startup"/"periodic")` 执行；`scheduleWithFixedDelay` 5s 周期、单飞跳过与长批间隔（上一批结束到下一批开始 ≥5s、无 back-to-back）；executor 拒绝；leader 5s 获取失败/过期/token 被替换/换实例；legacy `tax-config-assistant-ai:recovery:due` 与 v2 `...:recovery:due:v2` 的 `ZCARD` 与 `PTTL`（只增）；每批 legacy≤50/v2≤50 与实际总数、不足互补计数；原始 member 解析失败/不可迁移/未知保留计数与 score 退避分布（活跃 lease=leaseExpiry、未决前端=expiresAt/缺失 now+60s、临时/不可迁移/无法解析=10/30/60/300s cap300）、是否出现原 score 留队首；legacy 每批消化数、eventVersion 补写数与并发补写一致数、崩溃并存重复处理数、remove 失败重试数；`listRecoveryDue` 原始返回与坏 member 不阻塞计数；mark Lua `ZSCORE` 既有 member 幂等更新数、仅新增超容量拒绝数、`newTTL<=0` 拒绝数；单批数量与积压期望 `Σ各批耗时+(批次数-1)×5s`（t0=第一批开始）及`takeoverReadyAt=max(now,runLeaseExpiry)`、`timeoutReadyAt=max(pendingExpiresAt,runLeaseExpiry)` 之后下一合格批次开始（含 fixed-delay 5s 与当前批剩余耗时）+leader 等待+实际处理，max 不相加；回滚期间 v2 仍写/扫状态、v2 drain 至 `ZCARD=0` 计数、drain 失败保持扫描告警数；合法保留项数量与原因；每 member 首次权威处理完成时间与最终索引清理时间；`convergeExpiredParkedFrontend` 形成 `TIMEOUT` 数、`claimedBy` active/completed/stale/UNKNOWN 数、stale RUNNING `EXPIRED` 数、`>1h` 的 `SUSPENDED`/HITL 保留数；共享 retry 计数（≤6）、tombstone 命中、实际 `INCR` 数（仅 acquire 后派发失败）与最大计数；`endUnresolvedStream` 调用、**伪造业务成功终帧=0** 与真实 `unconfirmed` 终帧按实际计数且必须唯一、SUSPENDED 不得被伪造终态单列、关流数、第二终帧/迟到完成抑制数、落档失败数；`prepareRecoveryIndex` null/失败数、503 数、有界回收数；R7 回归计数；重复模型调用数、重复工具执行数；真实 Redis Cluster 滚动中逐脚本 key/slot 与 `CROSSSLOT` 失败数（必须为 0）；发布切换期间 v2 只写不扫时段数（必须为 0）。

告警口径：健康/`HELD_ELSEWHERE` 出现 `INCR`、活跃 lease 未推迟 score 或提前抢租、任意保留出口未写下一 score 或原 score 留队首、retry 计数出现 7 或 8/9/10、tombstone 后出现 `triggerResume`/模型/工具调用/第二终帧/`done`/业务成功帧、耗尽无 `unconfirmed` 终帧或未关流、`>1h` 的 `SUSPENDED`/HITL 被误 `EXPIRED`、stale RUNNING 未按权威时间 expire、stale claim 缺字段被误判或该接管时未接管、TIMEOUT 在 pending expiresAt/lease 未到期时提前形成或到期后未形成、pending 已存在而索引缺失、索引无 TTL 或 PTTL 被缩短、`newTTL<=0` 仍写入或删 legacy、`prepareRecoveryIndex` null/失败后仍写 pending/回执/通知、v2 只写不扫、legacy/v2 ZCARD 超上限或出现无 TTL、100 条不可处理持续阻塞第 101 条、长批 back-to-back、legacy 清空后旧 2 分钟 sweep 未退出、出现 `CROSSSLOT`、回滚期间 v2 仍非空却停扫/drain 失败未告警或未保持 v2 扫描——以上均必须 ERROR/告警并明确失败，不得静默保留。

回滚：只回退第七项，且**只能回退到兼容版本**（具备 TTL 只增、`pruneRecoveryMembers` 保护 canonical JSON 新 member、兼容阶段 legacy 写扫且不写 v2、失败关闭的版本），不得回退到任意旧 HEAD。回滚顺序固定：**先停止 v2 新写并把新写切回 legacy，同时保持 v2 扫描/消化继续运行**（同一受控开关只切换写入目标，不关闭 v2 扫描）；按有界批次（每批 v2≤50、legacy≤50 补足，合计≤100）持续 drain 直至 v2 `ZCARD=0` 后才允许关闭 v2 扫描；drain 失败或 v2 仍非空时必须保持 v2 扫描并 ERROR/告警，不得静默停扫；保留旧 2 分钟 sweep 直至 legacy 清空；回滚期间若持租 pod 死亡，仍运行的 v2 扫描在 `takeoverReadyAt=max(now,runLeaseExpiry)` 之后下一合格批次有界接管 v2 due member，无需再次上线或用户刷新；不删除、不重置 Redis pending、run、decided、claim、ledger、idem 及 `...:recovery:due`、`...:recovery:due:v2`，索引按实际 `PTTL` 自然回收；再次上线先做有界权威复核，可重建 member 按权威 pending/snapshot 幂等重建，不可重建的按 score 退避保留到 TTL，不伪造完成；回滚期间旧写者 TTL 只增与 prune 保护必须持续生效；原五项与第六项不随第七项回滚。
