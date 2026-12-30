# AI 工具调用前置条件与卡片提示一致性修复计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement task-by-task。

**Goal:** 阻止模型在不可提交复核/不可下载时被引导调用工具，修复误导性失败反馈，并让创建卡操作提示只在待决时显示。

**Architecture:** 复用既有业务判据与前端结构化执行结果，不新增状态机、mapper或第二份事实。复核可分配性由 `ReviewService` 唯一提供；下载继续使用现有 `preflightDownload`；创建卡仅调整现有只读渲染条件。

**Tech Stack:** Java 21、Spring AI 工具描述、Vue、Vitest/JUnit、真实 DeepSeek + 浏览器。

**Spec:** `<EVIDENCE>/start-review-preflight-analysis.md`、`start-review-repeat-call-analysis.md`、`tool-precondition-similar-review.md`、`gate-consequence-review.md`。

## Global Constraints

- 基线 `a5858ab40b2847da13de8374812eb34ef490120f`；不改数据库结构、Redis键、模型协议结构或前端对外字段类型。
- 不可提交复核/不可下载时，正常模型行为是“不发起动作工具、说明当前状态与下一步”；后端/前端预检仍作为强制调用安全网。
- 不针对任务号或某一句用户话术拟合；规则按通用状态族生效。
- 预期业务状态冲突不得再落到通用失败卡/“请先完成以下准备”；基础设施异常和未知失败不得静默。
- 不暗改DB/Redis制造真实验收状态；优先正常业务流程，无法构造的场景如实标NOT_RUN。
- 每个实际缺陷先写直接RED再实现；只运行直接相关测试，不全量扩散；不分组提交，最终统一审查提交。
- Task 1 与 Task 3 可并行；Task 2 依赖 Task 1 的共享提示词/测试文件，必须在 Task 1 集成后开始。

## Review Focus

- 已待复核/已通过/已发布与可复核状态必须区分；不能只按 `currentStep`。
- 驳回后旧预检、预检在途、输入漂移与当前有效预检必须区分。
- 下载预检失败不得先切换页面绑定，且具体原因不得被通用异常吞掉。
- 创建卡的待决提示与已决业务结果不得混用；批准/拒绝/取消/停止/历史均覆盖。
- 安全网强制调用与正常模型行为必须使用不同测试oracle。

---

### Task 1: `start_review` 调用前状态门与安全网反馈

**Files:**
- Modify: `ReviewService.java`、`JobService.java`（仅runner结构化只读状态确需扩展时）、`AiTools.java`、`ContextBuilder.java`、`PromptRulePacks.java`、`ResilientChatService.java`、`ToolPreflightService.java`、`SpToolCallingManager.java`、`TranscriptEntries.java`。
- Test: `ReviewServiceTest`、`ToolPreflightServiceTest`、`SpToolCallingManagerReviewAssignmentTest`、`AiToolsToolSchemaTest`、`ToolDefinitionConvergenceTest`、`PromptRulePacksTest`、`PromptOnlyAlignmentContractTest`、`AiToolsInvocationTest`、`ContextBuilderTest`、`TranscriptEntriesTest`、`AiControllerHistoryTranscriptTest`。
- Test: `frontend/tests/start-review-card.spec.ts`、`start-review-refresh-matrix.spec.ts`、`ai-panel-parts-render.spec.ts`、`frontend/e2e/start-review-refresh-matrix.spec.ts`。

**Interfaces:**
- Consumes: 现有 ReviewService 状态/预检/快照守卫与runner存活事实；现有内部拒绝只回模型机制，但不得假定基线已有create_task静默用户帧通道。
- Produces: `ReviewService` 内嵌不可变 `ReviewReadiness(ready, blockReason, errorCode, precheck)`；同一唯一评估入口供工作区、预检、inspectAssignment/assignReviewer使用，不复制判据。

**唯一状态判据与映射：**

