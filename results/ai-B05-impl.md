# B05（context 下半）施工与审查记录

- worktree：`<REPO_ROOT>/.worktrees/std-ai-b05`
- 分支：`standards/ai-b05`
- 基线：`0e4109d1 合入AI配置规范整改`
- brief：`.superpowers/sdd/full-standards-audit/briefs/backend-ai/B05.md`
- 第 1 轮短返修：按 `results/ai-B05-deepseek-review.md` §2/§6，仅处理 `RedisContextStateStore` 的 Lombok `@NonNull`，其他 hunk 未动。
- 规范：`AGENTS.md`、`docs/delivery/development-standards.md`
- 修改方式：仅内置 `Read` + `Edit`，逐文件逐方法；未使用脚本、正则、`replace_all`、codemod、IDEA `apply_patch`，未新增依赖，未提交，未派子 agent。
- 规格变化：无（`specChanges = []`）。摘要定界符、空/截断判失败、`summary-timeout` 硬上限、熔断阈值、状态 key/TTL、压缩状态机、消息裁剪顺序均未改变。

## 1. 逐方法审查清单

说明：行范围为**修改前**读取快照中的源码行；最终文件因少量增删有几行位移。行数/决策点为人工计数（不含注释与空行；`||`/`&&`、循环、分支、`case`、`catch` 计入），未使用脚本。全部方法均 ≤50 行、圈复杂度 ≤20。

### 1.1 ContextSummaryClient

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `ModelCall.call` | 89-94 | 1 | 0 | 单方法模型调用扩展点，无实现 |
| 构造器 | 121-130 | 8 | 0 | 有界平台池：4 线程、队列 8、AbortPolicy、守护线程、允许核心线程回收；池在构造器创建，非静态、非普通方法创建 |
| `production` | 136-169 | 31 | 8 | 只用本轮 runtime；null/blank/text/`finishReason=length` 均失败；结构性禁用工具；无全局默认回落 |
| `summarize` | 172-212 | 37 | 8 | 超时 `cancel(true)`、中断恢复、拒绝映射 `AI_SUMMARY_UNAVAILABLE`；`ExecutionException` 的 `Error` 已改为原样抛出（见 §2.2） |
| `requireClosedSummary` | 220-240 | 17 | 6 | 必须唯一闭合块、块外无文字、无嵌套定界；空正文失败；不做截断 |
| `unavailable` | 242-244 | 3 | 0 | 统一业务码构造 |
| `close` | 250-268 | 15 | 3 | 等待满 2s 后取消；中断时先取消再恢复中断标记；保留自写实现，Guava 语义差异已写入 Javadoc（见 §2.6） |
| `cancelUnfinished` | 270-280 | 9 | 2 | `shutdownNow` 后逐项取消队列中的 `Future`；WARN 记录 queued/active/terminated |
| `executor` | 285-287 | 3 | 0 | 仅测试/诊断读取池 |

### 1.2 RollingSummarizer

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `Plan.changed` | 191-193 | 3 | 0 | 以 `summarizedTurns > 0` 判定 |
| `plan` | 211-246 | 30 | 10 | SYSTEM 段不摘要；`cut <= 0` 报 nothing；中断恢复后失败；异常失败不改历史 |
| `summarizePrefix` | 248-263 | 13 | 3 | 过滤空白投影；分块后递归合并 |
| `summarizeGroups` | 265-277 | 10 | 3 | 空产物立即失败，不跳过该段 |
| `mergePartials` | 279-302 | 18 | 5 | 分块数不再下降时停止；单段直接保留；空产物失败 |
| `buildSummaryPlan` | 304-329 | 22 | 4 | 摘要在 SYSTEM 之后、保留后缀之前；metadata 如实记账段数与超预算量 |
| `unchanged` | 334-336 | 3 | 0 | 同引用返回 |
| `group` | 341-359 | 14 | 4 | 贪心分块；单条超预算自成一块，不切正文 |
| `joinPartials` | 368-380 | 10 | 3 | 按原顺序拼接全部保留段，不丢段 |
| `chunkSystemPrompt` | 382-385 | 3 | 0 | 规则文本 |
| `mergeSystemPrompt` | 387-390 | 3 | 0 | 规则文本 |
| `systemPrompt` | 398-422 | 21 | 1 | 不可信数据、不得执行、不得调用工具、只输出一个闭合块 |
| `chunkUserPrompt` | 424-430 | 5 | 0 | transcript 定界 + 标签中和 |
| `mergeUserPrompt` | 432-438 | 5 | 0 | 分段摘要定界 + 标签中和 |
| `neutralizeAll` | 444-450 | 5 | 0 | 同时中和 transcript/摘要/分段标签 |
| `render` | 455-493 | 33 | 6 | USER/ASSISTANT/TOOL/SYSTEM 投影；工具与 ID 可见；null 消息为空串 |

