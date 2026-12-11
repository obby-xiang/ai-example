# LibreChat 与 Open WebUI：消息树构建、流式状态与刷新恢复（一手源码调研）

调研日期：2026-12-11
调研方式：浅克隆两个仓库到本地，按 commit 直接读取源码原文；不使用搜索结果摘要、博客或二手解读。行号全部对应当前克隆的 commit，不保证与其他版本一致。

**一句话对照（细节见正文，两者不可互相替代）**：

- LibreChat 是"**DB 历史 + 可插拔 job store 上的运行态快照 + 显式 resume 协议**"路线（存储默认可为进程内存，水平扩展时换 Redis）：消息树由 `parentMessageId` 重建（顺序无关），流式增量先折叠进 stream state 再合并进 TanStack Query 缓存，刷新时先读 DB 历史、再查 `/chat/status` 拿运行态快照并**重新订阅同一个 job**，快照内容被明确声明为"比 DB 更新"的权威源。
- Open WebUI 是"**单棵树就地变更 + Redis 响应流快照 + 用户房间广播**"路线：页面只持有一棵 `history.messages` 树，流式事件到达即就地改同一对象，刷新后从 DB chat JSON 加载，并由服务端在读取时把 Redis 里的 run 响应流覆盖上去；续接不是"重新订阅"，而是重新进入用户房间 + 读快照 + 靠 `sequence` 丢弃旧事件。

---

## 1. 调研对象与可复现坐标

| 项 | LibreChat | Open WebUI |
| --- | --- | --- |
| 仓库 | `https://github.com/LibreChat-AI/LibreChat`（本地克隆用的旧地址 `danny-avila/LibreChat` 现 301 重定向至此，同一仓库） | `https://github.com/open-webui/open-webui` |
| 调研 commit | `0587a819f4e5b535166fdb20699fe8c179679426` | `f8e9e6cef585b4bb83029d717ac4bef47ddb2a28` |
| commit 时间 | 2026-12-11T08:18:11-05:00 | 2026-12-08T03:23:09+04:00 |
| 版本标记 | 本地浅克隆未拉取 tag，`git describe --tags` 报 `No names found`；本报告只按 SHA 引用，**不声称该 commit 在上游无 tag** | `git describe --tags` → `v0.14.0` |
| 源码树 | `https://github.com/LibreChat-AI/LibreChat/tree/0587a819f4e5b535166fdb20699fe8c179679426` | `https://github.com/open-webui/open-webui/tree/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28` |
| 原始文件 | `https://raw.githubusercontent.com/LibreChat-AI/LibreChat/0587a819f4e5b535166fdb20699fe8c179679426/<path>` | `https://raw.githubusercontent.com/open-webui/open-webui/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28/<path>` |
| 本地克隆（只读） | `<LOCAL_CLONE_DIR>/LibreChat` | `<LOCAL_CLONE_DIR>/open-webui` |

> 下文 `path:line` 一律指各自仓库内路径。GitHub 可点链接按上表规则拼接（`.../blob/<sha>/<path>#L<a>-L<b>`）。两个示例：
>
> - `https://github.com/LibreChat-AI/LibreChat/blob/0587a819f4e5b535166fdb20699fe8c179679426/packages/data-provider/src/messages.ts#L52-L150`
> - `https://github.com/open-webui/open-webui/blob/f8e9e6cef585b4bb83029d717ac4bef47ddb2a28/backend/open_webui/routers/chats.py#L108-L140`

### 1.1 LibreChat 关键文件

| 文件 | 作用 |
| --- | --- |
| `packages/data-provider/src/messages.ts` | `buildTree`：扁平消息数组 → 渲染树（含 siblingIndex / depth / 环保护） |
| `packages/data-provider/src/api-endpoints.ts` | `messages()` URL 构造（会话视图走路径参数，非分页列表） |
| `client/src/data-provider/Messages/queries.ts` | `[QueryKeys.messages, conversationId]` 查询、`getStableMessages` 防回退 |
| `api/server/routes/messages.js` | `GET /api/messages/:conversationId`（会话视图整段读）与 `GET /api/messages`（分页列表） |
| `packages/data-schemas/src/methods/message.ts` | `getMessages`（会话视图，默认 `createdAt: 1`）与 `getMessagesByCursor`（列表分页） |
| `client/src/hooks/Messages/useBuildMessageTree.ts` | 按 siblingIdx 选当前分支 |
| `packages/chat/src/react/thread.ts` | `siblingIdxFamily`：分支选择状态（Jotai，内存态，默认 0） |
| `packages/chat/src/react/stream/step.ts` | per-delta 折叠 + `requestAnimationFrame` 合并写缓存 |
| `packages/chat/src/react/stream/resume/load.ts` | `useResumeOnLoad`：刷新后查状态、重建 submission、恢复分支 |
| `packages/chat/src/react/chat/session.tsx` | 把 `useResumeOnLoad` / `useResumableSSE` 接到会话视图 |
| `packages/chat/src/core/resumable/resume.ts` | 由 `resumeState` 构造 resume submission（明确 aggregatedContent 权威） |
| `packages/chat/src/core/resumable/placement.ts` | 把 resume 出来的响应放回消息数组（按 ID 对位，避免重复/幽灵消息） |
| `packages/chat/src/core/resumable/sync.ts` | SYNC 事件里用快照替换响应内容 |
| `client/src/data-provider/SSE/queries.ts` | `fetchStreamStatus`（`/api/agents/chat/status/:conversationId`） |
| `api/server/routes/agents/index.js` | 状态端点、`terminalPersistencePending` 的 503 + `Retry-After` |
| `api/server/controllers/agents/request.js` | 断连/暂停/终态三处持久化 |
| `packages/api/src/stream/GenerationJobManager.ts` | job / resume state 管理；`jobStore` 与 `eventTransport` 可插拔（默认内存，水平扩展用 Redis），`runtimeState` 始终在进程内 |

### 1.2 Open WebUI 关键文件

| 文件 | 作用 |
| --- | --- |
| `src/lib/components/chat/Chat.svelte` | 页面唯一 `history` 树、流式事件处理、load/refresh、断线重连 |
| `src/lib/utils/index.ts` | `createMessagesList`（沿 parentId 回溯）、`getDeepestChildId` |
| `backend/open_webui/routers/chats.py` | `GET /api/v1/chats/{id}`：DB chat JSON + `apply_response_streams` 覆盖 |
| `backend/open_webui/runs.py` | Redis 响应流快照、run 集合、命中/过期清理 |
| `backend/open_webui/main.py` | `/api/v1/chats/{id}/runs`、`/runs/resume`、`/runs/cancel` |
| `backend/open_webui/socket/main.py` | 用户房间广播、每事件的 DB 增量写 |
| `backend/open_webui/env.py` | `REDIS_RESPONSE_STREAM_TTL` 默认 3600 秒 |

---

## 2. LibreChat（commit `0587a81`）

### 2.1 页面上的消息数组 / 树是怎么构建的

