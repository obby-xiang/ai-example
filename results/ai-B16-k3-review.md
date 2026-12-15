# ai-B16 K3.1 Pro 独立终审

## 结论

**CHANGES_REQUIRED（仅因指定审查输入与验证证据缺失；未发现需要返修的生产代码缺陷）。**

当前 worktree 的实际 diff 已完成 6 个生产文件逐 hunk 静态审查，并核对 49 个测试文件适配。代码形态与任务描述一致：95 处 NeedBraces 未改条件，`ResumeService` 唯一 9 参构造器且死 Redis 字段已删除，53 个构造点仅做参数适配，`PendingToolCall` 只保留一处 `@JsonProperty("preflightPresent")`，未发现断言降低，正常对话、续跑、租约、帧、key 与 TTL 逻辑未被本批改写。

但终审指定的以下四份文件在主仓预期路径均不存在，worktree 内也不存在：

- `full-standards-audit/briefs/backend-ai/B16.md`
- `results/ai-B16-impl.md`
- `results/ai-B16-deepseek-review.md`
- `diff/ai-B16.diff`

因此无法完成规定的 B16 brief 对照、实施证据核对、DeepSeek 最终 APPROVED 原文核对及指定 diff 文件核对。本报告使用 `.worktrees/std-ai-b16` 当前实际只读 `git diff` 完成代码部分，不以任务转述代替缺失证据。补齐四份文件并确认其与本次所审工作树一致后，可针对证据部分复审；本项**不要求修改已审生产代码**。

## 审查范围与方法

- 主仓：`<REPO_ROOT>`
- worktree：`<REPO_ROOT>/.worktrees/std-ai-b16`
- worktree HEAD：`f187277b`（`standards/ai-b16`）
- 已读：主仓及 worktree `AGENTS.md`、`docs/delivery/development-standards.md`
- 实际工作树：55 个文件，320 行新增、187 行删除；6 个生产文件、49 个测试文件。
- 按默认三行上下文拆分共 136 hunks：生产 82 hunks、测试 54 hunks。
- 本审查仅做静态阅读、只读 Git diff/status 和内容定位；**未运行测试、编译、构建、服务、Redis 或 HTTP 验证，未派子 agent，未修改任何被审代码。**

## 唯一阻断项

### B16-K3-01：指定终审材料缺失，证据链无法闭合

任务输入转述“DeepSeek 最终 APPROVED、4 个指定单方法通过”，但相应报告及原始 diff 文件不可读取。本审查无法独立确认：

1. B16 的完整指定范围与验收口径是否仅为任务消息所列项目；
2. 4 个指定单方法的准确名称、执行命令、退出码及原始输出；
3. 3 条 RED 的准确名称与输出，以及实施报告是否如实保留其非通过状态；
4. DeepSeek APPROVED 是否对应当前同一工作树，而非先前内容；
5. 指定 `diff/ai-B16.diff` 是否与本次实际审查的 55 文件、136 hunks 完全一致。

处理方式：补齐上述四份文件后复审证据链。当前不得把任务转述写成本 K3.1 Pro 已核验的 PASS。

## 6 个生产文件逐 hunk 审查

| 文件 | hunks | 实际变更与审查结论 |
| --- | ---: | --- |
| `backend/src/main/java/com/example/configmgr/ai/run/LeaseService.java` | 3 | 两个 import hunk 将 Lombok `@NonNull` 换成 Spring `@NonNull`；一个注释 hunk 将“兼容口”改为当前重载语义。`effectiveLeaseTtl` 的返回值非空约束不变，租约获取、续租、epoch/fence、key、同槽 Lua 与 TTL 代码未改。 |
| `backend/src/main/java/com/example/configmgr/ai/run/PendingToolCall.java` | 1 | 仅删除 getter `isPreflightPresent()` 上重复的 `@JsonProperty("preflightPresent")`；字段上的同名注解保留。显式 JSON 字段名仍固定，getter/setter 行为未改。 |
| `backend/src/main/java/com/example/configmgr/ai/run/RedisFrameStore.java` | 6 | 两个 import hunk 统一 Spring `@NonNull`；其余 4 个 hunk 为 DEBUG 分支显式大括号。条件文本、日志内容、`AppendResult.skipped()`、归档失败返回、降级读及 replay gap 返回均未改变；帧序号、stream/cursor、key 和 TTL 未改。 |
| `backend/src/main/java/com/example/configmgr/ai/run/RedisFrameWakeBus.java` | 2 | 共 3 处 NeedBraces：无连接工厂 DEBUG 分支及 subscription/dispatch executor 关闭异常日志分支。容器启动、两个执行器逐项关闭及先后顺序未改。 |
| `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java` | 29 | 构造器及持久面注释当前化，删除重复、过时的“兼容口/旧行为”说明；其余为 NeedBraces。`finishTurn` 的 keepalive、drive ownership、cancel registration、beacon、trace 清理顺序不变；重试、终态、取消、transcript、pending 保护等条件和返回方向不变。 |
| `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java` | 41 | 删除无读取者的 `StringRedisTemplate` import、字段、构造器参数和赋值；唯一构造器现为 9 参。同步刷新自抢重载、可选字段注入及生产构造器相关注释；其余为 NeedBraces。续跑准入、工具重建、压缩、交棒、取消、租约/fence、会话门、身份与 locale 清理的条件和资源释放顺序未改。 |

