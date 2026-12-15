# 后端业务 B11 — K3.1 Pro 施工前独立复核

- 复核性质：**只读静态 preflight**。已读主仓 `AGENTS.md`、`docs/delivery/development-standards.md`、B11 brief、7 个生产文件及 AI/作业侧直接调用链。
- 基线：主仓 HEAD `215b0cb6`。
- 本轮未修改生产源码或测试，未运行测试、编译、构建、服务、Redis 或 HTTP 请求，未派子 agent；仅写入本报告。
- 总结论：**可按本报告白名单施工，无需新增产品规格。真正需要行为修复的是 QueryMapper 空值/复制、固定表启动对账和 LaunchService 的任务条目 TOCTOU；ExportJobInput 深拷贝与 InputStore 冻结三态/TTL 已基本正确，应保持契约而非重写。**

## 1. 已核对范围与调用链

Brief 实际路径为 `.superpowers/sdd/full-standards-audit/briefs/backend-business/B11-export-filter-schema-launch.md`，指定 7 个生产文件：

1. `ExportFilterQueryMapper.java`
2. `ExportFilterSchemaResponse.java`
3. `ExportFilterSchemaService.java`
4. `ExportJobInput.java`
5. `ExportJobInputStore.java`
6. `ExportLaunchService.java`
7. `StaticExportFilterOptionProvider.java`

直接消费链已核对：

- `JobController.java:53-69`：人工 HTTP 导出入口，`taskId` 路径/正文一致后调用 `ExportLaunchService.launch`，合法创建仍返回 201。
- `SpToolCallingManager`：宿主筛选卡批准并认领后读取 confirmed Draft，最终由 `ExportLaunchService` 启动；缺失/损坏确认数据仍失败关闭。
- `JobService.java:163-203`：`createAndStartExport` 在事务内先 `taskService.lockForUpdate(taskId)`，再建 Job、执行 freeze 回调、登记 runner；回调异常回滚作业事务。
- `TaskService.java:505-554`：`selectDefs` 也在事务内先锁同一任务行，再删除/新增任务条目。因此该锁是关闭 LaunchService TOCTOU 的既有正确协调点。
- `ExportJobRunner.java:80-161,215-246`：Runner 只读冻结 Input；每个配置处理时 renew，run 的 finally 删除 Input；读取缺失/损坏不会退化为全量导出。
- `DefinitionCatalog/SlotDefinition`：SchemaService 每次现读目录；`SlotDefinition` 正常构造已把 null fields 归一为 `List.of()`，额外防御主要面向接口替身边界。
- `RunKeyScope`/`TenantKeyScope`/`AiProperties`：B10 AI 草案使用 run tag 和 ≤24h 会话 TTL；B11 作业输入使用显式身份 + job tag 和作业 TTL，两者不能混用。

## 2. QueryMapper：只补空值边界与 scopeKeys 所有权

### 2.1 `queryKey`

- `rowFields == null` 时不得 NPE；对公共 `taxCalcCommunityCode` 应视为“没有声明 `taxUnitCode` 可执行字段”，返回 null，由现有调用方跳过不支持的公共字段。
- 非公共字段仍原样返回 `fieldCode`，包括现有 null 口径；不得在本批发明额外字段白名单。
- `taxCalcCommunityCode → taxUnitCode` 仅在 rowFields 实际包含 `taxUnitCode` 时成立，正常映射不变。

### 2.2 `forDefinition`

- `source == null` 或 `source.fields == null` 的既有提前返回保持。
- 有字段条件需要映射而 `definition == null` 时，应明确 fail-fast；不能返回未映射 source 让公共字段误入执行查询，也不能静默变成无条件全量导出。
- definition.fields 或其 null 元素可做防御：缺少某行字段继续按“不支持该公共映射”处理。source 字段列表中的 null 条目不得引发无上下文 NPE；允许跳过空条目，但不能跳过真实非法字段条件。
- 新创建的 mapped `QueryCondition` 必须复制 `scopeKeys`，推荐 `new ArrayList<>(source.getScopeKeys())` 并保留 null/空集区别。不要用 `List.copyOf`，以免新增 null 元素拒绝和不可变性，改变 `QueryCondition` 的现有可变 Bean 契约。
- 提前直接返回 source 的路径没有新对象所有权，不必为了形式统一重写；fields、operator、value 和公共字段跳过规则保持。

