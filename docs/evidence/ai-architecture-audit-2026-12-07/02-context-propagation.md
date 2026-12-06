# AI 对话上下文传播只读审查

> **文档性质：静态审查证据，不是批准修改清单。文中后续方向仅为审查建议；未经用户明确命令不得修改，部分结论需再次确认。**

## 0. 范围与结论

- 审查对象：`ai-example` 仓库（HEAD `cebae613`），仅 AI 对话非测试代码。
- 排除：KB（`ai/kb/**`）、模型配置/provider（`ai/config/**` 的模型配置读写）、其他业务域；未启动服务、未运行测试、未修改代码。
- 结论：**未确认当前生产可达的跨身份读写。** 已覆盖的后端主链中，租户/用户身份在 Redis 键、进程内表、恢复入口和 SSE 投递面上基本都有显式来源与清理；F1/F2/F3 等为**待补证据、纵深防御或信息级**事项，不能据此认定当前存在跨身份读写。F4/F5 为 latent/当前不可达，F6 在缺少“身份切换撤销”规格时不构成缺陷。下文按复核后的严重度排序，未覆盖处明确标注为未覆盖。

### 严重度摘要（K3 复核后）

| 编号 | 复核后级别 | 当前生产可达性 | 结论 |
| --- | --- | --- | --- |
| F1 | 需补证据 / 当前低 | 未确认；当前无生产 UI 调用 `switchIdentity` | 保留为未来切换身份时需冻结身份/session/epoch 的加固项 |
| F2 | 低（纵深防御） | 生产可能无信封，但跨身份需“残留身份 + 同 UUID”组合 | 建议加固，不认定为已发生跨身份读写 |
| F3 | 信息级 | 响应守卫足够 | 请求出口卫生问题，非安全缺陷 |
| F4 | latent | 当前 HTTP 路径被 `ownedRun`/准备中前置拦截 | 缺少强制不变量，非当前可利用路径 |
| F5 | 低 | 当前调用点均在记录作用域内 | 当前不可达的写入顺序加固 |
| F6 | 非缺陷（无规格） | — | 无“切换身份即撤销”规格，旧任务按旧身份继续属隔离设计 |


## 1. 传播链核对

| 段 | 证据 | 结论 |
| --- | --- | --- |
| HTTP 请求 → 身份 | `TenantIdentityFilter` 校验头并 `useContext`，`finally` 关闭：`TenantIdentityFilter.java:119-151`；排除面只限 health/tools/tenants 与模型配置子树 | 通过：缺头/非法/未登记组合 400，池化线程无身份残留 |
| 请求 → 运行线程 | `aiRunExecutor`/`aiResumeTrigger` 用 `RequestContextTaskDecorator`（`TtlRunnable`）在提交时抓身份：`AiExecutorConfig.java:96-105, 207-216, 231-235`、`RequestContextTaskDecorator.java:18-19` | 通过：首轮/续跑驱动线程有请求身份 |
| 模型流式 → 工具执行 | 请求冻结执行信封（tenant/user/runId）：`ResilientChatService.java:1247-1249`；工具入口先按信封/快照开记录身份：`SpToolCallingManager.java:866-892` | 基本通过：生产路径有信封；无信封时的回退见 F2 |
| 工具 → 超时/Future 线程 | `submitBounded` 提交时抓 `TenantUser`，池线程内重新开作用域：`SpToolCallingManager.java:3564-3575` | 通过 |
| 确认门/前端回灌/到期 | HTTP 入口由 Filter 建身份；租约重试与前端到期按提交时记录身份携带并在定时线程重开：`ConfirmGate.java:1516, 2726-2734, 3011-3018` | 通过 |
| 续跑/租约接管 | `ResumeService` 入口固定 `LocalRunKey` 与记录作用域，`loadResume` 按快照身份开 scope：`ResumeService.java:930-940, 1268, 2576` | 通过 |
| 取消收尾/重试 | 交棒只接受显式身份，任务携带 `TenantUser`，执行体开记录作用域：`CancelledRunFinalizer.java:221-255, 348`、`ConfirmGate.java:2726-2734` | 通过 |
| 启动/运行期扫描 | 候选来自复合索引成员，按候选身份逐条开 scope：`StartupResumeRunner.java:685, 1446-1459` | 通过 |
| SSE 出帧/投递/重挂 | 写出器身份以记录为准，出帧/投递/唤醒各自 `RunIdentityScope.open`：`SseChatEmitter.java:1045-1050, 1269-1277, 4685-4687, 4742-4762, 5445-5457, 5863-5875`；attach 保活线程显式 `denied()`：`AiSseDeliveryResource.java:91-96` | 通过；hint 回退见 F4 |
| 跨实例唤醒 | 频道名显式含身份，订阅回调按固定身份开 scope：`RedisFrameWakeBus.java:255-268, 305-309`、`FrameWakeListener.java:218-230` | 通过 |
| 历史/记忆 | 记忆 advisor 从信封/发起线程解析身份，读写每次开 scope：`IdentityBoundChatMemoryAdvisor.java:188, 264-275`；transcript 写入使用快照身份：`ConversationTranscriptStore.java:342-345, 432-440` | 通过 |
| 快照归属 | 键按身份拼；读回再核记录身份：`RunStore.java:2824-2875`；写入拒绝 0/0 与错身份：`RunStore.java:1634-1645` | 通过；`putPending` 见 F5 |