**结论**：页面渲染用的不是"一个从 0 到 n 的数组"，而是由扁平数组**按 `parentMessageId` 重建的树**；数组顺序只影响兄弟节点的排列，不影响父子归属。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 会话视图读的是"整段消息数组"，不是分页 | `packages/data-provider/src/api-endpoints.ts:102-118`：`messages(params)` 在 `conversationId` 存在时返回 `${messagesRoot}/${conversationId}`，不带 query；对应 `api/server/routes/messages.js:440-481` 的 `GET /:conversationId`，其响应是 `res.json(sanitizeAzureMessages(await previewToolCalls(messages)))`，即**裸数组** | 客户端 `fetchConversationMessages` 声明返回 `Promise<t.TMessage[]>`（`client/src/data-provider/Messages/queries.ts:94-96`），与此一致 |
| 列表/搜索用的是另一条**分页**路径，与会话视图无关 | `api/server/routes/messages.js:145-247`：`sortBy = 'updatedAt'`, `sortDirection = 'desc'`，走 `db.getMessagesByCursor`，响应 `{ messages, nextCursor }`；`packages/data-schemas/src/methods/message.ts:5243-5280` 该函数默认 `sortField='createdAt'`, `limit=25` | 不要把这条的排序误当成会话视图的排序（见 2.6） |
| 会话视图的 DB 读取按 `createdAt` 升序 | `packages/data-schemas/src/methods/message.ts:3605-3629`：`if (options.sort !== false) { query.sort(options.sort ?? { createdAt: 1 }); }` | 升序只是"喂给 buildTree 的数组顺序" |
| 树的构建是"先全量索引、再链接"，显式声明顺序无关 | `packages/data-provider/src/messages.ts:52-59` 注释：`Order-robust: live stream/steer/preempt cache writes can momentarily place a child before its parent...`；`buildTree` 在 `:60` 开始，先遍历建 `messageMap` / `orderedMessages` / `childrenCount` | 注释直接说明动机：流式期间缓存可能把子节点写在父节点之前 |
| 兄弟序号按"父 ID 出现次数"递增，而不是按时间戳 | `messages.ts:93-105`：`childrenCount[parentId] = (childrenCount[parentId] \|\| 0) + 1;` 然后 `siblingIndex: childrenCount[parentId] - 1` | siblingIndex = 该父节点下第几个孩子，顺序 = 数组顺序 |
| 父子链接在第二遍完成，找不到父节点即视为根 | `messages.ts:114-123`：第二遍遍历 `orderedMessages`，`const parentMessage = messageMap[extendedMessage.parentMessageId ?? '']`，命中则 `parentMessage.children.push(...)`，否则 `rootMessages.push(...)` | 因此"子节点先出现"不会造成断链 |
| `depth` 由根向下 BFS/DFS 赋值，并有环保护 | `messages.ts:124-150`：`visited` 集合 + `child.depth = node.depth + 1`；注释：`nodes on a corrupt parent cycle are unreachable from any root, so they resurface as roots instead of disappearing` | 数据损坏时降级为"多根"，不是死循环 |
| 页面取当前分支：按 Jotai 里的 siblingIdx 从 children 里选一个 | `client/src/hooks/Messages/useBuildMessageTree.ts:12-56`：`const siblingIdx = await getSiblingIdx(messageId); message = messages[messages.length - siblingIdx - 1];` | 默认 siblingIdx=0 → 取 `children` 最后一个（最新的一条） |
| 分支选择是内存态，默认 0，不持久化 | `packages/chat/src/react/thread.ts:15-20`：`siblingKey = parentId ?? NULL_SIBLING_KEY`；`siblingIdxFamily: Family<number> = atomFamily((_key: string) => atom(0))` | 刷新后靠 `resumeState` 恢复（见 2.5），普通历史分支则回到"最新" |

> 注意一个容易误读的点：`useBuildMessageTree` 里 `messages.length - siblingIdx - 1` 是**倒序索引**。因为 `children` 按 `createdAt` 升序追加，倒序索引 0 就是最新回复。这是"默认显示最新分支"的实现方式，不是"按时间排序"的排序器。

### 2.2 流式更新的是哪个对象

**结论**：流式 token 先折叠进"每个消息 id 的 stream state"，再以 `requestAnimationFrame` 合并写进 TanStack Query 的 `[messages, conversationId]` 缓存；页面的树是从该缓存 `buildTree` 出来的。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 缓存键是 `[QueryKeys.messages, conversationId]` | `client/src/data-provider/Messages/queries.ts:202-215`（`loadConversationMessages` 内 `const queryKey = [QueryKeys.messages, id]`）与 `:286-315`（`useGetMessagesByConvoId` 的 `useQuery([QueryKeys.messages, id], ...)`） | 同一会话只有一份消息数组缓存 |
| per-delta 只改 stream state，不直接改缓存 | `packages/chat/src/react/stream/step.ts:272-300`：`scheduleCoalescedMessagesFlush(effect.messageId, effect.messages, ctx)`，内部 `messageDeltaRaf.current = requestAnimationFrame(flush)` | 高频 token 不会触发等量渲染 |
| 合并写有明确的取消语义 | `step.ts:284-290` 注释：`can apply the queued tokens synchronously via flushPendingDeltas()`；`:394` `flushPendingDeltas`；`:455` 导出 | 终态/abort/error 时先 flush，避免"最后一帧丢失" |
| 终态与旧流竞争有防护 | `step.ts:250-300` 与 `:394-455`：终态前 flush 并取消 trailing flush | 依据注释与调用顺序推断：防止旧流的 rAF 回写覆盖终态 |
| 读到缓存时不会因"服务端返回更少"而回退 | `client/src/data-provider/Messages/queries.ts:52-90` `getStableMessages`：`if (result.length >= currentMessages.length) return result;`；流式中且存在 pending assistant tail 且 `isMessagePrefix` 时返回 `currentMessages` | 这是"流式期间刷新/重取"不会把消息吃掉的关键 |
| 刷新（refetch）默认关闭 | `queries.ts:304-315`：`refetchOnWindowFocus: false, refetchOnReconnect: false, refetchOnMount: false` | 只有显式加载或 resume 才重读 |

### 2.3 刷新后从哪里加载

**结论**：两条来源、明确分工——**DB 历史**给"已持久化的消息"，**`/chat/status` 的运行态快照**给"正在跑但还没落库的部分"，且快照被显式声明为更权威。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 第一步：读 DB 消息数组 | `queries.ts:202-215` → `fetchConversationMessages`（`:94-96`）→ `dataService.getMessagesByConvoId`（`packages/data-provider/src/data-service.ts:1685-1697`）→ `GET /api/messages/:conversationId` | 会话视图不带分页参数 |
| 第二步：等消息加载完成再查运行态 | `packages/chat/src/react/stream/resume/load.ts:41` `useResumeOnLoad(...)`；由 `packages/chat/src/react/chat/session.tsx:84-95` 接线，传入 `historyReady && !isLoading && !isFetching` | 注释说明还要等"热缓存后台校验"结束，避免用陈旧缓存建 submission |
| 状态端点与查询键 | `client/src/data-provider/SSE/queries.ts:19-38`：`streamStatusQueryKey = ['streamStatus', conversationId]`、`fetchStreamStatus` | 运行态不进消息缓存，单独一个 key |
| 服务端返回的运行态字段 | `api/server/routes/agents/index.js:476-604`：返回 `status`、`aggregatedContent`、`createdAt`、`elapsedMs`、`isTemporary`、`resumeState`、`pendingAction`（`:590-601`） | `pendingAction` 只给 client-safe 投影，`resumeContext` / `requestFingerprint` 留在服务端 |
| 终态持久化未完成时**拒绝**让刷新方接管 | `agents/index.js:527-540`：`res.set('Retry-After', '1')`，条件含 `job.metadata?.terminalPersistencePending === true` | 这是"刷新把终态读成未完成"这类问题的正面防护 |
| 有活跃 job 时：用快照重建 submission 并订阅 | `resume/load.ts:380-410`：`buildSubmissionFromResumeState(streamStatus.resumeState, streamStatus.streamId, messages, ...)`，然后 `setSubmission(submission)`；`useResumableSSE` 在 `session.tsx:84` 订阅 | 续接是"连回同一个 job 的流"，不是重发消息 |
| 快照缺失/无 resumeState 时：建最小 submission | `resume/load.ts:395-410`：`buildMinimalResumeSubmission({...})` | 兼容旧服务端/字段缺失 |
| 快照内容优先于 DB 内容，理由写在代码注释里 | `packages/chat/src/core/resumable/resume.ts:224-234`：`// ALWAYS use aggregatedContent from resumeState - it has the latest content from the running job.` / `// DB content may be stale (saved at disconnect, but generation continued)` | 这是"双源"的显式优先级规则：DB 可能停在断连那一刻 |
| 快照内容写回消息数组时按 ID 对位，避免重复条 | `packages/chat/src/core/resumable/placement.ts:11-61` `getResumeMessageIndexes`（匹配 `userMessageId` / `responseMessageId`，以及以 `_` 结尾的"预分配响应 id"）；`:163-233` `placeResumedResponse`；`:62-120` `mergeResumeMessages` 负责删掉预分配行 | 详情见 2.4 |
| SYNC 事件到达时再次对齐 | `packages/chat/src/core/resumable/sync.ts:110-140`：`placeResumedResponse({...})`，并记录 `preservedExistingContent` | 刷新后既可能先拿快照、也可能先拿 SYNC，两条路都要幂等 |

