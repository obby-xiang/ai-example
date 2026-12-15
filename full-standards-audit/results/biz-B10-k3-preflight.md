# 后端业务 B10 — K3.1 Pro 施工前独立复核

- 复核性质：**只读静态 preflight**。已读主仓 `AGENTS.md`、`docs/delivery/development-standards.md`、B10 brief、brief 指定的 6 个生产文件，以及 AI 侧直接调用链和 A 组共享接口。
- 基线：主仓 HEAD `45c2ddf7`。
- 本轮未修改生产源码或测试，未运行测试、编译、构建、服务、Redis 或浏览器，未派子 agent；仅写入本报告。
- 总结论：**可按本报告白名单施工，无需新增产品规格。confirm 原子化必须同时修正两个键的 hash tag；只把 SET+EXPIRE 搬进 Lua 而保留现有键形，在 Redis Cluster 仍会跨槽，不能放行。**

## 1. 已核对的范围与真实调用链

Brief 实际路径为 `.superpowers/sdd/full-standards-audit/briefs/backend-business/B10-export-filter-validation.md`。本次完整阅读以下 6 个生产文件：

1. `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterConditionValidator.java`
2. `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterControl.java`
3. `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterDefinition.java`
4. `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterDraftStore.java`
5. `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterOptionProvider.java`
6. `backend/src/main/java/com/example/configmgr/export/filter/ExportFilterOptionService.java`

直接生产消费者已核对：

- `CreateTaskReferenceResolver.java:121-165`：`fixedSchemaFields` 只用于创建阶段固定 schema 匹配/丢弃；schema 读取失败目前由 `declaredFieldsOrEmpty` 记录 WARN 后返回空字段集，创建链继续按既有宽松策略丢弃预填。
- `RunContextRefresher.java:368-415`：`buildDraftItems` 重建预填，再与现有草稿合并；公共字段叠加，明确点名配置整体替换该配置的条件。
- `ToolPreflightService.java:303-332,403-457`：`sanitizeDraftItems` 和 `buildDraftItems` 进入出卡草稿；已有条目（包括用户明确清空的空条件）优先，不被创建预填覆盖。
- `ConfirmGate.java:1962-2017`：批准时先写当前提交草案，再 `confirm`，随后核对返回 Draft 的 task/revision/items；确认结果继续写回 pending。
- `SpToolCallingManager.java:3097-3125`：续跑只读 `readConfirmed`；缺失、损坏或读取失败均阻止执行，不会退化为全量导出。
- `SessionActivityRenewal.java:503-552,667-677`：通过 `draftKey`/`confirmedKey` 公共拼键口续期；`AiSessionPurgeService.java:1231-1244` 通过同一 store 删除草稿和确认键。
- `JobController.java:71-96`：固定 schema/选项 HTTP 入口；`ExportLaunchService.java:42-69` 最终启动仍走严格规范化、完整快照冻结。

A 组共享接口也已直接阅读：`DefinitionCatalog`、`DefinitionSlotCatalog`、`SlotDefinition`、`FormOptionSourceRegistry`、`FormOptionSource`、`TenantKeyScope`、`RunKeyScope`、`AiProperties` 的会话 TTL 口径。

## 2. 固定 schema 下的宽松重建与严格启动边界

### 2.1 必须保留的现有语义

`ExportFilterConditionValidator` 的两条路径不能混同：

- **创建/出卡草案宽松**：`fixedSchemaFields`、`buildDraftItems`、`sanitizeDraftItems` 继续只保留固定 schema 中可用的字段值；不匹配、不可解析、选项不可用的预填可以丢弃，不做 required 校验，不阻断创建或出卡。
- **启动严格**：`normalizeLaunchItem → normalizeValues → normalizeValue/normalizeMultiSelect` 继续拒绝未知字段、required 为空、非法控件值和非法选项；schema/选项读取异常继续向上抛出，不能借草案宽松策略静默变成空条件或全量导出。

`draftTargets` 的公共/专属边界不变：

- 公共 `taxCalcCommunityCode` 可以共享到全部已选配置；单配置下未写 owner 的字段仍按现有规则处理。
- 多配置下的配置专属字段必须有合法 `defCode` 归属；无归属、归属未选配置的条目继续丢弃。
- `putIfAbsent` 的首个可用值优先、defCode 去空白/去重、显式空草案保留等现有结果不变。

`values.isEmpty()` 与 `selected.isEmpty()` 所在的值域已经由类型判断或新建集合保证非 null，**保留直接 `isEmpty`，不为形式统一改成 Commons，也不改变空多选语义**：空多选表示该字段未设置；required 字段在启动链仍失败，不能解释为全选或匹配全部。

