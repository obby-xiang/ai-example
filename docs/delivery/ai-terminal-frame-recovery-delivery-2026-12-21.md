# AI 对话终帧根治交付摘要（2026-12-21）

## 范围

终帧根治：终态快照缺终帧时的统一对账、受 fencing 保护的补帧、带状态归档读取与有界降级收口（后端 worktree `terminal-frame-fix`，已集成最新 `origin/main` `9fcc6c49`，含 Task B 回退后的 `list_tasks` 原查库链与 Task A 预检快照）。

- 生产文件（8）：`ConfirmGate.java`、`FrameStore.java`、`RedisFrameStore.java`、`ResumeNotifyListener.java`、`ResumeService.java`、`RunStore.java`、`SseChatEmitter.java`、`StartupResumeRunner.java`。
- 测试文件（23，含新增 2 个）：新增 `TerminalFrameRecoveryTest.java`、`ResumeBeanWiringCycleTest.java`；既有 `FakeLeaseRedis.java`、`InMemoryFrameStore.java`、`RunStoreFrameStore.java`、`ResumeProviderGoneTerminalTest.java`、`RunStoreRunIndexPruneTest.java`、`SseChatEmitterAuthorityFailureTest.java`、`SseChatEmitterDeliveryInvariantTest.java`、`SseChatEmitterDeliveryTest.java`、`SseChatEmitterFrameStoreTest.java`、`SseChatEmitterIdentityTest.java`、`SseChatEmitterReasoningFramesTest.java`、`SseChatEmitterRecordIdentityRequiredTest.java`、`SseChatEmitterRecordLanguageTest.java`、`SseChatEmitterReplayLiveBufferTest.java`、`SseChatEmitterWakeRecoveryTest.java`、`SpToolCallingManagerRecordIdentityRecoveryTest.java`、`FrontendResultToolStartConformanceTest.java`、`ResumeToolStartBackfillConformanceTest.java`、`SessionBusyFrameIsolationConformanceTest.java` 同步状态读口/替身契约。
- 本交付文档与同批 `docs/delivery/development-standards-review.json` v4 记录。
- 集成说明：`ConfirmGate.java` 合并处逐 hunk 保留宿主 `SchemaSnapshotContext` 预检逻辑与本片统一终帧对账；宿主 `SpToolCallingManager.java`、`AiTools.java`、`ListTasksResultViewProvider.java` 等保持 `origin/main` 回退 Task B 后的原查库链，未重新引入 `resultData` 快照 API，未夹带回退或前端任务。

## 功能逻辑变化摘要

