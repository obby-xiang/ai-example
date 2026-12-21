# 空值修复 A2–A8/A10 交付摘要（2026-12-21）

## 范围

依据经独立终审 APPROVED 的 `RUNTIME-K31-FINAL.md`，仅提交当前 6 个生产文件、6 个测试文件、v4 规范审查记录及本交付摘要，不夹带 A1/A9、条件摘要或其它修改。已集成 `origin/main` `427acf2e`，保留配置空值修复（`CreateTaskReferenceResolver`/`ConfigDataService`/`ExportJobRunner`/`PrecheckReferenceIndexService`）、公共计税单元编码提示词更新及测试执行规则更新。

- 生产：
  - `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
  - `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java`
  - `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
  - `backend/src/main/java/com/example/configmgr/ai/memory/MessageJsonCodec.java`
  - `backend/src/main/java/com/example/configmgr/ai/tool/AiContext.java`
  - `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- 测试：
  - `backend/src/test/java/com/example/configmgr/ai/gate/SpToolCallingManagerInvalidToolCallTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/run/RunStorePendingDecodeTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/tools/AiToolsCheckJobStatusTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/form/ExportStartFormTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/memory/MessageJsonCodecProtocolTest.java`
  - `backend/src/test/java/com/example/configmgr/ai/tool/AiContextTest.java`
- 记录：`docs/delivery/development-standards-review.json`、本交付摘要

## 功能逻辑变化

1. **A2/A3/A4 当前模型工具调用缺 name/toolCallId**：`newPendings` 与 `executeWithoutSnapshot` 入口先整批校验所有 `AssistantMessage.ToolCall`；任一调用为 null、id 空白或 name 空白则整批失败，不构造/写入 pending、不调用 `kindOf`、不进入确认门/执行器，混合批不部分执行。失败结果不携带无效 `AssistantMessage.ToolCall` 或 `ToolResponseMessage`，仅以普通 `UserMessage` 交付既有 `ToolResultEnvelope.failed(ILLEGAL_ARGUMENT, ...)` 结构化失败文本；合法批行为不变。
2. **A10 `checkJobStatus` 缺 jobId**：在 `jobService.findById` 前校验 null，抛 `CodedIllegalArgumentException(ILLEGAL_ARGUMENT, "jobId is required")`，不访问 repository；正常格式不变。
3. **A5 `RunStore.decodePendings` 历史 pending 坏条目**：反序列化失败、JSON null、name/toolCallId 空白逐条 WARN 跳过；合法条目保持原顺序与 marker/decision 合并。
4. **A6 `MessageJsonCodec.deserializeAll` 空白消息元素**：仅跳过 null/空白字符串并 WARN；非法 JSON 与损坏 type 仍明确失败。
5. **A7 `AiContext.fromMap` 损坏快照类型**：文本字段仅接受 String/null；taskId 仅接受十进制字符串/数学精确整数/null；extra 仅接受 Map/null；非法值抛含字段名的 `IllegalArgumentException`。
6. **A8 `ExportStartForm.prepareLaunch` 快照缺失**：严格路径抛带 runId 的 `IllegalStateException`；非严格路径保持 `NOT_DUE` 且不触碰 preflight；正常路径复用局部快照。

无其它功能逻辑变化。

## 验证摘要

- 定向测试（worktree）：`SpToolCallingManagerInvalidToolCallTest` 6/0（含缺 name/id、空白、混合批、无快照、MessageJsonCodec 往返与真实 OpenAI 请求组装）；`ReasoningReplayRequestTest` 21/0 + `MessageJsonCodecProtocolTest` 8/0；其余相关类批量 47/0；`compile`、`checkstyle:check`（0 violations）、`pmd:check` 均 BUILD SUCCESS。
- `IDEA Reformat Code` 仅针对 worktree 的 6 个生产文件路径调用并返回 `ok`，格式化前后 6 个生产文件 SHA-256 一致、主仓同名文件未被改写；逐 hunk 复核无额外格式变化。
- 既有失败如实保留：`ExportStartFormTest.launchPreflightSkipsBlankText` 与 `SpToolCallingManagerScopeGuardTest`（快照无记录身份的既有测试）不在本批通过声明内。
- 提交后干净 archive 的批量相关类回归、`compile/checkstyle/pmd` 以及 `check-d6-sync --standards`、真实 pre-commit 结果记录于仓外交付报告；不从定向结果外推全量。

## 未执行（NOT_RUN）

未执行后端全量测试或真实服务启动/真实模型/浏览器/Redis/数据库/E2E；未创建或切换分支，未强推，未使用 `--no-verify`。
