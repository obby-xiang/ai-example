# Semantic Kernel 官方：ChatHistoryReducer / 截断 / 摘要 源码与文档调研

> 取证时间：2026-12-11。只读调研，未修改任何项目、测试、服务或 git 状态。
> 源码取自 `microsoft/semantic-kernel` 的指定 commit；文档取自 Microsoft Learn 与 `MicrosoftDocs/semantic-kernel-docs`（已 pin commit）。
> 标记：**【E】** 源码/文档直接可见（附路径:行）；**【I】** 基于证据的推断或项目映射，未做运行验证。
> 行号对应当前 commit，不保证与其他版本一致。表格单元格里的 `\|` 是转义后的竖线（原文为单个 `|`）。

---

## 0. 核心结论（先看）

1. **抽象只有一行契约**：`IChatHistoryReducer.ReduceAsync(history) → IEnumerable<ChatMessageContent>?`，`null` 表示"没有压缩"；reducer 本身**不修改输入**，是否替换由调用方决定。.NET 提供三个消费方式：就地清空重填（`ReduceInPlaceAsync`）、返回数组副本、返回新 `ChatHistory`。【E】
2. **触发是"目标 + 阈值"双参数**：设历史条数 N、`targetCount` = T、`thresholdCount` = H，则**仅当 N > T + H 才压缩**；`H` 默认 0，意味着"每多一条压一次"，官方注释明确建议给 `H`。摘要 reducer 还会把"已有摘要占用的前缀"作为 offset 从触发条件里扣掉。【E】
3. **`targetCount` 不是最终条数**：截断后总条数 = T（system 消息占一个名额）；摘要后总条数 = **T + 1**（摘要本身占一条），`UseSingleSummary=false` 且历史里没有 system 消息时再 + k（k = 已有摘要数）。测试里 20 条 → 截断 10 条 / 摘要 11 条，可以直接对上。【E】
4. **system 消息只保第一条**：两个 reducer 都用 `FirstOrDefault(Role == System)` 找**第一条**并前置；文档说"always preserve system messages"，代码只保证一条。Python 额外把 `DEVELOPER` 也算进去，并用**引用相等**判断是否需要补回，避免重复。【E】
5. **工具配对：.NET 只做"边界避让"，Python 才做"按 call-id 闭包"**。.NET 在选切点时若落在 function/result 消息上就往前退一条，但不检查"切点前的 call 与切点后的 result 是否同 id"；Python 用 `get_call_result_pairs` + 后缀最小 call 下标 + 不动点迭代，保证"保留区里出现的 result 一定带着它的 call"，做不到就返回 `None`（不压缩）。这是两套官方实现最重要的行为差异。【E】
6. **摘要内容默认"丢工具细节"**：.NET 摘要输入**总是**过滤掉 function call/result；Python 用 `include_function_content_in_summary`（默认 False）控制，为 True 时按对保留。system 消息在 Python 摘要输入里被无条件跳过，.NET 在 `UseSingleSummary=true` 时会把它一起喂给摘要模型。【E】
7. **摘要的角色不由框架指定**：拿到模型返回的 `ChatMessageContent` 后只写 `Metadata["__summary__"]=true`，role 保持模型返回值（测试里是 Assistant）；"这是摘要"靠 metadata 判定，不靠 role。摘要请求的指令在 .NET 里以 **System 角色追加在末尾**，Python 用 `instruction_role`（默认 system，可配）——对不支持 system 的模型是必要的逃生口。【E】
8. **异常回退是"整次放弃"，不会半替换**：.NET `FailOnError` 默认 `true` → 原样抛出；设为 `false` → 吞掉异常并返回 `null`，调用方保留原历史。Python `fail_on_error` 默认 `True` → 抛 `ChatHistoryReducerException`；`False` → 返回 `None`，历史不动。Python 还多一道"没有可摘要消息就不发请求"的保护。【E】
9. **状态所有权有两套哲学**：.NET 的 reducer 是**无状态策略对象**，历史归调用方（agent 场景里归 `ChatHistoryChannel`），压缩是"读 → 算 → 替换"；Python 的 reducer **继承 `ChatHistory`**，策略与状态合一，`reduce()` 原地改自己并返回 `self`，`auto_reduce=True` 时每次 `add_message_async` 后自动压。前者适合共享/并发读，后者适合"history 即会话"的写法，但并发下更脆。【E】
10. **`singleTurn` 在本仓库不存在**：全仓（.NET/Python/Java/文档）搜不到 `singleTurn`/`single_turn`。最接近的两个概念是 `UseSingleSummary`（摘要是否只保留一条）与 `auto_reduce`（是否在 add 后自动压缩）；`invoke_single_turn` 是群聊 API，与压缩无关。若需求文档里写了 `singleTurn`，应视为对上述两者的误记。【E】+【I】

---

## 1. 取证版本、文件与 URL

### 1.1 版本坐标

| 项 | 值 |
| --- | --- |
| 仓库 | `https://github.com/microsoft/semantic-kernel` |
| 调研 commit | `a572e511fdc57d39adddc8de2d68d9ee0646efb4` |
| commit 时间 | 2026-12-11T11:13:43Z |
| 版本标记 | 浅克隆未拉 tag（`git describe --tags` 报 `No names found`，不代表上游无 tag）；代码侧版本锚点：.NET `dotnet/nuget/nuget-package.props` → `VersionPrefix 1.83.0`，Python `python/semantic_kernel/__init__.py:5` → `1.48.0` |
| 本地克隆（只读） | `<LOCAL_TEMP_DIR>/sk-research/semantic-kernel`（`--depth 1 --filter=blob:none`） |
| 文档 commit | `MicrosoftDocs/semantic-kernel-docs` @ `aa2d3f16943d059bb341db56b811c7e829dbcb3e`（该文件最后一次变更 2026-05-26） |
| Learn API 页版本 | .NET 页标注 `Microsoft.SemanticKernel.Core v1.45.0`；Python 页为当前 stable 文档。**Learn 的 stable 文档落后于 main 代码**，参数名与行为以本报告源码为准 |

> 重要边界：Learn 页面是"稳定版文档"，本报告读的是 main 分支代码（1.83.0/1.48.0 开发线）。凡文档与代码不一致处，本报告在正文标注【E/文档】与【E/代码】。

### 1.2 源码文件清单

| 文件 | 行数 | 作用 |
| --- | --- | --- |
| `dotnet/src/SemanticKernel.Abstractions/AI/ChatCompletion/IChatHistoryReducer.cs` | 21 | reducer 契约：返回 `null` = 未压缩 |
| `dotnet/src/SemanticKernel.Abstractions/AI/ChatCompletion/ChatHistoryExtensions.cs` | 150 | 三种消费方式：就地 / 数组副本 / 新 `ChatHistory` |
| `dotnet/src/SemanticKernel.Core/AI/ChatCompletion/ChatHistoryReducerExtensions.cs` | 150 | `Extract`、`LocateSummarizationBoundary`、`LocateSafeReductionIndex`（internal） |
| `dotnet/src/SemanticKernel.Core/AI/ChatCompletion/ChatHistoryTruncationReducer.cs` | 74 | 截断 reducer |
| `dotnet/src/SemanticKernel.Core/AI/ChatCompletion/ChatHistorySummarizationReducer.cs` | 179 | 摘要 reducer |
| `dotnet/src/Agents/Core/ChatHistoryChannel.cs` | 154 | agent 通道：每次 invoke 前就地压缩 |
| `dotnet/src/Agents/Core/ChatHistoryAgent.cs` | 101 | `HistoryReducer` 属性、`ReduceAsync`、通道 key |
| `dotnet/src/Agents/Abstractions/AgentChat.cs` | 476 | 明确"不支持并发调用" |
| `dotnet/src/Agents/Core/ChatCompletionAgent.cs` | 454 | 每次调用前重新前置 Instructions |
| `dotnet/src/Agents/Core/Chat/KernelFunctionSelectionStrategy.cs` | 113 | 用**副本**压缩后渲染 prompt |
| `dotnet/src/Agents/Core/Chat/KernelFunctionTerminationStrategy.cs` | 96 | 同上 |
| `python/semantic_kernel/contents/history_reducer/chat_history_reducer.py` | 57 | Python 基类：继承 `ChatHistory`，`auto_reduce` |
| `.../chat_history_truncation_reducer.py` | 102 | Python 截断 |
| `.../chat_history_summarization_reducer.py` | 216 | Python 摘要 |
| `.../chat_history_reducer_utils.py` | 284 | 切点计算（含工具配对闭包）、区间抽取 |
| `python/semantic_kernel/agents/chat_completion/chat_completion_agent.py` | 649 | 每次 `get_response` 前 `thread.reduce()` |
| `python/semantic_kernel/agents/group_chat/agent_group_chat.py` | 229 | `reduce_history()` + reset 通道 |
| `python/semantic_kernel/agents/strategies/selection/kernel_function_selection_strategy.py` | 70+ | 把自己的 reducer 当临时容器做压缩 |