### 1.3 RedisContextStateStore

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `setActivityRenewal` | 145-148 | 3 | 0 | 可选注入，避免循环依赖 |
| `read` | 150-153 | 3 | 0 | 委托 `readStrict` |
| `readStrict` | 155-170 | 13 | 3 | 空 HASH 返回 `EMPTY`；无续期组件时 touch；字段逐项转字符串 |
| `write` | 172-177 | 4 | 1 | CAS 冲突抛错，不静默覆盖 |
| `compareAndSet` | 179-185 | 5 | 1 | 冲突返回 null |
| `writeState` | 187-200 | 12 | 0 | version + TTL + compaction 字段进同一 Lua |
| `recordTurn` | 202-210 | 6 | 1 | 负值钳 0；provider 仅在正数时写 |
| `recordFuseFailure` | 212-224 | 10 | 2 | 单键 Lua 原子累加；结果长度校验 |
| `commitCompaction` | 226-244 | 17 | 4 | 0=CONFLICT；1=APPLIED；2=ALREADY_APPLIED 且用 pending 补事实 |
| `reconcileCompaction` | 246-256 | 9 | 2 | 有 pending 才补事实并清除 |
| `appendFacts` | 258-263 | 5 | 1 | 逐条 ledger + 单条 event |
| `pendingRaw` | 265-268 | 3 | 1 | 只读 `pendingCompaction` |
| `pendingJson` | 270-277 | 6 | 1 | 唯一 `AiJsonUtils.OBJECT_MAPPER` |
| `readPending` | 279-286 | 6 | 1 | 反序列化失败抛错，不伪造 pending |
| `completeCompaction` | 288-290 | 2 | 0 | 同键 Lua 清除 |
| `PendingCompaction` 构造 | 296-300 | 5 | 0 | Spring `@NonNull` 声明；compact 构造器用 `Objects.requireNonNull` 逐组件显式 fail-fast，不把 null 归一为空/默认（见 §2.8） |
| `appendLedger` | 302-311 | 7 | 1 | 单 Lua LPUSH/LTRIM/PEXPIRE，失败抛错 |
| `contextLedger` | 313-316 | 3 | 0 | 有界 20 |
| `appendEvent` | 318-327 | 7 | 1 | 有界 200 + eventId 去重 |
| `events` | 329-332 | 3 | 0 | 有界 200 |
| `readEvents` | 334-357 | 19 | 7 | 顺序保持；读/解析失败保留“降级为空”语义，但改为采样 WARN 且不打印内部 Redis 键（见 §2.3） |
| `contextKey` | 359-361 | 3 | 0 | 租户边界键 |
| `contextLedgerKey` | 363-365 | 3 | 0 | 租户边界键 |
| `contextEventsKey` | 367-369 | 3 | 0 | 租户边界键 |
| `ttlMillis` | 371-373 | 3 | 0 | 与会话 TTL 同源 |
| `touchQuietly` | 375-382 | 5 | 1 | 续期失败不阻断本次读取；改为采样 WARN（见 §2.3） |
| `parseInt` | 384-386 | 3 | 0 | Lua 返回值解析 |
| `parseLong` | 388-390 | 3 | 0 | Lua 返回值解析 |

