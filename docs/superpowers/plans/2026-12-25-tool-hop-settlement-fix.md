# G13 工具跳结算兼容修复 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax.

**Goal:** 恢复正常后端工具执行后的 SUSPENDED+inFlight→RUNNING 结算，同时继续阻止旧批次/普通写入覆盖挂起轮。

**Architecture:** 新增目标为 RUNNING、按当前 inFlight toolCallId 精确匹配的显式工具跳结算写口。SpToolCallingManager 只在当前批次真实结算后使用；普通 save、resume、provider-gone、cancel 语义不变。

**Tech Stack:** Java 21、Spring Data Redis/Lua、JUnit、真实 Redis、真实浏览器/模型。

**Spec:** `<LOGIC_ITEMS>/current-issue-analysis/REDIS-G13-MINIMAL-PROPOSAL.md` 的挂起保护原则；实际反例 `<LOGIC_ITEMS>/conversation-flow-simplification/REAL-BROWSER-REPORT.md` §7.1。

## Global Constraints

- 只修改 RunStore、SpToolCallingManager 及直接测试/最新 AI 用例文档；不改 Task1–3 或其他业务逻辑。
- 不放开普通 save，不复用 resume 意图，不删除挂起保护；toolCallId 不匹配、空/非法来源、取消和 stale fence 仍拒绝。
- TDD：先由现有工具跳入口取得行为 RED；新接口负例只作 GREEN 契约，不用编译错误冒充 RED。
- 真实 Redis 只用唯一临时键并清理；真实浏览器先验证再做代码审查，返修重测。

## Review Focus

- 当前批次正常 list_config_defs/check_job_status/get_workspace_state 结算必须成功且无 Aggregation Error/额外模型恢复。
- 旧 toolCallId、空 inFlight、非挂起源、非法快照、取消与 stale fence 不得被工具跳意图放行。
- 无租约和持租 Lua、InMemoryRunStore/FakeLeaseRedis 必须同口径。

## Task 1: 工具跳结算写口

**Files:**
- Modify `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Test `backend/src/test/java/com/example/configmgr/ai/run/RunStoreTerminalGuardTest.java`
- Test `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerRecoveryTest.java`
- Test support `backend/src/test/java/com/example/configmgr/ai/run/FakeLeaseRedis.java`、`backend/src/test/java/com/example/configmgr/ai/conformance/InMemoryRunStore.java`
- Test docs `docs/test-cases/ai-conversation-create-task.md`

**Interfaces:**
- `RunStore.isToolHopSettledSavedUnlessCancelled(RunSnapshot snapshot, List<String> expectedToolCallIds): boolean`。
- `SpToolCallingManager.isToolHopSettled` 接收当前真实结算批次的 toolCallId；仅当前权威源为 SUSPENDED+非空 inFlight 时调用专用写口，其他批次保留现有普通 save 和写后复读。

- [ ] **RED**：通过现有工具跳路径构造 saveSuspended→工具结算，断言旧实现拒写；RunStore 既有写口证明当前批次 RUNNING 被拒。不得直接引用新接口制造编译 RED。
- [ ] **实现**：两个 Lua 增加 `tool-hop-settled` 意图；只有状态键和快照均 SUSPENDED、当前合法非空 inFlight 的 toolCallId 与 expected 列表逐项同序匹配、目标 RUNNING 才放行。普通写无 bypass；同步替身与 Javadoc。专用写返回 false 不得回退普通写。
- [ ] **GREEN**：覆盖匹配成功、旧/缺失/额外 id、空/非法来源、取消/fence、两租约分支；增加 budgetArmed、无挂起和 RUNNING+空 inFlight 批次仍按原普通 save 成功结算的对照。真实 Redis 唯一临时键 EVAL 两脚本并清理。运行相关后端测试和 compile。
- [ ] **真实验证**：部署后执行真实模型只读工具调用，确认无状态拒写、Aggregation Error、重复恢复或额外模型请求；随后独立审查。审查返修必须重测。
