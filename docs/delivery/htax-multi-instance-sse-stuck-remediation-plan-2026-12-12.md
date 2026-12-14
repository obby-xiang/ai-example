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
- **禁止修改点**：不递增 `driveGeneration` 做"纪元推进"、不在解锁后读取代次、不在终态方法里复位、不合成终帧、不引入业务静默超时、不缩短 30s 对账、不改身份/Redis 键/SSE 协议、不新增看门狗或状态机。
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
7. 按第 7.3 节新增 6 个单点测试，每个方法独立 RED→GREEN，不得用类级合并日志替代；回归 `SseChatEmitterDeliveryTest`、`SseChatEmitterDeliveryInvariantTest`、`SseChatEmitterCrossInstanceWakeTest`、`SseChatEmitterWakeFloorTest`、`SseChatEmitterAttachKeepaliveTest`。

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

预期：`resubscribe` 为 0；reconcile 为 5s；真实 wake 到达后先回 30s，下一拍若仍 `SUSPENDED` 且有未读帧再切 5s；快照仍为 `SUSPENDED`，无合成终帧。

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

每个方法必须单独运行（`-Dtest=类#方法`），不得整类、整包或全量运行。

1. `ResumeServiceIdentityMutexTest#isResumingIsIdentityScopedAndClearsAfterDriveCleanup`：A 身份为 `true`、B 身份为 `false`、`identity == null` 为 `false`、`runId == null` 为 `false`；运行捕获的驱动任务后 A 变为 `false`。
2. `ConfirmGateLeaseTest#isStillDrivingFallsBackToSnapshotAndEpochWhenResumeServiceAbsent`：服务缺席且快照 `SUSPENDED`、epoch 匹配时为 `true`；快照 `DONE` 后为 `false`。
3. `ConfirmGateLeaseTest#isStillDrivingReturnsTrueWhenStateReadFails`：快照读取或 epoch 读取抛异常时为 `true`，记录 WARN，不释放租约。
4. `ConfirmGateLeaseTest#dispatchedRenewalFollowsResumingAndStopsAfterDriveExit`：`isResuming=true` 时续租继续（`renewCalls` 增加、租约键存在）；改为 `false` 后下一拍停止续租（`renewCalls` 不再增加、租约键为 null、`heldRunEpoch == 0`、`activeCount == 0`），且快照仍为 `SUSPENDED`（证明不是靠终态停止）。
5. `ConfirmGateLeaseTest#dispatchRenewalKeepsRunningForRealLatchWithoutResuming`：真实 latch 存在且 `isResuming=false` 时，`isStillDriving` 为 `false` 但外层 `hasActiveLatch` 使续租继续（`renewCalls` 增加、租约键存在、`activeCount == 1`）。
6. `ResumeServiceLeaseTest#pendingCardReleasesFreshLeaseWithoutDriving`：同 run 两张卡一张已决一张仍 `PENDING` 时，outcome 为 `PENDING_UNRESOLVED`，`driveResumed` 从未调用，快照仍 `SUSPENDED`，fresh 租约按 `releasesLease` 白名单释放。
7. `MultiCardParkResumeTest#oneStillPendingCardKeepsTheRunSuspended`（保留现有单点）：`PENDING_UNRESOLVED`、快照 `SUSPENDED`、`driveResumed` 从未调用。
8. `ConfirmGateLeaseTest#staleDriverStopsRenewalAndOtherInstanceDispatchesOnce`：A 实例停止续租后（租约键 null、`activeCount == 0`），B 实例提交同一 run 的决策/触发；B 的 `dispatchedOnB` 恰好 1 次、`resume` 恰好 1 次，无第二次重试或重派，B 的 epoch 严格大于 A 的 epoch，**A/B 接管不得重复执行**。

### 7.3 replay 实时帧缓冲的 6 个单点测试

每个方法必须单独运行（`-Dtest=类#方法`），不得整类、整包或全量运行。测试文件 `<HTAX_REPO>/backend/src/test/java/com/example/configmgr/ai/run/SseChatEmitterDeliveryTest.java`（复用 `TerminalSemanticsEmitter` 阻塞首写、`FrameWire`、`InMemoryFrameStore`；降级用局部 `BlockingThenFailingFrameStore`）。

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
| 8 | 终态真实性 | 合成终帧计数 = 0；SUSPENDED 保持 SUSPENDED |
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
| 20 | SUSPENDED 真实性 | `SUSPENDED` 期间 `resubscribe` 调用数 = 0；快照仍为 `SUSPENDED`；无合成终帧 |
| 21 | replay 缓冲隔离 | `replayActive=true` 期间业务帧进入 `Subscription.replayLivePending`，心跳仍直入 `queue`；`replayLiveBufferedCount()` 只统计业务帧；缓冲大小 ≤ `queueCapacity` |
| 22 | 补发顺序与去重 | 补发按 seq 升序；`seq <= wakeFloor` 与同 seq 重复被跳过；`wakeFloor` 仅在本帧实际入队后推进；交付无洞、无重、无乱序 |
| 23 | 溢出显式摘除 | 入缓冲或补发溢出均 `evict` 并 complete；`subscriberCount()==0`；日志含 `replay live buffer overflow`/`replay live flush overflow`；不得静默丢弃 |
| 24 | 降级顺序 | 缓冲业务帧先于 typed error 交付；error 为最后一帧；缓冲已有终帧时不再合成 error；`degraded=true`、`AI_REDIS_UNAVAILABLE` 保持 |
| 25 | 关闭清理 | 取消/关闭/abort 后 `replayLiveBufferedCount()==0`、`queue` 为空、订阅者摘除；释放后不再写出任何帧 |
| 26 | HITL 唯一 | replay 缓冲 + 补发后 `tool_start` 只一条，`toolCallId` 不变，HITL 卡不被回放与缓冲各投一次 |
| 27 | replay 缓冲资源面 | 新增线程 0、Redis 键 0、配置项 0、拓扑分支 0；容量复用 `queueCapacity`；不改 `QueuedFrame` 与 `Subscription.queue` 单 FIFO |
| 28 | 第六项 + 第七项联合接管 | 通知秒级；通知/扫描/回调共用共享 Redis 6 次 retry（2/4/6/8/10/12s，不含 fence，耗尽 tombstone）；启动 `recoverDue("startup")` 一次、`scheduleAtFixedRate` 5s；leader `SET NX PX 5000`；单批 ≤100、索引 ≤10000、TTL=单调 max(PTTL,runDeadline+48h)；仅真实终态/EXPIRED 或 `PARKED_CONSUMED` 按完整 member `ZREM`，缺失事实不清理；写入/清理两反例须测；旧 epoch/异 fence 不驱动 |

