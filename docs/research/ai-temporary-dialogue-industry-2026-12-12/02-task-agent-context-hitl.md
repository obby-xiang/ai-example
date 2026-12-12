# 任务型 Agent 的上下文与 HITL 状态：业界机制调研（2026-12-12）

> 场景锚点：C 端导出向导（固定选择卡 / 筛选卡 / 确认，多页面多步骤，可停止、刷新、拒绝）。业务任务状态独立、临时会话只存引用。
> 本文只读上游官方源码与官方文档，不分析本项目代码；不含任何实测运行。
> 标注约定：**【事实】** = 源码或官方文档原文；**【推断】** = 由事实组合出的判断；**【NOT_RUN】** = 本次未验证。

---

## 0. 结论摘要

1. **没有跨框架的"task snapshot 注入"协议标准**。行业里存在两类稳定做法：① 框架持有可序列化的"本次运行快照"（对象里同时装模型消息、工具调用、审批状态、上下文），恢复时整体还原（OpenAI Agents SDK 的 `RunState`、LangGraph 的 checkpoint）；② pending 状态从**持久消息日志**推导（Letta 的审批请求就是一条消息；AG-UI 把打断信息放进 run 的终态 outcome）。【事实 + 推断】

2. **结构化业务现场与历史消息在已取证的框架里都是两个不同的东西**，差别只在"谁来搬运"：AG-UI 用协议的 `state`（业务 JSON）与 `messages`（模型输入）两条独立通道；OpenAI 把 app 自定义 context 与"喂给模型 items"分开存；Letta 用 `in_context_message_ids` 定义"哪些消息在上下文内"。**模型提示词里出现的业务字段，永远是应用自己挑出来注入的那一份投影**，不是框架自动合并的全量快照。【事实】

3. **pending/HITL 允许压缩的前提是"待决项不在被压缩的窗口内"**。最干净的是 AG-UI：打断会**关闭本次 run**，恢复是**一次新 run**，待决项根本不进入历史消息，因此两次 run 之间可以任意压缩历史。Letta 需要分两条路径看：**local backend 对 pending tool call 有显式压缩保护**（`compaction.ts:586-591` 的 `hasPendingLocalToolCall`、`:627-630` 滑动窗口把 `maximumCutoffIndex` 退到倒数第二条、`:685-690` 全量压缩保留最后一条 pending 消息；测试 `local-preflight-compaction.test.ts:226-253` 断言工具结果返回前不发压缩）；**server 侧 `approval_request_message` 路径本次未找到专门的压缩护栏**，待决审批在消息尾部，压缩策略若截断尾部仍有丢失风险。【事实（local/测试）+ 推断/NOT_FOUND（server）】

4. **"恢复展示"与"恢复执行"必须分开，而且多数框架是显式分开的**：AG-UI 规定被打断的 run 是 closed run，继续=新 run；CopilotKit 文档明确"回放记录的历史**不会**恢复框架执行，恢复执行仍由你的 checkpointer 负责"；OpenAI 恢复时**不重跑工具**，只对账 pending 批次。【事实】

5. **重放避免副作用的手段可归纳为四种**：① 回放只做 UI、不执行（CopilotKit 的 `restore` 模式只处理最近一轮、用占位结果挡住重复执行）；② 恢复是一次新 run 且只携带"答复"，副作用由新 run 的显式工具调用产生（AG-UI）；③ 恢复不重跑已执行的工具，只核对 pending（OpenAI）；④ 让节点重入变成幂等（LangGraph 的 `interrupt()` 明确"从节点开头重新执行"）。【事实】

6. **对本场景的直接含义**【推断】：任务状态（taskId/step/已选配置/筛选）应作为**独立权威对象**，以"紧凑投影"单独注入模型，而不是混进聊天历史；待决卡（选择卡/筛选卡/确认）必须是**历史之外的一等对象**，历史只压缩"已闭合轮次"；刷新=回放展示（零副作用），用户点确认=新 run 恢复执行；陈旧审批必须被拒绝并重新询问，不能静默执行。

---

## 1. 取证锚点

