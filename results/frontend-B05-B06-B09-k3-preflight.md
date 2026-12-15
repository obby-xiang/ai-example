# 前端 B05 / B06 / B09 — K3.1 Pro 施工前独立复核

- 复核性质：**只读静态 preflight**；定向阅读简报点名的实现、真实生产消费者和既有测试。
- 本轮未修改源码或测试，未运行测试、typecheck、lint、build 或服务，未派子 agent；仅写入本报告。
- 依据：主仓 `AGENTS.md`、`docs/delivery/development-standards.md`、B05/B06/B09 brief 及当前主仓代码。
- 当前基线：主仓 HEAD `baa431ef`；B03 已在 `f48b2d47` 合入，B04 已在 `f75cb05b` 合入。B09 可以执行 F07 的最终原子收口，不再受 B03 未合入阻塞。
- 总结论：**三批可按本报告白名单施工。F07 必须“视图接线 + 删除危险出口 + 既有测试适配”原子完成；B06 的 Excel 展示码和 B09 的新增用户文案须按第 4 节完成跨批接线，不能只完成一半就宣称交互缺陷关闭。**

## 1. B05：DOM / 卡片 / 展示工具

### 1.1 F23：`capUiSnapshot` 的 `regionCount` 确为死参数，应删除

事实链：

- `frontend/src/utils/ai-dom-tools.ts:888-938` 的参数 `regionCount` 只有 `:936` 的 `void regionCount`，不参与任何返回文本、预算或分支。
- 头行已经在调用方 `:645-646` 使用 `selected.length` 成文；`:649` 再把同一值传给 `capUiSnapshot` 是重复传递。
- 全 `frontend` 只有这一处生产调用，既有测试没有直接调用 `capUiSnapshot`。

**最小正确施工：**删除形参、`void` 和“参与头行构造”的失实注释，并删除唯一调用实参；`text` 顺移为新的第五参数。不要为了让参数“有用”而重复改头行，那会扩大快照文本和预算 diff。2000 字符、40 行、文本段 600 字符/12 行、控件优先和尾行语义全部不变。

### 1.2 F23：`readOnlyDefaultExpanded` 确为恒 false 死分支

事实链：

- `frontend/src/utils/blocks.ts:871-873` 无条件返回 false，因此 `:65` 的 `isReadOnlyCard(part) && readOnlyDefaultExpanded(part)` 不可能成立。
- 真正需要保留的是 `requiresAction` 强制展开；`resolveBlockExpanded` 在 `:73-80` 另有同一优先规则，手动收起也不能覆盖待决门卡。
- 生产代码没有 `readOnlyDefaultExpanded` 的其他消费者；直接断言该函数的是既有 `frontend/tests/blocks.spec.ts`。

**最小正确施工：**

1. `isDefaultExpanded` 只保留 `part.kind === 'tool' && part.requiresAction`；
2. 删除 `readOnlyDefaultExpanded` 导出及 `Block.defaultExpanded`/判定注释中的死引用；
3. 同步适配 `blocks.spec.ts` 的 import 和直接调用，把仍需保留的“已决卡默认折叠、负控制不展开”断言落到 `isDefaultExpanded` 或 `groupParts(...).defaultExpanded`；不得只删覆盖。现有 `requiresAction => true` 和手动收起仍为 true 的断言保持。

不得恢复另一套只读展开策略，不改变已决 HITL 默认折叠。

### 1.3 F46：`announcement` 的用户展示面已核清，本批不应新增中文替换 hunk

真实链路只有一处赋值：

- `ai-dom-tools.ts:1112` 保存 `note ?? label`；`note` 是工具动态参数，`label` 来自当前 DOM 的业务标签。
- `peekUiAnnouncement()` 经 `stores/ai.ts:11393` 同步到 `uiAnnouncement`，最终同时进入可见操作条和 `AiPanel.vue:215` 的 `aria-live`，所以确实属于用户/读屏展示面，不只是模型回执。
- 但固定文案已经码化：高亮徽标在 `ai-dom-tools.ts:1104-1106` 使用 `ai.panel.highlightBadge`，操作条/读屏前缀在 `AiPanel.vue:4133-4135` 使用 `ai.panel.uiOperating`。运行时保存的 only 内容是动态业务标签或模型提供的自由文本 `note`，不是可枚举的固定中文模板。

