# 项目开发与审查约定

所有开发、返修和审查人员必须先阅读并遵守 `docs/delivery/development-standards.md`。该规范覆盖生产代码、非测试脚本、CI 配置和非测试文档；普通单元/E2E、压测、独立验收脚本及测试桩等测试代码不适用该开发规范，包括逐 hunk 规范记录、IDEA 格式化/编译等开发规范门禁。测试按项目标准命令和改动范围选择相关方法、类或包执行，允许批量运行，不再要求逐方法或逐类单独调用；不得把全量测试作为默认或无差别验证手段，确有必要时方可执行。测试文档和测试结果仍须真实，不得伪造 PASS、缩小实际验证范围或降低产品断言，批量执行也必须逐项核对失败与错误，不能把未执行写成通过。这属于验收证据真实性要求，不再给测试代码套编码风格、工具库、大括号等规范。D6 迁移指南及 `d6-review.json` 仅作历史参考，保留正文和已有记录，不再作为提交门禁，也不要求更新 D6 或新增 D6 审查记录；其他既有决策文档继续按各自范围生效。

项目代码尚未发布生产，不需要考虑任何旧逻辑、旧协议、旧数据格式或历史运行时状态的兼容。不得保留或新增仅为旧实现服务的兼容分支、迁移逻辑、双读双写、canonical 兼容和兼容测试；确认废弃后直接删除，只按当前明确规格实现。仅转发且无独立业务语义、空值/协议边界、生命周期/所有权、重载默认适配或测试缝价值的单行委托，以及无生产调用、仅测试/夹具/反射/合成入参调用或注释预留的死代码，直接删除，测试调用不构成生产消费者（详见规范 §2.5）。

纳管变更提交前必须完成以下事项：

1. 对**当前暂存区**的纳管文件逐文件、逐 hunk 审查，不以静态审查冒充实测，不把 `NOT_RUN` 写成 `PASS`。
2. 在 `docs/delivery/development-standards-review.json` 仅追加一条有效记录，覆盖全部暂存的非测试代码和非测试文档、七个规范域、具体理由、规格变化和真实证据边界，并将该文件同批暂存；父逻辑历史（按日期归档 + 当前文件）必须是当前逻辑历史的严格前缀。测试代码-only 提交无需该记录。
   当前文件只保留同一 `reviewedAt` 日期的记录并携带 `archiveIndex`；历史日期必须写入不可改写的 `docs/delivery/development-standards-review-archive/YYYY-MM-DD.json`，索引项为 `{date,path,count}` 且只能按日期追加。每个日期第一次提交前先手工归档上一日期，跨日期未归档不得提交。归档文件按字节不可变，门禁从 Git index（pre-commit）或提交树（CI）读取归档和目录清单，不得用工作区替代。迁移及以后使用 `development-standards/v4`；无 `archiveIndex` 的历史提交直接按 v3→v2，任一侧有索引只按 v4，v4 命中后禁止降级；旧脚本不得用于检查迁移提交。
3. 确认记录指纹与最终暂存的纳管内容一致。审查后导致覆盖暂存状态变化的修改必须重新审查并更新记录，父逻辑历史中已有 fingerprint 不得复用。
4. 非测试代码修改必须由实际编译命令覆盖并编译通过；不执行测试不等于不编译，编译不通过不得提交或推送，静态审查和旧构建产物不能替代编译证据。
5. 纳管代码必须使用 IDEA Reformat Code 格式化；IDEA Inspect Code 及其检查问题处理暂不执行。审查记录写明实际格式化范围和结果，格式化导致的变化仍须逐 hunk 审查。测试代码不适用该格式化门禁。
6. 前后端服务启动后必须观测启动及运行日志；报错、告警和异常堆栈逐条分析，确认是问题的必须处理并复验，不是问题的必须记录摘要、依据和备案位置，不能只凭健康检查放行。
7. 不得通过忽略异常、异步处理、提前返回、降级、日志采样或其他手段掩盖错误、性能问题和未知结局。合理的异常忽略与异步处理允许保留，但错误、延迟、失败、残留和未知状态必须真实可观测、可追踪，不得包装成成功或问题消失。
8. 运行 `node scripts/ci/check-d6-sync.mjs --standards` 核对记录。
9. 不得绕过 pre-commit。需要记录的变更缺少有效记录、指纹过期、理由空泛、缺少 Node 或门禁脚本异常均按失败处理。
10. Git 提交信息必须使用中文，清楚概括本次实际变更；不得只写英文类型前缀、模板话术或空泛描述。
11. 所有提交与推送统一使用 `main`；未经用户明确允许，禁止创建、切换、合并、推送或使用任何其他分支。既有其他分支仅可在用户明确指定时操作。

