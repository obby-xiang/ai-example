# 后端业务 B15 — K3.1 Pro 独立终审

## 返修后最终裁决

**APPROVED（静态生产代码、测试断言与施工证据边界）。原唯一阻断的单行 Javadoc 已闭环，无剩余代码返修项。**

- `JobRepository.java:23-25` 现已使用 `/**`、正文、`*/` 分行的多行块，注释文字与保留的 `findTopByTaskIdAndJobTypeOrderByCreatedAtDescIdDesc` 签名均正确，符合开发规范 §3.3。
- 最终范围仍为 **5 files / 9 hunks / +86 / −3**（4 个生产文件 + 1 个测试文件）；相对首次 K3 审查，唯一 delta 是该注释由单行改为多行，其余实体、测试和死方法删除 hunk 未变。
- worktree 当前 `git diff` 与最终归档 `biz-B15.diff` 的 SHA-256 均为 `aff6b08399a0f577fac2aa2719f52088dc447784f450b4c065ae7b8b8d3907b6`，逐字节一致；worktree 状态仍只有预期 5 个修改文件。
- 首次审查接受的 Job 14 / JobItem 6 / ValidationIssue 8 个显式同名字段、条件 UPDATE、keyset、锁、空 IN、状态机、EAGER/CLOB 和级联不变量继续成立。
- 7 个单方法施工记录及 6 个现存直接 Surefire XML 的证据边界不变；本 K3 未重跑测试或编译。真实 H2/PG、多实例、真实并发、EAGER 容量及后续提交门禁仍为 **NOT_RUN**，EAGER 容量按 brief 交 B17。

以下为首次终审全文及当时的 `CHANGES_REQUIRED` 历史；当前状态以本顶部裁决为准。

---

## 首次终审记录（历史；单行 Javadoc 阻断现已闭合）

### 首次裁决

**CHANGES_REQUIRED。唯一代码返修项是 `JobRepository.java:23` 新增单行 Javadoc，违反生产代码注释硬规范；其余 JSON 字段、死方法删除及仓储行为不变量静态接受。**

DeepSeek 当时的 `APPROVED` 未识别该规范回退，本终审未直接沿用。返修只需把该注释恢复为 `/**`、正文、`*/` 三行以上的多行块，不需要改查询、实体、测试或其他生产逻辑；该返修现已完成并通过短复核。

## 1. 审查对象与材料

已读取：

- 主仓 `AGENTS.md`、`docs/delivery/development-standards.md`；
- `.superpowers/sdd/full-standards-audit/briefs/backend-business/B15-job-entities-repos.md`；
- `.superpowers/sdd/full-standards-audit/results/biz-B15-impl.md`；
- `.superpowers/sdd/full-standards-audit/results/biz-B15-deepseek-review.md`；
- `.superpowers/sdd/full-standards-audit/diff/biz-B15.diff` 和 `.stat`；
- worktree `<REPO_ROOT>/.worktrees/std-biz-b15` 的当前源码、测试及现存 Surefire XML。

只读核对结果：

- 分支 / HEAD：`standards/biz-b15` / `decce544a0fbb1738bf9aa69966f5c0a28df69d7`。
- 状态仅有预期 **4 个生产文件 + 1 个测试文件**，无其他变更混入。
- 共 **5 files / 9 hunks / +86 / −5**，与 stat 一致。
- 交付 `biz-B15.diff` 与 worktree 当前 `git diff` 的 SHA-256 均为 `81ba1a8403c2fe41e0fdcca55e0ea0ea0381d9ccb767e686dfb1b887fc021077`，逐字节一致。
- 本 K3 未修改源码或测试，未运行测试、编译、构建、格式化或服务，未派子 agent；仅做只读核对并写入本报告。

## 2. 必须返修：单行 Javadoc

`backend/src/main/java/com/example/configmgr/job/repo/JobRepository.java:23` 当前为：

```java
/** 最近一次该类作业（同刻创建时按 id 兜底）。 */
```

该 hunk 把原有多行 Javadoc 改成了单行形式。主仓 `AGENTS.md` 与 `docs/delivery/development-standards.md:84` 明确要求：Javadoc 必须使用多行块注释，`/**`、正文和 `*/` 分行，禁止 `/** 单行内容 */`。这是本批新引入的生产代码规范违规，不是既有代码遗留，也不属于测试代码豁免。

最小返修形状：

```java
/**
 * 最近一次该类作业（同刻创建时按 id 兜底）。
 */
```

删除旧的无 `IdDesc` 死方法及精简过时的“M1 收尾守卫”文字本身均可接受；问题仅在替换后的注释形态。

## 3. 逐 hunk 核对（9/9）

“接受”仅表示静态代码审查结论，不表示本 K3 已运行动态测试。

