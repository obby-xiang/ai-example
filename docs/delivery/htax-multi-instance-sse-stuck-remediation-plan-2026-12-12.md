# htax 多实例 SSE 卡顿整改方案（2026-12-12，最终四项修复）

> **文档性质**：方案定稿，不是施工记录，也不是验收证据。本仓基线 `HEAD = 67bba627`；当前仓只改本文档，未改任何生产代码、未运行测试、未提交。
> **适用范围**：htax 环境的 `SseChatEmitter` / `ResilientChatService` / `ResumeService` / `ConfirmGate`（同名类、同名方法）。
> **定位口径**：htax 源码根目录：`<HTAX_REPO>`（由施工人员在本机替换为实际路径），下文 htax 文件均以该根下的同名类/方法定位；主仓对应文件与行号**只作阅读参考**，htax 实际行号以对方源码为准。
> **结论口径**：本方案是"四项最小修改 + 七场景 + 租约 8 个单点测试"的定稿；不承诺系统绝对不出错，防回归依靠第 8 节验收矩阵与第 7 节复跑，已知事实边界见第 10.3 节。

---

## 1. 目标

在不改协议、不改 Redis 键、不引入新线程/配置/退避框架、不新增状态机的前提下，消除四类"连接还在、业务帧不来"或"驱动已死、租约仍续"的状态缺陷：

1. **唤醒订阅首订失败后无周期重试**：非驱动实例的 attach 连接永久退化为 30s 对账批补。
2. **`drivingHere` 只置位不复位**：曾驱动过该 run 的实例，在真实驱动退出后仍抑制 5s 本地保活与 30s 对账。
3. **租约续租缺少"本进程仍有续跑执行体"判据**：派发后进入续租的实例即使续跑执行体已退出，仍按快照非终态与 epoch 继续续租，形成"无 `resuming` 的死驱动仍续租"。
4. **订阅静默丢失**：Redis 频道订阅在容器内部失效（`isRegistered` 仍为 true、桶状态仍为 `SUBSCRIBED`），但本实例不再收到 wake，业务帧只能等 30s 对账批量补；必须用"有订阅者 + 未读帧 + 10s 无 wake"识别并强制重订。

目标状态：跨实例业务帧回到唤醒实时投递；曾经驱动的实例在驱动退出后恢复保活与对账；续租只在"快照非终态 + epoch 匹配 + 本进程确实仍有该 run 的续跑执行体"三者同时成立时继续；静默丢失的订阅在 10s 内被识别并强制重订，重订期间 5s 对账兜底，真实 wake 恢复后回到 30s；30s 对账与 30s TTL 继续作为既有兜底而非主路径。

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

### 2.3 明确不在本方案范围

现有证据不指向 replay/seq/归档裁剪、身份体系、终态合成、全局 reconcile 周期或 latch 语义；这些一律不改（理由见第 10 节）。本方案不引入跨实例 pending 通知、不新增 Redis 键/线程/状态机、不改变 30s TTL、不增加第二次 35s 重试、不清理 latch、不改 `PENDING_UNRESOLVED`。不使用 `PUBSUB NUMSUB`、不读 `RedisMessageListenerContainer` 内部订阅状态、不新增健康探针或拓扑分支。

---

## 3. 修改点 1：5s 节拍内重试唤醒订阅

- **文件与方法**：htax `<HTAX_REPO>\…\SseChatEmitter.java` 的同名方法 `attachKeepaliveBeat()`（主仓参考：`backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`）。
- **位置**：`attachKeepaliveBeat()` 内，`flushWakeSyncIfUnlocked()` 之后、`reconcileArchiveIfDue()` 之前，且在 `emitLock` 外。
- **必改代码**：

```text
if (!wakeRegistered.get()) {
  try { ensureWakeSubscribed(); }
  catch (RuntimeException e) {
    wakeRegistered.set(false);
    // 稳定 key 固定为 sse-wake-retry；runId + 异常对象作为最后参数
    if (logSampling.canAcquire("sse-wake-retry")) { log.warn("wake resubscribe failed runId={}", runId, e); }
  }
}
reconcileArchiveIfDue();   // 异常后仍执行，节拍不得终止
```

