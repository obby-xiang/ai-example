# AI 表单提交数据边界实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让导入上传与导出筛选只在 AI 确认受理后形成正式业务数据，同时保证未受理失败可编辑重试且轮次不误结束。

**Architecture:** 保留公共上传接口，AI 导入确认使用临时文件引用，在 `/confirm` 中完成只读校验、正式任务文件写入和决策协调。导出用户确认值并入既有批准决策写入路径；前端保留原卡实例和本地草稿，不增加状态机。

**Tech Stack:** Java 21、Spring、Redis、JPA/现有事务设施、Vue 3、TypeScript、Vitest、Playwright。

**Spec:** `docs/superpowers/specs/2026-12-31-ai-submission-data-boundary-design.md`；代码事实报告 `<EVIDENCE>/import-upload-draft-analysis/report.md`。

## Global Constraints

- 公共上传 API 契约不变；生产代码只改本批数据边界，不夹带已决卡提示、工作区实时校验或其他交互改造。
- 未受理：pending=`PENDING`、run=`SUSPENDED`、无正式 `task_files`/`submittedValues`/confirmed 提交值，卡可编辑重试。
- 已受理：保存提交快照；后续业务失败但卡收口且轮次继续时快照保留。
- 取消/拒绝/停止只丢弃本次未受理输入，不删除历史已受理数据。
- 单 Redis/单实例与 Redis Cluster/多实例使用同一实现；不新增依赖、不保留旧新两条活动提交链。
- 测试只运行改动相关的定向类/方法；真实服务固定 htax、8081/5202、Redis 6379、DeepSeek ENV，结束清理本批进程。

## Review Focus

- ZIP 缺项、空匹配、重复项、多个 Excel、替换上传：必须只读校验且不与旧上传组混用；由 Task 1/2 测试覆盖。
- DB 成功而 Redis 决策失败、Redis 成功而 DB 失败、重复确认：不得产生半受理事实；由 Task 1 故障与幂等测试覆盖。
- 可编辑失败后重选、删除、刷新、再次提交：旧临时文件不得占 ZIP 名额；由 Task 2 测试覆盖。
- 导出 400/拒绝/取消/停止与批准失败：confirmed/latest 不得提前出现；由 Task 3 测试覆盖。
- 已受理后执行失败：提交快照不得被新清理逻辑误删；由 Task 1/3 回归测试覆盖。

---

