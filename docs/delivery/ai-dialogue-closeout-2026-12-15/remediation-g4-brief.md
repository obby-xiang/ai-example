# G4：投影完整性、metadata与压缩保护施工brief

实际施工仓库：`<REPO_ROOT>`。禁止提交/暂存/推送。
最终方案：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-context-final-plan.md`
独立K3批准：同目录 `remediation-context-final-k3-approval.md`（DESIGN_APPROVED）。严格G4及测试矩阵，G1/G2已合入。

生产范围仅 `ModelCallPreparer.java`、`CompactionPlanner.java`、`ProjectionBuilder.java` 及直接测试：
- 发布成功后以新投影和预算重算P'；P'>T即进入规定的溢出最小化与最终判定，不得只看初始overflow或W-O。`finishWithoutSummary`不得因普通P>T+NOT_WORTH擅自最小化。
- 最新完整闭合turn的非reasoning内容始终保护；只有二级溢出可收缩其tool result，不能覆盖正文或其他非reasoning内容。pending轮及之后始终保护。
- 压缩dry-run和纯投影执行结构化完整性：保留轮reasoning逐字/顺序/未截断，闭合历史tool call/result双向且相邻配对，pending只保留{id,type,status}业务文本，摘要delta不含reasoning/pending原始卡。压缩失败收窄候选，仍失败no-op；普通投影闭合异常fail-closed，不得过滤call或保留孤儿result。
- metadata全类型原样透传，不合并/拼接/覆盖reasoningContent，不把part payload拼进metadata；退出非canonical reasoning-part输入，无法证明canonical时失败关闭，不建第二表示。

先RED后GREEN：P'≤T、P'>T、P'>W-O，最新/pending轮保护，缺call/result/交错/跨轮配对/reasoning破坏，metadata字符串/非字符串/嵌套数组、多tool_call只在首条assistant恢复metadata。保留Track A canonical toolCallId规则，不回退。
Maven独立target `<WORK_ROOT>/_ai-remediation-targets/g4`，日志 `<WORK_ROOT>/_ai-remediation-logs/g4/`。生产Read+Edit，禁止replace_all/脚本修改/CU/IDEA apply_patch。
报告：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-g4-report.md`，含独立功能逻辑变化清单、RED/GREEN、文件与NOT_RUN。