Runner 后续 `ConditionEvaluator` 只读 scopeKeys，因此复制是隔离外部列表后续修改，不改变筛选结果。

## 3. SchemaService：固定表双向对账，固定 schema 内容和顺序零变化

允许在 `FILTER_DEFINITIONS` 与 `CONFIGURATION_FILTER_KEYS` 声明之后增加类加载/启动期不变量校验：

1. 每个 configuration key 引用的 filterKey 必须存在对应 definition；缺失立即失败，不允许到 `declared.key()` 才产生偶然 NPE。
2. 反向检查不得存在未被任何固定配置引用的孤儿 definition。
3. 同一 filterKey 不得被重复引用；技术错误消息使用英文并指出 filterKey。
4. `schemaFor` 可保留一个显式非空防御作为失败关闭，但不得 catch 后跳过缺失声明。

对账不得改变下列当前业务声明：

| 配置 | 配置专属字段顺序 | 公共字段 |
| --- | --- | --- |
| `MERP_HTAX_SS_040` | `taxRegimeCode` → `taxRegimeName` → `taxSystemType` → `enableFlag` | `taxCalcCommunityCode` 最后 |
| `MERP_HTAX_SS_050` | `taxCategoryCode` → `taxCategoryName` → `taxCategoryType` → `enableFlag` | `taxCalcCommunityCode` 最后 |
| `MERP_HTAX_SS_090` | `taxRateCode` → `taxRateCodeName` → `enableFlag` | `taxCalcCommunityCode` 最后 |

字段 label、control、optionProvider、required、静态 provider key 均不变。`Map.ofEntries` 的遍历顺序不得被误当成 schema 顺序；输出顺序继续只由 `CONFIGURATION_FILTER_KEYS` 的 List 决定，common 最后追加。

`definition.fields()` 可用 Commons Collections 做空防御，但不能把固定表自身缺 key 静默降级为空 schema。`catalog.list()` 每次现读语义保持，不新增永久缓存，不修改 A 组目录接口。

## 4. Spring Nullness、record 深拷贝与 JSON 契约

本批触及的所有 `lombok.NonNull` 均改为 `org.springframework.lang.NonNull`，并用 `Objects.requireNonNull` 保留原 Lombok 生成的 NPE fail-fast。**不能只换 import。**

### 4.1 `ExportFilterSchemaResponse`

显式检查：

- 外层 `schema`、`currentValues`、`fingerprint`；
- 内层 `Schema.defCode`、`defName`、`fields`。

`List.copyOf`、record 组件顺序、`@JsonProperty` 值、revision 的 `@JsonFormat(STRING)` 和 level 可空性不变。无字段可空语义扩展。

### 4.2 `ExportJobInput`

显式检查：外层 `items/fingerprint`，Item 的 `defCode/conditions`。现有深拷贝是正确的，应保留：

- 顶层 items 不可变副本；
- conditions 逐键复制；
- 嵌套 Map/List/对象数组或基本类型数组递归复制并包不可变；
- null value 继续保留，数组继续转换为列表，因此 Jackson JSON 数组形状不变。

不要为了简化改用 `Map.copyOf/List.copyOf` 处理嵌套 conditions，它们会拒绝现有合法 null value，改变 JSON 往返。不得引入第二个 mapper 或修改唯一 `AiJsonUtils` 配置。`taskId/revision` 十进制字符串 JSON、fingerprint 字段名和公开 record 签名均不变。

### 4.3 其余文件

- `ExportFilterSchemaService`：构造器 catalog，以及 executionQueryKey/schemaFor/displayNameFor/levelFor 原 `@NonNull` 参数显式检查。
- `ExportJobInputStore`：构造器 redis/properties 和 freeze.confirmed 显式检查。
- `ExportLaunchService`：两个 launch 重载的 submitted，以及双参数重载的 onJobCreated 显式检查。
- `StaticExportFilterOptionProvider`：values 列表显式检查，并逐元素 `Objects.requireNonNull(value, ...)`。

## 5. InputStore：冻结三态、fingerprint、TTL 与单键边界保持

### 5.1 三态与 SET NX

现有单键 Lua 的 `EXISTS` 后 `SET PX` 已在同一原子脚本内，功能上等价于“带 TTL 的不存在才写”。允许将它精确收敛为字面形式：

