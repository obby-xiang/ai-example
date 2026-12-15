# 后端业务 B10 — K3.1 Pro 最终独立审查

## 最终复核裁决（comment-only 返修后）

**最终结论：APPROVED（静态代码审查范围）。原唯一阻断项已闭环，无剩余返修项。**

- 最新 diff 为 **7 文件、24 个 hunk、+190/−52**：原 4 个功能生产文件 + 2 个测试文件，以及 `SessionActivityRenewal.java` 的 1 个 comment-only hunk。
- `SessionActivityRenewal.java:544` 已精确由 `ai:filter:confirmed:…` 改为 `ai:export:confirmed:…`；该文件没有 `addFormKeys`、续期计划、身份作用域、pipeline、TTL 或其他 A 组逻辑变化。
- 最新全 diff 中，原 4+2 文件的 hunk 与首次终审逐项一致；DeepSeek 返修复核另记录其去 CR 子集 SHA256 仍为 `b5b9c0d27e1d32b31de7dc0d562c19615d90c64d0399dc120af19f102a76f3bb`，全 diff 为 `773212cd33c0f38873b13d50faf99d60c8f0661300c03d3278f1cc76c2ddeb21`。
- 最新 worktree `git status --short`、`git diff --stat` 与上述 7 文件范围一致，`git diff --check` 无输出、退出码 0；本次只执行了这些只读核对，没有运行测试或构建。
- 最新 impl 继续记录最终 `test-compile` rc=0；DeepSeek 只读核对 `maven-status`、869 个主 class 和 1162 个测试 class 的时间戳与“修改后完整 test-compile”一致。本 K3 未重跑，rc=0 仍以施工证据为准。
- 既有 `TaxUnitConditionValidatorTest` 的 1 failure 仍按首次终审记录保留，不能写成测试全绿；真实 Redis、Cluster、多实例、活动续期与销毁均为 **NOT_RUN**，本 APPROVED 不外推为这些运行场景通过。

以下保留首次终审全文及当时的 `CHANGES_REQUIRED` 结论，作为返修历史；当前状态以本顶部裁决为准。

---

- 审查方式：**只读静态逐 hunk 终审**。本审查未修改源码/测试，未运行测试、编译、构建、格式化、服务或 Redis，未派子 agent；仅写入本报告。
- 基线：`45c2ddf778a14cd2b2e09cb4e1950eb0dde635da`。
- 最终变更：4 个生产文件 + 2 个测试文件，23 个 hunk，合计 **+189/−51**；worktree `git status --short` 与 `git diff --stat` 和该范围一致，无其他生产/测试变更混入。
- 材料说明：主仓浅层 `results/biz-B10-impl.md` 与 `diff/biz-B10.diff` 不存在，实际读取施工 worktree 的 `.worktrees/std-biz-b10/results/biz-B10-impl.md` 和 `.worktrees/std-biz-b10/diff/biz-B10.diff`；DeepSeek 复审来自同一 worktree。
- **最终结论：CHANGES_REQUIRED。4+2 功能 diff 本身可以接受；唯一必须返修项是 `SessionActivityRenewal.java:544` 的一行失实 Javadoc。只做 comment-only 修正，不改 A 组逻辑，不扩大功能 diff。**

## 1. 逐 hunk 审查结果

### 1.1 `ExportFilterConditionValidator.java` — 6 个 hunk，接受

| Hunk | 审查结论 |
| --- | --- |
| `@@ -1,13 +1,14 @@` | `lombok.NonNull` 改为 Spring `org.springframework.lang.NonNull`；引入既有 `LogThrottler`，无新依赖或并行日志工具。 |
| `@@ -15,6 +16,7 @@` | `Objects` import 仅服务显式 fail-fast。 |
| `@@ -27,8 +29,8 @@` | 构造器两个依赖改为 `Objects.requireNonNull`，保留原 Lombok 生成的 NPE 边界，赋值不变。 |
| `@@ -156,7 +158,8 @@` | schema 读取失败仍 WARN 后按创建阶段策略返回空字段集；改为按 `export-filter-schema:<defCode>` 聚合，未吞异常或扩大降级。 |
| `@@ -166,7 +169,8 @@` | 不可用预填仍逐字段丢弃；按固定 `definition.key()` 聚合 WARN，异常对象最后传递，原始条件值/实体 JSON 不入日志。 |
| `@@ -179,6 +183,7 @@` | `normalizeLaunchItem` 显式检查 item；未知字段、required、控件值和选项严格校验均未改。 |

