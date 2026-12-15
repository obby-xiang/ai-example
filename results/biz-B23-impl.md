# B23 业务施工报告（后端 selectDefs / setImportMode / publish null data + 前端空选联动）

- 批次：B23（DeepSeek 施工）
- worktree：`<REPO_ROOT>/.worktrees/std-biz-b23`
- 分支 / 基线：`standards/biz-b23`；原基线 `c4af6f1fa593223d42d64423aa184cd0ff2314f1`，已 `git rebase --autostash main` 到最新 main `9f136104404cd21ba9679564c62aa0d7cdb68f6c`（含 B10 导出整改）
- 改动范围：6 个文件（4 后端生产/测试 + 2 前端生产/测试），全部为 `M`，无新增/删除文件
- 状态：已实现；后端 `test-compile`、前端指定单 `it`（RED→GREEN）、`typecheck`/`lint`/`build` 已执行；**未提交**
- 依据：主控下发的 B23 brief 与本批 K3（`APPROVED_SCOPE`）复核结论；仓库根 `AGENTS.md` 与 `docs/delivery/development-standards.md`

## 1. 结论

- `TaskService.selectDefs`：空选择由“删除全部条目并标记已初始化”改为 **拒绝（HTTP 400 / `BAD_REQUEST`）且不落任何变更**；重复编码按首次出现顺序去重，避免唯一索引冲突。
- `TaskService.setImportMode`：`settingsJson` 不可解析时由“丢掉原设置后重建”改为 **fail-closed（HTTP 400 / `TASK_SETTINGS_UNREADABLE`），原 JSON 原样保留**；正常路径只覆盖 `importMode`，`aiCreateKey` / `aiCreateRun` 等键保留。
- `TaskSseService.publish`：`data == null` 时由“`Map.of` NPE → 只打 WARN、整帧不发送”改为 **发送 `{"type":...,"data":null}` 两字段帧**；非 null 数据的帧内容、本机扇出、跨实例发布与失败口径均不变。
- 前端 `ExportWizardView`：`DefSelector` 改为单向 `:model-value="selectedDefs"`；`onUserSelectionChanged` 在只读/无任务守卫之后、任何本地写入之前对空数组直接返回。用户取消最后一项时保持最后已选，不写本地/workspace/草稿、不调度空自动保存、不调用 `selectDefs`、不新增提示；非空选择的顺序与既有保存链不变。B10 的导出筛选/`excelIssueText` 修复在 rebase 后原样保留。
- 冻结项 `RedisTaskEventBus`、`delete` 的 N+1、task→job / task→child 锁顺序、删除/409/重试/回声/SSE 帧终态均未改动（`RedisTaskEventBus.java` 已全文阅读并逐方法核对，`git diff` 中不存在该文件）。
- 后端生产与测试源码 `test-compile` 通过，4 个后端行为测试通过；前端指定单 `it` RED→GREEN，`typecheck`/`lint`/`build` 通过。**需要主控知悉：既有测试 `TaskSseServiceTest#taskFrameFormatIsUnchanged` 在本批基线（HEAD 原实现）上就是失败的**，与本改动无关，详见 §4.4；未修改该测试。

## 2. 功能逻辑变化清单

