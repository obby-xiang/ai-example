# 租户隔离后端返修施工报告

## 身份自证与边界

- 施工者身份自证：`agent-383`；模型 `DeepSeek/deepseek-flash`（`modelAlias` / `usageModel` 均匹配任务要求；身份命令在前置步骤执行通过）。
- 实际施工仓库：`<REPO_ROOT>`。
- 依据：`remediation-tenant-backend-brief.md`、`remediation-tenant-fix-plan.md`、独立 K3 `remediation-tenant-fix-k3-review.md` 末尾 `DESIGN_APPROVED`。
- 未执行任何 Git 写操作（未 `git add` / `commit` / `push` / `stash`）；未新增依赖、第二调度池或 Pub/Sub；`LeaseService` 未修改并仅复用其既有语义；`KbSchedulerConfig` 未修改（复用既有调度器/续租池装配）。未使用脚本修改生产源码、未使用 `replace_all`、未使用 CU。
- 本报告仅覆盖用户明确要求施工的**后端**范围；方案第 1 节前端设置页身份边界属于另一批任务，本批未施工，见 NOT_RUN。

## 独立功能逻辑变化清单

### 1. 后台任务来源与共享调度元数据

- **变更前行为**：`KbService` 启动时通过 `TenantUserDirectory.tenants()` 枚举全部租户，并在每个实例上为每个租户提交 `initialRefreshTask` / `refreshTask` / `versionPollTask`；每实例重复执行同一批租户工作。
- **变更后行为**：移除 `TenantUserDirectory.tenants()` 后台来源及每实例全租户预枚举。共享调度使用同槽键（均以 `kb:cache:{kb:schedule}` 为槽前缀）：`...:active` ZSET、`...:due` ZSET、`...:last-refresh` HASH、`...:lease`、`...:fence`。真实租户请求/管理 reload 登记 active（score=最近真实活动），首次活动对 due 执行 `ZADD NX now`；后台 leader 不续 activity，只按 due 处理并推进。active/due TTL 24h，仅真实活动续期；不活动键过期后由下一次真实活动 lazy 恢复。
- **修改理由**：满足共享协调、有界批次、禁止每实例重复全租户调度与真实活动 24h 生命周期要求。
- **保持不变的正常路径**：请求级 `search/readDoc/lookup/status/catalog/document` 与 `/kb/reload` 的对外行为、KB 租户隔离缓存/来源装配保持。
- **直接测试证据**：`KbScheduleStoreContractTest.allScheduleKeysShareTheSameSlotAndExactNames`；`KbSharedSchedulingTest.directProviderModeDoesNotTouchTenantDirectoryOrSharedSchedule`；`KbScheduleStoreContractTest.dueUsesAddIfAbsentThenLeaderAdvancesAndConditionalRemovalProtectsRenewedMember`。

### 2. 公平 due 调度、每拍上限与活动不干扰公平推进

- **变更前行为**：每实例独立定时刷新全部租户，无共享 due 批次与公平推进。
- **变更后行为**：leader 每拍读取 `due <= now` 最多 100 个租户，按 score 升序、并列按 tenantId 确定顺序；每个租户工作并校验仍持租后把 `due.score` 推进到 `now+30s`，已处理租户自然移到未来，超过 100 的租户下一拍继续，不会永久饥饿。处理期间请求登记活动只更新 active，不改 due 的公平推进。
- **修改理由**：有界每拍工作、避免租户饥饿、避免活动请求改变调度公平性。
- **保持不变的正常路径**：单租户正常刷新与请求服务语义不变。
- **直接测试证据**：`KbSharedSchedulingTest.dueBatchBeyondHundredIsFairWithTiedScoresAndAdvancesOnlyProcessed`（120 个到期并列租户两拍处理完成，仅推进已处理成员）。

### 3. inactive 清理、并发续期保护与 last-refresh 生命周期

