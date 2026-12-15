# 03/04 最终施工清单独立 K3.1 Pro 批准审查

- 审查者：`agent-1835`
- 模型：`kimi-code/k3.1-pro`
- 审查仓库：`<REPO_ROOT>`
- 审查对象：`remediation-context-final-plan.md`，并对照 `remediation-context-k3-review.md`、03/04、B0、R37、`AGENTS.md` 与当前生产代码逐项复核
- 审查方式：只读静态审查；未修改生产代码或测试，未运行测试、构建、服务、真实模型、Redis/Cluster，未执行 Git 写操作，未派发子智能体

## 一、身份自证

项目读取前仅执行了 `AGENTS.md:80` 指定的身份命令，输出为：

```json
{"agentId":"agent-1835","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-1835","usageModel":"kimi-code/k3.1-pro","usageTime":1797319842213}
```

`agentId` 与 `usageAgentId` 均为任务指定的 `agent-1835`，`modelAlias` 与 `usageModel` 均为 `kimi-code/k3.1-pro`，`usageTime` 接近本次审查时间，身份核验通过。

## 二、结论

最终清单准确采用前次独立 K3 的收窄结论：第 1–10、12、13 项进入 G1–G5，第 11 项驳回；没有把 10 轮持久化重建扩改全量，没有要求修改固定提示示例或 `RedisClusterTopologyGuard`。各组生产文件边界、串行依赖和测试要求足以直接施工，未发现新增第二事实源、无界资源、兼容双链或清单外架构。

**DESIGN_APPROVED**

## 三、逐项独立核对

