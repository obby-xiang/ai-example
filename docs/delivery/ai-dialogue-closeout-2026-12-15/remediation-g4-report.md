# G4 施工报告：投影完整性、metadata 与压缩保护

- 施工者：`agent-385`
- 模型：`DeepSeek/deepseek-flash`
- 身份自证（施工开始前仅执行 AGENTS.md 指定一条命令）：
  `{"agentId":"agent-385","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-385","usageModel":"DeepSeek/deepseek-flash","usageTime":1797328064136}`
  与任务指定一致，身份核验通过。
- DS 质量返修身份自证（开工读取前仅执行指定命令）：
  `{"agentId":"agent-385","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-385","usageModel":"DeepSeek/deepseek-flash","usageTime":1797329480794}`。
- 施工仓库：`<repo>`（禁止提交/暂存/推送；未执行任何 Git 写操作）
- 施工依据：`remediation-g4-brief.md`、`remediation-context-final-plan.md`（G4/项4、5、6）、`remediation-context-final-k3-approval.md`（DESIGN_APPROVED）、`remediation-context-k3-review.md` 与 03 规格。
- 约束：生产代码仅修改授权的 3 个文件，全部使用内置 Read + Edit；未使用 `replace_all`、脚本/正则改源码、CU 或 IDEA `apply_patch`。

## 一、功能逻辑变化清单（G4 独立清单）

> **DS 独立审查 5 项质量返修（2026-12-15）功能逻辑声明：无新增或改变功能逻辑。**
> - `CompactionPlanner.validateTurnStructure` 仅做职责拆分（`collectMessageStructure`/`registerCall`/`registerResult`/`validateTurnPairings`），错误类型仍为返回字符串并由调用方抛既有异常，错误文案、校验顺序与正常结果逐项保持不变；
> - `ProjectionBuilder.build` 仅拆为前置段/turn/message/part 小方法，call/result/metadata/covered 行为不变；
> - `CompactionPlanner` 两处 `equalsIgnoreCase` 改为 `Strings.CI.equals`，固定字面量对 null/空白仍返回 false，大小写无关语义不变；同批三个生产文件未发现其他此类原生大小写比较；
> - `ModelCallPreparerTest` 仅在既有发布后 overflow 用例增加 `prepared.summaryResult()` 非空且 `isSameAs(published)` 的直接断言，不新增功能分支。

### 1. `ModelCallPreparer`：发布后重算 P'、溢出最小化与最终判定