---

## 9. 上线顺序与回滚

**上线（后续施工时，按此顺序）**

1. **先落修改点 1（首订有界退避）**：补单点用例覆盖"登记返回 false"与"登记抛异常"；验证重试间隔 5/10/20/40/60s 封顶、`wakeRegistered` 由 false 转 true、节拍存活、无重复订阅、`resubscribe` 调用数为 0。
2. **再落修改点 2（`drivingHere` 令牌复位）**：补单点用例覆盖旧代次不复位新代次、`finishTurn` 抛异常仍复位；验证五类出口后 `drivingHere` 为 false。
3. **落修改点 3（续租判据）**：先落 `ResumeService.isResuming`，再替换 `ConfirmGate.isStillDriving` 方法体，`markDrivingForDispatch` 条件原样保留；逐个运行第 7.2 节 8 个单点测试。
4. **落修改点 4（订阅静默丢失）**：先落 `FrameWakeListener.resubscribe`/`isRegistered`/`subscribedRuns` 与测试 1–3；再落 `SseChatEmitter` 强制闸门（`lastWakeReceivedAtMs>0`、非 `SUSPENDED`、60s 间隔、`deliveryIdentity` + 身份作用域 `store.get`）、首订退避、`onWake` 时间戳与 5s/30s，跑测试 4–7、11；再落 `RedisFrameWakeBus` 有界重试与 `attemptedSeq`，跑测试 8–10。
5. **落修改点 5（replay 实时帧缓冲）**：按 5B.5 的顺序先落 `replayLivePending`/`ReplayLiveFrame`/`replayLiveBufferedCount()`，再改三条入缓冲路径、`refreshReplayActive`/`flushReplayLiveLocked`、`finishDegradedReplay`、`abortReplayLocked`/`closeSubscription`；逐个运行第 7.3 节 6 个单点测试，再回归 5B.5 列出的 5 个既有类。
6. **联合验收**：单实例 + 双实例 A/B 环境跑完第 7.1/7.1A 节十个场景，并复跑第 7.2 节 8 个单点测试与第 7.3 节 6 个单点测试；观察唤醒重试、`drivingHere`、attach 保活、静默重订、首订退避、A 侧发布重试、续租停止、A/B 接管（派发与 resume 各 1 次）、replay 缓冲计数与补发顺序、30s 对账、seq、租约键与 epoch。
7. **落第六项与第七项（跨实例通知 + 滚动孤儿恢复）**：严格按第 11.6 节四步实施，逐方法验证通知、epoch、single-flight、恰好一次和 TTL 接管；真实多实例至少 20 次落到非持租实例，不得再出现固定约 35s 空白或双驱动；第七项（部署滚动孤儿恢复）严格按第 12.5 节五步实施：先落恢复索引先行与 leader 5s/固定频率 5s/单批 100，再落 run 1h EXPIRED、真值表与条件清理，最后执行第 12.5 节 20 次滚动矩阵。第七项与第六项共用同一共享 Redis `retryDispatch`，不得形成第二组六连重试。
8. **发布**：先 canary 一个实例，再滚动；无 Redis 数据迁移、无数据库变更，第七项恢复索引按需惰性创建，新旧实例协议兼容。滚动期间旧实例仍可能表现原缺陷，属预期短暂窗口。
9. **发布后监控**：首订退避 5/10/20/40/60s、`frame wake force skipped`、`frame wake resubscribed after silence`、`frame wake force not installed`、`frame wake publish failed ... attempt`、`forceResubscribe` 间隔是否 ≥60s、`attemptedSeq` 停止/新波次、`replayLiveBufferedCount`、`replay live buffer overflow`/`replay live flush overflow`、补发 seq 是否升序且无重复、reconcile 5s/30s 切换、A/B 重复派发计数（应为 0）、跨实例帧延迟、合成终帧计数（应为 0）、seq 缺口/重复，以及 resume-notify 失败、旧 epoch 退订、重试耗尽、租约接管耗时、共享 retry 计数、`recoverDue("startup"/"periodic")` 执行、leader 5s 获取失败、恢复索引 `ZCARD`/`PTTL`、retry tombstone 命中、1h EXPIRED 数与 `TERMINAL`/`PARKED_CONSUMED` 清理结果。

**回滚**

- 原五项均为进程内逻辑，无数据迁移；直接回退到上一版本二进制即可，无需清理 Redis 键、归档或租约。第六项订阅与第七项恢复索引单独回滚，见第 12.6 节，不得与原五项捆绑回退。
- 若只回退第五项：删除 `ReplayLiveFrame`/`replayLivePending`/`replayLiveBufferedCount`，三条路径恢复“replayActive 只 kickDrain 不入队”，`refreshReplayActive` 恢复静态方法；缓冲无持久状态，重启即消失，回到“回放页 + 30s 对账 + 客户端 `?lastSeq`”兜底。
- 若只回退第四项：`FrameWakeListener.resubscribe` 与 `SseChatEmitter` 的静默检测/5s 切换恢复旧实现，回到“30s reconcile + 客户端 `?lastSeq` 重连”兜底；桶与订阅随进程重启消失，无遗留状态。
- 若只回退第三项：`isResuming` 与 `isStillDriving` 恢复旧实现即回到"快照 + epoch"口径，续租行为随二进制回滚，无遗留状态。
- 在飞轮次沿用现有 resume/reattach 恢复；原五项不持久化新状态，回滚不产生孤儿数据。第七项恢复索引的回滚只停扫描、保留索引与全部事实，索引按实际 `PTTL` 自然回收，再次上线需按权威状态幂等复核，不伪造完成，由既有恢复链和人工重试收敛。
- 若仅 canary 异常，回退 canary 实例即可，无需改配置或清缓存。

