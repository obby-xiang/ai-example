# AI 对话 Schema 版本兼容与滚动升级施工方案（2026-12-15）

> 文档状态：**用户已批准提交，未实施、未测试**。
>
> 本文按用户最终裁决与 K3 独立审查意见整域重写为最终简化方案，不保留已删除的全局协调、旧历史只读兼容、迁移、收尾、两阶段门或回滚机制。
> 配套调研见 `docs/research/AI对话版本兼容与滚动升级调研-2026-12-15.md`。
> 当前预发布阶段仍按整域替换（AGENTS.md 第 5 行），不保留旧整数格式兼容分支；本方案是正式发布后的升级策略。本批文档实际修改范围：`AGENTS.md`、本方案文档与配套调研文档；不改代码、测试、脚本或其他文档；未实施、未测试。

---

## 1. 最终方案边界

### 1.1 单一版本与硬编码来源

- 统一使用一个字段 **`conversationSchemaVersion`**，格式为 `MAJOR.MINOR.PATCH`（基线 `1.0.0`）；它覆盖会话 meta、pending 卡、事实、Snapshot / Events / SSE 与前后端协议，不再保留整数 `schemaVersion` 或第二版本号。
- `conversationSchemaVersion` 作为常量**单一硬编码在后端二进制中**（正式发布基线为 `1.0.0`）；不增加 `application.yml` 版本项、配置绑定类或启动期版本配置校验。
- 创建会话时把当前二进制的完整版本写入会话 meta，并生成新的 `conversationId`；之后该 meta 版本**不可变**，任何写入都不改写它。pending 卡记录创建时的同一版本字符串并在其生命周期内保持不变。
- **新会话创建不存在既有 stored meta**：`CREATE` 与空快照物化 `MATERIALIZE_EMPTY_SNAPSHOT` 不执行“缺失 503”或“旧 MAJOR 409”判定，直接写入当前二进制完整版本与新 `conversationId`；两者顺序保持一致（沿用现有幂等物化链）。滚动期旧实例仍可创建其自身 `binaryMajor` 对应的旧 MAJOR 会话。只有既有会话的新消息及其他入口才读取 meta 判定。
- 既有会话的所有读写、工具认领 / 执行 / 回灌、HITL、恢复、续跑、取消、终态与反馈路径，均只比较**会话 meta 的 `storedMajor` 与当前实例的 `binaryMajor`**；不引入全局共享版本、Redis 版本键或其他比较方。

### 1.2 判定规则（读写统一）

- 严格解析 `conversationSchemaVersion`：仅接受无前导零的 `MAJOR.MINOR.PATCH` 三个非负整数；拒绝缺失、空串、`v` 前缀、空白、前导零、负数、非数字、两段 / 四段及 pre-release / build 后缀。
- 判定表：

