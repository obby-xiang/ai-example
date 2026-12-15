# B10 K3.1 Pro 独立终审

- 终审对象：worktree `.worktrees/std-ai-b10`，HEAD `36a7d266a43fe8c17187ed9dbe83743165dba099`
- 最终差异：`.worktrees/std-ai-b10/diff/ai-B10.diff`（7 个生产文件、2 个测试文件，+62/−27）
- 施工报告：`.worktrees/std-ai-b10/results/ai-B10-impl.md`
- DeepSeek 复审：`.worktrees/std-ai-b10/results/ai-B10-deepseek-review.md`，结论 `APPROVED`
- Brief：主仓 `.superpowers/sdd/full-standards-audit/briefs/backend-ai/B10.md`
- 终审方式：只读静态逐 hunk 审查，并读取既有 Surefire 产物；未修改源码，未运行测试、编译或构建，未派子 agent；唯一写入为本报告
- 终审日期：2026-12-07

## 结论

**APPROVED（静态代码与既有证据；本次 K3 未复跑测试或编译）。**

7 个生产文件的 16 个 hunk 和 2 个测试文件的 3 个 hunk 均符合 B10 范围：JSON 字段名显式且取值不变；manifest null/空字节明确失败；`HexFormat` 与原小写 SHA-256 十六进制输出等价；死方法、死常量确无消费者；UTF-8、BOM/LF 规范化、SHA 口径、播种锁、原子换入及幂等路径未被改变。4 个目标测试均按单方法组织并有真实断言；其中 3 个现存 Surefire 报告可独立确认通过，manifest 边界测试仅有施工报告的 exit 0 记录，其 Surefire 报告已被同测试类后续单方法运行覆盖，不能冒充现存通过产物。

两个既有冲突仍如实保留：sha 不符时“实算覆盖”与 fail-fast 的冲突、prompt 具体 citation 示例与当前占位规则的冲突。二者均非本批引入，本批未修改其断言或借删除死常量改变产品行为，不阻断 B10。

## 1. 最终差异与工作区一致性

- 只读 `git status --short` 显示上述 9 个源码/测试文件为 modified；`diff/`、`results/` 是 worktree 既有未跟踪证据目录。
- 只读 `git diff --stat` 为 `9 files changed, 62 insertions(+), 27 deletions(-)`，与 `diff/ai-B10.stat` 一致。
- 只读 `git diff | cmp - diff/ai-B10.diff` 退出 0，最终 diff 与 worktree 实时差异逐字节一致。
- 只读 `git diff --check` 退出 0。
- 未改 `KbDocMeta`、`KbLookupResult`、`KbReadResult`；三者原有 `@JsonProperty` 完整。未改依赖、Jackson 基线、数据库访问面或 KB 缓存/租约实现。
- 路径说明：任务描述中的主仓 `diff/ai-B10.diff`、`full-standards-audit/results/ai-B10-impl.md` 实际不存在；对应最终材料位于上述 worktree，已按实际文件审查。该路径差异不影响代码结论。

## 2. 生产文件逐 hunk

### 2.1 `KbChunk.java`：2 hunk

- import hunk 新增 `JsonProperty`。
- record hunk 为 `docId`、`sectionPath`、`ordinal`、`body`、`startOffset`、`endOffset`、`indexText` 全部 7 个组件增加同名 `@JsonProperty`；组件顺序、类型和构造契约不变，不依赖隐式 Java 名称推导。

### 2.2 `KbConfig.java`：2 hunk

- import hunk 新增 `java.nio.file.Path`。
- `kbSource` hunk 仅将 `java.nio.file.Path.of(...)` 收敛为 `Path.of(...)`；http/local 分支、cache 开关、Redis 缺失处理和装配顺序未变。

### 2.3 `KbDoc.java`：2 hunk

- import hunk 新增 `JsonProperty`。
- record hunk 为 `meta`、`content`、`sections`、`chunks` 增加同名显式 JSON 字段；compact constructor 的空集合归一与不可变副本、`withMeta` 的引用复用语义未变。

### 2.4 `KbHashing.java`：3 hunk

- import hunk 新增 JDK `java.util.HexFormat`，无新增依赖。
- `sha256Hex(byte[])` hunk 以 `HexFormat.of().formatHex(...)` 替换私有 `toHex`；`HexFormat.of()` 默认无分隔符、小写、每字节两位且保留前导零，与原 `(b >> 4) & 0xF` / `b & 0xF` 加 `Character.forDigit` 的结果等价。
- 删除私有 `toHex` hunk 属对应死方法清理，无其他消费者。
- `MessageDigest.getInstance("SHA-256")` 未变；`sha256Hex(String)` 仍显式 UTF-8；`sha256Text`/`normalizeText` 仍为 null→空串、CRLF/CR→LF、仅去首个 BOM，再按 UTF-8 计算，hash 口径不变。

### 2.5 `KbManifest.java`：3 hunk

- import hunk 仅收敛 `AiJsonUtils`、`HashSet`、`Set` 引用，仍使用唯一 `AiJsonUtils.OBJECT_MAPPER`。
- `empty()`/`parse` hunk 删除无消费者 `empty()`，并在 mapper 调用前对 `json == null || json.length == 0` 抛出英文 `KbSourceException("manifest.json is missing or empty; expected an object")`；不会返回空 manifest。坏 JSON 仍由 `IOException` 包装为 `KbSourceException`，JSON `null` 仍显式拒绝。
- `validate` hunk 仅将完全限定的 `Set/HashSet` 改为 import 后写法；空 docs、空 id、重复 id、空 title 校验不变。
- 调用方仍执行 `parse` 后 `validate`；`LocalDirKbSource`、`HttpKbSource`、`KbSampleSeeder` 与缓存恢复路径未把新异常变为空成功，原有保留旧索引/WARN 或 stale-if-error 边界未改。

