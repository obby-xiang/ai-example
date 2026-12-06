# AI 对话非常规实现与过度设计审查（只读）

> **文档性质：静态审查证据，不是批准修改清单。文中后续方向仅为审查建议；未经用户明确命令不得修改，部分结论需再次确认。**

- 主仓：`ai-example`（路径均以仓库根目录为基准）
- 范围：AI 对话相关前后端**非测试**代码（`backend/src/main/java/com/example/configmgr/ai/**` 的 run/gate/form/session/memory/context/history/tool/web 等，`frontend/src` 的 `stores/ai.ts`、`api/sse.ts`、`components/AiPanel/**`、`utils/frontend-tools.ts`、`utils/parts.ts` 等）。
- 排除：知识库（`ai/kb/**`）、模型/供应商配置（`ai/config/AiConfig*`、`AiModelCatalog`、`AiConnectionProbe` 等）、其他业务（`job/**`、`task/**`、Excel/导入导出域）。
- 约束：本代理只读，未修改、未运行测试、未启停服务、未使用浏览器/CU/子 agent。
- 方法：先按关键字/状态/ID/模型名/异常处理做全量 grep，再沿实际调用链确认消费者；对"看起来像特判"的命中逐条区分**正常结构化校验/安全过滤/通用解析**与**非常规实现**。证据不足的条目标 `待确认`，不写"建议删除"。

---

## 1. 结论摘要

| ID | 级别 | 一句话 | 位置 |
| --- | --- | --- | --- |
| F1 | 中 | 宿主表单的"已发过"判据在 `pendingsLenient` 读异常折成空列表时得到 `false`，可能重复 HSET/覆盖待决态；`catch` 并非完全不可达（解码异常可抛）。仅建议 `hasIssued` 严格/三态，不改全局 lenient | `form/HostForm.java:120-127` + `run/RunStore.java:3982-4004` |
| F2 | 低（潜在） | `interpretHandlerOutcome` 的未知返回值默认成功；当前注册执行器走 `normalizeExecutorReturn`，页面 handler 均返回字符串/结构化值，正常运行不可达 | `utils/frontend-tools.ts:1416,1432-1445,1581-1600` |
| F3 | 提示（非现行） | `pendingRaw == null` 可表示"条目不存在"；`claimExecution`/`leases()` 的 null 回落只在测试替身/同 bean 场景，不是现行事故，不建议为此重构 | `gate/ConfirmGate.java:2117-2120,502-504`；`gate/SpToolCallingManager.java:3312-3318` |
| F4 | 提示（非现行） | 安全协作者当前 Spring 注入完整；`ToolResourceLocks` 的 `LeaseService` 是必需构造参数。仅在"未来条件装配/局部装配"时提示失败关闭，不做大规模 DI 改造 | `run/ResumeService.java:241-242`；`gate/ConfirmGate.java:375-383,453-456`；`gate/ToolResourceLocks.java:148-158` |
| F5 | 低 | 前端状态表保留后端**从不产出**的 `SUCCEEDED`、`SHEET_DISABLED`；`SUCCEEDED` 还会拼出 `approved+succeeded`，属小范围清理 | `frontend/src/stores/ai.ts:1444`；`frontend/src/utils/parts.ts:581,667` |
| F6 | 重复项，由 Task 4 统一处理，本报告不单独定级 | GF 同时要求 `scenario` 与 `purpose`，`scenario` 只有 `CLARIFY` 一个值且无行为消费者；与 Task 4 去重，不在本报告单独改造 | `form/GenerativeFormRules.java:114,132,351-355`；`frontend/src/types/form-schema.ts:90-94,403,418` |
| F7 | 低 | 会话销毁用"值是否以 `{` 开头"判断键类型，属历史前缀碰撞的小范围兼容清理 | `session/AiSessionPurgeService.java:616,1491,1518` |
| F8 | 低 | `uiRegionCount` 缺失时 fail-open 披露 UI 工具；当前前端总会发该键，属低优先级收紧 | `tool/ToolRegistry.java:606-621` |
| F9 | 低 | 前端按 `result/reason` 文本包含 `TOOL_ALREADY_CLAIMED` 隐藏卡片，改为只认结构化 code | `frontend/src/components/AiPanel/AiPanel.vue:3655-3666` |
| F10 | 低 | 仅 `RunStore.snapshotNotTerminal` 是真死别名；`AiSessionService.exists` 有测试调用（`AiSessionTenantIsolationTest:47,51`），`allCallbacks` 有测试消费者 | `run/RunStore.java:2994-3000` |
| F11 | 提示（非现行） | 生产 Spring 均使用完整构造器；兼容构造器/`FrameStore` 默认方法不构成现行事故，不建议大规模重构 | `gate/ConfirmGate.java:347-383`；`gate/SpToolCallingManager.java:435-470`；`run/FrameStore.java:82-226` |
| F12 | 低 | 过期注释需改；摘要固定前缀仍有 E2E/测试消费者（`frontend/tests/*`、后端 `RollingSummarizerTest`），不是死常量 | `gate/ConfirmGate.java:1130`；`run/ClientRequestRegistry.java:307`；`context/RollingSummarizer.java:58-60` |

