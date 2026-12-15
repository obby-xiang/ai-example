# nullness-followup 独立复审报告

- 复审者：不同 DeepSeek 独立复审上下文（未参与本专项施工）
- worktree：`.worktrees/std-nullness-followup`
- 分支/基线：`standards/nullness-followup` / `0e4109d1`
- 审查对象：4 个生产文件、6 个 Lombok `@NonNull` 使用点，及必要直接测试
- 复审方式：只读静态审查 + `git diff` 逐 hunk + 已编译 class 的 `javap` 只读核对；未运行测试/构建、未改代码、未派子 agent
- **结论：APPROVED（无阻断项）**

## 1. 变更范围核对

worktree 仅 4 个生产文件被修改，无测试、配置或其他文件改动：

```text
backend/src/main/java/com/example/configmgr/common/ConflictException.java
backend/src/main/java/com/example/configmgr/common/ResourceNotFoundException.java
backend/src/main/java/com/example/configmgr/ai/config/AiConnectionProbe.java
backend/src/main/java/com/example/configmgr/ai/config/AiModelCatalog.java
4 files changed, 15 insertions(+), 8 deletions(-)
```

`diff/nullness-followup.diff` 与 worktree 实时 `git diff` 逐字节一致；`git diff --check` 退出 0。4 个文件已无 `import lombok.NonNull;`，`@NonNull` 共 6 处，全部为 `org.springframework.lang.NonNull`。

## 2. 逐使用点核对

### 2.1 `common/ConflictException.java`

| 项 | 证据 |
| --- | --- |
| 注解迁移 | `:3` `import org.springframework.lang.NonNull;`；`:15` 两个参数均为 Spring `@NonNull` |
| 运行时 fail-fast | `:17` `this.code = Objects.requireNonNull(code, "code must not be null");`；`:18` `Objects.requireNonNull(message, ...)` |
| 旧语义 | 主仓旧 class 的 `javap -c`：`super(message)` 后依次检查 `code`、`message`，抛 `NullPointerException("code/message is marked non-null but is null")` |
| 新语义 | worktree 新 class：`super(message)` 后先 `Objects.requireNonNull(code)` 并赋值，再 `Objects.requireNonNull(message)`；两参数仍按 `code`→`message` 顺序拒绝 |
| 正常契约 | 构造签名、`getCode()`、`final String code`、异常继承关系均未变；非空构造行为不变 |

结论：原 Lombok 的两个运行时 null 拒绝点均以显式 NPE 保持。

### 2.2 `common/ResourceNotFoundException.java`

| 项 | 证据 |
| --- | --- |
| 注解迁移 | `:3` Spring import；`:24` 两参数均为 Spring `@NonNull` |
| 运行时 fail-fast | `:26` `Objects.requireNonNull(code, ...)`；`:27` `Objects.requireNonNull(message, ...)` |
| 单参路径 | `:20-22` 仍委托 `this(DEFAULT_CODE, message)`；`message == null` 仍由两参构造抛 NPE |
| 工厂路径 | `:30-32` `of(...)` 未改，`String` 拼接及零值语义不变 |
| 正常契约 | `DEFAULT_CODE`、`getCode()`、异常继承关系未变 |

结论：两个运行时 null 拒绝点保持，单参/工厂路径契约不变。

### 2.3 `ai/config/AiConnectionProbe.java`（`ProbeResult.models`）

| 项 | 证据 |
| --- | --- |
| 注解迁移 | `:10` Spring import；`:287` record 组件 `@JsonProperty("models") @NonNull List<String> models` |
| 运行时 fail-fast | `:290` `models = List.copyOf(Objects.requireNonNull(models, "models must not be null"));` |
| 旧语义 | 主仓旧 class `javap -c`：Lombok 在偏移 4–18 先抛 NPE；原 `models == null ? List.of() : List.copyOf(models)` 的 `List.of()` 分支在偏移 24，空引用永远到不了 |
| 新语义 | worktree 新 class：偏移 4–16 先 `Objects.requireNonNull`，再 `List.copyOf`；无 `List.of()` 分支 |
| 元素 null | `List.copyOf` 对 `null` 元素仍抛 NPE，与旧非空分支一致 |
| 正常契约 | record 组件顺序、名称、`@JsonProperty`、`status`/`latencyMs` 等均未变；非空列表仍得到不可变副本 |

结论：`models` 的 null 引用仍为明确 NPE，未变成空列表；正常构造/序列化契约不变。

### 2.4 `ai/config/AiModelCatalog.java`（`CatalogResult.models`，本专项重点）

