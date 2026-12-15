# 后端业务 B16 — K3.1 Pro 施工前独立复核

- 复核性质：**只读静态 preflight**。主仓为 `<REPO_ROOT>`，基线 HEAD 为 `371a1f14`。
- 已读主仓 `AGENTS.md`、完整 `docs/delivery/development-standards.md`、B16 brief、5 个生产文件及 B05/B15/B17/B18/B23 直接调用链；另核对相关现有测试与导入数据规格文档。
- Brief 实际路径为 `.superpowers/sdd/full-standards-audit/briefs/backend-business/B16-job-runners-watchdog.md`。
- 本轮未修改生产源码、测试或配置，未运行测试、编译、构建、服务或真实环境验证，未派子 agent；唯一写入物为本报告。
- **总结论：可按本报告白名单窄改施工。必须收敛的行为项是 `ImportJobRunner.run` 的依赖排序异常；`AsyncJobExecutor` 只允许在不改变 `switch` 和清理顺序的前提下补齐三项清理的异常隔离；`JobWatchdog` 只改类注。批量/延迟校验已由 B05 完成，项失败暂存行保持现状并登记，`judgedJobIds` 的状态顺序不得擅改。正常成功、终态、取消和补偿语义全部不变。**

## 1. 已核对范围与当前事实

Brief 指定的 5 个生产文件已完整阅读：

1. `backend/src/main/java/com/example/configmgr/job/service/AsyncJobExecutor.java`
2. `backend/src/main/java/com/example/configmgr/job/service/ExportJobRunner.java`
3. `backend/src/main/java/com/example/configmgr/job/service/ImportJobRunner.java`
4. `backend/src/main/java/com/example/configmgr/job/service/JobCancellationRegistry.java`
5. `backend/src/main/java/com/example/configmgr/job/service/JobWatchdog.java`

直接链核对包括：

- B05：`AppProperties.java`、`AsyncConfig.java` 及 B05 独立终审；
- 排序：`DependencyResolver.java`；
- B15：`JobRepository.java`、`JobItemRepository.java`、`ValidationIssueRepository.java`，以及暂存行仓储 `ConfigStagingRowRepository.java`；
- B17：`JobProgressService.java`、`JobHeartbeatRegistry.java`、`JobTerminalWriter.java`；
- B18：`JobService.java`；
- B23：`TaskService.java`。

### 1.1 对简报中两处版本差的纠正

**不能把 Htax 190 自身引用继续当作依赖环用例。** 当前 `DependencyResolver.java:53-64` 已在 B09 通用忽略 `code -> code` 自身边，只在多节点环时由 `:104-108` 抛 `DEFINITION_DEPENDENCY_CYCLE`。因此 B16 不得改回自身边成环，也不得给 190 加特判；施工验收应构造真实的 A↔B 或更长环。Htax 190 正常排序/导入不应被本批变成 FAILED。

**当前没有依据仅凭“sort 在 try 外”就断言作业必然 PENDING 悬置。** `ImportJobRunner.java:70` 先注册回滚收敛，`DependencyResolver.sort` 在 `:80` 抛出运行时异常时，`@Transactional` 回滚会触发 `:269-284` 的 `afterCompletion → terminalWriter.completeNow(FAILED)`；`JobRepository.finishIfInFlight` 接受 PENDING/RUNNING。现有 `JobRollbackTerminalFallbackTest` 也明确锁定 IMPORT 回滚终态兜底。inventory 的“停留 PENDING 直到看门狗”结论没有计入这条链。

本批仍可按 brief 把排序纳入受控 `try/catch`，使排序异常不再逃出 runner、由正常提交后的终态链写 FAILED；但**不得删除或弱化现有回滚兜底，也不得把未经实测的“当前必悬置”写成事实**。定向测试应同时锁定“异常不逃出 + 无看门狗参与时 FAILED”。

### 1.2 看门狗注释的当前事实

