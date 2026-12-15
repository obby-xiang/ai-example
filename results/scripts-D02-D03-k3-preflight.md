# D02 / D03 K3.1 Pro 施工前复核

## 0. 复核性质与证据边界

- 本报告是**静态、只读复核**；未修改生产代码、配置、POM 或质量规则，未运行测试、构建、Checkstyle、PMD、服务或脚本，未派生子 agent。所有运行验证均为 `NOT_RUN`。
- 已阅读 `AGENTS.md`、`docs/delivery/development-standards.md`、`backend/pom.xml`、`backend/quality/checkstyle.xml`、`backend/quality/pmd-ruleset.xml`，并定向阅读以下 10 个配置文件：
  1. `backend/src/main/resources/application.yml`
  2. `backend/src/main/resources/application-postgresql.yml`
  3. `backend/src/main/resources/application-cluster.yml`
  4. `backend/src/main/resources/application-local.yml`
  5. `backend/src/main/resources/application-h2tcp.yml`
  6. `backend/src/test/resources/application.properties`
  7. `spike/sp01ab/src/main/resources/application.yml`
  8. `spike/sp01c/src/main/resources/application.yml`
  9. `spike/sp01d/src/main/resources/application.yml`
  10. `spike/sp02/src/main/resources/application.yml`
- **输入缺口**：指定的 `full-standards-audit/briefs/scripts-config/D02.md` 和 `D03.md` 在主仓中不存在，主仓也没有 `full-standards-audit/` 目录。因此本报告不能确认或背书两份简报中的其他条目、拟改 diff 和验证结论。DeepSeek 施工者只能执行下文白名单；如简报稍后补齐，须先复核其是否与本报告一致，不得据缺失简报扩项。

## 1. D02：明确可施工项

### 1.1 只删除三个直接依赖声明，不改变任何版本

对 `backend/src/main` 与 `backend/src/test` 的 Java 包引用定向检索，`org.apache.commons.math3`、`org.apache.commons.text`、`org.apache.commons.digester` 均为 0 命中；三个 artifactId 在仓内 XML/Markdown/YAML/properties 的现行配置命中也只指向 `backend/pom.xml` 自身及历史证据文档。

| 依赖 | 当前位置 | 消费者结论 | 精确施工边界 |
| --- | --- | --- | --- |
| `org.apache.commons:commons-math3` | `backend/pom.xml:113-117` | **无项目源码直接消费者，但有 POI 传递消费者** | 只删除这段直接声明；不得加 exclusion，不得要求 fat jar 中该 jar 消失，不得改 POI |
| `org.apache.commons:commons-text` | `backend/pom.xml:118-122` | 未发现项目源码消费者 | 只删除这段直接声明 |
| `commons-digester:commons-digester` | `backend/pom.xml:133-137` | 未发现项目源码消费者 | 只删除这段直接声明 |

特别纠正：`commons-math3` 不能表述成“全链路无消费者”或“删除后运行期不再存在”。仓内历史依赖审计 `docs/evidence/history-recovery-2026-10-26/wire-tail/entries/024-jszip-版本引用点R-156-zip-链路-b3eb8361-a925.md:115` 明确记录它由 POI 链声明；当前 `backend/pom.xml:143-147` 仍保留 `poi-ooxml`。本项仅消除冗余直接声明，不是移除 POI 所需传递依赖，也不是依赖升级/降级。

### 1.2 Checkstyle 只补两条语义明确的现行规范规则

现状：`backend/quality/checkstyle.xml:7-18` 已有方法长度、圈复杂度、通配/static import 和冗余/未用 import；`backend/quality/pmd-ruleset.xml:7-12` 已有空集合返回与认知复杂度规则。

可在 `checkstyle.xml` 的 `TreeWalker` 内精确增加：

```xml
<module name="NeedBraces"/>
<module name="SingleLineJavadoc">
    <property name="ignoreInlineTags" value="false"/>
</module>
```

边界与理由：

- `NeedBraces` 对应开发规范 §3.3 的判断/循环块显式 `{}`；不得顺便开启允许单行无括号语句的属性。
- `SingleLineJavadoc` 对应禁止 `/** 单行内容 */`；`ignoreInlineTags` 必须显式为 `false`，否则含 inline tag 的单行 Javadoc 可能按组件默认口径被忽略。
- 保留现有 `MethodLength.max=50`、`countEmpty=false`、`CyclomaticComplexity.max=20` 及 PMD 两条规则，不改插件/组件版本，不顺手重排 XML。
- **不得把上述两条规则宣称为已覆盖全部开发规范。** 顺序集合 `getFirst()/getLast()`、布尔方法完整前缀白名单、方法注解计入 50 行等口径并非这两条规则自动覆盖；PMD `CognitiveComplexity` 也不能替代 Checkstyle 圈复杂度。缺少经审查的精确 AST 规则设计时，不得临时编写 XPath/正则/脚本凑门禁。

## 2. D02：禁止项与待裁决项

### 2.1 禁止项

