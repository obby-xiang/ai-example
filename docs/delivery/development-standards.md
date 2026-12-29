# 统一开发规范与提交审查门禁

> 适用范围：本仓生产代码、非测试脚本、CI 配置和非测试文档。普通单元/E2E、压测、独立验收脚本及测试桩等测试代码不适用本开发规范，包括逐 hunk 规范记录、IDEA Reformat Code、IDEA Inspect Code 和编译等开发规范门禁；不再给测试代码套编码风格、工具库、大括号等规范。开发与审查人员在施工前必须阅读；纳管变更提交前必须对当前暂存区的非测试代码和非测试文档逐 hunk 审查并留下有效记录，测试代码-only 提交无需该记录。
> 记录文件：`docs/delivery/development-standards-review.json`。D6 迁移指南及其 `d6-review.json` 仅作历史参考，正文和已有记录保留；不再作为提交门禁，不要求更新 D6 或新增 D6 审查记录。
> 证据口径：本规范中的“已审查”只表示人工逐 hunk 检查，不表示测试、真实接口或真实 Redis 已验证。测试文档和测试结果仍须真实，不得伪造 PASS、把 `NOT_RUN` 写成通过或降低产品断言；这属于验收证据真实性要求，不把测试代码重新纳入开发规范。

## 1. 基本原则与规格变更

1. 先复用项目已有能力，再新增实现；项目未发布生产，不考虑旧逻辑、旧协议或旧数据兼容，只按当前明确规格实现。不得为了形式统一而重写已经正确且不在本批范围内的代码；该保护不适用于无生产调用或仅测试/夹具/反射/合成入参调用的预留死代码，也不适用于仅转发且无独立业务语义、空值/协议边界、生命周期/所有权、重载默认适配或测试缝价值的单行委托，此类代码按 §2.5 直接删除。
2. 任何新增或升级依赖都必须得到用户明确授权；锁文件中出现不等于获得新依赖授权。
3. 需求、协议、状态语义、用户文案、配置键、数值门槛或本规范发生变化时，必须在当次审查记录的 `specChanges` 中写明变化、原因和影响面；无变化使用空数组。
4. 历史规格、研究稿和证据稿不被静默改写为“当前事实”。需要修正现行口径时，应同步对应规格或决策文档，并在记录中指向该变化。
5. Java 方法行数、Java 方法复杂度、资源管理上限和审查记录是本批变更的硬门槛。发现既有越界 Java 方法时，本批触及的方法应一并收敛；无法收敛必须在理由中写明具体阻塞和后续去向，不得把旧代码存在当作新代码越界的理由。前端不设置单函数 50 行或圈复杂度 20 门槛。
6. **禁止场景拟合与不合理实现**：不得为了适配特定场景、解决特定问题或通过特定用例，采用非常规、不通用、拟合用例、特例硬编码、骚操作、偏离规格、过度设计、绕过检查或掩盖真实问题/性能问题的做法。实现必须基于明确的通用业务语义和既有架构处理同类输入；测试可以构造具体边界，但生产实现不得识别测试话术、任务编号、固定数据或调用来源来特殊放行。不得通过降低断言、跳过验证、隐藏失败、伪造状态、无依据重试或增加旁路逻辑制造表面通过；发现根因不明、性能退化或规格冲突时，必须如实记录并处理，不得以新增复杂度掩盖。
7. 代码文件必须使用 **UTF-8** 编码；缩进必须使用**空格**，禁止使用 Tab 字符。
8. 规格不明确、用户原话与文档冲突或文档之间互相矛盾时，必须停止并询问用户，不得自行选择一种解释继续施工，也不得把 K3 审查建议写成用户裁定；DeepSeek 的盘点、根因分析与施工结论必须经独立 K3 复核后才能作为施工依据。
9. **严格按已定方案与施工步骤执行**：以实现批准并通过独立复核的方案、施工清单和步骤为唯一依据，不得偏离、不得自行发挥、不得夹带清单外改动；方案与规范或用户要求冲突时按第 8 条停止并报告。本规范每一条都必须遵守，不得以“本批特殊”为由豁免或选择性执行。
10. **发现其他违规必须登记整改**：施工或审查中发现其他违反本规范的既有生产代码，必须登记、按第 8 节审查并沿完整调用链验证后整改，不得遗漏；整改只修正违规，禁止借机增加功能或扩大范围。

## 2. 依赖与复用顺序（`dependency-reuse`）

### 2.1 后端

按以下优先级选择实现：

1. **Apache Commons**：优先使用项目已有的 Commons Lang、Commons Collections、Commons IO 等成熟 API。
2. **Guava**：Commons 没有合适能力时使用项目已有 Guava API。
3. **Spring 相关**：前两者没有合适能力时，复用项目当前固定版本的 Spring、Spring AI 等相关公开通用能力，不复制其源码。
4. **其他通用能力**：仅可使用项目已有依赖中成熟、通用的包或框架能力；业务专用、项目内部或供应商特定实现不得冒充通用工具库。
5. **手搓**：只有上述能力确实不满足时才自行实现，并在审查理由中说明已核对的库能力和缺口。

- 对 **String、Collection、Map、数组及项目自有容器/DTO** 的判空、长度/大小、默认值、转换、首尾和相等比较，凡 JDK/语言级现成能力或 Apache Commons、Guava、Spring 等通用组件能够满足，均应优先复用，利用其对 `null`、空值、边界、校验和异常的统一处理，禁止手写同义逻辑，也禁止仅因当前实参看似非空就改用较脆弱的原生写法。框架/库标准 API 与重写契约按其官方语义使用；若其返回集合/Map/数组，仍须遵守 §3.1。默认映射如下（仅生产代码）：

| 场景 | 推荐写法（后端） | 禁止 |
|---|---|---|
| 字符串判空/长度 | `StringUtils.isEmpty`、`isBlank`、`length` | 有适用工具时手写原生同义判断、仅 `s == null` 代替空串/空白判断；把正确 `StringUtils` 调用列为返工项 |
| 集合判空/大小 | `CollectionUtils.isEmpty`、`size` | 有适用工具时直接手写同义判断；把正确 `CollectionUtils` 调用列为返工项 |
| Map 判空/大小 | `MapUtils.isEmpty`、`size` | 有适用工具时直接手写同义判断；把正确 `MapUtils` 调用列为返工项 |
| 数组判空/长度 | `ArrayUtils.isEmpty`、`getLength` | 有适用工具时直接用 `a.length == 0`、`a.length` 替代；把正确 `ArrayUtils.getLength` 列为返工项 |
| 默认值/空值归一 | `ObjectUtils.defaultIfNull`、`StringUtils.defaultString`、`CollectionUtils.emptyIfNull`、`ListUtils.emptyIfNull/defaultIfNull`、`MapUtils.emptyIfNull`、`ArrayUtils.nullToEmpty` | `x == null ? ...`、用共享可变空集合代替空值 |
| 类型转换 | `StringUtils.trimToNull`、`BooleanUtils.toBooleanObject`、`Objects.toString`；需要 `null`/非法值默认值语义时使用 `NumberUtils.toInt/toLong`；需要保留 JDK 严格解析、前导 `+`/Unicode 数字及 `NumberFormatException` 等官方异常语义时直接用 `Long.parseLong`/`Integer.parseInt`/`Double.parseDouble` | 需要默认值语义时裸用 `Integer.parseInt`/`Long.parseLong`/`Double.parseDouble`、`String.valueOf(null)`、裸 `Boolean.parseBoolean`、为严格解析新增仅单行委托的项目工具类 |
| 首尾 | 有序集合 `getFirst()`/`getLast()`；数组用 `ArrayUtils.get` 或显式边界校验 | `get(0)`、`get(size()-1)`、`a[0]`、`a[a.length-1]` |
| 相等/不等 | 相等用 `Objects.equals` 或 `Strings.CS.equals`（对 String 语义相同），不等用 `ObjectUtils.notEqual`，Boolean 三态用 `BooleanUtils`，忽略大小写用 `Strings.CI.equals` | 未判空直接 `equals`、包装类型用 `==`、把 `Objects.equals` 与 `Strings.CS.equals` 互相返工、把 `ObjectUtils.notEqual` 改成 `!Objects.equals` |

- 上表是默认映射。仅当业务明确只区分 `null` 与非 `null`，且公共工具没有对应语义时，才可直接判 `null`，并在审查中说明；不得用直接 `isEmpty()`/`size()`/`length` 代替项目自有容器/DTO 的空值或长度判断。基本类型、枚举常量、Class 对象、明确的引用同一性比较可直接使用 `==`/`!=`，无需逐处说明依据；框架重写契约按官方语义执行并在审查中说明来源。公共工具与语言级 API 都能正确表达时，以语义清晰、空值安全和减少改动为原则；既有正确写法不属于问题，禁止为统一风格或“精简”反复改写。
- **正向方法优先**：前后端生产代码中，对 String、Collection、Map、数组及项目自有容器/DTO 等判断，凡通用库或项目公共工具已经提供覆盖目标语义的正向方法，必须在按官方契约核对重载、`null`、空值和类型语义一致后直接调用正向方法，不得再用 `!` 包裹反向方法表达同一语义，也不得为套规则新增同义正向方法。例如 `!CollectionUtils.isEmpty(x)` 写 `CollectionUtils.isNotEmpty(x)`；`!StringUtils.isBlank(x)` 写 `StringUtils.isNotBlank(x)`；`!StringUtils.isEmpty(x)` 写 `StringUtils.isNotEmpty(x)`；反向的双重否定同样必须改为正向方法：`!CollectionUtils.isNotEmpty(x)` 写 `CollectionUtils.isEmpty(x)`；`!StringUtils.isNotBlank(x)` 写 `StringUtils.isBlank(x)`；`!StringUtils.isNotEmpty(x)` 写 `StringUtils.isEmpty(x)`；Map/Array 同理。`ObjectUtils.notEqual` 就是“不等”语义的正向方法，`!Objects.equals` 同样禁止。只有库没有等价正向方法，或 `!` 作用于整个复合表达式（如 `!(A && B)`）且改写会改变短路或副作用语义时，才可保留 `!`；复合表达式中的单一操作数仍须使用正向方法。本条不改变下述框架/库标准 API 与重写契约豁免，已有正确正向写法不得返工；既有生产代码中的此类否定写法纳入全量规范排查与整改，但不属于“既有正确写法不得返工”的保护范围，整改前后实现逻辑必须一致。
- 框架/库标准 API 与重写契约（如 `Optional.isEmpty()/isPresent()`、`Page.isEmpty()`、`MultipartFile.isEmpty()`、`StringBuilder.length()`）按其官方语义直接使用，不属于本禁令；项目自有容器/DTO 不因名称相似而豁免。若这些 API 返回集合/Map/数组，仍须遵守 §3.1。
- 公共库确无对应能力时，必须先查对应库的官方源码/文档确认缺口，再使用语言或框架的最小标准能力，并在审查中说明；不得另写同名工具类、复制库源码或引入第二套平行工具库。
- 常用公共能力的语义边界必须按官方契约使用，不得为套工具改变语义：`Strings.CS.equals`/`Strings.CI.equals`、`StringUtils.defaultIfBlank/trimToNull`、`NumberUtils.toInt/toLong`、`CollectionUtils.containsAny/containsAll/isEqualCollection`、`MapUtils.getString/getInteger/getObject`、`Objects.equals`/`ObjectUtils.notEqual`。**commons-lang3 3.18 已废弃的 `StringUtils` 重载（`equals`/`equalsIgnoreCase`/`contains`/`startsWith`/`endsWith`/`compare`/`indexOf`/`appendIfMissing`/`removeStart`/`replace`/`replaceOnce` 等）一律改用 `Strings.CS`/`Strings.CI`（仅普通字符串判等也可用 `Objects.equals`），正则替换/删除改用 `RegExUtils`**；迁移映射见 §2.3.2。数值比较使用 `Integer.compare`、`Long.compare`、`Short.compare`、`Byte.compare` 或 `Comparator`，不得使用已废弃的 `NumberUtils.compare`。上述明确列出的非容器标准 API/框架 API（`Optional`、`Page`、`MultipartFile`、`StringBuilder`、`Instant`、`BigDecimal`、`Path`）按其契约直接使用，不强制包装成项目工具；String、Collection、Map、数组及项目自有容器/DTO 不在豁免范围。
- `Optional` 只承载**单个非容器值**（可含 DTO、字符串、数值等）的缺失语义；不得用于集合、Map、数组返回值，也不得用 `Optional` 包装空容器规避空返回规则；其具体使用边界另行规范。
- 空值归一、默认值和包装同样必须复用语义匹配的公共方法，不得手写 `x == null ? empty : x` 等同义分支。例如按实际类型使用 `CollectionUtils.emptyIfNull`、`ListUtils.emptyIfNull`、`ListUtils.defaultIfNull`、`MapUtils.emptyIfNull`、`ArrayUtils.nullToEmpty`、`ObjectUtils.defaultIfNull`；使用前必须核对空实现的可变性、默认值类型和返回契约，不得为套工具方法改变原有语义。
- 对象值与字符串相等比较使用 `Objects.equals(xxx, yyy)`；对 String 也可用 `Strings.CS.equals`，二者语义相同，不得互相返工。不等比较使用 `ObjectUtils.notEqual(xxx, yyy)`，不得重复手写一方判空后再调用 `equals` 的模板逻辑，也不得把 `ObjectUtils.notEqual` 展开成 `!Objects.equals`。基本类型、枚举和明确的引用同一性比较不受此限，不得把值相等与引用相等混用。
- **等号/不等号（`==`/`!=`）边界**：String 值比较禁止使用 `==`/`!=`：相等使用 `Objects.equals` 或 `Strings.CS.equals`，不等使用 `ObjectUtils.notEqual`，忽略大小写比较统一使用 `Strings.CI.equals`；需要忽略大小写的不等语义时对该 API 结果取反，不得使用大小写敏感的 `ObjectUtils.notEqual` 替代（该取反属于上述正向方法优先条款中库无等效正向方法时的允许例外）；不得把 String `!=` 机械改写为 `==` 加 `Objects.equals`（也不得改写为 `!Objects.equals`）；字面量、常量池或 `intern()` 产生的偶发相等不能作为值比较依据。凡包装对象参与值比较，无论另一侧是包装对象还是原始类型，禁止使用 `==`/`!=` 或隐式拆箱，统一使用 `Objects.equals`/`ObjectUtils.notEqual`，避免隐式拆箱与 NPE；Boolean 三态仍按 §3.5 使用 `BooleanUtils`，不因本条改为 `Boolean.TRUE.equals`；BigDecimal 数值比较按 `compareTo`，不得用 `==`/`!=` 或把 `equals` 当数值相等判断。两个原始类型之间允许 `==`/`!=`；不同包装类型（如 `Integer` 与 `Long`）不得把 `Objects.equals` 当作数值相等判断（类型不同返回 `false`），需要跨类型数值比较时按对应 `compare` 或显式转换为同一原始类型后比较处理（不得隐式拆箱使用 `==`/`!=`）。
- **身份、枚举与 Class 比较**：枚举常量、`Class` 对象（含 `==`/`!=`、`getClass() == X.class`、`instanceof`）、`== null`、哨兵、锁/租约、CAS/`AtomicReference` 期望引用、`Cycle`/bucket/代次身份令牌以及明确的引用同一性判断必须使用 `==`/`!=`，不得机械改写成 `Objects.equals`/`ObjectUtils.notEqual`；这些比较不按值相等规则返工。基本类型和框架重写契约按其官方语义保留。
- **比较规则测试口径**：验证 `==`/`!=` 边界的用例必须显式声明两侧操作数类型，字符串使用非 `intern()` 实例、包装类型使用缓存区间外实例（如两个 `Integer.valueOf(128)`），并覆盖包装对象与包装对象、包装对象与原始类型及 `null` 边界；枚举、`Class` 与明确引用身份保留正向 `==`/`!=` 用例，不得以字面量或缓存内实例的相等结果作为合规证据。
- 对象复制、资源与线程池关闭等常见能力同样先查公共库。例如当前 Guava 提供 `MoreExecutors.shutdownAndAwaitTermination` 时，不得另写一套相同关闭流程；库能力不能满足本项目的异常保序或多资源释放要求时，只补缺口，不重复实现已有部分。
- 不得复制库源码、另写同名工具类或引入第二套并行工具库来绕过该顺序。
- 字符串截断、拼接、前后缀、填充、大小写、替换、切分与去空白的专用映射见 §2.3。

