package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.TestRecoveryWorkQueue;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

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
    private final ResumeNotifyListener listener = new ResumeNotifyListener(this.bus, this.truth, this.trigger);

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
        ResumeNotifyListener scheduled = new ResumeNotifyListener(this.bus, this.truth, this.trigger);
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
        ResumeNotifyListener scheduled = new ResumeNotifyListener(this.bus, this.truth, this.trigger);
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
        ResumeNotifyListener scheduled = new ResumeNotifyListener(this.bus, leaseTruth, this.trigger);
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

        void runNext() {
            if (!this.scheduled.isEmpty()) {
                this.scheduled.remove(0).run();
            }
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
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
                                                         TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void shutdown() {
            this.scheduled.clear();
        }

        @Override
        public List<Runnable> shutdownNow() {
            List<Runnable> copy = new ArrayList<>(this.scheduled);
            this.scheduled.clear();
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
