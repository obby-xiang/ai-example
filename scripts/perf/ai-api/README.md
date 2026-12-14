# 核心 AI 对话接口覆盖工具

`core-coverage.mjs` 使用 Node 内置 `fetch`，对 25 个核心 AI 对话 HTTP 路由逐项执行真实请求、计时和语义断言。它不是路径清单或健康检查脚本：任一项未执行、未断言、失败或清理失败都会使退出码非零。

`EVAL_ENABLE_API_LOAD=true` 时，脚本在 25 项覆盖之外追加一个可选的 API 负载阶段（22 个负载条目）。该阶段默认关闭；关闭时不发起任何负载请求，也不改变 25 项的请求数量和覆盖判定。

## 范围

纳入：

- `AiController` 当前会话级路由：`/chat`、版本化 `POST /confirm`、`POST /frontend-tool-result`、`POST /frontend-tool-claim`、取消、runs、history、context、health、pending、`POST /feedback`，以及会话级 `GET /conversations/{conversationId}/snapshot`、`/events`、`/stream`（SSE）、`/feedback`。
- `AiSessionPurgeController`、`AiSessionController`（含 `GET /api/ai/session/{sessionId}/status`）、`AiToolsController`、`TenantDirectoryController`。
- KB 的 `GET /api/ai/kb/status` 与 `GET /api/ai/kb/docs`；知识检索通过真实 `/api/ai/chat` 的 `kb_search` 帧验证。

排除：

- `AiConfigController` 的全部接口。
- `POST /api/ai/kb/reload`，因为重建索引属于配置操作。
- 已删除的旧路由：`GET /api/ai/runs/current`、`GET /api/ai/events/{runId}`（含 `probe=1`/406）、`GET /api/ai/startup-resume`、`POST /api/ai/startup-resume/scan`、`POST /api/ai/runs/{runId}/resume`、`GET /api/ai/feedback`、表单附件及选项 source 路由。
- 普通 Task/Job 业务接口；它们只允许作为创建结果清理手段，不计入覆盖。

没有静默可选项。模型若未产生预期的 `create_task` 确认、后续 `navigate_to` 或 KB 检索，脚本会显式失败，而不会把 404、409 或 `NOT_RUN` 记为覆盖成功。

所有 `sessionId` 必须为正十进制 `long` 字符串；主会话与生命周期会话由 `POST /api/ai/session` 取号创建，独立负载/预取消会话使用合法数字会话号。

## 执行

前置条件：隔离的后端、Redis 与模型服务均已启动；不得在正式环境执行。脚本不启停服务，不读取或保存密钥。

```bash
export BASE_URL=http://127.0.0.1:8081
export EVAL_ISOLATED_ENV=true
export EVAL_ALLOW_WRITES=true
export EVAL_CONFIRM_REMOTE=true       # 非本机地址时必须；本机可省略
export TENANT_ID=1
export USER_ID=101
export EVAL_MODEL_CONCURRENCY=6      # 脚本侧调度值，1..10；不表示生产限流或配额
export COVERAGE_PREFIX=core-r1        # 可选，clientRequestId/反馈 messageId 等隔离前缀
export OUT_DIR=<PERF_OUTPUT_DIR>   # 必须在仓库外

# 真实 Redis 只读 pre/post 校验（不做会得到 NOT_RUN，不能整体 PASS）
export EVAL_ENABLE_REDIS_VERIFY=true
export REDIS_HOST=127.0.0.1
export REDIS_PORT=6379
export REDIS_DB=0

# 可选 API 负载阶段；默认关闭
export EVAL_ENABLE_API_LOAD=true
export EVAL_API_CONCURRENCY=4         # 可选，1..16，默认 4
export EVAL_API_LOAD_REQUESTS=8       # 可选，1..100，每接口逻辑请求数，默认 8

node scripts/perf/ai-api/core-coverage.mjs
```

## 输出

输出为 `$OUT_DIR/coverage-results.json`，逐项包含：

- `method/path/latencyMs/httpStatus/assertions/error/cleanup`；
- `configured` 与 `modelConcurrencyConfigured`（同一配置值）、`independentModelWorkers=6` 以及 `maxObservedInFlight`；
- `modelCircuitBreaker.failed/phase/error/modelInFlight/slotsNotSafelyReleased`，用于保留脚本侧熔断及未安全释放名额的事实；
- `coverage.complete`、`notRun`、`cleanup`、`cleanupErrors`（合并）、`coreCleanupErrors`（原始 25 项 scope）和致命错误；
- `load` 段（见下）。