### 2.2 前端

- 本节仅适用于前端生产代码；测试代码不新增开发规范负担，测试真实性要求不变。
- 样式优先使用 **Tailwind CSS** 与项目现有组件；数据处理优先使用项目已有 **lodash** 的适配能力，标准 API 更简单且语义完全相同时可用于新代码，但既有正确 lodash 调用不得仅为统一风格或精简而反复改写。
- 判空、大小、默认值、深层读取、集合处理、深拷贝、防抖、分组和排序等，凡 lodash 已有适配能力均应优先使用，复用其对 `null`/`NaN`/装箱值、边界和集合的统一处理，不得手写同义逻辑；只接受原始 string/number/boolean 时可使用语言级 `typeof`，禁止新增 lodash 类型守卫与 `!isObjectLike` 配对复刻 `typeof`。常用语义与反例如下：

| 方法 | 正确语义/用途 | 反例与边界 |
|---|---|---|
| `isEmpty` | 对象无自有可枚举键、数组/字符串/arguments 长度为 0、Map/Set size 为 0 时为 true；`null`/`undefined`、数字、布尔也为 true | 不得用 `isEmpty(0)`、`isEmpty(false)` 判断“有值”；数字/布尔存在性用 `isNil`/`isNumber`/显式比较 |
| `size` | 数组/字符串/arguments 返回 length，Map/Set 返回 size，对象返回自有可枚举键数；`null`/`undefined` 返回 0 | 不得用 `size(number)` 判断存在；不得用 `Object.keys` 手写同义计数 |
| `isNil` | 仅 `null`/`undefined` 为 true | `''`、`0`、`NaN`、`false` 均不是 nil；不得用 `isNil` 判空字符串或空数组 |
| `isString` / `isArray` | `isString` 同时接受原始与装箱 String；`isArray` 对数组为 true | 只接受原始字符串时可用 `typeof x === 'string'`；禁止新增 `isString(x) && !isObjectLike(x)` 配对复刻 `typeof`；两种正确写法不得强制互改；`isString(new String('x'))` 为 true，不要与原始字符串混用 |
| `isNumber` / `isFinite` | `isNumber` 判断 number 类型并包含 `NaN`；`isFinite` 仅对有限原始 number 为 true | 只接受原始 number 时可用 `typeof x === 'number'`；不得用全局 `isFinite` 做类型判断（会强制转数字）；禁止新增与 `!isObjectLike` 配对复刻 `typeof` |
| `isBoolean` | 同时接受原始 `boolean` 或装箱 `Boolean`，不判断真假 | 只接受原始 boolean 时可用 `typeof x === 'boolean'`；不得用 `isBoolean` 代替真假条件；禁止新增配对复刻 `typeof`；禁止装箱 `Boolean` |
| `isPlainObject` | 仅普通对象（`Object` 构造或原型为 `null`）为 true | 数组、Map/Set、类实例、函数为 false；不要用它判断响应式代理、跨 realm 对象或“任意对象” |
| `get` | 按路径安全读取；仅解析结果为 `undefined` 时返回默认值 | `get({a:null}, 'a', 'x')` 返回 `null` 而非 `'x'`；需要 null 也兜底时用 `defaultTo(get(...), x)` |
| `has` | 检查**自有**属性路径 | 不检查继承属性；`has(obj, 'toString')` 为 false；需要继承属性时用 `hasIn` |
| `defaultTo` | 仅 `null`、`undefined`、`NaN` 时返回默认值 | `''`、`0`、`false`、`[]` 会保留；不处理空串/空数组，需用 `isEmpty`/`size` 判断 |
| `first` / `last` | 取首/尾元素；空数组返回 `undefined`；不修改数组 | 不得对不可信数组直接写 `arr[0]`/`arr[arr.length-1]`；首尾前先判空 |
| `map` / `filter` / `find` | 返回新数组，不修改原集合；`find` 无匹配返回 `undefined` | 不得用 `map` 做副作用（用 `forEach`）；不得用 `filter` 代替对象筛选（用 `pickBy`/`omitBy`）；`find` 需要索引时用 `findIndex` |
| `groupBy` | 返回以 iteratee 结果为键的普通对象；键会转字符串 | 数字键顺序不保证插入序；键类型/顺序敏感时用 `Map` 或自行分组 |
| `sortBy` | 稳定排序，返回新数组；iteratee 可为属性、函数或数组；多字段/方向用 `orderBy` | 不做本地化排序；字符串本地化比较需在 iteratee 内用 `localeCompare`；不得用 `sort` 原地修改共享数组 |
| `cloneDeep` | 深拷贝普通对象/数组/Map/Set/Date/RegExp 等 | 不用于函数、DOM、Vue reactive/Proxy 或依赖类私有状态的实例；这些需显式复制或 `toRaw` 后按契约处理 |
| `debounce` | 返回带 `cancel`/`flush` 的函数；支持 leading/trailing | 仅客户端节流，不替代服务端或跨实例协调；组件卸载/切换时必须 `cancel`，不得让迟到回调写回旧状态 |
| `isEqual` | 深度相等比较，用于对象/数组值比较 | 基本类型/引用同一性用 `===`；不得用 `==`；不得用 JSON 字符串化代替深比较 |

- 原始 `boolean` 直接用于 `if`/三元条件；不得写 `=== true`、`Boolean(x)` 或 `new Boolean(x)` 包装。后端装箱 `Boolean` 按 §3.5 的 `BooleanUtils` 三态规则处理；前端避免使用装箱 `Boolean` 对象。
- `map`/`filter`/`find` 的 iteratee 简写（属性名、`matches`、`matchesProperty`）必须核对其真实匹配语义；复杂条件写显式函数。
- 不得用 `arr[0]`、`arr[arr.length-1]`、链式 `obj.a.b.c` 读取来路不明的数据；分别使用 `first`/`last`、`get`/`has`。
- 不得手写 `debounce`/`throttle`、`groupBy`、`sortBy`、`cloneDeep` 等同义实现；lodash 无对应能力时才允许新增有明确业务语义的封装。
- 不得在手写样式与 Tailwind 之间无依据地来回切换。Mermaid、Markdown、表格引擎等专用渲染继续复用现有组件，不因卡片治理另造渲染器。
- 字符串/数组的截断、切分、拼接、填充、大小写与命名风格转换的专用映射见 §2.3。

### 2.3 字符串操作与 Unicode 安全（`string-utils`）

本节适用于前后端**生产代码**。目标不是"看到字符串就套工具"，而是：有语义相同的公共方法时必须复用；公共方法语义与当前行为不一致时，选匹配的那个并在审查中说明；任何替换都不得改变原文本、标记、空值或协议结构。

#### 2.3.1 必须替换的手工写法

| 手工写法（禁止） | 必须替换为 | 原因 |
| --- | --- | --- |
| `s.substring(0, n) + "..."`、`s.length() > n ? s.substring(0, n) + "..." : s` | `StringUtils.abbreviate(s, maxWidth)` / `abbreviate(s, marker, maxWidth)` | 省略号计入 `maxWidth`；手工写法常把总长度算超，且不处理 `null`/边界 |
| `s.substring(0, n)`（只想截断，不加省略号） | `StringUtils.truncate(s, maxWidth)` / `left(s, n)` | 语义明确、越界与 `null` 安全 |
| `String.join(",", list)` | `StringUtils.join(list, ",")` | `String.join` 把 `null` 元素渲染成 `"null"`（容器为 `null` 才 NPE）；`StringUtils.join` 把 `null` 元素渲染为空串 |
| `s.startsWith(p) ? s.substring(p.length()) : s` | `Strings.CS.removeStart(s, p)`（忽略大小写用 `Strings.CI`） | 手写易漏长度判断与前缀为空的情形；`StringUtils.removeStart` 在 3.18 已废弃 |
| `s.endsWith(x) ? s.substring(0, s.length() - x.length()) : s` | `Strings.CS.removeEnd(s, x)`（忽略大小写用 `Strings.CI`） | 同上；`StringUtils.removeEnd` 在 3.18 已废弃 |
| 手写 `if (!s.endsWith(x)) s += x` / `if (!s.startsWith(p)) s = p + s` | `Strings.CS.appendIfMissing` / `Strings.CS.prependIfMissing` / `StringUtils.wrapIfMissing` | `StringUtils.appendIfMissing`/`prependIfMissing` 在 3.18 已废弃；`wrapIfMissing` 未废弃 |
| 手写循环补空格/补零 | `leftPad` / `rightPad` / `center` / `repeat` | 负长度、`null`、padChar 截断语义统一 |
| 手写 `while (Character.isWhitespace(...))` 去空白 | `strip` / `stripStart` / `stripEnd` / `deleteWhitespace` / `normalizeSpace` | 空白定义与连续空白折叠口径统一 |
| 手写首字母大写/小写、逐字符大小写转换 | `capitalize` / `uncapitalize` / `upperCase` / `lowerCase`（需要 locale 时用带 `Locale` 重载） | 避免土耳其语 `i` 等 locale 陷阱 |
| 手写 `indexOf` + `substring` 取分隔符前后/之间 | `substringBefore` / `substringAfter` / `substringBetween` | 未找到、分隔符为 `null`/空串的返回值统一 |
| 手写数组拼接、切分、去前后段 | 前端 `join` / `concat` / `split` / `take*` / `drop*` | lodash 返回新数组，不修改原数组 |

**注意**：`String.replace`/`Strings.CS.replace` 是**字面量**替换；正则替换必须用 `String#replaceAll`/`String#replaceFirst` 或 `RegExUtils.replaceAll`/`replaceFirst`（`StringUtils` 的同名正则版本在 3.18 已废弃并移至 `RegExUtils`），不得把正则传给字面量替换或反之。`StringUtils.split` 与 `String.split` 语义不同：前者把相邻分隔符视为一个并去掉首尾空段，后者保留空段；替换前必须核对当前行为，不得"换个相似方法"改变输出。本节 `join`/拼接规则只适用于业务数据与列表的字符串组装，不适用于固定日志文案；固定日志消息与固定标记必须使用单一字面量（见 §4.1），前端固定 console 标签同样使用单一字面量。

#### 2.3.2 后端 `StringUtils` 语义表

| 方法组 | 用途 | 关键语义与边界 |
| --- | --- | --- |
| `abbreviate(str, maxWidth)`、`abbreviate(str, marker, maxWidth)` | 单侧省略 | `maxWidth` 是**包含省略号的最终长度**；`str == null` 或 `marker == null` 返回原串；`marker == ""` 且 `maxWidth > 0` 时按长度截断（为空且 `maxWidth <= 0` 返回原串）；`marker` 非空时，`maxWidth < marker.length() + 1` 才抛 `IllegalArgumentException`（两参重载默认 `"..."`，即 `maxWidth < 4` 才抛） |
| `abbreviateMiddle(str, middle, maxWidth)` | 保留首尾 | `middle` 计入 `maxWidth`；用于需要同时保留开头与结尾标识的场景 |
| `truncate(str, maxWidth)`、`truncate(str, offset, maxWidth)` | 无省略号截断 | `null → null`；**负 `offset`/`maxWidth` 抛 `IllegalArgumentException`**；非负越界按契约裁剪；不要先 `substring` 再判断长度 |
| `left` / `right` / `mid` | 定长取片段 | `null → null`；长度越界/负数按契约返回可预期结果，不抛越界异常 |
| `substring` / `substringBefore` / `substringAfter` / `substringBetween` | 安全子串/分隔符取段 | `str == null → null`；`substringBefore/After` 未找到返回 `""`，`substringBetween` 未找到返回 `null`；不要手写 `indexOf` 分支 |
| `join(Iterable/array, separator)` | 拼接 | `null` 容器 → `null`；`null` 元素 → `""`；分隔符为 `null` 时按契约视为无分隔 |
| `split(str, separatorChar/String)` | 切分 | `null → null`；空串 → 空数组；**相邻分隔符视为一个**并删除首尾空段——与 `String.split` 不同，替换前核对 |
| `Strings.CS.appendIfMissing` / `Strings.CI.appendIfMissing`、`Strings.CS.prependIfMissing` / `Strings.CI.prependIfMissing`；`StringUtils.wrapIfMissing` | 幂等加前后缀 | `StringUtils.appendIfMissing`/`prependIfMissing` 在 3.18 已废弃，改用 `Strings.CS`（忽略大小写用 `Strings.CI`）；`wrapIfMissing` 未废弃；`null` 输入/后缀按契约；空后缀不重复追加 |
| `Strings.CS.removeStart` / `Strings.CI.removeStart`、`Strings.CS.removeEnd` / `Strings.CI.removeEnd` | 去前后缀 | `StringUtils.removeStart/removeEnd` 在 3.18 已废弃；只在前缀/后缀确实存在时移除；`null` 安全；不得用 `replace` 代替（会替换任意位置） |
| `chomp` / `chop` | 去行尾/去末字符 | `chomp(str)` 只去一个换行（`\n`、`\r`、`\r\n`）；**`chomp(str, separator)` 已废弃，用 `Strings.CS.removeEnd`**；`chop` 删末尾**一个字符**，末尾为 `\r\n` 时成对删除；仍按 UTF-16 code unit，对 emoji/组合字符不安全，用户可见场景禁用 |
| `Strings.CS/CI.replace`、`replaceOnce`；`StringUtils.replaceEach`、`overlay` | 字面量替换/覆盖 | `StringUtils.replace`/`replaceOnce` 在 3.18 已废弃（改用 `Strings.CS/CI`）；`replaceEach`/`overlay` 未废弃；均为字面量，不是正则；`str == null → null`；`search == null` 时返回原串；`replaceEach` 的 search/replacement 数组长度必须一致；`overlay` 的起止越界按契约裁剪 |
| `strip` / `stripStart` / `stripEnd`（含 `stripChars`） | 去空白/指定字符 | 空白按 `Character.isWhitespace`；`deleteWhitespace` 删除全部空白；`normalizeSpace` 先 trim 再把连续空白折叠为一个空格 |
| `leftPad` / `rightPad` / `center` / `repeat` | 填充/重复 | `padChar` 默认空格；`size <= str.length()` 原样返回；`null → null`；负长度不补；`repeat` 的分隔符版本只在段间插入 |
| `upperCase` / `lowerCase` | 大小写 | `null → null`；默认 locale 可能受运行环境影响，协议标识/比较键用 `Locale.ROOT`，用户展示用用户 locale |
| `capitalize` / `uncapitalize` | 首字符大小写 | `null → null`；只处理首字符，不改变其余字符；对组合字符/代理对不保证 grapheme 安全 |