---

## 10. 为什么原五项、第六项与第七项相互独立

### 10.1 原五项各自关闭一条独立路径（不含第六/第七项）

1. **首订退避**：首订失败后无周期重试 ⇒ 非驱动连接只能靠 30s 对账；5s 节拍内按 5/10/20/40/60s 有界退避重试，首订失败永不 force。
2. **`drivingHere` 复位**：曾驱动实例在真实退出后仍为 true ⇒ 5s 保活与 30s 对账同时被抑制；令牌复位让该实例恢复两条兜底（修改 1 在该实例上才有执行机会）。
3. **续租判据**：`isStillDriving` 只看快照与 epoch ⇒ 续跑执行体退出后仍续租，形成死驱动占租约、其他实例无法干净接管或重复驱动；补 `isResuming` 后，续租与"本进程是否仍有执行体"绑定，`hasActiveLatch` 仍保护真实等待方。
4. **订阅静默丢失**：`isRegistered` 只看桶状态 ⇒ 句柄失效后仍返回 true。force 只处理“曾真实收到 wake + 非 `SUSPENDED` + 有未读帧 + 10s 无 wake + 60s 间隔”的已建立订阅；首订失败只走 ensure 有界退避，A 从未发 wake 不 force；A 侧 publish 失败在 `RedisFrameWakeBus` 内做有界重试。
5. **replay 期间实时帧缓冲**：`replayActive=true` 时业务帧只 `kickDrain` 不入队 ⇒ 回放读到底后的实时帧静默丢失；给每个订阅增加 `replayLivePending`（`ArrayDeque`，容量 `queueCapacity`，guarded by `emitLock`），心跳仍直入队列，`replayActive` 转 false 的同一拍按 seq 升序、`wakeFloor` 去重补发并恢复直投，溢出显式 `evict`，降级先补业务帧再 typed error，取消/关闭/abort 清空缓冲。

### 10.2 明确不改

- 原五项不增加跨实例 pending 通知，不新增 Redis 键、线程、状态机，租约 TTL 保持 30s，不增加第二次 35s 重试，不清理 latch，不改 `PENDING_UNRESOLVED`。第六项的新证据要求新增独立 resume-notify、10s TTL 和有界接管，具体修改只能落在第 11.6 节列出的文件与步骤，不得借此改动其他领域。第七项新增全局恢复索引、leader、5s 固定频率扫描与共享 retry 状态、1h `ResumeService.expire`，只能落在第 12.3 节文件与第 12.5 节步骤；第六项与第七项共享唯一 `retryDispatch`，但都不得改动原五项的回滚边界。
- 归档/回放分页/seq/归档裁剪正常 → 不改 `replayPending`/`replayMorePages`/`replayCursor` 分页语义、归档与序号；第五项只增加 replay 期间的实时帧缓冲与补发，不改回放内容与页边界。正常 30s 对账周期不变，仅静默、首订失败/从未 wake、`SUSPENDED` 且有未读帧时切 5s，真实 wake 后回 30s；5s 心跳机制正常 → 不新增心跳。
- 公共 `FrameWakeBus.publish` 签名不变；允许 `RedisFrameWakeBus` 内部 `PublishState/drainPublish/publishNow` 增加有界重试（private 方法可返回 boolean），不改频道、键、线程、容器生命周期。
- 身份、终态合成、SSE 协议、Redis 键均无证据指向问题 → 不改；不引入业务静默超时，不合成终帧。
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

全方案只有一套 `retryDispatch`：按与 `RecoveryKey` 相同的 canonical JSON 数组（tenantId,userId,runId,toolCallId,eventVersion；不含 fence）去重，计数与耗尽事实存放共享 Redis 单键（同槽 Lua 原子 `INCR`，≤6 才派发，TTL=`runDeadline+48h`，耗尽保留 tombstone），通知、扫描、回调与失败出口共用，fence 变化、跨 pod、重启都不重置；身份字段缺失/非法时不构造 retry key、不派发并 WARN，禁止共用默认键或空键。原 `lease.retry-delay=35s` 单路径由该统一重试取代并删除。本地 map 只加速去重，不是预算事实；每实例本地待派发上限 1024，满时拒绝新增并 WARN。发布成功不等于已被消费；同一 retryKey 的驱动仍由 decided/claim/fence/idem 保证恰好一次。第 6 次仍失败 ERROR 并保留持久索引，扫描此后只做一次权威 `triggerResume`、不得再调用 `retryDispatch`。

正常通知目标为秒级。持有者死亡时，在调度器存活且无明显排队条件下，成功接管上界=`max(原 run lease 剩余时间,0)+下一拍≤5s+实际取租和启动执行耗时`，不得承诺无条件 10–12s；重试进程同时死亡或 Redis 短暂不可用时，由第七项 5s 固定频率共享扫描 `recoverDue("periodic")` 最终接管，原 2 分钟 runtime sweep 由该扫描取代，扫描不得成为正常存活实例的等待路径。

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
3. 先写失败测试：重复注册只有一条订阅、代次不符不回调、unregister 只移除当前实例目标、末目标关闭句柄、发布失败可观测；逐方法 RED→GREEN。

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

新增 `ConfirmGateResumeNotificationTest`、`LeaseRetryPolicyTest`，每个测试方法单独执行，禁止整类/批量/循环调用：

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

## 12. 第七项：部署滚动孤儿恢复（2026-12-14 定稿）

> 第六项负责“结果已落库后，正常存活实例之间秒级通知与接管”；第七项负责“持租实例死亡、滚动替换、通知丢失或首批重试失败后，仍能确定性恢复”。Pub/Sub、单实例重试表和本地 latch 都不是恢复事实源，不能用它们替代本节。

