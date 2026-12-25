# G13 挂起轮 Redis 读写保护 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 挂起轮快照读取失败时不再二次上游或被覆盖，普通写入不得穿越 SUSPENDED+inFlight，且合法恢复/取消/provider-gone 与后续帧归档不受破坏。

**Architecture:** `ResilientChatService` 使用单次读取的三态判定；可恢复未知通过现有非归档 `SseChatEmitter.unresolvedEnding` 收尾。`RunStore` 两个现有 Lua 增加挂起保护，只有显式 resume/provider-gone 写口放行匹配目标；拒写后按当前权威状态分流。

**Tech Stack:** Java 21、Spring AI、Spring Data Redis/Lua、JUnit/Mockito、既有 InMemoryRunStore/FakeLeaseRedis。

**Spec:** `<LOGIC_ITEMS>/current-issue-analysis/REDIS-G13-MINIMAL-PROPOSAL.md`；独立设计审查 `<LOGIC_ITEMS>/current-issue-analysis/REDIS-G13-PROPOSAL-REVIEW.md` 已 APPROVED。

## Global Constraints

- 核心生产修改只限 `ResilientChatService.java`、`RunStore.java`、`ResumeService.java`、`AiController.java`；其他生产类通过默认写口获得保护。
- 不改业务 API、Redis 键结构、RunSnapshot 字段、前端协议；不新增依赖、通用 bypass 或第二套状态机。
- TDD：每个行为先取得旧代码上的预期 RED，再最小实现 GREEN；不得删除失败、降低断言或把 NOT_RUN 写成通过。
- 保留 PARKED 静默交还、NOT_PARKED 正常重试/终局、CANCELLED 吸收、fence/租约、显式恢复和 provider-gone。
- 可恢复 UNKNOWN/守卫拒写不归档 done/error、不写终态 transcript、不置 terminating；后续 resume 的普通帧和 DONE 必须可归档。
- 触及 Java 方法最多 50 行、圈复杂度最多 20；注释/Javadoc 同步。新增 catch 记录 WARN+ 与 Throwable。
- 测试仅由 DeepSeek 执行；禁止 CU/model.env/自写源码分析或替换脚本。非测试代码须实际编译，提交前 IDEA Reformat 与 standards 门禁。

## Review Focus

- UNKNOWN 的单次读取和两个读侧入口：Task 1 用计数替身锁定。
- 非归档 UNKNOWN 后 resume 的帧与 DONE：Task 1 直接验证归档无合成终帧、后续可完成。
- Lua 状态键为 SUSPENDED 时仍需同脚本读取快照 inFlight：Task 2 覆盖存在/缺失、空/非空/非法字段。
- false 后 CANCELLED/DONE/FAILED/SUSPENDED/RUNNING/null/异常及随后变化：Task 2 逐项验证，不还原历史原因。
- 显式意图与目标错配、脚本 null 无 plain SET/成功联动：Task 2 验证。
- 触及方法行数/复杂度、旧注释和测试替身分叉：两任务各自审查，Task 2 最终核对。

---

### Task 1: 读侧三态与可恢复 UNKNOWN

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RetryWithSuspendedToolRoundTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/ResilientChatServiceParkTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/EmptyReplyTerminalTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/TerminalFrameRecoveryTest.java`
- Test docs: `docs/test-cases/ai-conversation-create-task.md`

**Interfaces:**
- Produces private `ParkedRoundState { PARKED, NOT_PARKED, UNKNOWN }` 与 `readPersistedParkedRoundState(String runId)`。
- `isModelStepRetryable` 接收本次已读取的 `ParkedRoundState`，不自行再次读取挂起状态。
- 可恢复未知 helper 复用 `unresolvedEnding(AI_REDIS_UNAVAILABLE, ..., {unconfirmed:true})` 和现有排空收尾；不调用 `emitUnconfirmedTerminal`。

- [ ] **Step 1: 写读侧失败测试**

在现有测试中用可控 `get` 子类/钩子覆盖：可重试错误、不可重试/已出正文、空 STOP、空 LENGTH、有正文 LENGTH；分别注入异常、null、坏 JSON。断言不二次上游、不写 FAILED/CANCELLED/DONE、不改快照/inFlight/pending/req、同次判定只读一次三态；当前订阅收到显式 unconfirmed，但归档无新增 done/error。增加 UNKNOWN 后合法 resume：RUNNING、后续普通帧和唯一 DONE 均可归档。保留 PARKED handBack 与 NOT_PARKED 普通路径对照。

- [ ] **Step 2: 验证 RED**

Run（cwd `backend`）：`mvn -o -s maven-settings.xml -Dtest=RetryWithSuspendedToolRoundTest,ResilientChatServiceParkTest,EmptyReplyTerminalTest,TerminalFrameRecoveryTest test`。
Expected: 新增场景因读失败折叠 false、二次上游、写终态或归档错误而失败；既有对照不因夹具错误失败。记录实际既有失败并建立 BASE 对照。

- [ ] **Step 3: 最小读侧实现**

实现三态读取；`handleAttemptError` 在重试评估前分流 UNKNOWN；`isFinishedIfTerminal` 单次读取并传给重试判断，UNKNOWN 不走 emptyReply/failLengthTruncated。可恢复未知只发非归档 unconfirmed，不写快照、不写终态 transcript、不置 terminating。拆 helper 保持方法门禁，更新旧注释。

- [ ] **Step 4: 验证 GREEN**

重跑 Step 2，并按修改范围运行直接相关既有测试。Expected: 新增与既有目标无失败；任何 BASE 既有失败逐项披露。运行 `mvn -o -s maven-settings.xml -DskipTests compile`。

### Task 2: 写侧原子保护、显式意图与拒写分流

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResumeService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreTerminalGuardTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/FakeLeaseRedis.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/conformance/InMemoryRunStore.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RetryWithSuspendedToolRoundTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/EmptyReplyTerminalTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/ResumeProviderGoneTerminalTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/ResumeDriveFailureTerminalTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/web/AiControllerSessionExpiryTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerRecoveryTest.java`
- Existing frontend verification: `frontend/tests/store-batch2-recovery.spec.ts`
- Existing frontend verification: `frontend/tests/a11-batch2-display.spec.ts`
- Test docs: `docs/test-cases/ai-conversation-create-task.md`

