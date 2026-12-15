# 模型配置/KB租户隔离返修方案（K3 修订稿）

证据：`remediation-tenant-ds-review.md`、首次独立K3 `remediation-tenant-fix-k3-review.md`、目录取证 `agent-7ezcoyhz/output.log`。保留已通过的DB/缓存/运行时租户隔离，不重写500个测试覆盖的正常路径。

## 1. 前端设置页身份边界

- 删除 `frontend/src/utils/ai-identity.ts` 的 `IDENTITY_CONFIG_SUBTREES` 排除，providers/models/settings与KB路径统一按当前身份注入 `X-Tenant-Id/X-User-Id`；同步该文件顶部/路径函数Javadoc及 `api/http.ts` 注释。
- 更新 `ai-tenant-identity-headers.spec.ts` 等旧断言：设置页每个provider/model/settings请求都带当前身份，身份切换后使用新身份；health/tools/tenants保持精确排除。
- KB当前无前端调用面，不新增页面或API；不得再声称KB被排除或KB前端已验收。

## 2. 共享活动与公平调度

- 删除 `TenantUserDirectory.tenants()` 作为后台任务来源，以及每实例直接遍历全部租户的 `initialRefreshTask/refreshTask/versionPollTask`。
- 使用同槽协调键：
  - `kb:cache:{kb:schedule}:active` ZSET：member=tenantId，score=最近真实用户活动时间；只在真实租户请求/管理reload时登记或续期24h，后台不续期。
  - `kb:cache:{kb:schedule}:due` ZSET：member=tenantId，score=下次版本检查时间；真实请求首次活动时 `ZADD NX now`，之后只由leader推进。
  - `kb:cache:{kb:schedule}:last-refresh` HASH：tenantId→leader最近源刷新**尝试**时间，仅作调度提示，不是语料事实；键TTL同样仅由真实活动续期24h，后台不得延长，inactive时随active/due一并条件删除。每次源刷新尝试都更新时间，失败保留既有重试计数/退避，禁止因失败每30s回源。
  - leader键 `kb:cache:{kb:schedule}:lease` 与fence键 `kb:cache:{kb:schedule}:fence`。
- 领导者每拍及每个租户工作前调用 `verifyHeld==HELD`，LOST/UNAVAILABLE立即停止后续工作。使用最初 `created=true` 句柄和五参 `markDriving` 显式30s TTL/10s续租；`created=false` 无释放权。关闭顺序：停止新拍→取消任务→停止续租→按owner+epoch释放→有界等待在飞刷新。
- 每拍 `ZRANGEBYSCORE due -inf now LIMIT 0 100` 处理到期租户，每个完成后将 `due.score=now+30s`；已处理租户自然移到未来，杜绝前100永久饥饿。版本检查每30s，只有 `last-refresh≥10m` 才执行源刷新。处理期间的请求活动只影响active，不改due的公平推进。
- 每拍另有界读取最多100个 `active.score<now-24h` 的member，Lua逐一比较score未变化后同时删除active/due/last-refresh；已续期member不得误删。active/due键只在真实活动时续期24h，inactive过期后lazy恢复。
- 本地轮转/检查时间戳只作可丢弃提示；共享manifest/cv3才是语料事实。

## 3. 请求收敛使用cv3，保留直连模式

- 共享 `manifest` HASH 内的 `version`（内容寻址cv3）是唯一跨实例语料版本事实；numeric `manifest:generation` 仅用于写删fencing，no-op递增不得触发重建。
- 每个实例在真实请求进入某租户且距上次检查≥30s时读取共享manifest cv3，与本实例已成功重建cv3比较；cv3不同才重建。no-op刷新导致generation变化但cv3不变时零重建。
- 共享manifest缺失或本地无可用快照时，经既有租户级lease强制lazy刷新并重新发布，不得把null cv3当“无变化”继续服务旧索引。失败保留旧索引并真实可观测，下一真实请求重试。
- `/kb/reload` 经既有缓存lease/manifest发布后更新当前实例，其他实例在下次真实请求按cv3收敛，不增加Pub/Sub。
- `cache.enabled=false` 或无 `StringRedisTemplate` 时保留既有direct-source装配：不创建/调用LeaseService、活动索引或共享leader；每实例direct-source本地索引各自执行既有10m刷新/reload，因为这些独立索引本身需要刷新，属于必要工作而非无意义重复。这是既有缓存功能开关，不是Cluster/单机拓扑分支，不得改成Redis硬依赖或静默删除直连能力。

