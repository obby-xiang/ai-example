# SCAN 跨调用游标阻断返修方案

## 依据与边界

- 原批准方案：`remediation-scan-fix-plan.md` 第 4–5 节。
- 施工报告：`remediation-scan-fix-report.md`。
- 独立 DeepSeek 审查：`<WORK_ROOT>/_ai-remediation-logs/scan-fix/remediation-scan-ds-implementation-review.md`；若实际报告路径不同，以主控提供的审查输出绝对路径为准。
- 本批只关闭审查发现的游标提前推进、并发改分漏扫、purge 异常出口和证据/注释漂移；不改变 run 索引/count 业务语义、guard 结构、终态协议或其他批次文件。

## 1. 索引代次：所有顺序变化均可检测

1. 新增会话槽 STRING `ai:v1:{c:<cid>}:run-index-version`，与 `run-count` 同时创建为 `0`，同槽、同生命周期；它是游标一致性代次，不是业务事实源。
2. `ConversationFactStore.CREATE_SCRIPT` 同原子物化 meta、run-count=0、run-index-version=0，并赋予相同发现期 TTL；同步修正 CREATE_SCRIPT 的 KEYS 注释。
3. `run-index-version` 缺失、非整数、负数时，所有 run 创建/保存/终态/删除/游标读取均失败关闭，禁止隐式重建。
4. 每个会新增 member、删除 member 或更新 score 的 Lua 写路径，在任何写前先校验代次键合法；实际索引写成功后同脚本 `INCR run-index-version`。同一 score 的重放也允许保守递增，宁可让扫描重试，不得漏报变化。
5. count/runs 的 PTTL/GT 对齐必须同时覆盖 run-index-version；guard 建立后三代次/计数/索引键都不得先于 guard 窗口过期。零 run 会话不创建空 ZSET。
6. 所有直接构造 runs/count 的测试 fixture 同步物化合法代次；不得为缺少新键保留生产兼容分支。

## 2. 两阶段游标：读页不推进，处理成功后提交

将当前单个 `RUN_INDEX_PAGE_SCRIPT` 拆成“读取/登记待处理页”和“CAS 完成页”两个同槽脚本。

### 2.1 读取页

- 同拍校验 count、ZCARD、run-index-version、可选 expectedHeadVersion。
- 游标已提交位置仍保存 `purpose + score + runId + headVersion + expectedCount + indexVersion`；purpose 不同按原规则重置，代次/count/head/游标 member 不一致则删除游标并本次失败关闭。
- 读取当前页（每页最多 100），**不得修改已提交游标位置，不得提前删除末页游标**。
- 脚本生成本页唯一 pendingToken，并把 pendingToken、purpose、页末 score/runId、exhausted、headVersion、expectedCount、indexVersion 写入同一 cursor HASH 的独立 pending 字段，TTL 5 分钟。新读取可替换尚未提交的 pendingToken，但已提交位置不变。
- `SessionRunPage` 增加仅供提交的 `pendingToken`；不得让调用方伪造页末位置或代次，提交脚本以 Redis 中 pending 字段为准。

### 2.2 成功处理后提交

- 新增 `completeRunIndexPage(redis, conversationId, purpose, page, advance)`。
- 提交脚本再次校验 count/ZCARD、run-index-version、headVersion，并要求 cursor HASH 中 pendingToken/purpose 与本次 page 完全一致；任一不匹配返回失败，Java 统一抛 `AiStateUnavailableException`，不得当成已处理。
- `advance=true`：未穷尽时把已提交位置原子推进到 pending 页末并清除 pending 字段；穷尽时删除游标。`advance=false`：仅校验后删除游标，用于 previousTerminalRun 已找到匹配、无需继续扫描的出口。
- 页内任一条目解析、receipt 读取、active run 读取/expire/回读失败时不得调用提交；pendingToken 可保留，但已提交位置必须原地不动，后续读取重读同一页。

## 3. 两个调用方的明确出口

### previousTerminalRun

- 整页 receipt 全部成功解析后再提交。
- 无匹配且未穷尽：`advance=true` 提交本页，然后仍按现有有界契约抛出“scan incomplete”，下次调用继续。
- 无匹配且穷尽：提交并删除游标后才允许返回 null。
- 找到匹配：完成本页处理后以 `advance=false` 校验并清除游标，再返回原匹配结果；多匹配与唯一匹配语义不变。
- receipt null/异常、页解析异常均不提交，重试不得跳过本页剩余候选。

### closeActiveRuns

- 首读、`recovery.expire`、回读全部纳入同一失败隔离；异常统一 WARN + `PurgeOutcome.retry("ACTIVE_RUN", ...)`，保留 due/guard/TTL，不允许异常绕过标准重试出口。
- 仅当本页全部 run 均为终态或已成功 expire 并回读确认后才提交。
- 未穷尽提交后返回 `RETRY ACTIVE_RUN_LIMIT`；穷尽提交后才允许进入后续 guard/delete 阶段。
- 任一活动 run 未收口、读取失败或页解析失败均不提交，下一拍重读同页。

## 4. 必测（先 RED 后 GREEN）

真实 Redis 固定 6391，独立 target，不与其他 Maven 共享 `backend/target`：

1. previousTerminalRun 页内第 k 个 receipt 读取失败后游标不前进；修复故障后重试仍处理该页剩余候选并命中目标。
2. closeActiveRuns 页内第 k 个活动 run 首读/expire/回读失败均返回标准 RETRY、游标不前进；重试不跳过任何活动 run，最终才能完成。
3. 非法 member/score 解析失败后游标不前进。
4. 非游标 member 在两次调用之间改分并跨过游标：run-index-version 变化使本次读取失败关闭；下一次从明确的新代次重新开始，不得漏扫。
5. pendingToken 不匹配、count/headVersion/indexVersion 变化均提交失败，不得推进或删除新游标。
6. 第 101+ 候选、score 并列、真正无匹配完整遍历保持通过。
7. 创建/活动/终态/重放/删除/guard/due 后 run-index-version 与 count/runs 的 PTTL 支配关系通过。
8. 原 SCAN 417 项定向回归全部重跑；逐项核对失败，不沿用旧 GREEN。

## 5. 报告修正与文件范围

- 将施工报告中“5 个其他失败”改为“5 个测试类/6 个失败用例”；如实补充 broader run 为 1811 tests、82 failed，且包含 Spring 上下文连锁，不得概括成 5 个既有失败。
- 文件仅限：`RunStore`、`TerminalCommit`、`RedisConversationEventStore`、`ConversationFactStore`、`ConversationPurgeService`、上述直接测试/测试替身、SCAN 报告与本方案/审查报告。
- 完成后必须独立 DeepSeek 复审，再独立 K3 终审；通过前不得提交。真实 Cluster、多实例、滚动、全量后端和 E2E 未执行则继续标 NOT_RUN。