## 2. 发现

### F1（需补证据 / 当前低）切换身份期间 `send()` 的请求出口窗口

**复核结论**：`ensureSession()` 已有 `sessionEpoch`/`sessionGateToken`/身份指纹守卫（`frontend/src/stores/ai.ts:12920-13005`），会在身份/代次变化时丢弃发号结果；当前前端**没有生产 UI 调用** `switchIdentity()`（`stores/ai.ts:12797` 仅定义），唯一实际进入 `enterIdentity()` 的生产路径是目录初始化/默认身份（`loadTenantDirectory` → `:12743`）。因此“旧会话 + 新身份发旧正文”**未确认可在当前生产触发**，降级为“需补证据/当前低”。

仍需保留的窗口：`claimSessionOwnership` 等会话后校验虽会等待，但并未把“请求发出”与“身份/会话/epoch 三元组”完全封死；若未来提供身份切换 UI，或目录初始化与用户输入并发，`send()` 在 `await ensureSession()` 后仍应重新校验。

**位置/调用链**

- `frontend/src/stores/ai.ts:9062` `send()` → `:9081` `const sessionId = await this.ensureSession()` → `:9319` `await aiApi.chat(...)` → `frontend/src/api/sse.ts:954` `streamChat()` → `:973-980` fetch 头使用 `...identityHeaders()`（读取**请求发出时**的当前身份）。
- 若未来接入切换：`switchIdentity()`（`:12797`）→ `enterIdentity(forceNewSession)`（`:12837`）→ `adoptFreshSession()`（`:13043`）；后者同步清空 `this.sessionId`、递增 `roundEpoch/sessionEpoch`、中止旧传输并清空 `messages`。
- 后端：`AiController` → `AiSessionService.ensure(sessionId)`（`AiSessionService.java:152`）→ `isEnsureInternal`（`:227`）按当前请求身份“存在则续期、不存在则登记”，不校验 sessionId 是否曾由同一身份发号。

**风险**：在“确有身份切换”的前提下，旧正文可能以新身份的新会话被处理，且新身份工作区上下文参与模型/工具调用。这是**未来切换功能的隐私边界加固点**，不是当前已确认的生产缺陷；`adoptFreshSession` 的 `messages=[]` + 轮次纪元只能隔离旧响应，不能阻止新请求发出。

**最小修复（未来接入切换时必做，不是本轮缺陷修复）**

1. `send()` 在 `await ensureSession()` 前捕获 `const identityAtSend = this.sessionIdentity`；恢复后校验 `this.sessionId === sessionId && isSameIdentity(this.sessionIdentity, identityAtSend)`，不成立直接 `not-sent`。
2. 让 `streamChat` 接受显式身份/Headers（`SseStreamOptions` 增加 `identity?: AiIdentity`），在 `:979` 用 `identityHeaders(options.identity)`，不要读取全局当前身份。
3. 若未来要防止后端把旧 sessionId 当作新身份的新会话，再考虑在 `/chat` 校验“sessionId 由当前身份发号”（需要新增发号归属记录，属协议变化）。

### F2（低，后端纵深防御）工具执行缺少可信信封时沿用线程身份读快照

**位置**：`SpToolCallingManager.java:876-877` 在 `recordIdentityScope(envelope, runId)` 内执行 `store.get(runId)`；`:4822-4826` 当信封缺失/不可恢复时返回 `NO_RECORD_SCOPE`，**不建立也不清空**身份，注释明确“沿用调用线程身份”。

