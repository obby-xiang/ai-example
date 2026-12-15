# live/B1 消息身份返修方案（K3 修订稿）

审查证据：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-identity-ds-review.md` 与首次独立 K3 `remediation-identity-fix-k3-review.md`。原方案要求 live/B1/fallback 身份同源、partId 服务端生成且与模型 toolCallId 分离。

## 统一裁决

1. 模型 toolCallId 只从 canonical `MessageFact.metadata.toolCallId` 恢复；内部匹配和配对只用服务端 partId。项目未上线，不保留“缺失 metadata 时把 partId 当模型 toolCallId”的旧数据兼容；canonical tool 消息缺模型 id 或同对 call/result id 不一致必须失败关闭。
2. B1 的多 tool assistant 拆分规则是 canonical：每个 tool_call 使用独立 assistant message，工具后的正文另起 assistant message。live 必须按同一规则推进 messageId/partId，不能把多工具和同 run 续跑都塞入 `m2`。
3. history 外部 id 与 UI ViewPart partId 是两种身份：history/tool payload 使用原模型 toolCallId；Snapshot/归档 Delta/前端合并键使用服务端 partId。
4. tool_call 的 canonical 宿主是 assistant `turn:mN`；tool_result/frontend_tool_result 的 canonical 宿主是独立 tool 消息 `turn:mN:r`。二者共享同一个服务端 tool partId（如 `turn:mN:tool:1`），**不添加 `tool_result:` 或其他前缀**。B1、Snapshot、live frame、归档 Delta、前端 ToolPart 必须逐项使用同一 messageId/partId，payload 保留原模型 toolCallId。

## 必须修复

- **D3 模型投影**：`ProjectionBuilder` 输出给模型的 call/response id 取 metadata.toolCallId；内部 completedCalls/findView 仍按 partId。`MessageTurnFactAdapter` 不覆盖已有模型 id；B1→投影→再适配往返保持原模型 id。覆盖 tool_result 与 artifact_ref。
- **D2 恢复结算**：`RecoveryCoordinator` 按 metadata.toolCallId 定位目标 tool_call/tool_result。缺失结果必须补写 canonical 独立 `role=tool` 消息：`messageId=resultMessageId`、紧跟对应 assistant tool_call、共享该 call 的服务端 partId、自身 metadata.toolCallId=原模型 id；不得把 tool_result 内嵌 assistant。已有结果更新同样保持该形状。测试断言角色/顺序/消息级 metadata，不只打平 parts。
- **D1 快照与前端**：`ConversationSnapshotProjector` 按 B1 原样保留 tool_call 的 assistant messageId 与 tool_result 的 resultMessageId，ViewPart.partId 使用二者共享的 B1 partId且无前缀，payload 提供模型 toolCallId；前端转换/合并优先使用 payload 的模型 id作为业务 toolCallId，以服务端 messageId/partId作为合并键。artifactParts同样提供模型 id。
- **D4 多工具/多 assistant/同 run 续跑**：live 按 B1 拆分规则为每个 tool_call 和工具后的新正文段分配对应 messageId；tool_result使用对应 resultMessageId；partId编号与B1一致，恢复时从归档最大序号继续。覆盖多 tool、多 assistant、同 run 续跑和新 run 续跑。
- **D5 失败/空回复**：终态 finalTurn 使用已构造、包含 finalText/assistantContent 与错误 metadata 的 failureHistory，不能因 2 参 fallback 丢掉半截正文。
- **D6 metadata-only**：`ProjectionBuilder` 不把协议键 toolCallId 当作产生空 assistant 消息的有效正文/metadata 依据；未配对 tool_call 不得因此进入模型上下文。
- **D8 边界**：模型 id 缺失按 canonical 错误处理，不允许 Map.of NPE 或静默伪造；live part 序号使用线程安全且恢复后单调的分配；frontend_tool_result 的 frame/payload/归档身份与tool_result一致；多 tool 不得从消息级单一 metadata 错配其他 call。
- **D7 证据**：施工报告补齐所有功能逻辑变化（帧字段、messageId/partId、metadata、模型上下文、终态去重、失败正文）及每类真实日志。未执行项继续 NOT_RUN。

## 并行施工边界

- Track A（原施工者）：`MessageTurnFactAdapter`、`ProjectionBuilder`、`RecoveryCoordinator`、`RecoveryViewMapper`、`ResilientChatService` 及对应测试，负责 D2/D3/D5/D6、canonical tool消息形状和 history 外部 id。
- Track B：`SseChatEmitter`、`ConversationSnapshotProjector`、前端 `ai.ts` 仅身份映射处及对应测试，负责 D1/D4/D8 live/快照/前端；不得修改 Track A 文件。
- 固定跨轨契约：Track A 的 history 外部 `id`=模型 toolCallId；Track B 从 canonical B1 读取 messageId/partId，不反推、不新增映射。Track B 不修改 MessageTurnFactAdapter。
- 两组必须先写失败测试，使用各自独立 Maven target；共享报告按文件追加，Git 不并行。最终按同一组审查。

## 必测精确断言

- B1 已闭合工具 + 同 run 活跃 delta：最终只有预期消息/工具 part，Snapshot、frame、payload、归档及前端合并后的 messageId/partId逐项相等，无 `tool_result:` 前缀。
- 单 assistant 多 call、多个 assistant、工具后正文、同 run/新 run 续跑、恢复最大序号、tool_result独立消息身份。
- 恢复补写的角色/顺序/messageId/partId/metadata；模型 id 缺失或不一致失败关闭。
- 并发取号唯一、恢复单调、空 ID、多个 call、frontend_tool_result归档一致。
- H10、多工具/多 assistant、失败正文和 metadata-only；不能用单工具单 assistant 测试代替。
