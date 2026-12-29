package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.context.ContextBreakdownService;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.CancelledRunFinalizer;
import com.example.configmgr.ai.run.ClientRequestRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.session.AiConversationVersionGuard;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.SessionExpiredException;
import com.example.configmgr.common.SessionPurgedException;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Task 2（装配纠偏）：用户写入口统一委托 RunStore 持有的生产 Guard，首副作用前判版本。
 * Mock RunStore 默认 no-op 只是既有测试缝；版本拒绝由显式 stub 的既有异常证明。
 */
class AiControllerConversationVersionTest {

	private static final String SESSION = "1001";

	private static final String RUN_ID = "run-version-gate";

	private static final String CLIENT_REQUEST_ID = "req-version-1";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final AiAvailability availability = mock(AiAvailability.class);

	private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final ResumeService resumeService = mock(ResumeService.class);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final ConfirmGate confirmGate = mock(ConfirmGate.class);

	private final RunStore runStore = mock(RunStore.class);

	private final RunRegistry runRegistry = mock(RunRegistry.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ClientRequestRegistry clientRequests = mock(ClientRequestRegistry.class);

	private final CancelledRunFinalizer cancelFinalizer = mock(CancelledRunFinalizer.class);

	private final SessionActivityRenewal activityRenewal = mock(SessionActivityRenewal.class);

	private final FrameStore frameStore = mock(FrameStore.class);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final ContextBreakdownService contextBreakdownService = mock(ContextBreakdownService.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final AiProperties properties = new AiProperties();

	private RequestContextUtils.SafeCloseable identity;

	private AiController controller;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
		when(this.availability.isAvailable()).thenReturn(true);
		when(this.availability.code()).thenReturn("AI_AVAILABLE");
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.redisAvailability.reason()).thenReturn("redis down");
		when(this.redisAvailability.describeForResponse()).thenReturn(Map.of());
		when(this.runStore.instanceId()).thenReturn("inst-a");
		this.controller = new AiController(this.availability, providerOf(this.chatService),
				providerOf(this.resumeService), providerOf((StartupResumeRunner) null), this.chatMemory,
				this.sessionGate, this.confirmGate, this.runStore, this.runRegistry, this.cancellations,
				this.redisAvailability, this.executor, this.properties, mock(Environment.class),
				mock(JobWatchdog.class));
		ReflectionTestUtils.setField(this.controller, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(this.controller, "clientRequests", this.clientRequests);
		ReflectionTestUtils.setField(this.controller, "sessionActivityRenewal", this.activityRenewal);
		ReflectionTestUtils.setField(this.controller, "cancelFinalizer", this.cancelFinalizer);
		ReflectionTestUtils.setField(this.controller, "frameStore", this.frameStore);
		ReflectionTestUtils.setField(this.controller, "transcript", this.transcript);
		ReflectionTestUtils.setField(this.controller, "contextBreakdownService", this.contextBreakdownService);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void productionClassesHaveNoOptionalVersionGuardFieldAndRunStoreOwnsFinalGuard() throws Exception {
		assertThat(java.util.Arrays.stream(AiController.class.getDeclaredFields())
				.map(Field::getName)).doesNotContain("conversationVersionGuard");
		assertThat(java.util.Arrays.stream(ResilientChatService.class.getDeclaredFields())
				.map(Field::getName)).doesNotContain("conversationVersionGuard");
		assertThat(java.util.Arrays.stream(ResumeService.class.getDeclaredFields())
				.map(Field::getName)).doesNotContain("conversationVersionGuard");
		Field guard = RunStore.class.getDeclaredField("conversationVersionGuard");
		assertThat(Modifier.isFinal(guard.getModifiers())).isTrue();
		assertThat(guard.getType()).isEqualTo(AiConversationVersionGuard.class);
		assertThat(RunStore.class.getMethod("requireCurrentConversationVersion", String.class)).isNotNull();
		assertThat(RunStore.class.getMethod("requireCurrentConversationVersion", String.class, long.class,
				long.class)).isNotNull();
		assertThat(RunStore.class.getMethod("requireReadableConversationVersion", String.class)).isNotNull();
	}

	@Test
	void chatRejectsOldVersionBeforeDuplicateShortCircuitAndSessionGate() {
		failSession(AiConversationVersionException.unsupported(SESSION));
		when(this.clientRequests.boundRunId(SESSION, CLIENT_REQUEST_ID)).thenReturn("bound-run");

		ResponseEntity<?> response = this.controller.chat(new AiChatRequest(SESSION, "继续", null, null, null,
				null, CLIENT_REQUEST_ID, null, true));

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verify(this.runStore).requireCurrentConversationVersion(SESSION);
		verify(this.clientRequests, never()).boundRunId(anyString(), anyString());
		verify(this.clientRequests, never()).claim(anyString(), anyString(), anyString());
		verify(this.sessionGate, never()).acquire(anyString(), anyString());
		verify(this.chatService, never()).chat(anyString(), any(), any());
		verify(this.runRegistry, never()).of(anyString());
		verifyNoInteractions(this.executor);
	}

	@Test
	void chatMapsInvalidUnavailablePurgedAndExpiredVersionExceptions() {
		doThrow(AiConversationVersionException.invalid(SESSION), new AiStateUnavailableException("redis down"),
				new SessionPurgedException(SESSION), new SessionExpiredException(SESSION))
				.when(this.runStore).requireCurrentConversationVersion(SESSION);

		assertVersionError(this.controller.chat(chatRequest(null)),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
		assertVersionError(this.controller.chat(chatRequest(null)),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE);
		assertVersionError(this.controller.chat(chatRequest(null)), HttpStatus.GONE, ErrorCodes.SESSION_PURGED);
		assertVersionError(this.controller.chat(chatRequest(null)), HttpStatus.GONE, ErrorCodes.SESSION_EXPIRED);

		verify(this.sessionGate, never()).acquire(anyString(), anyString());
		verify(this.chatService, never()).chat(anyString(), any(), any());
		verifyNoInteractions(this.executor);
	}

	@Test
	void chatCurrentVersionContinuesAfterVersionCheck() {
		when(this.sessionGate.acquire(eq(SESSION), anyString())).thenReturn(null);
		when(this.runRegistry.of(anyString())).thenReturn(mock(SseChatEmitter.class));

		ResponseEntity<?> response = this.controller.chat(chatRequest(null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		InOrder order = inOrder(this.runStore, this.sessionGate);
		order.verify(this.runStore).requireCurrentConversationVersion(SESSION);
		order.verify(this.sessionGate).acquire(eq(SESSION), anyString());
		verify(this.executor).execute(any(Runnable.class));
	}

	@Test
	void confirmRejectsOldVersionBeforeTouchAndWorkspaceContextWrite() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		failRun(AiConversationVersionException.unsupported(SESSION));

		ResponseEntity<?> response = this.controller.confirm(
				new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null));

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verify(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);
		assertNoConfirmWrites();
	}

	@Test
	void confirmFailsClosedOnInvalidUnavailablePurgedAndExpiredVersions() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		doThrow(AiConversationVersionException.invalid(SESSION), new AiStateUnavailableException("redis down"),
				new SessionPurgedException(SESSION), new SessionExpiredException(SESSION))
				.when(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);

		assertVersionError(this.controller.confirm(
						new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null)),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
		assertVersionError(this.controller.confirm(
						new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null)),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE);
		assertVersionError(this.controller.confirm(
						new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null)),
				HttpStatus.GONE, ErrorCodes.SESSION_PURGED);
		assertVersionError(this.controller.confirm(
						new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null)),
				HttpStatus.GONE, ErrorCodes.SESSION_EXPIRED);
		assertNoConfirmWrites();
	}

	@Test
	void confirmUnresolvedSnapshotFailsClosedAsUnknownRun() {
		when(this.runStore.get(RUN_ID)).thenReturn(null);
		doThrow(new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "sessionId must be a positive decimal long string"))
				.when(this.runStore).requireCurrentConversationVersion(isNull());

		ResponseEntity<?> response = this.controller.confirm(
				new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null));

		assertVersionError(response, HttpStatus.NOT_FOUND, ErrorCodes.UNKNOWN_RUN);
		verify(this.runStore).requireCurrentConversationVersion(isNull());
		assertNoConfirmWrites();
	}

	@Test
	void confirmCurrentVersionContinuesThroughTouchAndGate() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		PendingToolCall pending = pending("call-confirm", PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED);
		when(this.confirmGate.submitDecision(RUN_ID, "call-confirm", true, null))
				.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		ResponseEntity<?> response = this.controller.confirm(
				new ConfirmRequest(RUN_ID, "call-confirm", true, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);
		verify(this.runStore).isActiveRunTouched(RUN_ID);
		verify(this.confirmGate).submitDecision(RUN_ID, "call-confirm", true, null);
	}

	@Test
	void frontendResultRejectsOldVersionBeforeTouchAndWorkspaceContextWrite() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		failRun(AiConversationVersionException.unsupported(SESSION));

		ResponseEntity<?> response = this.controller.frontendToolResult(new FrontendToolResultRequest(RUN_ID,
				"call-frontend", "{}", "frontend", false, null, null, null));

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verifyNoInteractions(this.confirmGate);
		verify(this.runStore, never()).isActiveRunTouched(anyString());
		verify(this.runStore, never()).isActiveRunTouched(any(RunSnapshot.class));
		verify(this.runStore, never()).pendingLenient(anyString(), anyString());
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(), any());
	}

	@Test
	void frontendResultFailsClosedOnInvalidAndUnavailableVersion() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		doThrow(AiConversationVersionException.invalid(SESSION), new AiStateUnavailableException("redis down"))
				.when(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);

		assertVersionError(this.controller.frontendToolResult(new FrontendToolResultRequest(RUN_ID,
						"call-frontend", "{}", "frontend", false, null, null, null)),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
		assertVersionError(this.controller.frontendToolResult(new FrontendToolResultRequest(RUN_ID,
						"call-frontend", "{}", "frontend", false, null, null, null)),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE);
		verifyNoInteractions(this.confirmGate);
		verify(this.runStore, never()).isActiveRunTouched(anyString());
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(), any());
	}

	@Test
	void frontendResultCurrentVersionContinuesThroughTouchAndGate() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		PendingToolCall pending = pending("call-frontend", PendingToolCall.KIND_FRONTEND, PendingToolCall.PENDING);
		when(this.runStore.pendingLenient(RUN_ID, "call-frontend")).thenReturn(pending);
		when(this.confirmGate.submitFrontendResult(RUN_ID, "call-frontend", "{}", "frontend", false, null, null))
				.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		ResponseEntity<?> response = this.controller.frontendToolResult(new FrontendToolResultRequest(RUN_ID,
				"call-frontend", "{}", "frontend", false, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);
		verify(this.runStore).isActiveRunTouched(RUN_ID);
		verify(this.confirmGate).submitFrontendResult(RUN_ID, "call-frontend", "{}", "frontend", false, null,
				null);
	}

	@Test
	void resumeRejectsOldVersionBeforeCallingResumeService() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		failRun(AiConversationVersionException.unsupported(SESSION));

		ResponseEntity<?> response = this.controller.resume(RUN_ID);

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verifyNoInteractions(this.resumeService, this.activityRenewal, this.sessionGate);
	}

	@Test
	void resumeUnresolvedSnapshotFailsClosedWithoutCallingResumeService() {
		when(this.runStore.get(RUN_ID)).thenReturn(null);
		doThrow(new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "sessionId must be a positive decimal long string"))
				.when(this.runStore).requireCurrentConversationVersion(isNull());

		ResponseEntity<?> response = this.controller.resume(RUN_ID);

		assertVersionError(response, HttpStatus.NOT_FOUND, ErrorCodes.UNKNOWN_RUN);
		verifyNoInteractions(this.resumeService, this.activityRenewal);
	}

	@Test
	void resumeMapsVersionExceptionsThrownByServiceOrGate() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		when(this.resumeService.resume(RUN_ID))
				.thenThrow(AiConversationVersionException.unsupported(SESSION),
						AiConversationVersionException.invalid(SESSION),
						new AiStateUnavailableException("redis down"),
						new SessionPurgedException(SESSION),
						new SessionExpiredException(SESSION));

		assertVersionError(this.controller.resume(RUN_ID), HttpStatus.CONFLICT,
				ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		assertVersionError(this.controller.resume(RUN_ID), HttpStatus.SERVICE_UNAVAILABLE,
				ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
		assertVersionError(this.controller.resume(RUN_ID), HttpStatus.SERVICE_UNAVAILABLE,
				ErrorCodes.AI_REDIS_UNAVAILABLE);
		assertVersionError(this.controller.resume(RUN_ID), HttpStatus.GONE, ErrorCodes.SESSION_PURGED);
		assertVersionError(this.controller.resume(RUN_ID), HttpStatus.GONE, ErrorCodes.SESSION_EXPIRED);
		verify(this.resumeService, times(5)).resume(RUN_ID);
		verifyNoInteractions(this.activityRenewal);
	}

	@Test
	void cancelRejectsOldVersionBeforeCancelFlagAndHandoff() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		failRun(AiConversationVersionException.unsupported(SESSION));

		ResponseEntity<?> response = this.controller.cancel(RUN_ID);

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verifyNoInteractions(this.cancellations, this.cancelFinalizer, this.activityRenewal, this.confirmGate);
	}

	@Test
	void cancelWithUnresolvedSnapshotFailsClosedWithoutWriting() {
		when(this.runStore.get(RUN_ID)).thenReturn(null);
		doThrow(new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "sessionId must be a positive decimal long string"))
				.when(this.runStore).requireCurrentConversationVersion(isNull());

		ResponseEntity<?> response = this.controller.cancel(RUN_ID);

		assertVersionError(response, HttpStatus.NOT_FOUND, ErrorCodes.UNKNOWN_RUN);
		verifyNoInteractions(this.cancellations, this.cancelFinalizer, this.activityRenewal, this.frameStore);
	}

	@Test
	void cancelCurrentVersionContinuesThroughCancelAndRenewal() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		when(this.cancellations.status(RUN_ID)).thenReturn(Map.of("redisFlag", false, "localFlag", false));
		when(this.cancellations.cancel(RUN_ID, "inst-a"))
				.thenReturn(new CancellationRegistry.CancelResult(true, true, RUN_ID));

		ResponseEntity<?> response = this.controller.cancel(RUN_ID);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);
		verify(this.cancellations).cancel(RUN_ID, "inst-a");
		verify(this.activityRenewal).renewActivity(eq(TENANT), eq(USER), eq(SESSION), eq(RUN_ID), anyString());
	}

	@Test
	void cancelClientRequestRejectsOldVersionBeforeTombstoneAndRenewal() {
		failSession(AiConversationVersionException.unsupported(SESSION));

		ResponseEntity<?> response = this.controller.cancelClientRequest(
				new ClientRequestCancelRequest(SESSION, CLIENT_REQUEST_ID));

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verifyNoInteractions(this.clientRequests, this.cancellations, this.cancelFinalizer, this.activityRenewal);
	}

	@Test
	void cancelClientRequestRejectsInvalidRequestWithoutWrites() {
		ResponseEntity<?> invalidSession = this.controller.cancelClientRequest(
				new ClientRequestCancelRequest("not-a-session", CLIENT_REQUEST_ID));
		assertThat(invalidSession.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

		ResponseEntity<?> missingRequestId = this.controller.cancelClientRequest(
				new ClientRequestCancelRequest(SESSION, " "));
		assertThat(missingRequestId.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

		verifyNoInteractions(this.clientRequests, this.cancellations, this.cancelFinalizer, this.activityRenewal);
	}

	@Test
	void eventsRejectOldVersionBeforeTouchHandoffAndSelfHeal() {
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot(RUN_ID, SESSION));
		failRun(AiConversationVersionException.unsupported(SESSION));
		when(this.frameStore.lastSeqIfKnown(RUN_ID)).thenReturn(OptionalLong.empty());

		ResponseEntity<?> response = this.controller.events(RUN_ID, null, new MockHttpServletResponse());

		assertVersionError(response, HttpStatus.CONFLICT, ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
		verify(this.runStore, never()).isActiveRunTouched(any(RunSnapshot.class));
		verify(this.runStore, never()).isActiveRunTouched(anyString());
		verifyNoInteractions(this.runRegistry, this.confirmGate, this.cancelFinalizer, this.frameStore);
	}

	@Test
	void eventsUnresolvedSnapshotFailsClosedWithoutTouchOrSelfHeal() {
		when(this.runStore.get(RUN_ID)).thenReturn(null);
		doThrow(new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "sessionId must be a positive decimal long string"))
				.when(this.runStore).requireCurrentConversationVersion(isNull());

		ResponseEntity<?> response = this.controller.events(RUN_ID, null, new MockHttpServletResponse());

		assertVersionError(response, HttpStatus.NOT_FOUND, ErrorCodes.UNKNOWN_RUN);
		verify(this.runStore, never()).isActiveRunTouched(any(RunSnapshot.class));
		verify(this.runStore, never()).isActiveRunTouched(anyString());
		verifyNoInteractions(this.runRegistry, this.confirmGate, this.cancelFinalizer, this.frameStore);
	}

	@Test
	void directSessionReadsRejectInvalidVersionWith503BeforeAnyRead() {
		doThrow(AiConversationVersionException.invalid(SESSION))
				.when(this.runStore).requireReadableConversationVersion(SESSION);

		assertVersionError(this.controller.history(SESSION, null, null),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
		assertVersionError(this.controller.context(SESSION, null),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
		assertVersionError(this.controller.runsCurrent(SESSION),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_CONVERSATION_VERSION_INVALID);

		verify(this.runStore, times(3)).requireReadableConversationVersion(SESSION);
		verifyNoInteractions(this.transcript, this.contextBreakdownService, this.chatMemory);
		verify(this.runStore, never()).sessionCurrentRunId(anyString());
	}

	@Test
	void directSessionReadsRejectUnavailableVersionWithRedis503BeforeAnyRead() {
		doThrow(new AiStateUnavailableException("redis down"))
				.when(this.runStore).requireReadableConversationVersion(SESSION);

		assertVersionError(this.controller.history(SESSION, null, null),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE);
		assertVersionError(this.controller.context(SESSION, null),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE);
		assertVersionError(this.controller.runsCurrent(SESSION),
				HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.AI_REDIS_UNAVAILABLE);

		verify(this.runStore, times(3)).requireReadableConversationVersion(SESSION);
		verifyNoInteractions(this.transcript, this.contextBreakdownService, this.chatMemory);
		verify(this.runStore, never()).sessionCurrentRunId(anyString());
	}

	@Test
	void directSessionReadsKeepReadOnlySuccessForUnsupportedAndNotFoundVersions() {
		when(this.chatMemory.get(SESSION)).thenReturn(List.of());
		when(this.contextBreakdownService.snapshot(eq(SESSION), anyList(), anyBoolean()))
				.thenReturn(Map.<String, Object>of("usedTokens", 0));
		when(this.transcript.readPage(eq(SESSION), isNull(), isNull()))
				.thenReturn(new ConversationTranscriptStore.ReadPage(List.of(), 0L, 0L, null, false, false));
		when(this.runStore.sessionCurrentRunId(SESSION)).thenReturn(null);

		for (int i = 0; i < 2; i++) {
			assertThat(this.controller.history(SESSION, null, null).getStatusCode())
					.isEqualTo(HttpStatus.OK);
			assertThat(this.controller.context(SESSION, null).getStatusCode())
					.isEqualTo(HttpStatus.OK);
			assertThat(this.controller.runsCurrent(SESSION).getStatusCode())
					.isEqualTo(HttpStatus.OK);
		}

		verify(this.runStore, times(6)).requireReadableConversationVersion(SESSION);
		verify(this.transcript, times(2)).readPage(SESSION, null, null);
		verify(this.contextBreakdownService, times(2)).snapshot(eq(SESSION), anyList(), eq(false));
		verify(this.runStore, times(2)).sessionCurrentRunId(SESSION);
	}

	private void failSession(RuntimeException ex) {
		doThrow(ex).when(this.runStore).requireCurrentConversationVersion(SESSION);
	}

	private void failRun(RuntimeException ex) {
		doThrow(ex).when(this.runStore).requireCurrentConversationVersion(SESSION, TENANT, USER);
	}

	private static AiChatRequest chatRequest(String clientRequestId) {
		return new AiChatRequest(SESSION, "你好", null, null, null, null, clientRequestId, null, null);
	}

	private void assertNoConfirmWrites() {
		verifyNoInteractions(this.confirmGate);
		verify(this.runStore, never()).isActiveRunTouched(anyString());
		verify(this.runStore, never()).isActiveRunTouched(any(RunSnapshot.class));
		verify(this.runStore, never()).pendingLenient(anyString(), anyString());
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(), any());
	}

	@SuppressWarnings("unchecked")
	private static void assertVersionError(ResponseEntity<?> response, HttpStatus status, String code) {
		assertThat(response.getStatusCode()).isEqualTo(status);
		assertThat(response.getBody()).isInstanceOf(Map.class);
		assertThat((Map<String, Object>) response.getBody()).containsEntry("code", code);
	}

	private static RunSnapshot snapshot(String runId, String sessionId) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(sessionId);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setLanguage("ZH");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		return snapshot;
	}

	private static PendingToolCall pending(String toolCallId, String kind, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setKind(kind);
		pending.setStatus(status);
		pending.setName("test_tool");
		return pending;
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> providerOf(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

}