单测（行为即规格）：

| 文件 | 覆盖点 |
| --- | --- |
| `dotnet/src/SemanticKernel.UnitTests/AI/ChatCompletion/ChatHistoryTruncationReducerTests.cs` | 不压缩 / 压缩到 10 / 二次压缩 / system 保留 |
| `.../ChatHistorySummarizationReducerTests.cs` | 静默失败、抛错、11 条（含摘要）、多摘要 12 条、system 保留 |
| `.../ChatHistoryReducerExtensionsTests.cs` | `LocateSafeReductionIndex` 的 found/none 表驱动、user 窗口导致 `target+1` |
| `python/tests/unit/contents/test_chat_history_truncation_pair_invariant.py` | 非相邻 call/result、链式配对、offset 拒绝、system 保留 |
| `python/tests/unit/contents/test_chat_history_truncation_tool_block_closure.py` | 纯文本 TOOL 消息、多轮闭包 |
| `python/tests/unit/contents/test_chat_history_summarization_reducer.py` | system/developer 保留、摘要型 system 消息不被误认、多摘要累积 |
| `python/tests/unit/agents/chat_completion/test_chat_completion_agent.py` | `auto_reduce` 实际生效（只留最后 2 条 user） |

### 1.3 URL

源码（pin SHA，可逐行核对）：

- `https://github.com/microsoft/semantic-kernel/blob/a572e511fdc57d39adddc8de2d68d9ee0646efb4/dotnet/src/SemanticKernel.Core/AI/ChatCompletion/ChatHistorySummarizationReducer.cs`
- `https://github.com/microsoft/semantic-kernel/blob/a572e511fdc57d39adddc8de2d68d9ee0646efb4/dotnet/src/SemanticKernel.Core/AI/ChatCompletion/ChatHistoryTruncationReducer.cs`
- `https://github.com/microsoft/semantic-kernel/blob/a572e511fdc57d39adddc8de2d68d9ee0646efb4/dotnet/src/SemanticKernel.Core/AI/ChatCompletion/ChatHistoryReducerExtensions.cs`
- `https://github.com/microsoft/semantic-kernel/blob/a572e511fdc57d39adddc8de2d68d9ee0646efb4/dotnet/src/SemanticKernel.Abstractions/AI/ChatCompletion/ChatHistoryExtensions.cs`
- `https://github.com/microsoft/semantic-kernel/blob/a572e511fdc57d39adddc8de2d68d9ee0646efb4/python/semantic_kernel/contents/history_reducer/chat_history_reducer_utils.py`
- raw 前缀：`https://raw.githubusercontent.com/microsoft/semantic-kernel/a572e511fdc57d39adddc8de2d68d9ee0646efb4/<path>`

官方文档：

- 概念页《Creating and managing a chat history object》：`https://learn.microsoft.com/en-us/semantic-kernel/concepts/ai-services/chat-completion/chat-history`
  - 文档源（pin）：`https://github.com/MicrosoftDocs/semantic-kernel-docs/blob/aa2d3f16943d059bb341db56b811c7e829dbcb3e/semantic-kernel/concepts/ai-services/chat-completion/chat-history.md`
- .NET API：`https://learn.microsoft.com/en-us/dotnet/api/microsoft.semantickernel.chatcompletion.chathistorysummarizationreducer?view=semantic-kernel-dotnet`
- .NET API：`https://learn.microsoft.com/en-us/dotnet/api/microsoft.semantickernel.chatcompletion.chathistorytruncationreducer?view=semantic-kernel-dotnet`
- .NET API：`https://learn.microsoft.com/en-us/dotnet/api/microsoft.semantickernel.chatcompletion.ichathistoryreducer?view=semantic-kernel-dotnet`
- Python API：`https://learn.microsoft.com/en-us/python/api/semantic-kernel/semantic_kernel.contents.history_reducer.chat_history_summarization_reducer?view=semantic-kernel-python`
- Python API：`https://learn.microsoft.com/en-us/python/api/semantic-kernel/semantic_kernel.contents.history_reducer.chat_history_truncation_reducer?view=semantic-kernel-python`

---

## 2. 抽象、数据结构与"谁改谁"

### 2.1 契约

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| reducer 的唯一职责是"给定只读列表，返回压缩结果或 null" | `IChatHistoryReducer.cs:12-21`：`Task<IEnumerable<ChatMessageContent>?> ReduceAsync(IReadOnlyList<ChatMessageContent> chatHistory, CancellationToken cancellationToken = default);`，注释 `<returns>The reduced history or <see langword="null"/> if no reduction has occurred.</returns>` | **null 是"未压缩"的正式信号**，不是错误；调用方必须区分 null 与空序列 |
| 输入是 `IReadOnlyList`，reducer 拿不到可写句柄 | 同上 | 【I】契约层面就排除了"reducer 顺手改输入"的写法（但元素本身仍可变） |
| 返回类型是 `IEnumerable`，允许惰性序列 | `ChatHistoryTruncationReducer.cs:42-58`：`return Task.FromResult(truncatedHistory)`，而 `truncatedHistory = chatHistory.Extract(...)`（iterator） | 【I】若调用方延迟枚举，源列表期间被改动会读到"混合快照"（`Extract` 用索引器循环，不触发 `List` 的版本检查） |

### 2.2 三种消费方式（决定"是否原地"）

| 方法 | 行为 | 证据 |
| --- | --- | --- |
| `ReduceInPlaceAsync(this ChatHistory, reducer, ct)` | 先 `ToArray()` 固化，再 `Clear()` + `AddRange()`，**原地修改**，返回 `bool` | `ChatHistoryExtensions.cs:27-47`，注释 `Process history reduction and mutate the provided history in place.`、`// Mutate the history in place` |
| `ReduceAsync(this IReadOnlyList<...>, reducer, ct)` | 返回 `reduced?.ToArray() ?? chatHistory`，**不改输入** | `ChatHistoryExtensions.cs:55-64` |
| `ReduceAsync(this ChatHistory, reducer, ct)` | 返回 `new ChatHistory(reduced ?? chatHistory)`，**新对象、旧元素引用** | `ChatHistoryExtensions.cs:72-81` |

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 官方示例走"新对象"路线 | 文档源 `chat-history.md:471-495` 的示例：`var reducedMessages = await reducer.ReduceAsync(chatHistory); if (reducedMessages is not null) { chatHistory = new ChatHistory(reducedMessages); }` | 文档示范的是"显式替换引用"，不是就地改 |
| agent 通道走"就地"路线 | `ChatHistoryChannel.cs:43-44`：`await historyAgent.ReduceAsync(this._history, cancellationToken)`；`ChatHistoryAgent.cs:68-69`：`history.ReduceInPlaceAsync(this.HistoryReducer, ...)` | 通道持有 `_history` 并就地压缩，所有订阅同一通道的 agent 看到压缩后的历史 |
| 策略（选择/终止）走"副本"路线 | `KernelFunctionSelectionStrategy.cs:82-83`：`history = await history.ReduceAsync(this.HistoryReducer, cancellationToken).ConfigureAwait(false);`；`KernelFunctionTerminationStrategy.cs:77-78` 同 | 【I】同一个 reducer 在不同位置被以不同语义使用：通道里"改状态"，策略里"只改 prompt 视图" |

