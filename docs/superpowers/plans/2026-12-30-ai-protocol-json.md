# AI 协议 JSON 保真与前端契约保持 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复模型协议数据经展示 mapper 改写的问题，同时保持 REST/SSE/Transcript 与前端字段类型、值和布局完全不变。

**Architecture:** 不新增 mapper、类或第二份事实。模型协议及恢复数据复用现有 `ProtocolJson`；展示出口继续使用 `AiJsonUtils`。宿主合成 `taskId` 在 canonical arguments 中保持数值，只在既有前端出口通过 `PendingToolCall.displayArguments()` 做只读字符串投影。

**Tech Stack:** Java 21、Spring AI `ModelOptionsUtils`、Jackson、项目 `ProtocolJson` / `AiJsonUtils`、JUnit/Maven。

**Spec:** 独立审查结论（仓外 `<EVIDENCE>/independent-verdict.md`）及 `taskId` 前端出口取证（仓外 `<EVIDENCE>/taskid-frontend-boundary.md`）。

## Global Constraints

- 实际施工基线为 `6c94f75c686ed95efc322734fab400455e55279c`；不得修改 `AiJsonUtils`、`ObjectMapperCustomizers`、用户 Jackson converter 或任何前端生产文件。
- 模型协议及重新用于模型调用/恢复的数据只使用 `ProtocolJson`；REST/SSE/Transcript/展示和非模型状态继续使用 `AiJsonUtils`。
- 前端 `taskId` 及其他 ID 仍为十进制字符串；SSE `args/summary`、`/runs/current`、`/history` 和 `submittedValues` 的字段结构、类型和值不得变化。
- 不做全局替换；纯展示 reader、KB、配置审计、业务执行持久化不在整改范围。
- 每个实际缺陷先写预期失败的直接测试，再实现；等价规范替换不得制造人工 RED，以现有直接测试、精确等价断言和编译验证。
- Maven 仅使用项目指定 `<IDEA_MAVEN>`，禁止 `clean`；只运行各任务直接相关测试，不全量扩散。
- 不启动服务、不使用 CU、不在分组任务中提交；完成后依次经过独立 DeepSeek、整体 DeepSeek、新 K3.1 Pro 审查及提交门禁。

## Review Focus

- 工具结果 `message` 含首尾空白或纯空白：Task 1 必须验证原文保留及恢复对账。
- 快照 `requestExtraBody/assistantMetadata` 含 `1.2300`、指数、大整数和未知键：Task 2 必须验证 CAS 前后仅 context 改变。
- 工具 arguments 含小数 scale、Long、null：Task 3 必须验证续跑回放保真，且前端仍收到字符串 ID。
- 宿主合成 assistant 经终端 Transcript 重建：Task 3 不得只覆盖普通 SSE，必须覆盖 `/history` 与 `submittedValues`。
- 只读/展示混合数据：Task 5 只改已确认的模型协议 reader，不得把 Transcript/SSE/非模型状态一起替换。

---

### Task 1: 模型工具结果信封保真（C1）

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/ToolResultEnvelope.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolResultEnvelopeTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ToolResultDualChannelContractTest.java`

**Interfaces:**
- Consumes: 现有 `ProtocolJson.READER/WRITER/readTree/treeOf`。
- Produces: `ToolResultEnvelope.fromJson/toJson/toModelJsonWith` 保持现有签名，输入输出字符串值不再经展示规则改写。

- [ ] 在 `ToolResultEnvelopeTest` 增加 `"  result\n"`、纯空白、空串和 target 数值的往返用例，断言 `message/code/outcome/strategy/notice` 原文与 target 值类型保持。
- [ ] 运行 `ToolResultEnvelopeTest` 验证新用例在旧实现 FAIL。
- [ ] 将 `ENVELOPE_READER`、`toJson`、模型侧 writer 和 `readTarget` 改用 `ProtocolJson`；不新增展示 DTO，不改变 SSE 字段。
- [ ] 运行上述两个直接测试类验证 GREEN；Transcript 等价回归仅归 Task 3，记录实际数量、失败和 NOT_RUN。

### Task 2: 挂起快照与工作区 context 保真（C2/N3）

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RunSnapshot.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/ContextBuilder.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/run/RunStoreContextProtocolTest.java`（新建）
- Test: `backend/src/test/java/com/example/configmgr/ai/tool/ContextBuilderTest.java`