**commons-lang3 3.18 废弃迁移表**（项目 `backend/pom.xml` 锁定 3.18.0；以下 `StringUtils` 重载在 3.18 源码中带 `@Deprecated`，不得继续使用）：

| 已废弃（禁止新增/继续调用） | 官方替代 | 说明 |
| --- | --- | --- |
| `StringUtils.equals` / `equalsIgnoreCase` / `equalsAny` / `equalsAnyIgnoreCase` / `compare` / `compareIgnoreCase` / `contains` / `containsIgnoreCase` / `containsAny` / `containsAnyIgnoreCase` / `startsWith` / `startsWithAny` / `startsWithIgnoreCase` / `endsWith` / `endsWithAny` / `endsWithIgnoreCase` / `indexOf` / `indexOfIgnoreCase` / `lastIndexOf` / `lastIndexOfIgnoreCase` | `Strings.CS` / `Strings.CI` 的同名实例方法 | `CS` 大小写敏感、`CI` 忽略大小写；不得再写 `StringUtils.*IgnoreCase` |
| `StringUtils.appendIfMissing` / `appendIfMissingIgnoreCase` / `prependIfMissing` / `prependIfMissingIgnoreCase` | `Strings.CS/CI.appendIfMissing` / `prependIfMissing` | `wrapIfMissing` 未废弃，仍用 `StringUtils` |
| `StringUtils.remove` / `removeIgnoreCase` / `removeStart` / `removeStartIgnoreCase` / `removeEnd` / `removeEndIgnoreCase` | `Strings.CS/CI` 对应方法 | 只做字面量前后缀/子串移除 |
| `StringUtils.replace` / `replaceIgnoreCase` / `replaceOnce` / `replaceOnceIgnoreCase` | `Strings.CS/CI.replace` / `replaceOnce` | 字面量替换；`replaceEach`/`overlay` 未废弃 |
| `StringUtils.replaceAll` / `replaceFirst` / `removeAll` / `removeFirst` / `removePattern` / `replacePattern` | `RegExUtils` 对应方法（或 `String#replaceAll`/`replaceFirst`） | 正则语义，不能与字面量替换混用 |
| `StringUtils.defaultString(str, nullDefault)` | `Objects.toString(str, nullDefault)` | 单参 `defaultString(str)` 未废弃 |
| `StringUtils.chomp(str, separator)` | `Strings.CS.removeEnd(str, separator)` | 单参 `chomp(str)` 未废弃 |
| `StringUtils.toString(byte[], charsetName)` | `StringUtils.toEncodedString(byte[], Charset)` | 使用官方替代 API；`new String(bytes, Charset)` 为等效写法但非官方迁移映射 |

**未废弃、继续使用 `StringUtils` 的常用项**：`abbreviate`/`abbreviateMiddle`/`truncate`/`left`/`right`/`mid`/`substringBefore/After/Between`/`join`/`split`/`wrapIfMissing`/`replaceEach`/`overlay`/`strip*`/`deleteWhitespace`/`normalizeSpace`/`leftPad`/`rightPad`/`center`/`repeat`/`upperCase`/`lowerCase`/`capitalize`/`uncapitalize`/`isEmpty`/`isBlank`/`defaultIfBlank`/`trimToNull`。**迁移只针对上表废弃项，不得把未废弃方法无意义地改写成 `Strings` 调用**。

#### 2.3.3 前端 lodash 语义表

| 方法组 | 用途 | 关键语义与边界 |
| --- | --- | --- |
| `truncate(string, {length, omission, separator})` | 截断 | `length` **包含 `omission`**（默认 `'...'`，默认 `length=30`）；给了 `separator` 会退到最近分隔符，可能短于 `length`；未给 `separator` 是硬切，可能切断代理对/组合字符——用户可见文本必须再做 grapheme 校验 |
| `take` / `takeRight` / `drop` / `dropRight` | 取/去前后 N 个 | lodash 接受 array-like（字符串也可），但**项目要求先把字符串/array-like 转成数组**再调用；返回**新数组**；`n < 0` 视为 0；不修改原数组 |
| `takeWhile` / `dropWhile` | 按谓词取/去 | 返回新数组；谓词不得有副作用 |
| `join(array, separator=',')` | 拼接 | `null` 数组返回 `''`；元素按 `String()` 规则；不修改原数组 |
| `concat(array, ...values)` | 合并 | 返回新数组；只展开一层；不修改原数组 |
| `split(string, separator, limit)` | 切分 | `limit` 限制段数；分隔符语义按 lodash（字符串或正则），与 Java 不同 |
| `replace(string, pattern, replacement)`；原生 `String.prototype.replaceAll` | 替换 | lodash **只有 `replace`**（只替换**首个**匹配），**没有 `replaceAll`、也没有 `replaceEach`**；全部替换用原生 `String.prototype.replaceAll`（ES2021；项目 tsconfig 为 ES2022，可使用；正则需 `g` 标志）或 `_.replace` + 全局正则；多组替换串行执行或使用项目自有明确函数，不得写成 lodash API |
| `startsWith` / `endsWith` | 前后缀判断 | 大小写敏感；lodash **没有** `removeStart`/`removeEnd`，前端去前后缀只能在 `startsWith`/`endsWith` 判定后 `slice`，并显式校验长度与空值；不得用 `replace` 代替（会替换任意位置） |
| `pad` / `padStart` / `padEnd` | 填充 | `length` 按 UTF-16 code unit；`chars` 会被截断；不保证 grapheme 安全 |
| `trim` / `trimStart` / `trimEnd` | 去空白 | 默认空白按原生 `trim` 定义；可传 `chars`；不要手写正则去空白 |
| `toUpper` / `toLower` | 大小写 | 不感知 locale；土耳其语等场景用 `toLocaleUpperCase`/`Intl`；协议标识统一用默认（非 locale）转换并固定比较口径 |
| `capitalize` / `upperFirst` / `lowerFirst` | 首字母 | `capitalize` = 首字母大写 + 其余小写；只处理首字符，不保证 grapheme 安全 |
| `camelCase` / `kebabCase` / `snakeCase` / `startCase` | 命名风格转换 | 按 lodash 的单词切分规则；只用于标识符/展示标签，不用于保留原文的协议字段；转换前确认原值可逆性要求 |

**前端补充**：`sortBy` 不做本地化排序；需要按用户语言排序时，在 iteratee 内用 `localeCompare` 或 `Intl.Collator.compare`。`toUpper/toLower` 不替代 locale 感知的大小写；`Intl`/`localeCompare` 是专用能力，不要求也不允许用 lodash 重写。

#### 2.3.4 Unicode、emoji 与用户可见字符安全

- **口径分层**：UTF-16 code unit（Java `String.length()` / JS `string.length`）≠ code point（`codePointCount` / `Array.from`）≠ grapheme cluster（用户感知字符）。`StringUtils.truncate/left/mid/chop`、lodash `truncate/pad` 都按 code unit 工作，**公共方法不自动等于用户可见字符安全**。
- **用户可见截断**（标题、摘要、卡片、提示、日志摘要）必须按 grapheme 边界：优先复用项目既有 grapheme 能力；无现成能力时，Java 用 `BreakIterator.getCharacterInstance()`，JS 用 `Intl.Segmenter`，不得手写 high/low surrogate 判断或按 `length-1` 硬切。
- **模型协议截断**：只允许在**解析后的字符串字段**上截断，禁止直接截断序列化后的 JSON/SSE 帧；截断后必须仍是合法 JSON、字段结构不变；按 §7 的降级口径执行，并在 §8 记录（不得把半截 JSON 当完整帧）。
- **Markdown/HTML**：不得在代码围栏、标签、实体中间截断；HTML/XSS 过滤与转义交给 DOMPurify 等专用组件，禁止用字符串工具（`StringUtils`/`Strings`/`RegExUtils`/lodash `replace`）手搓标签过滤。
- **组合字符/emoji**：`e + ́`、ZWJ 家庭 emoji、旗帜、肤色修饰符都不得在中间切开；大小写转换也可能改变 code point 数量，做长度预算时按转换后的结果重新计量。

#### 2.3.5 语义保持与审查要求

- 替换前必须核对：`null` vs `""`、纯空白、末尾分隔符、省略号是否计入长度、大小写/locale、是否保留 Markdown/HTML 标记、是否改变 JSON 结构。
- 公共方法语义与当前行为不一致时（例如 `StringUtils.split` 合并相邻分隔符、`String.split` 保留空段），**选与当前行为一致的那个**，不得为套工具改变输出；确需改变输出，必须在 `specChanges` 写明。
- 审查归属 `dependency-reuse` 域：逐处说明所选方法、`null`/空值语义、是否涉及用户可见截断或协议截断、是否做了 grapheme 校验；测试按项目标准命令和改动范围选择相关方法、类或包批量运行，全量仅在确有必要时执行；不要求逐方法单独调用，不扩大测试代码规范范围。
- **3.18 废弃检查**：本节所有 `StringUtils` 条目以 commons-lang3 **3.18.0** 源码为准；审查时必须先确认是否 `@Deprecated`，废弃项改用 `Strings.CS/CI` 或 `RegExUtils`，不得因“仍能编译”保留废弃调用；未废弃方法（见 §2.3.2 末段）继续用 `StringUtils`，不得无意义改写为 `Strings`。

### 2.4 禁止自写脚本分析或修改源代码

- 禁止编写 Python、Shell、PowerShell、JavaScript 等脚本或内联命令，对源代码进行方法识别、行数统计、圈复杂度计算、语法结构分析、批量替换或自动重构；不得通过正则、字符串切片、括号匹配等方式另造代码解析器。
- 静态分析必须使用经批准的成熟组件及其规则能力。当前 Java 使用 Checkstyle 与 PMD；组件能力不满足项目口径时，应先审查并扩展其 AST 规则，不得退回自写脚本。
- 源代码修改必须通过可逐文件、逐 hunk 审查的正常编辑流程完成。确需自动化重构时，只能使用经审查的成熟 AST 重构工具，不得使用自写脚本直接写入源文件。
- 既有非测试 CI 和构建脚本不得承担上述源代码分析或修改职责；发现此类脚本不得以其结果作为开发验收或审查证据。

### 2.5 禁止废弃引用，废弃代码直接删除

- 禁止使用任何已废弃的方法、类、字段、配置、注解或其他引用，包括 JDK、公共库、框架和项目自建能力；不得因仍可编译、旧逻辑可用或兼容历史行为而继续调用，必须替换为当前推荐能力。
- 已确认废弃的方法、类、字段、配置、分支或其他代码必须直接删除，并同步清理调用方和无效引用，不得继续保留死代码。
- 禁止为废弃代码添加 `@Deprecated`、废弃注释、保留说明或兼容委托，也不得就如何保留废弃代码进行调研。
- 不得以兼容、历史参考或后续可能使用为由保留废弃入口；确需保留的现行公开契约不属于废弃代码，必须具有实际消费者和明确职责。
- 仅转发且无独立业务语义、空值/协议边界、生命周期/所有权、重载默认适配或测试缝价值的单行委托，直接调用目标并删除，不保留旧名桥接；具有上述任一职责的委托属于例外，不得以本条误删。
- 无生产调用、仅被测试/夹具/反射或合成入参调用，或仅以注释声明预留/兼容/未来可能使用的私有方法、字段、参数、重载、分支、常量、UI 状态与动作框架，直接删除；测试直接调用不构成生产消费者，不得以测试保留私有成员。
- 有真实生产消费者且承担公开契约、恢复、多实例、安全或性能职责的扩展点，以及已批准现行设计明确保留的扩展链（如上传交接）属于例外，不得以本条删除。

## 3. Java 与通用代码形态（`java-api-style`）

### 3.1 集合、Map 与数组返回

