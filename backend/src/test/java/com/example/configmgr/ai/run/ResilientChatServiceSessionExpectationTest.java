package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.SessionPurgedException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 首轮真实口子链路上的 expectExisting 语义：过期失败关闭且不复活、不改记忆；
 * 未携带标志的首次发送仍走 ensure 创建。
 */
class ResilientChatServiceSessionExpectationTest {

	private static final String SESSION_ID = "1001";

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final RunStore store = mock(RunStore.class);

	private final ResilientChatService service = new ResilientChatService(mock(AiProviderRegistry.class),
			this.chatMemory, new MessageJsonCodec(), this.store, mock(RunRegistry.class), mock(ToolRegistry.class),
			mock(ContextBuilder.class), this.sessionService, new AiProperties(), mock(CancellationRegistry.class),
			mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));

	@Test
	void expectExistingExpiredFailsClosedWithoutResurrectionOrMemoryWrites() {
		when(this.sessionService.isExistingSessionEnsured(SESSION_ID)).thenReturn(false);
		AiChatRequest request = new AiChatRequest(SESSION_ID, "继续", null, null, null, null, null, null, true);

		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.service, "prepareFirstTurnMemory",
				"run-expiry", request))
			.satisfies(ex -> assertThat(ex.getClass().getSimpleName()).isEqualTo("SessionExpiredException"));

		verify(this.sessionService, never()).hasExistingSession(anyString());
		verifyNoInteractions(this.chatMemory);
		verify(this.store, never()).sessionRunIds(anyString());
	}

	@Test
	void expectExistingPurgedPropagatesSessionPurgedException() {
		when(this.sessionService.isExistingSessionEnsured(SESSION_ID))
			.thenThrow(new SessionPurgedException(SESSION_ID));
		AiChatRequest request = new AiChatRequest(SESSION_ID, "继续", null, null, null, null, null, null, true);

		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.service, "prepareFirstTurnMemory",
				"run-purge", request))
			.as("purge 竞态原因原样传播").isInstanceOf(SessionPurgedException.class);

		verify(this.sessionService, never()).hasExistingSession(anyString());
		verifyNoInteractions(this.chatMemory);
	}

	@Test
	void firstTurnWithoutExpectationStillCreatesTheSession() {
		when(this.sessionService.hasExistingSession(SESSION_ID)).thenReturn(false);
		when(this.store.sessionRunIds(SESSION_ID)).thenReturn(java.util.Set.of());
		AiChatRequest request = new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null);

		assertThatCode(() -> ReflectionTestUtils.invokeMethod(this.service, "prepareFirstTurnMemory", "run-new", request))
			.doesNotThrowAnyException();

		verify(this.sessionService).hasExistingSession(SESSION_ID);
		verify(this.sessionService, never()).isExistingSessionEnsured(anyString());
		verify(this.chatMemory).clear(SESSION_ID);
	}

	@Test
	void firstTurnProbeFailureKeepsExistingMemoryWindowWithoutClearingIt() {
		when(this.sessionService.hasExistingSession(SESSION_ID)).thenReturn(true);
		when(this.store.sessionRunIds(SESSION_ID))
			.thenThrow(new AiStateUnavailableException("session run index unavailable"));
		AiChatRequest request = new AiChatRequest(SESSION_ID, "继续", null, null, null, null, null, null, null);

		assertThatCode(() -> ReflectionTestUtils.invokeMethod(this.service, "prepareFirstTurnMemory",
				"run-probe-failed", request)).doesNotThrowAnyException();

		verify(this.sessionService).hasExistingSession(SESSION_ID);
		verify(this.store).sessionRunIds(SESSION_ID);
		verify(this.chatMemory, never()).clear(SESSION_ID);
	}

}
