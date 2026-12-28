# 三项模型工具整域删除设计

## 目标

删除 `get_config_def`、`list_tasks`、`check_job_status` 三个模型工具及其全部直接消费者，降低 C 端技术 schema、任务列表和独立作业查询的重复能力。创建、选择、筛选、预检、导入导出、复核、下载和当前工作区查询保持可用。

## 已确认产品边界

- `get_config_def` 输出的字段类型、必填、主键、引用和枚举等属于技术 schema，不面向 C 端开放。创建和选择流程不依赖它。
- `list_tasks` 只提供最近 20 条，不能作为完整任务查找能力；当前任务和其他任务的导航、状态与下载已有专用路径。
- `check_job_status` 的现有真实调用全是当前绑定任务的最新作业，`get_workspace_state` 已提供相同实时字段，页面也已有作业轮询。
- 本批不处理共享 REST 的任务/作业/文件权限，不把删工具当作数据隔离修复。
- 不做兼容工具名、旧协议映射或双轨调用；旧模型工具调用必须在管理边界失败关闭，不得进入 pending/claim。
- `start_review` 保持宿主审核人修订后的契约：模型工具无任何业务参数，消息中出现审核人 ID/姓名不生效，复核卡始终默认空，审核人只由宿主复核表单 `reviewSubmission` 人工选择并提交；不引入显式 `reviewerId` 模型参数、卡片预填或旧预检 fallback。

## 保留能力

- `list_config_defs`：仅供创建任务的名称、别名、错别字、层级和目录校准，不展开技术 schema。
- `get_workspace_state`：统一提供当前任务、配置、筛选和最新作业事实；其他任务仍先 `navigate_to` 再读取。
- `DefinitionSlotCatalog`、`DefinitionCatalog`：继续服务导出筛选、目录校验、预检和宿主表单。
- 共享 REST、`TaskController`、`JobController`、`FileController`、KB 和 Excel 工具不在本批修改范围内。
- `parsePublishConflicts` 与旧冲突表回退：服务于没有 `resultView` 的历史段，不属于通用 ResultView 协议，必须保留。

## 整域删除

### 三项工具及专用实现

- 三个工具的 Java 方法、注册常量、提示词包、结果投影、前端摘要、i18n、失败卡和专用 DTO/Provider。
- `CheckJobStatusResult`、`ListTasksResultViewProvider` 及其专用测试；`TaskService.findAll()` / `TaskRepository.findAllOrdered()` 仅在无其他消费者时删除。
- `PendingToolCall`、`ToolResultEnvelope`、`SseChatEmitter`、`ResilientChatService` 中只属于这些工具的字段与分支。
- 前端 `AiPanel` 仅由这些工具驱动的失败卡、`tool-summaries`、`types/tools`、locales 和相关测试。
- 验收脚本中的专用路由、等待条件和工具调用断言。

### 通用 ResultView 空壳协议

唯一生产者 `ListTasksResultViewProvider` 删除后，通用 ResultView 没有实际消费者。按无生产消费者死代码规则，同批删除：

- 后端 `ai/resultview/` 目录、provider 注入、实时/历史投影、SSE `resultView` 键和控制器历史挂载。
- 前端 `components/AiPanel/resultview/`、`types/resultview.ts`、`utils/resultview.ts`、store/parts/blocks 的 resultView 分支及 locales 的 `resultview` 块。
- 后端和前端 resultView 直接测试与断言。

不得留下零 provider 的静默放行、空结果或通用扩展空壳。`parsePublishConflicts` 与旧冲突表不属于该协议，必须保留。

### 未登记工具管理边界

在 `SpToolCallingManager` 增加未登记名称前置拒绝，保持 `ToolRegistry` 的披露和 scope 行为不变：

- 首轮 `preparePending` 在加入 `state.suspended` 前拒绝未登记名称，形成 `BLOCKED + FAILED + TOOL_EXECUTION_FAILED + executed=false` 的结构化失败，不写 PENDING 快照、不进入 claim/台账。
- 续跑 `executeOnce` 在台账重放和 host gate 前拒绝未登记名称，旧遗留 PENDING 也不得重新 claim 或写新台账。
- `start_export` 和 `start_precheck` 是宿主内部协议名，不在模型注册表但必须显式豁免，沿用既有 host gate，不得误拦。
- 已登记工具、KB 开关和其他 scope 行为不变；失败只使用既有 `BLOCKED/FAILED/TOOL_EXECUTION_FAILED` 分类，不新增错误码。

## 用例调整

- `S-QA-01` 改为技术 schema 不开放边界：仅允许只读 KB 工具（`kb_search`/`kb_read_doc`/`kb_lookup_term`），禁止目录/流程/已删除工具，不得编造字段并引导配置定义管理侧；保留新增 26 条总数。
- `phase-e` 将“每个配置项字段和值”改为当前筛选条件、筛选取值、最近作业、导出文件和导出下载流程，保留会话隔离断言。
- `S-QA-02` 清理 `get_config_def` 期望，KB 未命中不得编造字段。
- 进度与下载用例只用 `get_workspace_state`；其他任务先导航再读取，不再要求任意/历史 jobId 直查，也不再保留“不得额外读取 workspace”的旧断言。
- 唯一现行 AI 对话用例文档为 `docs/test-cases/ai-conversation-create-task.md`；历史研究/演示文档不作为本轮施工规格，不批量改写。

## 验收

- 工具注册表和披露面只剩 17 个工具；三个旧工具不存在。
- 三个旧名称及其他未登记名称在 pending/claim 前失败关闭，无 PENDING 快照、claim、台账或业务写入；宿主启动链不受影响。
- ResultView 协议和后端/前端空壳全部删除，旧冲突表回退仍正常。
- 创建导出/导入、选择、筛选、预检、复核、下载、当前任务作业进度和 KB/Excel 场景不受影响。
- 后端 compile、前端 typecheck/lint/build、相关 JUnit/Vitest 和真实模型回归通过；BASE 既有失败单独列明。
- 多实例/Cluster/滚动及跨身份 REST 隔离不纳入本批通过范围。