- 返回集合、Map 或数组的方法不得返回 `null`；无结果返回空集合、空 Map 或空数组（统称空对象）。
- 共享空实现只可用于不可变对象，例如 `List.of()`、`Set.of()`、`Map.of()` 或 `Collections.empty*()`。禁止共享可被调用方修改的空数组或空集合。
- 返回空数组时新建数组，或返回私有共享数组的副本。返回内部数组、集合或 Map 前必须明确可变性契约：需要隔离时 defensive copy；需要只读时返回不可变视图或不可变副本。
- 调用方不得假定返回值可修改。确需可修改返回值时，方法契约必须明确，且不得泄漏可破坏内部状态的共享实例。
- `List.of`、`Set.of`、`Map.of`、`Map.ofEntries` 和 `Map.entry` 创建的是不可变对象：禁止元素、key 或 value 为 `null`，否则抛出 `NullPointerException`；`Set.of` 的重复元素、`Map.of/ofEntries` 的重复 key 会抛出 `IllegalArgumentException`。调用 `add`、`put`、`remove`、`set`、`clear`、迭代器删除等修改操作会抛出 `UnsupportedOperationException`。`Set/Map` 的遍历顺序不得依赖，`List` 虽保持元素顺序但仍不可修改。
- `List.copyOf`、`Set.copyOf`、`Map.copyOf` 返回不可变副本，同样禁止 `null` 元素/key/value；`Set.copyOf` 可从含重复元素的集合中保留任意一个重复项，不得把它当成重复检测器。`Collections.empty*` 是共享不可变空实现，`Collections.unmodifiable*` 是原对象的只读视图而非独立副本，底层对象变化仍可能反映到视图中。
- 不同集合的 `null` 和修改语义不得混淆：`HashMap`/`LinkedHashMap` 允许一个 `null` key 和多个 `null` value；`ConcurrentHashMap`、`Hashtable` 禁止 `null` key/value；`TreeMap` 在自然排序下不接受 `null` key，自定义比较器是否支持必须单独确认；`Arrays.asList` 是定长视图，允许 `null` 和 `set`，但不支持 `add/remove`，且与原数组共享数据。
- 不是自己创建的集合、字典、数组、实体或包装对象，不得默认可修改，也不得在无法确认副作用时直接修改。方法参数、库返回值、JPA/Jackson/Redis 投影、共享缓存和框架对象均按只读处理，除非其契约明确允许修改且不会破坏其他消费者。
- 确需修改外部来源数据时，先核对 `null`、元素类型、重复键值和所有权，再创建自己拥有的可变副本，例如 `new ArrayList<>(source)` 或 `new LinkedHashMap<>(source)`；不得通过修改入参、共享实例或只读视图绕过限制，跨线程共享时还必须使用明确的并发与所有权策略。
- 空集合/Map/数组的归一必须复用 §2.1 的 `emptyIfNull`/`defaultIfNull` 等公共方法，不得手写 `x == null ? empty : x`；`Optional` 仅承载单个非容器值，不用于集合/Map/数组返回（§3.5）。

### 3.2 方法规模与复杂度

本小节仅适用于 Java；前端不设置单函数行数或圈复杂度门槛。

- 单个方法最多 **50 行**：计入方法头、注解和声明，不计注释与空行。超过时按单一职责拆分，不得通过压缩多条语句到一行规避。
- 方法内圈复杂度最多 **20**。审查按方法内决策点计算，循环、条件、分支、`case`、捕获和布尔短路的组合都应计入；嵌套回调、 lambda 和局部类不得用来把复杂度藏到另一层。
- 拆分后保持真实状态与异常语义，不得为了凑行数增加无消费者的抽象层。

### 3.3 命名、集合访问、import 与注释

- 所有 `if/else/for/while/do-while` 等判断或循环控制语句的代码块必须显式使用 `{}`，即使块内只有一条语句、可以与条件写在同一行，也不得省略。禁止 `if (condition) return`、`else return`、`for (...) action()` 等无大括号写法；不得通过无大括号单语句分支规避逻辑审查。该规则适用于 Java、TypeScript、JavaScript、Vue 及其他代码文件。
- 生产代码中，非重写的布尔方法必须使用 `is`、`has`、`can`、`should`、`get`、`contains`、`lock` 之一作为前缀。使用 `get` 或 `lock` 时必须确认语义确为布尔读取或锁状态获取，不得为了迎合名单制造误导名称。重写方法或框架/库契约要求固定名称时（如 `equals`、`compareTo`、接口回调、第三方基类）可保留原名，但必须在审查中说明契约来源和影响面。
- 前端生产代码中，返回布尔值的函数、`computed`、store getter 和工具函数同样使用上述前缀，保持前后端一致；不得使用 `checkX`、`validX`、`enabledX`、`ok` 等无前缀命名。仅重写框架/库契约要求固定名称时例外，并说明契约来源。
- 布尔 getter 改名或新增时，必须检查 JavaBean、Jackson、JSON 字段、Map 序列化、前端类型及持久化投影，避免 `isX`/`getX` 被序列化成不同字段或重复字段。
- JDK 21 顺序集合首尾元素必须使用 `getFirst()` / `getLast()`，禁止 `get(0)`、`get(size() - 1)` 及等价手写索引；调用前仍须使用公共工具方法处理空集合。
- 禁止通配 import，禁止 static import。完全限定名应通过单一明确 import 和可读命名简化；只有类型冲突无法消除时才保留必要的完全限定名。
- Javadoc 必须使用多行块注释，`/**`、正文和 `*/` 分行书写，禁止 `/** 单行内容 */`。普通 `//` 注释不因此禁用，但不得用它规避应写的 Javadoc。
- Javadoc 和注释必须简洁、易懂并描述当前行为。每次修改相关代码时同步刷新注释，删除冗余、过时、重复代码字面含义和开发过程叙述；不得持续叠加历史说明，也不得为精简而删除非显然约束、异常语义或设计依据。

### 3.4 JSON、类型转换与 Lombok

- 对不可变数据载体，能使用 Java `record` 时优先使用 `record`，不得用手写 POJO 重复其标准能力。需要可变 JavaBean、继承、JPA 实体或其他框架明确不适配 `record` 时，优先使用适合的 Lombok 注解，不手写重复代码；不得为迎合该规则破坏框架契约。
- 使用本类名 SLF4J logger 的生产类优先使用 `@Slf4j`；仅当需要自定义 logger 名（如 `Operators`）或存在无法等价的测试缝时才显式声明 logger 并说明理由，且不得改变 logger 名、日志级别或既有输出语义。
- 涉及 JSON 序列化或反序列化的实体，其 JSON 字段名称必须通过 `@JsonProperty` 显式声明并保持稳定；字段、record 组件、构造器参数及属性访问器均不得依赖 Java 字段名或方法名隐式推导。重命名字段、方法或类时不得改变既有 `@JsonProperty` 值，并同步检查重复属性和派生 getter。
- 能够使用项目已有 Lombok 等价实现时，不得手写重复的 getter、setter、构造器、`toString` 或 builder。替换前必须核对访问级别、惰性初始化、继承、Jackson/JPA 和 `toString` 语义。
- 禁止使用 Lombok 自动生成 `equals` / `hashCode`：不得使用 `@EqualsAndHashCode`，也不得使用 `@Data`、`@Value` 等会隐式生成这两个方法的组合注解。业务确实涉及相等性判断时，必须手动覆写 `equals` 和 `hashCode` 并保持二者契约一致；不涉及相等性判断时不得覆写，也不得通过 Lombok 或 IDE 模板额外生成。
- 本条自动生成禁令仅约束 Lombok 及 IDE 模板；Java `record` 的语言级 `equals`/`hashCode` 按组件值比较（同一 record 类型，不是引用身份），record 值比较使用 `equals`/`Objects.equals`，不得用 `==` 代替；数组组件按数组引用比较。需要按数组内容比较时必须显式覆写 `equals` 与 `hashCode` 并保持契约一致；作为身份令牌使用的对象不得改为 record 的值相等语义。
- JSON 序列化和 `toString`（包括 Lombok、record 或其他框架自动生成）不得泄露明文密钥、密码、令牌、私钥、证书、连接串、会话凭据、个人信息或其他敏感信息。敏感字段必须从 JSON 输出中排除，可使用 `@JsonIgnore`；`toString` 默认按白名单输出安全字段，Lombok 使用 `@ToString(onlyExplicitlyIncluded = true)` 配合 `@ToString.Include`，或使用 `@ToString.Exclude` 排除敏感字段。record 自动 `toString` 会包含全部组件，存在敏感组件时必须手动提供安全的 `toString`。
- 不得仅依赖字段命名、全局 Jackson 配置或“不会记录日志”的假设防止泄露；新增或修改实体时必须检查序列化、继承、派生属性和 `toString` 的实际输出面。确需持久化敏感配置时必须经过既有加密边界，不得把明文序列化结果用于 API、日志、异常或排障输出。
- 项目业务数据、用户展示数据及非模型状态的 JSON 序列化统一使用 `com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER` 静态常量。REST 自动响应、SSE、页面 Transcript、会话口子及普通业务状态必须共用该实例；`AiJsonUtils` 是普通工具类，不是 Spring Bean。
- 模型协议数据必须使用 Spring AI 的无损协议口径，以 `ModelOptionsUtils.OBJECT_MAPPER` 为基准，只读使用其派生的 `ObjectReader` / `ObjectWriter`。范围包括模型接口出入参、模型记忆、工具调用参数与结果中的模型协议部分、`reasoningContent`、模型 options / `extraBody`、工具 schema，以及 Redis 中会重新用于模型调用或恢复模型上下文的消息和快照字段。禁止让 `AiJsonUtils` 的 trim、空白转 `null`、数字字符串化、日期格式化或非空省略策略改变模型协议数据。
- 模型 HTTP 请求与响应必须交给 Spring AI 原生 `OpenAiApi` 链路处理，不得由项目手工序列化请求体，也不得把 `ModelOptionsUtils.OBJECT_MAPPER` 强行注册为 Spring Web converter；需要显式处理 `extraBody`、工具 schema 或其他 wire 前 payload 时，才使用上述 Spring AI 只读 reader/writer。
- Redis 使用哪种序列化口径由数据用途决定，不由“是否写入 Redis”决定。模型记忆和恢复数据必须协议无损；用户展示及非模型状态继续使用 `AiJsonUtils`。混合快照按字段划界，不得为换 mapper 重构整个快照；同一份协议数据同时供模型和用户使用时，保存协议无损的 canonical 数据，只在用户出口投影为展示 DTO，禁止双写第二份事实。
- 禁止声明、`@Bean`/`@Primary` 暴露、`@Autowired`/`@Inject`/构造器注入、`@MockBean`/`@MockitoBean` 注入、从 `ApplicationContext` 获取或以任何形式声明/使用 `ObjectMapper` Bean；测试配置同样禁止。必须排除 Spring Boot `JacksonAutoConfiguration` 以及会自建默认 `ObjectMapper` 的自动配置（如 `SpringDataWebAutoConfiguration`）；MVC/SSE 显式绑定 `AiJsonUtils.OBJECT_MAPPER`，其他类不得要求该 Bean。
- 除 `AiJsonUtils.createMapper()` 中的唯一创建外，禁止 `new ObjectMapper()`、`ObjectMapper.copy()`、`JsonMapper.builder()` 或任何其他方式创建/派生 `ObjectMapper` 实例。`ObjectMapperCustomizers.createCustomizer()` 只用于配置这个项目展示实例，不得用于创建第二个实例。Spring AI mapper 仅允许只读复用既有实例及派生不可变 reader/writer，禁止 `configure()`、重新注册模块或其他运行期修改。
- `long` / `Long`、日期时间、字符串 trim、空白转 `null` 及 `NON_NULL` 的项目定制规则只适用于 `AiJsonUtils` 负责的用户展示和业务数据。模型协议数据保持 Spring AI 原始类型和值语义；用户出口需要 Long 十进制字符串时，通过展示投影完成，不得污染 canonical 模型数据。
- 项目未上线，不保留仅为旧 number、旧协议或旧兼容逻辑准备的第二套 JSON 实现、兼容分支或 canonical writer；发现后应直接删除。模型协议与项目展示两类既有 mapper 的按用途使用不属于旧数据兼容或双写。
- canonical 指纹等需要稳定键序的场景，必须按数据归属从对应既有 mapper 派生只读 writer，并显式启用 `SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS`；不得为此创建第三个 mapper。模型协议指纹使用 Spring AI 口径，业务/展示指纹使用 `AiJsonUtils` 口径。
- 对可能存在跨语言精度丢失或格式歧义的其他数值、日期时间、枚举、二进制及自定义值类型，也必须按模型协议或用户展示边界显式评估并固定 JSON 格式和转换器；新增或修改转换器时须同时覆盖序列化和反序列化方向及 `null`、空串、空白、非法值和边界值语义。模型协议侧必须通过真实往返单点证明正文、metadata、工具调用、思考内容和数值类型没有变形。
- JSON 字面量 null、字段缺失与空对象/空 Map 是不同语义；不得用 emptyIfNull/defaultIfNull 等归一工具把它们伪造成合法空对象。无效 JSON、类型不符或必填字段缺失不得作为空 Map 继续参与业务判断或后续请求，应按当前边界失败关闭；已有明确展示降级契约的，降级结果不得进入业务事实或后续请求。

### 3.5 可空值、包装类型与 Boolean

- 对可能为 `null` 的参数、返回值、字段、集合元素、Map 值、反序列化结果和外部调用结果，必须在使用前进行判空或采用具有明确空值语义的安全 API，避免空指针异常；不得仅凭调用惯例、字段名称或历史数据推断非空。
- 外部输入、数据库记录、模型返回和 Redis 数据中的业务必填字段（包括 name/id）必须先校验存在、非空白及必需格式；缺失、空白或非法时按当前输入边界失败关闭，不得流入后续请求、业务事实或持久化。对可空字段及其集合/Map，必须先完成空值判断再调用 contains/get/put 等成员方法；不得直接解引用可空容器，也不得以默认值掩盖必填字段缺失。
- Null 性注解只能使用 Spring 的 `@NonNull` / `@Nullable`，禁止使用 Lombok、JetBrains、JSpecify、SpotBugs 等其他组件的 Null 性注解，也不得新增另一套注解依赖。已确认非空的参数、返回值、字段和 record 组件应使用 Spring `@NonNull` 显式标记；注解不能替代外部输入、持久化数据和反序列化边界的实际校验。
- 对已经具有明确 Spring `@NonNull` 契约的内部参数，调用方不得传 `null`，被调方法内部不再重复添加仅校验该契约的冗余分支、异常或默认值包装；不得为保留重复校验而省略必要注解。外部输入、HTTP/RPC、持久化、反序列化、框架反射及不受项目约束的第三方调用边界仍须按实际风险校验，契约不稳定或调用链尚未核实前不得删除现有防护。精简目标是消除重复而非削弱校验，每处删除都必须核对完整调用链和失败语义。
- 基本类型与包装类型之间发生拆箱、比较、算术、条件判断或方法引用时，必须先处理包装类型为 `null` 的场景；凡包装对象参与值比较（无论另一侧是包装对象还是原始类型）禁止使用 `==`/`!=` 或隐式拆箱，统一使用 `Objects.equals`/`ObjectUtils.notEqual`（Boolean 三态按 §3.5 使用 `BooleanUtils`，BigDecimal 按 `compareTo`），避免隐式拆箱与 NPE；String、包装对象、原始类型、枚举、Class 与引用身份的 `==`/`!=` 完整边界见 §2.1。
- `Boolean` 三态不得直接用于 `if`、三元表达式或其他布尔条件，必须按 `null` 语义使用 Apache Commons Lang `BooleanUtils`：`isTrue`/`isFalse` 只匹配对应布尔值；`isNotTrue`/`isNotFalse` **包含 `null`**（即 `isNotTrue(null)=true`、`isNotFalse(null)=true`）；需要默认值时用 `toBooleanDefaultIfNull`；外部 String/int 转 `Boolean` 且需保留未知 `null` 时用 `toBooleanObject`，已有 `Boolean` 直接传递；`negate`、`and`/`or`/`xor` 按语义使用，基本 `boolean` 比较可用 `BooleanUtils.compare`，三态比较用 `Boolean.compare` 或显式 `Comparator` 空值规则。
- 为统一三态写法，禁止 `Boolean.TRUE.equals(...)`/`Boolean.FALSE.equals(...)`（并非这些写法本身有语义缺陷）；禁止未经判空的 `booleanValue()`、包装 `Boolean` 用 `==`、裸 `Boolean.parseBoolean`，以及把未知 `null` 静默伪造成确定 false/true；基本 `boolean` 本身不存在 `null`，不需要包装工具或空值分支。
- 基本类型本身不可能为 `null`，不得增加无意义的判空；将包装类型转换为基本类型前必须完成空值归一或显式拒绝，且不得把未知状态静默伪造成确定事实。
- `Optional` 只承载**单个非容器值**（可含 DTO、字符串、数值等）的缺失语义，不得用于集合、Map、数组返回值，也不得用 `Optional` 包装空容器规避 §3.1 的空返回规则；`Optional` 的判空使用 `isPresent`/`isEmpty`，不得与 `null` 混用。其字段、参数和返回值的完整使用边界另行规范。

