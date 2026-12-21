# K31 规格 Revision 2 修订记录

- 修订身份：`agent-2036`，`kimi-code/k3.1-pro`
- 修订日期：2026-12-22（Asia/Shanghai）
- 输入复审：`K31-REREVIEW.md`，原结论 `CHANGES_REQUIRED`
- 修订对象：`SPEC-K31.md`、`SUMMARY-K31.md`
- 范围：**仅处理复审未闭合的 C3/C4（R1/R2）**；其余 11 项已获 `ADDRESSED` 的边界保持不变。不包含实施方案，不修改项目仓库。

## 1. R1 / C3：保存表示明确为非空记录序列

### 问题

Revision 1 将当前值保存链概括为“值集合”，未明确 `readRows` 会跳过全空行。因此新增空行会在保存后消失，整行清空实际等于移除记录，含空行的排序或位置操作无法保证往返。

### 修订位置

- `SPEC-K31.md`：§0、§2、§4.2、§7、§9–§12、§14、§18。
- `SUMMARY-K31.md`：§3.1、§5.1、§6、§7。

### 修订内容

1. `REGISTERED_VALUES_V1` 明确定义为**非空记录序列**，不是保留所有行位置的完整网格；全空行被跳过，后续记录位置压缩。
2. 新增 `EMPTY_RECORD_POSITION_UNSUPPORTED`，以下计划不得进入 `preview_ready`：
   - 新增全空记录或追加记录中任一条所有字段为空；
   - 整行清空、设值/替换/填充/粘贴后使任一受影响记录变成全空；
   - 向既有全空行写值以依赖其占位；
   - 排序范围内存在全空记录，或其他依赖空行位置的操作。
3. 常用范围值编辑继续保留，但只能作用于既有非空记录，且操作后每条记录仍至少一个字段非空；部分字段清空仅在其余字段保持非空时允许。
4. `append_rows` 仅允许注册数据表末尾追加，每条新记录至少一个字段含非空 D2 值；任一新记录全空则拒绝整个计划。
5. 排序只开放所有记录均非空的完整有界区域，保存的是非空记录顺序，不再宣称空行位置可保存。

官方 API 对照仍为 17.1.5 的 `setValue/setArray/clear/addRows/sortRange`；这些组件调用只负责浏览器行为，非空记录保存资格由项目 saveProfile 单独校验。[Worksheet API](https://developer.mescius.com/spreadjs/api/classes/GC.Spread.Sheets.Worksheet)、[Work with Cells](https://developer.mescius.com/spreadjs/docs/features/cells/work-with-cells)、[Sort Data](https://developer.mescius.com/spreadjs/docs/features/sort-data/sorting)

## 2. R2 / C4：关闭行插入/删除，收缩恢复范围

### 问题

`insert_rows/delete_rows` 的逆操作不仅是值矩阵恢复，还涉及其他单元格或 sheet 的引用调整，以及个别验证、样式、批注、行高、合并和筛选可见性。`addRows + setArray` 不能证明这些结构副作用均已恢复。

### 修订位置

- `SPEC-K31.md`：§0、§2.2、§4.2、§7、§14、§18。
- `SUMMARY-K31.md`：§3.1、§6、§7。

### 修订内容

1. `insert_rows/delete_rows` 从 `PlanOperation` 移除，请求返回 `RECOVERY_CONTRACT_UNSUPPORTED`，不得进入 `preview_ready`。
2. 删除“插入行逆删除”“删除行逆插入并回写”的恢复条款，不再以值矩阵或行号变化宣称结构恢复成功。
3. 不为保留这些操作而扩张 Workbook 快照、行属性快照或 `fromJSON` 回滚；当前直接关闭比扩大恢复面更节制。
4. 仅保留满足 R1 的非空 `append_rows`。其逆放只允许 `deleteRows` 删除本次末尾追加记录，并核对原非空记录序列；该 API 不构成通用 `delete_rows` 能力。任何关联状态无法证明时不得追加。
5. 纯矩形值操作、无空行排序和筛选沿用 Revision 1 的 plan/op 逆操作及后置核对；新增操作前后记录均须非空的前置条件。
6. 全局 `undoManager.undo()` 仍不得作为计划级撤销证明，`fromJSON` 仍不得用于 AI 回滚。[Undo and Redo](https://developer.mescius.com/spreadjs/docs/features/worksheet/undo)、[Import and Export JSON](https://developer.mescius.com/spreadjs/docs/excelimpexp/json)

## 3. 保持不变的范围

- Spread.Sheets 17.1.5 固定，官方 URL 和精确 API 映射保留。
- 常用范围值编辑、注册规则校验、确定性值填充、同表值复制、无空行排序、筛选和本地查找保留。
- 多 sheet 导航和白名单结构读取保留；公式及跨 sheet 写入仍受保存门控，跨 Excel 仍不纳入。
- 真实旧值及内容依赖派生结果仍不得离开浏览器。
- `set_validation`、sheet 新增/重命名、`delete_sheet` 仍不开放。
- 共享 Redis、TTL、planGeneration、stateRevision、confirmationId、executionFence 不变。
- 所有写入包括筛选仍需计划、预览和显式确认；文档不包含实施方案。

## 4. 静态核对与验证边界

- Node 静态核对确认：`PlanOperation` 含 `append_rows`，不含 `insert_rows/delete_rows`；恢复表不再含插入行/删除行条目。
- 设值/清空/替换、填充、复制、排序和追加的非空记录资格检查均存在；SUMMARY 同步检查无缺失。
- 40 个官方引用全部定义并全部使用，无未定义或未使用引用。
- 基线仓库 `git status --short` 为空；未修改项目仓库、未提交、未派 agent。

本记录仅说明作者对 C3/C4 的范围修订，不代表独立复审者已重新批准。未运行浏览器、SpreadJS、项目测试或真实模型。
