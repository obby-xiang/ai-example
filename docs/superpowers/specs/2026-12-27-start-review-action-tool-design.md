# `start_review` 实际提交复核动作工具设计

## 目标

保留 `start_review` 作为实际提交复核动作工具：模型只触发动作链且不接受任何业务参数，不得从对话消息中提取、推断或传递复核人；审核人只能由宿主复核表单选择并由用户明确提交。只有宿主表单提交后 `ReviewService.assignReviewer` 真实成功，`start_review` 才能成功；已分配任务再次提交必须按任务状态 `REVIEW_STATE_INVALID` 拒绝，不做幂等成功。

## 已确定规格

- 用户已明确（2026-12-28 修订）：审核人只能由宿主表单选择并提交，模型不得从对话提取或传递审核人；消息中出现审核人 ID 或姓名也不生效。
- `start_review` 实际执行提交复核，不再采用纯意图形态；但模型侧工具无任何业务参数，`reviewerId` 不属于模型 schema/预检/前端预填。
- 复核人表单是宿主表单提交载荷（`ReviewSubmission`），与创建任务确认卡、导出筛选确认卡同层；审核人选择与提交是动作链内的宿主步骤，不是第二次独立模型意图调用。
- 测试用例、生产代码、展示、恢复和真实模型验收必须同步修改，旧“无参先成功”链及旧“模型显式 reviewerId 参数/预填”链删除，不保留双轨或兼容分支。

## 方案选择

采用现有 `DANGER → KIND_CONFIRM` 动作链，不扩展通用 `generative_form`：

```text
模型 start_review()（无业务参数）
  → 服务端预检当前 IMPORT、有效 PRECHECK、输入快照和候选（仅服务端 options，无 reviewerId 预填）
  → KIND_CONFIRM 专用复核卡始终默认空，由用户从服务端候选闭集中选择审核人
  → 用户明确提交 /api/ai/confirm（reviewSubmission={reviewerId:string}）
  → ConfirmGate 校验宿主提交的 reviewerId（候选/自提名/身份/任务/基线/选项）并生成批准时预检
    → 宿主选择只写入服务端 pending.preflight.submission，不写回模型工具参数
  → 既有 claim/执行链经 ToolContext 注入宿主选择的复核人，调用 ReviewService.assignReviewer
  → 返回权威任务复核结果后才结算 start_review 成功
  → 按现行规则进行一次受控续跑
```

不采用以下路径：

- 保留无参 `start_review` 先成功、再挂独立 `ASSIGN_REVIEWER` 表单：会产生未执行先成功的假成功窗口。
- 给 `generative_form` 增加任意动作参数映射：当前代码只有固定 purpose，扩展通用协议会扩大范围。
- 同时保留旧宿主 `generative_form(ASSIGN_REVIEWER)` 与新动作链：违反整域替换和单一事实源。
- 模型工具携带 `reviewerId`（或任何业务参数）并由预检/卡片预填：模型不得提取或传递审核人。

## 参数与交互裁决

