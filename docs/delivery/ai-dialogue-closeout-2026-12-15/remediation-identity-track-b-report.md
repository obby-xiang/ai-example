# Track B（消息身份修订）实施报告

- 日期：2026-12-15
- 范围：Track B（live 身份分配与 B1 拆分对齐、Snapshot 工具身份/payload 对齐、前端身份映射与合并对齐、对应测试迁移与新增）
- 声明：未执行 `git add` / `git commit` / `git push` / 任何 git 写操作；未修改 Track A 生产文件（`MessageTurnFactAdapter`、`ProjectionBuilder`、`RecoveryCoordinator`、`RecoveryViewMapper`、`ResilientChatService` 等）；未使用 Computer Use、脚本批量改写或正则替换修改生产代码；所有生产代码修改均通过 Read + Edit 工具完成。工作区存在其他人的并行未提交改动，本报告只描述 Track B 涉及的改动。

## 1. 功能逻辑变化清单

### 1.1 Live 消息身份分配（`SseChatEmitter`）

文件：`backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`

| 项 | 变更前 | 变更后 | 理由 |
|---|---|---|---|
| 身份模型 | 单一 `assistantMessageId` + `toolPartIds` 简化模型，同一 turn 所有文本、工具调用共享一个 assistant 消息号 | 线程安全身份注册表：`identityLock`、`identityResolved`、`identityTurnId`、`maxMessageSeq`、`toolCallIdentities(Map<toolCallId, ToolCallIdentity(hostMessageId, partId)>)`、`toolHostedMessages`、`textSegmentMessageId`、`reasoningSegmentMessageId` | 与 B1 拆分规则一致：每个 `tool_call` 独立 assistant 消息宿主，工具后的正文/推理归属新的 assistant 消息 |
| 工具调用宿主 | 全部工具挂在同一个 `assistantMessageId` 上 | `reserveToolIdentity(toolCallId)`：若当前 assistant 消息已承载工具（`toolHostedMessages`），推进到下一个 `turn:mN`；每个 tool call 独立 assistant 消息，`partId = messageId + ":tool:1"`；重复同 `toolCallId` 返回既有身份 | 多工具 / 多 hop 时与 canonical B1 的 `MessageFact`/`PartFact` 身份一致 |
| 工具后正文/推理 | 沿用当前 assistant 消息号 | `currentStreamMessageId()`：当前消息已承载工具时推进下一条 assistant 消息；`message_start/end` 使用 segment messageId（`textSegmentMessageId`/`reasoningSegmentMessageId`） | B1 将工具调用与后续文本拆为不同消息 |
| `tool_start` 帧 | 使用单一 assistant 消息号 | `messageId = assistant host`，`partId = 共享 partId`（无 `tool_result:` 前缀） | 与快照 canonical partId 对齐 |
| `tool_result` / `frontend_tool_result` 归档与帧 | `messageId` 为 assistant 宿主（或旧逻辑不区分结果宿主）；`partId` 带 `tool_result:` 前缀 | `messageId = resultMessageId(host)`（`turn:mN:r`）；`partId = 共享 canonical partId`（无前缀）；`frontend_tool_result` 帧新增 `kind = pending.getKind()` 对齐 tool_result payload 的 toolKind；`tool_result` 与 `frontend_tool_result` 共用 `toolResultFields(type,payload,frame)` 归档（`partKind=tool`、`role=ASSISTANT`、`toolKind`、`messageId=resultMessageId`、`partId=共享 partId`、`open=false`、`closed=true`、`replay=delta`） | 结果消息宿主与工具调用消息分离，且前端不再依赖前缀切片伪造身份 |
| `eventFieldsOf` | 每次调用 `assistantMessageId()` 可能再次推进/错位 | delta/`message_start`/`message_end`/`tool_start` 直接从 frame 的 `messageId`/`partId` 取字段；结果类走统一 `toolResultFields` | 保证帧字段与归档 delta 字段一致，避免二次分配 |
| 恢复（snapshot + archived active deltas） | 只恢复单个 `assistantMessageId` | `restoreIdentity` 从 snapshot messages 与 archived deltas 恢复最大 `mN` 序号（含 `:r`）、当前 STREAMING assistant 消息、`toolCallId -> (host,partId)` 映射、已承载工具的 assistant 消息集合；无 streaming 时从 `max+1` 分配下一 assistant 消息号（最小 `m2`）；恢复 text 时按当前 turn prefix 累加 assistant 文本并恢复 open 状态 | 同 run 恢复、新 run 同 turn 续跑、新 turn 起始编号均单调唯一 |
| 并发取号 | 无并发保护 | 所有分配在 `identityLock` 下通过 `allocateNextMessageIdLocked()` 完成 | 并发 tool start 时消息号唯一且单调 |
| 缺/空模型 `toolCallId` | 可用本地/派生值继续 | `reserveToolIdentity` 抛出 `AiStateUnavailableException("canonical tool call missing model toolCallId ...")` | 失败关闭，不生成伪造模型身份 |
| 正常路径不变项 | 文本/推理 delta 合并、`message_start/end` 语义、`pendingCard`、confirm/gate、terminal 归档等 | 保持不变；仅身份 messageId/partId 分配和 tool payload/归档字段调整 | 控制改动面 |

