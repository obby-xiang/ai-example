# KB 租户隔离后端最新八项返修独立 DeepSeek 审查

## 0. 身份、范围与方式

- 审查者：`agent-398`（要求模型 `DeepSeek/deepseek-flash`）。
- 开工前仅执行 AGENTS.md 指定身份自证命令，输出：

```json
{"agentId":"agent-398","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-398","usageModel":"DeepSeek/deepseek-flash","usageTime":1797328616020}
```

字段一致，时间有效。
- 审查仓库：`<REPO_ROOT>`（目标 worktree）。
- 审查输入：`remediation-tenant-backend-brief.md`、`remediation-tenant-fix-plan.md`、`remediation-tenant-fix-k3-review.md`、`remediation-tenant-backend-report.md`，以及当前 worktree 的 KB 生产文件与报告所列直接测试。
- 方式：**只读静态审查**，仅读取源码、diff 与既有日志；未修改生产/测试/文档，未运行测试/Maven/服务，未执行 Git 写操作，未使用 CU。真实 Redis/Cluster、共享文件系统、多实例/滚动仍为 **NOT_RUN**，本文不把聚焦测试外推为这些环境通过。

### 既有日志核对

- `<WORK_ROOT>/_ai-remediation-logs/tenant/round2-red1.log`：`Tests run: 44, Failures: 11, Errors: 0, Skipped: 0`；失败分布为 `KbInstanceDirectoryTest` 5、`KbScheduleStoreContractTest` 3、`KbServiceSchedulerTest` 1、`KbSharedSchedulingTest` 2，和报告所列一致。报告同时披露 `deepBuildTreeDeletionChecksBudgetOnEveryNode` 与 `RedisKbScheduleStoreScriptTest` 不在该 44 项 RED 内，符合日志事实。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/round2-green2.log`：`-q` 日志本身没有 `Tests run` 汇总行；当前 `<WORK_ROOT>/_ai-remediation-targets/tenant/surefire-reports/` 中对应 5 类（`KbSharedSchedulingTest` 11、`KbInstanceDirectoryTest` 11、`KbScheduleStoreContractTest` 5、`KbServiceSchedulerTest` 18、`RedisKbScheduleStoreScriptTest` 2）为 47 tests、0 failures、0 errors、0 skipped，和报告计数一致，但“green2 当时单独日志”没有保留汇总文本，只能以目标目录 XML 与报告交叉核对。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/round2-kb-final2.log`：目标 surefire XML 聚合为 **32 files / 188 tests / 0 failures / 0 errors / 0 skipped**，与报告一致。
- `<WORK_ROOT>/_ai-remediation-logs/tenant/round2-config-tenant-final.log`：**341 tests / 1 failure / 0 errors / 0 skipped**；唯一失败为 `com.example.configmgr.ai.tenant.SessionScopeKeyIdentityTest.sessionCurrentActiveAndRunsIndexesAreIsolatedAndClearingWithAnotherIdentityLeavesTheOwnerIntact`（期望旧键 `ai:session:runs:1:101:sess-shared-scope`，实际 `ai:v1:{c:sess-shared-scope}:runs`）。报告保留了该 340/341 与旧键失败边界，未把它写成配置/租户全绿；该失败位于会话键身份域，不是本组 KB 文件改动直接结果。

## 1. 八项返修逐项核对

