# AI Snapshot Queue and Form Draft Repair Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox syntax.

**Goal:** 修复重复快照恢复清排队卡、取消表单丢未提交值，以及筛选草稿在真实无镜像或第二次刷新时丢失。

**Architecture:** 同签名去重先于任何破坏性清理；取消终态复用现有 sessionStorage 表单草稿和 unsubmittedFormValues 只读回退，不写 submittedValues；inline 筛选复用现有 toolCallId 草稿机制，不新增存储或协议。基于已合入的统一 history/mirror 合并。

**Tech Stack:** TypeScript、Pinia、Vue、Vitest。

**Spec:** K3 已确认 targeted-queue-filter 与取消表单分析；证据 `<RUNTIME_LOG_DIR>/fix-verification-20261209/refresh-matrix-r2/`。

## Global Constraints

- 仅改前端队列/草稿直接代码、直接测试和本计划，不改后端。
- 每次只运行一个具名 it；禁止整文件、多测试、循环或全量。
- 只能 Read + Edit，禁止 IDEA 格式化前端。
- 不恢复 requiresAction，不重复提交，不把取消值冒充提交。

## Review Focus

- 同签名第二次恢复快照不得清第二张卡或草稿；变化签名/换轮仍正确清理。
- 活动取消、队列取消、取消帧先到均保留只读值；成功提交仍清草稿。
- cancelled/expired hydrate 与 orphan prune 保留当前会话只读草稿，真孤儿仍删除。
- inline 筛选使用现有 toolCallId 草稿，真无镜像及连续刷新均保留；提交后权威 args 接管。
- 不重复卡、不重复 POST、不重复作业。

### Task 1: 队列与草稿生命周期

**Files:**
- Modify: `frontend/src/stores/ai.ts`
- Modify as needed: `frontend/src/components/AiPanel/AiPanel.vue`、`ExportFilterLaunchDialog.vue`、`ExportFilterForm.vue`、`frontend/src/utils/form-draft.ts`
- Test: 最直接现有 form-lifecycle/queue/draft 测试文件

- [ ] 分别写同快照二次恢复、活动取消连续两次history、取消帧先到、队列取消、orphan prune、inline筛选真无镜像六个具名故障测试，各自单独RED。
- [ ] 最小实现去重前置、取消草稿保留与只读hydrate/prune、inline现有toolCallId草稿接线。
- [ ] 各新用例分别GREEN，再分别验证成功提交清草稿、变化签名/换轮清理、不重复推进。
- [ ] `npm run build`；归档日志和功能逻辑变化，DeepSeek独立复审、K3终审后合入并真实复测。
