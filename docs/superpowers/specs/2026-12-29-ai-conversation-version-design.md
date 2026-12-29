# AI 对话主版本停止写入设计（V4）

## 1. 目标

用一个整数主版本标识 AI 会话。主版本升级后，新版本实例拒绝旧版本会话的一切继续对话和后台业务写入，但保留历史读取、用户手动新建及 DELETE/自动 purge 清理。

本方案替代此前 V3 及 ADDENDUM 的门禁清单，重新对账当前代码 `a42ffce1`。模型配置和知识库的 `AiReleaseCacheVersion` 与本会话主版本完全无关。

## 2. 用户已确认的发布口径

- 支持滚动部署。
- 不处理新旧实例混跑期间的一致性问题，接受该窗口内旧二进制仍可能写旧会话。
- 新二进制仍须拒绝旧版本写入；全部实例更新后，旧会话自然只读停写。
- 不增加 Redis 全局版本、发布状态机、滚动协调、动态 CAS 或停实例要求。
- 不自动新建会话、不自动重发旧输入。

## 3. 唯一版本事实

新增 `AiConversationVersionGuard`，后端硬编码 `CURRENT = 1L`。

新会话通过现有 `POST /api/ai/session` 的 `SET NX` 创建锚点时，在现有 JSON 中增加不可变整数 `conversationVersion`。只有这个受控新建入口可以创建带版本的锚点；chat、恢复或读取不得为缺失锚点自动补建 CURRENT。

版本不复制到 `RunSnapshot`、pending、transcript、frame、memory、RecoveryChain、索引成员或前端协议，不新增 run→session 反向索引。

已有锚点撞号时直接返回 `EXISTED`，由发号入口换号；不得覆盖版本或为撞号旧锚点续期。`hasExistingSession` 等存在性读取不再兼任隐式登记。

`SessionPurgeGuard.arm/disarm` 合并锚点 JSON 时必须保留 `conversationVersion`，purge guard/pending 状态优先于版本判定。

## 4. 判定与对外语义

Guard 读取 `ai:session:<tenant>:<user>:<sessionId>`，返回明确状态：`CURRENT`、`UNSUPPORTED`、`INVALID`、`NOT_FOUND`、`UNAVAILABLE`、`PURGING`，不得用布尔值折叠未知状态。

| 情况 | 用户写入口与 status | 普通只读入口 | 后台候选 |
| --- | --- | --- | --- |
| CURRENT | 允许 | 允许 | 允许 |
| 合法非当前整数版本 | 409 `AI_CONVERSATION_VERSION_UNSUPPORTED` | 返回现有只读数据，但不续期、不清理、不重挂 | 跳过全部业务写入 |
| 锚点存在但版本缺失、非整数或不可解析 | 503 `AI_CONVERSATION_VERSION_INVALID` | 直接会话读取 503；混合列表不清理不可判定项、不谎报清理 | 跳过写入 |
| 锚点不存在 | 沿用现有 expired/not-found | 可保留现有只读投影，但禁止续期、清理和其他写入 | 跳过写入 |
| Redis 读取异常或结果不可知 | 503，不得冒充旧版或过期 | 503；混合列表仅保留现有可读投影且不清理 | 跳过写入，不进入重试 |
| PURGING | 沿用 `SESSION_PURGED` | 沿用现有 purge 语义 | 仅 purge 清理链允许 |

首版之前已经存在的无版本锚点属于 INVALID，不回填、不默认 CURRENT。只有带版本发布后创建、以后又遇到主版本升级的锚点才属于合法 UNSUPPORTED。

混合 run 列表中，合法旧版本条目仍按现有投影返回；snapshot 缺失、非法 member 或版本不可判定的条目不做 ZREM/索引清理，也不伪造清理成功。

## 5. 准入门禁，而非存储层重复版本化

版本在单个二进制内不可变。用户请求或后台候选一旦以 CURRENT 准入，其后续 driver、frame、memory、transcript、lease watchdog 和收尾不再重复读取版本。滚动混跑窗口按第 2 节明确接受，不试图用额外存储校验弥补。

### 5.1 用户写入口

以下入口在第一个 SessionGate、clientRequest、context CAS、pending、frame、取消旗标、恢复队列、lease 或业务工具副作用前调用 Guard：

- `POST /chat`；版本判定先于 duplicate/clientRequest 短路，保证合法旧版本返回版本错误而非普通 BUSY。
- `POST /confirm`、`POST /frontend-tool-result`；覆盖 `isActiveRunTouched` 和 `applyWorkspaceContext` 之前的写。
- `POST /runs/{runId}/resume`；先只读 snapshot/session/version，再申请 lease。
- `POST /cancel/{runId}`、`POST /cancel/client-request`；无 snapshot/sessionId 可解析时失败关闭，不写取消旗标或墓碑。
- 非 probe `GET /events/{runId}`；旧版本不 touch、不自动重挂、不 self-heal、不交棒或续跑。

`ResilientChatService.chat` 在 session ensure、memory clear、run/transcript 创建前再次校验，防止绕过 Controller。`ResumeService.resumeWithReason` 在 `acquireRunLease` 前先只读解析版本；`resume(Lease)/resumeInternal` 在 lease renewal、loadResume 和终态对账前再次校验，覆盖调用方已持 Lease 的路径。

### 5.2 后台再入点

以下每个候选或公开服务入口在首个业务副作用前校验；不把 Guard 下沉到 `RunStore.save`、通用 cancel、各个 Lua 或 purge 共享低层：