### 12.1 新证据与必须关闭的缺口

滚动样本 `s2r8` 的硬证据：

- `seq89` 选择结果于 12:33:58 落库，实例 `78c8bfd57f`；`seq90/91` 启动卡于 12:58:13 才由新实例 `b7b748db5-bdb9n` 产生，间隔 24.3 分钟。
- 全程 `epoch=3`、`lease=None`，直到新实例接管后才变为 4，证明期间没有抢租成功，不能归因为执行器饱和后的先抢租再还租。
- 选择结果 22 项全选有效，宿主 park 判据满足；A 侧写帧最大间隔 4.5s，排除 wake/帧投递问题。
- 稳定实例追加 5 并发×40=200 轮零停滞，连同此前 100 轮共 300 轮，仅这一例与滚动重合。

结论：这是**部署滚动孤儿轮次 + 恢复扫描空窗**，不是稳态 30s 帧投递缺陷。现有 2 分钟 runtime sweep 只覆盖存活实例；实例全部替换时无人能扫，新实例又要等启动恢复入口，形成不可接受的恢复空窗。以下三个代码弱点会放大该窗口，必须同批关闭：

1. `WOKE_IN_PROCESS_GATE` / `ACTIVE_LATCH_IN_PROCESS` 直接跳过，未复核是否已有可消费结果。
2. `EXECUTOR_SATURATED` / `DISPATCH_FAILED` 还租或结束后没有可靠后续任务，可能只留日志。另：索引先行后若由扫描以“pending 缺失”为由清理，会在 pending 写入前删除索引，制造 pending 已存在而索引缺失的新孤儿（本轮复核新增）。

### 12.2 目标、边界和确定数值

1. **新实例依赖装配完成后异步立即执行一次 `recoverDue("startup")`**，不得同步阻塞就绪；正常存活期间由同一 `sweepExecutor` 以 `scheduleAtFixedRate` 固定 **5s** 执行 `recoverDue("periodic")`（初始延迟 0），单实例 single-flight：上一拍未结束时本拍直接跳过并计数 WARN，不排队、不堆积；executor 拒绝时 WARN 并保留索引，下一拍重试；禁止 `scheduleWithFixedDelay`。
2. 每次全局最多一个执行者，单批最多 **100 个 run**；不得按“实例数×租户数”放大任务。leader key 为 `tax-config-assistant-ai:resume:sweep:leader`，随机 token，`SET NX PX 5000`；每批及每个 run 派发前复核 token，失去领导权立即停止本批，`finally` compare-and-delete；leader 只作单拍互斥，不作为业务事实，5s TTL 与 5s 固定频率配合，持锁者死亡后下一拍可重新选主。
3. 全方案只有一个 `retryDispatch`：retryKey 为与 `RecoveryKey` 相同的 canonical JSON 数组（tenantId,userId,runId,toolCallId,eventVersion，固定顺序；**不含 fence**；字段缺失/非法时不构造键、不派发），共享 Redis 单键（`tax-config-assistant-ai:resume:retry:` + retryKey）承载次数与耗尽事实——同槽 Lua 原子 `INCR`，首次 `INCR` 同时 `PEXPIRE` 到 `runDeadline+48h`，后续按 `max(当前 PTTL, runDeadline+48h-now)` 只增不减，结果 ≤6 才允许派发，第 7 次起拒绝并保留 tombstone 至 TTL；时点 2/4/6/8/10/12s，通知、扫描、回调共用同一计数，fence 变化、跨 pod、重启都不重置；本地 map 只加速去重，不是预算事实；每实例本地待派发上限 **1024**，满时拒绝新增并 WARN，不驱逐活跃项，持久索引保留。
4. 恢复索引上限 **10000**；`markRecoveryDue` 对索引键执行同一槽位的一次原子 Lua：`ZCARD<10000` 校验、`ZADD`（score=最早可接管时刻）、`PEXPIRE` 三合一；`ttlCandidate=runDeadlineMs+48h`，新 TTL=`max(当前 key PTTL, ttlCandidate-now)`，PTTL=-2 视为 0、PTTL=-1 视为异常并直接设为 candidate；脚本失败或超容量时 POST `UNAVAILABLE`/`ERROR` 且不写 pending，TTL 未成功不得视为 mark 成功。TTL 单调只增，不遍历 member 求 max deadline；TTL 只保护索引，不得把 TTL 消失解释为 run `EXPIRED`。
5. run 超过 1h 后，`recoverDue` 必须依据权威 run/turn 时间调用既有 `ResumeService.expire(conversationId, runId)`，确认真实迁移为 `EXPIRED` 后凭真实终态和完整 member 清理索引，不要求伪造当前 fence；读取失败保留索引并 WARN，不得凭索引 TTL 或本地时间伪造终态。
6. 必须区分“扫描发现/开始处理 due”与“成功 fenced 接管并开始驱动”。服务恢复就绪且无积压时，首个 due 的发现/开始处理 ≤10s：启动即扫一次，之后每 5s 一拍，上一拍未结束（single-flight）或 leader 被他人持有时本拍跳过且不排队，leader TTL 5s 到期后下一拍可取得，新 due member 在读取之后到达时最迟下一拍（≤5s）被读取。成功接管分两条路径：`SUSPENDED` 且无有效 run lease 时就绪→成功接管 ≤10s；`RUNNING` 或 run lease 仍有效时，成功接管上界=`max(原 run lease 剩余时间,0)+下一拍≤5s+实际取租/身份重建耗时`，不得承诺无条件 10s，也不得为追时序提前抢租；sweep leader 5s TTL 与 run lease 是不同租约，不能互相证明。积压 N>100 的批次公式 `ceil(N/100)×max(5s,ceil(实际批耗时/5s)×5s)+末批耗时` 只约束“每个 member 首次权威处理完成时间”，不约束最终索引清理；活跃 lease、缺失/未知事实、读取失败、不可消费 tombstone 等合法保留项不参与该排空计算，也不得按 ZSET 清空判绿；第 101 个必须在下一批被实际处理。不得用 fixed-delay 或简化公式冒充该口径，不得向 C 端展示技术提示。
7. 单 Redis、单实例、Redis Cluster、多实例共用同一实现；禁止拓扑判断、会话亲和、限流器、无界 `SCAN`、无界 Lua、无界队列和新增线程池。恢复索引采用“索引先行”：先原子 `ZADD` 全局索引，成功后才写 pending/decision；不得使用跨槽 Lua/事务。索引失败时 POST 返回 `UNAVAILABLE` 且不写 pending；pending 写入失败/异常只代表结局未知，不发回执帧/通知，也**不得由普通扫描以“缺失事实”为由清理**；缺失/未知 member 保留到最终 TTL，且不得阻碍同批其他 member 处理。任何崩溃点都不得出现 pending 已存在而索引缺失。

