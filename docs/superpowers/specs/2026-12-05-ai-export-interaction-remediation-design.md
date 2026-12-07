# AI 导出交互整改设计（2026-12-05）

- 状态：**整改设计 + 交付记录**。当前主线已交付：选择卡 `86e4295c`、规范 `a661d358`、第二批 `bb242c76`、表头只读 `f50f439a`。其中 `bb242c76` 仅为“第二批整改”提交主题登记，不代表第 2 批轨道所有条目完成或验收。除此之外的条目按正文的候选/证据门禁执行；本文不把并行 worktree 或未执行的验收计为已交付。
- 唯一方案权威：2026-12-05 用户最新裁定（本文件已按裁定刷新）。冲突时优先级为：用户裁定 > K3.1 Pro 最终调整分析（`agent-s4wjwsjv/output.log`）> 本文旧稿；四份 `_ux-analysis-20261205` 报告只作证据参考。
- 本次增补：新增 #12～#14 已按 DeepSeek 只读报告做 K3.1 Pro 轻量复核；仅抽查报告定位，不扩展为全仓排查。#12、#14 已纳入设计；#13 的进入即发布时序已确定可施工，B/A/C 分支仍为证据门禁项。施工与验收以主线提交和真实回归为准。
- 范围：原 AI 导出交互 11 项及新增 AI 恢复/思考渲染 3 项；不新增导入功能扩展、不新增依赖或新 API。本文不替代施工记录、并行支线报告或真实回归结论。
- 约束：不修改 `ExcelWriter`、不改后端导出顺序、不新增数据库表/列/Redis key、不新增未提交草稿后端接口、不迁移 `el-dialog`、不扩展通用 option 元数据白名单。

## 总览

| # | 主题 | 最终方向 |
| --- | --- | --- |
| 1 | 草稿选择权威、显式空集、刷新恢复 | 已持久化草稿（含 `selectionInitialized=true` 的显式空集）权威；`create_task` 非空候选只在尚未首次持久化时使用；未初始化才默认全选 |
| 2 | 筛选提交前停留 `SELECT_DEFS` | 人工先 `selectDefs` 成功再立即开筛选，不提前切步；AI `export.selectDefs` 异步真实持久化，保存失败不得返回成功；宿主预检用精确身份策略 |
| 3 | 思考卡滚动与呼吸 | 每卡独立 `{element, follow, pinTop}`，32px 跟随闸；`live` 时图标/标题复用既有呼吸动画，完成即移除 |
| 4 | 计税单元下拉裁剪/撑高 | AI inline 传 body；原生 dialog 传 dialog 内专用 popper 容器；fixed + flip + viewport |
| 5 | 合法筛选零命中 | 0 行是成功终态，仅生成表头；删除异常路径 |
| 6 | 未提交筛选草稿刷新恢复 | 筛选卡数组草稿走主镜像；只补 `mergeToolPartFields` 的 `exportFilterDraft` 合并 |
| 7 | 创建摘要 | 独立 `configSummary` + 固定 schema 的 `conditionSummary`；未指定/不可解析统一“暂未确定”，绝不推断“全部配置项” |
| 8 | 成功恢复/导航技术提示 | 成功静默或一句“已打开任务 #N”；失败/未知真实提示 |
| 9 | AI 选择卡复用 `DefSelector` | 编辑态表格只改 `defCodes`；提交时冻结 `definitionDisplaySnapshot`，已决卡只读快照 |
| 10 | 列集最小化 | `DefSelector` 只加 `showMeta` / `showIndex` 两个布尔 prop |
| 11 | 本批文案 | 保留/改写/删除/静默四类；计时统一向上取整，不改全仓文案 |
| 12 | 思考中刷新后多卡 | 四个在途恢复入口重开末尾 `text/reasoning` 段；保留段身份与计时锚，不改全局 reducer 或后端 |
| 13 | 异常终止与恢复提示时机 | 单根因尚未证实；先抓同刻 store/网络/后端证据，再按自动恢复、transcript、probe/reattach 三路径分流 |
| 14 | 思考 Markdown 源码 | 复用现有 `renderMarkdown`、净化、缓存和 Mermaid 管线；流式按 `part.streaming`，不另造渲染器 |

---

## 1. 草稿选择权威、显式空集与刷新恢复

### 问题

人工导出新任务没有默认全选；AI 以 `selectedCodes` 是否为空决定默认全选，无法区分“尚未初始化”和“用户明确清空”。`TaskSlots` 只保存编码列表，空列表的存在性无法往返。页面恢复或工作区的瞬时编辑还会覆盖任务已保存的草稿选择。

### 根因

空数组同时承担三种语义：

1. 新任务，尚未指定，应默认全选；
2. 默认全选已经展示，但只是系统默认值，不是用户持久化选择；
3. 用户明确清空，应保持空集。

只在 `items` 或 `defCodes` 上看，无法可靠区分。原实现又按“页面非空选择 → 任务条目 → `create_task` 候选”解析，把页面瞬时值放在已保存草稿之前；页面恢复只读 `task.items`，没有显式空集的持久化标记；`TaskService.selectDefs` 也只写条目和步骤。`CreateTaskDraftStore` 虽有 `read`，生产链路只观察到写入，不能把它当作已经生效的权威来源。

### 最终方案

权威顺序唯一，且必须按此顺序裁决：

1. **草稿任务已持久化选择**，包括 `selectionInitialized=true` 的显式空集；
2. **尚未首次持久化时的 `create_task` 非空候选**；
3. **未初始化时默认全选**。

页面选择和工作区只承载编辑与展示，不得覆盖已保存草稿。

