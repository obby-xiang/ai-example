# SCAN 跨调用游标返修方案：独立 K3.1 Pro 审查

## 结论

**DESIGN_APPROVED**

## 必须修正项

无。

方案已完整覆盖本批阻断，未新增施工要求：

- `remediation-scan-cursor-fix-plan.md:21-36` 将读页与提交分离；读取只登记 pendingToken，不改变已提交位置。页内解析、receipt、active run 首读/expire/回读失败均不提交，后续读取重读同页，关闭页内失败跳过。
- `remediation-scan-cursor-fix-plan.md:12-17` 的 `run-index-version` 与 run-count 同槽创建、校验和续期；`remediation-scan-cursor-fix-plan.md:15` 要求每个新增 member、删除 member 或更新 score 的 Lua 写路径同拍递增代次，覆盖非游标 member 改分跨游标。该键仅作游标一致性代次，不进入状态、恢复、投影或业务判定，不构成第二业务事实源。
- `remediation-scan-cursor-fix-plan.md:28-35,63` 以 Redis 中 pending 字段为提交依据，CAS 同时核对 pendingToken、purpose、count/ZCARD、headVersion、indexVersion；新读取替换 pending 后，旧调用提交失败，且不得推进或删除新游标，关闭并发提交覆盖。
- previousTerminalRun 在整页 receipt 成功处理后才提交；无匹配未穷尽使用 `advance=true` 后继续以有界失败出口结束本次调用，穷尽提交后才返回 null，找到匹配则以 `advance=false` 校验并清除游标后再返回原结果，多匹配语义不变。该出口明确可施工。
- closeActiveRuns 将首读、expire、回读统一纳入 WARN+RETRY；只有全页候选均为终态或已成功 expire 并回读确认后才提交。未穷尽提交后返回 `RETRY ACTIVE_RUN_LIMIT`，穷尽提交后才进入 guard/delete。按 `remediation-scan-cursor-fix-plan.md:51-53`，count=0 的空页同样须完成穷尽提交后才能返回成功，不能沿用当前 `ConversationPurgeService.java:185-190` 的空页直接成功出口。
- 新键均位于 `{c:<cid>}` 会话槽；代次与 count/runs 同步执行 PTTL/GT 和 guard 窗口对齐，游标/pending 保持 5 分钟 TTL；每页最多 100、失败关闭及原删除预算不变。方案同时要求同步 CREATE_SCRIPT 注释和测试 fixture，不为缺少代次键增加兼容分支。
- DS 提出的 closeActiveRuns 异常出口、报告失败数量和 CREATE_SCRIPT 注释漂移也已分别纳入 `remediation-scan-cursor-fix-plan.md:50,68-71`。

本次为静态方案审查，未修改生产/测试文件，未运行测试，未执行 Git 写操作。真实 Redis 6391 的新增 RED/GREEN、原 417 项定向回归及后续独立复审仍须按方案实际执行；真实 Cluster、多实例、滚动、全量后端和 E2E 未执行时继续标记 NOT_RUN。

身份自证：`agentId=agent-1840`，`modelAlias=usageModel=kimi-code/k3.1-pro`，`usageAgentId=agent-1840`，`usageTime=1797328627475`。