## 4. 日志、异常与对外错误（`logging-exception-safety`）

### 4.1 日志

- **生产代码中，所有 `catch` 必须处理异常**：记录 WARN 及以上（`warn`/`error`，框架支持 `fatal` 时可用 `fatal`）并保留 `Throwable` 与上下文；仅当立即重新抛出/包装且**上层统一记录同样为 WARN 及以上并保留 `Throwable` 与上下文**时，才可不在本层重复记录，否则本层必须记录；禁止空 `catch`、只写注释、只返回默认值/空集合而不记录。确因业务语义可忽略时，必须记录 WARN 及依据，未知结局不得静默。
- 限流仅适用于固定周期、逐帧/逐写、轮询/探针、有界重试等确可能高频的路径；偶发请求、工具、轮次、启动和普通 `catch` 直接输出，不套限流。限流只允许统一的布尔放行判断或有界去重，正文仍由原 SLF4J logger/console 输出；禁止首末补发、抑制计数、窗口摘要、timer/Flusher、独立输出/聚合类，以及保存异常或完整消息。每次实际放行的日志必须携带固定未知结局标记（如 `further occurrences may be suppressed`）；固定标记本身即满足未知结局标记要求，不要求首末次或计数，也不得借限流掩盖持续失败或未知状态。
- 固定日志消息与固定标记必须是单一字面量，直接写入原字面量；禁止用 `+`、`String.format`、`String.join`、`StringUtils.join` 或其他组合模板构造固定文案，动态参数只使用 SLF4J `{}` 占位符。日志字符串不受方法行宽或格式化换行限制，禁止为行宽把一条日志拆成多段/多条或拆开固定标记；昂贵参数求值放在级别开关内。§2.3 的 `join` 规则只适用于业务数据/列表，不适用于固定日志文案；前端固定 console 标签同样使用单一字面量。日志级别必须与事件严重性匹配，禁止用 `INFO` 记录异常；`ERROR` 仅用于异常/故障或经说明的特例，不得把正常业务分支默认记为 `ERROR`。
- 异常原因必须可追踪：包装时保留 `cause`，记录时 `Throwable` 作为最后参数并带业务标识/操作/状态等上下文；不得只记录 message、异常类名或截断堆栈。日志不得包含密钥、令牌、密码、个人信息、原始上游响应体、敏感请求体或内部地址。
- 日志限流是否启用必须依据 logger **实际生效的配置级别**，而不是单条日志调用的级别。配置级别低于 `INFO`（即 `DEBUG`/`TRACE`）时不得启用限流，`DEBUG`/`TRACE` 逐条直出且不读取限流时钟、不建立限流状态，保证诊断日志完整；只有实际生效级别为 `INFO` 及以上时才允许按上一条限流，且不得用单条 `DEBUG`/`TRACE` 调用在配置 `INFO` 及以上时反向绕过本规则。限流不得削弱敏感信息保护、异常可观测和禁止掩盖错误的既有要求，并保持原级别、参数顺序与 `Throwable` 末参。前端日志默认及显式 `dedupe:false` 直接输出，仅高频路径可显式 `dedupe:true`，并保留脱敏投影。
- `DEBUG`、`TRACE` 日志必须先做对应级别开关判断。字符串拼接、序列化、大集合计算、远程读取等昂贵参数也必须在开关内求值，不能只依赖日志框架占位符惰性。
- 禁止在日志中打印实体的 JSON 序列化结果，禁止在日志参数、字符串拼接或惰性 Supplier 中对实体、record、DTO、领域对象等调用 `writeValueAsString`、`toJson`、`toJSONString` 或同类序列化方法，避免序列化耗时、异常和敏感信息泄露影响业务。该禁令适用于所有日志级别，即使已判断 DEBUG/TRACE 开关也不得序列化实体。
- 排障日志只输出明确白名单内的安全标量、业务标识、状态、数量和长度等摘要，使用简单的键值形式；不得先序列化整个实体再脱敏，也不得以 `toString` 变相输出完整实体。
- 日志与异常技术消息使用英文硬编码；面向用户的业务文案走安全业务码和 i18n，不把中文技术异常硬编码进日志。
- 记录异常时，异常对象必须作为最后一个 `Throwable` 参数传入，保留堆栈和因果链；不得只记录 `e.getMessage()` 替代异常对象。
- 日志不得写入原始上游响应体、敏感请求体、密钥、令牌、服务器内部地址或个人信息。
- 审查启动、运行和验证日志中的 `WARN`/`ERROR` 与异常堆栈时，必须分析其触发路径是否属于正常业务流程。正常业务流程通常不应产生报错日志；确有正常流程需要记录 `ERROR` 的特例，必须单独说明业务依据、触发场景和审查结论，不得仅因错误可复现、在预期内或不阻断流程就默认为正常。无法解释的按问题处理，与 `verification-review`（§8 第 6 条）的日志验收要求一致。

### 4.2 异常与响应

- 禁止把 `getMessage()`、异常类名、堆栈或上游原始错误直接返回前端。对外使用稳定、安全的业务码和通用 i18n 文案。
- 安全业务码或 i18n 例外必须由审查人员逐条确认：只含已批准的业务动态字段，不含服务器、路径、SQL、Redis 键、内部类名和原始异常。
- API 响应、验证报告、审查报告和证据附件不得保存原始异常体或原始响应体；确需排障样本时，只保留脱敏、白名单化且有界的数据。
- 可预期的业务结果（校验失败、未找到、业务拒绝、容量不足、合法空结果）优先用返回值、状态或结果类型表达；异常只用于异常或故障路径，不得用异常驱动正常业务分支、把异常当控制流或把可预期结果包装成异常。
- 当前请求或当前调用所依赖的数据无效时必须失败关闭，不得跳过该记录、默认空值或继续发起下游请求。后台批量对账、恢复和清理对相互独立记录必须逐条校验、逐条隔离：单条历史坏记录应记录明确失败、原因及可追踪标识后继续处理其它记录，不得因单条坏记录使整批失败；批结果必须分别报告成功、失败和隔离项，禁止把被隔离项写成成功。存在显式顺序、事务或共享原子状态依赖的记录不得伪作独立项；必须按依赖关系失败关闭并保证可恢复。
- 降级必须呈现真实结果。不能把异常吞成空成功、伪造完成或把未确认状态改成确定成功。

## 5. ToC 设计、交互与渲染（`toc-interaction`）

### 5.1 文案与恢复

- 面向终端用户的交互必须简单易懂，优先静默恢复和原地收口；只有确需用户决策或人工核对时才提示。
- 禁止出现技术、开发、测试话术，包括但不限于 runId、toolCallId、回灌、帧、桩、测试环境、服务器、Redis、异常类名和本地路径。
- 不暴露服务器信息、敏感配置或原始标识。业务名称、字段和结果使用后端提供的动态业务字段，不在前端硬编码某业务专属标签。
- 通用文案使用 i18n 键和参数化插值；新增或变化字段同步中英文及降级文案，不在模板中拼接不可翻译句子。
- 不做“操作成功”“可以继续”等无行动价值提示，不把“已批准·等待执行”等多个事实压成复合状态。自动核对期间保持静默，核对后显示真实单一状态。
- 成功且结果已在页面可见的导航、恢复、刷新和原地收口默认静默；用户明确要求打开或恢复时最多给一句业务确认。成功文案不得描述“页面已就绪、任务已绑定、详情已加载、会话号、页签镜像”等内部过程。

### 5.2 卡片与滚动

- 正式业务卡片卡头始终单行：图标、标题、可选副标题、状态和折叠控件按统一顺序排列；窄屏先隐藏副标题，不换行。
- 状态图标、状态色和状态文本使用统一映射，并提供可访问名称；不得用图标制造与真实状态不一致的复合含义。
- 卡体按内容类型分级限高。每张正式卡片最多一个纵向滚动区，卡头与主要操作留在滚动区外；表格必要的横向滚动不额外制造纵向滚动。
- 块级、卡头、卡体和内层间距统一归口，禁止外层 margin、内层 padding 和相邻块间距重复叠加。
- Mermaid 与纯 Markdown 不套业务卡片体系，不破坏其围栏闭合后渲染、源码降级、缩放、复制和现有滚动行为；样式修改必须检查防误伤。
- 思考段展开后使用各卡独立的卡内滚动：流式时贴底跟随，用户上滚暂停，回到底部附近恢复，完成后重新展开从顶部开始；不得驱动主消息列表或输入区。思考中仅标题文字复用现有呼吸动画，图标保持静态；完成后移除标题呼吸，不新增 keyframes。所有非 null 计时统一 `Math.max(1, Math.ceil(elapsed / 1000))`（0ms→1、1ms→1、1000ms→1、1001ms→2），live/completed 均不显示 0 秒，只保留现有计时文案键。
- 下拉、气泡和弹层必须限制在当前视口内，支持边缘翻转或内部滚动，不得被卡体或 dialog 裁剪，也不得撑高卡片；原生 modal dialog 的弹层必须传送到该 dialog 顶层内的容器，不得传送到其 backdrop 之后的 body。

### 5.3 选择、空结果与摘要

- 配置项在用户未指定且选择尚未初始化时默认全选；用户明确指定时只选指定项，明确清空后保持空集。默认全选本身不等于用户已初始化选择，刷新恢复不得把显式空集重新变成默认全选。已持久化草稿选择（含显式空）优先于页面或工作区的瞬时编辑，后者不得覆盖。
- 合法筛选或查询得到 0 行是成功终态：生成只有表头的结果文件，任务与作业保持成功，实际行数记为 0；只有读取、解析或执行失败才进入错误通道。
- 创建摘要只按固定 schema 做展示解析，不得借展示解析新增业务校验、阻断操作、影响后续卡或回写权威字段。配置项缺失、`null`、空数组或不可解析时统一显示“暂未确定 / Not determined”，绝不推断“全部配置项”；非空时按实际顺序显示“编码（名称）”，名称缺失只显示编码；条件不可解析同样显示“暂未确定”。展示文案不得写入预检 target 或 reportHash。
- AI 导出的固定筛选与选择卡只按当前固定 schema 实现；不得以“交互减法/通用化”为名回扩为通用筛选、通用表单或第二套状态机。上传交接与在线工作簿未列入本批，不得顺带实现、扩展或宣称已覆盖。
- 选择类表单提交时冻结当次表格的全部定义展示行及选择状态，已决卡只读该快照，不实时反查定义；快照仅作展示元数据，不改变实际选择字段语义，也不得写入 target 或 reportHash。

### 5.4 AI 对话通用实现与反特判

- AI 对话的意图表达和工具选择必须依赖模型结构化工具调用、明确 schema、真实业务状态和通用解析规则。禁止在生产代码中通过精确文本、关键字、词表、正则、相似句式、示例值、模型措辞或其他文本匹配方式识别用户意图、选择工具、路由业务场景或决定流程分支。
- 禁止按测试提示词、测试名称、期望回答、示例任务号、配置编码、计税单元值或其他夹具特征增加生产分支；禁止为了通过某个测试而硬编码结果、放宽校验、改变状态或制造成功。相同业务语义的不同表达必须走同一通用实现，无法通用解决时使用正常澄清或选择卡，不得添加场景特判。
- 模型可见文本不得把编码位数、字符串形态或具体示例值写成通用识别依据、允许值清单或路由条件。配置定义编码只能来自用户或现有可信上下文已经明确其为配置定义编码的事实；示例只用于说明语义，不得反向限定真实输入或成为匹配规则。
- 实现必须遵循项目现有常规链路并控制在明确需求范围内。禁止新增并行意图识别器、第二套路由或状态机、隐藏回退、旁路协议、额外存储、特殊延时或轮询、针对特定时序的补丁，以及其他只为绕过问题或拟合场景的非常规实现。
- 正常协议解析、JSON/schema 校验、安全过滤、输入净化和结构化枚举校验可以使用精确或正则匹配，但必须服务于通用格式或安全约束，不得借此推断用户意图、识别测试场景或改变特定业务话语的结局。
- 测试必须验证行为类别、通用规则和不变量，并包含未在实现中出现的同类表达及负例；不得反向要求生产代码复现测试中的固定自然语言。审查发现特判、拟合测试、过度实现或非常规绕过时必须退回，不得以单点测试通过作为接受理由。

## 6. API、SSE、Redis、并发与状态机（`protocol-redis-concurrency`）

### 6.1 协议与状态