固定筛选边界保持：`fixedSchemaFields/buildDraftItems/sanitizeDraftItems` 仍宽松，`normalizeLaunchItem` 仍严格；公共 `taxCalcCommunityCode`、配置专属字段 owner 分发、首个可用值、显式空草案以及 `values/selected.isEmpty()` 语义都没有 hunk 改动。没有新增通用操作符、通用表单或文本意图特判。

### 1.2 `ExportFilterDefinition.java` — 1 个 hunk，接受

`@@ -1,11 +1,19 @@` 将 Nullness 注解改为 Spring，并在 compact constructor 对 `key/label/control` 显式 `requireNonNull`。record 组件顺序、`@JsonProperty` 值、`optionProvider` 可空性和 `required` 基本类型不变，JSON 形状未变；原 Lombok 非空检查没有因换注解而丢失。

### 1.3 `ExportFilterDraftStore.java` — 6 个 hunk，接受

| Hunk | 审查结论 |
| --- | --- |
| `@@ -1,19 +1,20 @@` | 复用 `RunKeyScope` 替换手写 tag；Spring Nullness 与 `Objects` 接线正确，唯一 mapper 未变。 |
| `@@ -51,6 +52,17 @@` | `CONFIRM_SCRIPT` 为单 EVAL 的 `GET → nil | SET PX → PEXPIRE → 返回 source`，两写命令使用同一个 TTL 参数。 |
| `@@ -58,11 +70,12 @@` | redis/properties 与 write.items 显式 NPE fail-fast；TTL 仍取 `AiProperties.getEffectiveSessionTtl()`。 |
| `@@ -88,18 +101,16 @@` | 旧客户端 `read → SET → EXPIRE` 窗口被单次双键脚本取代；source 缺失返回 null，Redis 异常仍包装，返回原文仍由 `AiJsonUtils.OBJECT_MAPPER` 解析成 Draft。 |
| `@@ -132,16 +143,14 @@` | 两键共享 `{tenant:user:run:<runId>}`，session/toolCall 留在 tag 外并继续转义；公共拼键方法签名不变。 |
| `@@ -172,6 +181,7 @@` | `Draft.items` 在 `List.copyOf` 前显式检查，不可变副本与 record JSON 不变。 |

`WRITE_SCRIPT` 没有 hunk：revision 单调 +1、空 items 数组及 revision 字符串编码不变；confirm 不增加 revision。正常路径返回的 items/revision 与脚本 GET 到的 source 一致，confirmed 保存同一原文。

需要修正 DeepSeek 的两处表述：`normalizeLaunchItem(null)` 和 `options(null)` 在原代码中已经由 **Lombok `@NonNull` 在方法入口生成 NPE**；新 `Objects.requireNonNull` 是保持同一行为，不是“从方法内 NPE 提前”或“从 IAE 改为 NPE”。这不影响代码接受结论。

### 1.4 `ExportFilterOptionService.java` — 3 个 hunk，接受

- `@@ -4,17 +4,20 @@`：Spring Nullness、`StringUtils/Objects` 和三个固定 level 常量均为本批所需；没有新 provider 类型。
- `@@ -24,9 +27,9 @@`：三个构造器依赖显式 NPE，语义保持。
- `@@ -38,44 +41,57 @@`：从全量 Map/lambda/StaticProvider 构建改为定向闭集解析。三个 `service:definitions:*` 不读 catalog；其他 key 最多读取一次当前 catalog；空/null fields 和 null 元素安全；未知/空白/URL provider 仍抛原 IAE，下游异常不转空列表。

没有永久缓存，动态定义/枚举更新仍可见。新私有方法均远低于 50 行，分支清晰；没有修改 A 组 `DefinitionCatalog` 或 `FormOptionSourceRegistry`。

### 1.5 两个测试文件 — 7 个 hunk，接受

`ExportFilterDraftStoreTest` 的 5 个 hunk：