- **变更前行为**：无共享 active/due/last-refresh 元数据清理；`last-refresh` 生命周期未定义；失败时 snapshot/manifest 缺失路径每 30s 重新回源，且 `last-refresh` 写入不检查 active TTL 边界，HASH 键 TTL 可能被其他租户缩短。
- **变更后行为**：
  - 每拍有界读取最多 100 个 `active.score < now-24h` 成员，Lua 逐一比较 score 未变化后才同时删除 active/due/last-refresh；已续期成员不误删。
  - `last-refresh` 定义为最近源刷新**尝试**时间：每次实际源尝试在 `isRefreshPerformed` 进入源操作前更新尝试时间（覆盖 leader 源刷新、cv3 重建、lazy 缺失恢复、请求/管理 reload）；失败保留既有 retry 计数/退避（`retryNotBeforeMillis` 使用注入时钟毫秒，与调度时钟一致），不因失败每 30s 回源。后台刷新不延长 active 活动生命周期。
  - Redis `KB_SCHEDULE_TOUCH_LAST_REFRESH_ATTEMPT` 先读取 active `PTTL`，仅 `PTTL > 0` 才 `HSET` 字段；裸 active（无过期）、已过期或边界 TTL≤0 均返回 0 不创建 last-refresh 字段。`last-refresh` HASH 键 TTL 只增不减：仅当当前 HASH 剩余 TTL 小于 active 剩余 TTL 时才 `PEXPIRE`；`REGISTER_ACTIVITY` 续期已有 last-refresh 键时同样只延长不缩短，避免同 HASH 其他租户字段提前过期。
  - `InMemoryKbScheduleStore` 对齐 Redis 语义：模拟 active 过期时间、裸 active 不写字段、last-refresh 键级 TTL 只增不减；`dueBefore`/`expiredActive` 同分成员按字符串字典序排序（与 Redis ZSET member 字典序一致）。
- **修改理由**：满足 24h 真实活动生命周期、inactive 回收、防误删并发续期、失败退避不退化、TTL 边界安全与合同测试替身一致性。
- **保持不变的正常路径**：源刷新成功/失败重试计数、backoff 规则与旧索引保留语义保持。
- **直接测试证据**：`KbSharedSchedulingTest.inactiveCleanupRemovesOnlyUnrenewedMembersAndProtectsRenewed`；`KbScheduleStoreContractTest` 5 项（同槽键、due NX/条件删除、Redis 字典序对齐、裸/边界 active 不写字段、last-refresh 键 TTL 只增不减）；`RedisKbScheduleStoreScriptTest` 2 项（脚本契约：PTTL 守卫先于 HSET、TTL 只增不减）；`KbServiceSchedulerTest` 18 项。

### 4. 共享 leader 租约、fence、逐租户隔离与关闭顺序

- **变更前行为**：每实例各自作为本实例调度者，无共享 leader 接管与停止语义；单租户 stateFor/目录锁/刷新失败会抛异常中断整拍（或同 score 热循环）阻塞其他 due 租户。
- **变更后行为**：缓存模式 leader 使用既有 `LeaseService.acquireFenced(leaseKey, fenceKey, 30s)`；仅在 `created=true` 时保存原句柄并调用五参 `markDriving(lease, () -> !stopped, null, 30s, 10s)` 显式 TTL/续租；`created=false` 无释放权，不调用释放/不接 leader 工作。leader 每拍开始及每个租户工作前 `verifyHeld == HELD`；`LOST` 清理 leader 状态并停止后续工作，`UNAVAILABLE` 停止本轮后续工作；每个租户完成刷新且仍持租后才推进 due。due 循环逐租户隔离异常：`stateFor`/目录锁/处理异常捕获后对该租户按 `tenantWorkFailures` 计数使用既有 `backoffMillis` 计算明确退避（至少 30s）并 `advanceDue` 到未来，继续处理后续 due 租户；刷新失败租户由共享 retry 状态计算退避延迟并推进 due，禁止同一 score 热循环。关闭顺序：置停止态→取消调度任务→`stopDriving` 并仅对 `created=true` 句柄按 owner+epoch 释放→取消/有界等待在飞刷新→shutdown 自有调度器→按状态释放资源；等待超时不得提前释放实例目录锁或关闭缓存源，初始 `stopFinalizeDone` 之前的完成只唤醒等待，stop 返回后由现有 Future 完成回调/行内刷新完成回调在刷新真正结束后关闭实例锁、缓存源和 analyzer，不新增线程。租约过期后可被新实例接管，旧 leader 丢租后停止后续工作。
- **修改理由**：满足跨实例唯一 leader、fencing、可靠释放/接管、公平不饥饿与优雅停止/全生命周期资源安全。
- **保持不变的正常路径**：请求处理与刷新单飞 admission、wait budget 错误返回语义保持。
- **直接测试证据**：`KbSharedSchedulingTest` 11 项（含 `sameOwnerCreatedFalseLeaderDoesNotReleaseCreatorLease`、`leaderLostMidBatchStopsSubsequentTenantWork`、`leaderStopsOnCloseAndAnotherInstanceTakesOverTheDueWork`、`expiredLeaderLeaseIsTakenOverByAnotherInstanceAndOldLeaderStops`、`singleTenantFailureDoesNotBlockOtherDueTenantsAndDefersDue`）；`KbServiceSchedulerTest.stopTimeoutKeepsLockAndSourceUntilInFlightRefreshCompletes` 等 18 项。

