# 后端业务 B12 — K3.1 Pro 独立终审

## 返修后最终裁决

**APPROVED（静态生产代码、测试断言与施工证据边界）。原 CSV 负向测试阻断及后续 code/name/alias 短路覆盖问题均已闭合，无剩余代码返修项。**

- 原唯一阻断已由 `TaxUnitCatalogTest` 的 4 个负向方法闭合：`loadRejectsInvalidHeaderAndWrongRowCounts` 分别覆盖坏表头、499/501 行；`loadRejectsMalformedRows` 覆盖六列坏行及七列但内容/序号不符；`loadRejectsCsvContainingDuplicateCodes` 证明重复编码 CSV 会被逐行 exact 校验拒绝；`validateUniqueRejectsDuplicateCodeNameOrAlias` 直接锁定唯一性守卫。
- `validateUniqueRejectsDuplicateCodeNameOrAlias` 的三组输入现已互不短路：重复 code 时 name/alias 不同；重复 name 时 code/alias 不同；重复 alias 时 code/name 不同。因此第二、三组分别穿过 `codes.add`、`names.add` 后再由目标集合拒绝，删除 name 或 alias 守卫会使对应用例失去原有失败依据。
- `catalogFromCsv` 使用项目已有 Mockito 构造器替身，仅在 try-with-resources 作用域内向现有无参构造器提供内存 CSV；没有写测试资源目录、覆盖真实 seed、新增生产资源注入接口或可配置行数。`ReflectionTestUtils` 只直接驱动既有私有唯一性方法，未放宽生产 exact 校验。
- 最终全 diff 为 **6 files / 19 hunks / +217 / −21**。相对首次 K3 终审，仅 `TaxUnitCatalogTest` 增加 98 行净测试内容；两个生产文件 hunk/blob、其他三个测试文件 hunk 均未再变化，`seed/htax-tax-units.csv` 不在 diff 中。worktree 状态仍只有这 6 个预期文件，无暂存 diff，`git diff --check` 退出 0。
- worktree `git diff` 与交付 `biz-B12.diff` 的 SHA-256 均为 `267658594f81d881a568f473cf1907555670e2987b128eca82e55fdd6baa963b`，逐字节一致；stat 为 TaxUnitCatalogTest `+117/−0`，总计 `+217/−21`。
- 施工报告记录 4 个负向方法与 `loadsExactFiveHundredSyntheticEnabledUnits` 均分别逐单 PASS、EXIT=0；第 3 轮修改唯一性测试后又分别独立重跑该方法和 exact500，均为 PASS。上述动态结果属于施工证据，本 K3 未重跑，独立动态状态仍为 NOT_RUN。
- 原已接受的 guard 消息/cause/日志脱敏、多实例判据、TaxUnit null/空集语义以及 FileStorageService 存储契约保持。其他 FileStorageService 路径输出面仍按 preflight §7.6 仅登记，不在本批扩大。
- 真实共享卷/NFS/SMB、多实例、大文件、真实上传下载及事务、package、IDEA Reformat、standards ledger/CLI 等仍为 **NOT_RUN** 或后续提交门禁；本 APPROVED 不外推为这些运行或交付门禁已经通过。

以下为首次终审全文及当时的 `CHANGES_REQUIRED` 历史；当前状态以本顶部裁决为准。

---

## 首次终审记录（历史；CSV 负向及三路唯一性覆盖现已闭合）

### 首次结论

**CHANGES_REQUIRED（仅 CSV 负向测试缺口；2 个生产文件及现有 4 个测试文件的 19 个 hunk 本身静态可接受）。**

