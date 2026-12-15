# 消息身份返修方案独立 K3.1 Pro 审查

## 结论

**CHANGES_REQUIRED**

方案选择 B1 拆分规则、模型 `toolCallId` 仅来自 canonical `MessageFact.metadata.toolCallId`、内部配对使用服务端 `partId`，方向符合 `01-领域模型与Redis生命周期.md:65-76`、`03-模型上下文与压缩规格.md:302-321` 和无旧数据兼容要求。失败正文、metadata-only、多工具/续跑及并发序号的修复方向也已列入。

当前方案仍有 3 项阻断：Snapshot/Delta 的工具结果身份没有闭合，恢复补写缺少 canonical tool 消息形状约束，两轨边界遗漏 `MessageTurnFactAdapter`。修正并复核前不得作为并行施工依据。

## 审查身份、范围与证据边界

身份自证输出：

```json
{"agentId":"agent-1836","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1836","usageModel":"kimi-code/k3.1-pro","usageTime":1797321092731}
```

审查对象为 `<REPO_ROOT>` 当前工作树，以及：

- `.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-identity-fix-plan.md`
- DS 审查 `<USER_HOME>/.kimi-code/sessions/wd_temp_38dcbf7ced2f/session_620760b8-0817-4616-8d5f-ce89b693aaa0/agents/main/tasks/agent-p2fe3b4d/output.log`
- 规格 `01-领域模型与Redis生命周期.md`、`03-模型上下文与压缩规格.md` §9、R26 与 `AGENTS.md`

本次为**静态方案与代码审查**。未修改生产/测试，未运行编译或测试，未执行 Git 写操作，未派发子 agent，未使用 CU。所有动态验证均为 **NOT_RUN**。

DS 的 RED/GREEN 日志已抽核：`red-AiControllerHistoryPayloadTest.log` 为 26 项中 4 项失败，`green-AiControllerHistoryPayloadTest-and-LiveB1MessageIdentityTest.log` 为合计 30 项通过、`BUILD SUCCESS`；隔离 POM 的源码路径指向本工作树。该证据只覆盖 history 外部 ID 修复和既有单工具身份用例，不能覆盖本方案尚未施工的 D1–D8。

## 阻断项

### K3-1：D1/D4/D8 的 Snapshot、归档 Delta 与前端合并身份仍不一致

方案 `remediation-identity-fix-plan.md:15` 规定 Snapshot 的 `tool_result` 保留 `tool_result:` 前缀；真实归档路径 `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java:1044-1050` 则直接把未加前缀的 B1 `partId` 写入 `tool_result` Delta。前端 `frontend/src/stores/ai.ts:6030-6037` 首先按精确 `partId` 合并；另一候选条件把模型 `toolCallId` 与服务端 `partId` 直接比较，完成身份分离后也不能弥补前缀差异。

消息级身份也未写全：B1 在 `backend/src/main/java/com/example/configmgr/ai/run/MessageTurnFactAdapter.java:146-150` 使用 `resultMessageId`（`mN:r`）承载 tool 消息；live `tool_result` 当前在 `SseChatEmitter.java:1049-1050` 使用 assistant `messageId`。后端 `ConversationSnapshotProjector.java:92-98` 和前端 `frontend/src/stores/ai.ts:5909-5915` 都先按 `messageId` 找消息。方案 D4 只明确 tool_call 与工具后正文的 messageId，没有明确 tool_result 的 messageId 对齐规则。

**必须修改方案：**按统一裁决明确 `tool_start`、`tool_result`、`frontend_tool_result` 在 B1、Snapshot、live frame、归档 Delta 和前端 `ToolPart` 中使用的同一服务端 `messageId/partId`，消除 `tool_result:` 前缀与未前缀键并存的现状。payload 中保留原模型 `toolCallId`，前端合并键保持服务端身份。D1 的“B1 已闭合工具 + 同 run 活跃 delta”验收必须直接断言最终只有预期消息/工具 part，且 Snapshot、frame、payload、归档与前端合并后的身份逐项相等；H10 需覆盖该精确断言。