### 2.3 `ChatHistory` 本体

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| `ChatHistory` 就是 `List<ChatMessageContent>` 的包装，无锁 | `ChatHistory.cs:16-25`：`public class ChatHistory : IList<ChatMessageContent>, IReadOnlyList<ChatMessageContent>`、`private readonly List<ChatMessageContent> _messages;` | 【I】不是线程安全容器；压缩与追加并发会互相踩 |
| 压缩规则的"配置相等"被当成身份 | `ChatHistoryTruncationReducer.cs:61-70`：`Equals` 只比较 `_thresholdCount`/`_targetCount`；`ChatHistorySummarizationReducer.cs:163-174` 比较 threshold/target/instructions/UseSingleSummary（**不含 FailOnError**） | 用于 `GetChannelKeys`（见 7.2）：不同配置的 reducer 不共享通道；但"仅 FailOnError 不同"会被判等 |

---

## 3. 触发条件与"窗口"数学

### 3.1 公式

设 N = 当前消息条数，T = `targetCount`，H = `thresholdCount`，O = offset（摘要 reducer 用"已有摘要占用的条数"，截断为 0），S = 1 表示历史里有 system 消息（否则 0）。

| 量 | .NET 实现 | Python 实现 |
| --- | --- | --- |
| 有效目标 | `T' = T - S`（有 system 就扣 1） | 有 system **且它会被截掉**时 `T' = T - 1`；否则 `T' = T` |
| 触发条件 | `N - H - T' > O` 才继续；否则 `LocateSafeReductionIndex` 返回 -1 | 前置快速判断 `N <= T + H` → `None`；随后 `N - H - T' <= O` → `None` |
| 切点下界 | `thresholdIndex = N - H - T'`，切点不得低于它（user 窗口扫描范围） | 同 |
| 初始切点 | `messageIndex = N - T'` | 同 |

证据：

- .NET：`ChatHistoryReducerExtensions.cs:107`（`targetCount -= hasSystemMessage ? 1 : 0`）、`:110-116`（`thresholdIndex = chatHistory.Count - (thresholdCount ?? 0) - targetCount; if (thresholdIndex <= offsetCount) return -1;`）、`:119`（`messageIndex = chatHistory.Count - targetCount`）。
- Python：`chat_history_truncation_reducer.py:39`（`if len(history) <= self.target_count + (self.threshold_count or 0): return None`）、`chat_history_reducer_utils.py:94-105`（system 调整 + `target_count <= 0` 时直接返回 `len(history)`）、`:108-110`（同公式）。

### 3.2 压缩后的条数不是 T

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 截断后总条数 = T（system 占名额） | .NET 测试 `ChatHistoryTruncationReducerTests.cs:109-121`：20 条 + `target(10)` → 恰好 10；`:144-160`：20 条（含 system）+ `target(10)` → 仍是 10，且含 system | 有 system 时尾部只保留 9 条 |
| 摘要后总条数 = T + 1（摘要占一条） | `ChatHistorySummarizationReducerTests.cs:183-200`：20 条 + target 10 → **11**，`messages[0]` 是摘要；`:231-245`：含 system → 11，`messages[1]` 是摘要 | 摘要不是"替换掉一条普通消息"，而是额外插入 |
| 多摘要模式会继续增长 | 同文件 `:202-229`：第二次压缩后 `UseSingleSummary=false` → **12**（两条摘要 + 10 条尾） | 每轮 +1，官方注释也警告可能超出 token 上限（`ChatHistorySummarizationReducer.cs:61-63`） |
| 用户窗口会让实际保留比 T 多 1 | `ChatHistoryReducerExtensionsTests.cs:199-215`：`expectedCount = targetCount + (hasThreshold && sourceHistory[^targetCount].Role != User ? 1 : 0)` | 有 H>0 时，为了对齐到 user 消息可以多留一条；预算要留余量 |
| 工具块也会让保留变多 | `ChatHistoryReducerExtensions.cs:119-130`：切点落在 function 消息上就 `--messageIndex`，可能连续退多条 | 【I】一个长工具块（多 call + 多 result）会让实际保留显著大于 T |
| Python 的摘要条数语义相同 | `python/tests/unit/contents/test_chat_history_summarization_reducer.py:96-122`：7 条输入、`target_count=3`、`threshold_count=1`，只断言 `assert len(result) <= 5`，并断言结果里存在 `__summary__` | 断言用的是 `<=`，说明官方也不承诺精确等于 T |

**给实现者的结论【I】**：把 `targetCount` 当"**下界/预算锚点**"，不要当"精确条数"。若上层有硬性 token 上限，应使用 token 型 reducer（见 4.4），或把 T 设得比预算小 1~2。

---

## 4. `ChatHistoryTruncationReducer` 逐行

### 4.1 结构

| 结论 | 证据 |
| --- | --- |
| 类注释明确了两个不变式："绝不孤立 function-content"、"有阈值时在窗口内扫描以免把 user 与 assistant 拆开" | `ChatHistoryTruncationReducer.cs:11-19` |
| 构造只做参数校验，`thresholdCount` 缺省为 0 | `:31-39`：`Verify.True(targetCount > 0, ...)`、`this._thresholdCount = thresholdCount ?? 0;` |
| 主流程只有四步：找 system → 算切点 → 抽取 → 返回 | `:42-58` |
| 只保留**第一条** system 消息 | `:44`：`chatHistory.FirstOrDefault(l => l.Role == AuthorRole.System)` |
| 切点 <= 0 时不压缩，返回 `null` | `:51-57`：`if (truncationIndex > 0) { truncatedHistory = chatHistory.Extract(...); } return Task.FromResult(truncatedHistory);` |
| 相等性只由 `(target, threshold)` 决定 | `:61-70` |

### 4.2 `Extract` 的行为（决定"保留什么"）

| 结论 | 证据 |
| --- | --- |
| 先无条件吐出 system 消息，再吐 `[startIndex, finalIndex]` | `ChatHistoryReducerExtensions.cs:38-41`（`if (systemMessage is not null) yield return systemMessage;`）、`:43-55` |
| 支持一个 `filter`，但截断路径不传 | `:30`（参数）、`:49-52`（`if (filter?.Invoke(...)) continue;`）；截断调用 `ChatHistoryTruncationReducer.cs:54` 未传 filter |
| **不按 id 校验 system 是否已在区间内** | 同上：先 `yield systemMessage`，再循环 `startIndex..finalIndex`；没有 `ReferenceEquals` 去重 |
| `Extract` 所在类是 `internal`，第三方 reducer 无法复用 | `ChatHistoryReducerExtensions.cs:15`：`internal static class ChatHistoryReducerExtensions`，成员写 `public` 但有效可见性仍是 internal；样例工程不得不**复制一份**（`dotnet/samples/Concepts/ChatCompletion/ChatHistoryReducers/ChatHistoryExtensions.cs:14-40`） |