| 项 | 结论 | 独立源码/测试核对 |
|---|---|---|
| 1. lazy 缺失恢复进入 retry/backoff | **基本闭合（代码；请求失败路径缺少直接测试）** | `KbService.processLeaderTenant`（约 `:820-875`）对 `snapshotMissing || manifestMissing` 进入 `shouldAttemptSharedRebuild`，失败调用 `recordSharedRebuildFailure` 并以 `retryDeferMillis` 推进 due；`convergeFromSharedVersion`（`:998-1028`）对 `lazyRecovery = snapshotMissing || manifestMissing` 检查 `shouldAttemptSharedRebuild`、失败记录 `retryAttempts/retryNotBeforeMillis`、`lastSharedCheckOk=false`。`missingManifestFailureRetriesWithBackoffAndTouchesAttemptTime` 与 `lazyRecoveryRebuildsWhenSharedManifestMissingOnRealRequest` 在 XML 中通过。注意 `lazyRecovery...` 只验证首次成功，未单列真实请求路径失败后的 backoff 断言；代码上仍有 `performRequestRefresh` 被 admission 拒绝时也会被当作失败计数的小边界（`isRefreshNowPerformedBound` 直接返回 false 后 `recordSharedRebuildFailure`），不构成主结论阻断但应记录。 |
| 2. 清理只删 build 内容并保留 instance.lock/空目录 | **闭合** | `KbInstanceCleanup.cleanupOne`（`:205-246`）只遍历并删除 `build-*`，跳过 `instance.lock` 与其他内容；锁释放后不再删除锁文件或目录；`KbInstanceDirectoryTest` 的 `cleanupDeletesCrashedBuildContentOnlyWhenLockIsAcquired`、`cleanupRetainsLockAndEmptyDirectoryForSafeReuse`、`heartbeatDuringRecursiveCleanupCannotReuseLockedDirectory` 等通过（当前 XML 11/11）。 |
| 3. direct-source 本地目录锁但无共享调度 | **部分未闭合（SPEC）** | 本地目录锁存在：`stateFor`→`ensureInstanceDirectory` 对 direct 模式同样获取 `KbInstanceDirectory.acquire`，`beginRealTenantRequest`/`noteTenantActivity` 在 `scheduleStore == null` 时跳过共享活动，`directProviderModeUsesLocalInstanceDirectoryLockWithoutSharedSchedule` 断言共享 active/due 为空且存在实例锁与 build 目录。**但生产 provider direct-source 模式下 `startLocalMode`（`:436-454`）在启动时 `tenantStates` 为空，`initialRefreshTask` 与 10m `refreshAllQuietly` 只遍历已有 `tenantStates`；首个真实请求 `beginRealTenantRequest`（`:988-996`）在 `scheduleStore == null` 直接返回，`search/readDoc/lookup`（`:1500/1685/1809`）只 `acquire()`，不触发刷新，返回 `NOT_READY`，直到下一个 10m 定时拍或手动 `/kb/reload` 才构建。报告第 6 节声称“direct-source 请求、刷新、reload 与旧测试构造器行为保持”，实际首个真实请求没有触发 direct-source 初始/lazy 构建；现有 direct 测试先调用 `refreshNow(true)`，未覆盖这一生产路径。** |
| 4. DirectoryStream 有界遍历 | **部分未闭合（清理实现范围外仍有 Files.walk 物化）** | `KbInstanceCleanup` 的候选扫描 `collectCandidates`、`hasBuildContent`、`cleanupOne`、`deleteBounded` 使用 `Files.newDirectoryStream`，预算检查贯穿逐节点；`deepBuildTreeDeletionChecksBudgetOnEveryNode` 通过。**但 `KbService.deleteRecursively(Path)`（`:1951-1973`）和 `deleteRecursively(Path, RefreshBudget)`（`:1976-2002`）仍使用 `Files.walk(path)` + `sorted(Comparator.reverseOrder())`；`sorted` 会先物化整棵目录树再逐项删除，预算检查发生在物化之后。这两个方法被 `newBuildDir`/`cleanupStaleBuildDirs`（`:1373-1391`）、`handleRefreshFailure`（`:1337`）和 `Snapshot.close`（`:2100`）调用，属于当前刷新/旧快照清理路径。报告第 7 节仅对 `KbInstanceCleanup.deleteBounded` 声明“无 Files.walk(...).toList()、无候选全量收集”，若“DirectoryStream 有界遍历”覆盖清理/构建删除链路，则该要求尚未完全闭合。** |
| 5. 单租户失败退避且不阻塞其他租户 | **闭合（代码与测试）** | `leaderTickQuietly`（`:729-756`）对每个 due 租户独立 catch `RuntimeException`，`tenantWorkFailures` 计数、`backoffMillis`/`SHARED_VERSION_CHECK_INTERVAL_MILLIS` 计算 defer，并继续处理后续租户，最后用 `advanceDue(now + max(30s, defer))` 推进失败者；刷新内部失败通过 `processLeaderTenant` 的 `recordSharedRebuildFailure` + `retryDeferMillis` 同样推进 due。`singleTenantFailureDoesNotBlockOtherDueTenantsAndDefersDue`、`missingManifestFailureRetriesWithBackoffAndTouchesAttemptTime` 通过。 |
| 6. stop 超时由现有 Future 完成回调释放资源 | **闭合（代码与测试）** | `stop()`（`:468-506`）顺序为停止、取消任务、释放 leader（仅 created=true）、取消/等待在飞刷新、自有调度器 shutdown、`finalizeStopResourcesIfIdle`；`completeRefreshFuture`（`:598`）仅在 `stopFinalizeDone` 后调用 `finalizeStopResourcesIfIdle`；`submitRefresh` 任务 finally（`:1144`）、`refreshInline` finally（`:957`）、`refreshQuietly` finally（`:667`）均触发回调；`stopTimeoutKeepsLockAndSourceUntilInFlightRefreshCompletes` 通过。附带观察：`awaitRefreshCompletion` 超时写入的 `lastError` 文案是 “closing resources while refresh remains running”，但代码实际保留锁/源直至后续完成，文案与实际语义不一致（非阻断）。 |
| 7. last-refresh 仅 active PTTL>0 且 TTL 只增 | **闭合（脚本/InMemory 已测语法）** | `RedisKbScheduleStore.TOUCH_LAST_REFRESH`（`:41-53`）先读 `PTTL` active，`not ttl or ttl <= 0` 直接返回 0 再 `HSET`；写字段后仅当 last-refresh 当前 PTTL `< ttl` 才 `PEXPIRE`。`REGISTER_ACTIVITY`（`:17-30`）仅在 `EXISTS` 时比较当前 PTTL 与 24h 并只在更短时延长。`InMemoryKbScheduleStore.touchLastRefreshAttempt`（`:64-75`）对 activeExpiry<=now 拒绝写、`lastRefreshKeyExpiresAt` 只增；`KbScheduleStoreContractTest` 与脚本文本测试通过。边界观察：若 last-refresh key 是手工/异常创建的无过期 HASH（`PTTL=-1`），`REGISTER_ACTIVITY` 会把 `-1` 当作 `< 24h` 而设置 TTL，严格说不是从无限 TTL 保持只增；正常创建路径由 `HSET` 后立即 `PEXPIRE`，不会产生该状态。 |
| 8. InMemory 与 Redis 字典序/TTL 语义一致 | **部分一致（已测条件通过；完整 TTL/键生命周期仍不等价）** | 字典序：`InMemoryKbScheduleStore.dueBefore`/`expiredActive` 按 score 再按 `Long.toString` 排序（`:42-48,86-93`），与 Redis ZSET member 字节字典序在 `dueAndExpiredOrderTiesLexicographicallyByMemberLikeRedisZset` 通过。TTL：已测裸/边界 active 拒绝写、last-refresh key 只增通过。**但 InMemory 从未在时间推进后删除 `active`/`due`/`lastRefresh` 中的过期成员或字段，也没有模拟 active/due/last-refresh 三个键自身的 PEXPIRE 到期；其 `activeExpiresAt` 是每租户独立值，而 Redis `TOUCH_LAST_REFRESH` 检查的是共享 `ACTIVE_KEY` 的键级 PTTL（受最近任意租户活动影响）。** 因此“InMemory 对齐 Redis 语义”仅对当前 5 个契约测试覆盖的局部条件成立，不能外推为完整 Redis TTL/多租户键生命周期等价。 |

