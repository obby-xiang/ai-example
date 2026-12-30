package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryChainType;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryWorkContext;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 续跑通知监听者：按 {@code owner+epoch} 重入幂等注册、精确退订并驱动通知回调。
 *
 * <p>时间型 30 秒复核写入共享 recovery work（payload 携带完整 RegistrationKey）；本地订阅句柄只是
 * 可丢弃缓存，claim 时按 payload 重建。通知回调只做 offer，不再向 {@code aiResumeTrigger} 二次提交。
 * 每个实例复用现有 recoveryWorkSchedulerPool 启动一个本地 close flush，周期重试未确认退订句柄：
 * 每句柄最多自动重试 6 次，耗尽后保留 pending 交给外部事件与 shutdown。
 */
@Slf4j
@Component
@DependsOn("aiModelExecutorShutdownLifecycle")
public class ResumeNotifyListener {

    private static final Duration DEFAULT_VERIFICATION_DELAY = Duration.ofSeconds(30);

    private static final long UNAVAILABLE_REARM_DELAY_MS = 300_000L;

    private static final int MAX_LOCAL_CLOSE_ATTEMPTS = 6;

    private final ResumeNotifyBus bus;
    private final ResumeNotifyTruth truth;
    private final ResumeNotifyTrigger trigger;
    private final Object lock = new Object();

    @Autowired(required = false)
    private AiProperties properties;

    @Autowired(required = false)
    private ObjectProvider<ResumeService> resumeServiceProvider;

    private volatile ResumeService resumeServiceForTest;

    private RecoveryWorkQueue recoveryWorkQueue;

    private final Map<RegistrationKey, Registration> registrations = new LinkedHashMap<>();
    private final List<PendingClose> pendingCloses = new ArrayList<>();
    private static final int MAX_PENDING_CLOSES = 256;
    private boolean closed;

    @Autowired(required = false)
    @Qualifier("recoveryWorkSchedulerPool")
    private ScheduledExecutorService recoveryWorkSchedulerPool;

    private volatile ScheduledFuture<?> closeFlushFuture;

    private volatile Runnable pendingCloseSnapshotHookForTest;

    public ResumeNotifyListener(ResumeNotifyBus bus, ResumeNotifyTruth truth, ResumeNotifyTrigger trigger) {
        this.bus = bus;
        this.truth = truth;
        this.trigger = trigger;
    }

    @PostConstruct
    void startCloseFlush() {
        ScheduledExecutorService scheduler = this.recoveryWorkSchedulerPool;
        if (scheduler == null) {
            return;
        }
        long intervalMs = Math.max(1L, verificationDelay().toMillis());
        this.closeFlushFuture = scheduler.scheduleWithFixedDelay(this::runPeriodicCloseFlush, intervalMs, intervalMs,
                TimeUnit.MILLISECONDS);
    }

    @Autowired(required = false)
    public void setRecoveryWorkQueue(@Qualifier("recoveryWorkQueue") RecoveryWorkQueue queue) {
        if (queue == null) {
            return;
        }
        this.recoveryWorkQueue = queue;
        queue.registerHandler(RecoveryChainType.NOTIFY_VERIFY, this::handleNotifyWork);
    }

    void setRecoveryWorkQueueForTest(RecoveryWorkQueue queue) {
        this.recoveryWorkQueue = queue;
        if (queue != null) {
            queue.registerHandler(RecoveryChainType.NOTIFY_VERIFY, this::handleNotifyWork);
        }
    }

    void setResumeServiceForTest(ResumeService resumeService) {
        this.resumeServiceForTest = resumeService;
    }

    void setPendingCloseSnapshotHookForTest(Runnable hook) {
        this.pendingCloseSnapshotHookForTest = hook;
    }

    private ResumeService resolveResumeService() {
        ResumeService override = this.resumeServiceForTest;
        if (override != null) {
            return override;
        }
        ObjectProvider<ResumeService> provider = this.resumeServiceProvider;
        if (provider == null) {
            return null;
        }
        try {
            return provider.getIfAvailable();
        } catch (RuntimeException ex) {
            log.warn("resume notify ResumeService resolution failed", ex);
            return null;
        }
    }