### 4.3 工具内容：只"避让"，不"闭合"

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 切点若落在 function call/result 消息上，就往前退 | `ChatHistoryReducerExtensions.cs:121-130`：`if (!chatHistory[messageIndex].Items.Any(i => i is FunctionCallContent or FunctionResultContent)) break; --messageIndex;` | 只处理"恰好切在工具消息上" |
| 没有按 `FunctionCallContent.Id` 与 `FunctionResultContent.Id` 配对 | 全文只有类型判断，没有 id 映射 | 【I】若 call 在切点前、result 在切点后（中间夹了普通文本消息），.NET 会保留一个"没有 call 的 result"，OpenAI 类接口可能 400 |
| 没有把 `AuthorRole.Tool` 当成工具内容 | 判断只看 `Items` 类型 | 【I】纯文本的 TOOL 消息不被识别（Python 专门处理，见 6.3） |
| 尾部工具消息原样保留 | `Extract` 不过滤 | 与上一条叠加：可能出现"结果在、调用没了" |

### 4.4 自定义 reducer：token 型

官方样例 `ChatHistoryMaxTokensReducer` 展示了"按 token 而不是条数"的写法：

| 结论 | 证据 |
| --- | --- |
| 依赖每条消息 `Metadata["TokenCount"]`，该字段不是框架自动填的 | `dotnet/samples/Concepts/ChatCompletion/ChatHistoryReducers/ChatHistoryMaxTokensReducer.cs:11-13`（remarks）、`:60-70`（从尾部累加 token，超过上限即停） |
| 同样只保留一条 system，并且仍用 `Extract` | `:35`、`:41-44` |
| 切点同样只做"跳过 function 内容" | `:72-80` |

【I】这意味着 token 型 reducer 在 SK 里是**样例**而非内置能力；若要用，必须自己维护 token 计数（并注意工具块、图片等多模态内容的计数）。

---

## 5. `ChatHistorySummarizationReducer` 逐行

### 5.1 参数与默认值

| 参数 | 默认 | 证据 | 说明 |
| --- | --- | --- | --- |
| `targetCount` / `thresholdCount` | 必填 / `null→0` | `ChatHistorySummarizationReducer.cs:76-85` | 与截断一致 |
| `SummarizationInstructions` | `DefaultSummarizationPrompt` | `:50`（`init`）、`:30-45`（5 句话、must/must never 清单） | 中文项目要替换成自己的 prompt，注意"不得 Critique/Analyze"这类约束是否适用 |
| `FailOnError` | `true` | `:55` | 失败时是否抛出 |
| `UseSingleSummary` | `true` | `:64`；注释 `:61-63`：不用单摘要"可能最终超出 token 上限" | false 时保留历史摘要序列 |
| `SummaryMetadataKey` | `"__summary__"` | `:25` | 摘要身份的唯一定义 |

### 5.2 主流程

| 步骤 | 证据 | 关键点 |
| --- | --- | --- |
| 找 system | `:90` | 只第一条 |
| 找摘要边界 | `:93`：`int insertionPoint = chatHistory.LocateSummarizationBoundary(SummaryMetadataKey);`；实现 `ChatHistoryReducerExtensions.cs:64-77`（第一条**没有** `__summary__` 的消息下标） | 边界只认 metadata，不认 role |
| 算切点（带 offset） | `:96-100`：`LocateSafeReductionIndex(target, threshold, insertionPoint, hasSystemMessage)` | 摘要本身不触发压缩 |
| 抽取待摘要区间 | `:104-111`：起点 `UseSingleSummary ? 0 : insertionPoint`，终点 `truncationIndex`，`filter: m => m.Items.Any(i => i is FunctionCallContent or FunctionResultContent)` | **工具内容被整条剔除**，不摘要也不保留 |
| 构造摘要请求 | `:116`：`ChatHistory summarizationRequest = [.. summarizedHistory, new ChatMessageContent(AuthorRole.System, this.SummarizationInstructions)];` | 指令以 **System 角色追加在末尾**；没有 `instruction_role` 概念 |
| 调用模型 | `:117`：`GetChatMessageContentAsync(...)` | 一次额外采样：计费 + 延迟 + 可能失败 |
| 标记摘要 | `:118`：`summaryMessage.Metadata = new Dictionary<string, object?> { { SummaryMetadataKey, true } };` | **整体替换** metadata，原 metadata 丢失 |
| 组装 | `:121` → `:135-159` | 顺序：system →（!single 时）旧摘要 → 新摘要 → 尾部 |
| 失败处理 | `:123-129` | 见 5.5 |

### 5.3 组装顺序与"system 只保一条"

`AssemblySummarizedHistory`（`:135-159`）的产出顺序：

```
[system?] + [旧摘要 0..insertionPoint-1]?（仅 UseSingleSummary=false） + [新摘要] + [chatHistory[truncationIndex..]]
```

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| system 被提到最前 | `:137-140` | 若原历史里 system 不在首位，顺序会被改写 |
| 旧摘要只在 `insertionPoint > 0 && !UseSingleSummary` 时保留 | `:142-148` | 见 5.4 的退化问题 |
| 新摘要紧跟在 system/旧摘要之后、尾部之前 | `:150-153`、`:155-158` | 摘要位置固定为"头部区" |
| 前置的 system 没有与尾部做引用去重 | `:137-140` 先 yield `systemMessage`，`:155-158` 再从 `truncationIndex` 扫一遍，没有引用比较 | 【I】若第一条 system 本身落在保留区间（下标 >= 切点），它会先被前置、又在区间内出现一次（同一对象重复）；若尾部另有 system 消息，则结果里会同时存在两条 system 消息。Python 用 `is` 判断规避（见 6.2） |
| 摘要 role 不由框架设置 | `:117-118` 只设置 metadata；测试 mock 返回 `AuthorRole.Assistant`（`ChatHistorySummarizationReducerTests.cs:263-282`，返回语句在 `:280`） | 【I】实际 role = 模型返回；"是摘要"只靠 metadata |

### 5.4 一个真实边界：system 在首位时 `UseSingleSummary=false` 退化

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| `LocateSummarizationBoundary` 从下标 0 扫描，遇到第一条**没有** `__summary__` 的消息就返回 | `ChatHistoryReducerExtensions.cs:64-77` | 若 `chatHistory[0]` 是 system（第一次压缩后，组装会把 system 放到首位），边界恒为 0 |
| 因此 `insertionPoint = 0`，`!UseSingleSummary` 的"保留旧摘要"分支永不执行 | `:93` + `:142`（`if (insertionPoint > 0 && !this.UseSingleSummary)`） | 旧摘要会被并入"待摘要区间"（起点为 `insertionPoint=0`），随后被新摘要替代 |
| 结果：有 system 消息时，`UseSingleSummary=false` 实际表现为"单摘要" | 上述两条的组合 | 【I】配置语义与实现不一致；.NET 单测的多摘要用例（`ChatHistorySummarizationReducerTests.cs:202-229`）恰好**没有 system 消息**，所以未覆盖 |
| 同时，摘要输入会包含 system 消息（起点 0） | `:107-111` | 【I】摘要模型会看到原始 system prompt，可能把"角色设定"写进摘要 |

对照 Python：它显式补偿了这一情形（`chat_history_summarization_reducer.py:107-109`：`if not use_single_summary and system_message_index == 0: insertion_point = 1 + locate_summarization_boundary(history[1:])`），并有专门测试断言 `[system, 旧摘要, 新摘要, ...]` 且旧摘要**不**进入摘要输入（`test_chat_history_summarization_reducer.py:317-358`）。这是两套官方实现最明显的行为分歧之一。

### 5.5 异常回退

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| `try` 只包住"构造请求 + 调用模型 + 组装" | `:113-129` | 组装期异常也会被同一条 catch 捕获 |
| `FailOnError=true`（默认）原样抛出 | `:125-128`：`if (this.FailOnError) { throw; }` | 调用方需自行决定"这轮是否继续" |
| `FailOnError=false` 静默返回 `null` | `:123-129`：catch 后 `truncatedHistory` 仍为 null → `:132 return truncatedHistory;` | 历史**完全不变**，不会出现"删了一半" |
| 测试固定了这两种行为 | `ChatHistorySummarizationReducerTests.cs:132-143`（silent → `Assert.Null`）、`:150-159`（throw → `Assert.ThrowsAsync<HttpOperationException>`） | — |
| 没有"摘要为空/空白"的校验 | `:117-118` 拿到结果就插入 | 【I】模型返回空内容时会插入一条空摘要消息，并把原区间删掉——这是最危险的静默失败 |
| 没有"没有可摘要内容"的短路 | `:104-111` 直接构造请求 | 【I】极端情况下会把"只有 instructions"的请求发给模型 |