结论：**B05 不修改 announcement 数据形状，不把动态标签/note 翻成第二套键，也不把模型侧 `PAGE_LABELS`、围栏失败原因批量 UI 化。**保留动态文本原样，固定前缀/徽标继续走现有 i18n。B08 无需为本项新增协议字段；若要求机器翻译自由文本 `note`，属于新产品需求，不在本批。

### 1.4 F39：`jobTypeText` 应补齐 JobType 四值，现有中英文词条足够

- `types/job.ts:9` 的 `JobType = EXPORT | PRECHECK | IMPORT | PUBLISH`。
- `jobTypeText` 由 `localizedCardFieldValue` 的 `jobType` 分支调用，再经 `blocks.ts` 的卡片字段投影进入真实卡面；不是无消费者函数。
- 当前只映射 EXPORT，其余三个合法值落入未知编码，确为覆盖缺口。

只允许下列固定映射，未知值仍走现有 `unknownEnumText`：

| JobType | 现有 locale key |
| --- | --- |
| `EXPORT` | `tool.start_export.title`（保持现值） |
| `PRECHECK` | `tool.import.startPrecheck.title` |
| `IMPORT` | `tool.import.startImport.title` |
| `PUBLISH` | `tool.import.startPublish.title` |

四个 key 在 `zh-CN.json`、`en-US.json` 均已存在，B05 无需改 locale，不得新造第二组作业类型文案。

### 1.5 F22：两个重复常量都有当前代码内的同源方案

- `blocks.ts:408` 的 `DEFINITION_DISPLAY_SNAPSHOT_KEY` 直接删除，在现有 `@/types/form-schema` import 中增加已导出的同名常量。快照键字符串、只读选择卡展示和提交白名单不变。
- `tool-summaries.ts` 不必另写一份十态数组，也不必修改 B03 的 `types/ai.ts`。`blocks.ts:897-908` 已有 `TOOL_STATUS_TONE: Record<ToolRunStatus, CardTone>`，它在编译期强制十态完整且顺序与 `TOOL_STATUSES` 当前数组逐项相同。
  - 在 `blocks.ts` 从该 Record 的 keys 派生并导出 `TOOL_STATUSES`；
  - `tool-summaries.ts` 从现有 `@/utils/blocks` import 中复用，删除自己的十态字面量数组；
  - 不导出 tone map，不改状态色，不改 `toolStatusWord(s)` 的返回文本。

这样既无第二份状态清单，也有 `Record<ToolRunStatus, ...>` 的同源完整性检查。不得用仅 `satisfies readonly ToolRunStatus[]` 的数组冒充完整性校验——它只能防多值，不能防漏值。

### 1.6 B05 施工白名单

| 文件 | 允许动作 |
| --- | --- |
| `frontend/src/utils/ai-dom-tools.ts` | 仅删除 `capUiSnapshot.regionCount`、唯一调用实参、`void` 及失实注释。 |
| `frontend/src/utils/blocks.ts` | 简化 `isDefaultExpanded`；删除 `readOnlyDefaultExpanded` 及相关注释；复用 form-schema 快照键；从现有 `TOOL_STATUS_TONE` 派生导出 `TOOL_STATUSES`。 |
| `frontend/src/utils/card-content.ts` | 仅补 `jobTypeText` 三个合法 JobType 分支。 |
| `frontend/src/utils/tool-summaries.ts` | 删除本地十态数组，复用 `blocks.ts` 派生常量。 |
| `frontend/tests/blocks.spec.ts` | 仅适配死函数删除，保留等价展开/折叠断言。 |