**调用链**：Spring AI 官方工具线程 → `SpToolCallingManager.executeToolCalls` → `executeToolCallsInLocale` → `recordIdentityScope`（无信封）→ `RunStore.get(runId)`（`RunStore.java:2824`，键由当前身份拼）→ 后续 `RunIdentityScope.open(snapshot.tenantId, snapshot.userId)`。

**触发条件与可达性**：生产首轮/续跑正常由 `ResilientChatService.toolContext` 注入信封（`:1247-1249`），但“快照为空/信封缺失/`createdBy` 不匹配”在异常/降级装配下**可能发生**。要形成跨身份读，还需同时满足：执行线程残留了**另一身份**（官方 Reactor 或未装饰池线程）且该身份下存在**相同 runId** 的快照；runId 是 UUID（`AiController.java:373`），组合概率极低。因此这是**纵深防御缺口**，不是已确认的跨身份读写。

**最小修复（建议加固，非本轮阻断项）**：在 `recordIdentityScope` 无可用信封且 `runId` 非空时返回 `RunIdentityScope.denied()`，让首次读按“无身份”失败关闭；或在 `toolContext` 中始终附带显式 `tenantId/userId`（即使快照为空）并只信这一份。勿在池线程上读 ambient 身份。

### F3（信息级，前端请求出口）history/reattach/probe 在请求时读当前身份

**位置**

- `frontend/src/stores/ai.ts:5932` `history = await aiApi.history(this.sessionId, ...)`（`aiApi` 走 `api/http.ts:160-172` 的拦截器，仅补缺省头）；响应后有 `sessionId/generation` 校验（`:5936, 5952`）。
- `frontend/src/stores/ai.ts:9620` `reattachActive` → `api/sse.ts:1099` `reattach()` → `openLiveStream` 的 `:843` `...identityHeaders()`。
- `api/sse.ts:731` `probeReattach()` 同样使用动态 `identityHeaders()`。

**复核结论（信息级）**：响应侧已有 `sessionId`/`roundEpoch`/`sessionEpoch`/`isCurrentRound` 守卫；`adoptFreshSession` 会递增代次并丢弃旧响应，`/history` 不创建会话、reattach 读不到旧身份帧，**未发现跨身份正文读取**。仅在“确有身份切换”时存在请求出口卫生问题（新身份访问旧 sessionId/runId 可能得到无意义 404/503），不构成安全缺陷，降为信息级。

**建议（非必须）**：这些入口进入时捕获 `identityAtEntry`，请求显式携带 `identityHeaders(identityAtEntry)`；`await` 后除 `sessionId/epoch` 外再校验 `isSameIdentity(this.sessionIdentity, identityAtEntry)`。未来接入身份切换 UI 时再实施。

### F4（低，后端潜在）SSE 写出器在“记录不存在”时缓存构造线程身份

**位置**：`SseChatEmitter.java:788` 构造时保存 `requestIdentityHint`；`:5772-5790` 用 hint 读记录，记录不存在时**直接缓存 hint** 作为 `deliveryIdentity`；`:5791-5797` 读异常时本拍返回 hint（不缓存）。

**风险**：若将来出现“用身份 A 的写出器处理尚未创建、最终由身份 B 创建的 runId”的调用点，A 的帧会按 A 的身份归档/投递/续期。当前 HTTP 路径在 `AiController` 先 `ownedRun`/`preparingOrUnknown`（`:1262, 1292, 1539`），`HostForm` 只在快照存在后创建写出器，`submitChat` 与创建者同身份，故**未发现当前可利用路径**；这是缺少强制不变量的 latent hazard。

**最小修复**：`RunRegistry.of(runId, expectedIdentity)` 或 `of(runId, creationIdentity)` 显式传入身份；`SseChatEmitter` 只在“本轮由本调用创建”时缓存 absent-record hint，否则记录不存在就保持未解析并重试。不要把“记录尚未创建”无条件当成“hint 就是主人”。

### F5（低，后端写入顺序）`saveSuspended` 先写 pending hash，后核快照归属

**位置**：`RunStore.java:3912-3935`：先对 `PENDING` 条目逐个 `putPending`（`:3939`，键按当前身份），再 `get(runId)` 取快照并保存；`putPending` 本身没有记录归属校验。

**风险**：错身份/残留身份的调用方会先在自己的命名空间写入一批 pending，随后 `get(runId)` 为 null 抛错；不会跨身份读，但会留下无主 pending 污染，违反“先核归属再写”。当前 `HostForm`/`ConfirmGate`/`SpToolCallingManager` 调用点均在记录作用域内，未发现可达的生产路径。