Python 的对应处理更保守：`if not messages_to_summarize: return None`（`chat_history_summarization_reducer.py:144-146`）、`if not summary_msg: return None`（`:152-153`）、异常时 `raise ChatHistoryReducerException(...)`（`:175-178`）。

---

## 6. Python 实现：同一策略，不同所有权

### 6.1 类结构与触发点

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| reducer **继承 `ChatHistory`**，因此可以当 history 直接传给任何 API | `chat_history_reducer.py:14-16`：`@experimental class ChatHistoryReducer(ChatHistory, ABC)` | 策略与状态合一 |
| 三个字段：`target_count`、`threshold_count=0`、`auto_reduce=False` | `:18-23` | `auto_reduce` 默认关闭 |
| `reduce()` 是抽象方法，返回 `Self \| None` | `:25-32` | 返回 `self` 表示"已压缩" |
| `auto_reduce=True` 时，`add_message_async` 在追加后立刻 `await self.reduce()` | `:34-57`（`self.messages.append(message)` → `if self.auto_reduce: await self.reduce()`） | 触发粒度是"每加一条"，不是"每轮" |
| agent 侧还有第二处触发：每次 `get_response` 前 `await thread.reduce()` | `python/semantic_kernel/agents/chat_completion/chat_completion_agent.py:316-317`（另见 `:379`、`:437`） | 即使 `auto_reduce=False`，只要 thread 的 history 是 reducer，也会在调用模型前压一次 |
| 线程的 `reduce()` 只在 history 是 reducer 时生效 | `chat_completion_agent.py:114-116` | 普通 `ChatHistory` 不会被压 |
| 群聊有显式 `reduce_history()`：压缩 → `deepcopy` → `reset()` 通道 → 重新灌入 | `agent_group_chat.py:215-228` | 压缩会重建通道状态（见 7.2） |

**测试证明触发粒度**：`python/tests/unit/agents/chat_completion/test_chat_completion_agent.py:525-553`，`target_count=2, threshold_count=0, auto_reduce=True`，连加 5 条后传给模型的 user 消息只剩 `["Message 3", "Message 4"]`。

### 6.2 Python 截断：system/developer 与"只在必要时调整"

| 结论 | 证据 |
| --- | --- |
| 触发：`len <= target + threshold` → `None` | `chat_history_truncation_reducer.py:39-41` |
| 保留第一条 **SYSTEM 或 DEVELOPER** | `:45-52`（`next((i for i, msg in enumerate(history) if msg.role in (AuthorRole.SYSTEM, AuthorRole.DEVELOPER)), -1)`） |
| 只有当 system 会被截掉时才扣减 target | `:57-59`：`system_would_be_truncated = system_message is not None and system_message_index < len(history) - self.target_count` |
| 切点由共享工具函数计算 | `:61-66` |
| 取尾部切片，必要时**用引用相等**补回 system | `:74`、`:78-79`：`if system_message is not None and all(msg is not system_message for msg in truncated_list): truncated_list = [system_message, *truncated_list]` |
| 原地替换 `self.messages` 并返回 `self` | `:81-82` |

> 注意：这里用**引用相等**（`is`）而不是值相等来判断"system 是否已在结果里"，代码注释写的是 `Use identity comparison (is) to avoid false matches from value-equal messages`。.NET 的 `Extract` 没有对应判断，因此 Python 在"system 落在保留区"这一情形下更稳。

### 6.3 Python 的工具配对：闭包算法

`chat_history_reducer_utils.py` 的 `locate_safe_reduction_index`（`:63-176`）可以拆成六步：

| 层 | 作用 | 证据 |
| --- | --- | --- |
| 1. 系统消息扣减 | `T' = T - 1`；若 `T' <= 0` 直接返回 `len(history)`（只留 system） | `:94-105` |
| 2. 触发判断 | `threshold_index = N - H - T'`；`<= offset` 则 `None` | `:107-110` |
| 3. 相邻回退 | 从 `N - T'` 往前退，跳过连续的 call/result 消息；遇到 system/developer 或普通消息停 | `:112-128` |
| 4. 用户窗口 | 在 `[threshold_index, candidate]` 内找最近的 `USER` 消息作为切点 | `:133-138` |
| 5. **id 闭包** | 建 `(call_index, result_index)` 对（`get_call_result_pairs`），用后缀最小 call 下标保证"保留区里的 result 一定带着它的 call" | `:19-44`、`:143-147` |
| 6. 不动点迭代 | 相邻回退与闭包交替执行，直到不再移动；闭包要求的 call 落在 offset 之前 → 返回 `None`（放弃压缩） | `:153-176`（`:172-173` 即"做不到就不压"） |

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 配对识别基于 `item.id`，同 id 只配一次 | `:24-42`（`call_ids_seen`、配对后 `del call_ids_seen[call_id]`） | 重复 id 的异常数据只会配第一对 |
| 纯文本 TOOL 消息也被视为工具内容 | `:275-284`（`if msg.role == AuthorRole.TOOL: return True`） | 覆盖"tool 消息只有文本、没有 FunctionResultContent"的供应商差异 |
| 抽取区间时**无条件跳过 system/developer** | `:228-231` | 摘要输入里不会出现 system prompt（与 .NET 相反） |
| `preserve_pairs=True` 时 call/result 同留同弃 | `:207-265` | 用于"摘要里要不要包含工具内容" |

测试把这些不变式固定下来：

- 非相邻 call/result：`test_chat_history_truncation_pair_invariant.py:39-62`（`assert _has_call(result.messages, "call-2")`）
- 一个 assistant 消息里多个 call：`:84-112`
- 阈值窗口选中 user 边界仍保持配对：`:129-146`
- 链式非相邻配对：`:148-167`
- 闭包跨过 offset 时拒绝压缩：`:170-188`
- 配对安全时 system 仍在首位：`:190-201`
- 纯文本 TOOL 消息：`test_chat_history_truncation_tool_block_closure.py:25-56`
- 多轮闭包需要多次迭代：`:58-86`（`assert idx == 1`）

### 6.4 Python 摘要：更完整的开关

| 结论 | 证据 |
| --- | --- |
| `include_function_content_in_summary` 默认 False | `chat_history_summarization_reducer.py:77-79` |
| 摘要输入：`extract_range(start=0 or insertion_point, end=cut, filter=... , preserve_pairs=include_function)` | `:136-142` |
| system/developer 在 `extract_range` 里被无条件跳过 | `chat_history_reducer_utils.py:228-231` |
| 摘要消息 metadata 用**合并**而非替换 | `:156`：`summary_msg.metadata[SUMMARY_METADATA_KEY] = True`（pydantic dict 赋值） |
| 组装：旧摘要（!single）→ 新摘要 → 尾部，最后按引用补 system | `:159-171` |
| 指令消息的 role 可配 | `:187-192`：`role=getattr(execution_settings, "instruction_role", AuthorRole.SYSTEM)` |
| 失败：`ChatHistoryReducerException` 或 `None` | `:175-179` |
| 多摘要 + system 的累积有专门测试 | `test_chat_history_summarization_reducer.py:317-358` |

---

## 7. 五个专题

### 7.1 截断 vs 摘要：同一套切点，不同的"被切内容处理"

