身份核对通过（`agentId`/`usageAgentId`=`agent-405`，`modelAlias`/`usageModel`=`DeepSeek/deepseek-flash`，usageTime 为当前毫秒）。

**关于落盘**：本 agent 为只读调研角色（无 Write/Edit 工具，且规则禁止用 Bash 写文件），因此无法直接生成 `<RUNTIME_LOG_DIR>/chainlit.md`。下面给出**该文件的完整正文**，请主控原样落盘到上述路径；核心结论置于文首，正文内含证据/推断分离与全部 URL。

---

# Chainlit 调研：Message/Step、数据层、chat resume 与 websocket 流式更新

- 取证对象：`chainlit/chainlit`，**tag `2.12.0`**（release published 2026-08-25），**commit `0565fd0eccb915fce159929598b053ed79f6e0c9`**
- 取证方式：只读，直接读 tag 下的 raw 源码 + 官方文档站；**行号 = 该 tag raw 文件内的行号**
- 关键 URL 见文末「参考」。文档站以 `docs.chainlit.io` 为准（版本对应 2.x）

## 0. 核心结论（先给结论，论证在下文）

1. **渲染模型**：服务端只维护**一张扁平的 step 表**（`Step`，Message 是 `type=assistant_message/user_message` 的特例，官方明说 message 不能嵌套）；客户端拿到扁平列表后，用 **`addMessage` 按 `parentId` 折叠成树**（子步挂到父的 `steps[]`），再递归渲染。折叠是**唯一入口**：`new_message`、`stream_start`、`resume_thread` 重放都走同一个函数。
2. **是否天然避免"重复/错序"**：**只避免了一半**。
   - 天然避免：id 级幂等 —— 命中已有 id 一律 `updateMessageById` 原地替换，所以"实时帧 + 历史重放"不会产生两条同 id 消息（这是他们不会出现"幻影卡"的根本原因）。
   - 不避免：① **子步先于父到达会被静默丢弃**（`addMessageToParent` 找不到父时原样返回）；② DB 只按 `"startTime"` 排序，无 seq、无兄弟序号，同父下兄弟顺序 = 到达顺序（实时）/startTime（重放）；③ 流式 token **不落库**，重放拿不到"半截内容"。
3. **chat resume 恢复的是历史，不是活跃生成**。`@cl.on_chat_resume` 官方三件事：把持久化的 messages/elements 发给 UI、恢复 user session、交给你重建 agent。源码侧 = `get_thread` → `on_chat_resume(thread)` → 把 message 类 step 灌回 `chat_context` → `resume_thread` 事件下发整份 thread。**没有 token 断点、没有 seq/offset、没有补帧**。
4. **刷新后确实从 DataLayer 重建统一消息树**（前提：`dataPersistence` + 认证 + `threadResumable` + 有 `thread_id_to_resume`）：`/thread/{id}` 页面 → `AutoResumeThread` → `idToResume` → socket auth.threadId → 服务端 `resume_thread` → 客户端 `for (step of thread.steps) addMessage(...)` → `setMessages` 覆盖。只读/分享页走 REST + 同一个 `nestMessages`。
5. **断流后不会自动续传"生成"**。只有**同一页面内的 socket.io 重连**会 `restore_existing_session` 复用旧 session 并把 emit 重绑到新 socket，从而"继续收到"旧任务的后续帧（这是会话/传输层恢复）。**整页刷新**会新建 session（前端 `sessionId` 每次页面加载新生成），只能重放历史；旧 session 的 in-flight 任务**不会被取消**（`disconnect` 不 cancel，只有 `stop` 才 cancel），它继续跑完并落库，但帧发往已断开的 sid。
6. **持久化写点极少且是"fire-and-forget"**：`create_step` / `update_step(=upsert)` / `create_element` / `update_thread`；**流式 token 不写库**。一致性风险：`asyncio.create_task(...)` 未 await 且 `try` 只包住 `create_task` 本身（任务内异常不会被 except 捕获）、首交互前的写入被 `queue_until_user_message` 缓存在进程内、upsert 的 COALESCE/LEAST 语义是"合并而非覆盖"、thread.metadata 合并**无 CAS**、`get_thread` 全量无分页。
7. **对本项目的启示**：我们比 Chainlit 多一层"服务端权威快照 + 帧归档 + 续跑驱动"，Chainlit 恰好缺这一层；但它的 **"单一 id 幂等折叠函数"** 值得照搬，而它的 **fire-and-forget 落库、无 CAS、单帧全量 resume** 不要照搬。**务必分清三种恢复**：历史重放（我们已有）/ 传输层重连（socket.io restore，Chainlit 有）/ 生成级续跑（我们有，Chainlit 没有）——混谈会得出错误结论。