### 1.4 MemoryWindow

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `Budget.from` | 94-99 | 5 | 1 | 从 `app.ai.memory.*` + `keep-tool-pairs` 装配 |
| `Plan.changed` | 119-121 | 3 | 0 | 以 `droppedTurns > 0` 判定 |
| `Plan.summary` | 126-136 | 11 | 0 | 只输出计数/原因，不含正文 |
| `plan`（3 参） | 151-153 | 3 | 0 | 兼容重载；`protectedToolCallIds` 已不由本类消费（见 §4） |
| `plan`（4 参） | 155-204 | 38 | 15 | token 预算 + 条数兜底；摘要不计 turn/条数但计预算；最后一段不动；不拆配对 |
| `emit` | 213-221 | 9 | 3 | 仅真改动时发 `memory_window`，只含元数据 |
| `dropOldestTurns` | 232-260 | 24 | 8 | 每步重算；保护活跃 run；不击穿 `minMessages`；切口落在 turn 边界 |
| `digestsOf` | 265-273 | 9 | 3 | 摘要在头部固定 |
| `withoutDigests` | 275-283 | 9 | 3 | 淘汰时隔离摘要 |
| `nonDigestCount` | 285-293 | 9 | 3 | 条数不含摘要 |
| `withDigests` | 298-306 | 7 | 1 | 摘要复位到最前；空摘要返回同引用 |

### 1.5 HardTrim

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `Plan.changed` | 43-47 | 3 | 0 | 以 `droppedTurns > 0` 判定 |
| `plan`（3 参） | 61-63 | 3 | 0 | 兼容重载 |
| `plan`（4 参） | 65-93 | 24 | 9 | SYSTEM/摘要固定；只丢 pin 之前的连续段；一次到位不循环 |
| `digestsOf` | 98-106 | 9 | 3 | 摘要识别 |
| `withoutDigests` | 108-116 | 9 | 3 | 截断时隔离摘要 |
| `withDigests` | 118-126 | 7 | 1 | 摘要复位到最前 |

### 1.6 ConversationTurns

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `Segment.size` | 36-40 | 3 | 0 | 半开区间长度 |
| `split` | 47-62 | 13 | 3 | 一条 user 起、到下一条 user 止；首段吸收残留 |
| `firstPinnedTurn`（4 参） | 78-81 | 3 | 0 | 兼容重载 |
| `firstPinnedTurn`（5 参） | 83-106 | 20 | 9 | 最近 N 轮、最后一段、活跃 run、未决 HITL 取最靠前者 |
| `containsRun` | 108-116 | 8 | 4 | 逐消息读 metadata.runId |
| `containsProtected` | 121-140 | 16 | 8 | assistant tool_calls 与 tool response 两侧都算 |

### 1.7 ToolResultClearing

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `Plan.changed` | 72-74 | 3 | 0 | 以 cleared 非空判定 |
| `clearedIds` | 76-78 | 3 | 0 | 稳定顺序 id |
| `plan`（3 参） | 91-93 | 3 | 0 | 兼容重载 |
| `plan`（4 参） | 105-122 | 15 | 4 | 空历史/无槽位同引用；savedTokens 钳 0 |
| `collectSlots` | 124-138 | 12 | 6 | 只收集 `ToolResponseMessage` 的 response 槽位 |
| `planClearing` | 140-168 | 24 | 10 | HITL、活跃 run、已清除跳过；pin 最近 N 条；按槽位替换 |
| `applyClearing` | 170-181 | 9 | 3 | **不原地修改入参**：逐消息重建新列表 |
| `isInProtectedRun` | 189-195 | 6 | 4 | metadata 为空/无 runId 不保护 |
| `isAlreadyCleared` | 200-202 | 3 | 2 | 只认当前占位符前缀（幂等） |
| `placeholder` | 209-211 | 3 | 0 | 固定中性串；参数仅为调用点签名（见 §4） |
| `rebuild` | 213-225 | 11 | 3 | 复制 responses 后替换，保留 metadata |