### 2.2 异常可观测与逐字段 WARN 聚合

允许只改 `declaredFieldsOrEmpty` 和 `draftValue` 的日志接线：

- 保留 catch 后丢弃不可用草案预填的控制流，但不得删除 WARN、不得空吞、不得把基础设施读取失败描述成正常“无字段”。
- 复用项目现有 `com.example.configmgr.common.LogThrottler`；按稳定、有限笛卡尔积的分类键聚合，例如 schema 读取按 `defCode`，字段值按固定 `definition.key()`。其 `suppressedCount` 保留窗口内重复次数，不新增本地聚合计时器、Redis 键或指标存储。
- 日志只含安全标量 `defCode`/`field` 和聚合计数；不得输出原始条件值、选项值集合、整个 Item/JSON。异常对象继续作为最后一个 `Throwable` 参数。
- 正常字段不记 WARN，返回值不变。启动严格路径不新增 catch，不用 `LogThrottler` 包装成降级成功。

这比新增操作级 collector 更符合 brief 的窄修改范围；也避免每个坏字段在每个配置目标上重复刷相同堆栈。固定 schema 的字段分类有界，`LogThrottler` 自身另有 1024 键上限。

## 3. Nullness：全部改 Spring，并显式保留原 fail-fast

Lombok `@NonNull` 不只是类型标记，它当前会为构造器/方法生成运行时 null 检查。因此**不能只换 import**。本批 6 文件内所有 `lombok.NonNull` 均改为唯一的 `org.springframework.lang.NonNull`，并在原检查边界用 `Objects.requireNonNull` 显式保留 NPE fail-fast：

| 文件 | 必须保留的显式检查 |
| --- | --- |
| `ExportFilterConditionValidator` | 构造器 `schemaService`、`optionService`；`normalizeLaunchItem` 的 `item`。 |
| `ExportFilterDefinition` | 新增 compact constructor，对 `key`、`label`、`control` 分别 `requireNonNull`；`optionProvider` 仍可空，`required` 仍为基本类型。 |
| `ExportFilterDraftStore` | 构造器 `redis`、`properties`；`write` 的 `items`；`Draft` compact constructor 在 `List.copyOf` 前显式检查 `items`。 |
| `ExportFilterOptionService` | 构造器 `catalog`、`businessOptions`、`taxUnitCatalog`；`options` 的 `providerKey`。 |

其余现有非空检查不删除。`ExportFilterDefinition` 的 record、`@JsonProperty` 值、组件顺序和 JSON 形状不变；`Draft.items` 的不可变副本不变。不得改成只依赖 Spring 注解，也不得改用 `Assert.notNull` 悄悄把原 NPE 契约改成别的异常类型。

`ExportFilterControl` 与 `ExportFilterOptionProvider` 无 Nullness 修改需要，保持原样。

## 4. OptionService：空字段防御、未知 provider 失败关闭、消除全量重复构建

### 4.1 空字段与未知 provider

- `registerDefinitionProviders` 遍历字段时必须容忍 `definition.fields()` 为 null；可用 Commons Collections `CollectionUtils.emptyIfNull`，字段元素为 null 时跳过。不能因为有字段列表就假定外部接口/测试替身一定遵守 record compact constructor 的归一化。
- 字段列表为空不等于整个 definition 无效：`service:definition_fields:<defCode>` 仍应按现有规则注册/解析，只是没有静态字段 provider。
- 未知、空白或 URL 形式 provider 继续失败关闭；保留 `IllegalArgumentException("Unknown export filter option provider")`。`null` 在方法入口按上节显式 NPE，不能落入空 Map 并伪装成空选项。
- 已注册 provider 自身抛出的异常原样向上传播，不能改成 `List.of()`。

### 4.2 不做永久缓存，改为只解析当前 provider

`DefinitionSlotCatalog` 的类注释和实现明确是 `DefinitionService.findAll()` 的**每次现读快照**，静态选项也来自当前字段定义。因此把 `providers()` 结果在 Bean 构造时或首次调用后永久缓存，会让定义/枚举更新后仍使用旧 key 和旧 `optionValues`，属于行为回退，不在白名单内。

允许把“每次为任意一个 key 构建完整 Map、全部 lambda、全部 StaticProvider”改为**闭集定向解析**：

1. `service:definitions:GLOBAL/COUNTRY/TAX_UNIT` 三个精确 key 直接生成既有 businessOptions 调用，不为它们读取整张 catalog。
2. 其他 key 最多取得一次 `catalog.list()` 快照；只为匹配的 definition/field 检查 `service:definition_fields:<defCode>` 或 `static:<defCode>.<fieldCode>` 的既有精确 key 格式。
3. 仅实际命中静态 key 时创建一个 `StaticExportFilterOptionProvider`；未命中走同一个未知 provider 异常。按需拆小私有 helper，遵守方法 50 行/复杂度 20。
4. provider key、选项 value/label、顺序和每次现读动态定义的语义全部不变；不开放任意 URL、脚本或新 provider 类型。