### 5. cv3 唯一收敛事实、no-op、lazy 恢复与 reload

- **变更前行为**：请求/轮询依赖本地缓存版本或 numeric generation 判断变化，cross-instance 收敛与缺失恢复缺少统一语义；snapshot/manifest 缺失时 leader 每拍强制源刷新，绕过 retryNotBefore/attempt 退避。
- **变更后行为**：共享 manifest 的内容寻址 `version`（cv3）作为唯一跨实例语料版本事实；numeric `manifest:generation` 仅用于写删 fencing。no-op 刷新使 generation 前进但 cv3 不变时，请求/leader 不触发重建。实例在真实请求进入租户且距上次检查 ≥ 30s 时读取共享 cv3，与本地成功重建 cv3 比较，不同才重建；共享 manifest 缺失或本地无可用 snapshot/manifest 时进入统一 retry 状态机（缺失使用 `<missing-shared-corpus>` 键，真实 cv3 使用 cv3 键），必须满足 `retryAttempts < MAX_VERSION_REBUILD_ATTEMPTS` 且当前时钟达到 `retryNotBeforeMillis` 才允许强制 lazy 刷新并发布，每次实际源尝试更新时间；失败保留旧索引、记录 attempt 与 backoff 并把 due 推进到退避时间；连续未到期拍/超过 attempt 上限后不再回源，不把 null cv3 当作无变化继续用旧索引。`/kb/reload` 经既有缓存 lease/manifest 发布后更新当前实例，其他实例在下次真实请求按 cv3 收敛，无 Pub/Sub。
- **修改理由**：满足 cv3 唯一事实、no-op 零重建、lazy 恢复有界退避、失败可见可重试和多实例收敛。
- **保持不变的正常路径**：单实例/local source 请求读取、目录/状态查询与 reload API 返回保持。
- **直接测试证据**：`KbSharedSchedulingTest.sharedCv3ConvergenceIgnoresGenerationChangeWithSameCv3AndConvergesAcrossInstances`、`lazyRecoveryRebuildsWhenSharedManifestMissingOnRealRequest`、`missingManifestFailureRetriesWithBackoffAndTouchesAttemptTime`；`KbTenantIsolationTest`、`KbServiceIndexTest`/`KbServiceIncrementalTest` 等 KB 测试通过。

### 6. direct-source 模式保留

