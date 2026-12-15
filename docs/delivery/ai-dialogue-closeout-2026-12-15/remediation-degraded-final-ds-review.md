# degraded 与 64 键续期最终包独立 DeepSeek 审查

- 审查者：`agent-405` / `DeepSeek/deepseek-flash`，未参与施工。
- 身份：`{"agentId":"agent-405","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-405","usageModel":"DeepSeek/deepseek-flash","usageTime":1797329509402}`。
- 基准：`446df0a388b1c96ea311278ddd7a9eaf47890336`。
- 最终包：`review-packages/remediation-degraded-final.diff/.stat`，35 文件（生产 8 + 测试 27），1755 insertions / 183 deletions。
- 完整原始输出：`<USER_HOME>/.kimi-code/sessions/wd_temp_38dcbf7ced2f/session_620760b8-0817-4616-8d5f-ce89b693aaa0/agents/main/tasks/agent-egw8jc4c/output.log`。
- 方式：只读静态审查与日志核对，未修改或运行动态验证。

## Verdict

- SPEC：**APPROVED**
- QUALITY：**CHANGES_REQUIRED**
- FINAL：**CHANGES_REQUIRED**

唯一阻断：`ConversationFactStore.load` 在本批新增改动后为 51 行，超过项目 50 行硬门槛；HEAD 原方法 47 行，本批 null 分支 +3、degraded 局部变量 +1，属于新增越界。必须按职责收敛至 ≤50 行，保持 meta null 失败关闭、真实空 Map 语义、degraded 传播和 guard/version 校验不变，并更新报告和最终包；不得借旧代码或补充说明绕过。

## 已通过的核对

1. load/loadTail 的 meta null 经 WARN + AiStateUnavailableException 失败关闭；真实空 Map 保持 absent/expired/owner 语义。只有确定 turn 的 HMGET 正常返回且 fact 缺失才 degraded，其余 null/空短页/畸形/损坏/Redis/guard/owner/version 异常失败关闭。
2. degraded 贯穿 ConversationSnapshot、ProjectionBuilder 输入投影、ConversationViewSnapshot、终态、事件物化、活动 run 切换和 /history；构造迁移完整，无兼容重载。
3. Snapshot GET 保持单物化 JSON，生产 Controller 的 R34 活动续期未删除；测试分别断言投影读取无 load/loadTail/turn pipeline/projector/append/head/replay，续期 recordUserActivity/ownerAccess/touchActivity 各两次，position/stream 不变。
4. 64 键分批、expectedTotal、逐键结果、零 turn turns +5min、optional +30min、PTTL 只增不减均符合批准方案。
5. 35 文件纯包未混入 D21、SCAN、Track B、KB、G4 hunk；其余方法长度、公共 API、异常日志未见阻断。

## 证据核对

- `red-meta-null.log`：28 tests，2 failures，正是两个 meta-null 新用例。
- `green-meta-null.log`：423 main + 794 test 编译，28/28。
- `green-degraded-realredis.log`：3/3，真实 Redis 6391。
- `green-degraded-all.log`：196/196。
- 这些动态结果基于共享工作树多批次源码，不是 35 文件 pure post-image 的独立干净目录结果；提交前应补 pure post-image 编译/复测或明确保留该证据边界，由 K3 审查决定是否满足交付。
- 全量后端、Cluster、多实例、滚动、性能、真实模型、浏览器 E2E、前端、提交前 IDEA Reformat/Checkstyle/PMD 和规范指纹均按各自实际状态保留，不能外推。

非阻断边界：Lua 写阶段异常不提供已完成写入的回滚；loadTail 无 count，无法检测短页，只校验 null/超长页。两者与既有/批准边界一致。