### K3-2：D2 只规定 ID 修复，未规定补写结果的 canonical 消息形状

`RecoveryCoordinator.updateToolResult` 当前在 `backend/src/main/java/com/example/configmgr/ai/run/RecoveryCoordinator.java:1645-1653` 把缺失的 `tool_result` 插入原 assistant 消息的 `parts`。canonical B1 则在 `MessageTurnFactAdapter.java:146-150` 写入独立 `role=tool` 的 `MessageFact`，使用 `resultMessageId`、共享服务端 `partId` 和自身 `metadata.toolCallId`；`03-模型上下文与压缩规格.md:319` 要求相邻 `assistant(tool_call) → tool(tool_result)` 事实。

方案 `remediation-identity-fix-plan.md:14` 只写“复用 partId、保留 metadata”，按现有循环结构施工仍可能得到 assistant 内嵌 tool_result 的非 canonical 形状。现有 `RecoveryCoordinatorRepairCTest.java:314-321` 又把所有消息的 parts 打平后断言，无法发现角色和消息边界错误。

**必须修改方案：**明确缺失结果补写为 B1 canonical tool 消息，写清其 `messageId`、role、消息顺序、共享 `partId` 和模型 ID metadata；已有结果的更新也按 metadata 定位并保持该形状。测试夹具迁移到每消息一个 tool_call 的新 canonical 形态，断言消息角色/顺序和消息级 metadata，不能只断言打平后的 part 数量与值。模型 ID 缺失或同对 call/result 的模型 ID 不一致时按统一裁决失败关闭。

### K3-3：两轨文件边界遗漏 D3/D8 明确要修改的适配器

方案 D3 要求 `MessageTurnFactAdapter` 不覆盖已有模型 ID，D8 要求处理 `Map.of` 对空模型 ID 的 NPE；对应实现位于 `MessageTurnFactAdapter.java:136-150`。但 `remediation-identity-fix-plan.md:24-26` 的 Track A/B 文件清单均未包含该类及其测试。该文件同时被 live、B1、投影往返和恢复结算依赖，未分配 owner 会造成漏改或并行冲突。

**必须修改方案：**将 `MessageTurnFactAdapter` 及对应测试明确归入 Track A，Track B 不修改该文件。Track A 的 `RecoveryViewMapper` 与 Track B 的 `ConversationSnapshotProjector` 之间还需固定快照输入契约：外部 history `id` 使用模型 `toolCallId`，Snapshot 合并身份来自 canonical B1 `messageId/partId`，payload 提供模型 ID；不得靠 Track B 反推或 Track A 新增另一套身份映射。

## D1–D8 逐项裁决

