# 前端 B09 K3.1 Pro 独立终审（集成分期）

- 复审对象：`.worktrees/std-fe-b09`，HEAD `36a7d266a43fe8c17187ed9dbe83743165dba099`。
- 复审性质：**独立、只读、静态逐 hunk 终审**；除写入本报告外未修改源码、测试或证据文件，未运行测试、构建或服务，未派子 agent。
- 复审依据：主仓 `AGENTS.md`、开发规范、B09 brief、根 B05/B06/B09 preflight、施工说明、DeepSeek 复审、送审 diff，以及 `frontend-B11-k3-preflight` 的方案 A。
- 主仓顶层 `diff/frontend-B09.diff` 未出现；实际读取 worktree 同名快照。只读 `git diff --no-ext-diff | cmp - diff/frontend-B09.diff` 退出 0，快照与当前工作树 diff 完全一致。
- **最终结论：静态 APPROVED（集成分期）。这不是 B09 独立交付批准。**

DeepSeek 对独立交付的 `CHANGES_REQUIRED` 唯一阻断是 zh/en 缺少 `conditions.issues.title/emptyValue/emptyIn`。该阻断在 B09 当前 worktree 仍然存在，不能被本报告伪写为已关闭；但方案 A 已明确由 **B06+B09+B11 同集成**补齐，因此 B09 生产代码可作为该集成的已审静态切片通过，必须遵守第 5 节硬门。

## 1. 范围

当前仅修改 6 个生产文件和 1 个既有测试，统计 **7 files changed, 104 insertions(+), 43 deletions(-)**：

- `JobProgress.vue`
- `types/condition.ts`
- `AiFeedbackView.vue`
- `AiSettingsView.vue`
- `DataBrowserView.vue`
- `DefinitionsView.vue`
- `condition-draft-roundtrip.spec.ts`

`TaskCenterView.vue`、`TaskWizard.vue`、`DefSelector.vue` 未改；未改 API、后端、locale、依赖或路由定义。

## 2. 逐 hunk 静态复核

### 2.1 F07：`DataBrowserView.vue`

**生产逻辑通过。**

- 模板 hunk：普通 scope info alert 在 invalid 时隐藏；新增 `role=alert`、`aria-live=polite` 的 input issues 块，逐条显示 `conditionIssues`，不把 `EMPTY_VALUE/EMPTY_IN` 技术码直接上屏。
- import/outcome hunk：`buildQueryCondition` 和 `isConditionEmpty` 替换为 `buildConditionOutcome` 与 `ConditionInputIssue`；`conditionOutcome` 是唯一三态来源，没有在视图重写条件压平。
- 摘要 hunk：invalid 返回空摘要且普通 alert 隐藏，不会谎报“未设置字段条件”；cleared 显示 `conditionNone`；ok 只对 `outcome.condition` 生成条件摘要。
- 文案 hunk：字段标签来自当前定义，缺失回退字段编码；EMPTY_IN 与 EMPTY_VALUE 分别映射 `emptyIn/emptyValue`，插值参数均为 `{field}`。所引三键的缺失是集成交接项，见第 5 节。
- 查询 hunk：进入 `loadData` 即基于当次 draft 计算 outcome。invalid 在 API 前 `loadSeq += 1`、`loading=false` 并 return，**不调用 `dataApi.listData`**，保留草案、rows 和 total；旧在途请求因 seq 不匹配不能回写，旧 finally 也不会误改新一轮 loading。
- cleared 不设置 `params.conditions`，是唯一“无条件=范围内全部数据”出口；ok 仅序列化本次 `outcome.condition`。
- 合法 `content=[] / totalElements=0` 仍写空 rows 和 total=0，继续使用既有 emptyScope，不进入 invalid/catch，合法 0 行成功终态不变。

### 2.2 F07：`types/condition.ts`

**通过。**

唯一 hunk 完整删除 `buildQueryCondition` 及兼容注释。全 `frontend` 零残留；`buildConditionOutcome`、`ConditionBuildOutcome`、`ConditionInputIssue`、EMPTY_VALUE/EMPTY_IN、buildFieldConditions 和条件协议未改，不保留危险 null 两用出口。

### 2.3 F07：`condition-draft-roundtrip.spec.ts`

**通过，未降低断言。**