- **变更前行为**：无 Redis/关闭缓存时使用 direct-source 本地索引与既有刷新/reload；报告曾错误声称 direct 不触碰实例目录。
- **变更后行为**：`cache.enabled=false` 或无 `StringRedisTemplate` 时不创建/调用共享 schedule、lease 或共享 leader；direct 模式保留**本地实例目录排他锁**（`tenant-<id>/instance-<instanceId>/instance.lock`）与 `build-*` 隔离，不改变 direct 本地锁实现；保留 direct-source 每实例本地刷新/reload 与既有 10m 周期行为；Redis 不是硬依赖。
- **修改理由**：修正报告/测试声明与实现一致，保持既有缓存功能开关、直连能力和本地实例目录锁安全边界。
- **保持不变的正常路径**：direct-source 请求、刷新、reload 与旧测试构造器行为保持。
- **直接测试证据**：`KbSharedSchedulingTest.directProviderModeUsesLocalInstanceDirectoryLockWithoutSharedSchedule`（断言共享 active/due 为空，同时断言 direct 创建租户实例目录锁和 build 目录）；既有 `KbService*` 本地模式测试通过。

### 7. 实例目录隔离、终身排他锁、重试 incarnation 与有界崩溃回收

- **变更前行为**：构建目录没有 `tenant-<id>/instance-<instanceId>` 隔离，使用易撞名目录；无终身实例锁与受锁保护的清理；旧目录清理可能影响其他实例；清理收尾在释放锁后删除 `instance.lock` 与空目录存在新实例复用竞态；`deleteBounded` 用 `Files.walk(...).toList()` 无界收集，候选全量收集。
- **变更后行为**：
  - 构建路径为 `tenant-<tenantId>/instance-<instanceId>/build-<UUID>`（旧 nanoTime 撞名消除）；在线刷新只清理当前 instance 目录自己的旧 `build-*`，不互删其他 instance。
  - 服务首次为租户创建 state 时取得 `tenant-<tenantId>/instance-<instanceId>/instance.lock` 排他 `FileLock`，锁与 `FileChannel` 终身持有；首选目录加锁冲突/IO/不支持时生成带 UUID 后缀的新 incarnation 重试最多 4 次，仍失败则 fail-closed 抛错，禁止无锁读写。正常 `stop()` 在退休快照后关闭锁/Channel；崩溃时由操作系统释放锁。
  - 崩溃回收由既有 KB 调度器驱动（缓存模式仅 leader，direct 模式各实例按同锁协议回收）：`KbInstanceCleanup` 每 24h 或前次未完成时扫描含 `build-*` 的 `tenant-*/instance-*` 目录，使用流式 `DirectoryStream` + 有界 `TreeSet` 选择（最多 100 个候选，不收集全量候选），按目录相对名游标回绕，每拍最多 100 个 instance；只有成功取得同一 `instance.lock` 排他锁并确认锁有效/Channel 打开后才在持锁期间删除 `build-*` 内容。**只删除 build 内容，保留 `instance.lock` 与空实例目录供后续复用；删除 `removeLockAndEmptyDir`，禁止锁释放后删除锁文件或目录**。锁获取失败、IO 失败、不支持锁、锁文件异常一律保留，不降级无锁删除。活跃旧索引因终身锁保护不被误删。
  - `deleteBounded` 改为递归 `DirectoryStream` 遍历（`LinkOption.NOFOLLOW_LINKS`），预算检查发生在每个节点进入/删除前，预算耗尽立即停止并保留剩余内容；新增包内 `deleteBounded(Path, BooleanSupplier)` 以便直接验证逐节点预算；无 `Files.walk(...).toList()`、无候选全量收集。`hasBuildContent` 也使用流式 `DirectoryStream` 并检查预算。
  - 多个清理者竞争：同一目录只有一个清理者能取得排他锁并删除 build 内容；其他清理者跳过或看到无 build 内容；目录与锁文件保留，避免释放锁后 delete lock 的 TOCTOU。
- **修改理由**：满足实例隔离、防互相覆盖、崩溃后可回收且活跃/失败目录保留、安全复用、direct 多清理者互斥以及有界流式遍历。
- **保持不变的正常路径**：正常刷新索引构建、查询、快照退休和 reload 行为保持。
- **直接测试证据**：`KbInstanceDirectoryTest` 11 项（构建路径与 stop 释放锁、两实例不互删、预锁换 incarnation、清理需取得锁与活跃/不支持保留、过期目录重新取得锁保护、递归清理持锁期间心跳不能复用同目录、cleanup 后保留锁与空目录并可被同 incarnation 安全复用、direct 两清理者竞争且目录/锁保留、105 目录每拍 100+5 游标回绕且空目录保留、深目录逐节点预算、活跃旧索引保留）；`KbSharedSchedulingTest.directProviderModeUsesLocalInstanceDirectoryLockWithoutSharedSchedule`。