| 系统 | 仓库 | 本次 commit | 日期 | 主要证据文件 |
| --- | --- | --- | --- | --- |
| LangGraph | `langchain-ai/langgraph` | `288f4046d72b2af31b1c5a9b3b8f5ce6a97ed0db`（release 1.3.3） | 2026-12-12 | `libs/langgraph/langgraph/types.py`、`.../pregel/_loop.py`、`.../pregel/main.py` |
| AG-UI | `ag-ui-protocol/ag-ui` | `e30732f33c55a4044d93a718792147170e4e37df` | 2026-12-12 | `sdks/typescript/packages/client/src/apply/default.ts`；协议文档 `spec/1.0/events/state`、`spec/1.0/basic/patterns/interrupt-resume` |
| CopilotKit | `CopilotKit/CopilotKit` | `33f7611f6fea586f0bd33783c4f4834a27f16222` | 2026-12-11 | `packages/core/src/core/run-handler.ts`；文档 `intelligence/threads-explained` |
| OpenAI Agents SDK | `openai/openai-agents-python` | `f6a4ffba148ffb5383be51f3e37232db67352e0c` | 2026-12-12（HEAD 提交正是 approvals 恢复相关修复） | `src/agents/run_state.py`、`run_internal/approvals.py`、`tool.py`、`items.py`、`memory/session.py`、`memory/openai_responses_compaction_session.py`、`run.py` |
| Letta（新代码仓） | `letta-ai/letta-code` | `1106798f7eeb3a6672d96341921c0bad6cfb10ef` | 2026-12-12 | `src/agent/check-approval.ts`、`src/agent/approval-recovery.ts`、`src/agent/approval-execution.ts`、`src/backend/local/compaction.ts`、`src/backend/local-preflight-compaction.test.ts` |

> 说明：`letta-ai/letta` 主仓在本次抓取时已变为"指针 README"，正文明确"当前源码在 `letta-ai/letta-code`"，故以 `letta-code` 为证据源。【事实：`letta` README 第 5 行】

官方 URL：
- LangGraph：https://github.com/langchain-ai/langgraph/tree/288f4046d72b2af31b1c5a9b3b8f5ce6a97ed0db
- AG-UI：https://github.com/ag-ui-protocol/ag-ui/tree/e30732f33c55a4044d93a718792147170e4e37df ；https://docs.ag-ui.com/spec/1.0/events/state ；https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume
- CopilotKit：https://github.com/CopilotKit/CopilotKit/tree/33f7611f6fea586f0bd33783c4f4834a27f16222 ；https://docs.copilotkit.ai/intelligence/threads-explained
- OpenAI Agents SDK：https://github.com/openai/openai-agents-python/tree/f6a4ffba148ffb5383be51f3e37232db67352e0c
- Letta：https://github.com/letta-ai/letta-code/tree/1106798f7eeb3a6672d96341921c0bad6cfb10ef

---

## 2. 各系统机制

### 2.1 LangGraph：checkpoint + interrupt，重入语义是"节点从头重跑"

**模型上下文怎么组装**：LangGraph 只提供图状态（channels）与 checkpoint，不替应用拼提示词；模型调用发生在节点代码里，节点决定把 `state` 的哪些切片写进 messages。【推断：由 `StateSnapshot.values` 与节点执行模型得出，`types.py:784-800`】

**HITL 状态载体**：
- `interrupt(value)` 在节点内第一次调用时抛 `GraphInterrupt` 暂停图，把 `value` 交给客户端；**必须启用 checkpointer** 才能用。【事实：`types.py:976-998`】
- `Interrupt` 对象含 `value`、`id`、`response_schema`，`id` 可直接用于恢复。【事实：`types.py:663-700`】
- 恢复用 `Command(resume=...)`；同节点多个 `interrupt` 按**节点内顺序**匹配，作用域是该 task；多个 pending 时可用 `dict[interrupt_id, value]` 精确答复。【事实：`types.py:906-930`、`993-995`；`_loop.py:1079-1109`】
- 最新状态的 `StateSnapshot.interrupts` 只含**仍在等待答复**的打断；读历史 checkpoint 时则含该步每个 task 最近一次打断（包括之后已被答复的）。【事实：`types.py:784-810`】

**恢复展示 vs 恢复执行**：`interrupt()` 文档原文：恢复后"**the graph resumes from the start of the node, re-executing all logic**"。即执行是重入式的，展示应当由客户端根据 `__interrupt__` 与历史自行渲染。【事实：`types.py:989-991`、`1048`】