只有 25 项全部真实执行且断言通过、清理也完成、脚本侧模型调度未熔断，并且启用时的负载阶段也通过，`coverage.complete=true`。`maxObservedInFlight` 不得超过脚本配置值，配置值不得超过 10；该配置仅是客户端调度，不是生产限流器证据。

### load 段

`load` 与 `coverage` 平级，避免把负载结果混入 25 项覆盖：

- `enabled`：是否启用负载阶段。
- `ran`：是否真正进入负载阶段。
- `status`：`PASS` / `FAIL` / `NOT_RUN`。关闭时固定 `NOT_RUN`；启用但未到达时也是 `NOT_RUN`，且 `complete=false`。
- `config.concurrency`、`config.requestsPerEndpoint`：本次配置。
- `maxObservedApiInFlight`：负载阶段任务在途数的实际峰值（不是精确 HTTP 连接数），不会超过 `EVAL_API_CONCURRENCY`。
- `skipped`：所有条目 `skipped` 的合计；仅配对 DELETE 在部分/全部会话创建失败时产生。
- `scriptTimeoutCancelled`：脚本自身超时并主动取消的次数，单列但不计入成功；这些尝试仍计入 `failed`，条目和 load 仍为 FAIL。
- `planned`：计划中的全部负载条目键名。
- `complete`：关闭时为 `null`；启用时必须所有条目 PASS（或零目标的配对 DELETE 为 SKIPPED）、`load.cleanupErrors` 为空、无负载致命错误，并且 Cluster 模式下逐主节点命令增量采集成功才为 `true`。
- `endpoints`：按条目键名组织，每条包含：
  - `route/variant/scenario/modelGate/serial`；
  - `configured/requested/completed/failed/scriptTimeoutCancelled/skipped`；
  - `latencyMs.p50/p95/min/max/mean`；
  - `httpStatuses`，例如 `{"200":8}`；
  - `errors[]`（`index/httpStatus/message/classification/realCode/runId/evidencePath`，消息截断到 500 字符）；`realCode` 保留服务端真实终帧码，不把 `AI_RUN_CANCELLED` 改写成模型错误；
  - `status` 与 `durationMs`。
- `clusterCommandStats`：Cluster 逐主节点压测前后命令快照及本次增量，见下文；非 Cluster 或 load 未执行为 `NOT_RUN`。
- `cleanup.done/detail`、`cleanupErrors`（仅负载清理）、`fatalError`、`notes`。

脚本不再包含 `attachmentEvidence` 或附件上传 workflow；已删除的表单附件/选项 source 路由不在负载或覆盖计划中。

`configured`/`requested` 是计划与已启动的**逻辑操作数**，不是“每个都一定拿到 HTTP 响应”。配对 DELETE 的 `configured=requested=成功创建的会话数`，`skipped=EVAL_API_LOAD_REQUESTS-成功创建数`；`httpStatuses` 只统计真正收到的 HTTP 响应。零目标的 DELETE 记为 `SKIPPED`，不是 PASS/FAIL。

延迟统计口径：`p50/p95` 使用 nearest-rank（`ceil(p/100 * n) - 1`），返回真实样本值；`mean` 保留两位小数；只统计断言通过的成功请求。`httpStatuses` 记录所有拿到 HTTP 响应的尝试（成功和失败都计）。失败请求另见 `errors`。

**未实际运行不代表 PASS。** 关闭、未到达、条目缺失、请求数不足、任一失败或清理失败都会留下 `NOT_RUN`/`FAIL` 或 `complete=false`，不会生成绿色结果。关闭或未到达时 `cleanup.detail` 固定为 `no load-created resources`，不会写成“已清理”。

## 可选 API 负载阶段

### 参数

| 变量 | 默认 | 允许范围 | 语义 |
| --- | --- | --- | --- |
| `EVAL_ENABLE_API_LOAD` | 关闭 | 仅字面量 `true`（大小写不敏感） | 启用负载阶段；其它值一律视为关闭 |
| `EVAL_API_CONCURRENCY` | 4 | 1..16 | 全部负载请求共享的全局在途上限 |
| `EVAL_API_LOAD_REQUESTS` | 8 | 1..100 | 每个负载条目的逻辑请求数；配对 DELETE 以成功创建数为实际 configured |

显式设置非法值会立即失败，即使 `EVAL_ENABLE_API_LOAD` 未开启。未设置时使用默认值。

