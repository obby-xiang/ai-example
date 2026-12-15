# 租户隔离后端返修brief

实际施工仓库：`<REPO_ROOT>`。禁止提交/暂存/推送。
最终方案：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-tenant-fix-plan.md`
独立K3批准：同目录 `remediation-tenant-fix-k3-review.md` 末尾DESIGN_APPROVED。必须逐条落实，不能缩减。

范围：`KbService`、`KbSchedulerConfig` 仅必要调整、共享活动/调度索引最小新类型、`LeaseService` 仅复用不改语义、`KbConfig` 实例目录及直接测试。不得改已通过的V10/配置实体/仓储/ProviderRegistry/KbCache协议，不新增依赖/第二调度池/PubSub。

实现：active/due/last-refresh同槽调度元数据及24h真实活动生命周期；due每拍≤100并推进未来；逐拍逐租户verifyHeld；created=true五参markDriving 30s/10s，created=false不释放；关闭顺序完整。cv3而非numeric generation收敛，no-op零重建；manifest/本地快照缺失lazy恢复；direct-source无Redis保留独立刷新。实例终身FileLock保护目录，清理者取得同一把锁后才删除，每拍≤100并回绕，失败/不支持锁一律保留。

先RED后GREEN，覆盖方案全部测试：>100公平、并发续期、inactive清理、leader丢租/接管/created语义、cv3/no-op、direct无Redis、活跃旧索引/崩溃目录/direct竞争。Maven独立target `<WORK_ROOT>/_ai-remediation-targets/tenant`，日志 `<WORK_ROOT>/_ai-remediation-logs/tenant/`。生产Read+Edit，禁止replace_all/脚本修改/CU。
报告：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-tenant-backend-report.md`，含独立功能逻辑变化清单、RED/GREEN、文件与NOT_RUN。