`JobWatchdog.java:74` 的“侦察实测 0 命中”属于开发过程叙述，应清理。简报所指 `LogThrottlerFlusher` 当前已只剩 `@PreDestroy`，没有 `@Scheduled`；生产 Java 检索也没有现行 `@Scheduled/@EnableScheduling`。因此注释可改成当前设计事实“仓内未启用 `@EnableScheduling`，故使用自管调度器”，不要继续保留历史侦察口径，也不要为改注释而引入 `@Scheduled` 或 `@EnableScheduling`。

## 2. 施工白名单总表

| 文件 | 本批允许动作 | 明确禁止/保持不变 |
| --- | --- | --- |
| `ImportJobRunner.java` | **只改 `run`**：把 `sort` 纳入现有受控 `try/catch`，排序异常收敛 FAILED；同步必要注释。 | 不改排序算法、正常依赖顺序、空任务分支、条目循环、批处理、取消检查、成功/取消终态、项失败补偿和暂存行清理边界。 |
| `AsyncJobExecutor.java` | 只可在 `execute` 的 `finally` 内给 `endRunner/clear/unregister` 增加逐项 `RuntimeException` 保护和有界 WARN，使前项清理失败不阻断后项。 | 不改 `@Async` 代理边界、四类型 `switch`、runner 调用顺序、`endRunner → clear → unregister` 顺序；不新增终态写、重试、取消分支或线程池关闭。 |
| `JobWatchdog.java` | 只改类注调度段，删除过时/过程性叙述并准确描述当前自管调度。 | 不改扫描、判死、超时、租约、判重、终态、取消/fence、指标和停机代码；尤其不改 `judgedJobIds` 顺序。 |
| `ExportJobRunner.java` | 无需生产修改，可补定向回归。 | 不复制 Import 的排序修复；不改全量行读取、过滤、批大小/延迟、文件与输入清理、项失败补偿、事务回滚收敛和正常导出。 |
| `JobCancellationRegistry.java` | 无需生产修改，可补 DB/Redis/本地及监听者生命周期回归。 | 不改 DB 权威、Redis 镜像、本地加速、250ms 负缓存、TTL、fail-closed、Lua 单调版本和 `CancelResult` 契约。 |

`AppProperties`、`AsyncConfig`、`DependencyResolver`、B15/B17/B18/B23 直接调用方均**不在本批生产修改白名单**。不得新增依赖、配置键、Redis key、后台任务、状态机或数据清理协议。

## 3. `ImportJobRunner.run`：唯一必须的异常路径行为修复

### 3.1 允许的最小控制流

当前 `ImportJobRunner.java:79-84` 的顺序是：

`defCodes → sort（try 外）→ totalRows → markRunning → try(processItems)`。

允许把现有 `try` 的起点前移，使同一受控块依次包含：

`sort → totalRows → markRunning → processItems`。

这样成功路径的实际调用顺序、排序结果和 total 计算完全不变；排序失败时不会执行 `markRunning/processItems`，而由既有 catch 在 `:85-90` 做 `errorCount++`、`terminalWriter.complete(FAILED)` 并正常返回。事务提交后，`JobTerminalWriter.java:81-90` 的 `afterCommit` 再执行条件终态写、任务联动和 JOB_DONE；PENDING→FAILED 是既有合法条件写，不需要先伪写 RUNNING。

必须保留：

- `run` 的 `@Transactional` 和 `registerRollbackConvergence` 位置/行为；
- 空 items 时现有作业级 issue + FAILED；
- catch 的计数、日志、FAILED 和 return 方向；
- `doneEvent` 的字段与 errors 口径；
- 正常完成时 `CANCELLED / FAILED / COMPLETED` 选择及 `TaskService.applyJobOutcome` 联动。

禁止采用以下替代方案：

- 把 `markRunning` 特意移到 sort 前，仅为让异常路径先出现 RUNNING；
- 在活动数据事务里改用 `completeNow` 提前暴露终态；
- 捕获后再抛给 `AsyncJobExecutor`，让外层只记日志或完全依赖回滚；
- 新增自动重试、重新排队、看门狗等待或特定 defCode/Htax 分支；
- 顺手把其它异常统一吞成成功，或改变 processItems 的逐项失败语义。

### 3.2 施工后必须证明

通过真实 Spring 事务代理驱动一个**多节点依赖环**，不得用 Htax 190 自身边冒充环。至少断言：