| 项 | 证据 |
| --- | --- |
| 注解迁移 | `:10` Spring import；`:135` record 组件 `@JsonProperty("models") @NonNull List<String> models` |
| 运行时 fail-fast | `:140` `models = List.copyOf(Objects.requireNonNull(models, "models must not be null"));` |
| 旧语义 | 主仓旧 class `javap -c`：Lombok 在偏移 4–17 先抛 `NullPointerException("models is marked non-null but is null")`；原 `List.of()` 分支在偏移 22，不可达 |
| 新语义 | worktree 新 class：偏移 4–15 先 `Objects.requireNonNull`，再 `List.copyOf`；无 `List.of()` 分支 |
| 关键结论 | **没有采用 `null → 空列表`**；null 仍 fail-fast，与 Spring `@NonNull` 声明一致 |
| 正常契约 | `@JsonProperty`、组件顺序、`ok/cached/code/message` 未变；生产 4 处构造均传 `List.of()`、缓存非空值或已归一列表 |

结论：本专项唯一拥有 `AiModelCatalog` 的 Null 迁移，且迁移结果正确。

### 2.5 注解有效性

- 项目 Spring Framework 版本为 `6.2.18`（`spring-boot-dependencies:3.5.14` 管理）。
- 对 `spring-core-6.2.18.jar` 的 `org.springframework.lang.NonNull` 只读 `javap -v`：`@Target({METHOD, PARAMETER, FIELD})`、`@Retention(RUNTIME)`，未被标记 `@Deprecated`。
- record 组件上的 `@NonNull` 已由编译器传播到构造参数、字段和访问器；worktree 新 class 的 `javap -v` 可见 `parameter 1`、字段与 `models()` 访问器上的 `org.springframework.lang.NonNull`。
- 因此注解既能通过编译，也能在反射/工具侧保留，且符合规范 §3.5 只允许 Spring 注解的要求。

## 3. 正常构造、JSON 与异常契约

- **构造签名**：两个异常的构造器、`ProbeResult`/`CatalogResult` 的 record 组件签名与顺序均未变。
- **JSON**：`@JsonProperty` 全部保留；新增/替换的 Null 性注解不参与 Jackson 字段识别，序列化/反序列化字段名与结构不变。
- **异常类型与时机**：null `code`/`message` 仍在构造期抛 `NullPointerException`；`code` 先于 `message` 的拒绝顺序保持。record 的 null `models` 也仍在构造期 NPE，不会进入业务分支。
- **唯一可见差异（非阻断）**：NPE message 文本由 Lombok 的 `<字段> is marked non-null but is null` 改为 `<字段> must not be null`。全仓 `backend/src` 与测试未发现依赖旧文本的断言、`catch (NullPointerException)` 或字符串匹配；异常类型、时机和拒绝对象未变。施工报告 §8 已如实登记该残余风险。
- **赋值顺序（非阻断）**：`ConflictException`/`ResourceNotFoundException` 新代码在检查 `message` 前已给 `code` 赋值；构造随即抛异常，对象不会发布，无可观察差异。

## 4. 测试逐单证据核对

施工报告声明 6 次单方法运行；worktree 的 surefire 产物支持该声明，未发现批量/逗号列表/整类运行证据：

| # | 方法 | 证据/说明 |
| --- | --- | --- |
| 1 | `CommonExceptionContractTest#conflictRejectsNullCode` | 6 次独立运行中的第 1 次（dumpstream `17:39:24`，按施工报告命令顺序对应）；该方法存在于测试源码 `:43-47` |
| 2 | `CommonExceptionContractTest#conflictRejectsNullMessage` | 第 2 次运行（dumpstream `17:40:31`）；源码 `:49-53`；单次报告被后续运行覆盖 |
| 3 | `CommonExceptionContractTest#resourceNotFoundRejectsNullCode` | 第 3 次运行（dumpstream `17:41:12`）；源码 `:55-59`；单次报告被后续运行覆盖 |
| 4 | `CommonExceptionContractTest#resourceNotFoundRejectsNullMessage` | 第 4 次运行；最终 `TEST-...xml` / `.txt`：`tests="1" failures="0" errors="0"`，testcase 名为该方法；源码 `:61-67` |
| 5 | `AiConnectionProbeTest#okPathReturnsTheModelList` | 第 5 次运行；最终报告 `tests="1"`，testcase 名为该方法；源码 `:131-141` |
| 6 | `AiModelCatalogTest#successProbesUpstreamAndCachesTheList` | 第 6 次运行；最终报告 `tests="1"`，testcase 名为该方法；源码 `:83-96` |

补充证据：

