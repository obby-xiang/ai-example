# 消息身份 Track B 及真实 Redis 修复独立 K3.1 Pro 终审

## 最终结论

**CHANGES_REQUIRED**

- **SPEC verdict：APPROVED**。brief 指定的消息身份功能均能在当前真实代码、精确断言和所列日志中得到支持。
- **QUALITY verdict：CHANGES_REQUIRED**。本批新增生产代码使用了项目明确禁止的 commons-lang3 3.18 已废弃 API，并有裸数字解析及集合/字符串操作未按强制复用规则实现。另有最终 diff/stat 证据包缺文件问题。
- 本结论只覆盖指定 Track B 改动、真实 standalone Redis `127.0.0.1:6391` 的 95 项测试和 48 项 Track B 回归，不外推全量测试、真实 Redis Cluster、多实例滚动或共享存储验收。

## 审查身份与方式

身份自证命令输出：

```json
{"agentId":"agent-1845","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1845","usageModel":"kimi-code/k3.1-pro","usageTime":1797326015867}
```

`agentId/usageAgentId`、模型字段及 `usageTime` 均符合任务要求。

实际审查仓库为 `<REPO_ROOT>`。本轮为**静态代码、diff、规格、报告及既有日志审查**；未修改生产或测试代码，未运行编译/测试，未执行 Git 写操作，未派发子 agent，未使用 CU。本轮动态验证均为 **NOT_RUN**，下述 GREEN/RED 均为对既有日志的独立读取，不是本轮复跑。

审查输入包括 brief、Track B 施工报告、真实 Redis 修复报告、两份 DS 批准、`remediation-identity-fix-k3-review.md` 的 `DESIGN_APPROVED`、修订方案、`remediation-identity-b-final.diff/.stat`、领域与模型上下文规格、当前真实代码及测试日志。

## 必须返修的质量问题

### K3-Q1：新增生产代码违反依赖复用及禁用废弃 API 规则

以下位置均位于最终 diff 的新增 hunk，不是既有代码观察：

| 位置 | 当前代码 | 违反的明确规则 |
| --- | --- | --- |
| `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java:303` | `StringUtils.startsWith(messageId, prefix)` | commons-lang3 3.18 已废弃；项目要求改用 `Strings.CS/CI`。 |
| `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java:311` | `Integer.parseInt(suffix)` | 数值转换须使用 `NumberUtils` 等公共能力，并保留非法/溢出输入的失败边界。 |
| `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java:595,605` | `StringUtils.lastIndexOf(...)`、`StringUtils.startsWith(...)` | 两个方法均属于项目列出的 3.18 已废弃 API，应改用 `Strings.CS`。 |
| `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java:604` | `Long.parseLong(digits)` | 裸数字解析违反 `NumberUtils.toLong` 复用规则；修复时须保持序号溢出不能产生错误排序。 |
| `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java:338,345,371,378` | `canonical.size()`、`calls.size()`、`responses.size()` | 集合大小判断须复用 `CollectionUtils.size`；规范明确即使实参非空也不豁免。 |
| `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java:381,409,423` | `String.valueOf(key)` 手工复制 Map | 字符串转换和 Map 复制未按公共能力复用；canonical response 与 fallback response 还存在重复复制逻辑，应统一复用现有 `copyMap` 并核对 null key 语义。 |

项目 `backend/pom.xml:103-107` 锁定 commons-lang3 `3.18.0`，`docs/delivery/development-standards.md:131-144` 明确列出上述废弃映射，`:32-48` 明确数字、集合与转换复用要求。因此这不是格式偏好，DS 的 QUALITY 批准不能覆盖该硬规则。

**返修要求：**逐项替换为本项目认可的公共 API，保持 messageId 解析、序号边界、活跃消息排序和 display payload 语义不变；更新相应规范审查记录。代码变化后重跑至少 48 项 Track B 回归及 standalone Redis 95 项，旧 GREEN 不能自动覆盖返修后的代码。

### K3-Q2：最终证据包仍未覆盖报告声明的全部文件

