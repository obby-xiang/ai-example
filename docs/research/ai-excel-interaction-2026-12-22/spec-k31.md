# Excel 在线编辑 AI 交互规格设计（K3.1 Pro，Revision 2）

- 文档状态：仓外修订定稿；Revision 1 处理 `K31-REVIEW.md`，Revision 2 仅处理 `K31-REREVIEW.md` 的 C3/C4；不包含实施方案、任务拆解或开发步骤。
- 撰写身份：`agent-2036`，`kimi-code/k3.1-pro`；修订日期：2026-12-22。
- 固定组件：GrapeCity Spread.Sheets **17.1.5**。不得替换组件，不得把 SpreadJS v19 AI Assistant 或其他平台 API 当成本版本能力。[S18]
- 规范用词：“必须/不得”为强制要求；“可以”为明确允许项；“当前不开放”表示组件可能有 API、但本项目当前保存或恢复契约不允许执行；“项目裁决”不称为业界标准。
- 精确签名口径：Spread.Sheets 签名已与 17.1.5 安装包 `gc.spread.sheets.d.ts` 核对；官方网页用于行为与 URL 证据。无版本号网页不是 17.1.5 快照，未核对的高版本能力不得进入规格。[S2][S3][S16]

## 0. 最终裁决摘要

| 主题 | Revision 2 裁决 | 依据与性质 |
| --- | --- | --- |
| 当前保存表示 | `REGISTERED_VALUES_V1` 是**非空记录序列**，不是保留空行位置的完整网格；只有不依赖空行占位且保存后每条记录仍非空的值操作才可往返。 | 项目现状事实 + 能力门控；浏览器 API 成功不等于可持久化。[S4][S16] |
| 左侧 Excel 切换 | 保留独立 Workbook 手动切换；每个 Workbook 有独立 AI 上下文、计划 fence 和本地敏感数据生命周期。 | 项目裁决；Workbook/sheet 对象能力见 [S1][S2]。 |
| 同 Workbook 多 sheet | 当前开放导航、白名单结构读取和本地查找；跨 sheet 公式、跨 sheet 写入、sheet 新增/重命名在当前保存表示下不开放。 | 组件支持多 sheet，但当前保存链不足。[S1][S5] |
| `delete_sheet` | 从操作集合完全移除；不为覆盖清单保留高风险、不可完整证明的能力。 | 项目裁决；普通 sheet API 存在不构成开放依据。[S1][S2] |
| 常用记录追加 | 仅开放每条新记录至少一个字段含非空 D2 值的 `append_rows`；新增空行拒绝，`insert_rows/delete_rows` 关闭。 | `addRows` 为 17.1.5 API；保存链只保证非空记录序列。[S3][S4] |
| 跨 Excel AI 操作 | **不纳入**跨 Workbook 读写、复制、合并、外部链接、跨簿公式或事务。 | 独立 Workbook 无共享计算/事务边界；项目裁决。[G3][G6][U1] |
| AI 数据边界 | AI/计划域只获得白名单结构、计划范围、用户提供的新输入及无内容语义的状态；真实旧值及内容依赖的坐标、计数、布尔结果均留在浏览器。 | 项目裁决，关闭直接和自适应推断通道；工具执行权在应用。[A1][A2] |
| 写入确认 | 所有 AI 写入均先计划、预览、显式确认；`filter/unfilter/reset` 也属于确认范围。 | 项目裁决；执行前计划见 [M1][G1]。 |
| 撤销与恢复 | 不使用全局 `undoManager.undo()` 证明计划级撤销；只对具有 plan/op 作用域逆操作、完整前置状态和后置核对的当前值操作开放恢复。 | 原生撤销栈仅证明栈顶命令机制，不证明 plan 身份。[S14] |
| 执行职责 | AI 只提议；服务端负责认证身份、权限和共享计划记录；浏览器负责实例、版本、执行和恢复事实；保存服务端负责最终持久化。 | 应用侧工具执行见 [A1][A2]。 |
| 非目标 | 图表、透视表、协同、Python、宏、AI 单元格函数、通用真实值分析、跨 Excel 合并和 `delete_sheet` 不纳入。 | 控制范围，项目裁决。[M1][G1][S18] |

## 1. 目标与边界

### 1.1 目标

1. 用户通过自然语言完成常用、确定性的表格操作，并在确认前知道 Workbook、sheet、范围、动作、新值、保存表示和恢复能力。
2. 不向 AI 暴露真实业务值，也不通过连续搜索、筛选、验证查询的坐标、计数、空结果或布尔答案形成间接推断。
3. 同 Workbook 多 sheet 使用显式目标；跨 Excel 不形成隐式上下文；当前保存链不支持的语义不得执行后再提示丢失。
4. 每次写入具有计划身份、版本、权限、保存资格、可审阅结果及可证明的恢复边界；失败或未知结局不得显示成功。
5. 所有实际 Spread.Sheets 调用有 17.1.5 API 对应，不用其他平台能力填补组件或保存链空白。

依据：Microsoft 建议明确 columns/ranges，Review edits 支持变更定位；SpreadJS 提供范围与命令 API。[M2][M3][S3][S14] 具体取舍为项目裁决。

### 1.2 非目标与反目标

- 不做“把整本工作簿发给模型自由分析”的助手；不允许模型通过自适应查询重建旧值。
- 不追求覆盖所有 SpreadJS API，不增加图表、透视、协同、宏、Python、样式设计器或 `delete_sheet`。
- 不允许模型生成并直接执行任意 JavaScript、宏、外部链接或 Workbook JSON。
- 不把 `suspendPaint` 当事务，不把 Workbook `fromJSON` 当撤销，不把 UI 数据验证当保存校验，不把多个 tool call 当原子批，不把全局栈顶撤销当 plan 撤销。[S7][S14][S16][M6][A1]

## 2. 操作—保存表示能力门控

### 2.1 当前保存事实与资格来源

当前授权保存链从注册数据表收集行值，生成一个可见数据表及 `_dict`、`_meta` 辅助表；它保存值集合，不保存任意公式、多 sheet 结构或完整验证器语义。读取行值时只有至少一个字段非空的记录才进入保存序列，全空行被跳过，后续记录位置因此压缩。

因此 `REGISTERED_VALUES_V1` 的准确含义是**非空记录序列**，不是保留所有行位置的完整网格：空行及其位置不保证往返，整行清空的持久化效果等同于移除该记录，新增空行会在保存后消失。任何依赖空行占位、空行位置或保存后仍保留空记录的计划，必须以 `EMPTY_RECORD_POSITION_UNSUPPORTED` 拒绝；不得以浏览器中的行号变化证明保存一致。

该事实是项目当前能力边界，不是 SpreadJS 组件能力断言。组件的 `setFormula`、`addSheet`、`setDataValidator` 等 API 仍然存在，但当前 AI 执行资格必须同时满足：

1. Spread.Sheets 17.1.5 支持操作；
2. 当前授权保存表示能完整往返该语义；
3. 能建立 §14 规定的 plan/op 作用域恢复契约；
4. 数据披露符合 §3。

`saveProfile` 由保存服务端根据实际保存契约返回，模型和浏览器不得自行声明。当前唯一档案为 `REGISTERED_VALUES_V1`。浏览器 `succeeded` 只表示本地执行完成，绝不能弥补保存表示缺失。[S4][S5][S13][S16]

### 2.2 `REGISTERED_VALUES_V1` 操作矩阵