### 2.6 `KbPromptSection.java`：1 hunk

- 删除 `CITATION_DOC_ID`、`CITATION_TITLE`、`CITATION_SECTION`、`CITATION_EXAMPLE`、`CATALOG_MAX_CHARS`。
- 对 `backend/src` 的引用核对无这些生产常量的消费者；测试类自己的 `Pattern CITATION_EXAMPLE` 是独立私有字段，不引用被删常量。
- `RULES` 文本和 `render()` 完全未改，因此没有把 citation 规格冲突伪装成修复。

### 2.7 `KbSampleSeeder.java`：3 hunk

- import hunk 新增 `Comparator`。
- 字段间空行 hunk 仅删除多余空行。
- `deleteQuietly` hunk 仅将 `java.util.Comparator.reverseOrder()` 改为 `Comparator.reverseOrder()`。
- `isSeedApplied` 的 `tryLock`、同 JVM 重叠锁处理、锁后重判、staging、逐文档路径守卫、UTF-8 读取/写入、LF 规范化、`ATOMIC_MOVE` 及不支持时普通 move 回退、非空目录不覆盖、锁文件保留与幂等语义均未改。

## 3. 测试文件逐 hunk

### 3.1 `KbLocalSourceTest.java`：1 hunk

- 仅新增 `nullOrEmptyManifestBytesAreRejectedAsSourceFailure`，分别对 `KbManifest.parse(null)` 与 `parse(new byte[0])` 断言 `KbSourceException` 和 `missing or empty`；没有降低既有断言。
- 相邻 `declaredShaMismatchIsOverriddenByActualContent` 的原断言保持原样。

### 3.2 `MarkdownChunkerTest.java`：2 hunk

- import hunk 引入唯一 `AiJsonUtils` mapper、`JsonNode` 与 `ArrayList`，没有新建或派生 `ObjectMapper`。
- 测试/helper hunk 新增 `chunkAndDocExposeExplicitJsonFieldNames`：通过 `AiJsonUtils.OBJECT_MAPPER.valueToTree` 分别精确断言 `KbChunk` 7 个字段和 `KbDoc` 4 个字段；`names` helper 只收集 JSON 字段名，不改变产品代码。

## 4. 4 个逐单测试与证据真实性

| 单方法 | 覆盖点 | 现存证据与终审认定 |
| --- | --- | --- |
| `KbLocalSourceTest#nullOrEmptyManifestBytesAreRejectedAsSourceFailure` | null/空字节失败可见 | 施工报告记录 `-Dtest=Class#method` exit 0；最终同名 Surefire XML 已被后续 `declaredShaMismatch...` 单方法运行覆盖，故无独立留存的通过 XML，不伪称有 |
| `KbSampleSeedingTest#seededFilesMatchManifestShaWithZeroShaWarnings` | 20 篇、UTF-8/LF、manifest sha、零 sha WARN | XML 的 `test` 属性为该单方法，`tests="1" errors="0" failures="0"`；测试源码逐文档断言无 CR 且 sha 相等 |
| `KbSampleSeederConcurrencyTest#twoSeedersProduceOneCompleteCopy` | 两播种器恰好一个写入、完整一份语料、锁文件保留 | XML 的 `test` 属性为该单方法，`tests="1" errors="0" failures="0"`；日志同时留下一个 skip 和一个 docs=20 seeded |
| `MarkdownChunkerTest#chunkAndDocExposeExplicitJsonFieldNames` | KbChunk/KbDoc 显式 JSON 名 | XML 的 `test` 属性为该单方法，`tests="1" errors="0" failures="0"`，testcase 无 failure/error |

施工报告另记录最终 `mvn ... -DskipTests test-compile` exit 0；本终审未重跑，也未发现独立编译日志，故仅将其作为施工证据记录，不写成 K3 实测。

## 5. 两个既有冲突（非 B10 阻断项）

1. `KbLocalSourceTest#declaredShaMismatchIsOverriddenByActualContent`：现存 Surefire 为 `tests="1" errors="1"`，实际在 `LocalDirKbSource.resolveDoc` 抛 sha 不符异常，而旧测试期待实算覆盖。该断言在 B10 diff 中未改；B10 的约束是 hash 口径不变，未自行裁定“覆盖还是 fail-fast”。
2. `KbCitationIdConformanceTest#promptCitationExampleUsesARealDocId`：现存 Surefire 为 `tests="1" failures="1"`，当前 `RULES` 只有 `[doc_id §章节]` 占位，测试要求真实 slug 示例。该测试文件不在 B10 diff，`KbPromptSection` 只删无消费者常量、未改 RULES，因此未改断言、未冒充通过。

两项应由对应规格/批次另行统一，不计入上述 4 个通过目标，也不要求 B10 借扩大范围处理。

## 6. NOT_RUN 与证据边界

- 本次 K3：所有测试、编译、构建、IDEA Reformat/Inspect、Checkstyle/PMD 均 `NOT_RUN`。
- 全量/整类回归、真实 HTTP KB、真实 Redis/Cluster、多进程/多实例部署、真实服务启动与浏览器端到端均 `NOT_RUN`；既有单方法结果不得外推为这些场景通过。
- manifest 边界方法的独立通过报告被覆盖属于证据留存缺口，但源码断言、单方法施工记录和其余 3 份报告彼此一致；不构成本批代码返修项。后续若要求完整可审计产物，应单独留存该方法日志或 XML，避免同名报告覆盖。

## 最终裁定

**APPROVED。** 无需 B10 代码返修；DeepSeek 的通过结论经独立逐 hunk 与证据核对后成立，但仅在本节所列静态和既有单方法证据边界内成立。