| 变更点 | 变更前行为 | 变更后行为 | 理由 / 保持不变 |
| --- | --- | --- | --- |
| 发布后决策 | `renderAfterPublish` 只在 `request.overflow() && estimated > W-O` 时进入二级溢出；普通请求发布后即使 `P'>T` 也直接 `finalDecision` 并以 `PLANNED/AUTO` 返回。 | 发布后重新加载投影并计算最终预算决策；只要 `decision.P() > decision.T()`（无论初始 `overflow` 标志或是否仅超 T 未超 W-O）即进入 `overflowSecondPhase` 做规定的非 reasoning 最小化与最终判定；`P'<=T` 才按原 `PLANNED` 路径完成。 | 满足 03 §5 步骤 7、§8 与 brief“不得只看初始 overflow 或 W-O”；旧 `P'<=T` 正常路径与终态摘要发布顺序不变。 |
| 最终判定 | `finalDecision` 在发布后立即以 `P>W-O` / `B<=0` 抛 `CONTEXT_OVERFLOW`。 | 拆为 `evaluateFinalBudget`（保留 `B<=0`/threshold 配置错误到 `CONTEXT_OVERFLOW` 的映射）与 `enforceFinalLimits`（`B<=0` 或 `P>W-O` 拒绝）；溢出最小化后用同一完整预算重新评估。 | P'>W-O 且最小化后仍超限或 B<=0 明确拒绝；最小化后若回到窗口内则按完整 `P` 放行，不删除 reasoning/轮次。 |
| 二级溢出最小化范围 | `minimizeNonReasoning` 仅按 pending id 与旧 `latestClosed` 做粗粒度保留，最新完整闭合轮整体不动、不收缩其 tool_result；older 文本和 tool_result 一起替换；最小化输入不带 toolResultView。 | pending 轮及之后全部原样保护；最新完整闭合轮只把 `tool_result` 替换为占位，正文与其他非 reasoning 内容与 metadata/reasoning 原样保留；更早闭合轮（已覆盖轮除外）text/tool_result 替换占位；构造最小输入时重新生成 toolResultViews 以保留 artifact_ref 信封解析。 | 满足 brief“最新完整闭合轮非 reasoning 始终保护；只有二级溢出可收缩其 tool_result；不能覆盖正文或其他非 reasoning 内容；pending 轮及之后始终保护”。不删轮次、不删 reasoning。 |
| 发布后溢出结果 | 溢出二次最小化 `summaryResult` 恒为 null，不携带已发布摘要结果。 | `overflowSecondPhase` 接受 `publishedResult`：发布后走二级最小化时保留本次已发布 `SummaryResult`；真实请求前的 overflow（`finishWithoutSummary`）仍传 null。 | 如实保留已成功发布的摘要结果；不改变真实 overflow 既有返回语义。 |
| `finishWithoutSummary` | 仅真实 `request.overflow() && estimated > W-O` 进入二级溢出。 | 保持不变：普通 `P>T` + `NOT_WORTH` 不因预算超阈值擅自最小化（新增回归测试锁定）。 | 严格限制触发点为规格规定的发布后重算与真实溢出路径。 |

### 2. `ProjectionBuilder`：结构化完整性、pending 边界与 metadata 原样透传

| 变更点 | 变更前行为 | 变更后行为 | 理由 / 保持不变 |
| --- | --- | --- | --- |
| 完整性校验 | 只按 turn 内集合做部分 call/result 校验；无结果 call 被静默过滤；不校验相邻配对、跨轮配对或 reasoning part；非 canonical reasoning part 被拼接进 metadata。 | 构建前调用 `CompactionPlanner.findIntegrityViolation(input)`：任何 `reasoning` part 失败关闭；闭合历史 call/result 必须双向且相邻（同一 partId、toolCallId 一致、assistant/tool 角色与消息结构合法、call 为消息最后 part、result 消息仅单 part）；缺失 call/result、孤儿 result、交错、跨轮配对一律抛 `AiStateUnavailableException`。pending 轮允许未配对原始 call（不进入 messages），但仍拒绝孤儿 result/错配/非相邻配对。 | 满足 03 §2/§5 步骤 3/§9、brief“普通投影闭合异常 fail-closed，不得过滤 call 或保留孤儿 result，退出非 canonical reasoning-part 输入”。 |
| 最新/pending 保护边界 | `protectedFrom` 只取 `pendingTurnIds` 且与 latest 取 min；pendingCard 的 turnId 不参与边界。 | 使用 `CompactionPlanner.protectedTurnBoundary`（同时考虑 `pendingTurnIds`、`pendingCards.turnId`、最新完整闭合轮）；保护边界内 turn 的 tool result 使用完整文本且不会被摘要占位替换；被摘要覆盖的非保护 turn 才渲染占位/引用。 | 最新完整闭合轮与 pending 轮及之后始终保护；普通投影正文/工具结果展示规则保持不变。 |
| metadata | 显式 reasoning part 累积后调用 `metadataWithReasoning`：字符串 `reasoningContent` 被拼接、非字符串被替换成字符串、part payload 被拼入 metadata。 | 删除 `appendReasoningPart`/`metadataWithReasoning` 与显式 reasoning part 兼容路径；`ProjectionBuilder` 到 `ProjectionMessage` 再到 `ProjectionMessages` 对 assistant metadata 原样透传（键、JSON 标量/容器值类型、嵌套数组与值均不变），不合并/不拼接/不覆盖/不字符串化。 | 满足 03 §9/R26 与 brief 第 6 项；多 tool_call 由 canonical 消息各自保留 metadata，仅首条 assistant 带完整 metadata，不复制不重复。 |
| 工具调用/结果渲染 | 任何未配对 call 自动过滤；result 单独渲染。 | 由严格完整性校验通过后才渲染；pending 未配对原始 call 跳过，配对的 call/result 仍按原顺序渲染；`artifact_ref` 信封/占位与 tool_result 预览规则不变。 | 不静默改写闭合历史；保持 artifact/工具结果投影语义。 |

