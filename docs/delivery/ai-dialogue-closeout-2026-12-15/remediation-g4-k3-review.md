# G4 最终 pure 包独立 K3.1 Pro 终审

- 审查者：`agent-1847`，未参与 G4 方案、施工或此前审查。
- 模型：`kimi-code/k3.1-pro`。
- 实际仓库与目标 worktree：`<repo>`。
- 基准：`446df0a388b1c96ea311278ddd7a9eaf47890336`；只读 `git log` 已确认当前 `HEAD` 与该基准一致。
- 审查对象：同目录 `review-packages/pure-g4.diff`、`pure-g4.stat`，以及当前工作树中对应实现和指定证据。
- 方式：**只读静态审查**并读取既有日志；未修改生产代码或测试，未运行测试、构建或服务，未执行 Git 写操作，未派发子智能体。仅写入本审查报告。

## 一、身份自证

项目读取前仅执行任务指定的一条身份命令，输出为：

```json
{"agentId":"agent-1847","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1847","usageModel":"kimi-code/k3.1-pro","usageTime":1797329958536}
```

`agentId` 与 `usageAgentId` 均为 `agent-1847`，`modelAlias` 与 `usageModel` 均为 `kimi-code/k3.1-pro`，`usageTime` 接近本次审查时间，身份核验通过。

## 二、Verdict

- SPEC：**APPROVED**
- QUALITY：**APPROVED**
- FINAL：**APPROVED**

未发现 G4 阻断项。功能逻辑变化清单与 pure 包实现一致，7 文件边界和共享测试 hunk 归属正确，公共 API、错误语义、方法规模及既有 42/42、298/298 证据均满足本轮终审要求。本结论不扩展到 G5，也不把既有定向测试外推为真实外部环境或全量验收。

## 三、pure 包与 hunk 归属

`pure-g4.stat` 为 **7 files changed, 900 insertions(+), 283 deletions(-)**；`pure-g4.diff` 的文件头恰好为以下 7 个文件：

| 文件 | pure 包归属核对 |
| --- | --- |
| `backend/src/main/java/com/example/configmgr/ai/context/CompactionPlanner.java` | G4 步骤 1 保护、完整性校验、候选与摘要边界；与工作树相对 HEAD 的 266+/51- 一致 |
| `backend/src/main/java/com/example/configmgr/ai/context/ModelCallPreparer.java` | G4 发布后 P'、二级溢出和保护逻辑；与工作树的 83+/36- 一致 |
| `backend/src/main/java/com/example/configmgr/ai/projection/ProjectionBuilder.java` | G4 普通投影失败关闭、pending 保护与 metadata 透传；与工作树的 88+/185- 一致 |
| `backend/src/test/java/com/example/configmgr/ai/projection/ProjectionBuilderTest.java` | 全部为 G4：pending 夹具、完整性、metadata 与 pending 原始 call 测试 |
| `backend/src/test/java/com/example/configmgr/ai/context/CompactionPlannerG4Test.java` | G4 新增测试文件，175 行全部属于本批 |
| `backend/src/test/java/com/example/configmgr/ai/context/ModelCallPreparerTest.java` | pure 包仅含 G4 的 97+/9-；工作树另有两处 degraded `false` 构造参数（2+/2-），已排除 |
| `backend/src/test/java/com/example/configmgr/ai/run/IdentityTrackARegressionTest.java` | pure 包仅含 pendingTurnIds 夹具的 2+/1-；工作树另有两处 degraded 与两处 `runLeaseOwner` 签名迁移，已排除 |

对两份共享测试执行了相对 HEAD 的完整只读 diff 核对。`ModelCallPreparerTest` 的非 G4 hunk 仅是 `snapshot()` 与 `snapshot(List<TurnFact>)` 的 degraded 构造参数；`IdentityTrackARegressionTest` 的非 G4 hunk 仅是两处 degraded 构造参数及两处 `ConversationTerminalKernel.tryCommit` 的 `runLeaseOwner` 参数。pure 包未包含这些内容，也未发现 D21、SCAN、Track B 或其他批次 hunk。

## 四、SPEC 独立核对

### 1. 发布后 P' 与最终预算判定

