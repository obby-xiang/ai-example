# B11 K3.1 Pro 独立终审

## 返修后最终结论

**APPROVED（静态生产代码、测试断言与施工证据边界）。**

- 原 schema 测试缺口已闭合：`ExportFilterSchemaService` 的类加载入口仍以 `FILTER_DEFINITIONS + CONFIGURATION_FILTER_KEYS` 调用对账核心，包可见纯函数只替换固定表引用为参数，未知引用→重复引用→孤儿检查顺序及三处异常文案不变，没有修改固定 schema 内容、顺序或公开 API。
- `ExportFilterSchemaServiceTest#filterTableValidationRejectsMissingDuplicateAndOrphanReferences`（`:106-137`）以 synthetic Map 覆盖合法表通过、未知 key、重复引用和孤儿 definition，并断言异常类型及关键文案；不是只测合法路径。
- 原 Static null 测试缺口已闭合：`ExportFilterOptionServiceTest#staticProviderRejectsNullValuesAndNullElements`（`:92-104`）分别断言 null 列表、含 null 元素列表均 NPE，并验证合法值顺序和 value=label。生产 `List.copyOf` 不可变性静态未变；未另加不可变断言不构成阻断。
- 施工报告记录上述两个新方法及 `declaresOnlySupportedAndCommonFilters` 正常 schema 回归均为独立 Maven 单方法 rc=0；K3 本次未重跑。原两项失败行为在返修前已经存在，本轮是补测试，不伪称制造了行为 RED。
- 全 diff 一致性：当前为 **7 个生产文件 + 3 个测试文件，31 hunks / +204 / −16**。worktree `git diff` 与 `diff/biz-B11.diff` SHA-256 均为 `7a0e28c1c041a6fc02e2f36c0b9ae0290278ba1c0929da1a58f85bd5ce4b5ed5`。相对首次终审，仅 SchemaService 对账 hunk 的等价纯函数提取、SchemaServiceTest 扩展及新增 OptionServiceTest 两 hunk 发生变化；其余 6 个生产文件和 StaticProvider 生产 hunk 未变。
- 既有 `NON_NULL` 测试冲突继续保留且不计为通过。真实 Redis/Cluster、多实例、HTTP、数据库行锁/事务隔离仍为 **NOT_RUN**；本批准不外推为这些真实环境通过。

---

## 首次终审记录（历史；两个测试缺口已由上述返修闭合）

- 审查对象：`.worktrees/std-biz-b11` 当前未提交 diff，范围为 **7 个生产文件 + 2 个测试文件**。
- 审查依据：主仓 `AGENTS.md`、开发规范、B11 brief、根目录 `full-standards-audit/results/biz-B11-k3-preflight.md`、worktree 的 `results/biz-B11-impl.md`、`results/biz-B11-deepseek-review.md` 和 `diff/biz-B11.diff`。
- 审查方式：只读逐 hunk、完整源码和调用链静态核对；未修改源码，未运行测试/构建/服务，未派子 agent。本报告是唯一写入。
- diff 一致性：源码状态仅上述 9 个文件为 `M`；另有未跟踪的 worktree `diff/`、`results/` 证据目录。统计为 **29 hunks / +150 / −16**。worktree `git diff` 与 `diff/biz-B11.diff` SHA-256 均为 `9889f7773430574daf268de932f1751890dc759330c633a421552c909d07ff99`。

## 最终结论

**CHANGES_REQUIRED。**

29 个 hunk 的生产实现未发现新的行为阻断：QueryMapper 空值与 scopeKeys 所有权、固定 schema 对账和顺序、Spring Nullness、ExportJobInput 深拷贝、InputStore 冻结三态/key/TTL、Launch 任务行锁与事务、StaticProvider null 失败关闭均符合 preflight。

但 DeepSeek 将两个直接测试缺口降为非阻断观察，本终审不采纳：

1. **schema 固定表失败路径没有测试**，而 brief §10 明确要求“schema 表缺失 key”逐单测试；当前正常 schema 测试只证明现有表一致，无法证明未知引用、重复引用和孤儿定义会失败关闭。
2. **StaticExportFilterOptionProvider 的 null 列表/null 元素没有直接测试**；这是本批新增显式契约，preflight 要求定向补强。静态阅读可确认当前代码会 NPE，但不能替代非法路径的行为回归证据。

因此仅需最小测试返修及为 schema 可测试性所做的无行为变化重构，不需要改写 QueryMapper、InputStore、Launch 事务或其他生产逻辑。补齐并逐单执行后再复审。

## 1. 必须补齐的最小测试