- **持久化事实**：复用任务现有 `settingsJson`，写入 `selectionInitialized=true`；不新增表、列、Redis 键或浏览器存储键。
  - `TaskService.selectDefs` 对非空和空选择都在同一事务中更新条目并写该标记。
  - 合并保留 `aiCreateKey` / `aiCreateRun` / `importMode` 等所有既有键。
  - JSON 不可解析时应失败并回滚，不得仿照 `setImportMode` 当前“重建空 Map”的方式丢掉其他事实。
- **后端解析**：`TaskSlotResolver` 先取任务已持久化选择；仅当尚无首次持久化事实时才使用非空 `create_task` 候选；仍未初始化才默认全选。**不得**把 `pageSelection.isPresent()` 或页面瞬时非空值当作初始化或已保存事实。
- **当前页即时事实**：工作区上下文增加派生布尔值 `selectionInitialized`，只用于本页 UI 初始化与提示，不是新存储，也不进入后端权威裁决。
  - 恢复时为 `settingsJson` 标记或已有非空条目。
  - 默认全选时不置真。
  - 用户或 AI 明确改选、清空时立即置真并走真实保存；保存失败保留可辨识的未保存编辑并真实警告。
- **槽位往返**：
  - `TaskSlots` 增加同名布尔字段，`toMap/fromValue` 保留；缺省为 `false`。
  - `isEmpty()` 必须把它计入非空判据，避免无 `taskType` 的上下文在 `enrich` 中删掉“显式空但已初始化”的事实。
  - `ContextBuilder.renderTaskSlots` 不向提示词增加这个内部字段。
- **解析补充规则**：
  - 已持久化草稿（含显式空）优先于页面当前值和 `create_task` 候选，刷新恢复不得把显式空重新变成默认全选。
  - `create_task(defCodes=[...])` 非空候选只在该任务尚未首次持久化时使用；缺失或 `[]` 不写候选，保持未初始化，继续默认全选。
  - 工作区 `selectionInitialized` 只反映本页已知事实，不得覆盖服务端标记。
- **AI 默认值**：
  - 已持久化：精确使用持久化选择；显式空时 `defaultValue=[]`。
  - 未持久化且非空候选：精确预选。
  - 未持久化且无候选：完整目录。
- **明确导出的创建边界**：用户已明确导出任务时，配置项或筛选条件尚未识别不得阻断创建、产生错误卡或中断对话。`导出0021的配置项` 应将 `0021` 解析为公共 `taxCalcCommunityCode` 条件，`defCodes=[]` 保持未初始化并进入可选择配置的创建流程；普通 `创建导出配置任务` 同样允许配置项暂未确定。非法任务类型、真实执行失败与未知结局仍按真实错误处理。
- **人工默认值与保存**：
  - 仅在无已持久化草稿、任务详情就绪、条目为空、未初始化、定义已加载、只读为假、用户尚未操作时默认全选。
  - 默认值不写库；用户改动后再保存。
  - 防抖保存的 trailing 最新值和失败重试只服务编辑体验，不参与草稿权威裁决；不能因为上一次请求 `persisting` 就丢弃后续改动。
  - 点下一步或打开筛选前必须等待在途保存完成（见第 2 项）。

**持久化保证的边界是“保存成功后刷新不复活”。请求仍在途或保存失败时必须提示，不能承诺绝对 durable；未保存/失败后的本地选择由清单 P8 的 pending 选择镜像恢复（字段、写入与清理见矩阵 M5），#1 不能单独支撑这一层，也不能用旧服务端快照覆盖失败后的本地草稿。**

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

已保存草稿选择 A、页面未保存选择 B 时，`TaskSlotResolver` 必须解析为 A。新任务默认全选；用户清空并等待 `selectDefs([])` 成功后刷新，仍为空且不再默认全选。另以 `create_task(defCodes=[])` 验证仍显示默认全选；以显式空且 `selectionInitialized=true` 验证 AI 卡默认值为 `[]`。同时断言槽位往返未丢标记、其他 settings 键未丢。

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

- `nextStep` 在选择页只做：非空校验 → 等待 `persistStepData`/`selectDefs` 成功 → 立即 `filterLaunchOpen=true`。
- 不调用 `goStep`，不发步骤 PUT；保存仍在途或失败时不得打开筛选。
- 取消仅关闭弹窗，选择保留，任务仍为 `SELECT_DEFS`。
- `onFilterLaunched` 收到真实 `Job` 后才：
  - 关闭弹窗；
  - 本地切到 `EXPORT` 并同步 workspace；
  - 接入既有作业跟踪；
  - 后台重新读取任务，以服务端状态对账。
- `export.nextStep` 在 `SELECT_DEFS → EXPORT` 时复用同一“保存并打开筛选卡”helper，不再直接 `goStep`。

#### AI：不提前推进、真实持久化、无需回退

- `export.selectDefs` 页面处理器改为异步：先计算并固定本次编码快照，更新页面选择，再调用与人工相同的持久化 helper（真实 `tasksApi.selectDefs`）。
- 只有保存成功才返回工具成功，并同步刷新后的任务/workspace；保存失败保留可辨识的未保存编辑并返回 `{ok:false}`。**不得只写 `selectedDefs` 和 workspace 就返回成功。**
- 保留任务代次、只读和 lifetime 守卫；迟到代次不得覆盖新任务。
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

人工点下一步时，请求顺序必须是 `selectDefs` 成功 → 打开筛选，且没有步骤 PUT；取消筛选仍保留已保存选择。AI 改选 B 时，工具成功响应必须发生在 `selectDefs(B)` 成功之后，刷新任务条目为 B；模拟保存失败必须返回 `{ok:false}` 且不导航、不显示成功。宿主卡在 `SELECT_DEFS` 待决时，模型直调 `start_export` 仍被 `STEP_READY` 拒绝；取消宿主卡不推进。随后重新打开并提交，断言提交前没有 `goToStep(EXPORT)`，作业创建后步骤才为 `EXPORT`，且只导航一次。

---

## 3. 思考卡独立滚动与呼吸状态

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

