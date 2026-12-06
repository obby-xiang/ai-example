# AI EXPORT 交互减法设计（双卡唯一流程）

日期：2026-12-06
状态：按用户最终裁决定稿，供施工与验收共用
关联实施计划：`docs/superpowers/plans/2026-12-06-ai-export-interaction-subtraction.md`
关联验证方案：`docs/verification/AI导出交互减法验证方案-2026-12-06.md`

> 本文只写**当前明确规格**。项目未发布生产，不存在旧逻辑、旧协议、旧 run、旧数据兼容：确认废弃的实现、分支、字段与测试**直接删除**，不保留双读、迁移、隐藏兼容或"旧实现仍在也能跑"的分支。

## 0. 裁决范围

- AI 对话只保留 **EXPORT** 一条业务链，且只有**一张选择卡 + 一张筛选卡**两张卡。
- 模型只负责意图、结构化预选与结构化条件解析；**用户决策在卡上**，权威写入在**现有业务服务**里。
- 人工 EXPORT、人工 IMPORT、人工编辑器/表格/下载**不变**；AI IMPORT 能力**保持删除**。
- 本文之外的口径若与本文件冲突，以用户最新裁决为准，并先停下来问用户，不得自行取舍（见 §12）。

## 1. 不变量（任何实现都不得破坏）

1. **双卡 = 创建确认之后的业务双卡**：选择配置 GF 卡 → 用户提交 → 筛选固定 schema 卡 → 用户提交 → 真实 Job → `EXPORT`。`create_task` 自身的 **DANGER HITL 确认卡保留**，它不计入这两张业务卡、也不是"第三张业务卡"；不存在的只有"任务类型"卡与模型步骤推进卡。
2. **模型不直接写入**：模型不能代选、不能推进步骤、不能直接启动导出；权威写入只经 `TaskService.selectDefs`（选择）与宿主筛选确认执行叶里的 `ExportLaunchService`（启动）。
3. **真实 Job 之前不得出现 `EXPORT`**：任务步骤的 `EXPORT` 只能由真实作业创建驱动，所有入口（不止 AiPanel）都受此约束（§11）。
4. **至少 1 项**：选择卡提交集合非空；0 项禁止提交（不引入 `minItems`，用 required 语义实现）。
5. **一次真实作业前不重弹**：取消/拒绝/停止后**不自动重弹**同类卡；只有用户新的明确请求才开启新流程。
6. **不新增**依赖、通用状态机、第二权威源、数据库表、Redis 键；冻结 `AiJsonUtils` 与 Jackson 基线。
7. **不特判**：禁止按自然语言关键字、正则、示例值、测试场景或 `0021` 之类的具体值识别意图或拟合用例；一切走结构化工具与固定 schema。

## 2. 模型工具面（最终 13 / 删除 13）

### 2.1 保留（13）

| 组 | 工具 |
| --- | --- |
| 业务主链 | `create_task`、`navigate_to`、`generative_form` |
| 只读查询 | `list_config_defs`、`get_config_def`、`list_tasks`、`get_workspace_state`、`check_job_status`、`read_tool_result` |
| 结果下载 | `download_export_files`（前端执行；不打开在线编辑器、不启动新作业） |
| 知识库 | `kb_lookup_term`、`kb_search`、`kb_read_doc` |

### 2.2 删除（13）

| 组 | 工具 | 说明 |
| --- | --- | --- |
| 步骤推进 | `confirm_step` | 模型侧不再推进步骤；人工 `nextStep`/`goStep` 保留 |
| 代选 | `select_definitions` | 模型不再代选；选择经 GF 卡提交；人工 REST 与 `TaskService.selectDefs` 保留 |
| 直接导出 | `start_export`（模型 Tool） | 模型侧不再有该 Tool（内部业务名与宿主 CONFIRM 协议保留，见 §3.3） |
| 在线编辑器 | `open_export_file_editor` | 随 AI 表格能力一并删除 |
| 表格（9） | `read_sheet_summary`、`aggregate_sheet`、`inspect_columns`、`review_cells`、`find_rows`、`normalize_column`、`replace_values`、`update_rows`、`undo_last_sheet_edit` | 只删 AI 面；人工 SpreadGrid、编辑、标签、下载不变 |