| # | 入口 | 变更前行为 | 变更后行为 | 直接测试 |
| --- | --- | --- | --- | --- |
| 1 | `TaskService.selectDefs` 空集 | 走 `deleteAllByTaskId`，删除该任务全部 `task_items`，把 `selectionInitialized` 置 true、步骤回落到首步，接口 200 | 抛 `CodedIllegalArgumentException(BAD_REQUEST)`，HTTP 400；不删条目、不改 settings、不改步骤 | `TaskSelectDefsInitialStepTest#emptySelectionIsRejectedAndPreservesExistingSelection` |
| 2 | `TaskService.selectDefs` 重复编码 | 按原列表逐项插入；同一编码第二次插入命中 `UQ_TASK_ITEM_INDEX_C` 唯一索引，抛 `DataIntegrityViolationException` | `LinkedHashSet` 去重并保留首次出现顺序，`deleteByTaskIdAndDefCodeNotIn` 与插入循环都只用去重后的列表 | `TaskSelectDefsInitialStepTest#duplicateCodesAreDedupedKeepingFirstOccurrenceOrder` |
| 3 | `TaskService.setImportMode` 设置不可读 | 捕获解析异常，WARN 后用空 `HashMap` 重建，覆盖 `settingsJson`；`aiCreateKey` / `aiCreateRun` 等键丢失，接口 200 | 由 `readSettings` 抛 `CodedIllegalStateException(TASK_SETTINGS_UNREADABLE)`，HTTP 400；不保存，库中原始 `settingsJson` 不变 | `TaskSelectDefsInitialStepTest#unreadableSettingsFailClosedAndPreserveRawJson` |
| 4 | `TaskSseService.publish` `data == null` | `Map.of("type", ..., "data", null)` 抛 NPE，被 catch 后只记 WARN；该帧既不投本机也不发总线 | `ObjectNode` 显式 `putNull("data")`，帧 `{"type":...,"data":null}` 照常本机扇出并发布跨实例 | `TaskSseServiceTest#nullDataPublishesExplicitJsonNull` |
| 5 | 前端 `ExportWizardView` 配置选择绑定 | `v-model="selectedDefs"` 在事件 handler 之前先由 Vue 写父状态；用户取消最后一项会把本地选择写成空数组并触发防抖落库 | `:model-value="selectedDefs"` + 现有 `@update:model-value`；空数组在 `onUserSelectionChanged` 内直接返回，保持最后已选 | `export-wizard-selection-initialized.spec.ts#用户取消最后一项时保持已选状态且不发送空自动保存` |
| 6 | 前端选择初始化测试 | 旧用例“用户清空后防抖保存空集（真实落库）”断言 `selectDefs('7', [])` | 改为断言 `DefSelector`/workspace 仍为 `['DEF_A']`、`selectDefs` 未调用、无新增 warning/error；非空路径未改 | 同上单 `it`（RED→GREEN） |

### 2.1 `selectDefs` 空集拒绝

- 变更前：`defCodes.isEmpty()` 时执行 `taskItemRepository.deleteAllByTaskId(taskId)`，随后仍写 `selectionInitialized=true` 并回落步骤；“用户明确清空”与“尚未初始化”被压成同一个已初始化空集，且会删除既有选择。
- 变更后：在 `assertTaskNotFinalized(task)` 之后、`readSettings(task)` 之前判空（`CollectionUtils.isEmpty`），抛 `CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "At least one configuration code must be selected")`。
- 顺序语义：先取行锁、先做终态守卫，再判空。因此对 COMPLETED（且有成功终作业）的任务提交空集，返回的仍是 `TASK_FINALIZED`，而不是空集参数错误；这与既有守卫顺序一致，未改动。
- 保持不变的正常路径：非空选择的去重/差集删除/插入/步骤回落/`selectionInitialized=true`/重读返回对象全部保持；空白编码与未知编码仍按原逻辑处理，**不 trim、不改写、不新增校验**。
- 理由：`AGENTS.md` 明确要求区分“尚未初始化的空集”和“用户明确清空的空集”；本批用户裁决为“至少选择一项”，空集不得到达删除分支。

### 2.2 `selectDefs` 重复编码去重

- 变更前：`deleteByTaskIdAndDefCodeNotIn(taskId, defCodes)` 与插入循环直接使用请求列表；`existingCodes` 只包含库里已有行，重复编码在同一请求内两次插入，触发唯一索引冲突（RED 实测 `DataIntegrityViolationException`，索引 `PUBLIC.UQ_TASK_ITEM_INDEX_C`）。
- 变更后：`List<String> uniqueDefCodes = new ArrayList<>(new LinkedHashSet<>(defCodes))`，删除差集与插入循环统一使用该列表；`sortOrder` 取去重后的下标。
- 保持不变的正常路径：不含重复的请求，输出与原来逐项一致；已在库中的编码不会被重复插入，也不会被重排 `sortOrder`（与旧逻辑相同：只给新插入行赋当前下标）。
- 理由：重复提交是客户端可产生的输入，不应以 500/唯一索引异常收场；按首次出现顺序去重是语义最小的幂等化，不改变选择集合。

### 2.3 `setImportMode` 设置不可读 fail-closed