#### 呼吸表现

- `live=true` 时，思考图标容器使用既有 `animate-breathe`，标题使用既有 `animate-breathe-text`。
- `live=false` 时两者都不挂动画类；完成态不补呼吸、不保留淡出假象。
- 直接复用 `tailwind.config.js` 中已有 keyframes 和 `AiPanel` 的既有用法，不新增 keyframes、组件或依赖，不绕过减少动效约定。
- 文案 `思考中…` / `Thinking…` 与第 11 项一致。

### 涉及文件

- `frontend/src/components/AiPanel/AiPanel.vue`
- `frontend/src/components/AiPanel/ReasoningHeader.vue`
- `frontend/tests/ai-panel-parts-render.spec.ts` 或同覆盖面的组件测试

### 单点验证

持续追加 reasoning：展开贴底 → 上滚超过 32px 后位置不变 → 回底恢复 → 结束后收起再展开为顶部。另开第二张卡，确认其滚动状态不受第一张影响。流式态断言图标和标题均带既有呼吸类；结束后两者均移除，展开状态和计时不受影响。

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

生成式表单已有完整草稿链：`draft` → `updateFormDraft` → `scheduleFormDraft`，恢复时 `presentGenerativeForm` 调用 `loadFormDraft`。筛选卡不是 `activeForm/FormRenderer`，其数组草稿直接写入 `part.exportFilterDraft`，不应硬套只接受 `Record<string, unknown>` 的 `form-draft`。主镜像会序列化完整 `parts`，因此草稿已经能写盘；真正漏点在历史/镜像对账：`mergeToolPartFields` 合并了 `submittedValues` 等字段，却没有 `exportFilterDraft`，镜像里的编辑值会被丢弃。

### 最终方案

只在 `mergeToolPartFields` 增加一个合并字段：

```ts
target.exportFilterDraft =
    preferMergedValue(target.exportFilterDraft, source.exportFilterDraft, mirrorWins)
```

- 保持 `AiPanel` 当前 `part.exportFilterDraft ?? pending.currentValues` 优先级。
- `rebuildPendingCard` 底层 `upsertToolPart` 已执行 `{...existing,...patch}`，不会清除该字段，**无需防御性补丁**。
- 已提交值继续由服务端 confirmed draft 和 pending args 恢复。
- 不复用或改造 `form-draft`，不新增 sessionStorage 键、服务端未提交草稿 API 或其他存储。
- 无镜像或 sessionStorage 被清除时，未提交值回退初始值；不伪造恢复成功。

### 涉及文件

- `frontend/src/stores/ai.ts`
- 对应镜像恢复测试

### 单点验证

修改计税单元但不提交，等待镜像写盘后刷新，恢复值与修改一致；断言服务端 pending args 未被未提交编辑改写。清除镜像后刷新则如实回退初始值。

---

## 7. 创建摘要：实际内容、编码+名称、固定 schema、暂未确定

### 问题

当前配置行显示裸编码，条件行被泛化为“已设置筛选条件”等；把缺失或 `defCodes=[]` 推断成“全部配置项”，是把默认选择行为错误投射到创建事实。

### 根因

展示文本与结构化摘要职责混杂；前端又丢弃原始 `defCodes` 行的名称信息。把两项合并到 `conditionSummary` 会产生“筛选条件：配置项… · 筛选条件…”的错误语义。

### 最终方案

**采用独立 `configSummary`。**

- `configSummary`：
  - 缺失、`null`、`[]`、形状不可识别：统一 **“暂未确定” / “Not determined”**；任何情况下不得显示“全部配置项”。
  - 非空：只按实际参数顺序显示 `编码（名称）`；名称用 `displayNameFor`，缺失时只显示实际编码。
  - 默认全选仍只由第 1 项的“未初始化”状态驱动；摘要不得反推初始化状态，也不得参与 `target`、`impactFact/conditionFact` 或 `reportHash`。
  - 续用既有任务时只展示任务中实际存在的条目，不补推断“全部”。
- `conditionSummary`：
  - 未传、`null`、`{}`、结构不可识别：统一 **“暂未确定” / “Not determined”**；不得泛化成“已设置筛选条件”。
  - 固定读取 `{fields:[{fieldCode,operator,value,defCode?}]}`。
  - 字段 label 来自 `schemaFor`，多配置条件优先按其 `defCode` 对应 schema。
  - operator 用 `ConditionOperators`；无值算子不拼值；等值算子展示为 `字段：值`。
  - 标量数组用 `、`；对象值、未知字段、未知算子或畸形条目显示“暂未确定”。
  - **不得调用** `normalizeCreateConditions` 做展示，不新增条件通过/拒绝结论。
- 前端分别用 `configSummary` 覆盖 `defCodes` 行、`conditionSummary` 覆盖 `conditions` 行。
- 新字段同步 `PreflightReport`、`asMap`、SSE 类型和两处历史白名单。
- `SseChatEmitter` 实际复用 `TranscriptEntries.displayPreflight`，无需另写过滤逻辑，但其白名单注释需同步。
- **不改 `target`，不改 `impactFact/conditionFact`，不把 `configSummary` 加入 `reportHash`。**
- 展示解析只做展示，不校验、不阻断创建、不影响后续卡。
- IMPORT 不展示无关的 EXPORT 条件 schema，不扩大本项范围。

摘要示例：

| 输入 | 配置行 | 条件行 |
| --- | --- | --- |
| 创建导出配置任务 | 暂未确定 | 暂未确定 |
| 导出 0021 税则配置 | MERP_HTAX_SS_140（税则配置） | 计税单元：0021 |
| 导出税则配置、计税单元配置 | MERP_HTAX_SS_140（税则配置）、MERP_HTAX_SS_030（计税单元配置） | 暂未确定 |

### 涉及文件