- 删除旧出口 import 和一条专门断言旧出口返回 null 的断言，是删除被测函数后的必要适配。
- 空模型用例仍保留 `status=cleared`、`condition=null`、`isConditionEmpty=true` 三个有效断言。
- ok + IN 数组、EMPTY_IN、EMPTY_VALUE、BETWEEN 双空、draftContentEqual 正负断言均未改；没有用放松断言替代旧出口测试。

### 2.4 F17：`AiSettingsView.vue`

**通过。**

- 新增两个字段错误状态集，覆盖 manual maxContext/maxOutput 和 defaults temperature/topP/maxTokens 五个入口。
- `NumberFieldResult` 与 `parseNumberField` 明确区分 empty/valid/invalid；trim 空串仍是未填写，非空必须 `Number.isFinite(Number(text))`，非法值不再与 null 混淆。
- 手填模型 hunk：在 `withBusy` 和 `addModel` 前校验两个字段；任一非法即置对应字段错误并 return，零 API、不清空输入。空值仍省略字段，合法值提交 number，成功后才清输入和错误。
- 默认参数 hunk：删除 `numberOrNull`，在 `withBusy` 和 `updateDefaults` 前校验三个字段；任一非法即 return，零 API、不改写原文。空值仍提交 null，合法有限数原样提交。
- 本批没有增加上下限、整数或正负限制；合法 0、小数、负值仍交后端裁决，符合“不改变合法范围”。
- 五个模板 hunk均提供字段级错误和 testid，使用已有 `ai.settings.errors.INVALID_PARAM` 双 locale，不硬编码中文 toast、不回显后端 message。现有文案对手填模型略宽，但不影响非法有限数阻断；B11 preflight 已明确无需新增设置页数字键或改 B08。
- providerId 十进制字符串、legacy/invalid 默认选项、脏值保留、密钥留空不改等不在 hunk 内。

### 2.5 F27：`AiFeedbackView.vue`

**通过。** import 和时间列两个 hunk 仅复用 `formatDateTime(item.updatedAt, '')`；空值仍空显示，数据源、只读列表和 updatedAt 排序未改。

### 2.6 F22：`DefinitionsView.vue`

**通过。** 仅新增 `ROUTE_NAMES` import，`openData` 使用 `ROUTE_NAMES.dataBrowser`；query 仍为 `{defCode: def.code}`，路由定义未改。levelType/levelLabel/dependenciesOf 不越界抽离，F22 该子项继续交 B11，不宣称关闭。

### 2.7 F24：`JobProgress.vue`

**通过。**

- 新增现有 lodash `findLast/orderBy` import。
- `items` 使用 `orderBy(list, [item => item.defCode], ['asc'])`，返回新数组并稳定按 defCode 升序，等价于原复制后 sort。
- 第一个 RUNNING 仍对原始 `props.job.items` 使用 `.find`，没有误用排序后的 items 或 findLast。
- 无 RUNNING 时以 `findLast(list, item => item.processed > 0)` 取代 reverse().find，仍取原始顺序最后一个已处理项。
- 分组、进度、问题明细、indeterminate 和取消按钮未改。

## 3. 16 个单方法证据

全部为施工报告的逐单结果，本终审未复跑；worktree 无原始 stdout 日志，不能写成 K3 独立运行证据。

| 文件 | 单方法数 | 报告结果与静态核对 |
| --- | ---: | --- |
| `condition-draft-roundtrip.spec.ts` | 6 | 每个 1 passed / 5 skipped；当前确有 6 个用例，六个报告方法均存在。 |
| `data-browser-workspace-context.spec.ts` | 1 | 1 passed；目标“从导出向导（任务 7，已取消）进入数据页”存在。 |
| `a10-recovery-paths.spec.ts` | 4 | 查询、刷新、显式重置、AiFeedback 重试各 1 passed / 10 skipped；文件当前 11 个 `it`，四个方法名均存在。 |
| `a10-copy-closure.spec.ts` | 4 | JobProgress sortOrder、未知 severity、英文四块、Definitions 取消各 1 passed / 9 skipped；文件当前 10 个 `it`，方法名均存在。 |
| `ai-region-audit.spec.ts` | 1 | 目标为“任务中心（P2 另行）/ 配置定义 / 数据浏览 三个视图零 registerAiRegion”；计数边界见下节。 |
| **合计** | **16** | 方法分布与“逐方法、非整 spec”报告一致。 |

### ai-region-audit 计数：必须按当前源码纠正 DeepSeek/任务提示，不能写 1/15

任务提示要求改为 `1 passed / 15 skipped`，DeepSeek 也称文件只有 16 个 `it`；但本次直接读取的当前文件实际有 **17 个活动 `it`**，位于：