**重放与副作用**：
- resume 值以 pending write 形式写入 `RESUME` 通道；时间旅行（指定旧 checkpoint）时会**丢弃缓存的 RESUME 写**，让 `interrupt()` 重新触发而不是返回旧值；已完成 task 只在时间旅行或 checkpoint 被越过时重跑。【事实：`_loop.py:998-1028`】
- 没有 checkpointer 时 `Command(resume=...)` 直接抛错。【事实：`_loop.py:1064-1069`】
- 结论：节点内 interrupt **之前**的副作用会在恢复时重跑；正确做法是把副作用放在 interrupt 之后，或做成幂等/带 fence。【推断】

### 2.2 AG-UI：`state` 与 `messages` 是两条通道；打断会关闭 run

**模型上下文怎么组装**：协议层把"业务状态"和"对话消息"彻底分开：
- `STATE_SNAPSHOT` **整体替换** `state`（客户端实现为 `state = structuredClone(snapshot)`）；`STATE_DELTA` 是 RFC 6902 JSON Patch。【事实：`apply/default.ts:1392-1413`、`1421+`；`https://docs.ag-ui.com/spec/1.0/events/state` §`STATE_SNAPSHOT`/§`STATE_DELTA`】
- `MESSAGES_SNAPSHOT` 是"生产者拥有的全部消息"的**重述**：同 id 原地替换、新 id 追加、缺席即删除，但保留客户端私有消息（activity/reasoning 例外）。【事实：`https://docs.ag-ui.com/spec/1.0/events/state` §`MESSAGES_SNAPSHOT`】
- 因此 `state` 是给 UI/应用的业务 JSON，`messages` 才是对话；把 state 的哪一部分送进模型，由应用决定。【推断】

**HITL 状态载体**：协议**没有 run 内的双向通道**。需要外部输入的 run 以 `RUN_FINISHED` 的 `outcome: "interrupt"` 结束，携带一个或多个 `Interrupt`（`id` 在 run 内唯一、`reason` 开放字符串、`toolCallId` 指向审批对应的工具调用、`responseSchema` 供客户端建表单）；被打断的 run 是**已关闭的 run**，继续=**新的 run**，答案放在新 run 输入的 `resume` 列表，每条 `ResumeEntry.interruptId` 对应一个打断。【事实：`https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume` §Interrupting/§Resuming】

客户端从 `RUN_FINISHED` 的 interrupt outcome 收集 `agent.pendingInterrupts`，非 interrupt 结局则清空。【事实：`apply/default.ts:1858-1870`】

**恢复展示 vs 恢复执行**：展示=回放事件（可压缩）；执行=新 run 携带 resume。二者在协议层就是两件事。【事实 + 推断】

### 2.3 CopilotKit：thread 归框架，回放归 UI，两者不互相恢复

**模型上下文怎么组装**：CopilotKit 不拥有模型上下文；它把 AG-UI 事件流交给 `agent.messages`/`state`，由 runtime/框架侧决定模型输入。框架自己的会话与 checkpointer 仍由框架管理。【事实：`https://docs.copilotkit.ai/intelligence/threads-explained` §How threads work with framework storage；`run-handler.ts:650-680`】

**HITL / 恢复**：
- 文档原文："**Replaying recorded AG-UI history does not resume framework execution from a checkpoint. Your framework still handles that recovery.**"【事实：`https://docs.copilotkit.ai/intelligence/threads-explained` §How threads work with framework storage】
- 前端按 threadId 区分两种连接：**换 thread**（fresh restore）→ 清空 messages/state、清 replay/reconnect 游标、清 pendingInterrupts，并请求全量回放；**同 thread churn**（依赖抖动/瞬断）→ 保留本地 messages/state，用 `lastSeenEventId` 续传。【事实：`run-handler.ts:313-329`、`650-680`】
- "连接在历史恢复完成时结束，而不是等人答复"；同一交互被另一端答复时不会阻塞重连。【事实：`run-handler.ts:722-724`】

**重放避免副作用**：
- 恢复路径使用 `toolExecutionMode: "restore"`；该模式**只处理最近一个用户轮次内的 assistant 消息**，更早的未答复调用被视为"历史，而不是继续执行的许可"。【事实：`run-handler.ts:740`、`1130-1150`】
- 恢复时用占位结果与"一个恢复通道独占 pending 序列"的护栏，避免并发重放触发多次执行；已保存的远端答复才释放屏障。【事实：`run-handler.ts:1152-1165`、`1248-1262`】

### 2.4 OpenAI Agents SDK：`RunState` 是可序列化的"运行快照"，恢复不重跑工具

