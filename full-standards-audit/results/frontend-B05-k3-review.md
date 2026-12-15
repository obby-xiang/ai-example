# 前端 B05 K3.1 Pro 独立终审

- 复审对象：`.worktrees/std-fe-b05`，branch `standards/fe-b05`，HEAD `36a7d266a43fe8c17187ed9dbe83743165dba099`。
- 复审性质：**独立、只读、静态逐文件 / 逐 hunk 终审**；除写入本报告外未修改源码、测试或证据文件，未运行测试、构建或服务，未派子 agent。
- 复审依据：主仓 `AGENTS.md`、`docs/delivery/development-standards.md`、B05 brief、根 `results/frontend-B05-B06-B09-k3-preflight.md`、施工说明、DeepSeek 最终复审及送审 diff。
- 材料路径说明：主仓顶层 `diff/frontend-B05.diff` 未出现；实际读取 `.worktrees/std-fe-b05/diff/frontend-B05.diff`。只读 `git diff --no-ext-diff | cmp - diff/frontend-B05.diff` 退出 0，送审快照与当前工作树 diff 完全一致，因此不影响代码终审。
- DeepSeek 独立复审结论为 **APPROVED**；本报告不替代该复审。
- **最终结论：APPROVED**。

## 1. 范围与 diff 一致性

- 当前只有 4 个生产文件和 1 个既有测试被修改：`ai-dom-tools.ts`、`blocks.ts`、`card-content.ts`、`tool-summaries.ts`、`blocks.spec.ts`。
- 统计为 **5 files changed, 19 insertions(+), 37 deletions(-)**，与施工报告及 stat 一致。
- 其余 6 个 brief 文件未改；未改 AiPanel、stores、types、locale 或依赖。
- 本终审只读执行 `git diff --check`，退出 0；该静态检查不代表测试或构建通过。

## 2. 四生产文件逐 hunk 复核

### 2.1 `frontend/src/utils/ai-dom-tools.ts`

**通过。**

1. 唯一调用 hunk 删除 `selected.length` 实参；头行仍在调用方 `:645-646` 使用 `selected.length` 成文，没有丢失区域数。
2. 签名 hunk 删除 `regionCount: number`，`text` 顺移为第五参数；全 `frontend` 只有这一处调用，测试无直接调用。
3. 尾部 hunk 删除 `void regionCount` 及“参与头行构造”的失实注释，没有保留死语句或兼容参数。

快照行为未变：`UI_SNAPSHOT_MAX_ROWS=40`、`UI_SNAPSHOT_MAX_CHARS=2000`、`UI_LABEL_MAX_CHARS=24`、`UI_SNAPSHOT_TEXT_MAX_CHARS=600`、`UI_SNAPSHOT_TEXT_MAX_LINES=12` 均未改。控件行先收口、文本段只吃余量、余量不足只压文本段、控件自身超限才裁控件、尾行恒在等实现未改。

### 2.2 `frontend/src/utils/blocks.ts`

**通过。**

- import hunk：从 `@/types/form-schema` 引入现有 `DEFINITION_DISPLAY_SNAPSHOT_KEY`；本地同值常量 hunk随之删除。权威定义仍为 `'definitionDisplaySnapshot'`，读取快照的 `fixedConfigText` 逻辑未变。
- `Block.defaultExpanded` 与 `isDefaultExpanded` 注释 hunk：删除死函数链接，改为“requiresAction true，其余 false”，与当前实现一致。
- 展开判定 hunk：由 `requiresAction || (isReadOnlyCard && readOnlyDefaultExpanded)` 简化为 `part.kind === 'tool' && part.requiresAction`。被删除函数原实现恒 false，因此所有输入下等价。
- 死函数 hunk：完整删除 `readOnlyDefaultExpanded`；全 `frontend` 零残留。`resolveBlockExpanded` 仍先强制 requiresAction 展开，再采用 manual，最后采用 defaultExpanded；待决门卡手动收起不生效，非待决卡的用户展开/收起优先级不变。
- 十态 hunk：`TOOL_STATUSES` 从 `TOOL_STATUS_TONE: Record<ToolRunStatus, CardTone>` 的 `Object.keys` 派生。Record 对 `ToolRunStatus` 的完整键集提供编译期约束，且没有新增运行时状态或 tone 映射。

派生顺序逐项为：

`pending, running, succeeded, failed, rejected, blocked, expired, cancelled, unknown, skipped`

与原 `tool-summaries.ts` 数组完全一致；`Object.keys` 对该纯字符串键对象保持插入顺序。`isDefaultExpanded` 签名不变，B08 不需要新增展开策略。

### 2.3 `frontend/src/utils/card-content.ts`

**通过。**

唯一 hunk 为 `jobTypeText` 增加三个 case，现覆盖 `types/job.ts` 的 `JobType` 全集：

| JobType | 使用键 | 双 locale 核对 |
| --- | --- | --- |
| `EXPORT` | `tool.start_export.title` | 原有映射未变；zh“启动导出作业”/ en“Start export job” |
| `PRECHECK` | `tool.import.startPrecheck.title` | zh“启动预检查作业”/ en“Start precheck job” |
| `IMPORT` | `tool.import.startImport.title` | zh“启动导入作业”/ en“Start import job” |
| `PUBLISH` | `tool.import.startPublish.title` | zh“启动发布作业”/ en“Start publish job” |