文件读取、写入和直接代码修改必须使用能展示差异并保留读写记录的内置工具，不得使用 IDEA 能力执行这些操作；明确禁止 IDEA `apply_patch`。IDEA 的 Inspect Code、重构、Reformat Code 等检查、重构和格式化命令可以使用，但执行后仍须通过可见 diff 逐 hunk 审查，不得让文件变化绕过读写记录和审查。**IDEA Reformat Code 只能用于后端代码，禁止用于任何前端代码；前端保持项目现有格式与既有前端工具链，不得用 IDEA 默认前端代码风格产生整文件格式噪声。**

**主控与所有子智能体一律禁止使用 Computer Use（CU/KimiCU）工具操作桌面、IDEA、浏览器或其他应用，包括桌面截图、点击、输入和键鼠快捷键；发现相关调用必须立即停止对应任务，不得用 CU 替代既有 IDE、浏览器或命令行工具。需要 IDEA 能力时只能使用项目允许的 IDEA MCP 检查、重构或 Reformat Code 能力。**

AI 对话数据库边界是重点审查项：AI 对话当前不提供赞/踩反馈，不引入替代存储或兼容机制；只有模型配置允许访问数据库；其他 AI 会话及运行数据（包括 pending/purge/guard、恢复、租约和少量元数据）一律不得读取、写入、更新、删除或复用任何数据库表。业务任务、作业和配置表不得被借作 AI 会话状态存储，提交前必须沿调用链审查直接与间接数据库交互，不得借数据库禁令制造永久 Redis 数据或失效后 fail-open。

新增或升级依赖必须取得用户明确授权。公共能力复用顺序为 **Apache Commons → Guava → Spring 相关 → 项目已有的其他成熟通用包 → 手搓**；非通用包不得作为公共工具库。前端样式复用 Tailwind CSS，数据处理、判空、集合处理、深拷贝、防抖、分组和排序等优先使用 lodash 的适配能力；只接受原始 string/number/boolean 时可直接使用 `typeof`，禁止新增 `isString/isNumber/isBoolean` 与 `!isObjectLike` 配对复刻 `typeof`；既有正确 lodash 或语言级写法（含上述配对）均为正确实现，不得强制互改，也不得仅为统一风格或精简反复改写。

## 核心施工红线