### 3. `CompactionPlanner`：步骤 1 保护、压缩 dry-run 完整性与摘要边界

| 变更点 | 变更前行为 | 变更后行为 | 理由 / 保持不变 |
| --- | --- | --- | --- |
| 步骤 1 大结果裁剪 | `shrinkToolResults` 对所有未被摘要覆盖的 tool result 超限缩减，包括最新完整闭合轮和 pending 轮。 | 先计算保护边界；跳过被覆盖轮、最新完整闭合轮、pending 轮及之后轮的 view 与 turn part；仅收缩更早闭合轮的大 tool result。 | 满足 03 §5 步骤 1/2 与 brief 保护要求；步骤 1 低损裁剪、有界 preview、summaryText 复用规则不变。 |
| dry-run 完整性 | `hasValidPairing` 只比较每轮 call/result partId 集合；不校验 reasoning、相邻配对、跨轮配对或 pending 边界。 | `dryRun` 在步骤 1 后执行 `findIntegrityViolation`，并比较步骤 1 前后所有 message 的 `reasoningContent` 有序快照（逐字/顺序/未截断，存在性与值类型一致）；失败返回 `emptyDryRun(... REASON_INTEGRITY_FAILED)`（无 plan/no-op，不调用模型、不发摘要）。 | 压缩异常时收窄/不压；不静默过滤后冒充完整。 |
| 摘要候选 | `dryRun` 在 `overflow=true` 时把 `latestClosed` 也纳入候选过滤（`overflow || seq < latestClosed`）。 | 无论是否 `overflow` 始终排除最新完整闭合轮（`turnSeq < latestClosed`）；pending 边界前的闭合轮才可选；保留量 `R` 算法不变。 | 最新完整闭合轮在 overflow 摘要候选中也受保护；仅二级溢出可收缩其 tool_result。 |
| 摘要 delta / 业务前缀 | delta 循环 covered turns 的所有非 reasoning parts；未显式按 pending 边界过滤。 | delta 只取非 pending 边界的覆盖轮、跳过 reasoning part；pending 仅以 `[pending] id|type|status` 进入业务前缀，不包含 pending 原始卡、turnId、未配对 call 或参数正文。 | 满足摘要输入排除 reasoning/pending 原始卡要求；合法 delta/prefix 格式保持不变。 |
| 共享完整性接口 | 无共享校验。 | 新增 public `pendingTurnBoundary`、`protectedTurnBoundary`、`findIntegrityViolation`，供 ProjectionBuilder、ModelCallPreparer 与压缩 dry-run 共用同一结构校验口径。 | 避免投影/压缩两套判定分叉；纯静态、无 I/O。 |

## 二、RED / GREEN 与测试证据

### 独立构建与目标目录

- 独立 target：`<g4-target>`（未写仓库 `backend/target`）；日志目录：`<g4-logs>/`。
- 独立 Maven：复制 `backend/pom.xml` 至 `g4/pom.xml`，将 `<directory>` 指向 `<g4-target>`，source/test/resources 指向仓内绝对路径，workingDirectory 指向 `backend`，`testIncludes` 覆盖 G4 直接测试与所需测试桩。
- 真实 Redis 未用于本组纯测试（测试全部使用 JVM 内桩/内存事实），未连接 6379。

