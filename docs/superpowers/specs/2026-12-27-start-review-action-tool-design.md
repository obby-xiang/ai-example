# `start_review` 实际提交复核动作工具设计

## 目标

将 `start_review` 从“无参、先返回成功的纯意图工具”改为带 `reviewerId` 参数的实际提交复核动作工具。复核人卡片用于收集和确认该工具参数；只有 `ReviewService.assignReviewer` 真实成功或按既有幂等规则返回既有分配后，`start_review` 才能成功。

## 已确定规格

- 用户明确要求 `start_review` 实际执行提交复核，不再采用纯意图形态。
- 复核人表单与创建任务确认卡、导出筛选确认卡同层：收集实际动作工具参数，不是另一次独立意图调用。
- 测试用例、生产代码、展示、恢复和真实模型验收必须同步修改，旧“无参先成功”链删除，不保留双轨或兼容分支。

## 方案选择

采用现有 `DANGER → KIND_CONFIRM` 动作链，不扩展通用 `generative_form`：

```text
模型 start_review({ reviewerId? })
  → 服务端预检当前 IMPORT、有效 PRECHECK、输入快照和候选
  → KIND_CONFIRM 专用复核卡收集/确认 reviewerId
  → 用户明确提交
  → ConfirmGate 校验参数并重新生成批准时预检
  → 既有 claim/执行链调用 ReviewService.assignReviewer
  → 返回权威任务复核结果后才结算 start_review 成功
  → 按现行规则进行一次受控续跑
```

不采用以下路径：

- 保留无参 `start_review` 先成功、再挂独立 `ASSIGN_REVIEWER` 表单：会产生未执行先成功的假成功窗口。
- 给 `generative_form` 增加任意动作参数映射：当前代码只有固定 purpose，扩展通用协议会扩大范围。
- 同时保留旧宿主 `generative_form(ASSIGN_REVIEWER)` 与新动作链：违反整域替换和单一事实源。

## 参数与交互裁决

- 工具唯一业务入参为 `reviewerId: string`，可选；任务号只取当前 `ToolContext/AiContext` 的权威 `taskId`，不向模型开放任务号参数。
- `reviewerId` 必须是服务端候选中的十进制正整数字符串；候选来自 `ReviewService.listReviewers()`，排除当前用户、重复和非法项。
- 缺少 `reviewerId` 时卡片默认不选；模型提供合法值时卡片预填。两种路径都必须由用户明确提交，模型调用本身不得直接分配。
- 空候选时卡片仍可查看并取消，但选择和提交禁用；任何提交均由服务端拒绝，不得空操作成功。
- 非候选、自提名、空值、类型错误和跨身份值按既有 `REVIEWER_INVALID` / `REVIEWER_SELF_NOT_ALLOWED` 等错误拒绝。
- 无效或过期 PRECHECK、任务锁定/取消/已发布、在途冲突和输入快照漂移时失败关闭，不打开可提交复核卡、不分配、不创建作业。
- 删除旧“成功 `start_review` → `host-start-precheck` fallback”语义。需要重新预检时先走现有导入预检流程，完成后再重新调用 `start_review`；不在一次复核动作里串联两张业务卡。
- 同次提交重复点击、重复 resume 或执行台账重放不得重复分配；同 reviewer + 同 PRECHECK 复用 `ReviewService` 既有幂等，不同 reviewer 或旧轮次冲突不得覆盖先到值。
- 成功后保留现行受控模型续跑和最终纯文本规格；固定收尾不在本批引入。

## 必须复用的现有能力

- `ToolPreflightService`：预检、批准时重算与 `reportHash` 防漂移。
- `ConfirmGate`：PENDING 单次决策、参数确认、拒绝不执行和重复提交防重。
- `SpToolCallingManager`：KIND_CONFIRM 挂起、批准等待、claim、执行台账和结果结算。
- `ReviewService`：候选、自提名、任务行锁、有效 PRECHECK、输入快照和幂等分配。
- 现有复核卡的单选交互、空候选、草稿/取消、权威结果展示及导入向导 `syncReview` 能力。

## 整域删除的旧实现