| 操作 | 当前 AI 执行资格 | 保存/状态语义 |
| --- | --- | --- |
| `inspect_structure/select_range/navigate/find` | 开放，免写入确认 | 只读或视图导航；find 的内容依赖结果只供本地用户。 |
| `set_values/clear_values/replace` | 仅注册数据表、既有非空记录的值-only 范围 | 操作后每条受影响记录仍须非空；整行清空、把记录改为全空或向既有空行写值以占用其位置均拒绝。 |
| `append_rows` | 仅注册数据表末尾，每条新记录至少一个字段含非空 D2 值 | 保存追加后的非空记录序列；新增空行拒绝，列结构固定。 |
| `insert_rows/delete_rows` | **当前不开放**，返回 `RECOVERY_CONTRACT_UNSUPPORTED` | 不在操作枚举中；不承诺引用调整、行属性或筛选状态的完整恢复。 |
| `fill` | 仅既有非空记录上产生普通值的确定性填充 | 填充后每条记录仍须非空；公式填充不开放。 |
| `copy_paste(values)` | 仅同一注册数据表内既有非空记录的值复制 | 粘贴后每条记录仍须非空；公式/验证复制不开放。 |
| `sort` | 仅注册数据表内所有记录均非空的完整有界数据区域 | 排序前后不得含全空记录；保存排序后的非空记录顺序。 |
| `filter/unfilter/reset` | 开放为本地视图操作，必须确认 | 当前只保证本地行可见性，不承诺筛选状态持久化或共享；预览必须标明。 |
| `set_validation`、既有数据检查 | 新值规则校验开放；`set_validation` 写入不开放；既有数据检查仅本地 | 注册 schema 已支持的验证继续有效；任意新验证器无完整保存表示。 |
| `set_formulas`、公式填充/复制、跨 sheet 写入 | **当前不开放** | 当前保存表示会丢失或改变公式及跨 sheet 语义。 |
| `add_sheet/rename_sheet` | **当前不开放** | 当前保存表示不能往返任意多 sheet 结构。 |
| `delete_sheet` | **移除** | 无操作 schema、无执行入口、无恢复承诺。 |

任何其他 saveProfile 必须逐项声明等价的保存往返和恢复资格，不能通过名称推断支持公式、多 sheet 或验证。[S1][S5][S13][S16]

## 3. 角色、权威边界与数据分类

### 3.1 三类权威与执行职责

| 角色 | 权威职责 | 不得负责 |
| --- | --- | --- |
| AI 规划器 | 根据白名单结构和用户意图提出结构化候选计划。 | 不得访问 Workbook/数据库真实值、执行 Spread.Sheets、批准计划或宣告成功。[A1][A2] |
| 服务端计划域 | 根据**当次认证**建立 tenant/user，校验 Workbook 权限、saveProfile、D2 和操作 schema；保存计划与确认运行记录。 | 不得信任模型或浏览器自报 tenant/user；不得把浏览器版本当作服务端独立实测；不得接触 D3/D4。 |
| 浏览器本地执行器 | 独立持有 Workbook 实例、loadGeneration、contentVersion/viewVersion、查询结果、执行/撤销和恢复事实；仅上报白名单状态。 | 不得上报真实旧值、内容依赖结果、完整事件/异常或恢复点。 |
| 保存服务端 | 声明 saveProfile，在授权保存路径校验并持久化实际值。 | 不得将保存内容转交模型；不得以计划校验代替保存校验。 |

浏览器上报的实例和版本用于与计划期望比对，服务端负责授权和 fence，但不宣称能独立观察浏览器 Workbook。实际执行和撤销只能由持有该实例的浏览器完成；任意服务实例可处理计划元数据请求，不代表能恢复浏览器本地数据。[A1][A2][S15]

### 3.2 数据分类与输出白名单

| 类别 | 示例 | AI / 计划域 | 浏览器本地 | 强制规则 |
| --- | --- | --- | --- | --- |
| D0 注册结构白名单 | Workbook/sheet 标识、注册字段 code/label/type、注册 schema 明确批准披露的验证元数据 | 允许，最小化分页 | 允许 | 只有注册 schema 白名单字段；不等同整个 Workbook 当前验证器。 |
| D1 计划元数据 | 计划目标 `RangeRef`、选区、planId、实例/版本/fence、saveProfile、无内容语义错误码 | 允许 | 允许 | 计划目标与内容派生坐标必须区分。 |
| D2 用户提供的新输入 | 新标量/二维数组、公式文本、查找/替换文本、筛选字面量、填充参数、新验证规则 | 允许，标记 `origin=user_supplied` | 允许 | 必须来自当前明确输入或由其确定性生成，不得夹带旧值。 |
| D3 既有真实内容 | 旧值、公式及结果、既有验证器列表/公式/来源/输入与错误文案、批注、剪贴板、`pasteData`、完整事件/异常、JSON/XLSX | **禁止** | 仅受控本地使用 | 保存服务端只能走独立授权保存链，不得进入计划域、模型、遥测或日志。[M4][G4] |
| D4 内容依赖派生结果 | 搜索/筛选/验证的坐标、计数、有无匹配、0 行结果、违规位置、局部前后对照、内容摘要/哈希 | **禁止** | 仅受控本地显示和恢复 | 即使去值、分页、哈希或只返回布尔也可能反推旧值，不得进入 AI、计划域或其日志。 |

**验证器特别规则**：D0 只含注册 schema 明确允许披露的 `ruleType`、比较符及获批字段约束。当前 Workbook 既有 `createListValidator` 列表字面量、公式验证/公式列表、来源文本、输入消息和错误消息全部按 D3。`getDataValidator` 完整对象只在浏览器本地使用，不得序列化给 AI 或计划域。用户本次新建规则仍属 D2，但当前 saveProfile 不允许写入。[S13][M6]

**本地查询回包**：find、filter 和既有数据检查对 AI/计划域只返回 `accepted/rejected/stale/completed` 等计划受理状态及随机、无内容语义的 `localQueryId`；不得返回逐查询布尔答案。`localQueryId` 只用于绑定同一本地快照，不得编码文本、坐标、数量或结果。[S8][S12][A1]

## 4. 上下文、计划、共享状态与 fence

### 4.1 分离的上下文

```text
ServerSecurityContext {
  tenantId, userId, workbookId, permissions, saveProfile
} // 服务端根据当次认证和授权数据建立

BrowserWorkbookContext {
  workbookInstanceId, loadGeneration,
  activeSheet: { sheetName, sheetIndex },
  selection: RangeRef[], schemaVersion
} // 浏览器本地事实
```

- `workbookInstanceId + loadGeneration` 防止旧页、重载或迟回响应写入新实例；`sheetName + sheetIndex + loadGeneration` 共同定位目标。
- sheet 重命名/重排、Workbook 重载或 `fromJSON` 后旧计划 `stale`，不得改投同名/同索引的新目标。
- 所有 RangeRef 使用 0 基 `row,col,rowCount,colCount` 且有界；A1 仅用于显示和输入，偏移由统一范围规则处理。[S3][S4]

### 4.2 PlanOperation 与当前资格

```text
PlanOperation =
  inspect_structure | select_range | navigate | find |
  set_values | clear_values | replace | append_rows |
  fill | copy_paste | sort | filter |
  set_formulas | set_validation | add_sheet | rename_sheet
```

最后四项只用于能力拒绝和说明，在 `REGISTERED_VALUES_V1` 下不得进入 `preview_ready`。`delete_sheet`、`insert_rows`、`delete_rows` 均不存在于操作枚举；后两者请求返回 `RECOVERY_CONTRACT_UNSUPPORTED`。`copy_paste` 当前只允许 `values`；`filter` 同时表示 `filter/unfilter/reset` 的 `action` 参数。[S3][S4][S10][S12]