**明确未发现**：

- 没有 `0021` 的 AI 特判（`0021` 只出现在业务种子 `seed/HtaxBusinessData.java`，不在 AI 代码）。
- 没有固定任务 ID / 固定 toolCallId 的测试特判；只有宿主表单的**确定性前缀**（`host-def-form-<taskId>`、`host-nav-<taskId>`），属于协议设计且按 run 隔离。
- 没有按模型名/供应商名分支的对话逻辑（`deepseek`/`gpt` 命中只在模型配置、种子或前端 placeholder）。
- 没有按中文/英文自然语言关键字、示例值决定**业务意图或路由**的代码；`ContextOverflow` 是上游错误文本分类，不是用户意图识别（见 §4）。
- 没有 `@Profile` / `isTest` / 生产测试数据分支；`import.meta.env.DEV` 仅日志/审计，不改变执行路径。

---

## 2. 逐项发现

### F1（中）宿主表单：读异常折成空列表时"已发过"判据失效

- 位置：
  - `backend/src/main/java/com/example/configmgr/ai/form/HostForm.java:120-127` — `hasIssued` 捕获 `RuntimeException` 时 `return true`（注释：读不出来就不冒"重复弹表"的险）。
  - `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java:3982-4004` — `pendingsLenient` 调 `readPendings(..., true)`；`readPendingsSeparately` 在 Redis 读异常时**返回 `List.of()`**，不抛。
- 实际消费者：
  - `form/DefinitionSelectionForm.java:210`（`parkNavigateIfDue`）、`:498`（`parkIfDue` 前）；
  - `form/ExportStartForm.java:118`（`parkIfDue` 前）。
- 为什么不常规/过度：
  - 对"Redis 读异常"这一路径，`hasIssued` 的 `catch` 确实接不到：异常已被 lenient 折成空列表，循环不命中 → `hasIssued=false` → 调用方继续下发宿主卡；失败方向是**重复 HSET/覆盖待决态**，而不是注释所写的"宁可不发"。
  - `catch` 并非完全不可达：`decodePendings` 等解码异常仍可能从 `readPendings` 抛出；只是"Redis 读异常"这条最常见的路径绕过了它。
  - 该判据是"同一张宿主表单只挂一次"的唯一去重闸；把它建立在 lenient 读上属于语义错配（lenient 适合取消收尾/展示降级，不适合幂等判据）。
- 风险：
  - Redis 抖动/超时期间，宿主导航/配置选择/导出启动卡可能重复挂起：同 `toolCallId` 的 `saveSuspended`/请求帧重复，待决条目可能被重复 HSET 覆盖。
  - "配置选择未下发 → 下游默认全选 → 自动启动导出"这一完整后果**未证实**；`TaskSlotResolver:31-33` 只说消费方按默认全选处理，具体是否自动导出还取决于 `ExportStartForm`/预检/页面路径，当前标 **待确认**。
- 最小修正方向（只改 `hasIssued`，**不改全局 `pendingsLenient`**）：
  1. `hasIssued` 改用严格读取（`pendings`），或把读取结果改成三态（issued / not-issued / unknown）；
  2. unknown 时**不下发**并向上返回可重试/可观测的失败，而不是当作 not-issued；
  3. 保留 `catch return true` 作为解码异常的兜底，但注明它覆盖不到 Redis lenient 读异常；或让严格读取的异常在该方法内统一转 unknown。
  - `RunStore.pendingsLenient` 的全局降级语义不动（其他调用方依赖它继续展示/收尾）。

### F2（低，潜在）页面 handler 返回值默认成功（当前生产不可达）