两套 reducer 共用 `LocateSafeReductionIndex`（.NET）/ `locate_safe_reduction_index`（Python），差别只在"切掉的那段怎么办"。这是 SK 在抽象上最值得学的一点：**切点选择是策略中立的**。

| 维度 | 截断（Truncation） | 摘要（Summarization） |
| --- | --- | --- |
| 被切内容的归宿 | 直接丢弃 | 交给模型压成一条消息 |
| 确定性 | 纯函数，同一输入必得同一输出 | 依赖模型采样，不可复现 |
| 额外成本 | 0 次模型调用 | 每轮 1 次模型调用（tokens + 延迟 + 失败面） |
| 信息保留 | 只留最近窗口，旧事实不可追溯 | 保留大意，但细节（尤其工具输出）被丢弃 |
| 状态增量 | 无 | 历史里多一条 `__summary__` 消息；`UseSingleSummary=false` 时持续增长 |
| 失败模式 | 基本无（除非切点算错导致工具孤儿） | 模型报错 / 返回空 / 摘要失真 / 重复摘要 |
| 工具内容 | 尾部原样保留，切点避让 | .NET **总是过滤掉**；Python 默认过滤，可选保留并保持配对 |
| 幂等性 | 再压一次结果稳定（测试 `VerifyChatHistoryRereducedAsync`） | 再压一次会"摘要的摘要"，信息二次损失（同一测试只验证了条数） |
| 适用 | 短会话、事实密度低、预算硬 | 长会话、需要跨窗口记忆、可接受一次额外采样 |

证据：截断/摘要的主流程分别在 `ChatHistoryTruncationReducer.cs:42-58` 与 `ChatHistorySummarizationReducer.cs:88-132`；两者调用同一个 `LocateSafeReductionIndex`（`:47` / `:96-100`）；"摘要的摘要"由 `UseSingleSummary` 的语义决定（`:109`、`:142-148`），Python 有专门测试 `test_chat_history_summarization_reducer.py:317-358`。

【I】工程建议：不要二选一。常见组合是"先摘要、再截断兜底"——摘要负责保留语义，截断负责硬上限（防止摘要本身把窗口撑爆）。SK 没有内置这个组合，需要应用层串两个 reducer（先把 Summarization 结果喂给 Truncation）。

### 7.2 状态所有权：谁持有历史，谁持有摘要，谁负责替换

| 场景 | 历史持有者 | reducer 角色 | 谁执行替换 | 证据 |
| --- | --- | --- | --- | --- |
| 直接调用 chat completion | 应用代码 | 无状态策略 | 应用（`chatHistory = new ChatHistory(reduced)`） | 文档 `chat-history.md:491-495` |
| .NET Agent（AgentChat） | `ChatHistoryChannel._history` | agent 的属性 | 通道在每次 invoke 前 `ReduceInPlaceAsync` | `ChatHistoryChannel.cs:31`、`:43-44`、`:102`；`ChatHistoryAgent.cs:68-69` |
| .NET 选择/终止策略 | 传入的只读 history | 策略的属性 | 不替换，只用于渲染 prompt | `KernelFunctionSelectionStrategy.cs:82-83`；`KernelFunctionTerminationStrategy.cs:77-78` |
| Python 线程 | `ChatHistoryAgentThread._chat_history`（就是 reducer 本身） | 策略即状态 | `reduce()` 改自己 | `chat_history_reducer.py:14-16`；`chat_completion_agent.py:316-317` |
| Python 群聊 | `AgentGroupChat.history` | 策略即状态 | `reduce_history()`：压缩 → `deepcopy` → `reset()` → `extend` | `agent_group_chat.py:215-228` |

关键结论：

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| 摘要**不是**旁路状态，而是历史里的一条消息 | `ChatHistorySummarizationReducer.cs:118`（metadata）、`:150-153`（插入）；Python `:156`、`:167` | 【I】只要持久化层保存整段历史（含 metadata），刷新/回放后摘要边界自然恢复；若持久化层把消息"规范化"成 `{role, content}`，`__summary__` 会丢，下一次压缩会把摘要当普通消息再摘要 |
| 压缩配置是"通道身份"的一部分 | `ChatHistoryAgent.cs:73-86`：`GetChannelKeys` 依次 yield 通道类型、`HistoryReducer.GetType().FullName`、`GetHashCode()`；注释 `Agents with different reducers shall not share the same channel.` | 【I】多 agent 共享对话时，"用不同 reducer 的两个 agent"会各自拿到独立历史——这是防止一套参数污染另一套；反过来，改配置等于换通道 |
| 群聊压缩后要重建通道 | `agent_group_chat.py:222-227`：`reduced_history = deepcopy(reducer.messages); await self.reset(); self.history.extend(reduced_history)` | 【I】压缩改变了"历史长度/身份"，任何按位置缓存的下游状态（通道、索引、UI 指针）都必须重建；否则会出现"历史变了但通道还拿着旧副本" |
| 【I】.NET 的 reducer 可共享给多个会话（无状态） | 类字段只有 `_service`/`_targetCount`/`_thresholdCount`（`ChatHistorySummarizationReducer.cs:176-178`） | 但 `IChatCompletionService` 本身要支持并发 |
| Python 的 reducer 不能跨会话共享 | 它**就是**一段历史（`ChatHistory` 子类） | 【I】把它同时塞给两个 thread 会互相覆盖 messages |

### 7.3 工具配对：从"避让"到"闭包"

| 能力 | .NET | Python |
| --- | --- | --- |
| 切点不落在 call/result 消息上 | ✅ 往前退（`ChatHistoryReducerExtensions.cs:121-130`） | ✅ 相邻回退（`chat_history_reducer_utils.py:112-128`） |
| 多 call 连续块的整块跳过 | ✅（连续退） | ✅（连续退） |
| 纯文本 `TOOL` 消息识别 | ❌ 只看 `Items` 类型 | ✅ `role == TOOL` 直接视为工具内容（`:275-284`） |
| 非相邻 call/result 的 id 闭包 | ❌ | ✅ 后缀最小 call 下标（`:143-147`）+ 不动点（`:153-176`） |
| 闭包无法满足时放弃压缩 | ❌（照切） | ✅ `return None`（`:172-173`） |
| 摘要输入里保留工具内容 | ❌ 恒定过滤（`ChatHistorySummarizationReducer.cs:111`） | ✅ `include_function_content_in_summary` + `preserve_pairs`（`:136-142`） |
| 测试覆盖 | 仅"切点避开 function 消息"的类型级用例 | 8 个配对不变式用例 + 2 个工具块闭包用例（见 6.3） |

【I】为什么这个差异重要：OpenAI/Anthropic 一类接口对 `tool_result` 与 `tool_call` 的配对是**强校验**。一旦保留区里出现"只有 result 没有 call"，常见结果是 400（`tool_call_id` 未找到）或模型把结果当普通文本。SK .NET 的"避让"只覆盖"切点正好压在工具消息上"，覆盖不了"call 在切点前、result 在切点后"这种结构性错位。

【I】另一面：把工具内容排除在摘要之外（.NET 恒定、Python 默认）意味着"工具查到的事实"在压缩后彻底消失。对以工具为主的 agent（工单查询、配置读取），这不是可接受的默认值——要么打开 Python 的 `include_function_content_in_summary`，要么在摘要 prompt 里要求"保留工具返回的关键结论"。

### 7.4 线程安全

