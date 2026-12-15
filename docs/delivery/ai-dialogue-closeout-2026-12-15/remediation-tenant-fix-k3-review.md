# 模型配置/KB 租户隔离返修方案独立 K3.1 Pro 审查

## 结论

**CHANGES_REQUIRED**

共享 leader、活动租户索引、请求时收敛、复用 `LeaseService`、实例独立构建目录和前端统一补身份头的方向可以保留，但现方案还不能直接施工。活动索引的公平轮转与回收、leader 丢租后的停做、语料版本与写代次的分工、无 Redis 直连模式、崩溃构建目录回收均有未闭合契约；其中把 `manifest:generation` 当作请求重建信号会直接违背既有 KB 版本语义。

## 身份、范围与证据边界

身份自证输出：

```json
{"agentId":"agent-1838","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1838","usageModel":"kimi-code/k3.1-pro","usageTime":1797322040962}
```

字段与任务要求一致。实际审查仓库为 `<REPO_ROOT>`，审查对象为 `remediation-tenant-fix-plan.md`，并对照 DS 审查、原 R3、KB 既有刷新文档、当前 `LeaseService`/KB/前端实现及 `AGENTS.md`、`docs/delivery/development-standards.md`。

本次是**静态只读审查**。未修改生产或测试代码，未运行测试、构建、服务、真实 Redis/Cluster、多实例或滚动验证，未执行 Git 写操作，未派发子 agent，未使用 CU。上述环境验证均为 **NOT_RUN**。DS 报告中的两个阻断与当前代码一致，但本报告结论来自对上述实现的独立核对。

## brief 逐项判断

| 审查项 | 判断 | 依据 |
|---|---|---|
| 共享 leader + 活动索引能否消除“租户 × 实例”放大 | **方向成立，契约未闭合** | 单一全局 leader 可把稳态后台刷新从每实例一遍降为全局一遍；但“按 score 顺序取前 100，剩余下拍继续”没有游标、并列 score 排序和回绕规则，直接每拍从头取会永久饿死第 101 个以后的租户。 |
| 24h 活动索引是否让活跃 KB 漏刷新 | **真实活动持续登记时不会因 24h 本身漏刷新，但当前方案仍可能漏** | 活动 score 只应由真实请求/reload 续期，后台不续期是正确的；但缺少过期 member 的有界回收、ZSET key TTL、冷启动/缓存已失效时的 lazy 恢复细节，且分批饥饿会使活跃租户共享缓存 30 分钟 TTL 到期。 |
| 请求时共享 generation 收敛是否形成第二事实源 | **cv3 不会；numeric generation 被误用则会形成错误判据** | 既有 `manifest.version` 是与 manifest JSON 同 HASH 原子发布的内容寻址 cv3，适合各实例收敛；`manifest:generation` 仅用于写入/回收 fencing，no-op 也递增，不能作为“语料变化才重建”的信号。本地 `lastObservedVersion` 只是已重建 cv3 的缓存，不是跨实例事实源。 |
| `LeaseService` 键、续租、fence、生命周期能否复用 | **能复用，但必须补调用契约** | 拟定 lease/fence 键同 `{kb:schedule}` 槽，lease 在 tag 后还有 `:lease` 后缀，`epochKeyFor` 可生成同槽计数器；已有 `markDriving(..., renewTtl, renewInterval)`、`verifyHeld`、`stopDriving(lease)` 和条件 release 足够，无需新锁或线程池。全局 leader fence 不会自动进入 KB 的 manifest 发布 Lua，丢租后必须显式停做。 |
| 构建目录隔离是否完整 | **在线互删问题可解决，崩溃回收不完整** | `tenant/instance/build` 加只清当前 instance 能避免共享文件系统互删；但 `InstanceId` 每进程含 PID 和随机后缀，崩溃/滚动后新实例不会清理旧 instance 目录，当前方案会留下无界孤儿目录。 |
| 前端身份头是否闭合 | **主路径闭合，注释需一并修正** | 删除 `IDENTITY_CONFIG_SUBTREES` 后，现有 Axios 拦截器会给 `aiConfig.ts` 的 provider/model/settings 全部请求补当前身份；health/tools/tenants 精确排除保持不变，`/ai/kb` 当前本就在身份域。无需新增 KB 前端。`ai-identity.ts` 顶部“模型配置不纳入”及路径函数 Javadoc 也必须同步，不能只改 `http.ts` 注释。 |
| 仓储与报告边界 | **可接受** | 生产调用点继续使用租户查询，保留 `JpaRepository` 框架能力并修正“旧全局方法删除”的过宽表述，符合当前实际；不得把 500 个聚焦测试外推为真实 PG/Cluster/多实例/滚动证据。 |

