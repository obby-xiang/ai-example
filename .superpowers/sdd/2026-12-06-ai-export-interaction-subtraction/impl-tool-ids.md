# P6 会话 400 修复：宿主 toolCallId 的 run 归属

- 工作树：`<WORKTREE>`
- 基线：`e7eba096`
- 约束：只改 `DefinitionSelectionForm.java` 与 K3 指定现有测试；不提交/推送；未使用 IDEA/浏览器/CU/子 agent；未改 HostForm/ResumeService/ResilientChatService/记忆仓储/前端生产。
- 依据：`today-issues-reviewed-plan.md` §2.2/§8、`analysis-today-transcript.md`「K3补充证据」。

## 1. 生产改动（唯一文件）

`backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`

- `toolCallId(long taskId)` → `toolCallId(String runId, long taskId)`，格式 `host-def-form-<runId>-<taskId>`；
  runId 为空直接拒绝（不生成无归属 ID）。
- 宿主导航 ID：`host-nav-<runId>-<taskId>`；首次导航失败后的唯一次重试：`host-nav-<runId>-<taskId>-r2`。
- 同步全部内部匹配点：
  - `parkIfDue` 生成表 ID、`argumentsIfDue` 的 `hasIssued` 去重；
  - `hostSelectionFormHandled` 的宿主卡结算匹配；
  - `parkNavigateIfDue` 的导航首发/重试生成与 `hasIssued`；
  - `resolveNavigation` / `failedFirstHostNavigation` / `firstHostNavigationTaskId` 的 run 归属解析。
- 语义保持：同一 run 内同 ID 稳定幂等；不同 run 不命中；`-r2` 只允许一次；无旧 ID 双读/兼容分支。

未改：`HostForm`、`ResumeService`、`ResilientChatService`、记忆仓储、前端生产、`ExportStartForm`（其 ID 已含 runId）。

## 2. 逐单方法证据（1–5 为 TDD RED→GREEN；6–7 为生产已修复后的返修回归）

每个用例单独执行 `-Dtest=Class#method`。RED 均为预期断言失败，不是编译错误。

| # | 测试方法 | RED（e7eba096 + 新测试） | GREEN（本改动后） |
|---|---|---|---|
| 1 | `DefinitionSelectionFormTest#runScopedSelectionFormIdIsStableWithinRunAndDifferentAcrossRuns` | 实际 `["host-def-form-42","host-def-form-42"]`，期望两个 run 各自的 ID | PASS |
| 2 | `DefinitionSelectionFormTest#secondParkInTheSameRunIsSuppressedByItsOwnRunScopedId` | 期望 false，实际 true（`hasIssued` 用旧任务级 ID，找不到本 run 新 ID） | PASS |
| 3 | `DefinitionSelectionFormTest#priorRunHostFormSettlementDoesNotSuppressCurrentRunCard` | 期望 `host-def-form-run-def-form-42`，实际 `host-def-form-42` | PASS |
| 4 | `DefinitionSelectionFormTest#navigationIdsAreRunScopedAndTheRetryFiresAtMostOnce` | 期望 `host-nav-run-def-form-42`，实际 `host-nav-42` | PASS |
| 5 | `DefinitionSelectionFormSettlementTest#parkedFormAndSettlementUseTheRunScopedId` | 期望 `host-def-form-run-def-settle-42`，实际 `host-def-form-42` | PASS |
| 6 | `DefinitionFormResumeParkTest#cancelledReissuedCardUsesRealTerminalPairing` | 不适用（生产已修复；旧 `SettlementTest` 手工 append 用例的 RED 已撤销，不再作为证据） | PASS：`ResumeService.resume` 真实挂起 → `ConfirmGate.submitFrontendResult(cancelled=true)` 真实取消 → `ResilientChatService.persistCancelledSnapshot` 真实终态写历史；无手工 append；当前 assistant→FRONTEND_CANCELLED response 恰一对且相邻 |
| 7 | `DefinitionFormResumeParkTest#submittedSelectionThenRejectedFilterUsesRealResumeAndTerminalPairing` | 不适用（生产已修复；旧 `SettlementTest` 手工 append 用例的 RED 已撤销，不再作为证据） | PASS：`ResumeService.resume` 真实结算选择并挂真实 `ExportStartForm` → `ConfirmGate.submitDecision(approved=false)` 真实拒绝 → 真实终态写历史；assistant(form)→tool(OK)→assistant(start_export)→tool(REJECTED) 相邻 |