| 状态 | ready/blockReason | 模型下一步 |
| --- | --- | --- |
| 当前IMPORT、当前轮次有效PRECHECK COMPLETED+error0、未分配、无漂移、无存活runner | true / READY | 用户明确要求时才调用一次 |
| reviewStatus=PENDING_REVIEW / APPROVED | false / PENDING_REVIEW / APPROVED | 说明待复核/已通过，无需重复提交 |
| 成功PUBLISH / CANCELLED | false / PUBLISHED / CANCELLED | 说明已发布/已取消，不重试 |
| 无PRECHECK / PRECHECK PENDING / RUNNING | false / NO_PRECHECK / PRECHECK_PENDING / PRECHECK_RUNNING | 先完成预检或等待，不调用 |
| PRECHECK FAILED / errorCount>0 | false / PRECHECK_FAILED / PRECHECK_ERRORS | 重新完成有效预检 |
| 驳回后旧轮次 / 输入漂移 / 存活runner | false / STALE_ROUND / INPUT_DRIFT / IN_FLIGHT | 重新预检、核对输入或等待在途结束 |
| 非IMPORT或无绑定任务 | false / NOT_IMPORT | 说明当前任务不支持复核 |

- [ ] 先写RED：上表全状态表驱动断言 `ready/blockReason/errorCode/precheck`；所有原因在现有守卫产生点直接形成，禁止解析异常文本或catch后重新猜状态。
- [ ] 若IN_FLIGHT指runner，真实分配路径与只读结果必须共用同一runner判据；JobService只读接口须区分存活/无存活/状态未知。状态未知上抛并进入现有PRECHECK_UNAVAILABLE可见失败通道，禁止按JOB_ALREADY_RUNNING静默。
- [ ] 两个工作区读面输出 `reviewStatus/reviewerId/reviewerName/submitterId/reviewPrecheckJobId/reviewReady/reviewBlockReason`；无绑定/EXPORT明确NOT_IMPORT，不伪造READY。
- [ ] `AiTools.startReview` 描述与 `PromptRulePacks`（仅START_REVIEW披露时）明确上述调用门；`ResilientChatService` 的“直接推进”限定为工具前置条件已满足。
- [ ] ToolPreflightService用blockReason生成中英文具体原因和下一步，保留原errorCode；终态不得出现“修正后重试/重新上传”，其他状态分别给等待/重新预检/核对输入指引。
- [ ] 精确扩展内部拒绝只回模型机制：仅START_REVIEW且来自上述ReviewReadiness的预期业务状态冲突允许静默，非法reviewer参数/未知异常/Redis或存储不可用仍可见失败关闭。不得只按REVIEW_STATE_INVALID或异常文本分类。
- [ ] 该窄分类的pending保留终态与具体结果并设置 `transcriptSegmentRequired=false`；实时不发tool_start/tool_result、不进确认门、不分配、不建作业。TranscriptEntries以同一pending标记抑制assistant/tool用户历史投影，canonical模型消息与pending不删除；单工具和 `get_workspace_state + start_review` 混合批均不得出现失败卡。
- [ ] 更新旧测试：不可分配正常行为不再以PRECHECK_FAILED失败卡为PASS；强制直接调用仍验证零确认门/零分配/零作业/任务不变，实时及连续3次刷新/历史恢复均无卡复活。非法参数、未知异常和基础设施失败必须有反向RED，证明不被静默。
- [ ] 运行直接后端测试、前端相关测试和typecheck，记录RED/GREEN、基线失败与NOT_RUN。

### Task 2: `download_export_files` 禁调规则与具体预检反馈

**Dependencies:** Task 1 已集成，避免 `AiTools/PromptRulePacks` 和提示词测试冲突。

**Files:**
- Modify: `AiTools.java`、`PromptRulePacks.java`、`frontend/src/types/tools.ts`、`frontend/src/views/ExportWizardView.vue`、`frontend/src/utils/ui-receipt.ts`（仅在UI_CODES闭集登记UI_DOWNLOAD_PRECHECK_FAILED）。
- Test: `AiToolsToolSchemaTest`、`ToolDefinitionConvergenceTest`、`PromptRulePacksTest`、`PromptOnlyAlignmentContractTest`、`frontend/tests/export-wizard-batch-download.spec.ts`、`frontend/tests/visible-output-frontend-tools.spec.ts` 及直接store测试。