- `ModelCallPreparer.java:236-254` 在摘要发布成功后重读快照、pending、业务现场和工具快照，重新构造投影并计算 `observed`；`observed.P() > observed.T()` 即进入二级溢出，不再依赖初始 `request.overflow()` 或必须先超过 `W-O`。
- `ModelCallPreparer.java:256-284` 将预算评估与最终限制分开；`B<=0`、配置阈值错误和最终 `P>W-O` 均失败关闭。
- `ModelCallPreparer.java:286-299` 的 `finishWithoutSummary` 仍只在真实 overflow 且估算超窗时进入二级溢出；普通 `P>T + NOT_WORTH` 不会擅自最小化。
- `ModelCallPreparer.java:301-320` 在最小化后使用同一完整预算重新评估并执行最终限制，同时保留本次 `publishedResult`。

### 2. 最新完整闭合轮与 pending 保护

- `CompactionPlanner.java:189-249` 的步骤 1 通过统一保护边界跳过最新完整闭合轮、pending 轮及之后轮次，只收缩更早且未被摘要覆盖的 tool result。
- `CompactionPlanner.java:531-564` 同时合并显式 `pendingTurnIds` 与 `PendingCard.turnId`，以最早 pending 为硬边界，并保护其前最新完整闭合轮。
- `ModelCallPreparer.java:323-362` 的二级溢出对 pending 及之后整轮原样保留；最新完整闭合轮仅替换 `tool_result` payload，正文、tool_call、其他 part 和 metadata 均保留。
- `CompactionPlanner.java:378-398` 的摘要候选始终排除最新完整闭合轮；不再因 `overflow=true` 把它纳入候选。

### 3. 结构完整性与失败语义

- `CompactionPlanner.java:571-699` 对每轮执行统一校验：拒绝非 canonical reasoning part；闭合历史 call/result 必须双向、同 partId、同 model toolCallId 且消息相邻；校验 assistant/tool 角色、call 位于消息末 part、result 独立单 part 消息，并拒绝重复、孤儿、交错和跨轮配对。
- pending 轮只允许未配对原始 call 这一明确例外；孤儿 result、错配和非相邻配对仍被拒绝。
- `ProjectionBuilder.java:45-60` 在普通投影渲染前调用同一完整性校验，违规抛 `AiStateUnavailableException`，不再静默过滤闭合 call 或保留孤儿 result。
- `CompactionPlanner.java:367-399` 在 dry-run 中执行结构校验，并比较步骤 1 前后的 canonical `reasoningContent` 有序快照；异常返回 `INTEGRITY_FAILED` 且无 plan，不调用摘要模型、不发布摘要。
- `ProjectionBuilder.java:108-137` 仅跳过 pending 未配对原始 call；通过完整性校验的配对 call/result 保持顺序渲染。

### 4. metadata 与摘要边界

- `ProjectionBuilder.java:177-180`、`:220-229` 直接传递消息级 metadata；旧的 reasoning part 拼接、类型覆盖和第二表示路径已删除。
- `ProjectionMessage.java:13-19` 只做消息 Map 的浅层只读包装，嵌套值不被字符串化或重建；`ProjectionMessages.java:21-49` 经既有 `AssistantMessage.builder().properties(...)` 恢复，Spring AI 自动加入的 `messageType` 不破坏原字段。
- 多 tool_call 事实各自保留其 canonical metadata；首条 assistant 的完整 metadata 不复制到后续 assistant。
- `CompactionPlanner.java:499-529` 的摘要 delta 跳过 reasoning part 和 pending 边界内轮次；pending 仅以 `[pending] id|type|status` 进入业务前缀，不含原始卡参数、turnId 或未配对 call。

上述逐项与 `remediation-g4-report.md` 的“功能逻辑变化清单”一致，未发现漏报的行为分支或异常出口变化。

## 五、QUALITY 独立核对

### 1. 方法规模与复杂度

按项目规范人工静态计数（计入方法头，不计空行与注释；决策点含循环、条件、捕获和短路组合），本批触及方法均不超过 50 行、圈复杂度不超过 20。主要高复杂度或拆分点如下：