| 条件 | 结果 |
|---|---|
| 新会话创建（`CREATE` / `MATERIALIZE_EMPTY_SNAPSHOT`） | 无既有 stored meta，不执行缺失 503 或旧 MAJOR 409；直接写入当前二进制完整版本与新 `conversationId`，与空快照物化顺序一致 |
| 既有会话 meta 的 `conversationSchemaVersion` 缺失或非法 | **fail-closed：沿用 503 不可用错误**（读、写及其他所有入口均拒绝；不猜测、不回退默认版本） |
| 既有会话 `storedMajor != binaryMajor`（双方版本均合法，无论旧 MAJOR 还是更高 MAJOR） | **统一版本拒绝**：Web 入口 HTTP 409 + 业务码 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`；后台恢复 / 孤儿扫描无 HTTP 409，使用共享存储 / 领域版本拒绝（读、写及其他所有入口均拒绝，包括读取）；该业务码只是错误契约，不是退役状态机 |
| 既有会话 `storedMajor == binaryMajor`，MINOR / PATCH 任意不同 | **正常处理**；不做数据、会话、迁移或其他特殊处理；不因完整字符串不同而拒绝；不翻转 meta 版本 |

- **版本不匹配包括读取，全部拒绝**：不提供旧 MAJOR 历史只读、降级读取、旧产物例外或迁移读取；既有会话读取路径同样要求 `storedMajor == binaryMajor`，否则按入口契约拒绝（Web 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，后台恢复 / 孤儿扫描共享存储 / 领域版本拒绝）。
- 错误契约与前端映射：
  - Web 入口合法版本但 MAJOR 不匹配：统一 HTTP 409 + 业务码 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`；
  - Web 入口版本缺失或非法：沿用 fail-closed 503，不使用 409 业务码；
  - **后台恢复 / 孤儿扫描等后台任务没有 HTTP 409**：统一使用共享存储 / 领域版本拒绝，停止认领、驱动和写入，并保留可观测记录（结构化日志与既有持久事实），不得包装成功或伪造终态；
  - 前端只对 **HTTP 409 且业务码为 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`** 的响应提示开始新对话；真实 `AI_REDIS_UNAVAILABLE` 及其他 503 故障仍按故障处理，不得误判为版本拒绝；
  - 不新增退役状态机、只读状态字段、复杂错误状态或旧协议分支；C 端不展示版本号、错误码或内部运行状态。
- 既有业务 CAS、fence、幂等、租约与终态栅栏继续承担各自原职责，不扩展为版本协调机制。

### 1.3 已明确不采用的机制

本方案不存在以下机制，实施时不得顺带引入：

- 全局 Redis 版本键、TTL、CAS、续期、后台刷新、启动扫描或共享版本通知；
- 退役标记、退役两阶段状态机、旧历史只读路径、旧产物读取例外或旧 MAJOR 兼容读取；
- 迁移、旧会话收尾、补偿性终态、伪造 DONE/CANCELLED；
- 工具副作用前的“二次全局版本复核”（不存在全局版本读取）；
- 跨 MAJOR 回滚旧二进制（见 §2）；
- 显式 DELETE / purge 的版本豁免或清理专用通道（见 §1.4）。

### 1.4 滚动升级、清理与用户接受的行为

- 滚动期间新旧二进制并存：
  - 旧实例仍可创建和处理其自身 `binaryMajor` 对应的旧 MAJOR 会话（旧实例自身 `storedMajor == binaryMajor` 时正常工作）；当该旧 MAJOR 会话请求被随机路由到新实例时，新实例因 `storedMajor != binaryMajor` 直接返回 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`。
  - 新实例创建的新 MAJOR 会话若被路由到旧实例，旧实例同样因 `storedMajor != binaryMajor` 直接返回 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`。
  - 用户明确接受滚动几分钟内这种双向版本不匹配导致的失败；不通过全局协调、等待窗口、在飞轮收尾或共享通知规避。
- 跨 MAJOR 升级禁止回滚旧二进制，只能前滚到新 MAJOR 二进制。这是发布政策，不虚构新二进制标记或运行时机制去阻止旧二进制运行。
- 跨 MAJOR 后旧会话仍留在存储中但所有入口（包括读取）都拒绝（合法版本不匹配 409，缺失 / 非法 503）；不迁移、不恢复驱动、不伪造终态，也不为旧会话新增迁移或清理器。**显式 DELETE 经 `AiSessionPurgeController` 的 `ownerAccess` / `ownerMeta` 版本校验在 MAJOR 不匹配时拒绝，不提供版本豁免或清理专用通道，不承诺旧会话可手动删除；`ConversationPurgeSweeper` / `ConversationPurgeService` 的自动 TTL 到期清理直接调用 `facts.purgeTargetForSystem` 和 guard / facts.delete，不经 `ownerMeta`，不新增版本分支并继续执行。**用户通过新对话使用新 `conversationId` 继续使用产品。
- C 端在版本拒绝时仅提示用户开始新对话（仅对 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`；不展示版本、错误码、内部运行状态或技术细节）；新对话必须生成全新 `conversationId`，不复用旧 pending / claim / lease / run。

---

## 2. 回滚与发布政策

1. **同 MAJOR 回滚**：MINOR / PATCH 正常回滚，因为 `storedMajor == binaryMajor`，会话读写正常；无数据或会话特殊处理。
2. **跨 MAJOR**：禁止回滚旧二进制，只能前滚到新 MAJOR 二进制。不存在能阻止旧二进制运行的共享门或标记；该约束是发布政策与运维纪律。
3. **跨 MAJOR 后旧二进制**：若违反政策运行旧二进制，它仍只会处理与其自身 `binaryMajor` 匹配的旧 MAJOR 会话；新 MAJOR 会话在旧二进制上被版本拒绝。不得为此构造共享版本门或恢复旧历史只读。
4. 不提供数据层面回滚、旧会话恢复执行、迁移回退或旧历史只读恢复。

---

## 3. 前端行为