**HITL 状态载体**：
- 工具级 `needs_approval: bool | Callable[...]`；为真时运行中断，工具调用进入"待审批"，需 `RunState.approve()` / `RunState.reject()` 才能继续。【事实：`tool.py:516-528`；`run_state.py:1550`、`1567`】
- 待审批项是 `ToolApprovalItem`（一种 `RunItem`），中断列表以 `interruptions` 暴露。【事实：`items.py:557-575`；`run_internal/approvals.py:46-56`】

**模型上下文怎么组装**：
- `RunState` 自述是"**Serializable snapshot of an agent run, including context, usage, and interruptions**"，是 HITL 的持久暂停/恢复边界；保存模型响应、生成项、审批状态、可选的服务端会话 id。【事实：`run_state.py:881-887`】
- 内部明确区分 `_generated_items`（"Items used to build model input when resuming; may be filtered by handoffs"）与 `_session_items`（"Full, unfiltered run items for session history"）。即**模型输入 ≠ 会话历史**，是两个列表。【事实：`run_state.py:932-936`】
- 审批占位项在构造模型输入时被**跳过**（`append_input_items_excluding_approvals`）。【事实：`approvals.py:59-69`】
- app 自定义 context（`RunContextWrapper`）随快照序列化，但它是给 hook/工具的，不是自动进提示词；文档还提示自定义 context 可能需要 serializer/deserializer。【事实：`run_state.py:906-911`、`929-930`】

**恢复不重跑**：文档原文："Runner reconciles the exact pending batch before the next model call **without rerunning the tool**."；并警告"blocked approval"的 executed 标记**不能证明**工具体执行成功或没有副作用，重试前必须检查外部结果。【事实：`run_state.py:899-904`；`1200-1215`】

**压缩（compaction）**：
- `OpenAIResponsesCompactionSession` 是 **Session 装饰器**：每轮后按决策触发 `responses.compact`，在存储历史里替换**有界的"模型可见后缀"**，同时为 SQLite/SQLAlchemy 保留更早历史；部分后缀必须从 user message 开始；其他存储要求全覆盖。【事实：`openai_responses_compaction_session.py:92-111`】
- 压缩候选**排除 user message 与既有 compaction item**；默认在候选 ≥10 时触发。【事实：同文件 `32`、`53-60`；`__init__` 参数注释】
- 压缩有 `_mutation_lock` + generation 校验：恢复出的 RunState 或并发 run 改了 session 时**跳过压缩**而不是覆盖。【事实：同文件 `230-255`】

### 2.5 Letta：待决审批就是消息，恢复=从后端读回"审批 + 历史"

**HITL 状态载体**：
- 恢复数据 `ResumeData = { pendingApproval(s), messageHistory, conversation }`，由 `getResumeDataFromBackend` 从后端读取；待决审批从**消息尾部 + `in_context_message_ids`** 推导。【事实：`check-approval.ts:33-38`、`462-525`】
- 审批请求/答复是消息类型：回填时明确包含 `approval_request_message` 与 `approval_response_message`。【事实：`check-approval.ts:22-31`】
- 即：**pending 状态不是独立表，而是消息日志的一部分**；`in_context_message_ids` 定义"哪些消息还在上下文内"。【事实 + 推断】

**压缩与 pending（关键）**：
- **local backend 有显式保护**：`hasPendingLocalToolCall` 判断"最后一条消息是带 toolCall 的 assistant"（`compaction.ts:586-591`）；滑动窗口压缩把 `maximumCutoffIndex` 退到 `messages.length - 2`，即待决工具调用本身不会被摘要掉（`:627-630`）；全量压缩把最后一条 pending 消息放进 `messagesToKeep`（`:685-690`）。
- 行为由测试锁定：`local-preflight-compaction.test.ts:226-253` 的 "waits for the tool results before compacting" 断言结果返回前 `compactionRequests` 长度为 0、存储形态为 `["user","assistant:call-1"]`；返回结果后才发生一次压缩，且压缩转录里同时包含用户问句与工具输出。【事实】
- **server 侧 `approval_request_message` 路径**：本次在 `letta-code` 中只找到"从消息尾部 + `in_context_message_ids` 推导待决审批"的读取逻辑（`check-approval.ts:502-525`），**未找到**针对该路径的专门压缩护栏；因此不能把 local 的保护外推到 server 审批消息。【事实 + NOT_FOUND】
- 结论：Letta 不是"完全没有护栏"，而是**按后端分层**——本地工具调用有强保护，server 审批消息路径的压缩安全性本次未能证实。【推断】