| # | 文件 / hunk | 独立判定 |
| ---: | --- | --- |
| 1 | `Job.java` 新增 `JsonProperty` import | 接受；复用既有 Jackson 注解，无新依赖。 |
| 2 | `Job.java` 14 个字段注解 | 接受；全部显式同名，EAGER/CLOB/cascade、字段类型和枚举未改。 |
| 3 | `JobItem.java` 新增 import | 接受。 |
| 4 | `JobItem.java` 6 个字段注解 | 接受；String 状态、默认值及唯一约束未改。 |
| 5 | `ValidationIssue.java` 新增 import | 接受。 |
| 6 | `ValidationIssue.java` 8 个字段注解 | 接受；severity 枚举持久化、列定义和长度未改。 |
| 7 | `JobRepository.java` 删除旧查询并精简注释 | **需返修**；死方法删除和保留 `...IdDesc` 均正确，但新增单行 Javadoc 违反 §3.3。 |
| 8 | `JobControllerTest.java` 新增两个实体 import | 接受；只服务新增契约测试。 |
| 9 | `JobControllerTest.java` 新增 JSON 契约方法 | 接受；使用唯一 `AiJsonUtils.OBJECT_MAPPER`，逐项检查 14/6/8 字段存在，不改既有产品断言。 |

## 4. JSON 字段与序列化契约

| 实体 | 显式字段 | 核对结果 |
| --- | --- | --- |
| `Job` | `id`、`taskId`、`jobType`、`status`、`progress`、`total`、`errorCount`、`warningCount`、`resultJson`、`items`、`createdAt`、`startedAt`、`finishedAt`、`cancelVersion` | **14/14**；注解值与原隐式 Jackson 名逐字一致。 |
| `JobItem` | `id`、`jobId`、`defCode`、`status`、`processed`、`total` | **6/6**；与前端 `JobItem` 契约一致。 |
| `ValidationIssue` | `id`、`jobId`、`defCode`、`rowKey`、`fieldCode`、`severity`、`message`、`rowIndex` | **8/8**；与 `JobProgress.vue` 消费字段一致。 |

三个实体仍只有 Lombok `@Getter/@Setter`，未新增派生 getter、`equals/hashCode` 或额外 JSON 属性。`Long/long` 的全局字符串表示继续由 `AiJsonUtils.OBJECT_MAPPER` 统一处理。本批没有修改 mapper、创建第二实例或引入 Bean。

新增测试锁的是序列化字段名存在性；由于显式名与旧隐式名相同，它在加注解前也可能通过，不能单独证明注解存在。14/6/8 个注解是否齐全由本次静态逐字段核对补足，施工报告未伪造 RED，边界真实。

## 5. 死 repo 删除与行为不变量

### 5.1 死方法删除

- 删除 `findTopByTaskIdAndJobTypeOrderByCreatedAtDesc(Long, JobType)` 后，全仓 `backend/src` 无该签名引用。
- 保留的 `findTopByTaskIdAndJobTypeOrderByCreatedAtDescIdDesc` 仍由 `JobService.java:417` 的 `latestPrecheck` 调用，同刻创建时继续以 id 倒序兜底。
- 删除的是无消费者重载，不是兼容委托或现行调用入口。

### 5.2 条件 UPDATE、keyset、锁和状态机

当前 diff 没有触及以下实现，静态确认保持原样：

- `JobRepository` 的 `writeResultJsonIfInFlight`、`updateProgressIfInFlight`、`markRunningIfPending`、`finishIfInFlight`、`finishInterruptedIfInFlight`、`updateStatusIfInFlight`：JPQL、WHERE 状态守卫、参数及 `clearAutomatically/flushAutomatically` 未变；相关 `cancelVersion + 1`、finishedAt 和进度列语义未变。
- `JobItemRepository` 的 `convergeOpenItems`、`finishIfJobStatusAllowed`、`updateProgressIfJobInFlightAndItemOpen`、`compensateFailureIfInFlight`：字符串状态字面量、开放状态集合及父作业 `EXISTS` 守卫未变。
- `findInFlightRefsAfter` 仍为 `id > :afterId ORDER BY id ASC` 的标量 keyset 投影，`Pageable` 继续限制批量；`StaleJobRecoveryRunner` 仍使用固定 `BATCH_SIZE = 50` 并推进 afterId。
- `findCancelStateById` 仍只投影 status/cancelVersion；`findByIdForUpdate` 仍为 `@Lock(PESSIMISTIC_WRITE)`。
- `JobStatus`/`JobType` 枚举和 `JobItem.status` 的 String 双轨未改；JobService、JobProgressService、Runner、JobTerminalWriter 均无本批 hunk，终态吸收、取消及开工状态机没有被改写。

这些结论是 **diff/调用链静态不变量核对**，不是数据库锁、回滚或并发实测。