- 变更前：自行 `readValue` 到 `Map`，异常时 WARN 并 `new HashMap<>()` 重建；随后写入 `importMode` 并整体覆盖 `settingsJson`，`aiCreateKey`（创建幂等键）、`aiCreateRun`、`aiCreateRuns`、`selectionInitialized` 等一并丢失。
- 变更后：直接调用既有 `readSettings(task)`（空白 → 空 `LinkedHashMap`；解析失败/`null` → `CodedIllegalStateException(TASK_SETTINGS_UNREADABLE)`），失败时不进入写入与 `save`，原 `settingsJson` 保持数据库原值。
- 保持不变的正常路径：`MERGE` / `REPLACE` 白名单校验与顺序不变（先校验 mode，再查任务）；可解析设置只覆盖 `importMode`，其余键保留；序列化失败仍抛 `TASK_SETTINGS_UNREADABLE`；返回保存后的 `Task`。
- 理由：幂等键是创建重放的事实源，不能因一次设置解析失败被静默丢弃；`readSettings` 已是本类统一的 fail-closed 读数入口，复用可避免第二套解析口径。

### 2.4 `publish` 的 null data

- 变更前：`writeValueAsString(Map.of("type", type, "data", data))`；`Map.of` 不接受 null 值，直接 NPE。异常被同一 `try` 捕获，只记 `WARN "SSE frame serialization failed"` 并 `return` —— 本机与跨实例都没有帧。
- 变更后：用唯一 mapper 创建 `ObjectNode`，`type` 正常写入；`data == null` 时 `putNull("data")`，否则 `set("data", valueToTree(data))`；再 `writeValueAsString(frame)`。序列化仍只做一次，后续 `deliverJson` + `publishCrossInstance` 路径不变。
- 帧契约：始终两字段 `{"type":...,"data":...}`；`data` 为显式 JSON `null`，不是缺字段、不是空对象。
- 保持不变的正常路径：非 null `data` 的输出与旧 `Map` 写法一致（同一 `AiJsonUtils.OBJECT_MAPPER`、同一序列化器；既有帧形态测试中 `type`/`data` 结构断言仍通过）；序列化失败仍 WARN 并丢弃该帧；`sendEvent`（订阅首帧 HEARTBEAT）未改，生产路径只用 `Map.of()` 调用，不会传 null。
- 理由：null data 是合法状态投影（例如无附加进度的终态帧），静默丢帧会让前端停在旧状态，且 WARN 把“未发送”伪装成可忽略的序列化噪声。

### 2.5 B10 合入后的 rebase 与前端空选联动

- **rebase**：在 B23 worktree 执行 `git rebase --autostash main`，从原基线 `c4af6f1f…` 快进到最新 main `9f136104…`（“合并导出筛选校验与交互整改”），autostash 自动恢复；无冲突。rebase 后后端 4 文件 diff 的 SHA-256 仍为 `7417694c…`（与 rebase 前逐字节一致）；B10 的 `ExportWizardView`/`ExportFilterFields` 等整改原样保留。
- **绑定**：`ExportWizardView` 的 `DefSelector` 由 `v-model="selectedDefs"` 改为 `:model-value="selectedDefs"`，保留既有 `@update:model-value="onUserSelectionChanged"`。这样 handler 是该事件写入 `selectedDefs` 的唯一入口，Vue 不会在 handler 之前把父状态写成空数组。
- **守卫**：`onUserSelectionChanged` 在既有 `isReadOnly || taskId === null` 守卫之后、`selectedDefs.value = [...]` 之前增加 `if (codes.length === 0) { return }`。空数组不写本地、不写 workspace、不写草稿、不调度防抖保存、不调用 API、不加提示；非空选择的赋值、`selectionInitialized`、workspace 同步、草稿与保存顺序不变。
- **注释**：同步修正 `selectionInitialized` 的说明——用户/AI 明确改选后置真；用户取消最后一项不发空数组、保持最后已选；服务端显式空集仍可恢复并保持为空。
- **测试**：将旧“用户清空后防抖保存空集（真实落库）”替换为 K3 指定的单 `it`；`table` 的 `.def-selector-stub` 仍发出空数组，推进 600ms 后断言 `DefSelector` 的 `modelValue` 与 `workspace.selectedDefs` 均为 `['DEF_A']`、`api.selectDefs` 未调用、`ElMessage.warning/error` 无新增调用。未 mock `logCaughtError` 或保存链。
- **范围**：未改 `deleteAllByTaskId`、下游显式空集分支、`type == null`，未新增文案；未触碰 `DefSelector`、保存队列、API 错误码或 B10 的导出筛选修复。

## 3. 后端三文件方法清单

