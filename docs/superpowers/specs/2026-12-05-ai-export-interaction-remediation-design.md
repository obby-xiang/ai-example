# AI 导出交互整改设计（2026-12-05）

- 状态：**方案待用户批准，未施工**。本文所有验证项均为施工后的验收建议，当前为 `NOT_RUN`；不代表任何代码已修改。
- 唯一方案权威：K3.1 Pro 最终确认报告（`agent-5ex3pte0/output.log`）。四份 `_ux-analysis-20261205` 报告只作证据参考；与 K3 冲突处一律以 K3 为准。
- 范围：AI 导出交互 11 项问题及配套规范；不涉及代码施工、不涉及导入功能扩展、不新增依赖或新 API。
- 约束：不修改 `ExcelWriter`、不改后端导出顺序、不新增数据库表/列/Redis key、不新增未提交草稿后端接口、不迁移 `el-dialog`、不扩展通用 option 元数据白名单。

## 总览

| # | 主题 | 最终方向 |
| --- | --- | --- |
| 1 | 默认全选、显式空集、刷新恢复 | `selectionInitialized` 事实贯穿 settings/工作区/槽位；默认全选不等于已初始化 |
| 2 | 筛选提交前停留 `SELECT_DEFS` | 人工不提前 `goStep`；AI 不提前推进；宿主预检用精确身份策略 |
| 3 | 思考卡独立滚动 | 每卡独立 `{element, follow, pinTop}`，32px 跟随闸；完成重开回顶 |
| 4 | 计税单元下拉裁剪/撑高 | AI inline 传 body；原生 dialog 传 dialog 内专用 popper 容器；fixed + flip + viewport |
| 5 | 合法筛选零命中 | 0 行是成功终态，仅生成表头；删除异常路径 |
| 6 | 未提交筛选草稿刷新恢复 | 仅在镜像合并白名单补 `exportFilterDraft` |
| 7 | 创建摘要 | 独立 `configSummary` + 固定 schema 的 `conditionSummary`；只展示解析不校验 |
| 8 | 成功恢复/导航技术提示 | 成功静默或一句“已打开任务 #N”；失败/未知真实提示 |
| 9 | AI 选择卡复用 `DefSelector` | `FormRenderer` 内按 `purpose` 分支，不另造卡片 |
| 10 | 列集最小化 | `DefSelector` 只加 `showMeta` / `showIndex` 两个布尔 prop |
| 11 | 本批文案 | 保留/改写/删除/静默四类；不改全仓文案 |

---

## 1. 默认全选、显式空集与刷新恢复

### 问题

人工导出新任务没有默认全选；AI 以 `selectedCodes` 是否为空决定默认全选，无法区分“尚未初始化”和“用户明确清空”。`TaskSlots` 只保存编码列表，空列表的存在性无法往返。

### 根因

空数组同时承担三种语义：

1. 新任务，尚未指定，应默认全选；
2. 默认全选已经展示，但只是系统默认值，不是用户持久化选择；
3. 用户明确清空，应保持空集。

只在 `items` 或 `defCodes` 上看，无法可靠区分。

### 最终方案

**采用 `selectionInitialized`，不把 `pageSelection.isPresent()` 直接视为已初始化。** 页面详情水合只表示“知道了当前值”，不表示“用户做过选择”。

- **持久化事实**：复用任务现有 `settingsJson`，写入 `selectionInitialized=true`；不新增表、列、Redis 键或浏览器存储键。
  - `TaskService.selectDefs` 对非空和空选择都写该标记，与条目更新同事务。
  - 合并保留 `aiCreateKey` / `aiCreateRun` / `importMode` 等所有既有键。
  - JSON 不可解析时应失败并回滚，不得仿照 `setImportMode` 当前“重建空 Map”的方式丢掉其他事实。