这样消除的是“为单 key 反复构建整张注册表”，不是用陈旧缓存换性能，也无需修改 A 组 `DefinitionCatalog` 或 `FormOptionSourceRegistry`。

## 5. DraftStore.confirm：可复用既有 run 同槽 Lua 模式

### 5.1 当前缺陷不是只有非原子

`ExportFilterDraftStore.java:90-103` 当前先 `read`，再分别执行 confirmed `SET` 和 source `EXPIRE`，中间失败会留下半完成状态。此外当前两个 key 的 tag 不同：

- draft：`{tenant:user:session:<sessionId>:run:<runId>}`
- confirmed：`{tenant:user:run:<runId>:toolCall:<toolCallId>}`

所以直接新增双键 `EVAL` 会在 Cluster 触发 `CROSSSLOT`。必须把“同槽”和“原子 SET+EXPIRE”作为一个不可拆分的修复。

### 5.2 允许的键形与 Lua 形状

复用 A 组现有 `RunKeyScope.scoped(prefix, runId)`，让两个键共享 `{tenant:user:run:<runId>}`，把其余归属段放在 tag 外：

```text
ai:export:draft:{tenant:user:run:<runId>}:session:<escapedSessionId>
ai:export:confirmed:{tenant:user:run:<runId>}:toolCall:<escapedToolCallId>
```

`draftKey(sessionId, runId)` 与 `confirmedKey(runId, toolCallId)` 的 public 签名不变；sessionId/toolCallId 继续转义，租户/用户/run 隔离不变。项目未上线，直接切换当前键形，**不保留旧键双读、迁移或兼容回退**。

新增一个窄 `CONFIRM_SCRIPT`，在一次 Lua 内：

1. `GET KEYS[1]` source；不存在返回 nil，对应 Java `confirm == null`。
2. 将同一份 source 原文写入 `KEYS[2]`，使用 `SET ... PX ttlMs`。
3. 对 `KEYS[1]` 使用 `PEXPIRE ttlMs`。
4. 返回该原文；Java 继续通过唯一 `AiJsonUtils.OBJECT_MAPPER` 和现有 `readValue` 还原 `Draft`，解析失败仍抛出且不返回成功。

执行入口只传这两个同槽 key 和 `this.ttl.toMillis()`，Redis 执行异常继续包装为 `IllegalStateException("Failed to confirm export filter draft", ex)`。不得使用 pipeline 冒充事务，不得忽略 PEXPIRE/脚本异常，也不得先写 confirmed 再异步补 source TTL。

### 5.3 不变量与无需新增规格的依据

- `WRITE_SCRIPT` 不动：revision 仍从当前草案单调 +1，空 items 仍保持 JSON 数组及 revision 字符串形式。
- `confirm` 不增加 revision；正常确认返回的 `Draft.items/revision` 与原子读取到的 source 完全一致，`readConfirmed` 得到同一 Draft。
- 两个键每次确认都续为同一个 `AiProperties.getEffectiveSessionTtl()`，默认/上限仍 24h；没有永久键，TTL 数值和滑动活动来源不变。
- `read/write/readConfirmed/delete/deleteConfirmed` 的 public 签名、Draft JSON、pending 参数和启动 fingerprint 协议均不变。
- `SessionActivityRenewal` 与 `AiSessionPurgeService` 已调用公共拼键口，新键形自动贯通，无需修改 A 组生产文件。

这是对现行 `development-standards` §6.2/§6.7、既有固定导出 Redis 设计和 brief 原子性要求的缺陷修复；没有改变筛选 schema、用户交互、公共协议或 TTL 政策，故**无需新增规格，也不需另设第二套状态机**。

## 6. 施工白名单

| 文件 | 允许动作 | 明确禁止 |
| --- | --- | --- |
| `ExportFilterConditionValidator.java` | 换 Spring Nullness 并补显式检查；两个宽松重建 catch 改用 `LogThrottler` 聚合 WARN。 | 不改固定字段、owner 分发、required/未知字段/选项严格校验，不把启动异常降级为空条件。 |
| `ExportFilterDefinition.java` | 仅 Spring Nullness import、compact constructor 显式检查及必要格式调整。 | 不改 record 组件、JSON 字段、optionProvider 可空性。 |
| `ExportFilterDraftStore.java` | 复用 `RunKeyScope` 统一两键 run tag；新增 `CONFIRM_SCRIPT` 并只改 confirm 执行路径；本文件 Spring Nullness/显式检查。 | 不改 WRITE_SCRIPT revision、Draft JSON、公共方法签名、TTL 政策；不做旧键兼容。 |
| `ExportFilterOptionService.java` | null/空字段防御；按需解析单个闭集 provider；Spring Nullness/显式检查。 | 不永久缓存动态 catalog；不改 key/选项内容；未知 provider 和下游异常不得变成空成功。 |
| `ExportFilterControl.java` | 无需修改。 | 不增加控件或操作符。 |
| `ExportFilterOptionProvider.java` | 无需修改。 | 不新增通用注册协议。 |