`TaskService.java` 898 行、`TaskSseService.java` 666 行、`RedisTaskEventBus.java` 624 行（均为 worktree 当前行数）。

### 3.1 `task/service/TaskService.java`

| 行 | 方法 | 作用 | 本批 |
| --- | --- | --- | --- |
| 75 | `findAll()` | 查询全部任务 | 未改 |
| 85 | `search(...)` | 按类型/状态/关键字分页检索 | 未改 |
| 89 | `escapeLike(String)` | LIKE 通配转义 | 未改 |
| 94 | `findById(Long)` | 按 id 读任务（带实体图） | 未改 |
| 109 | `lockForUpdate(Long)` | `PESSIMISTIC_WRITE` 行锁后返回任务 | 未改（`selectDefs` 仍第一步调用） |
| 117 | `tryLockForUpdate(Long)` | 非阻塞行锁 | 未改 |
| 125 | `findByIdRaw(Long)` | 原始行读取（测试用） | 未改 |
| 130 | `create(...)` | 创建任务 | 未改 |
| 163 | `createIdempotent(type,title,runId)` | 幂等创建（无续接） | 未改 |
| 175 | `createIdempotent(...,continuationTaskId)` | 幂等创建 / 续接 | 未改 |
| 198 | `createChecked(...)` | 创建主流程与冲突分类 | 未改 |
| 247 | `continueCurrentTask(...)` | 续接到当前任务 | 未改 |
| 288 | `continuationInvalid(Long,String)` | 续接冲突工厂 | 未改 |
| 296 | `isContinuationEligible(...)` | 续接资格判定 | 未改 |
| 311 | `effectiveDefinitionCodes(...)` | 有效配置编码集合 | 未改 |
| 328 | `savedDefCodes(Task)` | settings 中已保存编码 | 未改 |
| 341 | `effectiveCreateTitle(...)` | 创建标题归一 | 未改 |
| 354 | `readSettings(Task)` | **统一 fail-closed 设置读取**（空白→空 Map；不可读→`TASK_SETTINGS_UNREADABLE`） | 未改；被 `setImportMode` 新复用 |
| 379 | `continuationRunKeys(...)` | `aiCreateRuns` run→key 解析 | 未改 |
| 405 | `reuseOrConflict(...)` | 幂等命中/冲突 | 未改 |
| 424 | `resolveCreateConflict(...)` | 创建冲突归因 | 未改 |
| 463 | `record CreateOutcome` | 创建结果载体 | 未改 |
| 471/473/479 | `CREATE_LOCKS` / `createLocks()` / `createLock(String)` | 创建串行锁槽 | 未改 |
| 483 | `normalizeCreateName(String)` | 创建名归一 | 未改 |
| 491 | `createIdempotencyKey(...)` | SHA-256 幂等键 | 未改 |
| 505 | `selectDefs(Long,List<String>)` | **保存配置选择** | **改**：空集拒绝 + 去重保序 |
| 567 | `STEP_FORMAT` | 步骤白名单正则 | 未改 |
| 570 | `goToStep(Long,String)` | 步骤流转 | 未改 |
| 609 | `writeExportStepAfterJobLaunch(...)` | 导出作业启动后写步骤 | 未改 |
| 625 | `writeCompletionStep(Long,String)` | 写完成步骤 | 未改 |
| 643 | `assertTaskNotFinalized(Task)` | 终态守卫（CANCELLED 恒拒；COMPLETED 核成功终作业） | 未改 |
| 668 | `setImportMode(Long,String)` | **保存导入模式** | **改**：改用 `readSettings`，不可读 fail-closed |
| 697 | `updateStatus(Long,TaskStatus)` | 状态流转（CANCELLED 吸收态） | 未改 |
| 720 | `applyJobOutcome(Long,JobStatus)` | 按作业终态流转任务 | 未改 |
| 751 | `updateItemStatus(...)` | 更新单条任务项状态 | 未改 |
| 789 | `delete(Long)` | 删除任务（无期望作业集） | 未改 |
| 794 | `delete(Long,Set<Long>)` | 删除任务（校验期望作业集，409 出口） | 未改（N+1 原样） |
| 854 | `assertExpectedJobSet(...)` | 期望作业集校验 | 未改 |
| 869 | `deleteTaskRecords(...)` | 逐类删除子表记录 | 未改（N+1 原样） |
| 884 | `deletePhysicalFiles(...)` | 删除物理文件 | 未改 |
| 895 | `getFiles(Long)` | 查询任务文件 | 未改 |