### 2.4 是否存在"history + run snapshot"双源

**结论**：**存在，而且是设计出来的**。DB 消息是"已落库历史"，job store（内存或 Redis）里的 generation job / resume state 是"活的运行态"，两者在客户端按"快照优先、历史兜底"合并；服务端还额外保证"终态未落库前不放手"。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 运行态由一个可插拔存储的 job manager 持有 | `packages/api/src/stream/GenerationJobManager.ts:978-1003` 类注释：`jobStore: Job metadata + content state (InMemory → Redis for horizontal scaling)`、`eventTransport: Pub/sub events (InMemory → Redis Pub/Sub ...)`；`:1003` `class GenerationJobManagerClass`；`:1015-1016` `runtimeState = new Map<string, RuntimeJobState>()` 注释 `always in-memory, not serializable` | 单实例（默认内存 store）时进程重启即失去 job；只有换成 Redis store 才是跨副本共享。"Redis 运行态"不是无条件成立 |
| 断连时保存 partial，并带 `unfinished` 标记 | `api/server/controllers/agents/request.js:2148-2270` `persistDisconnectSnapshot`：`content: snapshot.content, unfinished: snapshot.unfinished`；`:2270-2295` 通过 `job.emitter.on('allSubscribersLeft', captureGenerationWrites(disconnectSnapshots.onDisconnect))` 触发 | partial 行用**同一个 responseMessageId**，终态保存会覆盖它 |
| 响应消息 id 有确定性约定 | `request.js:2167-2169`：`resumeState.responseMessageId \|\| \`${resumeState.userMessage.messageId}_\`` | 末尾下划线 = "在飞"的响应；落库后去掉下划线 |
| HITL 暂停也落一条 `unfinished: true` | `request.js:3043-3068`：`unfinished: true`，注释 `HITL pause (persist unfinished)`，失败则抛 `Paused response could not be persisted as unfinished` | 暂停态对刷新方可见，而不是"消息消失" |
| 终态保存同样区分是否完成 | `request.js:3300-3325`：`unfinished: responseIsUnfinished`，并有 `'... terminal response unfinished'` 的错误文案 | 终态与 partial 用同一字段表达"是否完整" |
| 客户端把"快照"当作权威、把"DB"当作基线 | 见 2.3 的 `resume.ts:224-234` 与 `placement.ts` | 这是双源能成立的前提：有明确优先级，且 ID 可对位 |
| 合并时还要处理"预分配 id"与"持久化 id"的差异 | `placement.ts:11-61`：`hasPreliminaryResponse = preliminaryResponseMessageId?.endsWith('_') === true`；`mergeResumeMessages` 在两种情况分别"splice 删除预分配行"或"原位替换" | 如果不做这一步，刷新后会出现两条助手消息（一条空的在飞行 + 一条快照行） |

**这一节可以回答"为什么它刷新后顺序是对的"**：消息树由 `parentMessageId` 重建，快照行被放回 `userMessage` 的子节点位置，父子关系从快照里带过来（`placement.ts:203-233` 里显式设置 `parentMessageId: userMessage.messageId`），所以不依赖"数组第几个"。

### 2.5 活跃 run 能否自动续接

**结论**：能，而且是**产品级自动**（无需用户点"重试"）。触发条件是"消息加载完 + 有活跃 job"，客户端重建 submission 后订阅同一个 stream；分支选择也从 `resumeState` 恢复。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 自动检查的开关 | `resume/load.ts:157-166`：`shouldCheck = resumableEnabled && messagesLoaded && startupConfigSettled && ...` | 受服务端配置约束，非无条件 |
| 恢复分支索引 | `resume/load.ts:99-113` `restoreResumeBranch`：`getResumeBranchTargetMessageId` + `getBranchSiblingIndexesForTarget` → `jotaiStore.set(siblingIdxFamily(...), siblingIdx)` | 刷新后仍停在用户当时看的那条分支 |
| 恢复待办动作（HITL） | `resume/load.ts:373-392`：`seedSteerChips(...)`、`settleAppliedSteerParts(...)`、`buildSubmissionFromResumeState(...)` | 暂停中的审批/提问能在刷新后重新渲染并提交 |
| 服务端列出"活跃会话" | `api/server/routes/agents/index.js:462-467` `GET /chat/active`；`packages/data-provider/src/api-endpoints.ts:461` `activeJobs()` | 用于侧栏/多会话场景提示"还在跑" |
| 状态端点对暂停态也算活跃 | `agents/index.js:549` 注释：`A job paused for human review is still active (consistent with /chat/active)` | 暂停不会被误判为结束 |
| 终态写入前的窗口用 503 挡住 | `agents/index.js:527-540` | 刷新方会稍后重试，而不是拿到半截状态并清掉 live 状态 |
| 刷新方不会重复插入用户消息 | `resume.ts:190-220`：`existingSlotMessage = messages.find(m => m.messageId === userMessageData?.messageId)`，存在则复用该行 | 用户消息已落库时不会出现两条 |

**不能自动续接的边界**（推断，基于代码结构）：Redis 里的 job 记录一旦丢失（TTL/驱逐/清库），`/chat/status` 无 `resumeState`，客户端只剩 DB 里的 partial 行（`unfinished: true`），此时是"历史里有一条未完成消息"，而不是"继续生成"。

### 2.6 消息排序依据

按重要性排序，LibreChat 的显示顺序由三层决定，**没有一层是"按时间戳排序数组"**：

| 层 | 依据 | 证据 |
| --- | --- | --- |
| 1. 树形归属 | `parentMessageId` → `children` | `packages/data-provider/src/messages.ts:60-127` |
| 2. 兄弟次序 | 数组顺序（服务端 `createdAt: 1` 升序），按 `childrenCount[parentId]` 递增分配 `siblingIndex` | `messages.ts:93-105`；`message.ts:3605-3629` |
| 3. 显示哪条兄弟 | Jotai `siblingIdx`，默认 0（倒序取最后一条 = 最新） | `packages/chat/src/react/thread.ts:20`；`useBuildMessageTree.ts:45-56` |