    private String conversationVersionStatus(RegistrationKey key) {
        if (key == null) {
            return null;
        }
        ResumeService service = resolveResumeService();
        if (service == null) {
            log.warn("resume notify skipped: resume service unavailable for conversation version check runId={} owner={} epoch={}",
                    key.runId(), key.owner(), key.epoch());
            return null;
        }
        String status = service.conversationVersionStatus(key.runId(), key.tenantId(), key.userId());
        if ("SNAPSHOT_MISSING".equals(status) && log.isDebugEnabled()) {
            log.debug("resume notify skipped: snapshot missing runId={} owner={} epoch={}",
                    key.runId(), key.owner(), key.epoch());
        }
        return status;
    }

    private boolean isConversationVersionCurrent(RegistrationKey key) {
        return "CURRENT".equals(conversationVersionStatus(key));
    }

    private void reconcileTerminalFrameSafely(RegistrationKey key, String reason) {
        if (key == null) {
            return;
        }
        ResumeService service = resolveResumeService();
        if (service == null || !isConversationVersionCurrent(key)) {
            return;
        }
        try {
            service.reconcileTerminalFrame(key.runId(), key.tenantId(), key.userId(), reason);
        } catch (RuntimeException ex) {
            log.warn("resume notify terminal frame reconcile failed runId={} owner={} epoch={}",
                    key.runId(), key.owner(), key.epoch(), ex);
        }
    }

    /**
     * 注册指定 owner+epoch 的通知订阅；同一 key 重入幂等。返回 true 表示订阅与 30 秒验证链均已建立；
     * 共享队列 offer 被拒绝时保留登记与订阅句柄并返回 false，后续 lease 事件/通知/重入 register 可重试；
     * 已 established 的登记在通知 offer 被拒后也会带待触发标记，下一次 register/续租以 triggerResume=true 补发。
     */
    public boolean isRegistered(TenantUser identity, String runId, String owner, long epoch) {
        flushPendingCloses();
        RegistrationKey key = keyOf(identity, runId, owner, epoch);
        if (key == null) {
            log.warn("resume notify register skipped (invalid identity/runId/owner/epoch)");
            return false;
        }
        Registration entry;
        boolean created;
        synchronized (this.lock) {
            if (this.closed) {
                return false;
            }
            Registration existing = this.registrations.get(key);
            if (existing != null && existing.established && !existing.triggerResumePending) {
                return true;
            }
            created = existing == null;
            entry = created ? new Registration(key) : existing;
            if (created) {
                this.registrations.put(key, entry);
            }
        }
        if (entry.subscription == null) {
            ResumeNotifyBus.Subscription subscription = subscribeQuietly(identity, runId, key);
            if (subscription == null) {
                if (created) {
                    rollback(key, entry);
                }
                log.warn("resume notify subscribe failed runId={} owner={} epoch={} (continuing without notification)",
                        runId, owner, epoch);
                return false;
            }
            if (!isSubscriptionAttached(key, entry, subscription)) {
                return false;
            }
        }
        if (this.recoveryWorkQueue == null) {
            return isMarkedEstablished(key, entry);
        }
        return isRegistrationEstablished(key, entry);
    }

    private boolean isRegistrationEstablished(RegistrationKey key, Registration entry) {
        boolean triggerResumePending;
        synchronized (this.lock) {
            triggerResumePending = !this.closed && this.registrations.get(key) == entry
                    && entry.triggerResumePending;
        }
        long now = System.currentTimeMillis();
        long dueAtMs = triggerResumePending ? now : now + verificationDelay().toMillis();
        VerificationOffer offer = offerVerification(key, dueAtMs, 0, 0, triggerResumePending,
                !triggerResumePending);
        if (!offer.result().isAccepted()) {
            if (!offer.snapshotMissing()) {
                log.warn("resume notify registration pending: verification offer rejected runId={} owner={} epoch={} triggerResumePending={} status={}",
                        key.runId(), key.owner(), key.epoch(), triggerResumePending, offer.result().status());
            }
            return false;
        }
        return isMarkedEstablished(key, entry);
    }