- 位置：`frontend/src/utils/frontend-tools.ts:1581-1600`；handler 类型 `:1544`（`=> unknown | Promise<unknown>`）；调用点 `:1556`（`runPageHandler`，路由 4）。注册执行器路径走的是 `normalizeExecutorReturn`（`:1416,1432-1445`），不是本函数。
- 实际消费者：
  - `registerPageHandler('export.syncJob', ...)` 与 `'export.selectDefs'`（`views/ExportWizardView.vue:2789,2824`）是当前 AI 可达的页面 handler；两者都返回字符串或 `{ok:false, reason}`，不命中默认成功分支。
  - `export.taskDetailReady`（`:2783`）返回布尔，但它是页面就绪探针（`PAGE_READY_PROBES`），不是 AI 工具名。
- 为什么不常规/过度：
  - 非字符串、无 `ok` 的对象/undefined/null 一律走 `{result: '<label>已执行', outcome: 'ok'}`；注释也称"旧兜底"。
  - 与"未知结局必须真实可观测"冲突；但**当前生产路径不会命中**：注册执行器走 `normalizeExecutorReturn`（类型不合约会在外层 catch 落 failed），页面 handler 均按契约返回。
- 风险：未来新增页面 handler 漏返回时，才会把"未执行/未知"报成成功；当前属潜在维护风险，不是现行事故。
- 最小修正方向：默认分支改为 `failed`/`unknown`，并收窄页面 handler 返回类型；作为低优先级小清理，不在本轮大改。

### F3（提示，非现行）测试替身相关的 null 回落

- 位置与消费者：
  1. `gate/ConfirmGate.java:2117-2120` `pendingForWrite`：`pendingRaw == null` → 回落 `pending()`；`pendingRaw` 在条目真实不存在时也返回 null（`RunStore.java:4102-4119`），所以这不一定是"替身专用"，生产也可能走到。
  2. `gate/ConfirmGate.java:502-504` `leases()`：`leaseService` 为 null → 回落 `store.leaseService()`；Spring 路径两者是同一 Bean。
  3. `gate/SpToolCallingManager.java:3312-3318` `claimExecution`：`tryClaimExecution` 为 null → 布尔口再判；生产实现（`RunStore.tryClaimExecution`）返回非 null 或抛，null 只在 Mockito 替身。
- 结论：
  - 不是现行事故：`pendingRaw==null` 有合法语义（条目不存在）；`leases()` 在 Spring 装配下同源；`claimExecution` 的 null 只在测试替身。
  - 仅作为"契约应显式非 null/或明确 absent"的维护提示，不建议为此做生产重构或改动 `RunStore` 公开契约。
- 方向（低优先级）：如果要收紧，给 `tryClaimExecution` 明确非 null 契约并让替身实现同一契约；`pendingForWrite` 保持"不存在 → 回落合并读"的现有语义即可。

### F4（提示，非现行）安全协作者的可选注入

- 位置：
  - `run/ResumeService.java:241-242` `@Autowired(required=false) SessionGate sessionGate`；`:1485-1487` 为 null 时返回 null（不抢会话门）。
  - `gate/ConfirmGate.java:453-456` `@Autowired(required=false) setPreflight`；`:1989-1994` preflight 为 null 时跳过导出提交校验。
  - `form/GenerativeFormGuard.java:78-84` 通过 `ObjectProvider.getIfAvailable()` 取附件/文件存储。
  - `gate/ToolResourceLocks.java:148-158` `leaseService == null` → `DISABLED`。
- 结论（按当前 Spring 装配）：
  - `SessionGate`、`ToolPreflightService`、`FormAttachmentStore`、`LeaseService` 都是 Spring Bean；`ToolResourceLocks` 的 `LeaseService` 是**必需构造参数**（`@Autowired` 单构造器），生产不会为 null。
  - 这些 `required=false` / null 分支主要服务直接 `new` 的测试装配；**不是现行事故**，也没有证据表明生产 Bean 缺失。
  - 风险仅在未来引入条件装配、局部装配或重构时：缺失 Bean 会让会话门/预检/附件归属/资源锁静默跳过。
- 方向（不要求本轮改）：
  - 新增条件装配时，对安全协作者采用失败关闭或在启动期断言 Bean 存在；
  - 不建议为此做大规模 DI 改造；如后续自然触达相关类，再按需收紧构造器。

### F5（低）前端状态表保留后端不产出的状态；`SUCCEEDED` 会拼出 `approved+succeeded`（小范围清理）

- 位置：
  - `frontend/src/stores/ai.ts:1444` `gateReceiptOfStatus`：`case 'SUCCEEDED' → {decision:'approved', status:'succeeded'}`。
  - `frontend/src/utils/parts.ts:581` `frontendResultStatus`：`SUCCEEDED → succeeded`；`:667` `historyToolCallStatus`：`SHEET_DISABLED → failed`。
  - 相关注释自相矛盾：`parts.ts:566` 说"唯一真实分叉 = SUCCEEDED"，`:640` 说"本表不收录 SUCCEEDED（后端 10 码无此值）"；`stores/ai.ts:4308` 也说响应体表不收录。