**最小修复**：`saveSuspended` 先按记录身份读取并核对快照，再写 pending；或提供 `putPending(runId, tenantId, userId, pending)` 的显式身份重载并在内部校验。

### F6（非缺陷，无撤销规格）不存在租户/用户的“身份 epoch”

**位置**：`TenantUser.java:17-27` 只有 `tenantId/userId`；`RunIdentityScope`/`RequestContextUtils` 没有身份代次或撤销位。现有 epoch 是 run 的 lease/fence epoch（`LeaseService.java`）与前端的 `sessionEpoch/roundEpoch`，都不表示“身份已切换、旧任务作废”。

**复核结论**：当前规格没有“切换身份即撤销旧身份所有后台工作”的要求；旧异步任务以旧 `TenantUser` 继续写旧身份的键/旧轮，是**归属旧轮**的隔离设计，不会触碰新身份数据，因此**不算缺陷**。只有当产品明确要求“切换身份 = 撤销旧后台工作”时，才需要新增 tenant/user epoch 并让写门/续跑/取消重试比较；在此之前不得把“旧任务继续”误判为串身份。

## 3. ThreadLocal/异步清理核对

通过项（静态证据）：

- HTTP 身份作用域 `try-with-resources` 关闭，无旧值即清空：`TenantIdentityFilter.java:151`、`RequestContextUtils.java:113-140`。
- 受管池装饰：`AiExecutorConfig.java:105, 216, 231-235`；调度器 `TtlExecutors`：`:138, 170`。
- 裸池但任务体内显式开记录身份：
  - `aiToolTimeoutExecutor`：`SpToolCallingManager.java:3564-3575`；
  - `ContextSummaryClient`：`ContextSummaryClient.java:176-180`；
  - `aiSessionPurgeRetryScheduler`：`SessionPurgeRetryRunner.java:298-304, 429-432`；
  - `aiResumeLeaseRetryScheduler`/`aiCancelFinalizeRetryScheduler`：`ConfirmGate.java:3011-3018`、`CancelledRunFinalizer.java:348, 405`；
  - `StartupResumeRunner` 自管扫描池：`:685, 1446-1459`。
- SSE attach 保活线程显式 `RunIdentityScope.denied()`，避免继承首个触发者：`AiSseDeliveryResource.java:91-96`；写出器/投递/唤醒在各自任务体内按记录身份开 scope（见第 1 节）。
- MDC 不是身份：`AiTrace.wrap/wrapCallable` 抓取并恢复 MDC（`AiTrace.java:180-215`），身份另由 TTL/`RunIdentityScope` 承担；没有用 MDC 代替 tenant/user。
- 取消/拒绝的 `traceToolAborted` 位于工具执行作用域内，且 `SpToolCallingManager` 的批入口由记录身份 scope 包裹：`:876-892`。

**未覆盖**：KB 调度器（`CachedKbSource`/`KbSchedulerConfig`）与模型配置刷新线程不在本次范围；未执行任何并发/故障注入，无法证明运行时无竞态。

## 4. 前端身份/会话

- 请求头：`utils/ai-identity.ts:144-145`；`api/http.ts:160-172` 只补缺省，显式头优先；SSE `api/sse.ts:973-980, 843, 731` 使用当前身份。
- 显式身份调用点：confirm/frontend-tool-result（`stores/ai.ts:10416, 10613`）、cancel（`:12067, 12110`）、session purge（`:4666`）都按动作入口捕获的身份发头。
- 浏览器键均带 `tenantId:userId`：`utils/ai-identity.ts:118-190`；会话/镜像/草稿/锁/停止墓碑均按身份隔离。
- 切换隔离：`switchIdentity` → `enterIdentity(forceNewSession)` → `adoptFreshSession`（`:12797, 12837, 13043`）清指针/镜像/消息/轮次并将旧传输 abort 或标为 cancelOnly；reauth/reattach 回调有 `roundEpoch/sessionEpoch` 与 `isCurrentRound` 守卫（`:9229` 附近、`:9700-9820`）；广播身份必须完全一致（`:1703-1712`）。
- 结论：**响应隔离有守卫**；F1 当前无生产切换 UI 调用（需补证据/未来加固），F3 为请求出口信息级事项，均不构成当前已确认的跨身份读写。

## 5. 上下文快照与消毒

