package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 滚动恢复孤儿扫描：启动即扫（0 延迟），之后 fixed-delay 5s，单批最多 100 条。
 *
 * <p>全局 leader {@code ai:recovery:sweep:lock}（30s + LeaseService 续租）保证多实例只有一台扫描；
 * 每项处理前 verifyHeld，失租/关闭在项目边界停止。扫描不直接运行模型：SUSPENDED 走
 * {@link ConfirmGate#recoverContinuation} 同一 continuation 入口，RUNNING 走
 * {@link RecoveryCoordinator#recoverRunning}，终态只按 TERMINAL_SETTLED 清理或经
 * {@link TerminalOutboxRelay#relay} 推进；其余出口只做 score-CAS defer，不清理、不延寿。
 */
@Slf4j
@Component
public class OrphanRecoverySweeper {

    static final String LOCK_KEY = "ai:recovery:sweep:lock";

    static final Duration LOCK_TTL = Duration.ofSeconds(30);

    static final Duration PERIOD = Duration.ofSeconds(5);

    private static final long DEFER_TRANSIENT_MS = Duration.ofSeconds(30).toMillis();

    private static final long DEFER_UNKNOWN_MS = Duration.ofSeconds(60).toMillis();

    private final RunStore runs;

    private final LeaseService leases;

    private final RecoveryCoordinator recoveryCoordinator;

    private final ConfirmGate confirmGate;

    private final TerminalOutboxRelay outboxRelay;

    private final RedisSessionClock clock;

    private final AiProperties properties;

    private final ScheduledExecutorService scheduler;

    private final AtomicBoolean started = new AtomicBoolean();

    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile ScheduledFuture<?> task;

    public OrphanRecoverySweeper(RunStore runs, LeaseService leases,
                                 RecoveryCoordinator recoveryCoordinator, ConfirmGate confirmGate,
                                 TerminalOutboxRelay outboxRelay, RedisSessionClock clock,
                                 AiProperties properties, ScheduledExecutorService scheduler) {
        this.runs = runs;
        this.leases = leases;
        this.recoveryCoordinator = recoveryCoordinator;
        this.confirmGate = confirmGate;
        this.outboxRelay = outboxRelay;
        this.clock = clock;
        this.properties = properties;
        this.scheduler = scheduler;
    }

    /**
     * 启动即扫：首次延迟 0，之后 fixed-delay 5s；关闭开关时不注册周期任务。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!this.properties.getResume().isOrphanSweepEnabled()
                || !this.started.compareAndSet(false, true)) {
            return;
        }
        this.task = this.scheduler.scheduleWithFixedDelay(this::runSafely, 0L,
                PERIOD.toSeconds(), TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        this.closed.set(true);
        ScheduledFuture<?> current = this.task;
        if (current != null) {
            current.cancel(false);
        }
    }

    private void runSafely() {
        try {
            recoverDue("periodic");
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep failed", ex);
        }
    }

    /**
     * 同步执行一轮有界恢复扫描；测试可直接调用。
     */
    public SweepReport recoverDue(String reason) {
        if (this.closed.get()) {
            return new SweepReport(false, 0, 0, 0, 0);
        }
        Optional<LeaseService.Lease> lease;
        try {
            lease = this.leases.tryAcquire(LOCK_KEY, LOCK_TTL);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep leader acquire failed reason={}", reason, ex);
            return new SweepReport(false, 0, 0, 0, 0);
        }
        if (lease.isEmpty()) {
            return new SweepReport(false, 0, 0, 0, 0);
        }
        LeaseService.Lease held = lease.get();
        AtomicBoolean alive = new AtomicBoolean(true);
        boolean driving = false;
        try {
            this.leases.markDriving(held, alive::get, null, LOCK_TTL);
            driving = true;
            return sweep(held, reason);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep failed reason={} leaderKey={}", reason, held.key(), ex);
            return new SweepReport(true, 0, 0, 0, 0);
        } finally {
            alive.set(false);
            if (driving) {
                stopDriving(held);
            }
            release(held);
        }
    }

    private SweepReport sweep(LeaseService.Lease lease, String reason) {
        long now;
        try {
            now = this.clock.nowMillis();
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep clock unavailable reason={}", reason, ex);
            return new SweepReport(true, 0, 0, 0, 0);
        }
        List<RunStore.RecoveryCandidate> candidates = this.runs.recoveryDueRecords(now, RunStore.RECOVERY_DUE_BATCH_MAX);
        int processed = 0;
        int deferred = 0;
        int failed = 0;
        for (RunStore.RecoveryCandidate candidate : candidates) {
            if (this.closed.get()) {
                break;
            }
            if (!isHoldingLease(lease)) {
                break;
            }
            Outcome outcome = processCandidate(candidate, now);
            processed++;
            if (outcome == Outcome.DEFERRED) {
                deferred++;
            } else if (outcome == Outcome.FAILED) {
                failed++;
            }
        }
        if (processed > 0 || candidates.size() > 0) {
            log.info("orphan recovery sweep reason={} scanned={} processed={} deferred={} failed={}",
                    reason, candidates.size(), processed, deferred, failed);
        }
        return new SweepReport(true, candidates.size(), processed, deferred, failed);
    }

    private Outcome processCandidate(RunStore.RecoveryCandidate candidate, long now) {
        if (candidate.ref() == null) {
            log.warn("orphan recovery invalid member deferred member={}", candidate.rawMember());
            defer(candidate, now + DEFER_UNKNOWN_MS);
            return Outcome.DEFERRED;
        }
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(candidate.ref().tenantId(),
                candidate.ref().userId())) {
            return processOwned(candidate, now);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery candidate failed runId={}", candidate.ref().runId(), ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.FAILED;
        }
    }

    private Outcome processOwned(RunStore.RecoveryCandidate candidate, long now) {
        String runId = candidate.ref().runId();
        RunSnapshot snapshot;
        try {
            snapshot = this.runs.get(candidate.ref());
        } catch (RuntimeException ex) {
            log.warn("orphan recovery snapshot read failed runId={} (kept for retry)", runId, ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.DEFERRED;
        }
        if (snapshot == null) {
            log.warn("orphan recovery snapshot missing runId={} (kept, deferred)", runId);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.DEFERRED;
        }
        String status = snapshot.getStatus();
        if (RunSnapshot.isTerminal(status)) {
            return processTerminal(candidate, snapshot, now);
        }
        if (Objects.equals(RunSnapshot.SUSPENDED, status)) {
            return processSuspended(candidate, runId, now);
        }
        if (Objects.equals(RunSnapshot.RUNNING, status)) {
            return processRunning(candidate, snapshot, now);
        }
        log.warn("orphan recovery unknown status runId={} status={} (deferred)", runId, status);
        defer(candidate, now + DEFER_UNKNOWN_MS);
        return Outcome.DEFERRED;
    }

    private Outcome processTerminal(RunStore.RecoveryCandidate candidate, RunSnapshot snapshot, long now) {
        String runId = snapshot.getRunId();
        RunStore.TerminalOutboxState outbox;
        try {
            outbox = this.runs.readTerminalOutbox(runId);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery outbox read failed runId={} (kept, deferred)", runId, ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.FAILED;
        }
        RunStore.TerminalOutboxState remaining = outbox;
        if (remaining != null) {
            TerminalOutboxRelay.Result result;
            try {
                result = this.outboxRelay.relay(runId);
            } catch (RuntimeException ex) {
                log.warn("orphan recovery outbox relay failed runId={} (kept, deferred)", runId, ex);
                defer(candidate, now + DEFER_TRANSIENT_MS);
                return Outcome.FAILED;
            }
            if (result == null || !result.completed()) {
                log.info("orphan recovery outbox relay incomplete runId={} reason={}",
                        runId, result == null ? "NULL" : result.reason());
                defer(candidate, now + DEFER_TRANSIENT_MS);
                return Outcome.DEFERRED;
            }
            remaining = null;
        }
        if (!RunStore.isTerminalSettled(snapshot, remaining)) {
            log.warn("orphan recovery terminal not settled runId={} (kept, deferred)", runId);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.DEFERRED;
        }
        boolean removed = this.runs.isRecoveryCandidateRemoved(candidate);
        if (!removed) {
            log.info("orphan recovery terminal candidate already changed runId={} (kept)", runId);
        }
        return Outcome.PROCESSED;
    }

    private Outcome processSuspended(RunStore.RecoveryCandidate candidate, String runId, long now) {
        try {
            this.confirmGate.convergeExpiredParkedFrontend(runId);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery suspended expiry convergence failed runId={}", runId, ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.FAILED;
        }
        List<PendingToolCall> pendings;
        try {
            pendings = this.runs.pendingsLenient(runId);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery pending read failed runId={}", runId, ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.FAILED;
        }
        ContinuationSelection selection = selectContinuation(runId, pendings, now);
        if (selection.target() != null) {
            try {
                this.confirmGate.recoverContinuation(runId, selection.target().cause(),
                        selection.target().preferredDispatchId());
            } catch (RuntimeException ex) {
                log.warn("orphan recovery suspended continuation dispatch failed runId={}", runId, ex);
                defer(candidate, now + DEFER_TRANSIENT_MS);
                return Outcome.FAILED;
            }
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.DEFERRED;
        }
        defer(candidate, nextPendingDeadline(pendings, now, selection.freshReviewAtMs()));
        return Outcome.DEFERRED;
    }

    private ContinuationSelection selectContinuation(String runId, List<PendingToolCall> pendings, long now) {
        Long freshReviewAtMs = null;
        for (PendingToolCall pending : pendings) {
            if (pending == null || StringUtils.isBlank(pending.getStatus())) {
                continue;
            }
            if (pending.isContinuationConsumed()) {
                continue;
            }
            String started = pending.getContinuationStartedId();
            String driven = pending.getContinuationDrivenId();
            if (StringUtils.isNotBlank(started) && StringUtils.isNotBlank(driven)
                    && !Objects.equals(started, driven)) {
                log.warn("orphan recovery continuation unknown started/driven mismatch runId={} toolCallId={}",
                        runId, pending.getToolCallId());
                continue;
            }
            if (StringUtils.isNotBlank(started) && StringUtils.isBlank(driven)) {
                log.warn("orphan recovery continuation unknown started without driven runId={} toolCallId={}",
                        runId, pending.getToolCallId());
                continue;
            }
            boolean repairable = StringUtils.isNotBlank(started) && Objects.equals(started, driven);
            if (repairable) {
                return new ContinuationSelection(new ContinuationTarget(causeFor(pending), driven), null);
            }
            if (pending.hasContinuationDriven()) {
                log.warn("orphan recovery continuation unknown driven without started runId={} toolCallId={}",
                        runId, pending.getToolCallId());
                continue;
            }
            if (!isActionableStatus(pending.getStatus())) {
                continue;
            }
            if (!pending.isContinuationClaimable(now, RunStore.CONTINUATION_STALE_MS)) {
                long staleAt = pending.getContinuationAtMs() + RunStore.CONTINUATION_STALE_MS;
                if (freshReviewAtMs == null || staleAt < freshReviewAtMs) {
                    freshReviewAtMs = staleAt;
                }
                continue;
            }
            return new ContinuationSelection(new ContinuationTarget(causeFor(pending), null), null);
        }
        return new ContinuationSelection(null, freshReviewAtMs);
    }

    private static RecoveryCoordinator.ContinuationCause causeFor(PendingToolCall pending) {
        return Objects.equals(PendingToolCall.TIMEOUT, pending.getStatus())
                ? RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT
                : RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT;
    }

    private static boolean isActionableStatus(String status) {
        return Objects.equals(PendingToolCall.FRONTEND_RESULT, status)
                || Objects.equals(PendingToolCall.FRONTEND_CANCELLED, status)
                || Objects.equals(PendingToolCall.TIMEOUT, status);
    }

    private static long nextPendingDeadline(List<PendingToolCall> pendings, long now, Long freshReviewAtMs) {
        long next = freshReviewAtMs != null && freshReviewAtMs > now
                ? freshReviewAtMs : now + DEFER_UNKNOWN_MS;
        for (PendingToolCall pending : pendings) {
            if (pending == null || !Objects.equals(PendingToolCall.PENDING, pending.getStatus())) {
                continue;
            }
            Long expiresAt = pending.getExpiresAt();
            if (expiresAt != null && expiresAt > now && expiresAt < next) {
                next = expiresAt;
            }
        }
        return next;
    }

    private Outcome processRunning(RunStore.RecoveryCandidate candidate, RunSnapshot snapshot, long now) {
        String runId = snapshot.getRunId();
        long leaseReview;
        try {
            leaseReview = this.runs.runLeaseReviewAtMs(runId, now);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery lease review read failed runId={}", runId, ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.FAILED;
        }
        if (leaseReview > now) {
            defer(candidate, leaseReview);
            return Outcome.DEFERRED;
        }
        long activity = Math.max(this.runs.lastActivityAtMs(runId), snapshot.getUpdatedAtMs());
        long staleAt = activity + this.properties.getResume().getZombieAge().toMillis();
        if (now < staleAt) {
            defer(candidate, staleAt);
            return Outcome.DEFERRED;
        }
        RecoveryExecutionResult result;
        try {
            result = this.recoveryCoordinator.recoverRunning(snapshot.getSessionId(), runId);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery running takeover failed runId={}", runId, ex);
            defer(candidate, now + DEFER_TRANSIENT_MS);
            return Outcome.FAILED;
        }
        log.info("orphan recovery running takeover runId={} outcome={}",
                runId, result == null ? "NULL" : result.outcome());
        defer(candidate, now + DEFER_TRANSIENT_MS);
        return Outcome.DEFERRED;
    }

    private void defer(RunStore.RecoveryCandidate candidate, long nextDueAtMs) {
        long next = Math.max(nextDueAtMs, candidate.dueAtMs() + 1L);
        if (!this.runs.isRecoveryCandidateDeferred(candidate, next)) {
            log.info("orphan recovery defer skipped (member changed) member={} expected={}",
                    candidate.rawMember(), candidate.dueAtMs());
        }
    }

    private boolean isHoldingLease(LeaseService.Lease lease) {
        LeaseService.Hold hold;
        try {
            hold = this.leases.verifyHeld(lease.key(), lease.epoch());
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep lease verify failed key={} epoch={}", lease.key(), lease.epoch(), ex);
            return false;
        }
        if (hold != LeaseService.Hold.HELD) {
            log.warn("orphan recovery sweep lease lost key={} epoch={} hold={}",
                    lease.key(), lease.epoch(), hold);
            return false;
        }
        return true;
    }

    private void stopDriving(LeaseService.Lease lease) {
        try {
            this.leases.stopDriving(lease);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep stop renewal failed key={} epoch={}",
                    lease.key(), lease.epoch(), ex);
        }
    }

    private void release(LeaseService.Lease lease) {
        try {
            this.leases.release(lease);
        } catch (RuntimeException ex) {
            log.warn("orphan recovery sweep lease release failed key={} epoch={}",
                    lease.key(), lease.epoch(), ex);
        }
    }

    private enum Outcome {
        PROCESSED, DEFERRED, FAILED
    }

    private record ContinuationTarget(RecoveryCoordinator.ContinuationCause cause, String preferredDispatchId) {
    }

    private record ContinuationSelection(ContinuationTarget target, Long freshReviewAtMs) {
    }

    /**
     * 单轮有界扫描结果（测试/观测）。
     */
    public record SweepReport(boolean lockAcquired, int scanned, int processed, int deferred, int failed) {
    }
}