工具删除必须同时收敛：注解注册、`AiToolNames` 常量、`ai/tools.yaml` 描述、`ToolRegistry` 披露/scope、前端执行器与 page handler、`SheetPreviewCard`（随表格删）。`UploadHandoff` / `UI_HANDOFF` / IMPORT 扩展链**不动**。

### 2.3 `create_task`

- 模型 schema **删除 `type`**；后端执行路径**固定 `EXPORT`**。
- 删除 `TaskTypeForm` 与 `purpose=TASK_TYPE`（发卡/纠正/回执全链）。
- AI 侧不存在 IMPORT 创建：模型不得创建 IMPORT 任务；人工 IMPORT 完全保留。

## 3. 权威流程（双卡唯一流程）

```
用户意图
  └─(模型) create_task(EXPORT; 可选 defCodes 预选、可选 conditions)
       └─ 宿主创建任务（确认/幂等/单轮上限不变）
            └─ 宿主发【卡 1：选择配置 GF 卡】（options=当次完整目录；defaultValue=预选子集）
                 └─(用户) 勾选 → 提交
                      └─ 宿主在 GF 结算链直接调用 TaskService.selectDefs(taskId, 实际 defCodes)
                           └─ 保存成功 → 前端只读同步任务选择（不再二次保存）
                                └─ 宿主发【卡 2：筛选固定 schema 卡】（按固定字段预填）
                                     └─(用户) 填写/确认 → 提交
                                          └─ 宿主 claimed execution 叶 → ExportLaunchService.launch
                                               └─ 真实 Job 创建 → 任务步骤转 EXPORT
```

### 3.1 卡 1 提交后的权威与同步

- **保存值 = 用户在卡上最终提交的 `defCodes`**，不是提交前的 `TaskSlots`。
- 保存成功后才允许出筛选卡；保存失败保留可编辑卡、不出筛选卡、不伪造成功。
- **前端只读同步**任务选择：只读刷新任务与镜像，**不产生 `host-def-select` 事件、不调用 `/tasks/select-defs` REST**——该写只由后端 GF 结算完成，前端一次都不发起。
- 保存已成功但前端同步失败：**不得**包装成"保存失败"，也不得重复写库；如实提示并按任务权威态重试刷新。
- 任务切换时旧响应不得应用到新任务。

### 3.2 卡 2 的提交与执行

- 卡 2 是**固定 schema**（筛选字段来自后端固定定义），不是通用生成式表单。
- 提交即用户批准；宿主按既有顺序执行：`confirmed draft → reportHash → target → 资源锁 → 取消复核 → claim → launch → 结算`。
- 批准后才允许真实 Job；`EXPORT` 在 Job 创建之后写入。
- 拒绝/取消/PENDING **不创建 Job**、不进入 `EXPORT`。
- **TIMEOUT 属结局未知**：必须先做权威对账（台账/认领/作业），确认未创建作业后才按"未执行"收口；对账前不得伪称"未执行"，也不得把它等同于"一定没有创建作业"。

### 3.3 `start_export` 内部协议（模型不可见）

删除模型 Tool 注册后，**保留**以下宿主内部能力（属于协议名，不是模型入口）：

- `start_export` 业务名与宿主 `CONFIRM` 通道协议；
- 宿主 **claimed execution 叶**直接调用 `ExportLaunchService.launch`（不新建执行链、不挪进批准接口）；
- 保留 `reportHash` 校验、资源锁、`claim` 幂等、`createdJobId` 回报、`respectCancel=false`（**作业启动后的非 READ 结算不被取消丢弃**）、`export.syncJob` 事件（页面作业跟踪）。

人工能力保留：`select_definitions` 的人工 REST 入口与 `TaskService.selectDefs`；`confirm_step` 的人工 `nextStep`/`goStep`。二者**只删模型 Tool 与模型可调用面**。

## 4. 选择卡（卡 1）口径

### 4.1 默认值

| 情形 | 预选 |
| --- | --- |
| 识别到用户指定配置 | 预选指定集合 |
| 未指定 | **默认全选** |
| 存在草稿 | 按草稿 |
| 无草稿 | 全选 |
| 页面已有选择 / 新增 / 删除（含未提交） | 以**当前卡或页面最新勾选（含未提交）**计算 `REPLACE`/`ADD`/`REMOVE` 后的最终预选 |