`ai-regions.ts`、`ai-suggestions.ts`、`ui-receipt.ts`、`ui-error.ts`、`ui-lifetime.ts`、`error-card.ts` 默认不改；不改 AiPanel、stores、types 或 locale。B08 只需知悉 `readOnlyDefaultExpanded` 删除和 `TOOL_STATUSES` 来源移动，`isDefaultExpanded` 签名不变。

## 2. B06：工作流工具

### 2.1 F41：不能直接用 lodash per-key `debounce` 等价替换，现有自写流程应保留

当前实现不是单纯的 leading + trailing debounce，而是：

1. 以**上次成功写入时间**决定窗口外第一次是否同步写；
2. 窗口内合并最新值，并从最近一次输入起算 trailing；
3. leading 写失败仍建立 pending，出口 `flush` 必须重试；
4. trailing/flush 失败删除节流账，下一次输入可立即重试；
5. 直写、清理、prune、跨身份 toolCallId 取消都要同时管理 pending 和节流账。

对照项目现有 `frontend/node_modules/lodash/debounce.js`：

- `invokeFunc` 在执行业务函数前就清理 `lastArgs`，并无条件推进 `lastInvokeTime`，返回值不影响内部时序；
- 首次 leading 写失败后，lodash 不会替当前实现保留可 `flush()` 的最新参数；
- trailing 失败后也不会依据写入结果清掉内部时钟，下一次输入的立即重试语义不同；
- 单纯改成 `Map<key, debounced>` 只解决不同 key 共用时钟，不能补回上述失败/flush/直写语义。

因此本批**不替换 `scheduleFormDraft` 状态机**，在本报告登记 lodash 无法直接等价表达的业务依据。禁止为套用库而取消第一次同步写、丢失败重试、引入 maxWait 或改变 250ms；也不再手写另一套并行 debounce 工具。

### 2.2 F25：Excel 校验应“稳定码 + 参数 + 分受众成文”，不是把中文换成另一组中文字符串

真实消费者：

- `validateCell` 仅由 `validateRows` 做生产消费；`ExcelRowIssue.reason` 经 `SpreadGrid.validateLocal()` 进入 ImportWizard。
- `ImportWizardView.vue:1457-1462`、`:1556-1561` 把首条 reason 放进用户可见 toast/问题清单；`:1464` 同时把中文 reason 写入模型/诊断 `failureReason`。
- 因而不是所有中文都应删除：用户面应 locale，模型/诊断面仍需中文原因。

**允许的最小形状：**

- `validateCell` 产出稳定问题码及结构化参数；`ExcelRowIssue` 携带该码/参数，并保留明确标注“只供模型/诊断”的中文 `reason`，避免当前模型回执丢信息。
- 增加窄的 Excel 问题展示入口，按码调用 `translate`；B11 在两个 UI 消费点改用该入口并补齐中英文词条，`:1464` 的模型回执继续用中文 reason。
- 码集只覆盖现有规则：`REQUIRED`、`NUMBER`、`DATE_FORMAT`、`DATE_INVALID`、`ENUM`、`BOOLEAN`，并为用户可见的 `duplicateKey` 增加 `DUPLICATE_KEY`（携带 keyText 和首次行号）。不得另造通用校验框架或第二套规则引擎。
- ENUM 参数保留当前最多 6 个选项及省略标记所需信息；不要把整个 optionsJson 或无限选项塞入文案参数。

**规则逐项不变：**空值仍先 trim；required 只影响空值；NUMBER 仍 `Number` + `Number.isFinite`；DATE 仍先 `/`→`-`、同一正则和 `Date.parse`，区分格式错与非法日期；ENUM 空选项仍跳过、value/label 都可匹配、预览仍 6 项；BOOLEAN 的 true/false/是/否/1/0/Y/y/N/n 全集不变；REFERENCE 仍不做本地引用完整性校验；重复主键算法和首次行号不变。

F25 只有 B06 + B11 展示接线及 locale 同集成后才算关闭。不得保留“UI 继续读中文 reason”的兼容出口作为最终结果。

### 2.3 `job-watch`：以当前直接轮询代码为准，brief 的 SSE 描述已过时

当前 `frontend/src/utils/job-watch.ts` 已明确是**任务快照直接轮询**：