- **当前页即时事实**：工作区上下文增加派生布尔值 `selectionInitialized`，不是新存储。
  - 恢复时为 `settingsJson` 标记或已有非空条目。
  - 默认全选时不置真。
  - 用户或 AI 明确改选、清空时立即置真；持久化成功后由服务端标记接续。
  - 保存失败保留本地值并真实警告；刷新后只能以服务端事实为准，不能伪装已保存。
- **槽位往返**：
  - `TaskSlots` 增加同名布尔字段，`toMap/fromValue` 保留；缺省为 `false`。
  - `isEmpty()` 必须把它计入非空判据，避免无 `taskType` 的上下文在 `enrich` 中删掉“显式空但已初始化”的事实。
  - `ContextBuilder.renderTaskSlots` 不向提示词增加这个内部字段。
- **解析规则**：
  - `selectionInitialized = 服务端 settings 标记 || 工作区明确操作标记 || 非空明确候选`。
  - **不得**仅凭 `pageSelection.isPresent()` 置真。
  - `create_task(defCodes=[...])` 非空候选视为已指定；缺失或 `[]` 不写候选，保持未初始化，继续默认全选。
- **AI 默认值**：
  - 非空候选：精确预选。
  - 空候选且 `selectionInitialized=true`：`defaultValue=[]`。
  - 空候选且未初始化：完整目录。
- **人工默认值与保存**：
  - 仅在任务详情就绪、条目为空、未初始化、定义已加载、只读为假、用户尚未操作时默认全选。
  - 默认值不写库；用户改动后再保存。
  - 防抖保存必须有 trailing 最新值和失败重试，不能因为上一次请求 `persisting` 就丢弃后续改动。
  - 点下一步或打开筛选前必须等待在途保存完成。

**持久化保证的边界是“保存成功后刷新不复活”。请求仍在途或保存失败时必须提示，不能承诺绝对 durable。**

### 涉及文件

- `backend/src/main/java/com/example/configmgr/task/service/TaskService.java`
- `backend/src/main/java/com/example/configmgr/ai/slot/TaskSlots.java`
- `backend/src/main/java/com/example/configmgr/ai/slot/TaskSlotResolver.java`
- `backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java`
- `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`
- `frontend/src/types/task.ts`
- `frontend/src/types/workspace.ts`
- `frontend/src/stores/workspace.ts`
- `frontend/src/views/ExportWizardView.vue`

### 单点验证

新任务默认全选；用户清空并等待 `selectDefs([])` 成功后刷新，仍为空且不再默认全选。另以 `create_task(defCodes=[])` 验证仍显示默认全选；以显式空且 `selectionInitialized=true` 验证 AI 卡默认值为 `[]`。同时断言槽位往返未丢标记、其他 settings 键未丢。

---

## 2. 筛选提交前停留 `SELECT_DEFS`，提交后才启动并导航

### 问题

人工和 AI 都在筛选提交前推进了步骤：

- 人工 `nextStep` 先 `goStep` 再开弹窗；
- AI 宿主先 `selectDefs`，再 `goToStep(EXPORT)`；
- 真正创建作业后 `JobService` 本来就会写 `EXPORT`。

### 根因

`STEP_READY` 被当作宿主筛选卡的前置条件，导致 UI 提前推进；筛选取消、拒绝或失败时没有对应的步骤语义。

### 最终方案

#### 人工

- `nextStep` 在选择页只做：非空校验 → 等待并保存选择 → 打开筛选弹窗。
- 不调用 `goStep`，不发 `PUT /step`。
- 取消仅关闭弹窗，选择保留，任务仍为 `SELECT_DEFS`。
- `onFilterLaunched` 收到真实 `Job` 后才：
  - 关闭弹窗；
  - 本地切到 `EXPORT` 并同步 workspace；
  - 接入既有作业跟踪；
  - 后台重新读取任务，以服务端状态对账。
- `export.nextStep` 在 `SELECT_DEFS → EXPORT` 时复用同一“保存并打开筛选卡”helper，不再直接 `goStep`。

#### AI：不提前推进、无需回退

