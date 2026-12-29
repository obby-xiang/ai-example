package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.session.AiConversationVersionGuard;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Task 2（装配纠偏）：{@link ResumeService} 在抢租前与内部复核时统一委托
 * {@code RunStore.requireCurrentConversationVersion}（RunStore 强制持有生产 Guard）；
 * {@link ResilientChatService#chat} 在 beginDrive/session/memory/run 前同样委托。
 * Mock RunStore 默认 no-op 仅为测试缝，版本拒绝由显式 stub 异常证明。
 */
class ResumeServiceConversationVersionTest {

	private static final String RUN_ID = "run-resume-version";

	private static final String SESSION_ID = "1001";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final RunStore store = mock(RunStore.class);

	private final RunRegistry registry = mock(RunRegistry.class);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor suspendExecutor = mock(ThreadPoolTaskExecutor.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final AiSessionService chatSessionService = mock(AiSessionService.class);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final RunStore chatStore = mock(RunStore.class);

	private final ResilientChatService resilientChat = new ResilientChatService(mock(AiProviderRegistry.class),
			this.chatMemory, new MessageJsonCodec(), this.chatStore, mock(RunRegistry.class), mock(ToolRegistry.class),
			mock(ContextBuilder.class), this.chatSessionService, new AiProperties(),
			mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));

	private final ResumeService resumeService = new ResumeService(this.store, this.registry, this.codec,
			this.chatService, this.toolCallingManager, this.suspendExecutor, this.properties, this.cancellations,
			this.limiter);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
		when(this.store.instanceId()).thenReturn("inst-a");
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void oldVersionRejectedBeforeLeaseAcquisitionAndWrites() {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
		doThrow(AiConversationVersionException.unsupported(SESSION_ID))
				.when(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);

		assertThatThrownBy(() -> this.resumeService.resume(RUN_ID))
				.isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
					assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
					assertThat(ex.httpStatus().value()).isEqualTo(409);
				});
		verify(this.store).get(RUN_ID);
		verify(this.store, never()).leaseService();
		assertNoResumeWrites();
	}

	@Test
	void invalidVersionRejectedBeforeLeaseAcquisition() {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
		doThrow(AiConversationVersionException.invalid(SESSION_ID))
				.when(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);

		assertThatThrownBy(() -> this.resumeService.resume(RUN_ID))
				.isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
					assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
					assertThat(ex.httpStatus().value()).isEqualTo(503);
				});
		verify(this.store, never()).leaseService();
		assertNoResumeWrites();
	}

	@Test
	void unavailableVersionRejectedBeforeLeaseAcquisition() {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
		doThrow(new AiStateUnavailableException("redis down"))
				.when(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);

		assertThatThrownBy(() -> this.resumeService.resume(RUN_ID))
				.isInstanceOf(AiStateUnavailableException.class);
		verify(this.store, never()).leaseService();
		assertNoResumeWrites();
	}

	@Test
	void missingSnapshotReturnsNotFoundWithoutLeaseOrVersionCall() {
		when(this.store.get(RUN_ID)).thenReturn(null);

		ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.NOT_FOUND);
		assertThat(result.body()).containsEntry("reason", "UNKNOWN_RUN");
		verify(this.store, never()).leaseService();
		verify(this.store, never()).requireCurrentConversationVersion(anyString());
		verify(this.store, never()).requireCurrentConversationVersion(anyString(), anyLong(), anyLong());
		assertNoResumeWrites();
	}

	@Test
	void invalidSessionIdFromRunStoreFailsClosedWithoutLease() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		snapshot.setSessionId(" ");
		when(this.store.get(RUN_ID)).thenReturn(snapshot);
		doThrow(new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
				"sessionId must be a positive decimal long string"))
				.when(this.store).requireCurrentConversationVersion(" ", TENANT, USER);

		ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
		assertThat(result.body()).containsEntry("reason", "SESSION_UNRESOLVED");
		verify(this.store, never()).leaseService();
		assertNoResumeWrites();
	}

	@Test
	void snapshotReadFailureFailsClosedWithoutLease() {
		when(this.store.get(RUN_ID)).thenThrow(new AiStateUnavailableException("redis down"));

		ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
		assertThat(result.body()).containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
		verify(this.store, never()).leaseService();
		assertNoResumeWrites();
	}

	@Test
	void leaseHoldingResumeRechecksOldVersionBeforeRenewalLoadAndTerminalReconcile() {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.DONE));
		doThrow(AiConversationVersionException.unsupported(SESSION_ID))
				.when(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);
		LeaseService.Lease lease = new LeaseService.Lease("lease-key", 7L, "owner", true);

		assertThatThrownBy(() -> this.resumeService.resume(RUN_ID, false, lease))
				.isInstanceOf(AiConversationVersionException.class);

		verify(this.store, times(1)).get(RUN_ID);
		verify(this.store, never()).leaseService();
		verifyNoInteractions(this.chatService);
		assertNoResumeWrites();
	}

	@Test
	void currentVersionProceedsThroughBothRunStoreDelegationsToLoadResume() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		when(this.store.get(RUN_ID)).thenReturn(snapshot, snapshot, null);

		ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.NOT_FOUND);
		verify(this.store, times(2)).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);
		verify(this.store, times(3)).get(RUN_ID);
		verify(this.store).leaseService();
		verify(this.store, never()).acquireRunLease(anyString());
		verify(this.store, never()).save(any(RunSnapshot.class));
		verifyNoInteractions(this.sessionGate, this.cancellations, this.registry, this.suspendExecutor);
	}

	@Test
	void realRunStoreBuildsOwnFinalGuardAndDelegatesVersionFailure() throws Exception {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.hasKey(anyString())).thenReturn(false);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString()))
				.thenReturn("{\"sessionId\":\"1001\",\"tenantId\":\"1\",\"userId\":\"101\",\"conversationVersion\":0}");
		RunStore real = new RunStore(redis, new AiProperties());

		Field guard = RunStore.class.getDeclaredField("conversationVersionGuard");
		guard.setAccessible(true);
		assertThat(Modifier.isFinal(guard.getModifiers())).isTrue();
		assertThat(guard.getType()).isEqualTo(AiConversationVersionGuard.class);
		assertThat(guard.get(real)).isInstanceOf(AiConversationVersionGuard.class);
		assertThatThrownBy(() -> real.requireCurrentConversationVersion(SESSION_ID, TENANT, USER))
				.isInstanceOfSatisfying(AiConversationVersionException.class, ex -> assertThat(ex.getCode())
						.isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED));
	}

	@Test
	void resilientChatRejectsOldVersionBeforeDriveSessionEnsureMemoryClearOrRunCreation() {
		doThrow(AiConversationVersionException.unsupported(SESSION_ID))
				.when(this.chatStore).requireCurrentConversationVersion(SESSION_ID);
		SseChatEmitter out = mock(SseChatEmitter.class);

		assertThatThrownBy(() -> this.resilientChat.chat("run-version-old", chatRequest(), out))
				.isInstanceOf(AiConversationVersionException.class);

		verify(this.chatStore).requireCurrentConversationVersion(SESSION_ID);
		verifyNoInteractions(out, this.chatSessionService, this.chatMemory);
		verify(this.chatStore, never()).sessionRunIds(anyString());
		verify(this.chatStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void resilientChatFailsClosedOnInvalidAndUnavailableVersion() {
		doThrow(AiConversationVersionException.invalid(SESSION_ID), new AiStateUnavailableException("redis down"))
				.when(this.chatStore).requireCurrentConversationVersion(SESSION_ID);
		SseChatEmitter firstOut = mock(SseChatEmitter.class);
		SseChatEmitter secondOut = mock(SseChatEmitter.class);

		assertThatThrownBy(() -> this.resilientChat.chat("run-invalid", chatRequest(), firstOut))
				.isInstanceOf(AiConversationVersionException.class);
		assertThatThrownBy(() -> this.resilientChat.chat("run-unavailable", chatRequest(), secondOut))
				.isInstanceOf(AiStateUnavailableException.class);

		verifyNoInteractions(firstOut, secondOut, this.chatSessionService, this.chatMemory);
		verify(this.chatStore, never()).sessionRunIds(anyString());
		verify(this.chatStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void resilientChatCurrentVersionProceedsToSessionEnsure() {
		when(this.chatSessionService.hasExistingSession(SESSION_ID))
				.thenThrow(new IllegalStateException("stop-after-session-ensure"));
		SseChatEmitter out = mock(SseChatEmitter.class);

		assertThatThrownBy(() -> this.resilientChat.chat("run-current", chatRequest(), out))
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("stop-after-session-ensure");

		verify(this.chatStore).requireCurrentConversationVersion(SESSION_ID);
		verify(this.chatSessionService).hasExistingSession(SESSION_ID);
		verify(out).beginDrive();
	}

	@Test
	void recoveryDiscoverySkipsOldVersionTerminalCandidateWithoutBackfillOrCleanupWrites() {
		when(this.store.recoveryDueRecords(anyLong(), anyInt())).thenReturn(List.of(candidate()));
		when(this.store.get(RUN_ID, TENANT, USER)).thenReturn(snapshot(RunSnapshot.DONE));
		doThrow(AiConversationVersionException.unsupported(SESSION_ID))
				.when(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);

		List<Map<String, Object>> items = this.resumeService.listRunsForRecovery();

		assertThat(items).hasSize(1).first().satisfies(item -> assertThat(item).containsEntry("runId", RUN_ID));
		verify(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);
		assertNoRecoveryCleanupOrBackfillWrites();
	}

	@Test
	void recoveryDiscoverySkipsInvalidAndUnavailableVersionsWithoutWrites() {
		when(this.store.recoveryDueRecords(anyLong(), anyInt())).thenReturn(List.of(candidate()));
		when(this.store.get(RUN_ID, TENANT, USER)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
		doThrow(AiConversationVersionException.invalid(SESSION_ID), new AiStateUnavailableException("redis down"))
				.when(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);

		assertThat(this.resumeService.listRunsForRecovery()).hasSize(1);
		assertThat(this.resumeService.listRunsForRecovery()).hasSize(1);

		verify(this.store, times(2)).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);
		assertNoRecoveryCleanupOrBackfillWrites();
	}

	@Test
	void recoveryDiscoveryMissingSnapshotDoesNotRemoveCandidateOrWrite() {
		when(this.store.recoveryDueRecords(anyLong(), anyInt())).thenReturn(List.of(candidate()));
		when(this.store.get(RUN_ID, TENANT, USER)).thenReturn(null);

		List<Map<String, Object>> items = this.resumeService.listRunsForRecovery();

		assertThat(items).singleElement().satisfies(item ->
				assertThat(item).containsEntry("discoveryError", "SNAPSHOT_MISSING"));
		verify(this.store, never()).isRecoveryCandidateRemoved(anyString(), anyLong(), anyLong(), anyLong());
		verify(this.store, never()).isRecoveryCandidateDeferred(anyString(), anyLong(), anyLong(), anyLong(), anyLong());
		verify(this.store, never()).advanceSuspendedRecoveryDueBestEffort(anyString(), anyLong(), anyLong());
		verify(this.store, never()).ensureIdentityRecoveryDueBestEffort(anyString(), anyLong(), anyLong(), anyLong());
		verifyNoInteractions(this.registry);
	}

	@Test
	void recoveryDiscoveryCurrentVersionProceedsToDueReconcile() {
		when(this.store.recoveryDueRecords(anyLong(), anyInt())).thenReturn(List.of(candidate()));
		when(this.store.get(RUN_ID, TENANT, USER)).thenReturn(snapshot(RunSnapshot.RUNNING));
		when(this.store.pendings(RUN_ID)).thenReturn(List.of());
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.store.runStatus(RUN_ID)).thenReturn(RunSnapshot.RUNNING);

		List<Map<String, Object>> items = this.resumeService.listRunsForRecovery();

		assertThat(items).singleElement().satisfies(item -> assertThat(item).doesNotContainKey("discoveryError"));
		verify(this.store).requireCurrentConversationVersion(SESSION_ID, TENANT, USER);
		verify(this.store).isRecoveryCandidateDeferred(eq(RUN_ID), eq(TENANT), eq(USER), eq(500L), anyLong());
		verify(this.store).ensureIdentityRecoveryDueBestEffort(RUN_ID, TENANT, USER, 500L);
		verify(this.store, never()).isRecoveryCandidateRemoved(anyString(), anyLong(), anyLong(), anyLong());
		verifyNoInteractions(this.registry);
	}

	private static RunStore.RecoveryCandidate candidate() {
		return new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(TENANT, USER, RUN_ID), 500L,
				RunKeyScope.indexMember(TENANT, USER, RUN_ID));
	}

	private void assertNoRecoveryCleanupOrBackfillWrites() {
		verify(this.store, never()).isRecoveryCandidateRemoved(anyString(), anyLong(), anyLong(), anyLong());
		verify(this.store, never()).isRecoveryCandidateDeferred(anyString(), anyLong(), anyLong(), anyLong(), anyLong());
		verify(this.store, never()).advanceSuspendedRecoveryDueBestEffort(anyString(), anyLong(), anyLong());
		verify(this.store, never()).ensureIdentityRecoveryDueBestEffort(anyString(), anyLong(), anyLong(), anyLong());
		verifyNoInteractions(this.registry, this.chatService, this.sessionGate);
	}

	private static AiChatRequest chatRequest() {
		return new AiChatRequest(SESSION_ID, "继续", null, null, null, null, null, null, null);
	}

	private void assertNoResumeWrites() {
		verify(this.store, never()).acquireRunLease(anyString());
		verify(this.store, never()).save(any(RunSnapshot.class));
		verifyNoInteractions(this.sessionGate, this.cancellations, this.registry, this.suspendExecutor,
				this.toolCallingManager, this.chatService);
	}

	private static RunSnapshot snapshot(String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setLanguage("ZH");
		snapshot.setStatus(status);
		return snapshot;
	}

}