- 后端错误契约映射：
  - 合法版本但 MAJOR 不匹配：HTTP 409 + 业务码 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`；
  - 版本缺失 / 非法：沿用 fail-closed 503；
  - 前端**只对 409 + `AI_CONVERSATION_SCHEMA_UNSUPPORTED`** 映射为统一安全提示：**仅引导用户开始新对话**，不展示 schema 版本、错误码、协议名、内部 run 状态或技术细节；不显示“工作中 / 等待中 / 收尾中”呼吸；
  - 真实 `AI_REDIS_UNAVAILABLE` 及其他 503 故障继续按故障处理，不提示开始新对话、不误判为版本拒绝。
- 版本拒绝时禁用当前会话的发送、HITL 决策、工具结果 / 认领、取消、重试、反馈等所有动作，只保留“开始新对话”入口；保留用户草稿并按现行规则处理（发送中的乐观消息按既有快照规则静默撤回，不伪装成功）。
- 开始新对话必须调用新会话创建得到**新的 `conversationId`**，不复用旧会话的 pending、claim、lease、run、executionToken 或事件游标；新会话首屏按现有流程加载。
- 前端类型与协议只保留单一 `conversationSchemaVersion` 字符串字段（`frontend/src/types/sse.ts`、`frontend/src/stores/ai.ts`、`frontend/src/types/ai.ts`）；不新增只读 / 退役标记、版本协商字段或复杂版本状态。
- 涉及前端文件（仅错误映射与新对话行为，不新增协议状态）：
  - `frontend/src/types/sse.ts`（字段改为 `conversationSchemaVersion: string`，解析严格字符串）；
  - `frontend/src/types/ai.ts`（响应类型同步字段，不新增版本协商字段）；
  - `frontend/src/api/ai.ts`、`frontend/src/api/sse.ts`（透传错误并保留 HTTP 状态 / 业务码，仅识别 409 + `AI_CONVERSATION_SCHEMA_UNSUPPORTED`；真实 `AI_REDIS_UNAVAILABLE` 保持故障路径）；
  - `frontend/src/stores/ai.ts`（仅对 409 + `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 进入安全提示与新对话；其他错误按故障处理；新会话新 ID，清理旧会话内存态与令牌；不新增只读 / 退役状态）；
  - `frontend/e2e/support/conversation.ts` 及既有前端测试夹具同步字段。

---

## 4. 施工步骤（收缩范围）

> 以下为未来实施批次，不在本批执行。只在确实需要的位置实施统一比较与拒绝，不为文件清单重复加门。

### 批次 A：版本值与核心存储 / Lua

| 文件 | 改动 |
|---|---|
| 新增 `backend/src/main/java/com/example/configmgr/ai/fact/ConversationSchemaVersion.java` | 严格 SemVer（仅 `MAJOR.MINOR.PATCH`、无前导零、拒绝 pre-release/build）解析、完整版本与 MAJOR 比较、`toString`；非法抛明确异常；供后端共用 |
| `backend/src/main/java/com/example/configmgr/ai/fact/ConversationFactStore.java` | ① 将硬编码整数 `SCHEMA_VERSION=1` 替换为硬编码字符串版本常量（基线 `1.0.0`）及字段 `conversationSchemaVersion`；② **`CREATE` 针对新会话，不存在既有 stored meta：不执行缺失 503 或旧 MAJOR 409 判定，直接写入当前二进制完整版本并生成新 `conversationId`；`CREATE` 与空快照物化的顺序保持一致，滚动期旧实例可创建其 `binaryMajor` 的旧 MAJOR 会话**；③ 其余写脚本（`APPEND`、`REPLACE`、`ACTIVITY_TOUCH`、`SUMMARY_PUBLISH`、`ARTIFACT_PUT`、`FEEDBACK_PUT`、`FEEDBACK_REMOVE`、`PENDING_PUT`、`PENDING_CLOSE`、`PENDING_CLOSE_VERSIONED`）与既有会话读路径（`load`、`loadTail`、`listPendingFacts`、`readFeedbackRatings`、`requireSchema`、`ownerMeta`）只比较 meta `storedMajor` 与 ARGV `binaryMajor`；合法版本但 MAJOR 不同（含读）统一版本拒绝（Web 入口映射 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，后台使用共享存储 / 领域版本拒绝），缺失 / 非法 fail-closed（Web 503，后台领域拒绝）；不再做完整字符串等值拒绝；④ 不引入全局键、TTL、CAS、续期或迁移；不增加清理器；⑤ 显式 DELETE 经 `ownerAccess` / `ownerMeta` 走同一版本校验，不增加豁免；自动 TTL 到期清理路径（`purgeTargetForSystem` / `purge` / `delete`）不新增版本分支并继续执行 |
| `backend/src/main/java/com/example/configmgr/ai/run/RedisConversationEventStore.java` | **`MATERIALIZE_EMPTY_SNAPSHOT` 用于新会话创建，不存在既有 stored meta 判定，不执行缺失 503 或旧 MAJOR 409，直接按当前二进制版本物化空快照，顺序与 `CREATE` 保持一致**；`APPEND`、`SWITCH`、`INITIAL_SWITCH`、`TRIM` 及读脚本 / `terminalHead` 改为比较 `storedMajor == binaryMajor`；合法 MAJOR 不同（含回放、快照、头部、run events 读取）统一版本拒绝（Web 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，后台共享存储 / 领域版本拒绝），缺失 / 非法 fail-closed（Web 503，后台领域拒绝）；不迁移旧 JSON、不写只读兼容路径 |
| `backend/src/main/java/com/example/configmgr/ai/run/TerminalCommit.java` | `ATTEMPT_SCRIPT`、`COMMIT_SCRIPT`、`RECEIPT_SCRIPT` 改为比较 `storedMajor == binaryMajor`（卡版本同 MAJOR）；缺失 / 非法 / MAJOR 不同一律版本拒绝（合法不匹配 409，非法 / 缺失 503）；不伪造终态、不改变已发生事实 |
| `backend/src/main/java/com/example/configmgr/ai/fact/ConversationSnapshot.java`、`PendingCardFact.java`、`ConversationViewSnapshot.java`、`ConversationSnapshotProjector.java`、`ConversationTerminalKernel.java` | 版本字段改为单一字符串 `conversationSchemaVersion`；Snapshot 不增加只读 / 退役状态字段；投影原样传递存储版本；待决卡与终态提交按字符串版本处理 |

