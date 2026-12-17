# 生产线程池与容量基线

- 日期：2026-12-17
- 范围：主应用 `backend/src/main/java`、`backend/src/main/resources`（不含测试、spike 原型、压测脚本）
- 事实盘点依据：`POOL-FACTS.md`（生产线程池/调度池 33 项逐项盘点）；本文件记录在“最大线程数 ≤ 50、按需创建、不得静默 clamp”约束下的裁决与容量依据。
- 通常在线量假设：同时在线 AI 用户通常不超过 10，另有少量任务浏览器订阅；这些数字仅用于容量设计，不是限流或配额。

## 1. 本次变更与保持不变

| 资源 | 变更前 | 变更后 | 位置 |
| --- | --- | --- | --- |
| Tomcat HTTP 工作线程 | 框架默认 `max=200`、`min-spare=10`，线程等待队列默认无界 `2147483647` | `max=50`（按需扩展上限，不是预建 50 线程）、`min-spare=10`、`max-queue-capacity=100` | `backend/src/main/resources/application.yml` `server.tomcat.threads.*` |
| Reactor 全局 `boundedElastic` | 默认线程上限 `10 × availableProcessors`，每线程队列 `100000` | 固定线程上限 `50`、每线程队列 `100`，应用入口在 `SpringApplication.run` 之前通过官方系统属性 `reactor.schedulers.defaultBoundedElasticSize=50`、`reactor.schedulers.defaultBoundedElasticQueueSize=100` 设置 | `backend/src/main/java/com/example/configmgr/ConfigMgrApplication.java`（`configureThreadCaps()`） |
| SSE 共享写池 `SseWriteResource.writerPool` | 64（已由 Task 2 提交 `e682ff63` 收敛） | **32**（本次不再改值；`SynchronousQueue`、15s 写预算、饱和/超时摘除恢复语义不变） | `common/sse/SseWriteBudget.DEFAULT_MAX_WRITER_THREADS`、`SseWriteResource` |
| 可配置线程池 | 仅正数/0 语义检查，无上限 | 启动期校验 1..50 / 0..50（见 §2），51 启动失败并点名键和当前值，不静默截断 | `AiProperties`、`ReadinessProperties` |
| 其余项目池 | 1/2/4/8/20 等既有取值 | **保持现状**，不因缺少压测报告盲改 | 见 §3 33 项清单 |

保持不变的关键语义：`server.tomcat.connection-timeout=120000`、Tomcat graceful shutdown、SSE emitter lifetime、`spring.threads.virtual.enabled=false`、各池的队列/拒绝策略与关闭等待策略。

## 2. 可配置线程数启动校验

| 配置键 | 默认 | 允许范围 | 校验行为 |
| --- | --- | --- | --- |
| `app.ai.suspend.pool-size` | 20 | 1..50 | 越界（含 0、51）启动失败，错误消息点名 `app.ai.suspend.pool-size` 与当前值；不静默 clamp |
| `app.ai.resume.trigger-pool-size` | 2 | 1..50 | 越界（含 0、51）启动失败，错误消息点名键与当前值 |
| `app.ai.sse.delivery-pool-size` | 8 | 0..50 | 保留 `0 = direct`（不建投递池、投递执行器回落同步直执）；51 启动失败，错误消息点名键与当前值 |
| `app.health.readiness.probe-threads` | 4 | 1..50 | `ReadinessProperties.verify()` 启动期校验；51 启动失败，错误消息点名键与当前值 |

校验由 `AiProperties.verifyThreadPoolCaps()`（`@PostConstruct`）与 `ReadinessProperties.verify()` 执行；非法配置不会被截成 50 后继续启动。

## 3. 主应用 33 个项目线程池/调度池逐项裁决

说明：core/max 为线程数；除标注外均为默认 Spring 装配实际创建（共 27 个），带“回退”标记的 6 个仅在非 Spring/轻量装配或注入 null 时创建。依据分类：**量化/压测引用**（有压测定值、量化推导或明确规模等式）、**定性**（源码有定性容量说明但无量化/压测）、**未量化**（仅固定常量/结构推导，未见独立容量依据）。

