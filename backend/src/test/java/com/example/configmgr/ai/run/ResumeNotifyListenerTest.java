package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.TestRecoveryWorkQueue;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResumeNotifyListenerTest {

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);
    private static final String RUN_ID = "run-notify-1";
    private static final String OWNER = "instance-a";

    private final FakeBus bus = new FakeBus();
    private final FakeTruth truth = new FakeTruth();
    private final RecordingTrigger trigger = new RecordingTrigger();
    private final ResumeService versionService = mock(ResumeService.class);
    private final ResumeNotifyListener listener = newListener(this.bus, this.truth, this.trigger);

    @BeforeEach
    void allowCurrentConversationVersion() {
        when(this.versionService.conversationVersionStatus(anyString(), anyLong(), anyLong())).thenReturn("CURRENT");
    }

    private ResumeNotifyListener newListener(ResumeNotifyBus targetBus, ResumeNotifyTruth targetTruth,
                                             ResumeNotifyTrigger targetTrigger) {
        ResumeNotifyListener created = new ResumeNotifyListener(targetBus, targetTruth, targetTrigger);
        created.setResumeServiceForTest(this.versionService);
        return created;
    }

    @AfterEach
    void clearTestContext() {
        try (RunContextScope.Scope ignored = RunContextScope.denied()) {
            // test cleanup
        }
    }

    @Test
    void reentrantRegistrationIsIdempotent() {
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

        assertThat(this.bus.subscribeCalls).hasValue(1);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isEqualTo(1);
        assertThat(this.listener.activeRegistrations()).isEqualTo(1);

        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).containsExactly(new TriggerCall(RUN_ID, false, true));
    }

    @Test
    void oldEpochIsRejectedAndDoesNotAffectNewEpoch() {
        this.truth.leaseByEpoch.put(7L, ResumeNotifyTruth.LeaseState.LOST);
        this.truth.leaseByEpoch.put(8L, ResumeNotifyTruth.LeaseState.HELD);
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 8L)).isTrue();

        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).containsExactly(new TriggerCall(RUN_ID, false, true));
        assertThat(this.truth.checkedEpochs).containsExactly(7L, 8L);

        this.listener.unregister(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isEqualTo(1);
        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).hasSize(2);
        assertThat(this.trigger.calls.get(1)).isEqualTo(new TriggerCall(RUN_ID, false, true));
    }

    @Test
    void preciseUnregisterOnlyRemovesMatchingOwnerAndEpoch() {
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 8L)).isTrue();
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, "instance-b", 8L)).isTrue();

        this.listener.unregister(IDENTITY, RUN_ID, OWNER, 7L);

        assertThat(this.listener.activeRegistrations()).isEqualTo(2);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isEqualTo(2);
        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).hasSize(2);
    }

    @Test
    void lifecycleEventsRemoveExactRegistrationAndUnavailableKeepsIt() {
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        this.listener.onLeaseUnavailable(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(this.listener.activeRegistrations()).isEqualTo(1);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isEqualTo(1);

        this.listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(this.listener.activeRegistrations()).isZero();
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();

        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        this.listener.onLeaseReleased(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();

        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        this.listener.onRunTerminal(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();

        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        this.listener.onRunDeleted(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();

        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        this.listener.shutdown();
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isFalse();
    }

    @Test
    void subscriptionFailureDoesNotBlockOrThrowAndCanRetry() {
        this.bus.failSubscribe = true;
        assertThatCode(() -> assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isFalse())
            .doesNotThrowAnyException();
        assertThat(this.listener.activeRegistrations()).isZero();
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();

        this.bus.failSubscribe = false;
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        assertThat(this.bus.subscribeCalls).hasValue(2);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isEqualTo(1);
    }

    @Test
    void callbackVerifiesTruthUnderIdentityAndDispatchesWithWokeFalse() {
        assertThat(RequestContextUtils.currentOrNull()).isNull();
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);

        assertThat(this.truth.calls).containsExactly("lease:1:run-notify-1:instance-a:7", "ready:1:run-notify-1");
        assertThat(this.truth.scopeSeen).containsExactly(IDENTITY, IDENTITY);
        assertThat(this.trigger.calls).containsExactly(new TriggerCall(RUN_ID, false, true));
        assertThat(this.trigger.scopeSeen).containsExactly(IDENTITY);
        assertThat(RequestContextUtils.currentOrNull()).isNull();
    }

    @Test
    void lostUnavailableOrNotReadyTruthDeniesWithoutUnsubscribing() {
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

        this.truth.lease = ResumeNotifyTruth.LeaseState.UNAVAILABLE;
        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).isEmpty();
        assertThat(this.listener.activeRegistrations()).isEqualTo(1);

        this.truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        this.truth.ready = false;
        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).isEmpty();
        assertThat(this.listener.activeRegistrations()).isEqualTo(1);

        this.truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        this.truth.ready = true;
        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).containsExactly(new TriggerCall(RUN_ID, false, true));
    }

    @Test
    void callbackAcceptsOnlyRunIdOrEmptySchedulingMarker() {
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

        this.bus.deliver(IDENTITY, RUN_ID, "unexpected-payload");
        assertThat(this.trigger.calls).isEmpty();

        this.bus.deliver(IDENTITY, RUN_ID, "");
        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);
        assertThat(this.trigger.calls).hasSize(2);
    }

    @Test
    void lostTruthCallbackImmediatelyUnregistersExactOwnerAndEpoch() {
        assertThat(this.listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        this.truth.lease = ResumeNotifyTruth.LeaseState.LOST;

        this.bus.deliver(IDENTITY, RUN_ID, RUN_ID);

        assertThat(this.trigger.calls).isEmpty();
        assertThat(this.listener.activeRegistrations()).isZero();
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();
    }

    @Test
    void boundedSchedulerRechecksHeldKeepsUnavailableAndCleansTtlExpiredRegistration() {
        ManualScheduler scheduler = new ManualScheduler();
        AiProperties properties = new AiProperties();
        properties.getLease().setTtl(Duration.ofSeconds(5));
        ResumeNotifyListener scheduled = newListener(this.bus, this.truth, this.trigger);
        scheduled.setRecoveryWorkQueueForTest(queueFor(scheduler));
        ReflectionTestUtils.setField(scheduled, "properties", properties);

        assertThat(scheduled.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        assertThat(scheduler.scheduled).hasSize(1);
        assertThat(scheduler.delays).containsExactly(Duration.ofSeconds(5));

        this.truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        scheduler.runNext();
        assertThat(scheduled.activeRegistrations()).as("仍 HELD 保留登记").isEqualTo(1);
        assertThat(scheduler.scheduled).as("仍 HELD 有界复核下一拍").hasSize(1);

        this.truth.lease = ResumeNotifyTruth.LeaseState.UNAVAILABLE;
        scheduler.runNext();
        assertThat(scheduled.activeRegistrations()).as("UNAVAILABLE 不得误退").isEqualTo(1);
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isEqualTo(1);
        assertThat(scheduler.scheduled).as("UNAVAILABLE 下一拍有界复核").hasSize(1);

        this.truth.lease = ResumeNotifyTruth.LeaseState.LOST;
        scheduler.runNext();
        assertThat(scheduled.activeRegistrations()).as("TTL 到期不再 HELD 即清理").isZero();
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();
        assertThat(scheduler.scheduled).as("清理后不再排复核").isEmpty();
        scheduled.shutdown();
    }

    @Test
    void notifyChainWithoutIdentityIsRejectedBeforeListenerRegistration() throws Exception {
        String json = RecoveryChain.notifyVerify(1L, 101L, RUN_ID, OWNER, 7L,
                System.currentTimeMillis() + 30_000L, 0, 0, false).toJson();
        ObjectNode node = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(json);
        ((ObjectNode) node.get("notifyState")).remove("tenantId");
        ((ObjectNode) node.get("notifyState")).remove("userId");

        assertThatThrownBy(() -> RecoveryChain.fromJson(node.toString()))
            .as("缺身份 notifyState 必须在解码阶段失败，不进入订阅/续跑路径")
            .isInstanceOf(Exception.class);
        assertThat(this.listener.activeRegistrations()).isZero();
        assertThat(this.bus.subscribeCalls).hasValue(0);
        assertThat(this.trigger.calls).isEmpty();
    }

    @Test
    void explicitZeroAndNegativeNotifyStateIsHandledAndPreserved() {
        TenantUser identity = new TenantUser(0L, -7L);
        ManualScheduler scheduler = new ManualScheduler();
        ResumeNotifyListener scheduled = newListener(this.bus, this.truth, this.trigger);
        TestRecoveryWorkQueue queue = queueFor(scheduler);
        scheduled.setRecoveryWorkQueueForTest(queue);
        long dueAtMs = System.currentTimeMillis();
        RecoveryChain chain = RecoveryChain.notifyVerify(0L, -7L, RUN_ID, OWNER, 9L, dueAtMs, 0, 0, false);

        assertThat(queue.offer(identity, RUN_ID, chain).isAccepted()).isTrue();
        scheduler.runNext();

        assertThat(this.bus.activeSubscriptions(identity, RUN_ID)).isEqualTo(1);
        assertThat(this.truth.calls).containsExactly("lease:0:" + RUN_ID + ":" + OWNER + ":9");
        assertThat(this.truth.scopeSeen).isNotEmpty().allMatch(identity::equals);
        assertThat(this.trigger.calls).isEmpty();
        assertThat(scheduler.scheduled).as("HELD 后保留下一拍有界复核").hasSize(1);
        assertThat(RequestContextUtils.currentOrNull()).as("作用域关闭后不得残留身份").isNull();
        scheduled.shutdown();
    }

    @Test
    void naturalLeaseTtlExpiryCleansRegistrationViaEpochVerificationScheduler() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        AiProperties properties = new AiProperties();
        properties.getLease().setTtl(Duration.ofSeconds(30));
        LeaseService leases = new LeaseService(fake.redis, properties, new FakeRenewScheduler(), OWNER);
        String leaseKey = RunStore.runScopedKey(RunStore.LEASE_RUN_PREFIX, IDENTITY.tenantId(),
                IDENTITY.userId(), RUN_ID);
        String fenceKey = RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, IDENTITY.tenantId(),
                IDENTITY.userId(), RUN_ID);
        LeaseService.Lease lease = leases.acquireFenced(leaseKey, fenceKey, Duration.ofSeconds(30)).lease();
        assertThat(lease).isNotNull();
        ResumeNotifyTruth leaseTruth = new ResumeNotifyTruth() {
            @Override
            public LeaseState verifyLease(TenantUser identity, String runIdArg, String owner, long epoch) {
                LeaseService.Hold hold = leases.verifyHeld(leaseKey, epoch, owner);
                if (hold == LeaseService.Hold.HELD) {
                    return LeaseState.HELD;
                }
                return hold == LeaseService.Hold.UNAVAILABLE ? LeaseState.UNAVAILABLE : LeaseState.LOST;
            }

            @Override
            public boolean isResumeReady(TenantUser identity, String runIdArg) {
                return true;
            }
        };
        ManualScheduler scheduler = new ManualScheduler();
        ResumeNotifyListener scheduled = newListener(this.bus, leaseTruth, this.trigger);
        scheduled.setRecoveryWorkQueueForTest(queueFor(scheduler));
        ReflectionTestUtils.setField(scheduled, "properties", properties);

        assertThat(scheduled.isRegistered(IDENTITY, RUN_ID, OWNER, lease.epoch())).isTrue();
        assertThat(scheduled.activeRegistrations()).isEqualTo(1);
        assertThat(scheduler.scheduled).hasSize(1);

        fake.advanceTime(Duration.ofSeconds(31));
        scheduler.runNext();

        assertThat(scheduled.activeRegistrations()).as("自然 TTL 到期后按 epoch 校验清理").isZero();
        assertThat(this.bus.activeSubscriptions(IDENTITY, RUN_ID)).isZero();
        assertThat(scheduler.scheduled).isEmpty();
    }

    @Test
    void firstAsyncUnregisterIsPendingWithoutWarn() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);

            assertThat(listener.activeRegistrations()).isZero();
            assertThat(bus.subscriptions(IDENTITY, RUN_ID)).hasSize(1);
            assertThat(bus.subscriptions(IDENTITY, RUN_ID).getFirst().isClosed())
                    .as("首次 close 只是异步提交，尚未确认")
                    .isFalse();
            assertThat(warnMessages(logs)).as("正常首次异步退订未确认不应 WARN").isEmpty();
            assertThat(pendingCloses(listener)).as("未确认句柄应保留为 pending").hasSize(1);
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void unregisterClosesHandleOutsideListenerLock() throws Exception {
        ControlledBus bus = new ControlledBus();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        bus.setOnClose(() -> {
            entered.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
        assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        Thread closer = new Thread(() -> listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L), "notify-close-lock-test");
        closer.start();
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Integer> reader = CompletableFuture.supplyAsync(listener::activeRegistrations);
            try {
                assertThat(reader.get(500, TimeUnit.MILLISECONDS))
                        .as("close 必须在 listener 锁外执行")
                        .isZero();
            } catch (TimeoutException ex) {
                reader.cancel(true);
                assertThat(false).as("unregister 持锁期间 close 被阻塞：close 在锁内执行").isTrue();
            }
        } finally {
            release.countDown();
            closer.join(2_000L);
        }
    }

    @Test
    void handleNotifyWorkRebuildsRegistrationWhenLocalRegistrationMissing() {
        ManualScheduler scheduler = new ManualScheduler();
        TestRecoveryWorkQueue queue = queueFor(scheduler);
        ResumeNotifyListener listener = newListener(this.bus, this.truth, this.trigger);
        listener.setRecoveryWorkQueueForTest(queue);
        TenantUser identity = new TenantUser(1L, 101L);
        String runId = "run-missing";
        RecoveryChain chain = RecoveryChain.notifyVerify(1L, 101L, runId, OWNER, 7L,
                System.currentTimeMillis(), 0, 0, false);
        assertThat(queue.offer(identity, runId, chain).isAccepted()).isTrue();

        scheduler.runNext();

        assertThat(listener.activeRegistrations()).as("claim 边界按 payload 重建本地登记").isEqualTo(1);
        assertThat(this.bus.subscribeCalls).as("接管实例为 claim 重建订阅").hasValue(1);
        assertThat(this.bus.activeSubscriptions(identity, runId)).isEqualTo(1);
        assertThat(this.truth.calls).containsExactly("lease:1:" + runId + ":" + OWNER + ":7");
        assertThat(this.truth.scopeSeen).isNotEmpty().allMatch(identity::equals);
        assertThat(this.trigger.calls).isEmpty();
        assertThat(scheduler.scheduled).as("HELD 后保留下一拍有界复核").hasSize(1);
        assertThat(queue.pendingChains()).as("共享链继续保留供下一拍验证").isEqualTo(1);
        listener.shutdown();
    }

    @Test
    void localPeriodicFlushSchedulesSingleTaskAndClearsPendingAfterAsyncCompletion() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(scheduler.repeating).as("每实例仅一个本地 close flush 周期任务").hasSize(1);
            assertThat(scheduler.repeatingDelays).containsExactly(Duration.ofSeconds(5));
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            assertThat(pendingCloses(listener)).hasSize(1);
            assertThat(warnMessages(logs)).isEmpty();

            assertThat(bus.subscriptions(IDENTITY, RUN_ID).getFirst().complete()).isTrue();
            scheduler.runRepeating();

            assertThat(pendingCloses(listener)).as("异步 detach 成功后本地周期 flush 清理 pending").isEmpty();
            assertThat(warnMessages(logs)).isEmpty();
            listener.shutdown();
            assertThat(scheduler.repeatingCancelled).as("shutdown 取消本地周期任务").containsExactly(true);
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void periodicFlushWarnsSixTimesKeepsAttemptsAndExternalRetryDoesNotResetThem() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            assertThat(warnMessages(logs)).isEmpty();
            assertThat(pendingCloses(listener)).hasSize(1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst())).isZero();
            ControlledSubscription subscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();

            for (int attempt = 1; attempt <= 6; attempt++) {
                scheduler.runRepeating();
                assertThat(pendingCloses(listener)).hasSize(1);
                assertThat(pendingAttempts(pendingCloses(listener).getFirst())).isEqualTo(attempt);
                assertThat(warnMessages(logs)).hasSize(attempt);
            }
            int closeCallsAfterSix = subscription.closeCalls();
            assertThat(closeCallsAfterSix).isEqualTo(7);

            scheduler.runRepeating();
            scheduler.runRepeating();
            assertThat(subscription.closeCalls()).as("第 6 次后不再自动 close").isEqualTo(closeCallsAfterSix);
            assertThat(warnMessages(logs)).as("第 6 次后不再自动重试 WARN").hasSize(6);
            assertThat(pendingCloses(listener)).as("耗尽后 pending 不丢").hasSize(1);

            assertThat(listener.isRegistered(IDENTITY, "run-other", OWNER, 8L)).isTrue();
            assertThat(subscription.closeCalls()).as("外部事件仍可 close 耗尽句柄").isEqualTo(closeCallsAfterSix + 1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst()))
                    .as("外部事件重入队必须保留原 attempts，不得重置")
                    .isEqualTo(6);
            assertThat(warnMessages(logs)).hasSize(7);

            scheduler.runRepeating();
            assertThat(subscription.closeCalls()).as("外部重试后本地仍不自动 close").isEqualTo(closeCallsAfterSix + 1);

            listener.shutdown();
            assertThat(warnMessages(logs)).anySatisfy(message ->
                    assertThat(message).contains("pending unsubscribe still not confirmed after shutdown"));
            assertThat(pendingCloses(listener)).isEmpty();
            assertThat(scheduler.repeatingCancelled).containsExactly(true);
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void shutdownDuringExhaustedPeriodicSnapshotStillClosesPendingWithDedicatedWarn() throws Exception {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        CountDownLatch resumePeriodic = new CountDownLatch(1);
        Thread periodic = null;
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            ControlledSubscription subscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();
            for (int attempt = 1; attempt <= 6; attempt++) {
                scheduler.runRepeating();
            }
            assertThat(pendingAttempts(pendingCloses(listener).getFirst())).isEqualTo(6);
            int closeCallsAfterSix = subscription.closeCalls();
            assertThat(closeCallsAfterSix).isEqualTo(7);
            logs.list.clear();

            CountDownLatch snapshotTaken = new CountDownLatch(1);
            listener.setPendingCloseSnapshotHookForTest(() -> {
                snapshotTaken.countDown();
                awaitLatch(resumePeriodic);
            });
            periodic = new Thread(scheduler::runRepeating, "notify-periodic-shutdown-test");
            periodic.start();
            assertThat(snapshotTaken.await(2, TimeUnit.SECONDS)).isTrue();

            listener.shutdown();

            assertThat(subscription.closeCalls()).as("shutdown 对已耗尽 pending 仍执行最后一次 close")
                    .isEqualTo(closeCallsAfterSix + 1);
            assertThat(warnMessages(logs)).as("shutdown 专用 WARN 不得因周期快照丢失")
                    .anySatisfy(message -> assertThat(message)
                            .contains("pending unsubscribe still not confirmed after shutdown"));
            assertThat(pendingCloses(listener)).isEmpty();

            resumePeriodic.countDown();
            periodic.join(2_000L);
            assertThat(periodic.isAlive()).isFalse();
            assertThat(subscription.closeCalls()).as("周期恢复后不得重复 close").isEqualTo(closeCallsAfterSix + 1);
            assertThat(warnMessages(logs)).as("shutdown 后不得回落到 generic keep-for-retry WARN")
                    .noneMatch(message -> message.contains("keeping handle for retry"));
            assertThat(pendingCloses(listener)).isEmpty();
        } finally {
            resumePeriodic.countDown();
            if (periodic != null) {
                periodic.join(2_000L);
            }
            detachListenerLogs(logs);
        }
    }

    @Test
    void periodicSnapshotRemovesConfirmedPendingByKeyWithoutDuplicates() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            ControlledSubscription subscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();
            assertThat(subscription.complete()).isTrue();

            scheduler.runRepeating();
            scheduler.runRepeating();

            assertThat(pendingCloses(listener)).isEmpty();
            assertThat(warnMessages(logs)).isEmpty();
            listener.shutdown();
            assertThat(scheduler.repeatingCancelled).containsExactly(true);
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void periodicAndExternalFailuresDeduplicateByKeyAndKeepMaxAttempts() throws Exception {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        CountDownLatch resumePeriodic = new CountDownLatch(1);
        Thread periodic = null;
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            ControlledSubscription subscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();
            logs.list.clear();

            CountDownLatch snapshotTaken = new CountDownLatch(1);
            listener.setPendingCloseSnapshotHookForTest(() -> {
                snapshotTaken.countDown();
                awaitLatch(resumePeriodic);
            });
            periodic = new Thread(scheduler::runRepeating, "notify-periodic-dedupe-test");
            periodic.start();
            assertThat(snapshotTaken.await(2, TimeUnit.SECONDS)).isTrue();

            assertThat(listener.isRegistered(IDENTITY, "run-other", OWNER, 8L)).isTrue();
            assertThat(pendingCloses(listener)).as("外部 flush 不得清掉周期快照中的 pending").hasSize(1);
            int closeCallsAfterExternal = subscription.closeCalls();
            assertThat(closeCallsAfterExternal).as("外部 flush 对同一 pending 执行 close").isEqualTo(2);

            resumePeriodic.countDown();
            periodic.join(2_000L);
            assertThat(periodic.isAlive()).isFalse();
            assertThat(pendingCloses(listener)).as("周期与外部失败重入队按 key 去重").hasSize(1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst()))
                    .as("失败后 attempts 仅由周期递增").isEqualTo(1);
            assertThat(subscription.closeCalls()).isEqualTo(closeCallsAfterExternal + 1);
            assertThat(warnMessages(logs)).as("外部与周期失败各产生一次重试 WARN").hasSize(2);

            scheduler.runRepeating();
            assertThat(pendingCloses(listener)).hasSize(1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst())).isEqualTo(2);
            assertThat(warnMessages(logs)).hasSize(3);
            listener.shutdown();
        } finally {
            resumePeriodic.countDown();
            if (periodic != null) {
                periodic.join(2_000L);
            }
            detachListenerLogs(logs);
        }
    }

    @Test
    void sameKeyDistinctSubscriptionsAreBothKeptAndClosedByFlushAndShutdown() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            ControlledSubscription first = bus.subscriptions(IDENTITY, RUN_ID).getFirst();

            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            assertThat(bus.subscribeCalls()).isEqualTo(2);
            ControlledSubscription second = bus.subscriptions(IDENTITY, RUN_ID).get(1);
            assertThat(second).isNotSameAs(first);
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);

            assertThat(pendingCloses(listener)).as("同 RegistrationKey 不同 subscription 实例分别保留").hasSize(2);
            logs.list.clear();

            scheduler.runRepeating();

            assertThat(pendingCloses(listener)).hasSize(2);
            assertThat(pendingCloses(listener)).allSatisfy(pending ->
                    assertThat(pendingAttempts(pending)).isEqualTo(1));
            assertThat(first.closeCalls()).isEqualTo(3);
            assertThat(second.closeCalls()).isEqualTo(2);
            assertThat(warnMessages(logs)).hasSize(2);

            listener.shutdown();

            assertThat(pendingCloses(listener)).isEmpty();
            assertThat(first.closeCalls()).isEqualTo(4);
            assertThat(second.closeCalls()).isEqualTo(3);
            long shutdownWarns = warnMessages(logs).stream()
                    .filter(message -> message.contains("pending unsubscribe still not confirmed after shutdown"))
                    .count();
            assertThat(shutdownWarns).as("shutdown 对两个同 key 句柄分别打专用 WARN").isEqualTo(2);
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void oldSnapshotSuccessRemovesOnlyMatchingSubscriptionForSameKey() throws Exception {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        CountDownLatch resumePeriodic = new CountDownLatch(1);
        Thread periodic = null;
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            ControlledSubscription oldSubscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();

            CountDownLatch snapshotTaken = new CountDownLatch(1);
            listener.setPendingCloseSnapshotHookForTest(() -> {
                snapshotTaken.countDown();
                awaitLatch(resumePeriodic);
            });
            periodic = new Thread(scheduler::runRepeating, "notify-periodic-identity-test");
            periodic.start();
            assertThat(snapshotTaken.await(2, TimeUnit.SECONDS)).isTrue();

            assertThat(oldSubscription.complete()).isTrue();
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 0L)).as("仅触发外部 flush 的无效登记").isFalse();
            assertThat(pendingCloses(listener)).isEmpty();

            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            assertThat(bus.subscribeCalls()).isEqualTo(2);
            ControlledSubscription newSubscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();
            assertThat(newSubscription).isNotSameAs(oldSubscription);
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            assertThat(pendingCloses(listener)).hasSize(1);

            resumePeriodic.countDown();
            periodic.join(2_000L);
            assertThat(periodic.isAlive()).isFalse();

            assertThat(pendingCloses(listener)).as("旧快照成功只按句柄移除旧条目，不得删除同 key 新句柄").hasSize(1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst())).isZero();
            listener.shutdown();
        } finally {
            resumePeriodic.countDown();
            if (periodic != null) {
                periodic.join(2_000L);
            }
            detachListenerLogs(logs);
        }
    }

    @Test
    void sameSubscriptionPendingDeduplicatesAndKeepsMaxAttempts() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            ControlledSubscription subscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();

            scheduler.runRepeating();
            scheduler.runRepeating();
            assertThat(pendingCloses(listener)).hasSize(1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst())).isEqualTo(2);
            int closeCallsBeforeExternal = subscription.closeCalls();
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 0L)).isFalse();
            assertThat(pendingCloses(listener)).hasSize(1);
            assertThat(pendingAttempts(pendingCloses(listener).getFirst()))
                    .as("同一句柄外部失败不得重置 attempts").isEqualTo(2);
            assertThat(subscription.closeCalls()).isEqualTo(closeCallsBeforeExternal + 1);
            long retryWarns = warnMessages(logs).stream()
                    .filter(message -> message.contains("unsubscribe not confirmed; keeping handle for retry"))
                    .count();
            assertThat(retryWarns).isEqualTo(3);
            listener.shutdown();
        } finally {
            detachListenerLogs(logs);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void localFlushIsPerInstanceAndWorksWithZeroNotificationAndZeroSharedChain() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus1 = new ControlledBus();
            ControlledBus bus2 = new ControlledBus();
            FakeTruth truth1 = new FakeTruth();
            FakeTruth truth2 = new FakeTruth();
            RecordingTrigger trigger1 = new RecordingTrigger();
            RecordingTrigger trigger2 = new RecordingTrigger();
            ResumeNotifyListener listener1 = newListener(bus1, truth1, trigger1);
            ResumeNotifyListener listener2 = newListener(bus2, truth2, trigger2);
            ManualScheduler scheduler1 = attachScheduler(listener1, 5L);
            ManualScheduler scheduler2 = attachScheduler(listener2, 5L);
            assertThat(scheduler1.repeating).hasSize(1);
            assertThat(scheduler2.repeating).hasSize(1);
            assertThat(listener1.isRegistered(IDENTITY, "run-one", OWNER, 7L)).isTrue();
            assertThat(listener2.isRegistered(IDENTITY, "run-two", OWNER, 7L)).isTrue();
            int subscribe1 = bus1.subscribeCalls();
            int subscribe2 = bus2.subscribeCalls();

            listener1.onLeaseLost(IDENTITY, "run-one", OWNER, 7L);
            listener2.onLeaseReleased(IDENTITY, "run-two", OWNER, 7L);
            assertThat(pendingCloses(listener1)).hasSize(1);
            assertThat(pendingCloses(listener2)).hasSize(1);
            assertThat(warnMessages(logs)).isEmpty();

            assertThat(bus2.subscriptions(IDENTITY, "run-two").getFirst().complete()).isTrue();
            scheduler2.runRepeating();

            assertThat(pendingCloses(listener2)).isEmpty();
            assertThat(pendingCloses(listener1)).as("另一 listener 的周期任务不得清理本实例 pending").hasSize(1);
            assertThat(listener1.activeRegistrations()).isZero();
            assertThat(bus1.subscribeCalls()).as("本地 flush 不触发重新订阅").isEqualTo(subscribe1);
            assertThat(bus2.subscribeCalls()).isEqualTo(subscribe2);
            assertThat(truth1.calls).isEmpty();
            assertThat(truth2.calls).isEmpty();
            assertThat(trigger1.calls).isEmpty();
            assertThat(trigger2.calls).isEmpty();

            assertThat(bus1.subscriptions(IDENTITY, "run-one").getFirst().complete()).isTrue();
            scheduler1.runRepeating();
            assertThat(pendingCloses(listener1)).isEmpty();
            listener1.shutdown();
            listener2.shutdown();
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void oldSharedChainCompleteDoesNotAffectLocalFlush() {
        ControlledBus bus1 = new ControlledBus();
        FakeTruth truth1 = new FakeTruth();
        RecordingTrigger trigger1 = new RecordingTrigger();
        ResumeNotifyListener listener1 = newListener(bus1, truth1, trigger1);
        ManualScheduler scheduler = attachScheduler(listener1, 5L);
        TestRecoveryWorkQueue queue = queueFor(scheduler);
        listener1.setRecoveryWorkQueueForTest(queue);

        ControlledBus bus2 = new ControlledBus();
        bus2.setConfirmOnClose(true);
        FakeTruth truth2 = new FakeTruth();
        truth2.lease = ResumeNotifyTruth.LeaseState.LOST;
        RecordingTrigger trigger2 = new RecordingTrigger();
        ResumeNotifyListener listener2 = newListener(bus2, truth2, trigger2);
        listener2.setRecoveryWorkQueueForTest(queue);

        assertThat(listener1.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
        listener1.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
        assertThat(queue.pendingChains()).as("cancelNotifyWork 继续取消共享验证链").isZero();
        assertThat(pendingCloses(listener1)).hasSize(1);

        RecoveryChain stale = RecoveryChain.notifyVerify(1L, 101L, RUN_ID, OWNER, 7L,
                System.currentTimeMillis(), 0, 0, false);
        assertThat(queue.offer(IDENTITY, RUN_ID, stale).isAccepted()).isTrue();
        scheduler.runNext();
        scheduler.runNext();

        assertThat(queue.pendingChains()).as("另一 listener 在 LOST 下完成旧共享链").isZero();
        assertThat(bus2.subscribeCalls()).as("claim 边界由接管 listener 重建订阅").isEqualTo(1);
        assertThat(truth2.calls).containsExactly("lease:1:" + RUN_ID + ":" + OWNER + ":7");
        assertThat(listener2.activeRegistrations()).as("LOST 精确清理重建登记").isZero();
        assertThat(bus1.subscribeCalls()).as("原 listener 不被旧共享链重建").isEqualTo(1);
        assertThat(truth1.calls).isEmpty();
        assertThat(pendingCloses(listener1)).as("旧共享链 complete 不影响原实例本地 pending").hasSize(1);

        assertThat(bus1.subscriptions(IDENTITY, RUN_ID).getFirst().complete()).isTrue();
        scheduler.runRepeating();
        assertThat(pendingCloses(listener1)).as("原实例本地周期 flush 清理 pending").isEmpty();
        listener1.shutdown();
        listener2.shutdown();
    }

    @Test
    void removeFailureRemainsRetryableAndClearsOnLocalFlush() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            bus.setThrowOnClose(true);
            bus.setConfirmOnClose(true);
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();
            ControlledSubscription subscription = bus.subscriptions(IDENTITY, RUN_ID).getFirst();

            listener.onLeaseLost(IDENTITY, RUN_ID, OWNER, 7L);
            assertThat(pendingCloses(listener)).hasSize(1);
            assertThat(subscription.isClosed()).isFalse();
            assertThat(warnMessages(logs)).anySatisfy(message ->
                    assertThat(message).contains("resume notify unsubscribe failed"));

            bus.setThrowOnClose(false);
            scheduler.runRepeating();
            assertThat(subscription.isClosed()).isTrue();
            assertThat(pendingCloses(listener)).isEmpty();
            listener.shutdown();
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void pendingCapacityDiscards257thWithWarnAndShutdownKeepsWarningsAndClosedGuard() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            ManualScheduler scheduler = attachScheduler(listener, 5L);
            for (int i = 0; i < 256; i++) {
                assertThat(listener.isRegistered(IDENTITY, "run-cap-" + i, OWNER, 7L)).isTrue();
            }
            for (int i = 0; i < 256; i++) {
                listener.onLeaseLost(IDENTITY, "run-cap-" + i, OWNER, 7L);
            }
            assertThat(pendingCloses(listener)).hasSize(256);
            assertThat(warnMessages(logs)).isEmpty();

            assertThat(listener.isRegistered(IDENTITY, "run-cap-256", OWNER, 7L)).isTrue();
            assertThat(warnMessages(logs)).as("isRegistered 先 flush 已满 pending 会产生重试 WARN").hasSize(256);
            // 重新装满验证第 257 个在未 flush 的入队点被丢弃并 WARN。
            logs.list.clear();
            listener.onLeaseLost(IDENTITY, "run-cap-256", OWNER, 7L);
            assertThat(pendingCloses(listener)).as("第 257 个 pending 丢弃").hasSize(256);
            assertThat(warnMessages(logs)).as("容量满丢弃仍 WARN").hasSize(1);
            int subscribeBeforeShutdown = bus.subscribeCalls();

            listener.shutdown();
            long pendingShutdownWarns = warnMessages(logs).stream()
                    .filter(message -> message.contains("pending unsubscribe still not confirmed after shutdown"))
                    .count();
            assertThat(pendingShutdownWarns).as("shutdown 仍对每个未确认 pending 打专用 WARN").isEqualTo(256);
            assertThat(pendingCloses(listener)).isEmpty();
            assertThat(scheduler.repeatingCancelled).containsExactly(true);

            assertThat(listener.isRegistered(IDENTITY, "run-after-shutdown", OWNER, 7L)).isFalse();
            assertThat(bus.subscribeCalls()).as("closed guard 拒绝新登记").isEqualTo(subscribeBeforeShutdown);
        } finally {
            detachListenerLogs(logs);
        }
    }

    @Test
    void shutdownActiveUnconfirmedKeepsDedicatedWarn() {
        ListAppender<ILoggingEvent> logs = attachListenerLogs();
        try {
            ControlledBus bus = new ControlledBus();
            ResumeNotifyListener listener = newListener(bus, this.truth, this.trigger);
            attachScheduler(listener, 5L);
            assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, 7L)).isTrue();

            listener.shutdown();

            assertThat(listener.activeRegistrations()).isZero();
            assertThat(warnMessages(logs)).anySatisfy(message ->
                    assertThat(message).contains("resume notify unsubscribe still not confirmed after shutdown"));
        } finally {
            detachListenerLogs(logs);
        }
    }

    private static ListAppender<ILoggingEvent> attachListenerLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger(ResumeNotifyListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachListenerLogs(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(ResumeNotifyListener.class)).detachAppender(appender);
    }

    private static List<String> warnMessages(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private static AiProperties propertiesWithTtl(long ttlSeconds) {
        AiProperties properties = new AiProperties();
        properties.getLease().setTtl(Duration.ofSeconds(ttlSeconds));
        return properties;
    }

    private static ManualScheduler attachScheduler(ResumeNotifyListener target, long ttlSeconds) {
        ReflectionTestUtils.setField(target, "properties", propertiesWithTtl(ttlSeconds));
        ManualScheduler scheduler = new ManualScheduler();
        attachCloseFlush(target, scheduler);
        return scheduler;
    }

    private static void attachCloseFlush(ResumeNotifyListener target, ScheduledExecutorService scheduler) {
        Field schedulerField = null;
        for (Field candidate : target.getClass().getDeclaredFields()) {
            if (ScheduledExecutorService.class.isAssignableFrom(candidate.getType())) {
                schedulerField = candidate;
                break;
            }
        }
        assertThat(schedulerField)
                .as("ResumeNotifyListener 必须声明用于本地退订确认的 ScheduledExecutorService 注入点")
                .isNotNull();
        ReflectionTestUtils.setField(target, schedulerField.getName(), scheduler);
        Method postConstruct = null;
        for (Method method : target.getClass().getDeclaredMethods()) {
            if (method.isAnnotationPresent(PostConstruct.class) && method.getParameterCount() == 0) {
                postConstruct = method;
                break;
            }
        }
        assertThat(postConstruct)
                .as("ResumeNotifyListener 必须在 @PostConstruct 启动一个本地 close flush 周期任务")
                .isNotNull();
        ReflectionTestUtils.invokeMethod(target, postConstruct.getName());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> pendingCloses(ResumeNotifyListener target) {
        Object value = ReflectionTestUtils.getField(target, "pendingCloses");
        return value == null ? List.of() : new ArrayList<>((List<Object>) value);
    }

    private static Integer pendingAttempts(Object pending) {
        try {
            Method attempts = pending.getClass().getDeclaredMethod("attempts");
            attempts.setAccessible(true);
            return (Integer) attempts.invoke(pending);
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    private static com.example.configmgr.ai.recovery.TestRecoveryWorkQueue queueFor(ManualScheduler scheduler) {
        return new com.example.configmgr.ai.recovery.TestRecoveryWorkQueue((task, delay) -> {
            long millis = delay == null ? 1L : Math.max(1L, delay.toMillis());
            ScheduledFuture<?> future = scheduler.schedule(task, millis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        });
    }

    private static final class ManualScheduler extends AbstractExecutorService implements ScheduledExecutorService {

        private final List<Runnable> scheduled = new ArrayList<>();
        private final List<Duration> delays = new ArrayList<>();
        private final List<Runnable> repeating = new ArrayList<>();
        private final List<Duration> repeatingDelays = new ArrayList<>();
        private final List<Boolean> repeatingCancelled = new ArrayList<>();

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            this.scheduled.add(command);
            this.delays.add(Duration.ofMillis(unit.toMillis(delay)));
            final Object value = new Object();
            return new ScheduledFuture<>() {
                @Override
                public long getDelay(TimeUnit unitArg) {
                    return 0;
                }

                @Override
                public int compareTo(Delayed other) {
                    return 0;
                }

                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return false;
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }

                @Override
                public boolean isDone() {
                    return false;
                }

                @Override
                public Object get() {
                    return value;
                }

                @Override
                public Object get(long timeout, TimeUnit unitArg) {
                    return value;
                }
            };
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
                                                         TimeUnit unit) {
            this.repeating.add(command);
            this.repeatingDelays.add(Duration.ofMillis(unit.toMillis(delay)));
            this.repeatingCancelled.add(false);
            int index = this.repeating.size() - 1;
            return new ScheduledFuture<>() {
                @Override
                public long getDelay(TimeUnit unitArg) {
                    return 0;
                }

                @Override
                public int compareTo(Delayed other) {
                    return 0;
                }

                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    ManualScheduler.this.repeatingCancelled.set(index, true);
                    return true;
                }

                @Override
                public boolean isCancelled() {
                    return ManualScheduler.this.repeatingCancelled.get(index);
                }

                @Override
                public boolean isDone() {
                    return false;
                }

                @Override
                public Object get() {
                    return null;
                }

                @Override
                public Object get(long timeout, TimeUnit unitArg) {
                    return null;
                }
            };
        }

        void runNext() {
            if (!this.scheduled.isEmpty()) {
                this.scheduled.remove(0).run();
            }
        }

        void runRepeating() {
            assertThat(this.repeating).hasSize(1);
            this.repeating.get(0).run();
        }

        @Override
        public <V> ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period,
                                                      TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void shutdown() {
            this.scheduled.clear();
            this.repeating.clear();
        }

        @Override
        public List<Runnable> shutdownNow() {
            List<Runnable> copy = new ArrayList<>(this.scheduled);
            this.scheduled.clear();
            this.repeating.clear();
            return copy;
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }

    }

    private static final class ControlledBus implements ResumeNotifyBus {

        private final Map<String, List<ControlledSubscription>> channels = new LinkedHashMap<>();
        private final AtomicInteger subscribeCount = new AtomicInteger();
        private boolean confirmOnClose;
        private boolean throwOnClose;
        private Runnable onClose;

        @Override
        public void publish(TenantUser identity, String runId) {
            // test double
        }

        @Override
        public synchronized Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
            this.subscribeCount.incrementAndGet();
            String channel = ResumeNotifyBus.channel(identity, runId);
            ControlledSubscription subscription = new ControlledSubscription(this, channel, onNotify);
            this.channels.computeIfAbsent(channel, ignored -> new ArrayList<>()).add(subscription);
            return subscription;
        }

        synchronized List<ControlledSubscription> subscriptions(TenantUser identity, String runId) {
            return List.copyOf(this.channels.getOrDefault(ResumeNotifyBus.channel(identity, runId), List.of()));
        }

        synchronized void remove(ControlledSubscription subscription) {
            List<ControlledSubscription> list = this.channels.get(subscription.channel);
            if (list != null) {
                list.remove(subscription);
                if (list.isEmpty()) {
                    this.channels.remove(subscription.channel);
                }
            }
        }

        int subscribeCalls() {
            return this.subscribeCount.get();
        }

        void setConfirmOnClose(boolean confirmOnClose) {
            this.confirmOnClose = confirmOnClose;
        }

        void setThrowOnClose(boolean throwOnClose) {
            this.throwOnClose = throwOnClose;
        }

        void setOnClose(Runnable onClose) {
            this.onClose = onClose;
        }

    }

    private static final class ControlledSubscription implements ResumeNotifyBus.Subscription {

        private final ControlledBus bus;
        private final String channel;
        private final Consumer<String> onNotify;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger closeCalls = new AtomicInteger();

        private ControlledSubscription(ControlledBus bus, String channel, Consumer<String> onNotify) {
            this.bus = bus;
            this.channel = channel;
            this.onNotify = onNotify;
        }

        @Override
        public void close() {
            if (this.closed.get()) {
                return;
            }
            this.closeCalls.incrementAndGet();
            Runnable hook = this.bus.onClose;
            if (hook != null) {
                hook.run();
            }
            if (this.bus.throwOnClose) {
                throw new RuntimeException("remove listener failed");
            }
            if (this.bus.confirmOnClose) {
                complete();
            }
        }

        @Override
        public boolean isClosed() {
            return this.closed.get();
        }

        boolean complete() {
            boolean changed = this.closed.compareAndSet(false, true);
            if (changed) {
                this.bus.remove(this);
            }
            return changed;
        }

        int closeCalls() {
            return this.closeCalls.get();
        }

        Consumer<String> onNotify() {
            return this.onNotify;
        }

    }

    private static final class FakeBus implements ResumeNotifyBus {

        private final Map<String, List<Sub>> channels = new LinkedHashMap<>();
        private final AtomicInteger subscribeCalls = new AtomicInteger();
        private boolean failSubscribe;

        @Override
        public void publish(TenantUser identity, String runId) {
            // test double
        }

        @Override
        public synchronized Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
            this.subscribeCalls.incrementAndGet();
            if (this.failSubscribe) {
                return null;
            }
            String channel = ResumeNotifyBus.channel(identity, runId);
            Sub sub = new Sub(channel, onNotify);
            this.channels.computeIfAbsent(channel, ignored -> new ArrayList<>()).add(sub);
            return sub;
        }

        void deliver(TenantUser identity, String runId, String payload) {
            String channel = ResumeNotifyBus.channel(identity, runId);
            List<Sub> snapshot;
            synchronized (this) {
                snapshot = new ArrayList<>(this.channels.getOrDefault(channel, List.of()));
            }
            for (Sub sub : snapshot) {
                if (sub.active) {
                    sub.onNotify.accept(payload);
                }
            }
        }

        synchronized int activeSubscriptions(TenantUser identity, String runId) {
            String channel = ResumeNotifyBus.channel(identity, runId);
            return this.channels.getOrDefault(channel, List.of()).size();
        }

        private final class Sub implements Subscription {

            private final String channel;
            private final Consumer<String> onNotify;
            private boolean active = true;

            private Sub(String channel, Consumer<String> onNotify) {
                this.channel = channel;
                this.onNotify = onNotify;
            }

            @Override
            public void close() {
                synchronized (FakeBus.this) {
                    if (!this.active) {
                        return;
                    }
                    this.active = false;
                    List<Sub> list = FakeBus.this.channels.get(this.channel);
                    if (list != null) {
                        list.remove(this);
                        if (list.isEmpty()) {
                            FakeBus.this.channels.remove(this.channel);
                        }
                    }
                }
            }

        }

    }

    private static final class FakeTruth implements ResumeNotifyTruth {

        private final Map<Long, LeaseState> leaseByEpoch = new LinkedHashMap<>();
        private final List<String> calls = new ArrayList<>();
        private final List<TenantUser> scopeSeen = new ArrayList<>();
        private final List<Long> checkedEpochs = new ArrayList<>();
        private LeaseState lease = LeaseState.HELD;
        private boolean ready = true;

        @Override
        public LeaseState verifyLease(TenantUser identity, String runId, String owner, long epoch) {
            this.calls.add("lease:" + identity.tenantId() + ":" + runId + ":" + owner + ":" + epoch);
            this.scopeSeen.add(RequestContextUtils.currentOrNull());
            this.checkedEpochs.add(epoch);
            return this.leaseByEpoch.getOrDefault(epoch, this.lease);
        }

        @Override
        public boolean isResumeReady(TenantUser identity, String runId) {
            this.calls.add("ready:" + identity.tenantId() + ":" + runId);
            this.scopeSeen.add(RequestContextUtils.currentOrNull());
            return this.ready;
        }

    }

    private static final class RecordingTrigger implements ResumeNotifyTrigger {

        private final List<TriggerCall> calls = new CopyOnWriteArrayList<>();
        private final List<TenantUser> scopeSeen = new CopyOnWriteArrayList<>();

        @Override
        public void triggerResume(String runId, boolean woke, boolean fromResumeNotify) {
            this.calls.add(new TriggerCall(runId, woke, fromResumeNotify));
            this.scopeSeen.add(RequestContextUtils.currentOrNull());
        }

    }

    private record TriggerCall(String runId, boolean woke, boolean fromResumeNotify) {
    }

}