### 3.2 `task/service/TaskSseService.java`

| 行 | 方法 | 作用 | 本批 |
| --- | --- | --- | --- |
| 198/205/217/227 | 4 个构造器 | 装配 `AppProperties` / `TaskEventBus` / 写预算 / 重试调度器 | 未改 |
| 259 | `subscribe(Long)` | 挂 emitter、注册回调、首订阅协调远端频道、发首帧 HEARTBEAT | 未改 |
| 293 | `publish(Long,String,Object)` | **序列化一次 + 本机扇出 + 跨实例发布** | **改**：null data 显式 `"data":null` |
| 340 | `sendEvent(...)` | 订阅首帧 HEARTBEAT（包内可见，供桩件测试） | 未改 |
| 359 | `deliverJson(...)` | 锁外快照、带预算逐 emitter 写出、失败批量摘除 | 未改 |
| 399 | `publishCrossInstance(...)` | 交给 `TaskEventBus.publish`，失败只降级 | 未改 |
| 428 | `reconcileRemoteSubscription(Long)` | 首订阅时协调跨实例订阅 | 未改 |
| 452 | `reconcileLocked(Long)` | 订阅锁内的实际注册/退订 | 未改 |
| 493 | `registerRemoteRetryFailure(Long)` | 记录失败并安排有界退避重试 | 未改 |
| 517 | `backoffNanos(int)` | 10/20/40/60s 退避 | 未改 |
| 525 | `resetRemoteRetryBudget(Long)` | 成功后重置重试预算 | 未改 |
| 539 | `scheduleRemoteRetry(...)` | 调度单次重试 | 未改 |
| 565 | `runRemoteRetry(Long)` | 重试执行体 | 未改 |
| 592 | `cancelRemoteRetry(Long)` | 取消待执行重试 | 未改 |
| 603 | `SubscriptionLock` | 订阅锁持有计数 | 未改 |
| 624 | `isFrameSent(...)` | 单 emitter 带预算写出并返回可用性 | 未改 |
| 657 | `remove(Long,SseEmitter)` | 原子摘除 emitter（空表清条目） | 未改 |

### 3.3 `task/service/RedisTaskEventBus.java`（冻结项，全文 624 行已读，未改）

| 行 | 方法/成员 | 作用 |
| --- | --- | --- |
| 171/178/184 | 3 个构造器 | 手工装配 / 带可用性判定 / Spring 注入双执行器 |
| 220 | `publish(Long,String)` | memory 直通；Redis DOWN 快速降级；`{"origin","frame"}` 信封 + `convertAndSend` |
| 253 | `subscribe(Long,Consumer)` | 登记订阅者、懒启动容器、按任务注册监听器 |
| 296 | `unsubscribe(Long)` | 移除订阅者与监听器 |
| 314 | `handleMessage(Long,byte[])` | 解析信封、按 `origin` 丢自身回声、交本机订阅者 |
| 352 | `subscribedTasks()` | 诊断：本机订阅任务数 |
| 359 | `origin()` | 诊断：本实例标识 |
| 366 | `metrics()` | 发布/订阅/收帧/投递/拒绝计数 |
| 384 | `stop()` | `@PreDestroy`：停容器、关自有池 |
| 411 | `shutdownOwned(...)` | 有界优雅停机 + 强制关闭 + 恢复中断 |
| 447 | `isRedisKnownDown()` | 已知 DOWN 的零命令降级与限频探活 |
| 474 | `markKnownDown()` | 命令失败后本地 DOWN 窗口 |
| 481/494 | `container()` / `startContainer()` | 懒启动订阅容器（双有界执行器） |
| 526/537 | `dispatchExecutor()` / `subscriptionExecutor()` | 分发“拒绝丢帧”壳 / 订阅“拒绝内联”壳 |
| 549/587 | `DropFrameExecutor` / `InlineOnRejectExecutor` | 两个执行器壳（含 `execute`） |
| 617 | `hostName()` | origin 主机名 |

核对结论：该文件的 publish/subscribe/unsubscribe/回声丢弃/容器懒启动/执行器与指标均与基线一致，`git diff` 为空；本批没有以任何方式改动跨实例协议或降级口径。

## 4. 测试证据

