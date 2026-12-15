# Null 性注解专项追改施工报告

- 批次：nullness-followup（Lombok `@NonNull` → Spring `@NonNull`）
- worktree：`<REPO_ROOT>/.worktrees/std-nullness-followup`
- 分支/基线：`standards/nullness-followup` / `0e4109d1c6ba6e1b0368efa8b5aee27f3c402b20`
- 范围：4 个生产文件，6 个 Lombok `@NonNull` 使用点
- 规范依据：主仓 `AGENTS.md`、`docs/delivery/development-standards.md` §3.5（Null 性注解只能使用 Spring；注解不能替代实际校验）
- 状态：已改、已 `-DskipTests test-compile`、已按单方法执行既有空值测试；**未提交**

## 1. 结论

- 4 个文件中的 `lombok.NonNull` 已全部替换为 `org.springframework.lang.NonNull`，未留下任何 Lombok Null 性注解。
- Spring `@NonNull` 只做标注、不产生运行时检查，因此 6 个使用点都补了 JDK `Objects.requireNonNull` 显式校验，保持原有 NPE 拒绝语义，没有静默放宽。
- 两个 record 的 `models == null ? List.of() : ...` 分支在 Lombok 版本下本来就不可达（Lombok 的检查发生在它之前，见 §2 字节码证据）；本次改为 `List.copyOf(Objects.requireNonNull(...))`，空引用仍拒绝，`null` 元素仍由 `List.copyOf` 拒绝。
- 编译通过；6 个既有测试方法按“一次一个方法”执行通过；无其他文件改动。

## 2. 每个注解点与运行时语义证据

| # | 注解点 | 旧 Lombok 运行时语义 | 新 Spring 标注 + 显式校验 | 运行时证据 |
| --- | --- | --- | --- | --- |
| 1 | `ConflictException.java:15` `@NonNull String code` | 构造器内 NPE：`code is marked non-null but is null` | `:17` `this.code = Objects.requireNonNull(code, "code must not be null")` | 改前/改后 `javap -c` 对照（下表） |
| 2 | `ConflictException.java:15` `@NonNull String message` | 构造器内 NPE：`message is marked non-null but is null` | `:18` `Objects.requireNonNull(message, "message must not be null")` | 同上 |
| 3 | `ResourceNotFoundException.java:24` `@NonNull String code` | 构造器内 NPE：`code is marked non-null but is null` | `:26` `this.code = Objects.requireNonNull(code, "code must not be null")` | 同上 |
| 4 | `ResourceNotFoundException.java:24` `@NonNull String message` | 构造器内 NPE：`message is marked non-null but is null` | `:27` `Objects.requireNonNull(message, "message must not be null")` | 同上 |
| 5 | `AiConnectionProbe.java:287` record 组件 `@NonNull List<String> models` | 紧凑构造器先抛 NPE，`models == null` 归一分支不可达 | `:290` `models = List.copyOf(Objects.requireNonNull(models, "models must not be null"))` | record 构造器 `javap -c` 对照 |
| 6 | `AiModelCatalog.java:135` record 组件 `@NonNull List<String> models` | 同上 | `:140` `models = List.copyOf(Objects.requireNonNull(models, "models must not be null"))` | 同上 |

### 2.1 改前字节码（主仓 `backend/target/classes`，源码仍为 Lombok，构建于 17:37）

`ConflictException` 构造器：

```text
0: aload_0
1: aload_2
2: invokespecial // RuntimeException.<init>(String)
5: aload_1
6: ifnonnull 19
9: new NullPointerException
13: ldc "code is marked non-null but is null"
18: athrow
19: aload_2
20: ifnonnull 33
23: new NullPointerException
27: ldc "message is marked non-null but is null"
32: athrow
```

`AiConnectionProbe$ProbeResult` 构造器：Lombok 检查在偏移 4，`models == null → List.of()` 在偏移 19–27，永远到不了：

```text
4: aload 8
6: ifnonnull 19
9: new NullPointerException
13: ldc "models is marked non-null but is null"
18: athrow
19: aload 8
21: ifnonnull 30
24: invokestatic List.of()
27: goto 35
30: aload 8
32: invokestatic List.copyOf(Collection)
```

### 2.2 改后字节码（worktree `backend/target/classes`，`test-compile` 构建于 17:33–17:34）