### A. 模型与 AI 运行相关（14 个）

| # | 池 / Bean | 位置 | 用途 | core/max | 队列 | 裁决 | 依据分类与说明 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `aiToolTimeoutExecutor` | `ai/config/AiModelConfig` | 工具执行超时监视；调用方 `Future.get(timeout)`，饱和抛 `ToolExecutorSaturatedException` | 0 / 20（派生自 `suspend.pool-size`，受 1..50 校验） | `SynchronousQueue`（不排队） | 保留 20；配置上限 50 | 定性/语义：每轮至多一个工具在跑、容量即并发上限；无独立压测 |
| 2 | `aiResumeLeaseRetryScheduler` | `ai/config/AiModelConfig` | 续租重试、启动后续链、续跑通知验证的延迟调度 | 1 / 1 | `DelayedWorkQueue`（JDK 无界） | 保留 1 | 未量化：仅固定 1 线程，多个消费者共享 |
| 3 | `aiCancelFinalizeRetryScheduler` | `ai/config/AiModelConfig` | 取消收尾延迟重试调度 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：仅固定 1 线程 |
| 4 | `ContextSummaryClient` 摘要线程池 | `ai/context/ContextSummaryClient`（Bean `ContextConfig`） | L2/L3 上下文摘要模型调用 | 4 / 4 | `ArrayBlockingQueue(8)` | 保留 4/8 | 定性/语义：压缩单轮内串行，队满拒绝并映射 `AI_SUMMARY_UNAVAILABLE`；无压测数据引用 |
| 5 | `aiRunExecutor` | `ai/exec/AiExecutorConfig` | AI 轮次驱动/挂起执行 | 20 / 20（派生自 `suspend.pool-size`） | `SynchronousQueue`（队列 0） | 保留 20；配置上限 50 | 定性/语义：容量即挂起并发上限，饱和快速失败 503 `SUSPEND_POOL_SATURATED`；20 无独立压测 |
| 6 | `aiStreamWatchdog` | `ai/exec/AiExecutorConfig` | 流式看门狗 1s 节拍 + 5s 心跳调度 | 2 / 2 | `DelayedWorkQueue` | 保留 2 | 定性：节拍体无 I/O；未给出轮数与线程数的量化关系 |
| 7 | `aiCancelPoll` | `ai/exec/AiExecutorConfig` | 每轮 1Hz 取消标志轮询 | 2 / 2 | `DelayedWorkQueue` | 保留 2 | 量化推导（注释）：正常 Redis 亚毫秒下 2 线程覆盖默认 20 并发轮 20 次/秒，故障 5s 退避；无独立压测 |
| 8 | `aiSessionPurgeRetryScheduler` | `ai/exec/AiExecutorConfig` | 会话销毁 pending 自动重试调度 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程，周期 30s、单轮候选上限 10、带分布式锁 |
| 9 | `aiResumeTrigger` | `ai/exec/AiExecutorConfig` | 续跑触发轻量执行器；亦承载 `RedisResumeNotifyBus` 监听容器的 dispatch/subscription | 2 / 2（`trigger-pool-size`，受 1..50 校验） | `LinkedBlockingQueue(16)` | 保留 2/16；配置上限 50 | 定性：仅称任务很短、队列有界、饱和拒绝；未给出 2/16 推导 |
| 10 | `kbRefreshExecutor` | `ai/kb/KbSchedulerConfig` | 知识库刷新原生调度池（`kbRefreshScheduler` 复用同一池） | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程，刷新 10m、版本轮询 30s |
| 11 | `CachedKbSource.leaseScheduler` | `ai/kb/CachedKbSource`（条件依赖） | KB Redis 缓存刷新锁租约续期 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：每 10s 续租唯一 lease，跨实例单持有者 |
| 12 | `AiSseDeliveryResource.deliveryPool` | `ai/run/AiSseDeliveryResource` | AI SSE 帧投递/回放/唤醒/activity touch | 8 / 8（`delivery-pool-size`，受 0..50 校验） | `LinkedBlockingQueue(poolSize×64 = 512)` | 保留 8/512；配置上限 50，0=direct | **量化/压测引用**：`app.ai.sse.delivery-pool-size=8` 为 T3-5 压测定值；慢连接数 < 池容量才不饿死；饱和拒绝并摘除触发订阅者；源码未展开压测报告原文 |
| 13 | `AiSseDeliveryResource.attachKeepaliveScheduler` | `ai/run/AiSseDeliveryResource` | 非驱动方 attach 连接保活心跳（5s） | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程承载本实例全部 attach 心跳 |
| 14 | `LeaseService.DefaultRenewScheduler` | `ai/run/LeaseService` | `markDriving` 租约自动续租（10s）与存活判据 | 2 / 2 | `DelayedWorkQueue` | 保留 2 | 定性/语义：单线程会被 Redis 2s 超时阻塞所有租约续租，固定 2 线程隔离慢命令；登记上限 1024；无 1024 租约压测 |

