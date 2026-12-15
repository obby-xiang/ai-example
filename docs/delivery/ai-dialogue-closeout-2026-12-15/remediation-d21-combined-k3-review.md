# D21 协议前后端联合独立 K3.1 Pro 终审

## 结论

| 维度 | verdict |
| --- | --- |
| SPEC | **CHANGES_REQUIRED** |
| QUALITY | **CHANGES_REQUIRED** |
| 联合最终结论 | **CHANGES_REQUIRED** |

当前主要协议信封与前端严格解析已经落地，但 `unresolvedEnding` 在 archive 恢复失败、head 可返回正版本时绕开统一未知终态规则，形成缺少 `unconfirmed=true` 的 error wire。指定后端 DS 复审批准文件缺失，后端 final diff/stat 还漏掉报告声明修改且被 67 项套件实际执行的 `SseChatEmitterRecoveryTest`。上述事项关闭前不能批准联合真实 wire 闭环。

## 身份、仓库与审查方式

身份自证原样输出：

```json
{"agentId":"agent-1846","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1846","usageModel":"kimi-code/k3.1-pro","usageTime":1797327585543}
```

`agentId` / `usageAgentId`、`modelAlias` / `usageModel` 均与任务要求一致，`usageTime` 已核验为本次审查时点。

- 实际审查仓库：`<repo>`，HEAD 为 `25d259e1c8c0a37f3cc1e3c462f17b38c40c5cee`。
- 审查依据：联合 brief、批准方案及 `DESIGN_APPROVED`、前后端施工报告、前端 DS 审查、后端 final diff/stat、前端 pure 包说明/diff/stat、当前源码与指定日志。
- 本次为**只读静态审查与既有日志核对**。未运行测试、编译、服务或浏览器，未修改生产/测试，未执行 Git 写操作，未派发子 agent，未使用 CU。 reviewer 自主动态验证均为 `NOT_RUN`。

## 阻断问题

### 1. SPEC：`unresolvedEnding` 在恢复失败 + 正数 head 下漏发 `unconfirmed=true`

`SseChatEmitter.emitTerminal` 已用完整条件计算未知状态：archive 未配置、恢复未成功、已有 archive failure 或 version 非正数均进入 `sequenceUnknown`，随后经 `canonicalTerminalFrame` 补齐 `unconfirmed=true`，见 `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java:1084-1136`。

但另一个被批准方案明确纳入的终帧出口 `unresolvedEnding` 只判断 `version <= 0`：

- `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java:1013-1030` 直接调用 `resolveVersionForProtocol()`，仅在海版本非正数时补 `unconfirmed`，随后 `deliverOnly`；
- 该路径没有检查 `isArchiveConfigured()`、`archiveStateRecovered` 或 `archiveFailurePending`，也没有复用 `canonicalTerminalFrame`。

静态可复现路径：令 `projector.project()` 抛 `AiStateUnavailableException`，令 `events.head()` 返回 version=6。构造 emitter 后恢复状态为 false，调用 `unresolvedEnding(...)` 将交付 `type=error, version=6`，却没有 `unconfirmed=true`。同一状态下，`error()` 经 `emitTerminal` 会交付 `unconfirmed=true, version=6`，心跳则被抑制。两个终帧出口因此对同一未知状态给出不同 wire 语义，违反批准方案第 22 行及 K3 批准报告关于恢复失败、零版本和未知终态的统一规则。

现有测试没有覆盖该组合：`backend/src/test/java/com/example/configmgr/ai/run/D21ProtocolBackendTest.java:204-214` 只验证健康状态下的 unresolved；`:217-270` 的恢复失败用例使用 `error()` / `doneWithOutcome()`，未调用 `unresolvedEnding()`。因此 8 项及 67 项 GREEN 不能覆盖此缺口。

**关闭要求：**让 unresolved 出口使用与 `emitTerminal` 相同的 `sequenceUnknown` 判定和 canonical 归一化；补充 archive 缺失、恢复失败 + 正数 head、恢复/head 同失败的实际 FrameWire 断言，并复跑 D21 与直接 emitter 套件。

### 2. QUALITY：brief 指定的后端独立 DS 复审批准文件不存在

brief 指定：

`<repo>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-d21-backend-ds-rereview.md`

本次开始证据核对及最终复核时，该路径均返回 `does not exist`，目录检索也未发现同名后端 DS 复审报告。因此无法确认后端施工完成后所需的独立 DS 审查及批准已经发生。施工报告中的“DS 审后返修”自述不能替代独立审查产物。