- 对 **String、Collection、Map、数组及项目自有容器/DTO** 的判空、长度/大小、默认值、转换、首尾和相等比较，凡 JDK/语言级现成能力或 Apache Commons、Guava、Spring 等通用组件能够满足，均应优先复用，利用其对 `null`、空值、边界、校验和异常的统一处理，禁止手写同义逻辑，也禁止仅因当前实参看似非空就改用较脆弱的原生写法。普通相等可使用 `Objects.equals` 或 `Strings.CS.equals`，不等使用 `ObjectUtils.notEqual`，忽略大小写用 `Strings.CI.equals`；这些正确写法不得互相返工，包装类型禁止 `==`。判空、长度和大小优先使用 `StringUtils`、`ArrayUtils`、`CollectionUtils`、`MapUtils` 等成熟工具；`ObjectUtils.notEqual`、`ArrayUtils.getLength`、`StringUtils.length/isEmpty`、`CollectionUtils/MapUtils.size`、`CollectionUtils.isEqualCollection` 等即使实参已明确非空或集合已是 Set，也属于正确写法，不得返工。前端原始类型判断可使用语言级 `typeof`，其他场景按 §2.2 优先 lodash。返回集合/Map/数组不得为 `null`，空值用 `emptyIfNull`/`defaultIfNull` 等公共方法；`Optional` 只承载**单个非容器值**（可含 DTO/字符串/数值）的缺失，不得用于容器返回。资源与线程池关闭等复用公共能力（如 Guava `MoreExecutors.shutdownAndAwaitTermination`；已批准的 `ContextSummaryClient` 定制关闭例外见规范 §6.4）。
- **生产代码中，字符串截断/拼接/前后缀/填充/大小写/替换/切分/去空白必须复用公共方法**。后端以 commons-lang3 **3.18** 为准：未废弃的用 `StringUtils`（`abbreviate`/`abbreviateMiddle`/`truncate`/`left`/`right`/`mid`/`substringBefore/After/Between`/`join`/`split`/`wrapIfMissing`/`chomp`/`chop`/`replaceEach`/`overlay`/`strip*`/`deleteWhitespace`/`normalizeSpace`/`leftPad`/`rightPad`/`center`/`repeat`/`upperCase`/`lowerCase`/`capitalize`/`uncapitalize`）；已废弃的 `StringUtils.equals` 可改用 `Strings.CS.equals` 或 `Objects.equals`，`equalsIgnoreCase` 改用 `Strings.CI.equals`；其他已废弃的 `appendIfMissing`/`prependIfMissing`/`removeStart`/`removeEnd`/`replace`/`replaceOnce`/`contains`/`startsWith`/`endsWith`/`indexOf` 等改用 `Strings.CS`/`Strings.CI`，正则替换/删除用 `RegExUtils`。框架/库标准 API 本身就是对应场景契约时直接使用；除此之外优先复用上述成熟工具，不得因当前实参看似非空而改写已有正确调用。前端用 lodash（`truncate`/`take`/`drop`/`join`/`concat`/`split`/`replace`/`startsWith`/`endsWith`/`pad*`/`trim*`/`toUpper`/`toLower`/`capitalize`/`upperFirst`/`lowerFirst`/`camelCase`/`kebabCase`/`snakeCase`/`startCase`）；**lodash 没有 `replaceAll`**，全部替换用原生 `String.prototype.replaceAll`（ES2021）或 `_.replace` + 全局正则，不得写成 lodash API。禁止手写 `substring(0,n)+"..."`、`String.join`、`startsWith`+`substring` 去前后缀、手写 padding/大小写转换/切分。`abbrevMarker` 计入 `maxWidth`；`abbreviate` 的 `maxWidth` 过小、`truncate` 的负 `offset`/`maxWidth` 会抛 `IllegalArgumentException`；`null`/空串/分隔符缺失按官方契约处理。详见规范 §2.3。
- **截断与用户可见输出必须做 Unicode/grapheme 安全**：公共字符串方法不等于 grapheme 安全；不得在 UTF-16 代理对、组合字符、ZWJ emoji 中间截断。用户可见截断必须按项目既有 grapheme 能力（无则 Java `BreakIterator` / JS `Intl.Segmenter`），模型协议截断只能在解析后的字符串字段上做、不得破坏 JSON/SSE 帧结构。HTML/XSS 转义只用 DOMPurify 等专用组件，禁止用字符串工具（`StringUtils`/`Strings`/`RegExUtils`/lodash `replace`）手搓标签过滤。任何替换必须保持原文本、标记与空值语义，不得为套工具改变逻辑。分页与 Excel 工作表名同属字素边界：分页字段以 UTF-16 code unit 计量并按各协议保证页尾完整字素、前进与失败关闭，工作表名先替换非法字符再取完整字素前缀（31 UTF-16 code unit，空/首字素超限回退 `Sheet1`），详见规范 §7。
- **生产代码中**，非重写的布尔方法/函数（前后端一致）必须以 `is`、`has`、`can`、`should`、`get`、`contains`、`lock` 开头；仅重写方法或框架/库契约要求固定名称时例外，并在审查中说明契约来源。
- **生产代码中**，`Boolean` 三态按 `null` 语义使用 `BooleanUtils`：`isTrue`/`isFalse` 只匹配对应布尔值，`isNotTrue`/`isNotFalse` **包含 `null`**；默认值用 `toBooleanDefaultIfNull`，外部 String/int 转 `Boolean` 且需保留未知 `null` 时用 `toBooleanObject`，已有 `Boolean` 直接传递；`negate`/`and`/`or`/`xor` 按语义使用，基本 `boolean` 比较可用 `BooleanUtils.compare`，三态比较用 `Boolean.compare` 或显式 `Comparator` 空值规则。为统一三态写法，禁止 `Boolean.TRUE.equals`/`Boolean.FALSE.equals`（并非这些写法本身有语义缺陷）；禁止未判空 `booleanValue()`、包装 `Boolean` 用 `==`、裸 `Boolean.parseBoolean` 或把未知静默伪造为 false；基本 `boolean` 无需包装工具。
- **生产代码中**，所有 `catch` 必须记录 WARN 及以上并保留 `Throwable` 与上下文；仅当立即重新抛出/包装且**上层统一记录同样为 WARN 及以上并保留 `Throwable` 与上下文**时，才可不在本层重复记录，否则本层必须记录。禁止空 `catch`、只写注释或只返回默认值而不记录。高频日志限流只在实际生效级别 `INFO` 及以上启用，不得借限流掩盖持续失败或未知结局；正常业务分支优先用结果/状态表达，不把异常当控制流。日志必须参数化、级别合理、禁止字符串拼接和敏感信息，异常原因必须可追踪；上游响应体与完整 Prompt 不得直接打印到日志（含 DEBUG），日志只记状态/元数据；`ExcerptGuard` 已删除且不提供替代脱敏器；异常对象与堆栈打印语义不变；启动与运行告警逐条分析；`fatal` 仅在日志框架支持时使用。
- 高频路径日志限流只使用统一布尔放行或有界去重，禁止首末补发、抑制计数、窗口摘要、timer/Flusher、独立输出/聚合类或保存异常/完整消息；每次实际放行携带固定未知结局标记，固定消息与固定标记使用单一字面量（禁止 `+`/join/格式模板及按行宽拆分），本类 logger 优先 `@Slf4j`；仅实际生效 `INFO` 及以上可限流，`DEBUG`/`TRACE` 逐条直出且不建限流状态；前端日志默认及 `dedupe:false` 直出，仅高频显式 `dedupe:true` 并保留脱敏投影，详见规范 §3.4/§4.1。
- 禁止使用任何已废弃的方法、类、字段、配置、注解或其他引用；不得因仍能编译或旧逻辑兼容而继续调用，必须替换为当前推荐能力。确认废弃的自建代码直接删除，不保留兼容委托。
- 不可变数据载体能使用 Java `record` 时优先使用；可变 JavaBean、继承、JPA 或其他框架不适配时优先使用 Lombok；能使用 Lombok 等价实现时，getter、setter、构造器、`toString`、builder 等不得手写重复代码。仍禁止 Lombok `@Data`、`@Value` 等隐式 `equals/hashCode`，敏感字段不得进入自动 `toString`。
- Null 性注解只能使用 Spring 的 `@NonNull` / `@Nullable`，禁止使用 Lombok、JetBrains、JSpecify、SpotBugs 等其他组件的 Null 性注解。已有明确 Spring `@NonNull` 契约的内部参数不得传 `null`，内部不重复添加冗余 null 校验；外部输入、持久化、反序列化及框架边界仍须实际校验，不得借精简删除必要校验。
- JDK 21 顺序集合首尾元素必须使用 `getFirst()`/`getLast()`，禁止 `get(0)`、`get(size()-1)`；所有判断和循环块显式使用 `{}`。Java 方法最多 50 行、圈复杂度最多 20，不通过压缩行或嵌套回调规避。
- Javadoc 必须使用多行块注释，禁止 `/** 单行内容 */`。注释只保留简洁、易懂且与当前行为一致的内容；修改代码时同步刷新，删除冗余、过时和开发过程叙述，不持续叠加历史说明。
- 代码文件必须使用 **UTF-8** 编码；缩进必须使用**空格**，禁止使用 Tab 字符。
- 禁止自写脚本或正则解析器分析、批量替换、自动重构源代码；静态分析使用项目批准的 Checkstyle/PMD。代码修改必须使用内置 Read + Edit 精确替换，逐文件、逐 hunk 可审查；禁止 Python、Shell、Node、PowerShell、`sed`/`awk`/`perl`、正则替换、Edit `replace_all`、自动重构或 codemod 修改源代码，禁止 IDEA `apply_patch`。Grep 仅用于定位，合并冲突也必须用 Edit 逐项解决。后端 IDEA Reformat 仅用于提交前格式化，格式化差异仍须逐 hunk 审查。
- 线程池和调度器禁止静态持有、禁止普通方法创建、禁止项目内 `new Thread`、禁止继承线程池；只能在实例成员、构造器或 `@Bean` 创建并保持有界容量、队列、拒绝策略和调度周期。自管池必须优雅停止、有限等待、必要时强制关闭并恢复中断；多资源逐项释放，Spring 注入池不得重复关闭。每个执行器仅一个生命周期 owner（显式 lifecycle 时池 Bean 使用 `destroyMethod=""` 并由 `@Qualifier` 注入实际 Bean，替代 Bean 同样单 owner）；同一 lifecycle 多池共享单调总预算，消费者经 `@DependsOn` 或等价显式依赖先取消/等待再关池，调度接口复用 Spring `ConcurrentTaskScheduler`；`ContextSummaryClient` 保留已批准定制关闭例外，详见规范 §6.4。
- 实现必须同时支持单 Redis、单服务实例运行与 Redis Cluster、多服务实例运行两种形态，不得假设会话亲和；本地内存、锁、文件或 ThreadLocal 不得作为跨请求唯一事实源。Redis 数据必须有匹配生命周期的 TTL，AI 对话采用真实用户活动驱动的 24 小时滑动过期；跨实例操作必须有共享协调、幂等、代次/fence 和同槽保证。
- 不对模型调用、用户请求或单实例设置全局限额、配额或请求频率控制，不新增限流器/配额器。资源保障改为对线程池、连接、队列、定时任务、超时、重试和轮询频率做有界管理：容量有上限、可停止、可恢复，不得拖垮业务服务、Redis、数据库或其他基础设施。AI 对话自身不可用可接受，业务不可用不可接受。
- ToC 交互优先简单、静默恢复和原地收口，不增加技术话术、无行动价值提示或重复确认；错误、延迟、失败和未知结局必须真实可观测，不得包装成成功。配置项选择必须区分“尚未初始化的空集”和“用户明确清空的空集”；合法筛选得到 0 行属于成功终态，不得记为 FAILED 或 ERROR。
- AI 对话功能禁止通过精确文本、关键字、正则、示例值或模型措辞匹配来识别意图、路由场景或拟合测试；必须使用结构化工具调用、明确业务状态和通用解析规则。禁止为单个用例增加特判、并行意图识别器、隐藏回退、额外存储或协议等过度实现和非常规绕过；正常协议解析、安全过滤及结构化字段校验不得被滥用为意图匹配或测试特判。
- **严格按已定方案与施工步骤执行**：以实现批准并通过独立复核的方案、施工清单和步骤为准，不得偏离、不得自行发挥、不得夹带清单外改动；方案或用户要求与现行规范冲突时必须停止并报告主控与用户，禁止自行选择一种解释继续施工。开发规范每一条都必须遵守，不得以“本批特殊”为由豁免或选择性执行。
- **整域删除重写，不做连续补丁**：对不合理的旧实现敢于整域删除并按新规格重写，不做连续补丁、兼容层、双写或适配器；新域验收通过后立即删除旧链，禁止新旧活动调用链并存。
- **拓扑中性**：同一套实现必须能在单个 Redis、单个服务实例上运行，也能在 Redis Cluster 与多服务实例上运行；禁止 `isCluster`、`isMultiInstance`、节点数、实例数等拓扑判断和分支，禁止拓扑探测后再选择实现、走单机兜底或降级路径。跨实例共享状态必须使用 Redis/数据库共享机制，本地内存、锁、文件或 ThreadLocal 不得成为跨请求唯一事实源。
- **服务全生命周期可恢复**：除稳态多实例外，设计、施工和审查必须覆盖首次启动、就绪、正常运行、优雅关闭、进程崩溃、滚动部署、扩缩容、替换与回滚。启动后必须立即经共享协调执行有界孤儿对账，不得等待首个固定周期或下一次用户动作；关闭必须停止接收新工作并有界释放任务、订阅、续期和租约，崩溃后必须依靠持久事实、TTL、代次/fence 由任意新实例接管。旧实例迟到回调不得覆盖新代次，滚动期间不得产生无人驱动的永久孤儿、重复执行、终态复活或帧丢失；稳态多实例测试不得替代受控滚动验收。
- **性能是硬约束**：容量按约十几个 Redis 节点（已有几十万至数百万 key）、服务实例动态伸缩最低 20 最高上百、同时在线 AI 对话用户通常不超过 10 设计；这些数字只用于容量与资源设计，不是限流依据。禁止跨槽操作、`KEYS`/`FLUSHDB`/`FLUSHALL`、无界 `SCAN`、无界 Lua 或无界批量、每实例重复高频任务，以及任何可能导致 Redis、数据库或服务不可用的失控读取/写入。AI 对话功能不可用可接受，基础设施不可用不可接受。详见规范 §6.13。
- **租户隔离**：模型配置与知识库配置按租户隔离，读取、写入、缓存、选择均不得跨租户；AI 对话全部数据按租户 + 用户隔离，Redis 键、缓存、锁、幂等键与索引必须带租户（及用户）边界。
- **调度与后台任务必须共享协调且有界**：定时任务、轮询、清理、对账和后台扫描必须幂等、带代次/fence、经共享协调去重，并使用有界队列与有界批次；容量、频率和单批数量必须有明确上限，禁止每个实例重复执行同一无意义工作，禁止按“租户数 × 实例数”放大调度。
- **发现其他违规必须登记整改**：施工或审查中发现其他违反本规范的既有生产代码，必须登记、按规范审查并沿完整调用链验证后整改，不得遗漏；整改只修正违规，禁止借机增加功能、扩大范围或改写正确实现。