### 1.1 schema 固定表对账失败路径

当前 `ExportFilterSchemaService.validateFilterTables()` 是无参私有静态方法，直接读取两个私有不可变固定 Map；现有 `declaresOnlySupportedAndCommonFilters` 只会经过合法表，不能构造失败输入。

最小返修建议：

- 将对账核心提取为**接收 definitions/configurationKeys 参数的包可见静态纯函数**，现有类加载静态入口仍以固定表调用它；三处异常文案和检查顺序不变。不要反射篡改固定 Map、不要为测试引入第二套 schema 或改变公开 API。
- 在 `ExportFilterSchemaServiceTest` 新增一个方法，例如 `filterTableValidationRejectsMissingDuplicateAndOrphanReferences`，用小型 synthetic Map 分别断言：
  - 配置引用未知 filterKey 时抛 `IllegalStateException` 并包含该 key；
  - 同一 filterKey 被重复引用时失败；
  - definitions 中存在未被引用的孤儿 key 时失败。
- 同一新增方法可覆盖三种分支，执行时仍是一条 `-Dtest=ExportFilterSchemaServiceTest#方法名`；随后逐单重跑 `declaresOnlySupportedAndCommonFilters`，证明合法固定表和顺序不变。

这项返修是为满足明确验收要求并保护启动期失败契约，不是要求真实 Spring 启动测试。

### 1.2 StaticProvider null 列表与元素

- 在既有 `ExportFilterOptionServiceTest` 增加一个聚焦方法即可，无需新测试框架或新生产代码。
- 使用 `assertThatThrownBy` 分别覆盖 `new StaticExportFilterOptionProvider(null)` 和含 null 元素的可空列表（例如 `Arrays.asList("A", null)`），均断言 NPE；可同时保留一个合法值顺序/不可变副本断言，但不得用合法路径替代两个负例。
- 该新增方法单独执行，并逐单重跑相关正常静态选项回归。

不要把这两项继续写成“非阻断观察 + NOT_RUN”后批准；它们正是本批新增失败行为的最小直接证据。

## 2. 逐 hunk 核对（29/29）

| # | 文件 / hunk | 静态判定 |
| ---: | --- | --- |
| 1 | ExportFilterQueryMapper `-8,6 +8,7` | 通过；Objects import 用于 definition 和字段 null 防御。 |
| 2 | ExportFilterQueryMapper `-20,6 +21,9` | 通过；公共字段在 rowFields null 时返回 null，普通字段仍原样返回。 |
| 3 | ExportFilterQueryMapper `-27,10 +31,15` | 通过；需要映射时 definition 显式非空，definition/source null 元素按 preflight 处理，不误放公共字段。 |
| 4 | ExportFilterQueryMapper `-42,7 +51,7` | 通过；scopeKeys 用 ArrayList 防御复制，保留 null/空集区别及可变 Bean 契约。 |
| 5 | ExportFilterSchemaResponse `-2,9 +2,10` | 通过；Lombok NonNull 改 Spring，并新增 Objects。 |
| 6 | ExportFilterSchemaResponse `-12,6 +13,9` | 通过；外层 schema/currentValues/fingerprint 显式检查后 List.copyOf，JSON 和不可变性不变。 |
| 7 | ExportFilterSchemaResponse `-22,6 +26,9` | 通过；内层 defCode/defName/fields 显式检查，level 仍可空。 |
| 8 | ExportFilterSchemaService `-3,15 +3,18` | 通过；Spring NonNull 和集合/Objects import 均被使用。 |
| 9 | ExportFilterSchemaService `-52,10 +55,34` | 生产逻辑通过；启动期未知/重复/孤儿对账完整，但对应失败分支缺本报告要求的直接测试。 |
| 10 | ExportFilterSchemaService `-63,24 +90,34` | 通过；参数非空、SlotField 空防御和 declared null 失败关闭；固定输出顺序未改。 |
| 11 | ExportFilterSchemaService `-93,11 +130,13` | 通过；displayNameFor/levelFor 保留原返回值与显式 NPE。 |
| 12 | ExportJobInput `-2,7 +2,7` | 通过；仅切换为 Spring NonNull。 |
| 13 | ExportJobInput `-10,6 +10,7` | 通过；Objects import 用于显式检查。 |
| 14 | ExportJobInput `-17,6 +18,8` | 通过；items/fingerprint 先检查，再保留 List.copyOf。 |
| 15 | ExportJobInput `-24,6 +27,8` | 通过；Item 非空边界明确，既有嵌套深拷贝、null value 和数组转列表未改。 |
| 16 | ExportJobInputStore `-6,15 +6,16` | 通过；Spring NonNull 与 Objects 引入，无第二 mapper。 |
| 17 | ExportJobInputStore `-39,14 +40,16` | 通过；构造器/confirmed 显式检查，Lua、三态、fingerprint、revision、key、TTL 和异常包装未改。 |
| 18 | ExportLaunchService `-6,13 +6,16` | 通过；TaskService、Transactional、Spring NonNull 和 Objects 均用于本批契约。 |
| 19 | ExportLaunchService `-28,7 +31,11` | 通过；一参 launch 有事务并保留 submitted fail-fast，再委托双参入口。 |
| 20 | ExportLaunchService `-39,7 +46,10` | 通过；双参 launch 事务覆盖 validate 和 JobService 调用，回调非空且 freeze 仍在 job 回调内。 |
| 21 | ExportLaunchService `-49,6 +59,7` | 通过；读取任务条目前先锁同一任务行，数量/归属/重复校验和提交顺序自由度不变。 |
| 22 | StaticExportFilterOptionProvider `-1,18 +1,21` | 生产逻辑通过；values/value 显式 NPE、不过滤，顺序与 List.copyOf 不变，但缺直接 null 测试。 |
| 23 | ExportFilterSchemaServiceTest `-3,11 +3,16` | 通过；QueryMapper 测试所需类型与断言 import。 |
| 24 | ExportFilterSchemaServiceTest `-67,4 +72,30` | 通过；覆盖公共/普通 queryKey、scopeKeys 隔离和 null definition；不覆盖 schema 对账负例。 |
| 25 | ExportLaunchServiceTest `-23,6 +23,8` | 通过；AtomicBoolean 用于确定性锁顺序断言。 |
| 26 | ExportLaunchServiceTest `-71,6 +73,30` | 通过；在 taskItemRepository answer 中断言锁已持有，不依赖线程时序。 |
| 27 | ExportLaunchServiceTest `-178,6 +204,7` | 通过；fixture 持有同一个 TaskService mock。 |
| 28 | ExportLaunchServiceTest `-190,12 +217,11` | 通过；JobService 与 LaunchService 共用该 mock，避免锁验证落到不同实例。 |
| 29 | ExportLaunchServiceTest `-215,12 +241,12` | 通过；构造器注入适配，既有 launch 回归断言未降低。 |

