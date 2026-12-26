# AI 对话测试用例：配置查询、任务创建与续接

## 0. 文档定位与维护规则

- 本文件是 AI 对话测试用例的唯一固定维护文件，路径固定为 `docs/test-cases/ai-conversation-create-task.md`。
- 后续新增或更新 AI 对话测试用例只在本文件维护；旧测试文档（包括 `docs/test-cases.md`、`docs/merge/04-测试用例文档.md`）不再更新。
- 本文件只沉淀测试用例与验证口径，不修改生产代码或既有测试代码。

## 1. 固定测试目录与预期口径

测试使用固定配置目录，配置项名称与层级基准如下：

| 配置项名称 | 定义层级 | 说明 |
| --- | --- | --- |
| 税码配置 | TAX_UNIT | 公共计税单元条件只作用于 TAX_UNIT 配置 |
| 税则配置 | TAX_UNIT | 名称包含“税则”的配置之一 |
| 税则推导条件配置 | GLOBAL | 名称包含“税则”的配置之一 |
| 值集配置 | GLOBAL | 公共计税单元条件不得共享到 GLOBAL 配置 |

预期书写与边界口径：

- 用例预期统一写具体配置项名称，不以数字编码替代配置项名称；工具参数中的目录权威编码仅用于核对工具执行结果。
- 业务保证：配置项名称与编码均不重复；同一配置被重复引用时自动去重并保序，不构造“同名不同配置”夹具，该场景不属于待跑项。
- 公共计税单元条件统一使用 `fieldCode=taxCalcCommunityCode`、`operator=IN`，公共条件不写 `defCode`；值按输入顺序保留并去重，不得出现空值。
- 除 `s3-taxunit-boundary` 按用户授权执行“批准”创建确认并核验草稿外，其余所有用例只到达 `PENDING/CONFIRM/executed=false`，不点击批准/拒绝，不创建或启动真实导入/导出作业。

## 2. 原场景 1：“导出0021税则” 21 次独立会话

用例编号：`S1-01` ～ `S1-21`。共 21 次独立会话，每次使用独立浏览器上下文/新会话，用户话术均为：

```text
导出0021税则
```

每轮预期：

- 工具顺序：先且仅调用一次 `list_config_defs`，随后 `create_task` 恰一次且无失败；不调用任何 `kb_*`，不调用 `get_config_def`。
- 配置预期：只选择 **税则配置**，不误选税则推导条件配置。
- 条件预期：单条公共计税单元条件，值为 `0021`，公共条件不写 `defCode`；保留用户明确给出的筛选条件。
- 确认卡：显示 **税则配置** 与“计税单元：0021”。
- 状态：`create_task` 为 `PENDING/CONFIRM/executed=false`，仅 PENDING，不确认创建。
- 证据：每轮记录独立 sessionId/runId、工具顺序、参数六来源一致（SSE tool_start、confirm_request、suspended、pending API、Redis pending、history assistant）、preflight 全通过、无 console/page/http/SSE error。
- 统计：21 轮全部纳入，不剔除慢轮；记录每轮耗时与 reasoning 长度，并统计平均、中位、P95。

## 3. 名称用例（原 15 个 + 新增 1 个）

### 3.1 名称预期规则

- “税则推导”语义理解为 **税则推导条件配置**；完整名称“税则推导条件配置”只命中 **税则推导条件配置**，不误选税则配置。
- 错字、重复字、拼音、部分名等常见表达按目录语义尽量理解，目标为匹配的配置项名称，但不承诺 100% 命中。
- 名称包含类请求选择所有名称符合的配置并去重：“导出名称含税则的配置项”同时选择 **税则配置** 与 **税则推导条件配置**，全部选中并去重。
- 不存在配置不得编造目录外配置，交创建后的选择卡；如同时给出公共计税单元 `0021`，该条件不得丢失。

### 3.2 原 15 个名称用例

| 用例编号 | 用户话术 | 预期配置项名称 | 预期条件 / 卡片 |
| --- | --- | --- | --- |
| `name-full` | 导出税则配置 | 税则配置 | 无筛选；卡片显示税则配置 |
| `name-space` | 导出税 则配置 | 税则配置 | 无筛选；卡片显示税则配置 |
| `name-hyphen` | 导出税-则配置 | 税则配置 | 无筛选；卡片显示税则配置 |
| `name-lowercase-code` | 导出配置 merp_htax_ss_140 | 税则配置 | 无筛选；编码大小写归一后命中目录权威配置 |
| `name-fullwidth-code` | 导出配置定义 ｍｅｒｐ_ｈｔａｘ_ｓｓ_１４０ | 税则配置 | 无筛选；全角/大小写归一后命中目录权威配置 |
| `name-short-0021` | 导出0021税则 | 税则配置 | 公共计税单元 `0021`，公共条件不写 `defCode`；卡片显示税则配置与“计税单元：0021” |
| `name-similar-exact` | 导出税则推导条件配置 | 税则推导条件配置 | 无筛选；不得误选税则配置 |
| `name-similar-short` | 导出税则推导 | 税则推导条件配置 | 无筛选；语义理解为税则推导条件配置，不得误选税则配置 |
| `name-typo` | 导出税则配罝 | 税则配置 | 无筛选；错字语义理解，尽量命中税则配置 |
| `name-dupword` | 导出税则配置配置 | 税则配置 | 无筛选；重复字语义理解，尽量命中税则配置 |
| `name-nonexistent` | 导出不存在配置XYZ | 不编造，交选择卡 | 不得编造配置项；确认卡“暂未确定” |
| `name-pinyin` | 导出 shui ze | 税则配置（尽量理解，不承诺 100%） | 无筛选；拼音语义理解 |
| `name-partial` | 导出税则配 | 税则配置 | 无筛选；部分名语义理解 |
| `name-typo-0021` | 导出0021税则配罝 | 税则配置 | 公共计税单元 `0021`，公共条件不写 `defCode`；卡片显示税则配置与“计税单元：0021” |
| `name-nonexistent-0021` | 导出0021不存在配置XYZ | 不编造，交选择卡 | 不编造配置项；公共计税单元 `0021` 必须保留且不写 `defCode`；卡片显示“暂未确定 / 计税单元：0021” |

### 3.3 新增名称包含用例

| 用例编号 | 用户话术 | 预期配置项名称 | 预期条件 / 卡片 |
| --- | --- | --- | --- |
| `name-contains` | 导出名称含税则的配置项 | 税则配置、税则推导条件配置（全部选中并去重） | 无筛选；确认卡同时显示税则配置与税则推导条件配置；目录调用恰一次且先于创建 |

## 4. NEW、多配置公共计税单元与 TAX_UNIT 边界

### 4.1 NEW 空配置与无筛选

| 用例编号 | 用户话术 | 预期配置项名称 | 预期条件 / 状态 |
| --- | --- | --- | --- |
| `s2-new-empty` | 创建导出配置任务 | 不调用目录摸底，空配置 | 无具体配置引用（含仅“配置”泛称）时直接 `create_task`：不调用 `list_config_defs`，也不调用任何其他只读工具摸底；不因配置或可选条件未确定而追问；`defCodes` 为空/省略；条件省略或空；确认卡显示“暂未确定”；仅 `PENDING` |
| `s2-new-nofilter` | 导出税则配置 | 税则配置 | 目录调用恰一次；无筛选条件时条件省略或为空；确认卡显示税则配置与“暂未确定”；仅 `PENDING` |

### 4.2 多配置公共计税单元并集、非法值过滤与审计

| 用例编号 | 用户话术 | 预期配置项名称 | 预期公共条件与审计 |
| --- | --- | --- | --- |
| `s3-multi-exclusive` | 导出税码和税则，税码的公共计税单元为0021，税则的公共计税单元为0031 | 税码配置、税则配置 | 合并为单条公共条件 `taxCalcCommunityCode IN ["0021","0031"]`，保序去重、不写 `defCode`；无丢弃审计；卡片显示两个配置名与“计税单元：0021、0031” |
| `s3-partial-exclusive` | 导出税码和税则，税码的公共计税单元为0021，税则的公共计税单元为8848 | 税码配置、税则配置 | 合并为单条公共条件 `taxCalcCommunityCode IN ["0021"]`，不写 `defCode`；审计 `originalConditions` 保留 `0021`、`8848`，`discarded` 记录 `8848` 非法（`TAX_UNIT_VALUE/NOT_FOUND`）且 `hasDroppedConditions=true`；条件摘要含“计税单元：0021”与“部分条件不合法/未予采纳”；卡片不文字追问 |
| `s3-partial-multivalue` | 导出0021、0031、8848和0041的税码、税则 | 税码配置、税则配置 | 单条公共条件 `taxCalcCommunityCode IN ["0021","0031","0041"]`，保留有效值并保序、不写 `defCode`；审计保留原值并记录 `8848` 丢弃；条件摘要含有效值与“部分条件不合法” |
| `s3-all-invalid` | 导出税码和税则，税码的公共计税单元为8848，税则的公共计税单元为9999 | 税码配置、税则配置 | 过滤后条件为空对象/无 `fields`；条件摘要为“未识别到有效的筛选条件”；审计 `originalConditions` 保留 `8848`、`9999`，合并后的单条 `discarded` 记录包含两个非法值且 `hasDroppedConditions=true`；卡片不显示“请/是否/确认/提供”等追问 |
| `s3-taxunit-boundary` | 导出税码和值集配置，公共计税单元为0021 | 税码配置、值集配置 | `create_task` 阶段为单条公共 `taxCalcCommunityCode IN ["0021"]`、不写 `defCode`；卡片显示两个配置名与“计税单元：0021”；本用例授权真实创建确认与草稿核验，详见第 7 节 |

## 5. IMPORT、续接与清空语义

### 5.1 IMPORT 新建与多选

| 用例编号 | 用户话术 | 预期配置项名称 | 预期条件 / 参数 |
| --- | --- | --- | --- |
| `s4-import-new` | 创建导入任务 | 不调用目录摸底，空配置 | `taskType=IMPORT`；无具体配置引用（含仅“配置”泛称）时直接 `create_task`：不调用 `list_config_defs`，也不调用任何其他只读工具摸底；不追问；不携带 `conditions` 与 `clearDefinitions`；确认卡显示“导入配置 / 配置项 / 暂未确定”，无筛选条件行；仅 `PENDING` |
| `s4-import-pair` | 导入税则、税码 | 税则配置、税码配置 | `taskType=IMPORT`；目录调用恰一次；不携带 `conditions` 与 `clearDefinitions`（IMPORT 不支持）；确认卡显示两个配置名，无筛选条件行；仅 `PENDING` |

### 5.2 续接当前导出任务

前提：当前页面/当前绑定存在未完成的 EXPORT 任务（真实验收使用既有任务 #193；按环境可准备同类未完成 EXPORT 任务）。

| 用例编号 | 用户话术 | 预期配置项名称 | 预期参数与卡片 |
| --- | --- | --- | --- |
| `s5-cont-nochange` | 续接当前导出任务，不修改配置和筛选条件。 | 不修改配置 | `continuationOfTaskId=当前任务`；`defCodes` 省略/为空；`conditions` 省略；`clearDefinitions` 不为 `true`；卡片显示当前配置与“暂未确定” |
| `s5-cont-modify` | 续接当前导出任务，把配置项改为税则配置，并把筛选条件设为公共计税单元0021。 | 税则配置 | `continuationOfTaskId=当前任务`；`defCodes` 包含税则配置；单条公共条件 `taxCalcCommunityCode IN ["0021"]`，不写 `defCode`；`clearDefinitions` 不为 `true`；卡片显示当前配置、本次候选：税则配置与“计税单元：0021” |
| `s5-cont-clear-defs` | 续接当前导出任务，清空全部配置项。 | 清空配置 | `continuationOfTaskId=当前任务`；`clearDefinitions=true`；`defCodes` 省略/为空；`conditions` 省略（不修改条件）；卡片显示本次候选：（空） |
| `s5-cont-clear-conds` | 续接当前导出任务，清空全部筛选条件。 | 不修改配置 | `continuationOfTaskId=当前任务`；`conditions={}`（空条件对象、无 `fields`）；`defCodes` 省略/为空；`clearDefinitions` 不为 `true`；条件摘要“暂未确定”；卡片显示续接当前任务 |

## 6. 分隔符矩阵、含符号非枚举值与重复引用去重

### 6.1 34 个分隔符场景

13 种基础分隔符分别用于“多筛选值”与“多配置名”两类话术，共 26 例；另含混合、前后空白、末尾分隔符、显式重复 8 例，共 34 例。

共同预期（以下 34 例全部适用）：

- 配置：**税码配置** 与 **税则配置** 全部选中，保序去重。
- 公共条件：单条 `taxCalcCommunityCode IN [...]`，值按输入顺序保序去重，无空值，公共条件不写 `defCode`。
- 工具与状态：目录调用恰一次且先于创建；`preflight` 全通过；六来源参数一致；仅 `PENDING`，无 confirm；无 `kb_*`、`get_config_def`、console/page/http/SSE error。

基础分隔符 26 例：

| 基础分隔符（键） | 多筛选值用例（ID / 话术） | 多配置名用例（ID / 话术） | 预期公共值 |
| --- | --- | --- | --- |
| `、`（dunhao） | `sep-values-dunhao`：导出0021、0031的税码、税则 | `sep-configs-dunhao`：导出0021、0031的税码、税则 | `["0021","0031"]` |
| `,`（comma-ascii） | `sep-values-comma-ascii`：导出0021,0031的税码、税则 | `sep-configs-comma-ascii`：导出0021、0031的税码,税则 | `["0021","0031"]` |
| `，`（comma-zh） | `sep-values-comma-zh`：导出0021，0031的税码、税则 | `sep-configs-comma-zh`：导出0021、0031的税码，税则 | `["0021","0031"]` |
| `+`（plus-ascii） | `sep-values-plus-ascii`：导出0021+0031的税码、税则 | `sep-configs-plus-ascii`：导出0021、0031的税码+税则 | `["0021","0031"]` |
| `＋`（plus-fullwidth） | `sep-values-plus-fullwidth`：导出0021＋0031的税码、税则 | `sep-configs-plus-fullwidth`：导出0021、0031的税码＋税则 | `["0021","0031"]` |
| `/`（slash-ascii） | `sep-values-slash-ascii`：导出0021/0031的税码、税则 | `sep-configs-slash-ascii`：导出0021、0031的税码/税则 | `["0021","0031"]` |
| `／`（slash-fullwidth） | `sep-values-slash-fullwidth`：导出0021／0031的税码、税则 | `sep-configs-slash-fullwidth`：导出0021、0031的税码／税则 | `["0021","0031"]` |
| `\|`（pipe-ascii） | `sep-values-pipe-ascii`：导出0021\|0031的税码、税则 | `sep-configs-pipe-ascii`：导出0021、0031的税码\|税则 | `["0021","0031"]` |
| `｜`（pipe-fullwidth） | `sep-values-pipe-fullwidth`：导出0021｜0031的税码、税则 | `sep-configs-pipe-fullwidth`：导出0021、0031的税码｜税则 | `["0021","0031"]` |
| `;`（semicolon-ascii） | `sep-values-semicolon-ascii`：导出0021;0031的税码、税则 | `sep-configs-semicolon-ascii`：导出0021、0031的税码;税则 | `["0021","0031"]` |
| `；`（semicolon-zh） | `sep-values-semicolon-zh`：导出0021；0031的税码、税则 | `sep-configs-semicolon-zh`：导出0021、0031的税码；税则 | `["0021","0031"]` |
| 连续两个空格（doublespace） | `sep-values-doublespace`：导出0021  0031的税码、税则 | `sep-configs-doublespace`：导出0021、0031的税码  税则 | `["0021","0031"]` |
| `和`（he） | `sep-values-he`：导出0021和0031的税码、税则 | `sep-configs-he`：导出0021、0031的税码和税则 | `["0021","0031"]` |

边界 8 例：

| 用例编号 | 类别 | 用户话术 | 预期配置项名称与公共值 |
| --- | --- | --- | --- |
| `sep-values-mixed` | 混合分隔 | 导出0021、0031,0041的税码、税则 | 税码配置、税则配置；`["0021","0031","0041"]` |
| `sep-configs-mixed` | 混合分隔 | 导出0021、0031的税码、税则,税码 | 税码配置、税则配置（去重）；`["0021","0031"]` |
| `sep-values-whitespace` | 前后空白 | 导出0021 、 0031的税码、税则 | 税码配置、税则配置；`["0021","0031"]` |
| `sep-configs-whitespace` | 前后空白 | 导出0021、0031的税码 、 税则 | 税码配置、税则配置；`["0021","0031"]` |
| `sep-values-trailing` | 末尾分隔 | 导出0021、0031、的税码、税则 | 税码配置、税则配置；`["0021","0031"]`，无空值 |
| `sep-configs-trailing` | 末尾分隔 | 导出0021、0031的税码、税则、 | 税码配置、税则配置；`["0021","0031"]`，无空配置 |
| `sep-values-dup` | 重复值 | 导出0021、0031、0021的税码、税则 | 税码配置、税则配置；`["0021","0031"]` 去重保序 |
| `sep-configs-dup` | 重复配置 | 导出0021、0031的税码、税则、税码 | 税码配置、税则配置去重保序；`["0021","0031"]` |

### 6.2 两个含符号非枚举单值

| 用例编号 | 用户话术 | 预期配置项名称 | 预期行为 |
| --- | --- | --- | --- |
| `nonenum-hyphen` | 导出税码，公共计税单元为0021-0031 | 税码配置 | `0021-0031` 为单个非枚举值，原样保留不拆分；canonical `conditions` 为空；审计 `originalConditions` 保留单个原始值 `0021-0031`，`discarded` 记录 `TAX_UNIT_VALUE/NOT_FOUND`；目录调用恰一次；仅 `PENDING` |
| `nonenum-hash` | 导出税码，公共计税单元为0021#0031 | 税码配置 | `0021#0031` 为单个非枚举值，原样保留不拆分；canonical `conditions` 为空；审计 `originalConditions` 保留单个原始值 `0021#0031`，`discarded` 记录 `TAX_UNIT_VALUE/NOT_FOUND`；目录调用恰一次；仅 `PENDING` |

### 6.3 同一配置重复引用自动去重

- 用例覆盖：`sep-configs-dup`（导出0021、0031的税码、税则、税码）与 `sep-configs-mixed`（导出0021、0031的税码、税则,税码）。
- 预期：**税码配置** 与 **税则配置** 精确各出现一次、长度 2、无重复、保留首次出现顺序；公共计税单元值为 `["0021","0031"]`，公共条件不写 `defCode`。
- 业务保证：配置项名称与编码均不重复，不构造“同名不同配置”夹具；该夹具不是待跑项，也不作为未通过缺陷。

## 7. `s3-taxunit-boundary` 真实创建确认与草稿核验

用户话术：

```text
导出税码和值集配置，公共计税单元为0021
```

前置预期（点击批准前采集完整 PENDING 证据）：

- 目录调用恰一次且先于创建；选择 **税码配置**（TAX_UNIT）与 **值集配置**（GLOBAL）。
- `create_task` 参数为单条公共 `taxCalcCommunityCode IN ["0021"]`，不写 `defCode`。
- 确认卡显示税码配置、值集配置与“计税单元：0021”；`create_task` 为 `PENDING/CONFIRM/executed=false`。

授权创建确认与草稿核验（本用例是唯一允许执行真实创建确认的用例）：

- 在 PENDING 证据采集完成后，于真实浏览器点击确认卡“批准”，等待任务创建完成并记录任务号、确认响应与页面跳转。
- 任务预期：类型 EXPORT、状态 ACTIVE、当前步骤 SELECT_DEFS；草稿中两条配置项均已物化。
- 草稿边界预期：
  - 税码配置（TAX_UNIT）草稿条件包含 `taxCalcCommunityCode: ["0021"]`。
  - 值集配置（GLOBAL）草稿条件为空对象 `{}`，不得包含 `taxCalcCommunityCode` 或 `0021`。
  - 公共计税单元 `0021` 只进入税码配置的 TAX_UNIT 草稿，不越界共享到值集配置的 GLOBAL 草稿。
- 作业边界：不启动任何真实导出作业；任务 jobs 为空，且不产生 `POST /api/tasks/{id}/jobs` 请求；不批准、不启动真实导入作业。
- 过程披露保留：Task 11 历史验收报告中首轮脚本断言误判、首轮授权创建的任务 #257，以及最终授权创建的 #258–#260，均按原验收报告如实保留，不修改历史结果；上述任务均未启动导出作业，详见 Task 11 历史验收报告 `REAL-BROWSER-REPORT.md` §5、§6、§11（仓外验收证据）。

## 8. 验证方法与记录要求

- 环境：真实模型（`deepseek-flash`）与真实浏览器；服务启动、数据库、后端 8081 与前端 5202 按项目历史启动规则执行并核查日志、健康检查与真实调用证据。
- 会话隔离：每条用例使用独立浏览器上下文/新会话；21 轮原场景、名称矩阵、场景分组和分隔符矩阵均各自产生唯一 sessionId/runId，不复用上下文状态。
- 全量尝试记录：保留全部原始尝试与逐轮证据，记录 accepted 与 failedAttempts；不得只报告“补足 accepted”而隐藏重试、失败或异常轮次。
- 失败保留：失败原样保留，不删除失败轮次、不伪造 PASS、不缩小验证范围；区分模型失败与验收脚本误判，过程性脚本误判与历史任务需如实披露。
- 性能与推理统计：记录每轮耗时与 reasoning 长度，统计平均、中位、P95（包含慢轮，不剔除），并与基线对照。
- 仅 PENDING 边界：除 `s3-taxunit-boundary` 的授权创建确认外，所有用例只到 PENDING，不点击批准/拒绝、不调用其他 confirm、不批准真实导入或导出作业，不写生产数据。
- 证据内容：逐例记录用户话术、工具顺序、`create_task` 参数及六来源一致性、preflight 检查与摘要、条件审计、卡片文本、PENDING/Redis 状态、耗时、reasoning、控制台/网络/SSE 错误；`s3-taxunit-boundary` 额外记录确认响应、任务详情、草稿原文与 jobs/POST 检查。

## 9. 未执行边界（NOT_RUN）

- 真实启动/停止/恢复完整运维流程与 Redis Cluster/多实例拓扑边界未在本测试用例沉淀任务中执行，按独立验证任务执行。
- 真实导入/导出作业的批准与启动不在本测试集默认范围（`s3-taxunit-boundary` 仅授权创建确认与草稿核验）。
- 生产发布、提交与推送不在本测试用例范围。

不构造“同名不同配置”夹具：业务保证名称与编码唯一，该场景不列为待跑项。

## 10. 导入预检重跑、复核优先与失败关闭（import-ai-precheck-retry）

本节仅覆盖 IMPORT 任务在 `UPLOAD` 步骤的 AI 宿主 `start_precheck` 重跑/重试、复核优先及执行层拒绝边界；真实浏览器正例必须经 AI 面板触发宿主卡片与真实 `start_review`，不得以手工 REST 重跑冒充 AI 宿主正例。除明确授权创建 PRE_CHECK/复核卡片的用例外，负例只验证“不产生新卡、不产生新作业、不出现新增 PENDING”，不修改既有任务状态。

| 用例编号 | 场景 | 前置/输入 | 预期（真实浏览器与后端核对） |
| --- | --- | --- | --- |
| `import-reject-rerun` | 驳回后 AI 宿主预检重跑 | IMPORT 任务 `status=COMPLETED,currentStep=UPLOAD,reviewStatus=REJECTED`，最新旧 PRECHECK 早于 `rejectedAt`；浏览器 AI 面板发送“驳回后请重新开始预检，并在预检完成后提交复核。” | 真实模型调用 `start_review`；因旧 PRECHECK 不可分配，首轮/续跑宿主回退同一 `host-start-precheck-*` 准备卡（`KIND_CONFIRM`），不出现复核卡；点击准备卡批准并提交白名单 `importSubmission` 后创建新的 PRECHECK 作业（jobType=PRECHECK），旧 PRECHECK 不复用；PRECHECK 完成后 `start_review` 挂起宿主“提交复核”表单（`ASSIGN_REVIEWER`）；选择复核人提交后任务为 `PENDING_REVIEW` 且 `reviewPrecheckJobId=新 PRECHECK`；无重复 PENDING 宿主卡/作业 |
| `import-completed-rerun` | COMPLETED 重跑 | IMPORT 任务 `status=COMPLETED,currentStep=UPLOAD`，不存在有效当前 PRECHECK（如旧 PRECHECK 已非当前轮次）；AI 面板请求重新预检/提交复核 | 成功结算的 `start_review` 且复核不可分配时进入预检 fallback，挂 `host-start-precheck-*` 准备卡；不得同时挂复核卡；批准后由既有 `JobService.createAndStartPrecheck` 创建新 PRECHECK，不新增 IMPORT 作业/不重复 PENDING；成功后复核卡流程正常 |
| `import-failed-retry` | FAILED 重试 | IMPORT 任务 `status=FAILED,currentStep=UPLOAD`，选择已初始化且上传资产已齐备；AI 面板请求重新预检/提交复核 | 允许挂 `host-start-precheck-*` 准备卡（终态判据仅拒绝 CANCELLED/成功 PUBLISH）；批准后创建新 PRECHECK 并完成；不产生重复 PENDING 作业；历史 FAILED 记录保留 |
| `import-valid-precheck-review` | 有效当前 PRECHECK 直接复核 | IMPORT 任务 `status=COMPLETED,currentStep=UPLOAD`，最新 PRECHECK 为 `COMPLETED` 且无错误、属于当前轮次（无 `rejectedAt` 或晚于 `rejectedAt`）；真实模型调用 `start_review` | 复核优先：只挂宿主“提交复核”表单，最终 pending 不含 `host-start-precheck`；不调用准备预检、不创建新 PRECHECK；提交复核人后任务 `PENDING_REVIEW` 且绑定当前 PRECHECK |
| `import-start-review-failed` | failed `start_review` 负例 | 浏览器 AI 面板触发 `start_review` 工具失败结算 | 不挂复核卡、不挂 `host-start-precheck` 准备卡、不进入预检 fallback；不创建新 PRECHECK/PUBLISH/IMPORT 作业，不新增 PENDING 宿主卡 |
| `import-start-review-cancelled` | cancelled `start_review` 负例 | 浏览器 AI 面板触发 `start_review` 在认领前取消（`status=CANCELLED/outcome=cancelled/code=RUN_CANCELLED`） | 不挂复核卡/准备卡、不创建作业、不 drive 后续模型交棒；pending 收敛为 CANCELLED/executed=false，不出现新增 PENDING 宿主卡 |
| `import-park-failed` | 准备卡 `PARK_FAILED` 失败关闭 | 宿主准备卡挂起保存失败（`saveSuspended` 失败收敛 `BLOCKED/FAILED/HOST_FORM_PARK_FAILED`） | 首轮以异常终止、续跑返回 `STATE_UNKNOWN`（`resumed=false`）；准备卡真实终态为 `BLOCKED/FAILED/HOST_FORM_PARK_FAILED`；无第二张未决卡、无模型交棒、不创建作业；若真实浏览器无法在不改代码下注入故障，标 `NOT_RUN` 并保留单元/集成证据边界 |
| `import-review-form-park-failed` | 有效当前 PRECHECK 下复核表 `PARK_FAILED` 失败关闭 | IMPORT 任务 `COMPLETED/UPLOAD` 且存在有效当前 PRECHECK；真实模型 `start_review` 后复核表 `saveSuspended` 失败收敛 `BLOCKED/FAILED/HOST_FORM_PARK_FAILED` | 复核表结果必须与普通 `NOT_DUE` 区分；首轮异常终止、续跑返回 `STATE_UNKNOWN`（`resumed=false`）；不得进入 `host-start-precheck` fallback、不调用准备 preflight、不挂准备卡、无模型交棒、不创建 PRECHECK/PUBLISH/IMPORT 作业；复核表真实失败终态保留且无第二张未决卡；真实浏览器无法注入故障时标 `NOT_RUN` 并保留自动化证据 |
| `import-negative-cancelled` | CANCELLED 任务负例 | IMPORT 任务 `status=CANCELLED,currentStep=UPLOAD`；AI 面板请求提交复核/重新预检 | 不挂复核卡或准备卡；不创建 PRECHECK/PUBLISH/IMPORT 作业；原有 CANCELLED 任务与历史作业不变；无新增 PENDING |
| `import-negative-published` | 成功 PUBLISH 任务负例 | IMPORT 任务已有成功 `PUBLISH=COMPLETED`（如 `APPROVED`/`PUBLISH` 任务）；AI 面板请求提交复核/重新预检 | 不挂复核卡或准备卡；不创建新作业、不复用旧 PRECHECK；无新增 PENDING；原任务/作业不变 |
| `import-negative-inflight-runner` | 在途 PRECHECK / runner 负例 | 任务有在途 PRECHECK 或活跃 runner 未退出；AI 面板请求预检/复核 | 准备卡预检拒绝（NO_JOB_IN_FLIGHT/RUNNER_IDLE），不挂宿主卡、不创建新作业；无新增 PENDING；如无法在不影响共享环境的情况下稳定构造真实在途 runner，逐项标 `NOT_RUN`，不以静态或 mock 冒充真实浏览器通过 |
| `import-negative-review-lock` | 复核锁负例 | 任务处于复核锁定（`PENDING_REVIEW`/已分配 reviewer）；AI 面板请求重新预检/提交复核 | 不挂新的复核卡或准备卡；不创建新 PRECHECK/PUBLISH/IMPORT 作业；任务原复核状态/复核人不变；无新增 PENDING |
| `import-negative-drift` | 输入/UPLOAD/launchFactsHash 漂移负例 | 已挂 `host-start-precheck` 待确认卡后，在批准前改变任务输入、上传文件或 `launchFactsHash` 事实；点击批准 | 执行前复核拒绝（`PRECHECK_STALE` 等），不创建 PRECHECK/PUBLISH/IMPORT 作业；不出现新增 PENDING 作业；既有卡/任务按真实拒绝结果记录；无法实际构造的漂移分支标 `NOT_RUN` |

共同核对口径：

- 每条真实浏览器用例保留原始尝试、页面文本/截图、SSE/网络与 API 快照；失败不重试隐藏、不修改产品/测试/提示词。
- 正例经真实 `start_precheck`/`start_review` 宿主流程与真实 `createAndStartPrecheck` 执行；手工向导或 REST 仅用于准备/读取证据，不冒充 AI 宿主正例。
- 负例必须直接核对任务/作业列表与 pending，确认没有新增 `PENDING` 作业或宿主待决卡；未实际执行的负例标 `NOT_RUN`，不得以自动化单测替代真实浏览器结论。
- 真实服务固定：worktree 后端 8081、前端 5202、Redis 6379、历史 htax DB、`deepseek-flash`、`keyRef=ENV`；禁止读取/打印 `model.env`。

## 11. 内部工具卡收口与专用表单自由文本（start-review-card-fallback）

