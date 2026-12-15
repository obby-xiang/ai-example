# D21 协议后端独立 DeepSeek 最终复审

- 审查者：`agent-405`，模型 `DeepSeek/deepseek-flash`，未参与 D21 施工。
- 身份自证：`{"agentId":"agent-405","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-405","usageModel":"DeepSeek/deepseek-flash","usageTime":1797328615652}`。
- 仓库：`<repo>`。
- 方式：只读当前源码、最终 diff/stat、施工报告与既有日志；未修改生产/测试、未运行测试、未执行 Git 写操作。
- 完整原始审查输出：`<main-agent-task-log>/agent-o231yw14/output.log`。

## Verdict

- SPEC：**APPROVED**
- QUALITY：**APPROVED**
- FINAL：**APPROVED**

联合 K3 的未知终态阻断已闭合。`unresolvedEnding`、`emitTerminal`、`terminalRetryOutcome` 已共用 `isTerminalSequenceUnknown` 与 `canonicalTerminalFrame`；archive 缺失、恢复失败+正数 head、恢复/head 均失败三类 wire 均满足 version/unconfirmed 与未知 done→error 契约，健康路径未发现回归。

## 代码核对

- 共用未知判据：`SseChatEmitter.java:1129-1132`，覆盖 archive 未配置、恢复未成功、archiveFailurePending、version<=0。
- 三处出口：`unresolvedEnding` `:1013-1033`，`emitTerminal` `:1086-1115`，`terminalRetryOutcome` `:1117-1127`；均经 canonical 归一化和 `applyProtocolFields`。
- archive 缺失：实际 FrameWire 为 `error + unconfirmed=true + version=0 + tabId:null`，不交付未知 done。
- 恢复失败+正数 head：实际 FrameWire 保留正数 version，同时携带 `unconfirmed=true`。
- 恢复/head 均失败：实际 FrameWire 为 `error + unconfirmed=true + version=0`。
- 健康路径：archive/恢复成功且 version>0 时不注入 unconfirmed，保留原错误帧与正数版本。
- 未知 done 统一转 `error + AI_REDIS_UNAVAILABLE + unconfirmed=true`；同内容重试按 canonical 内容幂等，变化内容冲突。
- Delta/Snapshot 的 `tabId()`、`/chat` 全帧信封、AppendResult.version、恢复 snapshot.version 缓存、轻量 head 兜底、payload 去除三协议字段均与施工报告功能逻辑变化清单一致。
- 最终包 `review-packages/remediation-d21-backend-final.diff/.stat` 含 3 个生产文件、7 个测试文件和施工报告，共 11 项；此前遗漏的 `SseChatEmitterRecoveryTest.java` 已以完整新增文件纳入。

## 日志核对

- `<d21-backend-log-dir>/red-d21-backend.log`：8 found / 7 successful / 1 failed；唯一失败为恢复失败+正数 head 时 unresolved 缺 unconfirmed，和返修前基线一致。
- `green-d21-maven.log`：D21ProtocolBackendTest 8/8，BUILD SUCCESS。
- `green-d21-suite.log`：67/67，BUILD SUCCESS；覆盖 D21、IdentityTrackB、LiveB1、SseRecovery、ContextFrame、LiveConfirm、TurnKeepalive、RunRegistryRecycle。
- 195/180 项为历史证据，本轮未重跑；全量后端、真实 Redis/Cluster、真实模型/E2E、真实浏览器继续 NOT_RUN。独立 target 对 7 个无关并行编译失败文件的 testExcludes 边界保留，不外推。

## 非阻断观察

1. 健康 unresolved 测试可再显式负断言 unconfirmed 不存在；当前代码分支已保证不写入，非阻断。
2. unresolved 的 terminalFrameSeen 检查与 deliverOnly 锁结构沿用既有实现，本次未改，非本批新增问题。
3. 测试使用 ReflectionTestUtils 调私有 emitTerminal 仅用于直接终帧重试验证，不涉及生产反射。