命令模板（工作目录 `.../.worktrees/std-biz-b23/backend`，`<IDEA_MAVEN>` 为 IDEA 自带 Maven）：

```text
JAVA_HOME="<JAVA_HOME>" <IDEA_MAVEN> \
  -o -q -s maven-settings.xml -Dtest='<类>#<方法>' test
```

每次命令只含一个 `Class#method`，没有整类、逗号列表、循环或批量。

### 4.1 RED（生产实现修改前）

| # | 方法 | 结果 | 失败证据 |
| --- | --- | --- | --- |
| 1 | `TaskSelectDefsInitialStepTest#emptySelectionIsRejectedAndPreservesExistingSelection` | EXIT=1 | `Expecting code to raise a throwable`（旧实现返回 200 并删空） |
| 2 | `TaskSelectDefsInitialStepTest#duplicateCodesAreDedupedKeepingFirstOccurrenceOrder` | EXIT=1 | `DataIntegrityViolationException`，H2 唯一索引 `PUBLIC.UQ_TASK_ITEM_INDEX_C`，重复值 `SYS_PARAM` |
| 3 | `TaskSelectDefsInitialStepTest#unreadableSettingsFailClosedAndPreserveRawJson` | EXIT=1 | `Expecting code to raise a throwable`（旧实现静默重建并返回 200） |
| 4 | `TaskSseServiceTest#nullDataPublishesExplicitJsonNull` | EXIT=1 | `expecting value to be true but was false`（旧 `Map.of` NPE，`awaitPayloads(1)` 等不到帧） |

### 4.2 GREEN（生产实现修改后）

| # | 方法 | 结果 |
| --- | --- | --- |
| 1 | `TaskSelectDefsInitialStepTest#emptySelectionIsRejectedAndPreservesExistingSelection` | EXIT=0 |
| 2 | `TaskSelectDefsInitialStepTest#duplicateCodesAreDedupedKeepingFirstOccurrenceOrder` | EXIT=0 |
| 3 | `TaskSelectDefsInitialStepTest#unreadableSettingsFailClosedAndPreserveRawJson` | EXIT=0 |
| 4 | `TaskSelectDefsInitialStepTest#validModesUpdateOnlyImportModeAndPreserveMarkers` | EXIT=0（**正控**，修改前即通过，不是 RED） |
| 5 | `TaskSseServiceTest#nullDataPublishesExplicitJsonNull` | EXIT=0（末次运行，`Tests run: 1, Failures: 0, Errors: 0`） |

- 第 1–3 条是行为缺陷的直接 RED→GREEN；第 4 条锁定“可解析 settings 只覆盖 importMode、保留幂等标记”的正常路径，用于防止 fail-closed 改过头。
- 第 5 条修复过程中有一次中间失败：先用 `LinkedHashMap` + `writeValueAsString` 仍得到 `{"type":"JOB_PROGRESS"}`（唯一 mapper 的 `NON_NULL` 会省略 null 值），断言 `to contain key: "data"` 失败；改为 `ObjectNode.putNull` 后才 GREEN。这也说明“显式 null”不能靠 Map 值表达。
- surefire 报告每次单方法运行都会覆盖同类文件，因此 `TaskSelectDefsInitialStepTest.txt` 只保留最后一次（`validModes...`）的 `Tests run: 1, Failures: 0`；前三条的通过证据是上述逐条命令的 EXIT=0，未伪造成汇总报告。

### 4.3 测试文件改动

`TaskSelectDefsInitialStepTest.java`：

- 删除 `emptySelectionAlsoMarksSelectionInitialized`、`clearingExistingSelectionEmptiesPersistedItemsAndMarksInitialized`：两者锁定的正是本批被用户裁决废弃的“空集=清空并标记已初始化”语义，保留会与新规格直接冲突。
- 新增 4 个用例：空集拒绝且既有选择/步骤/settings 不变；重复编码去重且 `sortOrder=0,1`；不可读 settings 拒绝且原始 JSON 不变；合法模式只改 `importMode` 并保留 `aiCreateKey` / `aiCreateRun`。
- import-mode 的两个用例放在本类而非新建 `TaskImportModeSettingsTest.java`：本任务约束为只对既有文件做 Read+Edit、未新建测试文件；这两个用例各自独立、直接调用 `setImportMode`，不依赖本类其他用例状态。