    private ResumeNotifyBus.Subscription subscribeQuietly(TenantUser identity, String runId, RegistrationKey key) {
        try {
            return this.bus.subscribe(identity, runId, payload -> onNotification(key, payload));
        } catch (RuntimeException ex) {
            log.warn("resume notify subscribe threw runId={} owner={} epoch={}", runId, key.owner(), key.epoch(), ex);
            return null;
        }
    }

    private boolean isSubscriptionAttached(RegistrationKey key, Registration entry,
                                           ResumeNotifyBus.Subscription subscription) {
        boolean keep;
        synchronized (this.lock) {
            keep = !this.closed && this.registrations.get(key) == entry;
            if (keep) {
                entry.subscription = subscription;
            } else {
                this.registrations.remove(key, entry);
            }
        }
        if (!keep) {
            closeQuietly(subscription, key);
            return false;
        }
        return true;
    }

    private boolean isMarkedEstablished(RegistrationKey key, Registration entry) {
        boolean keep;
        synchronized (this.lock) {
            keep = !this.closed && this.registrations.get(key) == entry && entry.subscription != null;
            if (keep) {
                entry.established = true;
                entry.triggerResumePending = false;
            }
        }
        return keep;
    }

    private void rollback(RegistrationKey key, Registration entry) {
        synchronized (this.lock) {
            this.registrations.remove(key, entry);
        }
    }

    /**
     * 精确退订指定 owner+epoch；其他 owner 或新 epoch 的订阅不受影响。
     */
    public void unregister(TenantUser identity, String runId, String owner, long epoch) {
        RegistrationKey key = keyOf(identity, runId, owner, epoch);
        if (key == null) {
            return;
        }
        Registration removed;
        ResumeNotifyBus.Subscription subscription = null;
        synchronized (this.lock) {
            removed = this.registrations.remove(key);
            if (removed != null) {
                removed.established = false;
                subscription = removed.subscription;
                removed.subscription = null;
            }
        }
        if (removed != null) {
            closeQuietly(subscription, key);
        }
    }

    public void onLeaseLost(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
        cancelNotifyWork(identity, runId, owner, epoch);
    }

    public void onLeaseReleased(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
        cancelNotifyWork(identity, runId, owner, epoch);
    }

    public void onRunTerminal(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
        cancelNotifyWork(identity, runId, owner, epoch);
    }

    public void onRunDeleted(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
        cancelNotifyWork(identity, runId, owner, epoch);
    }

    public void onRunDeleted(TenantUser identity, String runId) {
        if (identity == null || StringUtils.isBlank(runId)) {
            return;
        }
        List<RegistrationKey> keys;
        synchronized (this.lock) {
            keys = this.registrations.keySet().stream()
                    .filter(key -> key.tenantId() == identity.tenantId()
                            && key.userId() == identity.userId()
                            && runId.equals(key.runId()))
                    .toList();
        }
        for (RegistrationKey key : keys) {
            unregister(new TenantUser(key.tenantId(), key.userId()), key.runId(), key.owner(), key.epoch());
            cancelNotifyWork(new TenantUser(key.tenantId(), key.userId()), key.runId(), key.owner(), key.epoch());
        }
    }

    private void cancelNotifyWork(TenantUser identity, String runId, String owner, long epoch) {
        if (identity == null || StringUtils.isBlank(owner) || epoch <= 0L || this.recoveryWorkQueue == null) {
            return;
        }
        boolean cancelled = this.recoveryWorkQueue.isChainCancelled(identity, runId,
                RecoveryChain.notifyChainKey(owner, epoch), epoch);
        if (!cancelled && log.isDebugEnabled()) {
            log.debug("resume notify work cancel had no effect runId={} owner={} epoch={}", runId, owner, epoch);
        }
    }

