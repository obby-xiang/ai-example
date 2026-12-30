**完成状态**：官方资料调研已完成；当前只读工具集无法执行文件写入，因此报告正文如下，目标路径为 `<WORKTREE>/docs/research/调研-LangGraph工作区与状态检查点-2026-12-30.md`（未修改其他文件、未运行测试/服务、未执行 git 写/CU/子 agent；未引入依赖）。

---

# 调研-LangGraph 工作区与状态检查点

- 调研者：`agent-296` / `DeepSeek/deepseek-flash`
- 身份自证（项目读取前执行协同 Node 命令）：`{"agentId":"agent-296","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-296","usageModel":"DeepSeek/deepseek-flash","usageTime":1798618980951}`
- 日期：2026-12-30
- 范围：仅调研 LangChain/LangGraph 官方公开文档；未引用第三方博客、社区文章或非官方实现说明。参考项目分析：`<PROJECT_ANALYSIS>/workspace-state-lifecycle-analysis.md`。

## 一、官方资料与要点

| 官方页面 | 官方要点 |
|---|---|
| [Graph API overview](https://docs.langchain.com/oss/python/langgraph/graph-api) | Graph 由 State、Nodes、Edges 构成；执行按离散 **super-step** 推进；state 存储在 **channels** 中，节点返回**部分更新**，每个 channel 通过 reducer 合并；默认无 reducer 时覆盖；支持 `add_messages` 等 reducer、`Overwrite` 绕过 reducer；节点会读取 state、执行工作并返回更新；图可带 checkpointer 编译；`Command` 可在更新 state 的同时路由（`update`/`goto`/`resume`）；有 checkpointer 时 checkpoint 在 super-step 边界保存，不在节点函数中途保存；interrupt/retry 后受影响节点从函数开头重跑。 |
| [Define and update state](https://docs.langchain.com/oss/python/langgraph/graph-api-state) | State 可用 `TypedDict`/dataclass/Pydantic；节点应返回 state 更新而非原地修改；默认无 reducer 的键覆盖，有 reducer 的键合并；有 checkpointer 时 state 字段默认跨同一 thread 的 runs 持久化；`UntrackedValue` 不 checkpoint、`EphemeralValue` 仅下一步保留；`Overwrite` 可绕过 reducer 直接设置值；输入/输出/私有 schema 只约束输入输出，不等于隐藏所有 streaming 数据。 |
| [Persistence](https://docs.langchain.com/oss/python/langgraph/persistence) | LangGraph 有两套互补持久化：**Checkpointer** 保存线程级图状态快照（短期、thread-scoped，用于会话连续、HITL、时间旅行和容错）；**Store** 保存图状态之外的应用自定义键值数据（长期、跨 thread）。`MemorySaver`/`InMemorySaver` 在进程重启后丢失 checkpoint；生产应使用持久化 checkpointer；checkpoint 会累积，官方建议定期清理或设置保留策略；子图有独立 checkpoint namespace，父图不一定立即看到子图更新。 |
| [Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers) | Checkpointer 以 **thread** 组织 state 快照；调用带 checkpointer 的图**必须提供 `thread_id`**；checkpoint 在**每个 super-step 边界**产生，完整 state snapshot 以 `StateSnapshot` 表示；除 super-step checkpoint 外还保存节点级 pending writes，用于同 super-step 其他节点失败时恢复已完成节点的结果；`get_state`/`get_state_history` 读取最新/历史快照；`update_state` **创建新 checkpoint**，不修改旧 checkpoint，更新值经过 reducer 合并（可指定 `as_node` 控制后续执行节点）；提供 `exit`/`async`/`sync` 三种 durability。 |
| [Interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts) | 在节点内调用 `interrupt()` 可暂停图；触发时用持久化层保存 graph state，并在恢复前**无限等待**；使用 `thread_id` 作为持久游标；恢复必须使用**同一个 `thread_id`**，通过 `Command(resume=value)` 将恢复值作为 `interrupt()` 的返回值；**恢复时整个节点从函数开头重跑**，`interrupt()` 之前的代码会再次执行；`interrupt()` 不能在裸 `try/except` 中吞掉异常；同一节点多个 interrupt 按严格索引顺序匹配；`interrupt` 前的外部副作用必须幂等；生产应使用持久化 checkpointer。 |
| [Fault tolerance](https://docs.langchain.com/oss/python/langgraph/fault-tolerance) | 节点失败可配置 retry/timeout/error_handler；retry **重跑整个节点函数**，提供 at-least-once 执行语义，**不保证外部副作用 exactly-once**；checkpoint 在 super-step 边界而非函数中途写入；失败尝试的图写入被丢弃，外部副作用不受该边界保护；外部副作用需幂等键或拆到显式节点/task；幂等键必须在副作用前已从 durable state 可得；缺少回执应视为 unknown，先查询外部系统再决定补偿/继续；`interrupt()` 异常不会被 retry/error handler 处理；graceful shutdown 在 super-step 边界保存可恢复 checkpoint。 |
| [Durable execution](https://docs.langchain.com/oss/python/durable-execution) | 有 checkpointer 即具备 durable execution 基础；恢复不是从“原代码行”继续，而是从合适起点重放直到中断点；非确定性操作和副作用应包进 tasks/nodes；`exit` 仅在执行结束（成功/错误/中断）时持久化，无法从执行中途系统崩溃恢复；`async` 在下一边执行时异步写，进程崩溃有较小未写 checkpoint 风险；`sync` 在下一步开始前同步持久化，耐久性最高但开销更大。 |
| [Add memory](https://docs.langchain.com/oss/python/langgraph/add-memory) | Short-term memory 通过 checkpointer 在同一 thread 的 turns 之间持久化 graph state；节点决定哪些 state 数据进入模型输入，持久化全部 state **不等于**自动把全部 state 发给模型；long-term memory 使用 Store 跨会话保存用户/应用数据；消息可裁剪、删除、摘要，删除消息需注意提供商消息顺序约束。 |
| [Time travel](https://docs.langchain.com/oss/python/langgraph/use-time-travel) | Replay 从历史 checkpoint 重跑，checkpoint 之前的节点不重跑，之后节点（含 LLM/API/interrupt）会重跑；Fork 使用 `update_state` 从旧 checkpoint 创建分支，**不回滚原 thread 历史**；`as_node` 控制更新按哪个节点产生以及后续从哪个节点继续；interrupt 在 replay/fork 后总是重新触发。 |
| [LangSmith Agent Server](https://docs.langchain.com/langsmith/agent-server) | Agent Server 持久化 core resources、checkpoint（每步状态快照）和 store；durability 控制 checkpoint 频率，默认 `async`，`exit` 只存最终状态；任务队列保证**同一 thread 同一时刻至多一个 run 在跑**；API server/queue worker 容器本身是无状态的，但底层 PostgreSQL/Redis 管理持久化与运行协调。 |
| [Stateless runs](https://docs.langchain.com/langsmith/stateless-runs) | 不传 `thread_id` 即可创建 stateless run；官方说明 stateless run 是“with no state or memory persistence”的调用，适合不需要持久状态的场景；仍可 stream/wait 获取本次输出，但不应期待跨 run 的 thread state、恢复或时间旅行。 |

## 二、必须回答的七个问题

### 1. Graph state 如何更新

- State 是共享 schema，底层是命名 **channels**；节点不直接修改原对象，而是返回**部分更新**（例如 `{"foo": 2}` 或 `Command(update=...)`）。
- 每个 channel 有自己的 reducer：无 reducer 的键默认**用右侧更新覆盖左侧旧值**；有 reducer（如 `operator.add`、`add_messages`）时按 reducer 合并；`Overwrite` 可绕过合并 reducer 直接替换；并行节点在同一 super-step 写同一键时由 reducer 合并，多个 `Overwrite` 同键会报错。
- 也可以在外部通过 `graph.update_state(config, values, as_node=...)` 更新 state；官方明确它**不是回滚**，而是从目标 checkpoint 创建一个新的 checkpoint；更新值同样经过 reducer（并记录 `as_node`）。
- 图输入并非“清空 thread”：`graph.invoke(new_input, config)` 会把新输入按 reducer 应用到已有 thread state，从入口重新开始；要空状态必须使用新 `thread_id`。

### 2. Checkpoint 何时产生

- With checkpointer 时，官方明确 checkpoint 在 **每个 super-step 边界**产生；super-step 是同一 tick 中所有被调度节点的执行批次；顺序图 `START -> A -> B -> END` 会产生 START、节点 A 后、节点 B 后等独立 checkpoint（官方示例一次调用产生 4 个 checkpoint）。
- **不是节点函数中途保存**；节点中途执行失败时，同一 super-step 其他已成功节点的输出会作为 task/pending writes 写入 checkpointer，完整 `StateSnapshot` 在 super-step 完成后提交。
- `update_state` 手动更新会创建新 checkpoint；interrupt 触发时官方说明使用 persistence 层保存 graph state；time travel fallback/replay 也从历史 checkpoint 重放。
- checkpoint 表示图 state 快照（`StateSnapshot`：`values`、`next`、`config`、`metadata`、`created_at`、`parent_config`、`tasks`）；它不自动保存节点外部系统里的业务副作用。

### 3. 恢复沿用哪个 state

- `thread_id` 是 checkpointer 的主键和持久游标；官方明确：**resume 必须使用 interrupt 时相同的 `thread_id`**；复用同一 `thread_id` 会回到同一条 thread 的 checkpoint，新 `thread_id` 才是全新空 state。
- 默认恢复读取最新 checkpoint/task 状态：
  - 继续未完成工作：`graph.invoke(None, config)` 加载最新 checkpoint，重试未完成工作；
  - 回答 interrupt：`graph.invoke(Command(resume=...), config)`，恢复值成为 `interrupt()` 返回值；
  - 从历史恢复：使用 `get_state_history()` 取指定 `checkpoint_id` 的 config；checkpoint 之前的节点不重跑，之后节点重跑；
  - 新输入：`graph.invoke(input, config)` 将输入应用到已保存 state（经过 reducer）并从入口开始，不自动等于“从上次中断点继续”。
- 恢复不是从代码原行继续：节点会从函数开头重跑；`interrupt` 前副作用必须幂等；对于子图，默认继承父图 checkpointer 时，父图整个子图执行可能只表现为一个 parent super-step，子图自身 checkpoint 需要单独配置/命名空间。
- 官方没有承诺“最新外部 UI 或外部数据库状态覆盖 checkpoint”；恢复读取的是 checkpointer 保存的 thread state，外部事实需由节点/工具自行读取或显式更新 state。

### 4. Stateless 与 durability 边界

- **Stateless**：
  - 不配置 checkpointer 的图不具备 thread 持久化、中断恢复、时间旅行和容错恢复能力；interrupt 需要 checkpointer。
  - Agent Server 的 stateless run 通过不提供 `thread_id` 实现；官方 API 描述为无 state/memory persistence 的调用；可有本次 stream/wait 输出，但不保留跨 run 线程状态。
  - `thread_id` 是持久化的必要条件；没有它，checkpointer 无法保存或在中断后恢复状态。
- **Durability 三档（官方 checkpointers/durable execution 文档）**：
  - `exit`：只在 graph execution 退出（成功、报错或 HITL interrupt）时持久化；中途进程崩溃无 checkpoint 记录，不能从中途恢复；性能最优。
  - `async`：在下一步执行时异步写 checkpoint；性能和耐久性折中，进程崩溃时存在未写入 checkpoint 的小风险；Agent Server 默认模式。
  - `sync`：在下一步开始前同步提交 checkpoint；最耐久、开销最大；新 thread 时 `sync` 会在第一个用户节点执行前提交 input checkpoint（step -1）和 step 0 checkpoint，`async` 开始写但不等待，`exit` 在 run 结束前没有 checkpoint。
- **边界**：durability 只约束 checkpoint 写入时机，不把外部副作用变成 exactly-once；retry/resume 重跑节点意味着副作用需要幂等键或独立 task；`MemorySaver` 重启丢失；checkpoint 会累积需要清理；官方未承诺任意进程崩溃下 `async`/`exit` 不丢进度，也不承诺 `sync` 能回滚已发生的外部副作用。

### 5. 工具/业务事实如何读取

- 官方 Graph API 中，节点是普通函数，可调用 LLM 或运行其他代码；节点读取当前 graph state，执行工作并返回 state 更新；工具可返回 `Command` 以更新 state/路由；运行时 `context` 可传递依赖（如模型名、数据库句柄）而不放入 graph state；`Runtime` 提供 `store`、`runtime context` 等辅助。
- 官方提供的持久化对象分工是：
  - **Checkpointer/State**：线程内图状态快照（消息、步骤结果、interrupt、tasks 等）；
  - **Store**：跨线程的应用自定义长期数据（用户偏好、事实、共享知识），由节点或应用代码显式读写；
  - **外部业务系统**：不在 LangGraph checkpoint 语义内；工具/节点访问外部业务事实时必须自行读取，并自行决定哪些事实写入 state。
- 官方没有“自动业务事实读取器”或“checkpoint 等同于业务数据库”的承诺。相反：
  - 官方在 interrupt 文档中建议，长时间暂停后执行变更前应**重新读取外部状态**（价格、库存、策略等），不要假设暂停前世界仍有效；
  - 外部副作用应使用稳定幂等键（键需从 durable state 派生或先由独立步骤持久化），缺失确认按 unknown 处理并查询外部状态；
  - 长耗时/有副作用操作可用 tasks 或独立节点，以记录已完成结果并避免恢复时重复执行。

### 6. 前端当前页面是否应覆盖 checkpoint

- 官方文档**没有**规定“浏览器当前页面/路由应自动覆盖 LangGraph checkpoint”，也不存在隐式前端 UI 同步 API。官方 state 变化来源是明确列出的：graph input、节点返回的 update、`Command`、`update_state`、reducer；时间旅行也通过 `update_state` 创建新 checkpoint 分支，且“不修改原 checkpoint/不回滚历史”。
- 因此只能得出：**checkpoint 是图执行保存的 thread state；前端页面状态只有在应用显式作为 input 传入、作为节点更新、或调用 `update_state` 时才会影响 checkpoint。** “前端当前页面应覆盖 checkpoint”是一个应用层设计选择，不是 LangGraph 官方语义，不能从官方文档推出。
- 若应用希望 UI 状态参与恢复，应在架构上明确：
  - 哪些 UI 事实属于 graph state；
  - 何时/如何显式写入（如请求携带 context、显式 `update_state`、或 reducer 合并）；
  - 冲突时以哪一方为准（checkpoint 的已提交事实 vs 前端尚未持久化的页面状态）；
  - 不应假设前端路由变化会自动写入或覆盖 checkpoint；官方也没有“前端当前页优先于恢复快照”的保证。

### 7. 多任务隔离方式

- 官方一等隔离单位是 **`thread_id`**：checkpointer 用 `thread_id` 作为主键；每个 thread 拥有独立的 checkpoint 历史和累积 state；新 `thread_id` = 全新空 state；复用 thread_id 才会恢复同一线程。
- 多任务/多会话应使用独立 `thread_id`（例如每任务/每会话一个 thread），不要把无关任务混入同一 thread 后期待自动隔离。
- 子图有独立 `checkpoint_ns`（父图命名空间为空，子图按 `node_name:uuid` 及嵌套 `|` 命名空间区分）；跨 thread 的共享长期数据使用 Store，而不是共享 checkpointer；thread 列表可按 `checkpointer.list(None)` 后自行按 thread_id 分组。
- Agent Server 额外保证同一 thread 同一时刻最多一个 run 执行；但这不是“多个任务可共享一个 thread”的许可，反而是 thread 作为串行/隔离边界的体现。Stateless run 则不创建 thread，因此无跨 run 记忆与恢复。

## 三、官方支持什么 / 不能推出什么

| 官方明确支持 | 不能从官方推出 |
|---|---|
| State 按 channels 定义，节点返回部分更新由 reducer 合并；支持 `add_messages`、`Overwrite` 等 | 不能推出所有字段自动合并、不能推出无 reducer 会保留旧值（默认是覆盖） |
| Checkpointer 在每个 super-step 边界保存完整 snapshot；同 super-step 节点级 pending writes 可恢复 | 不能推出节点中途 checkpoint、不能推出恢复从原代码行继续、不能推出失败尝试的外部副作用可回滚 |
| `thread_id` 是持久化主键；`get_state`/`get_state_history` 读 thread 快照与历史 | 不能推出同一 thread_id 下多个独立任务自动隔离；不能推出不同 thread 自动共享 state（需 Store） |
| `interrupt()` 保存状态、可无限等待、`Command(resume=...)` 以同 thread_id 恢复；节点重跑 | 不能推出 interrupt 后从原行继续、不能推出 interrupt 前的非幂等副作用安全、不能推出多个 interrupt 可任意重排/条件跳过 |
| durability `sync`/`async`/`exit` 控制 checkpoint 写入时机 | 不能推出 `async`/`exit` 崩溃时不丢进度；不能推出 `sync` 让外部副作用 exactly-once；不能推出内存 saver 重启可用 |
| `update_state` 创建新 checkpoint/fork，不回滚历史；`as_node` 控制来源与后续执行 | 不能推出 `update_state` 是回滚；不能推出任意历史状态都可无条件安全重放；replay 会重新执行 LLM/API/interrupt |
| 工具/节点可以自行访问外部依赖；Runtime context 可传 DB handle 等依赖；Store 支持跨线程长期数据 | 不能推出 LangGraph 自动读取业务数据库、自动保证业务事实与 checkpoint 一致；长时间中断后需重新读外部状态 |
| Agent Server 管理 thread/run 持久化和任务队列，每 thread 同时最多一个 run；stateless run 无 thread/持久 state | 不能推出前端当前页面自动覆盖 checkpoint；不能推出 stateless run 具备恢复/记忆；不能推出容器本地内存是持久事实源 |

## 四、对本项目挂起恢复与状态收敛的简短启示

结合 `<PROJECT_ANALYSIS>/workspace-state-lifecycle-analysis.md` 的只读现状分析：

1. **挂起恢复要有明确 checkpoint 语义**：项目现有 Run 快照/挂起条目/待决确认卡相当于 thread-scoped checkpoint + interrupt；恢复必须从权威持久快照继续，不能依赖前端当前页面或浏览器内存；同一任务/会话应有稳定的隔离键（对应 `thread_id` 及 identity+task 映射），不同任务不得共用恢复上下文；恢复时若上下文变更（如 `navigate_to` 成功）需显式刷新权威 SYSTEM/工具面和业务事实，不能在旧快照上“悄悄继续”。
2. **工具和业务事实分开**：checkpoint 保存的是图/运行状态与已确认提交值，不是业务 DB 的实时投影；`get_workspace_state`、任务/作业/文件/筛选事实应在调用时实时读取权威 DB/Redis，不能用旧提示中的 `<workspace_state>` 代替；长时间挂起后执行写操作前重新读取外部状态，并保留幂等键、待决/已执行对账与 unknown 处理，避免恢复重放导致重复副作用。
3. **状态收敛必须显式而非隐式覆盖**：前端页面/步骤/勾选变化目前只在 `/chat`、匹配归属的 `/confirm`、`/frontend-tool-result` 上送；这类似“UI 事实仅在显式输入/确认时进入 graph state”，不能假设前端当前页面自动覆盖后端 checkpoint。应在应用层明确：哪些 context 是任务权威快照、何时允许合并/写回（保持 CAS/失败回落）、跨任务时不携带另一任务 context；同时补齐非 park 同轮工具跳、加载窗口 context、挂起旧 context 与当前页面不一致等既有分析指出的收敛缺口。**本次仅调研，不引入任何依赖、不修改项目代码。**