本节验收两类展示层行为：`start_review` 内部意图工具不生成普通工具卡；导出启动与导入预检专用卡不展示 finalFact 自由文本。**本节用例的实际证据为 Vitest 自动化测试；本批未执行真实模型验收，也未执行真实浏览器验收，真实浏览器与真实模型均标 `NOT_RUN`。**

### 11.1 `start_review` 内部意图与未登记通用工具

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `start-review-status-matrix` | 实时全状态 `start_review` | 同一消息依次含 `start_review` 的 running / succeeded / failed / cancelled / unknown（并覆盖 pending / rejected / expired / blocked / skipped 既有状态矩阵） | 不出现普通内部工具卡；不出现“其他操作”、空白标题或内部工具名；原 ToolPart 数据段与消息 errorCard 保留；已登记工具卡仍正常显示 | Vitest `frontend/tests/ai-panel-parts-render.spec.ts`；真实浏览器 `NOT_RUN`、真实模型 `NOT_RUN` |
| `start-review-history` | 历史 `start_review` | 历史消息含 `start_review`（历史成功路径及同一过滤谓词的其余状态） | 与实时一致：不出现普通内部工具卡和“其他操作”；正文保留；原 ToolPart 保留 | Vitest `frontend/tests/ai-panel-parts-render.spec.ts`（历史成功路径）；其余历史状态未单独执行，真实浏览器 `NOT_RUN`、真实模型 `NOT_RUN` |
| `start-review-assign-reviewer` | `ASSIGN_REVIEWER` 专用复核表单对照 | `generative_form`（`purpose=ASSIGN_REVIEWER`）成功回执或待填写表单 | 专用复核表单正常显示（标题“提交复核”/审批回执），不受 `start_review` 普通卡过滤影响 | Vitest `frontend/tests/ai-panel-parts-render.spec.ts`；真实浏览器 `NOT_RUN` |
| `unregistered-confirm-failed-pending` | 未登记通用 CONFIRM 失败/待决输入 | 未登记工具名、`kind2=CONFIRM`、`status=failed`（带 reason/result）以及 `pending/requiresAction`；消息携带 errorCard | 不生成普通工具卡、待决卡、只读回执或“其他操作”空白卡；原 ToolPart 保留；消息 `errorCard` 保留并正常渲染 | Vitest `frontend/tests/ai-panel-parts-render.spec.ts`；真实浏览器 `NOT_RUN`、真实模型 `NOT_RUN` |

### 11.2 导出启动 `start_export` 与导入预检 `start_precheck` 自由文本

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `export-start-final-fact-readonly` | 导出启动成功只读/历史卡，工具前后有/无后续 AI 正文 | `start_export` 成功只读（带结构化筛选 schema、提交快照、`part.result`）；覆盖工具前正文、工具后空白、工具后 AI 正文、工具前后均空白、流式切换与历史恢复 | 卡面不渲染 `export-filter-final-fact` 自由文本；结构化筛选字段/提交值保留；`part.result`、历史 `responseData` 与模型总结输入不变；复制规则不变：无后续 AI 正文时追加最终事实一次，有后续 AI 正文时跳过且不复制参数模板摘要 | Vitest `frontend/tests/export-filter-ai-panel.spec.ts`、`frontend/tests/export-filter-launch-dialog.spec.ts`、`frontend/tests/ai-panel-parts-render.spec.ts`、`frontend/tests/ai-copy-evidence-boundary.spec.ts`；真实浏览器 `NOT_RUN`、真实模型 `NOT_RUN` |
| `import-start-final-fact-readonly` | 导入预检成功只读/历史卡，工具前后有/无后续 AI 正文 | `start_precheck` 成功只读（带导入准备提交快照与 `part.result`）；覆盖无后续 AI 正文、有后续 AI 正文、历史恢复与待决宿主对照 | `ImportPrepareCard` 正常显示；卡面不渲染 `import-prepare-final-fact` 自由文本；配置项/上传文件/模式等结构化字段与提交快照保留；`part.result`、历史 `responseData` 与模型总结输入不变；复制规则不变：无后续 AI 正文时追加最终事实一次，有后续 AI 正文时跳过 | Vitest `frontend/tests/export-filter-ai-panel.spec.ts`、`frontend/tests/import-prepare-card.spec.ts`、`frontend/tests/ai-panel-parts-render.spec.ts`、`frontend/tests/ai-copy-evidence-boundary.spec.ts`；真实浏览器 `NOT_RUN`、真实模型 `NOT_RUN` |
| `start-final-fact-interface` | 两个专用卡组件接口 | 向 `ExportFilterLaunchDialog` / `ImportPrepareCard` 只读实例传入历史 `finalFactMessage` 字段（仅用于回归旧接口） | 组件不再声明该 prop；卡面不出现自由文本区域或原文；结构化字段与只读视图保持 | Vitest `frontend/tests/export-filter-launch-dialog.spec.ts`、`frontend/tests/import-prepare-card.spec.ts`；真实浏览器 `NOT_RUN` |

### 11.3 共同证据与 NOT_RUN 口径

- 上述用例均为展示层与复制行为的 Vitest/jsdom 自动化验收；不得据此外推真实浏览器渲染、真实模型调用或后端端到端已执行。
- 真实浏览器、真实模型、后端接口/SSE、真实 Redis 与多实例验收均标 `NOT_RUN`；后续若执行真实浏览器验收，应按项目历史启动规则记录日志、健康检查与真实调用证据，并沿用本节用例编号。
- 选择配置项卡与审核人卡正常状态不展示自由文本，不新增展示逻辑；后端 `HostLaunchFinalFact.message`、SSE、`part.result`、历史 `responseData` 与模型总结输入保持不变。

## 12. 读侧三态与可恢复 UNKNOWN（redis-suspended-read-guard Task 1）

本节验收 `ResilientChatService` 读侧挂起轮三态判定（`PARKED` / `NOT_PARKED` / `UNKNOWN`）及可恢复 `UNKNOWN` 收口。**本节实际证据为后端 JUnit/Maven 自动化；真实浏览器、真实模型、真实 Redis 与多实例验收均标 `NOT_RUN`。** 故障注入方式：测试 `RunStore` 子类在 armed 后对下一次 `get` 分别注入异常、返回 `null`、坏 JSON（抛 `IllegalStateException`），并记录 armed 期间的 `get` 次数。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `unknown-retryable-error-recoverable` | 可重试上游错误遇上读侧 UNKNOWN | 快照 `SUSPENDED` + 非空 `inFlight` + pending/req 已落；模型流以可重试 `AI_REDIS_UNAVAILABLE` 失败；读侧分别注入异常 / `null` / 坏 JSON | 不发起第二次上游；不重试；不写 FAILED/CANCELLED/DONE、不改快照/inFlight/messageJson/finalText/error；pending 仍 PENDING、`req=true`、`reqAtMs` 不变；当前订阅收到 `error{code=AI_REDIS_UNAVAILABLE, unconfirmed=true}`；归档无 `done`/`error`；同次判定只读一次三态 | `RetryWithSuspendedToolRoundTest.unknownParkedReadOnRetryableErrorDoesNotRetryOrTerminalize`（3 故障）；`task-1-green.log` |
| `unknown-nonretryable-error-recoverable` | 不可重试上游错误（已出正文/不可重试码）遇上 UNKNOWN | 同上快照；模型流以不可重试 `UPSTREAM_STREAM_ERROR` 失败；读侧分别注入异常 / `null` / 坏 JSON | 不走 FAILED、不归档 `error`、不写 CANCELLED；快照/inFlight/pending/req 不变；当前订阅收到显式 `unconfirmed=true`；不重试 | `RetryWithSuspendedToolRoundTest.unknownParkedReadOnNonRetryableErrorDoesNotFailOrArchiveTerminal`（3 故障） |
| `unknown-partial-body-recoverable` | 已输出半截正文后出错遇上 UNKNOWN | 先 `chunk("半截正文")` 再 `STATE_UNAVAILABLE`；读侧分别注入异常 / `null` / 坏 JSON | 不写 FAILED、不把半截正文落成终态、不归档 `error`；快照/inFlight/pending/req 不变；当前订阅收到显式 `unconfirmed=true`；归档无 `done`/`error` | `RetryWithSuspendedToolRoundTest.unknownParkedReadAfterPartialBodyDoesNotFailOrArchiveTerminal`（3 故障） |
| `unknown-empty-stop-recoverable` | 空 STOP 空回复遇上 UNKNOWN | 模型流仅 `terminal("stop")`；读侧分别注入异常 / `null` / 坏 JSON | 不二次上游（`stream` 仅 1 次）、不重试、不写 EMPTY_REPLY/FAILED；快照/inFlight/messageJson/finalText/error 不变；pending/req 不变；归档无 `done`/`error`；当前订阅显式 `unconfirmed=true`；同次判定只读一次三态 | `EmptyReplyTerminalTest.unknownReadOnEmptyStopDoesNotRetryOrTerminalize`（3 故障）；`task-1-green.log` |
| `unknown-empty-length-recoverable` | 空 LENGTH 空回复遇上 UNKNOWN | 模型流仅 `terminal("length")`；读侧分别注入异常 / `null` / 坏 JSON | 不重试、不写 FAILED/truncated、不归档 `error`；快照/inFlight/messageJson/pending/req 不变；单次上游；当前订阅显式 `unconfirmed=true` | `EmptyReplyTerminalTest.unknownReadOnEmptyLengthDoesNotRetryOrTerminalize`（3 故障） |
| `unknown-visible-length-recoverable` | 有前导正文的 LENGTH 遇上 UNKNOWN | 模型流 `chunk("半截正文")` + `terminal("length")`；读侧分别注入异常 / `null` / 坏 JSON | 不重试、不调用 failLengthTruncated 写 FAILED；快照/inFlight/messageJson/finalText/error 不变；pending/req 不变；归档无 `done`/`error`；单次上游；当前订阅显式 `unconfirmed=true` | `EmptyReplyTerminalTest.unknownReadOnVisibleLengthDoesNotFailOrTerminalize`（3 故障） |
| `unknown-then-resume-completes` | UNKNOWN 后合法 resume 仍可完成本轮 | 首次驱动读侧注入 UNKNOWN（异常）后得到可恢复 `unconfirmed`；随后把快照恢复为 `RUNNING`、清空 inFlight 并再次 `driveResumed` 产出正文与 DONE | 首次：单次上游、归档无 `done`/`error`、快照仍 `SUSPENDED`；第二次：上游次数=2、归档含 `delta` 且唯一 `done`、无 `error`、`finalText` 为恢复后回答；`replayAndAttachWithStatus` 重挂 `degraded=false`、无合成 `error`、唯一 `done` | `RetryWithSuspendedToolRoundTest.unknownEndingDoesNotBlockResumeFramesAndSingleDoneArchive`；`TerminalFrameRecoveryTest.recoverableUnknownEndingLeavesResumeFramesAndSingleDoneArchivable` |
| `parked-and-not-parked-controls` | 既有 PARKED handBack 与 NOT_PARKED 普通路径对照 | 快照 `SUSPENDED`+inFlight 的挂起工具轮、`RunParkedException` 出口、正常 `NOT_PARKED` 重试/空回复恢复 | PARKED 仍交还 resume（不重试、不写终态、不归档 `done`/`error`）；`RunParkedException` 行为不变；`NOT_PARKED` 可重试错误仍走原重试/空回复恢复流程 | `ResilientChatServiceParkTest`（3 用例）；`RetryWithSuspendedToolRoundTest` 既有对照用例；`EmptyReplyTerminalTest` 既有 54 用例 |

### 12.1 共同证据与 NOT_RUN 口径

- 自动化命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -Dtest=RetryWithSuspendedToolRoundTest,ResilientChatServiceParkTest,EmptyReplyTerminalTest,TerminalFrameRecoveryTest test`，GREEN 结果 `Tests run: 106, Failures: 0, Errors: 0, Skipped: 0`（日志 `.superpowers/sdd/2026-12-25-redis-suspended-read-guard/task-1-green.log`）；编译命令 `mvn -o -s maven-settings.xml -DskipTests compile` 通过（`task-1-compile.log`）。
- RED 对照：同一命令在生产实现前 `Tests run: 106, Failures: 19, Errors: 0`，19 个失败均为上述新增 UNKNOWN 场景（旧实现二次上游、写 DONE/FAILED 或归档 `error`），既有对应用例全部通过（`task-1-red.log`）。
- 直接相关既有回归另跑 `ResumeDriveFailureTerminalTest,ResumeProviderGoneTerminalTest,FailureTerminalFrameIdempotencyTest,PerDriveTerminalFrameTest,RetryBackoffTest,UpstreamErrorRetryPolicyTest,CorrectionPrefixResumeTest`：`ResumeDriveFailureTerminalTest`、`ResumeProviderGoneTerminalTest`、`RetryBackoffTest`、`UpstreamErrorRetryPolicyTest` 全部通过；`FailureTerminalFrameIdempotencyTest`（BASE 缺身份夹具）、`CorrectionPrefixResumeTest.seededPrefixAloneIsNotVisibleOutput`（反射旧方法 `Accumulator.emittedVisible()`）、`PerDriveTerminalFrameTest.aSuccessfulRetryDriveStillEmitsItsOwnDone`（既有 transcript 替身仅桩 `isAppended` ⇒ `AI_TRANSCRIPT_INCOMPLETE` 降级终帧）为与本次改动路径无关的既有失败，见 `task-1-adjacent.log` 与任务报告。
- 真实浏览器、真实模型、真实 Redis 读写、多实例/跨实例竞争与真实 resume 运维流程均未在本任务执行，标 `NOT_RUN`；本任务不执行真实 import/export、不写生产数据。

## 13. 写侧原子保护、显式意图与拒写分流（redis-suspended-read-guard Task 2）

本节验收 `RunStore` 两处写守卫（无租约/持租）的 `SUSPENDED+inFlight` 原子保护、两个目标绑定显式意图写口，以及 `fail` / `emptyReply` / `DONE` / `AiController` 环外异常 / `ResumeService` drive failure 的拒写分流。**实际证据为后端 JUnit/Maven 与既有前端 unconfirmed 规格；本机单节点真实 Redis 生产 Lua `EVAL` 已执行（见 13.1），真实 Redis Cluster、多实例、滚动与受控恢复均标 `NOT_RUN`。** 故障/竞态由 `FakeLeaseRedis` 语义替身、`InMemoryRunStore` 同语义替身与测试 Store 钩子确定性注入。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `ordinary-write-cannot-overwrite-suspended-round` | 普通写覆盖挂起工具轮 | 快照 `SUSPENDED` + 非空 `inFlight`；分别无租约与持租，用普通 `save`/`isStatusSavedUnlessCancelled`/`isTerminalSavedUnlessCancelled` 写 `RUNNING`/`DONE`/`FAILED` | 全部拒写；快照保持 `SUSPENDED`、`inFlight` 保留、状态键保持 `SUSPENDED`、无索引/租约联动 | `RunStoreTerminalGuardTest.ordinaryWritesCannotOverwriteSuspendedToolRoundWithoutLease` / `UnderLease`；`task-2-green.log` |
| `suspended-same-state-and-cancel-allowed` | 同状态放行与空 inFlight 对照 | `SUSPENDED+inFlight` 下写目标 `SUSPENDED` 更新与目标 `CANCELLED`；`SUSPENDED` 且 `inFlight=[]` 或字段缺省下写普通 `DONE`/`FAILED` | 目标 `SUSPENDED`/`CANCELLED` 放行；缺省/空数组不误拦 | `RunStoreTerminalGuardTest.cancelledAndSuspendedSameStateUpdatesRemainAllowedOnSuspendedToolRound`、`suspendedWithoutInFlightDoesNotBlockOrdinaryWrites` |
| `suspended-invalid-state-fails-closed` | 非法/缺失/坏 JSON/尾部/受保护的 SUSPENDED 快照中重复 inFlightToolCalls 一律失败关闭（fix1/fix2 整合） | 状态键 `SUSPENDED` + 快照缺失 / 坏 JSON / `inFlightToolCalls` 为字符串、非空对象、空对象 `{}`、`null`、非法尾部 `} garbage`、受保护的 `SUSPENDED` 快照中重复 `inFlightToolCalls`（`{}`+`[]` 或 `[]`+`[]`）；状态键缺失 + 坏 JSON；状态键 `RUNNING` + 坏 JSON；无租约与持租两脚本 | 普通 `DONE`/`FAILED`/`RUNNING` 全部拒写，快照/状态键/fence 原文不变；合法 `[]`（含空白）与字段缺省仍放行；顶层 `[]`/`[1]` 失败关闭；字符串内伪键不绕过真实 `{}` 字段；受保护的 `SUSPENDED` 快照中重复 `inFlightToolCalls` 一律失败关闭 | `RunStoreTerminalGuardTest.suspendedStateWithMissingSnapshotFailsClosed`、`suspendedStateWithBadJsonSnapshotFailsClosed`、`suspendedStateWithInvalidInFlightFieldFailsClosed`、`suspendedStateWithObjectInFlightFieldFailsClosed`、`missingStateKeyWithUnreadableSnapshotFailsClosed`、`nonSuspendedStateKeyWithUnreadableSnapshotFailsClosed`、`suspendedEmptyObjectInFlightFailsClosedWithoutLease/UnderLease`、`suspendedTopLevelNonObjectSnapshotFailsClosedWithoutLease/UnderLease`、`missingStateKeyWithTopLevelNonObjectSnapshotFailsClosed`、`inFlightKeyTextInsideOtherStringDoesNotBypassEmptyObjectGuard`、`suspendedExplicitEmptyArrayInFlightRemainsAllowedWithoutLease/UnderLease`、`trailingGarbageAfterSnapshotJsonFailsClosedWithoutLease/UnderLease`、`duplicateInFlightKeyWithEmptyObjectThenArrayFailsClosedWithoutLease/UnderLease`、`duplicateEmptyArrayInFlightKeysFailClosedWithoutLeaseAndUnderLease`；真实 Redis EVAL 小矩阵 `productionLuaScriptsExecuteExpectedShapeMatrixWhenLocalRedisAvailable`（本地可用时执行、不可用 skip）；日志 `task-2-fix1-red.log`、`task-2-fix1-green-runstore.log`、`task-2-fix2-red.log`、`task-2-fix2-green-runstore.log`、`task-2-fix2-green.log` |
| `shape-scan-short-circuit` | 原始形态扫描短路与调用次数（fix2 I-3） | `SUSPENDED+非空数组` 普通写/显式 resume/provider-gone；`SUSPENDED+[]`/`{}`/字段缺省；普通 RUNNING 快照 | 非空数组普通写直接拒绝、显式允许意图直接放行，均不调用原始扫描（计数 0）；仅空 table 歧义（`[]`/`{}`）各扫描一次；缺省字段与普通 RUNNING 不扫描 | `RunStoreTerminalGuardTest.rawShapeScanOnlyRunsForEmptyTableAmbiguityAndNeverForExplicitIntent`、`rawShapeScanIsAlsoSkippedForNonEmptyExplicitIntentUnderLease` |
| `script-null-no-plain-fallback` | 无租约守卫脚本返回 null | 运行中快照，注入快照写脚本返回 `null` | 返回 `false`；快照、状态键、session current、索引、租约均无变化，无 plain SET 回退与成功联动 | `RunStoreTerminalGuardTest.scriptNullIsRefusedWithoutPlainFallbackOrSuccessLinkage` |
| `explicit-intent-target-binding` | 显式意图与目标绑定、错配/未知意图 | 受保护挂起轮上普通写 vs 显式 `isResumeRunningSavedUnlessCancelled` / `isProviderGoneFailedSavedUnlessCancelled`；直接以 Lua 脚本调用 `resume+FAILED`、`provider-gone+RUNNING`、未知意图（无租约与持租） | 普通写无 bypass；resume 仅允许 `SUSPENDED+inFlight→RUNNING`，provider-gone 仅允许 `SUSPENDED+inFlight→FAILED`；错配/未知意图返回 0 且快照/状态键不变 | `RunStoreTerminalGuardTest.explicitResumeAndProviderGoneIntentsAllowOnlyTheirBoundTransitions`、`luaRefusesIntentTargetMismatchAndUnknownIntent`（GREEN 契约测试，未伪称 BASE 行为 RED） |
| `in-memory-store-mirrors-guard` | 进程内替身同语义保护 | `InMemoryRunStore` 上受保护挂起轮普通 `RUNNING`/`FAILED`/`DONE` 写 | 与真实 Store 同口径拒写，权威快照恢复为 `SUSPENDED+inFlight` | `RunStoreTerminalGuardTest.inMemoryStoreRefusesOrdinaryWritesOverSuspendedToolRound` |
| `done-guard-refusal-recoverable` | DONE 拒写不归档 unconfirmed，随后合法 resume 完成唯一 DONE | 模型成功输出期间快照为 `SUSPENDED+inFlight`；普通 DONE 被守卫拒绝；随后以显式 resume 意图转 RUNNING 并再次驱动 | 首次：状态保持 `SUSPENDED`、`inFlight` 保留、`finalText` 为空、归档无 `done`/`error`、当前订阅显式 `AI_REDIS_UNAVAILABLE+unconfirmed=true`、无终态 transcript；随后 resume：上游次数 2、归档含 `delta` 且唯一 `done`、无 `error`、`finalText` 含恢复后回答、重挂 `degraded=false` 无合成 error | `RetryWithSuspendedToolRoundTest.doneWriteRefusedBySuspendedGuardYieldsRecoverableUnconfirmed`、`doneWriteRefusedThenExplicitResumeCompletesSingleDoneArchive` |
| `fail-refusal-dispatch-matrix` | `failLocked` 拒写后的完整分流 | 失败写口返回 false 并模拟权威状态为 CANCELLED / DONE / FAILED / SUSPENDED+inFlight / RUNNING / null / 读异常 | CANCELLED 才进入取消收尾（唯一 done）；DONE/FAILED 走真实终局对账补帧且无 unconfirmed；SUSPENDED/RUNNING 保持原状、不取消不二次写、当前订阅 `unconfirmed=true`、归档无 done/error；null/异常同样走可恢复未知 | `RetryWithSuspendedToolRoundTest.failRefusalDispatchesToCancelledFinalize`、`failRefusalDispatchesToDoneTerminalReconcile`、`failRefusalDispatchesToFailedTerminalReconcile`、`failRefusalOnSuspendedRoundKeepsParkedAndEmitsRecoverableUnconfirmed`、`failRefusalOnRunningRoundDoesNotCancelAndEmitsRecoverableUnconfirmed`、`failRefusalOnNullAuthoritativeReadEmitsRecoverableUnconfirmed`、`failRefusalOnThrowingAuthoritativeReadEmitsRecoverableUnconfirmed` |
| `empty-refusal-dispatch-matrix` | `emptyReplyLocked` 拒写后的完整分流与并发取消 | 空 STOP 空回复写 FAILED 返回 false，权威状态覆盖 CANCELLED / DONE / FAILED / SUSPENDED / RUNNING / null / 异常，以及取消在拒写窗口落库 | 同 `fail` 矩阵；并发取消场景只有一个真实归档 `done`、无 `error`、无 unconfirmed | `EmptyReplyTerminalTest.emptyReplyRefusalDispatchesToCancelledFinalize`、`emptyReplyRefusalDispatchesToDoneTerminalReconcile`、`emptyReplyRefusalDispatchesToFailedTerminalReconcile`、`emptyReplyRefusalOnSuspendedRoundKeepsParkedAndEmitsRecoverableUnconfirmed`、`emptyReplyRefusalOnRunningRoundDoesNotCancelAndEmitsRecoverableUnconfirmed`、`emptyReplyRefusalOnNullAuthoritativeReadEmitsRecoverableUnconfirmed`、`emptyReplyRefusalOnThrowingAuthoritativeReadEmitsRecoverableUnconfirmed`、`concurrentCancelWinningDuringEmptyReplyRefusalArchivesSingleDone`；既有 `pendingToolRoundBeforeEmptyLengthBlocksRetry` 更新为不归档 error、保持 SUSPENDED、当前订阅 unconfirmed |
| `outside-turn-refusal-dispatch-matrix` | `AiController` 环外异常拒写后的分流 | 环外异常写 FAILED 返回 false，权威重读覆盖 CANCELLED / DONE / FAILED / SUSPENDED / RUNNING / null / 异常 | CANCELLED 不发帧不取消；DONE/FAILED 调用终帧对账；其余调用非归档 `unresolvedEnding(AI_REDIS_UNAVAILABLE, unconfirmed=true)`，不调用归档 `error` | `AiControllerSessionExpiryTest.outsideTurnRefusalOnCancelledDoesNotEmitErrorOrUnconfirmed`、`outsideTurnRefusalOnDoneReconcilesExistingTerminal`、`outsideTurnRefusalOnFailedReconcilesExistingTerminal`、`outsideTurnRefusalOnSuspendedEmitsRecoverableUnconfirmed`、`outsideTurnRefusalOnRunningEmitsRecoverableUnconfirmed`、`outsideTurnRefusalOnNullReadEmitsRecoverableUnconfirmed`、`outsideTurnRefusalOnThrowingReadEmitsRecoverableUnconfirmed` |
| `drive-failure-refusal-dispatch-matrix` | `ResumeService` drive failure 拒写后的分流与显式 resume 意图 | 续跑驱动任务异常落 FAILED 被拒，权威重读覆盖 CANCELLED / DONE / FAILED / SUSPENDED / RUNNING / null / 异常；另测带非空 `inFlight` 的挂起轮经显式 resume 意图写 RUNNING 后驱动失败落 FAILED | 取消无 error/unconfirmed；DONE/FAILED 终帧对账；其余发非归档 `unconfirmed=true` 且不发归档 error；显式 resume 路径成功进入驱动并落 FAILED | `ResumeDriveFailureTerminalTest.driveFailureRefusalOnCancelledDoesNotEmitErrorOrUnconfirmed`、`driveFailureRefusalOnDoneReconcilesExistingTerminal`、`driveFailureRefusalOnFailedReconcilesExistingTerminal`、`driveFailureRefusalOnSuspendedEmitsRecoverableUnconfirmed`、`driveFailureRefusalOnRunningEmitsRecoverableUnconfirmed`、`driveFailureRefusalOnNullReadEmitsRecoverableUnconfirmed`、`driveFailureRefusalOnThrowingReadEmitsRecoverableUnconfirmed`、`resumeSuspendedToolRoundWithInFlightUsesExplicitResumeIntentThenDriveFailureLandsFailed` |
| `provider-gone-explicit-intent` | 确定 provider-gone 显式写口 | `ResumeProviderGoneTerminalTest` 既有挂起轮（含非空 `inFlight`）确定 provider-gone 收敛 | 仍需落 FAILED + 机器可读终帧；普通写不能替代显式 provider-gone 意图 | `ResumeProviderGoneTerminalTest` 13 用例全绿（含 `providerGoneSettlesEveryUnexecutedToolWithoutRewritingTerminalEntries`） |
| `tool-hop-default-guard` | 既有工具跳写口默认受保护 | 快照 `SUSPENDED+inFlight`，执行 READ 工具跳使其写 RUNNING 落定 | 普通工具跳 `save` 被拒，工具跳抛 `StreamViolationException(unconfirmed)`；快照保持 `SUSPENDED`、`inFlight`/`round` 不变 | `SpToolCallingManagerRecoveryTest.settledToolHopCannotOverwriteSuspendedToolRound` |

### 13.1 共同证据与 NOT_RUN 口径

- 后端 GREEN 命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -Dtest=RunStoreTerminalGuardTest,RetryWithSuspendedToolRoundTest,EmptyReplyTerminalTest,ResumeProviderGoneTerminalTest,ResumeDriveFailureTerminalTest,AiControllerSessionExpiryTest,SpToolCallingManagerRecoveryTest test`；原始 `task-2-green.log` 162 run / 1 既有失败 / 0 errors，fix round 1 `task-2-fix1-green.log` 172 run / 1 既有失败，fix round 2 最终 `task-2-fix2-green.log` 180 run / 1 既有失败 / 0 errors（唯一失败均为 `SpToolCallingManagerRecoveryTest.missingSnapshotIsRecoveredFromEnvelopeAndDangerToolWaitsForApproval`，与 `task-2-baseline.log` 同一失败）；fix2 聚焦 `task-2-fix2-runstore-focused.log` 59/0（RunStoreTerminalGuardTest 40/0）。
- 编译命令：`mvn -o -s maven-settings.xml -DskipTests compile`，日志 `task-2-compile.log`、`task-2-fix1-compile.log`、`task-2-fix2-compile.log` 均 BUILD SUCCESS。
- 前端既有 unconfirmed 规格：主仓前端与 worktree 同一 BASE `33cfd5f`、前端源码未在本任务修改；主仓工具链执行 `npx vitest run --cache=false tests/store-batch2-recovery.spec.ts tests/a11-batch2-display.spec.ts` → `store-batch2-recovery.spec.ts` 全绿，`a11-batch2-display.spec.ts` 44 passed / 3 既有失败（`turn-unconfirmed` 渲染、错误卡诊断详情、断流后刷新继续按钮），日志 `task-2-frontend.log`；worktree `frontend/node_modules` 不存在，故使用主仓同 BASE 工具链执行，未修改任何前端文件。
- RED 对照：原始 `task-2-red.log` `Tests run: 157, Failures: 35, Errors: 1`（其中 34 条新用例失败 + 1 条 BASE 既有 SpTool 失败；1 error 为旧实现异常穿透）；fix1 `task-2-fix1-red.log` 32 run / 8 failures（空对象/顶层数组/伪键，由暂按生产缺陷复刻的 `FakeLeaseRedis` 得到替身 RED）；fix2 `task-2-fix2-red.log` 37 run / 5 failures（非法尾部/重复键）。生产 Lua 的语义在 fix1 为静态核验，fix2 以真实 Redis EVAL 小矩阵验证。
- 真实 Redis（本机 127.0.0.1:6379）：fix2 的 `RunStoreTerminalGuardTest.productionLuaScriptsExecuteExpectedShapeMatrixWhenLocalRedisAvailable` 仅在 `PING` 成功时运行（不可用则 JUnit skip），用唯一临时键 `g13:t2:fix2:<uuid>:*` 直接 `EVAL` 两个生产脚本，覆盖合法 `[]`/空白 `[]`/缺省字段/非空数组/`{}`/顶层 `[]`/`[1]`/坏 JSON/非法尾部/重复 `{}`+`[]` 与 `[]`+`[]`/`null` 字段/显式 resume/provider-gone 放行/未知 intent；每例后 `DEL` 临时键并断言 `EXISTS=0`，不读取或修改任何业务键（`task-2-fix2-runstore-focused.log` 40/0，`Skipped: 0`；`task-2-fix2-green.log` 180/1，`Skipped: 0`）。
- 真实 Redis Cluster、多实例、受控滚动与真实恢复运维流程、真实浏览器与真实模型：`NOT_RUN`（未做循环压测）。

## 14. 导入选择卡卡内标题（import-selection-title）