- **异常处理**：捕获 `RuntimeException` 后必须 ① 稳定 key `sse-wake-retry` 采样 WARN，参数含 `runId`，异常对象为最后一个参数；② `wakeRegistered.set(false)` 允许下一拍重试；③ **继续执行** `reconcileArchiveIfDue()`，不得终止节拍、不得让定时任务自我取消。采样器复用 htax 现有的固定窗口限频能力（与主仓 `LogSampling` 同形）。
- **幂等性**：`ensureWakeSubscribed()` 自带 CAS 与 `isRegistered` 复查，重复调用不会产生重复订阅；身份不可确认时回退 `false`，交给下一拍。
- **禁止修改点**：不改 `ensureWakeSubscribed` / `isRegistered` 的登记与回滚逻辑，不改订阅/退订句柄与频道名，不新增线程、配置项、退避框架，不缩短 30s 对账周期，不改身份与 SSE 协议。
- **调用链**：`attachSubscription / replayAndAttachWithStatus → ensureWakeSubscribed()` 首次登记；失败后 `attachKeepaliveBeat() → ensureWakeSubscribed()` 每 5s 重试；成功后跨实例业务帧走唤醒，不再依赖 30s 对账。
- **测试**：第 7 节场景 1（覆盖"登记返回 false"与"登记抛异常"两种），单点断言见第 8 节指标 1–4。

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
- **不新增**跨实例 pending 通知，**不新增** Redis 键，**不新增**线程，**不新增**状态机；租约 TTL 保持 30s；**不增加**第二次 35s 重试；**不清理** latch；**不改** `PENDING_UNRESOLVED`。
- **测试**：第 7.2 节的 8 个单点测试（每个方法单独运行）。

---

## 5A. 修改点 4：订阅静默丢失的强制重订

- **文件与方法**：htax `<HTAX_REPO>\…\FrameWakeListener.java` 新增 `public boolean resubscribe(String runId, WakeTarget target)`；`<HTAX_REPO>\…\SseChatEmitter.java` 新增 `checkWakeLivenessIfDue/checkWakeLiveness/forceWakeResubscribe/enterFastReconcile/leaveFastReconcile/markWakeEvidence`。
- **唯一签名**：`public boolean resubscribe(String runId, WakeTarget target)`。返回 `true` 表示新句柄已安装、旧句柄已清理、桶仍为 `SUBSCRIBED`；返回 `false` 表示未安装新句柄，但桶/目标/登记保留、`Bucket.subscription = null`，等待下一拍或 reconcile。
- **前置校验（锁内）**：登记存在且 `runId` 匹配、桶存在且目标仍在、`bucket.state == SUBSCRIBED`、`!bucket.resubscribing`；否则返回 `false` 且不改任何状态。通过后置 `bucket.resubscribing = true`、`previous = bucket.subscription`、`bucket.subscription = null`、`generation++`。

### 5A.1 旧 handle 先关后订（唯一顺序）

- 锁外先 `closeSubscription(previous, runId, identity)`，再在 `RunIdentityScope` 内 `bus.subscribeHandle(runId, nextGeneration, …)`；**不得先订后关**，否则容器可能复用僵死订阅而不重新 `SUBSCRIBE`。
- 重新进锁安装：仅当桶仍是同一对象、目标仍在、状态仍 `SUBSCRIBED` 时写入 `subscription = fresh`；否则 close 新句柄并返回 `false`。
- `Bucket.resubscribing` 是单飞闸：并发第二方立即返回 `false`，不产生第二次 subscribe；`unregister` 摘桶时新句柄会被 close，不泄漏。
- 失败只 WARN，**保留桶与目标**；`Bucket.subscription = null` 使 `isRegistered` 返回 `false`，下一拍可重试。`isRegistered` 的 `SUBSCRIBED` 分支必须同时要求 `subscription != null && !resubscribing`；`subscribedRuns()` 只统计有效句柄。