**Interfaces:**
- Consumes: 现有 `PROTOCOL_SNAPSHOT_READER`、`ProtocolJson.write/newObjectNode/treeOf`。
- Produces: context CAS 仅替换 `context/contextPresent`；`RunSnapshot.context` 使用字段级协议 serializer/deserializer。

- [ ] 新建快照 CAS 往返用例：冻结 `requestExtraBody=1.2300`、指数、大整数、未知 metadata 键和 JSON null，更新 context 后逐值断言除 context/contextPresent 外不变。
- [ ] 运行 `RunStoreContextProtocolTest` 验证旧实现 FAIL。
- [ ] `suspendedSnapshotAtVersion/contextUpdatedJson` 复用协议 reader/writer；`RunSnapshot.context` 加字段级协议映射；`ContextBuilder.serialize` 改协议 writer。N5 所属的 RunStore 模型恢复证据 reader 一并归口，`RunStore.java:4475-4487` 的非模型顶层校验不动。
- [ ] 运行两个直接测试类并 GREEN；记录对既有快照正常读写与提示词文本的等价证据。

### Task 3: 工具参数、taskId 与前端投影（C3/C4/C5）

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/CreateTaskReferenceResolver.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/RunContextRefresher.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/DefinitionSelectionForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ExportStartForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ImportPrepareForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/PendingToolCall.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/web/AiController.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/history/TranscriptEntries.java`
- Test: `CreateTaskTypeNormalizationTest`、`CreateTaskReferenceResolverTest`、`ToolPreflightServiceTest`、`SpToolCallingManagerPendingArgumentsTest`、`RunContextRefresherTest`、`DefinitionSelectionFormTest`、`ExportStartFormTest`、`ImportPrepareFormTest`、`PendingToolCallTest`、`ResumeReasoningMetadataTest`、`SseChatEmitterFramesTest`、`AiControllerRunsCurrentTest`、`AiControllerHistoryTranscriptTest`、`TranscriptEntriesTest`。

**Interfaces:**
- Consumes: `ProtocolJson` 与现有 `JsonValues.longValueExact`；凡重写模型 arguments/conditions 的树读取，使用由 `ProtocolJson.READER` 派生的 exact-decimal `ObjectReader`：`USE_BIG_DECIMAL_FOR_FLOATS` + `JsonNodeFactory.withExactBigDecimals(true)`，保持现有异常与尾随 token 语义。
- Produces: `PendingToolCall.displayArguments()` 为只读展示投影；`getArguments()` 始终返回 canonical 模型协议原串。`ToolPreflightService.targetOf` 的字符串 taskId 保持不变。

- [ ] 先写直接 RED：arguments 的 `1.2300`/Long/null 在规范化、确认和续跑回放中保真；`PendingToolCall.toolCallId/name/type` 含合法首尾空白时读回原文。
- [ ] 将 create/start_export 参数读写、条件快照和 canonical fingerprint 改用 `ProtocolJson`；POJO/Map 转树必须先由 `ProtocolJson.WRITER` 写出、再由 exact-decimal reader 读树，自由数值 Map 的 typed/untyped 转换同样使用该口径；`bindCreateTaskConditions` 不得再用展示 `JsonNode.toString()` 写回。
- [ ] 三个宿主 Form 使用 `ProtocolJson.WRITER` 输出数值 taskId；`ToolPreflightService.prepareExport/confirmedExportArguments` 的 taskId 写点同步改为数值。
- [ ] 在 `PendingToolCall` 增加 `@JsonIgnore displayArguments()`：仅将根对象数值 taskId 投影为字符串，无效/非对象输入返回原串；解析失败按规范记录英文 WARN + Throwable 且不输出原始 JSON，不得修改 canonical arguments。
- [ ] 所有既有前端出口调用该投影：`PendingToolCall.asMap`、SseChatEmitter 的 `suspended/tool_start/confirm_request/frontend_tool_request`、`AiController.pendingEntry`、`SpToolCallingManager.toolCallViews`、TranscriptEntries 的 assistant/toolCalls 与 `confirmedExportValues`。
- [ ] N5 在本任务的明确归属：`RunContextRefresher.java:748-758` 的 parse、`ToolPreflightService.java:767-775,2139-2165,2180-2212,2633-2660` 的纯只读点、`AiController.java:1160-1178,1509-1518` 的参数一致性读取与选择表单识别；只做等价 reader 归口，不改异常、校验和业务规则，不与 C3 重复计算。
- [ ] 增加前端契约断言：canonical 中 `taskId:123`，SSE args/summary、`/runs/current`、`/history`、`submittedValues` 中均为 `"123"`；模型执行与 `ResumeService.rebuildAssistant` 不调用展示投影。测试归属固定为：`PendingToolCallTest` 覆盖三字段/投影回退，`ResumeReasoningMetadataTest` 覆盖 canonical 回放，`RunContextRefresherTest` 覆盖条件快照，`ToolPreflightServiceTest` 覆盖参数与精确 canonical 哈希，`SseChatEmitterFramesTest` 覆盖四类 SSE，`AiControllerRunsCurrentTest` 覆盖 `/runs/current`，`TranscriptEntriesTest` 与 `AiControllerHistoryTranscriptTest` 覆盖 Transcript 和实际 `/history`。
- [ ] 运行上述直接测试，分别验证规范化、prepare/confirmed、bindCreateTaskConditions、续跑的 `1.2300`/Long/JSON null 和精确 fingerprint，确认实际缺陷 RED→GREEN、等价路径无回归；逐项记录覆盖与 NOT_RUN。

### Task 4: 固定宿主表单和模型结果 writer 归口（N1/N2/N4）

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/HostForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/ReviewAssignmentForm.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/TruncationContract.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/HostLaunchFinalFactFactory.java`
- Test: `HostFormFullTextTest`、`ReviewAssignmentFormTest`、`ToolResultLimiterTest`、`HostLaunchFinalFactFactoryTest`