### 4.3 共享计划记录与 TTL

```text
EditPlan {
  planId, planGeneration, stateRevision, confirmationId, executionFence,
  contextFingerprint, saveProfile, schemaVersion,
  operations[], targetVersions[], modelDataManifest[],
  summary, createdAt, expiresAt, status, outcomeUnknown
}

status = planning | preview_ready | confirmed | applying |
         succeeded | rejected | stale | cancelled |
         failed | partially_applied | undone
```

- 计划、确认和运行记录以 `tenant + user + workbook + planId` 为边界存入**共享 Redis**，采用项目既定 AI 会话 TTL，不进入业务数据库；TTL 到期转为 `stale` 并清除到期记录，不能失效后放行。
- `planGeneration` 只标识不可变的计划内容与上下文，内容变化必须产生新 planId/generation 并重新预览确认；`stateRevision` 随每次状态转换通过 CAS 递增。`confirmationId` 绑定同一 planId/planGeneration/内容摘要，`executionFence` 标识一次初次执行或 §15.4 的明确重试。旧 stateRevision/generation/fence 的响应不得覆盖新状态。
- 确认、查询、执行受理和运行记录查询必须幂等，任意服务实例都能从共享记录继续处理；同一 confirmationId + executionFence 不得产生两次执行。同一 confirmationId 除初次执行外，只能在 §15.4 的零修改条件下对应一次重试 fence。
- 本地恢复点、旧值预览、内容摘要和查询快照只属浏览器，不写入 Redis，不作为跨服务实例事实源。
- 运行记录是有 TTL 的计划状态，不默认成为永久业务审计；需要业务审计时另受独立授权和保留政策约束。
- `modelDataManifest` 只列 D0/D1/D2；D3/D4 以 `localOnlyRequirements` 的类别标记表示，不包含内容、坐标结果或摘要。

依据：工具执行与权限由应用负责。[A1][A2] 共享 Redis、TTL、CAS 和 generation fence 是项目运行契约。

### 4.4 状态语义

- `preview_ready → confirmed` 只能由当前认证用户显式触发；模型文本、流式参数完成或工具调用不构成确认。
- `failed` 仅用于已核实零修改；`cancelled` 用于规划取消，或执行中停止后已核实零项执行且零修改。
- 任何有修改或无法核实修改结局的停止/异常均进入 `partially_applied`；结局不明时同时携带 `outcomeUnknown=true`，不新增含糊 `unknown` 状态。
- `succeeded` 只表示浏览器计划完成；`undone` 只表示 §14 规定的逆操作及后置核对均完成；二者都不等于保存成功。
- `partially_applied` 必须保留实际逐项结果和恢复状态，不得用“已调用撤销”替代恢复成功。[S14][M2]

## 5. 页面布局、切换与敏感数据生命周期

### 5.1 用户场景

用户在左侧选择不同 Excel，在中央编辑当前 Workbook 的 sheet，并通过 AI 面板完成当前 saveProfile 允许的操作；切换后不应残留上一文件的旧值预览或可恢复数据。

### 5.2 交互与状态

- 布局只保留左侧 Excel 列表、中央 Workbook（含 sheet tab）、AI 对话/计划面板。
- 左侧切换不是 `setActiveSheet`；中央 sheet tab 才是同 Workbook 切换。每个 Workbook 只保留不含 D3/D4 的草稿和计划摘要，不在后台执行。
- `applying` 禁止切换、重载和修改目标区域；停止只阻止后续未执行项，最终状态按 §4.4。
- 切回后必须重校验权限、saveProfile、实例、版本和计划 TTL；本地预览/恢复点已经清除的计划不得恢复原执行资格。

### 5.3 数据边界与生命周期

- D3/D4 预览、查询快照、恢复点只能位于受控内存，不得进入 `sessionStorage/localStorage`、Redis、遥测、日志或持久化缓存。
- 计划在执行前失效、用户放弃、成功结果已审阅且恢复期结束、Workbook 切换、登出或实例销毁时，必须清除对应 D3/D4 数据和旧值预览 DOM；部分失败且仍需恢复的数据保留至恢复/放弃或上述上下文终止事件。
- Workbook 切换后不得把上一文件的旧值预览留在 DOM、隐藏节点、可访问性树或事件闭包中；旧计划只能保留去值摘要并标记本地执行/撤销不可用。
- 所有 SpreadJS 事件、命令、异常和撤销栈只投影白名单标量：事件类型、planId/opId、计划 RangeRef、版本、状态和映射错误码。禁止记录完整 args、`pasteData.text/html/image`、`toJSON/getArray` 结果、撤销栈项、恢复点或原始异常消息/堆栈。[S10][S15]

### 5.4 Spread.Sheets 17.1.5 映射

```text
workbook.getActiveSheet()/getActiveSheetIndex()
workbook.setActiveSheet(name)/setActiveSheetIndex(index)
Events.ActiveSheetChanging // 不允许时 args.cancel = true
Events.ActiveSheetChanged  // 更新上下文、解绑/绑定事件
Events.ClipboardPasting/ClipboardPasted // 仅白名单投影，禁止 pasteData 外传
workbook.destroy() // 同步触发本地 D3/D4 清理
```

### 5.5 引用与裁决

官方依据：[S1][S2][S10][S15]。Microsoft 的变更定位可借鉴用户审阅，但不证明跨 Workbook 或本地数据生命周期。[M2] 上述清理与投影白名单为项目裁决。

## 6. 选择、定位与白名单结构读取

### 6.1 用户场景

用户说“选中明细表 A2:D50”“跳到汇总表 B4”“这个 sheet 有哪些注册字段和获批验证约束”。

### 6.2 交互与状态

- `select_range/navigate/inspect_structure` 免写入确认，但必须显示目标 sheet/range；成功后更新选区或滚动位置。
- 多选区保持多个 RangeRef，不合并成包含未选单元格的大矩形。
- 结构结果分页返回 sheet 清单、注册字段和白名单验证元数据；行列数量可返回，真实数据行不返回。
- 目标不存在、不可激活、越界或实例替换时 `rejected/stale`，不改变选区；选择导航不进入数据撤销栈。

### 6.3 数据边界

只含 D0/D1。禁止用 `getArray` 提供选区上下文，禁止返回 `foundString`、既有验证器对象或任意首行文本；只有注册 schema 表头映射可披露。内容依赖结果不属于本工具输出。[S4][S13]

### 6.4 Spread.Sheets 17.1.5 精确映射

```text
sheet.getSelections(): Range[]
sheet.addSelection(row, column, rowCount, columnCount): void
sheet.setSelection(row, column, rowCount, columnCount): void
sheet.setActiveCell(row, col): void
sheet.showCell(row, col, VerticalPosition.nearest, HorizontalPosition.nearest): void
sheet.getRowCount(SheetArea.viewport?): number
sheet.getColumnCount(SheetArea.viewport?): number
workbook.getSheetCount()/getSheet(index)
workbook.setActiveSheet(name): void
```

`Range` 构造为 `new GC.Spread.Sheets.Range(r,c,rc,cc)`。[S3][S4]

### 6.5 引用与裁决

官方依据：[S1][S3][S4][S15][M3]。“白名单结构可读、真实值及派生结果不可读”为项目裁决。

## 7. 单元格、范围与记录追加

### 7.1 用户场景