- API、SSE 和历史数据只遵循当前明确规格，不承担旧版本兼容。协议字段、类型和必填性变化必须明确记录并同步前后端实现与测试；不要求旧数据迁移、双读或兼容读取。
- 取消、确认、回灌、重试和恢复必须幂等；重复请求接受已有真实终局或返回可判定结果，迟到帧和旧代次不得复活或覆盖新状态。
- 状态只来自真实执行、存储或权威对账结果。禁止伪造进度、成功、取消、提交、清理或校验结果；未知必须保持未知并给出真实人工出口。
- pre 与 post 结果分别承载，post 不得被 pre 的旧结果覆盖，pre 也不得被用来冒充 post 执行成功。状态迁移遵守终态吸收、代次和 fence 约束。
- 预检例外只能依据服务端持久化 pending 的精确宿主身份判定，并同时核对 run、toolCallId、工具名、kind 和目标任务；不得信任客户端步骤字符串或仅凭 ID 前缀放行。例外不得跳过其他预检，作业未真实创建前不得提前写成已启动或已进入执行步骤。

### 6.2 Redis 与清理

- 禁止无界 `KEYS`、无界 `SCAN` 和无界批量读取。SCAN 必须有游标续页、单页上限、总次数或总量上限及终止条件。
- pipeline 必须有批大小、总数据量和错误处理边界；Cluster 多键操作保持同槽，不把 pipeline 当作跨键事务。
- Redis 中的所有数据都必须有与实际业务生命周期匹配的失效时间，**7 天只是绝对上限，不是默认值、目标值或统一配置值**，禁止永久存储、`PERSIST` 或无过期策略的写入。基本不应有数据需要达到 7 天；必须根据访问频率、刷新周期、锁持有时间、会话生命周期、任务恢复窗口、数据体积和回收成本选择更短的合理时限，并说明依据，不得为了省事直接填 7 天。
- 活跃数据只能通过真实活动续期，续期时长同样按场景设置，不得借续期变相永久保存；终态、锁、缓存、索引、台账、临时键和会话数据均须明确回收期限。写入后必须能核验 TTL，不得以键类型或后台任务清理替代过期约束，也不得把既有较长配置无评估地延长到上限。
- AI 对话数据采用 **24 小时滑动过期**：以最后一次真实用户活动为起点计算 24 小时，用户继续对话、查询该对话历史、确认或执行其他会话内操作后，必须将该对话全部关联数据的失效时间重新刷新为 24 小时，刷新次数不限，不得使用 7 天作为对话数据目标 TTL。
- **口子与内容分档（R1，2026-12-08）**：会话锚点 `ai:session:<t>:<u>:<sid>` 是**口子**，有效期 = 最后一次真实活动起 **24 小时**；其余会话内容（transcript、记忆、上下文、帧/序号、run 快照/待决/台账、表单、草案、索引、客户端请求映射、结算观测、`ai:xtrim`、持久取消事实）使用**内容 TTL = 口子有效 TTL + 固定 2 小时宽限（默认 26 小时）**。宽限固定、不新增配置键；内容只在真实活动时按内容 TTL 整额续期，**口子必须在全部内容与索引续期成功之后最后续**，失败不得单独延长口子。
- 对话 TTL 刷新必须覆盖该会话现有 transcript、run（**含终态**）、事件帧、上下文、表单、待处理状态、索引和关联缓存，通过有界索引和同槽批量机制执行，不得无界 SCAN，不得复活已删除或已到期的数据。一次真实活动在节流窗口内由唯一 owner 走完现有游标（run 页 / 表单页 / 暂存页），**每成功一页才推进游标**；失败页不推进，且只按 owner 原子释放本次节流窗，下一次真实活动可立即重试。锁、租约和短期 fence 等安全机制保持各自更短 TTL，不得机械延长为 26 小时；无真实用户活动的后台读取不得冒充用户续期。
- 对话 TTL 刷新必须设置节流，避免高频历史查询、会话操作或多实例并发导致整组键反复写入。节流窗口应明显小于 24 小时并按实际负载配置，窗口内可跳过冗余刷新，窗口到期后的真实用户活动必须能及时续期，不得因节流导致活跃对话过期。
- 多服务实例下不得使用本地内存时间戳、本地 Map、本地锁或单机 RateLimiter 作为对话续期节流依据。必须使用带租户和会话边界的 Redis 节流键及原子操作（例如同槽 `SET NX PX` 或 Lua）协调所有实例，节流键自身也必须有合理短 TTL；随机路由到任意实例时都必须得到一致的节流结果。
- 其他重试、轮询、缓存刷新、通知、定时清理和防抖场景也必须评估重复调用造成的性能放大，并按场景设置节流、去重、退避或抖动；跨实例共享的动作必须使用 Redis/数据库等共享协调机制，只有确属单实例本地的动作才可使用内存节流，不得以客户端防抖代替服务端跨实例控制。
- 清理完成后必须留下可核验证据：真实键或游标前后对照、TTL、索引/游标回收、post 状态和必要的重试记录。不得只以“已调用清理方法”作为清理成功证据。

### 6.3 模型调用资源边界

- 不对模型调用设置总并发上限、全局限额、单实例配额或请求频率控制，不新增限流器、配额器或准入队列；直接聊天、压缩、摘要、KB 与工具内部调用按同一套资源管理规则执行，不按入口分别设限。
- 每次调用必须受有界资源约束并可被停止：HTTP 超时、读超时、重试次数、连接与请求队列均有明确上限；取消、异常和超时都必须释放连接、缓冲、订阅等资源，不得泄漏。
- 慢调用或大量调用不得拖垮业务服务、Redis、数据库或上游；确实无法完成时允许 AI 对话自身失败并如实上报，禁止为此挤占业务资源、伪造成功或通过压测旁路冒充生产能力。

### 6.4 线程池与定时任务池生命周期

- 线程池、定时任务池及其执行器不得声明为静态变量或静态常量，包括 `static final` 的共享池；不得在任何普通方法内创建，包括业务方法、日志或异常分支、回调和局部工厂方法。只能在实例成员变量声明、构造方法或 Spring `@Bean` 声明中创建。
- 线程池变量通常只能赋值一次，实例字段应使用 `final`；确需重新赋值必须具有明确的生命周期原因并同步关闭旧池，不得覆盖后遗留未关闭的执行器。
- 禁止使用 `new Thread` 直接创建线程，包括自定义 ThreadFactory、回调和定时任务。统一使用受管理的线程池、执行器或框架调度能力。
- 禁止继承或覆写线程池、定时任务池及其执行器，包括 `ThreadPoolExecutor`、`ScheduledThreadPoolExecutor`、`ForkJoinPool`、`AbstractExecutorService` 等；不得通过继承或覆写 `execute`、`submit`、`schedule`、`newTaskFor`、`afterExecute` 等方法改变池行为。需要限流、监控或生命周期控制时使用组合委托、框架扩展点或既有组件，不得另造继承体系。
- 线程池和定时任务池必须设置与业务负载匹配且有界的线程数量、队列容量、线程存活时间、拒绝策略和调度周期；禁止无界线程、无界队列、永久存活且无回收策略或不受控的调度频率。核心线程数、最大线程数、队列及超时配置不得在未评估的情况下沿用可能无界的默认值。
- 对象自管的线程池必须随所属对象或 Bean 销毁，使用 `@PreDestroy`、`AutoCloseable` 或等效生命周期入口，根据任务特性选择优雅停止、有限等待、取消剩余任务及必要时强制关闭；中断标记必须正确恢复，不得泄漏线程或让关闭过程无限等待。
- Spring 容器托管的线程池优先复用框架生命周期，不得重复销毁容器负责的执行器；对象只负责释放自身持有的任务、订阅和回调，并核对取消后不再提交新任务。
- 每个执行器只能有一个生命周期 owner：自管池由所属对象关闭；Spring 注入的池由配置层唯一 lifecycle 关闭，业务消费者只取消自身任务、等待在飞任务结束，不关闭或反查底层 executor。显式 lifecycle 管理线程池 Bean 时必须设置 `destroyMethod=""`，lifecycle 通过 `@Qualifier` 注入实际 Bean，禁止工厂方法另建池；`@ConditionalOnMissingBean` 的替代 Bean 保持同一单 owner 规则，不得出现双 owner 或无 owner。
- 同一 lifecycle 管理的多个池共享单调总预算：预算耗尽后，后续池仍以 0 预算完成 shutdown、必要 `shutdownNow` 和终止检查，不按每个池独立超时叠加；总上界必须在审查记录或类注中如实记录，且不得把预算值冒充为实测结论。消费者通过 `@DependsOn` 或等价显式依赖保证先完成自身 `@PreDestroy`/取消/等待，再由 lifecycle 关闭线程池，不得依赖 Bean 声明顺序。
- 需要 `TaskScheduler` 接口能力的场景复用 Spring 既有 `ConcurrentTaskScheduler` 处理 `execute`/`submit`、`Instant`、fixed-rate/fixed-delay、`Trigger`/cron 与 `Future`，不得自写 `Trigger` 适配器或继承、包装线程池。
- 已批准例外：`ContextSummaryClient` 的关闭逻辑保留定制实现——其正常超时路径等满 2 秒后执行 `shutdownNow` 并逐个取消 queued `Future`，与 Guava 半预算强停且不处理 queued `Future` 的语义不同，不得改为通用 Guava 关闭。

### 6.5 多线程安全与上下文传播

- 涉及多线程的共享状态必须明确线程安全和所有权策略，使用不可变对象、线程封闭、并发集合、原子变量、锁或其他适当机制保证安全；不得无保护共享可变 `HashMap`、`HashSet`、`ArrayList`、字段或缓冲对象。
- 使用线程安全类型不代表复合操作天然安全，检查后再执行、读改写、多键一致性和状态迁移仍需通过 `compute`、CAS、锁、代次或其他机制保证原子性；并发集合的 `null` 限制和弱一致迭代语义也必须遵守。
- 线程池、定时任务、`CompletableFuture`、异步回调及其他线程切换场景必须显式传播租户、用户、会话、追踪和业务上下文。优先使用项目现有 TransmittableThreadLocal 与 `RequestContextUtils` 的捕获、包装和恢复能力，在任务提交时捕获，在执行前后恢复并清理，不得依赖普通 ThreadLocal 自动跨线程继承。
- 上下文快照应优先不可变，禁止跨任务共享可变上下文造成租户串扰、数据污染、重复提交或其他副作用；任务取消、异常和完成路径都必须恢复调用方上下文并清理 MDC/身份状态，确保不会泄漏到下一个复用任务。

### 6.6 租户发现与索引

- 禁止调用或臆造外部环境不存在的“获取租户列表”接口，也不得通过全表扫描、遍历全部业务数据或跨租户读取来代替租户发现。
- 确需知道当前系统出现过的租户时，应在经过身份认证的请求拦截或过滤器中记录合法租户身份，并写入项目自有的 Redis 租户索引后再使用；索引必须遵循租户隔离、数据最小化和最长 7 天 TTL，只能由真实活动续期，不得接受伪造身份或向无权用户暴露租户清单。

### 6.7 多服务实例与 Redis Cluster

- 后端禁止使用数据库序列、自增列、序列表、序列函数、存储过程或专用发号表生成序列号、发号或分配代次。需要跨服务实例共享的序号和代次使用 Redis 原子递增、CAS 等既有共享机制；仅局部生效的序号可在对应局部作用域内生成，不得为此访问任何数据库。
- 实现必须在多服务实例与 Redis Cluster 下正确运行，同时不得把这些当作前提：单个 Redis、单个服务实例同样必须可运行。用户请求可能被随机路由到不同实例，不得假设会话亲和、固定实例或连续请求落在同一进程。创建、查询、确认、取消、恢复、重挂、导出和清理等后续请求落到任意实例时都必须可用。
- 不得把进程内 Map、本地锁、ThreadLocal、内存队列、单机调度或本地文件作为跨请求唯一事实源。共享状态必须存入具有租户隔离、最长 7 天 TTL 和明确一致性与恢复策略的 Redis/数据库；本地缓存只能作为可丢弃的性能优化，不得阻止其他实例读取真实状态。
- 跨实例写入、取消、确认和执行必须幂等，使用唯一请求标识、原子操作、CAS、Lua、代次和 fencing 等机制防止重复执行、旧实例覆盖新状态或迟到请求复活终态。实例崩溃、租约过期和接管后必须能够恢复，续租与心跳不得代替终态 fencing。
- Redis Cluster 多键读取、Lua、原子状态迁移和清理必须保证相关键位于同一 slot，必要时使用合法 hash tag；不得把 pipeline 当跨键事务，不得依赖单机 Redis 的跨槽原子性，并正确处理 MOVED/ASK、超时、部分失败和重试。
- 每个请求都必须根据当次认证和权威存储重新建立上下文，不得依赖上一实例遗留的身份或内存状态；多实例定时任务、后台扫描和后台执行必须具备所有权、租约、 heartbeat、fence 和重复执行防护。
- 审查涉及共享状态的改动时，必须核对实例 A 写入后实例 B 查询、确认、取消或恢复的路径，以及 Cluster 同槽、TTL、故障接管和随机路由场景，不得只按单实例或单节点 Redis 推断正确性。
- **服务全生命周期必须纳入设计与审查**：除稳态多实例运行外，必须覆盖首次启动、就绪、正常运行、优雅关闭、进程崩溃、滚动部署、扩缩容、实例替换与回滚。跨请求事实必须在任何单点退出前持久化；不得把进程存活、固定部署顺序、会话亲和或旧实例完成收尾作为正确性的前提。
- **启动必须立即恢复**：服务启动后应立即通过共享协调执行有界孤儿对账，覆盖未完成 run、待消费 pending、终态投递和失效租约等本域事实；不得等待首个固定调度周期或下一次用户动作才发现孤儿。多实例同时启动时必须通过共享 leader/lease 去重，未取得协调权的实例不得重复扫描，恢复执行必须幂等并携带代次/fence。
- **关闭、崩溃与替换必须可接管**：优雅关闭必须停止接收新工作，并在有界时间内停止续期、取消订阅和本地任务、释放本实例持有的租约与资源；不得无限等待，也不得由旧实例在关闭后继续写入。进程崩溃无法优雅清理时，必须依靠持久事实、TTL、代次/fence 由任意新实例接管；旧实例的迟到回调、重试和恢复任务不得覆盖新代次、重复执行、复活终态或丢失帧。
- **滚动部署必须专门验收**：涉及共享状态、恢复、通知、租约或后台任务的改动，必须在真实在飞流程中执行受控滚动，覆盖实例创建、就绪、替换和销毁发生在模型输出、工具执行、用户确认、前端结果回灌及终态投递等阶段的情况。必须记录替换时点、实例身份、租约/代次和恢复证据，证明无永久孤儿、无重复副作用、无终态复活、无帧丢失且等待有界；稳态多实例或重启后单独验证不得替代滚动过程验收。

### 6.8 租户隔离与规模容量