- `parkAfterDefinitionSelection` 保留 `selectDefs`，删除 `goToStep(EXPORT)`，使用返回的 `SELECT_DEFS` 任务构造上下文。
- 仅宿主刚完成配置选择的路径允许 `SELECT_DEFS + items 非空` 挂卡；普通续挂路径仍要求 `EXPORT`。
- **预检身份必须同时满足**：
  - pending 来自服务端 `RunStore`；
  - `name=start_export`；
  - `kind=CONFIRM`；
  - 参数 `taskId` 与当前目标一致；
  - `toolCallId` **精确等于** `ExportStartForm.toolCallId(runId, taskId)`。
- 不允许只做 `startsWith("host-start-export-")`，更不允许读取客户端 `context.step` 作为放行依据。
- 由服务端计算一个窄枚举策略，例如 `HOST_AFTER_DEFINITION_SELECTION`，传给预检；普通模型直调继续走 `EXPORT_ONLY`。
- 该身份策略必须贯穿所有相关重检：
  - `ExportStartForm` 初次挂卡；
  - `ConfirmGate.validateExportSubmission`；
  - `ToolPreflightService.refreshConfirmedExport`；
  - `SpToolCallingManager.applyConfirmedExportInput`；
  - `SpToolCallingManager.verifyApprovedReport`。
- 其余检查——目标一致、条件、指纹、重复作业、任务状态——全部保留。
- **不在 `ConfirmGate` 中提前 `goToStep`，因此不需要失败回退。** `JobService` 真正创建作业后才写 `EXPORT`。

#### 成功、取消、失败

- `start_export` 工具结果 `outcome=ok` 且取得真实 `jobId/taskId` 后，按 `toolCallId` 去重触发 `export_started` 导航；不能因页面 handler 未注册而提前跳过导航。
- `export_started` 已在成功静默集合内，成功导航不新增回执气泡。
- 导航失败只提示“作业已启动，但页面未能打开”，不能把作业说成未启动。
- 拒绝、取消、预检失败、Redis 确认失败均无作业、无成功导航，任务保持 `SELECT_DEFS`。
- 工具失败或未知结果不按成功导航，沿用真实失败/未知提示。

### 涉及文件