`ConflictException` 构造器：`code` 与 `message` 都经 `Objects.requireNonNull`；调用顺序仍是先 `super(message)`，再校验 `code`，再校验 `message`，与 Lombok 版一致。

```text
2: invokespecial // RuntimeException.<init>(String)
7: ldc "code must not be null"
9: invokestatic Objects.requireNonNull(Object, String)
15: putfield code
19: ldc "message must not be null"
21: invokestatic Objects.requireNonNull(Object, String)
```

`AiConnectionProbe$ProbeResult` 构造器：不再有 `List.of()` 分支，空引用在 `List.copyOf` 之前被拒绝。

```text
4: aload 8
6: ldc "models must not be null"
8: invokestatic Objects.requireNonNull(Object, String)
11: checkcast Collection
14: invokestatic List.copyOf(Collection)
```

`CatalogResult` 的改后字节码同构（`Objects.requireNonNull` → `List.copyOf`）。

结论：6 个使用点在改后都是显式 NPE；record 的 `null` 引用语义与 Lombok 版一致，没有变成“空列表”。

## 3. 逐文件逐方法核对

### 3.1 `common/ConflictException.java`

- 变更方法仅两参构造器；`getCode()` 未动。
- `super(message)` 保持第一句；随后 `code`、`message` 依次 `Objects.requireNonNull`，与 Lombok 的检查顺序一致（`code` 先于 `message`）。
- 字段仍是 `final String code`；未新增字段、未改异常继承关系。

### 3.2 `common/ResourceNotFoundException.java`

- 变更方法仅两参构造器；`ResourceNotFoundException(String message)` 仍委托 `this(DEFAULT_CODE, message)`，`message == null` 时仍由两参构造器抛 NPE。
- `of(String, Object)` 未动；`String` 拼接零值语义不变。
- `DEFAULT_CODE` 常量、`getCode()` 未动。

### 3.3 `ai/config/AiConnectionProbe.java`

- 仅改 record `ProbeResult` 的 `models` 组件注解与紧凑构造器；探活、截断、错误分档等方法未动。
- 原 `models == null ? List.of() : List.copyOf(models)` 在 Lombok 版下第二分支不可达（§2.1）；改为 `List.copyOf(Objects.requireNonNull(...))` 后：
  - `models == null` → NPE（与旧一致）；
  - 列表含 `null` 元素 → `List.copyOf` 抛 NPE（与旧一致）；
  - 非空列表 → 不可变副本（与旧一致）。
- `java.util.Objects` 原本已导入并在 `client()` 使用，本次无新增多余 import。

### 3.4 `ai/config/AiModelCatalog.java`

- 仅改 record `CatalogResult` 的 `models` 组件注解与紧凑构造器；缓存读写、拉取编排未动。
- 语义同 §3.3；新增 `java.util.Objects` import。
- 类上的 `@RequiredArgsConstructor` 不是 Null 性注解，保留；其字段没有 Lombok `@NonNull`，不会生成额外检查，行为不变。

### 3.5 import 清理

- 4 个文件的 `import lombok.NonNull;` 全部删除；`org.springframework.lang.NonNull` 全部存在且唯一。
- `AiModelCatalog` 的 `ArrayList`、`List`、`Optional` 等既有 import 仍被使用。

## 4. 调用链核对

- `ConflictException`：生产构造点均为常量码 + 字面消息/业务消息（`KbTools`、`RunStore`、`AiTools`、`DefinitionService`、`JobService` 等）。若某个消息来源为 `null`，改前改后都在构造期抛 NPE，唯一变化是 NPE message 文本；未发现任何调用方捕获 NPE 或依赖旧文本。
- `ResourceNotFoundException`：单参构造点（`RunStore` 等）与 `of(...)` 工厂（`DefinitionService`、`JobService`、`FileController`、`TaskService` 等）均不会把 `null` 交给显式校验以外的路径；`AiTools.java:205` 转发 `ex.getCode()`，非空来源与改前一致。
- `ProbeResult`：生产构造点 10 处，`models` 实参均为 `List.of()` 或 `ids.get()`（解析成功的非空列表）；无 `null` 实参。
- `CatalogResult`：生产构造点 4 处，`models` 实参为 `List.of()`、`cached.get()`（`Optional` 非空分支）或 `result.models()`（record 已归一为非空）；无 `null` 实参。
- 结论：调用链没有依赖“Spring 注解会代替校验”的假设；显式校验覆盖了原 Lombok 的拒绝点。

