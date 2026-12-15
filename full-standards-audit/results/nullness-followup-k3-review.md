# nullness-followup K3.1 Pro 独立终审

## 结论

**APPROVED**（无代码阻断项）。

已独立核对保存 diff 与 `.worktrees/std-nullness-followup` 当前实际 diff：二者内容一致，仅 4 个生产文件、8 个 hunk、15 行新增/8 行删除，覆盖 6 个 Null 性注解点。6 点全部迁移为 Spring `org.springframework.lang.NonNull`，并以 JDK `Objects.requireNonNull` 保留原 Lombok 运行时的构造期 NPE；两个 record 均未改成 `null → 空列表`。

本结论基于静态源码、调用/契约核对及只读 `javap` 反汇编。本次未运行测试、编译或构建。

## 1. 审查依据与范围

- 已读主仓 `AGENTS.md` 与 `docs/delivery/development-standards.md` §3.5；按主仓现行规则，Null 性注解只能使用 Spring `@NonNull` / `@Nullable`，且注解不能替代实际校验。
- 已读主仓 `results/nullness-followup-impl.md`、`results/nullness-followup-deepseek-review.md` 和 `diff/nullness-followup.diff`，但未以 DeepSeek 的 APPROVED 代替独立核对。
- `git status --short` 仅显示以下 4 个生产文件，无测试、配置、依赖或其他文件改动；`git diff --check` 退出码为 0。
- 使用本机已有 JDK 的 `javap -c -p` 只读检查主仓旧 class 与专项 worktree 新 class，没有执行 Maven、测试或编译。

以下路径均相对于 `.worktrees/std-nullness-followup`。

| 文件 | hunk 核对结果 |
| --- | --- |
| `backend/src/main/java/com/example/configmgr/common/ConflictException.java` | import 与两参构造器两个 hunk均符合专项；无其他逻辑变化。 |
| `backend/src/main/java/com/example/configmgr/common/ResourceNotFoundException.java` | import 与两参构造器两个 hunk均符合专项；单参构造器及工厂未动。 |
| `backend/src/main/java/com/example/configmgr/ai/config/AiConnectionProbe.java` | import 与 `ProbeResult` 紧凑构造器两个 hunk均符合专项；探活、解析及错误分档未动。 |
| `backend/src/main/java/com/example/configmgr/ai/config/AiModelCatalog.java` | import 与 `CatalogResult` 紧凑构造器两个 hunk均符合专项；缓存、JSON 读取及拉取编排未动。 |

## 2. 六个注解点逐项核对

| # | 位置 | 独立结论 |
| --- | --- | --- |
| 1 | `ConflictException.java:15,17`：`code` | Spring `@NonNull`；`this.code = Objects.requireNonNull(code, ...)` 在构造期拒绝 null，并给 final 字段赋非空值。 |
| 2 | `ConflictException.java:15,18`：`message` | Spring `@NonNull`；`super(message)` 后显式 `Objects.requireNonNull(message, ...)`，拒绝时机与旧 Lombok 字节码一致。 |
| 3 | `ResourceNotFoundException.java:24,26`：`code` | Spring `@NonNull`；显式校验后赋 final 字段，null 仍构造期 NPE。 |
| 4 | `ResourceNotFoundException.java:24,27`：`message` | Spring `@NonNull`；显式校验保留。单参路径 `:20-22` 仍委托两参构造，因此 null message 同样被拒绝。 |
| 5 | `AiConnectionProbe.java:283-290`：`ProbeResult.models` | `@JsonProperty("models")` 保留，Spring `@NonNull` 标注 record 组件；`:290` 先 `Objects.requireNonNull` 再 `List.copyOf`，null 引用不会变成空列表。 |
| 6 | `AiModelCatalog.java:135-140`：`CatalogResult.models` | 同上；Spring `@NonNull`、`Objects.requireNonNull` 和 `List.copyOf` 均存在，未采用 `null → List.of()`。 |

四个文件的 `import lombok.NonNull` 均已删除；检索这 4 个文件只见 6 个 `@NonNull`，其唯一来源均为 `org.springframework.lang.NonNull`。没有引入其他 Null 性注解体系或新增依赖。