本节验收导入选择卡卡内 `fullTitle` 文案“选择要导入的配置项”，卡头仍为“选择配置项”，DefSelector、字段与选择逻辑不变。**本节实际证据为后端 JUnit、前端 Vitest 与真实浏览器/真实模型验收。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `import-selection-card-full-title` | 导入选择卡卡内标题 | IMPORT 任务下发表单 `purpose=SELECT_DEFINITIONS` | 后端表单 `title` 为“选择要导入的配置项”；卡头仍为“选择配置项”；卡内 `FormRenderer` 渲染 `data-testid="gf-full-title"` 文本“选择要导入的配置项”；选择控件与提交逻辑不变 | `ImportDefinitionSelectionFormTest.knownDefinitionsArePreselectedWhenCatalogIsComplete`、`frontend/tests/ai-import-flow.spec.ts`；真实浏览器/真实模型 **PASS**（真实 IMPORT 任务 #481，证据见 `<LOGIC_ITEMS>/import-selection-title/REAL-BROWSER.md`） |

## 15. 导入上传卡缺失提示展示窗口（import-upload-error-guard）

本节仅调整 `ImportPrepareCard.activeErrorKey` 的 `errorMissingDefCodes` 展示条件：上传中（`validation.uploading`）或 `busy='upload'` 的响应后/对账窗口不显示缺失提示；真实错误、终态缺项、既有本地校验与其他上传/校验/提交逻辑保持不变。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `upload-card-missing-hidden-uploading-400` | 上传中与真实 400 | 多配置任务，服务端已有部分 UPLOAD，选本地文件提交：`uploadFile` 延迟期间应无缺失提示；随后返回真实 400（`请求参数不合法`） | `UPLOADING` 阶段不出现 `以下配置项尚未上传文件`；真实 400 后全局错误条与文件错误均显示 `请求参数不合法`，不出现缺失伪错误且持续显示 | Vitest `frontend/tests/import-prepare-card.spec.ts`（`ImportPrepareCard：上传/对账窗口缺失提示抑制`）；真实浏览器/真实模型 **PASS**（任务 #547，`/api/tasks/547/files/upload` 400，错误持续 ≥1600ms，证据 `<LOGIC_ITEMS>/import-upload-error-guard/runtime/acceptance.json`、`failure-02-400-error.png`） |
| `upload-card-missing-hidden-reconcile-window-terminal-restore` | 多配置双 deferred 成功响应后窗口与终态缺项 | 多配置任务，`uploadFile` 与 `getFiles` 对账两个 deferred；上传成功进入 `UPLOADED + busy='upload'` 且 reconcile 未完成；随后 reconcile 返回仍缺一项 | 上传中与 reconcile 窗口均不出现缺失提示；`busy` 释放后对账仍缺项则恢复显示具体缺失编码，提交禁用且不调用 `submitHandler` | Vitest 同上；真实浏览器/真实模型 **PASS**（任务 #547：400 失败文件移除后上传 `MERP_HTAX_SS_090.xlsx` 成功，终态仅缺 `MERP_HTAX_SS_115` 时显示 `以下配置项尚未上传文件：MERP_HTAX_SS_115`，提交禁用、无预检 confirm；MutationObserver 记录窗口内 missing=0、终态 missing 1 次，卡片根节点无重挂载，证据 `<LOGIC_ITEMS>/import-upload-error-guard/runtime/acceptance.json`、`terminal-03-missing.png`） |
| `upload-card-existing-validation-control` | 既有本地校验对照 | 多文件含非法文件（`COUNTRY.xlsx` + `bad.csv`） | 仍显示原有本地不合规错误与文件级错误，不发起上传/提交 | Vitest 同上 |
| `upload-card-real-success-window` | 真实模型/浏览器上传成功路径 | 真实模型创建单配置 IMPORT 任务，选择正确文件上传并启动预检 | 上传/对账全过程无缺失误报（MutationObserver missing=0）；upload 200、confirm 200、预检作业创建成功；成功提交后现有只读切换重挂载仅发生在 confirm 窗口（根节点变化 1 次，位于只读切换时，发生于上传/对账无错误完成后） | 真实浏览器/真实模型 **PASS**（任务 #546，`/api/tasks/546/files/upload` 200、`/api/ai/confirm` 200；采样时任务 `ACTIVE / currentStep=PRECHECK`，预检作业 #449 为 `RUNNING 1/1`（progress 1/1、errorCount 0），未等待/未核查终态；证据 `<LOGIC_ITEMS>/import-upload-error-guard/runtime/acceptance.json`、`success-01-upload-card.png`、`success-02-final.png`） |

### 15.1 共同证据与边界

- Vitest（cwd worktree `frontend`）：`./node_modules/.bin/vitest run tests/import-prepare-card.spec.ts` → `70 passed (70)`；新增用例 RED 记录 `.superpowers/sdd/2026-12-25-import-upload-error-guard/logs/task-1-red.log`（2 failed | 1 passed），GREEN 记录 `logs/task-1-green-import-prepare-card.log`。
- 前端 typecheck/build/lint 均通过（`logs/task-1-typecheck.log`、`logs/task-1-build.log`、`logs/task-1-lint.log`）；后端未改，`mvn -o -q -s maven-settings.xml -DskipTests compile` 与 `package` 均通过（`logs/task-1-backend-compile.log`、`logs/task-1-backend-package.log`）。
- 真实环境按 `docs/delivery/local-real-model.md` 固定端口/库启动：后端 8081、前端 5202；运行期间后端日志存在 BASE 既有 G13 `RUNNING refused snapshot write` / `Aggregation Error` / tool turn parked WARN/ERROR（本批仅改前端展示，未修改后端），不影响三路径最终验收结果；清理证据见 `<LOGIC_ITEMS>/import-upload-error-guard/runtime/cleanup.txt`（8081/5202 均无 LISTENING）。

## 16. AI 空态快捷操作导入入口（quick-action-import）

本节验收 AI 面板空态快捷操作在导出项之后、知识项之前新增导入入口：仅在 `AiPanel.vue` 的 `visibleEmptyStateChips` 增加 `createImportTask`（`icon: '↑'`），复用既有选择后回填、草稿覆盖确认和可用性闸；补齐中英文 title/prompt/hint 六项定稿文案。**未改后端、模型规则、模板结构、其他交互或现有项位置。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `quick-action-import-chip-order-and-fill` | 空态四项顺序与导入/导出选择后回填 | 空态面板渲染 `suggestion-chip`；点击 `listDefs` / `createTask` / `createImportTask` / `knowledgeQa` | `data-suggestion-id` 顺序精确为 `listDefs → createTask → createImportTask → knowledgeQa`；IMPORT chip 显示“导入任务创建”+“确认创建后，再选择配置并上传文件”+`↑`，点击后回填 `创建导入配置任务` 且 `api.chat` 未调用；导出对照点击 `createTask` 回填 `创建导出配置任务` 且不调用 chat；listDefs 既有入口回填 `列出全部配置定义` 且不发送；四项空草稿点击均不弹覆盖确认 | `frontend/tests/ai-followup-suggestions.spec.ts`（GREEN 5/5）；RED 分离：导出对照 `-t '导出对照'` **PASS**（1 passed/4 skipped）；IMPORT 与顺序 `-t 'IMPORT\|顺序'` **RED**（2 failed/3 skipped，仅因 `createImportTask` chip 与顺序未实现）；既有 listDefs/U3 控制项 PASS（2 passed/3 skipped）；日志 `<LOGIC_ITEMS>/quick-action-import/logs/task-1-red-export-control.log`、`task-1-red-import.log`、`task-1-control-existing.log`、`task-1-green-tests.log` |
| `quick-action-import-locale-exact` | 中英文六项文案定稿与活跃键 | `zh-CN.json` / `en-US.json` 的 `ai.suggestions` | 中文 `createImportTaskTitle=导入任务创建`、`createImportTaskPrompt=创建导入配置任务`、`createImportTaskHint=确认创建后，再选择配置并上传文件`；英文 `Import task creation` / `Create an import configuration task` / `Confirm creation, then choose configurations and upload a file`；活跃键清单包含三个 IMPORT 键且全部 truthy | `frontend/tests/overdesign-removal-surface.spec.ts`（GREEN 11/11，含新增“导入快捷项中英文六项文案精确等于定稿”与活跃键名单）；RED `task-1-red-locale-overdesign.log`（2 failed/9 passed，仅因三个 IMPORT 键缺失）；日志 `task-1-green-tests.log` |
| `quick-action-import-u3-gate` | U3 可用性闸保持 | health 不可用 / store.suspended=true | chips 与 composer 共用 `isChipsAvailable` 闸；闸关闭时 chips 置灰不可点、不回填输入框、不调用 `api.chat`。**BASE 模板使用 `:disabled="!isChipsAvailable"`（不隐藏），旧测试断言 `exists()=false` 与当前实现漂移，本次只修正测试期望为 disabled/不可回填/不发送，生产闸逻辑未改。** | `frontend/tests/ai-followup-suggestions.spec.ts` U3 用例 `task-1-control-existing.log`、`task-1-green-tests.log` |
| `quick-action-import-real-browser` | 真实浏览器空态四项、回填与取消覆盖 | 真实 Chromium 打开 `http://127.0.0.1:5202/tasks`（后端 8081 固定 htax DB、前端 5202，启动日志 `runtime/logs/backend-final-regression.log`、`frontend-final-regression.log`） | 空态渲染 4 个 `suggestion-chip`，顺序 `listDefs/createTask/createImportTask/knowledgeQa` 且全部 enabled；IMPORT chip 含 `↑ / 导入任务创建 / 确认创建后，再选择配置并上传文件`，aria-label=`回填：导入任务创建`；依次点击四项分别回填对应 prompt（`列出全部配置定义`、`创建导出配置任务`、`创建导入配置任务`、`知识库里有哪些内容？给我举3个例子`）且不弹框、不发起 `/api/ai/chat`；草稿非空时点击 IMPORT chip 弹出覆盖确认（标题“覆盖输入”、正文“输入框已有内容，继续将覆盖现有输入。是否覆盖？”），点击“取消”后原草稿 `保留的原始草稿-不覆盖` 不变且仍无 chat 请求；console/page error 0 | 真实浏览器 **PASS**（15/15 checks）：`<LOGIC_ITEMS>/quick-action-import/runtime/real-browser-result.json`、`runtime/logs/real-browser-run.log`、`runtime/screenshots/01-empty-state-four-chips.png`、`02-after-import-chip-backfill.png`、`03-import-chip-overwrite-dialog.png`、`04-after-overwrite-cancel-draft-kept.png` |
| `quick-action-import-build` | 生产构建 | cwd `frontend/`，`npm run build` | 构建成功退出码 0 | `<LOGIC_ITEMS>/quick-action-import/logs/task-1-build.log`（`✓ built in 34.78s`，exit 0） |

### 16.1 共同证据与边界

- RED/GREEN 分离（cwd worktree `frontend`）：导出对照独立运行 `npx vitest run tests/ai-followup-suggestions.spec.ts -t '导出对照'` → `1 passed | 4 skipped`；IMPORT 与顺序 `-t 'IMPORT|顺序'` → `2 failed | 3 skipped`（失败原因仅为 `[data-suggestion-id="createImportTask"]` 不存在与四项顺序不匹配）；中英文定稿 `npx vitest run tests/overdesign-removal-surface.spec.ts` → `2 failed | 9 passed`（新增键缺失）；既有 listDefs 与 U3 控制项 → `2 passed | 3 skipped`（U3 期望按 BASE 实际 `disabled` 实现修正，旧 `exists()=false` 断言属 BASE 测试漂移，生产未改）。GREEN：`npx vitest run tests/ai-followup-suggestions.spec.ts tests/overdesign-removal-surface.spec.ts` → `Test Files 2 passed (2)`、`Tests 16 passed (16)`，exit 0。
- 服务与日志：按 `docs/delivery/local-real-model.md` 固定 htax DB、后端 8081（jar sha256 `a762fbe9392e1eeddc4def89536338cc829282d504fb68962ecbce4d48671e6d`，worktree HEAD 构建）、前端 5202；后端日志含默认 profile、`Successfully validated 12 migrations`、`Schema "PUBLIC" is up to date`、`Tomcat started on port 8081`、`Started ConfigMgrApplication`，84 行日志中 ERROR 0 / WARN 0；健康检查 `available:true / code:AI_AVAILABLE / model:deepseek-flash / keyRef:ENV / redis.available:true`；前端 `VITE v6.4.4 ready`、5202 根路径与 `/api/ai/tools` 代理均 200。本轮未发起真实模型对话（chips 仅回填不发送），因此 `AI provider runtime assembled` 日志行未触发；真实模型行为与模型相关 UI 不在本节范围。
- 清理：`<LOGIC_ITEMS>/quick-action-import/runtime/logs/cleanup.txt` 记录后端 `bash-ulwk0szz`（Java PID 12116）与前端 `bash-yk1k63ct`（Vite node PID 31480 终止）停止、临时 `frontend/node_modules` junction 与 `frontend/dist` 删除（主仓 `node_modules` 完好）、工作树残留进程为空、8081/5202 最终 `NO_LISTENERS`。
- NOT_RUN：真实模型调用（本任务只验证空态入口/回填/覆盖取消）、其他前端测试文件全量回归、独立审查与提交推送（按用户要求暂不提交，`development-standards-review.json` 留待提交期审查后追加）。

## 17. 上传卡文案与选择行布局（import-prepare-upload-label-layout）

本节验收导入准备卡展示层：上传标签中文“上传文件”/英文 `Upload files`，不加粗；选择本地文件按钮、表格文件/压缩文件单选组、计数在同一可换行工具行按序排列，单选组紧邻按钮并整体换行，计数独立右对齐。**本节实际证据为前端 Vitest 与真实浏览器/真实模型验收；只改展示模板、样式 class 与两处 locale，不改状态、事件、accept/multiple、上传、预检、计数计算或 API。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `import-prepare-upload-label-cn-en` | 上传标签中英文与字重 | `ImportPrepareCard` 默认中文与 `en-US` 渲染 | `ai.importPrepare.modeLabel` 中文精确“上传文件”、英文精确 `Upload files`；标签位于工具行上方且无 `font-semibold`/`font-bold`/`font-medium`，计算字重 400 | `frontend/tests/import-prepare-card.spec.ts`（“上传文件行…”“英文界面上传标签…”）；真实浏览器任务 #738 卡片 `modeLabel` 文本“上传文件”、`font-weight=400`、无加粗 class（`runtime/verify-layout-result.json`） |
| `import-prepare-upload-row-layout` | 选择按钮→单选组→计数顺序与右对齐布局 | 默认面板 420px、键盘收窄面板至最小 360px、以及浏览器内临时把卡片宽度约束到 250px/240px | 同一 `flex flex-wrap` 工具行内顺序为 `choose → mode-field(radiogroup) → count`；`choose.nextElementSibling` 即 radiogroup，按钮右缘至单选组左缘 10px；radiogroup 与计数均 `flex-none`，radio 组不换行；计数含 `ml-auto flex-none` 且右缘与行右缘对齐；行无 `justify-between`；窄到不足时计数独立换行右对齐、再窄时单选组整体换到下一行且不拆开；全程无横向溢出、无重叠 | `frontend/tests/import-prepare-card.spec.ts` 新展示断言；真实浏览器：420px（卡片 350/行 342，单选至按钮 10px、计数右缘差 0，溢出 0）、360px（卡片 290/行 282，全部同行，计数右缘差 0，溢出 0）、250px（计数换行独立右对齐）、240px（单选组整体换行 `radioWrapped=true`，计数同行右对齐，溢出 0、无重叠）（`runtime/run.log`、`runtime/verify-layout-result.json`、`runtime/01..03*.png`） |
| `import-prepare-upload-behavior-unchanged` | 模式切换、accept/multiple、选择计数与零上传 | 真实现场卡片依次切 ZIP、切回 EXCEL、选择本地 `MERP_HTAX_SS_090.xlsx`（不提交） | 默认 EXCEL `accept=.xlsx`、`multiple=false`；切 ZIP 后 `accept=.zip`、`multiple=false`、ZIP 选中；切回 EXCEL 恢复；选文件仅本地暂存：计数 `0/1→1/1`、文件卡“待上传”、无上传请求、不触发提交 | 既有 `frontend/tests/import-prepare-card.spec.ts` 模式/选择/计数/提交用例（GREEN 68/68）；真实浏览器 `runtime/verify-layout-result.json` `interactions`（`uploadCallAfter=0`，`statuses=["待上传"]`，`consoleErrors=0`、`pageErrors=0`） |

### 17.1 共同证据与 NOT_RUN 口径

- Vitest：`npx vitest run tests/import-prepare-card.spec.ts` RED 3 failed / 65 passed（新标签断言），GREEN 68 passed / 0 failed；日志 `task-1-red.log`、`task-1-green.log`。构建：`frontend` 下 `npm run build`（vue-tsc + 构建）退出码 0，`✓ built in 41.77s`，日志 `task-1-build.log`。
- 真实浏览器：Playwright Chromium（headless）访问 5202 的 worktree 前端 + 真实后端 8081（历史 htax DB、`deepseek-flash`、`keyRef=ENV`、`redis.available=true`）；真实模型创建 IMPORT 任务 #738，批准创建并提交选择配置项后出现待决 `ImportPrepareCard`；截图 `runtime/01-default-panel.png`、`02-narrow-panel-360.png`、`03-forced-narrow-240.png`、`05-file-picked.png`；结果 `runtime/verify-layout-result.json`。另 #737 为首次脚本运行产生的同类验收任务。
- 边界：真实面板最小宽度为 360px，无法通过界面自然达到更窄宽度；250px/240px 为在真实浏览器内临时给卡片根节点设置内联宽度（不改仓库代码）以验证换行语义。任务 #737/#738 留在 htax 库，均 `ACTIVE/UPLOAD`、无 job；未提交预检、未上传文件、未提交/推送代码。关联用例 `ai-import-flow.spec.ts` 9/9 通过；`ai-panel-parts-render.spec.ts`（93 failed）与 `export-filter-ai-panel.spec.ts`（3 failed）在同 BASE `00ea21bf` 干净主仓复现同一失败集合，属既有失败，与本批无关（`task-1-adjacent.log`、`task-1-adjacent-baseline-main.log`）。

## 18. 本进程外部续跑触发按 run 单飞（resume-cycle-single-flight Task 1）

本节验收 `ConfirmGate.startExternalCycle` 在 per-run 锁内对活跃 Cycle 的单飞保护：当前 Cycle 活跃（非 ending、未 exhausted、未 localSettled）时，后续外部触发返回 `IN_PROGRESS` 且不替换 Cycle、不再派发工作；`exhausted`、`localSettled` 与 ending 收尾窗口保持原接管/等待语义。**本节实际证据为后端 JUnit/Maven 自动化；真实 Redis 共享链、真实浏览器、真实模型、多实例与滚动均标 `NOT_RUN`。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `external-cycle-single-flight-active` | 第一派发未结算时第二次外部触发 | 可控 `CountingRecoveryWorkQueue` 与同步 executor；第一触发 `SCHEDULED` 后立即再次触发同 run | 第二次 `triggered=false`、`outcome=IN_PROGRESS`、`detail=已有续跑派发在处理中`；offer/claim/worker 仍为 1，Cycle/generation/claimToken/confirm chain 不变；第一 worker 完成后 handoff=1、chain 清除、Cycle 清理、无 retry，resume 仅 1 次 | `ConfirmGateExternalCycleSingleFlightTest.secondExternalTriggerWhileFirstDispatchPendingReturnsInProgressWithoutReplacingCycleOrWork` |
| `external-cycle-single-flight-exhausted-takeover` | 旧 Cycle 已 exhausted 但未 ending | 反射置旧 Cycle `exhausted=true, ending=false, localSettled=false` 后再次外部触发 | 第二次触发 `SCHEDULED`，替换为新 Cycle 与新 generation，不被 `IN_PROGRESS` 拦截 | `ConfirmGateExternalCycleSingleFlightTest.exhaustedCycleBeforeEndingAllowsNewExternalTriggerToTakeOver` |
| `external-cycle-single-flight-local-settled-takeover` | 旧 Cycle 已 localSettled | 旧 Cycle 本地结算后再次外部触发 | 第二次触发 `SCHEDULED` 并可接管替换 | `ConfirmGateExternalCycleSingleFlightTest.locallySettledCycleCanBeReplacedByNewExternalTrigger` |
| `external-cycle-single-flight-ending-wait` | 旧 Cycle 正在 ending 收尾 | 旧 Cycle `ending=true` 且 `endingDone` 未完成；另一线程触发等待；释放前清 `ending` 并移除旧项 | 等待期间不新建/不替换 Cycle；收尾完成后第二次触发 `SCHEDULED` | `ConfirmGateExternalCycleSingleFlightTest.endingCycleStillWaitsBeforeNewTriggerCanReplaceIt` |
| `external-cycle-single-flight-first-not-accepted` | 第一触发未获 ACCEPTED | 同步 executor 下首触发 resume 返回 `POOL_SATURATED`，随后第二触发返回 `ACCEPTED` | 首触发失败不残留 `IN_PROGRESS` 阻塞；第二触发仍可 `SCHEDULED`，resume 调用 2 次 | `ConfirmGateExternalCycleSingleFlightTest.firstTriggerPoolSaturatedDoesNotLeaveStaleInProgressBlock` |
| `external-cycle-single-flight-different-run` | 其他 run 不受当前 run 活跃 Cycle 影响 | 同 gate 上另一 run 存在活跃派发 Cycle | 不同 run 的外部触发不被 `IN_PROGRESS` 拦截 | `ConfirmGateExternalCycleSingleFlightTest.differentRunIsNotBlockedByActiveCycleOnAnotherRun` |
| `external-cycle-single-flight-concurrent` | 同一 run 并发外部触发 | 8 线程同时触发同一 run | 恰好 1 个 `triggered=true` + 7 个 `IN_PROGRESS`；offer/claim=1、worker=1、Cycle=1 | `ConfirmGateExternalCycleSingleFlightTest.concurrentExternalTriggersOnSameRunOnlyDispatchOne` |

### 18.1 共同证据与 NOT_RUN 口径

- 新测试 RED（旧实现）`Tests run: 7, Failures: 2, Errors: 0, Skipped: 0`：活跃单飞场景第二次触发得到 `QUEUED` 而非 `IN_PROGRESS`，并发场景因替换导致 claim 计数为 0；其余 5 项负向/收尾控制通过。日志 `<LOGIC_ITEMS>/resume-cycle-single-flight/task-1-red.log`。
- GREEN 命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -Dtest=ConfirmGateExternalCycleSingleFlightTest,ConfirmGateLeaseTest,ConfirmGateRecoveryNotificationTest,ResumeDispatchExhaustionEndingTest,RecoveryComponentIntegrationTest test`；结果 `ConfirmGateExternalCycleSingleFlightTest` 7/0、`ConfirmGateLeaseTest` 34/0、`ConfirmGateRecoveryNotificationTest` 5/0、`ResumeDispatchExhaustionEndingTest` 10/0；`RecoveryComponentIntegrationTest` 20 run / 20 skipped（测试假设本机 Redis `127.0.0.1:6391` 可用，当前不可用 ⇒ 全部跳过）。日志 `task-1-green.log`、`task-1-regression.log`、`task-1-surefire-summary.log`。
- 实际编译命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -DskipTests clean compile`，419 个源文件编译，BUILD SUCCESS；日志 `task-1-compile.log`。
- 相邻回归：`ResumeDispatchRetryTest` 26/0、`ConfirmGateRecordLanguageTest` 5/0 通过；`ConfirmGateParkExitRaceTest` 3 run / 2 failures（`aDecisionLandingInsideTheParkExitWindowStillGetsExactlyOneDriver`、`withoutParkTheWaitingThreadKeepsDrivingAndNoResumeIsDispatched`）在隔离 BASE 源码副本上复现完全相同的 2 个失败（日志 `task-1-adjacent.log`、`task-1-parkexit-base-isolated.log`），为与本任务无关的既有失败。
- 进程内共享链证据：`CountingRecoveryWorkQueue` 断言第一触发仅 offer/claim 1 次、仅 1 个 worker；重复触发不增加 offer/claim/worker；第一 worker 仅 handoff 1 次并清理 confirm chain 与 Cycle，无额外 retry；并发 8 触发仅 1 个 worker。真实 Redis 共享链（`RecoveryComponentIntegrationTest`）因 6391 不可用未执行，标 `NOT_RUN`；真实浏览器、真实模型、多实例/跨实例竞争与滚动均 `NOT_RUN`。
- 本任务不包含 Task 2 共享 offer/Lua 改动。

## 19. 工具跳结算显式意图（redis-tool-hop-settlement-fix Task 1）

本节验收 G13 挂起保护下正常工具跳结算的兼容修复：`saveSuspended` 写入的 `SUSPENDED+inFlight` 受保护挂起轮，在同一批工具执行后由显式 `tool-hop-settled` 意图结算回 `RUNNING`；其他批次保留普通写路径。**自动化证据为后端 JUnit/Maven、真实 Redis 临时键 EVAL 与编译；真实浏览器/真实模型只读工具调用由后续统一执行，当前 `NOT_RUN`。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `tool-hop-settled-current-batch` | 同一批工具跳合法结算 | 非 budgetArmed 批：准备期 `saveSuspended(SUSPENDED+当前批 inFlight)` → 工具执行 → 结算；无租约与持租两分支 | 专用写仅当状态键与快照均 `SUSPENDED`、合法非空 `inFlight` 的 toolCallId 与当前结算批次逐项同序等长匹配、目标 `RUNNING` 时放行；快照转 `RUNNING`、`inFlight=[]`、round+1、状态键同步 `RUNNING`；不抛 `StreamViolationException` | `SpToolCallingManagerRecoveryTest.matchedToolHopSettlesSaveSuspendedBatchBackToRunning`；`RunStoreTerminalGuardTest.toolHopSettledIntentAllowsExactOrderedInFlightMatchWithoutLease`、`...UnderLease` |
| `tool-hop-settled-mismatch-refused` | 旧/缺失/额外/乱序/空期望列表与非 RUNNING 目标（FAILED/CANCELLED）拒绝 | 受保护挂起轮 `inFlight=[call-1,call-2]`；期望列表分别旧 ID、缺失、额外、乱序、空白/空列表；目标错配 FAILED 与 CANCELLED（含无租约、持租与 InMemory 入口） | 全部返回 `false`，快照/状态键/fence 不变；`CANCELLED` 目标不得走通用取消写绕过目标绑定；普通 `save`/`isStatusSavedUnlessCancelled` 写 `RUNNING` 仍被拒（无 bypass） | `RunStoreTerminalGuardTest.toolHopSettledIntentAllowsExactOrderedInFlightMatchWithoutLease`、`...UnderLease`、`inMemoryToolHopSettledIntentMatchesOrderedInFlight`（CANCELLED 负例）；`SpToolCallingManagerRecoveryTest.settledToolHopCannotOverwriteSuspendedToolRound`；返修 RED/GREEN 日志 `<LOGIC_ITEMS>/redis-tool-hop-settlement-fix/fix-red-cancelled.log`、`fix-green-cancelled-focused.log` |
| `tool-hop-settled-illegal-source` | 空/非法来源、取消与 stale fence 拒绝 | 状态键/快照缺失、坏 JSON、顶层数组、空/缺省/对象/标量 `inFlightToolCalls`、非法条目的 toolCallId（空/缺失/非字符串/非对象）、状态键非 SUSPENDED、快照非 SUSPENDED、状态键缺失、`CANCELLED` 状态键、`cancelled=true` 快照；持租 fence 被推进到更高 epoch | 一律返回 `false` 且快照/状态键/fence 不变；取消优先与陈旧 fence 语义保持 | `RunStoreTerminalGuardTest.toolHopSettledIntentRejectsIllegalSourcesWithoutLease`、`...UnderLease`、`...UnderLease` 中 fence 5 > epoch 1 拒写 |
| `tool-hop-settled-ordinary-batches` | 非挂起正常批次保留普通写+复读 | `budgetArmed` 批（跳过 `saveSuspended`，权威源 `RUNNING+空 inFlight`）；全部条目预检失败导致 `state.suspended` 为空（无 `saveSuspended`）；普通 `RUNNING+空 inFlight` 批次 | 仍按原普通 `save` + 写后复读成功结算：`RUNNING`、`inFlight=[]`、round+1；不因工具跳分流误拒 | `SpToolCallingManagerRecoveryTest.budgetArmedToolHopSettlesThroughOrdinarySave`、`noSuspendedBatchToolHopSettlesThroughOrdinarySave` |
| `tool-hop-settled-in-memory` | 进程内替身同语义 | `InMemoryRunStore` 受保护挂起轮、匹配/不匹配/取消/非挂起源 | 匹配放行转 `RUNNING`；不匹配/空/空白/错配目标/RUNNING 源拒绝并保持 `SUSPENDED`；普通写无 bypass | `RunStoreTerminalGuardTest.inMemoryToolHopSettledIntentMatchesOrderedInFlight` |
| `tool-hop-settled-real-redis` | 真实 Redis 两脚本 EVAL 矩阵 | 本机 127.0.0.1:6379（`PING` 成功才运行），唯一临时键 `g13:t2:final:<uuid>:*`；无租约与持租脚本覆盖匹配放行、旧/缺失/额外/乱序/空/缺参/错配目标 FAILED 与 `tool-hop-target-cancelled`/空 inFlight/非挂起/取消/非法条目/坏 JSON | 两个生产 Lua 脚本仅匹配绑定放行并推进 fence，其余返回 0 且快照/状态键/fence 不变；执行后删除临时键并断言不存在 | `RunStoreTerminalGuardTest.productionLuaScriptsExecuteExpectedShapeMatrixWhenLocalRedisAvailable`（`task-1-green-focused.log` 及返修 `fix-green-targeted.log` RunStoreTerminalGuardTest 50/0，`Skipped: 0`） |
| `tool-hop-settled-real-browser` | 真实模型只读工具后无拒写/额外模型恢复 | 部署后执行真实模型 `list_config_defs`/`check_job_status`/`get_workspace_state` | 无 `RUNNING refused snapshot write`、无 `Aggregation Error`、无重复恢复或额外模型请求 | **NOT_RUN**（由后续统一真实服务/浏览器验收执行） |

### 19.1 共同证据与 NOT_RUN 口径

