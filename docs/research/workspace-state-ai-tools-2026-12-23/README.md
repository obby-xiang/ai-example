# 工作区状态与 AI 工具执行位置调研

- `summary.md`：本次所查官方方案对比、共同边界、当前项目适配建议。
- `raw-agui-copilotkit.md`：AG-UI 1.0 与 CopilotKit 官方证据。
- `raw-vercel-ai-sdk.md`：Vercel AI SDK 服务端/客户端工具与消息同步证据。
- `raw-langgraph-openai.md`：LangGraph/LangChain、OpenAI、Microsoft 官方证据。
- `raw-current-project.md`：当前项目 `get_workspace_state`、上下文中转、Redis 恢复和浏览器瞬时状态证据。

核心结论：按状态权威和执行位置分工，后端保留权威业务事实，前端工具按调用读取浏览器瞬时状态；按 run/请求边界同步最小上下文，不做持续全量镜像。