`TaskSseServiceTest.java`：新增 `nullDataPublishesExplicitJsonNull`，用既有 `RecordingEmitter`、`subscribersOf`、`MAPPER`，断言 `type=JOB_PROGRESS`、存在 `data` 键、值为 null。

### 4.4 既有测试的基线失败（与本批无关，未修改）

`TaskSseServiceTest#taskFrameFormatIsUnchanged`（测试文件第 183 行，基线原样存在）在本 worktree 上 **EXIT=1**：

```text
Expecting map: {"status"="ACTIVE", "taskId"="7"}
to contain entries: ["taskId"=7]
but the following map entries had different values: ["taskId"="7" (expected: 7)]
```

- 已做对照实验：把 `publish` 临时还原为 HEAD 的 `writeValueAsString(Map.of("type", type, "data", data))`，单独运行同一方法，得到**完全相同**的失败输出（`taskId="7"`）；随后恢复本批实现并重跑 `nullDataPublishesExplicitJsonNull` 为 EXIT=0。
- 根因：`ObjectMapperCustomizers.createNumberModule()` 明确把 `Long`/`BigInteger` 序列化为十进制字符串（防 JavaScript 精度丢失），该测试却断言 `taskId` 为数字 `7`；这是既有测试与既有 mapper 契约不一致，不是 B23 引入。
- 该测试的帧结构断言（`type`、`data` 为对象）仍通过；失败的只有数字/字符串等值断言。按“不修与本任务无关的坏测试”的约束，本批未改动它，交由主控决定是否单独立项修正。

### 4.5 前端指定单 `it`（B23 空选联动）

命令（`frontend/` 下，每次只跑一个 `it`；未整 spec、未批量/循环）：

```text
npm run test -- tests/export-wizard-selection-initialized.spec.ts \
  -t "用户取消最后一项时保持已选状态且不发送空自动保存"
```

| 阶段 | 操作 | 结果 |
| --- | --- | --- |
| RED | 临时仅移除 `onUserSelectionChanged` 的空数组守卫（保留新测试与 `:model-value`），运行同一单 `it` | **FAIL**：`AssertionError: expected [] to deeply equal [ 'DEF_A' ]`，位置 `tests/export-wizard-selection-initialized.spec.ts:243`；1 failed / 13 skipped |
| GREEN | 恢复守卫后运行同一单 `it` | **PASS**：1 passed / 13 skipped |

- RED 证明：没有守卫时，stub 的 `[]` 会经 handler 写空本地选择（随后触发防抖保存）；GREEN 证明空数组被忽略、600ms 后无 `selectDefs` 调用、workspace 与 `DefSelector` 的 `modelValue` 仍为 `['DEF_A']`、无新增 warning/error。
- 测试没有 mock `logCaughtError` 或保存队列；`attachTo` 由该 spec 的 `afterEach` 统一 `unmount`，无残留。

## 5. 编译与静态校验

```text
git diff --check
exit 0（无空白错误）

后端（backend/）：
<IDEA_MAVEN> -o -q -s maven-settings.xml -DskipTests test-compile
exit 0（主源码与全部测试源码编译通过）

前端（frontend/）：
npm run typecheck
exit 0（vue-tsc --noEmit 无输出）
npm run lint
exit 0（eslint src 无输出）
npm run build
exit 0（vue-tsc --noEmit + node scripts/build.mjs，✓ built in 39.55s；dist 已被忽略）
```

- `git status --porcelain`：仅 6 个 `M`（4 后端 + 2 前端），无未跟踪文件；`frontend/node_modules` 通过目录 junction 复用主仓已安装依赖（忽略项），`frontend/dist` 为忽略构建产物。
- 前端测试只运行 §4.5 的指定单 `it`；未跑整 spec、全量测试或其它未指定用例。

### 5.1 diff / stat 与指纹

```text
diff/biz-B23.diff  17336 bytes
diff/biz-B23.stat    447 bytes

SHA-256  9373eff2332d22501bb5c3c90337a30b336d8762b0243c4f6d7f975c44cc8b1e  biz-B23.diff
SHA-256  aa86e1c95a2082f3aeb8b51d00151087f3df4e3e9960738a8a00193d36f3932f  biz-B23.stat
```

`biz-B23.stat` 内容：

