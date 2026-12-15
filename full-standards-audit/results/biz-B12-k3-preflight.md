# 后端业务 B12 — K3.1 Pro 施工前独立复核

- 复核性质：**只读静态 preflight**。已读主仓 `AGENTS.md`、`docs/delivery/development-standards.md`、B12 brief、5 个生产文件及税单元/文件存储直接调用链。
- 基线：主仓 HEAD `cc346bbf`。
- Brief 实际路径为 `.superpowers/sdd/full-standards-audit/briefs/backend-business/B12-export-taxunit-file-storage.md`。
- 本轮未修改生产源码、测试或配置，未运行测试、编译、构建、服务或 HTTP 请求，未派子 agent；仅写入本报告。
- 总结论：**可按本报告白名单窄改施工。现有 500 行税单元目录、路径拒绝、半截文件清理、事务后清理、流式摘要和扩展名白名单主体正确，不应重写。确定需要行为修改的是多实例 guard 的路径脱敏；`baseDir` 重复创建和 `read` 全量内存只允许在守住调用与部署契约时优化，不是本批无条件改造项。大小上限仍归 B22，本批不擅定数值或新增限制。**

## 1. 已核对范围与直接调用链

Brief 指定的 5 个生产文件已完整阅读：

1. `backend/src/main/java/com/example/configmgr/export/filter/TaxUnitCatalog.java`
2. `backend/src/main/java/com/example/configmgr/export/filter/TaxUnitOption.java`
3. `backend/src/main/java/com/example/configmgr/file/FileStorageMultiInstanceGuard.java`
4. `backend/src/main/java/com/example/configmgr/file/FileStorageService.java`
5. `backend/src/main/java/com/example/configmgr/file/StoredFile.java`

同时核对了 `seed/htax-tax-units.csv` 的首尾及总行数：文件为 **1 行表头 + 500 行数据，共 501 行**，首末编码为 `0001`/`0500`。

### 1.1 税单元链

- `ExportFilterOptionService.java:35-40`：`taxUnits()` 原样返回目录；`assertTaxUnitsAllowed` 委托 `assertEnabledCodes`。
- `JobController.java:88-90`：选项 HTTP 入口直接返回 `List<TaxUnitOption>`，record 的七个 `@JsonProperty` 和列表顺序属于对外契约。
- `ExportFilterConditionValidator.java:240-262`：严格启动时，多选原始空列表或清洗后空列表先返回 `null`，不会进入目录断言；非空税单元编码逐项目录校验，再去重。
- `CreateTaskReferenceResolver.java:550-569`：创建引用解析反复读取同一不可变目录做精确/候选匹配，目录内容与顺序不能变化。
- 直接生产链没有向 `assertEnabledCodes` 传 `null` 的路径；当前 `null` 集合 NPE 是公共方法边界问题，不是已复现的线上筛选故障。

### 1.2 文件链

- **B22 上传/保存/下载**：`FileController.java:75-190,221-342,366-377` 使用 `store`、`allocate/write`、`read` 和两个事务清理口；单文件下载与单编码选择下载返回原 xlsx 字节，多文件下载还使用内存 ZIP。
- **B16/B18 作业**：`ExportJobRunner.java:215-327` 先分配新键、登记回滚清理、写完再换数据库引用，提交后删旧件；`ImportJobRunner.java:127-153` 和 `PrecheckJobRunner.java:142-180` 都要求 `read` 返回 `byte[]` 给 `ExcelReader`。
- **B23 指纹**：`PrecheckJobRunner.java:327-335` 与 `JobService.java:420-465` 消费同一次流式读取得到的 `sha256 + size`，据此拒绝过期预检。
- **任务删除**：`TaskService.java:850-897` 在提交后逐个物理删除，并自行兜住单个运行时异常以继续剩余文件。
- **配置/探针**：`AppProperties.java:196-213` 提供 `./data/files` 和 `multiInstance=false` 默认值；`StorageReadinessProbe.java:51-74` 独立创建并检查本机目录可写性，不证明多个实例挂载的是同一份存储。

## 2. TaxUnitCatalog：保留固定目录，空集成功，null 不得静默等同空集

### 2.1 已正确且应保持的部分

- `load()` 先校验精确表头；数据少于或多于 500 行均失败，逐行 exact 校验七列、序号、英文名称、中文别名、地区轮换、启用标记和日期，随后检查编码/名称/别名唯一性。
- `List.copyOf(units)` 使 `enabledUnits()` 不可变；`Collectors.toUnmodifiableSet()` 使内部编码集不可变。不得改成可变缓存、延迟加载或每次重新读 CSV。
- `TaxUnitOption` 是受控 CSV 的不可变 record，JSON 字段名、组件顺序和内容全部不变；本批无需给它增加业务校验或改变空字符串语义。
- 空集合执行 `assertEnabledCodes` 当前就是无操作成功，应保持。未知、禁用或 `null` 元素因不在 `enabledCodes` 中而抛 `IllegalArgumentException`，不得过滤后部分放行。