### RED（旧生产代码，新增/更新测试编译通过后运行）

- 新增/修改测试：`CompactionPlannerG4Test`（新建）、`ModelCallPreparerTest`、`ProjectionBuilderTest`、`IdentityTrackARegressionTest`。
- 命令（旧生产代码 + 新测试）：
  ```bash
  cd <repo>/backend
  DEPS="$(cat <g4-target>/deps.txt)"
  CP="$(cat <g4-target>/test-cp.txt)"
  javac -encoding UTF-8 -parameters -cp "$CP" -sourcepath src/test/java \
    -d <g4-target>/test-classes \
    src/test/java/com/example/configmgr/ai/context/CompactionPlannerG4Test.java \
    src/test/java/com/example/configmgr/ai/projection/ProjectionBuilderTest.java \
    src/test/java/com/example/configmgr/ai/context/ModelCallPreparerTest.java
  java -Dai.test.redis.port=6391 -cp "$CP" RunTests \
    com.example.configmgr.ai.context.CompactionPlannerG4Test \
    com.example.configmgr.ai.context.ModelCallPreparerTest \
    com.example.configmgr.ai.projection.ProjectionBuilderTest \
    com.example.configmgr.ai.projection.ProjectionBuilderArtifactRefTest
  ```
- RED 日志：`<g4-logs>/red-g4.log`
- RED 结果：**41 tests found / 31 successful / 10 failed**，失败点覆盖：
  - `CompactionPlannerG4Test`：步骤 1 未保护最新/pending 轮、非 canonical reasoning part 未判完整性、交错 tool 配对未判失败；
  - `ProjectionBuilderTest`：闭合历史未配对 call 被静默过滤、交错配对被接受、非 canonical reasoning part 被拼接（metadata 测试断言初版因 Spring AI 自动 `messageType` 键已修正为按原键值包含性断言）；
  - `ModelCallPreparerTest`：发布后 `P'>T` 未触发最小化、二级溢出未收缩最新闭合轮 tool_result（原 `step1Shrink` 夹具旧形态不满足 canonical 配对/保护语义，已按新规格更新为 canonical 工具对 + 最新普通轮）。

### 方法长度 / 圈复杂度自查（本次质量返修触及方法）

| 文件 | 方法 | 行数 | 圈复杂度估计 | 结论 |
| --- | --- | --- | --- | --- |
| `CompactionPlanner.java` | `validateTurnStructure` | 12（583–594） | 4 | ≤50 / ≤20 |
| `CompactionPlanner.java` | `collectMessageStructure` | 35（596–630） | 约 11 | ≤50 / ≤20 |
| `CompactionPlanner.java` | `registerCall` | 19（632–650） | 6 | ≤50 / ≤20 |
| `CompactionPlanner.java` | `registerResult` | 19（652–670） | 6 | ≤50 / ≤20 |
| `CompactionPlanner.java` | `validateTurnPairings` | 27（673–699） | 约 8 | ≤50 / ≤20 |
| `ProjectionBuilder.java` | `build` | 16（45–60） | 4 | ≤50 / ≤20 |
| `ProjectionBuilder.java` | `appendLeadingSections` | 13（62–74） | 5 | ≤50 / ≤20 |
| `ProjectionBuilder.java` | `sortedTurns` | 5（76–80） | 1 | ≤50 / ≤20 |
| `ProjectionBuilder.java` | `appendTurn` | 11（82–92） | 3 | ≤50 / ≤20 |
| `ProjectionBuilder.java` | `appendMessage` | 13（94–106） | 3 | ≤50 / ≤20 |
| `ProjectionBuilder.java` | `appendPart` | 30（108–137） | 约 8 | ≤50 / ≤20 |

### GREEN（最终生产代码；g4-final 独立 target）