### B. SSE / 任务 / 作业 / 会话 / 就绪探测等（13 个默认装配 + 6 个回退）

| # | 池 / Bean | 位置 | 用途 | core/max | 队列 | 裁决 | 依据分类与说明 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 15 | `RedisFrameWakeBus.dispatchExecutor` | `ai/run/RedisFrameWakeBus` | AI 帧唤醒发布合并/重试与监听容器派发 | 2 / 8 | `LinkedBlockingQueue(1024)` | 保留 2/8/1024 | 定性：唤醒为毫秒级读档+入队，饱和在调用线程内联执行不丢通知；无活跃 run 速率量化 |
| 16 | `RedisFrameWakeBus.subscriptionExecutor` | `ai/run/RedisFrameWakeBus` | 帧唤醒监听容器 subscribe/unsubscribe | 1 / 2 | `LinkedBlockingQueue(64)` | 保留 1/2/64 | 定性：订阅极短，队列有界防重连风暴；恢复失败时容器会在订阅线程 sleep(recoveryInterval=5s)，无重连风暴压测 |
| 17 | `StartupResumeRunner.sweepExecutor` | `ai/run/StartupResumeRunner`（条件创建） | 启动续跑扫描与运行期死轮扫描（120s） | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程，扫描以租约单飞 |
| 18 | `SessionGate.watchdog` | `ai/session/SessionGate` | 会话锁 holder watchdog 续期（30s） | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程，所有 holder 共享，无持锁数/Redis 延迟容量推导 |
| 19 | `SseWriteResource.writerPool` | `common/sse/SseWriteResource` / `SseWriteBudget` | AI 与任务 SSE 单帧共享写出池 | 0 / **32**（Task 2 已由 64 收敛） | `SynchronousQueue`（不排队） | 保留 32（本次不改） | 设计推导（Task 2）：32 = 默认 delivery pool 8 的 4 倍，覆盖通常 ≤10 个在线 AI 用户、少量任务浏览器订阅及故障余量；按需创建、饱和 `SATURATED` 摘除触发订阅者；15s 写预算不变；Task 2 未做 32 满载压测（真实慢客户端故障注入 NOT_RUN） |
| 20 | `SseWriteResource.timeoutScheduler` | `common/sse/SseWriteResource` | AI 异步写出 15s 单帧超时定时器 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 守护线程，仅短定时任务；未证明最高帧率下容量 |
| 21 | `AsyncConfig.applicationTaskExecutor` | `config/AsyncConfig` | 业务 `@Async` 作业执行（导出/预检/导入/发布 runner） | 4 / 8 | `LinkedBlockingQueue(200)` | 保留 4/8/200 | 定性：注释称覆盖任务中心真实并发并与 Hikari 10 比较；无并发作业压测数字 |
| 22 | `ReadinessProbeRunner.executor` | `health/ReadinessProbeRunner` | `/health/ready` 并发执行所有就绪探针 | 4 / 4（`probe-threads`，受 1..50 校验） | `ArrayBlockingQueue(8)` | 保留 4/8；配置上限 50 | 定性/语义：threads 应 ≥ 当前 4 个探针维度，共享 2s 对齐 LB 1–5s 探测余量，队列 8 吸收抖动、满则 saturated DOWN；无 LB 频率实测 |
| 23 | `TaskEventDispatchConfig.taskEventDispatchExecutor` | `task/config/TaskEventDispatchConfig` | 任务 SSE 跨实例帧监听容器消息派发 | 2 / 4 | `LinkedBlockingQueue(256)` | 保留 2/4/256 | 定性：注释称 2~4 线程足以覆盖少量浏览器订阅，分发体最坏阻塞 15s，队列 256 满经 `DropFrameExecutor` 丢帧；无订阅规模量化 |
| 24 | `TaskEventDispatchConfig.taskEventSubscriptionExecutor` | `task/config/TaskEventDispatchConfig` | 任务 SSE 跨实例 subscribe/unsubscribe | 1 / 2 | `LinkedBlockingQueue(64)` | 保留 1/2/64 | 定性：订阅/退订毫秒级，队列满经 `InlineOnRejectExecutor` 在调用线程内联执行；无重连量推导 |
| 25 | `TaskSseSchedulerConfig.taskEventScheduler` | `task/config/TaskSseSchedulerConfig` | 任务 SSE 远端订阅失败有界重试调度（10/20/40/60s，最多 5 次） | 2 / 2 | `DelayedWorkQueue` | 保留 2 | 定性：注释称 2 线程足够覆盖一次性轻量重试动作；无并发重试压测 |
| 26 | `JobHeartbeatRegistry.ticker` | `job/service/JobHeartbeatRegistry` | 作业共享心跳进程级 ticker（30s） | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程，周期由 TTL/3 推导，pipeline 批量 32；无容量压测 |
| 27 | `JobWatchdog.scheduler` | `job/service/JobWatchdog` | 作业看门狗周期扫描（10s） | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：固定 1 线程，每实例全量扫在途作业；无扫描耗时/并发作业量压测 |
| 28 | `ConfirmGate` 回退 `retryExecutor`（条件回退） | `ai/gate/ConfirmGate` | 未注入调度器时的确认门租约重试调度 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：仅回退路径；Spring 默认注入 `aiResumeLeaseRetryScheduler`，不创建 |
| 29 | `SpToolCallingManager` 回退 `toolTimeoutExecutor`（条件回退） | `ai/gate/SpToolCallingManager` | 未注入工具超时执行器时的自管回退池 | 0 / 20（派生自 `suspend.pool-size`） | `SynchronousQueue` | 保留；配置上限 50 | 未量化：仅回退路径，复用挂起池配置；Spring 默认注入 `aiToolTimeoutExecutor`，不创建 |
| 30 | `KbService` 回退 `ThreadPoolTaskScheduler`（条件回退） | `ai/kb/KbService` | 非 Spring 两参构造器路径的知识库刷新调度 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：仅回退路径；Spring 注入 `kbRefreshScheduler`，不创建 |
| 31 | `CancelledRunFinalizer` 回退 `retryExecutor`（条件回退） | `ai/run/CancelledRunFinalizer` | 未注入取消收尾调度器时的重试调度 | 1 / 1 | `DelayedWorkQueue` | 保留 1 | 未量化：仅回退路径；Spring 注入 `aiCancelFinalizeRetryScheduler`，不创建 |
| 32 | `RedisTaskEventBus` 回退 `ownedDispatchExecutor`（条件回退） | `task/service/RedisTaskEventBus` | 未注入派发执行器时的任务事件派发 | 2 / 2 | `LinkedBlockingQueue(256)` | 保留 2/2/256 | 未量化：仅回退路径，规格同 #23（但 core=2 不扩容）；Spring 默认不创建 |
| 33 | `RedisTaskEventBus` 回退 `ownedSubscriptionExecutor`（条件回退） | `task/service/RedisTaskEventBus` | 未注入订阅执行器时的任务事件订阅 | 1 / 2 | `LinkedBlockingQueue(64)` | 保留 1/2/64 | 未量化：仅回退路径，规格同 #24；Spring 默认不创建 |