结论不是生产 hunk 不合格，而是第 9、22 hunk 新增的失败契约没有完成本批必需的直接测试闭环。

## 3. 生产契约专项复核

### 3.1 QueryMapper 与固定 schema

- `taxCalcCommunityCode → taxUnitCode` 只在 rowFields 声明目标字段时成立；rowFields null 时返回 null，由既有调用方跳过公共条件。普通 fieldCode、operator/value 不变。
- source/fields null 的早退保持；需要映射时 null definition 明确失败，不会返回未映射条件造成静默全量。mapped scopeKeys 与 source 不再共享列表，后续 source 修改不会污染执行条件。
- 固定表对账同时检查未知引用、重复引用和孤儿 definition；没有 catch 后跳过或降级为空 schema。`schemaFor` 的 declared null 防御与启动对账方向一致。
- 040/050/090 配置字段仍由 `CONFIGURATION_FILTER_KEYS` List 决定顺序，公共 `taxCalcCommunityCode` 最后追加；Map.ofEntries 遍历顺序没有参与协议。catalog 每次现读，无永久缓存或通用筛选扩展。

### 3.2 Nullness、record 深拷贝与 InputStore

- 本批触及的 Lombok NonNull 均替换为 Spring NonNull，且原 Lombok 会生成运行时检查的边界都有显式 `Objects.requireNonNull`，不是只换 import。
- `ExportFilterSchemaResponse` 和 `ExportJobInput` 的 record 组件、`@JsonProperty`、taskId/revision 字符串格式和集合不可变性不变。
- Item conditions 仍逐层复制 Map/List/对象数组和基本类型数组，保留 null value、数组转 List 和不可变视图；没有改用会拒绝 null 的 `Map.copyOf/List.copyOf` 重写嵌套值。
- InputStore 的 `EXISTS + SET PX` 仍在单个 Lua 内原子执行；首次写入、同 fingerprint 复用、不同 snapshot/不可读冲突三态未改。null/非 1 脚本结果不会冒充首次成功。
- fingerprint 仍使用唯一 mapper 的排序 writer + SHA-256，revision 不进入指纹；同内容跨 revision 复用首次快照的既有语义保留。
- key 仍为 `job:export:input:{tenant:user:job:<jobId>}`，TTL 仍来自 runner-active 策略；未改 RunKeyScope/AI 24h，也未新增永久键或 AI 会话数据库状态。