- 实际消费者：
  - `gateReceiptOfStatus`：`stores/ai.ts:7056`（`/runs/current` 对账）、`:10077`（单卡权威对账）、`:10262`（恢复队列分流）；
  - `frontendResultStatus`：`parts.ts:1111`（`frontend_tool_result` 帧状态）。
- 为什么不常规/过度：
  - 全仓后端主代码 grep `SUCCEEDED` / `SHEET_DISABLED` **零命中**；`SUCCEEDED` 不是任何当前生产者会发出的值（`RunSnapshot` 只有 DONE/FAILED/CANCELLED 等）。
  - 一个"不存在的状态"被映射成 `approved + succeeded`，即**凭空补出人工批准与成功**；这与"未知结局不得包装成成功"冲突。
- 风险：上游/旧载荷/脏数据出现该字符串时，前端会展示"已批准/已成功"并停止对账；`SHEET_DISABLED` 是已删除能力的残留（Task 3 后无生产者），属无消费者的旧协议分支。
- 最小修正方向：删除 `SUCCEEDED`、`SHEET_DISABLED` 分支及 `types/sse.ts` 联合类型中的 `SHEET_DISABLED`；未知状态统一返回 `null`/`unknown`，由调用方按"未确认"处理。

### F6（重复项，由 Task 4 统一处理，本报告不单独定级）`scenario` 与 `purpose` 双轴：`scenario` 单值且无行为消费者

- 位置：
  - 后端：`form/GenerativeFormRules.java:33`（`scenario` 必填、只能 `CLARIFY`）、`:114`（`SCENARIOS = Set.of("CLARIFY")`）、`:132`（白名单同时含 `scenario` 与 `purpose`）、`:351-355`（强校验 `scenario`）。
  - 前端：`frontend/src/types/form-schema.ts:90-94`（注释"scenario 必填、purpose 可选"）、`:403`（`scenario` 必须非空字符串）、`:418`（原样透传）。
  - 宿主写入：`form/DefinitionSelectionForm.java:572` `form.put("scenario","CLARIFY")`。
  - 提示词：`run/PromptRulePacks.java:66-67` 要求模型只能写 `CLARIFY`，并把 `scenario/purpose/title/fields` 都放进 `form`。
- 实际消费者：
  - 后端只做"是否等于 CLARIFY"的白名单校验；`FormPurposes` 明确"不再按 scenario 推断业务用途"（`form/FormPurposes.java:10`）。
  - 前端 `parseFormSchema` 只校验非空并透传，不按值分支；卡标题/用途判定读 `purpose`（`AiPanel.vue` 的 `formPurposeOf` / `FORM_PURPOSE_TITLE_KEYS`）。
  - 即：`scenario` 的唯一合法值是一个常量，**没有任何业务行为依赖它的取值**。
- 为什么不常规/过度：
  - 两个字段表达同一"用途"维度，其中一个退化为常量；模型被要求多写一个无信息字段，schema/提示词/前后端校验三处都要维护。
  - 项目规范明确"未发布、不做旧协议兼容"；保留空轴属于无消费者的预留字段。
- 风险：协议漂移（有人以为 `scenario` 还能表达 FILTER/REPORT）、模型多写字段导致校验失败、后续重构需要同步三处。
- 最小修正方向（**由 Task 4 统一处理，不在本报告单独改造**）：保留 `purpose` 作为唯一用途轴；从 `FORM_ATTRIBUTES`、`SCENARIOS`、前端类型/解析、宿主写入和提示词中删除 `scenario`；若模型仍可能发旧字段，应在 Task 4 的迁移中拒绝并给明确错误，而不是长期双读。

### F7（低）会话销毁用 JSON 前缀嗅探处理 key 前缀碰撞（小范围清理）

- 位置：`session/AiSessionPurgeService.java:616`（`currentRunId`：值以 `{` 开头 → 当作 null）、`:1491`（`deleteSessionAnchor`：值不以 `{` 开头 → 当作"另一会话的 current 索引"并跳过）、`:1518`（`deleteDiscoveryKeys`：值以 `{` 开头 → 跳过）。
- 实际消费者：会话销毁的枚举/删除主流程（`AiSessionPurgeService` → `SessionPurgeRetryRunner` 周期收敛）。
- 为什么不常规/过度：
  - 用**内容形态**（`{`）推断键的语义，而不是键命名空间/类型；注释承认这是"前缀碰撞"的历史数据形态。
  - 当前 `AiSessionService.isValidSessionId` 只允许正十进制 long（`:85-95`），正常写入不可能产生这种碰撞；这是为历史/未校验数据保留的兼容分支。
  - 项目规范明确不需要旧数据格式兼容；该分支同时把"键内容异常"静默转成"跳过/不存在"，掩盖真实的数据损坏。