---

## 1. 证据基线：版本与源码布局【证据】

| 项 | 值 |
|---|---|
| tag | `2.12.0` |
| commit | `0565fd0eccb915fce159929598b053ed79f6e0c9` |
| 后端 | `backend/chainlit/{message.py,step.py,emitter.py,socket.py,session.py,server.py,data/*}` |
| 前端 | `frontend/src/**`（Next/React UI）、`libs/react-client/src/**`（`@chainlit/react-client` 0.5.0，socket 与消息树折叠都在这里） |
| 文档 | `docs.chainlit.io`（on-chat-resume / data-persistence / concepts.step / concepts.message） |

## 2. Message / Step 的层级与顺序

### 2.1 数据形状【证据】

- `StepDict` 字段：`name/type/id/threadId/parentId/streaming/metadata/input/output/createdAt/start/end/generation/showInput/defaultOpen/autoCollapse/language/...`
  - `backend/chainlit/step.py:45-70`
- `Step.to_dict()` 产出上述字典，`parentId` 来自 `self.parent_id`：`backend/chainlit/step.py:304-330`
- 客户端契约 `IStep`：`type` 为 `assistant_message|user_message|system_message|run|tool|llm|embedding|retrieval|rerank|undefined`，含 `parentId`、`steps?: IStep[]`、`streaming`、以及 **legacy `indent`**
  - `libs/react-client/src/types/step.ts:3-40`
  - 服务端 `StepType/TrueStepType` 实际来自 `literalai.observability.step`（`backend/chainlit/step.py:10`）——本报告未拉取 literalai 源，**客户端 union 是 UI 真正渲染的契约**。

### 2.2 层级怎么来的：调用栈推断 + 显式 parent_id【证据】

- 上下文管理器 `async with Step(...)`：
  - `__aenter__`：`start = utc_now()`；若无 `parent_id`，取 `local_steps` 栈顶作为父；压栈；**立即 `await self.send()`**（父先落库、先发 UI）
  - `__aexit__`：`end = utc_now()`；异常写入 `output/is_error`；出栈；`await self.update()`
  - `backend/chainlit/step.py:459-483`
- 同步版 `with Step(...)`：enter 里 `asyncio.create_task(self.send())`、exit 里 `create_task(self.update())`（**send/update 变成并发任务**）
  - `backend/chainlit/step.py:485-499`
- `@cl.step(...)` 装饰器 = 上面两种用法之一（`step.py:96-170`），父链同样来自 `local_steps`（`chainlit.context` 的 ContextVar）。
- **【推断】** 因为父在 `__aenter__` 就 send（startTime 更早），DB 按 startTime 排序时"父在子前"通常成立；但 `local_steps` 是 ContextVar，**跨 `asyncio.create_task` 的子任务**继承的是创建时刻的快照——父步若在任务创建之后才创建，子步不会自动挂到父上。

### 2.3 CoT 可见性影响"发到 UI 的内容"【证据】

- `check_add_step_in_cot()`：`config.ui.cot == "hidden"` 且不是 message、不是 `CL_RUN_NAMES` 时返回 False；此时 `send/update` 发的是 `stub_step(...)`（只含 type/name/id/parentId/threadId，input/output 置空）
  - `backend/chainlit/step.py:22-43`；调用点 `step.py:355-359`、`:404-410`
- 也就是说 **hidden 模式下 UI 拿到的是骨架**，而 DB 里仍是完整字段（如果 data layer 开启）——"UI 视图"与"持久化事实"有意分叉。