### 2.2 null 集合的窄处理

不要把 `null` 通过 `CollectionUtils.emptyIfNull` 静默当成“用户明确清空”。项目需要区分未初始化与显式空集，二者不能在本目录层合并。

当前直接调用方始终传非 null 列表，因此**可以不改此方法的控制流**。若施工者要补齐公共边界，只允许增加 Spring `@NonNull` 和 `Objects.requireNonNull(selected, "selected")`，保持原有 NPE 失败类型和 fail-fast 方向；空集合仍成功。不得改成 null 全选、null 空选或 null 静默成功。

500 行加载、坏行、重复和不可变性以定向测试补强为主，不为测试另建目录协议、资源注入接口或可配置行数。

## 3. FileStorageService：安全机制保留，禁止以优化名义换契约

### 3.1 路径穿越与越界

现有拒绝链完整，应保持：

1. `resolve` 拒绝空白 key、非法 `Path`、绝对路径和任意 `..` 段；
2. `base.resolve(raw).normalize()` 后必须仍 `startsWith(base)`；
3. `write` 通过 `requireUnderBase` 拒绝基目录外路径；
4. `allocate/store` 只接受扩展名，key 由服务生成，外部不能指定目标路径。

正常的嵌套相对 key 当前可解析到基目录内，不要为了拒绝穿越改成“只允许平铺 key”而缩小 `resolve` 契约。数据库仍只保存相对 key；`StoredFile.path/pathString` 只供本实例写盘，不得落库或改为对外暴露绝对路径。

路径规范化不解决基目录内符号链接、挂载点替换和检查/使用竞态；当前信任边界是受管目录和数据库内相对 key。不得在本批自行加 `toRealPath`、分布式锁或新文件协议，详见第 7 节登记项。

### 3.2 半截文件与事务后清理

- `store` 在 `IOException | RuntimeException` 后调用 `deleteQuietly`，再原样抛出业务异常；清理失败另有 WARN。这一顺序、异常保序和无静默成功必须保留。
- `deleteAfterCommit` 只用于失去引用的新旧替换：事务提交后删旧件；无活动同步时维持立即删除。
- `deleteAfterRollback` 只登记本次新件：提交成功保留，回滚或未知非提交状态删除；无活动同步时维持不删。
- `deleteInCallback` 兜住运行时异常，避免阻断后续 Spring 同步器；删除失败只留 WARN、不重试的现行口径不变。
- 不新增重试、后台孤儿扫描、本地队列或跨实例调度。`delete` 对非法 key 的 IAE 是否改为仅 WARN，只能按 brief 在该方法内窄改，正常文件删除和回调不阻断语义不得变化；它不是本批必须修改项。

### 3.3 digest 必须继续流式

`digest` 已使用 `DigestInputStream` + 8KB 缓冲，一次顺序读取同时产出真实字节数和小写 SHA-256，且 try-with-resources 正确关闭流。不得改成 `read(key)`、`Files.readAllBytes` 或两次分别计算大小/摘要。

`FileDigest` 的 record 形状、`sha256` 和 `size` 含义不变；PrecheckJobRunner 记录值与 JobService 导入前重算值必须仍可直接比较。

### 3.4 扩展名白名单不变

`SAFE_EXTENSION = \\.[A-Za-z0-9]{1,10}`、空扩展名允许、自动补点和 `Locale.ROOT` 小写化均保持。不得加入 MIME 猜测、任意客户端路径、双扩展名特判或新的扩展名集合。

`FILE_TYPE_UNSUPPORTED` 错误码及英文技术消息本批保持不变。Brief 明确要求修改 `safeExtension` 消息/码映射需用户确认，本次 preflight 不构成该授权；不得为迎合旧测试把技术日志/异常恢复成中文。

## 4. 多实例 guard：只脱敏路径，全部判据与失败方向不变

用户已明确要求 guard 路径脱敏，允许只修改 `validateAbsolute` 的消息和无效路径日志接线：

- 空白路径：继续 fail-fast；现消息本就不含值，可保持。
- 未解析 `${...}`：删除 `current = <value>`，保留属性名、环境变量名和触发原因。
- `InvalidPathException`：顶层异常不得拼入原值；现有 WARN 的 Throwable 以及抛出异常的 cause 也会在堆栈消息中带出原始路径，不能只做字符串替换。**不得记录或挂接原始 `InvalidPathException`**；可转换为不含原值、无原始 cause 的安全 `IllegalStateException`，由启动失败本身保留可观测性。
- 相对路径：删除 `current = <value>`，继续明确要求绝对路径并解释多实例工作目录风险。
- 日志和异常中只允许 `app.file.storage-path`、`APP_FILE_STORAGE_PATH`、安全 profile 名及数据源前缀等白名单标量；不得输出完整存储路径或完整 JDBC URL。