```lua
local written = redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2], 'NX')
if written then
  return 1
end
return 0
```

但**现有脚本不是非原子缺陷，不要求为了字面形式制造无意义 diff**。无论是否改写，Java 三态必须保持：

1. **首次冻结**：写入成功，返回本次完整 `ExportJobInput`。
2. **幂等复用**：键已存在，读取已存 Input；taskId + canonical items 所得 fingerprint 相同，返回已存对象，不用新 revision 覆盖旧快照。
3. **冲突/不可判定**：不同 snapshot、已存值缺失或不可读时抛出，不覆盖赢家、不伪造复用成功。

脚本 null/非 0/1 返回不得当成首次写入成功。fingerprint 继续使用唯一 mapper 的 `ORDER_MAP_ENTRIES_BY_KEYS` writer 和 SHA-256；revision 不进入指纹是现有明确行为：相同 task/items 跨 revision 复用首次冻结值，保持现有测试口径。

### 5.2 键与 TTL

键保持：

```text
job:export:input:{tenantId:userId:job:<jobId>}
```

- 所有 freeze/read/renew/delete 都是单键 EVAL/GET/EXPIRE/DEL；单键天然不涉及多键 CROSSSLOT，hash tag 已包含租户、用户和 job 身份。
- 不应套用 `RunKeyScope`：这里不是 runId 状态，且方法已经显式接收 tenantId/userId。继续复用 `TenantKeyScope.segmentOf(tenantId,userId)`。
- TTL 继续取 `JobHeartbeatRegistry.runnerActiveTtlFor(maxExecutionTime)`，即 `2 × maxExecutionTime + 5min`；不是 AI 24h 会话 TTL。
- Runner 每配置 renew、终态 finally delete 的生命周期不变；不得改成永久键或借 AI 会话续期。

`read/renew/delete` 的失败包装和缺失 renew 失败语义保持；不顺手处理与本批无关的单构造器 `@Autowired` 或 read null 双重包装。

## 6. LaunchService：保留数量/集合校验，关闭任务条目 TOCTOU

当前 `validate` 在 `createAndStartExport` 之前执行，读取任务条目时还没取得 JobService 内的任务行锁。随后 `selectDefs` 可先获得锁并改变条目，导致冻结快照不再等于创建作业时的任务条目。

**最小正确施工：复用现有任务行锁，不新增第二套锁。**

- 在 LaunchService 注入既有 `TaskService`；两个公开 launch 重载使用 Spring `@Transactional` 建立覆盖“校验 → JobService 建作业/freeze”的同一事务。
- `validate` 在读取 `taskItemRepository.findByTaskIdOrderBySortOrder` 之前调用 `taskService.lockForUpdate(submitted.taskId())`。
- JobService 内再次 `lockForUpdate` 会在同一事务/同一行上重入，锁顺序仍为既有 task → job；不修改 JobService、TaskService、TaskItemRepository 或数据库 schema。
- `selectDefs` 与启动由此串行：先变更选择则启动校验看到新集合；先启动则选择变更等待，随后按既有在途作业规则处理。
- freeze 仍留在 JobService 的 job 创建回调内，异常回滚；`RequestContextUtils.require` 和 onJobCreated 精确 jobId 回调不变。

现有校验全部保留：提交 items 非空、数量等于任务条目数、defCode 必须属于任务、提交 defCode 不重复。不得借本批新增“提交顺序必须等于任务 sortOrder”的限制；这会改变合法导出条目顺序，不是关闭 TOCTOU 所必需。合法提交的 201、规范化条件、revision 和作业创建路径不变。

## 7. StaticOptionProvider：null 元素继续失败关闭

`Map.of("value", value, "label", value)` 当前已对 null 元素抛 NPE，这是正确的失败方向。仅允许：

- values 列表和每个 value 显式 `requireNonNull`，把异常边界表达清楚；
- 保持 options 的声明顺序、value=label、Map 不可变和 `List.copyOf` 不可变副本。

不得过滤 null、替换为空串或返回部分选项；不得改变空白字符串的现有语义。

## 8. 施工白名单