- 模型工具 `start_review` 不接受任何业务参数：不开放 `reviewerId`、任务号或任何其他字段；任务号只取当前 `ToolContext/AiContext` 的权威 `taskId`。
- 模型/伪造请求在工具调用参数或待决参数中额外携带 `reviewerId` 或任何业务参数时必须 fail-closed：预检失败、不进入确认卡、不进入分配预检、不调用 `ReviewService.assignReviewer`；既有未知字段/未登记工具逻辑保持。
- 复核人只能由宿主复核表单的 `reviewSubmission={reviewerId:string}` 选择并提交；`reviewerId` 必须是服务端候选中的十进制正整数字符串，候选来自 `ReviewService.listReviewers()`，排除当前用户、重复和非法项。
- 复核卡始终默认空（不预选）；不读取工具参数、历史消息或预检载荷中的任何 `reviewerId` 预填值。无论用户消息中出现 ID/姓名还是旧载荷携带 `reviewerId`，均不生效，必须由用户在卡内选择并提交。
- 复核卡提交/取消后复用同一 `<form>` 布局与字段 DOM，仅切换只读禁用，不替换为摘要或空白；取消不保存业务表单数据（不携带 `reviewSubmission`），但保留既有拒绝控制链（提交 `approved:false` 阻止后端 pending 继续执行）；取消保持用户当次选择，成功时以权威 `reviewerId` 回填同一 `select`。下拉保留 `required`/`aria-required` 与候选白名单必填逻辑，标签无可见 `*` 但保留 sr-only 必填文本；按钮仅叫“提交”/“Submit”，点击提交当次同步立即显示“提交中…”并禁用操作，不等 POST/SSE。
- 空候选时卡片仍可查看并取消，但选择和提交禁用；任何提交均由服务端拒绝，不得空操作成功。
- 非候选、自提名、空值、类型错误和跨身份值按既有 `REVIEWER_INVALID` / `REVIEWER_SELF_NOT_ALLOWED` 等错误拒绝。
- 无效或过期 PRECHECK、任务锁定/取消/已发布、在途冲突和输入快照漂移时失败关闭，不打开可提交复核卡、不分配、不创建作业。
- 删除旧“成功 `start_review` → `host-start-precheck` fallback”语义。需要重新预检时先走现有导入预检流程，完成后再重新调用 `start_review`；不在一次复核动作里串联两张业务卡。
- 同次提交重复点击、重复 resume 或执行台账重放不得重复分配或重复写库；任何已分配（`PENDING_REVIEW`/`APPROVED` 等）任务的再次提交（同 reviewer 或不同 reviewer）一律按 `REVIEW_STATE_INVALID` 拒绝，不返回幂等成功，不得覆盖先到值；旧轮次、锁定、取消、已发布和快照漂移同样失败关闭。
- 成功后保留现行受控模型续跑和最终纯文本规格；固定收尾不在本批引入。

## 必须复用的现有能力

- `ToolPreflightService`：预检、批准时重算与 `reportHash` 防漂移；模型侧预检只产出服务端 `options`，确认时以宿主表单选择的复核人重算预检与哈希。
- `ConfirmGate`：PENDING 单次决策、参数确认、拒绝不执行和重复提交防重。
- `SpToolCallingManager`：KIND_CONFIRM 挂起、批准等待、claim、执行台账和结果结算；执行时只从服务端批准状态注入宿主选择的复核人。
- `ReviewService`：候选、自提名、任务行锁、有效 PRECHECK、输入快照与已分配状态冲突拒绝（重复分配不做幂等成功）。
- 现有复核卡的单选交互、空候选、草稿/取消、权威结果展示及导入向导 `syncReview` 能力。

## 整域删除的旧实现

- `AiTools.startReview()` 无参固定文本及 `READ` 元数据。
- 首轮/续跑中“成功 `start_review` 才挂 `generative_form(ASSIGN_REVIEWER)`”的交棒和预检 fallback。
- `host-review-assign-form-*` 独立 pending、绑定校验、前端回灌和 `ConfirmGate.applyHostReviewAssignment` 旧业务入口。
- `ASSIGN_REVIEWER` 作为独立 `generative_form` purpose 的注册、校验、展示和旧测试。
- 模型参数 `start_review(reviewerId?)`、模型 schema/预检 `target.review.reviewerId` 预填、前端预填选择，以及基于“非法 reviewerId 重试/显式 102 模型参数”的旧验收口径。
- 旧“`start_review` 全状态隐藏普通卡”的展示规则；新卡展示 `start_review` 自身的参数收集、提交中和权威结果。

## 状态与恢复约束

- 卡片出现但用户未提交：`start_review=PENDING/CONFIRM/executed=false`，任务未分配，无成功回执。
- 拒绝、取消或停止：不调用分配、不写 `PENDING_REVIEW`、不触发成功续跑；刷新后不复活。
- 挂起保存失败：保持/恢复 SUSPENDED，续跑 `503 STATE_UNKNOWN/resumed=false`，无第二卡、无模型交棒、无成功结果。
- DB 已分配而 Redis/终帧失败：以 DB 分配事实对账，重试按任务状态 `REVIEW_STATE_INVALID` 拒绝，不重复分配、不重写库、不回退成未分配。
- 刷新先按任务级会话映射恢复或新建会话，再由服务端 pending/snapshot/history 恢复 `start_review` 卡；不得重新调用模型或自动分配。
- 跨实例以 RunStore 决策/claim/fence 和 ReviewService 行锁共同保证唯一分配且不重复写库，重复提交按冲突拒绝；多实例、Cluster、受控滚动分别取证，不可执行项标 `NOT_RUN`。

## 接口与恢复闭环