用例 6/7 不再手工 append 目标 response：取消/拒绝决策走真实 `ConfirmGate`，终态历史由真实 `ResilientChatService.persistCancelledSnapshot` 写入；选择 response 与 start_export 挂起由真实 `ResumeService` + 真实 `ExportStartForm` 生成。

`assertExactlyOnePair` 断言每个目标 ID 恰一条 assistant、恰一条 response 且相邻；`assertStrictlyPaired` 额外断言所有 call 都有 response、所有 response 都由当前 assistant 声明、call/response 无重复、无遗漏；`assertPriorPairUnchanged` 断言上一 run 的同任务对原样；`assertNoStopped` 断言无额外 stopped；`assertResponseOutcome` 同时核对 envelope `outcome` 与 `code`：直接取消 `CANCELLED`+`FRONTEND_CANCELLED`、筛选拒绝 `REJECTED`+`REJECTED`；选择提交 `OK` 仅核对 outcome（code 为空，口径不变）。两个已决策 pending（取消表单、拒绝筛选）均断言 `executed=false`；选择提交 pending 亦断言 `executed=false`。

## 3. 既有测试回归

| 测试类 | 结果 |
|---|---|
| `DefinitionSelectionFormTest` | Tests run: 36, Failures: 0, Errors: 0 |
| `DefinitionSelectionFormSettlementTest` | 旧整类结果 14/14（含两条已撤销的手工 append 测试）；本返修已删除该两条，剩余用例未再整类执行（见 §6） |
| `DefinitionFormResumeParkTest` | 本返修新增 2 条逐单用例均 PASS；类内基线 4 failures 保持不变（**NOT_PASS/FAIL**，detached e7eba096 全类复跑同名同数；基线实际停出 `host-def-form-42`） |
| `KnownInfoHandoffResumeTest` | 2 failures 保持不变（**NOT_PASS/FAIL**，基线同名同数；detached e7eba096 全类复跑） |

- `KnownInfoHandoffResumeTest` 仅机械适配：`toolCallId(RUN_ID, TASK_ID)` 调用点 + `assertDefinitionFormParked` 的硬编码期望改为常量 `DEF_FORM`（共 2 行），未改测试意图。
- `DefinitionFormResumeParkTest` **不是机械更新**：除 1 行 `CALL_FORM` 调用点外，新增两条真实终态回归（真实 resume/取消/拒绝 + 真实 `persistCancelledSnapshot`），并断言目标 ID 的 assistant/response 双向配对、envelope `outcome`+`code`、`executed=false`。
- 基线失败为既有问题，未在本批修复；本批不把 NOT_RUN 写成 PASS。

## 4. 构建与检查

- `mvn -o -q -s maven-settings.xml -DskipTests test-compile`：**通过（exit 0）**。
- `git diff --check`：**通过（无输出，exit 0）**。
- 未执行真实 DeepSeek 复测（本批未启停服务）；真实复测留给后续批次。

## 5. 产物

- `impl-tool-ids-review.diff`：本批完整 diff。
- `impl-tool-ids-review.stat`：diff 统计。
- 工作树状态：5 个文件修改（1 生产 + 4 测试），未暂存、未提交、未推送。

## 6. 流程违规单列（如实保留）

- 在收到“禁止整类/批量/循环”的返修指令之前，排查阶段曾整类执行 `DefinitionSelectionFormTest`（36）、`DefinitionSelectionFormSettlementTest`（14）、`DefinitionFormResumeParkTest`、`KnownInfoHandoffResumeTest`，并在 detached `e7eba096` worktree 对后两者做整类基线对照。这些整类结果**违反**“禁止整类/批量/循环”，仅作排查信息，**不作为本返修的逐单证据**。
- 本返修的逐单证据只认 §2 的 `-Dtest=<Class>#<method>` 两条返修用例（均已单独 PASS）。
- 基线 4（`DefinitionFormResumeParkTest`）+ 2（`KnownInfoHandoffResumeTest`）失败保持 **NOT_PASS/FAIL**，未修复、未改写为 PASS。
- 删除 `DefinitionSelectionFormSettlementTest` 中两条手工 append 的用例后，未再整类执行该类；`-DskipTests test-compile` 覆盖编译。