补充事实：

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 时间戳只用于"生成数组顺序"，不参与前端排序比较 | 前端没有任何 `sort((a,b) => a.createdAt - b.createdAt)`；`buildTree` 只做索引/链接 | 即使服务端顺序变了，树形仍然正确；只有"兄弟谁先谁后"会变 |
| 分页列表端点确实按时间排序，但与会话视图无关 | `api/server/routes/messages.js:150-170`：`sortBy='updatedAt'`, `sortDirection='desc'` | 若误用该端点渲染会话，会看到"最近更新的消息在前" |
| `updatedAt` 会在流式/编辑时变化，不适合做会话视图排序 | 同上；`sortField` 允许 `endpoint/createdAt/updatedAt` | 这解释了为什么会话视图坚持用 `createdAt: 1` + 树重建 |

### 2.7 可靠之处与不足

**可靠之处（有证据）**

1. **顺序与结构解耦**：树由父子关系重建，流式期间缓存乱序不会把线程折叠成一条假分支（`messages.ts:52-59` 注释即为此而写）。
2. **缓存防回退**：`getStableMessages` 明确拒绝"服务端返回更少"覆盖流式中的缓存（`queries.ts:52-90`）。
3. **partial 一定落库**：断连、暂停、终态三条路径都写 `unfinished`，且共用同一个 responseMessageId，不会产生"孤儿回复"（`request.js:2148-2270`、`:3043-3068`、`:3300-3325`）。
4. **终态栅栏**：`terminalPersistencePending` → 503 + `Retry-After`，避免刷新方在"终态还没写完"时把 live 状态清掉（`agents/index.js:527-540`）。
5. **续接有明确优先级**：快照（`aggregatedContent`）优先于 DB，理由写在注释里；ID 对位规则（`_` 后缀）避免重复行（`resume.ts:224-234`、`placement.ts`）。
6. **分支可恢复**：`resumeState` 里带分支目标，刷新后回到原分支（`resume/load.ts:99-113`）。

**不足（有证据或可定位的结构性问题）**

1. **状态面多、路径长**：消息缓存、stream state、job store、resume state、submission atom、siblingIdx 六处状态需要保持一致；任何一个合并步骤缺失都会表现为"刷新后多一条/少一条/顺序错"。代码里为此写了大量对位与幂等逻辑（`placement.ts` 全文、`mergeResumeMessages` 的 splice 分支），复杂度本身就是风险。
2. **运行态不是天然持久的**：`GenerationJobManager` 是 job 的唯一权威，但 `jobStore` 默认可为进程内存（`GenerationJobManager.ts:978-1003`），`runtimeState` 明确 `always in-memory`（`:1015-1016`）；只有部署方注入 Redis store 才具备跨副本/重启后的可恢复性。否则进程一死，刷新方只能退化为"DB 里一条 unfinished 消息"，且没有"从事件日志重建"的兜底。
3. **partial 内容可能落后于真实生成**：断连快照是"离开那一刻"的内容；若生成继续，DB 会旧（这正是 `resume.ts:224-234` 注释承认的），只能靠快照补齐。
4. **没有统一的快照版本号**：resume 用的是 `generationCreatedAt` 做纪元判断（`resume/load.ts` 多处），而不是一个单调递增的全局版本；跨副本/旧服务端的兼容靠字段存在性判断（`buildMinimalResumeSubmission`）。
5. **排序正确性依赖"服务端仍按 createdAt 返回"**：`buildTree` 本身顺序无关，但兄弟先后仍取数组顺序；若某天会话视图改成分页/乱序读取，兄弟次序会变（结构不会坏）。

---

## 3. Open WebUI（`v0.14.0` / commit `f8e9e6c`）

### 3.1 页面上的消息数组 / 树是怎么构建的

**结论**：页面只持有**一棵树**（`Record<messageId, message>` + `currentId`），渲染列表是"从 `currentId` 沿 `parentId` 回溯到根、再反转"得到的线性投影；没有独立的"消息数组"状态。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 页面权威状态是一棵树 | `src/lib/components/chat/Chat.svelte:651-654`：`let history: { currentId: string \| null; messages: Record<string, any> } = { messages: {}, currentId: null };` | 只有这一份；没有第二个"渲染数组" |
| 渲染列表由回溯生成 | `src/lib/utils/index.ts:1500-1520` `createMessagesList(history, messageId)`：`while (currentId !== null && currentId !== undefined) { ... list.push(message); currentId = message.parentId; }` 最后 `list.reverse()` | 顺序 = 根 → `currentId` 的唯一路径；兄弟节点不在路径上 |
| 回溯有环保护 | 同函数：`visitedMessageIds` Set，命中则 `console.warn('Circular dependency detected in message history', currentId)` 并 break | 数据损坏时截断而不是死循环 |
| 子节点清单单独维护在父节点上 | `history.messages[x].childrenIds` 被多处读取（如 `Chat.svelte:1634-1643` 的 `getDeepestChildId`、`:5855-5859` 的 stop 处理） | `childrenIds` 与 `parentId` 是同一关系的双向表达，必须同时维护 |
| 切分支 = 改 `currentId` 到该分支的最深子孙 | `src/lib/utils/index.ts:1522-1548` `getDeepestChildId`；`Chat.svelte:1639-1643`：`history.currentId = getDeepestChildId(history, _messageId);` | 所以点某条消息会顺带跳到它那条分支的末尾，而不是停在中间 |
| 刷新时 `currentId` 来自服务端保存的 `current_message_id` | `Chat.svelte:3763-3767`：`if (history.currentId !== initialHistory.currentId) chat.current_message_id = history.currentId;` … `history.currentId = chat.current_message_id;` | DB 里存了"当前看的是哪条" |
| 搜索定位也走同一条回溯 | `Chat.svelte:1634-1638`：`history.currentId = getDeepestChildId(history, target)` | 与分支切换共用逻辑 |

### 3.2 流式更新的是哪个对象

**结论**：更新的是 `history.messages[messageId]` **同一个对象**；事件里可能带"全量 output 快照"也可能带"delta"，处理函数按字段分支：`output` 优先整体替换，`choices` 才做累加。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 事件处理直接改传入的消息对象 | `Chat.svelte:4407-4470`：`message.output = output; message.content = getOutputText(output);`（`:4430`）；`message.content += choices[0]?.message?.content`（`:4449`）；`message.content += choices[0]?.delta?.content`（`:4453-4456`）；`message.content = content`（`:4469`） | `output` 分支是"快照替换"，`choices` 分支是"增量累加"，两种协议并存 |
| 更新完成后写回树并强制触发响应式 | `Chat.svelte:4526`：`history.messages[message.id] = message;`，随后 `await tick()`；文件内大量 `history = history;`（`:1886`、`:2230`、`:2965`、`:4062`、`:4404`、`:4492` 等） | 就地改对象不会触发 Svelte 更新，所以必须整体赋值一次 |
| 完成时打 `done` 与结束时间 | `Chat.svelte:4495-4496`：`message.done = true; message.meta = { ...message.meta, response_ended_at: Date.now() / 1000 };` | `done` 是"是否还有 stream 覆盖它"的判定字段 |
| 事件顺序用 `sequence` 去重/判空洞 | `Chat.svelte:1701-1747` `applySequencedCompletionEvent`：`if (lastSequence !== undefined && sequence <= lastSequence) return 'skipped';`；`if (sequence > (lastSequence ?? 0) + 1 && allowRefresh && !$temporaryChat && ...) { void refreshChat(); return 'gap'; }` | 空洞时不是补发，而是**整篇重读**（快照兜底） |
| 事件先入队再按序 drain | `Chat.svelte:1760-1800` `drainStreamQueues`：`const event = messageStreams[messageId].queue.shift(); ... if (result === 'gap') { queue.unshift(event); }` | 并发事件串行化，避免交错写同一对象 |
| 合并刷新结果时保留本地更新 | `Chat.svelte:1801-1887` `mergeChatMessages`：按 `stream_sequences` 比较，`if (typeof incomingSequence === 'number' && !message.done) { getMessageStream(...).sequence = incomingSequence; }`；并用 `local.done === true && message.done === false` 决定是否强制 `done = true` | 这是"旧快照不能把新流打回去"的核心 |