用户说“把选区填成待审核”“清空 E2:E10 但保留该记录其他字段”“追加一条含状态的新记录”“追加一条空白记录”或“在第 10 行插入一行”。后两类空行/行结构请求分别展示保存与恢复限制。

### 7.2 交互与状态

- `set_values/clear_values/append_rows` 均进入计划、预览、确认、执行；预览列出目标注册数据表、范围、动作、D2 新值、计划影响行列数、非空记录保存语义及恢复资格。
- 标量填充与二维数组精确写入必须区分；尺寸不符、越界、只读、schema 不符、含公式或 saveProfile 不符时 `rejected`。
- 设值、清空和替换只能作用于既有非空记录，且操作后每条受影响记录仍至少一个字段非空。整行清空、把所有字段改为空、或向既有全空行写值以依赖其占位，均返回 `EMPTY_RECORD_POSITION_UNSUPPORTED`，不得进入 `preview_ready`。
- `append_rows` 只能追加到本地注册数据记录末尾，每条新记录必须至少一个字段含非空 D2 值；任一新记录全空即拒绝整个计划，不得先创建空行再依赖后续保存补值。
- `insert_rows/delete_rows` 不在操作枚举中，请求返回 `RECOVERY_CONTRACT_UNSUPPORTED`；不得以行号变化、值矩阵或 `addRows + setArray` 宣称引用、行属性及筛选状态已完整恢复。
- 新记录只应用注册 schema 已支持的字段和验证约束，不承诺复制任意现有验证器或公式；不得增删列。

### 7.3 数据边界

只有 D2 新值进入 AI/计划域；旧行值和本地对照不离开浏览器。后端按白名单 schema 校验 D2 及“每条新记录至少一个非空字段”，保存服务端校验最终非空记录序列。计划影响数量可由范围预先计算；不得把内容依赖验证坐标回传。[S4][S13]

### 7.4 Spread.Sheets 17.1.5 精确映射

```text
sheet.setValue(row, col, value, SheetArea.viewport?, ignoreRecalc?): void
sheet.setArray(row, column, array, false): void
sheet.clear(row, column, rowCount, colCount,
            SheetArea.viewport, StorageType.data): void // 仅限清除后记录仍非空
sheet.addRows(row, count, SheetArea.viewport?): void // 仅非空 D2 记录追加
sheet.getFormula(row, col, SheetArea.viewport?): string // 仅本地拒绝含公式范围
workbook.suspendPaint()/resumePaint(): void
```

批量值写入使用 `setArray`，不得逐格 `setValue` 作为主路径；`suspendPaint` 不是事务。`addRows` 只表示浏览器追加入口，空行位置和行结构副作用仍受保存/恢复门控。[S3][S4][S6][S7]

### 7.5 引用与裁决

官方依据：[S3][S4][S6][S7][M1]。非空记录、值-only 和仅追加限制为项目裁决；不得从组件行 API 推断空行位置、任意 sheet、公式或行结构恢复能力。

## 8. 公式与同 Workbook 跨 sheet：当前不开放写入

### 8.1 用户场景

用户询问“在汇总表 B2 计算明细表 F 列总和”“把公式向下填充”“解释我粘贴的公式”。

### 8.2 交互与状态

- 公式解释仅在用户明确粘贴公式文本为 D2 时开放，不读取既有公式给 AI。
- 对公式写入、公式填充/复制、跨 sheet 写入请求，当前返回 `rejected(reason=SAVE_PROFILE_UNSUPPORTED)`，不得生成 `preview_ready`，不得先写浏览器再提示保存丢失。
- 同 Workbook sheet 导航和白名单结构读取仍开放；这不等于允许修改其它 sheet。
- 含外部链接、URL、宏、AI 函数的公式始终拒绝，不因 saveProfile 改变而自动放行。

### 8.3 数据边界

AI 只能得到目标 sheet/字段白名单和用户粘贴的 D2 公式；被引用旧值、既有公式和计算结果均属 D3。当前保存链不接收这些 AI 公式写入，保存服务端最终校验也不构成序列化支持。[S5][S16]

### 8.4 Spread.Sheets 17.1.5 映射（仅组件证据，非当前执行路径）

```text
sheet.setFormula(row, col, value, SheetArea.viewport?): void
sheet.getFormula(row, col, SheetArea.viewport?): string // 本地检查，不给 AI
sheet.setArray(row, column, formulaMatrix, true): void // 当前 AI 禁止调用
```

官方跨 sheet 示例为 `=Average('Math - Grade 5'!C5:G5)`；它证明组件公式能力，不证明当前项目保存能力。[S5][MS1]

### 8.5 引用与裁决

官方依据：[S4][S5][MS1][M1]。当前不开放是项目保存表示裁决，不是声称 SpreadJS 或业界不支持跨 sheet 公式。

## 9. 确定性值填充

### 9.1 用户场景

用户选择已有起始值后说“向下填充到第 100 行”“按日期递增”，或把本次提供的新种子值填充到目标范围。

### 9.2 交互与状态

- 计划明确起始/目标范围、方向、`fillType/series/step/stop/unit` 和保存资格；只开放产生普通值的填充。
- 起始值留在本地，AI 只得到坐标和参数；用户新种子值可作为 D2。
- 目标含 spanned cell、filtered range、公式、越界或不允许覆盖时拒绝；只能填充既有非空记录，且结果不得使任何记录变成全空，否则返回 `EMPTY_RECORD_POSITION_UNSUPPORTED`。官方明确 drag fill 不支持 spanned cell，且不作用于 conditional format 或 filtered range。[S9]
- 大范围只在本地显示分页前后对照；确认前不得改变实际单元格；本地验证结果只供用户审阅。

### 9.3 数据边界

起始值、推断序列、计算结果及验证坐标全部属于 D3/D4，只在浏览器处理。AI 不得执行依赖真实值的缺失值猜测或统计插补。[S9][O2]

### 9.4 Spread.Sheets 17.1.5 精确映射

```text
sheet.fillAuto(startRange, wholeRange, {
  fillType, series, direction?, step?, stop?, unit?
}): void
sheet.options.allowUserDragFill // 用户拖拽入口，不替代 AI 确认
Events.InvalidOperation / InvalidOperationType.dragFill // 仅映射错误码
```

17.1.5 的 `IFillOptions` 字段为 `direction`，不得按更高版本网页改成 `fillDirection`。[S3][S9]

### 9.5 引用与裁决

官方依据：[S3][S9][S6][G2]。确定性值填充和禁止真实值插补为项目裁决。

## 10. 查找与替换：结果仅本地

### 10.1 用户场景

用户说“在当前 sheet 找‘待复核’”“只在注册数据表 A2:D500 替换为‘已复核’”“在整个 Workbook 找下一个匹配项”。

### 10.2 交互与状态

- 查找条件包括目标 sheet/有界范围、searchString、大小写、通配符、整格匹配、搜索目标和顺序。
- 查找在浏览器执行；坐标、总数、下一页和 0 匹配结果只向本地用户显示，用户点击坐标可定位。AI/计划域只收到 `completed + localQueryId`，不知道有无匹配。
- 替换只限注册数据表既有非空记录的值-only 范围，必须使用同一 `localQueryId` 对应的本地匹配快照、目标版本和 D2 replacement；替换后每条记录仍须非空，否则返回 `EMPTY_RECORD_POSITION_UNSUPPORTED`。预览的新文本、匹配数和坐标只在本地显示。
- 全部替换必须显式确认。快照后内容变化使计划 `stale`；不得把匹配坐标发给后端重新组装计划。
- 无匹配是本地成功的只读结果，替换数为 0 时不写值；这些事实不向 AI/计划域返回。替换部分失败按 `partially_applied`，应用计数只本地展示。