### NeedBraces 核对

- 实际生产 diff 中新增带 `{` 的 `if/for/while/do` 控制头共 **95 处**，与任务口径一致。
- 逐 hunk 对照删除行与新增行，条件表达式、`return` / `throw` / `continue` 方向及被控制语句保持一致。
- `if/else` 拆分只增加块边界；未交换分支，未合并或提前返回，未新增降级、异常吞没或旁路。
- 本批没有借大括号整改重写租约、帧、取消、重试、终态或资源释放语义。

### `ResumeService` 死 Redis 删除核对

- 当前唯一生产构造器参数依次为：`RunStore`、`RunRegistry`、`MessageJsonCodec`、`ResilientChatService`、`SpToolCallingManager`、`ThreadPoolTaskExecutor`、`AiProperties`、`CancellationRegistry`、`ToolResultLimiter`，共 **9 参**。
- `ResumeService.java` 中已无 `StringRedisTemplate`、`this.redis` 或 `redis.` 读取者；删除的是死依赖，不是租约或其他现行 Redis 操作。
- 全 worktree Java 搜索共 **53 个 `new ResumeService` 构造点，分布于 48 个测试文件**；均包含在本批测试 diff 中，没有遗漏其他 Java 构造点。
- 未引入数据库访问、永久 Redis 数据、新 key 或新 TTL。

### `PendingToolCall` JSON 核对

- 字段 `preflightPresent` 上保留唯一 `@JsonProperty("preflightPresent")`。
- getter 上重复注解已删除，字段与 getter 不再重复声明同一显式属性。
- `setPreflight` 对 `preflightPresent` 的赋值及 `preflight` 的不可变副本逻辑未改。
- 新增测试同时检查序列化只出现一次、值为 `true`、字段/getter 恰好一处注解；不是放宽既有断言。

## 49 个测试文件适配核对

- 其中 **48 个文件、53 hunks** 仅删除 `ResumeService` 构造器第 7 个 Redis 实参；剩余参数顺序不变。
- 多构造点文件核对：
  - `FirstTurnDriveOwnershipTest`：2 处；
  - `ResumeContextRefreshTest`：2 处；
  - `ResumeServiceLeaseTest`：3 处；
  - `TerminalTranscriptRecoveryTest`：2 处；
  - 其余 44 个构造器适配文件各 1 处。
- 含 `null` 的构造点逐一核对，删除的是原 Redis 位置的 `null`，未错位删除 executor 或其他依赖。
- `PendingToolCallTest` 另增 16 行正向测试；除此之外没有新增产品行为分支或测试旁路。
- 测试 diff 中没有任何删除或修改既有 `assertThat` / `assertEquals` / `assertTrue` / `assertFalse` / `verify` 的 hunk；只有新测试的 3 条新增断言，**无断言降低**。
- 保留各测试原有 store、lease、cancellation、properties、limiter、身份和异步执行替身，未借构造器适配削弱续跑或租约覆盖面。

## 行为与规范边界

静态 diff 可确认本批未改动以下实现：

- 正常对话及首轮驱动路径；
- 续跑准入、恢复、重建、压缩与交棒语义；
- 租约获取、续租、释放、epoch/fence 与同槽脚本；
- 事件帧 append/read/replay、seq、stream/cursor 与 wake 发布订阅语义；
- Redis key、hash tag、TTL、续期和清理策略；
- AI 对话数据库边界及模型并发边界。

本批未新增依赖，未创建或派生 `ObjectMapper`，未引入场景特判、隐藏回退或第二套状态机。注释变更新增文本未再宣称保留旧签名、10 参构造器或死 Redis 兼容字段。

以上均为**静态审查结论**，不等同于运行时验证通过。

## 验证证据状态

| 项目 | 本次终审记录 |
| --- | --- |
| 4 个指定单方法 | 任务输入称已通过；因 `results/ai-B16-impl.md` 和指定 diff/证据文件缺失，**REPORTED_PASS / 本 K3 未独立核验**，不得写成 K3 PASS。 |
| 3 条 RED | **CURRENT_NON_PASS；BASELINE_UNCONFIRMED**。不得归类为 pre-existing，不得写成通过，也不得据此推断与本批无关。 |
| DeepSeek 最终结论 | 任务输入转述为 APPROVED；原报告缺失，**未独立核验**。 |
| K3 编译/测试/构建 | **NOT_RUN**（按本次任务要求）。 |
| 真实 Redis | **NOT_RUN**。 |
| Redis Cluster / 多实例 | **NOT_RUN**。 |
| 真实 HTTP / SSE | **NOT_RUN**。 |
| 静态代码审查 | 已完成当前实际工作树 6 个生产文件 82 hunks 与 49 个测试文件适配核对；未发现生产代码返修项。 |

## 复审条件

补齐并开放以下文件，且确认它们对应当前 worktree 同一内容：

1. `full-standards-audit/briefs/backend-ai/B16.md`；
2. `results/ai-B16-impl.md`；
3. `results/ai-B16-deepseek-review.md`；
4. `diff/ai-B16.diff`。

复审时应保留 3 条 RED 为“当前非通过、基线归属未确认”，并逐项核对 4 个指定单方法的真实输出。若文件内容与当前静态审查一致，且没有新增证据问题，代码部分无需重复返修。