## 3. 正常构造、JSON 与异常契约

- **正常异常构造**：两个异常的类继承、构造签名、`code` final 字段、`getCode()` 均未变。非空 `code/message` 正常构造结果不变。
- **异常拒绝顺序**：主仓旧 class 与专项新 class 都是在 `super(message)` 后先拒绝 null `code`，再拒绝 null `message`。新实现会在检查 message 前给 code 字段赋值，但构造随即失败时对象不会发布，无可观察行为差异。
- **异常消息边界**：NPE 文本由 Lombok 的 `<字段> is marked non-null but is null` 改为 `<字段> must not be null`。异常类型、拒绝对象与构造期时机不变；源码与测试中未发现旧文本断言、`catch (NullPointerException)` 或文本匹配消费者。此变化已在施工报告 §8 如实登记，非阻断。
- **单参/工厂路径**：`ResourceNotFoundException.java:20-22` 的默认码委托与 `:30-32` 的 `of(...)` 字符串拼接未改。
- **record 正常路径**：非空列表仍经 `List.copyOf` 成为不可变副本；列表中的 null 元素仍由 `List.copyOf` 抛 NPE，与旧 Lombok 版本的非空引用分支一致。
- **生产构造点**：`AiConnectionProbe.java:143-242` 的失败分支传 `List.of()`，成功分支传 `ids.get()`；`AiModelCatalog.java:66-83` 传 `List.of()`、`cached.get()` 或已构造结果的 `result.models()`。未发现依赖 null models 归一为空的消费者。
- **JSON**：两个 record 的组件名称、顺序、其他组件及全部 `@JsonProperty` 均未改；Null 性注解替换不改变 Jackson 字段名或结构。JSON 缺失/显式 null 的 models 在旧 Lombok 与新实现下都在构造边界被拒绝，不存在新增空列表兜底。

## 4. 新旧字节码独立核对

### 4.1 主仓旧 class

只读反汇编确认：

- `ConflictException` 与 `ResourceNotFoundException` 两参构造器在 `super(message)` 后，依次对 `code`、`message` 执行 `ifnonnull`，否则抛 Lombok 文案的 NPE。
- `ProbeResult` 构造器偏移 4–18 先检查 models 并抛 NPE；原 `models == null ? List.of() : ...` 的 `List.of()` 位于偏移 24，null 引用不可达。
- `CatalogResult` 构造器偏移 4–17 先抛 NPE；`List.of()` 位于偏移 22，同样不可达。

因此，删除源码中的 null 三元分支不是把既有运行行为从“空列表”改为 NPE，而是删除旧 Lombok 运行时本已不可达的分支。

### 4.2 专项 worktree 新 class

只读反汇编确认：

- 两个异常构造器均包含 `Objects.requireNonNull(Object, String)`，顺序为 code 后 message。
- `ProbeResult` 在偏移 4–17 完成 `Objects.requireNonNull` → 类型检查 → `List.copyOf`，无 `List.of()` 分支。
- `CatalogResult` 在偏移 4–16 完成同一调用序列，无 `List.of()` 分支。
- 四个生产源码 mtime 为 17:32:12–17:32:18，对应新 class mtime 为 17:33:59–17:34:10，均晚于源码；字节码与当前源码一致。三个相关测试 class 的 mtime 为 17:38:16–17:39:12，晚于生产 class。

**证据边界**：施工报告称 `-DskipTests test-compile` exit 0，但未保存独立 Maven 构建日志。本终审未重跑编译；上述时间戳与反汇编可证明现存 class 对应最终源码并包含预期检查，不把施工报告的完整 Maven exit 0 改写为本终审实测。

## 5. 六个逐单测试证据与边界

施工报告列出 6 个单方法：

1. `CommonExceptionContractTest#conflictRejectsNullCode`
2. `CommonExceptionContractTest#conflictRejectsNullMessage`
3. `CommonExceptionContractTest#resourceNotFoundRejectsNullCode`
4. `CommonExceptionContractTest#resourceNotFoundRejectsNullMessage`
5. `AiConnectionProbeTest#okPathReturnsTheModelList`
6. `AiModelCatalogTest#successProbesUpstreamAndCachesTheList`