```text
 .../configmgr/task/service/TaskService.java        | 31 ++++----
 .../configmgr/task/service/TaskSseService.java     | 10 ++-
 .../service/TaskSelectDefsInitialStepTest.java     | 83 ++++++++++++++++------
 .../configmgr/task/service/TaskSseServiceTest.java | 16 +++++
 frontend/src/views/ExportWizardView.vue            | 11 ++-
 .../export-wizard-selection-initialized.spec.ts    | 16 +++--
 6 files changed, 118 insertions(+), 49 deletions(-)
```

## 6. NOT_RUN

- 真实 Redis / Redis Cluster 上的跨实例 pub/sub、`origin` 回声丢弃、容器懒启动与重连：NOT_RUN（本批未改该链路，单测也未起真 Redis）。
- 多实例部署下的 SSE 接管、重试退避（10/20/40/60s）与耗尽路径：NOT_RUN。
- 真实 HTTP 调用 `POST /api/tasks/{id}/select-defs`、`PUT /api/tasks/{id}/import-mode`：NOT_RUN；HTTP 400 与错误码由 `GlobalExceptionHandler` 的映射静态确认（`IllegalArgumentException` → 400；`IllegalStateException` → 400），未做端到端请求。
- 真实 SSE 客户端（浏览器 `EventSource`）与前端渲染：NOT_RUN。
- 真实浏览器中的配置选择勾选/取消最后一项、筛选提交、步骤推进、作业创建与下载：NOT_RUN；前端仅以组件级单 `it` + typecheck/lint/build 为证据。
- H2 之外的 PostgreSQL 运行验证：NOT_RUN（仓库测试使用 H2）。
- 全量测试套件、整类测试、打包与启动日志核查：NOT_RUN（按任务约束只做定向单方法与 `test-compile`）。
- IDEA Reformat Code / Inspect Code：未执行（任务限定只 Read+Edit）；改动保持 4 空格缩进、无 Tab，`git diff --check` 通过。

## 7. 约束与合规

- 代码/测试修改只使用内置 Read + Edit，逐文件、逐 hunk 可见；未使用脚本、正则替换、`replace_all`、codemod、IDEA `apply_patch`；前端未使用 IDEA/Reformat。
- 未新增依赖；未改 `AiJsonUtils` / `ObjectMapperCustomizers`；SSE 序列化仍只用唯一 `AiJsonUtils.OBJECT_MAPPER`。
- 冻结项未动：`RedisTaskEventBus`（全文核对）、`delete` / `deleteTaskRecords` 的 N+1、`lockForUpdate` 的 task→job / task→child 锁顺序、删除/409/重试/回声/SSE 帧终态。
- rebase 未覆盖 B10 的 `ExportWizardView`/导出筛选修复；B23 仅在其上叠加选择绑定与空选守卫。
- 未提交、未推送；未派子 agent；未创建或修改任何审查报告（DeepSeek/K3 报告由独立审查者产出），未伪造审查结论。
- 本报告的所有 PASS 均对应实际执行的命令；未执行项集中在 §6 `NOT_RUN`。
- 后续仍需独立 DeepSeek 增量复审与 K3 增量复核（覆盖 rebase 后的 6 文件 diff、前端单 `it` 与 `typecheck`/`lint`/`build` 证据），本报告不替代审查结论。

## 8. 残余风险与待决

1. **基线红测试**：`TaskSseServiceTest#taskFrameFormatIsUnchanged` 的 `taskId` 期望与 mapper 的 Long→字符串契约冲突，在 HEAD 即失败。B23 无法把它当作绿色正控；建议主控单独立项把断言改为字符串或改用 `Integer`/显式契约，勿混入本批。
2. **空集语义的调用方**：前端用户取消最后一项已在 `onUserSelectionChanged` 拦截（保持最后已选、不发空数组）；但 `TaskController#selectDefs` 仍把缺失 `defCodes` 归一为 `List.of()`，其他 HTTP 调用方显式提交空数组仍返回 400，这是新规格的直接结果。真实 HTTP 调用未执行，联调仍需确认没有第三方调用依赖旧“清空”语义。
3. **重复编码的 `sortOrder`**：去重只影响新插入行；已在库中的行保持原 `sortOrder`。若调用方期望重复提交时按新顺序整体重排，需要另行明确（本批按最小改动未重排）。
4. **`sendEvent` 仍不接受 null data**：生产只以 `Map.of()` 调 HEARTBEAT，不会触发；若后续有调用方传 null，仍需按 `publish` 的写法处理（本批范围只批 `publish`）。