非串行条目会真实发起 `EVAL_API_LOAD_REQUESTS` 次请求，worker 池在任务启动时同步占位，实际并发达到 `min(请求数, EVAL_API_CONCURRENCY)`。串行条目（仅 `POST /api/ai/session`）逐条发起 N 次请求，单条在途不超过 1；配对 DELETE 的 configured 可能小于 N，差额记入 `skipped`。`maxObservedApiInFlight` 记录的是负载任务在途峰值，不是精确的 HTTP 连接数峰值。

### 负载如何构造

共享 `mainSession` / 已取消的最终 `mainRun`（`confirm APPROVE` 后产生的同 turn 续跑 run）上的安全只读与终态接口：

- `health`、`tools`、`tenants`、`kb/status`、`kb/docs`、`runs`、`runs/{runId}`、`conversations/{conversationId}/snapshot`、`history`、`context`、`pending`、`conversations/{conversationId}/feedback`、`cancel GET`、`conversations/{conversationId}/events`、`session/{sessionId}/status`：每条独立请求，复用既有 `request` 与断言，不驱动模型。
- `conversations/{conversationId}/events`：校验 `ReplayPage.status=OK`、`highSeq/lowSeq`、响应头 `X-High-Seq`，并对每条事件强制校验 `ConversationDelta` 的 `kind/conversationId/version/eventSeq/runId/payload` 与 `eventSeq` 严格递增。
- `conversations/{conversationId}/stream [sse-replay]`：从 `cursor=0` 建立真实 SSE 连接，校验响应头 `X-High-Seq`，按 `ConversationDelta` 的 `eventSeq` 严格递增读取（只按 `eventSeq` 推进游标，忽略无 `eventSeq` 的 keepalive heartbeat），直到 `kind=terminal` 且 `payload.outcome=CANCELLED` 的终态；每条 SSE 响应体只由一个 reader 消费一次。
- 终态幂等与资源写入：
  - `POST /api/ai/cancel/{runId}`：只压已 `CANCELLED` 的最终 `mainRun`，断言 `cancelled=true` 且 `alreadyCancelled=true`。结果条目标注 `terminal-idempotent`，不冒充首次取消。
  - `POST /api/ai/frontend-tool-claim [terminal-noop]`：只压已 `CANCELLED` 的最终 `mainRun`，携带合法必填字段验证终态无副作用认领（`won=false`、`outcome=CANCELLED`），不冒充首次自动前端认领。
  - `POST /api/ai/cancel/client-request`：每次使用独立 session 和独立 `clientRequestId`，断言 `cancelled=true`、`pendingRun=true`；session 进入 finally 会话 purge。
  - `POST /api/ai/feedback`：每次使用独立 `messageId`，只有断言 `saved=true` 后才登记到待清理集合；finally 按 `rating=0` 删除并断言 `saved=false` 且 `cancelled=true`，再由所属会话完整 purge 兜底。
  - `POST /api/ai/session`：串行（`serial=true`）发起 N 次创建并记录每次延迟；脚本不重试、不掩盖 503。`data.sessionId` 只在断言成功后登记到 `createdSessions`。
  - `DELETE /api/ai/session/{sessionId}`：只对成功创建的会话 ID 发删除；`configured=requested=成功创建数`，`skipped=N-成功创建数`；零目标为 `SKIPPED`。每个目标必须 `complete=true`、`deferred=[]`、`errors=[]`；成功后从 `createdSessions` 摘除，失败则保留给 finally 重试。

核心模型工作流与负载阶段边界：

- `POST /api/ai/chat`、版本化 `POST /api/ai/confirm`、`POST /api/ai/frontend-tool-claim`（首次认领）、`POST /api/ai/frontend-tool-result`：在核心流程中真实执行，不在负载阶段重放已决策 run。
- 首次批准严格断言 `202` + `APPROVED` + 精确 `cardId/cardStatus=APPROVED` 与非空 `newRunId`；随后用同一原始请求单独发起重复决策，严格断言 `200` + `ALREADY_SETTLED`（`cardId/cardStatus=APPROVED`）。确认批准会产生同 turn 的续跑 `newRunId`；脚本将其记录为最终 `mainRun`，后续导航、取消、会话事件和 Redis 断言都针对这个最终 run，同时保留初始 run 的 DONE/台账断言。
- 首次 `frontend-tool-claim` 按请求帧是否携带真实 `executionToken` 分支：携带时断言 `200` + `WON` + `won=true`，并在 `frontend-tool-result` 回传同一令牌与 claimant；未签发时只发送探测令牌并断言 `200` + `STALE` + `won=false`，结果不携带伪造凭据；响应始终校验 `won === (outcome === 'WON')`。终态负载条目保留 `200` + `CANCELLED` + `won=false` 的 no-op 断言。
- 旧 `startup-resume`、`runs/current`、`events/{runId}` probe/SSE、`runs/{runId}/resume`、`GET feedback` 与表单附件路由已从覆盖和负载计划删除。