- `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`（同步旧注释）
- `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
- `backend/src/main/resources/ai/tools.yaml`
- `frontend/src/views/ExportWizardView.vue`
- `frontend/src/stores/ai.ts`

### 单点验证

宿主卡在 `SELECT_DEFS` 待决时，模型直调 `start_export` 仍被 `STEP_READY` 拒绝；取消宿主卡不推进。随后重新打开并提交，断言提交前没有 `goToStep(EXPORT)`，作业创建后步骤才为 `EXPORT`，且只导航一次。人工路径同时断言取消后仍停留选择页。

---

## 3. 思考卡独立滚动状态

### 问题

当前思考正文只有 `v-show` 和 `overflow-y-auto`，没有卡内 ref、滚动跟随或完成重开定位。

### 根因

主对话已有 32px 跟随闸，但思考卡没有自己的滚动状态；直接复用主对话 `followBottom/pinBottomTo` 又会错误驱动整个消息列表。

### 最终方案

每个 `block.id` 独立保存 `{element, follow, pinTop}`：

| 场景 | 最终行为 |
| --- | --- |
| 流式中展开 | `follow=true`，`nextTick` 后钉到卡内底部 |
| 展开且贴底，新增文本 | 仅该卡跟随到底 |
| 用户上滚，离底 ≥32px | `follow=false`，新增文本不改变 `scrollTop` |
| 用户回到离底 <32px | 恢复跟随 |
| 折叠期间继续流式，再展开 | 定位底部并恢复跟随 |
| 流式结束但仍展开 | 停止跟随，不跳底、不改变阅读位置 |
| 完成后收起再展开 | `follow=false`，明确 `scrollTop=0` |
| 多张思考卡 | 状态、滚动事件和定位互不影响 |

- 只复用主对话的 32px 原则和“DOM 更新后再测量”模式。
- 钉底记录 `pinTop`，与落点相差不超过 1px 的程序化 scroll 回声不解除跟随。
- 不修改主消息列表滚动，不新增依赖，不改 `ReasoningHeader` 的展开职责。

### 涉及文件

- `frontend/src/components/AiPanel/AiPanel.vue`
- `frontend/tests/ai-panel-parts-render.spec.ts` 或同覆盖面的组件测试

### 单点验证

持续追加 reasoning：展开贴底 → 上滚超过 32px 后位置不变 → 回底恢复 → 结束后收起再展开为顶部。另开第二张卡，确认其滚动状态不受第一张影响。

---

## 4. 计税单元下拉不裁剪、不撑高

### 问题

`TaxUnitMultiSelect` 固定 `:teleported="false"`。AI 卡有 `gf-fields` 滚动容器，人工则使用原生 `showModal()` top layer，简单全局改成 `true` 会让 body 弹层被 dialog 遮住。

### 根因

弹层同时受祖先 overflow 和原生 dialog top layer 影响；`z-index` 不能解决。单一 `fixed` 方案没有覆盖两个不同包含上下文。

### 最终方案

已确认当前 Element Plus 2.9.3 支持 `append-to`、`teleported` 和 `popper-options`，无需新增依赖。

- `TaxUnitMultiSelect` 增加 `appendTo?: string | HTMLElement`，默认 `body`。
- 两种场景都使用：
  - `teleported=true`；
  - `strategy:'fixed'`；
  - `flip`；
  - `preventOverflow`，`boundary:'viewport'`、8px padding；
  - 本地下拉及内部 wrap `max-height:min(240px,40vh)`，内部滚动。
- **AI inline 卡**：默认 append 到 body，离开 `gf-fields/article` 的裁剪树。
- **人工原生 dialog**：
  - 在 dialog 内、正文滚动区外放一个专用 popper 容器；
  - select 和 `collapse-tags-tooltip` 都 append 到该容器，保证仍在 top layer；
  - dialog 自身改为限高、`overflow:visible`；
  - 正文滚动移到内层字段容器，标题和底部按钮留在外面。
- `ExportFilterFields` 仅透传该 append 目标；AI 的 `FormRenderer` 不需要新增场景属性。
- 不迁移 `el-dialog`，不调全局 z-index，不删除通用 `gf-fields` 滚动。

### 涉及文件

- `frontend/src/components/export/TaxUnitMultiSelect.vue`
- `frontend/src/components/export/ExportFilterLaunchDialog.vue`
- `frontend/src/components/export/ExportFilterFields.vue`

### 单点验证

在 1280×720 下分别验证 AI inline 卡和人工 modal：字段位于滚动区底部时打开长列表，弹层完整可见、自动翻转、左右不越 viewport、列表内部滚动，卡片及 dialog 高度不被撑开；折叠标签 tooltip 在 modal 中也不被 backdrop 覆盖。

---

## 5. 合法筛选零命中成功，仅生成表头

### 问题

`filterAndWrite` 对“有条件且零命中”主动抛异常，随后删除文件并记 `FAILED/ERROR`。

### 根因

零命中被错误地复用为执行异常，而不是合法结果。

### 最终方案

仅修改 `ExportJobRunner`：

- 删除零命中 `throw`。
- 删除不再使用的 `hasConditions`、`NoMatchingExportRowsException`、`NO_MATCHING_ROWS_MESSAGE` 和专用 `issueMessage(Exception)`。
- 失败处理统一使用现有通用 `issueMessage()`。
- 空列表继续走既有完成、写文件、`TaskFile.rowCount=0` 路径。

**确认 `ExcelWriter` 无需改**：它先写表头，再循环数据行，最后写隐藏 `_meta` 页。最终是可见数据页仅表头，保留既有隐藏 `_meta`。

### 涉及文件

- `backend/src/main/java/com/example/configmgr/job/service/ExportJobRunner.java`
- `backend/src/test/java/com/example/configmgr/job/service/TaxUnitExportExecutionTest.java` 或对应 runner 测试

### 单点验证

单配置、有合法条件、零命中：job 和 item 均 `COMPLETED`，无 ERROR issue，`TaskFile.rowCount=0`，下载文件可打开且数据页只有表头。再保留一个真实 IO/JSON 异常用例，确认仍走失败通道。

---

## 6. 未提交筛选草稿刷新恢复

### 问题

编辑值写入 `part.exportFilterDraft`，镜像会序列化整段，但历史对账的 `mergeToolPartFields` 没保留该字段。

### 根因

问题只在镜像与历史合并白名单；不是缺 Redis 草案接口。

### 最终方案

- 在 `mergeToolPartFields` 增加：
  - `exportFilterDraft = preferMergedValue(target..., source..., mirrorWins)`。
- 保持 `AiPanel` 当前 `part.exportFilterDraft ?? pending.currentValues` 优先级。
- `rebuildPendingCard` 底层 `upsertToolPart` 已执行 `{...existing,...patch}`，不会清除该字段，**无需防御性补丁**。
- 已提交值继续由服务端 confirmed draft 和 pending args 恢复。
- 无镜像或 sessionStorage 被清除时，未提交值回退初始值；不伪造恢复成功。

### 涉及文件

- `frontend/src/stores/ai.ts`
- 对应镜像恢复测试

### 单点验证

修改计税单元但不提交，等待镜像写盘后刷新，恢复值与修改一致；断言服务端 pending args 未被未提交编辑改写。清除镜像后刷新则如实回退初始值。

---

## 7. 创建摘要：全部配置、编码+名称、固定 schema、暂不阻断

### 问题

当前配置行显示裸编码，条件行被泛化为“已设置筛选条件”等；`defCodes=[]` 会通过创建校验且不会进入 `target.defCodes`，符合“未指定，默认全部”的语义。

### 根因

展示文本与结构化摘要职责混杂；前端又丢弃原始 `defCodes` 行的名称信息。把两项合并到 `conditionSummary` 会产生“筛选条件：配置项… · 筛选条件…”的错误语义。

### 最终方案

**采用独立 `configSummary`。**

- `configSummary`：
  - 新建 EXPORT 且 `defCodes` 缺失或为 `[]`，没有初始化事实：**“全部配置项” / “All definitions”**。
  - 非空：按参数顺序显示 `编码（名称）`；名称用 `displayNameFor`，缺失时只显示编码。
  - 后续显式空选择由第 1 项 `selectionInitialized=true` 表示，不与创建时的默认空数组混用。
- `conditionSummary`：
  - 未传、`null`、`{}`、结构不可识别：**“暂未确定”**。
  - 固定读取 `{fields:[{fieldCode,operator,value,defCode?}]}`。
  - 字段 label 来自 `schemaFor`，多配置条件优先按其 `defCode` 对应 schema。
  - operator 用 `ConditionOperators`；无值算子不拼值。
  - 标量数组用 `、`；对象值、未知字段、未知算子或畸形条目显示 `暂未确定`。
  - **不得调用** `normalizeCreateConditions` 做展示，不新增条件通过/拒绝结论。
- 前端分别用 `configSummary` 覆盖 `defCodes` 行、`conditionSummary` 覆盖 `conditions` 行。
- 新字段同步 `PreflightReport`、`asMap`、SSE 类型和两处历史白名单。
- `SseChatEmitter` 实际复用 `TranscriptEntries.displayPreflight`，无需另写过滤逻辑，但其白名单注释需同步。
- **不改 `target`，不改 `impactFact/conditionFact`，不把 `configSummary` 加入 `reportHash`。**
- IMPORT 不展示无关的 EXPORT 条件 schema，不扩大本项范围。

### 涉及文件

- `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- `backend/src/main/java/com/example/configmgr/ai/history/TranscriptEntries.java`
- `backend/src/main/java/com/example/configmgr/ai/history/ConversationTranscriptStore.java`
- `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`（仅同步注释）
- `frontend/src/types/sse.ts`
- `frontend/src/components/AiPanel/AiPanel.vue`