## 4. 索引目录隔离与崩溃回收

- 构建路径改为 `tenant-<tenantId>/instance-<instanceId>/build-<UUID>`，杜绝nanoTime撞名。在线清理只处理当前instance自己的旧build，禁止互删其他实例目录。
- 每个instance启动时创建目录并对 `instance.lock` 获取排他 `FileLock`，锁与打开的 `FileChannel` 在KB服务整个生命周期内持有；获取失败不得使用该目录，必须失败关闭或换新的instance incarnation，禁止无锁读写。正常停止先退休快照再关闭锁/Channel，崩溃由操作系统释放锁。
- 崩溃回收复用现有KB调度器，每24h执行一次：按目录名游标回绕扫描 `tenant-* / instance-*` 的直接子项，每拍最多100个instance目录，不递归扫描活跃目录。清理者必须对同一 `instance.lock` 成功取得排他 `FileLock` 才能删除；取得锁即证明没有存活实例持有该目录，随后再次确认锁有效并在锁持有期间用既有RefreshBudget删除build内容，最后关闭锁/Channel并删除lock文件和空目录。锁获取失败、IO失败或文件系统不支持锁时一律保留，不得降级为无锁删除。
- 因锁贯穿生命周期，活跃旧索引不会被误删；崩溃目录在分批+回绕后有界回收，direct多清理者也只能有一个取得锁。新实例使用同一incarnation时，必须等清理锁释放后才能启动使用该目录。清理只由缓存模式leader执行；direct模式由各实例按同一锁协议执行必要回收。

## 5. 仓储与报告边界

- 生产调用点全部使用租户过滤；`JpaRepository` 框架继承方法不作为活动入口，不另建自定义框架基类。修正“旧全局查询方法删除”的过宽报告，保留静态审查和禁止新全局调用的审查要求。
- 无身份health不读租户配置；真实PG/Redis Cluster/多实例/滚动仍按实际执行记录，不能用500个聚焦测试外推。

## 必测

1. 前端设置页请求身份头、身份切换与旧排除测试迁移，typecheck。
2. 两个KB service实例共享LeaseService：只有一个leader工作；每拍及每租户verifyHeld；批次中途丢租停止；同主created=false不误释放；关闭/崩溃接管。
3. 超过100个活跃租户连续多拍、score并列、活动期间续期均不饥饿；inactive有界清理且不误删已续期member；manifest缺失/本地无快照lazy恢复。
4. no-op使generation前进但cv3不变时零重建；A/B实例按同一cv3各自收敛；direct-source无Redis装配/刷新/reload保持。
5. 两个instance构建目录不互删；活跃旧索引保留；崩溃alive过期目录分批回收；游标回绕、关闭释放、滚动/崩溃恢复有界。
6. 既有config/kb/tenant测试重跑，真实Cluster/多实例/滚动未执行则NOT_RUN。

## 施工边界

- 前端：`ai-identity.ts`、`api/http.ts`注释及直接测试。
- 后端：`KbService`、`KbSchedulerConfig`（仅必要调整）、共享活动/调度索引所需最小新类型、`LeaseService`仅复用不改语义、`KbConfig`实例目录、直接测试。
- 不改已通过的V10/配置实体/仓储/ProviderRegistry/KbCache协议，不新增依赖、第二调度池或Pub/Sub。
