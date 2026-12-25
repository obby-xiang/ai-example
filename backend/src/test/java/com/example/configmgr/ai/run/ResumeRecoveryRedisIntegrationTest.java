package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResumeRecoveryRedisIntegrationTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");
    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6391"));
    private static final long TENANT = 1L;
    private static final AtomicLong USER_SEQ = new AtomicLong(930_000L);

    private final AiProperties properties = new AiProperties();
    private final MessageJsonCodec codec = new MessageJsonCodec();

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redis;
    private ExecutorService notifyExecutor;
    private RedisResumeNotifyBus bus;

    @BeforeEach
    void setUp() {
        this.connectionFactory = new LettuceConnectionFactory(HOST, PORT);
        this.connectionFactory.afterPropertiesSet();
        boolean reachable;
        try (RedisConnection connection = this.connectionFactory.getConnection()) {
            reachable = "PONG".equals(connection.ping());
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.connectionFactory);
        this.redis.afterPropertiesSet();
        this.notifyExecutor = Executors.newFixedThreadPool(2);
        this.bus = new RedisResumeNotifyBus(this.redis, this.notifyExecutor,
                new RecoveryShutdownClock(Duration.ofSeconds(5)));
    }

    @AfterEach
    void tearDown() {
        if (this.bus != null) {
            this.bus.stop();
        }
        if (this.notifyExecutor != null) {
            this.notifyExecutor.shutdownNow();
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.destroy();
        }
    }

    @Test
    void nonHolderDecisionPersistsThenHolderNotificationDispatchesResumeOnce() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-holder-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leasesHolder = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-holder");
        RunStore storeHolder = new RunStore(this.redis, this.properties, leasesHolder);
        LeaseService leasesOther = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-other");
        RunStore storeOther = new RunStore(this.redis, this.properties, leasesOther);
        List<Runnable> dispatchedHolder = Collections.synchronizedList(new ArrayList<>());
        List<Runnable> dispatchedOther = new ArrayList<>();
        ManualScheduler retryOther = new ManualScheduler();
        ResumeService holderResume = mock(ResumeService.class);
        AtomicReference<LeaseService.Lease> observedLease = new AtomicReference<>();
        doAnswer(invocation -> {
            observedLease.set(invocation.getArgument(2, LeaseService.Lease.class));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", runId));
        }).when(holderResume).resume(eq(runId), eq(false), any(LeaseService.Lease.class));
        ResumeService otherResume = mock(ResumeService.class);
        ResumeNotifyListener listener = null;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            GateBundle holder = newGate(storeHolder, leasesHolder, holderResume, dispatchedHolder, new ManualScheduler());
            @SuppressWarnings("unchecked")
            ObjectProvider<ConfirmGate> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(holder.gate());
            listener = new ResumeNotifyListener(this.bus, new RedisResumeNotifyTruth(storeHolder),
                    new ResumeNotifyTriggerAdapter(provider, Runnable::run));
            ReflectionTestUtils.setField(leasesHolder, "resumeNotifyListener", listener);
            String leaseKey = storeHolder.runLeaseKey(runId);
            String fenceKey = storeHolder.fenceKey(runId);
            LeaseService.Lease held = leasesHolder.acquireFenced(leaseKey, fenceKey,
                    Duration.ofSeconds(30)).lease();
            assertThat(held).isNotNull();
            assertThat(listener.activeRegistrations()).isEqualTo(1);
            Thread.sleep(500L);

            GateBundle other = newGate(storeOther, leasesOther, otherResume, dispatchedOther, retryOther);
            ReflectionTestUtils.setField(other.gate(), "resumeNotifyBus", this.bus);
            ConfirmGate.Submission submission = other.gate().submitDecision(runId, callId, true, "同意");

            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            assertThat(submission.resumeTrigger().outcome()).isEqualTo("LEASE_HELD_ELSEWHERE");
            await(() -> !dispatchedHolder.isEmpty(), 5_000L);
            assertThat(dispatchedHolder).hasSize(1);
            dispatchedHolder.remove(0).run();
            ArgumentCaptor<LeaseService.Lease> captured = ArgumentCaptor.forClass(LeaseService.Lease.class);
            verify(holderResume, times(1)).resume(eq(runId), eq(false), captured.capture());
            assertThat(observedLease.get()).isNotNull();
            assertThat(captured.getValue().epoch()).isEqualTo(held.epoch());
            assertThat(storeOther.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
            assertThat(this.redis.opsForZSet().score(RunStore.RECOVERY_DUE_INDEX,
                    RunKeyScope.indexMember(identity, runId))).isNotNull();
            assertThat(this.redis.opsForZSet().score(identityDueKey(identity), runId)).isNotNull();
        } finally {
            if (listener != null) {
                listener.shutdown();
            }
            cleanup(identity, runId);
        }
    }

    @Test
    void notificationLossFallsBackToShortRetryAfterHolderDiesAndDispatchesOnce() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-loss-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leasesHolder = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-holder");
        RunStore storeHolder = new RunStore(this.redis, this.properties, leasesHolder);
        LeaseService leasesOther = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-other");
        RunStore storeOther = new RunStore(this.redis, this.properties, leasesOther);
        List<Runnable> dispatchedOther = new ArrayList<>();
        ManualScheduler retryOther = new ManualScheduler();
        ResumeService otherResume = mock(ResumeService.class);
        when(otherResume.resume(eq(runId), eq(false), any(LeaseService.Lease.class)))
                .thenReturn(new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", runId)));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            String leaseKey = storeHolder.runLeaseKey(runId);
            String fenceKey = storeHolder.fenceKey(runId);
            LeaseService.Lease held = leasesHolder.acquireFenced(leaseKey, fenceKey,
                    Duration.ofSeconds(30)).lease();
            assertThat(held).isNotNull();
            GateBundle other = newGate(storeOther, leasesOther, otherResume, dispatchedOther, retryOther);
            ReflectionTestUtils.setField(other.gate(), "resumeNotifyBus", this.bus);

            ConfirmGate.Submission submission = other.gate().submitDecision(runId, callId, true, "同意");

            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            assertThat(submission.resumeTrigger().outcome()).isEqualTo("LEASE_HELD_ELSEWHERE");
            assertThat(retryOther.scheduledDelays).containsExactly(Duration.ofSeconds(1));
            assertThat(dispatchedOther).isEmpty();
            this.redis.delete(leaseKey);
            retryOther.runNext();
            assertThat(dispatchedOther).hasSize(1);
            dispatchedOther.remove(0).run();
            ArgumentCaptor<LeaseService.Lease> captured = ArgumentCaptor.forClass(LeaseService.Lease.class);
            verify(otherResume, times(1)).resume(eq(runId), eq(false), captured.capture());
            assertThat(captured.getValue().epoch()).isGreaterThan(held.epoch());
            assertThat(retryOther.pendingTaskCount()).isZero();
            assertThat(storeOther.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        } finally {
            cleanup(identity, runId);
        }
    }

    @Test
    void shortRetryChainCoversTtlThenStopsAndLaterExternalTriggerTakesOverOnce() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-chain-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leasesHolder = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-holder");
        LeaseService leasesOther = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-other");
        RunStore storeOther = new RunStore(this.redis, this.properties, leasesOther);
        List<Runnable> dispatchedOther = new ArrayList<>();
        ManualScheduler retryOther = new ManualScheduler();
        ResumeService otherResume = mock(ResumeService.class);
        when(otherResume.resume(eq(runId), eq(false), any(LeaseService.Lease.class)))
                .thenReturn(new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", runId)));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            String leaseKey = storeOther.runLeaseKey(runId);
            String fenceKey = storeOther.fenceKey(runId);
            LeaseService.Lease held = leasesHolder.acquireFenced(leaseKey, fenceKey,
                    Duration.ofSeconds(30)).lease();
            assertThat(held).isNotNull();
            String holderValue = this.redis.opsForValue().get(leaseKey);
            GateBundle other = newGate(storeOther, leasesOther, otherResume, dispatchedOther, retryOther);
            ReflectionTestUtils.setField(other.gate(), "resumeNotifyBus", this.bus);

            other.gate().submitDecision(runId, callId, true, "同意");

            long[] expectedSeconds = {1L, 2L, 4L, 8L, 16L, 32L};
            for (int i = 0; i < expectedSeconds.length; i++) {
                assertThat(retryOther.scheduledDelays).hasSize(i + 1);
                assertThat(retryOther.scheduledDelays.get(i)).isEqualTo(Duration.ofSeconds(expectedSeconds[i]));
                retryOther.runNext();
                assertThat(this.redis.opsForValue().get(leaseKey))
                        .as("探测不得删除或改写持租者租约 beat=%d", i + 1).isEqualTo(holderValue);
                assertThat(dispatchedOther).isEmpty();
            }
            assertThat(retryOther.pendingTaskCount()).as("耗尽后不再自行 rearm").isZero();
            verify(otherResume, never()).resume(anyString(), anyBoolean(), any());

            this.redis.delete(leaseKey);
            ConfirmGate.ResumeTrigger takeover = other.gate().triggerResume(runId, false, true);
            assertThat(takeover.triggered()).isTrue();
            assertThat(dispatchedOther).hasSize(1);
            dispatchedOther.remove(0).run();
            ArgumentCaptor<LeaseService.Lease> captured = ArgumentCaptor.forClass(LeaseService.Lease.class);
            verify(otherResume, times(1)).resume(eq(runId), eq(false), captured.capture());
            assertThat(captured.getValue().epoch()).isGreaterThan(held.epoch());
            assertThat(retryOther.pendingTaskCount()).isZero();
        } finally {
            cleanup(identity, runId);
        }
    }

    @Test
    void globalDueRegistrationFailureRejectsDecisionBeforePendingWrite() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-global-fail-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leasesOther = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-other");
        RunStore storeOther = new RunStore(this.redis, this.properties, leasesOther);
        ResumeService otherResume = mock(ResumeService.class);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            this.redis.opsForValue().set(RunStore.RECOVERY_DUE_INDEX, "wrong-type");
            GateBundle other = newGate(storeOther, leasesOther, otherResume, new ArrayList<>(), new ManualScheduler());

            assertThatThrownBy(() -> other.gate().submitDecision(runId, callId, true, "同意"))
                    .isInstanceOf(AiStateUnavailableException.class)
                    .extracting("code").isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);

            assertThat(storeOther.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
            verify(other.emitter(), never()).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
        } finally {
            this.redis.delete(RunStore.RECOVERY_DUE_INDEX);
            cleanup(identity, runId);
        }
    }

    @Test
    void identityCompensationFailureOnlyWarnsAndKeepsAcceptedDecision() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-identity-fail-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leasesHolder = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-holder");
        RunStore storeHolder = new RunStore(this.redis, this.properties, leasesHolder);
        LeaseService leasesOther = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-other");
        RunStore storeOther = new RunStore(this.redis, this.properties, leasesOther);
        List<Runnable> dispatchedOther = new ArrayList<>();
        ManualScheduler retryOther = new ManualScheduler();
        ResumeService otherResume = mock(ResumeService.class);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            String leaseKey = storeOther.runLeaseKey(runId);
            String fenceKey = storeOther.fenceKey(runId);
            assertThat(leasesHolder.acquireFenced(leaseKey, fenceKey, Duration.ofSeconds(30)).lease()).isNotNull();
            String identityKey = identityDueKey(identity);
            this.redis.opsForValue().set(identityKey, "wrong-type");
            GateBundle other = newGate(storeOther, leasesOther, otherResume, dispatchedOther, retryOther);
            ReflectionTestUtils.setField(other.gate(), "resumeNotifyBus", this.bus);

            ConfirmGate.Submission submission = other.gate().submitDecision(runId, callId, true, "同意");

            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            assertThat(storeOther.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
            assertThat(this.redis.opsForZSet().score(RunStore.RECOVERY_DUE_INDEX,
                    RunKeyScope.indexMember(identity, runId))).isNotNull();
            assertThat(this.redis.opsForValue().get(identityKey)).isEqualTo("wrong-type");
        } finally {
            this.redis.delete(identityDueKey(identity));
            cleanup(identity, runId);
        }
    }

    @Test
    void globalRecoveryScanRepairsMissingIdentityMemberInRealRedis() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-repair-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        try {
            try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                    identity.userId())) {
                seedDecidedSuspended(runId, sessionId, callId);
                String member = RunKeyScope.indexMember(identity, runId);
                this.redis.opsForZSet().add(RunStore.RECOVERY_DUE_INDEX, member,
                        System.currentTimeMillis() - 1_000L);
                this.redis.opsForZSet().remove(identityDueKey(identity), runId);
            }
            ResumeService service = new ResumeService(new RunStore(this.redis, this.properties), null, this.codec,
                    null, null, null, this.properties, new CancellationRegistry(this.redis, this.properties), null);

            List<Map<String, Object>> discovered = service.listRunsForRecovery();

            assertThat(discovered).anySatisfy(item -> {
                assertThat(item.get("runId")).isEqualTo(runId);
                assertThat((List<?>) item.get("unresolvedExternal")).isEmpty();
            });
            assertThat(this.redis.opsForZSet().score(identityDueKey(identity), runId))
                    .as("全局索引发现后补建缺失的身份 member").isNotNull();
        } finally {
            cleanup(identity, runId);
        }
    }

    @Test
    void decisionThenHolderExitIsRecoveredByFreshInstance() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-exit-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leasesHolder = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-holder");
        RunStore storeHolder = new RunStore(this.redis, this.properties, leasesHolder);
        LeaseService leasesOther = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-other");
        RunStore storeOther = new RunStore(this.redis, this.properties, leasesOther);
        LeaseService leasesFresh = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-fresh");
        RunStore storeFresh = new RunStore(this.redis, this.properties, leasesFresh);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            String leaseKey = storeOther.runLeaseKey(runId);
            String fenceKey = storeOther.fenceKey(runId);
            LeaseService.Lease held = leasesHolder.acquireFenced(leaseKey, fenceKey,
                    Duration.ofSeconds(30)).lease();
            assertThat(held).isNotNull();
            GateBundle other = newGate(storeOther, leasesOther, mock(ResumeService.class), new ArrayList<>(),
                    new ManualScheduler());
            ReflectionTestUtils.setField(other.gate(), "resumeNotifyBus", this.bus);
            assertThat(other.gate().submitDecision(runId, callId, true, "同意").outcome())
                    .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            this.redis.delete(leaseKey);

            ResumeService fresh = new ResumeService(storeFresh, null, this.codec, null, null, null,
                    this.properties, new CancellationRegistry(this.redis, this.properties), null);
            List<Map<String, Object>> discovered = fresh.listRunsForRecovery();
            assertThat(discovered).anySatisfy(item -> {
                assertThat(item.get("runId")).isEqualTo(runId);
                assertThat(item.get("status")).isEqualTo(RunSnapshot.SUSPENDED);
                assertThat((List<?>) item.get("unresolvedExternal")).isEmpty();
            });
            LeaseService.Lease takeover = leasesFresh.acquireFenced(leaseKey, fenceKey,
                    Duration.ofSeconds(30)).lease();
            assertThat(takeover).isNotNull();
            assertThat(takeover.epoch()).isGreaterThan(held.epoch());
        } finally {
            cleanup(identity, runId);
        }
    }

    @Test
    void concurrentSameDecisionPersistsOncePublishesOnceAndEmitsOneReceipt() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = "it-concurrent-" + UUID.randomUUID();
        String sessionId = "s-" + runId;
        String callId = "call-" + runId;
        LeaseService leases = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-a");
        RunStore store = new RunStore(this.redis, this.properties, leases);
        List<Runnable> dispatched = Collections.synchronizedList(new ArrayList<>());
        ResumeService resume = mock(ResumeService.class);
        when(resume.resume(eq(runId), eq(false), any(LeaseService.Lease.class)))
                .thenReturn(new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", runId)));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            seedSuspended(runId, sessionId, callId);
            SseChatEmitter emitter = mock(SseChatEmitter.class);
            AtomicInteger receiptCount = new AtomicInteger();
            doAnswer(invocation -> {
                receiptCount.incrementAndGet();
                return null;
            }).when(emitter).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
            CountingBus countingBus = new CountingBus();
            ConfirmGate gateA = newGateWithEmitter(store, leases, resume, dispatched, new ManualScheduler(), emitter);
            ConfirmGate gateB = newGateWithEmitter(store, leases, resume, dispatched, new ManualScheduler(), emitter);
            ReflectionTestUtils.setField(gateA, "resumeNotifyBus", countingBus);
            ReflectionTestUtils.setField(gateB, "resumeNotifyBus", countingBus);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<ConfirmGate.Submission> first = pool.submit(() -> {
                    try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(identity.tenantId(),
                            identity.userId())) {
                        start.await();
                        return gateA.submitDecision(runId, callId, true, "同意");
                    }
                });
                Future<ConfirmGate.Submission> second = pool.submit(() -> {
                    try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(identity.tenantId(),
                            identity.userId())) {
                        start.await();
                        return gateB.submitDecision(runId, callId, true, "同意");
                    }
                });
                start.countDown();
                ConfirmGate.Submission one = first.get(10, TimeUnit.SECONDS);
                ConfirmGate.Submission two = second.get(10, TimeUnit.SECONDS);

                assertThat(List.of(one.outcome(), two.outcome()))
                        .containsExactlyInAnyOrder(ConfirmGate.Outcome.ACCEPTED, ConfirmGate.Outcome.DUPLICATE);
                assertThat(receiptCount.get()).as("回执帧恰好一次").isEqualTo(1);
                assertThat(countingBus.publishes.get()).as("通知发布恰好一次").isEqualTo(1);
                assertThat(store.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
            } finally {
                pool.shutdownNow();
            }
        } finally {
            cleanup(identity, runId);
        }
    }

    private TenantUser nextIdentity() {
        return new TenantUser(TENANT, USER_SEQ.incrementAndGet());
    }

    private String identityDueKey(TenantUser identity) {
        return RunStore.RECOVERY_DUE_IDENTITY_PREFIX + identity.tenantId() + ":" + identity.userId();
    }

    private void seedSuspended(String runId, String sessionId, String callId) {
        RunStore store = new RunStore(this.redis, this.properties);
        store.create(runId, sessionId, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId, "请求文本",
                System.currentTimeMillis());
        PendingToolCall pending = pending(callId, PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING);
        store.saveSuspended(runId, "", List.of(pending), List.of(new UserMessage("hi")), this.codec);
    }

    private void seedDecidedSuspended(String runId, String sessionId, String callId) {
        RunStore store = new RunStore(this.redis, this.properties);
        store.create(runId, sessionId, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId, "请求文本",
                System.currentTimeMillis());
        PendingToolCall pending = pending(callId, PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING);
        store.saveSuspended(runId, "", List.of(pending), List.of(new UserMessage("hi")), this.codec);
        PendingToolCall decided = pending(callId, PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED);
        store.tryApplyDecision(runId, decided);
    }

    private static PendingToolCall pending(String callId, String kind, String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(callId);
        pending.setName("create_task");
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(kind);
        pending.setStatus(status);
        return pending;
    }

    private GateBundle newGate(RunStore store, LeaseService leases, ResumeService resumeService,
                               List<Runnable> dispatched, ScheduledExecutorService retryExecutor) {
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        return new GateBundle(newGateWithEmitter(store, leases, resumeService, dispatched, retryExecutor, emitter),
                emitter);
    }

    private ConfirmGate newGateWithEmitter(RunStore store, LeaseService leases, ResumeService resumeService,
                                           List<Runnable> dispatched, ScheduledExecutorService retryExecutor,
                                           SseChatEmitter emitter) {
        RunRegistry registry = mock(RunRegistry.class);
        when(registry.of(anyString())).thenReturn(emitter);
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        com.example.configmgr.ai.recovery.TestRecoveryWorkQueue queue =
                new com.example.configmgr.ai.recovery.TestRecoveryWorkQueue((task, delay) -> {
                    long millis = delay == null ? 0L : Math.max(1L, delay.toMillis());
                    java.util.concurrent.ScheduledFuture<?> future =
                            retryExecutor.schedule(task, millis, TimeUnit.MILLISECONDS);
                    return () -> future.cancel(false);
                });
        return new ConfirmGate(store, registry, this.properties, cancellations, beacon, List.of(), provider,
                dispatched::add, leases, queue);
    }

    private void cleanup(TenantUser identity, String runId) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
                identity.userId())) {
            new RunStore(this.redis, this.properties).deleteRun(runId);
        } catch (RuntimeException ex) {
            // best-effort test cleanup
        }
        try {
            this.redis.delete(identityDueKey(identity));
            this.redis.opsForZSet().remove(RunStore.RECOVERY_DUE_INDEX, RunKeyScope.indexMember(identity, runId));
        } catch (RuntimeException ex) {
            // best-effort test cleanup
        }
    }

    private static void await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
    }

    private record GateBundle(ConfirmGate gate, SseChatEmitter emitter) {
    }

    private static final class CountingBus implements ResumeNotifyBus {

        private final AtomicInteger publishes = new AtomicInteger();

        @Override
        public void publish(TenantUser identity, String runId) {
            this.publishes.incrementAndGet();
        }

        @Override
        public Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
            return null;
        }

    }

    private static final class ManualScheduler extends AbstractExecutorService implements ScheduledExecutorService {

        private final List<Runnable> tasks = new ArrayList<>();
        private final List<Duration> scheduledDelays = new ArrayList<>();

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            this.tasks.add(command);
            this.scheduledDelays.add(Duration.ofMillis(unit.toMillis(delay)));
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
            if (!this.tasks.isEmpty()) {
                Runnable task = this.tasks.remove(0);
                task.run();
            }
        }

        int pendingTaskCount() {
            return this.tasks.size();
        }

        @Override
        public <V> ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
                                                         TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void shutdown() {
            this.tasks.clear();
        }

        @Override
        public List<Runnable> shutdownNow() {
            List<Runnable> copy = new ArrayList<>(this.tasks);
            this.tasks.clear();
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

}
