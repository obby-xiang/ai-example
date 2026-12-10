package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 终态 transcript 写点的**现行契约**：条目只来自 {@link UiRunProjector} 的唯一投影，
 * 经 {@link TerminalOutbox} / {@link TerminalOutboxRelay} 落展示历史。
 *
 * <p>旧 {@code ResilientChatService} 私有写点（recordTranscriptUser / isRecordTranscript /
 * recordTranscriptFromSnapshot / appendTerminalEntries）已删除，本类不再反射调用它们；
 * 只保留仍描述用户可见/持久化语义的场景：用户原文回填与 entryId、取消/拒绝回执与 segments
 * 归属、纯思考时间线、模型/宿主工具归属，以及 outbox 按 entryId 幂等转发。
 */
class TranscriptWritePointsTest {

	private static final String RUN_ID = "run-tx-wiring";

	private static final String SESSION_ID = "s-tx-wiring";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final RunStore store = mock(RunStore.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	@Test
	void terminalProjectionBackfillsUserTextWithStableEntryIdAndTurnOrder() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("message_start", "kind", "text"), 2L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "答"), 3L);
		projector.recordFrame(frame("message_end", "kind", "text"), 4L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "原话", 600L, 500L));

		assertThat(entries).extracting(TranscriptEntry::kind).containsExactly("user", "assistant");
		TranscriptEntry user = entries.getFirst();
		assertThat(user.entryId()).isEqualTo(RUN_ID + ":user");
		assertThat(user.text()).isEqualTo("原话");
		assertThat(user.turnStartedAtMs())
			.as("用户条目排序键早于终态建快照时刻（终态补写不排到工具卡之后）")
			.isEqualTo(500L);
		assertThat(entries.get(1).text()).isEqualTo("答");
	}

	@Test
	void cancelledProjectionKeepsStoppedAssistantRejectedToolAndSegments() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("message_start", "kind", "reasoning"), 2L);
		projector.recordFrame(frame("delta", "kind", "reasoning", "text", "前置思考"), 3L);
		projector.recordFrame(frame("message_end", "kind", "reasoning"), 4L);
		projector.recordFrame(frame("message_start", "kind", "text"), 5L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "半截"), 6L);
		projector.recordFrame(frame("message_end", "kind", "text"), 7L);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-rejected", "name", "create_task",
				"kind", PendingToolCall.KIND_CONFIRM, "args", "{\"revision\":3}"), 8L);
		projector.recordFrame(frame("tool_result", "toolCallId", "call-rejected", "result", "已拒绝",
				"status", PendingToolCall.REJECTED, "outcome", "rejected", "executed", false), 9L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.CANCELLED, null, null, false, "原话", 600L, 500L));

		assertThat(entries).extracting(TranscriptEntry::kind).containsExactly("user", "assistant", "tool");
		TranscriptEntry assistant = entries.get(1);
		assertThat(assistant.stopped()).as("取消终态保留已停止的 assistant").isTrue();
		assertThat(assistant.text()).isEqualTo("半截");
		assertThat(assistant.reasoning()).isEqualTo("前置思考");
		assertThat(assistant.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
		assertThat(assistant.toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("call-rejected"));
		assertThat(assistant.toolCallStates().get("call-rejected")).asString().contains("REJECTED");
		TranscriptEntry tool = entries.get(2);
		assertThat(tool).extracting(TranscriptEntry::toolCallId, TranscriptEntry::status, TranscriptEntry::result)
			.containsExactly("call-rejected", PendingToolCall.REJECTED, "已拒绝");
	}

	@Test
	void cancelledReasoningOnlyProjectionKeepsStoppedAssistantAndSingleToolCard() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("message_start", "kind", "reasoning"), 2L);
		projector.recordFrame(frame("delta", "kind", "reasoning", "text", "只想了没答"), 3L);
		projector.recordFrame(frame("message_end", "kind", "reasoning"), 4L);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-reasoning", "name", "list_tasks",
				"kind", PendingToolCall.KIND_BACKEND, "args", "{}"), 5L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.CANCELLED, null, null, false, "原话", 600L, 500L));

		assertThat(entries).extracting(TranscriptEntry::kind).containsExactly("user", "assistant", "tool");
		TranscriptEntry assistant = entries.get(1);
		assertThat(assistant.stopped()).isTrue();
		assertThat(assistant.text()).isEmpty();
		assertThat(assistant.reasoning()).isEqualTo("只想了没答");
		assertThat(assistant.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "tool");
		assertThat(assistant.toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("call-reasoning"));
		assertThat(entries).filteredOn(entry -> "call-reasoning".equals(entry.toolCallId()))
			.as("取消后只思考的轮次不得重复工具条目")
			.hasSize(1);
	}

	@Test
	void rejectedToolKeepsAuthoritativeArgumentsAndEntryId() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("tool_start", "toolCallId", "export-rejected", "name", "start_export",
				"kind", PendingToolCall.KIND_CONFIRM,
				"args", "{\"taskId\":7,\"revision\":3,\"items\":[{\"defCode\":\"CURRENCY\"}]}"), 2L);
		projector.recordFrame(frame("tool_result", "toolCallId", "export-rejected", "result", "用户拒绝，未执行",
				"status", PendingToolCall.REJECTED, "outcome", "rejected", "executed", false), 3L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.CANCELLED, null, null, false, "原话", 600L, 500L));

		TranscriptEntry assistant = entries.stream()
			.filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
			.findFirst().orElseThrow();
		assertThat(assistant.entryId()).isEqualTo(RUN_ID + ":assistant:export-rejected");
		assertThat(assistant.text()).as("host 工具条目只有工具段，没有正文").isEmpty();
		assertThat(assistant.reasoning()).as("host 工具条目不得携带思考").isEmpty();
		assertThat(assistant.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("tool");
		assertThat(assistant.segments().getFirst().toolCallId()).isEqualTo("export-rejected");
		assertThat(assistant.toolCalls().getFirst().arguments()).contains("\"revision\":3");
		assertThat(assistant.toolCallStates().get("export-rejected")).asString().contains("REJECTED");
		assertThat(entries).filteredOn(entry -> "export-rejected".equals(entry.toolCallId())).hasSize(1);
	}

	@Test
	void cancelledWithoutVisibleContentWritesOnlyTheUserEntry() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.CANCELLED, null, null, false, "原话", 600L, 500L));

		assertThat(entries).singleElement().satisfies(entry -> {
			assertThat(entry.kind()).isEqualTo("user");
			assertThat(entry.text()).isEqualTo("原话");
		});
	}

	@Test
	void reasoningOnlyToolKeepsCompleteTimelineAndFrameTimesWithoutArchive() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("message_start", "kind", "reasoning"), 2L);
		projector.recordFrame(frame("delta", "kind", "reasoning", "text", "首个创建前的真实长思考"), 3L);
		projector.recordFrame(frame("delta", "kind", "reasoning", "text", "（续）"), 4L);
		projector.recordFrame(frame("message_end", "kind", "reasoning"), 5L);
		projector.recordFrame(frame("tool_start", "toolCallId", "create-reasoning-only", "name", "create_task",
				"kind", PendingToolCall.KIND_CONFIRM, "args", "{}"), 6L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "原话", 600L, 500L));

		TranscriptEntry assistant = entries.stream()
			.filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
			.findFirst().orElseThrow();
		assertThat(assistant.text()).isEmpty();
		assertThat(assistant.reasoning()).isEqualTo("首个创建前的真实长思考（续）");
		assertThat(assistant.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "tool");
		TranscriptEntry.SegmentView reasoning = assistant.segments().getFirst();
		assertThat(reasoning.text()).isEqualTo("首个创建前的真实长思考（续）");
		assertThat(reasoning.startedAt()).isEqualTo(1000L);
		assertThat(reasoning.endedAt()).isEqualTo(1000L);
		assertThat(reasoning.lastFrameAt()).isEqualTo(1000L);
	}

	@Test
	void reasoningTailAfterToolIsNotLostAndEachAssistantOwnsItsTool() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("message_start", "kind", "reasoning"), 2L);
		projector.recordFrame(frame("delta", "kind", "reasoning", "text", "思考一"), 3L);
		projector.recordFrame(frame("message_end", "kind", "reasoning"), 4L);
		projector.recordFrame(frame("message_start", "kind", "text"), 5L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "正文一"), 6L);
		projector.recordFrame(frame("message_end", "kind", "text"), 7L);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-1", "name", "list_tasks",
				"kind", PendingToolCall.KIND_BACKEND, "args", "{}"), 8L);
		// park 尾段：工具已 start 后仍到达的 reasoning，不得因归档前缀/切段而丢失。
		projector.recordFrame(frame("delta", "kind", "reasoning", "text", "思考二"), 9L);
		projector.recordFrame(frame("message_start", "kind", "text"), 10L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "正文二"), 11L);
		projector.recordFrame(frame("message_end", "kind", "text"), 12L);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-2", "name", "list_tasks",
				"kind", PendingToolCall.KIND_BACKEND, "args", "{}"), 13L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "原话", 600L, 500L));
		List<TranscriptEntry> assistants = entries.stream()
			.filter(entry -> "assistant".equals(entry.kind())).toList();

		assertThat(assistants).hasSize(2);
		assertThat(assistants.get(0).reasoning()).isEqualTo("思考一");
		assertThat(assistants.get(0).toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("call-1"));
		assertThat(assistants.get(0).segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
		assertThat(assistants.get(1).reasoning()).isEqualTo("思考二");
		assertThat(assistants.get(1).text()).isEqualTo("正文二");
		assertThat(assistants.get(1).toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("call-2"));
		assertThat(assistants.get(1).segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
	}

	@Test
	void pendingToolStartProjectsAssistantAndPendingToolCard() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-pending", "name", "list_tasks",
				"kind", PendingToolCall.KIND_BACKEND, "args", "{}"), 2L);

		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "原话", 600L, 500L));

		assertThat(entries).extracting(TranscriptEntry::kind).containsExactly("user", "assistant", "tool");
		TranscriptEntry assistant = entries.get(1);
		assertThat(assistant.toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("call-pending"));
		assertThat(assistant.toolCallStates().get("call-pending")).asString()
			.contains(PendingToolCall.PENDING);
		TranscriptEntry tool = entries.get(2);
		assertThat(tool).extracting(TranscriptEntry::toolCallId, TranscriptEntry::status)
			.containsExactly("call-pending", PendingToolCall.PENDING);
	}

	@Test
	void terminalOutboxRelayWritesProjectorEntriesIdempotentlyByEntryId() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", SESSION_ID), 1L);
		projector.recordFrame(frame("message_start", "kind", "text"), 2L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "答"), 3L);
		projector.recordFrame(frame("message_end", "kind", "text"), 4L);
		List<TranscriptEntry> entries = projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "原话", 600L, 500L));
		TerminalOutbox outbox = new TerminalOutbox(RUN_ID, SESSION_ID, TENANT, USER, 0L, RunSnapshot.DONE, 2L,
				entries, false, 1L);
		RunStore store = mock(RunStore.class);
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);

		when(transcript.readPage(SESSION_ID, TENANT, USER, null, 500))
			.thenReturn(page(List.of(entries.getFirst())));
		when(transcript.append(eq(SESSION_ID), eq(TENANT), eq(USER), any(), eq(0L))).thenReturn(true);

		TerminalOutboxRelay.Result partial = relay.relay(outbox, false);

		assertThat(partial.completed()).isFalse();
		ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass(List.class);
		verify(transcript).append(eq(SESSION_ID), eq(TENANT), eq(USER), appended.capture(), eq(0L));
		assertThat(appended.getValue()).extracting(TranscriptEntry::entryId)
			.as("已确认的用户条目不得重复写入，只补缺失的 assistant")
			.containsExactly(entries.get(1).entryId());

		when(transcript.readPage(SESSION_ID, TENANT, USER, null, 500))
			.thenReturn(page(entries));
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID)).thenReturn(true);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);

		TerminalOutboxRelay.Result completed = relay.relay(outbox, false);

		assertThat(completed.completed()).isTrue();
		assertThat(completed.historyComplete()).isTrue();
		verify(store).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store).clearSessionCurrentStrict(SESSION_ID, RUN_ID);
		verify(store).deleteTerminalOutbox(RUN_ID, 0L);
		verify(transcript, times(1)).append(eq(SESSION_ID), eq(TENANT), eq(USER), any(), eq(0L));
	}

	@Test
	void parkBatchFlushesReasoningTailBeforeSuspendSaveAndTranscript() throws Exception {
		InMemoryFrameStore frames = new InMemoryFrameStore();
		UiSnapshotTestWiring.readSnapshotsFrom(this.store, frames);
		RunRegistry runRegistry = mock(RunRegistry.class);
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, frames,
				Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				SseWriteBudget.direct(), null, null, new ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(out, "deliveryIdentity",
				new com.example.configmgr.ai.tenant.TenantUser(TENANT, USER));
		when(runRegistry.find(RUN_ID)).thenReturn(out);
		when(runRegistry.of(RUN_ID)).thenReturn(out);
		ConfirmGate gate = mock(ConfirmGate.class);
		when(gate.canPublishRequestsAheadOfLoop()).thenReturn(false);
		SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, runRegistry, gate,
				mock(ToolRegistry.class), this.codec, mock(ToolActivityBeacon.class),
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties), List.of());
		manager.setConversationTranscriptStore(this.transcript);
		RunSnapshot snapshot = snapshot();
		when(this.store.get(RUN_ID)).thenReturn(snapshot);
		when(this.store.isWritePermitted(eq(RUN_ID), eq("transcript"))).thenReturn(true);
		String reasoningPrefix = "推".repeat(366);
		String reasoningTail = "理".repeat(32);
		String reasoning = reasoningPrefix + reasoningTail;
		PendingToolCall pending = pending("park-1");
		AssistantMessage assistant = AssistantMessage.builder().content("")
				.properties(Map.of("reasoningContent", reasoning))
				.toolCalls(List.of(new AssistantMessage.ToolCall("park-1", "function", "list_tasks", "{}")))
				.build();
		for (String chunk : chunks(reasoningPrefix, 64)) {
			out.reasoningDelta(chunk);
		}
		out.toolStart(pending);
		out.reasoningDelta(reasoningTail);

		Prompt prompt = new Prompt(List.of(new UserMessage("原话")));
		Class<?> stateClass = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$ToolBatchState");
		Class<?> budgetClass = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$ModelWriteBudget");
		java.lang.reflect.Constructor<?> ctor = stateClass.getDeclaredConstructor(SpToolCallingManager.class,
				String.class, RunSnapshot.class, Prompt.class, AssistantMessage.class, AiContext.class,
				SseChatEmitter.class, budgetClass, boolean.class);
		ctor.setAccessible(true);
		Object state = ctor.newInstance(manager, RUN_ID, snapshot, prompt, assistant, AiContext.empty(), out,
				null, false);
		java.lang.reflect.Field suspendedField = stateClass.getDeclaredField("suspended");
		suspendedField.setAccessible(true);
		@SuppressWarnings("unchecked")
		List<PendingToolCall> suspended = (List<PendingToolCall>) suspendedField.get(state);
		suspended.add(pending);

		List<int[]> saveLengths = new ArrayList<>();
		doAnswer(invocation -> {
			saveLengths.add(deltaLengths(frames.readFrom(RUN_ID, 0L, 0)));
			return null;
		}).when(this.store).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), eq(this.codec), any());
		List<int[]> appendLengths = new ArrayList<>();
		doAnswer(invocation -> {
			appendLengths.add(deltaLengths(frames.readFrom(RUN_ID, 0L, 0)));
			return true;
		}).when(this.transcript).append(anyString(), anyLong(), anyLong(), any(), anyLong());

		ReflectionTestUtils.invokeMethod(manager, "persistSuspendedBatch", state, List.of(pending));

		assertThat(saveLengths).singleElement().satisfies(lengths -> {
			assertThat(lengths[0]).as("saveSuspended 前归档 reasoning 已含尾段").isEqualTo(398);
			assertThat(lengths[1]).as("saveSuspended 前尚无正文").isZero();
		});
		assertThat(appendLengths).singleElement().satisfies(lengths -> {
			assertThat(lengths[0]).as("park transcript 回调时归档 reasoning 已含尾段").isEqualTo(398);
			assertThat(lengths[1]).as("park transcript 回调时尚无正文").isZero();
		});
	}

	@Test
	void parkTranscriptIsSkippedWhenSnapshotHasNoIdentity() {
		SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, mock(RunRegistry.class),
				mock(ConfirmGate.class), mock(ToolRegistry.class), this.codec, mock(ToolActivityBeacon.class),
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties), List.of());
		manager.setConversationTranscriptStore(this.transcript);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(0L);
		snapshot.setUserId(0L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		PendingToolCall pending = pending("anon-park");
		AssistantMessage assistant = AssistantMessage.builder().content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall("anon-park", "function", "list_tasks", "{}")))
				.build();

		ReflectionTestUtils.invokeMethod(manager, "recordPendingTranscript", RUN_ID, snapshot,
				new Prompt(List.of(new UserMessage("原话"))), assistant, List.of(pending));

		verify(this.transcript, never()).append(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelUsesLatestRejectedPendingArgumentsInsteadOfStaleSnapshot() throws Exception {
		String stale = "{\"taskId\":7,\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{\"code\":\"CNY\",\"name\":\"旧名称\"}}],\"revision\":2}";
		String latest = "{\"taskId\":7,\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{\"code\":\"EUR\",\"name\":\"欧元\"}}],\"currentValues\":[{\"defCode\":\"CURRENCY\",\"conditions\":{\"code\":\"EUR\",\"name\":\"欧元\"}}],\"revision\":3}";
		PendingToolCall inFlight = new PendingToolCall();
		inFlight.setToolCallId("export-rejected");
		inFlight.setName("start_export");
		inFlight.setKind(PendingToolCall.KIND_CONFIRM);
		inFlight.setStatus(PendingToolCall.PENDING);
		inFlight.setArguments(stale);
		PendingToolCall settled = new PendingToolCall();
		settled.setToolCallId("export-rejected");
		settled.setName("start_export");
		settled.setKind(PendingToolCall.KIND_CONFIRM);
		settled.setStatus(PendingToolCall.REJECTED);
		settled.setOutcome("rejected");
		settled.setArguments(latest);
		settled.setResultText("用户拒绝，未执行");
		RunSnapshot snapshot = cancellationSnapshot(List.of(new UserMessage("原话")));
		snapshot.setInFlightToolCalls(List.of(inFlight));
		when(this.store.pending(RUN_ID, "export-rejected")).thenReturn(settled);

		ReflectionTestUtils.invokeMethod(newChatService(), "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator(""), 1, snapshot, "", true, null);

		List<Message> cancelled = this.codec.deserializeAll(snapshot.getMessageJson());
		AssistantMessage assistant = cancelled.stream().filter(message -> message instanceof AssistantMessage candidate
				&& candidate.hasToolCalls()).map(AssistantMessage.class::cast).findFirst().orElseThrow();
		assertThat(assistant.getToolCalls().getFirst().arguments()).isEqualTo(latest);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(settled.getCreatedJobId()).isNull();
	}

	@Test
	void cancelWithoutSettledPendingKeepsSnapshotArguments() throws Exception {
		PendingToolCall inFlight = new PendingToolCall();
		inFlight.setToolCallId("snapshot-only");
		inFlight.setName("start_export");
		inFlight.setKind(PendingToolCall.KIND_CONFIRM);
		inFlight.setStatus(PendingToolCall.PENDING);
		inFlight.setArguments("{\"revision\":2,\"code\":\"CNY\"}");
		RunSnapshot snapshot = cancellationSnapshot(List.of(new UserMessage("原话")));
		snapshot.setInFlightToolCalls(List.of(inFlight));

		ReflectionTestUtils.invokeMethod(newChatService(), "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator(""), 1, snapshot, "", true, null);

		List<Message> cancelled = this.codec.deserializeAll(snapshot.getMessageJson());
		AssistantMessage assistant = cancelled.stream().filter(message -> message instanceof AssistantMessage candidate
				&& candidate.hasToolCalls()).map(AssistantMessage.class::cast).findFirst().orElseThrow();
		assertThat(assistant.getToolCalls().getFirst().arguments()).isEqualTo(inFlight.getArguments());
	}

	private ResilientChatService newChatService() {
		return new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class), this.codec,
				this.store, mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), this.properties, mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));
	}

	private RunSnapshot cancellationSnapshot(List<Message> history) {
		RunSnapshot snapshot = snapshot();
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setModelId("test-model");
		snapshot.setMessageJson(this.codec.serializeAll(history));
		snapshot.setInFlightToolCalls(List.of());
		when(this.store.get(RUN_ID)).thenReturn(snapshot);
		return snapshot;
	}

	private static Object accumulator(String reasoning) throws Exception {
		Class<?> type = Class.forName("com.example.configmgr.ai.run.ResilientChatService$Accumulator");
		java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor(String.class);
		constructor.setAccessible(true);
		Object accumulator = constructor.newInstance(RUN_ID);
		if (!reasoning.isEmpty()) {
			java.lang.reflect.Method append = type.getDeclaredMethod("reasoning", String.class, boolean.class);
			append.setAccessible(true);
			append.invoke(accumulator, reasoning, true);
		}
		return accumulator;
	}

	private static PendingToolCall pending(String id) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName("list_tasks");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static List<String> chunks(String text, int parts) {
		List<String> chunks = new ArrayList<>(parts);
		int base = text.length() / parts;
		int remainder = text.length() % parts;
		int offset = 0;
		for (int index = 0; index < parts; index++) {
			int size = base + (index < remainder ? 1 : 0);
			chunks.add(text.substring(offset, offset + size));
			offset += size;
		}
		return chunks;
	}

	private static int[] deltaLengths(List<Map<String, Object>> frames) {
		int reasoning = 0;
		int text = 0;
		for (Map<String, Object> frame : frames) {
			if ("delta".equals(frame.get("type")) && frame.get("text") instanceof String value) {
				if ("reasoning".equals(frame.get("kind"))) {
					reasoning += value.length();
				} else {
					text += value.length();
				}
			}
		}
		return new int[]{reasoning, text};
	}

	private RunSnapshot snapshot() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setCreatedAtMs(500L);
		snapshot.setRequestText("原话");
		snapshot.setTurnStartedAtMs(600L);
		snapshot.setRunEpoch(1L);
		return snapshot;
	}

	private static ConversationTranscriptStore.ReadPage page(List<TranscriptEntry> entries) {
		return new ConversationTranscriptStore.ReadPage(entries, entries.size(), 1L, null, false, false);
	}

	private static Map<String, Object> frame(String type, Object... pairs) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("atMs", 1000L);
		for (int index = 0; index + 1 < pairs.length; index += 2) {
			frame.put(String.valueOf(pairs[index]), pairs[index + 1]);
		}
		return frame;
	}
}
