package com.example.configmgr.ai.history;

import com.example.configmgr.ai.run.PendingToolCall;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Redis 执行 {@code TRANSCRIPT_CANONICAL_UPSERT_FENCED}：APPROVED/running 状态更新时，
 * start_review 已写入 {@code preflight.submission} 的权威复核人不得被后写的不含 submission 的
 * 状态载荷覆盖丢失。
 */
class ConversationTranscriptStoreRedisMergeTest {

	private static final String HOST = "127.0.0.1";

	private static final int PORT = 6379;

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private LettuceConnectionFactory factory;

	private StringRedisTemplate redis;

	private ConversationTranscriptStore store;

	private String sessionId;

	@BeforeEach
	void setUp() {
		this.factory = new LettuceConnectionFactory(HOST, PORT);
		this.factory.afterPropertiesSet();
		this.factory.start();
		this.redis = new StringRedisTemplate(this.factory);
		this.redis.afterPropertiesSet();
		this.store = new ConversationTranscriptStore(this.redis, Duration.ofHours(1));
		this.sessionId = String.valueOf(Math.abs(UUID.randomUUID().getLeastSignificantBits() % 1_000_000_000L) + 1_000_000L);
	}

	@AfterEach
	void tearDown() {
		if (this.redis != null) {
			this.redis.delete(List.of(
					ConversationTranscriptStore.dataKey(this.sessionId, TENANT, USER),
					ConversationTranscriptStore.orderKey(this.sessionId, TENANT, USER),
					ConversationTranscriptStore.metaKey(this.sessionId, TENANT, USER),
					ConversationTranscriptStore.truncatedKey(this.sessionId, TENANT, USER)));
		}
		if (this.factory != null) {
			this.factory.destroy();
		}
	}