**恢复与副作用**：
- 恢复前处理"会话忙"：轮询阻塞中的 run（5 分钟上限、5s 间隔），再重发；`resumeConversationBusyRequest` 专用于续跑。【事实：`approval-recovery.ts:25-26`、`121`、`221`】
- 陈旧/失效审批不是静默执行：存在 `rebuildInputWithFreshDenials` 与 `STALE_APPROVAL_RECOVERY_DENIAL_REASON`，把过期审批重建成"新的拒绝"再继续。【事实：`approval-recovery.ts:15-21`、`332+`】

---

## 3. 对照表

| 维度 | LangGraph | AG-UI | CopilotKit | OpenAI Agents SDK | Letta |
| --- | --- | --- | --- | --- | --- |
| 业务现场载体 | 图 state channels + checkpoint | 协议 `state`（JSON，可 snapshot/patch） | 透传 `agent.state` | `RunState._context`（app 自定义） | agent state + memory（本次未取证）【NOT_RUN】 |
| 历史消息载体 | checkpoint 中的 messages channel | 协议 `messages`（`MESSAGES_SNAPSHOT` 重述） | `agent.messages` + 服务端事件历史 | `_session_items` / Session | 消息日志 + `in_context_message_ids` |
| 模型输入来源 | 节点代码自取 state 拼 prompt | 应用决定（state 不自动进模型） | 框架/runtime 决定 | `_generated_items`（审批占位被排除） | 上下文内消息 + 摘要 |
| pending 载体 | checkpoint 的 interrupt + pending writes | run 终态 `outcome=interrupt` 的 `Interrupt[]` | `pendingInterrupts`（客户端）+ 框架 checkpointer | `RunState._current_step.interruptions` | 消息日志中的 `approval_request_message` |
| 恢复展示 | 客户端渲染历史/checkpoint | 回放事件（可压缩） | 回放事件；fresh=全量、churn=`lastSeenEventId` | 读 `RunState`/Session 渲染 | 读回 messageHistory 渲染 |
| 恢复执行 | `Command(resume=...)`，**节点从头重跑** | **新 run** + `resume` 列表 | 不恢复执行（交框架） | 续跑同一 run，**不重跑工具** | 发送审批答复续跑 |
| 副作用防护 | 重入语义要求幂等 | 恢复=新 run，副作用由新 run 产生 | `restore` 模式只处理最近一轮 + 占位护栏 | 对账 pending、blocked 标记警示 | 陈旧审批重建成拒绝 |
| 压缩与 pending 关系 | 不自动压缩；checkpoint 不可跨 pending 剪枝【推断】 | 天然安全：pending 不在历史里 | 回放可压缩，pending 独立 | 压缩存储历史；审批占位不在模型输入 | local backend：pending tool call 有显式压缩保护（`compaction.ts:586-591,627-630,685-690`；测试 `:226-253`）；server `approval_request_message` 路径未找到专门护栏【事实 + NOT_FOUND】 |

---

## 4. 四个核心问题的直接回答

### 4.1 模型上下文怎样组合"结构化业务现场"与"历史消息"

【事实】三套可复用的组合方式：

1. **双通道 + 应用投影**（AG-UI）：`state` 与 `messages` 分属两条事件通道；`STATE_SNAPSHOT` 整体替换业务 JSON，`MESSAGES_SNAPSHOT` 单独重述消息。模型只看 messages，业务字段要由应用显式写进提示词或工具结果。【`https://docs.ag-ui.com/spec/1.0/events/state` §`STATE_SNAPSHOT`/§`STATE_DELTA`/§`MESSAGES_SNAPSHOT`；`apply/default.ts:1392-1462`】
2. **运行快照对象**（OpenAI）：`RunState` 把 "模型可见 items" 与 "完整会话 items" 拆成两个列表，另带 context/usage/审批；恢复时用前者构造模型输入，用后者落 Session。【`run_state.py:881-936`】
3. **日志推导 + 上下文窗口**（Letta）：用 `in_context_message_ids` 的最后一个 id 判断"上下文到哪为止"，待决审批从该窗口尾部推导。【`check-approval.ts:474-525`】

【推断】共同点：**业务现场先归一化成一个稳定 schema 的对象，再按"当前步骤需要什么"裁剪成一小段结构化文本/工具结果注入**。没有任何一个系统把整个业务对象无条件塞进每轮 prompt。