### 1.2 Snapshot Builder 工具身份与 payload（`ConversationSnapshotProjector`）

文件：`backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java`

| 项 | 变更前 | 变更后 | 理由 |
|---|---|---|---|
| 工具身份来源 | 从 view part / 旧 metadata 拼装，`partId` 可能带 `tool_result:` 前缀或由投影生成 | 新增 `toolModelIds(TurnFact)`：仅从 `MessageFact.metadata.toolCallId` 取模型 toolCallId，校验并返回 `partId -> model toolCallId` | 模型身份必须来自 canonical fact，不能由展示层伪造 |
| `tool_call` ViewPart | payload 为 `name\0args` 形式；`partId` 可能带投影派生值 | `partId = canonical PartFact.partId()`；payload 为 JSON `{id, toolCallId, type:"function", name, arguments}`，`id`/`toolCallId` 均为模型 toolCallId | 前端按 payload 模型 id 取业务身份，按服务端 `partId` 合并 |
| `tool_result` ViewPart | 宿主与 part 身份可能来自旧逻辑；payload 无强制模型 id | 保留 `resultMessageId` 宿主消息和共享 canonical `partId`（无前缀）；payload JSON 强制写 `id`/`toolCallId = 模型 id`，保留原 mapper 的 responseData/resultView 等字段 | 与 live `tool_result` 归档及前端合并键一致 |
| `artifact_ref` | payload / partId 无强制模型 id | payload `id`/`toolCallId = 模型 id`；ViewPart `partId = canonical partId`（无前缀） | 保持 artifact 与工具调用身份关联 |
| 同 run 活跃 delta 合并（`applyDelta`） | 工具 payload 无模型 id 补全 | 新增 `nextToolPayload`：tool 类 part 合并 JSON payload 并补 `id`/`toolCallId`（模型 id）；文本/推理逻辑不变 | H10：B1 closed tool + 同 run 活跃 delta 不重复且身份完整 |
| `applyCandidate` | 按旧键查找 | 按 `messageId` 找消息、按服务端 `partId` 找 part；B1 闭合工具与同 run 活跃 delta 在原消息/原 part 上合并 | 合并键为服务端身份，不是模型 id |
| 文字 partId | 投影派生 | 优先使用 B1 `PartFact.partId()` | 与 canonical 身份对齐 |
| 校验失败关闭 | 无严格校验 | 模型 toolCallId 缺失 → `AiStateUnavailableException`；单 assistant 消息含多个 `tool_call` → 抛错；`tool_result`/`artifact_ref` 必须独立 `role=tool` 消息且 metadata 模型 id 与配对 `tool_call` 一致，缺失/不一致/无配对 → 抛错 | 防止损坏 canonical 数据被投影成可展示的错误身份 |
| 正常路径不变项 | 消息排序/可见性、pending card、resultView 解析、其它 part 映射 | 保持不变 | 控制改动面 |