- 计算基准是"最新勾选"，不是提交前的持久化快照；同一 `toolCallId` 已有未提交编辑时，新卡的默认值**不得覆盖**这些未提交编辑。
- 语义：`REPLACE` 以本次集合替换；`ADD` 与当前集合合并去重；`REMOVE` 从当前集合移除。

### 4.2 提交校验

- 至少 1 项；**0 项禁止提交**（不引入 `minItems`）。
- 卡内清空到 0 项时**不得**回弹默认全选、不得发写请求；默认全选只发生在"开卡时无草稿且未指定"的预选阶段。
- `defCodes` 必须非空、去重、且全部属于当次 `options`。
- 提交结果包含 `defCodes` 与全量 `definitionDisplaySnapshot`（见 §6.3）。

### 4.3 取消 / 拒绝 / 停止

- 取消（GF dismiss）、拒绝、停止（run cancel）后**不自动重弹**同类卡。
- 只有用户**新的明确请求**才开启新的选择→筛选流程。
- 取消/拒绝/停止的卡片状态与文案必须区分（已取消 ≠ 已拒绝 ≠ 已超时），不得混写。

## 5. 筛选卡（卡 2）口径

### 5.1 默认值

| 情形 | 预填 |
| --- | --- |
| 识别到条件 | 按**固定字段**预填 |
| 未识别条件 | 空（"请选择/未填"） |
| 任务草稿存在的问题 | **不从任务草稿继承** |

### 5.2 创建条件：只解析不校验

创建阶段的模型条件只做**结构化解析**，不做业务校验，也不产生澄清错误：

- 条件项**未指定字段** ⇒ 归入**公共计税单元**字段（公共条件）。
- 指定了配置（`defCode`）⇒ 按该配置的**固定字段**匹配。
- 字段**不匹配**（不属于该配置固定字段）⇒ **丢弃**该条件项。
- 解析失败（形状/类型不可用）⇒ 按**无条件**处理。
- 以上任一情形：**不报错、不阻断**创建，也不生成 `CREATE_ENTRY_CLARIFICATION_REQUIRED` 之类的纠正错误通道。

### 5.3 摘要

- 条件明确 ⇒ 展示**编码+名称**（配置）/ **条件**语义摘要。
- 不明确 ⇒ **暂未确定**。
- 不得出现"暂未确定"与真实条件并存的自相矛盾（条件存在时必须可读）。

### 5.4 状态

待决 → 批准 → 执行中 → 完成；刷新后由历史/任务权威态恢复；无镜像时也必须能恢复（不得依赖本地镜像兜底）。已提交值在只读卡上保持可读。

## 6. GF 契约（最终）

### 6.1 schema

- `purpose` **只允许** `SELECT_DEFINITIONS`（`GENERAL_CLARIFY`、`TASK_TYPE` 删除）。
- `fields` **恰好 1 个**：`key=defCodes`、`type=multi_select`、`required=true`。
- `options` = **当次完整目录**（不是子集、不是过滤后的可见集）。
- `defaultValue` = `options` 的**非重复子集**（可空 = 无预选）。

### 6.2 校验语义

- `required` 的**空数组即缺失**（不新增 `minItems`）。
- 选择结果：`defCodes` **非空、去重、⊆ `options`**。
- 越权选项（不在 `options` 内）、错字段、空数组一律拒绝。

### 6.3 结果与快照

- 提交结果 = `defCodes`（实际选中）+ `definitionDisplaySnapshot`（**全量**展示行，含未选行）。
- **普通结果仍受 8KB 限额**；**快照按行数、字段上限与 JSON 开销独立校验**（两者各判各的，不能互相借用限额）。
- 快照**沿用现有存储**：不新增表、不新增 Redis 键。
- 冻结快照后定义发生变化，**不得改写快照**（历史可回放）。

### 6.4 删除清单（GF 通用能力与附件全链）

`GENERAL_CLARIFY`；GF `text` 家族；`number`；`boolean`；`date`；`attachment` 全链（Controller/Store/Redis Store/回收/清理）；三联动（`visibleWhen/requiredWhen/disabledWhen`）；`defaultFrom`；GF `optionsFrom`；`scenario`；`minItems`/`maxItems`；`flat`/`showHeader`；`unsupportedType`；`checkFormValues`；仅测试用的 helpers。

### 6.5 保留清单（共享渲染与后端筛选源）

