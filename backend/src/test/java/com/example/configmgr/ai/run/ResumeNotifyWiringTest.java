package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResumeNotifyWiringTest {

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);
    private static final String RUN_ID = "run-notify-wiring";
    private static final String OWNER = "inst-a";

    @Test
    void leaseAcquireMarkDrivingLossReleaseAndDeleteArePreciselyNotified() {
        AiProperties properties = new AiProperties();
        FakeLeaseRedis fake = new FakeLeaseRedis();
        FakeRenewScheduler renew = new FakeRenewScheduler();
        LeaseService leases = new LeaseService(fake.redis, properties, renew, OWNER);
        RecordingNotifyListener listener = new RecordingNotifyListener();
        leases.setResumeNotifyListenerForTest(listener);
        String leaseKey = RunStore.runScopedKey(RunStore.LEASE_RUN_PREFIX, IDENTITY.tenantId(),
                IDENTITY.userId(), RUN_ID);
        String fenceKey = RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, IDENTITY.tenantId(),
                IDENTITY.userId(), RUN_ID);

        LeaseService.Lease lease = leases.acquireFenced(leaseKey, fenceKey, Duration.ofSeconds(30)).lease();
        assertThat(listener.registered).containsExactly(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":"
                + RUN_ID + ":" + OWNER + ":" + lease.epoch());

        listener.registered.clear();
        leases.markDriving(lease, () -> true, IDENTITY);
        leases.markDriving(lease, () -> true, IDENTITY);
        assertThat(listener.registered).as("markDriving 重入早退路径仍保证订阅登记幂等")
                .contains(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":" + RUN_ID + ":" + OWNER + ":"
                        + lease.epoch());
        listener.registered.clear();
        assertThat(renew.tick()).isGreaterThanOrEqualTo(1);
        assertThat(listener.registered).as("续租成功事件幂等重发 register，供 pending registration 有界重试")
                .contains(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":" + RUN_ID + ":" + OWNER + ":"
                        + lease.epoch());

        assertThat(leases.verifyHeld(leaseKey, lease.epoch(), OWNER)).isEqualTo(LeaseService.Hold.HELD);
        assertThat(leases.isReleased(lease)).isTrue();
        assertThat(listener.released).containsExactly(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":"
                + RUN_ID + ":" + OWNER + ":" + lease.epoch());

        LeaseService.Lease second = leases.acquireFenced(leaseKey, fenceKey, Duration.ofSeconds(30)).lease();
        fake.dropKey(leaseKey);
        assertThat(leases.verifyHeld(leaseKey, second.epoch(), OWNER)).isEqualTo(LeaseService.Hold.LOST);
        assertThat(listener.lost).contains(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":"
                + RUN_ID + ":" + OWNER + ":" + second.epoch());

        LeaseService.Lease fourth = leases.acquireFenced(leaseKey, fenceKey, Duration.ofSeconds(30)).lease();
        fake.dropKey(leaseKey);
        assertThat(leases.renewState(fourth, Duration.ofSeconds(30))).isEqualTo(LeaseService.RenewOutcome.LOST);
        assertThat(listener.lost).contains(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":" + RUN_ID + ":"
                + OWNER + ":" + fourth.epoch());

        LeaseService.Lease third = leases.acquireFenced(leaseKey, fenceKey, Duration.ofSeconds(30)).lease();
        fake.down = true;
        assertThat(leases.verifyHeld(leaseKey, third.epoch(), OWNER)).isEqualTo(LeaseService.Hold.UNAVAILABLE);
        assertThat(listener.unavailable).contains(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":"
                + RUN_ID + ":" + OWNER + ":" + third.epoch());
        assertThat(listener.deleted).isEmpty();
        leases.notifyRunDeleted(IDENTITY, RUN_ID);
        assertThat(listener.deleted).containsExactly(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":" + RUN_ID);
    }

    @Test
    void triggerAdapterDispatchesThroughBoundedExecutorAndCallsGateWithFalseWoke() {
        ConfirmGate gate = mock(ConfirmGate.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfirmGate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gate);
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        Executor executor = queued::add;
        ResumeNotifyTriggerAdapter adapter = new ResumeNotifyTriggerAdapter(provider, executor);

        adapter.triggerResume("run-1", false, true);

        assertThat(queued).hasSize(1);
        queued.forEach(Runnable::run);
        verify(gate).triggerResume("run-1", false, true);
    }

    @Test
    void triggerAdapterContainsRejectedDispatchWithoutThrowing() {
        ConfirmGate gate = mock(ConfirmGate.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfirmGate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gate);
        ResumeNotifyTriggerAdapter adapter = new ResumeNotifyTriggerAdapter(provider, runnable -> {
            throw new java.util.concurrent.RejectedExecutionException("saturated");
        });

        assertThatCode(() -> adapter.triggerResume("run-1", false, true)).doesNotThrowAnyException();
    }

    @Test
    void resumeServiceIsResumingTracksLocalExecutorReadOnly() {
        AiProperties properties = new AiProperties();
        FakeLeaseRedis fake = new FakeLeaseRedis();
        ResumeService service = new ResumeService(null, null, new MessageJsonCodec(), null, null, null,
                properties, null, null);
        assertThat(service.isResuming(RUN_ID)).isFalse();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY.tenantId(),
                IDENTITY.userId())) {
            ResilientChatService chat = mock(ResilientChatService.class);
            when(chat.isDriving(RUN_ID)).thenReturn(true);
            ResumeService withChat = new ResumeService(null, null, new MessageJsonCodec(), chat, null, null,
                    properties, null, null);
            assertThat(withChat.isResuming(RUN_ID)).isTrue();
        }
    }

    private static final class RecordingNotifyListener extends ResumeNotifyListener {

        private final List<String> registered = new ArrayList<>();
        private final List<String> released = new ArrayList<>();
        private final List<String> lost = new ArrayList<>();
        private final List<String> unavailable = new ArrayList<>();
        private final List<String> deleted = new ArrayList<>();

        private RecordingNotifyListener() {
            super(new NoopBus(), new NoopTruth(), (runId, woke, fromNotify) -> {
            });
        }

        @Override
        public boolean isRegistered(TenantUser identity, String runId, String owner, long epoch) {
            this.registered.add(identity.tenantId() + ":" + identity.userId() + ":" + runId + ":" + owner + ":" + epoch);
            return true;
        }

        @Override
        public void onLeaseLost(TenantUser identity, String runId, String owner, long epoch) {
            this.lost.add(identity.tenantId() + ":" + identity.userId() + ":" + runId + ":" + owner + ":" + epoch);
        }

        @Override
        public void onLeaseReleased(TenantUser identity, String runId, String owner, long epoch) {
            this.released.add(identity.tenantId() + ":" + identity.userId() + ":" + runId + ":" + owner + ":" + epoch);
        }

        @Override
        public void onLeaseUnavailable(TenantUser identity, String runId, String owner, long epoch) {
            this.unavailable.add(identity.tenantId() + ":" + identity.userId() + ":" + runId + ":" + owner + ":" + epoch);
        }

        @Override
        public void onRunDeleted(TenantUser identity, String runId) {
            this.deleted.add(identity.tenantId() + ":" + identity.userId() + ":" + runId);
        }

    }

    private static final class NoopBus implements ResumeNotifyBus {

        @Override
        public void publish(TenantUser identity, String runId) {
        }

        @Override
        public Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
            return () -> {
            };
        }

    }

    private static final class NoopTruth implements ResumeNotifyTruth {

        @Override
        public LeaseState verifyLease(TenantUser identity, String runId, String owner, long epoch) {
            return LeaseState.HELD;
        }

        @Override
        public boolean isResumeReady(TenantUser identity, String runId) {
            return true;
        }

    }

}