独立只读核对结果：

- 测试源码确实存在这 6 个方法。前 4 个直接断言异常构造的 null code/message 为 NPE；第 5、6 个走两个 record 的非空正常构造与业务路径。
- `backend/target/surefire-reports/` 恰有 6 个连续时间戳的 `.dumpstream`：17:39:24、17:40:31、17:41:12、17:42:02、17:43:15、17:44:03，支持发生了 6 次独立 Surefire 启动。
- 最终保留的 3 份 `TEST-*.xml` 均为 `tests="1" errors="0" failures="0"`，testcase 分别为第 4、5、6 个方法；对应 `.txt` 也均为 `Tests run: 1, Failures: 0, Errors: 0`。这直接排除最终三次为整类运行。
- 前 3 个 `CommonExceptionContractTest` 方法的单次 XML/TXT 已被同类的后续运行覆盖；dumpstream 不含测试方法名，现存产物不能单独还原每次命令。前 3 个指定方法与 6 次启动的对应关系依据施工报告的命令顺序和时间戳，不是六份独立永久报告。

因此，施工报告的“6 次逐单、exit 0”与现存产物相容，未发现整类、逗号列表或批量执行证据；但独立证据的准确边界是“6 次独立启动 + 末 3 个指定方法的单方法成功报告”，不能声称 6 个方法都各有独立留存日志。DeepSeek §4 已披露覆盖写边界，本终审进一步避免把该推定表述成直接实测。

**两个 record 的 `models == null` 直接运行时测试仍为 NOT_RUN。** 第 5、6 个测试只覆盖正常非空路径；null 引用保持 NPE 的结论来自显式源码与新旧字节码对照，不冒充测试通过。全量测试、真实接口和服务启动也均为 NOT_RUN。

## 6. 与 AI B02 的集成约束

已只读核对 `.worktrees/std-ai-b02` 的 `AiModelCatalog.java` 实际 diff。B02 仅包含：

- 同包冗余 `import com.example.configmgr.ai.config.AiJsonUtils;` 替换为 `import com.fasterxml.jackson.core.type.TypeReference;`；
- 缓存读取处的完全限定 `new com.fasterxml.jackson.core.type.TypeReference<List<String>>()` 改为 `new TypeReference<List<String>>()`。

B02 diff 中 `lombok.NonNull` 和 models 三元表达式只是未修改上下文；Null 迁移唯一属于本专项。集成时必须组合两个差异，不能用任一分支的整文件覆盖另一个。最终 `AiModelCatalog.java` 必须同时满足：

1. 保留 B02 的 `TypeReference` 单一 import 及 `new TypeReference<List<String>>()`；
2. 不恢复同包 `AiJsonUtils` import，仍通过 `AiJsonUtils.OBJECT_MAPPER` 直接使用唯一 mapper；
3. 保留本专项的 `org.springframework.lang.NonNull` 与 `java.util.Objects` import；
4. 不恢复 `lombok.NonNull`；
5. `CatalogResult.models` 保持 Spring `@NonNull`；
6. 紧凑构造器保持 `models = List.copyOf(Objects.requireNonNull(models, "models must not be null"));`，不得恢复 null → 空列表分支。

本次仅做静态组合核对，**未执行 merge、集成编译或集成测试**；组合后的最终文件仍须由集成流程重新审查并验证。

## 7. 本次 NOT_RUN

- 未运行任何测试、编译或构建；未启动服务或调用真实接口。
- 未执行 merge、集成编译或集成测试。
- 未执行 IDEA Reformat / Inspect Code。
- 未修改生产代码、测试代码或配置；唯一写入物为本终审报告。

综上，4 个生产文件的 6 个注解点均符合主仓 §3.5，显式运行时校验完整，正常构造、JSON 和异常类型/时机保持；测试与字节码证据的边界可以如实成立，AI B02 的所有权及组合要求明确。无阻断项，**APPROVED**。