### 5A.2 失效判据与 5s 检查

- 在既有 5s `attachKeepaliveBeat()` 内、`reconcileArchiveIfDue()` **之前**调用 `checkWakeLivenessIfDue()`；`from = minDeliveredSeq()` 在节拍线程捕获，Redis I/O 与重订跑在既有有界 `deliveryExecutor`，加 `wakeLivenessCheckInFlight` 单飞；不新增线程。
- 三个条件同时成立才重订：
  1. `isAttachKeepaliveNeeded()` 为真（有订阅者、非终态、本实例非驱动方、调度器已装配）。
  2. `from >= 0`，且 `OptionalLong head = frames.lastSeqIfKnown(runId)`；**`head == null || head.isEmpty() || head.getAsLong() <= from` 直接 return，不重订**。读失败/未知不是丢失证据。
  3. `now - lastWakeEvidenceAtMs >= 10_000L`；锚点为 0 时先 `compareAndSet(0, now)` 并返回，避免 attach 后第一拍误判。
- 常量：`ARCHIVE_RECONCILE_FAST_INTERVAL_MILLIS = 5_000L`、`WAKE_SILENCE_TIMEOUT_MILLIS = 10_000L`；新增 `lastWakeEvidenceAtMs`、`wakeFastReconcile`、`wakeLivenessCheckInFlight`、`archiveReconcileIntervalMs` 字段。不改 30s 常量语义。

### 5A.3 onWake 时间戳与恢复

- `onWake(String runId, long upperBoundSeq)` 在 `runId` 匹配之后、`deliveryIdentity()` 与补帧之前执行：`long now = System.currentTimeMillis(); markWakeEvidence(now); leaveFastReconcile(now);`。wake 已到达即证明链路活着，即使后续身份不可确认也不得当作未收到。
- 重订成功时**在重订完成后**取时间：`long recoveredAt = System.currentTimeMillis(); long silentMs = recoveredAt - anchor; markWakeEvidence(recoveredAt);`；日志使用预先保存的 `silentMs`，**不得在 markWakeEvidence 之后重读新时间戳**（否则恒为 0）。
- 成功：`wakeRegistered=true`、`markWakeEvidence(recoveredAt)`、`leaveFastReconcile` 把 interval 恢复 30s、next = `recoveredAt + 30s`；失败：`wakeRegistered=false`、不更新时间戳、不调用 `ensureWakeSubscribed`，桶保留，下一拍重试。
- `ensureWakeSubscribed()` 成功分支补 `markWakeEvidence(System.currentTimeMillis())`，作为首次 attach/重建后的宽限起点。

### 5A.4 边界

- 不使用 `PUBSUB NUMSUB`、不读容器内部状态、不新增健康探针、不新增 Redis 键/频道/线程/配置/feature flag，不做 `isCluster`/实例数分支。
- 不改 `RedisFrameWakeBus`/`FrameWakeBus` 的 `publish/drainPublish/publishNow/subscribeHandle` 签名与返回；不改 `reconcileArchive*`/`deliverReconciledPage`/`minDeliveredSeq`/前端/SSE 协议/HITL 卡协议。

### 5A.5 测试

1. `FrameWakeListenerResubscribeTest.resubscribeReplacesSilentlyLostHandleAndDeliversWake`：旧句柄先 `unsubscribe:1` 后 `subscribe:2`，新句柄收到注入 wake。
2. `resubscribeFailureKeepsBucketAndNextAttemptRecovers`：订阅失败返回 `false`，桶/目标/登记仍在，下一次重试成功。
3. `resubscribeIsSingleFlightAndDoesNotDuplicateWakes`：并发第二方立即 `false`，`subscribeCalls` 不增加，wake 只投一次。
4. `SseChatEmitterWakeSilenceTest.nullHeadDoesNotResubscribe`：`lastSeqIfKnown()` 返回 `null` 时 `subscribeCalls` 不变、interval 仍 30s。
5. `noUndeliveredFrameDoesNotResubscribe`：`head <= from` 时不重订。
6. `wakeSilenceWithUndeliveredFrameResubscribesAndUsesFiveSecondReconcile`：阻塞重订时下一拍不立即重复，`silentMs > 0` 且日志使用该值；成功后 interval=5s。
7. `recoveredWakeRestoresThirtySecondReconcileWithoutDuplicatingHitlCard`：真实 wake 后 interval=30s，HITL 卡不重复。