- 独立 target：`<g4-final-target>`（未写/未共享 `backend/target`）；日志目录：`<g4-final-logs>/`。

1. **Maven 独立 target 直接测试（最终）**
   - 日志：`<g4-final-logs>/green-maven-g4-final2.log`
   - 命令：`mvn -o -q -s backend/maven-settings.xml -Dtest=CompactionPlannerG4Test,ModelCallPreparerTest,ProjectionBuilderTest,ProjectionBuilderArtifactRefTest test`
   - 结果：`MVN_RC=0`；Surefire 报告 **42 tests / 0 errors / 0 failures**（新增 SummaryResult 断言后测试数不变）：
     - `CompactionPlannerG4Test`: 6/6
     - `ModelCallPreparerTest`: 17/17
     - `ProjectionBuilderTest`: 15/15
     - `ProjectionBuilderArtifactRefTest`: 4/4

2. **相关回归测试（JUnit Platform Runner，g4-final 独立 target 类目录）**
   - 直接 42 项日志：`<g4-final-logs>/green-direct-42-final.log` — **42/42 successful**。
   - 相关 298 项日志：`<g4-final-logs>/green-related-298-final.log`
   - 范围：全部 context/projection 测试 + 直接依赖投影/准备链的 `B7RuntimePrepareWiringTest`、`ResilientChatServiceProjectionWiringTest`、`ResilientChatServiceArtifactProjectionTest`、`ResilientChatServiceMaxTokensWireTest`、`ResilientChatServiceFormHandoffTest`、`IdentityTrackARegressionTest`、`MultiCardParkResumeTest`、`RecoveryCoordinatorExecuteTest`、`RecoveryCoordinatorRepairCTest`、`B7ContextEndpointTest`、`ConversationFactStoreTest`、`AiControllerSessionPurgedTest`、`SpToolCallingManagerHistoryTest`。
   - 结果：**298 tests found / 298 successful / 0 failed**（`RELATED_RC=0`）。

3. **新增/扩展测试覆盖矩阵对应关系**
   - `ModelCallPreparerTest#postPublishPromptAboveThresholdEntersOverflowMinimizationEvenWithoutInitialOverflow`：常规摘要发布后 `P'>T` 即使初始非 overflow 也进入二级最小化（reason `OVERFLOW_MINIMIZED`、最新轮保留、older 占位、reasoning 全保留；直接断言 `prepared.summaryResult()` 非空且 `isSameAs` 本次发布结果）。
   - `ModelCallPreparerTest#secondaryOverflowShrinksOnlyLatestClosedToolResultAndKeepsTextReasoningAndPending`：二级溢出只收缩最新完整闭合轮 tool_result，正文/其他非 reasoning 与 pending 轮及 reasoning 保留。
   - `ModelCallPreparerTest#prepareModelCallCompactsWithLeaseCoveringSummaryAndPublishThenReleases`（既有，`P'<=T` 直接完成）、`#rejectsPostPublishPromptOverWindowWhenEstimatedFitsWindow`（`P'>W-O` 最终拒绝，已调整 delta 使最小化后仍超窗）、`#rejectsPostPublishNonPositiveBudgetEvenWhenEstimatedFitsWindow`（B<=0 拒绝）、`#notWorthNormalPromptAboveThresholdDoesNotMinimizeWithoutRealOverflow`（普通 `P>T + NOT_WORTH` 不擅自最小化）。
   - `CompactionPlannerG4Test`：步骤 1 保护最新闭合轮/pending 轮；非 canonical reasoning part；交错/缺失/跨轮配对；摘要 delta 排除 reasoning/pending 原始卡；overflow 候选排除最新闭合轮。
   - `ProjectionBuilderTest`：闭合缺 call/孤儿 result/交错/跨轮配对 fail-closed；非 canonical reasoning part fail-closed；metadata 全类型/非字符串 `reasoningContent`/嵌套数组原样往返；多 tool_call metadata 不复制重复；pending 原始 call 不进入 messages、只保留 `[pending] id|type|status` 业务文本。
   - `ProjectionBuilderArtifactRefTest` 4 项保持通过。

