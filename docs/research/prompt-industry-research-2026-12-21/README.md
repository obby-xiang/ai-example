# Prompt / Tool Calling 业界官方调研文档包（2026-12-21）

> **本文性质**：只读调研文档包索引。本组文档仅沉淀官方资料事实与该批调研汇总，不含施工方案，不含 `PROMPT-ONLY-PROPOSAL`；未修改生产/测试/配置，未提交。
> **调研日期**：2026-12-21。
> **入库基线**：本目录随 worktree 基线 `71904c74` 入库；汇总引用的项目初步分析基线为 `9fcc6c493d69248f5836c012540eeba908730604`。
> **证据口径**：所有官方能力、提示词建议、源码事实以各报告内引用的官方 URL 与固定 commit 永久链接为准；调研时的访问失败、未覆盖范围与证据边界均保留在原始报告中。调研内容不随代码演进回头修订。

---

## 1. 文件索引

| 文件 | 来源 | 主题 | 大小 |
|---|---|---|---|
| [raw-vercel.md](./raw-vercel.md) | 原始调用报告 `RAW-VERCEL.md` | Vercel AI SDK 官方文档与固定 commit 源码：`instructions`、工具 schema、`toolChoice`/`activeTools`、多步循环控制、工具按需发现、结构化输出、提示词工程建议 | 640 行 / 77,903 字节 |
| [raw-ag-ui.md](./raw-ag-ui.md) | 原始调用报告 `RAW-AG-UI.md` | AG-UI 协议：`RunAgentInput`、`context`、工具定义与最佳实践、工具调用事件、RAG/KB 能力声明边界 | 143 行 / 23,123 字节 |
| [raw-copilot.md](./raw-copilot.md) | 原始调用报告 `RAW-COPILOT.md` | GitHub Copilot / VS Code 官方文档与固定 commit 源码：工具调用循环、上下文结构、custom instructions/prompt files、工具描述与上下文管理建议 | 291 行 / 35,172 字节 |
| [raw-other.md](./raw-other.md) | 原始调用报告 `RAW-OTHER.md` | OpenAI / Anthropic 官方文档与 OpenAI Agents SDK 源码：function calling / tool use 分工、工具定义最佳实践、检索与 KB 使用时机 | 267 行 / 25,634 字节 |
| [summary.md](./summary.md) | 调研汇总 `SUMMARY.md` | 四份报告的跨来源汇总与证据边界（能力事实、提示词建议、KB 调用时机、避免过度调用、对本项目的可用/不可用边界） | 101 行 / 15,737 字节 |

---

## 2. 阅读顺序与引用约定

1. 先读 [summary.md](./summary.md) 获取跨来源汇总与限制条款；
2. 需要核对具体事实、原文摘录、固定 commit、URL 或未覆盖范围时，回到对应 `raw-*.md`；
3. 汇总引用的项目初步分析 `INITIAL-ANALYSIS.md`（基线 `9fcc6c49`）为仓外研究输入，未随本组文档入库，库内不提供链接；
4. 本目录索引只做导航，不复制或改写各报告结论。

---

## 3. 脱敏与链接处理

- 原始报告未包含 API Key、token、密码或私钥等敏感凭证。
- 原 `RAW-VERCEL.md` 中记录工具输出保存位置的本机绝对路径，已改为“会话工具结果目录（仓外临时目录，未随文档入库）”说明；原报告自身路径改为指向本文件 [`raw-vercel.md`](./raw-vercel.md) 的说明；对应条目的工具结果、字符数与内容事实未改。
- 原 `SUMMARY.md` 中对原始报告及仓外输入的引用，已改为本目录相对链接或“仓外研究输入，未随本组文档入库”标注；外部官方 URL 原样保留。
- 其余正文、原文摘录与 URL 保持原样，未对事实作修正或补全。