### 3.3 刷新后从哪里加载

**结论**：从 **DB 的 chat JSON** 加载整棵树，同时服务端在返回前把 **Redis 里的 run 响应流**覆盖到对应消息上（`content`/`output`/`done=false`），存在活跃流时还附带 `stream_sequences`，并附带 `run_ids`。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 客户端加载入口 | `Chat.svelte:3628` `loadChat(...)`，内部 `getChatById(localStorage.token, id, signal)`（`:3661`） | 单个 REST 请求拿到整篇 |
| 服务端读取 chat 并覆盖响应流 | `backend/open_webui/routers/chats.py:1577-1610`：`data = apply_response_streams(data, await get_response_streams_by_chat_id(request.app.state.redis, id))`；随后 `data['run_ids'] = ... list_run_ids_by_item_id(...)` | 覆盖发生在**读路径**上，不是写路径 |
| 覆盖规则 | `chats.py:108-140` `apply_response_streams`：对每个 stream 找到同 id 消息，`message['content'] = stream.get('content','')`、`message['output'] = stream.get('output') or []`、`message['done'] = False`，并累积 `stream_sequences[message_id] = sequence` | 只要 Redis 里还有该 run 的流，DB 的旧内容就会被**整段替换**为流快照 |
| 同时兼容旧格式 | 同函数：`legacy_messages = chat_data.get('chat', {}).get('messages')`，若为 list 也做一遍覆盖 | 说明 DB 文档里同时存在 `chat.history.messages`（树）与 `chat.messages`（线性列表）两种表示 |
| 写入时确实写了两份表示 | `Chat.svelte:6111-6123` `saveChatHandler`：`updateChatById(..., { models, history: history, messages: createMessagesList(history, history.currentId), files })` | 线性列表是派生投影，但确实是第二个可被读取的字段 |
| 响应流存在 Redis，有 TTL | `backend/open_webui/runs.py:28` `REDIS_RESPONSE_STREAMS_KEY`；`:205-235` `save_response_stream(...)`：`redis.set(f'{KEY}:{run_id}', snapshot, ex=REDIS_RESPONSE_STREAM_TTL ...)`；`backend/open_webui/env.py:383-385` 默认 `3600` 秒 | 超过 TTL 后刷新只能看到 DB 内容 |
| 读取全部响应流 | `runs.py:300-331` `get_response_streams_by_chat_id(redis, chat_id)`：按 run 列表 `pipe.get(...)`，兼容旧 hash 字段 | 与 chat 读接口同一次请求完成 |
| 加载时也把本地已有内容与远端对齐 | `Chat.svelte:3747-3772`：比较 `loadedSequence > localSequence` 才覆盖，并把 `loadedSequences` 写回 `messageStreams` | 刷新与"另一标签页在写"能共存 |

### 3.4 是否存在"history + run snapshot"双源

**结论**：**存在，但形态与 LibreChat 不同**。DB chat JSON 是"树 + 线性列表"的持久化副本；Redis 的 response stream 是"每个 run 的 output 快照"，它**不参与前端合并决策**，而是在服务端读取时直接覆盖 DB 消息，再由 `stream_sequences` 让前端判断"谁是更新的"。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 持久化副本：DB 一个文档装整棵树 | `chats.py:1577-1610` 读取 `chat.chat`；`Chat.svelte:6111-6123` 写入 `history` 与派生的 `messages` | 文档内两种表示，读路径以 `history.messages` 为准 |
| 运行态副本：Redis 每个 run 一条快照 | `runs.py:205-235`（写）、`:300-331`（读）；`runs.py:195-201` `list_run_ids_by_item_id` | 快照粒度是"某个 message 的 output 数组 + sequence" |
| 合并发生在服务端读路径 | `chats.py:1595-1600` | 前端拿到的是"已经合并过的"数据，不需要自己决定"DB 还是 Redis" |
| 前端只用 `sequence` 做新旧判定 | `Chat.svelte:1701-1747`（事件）、`mergeChatMessages`（`Chat.svelte:1801-1887`，读 `chat?.stream_sequences`） | 没有全局版本号，是 per-message 的序号 |
| 服务端也有"活跃 run 集合"作为第三处状态 | `runs.py:112-131` `redis_list_runs`（用 `EXISTS` 过滤过期 key，并清理 stale set）、`:399-402` `has_active_runs` | 集合是索引，不是内容；内容仍在每个 run 的 key 里 |
| 没有"历史 + 快照"的显式优先级 API | 对比 LibreChat 的 `resumeState.aggregatedContent`；Open WebUI 的快照只以"覆盖后的 chat"形式出现 | 这是两者最本质的差异（见 §4） |

### 3.5 活跃 run 能否自动续接

**结论**：能"继续收到后续事件"，但**不是重新订阅某个流**：服务端把事件发到 `user:{user_id}` 房间，刷新后 socket 重新加入该房间即可继续收；客户端额外调 `GET /api/v1/chats/{id}/runs` 确认"还有没有 run 在跑"，并重读 chat 拿快照。**只有临时会话**有显式的 `POST /runs/resume` 返回快照流。

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 事件发到用户房间，不是会话房间 | `backend/open_webui/socket/main.py:1759-1782`：`room = f'user:{user_id}'`；临时会话才改成 `owner['session_id']`；随后 `sio.emit('events', {...}, room=room)` | 同一用户的所有标签页都收到，刷新后自然继续 |
| 连接/加入时进入用户房间 | `socket/main.py:675-704`（`connect` 与 `user_join`），`:739` `sio.enter_room(sid, f'user:{user.id}')` | 房间成员身份来自登录态，不需要"订阅 id" |
| 会话房间另有用途 | `socket/main.py:1033` `sio.enter_room(sid, f'chat:{chat_id}')`（`events:chat` join）；前端 `Chat.svelte:1923-1948` `syncChatRoom` | 用于在线状态/协作，不是生成事件通道 |
| 刷新/重连后的显式检查 | `Chat.svelte:2438-2497` `handleSocketConnect`：`const runs = await getRunIdsByChatId(localStorage.token, id)`；`runIds = runs.run_ids?.length ? runs.run_ids : null;`；若 `!runIds && hasPendingAssistantLeaf()` 则 `await loadChat()` | 用 run 集合判断"是否还在跑"，用重读拿快照 |
| 重连后还会主动重读一次 | `Chat.svelte:2481-2484`：`syncChatRoom(...)` 后 `void refreshChat();`（注释 `Updates sent while disconnected were missed.`） | 断线期间漏的事件靠整篇重读补齐 |
| 房间加入成功后按需重读 | `Chat.svelte:1942-1948`：若 `messageStreams` 里有 sequence 或存在 pending assistant leaf，则 `void refreshChat()` | 与上一条互补：一个在 socket 连接时，一个在房间确认时 |
| 显式 resume 只覆盖临时会话 | `backend/open_webui/main.py:2267-2283` `POST /api/v1/chats/{chat_id}/runs/resume`：校验 `register_temporary_chat_session(...)`，返回 `{ 'run_ids': ..., 'streams': await get_response_streams_by_chat_id(...) }` | 持久会话没有对应端点；它靠 3.3 的"读时覆盖" |
| 客户端对临时会话确实调用它 | `Chat.svelte:2438-2478`：`resumeTemporaryChat(localStorage.token, id, $socket.id)`，拿到 `result.streams` 后按 `stream.sequence > localSequence` 覆盖 `message.output` | 这是全仓库唯一"显式 resume 协议" |
| 服务端判定"活跃"的口径 | `runs.py:399-402` `has_active_runs`：只判断集合非空 | 不判断进度，也不判断是否卡死 |
| 过期 run 的清理 | `runs.py:112-131` `redis_list_runs`：`EXISTS` 过滤 + 清理 stale set | 进程崩溃留下的集合会被逐步收敛 |