- `review-packages/remediation-identity-b-final.diff` 已包含新增的 `IdentityTrackBLiveTest`、`IdentityTrackBSnapshotTest` 和 `frontend/tests/identity-track-b.spec.ts`，但**没有** `LiveB1MessageIdentityTest.java` 的任何 diff；该文件当前真实内容包含结果宿主 `m2:r`、共享 partId 及 TerminalCommit 旧前缀拒绝断言（`LiveB1MessageIdentityTest.java:76-106,202-212`）。
- `remediation-identity-b-final.stat` 只有 9 个文件，未统计上述三个新增测试，也未统计 `LiveB1MessageIdentityTest.java`，与施工报告的 13 文件清单不一致。

本审查已直接读取遗漏文件，故这不改变 SPEC 功能判断；但归档/提交前必须重建完整 diff/stat，并区分 `SseChatEmitter`、`TerminalCommit` 及真实 Redis 测试中混入的并行 owner/TTL/EXPIRED/degraded 改动，不能把并行 hunk 冒充 Track B 专属变更。

## SPEC 逐项独立核对

| 核对项 | 裁决 | 真实代码与断言证据 |
| --- | --- | --- |
| live 按 B1 拆分 | **APPROVED** | `SseChatEmitter.java:339-377` 在 `identityLock` 下分配宿主；已承载 tool 的消息会推进新 assistant，tool partId 为 `host + ":tool:1"`。`MessageTurnFactAdapter.java:138-168` 的 B1 也是每个 call 独立 assistant。`IdentityTrackBLiveTest` 多工具/多 hop 对 B1 的 `messageId|partId` 集合作精确相等断言。 |
| 多工具、多 assistant、同 run 与新 run 恢复 | **APPROVED** | `SseChatEmitter.java:184-214` 从 snapshot 和 archived deltas 恢复最大序号及 streaming 宿主；`:216-280` 恢复 tool 映射。新增测试覆盖同 run、归档最大值优先、新 run 同 turn、新 turn 从 m2 开始。 |
| tool_result 独立 resultMessageId + 共享无前缀 partId | **APPROVED** | `SseChatEmitter.java:417-421` 定义 `resultMessageId=assistantMessageId+":r"`；结果帧和统一归档使用同一共享 partId。`LiveB1MessageIdentityTest.java:76-106`、`ContextFrameWiringTest` 和 `IdentityTrackBLiveTest` 精确断言 `m2:r`、共享 `m2:tool:1` 且无 `tool_result:` 前缀。 |
| 活跃消息 host→result 顺序 | **APPROVED** | `ConversationSnapshotProjector.java:573-606` 对活跃消息按 mN 和 `:r` 排序；`activeSnapshotOrdersEachResultMessageImmediatelyAfterItsHost` 以两个 start 后两个 result 的输入断言 `m2,m2:r,m3,m3:r`。排序实现的 API 质量违规另列 K3-Q1。 |
| open 文本/推理恢复 | **APPROVED** | `SseChatEmitter.java:379-415` 恢复当前 streaming 消息的 open 标志及 text/reasoning segment messageId；两个恢复用例断言 `message_end` 仍落在原 tool-host `m2`，不会错推进。 |
| Snapshot 宿主、角色与重复校验 | **APPROVED** | `ConversationSnapshotProjector.java:193-290` 校验单 assistant 单 call、消息内重复 partId、跨消息重复 call/result、单消息多 result、assistant/tool 角色、配对和模型 id 一致性；`IdentityTrackBSnapshotTest` 对各类损坏 canonical 数据均断言 `AiStateUnavailableException`。 |
| display metadata 与循环序列化 | **APPROVED** | `ConversationSnapshotProjector.java:332-430` 先复制 display map 再覆盖 canonical 身份；`:701-708` 序列化失败记录 WARN 并抛 `AiStateUnavailableException`。`B6CoreReadSideRealRedisTest.java:470-518` 覆盖循环失败关闭，`:596-625` 覆盖 AiJsonUtils 的 Long、decimal、null 展示语义。额外 display 字段测试走 fallback 路径；canonical 保留路径由 `copyMap` 代码和 canonical 固定字段断言共同覆盖。 |
| TerminalCommit canonical id 与 `-9` 其他校验 | **APPROVED** | `TerminalCommit.java:156-188` 仅精确 partId，并从 canonical metadata 同时核对 payload `id/toolCallId`；`:289-380` 仍保留角色、文本、旧消息 sameValue 等一致性检查。Track B 未放宽 pending/settlement 等其他 `-9` 条件；旧前缀兼容已删除。并行 owner/TTL hunk 不作为本项批准范围。 |
| `frontend_tool_result` | **APPROVED** | live 与 tool_result 共用身份归档，带独立 resultMessageId、共享 partId 和 toolKind；`frontend/src/types/sse.ts:973-1080` 将其纳入 message-scoped 闭集并校验完整身份；`frontend/src/stores/ai.ts:6052-6092` 保留本地终态 first-wins 并应用结果载荷。后端帧/归档及前端 delta 均有精确测试。 |
| 前端快照身份与 delta 合并 | **APPROVED** | `frontend/src/stores/ai.ts:3795-3851` 模型 id 只取 payload、partId 保留服务端身份，缺 id 跳过；`:6026-6115` 仅按 partId/非 tool entryId 合并，不再把模型 id 当 partId，也不伪造缺失 id。H10、多 assistant 和快照无前缀断言齐全。 |
| 并发取号 | **APPROVED** | `SseChatEmitter.java:339-377` 所有宿主分配及 tool 注册在 `identityLock` 内完成，重复模型 id 返回既有身份，空白 id 在归档/发帧前失败关闭。8 线程测试断言宿主和 partId 唯一且集合为 m2..m9。 |