**Interfaces:**
- 既有普通 `save`/布尔写口默认增加挂起保护。
- 新增内部 `isResumeRunningSavedUnlessCancelled(RunSnapshot)`：只允许显式 SUSPENDED+inFlight→RUNNING。
- 新增内部 `isProviderGoneFailedSavedUnlessCancelled(RunSnapshot)`：只允许确定 provider-gone SUSPENDED+inFlight→FAILED。
- 两个 Lua 接收并核对意图/目标；普通写无 bypass。布尔 false 后继续代表“未写”，调用方读取当前状态分流。

- [ ] **Step 1: 写写侧失败测试**

所有行为 RED 均从 BASE 已存在的入口驱动：普通 `save`/布尔写口、ResumeService 恢复/provider-gone/drive failure、AiController 环外异常及既有工具跳路径。不得直接调用或覆写尚不存在的新写口制造编译 RED；新写口在最小实现阶段建立，由现有调用方的行为 GREEN 证明。

覆盖无租约/持租的普通 DONE/FAILED/RUNNING 拒写，resume/provider-gone/CANCELLED/SUSPENDED 同状态放行；inFlight 缺省/空数组不误拦，非空保护。状态键存在/缺失、快照缺失/坏 JSON/字段非法失败关闭。脚本 null 不快照/状态键/fence/索引变化、无 plain SET/成功联动。意图错配/未知意图属于新写口建立后的接口契约测试，只纳入 GREEN，不伪称它们能在 BASE 产生行为 RED。

为 failLocked、emptyReplyLocked、AiController、ResumeService drive failure 增加 false 后 CANCELLED、DONE/FAILED、SUSPENDED、RUNNING、null/异常及并发交错测试；本地 prepare 的 FAILED/清 inFlight 不得冒充权威快照。普通 DONE 被挂起守卫拒绝后，归档无 unconfirmed error，随后 resume 可出帧并完成唯一 DONE。

- [ ] **Step 2: 验证 RED**

Run（cwd `backend`）：`mvn -o -s maven-settings.xml -Dtest=RunStoreTerminalGuardTest,RetryWithSuspendedToolRoundTest,EmptyReplyTerminalTest,ResumeProviderGoneTerminalTest,ResumeDriveFailureTerminalTest,AiControllerSessionExpiryTest,SpToolCallingManagerRecoveryTest test`。
Expected: 新保护、拒写和恢复场景通过既有入口按旧行为失败；不得直接引用新接口产生编译错误，夹具/编译错误不得冒充 RED。记录 BASE 与既有失败。

- [ ] **Step 3: 最小写侧实现**

在两个 Lua 同脚本读取状态与当前快照，按 spec 精确判定；增加两个目标绑定的显式写口并接入 ResumeService。普通写默认保护，CANCELLED/同状态 SUSPENDED 合法。删除脚本 null 的 plain SET 回退，拒写不执行成功联动；同步测试替身。

按 spec 表实现 false 后当前状态分流；只有 CANCELLED 走取消，DONE/FAILED 对账真实终局，SUSPENDED/RUNNING/null/异常走可恢复非归档未知或 ResumeService 既有 STATE_UNKNOWN。`persistSuccessSnapshot` 同步区分真实终局、挂起保护拒写与原有终态写后不可确认，不把明确 false 与异常折叠。更新 Javadoc/注释。

- [ ] **Step 4: 验证 GREEN 与直接编译**

重跑 Step 2 及 Task 1 相关测试。后端编译 Run（cwd `backend`）：`mvn -o -s maven-settings.xml -DskipTests compile`。前端既有 unconfirmed 验证 Run（cwd `frontend`）：`npx vitest run --cache=false tests/store-batch2-recovery.spec.ts tests/a11-batch2-display.spec.ts`。Expected: 目标与相关回归无新增失败；真实 Redis/Cluster、多实例、滚动标 NOT_RUN，不以替身或前端单测外推。

- [ ] **Step 5: 审查与交付**

DeepSeek 完成功能逻辑变化清单和七域自检；独立 DeepSeek 审查全部通过后，新的 K3.1 Pro 短实例终审。按门禁完成 IDEA Reformat、实际编译、逐 hunk、AI 用例文档与 standards 记录，在 main 提交推送并做批准范围回归。真实 Redis/Cluster、多实例和受控滚动若未获独立验收环境，不得声称通过。
