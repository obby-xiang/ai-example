package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * emitter 已装配但 hydrate/投影失败：不得写 run 终态/uisnap/uiver/termout，也不得用空 parts 覆盖快照。
 */
class TerminalProjectionFailureCommitTest {

	private static final String RUN_ID = "run-projection-fail";

	@Test
	void hydrateFailureRefusesCommitAndLeavesAuthoritativeKeysUntouched() {
		RunStore store = mock(RunStore.class);
		when(store.readUiSnapshot(RUN_ID)).thenReturn(
				"{\"runId\":\"" + RUN_ID + "\",\"snapshotVersion\":\"6\",\"coveredSeq\":\"3\"}");
		when(store.readUiSnapshotVersion(RUN_ID)).thenReturn(7L);
		SseChatEmitter out = new SseChatEmitter(RUN_ID, store, new InMemoryFrameStore(new ArrayList<>()),
				Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(),
				new FakeWakeBus(new ArrayList<>()), null, null);
		ResilientChatService service = service(store);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId("session-projection-fail");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(2L);
		snapshot.setTurnStartedAtMs(1L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setMessageJson(new MessageJsonCodec().serializeAll(
				List.of(new org.springframework.ai.chat.messages.UserMessage("问"))));
		snapshot.setContext(AiContext.empty().toMap());

		Object outcome = ReflectionTestUtils.invokeMethod(service, "commitTerminal", snapshot, out,
				RunSnapshot.FAILED, "AI_RUN_FAILED", "失败", false);

		Object committed = ReflectionTestUtils.invokeMethod(outcome, "committed");
		Object reason = ReflectionTestUtils.invokeMethod(outcome, "reason");
		Object historyComplete = ReflectionTestUtils.invokeMethod(outcome, "historyComplete");
		assertThat(committed).isEqualTo(false);
		assertThat(reason).isEqualTo("PROJECTION_FAILED");
		assertThat(historyComplete).isNotEqualTo(true);
		verify(store, never()).commitTerminal(any(), anyString(), anyLong(), anyString());
	}

	private ResilientChatService service(RunStore store) {
		ResilientChatService service = new ResilientChatService(
				mock(AiProviderRegistry.class), mock(ChatMemory.class), new MessageJsonCodec(), store,
				mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), new AiProperties(), mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), null);
		ReflectionTestUtils.setField(service, "transcript", mock(ConversationTranscriptStore.class));
		ReflectionTestUtils.setField(service, "terminalRelay", mock(TerminalOutboxRelay.class));
		return service;
	}

}