- 风险：runId 若意外以 `{` 开头会被当成不存在（漏删/漏收敛）；真正的键冲突被静默吞掉；未来键格式调整时该嗅探成为隐蔽约束。
- 最小修正方向：修正/固定键命名（record 与 current 使用互不前缀包含的 key 族），对不符合当前 key 形态的值**失败关闭并告警**；删除 `startsWith("{")` 分支。若确有一次性历史数据，应在部署迁移中清理，而不是运行期嗅探。

### F8（低）`uiRegionCount` 缺失时 fail-open 披露 UI 工具

- 位置：`tool/ToolRegistry.java:606-621`（`hasUiRegions`：`ctx == null` / `extra == null` / `raw == null` 都返回 `true`）；消费者 `buildTags`（`:598`）→ `forContext` 披露与 `matchesContext` 执行共用同一判据。
- 为什么不常规/过度：
  - 注释明确"缺失即视为存在（fail-open；旧客户端 / curl / E2E 桩不带该键时工具不得静默消失）"；当前前端 `stores/workspace.ts:392` 总会发送该键，因此这是为**不存在的新旧客户端差异**保留的兼容分支。
  - 结果：非 UI 客户端或漏传字段时，UI 工具（导航/工作区动作）被披露且执行判据放行，实际页面没有区域可用。
- 风险：模型看到并调用在当前页面不可用的 UI 工具 → 失败/重试噪声；披露面与真实能力不一致；属于"为 E2E/旧客户端放宽生产判据"。
- 最小修正方向：生产要求显式 `uiRegionCount`；缺失按 0（不披露 UI 工具）或按"未知"失败关闭；如测试/非 UI 调用确需保留，应在测试装配或显式请求标记中开启，而不是生产默认 fail-open。

### F9（低）前端按结果文本包含 `TOOL_ALREADY_CLAIMED` 隐藏工具卡

- 位置：`frontend/src/components/AiPanel/AiPanel.vue:3655-3666` `shouldShowToolPart`：`recoveryText = userTextCode + reason + result`，`blocked` 且不含该字符串时才显示。
- 为什么不常规/过度：
  - 后端已有结构化 `userTextCode`（`tool/ToolResultUserText.java:76` 将 `TOOL_ALREADY_CLAIMED` 映射为文案），前端却把 `reason/result` 的自由文本也纳入判据。
  - 这是展示层的文本路由：结果正文偶然包含该 code（例如模型/历史文本）会误隐藏一张本应显示的卡；反之 code 丢失时又依赖文本兜底。
- 风险：卡片可见性不可预测；排障时"为什么这张卡不见了"取决于文本内容。
- 最小修正方向：只认 `part.userTextCode === 'TOOL_ALREADY_CLAIMED'`（含 `code` 已在段上的情况）；对缺 code 的历史帧明确按"未知/显示"处理，不做文本猜。

### F10（低）真死别名与测试专用公开入口

- `run/RunStore.java:2994-3000` `snapshotNotTerminal(...)` 两个别名：主代码与测试均无调用；实际调用点是 `isSnapshotNotTerminal`（`ConfirmGate.java:1112` 等），`ConfirmGate` 注释还引用了错误的方法名。**这是唯一确认的真死别名**。
- `session/AiSessionService.java:254-263` `exists(String)`：主代码无调用，但测试有消费者（`AiSessionTenantIsolationTest:47,51`）；不是死方法。
- `tool/ToolRegistry.java:504` `allCallbacks()`：主代码零调用，测试有消费者（`ToolRegistryDisclosureTest`、`ToolSchemaRefIntegrityTest`）；属于"为测试存在的只读入口"，不是真死。
- 方向（低优先级小清理）：删除 `snapshotNotTerminal` 别名并修正注释引用；`exists` / `allCallbacks` 暂不动（测试依赖），如未来收敛可改为包内测试入口。

### F11（提示，非现行）测试用构造器/默认实现