### 10.3 数据边界

searchString/replacement 是 D2；`foundString`、匹配坐标、匹配数量、空结果、旧文本和本地快照均属 D3/D4，禁止进入 AI、计划域及日志。即使分页或仅返回 true/false 也不允许，因为连续候选查询可反推旧值。[S8][A1]

### 10.4 Spread.Sheets 17.1.5 精确映射

```text
condition = new GC.Spread.Sheets.Search.SearchCondition()
condition.searchString = userSuppliedText
condition.startSheetIndex / endSheetIndex
condition.rowStart / rowEnd / columnStart / columnEnd
condition.sheetArea = SheetArea.viewport
condition.searchTarget = SearchFoundFlags.cellText // 或本地显式目标
condition.searchFlags = SearchFlags.blockRange | 其他选项
condition.searchOrder = SearchOrder.nOrder
workbook.search(condition): SearchResult  // 单个结果
worksheet.search(condition): SearchResult // 单个结果
```

`Workbook.search`/`Worksheet.search` 每次返回单个 `SearchResult`，不直接返回匹配集合或总数。本地列表必须在有界范围内重复搜索、按 sheet/row/col 去重，并从上一次最后坐标继续；到达范围末尾、无新坐标或达到本地页/扫描上限时终止。续页基于最后坐标，整个派生集合只供本地使用。[S8]

替换采用“本地搜索快照 + §7 值写入”，不得编造通用 `replace()`。`SearchResult.foundString` 不进入任何上报字段。[S4][S8]

### 10.5 引用与裁决

官方依据：[S4][S8][M7][O3]。本地重复搜索终止规则、快照绑定和结果保密为项目裁决。

## 11. 同注册数据表的值复制粘贴

### 11.1 用户场景

用户说“把 A2:D20 的值复制到 F2”“只复制值，不带公式或验证”。

### 11.2 交互与状态

- 当前只开放同一注册数据表内既有非空记录的 `values` 复制；公式、验证、跨 sheet、跨 Workbook、剪切和系统剪贴板均不开放。
- 计划显示源/目标 RangeRef、尺寸、覆盖计划数、值-only 与保存资格；尺寸不符、只读、含公式、源范围失效或粘贴后任一记录全空时拒绝，后者返回 `EMPTY_RECORD_POSITION_UNSUPPORTED`。
- 粘贴完成后只向 AI/计划域返回计划状态和版本；实际内容、应用差异及本地恢复信息不返回。

### 11.3 数据边界

AI 只获得计划源/目标元数据。源值、`clipboardText`、`pasteData.text/html/image`、完整 Clipboard 事件参数和撤销栈均属 D3，不得进入 prompt/tool result/日志/遥测。[S10][S15]

### 11.4 Spread.Sheets 17.1.5 精确映射

```text
workbook.commandManager().execute({
  cmd: "clipboardPaste",
  sheetName: targetSheetName,
  fromSheet: sourceWorksheet, // 与目标同属当前注册数据表
  fromRanges: Range[],
  pastedRanges: Range[],
  isCutting: false,
  clipboardText: "",
  pasteOption: ClipboardPasteOptions.values // 1
})
Events.ClipboardPasting // 本地预检失败 args.cancel=true；禁止记录 pasteData
Events.ClipboardPasted  // 仅白名单状态投影
```

`ClipboardPasteOptions.formulas=3`、`validation=7` 虽存在，当前 AI 不得调用；`all=0` 也不开放。[S10]

### 11.5 引用与裁决

官方依据：[S10][S15][M8][O4]。仅同表值复制及事件数据白名单为项目裁决。

## 12. 排序与筛选

### 12.1 用户场景

用户说“按金额降序、再按日期升序排列注册表 A1:D500”“只显示状态为待审核的行”“清除筛选”。

### 12.2 交互与状态

- 排序计划明确完整有界数据区域、表头排除、多个 `{index,ascending}`、`ignoreHidden/groupSort` 和保存资格；不得只排序孤立列破坏行对应关系。
- 排序必须计划、预览、确认，并满足 §14 的全范围值恢复契约；排序范围内存在任一全空记录时返回 `EMPTY_RECORD_POSITION_UNSUPPORTED`，不得依赖其占位或排序后位置。只有所有记录均非空时，排序后的记录顺序才可经当前保存链保存。
- `filter/unfilter/reset` **全部**必须计划、预览和显式确认。预览给出范围、条件、原状态恢复能力，以及“当前仅本地视图、不承诺持久化或共享”的明确标记。
- 筛选只改变本地行可见性，改变 viewVersion；合法 0 行是本地成功结果，但计数和 0 行事实只留在本地。`reset` 不得被当作无需确认的普通导航。
- 隐藏行策略必须显式；分组数据无明确规则时拒绝自动排序。`unfilter(col?)` 与 `reset()` 不得混用。

### 12.3 数据边界

排序键值、现有行、筛选匹配值、可见行计数、筛选坐标及 0 行结果只在浏览器。AI 只获得字段、计划范围、排序方向、D2 筛选条件和无内容语义的计划状态；不得返回唯一值列表或逐查询筛选答案。[S11][S12]

### 12.4 Spread.Sheets 17.1.5 精确映射

```text
sheet.sortRange(row, column, rowCount, columnCount, byRows,
  Array<IValueSortInfo | ICellColorSortInfo | IFontColorSortInfo | ICustomSortInfo>,
  { ignoreHidden?, groupSort? }?): boolean
// 当前值排序：{ index, ascending }

sheet.rowFilter(new GC.Spread.Sheets.Filter.HideRowFilter(
  new GC.Spread.Sheets.Range(r,c,rc,cc)))
filter.addFilterItem(col, condition): void
filter.filter(col?): void
filter.unfilter(col?): void
filter.reset(): void
filter.isFiltered(col?): boolean          // 仅本地
filter.isRowFilteredOut(row): boolean     // 仅本地
Events.RangeSorted                       // 更新 contentVersion
Events.RangeFiltered                     // 更新 viewVersion，仅白名单状态
```

### 12.5 引用与裁决

官方依据：[S11][S12][G5]。筛选确认、本地非持久化语义、隐藏行和结果保密为项目裁决。

## 13. 数据验证与注册规则

### 13.1 用户场景

用户说“校验这些新值是否符合状态枚举和金额规则”“检查既有数据哪些行不合法”“把状态列改成新的下拉规则”。

### 13.2 交互与状态

- 新值写入前由后端按注册 schema 白名单校验 D2；浏览器执行后进行本地验证，违规位置只向本地用户显示。
- 既有数据检查只在浏览器运行，坐标、数量、有无违规及违规位置不返回 AI/计划域；只返回 `completed + localQueryId`。
- `set_validation` 当前因保存表示不足而 `rejected`，不得写入浏览器后再丢失。注册 schema 已支持的验证规则继续按既有加载/保存链处理。
- 无效高亮和 `ValidationError` 是本地反馈，不等于程序写入已被全部阻止；保存服务端最终业务校验独立执行。[S13][M6]

### 13.3 数据边界

只有注册 schema 明确批准的验证元数据是 D0；用户新规则是 D2 但当前不可写入。既有验证器的列表、公式、来源、输入消息、错误消息以及违规旧值和坐标均为 D3/D4。`getDataValidator` 完整对象只在本地使用。[S13]

### 13.4 Spread.Sheets 17.1.5 精确映射