- 不同租户的数据必须严格隔离。业务标识只能假定在租户内唯一，不能假定跨租户唯一；数据库约束、查询条件、Redis key、缓存、锁、幂等键、去重键、任务标识和审计记录必须包含合法租户边界，必要时同时包含用户边界，禁止跨租户去重、覆盖、读取或清理。
- 模型配置与知识库配置按租户隔离：读取、写入、缓存与选择都必须在合法租户边界内完成，禁止跨租户复用 provider、model、KB 索引或缓存条目。
- AI 对话的全部数据（会话、transcript、帧与序号、表单、草案、待决、租约与恢复台账）必须同时带租户与用户边界，禁止跨租户或跨用户读写、覆盖与清理。
- 容量评估按约十几个 Redis 节点（已有几十万至数百万 key）、服务实例动态伸缩最低 20 最高上百进行，不能只计算单实例资源；这些规模只用于容量与资源设计，不是限流依据。线程数、队列、连接数、定时任务、轮询频率、Redis 请求量和后台扫描量必须评估“每实例 × 实例总数 × 租户数”的全局放大，并同时满足数据库与 Redis 的容量上限。
- 禁止按租户或实例无节制创建线程池、定时任务和轮询循环。优先使用共享有界执行器、全局租约、批量处理、事件驱动、指数退避和抖动，避免上百实例重复扫描同一租户；单实例看似很小的线程池或轮询间隔也必须先核算全局总量。
- Redis 键数量、单键大小、SCAN 范围、pipeline 批量、TTL、内存和访问频率必须有界；不得因租户和实例增长产生永久键或无界索引。Cluster hash tag 只用于确需同槽原子操作的键组，不得把全部租户或全部数据集中到少数 slot 形成热点，并避免单租户热点影响其他租户。
- 多租户共享执行器、队列和缓存必须具有公平调度与隔离策略，防止单租户或单实例占满资源；任务调度和清理按实际工作量去重，不得按“租户数 × 实例数”重复执行同一任务。

### 6.9 容器规格与配置固定性

- 项目按每个服务实例固定 **2C4G** 容器规格设计，线程池、定时任务池、连接池、队列、缓存、批量、并发、超时和其他容量配置必须使用经过审查的固定值或固定配置项及其明确上限，不得根据 CPU、内存或容器资源指标动态计算、自动扩缩或调整。
- 项目代码和配置不得读取或依赖 CPU 核数、JVM/系统/容器内存、cgroup 指标或相关环境变量作为任何决策、计算或配置输入。禁止 `Runtime.availableProcessors()`、`maxMemory()/freeMemory()/totalMemory()`、操作系统资源 MXBean 及同类动态容量推导。
- 服务实例数量由部署层动态伸缩（最低 20、最高上百），代码不得读取、推断或以实例数、Redis 节点数作为容量参数或执行分支的依据。
- 不得以“适配机器”“提高利用率”为由引入 CPU/内存关联逻辑；容量只能通过明确的业务负载、全局实例数、租户数、下游限额和有界配置评估，超出容量时使用既有拒绝、背压、退避和降级策略，不得自行改变资源参数。

### 6.10 AI 对话数据库边界

- AI 对话功能只有**模型配置**允许访问数据库。业务任务、作业、配置定义和配置数据仍按各自业务边界处理，但不得被借用来存储 AI 会话或运行数据。
- 除上述明确允许项外，AI 会话及其全部运行数据不得读取、写入、更新、删除或复用任何数据库表，也不得通过 JPA、JdbcTemplate、SQL、仓储、事务、视图或存储过程间接访问数据库。
- 禁止落库的数据包括但不限于：对话正文与历史、思考过程、提示词与上下文摘要、session/run/SSE 帧与序号、工具调用及结果、HITL/表单状态、上下文压缩状态、记忆窗口、租约/fence/取消状态、pending/purge/guard/重试状态、附件索引及恢复台账。即使只保存 ID、哈希、purgeId、状态标记或元数据也同样禁止。
- `ai_setting`、业务任务表、作业表及其他既有表不得被借作 AI 会话状态存储。模型配置只能按既有专用边界访问，不得夹带其他会话状态；AI 对话当前不提供赞/踩反馈，不得新增反馈表、反馈 Redis 键或替代存储/兼容分支。
- 该边界是提交前的**重点审查项**：必须沿实际调用链检查直接和间接数据库访问，尤其警惕以销毁、恢复、去重、审计、故障处理或只写少量元数据为名的隐蔽数据库交互。Redis 数据仍须遵守既有 TTL、容量、多实例和真实活动续期规则，不得借数据库禁令制造永久 Redis 数据或失效后 fail-open。

### 6.11 资源释放与异常保序

- 资源释放本身可能失败，必须确保业务逻辑、日志记录或前一次释放失败不会阻断后续资源释放。文件、流、连接、锁、租约、订阅、线程池、定时任务和上下文清理均适用，不得因 `return`、异常或清理顺序遗漏释放。
- 优先使用 try-with-resources 自动按获取逆序释放并保留抑制异常；手动释放时必须通过嵌套 `try/finally` 或逐项独立保护保证每项释放都会执行，不得在同一个未保护的 `finally` 中顺序调用多个可能抛异常的释放方法。
- 原始业务异常不得被释放异常掩盖。需要手动聚合时保留原始异常为主异常，将后续释放异常作为 `addSuppressed`；记录释放失败时使用有界 WARN/ERROR 且异常对象为最后参数，日志失败也不得阻断其他清理。
- 释放操作应尽量幂等，并核对所有权、代次和 fence，避免重复释放或释放其他实例/租户的资源；中断标记必须恢复，线程池停止、任务取消、连接归还和上下文清理不得互相依赖后才能执行。
- 不得为跳过释放异常而空吞 `catch`，也不得以“关闭通常不会失败”为由省略保护；确无失败语义的框架释放方法必须依据其明确契约使用。

### 6.12 OpenAI 兼容模型服务的通用性

- 当前配置的 DeepSeek 只是可替换的一种模型服务，不是产品协议。实现必须面向 OpenAI 官方接口协议及其标准消息、工具调用、流式响应和错误语义，保证任何符合同一协议范围的服务都可配置使用；不得以供应商、模型、部署名称、Base URL 或专有错误文本作为业务分支条件。
- 请求和响应必须以 OpenAI 官方文档为准（Chat Completions：`https://platform.openai.com/docs/api-reference/chat`，Responses：`https://platform.openai.com/docs/api-reference/responses`）。标准字段、工具调用 ID、消息角色和续轮关系不得因当前供应商能容忍非标准行为而被破坏。
- 禁止针对 DeepSeek 或任何特定供应商做硬编码适配、话术拟合、专有字段无条件注入或专有错误文本匹配。`reasoning_content` 等供应商扩展字段不得被误当作 OpenAI 标准字段并无条件发送给所有服务。
- 确有供应商扩展能力时，只能通过项目既有、供应商中立的配置与能力声明机制显式启用，并保持默认标准协议路径；扩展字段的接收、保存和回传必须有明确契约、兼容边界和失败可观测性，不得污染通用消息模型。新增独立供应商分支仍属禁止事项。
- 模型不可用时按真实协议结果和安全通用错误处理，不得通过忽略 4xx/5xx、吞掉工具调用、伪造成功、静默跳过待处理表单或无限重试掩盖不兼容。验证须分别标明标准协议替身证据与真实供应商证据，单一 DeepSeek 结果不得外推为所有模型服务通过。

### 6.13 架构与性能硬约束（2026-12-12）

- **拓扑中性**：同一套实现必须能在单个 Redis、单个服务实例上运行，也能在 Redis Cluster 与多服务实例上运行；禁止 `isCluster`、`isMultiInstance`、节点数、实例数等拓扑判断和分支，禁止拓扑探测后再选择实现、走单机兜底或降级路径。跨实例共享状态与上下文传播按 §6.5、§6.7 执行；本地内存、锁、文件或 ThreadLocal 不得成为跨请求唯一事实源。
- **服务全生命周期可恢复**：首次启动、优雅关闭、崩溃、滚动部署、扩缩容、替换和回滚均按 §6.7 纳入同一套实现与验收。启动立即经共享协调有界对账，关闭有界释放，崩溃由持久事实、TTL 和 fence 接管；不得以稳态多实例测试替代受控滚动验收，不得产生永久孤儿、重复副作用、终态复活或帧丢失。
- **容量口径**：按约十几个 Redis 节点（已有几十万至数百万 key）、服务实例动态伸缩最低 20 最高上百、同时在线 AI 对话用户通常不超过 10 设计；这些数字只用于容量与资源设计，不是限流依据（§6.8）。
- **不做请求限流或配额**：不设请求频率控制、全局限额、单实例配额，不新增限流器或配额器；模型调用与用户请求都不按配额准入。
- **资源管理有界、可停止、可恢复**：线程池、连接池、队列、定时任务、超时、重试与轮询频率必须有明确上限，拒绝策略与停止/恢复路径必须可实现；单实例资源失控不得拖垮业务服务、Redis、数据库或其他基础设施。AI 对话自身不可用可接受，业务不可用不可接受。
- **禁止的高危操作**：跨槽多键操作或 Lua、`KEYS`/`FLUSHDB`/`FLUSHALL`、无界 `SCAN`、无界 Lua 或无界批量、每实例重复高频任务，以及任何可能导致基础设施不可用的失控读取/写入。
- **租户隔离**：模型配置与知识库配置按租户隔离，读取、写入、缓存、选择均不得跨租户；AI 对话全部数据按租户 + 用户隔离（§6.8）。
- **调度必须共享协调且有界**：定时任务、轮询、清理、对账与后台扫描必须幂等、带代次/fence、经共享协调去重，并使用有界队列与有界批次；容量与频率有明确上限，禁止每个实例重复执行同一无意义工作，禁止按“租户数 × 实例数”放大调度。
- **无旧兼容、无补丁保留**：按 §1.1 与 §6.1，不考虑旧数据、旧协议或旧实现兼容；不得以补丁式分支保留已知坏逻辑，确认废弃后直接删除并按当前明确规格实现。

## 7. Unicode 与流式解析（`unicode-stream-parsing`）

- 字节流使用增量 UTF-8 解码，跨 chunk 保留未完成字节序列；禁止对每个二进制 chunk 独立 `new String(...)` 或等价的重复解码。
- 不在 UTF-16 代理对中间切分，不在组合字符或字素簇中间截断。用户可见截断优先使用字素边界，服务端与前端的长度口径必须明确。
- 分页字段继续以 UTF-16 code unit 计数，具体协议必须明确单位和边界：`RunStore.readToolResult` 对越界或落在字素簇内部的非法中间游标失败关闭；页尾回退到完整字素边界，预算容纳不了下一完整字素时抛 `ConflictException`，禁止返回停滞空页。`KbService.readPage` 仅将非法中间游标向前对齐，合法的 `nextOffset` 不额外前进；页尾同样回退完整字素，单字素软预算保证 `nextOffset` 前进且结果不越出 section 边界；从 0 连续翻页必须可无损重组。
- Excel 工作表名以 31 个 UTF-16 code unit 为预算：先替换非法字符，再取完整字素前缀；结果为空或首字素超出预算时回退 `Sheet1`，不得产生孤立代理、半字素或空名，不加省略号，既有 XML 转义链路不变。
- 只在完整 SSE 事件、完整 JSON/协议帧到达后解析。未闭合围栏、未完成 Mermaid 和不完整 JSON 不得提前当成完整内容。
- 不完整或非法帧按协议真实降级：保留已接收内容、标记截断或失败、允许后续恢复；不得静默丢弃、伪造完成或把半截内容当成功。
- 已解码文本不再二次转码。后端、网络适配层和前端只在一个明确边界完成字节到文本的转换。

## 8. 验证与独立审查（`verification-review`）

1. 静态审查必须明确写“静态审查”，不得冒充实测。没有执行的检查写 `NOT_RUN`，不得写成 `PASS`、`通过`、`已验证` 或绿色结论。
2. 涉及真实接口、SSE、Redis、状态机或清理的变更，验收应读取真实接口结果和真实 Redis 键/TTL/游标/post 状态。静态阅读只能作为施工审查，不能替代这些运行证据。
3. 提交前由审查人员对当前暂存区的纳管文件**逐文件、逐 hunk**检查；独立审查应由非施工者或独立审查上下文完成，不得只复述施工结论。审查记录只覆盖非测试代码和非测试文档；测试代码-only 提交无需记录。测试文档和测试结果仍须真实，不得伪造 PASS 或降低产品断言。
4. 代码修改结束后，必须确保修改相关的非测试代码已由实际编译命令覆盖并编译通过；编译不通过不得提交或推送。不执行测试不等于不编译，静态审查、旧构建产物和其他模块的编译结果均不能替代本次修改的编译证据。审查记录必须写明实际编译命令、覆盖范围和结果；编译错误未清零时不得声称修复完成或启动旧产物冒充当前代码。测试代码不适用该开发规范编译门禁。
5. 纳管代码必须使用 IDEA 能力执行 Reformat Code 格式化；IDEA Inspect Code 及其检查问题处理当前暂缓，不作为提交门禁。不得用人工浏览、其他格式化工具或编译成功代替 IDEA 格式化。审查记录必须写明 IDEA Reformat Code 的实际覆盖文件和结果；格式化导致的后续变化必须重新审查，未执行 Inspect Code 不得写成检查通过。测试代码不适用这些格式化门禁。
6. 前后端服务启动后必须观测启动及运行日志，不能只凭健康检查、端口可访问或进程存活判定服务正常。对报错、告警和异常堆栈必须逐条分析并记录日志位置、时间和分类依据：确认是问题的必须处理并复验闭环；确认不是问题的必须记录摘要、判断依据和备案位置；无法判定的按问题处理，不得忽略、掩饰或只以健康检查通过代替日志验收。
7. 不得通过忽略或吞没异常、异步处理、提前返回、降级、重试、日志采样/限频、状态包装或其他手段掩盖错误、性能问题和未知结局。异常忽略与异步处理本身并非禁止：具有明确业务依据时可以采用，但必须保证错误、延迟、失败、残留和未知状态真实可观测、可记录、可追踪；不得把异步受理冒充执行成功、把日志减少冒充问题消失、把提前返回冒充处理完成或把未确认结果包装成确定成功。
8. 审查以最终暂存内容为准。审查后导致覆盖暂存状态变化的修改、重暂存或文件集合变化都会使指纹失效，必须重新逐 hunk 审查并新增记录。
9. 测试替身、桩和静态门禁只能证明其实际覆盖面；不得外推为真实模型、真实浏览器、真实 Redis Cluster 或多实例验证。
10. 长模型可见文本块（系统提示、规则包、工具描述）必须保持编号连续、段落边界明确，源码缩进不得泄漏为多余缩进或换行。相关测试必须对最终拼接/渲染后的全文做精确断言，覆盖编号顺序、缩进、换行及相邻段边界，禁止只用局部 contains 代替全文契约。