### 并发边界

- API 并发与脚本侧模型调度是两套独立限制器：前者限制负载任务在途数，后者沿用既有 1..10 `EVAL_MODEL_CONCURRENCY` 客户端调度。它们都不是生产限流或配额证据；`load.maxObservedApiInFlight` 与顶层 `maxObservedInFlight` 分别取证。
- 非串行条目按全局 API 池并发发起；`POST /api/ai/session` 串行，请求数仍达到 `EVAL_API_LOAD_REQUESTS`。因此“并发达到 `min(请求数, EVAL_API_CONCURRENCY)`”只适用于非串行条目。
- SSE replay 每次都是独立连接、独立 reader；失败也在 `finally` 移除共享终态 run。不共享响应体，复用 `readConversationSse` 解析 `ConversationDelta`/heartbeat/terminal；脚本不会把 keepalive heartbeat 计为业务事件。
- 清理按资源来源分 scope：25 项覆盖产生的清理错误进 `coreCleanupErrors`，负载产生的错误进 `load.cleanupErrors`；顶层 `cleanupErrors` 合并两者并参与整体 `complete`。25 个 coverage 条目的 `cleanup.done` 只看 `coreCleanupErrors`；`load.complete` 包含所有负载清理错误（反馈、会话、任务、活跃 run）。SSE 恢复的清理 scope 通过 `settleRunAfterSseError`/`readConversationSse`/`readSseChat`/`startChat`/`callConversationSse` 显式传递。

## 25 路由压测去向矩阵

新增负载阶段共 22 个条目：25 个路由中 `POST /api/ai/chat`、`POST /api/ai/confirm`、`POST /api/ai/frontend-tool-result` 不执行新增负载，其余 22 个路由各有 1 个负载条目（`frontend-tool-claim` 为 `terminal-noop`，conversation `stream` 为 `sse-replay`）。

`×N` 表示 `EVAL_API_LOAD_REQUESTS` 次真实请求；“原核心”表示无论负载开关如何都会执行的单次真实工作流。

