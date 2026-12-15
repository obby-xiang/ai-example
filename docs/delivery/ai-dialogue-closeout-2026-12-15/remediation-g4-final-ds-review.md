# G4 五项质量返修独立 DeepSeek scoped 复审

- 审查者：`agent-405` / `DeepSeek/deepseek-flash`。
- 身份：`{"agentId":"agent-405","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-405","usageModel":"DeepSeek/deepseek-flash","usageTime":1797329851279}`。
- 基准：`446df0a388b1c96ea311278ddd7a9eaf47890336`。
- 完整原始输出：`<session-output-log>`。
- 方式：只读 pure diff、当前源码、报告和日志；未修改或运行动态验证。

## Verdict

- SPEC：**APPROVED**
- QUALITY：**APPROVED**
- FINAL：**APPROVED**

五项阻断全部闭合，无新增阻断。

1. `CompactionPlanner.validateTurnStructure` 12 行；`collectMessageStructure` 35、`registerCall` 19、`registerResult` 20、`validateTurnPairings` 27，复杂度均低于 20。角色、part 位置、model id、重复、配对、邻接和闭合历史的校验顺序与错误语义保持。报告中 registerResult 写 19 行是非阻断计数偏差，实际 20 行，仍合规。
2. `ProjectionBuilder.build` 16 行，辅助方法均不超过 30 行；完整性校验、turn/message/part 顺序、covered/protected、call/result、metadata 原样透传行为保持。
3. 两处角色比较已改 `Strings.CI.equals`，null/空白和大小写语义保持；本批三个生产文件无 equalsIgnoreCase 残留。
4. `pure-g4.diff/.stat` 为 7 文件、900 insertions / 283 deletions。生产 3 文件与工作树相对 HEAD 的 G4 diff 一致；共享测试仅保留 G4 hunk，不含 degraded、runLeaseOwner、D21、SCAN、Track B 等其他批次。
5. `ModelCallPreparerTest` 已直接断言 `prepared.summaryResult()` 非空且 `isSameAs(published)`。

## 证据

- `<g4-final-logs>/green-maven-g4-final2.log` 及对应 Surefire：42/42（6+17+15+4）。
- `green-direct-42-final.log`：42/42。
- `green-related-298-final.log`：298/298。
- 全量、真实模型、Redis/Cluster、多实例、滚动、E2E、前端、perf 以及其他批次 hunk 验证均 NOT_RUN，不得外推。