- 禁止改动任何依赖或插件版本，包括但不限于 Spring Boot、Spring AI、POI、Lucene、Commons、Guava、Checkstyle、PMD、JaCoCo；禁止利用 `-D` 覆盖绕过 `spring-ai.version=1.1.7` 的 enforcer 断言。
- 禁止新增、升级、降级或替换依赖；禁止删除 POI、给 POI 加 `commons-math3` exclusion，或把“直接声明清理”扩大成依赖树治理。
- 禁止批量改写既有 Java 源码来迎合新增规则，禁止批量测试/全量测试、E2E、压测或测试文件改写；禁止新增测试夹具来制造规则通过假象。
- 禁止自写 Python/Shell/Node/PowerShell/正则解析器分析或修改源码，禁止 `Edit replace_all`、codemod 和 IDEA `apply_patch`。
- 不得将静态“0 包引用”写成编译、依赖树解析或运行验证通过；后续实际编译和质量命令结果必须另行如实记录。

### 2.2 需保留待用户裁决项

- 是否在本批实现 `getFirst()/getLast()`、布尔方法完整前缀白名单及“注解计入方法 50 行”的精确 AST 规则。现有两个 XML 并未完整覆盖这些口径，且简报缺失，不允许施工者自行发明规则语义。
- 新增规则若暴露存量违规，是否另批清理及清理范围须由用户决定；本批不得自动扩散成全仓源码整改。

## 3. D03：明确可施工项

### 3.1 默认应用日志级别

仅将 `backend/src/main/resources/application.yml:507`：

```yaml
com.example.configmgr: DEBUG
```

改为：

```yaml
com.example.configmgr: INFO
```

保留 `org.springframework.ai: INFO`、`org.hibernate.SQL: WARN` 和 `logging.pattern.level` 不变。理由是把默认 profile 的全项目 DEBUG 收窄为 INFO；这不等于允许业务代码绕开开发规范 §4.1 对显式 DEBUG/TRACE 的级别开关判断。

### 3.2 PostgreSQL 空密码改为绑定期 fail-fast

仅将 `backend/src/main/resources/application-postgresql.yml:21`：

```yaml
password: ${APP_DB_PASSWORD:}
```

改为：

```yaml
password: ${APP_DB_PASSWORD}
```

并把该处注释同步为：URL、用户名、密码均故意不设默认值，漏配任一变量都在配置绑定/占位符解析阶段启动失败。不得改成固定密码、空白字符串或另一环境变量，不得把默认值挪到别的 profile。H2 的空白 `sa` 密码位于默认/local 开发及共享 H2 测试形态，不属于本项，不得联动修改。

### 3.3 三处高置信注释漂移可定点修正

只允许按现行事实改写，不做全文件注释清洗：

1. `backend/src/main/resources/application.yml:27-30`：“只两份（zh / en）”容易与实际的 `messages.properties`、`messages_zh.properties`、`messages_en.properties` 三个物理文件冲突。改为“两种语言（zh / en），另有 `messages.properties` 兜底”，保留后续 fallback 语义。
2. `backend/src/main/resources/application.yml:79`：“只用到普通数据结构（LIST/SET/EXPIRE）”已与同文件 Stream/ZSET 等配置说明及现行实现不符。删除该过时括注，保留“AI 会话及运行状态外置”的当前事实，不列一份易再次漂移的数据结构清单。
3. `backend/src/main/resources/application-postgresql.yml:54-57`：“默认允许远端访问”与 `application.yml:59-64` 的 `web-allow-others: false` 不符。删除该错误理由，仅保留“H2 控制台是 H2 专属入口，postgresql profile 保持关闭”。

若后续获准调整 spike 的 wire/verbose 日志能力，必须同 hunk 更新其“打印请求/响应体/上游 HTTP 细节”等注释；不得留下级别和行为已经变化、注释仍宣称原取证能力的漂移。

## 4. D03：禁止项与需保留待用户裁决项

### 4.1 示例假 key：当前无可直接替换对象，也不得擅自注入

- 上述 10 个配置文件中没有字面量真实 key，也没有字面量 `sk-...` 示例假 key。后端使用 `${AI_API_KEY:${DEEPSEEK_API_KEY:}}`，四个 spike 使用 `${DEEPSEEK_API_KEY}`。
- 不得凭“示例假 key”描述添加 `${DEEPSEEK_API_KEY:任意假值}`。这会把 spike 当前的缺变量绑定失败改成带假凭据运行/请求上游，属于真实失败语义变化，不是注释清理。
- 不得把后端空 key 默认值改成假 key；后端现有“无 provider 仍可启动、AI 调用时真实 503”语义在 `application.yml:98-99` 有明确说明。
- `.github/workflows/ci.yml` 的 `ci-stub-placeholder` 不在上述 10 文件内，且已有注释说明它是 CI 桩占位串；不得借本批扩散修改 CI/nightly/e2e-real。

如简报原意是“新增 spike 示例假 key 默认值”或“删除某个假 key”，须用户给出目标文件和所需缺 key 行为后再施工。

