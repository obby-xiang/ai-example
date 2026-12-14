package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.tenant.RunKeyScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 孤儿恢复 continuation 选择分支表征：未知 started/driven 状态告警并按 {@code DEFER_UNKNOWN_MS}(60s) 延期、
 * consumed 静默跳过、repairable 优先带 driven 派发、fresh claimable 延期到 stale 截止、非可执行状态跳过。
 */
class OrphanRecoveryContinuationSelectionTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private static final String SESSION = "s-orphan-select";

	private static final String RUN = TestRunIds.of(SESSION, "orphan-select");

	private static final long NOW = 1_000_000L;

	private static final long DEFER_UNKNOWN_MS = 60_000L;

	private final RunStore runs = mock(RunStore.class);

	private final LeaseService leases = mock(LeaseService.class);

	private final RecoveryCoordinator recovery = mock(RecoveryCoordinator.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final RedisSessionClock clock = mock(RedisSessionClock.class);

	private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

	private final AiProperties properties = new AiProperties();

	private final OrphanRecoverySweeper sweeper = new OrphanRecoverySweeper(this.runs, this.leases,
			this.recovery, this.gate, this.clock, this.properties, this.scheduler);

	private Logger logger;

	private ListAppender<ILoggingEvent> logs;

	@BeforeEach
	void setUp() {
		when(this.leases.verifyHeld(anyString(), anyLong())).thenReturn(LeaseService.Hold.HELD);
		when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
		when(this.clock.nowMillis()).thenReturn(NOW);
		this.logger = (Logger) LoggerFactory.getLogger(OrphanRecoverySweeper.class);
		this.logs = new ListAppender<>();
		this.logs.start();
		this.logger.addAppender(this.logs);
	}

	@AfterEach
	void tearDown() {
		this.logger.detachAppender(this.logs);
	}

	@Test
	void startedDrivenMismatchWarnsAndDefersSixtySecondsWithoutDispatch() {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		pending.setContinuationStartedId("dispatch-a");
		pending.setContinuationDrivenId("dispatch-b");
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate, never()).recoverContinuation(anyString(), any(), any());
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + DEFER_UNKNOWN_MS);
		assertThat(warnMessages()).anyMatch(message -> message.contains("started/driven mismatch"));
	}

	@Test
	void startedWithoutDrivenWarnsAndDefersSixtySecondsWithoutDispatch() {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		pending.setContinuationStartedId("dispatch-a");
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate, never()).recoverContinuation(anyString(), any(), any());
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + DEFER_UNKNOWN_MS);
		assertThat(warnMessages()).anyMatch(message -> message.contains("started without driven"));
	}

	@Test
	void drivenWithoutStartedWarnsAndDefersSixtySecondsWithoutDispatch() {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		pending.setContinuationDrivenId("dispatch-a");
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate, never()).recoverContinuation(anyString(), any(), any());
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + DEFER_UNKNOWN_MS);
		assertThat(warnMessages()).anyMatch(message -> message.contains("driven without started"));
	}

	@Test
	void consumedContinuationSkipsSilentlyAndDefersSixtySeconds() {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		pending.setContinuationConsumedId("dispatch-a");
		pending.setContinuationStartedId("dispatch-a");
		pending.setContinuationDrivenId("dispatch-a");
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate, never()).recoverContinuation(anyString(), any(), any());
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + DEFER_UNKNOWN_MS);
		assertThat(warnMessages()).noneMatch(message -> message.contains("orphan recovery continuation unknown"));
	}

	@Test
	void repairableContinuationDispatchesWithDrivenIdBeforeDrivenOnlySkipRule() {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		pending.setContinuationStartedId("dispatch-same");
		pending.setContinuationDrivenId("dispatch-same");
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate).recoverContinuation(RUN, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
				"dispatch-same");
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 30_000L);
		assertThat(warnMessages()).noneMatch(message -> message.contains("orphan recovery continuation unknown"));
	}

	@Test
	void freshClaimableContinuationDefersToStaleDeadlineWithoutDispatch() {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		pending.setContinuationId("dispatch-foreign");
		pending.setContinuationAtMs(NOW - 10_000L);
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate, never()).recoverContinuation(anyString(), any(), any());
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 50_000L);
	}

	@Test
	void nonActionableStatusIsSkippedAndDefersSixtySeconds() {
		PendingToolCall pending = pending(PendingToolCall.CANCELLED);
		RunStore.RecoveryCandidate candidate = seedSuspended(pending);

		this.sweeper.recoverDue("test");

		verify(this.gate, never()).recoverContinuation(anyString(), any(), any());
		verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + DEFER_UNKNOWN_MS);
		assertThat(warnMessages()).noneMatch(message -> message.contains("orphan recovery continuation unknown"));
	}

	private RunStore.RecoveryCandidate seedSuspended(PendingToolCall pending) {
		RunStore.RecoveryCandidate candidate = candidate(RUN);
		when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
		when(this.runs.get(candidate.ref())).thenReturn(snapshot(RUN, RunSnapshot.SUSPENDED));
		when(this.gate.convergeExpiredParkedFrontend(RUN)).thenReturn(0);
		when(this.runs.pendingsLenient(RUN)).thenReturn(List.of(pending));
		when(this.runs.isRecoveryCandidateDeferred(eq(candidate), anyLong())).thenReturn(true);
		return candidate;
	}

	private List<String> warnMessages() {
		return this.logs.list.stream()
				.filter(event -> Level.WARN.equals(event.getLevel()))
				.map(ILoggingEvent::getFormattedMessage)
				.toList();
	}

	private static Optional<LeaseService.Lease> lease() {
		return Optional.of(new LeaseService.Lease(OrphanRecoverySweeper.LOCK_KEY, 1L, "owner"));
	}

	private static RunStore.RecoveryCandidate candidate(String runId) {
		String raw = RunKeyScope.indexMember(TENANT, USER, runId);
		return new RunStore.RecoveryCandidate(raw, RunKeyScope.parseIndexMember(raw), NOW - 1L);
	}

	private static RunSnapshot snapshot(String runId, String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setStatus(status);
		snapshot.setUpdatedAtMs(NOW - Duration.ofMinutes(10).toMillis());
		return snapshot;
	}

	private static PendingToolCall pending(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-select");
		pending.setStatus(status);
		return pending;
	}
}