详细规则及例外边界以 `docs/delivery/development-standards.md` 为准（架构与性能硬约束见 §6.13）。

JSON 序列化按数据用途分界：模型接口出入参、模型记忆、工具调用、思考内容、options 及 Redis 中会重新用于模型调用或恢复的数据，必须以 Spring AI `ModelOptionsUtils.OBJECT_MAPPER` 为基准，只读使用其派生 reader/writer，禁止项目定制转换改变协议值；用户展示、REST/SSE、页面 Transcript 及非模型状态统一使用 `AiJsonUtils.OBJECT_MAPPER`。模型 HTTP 交给 Spring AI 原生 `OpenAiApi` 链路，不强塞 converter。禁止任何 `ObjectMapper` Bean、新实例、`copy()`、`configure()` 或自动配置创建的 mapper；混合快照按字段划界，不双写第二份事实。详细规则见 `docs/delivery/development-standards.md` §3.4。

- **工具与推理能力不配置**：不存在 `supportsToolCalling`、`supportsReasoning`、`supports_vision` 能力位、能力探测或纯问答降级；首轮、续跑、恢复的所有轮次都无条件向模型提供当前披露工具 Schema 与规则（含 KB 规则）。推理/思考回放仅由真实响应驱动：仅当历史 assistant 实际带有非空白 `reasoningContent` 且 `ReasoningOrigin.replayAllowed` 确认同源 provider+model 时才回放，空白、缺失、来源未知或跨源一律省略且不本地失败。`requestExtraBody` 保持不透明 JSON，不读取或解释 `thinking` 等供应方私有键。