| 文件 | 允许动作 | 明确禁止 |
| --- | --- | --- |
| `ExportFilterQueryMapper.java` | rowFields/definition/field 空边界；mapped scopeKeys defensive copy。 | 不改 taxUnitCode 映射、普通字段、operator/value；不静默全量。 |
| `ExportFilterSchemaResponse.java` | Spring Nullness + 原边界显式 NPE。 | 不改 record/JSON/集合不可变性。 |
| `ExportFilterSchemaService.java` | 固定表双向/重复对账、fields 空防御、Spring Nullness。 | 不改 040/050/090 内容顺序，不永久缓存 catalog，不通用化 schema。 |
| `ExportJobInput.java` | Spring Nullness + 显式 NPE；保留并测试既有深拷贝。 | 不改 JSON，不用禁止 null 的嵌套 copy API 重写。 |
| `ExportJobInputStore.java` | Spring Nullness；可选的等价 SET NX 字面收敛；补三态/TTL测试。 | 不改 fingerprint、revision 复用、键形、作业 TTL和失败语义。 |
| `ExportLaunchService.java` | 复用 TaskService 任务行锁，事务覆盖校验与建作业；Spring Nullness。 | 不改 JobService/TaskService，不新增锁协议或提交顺序限制。 |
| `StaticExportFilterOptionProvider.java` | Spring Nullness，列表和元素显式 NPE。 | 不跳过 null，不改选项内容/顺序。 |

既有测试优先定向补强：`ExportFilterSchemaServiceTest`、`ExportJobInputStoreTest`、`ExportLaunchServiceTest`、`ExportJobRunnerTest` 和现有选项测试。QueryMapper 可补直接单测；不新增第二套测试框架。所有行为测试仍按项目要求逐单方法执行，不能整类/批量冒充逐单。

## 9. 无需新增规格的依据与 A 组会签

### 9.1 规格结论

**无需新增规格。**这些修改只落实既有规范：外部输入空值安全、不可变快照所有权、固定 schema 声明一致性、Redis 幂等/TTL、多实例任务行锁和失败关闭。公共 API/JSON、固定筛选内容、provider key、冻结三态、201 创建和 TTL 政策均不变，也没有新增通用筛选、状态机、依赖或持久化协议。

### 9.2 A 组静态会签结论

**A 组共享接口可直接复用，无需 A 组生产代码变更。**

- `DefinitionCatalog/SlotDefinition` 契约不变；B11 只在消费侧补空防御，不要求 A 组缓存或修改 record。
- B10 的 `RunKeyScope` + 24h AI 草案链继续保持；B11 不移动 draft/confirmed 键，也不改变其续期/销毁。
- B11 InputStore 是显式身份的作业快照，继续使用 TenantKeyScope 和 runner-active TTL；不得因 brief 的“AI 相关会签”而误改成 RunKeyScope/24h。
- TaskService 任务行锁是业务任务域既有能力，复用不改变 A 组 AI 数据面；AI 会话/运行状态仍不新增数据库访问，任务条目读取属于合法业务任务数据。
- 该会签是静态接口/生命周期结论，不是真实 Redis/Cluster 或多实例验收。

## 10. 验证状态

| 项目 | 本次状态 | 施工后证据要求 |
| --- | --- | --- |
| 单测、编译/package、格式化与门禁 | **NOT_RUN** | 按 brief 逐单方法测试并执行 IDEA Maven 离线 package（不 clean）、IDEA Reformat、逐 hunk 和 standards 门禁。 |
| 冻结三态/深拷贝/schema 对账/TOCTOU | **NOT_RUN** | 单测覆盖首次、同 fingerprint、不同 snapshot、跨 revision 同内容、read 坏 JSON、renew 缺失、任务条目变化及固定顺序。 |
| 真实 Redis | **NOT_RUN** | 读取实际 Input key/value/PTTL，核对首次/复用/冲突、renew 和终态删除。 |
| 真实 Redis Cluster/多实例 | **NOT_RUN** | 核对单键路由、无永久键、随机实例 freeze/read/renew/delete，以及并发 selectDefs/launch。 |
| 真实 HTTP/AI 确认启动 | **NOT_RUN** | 人工与宿主卡合法创建仍 201/真实 Job；非法/冲突不留下作业，Runner 不执行旧任务条目快照。 |

本报告仅作施工前静态放行，不是施工完成、测试通过或真实环境通过证据。