### 单点验证

以 `defCodes=[]` 创建 EXPORT：配置行显示“全部配置项”，不是“（空）”或“暂未确定”；再给一个畸形条件，条件行显示“暂未确定”，预检没有新增失败。对同一事实切换中英文，断言 `target` 和 `reportHash` 不变，刷新后两行均恢复。

---

## 8. 成功恢复/导航默认静默，失败与未知真实提示

### 问题

前端 `SILENT_SUCCESS_UI_EVENTS` 已正确，技术话术主要来自提示词和成功工具回执。

### 根因

模型复述“页面已就绪、任务已绑定、详情已加载、无需重复导航”等面向模型的内部回执，而不是前端回执位漏隐藏。

### 最终方案

- 提示词改为：打开/恢复成功后即收尾，不描述页面、绑定、详情、恢复过程；用户明确要求时最多一句“已打开任务 #N”。
- 成功工具结果缩成短业务事实，例如 `已打开任务 #N`；同页幂等成功也使用同一事实，不写“无需重复导航”。
- 删除所有成功回执中的“页面已就绪/已绑定/详情已加载/可继续执行本页动作”等后缀。
- 部分完成仍保持非成功结果，说明已打开但详情仍在加载，不要求重复导航。
- 失败、超时、无法确认必须保留真实提示和人工出口。
- 不新增前端隐藏层，不扩大 `SILENT_SUCCESS_UI_EVENTS`，不改下载、异步作业等现有非静默边界，也无需新增协议通道。

