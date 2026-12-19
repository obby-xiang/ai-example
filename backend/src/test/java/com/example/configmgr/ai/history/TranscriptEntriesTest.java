package com.example.configmgr.ai.history;

import com.example.configmgr.ai.context.RollingSummarizer;
import com.example.configmgr.ai.context.ToolResultClearing;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.TruncationContract;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B2 展示历史投影：工具原文优先取 pending.resultText、占位符/合成消息不写、entryId 稳定。
 */
class TranscriptEntriesTest {

	@Test
	void visibleReasoningToleratesNullCallsAndStates() {
		AssistantMessage assistant = AssistantMessage.builder().content("")
			.properties(Map.of("reasoningContent", "模型思考")).build();
		assertThat(TranscriptEntries.visibleReasoning(assistant, null, null)).isEqualTo("模型思考");
		assertThat(TranscriptEntries.visibleReasoning(assistant,
			List.of(new TranscriptEntry.ToolCallView("c-1", "function", "list_tasks", "{}")), null))
			.isEqualTo("模型思考");
		List<TranscriptEntry.ToolCallView> calls = List.of(
			new TranscriptEntry.ToolCallView("c-1", "function", "list_tasks", "{}"));
		assertThat(TranscriptEntries.visibleReasoning(assistant, calls, Map.of("c-1", Map.of("transcriptReasoningVisible", false))))
			.as("显式 Boolean.FALSE 隐藏思考").isNull();
		assertThat(TranscriptEntries.visibleReasoning(assistant, calls, Map.of("c-1", Map.of("transcriptReasoningVisible", true))))
			.as("显式 true 保留思考").isEqualTo("模型思考");
		assertThat(TranscriptEntries.visibleReasoning(assistant, calls, Map.of("c-1", Map.of("transcriptReasoningVisible", "false"))))
			.as("非 Boolean.FALSE 不隐藏思考").isEqualTo("模型思考");
		Map<String, Object> nullVisible = new java.util.LinkedHashMap<>();
		nullVisible.put("transcriptReasoningVisible", null);
		assertThat(TranscriptEntries.visibleReasoning(assistant, calls, Map.of("c-1", nullVisible)))
			.as("null 不按 Boolean.FALSE 处理").isEqualTo("模型思考");
	}

	/** null statuses 与缺失 id 同口径：不产状态，返回空 Map（不抛）。 */
	@Test
	void statesFromToleratesNullStatuses() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("list_tasks");

