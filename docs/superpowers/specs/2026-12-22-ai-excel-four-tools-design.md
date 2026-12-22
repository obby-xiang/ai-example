# AI Excel 四工具设计

> 用户已于 2026-12-22 明确批准本设计并指示开始实施。本文只定义首批四个工具，不扩展到其他 Excel 编辑能力。

## 目标与边界

- 工具为 `excel_navigate`、`excel_history`、`excel_find`、`excel_replace`，共四个，且仅在 `excel-editor` 在线编辑页面披露和允许执行；其他页面不披露，直接调用也必须拒绝，页面卸载后执行器失效。
- AI 只生成结构化调用；实际 Workbook、Worksheet、查找、替换、撤销、恢复和版本校验均在浏览器中的 Spread.Sheets 17.1.5 实例执行。
- 不向模型传入 `expectedContentVersion`。浏览器在执行时自行绑定当前实例、加载代次和内容版本；执行后可返回新版本。
- 真实旧值、匹配文本、匹配坐标、匹配数量、查找是否为空及替换前后内容只在本地显示，不进入模型参数、工具结果或日志。
- Workbook 切换仅是视图导航，不形成跨 Workbook 读写、复制、合并、公式或事务；每个 Workbook 保持独立 AI 上下文。
- 替换、撤销、恢复按写入计划预览并确认；导航、查找不需要写入确认。版本变化时返回 `stale`，不得强行执行。

## 通用类型

`Range` 使用 0 基坐标：

```json
{"row":0,"col":0,"rowCount":100,"colCount":8}
```

`rowCount/colCount` 是区域行数和列数。`sheetName + sheetIndex` 同时使用时共同定位目标，避免重命名或重排后误投。

## 1. excel_navigate

入参：

- `workbookId: string`：必填，目标 Workbook ID；切换时重新校验权限和实例。
- `sheetName?: string`、`sheetIndex?: number`：可选目标 sheet；省略时进入当前活动 sheet。
- `range?: Range`：可选，切换后定位选区。

出参：

- `status: succeeded | rejected`。
- `workbookId`、`workbookInstanceId`、`loadGeneration`。
- `activeSheet: {sheetName, sheetIndex}`。

导航不进入数据撤销栈。

## 2. excel_history

入参：

- `action: "UNDO" | "REDO"`：撤销或恢复。
- `steps?: number`：正整数，默认 `1`。每一步对应一个已确认的 AI 编辑计划，计划内多个单元格修改不拆成多步。

出参：

- `status: undone | redone | stale | rejected`。
- `appliedSteps`：实际完成步数。
- `contentVersion`：操作后的内容版本。
- `canUndo/canRedo`：是否还有可撤销/可恢复的 AI 计划。

UNDO 按时间倒序，REDO 按顺序。可用步数不足或目标计划后发生其他编辑时不得强行部分执行。不得把全局 `undoManager.undo()/redo()` 当作 plan 级恢复证明；每个计划必须有本地前置/后置状态、逆操作和后置核对。

## 3. excel_find

入参：

- `workbookId: string`：目标 Workbook ID。
- `sheetName + sheetIndex`：可选，限定 sheet；省略则在整个 Workbook 查找。
- `range?: Range`：可选，限定查找区域。
- `searchString: string`：必填非空查找内容。
- `matchCase?: boolean`：默认 `false`。
- `wholeCell?: boolean`：默认 `false`。
- `useWildcard?: boolean`：默认 `false`；不开放正则。
- `searchTarget?: "VALUE" | "TEXT" | "FORMULA"`：默认 `VALUE`。
- `searchOrder?: "ROW" | "COLUMN"`：默认 `ROW`。

出参：

- `status: completed | rejected | stale`。
- `localQueryId`：随机、无内容语义的本地查询快照 ID。

匹配内容、坐标、总数、分页及 0 匹配只向本地用户展示；不得通过出参向 AI 返回逐查询布尔答案。

## 4. excel_replace

入参：