## 9. 提交门禁与记录格式

### 9.1 指纹、append-only 与防复用

- pre-commit 执行敏感信息扫描和 `node scripts/ci/check-d6-sync.mjs --standards` 两道检查。统一规范门禁缺少 Node 或脚本，以及纳管变更缺少有效记录或指纹匹配时均阻断提交；敏感信息逃生口不能豁免它。pre-commit 只接受当前 v4 记录，不允许回退 v3/v2 绕过。
- standards 当前指纹版本为 `development-standards/v4`，只覆盖除 `development-standards-review.json` 自身以外的非测试代码和非测试文档；归档文件进入 covered 与 `files`。每个条目使用无歧义 JSON 元组 `[status, mode, fromPath, path, blob]` 排序后散列；路径取 Git `-z` 原始字符串，standards 禁用 rename detection，以删除加新增表示。
- v3 与 v4 测试路径按原始字符串识别，共享同一排除规则，覆盖 `backend/src/test/`；`frontend/test/`、`frontend/tests/`、`frontend/e2e/` 及前端任意 `__tests__/`；全仓 `*.test.*`、`*.spec.*`；`scripts/verification/`、`scripts/perf/`、`scripts/ci/stub-*`；仓内现有的 `scripts/verify-e2e.ps1`、`scripts/b23l1-dual-instance.ps1`、`scripts/chat-panel-smoke.mjs`、`scripts/redis5-cluster-smoke.sh`、`scripts/m2t2a-smoke.mjs`；以及 `docs/verification/` 测试文档和 `test-results/`、`frontend/test-results/` 测试结果。v2 保持旧的全变更规则。
- 测试代码-only 或测试文档/结果-only 提交没有 covered 变更，无需 standards 记录，应与真正无暂存变更区分。混合提交的指纹和 `files` 只纳入非测试代码、非测试 CI/构建脚本及非测试文档，测试变更不进入记录。
- 审查记录必须在同一提交**仅追加**。当前文件只允许一个 `reviewedAt` 日期，且必须晚于最后一个归档日期。父逻辑历史（按 `archiveIndex` 顺序展开归档 reviews 再接父当前 reviews）必须是当前逻辑历史（当前归档 reviews 接当前 reviews）的严格前缀，历史条目不得删除、修改或重排。
- 父逻辑历史中已经出现过的 fingerprint 不得再次使用，即使修改理由、时间或其他字段也不视为新记录；归档内部、归档之间、当前已有记录也不得重复 fingerprint。审查后导致覆盖暂存状态变化的修改必须重新审查并生成新指纹。
- 当前和父 ledger 的 `reviews` 都必须存在且为数组，缺失或非数组均为 `rc=2`；`archiveIndex` 存在时必须是数组，否则同为结构错误。父 ledger 只有经 Git 树读取确认不存在时才按空历史处理；pre-commit 的 unborn HEAD 单独视为 `parentReviewText=null`，其他 Git 错误、非法 JSON、版本或结构不符均失败关闭。

### 9.2 merge 与 CI 范围

- CI 使用 `--standards --base <base> --head <head>` 验证范围内的**所有引入提交**，包括普通提交和 merge，不无条件跳过 merge，也不依赖修改分支保护。
- CI 逐提交按版本选择：当前或父 ledger 任一侧存在 `archiveIndex` 时只按 v4 复核，v4 命中后即使记录无效、指纹复用或历史错误也不得降级；两侧都无 `archiveIndex` 时直接按 v3 复核，v3 无匹配时回退 `development-standards/v2` 的全变更指纹和旧 `files` 规则。不得先执行 v4 单日校验再回退。测试代码-only 历史提交在 v3/v4 无 covered 变更时自然通过，不强迫补旧记录。v4 已有匹配但记录无效、指纹复用、逻辑历史非前缀或 JSON/结构错误不得借 v3/v2 放行。
- 两父 merge 先以 `git merge-tree --write-tree parent1 parent2` 计算自动合并预期 tree。merge tree 等于任一父 tree 仍可豁免；仅 merge-tree 状态 0 且 merge tree 等于该预期 tree 时才也可豁免，状态 1 必须追加 merge 自身记录。非法 tree 输出、其他退出状态和 octopus 继续失败关闭，所有引入提交仍逐笔验证。
- 需要 merge 自身记录时，以第一父提交的 diff 和 ledger 为本次指纹及 append 基线，其他引入提交仍分别验证。
- push 的 before 必须有效且是 head 祖先，全零、非祖先或异常空范围失败关闭。PR workflow 先执行 `git merge-base PR_BASE_SHA PR_HEAD_SHA` 求实际分叉点，再交给检查器，不能要求原始 `base.sha` 是 head 祖先。仅 base/head 解析为同一 commit 时允许空范围。

### 9.3 必填字段与规范域

每条记录至少包含：

- `fingerprint`：当前 v4 纳管变更指纹；
- `status`：`reviewed`，或符合下方白名单的纯文档变更使用 `not-affected`；
- `reason`：本批逐 hunk 审查范围和结论的具体理由；
- `reviewedAt`：带时区的 ISO 8601 时间；
- `reviewer`：实际审查人员或审查上下文；
- `specChanges`：规格变化数组，无变化为 `[]`；每项必须是 `{change, reason, impact}`，分别写清变化、原因和影响面，三个字段都逐项校验；
- `files`：除记录文件自身外每个纳管的非测试代码或非测试文档一项，含 `path`、`status` 和具体 `reason`；
- `domains`：以下七个域全部必填，每域含 `status` 和具体 `reason`。

| 域 ID | 审查内容 |
| --- | --- |
| `dependency-reuse` | 依赖授权、Apache Commons/Guava/Spring、Tailwind/lodash 复用顺序、工具方法映射、常用工具语义边界与 lodash 语义/反例 |
| `java-api-style` | 空返回、可变性、判空/size/默认值/转换/相等工具、Optional 非容器单值边界、BooleanUtils 三态、Java 50 行与复杂度 20、布尔命名、首尾访问、import、JSON 显式字段名、Lombok、Long 字符串转换 |
| `logging-exception-safety` | catch 必记 WARN+、上层统一记录边界、限流边界、参数化日志、级别与开关、英文技术消息、Throwable/原因链、脱敏、前端错误 |
| `toc-interaction` | ToC 文案、静默恢复、动态字段、i18n、卡片与渲染 |
| `protocol-redis-concurrency` | API/SSE、取消幂等、真实状态、Redis、pre/post、模型调用资源边界 |
| `unicode-stream-parsing` | UTF-8、代理对、字素簇、完整帧与降级、禁止二次转码 |
| `verification-review` | 逐 hunk、证据真实性、规格变化、NOT_RUN 边界 |

域和文件的 `status` 使用 `checked` 或 `not-affected`。`checked` 表示已检查适用 hunk，不表示运行测试通过；`not-affected` 必须写明该域与本批文件的具体适用关系。

所有理由和 `specChanges` 字段都拒绝空值、整体 `<...>`、已知模板原文及“已审查”“符合规范”“不涉及”“无影响”“同上”等泛化套话。仅由已知泛化子句、连接词和标点组成的组合套话同样拒绝；包含文件、hunk 或具体技术对象的说明不按该组合规则误伤。模板生成器只提供空字符串等待填写，不提供可直接提交的答案。

### 9.4 文档白名单与语义边界

standards 全链路的 ledger 排除都使用原始 `String` 严格相等，不做路径归一化；文档白名单也不把原始反斜杠当作目录分隔符。文档判断由 standards 白名单独立决定：

- `docs/` 下仅 `.md`、`.markdown`、`.rst`、`.adoc`、`.asciidoc`、`.txt` 可自动按文档处理；`.js`、`.json`、`.html` 等可执行或结构化文件不因位于 docs 就自动当文档。
- `docs/` 外，`.md`、`.markdown`、`.rst`、`.adoc`、`.asciidoc` 文件，以及无扩展名或 `.txt` 的 `README` 可按白名单处理；原 D6 block 路径内的纯文本文档也可使用 `not-affected`，但代码、类型、配置和结构化数据仍不行。

门禁只验证记录结构、指纹、新鲜度和 append-only 约束，**不证明理由、审查语义或验证证据真实**。独立逐 hunk 审查和真实运行验证仍是必要补充。

### 9.5 记录形状（空字符串必须填写，不能直接提交）

```json
{
  "fingerprint": "sha256:<64 位小写十六进制>",
  "status": "reviewed",
  "reason": "",
  "reviewedAt": "2026-11-07T12:00:00+08:00",
  "reviewer": "",
  "specChanges": [
    {
      "change": "",
      "reason": "",
      "impact": ""
    }
  ],
  "files": [
    {
      "path": "scripts/ci/check-d6-sync.mjs",
      "status": "checked",
      "reason": ""
    }
  ],
  "domains": {
    "dependency-reuse": { "status": "checked", "reason": "" },
    "java-api-style": { "status": "not-affected", "reason": "" },
    "logging-exception-safety": { "status": "not-affected", "reason": "" },
    "toc-interaction": { "status": "not-affected", "reason": "" },
    "protocol-redis-concurrency": { "status": "not-affected", "reason": "" },
    "unicode-stream-parsing": { "status": "not-affected", "reason": "" },
    "verification-review": { "status": "checked", "reason": "" }
  }
}
```

## 9.6 日期归档

- 归档目录：`docs/delivery/development-standards-review-archive/`；文件名与顶层 `date` 均为 `YYYY-MM-DD`，日期取 `reviewedAt` 字符串前 10 位（记录自身时区所表示的本地日期）。归档内每条记录的 `reviewedAt` 前 10 位必须等于该归档 `date`。
- 归档文件形状：`{ "version": 1, "date": "YYYY-MM-DD", "reviews": [ ... ] }`；每条记录的内容、顺序和 fingerprint 与迁移前一致，不得重写、重排或重新生成。
- 当前文件形状：`{ "version": 1, "archiveIndex": [{ "date", "path", "count" }], "reviews": [ ... ] }`。`archiveIndex` 按 date 严格升序、无重复、无孤儿；`path` 必须精确匹配归档目录与文件名；`count` 必须是正整数且等于该归档的 reviews 数量，不得建立空日期归档。归档目录内任何文件（包括非 `YYYY-MM-DD.json` 文件）都必须出现在索引中，否则按孤儿/无效失败。
- 当前文件只允许一个日期，且该日期必须晚于最后一个归档日期；出现新日期或跨日期记录时先归档历史日期，否则 `archive-required`。
- 归档文件按字节不可变：父提交存在的归档，在子提交中必须路径、date、count 相同且文本逐字节相同；索引只能在尾部追加新日期，不得删除、重排或改写历史条目。
- 门禁先校验当前/父归档索引与文件集合，再展开逻辑历史：`归档 reviews（按索引顺序） + 当前 reviews`。父逻辑历史必须是当前逻辑历史的严格前缀；父逻辑历史中的 fingerprint 不得复用，归档内部/之间以及追加切片也不得重复；匹配当前 fingerprint 的确认记录必须位于 current `reviews`，不得只藏在新归档中。
- 读取来源：pre-commit 从 Git index 读取当前 ledger/归档与目录清单，父侧从 HEAD 树读取；CI 从各 commit 与第一父提交树读取。Git 错误、缺失、坏 JSON、版本或结构不符均失败关闭（`rc=2`），索引/不可变/前缀/复用违规为 `rc=1`。
- 迁移及以后使用 `development-standards/v4`。无 `archiveIndex` 的历史提交直接 v3→v2；任一侧有 `archiveIndex` 只按 v4，v4 命中后禁止降级。旧脚本的严格前缀判据不能检查迁移提交，迁移提交及以后不得用旧脚本复核。
- 每日归档由施工者在每个日期第一次提交前手工完成；不引入定时器或自动提交。当前文件跨两个日期时门禁阻断，作为确定性提醒。

## 10. 本轮门禁实现的验证边界

已执行一次历史 v2 只读 CLI 单点复核：`node scripts/ci/check-d6-sync.mjs --standards --base 57394dec --head 40398bcc`，新脚本回退 `development-standards/v2`，两个纳管文件的既有指纹与记录匹配，退出码 0。该结果只证明这一历史提交的兼容回退，不是 GitHub CI、pre-commit 或其他 v2/v3 场景通过证据。

上一轮复核时以下场景仅做静态实现复核，均为 `NOT_RUN`：v3 测试路径分类、混合提交排除、测试-only `no-covered`、pre-commit 拒绝 v2、其他历史提交的 v2 回退及混合历史 `files` 校验、exported 纯函数 legacy 默认行为；以及两父 merge-tree 预期 tree、父 tree 复用、evil merge、octopus、PR merge-base、push 祖先与空范围、全零 before、append 历史删改、父 fingerprint 防复用、组合套话及具体理由防误伤、mode/fromPath/原始 String 路径、rename 禁用、文档白名单、当前和父 `reviews` 缺失/非数组、父 ledger 读取/JSON/版本错误、unborn HEAD、`specChanges` 三字段。该轮未修改普通测试代码、独立验收脚本或生产业务代码，未执行动态测试、普通测试、构建、pre-commit 或 GitHub CI；其余验证仅执行 `node --check scripts/ci/check-d6-sync.mjs` 和 `git diff --check`，另以只读 Git status/diff 逐 hunk 自审。不得据此主张上述场景已经动态通过。

日归档门禁本轮已逐条单点运行（22 条）：首次迁移、同日追加、跨日归档、归档改写、fingerprint 复用、重复 fingerprint（含复用非匹配父 fingerprint）、索引乱序/路径/count、缺失/孤儿/非日期文件、归档内混日期、当前记录落在已归档日期、跨日期未清理、确认记录藏在新归档、无索引 v3→v2（含 v2 实际回退）、v3 测试排除、v3 混合测试回退、v4 命中禁降级。每项均以独立 `--test-name-pattern` 执行，未运行整文件或批量测试。pre-commit 从 Git index、CI 从 commit/parent tree 的归档读取路径已实现，但真实 Git 暂存区/提交范围、首版数据迁移、pre-commit 与 GitHub CI 集成均为 `NOT_RUN`；未执行构建、全量测试或服务启动。不得据此主张迁移提交或 CI 已通过。