1. `run` 不再把排序异常抛给调用方；
2. 不等待看门狗，作业即为 `FAILED`，`finishedAt` 非空，不留在 PENDING/RUNNING；
3. 任务态按既有链联动 FAILED，终态下无 PENDING/RUNNING `job_items`；
4. 排序尚未进入条目处理，不创建暂存行，不调用后续条目处理；
5. 正常无环导入仍按依赖在前顺序执行，作业 COMPLETED、暂存行和任务项状态与现状一致；
6. 另保留提交期回滚/rollback-only 的 FAILED 兜底回归，防止为修 sort 删除 `afterCompletion`。

由于现有回滚兜底可能已经保证终态，单独一个“最终 FAILED”断言可能对旧代码也为绿，不能据此证明控制流已修；必须同时保留“排序异常不逃出”的判别断言。

## 4. batch-size / demo delay：B05 已闭环，禁止重复造 guard

当前 `AppProperties.java:128-145` 已有独立 `@PostConstruct verifyJobBatchKeys()`：

- `app.job.batch-size > 0`；
- `app.job.demo-batch-delay-ms >= 0`，**0 是合法值**；
- 缺省 `batchSize=100`、`demoBatchDelayMs=300` 在 `:149-152` 保持不变。

B05 独立终审已确认该校验及正/零/负边界测试。真实消费链为：

- `ExportJobRunner.java:287` 以 batchSize 取模，`:299` sleep；
- `ImportJobRunner.java:162` 以 batchSize 判批次，`:204` sleep。

因此 B16 不得在 Runner 循环前、每行或每批再添加同义校验、默认值回退或静默修正。非法生产配置在启动期 fail-fast；测试直接 new Runner 绕过容器不是重复增加生产 guard 的理由。正常 100/300 和显式 0 delay 路径均不变。

## 5. Async、取消三层与资源关闭

### 5.1 `AsyncJobExecutor`：保留代理和顺序，只补清理异常隔离

`AsyncJobExecutor.java:28-45` 是独立 Bean 的 `@Async` 边界；`JobService.java:206-220` 在创建事务 afterCommit 后调用，`:253-262` 对线程池拒绝等启动失败另有 `markRunnerStartFailed(FAILED)`。这些链路不得改变。

四类型 `switch` 和 `finally` 的清理顺序是删除闸门与本地生命周期契约，必须原样保持：

1. `heartbeatRegistry.endRunner(jobId)`；
2. `heartbeatRegistry.clear(jobId)`；
3. `cancellationRegistry.unregister(jobId)`。

当前三调用处于同一个未保护 `finally`，若第一步意外抛 RuntimeException，后两步不会执行。按开发规范 §6.11，本批允许且应做窄改：**每一步独立捕获 RuntimeException、以英文 WARN 记录 jobId/清理阶段和 Throwable，然后继续下一步**。不得只包一个大 catch 后在首个失败处跳出，不得空吞，不得新增 ERROR 包装成功，也不得改正常无异常路径。

`AsyncConfig.java:54-72` 的 `applicationTaskExecutor` 由 Spring 以 `destroyMethod="shutdown"` 管理，已配置等待任务完成和 30 秒关停。**禁止在 `AsyncJobExecutor` 或 `JobWatchdog` 中重复关闭该注入池**，也不得改 4/8/200、AbortPolicy、身份装饰器或停机参数。

`ExportJobRunner` 的 `run` 中 `deleteInput` finally、`filterAndWrite` 中 `hold/release` finally 均属现有正确资源边界，本批不动。

### 5.2 `JobCancellationRegistry`：三层取消语义不变

必须保留以下分工：

- **DB 权威**：`jobs.status + cancel_version`；`JobService.java:526-558` 在事务内条件写 CANCELLED、收敛在途条目并联动任务，提交后才做 Redis/fence/SSE 旁路。
- **Redis 镜像**：`JobCancellationRegistry.java:45-59` 的单调版本 Lua、`:240-250` 的 TTL 写入只用于加速；失败不得把 DB 取消回滚或伪造成未取消。
- **进程内加速**：flags 与 listeners 只服务本实例；`unregister` 清 flags/listeners，`onCancel` 返回的 AutoCloseable 只移除对应 listener，均不替代 DB。