### 4.2 pending/HITL 何时允许压缩

- **最安全的时机：pending 已被移出历史之后**。AG-UI 的打断会关闭 run，恢复是携带 `resume` 的新 run，因此两次 run 之间压缩历史不会碰到待决项。【`https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume` §Interrupting/§Resuming】
- **压缩"已闭合轮次"、保留待决项原样**：OpenAI 的 compaction 只替换模型可见后缀，且审批占位项从不进入模型输入，pending 存在 `RunState._current_step` 而非 items 里。【`compact:92-111`；`approvals.py:59-69`；`run_state.py:976-980`】
- **禁止压缩跨越待决工具调用**：AG-UI 事件压缩（`compactEvents`）不跨 `MESSAGES_SNAPSHOT` 合并；同理，含未答复工具调用的窗口不应被摘要折叠。【推断；AG-UI 压缩结论见 `docs/research/ai-recovery-industry-2026-12-11/02-copilotkit-ag-ui.md`】
- **Letta 按后端分层**：local backend 的压缩对 pending tool call 有显式保护——`hasPendingLocalToolCall` 识别最后一条带 toolCall 的 assistant（`compaction.ts:586-591`），滑动窗口把 `maximumCutoffIndex` 退到 `messages.length - 2`（`:627-630`），全量压缩把最后一条 pending 消息留在 `messagesToKeep`（`:685-690`）；测试 `local-preflight-compaction.test.ts:226-253` 断言工具结果返回前不发起压缩。**server 侧 `approval_request_message` 路径**仅见"从消息尾部推导待决审批"（`check-approval.ts:502-525`），本次未找到该路径的专门压缩护栏，若压缩截断尾部仍有丢失风险。【事实（local/测试）+ NOT_FOUND（server）】
- **LangGraph**：interrupt 依赖 checkpoint 持久化；把 pending 所在的 checkpoint 剪掉等于丢失 HITL 现场，恢复会失败或重入旧节点。【推断：`types.py:997-998`；`_loop.py:1064-1069`】

### 4.3 恢复展示与恢复执行如何分开

| 系统 | 展示恢复 | 执行恢复 | 证据 |
| --- | --- | --- | --- |
| AG-UI | 回放事件 / `MESSAGES_SNAPSHOT` | 新 run + `resume` | `https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume` §Interrupting/§Resuming |
| CopilotKit | 回放 AG-UI 历史、`restore` 模式 | 交框架 checkpointer | `https://docs.copilotkit.ai/intelligence/threads-explained` §How threads work with framework storage；`run-handler:722-724,1130-1150` |
| OpenAI | 读 `RunState`/Session | 续跑同一 run，审批后继续 | `run_state.py:881-904` |
| LangGraph | 读 `StateSnapshot`（values/next/tasks/interrupts） | `Command(resume=...)`，节点重跑 | `types.py:784-810,976-998` |
| Letta | 读回 `messageHistory` | 发送审批答复续跑 | `check-approval.ts:462-525` |

【推断】可执行的分离原则：**展示路径只读不写、只渲染不触发工具；执行路径必须由一次显式"恢复/确认"动作开启，并携带能证明"答复的是哪一个待决项"的 id**（AG-UI 的 `interruptId`、OpenAI 的 approval item、LangGraph 的 interrupt id）。

### 4.4 重放如何避免业务副作用

【事实】四种已在源码/文档中出现的机制：

1. **被动重放**：CopilotKit 的 `restore` 模式只处理最近一个用户轮次的 assistant 消息，更早的未答复调用按"历史"处理；用占位结果 + 单通道屏障防止重复执行。【`run-handler.ts:1130-1165`】
2. **恢复即新 run**：AG-UI 的 `resume` 只携带答复，真正的副作用由新 run 的显式工具调用产生。【`https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume` §Resuming】
3. **恢复不重跑**：OpenAI 只对账 pending 批次、不重跑工具；并对"已执行但无提交输出"的 blocked approval 给出"外部是否已生效未知"的警告。【`run_state.py:899-904,1200-1215`】
4. **陈旧审批重建为拒绝**：Letta 把失效审批改写成 fresh denial 再继续，避免用旧授权执行新现场。【`approval-recovery.ts:15-21,332+`】