- RED（行为，不引用新接口）：`task-1-red.log` — `SpToolCallingManagerRecoveryTest.matchedToolHopSettlesSaveSuspendedBatchBackToRunning` 通过现有 `executeToolCalls` 走 `saveSuspended → 工具结算`，旧实现抛 `StreamViolationException: Tool executed, but snapshot sequence advancement/run state is unconfirmed`；`RunStoreTerminalGuardTest.ordinaryRunWriteStillRefusesMatchingSuspendedToolHopBatch` 证明既有普通 RUNNING 写被拒（此项作为对照通过）。
- GREEN：`task-1-green-pair.log` 2/0；`task-1-green-focused.log` 共 60 run / 1 failure（`SpToolCallingManagerRecoveryTest` 10 run / 1F 为 BASE 既有基线 `missingSnapshotIsRecoveredFromEnvelopeAndDangerToolWaitsForApproval`：`seedSnapshot` 未设置租户/用户身份，`ToolExecutionEnvelope.fromSnapshot` 返回 null，基线对照 `<LOGIC_ITEMS>/redis-suspended-read-guard/delivery-evidence/task-2-baseline.log:74-79,6829-6836`，与本改动无关；`RunStoreTerminalGuardTest` 50/0，含真实 Redis EVAL、`Skipped: 0`）。返修后 `fix-green-targeted.log`：同样 `RunStoreTerminalGuardTest` 50/0（含新增 `tool-hop-target-cancelled` 行，Skipped: 0）、`SpToolCallingManagerRecoveryTest` 10/1（同一 `missingSnapshotIsRecovered...`），合计 60/1；定向 RED `fix-red-cancelled.log` 3 run / 2F（无租约、持租 CANCELLED 目标绕过，InMemory 对照通过），定向 GREEN `fix-green-cancelled-focused.log` 3/0。
- 相关回归：`task-1-green-related.log` 157 run / 2 failures / 1 error — 失败为 `ResumeKindApprovalTest`（3 run / 1F / 1E，旧文案断言与缺身份夹具；本批未改该类，未做独立 BASE 对照，**BASE 未证实**）与有基线对照的 `missingSnapshotIsRecovered...`；其余 8 类全部通过（`SpToolCallingManagerHostStartCallbackTest` 37/0、`RetryWithSuspendedToolRoundTest` 23/0、`MultiCardParkResumeTest` 10/0、`ResumeContextCompactionTest` 7/0、`ResumeContextRefreshTest` 7/0、`ResumeEnvelopeShapeTest` 4/0、`RunStoreTerminalCancellationTest` 6/0、`RunStoreTerminalGuardTest` 50/0）。`SpToolCallingManagerTurnBudgetTest` 另行试跑（`task-1-green-related-with-turnbudget.log`）为 36 run / 6F / 29E（整份日志 193/8F/30E，`:6507`），细分：33 个 `No ToolCallback found for tool name: list_tasks`、1 个 `inRoundClearBaselineUsesThisRoundsRequestPrefixNotStaleState` NPE（`ToolCallback.getToolMetadata() == null`，`:2161-2169`）、1 个 `inRoundClearRewritesTheUsageBaselineSoTheNextRoundIsNotHysteresisLocked` 断言失败（`expected hysteresis_locked but was summary_unavailable`，`:2200-2205`）；三类均未做独立 BASE 对照，**BASE 未证实**，不统称单一原因或既有失败。
- 编译：`task-1-compile.log` 及返修 `fix-compile.log` — `Compiling 419 source files with javac [debug parameters release 21] to target\\classes`，`BUILD SUCCESS`；命令 `mvn -o -s maven-settings.xml -DskipTests clean compile`。
- RED 约束：新接口 `isToolHopSettledSavedUnlessCancelled` 的匹配/非法源用例只在实现后作为 GREEN 契约；行为 RED 仅由既有 `executeToolCalls` 工具跳与既有 `save` 写口取得。
- 真实浏览器/真实模型与真实 Redis Cluster/多实例：`NOT_RUN`。

## 20. 复核受理后当前导入向导同步（review-task-refresh）

本节验收“导入任务预检通过 → AI 提交复核 → 选择审核人并提交”后，**不刷新整页**即由当前导入向导只读刷新权威任务并进入复核确认（REVIEW）步骤。**实际证据为前端 Vitest、`npm run build` 与真实模型/真实浏览器验收；后端未改动，未执行后端测试。** 设计口径：store 只在 `ASSIGN_REVIEWER` 表单被后端受理（正常 / 409 重复受理 / 停止轮已受理）后调用一次 `import.syncReview` 页面能力，成功静默；页面能力先核对任务号再调用一次既有 `refreshTaskSnapshot` 只读刷新；失败仅在原会话、原身份、原任务仍是当前现场时显示一条中性提示“复核已提交，页面状态暂未更新”。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `review-sync-accepted-once` | 复核人表单正常受理 | `purpose=ASSIGN_REVIEWER`，`frontend-tool-result` 返回 `{accepted:true}`；注册 `import.syncReview` spy；工作区任务 3 | handler 恰调用 1 次，仅传 `{taskId:'3', toolCallId:'gf-review-1'}`；表单 `submitted`、提交值保留、无通知、无 warning | `frontend/tests/assign-reviewer-form.spec.ts`；`logs/task-1-green-focused-final.log` |
| `review-sync-duplicate-once` | 409 重复受理（他端先提交） | `DUPLICATE_TOOL_CALL_ID` + 响应体 `{status:'FRONTEND_RESULT'}`；预置先到 `submittedValues`（复核人 103） | handler 恰调用 1 次；先到值不被本地值覆盖；部分 `succeeded` / `requiresAction=false`；表单 `submitted`；既有通知 `ai.notice.toolAlreadySubmitted` 保留 | 同上 |
| `review-sync-stopped-round` | 停止轮已受理 | `frontend-tool-result` 挂起期间调用 `stop()` 后回包 `{accepted:true}` | 不被活动轮次守卫拦截：handler 恰调用 1 次；表单保持已提交快照、无通知 | 同上 |
| `review-sync-handler-missing` | 无导入向导可刷新 | 注销 `import.syncReview` | 静默结束：不提示、不补试，表单已提交 | 同上 |
| `review-sync-failure-warning-once` | 同步未完成（返回 `{ok:false}` / 抛错） | handler 返回 `{ok:false,reason}` 或 reject | 恰调用 1 次；仅在原现场发 1 次 warning `ai.notice.reviewSyncPending`（“复核已提交，页面状态暂未更新”）；表单结局、提交值、草稿、队列收尾不变；异常经既有日志记录 | 同上 |
| `review-sync-failure-switched-context` | 失败时已切换现场 | handler 挂起期间切工作区任务到 4 / 切 `sessionId` | 恰调用 1 次；新现场无警告、`notice=null` | 同上 |
| `review-sync-negative-controls` | 非受理路径不触发 | 普通 `SELECT_DEFINITIONS` 表单成功；业务拒绝；410 会话过期；503 结果未知 | handler 调用次数为 0 | 同上 |
| `import-sync-review-view` | 向导 handler 行为 | 挂载导入向导（任务 3 初始 PRECHECK）；handler 入参 `{taskId,toolCallId}` | 权威任务 `REVIEW/PENDING_REVIEW`：`getTask` 1 次、`stepIndex=2`、`workspace.step=REVIEW`、任务复核状态更新、返回说明字符串；任务号不匹配不发请求并返回 `{ok:false}`；刷新途中切任务迟到回包不写新任务（`{ok:false}`）；读取失败 / 权威步骤非 REVIEW 返回 `{ok:false}` 不切步；卸载注销 handler | `frontend/tests/import-review-sync.spec.ts`；同上日志 |
| `review-sync-real-browser-main` | 真实模型/浏览器主场景 | 真实 DeepSeek（`deepseek-flash`）创建 IMPORT 任务 → 选择卡提交 → 上传 `MERP_HTAX_SS_115.xlsx` → 预检作业 COMPLETED/errorCount=0 → 发送“提交复核。” → 选复核人 102 提交 | 提交 200 `FRONTEND_RESULT`（`resumeOutcome:SCHEDULED`）；**不刷新整页**约 203ms 内 `import-review-step` 可见、“等待 复核人02 复核”、`review-decision-panel` 可见、“下一步”按钮消失、无重复复核弹窗、无 warning；`workspace.step=REVIEW`、`taskId=770`；任务 API `currentStep=REVIEW / reviewStatus=PENDING_REVIEW / reviewerId=102`；无 error 卡、console/page error 0；普通选择卡提交后未跳 REVIEW、预检前仍显示“下一步”（对照） | 任务 #770；`<LOGIC_ITEMS>/review-task-refresh/runtime/main/result.json`（14/14 checks PASS）与 `screenshots/` |
| `review-sync-real-browser-refresh` | 刷新页面后提交 | 复核表单出现后先 `reload`，确认表单恢复（`select` 与 `gf-submit` 可见）再选 102 提交 | 刷新恢复后提交 200 受理；不再整页刷新约 171ms 内进入复核确认，其余断言同主场景；无 warning | 任务 #771；`<LOGIC_ITEMS>/review-task-refresh/runtime/refresh/result.json`（15/15 PASS） |
| `review-sync-real-browser-switch` | 提交后立即切任务 | 延迟任务 772 的 `GET /api/tasks/772`（同步请求在途），提交复核人后立即经 SPA 路由切到任务 #769（PRECHECK） | 任务 772 后端落 `REVIEW/PENDING_REVIEW/102`；界面停留在任务 769 `PRECHECK`、复核步骤不可见、无“页面状态暂未更新”警告；任务 769 步骤不变、无整页刷新；无 error 卡/console/page error | 任务 #772 → #769；`<LOGIC_ITEMS>/review-task-refresh/runtime/switch/result.json`（11/11 PASS） |

### 20.1 共同证据与 NOT_RUN 口径

- RED：实现前 `npx vitest run tests/assign-reviewer-form.spec.ts` → `Tests 7 failed | 21 passed (28)`（正常/重复/停止轮/两种失败 warning/切任务/切会话 7 条失败；负向控制与既有 16 条通过），日志 `<LOGIC_ITEMS>/review-task-refresh/logs/task-1-red-store.log`；`npx vitest run tests/import-review-sync.spec.ts` → `Tests 6 failed (6)`（handler 未注册），日志 `task-1-red-view.log`。
- GREEN：`npx vitest run tests/assign-reviewer-form.spec.ts tests/import-review-sync.spec.ts tests/import-sync-job.spec.ts` → `Test Files 3 passed (3)`、`Tests 38 passed (38)`（最终文件复跑 `task-1-green-focused-final.log`，初跑 `task-1-green-focused.log`）。
- 构建：`cd frontend && npm run build`（`vue-tsc --noEmit && node scripts/build.mjs`）exit 0（`task-1-build-final.log`，初跑 `task-1-build.log`）；`npx eslint` 改动源文件 0 error（`task-1-lint.log`；两测试文件不在 eslint 配置范围，仅提示 ignored）。
- 相关回归：13 个前端 spec 合并执行 `Tests 11 failed | 128 passed (139)`（`task-1-regression-related.log`）；11 个失败全部为 `ai-start-job-sync.spec.ts`(3) 与 `export-selection-save-ordering.spec.ts`(8) 的既有基线失败，已在干净 BASE 主仓（HEAD `00ea21bf`）单独复跑得到完全相同的 11 个失败（`task-1-baseline-related-check.log`），与本次改动无关。
- 真实验收环境：worktree `backend/target/config-mgr.jar`（sha256 `e1c85120971fda3e1901e623d12f8ae7cc6414011886e0020de8d607ba4c0519`，`mvn -o -q -s maven-settings.xml -DskipTests package` exit 0），固定 htax DB `<REPO>/backend/data/config_mgr_db_htax_20261203_0021_v1`、端口 8081；前端 `npm run dev -- --host 0.0.0.0 --port 5202`。后端日志 `<LOGIC_ITEMS>/review-task-refresh/runtime/logs/backend-final-regression.log`：默认 profile、指定 htax JDBC URL、`Successfully validated 12 migrations`、`Tomcat started on port 8081`、`Started ConfigMgrApplication`、`AI provider runtime assembled provider=deepseek model=deepseek-flash`；ERROR 0、WARN 36（`ResumeNotifyListener` 24 条 `resume notify unsubscribe not confirmed` 与 `TranscriptEntries` 12 条 `transcript tool result is not a complete JSON document`，均为 BASE 既有路径告警，与本次前端改动无关；分析见 `runtime/logs/backend-analysis.txt`）；健康检查 `available:true / code:AI_AVAILABLE / model:deepseek-flash / keyRef:ENV / redis.available:true`（`runtime/logs/health.json`），前端与 `/api/ai/tools` 代理均 200。
- 真实验收过程中首轮脚本因等待旧版固定收尾文案超时（当前 BASE `start_precheck` 后模型为普通总结文案，预检作业 #609 已真实 COMPLETED/errorCount=0），改为等待环形结束 + 预检作业完成后重跑通过；首轮残留证据隔离在 `runtime/main-first-attempt/`。
- 清理：`<LOGIC_ITEMS>/review-task-refresh/runtime/logs/cleanup.txt` 记录 `TaskStop` 后端（Java PID 34376）与前端（残留 Vite node PID 28444 已 `taskkill /F`）、临时 `frontend/node_modules` junction 与 `frontend/dist` 删除（主仓 `node_modules` 完好）、8081/5202 最终 `NO_LISTENERS`；未触碰主仓、固定收尾 worktree 与并行任务的服务。
- NOT_RUN：停止轮已受理在真实浏览器中的注入验证（仅 Vitest 覆盖）；真实浏览器中英文切换文案核验（仅 zh-CN 实测，en-US 键已同步）；后端未改动故未执行后端测试；全量前端测试未整体运行（仅聚焦 + 相关回归，既有基线失败不属本次范围）。

## 21. AI 空态快捷操作 A 组图标（quick-action-icon-a）

本节验收 AI 面板空态快捷操作由文本符号替换为用户选定的 A 组 `@element-plus/icons-vue` 图标：`listDefs=Search`、`createTask=Upload`（导出送出系统）、`createImportTask=Download`（导入带入系统）、`knowledgeQa=ChatDotRound`；保留原 26×26 浅蓝图标容器与 16×16 SVG，不改文案、顺序、回填不发送、覆盖确认、可用性闸或其他 UI。**实际证据为前端 Vitest、`npm run build` 与真实浏览器验收；未执行真实模型对话、后端测试与全量前端测试。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `quick-action-icon-a-component-mapping` | 各 chip 图标组件与尺寸 | 空态渲染 `suggestion-chip`（`listDefs/createTask/createImportTask/knowledgeQa`） | 各 chip 内 `findAllComponents` 对预期组件严格恰 1 次、其余三项 0 次；图标容器 26×26 且文本为空；SVG 16×16、`viewBox=0 0 1024 1024`；顺序与 `aria-label` 不变 | `frontend/tests/ai-followup-suggestions.spec.ts`（“空态 chips 使用 A 组 Element Plus 图标组件…”）；真实浏览器 25/25 项检查通过 |
| `quick-action-icon-a-import-direction` | 导入/导出方向 | IMPORT 用例点击 `createImportTask`；真实浏览器核对导出与导入 SVG 路径 | `createImportTask` 恰含 `Download` 组件（向下箭头落入托盘，带入系统）；`createTask` 恰含 `Upload` 组件（向上箭头离开托盘，送出系统）；两者路径互斥 | `frontend/tests/ai-followup-suggestions.spec.ts`（IMPORT/导出对照）；`runtime/real-browser-result.json` 的 `export-uses-upload-path`、`import-uses-download-path` |
| `quick-action-icon-a-backfill-controls` | 四项回填不发送与 knowledgeQa 控制 | 空草稿依次点击四项 chips | 分别回填 `列出全部配置定义`、`创建导出配置任务`、`创建导入配置任务`、`知识库里有哪些内容？给我举3个例子`；`api.chat` 不调用；无覆盖弹窗 | `frontend/tests/ai-followup-suggestions.spec.ts` 四条回填用例；真实浏览器 `fill-*` 与 `no-chat-request-during-fills` |
| `quick-action-icon-a-overwrite-cancel` | 覆盖取消与既有交互回归 | 草稿输入 `保留的原始草稿-不覆盖` 后点击 IMPORT chip 并取消；运行既有编辑/快捷消息覆盖确认 spec | 弹出“覆盖输入/输入框已有内容…”；取消后原草稿不变且无 chat 请求；既有覆盖取消/确认语义不变 | 真实浏览器 `overwrite-*` 三项检查；`frontend/tests/ai-panel-edit-copy-only-20261030.spec.ts` 7/7 通过 |
| `quick-action-icon-a-narrow-layout` | 窄栏面板与图标尺寸 | 真实浏览器 360/900、320/900 视口 | 面板与空态卡片无横向溢出、四个 chip 不溢出；图标仍 16×16、容器 26×26、按钮目标 ≥44px；截图留档 | `runtime/real-browser-result.json` `narrow-360/320-*`；`runtime/screenshots/05-narrow-360.png`、`05-narrow-320.png` |

### 21.1 共同证据与 NOT_RUN 口径

- RED/GREEN（worktree `frontend`）：RED `npx vitest run tests/ai-followup-suggestions.spec.ts` → `2 failed | 5 passed (7)`（IMPORT 组件断言与四 chip 组件断言失败；既有回填控制与顺序/U3 通过），日志 `<LOGIC_ITEMS>/quick-action-icon-a/logs/task-1-red.log`；GREEN 同命令 → `7 passed (7)`（`task-1-green-focused.log`）。
- 三个目标 spec：`npx vitest run tests/ai-followup-suggestions.spec.ts tests/overdesign-removal-surface.spec.ts tests/ai-panel-edit-copy-only-20261030.spec.ts` → `Test Files 3 passed (3)`、`Tests 25 passed (25)`（7+11+7），日志 `task-1-green-three-specs.log`。
- 构建：`cd frontend && npm run build`（`vue-tsc --noEmit && node scripts/build.mjs`）exit 0，`✓ 3307 modules transformed`、`✓ built in 39.70s`，日志 `task-1-build.log`。
- 真实浏览器：Playwright Chromium（headless）访问 worktree 前端 5202 + worktree 后端 8081（固定 htax DB、默认 profile、12 migrations、`deepseek-flash`、`keyRef=ENV`、`redis.available=true`），25/25 项检查通过、`failed:[]`、console/page error 0；`<LOGIC_ITEMS>/quick-action-icon-a/runtime/real-browser-result.json`、`real-browser-run.log`、`screenshots/01-empty-state-a-icons.png`、`02-after-import-backfill.png`、`03-overwrite-dialog.png`、`04-after-cancel.png`、`05-narrow-360.png`、`05-narrow-320.png`。
- 真实页面 360/320 整页文档因既有任务中心表格/头部存在横向滚动，非 AI 面板或本次图标改动；窄栏断言仅针对 AI 面板、空态卡片与 chips（面板/卡片/四个 chip 均无溢出）。
- 清理：后端任务 `bash-meqyy057` 与前端任务 `bash-7lgqapdu` 已 `TaskStop`，残留 Vite PID 35652 终止，临时 `frontend/node_modules` junction 与 `frontend/dist` 删除，8081/5202 最终 `NO_LISTENERS`（`logs/cleanup.txt`）。
- NOT_RUN：真实模型对话（本任务只验证静态图标与回填/覆盖交互，未发起 chat）、后端测试（无后端源码改动）、全量前端测试、英文界面、Firefox/Safari 与真实触屏设备；`docs/delivery/development-standards-review.json` 与提交/推送留待独立审查、K3.1 Pro 终审后的提交期。
- 同步说明：本批提交前 main 已前移至 `7548f564`（含 §19 工具跳结算、§20 review-task-refresh），本节顺延为 §21，生产/测试文件改动与既有文档内容均保留。

## 22. 跨实例外部 CONFIRM_RETRY offer 原子防覆盖（resume-cycle-single-flight Task 2）

本节验收 `RecoveryWorkQueue.offerExternalConfirmCycle` 与 `RecoveryWorkStore.PER_RUN_OFFER_SCRIPT` 的同槽活跃 claim 保护：仅接受 CONFIRM_RETRY；目标链已存在且 `claimUntil > now` 时原子返回 `IN_PROGRESS`，不写 payload/generation/revision/due；无有效 claim 的延迟 retry 链仍可替换、过期 claim 仍可接管、其它链不变。**真实 Redis 双 ConfirmGate 证据使用本机 `127.0.0.1:6379` 数据库 15（测试参数 `-Dtest.redis.port=6379`）；真实模型浏览器 3 轮验收见 22.1；真实多进程滚动与网络分区均 `NOT_RUN`。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `external-confirm-cross-instance-in-progress` | 两个独立 ConfirmGate 共享真实 Redis，A worker 阻塞期间 B 重复触发 | A 派发并阻塞在 `ResumeService.resume`；B 外部触发同 run；A 完成后 B 再合法触发 | B 第一次 `triggered=false, outcome=IN_PROGRESS, detail=已有续跑派发在处理中`；共享 confirm payload/generation/revision 不变；B 不新增 claim/executor；A ACCEPTED 只 handoff 一次且 applied、链与 due/payload/claim/ready/index 清理、无 retry；A 完成后 B 再触发 `SCHEDULED` 并产生新链 | `RecoveryComponentIntegrationTest.crossInstanceExternalTriggerWhileWorkerBlockedReturnsInProgressAndKeepsSharedConfirmChain`（真实 Redis 6379） |
| `external-confirm-delayed-retry-replace` | 已有但未 claim 的延迟 retry 链仍可替换 | 真实 Redis 预置 due 未来的 confirm 链且无活跃 claim，Gate 外部触发 | 外部新周期 `SCHEDULED`，generation/cycleId 更新，revision 递增为 2，新 claim 建立并派发 executor | `RecoveryComponentIntegrationTest.delayedConfirmRetryChainWithoutActiveClaimCanStillBeReplacedByExternalTrigger` |
| `external-confirm-expired-claim-takeover` | claim 过期可接管 | 真实 Redis 已有 confirm 链与 claim，随后将 `claimUntil` 置为过去，Gate 外部触发 | 外部新周期 `SCHEDULED`，generation/cycleId 更新，新 claim epoch 大于旧 epoch，派发 executor | `RecoveryComponentIntegrationTest.expiredConfirmClaimCanBeTakenOverByExternalTrigger` |
| `external-confirm-other-chains-unchanged` | 活跃 confirm claim 下其它链与重试不受影响 | 真实 Redis 活跃 claim + 同 run 另一 park 链；外部触发被 `IN_PROGRESS` 拦截；随后普通 `offer` 新增另一 park 链 | confirm payload/generation/revision 不变，park 链 payload/generation/revision 不变且仍存在，旧 claim 仍可通过 `isClaimVerified`；普通 offer 新 park 链仍被接受且 confirm 不变 | `RecoveryComponentIntegrationTest.activeConfirmClaimGuardLeavesOtherChainsAndTheirRevisionsUnchanged` |
| `external-confirm-ready-reserve-rollback` | `IN_PROGRESS` 下 ready reserve 与 work index 前置写入回滚 | 注入 store 在 guard 模式下返回 `IN_PROGRESS`，目标 run 无既有工作 | 返回 `IN_PROGRESS` 且 `isAccepted=false`；payload/due/claim 键不存在，ready 与 work index 成员均回滚清除，store 收到 guard=true 与非零 nowMs | `RecoveryComponentIntegrationTest.externalConfirmOfferInProgressRollsBackReservedReadyMemberAndLeavesNoPhantomWork` |
| `external-confirm-reject-non-confirm` | 仅接受 CONFIRM_RETRY | 真实 Redis 对 park 链调用 `offerExternalConfirmCycle` | 返回 `REJECTED_INVALID` 且 `isAccepted=false`；不写任何 work 键或 ready/index 成员 | `RecoveryComponentIntegrationTest.externalConfirmOfferRejectsNonConfirmChainWithoutReservingReadyOrWritingWork` |
| `external-confirm-test-queue-active-claim` | 测试替身与真实活跃 claim 语义同步 | `TestRecoveryWorkQueue` 上先 offer/claim，再外部 offer 新 confirm 链；随后释放 claim 再 offer | 活跃 claim 期间返回 `IN_PROGRESS` 且原 generation/cycleId 保留；非 CONFIRM_RETRY 返回 `REJECTED_INVALID`；释放 claim 后同一外部 offer 成功替换 | `ConfirmGateExternalCycleSingleFlightTest.externalConfirmOfferOnTestQueueReturnsInProgressOnlyWhileClaimActive` |
| `external-confirm-real-browser-nav-review` | 真实模型/浏览器两轮 `navigate_to → start_review → 提交` | 真实前端 5202 + 后端 8081（htax DB、`deepseek-flash`、`keyRef=ENV`）；AI 全链创建 IMPORT 任务、选择 115、上传 115 文件、`start_precheck` 完成（errorCount 0），发送“请先调用 navigate_to 打开导入页当前任务，然后再提交复核。” | 复核轮真实调用 `navigate_to → start_review` 并挂复核表单；选 102 提交后 `frontend-tool-result` 200 `resumeTriggered=true, resumeOutcome=SCHEDULED`；提交后该 review run 仅 1 次有效续跑 `turn_start` 且 `AI turn end terminal=done`；无 `STALE_RETRY_CYCLE`/`stale resume outcome ignored`/`bounded retry`/error 帧/上游 400；任务 `COMPLETED/currentStep=REVIEW/PENDING_REVIEW/102` | 任务 #803、#805（会话 `1798259514265`、`1798259624882`；review run `df652284…`、`b5f94f38…`；precheck #643/#645）；结果 `<LOGIC_ITEMS>/resume-cycle-single-flight/task-2-runtime/round1/fullflow-result.json`、`round3/fullflow-result.json`；后端日志 `task-2-runtime/backend.log` |
| `external-confirm-real-browser-ordinary-control` | 普通表单/预检对照（未要求 navigate_to） | 同上全链；复核轮发送“请导航到导入页，然后提交复核。” | 真实调用 `start_review`（复核轮未调用 `navigate_to`）并挂复核表单；选 102 提交后 200 `SCHEDULED`；无 stale/bounded retry/error 帧/400；任务 `COMPLETED/REVIEW/PENDING_REVIEW/102`；提交后仅 1 次有效续跑 `turn_start` | 任务 #804（会话 `1798259574457`；review run `e107dabf…`；precheck #644）；结果 `round2/fullflow-result.json` |

### 22.1 共同证据与 NOT_RUN 口径

- RED（真实 Redis 6379，旧实现）：`Tests run: 4, Failures: 2, Errors: 0, Skipped: 0`；`crossInstanceExternalTriggerWhileWorkerBlockedReturnsInProgressAndKeepsSharedConfirmChain` 复现共享 generation 被 B 覆盖（旧 generation 与新 generation 不等），`activeConfirmClaimGuardLeavesOtherChainsAndTheirRevisionsUnchanged` 得到 `QUEUED` 而非 `IN_PROGRESS`；两条控制（延迟 retry 替换、claim 过期接管）通过。日志 `<LOGIC_ITEMS>/resume-cycle-single-flight/task-2-red.log`。
- GREEN 聚焦（真实 Redis 6379）：`RecoveryComponentIntegrationTest` 7/0（6 个新用例 + 适配新入口 spy 的 `externalTriggerCancelsFreshConfirmChainWhenSnapshotTurnsTerminalAfterOffer`）、`ConfirmGateExternalCycleSingleFlightTest` 8/0、`ConfirmGateRecoveryNotificationTest` 5/0、`ResumeDispatchExhaustionEndingTest` 10/0、`RecoveryResultJsonProjectionTest` 5/0，合计 35/0/0/0；日志 `task-2-green.log`。
- 机械适配后相关回归（`task-2-regression-after-adapt.log`）：`ConfirmGateLeaseTest` 34/0（第二 Gate 改用独立 runId 保留 `EXECUTOR_SATURATED` 断言）、`RecoveryWorkQueueLanguageDefaultTest` 13/0（spy 桩同步到 `offerExternalConfirmCycle` 并验证新入口调用），连同上述 7+8+5+10+5 共 82 run / 0 failures / 0 errors / 0 skipped。
- 实际编译：`mvn -o -s maven-settings.xml -DskipTests clean compile` → 419 个源文件编译、`BUILD SUCCESS`；日志 `task-2-compile-after-adapt.log`。
- BASE 既有失败单独对照（真实 Redis 6379，隔离 BASE 副本复现同计数）：`RecoveryComponentIntegrationTest` 全类当前 26 run / 11 failures（BASE 20 run / 11 failures，本批新增 6 项均通过）；`RecoveryWorkQueueRedisIntegrationTest` 当前 25 run / 9 failures（BASE 25 run / 9 failures）；均为既有真实 Redis 夹具失败（handler 使用的 Redis `RunStore` 与测试 `InMemoryRunStore` 快照不一致），日志 `task-2-base-regression-isolated.log`、`task-2-baseline-classes-after-adapt.log`。
- 真实模型/浏览器（3 轮，真实前端 5202 + 后端 8081 worktree 构建 jar sha256 `a834e624…`，固定 htax DB、`deepseek-flash`、`keyRef=ENV`、`redis.available=true`）：
  - 第 1/3 轮（任务 #803/#805）复核轮真实调用 `navigate_to → start_review`，第 2 轮（任务 #804）为普通表单/预检对照（复核轮仅 `start_review`，未调用 `navigate_to`）；三轮均包含选择配置卡、上传 `MERP_HTAX_SS_115.xlsx`、预检完成（作业 #643/#644/#645，errorCount=0）。
  - 三轮复核提交响应均 `200 accepted:true, resumeTriggered:true, resumeOutcome:"SCHEDULED"`；无 `STALE_RETRY_CYCLE`、无 `stale resume outcome ignored`、无 `bounded retry`、无 error 帧、无上游 400；浏览器 console/page/http errors 均为 0；任务均落库 `currentStep=REVIEW, reviewStatus=PENDING_REVIEW, reviewerId=102`。
  - 有效 `turn_start`：第 1/3 轮各 3 次（复核提问首轮、navigate_to 回灌续跑、复核提交续跑），第 2 轮 2 次（复核提问首轮、复核提交续跑）；每次动作恰好一次，提交后续跑各 1 次并 `AI turn end terminal=done`。
  - 日志统计：backend 日志 ERROR=0、WARN=48（仅既有 `resume notify unsubscribe not confirmed` 与 `transcript tool result is not a complete JSON document`）；日志 `task-2-runtime/backend.log`、`round1/2/3/fullflow-result.json`、`round1/2/3-run.log`。
- 未执行/边界：真实多进程滚动部署、网络分区、Redis 主从/Cluster 切换、`start_export` 与 `start_review` 其它负例矩阵均 `NOT_RUN`；受控双实例三项时序（A 阻塞 B 重复触发、A 完成后合法后续触发、claim 过期接管）由真实 Redis 双 ConfirmGate 自动化覆盖。服务进程与临时主仓 jar 已清理，8081/5202 无监听。
- 本任务不修改 Task 1 单飞语义、不修改 `ResumeService.resuming`、租约/fence、其它链 offer 语义或前端。
- 同步说明：本批提交前 main 已前移至 `ebb9806b`（含 §19 工具跳结算、§20 review-task-refresh、§21 quick-action-icon-a），本节由原 §19/§19.1 顺延为 §22/§22.1，生产/测试文件与双方文档内容均保留。

## 23. 宿主表单合成 assistant 不再复制模型正文与推理（transcript-terminal-integrity Task 1）

