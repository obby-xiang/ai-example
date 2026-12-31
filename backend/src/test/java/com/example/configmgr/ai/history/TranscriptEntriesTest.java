package com.example.configmgr.ai.history;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.context.RollingSummarizer;
import com.example.configmgr.ai.context.ToolResultClearing;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.TruncationContract;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B2 展示历史投影：工具原文优先取 pending.resultText、占位符/合成消息不写、entryId 稳定。
 */
class TranscriptEntriesTest {

	private Logger transcriptEntriesLogger;

	private ListAppender<ILoggingEvent> logAppender;

	@BeforeEach
	void attachTranscriptEntriesLogger() {
		this.transcriptEntriesLogger = (Logger) LoggerFactory.getLogger(TranscriptEntries.class);
		this.logAppender = new ListAppender<>();
		this.logAppender.start();
		this.transcriptEntriesLogger.addAppender(this.logAppender);
	}

	@AfterEach
	void detachTranscriptEntriesLogger() {
		this.transcriptEntriesLogger.detachAppender(this.logAppender);
		this.logAppender.stop();
	}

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
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", "模型思考");
		metadata.put("aiOriginProviderId", "7");
		metadata.put("aiOriginModelId", "model-a");
		metadata.put("toolCallStates", states);
		AssistantMessage assistant = AssistantMessage.builder().content("")
			.properties(metadata)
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
		assertThat(assistant.getMetadata()).containsEntry("reasoningContent", "模型思考")
			.containsEntry("aiOriginProviderId", "7").containsEntry("aiOriginModelId", "model-a");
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
	void silentReviewPendingIsSuppressedFromAssistantAndToolUserProjection() {
		PendingToolCall visible = new PendingToolCall();
		visible.setToolCallId("ws-1");
		visible.setName(AiToolNames.GET_WORKSPACE_STATE);
		visible.setStatus(PendingToolCall.EXECUTED);
		visible.setOutcome(ToolOutcome.OK.wire());
		visible.setResultText("reviewReady: false\nreviewBlockReason: PENDING_REVIEW");
		PendingToolCall silent = new PendingToolCall();
		silent.setToolCallId("sr-silent");
		silent.setName(AiToolNames.START_REVIEW);
		silent.setStatus(PendingToolCall.PRECHECK_FAILED);
		silent.setOutcome(ToolOutcome.FAILED.wire());
		silent.setCode(ToolOutcome.CODE_PRECHECK_FAILED);
		silent.setResultText("任务已提交复核，无需重复提交");
		silent.setTranscriptSegmentRequired(false);
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(
				new AssistantMessage.ToolCall("ws-1", "function", AiToolNames.GET_WORKSPACE_STATE, "{}"),
				new AssistantMessage.ToolCall("sr-silent", "function", AiToolNames.START_REVIEW, "{}")))
			.properties(Map.of("toolCallStates", Map.of(
				"ws-1", Map.of("status", PendingToolCall.EXECUTED),
				"sr-silent", Map.of("status", PendingToolCall.PRECHECK_FAILED))))
			.build();
		ToolResponseMessage toolMessage = ToolResponseMessage.builder()
			.responses(List.of(
				new ToolResponseMessage.ToolResponse("ws-1", AiToolNames.GET_WORKSPACE_STATE,
					"reviewReady: false"),
				new ToolResponseMessage.ToolResponse("sr-silent", AiToolNames.START_REVIEW,
					"任务已提交复核，无需重复提交")))
			.build();
		Map<String, PendingToolCall> pendings = Map.of("ws-1", visible, "sr-silent", silent);

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(
			List.of(assistant, toolMessage), pendings, "run-silent", 100L, false,
			Map.of("ws-1", PendingToolCall.EXECUTED, "sr-silent", PendingToolCall.PRECHECK_FAILED), id -> false);