```text
sheet.setDataValidator(row, col, validator, SheetArea.viewport?): void // 当前 AI 禁止
sheet.setDataValidator(row, col, rowCount, colCount, validator, SheetArea.viewport?): void // 当前 AI 禁止
sheet.getDataValidator(row, col, SheetArea.viewport): DefaultDataValidator // 仅本地
DataValidation.createListValidator/createFormulaListValidator/createFormulaValidator(...)
DataValidation.createNumberValidator/createDateValidator/createTextLengthValidator(...)
workbook.options.highlightInvalidData = true
Events.ValidationError // 仅映射无内容语义错误码，详细位置本地保留
```

### 13.5 引用与裁决

官方依据：[S13][S15][M6]。白名单验证元数据、保存门控和本地检查结果为项目裁决。

## 14. Plan 作用域撤销与失败恢复（仅可证值操作）

### 14.1 用户场景

用户确认值操作后点击“撤销本次 AI 操作”，或部分失败后选择“恢复本次已执行项”。

### 14.2 可执行资格

- 每个 op 必须具有 `planId + opId` 作用域的正向操作、精确逆操作、完整本地前置状态、预期后置状态和实际恢复结果；缺一项则该 op 不得执行。
- 当前仅值-only 操作可满足资格。受影响范围检测到公式、跨 sheet 引用或可能产生范围外公式重算时直接拒绝，不把间接影响留给恢复猜测。
- 设值、清空、替换、填充、复制和排序的每条受影响记录必须在操作前后均非空；任何依赖空行占位的操作返回 `EMPTY_RECORD_POSITION_UNSUPPORTED`。追加只允许非空 D2 新记录，`insert_rows/delete_rows` 返回 `RECOVERY_CONTRACT_UNSUPPORTED`，不得扩展快照来保留其执行资格。
- 多 op 计划逐项保存 before/after 版本和本地内容核对信息；撤销按逆序执行。每项恢复前必须确认当前仍是该 op 的预期后置状态，否则停止并保留 `partially_applied`。
- `undone` 只有在全部目标逆操作完成且本地后置核对一致后才能设置；仅调用 API、仅返回 true 或仅看到栈变化均不充分。

### 14.3 各操作恢复契约

| 操作 | 本地前置/后置状态 | 逆操作与核对 |
| --- | --- | --- |
| 设值、清空、替换、值填充、值复制 | 目标有界范围 before/after 值矩阵、目标版本；每条记录前后均非空 | 当前匹配 after 时用 `setArray(...,false)` 恢复 before；逐格本地核对。 |
| 追加非空记录 | 追加位置、行数、逐条非空 D2 新值、原非空记录序列和 after 版本 | 当前匹配 after 时仅以 `deleteRows` 逆放本次末尾追加，核对原非空记录序列；任何关联状态无法证明时不得追加。 |
| 排序 | 整个有界排序区域 before/after 行值和版本，所有记录均非空 | 当前匹配 after 时恢复完整 before 行值顺序并核对；范围不全或含空行不得执行。 |
| 筛选/清筛选/重置 | 原 filter 对象状态、条件和 viewVersion | 当前视图未变时恢复原筛选状态并本地核对；无法完整捕获则不得执行。 |

本地 before/after 内容摘要只用于浏览器核对，属于 D4，不得上报。SpreadJS 原生 `undoManager.undo()` 撤销全局栈顶命令，不能证明栈顶属于 planId，**不得作为计划级撤销或失败恢复机制**；普通用户 Ctrl+Z 与 AI plan 恢复是不同入口。[S14]

### 14.4 数据边界与生命周期

恢复点只含当前 saveProfile 所需的本地值和筛选状态，受 §5.3 清理约束，不进入 Redis、业务数据库、日志、遥测或跨服务实例状态。Workbook 重载/切换、登出或实例销毁后不得承诺恢复。`fromJSON` 不得用于 AI 操作撤销或回滚。[S14][S16]

### 14.5 Spread.Sheets 17.1.5 精确映射

```text
sheet.getArray(row, column, rowCount, columnCount, false): any[] // 仅本地 before/after
sheet.setArray(row, column, array, false): void
sheet.addRows(row, count, SheetArea.viewport?): void    // 仅追加非空 D2 记录
sheet.deleteRows(row, count, SheetArea.viewport?): void // 仅逆放本次末尾追加，不开放 delete_rows
sheet.rowFilter(value?: RowFilterBase): any
workbook.undoManager(): UndoManager // 仅供普通用户原生栈，不作 plan 恢复证明
GC.Spread.Sheets.Commands.startTransaction/endTransaction/undoTransaction // 自定义命令机制，不自动形成 plan 原子项
```

事务 API 是自定义命令的撤销分组，不是跨 op 数据库事务，也不自动携带 planId；`suspendPaint` 不是恢复机制。[S3][S4][S14][S7]

### 14.6 引用与裁决

官方依据：[S3][S4][S14][M2][G2]。plan/op 逆操作、后置核对和收缩到值操作为项目裁决。

## 15. 计划预览、错误、重试与大数据

### 15.1 用户场景

用户先审阅计划再确认；执行中网络失败、目标变化或校验失败，需要知道未做、已做、恢复和保存状态。

### 15.2 计划与预览

- 计划摘要显示 Workbook、目标 sheet/range、动作、D2 新值、计划影响数、saveProfile、保存语义及恢复资格；缺少保存或恢复资格的操作不得进入 `preview_ready`。
- 小范围旧值/新值对照只在浏览器本地生成；大范围仅显示计划参数和本地分页对照。排序显示键和范围，筛选显示条件及本地非持久化语义。
- 已确认计划不可被后续流式响应改写；内容变化产生新 planId/generation 并重新确认。确认时服务端校验认证身份、权限、saveProfile、TTL 和 fence，浏览器再核对本地实例与版本。
- find/select/navigate/inspect_structure 免写入确认；其余所有修改值、行顺序或行可见性的操作均需确认。[M1][G1]

### 15.3 错误与停止状态

| 状态 | 修改语义 | 用户行为 |
| --- | --- | --- |
| `rejected` | 未修改；schema、权限、saveProfile、范围或 D2 不合格 | 修改意图或范围后重新计划。 |
| `stale` | 实例、版本、权限或 TTL 失效，计划未执行 | 基于原意图重新预览确认。 |
| `cancelled` | 规划取消，或停止后已核实零修改 | 保留去值草稿或放弃。 |
| `failed` | 已核实零修改 | 可在 §15.4 条件下由用户明确重试。 |
| `partially_applied` | 有修改或无法核实；`outcomeUnknown=true` 表示结局不明 | 停止后续项，显示本地实际结果与恢复状态。 |
| `succeeded` | 浏览器计划完成 | 本地审阅、按 §14 撤销或进入保存流程。 |
| `undone` | 全部逆操作和后置核对完成 | 显示恢复结果；后续变化时不得强行重做。 |

网络超时不能证明未执行；停止时有修改或无法核实均为 `partially_applied`，不得显示 `cancelled/failed/succeeded`。[S14][S15]

### 15.4 写重试

只有在**已核实未产生任何修改**、计划仍在 TTL 内、planGeneration/版本/权限/saveProfile 均未变时，用户才能以同一 confirmationId 明确触发一次重试，并获得新的 executionFence 和递增后的 stateRevision；planGeneration 保持不变是因为计划内容未变。任何部分修改、结局不明、计划或版本变化均须重新预览和确认；模型不得自动重试写操作，旧 stateRevision/fence 回包不得覆盖新状态。[A1][A2]

### 15.5 大数据与结果最小化