    /**
     * UNAVAILABLE 只表示未知，不得按已丢租退订。
     */
    public void onLeaseUnavailable(TenantUser identity, String runId, String owner, long epoch) {
        if (log.isDebugEnabled()) {
            log.debug("resume notify lease unavailable runId={} owner={} epoch={} (keeping subscription)",
                    runId, owner, epoch);
        }
    }

    private void onNotification(RegistrationKey key, String payload) {
        flushPendingCloses();
        if (StringUtils.isNotEmpty(payload) && ObjectUtils.notEqual(payload, key.runId())) {
            log.warn("resume notify ignored unexpected payload runId={}", key.runId());
            return;
        }
        Registration current;
        synchronized (this.lock) {
            current = this.registrations.get(key);
            if (current == null || current.subscription == null) {
                return;
            }
        }
        if (this.recoveryWorkQueue == null) {
            if (current.established) {
                dispatchNotificationDirect(key);
            }
            return;
        }
        VerificationOffer offer = offerVerification(key, System.currentTimeMillis(), 0, 0, true, false);
        if (!offer.result().isAccepted()) {
            if (offer.snapshotMissing()) {
                return;
            }
            boolean replayPending = false;
            synchronized (this.lock) {
                if (!this.closed && this.registrations.get(key) == current) {
                    current.triggerResumePending = true;
                    replayPending = true;
                }
            }
            log.warn("resume notify work offer rejected runId={} owner={} epoch={} status={} (triggerResumePending={})",
                    key.runId(), key.owner(), key.epoch(), offer.result().status(), replayPending);
            reconcileTerminalFrameSafely(key, "notification-lost");
            return;
        }
        isMarkedEstablished(key, current);
    }

    private void dispatchNotificationDirect(RegistrationKey key) {
        try (RunContextScope.Scope ignored = RunContextScope.open(new TenantUser(key.tenantId(), key.userId()))) {
            dispatchTrigger(key, new TenantUser(key.tenantId(), key.userId()));
        } catch (RuntimeException ex) {
            log.warn("resume notify dispatch failed runId={} owner={} epoch={}", key.runId(), key.owner(), key.epoch(), ex);
        }
    }

    private void dispatchTrigger(RegistrationKey key, TenantUser identity) {
        if (!isConversationVersionCurrent(key)) {
            return;
        }
        ResumeNotifyTruth.LeaseState leaseState = this.truth.verifyLease(identity, key.runId(), key.owner(),
                key.epoch());
        if (leaseState == ResumeNotifyTruth.LeaseState.LOST) {
            unregister(identity, key.runId(), key.owner(), key.epoch());
            return;
        }
        if (leaseState != ResumeNotifyTruth.LeaseState.HELD) {
            return;
        }
        if (!this.truth.isResumeReady(identity, key.runId())) {
            return;
        }
        this.trigger.triggerResume(key.runId(), false, true);
    }