- `backend/target/surefire-reports` 下恰有 6 个 `2026-12-07T17-39-24` 至 `17-44-03` 的 `.dumpstream`，时间与 6 次运行一一对应；dumpstream 本身不含测试方法名，方法映射按施工报告列出的命令顺序与时间戳推定，它直接证明的是**6 次独立运行**。
- 3 个保留的 `TEST-*.xml` 均为 `tests="1"`；对应测试类分别有 11、10、9 个测试方法，若整类运行不会是 1。
- 因此 6 次运行均为单方法执行；其中前 3 个 `CommonExceptionContractTest` 方法的单次报告被后续单方法运行覆盖，最终只保留第 4 个方法的报告。这是 surefire 覆盖写特性造成的证据边界，不是批量运行。
- 4 个 null 拒绝测试直接覆盖两个异常的 null `code`/`message`；两个 record 的正常非空路径测试覆盖构造与调用链。已检索生产与测试的全部 `new CatalogResult` / `new ProbeResult` 调用，`models` 实参均为 `List.of()` 或非空列表，没有测试依赖旧的 `null → 空列表` 分支。
- record 的 `models == null` 拒绝路径无直接测试，施工报告已明确记为 **NOT_RUN**；本复审以源码显式 `Objects.requireNonNull` + 新 class 字节码确认，不把它写成测试通过。

## 5. 最终编译核对

- 4 个生产源码 mtime 为 17:32:12–17:32:18；对应 worktree `target/classes` 为 17:33:59–17:34:10，晚于源码。
- 新 class 的 `javap -c` 均包含 `Objects.requireNonNull`，两个 record 均无 `List.of()` 分支；与当前源码逐行一致。
- 测试 class 位于 `target/test-classes`（17:38–17:39），6 次测试在其后执行；测试报告 `failures=0 errors=0`。
- 施工报告声明 `-DskipTests test-compile` 退出 0（约 226s）；本次复审未重跑构建，未找到独立保存的 maven 构建日志，但已编译 class 的时间戳与字节码与最终源码一致，可作为“最终源码已编译”的直接静态证据。测试执行本身的传播边界以 surefire 报告和 dumpstream 为准。

## 6. 与 AI B02 的所有权核对

- B02 worktree `.worktrees/std-ai-b02` 的 `AiModelCatalog.java` diff 仅包含：
  - `import com.example.configmgr.ai.config.AiJsonUtils;` → `import com.fasterxml.jackson.core.type.TypeReference;`
  - `new com.fasterxml.jackson.core.type.TypeReference<...>` → `new TypeReference<...>`
- 该 diff 中 `import lombok.NonNull;` 与 `models = models == null ? List.of() : ...` 均为**上下文行**，没有新增或修改 Null 性语义。
- B02 复审记录也明确：`AiModelCatalog` 已恢复 HEAD，Null 迁移唯一归 `std-nullness-followup`。
- 结论：所有权符合要求。集成时需人工组合：保留本专项的 Spring `@NonNull` + `Objects.requireNonNull`，同时采纳 B02 的 `TypeReference` 单一 import 与同包冗余 import 清理；两分支不能各自保留一份 Null 语义。

## 7. 非阻断观察项

1. NPE message 文本变化（见 §3），已由施工报告登记；无调用方/测试依赖旧文本。
2. `CatalogResult.models == null` 与 `ProbeResult.models == null` 的直接测试 NOT_RUN；源码与编译字节码已确认 fail-fast，但若后续要求运行期回归，应补两个最小 null 构造断言。
3. `AiModelCatalog` 仍保留同包冗余 `import com.example.configmgr.ai.config.AiJsonUtils;`，属 HEAD 既有问题，由 B02 的 TypeReference 清理处理；本专项不应顺手改，避免扩大范围。
4. 前 3 个 `CommonExceptionContractTest` 单方法报告被覆盖；6 个 dumpstream + 3 个 `tests="1"` 最终报告 + 施工报告命令足以支持“逐单执行”，但若验收要求每个方法都有独立留存日志，应在后续批次改为逐次保存输出。

## 8. 本次复审 NOT_RUN

- 未运行任何测试或构建（遵守只读复审约束）。
- 未启动后端/前端服务，未调用真实 `/models/fetch` 或 `/test`。
- 未执行 IDEA Reformat / Inspect Code。
- 未验证真实调用方传入 null 的运行路径；按设计属调用方违约，改前改后均为 NPE。
- 未执行 git add/commit/merge/push。

## 9. 最终结论

**APPROVED**

4 个生产文件的 6 个 Lombok `@NonNull` 已全部迁移为 Spring `@NonNull`；每个原运行时 null 检查点都以 `Objects.requireNonNull`（record 为 `List.copyOf(Objects.requireNonNull(...))`）显式保持 fail-fast。`AiModelCatalog.CatalogResult.models` 明确没有退化为 `null → 空列表`，而是 Spring `@NonNull` + 显式拒绝。正常构造、JSON 字段与异常类型/时机不变；测试按单方法执行，最终编译产物与源码一致；AI B02 仅保留 TypeReference/import 清理，不携带 Null 迁移。无阻断项。
