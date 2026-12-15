# 03/04 原方案偏差最终施工清单（K3 裁决）

本清单采用独立 K3 `agent-1832` 的收窄审查结果，不采用 DeepSeek 原报告的扩大部分。审查全文与逐项代码/规格依据：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-context-k3-review.md`。

## 施工组与依赖

1. **G1：B1 JSON 保真与一致读取**（项 7、8）
   - 文件：`ConversationFactStore.java`；`RunStore.java` 仅压缩次数脚本；`SpToolCallingManager.java` 仅读取失败关闭。
   - append/replace 写回只在原 ProtocolJson 文本更新服务端序号，metadata 和其他协议内容不得经 cjson 重编码；压缩次数脚本同样只改目标计数。
   - load/loadTail 对每个请求 turn 核对恰好一个有效 fact，任何缺失、空结果、损坏或数量不一致 fail-closed；`b1History` 不得把读取异常换为空 history。
   - 不把持久化重建的 10 轮读取扩成全量，除非另有真实模型调用证据。

2. **G2：请求/摘要 options、共享资源与五段结构**（项 1、3、9、10）
   - 文件：`ResilientChatService.java` 仅最终 options 构造；`ToolSchemaSnapshot.java`；`ContextSummaryClient.java`；`ContextConfig.java`；共享资源落点 `AiExecutorConfig.java`。
   - 所有主请求/续跑/重试/摘要最终 wire `max_tokens=8192`，不受 provider 默认、全局设置或请求覆盖影响。
   - 快照保留完整不可变主请求 options；摘要复用完整 options，只关闭内部工具执行。
   - 删除摘要私有 4 线程/8 队列及专属饱和结局，主对话/摘要共享同一有界、可停止资源规则，不得改成无界线程或队列。
   - 五段摘要按真实标题行、固定顺序、恰好五个标题校验；正文可出现相同词语，其他非法结构仍拒绝。

3. **G3：拓扑中性退出**（项 13）
   - 文件：`RedisClusterScanSupport.java` 及当前唯一消费者 `RedisChatMemoryRepository.java`；`FileStorageMultiInstanceGuard.java`；`AppProperties.java` 和 multiInstance 配置声明处。
   - AI 旧扫描/会话枚举按旧链删除纪律退出；仍有现役消费者时使用同一有界抽象，不按连接类型/节点数选择实现。
   - 文件存储路径校验统一应用于所有部署，删除 multiInstance 开关及 profile/JDBC 旁路。
   - 不修改 `RedisClusterTopologyGuard` 的纯配置校验。

4. **G4：投影完整性、metadata 与压缩保护**（项 4、5、6），前置 G1+G2。
   - 文件：`ModelCallPreparer.java`、`CompactionPlanner.java`、`ProjectionBuilder.java`。
   - 发布后重算 `P'`；`P'>T` 进入规定的溢出最小化和最终判定，不能只看初始 overflow 或 `W-O`。
   - 最新完整闭合轮非 reasoning 内容始终保护；只有二级溢出可收缩其 tool result。pending 及之后始终保护。
   - 闭合历史 reasoning 逐字/顺序/未截断，tool call/result 双向且相邻配对；普通投影异常 fail-closed，压缩收窄候选或 no-op，不能静默过滤。
   - metadata 全类型原样透传，退出非 canonical reasoning-part 输入，无法证明 canonical 时 fail-closed，不拼接、不复制、不另建第二表示。

5. **G5：预算观测与共享 usage 锚点**（项 2、12及死代码），前置 G1+G2+G4。
   - 文件：`ResilientChatService.java`、`AiController.java`、`ConversationFactStore.java`、`ConversationSnapshot.java`。
   - `done.context` 与 `/context` 使用完整 `C_sys/C_tools/C_biz/C_reason/C_safe` 和同一预算公式；未知 `P` 对外为 null/unknown 且标来源，不得输出 -1 或伪造 measured。
   - 最近真实锚点纳入既有 B1 会话事实与 24h 滑动生命周期，复用 owner/schema/guard/API 身份边界；删除无界本地裸 sessionId Map。不得新建第二 Store、审计台账或把 tenant/user 塞回键名。
   - 清理 `PROJECTION_RECENT_TURNS/windowTurns` 死代码。

## 明确排除

- 第 11 项驳回：不修改 `SYSTEM_PROMPT`、`AiTools`、`PromptRulePacks` 的静态示例。
- 不修改 `RedisClusterTopologyGuard` 纯配置校验。
- 不新增第二 Store、镜像 JSON、兼容适配器、手工压缩 API/UI、额外后台任务、新依赖、双读双写或新旧活动链。
- 每个行为先 RED 后 GREEN；测试范围按审查报告 G1–G5 清单逐项覆盖，不能用静态审查冒充动态通过。

## 与当前整改批次的串行约束

- G1 必须等当前 degraded/64 键续期和终态/RunStore 施工完成并审查后，避免同文件并发。
- G2 必须等当前 live/B1 消息身份施工释放 `ResilientChatService`。
- G4 等 G1+G2；G5 等 G1+G2+G4。
- G3 文件无当前占用，可独立施工、独立审查和提交。