### 4.2 spike 的显式取证 profile 不得一键供应商中立化或批量降级别

以下均为显式激活的 wire/verbose 取证配置，不是后端默认 profile：

- `spike/sp01ab/src/main/resources/application.yml:33-44`
- `spike/sp01c/src/main/resources/application.yml:31-45`
- `spike/sp01d/src/main/resources/application.yml:38-49`

其中 `sp01c` 还含 `spike.evidence-logging: true` 和 `spike.upstream-http: INFO`，所以仅把 DEBUG 改成 INFO 并不能证明原始响应体取证已关闭。是否保留 DEBUG、如何关闭原始请求/响应体日志、是否保留这些证据 profile，会影响 spike 的既定取证能力；简报缺失时不得批量修改，须用户裁决。无论裁决如何，都不得把原始上游响应体、敏感请求体或密钥日志包装成合规证据。

### 4.3 DeepSeek 默认配置全部保留，单列用户裁决

下列配置会影响真实模型地址、模型规格、协议路径或请求体，本批**原样保留，不擅自供应商中立化**：

| 配置 | 位置 | 保留原因 |
| --- | --- | --- |
| `${AI_BASE_URL:https://api.deepseek.com}` | `backend/src/main/resources/application.yml:117`；四个 spike 的对应 `base-url` | 决定真实上游地址 |
| `completions-path: /chat/completions` 及 DeepSeek 无 `/v1` 前缀说明 | `backend/src/main/resources/application.yml:119-121` | 决定真实协议路径，改成通用 `/v1` 会破坏当前 DeepSeek 调用 |
| `${AI_MODEL:deepseek-flash}` | 四个 spike 的 `chat.options.model` | 决定真实模型规格 |
| `${AI_API_KEY:${DEEPSEEK_API_KEY:}}` | `backend/src/main/resources/application.yml:116` | 是现行密钥注入/兼容入口，不是可清理的假 key |
| `seed-request-extra-body: '{"thinking":{"type":"enabled"}}'` 及目标级说明 | `backend/src/main/resources/application.yml:138-140` | 会进入当前 env 种子目标的真实请求扩展 |
| 后端 `${AI_MODEL:}` 空默认值 | `backend/src/main/resources/application.yml:123` | 与 DB/env 为运行时真源的现行装配口径相关，不得自行改成别的模型 |

是否把上述内容改成供应商中立默认值，是独立的产品/真实模型规格变更。须用户明确选择目标 base URL、completions path、默认模型和 thinking 扩展处理策略后另批实施；不得拿开发规范 §6.12 的“通用 OpenAI 协议实现”当作本批静默改默认值的授权。

### 4.4 其他禁止项

- 不修改 `application-cluster.yml`、`application-local.yml`、`application-h2tcp.yml`、`spike/sp02/src/main/resources/application.yml` 的 DeepSeek/Redis/超时/容量值；本批复核未给出其可施工缺陷。
- 不修改 `backend/src/test/resources/application.properties` 的周期、存储和开关值；不得借配置清理批量调整测试语义。
- 不批量替换所有 `DEBUG`、所有 `password:`、所有 `DEEPSEEK_API_KEY` 或所有 DeepSeek 字符串；不碰真实 `scripts/local/model.env`，不读取或写入真实密钥。
- 不新增/升级依赖，不做批量测试、全量测试或 E2E；不在本复核中把静态结论写成运行通过。

## 5. 给 DeepSeek 施工者的执行白名单

1. **D02 POM**：仅删 `backend/pom.xml` 三个依赖块；`commons-math3` 只删直接声明，保留 POI 自然传递依赖。
2. **D02 规则**：仅在 `backend/quality/checkstyle.xml` 增加上述 `NeedBraces` 与 `SingleLineJavadoc(ignoreInlineTags=false)`；PMD 文件本批无需为已存在规则重复添加，其他精确 AST 规则待裁决。
3. **D03 默认日志**：仅改后端默认 `com.example.configmgr` 为 INFO。
4. **D03 PG**：仅移除 `APP_DB_PASSWORD` 的空默认值并同步该处 fail-fast 注释。
5. **D03 注释**：仅修正第 3.3 节三处明确漂移；spike 日志相关注释只能随获准的 spike 日志变更同步改。
6. **明确不动**：所有版本、DeepSeek 默认地址/路径/模型/thinking 配置、spike 缺 key 语义、测试配置值及未列出的配置项。
7. 编辑必须逐文件 Read + Edit、逐 hunk 可审查；提交前仍须遵守主仓实际编译、IDEA Reformat Code、暂存区逐 hunk 审查和 append-only standards ledger 门禁。验证应限制在变更相关的最小编译/静态质量范围，禁止批量测试；任何 `NOT_RUN` 不得写成 PASS。

**结论：上述白名单以外一律停止并留用户裁决，尤其不得擅自供应商中立化，也不得把 `commons-math3` 的“无项目直接引用”误报为“无任何消费者”。**