## 子智能体协同流程（权威顺序）

1. K3.1 Pro 指挥官仅在用户明确规格内组织并裁决技术方案，规格冲突必须停止询问；大量取证交 DeepSeek，少量取证可由 K3.1 Pro 承担；DeepSeek 仅提供事实证据，不得形成方案或裁决。所有方案必须由另一名独立 K3.1 Pro 审查通过，审查者不得为方案指挥官或方案作者，并遵守新建短上下文实例的要求。
2. DeepSeek 严格按已定方案施工，不得擅自变更。
3. 施工完成后，由未参与施工的独立 DeepSeek 审查。
4. 上一步审查通过后，由独立 K3.1 Pro 审查；未通过不得提交。
5. K3.1 Pro 审查通过后，由 DeepSeek 按本文件全部门禁提交并推送。
6. 最后由 DeepSeek 按批准范围回归复测，如实记录实际结果和未执行边界；失败项修正后，必须重新经过相应审查和门禁。
7. 任何步骤不得跳步；规格冲突、模型身份不符等停止条款优先；不得以主控自述冒充独立审查。

K3.1 Pro 独立审查默认新建短上下学子智能体，不得为了节省初始化而反复复用长对话审查实例；只有同一缺陷的连续短返修且上下文仍然很短时才可复用，出现上下文膨胀、跨批次或新任务必须新建。独立审查必须独立于施工者。DeepSeek 子智能体采用复用策略，优先复用已初始化的占位池，避免重复初始化；不得复用此前长对话且上下文明显膨胀的旧实例。