- 新用例锁定一次 CONFIRM_SCRIPT、两个准确 key、相同非空 hash tag、两键同 TTL、read/readConfirmed 与返回 Draft 相等。
- fake 只模拟脚本形状和 TTL，不声称真实 Redis 原子性；`hashTag` 辅助方法先断言花括号存在，不会让无 tag 键误通过。
- 既有确认归属、删除和读取失败断言未删除或放宽。

`ExportFilterOptionServiceTest` 的 2 个 hunk：新增 null fields 仍可解析 service provider、固定 definitions provider 不读 catalog、动态 catalog 每次现读三项针对性覆盖；原未知 provider 和下游异常同一实例断言保留。未以空断言或降低产品断言制造通过。

## 2. 双键 Lua、同槽、TTL 与续期/销毁全链

新键形为：

```text
ai:export:draft:{tenant:user:run:<runId>}:session:<escapedSessionId>
ai:export:confirmed:{tenant:user:run:<runId>}:toolCall:<escapedToolCallId>
```

静态一致性成立：

1. 两键只有 prefix 和 tag 后 suffix 不同，Cluster hash tag 完全相同，因此双键 EVAL 的同槽前提成立；没有用 pipeline 冒充事务。
2. `SET ... PX ttlMillis` 与 `PEXPIRE ... ttlMillis` 同源，正常执行不会只续一个键；没有永久键或新 TTL 配置。
3. `SessionActivityRenewal.java:313-317` 在记录身份的 `RunIdentityScope` 内构建计划，`:550` 和 `:675` 均调用 B10 公共拼键口，自动取得新键。`renewKeys` 在 `:870-913` 对每键独立 `pExpire`，不是跨键 Lua，不产生新跨槽操作。
4. `AiSessionPurgeService.java:745-750` 建立当前身份作用域；`:1231-1244` 通过 `delete/deleteConfirmed` 删除新键，并在 `:1223` 删除 run 主体之前执行。没有绕过公共拼键口的旧键字符串或双读/迁移分支。
5. `SpToolCallingManager` 继续只读 `readConfirmed`，缺失、损坏和读取失败仍阻止执行，不会因本批变化退化为全量导出。

以上证明的是代码路径和键形一致性；真实 Redis 原子性、Cluster 路由、多实例交错仍未实测。

## 3. 三个非阻断观察的独立裁决

### 3.1 损坏 source 会先复制到 confirmed，再由 Java 解析失败 — **本批无需逻辑返修**

正常 source 只能由 `WRITE_SCRIPT` 写入，脚本会校验 items JSON 并生成合法 Draft JSON；坏 source 需要外部破坏或人为写坏。当前行为下 confirm 和后续 readConfirmed 都抛错，执行链 fail-closed，两个残留键都有有限 TTL，不会伪成功或永久残留。把完整 Draft 语义校验移入 Lua，或重新引入预读+CAS，会扩大本批并增加新的竞态/异常面，不作为返修要求。真实损坏/故障路径仍为 NOT_RUN。

### 3.2 `SessionActivityRenewal` 旧 confirmed 键名注释 — **必须 comment-only 返修**

`backend/src/main/java/com/example/configmgr/ai/run/SessionActivityRenewal.java:544` 当前仍写：

```text
待决前端条目对应的筛选草稿确认键（ai:filter:confirmed:…）。
```

实际生产前缀在本批前后均为 `ai:export:confirmed:`，本批又明确改变其 run tag/suffix；继续保留 `ai:filter:confirmed` 会直接误导续期排查，违反开发规范 §3.3“注释描述当前行为”。DeepSeek 将其列为可留待以后的非阻断项，本终审不接受这一交付判断。

**唯一返修动作：**把该 Javadoc 中的 `ai:filter:confirmed:…` 精确改为 `ai:export:confirmed:…`。不得改 `addFormKeys`、续期计划、身份作用域、pipeline、TTL 或其他 A 组逻辑；无需新增行为测试。返修后须刷新 diff/stat、纳管审查记录/指纹和实际编译门禁，再复核这一单个 hunk。

### 3.3 重复 definition code 时旧实现后写覆盖、新实现首命中 — **无需返修**

该差异只出现在违反业务唯一性约束的 catalog 中：

- `ConfigDefinition.java:40-42` 的 `code` 为 `unique=true`。
- `ConfigField.java:19-20` 对 `(def_code, code)` 有唯一约束。
- H2 `db/migration/V1__schema.sql:23-47` 和 PostgreSQL `db/postgresql/V1__schema.sql:23-47` 均落实相应 UNIQUE 约束。