- 所有结构清单、计划操作和本地预览必须有界并分页；每页大小和单计划最大单元格数由服务端正整数上限约束，超出时缩小范围。官方未提供本项目统一数值，不伪造性能基准。
- 分页只限制报文大小，不能作为可披露 D4 的理由。搜索/筛选/验证坐标、计数、空结果、内容哈希和唯一值列表始终只在本地。
- 禁止整表 `getArray`、整 Workbook `toJSON`、无界整列写入和全量前后对照进入模型工具链；本地操作也必须有界。
- 批量本地读写使用局部 `getArray/setArray`，修改使用成对 `suspendPaint/resumePaint`。用户要求真实值分析时，保密模式只提供结构说明或确定性局部操作。[S6][S7][M9][G7]

### 15.6 Spread.Sheets 17.1.5 映射与引用

```text
sheet.getArray(row, column, rowCount, columnCount, getFormula?): any[] // 仅本地有界页
sheet.setArray(row, column, array, setFormula?): void
workbook.suspendPaint()/resumePaint(): void
workbook.suspendEvent()/resumeEvent(): void // 不替代版本/fence
Events.CellChanged/RangeChanged/RowChanged // 更新 contentVersion，白名单投影
Events.SelectionChanged                    // 更新 D1 选区
```

官方依据：[S6][S7][S15][M9][G7][A1]。错误状态、重试和结果最小化为项目裁决。

## 16. 多 sheet、跨 Excel 与 fromJSON 生命周期

### 16.1 多 sheet 导航与结构变更边界

**用户场景**：用户在同一 Workbook 切换 sheet、读取结构，或请求新增/重命名/删除 sheet。

**交互与状态**：导航和白名单结构读取开放；`add_sheet/rename_sheet` 当前因保存表示不足而拒绝；`delete_sheet` 无操作入口并直接拒绝，不设计依赖扫描、恢复或持久化承诺。多 sheet 值写入在当前 saveProfile 下同样拒绝。

**数据边界**：只交换 sheet 名、索引、可见性和注册结构等 D0/D1；sheet 内容、公式和依赖坐标不发给 AI。

**17.1.5 API**：

```text
workbook.getSheetFromName(name): Worksheet
workbook.setActiveSheet(name): void
workbook.setActiveSheetIndex(index): void
workbook.addSheet(index, sheet?): void       // 当前 AI 禁止
worksheet.name(value?): any                  // 当前 AI 禁止用于重命名
workbook.removeSheet(index): void            // 不纳入操作，永不调用
worksheet.visible(value?: boolean | SheetTabVisible): any
```

**引用**：[S1][S2][S15]。保存门控与 `delete_sheet` 移除为项目裁决。

### 16.2 跨 Excel 明确排除

**用户场景**：用户切换 Excel，或提出“把 A 文件和 B 文件合并”“让 A 的公式引用 B”。

**交互与状态**：手动切换允许；跨 Excel 请求直接提示仅支持同一 Workbook 内的当前开放操作，不生成跨簿计划。切换后可在新 Workbook 独立发起请求。

**数据边界**：工具 schema 不接受多个 workbookId；一个计划不得含两个 Workbook 的 RangeRef，不得合并两个文件的结构或值。

**API 裁决**：没有跨 Workbook 调用映射；不得用独立 Workbook 的 `toJSON/fromJSON` 拼接事务或外部链接。

**依据**：Google `batchUpdate` 针对单个 spreadsheetId；`IMPORTRANGE` 有独立授权/刷新边界；Univer 核心跨簿公式要求同实例共享计算环境。[G3][G6][U1] 排除跨 Excel 是项目裁决。

### 16.3 `fromJSON` 的 Promise 约束

**用户场景**：Excel 首次加载、上传读回或重载时，AI 工具和编辑必须等待稳定状态。

**交互与状态**：

- 调用后进入 `loading/restoring`，禁用工具、确认和编辑；Promise 完成前不得读取新 sheet、绑定事件、计算结构或写入。
- 必须 `await workbook.fromJSON(json, options)`；成功后枚举 sheet、恢复只读、绑定事件、更新 loadGeneration 并使旧计划 `stale`。
- Promise 拒绝时进入加载失败，只保留映射错误码；迟到的旧 Promise 不得覆盖新 loadGeneration。
- `suspendPaint/resumePaint` 在成功和异常路径均配对，旧 sheet 事件解绑；Workbook `fromJSON` 不得用于 AI 预览、普通写入、撤销或回滚。

**数据边界**：输入 JSON 与 `toJSON()` 含真实 Workbook 内容，只允许授权加载/保存路径使用，绝不进入 AI、计划域、日志或 Redis 运行记录。

**17.1.5 API**：

```text
workbook.fromJSON(workbookData: Object,
  deserializationOptions?: GC.Spread.Sheets.IDeserializationOptions): Promise<any>
workbook.toJSON(serializationOption?: GC.Spread.Sheets.ISerializationOption): Object
workbook.destroy(): void
```

**引用**：[S2][S16][S14][S15]。官方明确 17.0.0 起返回 Promise；等待、代次和禁用状态为项目裁决。

## 17. 权限、运行记录与结果表述

### 17.1 用户场景

不同用户拥有不同 Excel 权限；用户需要知道操作是否应用、撤销和保存，而运行记录不得泄露业务值或被误当永久审计。

### 17.2 交互、状态与数据边界

- 服务端每次规划和确认都根据当次认证校验 tenant + user + workbook 权限；浏览器上下文中的身份字段只用于展示，不能作为授权依据。
- 只读用户可查看白名单结构和导航，不能确认写计划；权限或 saveProfile 变化使计划 `rejected/stale`。
- 共享 Redis 运行记录只含 planId/generation/fence、操作类型、计划 RangeRef、版本、D2 来源标记、saveProfile、状态、映射错误码、认证用户和 TTL 时间；不得含完整 prompt、D3/D4、原始 tool result、完整事件/异常或恢复点。
- 计划应用、撤销和保存分别显示“已应用 / 已撤销 / 已保存”；`succeeded` 不等于已保存，运行记录不默认成为永久业务审计。
- AI 回复只根据白名单结构化状态生成；无结果、超时、部分失败或结局不明时不得编写成功总结。

### 17.3 Spread.Sheets 17.1.5 映射

```text
sheet.options.isProtected = true      // 组件层只读，不替代服务端授权
sheet.getCell(...).locked(...)        // 仅既有保护模型明确时使用
workbook.undoManager().getUndoStack() // 仅本地，禁止输出栈项到模型/日志
```

### 17.4 引用与裁决

官方依据：[S17][M4][G4][A1][A2]。认证身份、共享 TTL 运行记录、去值输出和三状态分离为项目裁决。

## 18. 规格覆盖矩阵