### 涉及文件

- `backend/src/main/java/com/example/configmgr/ai/run/PromptRulePacks.java`
- `frontend/src/utils/frontend-tools.ts`

### 单点验证

自动恢复成功时不产生 AI 回执气泡，模型收尾不含绑定/详情话术；模拟详情未就绪和无法确认两种结果，均保留非成功状态及可执行提示，未被静默集合吞掉。

---

## 9. AI 选择卡复用 `DefSelector` 表格

### 问题

后端已下发 `purpose=SELECT_DEFINITIONS`，但前端 `FormSpec/parseFormSchema` 丢弃 `purpose`，AI 只能走通用胶囊多选。

### 根因

缺表单用途透传和专用控件分支；无需扩展通用 option 白名单。

### 最终方案

在现有 `FormRenderer` 内分支，不新增 `DefinitionSelectionCard`：

- `FormSpec` 增加并安全透传 `purpose?: string`。
- 当 `purpose=SELECT_DEFINITIONS` 且字段为 `defCodes/multi_select`：
  - 用 `definitionsApi.listDefinitions()` 获取与人工同源的定义。
  - 将该字段控件替换为 `DefSelector`。
  - 继续复用 `FormRenderer` 的 model、required 校验、草稿、提交、取消和只读回填。
- 表格列为：复选框（含表头全选）+ 序号 + 编码/名称/层级/描述。
- 隐藏通用“全选/已选计数”工具条，避免重复。
- 加载失败或定义集合不覆盖表单 options 时显示真实错误并禁用提交，提供重试；**不静默回退胶囊列表**。
- 选择用途下移除 `gf-fields` 的外层纵向限高滚动，让 `DefSelector` 成为唯一纵向滚动区，避免双滚动。
- 不修改后端 `GenerativeFormRules.optionIssues`，不传 `aiRefPrefix`。

### 涉及文件

- `frontend/src/types/form-schema.ts`
- `frontend/src/components/AiPanel/FormRenderer.vue`
- `frontend/src/components/wizard/DefSelector.vue`
- 对应 FormRenderer/AI parts 测试