### 批次 B：入口复用与错误映射

- 统一版本拒绝在共享存储 / 入口复用处执行；Web 入口合法版本但 MAJOR 不同统一 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，缺失 / 非法沿用 fail-closed 503；后台恢复 / 孤儿扫描无 HTTP 409，使用共享存储 / 领域版本拒绝并停止认领 / 驱动 / 写入；下列入口为覆盖核对表，只需保证拒绝且无新副作用，不要求每个文件复制一套判定或新增独立版本门：

| 入口 | 现有落点 | 要求 |
|---|---|---|
| 新消息 / 会话创建 | `AiController.java`（chat / startChatTurn）、`AiSessionController.java`（POST `/api/ai/session` 创建）、`AiSessionService.java`（`register` / 物化）、`ResilientChatService.java` | **新消息针对既有会话**：读取 meta，合法旧 MAJOR 返回 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，缺失 / 非法返回 503，不建 run、不写事实；**会话创建**（`POST /api/ai/session`、`CREATE` 与空快照物化）无既有 stored meta，不执行缺失 503 或旧 MAJOR 409，直接写当前硬编码完整版本并生成新 `conversationId`，与空快照物化顺序一致，滚动期旧实例可创建旧 MAJOR 会话 |
| `session status` 只读查询（显式施工项） | `backend/src/main/java/com/example/configmgr/ai/web/AiSessionController.java`、`backend/src/main/java/com/example/configmgr/ai/session/AiSessionService.java` | **必须修改**：`session status` 必须读取既有会话 meta 的 `conversationSchemaVersion` 并执行与其它入口相同的 `storedMajor == binaryMajor` 校验；合法 MAJOR 不匹配通过 `FactAccessException` 映射 HTTP 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，缺失 / 非法版本沿用 503，其他故障仍 503；不得绕过版本校验直接返回状态；保留 owner / tenant / user / TTL / purge 校验 |
| HITL confirm / frontend-tool-result / frontend-tool-claim | `AiController.java`、`RecoveryCoordinator.java`、`ConfirmGate.java`、`RunStore.java` | 复用版本拒绝；旧 MAJOR 返回 409 且不改卡、不回灌、不认领、无副作用；缺失 / 非法 503 |
| 后端工具认领 / 执行 | `RunStore.java`（`tryClaimExecution`）、`SpToolCallingManager.java`（`claimExecution`、`executeToolCalls`） | 认领与执行前复用共享版本检查；拒绝不执行工具、不产生新副作用；已认领 / 已发生副作用按原事实保留；`ToolExecutionEnvelope` 是只读 record 不需改 |
| claim / lease / compaction lease 直接获取 | `ClaimCoordinator.java`、`LeaseService.java`、`RunStore.java`（`acquireRunLease`）、`ModelCallPreparer.java`（`acquireCompactionLease`）、`ConfirmGate.java`（`prepareAwait` 直接 acquireFenced） | 作为会话入口复用共享版本检查（旧 MAJOR 409，缺失 / 非法 503）；拒绝不创建租约 / 不推进 fence；不引入全局版本门或二次全局复核 |
| 恢复续跑 / 孤儿扫描 / 取消 | `RecoveryCoordinator.java`、`OrphanRecoverySweeper.java`、`RunStore.java`、`CancelledRunFinalizer.java` | **后台恢复 / 孤儿扫描无 HTTP 409**：统一使用共享存储 / 领域版本拒绝，停止认领、驱动和写入，并保留可观测记录（结构化日志与既有持久事实），不重试、不伪造终态；取消 Web 入口按合法 MAJOR 不匹配 409、缺失 / 非法 503 映射 |
| 显式 DELETE / purge / TTL 回收 | `backend/src/main/java/com/example/configmgr/ai/web/AiSessionPurgeController.java`（显式施工项）、`ConversationPurgeService.java`、`ConversationPurgeSweeper.java`、`ConversationFactStore.java` | **`AiSessionPurgeController.java` 必须修改**：显式 DELETE 经 `ownerAccess` / `ownerMeta` 版本校验，在 MAJOR 不匹配时拒绝并把 `FactAccessException` 映射 HTTP 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`（其他故障仍 503，不能只返回 503 或吞掉版本错误）；**`ConversationPurgeSweeper` / `ConversationPurgeService` 的自动 TTL 到期清理直接调用 `facts.purgeTargetForSystem` 与 guard / `facts.delete`，不经 `ownerMeta`，不新增版本分支并继续执行**；不增加版本豁免或清理专用通道 |
| 终态提交 / 反馈 / 其他会话写 | `ConversationTerminalKernel.java`、`TerminalCommit.java`、`ConversationFactStore.java`、`RedisConversationEventStore.java`、`SseChatEmitter.java` | 核心 Lua 统一拒绝；不写回、不迁移；自动 TTL 到期清理继续执行；显式 DELETE 在 MAJOR 不匹配时同样拒绝 |
| 只读接口（history / context / runs / run / pending / snapshot / events / stream / feedback；session status 见上） | `AiController.java`、`ConversationFactStore.java`、`RedisConversationEventStore.java` | 同样要求 `storedMajor == binaryMajor`；合法不匹配（含读取）Web 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，缺失 / 非法 503；保留 owner / tenant / user / TTL / purge 校验 |
| 统一错误映射（含 session status 与 DELETE / purge） | `FactAccessException.java`、`AiController.java`、`AiSessionController.java`、`AiSessionService.java`、`AiSessionPurgeController.java` | Web 入口合法 MAJOR 不匹配的 `FactAccessException` → HTTP 409 + `AI_CONVERSATION_SCHEMA_UNSUPPORTED`；Web 入口缺失 / 非法版本 → 沿用 fail-closed 503；其他故障仍 503；**后台恢复 / 孤儿扫描不产生 HTTP 409，统一使用共享存储 / 领域版本拒绝并保留可观测记录、停止认领 / 驱动 / 写入**；不得把其他故障误映射 409 或把版本 409 吞成 503/其他错误；不新增退役状态机、只读 / 退役字段或复杂状态；真实 `AI_REDIS_UNAVAILABLE` 不被前端当作版本拒绝 |

### 批次 C：前端与测试

| 文件 | 改动 |
|---|---|
| `frontend/src/types/sse.ts`、`frontend/src/types/ai.ts`、`frontend/src/api/ai.ts`、`frontend/src/api/sse.ts`、`frontend/src/stores/ai.ts`、`frontend/e2e/support/conversation.ts` | 单一字符串版本字段；仅对 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 映射为“仅提示开始新对话”、停止呼吸并禁用旧会话动作；真实 `AI_REDIS_UNAVAILABLE` 及其他 503 继续按故障处理；新对话新 `conversationId`、不复用旧 pending/claim/lease/run；不新增只读 / 退役标记 |
| 测试夹具与既有前端测试（`frontend/tests/b6-batch2b-store.spec.ts`、`frontend/tests/b6-frontend-review-fix.spec.ts` 等） | 将旧整数 `schemaVersion: 1` 改为新字符串字段并补 409 业务码统一提示、503 / `AI_REDIS_UNAVAILABLE` 故障路径与新对话断言 |
| `scripts/ci/cluster3-probe.mjs` | 只增加同 MAJOR 正常滚动、跨 MAJOR 双向拒绝、旧实例新建旧会话后被新实例拒绝探针；不保留全局键 / TTL / 只读 / 回滚旧探针 |

### 明确不改的文件与原因

- 不修改 `backend/src/main/resources/application.yml` 或其他配置：版本硬编码在二进制中，不新增配置项、绑定类或启动配置校验。
- 不新增全局版本键脚本、刷新组件、锁或后台任务：这些机制已整体删除。
- 不修改 `ConversationPurgeSweeper.java`、`ConversationPurgeService.java`、`ConversationPurgeGuard.java`：不增加版本豁免、清理专用通道或版本分支；`ConversationPurgeSweeper` 自动到期清理调用 `facts.purgeTargetForSystem`，`ConversationPurgeService` 直接执行 guard / `facts.delete`，均不经 `ownerMeta`，不新增版本分支并继续执行。`AiSessionPurgeController.java` 属于当前实际调用链需要的错误映射修改项，已列入批次 B（显式 DELETE 经 `ownerAccess` / `ownerMeta` 被 MAJOR 拒绝并映射 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，其他故障仍 503）。
- 不修改数据库表或迁移文件：不引入数据库存储版本状态。
- 不修改 `ToolExecutionEnvelope.java`：只读 record，不是执行入口。
- 不修改其他既有规格文档（本批任务限制）；未来实施时按需同步规格，但不引入已删除机制。

---

## 5. 测试矩阵（收缩后）

> 以下均为未来实施时需要执行的验收矩阵；当前文档任务未运行任何测试，不得声称已执行或通过。真实 Redis 测试使用隔离端口属性（`ai.test.redis.port` 或 `ClaimedFrontendResultRealRedisIT` 的 `test.redis.isolated.port`，禁连 6379）；真实 Cluster 由 `scripts/ci/cluster3-run.sh` 在 CI / 允许环境运行（本机只允许 `--self-check`）。

| 类别 | 用例 | 复用 / 新增测试 |
|---|---|---|
| 严格解析与判定 | 合法 `MAJOR.MINOR.PATCH` 解析；空 / 缺失 / 非法 / 前导零 / pre-release/build 后缀：Web fail-closed 503（后台共享存储 / 领域版本拒绝）；合法版本但既有会话存储 MAJOR 低于或高于二进制 MAJOR：Web 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`（含读取），后台共享存储 / 领域版本拒绝 | 新增 `ConversationSchemaVersionTest`；扩展现有 `ConversationFactStoreTest`（原 `unknownSchemaVersionFailsClosed`、`schemaVersionIsEnforcedOnAppendActivityAndList` 改为字符串版本） |
| 同 MAJOR 兼容 | 同 MAJOR 不同 MINOR/PATCH 双向读写正常；meta 保持创建版本；不翻转版本；无数据 / 会话特殊处理 | 真实隔离 Redis：复用 `ConversationFactStoreRealRedisTest`、`ConversationFactStoreSummaryRealRedisTest`、`ConversationEventKernelRealRedisTest`、`B6CoreReadSideRealRedisTest`、`B6Batch2ARealRedisTest`；前端 store 测试 |
| 创建与新对话 | 新会话创建（`CREATE` 与空快照物化）不读取既有 stored meta，不执行缺失 503 或旧 MAJOR 409，直接写入当前硬编码完整版本到 meta 并生成新 `conversationId`，与空快照物化顺序一致；滚动期旧实例可创建旧 MAJOR 会话；新对话不复用旧 pending/claim/lease/run；前端仅对 409 该业务码提示开始新对话 | `AiSessionService` / `ConversationEventKernelRealRedisTest` / 前端 store / E2E 夹具用例 |
| `session status` 版本拒绝 | `GET /api/ai/session/{id}/status` 必须读取既有会话 meta 版本并执行 `storedMajor == binaryMajor` 校验，不得绕过；合法 MAJOR 不匹配返回 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`，缺失 / 非法版本 503，其他故障仍 503；保留 owner / tenant / user / TTL / purge 校验 | 新增 `AiSessionController` / `AiSessionService` 专项测试；`AiController` 同结构错误映射测试 |
| 逐入口 MAJOR 拒绝无副作用 | 新消息、HITL confirm、frontend-tool-result / claim、后端工具认领 / 执行、claim / lease / compaction lease 直接获取、取消、终态提交、反馈、会话读写接口（含读取接口与 `session status`）在合法版本但 `storedMajor != binaryMajor` 时：Web 入口返回 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`、缺失 / 非法 503；**后台恢复 / 孤儿扫描无 HTTP 409，使用共享存储 / 领域版本拒绝，停止认领 / 驱动 / 写入并保留可观测记录**；全部入口无新副作用，不伪造 DONE/CANCELLED，不重驱 / 不重试 / 不收口卡 | 复用 `ConversationFactStoreTest`、`ConversationEventKernelRealRedisTest`、`ClaimedFrontendResultRealRedisIT`、`B6Batch2ARealRedisTest` 结构 + 新增核心 / 入口专项测试；真实 Redis 仅覆盖实际修改脚本 |
| DELETE / purge / TTL 边界 | 显式 DELETE 经 `AiSessionPurgeController` 的 `ownerAccess` / `ownerMeta` 在合法 MAJOR 不匹配时返回 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 被拒绝，无版本豁免、无清理专用通道；`AiSessionPurgeController` 必须把合法 MAJOR 不匹配的 `FactAccessException` 映射为 409，不能只返回 503 或吞掉版本错误；缺失 / 非法版本 503，其他故障仍 503；**自动 TTL 到期清理（`ConversationPurgeSweeper` 调 `facts.purgeTargetForSystem`、`ConversationPurgeService` 直接 guard / `facts.delete`，不经 `ownerMeta`）不新增版本分支并继续执行** | 新增 `AiSessionPurgeController` / 显式 DELETE 错误映射与拒绝专项、自动 TTL 清理继续执行用例；复用 purge / sweeper 测试结构；真实 Redis TTL 用例 |
| 前端 | 仅 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 映射为仅提示开始新对话，不显示版本 / 错误码 / 内部状态；真实 `AI_REDIS_UNAVAILABLE` 及其他 503 仍按故障处理；停止呼吸、禁用旧会话动作；新对话新 ID；无只读 / 退役状态 | 复用 `b6-batch2b-store.spec.ts`、`b6-frontend-review-fix.spec.ts` 扩展 |
| 真实 Redis / Lua | 核心写 / 读 Lua 的 `storedMajor == binaryMajor` 校验原子生效；`CREATE` 与空快照物化不读取既有 meta、直接写当前二进制版本；同 MAJOR 双向读写正常；不同 / 缺失 / 非法按入口契约拒绝 | 复用真实隔离 Redis 测试类并新增版本门核心用例 |
| 真实 Cluster 滚动 | 同 MAJOR 受控滚动正常；跨 MAJOR 滚动期旧实例可创建旧 MAJOR 会话（`CREATE` / 空快照物化成功），随后被新实例 409 拒绝；新实例创建的新会话被旧实例 409 拒绝；旧实例新建旧会话后被新实例拒绝；真实三实例无粘滞随机路由 | `scripts/ci/cluster3-run.sh` 真实模式（CI）；`scripts/ci/cluster3-probe.mjs` 新增探针用例 |