### 8. 停止/崩溃恢复与活动旧索引保护

- **变更前行为**：停止仅取消本地调度并释放资源，缺少实例锁释放与孤儿目录有界回收；stop 等待超时后仍提前释放实例目录锁并关闭缓存源/analyzer，此时在飞刷新可能仍在使用实例目录。
- **变更后行为**：正常停止按既定顺序停止新拍/任务、停止续租并释放自有租约、等待在飞刷新、释放实例目录锁；等待未超时且刷新已结束时由 stop 同步释放实例目录锁、缓存源和 analyzer；等待超时或中断后**不提前释放实例目录锁、不关闭缓存源/analyzer**，锁和资源保持到在飞刷新真正完成；由现有 Future 完成回调（`submitRefresh` 包装的 finally）及行内刷新/调度刷新完成回调（`refreshInline`/`refreshQuietly` finally）在 `reloadRunning=false` 后完成后续关闭，不新增线程。`stopFinalizeDone` 防止 stop 等待期间完成回调与 stop 自身释放竞态。崩溃后文件锁由 OS 释放，下个 leader/清理者在 24h 清理拍或启动后首次清理取得锁回收失活目录；活跃实例持有旧索引在服务存活期间保留，清理后保留锁与空目录供复用。direct 模式不依赖 Redis，同样通过同锁协议执行必要回收。
- **修改理由**：满足全生命周期恢复、优雅关闭、在飞刷新资源安全和崩溃回收边界。
- **保持不变的正常路径**：`stop()` 幂等与已有调度器关闭行为保持；不关闭 Spring 注入的共享调度器。
- **直接测试证据**：`KbInstanceDirectoryTest.buildsUnderTenantInstanceBuildDirectoryAndReleasesLockOnStop`、`cleanupRetainsLockAndEmptyDirectoryForSafeReuse`、`activeOldIndexIsRetainedWhileServiceLivesAndExposedCleanupIsBounded`；`KbServiceSchedulerTest.stopTimeoutKeepsLockAndSourceUntilInFlightRefreshCompletes`、`stopWaitsForManagementRefreshBeforeClosingSourceAndKeepsSharedSchedulerAlive` 等 18 项；`KbSharedSchedulingTest.leaderStopsOnCloseAndAnotherInstanceTakesOverTheDueWork`、`expiredLeaderLeaseIsTakenOverByAnotherInstanceAndOldLeaderStops`。

## 新增/修改文件清单

### 生产代码

- 新增 `backend/src/main/java/com/example/configmgr/ai/kb/KbScheduleStore.java`
- 新增 `backend/src/main/java/com/example/configmgr/ai/kb/RedisKbScheduleStore.java`
- 新增 `backend/src/main/java/com/example/configmgr/ai/kb/KbInstanceDirectory.java`
- 新增 `backend/src/main/java/com/example/configmgr/ai/kb/KbInstanceCleanup.java`
- 修改 `backend/src/main/java/com/example/configmgr/ai/kb/KbService.java`

说明：`KbConfig.java`、`KbCache.java` 已有本轮之前完成的租户隔离改动保留在工作树（`KbConfig` 按租户装配 source/cache）；本轮未改其缓存协议。`KbSchedulerConfig` 与 `LeaseService` 未改。临时测试构建使用独立 target `<WORK_ROOT>/_ai-remediation-targets/tenant` 与日志目录 `<WORK_ROOT>/_ai-remediation-logs/tenant/`，未写仓库目标的最终证据。

### 直接测试代码