**不能自动续接的边界**（推断）：生成进程本身死亡时，Redis 里的 stream 快照停在最后一帧，`run_ids` 随 key 过期而消失；前端在 `loadChat` 里对"没有 pending run 但消息未完成"的处理是**标记结束**（`Chat.svelte:3829-3848`：`if (pendingRunIds.length === 0) { for (...) if (canFinish(message)) { message.done = true; ... } }`），即"承认中断"，不重跑。

### 3.6 消息排序依据

| 层 | 依据 | 证据 |
| --- | --- | --- |
| 1. 显示哪些消息 | 从 `currentId` 沿 `parentId` 到根的唯一路径 | `src/lib/utils/index.ts:1500-1520` |
| 2. 该路径的顺序 | 回溯后 `reverse()`，即根在前 | 同上 |
| 3. 兄弟之间选谁 | `currentId` 落在哪个分支；切换时用 `getDeepestChildId` 走 `childrenIds.at(-1)` | `utils/index.ts:1522-1548` |
| 4. 新消息插到哪 | 作为父节点的 `childrenIds` 追加项；随后把 `history.currentId` 指到最新回复 | `Chat.svelte:4292`、`:4341`、`:4613`（push）、`:4300`、`:4617`（currentId） |

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 完全不按时间戳排序 | 全仓库渲染路径上没有对消息按 `timestamp` 排序的代码；`createMessagesList` 只做回溯+反转 | 时间戳只用于 UI 展示与 `response_ended_at` |
| `childrenIds` 的顺序决定"最新分支" | `getDeepestChildId` 取 `childrenIds.at(-1)` | 与"最后一个孩子是最新"的约定绑定 |
| 与 DB 里的线性 `messages` 字段无关 | 渲染只用 `history.messages` + `currentId`；`messages` 只在保存与旧格式兼容时出现（`chats.py:127-140`） | 若第三方读 `chat.messages` 并当顺序源，会与页面不一致（尤其是分支场景） |

### 3.7 可靠之处与不足

**可靠之处（有证据）**

1. **状态模型简单**：一棵树 + 一个 `currentId`，渲染是纯投影（`utils/index.ts:1500-1520`）；不存在"数组副本 vs 树副本"的双写。
2. **读时合并，写时不必协调**：DB 只存树；Redis 只存 run 快照；合并只在 `GET /chats/{id}` 一处发生（`chats.py:1595-1600`），前端不需要实现"两源仲裁"。
3. **sequence 让旧快照无法回退新流**：事件去重、空洞检测、合并比较都用同一序号（`Chat.svelte:1701-1747`、`1801-1887`）。
4. **事件按用户房间广播**：刷新后无需"重新订阅"，只要 socket 重连就继续收（`socket/main.py:1759-1782`）。
5. **DB 增量写**：`message`/`replace` 等事件直接 `upsert_message_to_chat_by_id_and_message_id`（`socket/main.py:1841-1879`），进程崩溃时 DB 里通常已有较新的内容，加上 Redis 快照覆盖，刷新看到的不会"回到开头"。
6. **过期收敛**：`EXISTS` 过滤与 TTL 让僵尸 run 不会永久阻塞（`runs.py:112-131`、`env.py:383-385`）。

**不足（有证据或可定位的结构性问题）**

1. **没有正式的运行态快照契约**：除临时会话外，没有"给我这个 run 的 resume 快照"的 API；持久会话靠"读 chat 时顺带覆盖"，语义藏在 `apply_response_streams` 里（`chats.py:108-140`）。
2. **恢复依赖 Redis TTL**：默认 1 小时后，刷新只能拿 DB 内容；`done=false` 的残留消息要靠前端 `canFinish` 兜底标结束（`Chat.svelte:3829-3848`）。
3. **进程死亡后无重放**：没有事件日志，只有"最后一帧快照"；中断点之前的内容在 DB 里可能是旧值（这一点与 LibreChat 相同，但 Open WebUI 没有 `unfinished` 这样的显式标记字段）。
4. **就地对象变更 + `history = history` 的写法**使状态边界难以静态推理：任何遗漏一次整体赋值都会导致"数据已变但界面不更新"；反过来，任何一次多余的赋值都会让整棵树重渲染。
5. **同一文档两种表示**（`history.messages` 树 + `messages` 线性列表），且读路径都认（`chats.py:127-140`），外部消费者容易取错源。
6. **`childrenIds` 与 `parentId` 双向维护**：任何一处只更新一边，就会让 `createMessagesList`（用 parentId）与分支按钮（用 childrenIds）看到不同的拓扑。

---

## 4. 对照表（只对照事实，不合并成"框架能力"）

> 两产品是各自完整的产品实现，不是可拆装的框架。下表只用于对照"同一问题它们各自怎么解"，任何一行都不能推导出"某个通用框架提供了这个能力"。