- `JobChannelState` 只有 `'polling'`，启动时 `onChannel('polling')` 一次；没有 `connecting/realtime`。
- 没有 `openTaskEvents`、EventSource、`JOB_DONE`、120s 帧空闲看门狗或 SSE→轮询降级路径。
- 固定 3s 只是当前唯一快照节奏，不是“SSE 失效后的兜底”；终态、进度和失败都由 `GET /jobs/{jobId}` 快照驱动。
- hidden 停表、visible 错峰补刷、撞在途 dirty 补发、终态 dispose、abort 和 `onDisposed` 一次仍由当前代码保证。

因此 B06 **不得按旧简报恢复 SSE、增加通道状态或修改轮询状态机**。本文件只允许把当前 `:102` catch 内日志从 6 空格修为 4 空格。`ImportWizardView.vue:281` 仍有旧 SSE 注释，交由 B11 在触碰该视图时刷新，不借注释更新扩大 B06 diff。

### 2.4 B06 施工白名单

| 文件 | 允许动作 |
| --- | --- |
| `frontend/src/utils/form-draft.ts` | 保留现有防抖/节流状态机；仅修 `storage()`、`clearFormDraft()`、`pruneFormDrafts()` 三个 catch 的日志缩进（当前 `:42/:292/:350`），必要时让注释准确指向现有 lodash 例外依据。 |
| `frontend/src/utils/excel.ts` | 仅按 §2.2 为现有单元格/重复主键问题增加稳定码、参数和分受众展示入口；不改模板、OOXML、ZIP、文件名或校验规则。 |
| `frontend/src/utils/job-watch.ts` | 仅当前唯一 catch 的日志缩进；不得重引 SSE。 |

`export-filter-form.ts`、`form-scope.ts`、`wizard-drafts.ts`、`confirm-irreversible.ts`、`spreadjs.ts`、`sheet-tools.ts`、`polling.ts`、`workspace-owner.ts` 默认不改。B06 不改 stores、ImportWizard 或 locale；这些按第 4 节交接。

## 3. B09：设置 / 任务 / 定义 / 数据视图

### 3.1 F07：B03 已合入，必须原子删除 `buildQueryCondition` 危险出口

当前事实：

- `buildConditionOutcome` 已正确区分 `ok/cleared/invalid`；`invalid.issues` 保留 `EMPTY_VALUE/EMPTY_IN` 和字段定位。
- `buildQueryCondition` 仍只是 `buildConditionOutcome(model).condition`，把 invalid 与 cleared 都折成 null。
- 唯一生产消费者是 `DataBrowserView.vue:196`；另一个引用是既有 `condition-draft-roundtrip.spec.ts` 对旧出口的断言。现已具备原子删除条件。

**必须同集成完成：**

1. `DataBrowserView` 改用 `buildConditionOutcome`，展示 computed 和本次 `loadData()` 都不得再把 invalid 当空条件；`browserNote` 在 invalid 时不得显示“未设置字段条件”。
2. `loadData()` 在发请求前分派：
   - `invalid`：展示全部 input issues（字段标签/编码 + EMPTY_VALUE/EMPTY_IN 对应 i18n 文案），**不得调用 `dataApi.listData`**；保留用户草案和既有行，不伪造空结果。
   - `cleared`：唯一允许省略 `params.conditions` 的出口，表示该范围内全部数据。
   - `ok`：仅序列化本次 outcome.condition；不得在视图重写条件压平。
3. invalid 分支须推进 `loadSeq` 或通过同一 try/finally 结构使旧在途请求失效，并正确收口 loading；不能“没发新请求”却让旧请求迟到后覆盖当前输入对应的展示。
4. 合法响应 `content=[] / totalElements=0` 仍写空 rows 和 total=0，显示既有 emptyScope；不得因 0 行走 invalid、catch 或 FAILED。
5. 删除 `types/condition.ts:295-304` 的 `buildQueryCondition` 及兼容注释，不保留委托。
6. `condition-draft-roundtrip.spec.ts` 删除旧 import 和 `buildQueryCondition` 断言，空模型用例继续直接锁 `cleared + condition null + isConditionEmpty`；其余 ok/invalid/issues/BETWEEN 断言不降低。