【推断】必须接受的一个反例：**LangGraph 的 `interrupt()` 恢复会从节点开头重跑**，因此"把副作用放在 interrupt 之前的节点里"一定会重复执行。框架没有替你兜底，只能靠位置（副作用后置）或幂等键。

### 4.5 是否存在通用的"task snapshot 注入"模式

【推断，基于以上五家的结构对比】
- **不存在协议级标准**（没有跨框架的 "inject task snapshot into prompt" 规范）。
- 存在**两种通用架构范式**：
  - **Snapshot 范式**：框架序列化"运行现场"（消息、工具、审批、context），恢复时整体还原；模型输入由框架从快照里派生（OpenAI `RunState`、LangGraph checkpoint）。
  - **Log 范式**：待决项本身就是日志/消息的一部分，状态从日志推导；上下文窗口由显式 id 集合定义（Letta、AG-UI 的事件历史）。
- 无论哪种，**"业务对象 → 提示词投影"这一步始终是应用自定义的**：AG-UI 的 `state` 不会自动变成模型输入；OpenAI 的 context 不自动进提示词；LangGraph 的 state 要节点自己拼。唯一接近"框架自动注入结构化状态"的是 Letta 的 memory/system 注入，但本次未取证其实现细节。【NOT_RUN】

---

## 5. 对本场景（C 端导出向导）的建议（全部为推断）

1. **三份事实分离**：业务任务状态（taskId/step/已选配置/筛选/确认结果）作为权威对象；对话消息作为历史；待决卡作为独立集合（含 `cardId`、`step`、`schemaVersion`、`createdAt`）。三者各有稳定 id 与版本，互不复制。
2. **注入而非合并**：每轮模型输入 = 系统规则 + "当前现场投影"（一段结构化 JSON，字段固定、只含当前步骤需要的：页面、taskId、step、已选 defCodes、筛选条件、待决卡 id 与类型）+ 最近 N 轮对话 + 工具结果。不要把所有历史配置反复塞进对话。
3. **压缩边界**：只压缩"已完成且无待决卡"的轮次；有待决卡时保留其前后各一轮原文；待决卡本身永不进入摘要。压缩前后都必须保留"现场投影"里的 taskId/step。
4. **展示/执行分离**：刷新走"回放/快照渲染"，禁止触发任何工具；用户点确认/提交才开启新 run，并携带 `{cardId, decision, expectedVersion}`；版本不匹配返回"现场已变化，请重看"，不静默执行。
5. **拒绝与陈旧**：拒绝=一次明确答复（携带 cardId），不是"删掉卡片"；陈旧审批一律拒绝并重新询问（对齐 Letta 的 fresh denial 与 OpenAI 的 blocked 提示）。
6. **幂等**：任何"确认→创建任务/导出"必须有幂等键（taskId+cardId+version），因为恢复可能重入同一段逻辑（LangGraph 的教训）。

---

## 6. 事实 / 推断 / NOT_RUN 分栏