- 位置：`gate/ConfirmGate.java:347-383`（6/8 参兼容构造）、`form/GenerativeFormGuard.java:74-93`（无参/包内构造）、`gate/SpToolCallingManager.java:435-470`（6/10/13 参重载）、`gate/ToolPreflightService.java:290` 兼容构造器、`run/FrameStore.java:82-226` 默认方法。
- 结论：生产 Spring 装配使用完整构造器（`ConfirmGate` 10 参 `@Autowired`、`SpToolCallingManager` 15 参 `@Autowired`、`GenerativeFormGuard` 的 Spring 构造器），`FrameStore` 生产实现逐项覆盖默认方法。**不是现行事故，也不建议为此重构构造器**。
- 风险仅在未来新增装配路径误用兼容构造器时出现；届时应优先用测试源内的 builder/factory，而不是继续扩展生产构造器矩阵。

### F12（低）过期注释（只改注释）

- `gate/ConfirmGate.java:1130` 注释说租约键"迁移期也认旧的"；实际 `RunStore.runIdFromLeaseKey`（`:1259,1291`）只认带身份的当前键形，旧键返回 null。
- `run/ClientRequestRegistry.java:307` 注释说"无身份上下文时落 legacy 键形"；实际 `TenantKeyScope.scoped` 无身份直接抛 `IllegalStateException`（`tenant/TenantKeyScope.java:20-40`）。
- `context/RollingSummarizer.java:58-60` 注释说摘要固定前缀"前端/E2E 以它识别"；生产前端无消费者，但 **E2E/测试仍以该前缀断言**（`frontend/tests/history-synthetic-kind.spec.ts:46`、`backend/.../RollingSummarizerTest.java:160-161`）。常量保留，只修注释措辞（"E2E/测试断言"而非"前端识别"）。
- 方向：只改注释；不改常量、不改协议、不需要行为改动。

---

## 3. 重点调用链核对（为什么不是误报）

1. **`interpretHandlerOutcome` 默认成功**：`executeFrontendTool`（`:434`）→ `runRegisteredTool`（`:1374`）→ `normalizeExecutorReturn`（`:1416,1432-1445`），**不经过** `interpretHandlerOutcome`；后者只服务路由 4 的 `runPageHandler`（`:1542-1560`）。当前 AI 可达页面 handler `export.syncJob`/`export.selectDefs` 均返回字符串或 `{ok:false}`，默认成功分支**当前不可达**；结论标"低/潜在"，不是现行事故。
2. **`HostForm.hasIssued` 读异常方向**：`hasIssued` 调 `store.pendingsLenient`（`RunStore.java:3982`），后者在 Redis 读异常时 `return List.of()`（`:3994-4004`），空列表 → `false`，可能重复 HSET/覆盖待决态。`catch` 并非完全不可达（解码异常仍可抛）；只建议 `hasIssued` 改严格/三态，**不改全局 lenient**。
3. **`SUCCEEDED` 无生产者**：`grep -R "SUCCEEDED" backend/src/main/java` 零命中；`RunSnapshot` 的状态集合不含该值。`parts.ts` 注释自己也承认后端 10 码无此值，因此该 case 是死分支，不是正常状态映射。
4. **`scenario` 无行为消费者**：后端只校验 `SCENARIOS`；前端 `parseFormSchema` 只校验非空；`AiPanel` 标题只读 `purpose`；宿主写入固定 `CLARIFY`。结论是"重复轴/常量轴"，不是"正常的结构化校验"。
5. **`uiRegionCount` fail-open 是生产默认**：`ToolRegistry.hasUiRegions` 对 `null` 返回 true；`buildTags` 据此加 `ui:on`；`forContext` 与 `matchesContext` 共用。当前前端总会发该键，但 API/非 UI 客户端会命中 fail-open。

---

## 4. 已核对但**不**列为问题的实现

以下命中过关键字/文本匹配，但沿调用链确认属于正常结构化校验、安全过滤或通用解析，故不作为非常规实现上报：