### 1.3 前端身份映射与合并

文件：`frontend/src/stores/ai.ts`（仅身份映射/合并处）、`frontend/src/types/sse.ts`（必要契约调整）

| 项 | 变更前 | 变更后 | 理由 |
|---|---|---|---|
| 快照转换 tool 身份 | `toolCallId` 优先取 `payload.id/toolCallId`，缺失时回退 `viewPart.partId`；再对 `tool_result:` 前缀切片 | `rawId = payload.toolCallId ?? payload.id`；缺失模型 id 直接 `continue`；不再以 `viewPart.partId` 伪造模型 id，不再做前缀切片；`partId` 保持服务端 `viewPart.partId` | 展示层身份必须来自模型 payload，合并键必须是服务端 partId |
| Delta 合并键 | 除 `part.partId === partId` 外，还有 `(part.kind === 'tool' && part.toolCallId === partId)` 回退 | 只按 `partId`（及非 tool 的 `entryId`）合并；移除 `toolCallId === partId` 回退 | 模型 id 与 partId 分离，避免错误合并 |
| Delta tool 模型 id | 缺失时回退 `existingTool?.toolCallId ?? partId` | 缺失且无 existing 时直接 return；只用已有 `existingTool.toolCallId` 或 payload 模型 id | 不允许生成伪造模型身份 |
| `frontend_tool_result` delta | 非消息帧，无法携带 messageId/partId 归档身份 | `frontend_tool_result` 从 `CONVERSATION_NON_MESSAGE_KINDS` 移入 `CONVERSATION_MESSAGE_SCOPED_KINDS`；从 `validNonMessagePayload` 移除该分支 | 后端 `frontend_tool_result` 归档 delta 携带 `messageId/partId/open/closed/replay`，旧校验会拒绝导致前端无法消费；这是超出用户列举文件的必要修改（见第 2 节说明） |
| `frontend_tool_result` 本地终态 | 结果覆盖状态 | 保留已有本地终态 first-wins（`failed/rejected/blocked/succeeded/expired/cancelled/unknown/skipped`）；结果类 delta（`tool_result`/`frontend_tool_result`）额外调用 `applyConversationToolResultPayload(next,payload,'')` 保留 outcome/resultView/userText 等字段 | 不丢失后端结果载荷与前端终态 |
| 正常路径不变项 | 文本/推理 part 合并、非 tool part entryId 合并、其它 store 行为 | 保持不变 | 控制改动面 |

### 1.4 错误 / 失败出口变化

- Live：缺/空模型 `toolCallId` → `reserveToolIdentity` 抛 `AiStateUnavailableException`，不写归档、不发伪造身份帧（覆盖 `IdentityTrackBLiveTest.missingModelToolCallIdFailsClosedWithoutArchiveOrFrame`）。
- Snapshot：canonical 模型 id 缺失、`tool_result`/`artifact_ref` 无配对或 metadata 模型 id 不一致、单 assistant 消息多 `tool_call`、`tool_call` 非 assistant 消息、重复 `partId`、单消息多 result → 抛 `AiStateUnavailableException`，投影失败关闭（覆盖 `IdentityTrackBSnapshotTest` 相关用例；DS 返修补齐角色/重复/多 result 校验）。
- TerminalCommit：Lua 工具 part 匹配删除旧 `tool_result:` 前缀兼容，仅精确 partId 相等；旧前缀不再被接受，fail-closed。
- 前端：缺失模型 id 不再伪造为 `partId`，快照转换跳过该 part，delta 合并直接 return。

### 1.5 测试夹具 / 期望迁移

