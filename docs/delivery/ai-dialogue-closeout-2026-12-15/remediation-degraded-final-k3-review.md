# degraded 最终 36 文件包独立 K3.1 Pro 终审

- 审查仓库/worktree：`<REPO_ROOT>`
- 基准 HEAD：`446df0a388b1c96ea311278ddd7a9eaf47890336`（只读 `git rev-parse HEAD` 已核对一致）。
- 身份自证：`{"agentId":"agent-1837","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1837","usageModel":"kimi-code/k3.1-pro","usageTime":1797330713267}`；字段符合要求，核验时距本机当前时间约 6 秒。
- 方式：只读静态审查最终 diff/stat、pure post-image、指定报告与日志；逐段读完 3056 行最终 diff。未修改生产/测试，未运行测试，未执行 Git 写操作。

## Verdict

- SPEC：**CHANGES_REQUIRED**
- QUALITY：**CHANGES_REQUIRED**
- FINAL：**CHANGES_REQUIRED**

DS 复审对方法长度、构造迁移和日志计数的核对已读，但最终包仍有两处非 degraded 内容，违反批准方案末条“不得扩展到 append CAS 或消息身份”及 pure 包纯度要求。必须仅修正以下两处，不扩大返修范围。

## 必须修正 1：移除两个 append 幂等/配对测试

最终 diff 在 `ConversationFactStoreRealRedisTest.java` 新增了：

1. `idempotentReplayStaleEpochAndWrongClaimKeepStoredFactUnchanged`，见 `review-packages/remediation-degraded-final.diff:1271-1317`；
2. `toolPairingAndCrossTurnToolCallIdConflictRemainEnforced`，见 `review-packages/remediation-degraded-final.diff:1320-1352`。

前者验证 append 幂等、stale epoch 和 claim fence，后者验证 tool pairing 与跨 turn toolCallId；二者均不属于 degraded、读取 fail-closed、Snapshot 或 64 键/TTL 返修，且直接落入方案明确排除的 append CAS/消息身份领域。即使只增加测试，也属于本包范围扩张，必须从 degraded 最终包删除，交由对应责任批次处理。

这两个方法包含在当前 `ConversationFactStoreRealRedisTest` 的 20 项计数内。移除后必须同步修正施工报告和动态证据口径；旧 pure-direct **105/105** 与共享工作树 **196/196** 不得冒充精简后新包结果，需按修正后实际执行范围重新记录。

## 必须修正 2：移除 `createdAtMs` 非 degraded 迁移 hunk

`ConversationEventTerminalScenario.java` 的最后一个 hunk 将：

```java
card.createdAt() == null ? 0L : card.createdAt().toEpochMilli()
```

改为 `card.createdAtMs()`，见 `review-packages/remediation-degraded-final.diff:3027-3032`。这不是 `ConversationSnapshot`/`ConversationViewSnapshot` 构造迁移，也不承载 degraded，属于 `PendingCardFact` 时间字段 API 的另一批迁移。该 hunk 必须从 degraded 包剔除并恢复原行；不得为了 pure 全量 testCompile 把其他批次的 API 适配混入本包。未排除 testCompile 的既有非本批失败仍按原边界保留。

## 收口要求

重新生成最终 diff/stat 和 pure post-image，确认上述三处新增内容全部移除、其余 36 文件内 degraded hunk不发生变化，并复核 `RecoveryCoordinatorDecisionConflictTest` 仍仅含两处构造末尾 `false`。按新包实际运行结果更新计数与报告，继续保留 pure 完整 196、全量、Cluster、滚动、性能、真实模型和 E2E 的 **NOT_RUN** 边界，不外推旧日志。

**最终结论：CHANGES_REQUIRED**


---

## Scoped 复审：剔除三处非本批内容后的最终包

- 身份自证：`{"agentId":"agent-1837","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1837","usageModel":"kimi-code/k3.1-pro","usageTime":1797331501740}`；字段符合要求，核验时距本机当前时间约 5 秒。
- 固定基线：`446df0a388b1c96ea311278ddd7a9eaf47890336`。审查对象为当前 36 文件 diff/stat 与 `<WORK_ROOT>/_ai-remediation-worktrees/degraded-pure-final-postimage`，不以共享 HEAD 后续提交替代。
- 方式：只读 scoped 静态复核；未修改生产/测试，未运行测试，未执行 Git 写操作。

### 上次要求闭合核对

1. 最终 diff 与新 post-image 中，`idempotentReplayStaleEpochAndWrongClaimKeepStoredFactUnchanged` 和 `toolPairingAndCrossTurnToolCallIdConflictRemainEnforced` 均为 0 命中；`ConversationFactStoreRealRedisTest` 现为 18 个 `@Test`，与剔除两个非本批方法一致。
2. 最终 diff 中 `createdAtMs` 为 0 命中；新 post-image 的 `ConversationEventTerminalScenario.java:645` 已恢复 `card.createdAt() == null ? 0L : card.createdAt().toEpochMilli()`。
3. 当前统计为 **36 files、1687+/200-**；与上版逐项比较，只有上述两个文件的本批外内容被移除，其余 34 文件及其统计保持不变。D21/SCAN/Track B/KB/G4 等标识在最终 diff 中无命中，未混入共享 HEAD 后续内容。
4. `RecoveryCoordinatorDecisionConflictTest` 仍只有 `:120`、`:180` 两处构造末尾 `false`（diff `:2226-2246`）。构造完整性证据为 26 处 `ConversationSnapshot` 均 13 参、75 处 `ConversationViewSnapshot` 均 8 参，0 遗漏；本次剔除不涉及构造调用，未引入新的迁移缺口。

### 新 pure 证据与边界

- `pure-main-compile.log`：418 个 main 源文件实际编译，BUILD SUCCESS。
- `pure-test-compile.log`：在已列非本批基线排除项下，715 个测试源文件实际编译，BUILD SUCCESS。
- `pure-direct-103.log`：新 pure post-image 上 **103 tests、0 failures、0 errors、0 skipped、BUILD SUCCESS**；其中真实 Redis 6391 的 `ConversationFactStoreRealRedisTest` 为 18 项，`ConversationSnapshotDegradedRealRedisTest` 为 3 项。105→103 与剔除两个测试一致。
- 旧共享 196、旧 pure-direct 105、旧 pure-excluded 187 均只作历史混合证据；新包以 pure-direct 103 为准。pure 完整 196、全量、Cluster、滚动、性能、真实模型和 E2E 继续 NOT_RUN，不外推。

上次两项包纯度阻断已全部关闭，未产生新的 scoped 阻断。

- SPEC：**APPROVED**
- QUALITY：**APPROVED**
- FINAL：**APPROVED**