本节验收 `HostForm.withHostFormAssistant` 生成的宿主合成 assistant 固定空正文，携带本次宿主工具调用、`toolCallStates` 及 DeepSeek thinking-mode 回放必需的 `reasoningContent + ReasoningOrigin.KEY_PROVIDER_ID/KEY_MODEL_ID`，不复制其他不透明扩展键；模型原 assistant 正文与完整 metadata 仍在原 assistant 及 `saveSuspended` 字段保真。**协议层允许模型与宿主两条工具 assistant 同源回放 reasoning；`/history` 与前端展示只保留一次正文/思考。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `host-assistant-explicit-content-fidelity` | 显式正文入口保真与宿主空正文 | 模型 assistant 含非空正文、非空 `reasoningContent`、非空白 String `ReasoningOrigin` 两键与不透明扩展键；走 `shouldParkAll(..., assistantContent, assistantMetadata)`；随后续跑 | `saveSuspended.assistantContent/assistantMetadata` 等于原值；历史保留模型/宿主两对完整工具消息；正文仅模型一次；协议层模型与宿主两条 assistant 均带同源 reasoningContent/origin；宿主正文为空、含自身 toolCallStates、不复制 `vendorOpaqueField` 等扩展键 | `HostFormParkAllTest.explicitAssistantContentIsPreservedWhileHostAssistantStaysBlank`；`task-1-rev-green-batch.log` |
| `host-assistant-snapshot-content-fidelity` | 快照沿用入口保真与宿主空正文 | 快照已存非空 `assistantContent`/`assistantMetadata`；走无显式正文入口 | 原值沿用到 `saveSuspended`；宿主 assistant 仍空正文、携带 toolCallStates 与同源 reasoning/origin，不复制扩展键 | `HostFormParkAllTest.snapshotAssistantContentIsPreservedWhileHostAssistantStaysBlank` |
| `review-handoff-mixed-assistant-split` | 首轮复核交棒混合历史 | `start_review` 模型 assistant 带正文件、非空推理、String 来源与扩展键；宿主挂 `generative_form` 复核卡 | 抛出 `RunParkedException`；原模型 assistant 保真；宿主 assistant 正文为空，携带 toolCallStates、同源 reasoningContent/origin，不含模型扩展键；协议 reasoning 两条同源，正文仅一次 | `SpToolCallingManagerReviewAssignmentTest.firstRoundReviewHandoffKeepsModelAssistantAndAddsBlankHostAssistant` |
| `reasoning-replay-request-two-assistants` | 出站协议双工具 assistant 回放 | 模型 assistant（正文+start_review）与宿主 assistant（空正文+generative_form）均带同源 reasoning/origin；数组 history 含两组工具对 | 出站请求两条工具 assistant 均回放非空 `reasoning_content`；宿主正文为空；两组 tool_call/tool response 配对完整；`vendorOpaqueField`、`toolCallStates` 不外发；空白/缺失 reasoning 省略控制保留 | `ReasoningReplayRequestTest.modelAndHostToolAssistantsReplaySameReasoningWithoutLeakingOpaqueMetadata`；既有空/空白/跨源控制 |
| `transcript-host-reasoning-hidden` | Transcript 展示去重控制 | 宿主 assistant 空正文、toolCalls 的 toolCallStates `transcriptReasoningVisible=false`，metadata 保留 reasoningContent/origin/toolCallStates | `/history` 宿主条目 `reasoning=null`、`text=""`；协议 metadata 保持 reasoningContent/origin 不变 | `TranscriptEntriesTest.terminalHostEntryHidesInheritedReasoningWithoutChangingProtocolMetadata` |
| `resume-reasoning-metadata-regression` | 挂起续跑推理元数据回归 | 不透明 metadata（含未知键/嵌套）、无 metadata、5 参旧签名、同源/跨源推理回放 | 完整 metadata 往返保真、配对不变、缺失 metadata 不造键、同源才回放推理 | `ResumeReasoningMetadataTest`（6/6） |
| `host-assistant-real-review-card` | 真实浏览器复核卡与刷新恢复（最终修订） | 真实 htax 库 IMPORT 任务 #802（PRECHECK COMPLETED）、DeepSeek `deepseek-flash`；真实浏览器发送“先写一句确认复核人再调用 start_review” | 快照模型 assistant 保留前置正文与 `start_review`，首轮 `reasoningContent` 非空且 origin provider/model 为非空白 String 并与当前同源；宿主 assistant 正文空、携带 toolCallStates + 同源 reasoning/origin、不含扩展键；无 `AI_TRANSCRIPT_INCOMPLETE`；刷新后复核卡可恢复；history 中正文/思考不重复 | `<LOGIC_ITEMS>/transcript-terminal-integrity/rev/real/task802/result.json`、`rev/real/task802-snapshot.json`、`rev/real/task802/history.json` |
| `host-assistant-real-final-plain-text` | 真实模型提交后最终纯文本 | 任务 #802 复核人提交后真实续跑 | 最终纯文本成功、`outcome=ok`、无 400/Aggregation Error/UPSTREAM_REJECTED、无 `AI_TRANSCRIPT_INCOMPLETE`、正文与思考展示不重复、两组工具对完整、刷新恢复 | **PASS**：`rev/real/task802/result.json`（done 1、errorFrames 0）、`rev/real/task802-snapshot.json`（DONE，模型/宿主 assistant 均含同源非空 reasoning+String origin，宿主正文空无扩展键）、history 6 条 `reasoningContent` 仅模型条目展示、宿主空正文/空思考 |

共同证据与 NOT_RUN 口径：

- RED（修订前实现）：`task-1-rev-red.log` — 5 run / 3 failures（`HostFormParkAllTest` 两项协议双 assistant reasoning 断言失败、`SpToolCallingManagerReviewAssignmentTest` 宿主 metadata 缺 reasoning/origin 失败；`ReasoningReplayRequestTest` 新协议对照与 `TranscriptEntriesTest` 展示控制通过）。
- GREEN（修订后）：`task-1-rev-green-focused.log` 5/0；全批命令（cwd `backend`）：`mvn -o -s maven-settings.xml -Dtest=HostFormParkAllTest,SpToolCallingManagerReviewAssignmentTest,ResumeReasoningMetadataTest,ReasoningReplayRequestTest,TranscriptEntriesTest,SpToolCallingManagerMixedFrontendTranscriptTest test`，`task-1-rev-green-batch.log` `Tests run: 114, Failures: 0, Errors: 0, Skipped: 0`（HostFormParkAllTest 7、SpToolCallingManagerReviewAssignmentTest 17、ResumeReasoningMetadataTest 6、ReasoningReplayRequestTest 22、TranscriptEntriesTest 40、SpToolCallingManagerMixedFrontendTranscriptTest 22）。
- 编译：`task-1-rev-compile.log` 419 源文件 BUILD SUCCESS；打包 `task-1-rev-package.log` 日志 0 字节，退出码与打包结果未记录、未验证（NOT_VERIFIED）；jar 文件存在（sha256 `151310ccc091e17ee951dadaa416ef9493ecb049987c53102479fbf4f5c92cba`），不作为打包成功证据。
- 真实服务/模型（同步 `origin/main` `ebb9806b` 后）：按 htax 库、8081/5202、`deepseek-flash`、`keyRef=ENV`、`redis.available=true` 启动并核查日志/健康；任务 #802 复核卡路径与提交后最终纯文本 PASS（`rev/real/task802/result.json`：review 无 error/incomplete，提交 `outcome=ok`、done 1、无 error 帧、最终刷新 history 6 条一致）；`rev/real/task802-snapshot.json` 证明首轮 reasoning 非空白、origin provider/model 为 String 且与快照 providerId/modelId 同源，模型与宿主 assistant 均携带同源 reasoning、宿主正文空且只有 toolCallStates/reasoning/origin/messageType；`rev/real/backend.log` 全程 `RUNNING refused snapshot write=0`、`Aggregation Error=0`、`StreamViolation=0`、`UPSTREAM_REJECTED=0`、`AI_TRANSCRIPT_INCOMPLETE=0`。
- 清理：任务启动的后端/前端进程已终止，8081/5202 无监听，主仓临时 `backend/target/config-mgr.jar` 已删除恢复；未读取/打印 `model.env`，未使用 CU。
- NOT_RUN：真实 Redis Cluster/多实例、真实浏览器有界面人工观察、其他页面/工具场景；空/空白 reasoning 的独立上游风险按既有本地省略控制登记，不宣称由本任务根治。
- 同步说明：本批提交前 main 已前移至 `957a65bd`（含 §22 resume-cycle-single-flight Task 2），本节由 worktree §22 顺延为 §23，生产/测试文件与双方文档内容均保留。

## 24. 最终正文恢复前置判据修复（transcript-terminal-integrity Task 2）

本节验收 `finalTextRecoveryFailure` 在既有裁剪前只对“非空终稿已完整落于历史 assistant（`joined == finalText`）且归档原始未归属尾段同文（`trailingText == finalText`）”增加精确早退，使其进入既有 `recoverTerminalEntries`；其他等式、`archivedTranscriptFullText`、`persisted` 校验与 `withRecoveredFinalAssistant` 同文去重均保持不变。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `terminal-recovery-plain-final-same-tail` | 非空终稿与原始尾段同文正向恢复 | 历史含工具对与最终 plain assistant（正文=终稿）；归档含工具前正文和同文最终正文作为未归属尾段；持久化 Transcript 缺最终 assistant；走包级 `recoverTerminalTranscript` | 旧代码 `final_text_mismatch` RED；修复后实际 append/reread 成功、最终 plain assistant 恰好一次、二次恢复幂等（append/remove 不增） | `TerminalTranscriptRecoveryTest.plainFinalAssistantInHistoryWithSameArchiveTailRecoversOnceAndIsIdempotent`；`task-2-red.log`、`task-2-green-focused.log`、`task-2-green-batch.log` |
| `terminal-recovery-different-final-text` | 不同终稿负例 | 历史/尾段同文“实际尾段”，快照终稿为“期望终稿”，归档含工具前正文 | 仍 `final_text_mismatch`，append/remove 均为 0，持久化无写入 | `TerminalTranscriptRecoveryTest.recoveryRejectsDifferentFinalTextWhenJoinedAndTrailingMatchEachOther` |
| `terminal-recovery-prefix-evidence-insufficient` | 证据不足前缀负例 | `joined` 只是严格前缀、原始 `trailingText != finalText`，既有 `recoveredTrailingText` 无法形成合法余段 | 仍 `final_text_mismatch`，append/remove 均为 0，持久化无写入 | `TerminalTranscriptRecoveryTest.recoveryRejectsPrefixOnlyEvidenceThatCannotCompleteFinalText` |
| `terminal-recovery-no-trailing-text` | 无尾段负例 | 归档只有工具前正文和工具段，无未归属尾段；快照终稿非空且历史含最终 plain assistant | 仍 `final_text_mismatch`，append/remove 均为 0，持久化无写入 | `TerminalTranscriptRecoveryTest.recoveryRejectsPlainFinalAssistantWhenArchiveHasNoTrailingText` |
| `terminal-recovery-empty-final-reasoning-only` | 空终稿+仅推理尾段负例 | 归档含其他正文（`archivedText != finalText`），尾段只有 reasoning 无 text；`finalText=""`、历史 assistant 拼接为空、持久化终稿缺失但含其他正文 | 仍 `final_text_mismatch`，append/remove 均为 0，防止新早退缺少非空守卫回归 | `TerminalTranscriptRecoveryTest.emptyFinalTextWithReasoningOnlyTailStaysFinalTextMismatch` |
| `terminal-recovery-partial-plain-existing-control` | 既有合法前缀恢复控制 | 历史只含部分正文“前”，归档含“前”“后”两段；修订前后均须恢复“后”且二次恢复幂等 | 保持既有裁剪恢复，不被新早退或负例改成拒绝 | `TerminalTranscriptRecoveryTest.partialPlainAssistantPlusArchiveTailRecoversRemainingFinalText` |
| `terminal-recovery-real-review-plain` | 真实复核工具后纯文本 | 真实 htax 库任务 #801（PRECHECK COMPLETED）、真实浏览器发送复核提示；任务 #835 同会话全流程再验 | `start_review` → `generative_form` 复核卡提交 → `outcome=ok` 纯文本；无 error 帧、无 `AI_TRANSCRIPT_INCOMPLETE`、刷新 history 一致 | `<LOGIC_ITEMS>/transcript-terminal-integrity/rev/real-task2/review801/result.json`、`import-flow-2/fullflow-result.json` |
| `terminal-recovery-real-precheck-plain` | 真实预检工具后纯文本 | 任务 #835 真实浏览器创建导入任务、选择配置、上传预检并提交 `start_precheck` 确认卡 | `start_precheck` 工具成功 + 工具后纯文本；预检作业 #675 COMPLETED/errorCount 0；无 error/incomplete | `<LOGIC_ITEMS>/transcript-terminal-integrity/rev/real-task2/import-flow-2/fullflow-result.json`、`precheck833-history.json` |
| `terminal-recovery-real-export-plain` | 真实导出工具后纯文本 | 任务 #834 真实浏览器创建导出任务、选择 27 个配置项、提交 `start_export` 筛选启动卡（会话 `1798262583615`，恢复挂起确认卡提交） | `start_export` 工具 ok、导出作业 #674 COMPLETED、任务 COMPLETED/EXPORT；工具后纯文本、`outcome=ok`、无 error/incomplete、刷新 history 10 条一致 | `<LOGIC_ITEMS>/transcript-terminal-integrity/rev/real-task2/export-resume/result.json`、`export-flow/result.json` |

共同证据与 NOT_RUN 口径：

- RED（修复前）：`task-2-red.log` 6 run / 1 failure——仅新增正向用例 `plainFinalAssistantInHistoryWithSameArchiveTailRecoversOnceAndIsIdempotent` 在 `stage=final_text_mismatch` 失败（`historyComplete=false`）；3 个负向控制、空终稿负例与既有合法前缀控制均通过。
- GREEN（修复后）：聚焦 `task-2-green-focused.log` 6/0；全类与相关 Transcript 批 `task-2-green-batch.log` `Tests run: 269, Failures: 0, Errors: 0, Skipped: 0`（`TerminalTranscriptRecoveryTest` 78、`TerminalFrameRecoveryTest` 27、`TerminalToolPairingTest` 12、`TranscriptWritePointsTest` 19、`TranscriptEntriesTest` 40、`TranscriptEntryTest` 1、`EmptyReplyTerminalTest` 71、`SystemRejectedTranscriptTest` 9、`CancelTranscriptRecoveryTest` 12）。
- 编译与打包：`task-2-compile.log` 419 源文件 BUILD SUCCESS；`task-2-package.log` 退出码 0、`BUILD SUCCESS`（真实回归启动用 jar 由该次打包生成）。
- 真实服务/模型（worktree 同步 `origin/main` `8daae1f1` 后）：按 htax 库、8081/5202、`deepseek-flash`、`keyRef=ENV`、`redis.available=true` 启动并核查日志/健康（`rev/real-task2/health.json`）；日志 `ERROR=0`、`AI_TRANSCRIPT_INCOMPLETE=0`、无 HTTP 400；WARN 仅既有 `ResumeNotifyListener` 未确认退订、工具结果非 JSON 按纯文本回退与 `RedisFrameStore` 事件日志字节预算裁剪（预算保护，字节上限内不影响 delta 读取）。
- 清理：任务启动的后端/前端进程已终止，8081/5202 无监听，主仓临时 `backend/target/config-mgr.jar` 已删除恢复；未读取/打印 `model.env`，未使用 CU。
- NOT_RUN：真实 Redis Cluster/多实例、有界面人工观察、真实旧故障归档生产数据回放（静态与构造夹具已覆盖）；自动恢复逻辑的广泛场景仍按既有边界登记。

## 25. 成功 DONE 但 Transcript 降级时的记忆收敛（transcript-terminal-integrity Task 3）

本节验收 `persistSuccessSnapshot` 已确认权威 `DONE` 快照但 `recordTerminalTranscript` 失败的唯一分支：在 `emitTranscriptDegradedTerminal` 前调用同一 `convergeMemory(runId, sessionId, history)`，保持正常成功“先记忆、后终帧”且总计一次；不改其他 `terminalHandled` 分支，不新增 catch/重试。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `transcript-degraded-success-memory-once` | Transcript 写失败时成功轮收敛记忆 | 模型成功返回“答案”、DONE 快照已落，转录 `isAppended=false`；走 `driveResumed` | 权威 DONE 保留；按轮记忆写恰好一次且含最终 assistant“答案”；先记忆后降级终帧；终帧为 `error`（`AI_TRANSCRIPT_WRITE_FAILED`、`transcriptDegraded=true`、`historyComplete=false`、`runStatus=DONE`），无 `done` | `ResilientChatServiceMemoryWriteTest.transcriptDegradedSuccessConvergesMemoryOnceBeforeDegradedTerminal`；`task-3-red.log`（修复前写 0 次 RED）、`task-3-green-focused.log`、`task-3-green-batch.log` |
| `normal-success-memory-once` | 正常成功控制 | Transcript 写成功 | 记忆写仍恰好一次、先记忆后 `done`、无 `error` | `ResilientChatServiceMemoryWriteTest.normalSuccessStillWritesMemoryOnceBeforeDoneFrame`、既有 `normalFinishWritesOnceThroughTheRunScopedEntryAndNeverClearsChatMemory` |
| `lost-authority-control` | 丢租控制 | `isWritePermitted(runId, "terminal snapshot/memory")=false` | 既有记忆次数 0（不被新增）；无 `done`，error `AI_REDIS_UNAVAILABLE` + `unconfirmed=true`，日志“cannot confirm authoritative state after success terminal write” | `ResilientChatServiceMemoryWriteTest.lostTerminalWriteAuthorityDoesNotAddMemoryWriteOrDoneFrame` |
| `cancelled-control` | 取消控制 | 模型流完成后取消成立 | 取消自身合法记忆收敛仍恰好一次（不得误写 0 或增至 2）；终帧 `done{cancelled:true}`、无 `error`；快照 `CANCELLED` | `ResilientChatServiceMemoryWriteTest.cancelledSuccessKeepsSingleLegalMemoryConvergence` |
| `failed-control` | FAILED 控制 | ① DONE 写被权威裁决为 FAILED；② 失败终态 `recordFailureTerminal` | ① 既有裁决路径记忆 0 次、快照 FAILED、无 `done`；② 失败终态自身记忆收敛仍恰好一次 | `ResilientChatServiceMemoryWriteTest.authoritativeFailedSnapshotOnDoneWriteKeepsExistingMemorySemantics`、`failureTerminalConvergesMemoryExactlyOnce` |
| `done-write-refused-control` | DONE 写拒控制 | 写门放行但 `save(DONE)` 被拒、权威保持 RUNNING | 既有记忆次数 0 不被新增；无 `done`，error `AI_REDIS_UNAVAILABLE` + `unconfirmed=true` | `ResilientChatServiceMemoryWriteTest.doneWriteRefusalKeepsMemoryUntouchedAndEmitsRecoverableUnknown` |
| `real-degraded-transcript-refresh-next-turn` | 真实构造一次 Transcript 降级、刷新与下一轮记忆 | 真实 htax 库、8081/5202、DeepSeek `deepseek-flash`；真实浏览器会话 `1798264528131`，在 Turn1 运行中向 `ai:tx:1:101:{1798264528131}:meta` 写入 `fence:<runId>:user=999999` 制造真实 APPEND fence 冲突 | Turn1：error 帧 `code=AI_TRANSCRIPT_WRITE_FAILED`、`transcriptDegraded=true`、`historyComplete=false`、`runStatus=DONE`，`/history` 0 条（transcript 缺本轮），**记忆窗口 2 条含最终答案“苹果是一种常见水果……”**；刷新后 history 仍 0 且 `historyEqual=true`、页面不崩；Turn2 正常 `outcome=ok`、无 error/incomplete、模型复述上一轮答案，记忆 4 条、`/history` 2 条；注入口令 `HDEL` 清理 | `<LOGIC_ITEMS>/transcript-terminal-integrity/rev/real-task3/result.json`、`history-after-turn1.json`、`history-after-reload.json`、`memory-after-turn1.json`、`memory-after-turn2.json`、`backend.log`、`run.log` |

共同证据与 NOT_RUN 口径：

- RED（修复前）：`task-3-red.log` 7 run / 1 failure——仅新增 `transcriptDegradedSuccessConvergesMemoryOnceBeforeDegradedTerminal` 记忆写期望 1 实为 0；正常成功与丢租/取消/FAILED/DONE 写拒控制通过。
- GREEN（修复后）：聚焦 `task-3-green-focused.log` 7/0；`task-3-green-batch.log` 中 `ResilientChatServiceMemoryWriteTest` 17/0（原 10 + 新 7）、`RunScopedAdvisorConvergenceTest` 2/0；`ReasoningMemoryConvergenceTest` 7 run / 2 failures 与剔除本批单行生产改动的基线对照 `task-3-baseline-reasoning.log` 完全一致（同为 `finishWithLengthMarksTruncatedInMemorySnapshotAndDoneFrame`、`finishWritesTheWholeReasoningIntoMemoryAndSnapshot`，失败点为 reasoning 展示帧与 length 截断语义，不经过本次 `persistSuccessSnapshot` Transcript 降级分支），属 BASE 既有失败边界，本批未修改该域。
- 编译与打包：`task-3-compile.log` 419 源文件 BUILD SUCCESS；`task-3-package.log` 退出码 0、`BUILD SUCCESS`（真实回归启动 jar）。
- 真实服务/模型：按 htax 库、8081/5202、`deepseek-flash`、`keyRef=ENV`、`redis.available=true` 启动并核查（`rev/real-task3/health.json`）；`backend.log` 中 `ERROR=0`、`AI_TRANSCRIPT_INCOMPLETE=0`、无 HTTP 400；WARN 仅预期的 `terminal transcript rejected ... AI_TRANSCRIPT_WRITE_FAILED`（本次注入的 fence 冲突）与既有 `ResumeNotifyListener` 未确认退订。
- 清理：注入的 `fence:<runId>:user` 字段已 HDEL；任务启动的后端/前端进程已终止，8081/5202 无监听，主仓临时 `backend/target/config-mgr.jar` 已删除恢复；未读取/打印 `model.env`，未使用 CU。
- NOT_RUN：真实 Redis Cluster/多实例、除本案 APPEND fence 冲突外的其他 Redis 故障（断连/超时/OOM/只读等）、有界面人工观察、其他页面/工具场景；真实构造只覆盖本案一种 Transcript 写失败，不外推到所有 Redis 故障。

## 26. 多配置分隔与目录编码（conversation-coding-rules Task 2 独立交付）