- 新增 `IdentityTrackBLiveTest`（原 9 + DS 返修 2 = 11 tests）：多工具 + 工具后正文与 B1 adapter 对齐；多 assistant hops；同 run 恢复 snapshot max；归档 max 优先；新 run 同 turn 续跑；新 turn 从 m2 开始；8 线程并发取号唯一 m2..m9；`frontend_tool_result` 帧/payload/归档精确身份；缺模型 id 失败关闭；恢复 open text/reasoning 关闭原 tool-host streaming message。
- 新增 `IdentityTrackBSnapshotTest`（原 4 + DS 返修 3 = 7 tests）：canonical B1 `tool_call`/`tool_result`/`artifact_ref` 身份 + payload 模型 id + 同 run active deltas；B1 closed tool + `applyCandidate` 按 `partId` 合并；缺失/不匹配模型 id 失败关闭；单 assistant 多 `tool_call` 失败关闭；非 assistant `tool_call`/重复 partId/单消息多 result 失败关闭；活跃 Snapshot 按 host→result 排序。
- 新增 `frontend/tests/identity-track-b.spec.ts`（4 tests）：快照转换无前缀/服务端 partId；H10 B1 closed tool + 同 run delta 合并；多 assistant payload 模型 id 对齐；`frontend_tool_result` delta merge。
- 修改 `LiveB1MessageIdentityTest`：`tool_result` 归档 `messageId` 期望改为 `TURN_ID + ":m2:r"`，非 `tool_result` 仍 `m2`；DS 返修补 TerminalCommit 脚本不含旧前缀兼容断言（共 5 tests）。
- 修改 `ContextFrameWiringTest`：`tool_result` 归档 `messageId` 期望改为 `ASSISTANT_MESSAGE_ID + ":r"`。
- 修改 `B6Batch2ARealRedisTest`：`terminalKernelMapsToolResultAndArtifactRefThroughMapperAndResolver` 夹具改为 canonical 独立 `role=tool` 消息 / 共享 partId / metadata `toolCallId`，断言 JSON payload 与无前缀 partId；`terminalCommitPreservesEmptyMessagePartsThroughLuaEncodingAndReplay` 夹具改为 3 条 canonical 消息（m1 空 parts、m2 tool_call、m2:r tool）并更新断言。
- 修改 `B6CoreReadSideRealRedisTest`：`toolStartOpenPartPayloadSurvivesProjectionAndSnapshotJsonRoundTrip`（原 empty payload）改为断言 active tool payload 含 `id`/`toolCallId` 并 round-trip。
- 修改 `RecoveryCoordinatorDecisionConflictTest`（2 处）：补上一会话 degraded 构造函数迁移遗漏的 `, false` 参数（属于 Track A 测试编译迁移，但为全量 `test-compile` 必过；非 Track B 生产逻辑）。

### 1.6 DS 复审后边界闭合返修（2026-12-15）