## 3. 数据层：get_thread / update_thread 与写点

### 3.1 抽象契约【证据】

`backend/chainlit/data/base.py`：
- `create_step(step_dict)` `:62-65`
- `update_step(step_dict)` `:67-70`
- `delete_step(step_id)` `:72-74`
- `get_thread(thread_id) -> Optional[ThreadDict]` `:90-92`
- `update_thread(thread_id, name=None, user_id=None, metadata=None, tags=None)` `:94-103`

### 3.2 官方实现（SQLAlchemy/asyncpg）【证据】

- **create_step = UPSERT**（`backend/chainlit/data/chainlit_data_layer.py:321-392`）：
  - 若 `threadId` 的 Thread 不存在 → 先 `update_thread(thread_id)` 建行（`:322-327`）
  - 若 `parentId` 的父 Step 不存在 → **自建一条 `type="run"` 的父占位**，`createdAt` 取子的 createdAt（`:329-344`）
  - `INSERT ... ON CONFLICT (id) DO UPDATE`，字段语义：`parentId=COALESCE(...)`、`input/output=COALESCE(NULLIF(EXCLUDED.x,''), 旧值)`（**空串无法清空**）、`metadata` 非 `{}` 才覆盖、`type` 为 `run` 时不覆盖、`startTime = LEAST(new, old)`、`endTime/isError/showInput=COALESCE`（`:346-371`）
- **update_step = create_step**，并带 `@queue_until_user_message()`（`chainlit_data_layer.py:393-397`）
- **get_thread**（`chainlit_data_layer.py:520-575`）：
  - Thread 行 + `LEFT JOIN User` 取 `userIdentifier`（`:521-531`）
  - steps：`SELECT s.*, f.* FROM "Step" s LEFT JOIN "Feedback" f ... WHERE s."threadId"=$1 **ORDER BY "startTime"**`（`:534-543`）
  - elements 全量（`:545-556`）
  - 返回 `ThreadDict{id, createdAt, name, userId, userIdentifier, metadata, steps[], elements[], tags}`（`:558-575`）
- **update_thread**（`chainlit_data_layer.py:576-661`）：
  - `metadata` 先读后合并（`None` 表示删除该键），再 `INSERT ... ON CONFLICT (id) DO UPDATE`（`:611-659`）
  - **无版本号/无 CAS**：并发更新是最后写者胜
- **update_step/delete_step/create_step 在首交互前被排队**：`queue_until_user_message` 把调用塞进 `session.thread_queues[method_name]`，`session.flush_method_queue()` 顺序回放（`backend/chainlit/data/utils.py:7-23`、`backend/chainlit/session.py:443-450`）

### 3.3 写点清单（谁在什么时候写）【证据】

| 写点 | 代码 | 语义 |
|---|---|---|
| step/message 创建 | `Step.send` → `data_layer.create_step(...)`（`step.py:380-410`）；`MessageBase._create`（`message.py:145-157`） | `asyncio.create_task(...)` **fire-and-forget**，设置 `persisted=True` |
| step/message 更新 | `Step.update` → `update_step`（`step.py:333-359`）；`MessageBase.update`（`message.py:100-124`） | 同上；`update_step` 落地为 upsert |
| 流式 token | `Step.stream_token`（`step.py:413-446`）、`MessageBase.stream_token`（`message.py:177-200`） | **只改内存 + 发 `stream_start`/`stream_token`，不写库** |
| 元素 | `Element.send`（带 `@queue_until_user_message`） | 单独落库 |
| thread 元数据 | 首条用户消息：`emitter.flush_thread_queues(interaction)` → `update_thread(name=首条内容, user_id, tags)`（`emitter.py:237-256`）；断连：`persist_user_session` → `update_thread(metadata=...)`（`socket.py:75-77`、`:267-268`） | 名字/用户/标签/会话元数据 |

## 4. websocket 事件与"流式更新"的真实形态

用户提到的 `message_start / stream_token / message_end` 在 Chainlit **不是这套名字**。实际事件【证据】：