### 1.8 ContextTrigger

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `Level.wire` | 70-72 | 3 | 1 | none/L1/L2/L3 |
| `Level.fromWire` | 74-84 | 9 | 3 | null/非法值安全降为 NONE |
| `Level.advanceTo` | 89-94 | 5 | 2 | 最多升一级 |
| `Decision.triggered` | 108-110 | 3 | 0 | 非 NONE |
| `Decision.degraded` | 115-117 | 3 | 0 | 分母未知 |
| 构造器 | 122-124 | 3 | 0 | null 配置用默认值 |
| `effectiveReserve`（2 参） | 140-142 | 3 | 0 | 委托 3 参 |
| `effectiveReserve`（3 参） | 155-161 | 6 | 3 | 预留取配置/真实输出较大值，再按窗口一半收口 |
| `isUpgradeAllowed` | 169-173 | 5 | 0 | 只按原始目标级与谱系比较 |
| `isHardOverflow` | 181-183 | 3 | 1 | `limit > 0 && nextEst >= limit` |
| `upgradeAllowed` | 185-187 | 3 | 0 | B04/测试在用，保留（见 §4） |
| `hardOverflow` | 189-191 | 3 | 0 | B04/测试在用，保留（见 §4） |
| `hysteresisUnlocked`（4 参） | 193-195 | 3 | 0 | B04/测试在用，保留（见 §4） |
| `hysteresisUnlocked`（5 参） | 197-200 | 3 | 0 | 委托 canonical |
| `decide`（6 参） | 213-217 | 5 | 0 | 兼容重载 |
| `decide`（7 参） | 234-238 | 5 | 0 | 兼容重载 |
| `decide`（8 参） | 249-284 | 30 | 10 | 真值优先、整包估算兜底、阈值 70/80/95、分母收口 |
| `isHysteresisUnlocked`（4 参） | 308-310 | 3 | 0 | 委托 5 参 |
| `isHysteresisUnlocked`（5 参） | 318-330 | 10 | 3 | 扣不可压缩前缀；分母与 decide 一致 |

### 1.9 CompactionFuse

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `allowsSummary` | 51-53 | 3 | 0 | B04/测试在用，保留（见 §4） |
| `canSummarize` | 55-64 | 9 | 3 | closed 放行；open 到点放行；状态 null 放行 |
| `onSuccess` | 69-72 | 3 | 0 | 清零闭合 |
| `halfOpen` | 77-80 | 3 | 0 | 保留失败计数与冷却点；`nowMs` 仅签名一致（见 §4） |
| `onFailure` | 85-93 | 8 | 2 | 达阈值打开并给冷却窗；否则闭合累加 |

### 1.10 SystemMessages

| 方法 | 行范围 | 非注释行≈ | 决策点≈ | 审查结论 |
| --- | --- | --- | --- | --- |
| `leadingCount` | 34-43 | 8 | 3 | 只数开头连续 SYSTEM；null 为 0 |
| `leading` | 48-50 | 3 | 1 | null 返回空表；否则只读子列表视图 |
| `body` | 55-62 | 5 | 2 | **已修**：null 返回空表；正常输入保持同引用 |
| `reattach` | 63-73 | 7 | 1 | **已修**：body 为 null 时按空表处理，不再 NPE；system 空时保持同引用 |
| `isSystem` | 73-75 | 3 | 1 | null 安全 |

## 2. 实际修改

### 2.1 行为缺陷 1：`SystemMessages.body(null)` 返回 null

- 缺陷：契约要求集合返回不为 null，`body(null)` 却返回 null；`reattach(system, null)` 也会在 `addAll(null)` 处 NPE。
- RED（先加单方法测试，未改生产代码）：
  `SystemPrefixPreservationTest#missingHistoryProducesAnEmptyBodyInsteadOfNull`
  结果：`AssertionError: Expecting actual not to be null`，`Tests run: 1, Failures: 1`。
- GREEN：`body` 的 `count == 0` 分支用 `ObjectUtils.defaultIfNull(messages, List.of())`；`reattach` 先归一 `safeBody`。
  同一方法复跑：`Tests run: 1, Failures: 0, Errors: 0`，BUILD SUCCESS。
- 影响面：仅 null 防御路径；非空历史仍返回同一引用，正常裁剪行为不变。

### 2.2 行为缺陷 2：摘要任务抛 `Error` 被包装成可重试业务失败

- 缺陷：`ExecutionException` 分支只区分 `Exception`，`AssertionError`/`OutOfMemoryError` 等 `Error` 被包装成 `AI_SUMMARY_UNAVAILABLE`，把 JVM 级致命错误伪装成“摘要暂时不可用”。
- RED：新增 `ContextSummaryClientTest#fatalErrorFromModelCallIsRethrownAsIs`，模型调用抛 `AssertionError("fatal")`。
  结果：实际抛 `CodedIllegalStateException: summary request failed: java.lang.AssertionError: fatal`，测试失败。