## 5. 编译与测试

### 5.1 编译

工作目录 `.../.worktrees/std-nullness-followup/backend`：

```text
<IDEA_MAVEN> -o -q -s maven-settings.xml -DskipTests test-compile
exit 0（耗时 226s；主源码与全部测试源码编译通过）
```

### 5.2 行为缺陷测试（一次一个方法，无逗号列表/整类/循环/批量）

| 序号 | 单方法命令（`-Dtest=类#方法`） | 结果 |
| --- | --- | --- |
| 1 | `CommonExceptionContractTest#conflictRejectsNullCode` | exit 0 |
| 2 | `CommonExceptionContractTest#conflictRejectsNullMessage` | exit 0 |
| 3 | `CommonExceptionContractTest#resourceNotFoundRejectsNullCode` | exit 0 |
| 4 | `CommonExceptionContractTest#resourceNotFoundRejectsNullMessage` | exit 0 |
| 5 | `AiConnectionProbeTest#okPathReturnsTheModelList` | exit 0 |
| 6 | `AiModelCatalogTest#successProbesUpstreamAndCachesTheList` | exit 0 |

- 第 1 条走完整 `test` 生命周期；第 2–6 条在已完成的 `test-compile` 产物上执行 `surefire:test`，每条命令仅一个 `-Dtest=类#方法`，没有批量或循环。
- 前 4 条直接覆盖两个异常类的 null `code`/`message` 拒绝；后 2 条覆盖两个 record 的非空正常路径（构造函数确实被执行）。
- 末次 surefire 报告：`Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`。
- 首次运行输出仅 Mockito 自附加代理警告（既有测试环境行为），与本改动无关。

## 6. NOT_RUN

- **两个 record 的 `models == null` 运行时拒绝测试：NOT_RUN**。仓内没有对应测试方法；本任务限定“不改其他文件”，未新增或修改测试文件。该路径的语义由改前/改后字节码对照与源码显式 `Objects.requireNonNull` 静态确认。
- 全量测试套件：NOT_RUN（只跑定向单方法）。
- 后端/前端启动、健康检查、真实 `/models/fetch` 与 `/test` 链路：NOT_RUN。
- 真实调用方传入 `null` 的异常路径：NOT_RUN；按设计属调用方违约，改前改后均为 NPE。
- IDEA Reformat Code：未执行（任务限定只 Read+Edit）；4 个文件仍为 4 空格缩进、无 Tab，`git diff --check` 通过。

## 7. 变更清单与约束

```text
 .../java/com/example/configmgr/ai/config/AiConnectionProbe.java    | 4 ++--
 .../main/java/com/example/configmgr/ai/config/AiModelCatalog.java  | 5 +++--
 .../main/java/com/example/configmgr/common/ConflictException.java  | 7 +++++--
 .../com/example/configmgr/common/ResourceNotFoundException.java    | 7 +++++--
 4 files changed, 15 insertions(+), 8 deletions(-)
```

- `git status --porcelain`：仅上述 4 个 `M`，无其他源码/测试/配置改动。
- 未新增依赖；未使用脚本、正则、`replace_all`、codemod、IDEA `apply_patch`；未提交；未派子 agent。
- 变更副本：`diff/nullness-followup.diff`、`diff/nullness-followup.stat`（与 worktree 实时 `git diff` 逐字节一致）。

## 8. 残余风险

- NPE message 文本由 Lombok 的 `<字段> is marked non-null but is null` 变为 `<字段> must not be null`；异常类型、拒绝时机与拒绝对象不变。仓内未发现断言旧文本的测试或调用方。
- 两个 record 的 `null → 空列表` 分支被删除；该分支在 Lombok 下不可达，删除不改变运行时行为。若后续产品口径希望“缺省即空列表”，需要另行显式决定，不能靠删除 Spring 校验来实现。
- 仓内其他文件仍有 `lombok.NonNull`（如 `FetchModelsView`、`AiConfigService` 等），不在本分片 4 文件范围内，未改动。