因此有效生产 catalog 不存在重复 definition/field provider key，首命中不会改变合法输入结果。无需为无效重复数据恢复“后写覆盖”或另加排序/去重状态机。

另两项 DeepSeek 补充观察也不需返修：`options(null)` 保持原 Lombok NPE；runId 花括号由转义改为 `RunKeyScope` 统一拒绝，与系统生成 runId 及其他 run 键契约一致。

## 4. 逐单测试与编译证据核对

本终审没有执行任何测试。施工报告明确记录每个方法一次独立 Maven 调用，未整类、未多方法、未循环或批量；现存 Surefire XML 也都是 `tests="1"`，与逐单口径一致。

现存报告原件可直接确认：

| 方法 | 报告结果 |
| --- | --- |
| `SessionActivityRenewalTest#renewsSessionRunAndFormKeysWithoutLeavingCursorState` | 1 run，0 failure，0 error |
| `AiSessionPurgeServiceTest#purgeDeletesExportDraftAndConfirmedKeysWithoutTouchingAnotherRun` | 1 run，0 failure，0 error |
| `ExportFilterDraftStoreTest#confirmUsesOneAtomicDoubleKeyScriptWithSharedRunTagAndSameTtl` | 1 run，0 failure，0 error |
| `ExportFilterOptionServiceTest#failsClosedWhenProviderIsUnknownOrFails` | 1 run，0 failure，0 error |
| `ExportLaunchServiceTest#rejectsInvalidConfigurationFieldAndOptionWithoutCreatingAJob` | 1 run，0 failure，0 error |
| `TaxUnitConditionValidatorTest#validatesEnabledCodesAsBatchAndNormalizesToUniqueInCondition` | **1 run，1 failure** |

施工说明另记录新 OptionService 三个方法及 DraftStore 两个回归方法逐单 rc=0；同类 Surefire 文件会被后续单方法覆盖，本终审不假装现存 XML 同时保留每一次历史执行。RED→GREEN 次数和最终 test-compile rc=0 均属施工报告证据，本次未重跑。

`TaxUnitConditionValidatorTest` 的失败是真实红色证据，不能写成全绿。静态原因是该测试 mock 未设置 `executionQueryKey`，默认 null 触发既有公共字段跳过分支，最终 conditions 为 `{}`；测试文件及该生产分支均不在本批 diff。可确认它不是这 23 个 hunk 引入的断言回退，但本终审未在父提交重跑，故不对“基线同样失败”作独立实测背书，也不要求借 B10 修改无关测试。

## 5. NOT_RUN 与交付边界

- 本 K3 终审的所有测试、test-compile/package、IDEA Reformat、standards CLI：**NOT_RUN**；只读核对施工报告和现存报告。
- 施工 `package`：**NOT_RUN**；施工报告仅声明最终 `test-compile` rc=0。
- 真实单节点 Redis 的 EVAL、GET/PTTL、故障与损坏 source：**NOT_RUN**。
- 真实 Redis Cluster 的同槽、无 CROSSSLOT、MOVED/ASK、多分片路由：**NOT_RUN**。
- 真实多实例 confirm/续期/purge 交错与随机路由：**NOT_RUN**。
- 真实活动续期 PTTL、销毁后两类新键回收：**NOT_RUN**。
- `LogThrottler` 的真实 suppressedCount、日志输出与堆栈观测：**NOT_RUN**。
- 全量测试、真实启动日志、前端/工具卡交互：**NOT_RUN**。

测试 fake、单方法报告和本静态终审均不能替代上述真实环境证据。

## 6. 放行条件

1. 仅完成 `SessionActivityRenewal.java:544` 的前缀 Javadoc comment-only 修正，四个功能生产文件和两个测试文件不再改行为。
2. 更新最终 diff/stat；按规范完成实际编译、IDEA Reformat、暂存区逐 hunk 审查、append-only standards 记录与指纹门禁。
3. K3 对新增注释 hunk 做短复核；若无其他变化，可将功能审查结论转为 APPROVED。真实 Redis/Cluster/多实例仍须另列 NOT_RUN，不能随代码批准自动写成通过。

**当前最终状态：CHANGES_REQUIRED（仅一行注释返修；无功能代码返修项）。**