### 12.3 施工文件与唯一职责

| 文件 | 必改职责 |
|---|---|
| `.../run/StartupResumeRunner.java` | 启动就绪后异步执行一次 `recoverDue("startup")`；同一 `sweepExecutor` 用 `scheduleAtFixedRate` 每 5s 执行 `recoverDue("periodic")`，single-flight 跳过重叠拍并 WARN，executor 拒绝只 WARN 且保留索引，保存并取消调度句柄，关闭后不提交。 |
| 新建 `.../run/OrphanRecoveryService.java` | leader 5s、固定频率 5s、批次 100、恢复索引先行、身份重建、1h `ResumeService.expire`、真值表驱动、`TERMINAL`/`PARKED_CONSUMED` 条件清理、统一 `retryDispatch` 和失败留痕的唯一实现。 |
| `.../run/RunStore.java` | 恢复索引 `RecoveryKey` 完整 member（tenantId/userId/runId/toolCallId/eventVersion，`AiJsonUtils` canonical JSON 数组）、单次原子 Lua（容量+ZADD+TTL）、10000 上限、TTL=单调 max(PTTL,runDeadline+48h)、完整 member 条件 ZREM、解析失败 WARN 保留、严格 pending/snapshot/decided/claim 读取；不新增第二份 run 事实。 |
| `.../gate/ConfirmGate.java` | latch 先 signal 再严格复核；统一 `retryDispatch`；索引先行后写 pending/decision；执行器饱和/派发失败保留索引。 |
| `.../config/AiProperties.java` | 固定频率 5s（若有配置，合法值必须 ≤5s，非法/过大回退 5s 并 WARN）；恢复索引 10000/TTL 48h 余量、共享 retry 6 次/本地 1024 上限，不设拓扑分支。 |
| `OrphanRecoveryServiceTest`、`RunStoreRecoveryIndexTest`、`ConfirmGateResumeNotificationTest`、`LeaseRetryPolicyTest` | 先逐方法 RED→GREEN，禁止整类、整包、循环或批量测试。 |

路径中的 `...` 与第 11 节相同，均指 `htax-tax-infrastructure/src/main/java/com/huawei/erp/htax/tax/infrastructure/configassistant/ai/`。

### 12.4 确定 API 与恢复索引

新增或明确以下接口，禁止另起同义实现。恢复索引记录固定为 `RecoveryKey(tenantId,userId,runId,toolCallId,eventVersion)`；`eventVersion` 是服务端在决策/前端结果首次持久化时生成的 UUID，写入 pending，业务重试沿用 pending 中的同一 UUID，不同业务结果绝不复用；`attemptId` 是每次 HTTP/驱动尝试独立的 UUID，只用于日志、幂等观测、“同一 attempt 不重复写”以及按 attemptId 清理该 attempt 自己的本地在飞/重试状态，不得混入 member、retryKey 或 eventVersion。member 统一用 `AiJsonUtils.OBJECT_MAPPER` 编码为 canonical JSON 字符串数组，元素顺序固定为 tenantId、userId、runId、toolCallId、eventVersion；各字段必须非空、eventVersion 必须是 UUID 并以 UUID 字符串形式序列化；`removeRecoveryDue` 的 `expectedEventVersion` 同为 UUID 字符串（非 `Long`），`PARKED_CONSUMED` 时非空并按字符串严格匹配，`TERMINAL` 可为 null；补序列化、非空与严格匹配测试。共享 retry 键的 suffix 与 member 使用同一 canonical JSON 数组，不得竖线拼接；字段缺失/非法时不构造 retry key、不派发，禁止共用默认键或空键。解析失败或字段非法时 WARN 并保留，不得在错误身份下读取或清理。清理原因枚举固定为 `RecoveryCleanupCause { TERMINAL, PARKED_CONSUMED }`：`TERMINAL` 忽略 fence/eventVersion（允许为 null），`PARKED_CONSUMED` 要求当前 fence 与 eventVersion 均非 null 且严格匹配。ZSET 只作定位，不存正文。

```java
public final class OrphanRecoveryService {
    public void recoverDue(String reason);
}

public final class RunStore {
    public void markRecoveryDue(RecoveryKey key, String attemptId, long dueAtMs, long runDeadlineMs);
    public void removeRecoveryDue(RecoveryKey key, RecoveryCleanupCause cause, String currentFence, String expectedEventVersion);
    public List<RecoveryKey> listRecoveryDue(long nowMs, int limit);
}
```

实现约束：

