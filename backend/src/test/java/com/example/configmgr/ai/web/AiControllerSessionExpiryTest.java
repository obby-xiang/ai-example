package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionGate;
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
import static org.mockito.ArgumentMatchers.eq;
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

	private final SessionGate sessionGate = mock(SessionGate.class);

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
		ObjectProvider<ResumeService> resumeProvider = mock(ObjectProvider.class);
		ObjectProvider<StartupResumeRunner> startupProvider = mock(ObjectProvider.class);
		when(this.availability.isAvailable()).thenReturn(true);
		when(this.availability.code()).thenReturn("AI_AVAILABLE");
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.runRegistry.of(anyString())).thenReturn(mock(SseChatEmitter.class));
		this.controller = new AiController(this.availability, chatProvider, resumeProvider, startupProvider,
				mock(ChatMemory.class), this.sessionGate, mock(ConfirmGate.class),
				this.runStore, this.runRegistry, mock(CancellationRegistry.class), this.redisAvailability,
				this.executor, new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(this.controller, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(this.controller, "aiSessionService", this.sessionService);
	}

	@Test
	void expiredExistingSessionReturns410WithoutGateRunOrMessages() {
		when(this.sessionService.status("1001")).thenReturn(AiSessionService.SessionState.EXPIRED);

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest("1001", "继续", null, null, null, null, null, null, true));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
		assertThat(response.getBody().toString()).contains("SESSION_EXPIRED").contains("NEW_SESSION");
		verify(this.sessionGate, never()).acquire(anyString(), anyString());
		verify(this.runRegistry, never()).of(anyString());
		verify(this.executor, never()).execute(any(Runnable.class));
	}

	@Test
	void unreadableSessionStateReturns503NotExpired() {
		when(this.sessionService.status("1001")).thenThrow(new AiStateUnavailableException("redis down"));

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest("1001", "继续", null, null, null, null, null, null, true));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		verify(this.sessionGate, never()).acquire(anyString(), anyString());
	}

	@Test
	void absentExpectationKeepsTheExistingFirstTurnBehaviour() {
		this.controller.chat(new AiChatRequest("1001", "你好", null, null, null, null, null, null, null));

		verifyNoInteractions(this.sessionService);
		verify(this.sessionGate).acquire(anyString(), anyString());
	}

	@Test
	void sessionExpiredExceptionEmitsSessionExpiredErrorFrame() {
		com.example.configmgr.ai.run.SseChatEmitter out =
				mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new SessionExpiredException("1001"));

		verify(out).error(org.mockito.ArgumentMatchers.eq(ErrorCodes.SESSION_EXPIRED),
				org.mockito.ArgumentMatchers.anyString());
	}

	@Test
	void sessionPurgedExceptionEmitsSessionPurgedErrorFrame() {
		com.example.configmgr.ai.run.SseChatEmitter out =
				mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new com.example.configmgr.common.SessionPurgedException("1001"));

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
					"1001", "run-log", new SessionExpiredException("1001"));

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
		verify(this.sessionGate, never()).acquire(anyString(), anyString());
	}

	// ── Task 2: 环外失败拒写后按权威状态分流 ─────────────────────────────────

	@Test
	void outsideTurnRefusalOnCancelledDoesNotEmitErrorOrUnconfirmed() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		RunSnapshot cancelled = outsideSnapshot(RunSnapshot.CANCELLED, true);
		when(this.runStore.get("run-sse")).thenReturn(initial, cancelled);
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out, never()).error(anyString(), anyString());
		verify(out, never()).unresolvedEnding(anyString(), anyString(), any());
		verify(out, never()).reconcileTerminalFrame(anyString());
	}

	@Test
	void outsideTurnRefusalOnDoneReconcilesExistingTerminal() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		RunSnapshot done = outsideSnapshot(RunSnapshot.DONE, false);
		when(this.runStore.get("run-sse")).thenReturn(initial, done);
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out).reconcileTerminalFrame(anyString());
		verify(out, never()).error(anyString(), anyString());
		verify(out, never()).unresolvedEnding(anyString(), anyString(), any());
	}

	@Test
	void outsideTurnRefusalOnFailedReconcilesExistingTerminal() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		RunSnapshot failed = outsideSnapshot(RunSnapshot.FAILED, false);
		when(this.runStore.get("run-sse")).thenReturn(initial, failed);
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out).reconcileTerminalFrame(anyString());
		verify(out, never()).error(anyString(), anyString());
		verify(out, never()).unresolvedEnding(anyString(), anyString(), any());
	}

	@Test
	void outsideTurnRefusalOnSuspendedEmitsRecoverableUnconfirmed() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		RunSnapshot suspended = outsideSnapshot(RunSnapshot.SUSPENDED, false);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-outside");
		pending.setName("navigate_to");
		pending.setStatus(PendingToolCall.PENDING);
		suspended.setInFlightToolCalls(java.util.List.of(pending));
		when(this.runStore.get("run-sse")).thenReturn(initial, suspended);
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
				eq(java.util.Map.of("unconfirmed", true)));
		verify(out, never()).error(anyString(), anyString());
	}

	@Test
	void outsideTurnRefusalOnRunningEmitsRecoverableUnconfirmed() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		RunSnapshot running = outsideSnapshot(RunSnapshot.RUNNING, false);
		when(this.runStore.get("run-sse")).thenReturn(initial, running);
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
				eq(java.util.Map.of("unconfirmed", true)));
		verify(out, never()).error(anyString(), anyString());
	}

	@Test
	void outsideTurnRefusalOnNullReadEmitsRecoverableUnconfirmed() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		when(this.runStore.get("run-sse")).thenReturn(initial, (RunSnapshot) null);
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
				eq(java.util.Map.of("unconfirmed", true)));
		verify(out, never()).error(anyString(), anyString());
	}

	@Test
	void outsideTurnRefusalOnThrowingReadEmitsRecoverableUnconfirmed() {
		RunSnapshot initial = outsideSnapshot(RunSnapshot.RUNNING, false);
		when(this.runStore.get("run-sse")).thenReturn(initial)
				.thenThrow(new AiStateUnavailableException("post-refusal read failed"));
		when(this.runStore.isTerminalSavedUnlessCancelled(initial)).thenReturn(false);
		com.example.configmgr.ai.run.SseChatEmitter out = mock(com.example.configmgr.ai.run.SseChatEmitter.class);

		ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
				"1001", "run-sse", new RuntimeException("boom"));

		verify(out).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
				eq(java.util.Map.of("unconfirmed", true)));
		verify(out, never()).error(anyString(), anyString());
	}

	private static RunSnapshot outsideSnapshot(String status, boolean cancelled) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("run-sse");
		snapshot.setSessionId("1001");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setLanguage("ZH");
		snapshot.setStatus(status);
		snapshot.setCancelled(cancelled);
		snapshot.setMessageJson(java.util.List.of());
		return snapshot;
	}

	@Test
	void outsideTurnErrorLogsDirectlyTwiceWithThrowableLast() {
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
				.getLogger(AiController.class);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
				new ch.qos.logback.core.read.ListAppender<>();
		logs.start();
		logger.addAppender(logs);
		try {
			com.example.configmgr.ai.run.SseChatEmitter out =
					mock(com.example.configmgr.ai.run.SseChatEmitter.class);
			RuntimeException failure = new RuntimeException("outside-turn-boom");
			ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
					"1001", "run-log", failure);
			ReflectionTestUtils.invokeMethod(this.controller, "handleOutsideTurnException", this.chatService, out,
					"1001", "run-log", failure);

			java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> events = java.util.List.copyOf(logs.list);
			assertThat(events.stream().filter(event -> event.getLevel() == ch.qos.logback.classic.Level.ERROR
					&& event.getFormattedMessage().contains("uncaught exception in AI turn"))).hasSize(2)
					.allMatch(event -> event.getThrowableProxy() != null
							&& event.getThrowableProxy().getClassName().equals(RuntimeException.class.getName())
							&& event.getThrowableProxy().getMessage().equals("outside-turn-boom"));
		}
		finally {
			logger.detachAppender(logs);
			logs.stop();
		}
	}

}