1. **`ContextOverflow.MARKERS` 文本匹配**（`context/ContextOverflow.java:20-45`）：上游网关无统一错误码，只能用明确越窗措辞把错误映射为 `CONTEXT_OVERFLOW`；不识别用户意图、不路由业务、不伪造成功；失败仍按上游错误如实上报。
2. **`ExcerptGuard` 凭据正则**（`feedback/ExcerptGuard.java:48-74`）：安全过滤（脱敏），不是意图/场景识别。
3. **`ResultViews` 禁用标记正则**（`resultview/ResultViews.java:80,209`）：输出安全过滤。
4. **`InputSanitizer` NFKC/不可见字符归一**（`gate/InputSanitizer.java`）：编码归一，明确"只归一不拦截"。
5. **GF 字段白名单/类型/级联校验**（`form/GenerativeFormRules`）：结构化 schema 校验；`optionsFrom/defaultFrom` 的 `dependsOn` 有真实定义关系校验，不是示例值特判。
6. **`CreateTaskReferenceResolver` 的公允匹配**（`:520-530`）：模糊 `contains` 只产出候选/`AMBIGUOUS`，从不自动选中；精确命中才落库。
7. **`RedisFormAttachmentStore.isScriptUnsupported`**（`:688-699`）：托管 Redis 禁用 EVAL 时的显式降级（`SADD+EXPIRE`）；连接/未知异常仍上抛，不吞故障。仅"not supported"文案较宽，属可观测的已知边界。
8. **`UsageDetails` 反射 + camel/snake 命名兜底**（`:100-125`）：跨供应方 usage 字段的通用读取，只影响 token 统计展示，不参与业务/授权判定。
9. **`SyntheticMessages` 按 metadata 识别合成消息**（`:89-104`）：明确拒绝按正文/固定话术识别，是正面模式。
10. **`ToolRegistry` 的 scope 标签/任务绑定/KB 开关**：通用披露判据，不是按具体工具名特判；`hasUiRegions` 的 fail-open 是唯一被单列的问题（F8）。
11. **`stores/ai.ts` 的三张状态表**：虽然存在 `SUCCEEDED` 死分支（F5），其余映射是前后端协议翻译，且有 D9 一致性锁；不把"多张表"本身当作重复状态机。
12. **内存缓存/第二状态**：`ToolActivityBeacon`（进程内加速）、`RunRegistry`（写出器注册）、`SessionGate`（进程内门 + Redis 锁）、`RunStore.runstate`（轻量状态键）均有原子写/回退/对账语义，不判为"第二权威源"；F4 已确认当前 Spring 注入完整，不作为现行风险。
13. **确定性宿主 toolCallId**（`host-def-form-<taskId>`、`host-nav-<taskId>-r2`）：按 run 隔离的协议设计，不是固定测试 ID；`hasIssued` 是它的去重闸（问题见 F1）。
14. **前端镜像版本闸**：`isCurrentMirror` 只接受 `MIRROR_VERSION` 且每条消息带 `parts`（`stores/ai.ts:2179-2183`），旧版本整份丢弃；`import.meta.env.DEV` 仅日志/审计。不是隐藏旧协议双读。
15. **提示词中的自然语言规则**（`PromptRulePacks`、`ResilientChatService` 系统提示）：是给模型的指令，不是代码按关键字识别用户意图；不作为特判上报。

---

## 5. 未发现项（按用户关注点）

| 关注点 | 结论 | 证据 |
| --- | --- | --- |
| `0021` 特判 | 未发现 | `grep -R "0021" backend/src/main/java frontend/src` 仅命中 `seed/HtaxBusinessData.java`（业务种子），AI 代码零命中 |
| 固定任务 ID / toolCallId 特判 | 未发现 | AI 代码无 `taskId == <常量>`、无 `toolCallId.equals("g1"/"tc-...")`；仅有宿主确定性前缀，属协议设计 |
| 特定模型 / 供应商措辞特判 | 未发现 | 对话代码无 `deepseek/gpt/claude` 分支；模型名只用于来源/配置一致性（`ReasoningOrigin`、`ResilientChatService` 的 providerId/modelId 比较） |
| 按自然语言关键字/正则/示例值识别意图或路由 | 未发现 | 中文/英文文本比较在 AI 生产代码零命中；`ContextOverflow` 是上游错误分类（§4） |
| 测试场景/测试数据伪造状态 | 未发现生产分支 | 无 `@Profile("test")`、`isTest`、测试专用响应；`@Scheduled` 唯一命中是通用日志（且源码无 `@EnableScheduling`） |
| 隐藏旧协议双读双写 | 部分发现 | F5（死状态）、F6（scenario/purpose 双字段）、F7（key 前缀嗅探）、F12（过期兼容注释）；其余历史/镜像版本闸为当前版本严格校验 |

---

## 6. 建议优先级（按 K3 复核）