1. `markRecoveryDue` 必须在 pending/decision 写入前执行：对索引键的一次原子 Lua 内完成 `ZCARD<10000` 校验、`ZADD`（score=最早可接管时刻）和 `PEXPIRE`（`ttlCandidate=runDeadlineMs+48h`，新 TTL=`max(当前 PTTL, ttlCandidate-now)`，PTTL=-2 按 0、PTTL=-1 按 candidate 处理）；脚本失败或容量满时 POST `UNAVAILABLE`/`ERROR` 且不写 pending，TTL 未成功不得视为 mark 成功。同一 member 重复 `ZADD` 只更新 score，不新增条目；任何崩溃点都不得出现 pending 已存在而索引缺失；禁止跨槽 Lua/事务；已终态不写；`attemptId` 仅用于日志、重复写防护与清理本 attempt 的本地在飞/重试状态，不参与 member，也不作为恢复索引的删除条件。
2. `removeRecoveryDue` 只允许两种原因：`TERMINAL`——权威 run 已终态或 `EXPIRED`，凭完整 member 直接 `ZREM`，不要求当前 fence；`PARKED_CONSUMED`——当前 fence 与 eventVersion 严格匹配，严格读取确认旧结果已消费、`RunSnapshot.SUSPENDED` 且存在新未决卡。旧 fence/旧事件不得删除新 eventVersion；接管开始、任务提交、模型启动、通知发布、pending 写失败或任何异常都不等于清理成功；除此之外一律保留，不得以 attempt 成败或“缺失事实”为由删除；原 attempt 只可按 attemptId 清理自身本地在飞/重试状态，不得影响新 attempt 的索引成员。
3. `listRecoveryDue` 必须映射为现有 `RECOVERY_DUE_INDEX` 的 `ZRANGEBYSCORE <= now LIMIT 0 limit`，`limit` 只允许 1–100；容量校验只在写入 Lua 内完成；禁止全表扫描；member 解析失败时跳过该项、WARN 并保留，不得删除。
4. `recoverDue` 依次执行：`SET NX PX 5000` 获取 leader（随机 token）→ 有界读取（≤100）→ 每项按 `RecoveryKey` 重建 `RunIdentityScope` 并严格读取 snapshot/pending/decided/claim/lease/fence → 依据权威 run/turn 时间执行 1h `ResumeService.expire(conversationId, runId)` → 按第 5 项真值表派发或按第 2 项条件清理 → 每批/每项复核 leader token，失去即停止 → `finally` compare-and-delete。身份不可用、上下文恢复失败、读取异常、member 解析失败均保留索引并 WARN；retry 计数已耗尽（tombstone）时不调用 `retryDispatch`，只在权威状态仍可消费时直接 `triggerResume` 一次。
5. 唯一可消费谓词 `isConsumable(run,pending,decided,claim,ledger,idem)`：由 latch、通知、本地 retry 和共享扫描共同调用；decided guard 与 run 快照必须同时有效，任一读取失败即不可消费；必须同时匹配 `runId/turnId/toolCallId/kind/continuationId`。真值表：未决 `PENDING`/`PENDING_UNRESOLVED` → 不驱动、保留索引；`FRONTEND_RESULT`/`FRONTEND_CANCELLED` → 仅当 `continuationId` 为空或已 stale（不属于当前未决卡）才可驱动，指向仍活跃未决卡时视为旧结果已消费、不驱动；HITL 决策 → `decided` 存在且为允许值（APPROVED/REJECTED）才可驱动，decided 缺失或非法不驱动。禁止使用“其他可消费”这类模糊措辞。
   - claim/idem：存在活跃 claim（未完成、未过期）或已完成 claim/ledger/idem 记录 → 不重复驱动；仅无 claim 或 claim 已确定失效且 fence 匹配时才进入 `acquireFenced`。`RunSnapshot.SUSPENDED` 且 `isConsumable` 为真：调用 `triggerResume(runId, false, true)`；`PARKED` 定义为 `RunSnapshot.SUSPENDED` 且存在新未决卡、旧结果已消费：按 `PARKED_CONSUMED` 条件清理，不得再次驱动。
   - `RUNNING`：先严格读取权威 lease/fence；活跃 lease 不抢占，也不得以“即将到期”为由提前 `acquireFenced`；确认已到期后只调用一次 `acquireFenced`，成功才把取得的 lease/fence 传入续跑链，未抢到或异 fence 保留索引，下一拍处理，旧 fence 不得执行；成功接管上界=`max(原 lease 剩余时间,0)+下一拍≤5s+实际取租/身份重建耗时`，lease/fence 读取失败保留索引。
   - 权威 run 真实终态或 `EXPIRED`：按 `TERMINAL` 以完整 member 清理，不要求当前 fence；`PARKED` 且无未消费结果：按 `PARKED_CONSUMED` 清理；两者都必须严格读取成功才可清理，“不存在但读取失败”保留。
   - 其他状态（缺失/未知事实、RUNNING 活跃、读取未知、空 Lua 结果、处理失败、解析失败、retry 耗尽且不可消费）：保留索引，不伪造成功、不触发工具，WARN/ERROR 留痕；缺失 member 保留到最终 TTL，不阻碍同批其他 member。
6. decided guard、执行 claim、fence、ledger、idem 仍是恰好一次的最终依据；恢复扫描和通知只提供触发，不直接执行结果载荷。条件清理前必须严格复核完成事实；空 Lua 结果、脚本失败、解析失败一律拒写并保留索引。

### 12.5 分步施工

#### 第 1 步：先修 latch 跳过与失败出口

文件：`.../gate/ConfirmGate.java`

1. `WOKE_IN_PROCESS_GATE`/`ACTIVE_LATCH_IN_PROCESS` 返回前必须先 `signal` 再严格读取 snapshot/pending；latch 不再是跳过依据。存在 `isConsumable` 结果时继续进入 `acquireFenced`，由 `dispatchInFlight/resuming/latch + acquireFenced/claim` 的同一 single-flight 在等待方与显式触发方之间只选一个驱动。
2. 只有 `isConsumable` 为假时才按原逻辑返回；`dispatchInFlight`、`resuming` 和现有 single-flight 不得绕过，禁止“无 latch 才派发”的第二套口径。
3. `dispatchResume` 捕获 `EXECUTOR_SATURATED`/`DISPATCH_FAILED`（无论表现为状态还是异常）后，不得在触发线程执行完整模型；必须写入/保留恢复索引并进入唯一 `retryDispatch`。
4. 唯一 `retryDispatch` 的计数与耗尽事实写入共享 Redis 单键：retryKey 为与 `RecoveryKey` 相同的 canonical JSON 数组（tenantId,userId,runId,toolCallId,eventVersion；不含 fence；非法身份不构造键），同槽 Lua 原子 `INCR`，≤6 才派发，TTL=`runDeadline+48h`，耗尽保留 tombstone；fence 变化、跨 pod、重启不重置；本地 map 仅加速去重；每实例本地待派发上限 1024；第 7 次起拒绝，扫描对耗尽项只做一次权威 `triggerResume`、不得再调用 `retryDispatch`。
5. 先写单测：latch 等待方获胜、显式触发方获胜、两者竞争均恰好一次；无结果才跳过；执行器饱和后触发线程无模型调用且 1024 内保留 retry、索引仍在。

