package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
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
 * <p>回调仅按身份开作用域、经注入真值复核租约与快照/pending 后调用
 * {@link ResumeNotifyTrigger#triggerResume(String, boolean, boolean)}；不执行工具、不做长重建或长重试。
 * 订阅建立失败只返回 {@code false} 并清理本次登记，不抛出、不阻塞取租。
 */
@Slf4j
@Component
@DependsOn("aiModelExecutorShutdownLifecycle")
public class ResumeNotifyListener {

    private static final Duration DEFAULT_VERIFICATION_DELAY = Duration.ofSeconds(30);

    private final ResumeNotifyBus bus;
    private final ResumeNotifyTruth truth;
    private final ResumeNotifyTrigger trigger;
    private final Object lock = new Object();

    @Autowired(required = false)
    @Qualifier("aiResumeLeaseRetryScheduler")
    private ScheduledExecutorService verificationScheduler;

    @Autowired(required = false)
    private AiProperties properties;
    private final Map<RegistrationKey, Registration> registrations = new LinkedHashMap<>();
    private boolean closed;

    public ResumeNotifyListener(ResumeNotifyBus bus, ResumeNotifyTruth truth, ResumeNotifyTrigger trigger) {
        this.bus = bus;
        this.truth = truth;
        this.trigger = trigger;
    }

    /**
     * 注册指定 owner+epoch 的通知订阅；同一 key 重入幂等，返回 true 表示已建立订阅。
     */
    public boolean register(TenantUser identity, String runId, String owner, long epoch) {
        RegistrationKey key = keyOf(identity, runId, owner, epoch);
        if (key == null) {
            log.warn("resume notify register skipped (invalid identity/runId/owner/epoch)");
            return false;
        }
        Registration entry;
        synchronized (this.lock) {
            if (this.closed) {
                return false;
            }
            Registration existing = this.registrations.get(key);
            if (existing != null) {
                return existing.established;
            }
            entry = new Registration(key);
            this.registrations.put(key, entry);
        }
        ResumeNotifyBus.Subscription subscription;
        try {
            subscription = this.bus.subscribe(identity, runId, payload -> onNotification(key, payload));
        } catch (RuntimeException ex) {
            log.warn("resume notify subscribe threw runId={} owner={} epoch={}", runId, owner, epoch, ex);
            subscription = null;
        }
        if (subscription == null) {
            rollback(key, entry);
            log.warn("resume notify subscribe failed runId={} owner={} epoch={} (continuing without notification)",
                    runId, owner, epoch);
            return false;
        }
        return activate(key, entry, subscription);
    }

    private boolean activate(RegistrationKey key, Registration entry, ResumeNotifyBus.Subscription subscription) {
        boolean keep;
        synchronized (this.lock) {
            keep = !this.closed && this.registrations.get(key) == entry;
            if (keep) {
                entry.subscription = subscription;
                entry.established = true;
            } else {
                this.registrations.remove(key, entry);
            }
        }
        if (!keep) {
            closeQuietly(subscription, key);
            return false;
        }
        scheduleVerification(key, entry);
        return true;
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
        ResumeNotifyBus.Subscription subscription = null;
        ScheduledFuture<?> verifyFuture = null;
        synchronized (this.lock) {
            Registration removed = this.registrations.remove(key);
            if (removed != null) {
                removed.established = false;
                subscription = removed.subscription;
                removed.subscription = null;
                verifyFuture = removed.verifyFuture;
                removed.verifyFuture = null;
            }
        }
        cancelQuietly(verifyFuture, key);
        if (subscription != null) {
            closeQuietly(subscription, key);
        }
    }

    public void onLeaseLost(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
    }

    public void onLeaseReleased(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
    }

    public void onRunTerminal(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
    }

    public void onRunDeleted(TenantUser identity, String runId, String owner, long epoch) {
        unregister(identity, runId, owner, epoch);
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
        if (StringUtils.isNotEmpty(payload) && !payload.equals(key.runId())) {
            log.warn("resume notify ignored unexpected payload runId={}", key.runId());
            return;
        }
        synchronized (this.lock) {
            Registration current = this.registrations.get(key);
            if (current == null || !current.established) {
                return;
            }
        }
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(new TenantUser(key.tenantId(), key.userId()))) {
            dispatch(key, new TenantUser(key.tenantId(), key.userId()));
        } catch (RuntimeException ex) {
            log.warn("resume notify dispatch failed runId={} owner={} epoch={}", key.runId(), key.owner(), key.epoch(), ex);
        }
    }

    private void dispatch(RegistrationKey key, TenantUser identity) {
        ResumeNotifyTruth.LeaseState leaseState = this.truth.verifyLease(identity, key.runId(), key.owner(),
                key.epoch());
        if (leaseState == ResumeNotifyTruth.LeaseState.LOST) {
            onLeaseLost(identity, key.runId(), key.owner(), key.epoch());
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

    private void scheduleVerification(RegistrationKey key, Registration entry) {
        ScheduledExecutorService scheduler = this.verificationScheduler;
        if (scheduler == null || !isCurrent(key, entry)) {
            return;
        }
        try {
            ScheduledFuture<?> future = scheduler.schedule(() -> verifyRegistration(key, entry),
                    Math.max(1L, verificationDelay().toMillis()), TimeUnit.MILLISECONDS);
            boolean current;
            synchronized (this.lock) {
                current = !this.closed && this.registrations.get(key) == entry && entry.established;
                if (current) {
                    ScheduledFuture<?> previous = entry.verifyFuture;
                    entry.verifyFuture = future;
                    if (previous != null && previous != future) {
                        previous.cancel(false);
                    }
                }
            }
            if (!current) {
                future.cancel(false);
            }
        } catch (RuntimeException ex) {
            log.warn("resume notify verification schedule failed runId={} owner={} epoch={}", key.runId(),
                    key.owner(), key.epoch(), ex);
        }
    }

    private void verifyRegistration(RegistrationKey key, Registration entry) {
        if (!isCurrent(key, entry)) {
            return;
        }
        TenantUser identity = new TenantUser(key.tenantId(), key.userId());
        ResumeNotifyTruth.LeaseState state;
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
            state = this.truth.verifyLease(identity, key.runId(), key.owner(), key.epoch());
        } catch (RuntimeException ex) {
            log.warn("resume notify verification failed runId={} owner={} epoch={} (keeping subscription)",
                    key.runId(), key.owner(), key.epoch(), ex);
            state = ResumeNotifyTruth.LeaseState.UNAVAILABLE;
        }
        if (state == ResumeNotifyTruth.LeaseState.LOST) {
            log.info("resume notify lease lost on verification; unsubscribing runId={} owner={} epoch={}",
                    key.runId(), key.owner(), key.epoch());
            unregister(identity, key.runId(), key.owner(), key.epoch());
            return;
        }
        if (state == ResumeNotifyTruth.LeaseState.UNAVAILABLE && log.isDebugEnabled()) {
            log.debug("resume notify verification unavailable runId={} owner={} epoch={} (keeping subscription)",
                    key.runId(), key.owner(), key.epoch());
        }
        if (isCurrent(key, entry)) {
            scheduleVerification(key, entry);
        }
    }

    private boolean isCurrent(RegistrationKey key, Registration entry) {
        synchronized (this.lock) {
            return !this.closed && this.registrations.get(key) == entry && entry.established;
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

    private void cancelQuietly(ScheduledFuture<?> future, RegistrationKey key) {
        if (future == null) {
            return;
        }
        try {
            future.cancel(false);
        } catch (RuntimeException ex) {
            log.warn("resume notify verification cancel failed runId={} owner={} epoch={}", key.runId(),
                    key.owner(), key.epoch(), ex);
        }
    }

    public int activeRegistrations() {
        synchronized (this.lock) {
            return this.registrations.size();
        }
    }

    /**
     * 停机：关闭全部精确订阅句柄，之后拒绝新登记。
     */
    @PreDestroy
    public void shutdown() {
        List<ResumeNotifyBus.Subscription> subscriptions = new ArrayList<>();
        List<RegistrationKey> subscriptionKeys = new ArrayList<>();
        List<ScheduledFuture<?>> verifyFutures = new ArrayList<>();
        List<RegistrationKey> verifyKeys = new ArrayList<>();
        synchronized (this.lock) {
            if (this.closed) {
                return;
            }
            this.closed = true;
            for (Registration entry : this.registrations.values()) {
                entry.established = false;
                if (entry.subscription != null) {
                    subscriptions.add(entry.subscription);
                    subscriptionKeys.add(entry.key);
                    entry.subscription = null;
                }
                if (entry.verifyFuture != null) {
                    verifyFutures.add(entry.verifyFuture);
                    verifyKeys.add(entry.key);
                    entry.verifyFuture = null;
                }
            }
            this.registrations.clear();
        }
        for (int i = 0; i < subscriptions.size(); i++) {
            closeQuietly(subscriptions.get(i), subscriptionKeys.get(i));
        }
        for (int i = 0; i < verifyFutures.size(); i++) {
            cancelQuietly(verifyFutures.get(i), verifyKeys.get(i));
        }
    }

    private void closeQuietly(ResumeNotifyBus.Subscription subscription, RegistrationKey key) {
        try {
            subscription.close();
        } catch (RuntimeException ex) {
            log.warn("resume notify unsubscribe failed runId={} owner={} epoch={}", key.runId(), key.owner(), key.epoch(), ex);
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

    private static final class Registration {

        private final RegistrationKey key;
        private ResumeNotifyBus.Subscription subscription;
        private ScheduledFuture<?> verifyFuture;
        private boolean established;

        private Registration(RegistrationKey key) {
            this.key = key;
        }

    }

}