### 5A.6 实施与回滚

1. 先落 `FrameWakeListener` 的 `resubscribing/generation/resubscribe` 与 `isRegistered/subscribedRuns`，跑测试 1–3。
2. 再落 `SseChatEmitter` 常量/字段/检查/force/enter/leave/mark，`attachKeepaliveBeat` 插入检查，`onWake` 更新时间戳，`reconcileArchiveIfDue` 改用字段，`ensureWakeSubscribed` 成功补时间戳，跑测试 4–7。
3. 回归 `FrameWakeListener*`、`SseChatEmitter*Wake*`、`SseChatEmitterCrossInstanceWakeTest`、`SseChatEmitterWakeFloorTest`、`SseChatEmitterDeliveryTest`。
4. 回滚只回退 `FrameWakeListener`/`SseChatEmitter` 与对应测试；无 Redis 键/数据清理，重启即消失；回滚后回到 30s reconcile + 客户端 `?lastSeq` 兜底。

---

## 6. 伪代码（每项 ≤10 行）

```text
// 修改 1：5s 节拍（emitLock 外）
if (!wakeRegistered.get()) {
  try { ensureWakeSubscribed(); }
  catch (RuntimeException e) { wakeRegistered.set(false); warnSampled("sse-wake-retry", runId, e); }
}
reconcileArchiveIfDue();                        // 30s 周期不变，异常后仍执行

// 修改 2：驱动边界
long token = out.beginDrive();                  // lock: drivingHere=true; gen++; return gen
try { finishTurn(...); } finally { out.endDrive(token); }
// endDrive: lock{ if (gen != token || !drivingHere.get()) return; drivingHere=false; } syncAttachKeepalive();

// 修改 3：续租判据（ConfirmGate.isStillDriving，顺序不可变）
// 快照终态 -> false；heldRunEpoch != lease.epoch -> false；
// service 缺席 || identity == null -> true；
// 否则 return resumeService.isResuming(runId, identity)；异常 -> true
// markDrivingForDispatch 条件不变：dispatchInFlight || hasActiveLatch || isStillDriving

// 修改 4：静默丢失（5s 节拍，reconcile 之前）
flushWakeSyncIfUnlocked(); checkWakeLivenessIfDue(); reconcileArchiveIfDue();
// checkWakeLiveness(from): head=frames.lastSeqIfKnown(runId);
//   if (head == null || head.isEmpty() || head.getAsLong() <= from) return;
//   if (now - lastWakeEvidenceAtMs < 10_000) return;
//   forceWakeResubscribe: enterFastReconcile(now); listener.resubscribe(runId, target);
//   成功: long recoveredAt=now(); long silentMs=recoveredAt-anchor; markWakeEvidence(recoveredAt);
//         leaveFastReconcile(recoveredAt); log(..., silentMs);  // 不再读新时间戳
// onWake: markWakeEvidence(now); leaveFastReconcile(now);  // 在身份/补帧之前
```

---

## 7. 验收：七个必验场景 + 租约 8 个单点测试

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

### 7.1A 订阅静默丢失的三个必验场景

### 场景 5：订阅静默丢失后 10s 内强制重订

A 驱动、B attach；B 的订阅在容器内部失效（桶仍 `SUBSCRIBED`、`wakeRegistered=true`），A 继续发业务帧。B 的 5s 节拍在“有订阅者 + 归档头 > `minDeliveredSeq` + 10s 无 wake”时强制重订。

预期：10–15s 内出现 `frame wake silence detected`、`frame wake resubscribed`；重订期间 reconcile=5s；新 wake 到达后 `frame wake recovered`、reconcile 回 30s；业务帧不重复、seq 无洞。