- `StartupResumeRunner`：启动到期预收敛、terminal reconcile、runtime cancel/expiry/resume、offer 和 work handler 前。
- `ResumeService` 恢复发现：`appendDiscovered` 在 snapshot/context 校验后、进入 `recoveryRun` 前逐候选判定，覆盖 `reconcileRecoveryDue/reconcileTerminalRecoveryCandidate` 的 due/index/terminal frame 写；合法旧版不进入 `recoveryRun`，无 snapshot、非法 member 或不可知身份不删不写。
- `RedisRecoveryWorkQueue`：`doOffer`、`claimRun`、每个 reconcile entry 和 handler 前。
- `ConfirmGate`：用户决策服务入口、到期收敛、外部 cycle/直接 dispatch 的 offer/claim/lease 前；由已准入 chat/resume 驱动的内部 await、frame 和正常收尾不重复检查。
- `ResumeNotifyListener`：offer verification、通知 handler、terminal reconcile 和 trigger 前。
- `CancelledRunFinalizer.runAttempt`：普通取消收尾和任何重排前；purge 直接调用 `cancelConfirmed` 不经过此门。

合法 UNSUPPORTED、INVALID、UNAVAILABLE、无 snapshot、无 sessionId、非法 member 均不得产生 ready/index/payload/claim/lease/fence/due/frame/transcript/memory/活动/TTL 写入。

已 claim 的旧版本 work 使用本地有界丢弃：不写 complete/handoff/retry/release，不进入 handler failure，不补终帧，不主动重排；持久数据交给 TTL 或 purge。全局 scan lease 等不隶属于某个旧会话的协调锁可保留，但不得为旧候选建立 run 级锁或租约。

### 5.3 读取的副作用

合法旧版本允许读取 history、context、runs、run、current、pending、probe 等现有只读投影，但以下写路径必须跳过：

- `ConversationTranscriptStore.readPage` 的活动续期；
- `RedisContextStateStore.readStrict/readEvents` 的 renewal 或直接 `EXPIRE`；
- `AiSessionService.onUserSessionRead/refreshUserActivity` 的续期；
- `RunStore.isActiveRunTouched` 的 active/run/session/activity/TTL 写；
- `RunStore` 的 run-list 死成员清理、recovery prune/defer/advance/ensure；
- 非 probe events 的 reattach/self-heal。

`SessionActivityRenewal.renewActivity` 在 throttle `SET NX` 之前统一判定；无 renewal 装配时的直接 `EXPIRE` 同样判定。purge 清理不依赖这些普通续期旁路。

## 6. purge 唯一清理例外

`DELETE /session/{id}` 与自动 purge/retry 允许完整执行 pending/guard、取消旗标、终态收敛、memory/transcript/run/context/session 删除、索引清理、锁释放和验证。

`ResumeService.cancelConfirmed` 是普通取消与 purge 共用方法，不在其中无条件拒绝版本。普通调用方在入口或 attempt 前拦截；purge 直接调用保持允许。不得新增通用 bypass 参数，不得借 purge 恢复模型、执行工具或创建业务任务。

## 7. 前端只读与新建

- 增加独立 `versionStopped` 状态和集中 `isSessionReadOnly`/写阻断判断，不增加第二套状态机，不持久化该状态。
- 在 `loadHistory` 或所有恢复路径共用的单一 store 准入函数中执行 status-first：已有 sessionId 时先等待版本检查，非版本停止才能启动 loadContext/loadHistoryInner/reattach/reconnect/resume；`enterIdentity` 持久指针恢复、非组件重试和认领路径同样经过此门。组件挂载/pageshow 只复用该检查，不替代 store 门禁；自动恢复和重连不再 fire-and-forget。
- `checkSessionStatus` 在 UNKNOWN 前识别且仅识别 `409 + AI_CONVERSATION_VERSION_UNSUPPORTED`；其他 409、503 和网络错误不得冒充版本停止。
- chat/confirm/frontend-tool-result 等直接收到版本 409 时同样收敛到 versionStopped。
- 输入、发送、HITL、表单、继续、停止、取消、重试、回到进行中和自动恢复均禁用或短路；迟到帧不再驱动旧会话。
- 历史消息、镜像和新建按钮保留；显示独立文案“此对话版本已停止，请新建对话。”，不复用 SESSION_EXPIRED/PURGED。
- 只有用户显式新建才走现有 resetSession/newChat；不自动清 sessionStorage、不自动 purge、不自动重发旧输入。

## 8. 不做

- 不做 SemVer、MINOR/PATCH、迁移、回填、双读双写、版本协商、多版本服务或兼容层。
- 不做 Redis 全局版本、滚动一致性协调或停实例发布。
- 不在所有 Redis/Lua 写点重复版本检查，不给每个数据类型复制版本字段。
- 不仅拦 `/chat` 就宣称覆盖完成，也不以滚动混跑窗口为由放弃新二进制的入口和后台门禁。

## 9. 验收

1. 新锚点写入 CURRENT；已有锚点不覆盖、不续期；chat/恢复不能隐式补建锚点。
2. 每个用户写入口在首个副作用前拒绝旧版，无 Redis/TTL/lease/index/frame 变化。
3. 每个后台再入点对旧版、无 snapshot、非法 member 和存储未知均零业务写入；已 claim work 不写 complete/retry/release。
4. 合法旧版读取保留，所有续期/清理/重挂被禁止；INVALID 与 UNAVAILABLE 不冒充合法旧版。
5. 带活跃 run 的旧版 DELETE 和自动 purge 能完成；普通 cancel/finalizer 无写入。
6. 前端挂载、连续刷新、pageshow、自动恢复和直接 409 都进入只读；手动新建得到新 sessionId 且不重发。
7. CURRENT 的现有对话、工具、恢复、读取和清理行为不变。
8. 滚动混跑窗口仅按用户明确接受记录，不声称该窗口零写入；验收针对新版本实例。