- `FileStorageMultiInstanceGuard` 的未解析、非法、相对路径异常均已去除配置值；非法路径 WARN 不再携带原始 `InvalidPathException`，抛出异常也无原始 cause，符合 preflight 对消息/cause/日志三条泄露面的要求。所有多实例判据和单实例默认行为不变。
- `TaxUnitCatalog` 使用 Spring `@NonNull` + `Objects.requireNonNull`，null 集合显式 NPE、空集合成功、未知值失败；500 行 exact 加载、唯一性和不可变性均未改。
- `FileStorageService`、`StoredFile`、`TaxUnitOption` 无 diff，相对 key、路径穿越防护、半截文件/事务后清理、全量 `read`、流式 digest、扩展名白名单、大小上限归属 B22 等契约均保持。
- **但 brief §10 和 preflight §2.2/§8 明确要求的 CSV 坏行、重复等负向测试没有补充，施工报告也如实列为 `NOT_RUN`。DeepSeek 将其归为非阻断观察，本终审不采纳。**现有合法 500 行测试不能替代失败路径回归证据。
- 其他 `FileStorageService` 路径输出面已经在 preflight §7.6 明确列为“保持现状，仅登记”，本批不要求扩大脱敏范围，不能以此为由退回 guard 的窄改。

除上述测试缺口外，不要求重写生产逻辑。补齐测试、逐单执行并刷新证据后，只需对新增测试 hunk 做短复核。

## 1. 审查范围与 diff 一致性

已读取：

- 主仓 `AGENTS.md`、`docs/delivery/development-standards.md`；
- 主仓根 `full-standards-audit/results/biz-B12-k3-preflight.md`；
- 实际位于 `.superpowers/sdd/full-standards-audit/results/` 的 `biz-B12-impl.md` 和 `biz-B12-deepseek-review.md`；
- 实际位于 `.superpowers/sdd/full-standards-audit/diff/biz-B12.diff` 的交付 diff；
- worktree `.worktrees/std-biz-b12` 的 2 个生产文件和 4 个测试文件完整内容。

只读核对结果：

- worktree HEAD 为 `cc346bbf`，与 preflight/施工基线一致。
- `git status --short` 仅列出预期 6 个修改文件；无暂存 diff，无其他生产/测试文件混入。
- 统计为 **6 files / 19 hunks / +119 / −21**，其中 2 个生产文件、4 个测试文件。
- worktree `git diff | sha256sum` 与交付 `biz-B12.diff` 均为 `c7e03b03c83cabf02d658def748ed829b43c1efc2f7506e814e82497d6595b57`。
- 本 K3 未修改源码/测试，未运行测试、编译、构建、格式化或服务，未派子 agent；仅执行只读文件/Git 核对并写入本报告。

## 2. 必须返修：CSV 坏行、重复及行数失败路径缺测

### 2.1 为什么现有测试不够

`TaxUnitCatalogTest#loadsExactFiveHundredSyntheticEnabledUnits` 已证明合法资源的 500 行内容、三组值各自唯一以及返回列表不可修改，但其中的：

```java
assertThat(codes.add(...)).isTrue();
assertThat(names.add(...)).isTrue();
assertThat(aliases.add(...)).isTrue();
```

只是在确认**合法输入没有重复**，并没有向目录加载器提供重复 CSV，也没有证明坏表头、坏行、少行、多行会失败关闭。静态阅读虽可确认当前实现会拒绝这些输入，但不能替代 brief 明确要求的逐单行为证据。

这与 B11 首次终审的 schema 对账负例缺口性质相同：生产失败逻辑可以接受，明确验收所需的直接测试仍须补齐，不能长期写成 `NOT_RUN` 后批准全部完成。

### 2.2 最小返修范围

仅在既有 `TaxUnitCatalogTest` 增加聚焦负向测试，至少覆盖：

1. 非法表头或列数/字段内容错误的坏行，构造目录必须失败；
2. 含重复编码的 CSV，构造目录必须失败；
3. 为同步关闭 preflight §8 的明确清单，同一测试方法可一并覆盖坏表头、499/501 数据行；合法 500 行仍由原测试独立保证。

重复输入若先被逐行 exact 校验拒绝，也足以证明“重复目录不被接受”；不必为了命中 `validateUnique` 的特定消息而放宽 exact 校验或新增另一套解析逻辑。

建议使用**测试作用域的 ClassLoader/资源替换**向现有无参构造器提供临时 CSV，并在 `finally` 恢复原 context ClassLoader。不得：

- 为测试新增生产资源注入接口、可配置行数或第二套目录协议；
- 用测试资源全局覆盖合法 `seed/htax-tax-units.csv`，导致原 500 行正常用例失真；
- 修改 CSV 生产资源或放宽产品断言。