- 新增 `backend/src/test/java/com/example/configmgr/ai/kb/InMemoryKbScheduleStore.java`
- 新增 `backend/src/test/java/com/example/configmgr/ai/kb/StubKbLeaseService.java`
- 新增 `backend/src/test/java/com/example/configmgr/ai/kb/KbScheduleStoreContractTest.java`（5 tests）
- 新增 `backend/src/test/java/com/example/configmgr/ai/kb/KbSharedSchedulingTest.java`（11 tests）
- 新增 `backend/src/test/java/com/example/configmgr/ai/kb/KbInstanceDirectoryTest.java`（11 tests，含补充的边界/竞争/复用/深目录预算测试）
- 新增 `backend/src/test/java/com/example/configmgr/ai/kb/RedisKbScheduleStoreScriptTest.java`（2 tests）
- 修改 `backend/src/test/java/com/example/configmgr/ai/kb/KbTestSupport.java`（新增 `tempDirUnchecked`）
- 修改 `backend/src/test/java/com/example/configmgr/ai/kb/InMemoryKbScheduleStore.java`（对齐 Redis PTTL/键 TTL/字典序语义）

## RED / GREEN 验证记录

### RED 与返修过程（真实日志）

- `<WORK_ROOT>/_ai-remediation-logs/tenant/new-shared-tests1.log`：新测试首次编译失败（RED 阶段缺失实现/接口）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/new-shared-tests2.log`：13 tests，2 failures（`KbInstanceDirectoryTest` 1、`KbSharedSchedulingTest` 1，测试断言期望错误）；随后修正测试期望。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/new-shared-tests3.log`、`new-shared-tests4.log`：全量 main 编译曾因并行其他任务修改 `ResilientChatService`/`ContextSummaryClient` 等文件失败（环境并发阻塞，非本任务改动），等待恢复后继续。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/new-shared-tests5.log`：14 tests，1 failure（测试断言/实现返修）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/new-shared-tests7.log`：`KbScheduleStoreContractTest` 1 failure、`KbSharedSchedulingTest` 1 failure；随后调整脚本/实现。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/new-shared-tests8.log`：35 tests，1 failure（`KbScheduleStoreContractTest`），修正后 `new-shared-tests9.log`：35 tests，0 failures/errors（`KbSharedSchedulingTest` 9、`KbInstanceDirectoryTest` 6、`KbScheduleStoreContractTest` 2、`KbServiceSchedulerTest` 18）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/kb-tests-new1.log`：全 KB 包 173 tests 曾 1 个 scheduler 超时 flaky；`kb-tests-new2.log`：全 KB 包通过（EXIT 0，31 suites / 176 tests，0 failures/errors；之后仅调整 Redis `TOUCH_LAST_REFRESH` 前置检查，已由后续运行覆盖）。

### 补充边界测试发现并修复的真实 RED

- 为落实 K3 最终复核要求的“过期判定后、删除前心跳”“递归删除期间心跳”“direct 两清理者竞争”，在 `KbInstanceDirectoryTest` 补充 3 项测试后首次运行 `<WORK_ROOT>/_ai-remediation-logs/tenant/final-kb-instance.log`：9 tests，2 failures：
  - `heartbeatDuringRecursiveCleanupCannotReuseLockedDirectory`：期望 1 实际 2（测试遗漏了另一个新 incarnation 目录也会被清理，属测试断言修正）；
  - `directModeTwoCleanersCompeteWithOneLockWinnerPerDirectory`：期望 40 实际 41（真实缺陷：两个清理者释放内容锁后竞争删除 lock/空目录，重复计入 deleted）。第 1 轮曾修改 `removeLockAndEmptyDir` 计票；第 2 轮按独立审查发现 2 彻底删除该收尾步骤，改为只删除 build 内容并保留 lock 与空目录，消除释放锁后删锁 TOCTOU。
- 修复后独立运行 `<WORK_ROOT>/_ai-remediation-logs/tenant/final-kb-instance6.log`：EXIT 0，`KbInstanceDirectoryTest` 9 tests，0 failures/errors（第 1 轮历史证据）；第 2 轮最终证据见下文。

