# AI 表单提交数据边界设计

## 目标与原则

卡片结构始终保留；后端正式业务数据只保存用户明确提交/批准且已受理的值。取消、拒绝、停止和未受理失败不保存本次输入；仍可编辑重试时，输入只是本地草稿。已受理后即使业务执行失败，只要卡片已收口且轮次继续，保留已受理快照。

## 已确认现状

- 导入 ZIP 部分覆盖会先写 `task_files`，随后因 ZIP 只有一个名额且服务端行不可删而无法重选；run 保持 `SUSPENDED`，这一点正确。
- 导出筛选存在用户确认值先于批准决策写 Redis 的路径。
- GF 配置选择和复核卡已基本符合本地草稿、受理后保存；创建任务与 Excel 确认卡无可编辑表单，不重写。

## 方案选择

采用“临时上传、AI 确认受理后正式保存”：公共上传接口及其契约不改，AI 导入卡在上传阶段只取得临时文件引用；`/confirm` 负责完整性校验，受理后才生成正式任务文件和提交快照。未受理时 pending 继续 `PENDING`、run 继续 `SUSPENDED`，卡可替换文件重试。

不采用“继续先写正式任务文件，再增加删除按钮和取消清理”：它只能补救卡死，仍把未受理输入写成正式业务数据，并扩大补偿路径。

导出筛选将用户 draft、confirmed/latest 与批准决策并入同一 Redis 原子边界：确认前只在内存构造下一 revision，guard 获胜才写 draft、confirmed/latest、pending/decided，所有相关原文/PTTL纳入回滚；校验失败/拒绝/取消不产生提交事实且原技术草稿不变，同 revision 可直接重试。预检技术快照不与用户提交值混为一谈。

## 关键约束

- 不修改公共 `/api/files`、`/api/tasks/{id}/files/upload` 的契约，不让前端在工作区或公共业务接口做上下文对账；对账仍只发生于既定 AI 接口。
- 不新增依赖、不保留旧/新两条活动提交链、不引入第二套状态机或用户可见新状态。
- 临时文件引用不等于已受理业务数据。导入在 DB 事务内写 guarded Redis `APPROVED + acceptance=COMMITTING` 后再 commit；DB commit 是唯一对外受理点。正式行提交前对其他 DB 连接不可见，提交时 Redis 决策已存在；AI 的 COMMITTING 投影必须核对 attempt 正式行/hash，未提交统一按 PENDING，WAL/续跑不得提前批准。Redis 失败使 DB 回滚；DB commit 失败由事务恢复旧 TaskFile/storageKey，再以 guarded undo 恢复 Redis，恢复失败进入既有有界对账。物理旧文件仅 deleteAfterCommit 成功后删除，不承诺跨存储原子。
- 每次候选按 tenant/user + runId/toolCallId + attempt + fileIds 归属；服务端从原始字节推导覆盖与 hash，不混合旧 uploadId/既有 task_files。400/替换/取消/拒绝/停止清理本次原始 ZIP、派生 Excel、元数据/index/owner 和物理文件；unknown 先权威对账，TTL 仅兜底。
- 取消/拒绝/停止/替换只清理本次未受理临时上传，不删除既有已受理文件。
- 所有输入、恢复、取消、停止、刷新路径遵循同一数据边界。

## 验收

重点验证 5 个配置项 ZIP 仅含 1 个时可重选替换、正式业务表零写入、run 不结束；完整 ZIP 受理后成功进入预检；取消/拒绝/停止/刷新不恢复未提交值为权威数据；导出筛选同类边界及其他卡不回归。定向自动化后执行真实模型 + Chromium 场景验证并观测日志。