`isCancelled` 的 Redis→250ms 负缓存→DB 顺序、全局 cacheVersion 防旧读回填，以及 `isDatabaseCancelled` 在“作业缺失按已取消、DB 读失败抛 ISE”上的 fail-closed 均不得改。Redis 读失败后回查 DB 是有意设计，不得改成 Redis 异常即直接放行。

监听者句柄的关闭责任及 unregister 清理契约不变；不新增永久 listener、不跨实例广播新协议。取消终态先到者胜、CANCELLED 吸收态、条目只能由取消方收敛为 CANCELLED 的 B17/B18/B23 语义不在本批重写。

## 6. `JobWatchdog`：注释可改，状态顺序与关闭代码不可改

### 6.1 `judgedJobIds` 固定顺序

当前 `judge` 在 `JobWatchdog.java:393-415` 的顺序为：

1. `getJudgementPermission` 完成租约、DB 在途和必要的心跳复核；
2. `judgedJobIds.add(jobId)`；
3. 增加 judged 计数；
4. 按权限写一次 issue；
5. `applyJudgement`：条件 FAILED → 取消镜像/fence；
6. 记录判定 WARN。

**该顺序本批不得移动、删除、加“终态成功后再登记”或失败重试分支。** 它是有意的判重/防重复 issue 取舍；`JobWatchdogTest` 已用连续扫描验证只写一次 issue/终态/取消。`retainTracked` 依赖全量 PENDING/RUNNING 快照回收记忆，也不得给 `findByStatusIn` 加分页或 limit。

登记项 **B16-STATE-01**：若 `applyJudgement` 在登记后失败，当前作业在本轮生命周期内不会因后续扫描自动重判，这是既有可恢复性风险；本批按用户要求保持，不得以修状态机为名擅改。施工报告应保留此登记，不得宣称该异常路径已恢复。

同时保持 `JudgeLease` 三态：ACQUIRED 才可写 issue，HELD 跳过，UNAVAILABLE 时心跳判死 fail-closed、超时只写条件终态且压掉 issue；SharedBeat 的 ALIVE/STALE/ABSENT/UNAVAILABLE 映射和超时优先于 dead 的顺序不变。

### 6.2 停机链已经合格，不重写

`JobWatchdog.java:194-229` 已做到：

- 先独立取消 scanTask，取消失败仍继续关闭 scheduler；
- `shutdown → awaitTermination(2s) → shutdownNow`；
- 中断时 `shutdownNow` 并恢复中断标记；
- 关闭异常有 WARN，finally 清 `judgedJobIds/failClosedLogged`；
- scheduler 构造期创建、单线程、daemon、核心线程回收、removeOnCancel。

这符合有界关闭和多资源独立释放要求。本批不换 Guava、不改 2 秒等待、不增加无限等待，也不修改 B17 `JobHeartbeatRegistry.stopTicker`。真实 Spring 销毁回调若未运行仍是 NOT_RUN，不能仅凭静态代码写成停机实测通过。

## 7. 项失败暂存行：无用户裁决，保持现状并登记

### 7.1 当前实际行为

- `ImportJobRunner.java:133` 在每个配置项导入开始时删除该 task/def 的旧暂存行；这是现有行为，本批也不擅自调整。
- `stageRows` 分批 `saveAll`，项内异常由 `processItem` 捕获后进入 `handleItemFailure`。
- `ImportJobRunner.java:214-226` 的 `handleItemFailure` 只写 issue、errorCount、job_item FAILED 和 task_item FAILED，**不删除本次已写暂存行，也不重抛**。
- 因而外层事务可以继续处理其它项并最终提交；已写部分暂存行可能保留，作业最终 FAILED。这是当前数据结果，不得被静默改写。

`docs/requirements.md` 只规定导入中间数据进入暂存表，`docs/technical-design.md` 只给出暂存表结构与 IMPORT→PUBLISH 的 STAGED 条件；没有找到“项失败后删除本项/全任务/仅本次新增暂存行”的明确用户裁决。B16 brief 自身也要求状态机与数据清理由用户确认。