前端指定 DS 输出为 `CHANGES_REQUIRED`，其中“当时后端未实现”和“Track B hunk 未归属”两项事实阻断已分别由后续后端实现及 pure 包处理；该前端报告不构成后端 DS 批准。

**关闭要求：**在上述协议缺口修复后，提供针对最终后端内容的独立 DS 复审及明确批准，再进入 K3 终审。

### 3. QUALITY：后端 final diff/stat 缺少实际测试文件，67 项证据无法由包独立复现

后端报告 `remediation-d21-protocol-backend-report.md:56` 将 `SseChatEmitterRecoveryTest.java` 列为本批修改文件，`:96` 又明确说完整 stat 应含 3 个生产文件、7 个测试文件及报告共 11 项。

实际 `review-packages/remediation-d21-backend-final.stat:1-11` 只有 8 个 tracked 文件加单独列出的新 `D21ProtocolBackendTest.java`，共 9 项；其中没有 `SseChatEmitterRecoveryTest.java` 和施工报告。当前 Git 状态显示 `SseChatEmitterRecoveryTest.java` 为未跟踪文件，final diff 也未收录它。

同时，`green-d21-suite.log` 明确执行了该类 13 项测试并计入 67 项总数。以 HEAD + final diff 重建审查包时，该类不存在，无法复现报告的 67 项范围。

**关闭要求：**确认该文件的 D21 或并行归属；若属于本批，将其完整纳入 final diff/stat 和对应报告；若属于并行批，提供能覆盖最终集成内容的完整包与对应证据，修正本批文件清单及可复现口径。

另需同步前端报告副本：`remediation-d21-frontend-pure-package.md:9` 声称 `review-packages/remediation-d21-protocol-frontend-report.md` 存在，但该仓内路径实际不存在。更新版报告位于 `<d21-frontend-pure-root>/remediation-d21-protocol-frontend-report.md`，其中已补 Track B 和 helper 默认值披露；仓内 brief 指向的根目录报告仍是较早版本。应使最终交付路径与报告内容一致。

## 已核实的 SPEC 正向项

### 后端 canonical 与实际 emitter wire

- `ConversationDelta.java:34-38` 与 `ConversationViewSnapshot.java:33-37` 均以只读 `tabId()` 固定返回 null，并同时使用 `@JsonProperty("tabId")` 和 `@JsonInclude(ALWAYS)`；record 构造签名未为 tabId 增加组件。
- `D21ProtocolBackendTest.java:43-111` 使用真实 `AiJsonUtils.OBJECT_MAPPER` 检查 Delta/Snapshot JSON 中 tabId 显式为 null，并覆盖 Snapshot 全字段、ViewMessage/ViewPart/ViewPendingCard、嵌套 metadata 和 degraded 的完整往返相等。
- `/chat` 普通帧在 `SseChatEmitter.java:1054-1060` 使用真实 `AppendResult.version`，拒绝非正 eventSeq/version；`RedisConversationEventStore.java:901-919` 证明该 version 来自 append 脚本结果，append 不推进版本。
- 恢复路径在 `SseChatEmitter.java:179-186` 保存 Snapshot.version；`resolveVersionForProtocol` 在 `:1151-1167` 仅缓存已确认值或读取轻量 `events.head`，未新增 facts/project 全量读取。
- `eventFieldsOf` 在 `:1242-1247` 从 canonical Delta payload 删除 `conversationId/version/tabId`，避免 payload 第二版本事实。
- 普通业务帧 archive/版本失败关闭见 `:1044-1067`；心跳 archive 未恢复直接抑制、版本非正数抑制见 `:716-732`。
- `emitTerminal` 的未知 done 转 error、未知 error 的 `unconfirmed` 与重试 canonical 比较见 `:1084-1149`；这部分与现有测试一致，但 unresolved 出口仍有上述例外。
- 后端直接测试通过真实 `SseChatEmitter` + `FrameWire` + `AiJsonUtils` 检查实际 JSON，不是测试内手工 Map 添加协议字段。其协作者为 mock，证据等级为生产出口的单元级 wire 验证。

### 前端严格解析

