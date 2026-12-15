# SCAN/purge键发现根治方案（K3 第2次修订稿）

证据：`remediation-scan-ds-review.md` 与独立K3 `remediation-scan-fix-k3-review.md` 两轮意见。目标是统一run索引、计数、跨调用有界推进和清理，消除guard-only owner缺失及全部目标SCAN。

## 1. 会话槽内唯一索引与计数

- `ai:v1:{c:<cid>}:runs` ZSET：member=runId，score=创建/终态时间；仅作runId枚举面，不进入状态/恢复/投影判据。
- `ai:v1:{c:<cid>}:run-count` STRING：仅作删除协调计数，不是业务第二事实源。会话创建脚本在同一原子边界物化meta与run-count=0并赋予TTL，禁止meta已建而count未建的中间态。
- run创建脚本仅在run JSON由不存在变为创建成功时同时ZADD新member并INCR；created=false、精确重放及未知回包后的重试不得再次计数。并发创建必须保持ZCARD==run-count。
- 普通保存与TerminalCommit只更新既有member score及所需TTL，不改变count；TerminalCommit在同一COMMIT_SCRIPT内完成runs/count簿记，首次与精确重放均不改变count。
- 删除脚本先校验当前count>0且与待删member一致，再仅在实际ZREM该member时DECR，并同拍删除run/runState/ack/terminalAttempt/terminalReceipt；重复删除不得再次DECR。禁止先产生负count再报错。count<0、null、部分结果不可判定或owner/fence/epoch不符均失败关闭。
- 全部旧 `ai:session:runs` 消费者迁移：active候选回退、current fallback、登记/续期/删除脚本、RedisConversationEventStore及RunStore全部活动读写。完成后删除旧活动索引，不做旧数据迁移、双读双写或新旧索引并存。

## 2. 完整判定表（meta存在与缺失均适用）

| run-count | runs ZSET / ZCARD | 结局 |
| --- | --- | --- |
| 缺失、读取null、非数字、负数 | 任意 | fail-closed，保留meta/guard/due/index/count，不返回completed、不推进PURGED |
| 0 | ZCARD=0（ZSET不存在合法） | 仅此时允许按零run清理 |
| 0 | ZCARD>0或页读取含member | fail-closed |
| >0 | ZSET缺失、ZCARD!=count、页null/非法runId | fail-closed |
| >0 | ZCARD==count且分页成功 | 只处理本批，完成后复核 |

count/ZCARD/首页以同一Lua同拍读取或可复核读取；并发变化继续失败关闭，不能把一次空响应当零run。不得再出现userId=null跳过runKeys、SYSTEM_USER_ID拼旧owner索引或meta缺失直接completed。

## 3. TTL不变量

- count>0时，run-count与runs ZSET的有效发现期必须覆盖所有仍可能存在的run/runState/ack/terminalAttempt/terminalReceipt，不得先于其中任意一个过期；创建、普通写、TerminalCommit、attempt/receipt写入时同拍做PTTL/GT对齐。
- run活动deadline+5min、终态1h保持现有语义；真实活动只续会话侧count/index，不延长终态run，也不延长stream/run lease/compaction lease。后台replay/reattach/poll/SSE/heartbeat/sweeper不续期。
- 无guard的零run会话，count=0初始及真实活动续期均使用meta的B0 `expiresAt+5min` 档，不得在meta仍存在时先过期。无run只允许count键存在，续期不得重建空ZSET。
- guard建立时，count与尚存runs ZSET都续到不短于guard清理窗口；续期失败本次purge失败并保留due。即使due已删除，count=0也必须在整个PURGED guard窗口保留，供显式DELETE/sweeper幂等重删证明零run，最后随guard到期回收，不得提前删除。
- 所有键创建即带TTL，续期使用PTTL/GT、裸键处理、每批64及写后核验；不得复活已过期/删除run或已清空ZSET。count缺失/读取失败仍按判定表，不得默认零run。
- 真实Redis分别在创建、活动、首次终态、终态重放、guard建立、due删除和失败重试后读取per-run键、runs、count、guard的PTTL，证明count/index不先于任何per-run键过期。

## 4. 跨调用有界推进与预算

- 全部run读取使用ZCARD+ZRANGE/ZREVRANGE，禁止SMEMBERS/SSCAN/ZSCAN/SCAN/KEYS。每页≤100，每个删除子批≤64。
- previousTerminalRun与closeActiveRuns使用同类跨调用游标，保存 `purpose + score + runId + headVersion + expectedCount`，可放在同槽 `ai:v1:{c:<cid>}:purge-scan-cursor` HASH，TTL=5min。每次调用最多处理100个候选，下一次从上次位置继续而不是重读首页；只有完整遍历才能返回“无匹配”。
- headVersion/count变化使游标失效时删除游标并本次失败关闭；下一次调用可显式从最新端重新扫描，禁止静默反复从首页循环。游标只是调度提示，不是业务事实源。并发改分/成员变化导致无法确认时同样失败关闭。
- 每次purge调用最多处理100个run。预算拆分为：三类内核键合计≤300；RunStore.deleteRun的其他run/runState等键族≤600；run lease≤100；claim三键≤300；会话级键≤64。达到任一上限返回可重试结果，不得返回completed，不得宣称300是全部删除量。
- 删除采用“每次重读当前阶段首页→原子删除该批并ZREM/DECR→复核”，禁止ZREM后递增offset跳项。closeActiveRuns使用上述跨调用游标跳过终态候选，前100均终态、第101个活动run时连续重试仍能到达；count=0/ZCARD=0且所有残余核验成功才可completed。
- 页null、非法member、receipt读取失败、预算耗尽或最终一致性无法确认统一失败关闭。跨purge重试按游标/首页推进，最终可完成且不残留。
- pending/feedback全量entries不在本批扩改，登记给后续有界读取批次，不新增另一套分页协议。

## 5. 必测与文件边界

先RED后GREEN：
- 会话创建无count中间态；创建未知回包重放、并发创建、删除重放、并发删除、TerminalCommit首次/重放均保持ZCARD==run-count；删除前先拒count=0/负count。
- count缺失/null/非法/负数全部失败关闭；0+空索引合法，0+有member失败；meta-gone有ack/attempt/receipt不得completed；guard-only不猜owner。
- previousTerminalRun目标在第101名后，跨调用最终命中；游标失效先失败一次再重启；真正无匹配须完整遍历。
- closeActiveRuns前100均终态、第101个活动run时连续重试最终完成；超过100 run、各类键预算截断、同页ZREM不跳项、score并列、并发终态改分、部分失败后count/ZCARD复核与最终completed。
- 创建/活动/终态/guard/due删除/重试后的PTTL支配关系；零run无guard生命周期及due后重删；无SMEMBERS/SSCAN/ZSCAN/SCAN调用；原brief真实Redis用例在6391执行，真实Cluster/多实例/滚动未执行则NOT_RUN。

文件：`RunStore`、`TerminalCommit`、`RedisConversationEventStore`、`ConversationFactStore`、`ConversationPurgeService`及直接测试；不改guard结构、旧session anchor、消息身份或终态业务语义。帧级增量投影等待本批释放RedisConversationEventStore后实施。