## 2. 报告“独立功能逻辑变化清单”与文件清单核对

1. **功能清单第 1 节**：后台 `TenantUserDirectory.tenants()` 来源与每实例预枚举已从 `KbService` 移除（源码无 `TenantUserDirectory` 引用）；共享活动/due/last-refresh 和同槽键存在；但该节列出的测试名 `KbSharedSchedulingTest.directProviderModeDoesNotTouchTenantDirectoryOrSharedSchedule` **在源码中不存在**，实际方法为 `directProviderModeUsesLocalInstanceDirectoryLockWithoutSharedSchedule`（报告第 6 节才写对）；应修正报告证据名。
2. **功能清单第 3 节**：`last-refresh` 尝试时间、失败退避与 TTL 脚本/InMemory 实现基本对应代码；但“InMemory 对齐 Redis 语义”表述过宽（见第 8 项），且 Redis 脚本测试只是文本契约测试，不是真实 Redis 执行（报告 NOT_RUN 已声明）。
3. **功能清单第 4 节**：leader `created` 句柄、五参 `markDriving`、verifyHeld、关闭顺序、stop 回调在代码中存在；但 `KbService` 的 `deleteRecursively` 仍是无界 `Files.walk(...).sorted`，第 7 节“DirectoryStream 有界遍历”只覆盖 `KbInstanceCleanup`，报告未披露其他 build/snapshot 删除路径仍物化整树。
4. **功能清单第 6 节**：direct-source 本地锁、无共享调度代码成立，但生产 provider direct 模式启动/首请求不触发构建的缺口与“direct-source 请求、刷新行为保持”的声明不符（见第 3 项）。
5. **功能清单第 8 节**：stop 超时保留资源并由现有回调释放的代码与测试一致；“closing resources while refresh remains running”状态文案需修正以免误导运行观测。
6. **代码规范/质量补充**：
   - `KbInstanceDirectory.safeName` 使用原生 `instanceId.isBlank()` 与正则 `replaceAll("[^A-Za-z0-9._-]", "_")`，`acquire` 中 `UUID.randomUUID().toString().substring(0, 8)` 也使用原生字符串截取；按 AGENTS §2.3 生产字符串判空/正则替换/截取应复用 `StringUtils`/`RegExUtils`（当前代码与项目红线不一致，建议在质量项处理）。
   - 报告证据边界：`round2-green2.log` 采用 `-q` 无测试汇总，47 项计数只能依赖目标目录 XML 与报告交叉核对；最终 KB 188 项与 config/tenant 340/341（`SessionScopeKeyIdentityTest` 1 failure）已如实保留，未将 340/341 写成全绿，这点正确。