### 5.3 空 `IN`、删除与级联

- `JobProgressService` 的 `IN_FLIGHT`、`ITEM_OPEN`、`COMPENSABLE_ITEM` 仍分别为非空 `List.of`；JobService、JobWatchdog、StaleJobRecoveryRunner、PrecheckJobRunner 的在途集合也保持非空常量。
- `TaskService.java:874-878` 仍在两个 `deleteByJobIdIn` 前执行 `if (!jobIds.isEmpty())`，空列表不会进入批量 `IN` 删除。
- `ValidationIssueRepository.deleteByJobId` 仍是派生删除，未 bulk 化；`deleteByJobIdIn` SQL 未改。
- `Job.items` 仍为 `EAGER + cascade=ALL + orphanRemoval=true`，`@JoinColumn`/`NO_CONSTRAINT` 和 `result_json` CLOB 均未改；任务删除顺序无本批变更。
- 后续新增调用方仍须自行保证 statuses/jobIds 非空，不能把现有调用方 guard 外推为仓储对任意空调用安全。

## 6. 7 个直接单方法证据

本 K3 未重跑。下表区分施工报告记录与现存可直接读取的 Surefire XML：

| # | 单方法 | 施工记录 | 现存 XML 独立核对 |
| ---: | --- | --- | --- |
| 1 | `JobControllerTest#jobEntityJsonFieldNamesStayExplicit` | PASS | `tests=1 errors=0 failures=0 skipped=0`，目标 testcase 存在。 |
| 2 | `JobMutexGuardTest#pendingSameTypeJobBlocksNewOne` | PASS | 1/0/0，目标 testcase 存在。 |
| 3 | `JobProgressHeartbeatTest#markRunningSnapshotAdvanceHeartbeatAndFinishClearsEntry` | PASS | 1/0/0，目标 testcase 存在。 |
| 4 | `JobWatchdogItemConvergenceTest#timeoutJudgementConvergesOpenItemsToFailed` | PASS | 1/0/0，目标 testcase 存在。 |
| 5 | `StaleJobRecoveryLogControlTest#emptyRecoveryScanHonorsDebugSwitchAndReturnsWithoutSideEffects` | PASS | 1/0/0，目标 testcase 存在。 |
| 6 | `TaskDeleteInFlightGuardTest#terminalJobDoesNotBlockDeleteAndCascades` | PASS | 参数化 3 例，`tests=3 errors=0 failures=0 skipped=0`。 |
| 7 | `TaskDeleteInFlightGuardTest#pendingJobBlocksDeleteWithoutCascade` | PASS | **无独立现存 XML**；当前同类 XML 只含 #6 的 3 例，不能写成 7/7 直接 XML 留档。 |

#7 的测试方法和断言确实存在，施工报告明确记录其逐单 PASS；本终审接受其为施工证据，但不把缺失的 XML 伪造成已复核产物。该留档缺口不是本次注释返修的新增代码阻断项。施工报告的 `test-compile` EXIT=0 同样属于施工证据，本 K3 未复跑。

## 7. EAGER 容量交接与 NOT_RUN

`Job.items` 的 EAGER 契约本批保持不变。`JobRepository.findByStatusIn` 仍会对看门狗命中的作业水合 EAGER items，而 keyset 与 cancel-state 投影只覆盖各自专用读取路径，不能据此宣称看门狗容量风险已经消失。

按 brief 和施工报告，`findByStatusIn` 的全量 EAGER 水合内存放大评估 **NOT_RUN**，明确交给 **B17**；本批不擅自把 EAGER 改 LAZY，也不把专用投影的静态存在当作容量验证通过。

以下均为 **NOT_RUN**，本裁决不外推：

- 真实 H2/PG 双库、实际条件 UPDATE SQL、空 `IN ()` 差异、锁等待、事务回滚和真实并发；
- 真实多实例互斥、取消、终态竞争、随机路由和级联删除；
- EAGER 水合容量、内存和性能评估；
- 全量/整类测试、package、IDEA Reformat/Inspect、standards ledger/CLI 和提交门禁；施工已有 `test-compile` 记录不替代这些后续门禁。

## 8. 放行条件

1. 仅将 `JobRepository.java:23` 的单行 Javadoc 改为合规多行块，保留当前文字及查询签名即可。
2. 刷新 `biz-B15.diff`、stat 和必要的施工说明；不得顺带改变条件 UPDATE、keyset、锁、空 IN、状态机或 JSON 名。
3. 对该注释 hunk 做短复核后即可重新裁决；提交前仍按主仓规范完成实际编译、IDEA Reformat、暂存区逐 hunk 审查及 append-only standards 记录。

**当前状态：CHANGES_REQUIRED。除上述单行 Javadoc 外，未发现需要改动本批生产行为或测试断言的其他问题。**