## 必须返修的阻断项

### 1. 活动 ZSET 缺少可实现的公平、过期和恢复算法

方案 `:14-16` 只规定 member/score、24h 和每拍 100，没有规定：

- 活跃集合的 score 过滤条件、key 自身 TTL，以及长期有其他租户活动时陈旧 member 如何有界移除；只给 ZSET key 续 TTL 不会删除旧 member。
- 每拍之后的续接位置、相同 score 的确定性次序、回绕，以及处理期间 score 被真实请求更新时如何避免 offset 分页跳过或重复。
- inactive 后共享 manifest 已过期或缺失时，下一次真实请求如何强制 lazy 刷新并重新发布，而不是把 `null` 版本当作“无变化”继续服务旧索引。

**返修要求：**固定真实活动登记点、24h 过滤与 key TTL；使用确定性的 `(score, tenantId)` 轮转/回绕语义，每拍最多 100，游标只能作为调度提示，不能成为语料事实源；陈旧 member 采用有界且不会误删已续期 member 的回收；补齐 manifest 缺失和本地无快照的冷启动。增加超过 100 个活跃租户连续多拍、score 并列、活动期间续期、inactive 过期及 lazy 恢复测试。

### 2. 全局 leader 丢租不会自动拒绝 KB 写，现有方案的中途停做与测试表述不成立

`LeaseService.verifyHeld` 只提供显式所有权检查（`LeaseService.java:795-835`）；续租任务确定 LOST 后会停本地续租（`:1427-1432`），但不会取消已经在执行的 100 租户批次。KB 实际发布仍由每个 `CachedKbSource` 的租户级 token lease 和 numeric generation 保护（`CachedKbSource.java:287-303,359-382,606-611`），全局 `{kb:schedule}` fence 不在该发布 Lua 内。

因此，“只在持领导租约时执行”必须落实为每拍及每个租户工作前的 `verifyHeld == HELD`；LOST/UNAVAILABLE 均停止后续工作。已在飞的缓存发布继续由既有租户级 lease/generation 防旧写，不得声称全局 fence 会自动拒绝它。

同时保留最初 `created=true` 的 leader 句柄，使用五参 `markDriving` 显式传 30s TTL 和 10s 间隔；重入所得 `created=false` 句柄没有释放权（`LeaseService.java:70-74,891-919`）。关闭顺序需覆盖停止新拍、取消任务、停止续租、按 owner+epoch 释放及有界等待在飞刷新。补“批次中途丢租”“同主重入句柄不误释放”“关闭/崩溃接管”测试。

### 3. 请求收敛必须使用 cv3，不得使用 numeric generation 判断语料变化

既有文档明确：`manifest` HASH 内的 `version` 是内容寻址 cv3，`docs` value 与 `manifest:generation` 只作写入/回收 fencing，no-op 轮次也抬 generation（`docs/delivery/06-新项目复用与落地指南.md:784,789-794`）。代码亦如此：

- `KbCache.corpusVersion()` 读 manifest HASH 的 `version`，`nextGeneration()` 则 INCR 独立 generation 键（`KbCache.java:277-298`）。
- `CachedKbSource` 以 cv3 与 `lastSeenVersion` 比较后从共享 manifest 重建（`CachedKbSource.java:156-165`）。
- `KbService.lastObservedVersion` 保存的是成功刷新返回的 `corpusVersion`（`KbService.java:806-809`）。

