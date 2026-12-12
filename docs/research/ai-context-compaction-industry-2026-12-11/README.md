# AI 上下文压缩业界调研原文索引（2026-12-11）

本目录保存 2026-12-11 一轮“主流 AI 上下文压缩 / 记忆分层 / 事件流压缩”调研的十一份原文与一份归纳，供后续方案讨论引用。`01`–`11` 保留原文的版本坐标、官方 URL、证据/推断标注与限制说明；`00-调研总结.md` 只做归纳，不新增外部事实、不改写原报告结论。

> 证据边界：十一份报告均为**只读源码/文档调研**。未运行 Spring AI、LangChain/LangGraph、OpenAI、Anthropic、Semantic Kernel、LlamaIndex、Letta、Vercel AI SDK、AG-UI、CopilotKit、LibreChat、Open WebUI 的任何实例；未构造真实阈值触发、并发压缩或故障恢复。各报告内的 `NOT_RUN` / 限制章节仍然有效。

## 文件与来源

| 文件 | 主题 | 一手版本坐标 | 来源 |
| --- | --- | --- | --- |
| `01-spring-ai-vercel.md` | Spring AI ChatMemory / Session Memory 与 Vercel AI SDK `prepareStep` / `pruneMessages` | Spring AI tag `v2.1.0`，main `f6433606e9d6459e409f9300497411d17c94dd87`；Vercel `ai@7.0.0-beta.182`（另见 6.0.105）；本项目固定 Spring AI 1.1.7 | 探索代理 `agent-kicxs3ct` 的输出日志（见下） |
| `02-langchain-langgraph.md` | LangChain `SummarizationMiddleware`、`trim_messages`、LangGraph checkpoint | `langchain` master `8026ff076cee81e111c2deea4ab9e20d5c254fa7`（1.6.0）；`langgraph` main `bc56b63c56c1138c2e0c27620737eb2cc645306e`（1.3.0）；`langchainjs` main `f8879c4b43152a82ca5282306b19df1b84b3dd65`（1.6.8） | 探索代理 `agent-64om6l0j` 的输出日志（见下） |
| `03-openai.md` | OpenAI Responses / Agents SDK：conversation state、truncation、compaction、session | `openai-python` v3.66.0；`openai-agents-python` v0.27.0；`openai-agents-js` v0.23.2 | 探索代理 `agent-yvrl4pl3` 的输出日志（见下） |
| `04-anthropic.md` | Anthropic context editing、threshold/client compaction、thinking 与 memory tool | `anthropic-sdk-python` v1.10.0（`6c3e94b1…`）；`anthropic-sdk-typescript` 1.6.0（`590e9494…`）；文档抓取 2026-12-11 | 仓外 `<RUNTIME_LOG_DIR>/context-compaction-research-20261211/anthropic.md` |
| `05-semantic-kernel.md` | Semantic Kernel `ChatHistoryReducer`：截断、摘要、工具配对 | `microsoft/semantic-kernel` main，.NET `VersionPrefix 1.83.0` / Python `1.48.0` | 同上 `semantic-kernel.md` |
| `06-llamaindex.md` | LlamaIndex 旧 `ChatMemoryBuffer` / `ChatSummaryMemoryBuffer` 与新 `Memory` | `run-llama/llama_index` @ `abf5e30743f8c2c46fce69c9a935091e10423fb9`；release `v0.14.26` | 同上 `llamaindex.md` |
| `07-letta.md` | Letta（MemGPT）分层记忆、sliding window、summary 写点、工具/HITL | `letta-ai/letta-code` @ `c00e3e6a51b7b095419c31a1104a972bfbcd8695`；`letta` tag `0.16.8`（`1131535…`），V1 在 `archive` | 同上 `letta.md` |
| `08-vercel-ai-sdk-compaction.md` | Vercel AI SDK Core Compaction helpers 与 provider native compaction | `vercel/ai` main `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`；npm `ai@7.1.4` | 同上 `08-vercel-ai-sdk-compaction.md` |
| `09-ag-ui-event-compaction.md` | AG-UI `compactEvents`：槽位模型、`MESSAGES_SNAPSHOT` 屏障、state 折叠 | `@ag-ui/client` 1.0.5（与 main 一致）；对照 1.0.2 | 同上 `09-ag-ui-event-compaction.md` |
| `10-copilotkit-context-layers.md` | CopilotKit / Intelligence：事件 replay、用户历史、框架责任边界 | CopilotKit tag `v1.92.0`；AG-UI `@ag-ui/client` 1.0.5 | 同上 `10-copilotkit-context-layers.md` |
| `11-librechat-open-webui-context.md` | LibreChat 与 Open WebUI：预算、裁剪、摘要、checkpoint、多实例 | LibreChat `0587a819f4e5b535166fdb20699fe8c179679426`（SDK 4.2.27）；Open WebUI `v0.14.0` / `f8e9e6ce…` | 同上 `11-librechat-open-webui-context.md` |

