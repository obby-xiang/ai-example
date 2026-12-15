# G4 独立 DeepSeek 施工审查

- 审查者：`agent-405` / `DeepSeek/deepseek-flash`，未参与施工。
- 身份自证：`{"agentId":"agent-405","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-405","usageModel":"DeepSeek/deepseek-flash","usageTime":1797329234435}`。
- 基准：`446df0a388b1c96ea311278ddd7a9eaf47890336`。
- 完整原始输出：`<session-output-log>`。
- 方式：只读当前 diff、报告、直接测试与既有日志；未修改、未运行测试、未执行 Git 写。

## Verdict

- SPEC：**APPROVED**
- QUALITY：**CHANGES_REQUIRED**
- FINAL：**CHANGES_REQUIRED**

G4 功能逻辑符合批准方案，未发现 SPEC 行为缺陷；以下规范与证据问题必须闭合。

## 必须返修

1. `CompactionPlanner.validateTurnStructure`（约 582–673）约 92 行且圈复杂度超过 20。按“消息/part canonical 形态校验”和“调用—结果配对/邻接校验”等职责拆分，所有方法 ≤50 行、复杂度 ≤20，保持错误语义和上下文。
2. `ProjectionBuilder.build`（约 45–101）57 行，超过 50 行。按前置段、turn/message 渲染或 part 分派职责拆分，保持 call/result/metadata/covered 行为。
3. `CompactionPlanner.java:615,632` 使用原生 `equalsIgnoreCase`，改为 `Strings.CI.equals`，保持 null 语义；同步核查本批三个生产文件新增代码同类问题。
4. `IdentityTrackARegressionTest` 与 `ModelCallPreparerTest` 相对 HEAD 还含 degraded 构造参数、Terminal kernel 参数等其他批次 hunk。报告不得写“仅 pending 夹具”，必须明确 diff 归属；G4 提交只能包含 pendingTurnIds 等自身 hunk。
5. 补发布后 overflow 保留 `SummaryResult` 的直接断言；当前代码已传递 `publishedResult`，但报告声明缺少直接测试。

## 已核对通过的功能

- 发布后重算 P'，`P'>T` 进入二级最小化；P'<=T 保持 PLANNED，最终 B<=0/P>W-O 失败关闭。
- 最新完整闭合轮与 pending 轮及之后受保护；二级溢出只收缩最新闭合轮 tool_result，正文/reasoning/metadata 保留。
- 普通投影与压缩 dry-run 共用结构化完整性：闭合历史 call/result 双向、相邻、同 partId/toolCallId；孤儿、交错、跨轮与非 canonical reasoning part 拒绝。
- metadata 全类型原样透传，不拼接 reasoning part；多 tool_call 不重复完整 metadata。
- 摘要候选排除最新闭合轮，delta 排除 reasoning 和 pending 原始卡，pending 只保留业务状态文本。
- dry-run 失败 no-op，普通投影 fail-closed。

## 日志与边界

- RED `<g4-logs>/red-g4.log`：41 found / 31 successful / 10 failed。
- 直接 GREEN：Surefire 报告合计 42/42（6+17+15+4）；`green-maven-final.log` 的 `-q` 无汇总行，报告引用 Surefire 证据。
- 相关 GREEN `green-g4-final2.log`：298/298。
- 全量、真实模型、Redis/Cluster、多实例、滚动、E2E、前端和 perf 均 NOT_RUN，不得外推。