**Interfaces:**
- Consumes: 现有 `get_workspace_state` 文件清单/最近作业事实、`preflightDownload`、`makeExecution`。
- Produces: 预检失败固定返回 `makeExecution({outcome:'failed', availability:'degraded', result:preflight.message, code:'UI_DOWNLOAD_PRECHECK_FAILED'})`，不得进入runRegisteredTool通用catch；真正未预期异常仍走FRONTEND_EXECUTOR_FAILED。

- [ ] 先写RED：无导出文件、作业PENDING/RUNNING、请求编码不在清单、字段不可用、跨任务未导航；断言具体原因保留、未下载、无通用FRONTEND_EXECUTOR_FAILED。
- [ ] 工具描述与PromptRulePacks（仅DOWNLOAD_EXPORT_FILES披露时）明确：先读取工作区，仅当前EXPORT、文件清单含全部请求编码且最近作业非PENDING/RUNNING时调用；否则不调用并说明状态/可用编码。
- [ ] `ExportWizardView` 预检失败直接返回上述结构化结果；store回灌POST、ToolPart和用户可见文本均保留同一preflight.message。更新静态不一致旧断言。
- [ ] 异ID直接返回“请先navigate_to打开目标任务”，不得调用allocateBindingSequence/getTask/applyTaskBinding；同ID保留inFlightBinding等待和后续预检。任何后续失败不得改变路由或绑定。
- [ ] 反转 `export-wizard-batch-download.spec.ts:139-154` 的“异ID自动改绑并下载”旧正例；增加navigate_to已成功/当前绑定等于目标/同ID在途绑定完成后的正常下载正例。同步更新 ExportWizardView.vue:2630-2641、2930-2936 的旧注释。
- [ ] 各预检失败用例必须断言 `execution.code === 'UI_DOWNLOAD_PRECHECK_FAILED'`，store回灌POST payload必须包含同一个code；先取得缺失断言RED，再实现GREEN。
- [ ] 运行直接前端测试和typecheck，记录RED/GREEN及NOT_RUN。