## 3. 审查结论

| 维度 | 结论 |
|---|---|
| **SPEC verdict** | **CHANGES_REQUIRED**：第 3 项 direct-source 生产 provider 模式缺少首次/请求时初始构建（启动 initial 任务无租户可做，首个真实请求只返回 NOT_READY，最多 10m 或手动 reload 才有索引），与报告“direct-source 请求行为保持”不符；第 4 项要求的 DirectoryStream 有界遍历仅覆盖 `KbInstanceCleanup`，`KbService.deleteRecursively` 的 `Files.walk(...).sorted` 仍在构建清理/旧快照释放链路物化整树，未完全闭合。其余第 1、2、5、6、7 项主路径按现有代码/测试基本闭合；第 8 项已测条件通过但完整 Redis TTL/键生命周期仍不等价，需收窄声明。 |
| **QUALITY verdict** | **CHANGES_REQUIRED**：上述 bounded traversal 残留、InMemory 语义声明过宽、`KbInstanceDirectory` 原生字符串 API 规范问题，以及报告第 1 节测试名错误/stop 超时文案不一致需修正。 |
| **FINAL verdict** | **CHANGES_REQUIRED** |

### 未执行 / 不得外推边界（保留）

- 真实 Redis/Redis Cluster、真实 Lua 执行/TTL 行为：**NOT_RUN**；`RedisKbScheduleStoreScriptTest` 只读脚本文本，不代表真实 Redis。
- 真实共享文件系统多进程 `FileLock`、滚动部署、进程崩溃后的 OS 锁释放：**NOT_RUN**；单进程/内存替身测试不能替代。
- 真实 PostgreSQL/Flyway、服务启动、真实模型、前端（本批未施工）及全仓测试：**NOT_RUN**。
- `SessionScopeKeyIdentityTest` 的 `ai:session:runs:...` 旧键失败如实保留为 **340/341（1 failure）**，未归因通过；全 KB 包为 **32 suites / 188 tests / 0 failures / 0 errors / 0 skipped**，config/tenant 不是全绿。
- 本次未修改任何生产或测试文件，未提交/暂存/推送，未运行测试或构建。