| 项 | 当前代码与规格依据 | 最终清单处理 | 审查结论 |
| --- | --- | --- | --- |
| 1 | `ResilientChatService.java:1437-1446` 仅在 `maxTokens == null` 时填 8192；03 `:16`、`:30` 与 B0 `:95-100` 要求每次显式冻结输出预留 | G2 在最终 options 边界无条件冻结 8192，覆盖主请求、续跑、重试和摘要 | 采纳正确，不要求扩改模型配置管理 |
| 2 | `ResilientChatService.java:5688-5711` 将 business/reasoning 置 0；`AiController.java:2710-2733` 将全部分项置 0 且可能暴露内部 `P=-1`；03 `:73-90`、`:327-334` 与 R37 `:318`、`:321` 要求完整预算和真实来源 | G5 统一两个观测出口的 `C_sys/C_tools/C_biz/C_reason/C_safe`、公式和未知锚点语义 | 采纳正确，未把估算伪装为 measured |
| 3 | `ContextSummaryClient.java:69-92`、`:224-237` 存在摘要私有 4 线程/8 队列及专属拒绝；B0 `:23-28`、R2、规范 §6.3 要求共享资源规则且资源仍有界 | G2 删除私有池和专属饱和结局，共享同一有界、可停止资源规则 | 采纳正确，没有改成无界线程/队列，也没有恢复摘要配额 |
| 4 | `ModelCallPreparer.java:236-281` 发布后分支仍受初始 overflow 与 `W-O` 限制；`CompactionPlanner.java:354-358` 在 overflow 时纳入最新闭合轮；03 `:163-208`、`:289-296` 与 R37 `:319` 要求发布后重算 `P'` 并保护最新完整闭合轮 | G4 明确 `P'>T` 进入规定的溢出最小化和最终判定，并限定只有二级溢出可收缩最新轮 tool result | 采纳正确；前次审查对 `finishWithoutSummary` 触发点的限制仍由清单 `:3`、`:44` 明示引用承接 |
| 5 | `CompactionPlanner.java:339-351`、`:514-531` 只做部分配对集合检查；`ProjectionBuilder.java:65-76`、`:119-127` 会过滤缺 result 的 call 并接受孤儿 result；03 `:202-208`、`:376-383` 要求完整性与失败关闭 | G4 覆盖 reasoning 逐字/顺序/未截断、双向相邻配对、pending 边界，以及压缩收窄/no-op 与普通投影 fail-closed | 采纳正确，未允许静默过滤冒充成功 |
| 6 | `ProjectionBuilder.java:141-155`、`:196-226` 将显式 reasoning part 拼入 metadata 并改变值类型；03 `:311-319` 与 R26 `:203-210` 冻结消息级 metadata 唯一载体 | G4 要求全类型原样透传，退出非 canonical reasoning-part，无法证明 canonical 时 fail-closed，不拼接、不复制、不建第二表示 | 采纳正确，单一 metadata 事实表示保持不变 |
| 7 | `ConversationFactStore.java:187-251`、`:289-356` 和 `RunStore.java:7575-7592` 均经整文档 `cjson.decode/encode` 写回；03 `:319`、R26 `:206-207` 与规范 §3.4 要求协议无损 | G1 在原 ProtocolJson 文本上只更新服务端序号或目标计数，其余协议内容不重编码 | 采纳正确，没有新增镜像 JSON 或双写 |
| 8 | `ConversationFactStore.java:747-851`、`:2039-2060` 可静默少轮；`SpToolCallingManager.java:3918-3940` 将读取异常换为空 history；R14 `:113` 要求读后核对且不静默截断 | G1 对每个请求 turn 核对恰好一个有效 fact，缺失、空结果、损坏、短结果和数量不一致均 fail-closed，上层不再返回空 history | 采纳正确 |
| 8 的收窄 | `SpToolCallingManager.java:3929-3932` 的 10 轮读取用于挂起/结算持久化重建，实际模型投影另由 `ResilientChatService` 构造；R37 `:319` 的全量要求针对实际模型调用与压缩候选规划 | 清单 `:11` 明确不扩改该 10 轮读取，除非另有真实模型调用证据 | 收窄保留准确 |
| 9 | `ToolSchemaSnapshot.java:20-23`、`:52-60` 只保存 options 子集；`ContextSummaryClient.java:128-145` 用 builder 重建并丢字段；03 `:210-214`、`:336-340` 与 R37 `:320` 要求完整复用 | G2 保存完整不可变主请求 options，摘要只关闭内部工具执行 | 采纳正确，未清空或重排 tools/schema |
| 10 | `ContextSummaryClient.java:207-221` 在任意位置找标题并禁止后续重复词语；03 `:242` 只要求固定五段结构 | G2 改为真实标题行、固定顺序、恰好五个标题，正文允许相同词语，其余非法结构仍拒绝 | 采纳正确，没有新增关键词黑名单 |
| 11 | 固定 `0021` 只出现在模型提示和工具描述中；未核到宿主代码据此进行文本路由。04 `:22` 与规范 §5.4 禁止的是文本匹配意图/路由 | 清单 `:41` 明确不修改 `SYSTEM_PROMPT`、`AiTools`、`PromptRulePacks` | 驳回维持正确 |
| 12 | `ResilientChatService.java:5540`、`:5605`、`:5646-5660` 使用无界、实例本地、裸 sessionId `latestUsageAnchors`；03 `:88` 与 R37 `:321` 要求共享最近真实锚点 | G5 将锚点纳入既有 B1 会话事实和 24h 滑动生命周期，复用 owner/schema/guard/API 身份边界并删除本地 Map | 采纳正确，未新建第二 Store、审计台账或平行表示 |
| 13 | `RedisClusterScanSupport.java:53-58`、`:82-119` 按连接类型和节点扫描分支；`FileStorageMultiInstanceGuard.java:100-134` 与 `AppProperties.java:199-212` 使用 multiInstance/profile/JDBC 旁路；B0 `:27`、R6、规范 §6.13 禁止拓扑分支 | G3 对现役扫描使用同一有界抽象，文件路径校验统一应用于所有部署并删除开关 | 采纳正确 |
| 13 的收窄 | `RedisClusterTopologyGuard.java:34-72` 只在 cluster profile 校验显式种子节点，不建连接、不选择运行时实现、不做 standalone 降级 | 清单 `:24`、`:42` 明确不修改该 Guard | 收窄保留准确 |

## 四、G1–G5 可施工性与依赖

### G1：B1 JSON 保真与一致读取

- 生产边界准确限定为 `ConversationFactStore.java`、`RunStore.java` 的压缩次数脚本、`SpToolCallingManager.java` 的读取失败关闭。
- 序号-only 写回与 readTurns 数量/损坏校验可以在该边界内完成；无需新增 Redis key、Store 或兼容读。
- 前次审查 G1 测试已覆盖 metadata 全类型与空数组保真、sentinel 同形字符串、两类次数各只消费一次、TTL 不变、pipeline 短结果和 required pending 缺失，以及合法 10 轮持久化重建保持原行为。