| # | 路由 | 本负载阶段 | 原核心工作流 | B 套件 | D 套件 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `POST /api/ai/chat` | 否 | 是：真实首次决策（create_task / KB） | — | 可补充首次决策负载 | 不重放已决策 run 的 409 |
| 2 | `POST /api/ai/confirm` | 否 | 是：版本化确认 v2（conversationId/runId/cardId/decision/expectedVersion） | — | 可补充首次决策负载 | APPROVE 产生同 turn 续跑 `newRunId`；同一 pending 只决策一次 |
| 3 | `POST /api/ai/frontend-tool-result` | 否 | 是：真实 navigate_to 回灌 | — | 可补充首次决策负载 | 不伪造已决策回灌 |
| 4 | `POST /api/ai/frontend-tool-claim` | 是：terminal-noop ×N | 是：首次 navigate_to 认领 | — | — | 终态断言 `won=false`/`outcome=CANCELLED`；不冒充首次认领 |
| 5 | `POST /api/ai/cancel/{runId}` | 是：terminal-idempotent ×N | 是：运行中 run 的首次取消 | — | — | 不冒充首次取消 |
| 6 | `POST /api/ai/cancel/client-request` | 是：独立 session + clientRequestId ×N | 是：单次预取消 tombstone | — | — | finally purge |
| 7 | `GET /api/ai/cancel/{runId}` | 是：只读 ×N | 是 | — | — | 终态取消旗标/状态 |
| 8 | `GET /api/ai/runs` | 是：只读 ×N | 是 | — | — | 列表含共享终态 run |
| 9 | `GET /api/ai/runs/{runId}` | 是：只读 ×N | 是 | — | — | 断言 `snapshot.runId`/终态 |
| 10 | `GET /api/ai/history/{sessionId}` | 是：只读 ×N | 是 | 是：删除后空历史 | — | — |
| 11 | `GET /api/ai/context/{sessionId}` | 是：只读 ×N | 是 | — | — | 断言 B7 budget/compaction 标量，不含旧 ledger |
| 12 | `GET /api/ai/health` | 是：只读 ×N | 是 | — | — | 200/503 均按既有语义 |
| 13 | `GET /api/ai/pending/{runId}` | 是：只读 ×N | 是 | — | — | 终态条目可为 CANCELLED |
| 14 | `GET /api/ai/conversations/{conversationId}/snapshot` | 是：只读 ×N | 是 | — | — | 终态 IDLE、无 activeRunId，messages/pendingCards 完整 |
| 15 | `GET /api/ai/conversations/{conversationId}/events` | 是：只读 ×N | 是 | — | — | ReplayPage：status/highSeq/lowSeq、X-High-Seq、eventSeq 严格递增 |
| 16 | `GET /api/ai/conversations/{conversationId}/stream` | 是：sse-replay ×N 到 terminal | 是：真实 SSE 重挂与终帧 | — | — | 解析 ConversationDelta；终态 kind=terminal；X-High-Seq 校验 |
| 17 | `GET /api/ai/conversations/{conversationId}/feedback` | 是：只读 ×N | 是 | — | — | 会话 feedback map `messageId -> rating` |
| 18 | `POST /api/ai/feedback` | 是：独立 messageId ×N | 是 | — | — | 仅 saved=true 后登记；finally saved=false + cancelled=true |
| 19 | `GET /api/ai/kb/status` | 是：只读 ×N | 是 | — | — | — |
| 20 | `GET /api/ai/kb/docs` | 是：只读 ×N | 是 | — | — | — |
| 21 | `POST /api/ai/session` | 是：serial ×N（毫秒发号器避免人为撞号） | 是 | — | — | 不重试掩盖 503；成功才登记 |
| 22 | `GET /api/ai/session/{sessionId}/status` | 是：只读 ×N | 是 | — | — | 断言共享会话为 ALIVE |
| 23 | `DELETE /api/ai/session/{sessionId}` | 是：仅成功创建数；skipped=N-成功数 | 是 | 是：重复/并发 DELETE、空会话 | — | 零目标为 SKIPPED，不是 PASS/FAIL；键面完整性归 B 套件 |
| 24 | `GET /api/ai/tools` | 是：只读 ×N | 是 | — | — | — |
| 25 | `GET /api/ai/tenants` | 是：只读 ×N | 是 | — | — | — |

配置接口、`POST /api/ai/kb/reload`、普通 Task/Job 业务接口不进入本负载阶段，也不计覆盖。

## 模型驱动并发口径

脚本侧模型调度覆盖所有可能驱动模型的调用，而非只限制 `/chat`：

- `/api/ai/chat`；
- `POST /api/ai/confirm` 及批准后新 `newRunId` 续跑、等待下一条宿主工具/终帧的后续执行；
- `POST /api/ai/frontend-tool-result` 及回灌后的后续执行；
- 独立 KB 场景的 `knowledgeWorkflow`（通过真实 `/api/ai/chat` 触发 `kb_search`）。

限制器按“请求 + 必要的后续 SSE 执行窗口”持有名额，等待唤醒后必须重新检查在途数。主创建链保持有状态串行；独立 KB 场景由 6 个 worker 发起，worker 可排队但不得突破配置上限。`EVAL_MODEL_CONCURRENCY` 与 6 个独立 worker 都只是脚本侧客户端调度，不是生产限流、配额或生产并发上限的证据。普通 KB/工具/状态/history/context/run/pending/tenant/feedback/DELETE 和 Task 清理请求不占用模型名额，可独立并发。终态幂等与只读负载不调用模型，也不占用模型名额。

任一真实模型 SSE、后续执行或独立 worker 异常都会立即熔断调度：禁止新的 `acquireModel`，并 reject 全部等待者，后续 worker fail-fast 进入 `Promise.allSettled`。异常时不是继续压测，而是停止新模型流量，等待当前在途 worker settle，执行 finally 清理并失败退出。脚本自身 `AbortSignal.timeout` 主动取消单列 `SCRIPT_TIMEOUT_CANCEL`，不因这一客户端动作判定生产模型失败或触发模型熔断；该尝试仍 FAIL，不放宽健康断言。

