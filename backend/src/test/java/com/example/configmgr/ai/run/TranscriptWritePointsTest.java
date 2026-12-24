package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B2 写点接线：轮首 / 终态（成功、取消）/ 失败 / 挂起都必须真的把条目交给
 * {@link ConversationTranscriptStore}，且终态写点要补写同 entryId 的用户原文（P1）。
 *
 * <p>这些写点是 private 的（公开入口是整轮驱动），这里直接调用写点本身并断言它交给存储的条目，
 * 避免为了展示面再起一套模型流；断言语义与生产调用点逐条对应。
 */
class TranscriptWritePointsTest {

	private static final String RUN_ID = "run-tx-wiring";

	private static final String SESSION_ID = "s-tx-wiring";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = mock(RunStore.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final AiProperties properties = new AiProperties();

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		this.service = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class), this.codec,
				this.store, mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), this.properties, mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));
		ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		when(this.store.isWritePermitted(anyString(), eq("transcript"))).thenReturn(true);
		when(this.store.get(RUN_ID)).thenReturn(snapshot());
		// create-entry 起终态写点先读持久化页做 superseded 对账；默认返回完整空页，让 append 可发生。
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
	}

	@Test
	void turnStartWritesTheUserEntryWithStableEntryId() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
			ReflectionTestUtils.invokeMethod(this.service, "recordTranscriptUser", RUN_ID, SESSION_ID, "原话", 1000L);
		}

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).singleElement()
			.extracting(TranscriptEntry::entryId, TranscriptEntry::kind, TranscriptEntry::text)
			.containsExactly(RUN_ID + ":user", "user", "原话");
	}

	@Test
	void turnStartWithoutIdentitySkipsWrite() {
		ReflectionTestUtils.invokeMethod(this.service, "recordTranscriptUser", RUN_ID, SESSION_ID, "原话", 1000L);

		verify(this.transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void successTerminalBackfillsTheUserTextWithTheSameEntryId() {
		RunSnapshot snapshot = snapshot();
		when(this.store.get(RUN_ID)).thenReturn(snapshot);
		List<Message> history = List.of(new UserMessage("原话"), new AssistantMessage("答"));

		ReflectionTestUtils.invokeMethod(this.service, "isTranscriptRecorded", RUN_ID, SESSION_ID, history, true);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).extracting(TranscriptEntry::kind)
			.containsExactly("user", "assistant");
		assertThat(entries.getValue().get(0).entryId()).isEqualTo(RUN_ID + ":user");
		assertThat(entries.getValue().get(0).text()).isEqualTo("原话");
		assertThat(entries.getValue().get(0).turnStartedAtMs())
			.as("用户条目排序键早于建快照时刻（终态补写不排到工具卡之后）")
			.isEqualTo(snapshot.transcriptUserTurnStartedAtMs());
	}

	@Test
	void cancelTerminalKeepsTheStoppedAssistantAndTheUserText() {
		RunSnapshot snapshot = snapshot();
		when(this.store.get(RUN_ID)).thenReturn(snapshot);
		AssistantMessage stopped = AssistantMessage.builder().content("半截").build();
		List<Message> history = List.of(new UserMessage("原话"), stopped);

		ReflectionTestUtils.invokeMethod(this.service, "isTranscriptRecorded", RUN_ID, SESSION_ID, history, true);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).extracting(TranscriptEntry::text).containsExactly("原话", "半截");
	}

	@Test
	void cancelAfterToolsPersistsReasoningOnlyStoppedAssistantWithoutDuplicatingHistory() throws Exception {
		PendingToolCall completed = new PendingToolCall();
		completed.setToolCallId("tool-done");
		completed.setName("list_tasks");
		completed.setKind(PendingToolCall.KIND_BACKEND);
		completed.setStatus(PendingToolCall.EXECUTED);
		completed.setOutcome("ok");
		completed.setResultText("工具结果");
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(completed));
		when(this.store.pendings(RUN_ID)).thenReturn(List.of(completed));
		// 轻装配没有 emitter：持久化 PENDING 自带完整工具/推理段，取消只覆盖状态。
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenReturn(
				new ConversationTranscriptStore.ReadPage(List.of(pendingParkEntry("tool-done", "list_tasks", "{}",
						"前置思考", List.of(new TranscriptEntry.SegmentView("reasoning", "前置思考", null, 2L),
								new TranscriptEntry.SegmentView("tool", "", "tool-done", 3L)))), 1L, 1L, null,
						false, false));
		AssistantMessage toolAssistant = AssistantMessage.builder().content("")
			.properties(Map.of("reasoningContent", "前置思考"))
			.toolCalls(List.of(new AssistantMessage.ToolCall("tool-done", "function", "list_tasks", "{}")))
			.build();
		List<Message> history = List.of(new UserMessage("原话"), toolAssistant,
				org.springframework.ai.chat.messages.ToolResponseMessage.builder()
					.responses(List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
							"tool-done", "list_tasks", "工具结果")))
					.build());
		RunSnapshot snapshot = cancellationSnapshot(history);
		Object accumulator = accumulator("第二段纯思考");

		ReflectionTestUtils.invokeMethod(this.service, "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator, 1, snapshot, "", true);

		List<Message> cancelled = this.codec.deserializeAll(snapshot.getMessageJson());
		assertThat(cancelled).hasSize(4);
		assertThat(cancelled).filteredOn(message -> message instanceof AssistantMessage assistant
				&& assistant.hasToolCalls()).hasSize(1);
		AssistantMessage stopped = (AssistantMessage) cancelled.getLast();
		assertThat(stopped.getText()).isEmpty();
		assertThat(stopped.hasToolCalls()).isFalse();
		assertThat(stopped.getMetadata()).containsEntry("reasoningContent", "第二段纯思考")
			.containsEntry("stopped", true);
		assertThat(cancelled).filteredOn(message -> message.getMetadata().get("reasoningContent") != null)
			.hasSize(2);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).filteredOn(entry -> Boolean.TRUE.equals(entry.stopped()))
			.singleElement().satisfies(entry -> {
				assertThat(entry.text()).isEmpty();
				assertThat(entry.reasoning()).isEqualTo("第二段纯思考");
				assertThat(entry.toolCalls()).isEmpty();
			});
		assertThat(entries.getValue()).filteredOn(entry -> "tool-done".equals(entry.toolCallId()))
			.hasSize(1);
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
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(settled));
		when(this.store.pendings(RUN_ID)).thenReturn(List.of(settled));
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenReturn(
				new ConversationTranscriptStore.ReadPage(List.of(pendingParkEntry("export-rejected", "start_export",
						latest, "", List.of(new TranscriptEntry.SegmentView("tool", "", "export-rejected", 4L)))),
						1L, 1L, null, false, false));

		ReflectionTestUtils.invokeMethod(this.service, "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator(""), 1, snapshot, "", true);

		List<Message> cancelled = this.codec.deserializeAll(snapshot.getMessageJson());
		AssistantMessage assistant = cancelled.stream().filter(message -> message instanceof AssistantMessage candidate
				&& candidate.hasToolCalls()).map(AssistantMessage.class::cast).findFirst().orElseThrow();
		assertThat(assistant.getToolCalls().getFirst().arguments()).isEqualTo(latest);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(settled.getCreatedJobId()).isNull();
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		TranscriptEntry transcriptAssistant = entries.getValue().stream()
				.filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
				.findFirst().orElseThrow();
		assertThat(transcriptAssistant.toolCalls().getFirst().arguments()).isEqualTo(latest);
		assertThat(transcriptAssistant.toolCallStates().get("export-rejected")).asString().contains("REJECTED");
	}

	@Test
	void cancelAfterRejectedParkRepairsMissingBatchPendingWithoutChangingEntryId() throws Exception {
		String toolCallId = "call-reject-park";
		PendingToolCall inFlight = new PendingToolCall();
		inFlight.setToolCallId(toolCallId);
		inFlight.setName("create_task");
		inFlight.setKind(PendingToolCall.KIND_CONFIRM);
		inFlight.setStatus(PendingToolCall.PENDING);
		inFlight.setArguments("{\"type\":\"EXPORT\"}");
		Map<String, Object> parkedState = new java.util.LinkedHashMap<>();
		parkedState.put("status", PendingToolCall.PENDING);
		parkedState.put("transcriptSegmentRequired", true);
		parkedState.put("transcriptReasoningVisible", true);
		parkedState.put("kind", PendingToolCall.KIND_CONFIRM);
		AssistantMessage parkedAssistant = AssistantMessage.builder()
			.content("")
			.properties(Map.of("reasoningContent", "先想", "toolCallStates", Map.of(toolCallId, parkedState)))
			.toolCalls(List.of(new AssistantMessage.ToolCall(toolCallId, "function", "create_task",
					"{\"type\":\"EXPORT\"}")))
			.build();
		PendingToolCall rejected = new PendingToolCall();
		rejected.setToolCallId(toolCallId);
		rejected.setName("create_task");
		rejected.setKind(PendingToolCall.KIND_CONFIRM);
		rejected.setStatus(PendingToolCall.REJECTED);
		rejected.setOutcome("rejected");
		rejected.setReason("用户拒绝");
		rejected.setResultText("用户拒绝了该操作");
		RunSnapshot snapshot = cancellationSnapshot(List.of(new UserMessage("原话"), parkedAssistant));
		snapshot.setInFlightToolCalls(List.of(inFlight));
		// 现场等价：批量 pending 读取漏掉该 id，但同 run/toolCallId 的单条 pending 仍是 REJECTED。
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		when(this.store.pendingLenient(RUN_ID, toolCallId)).thenReturn(rejected);
		// 轻装配没有 emitter：park 已持久化同 entryId 的 PENDING 条目（含完整推理/工具段）且内容/工具身份逐字一致，
		// 取消只允许覆盖状态，段由存储合并保留。
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenReturn(
				new ConversationTranscriptStore.ReadPage(List.of(pendingParkEntry(toolCallId, "create_task",
						"{\"type\":\"EXPORT\"}", "先想", List.of(
								new TranscriptEntry.SegmentView("reasoning", "先想", null, 2L),
								new TranscriptEntry.SegmentView("tool", "", toolCallId, 3L)))), 1L, 1L, null, false,
						false));

		ReflectionTestUtils.invokeMethod(this.service, "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator(""), 1, snapshot, "", false);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		verify(this.store).pendingLenient(RUN_ID, toolCallId);
		assertThat(entries.getValue()).extracting(TranscriptEntry::entryId)
			.as("captured terminal entries").contains(RUN_ID + ":assistant:" + toolCallId);
		TranscriptEntry terminal = entries.getValue().stream()
			.filter(entry -> entry.entryId().equals(RUN_ID + ":assistant:" + toolCallId))
			.findFirst()
			.orElse(null);
		assertThat(terminal).as("terminal cancel must keep the park assistant entryId").isNotNull();
		assertThat(terminal.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
			.containsExactly(toolCallId);
		assertThat(terminal.toolCallStates().get(toolCallId)).asString().contains("REJECTED");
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
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(inFlight));
		when(this.store.pendings(RUN_ID)).thenReturn(List.of(inFlight));

		ReflectionTestUtils.invokeMethod(this.service, "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator(""), 1, snapshot, "", true);

		List<Message> cancelled = this.codec.deserializeAll(snapshot.getMessageJson());
		AssistantMessage assistant = cancelled.stream().filter(message -> message instanceof AssistantMessage candidate
				&& candidate.hasToolCalls()).map(AssistantMessage.class::cast).findFirst().orElseThrow();
		assertThat(assistant.getToolCalls().getFirst().arguments()).isEqualTo(inFlight.getArguments());
	}

	@Test
	void cancelWithoutTextReasoningOrInFlightDoesNotAppendAssistant() throws Exception {
		RunSnapshot snapshot = cancellationSnapshot(List.of(new UserMessage("原话")));
		Object accumulator = accumulator("");

		ReflectionTestUtils.invokeMethod(this.service, "persistCancelledSnapshot", RUN_ID, SESSION_ID,
				accumulator, 1, snapshot, "", true);

		List<Message> cancelled = this.codec.deserializeAll(snapshot.getMessageJson());
		assertThat(cancelled).singleElement().isInstanceOf(UserMessage.class);
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).noneMatch(entry -> "assistant".equals(entry.kind()));
	}

	/**
	 * 失败终态：用户原文必须补写；<b>可见正文</b>的历史 assistant 也保留（当前契约：
	 * {@code includeLastAssistant} 只决定"无正文/无失败事实的空 assistant"是否写入，不裁可见历史）。
	 */
	@Test
	void failureTerminalBackfillsTheUserTextAndKeepsVisibleHistory() {
		RunSnapshot snapshot = snapshot();
		when(this.store.get(RUN_ID)).thenReturn(snapshot);

		ReflectionTestUtils.invokeMethod(this.service, "isTranscriptRecorded", RUN_ID, SESSION_ID,
				List.of(new UserMessage("原话"), new AssistantMessage("上一轮终稿")), false);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).extracting(TranscriptEntry::kind, TranscriptEntry::text)
			.containsExactly(org.assertj.core.groups.Tuple.tuple("user", "原话"),
					org.assertj.core.groups.Tuple.tuple("assistant", "上一轮终稿"));
	}

	@Test
	void failureWritePointReadsTheSnapshotHistory() {
		RunSnapshot snapshot = snapshot();
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("原话"))));
		when(this.store.get(RUN_ID)).thenReturn(snapshot);

		ReflectionTestUtils.invokeMethod(this.service, "recordTranscriptFromSnapshot", RUN_ID, SESSION_ID);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).extracting(TranscriptEntry::text).containsExactly("原话");
	}

	@Test
	void terminalWriteKeepsOnlyTheToolOwnerForASharedTextSegment() {
		TranscriptEntry plain = assistantWithTextSegment(RUN_ID, "同一正文", null, 27L);
		TranscriptEntry tool = assistantWithTextSegment(RUN_ID, "同一正文", "create-1", 27L);
		when(this.transcript.readPage(SESSION_ID, TENANT, USER, null, 500))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		when(this.transcript.isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), anyList(), eq(1L))).thenReturn(true);

		ReflectionTestUtils.invokeMethod(this.service, "isTerminalEntriesAppended", RUN_ID, SESSION_ID, snapshot(),
				List.of(plain, tool), null, false, false);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), eq(1L));
		assertThat(entries.getValue()).extracting(TranscriptEntry::entryId)
			.containsExactly(RUN_ID + ":user", tool.entryId());
		assertThat(entries.getValue().get(0).kind()).isEqualTo("user");
		assertThat(entries.getValue().get(0).text()).isEqualTo("原话");
	}

	@Test
	void terminalWriteRemovesOnlyTheSupersededPersistedPlainEntryBeforeAppending() {
		TranscriptEntry oldPlain = assistantWithTextSegment(RUN_ID, "同一正文", null, 27L);
		TranscriptEntry tool = assistantWithTextSegment(RUN_ID, "同一正文", "create-1", 27L);
		when(this.transcript.readPage(SESSION_ID, TENANT, USER, null, 500)).thenReturn(
				new ConversationTranscriptStore.ReadPage(List.of(oldPlain, tool), 2L, 1L, null, false, false));
		when(this.transcript.isRemoved(SESSION_ID, TENANT, USER, java.util.Set.of(oldPlain.entryId()), 1L)).thenReturn(true);
		when(this.transcript.isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), anyList(), eq(1L))).thenReturn(true);

		ReflectionTestUtils.invokeMethod(this.service, "isTerminalEntriesAppended", RUN_ID, SESSION_ID, snapshot(),
				List.of(tool), null, false, false);

		org.mockito.InOrder order = org.mockito.Mockito.inOrder(this.transcript);
		order.verify(this.transcript).isRemoved(SESSION_ID, TENANT, USER, java.util.Set.of(oldPlain.entryId()), 1L);
		order.verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), anyList(), eq(1L));
	}

	@Test
	void terminalWriteFindsSupersededPlainAfterTheFirstFiveHundredEntries() {
		TranscriptEntry oldPlain = assistantWithTextSegment(RUN_ID, "同一正文", null, 27L);
		TranscriptEntry tool = assistantWithTextSegment(RUN_ID, "同一正文", "create-1", 27L);
		List<TranscriptEntry> firstPage = new ArrayList<>();
		for (int i = 0; i < 500; i++) {
			firstPage.add(TranscriptEntries.user("run-old-" + i, i, i, "旧问题" + i));
		}
		when(this.transcript.readPage(SESSION_ID, TENANT, USER, null, 500)).thenReturn(
				new ConversationTranscriptStore.ReadPage(firstPage, 501L, 1L, "500", true, false));
		when(this.transcript.readPage(SESSION_ID, TENANT, USER, 500L, 500)).thenReturn(
				new ConversationTranscriptStore.ReadPage(List.of(oldPlain, tool), 501L, 2L, null, false, false));
		when(this.transcript.isRemoved(SESSION_ID, TENANT, USER, java.util.Set.of(oldPlain.entryId()), 1L)).thenReturn(true);
		when(this.transcript.isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), anyList(), eq(1L))).thenReturn(true);

		ReflectionTestUtils.invokeMethod(this.service, "isTerminalEntriesAppended", RUN_ID, SESSION_ID, snapshot(),
				List.of(tool), null, false, false);

		verify(this.transcript).isRemoved(SESSION_ID, TENANT, USER, java.util.Set.of(oldPlain.entryId()), 1L);
	}

	@Test
	void terminalWriteKeepsPlainWithSegmentsNotOwnedByTheTool() {
		TranscriptEntry plain = assistantWithTextSegment(RUN_ID, "共享", null, 27L)
			.withContent("共享独立", "独立推理")
			.withSegments(List.of(
					new TranscriptEntry.SegmentView("text", "共享", null, 27L),
					new TranscriptEntry.SegmentView("text", "独立", null, 28L),
					new TranscriptEntry.SegmentView("reasoning", "独立推理", null, 29L)));
		TranscriptEntry tool = assistantWithTextSegment(RUN_ID, "共享", "create-1", 27L);
		when(this.transcript.readPage(SESSION_ID, TENANT, USER, null, 500)).thenReturn(
				new ConversationTranscriptStore.ReadPage(List.of(plain, tool), 2L, 1L, null, false, false));
		when(this.transcript.isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), anyList(), eq(1L))).thenReturn(true);

		ReflectionTestUtils.invokeMethod(this.service, "isTerminalEntriesAppended", RUN_ID, SESSION_ID, snapshot(),
				List.of(plain, tool), null, false, false);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), eq(1L));
		assertThat(entries.getValue()).extracting(TranscriptEntry::entryId)
			.containsExactly(RUN_ID + ":user", plain.entryId(), tool.entryId());
		verify(this.transcript, never()).isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	private static TranscriptEntry assistantWithTextSegment(String runId, String text, String toolCallId, long seq) {
		List<TranscriptEntry.ToolCallView> calls = toolCallId == null ? List.of()
				: List.of(new TranscriptEntry.ToolCallView(toolCallId, "function", "create_task", "{}"));
		return TranscriptEntries.assistant(runId, 0L, 1L, text, calls, null)
			.withSegments(List.of(new TranscriptEntry.SegmentView("text", text, null, seq)));
	}

	@Test
	void pendingReasoningOnlyToolUsesCompleteLocalTimelineWhenArchiveIsTruncated() {
		RunRegistry runRegistry = mock(RunRegistry.class);
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, new InMemoryFrameStore(),
				Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				com.example.configmgr.common.sse.SseWriteBudget.direct(), null, null,
				new ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(out, "deliveryIdentity",
				new com.example.configmgr.ai.tenant.TenantUser(TENANT, USER));
		when(runRegistry.find(RUN_ID)).thenReturn(out);
		SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, runRegistry,
				mock(ConfirmGate.class), mock(ToolRegistry.class), this.codec, mock(ToolActivityBeacon.class),
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties), List.of());
		manager.setConversationTranscriptStore(this.transcript);
		RunSnapshot snapshot = snapshot();
		PendingToolCall pending = pending("create-reasoning-only");
		String reasoning = "首个创建前的真实长思考".repeat(600);
		int split = reasoning.length() / 2;
		AssistantMessage assistant = AssistantMessage.builder().content("")
			.properties(Map.of("reasoningContent", reasoning))
			.toolCalls(List.of(new AssistantMessage.ToolCall("create-reasoning-only", "function", "create_task", "{}")))
			.build();
		out.reasoningDelta(reasoning.substring(0, split));
		out.reasoningDelta(reasoning.substring(split));
		out.toolStart(pending);
		FrameStore truncated = mock(FrameStore.class);
		when(truncated.readFromWithStatus(anyString(), any(Long.class), any(Integer.class)))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, true, 0L, 0L));
		ReflectionTestUtils.setField(out, "frames", truncated);

		ReflectionTestUtils.invokeMethod(manager, "recordPendingTranscript", RUN_ID, snapshot,
				new Prompt(List.of(new UserMessage("原话"))), assistant, List.of(pending));

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		TranscriptEntry persisted = entries.getValue().getFirst();
		assertThat(persisted.text()).isEmpty();
		assertThat(persisted.reasoning()).isEqualTo(reasoning);
		assertThat(persisted.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "tool");
		assertThat(persisted.segments().getFirst().text()).isEqualTo(reasoning);
		assertThat(persisted.segments().getFirst().startedAt()).isNotNull();
		assertThat(persisted.segments().getFirst().lastFrameAt()).isNotNull();
	}

	@Test
	void pendingToolTranscriptsKeepReasoningOwnershipAcrossModelHostModelEntries() throws Exception {
		RunRegistry runRegistry = mock(RunRegistry.class);
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, new InMemoryFrameStore(),
				Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				com.example.configmgr.common.sse.SseWriteBudget.direct(), null, null,
				new ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(out, "deliveryIdentity",
				new com.example.configmgr.ai.tenant.TenantUser(TENANT, USER));
		when(runRegistry.find(RUN_ID)).thenReturn(out);
		SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, runRegistry,
				mock(ConfirmGate.class), mock(ToolRegistry.class), this.codec, mock(ToolActivityBeacon.class),
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties), List.of());
		manager.setConversationTranscriptStore(this.transcript);
		RunSnapshot snapshot = snapshot();
		PendingToolCall firstModel = pending("model-1");
		AssistantMessage firstAssistant = toolAssistant("model-1", "模型正文一", "模型思考一");
		out.reasoningDelta("模型思考一");
		out.isTextStarted();
		out.delta("模型正文一");
		out.isTextEnded(5);
		out.toolStart(firstModel);
		ReflectionTestUtils.invokeMethod(manager, "recordPendingTranscript", RUN_ID, snapshot,
				new Prompt(List.of(new UserMessage("原话"))), firstAssistant, List.of(firstModel));

		PendingToolCall host = ReflectionTestUtils.invokeMethod(
				Class.forName("com.example.configmgr.ai.form.HostForm"), "frontendTool",
				"host-nav", "navigate_to", "{}");
		AssistantMessage hostAssistant = toolAssistant("host-nav", "", "模型思考一");
		out.toolStart(host);
		ReflectionTestUtils.invokeMethod(manager, "recordPendingTranscript", RUN_ID, snapshot,
				new Prompt(List.of(new UserMessage("原话"))), hostAssistant, List.of(host));

		PendingToolCall secondModel = pending("model-2");
		AssistantMessage secondAssistant = toolAssistant("model-2", "模型正文二", "模型思考二");
		out.reasoningDelta("模型思考二");
		out.isTextStarted();
		out.delta("模型正文二");
		out.isTextEnded(5);
		out.toolStart(secondModel);
		ReflectionTestUtils.invokeMethod(manager, "recordPendingTranscript", RUN_ID, snapshot,
				new Prompt(List.of(new UserMessage("原话"))), secondAssistant, List.of(secondModel));

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript, org.mockito.Mockito.times(3))
			.isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		TranscriptEntry first = entries.getAllValues().get(0).getFirst();
		TranscriptEntry hostEntry = entries.getAllValues().get(1).getFirst();
		TranscriptEntry secondModelEntry = entries.getAllValues().get(2).getFirst();
		assertThat(first.reasoning()).isEqualTo("模型思考一");
		assertThat(first.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
		assertThat(first.segments().getFirst().startedAt()).isNotNull();
		assertThat(first.segments().getFirst().endedAt()).isNotNull();
		assertThat(first.segments().getFirst().lastFrameAt()).isNotNull();
		assertThat(hostEntry.reasoning()).isNull();
		assertThat(hostEntry.text()).isEmpty();
		assertThat(hostEntry.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("tool");
		assertThat(hostEntry.segments().getFirst().toolCallId()).isEqualTo("host-nav");
		assertThat(secondModelEntry.reasoning()).isEqualTo("模型思考二");
		assertThat(secondModelEntry.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
		assertThat(secondModelEntry.segments().getFirst().text()).isEqualTo("模型思考二");

		com.example.configmgr.ai.gate.ToolPreflightService.PreflightReport report =
				mock(com.example.configmgr.ai.gate.ToolPreflightService.PreflightReport.class);
		when(report.asMap()).thenReturn(Map.of());
		PendingToolCall exportHost = ReflectionTestUtils.invokeMethod(
				com.example.configmgr.ai.form.ExportStartForm.class, "confirm", "host-export", "{}", report);
		assertThat(TranscriptEntries.toolCallState(exportHost, PendingToolCall.PENDING))
			.containsEntry("transcriptReasoningVisible", false);
	}

	private static PendingToolCall pending(String id) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName("list_tasks");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static AssistantMessage toolAssistant(String id, String text, String reasoning) {
		return AssistantMessage.builder().content(text).properties(Map.of("reasoningContent", reasoning))
			.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "list_tasks", "{}")))
			.build();
	}

	@Test
	void suspendWritesThePendingToolCardToo() {
		SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, mock(RunRegistry.class),
				mock(ConfirmGate.class), mock(ToolRegistry.class), this.codec, mock(ToolActivityBeacon.class),
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties), List.of());
		manager.setConversationTranscriptStore(this.transcript);
		RunSnapshot snapshot = snapshot();
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("list_tasks");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.PENDING);
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("c-1", "function", "list_tasks", "{}")))
			.build();

		ReflectionTestUtils.invokeMethod(manager, "recordPendingTranscript", RUN_ID, snapshot,
				new Prompt(List.of(new UserMessage("原话"))), assistant, List.of(pending));

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).extracting(TranscriptEntry::kind)
			.containsExactly("assistant", "tool");
		assertThat(entries.getValue().getFirst().reasoning()).isNull();
		assertThat(entries.getValue().getFirst().segments()).isEmpty();
		assertThat(entries.getValue().get(1).toolCallId()).isEqualTo("c-1");
	}

	private RunSnapshot cancellationSnapshot(List<Message> history) {
		RunSnapshot snapshot = snapshot();
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setModelId("test-model");
		snapshot.setMessageJson(this.codec.serializeAll(history));
		snapshot.setInFlightToolCalls(List.of());
		when(this.store.get(RUN_ID)).thenReturn(snapshot);
		when(this.store.isStatusSavedUnlessCancelled(snapshot)).thenReturn(true);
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

	private static TranscriptEntry pendingParkEntry(String toolCallId, String name, String arguments,
	                                                String reasoning, List<TranscriptEntry.SegmentView> segments) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setType("function");
		pending.setName(name);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setArguments(arguments);
		Map<String, Object> states = Map.of(toolCallId,
				TranscriptEntries.toolCallState(pending, PendingToolCall.PENDING));
		return TranscriptEntries.assistant(RUN_ID, 0L, 1L, "",
				List.of(new TranscriptEntry.ToolCallView(toolCallId, "function", name, arguments)), states)
			.withContent("", reasoning)
			.withSegments(segments);
	}

	@Test
	void parkBatchFlushesReasoningTailBeforeSuspendSaveAndTranscript() throws Exception {
		InMemoryFrameStore frames = new InMemoryFrameStore();
		RunRegistry runRegistry = mock(RunRegistry.class);
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, frames,
				Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				com.example.configmgr.common.sse.SseWriteBudget.direct(), null, null,
				new ToolResultLimiter(this.properties));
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
		}).when(this.transcript).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());

		ReflectionTestUtils.invokeMethod(manager, "persistSuspendedBatch", state, List.of(pending));

		assertThat(saveLengths).singleElement().satisfies(lengths -> {
			assertThat(lengths[0]).as("saveSuspended 前归档 reasoning 已含尾段").isEqualTo(398);
			assertThat(lengths[1]).isZero();
		});
		assertThat(appendLengths).singleElement().satisfies(lengths -> {
			assertThat(lengths[0]).as("park transcript 回调时归档 reasoning 已含尾段").isEqualTo(398);
			assertThat(lengths[1]).isZero();
		});
	}

	private static List<String> chunks(String text, int parts) {
		List<String> chunks = new ArrayList<>(parts);
		int base = text.length() / parts;
		int remainder = text.length() % parts;
		int offset = 0;
		for (int i = 0; i < parts; i++) {
			int size = base + (i < remainder ? 1 : 0);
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
		// 终态补写用户原文的当前判据：快照里必须有请求原文与轮首时刻。
		snapshot.setRequestText("原话");
		snapshot.setTurnStartedAtMs(600L);
		snapshot.setRunEpoch(1L);
		return snapshot;
	}

}