- 查找条件与 `excel_find` 完全相同，由浏览器内部完成查找并生成本地快照，不要求模型先调用 find 或传匹配坐标/localQueryId。
- `replacement: string`：必填替换文本，允许空字符串，用于删除匹配内容。

出参：

- `status: succeeded | stale | rejected | partially_applied`。
- `planId`：本次替换计划 ID。
- `contentVersion`：替换后的内容版本。

仅允许当前保存档案支持的值替换；不得把任何受影响记录改成全空。替换数量、坐标和替换前后文本只用于本地预览和结果展示。

## 项目内部实现裁决

- 当前一个 Workbook 由 `taskId + activeDefCode` 定位，`workbookId` 规范化为 `<taskId>:<defCode>`。页面上下文只向模型提供 D0 的当前 workbookId 及任务条目对应的 workbookId/defCode/name 列表。
- `excel_navigate` 切换 Workbook 时复用现有 `switchTo(defCode)`，只改变当前活动视图；后续 find/replace/history 必须绑定新的活动 Workbook，不得在后台读取或修改未挂载 Workbook。
- `excel_find` 可在同一 Workbook 内读取多个 sheet；`excel_replace` 仅允许当前活动的注册数据 sheet，不接受其他 sheet 写入。
- 替换与历史操作复用现有前端工具挂起机制，在 Excel 页面本地展示预览并等待用户确认，不新增后端确认帧或第二套确认协议。planId 使用随机无内容语义 ID。
- 首批历史记录来自 `excel_replace`。每个已确认计划保存本地 before/after、目标 sheet 和版本，undo 逆序、redo 正序；Workbook 切换或实例销毁时清除本地敏感快照并禁用旧恢复资格。
- 工具结果沿用现有 `frontend_tool_result` 通道，只含本设计允许的状态、planId、版本与上下文，不新增 SSE 帧类型。

## K3 方案审查补充契约

- D0 上下文固定为 `extra.workbookId` 与 `extra.workbooks: Array<{workbookId,defCode,name}>`，前后端白名单同步；`workbookInstanceId` 是每次挂载的 Workbook 随机 ID，不复用 worksheet 级 ID。
- navigate 属于页面代次，Workbook 切换后必须等待新 grid `whenLoaded()` 并完成 sheet/Range 定位，再返回新上下文；旧执行器与异步续体全部失效。
- 查询、预览与恢复快照按 Workbook 实例、loadGeneration、contentVersion、目标 sheet 和 Range 失效；取消、超时、停止、切换、卸载、销毁及 lifetime abandoned 均清理且禁止迟到写入。
- replace 写入前再次核对实例、版本、活动 sheet、Range、非空记录和 lifetime；读取 writeCells 真实 applied/error，部分落笔返回 partially_applied。
- LocalEditPlan 保存 before/after 值矩阵及 beforeContentVersion/afterContentVersion。UNDO 当前值匹配 after 才恢复 before；REDO 当前值匹配 before 才恢复 after，分别做后置核对。
- 多步 history 先整组预检并只做一次本地确认，随后在同一同步执行段完成；appliedSteps 只统计逆操作和后置核对均成功的计划，部分完成不得返回 undone/redone。
- 四工具结果按工具名/status 做完整 JSON 白名单校验，禁止任何未知字段或 D3/D4 嵌套内容。

## 确认交互纠偏（CONFIRM-CARD）

`excel_replace` 与 `excel_history` 为 DANGER+FRONTEND：进入 AI 对话内现有确认卡（拒绝/批准），批准后由后端原子交接为 FRONTEND+PENDING 并清旧 `ai:req`，再由既有 `frontend_tool_request` / `frontend_tool_result` 执行；不再使用本地模态预览确认。卡面仅含 D0/D2：Workbook、声明式 sheet/Range、searchString/replacement/searchTarget/searchOrder/matchCase/wholeCell/useWildcard 或 action/steps；匹配数、坐标、before/after、旧值与版本不进入卡面或后端预检。