| 项 | 变更前 | 变更后 | 修改理由 | 正常路径不变项 | 直接测试证据 |
|---|---|---|---|---|---|
| Snapshot canonical 校验 | 仅校验单 assistant 单 `tool_call`、结果/artifact 独立 tool 消息、模型 id 配对；未校验 `tool_call` 角色、重复 partId、单消息多结果 | `tool_call` 必须位于 `role=assistant` 消息（大小写不敏感）；同消息重复 `partId` 失败关闭；跨消息重复 `tool_call`/结果 `partId` 失败关闭；单消息 `tool_call` >1 或 `tool_result`+`artifact_ref` >1 失败关闭 | canonical 损坏数据不得被投影成可展示身份 | 合法 canonical 消息映射、payload 格式、活跃 delta 合并不变 | `IdentityTrackBSnapshotTest.projectorFailsClosedWhenToolCallIsNotAssistant`、`projectorFailsClosedOnDuplicatePartIdOrMultipleToolResults` |
| 活跃 Snapshot 多工具消息顺序 | `mergeActiveEvents` 按 delta 首次出现顺序建消息；两个 `tool_start` 先于两个 `tool_result` 时为 `m2,m3,m2:r,m3:r` | 活跃消息按消息序号排序，同序号宿主先于 `:r` 结果，输出 `m2,m2:r,m3,m3:r`，每个 resultMessage 紧跟其 host；身份/合并键与幂等合并不变 | 与 B1 canonical 相邻 `assistant → tool` 消息次序一致 | 已完成 B1 消息顺序、工具 partId/payload 模型 id、`applyCandidate` 按 `partId` 幂等合并不变 | `IdentityTrackBSnapshotTest.activeSnapshotOrdersEachResultMessageImmediatelyAfterItsHost` |
| 恢复 open 文本/推理 segment 与 messageBoundary(end) | `restorePart` 只恢复 started 标志，不回填 `textSegmentMessageId`/`reasoningSegmentMessageId`；若恢复的 STREAMING assistant 消息同时承载 tool，`messageBoundary("end")` 会经 `currentStreamMessageId()` 错推进到下一条消息 | 恢复当前 streaming 消息的 text/reasoning 时同步回填 `textSegmentMessageId`/`reasoningSegmentMessageId`；`message_end` 关闭原 streaming message，不推进 | 修复恢复后混合 tool-host 消息边界错位 | 非 tool-host 恢复、`transcriptFullText`、后续新消息编号不变 | `IdentityTrackBLiveTest.restoredOpenTextOnToolHostedStreamingMessageEndsOnOriginalMessage`、`restoredOpenReasoningOnToolHostedStreamingMessageEndsOnOriginalMessage` |
| TerminalCommit 工具 part 匹配 | Lua `hasPart` 接受 `prefix = 'tool_result:'` 兼容读取，允许匹配带旧前缀的视图 part | 删除 `prefix` 参数与兼容分支，仅精确比较 `part.partId == canonical partId`；非法 `tool_result:` 前缀不再匹配，fail-closed；`artifact_ref` 仍接受精确 `artifact_ref` 或精确共享 `tool_result` partId | 当前未上线无旧兼容，遵守“删除旧兼容”红线 | 精确 partId 匹配成功路径、其它 Lua 校验逻辑不变 | `LiveB1MessageIdentityTest.terminalCommitScriptRejectsLegacyToolResultPrefix`（静态断言脚本不含 `'tool_result:'`/`prefix` 且为精确相等匹配） |

## 2. 修改文件列表

