package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 到期会话 sweeper：与显式 DELETE 共用 {@link ConversationPurgeService}。
 *
 * <p>每轮最多读取 {@link SessionDueIndex#MAX_BATCH} 条 due；全局 lease loser 直接返回、不扫描。
 * due 只提供 {@code conversationId + expiresAt}，租户/用户/epoch 一律由
 * {@link ConversationFactStore#purgeTargetForSystem} 重新读取，不信任 due 身份。
 * 复用现有 {@code aiSessionPurgeRetryScheduler}，不新增线程池或第二套频率。
 */
@Slf4j
public class ConversationPurgeSweeper {

    static final String LOCK_KEY = "ai:purge:sweep:lock";

    static final Duration LOCK_TTL = Duration.ofSeconds(300);

    static final Duration PERIOD = Duration.ofSeconds(30);

    private static final int BATCH = SessionDueIndex.MAX_BATCH;

    private final SessionDueIndex due;

    private final ConversationFactStore facts;

    private final ConversationPurgeService purgeService;

    private final LeaseService leases;

    private final AiProperties properties;

    private final ScheduledExecutorService scheduler;

    private final AtomicBoolean started = new AtomicBoolean();

    private volatile ScheduledFuture<?> task;

    public ConversationPurgeSweeper(SessionDueIndex due, ConversationFactStore facts,
                                    ConversationPurgeService purgeService, LeaseService leases,
                                    AiProperties properties, ScheduledExecutorService scheduler) {
        this.due = due;
        this.facts = facts;
        this.purgeService = purgeService;
        this.leases = leases;
        this.properties = properties;
        this.scheduler = scheduler;
    }

    /**
     * 启动即扫：首次延迟 0，之后按既有 30s 周期执行；周期开关沿用 purge-retry 配置。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!this.properties.getSession().getPurgeRetry().isPeriodicEnabled()
                || !this.started.compareAndSet(false, true)) {
            return;
        }
        this.task = this.scheduler.scheduleWithFixedDelay(this::runSafely, 0L,
                PERIOD.toSeconds(), TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        ScheduledFuture<?> current = this.task;
        if (current != null) {
            current.cancel(false);
        }
    }

    private void runSafely() {
        try {
            runOnce();
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep failed", ex);
        }
    }

    /**
     * 同步执行一轮有界清理；测试直接驱动，不等调度。
     */
    public SweepReport runOnce() {
        Optional<LeaseService.Lease> lease;
        try {
            lease = this.leases.tryAcquire(LOCK_KEY, LOCK_TTL);
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep lease acquire failed", ex);
            return new SweepReport(false, 0, 0, 0, 0, 0);
        }
        if (lease.isEmpty()) {
            return new SweepReport(false, 0, 0, 0, 0, 0);
        }
        LeaseService.Lease held = lease.get();
        AtomicBoolean alive = new AtomicBoolean(true);
        boolean driving = false;
        try {
            this.leases.markDriving(held, alive::get, null, LOCK_TTL);
            driving = true;
            return sweep(held);
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep renewal start failed key={} epoch={}",
                    held.key(), held.epoch(), ex);
            return new SweepReport(true, 0, 0, 0, 0, 0);
        } finally {
            alive.set(false);
            if (driving) {
                stopDriving(held);
            }
            release(held);
        }
    }

    private SweepReport sweep(LeaseService.Lease lease) {
        List<SessionDueIndex.DueEntry> entries;
        try {
            entries = this.due.findDue(BATCH);
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep due query failed", ex);
            return new SweepReport(true, 0, 0, 0, 0, 0);
        }
        int attempted = 0;
        int completed = 0;
        int failed = 0;
        int skipped = 0;
        for (SessionDueIndex.DueEntry entry : entries) {
            if (!holdsLease(lease)) {
                break;
            }
            SweepCounts counts = sweepOne(entry);
            attempted += counts.attempted();
            completed += counts.completed();
            failed += counts.failed();
            skipped += counts.skipped();
        }
        return new SweepReport(true, entries.size(), attempted, completed, failed, skipped);
    }

    private SweepCounts sweepOne(SessionDueIndex.DueEntry entry) {
        String conversationId = entry.conversationId();
        try {
            ConversationFactStore.PurgeTarget target = this.facts.purgeTargetForSystem(
                    conversationId, Instant.ofEpochMilli(entry.expiresAtEpochMs()));
            if (target.status() == ConversationFactStore.PurgeTarget.Status.ABSENT) {
                boolean removed = this.due.removeIfScore(conversationId, entry.expiresAtEpochMs());
                if (!removed) {
                    log.info("conversation purge sweep due score-cas skipped conversationId={} observedExpiresAt={}",
                            conversationId, entry.expiresAtEpochMs());
                }
                return new SweepCounts(0, 0, 0, 1);
            }
            if (!target.isFound()) {
                log.warn("conversation purge sweep target unknown conversationId={}", conversationId);
                return new SweepCounts(0, 0, 1, 0);
            }
            ConversationPurgeService.PurgeOutcome outcome = this.purgeService.purge(conversationId,
                    new TenantUser(target.tenantId(), target.userId()), target.epoch(),
                    target.expiresAt(), false);
            return count(conversationId, target, outcome);
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep failed conversationId={}", conversationId, ex);
            return new SweepCounts(0, 0, 1, 0);
        }
    }

    private SweepCounts count(String conversationId, ConversationFactStore.PurgeTarget target,
                              ConversationPurgeService.PurgeOutcome outcome) {
        return switch (outcome.status()) {
            case COMPLETED -> new SweepCounts(1, 1, 0, 0);
            case NOT_DUE -> reschedule(conversationId, target);
            case IN_PROGRESS -> new SweepCounts(1, 0, 0, 1);
            case ABSENT -> new SweepCounts(1, 0, 0, 1);
            case RETRY, STALE_FENCE -> retry(conversationId, outcome);
        };
    }

    private SweepCounts reschedule(String conversationId, ConversationFactStore.PurgeTarget target) {
        this.due.rescheduleForward(conversationId, target.expiresAt());
        return new SweepCounts(1, 0, 0, 1);
    }

    private SweepCounts retry(String conversationId, ConversationPurgeService.PurgeOutcome outcome) {
        log.warn("conversation purge sweep retry conversationId={} status={} phase={}",
                conversationId, outcome.status(), outcome.phase());
        return new SweepCounts(1, 0, 1, 0);
    }

    private boolean holdsLease(LeaseService.Lease lease) {
        LeaseService.Hold hold;
        try {
            hold = this.leases.verifyHeld(lease.key(), lease.epoch());
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep lease verify failed key={} epoch={}",
                    lease.key(), lease.epoch(), ex);
            return false;
        }
        if (hold != LeaseService.Hold.HELD) {
            log.warn("conversation purge sweep lease lost key={} epoch={} hold={}",
                    lease.key(), lease.epoch(), hold);
            return false;
        }
        return true;
    }

    private void stopDriving(LeaseService.Lease lease) {
        try {
            this.leases.stopDriving(lease);
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep stop renewal failed key={} epoch={}",
                    lease.key(), lease.epoch(), ex);
        }
    }

    private void release(LeaseService.Lease lease) {
        try {
            this.leases.release(lease);
        } catch (RuntimeException ex) {
            log.warn("conversation purge sweep lease release failed key={}", lease.key(), ex);
        }
    }

    /**
     * 单轮结果（测试/观测）。
     */
    public record SweepReport(boolean lockAcquired, int scanned, int attempted, int completed,
                              int failed, int skipped) {
    }

    private record SweepCounts(int attempted, int completed, int failed, int skipped) {
    }
}