	@Test
	void approvedRunningAndTerminalMergesRetainStartReviewSubmission() {
		Map<String, Object> withSubmission = Map.of(
				"target", Map.of("review", Map.of("taskId", "3", "precheckJobId", "41")),
				"impact", "批准后把当前任务提交给所选复核人。",
				"submission", Map.of("reviewerId", "102"));
		Map<String, Object> withoutSubmission = Map.of(
				"target", Map.of("review", Map.of("taskId", "3", "precheckJobId", "41")),
				"impact", "批准后把当前任务提交给所选复核人。");

		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(reviewAssistant("APPROVED", 10L, withSubmission)), 1L)).isTrue();
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(reviewAssistant("APPROVED", 20L, withoutSubmission)), 1L)).isTrue();
		assertThat(submissionReviewerId()).as("同一 APPROVED/运行中状态更新不得丢 submission").isEqualTo("102");

		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(reviewAssistant("EXECUTED", 30L, withoutSubmission)), 1L)).isTrue();
		assertThat(submissionReviewerId()).as("终态更新同样保留已受理选择").isEqualTo("102");
	}

	@Test
	void terminalMismatchStateOverridesPendingAndRetainsBatchCallsAndPreflight() {
		List<TranscriptEntry.ToolCallView> calls = List.of(
				new TranscriptEntry.ToolCallView("cm", "function", "generative_form", "{}"),
				new TranscriptEntry.ToolCallView("cv", "function", "excel_state", "{}"));
		Map<String, Object> mismatchPending = new LinkedHashMap<>();
		mismatchPending.put("status", "PENDING");
		mismatchPending.put("transcriptSegmentRequired", true);
		mismatchPending.put("kind", "FRONTEND");
		mismatchPending.put("userTextCode", "TOOL_RESULT_UNCERTAIN");
		mismatchPending.put("preflight", Map.of("target", Map.of("taskId", "42"), "impact", "impact"));
		Map<String, Object> visiblePending = new LinkedHashMap<>();
		visiblePending.put("status", "PENDING");
		visiblePending.put("transcriptSegmentRequired", true);
		visiblePending.put("kind", "FRONTEND");
		TranscriptEntry parkAssistant = TranscriptEntries.assistant("run-cm", 1L, 10L, "", calls,
				Map.of("cm", mismatchPending, "cv", visiblePending));
		TranscriptEntry parkTool = TranscriptEntries.tool("run-cm", 1L, 10L, "cm", "generative_form",
				"FRONTEND", "PENDING", null).withOutcome("unknown", null, null, null, null);
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER, List.of(parkAssistant, parkTool), 1L))
				.isTrue();

		Map<String, Object> mismatchTerminal = new LinkedHashMap<>();
		mismatchTerminal.put("status", "REJECTED_ARGUMENTS");
		mismatchTerminal.put("outcome", "rejected");
		mismatchTerminal.put("code", "TASK_CONTEXT_MISMATCH");
		mismatchTerminal.put("transcriptSegmentRequired", false);
		mismatchTerminal.put("decision", "rejected");
		TranscriptEntry settledAssistant = TranscriptEntries.assistant("run-cm", 1L, 20L, "", calls,
				Map.of("cm", mismatchTerminal));
		TranscriptEntry settledTool = TranscriptEntries.tool("run-cm", 1L, 20L, "cm", "generative_form",
				"FRONTEND", "REJECTED_ARGUMENTS", "本次调用未执行").withOutcome("rejected", null, null, null, null);
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(settledAssistant, settledTool), 1L)).isTrue();

		ConversationTranscriptStore.ReadPage page = this.store.readPage(this.sessionId, TENANT, USER, null, 500);
		assertThat(page.entries()).hasSize(2);
		TranscriptEntry assistant = page.entries().stream()
				.filter(entry -> "assistant".equals(entry.kind())).findFirst().orElseThrow();
		assertThat(assistant.entryId()).isEqualTo(parkAssistant.entryId());
		assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
				.containsExactly("cm", "cv");
		assertThat(assistant.toolCallStates()).containsKeys("cm", "cv");
		Map<?, ?> mismatchState = (Map<?, ?>) assistant.toolCallStates().get("cm");
		assertThat(mismatchState.get("status")).isEqualTo("REJECTED_ARGUMENTS");
		assertThat(mismatchState.get("outcome")).isEqualTo("rejected");
		assertThat(mismatchState.get("code")).isEqualTo("TASK_CONTEXT_MISMATCH");
		assertThat(mismatchState.get("transcriptSegmentRequired")).isEqualTo(false);
		Map<?, ?> retainedPreflight = (Map<?, ?>) mismatchState.get("preflight");
		assertThat(retainedPreflight).isNotNull();
		assertThat(retainedPreflight.get("impact")).isEqualTo("impact");
		Map<?, ?> visibleState = (Map<?, ?>) assistant.toolCallStates().get("cv");
		assertThat(visibleState.get("status")).isEqualTo("PENDING");
		TranscriptEntry tool = page.entries().stream()
				.filter(entry -> "tool".equals(entry.kind())).findFirst().orElseThrow();
		assertThat(tool.status()).isEqualTo("REJECTED_ARGUMENTS");
		assertThat(tool.outcome()).isEqualTo("rejected");
	}

	@Test
	void mismatchFirstTerminalProjectionMergesIntoSameAssistantEntryWithoutCrossIdDuplicateOrPreflightLoss() {
		List<TranscriptEntry.ToolCallView> calls = List.of(
				new TranscriptEntry.ToolCallView("m-1", "function", "generative_form", "{}"),
				new TranscriptEntry.ToolCallView("o-1", "function", "excel_state", "{}"),
				new TranscriptEntry.ToolCallView("p-1", "function", "generative_form", "{}"));
		Map<String, Object> mismatchPending = new LinkedHashMap<>();
		mismatchPending.put("status", "PENDING");
		mismatchPending.put("transcriptSegmentRequired", true);
		mismatchPending.put("userTextCode", "TOOL_RESULT_UNCERTAIN");
		mismatchPending.put("preflight", Map.of("target", Map.of("taskId", "42"), "impact", "impact"));
		Map<String, Object> ordinaryState = new LinkedHashMap<>();
		ordinaryState.put("status", "EXECUTED");
		ordinaryState.put("outcome", "ok");
		Map<String, Object> pendingState = new LinkedHashMap<>();
		pendingState.put("status", "PENDING");
		pendingState.put("transcriptSegmentRequired", true);
		Map<String, Object> parkStates = new LinkedHashMap<>();
		parkStates.put("m-1", mismatchPending);
		parkStates.put("o-1", ordinaryState);
		parkStates.put("p-1", pendingState);
		TranscriptEntry park = TranscriptEntries.assistant("run-r3", 1L, 10L, "", calls, parkStates);
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER, List.of(park), 1L)).isTrue();

		Map<String, Object> mismatchTerminal = new LinkedHashMap<>();
		mismatchTerminal.put("status", "REJECTED_ARGUMENTS");
		mismatchTerminal.put("outcome", "rejected");
		mismatchTerminal.put("code", "TASK_CONTEXT_MISMATCH");
		mismatchTerminal.put("transcriptSegmentRequired", false);
		mismatchTerminal.put("decision", "rejected");
		TranscriptEntry batchRewrite = TranscriptEntries.assistant("run-r3", 1L, 15L, "", calls,
				Map.of("m-1", mismatchTerminal));
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER, List.of(batchRewrite), 1L)).isTrue();

		PendingToolCall mismatch = r3Pending("m-1", "generative_form", PendingToolCall.REJECTED_ARGUMENTS,
				"rejected", "TASK_CONTEXT_MISMATCH", false);
		PendingToolCall ordinary = r3Pending("o-1", "excel_state", PendingToolCall.EXECUTED, "ok", null, true);
		PendingToolCall pendingFront = r3Pending("p-1", "generative_form", PendingToolCall.FRONTEND_RESULT,
				"ok", null, true);
		Map<String, PendingToolCall> pendings = new LinkedHashMap<>();
		pendings.put("m-1", mismatch);
		pendings.put("o-1", ordinary);
		pendings.put("p-1", pendingFront);
		Map<String, String> statuses = Map.of("m-1", PendingToolCall.REJECTED_ARGUMENTS,
				"o-1", PendingToolCall.EXECUTED, "p-1", PendingToolCall.FRONTEND_RESULT);
		AssistantMessage assistant = AssistantMessage.builder().content("")
				.properties(Map.of("toolCallStates", TranscriptEntries.statesFrom(
						List.of(mismatch, ordinary, pendingFront), statuses)))
				.toolCalls(List.of(
						new AssistantMessage.ToolCall("m-1", "function", "generative_form", "{}"),
						new AssistantMessage.ToolCall("o-1", "function", "excel_state", "{}"),
						new AssistantMessage.ToolCall("p-1", "function", "generative_form", "{}")))
				.build();
		List<TranscriptEntry> terminalEntries = TranscriptEntries.fromRunTerminal(List.of(assistant), pendings,
				"run-r3", 1L, false, statuses, id -> false);
		TranscriptEntry terminalAssistant = terminalEntries.getFirst();
		assertThat(terminalAssistant.entryId()).isEqualTo(park.entryId());
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER, List.of(terminalAssistant), 1L)).isTrue();

		ConversationTranscriptStore.ReadPage page = this.store.readPage(this.sessionId, TENANT, USER, null, 500);
		assertThat(page.entries()).hasSize(1);
		TranscriptEntry merged = page.entries().getFirst();
		assertThat(merged.entryId()).isEqualTo("run-r3:assistant:m-1");
		assertThat(merged.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
				.containsExactlyInAnyOrder("m-1", "o-1", "p-1");
		assertThat(merged.toolCalls().stream().map(TranscriptEntry.ToolCallView::id)
				.filter(id -> !"m-1".equals(id)).toList()).containsExactly("o-1", "p-1");
		assertThat(merged.toolCallStates()).containsOnlyKeys("m-1", "o-1", "p-1");
		Map<?, ?> mismatchState = (Map<?, ?>) merged.toolCallStates().get("m-1");
		assertThat(mismatchState.get("status")).isEqualTo("REJECTED_ARGUMENTS");
		assertThat(mismatchState.get("outcome")).isEqualTo("rejected");
		assertThat(mismatchState.get("code")).isEqualTo("TASK_CONTEXT_MISMATCH");
		assertThat(mismatchState.get("transcriptSegmentRequired")).isEqualTo(false);
		assertThat(((Map<?, ?>) mismatchState.get("preflight")).get("impact")).isEqualTo("impact");
		assertThat(((Map<?, ?>) merged.toolCallStates().get("p-1")).get("status"))
				.isEqualTo("FRONTEND_RESULT");
	}

	private PendingToolCall r3Pending(String toolCallId, String name, String status, String outcome,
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

	private TranscriptEntry reviewAssistant(String status, long atMs, Map<String, Object> preflight) {
		List<TranscriptEntry.ToolCallView> calls = List.of(
				new TranscriptEntry.ToolCallView("sr-1", "function", "start_review", "{}"));
		Map<String, Object> state = new LinkedHashMap<>();
		state.put("status", status);
		state.put("kind", "CONFIRM");
		state.put("decision", "approved");
		state.put("preflight", preflight);
		return TranscriptEntries.assistant("run-sr", 1L, atMs, "", calls, Map.of("sr-1", state));
	}

	private String submissionReviewerId() {
		ConversationTranscriptStore.ReadPage page =
				this.store.readPage(this.sessionId, TENANT, USER, null, 500);
		assertThat(page.entries()).hasSize(1);
		Map<?, ?> state = (Map<?, ?>) page.entries().getFirst().toolCallStates().get("sr-1");
		Map<?, ?> preflight = (Map<?, ?>) state.get("preflight");
		Map<?, ?> submission = (Map<?, ?>) preflight.get("submission");
		return submission == null ? null : String.valueOf(submission.get("reviewerId"));
	}
}