1. **统一终帧对账与写门/归档失败出口**：`SseChatEmitter.reconcileTerminalFrame(reason)` 统一读取快照与归档三态，确认已归档则幂等收尾，确认缺失则按所有权补帧，读不出/暂不可补则进入单一连续未确认计数，第 3 次向当前在线订阅者发送明确 `error{code=AI_REDIS_UNAVAILABLE,retryable=true,degraded=true,unarchivedTerminal=true,terminalUnconfirmed=true}` 并收流；原因仅进入参数化 WARN 日志，不新增 wire 字段。写门拒绝终帧、终帧归档失败、`/events`、分页结束、wake、周期对账、恢复候选/准入失败、启动扫描、通知丢失与派发预算耗尽均接入统一对账。恢复候选仅在真实归档/补帧确认后按 score CAS 清理。
2. **补帧所有权与持久事实**：仅 `HELD && heldEpoch>0 && isWritePermitted` 或 `NEVER_HELD/LOST` 重新 `acquireFenced` 成功并复核 `HELD/epoch>0/写门` 的本实例可补帧；`HELD_ELSEWHERE` 保持 PENDING，设施不可用/获取失败保持 UNKNOWN；无 lease 装配才允许 epoch=0。内容只取终态快照持久事实（DONE/CANCELLED `done`、FAILED 原 `code/message` 及可用终局字段），不改写快照、不复活模型驱动；终局由既有 fence/终局 Lua 裁决。
3. **带状态读口与三态边界**：`FrameStore.readRawFromWithStatus` 为必须实现的抽象读口；`RedisFrameStore` 对缺 `frame`/坏 JSON、gap 探测与读取异常显式返回 degraded 并保留 WARN/A3/A4 计数，读失败日志改为有界重试语义；`SseChatEmitter` 在 status 为 null 时按 degraded/UNKNOWN 处理，不再回退旧读口；wake/replay/扫描统一使用三态读口，坏帧不越过不伪造成正常空读。
4. **通知监听者依赖解环**：`ResumeNotifyListener` 删除直接 `ResumeService` 字段与 `@Autowired` setter，改为 `ObjectProvider<ResumeService>` 回调时懒解析，保留独立测试缝，解除 `ResumeNotifyListener -> ResumeService -> ResilientChatService -> RunStore -> LeaseService -> ResumeNotifyListener` 生产 Bean 循环依赖。
5. **测试替身与覆盖**：`InMemoryFrameStore` 对底层 `TreeMap` 读写统一加锁，`FencedTerminalFrameStore` 全读口同步并记录 stale-fence 命中；新增旧 epoch 迟到写真正命中 `fence > expectedEpoch` 分支、LOST 重新取租/他主持租负例、统一预算三类失败与 null status 降级回归；`ResumeBeanWiringCycleTest` 在禁用循环引用的真实 Spring 上下文验证装配。

## 审查结论

- 独立 DeepSeek 两轮审查：问题均已按 `FIX-ROUND-1.md` / `FIX-ROUND-2.md` 逐项修复；真实 RED→GREEN 日志与未执行边界如实记录。
- 独立 K3.1 Pro 终审 `K31-FINAL`：CHANGES_REQUIRED（C1/I1/I2/M1-M4）。
- 独立 K3.1 Pro 第二轮连续短复审 `K31-REREVIEW-2`：**APPROVED**，Critical 0 / Important 0 / Minor 0。

## 验证证据

- 第二轮逐项 RED→GREEN 日志与命令见仓外施工报告 `FIX-ROUND-2.md` 及 `logs/fix2-*`。
- 集成最新 `origin/main` 后实际执行：`mvn -o -s maven-settings.xml -DskipTests compile` BUILD SUCCESS（409 源文件）；逐类 `TerminalFrameRecoveryTest` 26/26、`ResumeBeanWiringCycleTest` 1/1、`ResumeNotifyListenerTest` 13/13、`ResumeProviderGoneTerminalTest` 11/11、`RunStoreRunIndexPruneTest` 13/13、`SseChatEmitterAuthorityFailureTest` 1/1、`SseChatEmitterFrameStoreTest` 24/24、`SseChatEmitterRecordLanguageTest` 10/10、`SpToolCallingManagerHostStartCallbackTest` 25/25、`ConfirmGateRecoveryNotificationTest` 5/5、`LeaseLossReadOnlyTest` 7/7。
- 提交前 IDEA Reformat Code 仅覆盖上述 8 个后端生产文件（通过指向本 worktree 的临时目录联接实际命中本 worktree；`ResumeService.java` 仅一处续行缩进格式化，其余 7 个文件已符合格式返回 ok；格式化后已逐 hunk 复核）。
- 提交后干净归档回归、`test-compile`/`checkstyle:check`/`pmd:check` 与真实门禁结果记录于仓外交付报告 `DELIVERY.md`。

## 边界

- NOT_RUN：全量后端测试套件、真实服务启动与启动日志、真实模型/E2E、真实 Redis Cluster、多 JVM、受控滚动；本批未以单进程替身替代这些验收。
- 未修改前端、AI 对话数据库边界、Redis 键/锁/TTL 脚本或协议核心字段；未新增跨请求缓存或永久补偿队列。