### 场景 6：未知/无未读帧不重订

B attach 后 `lastSeqIfKnown()` 返回 `null`，或归档头 `<= minDeliveredSeq()`；把 `lastWakeEvidenceAtMs` 拨到 10s 前。

预期：`subscribeCalls` 不增加、`wakeRegistered` 不变、reconcile 仍 30s；不得把读失败或未知当作丢失。

### 场景 7：重订阻塞不立即重复，恢复后 HITL 不重复

构造第 2 次 `subscribeHandle` 阻塞；B 第一次重订未完成时下一拍不得再次进入重订（单飞/`resubscribing`）；释放后成功，日志 `silentMs > 0` 且使用重订完成后的 `recoveredAt` 计算，不重读新时间戳。随后 A 发 HITL `tool_start`，B 恢复 30s，卡只出现一次。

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

---

## 8. 可量化验收矩阵

| # | 指标 | 判定 |
|---|---|---|
| 1 | 跨实例业务帧延迟（唤醒正常时） | p95 ≤ 5s；不得依赖 30s 对账 |
| 2 | 首订失败后的恢复时延 | ≤ 下一 5s 拍；`wakeRegistered` 仅在实际登记成功时为 true |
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
| 13 | 变更面 | 新增线程 0、新增配置 0、新增 Redis 键 0、新增状态机 0、跨实例 pending 通知 0；租约 TTL 仍为 30s；30s 对账周期不变；latch 未清理；`PENDING_UNRESOLVED` 未改 |
| 14 | 静默丢失识别 | 有订阅者 + `head > from` + 10s 无 wake 时 10–15s 内出现 `frame wake silence detected`；`lastSeqIfKnown()==null` 或 `head<=from` 不重订 |
| 15 | 重订单飞 | 同一桶并发重订第二方立即 false；`subscribeCalls` 不重复；旧句柄先 `unsubscribe` 后 `subscribe` |
| 16 | 恢复时延 | 重订成功后 reconcile 5s；真实 wake 到达后 30s；日志 `silentMs > 0` 且使用重订完成后的 `recoveredAt` |
| 17 | 无新资源 | 静默丢失修复新增线程 0、Redis 键 0、NUMSUB 0、拓扑分支 0；HITL 卡不重复 |

---

## 9. 上线顺序与回滚

**上线（后续施工时，按此顺序）**

1. **先落修改点 1（wake 5s 重试）**：补单点用例覆盖"登记返回 false"与"登记抛异常"；验证 `wakeRegistered` 由 false 转 true、节拍存活、无重复订阅。
2. **再落修改点 2（`drivingHere` 令牌复位）**：补单点用例覆盖旧代次不复位新代次、`finishTurn` 抛异常仍复位；验证五类出口后 `drivingHere` 为 false。
3. **最后落修改点 3（续租判据）**：先落 `ResumeService.isResuming`，再替换 `ConfirmGate.isStillDriving` 方法体，`markDrivingForDispatch` 条件原样保留；逐个运行第 7.2 节 8 个单点测试。
4. **落修改点 4（订阅静默丢失）**：先落 `FrameWakeListener.resubscribe`/`isRegistered`/`subscribedRuns` 与测试 1–3；再落 `SseChatEmitter` 失效判据/force/5s-30s/`onWake` 时间戳与测试 4–7（含 `null` 不重订、阻塞重订不立即重复、`silentMs > 0`）。
5. **联合验收**：单实例 + 双实例 A/B 环境跑完第 7.1/7.1A 节七个场景，并复跑第 7.2 节 8 个单点测试；观察唤醒重试、`drivingHere`、attach 保活、静默重订、续租停止、A/B 接管（派发与 resume 各 1 次）、30s 对账、seq、租约键与 epoch。
6. **发布**：先 canary 一个实例，再滚动；无配置、无 Redis 键、无数据库变更，新旧实例协议兼容。滚动期间旧实例仍可能表现原缺陷，属预期短暂窗口。
7. **发布后监控**：唤醒重试成功率、`drivingHere` 长时间为 true 的实例数、attach 保活活跃数、`frame wake silence detected/resubscribed/recovered`、reconcile 5s/30s 切换、续租调用数与停止时延、A/B 重复派发计数（应为 0）、跨实例帧延迟、合成终帧计数（应为 0）、seq 缺口/重复。