- `frontend/src/types/sse.ts:650-689` 要求 `/chat` 每帧具有自有 `tabId` 且值严格为 null，`conversationId` 为非空原始字符串，`version` 为有限整数；缺失、非 null tabId、字符串/非整数/非有限 version 均返回 null。
- 唯一零版本例外在 `:671` 精确限定为 `type === 'error' && unconfirmed === true && version === 0`；`done + unconfirmed + version=0`、普通帧/heartbeat 零版本均拒绝。
- canonical Snapshot 在 `:931-970`、Delta 在 `:1021-1080` 同样强制 tabId 存在且为 null，返回对象显式保留 `tabId:null`，没有生产解析器默认补值。
- D21 前端 payload 是测试函数构造后经真实 `parseSseFrame`、`toConversationSnapshot`、`parseConversationDeltaPayload` 解析，证明前端解析规则；后端字段的实际产生证据来自上述后端 emitter/mapper 测试。前端手工 payload 未被当作后端真实输出证据。

## pure 包归属与 helper 审查

- `pure-d21-frontend.stat` 为 51 文件，生产 diff 仅含 `types/sse.ts` 的 D21 字段与严格解析 hunk。
- 对工作区 `types/sse.ts` 与 `<d21-frontend-pure-root>/d21-only/frontend/src/types/sse.ts` 做只读比较，差异仅为 Track B 的 `frontend_tool_result` 归类及 `toolCallId` 校验三处；pure diff 不含 `frontend_tool_result`，确认该并行 hunk 已剔除。
- pure diff 不含并行 S-03 retry 测试；`ai-panel-session-expiry.spec.ts` 仅剩 D21 `handleFrame` 字段补全。说明中列出的其他并行/未跟踪文件未进入 pure 包。
- `d21-wire-fixture.ts`、`d21-wire-store-fixture.ts`、`d21-wire-parts-fixture.ts` 与 `aie2e-helpers.ts#frame` 仅为直接 store/parts 单测注入默认基础字段；生产 `frontend/src` 未引用这些 helper。
- 默认值已在 pure 包说明 `:68-74` 和仓外更新版前端报告 `:18-22` 明确披露，真实 SSE/API 原始载荷仍显式携带协议字段。该 helper 口径可接受，不能宣称全部测试 fixture 无默认值。
- pure 包独立 typecheck/测试为 `NOT_RUN`；现有前端 GREEN 来自实际工作区，不能改写为 pure 包独立复跑通过。

## 既有测试证据核对

| 证据 | 日志实际结果 | 本次采用边界 |
| --- | --- | --- |
| 后端 RED `red-d21-backend.log` | 8 found / 5 successful / 3 failed | RED 成立，失败对应未知终帧幂等与恢复失败心跳 |
| 后端 `green-d21-maven.log` | D21 8 tests，0 failure/error，BUILD SUCCESS | 生产 423 source files 编译，测试 786 source files 编译；独立 target 排除 7 个不相关测试源文件 |
| 后端 `green-d21-suite.log` | 9 类共 67 tests，0 failure/error，BUILD SUCCESS | 12+8+11+7+5+2+3+13+6=67；未覆盖本次发现的 unresolved 故障组合 |
| 前端 RED `red-d21.spec.log` | 30 tests：17 failed / 13 passed | RED 成立 |
| 前端 `green-d21-first.log` | 30/30 passed | D21 直接解析 GREEN |
| `related-all-final.log` | 70 files / 898 tests passed；含 30、13、25、36 | 工作区相关集合 GREEN，非全量、非 pure 独立复跑 |
| `canonical-related2.log` | 26 files / 190 tests passed | canonical 相关集合 GREEN |
| `raw-sse-fixed.log` | 4 files / 23 tests passed | 指定 raw SSE fixture 集合 GREEN |
| `typecheck-final2.log` | 仅 npm script 头与 `vue-tsc --noEmit`，无错误输出、无显式 exit code 文本 | `EXIT 0` 来自施工报告；本 reviewer 未复跑，不将其扩大为独立退出码证明 |

后端 target `<d21-backend-target>/pom.xml:201-209` 确实施工报告所述 7 个 `testExclude`。因此全量后端测试不能记为通过。

以下均为 **NOT_RUN**：真实浏览器/HAR、完整 D21 验收、前后端全量测试、pure 包独立复跑、真实 Redis / Redis Cluster、真实模型 / E2E。联合结论不外推这些范围。

## 联合 wire 裁决与复审条件