| # | 陈述 | 类型 | 来源 |
| --- | --- | --- | --- |
| 1 | LangGraph `interrupt()` 必须配 checkpointer，恢复用 `Command(resume=...)` | 事实 | `types.py:976-998`；`_loop.py:1064-1069` |
| 2 | LangGraph 恢复**从节点开头重跑全部逻辑** | 事实 | `types.py:989-991` |
| 3 | 多 pending 时按节点内顺序匹配，或用 interrupt id map | 事实 | `types.py:993-995`；`_loop.py:1079-1109` |
| 4 | 时间旅行会丢弃缓存 RESUME 写，让 interrupt 重新触发 | 事实 | `_loop.py:998-1028` |
| 5 | `StateSnapshot` 含 values/next/tasks/interrupts；最新状态只列未答复打断 | 事实 | `types.py:784-810` |
| 6 | AG-UI `STATE_SNAPSHOT` 整体替换 state，`STATE_DELTA` 是 JSON Patch | 事实 | `apply/default.ts:1392-1413,1421+`；`https://docs.ag-ui.com/spec/1.0/events/state` §`STATE_SNAPSHOT`/§`STATE_DELTA` |
| 7 | `MESSAGES_SNAPSHOT` 重述全部消息、同 id 原地替换、缺席删除（保留客户端私有） | 事实 | `https://docs.ag-ui.com/spec/1.0/events/state` §`MESSAGES_SNAPSHOT` |
| 8 | AG-UI 打断=run 以 interrupt outcome 关闭；恢复=新 run + resume 列表 | 事实 | `https://docs.ag-ui.com/spec/1.0/basic/patterns/interrupt-resume` §Interrupting/§Resuming |
| 9 | 客户端从 RUN_FINISHED 收集/清空 pendingInterrupts | 事实 | `apply/default.ts:1858-1870` |
| 10 | CopilotKit：回放历史不恢复框架执行 | 事实 | `https://docs.copilotkit.ai/intelligence/threads-explained` §How threads work with framework storage |
| 11 | CopilotKit：换 thread 全量回放并清 pending；同 thread 用 lastSeenEventId 续传 | 事实 | `run-handler.ts:313-329,650-680` |
| 12 | CopilotKit 连接在历史恢复完成时结束，不等人工答复 | 事实 | `run-handler.ts:722-724` |
| 13 | OpenAI `needs_approval` 可 bool 或 callable，审批走 RunState.approve/reject | 事实 | `tool.py:516-528`；`run_state.py:1550,1567` |
| 14 | `RunState` 是 HITL 的持久暂停/恢复边界，保存模型响应/items/审批/会话 id | 事实 | `run_state.py:881-912` |
| 15 | 模型输入 items（`_generated_items`）与会话 items（`_session_items`）是两个列表 | 事实 | `run_state.py:932-936` |
| 16 | 审批占位项不进入模型输入 | 事实 | `approvals.py:59-69` |
| 17 | 恢复只对账 pending，不重跑工具；blocked 标记不证明无副作用 | 事实 | `run_state.py:899-904,1200-1215` |
| 18 | Compaction 是 Session 装饰器，替换有界模型可见后缀、保留更早历史 | 事实 | `openai_responses_compaction_session.py:92-111` |
| 19 | 压缩候选排除 user message 与 compaction item；默认 ≥10 触发 | 事实 | 同上 `32,53-60` |
| 20 | 压缩用 mutation lock + generation 校验，恢复态不一致时跳过 | 事实 | 同上 `230-255` |
| 21 | Letta 恢复数据= pendingApproval(s)+messageHistory+conversation | 事实 | `check-approval.ts:33-38,462-525` |
| 22 | Letta 审批是消息类型（request/response 均在回填类型中） | 事实 | `check-approval.ts:22-31` |
| 23 | Letta 陈旧审批重建为 fresh denial | 事实 | `approval-recovery.ts:15-21,332+` |
| 24 | 业务现场与历史在已取证的框架中始终是两个对象 | 推断 | 由 6/8/14/15/21 组合 |
| 25 | pending 可压缩的前提是"不在压缩窗口内" | 推断 | 由 8/17/18/21/27/28 组合 |
| 26 | 本场景应采用"三份事实 + 投影注入 + 只压缩闭合轮次" | 推断 | §5 |
| 27 | Letta local backend 压缩会保护 pending tool call：滑动窗口保留最后一条 pending，全量压缩把 pending 放入 keep | 事实 | `compaction.ts:586-591,627-630,685-690`；测试 `local-preflight-compaction.test.ts:226-253` |
| 28 | Letta server `approval_request_message` 路径未找到专门的压缩护栏 | NOT_FOUND | `check-approval.ts:502-525`（仅见从尾部推导）；未检索到该路径的压缩保护 |
| 29 | Letta memory/system 注入细节 | NOT_RUN | 本次未取证其 memory 实现 |
| 30 | 任何运行时行为（真实模型/HTTP/浏览器/Redis/多实例） | NOT_RUN | 本次仅静态阅读与文档抓取 |
| 31 | 五家的完整文档与全部实现分支 | NOT_RUN | 仅读关键文件与关键页面 |

> 注：表中 24–31 为推断/边界条目，与 1–23 的事实条目分开阅读。

---

## 7. 本次未覆盖（边界声明）

- 未运行任何框架的示例、测试或服务；未调用任何模型 API。
- 未逐行读完：LangGraph `pregel/main.py`（4600 行，只按符号定位）、OpenAI `run.py`（3006 行，只按符号与调用点核对）、CopilotKit 全仓（只读 `run-handler.ts` 与 threads 文档）、Letta `compaction.ts`（738 行，只读 pending 保护与计划函数相关段）。
- 未取证 Letta 的 memory block 注入、AG-UI Python/.NET 客户端实现、OpenAI 托管 MCP 审批的服务端实现。
- 未评估各方案性能、存储成本与多实例一致性；这些需另行设计验证。