## 关于 `01`–`03` 的来源

这三份对应的仓外 `spring-ai-vercel.md`、`langchain-langgraph.md`、`openai.md` **在调研结束时并不存在**（其中 `01` 指定文件从未落盘，`02`/`03` 只有代理输出日志）。三个探索代理都明确写明“只读角色、无 Write/Edit 工具，无法在指定路径创建 md 文件”，并在日志正文前给出目标路径。本目录保存的是**日志原文**（含该落盘说明），不是“仓外已存在独立报告”的证明。

`11-librechat-open-webui-context.md` 来自一次被用户停止的卡住进程；停止前正文已完整（407 行），本目录保存的是完整原文，未重跑。

## 落盘保真与路径脱敏

- 原文落盘以**逐字节复制**为基础并逐份核对 `sha256`，避免 400KB 级正文二次转录产生偏差；随后用 `Read` 复核，仅用 `Edit` 替换本机绝对路径并清理 3 处纯空白（`05`/`11` 各 1 处行尾空白、`07` 末尾空行）。未用脚本改写正文、未改动结论。
- 为通过仓库的本机路径门禁，原文中的本机绝对路径与个人用户名 token 被替换为占位符：`<RUNTIME_LOG_DIR>`（仓外运行日志目录）、`<LOCAL_TEMP_DIR>`（本机临时目录）、`<LOCAL_CLONE_DIR>`（本机只读克隆目录）。
- 发生替换的文件：`01`、`02`、`03`（目标路径 2 处）、`05`（克隆路径）、`07`（快照路径 2 处）、`09`（临时目录 3 处）、`11`（克隆路径 1 行 2 处）。`04`、`06`、`08`、`10` 未含此类 token，与来源逐字节一致。
- 脱敏只替换路径字面量，不改变“谁在什么版本上观察到了什么”的结论；行号仍绑定各报告声明的 commit/tag。

## 阅读顺序

1. `00-调研总结.md`：术语分层、十二个对象的横向对照、共同原则与失败模式、对本项目的可借鉴/不可照搬、未验证边界。
2. 按需读 `01`–`11`：每份都含“证据/推断分栏”“可借鉴/不可照搬”“限制与未验证”。

## 官方入口（汇总）

- Spring AI：<https://docs.spring.io/spring-ai/reference/api/session/compaction.html>；<https://docs.spring.io/spring-ai/reference/api/chat-memory.html>
- Vercel AI SDK：<https://ai-sdk.dev/docs/ai-sdk-core/compaction>；<https://ai-sdk.dev/docs/agents/loop-control>
- LangChain / LangGraph：<https://docs.langchain.com/oss/python/langchain/context-engineering>；<https://docs.langchain.com/oss/python/langgraph/checkpointers>
- OpenAI：<https://developers.openai.com/api/docs/guides/compaction>；<https://developers.openai.com/api/docs/guides/prompt-caching>
- Anthropic：<https://platform.claude.com/docs/en/build-with-claude/context-editing>；<https://platform.claude.com/docs/en/build-with-claude/compaction-threshold>
- Semantic Kernel：<https://learn.microsoft.com/semantic-kernel/concepts/ai-services/chat-completion/chat-history>
- LlamaIndex：<https://docs.llamaindex.ai/en/stable/module_guides/deploying/agents/memory/>
- Letta：<https://docs.letta.com/v1-sdk/messages/compaction/>；<https://docs.letta.com/concepts/memfs/>
- AG-UI：<https://docs.ag-ui.com/sdk/js/client/compaction>；<https://docs.ag-ui.com/concepts/events>
- CopilotKit：<https://docs.copilotkit.ai/intelligence/overview>；<https://docs.copilotkit.ai/AG-UI-Streams>
- LibreChat：<https://www.librechat.ai/docs/configuration/librechat_yaml/object_structure/summarization>
- Open WebUI：<https://docs.openwebui.com/>

## 勘误与维护

- 原文行号绑定各自 commit/tag，仓库后续演进会使行号漂移；引用时以“路径 + 方法名 + SHA/tag”为准。
- 若需修订结论，请在本目录新增修订说明或新报告，不要改动这十一份原文的结论与证据边界。
- 本目录是调研材料，不是已批准的施工方案；任何落地选择必须在对应规格/方案评审中单独决定。