### 生产代码
1. `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
2. `backend/src/main/java/com/example/configmgr/ai/run/ConversationSnapshotProjector.java`
3. `frontend/src/stores/ai.ts`（仅身份映射/合并处）
4. `frontend/src/types/sse.ts`（**超出用户列举文件清单的必要修改**：`frontend_tool_result` 归档 delta 需带 `messageId/partId/open/closed/replay`，若仍归入 `CONVERSATION_NON_MESSAGE_KINDS`，`toConversationDelta` 会拒绝后端合法归档导致前端无法消费；故移入 `CONVERSATION_MESSAGE_SCOPED_KINDS` 并从 `validNonMessagePayload` 移除对应分支）
5. `backend/src/main/java/com/example/configmgr/ai/run/TerminalCommit.java`（DS 返修：删除 Lua `hasPart` 旧 `tool_result:` 前缀兼容读取）

### 测试代码
6. `backend/src/test/java/com/example/configmgr/ai/run/IdentityTrackBLiveTest.java`（新增；DS 返修补 2 个恢复边界测试，共 11 tests）
7. `backend/src/test/java/com/example/configmgr/ai/run/IdentityTrackBSnapshotTest.java`（新增；DS 返修补 3 个校验/顺序测试，共 7 tests）
8. `frontend/tests/identity-track-b.spec.ts`（新增）
9. `backend/src/test/java/com/example/configmgr/ai/run/LiveB1MessageIdentityTest.java`（修改；DS 返修补 1 个 TerminalCommit 脚本断言测试，共 5 tests）
10. `backend/src/test/java/com/example/configmgr/ai/run/ContextFrameWiringTest.java`（修改）
11. `backend/src/test/java/com/example/configmgr/ai/run/B6Batch2ARealRedisTest.java`（修改夹具/断言）
12. `backend/src/test/java/com/example/configmgr/ai/run/B6CoreReadSideRealRedisTest.java`（修改夹具/断言）
13. `backend/src/test/java/com/example/configmgr/ai/run/RecoveryCoordinatorDecisionConflictTest.java`（修改，见 1.5 说明）

## 3. RED / GREEN 证据

日志目录：`<WORK_ROOT>/_ai-remediation-logs/identity-b/`

### RED（旧基线对照）
- 后端旧基线：从 `<WORK_ROOT>/_ai-remediation-targets/identity/classes`（15:40 编译的 Track B 前版本，`SseChatEmitter`/`ConversationSnapshotProjector` 及其内部类）复制到 `/tmp/tb-red-old`，首置 classpath 运行两个新测试类：
  - 命令：
    ```bash
    cd <REPO_ROOT>/backend
    CP=$(cat target/cp.txt)
    LAUNCHER="<USER_HOME>/.m2/repository/org/junit/platform/junit-platform-launcher/1.12.2/junit-platform-launcher-1.12.2.jar"
    OLD=$(cygpath -w /tmp/tb-red-old)
    java -cp "<WORK_ROOT>/_ai-remediation-targets/degraded-renewal/runner;$OLD;<WORK_ROOT>/_ai-remediation-targets/identity-b/classes;<WORK_ROOT>/_ai-remediation-targets/identity-b/test-classes;$CP;$LAUNCHER" RunTests \
      "com.example.configmgr.ai.run.IdentityTrackBLiveTest" \
      "com.example.configmgr.ai.run.IdentityTrackBSnapshotTest"
    ```
  - 日志：`red-backend-old-baseline.log`
  - 结果：**13 tests found, 1 successful, 12 failed**（唯一通过的是 `IdentityTrackBSnapshotTest.projectorFailsClosedOnMultipleToolCallsInSingleAssistantMessage`，旧实现也以失败关闭方式通过该断言；其余 12 个按新身份/合并/恢复/失败关闭语义失败）。
  - 说明：更早一次对 `degraded-renewal/classes` 的 RED 日志（曾记录 11 failed）已被后续重跑覆盖，且该目录后被并行构建刷新为包含 Track B 实现，不能作为可靠 RED；以上 `red-backend-old-baseline.log` 使用 15:40 的旧类可复核重放。
- 前端 RED：`red-frontend.log`，`frontend/tests/identity-track-b.spec.ts` **4 tests | 1 failed**；失败用例为 `frontend_tool_result Delta 以 resultMessageId/共享 partId 合并到独立工具消息宿主`（旧 `toConversationDelta` 拒绝带身份的 `frontend_tool_result`，`applyConversationDelta` 返回 false）；其余 3 个在旧基线已通过。

### GREEN（当前实现）
- 后端整合目标测试：`green-backend-final.log`
  - 命令（独立 target `<WORK_ROOT>/_ai-remediation-targets/identity-b`）：
    ```bash
    cd "<WORK_ROOT>/_ai-remediation-targets/identity-b"
    "<IDEA_MAVEN>" -o \
      -s "<REPO_ROOT>/backend/maven-settings.xml" \
      -Dtest=IdentityTrackBLiveTest,IdentityTrackBSnapshotTest,LiveB1MessageIdentityTest,SseChatEmitterRecoveryTest,ContextFrameWiringTest test
    ```
  - 结果：**42 tests, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS**（`IdentityTrackBLiveTest` 9、`IdentityTrackBSnapshotTest` 4、`LiveB1MessageIdentityTest` 4、`SseChatEmitterRecoveryTest` 13、`ContextFrameWiringTest` 12）。
- 全量编译：`full-test-compile2.log`（`test-compile` BUILD SUCCESS，779 test source files）。
- 相关后端回归：`green-backend-related-suite.log`，188 tests, 0 fail（包含上述 5 类及 gate / B7 / snapshot / artifact 相关类）。
- 所有引用 `SseChatEmitter` 的测试类：`green-backend-emitter-tests.log`，864 tests，**5 failures**：
  - `ConfirmGateWiringTest.legacyTimeoutRecordsAreStillSettledAsNotExecuted`
  - `ConvergeMemoryToolCallStatesTest.precheckFailedEntryIsTerminalWithGateOutcome`
  - `CreateEntryHitlProtectionTest.confirmRequestPassesCompleteEditedInputToGate`
  - `CreateEntryHitlProtectionTest.tamperedPendingExportDraftIsRejectedWithoutLaunch`
  - `DefinitionFormResumeParkTest.submittedSelectionThenRejectedFilterKeepsTerminalPairing`
  - 隔离验证：用 15:40 旧版 `SseChatEmitter`/`ConversationSnapshotProjector` 类覆盖运行同样 5 个方法，日志 `check-unrelated-with-pristine-old.log` 结果为 **5 tests found, 0 successful, 5 failed**，与本 Track B 改动无关（既有失败）。
- 前端：
  - `green-frontend-track-b.log`：`identity-track-b.spec.ts` 4/4 pass。
  - `green-frontend-related.log`：8 个相关 spec 文件 **149 tests passed**（`identity-track-b`、`b6-batch2b-store`、`b6-batch2b-api`、`b6-frontend-review-fix`、`b6-frontend-timing-fix`、`frontend-tool-result-terminal`、`parts-reducer`、`tool-outcome-envelope`）。
  - `frontend-typecheck.log`：`npx vue-tsc --noEmit` exit 0。

### DS 返修 RED / GREEN（边界闭合）

- 返修 RED：先只改测试，执行
  ```bash
  cd "<WORK_ROOT>/_ai-remediation-targets/identity-b"
  "<IDEA_MAVEN>" -o \
    -s "<REPO_ROOT>/backend/maven-settings.xml" \
    -Dtest=IdentityTrackBLiveTest,IdentityTrackBSnapshotTest,LiveB1MessageIdentityTest test
  ```
  - 日志：`red2-backend-fix.log`
  - 结果：**23 tests, 6 failures**，全部 6 个新增用例失败（`projectorFailsClosedWhenToolCallIsNotAssistant`、`projectorFailsClosedOnDuplicatePartIdOrMultipleToolResults`、`activeSnapshotOrdersEachResultMessageImmediatelyAfterItsHost`、`restoredOpenTextOnToolHostedStreamingMessageEndsOnOriginalMessage`、`restoredOpenReasoningOnToolHostedStreamingMessageEndsOnOriginalMessage`、`terminalCommitScriptRejectsLegacyToolResultPrefix`）。
- 返修 GREEN：
  - `green2-backend-targeted.log`：23 tests, 0 failures, BUILD SUCCESS。
  - `green2-backend-final.log`（Track B 5 类同命令）：**48 tests, 0 failures, BUILD SUCCESS**（`IdentityTrackBLiveTest` 11、`IdentityTrackBSnapshotTest` 7、`LiveB1MessageIdentityTest` 5、`SseChatEmitterRecoveryTest` 13、`ContextFrameWiringTest` 12）。
  - `green2-backend-related-suite.log`（原 21 类相关回归同命令）：**195 tests, 0 failures, BUILD SUCCESS**（原 188 为返修前记录）。
  - `green2-frontend-related.log`：8 个相关 spec 文件 **150 tests passed**（`Test Files 8 passed`；原 149 为返修前记录）；`frontend-typecheck2.log`：`npx vue-tsc --noEmit` exit 0（未改前端生产代码，按要求重跑）。
  - 返修过程中工作区并行改动 `ContextSummaryClient.java` 曾短时导致 Maven 编译失败（非本任务文件，未修改），随后并行方修复，最终 Maven 命令全绿。

## 4. 未执行（NOT_RUN）与边界

- 真实 Redis / Cluster 测试未执行（`B6Batch2ARealRedisTest`、`B6CoreReadSideRealRedisTest`、`ConversationEventKernelRealRedisTest` 等）：本环境无隔离 Redis 端口且禁止使用共享 6379，仅完成编译与夹具/断言更新。
- 未运行全量后端测试套件（仅全量 `test-compile` + 相关类 / emitter 相关类）；未运行真实模型 / 浏览器 E2E；未运行全量前端测试（仅 8 个相关 spec + `vue-tsc --noEmit`）。
- 工作区存在大量并行未提交改动；上述测试日志仅反映运行时刻的 `identity-b` target 与相关前端 spec 结果。