**返修要求：**把方案中的“按共享 generation 收敛”统一改为“读取共享 manifest HASH 的 cv3，与本实例已成功重建的 cv3 比较”；numeric generation 继续只承担写/删 fence。只有 cv3 不同、共享 manifest 缺失需 lazy 恢复或本实例无可用快照时才进入相应刷新路径。增加 no-op 刷新 generation 前进但 cv3 不变、本实例零重建，以及 A/B 实例按同一 cv3 各自收敛的断言。

### 4. 未覆盖 `cache.enabled=false` / 无 `StringRedisTemplate` 的既有直连模式，可能造成启动和刷新回归

当前 `KbConfig` 明确支持缓存关闭或没有 Redis Bean 时直接使用每租户 source（`KbConfig.java:20-47`），配置注释也保留 Redis 不可用时直连源语义（`AiProperties.java:1377-1382`）。新方案却让后台调度、活动索引和请求收敛都依赖 Redis/`LeaseService`，而 `LeaseService` 生产构造器强制要求 `StringRedisTemplate`（`LeaseService.java:562-565`）。方案没有说明此模式下：

- Bean 如何装配，是否会把原本可启动的 direct-source KB 变成启动失败；
- 10m 刷新和 reload 如何继续；
- 没有共享 manifest 时请求收敛如何处理。

**返修要求：**补出该既有模式的最小行为契约及测试，不得静默删除直连能力或把它改成 Redis 硬依赖。若无法同时满足既有直连语义与共享协调红线，应先形成明确规格裁决再施工，不能由实现者自行选择降级或拓扑分支。

### 5. 实例目录方案未覆盖崩溃后的有界回收

`InstanceId` 在每次进程启动时重新生成（`InstanceId.java:21-22`）。按现方案，正常运行的实例只清自己的旧 build，崩溃后其目录不再属于任何新实例；滚动次数增加会持续积累 `instance-*` 及 Lucene 文件。这与“滚动/崩溃恢复有界”和本地索引只是可重建缓存的目标不符。

**返修要求：**保留“在线清理不得互删其他活跃实例”的隔离原则，同时补充崩溃遗留目录的有界回收/保留契约和共享文件系统滚动测试。不得为了清理重新引入无界目录扫描，也不得用新增复杂注册系统替代本次最小返修目标。

## 可保留的施工范围

- 删除前端配置子树排除并迁移旧断言；同步 `ai-identity.ts` 与 `http.ts` 全部相关注释。health/tools/tenants 精确排除不动，KB 不新增页面或 API。
- 后台不再从 `TenantUserDirectory.tenants()` 发现工作；复用现有 KB 单线程调度器和 `LeaseService` 续租池，不新增第二套锁、调度池或 Pub/Sub。
- 共享 manifest/cv3 是唯一跨实例语料版本事实，本地 `tenantStates`、检查时间戳和轮转游标只作可丢弃缓存/调度提示。
- 构建路径加入 tenant 与 instance，并限制在线清理范围；另按阻断 5 补崩溃遗留处理。
- 真实 PG、Redis Cluster、多实例和受控滚动若未实际执行，报告必须逐项写 `NOT_RUN`；聚焦单测不能替代这些证据。

完成上述返修并补充对应测试矩阵后，需再次独立 K3.1 Pro 复核，当前方案不得作为施工依据。


---

# Scoped re-review：修订稿五阻断复核

## Scoped 结论

**CHANGES_REQUIRED**

修订稿已经闭合逐拍/逐租户验租与 created 语义、cv3/no-op、direct-source 既有模式，以及 due/active 公平调度的主体设计；due/active/last-refresh 只是共享调度元数据，不是第二语料事实源。当前仍不能批准施工：alive 回收存在可误删活跃实例的竞态，且 `last-refresh` 的 Redis 生命周期未闭合。

本次身份自证输出：