| 项 | 裁决 | 审查意见 |
|---|---|---|
| D1 Snapshot/前端 | **CHANGES_REQUIRED** | 外部 history ID 与 UI 服务端 partId 分离的方向正确；前缀、tool_result messageId 和最终合并键须按 K3-1 补齐。`artifactParts` 的 payload 也应提供模型 ID。 |
| D2 恢复结算 | **CHANGES_REQUIRED** | 按 metadata 定位、复用匹配 call 的服务端 partId、禁止 partId 回退均正确；补写形状须按 K3-2 固定为 canonical tool 消息。 |
| D3 模型投影 | **方向批准，补验收** | call/result 输出模型 ID、内部 `completedCalls/findView` 继续按 partId、适配器不覆盖原模型 ID，符合规格。验收需覆盖 `appendToolResultPart` 与 `appendArtifactRefPart`、B1→投影→再适配往返，以及缺失/不一致模型 ID 失败关闭；相关 artifact_ref 夹具应迁到带 canonical metadata 的形态。 |
| D4 多工具/续跑 | **方向批准，受 K3-1 约束** | live 按 B1 拆成独立 assistant，工具后正文另起 assistant，是正确的唯一拆分方向。需覆盖单 assistant 多 call、多个 assistant、工具后正文、同 run/新 run 续跑、恢复最大序号，以及 tool_result 消息身份。 |
| D5 失败/空回复 | **APPROVED** | finalTurn 使用已构造且含半截正文和错误 metadata 的 `failureHistory`，可消除二参路径丢正文。验收应分别覆盖流违规失败与空回复，保留正文、reasoning 和错误字段。 |
| D6 metadata-only | **APPROVED** | `toolCallId` 仅作协议键，不作为空 assistant 的正文/metadata-only 落点；其他真实 metadata 的保留语义不变。未配对 call 不得进入模型 messages。 |
| D7 证据 | **APPROVED（施工门禁）** | 功能逻辑变化清单需覆盖帧字段、messageId/partId、metadata、模型上下文、终态去重和失败正文，并附逐类真实日志。现有 30 项 GREEN 不能外推；未执行项保持 NOT_RUN。 |
| D8 边界 | **方向批准，受 K3-1/K3-3 约束** | 缺模型 ID 走 canonical 错误、序号线程安全且恢复后单调、frontend_tool_result 各层身份一致、多 tool 不复用单消息模型 ID，方向正确。需增加并发取号唯一性/恢复单调性、空 ID、多个 call 和 frontend_tool_result 归档断言。 |

## 复审条件

方案至少完成 K3-1、K3-2、K3-3 的文字修订，并把对应精确断言写入施工验收清单后，再进行独立 K3.1 Pro 复核。本次未批准施工，也未对任何修复作动态通过声明。


---

## Scoped re-review：三阻断修订复核

### 当前结论

**DESIGN_APPROVED**

本结论针对 `remediation-identity-fix-plan.md` 当前修订稿及首次报告 K3-1～K3-3，作为当前方案的审查结论。修订稿已闭合全部三项阻断，可按既定 D1–D8、两轨边界和必测断言进入施工。

本次身份自证输出：

```json
{"agentId":"agent-1836","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1836","usageModel":"kimi-code/k3.1-pro","usageTime":1797321768153}
```

### 逐项复核

| 首次阻断 | 结果 | 修订证据 |
|---|---|---|
| K3-1：tool_result 在 B1、Snapshot、live、归档与前端身份不一致 | **已闭合** | 修订稿 `:10` 明确 tool_call 宿主为 assistant `turn:mN`，tool_result/frontend_tool_result 宿主为独立 tool 消息 `turn:mN:r`，二者共享服务端 partId 且无前缀；`:16-17` 将同一规则落到 Snapshot、live 和续跑，`:20` 覆盖 frontend_tool_result；`:32` 要求各层 messageId/partId 逐项相等且无 `tool_result:` 前缀。 |
| K3-2：恢复补写缺少独立 canonical tool 消息形状 | **已闭合** | 修订稿 `:15` 明确补写独立 `role=tool` 消息、`messageId=resultMessageId`、紧跟对应 assistant tool_call、共享服务端 partId、自身 metadata 保存原模型 ID，已有结果更新同样保持形状，并要求角色/顺序/消息级 metadata 断言；`:34` 覆盖这些精确断言及模型 ID 缺失/不一致失败关闭。 |
| K3-3：MessageTurnFactAdapter 无 Track owner、跨轨契约不完整 | **已闭合** | 修订稿 `:25` 将 `MessageTurnFactAdapter` 及对应测试归入 Track A；`:26-27` 禁止 Track B 修改该类，并固定 history 外部 ID 使用模型 toolCallId、Track B 直接读取 canonical B1 messageId/partId且不反推或新增映射。 |

### 验证边界

本次仅静态核对修订方案与首次三项阻断，未展开新的审查范围。未修改生产/测试，未运行编译或测试，未执行 Git 写操作，未使用 CU；动态验证均为 **NOT_RUN**。`DESIGN_APPROVED` 表示方案获批，施工后的功能与测试证据仍须按修订稿 `:30-36` 和既有审查流程独立验收。