| 方向 | 事件 | 载荷 | 服务端定义 |
|---|---|---|---|
| S→C | `new_message` | `StepDict`（完整） | `emitter.send_step` → `emitter.py:219-221` |
| S→C | `update_message` | `StepDict` | `emitter.update_step` → `emitter.py:223-225` |
| S→C | `delete_message` | `StepDict` | `emitter.py:227-229` |
| S→C | `stream_start` | `StepDict`（含当前 content） | `emitter.py:428-433` |
| S→C | `stream_token` | `{id, token, isSequence, isInput}` | `emitter.py:435-441` |
| S→C | `task_start` / `task_end` | `{}` | `emitter.py:420-426` |
| S→C | `resume_thread` / `resume_thread_error` | `ThreadDict` / string | `emitter.py:193-201` |
| C→S | `connect` / `connection_successful` / `clear_session` / `stop` / `client_message` / `edit_message` / … | — | `socket.py:145/208/248/289/408` |

- **没有 `stream_end`/`message_end`**：流结束就是 `Message/Step.send()` 发出的 `new_message`（或 `update()` 的 `update_message`，此时 `streaming=false`）。客户端也没有对应 handler（`useChatSession.ts:258-336`）。
- 流式时序：**首 token** → `stream_start(step_dict)`（此时 content 已包含首 token）；**后续 token** → `stream_token`；**send()** → `new_message` 终结并落库（`message.py:177-200` + `:159-175`；`step.py:413-446` + `:380-410`）。

客户端处理【证据】（`libs/react-client/src/useChatSession.ts`）：
- `new_message` → `setMessages(old => addMessage(old, message))` `:294-296`
- `update_message` → `updateMessageById` `:306-310`
- `delete_message` → `deleteMessageById` `:312-316`
- `stream_start` → 同样 `addMessage` `:318-320`
- `stream_token` → `updateMessageContentById(...)` `:322-336`

## 5. 客户端"消息树"折叠：唯一入口与它的薄弱点

`libs/react-client/src/utils/message.ts`：

- `nestMessages(list)` = 逐条 `addMessage` 重放（`:5-13`）
- `addMessage(messages, message)`（`:33-43`）四条分支：
  1. **已有同 id** → `updateMessageById`（原位替换，绝不新增）
  2. 有 `parentId` → `addMessageToParent`（递归在有 `steps` 的树里找父，把子 append 到 `parent.steps`）
  3. 有 legacy `indent` → `addIndentMessage`（按"最后一条消息"链推断深度）
  4. 否则 append 到顶层
- **薄弱点 1（重要）**：`addMessageToParent` 找不到父时 **返回原数组，子消息被静默丢弃**（`:85-110`）。所以"子先于父到达"= 丢数据，不是排队等父。
- **薄弱点 2**：树内兄弟顺序 = **追加顺序**，没有任何排序（不按 start/createdAt 重排）。实时路径是到达顺序；重放路径是 DB 的 `ORDER BY "startTime"`。两者在"父占位 time 相同 / 时钟抖动 / 端侧乱序"时可能不一致。
- **薄弱点 3**：`updateMessageContentById` 对未找到的 id 直接无操作（`:181-234`）——若重放把某条流式消息"抹掉"（它本来就没落库），随后同一 id 的 `stream_token` 会**全部落空**。
- 渲染侧：`frontend/src/components/chat/Messages/index.tsx:44-100` 递归 `messages={m.steps}`，`CL_RUN_NAMES = ['on_chat_start','on_message','on_audio_end']` 决定 run 容器的 CoT 展示。

## 6. chat resume：恢复历史，不是断点续传

### 6.1 官方文档怎么说【证据】