- GREEN：`cause instanceof Error` 时原样抛出；其余未知 cause 仍映射 `AI_SUMMARY_UNAVAILABLE`，异常消息不再拼接 cause 文本（cause 作为 Throwable 保留）。
  同一方法复跑：BUILD SUCCESS。
- 影响面：只改变 `Error` 与未知 `Throwable` 的传播形态；`Exception` 仍原样抛出，超时/中断/拒绝的业务码不变。

### 2.3 失败可观测性：Redis 读失败与 TTL 续期失败

- `readEvents`：保留“读/解析失败降级为空列表”的既有调用约定（历史接口已将空事件作为可展示降级），但不再每次刷 WARN，改为 `LogSampling.canAcquire("context-history-read")`；日志只带 `sessionId`，不再打印包含租户/用户段的内部 Redis 键。
- `touchQuietly`：续期失败仍不阻断本次读取，但增加采样 WARN 并传入异常对象，避免“静默续期失败→会话过期”无迹可查。
- 未改变：TTL 取值、读写路径、`readEvents` 返回类型与空列表语义。

### 2.4 注释与死代码

- 删除 `ContextSummaryClient` 中已不存在的 `app.ai.context.summary-model`/AR-11 历史叙述；删除批次编号式标题。
- 删除 `RollingSummarizer`、`HardTrim`、`ConversationTurns`、`ToolResultClearing`、`ContextTrigger`、`CompactionFuse` 类头中的开发批次标签，保留设计稿章节引用。
- `ToolResultClearing` 的“迁移期消息”改为当前语义“无 runId 的消息”。
- `SystemMessages.leading` 的“不可变视图”更正为“只读子列表视图”（`subList` 是视图，不是不可变副本）。
- `RedisContextStateStore.PendingCompaction`：Lombok `@NonNull` 改为 Spring `@NonNull`；原 Lombok 生成检查的位置用 `Objects.requireNonNull` 逐组件显式拒绝 null，保持 fail-fast，不改成 null→空/默认值。
- `MemoryWindow.dropOldestTurns`：`java.util.function.*` 全限定名改为 import。

### 2.5 废弃 API 与工具复用核对

- 10 个文件内未发现 `@Deprecated` 引用；`OpenAiChatOptions.fromOptions`、`setToolCallbacks`、`setToolNames`、`setInternalToolExecutionEnabled`、`setToolContext`、`ChatModel.call`、`ChatResponse.hasFinishReasons` 为 Spring AI 1.1.7 当前调用面。对 `spring-ai-openai-1.1.7.jar` 的 `OpenAiChatOptions` 做只读 `javap -v` 核对，未出现 `Deprecated` 标记。
- `Thread.ofPlatform()` 为 JDK 21 当前 API；未使用 `new Thread`、未继承线程池。
- 判空/集合/Map：沿用 `StringUtils`、`CollectionUtils`、`MapUtils`、`ObjectUtils`；未手写同义工具。
- 关闭流程已核对 Guava 33.4.0 的 `MoreExecutors.shutdownAndAwaitTermination` 存在，但其“半程取消”语义与本项目“等满 2s”不同，故不替换（见 §2.6）。
- 未新增依赖，未修改 `AiJsonUtils`/`ObjectMapperCustomizers`/Jackson 基线。

### 2.6 资源释放

- `ContextSummaryClient.close` 保持自写关闭流程：`shutdown()` → 等满 2s → 超时/中断时 `shutdownNow()` → 取消队列 `Future` → 中断标记恢复。
- 未改用 Guava `MoreExecutors.shutdownAndAwaitTermination`：其语义是先等一半预算就 `shutdownNow`，与项目“等满 2s 再取消”不同；为复用而改变等待语义会违反 brief §6。差异已写入方法 Javadoc。
- 未发现其他需要手动释放的线程池、流、连接或租约。

### 2.7 Unicode 与流式边界

- 本批不做字节流解码或二次转码；`RollingSummarizer` 只在完整消息边界拼接/分块，不截断摘要正文（超预算时保留全部段）。
- `ContextSummaryClient.requireClosedSummary` 的 `indexOf/substring` 仅在 ASCII 定界符（`<conversation_summary>`/`</conversation_summary>`）处切割，不会命中 UTF-16 代理对中间；`trim` 只去空白。
- 空/半截摘要按失败处理，不把未闭合内容当成功；未改变既有失败语义。