| 维度 | LibreChat `0587a81` | Open WebUI `v0.14.0` |
| --- | --- | --- |
| 页面权威状态 | TanStack Query 缓存中的**扁平消息数组** `[messages, conversationId]`，渲染时 `buildTree` | 组件内的**一棵树** `history.messages` + `history.currentId` |
| 是否另存一份线性数组 | 否（数组就是缓存本身，树是派生） | 是（持久化时另写 `messages` 线性投影，见 `Chat.svelte:6111-6123`） |
| 树如何重建 | `parentMessageId` + 先索引后链接，显式 order-robust（`messages.ts:52-127`） | `parentId` 回溯 + `childrenIds` 维护（`utils/index.ts:1500-1548`） |
| 流式更新的对象 | stream state → rAF 合并 → Query 缓存数组（`step.ts:272-300`） | 同一 message 对象就地改（`Chat.svelte:4407-4470`） |
| 更新粒度 | per-token delta 折叠 | 事件二选一：`output` 全量替换，或 `choices` 增量累加（`:4430` vs `:4449/:4453`） |
| 刷新加载来源 | DB 消息数组 + `/chat/status` 运行态 | DB chat JSON（服务端读时用 Redis 快照覆盖） |
| 运行态存放 | 可插拔 `jobStore`（内存或 Redis）中的 job + resumeState；`runtimeState` 在进程内 | Redis per-run response stream（`output` + `sequence`） |
| 双源形态 | 历史（DB）+ 运行态快照（Redis），**客户端合并** | 历史（DB）+ 响应流快照（Redis），**服务端读时合并** |
| 谁是权威 | 快照优先，注释明写（`resume.ts:224-234`） | 有快照就以快照覆盖，无显式优先级 API（`chats.py:108-140`） |
| 自动续接触发 | 消息加载完 + `resumableEnabled` + 有活跃 job（`resume/load.ts:157-166`） | socket 重连 → 查 `run_ids` → 重读 chat（`Chat.svelte:2438-2497`） |
| 续接方式 | 重建 submission，**订阅同一个 job 的流** | 事件本就是用户房间广播，**重连即继续收**；临时会话另有 `POST /runs/resume` 取快照 |
| 终态一致性防护 | `terminalPersistencePending` → 503 + `Retry-After`（`agents/index.js:527-540`） | 无等价栅栏；靠 `sequence` + 合并规则（`Chat.svelte:1801-1887`） |
| 中断的可识别标记 | 有：`unfinished: true`（`request.js:2148-2270`、`:3043-3068`） | 无专用字段，靠 `done=false` + 前端 `canFinish` 兜底（`Chat.svelte:3829-3848`） |
| 排序依据 | 父子树 + 兄弟数组序（`createdAt: 1` 升序）+ siblingIdx（默认最新） | 父子路径回溯，兄弟按 `childrenIds` 顺序（最新在末尾） |
| 分支选择是否持久 | 内存态（Jotai），刷新靠 `resumeState` 恢复 | 存 `current_message_id` 到 chat 文档（`Chat.svelte:3763-3767`） |
| 失败模式（失去运行态后） | DB 里一条 `unfinished` 消息，不会自动重跑 | 快照过期后剩 DB 内容，前端把未完成消息标结束 |
| 复杂度来源 | 状态多、合并规则多、ID 对位多 | 就地变更多、双向关系（parentId/childrenIds）多、读时隐式合并 |

---

## 5. 对本项目的正反面启示

> 本项目（`ai-example`）是 Spring Boot(JDK21, H2) + Vue3 的单实例全栈演示，含两条运行时路线：后端 Agent Loop 与前端 AI Runtime（见仓库 `README.md`）。以下"依据"列写清是**源码事实**还是**由事实推出的工程判断**。

### 5.1 正面：值得照搬的四条

| 启示 | 依据 | 性质 |
| --- | --- | --- |
| **渲染顺序必须由 `parentId` 重建，不能由数组位置决定**。把 transcript / DONE 快照 / 页面消息统一投影到同一棵父子结构上，"当前 run 的顺序错"就不会泄漏到刷新 | LibreChat `messages.ts:52-127`（order-robust 的动机注释就是"流式缓存写入可能把子节点写在父节点之前"）；Open WebUI `utils/index.ts:1500-1520`（渲染是回溯投影） | 证据（两产品都这么做）+ 推断（适用本项目） |
| **给"在飞响应"一个确定性 ID 约定，并在落库后按约定对位**。例如 `responseId = userMessageId + "_"`，落库后去掉后缀；刷新时先按 id 找行，找不到再插 | LibreChat `request.js:2167-2169`（`resumeState.responseMessageId \|\| \`${...messageId}_\``）、`placement.ts:11-61`（识别 `_` 后缀为"预分配响应"）、`mergeResumeMessages`（splice 删预分配行或原位替换） | 证据 + 推断 |
| **"终态已生成"与"终态已持久化"必须分开，并且对读取方可见**。读取方在持久化完成前应拿到"稍后重试"，而不是一个看起来像未完成的状态 | LibreChat `agents/index.js:527-540`：`terminalPersistencePending` → `503` + `Retry-After: 1`；`request.js:3306-3323` 终态写 `unfinished` | 证据（LibreChat 的做法）+ 推断（本项目 SSE DONE 与 DB 写之间存在同类窗口） |
| **中断要有显式标记，不要靠内容长度或 `done` 猜** | LibreChat `unfinished`（断连/暂停/终态三处）；反观 Open WebUI 只有 `done=false`，需要前端 `canFinish` 还原"这轮结束了" | 证据（两者差异）+ 推断 |

补充一条"读时合并"的可借鉴点：本项目的 H2 是单实例、单写者，完全可以像 Open WebUI 一样**在后端读取接口里一次完成"历史 + 运行态"的合并**（`chats.py:1595-1600`），让前端不做仲裁；这比在 Vue 里维护两套状态更省心。**前提**是运行态也必须可持久读取（见 5.2 的反面第 1 条）。

### 5.2 反面：不要照搬的五条

| 反例 | 为什么不能照搬 | 依据 |
| --- | --- | --- |
| **不要复制 LibreChat 的多状态合并体系** | 它需要同时维持：消息缓存、stream state、job store、resume state、submission atom、siblingIdx。`placement.ts` 与 `mergeResumeMessages` 的每个分支都在补偿一种"合并错位"。单实例演示项目引入这套，维护成本远大于收益 | 证据（代码结构与注释）+ 推断（成本收益） |
| **不要把运行态只放在内存或带 TTL 的缓存里** | 两产品都有"只能承认中断"的退化路径：LibreChat 在默认（内存 store）部署下进程一死就退化为一条 `unfinished` 行；Open WebUI 在快照 TTL 过期后退化为 `done=true` 的截断消息。若本项目要求"刷新必续"，运行态必须落库（H2 表），不能只靠进程内 Map | 证据（LibreChat 的 store 可插拔、`runtimeState` 在进程内；Open WebUI 的 `env.py:383-385` TTL 3600）+ 推断 |
| **不要用"就地改对象 + 整体赋值触发更新"的方式维护消息树** | Open WebUI 到处是 `history.messages[id] = message; history = history;`（`Chat.svelte:1886/2230/2965/4062/4404/4492` 等）。在 Vue3 里等价写法依赖深层响应式，容易出现"改了没渲染"或"整棵树重渲染"；一旦漏掉一次赋值就是难查的 UI 不同步 | 证据（写法本身）+ 推断（Vue 响应式差异） |
| **不要让同一份持久化文档里存在两种可被读取的消息表示** | Open WebUI 的 chat 文档同时有 `history.messages`（树）和 `messages`（线性列表），读路径两者都认（`chats.py:127-140`）。外部消费者取错字段就会得到与页面不同的顺序 | 证据 + 推断 |
| **不要用"事件空洞就补发"代替"整篇重读"** | Open WebUI 在检测到 `sequence` 空洞时直接 `refreshChat()` 整篇重读（`Chat.svelte:1716-1726`），而不是尝试补中间事件。补发需要事件日志与精确游标，成本高且易错；本项目没有事件日志，更应选择重读 | 证据（Open WebUI 的选择）+ 推断 |

### 5.3 针对"DONE 快照顺序正确、transcript 顺序错误并影响刷新"的具体建议

以下是推断（基于两产品的结构对比），但每条都能对应到一个可验证的现象：

1. **先定位 transcript 的数据来源**：如果 transcript 是"按到达顺序 append 的数组"，而 DONE 快照是"按 messageId 归并的列表"，两者必然在"当前 run 有兄弟/重生成/工具多步"时分歧。修法是让 transcript 也走父子结构（LibreChat 的 `buildTree` 或 Open WebUI 的 `createMessagesList`），而不是各自排序。
2. **当前 run 的占位消息必须显式带上 parent**：LibreChat 在把 resume 的响应放回数组时，强制 `parentMessageId: userMessage.messageId`（`placement.ts:203-233`）；否则占位行会成为"幽灵根"，把线程折成一条错分支。
3. **落库时按 ID 覆盖而不是追加**：LibreChat 的 partial 与终态共用同一个 `responseMessageId`（`request.js:2167-2169`），所以断连保存不会被终态写成两条。若本项目当前是"每帧 append 一条"，刷新后必然出现重复或顺序颠倒。
4. **刷新读取时先做一次"按 ID 去重 + 补齐 parent"的规整**，再做渲染；这相当于把 Open WebUI 的 `apply_response_streams`（覆盖）与 LibreChat 的 `getResumeMessageIndexes`（对位）合并成一步。