不另计池的包装/复用：`KbSchedulerConfig.kbRefreshScheduler`（`ConcurrentTaskScheduler` 复用 #10）、`TtlExecutors` 装饰 #6/#7/#25、`SseWriteBudget`/`budget` 包装 #19/#20（`direct()` 同步直执不建池）、`RedisResumeNotifyBus` 复用 #9、`RedisFrameWakeBus`/`RedisTaskEventBus` 监听容器复用上述执行器、`ExecutorShutdownLifecycle` 仅做有界关闭协调。

## 4. 框架隐式线程资源与连接池（不计入 33 个项目池）

### 4.1 Tomcat（内嵌 HTTP 工作线程）

- 配置：`server.tomcat.threads.max=50`、`min-spare=10`、`max-queue-capacity=100`，由 Spring Boot 绑定到 `ServerProperties.Tomcat.Threads` 并应用到 `AbstractProtocol`（`setMaxThreads` / `setMinSpareThreads` / `setMaxQueueSize`）。
- 变更：`max` 200 → 50（框架默认 200）；线程等待队列 `2147483647`（JDK 无界）→ 100；`min-spare=10` 保持；`acceptCount=100`、`maxConnections=8192` 保持框架默认；`connection-timeout=120000` 与优雅停机配置不变。
- 容量依据：50 为全局硬上限，覆盖通常 ≤10 个在线 AI 用户、少量任务浏览器订阅、健康探测与普通配置/任务 API 并发；`max` 是按需扩展上限而非预建 50 线程，`min-spare=10` 维持常态并发不反复建线程；队列 100 与默认 `acceptCount=100` 构成有界等待层：当 50 工作线程全部占用且等待队列 100 已满时，新请求由 Tomcat 连接器按自身拒绝/超时行为处理（不再无限排队），不会超过 50 线程扩池；connection-timeout 仍为 SSE 容器写兜底（约 116s）且不改变 15s 业务写预算。
- 依据分类：定性/结构推导（工作线程与队列有界；未做真实 50 线程满载压测）。