[docs.chainlit.io/api-reference/lifecycle-hooks/on-chat-resume](https://docs.chainlit.io/api-reference/lifecycle-hooks/on-chat-resume)：
- 需要 **data persistence + authentication**；
- 该装饰器会自动：**把持久化的 messages 与 elements 发给 UI**、**恢复 user session**（只恢复 JSON 可序列化字段）；
- 你用 LangChain 等有状态 agent 时，需自己重建并放进 user session。

### 6.2 源码链路【证据】

1. 前端把要恢复的 thread id 放进 socket auth：`session.socket.auth['threadId'] = currentThreadId`、`auth: { sessionId, threadId: idToResume }` —— `useChatSession.ts:97`、`:126-130`
2. 服务端 `connect`：`thread_id = auth.get("threadId")`；require_login 时会先用 `data_layer.get_thread(thread_id)` 做**作者校验**，不匹配 `ConnectionRefusedError("authorization failed")` —— `socket.py:145-170`
3. `WebsocketSession.__init__`：有 `thread_id` 时 `thread_id_to_resume = thread_id`，同时 `thread_id = thread_id or uuid4()` —— `session.py:147-149`
4. 客户端连上后 `socket.emit('connection_successful')` —— `useChatSession.ts:142-143`；服务端 `connection_successful`：
   - 若 `thread_id_to_resume` 且配置了 `on_chat_resume`：`thread = await resume_thread(session)`；
   - `emit("first_interaction", {"interaction": "resume", "thread_id": ...})`
   - `await config.code.on_chat_resume(thread)`
   - **把 `thread["steps"]` 里 `"message" in type` 的 step 反序列化回 `chat_context`**（`Message.from_dict`）
   - `await context.emitter.resume_thread(thread)`
   - 失败则 `resume_thread_error("Thread not found.")`
   —— `socket.py:208-241`
5. `resume_thread(session)`：`get_thread(thread_id)` → 作者匹配才把 thread.metadata 里的 `chat_profile/chat_settings` 恢复进 session，返回 thread —— `socket.py:80-105`
6. 前端 `socket.on('resume_thread')`：`for (const step of thread.steps) messages = addMessage(messages, step)` → `setMessages(messages)`；顺带恢复 elements、chat_profile、chat_settings —— `useChatSession.ts:258-289`
7. 路由入口：`frontend/src/pages/Thread.tsx:36-50`（`/share/*` → `ReadOnlyThread`；否则 `AutoResumeThread` + `Chat`）；`AutoResumeThread` 做 `clear(); setIdToResume(id)`，并用 `session.error` / `resumeThreadError` toast —— `frontend/src/components/AutoResumeThread.tsx:21-52`
8. 只读/分享：`ReadOnlyThread` 走 REST `GET /project/thread/{id}` 或 `/project/share/{id}`（`ReadOnlyThread.tsx:40-47`），再用 **同一个** `nestMessages(steps)` 折叠（`:154`）；后端对应 `server.py:995-1015`（`get_thread` + `is_thread_author`）

### 6.3 明确边界【证据 + 推断】

- 【证据】`ThreadDict.steps` 来自 `get_thread`，`ORDER BY "startTime"`；无 seq/无 offset/无 "last token index"。
- 【证据】流式 token 从不写库（§3.3），`send/update` 才写。
- 【推断】因此 refresh 时若某条消息仍在流式中（尚未 `send()`），它在 DB 里**可能根本不存在**；即便存在，内容也只是最后一次 `update()` 的快照，**丢失已流过但未落库的 token**。这不是"断点续传"，而是"回到最后一次持久化点"。
- 【证据】`resume_thread` 是一**整帧**下发整份 thread（steps+elements 全量），resume 路径无分页（分页只在侧边栏 `list_threads`，`data/base.py:84-89`、`chainlit_data_layer.py:456-500`）。

## 7. 断流之后：谁恢复、谁不恢复

### 7.1 同一页面内的 socket.io 重连【证据】

- 客户端 `sessionId` 是 Recoil atom，**默认 `uuidv4()`，无 localStorage/sessionStorage effect**（`libs/react-client/src/state.ts:49-58`；文件里 `localStorageEffect` 只用于 MCP 配置 `:243-265`、`:342`）。
- 重连时同一页面仍用同一 `sessionId`：服务端 `restore_existing_session(sid, session_id, ...)` 命中 → `session.restore(new_socket_id)`（改绑 socket id、`restored=True`）→ 覆盖 `emit/emit_call/environ` → 返回 True，**不新建 session** —— `socket.py:53-72`、`session.py:386-393`
- 好处：旧 session 上的 `current_task`（正在跑的生成）**继续存活**，其 `emit` 已被重绑到新 socket → 后续 `stream_start/stream_token/new_message` **能继续到达**客户端。
- 副作用（【推断】）：`connection_successful` 在每次 connect 都会跑；若该 session 的 `thread_id_to_resume` 非空且有 `on_chat_resume`，客户端会再收到一次 `resume_thread` 并用**DB 快照覆盖**内存消息树 —— 对"正在流式的那条"可能造成内容回退或后续 token 落空。

### 7.2 整页刷新 / 新标签页【证据 + 推断】

- 【证据】`sessionId` 每次页面加载重新生成 → `restore_existing_session` 不命中 → 新 `WebsocketSession`；只能走 `thread_id_to_resume` 的历史重放。
- 【证据】`disconnect` **不取消** `session.current_task`：只做 `on_chat_end`、`persist_user_session`、按 `config.project.session_timeout` 异步清理 session —— `socket.py:255-283`；`WebsocketSession.delete()` 也不 cancel 任务（`session.py:424-441`）。只有 `stop` 事件 `session.current_task.cancel()`（`socket.py:289-300`）。
- 【推断】所以刷新后：旧生成继续跑（无人观看）→ 跑完 `send()` 落库 → 用户**再刷新一次**或从侧边栏进入才能看到完整结果；刷新当次看到的是"最后一次持久化点"。若 `session_timeout` 内旧 session 一直没被清理，还会占内存与上游配额。

### 7.3 需要应用自己处理的部分（Chainlit 不代劳）

1. 断流期间未落库的 token（部分输出）——需要应用自己决定丢弃/重放/落库（Chainlit 默认丢弃）。
2. 生成是否应因断连而取消/继续——Chainlit 默认"继续跑"直到 session_timeout 清理（且不 cancel）。
3. 重放与实时帧同时到达时的拼接顺序（见 §7.1 副作用）。
4. thread 名称/标签/metadata 的最终一致性（首条消息时写 name；断连时写 metadata）。
5. 多端/多标签同 thread：`update_thread` 无 CAS，会互相覆盖。

## 8. 一致性风险清单（按影响面）

| # | 风险 | 证据 | 影响 |
|---|---|---|---|
| R1 | **子步先于父到达被静默丢弃** | `utils/message.ts:85-110` | UI 少一条工具/思考步；重放时同样会丢 |
| R2 | **流式 token 不落库** | `message.py:177-200`、`step.py:413-446` | 刷新后"半截内容"丢失；未 send 的消息整条不见 |
| R3 | **持久化 fire-and-forget** | `step.py:333-359/380-410`、`message.py:100-124/145-157` | 写入失败不抛给调用方（`try` 只包 `create_task`）；同 id 多任务并发 upsert，顺序不定 |
| R4 | **首交互前写入被进程内排队** | `data/utils.py:7-23`、`session.py:443-450` | 进程崩溃/会话超时前未 flush ⇒ 丢步 |
| R5 | **排序只有 startTime，无稳定 tie-breaker** | `chainlit_data_layer.py:542`、`step.py` upsert `LEAST`（`:365`） | 同父兄弟顺序可能与实时不一致 |
| R6 | **父占位 type=run + 用子 createdAt** | `chainlit_data_layer.py:329-344` | 父/子 startTime 相同或父晚于子 ⇒ 重放折叠风险 |
| R7 | **upsert 是合并语义** | `chainlit_data_layer.py:346-371` | `output` 无法清空；同 id 复用时旧内容残留 |
| R8 | **thread.metadata 合并无 CAS** | `chainlit_data_layer.py:611-659` | 多端并发丢更新 |
| R9 | **resume 单帧全量** | `socket.py:237`、`emitter.py:193-201` | 长 thread 首帧大、无分页 |
| R10 | **断连不取消任务** | `socket.py:255-283`、`:289-300` | 无人观看的生成继续消耗资源 |
| R11 | **restore 后再次 resume 覆盖内存树** | `socket.py:208-241` + `useChatSession.ts:258-289` | 正在流式的消息回退/后续 token 落空【推断】 |
| R12 | **hidden CoT 下 UI 收 stub** | `step.py:22-43`、`:355-359` | UI 与 DB 内容有意分叉，排查时以 DB 为准 |

## 9. 对本项目的启示

1. **可以照搬的**：
   - **"一条逻辑项一个稳定 id" + 客户端单一折叠函数**（`addMessage`）。我们此前的"历史重放与实时流拼接"问题，本质就是缺"所有入口都走同一 upsert"的纪律；Chainlit 把 `new_message/stream_start/resume 重放` 全收敛到 `addMessage` + `updateMessageById`，是它不会出现同 id 双卡的根本原因。
   - **扁平 + 父链**：服务端只存扁平 step（带 `parentId`），客户端折叠成树；比"服务端直接存嵌套树"更利于增量更新（子步更新不需要重写父）。
   - **"历史重建走 REST/socket 同一 fold 函数"**（`ReadOnlyThread` 与 `resume_thread` 共用 `nestMessages`），避免我们此前"只读页与主聊天页两套渲染"的分叉。
2. **不能照搬的**：
   - **fire-and-forget 落库**：与我们"写门 + 租约 + 终态 CAS"冲突；我们需要 await + 可判定失败。
   - **无 CAS 的 thread 元数据合并**、**单帧全量 resume**（我们有 run 快照与分页/窗口能力）。
   - **首交互前进程内排队**（`queue_until_user_message`）：我们 park 场景跨进程，必须落库可恢复；只能借鉴"排队顺序回放"的思路，不能借鉴"放内存"。
3. **必须分清的三种"恢复"**（这也是本报告最想纠正的误读）：
   - **历史重放**（Chainlit `on_chat_resume` / 我们的 `loadHistory`）：从持久层重建消息树。
   - **传输层重连**（socket.io `restore_existing_session`）：同一会话对象换 socket，正在跑的流继续到达。
   - **生成级续跑**（我们的 run 快照 + `ResumeService` + 工具批结算）：断点之后重新驱动模型/工具。
   - Chainlit **只有前两者**，**没有第三者**。若把它当"断点续传"参照，会得出"刷新即可继续生成"的错误结论。
4. **我们已有的优势**：服务端权威快照（`AiContext`/`RunSnapshot`）、帧归档与 seq、终态 CAS、fence/租约 —— 正好补上 Chainlit 的 R2/R3/R4/R10。需要借鉴的是它的 **UI 侧幂等折叠纪律**；需要自省的是我们的 **"子先于父"与"无稳定序号"** 风险，Chainlit 在这两点上同样没有解决（R1/R5），别误以为它"天然避免"。

## 10. 证据 / 推断 分离

| 主张 | 类型 | 依据 |
|---|---|---|
| Message 不能嵌套、Step 可以带 parentId | 证据 | 文档 concepts/message、concepts/step；`step.py:45-70`、`types/step.ts:16-40` |
| 客户端按 parentId 折树、id 幂等 | 证据 | `utils/message.ts:5-13/33-43/85-110` |
| 子先于父会丢 | 证据 | `utils/message.ts:85-110`（找不到父原样返回） |
| 流式 token 不落库 | 证据 | `message.py:177-200`、`step.py:413-446`（无 data_layer 调用） |
| resume = 历史 + user session | 证据 | on-chat-resume 文档；`socket.py:208-241`、`:80-105` |
| 刷新走 DataLayer 重建树 | 证据 | `useChatSession.ts:258-289`、`ReadOnlyThread.tsx:154` |
| 断连不取消生成、按 session_timeout 清理 | 证据 | `socket.py:255-283`；`stop` 才 cancel `:289-300` |
| 同页重连会继续收帧 | 推断（基于代码路径） | `socket.py:53-72` 重绑 emit + `current_task` 存活；未实机验证 |
| restore 后再 resume 覆盖内存树导致回退 | 推断 | `socket.py:208-241` 每次 connect 都跑 + `setMessages` 覆盖；未实机验证 |
| 父占位导致父/子 startTime 相同 | 推断 | `chainlit_data_layer.py:329-344` + `LEAST` `:365` |
| literalai 的 StepType 全集 | 未取证 | 仅见 `step.py:10` import，未拉 literalai 源 |

## 11. 参考

**文档**
- [Chat resume（on_chat_resume）](https://docs.chainlit.io/api-reference/lifecycle-hooks/on-chat-resume)
- [Data persistence overview](https://docs.chainlit.io/data-persistence/overview)
- [Concepts: Step](https://docs.chainlit.io/concepts/step)
- [Concepts: Message](https://docs.chainlit.io/concepts/message)

**源码（tag 2.12.0 / commit 0565fd0e）**
- `backend/chainlit/step.py`：`https://github.com/Chainlit/chainlit/blob/2.12.0/backend/chainlit/step.py`（:22-30 CoT、:33-43 stub、:45-70 StepDict、:96-170 装饰器、:173-240 Step/__init__、:304-330 to_dict、:333-359 update、:380-410 send、:413-446 stream_token、:459-499 上下文管理器）
- `backend/chainlit/message.py`：`.../message.py`（:100-124 update、:145-157 _create、:159-175 send、:177-200 stream_token）
- `backend/chainlit/emitter.py`：`.../emitter.py`（:193-201 resume_thread、:219-229 new/update/delete_message、:237-256 flush_thread_queues、:420-441 task/stream 事件）
- `backend/chainlit/socket.py`：`.../socket.py`（:53-72 restore_existing_session、:80-105 resume_thread、:145-204 connect、:208-241 connection_successful、:255-283 disconnect、:289-300 stop、:302-321 process_message）
- `backend/chainlit/session.py`：`.../session.py`（:121-155 BaseSession/thread_id_to_resume、:386-393 restore、:424-450 delete/flush_method_queue）
- `backend/chainlit/data/base.py`：`.../data/base.py`（:62-103 契约）
- `backend/chainlit/data/chainlit_data_layer.py`：`.../data/chainlit_data_layer.py`（:321-397 create_step/update_step、:520-575 get_thread、:576-661 update_thread）
- `backend/chainlit/data/utils.py`：`.../data/utils.py`（:7-23 queue_until_user_message）
- `backend/chainlit/server.py`：`.../server.py`（:967-1015 threads/list/get、:1178-1200 update thread）
- `libs/react-client/src/useChatSession.ts`：`.../libs/react-client/src/useChatSession.ts`（:97/126-130 auth、:142-145 connect、:258-336 resume/new/update/stream）
- `libs/react-client/src/utils/message.ts`：`.../libs/react-client/src/utils/message.ts`（:5-13 nestMessages、:33-43 addMessage、:45-110 indent/parent 折叠、:133-234 update/delete/token）
- `libs/react-client/src/types/step.ts`：`.../types/step.ts`（:3-40 StepType/IStep）
- `libs/react-client/src/state.ts`：`.../state.ts`（:49-58 sessionId、:68-72 messagesState）
- `frontend/src/pages/Thread.tsx`（:18-60）、`frontend/src/components/AutoResumeThread.tsx`（:21-52）、`frontend/src/components/ReadOnlyThread.tsx`（:40-63、:154）、`frontend/src/components/chat/Messages/index.tsx`（:44-100）

**版本元数据**
- Release：`https://github.com/Chainlit/chainlit/releases/tag/2.12.0`
- Tag → commit：`https://api.github.com/repos/Chainlit/chainlit/git/ref/tags/2.12.0`

---

### 附：本次未做/未验证

- 未启动 Chainlit 实例、未做断网/刷新实机实验；§7 的"重连继续收帧""restore 后 resume 覆盖"为**代码路径推断**，已在 §10 标注。
- 未拉取 `literalai` 仓库验证服务端 `StepType` 全集（客户端 union 已足够描述 UI 契约）。
- 文档站部分深层链接（如 custom-data-layer 页）返回 404，故数据层细节全部以源码为准。

**建议落盘路径**：`<RUNTIME_LOG_DIR>/chainlit.md`（正文即上文，从一级标题开始）。