派发子智能体时，主控必须先通过 Agent/TaskList 返回的实际 `model` 元数据核验模型，并在提示词中直接提供子智能体的真实 `agentId`、要求的完整模型名和其自身 `wire.jsonl` 的完整绝对路径；禁止让子智能体猜测 `agentId`、会话目录或 wire 路径。模型不符时主控必须立即停止该任务，禁止私自更换模型；确需更换必须先取得用户明确授权。

子智能体在开始任何项目读取、修改、测试、提交或其他任务操作前，只执行下面**一条命令**完成身份自证，禁止再用多轮 Grep、环境变量猜测或自称代替证明（将最后的路径替换为主控提供的实际路径）：

```bash
node -e "const a=require('fs').readFileSync(process.argv[1],'utf8').trim().split(/\r?\n/).map(JSON.parse),b=a.findLast(x=>x.type==='profile.bind'),u=a.findLast(x=>x.type==='usage.record');console.log(JSON.stringify({agentId:b?.agentId,modelAlias:b?.modelAlias,usageAgentId:u?.agentId,usageModel:u?.model,usageTime:u?.time??u?.timestamp}))" "<AGENT_WIRE_JSONL_ABSOLUTE_PATH>"
```

命令输出的 `agentId` 与 `usageAgentId` 必须等于主控提供的 `agentId`，`modelAlias` 与 `usageModel` 必须等于任务要求的完整模型名，`usageTime` 必须接近当前时间。子智能体报告上述输出后继续任务；命令失败、字段缺失、模型不符或时间过期时必须立即停止并报告主控，不得执行任何项目操作。