- `AiTools.startReview()` 无参固定文本及 `READ` 元数据。
- 首轮/续跑中“成功 `start_review` 才挂 `generative_form(ASSIGN_REVIEWER)`”的交棒和预检 fallback。
- `host-review-assign-form-*` 独立 pending、绑定校验、前端回灌和 `ConfirmGate.applyHostReviewAssignment` 旧业务入口。
- `ASSIGN_REVIEWER` 作为独立 `generative_form` purpose 的注册、校验、展示和旧测试。
- 旧“`start_review` 全状态隐藏普通卡”的展示规则；新卡展示 `start_review` 自身的参数收集、提交中和权威结果。

## 状态与恢复约束

- 卡片出现但用户未提交：`start_review=PENDING/CONFIRM/executed=false`，任务未分配，无成功回执。
- 拒绝、取消或停止：不调用分配、不写 `PENDING_REVIEW`、不触发成功续跑；刷新后不复活。
- 挂起保存失败：保持/恢复 SUSPENDED，续跑 `503 STATE_UNKNOWN/resumed=false`，无第二卡、无模型交棒、无成功结果。
- DB 已分配而 Redis/终帧失败：以 DB 分配事实对账，重试通过既有幂等返回同一结果，不重复分配、不回退成未分配。
- 刷新先按任务级会话映射恢复或新建会话，再由服务端 pending/snapshot/history 恢复 `start_review` 卡；不得重新调用模型或自动分配。
- 跨实例以 RunStore 决策/claim/fence 和 ReviewService 行锁幂等共同保证唯一结果；多实例、Cluster、受控滚动分别取证，不可执行项标 `NOT_RUN`。

## 接口与恢复闭环

- `/api/ai/confirm` 使用独立的 `reviewSubmission={reviewerId:string}` 白名单载荷，不复用导出 `input`，也不接受 taskId。前端 TS 类型、store 请求映射、`ConfirmRequest`、`AiController`、`ConfirmGate` 和 Transcript 使用同一字段；业务拒绝保留 `REVIEWER_INVALID`、`REVIEWER_SELF_NOT_ALLOWED`、`REVIEW_STATE_INVALID`、`REVIEW_IMPORT_STALE` 等真实分类。
- 预检复核数据放在 `preflight.target.review={taskId,precheckJobId,reviewerId,options}`，随 pending、SSE 和 history 投影。`reportHash` 覆盖 taskId、precheckJobId、reviewerId、候选/options 及全部影响分配的检查结论；`alreadyAssigned` 等展示状态不参与指纹。
- `ReviewService` 新增只读复核状态查询，复用完整幂等判据并区分 `READY/IDEMPOTENT`；业务冲突继续抛既有异常。首次可分配与既有幂等分配均可形成预检结论，不同 reviewer/提交人、旧轮次和快照漂移失败关闭，保证 DB 成功后的恢复能到幂等出口。
- 新链挂起保存失败复用前置 B1 合入后提供的 `HostFormParkFailedException`（`IllegalStateException`，runId/taskId/form/message/可选 cause 构造器）与 `ResumeService.parkFailedResume(ResumeState, HostFormParkFailedException)`；最终经 `resumeStatusWriteRefused` 返回 503。当前 HEAD 若尚未包含该 B1 前置实现则不得开工。pending 收敛 `BLOCKED/FAILED/HOST_FORM_PARK_FAILED`、`executed=false`，首轮无成功/第二卡/模型交棒，续跑在重建和驱动前返回 `503 STATE_UNKNOWN/resumed=false`。
- 本批只要求真实模型耗时不得明显劣化，沿用既有验收基线；不新增数值化性能门槛。

## 测试与文档

唯一 AI 对话用例文档为 `docs/test-cases/ai-conversation-create-task.md`。所有旧纯意图、独立 ASSIGN_REVIEWER、双宿主工具对、预检 fallback 和旧真实 PASS 均须重审；历史 PASS 不得外推到新链。

必须覆盖：缺省/显式 reviewerId、空候选、非法候选、自提名、提交前零分配、真实分配后才成功、重复提交、他端先提交、取消/拒绝/停止、PARK_FAILED、基础设施异常、DB 成功 Redis 失败、刷新/旧轮/跨任务/身份、跨实例与滚动。

真实模型和真实浏览器必须验证自然语言触发、工具参数、卡片、真实 DB 状态、续跑、刷新和取消/停止。单测和故障注入不能冒充真实链路通过。

## 施工顺序约束

当前前端 A1/A2 与后端 B1/B2/B3 批次与本设计共享多个文件。生产施工以这些批次合入后的最新 `main` 为 BASE，在独立 worktree 中进行，避免把两批未提交 diff 混合。方案审查、测试盘点和文档准备可先行。