F07 的 input issue 展示缺少现成词条，需第 4 节所列 B11 locale 同集成；不得把原始 `EMPTY_IN` 等技术码直接当用户文案，也不得复用 NUMBER/DATE/RANGE 的错误含义。

### 3.2 F17：五个文本数字入口都要在 API 前拒绝非法有限数

真实入口不止 `numberOrNull`：

- 手填模型：`manualForm.maxContext/maxOutput` 在 `addManualModel` 中直接 `Number(...)`，`abc` 会成为 NaN，序列化后可能变 null。
- 默认参数：`temperature/topP/maxTokens` 经 `numberOrNull`，非法值与“用户留空”都变 null，等同于静默清值。

最小施工：

- 用一个本文件内的窄解析结果区分“空值”与“非法值”：trim 后空串仍是 null/手填模型省略字段；非空且 `Number.isFinite(Number(text))` 才成功；否则返回失败，不得把失败也编码成 null。
- 两组提交各自先校验全部字段并标注**具体字段错误**，任一项非法即在 `withBusy` 和 API 之前返回；不得调用 `addModel` / `updateDefaults`，不得清空或改写用户原文。
- 合法数字仍按当前 `Number` 口径提交；0、合法小数及后端可裁决的其他有限数不得被本批新增范围规则拦截。temperature/topP/maxTokens 和 maxContext/maxOutput 的上下限、整数要求仍由后端最终裁决。
- 错误文案通过现有 `ai-settings-copy` 键表和双 locale 提供，不能硬编码中文 toast 或显示后端原始 message。既有合法保存、脏值保留、providerId 十进制字符串和默认模型 legacy/invalid 临时选项不变。

### 3.3 F27：反馈时间复用现有 `formatDateTime`

`AiFeedbackView.vue` 只删除模板里的 `updatedAt?.replace(...).slice(...)`，改为 `formatDateTime(item.updatedAt)` 并增加现有工具 import。数据源、只读列表、updatedAt 排序、空值 fallback 和接口不变。

### 3.4 F22：路由常量可直接修；三个定义辅助函数不得盲目合并

- `DefinitionsView.vue:412` 改为从 `@/router` 导入并使用 `ROUTE_NAMES.dataBrowser`，query 和导航不变。
- `levelType/levelLabel/dependenciesOf` 与 B11 `DefSelector` 看似重复，但 `dependenciesOf` 当前并不等价：DefSelector 明确排除 `def.deps === def.code` 和自引用 REFERENCE，DefinitionsView 当前展示原始依赖含自身。直接抽同一函数会改变其中一侧事实展示。
- 本批**不新增通用定义工具、不单方面修改 DefSelector、不自行裁定自依赖语义**。B09 只修路由常量；层级标签/色调的复用和依赖函数的语义命名由 B11 定向复核后同集成。未接线前 F22 的这部分只登记移交，不宣称关闭。

### 3.5 F24：使用现有 lodash `orderBy` + `findLast`，保留两种不同顺序口径

- `items` 用 `orderBy(props.job?.items ?? [], [item => item.defCode], ['asc'])`，返回新数组、稳定按 defCode 升序，替代手写 sort 比较器。
- `currentDefCode` 的“第一个 RUNNING”仍对**原始 job.items 顺序**调用 `.find`，不能对排序后的 items 找，也不能换成 findLast。
- “否则最后一个 processed > 0”用 `findLast(list, predicate)` 替代 `[...list].reverse().find`，仍对原始顺序取最后一个。
- 不改分组、进度、问题明细、indeterminate 或取消按钮。

### 3.6 F11 与 B09 白名单

对本批 7 个脚本定向检索未发现 `if (...) return` 的无大括号命中，不制造全文件格式 hunk。