## 三、修改文件清单

### 生产代码（仅授权的 3 个文件）
- `backend/src/main/java/com/example/configmgr/ai/context/ModelCallPreparer.java`
- `backend/src/main/java/com/example/configmgr/ai/context/CompactionPlanner.java`
- `backend/src/main/java/com/example/configmgr/ai/projection/ProjectionBuilder.java`

### 直接测试与 hunk 归属披露（相对 HEAD）

- 新增：`backend/src/test/java/com/example/configmgr/ai/context/CompactionPlannerG4Test.java`（全部为 G4 hunk）
- 修改：`backend/src/test/java/com/example/configmgr/ai/projection/ProjectionBuilderTest.java`（相对 HEAD 全部为 G4 hunk：imports、pending 夹具 turnId、新增完整性/metadata/pending 测试）
- 修改：`backend/src/test/java/com/example/configmgr/ai/context/ModelCallPreparerTest.java`（相对 HEAD **同时包含其他批次 hunk**：`snapshot()` 与 `snapshot(List<TurnFact>)` 中 `ConversationSnapshot` 构造器新增的 degraded `false` 参数；这些不属于 G4，G4 pure 包已排除。G4 自身 hunk 为 imports、`toolTurn` helper、`notWorth...` 测试、`largeDelta 60k→100k`、`step1Shrink` canonical 夹具、新增发布后/二级溢出测试，以及本次新增的 `summaryResult()` 直接断言）
- 修改：`backend/src/test/java/com/example/configmgr/ai/run/IdentityTrackARegressionTest.java`（相对 HEAD **同时包含其他批次 hunk**：两处 `ConversationSnapshot` 构造器 degraded `false` 参数、两处 `ConversationTerminalKernel.tryCommit` 的 `runLeaseOwner` 参数签名；这些不属于 G4，G4 pure 包已排除。G4 自身 hunk 仅 `projectionDoesNotTreatToolCallIdMetadataAsMeaningfulAssistantContent` 处 `ProjectionInput` 显式 `pendingTurnIds` 夹具）

### 审查包产物

- `<repo>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/review-packages/pure-g4.diff`
- 同目录 `pure-g4.stat`
- pure 包仅含 G4 自身 hunk（3 个生产文件、`CompactionPlannerG4Test` 新增文件、`ProjectionBuilderTest` 全量、`ModelCallPreparerTest`/`IdentityTrackARegressionTest` 的 G4-only hunk），已排除上述其他批次 hunk。

### 构建辅助（仓外，不提交）
- `<g4-final-target>/pom.xml`、`classes/`、`test-classes/`、`deps.txt`、`test-cp.txt`、`puretmp/`；日志 `<g4-final-logs>/`

## 四、NOT_RUN（未执行边界）

- 完整仓库全量测试套件：**NOT_RUN**（执行了 42 项 Maven 直接测试、42 项 direct runner 与 298 项相关回归；新增 `summaryResult` 断言后测试数仍为 42/298，未减少）
- 真实模型调用、真实 Redis / Cluster、多实例/滚动部署/E2E/前端回归：**NOT_RUN**（本组为纯投影/压缩规划逻辑，未要求真实外部依赖）
- `perf/production` 性能场景脚本：**NOT_RUN**
- `IdentityTrackARegressionTest`/`ModelCallPreparerTest` 中其他批次 hunk 的修改与验证：**不在本批范围，NOT_RUN**
- 未提交、未暂存、未推送；未执行任何 Git 写操作。

## 五、提交与推送后登记

- 本报告随 G4 pure 包提交冻结；提交 hash、推送后真实回归结果与新的 NOT_RUN 由主控登记到接续文档，不在提交后再次修改本文件以避免额外文档提交。