1. **F1 单独处理**：只改 `hasIssued`（严格读取或三态 + unknown 不下发）；**不改** `RunStore.pendingsLenient` 的全局降级语义。默认全选/自动导出的下游后果仍标待确认，不在本轮扩面。
2. **F6 等 Task 4**：`scenario`/`purpose` 去重与 Task 4 的 GF 收缩同源，由 Task 4 统一删除；本报告不单独改代码。
3. **低优先级小范围清理（随维护窗口）**：F5（删死状态）、F7（key 嗅探）、F8（`uiRegionCount` fail-open）、F9（文本判卡片）、F10（仅删 `snapshotNotTerminal` 别名）、F12（只改注释）。
4. **F2 为潜在低风险**：当前生产不可达；新增页面 handler 前收紧默认分支即可，不列为现行事故。
5. **F3/F4/F11 仅作维护提示**：当前 Spring 装配完整、`LeaseService` 为必需构造参数、生产使用完整构造器；**不做大规模 DI/构造器/状态机重构**。

---

## 7. 审查边界与未验证

- 未运行测试、未启动服务、未做运行时观测；所有结论来自源码/调用链静态核对。
- 未审查测试代码；F10/F11 中"测试使用"仅用于说明生产方法的消费者，不评价测试质量。
- 未覆盖知识库、模型配置、其他业务模块；原 F13（`AiRetryDefaults` 的 WebClient 反射）属模型配置排除范围，已从本报告删除。
- F1 的"默认全选 → 自动启动导出"下游后果**未证实**；`TaskSlotResolver` 只说明默认全选由消费方处理，是否自动导出还需运行时确认。
- F2 的默认成功分支当前页面 handler/注册执行器均不命中，标 **潜在**；新增页面 handler 前应收紧。
- F4 的 Bean 缺失在正常 Spring 装配下不会发生（`SessionGate`/`ToolPreflightService`/`FormAttachmentStore`/`LeaseService` 均有 Bean；`ToolResourceLocks` 的 `LeaseService` 为必需构造参数），未做故障注入验证；不作现行事故。
- 未做运行时验证/压测；所有严重度按"当前生产可达性 + 影响"给出。

---

## 8. K3 复核更正记录（agent-1490，2026-12-07）

只更正本审查报告，未修改代码/测试/配置。按 K3 复核意见调整如下：

1. **F1 确认但降 Medium**：
   - `pendingsLenient` 在 Redis 读异常时返回空列表，`hasIssued` 会得到 `false`，可能重复 HSET 并覆盖待决态；
   - `hasIssued` 的 `catch` 并非完全不可达（解码异常仍可抛），原文"完全不可达"表述已修正；
   - "默认全选 → 自动导出"未证实，保留为待确认，不据此扩大风险；
   - 只建议 `hasIssued` 严格读取/三态 + unknown 不下发，**不改** `RunStore.pendingsLenient` 的全局降级语义。
2. **F2 降 Low**：当前注册执行器走 `normalizeExecutorReturn`；`interpretHandlerOutcome` 只服务页面 handler，现有 AI 可达页面 handler 均返回字符串/结构化值，正常运行不可达；删除"高（潜在）"表述。
3. **F3 改为"提示，非现行"**：`pendingRaw == null` 可以是"条目不存在"的合法语义；`claimExecution` 的 null 回落只在 Mockito 替身；`leases()` 在 Spring 下同 Bean。不作现行事故，不建议重构。
4. **F4 改为"提示，非现行"**：当前 Spring 注入完整；`ToolResourceLocks` 的 `LeaseService` 是必需构造参数。仅保留"未来条件装配/局部装配时失败关闭"的提示，不做大规模 DI 改造。
5. **F11 改为"提示，非现行"**：生产 Spring 使用完整构造器（`ConfirmGate` 10 参、`SpToolCallingManager` 15 参等），`FrameStore` 生产实现覆盖默认方法；不建议构造器重构。
6. **F5/F7/F8/F9 降 Low 小清理**：删除死状态、key 嗅探、`uiRegionCount` fail-open、文本判卡片均按维护窗口小范围处理。
7. **F6 与 Task 4 去重**：`scenario`/`purpose` 双轴由 Task 4 统一删除，本报告不单独改造。
8. **F10 更正**：`AiSessionService.exists` 有测试调用（`AiSessionTenantIsolationTest:47,51`）；`ToolRegistry.allCallbacks` 有测试消费者；仅 `RunStore.snapshotNotTerminal` 是真死别名。
9. **F12 更正**：摘要固定前缀仍有 E2E/测试断言消费者（`frontend/tests/history-synthetic-kind.spec.ts:46`、`RollingSummarizerTest:160-161`），常量保留，只修注释。
10. **F13 删除**：`AiRetryDefaults` 属模型配置排除范围，不纳入本审查。
11. **最终顺序**：F1 单独处理；F6 待 Task 4；其余低优先级小范围随维护清理；**无大规模 DI/构造器/状态机重构**。