		assertThat(entries).hasSize(2);
		assertThat(entries.getFirst().toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
			.containsExactly("ws-1");
		assertThat(entries.getFirst().toolCallStates()).containsOnlyKeys("ws-1");
		assertThat(entries.getLast().toolCallId()).isEqualTo("ws-1");
		assertThat(entries).extracting(TranscriptEntry::entryId)
			.noneMatch(id -> id.contains("sr-silent"));

		AssistantMessage silentOnly = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("sr-silent", "function",
				AiToolNames.START_REVIEW, "{}")))
			.properties(Map.of("toolCallStates", Map.of("sr-silent", Map.of(
				"status", PendingToolCall.PRECHECK_FAILED))))
			.build();
		ToolResponseMessage silentOnlyTool = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("sr-silent", AiToolNames.START_REVIEW,
				"任务已提交复核，无需重复提交")))
			.build();
		assertThat(TranscriptEntries.fromRunTerminal(List.of(silentOnly, silentOnlyTool),
			Map.of("sr-silent", silent), "run-silent-only", 100L, false,
			Map.of("sr-silent", PendingToolCall.PRECHECK_FAILED), id -> false)).isEmpty();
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

		Map<String, Object> display = TranscriptEntries.displayPreflight(AiToolNames.CREATE_TASK, preflight);

		assertThat(display).containsEntry("configSummary", "MERP_HTAX_SS_140（税则配置）")
				.containsEntry("conditionSummary", "计税单元：0021")
				.doesNotContainKeys("checks", "reportHash");
	}

	@Test
	void displayPreflightReturnsEmptyMapWithoutDisplayableTarget() {
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.CREATE_TASK, null)).isEmpty();
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.CREATE_TASK, Map.of())).isEmpty();
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.CREATE_TASK,
				Map.of("impact", "将创建 EXPORT 任务"))).isEmpty();
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.CREATE_TASK, Map.of("target", " "))).isEmpty();
	}

	@Test
	void startReviewApprovedHistoryProjectsWhitelistedSubmissionForRefreshRecovery() {
		Map<String, Object> preflight = startReviewPreflight();
		Map<String, Object> submission = new LinkedHashMap<>();
		submission.put("reviewerId", "102");
		submission.put("extra", "must-not-leak");
		preflight.put("submission", submission);
		preflight.put("checks", List.of(Map.of("code", "REVIEW_ASSIGNMENT", "pass", true)));
		preflight.put("reportHash", "review-hash");
		PendingToolCall pending = startReviewConfirmation(preflight);
		pending.setStatus(PendingToolCall.APPROVED);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED);
		Map<String, Object> display = castMap(state.get("preflight"));

		assertThat(state).containsEntry("decision", "approved");
		assertThat(display).containsEntry("submission", Map.of("reviewerId", "102"));
		assertThat(castMap(display.get("submission"))).containsOnlyKeys("reviewerId");
		assertThat(display).doesNotContainKeys("checks", "reportHash");
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.START_REVIEW, preflight))
				.containsEntry("submission", Map.of("reviewerId", "102"));
	}

	@Test
	void startReviewPendingWithoutSubmissionDoesNotPrefillReviewer() {
		Map<String, Object> preflight = startReviewPreflight();
		PendingToolCall pending = startReviewConfirmation(preflight);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.PENDING);
		Map<String, Object> display = castMap(state.get("preflight"));

		assertThat(display).containsKeys("target");
		assertThat(display).doesNotContainKey("submission");
	}

	@Test
	void nonReviewSubmittedPreflightNeverProjectsSubmissionIntoDisplayPreflight() {
		Map<String, Object> preflight = new LinkedHashMap<>();
		preflight.put("target", Map.of("type", "IMPORT", "taskId", "7"));
		preflight.put("impact", "将启动作业");
		preflight.put("submission", importSubmission());
		PendingToolCall pending = importConfirmation(importSubmission());
		pending.setStatus(PendingToolCall.APPROVED);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED);
		Map<String, Object> display = castMap(state.get("preflight"));

		assertThat(display).doesNotContainKey("submission");
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.START_PRECHECK, preflight)).doesNotContainKey("submission");
	}

	@Test
	void reviewerSubmissionIsProjectedOnlyForExplicitStartReviewToolName() {
		Map<String, Object> preflight = startReviewPreflight();
		preflight.put("submission", Map.of("reviewerId", "102"));
		assertThat(TranscriptEntries.displayPreflight(null, preflight)).doesNotContainKey("submission");
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.START_EXPORT, preflight)).doesNotContainKey("submission");
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.CREATE_TASK, preflight)).doesNotContainKey("submission");
		assertThat(TranscriptEntries.displayPreflight(AiToolNames.START_REVIEW, preflight))
				.containsEntry("submission", Map.of("reviewerId", "102"));

		PendingToolCall nonReview = startReviewConfirmation(preflight);
		nonReview.setName(AiToolNames.START_EXPORT);
		nonReview.setStatus(PendingToolCall.APPROVED);
		Map<String, Object> display = castMap(TranscriptEntries.toolCallState(nonReview, PendingToolCall.APPROVED)
				.get("preflight"));
		assertThat(display).doesNotContainKey("submission");
	}

	@Test
	void deadJavaPreflightMergeBranchIsRemoved() {
		assertThat(java.util.Arrays.stream(TranscriptEntries.class.getDeclaredMethods())
				.map(java.lang.reflect.Method::getName))
				.doesNotContain("carryPreflight", "carryPreflightState");
	}

	private static Map<String, Object> startReviewPreflight() {
		Map<String, Object> review = new LinkedHashMap<>();
		review.put("taskId", "3");
		review.put("precheckJobId", "41");
		review.put("options", List.of(Map.of("value", "102", "label", "复核人02"),
				Map.of("value", "103", "label", "复核人03")));
		Map<String, Object> preflight = new LinkedHashMap<>();
		preflight.put("target", Map.of("review", review));
		preflight.put("impact", "批准后把当前任务提交给所选复核人。");
		return preflight;
	}

	private static PendingToolCall startReviewConfirmation(Map<String, Object> preflight) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("sr-history");
		pending.setName(AiToolNames.START_REVIEW);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{}");
		pending.setPreflight(preflight);
		return pending;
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
	void toolCallStateKeepsAuthoritativeSubmittedValuesForAcceptedFailedBlockedAndUnknownOutcomes() {
		String raw = "{\"region\":\"HB\"}";

		assertThat(stateFor(raw, PendingToolCall.FRONTEND_RESULT, ToolOutcome.FAILED.wire()))
				.as("已受理的执行失败保留权威 resultText 提交值")
				.containsEntry("submittedValues", raw);
		assertThat(stateFor(raw, PendingToolCall.FRONTEND_RESULT, ToolOutcome.BLOCKED.wire()))
				.containsEntry("submittedValues", raw);
		assertThat(stateFor(raw, PendingToolCall.FRONTEND_RESULT, ToolOutcome.UNKNOWN.wire()))
				.containsEntry("submittedValues", raw);
		assertThat(stateFor(raw, PendingToolCall.CANCELLED, ToolOutcome.CANCELLED.wire()))
				.as("取消不写提交值").doesNotContainKey("submittedValues");
		assertThat(stateFor(raw, PendingToolCall.REJECTED, ToolOutcome.REJECTED.wire()))
				.as("拒绝不写提交值").doesNotContainKey("submittedValues");
		PendingToolCall mismatch = frontendResult(raw, PendingToolCall.REJECTED_ARGUMENTS, ToolOutcome.REJECTED.wire());
		mismatch.setCode(ErrorCodes.TASK_CONTEXT_MISMATCH);
		mismatch.setReason(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(TranscriptEntries.toolCallState(mismatch, PendingToolCall.REJECTED_ARGUMENTS))
				.as("mismatch 不写提交值").doesNotContainKey("submittedValues");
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
	void plainTextResultsDoNotEnterJacksonWarningPath() {
		String first = "已打开任务 #1569。";
		PendingToolCall firstPending = frontendResult(first);
		Map<String, Object> firstState = TranscriptEntries.toolCallState(firstPending,
				PendingToolCall.FRONTEND_RESULT);
		Map<String, Object> firstRepeat = TranscriptEntries.toolCallState(firstPending,
				PendingToolCall.FRONTEND_RESULT);

		assertThat(firstState).doesNotContainKey("submittedValues");
		assertThat(firstRepeat).isEqualTo(firstState);
		assertThat(firstPending.getResultText()).isEqualTo(first);
		assertThat(firstPending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);

		String second = "已提交：导出范围 华北";
		PendingToolCall secondPending = frontendResult(second);
		assertThat(TranscriptEntries.toolCallState(secondPending, PendingToolCall.FRONTEND_RESULT))
				.doesNotContainKey("submittedValues");
		Map<String, Object> fromStates = TranscriptEntries.statesFrom(List.of(secondPending),
				Map.of(secondPending.getToolCallId(), PendingToolCall.FRONTEND_RESULT));
		assertThat(fromStates).containsOnlyKeys(secondPending.getToolCallId());
		assertThat(fromStates.get(secondPending.getToolCallId()))
				.asInstanceOf(InstanceOfAssertFactories.MAP)
				.doesNotContainKey("submittedValues");
		assertThat(secondPending.getResultText()).isEqualTo(second);
		assertThat(secondPending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(warnEvents()).isEmpty();
	}

	@Test
	void legalObjectResultsKeepParsingWithoutWarnings() {
		String raw = "{\"region\":\"HB\",\"compress\":true}";
		assertThat(stateFor(raw)).containsEntry("submittedValues", raw);

		String padded = " \n\t{\"region\":\"HB\"}\r\n";
		PendingToolCall paddedPending = frontendResult(padded);
		assertThat(TranscriptEntries.toolCallState(paddedPending, PendingToolCall.FRONTEND_RESULT))
				.containsEntry("submittedValues", padded);
		assertThat(paddedPending.getResultText()).isEqualTo(padded);
		assertThat(warnEvents()).isEmpty();
	}

	@Test
	void nonObjectJsonAndBlankResultsDoNotWarn() {
		for (String raw : List.of("[]", "[{\"region\":\"HB\"}]", "\"HB\"", "42", "true", "null", "", "   ",
				"\t\n")) {
			assertNonObjectWithoutWarnings(raw);
		}
		assertThat(warnEvents()).isEmpty();
	}

	@Test
	void malformedObjectsStartingWithBraceStillWarnWithThrowable() {
		for (String raw : List.of("{\"region\":\"HB\"", "{", "{bad}", "{\"region\":\"HB\"}{\"region\":\"SH\"}",
				"{\"region\":\"HB\"}\n已提交，稍后可在卡片中查看",
				"{\"fileId\":\"f-1\"}\n附件元数据（仅文件名/大小/fileId，文件内容不在上下文中）："
						+ "report=月报.xlsx（12 字节，fileId=f-1）")) {
			assertMalformedObjectWarns(raw);
		}
	}

	@Test
	void repeatedMalformedObjectStillWarnsPerCallAndKeepsState() {
		String raw = "{\"region\":\"HB\"";
		PendingToolCall pending = frontendResult(raw);

		Map<String, Object> first = TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT);
		Map<String, Object> second = TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT);

		assertThat(first).doesNotContainKey("submittedValues");
		assertThat(second).isEqualTo(first);
		assertThat(pending.getResultText()).isEqualTo(raw);
		assertThat(warnEvents()).hasSize(2);
	}

	@Test
	void malformedNonObjectCandidatesDoNotWarn() {
		for (String raw : List.of("[1,2", "\"abc", "tru", "nul")) {
			assertNonObjectWithoutWarnings(raw);
		}
		assertThat(warnEvents()).isEmpty();
	}

	@Test
	void leadingBomNbspFullwidthSpaceAndControlWhitespaceFollowMatrix() {
		assertNonObjectWithoutWarnings("\uFEFF{\"region\":\"HB\"}");
		assertNonObjectWithoutWarnings("\u00A0{\"region\":\"HB\"}");
		assertThat(warnEvents()).isEmpty();

		assertMalformedObjectWarns("\u3000{\"region\":\"HB\"}");
		assertMalformedObjectWarns("\f{\"region\":\"HB\"}");

		this.logAppender.list.clear();
		String whitespacePadded = " \t\r\n{\"region\":\"HB\"} \t\n";
		assertThat(stateFor(whitespacePadded)).containsEntry("submittedValues", whitespacePadded);
		assertThat(warnEvents()).isEmpty();
	}

	private List<ILoggingEvent> warnEvents() {
		return this.logAppender.list.stream()
			.filter(event -> event.getLevel() == Level.WARN)
			.toList();
	}

	private void assertNonObjectWithoutWarnings(String raw) {
		PendingToolCall pending = frontendResult(raw);
		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT))
				.as("input=%s", raw).doesNotContainKey("submittedValues");
		assertThat(pending.getResultText()).isEqualTo(raw);
	}

	private void assertMalformedObjectWarns(String raw) {
		this.logAppender.list.clear();
		PendingToolCall pending = frontendResult(raw);

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.FRONTEND_RESULT))
				.as("input=%s", raw).doesNotContainKey("submittedValues");
		assertThat(pending.getResultText()).isEqualTo(raw);
		assertThat(warnEvents()).as("input=%s", raw).singleElement().satisfies(event -> {
			assertThat(event.getLevel()).isEqualTo(Level.WARN);
			assertThat(event.getFormattedMessage()).contains("textLength=" + raw.length());
			assertThat(event.getThrowableProxy()).isNotNull();
		});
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
	void assistantToolCallsProjectNumericTaskIdToStringAndPreserveScale() {
		PendingToolCall pending = exportConfirmation("{\"taskId\":123,\"free\":1.2300}");
		AssistantMessage assistant = AssistantMessage.builder().content("").toolCalls(List.of(
				new AssistantMessage.ToolCall("c-1", "function", "start_export",
						"{\"taskId\":123,\"free\":1.2300}"))).build();

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(List.of(assistant),
				Map.of("c-1", pending), "run-a", 1L, false,
				Map.of("c-1", PendingToolCall.PENDING), id -> false);

		assertThat(entries).singleElement().satisfies(entry -> assertThat(entry.toolCalls())
				.singleElement().satisfies(call -> assertThat(call.arguments())
						.isEqualTo("{\"taskId\":\"123\",\"free\":1.2300}")));
	}

	@Test
	void confirmedExportValuesProjectNumericTaskIdToString() throws Exception {
		String arguments = "{\"taskId\":123,"
				+ "\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\","
				+ "\"conditions\":{\"taxCalcCommunityCode\":[\"0021\"]}}],"
				+ "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}";
		PendingToolCall pending = exportConfirmation(arguments);
		pending.setStatus(PendingToolCall.APPROVED);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED);

		var projected = confirmedProjection(state);
		assertThat(projected.get("taskId").isTextual()).isTrue();
		assertThat(projected.get("taskId").asText()).isEqualTo("123");
		assertThat(pending.getArguments()).as("canonical arguments 不得被投影改写").isEqualTo(arguments);
	}

	@Test
	void executedStartExportWithOkProjectsConfirmedArguments() throws Exception {
		PendingToolCall pending = exportConfirmation(completeExportArguments());
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setExecuted(true);
		pending.setOutcome(ToolOutcome.OK.wire());
		attachLaunchFinalFact(pending, "610", "经用户确认，导出作业已创建（作业 #501），启动返回时状态：RUNNING。");

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

		assertThat(state).containsEntry("outcome", ToolOutcome.OK.wire());
		assertThat(confirmedProjection(state).get("fingerprint").asText()).isEqualTo("sha256:abc");
	}

	@Test
	void executedStartExportWithFailedOutcomeStillProjectsAcceptedConfirmedArguments() throws Exception {
		PendingToolCall pending = exportConfirmation(completeExportArguments());
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setExecuted(true);
		pending.setOutcome(ToolOutcome.FAILED.wire());

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

		assertThat(state).containsEntry("decision", "approved");
		assertThat(confirmedProjection(state).get("fingerprint").asText()).isEqualTo("sha256:abc");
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
		otherConfirm.setName("create_task");
		otherConfirm.setStatus(PendingToolCall.APPROVED);

		assertThat(TranscriptEntries.toolCallState(pending, PendingToolCall.PENDING))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(otherConfirm, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
	}

	@Test
	void approvedStartPrecheckProjectsPreflightSubmissionAsSubmittedValues() throws Exception {
		PendingToolCall pending = importConfirmation(importSubmission());
		pending.setStatus(PendingToolCall.APPROVED);

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED);

		var projected = confirmedProjection(state);
		assertThat(projected.get("mode").asText()).isEqualTo("EXCEL");
		assertThat(projected.get("defCodes")).hasSize(1);
		assertThat(projected.get("defCodes").get(0).asText()).isEqualTo("COUNTRY");
		assertThat(projected.get("files")).hasSize(1);
		assertThat(projected.get("files").get(0).get("uploadFileId").asText()).isEqualTo("upload-1");
		assertThat(projected.get("files").get(0).get("fileName").asText()).isEqualTo("COUNTRY.xlsx");
		assertThat(projected.get("files").get(0).get("size").isNumber()).isTrue();
		assertThat(projected.get("files").get(0).get("size").asInt()).isEqualTo(12);
		assertThat(projected.get("files").get(0).get("type").asText()).isEqualTo("xlsx");
		assertThat(projected.get("files").get(0).get("coveredDefCodes").get(0).asText()).isEqualTo("COUNTRY");
		assertThat(projected.get("serverFiles").get(0).get("defCode").asText()).isEqualTo("COUNTRY");
		assertThat(projected.get("serverFiles").get(0).get("fileName").asText()).isEqualTo("COUNTRY.xlsx");
		assertThat(projected.get("serverFiles").get(0).get("fileType").asText()).isEqualTo("UPLOAD");
		assertThat(projected.get("serverFiles").get(0).get("storageKey").asText()).isEqualTo("storage-country");
	}

	@Test
	void executedStartPrecheckWithOkProjectsPreflightSubmission() throws Exception {
		PendingToolCall pending = importConfirmation(importSubmission());
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setExecuted(true);
		pending.setOutcome(ToolOutcome.OK.wire());
		attachLaunchFinalFact(pending, "7", "经用户确认，预检作业已创建（作业 #601），启动返回时状态：RUNNING。");

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

		assertThat(state).containsEntry("outcome", ToolOutcome.OK.wire());
		assertThat(confirmedProjection(state).get("mode").asText()).isEqualTo("EXCEL");
	}

	@Test
	void startPrecheckWithoutAcceptedStateDoesNotProjectSubmission() {
		PendingToolCall stillPending = importConfirmation(importSubmission());
		stillPending.setStatus(PendingToolCall.PENDING);
		PendingToolCall rejected = importConfirmation(importSubmission());
		rejected.setStatus(PendingToolCall.REJECTED);
		rejected.setOutcome(ToolOutcome.REJECTED.wire());
		PendingToolCall cancelled = importConfirmation(importSubmission());
		cancelled.setStatus(PendingToolCall.CANCELLED);
		cancelled.setOutcome(ToolOutcome.CANCELLED.wire());
		PendingToolCall failed = importConfirmation(importSubmission());
		failed.setStatus(PendingToolCall.APPROVED);
		failed.setExecuted(true);
		failed.setOutcome(ToolOutcome.FAILED.wire());
		PendingToolCall unknown = importConfirmation(importSubmission());
		unknown.setStatus(PendingToolCall.APPROVED);
		unknown.setExecuted(true);
		unknown.setOutcome(ToolOutcome.UNKNOWN.wire());
		PendingToolCall noSnapshot = importConfirmation(null);
		noSnapshot.setStatus(PendingToolCall.APPROVED);
		PendingToolCall snapshotButRejectedEntry = importConfirmation(importSubmission());
		snapshotButRejectedEntry.setStatus(PendingToolCall.REJECTED);

		PendingToolCall blocked = importConfirmation(importSubmission());
		blocked.setStatus(PendingToolCall.APPROVED);
		blocked.setExecuted(true);
		blocked.setOutcome(ToolOutcome.BLOCKED.wire());
		PendingToolCall mismatch = importConfirmation(importSubmission());
		mismatch.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
		mismatch.setOutcome(ToolOutcome.REJECTED.wire());
		mismatch.setCode(ErrorCodes.TASK_CONTEXT_MISMATCH);

		assertThat(TranscriptEntries.toolCallState(stillPending, PendingToolCall.PENDING))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(rejected, PendingToolCall.REJECTED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(cancelled, PendingToolCall.CANCELLED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(failed, PendingToolCall.EXECUTED))
			.as("已受理 failed 保留导入提交值").containsKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(unknown, PendingToolCall.EXECUTED))
			.as("已受理 unknown 保留导入提交值").containsKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(blocked, PendingToolCall.EXECUTED))
			.as("已受理 blocked 保留导入提交值").containsKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(mismatch, PendingToolCall.REJECTED_ARGUMENTS))
			.as("mismatch 不写提交值").doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(noSnapshot, PendingToolCall.APPROVED))
			.doesNotContainKey("submittedValues");
		assertThat(TranscriptEntries.toolCallState(snapshotButRejectedEntry, PendingToolCall.APPROVED))
			.as("条目本身不是 APPROVED 时不投影").doesNotContainKey("submittedValues");
	}

	@Test
	void startPrecheckProjectionDropsNonWhitelistKeys() throws Exception {
		Map<String, Object> submission = importSubmission();
		submission.put("contentBase64", "AAA");
		submission.put("status", "UPLOADING");
		submission.put("localId", "local-1");
		@SuppressWarnings("unchecked")
		Map<String, Object> file = new java.util.LinkedHashMap<>((Map<String, Object>) ((List<?>) submission.get("files")).getFirst());
		file.put("unmatchedFiles", List.of("ghost.xlsx"));
		file.put("error", "boom");
		submission.put("files", List.of(file));
		@SuppressWarnings("unchecked")
		Map<String, Object> serverFile = new java.util.LinkedHashMap<>((Map<String, Object>) ((List<?>) submission.get("serverFiles")).getFirst());
		serverFile.put("uploadFileId", "spoofed");
		submission.put("serverFiles", List.of(serverFile));
		PendingToolCall pending = importConfirmation(submission);
		pending.setStatus(PendingToolCall.APPROVED);

		var projected = confirmedProjection(TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED));

		List<String> rootNames = new ArrayList<>();
		projected.fieldNames().forEachRemaining(rootNames::add);
		assertThat(rootNames).containsExactly("mode", "defCodes", "files", "serverFiles");
		List<String> fileNames = new ArrayList<>();
		projected.get("files").get(0).fieldNames().forEachRemaining(fileNames::add);
		assertThat(fileNames).containsExactly("uploadFileId", "fileName", "size", "type", "coveredDefCodes");
		List<String> serverFileNames = new ArrayList<>();
		projected.get("serverFiles").get(0).fieldNames().forEachRemaining(serverFileNames::add);
		assertThat(serverFileNames).containsExactly("defCode", "fileName", "fileType", "storageKey");
		assertThat(projected.toString()).doesNotContain("contentBase64").doesNotContain("UPLOADING")
			.doesNotContain("local-1").doesNotContain("ghost.xlsx").doesNotContain("spoofed");
	}

	@Test
	void startLaunchHistoryReadsPersistedFinalFactTargetAndStatus() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("host-start-export-run-7-7");
		pending.setName(AiToolNames.START_EXPORT);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":\"7\"}");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setCreatedTaskId(7L);
		pending.setCreatedJobId(501L);
		pending.setJobStatus("RUNNING");
		String message = "经用户确认，导出作业已创建（作业 #501），启动返回时状态：RUNNING。";
		pending.setResultText(message);
		Map<String, Object> target = new java.util.LinkedHashMap<>();
		target.put("taskId", "7");
		target.put("jobId", "501");
		target.put("defCodes", List.of("MERP_HTAX_SS_140"));
		target.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
		target.put("conditions", Map.of("fields", List.of(Map.of("fieldCode", "taxCalcCommunityCode",
				"operator", "IN", "value", List.of("0031")))));
		target.put("conditionSummary", "计税单元：0031");
		pending.setPreflight(Map.of("reportHash", "approved-hash",
				"finalFact", Map.of("target", target, "message", message)));

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

		assertThat(state).containsEntry("outcome", ToolOutcome.OK.wire());
		Map<String, Object> projectedTarget = castMap(state.get("target"));
		assertThat(projectedTarget)
				.containsEntry("taskId", "7")
				.containsEntry("jobId", "501")
				.containsEntry("conditionSummary", "计税单元：0031")
				.containsEntry("status", "RUNNING");
		assertThat(state).doesNotContainKey("submission");
	}

	@Test
	void startLaunchHistoryMarksOkWithoutFinalFactAsUnknown() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("host-start-export-run-7-7");
		pending.setName(AiToolNames.START_EXPORT);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":\"7\"}");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setCreatedTaskId(7L);
		pending.setCreatedJobId(501L);
		pending.setJobStatus("RUNNING");
		pending.setResultText("看似成功但缺少最终事实");

		Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

		assertThat(state).containsEntry("outcome", ToolOutcome.UNKNOWN.wire());
		Map<String, Object> projectedTarget = castMap(state.get("target"));
		assertThat(projectedTarget).containsEntry("jobId", "501").containsEntry("status", "RUNNING")
				.doesNotContainKey("conditionSummary");
	}

	@Test
	void settledContextMismatchPredicateIsNullSafeAndRequiresSettledStatus() {
		PendingToolCall settled = r3Pending("m-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS,
			ToolOutcome.REJECTED.wire(), ErrorCodes.TASK_CONTEXT_MISMATCH, false);
		PendingToolCall pending = r3Pending("m-2", "generative_form", PendingToolCall.PENDING, null,
			ErrorCodes.TASK_CONTEXT_MISMATCH, false);
		PendingToolCall approved = r3Pending("m-3", "generative_form", PendingToolCall.APPROVED, null,
			ErrorCodes.TASK_CONTEXT_MISMATCH, false);
		PendingToolCall otherCode = r3Pending("m-4", "generative_form", PendingToolCall.REJECTED_ARGUMENTS,
			ToolOutcome.REJECTED.wire(), ErrorCodes.FORM_SCHEMA_REJECTED, false);

		assertThat(TranscriptEntries.isSettledContextMismatch(settled)).isTrue();
		assertThat(TranscriptEntries.isSettledContextMismatch(null)).isFalse();
		assertThat(TranscriptEntries.isSettledContextMismatch(pending)).isFalse();
		assertThat(TranscriptEntries.isSettledContextMismatch(approved)).isFalse();
		assertThat(TranscriptEntries.isSettledContextMismatch(otherCode)).isFalse();
	}

	@Test
	void settledMismatchFirstMixedBatchKeepsMismatchEntryIdAndFiltersInvisibleCalls() {
		List<PendingToolCall> pendingList = List.of(
			r3Pending("m-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS, ToolOutcome.REJECTED.wire(),
				ErrorCodes.TASK_CONTEXT_MISMATCH, false),
			r3Pending("o-1", "excel_state", PendingToolCall.REJECTED_ARGUMENTS, ToolOutcome.REJECTED.wire(),
				"EXCEL_TOOL_ARGUMENTS_REJECTED", true),
			r3Pending("s-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS, ToolOutcome.REJECTED.wire(),
				ErrorCodes.FORM_SCHEMA_REJECTED, false),
			r3Pending("p-1", "generative_form", PendingToolCall.PENDING, null, null, true));
		Map<String, PendingToolCall> pendings = new LinkedHashMap<>();
		Map<String, String> statuses = new LinkedHashMap<>();
		for (PendingToolCall pending : pendingList) {
			pendings.put(pending.getToolCallId(), pending);
			statuses.put(pending.getToolCallId(), pending.getStatus());
		}
		Map<String, Object> states = TranscriptEntries.statesFrom(pendingList, statuses);
		AssistantMessage assistant = AssistantMessage.builder().content("")
			.properties(Map.of("toolCallStates", states))
			.toolCalls(pendingList.stream().map(pending -> new AssistantMessage.ToolCall(
				pending.getToolCallId(), "function", pending.getName(), "{}")).toList())
			.build();
		ToolResponseMessage toolMessage = ToolResponseMessage.builder()
			.responses(pendingList.stream().map(pending -> new ToolResponseMessage.ToolResponse(
				pending.getToolCallId(), pending.getName(), pending.getResultText())).toList())
			.build();

		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(List.of(assistant, toolMessage),
			pendings, "run-r3", 1L, false, statuses, id -> false);

		TranscriptEntry entry = entries.getFirst();
		assertThat(entry.entryId()).isEqualTo("run-r3:assistant:m-1");
		assertThat(entry.toolCalls()).extracting(TranscriptEntry.ToolCallView::id).containsExactly("o-1", "p-1");
		assertThat(entry.toolCallStates()).containsOnlyKeys("o-1", "p-1");
		assertThat(entries).extracting(TranscriptEntry::entryId)
			.noneMatch(id -> id.contains("assistant:o-1") || id.contains("assistant:p-1") || id.contains("s-1"));
		assertThat(entries).filteredOn(item -> "tool".equals(item.kind()))
			.extracting(TranscriptEntry::toolCallId).containsExactly("o-1", "p-1");
		assertThat(entries).noneMatch(item -> item.toolCalls() != null && item.toolCalls().stream()
			.anyMatch(call -> "m-1".equals(call.id()) || "s-1".equals(call.id())));
	}

	@Test
	void silentFirstMixedBatchKeepsOrdinaryEntryIdWithoutSilentNamedEntry() {
		for (String silentCode : List.of(ErrorCodes.FORM_SCHEMA_REJECTED, ErrorCodes.FORM_SLOTS_ALREADY_KNOWN)) {
			PendingToolCall silent = r3Pending("s-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS,
				ToolOutcome.REJECTED.wire(), silentCode, false);
			PendingToolCall ordinary = r3Pending("o-1", "generative_form", PendingToolCall.PENDING, null, null, true);
			Map<String, PendingToolCall> pendings = new LinkedHashMap<>();
			pendings.put("s-1", silent);
			pendings.put("o-1", ordinary);
			Map<String, String> statuses = Map.of("s-1", PendingToolCall.REJECTED_ARGUMENTS, "o-1", PendingToolCall.PENDING);
			AssistantMessage assistant = AssistantMessage.builder().content("")
				.properties(Map.of("toolCallStates", TranscriptEntries.statesFrom(List.of(silent, ordinary), statuses)))
				.toolCalls(List.of(
					new AssistantMessage.ToolCall("s-1", "function", "generative_form", "{}"),
					new AssistantMessage.ToolCall("o-1", "function", "generative_form", "{}")))
				.build();
			ToolResponseMessage toolMessage = ToolResponseMessage.builder()
				.responses(List.of(
					new ToolResponseMessage.ToolResponse("s-1", "generative_form", "silent"),
					new ToolResponseMessage.ToolResponse("o-1", "generative_form", "visible")))
				.build();

			List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(List.of(assistant, toolMessage),
				pendings, "run-r3", 1L, false, statuses, id -> false);

			assertThat(entries).as("silent code " + silentCode).isNotEmpty();
			assertThat(entries.getFirst().entryId()).isEqualTo("run-r3:assistant:o-1");
			assertThat(entries.getFirst().toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
				.containsExactly("o-1");
			assertThat(entries).extracting(TranscriptEntry::entryId).noneMatch(id -> id.contains("s-1"));
			assertThat(entries).filteredOn(item -> "tool".equals(item.kind()))
				.extracting(TranscriptEntry::toolCallId).containsExactly("o-1");
		}
	}

	@Test
	void ordinaryFirstSingleMismatchAllInvisibleAndBodyTextKeepExistingContracts() {
		PendingToolCall mismatch = r3Pending("m-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS,
			ToolOutcome.REJECTED.wire(), ErrorCodes.TASK_CONTEXT_MISMATCH, false);
		PendingToolCall ordinary = r3Pending("o-1", "excel_state", PendingToolCall.EXECUTED,
			ToolOutcome.OK.wire(), null, true);
		Map<String, PendingToolCall> pendings = new LinkedHashMap<>();
		pendings.put("o-1", ordinary);
		pendings.put("m-1", mismatch);
		Map<String, String> statuses = Map.of("o-1", PendingToolCall.EXECUTED, "m-1", PendingToolCall.REJECTED_ARGUMENTS);
		AssistantMessage ordinaryFirst = AssistantMessage.builder().content("")
			.properties(Map.of("toolCallStates", TranscriptEntries.statesFrom(List.of(ordinary, mismatch), statuses)))
			.toolCalls(List.of(
				new AssistantMessage.ToolCall("o-1", "function", "excel_state", "{}"),
				new AssistantMessage.ToolCall("m-1", "function", "generative_form", "{}")))
			.build();
		assertThat(TranscriptEntries.fromRunTerminal(List.of(ordinaryFirst), pendings, "run-r3", 1L, false,
			statuses, id -> false))
			.singleElement().satisfies(entry -> {
				assertThat(entry.entryId()).isEqualTo("run-r3:assistant:o-1");
				assertThat(entry.toolCalls()).extracting(TranscriptEntry.ToolCallView::id).containsExactly("o-1");
			});

		AssistantMessage mismatchOnly = AssistantMessage.builder().content("")
			.properties(Map.of("toolCallStates", TranscriptEntries.statesFrom(List.of(mismatch), statuses)))
			.toolCalls(List.of(new AssistantMessage.ToolCall("m-1", "function", "generative_form", "{}")))
			.build();
		assertThat(TranscriptEntries.fromRunTerminal(List.of(mismatchOnly), Map.of("m-1", mismatch), "run-r3", 1L,
			false, Map.of("m-1", PendingToolCall.REJECTED_ARGUMENTS), id -> false)).isEmpty();

		PendingToolCall silent = r3Pending("s-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS,
			ToolOutcome.REJECTED.wire(), ErrorCodes.FORM_SLOTS_ALREADY_KNOWN, false);
		AssistantMessage allInvisible = AssistantMessage.builder().content("")
			.properties(Map.of("toolCallStates", TranscriptEntries.statesFrom(List.of(mismatch, silent),
				Map.of("m-1", PendingToolCall.REJECTED_ARGUMENTS, "s-1", PendingToolCall.REJECTED_ARGUMENTS))))
			.toolCalls(List.of(
				new AssistantMessage.ToolCall("m-1", "function", "generative_form", "{}"),
				new AssistantMessage.ToolCall("s-1", "function", "generative_form", "{}")))
			.build();
		assertThat(TranscriptEntries.fromRunTerminal(List.of(allInvisible), Map.of("m-1", mismatch, "s-1", silent),
			"run-r3", 1L, false, Map.of("m-1", PendingToolCall.REJECTED_ARGUMENTS,
				"s-1", PendingToolCall.REJECTED_ARGUMENTS), id -> false)).isEmpty();

		AssistantMessage body = AssistantMessage.builder().content("只有正文").build();
		assertThat(TranscriptEntries.fromRunTerminal(List.of(body), Map.of(), "run-r3", 1L, false, Map.of(), id -> false))
			.singleElement().satisfies(entry -> {
				assertThat(entry.entryId()).isEqualTo("run-r3:assistant:text-0");
				assertThat(entry.text()).isEqualTo("只有正文");
				assertThat(entry.toolCalls()).isEmpty();
			});
	}

	private static PendingToolCall r3Pending(String toolCallId, String name, String status, String outcome,
	                                         String code, boolean transcriptVisible) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(status);
		if (outcome != null) {
			pending.setOutcome(outcome);
		}
		if (code != null) {
			pending.setCode(code);
			pending.setReason(code);
		}
		pending.setResultText("result-" + toolCallId);
		pending.setTranscriptSegmentRequired(transcriptVisible);
		if (!PendingToolCall.PENDING.equals(status)) {
			pending.setResolvedAtMs(1L);
		}
		return pending;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> castMap(Object value) {
		return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
	}

	@Test
	void startPrecheckProjectsSubmissionFileWithoutSizeField() throws Exception {
		Map<String, Object> submission = importSubmission();
		@SuppressWarnings("unchecked")
		Map<String, Object> withoutSize = new java.util.LinkedHashMap<>(
			(Map<String, Object>) ((List<?>) submission.get("files")).getFirst());
		withoutSize.remove("size");
		submission.put("files", List.of(withoutSize));
		PendingToolCall pending = importConfirmation(submission);
		pending.setStatus(PendingToolCall.APPROVED);

		var projected = confirmedProjection(TranscriptEntries.toolCallState(pending, PendingToolCall.APPROVED));

		assertThat(projected.get("files").get(0).has("size")).as("size 缺省允许（不补 0）").isFalse();
		assertThat(projected.get("files").get(0).get("uploadFileId").asText()).isEqualTo("upload-1");
	}

	@Test
	void decisionOfIsKindAwareAndCancelRejectMismatchTakePriority() {
		PendingToolCall approved = confirmPending(PendingToolCall.APPROVED);
		assertThat(TranscriptEntries.toolCallState(approved, PendingToolCall.APPROVED))
			.containsEntry("decision", "approved");
		PendingToolCall executed = confirmPending(PendingToolCall.EXECUTED);
		assertThat(TranscriptEntries.toolCallState(executed, PendingToolCall.EXECUTED))
			.containsEntry("decision", "approved");

		PendingToolCall approvedCancelled = confirmPending(PendingToolCall.APPROVED);
		approvedCancelled.setOutcome(ToolOutcome.CANCELLED.wire());
		assertThat(TranscriptEntries.toolCallState(approvedCancelled, PendingToolCall.CANCELLED))
			.as("取消优先于批准").containsEntry("decision", "cancel");

		PendingToolCall approvedMismatch = confirmPending(PendingToolCall.APPROVED);
		approvedMismatch.setOutcome(ToolOutcome.REJECTED.wire());
		approvedMismatch.setCode(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(TranscriptEntries.toolCallState(approvedMismatch, PendingToolCall.REJECTED_ARGUMENTS))
			.as("mismatch 优先于批准").containsEntry("decision", "rejected");

		PendingToolCall approvedRejected = confirmPending(PendingToolCall.APPROVED);
		approvedRejected.setOutcome(ToolOutcome.REJECTED.wire());
		assertThat(TranscriptEntries.toolCallState(approvedRejected, PendingToolCall.REJECTED))
			.as("拒绝优先于批准").containsEntry("decision", "rejected");

		PendingToolCall frontendApproved = frontendResult("{}");
		frontendApproved.setStatus(PendingToolCall.APPROVED);
		frontendApproved.setOutcome(ToolOutcome.OK.wire());
		assertThat(TranscriptEntries.toolCallState(frontendApproved, PendingToolCall.APPROVED))
			.as("非 CONFIRM 条目不得映射 approved").doesNotContainKey("decision");
	}

	@Test
	void acceptedFailedBlockedUnknownStartExportRetainsApprovedArguments() throws Exception {
		for (String outcome : List.of(ToolOutcome.FAILED.wire(), ToolOutcome.BLOCKED.wire(),
				ToolOutcome.UNKNOWN.wire())) {
			PendingToolCall pending = exportConfirmation(completeExportArguments());
			pending.setStatus(PendingToolCall.APPROVED);
			pending.setExecuted(true);
			pending.setOutcome(outcome);

			Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

			assertThat(state).containsEntry("decision", "approved");
			assertThat(confirmedProjection(state).get("fingerprint").asText())
				.as("outcome=%s", outcome).isEqualTo("sha256:abc");
		}
		PendingToolCall preBlocked = exportConfirmation(completeExportArguments());
		preBlocked.setStatus(PendingToolCall.PENDING);
		preBlocked.setOutcome(ToolOutcome.BLOCKED.wire());
		assertThat(TranscriptEntries.toolCallState(preBlocked, PendingToolCall.BLOCKED))
			.as("预批准 blocked 不得把初始 arguments 当批准证据")
			.doesNotContainKey("submittedValues").doesNotContainKey("decision");
	}

	@Test
	void acceptedFailedBlockedUnknownStartReviewKeepsPreflightSubmission() {
		for (String outcome : List.of(ToolOutcome.FAILED.wire(), ToolOutcome.BLOCKED.wire(),
				ToolOutcome.UNKNOWN.wire())) {
			Map<String, Object> preflight = startReviewPreflight();
			preflight.put("submission", Map.of("reviewerId", "102"));
			PendingToolCall pending = startReviewConfirmation(preflight);
			pending.setStatus(PendingToolCall.APPROVED);
			pending.setExecuted(true);
			pending.setOutcome(outcome);

			Map<String, Object> state = TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED);

			assertThat(state).containsEntry("decision", "approved");
			Map<String, Object> display = castMap(state.get("preflight"));
			assertThat(display).containsEntry("submission", Map.of("reviewerId", "102"));
		}
	}

	private static PendingToolCall confirmPending(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-decision");
		pending.setName(AiToolNames.START_EXPORT);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{}");
		pending.setStatus(status);
		return pending;
	}

	private static void attachLaunchFinalFact(PendingToolCall pending, String taskId, String message) {
		Map<String, Object> preflight = new java.util.LinkedHashMap<>(pending.getPreflight());
		Map<String, Object> target = new java.util.LinkedHashMap<>();
		target.put("taskId", taskId);
		target.put("jobId", "501");
		if (AiToolNames.START_PRECHECK.equals(pending.getName())) {
			target.put("mode", "EXCEL");
			target.put("defCodes", List.of("COUNTRY"));
			target.put("configSummary", "COUNTRY（配置）");
			Map<String, Object> file = new java.util.LinkedHashMap<>();
			file.put("uploadFileId", "upload-1");
			file.put("fileName", "COUNTRY.xlsx");
			file.put("size", 12);
			file.put("type", "xlsx");
			file.put("coveredDefCodes", List.of("COUNTRY"));
			target.put("files", List.of(file));
			target.put("serverFiles", List.of(Map.of("defCode", "COUNTRY", "fileName", "COUNTRY.xlsx",
					"fileType", "UPLOAD")));
		} else {
			target.put("defCodes", List.of("MERP_HTAX_SS_140"));
			target.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
			target.put("conditions", Map.of("fields", List.of()));
			target.put("conditionSummary", "不筛选（全部数据）");
		}
		preflight.put("finalFact", Map.of("target", target, "message", message));
		pending.setPreflight(preflight);
		pending.setCreatedJobId(501L);
		pending.setJobStatus("RUNNING");
		pending.setResultText(message);
	}

	private static PendingToolCall importConfirmation(Map<String, Object> submission) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("host-start-precheck-run-7-7");
		pending.setName(AiToolNames.START_PRECHECK);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":7}");
		Map<String, Object> preflight = new java.util.LinkedHashMap<>();
		preflight.put("target", Map.of("taskId", "7"));
		preflight.put("reportHash", "launch-hash");
		if (submission != null) {
			preflight.put("submission", submission);
		}
		pending.setPreflight(preflight);
		return pending;
	}

	private static Map<String, Object> importSubmission() {
		Map<String, Object> file = new java.util.LinkedHashMap<>();
		file.put("uploadFileId", "upload-1");
		file.put("fileName", "COUNTRY.xlsx");
		file.put("size", 12);
		file.put("type", "xlsx");
		file.put("coveredDefCodes", List.of("COUNTRY"));
		Map<String, Object> serverFile = new java.util.LinkedHashMap<>();
		serverFile.put("defCode", "COUNTRY");
		serverFile.put("fileName", "COUNTRY.xlsx");
		serverFile.put("fileType", "UPLOAD");
		serverFile.put("storageKey", "storage-country");
		Map<String, Object> submission = new java.util.LinkedHashMap<>();
		submission.put("mode", "EXCEL");
		submission.put("defCodes", List.of("COUNTRY"));
		submission.put("files", List.of(file));
		submission.put("serverFiles", List.of(serverFile));
		return submission;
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

	@Test
	void acceptedFailedBlockedUnknownMatrixProjectsThroughSettledStatusesAndStatesFrom() throws Exception {
		List<PendingToolCall> pendings = new ArrayList<>();
		for (String outcome : List.of(ToolOutcome.FAILED.wire(), ToolOutcome.BLOCKED.wire(),
				ToolOutcome.UNKNOWN.wire())) {
			PendingToolCall gf = frontendResult("{\"defCodes\":[\"A\"]}",
				PendingToolCall.FRONTEND_RESULT, outcome);
			gf.setToolCallId("gf-" + outcome);
			pendings.add(gf);

			PendingToolCall export = exportConfirmation(completeExportArguments());
			export.setToolCallId("export-" + outcome);
			export.setStatus(PendingToolCall.APPROVED);
			export.setExecuted(true);
			export.setOutcome(outcome);
			pendings.add(export);

			PendingToolCall precheck = importConfirmation(importSubmission());
			precheck.setToolCallId("precheck-" + outcome);
			precheck.setStatus(PendingToolCall.APPROVED);
			precheck.setExecuted(true);
			precheck.setOutcome(outcome);
			pendings.add(precheck);

			Map<String, Object> preflight = startReviewPreflight();
			preflight.put("submission", Map.of("reviewerId", "102"));
			PendingToolCall review = startReviewConfirmation(preflight);
			review.setToolCallId("review-" + outcome);
			review.setStatus(PendingToolCall.APPROVED);
			review.setExecuted(true);
			review.setOutcome(outcome);
			pendings.add(review);
		}

		Map<String, String> statuses = TranscriptEntries.settledStatuses(pendings, id -> false);
		Map<String, Object> states = TranscriptEntries.statesFrom(pendings, statuses);

		for (String outcome : List.of(ToolOutcome.FAILED.wire(), ToolOutcome.BLOCKED.wire(),
				ToolOutcome.UNKNOWN.wire())) {
			String expectedConfirmStatus = ToolOutcome.BLOCKED.wire().equals(outcome)
				? PendingToolCall.BLOCKED : PendingToolCall.EXECUTED;

			String gfId = "gf-" + outcome;
			assertThat(statuses.get(gfId)).isEqualTo(PendingToolCall.FRONTEND_RESULT);
			Map<String, Object> gfState = castMap(states.get(gfId));
			assertThat(gfState).containsEntry("status", PendingToolCall.FRONTEND_RESULT)
				.containsEntry("outcome", outcome)
				.containsEntry("kind", PendingToolCall.KIND_FRONTEND)
				.containsEntry("submittedValues", "{\"defCodes\":[\"A\"]}")
				.containsEntry("transcriptSegmentRequired", true)
				.doesNotContainKey("decision");

			String exportId = "export-" + outcome;
			assertThat(statuses.get(exportId)).as("export %s", outcome).isEqualTo(expectedConfirmStatus);
			Map<String, Object> exportState = castMap(states.get(exportId));
			assertThat(exportState).containsEntry("status", expectedConfirmStatus)
				.containsEntry("outcome", outcome)
				.containsEntry("decision", "approved")
				.containsKey("submittedValues");
			assertThat(confirmedProjection(exportState).get("fingerprint").asText()).isEqualTo("sha256:abc");

			String precheckId = "precheck-" + outcome;
			assertThat(statuses.get(precheckId)).isEqualTo(expectedConfirmStatus);
			Map<String, Object> precheckState = castMap(states.get(precheckId));
			assertThat(precheckState).containsEntry("status", expectedConfirmStatus)
				.containsEntry("outcome", outcome)
				.containsEntry("decision", "approved")
				.containsKey("submittedValues");
			assertThat(confirmedProjection(precheckState).get("mode").asText()).isEqualTo("EXCEL");
			assertThat(confirmedProjection(precheckState).get("defCodes").get(0).asText()).isEqualTo("COUNTRY");

			String reviewId = "review-" + outcome;
			assertThat(statuses.get(reviewId)).isEqualTo(expectedConfirmStatus);
			Map<String, Object> reviewState = castMap(states.get(reviewId));
			assertThat(reviewState).containsEntry("status", expectedConfirmStatus)
				.containsEntry("outcome", outcome)
				.containsEntry("decision", "approved")
				.doesNotContainKey("submittedValues");
			assertThat(castMap(reviewState.get("preflight")).get("submission"))
				.isEqualTo(Map.of("reviewerId", "102"));
		}
	}

	@Test
	void contextMismatchPendingProjectsExactSettledHistoryShapeWithoutVisibleSegment() {
		PendingToolCall mismatch = importConfirmation(importSubmission());
		mismatch.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
		mismatch.setOutcome(ToolOutcome.REJECTED.wire());
		mismatch.setCode(ErrorCodes.TASK_CONTEXT_MISMATCH);
		mismatch.setReason(ErrorCodes.TASK_CONTEXT_MISMATCH);
		mismatch.setTranscriptSegmentRequired(false);
		mismatch.setExecuted(false);
		mismatch.setResultText("TASK_CONTEXT_MISMATCH：本次调用未执行");

		Map<String, String> statuses = TranscriptEntries.settledStatuses(List.of(mismatch), id -> false);
		Map<String, Object> states = TranscriptEntries.statesFrom(List.of(mismatch), statuses);

		assertThat(statuses).containsEntry("host-start-precheck-run-7-7", PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(TranscriptEntries.isSettledContextMismatch(mismatch)).isTrue();
		assertThat(mismatch.isExecuted()).isFalse();
		Map<String, Object> state = castMap(states.get("host-start-precheck-run-7-7"));
		assertThat(state).containsEntry("status", PendingToolCall.REJECTED_ARGUMENTS)
			.containsEntry("outcome", ToolOutcome.REJECTED.wire())
			.containsEntry("code", ErrorCodes.TASK_CONTEXT_MISMATCH)
			.containsEntry("decision", "rejected")
			.containsEntry("transcriptSegmentRequired", false)
			.doesNotContainKey("submittedValues");
	}

}