### G2：请求/摘要 options、共享资源与五段结构

- `ResilientChatService.java` 只改最终 options 构造，`ToolSchemaSnapshot.java`/`ContextSummaryClient.java` 负责完整 options 快照和摘要复用，`ContextConfig.java` 与 `AiExecutorConfig.java` 承接共享资源装配，职责闭合。
- 共享资源要求同时保留上限、取消、超时、身份传播与有界停止，符合 R2/R7，不构成按摘要入口另设配额。
- 前次审查 G2 测试覆盖非 8192/null 的 provider/default/override/冻结快照来源、全部调用路径、完整 options 字段与 callbacks/schema 顺序、共享资源生命周期及五段正负例，无必要测试缺项。

### G3：拓扑中性退出

- 当前 `RedisChatMemoryRepository` 仍由 `AiModelConfig.java:74-97` 装配并注入现役类型，故按清单“仍有现役消费者”分支采用同一有界抽象；本组不扩改清单外的装配或控制器文件。
- `AppProperties.java` 与 `application.yml` 的 multiInstance 声明均属于清单所称“配置声明处”，文件边界完整。
- 测试同时要求 standalone/Cluster 一致的结果、错误和有界预算，以及所有部署统一绝对路径校验；真实 Cluster/多实例仍标为后续运行证据，不以静态审查冒充。

### G4：投影完整性、metadata 与压缩保护

- 三个文件正好对应当前缺陷落点；G1 提供一致且无损的事实输入，G2 提供完整 options/摘要契约，因此 `G4 = G1 + G2 之后` 的依赖合理。
- 前次审查 G4 测试覆盖 `P'<=T`、`P'>T`、`P'>W-O`，最新/pending 轮保护，配对与 reasoning 破坏负例，以及全类型 metadata 和多 tool_call 只在首条 assistant 恢复，能够防止退回静默过滤或第二表示。

### G5：预算观测与共享 usage 锚点

- `ConversationSnapshot.java` 只暴露既有 B1 快照中的同一锚点，`ConversationFactStore.java` 负责 owner/schema/guard、读写和生命周期；不得另建镜像 record、Store 或审计台账。
- `ResilientChatService.java` 与 `AiController.java` 复用最终投影和预算输入，故依赖 G1+G2+G4 合理，也避免与 G1/G2 同文件并发。
- 前次审查 G5 测试覆盖非零全分项与 pendingCard、未知锚点对外 null/unknown、实例 A 写实例 B 读、旧请求不得覆盖新锚点、同 sessionId 跨 tenant/user 隔离及 TTL/purge/owner 校验，必要行为完整。

## 五、边界与施工顺序最终确认

1. **10 轮读取**：保留有界持久化重建，不扩为全量；实际模型调用与压缩候选仍按 R37 读全量 B1 turns。
2. **固定提示示例**：第 11 项明确排除，不借反文本路由条款改写静态 prompt。
3. **Cluster 配置校验**：只修运行时拓扑分支，不动纯配置 Guard。
4. **usage 锚点**：复用 B1 会话事实、meta owner 与 API 鉴权；键名不塞 tenant/user，符合 R9，同时保留跨身份不可见。
5. **资源删除**：删除的是摘要私有池、专属饱和结局和本地无界 Map；线程、队列、连接、超时、停止及扫描预算仍必须有界。
6. **record/metadata 表示**：消息级 metadata 是唯一载体，usage 锚点也只有 B1 快照这一份事实表示；不新增第二 record 镜像、兼容适配或双读双写。
7. **串行约束**：G1 等 degraded/64 键续期和终态/RunStore 当前施工释放文件；G2 等 live/B1 消息身份施工释放 `ResilientChatService`；G4 等 G1+G2；G5 等 G1+G2+G4；G3 可独立施工、审查和提交。该顺序能避免同文件并发并满足功能依赖。
8. **验证纪律**：清单 `:44` 要求每个行为先 RED 后 GREEN，并引用前次审查 G1–G5 测试矩阵。本次仅批准设计，不宣称任何施工测试、真实模型、真实 Redis Cluster 或多实例验收已经通过。

## 六、批准

最终清单没有未裁决的规格冲突、缺失的必要生产文件或必要测试，可直接按既定依赖串行施工。

**DESIGN_APPROVED**