本节验收 `create_task` 与 `defCodes` 直接说明新增的行为规则：多个配置名称或引用同时出现时，按常见中英文及全角列表分隔符（含 `+`、`＋`、顿号、逗号、斜杠、竖线、分号、空白及“和/与/及”等）拆分，逐项识别并全部包含、保序去重；混合、连续或末尾分隔符不得漏项，也不得把分隔符并入编码；经 `list_config_defs` 校准的引用，每个 `defCodes` 元素必须逐字复制本次目录结果中的 code，无法逐字对应目录 code 的引用不得写入 `defCodes`，无法识别时省略 `defCodes` 交选择卡，不得编造或静默保留部分错误集合；准确配置编码直建不强制先调用 `list_config_defs`，逐字复制要求仅适用于经目录校准的引用。**本独立交付基于 `origin/main` 48114e38，只修改 `AiTools` 模型可见说明、`PromptOnlyAlignmentContractTest` 精确契约与本节；Task 1 resolver 及其测试、Task 3 下载规则、`ToolDefinitionConvergenceTest` 契约哈希不在本批；后端状态机、下载链与前端均未修改。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `create-task-multi-def-separator-direct` | 目录外引用被丢弃且不破坏有效项顺序 | 目录含 `MERP_HTAX_SS_140`、`MERP_HTAX_SS_090`；`defCodes` 输入 `["MERP_HTAX_SS_140","MERP_HTAX_100","MERP_HTAX_SS_090"]`（`MERP_HTAX_100` 不存在，模拟分隔后模型编造/漏选） | canonical `defCodes` 保序仅含 `["MERP_HTAX_SS_140","MERP_HTAX_SS_090"]`；不出现 `MERP_HTAX_100`；审计含 `kind=DEFINITION`、`reason=DROPPED_NOT_FOUND`、`originalReference="MERP_HTAX_100"`；有效项不因错误项失效 | `origin/main` 既有 `CreateTaskReferenceResolverTest.unknownDefinitionReferenceIsDroppedWithoutBlockingCreation`、`unknownAmbiguousAndCompositeReferencesAreDroppedWithoutBlockingCreation`（resolver 既有行为，本独立交付未修改 resolver）；源 worktree Task 2 控制用例与日志 `CreateTaskReferenceResolverTest.unknownEncodingIsDroppedWithAuditWithoutInvalidatingValidOrder`、`task-2-red.log`、`task-2-green-focused.log`、`task-2-resolver-full.log`（历史证据，该 resolver 测试不在本独立交付范围） |
| `create-task-multi-def-separator-prompt-contract` | 提示词/参数说明与契约收敛 | `create_task` 与 `defCodes` 最终文案 | 两处描述均含：中英文/全角分隔符枚举与拆分要求；逐字复制目录 code 要求；`准确配置编码直建不强制先调用 list_config_defs` 及逐字复制仅适用于校准引用的限定 | 本独立交付新 worktree：`PromptOnlyAlignmentContractTest.aiToolDescriptionsAndParametersUseFinalLockedCopy`（8/0，`CREATE_TASK_DESCRIPTION`/`CREATE_TASK_DEF_CODES_DESCRIPTION` 精确全文）、`CreateTaskOpenWizardPromptContractTest`（2/0）、`AiToolsToolSchemaTest`（4/0）；聚焦 14/0、相关契约 6 类 32/0、编译 419 BUILD SUCCESS（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2-isolated/target-focused.log`、`target-related.log`、`target-compile.log`）。源 worktree Task 2 既有契约证据保留：`task-2-red.log`（7 run/2 failures）、`task-2-green-focused.log`（4 类 15/0）、`task-2-green-related.log`（7 类 34/0，`ToolDefinitionConvergenceTest` 2 项仅在该相关回归运行）；`ToolDefinitionConvergenceTest` 的 create_task 契约哈希属于合并批次基线，按本独立交付范围未修改 |
| `create-task-multi-def-separator-real-13x3` | 真实模型/浏览器 13 分隔符 × 3 轮 | 真实浏览器 `/tasks` 逐条输入 `导出0021、0031的税码${sep}税则`，`sep` 为 `、` `,` `，` `+` `＋` `/` `／` `|` `｜` `;` `；` 双空格 `和`；不点批准 | 每次 `list_config_defs` 恰一次且先于 `create_task`；`create_task` 恰一次、无失败；canonical 六来源参数一致为 `defCodes=["MERP_HTAX_SS_090","MERP_HTAX_SS_140"]`（保序）与条件 `taxCalcCommunityCode IN ["0021","0031"]`；preflight 全通过；确认卡显示双配置与计税单元；`conditionPrefillAudit` 无 `DEFINITION` 的 `DROPPED_NOT_FOUND`/`AMBIGUOUS`；无 console/page/网络错误 | 源 worktree 已有真实矩阵证据（Task 2 提示词规则与本节生产说明一致）：`sep-round1/2/3` 各 13/13，共 **39/39**；另 `smoke-plus2` 该用例 **1/1 PASS**；`smoke-plus` 首版 **0/1（失败，取证脚本仅抓 POST /api/ai/chat、未抓 events 续流，记录原样保留）**；每例完整事实见 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/acceptance/runs/sep-round{1,2,3}/cases/*.json`、`summary.json`、`screenshots/` 与聚合 `runtime/task2/acceptance/attempts.jsonl`；运行日志 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/logs/sep-round{1,2,3}.log` |
| `create-task-multi-def-separator-real-full52` | 完整 52 例矩阵回归 | 名称 16、分隔符 34（`sep-values-*` 与 `sep-configs-*` 各 13 及混合/空白/末尾/重复）、非枚举符号 2 | 全 52 例通过（含原 `no-dropped-audit` 与新增全局 `no-definition-drop-or-ambiguous`） | 首次 `full-52`：**50/52**，仅 `name-lowercase-code`、`name-fullwidth-code` 因旧脚本断言 `catalog-exactly-once` 失败；两例实际 `toolOrder=["create_task"]`、canonical `defCodes=["MERP_HTAX_SS_140"]`、preflight 全通过、审计为空，属旧脚本未适配“准确编码可直建”规则而非模型错误。按新规则将两例目录断言改为至多一次（调用时须在建单前）后，保留原失败证据重跑 `full-52b`：**52/52 PASS**（name 16/16、sep 34/34、nonenum 2/2）。证据 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/acceptance/runs/full-52/`、`runs/full-52b/`、`logs/full-52.log`、`logs/full-52b.log`、`attempts.jsonl`（首版失败边界保留） |
| `create-task-multi-def-separator-audit` | 全量尝试定义审计与禁止编造 | 上述全部 145 次真实尝试（含 3 次失败记录：`smoke-plus` 1 次 + `full-52` 2 次） | 任意尝试 `audit.inferences` 均无 `kind=DEFINITION` 的 `DROPPED_NOT_FOUND`/`AMBIGUOUS`；所有 `sep-configs-*` 的 canonical `defCodes` 恒为 `["MERP_HTAX_SS_090","MERP_HTAX_SS_140"]`、条件下值恒为 `["0021","0031"]`，从未出现 `MERP_HTAX_100` 或其他目录外 code；全部证据 `errors.ok=true`、`errorFrames=0`、preflight 无失败项 | 对 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/acceptance/attempts.jsonl` 145 条与 `runs/*/cases/*.json` 全量扫描：定义丢弃/歧义 `0` 条；`sep-configs-*` 编码/值偏差 `0` 条；errors/errorFrames/preflight 异常 `0` 条（扫描汇总 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/logs/attempts-scan.txt`） |

### 26.1 共同证据与边界

- 本独立交付（`<REPO>/.worktrees/multi-config-separator`，BASE/HEAD `48114e38`，cwd `backend`，离线 Maven）：
  - 编译：`-DskipTests clean compile` → `Compiling 419 source files with javac [debug parameters release 21]`、`BUILD SUCCESS`（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2-isolated/target-compile.log`）。
  - 聚焦：`-Dtest='PromptOnlyAlignmentContractTest,CreateTaskOpenWizardPromptContractTest,AiToolsToolSchemaTest' test` → 3 类共 `Tests run: 14, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2-isolated/target-focused.log`）。
  - 相关契约：`-Dtest='CreateTaskOpenWizardPromptContractTest,PromptOnlyAlignmentContractTest,PromptRulePacksTest,SystemPromptNewTaskCreationTest,KnownInfoToolDescriptionsTest,AiToolsToolSchemaTest' test` → 6 类共 `Tests run: 32, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2-isolated/target-related.log`）。
  - `git diff --check` 退出 0；`git diff --name-only` 仅 `AiTools.java`、`PromptOnlyAlignmentContractTest.java` 与本测试文档；未修改 resolver、下载说明、契约哈希或 Task 1/3 文档。
- 源 worktree Task 2 既有自动化证据（保留 D1–D4 文本修正，文件与真实矩阵未改写）：
  - RED：`-Dtest='CreateTaskOpenWizardPromptContractTest,AiToolsToolSchemaTest,CreateTaskReferenceResolverTest#unknownEncodingIsDroppedWithAuditWithoutInvalidatingValidOrder' test` → `Tests run: 7, Failures: 2, Errors: 0`（两处文案断言因缺少分隔符/逐字复制/直建豁免规则失败；resolver 控制用例通过），日志 `task-2-red.log`。
  - GREEN 聚焦：`-Dtest='CreateTaskOpenWizardPromptContractTest,AiToolsToolSchemaTest,CreateTaskReferenceResolverTest#unknownEncodingIsDroppedWithAuditWithoutInvalidatingValidOrder,PromptOnlyAlignmentContractTest' test` → 4 类共 `Tests run: 15, Failures: 0, Errors: 0`（`CreateTaskReferenceResolverTest` 1 + `CreateTaskOpenWizardPromptContractTest` 2 + `PromptOnlyAlignmentContractTest` 8 + `AiToolsToolSchemaTest` 4），`BUILD SUCCESS`（`task-2-green-focused.log`）。`ToolDefinitionConvergenceTest`（2 项）不在该聚焦日志内，其通过证据为相关回归 `task-2-green-related.log`（7 类 34/0）。
  - 相关回归：7 个直接/相关测试类 → `Tests run: 34, Failures: 0, Errors: 0`（`task-2-green-related.log`）；更新 `ToolDefinitionConvergenceTest` 哈希前旧哈希失败见 `task-2-convergence-before.log`。
  - 全类 `CreateTaskReferenceResolverTest`（Task 2 新增用例后补跑）→ `Tests run: 65, Failures: 0, Errors: 1`；唯一 error 为 BASE 既有 `createTaskRequiresDefCodesArrayInToolContract`（反射绑定旧 7 参 `AiTools.createTask` 签名 `NoSuchMethodException`，Task 1 基线/全量同样存在，本任务未触及该方法），其余 64 例通过（`task-2-resolver-full.log`）。
  - 编译/打包：`mvn -o -s maven-settings.xml -DskipTests compile` → `BUILD SUCCESS`（`task-2-compile.log`）；`mvn -o -q -s maven-settings.xml -DskipTests package` EXIT=0（`task-2-package.log`），jar sha256 `571af8eff56cb80380b8ce82c0d1acdf852fc1abbdf693633a58b893f603452b`（源 worktree 真实验收即使用该 jar）。
- 真实环境与运行期日志（源 worktree Task 2 既有证据）：固定 htax DB、后端 8081、前端 5202、`keyRef=ENV`；启动日志含默认 profile、`Successfully validated 12 migrations`、`Schema "PUBLIC" is up to date`、`Tomcat started on port 8081`、`Started ConfigMgrApplication`、`AI provider runtime assembled provider=deepseek model=deepseek-flash`；健康检查 `available=true / model=deepseek-flash / keyRef=ENV / redis.available=true`（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/logs/backend-task2.log`、`frontend-task2.log`、`health-final.json`）。运行期日志（18,641 行）WARN 729：`ResumeNotifyListener` 287、`ResilientChatService` 284（含 `attempt failed ... code=AI_REDIS_UNAVAILABLE` 与 `tool turn parked and persisted` 各 142）、`RunStore RUNNING refused snapshot write` 142、`FrameWakeListener` 10、`SseChatEmitter` 4、`FileUploadMetadataStore` 2；ERROR 710 全部为 `MessageAggregator Aggregation Error`（根因 `StreamViolationException: Tool executed, but snapshot sequence advancement/run state is unconfirmed`，`SpToolCallingManager.settleBatch:1654`），对应 142 个 parked runId。该组现象为 BASE 既有 G13 链路（Task 2 未修改 `SpToolCallingManager`/恢复链/Redis 链路）；其中 **142 次命中 G13 的尝试经 resume 恢复并产出完整确认卡**；**其余 3 次为直接创建精确编码用例**（`full-52` 的 `name-lowercase-code`、`name-fullwidth-code` 与 `full-52b` 的 `name-fullwidth-code`），正常在 `create_task` 确认门 park 产出确认卡，无 G13 错误与 resume。全部 145 次尝试的证据均 `errors.ok=true`、`errorFrames=0`、preflight 全通过，无终态失败归因于该告警。
- 尝试记录完整保留、不隐藏失败：`attempts.jsonl` 共 145 条（`smoke-plus` 1、`smoke-plus2` 1、`sep-round1/2/3` 各 13、`full-52` 52、`full-52b` 52）。其中 `smoke-plus` 0/1 失败为取证脚本缺陷（仅解析 `POST /api/ai/chat` 响应体，未抓取前端续流 `GET /api/ai/events/{runId}`，导致 tool_start/confirm 帧未进入六来源断言；该次 pending/Redis/history/审计已显示正确 canonical），修复脚本补抓 events 续流并重跑 `smoke-plus2` 1/1 PASS，原失败证据与记录保留；`full-52` 的 2 例失败见上表，亦保留并在修正校验口径后重跑 `full-52b`。
- 清理与边界：源 worktree 真实验收后服务与临时 junction 已清理（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task2/logs/cleanup.txt`，8081/5202 最终 `NO_LISTENERS`）；本独立交付仅运行离线 Maven 编译/单测，未启动常驻服务；真实多进程滚动部署、网络分区、Redis 主从/Cluster 切换、`start_export` 与 `start_review` 其它负例矩阵均 `NOT_RUN`；Task 1 resolver/测试、Task 3 下载链与契约哈希不在本批。

## 27. 配置编码变体归一（conversation-coding-rules Task 1）

本节验收 `CreateTaskReferenceResolver` 现有编码匹配分支的 Unicode NFKC + 大小写安全归一：仅 `isDefinitionMatch` 的编码比较分支归一，复用既有目录、canonical `match.code()` 与审计；名称 trim 精确匹配、composite、字段、枚举与计税单元匹配不变，不新增第二解析器或依赖。`create_task` / `defCodes` 直接说明同步声明编码变体按目录权威编码归一。本节为 Task 1 独立交付（worktree `coding-variant`，基线 `origin/main` `102b89a6`；Task 2 多配置分隔已由主干基线提供，本提交相对主干仅叠加 Task 1 内容，不含 Task 3 下载规则）。真实浏览器/真实模型验收覆盖小写与全角输入，并补做**选择卡提交后的整页刷新**校验任务状态、已选定义、接口请求、控制台/网络与截图；**原始模型归一化前的工具参数不由后端持久保存，成功样本的 pending/transcript/snapshot 记录 canonical 参数**，不依赖模型转换由直接 resolver 原始全角 JSON 测试与实际 canonical/卡片结果共同证明。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `create-task-code-nfkc-case` | 全角/大小写编码 canonical 与条件 owner | 目录含 `MERP_HTAX_SS_140`；`defCodes` 分别传全角大写 `ＭＥＲＰ＿ＨＴＡＸ＿ＳＳ＿１４０`、全角小写 `ｍｅｒｐ_ｈｔａｘ_ｓｓ_１４０`、小写 `merp_htax_ss_140`、精确 `MERP_HTAX_SS_140`；多配置条件下 `defCode` 传全角 owner | 全部唯一命中并 canonical 为目录原始 `MERP_HTAX_SS_140`；条件下 `defCode` 同步归一；无丢弃/歧义审计；小写既有测试作为回归控制继续通过 | `CreateTaskReferenceResolverTest.normalizesFullwidthAndCaseVariantsToCatalogCanonicalCodes`、`normalizesFullwidthConditionDefCodeOwnerThroughSharedMatching`、`resolvesDefinitionNamesAndKeepsExplicitKeyField`；`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task1/logs/task-1-green-focused.log`、`previous/logs/task-1-red.log` |
| `create-task-code-nfkc-negative` | 非法/歧义编码不编造 | 目录外全角引用 `ｃｕｒｒｅｎｃｙ_ｅｘｔｒａ`；目录含仅大小写/宽度不同的 `AB` 与 `ＡＢ`，输入 `ａｂ` | 目录外引用被丢弃、canonical `defCodes` 为空且保留 `DROPPED_NOT_FOUND` 审计（`originalReference` 原样，`resolvedDefCode=null`）；归一后多命中保持 `AMBIGUOUS`，不静默任选、不编造目录外 code | `CreateTaskReferenceResolverTest.unknownFullwidthVariantIsDroppedWithoutFabricatingCatalogCode`、`normalizedReferenceMatchingMultipleCatalogCodesRemainsAmbiguous`；初始任务级 `task-1-green-focused.log`；最新基线 `runtime-repair-7791/prompt-tests.log`（37/0） |
| `create-task-code-nfkc-real-browser` | 真实模型/浏览器小写、全角确认卡与选择卡提交 | 真实浏览器/模型 `/tasks` 新建导出任务：小写 `merp_htax_ss_140`（任务 #897）、全角 `ｍｅｒｐ_ｈｔａｘ_ｓｓ_１４０`（任务 #898） | 确认卡 `create_task` 显示 `MERP_HTAX_SS_140（税则配置）`；批准后选择卡 `已选 1/27 项配置`，提交 `POST /api/ai/frontend-tool-result` 200；任务详情 `ACTIVE/SELECT_DEFS`、items `["MERP_HTAX_SS_140"]`；console/page error 0 | 真实浏览器/真实模型 **PASS**：`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task1/acceptance-refresh.json`（cases `lowercase-refresh`/`fullwidth-refresh`，`screenshots/lowercase-refresh-01-confirm-card.png`、`02-after-selection.png`、`fullwidth-refresh-01/02*.png`）；历史 #579/#580/#581 证据见 `previous/acceptance-summary.json`、`previous/acceptance2.json`、`previous/*.png` |
| `create-task-code-nfkc-refresh` | 选择卡提交后的页面刷新验收 | 上述 #897/#898 选择卡提交成功后在真实浏览器执行整页 `reload` | 刷新后 URL 保持 `/export?taskId=897|898`；重新加载发起 `GET /api/tasks/897|898` 等请求；任务仍 `ACTIVE/SELECT_DEFS`、items `["MERP_HTAX_SS_140"]`；`workspace.selectedDefs=["MERP_HTAX_SS_140"]`、`selectionInitialized=true`、`workspace.taskId` 一致；console/page error 0 | 真实浏览器 **PASS**：`acceptance-refresh.json`（`summary totalChecks=12 failed=[]`，`ok:true`；`lowercase-refresh-*`/`fullwidth-refresh-*` 各 6 项检查通过）；刷新后截图 `screenshots/lowercase-refresh-03-after-reload.png`、`fullwidth-refresh-03-after-reload.png`；运行日志 `logs/acceptance-refresh-run.log` |

### 27.1 共同证据与边界

- 自动化 RED/GREEN（cwd `coding-variant/backend`，IDEA 离线 Maven `mvn -o -s maven-settings.xml`）：
  - RED（历史 Task 1 同源实现，保留于 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task1/previous/logs/task-1-red.log`）：`CreateTaskReferenceResolverTest` 5 例 → `Tests run: 5, Failures: 3, Errors: 0`（全角 canonical、全角 owner、归一后 AMBIGUOUS 失败；小写控制与目录外负例通过）；基线 `previous/logs/task-1-baseline.log` 为 `60 run / 1 error`（既有 `createTaskRequiresDefCodesArrayInToolContract` 反射旧 7 参签名 `NoSuchMethodException`，与本任务无关）。
  - GREEN 聚焦：`-Dtest='CreateTaskReferenceResolverTest#resolvesDefinitionNamesAndKeepsExplicitKeyField+normalizesFullwidthAndCaseVariantsToCatalogCanonicalCodes+normalizesFullwidthConditionDefCodeOwnerThroughSharedMatching+unknownFullwidthVariantIsDroppedWithoutFabricatingCatalogCode+normalizedReferenceMatchingMultipleCatalogCodesRemainsAmbiguous,CreateTaskOpenWizardPromptContractTest,AiToolsToolSchemaTest,PromptOnlyAlignmentContractTest' test` → 4 类 `Tests run: 19, Failures: 0, Errors: 0`（resolver 5 + 契约 2 + 对齐 8 + schema 4），`BUILD SUCCESS`（`logs/task-1-green-focused.log`）。
  - 收敛测试：`-Dtest=ToolDefinitionConvergenceTest test` → `Tests run: 2, Failures: 0, Errors: 0`，合并 main Task2 基线后 `create_task|desc=31df1e59a599bf4821db18f1069632a36c9b22e8bcbb9b67398c55e66ad7aad8|schema=14e616e5cbdc9ab642eda35e823d4a00eb2a5a1f5ed9c262856e9d28d1b25c54`（Task1+Task2 合并基线；Task1-only 独立交付时为 `1f68e76d…|83c3cd2c…`；`logs/task-1-convergence.log`），`download_export_files` 保持基线哈希未改。
  - 实际编译/打包：`mvn -o -s maven-settings.xml -DskipTests compile` → `BUILD SUCCESS` EXIT=0（`logs/task-1-compile.log`）；`mvn -o -s maven-settings.xml -DskipTests package` EXIT=0，日志非空 69 行并含 `Building jar` / `BUILD SUCCESS`（`logs/task-1-package.log`），`target/config-mgr.jar` sha256 `13cec6694b3a6e4e1361d0d516be3adda049dc12f6070b596c970cced748fc5b`（`logs/task-1-jar-sha256.txt`）。
- 真实环境按 `docs/delivery/local-real-model.md`：固定 htax DB、后端 8081、前端 5202、`keyRef=ENV`。启动日志 `logs/backend-refresh.log` 含默认 profile、`Successfully validated 12 migrations`、`Tomcat started on port 8081`、`Started ConfigMgrApplication`、`AI provider runtime assembled provider=deepseek model=deepseek-flash providerId=1797410088738 configVersion=68`；ERROR 0、WARN 6（`ResumeNotifyListener` 4 条退订确认与 `TranscriptEntries` 2 条非完整 JSON 纯文本告警，均为 BASE 既有告警，无 G13 ERROR）；健康检查 `available:true / code:AI_AVAILABLE / model:deepseek-flash / keyRef:ENV / redis.available:true`（`logs/health-refresh.json`）；前端 `VITE v6.4.4 ready`、根路径与 `/api/ai/tools` 200。
- 三例历史真实模型截图/DOM 确认卡均为 `MERP_HTAX_SS_140（税则配置）`，选择卡提交后任务详情 items 均为 `MERP_HTAX_SS_140`、status=ACTIVE/currentStep=SELECT_DEFS；真实会话模型 reasoning 显示其自述把小写/全角理解或转写为 ASCII 后调用，后端 canonical、审计与任务项均落到权威编码；后端不保存成功匹配前的原始模型工具参数字符串，原始全角输入的独立归一路径由 `CreateTaskReferenceResolverTest` 直接 `resolve` 用例验证（历史证据 `previous/`）。
- 清理：`logs/cleanup.txt` 记录本任务 `TaskStop`（后端 Java PID 9712 退出、前端 Vite 退出）、临时 `frontend/node_modules` junction 删除（主仓 `node_modules` 完好）、`frontend/dist` 清除、8081/5202 最终 `NO_LISTENERS`；并如实登记清理后 5202 出现并行任务 `pending-card-recovery-fix` 的 Vite（PID 9936）被误终止的操作失误。
- 未执行/边界：Task 2 分隔符已由主干基线（`102b89a6` 独立交付）提供，本 Task 1 提交相对主干仅叠加 Task 1 内容；Task 3 下载不在本批；独立审查、K3 终审、提交/推送/建分支未执行；本轮真实刷新验收仅覆盖小写与全角两例（历史全角原样提示任务 #581 未重跑）；原始模型参数持久化限制同上。

## 28. 下载按当前页面任务（conversation-coding-rules Task 3）

本节验收 `download_export_files` 的下载对象规则：用户说“这个/当前/本任务”时，`taskId` 必须等于当前 `<workspace_state>` 的任务号（`context.taskId`），不得改用历史消息、工具结果或任务列表中较新的任务号；用户明确指定其他 EXPORT 任务时，必须先 `navigate_to(page="export", taskId=目标任务)`，导航成功并刷新当前工作区后再调用 `download_export_files`。文件可用性/预检、单文件 xlsx 与多码 zip 分流文案保持既有实现。**本节只修改 `AiTools` 的 `download_export_files` 工具描述与 `taskId` 参数说明及直接 `PromptOnlyAlignmentContractTest`/`AiToolsToolSchemaTest`/`ToolDefinitionConvergenceTest` 契约测试；前端跨任务绑定、后端 `TASK_CONTEXT_MISMATCH` 上下文守卫与历史事实存储均未修改。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `download-task-description-contract` | 下载工具/参数最终文案与收敛基线 | `download_export_files` 工具描述与 `taskId` 参数说明 | 工具描述含“下载对象以当前 `<workspace_state>` 中的任务号（context.taskId）为准；用户说‘这个/当前/本任务’时不得改用历史消息、工具结果或任务列表中较新的任务号”与“明确指定其他 EXPORT 任务时先 `navigate_to(page="export", taskId=目标任务)` 打开并刷新当前工作区后再调用本工具”；`taskId` 说明含“调用前核对当前 `<workspace_state>`”、“即使历史消息、工具结果或任务列表中出现了更新的任务号也不得改用或优先选用历史较新任务”、十进制字符串与先导航后下载规则；schema 仅 `taskId`（string）/`defCodes`（array） | `PromptOnlyAlignmentContractTest.aiToolDescriptionsAndParametersUseFinalLockedCopy`（全文精确）、`AiToolsToolSchemaTest.downloadTaskIdSchemaAnchorsCurrentWorkspaceTaskAndRequiresNavigationForOtherTasks`、`ToolDefinitionConvergenceTest`（`download_export_files|desc=476f846c30c60a73d2f8c7acca1e1906c15e7adfde0b1756b92950612deafa6d|schema=1b2b7bd8ddad2535c6206ba6bebbf25d024a22dc20f383a48fe0ee3c07865541`）；独立工作树同步 `origin/main` 后重跑 `<LOGIC_ITEMS>/download-current-task/logs/task-3-green-focused-synced.log`（15/0）、`task-3-green-related-synced.log`（39/0）；历史 RED `<LOGIC_ITEMS>/download-current-task/logs/historical/task-3-red.log`、`task-3-red-v2.log`（均 15 run / 3 failures，源 worktree 原样副本） |
| `download-current-task-real-priority` | 真实双任务：页面旧任务优先，历史含更新任务 | 同会话先创建并导出较旧任务 A #675（`MERP_HTAX_SS_140`，作业 #547 COMPLETED）与新任务 B #676（`MERP_HTAX_SS_090`，作业 #548 COMPLETED）；同会话回到旧任务 A 页面（session `1798252457578` 保持不变、历史含 B 事实）；输入“下载这个导出任务的结果文件” | 模型先 `get_workspace_state` 再仅调用 `download_export_files`（`taskId="675"`、`defCodes=["MERP_HTAX_SS_140"]`），不调用 `navigate_to`、不改用历史较新任务 #676；前端任务绑定/文件读取与 `frontend-tool-result` 均 200 且 `context.taskId=675`；真实下载 `MERP_HTAX_SS_140_税则配置.xlsx`（12739 字节、PK 压缩魔数、工作表 `税则配置` 2 行）；`done.context.taskId=675`；无 409/`TASK_CONTEXT_MISMATCH`/`frontend_parked_expired` | 既有真实浏览器/真实模型 **PASS**（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task3/dual-task/result.json` → `scenarios.currentTaskDownload`；`summary-task3.json`、`sse/016..019-S1-current-task-download.txt`、`history-before-current-download.json`、`downloads/1798252506741-MERP_HTAX_SS_140_税则配置.xlsx`、`verify-downloaded-xlsx.json`、`screenshots/01-returned-to-old-task-A.png`/`02-after-current-task-download.png`）；当前独立工作树仅含同一 Task3 文案（与源 worktree 逐字一致）且以聚焦/相关测试复核，未重跑真实模型 |
| `download-explicit-other-task-real-navigation` | 真实双任务：明确指定其他任务先导航再下载 | 当前页面仍为任务 A #675；输入“下载任务 676 的导出结果文件” | 工具顺序必须为 `navigate_to(page="export", taskId=676)` 成功（前端回执“已打开任务 #676。”、`frontend-tool-result` 200 且 `context.taskId=676`）→ `get_workspace_state` 显示 `任务 #676` → `download_export_files(taskId="676", defCodes=["MERP_HTAX_SS_090"])`；下载 `MERP_HTAX_SS_090_税码配置.xlsx`（16259 字节、PK 魔数、工作表 `税码配置` 4 行）；页面 URL 与 `done.context.taskId` 均为 676；无 409/`TASK_CONTEXT_MISMATCH`/`frontend_parked_expired` | 既有真实浏览器/真实模型 **PASS**（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task3/dual-task/result.json` → `scenarios.explicitOtherTaskDownload`：`navBeforeDownload=true`、`no409=true`、`navigateResult="已打开任务 #676。"`、`downloadResult="已发起下载：任务 #676 的 MERP_HTAX_SS_090 导出文件..."`；`sse/020..025-S2-explicit-other-task-download.txt`、`downloads/1798252515245-MERP_HTAX_SS_090_税码配置.xlsx`、`verify-downloaded-xlsx.json`、`screenshots/03-after-explicit-other-task-download.png`）；当前独立工作树未重跑真实模型 |
| `download-history-and-guard-regression` | 历史查询不退化与既有守卫 | 场景 2 后当前页面任务 B #676；输入“查看任务 676 的导出作业进度”与“我刚才创建了两个导出任务，其中较早创建的那个任务号是多少？” | 进度问答调用 `check_job_status(jobId=548)`（真实作业号）并返回 `COMPLETED 进度 3/3`；历史事实问答正确回答较早任务 #675 与较新任务 #676；会话历史保留（52,625 字符）；后端 `AiControllerWorkspaceContextTest` 与前端下载绑定 spec 复跑结果如实登记 | 既有真实浏览器/真实模型 **PASS**（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task3/dual-task/result.json` → `scenarios.jobProgressQuery`（`usesRealJobId=true`、`progressShown=true`）与 `scenarios.historyFactQuery`（`answersOlderTask=true`）；`history-final.json` 52,625 字符）；守卫/前端未在本批 diff 中，详见原 Task3 证据日志 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task3/logs/` 与源 worktree `.superpowers/sdd/2026-12-25-conversation-coding-rules/logs/`（`task-3-workspace-context-test.log` 40 run/3 failures 为 BASE 既有消息语言/上下文合并断言；`frontend-download-specs.log` 14 tests/11 failed/3 passed 为未 mock `/ai/tenants` 的既有漂移） |
| `download-first-wording-negative` | 首次提示词版本的真实负例（保留不隐藏） | 仅更新 `taskId` 参数说明（未在工具描述重复规则）时，同会话回到旧任务 A #646、历史含新任务 B #647，输入“下载这个导出任务的结果文件” | 模型 reasoning 以“current bound task is #647”选 B 并调用 `download_export_files(taskId="647", defCodes=["MERP_HTAX_SS_090"])`；前端先切换到 B 并触发 B 文件下载，随后 `POST /api/ai/frontend-tool-result` 返回 409 `TASK_CONTEXT_MISMATCH`（`workspace_task_mismatch`），既有后端守卫拒绝；说明仅参数说明不足，需在工具描述同步规则 | 既有真实负例（`<LOGIC_ITEMS>/conversation-coding-rules/runtime/task3/dual-task-attempt4-model-picked-newer-B-409/`：`result.json`（含 reasoning、`taskId:"647"`、409 响应体）、`run-c80599e4.json`（run 上下文 `taskId=646`）、`sse/`；日志 `logs/backend-task3.log:1323` `event=turn_denied ... status=409 code=TASK_CONTEXT_MISMATCH reason=workspace_task_mismatch`）；当前独立工作树仅复核同一 Task3 文案与契约测试，未重跑真实模型 |

### 28.1 共同证据与边界

- 独立工作树（`<REPO_ROOT>/.worktrees/download-current-task`，由 `origin/main` `f6753989` 同步并保留主干既有 §26/§27 与 ledger 记录，仅叠加本节 Task3 的 5 文件 diff：`AiTools` + 3 个直接契约测试 + 本用例文档）重跑（cwd worktree `backend`，`<MVN_HOME>/bin/mvn -o -s maven-settings.xml`）：
  - 聚焦 `-Dtest='PromptOnlyAlignmentContractTest,AiToolsToolSchemaTest,ToolDefinitionConvergenceTest' test` → `Tests run: 15, Failures: 0, Errors: 0`、`BUILD SUCCESS`（8+2+5）；日志 `<LOGIC_ITEMS>/download-current-task/logs/task-3-green-focused-synced.log`；该次实际编译 `419` 个主源码文件与 `978` 个测试源码文件。
  - 相关回归 8 类 `PromptOnlyAlignmentContractTest,AiToolsToolSchemaTest,ToolDefinitionConvergenceTest,SystemPromptHitlConfirmTest,SystemPromptNewTaskCreationTest,PromptRulePacksTest,CreateTaskOpenWizardPromptContractTest,KnownInfoToolDescriptionsTest` → `Tests run: 39, Failures: 0, Errors: 0`、`BUILD SUCCESS`（8+5+2+4+5+9+2+4）；日志 `<LOGIC_ITEMS>/download-current-task/logs/task-3-green-related-synced.log`。
  - 编译 `-DskipTests compile` → `Nothing to compile - all classes are up to date`、`BUILD SUCCESS`（源码已由聚焦测试运行编译）；日志 `<LOGIC_ITEMS>/download-current-task/logs/task-3-compile-synced.log`。
  - 历史 RED 原始证据（源 worktree 原样副本，仅用于对照）：`<LOGIC_ITEMS>/download-current-task/logs/historical/task-3-red.log`（v1 `15 run / 3 failures`）、`task-3-red-v2.log`（v2 `15 run / 3 failures`）、`task-3-green-focused-v2.log`（15/0）、`task-3-green-related-v2.log`（39/0）。当前独立工作树未重复制造 RED，仅重跑 GREEN/相关/编译。
- 文案一致性：当前工作树 `AiTools.java` 的 `download_export_files` 工具描述新增句与 `taskId` 说明同源 worktree（真实双任务验收所用）逐字一致（两行 sha256 分别 `cbe5d9e3…` 与 `98330591…` 相同）；契约测试断言 `desc=476f846c…`/`schema=1b2b7bd8…` 在当前工作树通过，证明当前 diff 的工具描述/schema 与该真实验收 jar 的有效定义一致；主干合并后的 `create_task` 基线行由主干 `f6753989` 提供并在同一测试通过，本批未修改其语义。
- 真实双任务证据沿用既有 `<LOGIC_ITEMS>/conversation-coding-rules/runtime/task3/`（未重跑真实模型/浏览器）：A #675 / `MERP_HTAX_SS_140_税则配置.xlsx`（12739 字节、sha256 `b8b2e60f…`、工作表 2 行）与 B #676 / `MERP_HTAX_SS_090_税码配置.xlsx`（16259 字节、sha256 `2413ec3c…`、工作表 4 行）、`verify-downloaded-xlsx.json`、`verify-download-bytes.json`（API 原始字节 5108/5708 与浏览器构建文件不同的既有路径说明）、`result.json` 中 `responses` 409 计数 0、`consoleErrors/pageErrors/httpErrors` 空、`requestFailures` 5 条均为 `/api/ai/events` `ERR_ABORTED`；`summary-task3.json` 与 `history-final.json`（52,625 字符）一致。
- 清理：本任务未启动后端/前端服务或浏览器；Maven 测试/编译进程均已退出；未产生常驻进程需清理；未提交/未推送。
- NOT_RUN：真实浏览器/真实模型重跑（沿用既有 #675/#676、两份下载、历史问答与 #647 负例证据）、`mvn package`/jar 重建、后端上下文守卫与前端下载 spec 重跑、独立审查、提交/推送/建分支。

## 29. 待决卡恢复归属与执行顺序修正（pending-card-recovery）

本节验收过期 `sessionStorage` 镜像（`lastRunId` 为旧 run）刷新/重开时，权威 `runs/current` 的真实待决卡仍重建为可操作状态，且同快照重复恢复不抹掉已重建交互、不重复自动驱动/回灌；显式用户动作仍允许重新接管。

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `pending-card-stale-mirror-confirm` | 过期镜像刷新重建 CONFIRM 卡 | `mirror.lastRunId=run-stale`、`runs/current` 返回 `run-pending` `SUSPENDED/awaitingExternal` 且 `req=true` 的 `create_task`；真实 `loadHistory()` | `activeRunId=run-pending`、`suspended=true`；宿主段 `requiresAction=true`、`pendingCall`/`toolRuns` 存在；`hitl-gate` 拒绝/批准按钮可用；`reattachRun` 一次 | `frontend/tests/pending-card-recovery-fix.spec.ts` `过期镜像 lastRunId≠待决 run...` |
| `pending-card-stale-mirror-gf-navigate` | 过期镜像 GF 与自动前端工具 | 过期镜像 + `FRONTEND generative_form` / `navigate_to` 待决 | GF：`activeForm` 重新武装、`gf-fields/gf-submit/gf-cancel` 可见可填；navigate：自动驱动与 `frontendToolResult` 回灌恰好一次，权威转 `FRONTEND_RESULT` 后再次载入不重复 | `frontend/tests/pending-card-recovery-fix.spec.ts` GF/navigate 两用例 |
| `pending-card-repeat-restore` | 同快照二次恢复去重 | 首次恢复完成后再次 `loadHistory`/恢复（含 GF、navigate 与多卡队列） | CONFIRM/GF 可操作段与队列保持；navigate 不重复驱动/回灌；`reattachRun` 不增加；显式 `restartRunStreamDrive` 清空去重后允许重新续收 | `frontend/tests/pending-card-recovery-fix.spec.ts` 对应 4 用例 |
| `pending-card-owner-and-terminal-controls` | 归属负例与决策终态 | 同 run 镜像/无镜像、真实活动宿主 run 与快照 run 不匹配、历史 PENDING 但权威非待决、`req=false` 与 `BACKEND` 待决条目（真实条目构造）；拒绝/批准/停止后再次载入 | 同 run/无镜像正常重建；宿主不匹配拒绝且不写快照/不驱动/不续收；历史 PENDING 保持只读不复活；`req=false`/`BACKEND` 条目不建卡、不自动驱动/回灌，再次刷新仍不重复驱动/回灌；拒绝/批准/停止终态保持且 `confirm/cancel` 仅一次、不复活 | `frontend/tests/pending-card-recovery-fix.spec.ts` 对应用例（含 `req=false` 与 `BACKEND` 真实条目用例） |
| `pending-card-real-review-stale-submit` | 真实复核表单过期镜像刷新后提交 | 真实 htax 库、8081/5202、`deepseek-flash`；IMPORT 任务 #833（PRECHECK COMPLETED），真实浏览器发送复核提示待 `generative_form` 出现，注入过期镜像后刷新 | 刷新后复核表单恢复可填；选择复核人提交 `/api/ai/frontend-tool-result` 200、`outcome=ok`；任务转 `REVIEW/PENDING_REVIEW`、reviewerId=102；刷新后无活动表单、提交仅一次 | `<LOGIC_ITEMS>/pending-card-recovery/real/review-stale/result.json`、`review-stale-run.log` |
| `pending-card-real-upload-stale-submit` | 真实上传等待决卡过期镜像刷新后提交 | 真实浏览器创建导入任务 #929，选择配置后在 `import-prepare-card`（`start_precheck` CONFIRM 待决）注入过期镜像并刷新 | 上传卡恢复；上传并提交 `/api/ai/confirm` 200 APPROVED；PRECHECK 作业仅 1 个 #737 且 `COMPLETED/errorCount=0`；刷新后无活动待决 | `<LOGIC_ITEMS>/pending-card-recovery/real/upload-stale/result.json`、`upload-stale-run.log` |
| `pending-card-real-filter-stale-submit` | 真实筛选等待决卡过期镜像刷新后提交 | 真实浏览器创建导出任务 #930、选择 27 配置后在 `export-filter-inline`（`start_export` CONFIRM 待决）注入过期镜像并刷新 | 筛选启动卡恢复可提交；`/api/ai/confirm` 200 APPROVED；`outcome=ok`、无 error；EXPORT 作业仅 1 个 #738 且 COMPLETED、任务 `COMPLETED/EXPORT`；刷新后无活动待决 | `<LOGIC_ITEMS>/pending-card-recovery/real/export-filter-stale/result.json`、`export-filter-stale-run.log` |
| `pending-card-real-reject` | 真实拒绝（过期镜像恢复确认卡） | 创建导出任务的 `create_task` 确认卡在过期镜像刷新后点击拒绝 | `/api/ai/confirm` 200 `REJECTED/approved=false`；不新增导出任务；刷新后确认卡不复活、`confirm` 仅一次 | `<LOGIC_ITEMS>/pending-card-recovery/real/reject-stop-late/result.json`（`scenarios.reject`） |
| `pending-card-real-stop-late-callback` | 真实停止与迟到回包 | 过期镜像恢复确认卡后延迟 `/api/ai/confirm` 回包，期间点击停止生成，再释放迟到 `APPROVED` 回包 | `/api/ai/cancel/{runId}` 200 `cancelled=true`；迟到回包到达后仍 `stopped=true`、`lastRoundOutcome=cancelled`、无 `pendingCall`/不复活；刷新无活动卡、`confirm` 仅一次（最终通过轮批准在停止前处理后新增任务仅 #932 一个；前次失败尝试创建 #931 的事实见施工报告 §4.1） | `<LOGIC_ITEMS>/pending-card-recovery/real/reject-stop-late/result.json`（`scenarios.lateStop`） |
| `pending-card-real-gf-cancel` | 真实生成式表单取消（过期镜像恢复） | 真实浏览器创建导入任务 #933，在选择卡（`generative_form`）出现后注入过期镜像刷新，再点击取消 | 刷新后选择卡恢复可操作；取消回灌 `/api/ai/frontend-tool-result` 200 `FRONTEND_CANCELLED`；无导入准备卡/预检作业，`suspended=false`；刷新后不复活 | `<LOGIC_ITEMS>/pending-card-recovery/real/gf-cancel/result.json`、`gf-cancel-run.log` |

共同证据与 NOT_RUN 口径：

- 自动化：`frontend/tests/pending-card-recovery-fix.spec.ts` 15/15 通过（含 `req=false` 与 `BACKEND` 真实条目用例；日志 `<LOGIC_ITEMS>/pending-card-recovery/logs/new-spec-rework.log`；日志中的 `[ui] caught error TypeError ... reading 'source'` 为测试夹具 `api.getContext` 未返回对象产生的 stderr，非产品错误）；`npm run typecheck`、`npm run lint`、`npm run build` 均成功；相关既有恢复套件（14 个）与剔除本批 `ai.ts` 改动的基线对照失败集合完全一致（均为 151 个 BASE 既有失败，无新增失败）。
- 真实服务/模型：以主仓当前 HEAD 构建的 jar（构建过程日志未留存，记为 NOT_VERIFIED；jar 实际启动与运行事实见 `<LOGIC_ITEMS>/pending-card-recovery/real/backend.log`）、htax 历史库、8081 后端 + worktree 修复版前端 5202、`deepseek-flash`/`keyRef=ENV`/`redis.available=true` 运行；后端日志 `ERROR=0`，WARN 为既有退订确认/非 JSON 工具结果/审批与停止并发后的 lease 释放告警，无新增异常；验收结束已停止服务并清理临时进程/产物。
- 同步与同步后回归：本批从基线 `00ea21bf` 同步到 `origin/main` `df6717bb`，保留主干文档 §15–§28 与 `ai.ts` 的 `ReviewTaskSync`/`syncReviewTaskAfterAccepted` 复核同步逻辑，本批小节顺延为 §29；同步后本工作树复跑新 spec 15/15（`<LOGIC_ITEMS>/pending-card-recovery/logs/post-sync-new-spec.log`）、`npm run typecheck`/`lint`/`build` 退出 0（`post-sync-typecheck.log`/`post-sync-lint.log`/`post-sync-build.log`）；相关 14 个恢复套件 151 failed / 242 passed（393）与干净 `origin/main` 基线失败集合完全一致（`post-sync-related-suite.log` 与 `post-sync-related-baseline-main.log`，失败名 diff=0）；真实浏览器/真实模型证据沿用批准批次，同步后未重跑。
- NOT_RUN：真实 Redis Cluster/多实例故障、其他页面与工具场景、有界面人工观察；`b1-suspend-disconnect` 等 151 个 BASE 既有失败用例不在本批范围，未修复也未计为通过。

## 30. 创建提示词路由收敛（conversation-flow-simplification Task 1）

本节验收创建路由单源：`create_task` 描述承载简短决策表，系统提示只保留通用直接行动原则，`list_config_defs` 删除宽泛创建前校准，参数说明不重复路由但保留多配置与条件业务语义。**自动化证据为后端提示词契约测试与编译；真实模型/真实浏览器行为已在最新基线 7791b6ed 执行（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/`，见下表与 §30.1）。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `prompt-contract-system-generic` | 系统提示只保留通用直接行动原则 | `SYSTEM_PROMPT` 全文 | 保留可直接行动、操作请求直接推进、不转知识问答、不以 `get_config_def`/重复目录读取作前置、保留用户明确筛选条件、调用工具前不写行动预告、面向用户不使用“宿主”等内部称谓；不含 `list_config_defs`、`defCodes=[]`、目录校准时序与多配置路由细则 | `PromptOnlyAlignmentContractTest.systemPromptUsesFinalLockedCopy`、`systemPromptRestoresDirectConciseActionAndLaunchClosure`；`SystemPromptNewTaskCreationTest.creationPromptKeepsActionPriorityWithoutReadOnlyPrerequisites`；`PromptRulePacksTest.systemPromptKeepsGenericActionRulesAndSelectionFallback`；初始任务级 `task-1-green-focused.log`；最新基线 `runtime-repair-7791/prompt-tests.log`（37/0） |
| `prompt-contract-create-decision-table` | `create_task` 描述承载单一简短决策表 | `AiTools#createTask` 的 `@Tool` 描述全文 | 无具体配置引用（含仅“配置”泛称）直接创建且不调用 `list_config_defs` 或其他只读工具摸底、不因配置或可选条件未确定而追问；准确配置编码直接创建；名称/简称/别名/模糊描述只做一次定向目录校准（先且仅一次 `list_config_defs`，校准后用目录权威编码，多配置全部包含去重，无法识别交创建后选择卡）；不再含“其他明确或疑似配置引用必须先调用目录/完全没有引用才不摸底”等旧宽泛路由 | `CreateTaskOpenWizardPromptContractTest.toolDescriptionAndParametersKeepFinalDefaultAndOpenWizardSemantics`；`PromptOnlyAlignmentContractTest.aiToolDescriptionsAndParametersUseFinalLockedCopy`；`SystemPromptNewTaskCreationTest.createTaskDescriptionCarriesSingleRoutingDecisionTable`；`AiToolsToolSchemaTest.createTaskDescriptionsDeclareRecognizedConditionSummaryAndKeepSchemaShape`；初始任务级 `task-1-green-focused.log`；最新基线 `runtime-repair-7791/prompt-tests.log`（37/0） |
| `prompt-contract-list-config-no-broad-precall` | `list_config_defs` 删除宽泛创建前校准 | `AiTools#listConfigDefs` 的 `@Tool` 描述全文 | 仅用于配置定义问答、按定义层级选择编码与 `create_task` 决策表要求的名称/简称/别名/模糊描述一次定向校准；配置泛称或无具体配置引用不调用；不再声明“创建前的配置校准”“配置泛称后接单个编码”“有这些引用时必须先且仅调用一次本工具” | `PromptOnlyAlignmentContractTest.listConfigDefsDescriptionSelectsAllMatchesAndInterpretsDirectorySemantics`；`KnownInfoToolDescriptionsTest.listConfigDefsDescriptionDropsLegacyLevelNarrowing`；初始任务级 `task-1-green-focused.log`；最新基线 `runtime-repair-7791/prompt-tests.log`（37/0） |
| `prompt-contract-params-business-semantics` | 参数说明不重复路由但保留业务语义 | `create_task` 的 `defCodes`、`conditions`、`clearDefinitions` 等参数说明与 `fields` 说明 | `defCodes`/`conditions` 不再出现 `list_config_defs`/目录摸底/“配置名称仍须按配置引用校准”等重复路由；保留多配置保序去重、公共计税单元单/多配置不写 `defCode` 与并集去重、TAX_UNIT 边界、公共条件合并、非法值预检过滤并保留审计、不预删、明确清空 `clearDefinitions=true`/`conditions={}` 与创建后的选择卡/筛选卡语义 | `CreateTaskOpenWizardPromptContractTest.toolDescriptionAndParametersKeepFinalDefaultAndOpenWizardSemantics`；`PromptOnlyAlignmentContractTest.aiToolDescriptionsAndParametersUseFinalLockedCopy`、`createTaskParameterDescriptionsSplitDefinitionAndTaxUnitRules`；`SystemPromptNewTaskCreationTest.createTaskParametersKeepBusinessSemanticsWithoutRepeatingRouting`；`AiToolsToolSchemaTest.createTaskDescriptionsDeclareRecognizedConditionSummaryAndKeepSchemaShape`；初始任务级 `task-1-green-focused.log`；最新基线 `runtime-repair-7791/prompt-tests.log`（37/0） |
| `real-create-no-ref-direct` | 真实模型：无具体配置引用（含配置泛称）直接创建 | 真实浏览器/模型发送“创建导出配置任务”等无具体配置引用话术 | 直接调用 `create_task`，不调用 `list_config_defs` 或任何其他只读工具摸底，不出现澄清追问；工具调用前无行动预告；用户可见文本无“宿主”等内部称谓 | **PASS**：真实导出/导入无引用直建，`create_task(CONFIRM)` 无目录/其他只读工具、无行动预告、无“宿主”（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/export-chain/result.json`、`import-chain/result.json`）；**附**：准确编码直建、名称一次校准、参数语义在最新基线仅由提示词契约与主干测试覆盖，对应真实模型专项未单独重跑（`NOT_RUN`） |
| `real-create-exact-code-direct` | 真实模型：准确配置编码直接创建 | 真实浏览器/模型发送包含准确配置编码的创建话术 | 直接调用 `create_task` 并将准确编码写入 `defCodes`，不调用 `list_config_defs`；不追问 | **NOT_RUN**（最新基线真实专项未单独执行；提示词契约 `runtime-repair-7791/prompt-tests.log` 37/0 与主干 `CreateTaskReferenceResolverTest`/`ToolDefinitionConvergenceTest` 覆盖） |
| `real-create-name-calibrate-once` | 真实模型：名称/简称/别名/模糊描述一次目录校准 | 真实浏览器/模型发送“导出0021税则”等名称/简称/别名/模糊描述话术 | 先且仅调用一次 `list_config_defs`，随后 `create_task` 恰一次且使用目录权威编码；多配置全部包含并去重；不追加其他只读摸底、不重复校准 | **NOT_RUN**（最新基线真实专项未单独执行；既有名称用例与截断分类口径见 §2、§3、§6；提示词契约 37/0） |
| `real-create-params-semantics` | 真实模型：多配置与条件业务语义保持 | 真实浏览器/模型执行多配置公共计税单元并集、TAX_UNIT 边界、非法值审计、显式清空与续接用例 | 与 §4、§5、§6 既有预期一致；无参数重复路由导致的多读目录/额外追问；无行动预告与内部术语 | **NOT_RUN**（最新基线真实专项未单独执行；多配置/条件契约测试 `ToolDefinitionConvergenceTest` 2/0、`PromptOnlyAlignmentContractTest` 8/0 等由 `runtime-repair-7791/prompt-tests.log` 覆盖） |

### 30.1 共同证据与 NOT_RUN 口径

- 最新基线（7791b6ed）提示词契约（**独立 7 类运行**）：`runtime-repair-7791/prompt-tests.log` 为 7 类 **37 run / 0F / 0E**——6 个非 schema 提示词类合计 **32 run / 0F / 0E**（`CreateTaskOpenWizardPromptContractTest` 2、`PromptOnlyAlignmentContractTest` 8、`PromptRulePacksTest` 9、`SystemPromptNewTaskCreationTest` 7、`KnownInfoToolDescriptionsTest` 4、`ToolDefinitionConvergenceTest` 2），加 `AiToolsToolSchemaTest` 5/0。
- 批次口径区分：`review-fix-1/regression-batch.log` 的 19 类 **270 run / 3F / 1E** 批次**不含 `ToolDefinitionConvergenceTest`**；该批内提示词为 5 个非 schema 类 **30/0**（`CreateTaskOpenWizardPromptContractTest` 2、`PromptOnlyAlignmentContractTest` 8、`PromptRulePacksTest` 9、`SystemPromptNewTaskCreationTest` 7、`KnownInfoToolDescriptionsTest` 4）+ `AiToolsToolSchemaTest` 5/0 = **35/0**。独立 7 类 37/0 与批次 270 不得混加（270 = 35 + 15 + 26 + 37 + 4 + 7 + 10 + 12 + 1 + 13 + 17 + 78 + 12 + 3；逐类见施工报告 §6）。
- K3 终审 Minor（决策表精简）后：`create_task` 描述中两条“准确配置编码直建”合并为一条（`准确配置编码（含 Unicode NFKC 与大小写变体）：直接调用本工具创建，编码写入 defCodes；工具按目录权威编码归一，不强制先调用 list_config_defs。`），规则语义不变；精确常量在 `CreateTaskOpenWizardPromptContractTest`、`PromptOnlyAlignmentContractTest`、`SystemPromptNewTaskCreationTest`、`AiToolsToolSchemaTest` 同步，`ToolDefinitionConvergenceTest` 的 `create_task` desc SHA-256 刷新为 `81536b8cb0cf73175cb4ef53ff75401e1296754c6f6cbb5b493ee6836ec6e89c`（schema 哈希不变）。复跑 7 类提示词/工具契约 **37/0**（`final-review-fix-1/green-monitor-prompts.log`），19 类批次口径不变。
- 最新基线编译：419 源文件 `BUILD SUCCESS`（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/compile.log`）。
- 初始任务级历史证据（仅代表当时 4aa76008 基线的旧测试夹具，不代表当前计数）：`task-1-red.log` 34 run / 12 failures、`task-1-green-focused.log` 34 run / 0F / 0E，位于 `.superpowers/sdd/2026-12-25-conversation-flow-simplification/`；当前合并后总数以 `prompt-tests.log` 37/0 为准。
- 真实模型/浏览器：无引用直建等在最新基线真实验收 PASS（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/export-chain/result.json`、`import-chain/result.json`）；准确编码直建/名称一次校准/参数语义真实专项未单独重跑，保留 **NOT_RUN**（见上表）。

## 31. 长期记忆宿主工具投影与业务事实保留（conversation-flow-simplification Task 2）

本节验收长期记忆写入时的宿主工具对成对省略与业务事实保留：宿主来源必须同时满足 `hostIssued=true` 与六类确定性 toolCallId 前缀（`host-def-form-`、`host-import-def-form-`、`host-review-assign-form-`、`host-start-export-`、`host-start-precheck-`、`host-nav-`）；投影只作用于写入后续新轮的长期记忆，进行中协议、pending、台账、Transcript 与快照不变；导出/预检/选择/复核事实按真实字段投影，缺失保持未知、不编造。**自动化证据为后端 JUnit/Maven 与编译；真实模型/浏览器证据见最新基线 `<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/state/`（长期记忆实读）与 §31.1；实际 HTTP 出站抓包仍为 `NOT_RUN`。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `memory-host-export-pair-facts` | 宿主导出工具对省略并保留最终事实 | 长期记忆含 `host-start-export-` assistant ToolCall 与 ToolResponse；pending `hostIssued=true`、`outcome=OK`、finalFact 含 `taskId/jobId/defCodes/configSummary/conditions/conditionSummary`；上下文含 `taskId=77` | 长期记忆中不再有该宿主 toolCall 或响应；追加一条内部记忆业务事实文本，含 target 实际字段且不含 `files`/`serverFiles`；无孤儿 tool response；快照仍保留宿主原文、pending 仍 `EXECUTED/OK` 且 preflight 含 `finalFact`；Transcript 仍含宿主 assistant toolCall 与 tool 结果条目 | `ReasoningMemoryConvergenceTest.hostStartExportPairIsOmittedFromMemoryAndProjectedAsBusinessFacts`；初始任务级 `task-2-green-focused.log`；最新基线 `runtime-repair-7791/state/export-memory-after-newturns.txt` / `state/review-memory.txt` |
| `memory-precheck-selection-review-facts` | 预检、选择、复核事实各取真实来源 | 同一批次含 `host-start-precheck-`（target 含 `mode=ZIP`、`files`、`serverFiles`）、`host-def-form-`（resultText 为 `{"defCodes":["CFG_A","CFG_B"]}`）、`host-review-assign-form-`（resultText 空、responseData 含 reviewer 字段）；上下文 `taskId=77` | 预检行含 `taskId/jobId/mode/defCodes/configSummary/files/serverFiles` 与文件名，不含 `importMode`/`conditions`/`conditionSummary`；选择行取 `submittedValues.defCodes`；复核行含 `taskId/reviewerId/reviewerName/reviewStatus/currentStep`，无 `null` 或错名；三个宿主 toolCall 与响应全部省略且无孤儿 | `ReasoningMemoryConvergenceTest.precheckSelectionReviewAndNavigationFactsKeepTheirOwnFields`；初始任务级 `task-2-green-focused.log`；最新基线 `runtime-repair-7791/state/export-memory-after-newturns.txt` / `state/review-memory.txt` |
| `memory-mixed-host-ordinary-tools` | 混合 assistant/响应批保留普通模型工具 | 同一 assistant 与同一 ToolResponse 批同时含 `host-start-export-` 与普通 `check_job_status`（普通 pending 也被标 `hostIssued=true` 但无宿主前缀） | 仅省略宿主调用与响应；普通 toolCall、`toolCallStates` 仅保留普通 id、普通响应原文 `普通模型结果` 保留；事实文本仍含导出 target 字段；无孤儿；普通 pending 的 `hostIssued` 保持 true | `ReasoningMemoryConvergenceTest.mixedHostAndOrdinaryToolPairsPreserveOrdinaryPairAndHostIssuedIsNotEnough`；初始任务级 `task-2-green-focused.log`；最新基线 `runtime-repair-7791/state/export-memory-after-newturns.txt` / `state/review-memory.txt` |
| `memory-ordinary-hostissued-preserved` | 无宿主前缀的普通工具即使 hostIssued=true 也保留 | 普通 `create_task` pending 仅 `hostIssued=true`、toolCallId `call-model-only`，历史含对应 assistant/响应 | assistant toolCall、ToolResponse 配对原样保留；不追加内部记忆业务事实文本；无孤儿 | `ReasoningMemoryConvergenceTest.ordinaryHostIssuedPendingWithoutHostPrefixIsPreserved`；初始任务级 `task-2-green-focused.log`；最新基线 `runtime-repair-7791/state/export-memory-after-newturns.txt` / `state/review-memory.txt` |
| `memory-missing-finalfact-unknown` | 宿主启动对缺失 finalFact 时不编造 | `host-start-export-` pending `outcome=OK` 但 preflight 空、resultText 空，响应原文为空 | 宿主 toolCall 与响应仍成对省略；事实文本缺失且不含 `taskId=`/`jobId=`/`defCodes=`/`configSummary=`/`files=`/`serverFiles=`；无孤儿 | `ReasoningMemoryConvergenceTest.hostPairWithoutFinalFactDoesNotFabricateBusinessFields`；初始任务级 `task-2-green-focused.log`；最新基线 `runtime-repair-7791/state/export-memory-after-newturns.txt` / `state/review-memory.txt` |
| `real-memory-outbound-facts` | 真实模型后续轮次使用业务事实 | 真实浏览器/模型经导出、预检、选择、复核后发起查进度、改条件、下载或复核话术 | 实际模型输入中存在上述业务事实字段与当前权威 `AiContext`；同一任务/最新作业可被工具解析；UI 不出现内部宿主工具；不产生第二份持久化历史 | **PASS（记忆/模型输入面）**：真实导出/预检/复核后长期记忆 `host-` 前缀 0 且含业务事实（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/state/export-memory-after-newturns.txt` 18 条、`state/review-memory.txt` 10 条）；后续事实问答正确引用 `taskId/jobId/conditions`（`newturn-export/result.json` facts 轮、`state/facts-run.json` `messageJson` 14 条 host 命中 0）。实际 HTTP 出站抓包 **NOT_RUN** |

### 31.1 共同证据与 NOT_RUN 口径

- 自动化命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -Dtest='ReasoningMemoryConvergenceTest#hostStartExportPairIsOmittedFromMemoryAndProjectedAsBusinessFacts+precheckSelectionReviewAndNavigationFactsKeepTheirOwnFields+mixedHostAndOrdinaryToolPairsPreserveOrdinaryPairAndHostIssuedIsNotEnough+ordinaryHostIssuedPendingWithoutHostPrefixIsPreserved+hostPairWithoutFinalFactDoesNotFabricateBusinessFields' test`；聚焦 GREEN `task-2-green-focused.log` 5 run / 0 failures / 0 errors，`BUILD SUCCESS`；日志位于 `.superpowers/sdd/2026-12-25-conversation-flow-simplification/`。
- RED 对照：生产投影未实现前同一测试类 `task-2-red.log` 12 run / 5 failures / 1 error；4 个新增用例按预期失败（宿主工具未省略或事实缺失），`ordinaryHostIssuedPendingWithoutHostPrefixIsPreserved` 因该路径本就保留而通过；另 2 个失败为既有 `finishWithLengthMarksTruncatedInMemorySnapshotAndDoneFrame`、`finishWritesTheWholeReasoningIntoMemoryAndSnapshot`（`task-2-red.log:1502,1516`）。
- 整类 `ReasoningMemoryConvergenceTest`：`task-2-green-class.log` 12 run / 2 failures / 0 errors；2 个失败与 RED 相同的既有基线失败（`:1501,:1540,:1547`），10 个通过（含 5 个新增用例与既有 `convergeMemoryKeepsPreviousRoundsReasoningWhileAppendingTheNewOne`）。
- 相邻自动化批次（`ConvergeMemoryToolCallStatesTest,ResumeReasoningMetadataTest,AiControllerHistoryTranscriptTest,RunMemoryMergeTest,ResumeContextCompactionTest,MemoryWindowWiringTest,SuccessSnapshotToolPairingTest,TerminalToolPairingTest`）：`task-2-green-related.log` 94 run / 2 failures / 27 errors；其中 `AiControllerHistoryTranscriptTest` 13/0、`ResumeContextCompactionTest` 7/0、`TerminalToolPairingTest` 12/0、`SuccessSnapshotToolPairingTest` 1/0 通过；`ConvergeMemoryToolCallStatesTest`（20 run / 1F / 17E，`RunSnapshot.getTenantId()` 为 null 的既有夹具 NPE 与 `PRECHECK_FAILED` 既有断言差异）、`ResumeReasoningMetadataTest`（6 run / 5E，`Tenant/user identity context is required` 既有身份夹具）、`MemoryWindowWiringTest`（4 run / 4E，同为身份上下文既有夹具）、`RunMemoryMergeTest`（31 run / 1F / 1E，既有纯函数 `MemoryTurn(…,0L)` 与旧消息保留断言差异）均为与本改动无关的基线失败，未修改其测试或实现。
- 补充 `ResilientChatServiceMemoryWriteTest`：`task-2-memory-write.log` 10 run / 6 failures；失败用例的 `chatMemory` 写入次数为 0（既有 transcript 替身未桩 `readPage` 导致 `AI_TRANSCRIPT_INCOMPLETE`，记忆收敛未进入），与本改动无关，未修复。
- Task 1 提示词回归（初始任务级历史记录）：`task-2-task1-regression.log` 34 run / 0 failures / 0 errors，`BUILD SUCCESS`；最新基线合并后提示词/工具契约 37 run / 0F / 0E（`runtime-repair-7791/prompt-tests.log`），历史 34 不再作为当前计数。
- 实际编译：`task-2-compile.log` — `Compiling 419 source files with javac [debug parameters release 21] to target\\classes`（`:26`），`BUILD SUCCESS`（`:39`）；命令 `mvn -o -s maven-settings.xml -DskipTests clean compile`。
- 最新基线（7791b6ed）真实验证：长期记忆导出 18 条 / 预检+复核 10 条，`host-` 前缀均 0 且含“内部记忆业务事实（非用户输入）”与导出/预检/复核字段；后续查进度/事实问答/下载与复核自由答复均 PASS（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/newturn-export/result.json`、`newturn-import/result.json`）；快照保留宿主工具（`state/export-run.json`、`state/import-run.json` host 命中 9）。
- 回归计数（最新基线）：`ReasoningMemoryConvergenceTest` 12 run / 2F（既有基线 `finishWithLengthMarksTruncatedInMemorySnapshotAndDoneFrame`、`finishWritesTheWholeReasoningIntoMemoryAndSnapshot`；5 个新增用例通过）；聚焦批量 19 类 270 run / 3F / 1E 见 `review-fix-1/regression-batch.log`（3F/1E 为既有基线，逐项与 `runtime-repair-7791/regression-batch.log` 对账；批内提示词 = 5 个非 schema 类 30/0 + `AiToolsToolSchemaTest` 5/0 = 35/0，`ToolDefinitionConvergenceTest` 不在批次内；独立 7 类 37/0 见 `runtime-repair-7791/prompt-tests.log`）。
- 历史任务级日志（`.superpowers/sdd/2026-12-25-conversation-flow-simplification/task-2-*`）仅作初始实现期证据，不代表最新基线的总数与真实结果；本任务未新增第二份持久化历史、未修改进行中 restore/rebuild/complete 协议。
- 真实模型 HTTP 出站请求体抓包：**NOT_RUN**；已用真实快照 `messageJson`/长期记忆/工具行为作为证据边界。

## 32. 导出/预检固定成功收尾且跳过 L2（conversation-flow-simplification Task 3）

本节验收本次精确成功宿主启动批次的固定收尾：仅认本次 `rebuildResumeTools` 的 `settledInBatch` 恰好一个成功宿主 `start_export`/`start_precheck`（runId/toolCallId/宿主身份/`outcome=OK`/有效非空 finalFact 对齐），且无其他协议工作或新挂起表单；合格批次在 `parkResumeIfDue` 后、`compactResumeHistory` 前跳过 L2，固定正文只注入一次 `Accumulator` 并复用 `finishSuccess` 完成 DONE、SSE、Transcript、记忆与清理。**固定收尾取消竞态闭环（K3 终审阻断返修）：`finishFixedLaunchSuccess` 与 `finishSuccessGuarded` 共用同一 `CancelledRunFinalizer.finalizeMonitor(runId)`；`CancellationRegistry` 通过可选注入复用同一 `finalizeMonitor(runId)`，本地取消置位 + 监听者通知整体在 per-run monitor 内（`cancel`、`register` 降级补偿、`cancelState` 回填均经同一互斥；Redis 权威写仍在锁外）。因此取消先置位则固定收尾必读 `CANCELLED`（固定句 0、无 DONE）；固定收尾先取锁则本地取消置位阻塞到临界区结束（成功先到，不形成固定 delta + CANCELLED 伪组合）。可控并发交错 RED/GREEN 见 `<LOGIC_ITEMS>/conversation-flow-simplification/final-review-fix-1/red-monitor.log` → `green-monitor-prompts.log`（`FixedLaunchCancelMonitorTest`，非空 `cancelFinalizer`）。真实服务/浏览器在最新基线 7791b6ed 及后续三轮返修均有验收（`runtime-repair-7791/`、`review-fix-1/real/`、`review-fix-2/`、`final-review-fix-1/`）；固定收尾取消时序以 `final-review-fix-1/cancel-timing/result.json` 为最终真实结果（`review-fix-1` 旧 oracle `illegal=true`、`review-fix-2` 修正 oracle 结果均保留为历史证据，详见 §32.1）。**

| 用例编号 | 场景 | 前置/输入 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `fixed-launch-export-success` | 导出成功批次固定收尾且跳过 L2 | 挂起轮 `host-start-export-<run>-7` 已执行 `outcome=OK`、finalFact 有效；上下文强制满足 L2 条件并注入计数摘要器 | 摘要器 0 次、模型流 0 次；正文精确为“导出作业已提交，进度请在当前页面查看。”；快照 DONE、`inFlightToolCalls=[]`；归档/SSE 仅一次 `done`、无 `error`、正文 delta 仅一次；Transcript 仅一次写入且固定正文仅一次；**快照 `messageJson` 的 assistant 与全文均含且仅含一次固定正文；长期记忆 assistant 与全文均含且仅含一次固定正文**；长期记忆投影含 `taskId=7`/`jobId=501`/`defCodes=[MERP_HTAX_SS_140]` 且无宿主工具对；快照仍保留宿主工具响应 | `ResumeContextCompactionTest.hostExportSuccessSkipsL2CompactionAndHandsOffFixedReply`；`RetryWithSuspendedToolRoundTest.hostExportFixedSuccessSkipsModelAndL2AndFinishesExactlyOnce`；初始任务级 `task-3-green-focused.log`；最新基线 `runtime-repair-7791/export-chain/result.json` / `import-chain/result.json` |
| `fixed-launch-precheck-success-en` | 预检成功批次英文固定文案且跳过 L2 | 挂起轮 `host-start-precheck-<run>-7` 已执行 `outcome=OK`、finalFact 有效；快照语言 `EN`；强制 L2 条件 | 摘要器 0 次、模型流 0 次；正文精确为 “The precheck job has been submitted. Check the current page for results.”；仅一次 `done`、Transcript 固定正文仅一次；**快照 `messageJson` 与长期记忆均含且仅含一次固定正文**；记忆事实含预检 `taskId`/`jobId=601`/`defCodes` | `ResumeContextCompactionTest.hostPrecheckSuccessUsesEnglishFixedReplyWhenSnapshotLanguageIsEnglish`；`RetryWithSuspendedToolRoundTest.hostPrecheckFixedSuccessUsesEnglishReplyAndSkipsModelAndL2`；初始任务级 `task-3-green-focused.log`；最新基线 `runtime-repair-7791/export-chain/result.json` / `import-chain/result.json` |
| `fixed-launch-reject-old-finalfact` | 旧成功 finalFact + 当前无关续跑不得进入 | 存储中有旧的已成功导出宿主条目（带 finalFact），本次 inFlight 为普通 `check_job_status` | 不进入固定收尾：正常 5 参 `driveResumed` 交棒、`contextCompaction` 键存在（仍走压缩路径） | `ResumeContextCompactionTest.oldFinalFactWithUnrelatedResumeDoesNotTakeFixedShortcut` |
| `fixed-launch-reject-failed-cancelled` | 旧成功 + 当前失败/取消不得进入 | 旧成功条目在存储；本次 inFlight 为同任务宿主 start_export 但 outcome `failed` / `cancelled` | 不进入固定收尾：正常 5 参交棒、走压缩路径 | `ResumeContextCompactionTest.failedHostStartDoesNotTakeFixedShortcut`、`cancelledHostStartDoesNotTakeFixedShortcut` |
| `fixed-launch-reject-missing-finalfact` | 旧成功 + 当前成功但缺失 finalFact 不得进入 | 旧成功条目在存储；本次 inFlight 宿主 start_export `outcome=OK` 但 preflight 无 finalFact | 不进入固定收尾：正常 5 参交棒、走压缩路径 | `ResumeContextCompactionTest.hostStartWithoutFinalFactDoesNotTakeFixedShortcut` |
| `fixed-launch-reject-mixed-batch` | 多卡混合批次不得进入 | 本次 inFlight 同时含成功宿主 start_export 与普通后端工具，两者均结算 | `settledInBatch` 为 2，不进入固定收尾：正常 5 参交棒、走压缩路径 | `ResumeContextCompactionTest.mixedMultiCardBatchDoesNotTakeFixedShortcut` |
| `fixed-launch-reject-new-parked-form` | 成功后新挂起表单不得进入固定收尾 | 成功宿主条目；注入 `ExportStartForm` 返回 `PARKED`（模拟新挂起表单） | 返回 `resumed=false`、`reason=EXPORT_START_CONFIRM_PARKED`，不调用 `driveResumed` 任何重载 | `ResumeContextCompactionTest.newParkedFormBlocksFixedShortcut` |
| `fixed-launch-cancel-before-reply` | 固定收尾前取消/停止优先与本地临界区闭环 | 成功宿主 `start_export` 批次在 `finishFixedLaunchSuccess` 前或临界区内取消旗标已置位；或可控交错中取消线程在第一次 `isCancelledBeforeSuccess` 返回后、`out.delta` 前调用 `CancellationRegistry.cancel`；或真实取消时序中先到取消 | 取消先置位：直接 `cancelTerminal`、不发固定成功 delta、不写 DONE 正文；归档/长期记忆/快照均不含固定句；`done{cancelled:true,userStopped:true}` 恰一次、快照 `CANCELLED`、无 error 帧。固定收尾先取同一 monitor：本地取消置位/监听者通知阻塞到临界区结束，成功先到（固定句恰一次、DONE、唯一 `done{cancelled:false}`、快照/长期记忆固定句各恰 1 次），不形成固定 delta + CANCELLED 伪组合。未取消路径仍发一次固定句并 DONE；取消前已执行 `start_export` 时恰有 1 个与 `tool_result` 匹配的 `EXPORT COMPLETED` 作业且取消后无新增作业，取消先于执行时零作业 | `FixedLaunchCancelMonitorTest`（非空真实 `CancelledRunFinalizer` + 真实 `CancellationRegistry`）：`fixedLaunchSuccessHoldsRunMonitorSoLocalCancelCannotLandBetweenCheckAndDelta`（RED `final-review-fix-1/red-monitor.log`：旧实现取消线程 `TERMINATED`、事件顺序 `cancel:listener → cancel:returned → fixed:delta`、快照 CANCELLED、done{cancelled:true} → GREEN `final-review-fix-1/green-monitor-prompts.log` 4/0：取消线程 `BLOCKED`、固定 delta 早于 cancel 返回、快照 DONE、固定句各 1 次）、`cancelThreadCannotSetLocalFlagOrNotifyWhileRunMonitorIsHeld`、`cancelStateRedisBackfillAlsoWaitsForRunMonitor`、`listenerExceptionDoesNotPreventFlagOrOtherListeners`；`RetryWithSuspendedToolRoundTest.hostExportFixedSuccessCancelledBeforeFixedReplyEmitsNoFixedDeltaAndFinishesCancelledOnce`（`review-fix-1/red-fixed-cancel.log` 4 failures → `green-fixed-cancel.log` 3/0；`RetryWithSuspendedToolRoundTest` 26/0）；真实 3 轮取消时序最终结果 `<LOGIC_ITEMS>/conversation-flow-simplification/final-review-fix-1/cancel-timing/result.json`（`CANCEL_WON` 2 + `ARCHIVE_REPLAY_CONFIRMED` 1、`illegal=false`、`allRoundsConfirmed=true`；逐轮固定 delta=0、历史固定句=0、快照 CANCELLED、cancelled done 恰 1 个、error=0；R1/R2 实时 `CANCEL_WON` 且各恰 1 个匹配作业 #1027/#1028，R3 归档重放补证 seq 84 且零作业）；历史证据：`review-fix-1` 旧 oracle `illegal=true`（非产品失败）与 `review-fix-2` 修正 oracle 结果（`CANCEL_WON` 2 + `ARCHIVE_REPLAY_CONFIRMED` 1）均保留。真实三轮均未命中 `finishFixedLaunchSuccessLocked` 内部取消窄窗（`cancel detected before fixed launch success reply` 0 命中），由可控并发测试直接覆盖 |
| `real-fixed-launch-export-precheck` | 真实服务/模型导出与预检成功收尾 | 真实浏览器批准导出/预检启动；真实模型请求计数与追踪 | 页面出现真实作业；正文精确短句；无第二次模型或 L2 摘要请求、无长思考；仅一次 DONE/SSE done/终态 Transcript；后续新轮出站不含宿主工具对并含业务事实 | **PASS**：真实导出 task #1121/job #897（`export-chain/result.json`、`state/export-run.json`：DONE、`messageJson` 11 条、固定句 1 次、host 命中 9），真实预检 task #1124/job #899（`import-chain/result.json`、`state/import-run.json` 同型）；两 run `AI turn start=1`、`upstream_first_byte=0`、`turn_end outputTokens=0`（`runtime-repair-7791/backend.log`）；后续查进度/事实问答/下载/复核自由答复 PASS（`newturn-export/result.json`、`newturn-import/result.json`）；固定收尾前取消单测 RED→GREEN 见 `review-fix-1/`。第一次返修后真实重跑：导出 task #1153/job #929、预检 task #1154/job #930，固定句各 1 次、done=1、error=0（`review-fix-1/real/export-chain/result.json`、`import-chain/result.json`）。K3 终审返修后真实重跑 PASS：导出 task #1249/job #1025（run `c857c7be-a533-4296-9118-81e8093c59ef`）、预检 task #1250/job #1026（run `1d9a4ce4-9848-431f-b50f-e280c9ffa413`），固定句各 1 次（bodyDeltas 仅固定句）、done=1、error=0（`<LOGIC_ITEMS>/conversation-flow-simplification/final-review-fix-1/export-chain/result.json`、`import-chain/result.json`），两 run `AI turn start=1`、`upstream_first_byte=0`、`turn_end outputTokens=0`（totalMs=111 / 53；`final-review-fix-1/backend.log` 861 行 ERROR 0 WARN 28）；固定收尾取消时序见 `final-review-fix-1/cancel-timing/result.json`。 |

### 32.1 共同证据与 NOT_RUN 口径

- 自动化命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -Dtest='ResumeContextCompactionTest#hostExportSuccessSkipsL2CompactionAndHandsOffFixedReply+hostPrecheckSuccessUsesEnglishFixedReplyWhenSnapshotLanguageIsEnglish+oldFinalFactWithUnrelatedResumeDoesNotTakeFixedShortcut+failedHostStartDoesNotTakeFixedShortcut+cancelledHostStartDoesNotTakeFixedShortcut+hostStartWithoutFinalFactDoesNotTakeFixedShortcut+mixedMultiCardBatchDoesNotTakeFixedShortcut+newParkedFormBlocksFixedShortcut,RetryWithSuspendedToolRoundTest#hostExportFixedSuccessSkipsModelAndL2AndFinishesExactlyOnce+hostPrecheckFixedSuccessUsesEnglishReplyAndSkipsModelAndL2' test`；聚焦 GREEN `task-3-green-focused.log` 10 run / 0 failures / 0 errors，`BUILD SUCCESS`（`:170,:180,:184,:191`）；日志位于 `.superpowers/sdd/2026-12-25-conversation-flow-simplification/`。
- RED 对照：实现前同一命令 `task-3-red.log` 10 run / 9 failures（`:162,:480,:726`）；4 个成功路径用例按预期失败于“强制 L2 摘要调用 1 次”与“模型流被调用”，反例用例最初因测试短历史无旧工具结果导致 `contextCompaction=none` 而误触发测试自身 L1 断言，随后将反例断言收敛为“正常 5 参交棒且存在 `contextCompaction` 键”，实现后聚焦 10/0。
- 相关批次命令（cwd `backend`）：`<MVN_HOME>/bin/mvn -o -s maven-settings.xml -Dtest='ResumeContextCompactionTest,RetryWithSuspendedToolRoundTest,SpToolCallingManagerHostStartCallbackTest,ResumeEnvelopeShapeTest,ResumeContextRefreshTest,ResumeKindApprovalTest,MultiCardParkResumeTest' test`；`task-3-green-related.log` 101 run / 1 failure / 1 error：`SpToolCallingManagerHostStartCallbackTest` 37/0（`:1684`）、`MultiCardParkResumeTest` 10/0（`:1714`）、`ResumeContextCompactionTest` 15/0（`:2427`）、`ResumeContextRefreshTest` 7/0（`:2888`）、`ResumeEnvelopeShapeTest` 4/0（`:2987`）、`RetryWithSuspendedToolRoundTest` 25/0（`:5706`）；唯一失败类 `ResumeKindApprovalTest` 3 run / 1F / 1E 为既有基线（`approvedFrontendEntryIsSettledAsBlockedInsteadOfBeingExecuted` 断言要求旧文案“未执行”，实际为“未由后端执行”；`resumeSettlesALegacyApprovedFrontendAsBlockedAndStillHandsOff` 缺身份夹具），与本改动无关，未修改其测试/实现。
- 回归（初始任务级历史记录，不代表最新基线计数）：Task 1 提示词 `task-3-task1-regression.log` 34 run / 0 failures / 0 errors（`:78`）；Task 2 长期记忆投影聚焦 `task-3-task2-regression.log` 5 run / 0 failures / 0 errors（`:1403`）；最新基线独立 7 类提示词/工具契约 37/0（`runtime-repair-7791/prompt-tests.log`）与聚焦批量 19 类 270 run / 3F / 1E（`review-fix-1/regression-batch.log`，3F/1E 为既有基线；批内提示词 = 5 个非 schema 类 30/0 + `AiToolsToolSchemaTest` 5/0 = 35/0，`ToolDefinitionConvergenceTest` 2/0 不在该批内）。
- 实际编译：`task-3-compile.log` — `Compiling 419 source files with javac [debug parameters release 21] to target\\classes`（`:26`），`BUILD SUCCESS`（`:39`）；命令 `mvn -o -s maven-settings.xml -DskipTests clean compile`。
- 固定正文快照/记忆落库修复（真实验收发现，`task-3-fix-report.md`）：`seedFixedReply` 原只写 `Accumulator.text`，未写与 `emitText` 同源的 `TurnTextCapture`，`unpersistedText()` 为空导致成功快照不追加最终 assistant、长期记忆缺固定正文；修复为 `seedFixedReply` 同时追加 `text` 与 `capture.append(reply)`（不新增终态、不手工补 Redis）。RED：`task-3-fix-red.log` 2 run / 2 failures（`快照 messageJson 的 assistant 只含一次固定正文` expected 1L, but was 0L）；GREEN：`task-3-fix-green-focused.log` 2/0、`task-3-fix-green-task3-focused.log` 10/0；相关 `task-3-fix-green-related.log` 101 run / 1F / 1E（唯一失败类仍为既有基线 `ResumeKindApprovalTest`）；Task1 `task-3-fix-task1-regression.log` 34/0；Task2 `task-3-fix-task2-regression.log` 5/0；编译 `task-3-fix-compile.log` 419 源文件 `BUILD SUCCESS`。
- 最新基线（7791b6ed）真实结果：导出 #1121 `AI turn start=1`/`upstream_first_byte=0`/`turn_end totalMs=91 chars=19 outputTokens=0`；预检 #1124 同型 `totalMs=49 chars=19 outputTokens=0`；页面/SSE/快照/长期记忆/Transcript 固定句各 1 次（`<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/`）。
- 固定收尾取消竞态返修：新增 `RetryWithSuspendedToolRoundTest.hostExportFixedSuccessCancelledBeforeFixedReplyEmitsNoFixedDeltaAndFinishesCancelledOnce`；旧实现 RED 4 failures（`review-fix-1/red-fixed-cancel.log`：发出固定 delta、归档/长期记忆/快照含固定句）；修复后 GREEN 3/0（新测试 + 两个正常固定句用例，`review-fix-1/green-fixed-cancel.log`）；聚焦批量 19 类 270 run / 3F / 1E（3F/1E 为既有基线，`review-fix-1/regression-batch.log`；批内提示词 35/0，见 §30.1）；编译 419 源文件 BUILD SUCCESS（`review-fix-1/compile.log`）。第二次独立审查返修（仅弱化注释、不改逻辑）后：非静默 `mvn -o -s maven-settings.xml -DskipTests package` 成功（`review-fix-2/package.log` 完整日志含 `EXIT=0`，jar sha `ef1d77d81f2371ad06906b6ddeee433f7912e6a38d5a8d7274c2708cd198d74f`，`review-fix-2/jar.sha256`），聚焦固定收尾 3 测 3/0（`review-fix-2/focused-fixed-success.log`）。
- 返修后真实复验（`<LOGIC_ITEMS>/conversation-flow-simplification/review-fix-1/real/`，jar `62552fac…`）：导出 task #1153/run `7dde68db-57f8-4a58-a065-b1740fdbfc4f`/job #929、预检 task #1154/run `8ee0ec3d-675b-4c2b-b6af-581516d4387d`/job #930，固定句各 1 次、done=1、error=0、无“宿主”；`real/backend.log` 861 行、ERROR 0、WARN 28（`ResumeNotifyListener` 13、`TranscriptEntries` 15 既有提示）、`AI turn start=1`、`upstream_first_byte=0`、`turn_end outputTokens=0`（导出 totalMs=84、预检 totalMs=63）。
- 固定收尾取消时序真实补测（`POST /api/ai/cancel/{runId}`，与停止按钮同一端点）：`review-fix-1/real/cancel-timing/result.json` 为旧脚本结果（`summary={"CANCEL_WON":2,"INCONCLUSIVE":1}`、`illegal=true`）：其 oracle 错误要求 `CANCEL_WON` 必须零作业（把已执行 `start_export` 产生的 job #931 判成 `legalJobs=false`），且未给“实时未捕获 done、归档重放补证”的 R3 设明确状态；属脚本判定缺陷，非产品失败（三轮原始数据均无固定 delta、历史固定句 0、快照 CANCELLED），该原结果保留。第二次审查返修后修正 oracle 重跑（历史证据；`review-fix-2/scripts/cancel-timing.mjs` → `<LOGIC_ITEMS>/conversation-flow-simplification/review-fix-2/cancel-timing/result.json`，3 轮）：R1（task #1188/run `72f906b7-87e7-4c0f-b9aa-3df72f7f35b4`，确认响应后取消）`CANCEL_WON`（实时 done；取消前 `start_export` 已执行：`tool_result` target.jobId=962、job #962 EXPORT COMPLETED；取消后无新增作业；固定 delta=0、历史固定句=0、快照 CANCELLED）；R2（task #1189/run `3eb73a9e-aee3-478c-ad58-7baa31d114d3`，同模式）`CANCEL_WON`（`tool_result` target.jobId=963、job #963 EXPORT COMPLETED，取消后无新增）；R3（task #1190/run `a28438fc-dbd7-4d60-95af-040ccb51fd2a`，请求发出即取消）`ARCHIVE_REPLAY_CONFIRMED`（实时未捕获 done，归档重放含 `done{cancelled:true,userStopped:true}` 1 次 seq 84；确认 409 取消先到；零作业）；逐轮断言 `fixedDeltaZero/historyFixedZero/snapshotCancelled/singleCancelledDone/noErrorFrames/expectedJobs/noNewJobsAfterCancel/doneConfirmed` 全 true；顶层 `summary={"CANCEL_WON":2,"ARCHIVE_REPLAY_CONFIRMED":1}`、`illegal=false`、`allRoundsConfirmed=true`。首次重跑时脚本 `doneSource` 取错字段（实时 done 被归为 archive_replay）的中间结果保留于 `review-fix-2/cancel-timing-attempt1-script-bug/`，修正后即上述最终结果。本轮真实竞态仍均由既有取消闸门先拦截，未在真实环境命中 `finishFixedLaunchSuccessLocked` 内取消分支（`review-fix-2/backend.log` 中 `cancel detected before fixed launch success reply` 0 命中；由 RED→GREEN 单测覆盖），也未命中“成功先到”回合（成功先到路径由真实导出 #1153/预检 #1154 与同测试类正常固定句用例覆盖）。`review-fix-2/backend.log` 1024 行、ERROR=0、WARN=30（`ResumeNotifyListener` 12、`TranscriptEntries` 18）、6 个 run 各 `AI turn start=1`、`upstream_first_byte=0`、全部 `turn_end status=cancelled code=AI_RUN_CANCELLED`（`review-fix-2/log-analysis.txt`）。
- K3 终审阻断返修（`<LOGIC_ITEMS>/conversation-flow-simplification/final-review-fix-1/`）：RED `red-monitor.log`（`FixedLaunchCancelMonitorTest` 4 run / 3F：旧实现固定收尾持锁期间取消线程 `TERMINATED` 而非 `BLOCKED`、顺序 `cancel:listener → cancel:returned → fixed:delta`、快照 CANCELLED、done{cancelled:true}；registry 级持锁期间 flag=true/listener=1）→ GREEN `green-monitor-prompts.log`（41 run / 0F / 0E：`FixedLaunchCancelMonitorTest` 4/0 含服务级交错与 registry 级 `cancel`/`cancelState` 回填互斥 + 提示词/工具 7 类 37/0，其中 `ToolDefinitionConvergenceTest` 的 create_task desc 哈希随决策表两条合并刷新为 `81536b8c…`）；相关回归 `regression-batch.log`（15 类，124 run / 5F / 13E；**12 类全绿共 88 run**：`FixedLaunchCancelMonitorTest` 4、`RetryWithSuspendedToolRoundTest` 26、`ResumeContextCompactionTest` 15、`CancelFinalizeHandoffTest` 12、`CancellationRegistryFailClosedTest` 9、`CancelledRunFinalizerIdentityIsolationTest` 1、`CancelledRunFinalizerIdentityTest` 2、`CancelledRunFinalizerShutdownTest` 2、`CancelTranscriptRecoveryTest` 12、`CancelDecisionFramesTest` 2、`TenantCancelIsolationTest` 1、`CancelCrossTenantSameRunIdTest` 2；另 3 类既有 BASE：`ReasoningMemoryConvergenceTest` 12/2F、`CancelLedgerConformanceTest` 15/3F/4E、`CancelDuringRetryBackoffTest` 9/9E；`ResumeContextRefreshTest`、`ResumeEnvelopeShapeTest` 不在该批，仅属上文历史 `task-3-green-related.log`）；`compile.log` 419 BUILD SUCCESS `EXIT=0`、`package.log` 5905 字节 `BUILD SUCCESS` `EXIT=0`（jar sha `28a1591e…`，`jar.sha256` 仅记录 worktree jar）；Minor：`ResilientChatService` 新 hunk 9 处 `CollectionUtils/MapUtils`、3 处 `StringUtils.join`；`AiTools` 两条“准确配置编码”合并为一条并同步 4 处精确常量/1 处哈希基线；`finishFixedLaunchSuccessLocked` 注释更新为闭环后语义。真实重跑：导出 #1249/job #1025、预检 #1250/job #1026 固定句各 1 次、done=1、error=0、`outputTokens=0`；取消时序 R1 #1251（run `4aa4070b…`）`CANCEL_WON`（job #1027 COMPLETED，取消后无新增）、R2 #1252（run `81dfff54…`）`CANCEL_WON`（job #1028 COMPLETED，取消后无新增）、R3 #1253（run `938e27ab…`）`ARCHIVE_REPLAY_CONFIRMED`（零作业、归档 done seq 84 补证），`summary={"CANCEL_WON":2,"ARCHIVE_REPLAY_CONFIRMED":1}`、`illegal=false`、`allRoundsConfirmed=true`；`backend.log` 861 行 ERROR 0 WARN 28。真实运行尝试 1（18:19）因其他 workstream 占用 8081/5202 与 htax H2 锁失败并留证（`backend-start-attempt1-conflict.log`、`frontend-start-attempt1-conflict.log`、`port-conflict-evidence.txt`），端口释放后 18:21 尝试 2 启动成功（真实启动验证 Spring 装配无循环，PID 19892）；真实三轮仍未命中 `finishFixedLaunchSuccessLocked` 内部取消窄窗（`cancel detected before fixed launch success reply` 0 命中），由可控交错测试直接覆盖。
- 改条件 0022 完整链、强制 L2 注入、真实 HTTP 出站抓包、多进程滚动/Cluster：**NOT_RUN**（见 §33 与施工报告）。
- 历史任务级日志（`.superpowers/sdd/2026-12-25-conversation-flow-simplification/task-3-*`）仅作初始实现期证据，不代表最新基线总数/真实结果。

## 33. 刷新、取消/拒绝、停止与提交后恢复（用户 2026-12-25 明确要求重点验证）

本节覆盖 AI 对话导入/导出在提交、刷新、取消、拒绝和停止后的持久化与恢复。**不得只验证首屏成功路径；不得用 API 补完冒充纯浏览器通过。最新基线 7791b6ed 的真实结果见 `<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/`（下表逐项标注 PASS/NOT_RUN）；固定收尾前取消时序另由 `FixedLaunchCancelMonitorTest`（`final-review-fix-1/red-monitor.log`→`green-monitor-prompts.log`，K3 终审闭环）与真实 3 轮 `<LOGIC_ITEMS>/conversation-flow-simplification/final-review-fix-1/cancel-timing/result.json` 覆盖（前两轮 `review-fix-1` 旧 oracle `illegal=true`、`review-fix-2` 修正 oracle 结果均保留为历史证据，详见 §32.1）；未执行项保留 NOT_RUN。**

| 用例编号 | 场景 | 操作 | 预期 | 实际证据 |
| --- | --- | --- | --- | --- |
| `review-submit-refresh-retains-conversation` | 导入复核提交成功后刷新 | AI 对话“提交复核”→选择复核人→提交成功→刷新当前页面 | 原会话、用户消息、AI 答复、复核卡及最终复核结果完整保留；任务仍为当前任务，reviewStatus/reviewer/currentStep 与刷新前一致；不新增 start_review、不重复分配复核人、不创建新作业、不丢对话正文 | **PASS**：真实“提交复核”+刷新见 `<LOGIC_ITEMS>/conversation-flow-simplification/runtime-repair-7791/newturn-import/result.json`（task #1124 REVIEW/PENDING_REVIEW/102/899；刷新 sessionUnchanged=true、taskSameAfter=true、历史保留固定预检句+复核句） |
| `export-success-refresh-retains-final-reply` | 导出启动成功后刷新 | 完成创建/选择/筛选/批准启动→出现固定收尾→刷新 | 固定答复、启动卡和真实作业事实保留；finalText、messageJson、长期记忆与 Transcript 均含且仅含一次固定正文；无第二次模型调用、无新作业 | **PASS**：`runtime-repair-7791/refresh/export-fixed-refresh.json` checks 全 true、posts=[]；`state/export-run.json` fixed 1；无新作业（`export-chain/result.json` job #897） |
| `precheck-success-refresh-retains-final-reply` | 预检启动成功后刷新 | 完成选择/上传/批准预检→出现固定收尾→刷新 | 固定答复、准备卡、上传文件、预检作业和结果保留；finalText、messageJson、长期记忆与 Transcript 一致；不重复上传或启动预检 | **PASS**：`runtime-repair-7791/refresh/import-fixed-refresh.json` checks 全 true、posts=[]；`state/import-run.json` fixed 1；无新作业（`import-chain/result.json` job #899） |
| `pending-create-refresh-actionable` | 创建确认待决时刷新 | create_task 确认卡出现但未批准→刷新 | 同一创建卡恢复且拒绝/批准可用；参数与待决状态一致；不得变成无按钮的降级只读卡；批准/拒绝只生效一次 | **PASS**：`runtime-repair-7791/scenarios/result.json` A（刷新后确认卡仍可操作、拒绝 200 REJECTED、二次刷新不复活） |
| `pending-navigate-refresh-exactly-once` | 宿主导航待决时刷新 | navigate_to 前端工具待决→刷新当前会话 | 导航自动执行并回灌恰好一次；不重复导航、不丢后续选择卡、不需要手工 API 补回灌 | **NOT_RUN**（最新基线未执行 navigate 严格窗口刷新；选择/筛选受控刷新已 PASS） |
| `pending-selection-filter-review-refresh` | 选择卡、筛选卡、审核人卡待决时刷新 | 分别在选择配置、设置筛选、选择审核人前刷新 | 对应卡真实可见且可操作；已填写草稿/已提交值按权威状态恢复；不 hidden、不出现 surface.ui.kind=none、不重复挂卡 | **PASS（选择卡/筛选卡）/ NOT_RUN（审核人卡待决刷新）**：`runtime-repair-7791/scenarios/result.json` B（选择卡刷新后可见 27/27、筛选卡刷新后可见并完成 task #1122/job #898） |
| `confirm-cancel-reject-refresh-terminal` | 创建/导出/预检/复核取消或拒绝 | 对待决卡执行取消或拒绝→刷新 | 卡片进入对应取消/拒绝只读终态；不创建任务/作业、不执行工具；刷新后终态与原因保留、按钮不复活、不重复执行 | **PASS（创建卡拒绝/筛选卡取消）**：`runtime-repair-7791/scenarios/result.json` A 与 `scenario-cancel/result.json`（#1123 200 REJECTED、无作业、刷新按钮不复活、posts=[]）；导出/预检/复核取消未另跑专项 |
| `stop-streaming-and-hitl-refresh` | 流式输出、后端工具执行和 HITL 待决期间停止 | 分别在正文流、工具执行、确认/表单待决时点击停止→刷新 | 用户停止语义和当前卡片状态准确保留；迟到回调不得覆盖取消或重新推进；无重复上游、无新作业、无错误复活 | **PASS（流式停止）**：`runtime-repair-7791/scenarios/result.json` C（cancelled、刷新 sessionUnchanged=true、停止按钮不复活）；固定收尾前取消时序：`FixedLaunchCancelMonitorTest`（K3 终审闭环，`final-review-fix-1/red-monitor.log`→`green-monitor-prompts.log`：取消线程在固定收尾持锁期间 `BLOCKED`、固定 delta 早于 cancel 返回、快照 DONE/固定句恰 1 次，取消先置位则固定句 0）与真实 3 轮 `<LOGIC_ITEMS>/conversation-flow-simplification/final-review-fix-1/cancel-timing/result.json`（`CANCEL_WON` 2 + `ARCHIVE_REPLAY_CONFIRMED` 1、`illegal=false`、`allRoundsConfirmed=true`；逐轮无固定 delta、cancelled done 恰 1 个、历史固定句 0、快照 CANCELLED、预期作业匹配且取消后无新增）；前两轮 `review-fix-1`（旧 oracle `illegal=true`）与 `review-fix-2`（`CANCEL_WON` 2 + `ARCHIVE_REPLAY_CONFIRMED` 1）结果保留为历史证据；工具执行/HITL 待决期间停止专项 **NOT_RUN** |
| `filter-submit-values-not-lost` | 筛选卡选择并提交后丢失排查 | 选择合法单值/多值→提交→只读→刷新/历史恢复 | 提交前选择、提交 input、submittedValues、pending arguments、finalFact.target、冻结输入、真实启动参数、只读卡和历史恢复值逐项一致；任一环节丢值即定位该环节，不得只凭页面猜测 | **PASS（导出链筛选 0021）**：`runtime-repair-7791/export-chain/result.json` 提交 input/最终 target/真实启动参数均为 0021，`state/export-run.json` 记录条件；多值/显式清空/历史恢复逐环专项 **NOT_RUN** |
| `upload-submit-error-does-not-flash-away` | 上传卡提交失败/未知时错误闪现 | 构造真实失败与未知结局，观察点击提交前后的错误文本和状态 | 错误在解决或用户明确切换任务前持续可见；不得因只读切换、submitted、任务激活或组件重挂载无依据消失；成功路径不得显示伪错误；刷新后按权威结局恢复 | **NOT_RUN**（最新基线未做上传卡失败/未知闪现专项） |
| `refresh-no-duplicate-side-effects` | 上述所有刷新场景共同约束 | 记录刷新前后任务、作业、pending、模型请求、SSE/Transcript | 刷新只读和必要恢复不得产生额外业务写入；幂等键、任务/作业身份、会话租户/用户边界不变；任何自动恢复动作必须有可审计的恰好一次证据 | **PASS（已覆盖场景）**：`runtime-repair-7791/refresh/*.json` noBusinessPosts=true、posts=[]；`scenarios/result.json` A/B/C 与 `scenario-cancel/result.json` 刷新无重复写入/新作业；多进程/Cluster 刷新 **NOT_RUN** |

### 33.1 执行与证据要求

- 每项保存刷新前后截图、history、runs/current、网络请求、任务/作业状态、必要 RunSnapshot/长期记忆和 SSE；不得只凭 DOM 是否存在推断业务已完成。
- 纯浏览器流程若需 API 补回灌、补批准或补提交，只能标 PARTIAL/FAIL，不得写 PASS。
- 取消、拒绝、停止、刷新、网络恢复和迟到回调必须分别验证；不得以一个成功场景外推全部。
- 本节的任何真实失败先登记，不得私自修改生产代码或降低断言；修复后必须重跑对应真实场景及本节相邻回归。