### 4.2 Reactor `boundedElastic`（全局共享调度器）

- 变更前：仓库未配置 `reactor.schedulers.*`，Reactor 默认线程上限 `10 × availableProcessors`（可用 CPU ≥6 即 >50），每 backing thread 队列 `100000`。
- 变更后：`ConfigMgrApplication.configureThreadCaps()` 在 `SpringApplication.run` 前调用，设置官方系统属性 `reactor.schedulers.defaultBoundedElasticSize=50`、`reactor.schedulers.defaultBoundedElasticQueueSize=100`（固定值，先于任何 Spring/Reactor 调度器初始化）；不新增依赖、不创建新调度器。
- 容量依据：Reactor 官方 scheduler 为全局共享（Spring AI 记忆 advisor 读等在此执行）；固定 50 与全局 50 上限一致；每线程队列 100（共 50×100 有界等待容量）替代原 100000 无界堆积；队列满时由 Reactor boundedElastic 自身拒绝新任务（不再无界积压），不新增项目自带队列。
- 依据分类：定性/官方默认值收敛；未执行 Reactor 满队列压力测试。

### 4.3 JDK `HttpClient` / Spring 调度默认能力

- JDK `HttpClient`：`HttpKbSource` 单例、`AiConnectionProbe` 复用单例、`AiProviderRegistry` 的 WebClient 固定 `JdkClientHttpConnector`；均未设置自定义 `executor`，线程由 JDK 内部 selector/worker 管理，未暴露固定 max，项目不新增自管 executor，无法给出固定数值。
- Spring `@Async` 使用项目自有 #21；主应用无 `@EnableScheduling`/`@Scheduled`，不存在 Spring 默认单线程调度器。
- HikariCP：每实例最多 10 条 DB 连接（H2 缺省 10，postgresql/h2tcp 显式 `maximum-pool-size=10`），是连接池不是线程池，不计入线程数；Lettuce/Redis 未配置连接池，3 个 `RedisMessageListenerContainer` 均显式使用上述项目池，不落入 Spring 默认无界 `SimpleAsyncTaskExecutor`。