### 单点验证

AI 卡显示精确列集，表头全选、行选、序号、筛选隐藏后保留已选均正常；默认全选、指定预选和显式空分别正确。提交 payload 仍为 `{defCodes:[...]}`，只读卡按 submitted values 勾选且无操作按钮。

---

## 10. 展示开关最小化，人工导出隐藏两列

### 问题

`DefSelector` 的字段数和依赖列目前恒定显示，导出与导入共用。

### 根因

只有列集差异，没有必要引入 `variant` 状态机。

### 最终方案

只加两个独立布尔 prop：

- `showMeta=true`：控制字段数、依赖两列。
- `showIndex=false`：控制序号列。

调用口径：

- AI 选择卡：`showIndex=true`、`showMeta=false`。
- 人工导出：仅 `showMeta=false`，不额外扩大为其他列变化。
- 人工导入：不传，完整保留现状。
- 不删除 `fieldCount/dependencies` locale 键，不改依赖计算和后端导出顺序。
- 不引入 `variant/full/export` 第三套配置。

### 涉及文件

- `frontend/src/components/wizard/DefSelector.vue`
- `frontend/src/views/ExportWizardView.vue`
- `frontend/src/components/AiPanel/FormRenderer.vue`

### 单点验证

同一组件测试分别挂载三种调用：AI 和人工导出均无“字段数/依赖”，AI 有序号；导入仍有“字段数/依赖”且无序号的默认行为不变。

---

## 11. 本批文案保留、改写、删除与静默

### 问题与口径

本批需要消除内部技术话术和“0 秒”，但不应借机做全仓文案泛化。

| 处置 | 本批项目 |
| --- | --- |
| **保留** | `selectedSummary` 现有依赖顺序说明；`createTaskConsequence`；通用 `selectAll/selectedCount`；导入所需 `fieldCount/dependencies`；`noResults` 的“尚无导出结果”语义；停止/取消区分；timeout/uncertain 提示；折叠工具卡标题；`optionsError` |
| **改写** | 两条创建成功结果去掉“作业/向导”；`allDataHint` 改“未填写条件时，导出全部数据。”；`commonFilters` 改“通用条件”；`launchTitle` 改“确认条件并开始导出”；`schemaLoadFailed` 明确保留已填内容并可重试；恢复失败、部分恢复、identityNotReady 去掉实现词 |
| **删除/替换** | 删除 runner 的零命中 ERROR 文案及异常路径；成功导航回执删除技术后缀；创建卡裸 `defCodes` 行由 `configSummary` 替代，不改通用 `ai.value.empty`；`serverRowsZero` 改“没有符合条件的数据（0 行）” |
| **静默** | 成功导航、恢复、刷新和自动核对；不扩展到失败、拒绝、取消、超时、未知、下载及异步终态 |

思考计时只改本批组件：

- `thinkingLive`：`思考中…` / `Thinking…`
- `thinkingSeconds` 非零保持现有计时格式。
- 零秒新增 `thinkingLessThanSecond`：`不到 1 秒` / `<1s`，由 `ReasoningHeader.timerText` 在 `seconds===0` 时使用。
- 不改其他计时组件。

`ai.card.error.generic` 可改为“本轮未完成”，summary 改“本轮未能完成，请重试。”；停止/取消状态不互换。`storage.note` 可改成面向用户的保留说明，但不新增一轮存储机制改造。

不采纳报告改写 `selectedSummary` 的建议：现有“按依赖顺序导出”是真实业务结果，隐藏两列并不要求删除这句，也不应改成无法说明依据的“正确顺序”。

### 涉及文件

- `frontend/src/locales/zh-CN.json`
- `frontend/src/locales/en-US.json`
- `frontend/src/components/AiPanel/ReasoningHeader.vue`
- 第 5、7、8 项已列文件中的相关旧注释同步

### 单点验证