```json
{"agentId":"agent-1838","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1838","usageModel":"kimi-code/k3.1-pro","usageTime":1797323073622}
```

审查范围为修订稿、上次报告和目录取证，并沿用已核对的当前 `KbConfig`、`LeaseService`、KB 缓存及目录实现。本次仍为静态只读复核；未修改生产/测试代码，未运行测试或构建，未执行 Git 写操作，未使用 CU。真实共享文件系统、多实例及滚动场景均为 **NOT_RUN**。

## 五阻断逐项复核

| 原阻断 | Scoped 判断 | 复核结果 |
|---|---|---|
| 1. due 公平推进与 active 过期回收 | **主体闭合，仍有一个生命周期缺项** | `due <= now LIMIT 100` 处理后推进到未来，能够避免每拍重复前 100；请求只更新 active、不改 due，避免活动干扰公平性。active 过期页按原 score 比较后原子删除 active/due/last-refresh，可保护已续期 member。due 是下次检查时间，active 是真实活动边界，last-refresh 是源刷新调度提示，三者均不参与语料版本判定，**不构成第二事实源**。但方案只写 active/due 键续期 24h，未给 `last-refresh` HASH 指定 TTL；所有 Redis 数据都必须有匹配生命周期的 TTL，需补齐。 |
| 2. 逐拍逐租户 verifyHeld 与 created 语义 | **已闭合** | 修订稿明确每拍及每租户工作前 `verifyHeld == HELD`，LOST/UNAVAILABLE 停止后续工作；保留最初 `created=true` 句柄、五参 `markDriving` 显式 30s/10s、`created=false` 不释放，以及关闭顺序，符合现有 `LeaseService` 契约。既有租户级 lease/generation 继续保护在飞发布，无需把全局 fence 塞入 KB 发布协议。 |
| 3. cv3 与 no-op | **已闭合** | 修订稿明确共享 manifest HASH 的 cv3 是唯一跨实例语料版本，numeric generation 只负责写删 fencing；generation 前进而 cv3 不变时零重建。manifest 缺失或本地无快照会 lazy 强制刷新，失败保旧且下一真实请求重试，符合既有语义。 |
| 4. direct-source 无 Redis | **已闭合** | `KbConfig.java:20-47` 本来就按 `cache.enabled` 与 `StringRedisTemplate` 是否可装配选择 direct-source，`AiProperties.java:1377-1382` 也明确该既有缓存开关。修订稿沿用同一装配边界，没有读取 Cluster/节点数/实例数，也不是单机拓扑探测。无共享 manifest 时，每个进程的本地 Lucene 索引分别需要 10m 刷新/reload，属于各自必要工作；保留该路径不会把 Redis 变成硬依赖。 |
| 5. 实例 alive 目录有界回收 | **未闭合，存在误删活跃实例竞态** | 每实例 alive、分批游标和只删过期目录的方向可以有界回收崩溃遗留，但“读取 alive mtime → 判定超过 24h → 递归删除”不是原子操作。心跳可能在判定后、删除前或删除期间更新；“目录正在写 alive 时保留”没有给出可实现的跨进程互斥协议。目录取证也确认现有 reader/refcount 只在本 JVM 可见，其他进程无法据此判断目录是否仍在使用。direct 模式还允许多个实例同时回收，进一步放大该竞态。 |

## 批准前必须修正的两点

1. **给 alive 回收补跨进程安全边界。** 回收者必须通过明确的文件锁或等效原子认领机制与 heartbeat/目录使用者互斥，并在取得互斥后重新确认 alive 已过期，再执行删除；仅有 mtime 预读和“正在写时保留”的文字不足。该协议同时覆盖缓存模式唯一 leader 与 direct 模式多清理者，且不得删除已重新心跳或正在使用的目录。增加“过期判定后、删除前发生心跳”“递归删除期间心跳”“direct 两清理者竞争”“活跃旧索引保留”测试。无需新增注册中心或另一套调度系统。
2. **补齐 `last-refresh` 生命周期。** 为其规定与调度数据一致的明确 TTL/续期和过期清理规则，只能由真实活动续期，后台不得借刷新延长活动生命周期；同时把 `last-refresh` 明确为源刷新**尝试**时间，或保留既有失败退避，避免失败时因该值不前进每 30s 回源一次。

