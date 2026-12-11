# AI 刷新/恢复业界调研原文索引（2026-12-11）

本目录保存 2026-12-11 一轮业界调研的七份报告原文，供后续方案讨论引用。`01`–`07` 的内容与来源一致（已逐份用 sha256 与来源核对），未改写结论、未删除版本 SHA、官方 URL、证据/推断标注或局限说明。

**唯一的内容调整**：为通过仓库的密钥/本机路径门禁，原文中的本机绝对路径与个人用户名 token 被替换为占位符 —— `<LOCAL_TEMP_DIR>`（本机临时目录）、`<RUNTIME_LOG_DIR>`（仓外运行日志目录）、`<LOCAL_CLONE_DIR>`（本机只读克隆目录）。这是纯路径脱敏，不涉及任何结论或证据；`02`、`03`、`06` 未含此类 token，仍与来源逐字节一致。

> 边界：七份报告均为**只读源码/文档调研**，未运行任何外部产品、未做真实断网/刷新故障验证。各报告内的“限制/NOT_RUN”章节仍然有效。

## 文件与来源

| 文件 | 主题 | 一手版本坐标 | 来源 |
| --- | --- | --- | --- |
| `01-vercel-ai-sdk.md` | Vercel AI SDK：单一消息数组、parts 保序、持久化与 full replay | `vercel/ai` @ `79c87ff7263c3d067cadb7c569d3c21dd70bb15f`（tag `ai@7.1.4` 未校验 SHA） | 仓外 `runtime-logs/industry-recovery-research-20261211/vercel-ai-sdk.md` |
| `02-copilotkit-ag-ui.md` | CopilotKit / AG-UI：`MESSAGES_SNAPSHOT`、事件 replay、interrupt/resume | `CopilotKit/CopilotKit` @ `e314ce042346cc8d8555dc71fd1b13a4d0ea3bbe`；`ag-ui-protocol/ag-ui` @ `e7a89e1d02d1c4986125d56321c8984b70986b08` | 同上目录 `copilotkit-ag-ui.md` |
| `03-langgraph-use-stream.md` | LangGraph `useStream`：values/messages、checkpoint、joinStream | `langchain-ai/langgraphjs` @ `d4a2ca0463e7b5225e84af4050b7e38d3ab4300e`；对照 `vercel/ai` @ `79c87ff` | 同上目录 `langgraph-use-stream.md` |
| `04-openai-chatkit.md` | OpenAI ChatKit：有序 thread items、Done 才落库、刷新重载 thread | `openai/chatkit-js` @ `22613848a656077a408788f028c7727e38d10449`；`openai/chatkit-python` @ `abcac0a99aa22e936f24d14d80ddb630f2c1ee3e` | 探索代理 `agent-y5pdipcg` 的输出日志（见下） |
| `05-chainlit.md` | Chainlit：扁平 step + parentId 折叠、token 不落库、三种恢复之分 | `chainlit/chainlit` tag `2.12.0` / `0565fd0eccb915fce159929598b053ed79f6e0c9` | 探索代理 `agent-j0f79sb9` 的输出日志（见下） |
| `06-assistant-ui.md` | assistant-ui：MessageRepository、history adapter、resume 接线 | `assistant-ui/assistant-ui` @ `14a370f473e6765ca4beba99894ae9915ca6ed1f`（`@assistant-ui/react` 0.15.38） | 仓外 `runtime-logs/industry-recovery-research-20261211/assistant-ui.md` |
| `07-librechat-open-webui.md` | LibreChat / Open WebUI：消息树重建、运行态快照、刷新续接 | LibreChat `0587a819f4e5b535166fdb20699fe8c179679426`；Open WebUI `f8e9e6cef585b4bb83029d717ac4bef47ddb2a28` / `v0.14.0` | 同上目录 `librechat-open-webui.md` |

**关于 `04`、`05` 的来源**：这两份来自只读探索代理的输出日志，代理本身没有写入工具，日志正文明确写着“无法落盘、请主控保存”，并指向仓外 `openai-chatkit.md` / `chainlit.md` 路径；该仓外文件并不存在。本目录保存的是**日志原文**（含该说明），不是“仓外已存在独立报告”的证明。

## 官方仓库 / 文档入口

- Vercel AI SDK：`https://github.com/vercel/ai`；`https://ai-sdk.dev/docs/ai-sdk-ui/chatbot-resume-streams`
- CopilotKit：`https://github.com/CopilotKit/CopilotKit`；AG-UI：`https://github.com/ag-ui-protocol/ag-ui`；`https://docs.ag-ui.com/concepts/events`
- LangGraph：`https://github.com/langchain-ai/langgraphjs`；`https://docs.langchain.com/oss/javascript/langgraph/checkpointers`
- ChatKit：`https://github.com/openai/chatkit-js`、`https://github.com/openai/chatkit-python`；`https://developers.openai.com/api/docs/guides/chatkit`
- Chainlit：`https://github.com/Chainlit/chainlit`；`https://docs.chainlit.io/api-reference/lifecycle-hooks/on-chat-resume`
- assistant-ui：`https://github.com/assistant-ui/assistant-ui`；`https://www.assistant-ui.com/docs/concepts/adapters`
- LibreChat：`https://github.com/LibreChat-AI/LibreChat`；Open WebUI：`https://github.com/open-webui/open-webui`

## 阅读顺序

1. `00-调研总结.md`：跨项目对照、共同原则、本项目 `1796998835172` 实证与后续必须回答的问题。
2. 按需读 `01`–`07`：每份都含“证据/推断分栏”“可借鉴/不可照搬”“限制与未验证”。

## 勘误与维护

- 原文中的行号绑定各自 commit/tag，仓库后续演进会使行号漂移；引用时以“路径 + 方法名 + SHA”为准。
- 若需修订结论，请在本目录新增修订说明或新报告，不要改动这七份原文的结论与证据边界。