已整组删除的旧测试：全局键 TTL / CAS / 过期恢复、后台续期 / 锁、跨槽版本门、二次全局复核、退役只读接口矩阵、旧产物例外、跨 MAJOR 回滚旧二进制及全局通知相关用例。

---

## 6. 风险与政策例外

- **滚动期双向失败（用户明确接受）**：跨 MAJOR 滚动期间旧实例仍能处理旧 MAJOR 会话、新实例以 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 拒绝旧 MAJOR；新实例创建的新 MAJOR 会话被旧实例以 409 拒绝。系统不通过共享门、等待、收尾或通知消除该窗口，用户明确接受几分钟内的会话失败。
- **跨 MAJOR 无回滚**：禁止回滚旧二进制，只能前滚；没有运行时标记可以阻止旧二进制，这是发布政策与运维纪律，不虚构技术保证。
- **旧会话不再继续（用户明确接受）**：跨 MAJOR 升级后旧会话所有读写均拒绝，不迁移、不恢复驱动、不自动收尾；旧历史中可能保留 RUNNING/PENDING/FINALIZING/UNKNOWN 及已发生副作用，不伪造 DONE/CANCELLED，不抹除已发生事实。这是对现有自动收尾 / 终态对账规格的受限政策例外，仅适用于跨 MAJOR 旧会话，不扩散到同 MAJOR 或正常故障恢复。
- **清理边界**：`ConversationPurgeSweeper` / `ConversationPurgeService` 的自动 TTL 到期清理直接调用 `facts.purgeTargetForSystem` 与 guard / `facts.delete`，不经 `ownerMeta`，不新增版本分支并继续执行；仅显式 DELETE 经 `AiSessionPurgeController` 的 `ownerAccess` / `ownerMeta` 在 MAJOR 不匹配时拒绝并映射 409（不增加版本豁免或清理专用通道），不承诺旧会话可手动删除；不新增清理器或迁移。
- **版本硬编码**：版本随二进制固定，不提供运行时配置或全局协商；发布必须按同 MAJOR 兼容递增或 MAJOR 切换执行，并遵守跨 MAJOR 只前滚政策。
- **观测**：版本拒绝需结构化记录 `conversationId`、存储版本与二进制版本、入口与原因，不记录用户正文、密钥或敏感内容；区分 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 与 503 故障。