既有测试只允许定向适配/补强，不新建平行测试框架：

- `ExportFilterDraftStoreTest`：fake 增加 `CONFIRM_SCRIPT` 分支；锁定一次双键脚本、同 run tag、同 TTL、返回 Draft/revision 不变、source/confirmed 都可跨 store 实例读取。fake 只能证明调用形状，不能冒充真实 Redis 原子性。
- `ExportFilterOptionServiceTest`：覆盖 null/空 fields、未知 provider 仍失败、动态 catalog 两次快照不陈旧、单 key 解析不构建无关 provider。
- `TaxUnitConditionValidatorTest` 及既有 `CreateTaskExportFilterDraftTest`/`RunContextRefresherContinuationTest`：保持正常公共字段预填、专属字段 owner、显式空集与草案合并语义；按 brief 定向补 schema 读取失败和坏字段的可观测分支。
- `ExportLaunchServiceTest` 的相关既有方法用于确认严格启动和正常确认链未回退。

本批不改 `ExportFilterSchemaService`、`ExportJobInput`、`ExportLaunchService`、`TaxUnitCatalog`、前端或通用条件组件；不顺手处理 `readValue` 双重包装、单构造器 `@Autowired` 等与本缺陷无关的盘点观察项。

## 7. A 组会签结论（静态接口/数据面）

**K3 对 A 组共享接口的会签结论：可按上述方案接线，无需 A 组生产代码变更。**

- `RunKeyScope` 正是现行身份 + run 同槽拼键口，复用即可满足双键 Lua 前提；无需在 B10 自造另一种 tag 规则。
- `AiProperties.getEffectiveSessionTtl()` 已把会话数据限制在 24h 内；B10 继续消费该口径，不新增 TTL 配置。
- `SessionActivityRenewal`/`AiSessionPurgeService` 经公共拼键和 store 方法间接收口，签名不变，故不需要跨批编辑；施工后仍须沿这两条链复测。
- `DefinitionCatalog` 的每次现读和 `FormOptionSourceRegistry` 的编译期闭集均保持；B10 定向解析不能反向要求 A 组增加永久缓存。
- 数据库边界不变：选项/schema 只读业务配置定义属于业务数据访问；AI 草案、确认、revision、pending 关联状态仍只在 Redis，本批不新增任何 AI 会话状态数据库读写。

该会签是**静态调用链兼容性结论**，不是 A 组独立运行验收，也不代表真实续期、销毁或 Cluster 已通过。

## 8. 验证状态与施工后证据要求

| 项目 | 本次状态 | 后续必须提供的真实证据 |
| --- | --- | --- |
| 单元/集成测试 | **NOT_RUN** | 按 brief 和现行单方法门禁逐方法执行；记录实际命令、方法名、结果，不能用 fake 结果外推真实 Redis。 |
| 编译/package | **NOT_RUN** | 施工后用 IDEA Maven 离线 package（不 clean），并完成 IDEA Reformat、逐 hunk 审查和 standards 门禁。 |
| 真实单节点 Redis | **NOT_RUN** | 实际读取 draft/confirmed 值与 PTTL；确认两键同 TTL、返回 Draft/revision 不变、缺失/损坏/故障不伪成功，并做命令失败后的状态核对。 |
| 真实 Redis Cluster | **NOT_RUN** | 对两个实际 key 执行 confirm Lua，验证同 slot、无 CROSSSLOT、原子 SET+PEXPIRE、TTL；覆盖多实例随机路由及实际 MOVED/ASK/故障口径，不能以单机代替。 |
| A 组活动续期/会话销毁 | **NOT_RUN** | 真实活动后核对新 draft/confirmed key 的 PTTL；销毁后核对两类键回收，无旧键兼容读取。 |
| WARN 聚合与正常预填 | **NOT_RUN** | 观测同类坏字段重复输入有聚合计数、无逐条刷屏，异常堆栈保留；正常预填无新增 WARN 且结果不变。 |

本报告只是施工前静态放行；不是施工后的代码批准、编译通过、测试通过或真实 Redis/Cluster 证据。