### 3.3 Launch 行锁与事务

- 两个公开 launch 重载均有 `@Transactional`；一参入口经代理开启事务后内部委托双参入口，双参入口被外部直接调用时也有自身代理事务。
- `validate` 先 `TaskService.lockForUpdate(taskId)` 再读 task items。`TaskService.selectDefs` 也在事务内先锁同一任务行，因此选择变更和启动校验使用同一协调点。
- `JobService.createAndStartExport` 及私有创建链有事务并再次锁任务行；默认传播会加入 Launch 事务，锁顺序仍为 task → job。freeze 留在真实 job 创建回调内，异常可回滚作业事务。
- RequestContextUtils.require、精确 jobId 回调、提交 items 数量/归属/去重及合法 201 路径未改；未新增提交顺序限制或第二套锁协议。
- 现有 mock 测试只证明调用顺序，不证明真实数据库锁/隔离，后者仍必须列为 NOT_RUN。

### 3.4 StaticProvider

- null values 在 `values.size()` 前明确失败，null 元素在 `Map.of` 前明确失败；异常方向与旧行为一致，但消息边界更清楚。
- 合法 value 仍生成 value=label 的不可变 Map，声明顺序和 `List.copyOf` 不变；不过滤 null、不替换空串、不返回部分选项。所缺的是直接回归测试，不是生产判空本身。

## 4. 已报告的 7 个逐单测试

下表确认方法存在、断言与施工报告一致；**PASS 均来自施工报告，K3 未重跑，独立动态结果为 NOT_RUN。**

| # | 方法 | 类型 / 覆盖 | 报告结果 / K3 |
| ---: | --- | --- | --- |
| 1 | `ExportFilterSchemaServiceTest#queryMapperHandlesNullRowFieldsAndCopiesScopeKeys` | 新 RED→GREEN；queryKey、映射、scopeKeys 隔离 | PASS / NOT_RUN |
| 2 | `ExportLaunchServiceTest#locksTaskRowBeforeReadingTaskSelection` | 新 RED→GREEN；先锁后读 | PASS / NOT_RUN |
| 3 | `ExportFilterSchemaServiceTest#declaresOnlySupportedAndCommonFilters` | 固定 schema 内容和顺序 | PASS / NOT_RUN |
| 4 | `ExportLaunchServiceTest#freezesAndStartsExactlyOneJobWithCurrentValues` | 正常 freeze/单作业/在途拒绝 | PASS / NOT_RUN |
| 5 | `ExportLaunchServiceTest#rejectsInvalidConfigurationFieldAndOptionWithoutCreatingAJob` | 非法条件不建作业 | PASS / NOT_RUN |
| 6 | `ExportJobInputStoreTest#freezesCompleteInputAndRenewsWithJobHeartbeat` | 完整冻结与 renew | PASS / NOT_RUN |
| 7 | `ExportJobInputStoreTest#freezeIsIdempotentAndRejectsDifferentSnapshot` | 同 fingerprint 复用/不同快照拒绝 | PASS / NOT_RUN |

这些测试不能覆盖本报告第 1 节的 schema 对账失败和 Static null 两个负例，因此不能据“2 新增 + 5 回归全 PASS”推定全部新增失败路径均有测试。

## 5. 既有 NON_NULL 冲突与验证边界

- `ExportJobInputStoreTest#deepFreezesNestedConditionsWithoutChangingReadSemantics` 的既有冲突保持：测试期望 JSON 保留 `optional=null`，而唯一 mapper 的 NON_NULL 会省略 null map value。本批未改 mapper、深拷贝或该测试，未将其计为通过，也未为消红引入兼容分支。
- 施工报告称最终 `test-compile` 和 `git diff --check` 均为 rc=0；K3 未重跑。package、全量/整类/批量测试未执行。
- 真实 Redis EVAL/GET/SET、PTTL、坏 JSON、renew 缺失和终态 delete：**NOT_RUN**。
- 真实 Redis Cluster、多实例随机路由、真实任务行锁/事务隔离和并发 selectDefs/launch：**NOT_RUN**。
- 真实 HTTP 201、AI 确认启动、Job/Runner 冻结快照链路、真实服务启动日志：**NOT_RUN**。
- 返修后需更新 diff/施工证据，逐单执行上述两个新增测试及相关正常回归，再进行 K3 短复核；不得将新增负例继续留作 NOT_RUN 后宣称全部验收完成。