**Interfaces:**
- Consumes: 现有 `ProtocolJson` reader/writer。
- Produces: 现有方法签名和 JSON 值不变。

- [ ] 用精确 JSON 值断言固定表单、复核结果、截断 marker 和宿主 finalFact 在替换前后等价。
- [ ] 将 `HostForm.formArguments/parseJson`、`ReviewAssignmentForm.successResultJson`、`TruncationContract.jsonMarker`、`HostLaunchFinalFactFactory.schemaNames/readSubmission` 改用 `ProtocolJson`。
- [ ] 运行四个直接测试类；等价替换不制造人工 RED，记录等价证据和 NOT_RUN。

### Task 5: 独立只读模型协议 reader 归口（N5）

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/gate/ToolTargetResolver.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/excel/ExcelToolGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/tool/FrontendToolGuard.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Test: `ToolTargetResolverTest`、`GenerativeFormGuardImportTest`、`ExcelToolGuardTest`、`FrontendToolGuardVerdictTest`、`ResilientChatServiceParkTest`

**Interfaces:**
- Consumes: `ProtocolJson.readTree`。
- Produces: 现有解析结果、异常和校验语义不变。

- [ ] 仅将上述文件中已裁决的模型 arguments/结果 reader 改为 `ProtocolJson`；`RunStore/RunContextRefresher/ToolPreflightService/AiController` 的 N5 点由所属任务处理，避免文件重叠。
- [ ] 不改 Transcript/SSE 展示 reader、非模型状态或业务校验规则。
- [ ] 运行五个直接测试类并验证等价；记录实际结果与 NOT_RUN。

## Final Verification and Delivery

- [ ] 汇总五组 diff，检查无文件重叠、无范围外改动；同步 `docs/test-cases/ai-conversation-create-task.md` 的协议保真与前端契约用例。
- [ ] 对所有修改后端生产文件执行 IDEA Reformat Code，运行实际编译；格式化若产生非机械差异则返回审查。
- [ ] 每组独立 DeepSeek 七域审查，随后整体 DeepSeek 与新的 K3.1 Pro 终审。
- [ ] 追加 standards 记录、运行 `check-d6-sync --standards` 和完整 pre-commit，中文提交并推送 `origin HEAD:main`。
- [ ] 在最终提交上复跑直接相关测试；真实模型/浏览器/E2E、多实例/Cluster 若未执行必须明确 NOT_RUN。