真实 SSE 异常先熔断，再尝试取消 run 并确认 cancelled 终帧。脚本超时则先保留 pending/末帧证据，再取消并确认终帧，不把它当作模型失败。只有确认终帧后才允许当前异常名额安全递减；取消失败、恢复失败、`cancelled=false`、终帧不符或 runId 未知时，不递减名额、不唤醒新调用，并保留 `modelInFlight/slotsNotSafelyReleased`。`alreadyTerminal` 也必须重读权威终帧：仅 `DONE` 且无真实错误可按脚本超时恢复；`FAILED`、`error` 或真实错误码保存原 code 并仍 FAIL、熔断，不能归入 `SCRIPT_TIMEOUT_CANCEL`。取消恢复失败本身是真实清理错误，会以 `script-cancel-recovery` fail-stop，不能借“脚本取消”掩盖。真实模型熔断一旦触发不会解除；原始业务错误保留，取消/恢复错误另行追加到 `coreCleanupErrors` 与合并的 `cleanupErrors`。

## 关键链路

- `create_task`：真实 chat 产生确认门 pending；脚本通过 conversation snapshot 读取 `pendingCards` 中的 cardId/version，再用版本化确认 v2（`conversationId/runId/cardId/decision/expectedVersion`）提交 APPROVE；首次决策严格断言 `202/APPROVED/cardId/cardStatus=APPROVED/非空 newRunId`，随后独立重复决策请求断言 `200/ALREADY_SETTLED`。确认返回同 turn 的续跑 `newRunId` 后，脚本将其记录为最终 `mainRun`，并在 conversation stream 上等待 `frontend_tool_request`（`navigate_to`）；每个 SSE 帧一旦报告成功创建就立即登记任务号；随后首次 `frontend-tool-claim` 按是否携带真实 `executionToken` 断言 `WON/won=true` 或 `STALE/won=false`，再完成 `/frontend-tool-result`。
- KB：真实对话要求检索正式口径，并断言出现 `kb_search`；独立 KB 场景由 6 个 worker 发起，模型名额持续持有到正常终态（`kind=terminal`、`payload.outcome=DONE`），不能收到 tool_start 就提前释放。SSE 异常按上述 fail-stop 语义处理，没有 runId 时按清理未知失败并保留未安全释放名额。
- 会话事件与快照：通过 `GET /api/ai/conversations/{conversationId}/snapshot` 校验 activeRunId、runStatus 与 pendingCards；通过 `GET /api/ai/conversations/{conversationId}/events?cursor=0&limit=500` 校验 `ReplayPage`（`status=OK`、`highSeq/lowSeq`、`X-High-Seq`、`eventSeq` 严格递增与 `confirm_request`）并逐条强制校验 `ConversationDelta` 必填字段；会话事件读取统一使用 `ConversationDelta`。
- 取消与恢复：对最终 `mainRun` 执行首次取消后，轮询 `GET /api/ai/runs/{runId}` 取得 `snapshot.status`，并在 conversation stream 等待 `kind=terminal` 且 `payload.outcome=CANCELLED` 的终帧；当前协议无独立 `resume` 路由。脚本记录取消旗标与终态证据，不把 409 当恢复成功。
- SSE：fetch、HTTP 状态、content-type、getReader、帧处理与等待超时全部进入统一异常入口；恢复读取使用 `recoverOnError=false`，禁止递归取消。conversation stream 通过 `callConversationSse/readConversationSse` 记录 attempts 与 `X-High-Seq`；初始 chat 错误记入 POST chat，后续 stream 错误直接透传且保留历史 attempts。会话流边界强制校验 `ConversationDelta` 的 `kind/conversationId/version/eventSeq/runId/payload`，拒绝顶层旧 `type/seq`，只按 `eventSeq` 推进游标；终态只认 `kind=terminal` 且带明确 `payload.outcome`；keepalive `kind=heartbeat`（无 `eventSeq`）被忽略，不计为业务事件。旧 `type/seq` 解析仅保留在 `/chat` 实时 SSE 读取路径。负载 SSE replay 复用 `readConversationSse`，只关闭覆盖记录与错误恢复，不复制解析器；记录实际 HTTP status 并在失败时附加到错误对象（不重复消费 body），负载条目的 `httpStatuses` 因此能保留“收到 200 后流失败”的事实。核心 `callConversationSse` 的成功断言语义不变；失败记录新增 `httpStatus` 与 `stage`，`attempts` 保留 `stage`。
- 清理：finally 中取消活跃 run，删除创建的任务和会话，反馈 rating 置 0 并检查 `cancelled=true`；会话删除必须同时满足 `complete=true`、无 deferred、无 errors。按来源分 scope：原始 25 项资源错误进 `coreCleanupErrors`，负载新增的任务/活跃 run/会话/反馈错误进 `load.cleanupErrors`；顶层 `cleanupErrors` 合并两者。25 个 coverage 条目的 `cleanup.done` 只看 core，`load.complete` 包含所有 load 清理错误。无真实下载、发布或正式数据导入。