`:139, :148, :154, :159, :166, :171, :177, :183, :196, :219, :225, :233, :242, :248, :255, :263, :277`。

因此单方法选中 1 个时，按当前源码应为 **1 passed / 16 skipped**，原施工报告的 `16 skipped` 与当前文件自洽；`1 passed / 15 skipped` 会对应不存在的 16 用例总数，本终审不能据此伪造“修正”。最终证据口径如下：

- 采用当前源码可支持的 **1 passed / 16 skipped（报告级）**；
- 撤销 DeepSeek“应为 15 skipped”的计数异议，不将其列为新的代码阻断；
- 若交付方另有当次原始 stdout 证明运行时是不同测试版本，应以该 stdout 另行核对，不能用本静态报告替代。

16 个单方法的总数不受影响；除上述 DeepSeek 计数误判外，其余 15 个方法的 skipped 数与当前测试文件一致。

## 4. 构建与既有设置失败边界

- typecheck/lint/build 均为施工报告 rc=0；无原始 stdout，node_modules junction、dist 和临时构建产物已清理，本终审未独立复跑。
- 既有 `ai-settings-view.spec.ts` 的三段 testid、默认参数越界，以及 `ai-settings-dirty-preserve-20261029.spec.ts` I2 报告失败于 `cardForms[provider.id]` 渲染期 undefined。当前模板仍直接访问该表达式，而 B09 diff 未触及 cardForms 初始化或这些测试。
- 只读 `git diff --name-only 36a7d266..45c2ddf -- AiSettingsView.vue/两个设置测试` 无输出，支持施工报告“主仓同源文件无差异”的边界。本终审未重跑主仓或 worktree 失败用例，不声称独立复现。
- 这些既有失败不归 F17；同时 F17 没有可用既有绿测，故**非法数字阻断只有静态源码与报告中的 typecheck 证据，不得写成运行验证通过**。

## 5. 方案 A 的集成交付硬门

1. **B09 不得独立合并或交付。**当前 zh/en `conditions` 均没有 `issues` 三键，独立运行时非法条件会显示裸键；DeepSeek 的独立交付阻断仍真实存在。
2. 按 `frontend-B11-k3-preflight` 方案 A，先把 B09 最终改动完整纳入 `std-fe-b06`，再在相同 worktree 扩展 B11；B06 也不独立交付。
3. B11 必须在 zh/en 同批补齐：
   - `conditions.issues.title`
   - `conditions.issues.emptyValue`，参数 `{field}`
   - `conditions.issues.emptyIn`，参数 `{field}`
4. 只需 locale 精确补键，B09 生产代码无需因此返修；不得恢复 `buildQueryCondition`、改变三态/API/条件 schema 或扩大成通用文案/状态机改造。
5. 三键补齐后，F07 的用户文案面才可关闭；随后必须对 **B06+B09+B11 最终集成 diff** 再做 DeepSeek 与 K3 逐 hunk 审查。本报告不提前批准尚未发生的 B11 修改。
6. F17 继续复用现有 INVALID_PARAM，不按旧交接新增设置页数字错误键；F22 定义辅助函数仍不宣称关闭。

## 6. NOT_RUN

- 真实浏览器 F07 三场景（合法 0 行、非法 IN 空值、显式清空）：**NOT_RUN**。
- 设置页非法数字真实页面验证：**NOT_RUN**。
- 任务中心筛选/翻页、定义页模板下载、E2E、真实后端、全量前端测试：**NOT_RUN**。
- B11 三键尚未施工，集成后的双语展示与全量 locale/占位符验证：**NOT_RUN**。

## 7. 终审裁定

**静态 APPROVED（集成分期）；B09 不得独立交付。**

F07 三态、invalid 零请求与旧在途失效、cleared 放行、合法 0 行成功、危险出口删除和测试适配均通过；F17 五字段 API 前阻断、F27、ROUTE_NAMES、F24 也无静态阻塞。DeepSeek 唯一生产交付阻断仍是 locale 三键缺失，按方案 A 由 B06+B09+B11 同集成解除，而非在 B09 单独补 locale。

证据方面，16 个单方法与构建均为报告级；既有设置失败不归本批，F17 无运行绿测不得伪写通过。ai-region-audit 当前源码为 17 个用例，故本报告据实保留 **1 passed / 16 skipped** 的报告级口径，不采用与当前源码矛盾的 `1 passed / 15 skipped`。
