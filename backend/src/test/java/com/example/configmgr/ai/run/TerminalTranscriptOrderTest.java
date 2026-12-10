package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.TranscriptEntry;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 终态 transcript 条目只来自 {@link UiRunProjector} 的唯一时间线：用户条目在前，正文/工具按帧序，
 * 工具卡与工具条目同源；不再扫描 Stream 反推。
 */
class TerminalTranscriptOrderTest {

	private static final String RUN_ID = "run-terminal-order";

	private final UiRunProjector projector = new UiRunProjector(RUN_ID);

	@Test
	void terminalEntriesFollowTheProjectorTimelineWithoutStreamRescan() {
		this.projector.recordFrame(frame("start", "sessionId", "session-order"), 1L);
		this.projector.recordFrame(frame("message_start", "kind", "text"), 2L);
		this.projector.recordFrame(frame("delta", "kind", "text", "text", "你好"), 3L);
		this.projector.recordFrame(frame("message_end", "kind", "text"), 4L);
		this.projector.recordFrame(frame("tool_start", "toolCallId", "call-1", "name", "create_task",
				"kind", PendingToolCall.KIND_CONFIRM, "args", "{\"name\":\"t\"}"), 5L);
		this.projector.recordFrame(frame("tool_result", "toolCallId", "call-1", "result", "已创建",
				"status", PendingToolCall.EXECUTED, "outcome", "ok", "executed", true), 6L);
		this.projector.recordFrame(frame("delta", "kind", "text", "text", "完成"), 7L);

		List<TranscriptEntry> entries = this.projector.terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false,
						"问", 10L, 11L));

		assertThat(entries).extracting(TranscriptEntry::kind)
			.containsExactly("user", "assistant", "tool", "assistant");
		assertThat(entries).extracting(TranscriptEntry::entryId).containsExactly(
				RUN_ID + ":user",
				RUN_ID + ":assistant:call-1",
				RUN_ID + ":tool:call-1",
				RUN_ID + ":assistant:text-7");
		TranscriptEntry toolAssistant = entries.get(1);
		assertThat(toolAssistant.text()).isEqualTo("你好");
		assertThat(toolAssistant.toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("call-1"));
		assertThat(toolAssistant.toolCallStates()).containsKey("call-1");
		assertThat(toolAssistant.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("text", "tool");
		TranscriptEntry toolEntry = entries.get(2);
		assertThat(toolEntry.name()).isEqualTo("create_task");
		assertThat(toolEntry.status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(toolEntry.result()).isEqualTo("已创建");
		assertThat(entries.get(3).text()).isEqualTo("完成");
	}

	@Test
	void terminalCommitPrecedesRelayAndNoDirectTranscriptAppendHappens() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript =
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = org.mockito.Mockito.mock(TerminalOutboxRelay.class);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId("session-order");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(2L);
		snapshot.setTurnStartedAtMs(1L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setMessageJson(new com.example.configmgr.ai.memory.MessageJsonCodec()
				.serializeAll(List.of(new org.springframework.ai.chat.messages.UserMessage("问"))));
		snapshot.setContext(com.example.configmgr.ai.tool.AiContext.empty().toMap());
		org.mockito.Mockito.when(store.get(RUN_ID)).thenReturn(snapshot);
		org.mockito.Mockito.when(store.isWritePermitted(RUN_ID, "terminal snapshot/memory")).thenReturn(true);
		org.mockito.Mockito.when(store.isWritePermitted(RUN_ID, "memory convergence")).thenReturn(true);
		org.mockito.Mockito.when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		org.mockito.Mockito.when(store.ledger(RUN_ID)).thenReturn(List.of());
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		List<TranscriptEntry> entries = List.of(com.example.configmgr.ai.history.TranscriptEntries.user(
				RUN_ID, 1L, 1L, "问"));
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any()))
			.thenReturn(new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 2L, entries));
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(RunStore.TerminalCommitResult.COMMITTED);
		org.mockito.Mockito.when(relay.relay(org.mockito.ArgumentMatchers.any(TerminalOutbox.class),
				org.mockito.ArgumentMatchers.eq(false)))
			.thenReturn(new TerminalOutboxRelay.Result(true, true, 1, 1, null));
		ResilientChatService service = service(store, transcript, relay);
		org.assertj.core.api.Assertions.assertThat(
				org.springframework.test.util.ReflectionTestUtils.getField(service, "terminalRelay")).isNotNull();

		persist(service, snapshot, out);
		org.mockito.Mockito.verify(out).terminalMaterial(org.mockito.ArgumentMatchers.any());

		org.mockito.InOrder order = org.mockito.Mockito.inOrder(store, relay);
		order.verify(store).commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString());
		order.verify(relay).relay(org.mockito.ArgumentMatchers.any(TerminalOutbox.class),
				org.mockito.ArgumentMatchers.eq(false));
		org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).save(snapshot);
		org.mockito.Mockito.verifyNoInteractions(transcript);
	}

	private ResilientChatService service(RunStore store,
			com.example.configmgr.ai.history.ConversationTranscriptStore transcript,
			TerminalOutboxRelay relay) {
		ResilientChatService service = new ResilientChatService(
				org.mockito.Mockito.mock(com.example.configmgr.ai.config.AiProviderRegistry.class),
				org.mockito.Mockito.mock(org.springframework.ai.chat.memory.ChatMemory.class),
				new com.example.configmgr.ai.memory.MessageJsonCodec(), store,
				org.mockito.Mockito.mock(RunRegistry.class),
				org.mockito.Mockito.mock(com.example.configmgr.ai.tool.ToolRegistry.class),
				org.mockito.Mockito.mock(com.example.configmgr.ai.tool.ContextBuilder.class),
				org.mockito.Mockito.mock(com.example.configmgr.ai.session.AiSessionService.class),
				new com.example.configmgr.ai.config.AiProperties(),
				org.mockito.Mockito.mock(CancellationRegistry.class),
				org.mockito.Mockito.mock(ToolActivityBeacon.class), null);
		org.springframework.test.util.ReflectionTestUtils.setField(service, "transcript", transcript);
		org.springframework.test.util.ReflectionTestUtils.setField(service, "terminalRelay", relay);
		return service;
	}

	@Test
	void lightAssemblyWithoutRelayStillCommitsDoneAndEmitsDoneWithDegradedFlags() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript =
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		RunSnapshot snapshot = doneSnapshot(RunSnapshot.RUNNING);
		org.mockito.Mockito.when(store.get(RUN_ID)).thenReturn(snapshot);
		org.mockito.Mockito.when(store.isWritePermitted(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
		org.mockito.Mockito.when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		org.mockito.Mockito.when(store.activeRunIds(org.mockito.ArgumentMatchers.anyString())).thenReturn(java.util.Set.of());
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(RunStore.TerminalCommitResult.COMMITTED);
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any())).thenReturn(
				new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 2L, List.of()));

		finishSuccess(service(store, transcript, null), snapshot, out);

		org.mockito.Mockito.verify(store).commitTerminal(org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
				org.mockito.ArgumentMatchers.anyString());
		org.assertj.core.api.Assertions.assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		org.mockito.Mockito.verify(out).done(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.argThat(extra -> Boolean.FALSE.equals(extra.get("historyComplete"))
						&& Boolean.TRUE.equals(extra.get("transcriptDegraded"))),
				org.mockito.ArgumentMatchers.any());
	}

	@Test
	void alreadyDoneYieldsToExistingDoneWithoutErrorFrame() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript =
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = org.mockito.Mockito.mock(TerminalOutboxRelay.class);
		RunSnapshot snapshot = doneSnapshot(RunSnapshot.DONE);
		org.mockito.Mockito.when(store.get(RUN_ID)).thenReturn(snapshot);
		org.mockito.Mockito.when(store.isWritePermitted(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
		org.mockito.Mockito.when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		org.mockito.Mockito.when(store.activeRunIds(org.mockito.ArgumentMatchers.anyString())).thenReturn(java.util.Set.of());
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(RunStore.TerminalCommitResult.ALREADY_TERMINAL);
		org.mockito.Mockito.when(store.readTerminalOutbox(RUN_ID)).thenReturn(new RunStore.TerminalOutboxState(
				null, TerminalOutbox.HISTORY_WRITTEN, 0L));
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any())).thenReturn(
				new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 2L, List.of()));

		finishSuccess(service(store, transcript, relay), snapshot, out);

		org.mockito.Mockito.verify(out).done(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.argThat(extra -> Boolean.TRUE.equals(extra.get("historyComplete"))),
				org.mockito.ArgumentMatchers.any());
		org.mockito.Mockito.verify(out, org.mockito.Mockito.never()).error(
				org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.any());
	}

	@Test
	void alreadyDoneWithDeletedOutboxLeavesHistoryUnknownInsteadOfDegraded() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript =
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = org.mockito.Mockito.mock(TerminalOutboxRelay.class);
		RunSnapshot snapshot = doneSnapshot(RunSnapshot.DONE);
		org.mockito.Mockito.when(store.get(RUN_ID)).thenReturn(snapshot);
		org.mockito.Mockito.when(store.isWritePermitted(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
		org.mockito.Mockito.when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		org.mockito.Mockito.when(store.activeRunIds(org.mockito.ArgumentMatchers.anyString())).thenReturn(java.util.Set.of());
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(RunStore.TerminalCommitResult.ALREADY_TERMINAL);
		org.mockito.Mockito.when(store.readTerminalOutbox(RUN_ID)).thenReturn(null);
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any())).thenReturn(
				new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 2L, List.of()));

		finishSuccess(service(store, transcript, relay), snapshot, out);

		org.mockito.Mockito.verify(out).done(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.argThat(extra -> !extra.containsKey("historyComplete")
						&& !extra.containsKey("transcriptDegraded")),
				org.mockito.ArgumentMatchers.any());
	}

	@Test
	void degradedDoneKeepsDoneFrameAndAddsHistoryFlags() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript =
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = org.mockito.Mockito.mock(TerminalOutboxRelay.class);
		RunSnapshot snapshot = doneSnapshot(RunSnapshot.RUNNING);
		org.mockito.Mockito.when(store.get(RUN_ID)).thenReturn(snapshot);
		org.mockito.Mockito.when(store.isWritePermitted(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
		org.mockito.Mockito.when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		org.mockito.Mockito.when(store.activeRunIds(org.mockito.ArgumentMatchers.anyString())).thenReturn(java.util.Set.of());
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(RunStore.TerminalCommitResult.COMMITTED);
		org.mockito.Mockito.when(relay.relay(org.mockito.ArgumentMatchers.any(TerminalOutbox.class),
				org.mockito.ArgumentMatchers.eq(false)))
			.thenReturn(new TerminalOutboxRelay.Result(false, false, 1, 0, "UNCONFIRMED"));
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any())).thenReturn(
				new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 2L, List.of()));

		finishSuccess(service(store, transcript, relay), snapshot, out);

		org.mockito.Mockito.verify(out).done(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.argThat(extra -> Boolean.FALSE.equals(extra.get("historyComplete"))
						&& Boolean.TRUE.equals(extra.get("transcriptDegraded"))),
				org.mockito.ArgumentMatchers.any());
		org.mockito.Mockito.verify(out, org.mockito.Mockito.never()).error(
				org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
	}

	@Test
	void minimalTerminalMaterialUsesNextUiVersionAndTerminalStatus() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		org.mockito.Mockito.when(store.readUiSnapshotVersion(RUN_ID)).thenReturn(7L);
		ResilientChatService service = service(store,
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class),
				org.mockito.Mockito.mock(TerminalOutboxRelay.class));

		Object material = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
				"minimalTerminalMaterial", doneSnapshot(RunSnapshot.RUNNING), RunSnapshot.FAILED,
				"AI_RUN_FAILED", "失败");

		assertThat((Long) org.springframework.test.util.ReflectionTestUtils.invokeMethod(material, "snapshotVersion"))
			.isEqualTo(8L);
		assertThat((String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(material, "uiSnapshotJson"))
			.contains("\"status\":\"FAILED\"")
			.as("无帧路径 coveredSeq 必须为 0，不得复制 snapshotVersion")
			.contains("\"coveredSeq\":\"0\"")
			.doesNotContain("\"coveredSeq\":\"8\"");
	}

	@Test
	void commitExceptionMapsToCommitFailedInsteadOfReadOnly() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		RunSnapshot snapshot = doneSnapshot(RunSnapshot.RUNNING);
		org.mockito.Mockito.when(store.readUiSnapshotVersion(RUN_ID)).thenReturn(4L);
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenThrow(new IllegalStateException("redis blip"));
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any())).thenReturn(
				new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 5L, List.of()));
		ResilientChatService service = service(store,
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class),
				org.mockito.Mockito.mock(TerminalOutboxRelay.class));

		Object outcome = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "commitTerminal",
				snapshot, out, RunSnapshot.FAILED, "AI_RUN_FAILED", "失败", false);

		Object reason = org.springframework.test.util.ReflectionTestUtils.invokeMethod(outcome, "reason");
		org.assertj.core.api.Assertions.assertThat(reason).isEqualTo("COMMIT_FAILED");
	}

	@Test
	void existingFailedTerminalConvergesAsErrorNotCancel() {
		RunStore store = org.mockito.Mockito.mock(RunStore.class);
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript =
				org.mockito.Mockito.mock(com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = org.mockito.Mockito.mock(TerminalOutboxRelay.class);
		RunSnapshot snapshot = doneSnapshot(RunSnapshot.RUNNING);
		RunSnapshot failed = doneSnapshot(RunSnapshot.FAILED);
		failed.setError("AI_PROVIDER_GONE：端点不可用");
		org.mockito.Mockito.when(store.get(RUN_ID)).thenReturn(snapshot, failed);
		org.mockito.Mockito.when(store.isWritePermitted(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
		org.mockito.Mockito.when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		org.mockito.Mockito.when(store.commitTerminal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(RunStore.TerminalCommitResult.ALREADY_TERMINAL);
		SseChatEmitter out = org.mockito.Mockito.mock(SseChatEmitter.class);
		org.mockito.Mockito.when(out.terminalMaterial(org.mockito.ArgumentMatchers.any())).thenReturn(
				new SseChatEmitter.TerminalMaterial("{\"runId\":\"" + RUN_ID + "\"}", 2L, List.of()));

		finishSuccess(service(store, transcript, relay), snapshot, out);

		org.mockito.Mockito.verify(out).error(org.mockito.ArgumentMatchers.eq("AI_PROVIDER_GONE"),
				org.mockito.ArgumentMatchers.anyString());
		org.mockito.Mockito.verify(out, org.mockito.Mockito.never()).done(
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
	}

	private RunSnapshot doneSnapshot(String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId("session-order");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(2L);
		snapshot.setTurnStartedAtMs(1L);
		snapshot.setStatus(status);
		snapshot.setMessageJson(new com.example.configmgr.ai.memory.MessageJsonCodec()
				.serializeAll(List.of(new org.springframework.ai.chat.messages.UserMessage("问"))));
		snapshot.setContext(com.example.configmgr.ai.tool.AiContext.empty().toMap());
		return snapshot;
	}

	private void finishSuccess(ResilientChatService service, RunSnapshot snapshot, SseChatEmitter out) {
		com.example.configmgr.ai.gate.SpToolCallingManager.TurnTextCapture capture =
				new com.example.configmgr.ai.gate.SpToolCallingManager.TurnTextCapture();
		capture.reset("终");
		Object accumulator = accumulator(capture);
		org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "finishSuccess", RUN_ID,
				"session-order", accumulator, 1, null, out, turnContext(), "", false);
	}

	private void persist(ResilientChatService service, RunSnapshot snapshot, SseChatEmitter out) {
		com.example.configmgr.ai.gate.SpToolCallingManager.TurnTextCapture capture =
				new com.example.configmgr.ai.gate.SpToolCallingManager.TurnTextCapture();
		capture.reset("终");
		Object accumulator = accumulator(capture);
		org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "persistSuccessSnapshot", RUN_ID,
				"session-order", accumulator, 1, null, out, turnContext(), "", false, "终", "", "终", snapshot);
	}

	private Object turnContext() {
		try {
			Class<?> type = Class.forName("com.example.configmgr.ai.run.ResilientChatService$TurnContext");
			java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructors()[0];
			constructor.setAccessible(true);
			return constructor.newInstance(0, 0, 0, 0, 0, "model", null, 1L, false, "provider", 0L, null, 0);
		} catch (ReflectiveOperationException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private Object accumulator(com.example.configmgr.ai.gate.SpToolCallingManager.TurnTextCapture capture) {
		try {
			java.lang.reflect.Constructor<?> constructor = Class.forName(
							"com.example.configmgr.ai.run.ResilientChatService$Accumulator")
					.getDeclaredConstructor(String.class, com.example.configmgr.ai.gate.SpToolCallingManager.TurnTextCapture.class);
			constructor.setAccessible(true);
			return constructor.newInstance(RUN_ID, capture);
		} catch (ReflectiveOperationException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static Map<String, Object> frame(String type, Object... pairs) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("atMs", 1000L);
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			frame.put(String.valueOf(pairs[i]), pairs[i + 1]);
		}
		return frame;
	}

}