派发任何子智能体时，提示词必须显式提供**仓库根目录、目标 worktree、brief、施工报告、审查报告、diff/stat、测试日志及其他所需证据的完整绝对路径**，并说明哪个路径是实际施工／审查对象。禁止只给相对路径、目录别名或让子智能体自行猜测、搜索工作区。子智能体开始工作前必须核对绝对路径与目标 worktree；路径缺失或不一致时应明确报告主控，不得擅自改读主仓、其他 worktree 或同名目录替代。审查结论必须基于目标 worktree 的当前实际 diff 与指定证据，路径错误形成的结论无效。

每片施工报告必须设置独立的**“功能逻辑变化清单”**。凡输入校验、对外文案、状态机、异常类型／出口、重试、超时、并发、锁、事务、TTL、Redis 脚本、数据库访问、API／JSON 契约或前端交互发生变化，都必须逐项写明**变更前行为 → 变更后行为、修改理由、保持不变的正常路径、直接测试证据**；没有则明确写“无功能逻辑变化”。不得把这些变化埋入 `specChanges`、注释或 diff 统计，也不得在有变化时声称“纯规范／非功能整改”。派给 DeepSeek 和 K3.1 Pro 的复审提示必须显式指向该清单，要求逐项独立核对并说明是否批准；主控交付前必须确认清单与实际 diff、ledger 和测试证据一致。

DeepSeek的盘点和根因分析只能提供事实与证据，不得形成或裁决施工方案；方案由K3.1 Pro指挥官在用户明确规格内组织并裁决，且须经另一名独立K3.1 Pro审查通过后方可作为施工依据。规格不明确、用户原话与文档冲突或文档之间互相矛盾时，必须停止并询问用户，任何角色不得自行选择解释继续施工，也不得把审查建议写成用户裁定。

AI 导出交互只按当前固定 schema（选择卡 + 筛选卡）实现：固定筛选不得以通用化为名回扩为通用筛选、通用表单或第二套状态机；上传交接、在线工作簿未列入本批，不得顺带实现、扩展或宣称已覆盖。

`git worktree` 使用完毕且对应变更已合入或确认无需保留后，必须及时删除该 worktree 并执行 `git worktree prune`，避免长期占用磁盘和保留过期副本；存在未提交、未合入或仍需保留的内容时不得强制删除。

后台任务调度禁止等待、轮询或反复查询状态；不得使用 WaitFor，或把 TaskOutput、TaskList 当作等待、轮询手段。主控派发任何子智能体必须显式使用 `run_in_background=true`，不得以前台 Agent 调用阻塞当前对话；依赖子智能体结果时可做其他独立工作，没有可执行工作就立即结束当前回合，由完成通知续接，禁止等待或轮询。任务启动后，有可执行工作就继续，没有就立即结束当前回合，由完成通知续接；禁止反复输出“等待中”等进度话术。禁止执行 `true`、空输出命令或其他无信息、无实际作用的工具调用，不得用空操作填充回合；每次工具调用都必须有明确且可验证的目的。

`AiJsonUtils`、`ObjectMapperCustomizers` 及用户提供的 Jackson converter/serializer/deserializer 是实现基线，禁止修改、删除或改变其配置逻辑；后续任务只能统一引用和接线，确需变更必须先取得用户明确授权。

## 本地真实模型启动（必须按历史方式）