**挂起 EOF 有界重挂**：仅当服务端正常 EOF、predicate 未达且未收到 `kind=terminal` 终态时，`callConversationSse` 才以当前 `recoverySeq` 作为 `cursor` 重连，最多 8 次、每次间隔 200ms；每次先取消旧 reader，累计 frames 并保持 `eventSeq` 严格递增。预算用尽后 predicate 未达断言失败，才进入既有 model circuit 与 `settleRunAfterSseError`；已收到 `kind=terminal` 但 predicate 不匹配时不再重连。keepalive `kind=heartbeat` 不推进 cursor、不视为业务事件。settle 恢复与 load replay 传 `eofRetry=0`，不重试。fetch 失败、非 200、content-type 不符、`X-High-Seq` 缺失或小于 cursor、`eventSeq` 非递增或 predicate 抛错会立即进入熔断/结算，不等待预算。失败文本中的 `cursor` 与 `type:name:seq` 帧列表来自最终 predicate 未达断言；其它错误保留原错误文本。`readConversationSse` 跨重连保留最近一次实际收到的 HTTP status：若最后一次 fetch 在响应前失败，错误上的 `httpStatus` 可能来自此前连接（例如 200），不一定属于最后失败连接。阶段标签（如 `after-frontend-result-suspended`）写入 coverage attempts，收到 200 后流失败仍保留该 200 事实。

**create_task fixture**：主 chat 使用“请调用 create_task 工具创建导出任务，不要调用其他工具。”作为明确的 HITL fixture 输入；这不改变 predicate，也不增加重试或纠正对话。自然语言稳定性仍由 D 套件负责。

## 脚本超时、HITL 回灌与失败取证

`TIMEOUT_MS` 是单次 HTTP/SSE 请求的客户端预算，默认 `120000` ms，不是整条工作流的总预算，也不是服务端模型超时配置；只有显式配置为 `30000` ms 时才表示 30 秒。失败证据中的 `waitKind=MODEL_RESPONSE` 表示等待模型帧或模型终帧；脚本主动超时单列为 `SCRIPT_TIMEOUT_CANCEL`，仍使对应尝试与整体判定 FAIL，不得仅凭客户端取消推断生产模型故障，也不得通过延长该预算掩盖未知错误。

`create_task` 的 HITL 回灌链路为 conversation snapshot（读取 cardId/version）→ 版本化 `POST /api/ai/confirm`（首次 APPROVE 严格 `202/APPROVED` 且 `cardId/cardStatus=APPROVED/非空 newRunId`，随后独立重复请求严格 `200/ALREADY_SETTLED`）→ conversation stream 等待 `navigate_to` 的 `frontend_tool_request` → 首次 `POST /api/ai/frontend-tool-claim`（带真实 `executionToken` 时严格 `200/WON/won=true` 并回传同令牌与 claimant；未签发时严格 `200/STALE/won=false` 且结果不携带伪造凭据）→ `POST /api/ai/frontend-tool-result`。这些调用都在 `modelCall` 名额窗口内执行；回灌后继续通过 conversation stream 等待 `suspended` 或终态帧。脚本超时与真实模型异常都进入取消结算：尝试取消 run 并确认终态；取消失败、终帧缺失、取消响应异常或 runId 未知时保留错误并 fail-stop，不把回灌接受外推为健康终态。

失败取证保留在 `cancelEvidence`、`script-cancel-recovery` 清理错误与 `modelCircuitBreaker` 字段中：`settleRunAfterSseError` 记录取消响应 `cancelResponse`、权威终帧 `terminalEvidence`、最近 SSE 证据 `lastSseEvidence` 与真实终帧码 `realCode`；真实 `FAILED`/错误终帧会触发模型熔断并原样保留错误码。清理按来源分别追加失败到 `coreCleanupErrors` 或 `load.cleanupErrors`，顶层 `cleanupErrors` 合并；未安全确认终态时 `modelInFlight/slotsNotSafelyReleased` 保留在报告中。

## Cluster 本轮命令增量

