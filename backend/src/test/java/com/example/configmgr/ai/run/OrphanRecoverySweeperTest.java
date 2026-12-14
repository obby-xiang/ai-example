package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class OrphanRecoverySweeperTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "s-orphan";

    private static final String RUN = TestRunIds.of(SESSION, "orphan-1");

    private static final long NOW = 1_000_000L;

    private final RunStore runs = mock(RunStore.class);

    private final LeaseService leases = mock(LeaseService.class);

    private final RecoveryCoordinator recovery = mock(RecoveryCoordinator.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final RedisSessionClock clock = mock(RedisSessionClock.class);

    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

    private final AiProperties properties = new AiProperties();

    private final OrphanRecoverySweeper sweeper = new OrphanRecoverySweeper(this.runs, this.leases,
            this.recovery, this.gate, this.clock, this.properties, this.scheduler);

    @BeforeEach
    void setUp() {
        when(this.leases.verifyHeld(anyString(), anyLong())).thenReturn(LeaseService.Hold.HELD);
        when(this.clock.nowMillis()).thenReturn(NOW);
    }

    @Test
    void onReadySchedulesFixedDelayZeroAndFiveSeconds() {
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        doReturn(future).when(this.scheduler).scheduleWithFixedDelay(any(Runnable.class), eq(0L), eq(5L),
                eq(TimeUnit.SECONDS));

        this.sweeper.onReady();

        verify(this.scheduler).scheduleWithFixedDelay(any(Runnable.class), eq(0L), eq(5L),
                eq(TimeUnit.SECONDS));
    }

    @Test
    void disabledSweepDoesNotSchedule() {
        this.properties.getResume().setOrphanSweepEnabled(false);

        this.sweeper.onReady();

        verifyNoInteractions(this.scheduler);
    }

    @Test
    void shutdownCancelsScheduledTaskAndStopsNewRuns() {
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        doReturn(future).when(this.scheduler).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(),
                any(TimeUnit.class));
        this.sweeper.onReady();

        this.sweeper.shutdown();

        verify(future).cancel(false);
        OrphanRecoverySweeper.SweepReport report = this.sweeper.recoverDue("test");
        assertThat(report.lockAcquired()).isFalse();
        verify(this.leases, never()).tryAcquire(anyString(), any(Duration.class));
        verify(this.runs, never()).recoveryDueRecords(anyLong(), anyInt());
    }

    @Test
    void leaderLoserDoesNotScan() {
        when(this.leases.tryAcquire(eq(OrphanRecoverySweeper.LOCK_KEY),
                eq(OrphanRecoverySweeper.LOCK_TTL))).thenReturn(Optional.empty());

        OrphanRecoverySweeper.SweepReport report = this.sweeper.recoverDue("test");

        assertThat(report.lockAcquired()).isFalse();
        verify(this.runs, never()).recoveryDueRecords(anyLong(), anyInt());
    }

    @Test
    void batchIsBoundedToHundredAndProcessesTerminalSettled() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        List<RunStore.RecoveryCandidate> candidates = candidateBatch(100);
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(candidates);
        when(this.runs.get(any(RunKeyScope.IndexRef.class))).thenReturn(snapshot(RUN, RunSnapshot.DONE));
        when(this.runs.isRecoveryCandidateRemoved(any())).thenReturn(true);

        OrphanRecoverySweeper.SweepReport report = this.sweeper.recoverDue("test");

        assertThat(report.scanned()).isEqualTo(100);
        assertThat(report.processed()).isEqualTo(100);
        verify(this.runs).recoveryDueRecords(NOW, 100);
        verify(this.runs, org.mockito.Mockito.times(100)).isRecoveryCandidateRemoved(any());
    }

    @Test
    void leaseLossStopsBeforeNextCandidate() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate first = candidate("run-1");
        RunStore.RecoveryCandidate second = candidate("run-2");
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(first, second));
        when(this.leases.verifyHeld(anyString(), anyLong()))
                .thenReturn(LeaseService.Hold.HELD, LeaseService.Hold.LOST);
        when(this.runs.get(first.ref())).thenReturn(snapshot("run-1", RunSnapshot.DONE));
        when(this.runs.isRecoveryCandidateRemoved(first)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.runs).get(first.ref());
        verify(this.runs, never()).get(second.ref());
    }

    @Test
    void runningWithActiveLeaseDefersToLeaseReview() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate candidate = candidate(RUN);
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
        when(this.runs.get(candidate.ref())).thenReturn(snapshot(RUN, RunSnapshot.RUNNING));
        when(this.runs.runLeaseReviewAtMs(RUN, NOW)).thenReturn(NOW + 5000L);
        when(this.runs.isRecoveryCandidateDeferred(candidate, NOW + 5000L)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.recovery, never()).recoverRunning(anyString(), anyString());
        verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 5000L);
    }

    @Test
    void staleRunningCallsRecoverRunningAndDefers() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate candidate = candidate(RUN);
        RunSnapshot running = snapshot(RUN, RunSnapshot.RUNNING);
        running.setUpdatedAtMs(NOW - Duration.ofMinutes(10).toMillis());
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
        when(this.runs.get(candidate.ref())).thenReturn(running);
        when(this.runs.runLeaseReviewAtMs(RUN, NOW)).thenReturn(NOW);
        when(this.runs.lastActivityAtMs(RUN)).thenReturn(0L);
        when(this.recovery.recoverRunning(SESSION, RUN))
                .thenReturn(RecoveryExecutionResult.of("DISPATCHED", null, SESSION, RUN));
        when(this.runs.isRecoveryCandidateDeferred(candidate, NOW + 30_000L)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.recovery).recoverRunning(SESSION, RUN);
        verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 30_000L);
    }

    @Test
    void suspendedFrontendResultUsesConfirmGateContinuationEntry() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate candidate = candidate(RUN);
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
        when(this.runs.get(candidate.ref())).thenReturn(snapshot(RUN, RunSnapshot.SUSPENDED));
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        when(this.gate.convergeExpiredParkedFrontend(RUN)).thenReturn(0);
        when(this.runs.pendingsLenient(RUN)).thenReturn(List.of(pending));
        when(this.runs.isRecoveryCandidateDeferred(candidate, NOW + 30_000L)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.gate).recoverContinuation(RUN, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, null);
        verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 30_000L);
    }

    @Test
    void freshForeignContinuationDefersUntilStaleWithoutDispatching() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate candidate = candidate(RUN);
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
        when(this.runs.get(candidate.ref())).thenReturn(snapshot(RUN, RunSnapshot.SUSPENDED));
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId("dispatch-foreign");
        pending.setContinuationAtMs(NOW - 10_000L);
        when(this.gate.convergeExpiredParkedFrontend(RUN)).thenReturn(0);
        when(this.runs.pendingsLenient(RUN)).thenReturn(List.of(pending));
        when(this.runs.isRecoveryCandidateDeferred(candidate, NOW + 50_000L)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.gate).convergeExpiredParkedFrontend(RUN);
        verifyNoMoreInteractions(this.gate);
        verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 50_000L);
    }

    @Test
    void staleForeignContinuationIsClaimedAfterStaleWindow() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate candidate = candidate(RUN);
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
        when(this.runs.get(candidate.ref())).thenReturn(snapshot(RUN, RunSnapshot.SUSPENDED));
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId("dispatch-foreign");
        pending.setContinuationAtMs(NOW - RunStore.CONTINUATION_STALE_MS - 1_000L);
        when(this.gate.convergeExpiredParkedFrontend(RUN)).thenReturn(0);
        when(this.runs.pendingsLenient(RUN)).thenReturn(List.of(pending));
        when(this.runs.isRecoveryCandidateDeferred(candidate, NOW + 30_000L)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.gate).recoverContinuation(RUN, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, null);
        verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 30_000L);
    }

    @Test
    void freshContinuationDeadlineAccountsForContinuationAtMs() {
        when(this.leases.tryAcquire(anyString(), any(Duration.class))).thenReturn(lease());
        RunStore.RecoveryCandidate candidate = candidate(RUN);
        when(this.runs.recoveryDueRecords(NOW, 100)).thenReturn(List.of(candidate));
        when(this.runs.get(candidate.ref())).thenReturn(snapshot(RUN, RunSnapshot.SUSPENDED));
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setStatus(PendingToolCall.TIMEOUT);
        pending.setContinuationId("dispatch-foreign");
        pending.setContinuationAtMs(NOW - 40_000L);
        when(this.gate.convergeExpiredParkedFrontend(RUN)).thenReturn(0);
        when(this.runs.pendingsLenient(RUN)).thenReturn(List.of(pending));
        when(this.runs.isRecoveryCandidateDeferred(candidate, NOW + 20_000L)).thenReturn(true);

        this.sweeper.recoverDue("test");

        verify(this.gate).convergeExpiredParkedFrontend(RUN);
        verifyNoMoreInteractions(this.gate);
        verify(this.runs).isRecoveryCandidateDeferred(candidate, NOW + 20_000L);
    }

    private static Optional<LeaseService.Lease> lease() {
        return Optional.of(new LeaseService.Lease(OrphanRecoverySweeper.LOCK_KEY, 1L, "owner"));
    }

    private static RunStore.RecoveryCandidate candidate(String runId) {
        String raw = RunKeyScope.indexMember(TENANT, USER, runId);
        return new RunStore.RecoveryCandidate(raw, RunKeyScope.parseIndexMember(raw), NOW - 1L);
    }

    private static List<RunStore.RecoveryCandidate> candidateBatch(int count) {
        List<RunStore.RecoveryCandidate> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(candidate("batch-" + i));
        }
        return out;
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
}
