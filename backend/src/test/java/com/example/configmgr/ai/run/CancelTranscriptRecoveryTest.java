package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消终态的 transcript 恢复：live emitter 的 local 只有 tool 且归档不完全可归属时，
 * 优先同 entryId 的已持久化 PENDING 完整段；没有时才用非 degraded/非 truncated 的归档完整段。
 * 恢复不了就不 append，不用无段 fallback 把终态写成空卡。
 */
class CancelTranscriptRecoveryTest {

	private static final String RUN_ID = "run-cancel-recovery";

	private static final String SESSION_ID = "s-cancel-recovery";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	@Test
	void cancelUsesPersistedPendingSegmentsAndWritesRejectedOnce() {
		String callId = "call-reject";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "stale-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		ownLocalTool(emitter, callId, RUN_ID + ":assistant:" + callId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		PendingToolCall rejected = pending(callId, "create_task", PendingToolCall.REJECTED);
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.PENDING)));
		ConversationTranscriptStore transcript = transcript();
		TranscriptEntry persisted = persistedPending(callId, "create_task", "correct-reasoning",
				List.of(new TranscriptEntry.SegmentView("reasoning", "correct-reasoning", null, 1L),
						new TranscriptEntry.SegmentView("tool", "", callId, 4L)), true);
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(persisted), 1L, 1L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(), rejected);

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 3, 12);
		// B2：取消终帧元数据随快照持久化（决策取消 userStopped=false 与真实计数）
		assertThat(snapshot.getUserStopped()).isFalse();
		assertThat(snapshot.getUpstreamEvents()).isEqualTo(3);
		assertThat(snapshot.getPartialChars()).isEqualTo(12);

		ArgumentCaptor<List<TranscriptEntry>> entries = entries();
		verify(transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).filteredOn(candidate -> (RUN_ID + ":assistant:" + callId)
			.equals(candidate.entryId())).hasSize(1);
		TranscriptEntry entry = entries.getValue().stream()
			.filter(candidate -> (RUN_ID + ":assistant:" + callId).equals(candidate.entryId()))
			.findFirst().orElseThrow();
		assertThat(entry.text()).isEmpty();
		assertThat(entry.reasoning()).isEqualTo("correct-reasoning");
		assertThat(entry.toolCalls()).extracting(TranscriptEntry.ToolCallView::id).containsExactly(callId);
		assertThat(entry.segments()).extracting(TranscriptEntry.SegmentView::kind,
				TranscriptEntry.SegmentView::text, TranscriptEntry.SegmentView::toolCallId)
			.containsExactly(org.assertj.core.groups.Tuple.tuple("reasoning", "correct-reasoning", null),
				org.assertj.core.groups.Tuple.tuple("tool", "", callId));
		assertThat(entry.toolCallStates().get(callId)).asString().contains("REJECTED");
		assertThat(entry.stopped()).isNull();
	}

	@Test
	void cancelUsesPersistedPendingHostFormSegmentsAndWritesFrontendCancelledOnce() {
		String createId = "call-create";
		String hostId = "host-def-form-9";
		InMemoryFrameStore frames = archivedReasoning(createId, "create_task", "create-reasoning", 1L);
		appendReasoning(frames, hostId, "wrong-host-reasoning", 10L);
		appendTool(frames, hostId, "generative_form", 14L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, createId, "create_task", 4L);
		recordLocalReasoning(emitter, hostId, "wrong-host-reasoning", 10L);
		recordLocalTool(emitter, hostId, "generative_form", 14L);
		ownLocalTool(emitter, hostId, RUN_ID + ":assistant:" + hostId);
		ownLocalReasoning(emitter, 11L, RUN_ID + ":assistant:" + hostId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"),
			assistant(createId, "create_task", "create-reasoning", ""),
			assistant(hostId, "generative_form", "", "")));
		PendingToolCall created = pending(createId, "create_task", PendingToolCall.EXECUTED);
		PendingToolCall host = pending(hostId, "generative_form", PendingToolCall.FRONTEND_CANCELLED);
		host.setTranscriptReasoningVisible(false);
		snapshot.setInFlightToolCalls(List.of(host));
		ConversationTranscriptStore transcript = transcript();
		TranscriptEntry persisted = persistedPending(hostId, "generative_form", null,
				List.of(new TranscriptEntry.SegmentView("tool", "", hostId, 14L)), false);
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(persisted), 1L, 1L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(created, host), host);

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		ArgumentCaptor<List<TranscriptEntry>> entries = entries();
		verify(transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		assertThat(entries.getValue()).filteredOn(candidate -> (RUN_ID + ":assistant:" + hostId)
			.equals(candidate.entryId())).hasSize(1);
		TranscriptEntry entry = entries.getValue().stream()
			.filter(candidate -> (RUN_ID + ":assistant:" + hostId).equals(candidate.entryId()))
			.findFirst().orElseThrow();
		assertThat(entry.text()).isEmpty();
		assertThat(entry.reasoning()).isNullOrEmpty();
		assertThat(entry.toolCalls()).extracting(TranscriptEntry.ToolCallView::id).containsExactly(hostId);
		assertThat(entry.segments()).extracting(TranscriptEntry.SegmentView::kind,
				TranscriptEntry.SegmentView::text, TranscriptEntry.SegmentView::toolCallId)
			.containsExactly(org.assertj.core.groups.Tuple.tuple("tool", "", hostId));
		assertThat(entry.toolCallStates().get(hostId)).asString().contains("FRONTEND_CANCELLED");
		assertThat(entry.stopped()).isNull();
	}

	@Test
	void cancelDoesNotAppendWhenArchiveTruncatedAndNoPersistedPending() {
		String callId = "call-truncated";
		FrameStore frames = mock(FrameStore.class);
		when(frames.readFromWithStatus(anyString(), anyLong(), anyInt()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, true, 0L, 0L));
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		verify(transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelDoesNotAppendWhenArchiveReasoningMismatchesAndNoPersistedPending() {
		String callId = "call-mismatch";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "stale-reasoning", 1L);
		appendTool(frames, callId, "create_task", 4L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"expected", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		verify(transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelDoesNotAppendWhenPersistedVisibilityDiffersAndArchiveMismatches() {
		String callId = "call-visibility";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "stale-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		ownLocalTool(emitter, callId, RUN_ID + ":assistant:" + callId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		TranscriptEntry persisted = persistedPending(callId, "create_task", "correct-reasoning",
				List.of(new TranscriptEntry.SegmentView("reasoning", "correct-reasoning", null, 1L),
						new TranscriptEntry.SegmentView("tool", "", callId, 4L)), false);
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(persisted), 1L, 1L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		verify(transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelDoesNotAppendWhenPersistedPendingToolArgumentsDiffer() {
		String callId = "call-args";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "stale-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		ownLocalTool(emitter, callId, RUN_ID + ":assistant:" + callId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		TranscriptEntry persisted = persistedPending(callId, "create_task", "{\"stale\":1}", "correct-reasoning",
				List.of(new TranscriptEntry.SegmentView("reasoning", "correct-reasoning", null, 1L),
						new TranscriptEntry.SegmentView("tool", "", callId, 4L)), true);
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(persisted), 1L, 1L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		verify(transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelDoesNotAppendWhenPersistedPendingHasExtraToolSegment() {
		String callId = "call-extra";
		String extraId = "call-extra-unrelated";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "stale-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		ownLocalTool(emitter, callId, RUN_ID + ":assistant:" + callId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		TranscriptEntry persisted = persistedPending(callId, "create_task", "correct-reasoning",
				List.of(new TranscriptEntry.SegmentView("reasoning", "correct-reasoning", null, 1L),
						new TranscriptEntry.SegmentView("tool", "", callId, 4L),
						new TranscriptEntry.SegmentView("tool", "", extraId, 5L)), true);
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(persisted), 1L, 1L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		verify(transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelFallsBackToUniqueArchiveSegmentsAndWritesRejectedOnce() {
		String callId = "call-archive";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "correct-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		ownLocalTool(emitter, callId, RUN_ID + ":assistant:" + callId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(), 0L, 0L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		ArgumentCaptor<List<TranscriptEntry>> entries = entries();
		verify(transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		TranscriptEntry entry = entries.getValue().stream()
			.filter(candidate -> (RUN_ID + ":assistant:" + callId).equals(candidate.entryId()))
			.findFirst().orElseThrow();
		assertThat(entry.segments()).hasSize(2);
		assertThat(entry.reasoning()).isEqualTo("correct-reasoning");
		assertThat(entry.toolCallStates().get(callId)).asString().contains("REJECTED");
	}

	@Test
	void cancelWritesWhenPersistedPageDegradedAndArchiveComplete() {
		String callId = "call-degraded";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "correct-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		ownLocalTool(emitter, callId, RUN_ID + ":assistant:" + callId);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(), 0L, 0L, null, false, true),
				new ConversationTranscriptStore.ReadPage(List.of(), 0L, 0L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		ArgumentCaptor<List<TranscriptEntry>> entries = entries();
		verify(transcript).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		TranscriptEntry entry = entries.getValue().stream()
			.filter(candidate -> (RUN_ID + ":assistant:" + callId).equals(candidate.entryId()))
			.findFirst().orElseThrow();
		assertThat(entry.segments()).hasSize(2);
	}

	@Test
	void secondCancelWithSameTerminalEntryDoesNotDuplicateOrFail() {
		String callId = "call-idem";
		InMemoryFrameStore frames = archivedReasoning(callId, "create_task", "stale-reasoning", 1L);
		SseChatEmitter emitter = emitter(frames);
		recordLocalTool(emitter, callId, "create_task", 4L);
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task",
				"correct-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		List<TranscriptEntry> store = new java.util.ArrayList<>();
		TranscriptEntry persisted = persistedPending(callId, "create_task", "correct-reasoning",
				List.of(new TranscriptEntry.SegmentView("reasoning", "correct-reasoning", null, 1L),
						new TranscriptEntry.SegmentView("tool", "", callId, 4L)), true);
		store.add(persisted);
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenAnswer(invocation ->
			new ConversationTranscriptStore.ReadPage(List.copyOf(store), store.size(), 1L, null, false, false));
		when(transcript.isAppended(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(invocation -> {
			store.clear();
			store.addAll(invocation.getArgument(3));
			return true;
		});
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);
		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		ArgumentCaptor<List<TranscriptEntry>> entries = entries();
		verify(transcript, times(2)).isAppended(eq(SESSION_ID), eq(TENANT), eq(USER), entries.capture(), anyLong());
		for (List<TranscriptEntry> append : entries.getAllValues()) {
			assertThat(append).filteredOn(candidate -> (RUN_ID + ":assistant:" + callId)
				.equals(candidate.entryId())).singleElement().satisfies(candidate -> {
					assertThat(candidate.segments()).hasSize(2);
					assertThat(candidate.toolCallStates().get(callId)).asString().contains("REJECTED");
				});
		}
	}

	@Test
	void cancelDoesNotAppendWhenArchiveHasTwoDifferentCompleteSegmentGroups() throws Exception {
		String callId = "call-ambiguous";
		SseChatEmitter emitter = emitter(new InMemoryFrameStore());
		seedArchivedTimeline(emitter,
			transcriptSegment("reasoning", "r", null, 1L),
			transcriptSegment("tool", null, callId, 2L),
			transcriptSegment("reasoning", "r", null, 3L),
			transcriptSegment("tool", null, callId, 4L));
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"), assistant(callId, "create_task", "r", "")));
		snapshot.setInFlightToolCalls(List.of(pending(callId, "create_task", PendingToolCall.REJECTED)));
		ConversationTranscriptStore transcript = transcript();
		when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(), 0L, 0L, null, false, false));
		ResilientChatService service = service(snapshot, emitter, transcript, List.of(),
			pending(callId, "create_task", PendingToolCall.REJECTED));

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		verify(transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
	}

	@Test
	void cancelledSnapshotCopyIsNeutralAndKeepsCancellationState() {
		SseChatEmitter emitter = emitter(new InMemoryFrameStore());
		RunSnapshot snapshot = snapshot(List.of(new UserMessage("原话"),
			assistant("call-stop", "create_task", "stop-reasoning", "")));
		snapshot.setInFlightToolCalls(List.of(pending("call-stop", "create_task", PendingToolCall.PENDING)));
		ResilientChatService service = service(snapshot, emitter, transcript(), List.of(), null);

		ReflectionTestUtils.invokeMethod(service, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
			snapshot, "", false, 0, 0);

		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(snapshot.isCancelled()).isTrue();
		assertThat(snapshot.getInFlightToolCalls()).isEmpty();
		assertThat(snapshot.getError()).isEqualTo("AI_RUN_CANCELLED：本轮已取消");
	}

	private ResilientChatService service(RunSnapshot snapshot, SseChatEmitter emitter,
	                                     ConversationTranscriptStore transcript, List<PendingToolCall> batch,
	                                     PendingToolCall single) {
		RunStore store = mock(RunStore.class);
		when(store.get(RUN_ID)).thenReturn(snapshot);
		when(store.isStatusSavedUnlessCancelled(snapshot)).thenReturn(true);
		when(store.pendingsLenient(RUN_ID)).thenReturn(batch);
		when(store.pendingLenient(eq(RUN_ID), anyString())).thenAnswer(invocation ->
			single != null && single.getToolCallId().equals(invocation.getArgument(1)) ? single : null);
		RunRegistry registry = mock(RunRegistry.class);
		when(registry.find(RUN_ID)).thenReturn(emitter);
		when(registry.of(RUN_ID)).thenReturn(emitter);
		ResilientChatService service = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class),
			this.codec, store, registry, mock(ToolRegistry.class), mock(ContextBuilder.class),
			mock(AiSessionService.class), this.properties, mock(CancellationRegistry.class),
			mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));
		ReflectionTestUtils.setField(service, "transcript", transcript);
		return service;
	}

	private SseChatEmitter emitter(FrameStore frames) {
		SseChatEmitter emitter = new SseChatEmitter(RUN_ID, mock(RunStore.class), frames, Runnable::run,
			AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
			AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null,
			null, new ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(emitter, "deliveryIdentity",
			new com.example.configmgr.ai.tenant.TenantUser(TENANT, USER));
		return emitter;
	}

	private RunSnapshot snapshot(List<Message> history) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setCreatedAtMs(1L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setModelId("test-model");
		snapshot.setMessageJson(this.codec.serializeAll(history));
		snapshot.setRunEpoch(1L);
		return snapshot;
	}

	private static AssistantMessage assistant(String callId, String name, String reasoning, String text) {
		Map<String, Object> properties = new LinkedHashMap<>();
		properties.put("reasoningContent", reasoning);
		return AssistantMessage.builder().content(text).properties(properties)
			.toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", name, "{}"))).build();
	}

	private static PendingToolCall pending(String id, String name, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName(name);
		pending.setType("function");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(status);
		pending.setOutcome("ok");
		return pending;
	}

	private static TranscriptEntry persistedPending(String id, String name, String reasoning,
	                                               List<TranscriptEntry.SegmentView> segments, boolean reasoningVisible) {
		return persistedPending(id, name, "{}", reasoning, segments, reasoningVisible);
	}

	private static TranscriptEntry persistedPending(String id, String name, String arguments, String reasoning,
	                                               List<TranscriptEntry.SegmentView> segments, boolean reasoningVisible) {
		PendingToolCall pending = pending(id, name, PendingToolCall.PENDING);
		pending.setTranscriptReasoningVisible(reasoningVisible);
		Map<String, Object> states = Map.of(id, TranscriptEntries.toolCallState(pending, PendingToolCall.PENDING));
		return TranscriptEntries.assistant(RUN_ID, 0L, 1L, "", List.of(
				new TranscriptEntry.ToolCallView(id, "function", name, arguments)), states)
			.withContent("", reasoning)
			.withSegments(segments);
	}

	private static ConversationTranscriptStore transcript() {
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		when(transcript.isAppended(anyString(), anyLong(), anyLong(), any(), anyLong())).thenReturn(true);
		return transcript;
	}

	@SuppressWarnings("unchecked")
	private static ArgumentCaptor<List<TranscriptEntry>> entries() {
		return ArgumentCaptor.forClass(List.class);
	}

	private static InMemoryFrameStore archivedReasoning(String id, String name, String reasoning, long seq) {
		InMemoryFrameStore frames = new InMemoryFrameStore();
		appendReasoning(frames, id, reasoning, seq);
		appendTool(frames, id, name, seq + 3);
		return frames;
	}

	private static void appendReasoning(InMemoryFrameStore frames, String id, String reasoning, long seq) {
		frames.seed(RUN_ID,
			frame(Map.of("type", "message_start", "kind", "reasoning", "messageId", "assistant-" + id,
				"seq", seq)),
			frame(Map.of("type", "delta", "kind", "reasoning", "text", reasoning, "messageId", "assistant-" + id,
				"seq", seq + 1)),
			frame(Map.of("type", "message_end", "kind", "reasoning", "chars", reasoning.length(),
				"messageId", "assistant-" + id, "seq", seq + 2)));
	}

	private static void appendTool(InMemoryFrameStore frames, String id, String name, long seq) {
		frames.seed(RUN_ID, frame(Map.of("type", "tool_start", "toolCallId", id, "name", name, "seq", seq)));
	}

	private static void recordLocalTool(SseChatEmitter emitter, String id, String name, long seq) {
		ReflectionTestUtils.invokeMethod(emitter, "recordTranscriptFrame",
			frame(Map.of("type", "tool_start", "toolCallId", id, "name", name, "seq", seq)), seq);
	}

	private static void recordLocalReasoning(SseChatEmitter emitter, String id, String reasoning, long seq) {
		ReflectionTestUtils.invokeMethod(emitter, "recordTranscriptFrame",
			frame(Map.of("type", "message_start", "kind", "reasoning", "messageId", "assistant-" + id,
				"seq", seq)), seq);
		ReflectionTestUtils.invokeMethod(emitter, "recordTranscriptFrame",
			frame(Map.of("type", "delta", "kind", "reasoning", "text", reasoning, "messageId", "assistant-" + id,
				"seq", seq + 1)), seq + 1);
		ReflectionTestUtils.invokeMethod(emitter, "recordTranscriptFrame",
			frame(Map.of("type", "message_end", "kind", "reasoning", "chars", reasoning.length(),
				"messageId", "assistant-" + id, "seq", seq + 2)), seq + 2);
	}

	@SuppressWarnings("unchecked")
	private static void ownLocalTool(SseChatEmitter emitter, String toolCallId, String entryId) {
		List<Object> timeline = (List<Object>) ReflectionTestUtils.getField(emitter, "transcriptTimeline");
		for (Object segment : timeline) {
			if (toolCallId.equals(ReflectionTestUtils.getField(segment, "toolCallId"))) {
				ReflectionTestUtils.setField(segment, "entryId", entryId);
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static void ownLocalReasoning(SseChatEmitter emitter, long seq, String entryId) {
		List<Object> timeline = (List<Object>) ReflectionTestUtils.getField(emitter, "transcriptTimeline");
		for (Object segment : timeline) {
			if ("reasoning".equals(ReflectionTestUtils.getField(segment, "kind"))
				&& Long.valueOf(seq).equals(ReflectionTestUtils.getField(segment, "seq"))) {
				ReflectionTestUtils.setField(segment, "entryId", entryId);
			}
		}
	}

	private static void seedArchivedTimeline(SseChatEmitter emitter, Object... segments) {
		ReflectionTestUtils.setField(emitter, "archivedTranscriptTimeline", List.of(segments));
		ReflectionTestUtils.setField(emitter, "archivedTranscriptGeneration", 0L);
	}

	private static Object transcriptSegment(String kind, String text, String toolCallId, long seq) throws Exception {
		Class<?> type = Class.forName("com.example.configmgr.ai.run.SseChatEmitter$TranscriptSegment");
		java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor(String.class, String.class,
			String.class, long.class, String.class);
		constructor.setAccessible(true);
		return constructor.newInstance(kind, text, toolCallId, seq, null);
	}

	private static Map<String, Object> frame(Map<String, Object> values) {
		Map<String, Object> frame = new LinkedHashMap<>(values);
		frame.putIfAbsent("atMs", 1000L);
		return frame;
	}
}