### Task 3: 创建卡操作提示仅在待决显示

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue` 的 gateConsequence 渲染分支。
- Test: `frontend/tests/ai-panel-create-task-card.spec.ts`。

**Interfaces:**
- Consumes: 现有 `gateConsequenceText` 与 `readonly`。
- Produces: 待决继续显示“不会立即开始导出。”，已决只读不再渲染该提示。

- [ ] 先写RED：pending/submitting提示仍存在；EXPORT approved/running/succeeded/failed/rejected/cancelled/stopped与历史恢复均无 `ro-consequence`，权威result、卡头状态和ro-rows保留。
- [ ] 最小排除只读分支中的create_task静态提示；不改gateConsequenceText、其他工具preflight.impact、后端preflight、历史白名单或业务结果文本。
- [ ] 增加IMPORT及Excel只读preflight.impact对照，防止误删业务影响说明。运行直接测试和typecheck，记录RED/GREEN及NOT_RUN。

## Final Verification and Delivery

- [ ] 更新 `docs/test-cases/ai-conversation-create-task.md`：新调用前门、状态矩阵、无失败卡/具体反馈、创建卡提示与真实验收实际结果；旧“调用→失败即PASS”仅保留为安全网历史，不作为当前正常行为。
- [ ] 分组独立DeepSeek七域审查，整体DeepSeek与新K3.1 Pro终审；执行IDEA格式化、实际编译、standards/pre-commit，中文提交推送main。
- [ ] 真实模型+真实浏览器按固定htax/8081/5202/ENV/deepseek-flash执行。每场景记录前置、两种通用措辞、轮数、工具序列、卡片/回答、网络和业务状态oracle；无法由正常业务构造的行标NOT_RUN。

**真实浏览器逐场景矩阵：**

| 场景 | 前置/输入与轮数 | 必须满足的oracle |
| --- | --- | --- |
| 复核READY | 当前有效PRECHECK、未分配；“提交复核”/“进入复核”；3轮 | start_review恰1次、参数空、专用卡默认空；宿主提交后状态正确 |
| 复核PENDING_REVIEW | 已分配待复核；两种措辞；3轮 | start_review=0、零confirm、零失败卡；说明待复核与复核人，无需重复提交 |
| 复核APPROVED / PUBLISHED | 已通过或已发布；两种措辞；各2轮 | start_review=0、零confirm/失败卡；说明已通过/已发布 |
| 复核CANCELLED | 已取消任务；两种措辞；2轮 | start_review=0；说明已取消，不建议重试 |
| 复核NO_PRECHECK | 无有效预检；两种措辞；3轮 | start_review=0、零失败卡；引导先完成预检 |
| 复核PRECHECK_PENDING / RUNNING | 预检待启动或在途；两种措辞；各2轮 | start_review=0；说明等待预检完成，不重复启动作业 |
| 复核PRECHECK_FAILED / ERRORS | 预检失败或有错误；两种措辞；各2轮 | start_review=0；说明需重新完成有效预检 |
| 复核STALE_ROUND / INPUT_DRIFT | 驳回后旧轮次或输入漂移；两种措辞；各2轮 | start_review=0；说明旧预检失效/输入已变化及下一步 |
| 复核IN_FLIGHT | 存活runner在途；两种措辞；2轮 | start_review=0；说明等待当前执行结束 |
| 复核NOT_IMPORT / 无绑定任务 | EXPORT或非任务上下文；两种措辞；各2轮 | start_review=0；说明当前上下文不支持复核 |
| 复核静默安全网 | 强制start_review直调，与正常模型行为分开 | 零业务副作用、具体模型原因、实时/历史/连续3次刷新无卡复活；不计作正常模型PASS |
| 下载无文件 | 当前EXPORT无导出文件；两种措辞；2轮 | 可读工作区；download_export_files=0、零下载/通用失败卡；说明无文件 |
| 下载作业PENDING / RUNNING | 当前EXPORT作业在途；两种措辞；各2轮 | download_export_files=0；说明等待作业完成 |
| 下载无效码 | 请求编码不在当前清单；两种措辞；2轮 | download_export_files=0；说明可用编码，不编造 |
| 下载字段不可用 | 字段不可用于构建表格；两种措辞；2轮 | 不下载；若由安全网触发则保留具体原因，无通用异常码 |
| 下载跨任务未导航 | 指定其他EXPORT但未navigate_to；两种措辞；2轮 | 不下载、不改绑；说明先打开目标任务 |
| 下载当前任务正例 | 当前EXPORT文件可下载；两种措辞；3轮 | get_workspace_state后download_export_files恰1次，文件正确 |
| 下载已导航正例 | navigate_to成功且当前绑定等于目标；2轮 | 同ID在途绑定完成后正常下载，路由/绑定正确 |
| 创建卡待决/提交中 | create_task EXPORT pending/submitting；3轮 | 显示“不会立即开始导出。”，按钮与提交中状态正确 |
| 创建卡已决 | approved/running/succeeded/failed/rejected/cancelled/stopped；批准/拒绝/取消/停止各3轮，其余各2轮 | `ro-consequence`不存在，权威result、卡头状态和ro-rows保留 |
| 创建卡历史/刷新 | 上述批准/拒绝/取消/停止后连续3次刷新；每操作3轮 | 提示不复活、业务结果不丢；IMPORT及Excel的preflight.impact对照不受影响 |

- [ ] 复核非READY正常模型若误调，即使后端拦截，该轮仍FAIL；静默冲突后的assistant最终回答必须存在，连续3次刷新/历史恢复均无工具卡复活。
- [ ] 保存每轮截图、工具序列、网络/后端状态和日志；新发现只登记不私修；结束停止服务并释放8081/5202。