canonical Delta/Snapshot、普通 `/chat` 帧、heartbeat、AppendResult/restore/head 版本来源、payload 去重及前端严格规则之间已形成主要单元级协议链；`unresolvedEnding` 的恢复失败分支使该链尚未完整闭合。真实浏览器和端到端 wire 仍未执行。

复审至少需要：

1. 修复 unresolved 的统一未知终态归一化并补直接故障测试；
2. 重新执行修复后的 D21 与直接 emitter 相关套件，保留真实结果；
3. 补齐最终后端独立 DS 明确批准；
4. 使后端 final diff/stat、测试文件归属、前端报告副本与最终交付内容一致；
5. 继续保持真实浏览器、完整 D21、全量及 pure 独立复跑的实际 `NOT_RUN` 边界。

**最终：CHANGES_REQUIRED。**


---

# 同一 D21 缺陷 scoped 最终复审

## Scoped verdict

| 维度 | verdict |
| --- | --- |
| SPEC | **APPROVED** |
| QUALITY | **APPROVED** |
| FINAL | **APPROVED** |

本结论针对上次 `unresolvedEnding` 统一未知终态、后端独立 DS 批准及 final 包完整性阻断。两项阻断均已闭合，当前 D21 范围内未发现返修引入的新回归。本 scoped 结论取代上方同缺陷的 `CHANGES_REQUIRED` 状态，适用于本次核对的当前源码、最终包与指定证据。

## 身份与审查边界

身份自证原样输出：

```json
{"agentId":"agent-1846","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1846","usageModel":"kimi-code/k3.1-pro","usageTime":1797328764791}
```

`agentId` / `usageAgentId`、`modelAlias` / `usageModel` 均与任务要求一致，`usageTime` 已核验为本次复审时点。

实际仓库与目标 worktree 均为 `<repo>`。本次仅进行只读静态复审和既有日志核对，未修改生产/测试、未运行测试/编译/服务/浏览器、未执行 Git 写操作； reviewer 自主动态验证均为 `NOT_RUN`。

## 阻断 1：unresolved 统一未知终态 —— 已闭合

- `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java:1129-1132` 新增共用 `isTerminalSequenceUnknown(version)`，完整覆盖 archive 未配置、恢复未成功、`archiveFailurePending` 和 version 非正数。
- `unresolvedEnding` `:1013-1033`、`emitTerminal` `:1086-1115`、`terminalRetryOutcome` `:1117-1127` 均使用该判据，并经 `canonicalTerminalFrame` 与 `applyProtocolFields`；健康路径保留原错误字段和正数 version，不注入 `unconfirmed`。
- `D21ProtocolBackendTest.java:244-256` 覆盖恢复失败 + head=6，实际 FrameWire 为 `error + unconfirmed=true + version=6 + tabId:null`；`:330-342` 覆盖 archive 缺失，`:375-387` 覆盖恢复/head 同失败，后两者均为 `error + unconfirmed=true + version=0 + tabId:null`。三类断言均保留原 code/message 和 conversationId。
- 新 RED 日志 `red-d21-backend.log` 为 8 found / 7 successful / 1 failed；唯一失败正是旧代码在恢复失败 + 正数 head 下输出 `version=6` 而缺少 `unconfirmed=true`，与上次静态阻断一致。修复后的 `green-d21-maven.log` 为 D21 8/8、BUILD SUCCESS，`green-d21-suite.log` 为 67/67、BUILD SUCCESS。
- 共用 helper 未改变 `emitTerminal` / `terminalRetryOutcome` 的既有四项判据和 canonical 语义；健康 unresolved、已知 done/error 幂等、未知 done 转 error、心跳抑制及 payload 去除三协议字段均未发现 D21 回归。

## 阻断 2：DS 批准与 final 包完整性 —— 已闭合

- `remediation-d21-backend-ds-final-review.md` 现存在，审查者 `agent-405`、模型 `DeepSeek/deepseek-flash`，声明未参与 D21 施工；其 SPEC / QUALITY / FINAL 均为 **APPROVED**。报告对共用判据、三类实际 wire、健康路径、日志和最终包的核对与本次独立结果一致。
- `review-packages/remediation-d21-backend-final.stat:1-15` 现包含 3 个生产文件、7 个测试文件及施工报告，共 11 项。
- `review-packages/remediation-d21-backend-final.diff:1987-2306` 已将 `SseChatEmitterRecoveryTest.java` 以 `new file mode` 和完整 314 行内容纳入；`D21ProtocolBackendTest.java` 与施工报告也完整收录。67 项套件中的该类 13 项测试现可由包内容对应。
- 后端施工报告功能逻辑变化清单 `:35-40` 已补 `unresolvedEnding` 的变更前/后行为、理由、健康路径保持项和三类直接 FrameWire 证据，与当前代码及测试一致。

