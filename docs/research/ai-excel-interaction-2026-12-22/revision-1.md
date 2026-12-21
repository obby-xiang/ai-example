# K31 规格 Revision 1 修订记录

- 修订身份：`agent-2036`，`kimi-code/k3.1-pro`
- 修订日期：2026-12-22（Asia/Shanghai）
- 输入评审：`K31-REVIEW.md`，原结论 `CHANGES_REQUIRED`
- 修订对象：`SPEC-K31.md`、`SUMMARY-K31.md`
- 范围：逐项处理 4 Critical / 5 Important / 4 Minor；不包含实施方案，不修改项目仓库。

## 1. 总体裁决变化

Revision 1 将“组件能调用”与“项目可交付”拆成四个同时必需的条件：17.1.5 API 支持、授权保存表示完整往返、plan/op 作用域恢复可证明、数据披露符合白名单。当前唯一保存档案为 `REGISTERED_VALUES_V1`，只开放注册数据表的值级操作。公式、跨 sheet 写入、sheet 新增/重命名和任意验证写入因保存表示不足而拒绝；`delete_sheet` 完全移除。[SPEC §0、§2；SpreadJS Workbook JSON](https://developer.mescius.com/spreadjs/docs/excelimpexp/json)

数据边界同步从“去掉真实文本”收紧为“真实内容及其内容依赖派生结果都不得离开浏览器”：搜索、筛选、验证的坐标、数量、空结果和逐查询布尔答案只供本地用户，AI 和计划域仅收到无内容语义的计划状态与 `localQueryId`。[SPEC §3、§10、§12、§13；SpreadJS Search](https://developer.mescius.com/spreadjs/docs/features/workbook/searching)

## 2. Critical 修订

### C1. 搜索、筛选和验证结果形成自适应旧值推断通道

**修订位置**：`SPEC-K31.md` §0、§3.2、§10、§12、§13、§15.5；`SUMMARY-K31.md` §4.2、§6、§7。

**修订内容**：

- D4 改为内容依赖派生结果专用类别，搜索/筛选/验证坐标、计数、有无匹配、0 行、违规位置、局部对照及内容摘要/哈希全部禁止进入 AI、计划域及其日志。
- 明确分页不能改变 D4 禁令，连续前缀、通配符或候选值查询不得通过布尔答案形成推断。
- AI/计划域只接收 `accepted/rejected/stale/completed` 等受理状态及随机无内容语义的 `localQueryId`；坐标、总数和空结果只在本地显示。
- 替换绑定同一本地匹配快照和版本，不把匹配集合发给后端重新组计划；应用计数只本地展示。
- 筛选 0 行仍是合法本地成功结果，但不再向模型返回该事实；既有数据检查同样只返回 `completed + localQueryId`。

**官方 API 对照**：`Workbook.search` / `Worksheet.search` 用于本地查询，`rowFilter` 用于本地筛选，`ValidationError` 只映射无内容语义状态。[Search Data](https://developer.mescius.com/spreadjs/docs/features/workbook/searching)、[Filter Rows](https://developer.mescius.com/spreadjs/docs/features/rows-columns/filter)、[Data Validation](https://developer.mescius.com/spreadjs/docs/features/datavalidate)

### C2. 既有验证规则被过宽归为 D0

**修订位置**：`SPEC-K31.md` §3.2、§6、§13；`SUMMARY-K31.md` §4.2。

**修订内容**：

- D0 仅保留注册 schema 明确批准披露的验证元数据，例如获批的 `ruleType`、比较符和字段约束。
- 当前 Workbook 既有验证器的列表字面量、公式验证/公式列表、来源文本、输入消息和错误消息全部归入 D3。
- `getDataValidator` 完整对象只限本地，不得序列化给 AI 或计划域。
- 用户本次新建验证规则仍属 D2，但当前 `REGISTERED_VALUES_V1` 不允许 `set_validation` 写入，避免保存后丢失。

**官方 API 对照**：保留 `getDataValidator`、`setDataValidator` 和 validator 工厂的 17.1.5 映射，同时把 `setDataValidator` 标为当前 AI 禁止调用。[SpreadJS Data Validation](https://developer.mescius.com/spreadjs/docs/features/datavalidate)、[Microsoft Excel data validation](https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-data-validation)

### C3. 写操作超出当前保存表示

**修订位置**：`SPEC-K31.md` §0、§2、§7–§13、§16、§18；`SUMMARY-K31.md` §3.1、§5.1、§6、§7。

**修订内容**：

- 新增“操作—保存表示”门控及 `saveProfile`，由保存服务端声明，模型和浏览器不能自行声明。
- 当前 `REGISTERED_VALUES_V1` 仅开放注册数据表的设值、清空、替换、记录行、普通值填充、同表值复制、排序，以及本地筛选视图。
- 公式写入、公式填充/复制、跨 sheet 写入、`add_sheet/rename_sheet` 和 `set_validation` 当前直接返回 `SAVE_PROFILE_UNSUPPORTED`，不得进入 `preview_ready`。
- 含公式的值范围直接拒绝，不再允许“先清公式再写值”绕过保存边界。
- 筛选只保证本地行可见性，预览明确不承诺持久化或共享；排序后的行值顺序仍可由当前值保存链表示。
- 多 sheet 导航、白名单结构读取和本地查找继续开放，但不据此开放其它 sheet 写入。

**真实边界**：保存服务端最终校验不能替代序列化能力；浏览器 `succeeded` 仅表示本地计划完成，不表示已保存。[SPEC §2、§4.4、§17；SpreadJS Set Formulas](https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas)

### C4. 全局撤销栈和恢复点不足以证明计划级恢复

**修订位置**：`SPEC-K31.md` §4.4、§14、§15；`SUMMARY-K31.md` §6。

**修订内容**：

- 全局 `undoManager.undo()` 不再作为 plan 级撤销或失败恢复机制；它只能撤销全局栈顶命令，无法证明栈顶属于 planId。
- 每个可执行 op 必须具有 planId/opId 作用域的正向与逆操作、完整 before/after 状态、版本及后置核对；缺一项则不得执行。
- 当前只保留可证的值-only 恢复：范围值矩阵恢复、追加行逆删除、插入行逆删除、删除行逆插入并回写、排序全范围行值恢复、筛选原状态恢复。
- 多 op 逆序恢复；当前状态不再匹配该 op 的 after 时停止，不覆盖后续变化。
- `undone` 只有在全部逆操作及本地后置核对完成后才能设置；调用 API 或返回 true 不等于恢复成功。
- 公式及可能产生范围外重算的操作被保存/恢复门控排除，避免未覆盖的间接影响；`delete_sheet` 不再需要也不允许设计恢复承诺。
- 恢复失败或结局不明保持 `partially_applied`，不把“已调用 undo”写成成功。

**官方 API 对照**：恢复映射使用 `getArray/setArray/addRows/deleteRows/rowFilter`；`Commands.startTransaction/endTransaction/undoTransaction` 仅保留为自定义命令分组证据，不自动形成 plan 原子项。[SpreadJS Undo and Redo](https://developer.mescius.com/spreadjs/docs/features/worksheet/undo)、[Worksheet API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet)

## 3. Important 修订

### I1. 后端权威边界和跨实例状态契约

**修订位置**：`SPEC-K31.md` §3.1、§4、§17。

**修订内容**：

- tenant/user 由服务端根据当次认证建立，浏览器或模型自报身份不能授权。
- 服务端拥有权限、saveProfile、计划与确认记录；浏览器拥有实例、版本、执行和恢复事实；保存服务端只负责最终持久化。
- 计划/确认/运行状态按 `tenant + user + workbook + planId` 放入共享 Redis，采用项目既定 AI 会话 TTL，不进入业务数据库。
- 增加不可变计划内容的 `planGeneration`、状态 CAS 的 `stateRevision`、`confirmationId`、`executionFence` 和幂等约束；旧 stateRevision/generation/fence 回包不得覆盖新状态。同一 confirmationId + executionFence 不得重复执行，同一确认仅允许 M1 所述的一次零修改重试。
- 任意服务实例可确认、查询和受理同一共享计划；实际执行/恢复仍只能由持有 Workbook 的浏览器完成。
- 本地恢复点和内容摘要不进入 Redis，不作为跨服务实例事实源。
- 有 TTL 的运行记录与永久业务审计分开，不默认永久化。

### I2. 缺少追加/插入/删除记录行

**修订位置**：`SPEC-K31.md` §0、§2.2、§4.2、§7、§14、§18；`SUMMARY-K31.md` §3.1、§7。

**修订内容**：

- `PlanOperation` 新增 `append_rows/insert_rows/delete_rows`。
- 仅允许注册数据表内有界记录行，列结构固定；追加位置由本地注册记录末尾确定，插入/删除必须显式范围并确认。
- 新行仅使用注册 schema 字段和已支持的验证，不承诺复制任意公式或验证器。
- 恢复契约为追加/插入的逆删除、删除的逆插入并回写原行值，全部需要 after 状态核对。
- 17.1.5 精确签名：`addRows(row,count,sheetArea?)`、`deleteRows(row,count,sheetArea?)`。[Worksheet API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet)

### I3. `delete_sheet` 过度设计

**修订位置**：`SPEC-K31.md` §0、§2、§4.2、§16、§18。

**修订内容**：

- 从 `PlanOperation` 和开放能力矩阵完全移除 `delete_sheet`。
- 请求直接拒绝，不设计全 Workbook 依赖扫描、完整恢复或持久化承诺。
- `removeSheet` 仅保留为“不纳入操作、永不调用”的组件 API 对照。
- `add_sheet/rename_sheet` 也受 C3 保存门控，当前不开放；多 sheet 导航和白名单读取保留。

### I4. 剪贴板、日志、预览与恢复点生命周期

**修订位置**：`SPEC-K31.md` §5、§11、§14、§17。

**修订内容**：

- 所有 SpreadJS 事件、命令、异常和撤销栈只投影事件类型、planId/opId、计划 RangeRef、版本、状态和映射错误码。
- 禁止记录完整 args、`pasteData.text/html/image`、`toJSON/getArray` 结果、撤销栈项、恢复点和原始异常消息/堆栈。
- D3/D4 预览、查询快照和恢复点只允许受控内存，禁止进入 sessionStorage、localStorage、Redis、遥测、日志或持久化缓存。
- 计划失效/放弃、恢复期结束、Workbook 切换、登出和实例销毁时清理；部分失败所需恢复数据仅保留到恢复/放弃或上下文终止。
- Workbook 切换后清除旧值预览 DOM、隐藏节点、可访问性树和事件闭包引用，旧计划只剩去值摘要且不可继续本地执行/撤销。

**官方 API 对照**：17.1.5 Clipboard 事件含 `pasteData`，因此只消费白名单标量，不沿用完整 `console.log(args)`。[SpreadJS Clipboard](https://developer.mescius.com/spreadjs/docs/features/workbook/clipboard)、[SpreadJS Events](https://developer.mescius.com/spreadjs/docs/scevents)

### I5. 筛选确认语义不一致

**修订位置**：`SPEC-K31.md` §0、§2.2、§12、§15.2。

**修订内容**：

- `filter/unfilter/reset` 全部纳入计划、预览和显式确认。
- 预览显示范围、条件、原状态恢复能力及“当前仅本地视图、不承诺持久化或共享”。
- 只有 `find/select_range/navigate/inspect_structure` 保持免写入确认。
- 0 行为合法本地成功结果，但按 C1 不向 AI/计划域返回计数或空结果。

## 4. Minor 修订

### M1. 写重试确认要求不一致

**修订位置**：`SPEC-K31.md` §15.4。

统一为：只有已核实零修改、计划仍在 TTL 内、planGeneration/版本/权限/saveProfile 均未变时，用户才能用同一 confirmationId 明确触发一次重试，并获得新的 executionFence 和递增后的 stateRevision；planGeneration 不变仅因为计划内容未变。任何部分修改、结局不明、计划或版本变化均重新预览确认；模型不得自动重试，旧 stateRevision/fence 回包不得覆盖新状态。

### M2. 未定义 `unknown` 和停止出口

**修订位置**：`SPEC-K31.md` §4.4、§15.3。

- 不增加 `unknown` 枚举；结局不明统一为 `partially_applied + outcomeUnknown=true`。
- 停止后已核实零项执行且零修改为 `cancelled`；有修改或无法核实为 `partially_applied`。
- `failed` 只表示已核实零修改，`undone` 只表示恢复及后置核对完成。

### M3. 搜索总数和分页不是 SearchResult 直接能力

**修订位置**：`SPEC-K31.md` §10.4。

明确 `Workbook.search` / `Worksheet.search` 每次只返回单个 `SearchResult`。本地列表通过有界重复搜索、按 sheet/row/col 去重形成；续页从最后坐标继续，到达范围末尾、无新坐标或达到本地页/扫描上限时终止。派生集合只供本地，按 C1 不向 AI 返回。[SpreadJS Search Data](https://developer.mescius.com/spreadjs/docs/features/workbook/searching)

### M4. Zoho 独立抓取边界

**修订位置**：`SUMMARY-K31.md` §2.4。

标注先前官方正文保存在 `RAW-LATEST-AI-INTERACTION.md`，2026-12-22 独立复核只取得页面脚本；WebSearch 官方摘要仅补充支持“公式可拖放到所选单元格”。不再把“AI 不直接写单元格”或统一计划/撤销流程写成独立复核后的强结论。[Zoho 官方帮助](https://help.zoho.com/portal/en/kb/sheet/getting-data-analysis-done/articles/get-ai-recommended-charts-and-pivots-for-your-data)

## 5. 保留不变的关键边界

- Spread.Sheets 17.1.5 固定；`IFillOptions.direction?`、`fromJSON(...): Promise<any>` 等签名不按高版本网页反改。[SpreadJS Workbook API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook)
- 真实旧值不出浏览器，且新增内容依赖派生结果同等禁令。
- 跨 Excel AI 读写、复制、合并、外部链接和事务仍不纳入。[Google batchUpdate](https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en)、[Google IMPORTRANGE](https://support.google.com/docs/answer/3093340?hl=en)
- `fromJSON` 必须 await，加载中禁用工具；不得用于 AI 预览、撤销或回滚。[SpreadJS JSON](https://developer.mescius.com/spreadjs/docs/excelimpexp/json)
- 所有写入包括筛选均需计划、预览和显式确认；跨操作不宣称原子。
- 图表、透视表、协同、Python、宏、AI 单元格函数和通用真实值分析仍为非目标。

## 6. 静态核对与验证边界

- 2026-12-22 静态 Node 核对：C1–C4、I1–I5、M1–M4 的修订标题全部存在，各项必需条款缺失列表均为空；`delete_sheet` 不在 PlanOperation 中。
- 规格 §5–§13 的用户场景、交互与状态、数据边界、17.1.5 映射、引用与裁决检查均无缺失；40 个官方引用全部定义并全部使用，无未定义或未使用引用。
- 旧的“仅去值 D1”“去值计数/错误坐标”“一个计划尽量形成撤销单元”“partially_applied/unknown”“清公式后覆盖”等待修正表述均无残留。
- 基线仓库 `git status --short` 为空；未修改项目仓库、未提交、未派 agent。

本记录是作者对评审 13 项问题的修订说明，不代表独立审查者已重新批准。未运行浏览器、SpreadJS、项目测试或真实模型。