组件级断言思考首秒不显示“0 秒/0s”，成功恢复不出现绑定/详情话术；0 行下载说明不显示“真实空结果”。其余保留键做快照，确保导入列文案、停止/取消和未知提示未误改。

---

## 施工批次与文件冲突

### 批次 1：选择事实与严格状态机

实施 **#1、#2**。

必须同批或串行，主要冲突：

- `ExportWizardView.vue`：默认选择、保存、`nextStep`、成功回调。
- `DefinitionSelectionForm.java`：默认值与旧推进注释。
- `stores/ai.ts`：成功导航。
- `ToolPreflightService.java`：宿主预检策略。

### 批次 2：以下轨道可并行，但轨道内部顺序固定

| 轨道 | 顺序 | 冲突原因 |
| --- | --- | --- |
| A | **#3 → #7** | 都改 `AiPanel.vue`；#7 还依赖批次 1 的初始化语义 |
| B | **#4 → #9/#10** | 都改 `FormRenderer.vue`；#9/#10 还改批次 1 已触碰的 `DefSelector/ExportWizardView` |
| C | **#5** | `ExportJobRunner.java` 独立 |
| D | **#6** | 批次 1 完成后，`stores/ai.ts` 无其他并行轨道 |
| E | **#8** | `PromptRulePacks.java/frontend-tools.ts` 独立 |

### 批次 3：文案与规范

统一实施 **#11** 和规范增补，避免多个轨道同时改：

- `frontend/src/locales/zh-CN.json`
- `frontend/src/locales/en-US.json`
- `frontend/src/components/AiPanel/ReasoningHeader.vue`
- `AGENTS.md`
- `docs/delivery/development-standards.md`

施工时应在方法级合并并发改动，不以整文件覆盖其他已授权修复。

---

## 明确不做项

- 不改 `ExcelWriter`，不给零命中造特殊 writer 分支。
- 不新增数据库表/列、Redis key、未提交草稿后端 API 或新依赖。
- 不把 `pageSelection.isPresent()` 当作初始化事实，不在保存失败时伪装 durable。
- 不按客户端 `step` 或裸 `toolCallId` 前缀放行预检，不跳过其他预检。
- 不采用“先跳 EXPORT、失败再回退”的补偿状态机。
- 不全局设置 `teleported=true`，不只调 z-index，不删除通用表单滚动区。
- 不扩展通用 option 元数据白名单，不新增另一套 AI 卡片提交/草稿实现。
- 不改导入列、依赖排序、`target` 或 `reportHash` 材料。
- 不改通用 `ai.value.empty`，不把“默认全部配置项”扩散成所有空数组的文案规则。
- 不扩大成功静默到失败、取消、超时或未知，不处理本批之外的“0 秒”和文案。
- 不增加旧协议、旧镜像或旧运行时兼容分支。
- 不修改 `Spring AI` 相关内容，不新增现代 Web 指南依赖或新 API。

## 规范同步

本设计配套规范已按 K3 建议仅做最小增补：

- `AGENTS.md`：ToC 条款补“配置项选择必须区分尚未初始化空集与用户明确清空空集；合法筛选 0 行属于成功终态，不得记为 FAILED 或 ERROR”。
- `development-standards.md` §5.1：补成功文案静默边界，不重复失败真实原则。
- `development-standards.md` §5.2：补思考卡独立滚动与弹层视口/原生 dialog 顶层容器。
- `development-standards.md` 新增 §5.3：选择初始化、0 行成功、摘要展示解析不校验。
- `development-standards.md` §6.1：补宿主预检精确身份规则。

现有 `AGENTS.md:37`、§4.2、§5.1、§5.2、§6.1 已覆盖的静默优先、真实失败、卡片单滚动区和未知不伪造不再重复。

## 当前状态

- 方案：**待用户批准**。
- 施工：**未施工**。
- 测试/构建/服务/浏览器：**NOT_RUN**。
- 本文只定义方案与验收建议；不表示任何 11 项问题已修复。