返修后按项目要求分别执行新增负向测试方法和 `loadsExactFiveHundredSyntheticEnabledUnits`，更新 impl/diff/stat；本 K3 未替施工者执行这些测试。

## 3. 逐 hunk 审查（19/19 静态接受）

下表“接受”仅表示代码和断言本身无需返修，不表示 K3 已运行测试；第 2 节的缺失场景不因现有 hunk 全部接受而消失。

| # | 文件 / hunk | 独立判定 |
| ---: | --- | --- |
| 1 | `TaxUnitCatalog` Spring `NonNull` import | 接受；使用项目唯一允许的 Nullness 注解。 |
| 2 | `TaxUnitCatalog` `Objects` import | 接受；仅用于显式 fail-fast。 |
| 3 | `TaxUnitCatalog#assertEnabledCodes` | 接受；null 显式 NPE，空集循环零次成功，未知/禁用/null 元素仍 IAE。 |
| 4 | `FileStorageMultiInstanceGuard#validateAbsolute` | 接受；三分支去值，非法路径 WARN 无 Throwable、ISE 无 cause，判据未动。 |
| 5 | `TaxUnitCatalogTest` `assertThatCode` import | 接受；服务空集正常断言。 |
| 6 | `TaxUnitCatalogTest` 空集/未知/null 两方法 | 接受；未把 null 当显式空集，但未覆盖 CSV 负向加载。 |
| 7 | `FileStorageKeyTest` 绝对路径消息断言 | 接受；旧中文改为既有英文 `absolute path`，绝对路径拒绝条件未放宽。 |
| 8 | `FileStorageKeyTest` write 越界消息断言 | 接受；旧中文改为 `storage directory`，越界拒绝条件未变。 |
| 9 | `FileStorageMultiInstanceGuardStartupTest` h2tcp profile 断言 | 接受；启动失败及绝对路径要求保持，仅对齐英文消息。 |
| 10 | 同文件 h2tcp datasource 断言 | 接受；数据源前缀和启动失败断言均保留。 |
| 11 | `FileStorageMultiInstanceGuardTest` 日志测试 imports | 接受；复用现有 Logback/SLF4J/LogThrottler，无新依赖。 |
| 12 | 同文件 appender 安装/拆除与 flush | 接受；每测独立捕获并在 AfterEach 拆除，避免跨方法残留。 |
| 13 | 同文件 h2tcp datasource 既有断言 | 接受；仅消息语言对齐，前缀判据保留。 |
| 14 | 同文件 PostgreSQL datasource 既有断言 | 接受；仅消息语言对齐，PG 前缀判据保留。 |
| 15 | 同文件 h2tcp profile 既有断言 | 接受；profile、属性名、环境变量和绝对路径要求保留。 |
| 16 | 同文件 PostgreSQL profile 既有断言 | 接受；profile 与绝对路径要求保留。 |
| 17 | 同文件显式开关既有断言 | 接受；`app.file.multi-instance=true` 仍无 profile 也触发。 |
| 18 | 同文件空/未解析既有断言 | 接受；unresolved 英文对齐，空白/占位符失败方向不变。 |
| 19 | 同文件相对/占位/非法路径三项脱敏测试 | 接受；覆盖消息无标记、无 cause，非法路径另覆盖 WARN 消息和无 Throwable。 |

## 4. 生产契约专项复核

### 4.1 Guard 脱敏、日志与多实例判据

- 空白分支原本就不回显值，保持。
- `${...}` 分支只保留属性名、trigger 和 `APP_FILE_STORAGE_PATH`，不再输出占位符原文或其 suffix。
- 非法路径分支的 WARN 只含 `property=app.file.storage-path` 和安全 trigger；不记录原始 Throwable。抛出的 `IllegalStateException` 不含 value 且无 cause，因此不会由 cause 堆栈重新泄露路径。
- 相对路径分支不再含 `current = ...`，仍解释不同实例 JVM 工作目录的风险并失败关闭。
- `multiInstanceReasons` 无 hunk：显式开关、四个 profile、H2 TCP/SSL/PG URL 前缀、trim/小写、file/mem 单实例放行和 `Environment == null` 边界全部保持。
- 对非法路径不记录原始 Throwable 是本批为避免路径泄露所作的明确安全处理，并有安全 WARN 和无 cause 启动异常维持可观测性；不得改回记录原始异常。