`REDIS_CLUSTER=true` 且启用 load 时，`REDIS_CLUSTER_NODES=host:port,...` 必填。脚本在负载请求前后分别对每个配置主节点直接执行只读 `INFO commandstats`，保存 `load.clusterCommandStats.before/after` 快照，并在 `deltas` 中逐主节点计算 `commands` 与 `totalCalls` 的 after-before 增量。采集发生在负载清理前；前后缺快照、节点不可达、计数倒退或解析失败均使 load FAIL。

累计值只用于求差，不能单独证明本轮流量分布；增量为 0 也如实记录，不假设各主节点应均匀。该证据不替代 Cluster 拓扑、故障接管、多实例或 B 套件验收。未实际连接 Cluster 时状态为 `NOT_RUN`，纯函数测试和静态检查不构成 Cluster PASS。

## 与 B / D 套件的关系

B 套件（`scripts/perf/redis`）继续负责重复 DELETE、并发 DELETE 与最终键面，本文件不重复声称独立完成这些场景，证据依赖记录于结果 JSON：

- `perf_redis/scenarios.py:226-233`：重复与并发删除场景。
- `perf_redis/verify.py:248-337`：自有键清除、guard/pending 与 gen/ver 最终状态。
- `scripts/verification/ai-current-protocol-api.mjs:67-87`：重复删除与删除后空历史。

D 套件如用于非模型读取/状态接口的辅助负载，可采用独立并发；它不能替代上述脚本侧模型调度，也不计入模型在途请求。`chat/confirm/frontend-tool-result` 的真实首次决策负载由既有模型工作流与 D 套件承担，本负载阶段不重放。本脚本不依赖 D 的存在。

本次迁移只调整 Suite C 的核心覆盖脚本与本文档，不包含生产修复。Suite B 的 DELETE 场景和 Suite A 的 13 项不在本次范围；本脚本结果不得用于宣称这些场景的生产问题已关闭，也不得据此修改其原压力、SLO 或通过结论。

## 验证边界

当前 `scripts/perf/ai-api` 中仅保留 `core-coverage.mjs`、`load-support.mjs` 及其纯函数测试（`cluster-command-stats*.test.mjs`、`load-support.test.mjs`）；旧附件协议探针与 `attachment-real-backend.mjs` 已不属于当前脚本范围。

`cluster-command-stats.test.mjs` 验证 after-before 纯函数；`cluster-command-stats-missing-command.test.mjs`、`cluster-command-stats-backwards.test.mjs`、`cluster-command-stats-missing-snapshot.test.mjs` 分别验证缺命令、倒退和缺快照拒绝，均独立进程执行。

本轮迁移仅完成静态编辑，未执行测试、编译、服务启动或压测；真实模型、真实 Redis / Redis Cluster、多实例、负载阶段、完整 25 项与完整 SLO，以及真实后端失败恢复变体均为 `NOT_RUN`。未执行真实 Cluster 故障演练。

静态检查与单测只能证明纯函数、语法和变更范围，不构成运行时 PASS。实际执行时应同时核对：

- `coverage.complete` 与 25 项断言；
- `load.status`/`complete`（启用时）；PASS 条目应满足 `requested=completed=configured`、`failed=0`，配对 DELETE 零目标应为 `SKIPPED` 且 `configured=requested=0`；
- `load.skipped` 与 DELETE 条目的 `skipped=N-成功创建数` 一致；`scriptTimeoutCancelled` 只单列脚本取消，不能从 `failed` 中扣除；
- `redisVerification.status=PASS`（需 `EVAL_ENABLE_REDIS_VERIFY=true`，否则 `NOT_RUN`）：pre/post 覆盖 B1/B6/B7 新键族、`guard=PURGED:<fence>:<tenantId>`、due 索引与会话 anchor TTL，并同时校验 initial run（DONE/台账）与最终 run（CANCELLED/终态）两段协议证据；脚本侧 `realCode` 保留，真实错误仍 FAIL；
- Cluster 模式下 `load.clusterCommandStats.status=PASS`，每个主节点均有前后快照和本轮增量，不能只看累计值；
- `maxObservedApiInFlight` 不超过 `EVAL_API_CONCURRENCY`；它是负载任务在途峰值，不是精确 HTTP 连接数；
- `maxObservedInFlight` 不超过 `EVAL_MODEL_CONCURRENCY`；
- `cleanupErrors`（合并）、`coreCleanupErrors` 与 `load.cleanupErrors` 为空；coverage 条目的 `cleanup.done` 只由 core 决定。

`NOT_RUN`、`PENDING`、缺失条目和请求数不足都不是 PASS；`SKIPPED` 只表示配对 DELETE 没有目标，不是 PASS。