- `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- `backend/src/main/java/com/example/configmgr/ai/history/TranscriptEntries.java`
- `backend/src/main/java/com/example/configmgr/ai/history/ConversationTranscriptStore.java`
- `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`（仅同步注释）
- `frontend/src/types/sse.ts`
- `frontend/src/components/AiPanel/AiPanel.vue`

### 单点验证

分别用缺失和 `defCodes=[]` 创建 EXPORT：配置行均为“暂未确定”，绝不出现“全部配置项”。非空编码仍显示编码及已有名称；畸形条件显示同一缺失文案。逐条覆盖上表三例，确认展示解析没有新增校验、没有阻断创建、没有改变后续卡行为。对同一事实切换中英文，断言 `target` 和 `reportHash` 不变，刷新后两行均恢复。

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
  - 编辑态表格操作只更新原有 `defCodes: string[]`，顺序和内容语义不变。
  - 继续复用 `FormRenderer` 的 model、required 校验、草稿、提交、取消。
- 表格列为：复选框（含表头全选）+ 序号 + 编码/名称/层级/描述。
- AI 选择卡只呈现表格：不渲染层级筛选按钮组、搜索/筛选条件输入框或其他表格上方工具条；这些控件不得只通过 CSS 隐藏。人工导入/导出页面的既有筛选能力保持不变。
- 隐藏通用“全选/已选计数”工具条，避免重复。
- 加载失败或定义集合不覆盖表单 options 时显示真实错误并禁用提交，提供重试；**不静默回退胶囊列表**。
- 选择用途下移除 `gf-fields` 的外层纵向限高滚动，让 `DefSelector` 成为唯一纵向滚动区，避免双滚动。
- 不修改后端 `GenerativeFormRules.optionIssues`，不传 `aiRefPrefix`。

**提交展示快照（新增）：**

- 提交时冻结当次表格的**全部**配置项及选择状态，不得只保留所选项：`definitionDisplaySnapshot` 每行包含展示字段与选择状态，`defCodes` 仍是实际选中编码。
- 该键作为 `submittedValues` 中与 `defCodes` 并列的展示元数据；`defCodes` 本身不改形、不嵌对象。
- 复用既有 `submittedValues → PendingToolCall.resultText → SSE/history toolCallStates → 镜像` 链路，不新增表、Redis key、接口或 `ToolPart` 字段，也无需新增 merge 白名单项。
- 已决卡和刷新后的历史卡只读完整提交快照，保留未选行并以只读选择状态区分，不实时反查定义；不增加旧数据兼容分支。
- `GenerativeFormGuard` 仅对 `purpose=SELECT_DEFINITIONS` 做窄入口：业务校验仍只校验 `defCodes`，另校验全量快照形状、编码唯一性、选择状态与 `defCodes` 精确一致及既有大小上限；普通表单继续拒绝该键。
- 前端提交前业务校验同样只接收原选择值，展示元数据只进入最终提交结果，避免被当成新表单字段。标签必须国际化，禁止向用户展示 `codes`、`defCodes`、`definitionDisplaySnapshot` 等内部字段名。
- `optionsFrom.sourceId` 动态选项卡已有类似漂移（只读卡挂载仍重新调用 `formOptionSource`），本次只记录该已证实问题，不扩大施工。

### 涉及文件

- `frontend/src/types/form-schema.ts`
- `frontend/src/components/AiPanel/FormRenderer.vue`
- `frontend/src/components/AiPanel/AiPanel.vue`
- `frontend/src/stores/ai.ts`
- `frontend/src/components/wizard/DefSelector.vue`
- `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormGuard.java`
- 对应 FormRenderer/AI parts 与提交闸测试

### 单点验证

AI 卡显示精确列集，表头全选、行选、序号、筛选隐藏后保留已选均正常；默认全选、指定预选和显式空分别正确。选择字段仍为 `{defCodes:[...]}`，提交结果另带展示元数据。提交后修改定义名称、层级、描述并删除其中一个定义：当前卡和刷新后的历史卡仍逐项显示提交时快照，`submittedValues.defCodes` 与提交前完全一致，已决卡不再实时反查。同一用例断言普通表单仍拒绝 `definitionDisplaySnapshot`。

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

本批需要消除内部技术话术，并把思考计时改为向上取整，但不应借机做全仓文案泛化。

| 处置 | 本批项目 |
| --- | --- |
| **保留** | `selectedSummary` 现有依赖顺序说明；`createTaskConsequence`；通用 `selectAll/selectedCount`；导入所需 `fieldCount/dependencies`；`noResults` 的“尚无导出结果”语义；停止/取消区分；timeout/uncertain 提示；折叠工具卡标题；`optionsError` |
| **改写** | 两条创建成功结果去掉“作业/向导”；`commonFilters` 改“通用条件”；`launchTitle` 改“确认条件并开始导出”；`schemaLoadFailed` 明确保留已填内容并可重试；恢复失败、部分恢复、identityNotReady 去掉实现词 |
| **删除/替换** | 删除 `allDataHint` 及其“未填写条件时，导出全部数据。”渲染，不增加替代提示；删除 runner 的零命中 ERROR 文案及异常路径；成功导航回执删除技术后缀；创建卡裸 `defCodes` 行由 `configSummary` 替代，不改通用 `ai.value.empty`；`serverRowsZero` 改“没有符合条件的数据（0 行）” |
| **静默** | 成功导航、恢复、刷新和自动核对；不扩展到失败、拒绝、取消、超时、未知、下载及异步终态 |

思考计时只改本批组件：

- `thinkingLive`：`思考中…` / `Thinking…`
- `thinkingSeconds` 统一使用 `timerText = Math.max(1, Math.ceil(elapsed / 1000))`；所有非 null 耗时均至少 1 秒，`0ms→1`、`1ms→1`、`1000ms→1`、`1001ms→2`（live/completed 一致，无 0 秒）。
- 删除零秒特殊分支，不新增 `thinkingLessThanSecond` 或任何特殊计时 locale 键；完成态取固定 `endedAt` 后不再增长。
- 不改其他计时组件。

`ai.card.error.generic` 可改为“本轮未完成”，summary 改“本轮未能完成，请重试。”；停止/取消状态不互换。`storage.note` 可改成面向用户的保留说明，但不新增一轮存储机制改造。

不采纳报告改写 `selectedSummary` 的建议：现有“按依赖顺序导出”是真实业务结果，隐藏两列并不要求删除这句，也不应改成无法说明依据的“正确顺序”。

### 涉及文件

- `frontend/src/locales/zh-CN.json`
- `frontend/src/locales/en-US.json`
- `frontend/src/components/AiPanel/ReasoningHeader.vue`
- 第 5、7、8 项已列文件中的相关旧注释同步

### 单点验证

组件级固定时钟断言 `0ms→1`、`1ms→1`、`1000ms→1`、`1001ms→2`，全部经 `thinkingSeconds`，live/completed 均不出现 0 秒；完成态取固定 `endedAt` 后不继续增长。成功恢复不出现绑定/详情话术；0 行下载说明不显示“真实空结果”。其余保留键做快照，确保导入列文案、停止/取消和未知提示未误改。

---

## 12. 思考中刷新后续写同一张卡

### 轻量评审结论

**可直接入方案。** 报告所述主路径经关键代码抽查成立：`openStreamPart` 只续写“末尾、同 kind、`streaming=true`”的段；镜像读取把所有段置为非流式，而四个在途恢复位置只恢复宿主消息，后续 reasoning 帧因此另起新段。历史重复 reasoning、镜像未匹配克隆仍只是需要实际载荷区分的次因，不写入本次确定根因，也不扩大修复。

### 根因

段级 `streaming=false` 是刷新归一结果，不等于服务端已经发出段终帧；宿主恢复为在流后，两者语义没有重新对齐。问题在前端恢复边界，不需要新增后端段协议。

### 最终方案

在 `frontend/src/utils/parts.ts` 新增一个窄纯函数，例如 `reopenRecoveredStreamPart(message)`：

- 仅当 `message.streaming=true`、`message.done=false`，且末尾 part 是 `text` 或 `reasoning` 时，把该 part 的 `streaming` 恢复为 `true`；其他 part 不处理。
- 只改这个布尔值，保留 `seg`、`seq`、`startedAt`、`lastFrameAt`、`lastFrameLocalAt` 和已有文本；函数必须幂等。
- reasoning 已有 `endedAt` 时不得重开，也不得清除该值，避免跨显式 `message_end` 合并；本项只修刷新归一造成的“未封口但被置为非流式”。
- 末尾是工具段、事件段或消息并非在途时保持现状，允许正常新段，不跨越业务段边界。

只在以下四个恢复位置、宿主已恢复为在流之后调用：

1. `loadHistory` 的镜像在途宿主恢复；
2. `restoreInFlightRound`；
3. `resumeSnapshotStream`；
4. `reattachActive`，覆盖 `joinedHost` 并入分支和实际接管分支。

**不改 `openStreamPart` 的全局续段条件**，避免把显式段终帧后的迟到帧并入旧段；不改 `SseChatEmitter`、history、SSE 字段、持久化格式或后端段语义。

### 涉及文件

- `frontend/src/utils/parts.ts`
- `frontend/src/stores/ai.ts`
- `frontend/tests/ai-reasoning-frame.spec.ts` 或同覆盖面的恢复测试

### 单点验证

必须让用例真实经过“镜像读取归一 → 宿主恢复 → 后续 reasoning delta/message_start”，不得手搭 `streaming=true` 段绕过缺陷。断言始终只有一个 reasoning part，文本为刷新前前缀加续写，`seg/seq/startedAt` 不变，计时锚不倒退，面板只有一张思考卡。另以已有 `endedAt`、末尾工具段和非在途消息验证不会误重开；正文段恢复保持同样边界。

---

## 13. 异常终止与“无法恢复”提示：时序修复可施工，分支先取证

> K3 复核补充：`recoverTranscriptDegradedTerminal` 当前一进入就发布 `transcript` 恢复条（`stores/ai.ts:8412`），`archive-window` 收到明确归档裁剪响应头也立即发布（`:7928`）。因此“transcript-degraded 先静默有界对账、只有耗尽才发布一条”是**已确定方向**（矩阵 M2/S6g），不再等待 A/B/C 唯一根因；`archive-window` 作为确定不可完整恢复可保留立即发布。A/B/C 的根因与终态投影仍按本节证据门禁。

### 轻量评审结论

**除已确定的 transcript-degraded 进入即发布时序外，当前不能把 A/B/C 的根因或终态投影直接写成确定方案。** 三条路径均静态可达，但本次没有同一现场的状态、网络和日志证据，不能判定唯一根因：

| 候选路径 | 已定位机制 | 只有满足什么证据才进入修复 |
| --- | --- | --- |
| A. 自动恢复尚未耗尽即发布提示 | snapshot/history 失败交错时，`manualRecovery` 可能先于后续自动恢复发布；迟到成功也未必清除 `load` 错误 | 提示出现时自动恢复仍活动，随后接入成功；可据此复现“先提示、后恢复” |
| B. 业务终态被 transcript 降级覆盖 | transcript 对账/写回失败可投影为 degraded、unconfirmed 或 incomplete | 业务 DONE 已成立，同刻历史/快照带 transcript 降级字段，后端有对应 reject/write 日志 |
| C. probe/reattach 误判不可恢复 | 瞬时非 200、身份或归档代次问题可能触发提前收口 | 轮仍活或随后可接入，但 probe/reattach 瞬时失败并先触发 `sealLeftoverInFlight` / interrupted 发布 |

### 证据门禁与条件化最小方案

先抓同一时刻、同一轮的脱敏白名单证据，不保存原始异常体或整包响应：

- store：`manualRecovery.scope/reason/error`、`restoringRecovery`、`autoRecoveryUsed`、`currentError/historyError`、`activeRunId`、`lastRoundOutcome`，以及末条消息的 `interrupted/unconfirmed/transcriptDegraded`。
- 网络：`runs/current` 的 `found/runId/snapshotStatus/archiveMaxSeq`，history 末条 ASSISTANT 的 `outcome/errorCode/unconfirmed/transcriptDegraded/entryId`，reattach 状态码和 `lastSeq`。
- 后端：terminal transcript 的拒绝阶段、incomplete/write failed、generation change，以及 probe/reattach 的 404/409/5xx。
- 时序：提示是否早于第二次自动恢复或迟到接入；接入成功后提示是否残留。

A/B/C 的证据只用于选择对应分支，不同时施工；**进入即发布（transcript-degraded）提示时序的修复独立于分支选择，可按 M2/S6g 施工**。

- **证实 A**：只调整 current 侧提示发布/清理时序，自动恢复活动期不发布，耗尽或明确不可恢复才发布；同 `scope/reason` 在恢复成功后清理。
- **证实 B**：只修 terminal transcript 的对账或终态投影，不能用前端隐藏提示掩盖真实降级；单独评审其对终态面的影响。
- **证实 C**：区分瞬时 probe 失败与确定终态，瞬时失败留在既有有界重试内，不提前 seal；成功接入后清理对应提示。

### 已确认事实、最小采集与唯一判据

**B/A/C 的根因与终态投影仍需现场证据；进入即发布（transcript-degraded）的时序修复已确定，可单独施工。** 现有真实回归只覆盖各自构造面，尚无同一现场同时包含 store、网络、history 终态、reattach 状态与后端 transcript 日志的证据。

- **A（双失败后提前发布）**：同一次 load 中 history 读取失败与 `runs/current` 读取失败同时成立时，`restoreSnapshotGuarded` 的 finally 先于 `scheduleHistoryRecovery()` 执行：此时 history 自动链尚未 arm，`hasActiveAutoRecovery` 为 false，`load` 提示可在链启动前发布；链在 400ms 后才开始并可能成功接回。自动 `loadHistory` 成功或非终态 reattach 不清 `load`；只有终态 `sealAuthoritativeTerminal` 或手动 `retryRestoreSnapshot` 成功才清。该顺序缺口未被现有守卫完全阻断。
- **B（DONE 后 transcript 降级）**：必须同时满足业务 `runStatus/outcome=DONE` 与显式 transcript 事实（`transcriptDegraded=true` 或 `historyComplete=false`，或 `AI_TRANSCRIPT_INCOMPLETE/WRITE_FAILED`），并有后端 `terminal transcript rejected` 或 `stage=final_text_mismatch`。普通 error、停止、网络失败不进入 B。
- **C（probe 提前封口）**：仅当 `probeReattach` 返回 404/其他 4xx 时走 `sealLeftoverInFlight`，把未完成宿主封为 `interrupted`；0/5xx 只走 `sealRecovery('current')` 发布 `load`，不封 host；200/202 分别按终态/接回/准备中处理，不提前封。404 封口后宿主已 done，后续自动恢复无法再以 `preloadedInFlightHost` 接回。

**同一现场最小采集（同一 session/run；白名单，不保存原始异常体或整包响应）**

1. 提示首次可见时抓 store：`manualRecovery{scope,reason,error,runId}`、`restoringRecovery`、`autoRecoveryUsed`、`currentError/historyError`、`activeRunId/activeStreamRunId/activeStreamParked`、`lastRoundOutcome`、末条 assistant 的 `interrupted/unconfirmed/transcriptDegraded/stopped/code`、`recoveryGap.reason`。
2. 同一 run 抓网络与时间：`runs/current` 的 `found/runId/snapshotStatus/archiveMaxSeq`；history 末条 ASSISTANT 的 `outcome/errorCode/unconfirmed/transcriptDegraded/historyComplete/entryId`；`events/{runId}?probe=1` 的状态与 `lastSeq`。
3. 同一 run 抓后端：`terminal transcript rejected`、`terminal transcript recovery stage failed`（如 `final_text_mismatch`）、`generation change`、probe 404/409/5xx。
4. 时序：提示 vs 第 1/2 次 auto attempt；接入成功 vs 提示残留；终态 vs 清理。
5. 固定顺序：提示首次可见 → 每次 attempt → 接入/终态后 → 刷新重建后，各抓一次。

**唯一判据（满足其一才进入对应分支；混合不合并）**

- **A**：`reason='load'` + `error` 来自 `runs/current` + 提示早于 history 链尝试（或落在两次 attempt 之间）+ 后续 history 200、current RUNNING 或 reattach 成功 + 无 transcript 字段、无非 2xx probe。
- **B**：`reason='transcript-degraded'` + host/history 显式 transcript 字段 + 后端 transcript 拒绝或 `final_text_mismatch`；无 probe 失败。
- **C**：probe 404/4xx（或 0/5xx 的 `load` 变体）+ 封口/发布早于终态 + 同 run 随后仍活或可接入；404 变体 host `interrupted`，0/5xx 变体 host 未封。

只有同一现场唯一落到 A/B/C 某一分支后，才按上文“证据门禁与条件化最小方案”另行批准该分支的最小修改，不合并施工，不把任一条写成最终修复；**进入即发布的时序修复不等待该判据，可先按 M2/S6g 施工**。

**进入即发布的时序修复已可进入施工（前端恢复提示发布时机）；A/B/C 分支当前没有获授权的代码修改文件。** 现场证据唯一落点后，再把对应分支提升为最终方案。

---

## 14. 思考正文复用标准 Markdown 管线

### 轻量评审结论

**可直接入方案。** 思考正文当前确为 `{{ part.text }}` 纯文本插值，而现有 `renderMarkdown` 已同时提供 DOMPurify 净化、流式围栏处理、缓存和 Mermaid 降级，不需要第二套实现。

### 最终方案与最小边界

- 将 `AiPanel.vue` 的 `markdownHtml` 入参限制从仅 `text` 扩为 `text | reasoning`，思考正文使用同一函数和 `v-html`；复用现有 `md-body`、Mermaid hydrate 和 `onMdBodyClick` 事件委托。
- **流式只按 `part.streaming`**，不再按 `message.streaming` 选择流式/历史缓存；继续用 `${message.id}:${part.seg}` 作为 block key，复用现有流式/历史缓存、降级提示和容量治理，不新增思考缓存。
- 保留思考卡现有灰底、字号、折叠、计时和唯一卡内滚动区，不新建 `ReasoningMarkdown` 组件，不复制正文样式体系。
- **换行裁决**：采用现有标准 Markdown 语义，单换行可按标准折叠、空行分段；移除思考正文的 `whitespace-pre-wrap` 依赖，不做换行预处理、`\n → <br>` 或“仅行内 Markdown”分支。
- **Mermaid 裁决**：思考与正文共用现有管线。流式未闭合围栏继续按纯文本；闭合后走现有异步 SVG 净化、交互和失败源码兜底。不新增 reasoning 专用开关，不禁用 Mermaid，不另写渲染或净化路径。
- `frontend/src/utils/markdown.ts` 原则上无需修改；不新增依赖、协议字段或后端改动。

### 涉及文件

- `frontend/src/components/AiPanel/AiPanel.vue`
- `frontend/tests/ai-panel-parts-render.spec.ts` 或同覆盖面的组件测试

### 单点验证

思考中的粗体、行内代码、围栏代码和列表必须生成对应 HTML，恶意属性被净化；流式未闭合围栏不高亮、不触发 Mermaid，闭合后复用现有渲染。消息已收尾但 part 仍在流时仍走流式分支，反之走历史缓存；单换行、空行和 Mermaid 的结果与正文标准管线一致。思考卡滚动、折叠、计时和其他正文段不回归。

---

## 新增项真实复测矩阵

以下为**真实浏览器 + 真实后端验收矩阵**；本次文档修订未附完整真实回归结论，未取得同现场证据的项不得写成 PASS。Vitest/jsdom 只能作前置回归，不能替代本矩阵。拒绝和取消两个子场景必须分别执行。故障注入只用于建立可重复现场，证据保留脱敏白名单字段、关键截图/录屏和请求时序，不保存整包敏感响应。

| 场景 | 真实操作 | 必须断言的结果与证据 |
| --- | --- | --- |
| 思考中刷新 | reasoning 持续出帧时刷新，随后继续接收同轮 reasoning | 只有一张思考卡；文本连续，`seg/seq/startedAt` 不变、计时不倒退；reattach 与后续帧属于同一轮，无重复气泡 |
| 思考中停止 | reasoning 出帧中点击停止，随后刷新 | 及时停止且不新增思考/正文；迟到帧不复活；刷新后保持真实停止/取消终态，不伪造成功、不额外弹恢复失败 |
| 首帧前停止 | 发送后在任何 SSE 首帧到达前停止，再刷新 | 无空白助手、无错误卡双投影；迟到 start/delta 被代次守卫吞掉；刷新不复活该轮，停止请求与轮身份可追踪 |
| 拒绝/取消后刷新 | 分别拒绝确认卡、取消表单卡，待真实终局后刷新 | 卡片分别保持 rejected/cancelled，不变成 stopped 或待决；下一张卡、输入区和后续 run 状态正确，无重复提交 |
| 刷新后拒绝/取消 | 有待决确认卡/表单卡时刷新，再分别执行拒绝/取消 | 恢复的是同一 pending 身份；决策请求幂等且只生效一次；续跑接入正确，无旧卡复活、无重复气泡、无误导航 |
| 恢复提示时机 | 分别构造 `load`/`first-frame`/`interrupted`/`unconfirmed` 的自动恢复在途、真正耗尽与迟到成功；另测 `transcript-degraded` 与 `archive-window` | 可继续自动恢复的链在途 `recoveryErrorVisible=false` 且不提前发布；`transcript-degraded` 当前进入即发布，设计方向是先有界对账、耗尽再发布；`archive-window` 收到明确裁剪响应头可立即发布（确定缺口）；真正耗尽才提示一次；迟到成功不残留同 scope/reason 提示。同步留存同刻 store、runs/current、history、reattach 白名单字段及必要后端日志 |

已有“停止后刷新、批准/提交后续跑”等 jsdom 覆盖只能证明既有局部逻辑，不抵消上述真实复测缺口。

---

## 施工批次与文件冲突

> 以下是原批次与冲突安排；实际主线已交付见文末“当前状态与交付边界”。未列入交付表的批次/轨道不因本表存在而视为已交付；并行支线按各自 worktree 记录。

### 批次 1：选择事实与严格状态机

实施 **#1、#2**，必须同批或严格串行，不得拆成两个并行修复。主要冲突：

- `TaskService.java` / `TaskSlotResolver.java`：持久化选择标记与解析权威顺序。
- `ExportWizardView.vue`：默认选择、保存并开筛选 helper、`nextStep`、`export.selectDefs`、成功回调。
- `DefinitionSelectionForm.java` / `ExportStartForm.java`：默认值、编码快照和旧推进注释。
- `stores/ai.ts`：成功导航。
- `ToolPreflightService.java`：宿主预检策略。

### 批次 2：以下轨道可并行，但轨道内部顺序固定

| 轨道 | 顺序 | 冲突原因 |
| --- | --- | --- |
| A | **#3 → #7 → #14** | 都改 `AiPanel.vue`；#7 不再语义依赖 #1 的“全部配置项”推断，但仍需排在 #3 后避免同文件并发；#14 最后复用定稿后的思考卡结构 |
| B | **#4 → #9/#10** | 都改 `FormRenderer.vue`；#9 还改 `AiPanel.vue`、`stores/ai.ts` 和 `GenerativeFormGuard.java`，并与 #10 同批协调 `DefSelector/ExportWizardView` |
| C | **#5** | `ExportJobRunner.java` 独立 |
| D | **#6 → #12** | 批次 1 完成后串行修改 `stores/ai.ts`；#12 另改 `parts.ts`，不得与其他恢复轨道并发 |
| E | **#8** | `PromptRulePacks.java/frontend-tools.ts` 独立 |

#13 的进入即发布（transcript-degraded）时序修复可进入施工；B/A/C 分支不进入施工批次，只有现场证据唯一确认路径后，才单独批准对应最小修改，避免与 #6/#12 并发改 `stores/ai.ts`。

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
- 不采用工作簿 base64 草稿方案（候选已撤销）；在线编辑工作簿跨刷新问题未闭环，按交互矩阵补登登记。
- 不扩展上传 pending 协议（候选已撤销）；上传已发未回/未确认落盘按真实未知处理，问题未闭环。
- 不新增数据库表/列、Redis key、未提交草稿后端 API 或新依赖。
- 不把 `pageSelection.isPresent()` 当作初始化事实，不让页面或 workspace 瞬时编辑覆盖已保存草稿，不在保存失败时伪装 durable。
- 不把 `CreateTaskDraftStore` 当作已经生效的草稿读取权威。
- 不把 `export.selectDefs` 做成只写页面/workspace 的伪成功。
- 不按客户端 `step` 或裸 `toolCallId` 前缀放行预检，不跳过其他预检。
- 不采用“先跳 EXPORT、失败再回退”的补偿状态机。
- 不全局设置 `teleported=true`，不只调 z-index，不删除通用表单滚动区。
- 不扩展通用 option 元数据白名单，不新增另一套 AI 卡片提交/草稿实现，不把筛选数组草稿套进 `form-draft`。
- 不改导入列、依赖排序、`target` 或 `reportHash` 材料。
- 不改通用 `ai.value.empty`；不得从摘要反推默认全选，也不得把“全部配置项”扩散成空数组文案。
- 不把展示快照塞入 `defCodes`，不以实时定义修复已决卡。
- 不新增 `thinkingLessThanSecond` 或其他计时特殊文案，不把向上取整扩散到其他计时组件。
- 不扩大成功静默到失败、取消、超时或未知，不处理本批之外的计时和文案。
- 不增加旧协议、旧镜像或旧运行时兼容分支。
- 不修改 `Spring AI` 相关内容，不新增现代 Web 指南依赖或新 API。
- 不为刷新多卡修改全局 `openStreamPart` 条件、后端 SSE/history 或段身份协议，不跨显式 `message_end` 重开段。
- 不在 #13 的 A/B/C 分支缺少同现场证据时选定根因或同时修三条路径；进入即发布时序按 M2/S6g 单独施工，不用隐藏提示掩盖 transcript 降级。
- 不为思考新增 Markdown/Mermaid 渲染器、净化器、缓存、换行预处理或专用禁用开关。

## 规范同步

本设计配套规范已按最新用户裁定仅做最小增补（本笔文档提交只含本设计、`development-standards.md` 与审查记录；`AGENTS.md` 的 ToC 条款按仓库流程另行落盘）：

- `AGENTS.md`：ToC 条款补“配置项选择必须区分尚未初始化空集与用户明确清空空集；合法筛选 0 行属于成功终态，不得记为 FAILED 或 ERROR”。
- `development-standards.md` §5.1：补成功文案静默边界，不重复失败真实原则。
- `development-standards.md` §5.2：补思考呼吸动画、计时向上取整、思考卡独立滚动与弹层视口/原生 dialog 顶层容器。
- `development-standards.md` §5.3：补选择初始化与已保存草稿优先、0 行成功、摘要未指定/不可解析统一“暂未确定”、选择提交快照不可变。
- `development-standards.md` §6.1：补宿主预检精确身份规则。

现有 `AGENTS.md:37`、§4.2、§5.1、§5.2、§6.1 已覆盖的静默优先、真实失败、卡片单滚动区和未知不伪造不再重复。

## 当前状态与交付边界

### 主线已交付（只记录）

| 提交 | 主题 |
| --- | --- |
| `86e4295c` | 选择卡（#9/#10 范围） |
| `a661d358` | 规范同步（§5.1/5.2/5.3/6.1） |
| `bb242c76` | 第二批整改（提交主题登记；不代表第 2 批轨道所有条目完成或验收） |
| `f50f439a` | 表头只读 |

以上只按用户提供的主线交付记录登记；未列出的条目不得写成已交付。`bb242c76` 仅登记提交主题，具体覆盖以提交内容与各条验收为准。

### 并行支线与真实回归边界

- **并行支线**：表单生命周期刷新、导入恢复、提示/交互收口等按各自 worktree 的交付报告与独立审查为准；合入主线前不计入上表，也不以本文替代其验收。
- **正文其余条目**：仍按正文“候选/证据门禁”执行；#13 的进入即发布时序修复已确定、可施工，B/A/C 分支仍需同现场证据，不因本文修订而升级为已修复。
- **真实回归**：《新增项真实复测矩阵》是验收口径，不是已通过结论；未取得同 session/run 的 DOM、store、网络与后端日志证据的项不得写成 PASS。
- **已撤销候选**：工作簿 base64 草稿、上传 pending 扩展不纳入本设计；对应问题（在线编辑工作簿跨刷新、上传已发未回/未确认落盘）未闭环，按交互矩阵 S2e/S3–S5 补登登记。