## 既有测试证据独立核对

| 日志 | 独立读取结果 | 证据边界 |
| --- | --- | --- |
| `<WORK_ROOT>/_ai-remediation-logs/identity-b-redis-fix/green-redis-four.log` | `Tests run: 95, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`，17:08 完成；类明细 B6Batch2A 53、B6Core 21、ConversationEventKernel 10、RecoveryCoordinatorExecuteAuthority 11。 | 仅 standalone Redis 6391 的指定四类。 |
| 同目录 `green-track-b-regression.log` | `Tests run: 48, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`，17:09 完成；IdentityLive 11、IdentitySnapshot 7、LiveB1 5、SseRecovery 13、ContextFrame 12。 | 与 Track B 文件及断言相符。 |
| 同目录 `red-redis-two.log` | 74 项，7 failures + 1 error，`BUILD FAILURE`。 | 与 Redis 修复报告的修复前八项失败一致。 |
| `<WORK_ROOT>/_ai-remediation-logs/identity-b/red2-backend-fix.log` | 23 项，6 failures，`BUILD FAILURE`。 | 与 DS 边界返修六个新增用例先红一致。 |
| 同目录 `green2-backend-related-suite.log` | 195 项全绿，`BUILD SUCCESS`。 | 指定相关套件，不是全量后端。 |
| 同目录 `green2-frontend-related.log` | 8 files / 150 tests passed。 | 指定前端相关套件，不是全量前端。 |

95 项日志含负向用例预期 WARN；报告将其分类为 receipt 冲突、恢复权限/租约拒绝、序列化/解析失败等负向路径。本轮未重新连接 Redis 或复跑日志中的命令。

## 明确未覆盖范围

- 真实 Redis Cluster、多实例随机路由、滚动部署及共享存储验收：**NOT_RUN**。
- 全量后端、全量前端、其他真实 Redis 测试类、真实模型、浏览器 E2E：**NOT_RUN**。
- 本轮编译、测试、Checkstyle、IDEA Reformat/Inspect：**NOT_RUN**。既有 Maven GREEN 只证明其运行时刻和指定源码/target。
- 此前 864 项中的 5 个旧失败及其他并行失败不能宣称已修复；本批准不涉及那些失败。
- K3-Q1 返修后必须重新取得对应动态证据，不得沿用本报告列出的旧 GREEN 直接宣布返修通过。