### 7.2 本批强制边界

登记项 **B16-DATA-01**：项失败后的暂存行保留/清理规格待定。本批必须保持 `handleItemFailure` 和 `importItem` 的现有清理边界，禁止新增 `deleteByTaskIdAndDefCode`、`deleteByTaskId`、逐行 delete 或通过重抛制造全事务回滚。施工报告必须如实登记该风险，不得写成“已清理”“无半成品”或“数据规格已批准”。

`TaskService.java:793-884` 的删除是**用户显式删除整个任务**且先确认 runner 退出后的级联清理，不构成项失败自动删数据授权，不得复用到 import catch。若后续用户要求改变清理语义，需另行明确：旧暂存行与本次新增行的边界、其它成功项是否保留、重导/发布可见性、审计和失败清理自身失败的处理；本 preflight 不代替该裁决。

可为防止本批误删增加 characterization 回归，但该断言只表示“本批未改变现状”，不表示半成品保留已被永久批准为理想规格。

## 8. 正常路径与范围外观察项

以下主体已经存在且本批不得顺手重写：

- `ExportJobRunner` 的冻结输入 tenant/user 读取、taskId 归属校验、缺失输入 FAILED、0 项 FAILED、全量行过滤、合法 0 行导出、文件替换和回滚清理；
- Export/Import 的逐项失败、错误计数、job_item 补偿与 task_item FAILED；
- `JobProgressService` 的 REQUIRES_NEW、条件 UPDATE、终态先到者胜和 FAILED 条目收敛；
- `JobTerminalWriter` 的数据提交后终态、任务联动与 JOB_DONE；
- `JobService` 的创建后异步启动失败 FAILED、DB 取消和提交后旁路；
- Watchdog 的全量在途快照、心跳/超时判据、单飞、指标及不自动重排队。

全量行/文件内存、估算行数 int 上限、i18n、`ageMs` 系统时区、看门狗判重后的恢复取舍等 inventory 观察项不借本批扩改。本批尤其不得为“优化”引入流式新协议、新存储、新依赖或跨批签名变化。

## 9. 施工后证据要求与本次 NOT_RUN

以下是给施工者的验收要求，不是本 preflight 已执行的结果：

1. Import 多节点环：异常不逃出、无看门狗时 FAILED、无在途残留；正常依赖排序和成功导入回归。
2. Async：正常四类型分派不变；分别注入 endRunner/clear/unregister 的 RuntimeException，确认其余清理仍按固定顺序执行且失败有 Throwable 日志；不得改变 runner 终态。
3. 取消：DB 权威、Redis 命中/失败回查、本地 flag/listener、250ms 负缓存、DB 不可用 fail-closed、取消终态和条目收敛保持。
4. Watchdog：连续扫描不重复 issue/计数，租约三态和 UNAVAILABLE 分层不变，judged 登记先于 issue/终态；现有调度周期与停机用例保持。
5. 配置：引用 B05 的 batch 0/负数、delay 负数、默认 100/300 和合法 0 delay 证据；B16 不新增重复校验。
6. 暂存行：项失败仍写 FAILED 且没有新增清理；保留 B16-DATA-01，不将 characterization 测试包装成用户数据裁决。
7. 完工后按 brief 和主仓规范执行逐单方法验证、IDEA Maven 离线 package（不 clean）、IDEA Reformat、逐 hunk 审查和 standards 门禁。

| 项目 | 本次 preflight 状态 |
| --- | --- |
| 规范、brief、5 个生产文件与直接调用链静态阅读 | 已完成 |
| 单元/集成测试、编译、package、格式化、提交门禁 | **NOT_RUN** |
| 真实依赖环导入、正常导入/导出、H2 事务与 HTTP/SSE | **NOT_RUN** |
| 真实 Redis、Redis Cluster、跨实例 pipeline/取消/心跳 | **NOT_RUN** |
| 真实多服务实例、随机路由、故障接管、看门狗判死和 Spring 停机 | **NOT_RUN** |

本报告仅是施工前静态白名单，不是施工完成、测试通过、暂存数据清理批准或真实 Redis/Cluster/多实例通过证据。