### 2.8 Null 性注解返修（第 1 轮复审阻断项）

- 问题：`RedisContextStateStore` 仍 `import lombok.NonNull`，`PendingCompaction` 的 `ledgerEvents`/`event` 组件使用 Lombok `@NonNull`；不符合 Null 性注解只能使用 Spring `@NonNull`/`@Nullable` 的新规。
- 修复：
  - 删除 `lombok.NonNull`，改为 `org.springframework.lang.NonNull`；两个组件仍显式标注。
  - `PendingCompaction` 紧凑构造器改为
    `List.copyOf(Objects.requireNonNull(ledgerEvents, "ledgerEvents must not be null"))` 与
    `new LinkedHashMap<>(Objects.requireNonNull(event, "event must not be null"))`。
  - 未改回 `null -> 空列表/空 Map`；未改 `JsonProperty` 名称、Redis key、TTL、CAS/Lua、ledger/event 上限或任何其他 hunk。
- 新增直接测试 `RunStoreContextEventsTest#pendingCompactionRejectsNullComponentsBeforeRedis`：经公共 `commitCompaction` 传入 null `ledgerEvents`/null `event`，断言在触达 Redis 前抛 `NullPointerException` 且文案为新的显式拒绝。
  - RED：改前实际 NPE 文案为 `ledgerEvents is marked non-null but is null`，测试按新文案失败（`Tests run: 1, Failures: 1`）。
  - GREEN：改后同一方法通过（`Tests run: 1, Failures: 0, Errors: 0`）。
- 正常路径回归：`RunStoreContextEventsTest#eventsReadBackParsesStoredJsonWithTheBoundedWindow` 单方法通过，证明存储读口未受注解/构造器调整影响。

## 3. 编译与测试证据

编译（实际执行，覆盖全部生产+测试源码）：

```bash
cd backend
JAVA_HOME="<JAVA_HOME>" \
  "<IDEA_MAVEN>" \
  -o -q -s maven-settings.xml -DskipTests test-compile
```

结果：退出码 0，BUILD SUCCESS（修改前基线同样通过）。

单方法测试（每次只跑一个方法，未跑整类/逗号列表/循环/批量）：

| 测试方法 | 目的 | 结果 |
| --- | --- | --- |
| `SystemPrefixPreservationTest#missingHistoryProducesAnEmptyBodyInsteadOfNull` | 空值缺陷 RED→GREEN | 改前 FAIL（返回 null）；改后 PASS |
| `ContextSummaryClientTest#fatalErrorFromModelCallIsRethrownAsIs` | `Error` 传播 RED→GREEN | 改前 FAIL（被包装）；改后 PASS |
| `ContextSummaryClientTest#summaryOutputMustBeClosedInsideConversationSummary` | 普通摘要失败仍按原 `Exception` 路径抛出 | PASS |
| `SystemPrefixPreservationTest#memoryWindowKeepsSystemAtTheFrontWhenTurnsAreDropped` | 空值修复后 SYSTEM 前缀正常保留 | PASS |
| `RollingSummarizerTest#summaryFailureLeavesHistoryUntouched` | 摘要异常失败路径 + 新增日志不改变结果 | PASS |
| `MemoryWindowTest#tokenBudgetDropsTheOldestTurnsUntilUnderBudget` | import 调整后预算淘汰正常 | PASS |
| `RunStoreContextEventsTest#pendingCompactionRejectsNullComponentsBeforeRedis` | Spring `@NonNull` + 显式 `Objects.requireNonNull` 的 null 拒绝 RED→GREEN | 改前 FAIL（Lombok 文案）；改后 PASS |
| `RunStoreContextEventsTest#eventsReadBackParsesStoredJsonWithTheBoundedWindow` | 状态存储读口正常解析（返修后回归） | PASS |

所有 PASS 均为 `Tests run: 1, Failures: 0, Errors: 0`；未以整类或全量测试结果替代。

## 4. 未修改的跨批接口与残留（如实记录）

以下问题在 10 个生产文件内可见，但修复需要改其他批文件或公共签名，本批未动：