### 4.2 TaxUnit null、空集、500 行与不可变

- `@NonNull` 不替代运行时检查，`Objects.requireNonNull(selected, "selected")` 保留了原 NPE 类型并消除对 helpful NPE 文案的依赖。
- 空集合仍是成功；未知/禁用值及 null 元素不会被过滤或部分放行。
- 施工报告如实说明 null 测试在改动前已因 JDK helpful NPE 为绿色，没有伪造成 RED，这一点予以确认。
- `load/parse/validateUnique` 均无生产 hunk；`List.copyOf`、`toUnmodifiableSet`、TaxUnitOption record 和七个 JSON 字段不变。

### 4.3 文件存储契约未改

- `resolve/write` 的空白、绝对、`..`、规范化越界和基目录外写入拒绝不变；合法嵌套相对 key 未收紧。
- `store` 的失败后清理、`deleteAfterCommit/Rollback` 的提交/回滚时序、回调异常不阻断后续同步器均不变。
- `read(String): byte[]` 未改签名或全量语义；`digest` 仍是 `DigestInputStream` + 8192 缓冲一次顺序读。
- `safeExtension` 白名单、小写化和 `FILE_TYPE_UNSUPPORTED` 不变；未新增上传、ZIP 或存储大小阈值。
- `baseDir` 未做一次性创建缓存，默认相对路径、相对 key 落库和 `StoredFile.path` 本机使用边界不变。

## 5. 其他路径输出面：明确非本批阻断项

`FileStorageService.baseDir` 异常、`store` DEBUG 和 partial-cleanup WARN 仍可能输出本机路径。**preflight §7.6 已逐项写明“只登记，若扩大脱敏范围需另审”，本终审确认其属于明确保留项。**

因此：

- 本批 guard 脱敏可以接受，但不能宣称全仓路径输出已清零；
- 不要求施工者在本批顺带修改 FileStorageService 日志，否则反而超出白名单；
- 后续批次仍需独立审查这些路径输出面。

## 6. 证据与 NOT_RUN 边界

施工报告记录的 3 个 guard RED→GREEN、12 个逐单 GREEN 和最终 `test-compile` EXIT=0，与本批测试方法存在及断言形状一致；**这些 PASS 均是施工报告证据，本 K3 没有重跑，独立动态状态为 NOT_RUN。**

以下仍不得写成通过：

| 项目 | 状态 |
| --- | --- |
| K3 运行单测、test-compile/package、全量测试、格式化或提交门禁 | **NOT_RUN** |
| 施工 package、IDEA Reformat/Inspect、Checkstyle/PMD、standards ledger/CLI | 施工报告列为 **NOT_RUN**，仍属后续交付门禁 |
| CSV 坏表头/坏行/重复/少行/多行 | **NOT_RUN，且为本报告唯一代码返修阻断项** |
| 真实上传/下载/ZIP、导入/预检/导出和数据库事务提交/回滚 | **NOT_RUN** |
| 真实共享卷、NFS/SMB、挂载权限、磁盘满、故障恢复 | **NOT_RUN** |
| 真实多实例 A 写 B 读、随机路由、并发覆盖/删除 | **NOT_RUN** |
| 大文件真实内存/性能、5MB/6MB multipart 边界 | **NOT_RUN** |

## 7. 放行条件

1. 只补 `TaxUnitCatalogTest` 的 CSV 负向加载测试及必要测试辅助代码；现有两处生产实现和其他存储契约无需返修。
2. 逐单执行新增负向测试和合法 500 行回归，真实记录结果，不以静态推断代替。
3. 更新最终 diff/stat 和 impl 的 NOT_RUN 清单；K3 对新增测试 hunk 做短复核。
4. 提交前仍须按主仓规范完成实际编译、IDEA Reformat、暂存区逐 hunk 审查、append-only standards 记录和指纹门禁。

**当前状态：CHANGES_REQUIRED。唯一阻断是明确的 CSV 负向测试缺口，不是 guard、TaxUnit 生产实现或其他 FileStorage 路径输出面。**