**回滚**

- 四项均为进程内逻辑，无数据迁移；直接回退到上一版本二进制即可，无需清理 Redis 键、归档或租约。
- 若只回退第四项：`FrameWakeListener.resubscribe` 与 `SseChatEmitter` 的静默检测/5s 切换恢复旧实现，回到“30s reconcile + 客户端 `?lastSeq` 重连”兜底；桶与订阅随进程重启消失，无遗留状态。
- 若只回退第三项：`isResuming` 与 `isStillDriving` 恢复旧实现即回到"快照 + epoch"口径，续租行为随二进制回滚，无遗留状态。
- 在飞轮次沿用现有 resume/reattach 恢复；本方案不持久化新状态，回滚不产生孤儿数据。
- 若仅 canary 异常，回退 canary 实例即可，无需改配置或清缓存。

---

## 10. 为什么四项、哪些不改

### 10.1 四项各自关闭一条独立路径

1. **wake 重试**：首订失败后无周期重试 ⇒ 非驱动连接只能靠 30s 对账；5s 节拍内重试把恢复时延压到一拍。
2. **`drivingHere` 复位**：曾驱动实例在真实退出后仍为 true ⇒ 5s 保活与 30s 对账同时被抑制；令牌复位让该实例恢复两条兜底（修改 1 在该实例上才有执行机会）。
3. **续租判据**：`isStillDriving` 只看快照与 epoch ⇒ 续跑执行体退出后仍续租，形成死驱动占租约、其他实例无法干净接管或重复驱动；补 `isResuming` 后，续租与"本进程是否仍有执行体"绑定，`hasActiveLatch` 仍保护真实等待方。
4. **订阅静默丢失**：`isRegistered` 只看桶状态 ⇒ 句柄失效后仍返回 true，`wakeRegistered` 阻止重试；失效判据 + `resubscribe` 在桶/目标保留的前提下先关旧句柄再订新句柄，10s 内自愈，5s 对账兜底。

### 10.2 明确不改

- 不增加跨实例 pending 通知；不新增 Redis 键、线程、状态机；租约 TTL 保持 30s；不增加第二次 35s 重试（`scheduleLeaseRetry` 不动）；不清理 latch；不改 `PENDING_UNRESOLVED`。
- 归档/回放/seq 正常 → 不改 replay、归档与序号；30s 对账正常且是兜底 → 不缩短周期；5s 心跳机制正常 → 不新增心跳。
- 身份、终态合成、SSE 协议、Redis 键均无证据指向问题 → 不改；不引入业务静默超时，不合成终帧。
- 不在终态方法分散复位 `drivingHere`；不区分真实 latch 与残留 latch。

### 10.3 已知事实边界（不作为新增工作）

1. `wakeRegistered=true` 但底层注册静默丢失：本方案用"有订阅者 + 未读帧 + 10s 无 wake"识别并强制重订，恢复期 5s 对账；不使用 NUMSUB，不保证 Redis 容器内部状态可见。
2. 驱动线程永不返回：`finally` 不执行，`endDrive` 不会复位。
3. 残留 latch：`hasActiveLatch` 保留意味着残留 latch 仍按活跃保护，可能多续租若干拍，直到 latch 自然消失。
4. 服务缺席、`identity == null` 或状态读取异常：`isStillDriving` 保守返回 true，可能延长"无执行体仍续租"的窗口，直到上述条件恢复。

以上边界由第 8 节指标 1、3、5、9、10 观测；超出阈值时另立证据处理。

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
  Note over A: 驱动退出后 endDrive 清 drivingHere；续租仅在快照非终态 + epoch 匹配 + isResuming=true 时继续
```