- `/api/ai/confirm` 使用独立的 `reviewSubmission={reviewerId:string}` 白名单载荷，不复用导出 `input`，也不接受 taskId。前端 TS 类型、store 请求映射、`ConfirmRequest`、`AiController`、`ConfirmGate` 和 Transcript 使用同一字段；业务拒绝保留 `REVIEWER_INVALID`、`REVIEWER_SELF_NOT_ALLOWED`、`REVIEW_STATE_INVALID`、`REVIEW_IMPORT_STALE` 等真实分类。模型工具参数或伪造 pending 业务参数（含 `reviewerId`）一律 fail-closed，预检失败且不形成有效确认卡；`/api/ai/confirm` 顶层未知字段按既有 Jackson 配置忽略且不生效（不是请求拒绝）；只传顶层 `reviewerId` 而无 `reviewSubmission` 时因缺少宿主表单载荷按 `REVIEWER_INVALID` 拒绝；`reviewSubmission` 内部未知字段严格拒绝。
- 预检复核数据放在 `preflight.target.review={taskId,precheckJobId,options}`（无 `reviewerId` 预填字段），随 pending、SSE 和 history 投影。模型侧 `reportHash` 覆盖 taskId、precheckJobId、候选/options 及全部影响分配的检查结论；宿主批准时以服务端 `submission={reviewerId}` 重算确认预检，`reviewerId` 只参与确认预检/指纹，不写入模型参数或卡片预填；`alreadyAssigned` 等展示状态不参与指纹。
- 模型动作工具签名为 `startReview(ToolContext)`；宿主表单批准的复核人由 `SpToolCallingManager` 从服务端 pending 预检 `submission` 读取后经内部 ToolContext 键传入执行，模型无法通过工具参数提供或覆盖该值。
- `ReviewService` 保留只读复核状态查询（`inspectAssignment`，仅首次可分配返回 `READY`）与真实分配入口（`assignReviewer`）；业务冲突继续抛既有异常。仅首次可分配可形成预检通过结论；已分配（含同 reviewer/提交人）、不同 reviewer/提交人、旧轮次和快照漂移均失败关闭且不重写任务版本。
- 新链挂起保存失败复用前置 B1 合入后提供的 `HostFormParkFailedException`（`IllegalStateException`，runId/taskId/form/message/可选 cause 构造器）与 `ResumeService.parkFailedResume(ResumeState, HostFormParkFailedException)`；最终经 `resumeStatusWriteRefused` 返回 503。当前 HEAD 若尚未包含该 B1 前置实现则不得开工。pending 收敛 `BLOCKED/FAILED/HOST_FORM_PARK_FAILED`、`executed=false`，首轮无成功/第二卡/模型交棒，续跑在重建和驱动前返回 `503 STATE_UNKNOWN/resumed=false`。
- 本批只要求真实模型耗时不得明显劣化，沿用既有验收基线；不新增数值化性能门槛。

## 测试与文档

唯一 AI 对话用例文档为 `docs/test-cases/ai-conversation-create-task.md`。所有旧纯意图、模型显式 `reviewerId` 参数/预填、非法 ID 重试、独立 `ASSIGN_REVIEWER`、双宿主工具对、预检 fallback 和旧真实 PASS 均须重审；历史 PASS 不得外推到新链，显式 102 模型参数路径与非法 ID 重试不再认可。

必须覆盖：模型 schema 无业务参数、无模型参数卡片默认空、消息含审核人 ID/姓名不产生预填、模型/伪造 pending 参数携带 `reviewerId` 失败关闭且零分配、宿主表单默认空与候选闭集、空候选、非法候选、自提名、提交前零分配、真实分配后才成功、重复提交、他端先提交、取消/拒绝/停止、PARK_FAILED、基础设施异常、DB 成功 Redis 失败、刷新/旧轮/跨任务/身份、跨实例与滚动。

真实模型和真实浏览器必须验证自然语言触发、工具无参数、宿主表单选择与提交、真实 DB 状态、续跑、刷新和取消/停止；单测和故障注入不能冒充真实链路通过（本批未执行者标 `NOT_RUN`）。

## 施工顺序约束

当前前端 A1/A2 与后端 B1/B2/B3 批次与本设计共享多个文件。生产施工以这些批次合入后的最新 `main` 为 BASE，在独立 worktree 中进行，避免把两批未提交 diff 混合。方案审查、测试盘点和文档准备可先行。