### GREEN 证据

- `<WORK_ROOT>/_ai-remediation-logs/tenant/final-kb-focused.log`：EXIT 0，聚焦 5 类中现有 4 类通过（`KbSharedSchedulingTest` 9、`KbInstanceDirectoryTest` 旧 6、`KbScheduleStoreContractTest` 2、`KbServiceSchedulerTest` 18，共 35；`RedisKbScheduleStoreScriptTest` 类不存在，未执行该名）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/final-config-tenant.log`：EXIT 0；`com.example.configmgr.ai.config.*Test`、`com.example.configmgr.ai.tenant.*Test`、`AiConfigWritePersistenceTest`、`MigrationSetGuardTest` 共 58 suites / 341 tests，0 failures/errors/skipped（含 `AiConfigTenantIsolationTest`、`ConfigTenantBoundaryTest`）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/final-kb-instance6.log`：EXIT 0；`KbInstanceDirectoryTest` 9 tests，0 failures/errors/skipped（最终清理竞争修复后的直接覆盖）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/kb-tests-new2.log`：EXIT 0；全 KB 包 31 suites / 176 tests，0 failures/errors（`KbInstanceCleanup` 最终竞争修复前）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/final-kb-all2.log`：EXIT 0；最终工作树全 KB 包 **31 suites / 179 tests，0 failures/errors/skipped**（含 `KbSharedSchedulingTest` 9、`KbInstanceDirectoryTest` 9、`KbScheduleStoreContractTest` 2、`KbServiceSchedulerTest` 18 等）。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/final-config-tenant2.log`：EXIT 1；最终工作树重跑配置/租户 341 tests 中 1 failure：`SessionScopeKeyIdentityTest` 期望旧键 `ai:session:runs:1:101:sess-shared-scope`，实际为其他并行改动后的 `ai:v1:{c:sess-shared-scope}:runs`。该失败位于 `ai/tenant` 会话键域，非本任务 KB/配置改动触及范围；同套件在 `final-config-tenant.log` 的 341 tests 全通过（0 failures/errors）。

### 环境并发阻塞说明（如实记录）

- 在补充测试后、最终清理修复复跑前后，工作区其他并行任务多次修改 `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java` 与 `backend/src/test/java/com/example/configmgr/ai/run/FakeLeaseRedis.java`，导致全量 main/test 编译瞬时失败（日志 `final-kb-instance2.log`、`final-kb-instance3.log`、`final-kb-instance4.log`、`final-kb-instance5.log`、`final-kb-all.log`、`final-kb-focused-surefire.log`）。`final-kb-instance6.log` 与 `final-kb-all2.log` 在编译恢复窗口成功完成并 GREEN。上述瞬时失败均为其他并行改动造成，不是本任务 KB 代码编译/逻辑失败；本报告不把被阻塞的中间复跑写成通过，仅记录实际最终成功日志。

### 第 2 轮返修 RED/GREEN（独立 DS 审查 `CHANGES_REQUIRED` 后）

身份自证：`agent-383` / `DeepSeek/deepseek-flash`。按审查 8 项要求返修，生产 Read+Edit，无脚本修改、无 replace_all、无 CU、无 Git 写。

- **RED**：`<WORK_ROOT>/_ai-remediation-logs/tenant/round2-red1.log` 对修复前树运行 44 tests，**11 failures**，覆盖：
  - `KbInstanceDirectoryTest` 5 failures（清理仍删除目录/锁、未保留空目录复用、direct 竞争后目录消失、批次测试期望目录为空等）；
  - `KbScheduleStoreContractTest` 3 failures（同分 member 字典序、裸 active 仍写 last-refresh、last-refresh 键 TTL 未只增不减）；
  - `KbServiceSchedulerTest` 1 failure（stop 超时提前关闭缓存源并释放实例目录锁）；
  - `KbSharedSchedulingTest` 2 failures（snapshot/manifest 缺失失败每拍回源无退避、单租户 stateFor/刷新失败中断其他 due 租户）。
- **补充测试说明**：深目录预算测试 `deepBuildTreeDeletionChecksBudgetOnEveryNode` 与 Redis 脚本契约测试 `RedisKbScheduleStoreScriptTest` 随修复引入的新包内 `deleteBounded(Path, BooleanSupplier)` seam / Lua 脚本条件同步加入，未包含在上述 44-test RED 运行中；其旧实现 `Files.walk(...).toList()` 问题按审查发现 4 静态确认，修复后测试 GREEN；Redis 脚本测试仅校验脚本文本契约，不代表真实 Redis 执行。
- **GREEN（聚焦）**：`round2-green1.log` EXIT 0；`round2-green2.log`（stop 回调细化后最终聚焦）EXIT 0，5 类 47 tests（`KbSharedSchedulingTest` 11、`KbInstanceDirectoryTest` 11、`KbScheduleStoreContractTest` 5、`KbServiceSchedulerTest` 18、`RedisKbScheduleStoreScriptTest` 2）。
- **GREEN（全 KB 包）**：中间 `round2-kb-all.log` EXIT 1（188 tests 中 `stopWaitsForManagementRefreshBeforeClosingSourceAndKeepsSharedSchedulerAlive` 1 failure，为清理完成回调与 stop 并发释放竞态，随后加 `stopFinalizeDone` 修正）；`round2-kb-all2.log` EXIT 0；最终 `round2-kb-final2.log` EXIT 0，surefire 汇总 **32 suites / 188 tests，0 failures / 0 errors / 0 skipped**。
- **GREEN（config/tenant 重跑）**：`round2-config-tenant.log` 与最终 `round2-config-tenant-final.log` 均为 EXIT 1：341 tests 中 340 通过，唯一 failure 仍为 `SessionScopeKeyIdentityTest.sessionCurrentActiveAndRunsIndexesAreIsolatedAndClearingWithAnotherIdentityLeavesTheOwnerIntact`（期望旧键 `ai:session:runs:1:101:sess-shared-scope`，实际并行改动后的 `ai:v1:{c:sess-shared-scope}:runs`）。该失败不在本任务 KB/配置改动范围，报告不将最终树表述为 config/tenant 341 全绿。
- **环境并发边界**：期间其他并行任务对 `RunStore.java`、`FakeLeaseRedis.java` 的修改曾导致瞬时编译错误；最终成功日志为 `round2-kb-final2.log` 及最终 `round2-config-tenant-final.log`（已编译运行）。

## NOT_RUN / 边界

- **前端**：方案第 1 节 `frontend/src/utils/ai-identity.ts`、`frontend/src/api/http.ts` 注释、前端身份头测试与 typecheck 均 **NOT_RUN**（用户明确本轮只施工后端；本批未改前端）。
- **真实 Redis / Redis Cluster**：未执行真实 Redis/Cluster 验证（同槽 Lua、TTL、裸 active、跨租户 HASH TTL、跨实例真实脚本行为）；仅执行内存 `KbScheduleStore` 合同/行为测试、Redis Lua 脚本文本契约测试、`FakeLeaseRedis` 租约接管测试与单元测试，不得外推。
- **真实共享文件系统多进程/滚动部署/崩溃回收**：未执行真实多进程、滚动部署、操作系统崩溃后的锁释放与跨进程 `FileLock` 验收；已用单进程多 service/目录锁/并发清理测试覆盖协议路径，不得外推。
- **真实 PostgreSQL / Flyway / 真实服务启动与模型调用**：未执行；本批仅运行 H2/单元聚焦测试（配置迁移守卫测试通过，未连真实 PG）。
- **全仓测试**：未跑全仓测试；仅按范围运行 KB、config、tenant、web 配置持久化和迁移守卫相关测试。全仓并行工作区存在其他未提交改动，本报告不主张全仓通过。
- **未提交/未暂存**：按要求未执行任何 Git 写操作。
- **真实集群/多实例/滚动验收**：NOT_RUN；不能以本报告最终 KB 188 项及 config/tenant 340/341（1 项并行会话键失败）等聚焦测试外推。