#### 第 2 步：实现共享孤儿恢复

文件：`StartupResumeRunner.java`、新建 `OrphanRecoveryService.java`、`RunStore.java`、`AiProperties.java`

1. 按第 12.4 节实现 `RecoveryKey` 完整 member（canonical JSON）、单次原子 Lua（`ZCARD`+`ZADD`+`PEXPIRE`，TTL 单调 max）、严格读取、1h `ResumeService.expire`、`TERMINAL`/`PARKED_CONSUMED` 条件 ZREM 和唯一 `recoverDue`；禁止跨槽 Lua/事务。
2. 依赖装配完成后由 `StartupResumeRunner` 异步执行一次 `sweepExecutor.execute(() -> orphanRecoveryService.recoverDue("startup"))`，不得同步阻塞就绪；启动任务与周期任务共用单实例 single-flight，重叠时拒绝并 WARN。
3. 同一 `sweepExecutor` 用 `scheduleAtFixedRate` 每 5s 执行 `recoverDue("periodic")`（初始延迟 0）；single-flight 跳过重叠拍并 WARN；executor 拒绝只 WARN，持久索引不丢；保存 `ScheduledFuture`，关闭时 cancel 且不再提交；禁止 `scheduleWithFixedDelay`。
4. leader 使用 `SET key token NX PX 5000`；每批及每个 run 派发前复核 token，失去领导权立即停止；`finally` compare-and-delete，失败只 WARN 并依赖 5s TTL，禁止删除他人 leader。
5. 进程关闭时停止调度、取消句柄、精确清理本地 retry/leader 状态；不得删除 Redis pending、run、decided、claim 或恢复索引。

#### 第 3 步：接通全部持久化触发点

文件：`ConfirmGate.java`、`RunStore.java`

1. 索引先行：决策/前端结果写 pending/decision 之前先执行原子 `ZADD`（含容量与 TTL）；索引失败 POST `UNAVAILABLE` 且不写 pending；pending 写失败/异常不发回执帧/通知，且不清理索引；索引不含结果正文；普通扫描不得以“pending 缺失”为由删除 member。
2. 只有 `TERMINAL`（权威终态/EXPIRED，完整 member）或 `PARKED_CONSUMED`（当前 fence+eventVersion 确认已消费且无未消费结果）才精确 `ZREM`；接管开始、模型启动、任务提交、通知发布、失败与异常都不清理；旧 fence/旧事件不得删除新 eventVersion；缺失 member 保留到 TTL。
3. 是否仍需续跑必须依据 run/pending/decided/claim 的权威事实与第 12.4 节真值表，不能只凭本地 Map、latch 或通知；未决 PENDING/PENDING_UNRESOLVED 与已消费 PARKED 均不得再次驱动。
4. 重复通知、重复回灌、重复扫描和跨实例 retry 必须由 decided/claim/fence/idem 去重；旧 fence/事件不得驱动新 eventVersion，不同 eventVersion 不得共用 member；禁止重复创建任务、作业或卡片。

#### 第 4 步：补齐启动、滚动和故障测试

每项均为独立测试方法，先证明旧行为失败，再修生产并复跑：

1. 启动时 `recoverDue("startup")` 在首个 5s 拍前执行一次；周期 `recoverDue("periodic")` 由同一 sweepExecutor `scheduleAtFixedRate` 5s 驱动；上一批耗时接近 5s 时下一拍被 single-flight 跳过、不排队；单飞拒绝与 executor 拒绝均 WARN 且索引保留。
2. 多实例同时执行时只有一个 leader；leader 持锁死亡、批次中 TTL 到期或 token 被替换时旧 leader 立即停止，5s TTL 后下一拍重新选主；无积压时替代实例就绪→首个 due 的“发现/开始处理”≤10s，`SUSPENDED` 且无有效 run lease 的成功接管 ≤10s，`RUNNING` 或 lease 未到期的成功接管按 `max(原 lease 剩余,0)+下一拍≤5s+取租/身份重建` 验收；全程无重复模型/工具调用。
3. 单批恰好 100 可执行；第 101 个与“本批读取后新到达 member”留到下一批且不丢失，逐 member 记录 list 读取、严格复核、dispatch 或保留原因和最终结局，明确第 101 个在对应下一批被实际处理；批次公式只用“可消费且无 lease 等待”的样本验证“首次权威处理完成时间”，活跃 lease、缺失/未知、读取失败等合法保留项逐项记录保留原因与后续重试预期，不得按 ZSET 清空判绿；最终索引清理单独按 `TERMINAL`/`PARKED_CONSUMED` 统计；并发 10000+1 次 `markRecoveryDue` 不超容量；首次 `ZADD` 后脚本/进程中断不产生无 TTL 索引；TTL 只增不减。
4. 真值表逐项：未决 `PENDING`/`PENDING_UNRESOLVED` 不驱动；`FRONTEND_RESULT`/`FRONTEND_CANCELLED` 仅在 `continuationId` 为空或 stale 时续跑；活跃或已完成 claim 不重复；`SUSPENDED + isConsumable` 被续跑；`RUNNING` 活跃 lease 不抢，确认到期后只 `acquireFenced` 一次并把 lease/fence 传入后续链；抢租失败/异 fence 保留索引；补 lease 恰好在拍前到期、拍后到期、`acquireFenced` 失败三种边界，断言不提前抢租、不双驱；`SUSPENDED` 无 lease 与 `RUNNING` 到期分别按各自接管上界验收。
5. latch 等待方获胜、显式触发方获胜、两者竞争三种时序均只选一个驱动，模型/工具调用恰好一次；latch 不再是跳过依据。
6. 共享 retry 状态：执行器饱和后触发线程无完整模型调用；6 次预算在 fence 变化、跨 pod、重启后不重置；耗尽后再扫描不重建六连任务、只做一次权威 `triggerResume`；本地表 1024 满时拒绝新增不驱逐活跃项，索引仍在；另测含 `|`、空值、不同租户/用户同 runId/toolCallId/eventVersion 的 INCR、tombstone、TTL 完全隔离，非法身份不构造 retry key、不派发。
7. 重复通知、重复 `recoverDue` 扫描、重复回灌、旧 epoch 与异 fence 均不执行工具、不新增模型调用；补两个并发反例：①`ZADD`→扫描读取→（不得 `ZREM`）→pending 成功，②失败重试 `ZADD`→旧扫描读取→pending 成功；两者最终 pending 存在时索引必须存在，且模型/工具恰好执行一次。另测同 run 两个 toolCall、同 eventVersion HTTP 重试、不同租户/用户同 runId、含分隔符或非法 member 的隔离与解析失败保留。
8. 已消费并 PARKED 到新卡的旧结果重复回灌时，`driveResumed` 总次数仍为 1，重复驱动次数为 0。
9. 身份不可用、上下文恢复失败、member 解析失败、脚本失败/返回 null、pending 写失败或异常（结局未知）、读取失败均保留索引；不以 attempt 成败或“缺失事实”清理；pending 已存在而索引缺失不得出现。
10. run 超过 1h 经 `ResumeService.expire` 真实转为 `EXPIRED` 后凭真实终态与完整 member 清理（不需要当前 fence）；`PARKED_CONSUMED` 用当前 fence+UUID 字符串 eventVersion 严格匹配验证；补 eventVersion 序列化、非空与严格匹配测试，`TERMINAL` 允许 null，`PARKED_CONSUMED` 传 null 或非 UUID 必须拒绝且不删除；两种清理之外不得删除 member，重试表 1024 满时不驱逐活跃项、索引仍保留。