| 文件 | 允许动作 |
| --- | --- |
| `frontend/src/views/DataBrowserView.vue` | 仅 F07 三态分派、input issues 展示及必要的摘要/loading/last-wins 收口。 |
| `frontend/src/types/condition.ts` | 仅删除 `buildQueryCondition` 及其兼容注释；其余 B03 契约不动。 |
| `frontend/tests/condition-draft-roundtrip.spec.ts` | 仅移除旧出口引用，保留/改写等价三态断言。 |
| `frontend/src/views/AiSettingsView.vue` | 仅手填模型两个字段和默认参数三个字段的非法有限数阻断、字段错误展示及对应提交接线。 |
| `frontend/src/views/AiFeedbackView.vue` | 仅复用 `formatDateTime`。 |
| `frontend/src/views/DefinitionsView.vue` | 仅 `ROUTE_NAMES.dataBrowser` import 和 openData 使用；不在本批抽定义辅助工具。 |
| `frontend/src/components/JobProgress.vue` | 仅引入现有 lodash `orderBy/findLast` 并替换上述两处。 |

`TaskCenterView.vue`、`TaskWizard.vue` 默认不改；不改 stores、api、后端、请求/响应字段或路由定义。B09 的 locale/设置 copy 交接见下节。

## 4. 跨批交接与集成门禁

1. **B03 → B09（本批必须关闭）**：B03 已提供三态 outcome；B09 同集成完成 DataBrowser 接线、删除 `buildQueryCondition`、适配既有测试。任何最终 diff 不得再保留该危险出口或旧断言。
2. **B05 → B08（通知，无组件施工）**：`readOnlyDefaultExpanded` 被删除，`isDefaultExpanded` 签名和 requiresAction 行为不变；`TOOL_STATUSES` 改由 blocks 的现有完整 Record 派生。B08 不需为此新增本地状态或重复类型。
3. **B06 → B11（F25 必须同集成）**：B11 在 ImportWizard 两个用户展示点消费 Excel 稳定码/参数的展示入口，模型 `failureReason` 继续中文；补齐对应 zh/en 词条。B11 同时刷新该文件过时的“SSE + 轮询兜底”注释为当前直接轮询，但不实现任何 SSE。缺任一侧不得宣称 F25 用户面关闭。
4. **B09 → B08/B11（F17 文案）**：B08 的 `ai-settings-copy` 键表增加本页非法数字字段错误所需窄 key；B11 增加 zh/en 文案。不得新增通用表单校验协议。
5. **B09 → B11（F07 文案）**：B11 增加 `EMPTY_VALUE` / `EMPTY_IN` 的用户可读中英文词条（含字段参数），与 DataBrowser 接线同集成；不改变条件 schema 或 API。
6. **B09 → B11（F22 后续）**：B11 定向复核 DefSelector 与 DefinitionsView 的层级标签/色调复用；依赖函数先明确“是否排除自身”的业务语义再共享，禁止强行合并。路由常量修复不等待 B11。
7. B04 已移交的 B07 `taskStepText`、B08 `UploadHandoffDisplayStatus` 不属于本三批，不得顺带修改 workspace/AiPanel 或宣称相关交互已关闭。

## 5. 禁止项与后续验证边界

- 禁止新增/升级依赖；lodash、现有 i18n、formatDateTime、ROUTE_NAMES 和现有类型/常量足够。
- 禁止新增通用防抖器、通用 Excel 校验框架、通用定义领域层、第二套条件状态机、SSE 通道、后端字段或持久化协议。
- 每步仍按简报用 Read → Edit 精确修改；不得整文件重写、批量替换或借格式化扩大 diff。
- 本 preflight 没有运行任何验证。施工后必须按各自简报执行 typecheck/lint 和既有测试必要适配；真实浏览器、合法 0 行、非法 IN 空值、显式清空、设置页非法数字、Excel 校验及草稿首次写/失败重试/pagehide flush 均需按实际执行情况记录，未执行写 `NOT_RUN`。
- 施工完成后仍须由不同 DeepSeek 对最终 diff 逐 hunk 独立复审并明确 APPROVED，再交 K3.1 Pro；本报告不是施工后的代码批准或测试通过证据。