### Task 1: 后端导入临时文件受理边界

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ImportPrepareForm.java` 及实际导入 submission DTO/解析位置
- Modify: `backend/src/main/java/com/example/configmgr/file/FileUploadService.java` 及其实体/仓储（仅复用临时文件读取和正式落库能力）
- Test: 现有 `ConfirmGateImportPrecheckTest`、`ImportPrecheckTwoStageIntegrationTest`、`FileUploadServiceTest` 等相关测试

**Interfaces:**
- Consumes: 现有通用上传 `fileId`、选中 `defCodes/mode`、现有 `ImportSubmissionRules` 与 `FileUploadService`。
- Produces: AI `/confirm` 可接收临时上传引用；只读完整性校验；受理后正式任务文件与 submission 快照；失败/取消的本次临时上传清理能力。公共上传 API 不变。

**临时候选归属与清理矩阵：**

- 每次候选归属 `tenantId/userId + runId/toolCallId + attempt + fileIds`；临时引用仅进入 AI 技术候选，不写 `submittedValues`。每次只使用当前候选，服务端从原始字节重新推导 ZIP 覆盖、摘要和 `launchFactsHash`，禁止合并旧 uploadId/既有 `task_files` 或信任前端 matched/covered。
- 400、替换、取消、拒绝、停止：清理本次原始 ZIP、派生 Excel、Redis 元数据/index/owner 与物理文件，并释放 `CONSUMING`；既有已受理文件不动，2 小时 TTL 只作兜底。
- unknown：先权威对账；仍 PENDING 才恢复可编辑候选或要求重选，已受理才保留正式快照，禁止按失败提前清理。刷新不持久化浏览器 `File`，只能恢复临时引用候选或要求重选，不能恢复成正式提交值。

**跨存储受理时序（不宣称 DB/Redis 跨库原子）：**

1. 只读校验完成前不写正式 `task_files`、submission 或 pending 决策。
2. 开启 DB 事务并锁定任务，消费当前临时引用，写入但尚未提交正式行；在事务内按实际行与原始字节复核覆盖/hash。随后调用 import 专用 Redis 决策脚本，以 `attempt` 原子保存原 PENDING 的 guarded undo、`APPROVED + acceptance=COMMITTING` pending/submission 与 decided guard。COMMITTING 在 runs/current、history、重复确认、resume 和既有 WAL 中统一按 PENDING 处理，不得提前续跑。
3. **DB commit 是唯一对外受理点**：提交前正式行对其他 DB 连接不可见；提交时 Redis 决策已存在，因此公共任务文件接口一旦能看到正式行，Redis 也已有对应决策。对 COMMITTING 的外部 AI 投影必须核对本 attempt 的正式行/hash：未提交时仍显示 PENDING，提交完整后才显示 APPROVED；公共任务文件接口只读已提交行，天然满足该顺序。
4. Redis 失败则异常使 DB 回滚，释放 CONSUMING、删除本次派生文件；DB 提交失败则旧 TaskFile/旧 storageKey 由 DB 事务自动恢复，再以 attempt+undo guarded 恢复 Redis 原 PENDING 并删除 decided guard，执行同一临时清理。物理旧文件仍只在既有 deleteAfterCommit 成功后删除，不做无依据的 commit 后“回滚”。恢复失败进入既有有界启动/周期对账，fail-closed，不回执、不 resume。
5. DB commit 成功即清 guarded undo 标记并允许回执/唤醒；清理标记失败不新建第二次业务决策，恢复器只核对本 attempt 的正式行/hash 与 Redis 决策一致后完成清理。若 commit 前进程退出，DB 自动回滚，AI 投影仍 PENDING，恢复器按 undo 恢复 Redis；commit 后退出则两侧一致，由既有恢复链接续。
6. 重复 `/confirm` 先核对 attempt：只有已提交正式行/hash 与 Redis 决策一致才幂等 ACCEPTED；COMMITTING 且正式行不可见时按 PENDING/恢复处理，不得唤醒。恢复复用既有决策恢复调度，不新建无线程/无界任务。

- [ ] 先写失败测试：5 选 1 ZIP 返回可重试校验失败，正式任务文件为零、pending 仍 PENDING、无 submission；完整 ZIP 才受理。
- [ ] 运行上述测试并确认因当前部分 ZIP 先落库/无临时引用而失败。
- [ ] 实现临时引用 DTO 与只读 ZIP/Excel 校验，服务端从临时文件重新推导覆盖，不信任前端 matched/covered 声明。
- [ ] 按上述时序实现 guarded undo、COMMITTING 全投影按 PENDING、attempt 正式行/hash 可见性核对、幂等/失败补偿及有界恢复；不得先写 confirmed 再忽略决策失败。
- [ ] 覆盖空匹配、重复配置、非 Excel、多 Excel、混合新旧 uploadId、DB/Redis/补偿失败、CONSUMING 重试、重复确认及已受理后执行失败的快照保留。
- [ ] 将旧“400 后复用正式上传文件”断言替换为“临时引用可替换、旧引用被清理、无正式任务文件”，不得只删除旧断言。
- [ ] 运行定向后端测试并保存日志。

### Task 2: 导入卡替换重试与本地草稿

**Files:**
- Modify: `frontend/src/components/AiPanel/ImportPrepareCard.vue`
- Modify: `frontend/src/api/tasks.ts` 或 AI submission 类型所在文件（只增加 AI 侧临时引用调用，不改公共上传契约）
- Modify: `frontend/src/stores/ai.ts` 中 import confirm 解析/恢复的最小必要位置
- Test: `frontend/tests/import-prepare-card.spec.ts`、`frontend/tests/ai-import-flow.spec.ts` 等相关测试

**Interfaces:**
- Consumes: Task 1 的临时引用 submission 契约与失败响应。
- Produces: 选择文件仅形成本地候选；提交使用临时引用；ZIP 可删除/替换；未受理保持可编辑，受理后只读快照。

- [ ] 先写失败测试：部分 ZIP 后可删除/替换并再次提交；旧文件不占名额；未受理不写 `submittedValues`，轮次保持挂起。
- [ ] 运行测试确认当前重选禁用和旧任务上传链导致失败。
- [ ] 将 AI 卡提交链切换到临时引用，移除本卡对公共任务落库上传的调用；保留其他公共上传消费者不变。
- [ ] 统一替换、取消、停止、400、unknown、刷新时本地草稿与权威快照；不得把本地 File 持久化到浏览器存储。
- [ ] 覆盖 5 选 1 后替换为完整 ZIP、Excel 多文件、取消/停止和已受理后失败，运行定向前端测试与 typecheck。

### Task 3: 导出确认值与批准同事务边界

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java` / `ExportFilterDraftStore.java` 的实际决策写入位置
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java` 仅限区分技术快照与用户提交值所需位置
- Test: 现有 export confirm、draft、RunStore 相关测试

**Interfaces:**
- Consumes: 已校验 export input 与既有 Redis 决策原子写入。
- Produces: 只有批准受理后才出现用户 confirmed/latest 与 submittedValues；预检技术快照语义不变。

- [ ] 先写失败测试：校验失败、拒绝、取消、停止时无用户 confirmed/latest；批准后存在且与 pending 同一 Redis 原子边界。
- [ ] 删除脚本外提前 `confirm()` 和 `draftStore.write`。`writeExportSubmission` 仅在内存构造下一 revision 的用户 Draft，并将 draftKey/payload 传入 `tryApplyExportDecision`；`EXPORT_DECIDE_PENDING_SCRIPT` 仅在 guard 获胜时原子写 draft、confirmed、latest、pending 和 decided guard，revision、latest sequence、ownerRunId/ownerToolCallId 的生成与校验留在该路径。
- [ ] draft、confirmed、latest 的原文/PTTL 均纳入快照和回滚。400/拒绝/取消/停止/决策失败不得新增或改写本次用户值，历史已受理值不得误删；失败后同 revision 同值可直接重试，重复请求不得增加 revision/sequence，受理后执行失败继续保留 confirmed/latest 与 submittedValues。
- [ ] 覆盖决策失败、重复请求、换任务清理、脚本 Redis 失败和已受理后执行失败，运行定向导出与 RunStore 测试。

### Task 4: 文档、独立审查与真实回归

**Files:**
- Modify: `docs/test-cases/ai-conversation-create-task.md`
- Modify: `docs/delivery/development-standards-review.json`（提交时按最终 diff 追加）
- Evidence: `<EVIDENCE>/`

- [ ] 汇总功能逻辑变化清单和实际定向测试，独立 DeepSeek 七域审查后再由独立 K3.1 Pro 终审。
- [ ] 通过真实模型 + Chromium 验证 5 选 1 ZIP 替换成功、未受理零正式写入、run 未结束、完整 ZIP 进入预检；覆盖取消/停止/刷新与导出筛选关键路径，观测 WARN/ERROR。直接核验正式任务文件、pending/run、confirmed/latest 与临时元数据/物理文件：受理前正式文件为零，取消/停止后临时引用清理，批准前 confirmed/latest 不新增、批准后才出现，已受理执行失败但轮次继续时快照与只读卡保留。
- [ ] 如实记录 NOT_RUN，完成编译、格式化、typecheck、规范门禁、pre-commit、中文提交和 main 推送；主仓对齐并清理 worktree。