#### 第 5 步：受控滚动验收与发布

1. 在测试环境至少执行 **20 次**受控滚动，矩阵覆盖：非持租实例先落库、结果落库后通知前杀 pod、retry 中实例被杀、leader 持锁死亡、积压超过 100、执行器饱和、PARKED 旧结果重复回灌、两个写入/清理并发反例、eventVersion 冲突、fence 变化/跨 pod/耗尽后扫描、并发 10000+1、首次 TTL 崩溃。
2. 每轮记录：结果落库→扫描发现/开始处理、结果落库→成功接管（`SUSPENDED` 无 lease 按 ≤10s；`RUNNING`/lease 未到期按 `max(原 lease 剩余,0)+下一拍≤5s+取租/身份重建`）、接管→真实 `PARKED`/终态、`>100` 每个 member 首次权威处理完成时间与合法保留项的保留原因/后续重试；接管前模型调用必须为 0，接管后 fence/epoch 递增；证明由 `recoverDue` 真正接管、业务真实完成，不得只凭最终有帧判绿。
3. 每轮读取真实 Redis 的索引 member/`PTTL`、leader、run、pending、decided、claim、ledger 与 post 状态，分别统计“首次权威处理完成时间”和“满足 `TERMINAL`/`PARKED_CONSUMED` 后的最终索引清理时间”；合法保留项（活跃 lease、缺失/未知、读取失败）不按残留判失败，但必须逐 member 记录原因与后续重试；断言可清理项精确 `ZREM`、无无 TTL key；对全部 WARN/ERROR 逐条分析并记录是否为问题。
4. 断言无重复任务、作业、卡片、模型调用、工具执行和双驱动；全过程无需用户刷新或额外提示；保留现有 300 轮稳态零异常结果，确认本项没有引入稳态回归。
5. 上线顺序固定为：单点测试 → 双实例故障注入 → 受控滚动 → canary → 全量滚动；先部署带启动即扫的版本，再扩大实例数。

### 12.6 监控与回滚

监控必须包含：`recoverDue("startup")` 是否执行、leader 5s 租约获取失败/过期及 token 被替换、`scheduleAtFixedRate` 5s 拍数与 single-flight 跳过次数、executor 拒绝次数、最老待恢复 run 年龄、单批数量（预期 ≤100）、`>100` 每个 member 首次权威处理完成时间及按 `ceil(N/100)×max(5s,ceil(实际批耗时/5s)×5s)+末批耗时` 的期望值、合法保留项数量与原因（活跃 lease、缺失/未知、读取失败、tombstone）、索引 `ZCARD`/10000 容量、索引 `PTTL` 与设定 TTL 的差异、共享 retry 计数与 tombstone 命中、`ResumeService.expire` 触发数与 EXPIRED 数、`TERMINAL`/`PARKED_CONSUMED` 清理数与最终清理时间、member 解析失败与脚本失败数、重复模型调用数、重复工具执行数、完整 member `ZREM` 是否成功。告警口径：就绪→首个 due 的发现/开始处理超过 10s 告警；`SUSPENDED` 且无有效 lease 的成功接管超过 10s 告警；`RUNNING` 成功接管超过 `max(原 lease 剩余,0)+下一拍≤5s+取租/身份重建` 告警；`>100` 按含实际批耗时的完整公式告警，不得简化为固定追加 5s；超过 1h 未真实 EXPIRED、索引未按完整 member 清理或存在无 TTL 索引必须告警并明确失败，不得静默保留。

回滚只回退第七项：停止启动即扫与 5s 固定频率共享扫描，恢复原 2 分钟 sweep、latch 原跳过逻辑与原失败出口，共享 `retryDispatch` 只保留给第六项通知；保留原五项与第六项，不清理 Redis pending、run、decided、claim、ledger、idem 或恢复索引，索引按实际 `PTTL` 自然回收、回滚不主动删除也不重置 TTL；再次上线时历史 member 必须经权威状态幂等复核后才可处理，不伪造数据完成。