| 结论 | 证据 | 推断 / 边界 |
| --- | --- | --- |
| reducer 本身无状态，可并发调用 | .NET 字段全为 readonly 配置 + service（`ChatHistoryTruncationReducer.cs:72-73`、`ChatHistorySummarizationReducer.cs:176-178`） | 并发安全边界取决于 `IChatCompletionService` |
| `ChatHistory` 无锁 | `ChatHistory.cs:16-25`（`List<ChatMessageContent>` 包装） | 并发读 + 压缩会互相踩 |
| `ReduceInPlaceAsync` 非原子 | `ChatHistoryExtensions.cs:42-44`：`ChatMessageContent[] reduced = reducedHistory.ToArray(); chatHistory.Clear(); chatHistory.AddRange(reduced);` | 【I】清空与重填之间的窗口里，任何读者（另一个 agent、SSE 序列化、UI 快照）都可能看到**空历史**或半段历史 |
| 惰性结果按索引读活列表 | `ChatHistoryReducerExtensions.cs:47-55`（`for (index = startIndex; index <= finalIndex; ++index) yield return chatHistory[index];`） | 【I】不触发 `List` 版本检查 → 源列表并发追加时会产出"新旧混合"的快照，而不是抛 `InvalidOperationException` |
| AgentChat 明确拒绝并发 | `AgentChat.cs:18-21`：`<remarks><see cref="AgentChat" /> instances don't support concurrent invocation and will throw an exception if concurrent activity is attempted for any public method.</remarks>`；`:44` `IsActive => Interlocked.CompareExchange(...)` | 这是"用契约回避锁"，不是"实现了线程安全" |
| Python 的触发点在 `await` 之前/之后都有副作用 | `chat_history_reducer.py:44-47`：`self.messages.append(message)` 然后 `await self.reduce()`；`reduce()` 内部 `await service...` 后才 `self.messages = new_history` | 【I】两个协程同时 `add_message_async`：可能都基于同一窗口发摘要请求，后写覆盖先写，导致出现两条摘要、或一条摘要覆盖掉另一条的尾部；`reduce()` 等待模型期间被 append 的新消息会落在 `history[truncation_index:]` 里被保留（`history` 与 `self.messages` 是同一个 list），但不会被计入摘要，因此"摘要覆盖范围"与"实际窗口"可能不一致 |
| Python 的 `reduce()` 用整体赋值替换列表 | `chat_history_truncation_reducer.py:81`、`chat_history_summarization_reducer.py:171` | 【I】读方若持有旧列表引用，会看到"压缩没发生"；这是另一种不一致 |

【I】对本项目的直接结论：**每会话单写者 + 快照压缩 + 原子替换引用**。不要在共享 `List` 上做 `clear()+addAll()`；应"读一份不可变快照 → 算新列表 → CAS/替换引用"，并让 SSE 序列化也读同一份快照。

### 7.5 `singleTurn` / `auto_reduce` 术语核对

| 术语 | 是否存在 | 实际语义 | 证据 |
| --- | --- | --- | --- |
| `singleTurn` / `single_turn` / `SingleTurn` | **不存在**（全仓 grep 无 reducer 相关命中） | — | 全仓搜索仅命中 Gemini 的 "single turn requests must end with user role"（`dotnet/src/Connectors/Connectors.Google/Core/Gemini/Models/GeminiRequest.cs:133`）与群聊 `invoke_single_turn`（`agent_group_chat.py:87-104`） |
| `UseSingleSummary` / `use_single_summary` | ✅ .NET & Python | "摘要只保留一条"还是"每轮追加一条" | `ChatHistorySummarizationReducer.cs:57-64`；Python `:75` |
| `auto_reduce` | ✅ 仅 Python | 每次 `add_message_async` 后自动 `reduce()` | `chat_history_reducer.py:20-23`、`:44-57` |
| .NET 的"自动" | ✅ 但是"每次 invoke"而非"每次 add" | AgentChat 通道在调用模型前就地压缩 | `ChatHistoryChannel.cs:43-44`、`:102` |
| `invoke_single_turn` | ✅ 但无关压缩 | 群聊里"只让某个 agent 说一轮" | `agent_group_chat.py:87-104` |

【I】如果需求文档写的是"`singleTurn` 模式"，最可能的两种本意是：(a) 只要一条滚动摘要（= `UseSingleSummary=true`）；(b) 单轮对话不保留历史（= 每轮清空）。二者实现完全不同，必须先澄清再落地。

---

## 8. 对本项目的可借鉴点

> 本项目 = Spring Boot(JDK21, H2) + Vue3 的 agent 向导，SSE 推送；上下文压缩需要与"刷新恢复/transcript 一致性"共存。以下每条标注依据与性质。

### 8.1 正面（值得借鉴）

| # | 借鉴点 | 依据 | 性质 |
| --- | --- | --- | --- |
| 1 | **把"切点选择"抽成纯函数**，截断/摘要只决定"被切段落怎么处理" | SK 两套 reducer 共用 `LocateSafeReductionIndex`（`ChatHistoryReducerExtensions.cs:100-149`；Python `chat_history_reducer_utils.py:63-176`） | 证据 + 推断（Java 可直接移植为 `CutPointPolicy`） |
| 2 | **双参数触发（目标 + 阈值）**，避免每加一条就压；阈值同时充当"user 边界扫描窗口" | `ChatHistoryTruncationReducer.cs:26-30` 注释明确建议给 threshold；`:47` 把 threshold 传给切点函数 | 证据 |
| 3 | **`null` = 未压缩**，调用方据此决定是否替换 | `IChatHistoryReducer.cs:19-20`；`ChatHistoryExtensions.cs:36-39` | 证据 |
| 4 | **摘要作为带 `__summary__` 标记的消息放进历史**，而不是旁路表 | `ChatHistorySummarizationReducer.cs:25`、`:118`、`:150-153` | 证据 + 推断（我们的持久化必须保留 metadata） |
| 5 | **工具配对按 call id 闭包，并在无法满足时放弃压缩** | Python `chat_history_reducer_utils.py:143-176` | 证据 + 推断（直接对应我们"工具结果必须带调用"的约束） |
| 6 | **agent 场景下 system/instructions 不进入可压缩历史** | .NET agent 每轮把 Instructions 重新前置到新 `ChatHistory`（`ChatCompletionAgent.cs:305-328`） | 证据 + 推断（这样压缩永远不会吃掉 system prompt，也不占 target 配额） |
| 7 | **失败保留原文，不半替换** | `FailOnError=false` → 返回 null（`ChatHistorySummarizationReducer.cs:123-129`）；Python `fail_on_error=False` → `None`（`:175-179`） | 证据 |
| 8 | **压缩后重建下游状态** | 群聊 `reduce_history()` 的 `reset()` + `extend`（`agent_group_chat.py:215-228`） | 证据 + 推断（我们压缩后要重置 SSE 游标/快照缓存） |
| 9 | **空摘要视为失败** | Python `if not summary_msg: return None`（`:152-153`）；.NET **没有**该校验 | 证据（Python 有、.NET 无）+ 推断（我们应加） |

### 8.2 反面（不要照搬）

| # | 反例 | 为什么 | 依据 |
| --- | --- | --- | --- |
| 1 | **不要"无条件前置 system"而不去重** | .NET `Extract` 先把 system 吐出来再扫区间，若 system 也在区间内会重复；Python 用 `is` 规避 | `ChatHistoryReducerExtensions.cs:38-41`；`chat_history_truncation_reducer.py:78-79` |
| 2 | **不要只做"切点避让"就宣称工具安全** | .NET 没有 id 闭包，非相邻 call/result 会被拆开 | `ChatHistoryReducerExtensions.cs:121-130`；对照 Python `:143-176` |
| 3 | **不要把 reducer 做成"历史本身"**（Python 风格） | 策略与状态耦合；`add_message_async` 的 append→await→整体赋值窗口在并发下可能写出重复摘要或让后写覆盖先写 | `chat_history_reducer.py:44-57`；`chat_history_truncation_reducer.py:81` |
| 4 | **不要在共享对象上 `clear()+addAll()`** | 非原子，读者会看到空历史 | `ChatHistoryExtensions.cs:42-44` |
| 5 | **不要把 `targetCount` 当精确条数** | 摘要多 1 条、user 边界多 1 条、工具块可能多退几条 | `ChatHistoryReducerExtensionsTests.cs:199-215`；`ChatHistorySummarizationReducerTests.cs:183-200` |
| 6 | **不要整体覆盖摘要消息的 metadata** | .NET `metadata = new Dictionary(...)` 会丢掉服务返回的 usage 等字段 | `ChatHistorySummarizationReducer.cs:118`；对照 Python `:156` 合并 |
| 7 | **不要在多摘要模式下忽略"system 在首位"** | .NET 的 boundary 从 0 扫描，system 在首位时 `insertionPoint=0`，多摘要退化为单摘要 | `ChatHistoryReducerExtensions.cs:64-77` + `ChatHistorySummarizationReducer.cs:142`；Python 显式补偿（`:107-109`） |