---

## 6. 局限与未验证项

1. **只做静态源码阅读**：没有启动 LibreChat（需要 Mongo/Redis/多服务）或 Open WebUI（需要 Python 后端 + Redis），因此"刷新后实际表现"属于源码推演，不是实测。报告中所有"能/不能自动续接"的结论都基于代码路径，不是运行观察。
2. **浅克隆**：本地仓库为浅克隆，无法用 `git log`/`git blame` 追溯某段逻辑的引入原因；行号只对应当前 SHA。
3. **未审计全部入口**：LibreChat 的 agents / assistants / 子代理线程 / 并行内容（`POST /branch`）等分支只读到与会话视图相关的部分；Open WebUI 的 shared chat、temporary chat 的部分分支（如 `shared=true` 时的写入抑制）未逐一核对。
4. **Open WebUI 的 socket 行为部分靠客户端代码推断**：例如"刷新后仍能收到后续事件"依赖 `socket/main.py:1759-1782` 的 `room = f'user:{user_id}'` 与 `connect/user_join` 的 `enter_room`；未验证多标签页、跨设备、断线重连退避下的实际时序。
5. **`apply_response_streams` 是否原地修改共享对象未验证**：该函数直接改 `chat_data`（`chats.py:113-140`）；若 `shared_chat_response` 返回的是缓存对象，可能存在跨请求污染。本报告未追到该函数的实现，故不下结论。
6. **Redis Cluster 行为未验证**：`runs.py` 的 pipeline/`EXISTS`/TTL 在单机 Redis 下语义清楚，Cluster 下的跨槽行为（`pipe.get` 多 key）未实测。LibreChat 的 `GenerationJobManager` 同理。
7. **未验证版本兼容**：LibreChat 的 `buildMinimalResumeSubmission`（旧服务端无 `resumeState`）与 Open WebUI 的 legacy `messages` 数组分支（`chats.py:127-140`）说明两者都保留旧格式兼容；本报告未构造旧数据验证。
8. **两产品的"暂停/审批"链路只读到持久化点**：LibreChat 的 `pendingAction` 投影、Open WebUI 的 `pending_approval` 计数，均未追到 UI 提交闭环。
9. **未比较许可证与可复用性**：本报告只讨论机制，不构成"可以直接拷贝代码"的建议。

### 复现方式

```bash
git clone --depth 1 https://github.com/LibreChat-AI/LibreChat.git   # 旧地址 danny-avila/LibreChat 301 到此处
cd LibreChat && git rev-parse HEAD        # 0587a819f4e5b535166fdb20699fe8c179679426
git describe --tags                        # fatal: No names found（浅克隆未取 tag，不代表上游无 tag）

git clone --depth 1 --branch v0.14.0 https://github.com/open-webui/open-webui.git
cd open-webui && git rev-parse HEAD        # f8e9e6cef585b4bb83029d717ac4bef47ddb2a28
```

### 引用索引（按出现顺序）

LibreChat：

- `packages/data-provider/src/messages.ts:52-150` — `buildTree`
- `packages/data-provider/src/api-endpoints.ts:102-118` — `messages()` URL
- `packages/data-provider/src/data-service.ts:1685-1710` — `getMessagesByConvoId` / `getMessageById`
- `packages/data-schemas/src/methods/message.ts:3605-3629` — `getMessages`（`createdAt: 1`）
- `packages/data-schemas/src/methods/message.ts:5243-5280` — `getMessagesByCursor`（列表分页）
- `api/server/routes/messages.js:145-247` — 分页列表端点
- `api/server/routes/messages.js:440-481` — `GET /:conversationId` 整段读
- `client/src/data-provider/Messages/queries.ts:52-96` — `getStableMessages` / `fetchConversationMessages`
- `client/src/data-provider/Messages/queries.ts:202-330` — `loadConversationMessages` / `useGetMessagesByConvoId`
- `client/src/hooks/Messages/useBuildMessageTree.ts:12-78` — 分支选择
- `packages/chat/src/react/thread.ts:15-20` — `siblingIdxFamily` 默认 0
- `packages/chat/src/react/stream/step.ts:272-300, 394-455` — 合并写与 flush
- `packages/chat/src/react/stream/resume/load.ts:41, 99-113, 157-166, 380-410` — `useResumeOnLoad`
- `packages/chat/src/react/chat/session.tsx:84-95` — resume 接线
- `packages/chat/src/core/resumable/resume.ts:190-234` — resume submission 与快照优先级
- `packages/chat/src/core/resumable/placement.ts:11-61, 163-233` — ID 对位与放回
- `packages/chat/src/core/resumable/sync.ts:110-140` — SYNC 合并
- `client/src/data-provider/SSE/queries.ts:19-38` — `fetchStreamStatus`
- `api/server/routes/agents/index.js:462-467, 476-604` — `/chat/active`、`/chat/status/:conversationId`
- `api/server/controllers/agents/request.js:2148-2295` — 断连快照 + `allSubscribersLeft`
- `api/server/controllers/agents/request.js:3043-3068` — HITL 暂停落 `unfinished`
- `api/server/controllers/agents/request.js:3300-3325` — 终态 `unfinished`
- `packages/api/src/stream/GenerationJobManager.ts:978-1016, 1620, 3758` — job manager 架构（可插拔 store / 进程内 runtimeState）与 `terminalPersistencePending`

Open WebUI：

- `src/lib/components/chat/Chat.svelte:651-661` — `history` 声明
- `src/lib/components/chat/Chat.svelte:1634-1645` — `getDeepestChildId` 切分支
- `src/lib/components/chat/Chat.svelte:1701-1747` — `applySequencedCompletionEvent`
- `src/lib/components/chat/Chat.svelte:1760-1800` — `drainStreamQueues`
- `src/lib/components/chat/Chat.svelte:1801-1887` — `mergeChatMessages`
- `src/lib/components/chat/Chat.svelte:1889-1930` — `refreshChat`
- `src/lib/components/chat/Chat.svelte:1923-1948` — `syncChatRoom`
- `src/lib/components/chat/Chat.svelte:2438-2497` — `handleSocketConnect`
- `src/lib/components/chat/Chat.svelte:3628-3870` — `loadChat`
- `src/lib/components/chat/Chat.svelte:4407-4548` — `chatCompletionEventHandler`
- `src/lib/components/chat/Chat.svelte:6111-6123` — `saveChatHandler`
- `src/lib/utils/index.ts:1500-1548` — `createMessagesList` / `getDeepestChildId`
- `backend/open_webui/routers/chats.py:108-140` — `apply_response_streams`
- `backend/open_webui/routers/chats.py:1577-1610` — `GET /api/v1/chats/{id}`
- `backend/open_webui/runs.py:28, 112-131, 195-201, 205-235, 300-331, 399-402`
- `backend/open_webui/main.py:2240-2300` — `/runs`、`/runs/resume`、`/runs/cancel`
- `backend/open_webui/socket/main.py:675-704, 739, 1759-1782, 1841-1879`
- `backend/open_webui/env.py:383-385` — `REDIS_RESPONSE_STREAM_TTL`