1. `MemoryWindow.Budget.keepToolResults` 已不由本类消费，`MemoryWindow.plan(...)` 的 `protectedToolCallIds` 也不由本类消费。删除会改动 `ResilientChatService`、`ResumeService` 及多个测试的构造/调用签名（跨 B16/B17 等），本批保留并在 Javadoc 中保留现状说明。
2. `ToolResultClearing.placeholder(name, tokens, toolCallId)` 的参数不参与正文，但被 `ToolResultShrinkTest`、`SpToolCallingManagerTurnBudgetTest`、`TranscriptEntriesTest` 调用；改签名属跨批测试改动，本批保留。
3. `ContextTrigger.upgradeAllowed`、`hardOverflow`、`hysteresisUnlocked(4 参)` 与 `CompactionFuse.allowsSummary` 是 B04 `ContextCompactor` 和现有测试在用的别名；布尔命名前缀不完全符合 §3.3，但删除/改名会破坏其他批编译，本批保留。
4. `CompactionFuse.onSuccess`/`halfOpen` 的 `nowMs` 参数未参与计算；调用点分布在 B04 与测试，保留签名一致性。
5. `HardTrim`/`MemoryWindow` 各自维护一份 `digestsOf/withoutDigests/withDigests`。抽公共类会新增文件并扩大本批范围，未做。
6. 多数 context 文件沿用 Tab 缩进（与项目其他 context 文件一致），本批未做整文件 Reformat，避免产生与逻辑无关的整文件 diff；IDEA Reformat Code 未执行（见 §5）。
7. 模型总并发上限 10：本批 10 个文件内未发现统一的模型并发 limiter；`ContextSummaryClient` 的 4 线程/队列 8 只约束摘要自身，是否与主对话、KB、工具内部调用共用同一总并发边界不由本批 10 文件实现，未新增第二套限流器，真实总并发验证为 `NOT_RUN`。

## 5. NOT_RUN

- 整类测试、全量测试、`mvn test`/`verify`、压测、E2E：未执行。
- 真实 Redis/Redis Cluster：`commitCompaction` 的 `pendingCompaction` 重放、CAS 冲突、TTL/PEXPIRE、跨实例路径未做真实运行验证；`PendingCompaction` 的显式 null 拒绝已有直接单方法测试，但真实 Redis 写入/重放仍为 `NOT_RUN`。
- 真实模型摘要调用、超时中断的真实 HTTP 收口、Spring 容器关闭时 `close()` 的真实销毁回调：未执行。
- 前后端服务启动、启动日志、健康检查、真实 SSE：未执行。
- IDEA Reformat Code、IDEA Inspect Code、Checkstyle/PMD：未执行（本批按要求只用 `Read`+`Edit`，且未提交）。
- 未运行 `node scripts/ci/check-d6-sync.mjs --standards`、pre-commit、GitHub CI。
- 未审查/修改 brief 之外的 AI 文件、`AiJsonUtils`、`ObjectMapperCustomizers` 或 Jackson 基线。

## 6. 交付物

- 生产代码：10 个文件全部逐方法阅读并均有改动；其中 5 个含代码变化（`ContextSummaryClient`、`RollingSummarizer`、`RedisContextStateStore`、`MemoryWindow`、`SystemMessages`），另 5 个仅注释/无行为变化（`CompactionFuse`、`ContextTrigger`、`ConversationTurns`、`HardTrim`、`ToolResultClearing`）。
- 测试：3 个新增单方法（均真实 RED→GREEN，含第 1 轮短返修的 `pendingCompactionRejectsNullComponentsBeforeRedis`）；5 个既有单方法回归（`eventsReadBackParsesStoredJsonWithTheBoundedWindow` 在返修后再跑一次）。
- diff：`diff/ai-B05.diff`、`diff/ai-B05.stat`（由 worktree 当前 `git diff` 生成，13 个文件，+86/−25，含 3 个测试方法）。
- 主仓副本：`.superpowers/sdd/full-standards-audit/results/ai-B05-impl.md`、`.superpowers/sdd/full-standards-audit/results/ai-B05.diff`、`.superpowers/sdd/full-standards-audit/results/ai-B05.stat`、`.superpowers/sdd/full-standards-audit/results/ai-B05-deepseek-review.md`、`.superpowers/sdd/full-standards-audit/diff/ai-B05.diff`、`.superpowers/sdd/full-standards-audit/diff/ai-B05.stat`。
- 本记录：`results/ai-B05-impl.md`。