本机真实模型回归/复测必须按下述历史方式启动。**禁止用 IDEA 默认 run config、应用默认库、脚本默认库、临时库或替代端口**；启动后必须核查日志和健康检查，不能只看端口。以下 `<REPO>`、`<IDEA_MAVEN>` 和 `<RUNTIME_LOG_DIR>` 分别表示仓库绝对路径、IDEA 自带 Maven 可执行文件和仓外运行日志目录，使用时替换为本机值，不得把本机密钥或用户路径写入仓库。

### 环境与密钥注入

- 真实模型环境由 `scripts/local/start-backend.sh` 内部 `source scripts/local/model.env` 注入。`scripts/local/` 已在 `.gitignore`；`model.env` 由本机维护，**禁止直接读取、打印、复制或提交其内容**，启动脚本正常加载不属于直接读取。
- 必要环境变量名（只记录名称，不记录值）：`AI_API_KEY`（兼容 `DEEPSEEK_API_KEY`）、`AI_BASE_URL`、`AI_MODEL`；若 htax 库中 provider 的 `keyRef=DB`，另需 `AI_SECRET_KEK`。
- htax 库已有 provider（strict seed 跳过）时，运行时 provider/model 以 DB 为准；日志必须确认实际加载的是 `deepseek` / `deepseek-flash`。
- Redis 固定使用 `127.0.0.1:6379`，健康检查 `redis.available` 必须为 `true`。

### 构建前置

启动脚本使用 `backend/target/config-mgr.jar`，不是 IDEA 的 classes。若 jar 不是当前 HEAD 构建的，先在仓库根目录执行：

```bash
cd backend
"<IDEA_MAVEN>" -o -q -s maven-settings.xml -DskipTests package
```

禁止 `clean`。

### 后端（历史命令）

在仓库根目录执行，必须显式设置 `PREVIEW_DB_URL` 并作为后台任务运行：

```bash
PREVIEW_DB_URL="jdbc:h2:file:./data/config_mgr_db_htax_20261203_0021_v1;DB_CLOSE_DELAY=-1" \
  bash scripts/local/start-backend.sh > "<RUNTIME_LOG_DIR>/backend-final-regression.log" 2>&1
```

- 脚本进入 `backend/` 后启动 `config-mgr.jar`，参数为 `--server.port=8081 --spring.datasource.url=$PREVIEW_DB_URL --app.ai.memory.min-messages=30 --app.file.storage-path="$repo_root/backend/data/files"`（仓库绝对路径，满足所有部署统一绝对路径校验）。
- 端口固定 **8081**；数据库固定 `backend/data/config_mgr_db_htax_20261203_0021_v1.mv.db`。脚本缺省 `config_mgr_db_local` 不是本次真实回归库。
- **禁止**不设置 `PREVIEW_DB_URL`、使用应用默认 `config_mgr_db`、新建临时库、使用其他端口、用 IDEA 默认 run config 或 `spring-boot:run` 代替。
- 若 IDEA 后端占用 8081，必须先关闭；启动脚本只会清理命令行含 `config-mgr.jar` 的对应进程。

### 前端（历史命令）

在仓库根目录执行并作为后台任务运行：

```bash
bash scripts/local/start-frontend.sh > "<RUNTIME_LOG_DIR>/frontend-final-regression.log" 2>&1
```

端口固定 **5202**，`/api` 代理到 `http://localhost:8081`。仅脚本不可用时才可在 `frontend/` 使用等价命令 `npm run dev -- --host 0.0.0.0 --port 5202`。

### 启动后必须核查

1. 后端日志必须出现默认 profile、`Tomcat started on port 8081`、指定 htax JDBC URL、Flyway 校验成功、`Started ConfigMgrApplication` 和 `AI provider runtime assembled provider=deepseek model=deepseek-flash`；不得出现 `FlywayException`、Schema-validation 失败、`AI_KEY_MISSING` 或 `Connection refused`。
2. 健康检查：

```bash
curl -fsS http://127.0.0.1:8081/api/ai/health
curl -fsS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:5202/
curl -fsS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:5202/api/ai/tools
```

期望 `available:true`、`code:AI_AVAILABLE`、`model:deepseek-flash`、`redis.available:true`，前端及代理均为 200。
3. 前端日志必须出现 `VITE ... ready` 和 `Local: http://localhost:5202/`。新启动应使用新的仓外日志名，避免覆盖需要保留的历史证据。

以上只是启动规范；任何一次启动、健康和真实模型调用是否通过，必须以当次日志和接口结果为证据。