## 前端 pure 与联合回归复核

- `pure-d21-frontend.stat` 仍为 51 文件；pure 生产 diff 仅含 `types/sse.ts` 的 D21 字段和严格解析 hunk，不含 Track B `frontend_tool_result` 归类或校验改动。
- pure 包未含并行 S-03 测试块；`ai-panel-session-expiry.spec.ts` 仍仅补 D21 `handleFrame` 字段。helper 默认值披露及非生产解析器边界保持不变。
- 当前前端 `types/sse.ts:650-689` 继续严格拒绝缺失/非 null tabId 和非法 version，唯一零版本例外仍为 `error + unconfirmed=true`；canonical Snapshot/Delta 校验与直接 D21 测试未见回归。
- 前端既有证据保持：RED 30 项中 17 failed / 13 passed；D21 GREEN 30/30；直接入口 13/25/36；相关集合 70 files / 898 tests；canonical 26 files / 190 tests；raw SSE 4 files / 23 tests。`typecheck-final2.log` 无错误输出但无显式 exit code 文本，`EXIT 0` 仍按施工报告口径记录。
- pure 包独立复跑、真实浏览器/HAR、完整 D21 验收、前后端全量测试、真实 Redis/Cluster、真实模型/E2E 继续为 **NOT_RUN**；本 APPROVED 不外推这些范围。

**Scoped FINAL：APPROVED。**


---

# 新 D21 pure 前后端包 scoped 最终复核

## Scoped verdict

| 维度 | verdict |
| --- | --- |
| SPEC | **APPROVED** |
| QUALITY | **APPROVED** |
| FINAL | **APPROVED** |

本次针对基准 HEAD `446df0a388b1c96ea311278ddd7a9eaf47890336` 的新 pure 前后端包、combined 独立 apply 和外部 post-image 证据进行复核。未发现阻断项，未扩展审查其他批次。

## 身份与方式

身份自证原样输出：

```json
{"agentId":"agent-1846","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1846","usageModel":"kimi-code/k3.1-pro","usageTime":1797330457636}
```

`agentId` / `usageAgentId`、`modelAlias` / `usageModel` 均符合任务要求，`usageTime` 已核验为本次复核时点。

实际仓库与目标 worktree 均为 `<repo>`，当前 HEAD 已核对与指定基准一致。本次为只读静态复核、只读 apply 检查和既有日志核对；未修改生产/测试，未运行测试/编译/服务/浏览器，未执行 Git 写操作。 reviewer 自主动态验证均为 `NOT_RUN`。

## 1. Pure 包纯度与测试裁剪

### 后端

- `pure-d21-backend.diff` 为 10 文件、27 hunks、+1182/-40，SHA256 为 `e85ff2626a564db0f43972394f9a0cf0b0465e8b830b7ba222f77b80a8e64f7d`，与报告一致。
- `ConversationDelta` 与 `ConversationViewSnapshot` 均只新增 `tabId()` 只读访问器及 `@JsonProperty` / `@JsonInclude(ALWAYS)`；Snapshot 保持 HEAD 7 参数 record，无 degraded、StringUtils 导入或 ViewPart compact 构造器改动。
- `SseChatEmitter` 实际为 **10 个 hunk**，内容覆盖 D21 archive 恢复、协议信封、heartbeat 失败关闭、AppendResult.version、统一未知终态、payload 去三协议字段及异常处理。未检出 identityLock、toolCallIdentities、restoreMessage、restoreIdentity、reserveToolIdentity、SegmentMessageId、frontend_tool_result 等 Track B 内容。报告“11 hunks”属于计数口径误差，10 个实际 hunk 与归属表逐项对应，总 27 hunks 无遗漏。
- 对当前工作树和 pure post-image 直接比较：`D21ProtocolBackendTest` 仅删除 Snapshot degraded 构造参数及两处 degraded 断言，8 个 D21 测试名称与 tabId、完整往返、真实 emitter、版本来源、三类未知终态、幂等和缓存断言保留。
- `SseChatEmitterRecoveryTest` 仅删除依赖 Track B 文本恢复的 `resumedEmitterRestoresOpenTextBoundaryAndTranscript`，其余 12 项恢复、失败关闭、终态及 coveredSeq 测试保留；另有 7 参 Snapshot 适配。
- `ContextFrameWiringTest` 等其他共享测试仅保留协议协作者、TestRunRegistryFactory 和 7 参 Snapshot 适配。测试裁剪未削弱 D21 断言。