| 方法 | 当前位置 | 静态结果 |
| --- | --- | --- |
| `CompactionPlanner.shrinkToolResults` | `CompactionPlanner.java:189-230` | 42 个物理行，复杂度低于 20 |
| `CompactionPlanner.dryRun` | `CompactionPlanner.java:367-399` | 33 个物理行，复杂度低于 20 |
| `CompactionPlanner.collectMessageStructure` | `CompactionPlanner.java:596-630` | 35 个物理行，复杂度约 11 |
| `CompactionPlanner.registerCall` | `CompactionPlanner.java:632-650` | 19 个物理行，复杂度约 6 |
| `CompactionPlanner.registerResult` | `CompactionPlanner.java:652-671` | 20 个物理行，复杂度约 6 |
| `CompactionPlanner.validateTurnPairings` | `CompactionPlanner.java:673-699` | 27 个物理行，复杂度约 8 |
| `ModelCallPreparer.renderAfterPublish` | `ModelCallPreparer.java:236-254` | 19 个物理行，复杂度低于 20 |
| `ModelCallPreparer.minimizeNonReasoning` | `ModelCallPreparer.java:323-344` | 22 个物理行，复杂度低于 20 |
| `ProjectionBuilder.build` | `ProjectionBuilder.java:45-60` | 16 个物理行，复杂度约 4 |
| `ProjectionBuilder.appendPart` | `ProjectionBuilder.java:108-137` | 30 个物理行，复杂度约 8 |

其余新增辅助方法均更短且决策点更少。两处角色比较已使用 `Strings.CI.equals`，本批三个生产文件无 `equalsIgnoreCase` 残留。未运行 Checkstyle/PMD，以上仅为人工静态门禁核对。

### 2. 公共 API 与错误语义

- `ModelCallPreparer.PrepareRequest`、`PreparedModelCall`、`ProjectionBuilder.build` 及既有 `CompactionPlanner` 公共调用签名未发生破坏性变化。
- 新增 `pendingTurnBoundary`、`protectedTurnBoundary`、`findIntegrityViolation` 为共享纯静态入口；跨包复用需要该可见性，未引入 Store、I/O、第二事实源或新依赖。
- 普通投影结构错误统一为 `AiStateUnavailableException`；dry-run 为无 plan 的 `INTEGRITY_FAILED`；最终预算拒绝继续映射 `StreamViolationException/CONTEXT_OVERFLOW`。
- 摘要发布后二级溢出保留同一个 `SummaryResult`；测试源码在 `ModelCallPreparerTest.java` 的 `postPublishPromptAboveThresholdEntersOverflowMinimizationEvenWithoutInitialOverflow` 中直接断言非空且 `isSameAs(published)`。

## 六、既有测试证据核对

本轮未重跑测试，以下均为对指定既有证据的读取核对：

1. RED：`<g4-logs>/red-g4.log` 为 **41 found / 31 successful / 10 failed**，失败覆盖本批新增规格负例。
2. Maven 最终直接测试：`<g4-final-target>/surefire-reports/` 四份 XML/TXT 均为 0 failures、0 errors、0 skipped，合计 **42/42**：
   - `CompactionPlannerG4Test`：6/6；
   - `ModelCallPreparerTest`：17/17；
   - `ProjectionBuilderTest`：15/15；
   - `ProjectionBuilderArtifactRefTest`：4/4。
3. `ModelCallPreparerTest` 的最终 Surefire XML 明确包含 `postPublishPromptAboveThresholdEntersOverflowMinimizationEvenWithoutInitialOverflow`，与保留 `SummaryResult` 的最终断言同批执行。
4. Direct runner：`<g4-final-logs>/green-direct-42-final.log:30-35` 为 **42 found / 42 successful / 0 failed / 0 skipped**。
5. 相关回归：`<g4-final-logs>/green-related-298-final.log:3585-3597` 为 **28 containers successful、298 found / 298 successful / 0 failed / 0 skipped**。
6. 相关日志中的 WARN 与堆栈对应超时、存储故障、租约丢失等故障注入用例；最终容器与测试计数均成功，未发现被隐藏的最终失败。

这些证据证明报告列明的最终定向范围，不证明完整仓库、真实模型或真实部署拓扑已经验收。

## 七、NOT_RUN 边界

- 本轮所有测试、编译、Checkstyle/PMD：**NOT_RUN**（仅读取既有结果并做静态审查）。
- 完整仓库全量测试：**NOT_RUN**。
- 真实模型、真实 Redis、真实 Redis Cluster：**NOT_RUN**。
- 多实例、受控滚动、E2E、前端与 perf/production 场景：**NOT_RUN**。
- 共享测试中其他批次 hunk 的独立验证：不属于 G4，本轮 **NOT_RUN**。

## 八、最终批准

G4 最终 pure 包在批准规格、代码质量、文件/hunk 归属和指定证据范围内无阻断项，允许进入后续既定提交门禁；提交仍须只使用该 pure 包并遵守项目规范记录、格式化、编译和暂存区复核要求。

**FINAL APPROVED**