以下判据一项也不能改变：

- 显式 `app.file.multi-instance=true`；
- `cluster`、`multi-instance`、`h2tcp`、`postgresql` profile；
- trim 并小写后以 `jdbc:h2:tcp:`、`jdbc:h2:ssl:`、`jdbc:postgresql:` 开头的数据源 URL；
- 空值、`${}` 未解析、`Path.of` 非法、非绝对路径均失败；绝对路径通过；
- 默认单实例的 `jdbc:h2:file:` / `jdbc:h2:mem:` 与相对 `./data/files` 继续放行；
- `multiInstanceReasons` 的触发原因、启动期 fail-fast 和 `Environment == null` 的现有测试边界不变。

测试应断言触发原因和“不包含所配置路径”，不要绑定整句文案；同时检查 cause/日志，防止顶层消息脱敏但堆栈仍泄露。

## 5. `baseDir` 与 `read`：有条件优化，不作为无条件施工项

### 5.1 `baseDir` 重复创建

当前每次调用都执行“读取配置 → 转绝对规范路径 → `createDirectories`”。这不仅建目录，也使目录后来被删除时下一次调用能够恢复；`StorageReadinessProbe` 的注释也以该行为为依据。

**建议本批保持现状，仅登记重复系统调用的性能观察。**若施工者坚持优化：

- 不得简单缓存一次“已创建”后永久跳过；目录被删、挂载替换或故障恢复时必须仍有明确且一致的行为。
- 不得改变相对路径单实例语义、绝对规范化、非法路径失败、基目录前缀比较和当前配置来源。
- 不得把启动时一次性创建迁移成新的部署前置，也不得让首次失败后缓存伪成功。
- 只缓存解析后的 `Path` 而仍每次 `createDirectories`，收益有限且可能改变可变 `AppProperties` 的测试语义，不应为形式优化制造 diff。
- 任何真实 NFS/共享卷可用性、阻塞和恢复结论都不能由本地临时目录单测外推。

### 5.2 `read` 全量内存

`read(String): byte[]` 当前被 ImportJobRunner、PrecheckJobRunner、三个下载入口及 ZIP 构建直接依赖。仅把存储层内部改成流，最终仍构造同一 `byte[]`，不会消除调用链的全量内存；直接改返回类型则破坏 B16/B18/B22。

**本批五文件白名单内保持 `read` 签名和正常字节语义。**若后续协调改造：

- 可新增有界、明确关闭责任的流式读取接口，再与 B16/B18/B22 一起迁移 Excel 和 HTTP/ZIP 消费方；不得让调用方拿到未关闭或无所有权的流。
- 单文件和单编码选择下载继续返回完全相同的 xlsx 字节、状态、Content-Type 与 UTF-8 Content-Disposition；多文件 ZIP 条目内容和文件名不变。
- 导入/预检继续解析同一文件字节，摘要仍流式且一致；失败不得被包装为空文件或成功下载。
- 不允许在本批顺手修改 FileController、ExcelReader、Import/PrecheckJobRunner 来扩张范围。

## 6. 施工白名单

| 文件 | 允许动作 | 明确禁止/保持不变 |
| --- | --- | --- |
| `TaxUnitCatalog.java` | 以补测为主；可选 null 集合显式 NPE 与 Spring Nullness。 | 500 行 exact 内容、空集成功、未知值失败、列表/集合不可变、加载时机不变；null 不得静默变空集。 |
| `TaxUnitOption.java` | 无需生产修改。 | record、七个 JSON 字段、顺序和受控值不变。 |
| `FileStorageMultiInstanceGuard.java` | `validateAbsolute` 全链路路径脱敏，清理会泄露原值的 WARN/cause；补判据与脱敏测试。 | 开关/profile/URL/空值/占位符/绝对路径判据和单实例默认行为全部不变。 |
| `FileStorageService.java` | 保留并补测路径、安全清理、事务、摘要、扩展名；`baseDir/read` 仅按第 5 节有条件处理。 | 不改相对 key 数据协议、正常下载字节、事务时序、流式 digest、扩展名和错误码；不新增大小上限。 |
| `StoredFile.java` | 无需生产修改，可补 key/path 校验测试。 | compact constructor 的非空 key/path 校验、相对 key + 本机 path 分工和 `pathString()` 不变。 |