- 共享 `FormRenderer` 保留：`text`、`enum`（含筛选 `radio` 变体）、`multi_select`、`tax-units` `optionLoader`、`sections`、`defaultValue`、`required`，以及选择表格、草稿、队列、取消、只读快照能力。
- 后端筛选 **option-source registry / source 保留**（筛选卡的固定字段选项来源不走 GF 的 `optionsFrom`）。

## 7. 目录与大小上限

- 选择卡 `options` 必须是**当次完整目录**；**取消旧的"目录 >50 静默不发卡"行为**——完整目录超过 50 项时**仍下发选择卡**（`options` 上限随之调整），不得因旧 50 项上限静默消失。
- 普通结果 8KB 上限保持；快照独立校验（见 §6.3）。
- **完整性由宿主构造保证**：选择卡 `options` 取当次完整目录；GF Rules 只校验形状、成员属于给定目录与大小，不承担目录完整性或 UI 呈现判断（后者分别由宿主发卡测试与前端只读快照测试锁定）。
- 任何"静默不发卡/静默截断"都属回归；发不出卡时必须给出可解释的失败，而不是无声消失。

## 8. 交互语义（取消 / 拒绝 / 停止）

| 行为 | 结果 |
| --- | --- |
| 选择卡取消 | 不保存、不出筛选卡、不自动重弹 |
| 筛选卡取消（确认门 reject） | 无 Job、任务仍 `SELECT_DEFS`、不自动重弹 |
| 停止（run cancel） | 无 Job、`RUN_CANCELLED`、不自动重弹 |
| 超时（TIMEOUT） | **结局未知**：先权威对账（台账/认领/作业）；确认未创建作业才按"未执行"收口，不得伪称未执行 |
| 真实失败（执行失败/上游错误） | 如实展示失败，不伪装成功；可重试由用户新请求驱动 |

- 卡片状态必须与真实结局一致：已取消、已拒绝、已超时、执行失败互不混写；用户文案与历史 `code` 一致；TIMEOUT 在完成对账前不得显示为确定结论。

## 9. 入口收敛：真实作业前不得 `EXPORT`

必须逐一收敛（不止 `AiPanel`）：AI 面板与 store、导出向导与筛选弹窗、任务 REST 与 `TaskService`/`JobService`、AI 上下文刷新、页面恢复/镜像、任何"预置步骤"或"提前绑定"代码。

判据：`EXPORT` 只能出现在真实作业创建之后的权威写入；任何入口在无 Job 时把步骤写成 `EXPORT` 都是缺陷。

## 10. 数据与一致性

- 选择权威在 `task_items`（`TaskService.selectDefs`）；筛选与启动的权威是**作业级冻结输入**（不在任务条目里复制一份）。
- 不新增第二权威源；不把历史/镜像当成权威。
- 前端镜像只是显示加速：删除镜像后刷新必须能由历史与任务权威态恢复。

## 11. 合规与文档规则

- 本文与实施计划冲突时，**停止施工、向用户确认**，不得自行选择。
- K3 只给建议，不改写用户裁决；DeepSeek 的分析/施工结论必须由独立 K3 复核。
- 不新增依赖、不引入通用状态机、不新增存储；不改 `AiJsonUtils`/Jackson 基线。
- 后端只用 IDEA Reformat；前端不跑 IDEA 格式化；中文提交、显式文件清单、不得绕过 pre-commit。
- 每批必须：逐单方法 RED→GREEN、后端 `test-compile`、前端生产构建、K3 静态审查、提交后真实模型+真实 Chromium 定向回归；未覆盖项记 NOT_RUN。

## 12. 定稿说明（无未确认项）

1. **目录 >50**：旧的"目录 >50 静默不发卡"行为**取消**——超过 50 项时仍下发选择卡、`options` 仍为当次完整目录；不得截断、不得静默不发卡（对应验证方案 R-11 / B4-6）。
2. **GF `options` 上限**：不再以 50 为硬上限；按"当次完整目录"校验，具体上限以目录实际规模为准，不截断目录。
3. 选择增量 `REPLACE`/`ADD`/`REMOVE` 由既有调用方语义决定，本文只规定"以最新勾选（含未提交）为基准、不覆盖未提交编辑"。
4. 条件摘要的"编码+名称"沿用现有配置摘要渲染口径，不新增第二套文案来源。
5. 本文件与实施计划在上述各口径上一致；如后续出现新冲突，按 §11 停批向用户确认，不得自行取舍。