## 5. 容量依据分类汇总

- **量化/压测引用**：#7 `aiCancelPoll`（2 线程覆盖 20 并发轮 1Hz 的推导）、#12 `AiSseDeliveryResource.deliveryPool`（T3-5 压测定值 8）、#22 `ReadinessProbeRunner`（4 探针维度/2s 共享时限/LB 1–5s）；另 #19 `writerPool=32` 为 Task 2 的设计推导（delivery pool 8 的 4 倍、通常 ≤10 在线 AI + 少量任务订阅）并已实现，但 Task 2 未做 32 满载压测。以上均未在 Task 3 重新压测。
- **定性说明**：#1、#4、#5、#6、#9、#14、#15、#16、#21、#23、#24、#25 及 Tomcat/Reactor 框架资源；有源码注释的用途/饱和语义说明，但缺少独立压测或精确规模公式。
- **未量化（固定常量/结构推导）**：#2、#3、#8、#10、#11、#13、#17、#18、#20、#26、#27、#28、#29、#30、#31、#32、#33；保持既有 1/2/4/8/20 取值，不因缺少压测报告盲改。
- **归入框架/非线程池**：Tomcat 与 Reactor boundedElastic（框架隐式资源，已收敛上限）、JDK HttpClient（无固定 max）、HikariCP 连接 10（连接数非线程数）、Lettuce/Redis 连接。

## 6. 拒绝/背压与边界

- Tomcat：工作线程 50 + 线程等待队列 100（另有框架默认 acceptCount 100/连接上限 8192 保持）；满时由连接器拒绝/超时，不扩线程；connection-timeout 120s 未改。
- Reactor boundedElastic：全局 50 线程 + 每线程队列 100；提交超过队列容量由 Reactor 调度器拒绝，不静默丢弃为成功、不无界堆积（具体调用方异常路径沿用现有处理）。
- 项目池拒绝/摘除语义保持：`aiRunExecutor` 队列 0 饱和 503；`aiResumeTrigger` 队列 16 满 AbortPolicy→`EXECUTOR_SATURATED`；`deliveryPool` 队列 512 满摘除触发订阅者；`writerPool` SynchronousQueue 饱和 `SATURATED` 摘除触发订阅者；任务事件派发队列 256 满丢帧（依赖前端重连/快照轮询）；任务事件订阅队列 64 满调用线程内联；就绪池线程 4 + 队列 8 饱和记 DOWN；摘要池队列 8 满 `AI_SUMMARY_UNAVAILABLE`；其余池保持既定队列/拒绝策略。
- 依据：通常同时在线 AI 用户 ≤10、少量任务浏览器订阅；50/32/20/8 等上限按需创建而非预建，避免空闲线程与无界队列堆积。

## 7. 范围外与未实测边界

- **Spike 原型**：`spike/sp01ab`、`sp01c`、`sp01d`、`sp02` 为独立 PoC（独立端口/配置），其中 `spikeExecutor`、`@Scheduled` 默认调度器、Tomcat max=40 或默认 200 均不属于主应用 33 个生产池/本文件整改范围。
- **压测/性能脚本与测试池**：`scripts/perf` 下 Python `ThreadPoolExecutor`、`scripts/perf/ai-api` 并发控制、`frontend/e2e` 的 `--app.ai.suspend.pool-size=3` 测试参数及测试专用池不属于主应用生产整改范围；前端无 Web Worker 线程池。
- **未实测（NOT_RUN）**：未启动主应用/未采集 JVM 线程转储；未执行真实 20/50/100 实例资源压测、Tomcat 50 线程/队列 100 满载与慢客户端故障注入、Reactor boundedElastic 满队列压测、Redis Cluster/多实例滚动验收；未重新运行 T3-5 压测或 32 写池满载压测。本文件数值来自源码、Spring Boot/Reactor 官方默认值与既有盘点和设计依据，不主张已完成上述压测。