		assertThat(TranscriptEntries.statesFrom(List.of(pending), null)).isEmpty();
		assertThat(TranscriptEntries.statesFrom(null, Map.of("c-1", PendingToolCall.PENDING))).isEmpty();
		assertThat(TranscriptEntries.statesFrom(List.of(pending), Map.of("c-1", PendingToolCall.PENDING)))
			.containsOnlyKeys("c-1");
	}

	@Test
	void toolResultPrefersPendingOriginalOverClearedHistory() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("list_tasks");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setResultText("工具原文");
		List<Message> history = List.of(ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_tasks",
					ToolResultClearing.placeholder())))
			.build());

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(history, Map.of("c-1", pending), "run-a", 100L, false, null, null);

		assertThat(entries).singleElement()
			.extracting(TranscriptEntry::result).isEqualTo("工具原文");
	}

	@Test
	void clearedPlaceholderIsNeverWrittenWithoutPendingOriginal() {
		List<Message> history = List.of(ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_tasks",
					ToolResultClearing.placeholder())))
			.build());

		assertThat(TranscriptEntries.fromRunTerminal(history, Map.of(), "run-a", 100L, false, null, null)).isEmpty();
	}

	@Test
	void compactionSummaryCarriesInternalOriginWithoutInternalReasoning() throws Exception {
		UserMessage summary = UserMessage.builder()
			.text(RollingSummarizer.SUMMARY_PREFIX + "\n<conversation_summary>旧事</conversation_summary>")
			.metadata(Map.of("origin", "COMPACTION_SUMMARY", SyntheticMessages.COMPACTED_FROM, 3,
					"reasoningContent", "压缩过程的内部思考"))
			.build();

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(
				List.of(new UserMessage("原话"), summary), Map.of(), "run-a", 1L, false, null, null);

		assertThat(entries).hasSize(1);
		assertThat(entries.get(0).kind()).isEqualTo("assistant");
		assertThat(entries.get(0).text()).isEqualTo(summary.getText());
		assertThat(entries.get(0).reasoning()).isNull();
		assertThat(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(entries.get(0)))
			.contains("\"origin\":\"COMPACTION_SUMMARY\"");
	}

	@Test
	void terminalHostEntryHidesInheritedReasoningWithoutChangingProtocolMetadata() throws Exception {
		PendingToolCall host = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
			.readerFor(PendingToolCall.class)
			.without(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
			.readValue("{\"toolCallId\":\"host-nav\",\"name\":\"navigate_to\","
					+ "\"transcriptReasoningVisible\":false}");
		Map<String, Object> states = TranscriptEntries.statesFrom(List.of(host),
				Map.of("host-nav", PendingToolCall.PENDING));
		AssistantMessage assistant = AssistantMessage.builder().content("")
			.properties(Map.of("reasoningContent", "模型思考", "toolCallStates", states))
			.toolCalls(List.of(new AssistantMessage.ToolCall("host-nav", "function", "navigate_to", "{}")))
			.build();

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(
				List.of(new UserMessage("原话"), assistant), Map.of("host-nav", host), "run-a", 1L,
				true, Map.of(), null);

		assertThat(entries).singleElement().satisfies(entry -> {
			assertThat(entry.reasoning()).isNull();
			assertThat(entry.text()).isEmpty();
			assertThat(entry.toolCallStates()).isEqualTo(states);
		});
		assertThat(assistant.getMetadata()).containsEntry("reasoningContent", "模型思考");
		assertThat(assistant.getMetadata().get("toolCallStates")).isEqualTo(states);
		assertThat(host.asMap()).containsEntry("transcriptReasoningVisible", false);
	}

	/**
	 * 终态投影只写本 run：快照里携带的旧轮 assistant/user 不得被重复写成本轮条目。
	 * 成功/取消（includeLastAssistant=true）写最后一条终稿；空回复/失败（false）不写。
	 */
	@Test
	void terminalProjectionOnlyWritesCurrentRun() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("list_tasks");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setResultText("本轮工具原文");
		AssistantMessage prior = AssistantMessage.builder().content("上一轮回答").build();
		AssistantMessage toolCall = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("c-1", "function", "list_tasks", "{}")))
			.build();
		AssistantMessage finalAnswer = AssistantMessage.builder().content("本轮回答").build();
		List<Message> history = List.of(new UserMessage("上一轮问题"), prior, new UserMessage("本轮问题"),
				toolCall, ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_tasks", "占位")))
					.build(),
				finalAnswer);

		List<TranscriptEntry> withFinal = TranscriptEntries.fromRunTerminal(history, Map.of("c-1", pending),
				"run-a", 100L, true, null, null);
		List<TranscriptEntry> withoutFinal = TranscriptEntries.fromRunTerminal(history, Map.of("c-1", pending),
				"run-a", 100L, false, null, null);

		assertThat(withFinal).extracting(TranscriptEntry::entryId)
			.containsExactly("run-a:assistant:c-1", "run-a:tool:c-1", "run-a:assistant:text-5");
		assertThat(withoutFinal).extracting(TranscriptEntry::entryId)
			.containsExactly("run-a:assistant:c-1", "run-a:tool:c-1", "run-a:assistant:text-5");
		assertThat(withFinal).noneMatch(entry -> entry.text() != null && entry.text().contains("上一轮"));
		assertThat(withFinal).noneMatch(entry -> "user".equals(entry.kind()),
			"用户条目由轮首/终态补写点负责，终态投影不得隐式补 user");

		// includeLastAssistant 的真实语义：只决定“无可见正文、仅失败事实的末条 assistant”是否补写。
		List<Message> emptyFailure = List.of(new UserMessage("问"), AssistantMessage.builder()
			.content("")
			.properties(Map.of(TranscriptEntries.ERROR_CODE_KEY, "TOOL_FAILED",
					TranscriptEntries.ERROR_MESSAGE_KEY, "失败事实"))
			.build());
		assertThat(TranscriptEntries.fromRunTerminal(emptyFailure, Map.of(), "run-a", 100L, false, null, null))
			.as("无可视正文且不是终稿补写 ⇒ 不产条目").isEmpty();
		assertThat(TranscriptEntries.fromRunTerminal(emptyFailure, Map.of(), "run-a", 100L, true, null, null))
			.singleElement().satisfies(entry -> {
				assertThat(entry.kind()).isEqualTo("assistant");
				assertThat(entry.errorCode()).isEqualTo("TOOL_FAILED");
			});
	}

	/** P2：transcript 只存原文，但信封里的 code 与模型侧截断事实必须一并落盘。 */
	@Test
	void toolEntriesKeepEnvelopeCodeAndTruncationFacts() throws Exception {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("list_tasks");
		pending.setStatus(PendingToolCall.SKIPPED);
		pending.setCode(ErrorCodes.TOOL_STEP_LIMIT);
		pending.setResultText("未执行：本轮工具调用步数已达上限");
		ToolResultEnvelope envelope = new ToolResultEnvelope(false, ErrorCodes.TOOL_STEP_LIMIT, "skipped", false, null,
				"model text", true, TruncationContract.STRATEGY_HEAD, 900, 100, "notice");
		List<Message> history = List.of(ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_tasks",
					com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(envelope))))
			.build());

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(history, Map.of("c-1", pending), "run-a",
				100L, false, null, null);

		assertThat(entries).singleElement().satisfies(entry -> {
			assertThat(entry.result()).isEqualTo("未执行：本轮工具调用步数已达上限");
			assertThat(entry.code()).isEqualTo(ErrorCodes.TOOL_STEP_LIMIT);
			assertThat(entry.toolTruncated()).isTrue();
			assertThat(entry.toolStrategy()).isEqualTo(TruncationContract.STRATEGY_HEAD);
			assertThat(entry.toolOriginalChars()).isEqualTo(900);
			assertThat(entry.toolReturnedChars()).isEqualTo(100);
		});
	}

	@Test
	void entryIdsAreStableAndScopedByRun() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("list_tasks");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setResultText("答");
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("c-1", "function", "list_tasks", "{}")))
			.build();
		List<Message> history = List.of(new UserMessage("问"), assistant,
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_tasks", "答")))
					.build());

		List<TranscriptEntry> first = TranscriptEntries.fromRunTerminal(history, Map.of("c-1", pending), "run-a", 1L,
				false, null, null);
		List<Message> attributed = List.of(
				UserMessage.builder().text("问").metadata(Map.of("runId", "run-a")).build(),
				AssistantMessage.builder()
					.content("")
					.toolCalls(List.of(new AssistantMessage.ToolCall("c-1", "function", "list_tasks", "{}")))
					.properties(Map.of("runId", "run-a"))
					.build(),
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_tasks", "答")))
					.metadata(Map.of("runId", "run-a"))
					.build());
		List<TranscriptEntry> withRun = TranscriptEntries.fromRunTerminal(attributed, Map.of("c-1", pending),
				"run-a", 1L, false, null, null);
		List<TranscriptEntry> otherRun = TranscriptEntries.fromRunTerminal(attributed, Map.of("c-1", pending),
				"run-b", 1L, false, null, null);

		assertThat(first).extracting(TranscriptEntry::entryId)
			.containsExactly("run-a:assistant:c-1", "run-a:tool:c-1");
		assertThat(withRun).extracting(TranscriptEntry::entryId)
			.containsExactly("run-a:assistant:c-1", "run-a:tool:c-1");
		assertThat(withRun).extracting(TranscriptEntry::entryId)
			.containsExactlyElementsOf(first.stream().map(TranscriptEntry::entryId).toList());
		assertThat(otherRun).extracting(TranscriptEntry::entryId)
			.containsExactly("run-b:assistant:c-1", "run-b:tool:c-1");
	}

	@Test
	void terminalProjectionDoesNotEmitLegacyBaselineEntries() {
		List<Message> attributed = List.of(
				UserMessage.builder().text("问").metadata(Map.of("runId", "run-a")).build(),
				AssistantMessage.builder().content("答").properties(Map.of("runId", "run-a")).build());

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(attributed, Map.of(), "run-a", 100L,
				true, null, null);

		// 当前契约：只投影本轮 assistant，不再产生 baseline:* / 隐式 user 条目，也不会跨 run 合并
		assertThat(entries).extracting(TranscriptEntry::entryId)
			.containsExactly("run-a:assistant:text-1");
		assertThat(entries).noneMatch(entry -> "user".equals(entry.kind()));
	}

	/** 投影幂等：同一历史重复投影得到相同 entryId 集合（存储层按 entryId 去重的前提）。 */
	@Test
	void toolCallStateCarriesStructuredJobTargetAndLegacyStateStaysUnknown() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-job");
		pending.setName("create_task");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":7}");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome("ok");
		assertThat(PendingToolCall.class.getDeclaredFields())
			.as("历史投影只能来自持久化 createdJobId")
			.anyMatch(field -> "createdJobId".equals(field.getName()));
		try {
			java.lang.reflect.Field field = PendingToolCall.class.getDeclaredField("createdJobId");
			field.setAccessible(true);
			field.set(pending, 4242L);
		} catch (ReflectiveOperationException ex) {
			throw new AssertionError(ex);
		}

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED))
			.containsEntry("target", Map.of("taskId", "7", "jobId", "4242"));

		PendingToolCall legacy = new PendingToolCall();
		legacy.setToolCallId("c-legacy");
		legacy.setArguments("{\"taskId\":7}");
		legacy.setStatus(PendingToolCall.EXECUTED);
		legacy.setResultText("发布作业已启动（作业 #999）");
		assertThat(TranscriptEntries.toolCallState(legacy, PendingToolCall.EXECUTED))
			.containsEntry("target", Map.of("taskId", "7"));
	}

	@Test
	void transcriptSegmentRequiredRoundTripsAndDefaultsToTrue() throws Exception {
		ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
		PendingToolCall pending = new PendingToolCall() {
			public boolean isTranscriptSegmentRequired() {
				return false;
			}
		};
		pending.setToolCallId("internal-1");
		pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(state).containsEntry("transcriptSegmentRequired", false);
		@SuppressWarnings("unchecked")
		Map<String, Object> projected = mapper.convertValue(pending, Map.class);
		assertThat(projected).containsEntry("transcriptSegmentRequired", false);
		PendingToolCall restored = mapper.convertValue(projected, PendingToolCall.class);
		assertThat(restored.asMap()).containsEntry("transcriptSegmentRequired", false);
		assertThat(TranscriptEntries.toolCallState(restored, PendingToolCall.REJECTED_ARGUMENTS))
				.containsEntry("transcriptSegmentRequired", false);
		@SuppressWarnings("unchecked")
		Map<String, Object> restoredState = mapper.readValue(mapper.writeValueAsString(state), Map.class);
		assertThat(restoredState).containsEntry("transcriptSegmentRequired", false);

		PendingToolCall unknown = new PendingToolCall();
		assertThat(unknown.asMap()).containsEntry("transcriptSegmentRequired", true);
		assertThat(TranscriptEntries.toolCallState(unknown, PendingToolCall.PENDING))
				.containsEntry("transcriptSegmentRequired", true);
	}

	@Test
	void terminalProjectionIsStableForTheSameHistory() {
		List<Message> attributed = List.of(
				UserMessage.builder().text("同文").metadata(Map.of("runId", "run-a")).build(),
				AssistantMessage.builder().content("同答").properties(Map.of("runId", "run-a")).build());

		List<TranscriptEntry> first = TranscriptEntries.fromRunTerminal(attributed, Map.of(), "run-a", 100L,
				true, null, null);
		List<TranscriptEntry> second = TranscriptEntries.fromRunTerminal(attributed, Map.of(), "run-a", 100L,
				true, null, null);

		assertThat(first).extracting(TranscriptEntry::entryId)
			.containsExactly("run-a:assistant:text-1");
		assertThat(second).extracting(TranscriptEntry::entryId)
			.containsExactlyElementsOf(first.stream().map(TranscriptEntry::entryId).toList());
	}

	@Test
	void displayPreflightCarriesConfigSummaryButNotInternalCheckDetails() {
		Map<String, Object> preflight = Map.of(
				"target", Map.of("type", "EXPORT", "title", "月报"),
				"impact", "将创建 EXPORT 任务",
				"configSummary", "MERP_HTAX_SS_140（税则配置）",
				"conditionSummary", "计税单元：0021",
				"checks", List.of(Map.of("code", "CREATE_TYPE")),
				"reportHash", "hash");

		Map<String, Object> display = TranscriptEntries.displayPreflight(preflight);

		assertThat(display).containsEntry("configSummary", "MERP_HTAX_SS_140（税则配置）")
				.containsEntry("conditionSummary", "计税单元：0021")
				.doesNotContainKeys("checks", "reportHash");
	}

	@Test
	void displayPreflightReturnsEmptyMapWithoutDisplayableTarget() {
		assertThat(TranscriptEntries.displayPreflight(null)).isEmpty();
		assertThat(TranscriptEntries.displayPreflight(Map.of())).isEmpty();
		assertThat(TranscriptEntries.displayPreflight(Map.of("impact", "将创建 EXPORT 任务"))).isEmpty();
		assertThat(TranscriptEntries.displayPreflight(Map.of("target", " "))).isEmpty();
	}

	@Test
	void toolCallStateOmitsPreflightKeyWithoutDisplayableTarget() {
		PendingToolCall pending = new PendingToolCall();
		pending.setPreflight(Map.of("impact", "将创建 EXPORT 任务"));

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.PENDING);

		assertThat(state).doesNotContainKey("preflight");
	}

	// ── submittedValues 契约（F-B）：成功终态 + 整段原文是完整 JSON 对象文档才写 ──

	@Test
	void toolCallStateWritesSubmittedValuesForJsonObjectResult() {
		String raw = "{\"region\":\"HB\",\"compress\":true}";
		PendingToolCall pending = frontendResult(raw);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT);

		assertThat(state).containsEntry("submittedValues", raw);
		assertThat(pending.getResultText())
				.as("原文保持不变：这里只做门控，不改写结果文本")
				.isEqualTo(raw);
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForPlainTextResult() {
		assertThat(stateFor("已提交：导出范围 华北")).doesNotContainKey("submittedValues");
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForMalformedJsonResult() {
		assertThat(stateFor("{\"region\":\"HB\"")).doesNotContainKey("submittedValues");
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForJsonArrayResult() {
		assertThat(stateFor("[{\"region\":\"HB\"}]")).doesNotContainKey("submittedValues");
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForJsonScalarResults() {
		assertThat(stateFor("\"HB\""))
				.as("JSON 字符串不是提交值对象")
				.doesNotContainKey("submittedValues");
		assertThat(stateFor("42"))
				.as("JSON 数字不是提交值对象")
				.doesNotContainKey("submittedValues");
		assertThat(stateFor("true"))
				.as("JSON 布尔不是提交值对象")
				.doesNotContainKey("submittedValues");
		assertThat(stateFor("null"))
				.as("JSON null 不是提交值对象")
				.doesNotContainKey("submittedValues");
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForTrailingJsonDocument() {
		String raw = "{\"region\":\"HB\"}{\"region\":\"SH\"}";
		PendingToolCall pending = frontendResult(raw);

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT))
				.as("对象后还跟着第二个 JSON 文档：整段原文不是一份 JSON，不得当成提交值")
				.doesNotContainKey("submittedValues");
		assertThat(pending.getResultText()).isEqualTo(raw);
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForTrailingTextAfterObject() {
		String raw = "{\"region\":\"HB\"}\n已提交，稍后可在卡片中查看";
		PendingToolCall pending = frontendResult(raw);

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT))
				.as("对象后附普通文本：整段原文不是一份 JSON，不得当成提交值")
				.doesNotContainKey("submittedValues");
		assertThat(pending.getResultText()).isEqualTo(raw);
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForAttachmentMetadataSuffix() {
		String raw = "{\"fileId\":\"f-1\"}\n附件元数据（仅文件名/大小/fileId，文件内容不在上下文中）："
				+ "report=月报.xlsx（12 字节，fileId=f-1）";
		PendingToolCall pending = frontendResult(raw);

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT))
				.as("GF 附件路径会在值后追加元数据后缀：该原文不是完整 JSON 文档，与前端 JSON.parse 口径一致地省略")
				.doesNotContainKey("submittedValues");
		assertThat(pending.getResultText()).isEqualTo(raw);
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForNonSuccessOutcome() {
		String raw = "{\"region\":\"HB\"}";

		assertThat(stateFor(raw, PendingToolCall.FRONTEND_RESULT, ToolOutcome.FAILED.wire()))
				.as("失败终态的对象结果不是提交值（与帧路径一致）")
				.doesNotContainKey("submittedValues");
		assertThat(stateFor(raw, PendingToolCall.CANCELLED, ToolOutcome.CANCELLED.wire()))
				.as("取消终态的对象结果不是提交值")
				.doesNotContainKey("submittedValues");
		assertThat(stateFor(raw, PendingToolCall.REJECTED, ToolOutcome.REJECTED.wire()))
				.as("拒绝终态的对象结果不是提交值")
				.doesNotContainKey("submittedValues");
	}

	@Test
	void toolCallStateOmitsSubmittedValuesForNonFrontendKind() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-confirm");
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("{\"taskId\":3}");

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED))
				.doesNotContainKey("submittedValues");
	}

	@Test
	void toolEntryKeepsResultTextRaw() {
		String objectRaw = "{\"region\":\"HB\"}";
		String textRaw = "已提交：导出范围 华北";

		assertThat(toolEntry(objectRaw).result()).isEqualTo(objectRaw);
		assertThat(toolEntry(textRaw).result()).isEqualTo(textRaw);
	}

	@Test
	void approvedStartExportProjectsOnlyConfirmedArguments() throws Exception {
		String arguments = completeExportArguments();
		PendingToolCall pending = exportConfirmation(arguments);
		pending.setStatus(PendingToolCall.APPROVED);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED);

		assertThat(pending.getArguments()).isEqualTo(arguments);
		assertThat(pending.getResultText()).isNull();
		assertThat(state).containsEntry("decision", "approved").doesNotContainKey("outcome");
		var projected = confirmedProjection(state);
		List<String> names = new ArrayList<>();
		projected.fieldNames().forEachRemaining(names::add);
		assertThat(names).containsExactlyInAnyOrder("taskId", "items", "revision", "fingerprint");
		assertThat(projected.get("taskId").asText()).isEqualTo("610");
		assertThat(projected.get("revision").asText()).isEqualTo("2");
		assertThat(projected.get("fingerprint").asText()).isEqualTo("sha256:abc");
		assertThat(projected.get("items").isArray()).isTrue();
		assertThat(projected.get("items").get(0).get("defCode").asText()).isEqualTo("MERP_HTAX_SS_140");
		assertThat(projected.has("schema")).isFalse();
		assertThat(projected.has("currentValues")).isFalse();
	}

	@Test
	void executedStartExportWithOkProjectsConfirmedArguments() throws Exception {
		PendingToolCall pending = exportConfirmation(completeExportArguments());
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setExecuted(true);
		pending.setOutcome(ToolOutcome.OK.wire());

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

		assertThat(state).containsEntry("outcome", ToolOutcome.OK.wire());
		assertThat(confirmedProjection(state).get("fingerprint").asText()).isEqualTo("sha256:abc");
	}

	@Test
	void executedStartExportWithoutOkDoesNotProjectConfirmedArguments() {
		PendingToolCall pending = exportConfirmation(completeExportArguments());
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setExecuted(true);
		pending.setOutcome(ToolOutcome.FAILED.wire());

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED))
			.doesNotContainKey("submittedValues");
	}

	@Test
	void rejectedOrCancelledStartExportDoesNotProjectConfirmedArguments() {
		PendingToolCall rejected = exportConfirmation(completeExportArguments());
		rejected.setStatus(PendingToolCall.REJECTED);
		rejected.setOutcome(ToolOutcome.REJECTED.wire());
		PendingToolCall cancelled = exportConfirmation(completeExportArguments());
		cancelled.setStatus(PendingToolCall.CANCELLED);
		cancelled.setOutcome(ToolOutcome.CANCELLED.wire());

		assertThat(TranscriptEntries.toolCallState(rejected, PendingToolCall.REJECTED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(cancelled, PendingToolCall.CANCELLED))
			.doesNotContainKey("submittedValues");
	}

	@Test
	void startExportMissingContractFieldsDoesNotProjectConfirmedArguments() {
		PendingToolCall noTaskId = exportConfirmation(
			"{\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":{}}],"
				+ "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}");
		noTaskId.setStatus(PendingToolCall.APPROVED);
		PendingToolCall noRevision = exportConfirmation(
			"{\"taskId\":\"610\",\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":{}}],"
				+ "\"fingerprint\":\"sha256:abc\"}");
		noRevision.setStatus(PendingToolCall.APPROVED);
		PendingToolCall noFingerprint = exportConfirmation(
			"{\"taskId\":\"610\",\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":{}}],"
				+ "\"revision\":\"2\"}");
		noFingerprint.setStatus(PendingToolCall.APPROVED);
		PendingToolCall emptyItems = exportConfirmation(
			"{\"taskId\":\"610\",\"items\":[],\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}");
		emptyItems.setStatus(PendingToolCall.APPROVED);
		PendingToolCall itemsNotArray = exportConfirmation(
			"{\"taskId\":\"610\",\"items\":{},\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}");
		itemsNotArray.setStatus(PendingToolCall.APPROVED);

		assertThat(TranscriptEntries.toolCallState(noTaskId, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(noRevision, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(noFingerprint, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(emptyItems, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(itemsNotArray, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
	}

	@Test
	void pendingOrOtherConfirmDoesNotProjectConfirmedArguments() {
		PendingToolCall pending = exportConfirmation(completeExportArguments());
		pending.setStatus(PendingToolCall.PENDING);
		PendingToolCall otherConfirm = exportConfirmation(completeExportArguments());
		otherConfirm.setName("start_export");
		otherConfirm.setStatus(PendingToolCall.APPROVED);

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.PENDING))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(otherConfirm, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
	}

	private static PendingToolCall exportConfirmation(String arguments) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("host-start-export-run-610");
		pending.setName(AiToolNames.START_EXPORT);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments(arguments);
		return pending;
	}

	private static String completeExportArguments() {
		return "{\"taskId\":\"610\","
			+ "\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\","
			+ "\"conditions\":{\"taxCalcCommunityCode\":[\"0021\"]}}],"
			+ "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\","
			+ "\"schema\":[{\"defCode\":\"MERP_HTAX_SS_140\"}],\"currentValues\":[]}";
	}

	private static com.fasterxml.jackson.databind.JsonNode confirmedProjection(Map<String, Object> state)
			throws Exception {
		assertThat(state.get("submittedValues")).isInstanceOf(String.class);
		return com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
			.readTree((String) state.get("submittedValues"));
	}

	private static Map<String, Object> stateFor(String resultText) {
		return stateFor(resultText, PendingToolCall.FRONTEND_RESULT, ToolOutcome.OK.wire());
	}

	private static Map<String, Object> stateFor(String resultText, String status, String outcome) {
		return TranscriptEntries.toolCallState(frontendResult(resultText, status, outcome), status);
	}

	private static PendingToolCall frontendResult(String resultText) {
		return frontendResult(resultText, PendingToolCall.FRONTEND_RESULT, ToolOutcome.OK.wire());
	}

	private static PendingToolCall frontendResult(String resultText, String status, String outcome) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-form");
		pending.setName("generative_form");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(status);
		pending.setOutcome(outcome);
		pending.setResultText(resultText);
		return pending;
	}

	private static TranscriptEntry toolEntry(String resultText) {
		return TranscriptEntries.tool("run-a", 100L, 200L, "c-form", "generative_form",
				PendingToolCall.KIND_FRONTEND, PendingToolCall.FRONTEND_RESULT, resultText);
	}

}