---

## 7. 文档状态与功能逻辑变化清单

### 7.1 文档状态

- 本文与配套调研文档状态：**用户已批准提交，未实施、未测试**。
- 本批实际文档修改范围：`AGENTS.md`、本方案文档 `docs/delivery/ai-dialogue-schema-versioning-plan-2026-12-15.md`、配套调研文档 `docs/research/AI对话版本兼容与滚动升级调研-2026-12-15.md`；未修改任何代码、测试、脚本或其他文档；未实施、未测试、未执行提交；未启动服务、未连接 Redis / Cluster。

### 7.2 功能逻辑变化清单（本批）

- **无功能逻辑变化**。本批仅修改 `AGENTS.md`、方案与调研文档，无代码、测试、配置、Redis 脚本、API、前端交互或运行时行为变化。

### 7.3 未来实施会改变的对外行为（避免与本批混淆）

以下均为未来实施阶段才会发生的行为变化，本批未实施：

1. 版本字段与创建：单一 `conversationSchemaVersion`（硬编码后端二进制 `MAJOR.MINOR.PATCH`）；**新会话创建（`CREATE` 与空快照物化）不读取既有 stored meta，不执行缺失 503 或旧 MAJOR 409，直接写入当前硬编码完整版本到 meta 并生成新 `conversationId`，顺序一致；滚动期旧实例可创建其旧 MAJOR 会话**；既有会话 meta 版本不可变；pending / Snapshot / Events / SSE / 前后端协议统一使用该字符串字段。
2. 判定与错误契约：既有会话的所有读写、工具、HITL、恢复、续跑、取消、终态、反馈仅比较 meta `storedMajor` 与二进制 `binaryMajor`；Web 入口合法版本但 MAJOR 不同（含读取）返回 HTTP 409 + 业务码 `AI_CONVERSATION_SCHEMA_UNSUPPORTED`（仅是错误契约，不是退役状态机），缺失 / 非法版本沿用 fail-closed 503；**后台恢复 / 孤儿扫描无 HTTP 409，使用共享存储 / 领域版本拒绝并停止认领、驱动、写入，保留可观测记录**；同 MAJOR 任意 MINOR/PATCH 正常处理，无特殊处理。`session status` 必须读取既有会话 meta 版本并执行同一校验与 409 映射，不得绕过；`AiSessionPurgeController` 对显式 DELETE 的合法 MAJOR 不匹配 `FactAccessException` 映射 409，其他故障仍 503。
3. 滚动与回滚：跨 MAJOR 滚动期旧实例可创建并处理旧 MAJOR 会话，被新实例 409 拒绝；新实例创建的新 MAJOR 会话被旧实例 409 拒绝（用户接受）；跨 MAJOR 禁止回滚旧二进制，只能前滚；不提供全局版本门、TTL / 续期 / 迁移 / 收尾 / 两阶段门 / 共享通知 / 旧历史只读。
4. 前端：仅对 409 `AI_CONVERSATION_SCHEMA_UNSUPPORTED` 提示开始新对话，不展示技术状态；真实 `AI_REDIS_UNAVAILABLE` 及其他 503 仍按故障处理；新对话新 `conversationId`，不复用旧 pending/claim/lease/run；停止呼吸并禁用旧会话动作。
5. 生命周期：`ConversationPurgeSweeper` / `ConversationPurgeService` 的自动 TTL 到期清理直接调用 `facts.purgeTargetForSystem` 与 guard / `facts.delete`（不经 `ownerMeta`），不新增版本分支并继续执行；仅显式 DELETE 经 `AiSessionPurgeController` 的 `ownerAccess` / `ownerMeta` 在 MAJOR 不匹配时被拒绝并映射 409（无版本豁免、无清理专用通道），不承诺旧会话可手动删除；不新增迁移或清理器；跨 MAJOR 旧会话不再继续执行或收尾。
6. 测试：新增严格解析与 Web 409/503、后台共享存储/领域版本拒绝、`session status` 版本校验与 409 映射、`AiSessionPurgeController` 显式 DELETE 错误映射与拒绝、自动 TTL 清理继续执行、新会话创建与空快照物化顺序（无 stored meta 判定）、同 MAJOR 双向、逐入口拒绝无副作用（含后台恢复/孤儿扫描无 HTTP 409 且保留可观测记录）、滚动双向拒绝、旧实例创建旧 MAJOR 会话后被新实例拒绝、新 ID 与真实 Redis / Cluster 用例；当前均未执行，未来实施时按 §5 执行并如实记录证据边界。