直接调用方、`AppProperties`、`application*.yml`、CSV 和 `StorageReadinessProbe` 均不在本批生产修改白名单。不得新增依赖；现有 Commons Codec `Hex`、JDK `MessageDigest/DigestInputStream` 与 `java.nio.file` 已足够。

## 7. 部署敏感项：保持现状，仅登记

以下项目**不属于本批可自行决定的改造**，施工时保持现状并登记，不能借“安全/性能”名义引入新部署前提：

1. **实际共享卷选择与挂载**：绝对路径只证明路径形状，不证明 A/B 指向同一存储；NFS/SMB/本地盘、挂载点、权限、属主、只读、磁盘满和故障恢复继续由部署方确认。
2. **默认配置**：`app.file.storage-path=./data/files`、`multi-instance=false`、多实例绝对路径闸门及现有 `application-cluster.yml` 说明不变。
3. **readiness 语义**：探针只检查本实例目录可写，无自带 I/O 超时；不把它改成“共享存储已验证”，也不在本批调整其超时或线程策略。
4. **文件系统语义**：符号链接/硬链接、挂载点替换、NFS 缓存与可见性、检查/使用竞态、跨实例写读一致性不由本地单测解决；不自行增加 `toRealPath`、原子 rename、文件锁或分布式锁协议。
5. **删除与孤儿文件**：回调失败仅 WARN、无自动重试、无孤儿扫描器的现行策略不变；挂载故障可能留下孤儿，需后续独立容量/清理设计，不能在本批新增后台任务。
6. **其他路径输出面**：`FileStorageService` 的 `baseDir` 异常、store DEBUG 和 partial-cleanup WARN 仍可能含本机路径。本批 guard 脱敏不等于全仓路径泄露清零；这些点只登记，若扩大脱敏范围需另审，不得宣称已全部消除。
7. **上传与 ZIP 限额**：现有 `application.yml` 的 multipart `max-file-size: 5MB`、`max-request-size: 6MB` 不动；ZIP 条目/展开大小及 `store` 是否另设上限归 B22。不得在本批臆定字节阈值、改变正常上传或把 digest 的大小统计误当限额。
8. **数据库引用协议**：`task_files.storage_path` 继续只存 UUID 相对 key，不存本机绝对路径；不得引入旧绝对路径双读或迁移兼容。

## 8. 施工后定向证据要求

本次只读复核不执行以下项目，施工后应按项目逐单方法要求提供真实结果：

- 税单元：501 物理行/500 数据行、坏表头、坏行、少/多行、重复，空集成功，null 集合按选定显式契约失败，未知/null 元素失败，返回列表不可修改，选项 JSON 和顺序不变。
- 路径：空白、绝对、非法、各级 `..`、规范化越界和基目录外 write 全拒绝；合法平铺/嵌套 key 与正常写读不变。
- 清理：流读取中途失败无半截文件；提交删旧件、回滚删新件、提交保留新件、回滚保留旧件、无事务分支及回调异常不阻断后续同步器。
- 摘要：空文件、已知小文件及 8192 字节边界两侧的 SHA-256/size 正确；不得通过全量 byte[] 实现。
- 扩展名：正常大小写归一、无扩展名、路径片段、非 ASCII、超长及非法字符；错误码不变。
- guard：每个显式开关/profile/URL 信号、默认 file/mem 放行、空/占位/非法/相对失败、绝对通过；异常、cause 和日志均不含配置路径。
- 正常回归：单文件下载、单编码选择下载、多文件 ZIP、导入、预检和导出覆盖写的字节/引用/清理结果不变。
- 若改 `baseDir`：补目录删除后的下一次调用、首次创建失败和默认相对路径用例；若改 `read`：必须由直接消费者的真实接口/作业证据覆盖，而非只测新增存储方法。
- 完成后执行 brief 要求的 IDEA Maven 离线 package（不 clean）、IDEA Reformat、逐 hunk 审查和 standards 门禁；本报告不代替这些证据。

## 9. 本次验证状态

| 项目 | 本次状态 |
| --- | --- |
| 规范、brief、5 个生产文件与直接调用链阅读 | 已完成，仅静态审查 |
| 单元/集成测试、编译、package、格式化、提交门禁 | **NOT_RUN** |
| 实际上传、下载、ZIP、导入、预检、导出及事务提交/回滚 | **NOT_RUN** |
| 大文件/超出缓冲区的真实运行内存与性能测量 | **NOT_RUN** |
| 真实共享卷、NFS/SMB、挂载权限/故障恢复 | **NOT_RUN** |
| 真实多服务实例随机路由、A 写 B 读、并发覆盖/删除 | **NOT_RUN** |

本报告仅是施工前静态白名单，不是施工完成、测试通过、正常下载通过或真实共享存储/多实例通过证据。