| 能力 | 当前开放边界 | 规格位置 | 17.1.5 核心映射 | 数据/恢复边界 |
| --- | --- | --- | --- | --- |
| 选择/定位/结构 | 开放，白名单结构 | §6 | `getSelections/setSelection/setActiveCell/showCell/getSheet*` | D0/D1，无选区值 |
| 单元格/范围值编辑 | 既有非空记录，操作后仍非空；整行清空和空行占位拒绝 | §7 | `setValue/setArray/clear` | D2 新值，精确 before/after 恢复 |
| 记录追加 | 仅每条含非空 D2 值的末尾 `append_rows`；insert/delete 关闭 | §7、§14 | `addRows`；`deleteRows` 仅逆放追加 | 非空记录序列可保存，逐 op 逆操作 |
| 公式/跨 sheet 写入 | 当前不开放；解释用户粘贴公式可开放 | §8 | `setFormula/setArray(...,true)` 仅组件证据 | 保存表示不足，拒绝执行 |
| 值填充 | 普通值、确定性 | §9 | `fillAuto` | 种子/结果仅本地 |
| 查找替换 | 查找可跨 sheet 本地进行；替换仅注册表值 | §10 | 单结果 `search + setArray` | 坐标/计数/空结果只本地 |
| 复制粘贴 | 同注册表 values only | §11 | `commandManager.clipboardPaste` | 禁止 pasteData/完整事件外传 |
| 排序 | 注册表完整有界区域，所有记录均非空；含空行拒绝 | §12、§14 | `sortRange` | 非空记录顺序可保存，全范围恢复 |
| 筛选/清筛选/重置 | 本地视图，必须确认 | §12 | `rowFilter/filter/unfilter/reset` | 不承诺持久化，结果只本地 |
| 数据验证 | 注册规则校验；任意验证写入不开放 | §13 | `getDataValidator` 本地；`setDataValidator` 禁止 | 既有规则及违规位置保密 |
| 撤销/恢复 | 仅可证值操作，非全局栈顶撤销 | §14 | `getArray/setArray/addRows/deleteRows/rowFilter` | plan/op 逆操作和后置核对 |
| 计划预览确认 | 所有写入含筛选 | §4、§15 | 本地预览 + 受控命令 | 共享 TTL/fence，本地敏感数据不入 Redis |
| 多 sheet | 导航/结构开放；写入和结构变更关闭 | §16 | Workbook/Worksheet API | 显式目标，保存门控 |
| `delete_sheet` | 完全移除 | §16 | 无执行调用 | 无恢复承诺 |
| 跨 Excel | 不纳入 | §16 | 无跨簿 API | 独立会话，不合并上下文 |
| 大数据 | 有界、分页、本地最小化 | §15 | 局部 `getArray/setArray`、暂停重绘 | 分页不改变 D4 禁令 |
| fromJSON Promise | 加载等待，禁止回滚使用 | §16 | `fromJSON(...): Promise<any>` | JSON 不给 AI/计划域 |

本矩阵是覆盖索引，不是实施顺序。

---

## 官方引用 URL

[S1]: https://developer.mescius.com/spreadjs/docs/features/worksheet/work-with-worksheets "SpreadJS — Work with Worksheets"
[S2]: https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Workbook "SpreadJS — Workbook API"
[S3]: https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet "SpreadJS — Worksheet API"
[S4]: https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells "SpreadJS — Work with Cells"
[S5]: https://developer.mescius.com/spreadjs/docs/features/formulas/set-formulas "SpreadJS — Set Formulas"
[S6]: https://developer.mescius.com/spreadjs/docs/BestPractices/SettingLargeAmountsofData "SpreadJS — Set Large Amounts of Data"
[S7]: https://developer.mescius.com/spreadjs/docs/BestPractices/UsingsuspendPaintandresumePaint "SpreadJS — suspendPaint and resumePaint"
[S8]: https://developer.mescius.com/spreadjs/docs/features/workbook/searching "SpreadJS — Search Data"
[S9]: https://developer.mescius.com/spreadjs/docs/features/cells/AutoFillData/dragfill "SpreadJS — Drag Fill"
[S10]: https://developer.mescius.com/spreadjs/docs/features/workbook/clipboard "SpreadJS — Clipboard Operations"
[S11]: https://developer.mescius.com/spreadjs/docs/features/sort-data/sorting "SpreadJS — Sort Data"
[S12]: https://developer.mescius.com/spreadjs/docs/features/rows-columns/filter "SpreadJS — Filter Rows"
[S13]: https://developer.mescius.com/spreadjs/docs/features/datavalidate "SpreadJS — Data Validation"
[S14]: https://developer.mescius.com/spreadjs/docs/features/worksheet/undo "SpreadJS — Undo and Redo"
[S15]: https://developer.mescius.com/spreadjs/docs/scevents "SpreadJS — Events"
[S16]: https://developer.mescius.com/spreadjs/docs/excelimpexp/json "SpreadJS — Import and Export JSON"
[S17]: https://developer.mescius.com/spreadjs/docs/features/worksheet/celllock "SpreadJS — Protect Worksheet and Lock Cells"
[S18]: https://developer.mescius.com/spreadjs/releases/spreadjs-19 "SpreadJS v19 — optional AI Assistant add-on"
[M1]: https://support.microsoft.com/en-us/excel/copilot/get-started-with-copilot-in-excel "Microsoft — Get started with Copilot in Excel"
[M2]: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-review-undo "Microsoft — Review and undo edits made by Copilot in Excel"
[M3]: https://support.microsoft.com/en-us/excel/copilot/copilot-in-excel-tips "Microsoft — Copilot in Excel tips"
[M4]: https://learn.microsoft.com/en-us/copilot/plan/microsoft-365-copilot-privacy "Microsoft — Data, Privacy, and Security for Copilot"
[M6]: https://learn.microsoft.com/en-us/office/dev/add-ins/excel/excel-add-ins-data-validation "Microsoft — Add data validation to Excel ranges"
[M7]: https://support.microsoft.com/en-us/excel/get-started/find-or-replace-text-and-numbers-on-a-worksheet "Microsoft — Find or replace text and numbers"
[M8]: https://support.microsoft.com/en-us/office/keyboard-shortcuts-in-excel-1798d9d5-842a-42b8-9c99-9b7213f0040f "Microsoft — Keyboard shortcuts in Excel（Windows 通用页）"
[M9]: https://learn.microsoft.com/en-us/office/dev/add-ins/excel/performance "Microsoft — Excel JavaScript API performance optimization"
[MS1]: https://support.microsoft.com/en-us/excel/create-or-change-a-cell-reference "Microsoft — Create or change a cell reference"
[G1]: https://support.google.com/docs/answer/16959434 "Google — Build or edit entire spreadsheets with Gemini in Sheets"
[G2]: https://support.google.com/docs/answer/15877199 "Google — Use the AI function in Google Sheets"
[G3]: https://developers.google.com/sheets/api/reference/rest/v4/spreadsheets/batchUpdate?hl=en "Google Sheets API — spreadsheets.batchUpdate"
[G4]: https://support.google.com/a/answer/15706919?hl=en "Google — Generative AI in Workspace Privacy Hub"
[G5]: https://support.google.com/docs/answer/3540681?hl=en "Google — Sort & filter your data"
[G6]: https://support.google.com/docs/answer/3093340?hl=en "Google — IMPORTRANGE"
[G7]: https://developers.google.com/sheets/api/limits?hl=en "Google Sheets API — Usage limits"
[O2]: https://raw.githubusercontent.com/ONLYOFFICE/onlyoffice.github.io/828dffa92d130e4c52af2cd6e2ea45c10fe9bcd3/sdkjs-plugins/content/ai/.dev/helpers/cell/fill-missing-data.js "ONLYOFFICE 官方 AI plugin — fill-missing-data.js（固定 commit）"
[O3]: https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/tools-and-settings/search "ONLYOFFICE — Search and Replace functions"
[O4]: https://helpcenter.onlyoffice.com/docs/userguides/spreadsheet-editor/basic-operations/copy-paste-data "ONLYOFFICE — Cutting/copying/pasting data"
[A1]: https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/how-tool-use-works "Anthropic — How tool use works"
[A2]: https://platform.openai.com/docs/guides/function-calling "OpenAI — Function calling"
[U1]: https://docs.univer.ai/guides/sheets/features/core/formula "Univer — Formula"
