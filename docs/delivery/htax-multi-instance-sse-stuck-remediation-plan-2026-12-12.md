# htax 多实例 SSE 卡顿整改方案（2026-12-12）

> **文档性质**：方案稿，不是施工记录，也不是验收证据。本仓基线 `HEAD = 5a27ecca`，本次仅新增本文档，未改任何生产代码、未运行测试、未提交。
> **适用范围**：htax 环境的 `SseChatEmitter` / `ResilientChatService`（同名类、同名方法）。
> **定位口径**：文中行号取自本仓当前源码，**只作阅读参考**；htax 侧一律按**同名类/方法**定位，实际行号以 htax 源码为准。
> **结论口径**：本方案是"两处最小修改 + 四场景验收"，不承诺系统绝对不出错；防回归依靠第 7 节验收矩阵与第 6 节场景复跑，剩余风险见第 9.2 节。

---

## 1. 目标

在不改协议、不改 Redis 键、不引入新线程/配置/退避框架的前提下，消除两类"连接还在、业务帧不来"的状态缺陷：

1. **唤醒订阅首订失败后无周期重试**：非驱动实例的 attach 连接永久退化为 30s 对账批补。
2. **`drivingHere` 只置位不复位**：曾驱动过该 run 的实例，在真实驱动退出后仍抑制 5s 本地保活与 30s 对账。

目标状态：跨实例业务帧回到唤醒实时投递；曾经驱动的实例在驱动退出后恢复保活与对账；30s 对账继续作为兜底而非主路径。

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

### 2.3 明确不在本方案范围

现有证据不指向 replay/seq/归档裁剪、身份体系、终态合成或全局 reconcile 周期；这些一律不改（理由见第 9 节）。

---

## 3. 修改点 1：5s 节拍内重试唤醒订阅

- **位置**：`SseChatEmitter.attachKeepaliveBeat()`，在 `flushWakeSyncIfUnlocked()` 之后、`reconcileArchiveIfDue()` 之前。
- **条件**：`!wakeRegistered.get()` 时调用 `ensureWakeSubscribed()`。
- **异常处理（K3 修正 1）**：
  - 捕获 `RuntimeException` 后必须做三件事：① 用**稳定 key 采样 WARN**，日志参数携带 `runId`，异常对象作为最后一个参数（保留 Throwable 与上下文）；② `wakeRegistered.set(false)` 以允许下一拍重试；③ **继续执行** `reconcileArchiveIfDue()`，不得因该异常终止节拍、不得让定时任务自我取消。
  - 采样器复用现有能力（本仓为 `LogSampling`；htax 若无同名能力，用等价的固定窗口限频），稳定 key 建议 `sse-wake-retry`。
- **幂等性**：`ensureWakeSubscribed()` 自带 CAS 与 `isRegistered` 复查，重复调用不会产生重复订阅；身份不可确认时回退 `false`，交给下一拍。
- **不新增**：线程、配置项、退避框架；不缩短 30s 对账周期。
- **调用链**：`attachSubscription / replayAndAttachWithStatus → ensureWakeSubscribed()` 首次登记；失败后 `attachKeepaliveBeat() → ensureWakeSubscribed()` 每 5s 重试；成功后跨实例业务帧走唤醒，不再依赖 30s 对账。

---

## 4. 修改点 2：驱动令牌与 `drivingHere` 复位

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

---

## 5. 伪代码（10 行内）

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
```

---

## 6. 四个必验场景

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

---

## 7. 可量化验收矩阵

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
| 9 | 变更面 | 新增线程 0、新增配置 0、Redis 键/协议字段 0 变化；30s 周期不变 |

---

## 8. 上线与回滚

**上线（后续施工时）**

1. 按两处修改实现，先补单点用例：首订失败重试（false / 抛异常）、旧代次不复位新代次、`finishTurn` 抛异常仍复位。
2. 单实例 + 双实例 A/B 环境跑完四个必验场景，观察唤醒重试、`drivingHere`、attach 保活、30s 对账、seq。
3. 先 canary 一个实例，再滚动发布；无配置、无 Redis 键、无数据库变更，新旧实例协议兼容。滚动期间旧实例仍可能表现原缺陷，属预期短暂窗口。
4. 发布后监控：唤醒重试成功率、`drivingHere` 长时间为 true 的实例数、attach 保活活跃数、跨实例帧延迟、合成终帧计数（应为 0）、seq 缺口/重复。

**回滚**

- 直接回退到上一版本二进制即可；无数据迁移、无 Redis/归档清理。
- 在飞轮次沿用现有 resume/reattach 恢复；本方案不持久化新状态，回滚不产生孤儿数据。
- 若仅 canary 异常，回退 canary 实例即可，无需改配置或清缓存。

---

## 9. 为什么两处足够、哪些不改

### 9.1 两处缺一不可

证据中的两个独立状态问题正好对应两处修改：唤醒首订失败后无周期重试（修改 1 提供"下一拍重试"）；`drivingHere` 真实退出后不复位（修改 2 让曾驱动实例重新具备 5s 节拍，修改 1 在该实例上才有执行机会）。

### 9.2 明确不改与已知边界

- 归档/回放/seq 正常 → 不改 replay、归档与序号。
- 30s 对账正常且是兜底 → 不缩短周期（缩短会把兜底变成常态负载）。
- 5s 心跳机制正常 → 不新增心跳。
- 身份、终态合成、SSE 协议、Redis 键均无证据指向问题 → 不改；不引入业务静默超时，不合成终帧。
- 不在终态方法分散复位 `drivingHere`，避免 `suspended()` 发帧时驱动仍在 park/await、`complete()` 由订阅关闭触发等误复位。
- **已知边界（不承诺绝对不出错）**：
  1. 若 `wakeRegistered=true` 但底层注册已静默丢失，本方案不做每拍探活——仍会退化为 30s 对账，但不会永久失聪；
  2. 若驱动线程永不返回，`finally` 不会执行——该情形不在当前证据内，需另立证据再改。
  上述两类由第 7 节验收矩阵监控指标 1、3、5 观测，超出阈值时另案处理。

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
```