### 8.3 落地方案（Java，推断）

```
ContextCompactor (interface)
  Optional<List<Message>> compact(List<Message> snapshot);   // null = 不压缩

CutPointPolicy.compute(snapshot, target, threshold, offset) -> OptionalInt
  // 1) 触发: n - threshold - target <= offset → empty
  // 2) 从 n-target 往前跳过工具块
  // 3) 在 [n-threshold-target, candidate] 内找最近的 USER
  // 4) 按 callId 闭包（call→result、result→call 双向映射 + 不动点）
  // 5) 闭包跨过 offset → empty（放弃）

TruncationCompactor / SummarizationCompactor implements ContextCompactor
  // 摘要路径：摘要结果作为 Message(role=ASSISTANT, meta={compaction:"summary"}) 插回
  // 失败：返回 empty（保留原文），并记录降级事件
```

要点：
- 压缩输入必须是**不可变快照**（`List.copyOf`），压缩结果通过"替换会话的 history 引用"生效，而不是原地 clear。
- 摘要消息的 metadata 用 `Map` 合并（保留 usage/token/时间戳）。
- system prompt 存在会话配置里，压缩时只处理对话消息；渲染 prompt 时再前置（与 `ChatCompletionAgent.SetupAgentChatHistoryAsync` 同构）。
- 压缩后递增一个 `historyVersion`，SSE/前端快照按版本对齐（对应 SK 群聊的 reset 思路）。

---

## 9. 证据 / 推断分栏（承重结论汇总）

| # | 结论 | 证据（路径:行 / URL） | 性质 |
| --- | --- | --- | --- |
| 1 | reducer 返回 null 表示未压缩，且不修改输入 | `IChatHistoryReducer.cs:19-20`；`ChatHistoryExtensions.cs:36-39, 59-63, 76-80` | 【E】 |
| 2 | 触发条件 `N > T + H`（摘要再扣 offset） | `ChatHistoryReducerExtensions.cs:107-116`；`chat_history_truncation_reducer.py:39`；`chat_history_summarization_reducer.py:85` | 【E】 |
| 3 | 截断后条数 = T；摘要后 = T+1（多摘要再 +k） | 单测 `ChatHistoryTruncationReducerTests.cs:109-121, 144-160`；`ChatHistorySummarizationReducerTests.cs:183-200, 202-229, 231-245` | 【E】 |
| 4 | 只保留第一条 system；文档声称"总是保留 system" | `ChatHistoryTruncationReducer.cs:44`；`ChatHistorySummarizationReducer.cs:90`；文档 `chat-history.md:459` | 【E】（文档与代码粒度不同） |
| 5 | .NET 不做工具 id 闭包，只做边界避让 | `ChatHistoryReducerExtensions.cs:121-130`（仅类型判断） | 【E】 |
| 6 | Python 做 id 闭包 + 不动点 + 无法满足则放弃 | `chat_history_reducer_utils.py:19-44, 143-176`（`:172-173` 返回 None） | 【E】 |
| 7 | 摘要 role 由模型决定，身份靠 `__summary__` | `ChatHistorySummarizationReducer.cs:117-118`；mock `:280` 返回 Assistant；`chat_history_summarization_reducer.py:156` | 【E】 |
| 8 | 摘要指令以 System 角色追加在请求末尾；Python 可配 `instruction_role` | `ChatHistorySummarizationReducer.cs:116`；`chat_history_summarization_reducer.py:187-192` | 【E】 |
| 9 | 失败默认抛出；可配置为返回 null（保留原文） | `ChatHistorySummarizationReducer.cs:55, 123-129`；`chat_history_summarization_reducer.py:175-179` | 【E】 |
| 10 | .NET 在 system 位于首位时多摘要模式退化 | `ChatHistoryReducerExtensions.cs:64-77` + `ChatHistorySummarizationReducer.cs:93, 142` | 【E】代码路径 +【I】行为后果（无测试覆盖） |
| 11 | `Extract` 无引用去重，system 可能重复 | `ChatHistoryReducerExtensions.cs:38-41, 47-55`；Python 反向做法 `chat_history_truncation_reducer.py:78-79` | 【E】代码 +【I】触发条件（system 落在保留区） |
| 12 | AgentChat 拒绝并发；通道在 invoke 前就地压缩 | `AgentChat.cs:18-21, 44`；`ChatHistoryChannel.cs:43-44, 102` | 【E】 |
| 13 | Python 的 auto_reduce 在 add 后触发；agent 在 invoke 前再压一次 | `chat_history_reducer.py:44-57`；`chat_completion_agent.py:316-317`；测试 `test_chat_completion_agent.py:525-553` | 【E】 |
| 14 | 压缩配置参与通道身份 | `ChatHistoryAgent.cs:73-86` | 【E】 |
| 15 | `singleTurn` 不存在于本仓库 | 全仓 grep（仅 Gemini 单轮请求与 `invoke_single_turn` 命中） | 【E】 |
| 16 | 空摘要未校验（.NET） | `ChatHistorySummarizationReducer.cs:117-118` 无判空；Python 有 `:152-153` | 【E】+【I】风险 |

---

## 10. NOT_RUN / 限制

1. **没有运行任何测试**：未执行 `dotnet test` 或 `pytest`（本机未准备 .NET/Python 测试环境，且工作盘空间不足，不适合产生构建产物）。所有行为结论来自源码与测试断言，不是运行观察。
2. **浅克隆**：`--depth 1 --filter=blob:none`，无法 `git log`/`git blame` 追溯某段逻辑的引入原因；`git describe --tags` 失败，**不声称该 commit 在上游无 tag**。版本只能以 `VersionPrefix 1.83.0` / `__version__ 1.48.0` 作锚点。
3. **Learn 文档与 main 代码存在版本差**：Learn 的 .NET API 页标注 `Microsoft.SemanticKernel.Core v1.45.0`，本报告读的是 main（1.83.0 开发线）。若两者在某参数上不一致，以源码为准，并在正文标注。
4. **未审计 Java 实现**（`java/`）与该主题相关的部分；也未审计 `Experimental` 的 Assistants/OpenAI Responses 各自的 reducer 适配。
5. **未验证 provider 兼容性**：把摘要指令以 System 角色追加在**请求末尾**（.NET 做法）在部分供应商/模型上可能被拒绝或降权；`instruction_role` 只是 Python 的逃生口，.NET 没有对应开关。未实测。
6. **未验证并发行为**：线程安全一节全部基于代码结构与容器语义推演，未做压测或竞态复现。
7. **未验证多模态/token 计数**：`ChatHistoryMaxTokensReducer` 依赖 `Metadata["TokenCount"]`，该字段由谁写入、是否覆盖图片/工具内容，未追查。
8. **未验证持久化/序列化**：`__summary__` metadata 在 SK 自己的序列化（`AgentChatSerializer`）与第三方存储中的保留情况未逐项核对；正文相关结论标为【I】。
9. **未覆盖"摘要触发工具调用"的模型行为**：摘要请求是普通 chat completion，模型若返回 tool call 而非文本，两套实现都未显式处理（.NET 直接取 content；Python 取第一条 message）。未实测。