除上述两点外，本轮 scoped 复核未发现需要推翻修订稿其他设计的理由。修正后仍须按既定流程复核；当前结论明确为 **CHANGES_REQUIRED**，不得据本报告开始施工。


---

# Final scoped re-review：两项残余阻断复核

## Final scoped 结论

**DESIGN_APPROVED**

本次两项修订已彻底闭合上次报告的残余阻断：活跃实例目录误删、direct 多清理者竞争以及 `last-refresh` 生命周期。此前已经批准的 due/active 公平调度、逐拍逐租户验租与 created 语义、cv3/no-op、direct-source 装配、前端身份头及其余施工边界均保持不变，本轮不要求扩改。

本次身份自证输出：

```json
{"agentId":"agent-1838","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1838","usageModel":"kimi-code/k3.1-pro","usageTime":1797323477047}
```

本次仅静态核对修订方案与上次报告，未修改生产/测试代码，未运行测试或构建，未执行 Git 写操作，未使用 CU。真实共享文件系统锁行为、Redis Cluster、多实例和受控滚动仍为 **NOT_RUN**，本结论是设计批准，不是运行验收。

## 两项变化核对

| 变化 | 结论 | 依据与闭合边界 |
|---|---|---|
| `last-refresh` 记录源刷新尝试时间，真实活动维持 24h TTL，inactive 条件删除，失败保留退避 | **已闭合** | 修订稿 `:17` 明确该值是每次源刷新**尝试**时间而非成功时间，因此失败也会推进调度时间，并保留既有重试计数/退避，不会退化为每 30s 回源。键 TTL 只由真实活动续期 24h，后台不得延长；inactive 时与 active/due 按原 score 条件一并删除，满足 Redis 数据生命周期和防误删续期 member 的要求。它仍只是调度提示，不成为第二语料事实源。 |
| 实例终身排他 `instance.lock`，清理者持同一把锁复核并删除，失败/不支持一律保留 | **已闭合** | 修订稿 `:35-37` 要求实例在任何目录读写前取得排他 `FileLock`，锁与 `FileChannel` 贯穿 KB 服务整个生命周期；无锁不得使用目录，正常停止先退休快照再释放，崩溃由操作系统释放。清理者只有取得同一把排他锁才可删除，并在锁持有期间完成 build 内容删除；因此活跃实例与清理者不能同时进入目录使用/删除临界区，原先 mtime 判定后的活跃误删窗口已消除。锁获取、IO 或文件系统支持失败均保留目录，没有无锁删除降级。 |

## 活跃误删与 direct 多清理者判定

- **活跃实例保护：闭合。** 活跃实例必须先持锁才能使用目录；清理者取得锁即证明原持有者已经正常释放或崩溃释放。清理在持锁期间执行，活跃 reader/writer 不会与递归删除并发。
- **direct 多清理者：闭合。** 多个清理者竞争同一 `instance.lock` 时只有一个能取得排他锁，其余按方案保留；不需要 Redis leader，也不新增另一套协调系统。
- **崩溃回收：闭合。** 操作系统在进程崩溃后释放文件锁，后续清理者可以取得锁并按既有分批游标、每拍最多 100 个 instance 目录和 RefreshBudget 回收，保持有界推进。
- **同 incarnation 复用：按修订稿 `:37` 的等待清理锁契约执行。** 新实例在清理方仍持锁时不得启动使用该目录；任何锁获取失败均按失败关闭或更换 incarnation 处理，禁止绕过锁。

上次要求的两项返修均已完成，当前方案可以作为后续施工依据；施工仍须执行方案既定测试，并如实区分聚焦测试与真实共享文件系统、多实例、滚动验证证据。