- 客户端上下文经 `ContextFieldGate.sanitize` 白名单化（`AiController.java:469, 989`；`ContextFieldGate.java:74-200`）；`taskSlots` 是服务端专用键，客户端同名键被丢弃（`ContextBuilder.java:109-117`）。
- 快照身份由创建时请求/记录固定，`RunStore.readSnapshot` 复核记录归属（`:2865-2875`），写入拒绝 0/0/错身份（`:1634-1645`）；`RunSnapshot.tenantId/userId` 显式 JSON 字段（`RunSnapshot.java:99-112`）。
- **未覆盖/假设**：`taskId` 由客户端上下文提供，`ContextFieldGate` 只校验正数，不校验任务是否属于当前身份；`Task` 实体当前没有 tenant/user 字段（`Task.java:37`），因此业务任务域本身未做租户隔离。若后续任务数据改为租户隔离，AI 上下文会成为跨租户任务读取入口，需要在 `AiController`/`ContextBuilder` 增加任务归属校验。这是业务域假设，不是本次已确认缺陷。

## 6. 最小建议清单（按复核后优先级）

1. **F1（未来接入身份切换 UI 时必做，当前非阻断）**：`send()` 捕获 `identityAtSend`，`ensureSession` 后校验 `sessionId` 与身份未变；SSE API 接受显式身份头，禁止 fetch 时现读全局身份。
2. **F2（可选纵深防御）**：`SpToolCallingManager.recordIdentityScope` 在无可用信封时返回 `denied()`（或要求显式身份入参），不要沿用池线程身份读快照；不认定为已发生跨身份读写。
3. **F3（信息级，暂不必须）**：未来接入切换时再让 `loadHistoryInner`/`reattachActive`/`probeReattach` 捕获入口身份并显式随请求发送。
4. **F4（latent，可选）**：写出器创建口显式接收/校验 expected identity；absent-record 时才缓存 hint 必须由“创建者”标志授权。
5. **F5（当前不可达，可选）**：`saveSuspended` 先核快照归属再写 pending；`putPending` 增加显式身份或内部持有者校验。
6. **F6（无规格，不改）**：除非产品明确要求“切身份撤销旧后台工作”，否则不需要 tenant/user epoch；旧任务继续属隔离设计。

## 7. 未覆盖声明

- 未审：KB、模型配置/provider、任务/导出/导入业务本身；未审测试代码、E2E 与真实 Redis/HTTP 运行。
- 未执行：任何测试、服务启动、浏览器/CU；本报告仅为静态只读审查，行号以主仓 HEAD `cebae613` 为准。

## 8. K3 复核记录（agent-1488）

- **复核结论**：**未确认当前生产可达跨身份读写**。原报告把前端发送窗口写成高风险，但当前前端没有生产 UI 调用 `switchIdentity()`；唯一实际进入 `enterIdentity()` 的生产路径是目录初始化/默认身份。`ensureSession()` 已有 `sessionEpoch`/`sessionGateToken`/身份指纹守卫，会在身份或代次变化时丢弃发号结果；`claimSessionOwnership` 等会话后校验虽会等待，但并未把“请求发出”与“身份/session/epoch 三元组”完全封死，故保留为未来支持切换身份时的加固项，而非当前缺陷。
- **F1**：由“高”降为“需补证据 / 当前低”。保留“未来接入切换 UI 时必须冻结身份/session/epoch，并让 SSE 请求显式携带入口身份”的最小建议；当前不作为阻断项。
- **F2**：由“中”降为“低（纵深防御）”。生产存在“无信封”可能，但要形成跨身份读还需“执行线程残留另一身份 + 同 UUID runId 快照”两个条件同时成立；不认定为已发生跨身份读写。
- **F3**：撤为“信息级”。响应侧 `sessionId`/`sessionEpoch`/`roundEpoch`/`isCurrentRound` 守卫足够，未发现跨身份正文读取；请求出口卫生问题留待未来切换功能一并处理。
- **F4**：维持 latent（当前 HTTP 路径被 `ownedRun`/准备中前置拦截，非当前可利用路径）；**F5** 维持“低，当前调用点均在记录作用域内，当前不可达”；**F6** 改为“非缺陷”：当前没有“切换身份即撤销旧后台工作”的规格，旧任务按旧身份继续属隔离设计。
- **本次动作**：仅更正本报告（摘要、严重度、F1–F6 结论与最小建议），未修改任何代码、测试或配置，未重新运行测试/服务。
- **残余证据缺口**：若未来上线身份切换 UI，需补充“切换发生在 `send()`/`ensureSession()`/`claimSessionOwnership` 各 await 窗口”的确定性用例与真实请求头断言；在此之前，不应将 F1/F2/F3 写成已确认的生产跨身份读写。