    private VerificationOffer offerVerification(RegistrationKey key, long dueAtMs, int attempt, int failureCount,
                                                boolean triggerResume, boolean onlyIfAbsent) {
        if (this.recoveryWorkQueue == null) {
            return new VerificationOffer(RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_INVALID,
                    "no queue"), false);
        }
        String versionStatus = conversationVersionStatus(key);
        if ("SNAPSHOT_MISSING".equals(versionStatus)) {
            return new VerificationOffer(RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CHAINS,
                    "snapshot missing"), true);
        }
        if (!"CURRENT".equals(versionStatus)) {
            return new VerificationOffer(RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CHAINS,
                    "conversation version not current"), false);
        }
        RecoveryChain chain = RecoveryChain.notifyVerify(key.tenantId(), key.userId(), key.runId(), key.owner(),
                key.epoch(), dueAtMs, attempt, failureCount, triggerResume);
        TenantUser identity = new TenantUser(key.tenantId(), key.userId());
        RecoveryOfferResult result = onlyIfAbsent
                ? this.recoveryWorkQueue.offerIfAbsent(identity, key.runId(), chain)
                : this.recoveryWorkQueue.offer(identity, key.runId(), chain);
        if (!result.isAccepted()) {
            log.warn("resume notify verification offer rejected runId={} owner={} epoch={} status={} detail={}",
                    key.runId(), key.owner(), key.epoch(), result.status(), result.detail());
        }
        return new VerificationOffer(result, false);
    }

    private void handleNotifyWork(RecoveryWorkContext context) {
        flushPendingCloses();
        RecoveryChain.NotifyVerifyState state = context.chain().notifyState();
        if (state == null) {
            context.complete();
            return;
        }
        RegistrationKey key = new RegistrationKey(state.tenantId(), state.userId(), state.runId(), state.owner(),
                state.epoch());
        if (!isConversationVersionCurrent(key)) {
            return;
        }
        TenantUser identity = new TenantUser(state.tenantId(), state.userId());
        try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
            ensureRegistration(key);
            ResumeNotifyTruth.LeaseState leaseState = verifyLeaseSafely(key, identity);
            if (leaseState == ResumeNotifyTruth.LeaseState.LOST) {
                handleLost(context, key, identity);
            } else if (leaseState == ResumeNotifyTruth.LeaseState.HELD) {
                handleHeld(context, key, identity, state);
            } else {
                handleUnavailable(context, key, state);
            }
        }
    }

    private ResumeNotifyTruth.LeaseState verifyLeaseSafely(RegistrationKey key, TenantUser identity) {
        try {
            return this.truth.verifyLease(identity, key.runId(), key.owner(), key.epoch());
        } catch (RuntimeException ex) {
            log.warn("resume notify verification failed runId={} owner={} epoch={} (keeping subscription)",
                    key.runId(), key.owner(), key.epoch(), ex);
            return ResumeNotifyTruth.LeaseState.UNAVAILABLE;
        }
    }

    private void handleLost(RecoveryWorkContext context, RegistrationKey key, TenantUser identity) {
        log.info("resume notify lease lost on verification; unsubscribing exact owner+epoch runId={} owner={} epoch={}",
                key.runId(), key.owner(), key.epoch());
        unregister(identity, key.runId(), key.owner(), key.epoch());
        context.complete();
    }

    private void handleHeld(RecoveryWorkContext context, RegistrationKey key, TenantUser identity,
                            RecoveryChain.NotifyVerifyState state) {
        ensureRegistration(key);
        reconcileTerminalFrameSafely(key, "verification-without-notification");
        if (state.triggerResume() && isResumeReadySafely(key, identity)) {
            this.trigger.triggerResume(key.runId(), false, true);
        }
        long nextDue = System.currentTimeMillis() + verificationDelay().toMillis();
        RecoveryChain updated = context.chain().withNotifyState(nextDue, context.chain().attempt() + 1,
                new RecoveryChain.NotifyVerifyState(state.tenantId(), state.userId(), state.runId(), state.owner(),
                        state.epoch(), 0, false));
        context.retry(updated);
    }

    private boolean isResumeReadySafely(RegistrationKey key, TenantUser identity) {
        try {
            return this.truth.isResumeReady(identity, key.runId());
        } catch (RuntimeException ex) {
            log.warn("resume notify resume-ready read failed runId={} owner={} epoch={}", key.runId(), key.owner(),
                    key.epoch(), ex);
            return false;
        }
    }

    private void handleUnavailable(RecoveryWorkContext context, RegistrationKey key,
                                   RecoveryChain.NotifyVerifyState state) {
        int failures = state.failureCount() + 1;
        long delayMs;
        int nextFailureCount;
        if (failures <= 3) {
            delayMs = verificationDelay().toMillis() * (1L << (failures - 1));
            nextFailureCount = failures;
        } else {
            delayMs = UNAVAILABLE_REARM_DELAY_MS;
            nextFailureCount = 0;
        }
        log.warn("resume notify verification unavailable; bounded backoff runId={} owner={} epoch={} failures={} delayMs={} silentRearm={}",
                key.runId(), key.owner(), key.epoch(), failures, delayMs, failures > 3);
        RecoveryChain updated = context.chain().withNotifyState(System.currentTimeMillis() + delayMs,
                context.chain().attempt() + 1,
                new RecoveryChain.NotifyVerifyState(state.tenantId(), state.userId(), state.runId(), state.owner(),
                        state.epoch(), nextFailureCount, state.triggerResume()));
        context.retry(updated);
    }

    private void ensureRegistration(RegistrationKey key) {
        if (key == null || this.closed) {
            return;
        }
        Registration entry;
        synchronized (this.lock) {
            Registration existing = this.registrations.get(key);
            if (existing != null && existing.established) {
                return;
            }
            if (existing != null && existing.subscription != null) {
                existing.established = true;
                existing.triggerResumePending = false;
                return;
            }
            entry = existing == null ? new Registration(key) : existing;
            this.registrations.put(key, entry);
        }
        TenantUser identity = new TenantUser(key.tenantId(), key.userId());
        ResumeNotifyBus.Subscription subscription = subscribeQuietly(identity, key.runId(), key);
        if (subscription == null) {
            log.warn("resume notify takeover registration subscribe failed runId={} owner={} epoch={}",
                    key.runId(), key.owner(), key.epoch());
            return;
        }
        if (isSubscriptionAttached(key, entry, subscription)) {
            isMarkedEstablished(key, entry);
        }
    }

    private Duration verificationDelay() {
        AiProperties props = this.properties;
        Duration ttl = props == null ? null : props.getLease().getTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return DEFAULT_VERIFICATION_DELAY;
        }
        return ttl;
    }

    public int activeRegistrations() {
        synchronized (this.lock) {
            return this.registrations.size();
        }
    }

    /**
     * 停机：关闭全部精确订阅句柄，之后拒绝新登记；共享 work 留给继任实例 claim。
     */
    @PreDestroy
    public void shutdown() {
        List<ResumeNotifyBus.Subscription> subscriptions = new ArrayList<>();
        List<RegistrationKey> subscriptionKeys = new ArrayList<>();
        List<PendingClose> pending;
        ScheduledFuture<?> flushFuture;
        synchronized (this.lock) {
            if (this.closed) {
                return;
            }
            this.closed = true;
            flushFuture = this.closeFlushFuture;
            this.closeFlushFuture = null;
            for (Registration entry : this.registrations.values()) {
                entry.established = false;
                if (entry.subscription != null) {
                    subscriptions.add(entry.subscription);
                    subscriptionKeys.add(entry.key);
                    entry.subscription = null;
                }
            }
            this.registrations.clear();
            pending = new ArrayList<>(this.pendingCloses);
            this.pendingCloses.clear();
        }
        if (flushFuture != null) {
            flushFuture.cancel(false);
        }
        for (int i = 0; i < subscriptions.size(); i++) {
            if (!isCloseAttempted(subscriptions.get(i), subscriptionKeys.get(i))) {
                log.warn("resume notify unsubscribe still not confirmed after shutdown runId={} owner={} epoch={}",
                        subscriptionKeys.get(i).runId(), subscriptionKeys.get(i).owner(),
                        subscriptionKeys.get(i).epoch());
            }
        }
        for (PendingClose close : pending) {
            if (!isCloseAttempted(close.subscription, close.key)) {
                log.warn("resume notify pending unsubscribe still not confirmed after shutdown runId={} owner={} epoch={}",
                        close.key.runId(), close.key.owner(), close.key.epoch());
            }
        }
    }

    private void runPeriodicCloseFlush() {
        try {
            flushPendingClosesFromSchedule();
        } catch (RuntimeException ex) {
            log.warn("resume notify periodic unsubscribe close flush failed (next tick retries)", ex);
        }
    }

    private void closeQuietly(ResumeNotifyBus.Subscription subscription, RegistrationKey key) {
        if (subscription == null) {
            return;
        }
        if (!isCloseAttempted(subscription, key)) {
            rememberPendingClose(new PendingClose(subscription, key, 0), false);
        }
    }

    private boolean isCloseAttempted(ResumeNotifyBus.Subscription subscription, RegistrationKey key) {
        try {
            subscription.close();
        } catch (RuntimeException ex) {
            log.warn("resume notify unsubscribe failed runId={} owner={} epoch={}", key.runId(), key.owner(), key.epoch(), ex);
        }
        return subscription.isClosed();
    }

    private void rememberPendingClose(PendingClose pending, boolean warn) {
        boolean kept;
        synchronized (this.lock) {
            kept = !this.closed;
            if (kept) {
                int existingIndex = pendingCloseIndexLocked(pending);
                if (existingIndex >= 0) {
                    PendingClose existing = this.pendingCloses.get(existingIndex);
                    if (pending.attempts() > existing.attempts()) {
                        this.pendingCloses.set(existingIndex,
                                new PendingClose(existing.subscription(), existing.key(), pending.attempts()));
                    }
                } else if (this.pendingCloses.size() < MAX_PENDING_CLOSES) {
                    this.pendingCloses.add(pending);
                } else {
                    kept = false;
                }
            }
        }
        if (warn || !kept) {
            log.warn("resume notify unsubscribe not confirmed; keeping handle for retry runId={} owner={} epoch={}",
                    pending.key().runId(), pending.key().owner(), pending.key().epoch());
        }
    }

    private int pendingCloseIndexLocked(PendingClose pending) {
        for (int i = 0; i < this.pendingCloses.size(); i++) {
            PendingClose existing = this.pendingCloses.get(i);
            if (existing.subscription() == pending.subscription() && existing.key().equals(pending.key())) {
                return i;
            }
        }
        return -1;
    }

    private void removePendingClose(PendingClose pending) {
        synchronized (this.lock) {
            int index = pendingCloseIndexLocked(pending);
            if (index >= 0) {
                this.pendingCloses.remove(index);
            }
        }
    }

    private List<PendingClose> snapshotPendingCloses() {
        synchronized (this.lock) {
            return new ArrayList<>(this.pendingCloses);
        }
    }

    private void flushPendingCloses() {
        for (PendingClose pending : snapshotPendingCloses()) {
            if (isCloseAttempted(pending.subscription(), pending.key())) {
                removePendingClose(pending);
            } else {
                rememberPendingClose(pending, true);
            }
        }
    }

    private void flushPendingClosesFromSchedule() {
        List<PendingClose> snapshot = snapshotPendingCloses();
        Runnable hook = this.pendingCloseSnapshotHookForTest;
        if (hook != null) {
            hook.run();
        }
        for (PendingClose pending : snapshot) {
            if (pending.attempts() >= MAX_LOCAL_CLOSE_ATTEMPTS) {
                continue;
            }
            if (isCloseAttempted(pending.subscription(), pending.key())) {
                removePendingClose(pending);
                continue;
            }
            rememberPendingClose(new PendingClose(pending.subscription(), pending.key(), pending.attempts() + 1), true);
        }
    }

    private static RegistrationKey keyOf(TenantUser identity, String runId, String owner, long epoch) {
        if (identity == null || StringUtils.isBlank(runId) || StringUtils.isBlank(owner) || epoch <= 0L) {
            return null;
        }
        return new RegistrationKey(identity.tenantId(), identity.userId(), runId, owner, epoch);
    }

    private record RegistrationKey(long tenantId, long userId, String runId, String owner, long epoch) {
    }

    private record VerificationOffer(RecoveryOfferResult result, boolean snapshotMissing) {
    }

    private record PendingClose(ResumeNotifyBus.Subscription subscription, RegistrationKey key, int attempts) {
    }

    private static final class Registration {

        private final RegistrationKey key;
        private ResumeNotifyBus.Subscription subscription;
        private boolean established;
        private boolean triggerResumePending;

        private Registration(RegistrationKey key) {
            this.key = key;
        }

    }

}