四个键均已存在，未新增第二套词表。`enumRaw`、`raw.toUpperCase()` 和未知值的 `unknownEnumText(raw)` 降级未变。

### 2.4 `frontend/src/utils/tool-summaries.ts`

**通过。**

唯一 hunk 删除本地十态数组，并从现有 `@/utils/blocks` import 同时引入 `TOOL_STATUSES` 和 `toolArgsOf`。当前全仓状态全集只有 blocks 的派生出口，tool-summaries 不再另存字面量清单。

`toolStatusWord` 仍翻译 `tool.status.${status}`，`toolStatusWords()` 仍映射同一十态并构造 Set；摘要模板和 locale 键未改。blocks 不反向依赖 tool-summaries，无新增循环导入。

## 3. 测试逐 hunk 与断言强度

**通过，未降低断言。**

- import hunk 只删除已移除的 `readOnlyDefaultExpanded`。
- “2A/r15：已决只读态全集” hunk 中，两个单独断言和循环内四个断言均由恒 false helper 改为 `groupParts(...)[0].defaultExpanded === false`。六个已决/终态样本数量、状态和 false 期望均未减少，且新断言直接覆盖真实块分派出口。
- “r15 负控制” hunk 对 pending/blocked/unknown 三个样本仍同时断言 `isReadOnlyCard=false` 和 `defaultExpanded=false`；requiresAction 门卡仍断言 `defaultExpanded=true`，并保留手动收起后 `resolveBlockExpanded(..., false)=true`。

因此适配不是删除红断言或放松结果，而是从已删除的恒 false 实现细节转为更直接的公开行为断言。另有未改的 r15 groupParts 测试继续覆盖六态折叠与待决强制展开。

## 4. F46 announcement 展示面

**通过，本批不改是正确边界。**

- 运行时只保存 `note ?? label`：note 是动态工具参数，label 是当前 DOM 业务标签；本批没有修改该形状。
- 该值经 `stores/ai.ts:11393` 同步到 store，进入可见操作条和 AiPanel 的 aria-live，确属用户/读屏面。
- 固定高亮徽标已使用 `ai.panel.highlightBadge`，操作条与读屏前缀已使用 `ai.panel.uiOperating`；不应为动态业务标签或自由文本 note 新造可枚举键。
- 模型侧 PAGE_LABELS、围栏失败原因未被批量 UI 化，未新增协议字段或第二套状态/文案通道。

## 5. 验证证据真实性与边界

以下通过项均为**施工报告级证据**，本终审未独立复跑：

| 项目 | 报告结果 | 本终审核对 |
| --- | --- | --- |
| `npm run typecheck` | rc=0 | 与既有脚本一致；无原始 stdout。 |
| `npm run lint` | rc=0 | 报告级证据；无原始 stdout。 |
| `npm run build` | rc=0，Vite 构建成功 | `.tmp-esbuild` mtime 19:26 晚于五个源码/测试文件 19:23，早于 diff/impl 19:27–19:28，时序自洽；dist 已清理，不能据此独立复现。 |
| `blocks.spec.ts -t "2A/r15：已决只读态全集"` | rc=0；**1 passed, 55 skipped** | 测试名真实存在；spec 共 56 个 `it`，计数自洽。 |
| `blocks.spec.ts -t "r15 负控制"` | rc=0；**1 passed, 55 skipped** | 测试名真实存在；同一次只匹配一个方法，计数自洽。 |

worktree 未保存上述命令的原始 stdout，验证后 node_modules junction 与 dist 已删除。因此不得把这些结果写成 K3 独立运行证据；但现有报告、测试计数和文件时序之间未发现矛盾。

### 既有 locale 失败不归本批

`tool-i18n-coverage.spec.ts:82` 期望 `toolStatusWord('pending') === '待确认'`，而未改的 `zh-CN.json:940` 实际为“待执行”。该断言在到达 `toolStatusWords()` 之前即失败，且本批没有修改该测试或 locale；pending 直译也不经过被移动的十态数组。因此它是既有文案漂移，不是 B05 回归。本终审未重跑该失败用例，也不将其伪写为通过。

### NOT_RUN

- 真实浏览器 AI 面板工具卡/思考卡/上传卡/错误卡：**NOT_RUN**。
- 真实快照文本段预算与控件优先的可视验证：**NOT_RUN**。
- 全量前端测试、E2E、真实服务/SSE/上传：**NOT_RUN**。
- B08 对导出变化的真实组件接线、B09 作业类型真实卡面：**NOT_RUN**。

## 6. 终审裁定

**APPROVED。**

全部 hunk 符合 K3 preflight 白名单：死参数和恒 false 死分支完整删除；快照预算及 requiresAction 优先级不变；快照键与十态状态集同源且顺序一致；jobTypeText 四态使用现有双 locale 词条，未知降级不变；announcement 动态/固定文案边界正确；测试断言未降低。构建与两个单方法为自洽的报告级证据，既有 locale 失败不归本批，真实浏览器与全量验证如实保持 NOT_RUN，无阻塞问题。