### 前端

- `pure-d21-frontend.diff` 为 51 文件、+624/-156，SHA256 为 `0cf8ca8e3784b25f701ed15fad63f61d05b7c0be0a5d65140ee5cad687e9ffb5`，与已批准件一致。
- 生产 diff 仅含 `types/sse.ts` 的 D21 `tabId/conversationId/version` 与严格解析；未检出 Track B `frontend_tool_result`、身份恢复或 S-03 并行 hunk。helper 默认值披露和非生产解析器边界保持。

## 2. Combined 独立 apply 与内容一致性

- `pure-d21-combined.diff` 为 72 文件（后端 10 + 前端 51 + 文档 11）、+2755/-196，SHA256 为 `f3527f22f0e42c02820a0053b54adeee362a48548bab05872d56f50e66cbaf1b`。
- 三个包均在当前仓库以只读 `git apply --check --cached` 成功；后端 pure 包另在外部干净 `<d21-pure-root>/head-backend` 以 `git apply --check` 成功。前端 pure 使用其既有 `-p2` 路径口径。主仓其他批次已暂存文件未修改。
- 对 `postimage/backend` 与 `combinedcheck/backend` 做只读 `git diff --no-index`，无代码差异；对前端两个 post-image 的 `src` 和 `tests` 分别比较，也无内容差异。combined 代码内容与独立 pure 包一致。
- combined 三个新夹具在 `:2754`、`:2783`、`:2805` 的 `diff --git` 旧侧保留 `a/d21-only/...`，属于已知非阻断元数据口径；b 侧均为正确 `b/frontend/tests/...`，apply 检查通过，`combinedcheck` 未产生 `d21-only` 目录，夹具实际落点正确。
- 11 个文档均为单独新增文件，未混入代码编译/测试路径；pure package 报告自身及 diff/stat 未递归纳入。

## 3. 外部编译与测试证据

| 证据 | 本次核对结果 |
| --- | --- |
| `backend-main-compile.log` | 仅 javac deprecation/unchecked 注记，无错误输出；RC=0 按报告记录 |
| `backend-test-compile3.log` | 仅 javac 注记，无错误输出；最终 714 个测试源文件编译，RC=0 按报告记录 |
| 基线失败日志 | `backend-test-compile.log` / `backend-test-compile2.log` 的错误为 PendingCardFact 签名、final ProductionCommandMetrics、CommandObservation/perf production 依赖；未命中 D21 六个测试类 |
| 源清单 | `test-sources.txt` 762、`test-sources-filtered.txt` 748、`test-sources-filtered2.txt` 714；报告所列 22 个基线不兼容文件均非 D21 归属 |
| D21ProtocolBackendTest | 8 found / 8 successful / 0 failed |
| SseChatEmitterRecoveryTest | 12/12 |
| ContextFrameWiringTest | 5/5 |
| LiveConfirmCardFactsTest | 2/2 |
| TurnKeepaliveTest | 6/6 |
| RunRegistryTerminalRecycleTest | 3/3 |
| `backend-pure-tests.log` | **36 found / 36 successful / 0 failed**，即 D21 8 + 直接 emitter 28 |
| `frontend-typecheck.log` | 仅 npm script 头与 `vue-tsc --noEmit`，无错误输出、无显式 exit code 文本；RC=0 按报告记录 |
| `frontend-pure-tests.log` | **4 files / 104 tests passed**：30 + 13 + 25 + 36，0 failed / 0 skipped |

独立 DS 原始完整审查及 `remediation-d21-pure-ds-review.md` 均为 SPEC / QUALITY / FINAL **APPROVED**；本次独立核对与 DS 结论一致。

## 4. NOT_RUN 边界

Maven 全生命周期、后端全量测试、22 个基线不兼容文件对应测试、Track B/身份回归及被剔除的 Track B 文本恢复测试、前端全量测试/生产构建/E2E、真实 Redis/Cluster、真实模型、真实浏览器 HAR/跨页签验收均为 **NOT_RUN**。外部 javac + JUnit 与指定前端入口结果不外推为上述范围通过。

**Scoped FINAL：APPROVED。**
