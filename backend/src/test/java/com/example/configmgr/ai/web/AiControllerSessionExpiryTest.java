package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.SessionExpiredException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 已有会话发送的失败关闭：{@code expectExistingSession=true} 时过期返回 410 {@code SESSION_EXPIRED}
 * 且不占会话门、不建 run；Redis 状态未知返回 503；未携带标志时维持原行为。
 */
class AiControllerSessionExpiryTest {

	private final AiAvailability availability = mock(AiAvailability.class);

	private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

	private final com.example.configmgr.ai.fact.ConversationFactStore facts =
			mock(com.example.configmgr.ai.fact.ConversationFactStore.class);

	private final com.example.configmgr.ai.run.ClaimCoordinator claims =
			mock(com.example.configmgr.ai.run.ClaimCoordinator.class);

	private final com.example.configmgr.ai.run.ClaimToken claim = new com.example.configmgr.ai.run.ClaimToken(
			"owner-expiry", 1L, java.time.Instant.now().plusSeconds(60));

	private final RunStore runStore = mock(RunStore.class);

	private final RunRegistry runRegistry = mock(RunRegistry.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private AiController controller;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		ObjectProvider<ResilientChatService> chatProvider = mock(ObjectProvider.class);
		when(chatProvider.getIfAvailable()).thenReturn(this.chatService);
		when(this.availability.isAvailable()).thenReturn(true);
		when(this.availability.code()).thenReturn("AI_AVAILABLE");
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.runRegistry.of(anyString())).thenReturn(mock(SseChatEmitter.class));
		this.controller = new AiController(this.availability, chatProvider,
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
				this.runStore, this.runRegistry, mock(CancellationRegistry.class), this.redisAvailability,
				this.executor, new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(this.controller, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(this.controller, "aiSessionService", this.sessionService);
		ReflectionTestUtils.setField(this.controller, "conversationFactStore", this.facts);
		ReflectionTestUtils.setField(this.controller, "claimCoordinator", this.claims);
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.of(this.claim));
		when(this.claims.release(any(), any())).thenReturn(true);
	}

	@Test
	void expiredExistingSessionReturns410WithoutGateRunOrMessages() {
		when(this.sessionService.status("1001")).thenReturn(AiSessionService.SessionState.EXPIRED);

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest("1001", "继续", null, null, null, null, null, null, true));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
		assertThat(response.getBody().toString()).contains("SESSION_EXPIRED").contains("NEW_SESSION");
		verify(this.claims, never()).tryClaim(any());
		verify(this.runRegistry, never()).of(anyString());
		verify(this.executor, never()).execute(any(Runnable.class));
	}

	@Test
	void unreadableSessionStateReturns503NotExpired() {
		when(this.sessionService.status("1001")).thenThrow(new AiStateUnavailableException("redis down"));

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest("1001", "继续", null, null, null, null, null, null, true));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		verify(this.claims, never()).tryClaim(any());
	}

	@Test
	void absentExpectationKeepsTheExistingFirstTurnBehaviour() {
		this.controller.chat(new AiChatRequest("1001", "你好", null, null, null, null, null, null, null));

		verifyNoInteractions(this.sessionService);
		verify(this.claims).tryClaim(any());
	}

	@Test
	void sessionExpiredExceptionEmitsSessionExpiredErrorFrame() {
		com.example.configmgr.ai.run.SseChatEmitter out =
				mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new SessionExpiredException("1001"), this.claim, true);

		verify(out).error(org.mockito.ArgumentMatchers.eq(ErrorCodes.SESSION_EXPIRED),
				org.mockito.ArgumentMatchers.anyString());
	}

	@Test
	void sessionPurgedExceptionEmitsSessionPurgedErrorFrame() {
		com.example.configmgr.ai.run.SseChatEmitter out =
				mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new com.example.configmgr.common.SessionPurgedException("1001"), this.claim, true);

		verify(out).error(org.mockito.ArgumentMatchers.eq(ErrorCodes.SESSION_PURGED),
				org.mockito.ArgumentMatchers.anyString());
	}

	@Test
	void expectedSessionEndIsLoggedAsInfoWithoutStackTrace() {
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
				.getLogger(AiController.class);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
				new ch.qos.logback.core.read.ListAppender<>();
		logs.start();
		logger.addAppender(logs);
		try {
			com.example.configmgr.ai.run.SseChatEmitter out =
					mock(com.example.configmgr.ai.run.SseChatEmitter.class);
			ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
					"1001", "run-log", new SessionExpiredException("1001"), this.claim, true);

			java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> events = java.util.List.copyOf(logs.list);
			assertThat(events).noneMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.ERROR
					&& event.getFormattedMessage().contains("uncaught exception"));
			assertThat(events).anyMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.INFO
					&& event.getFormattedMessage().contains("1001")
					&& event.getFormattedMessage().contains("SESSION_EXPIRED"));
		}
		finally {
			logger.detachAppender(logs);
		}
	}

	@Test
	void purgedSessionAlsoReturns410PurgedBeforeGate() {
		when(this.sessionService.status("1001")).thenReturn(AiSessionService.SessionState.PURGED);

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest("1001", "继续", null, null, null, null, null, null, true));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
		assertThat(response.getBody().toString()).contains("SESSION_PURGED");
		verify(this.claims, never()).tryClaim(any());
	}

}
