package com.example.configmgr.ai.recovery;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeNotifyBus;
import com.example.configmgr.ai.run.ResumeNotifyListener;
import com.example.configmgr.ai.run.ResumeNotifyTrigger;
import com.example.configmgr.ai.run.ResumeNotifyTruth;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RecoveryComponentIntegrationTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");
    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6391"));
    private static final long TENANT = 990_002L;
    private static final long USER = 200L;

    private final AiProperties properties = new AiProperties();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private RecoveryWorkStore store;
    private RedisRecoveryWorkQueue queue;
    private RequestContextUtils.SafeCloseable identityScope;

    @BeforeEach
    void setUp() {
        this.factory = new LettuceConnectionFactory(HOST, PORT);
        this.factory.setDatabase(15);
        this.factory.afterPropertiesSet();
        boolean reachable;
        try (RedisConnection connection = this.factory.getConnection()) {
            reachable = "PONG".equals(connection.ping());
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        cleanup();
        this.store = new RecoveryWorkStore(this.redis);
        this.properties.getPark().setEnabled(true);
        this.identityScope = RequestContextUtils.useContext(TENANT, USER);
    }

    @AfterEach
    void tearDown() {
        if (this.queue != null) {
            this.queue.stop();
        }
        if (this.identityScope != null) {
            this.identityScope.close();
        }
        cleanup();
        if (this.factory != null) {
            this.factory.destroy();
        }
    }

    private void cleanup() {
        if (this.redis == null) {
            return;
        }
        Set<String> keys = this.redis.keys("ai:recovery:*");
        if (keys != null && !keys.isEmpty()) {
            this.redis.delete(keys);
        }
        Set<String> locks = this.redis.keys("ai:lock:recovery-work-scan*");
        if (locks != null && !locks.isEmpty()) {
            this.redis.delete(locks);
        }
    }

    private RedisRecoveryWorkQueue newQueue() {
        this.queue = new RedisRecoveryWorkQueue(this.redis, this.properties, new com.example.configmgr.ai.run.RunStore(
                this.redis, this.properties), Runnable::run, null, new RecoveryShutdownClock(Duration.ofSeconds(5)));
        this.queue.start();
        return this.queue;
    }

    @SuppressWarnings("unchecked")
    private ConfirmGate confirmGate(InMemoryRunStore runStore, ResumeService resumeService) {
        return confirmGate(runStore, resumeService, newQueue());
    }

    @SuppressWarnings("unchecked")
    private ConfirmGate confirmGate(InMemoryRunStore runStore, ResumeService resumeService,
                                    RecoveryWorkQueue workQueue) {
        return confirmGate(runStore, resumeService, workQueue, Runnable::run);
    }

    @SuppressWarnings("unchecked")
    private ConfirmGate confirmGate(InMemoryRunStore runStore, ResumeService resumeService,
                                    RecoveryWorkQueue workQueue, Executor executor) {
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(cancellations.onCancel(anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(invocation ->
                (AutoCloseable) () -> {
                });
        RunRegistry registry = TestRunRegistryFactory.create(runStore, null);
        return new ConfirmGate(runStore, registry, this.properties, cancellations, new ToolActivityBeacon(), List.of(),
                provider, executor, null, workQueue);
    }

    @SuppressWarnings("unchecked")
    private void seedSuspended(InMemoryRunStore runStore, String runId) {
        RunSnapshot snapshot = runStore.seedRun(runId, "s-" + runId);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.empty().toMap());
        runStore.save(snapshot);
    }

    private RecoveryChain confirmChainOf(String runId) {
        Object raw = this.redis.opsForHash().get(this.store.payloadKey(TENANT, USER, runId), "confirm");
        if (raw == null) {
            return null;
        }
        try {
            return RecoveryChain.fromJson(String.valueOf(raw));
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void confirmOnlyHandsOffOnAcceptedAndPoolRejectionStaysInSharedWorkBudget() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        String runId = "confirm-" + UUID.randomUUID();
        seedSuspended(runStore, runId);
        AtomicInteger calls = new AtomicInteger();
        when(resumeService.resume(anyString())).thenAnswer(invocation -> {
            int call = calls.incrementAndGet();
            return call == 1
                    ? new ResumeService.ResumeResult(ResumeService.Outcome.POOL_SATURATED,
                    Map.of("runId", runId, "resumed", false))
                    : new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", runId, "resumed", true));
        });
        ConfirmGate gate = confirmGate(runStore, resumeService);

        ConfirmGate.ResumeTrigger first = gate.triggerResumeForParked(runId);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(first.triggered()).isTrue();
        RecoveryChain queued = confirmChainOf(runId);
        assertThat(queued).isNotNull();
        assertThat(queued.attempt()).isEqualTo(1);
        assertThat(queued.confirm().dispatchAttempts()).isEqualTo(1);
        assertThat(queued.confirm().owner()).isEqualTo("DISPATCH");
        assertThat(queued.dueAtMs()).isGreaterThan(System.currentTimeMillis() + 500L);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(new TenantUser(TENANT, USER), runId))).isNotNull();

        // force due and run through shared scanner: ACCEPTED -> handoff removes chain + ready member
        this.redis.opsForZSet().add(this.store.dueKey(TENANT, USER, runId), "confirm",
                System.currentTimeMillis() - 10);
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(new TenantUser(TENANT, USER), runId), System.currentTimeMillis() - 10);
        this.queue.scanOnce();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(confirmChainOf(runId)).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(new TenantUser(TENANT, USER), runId))).isNull();
    }

    @Test
    void crossInstanceExternalTriggerWhileWorkerBlockedReturnsInProgressAndKeepsSharedConfirmChain()
            throws Exception {
        InMemoryRunStore runStore = new InMemoryRunStore(true);
        String runId = "cross-instance-confirm-" + UUID.randomUUID();
        seedSuspended(runStore, runId);
        TenantUser identity = new TenantUser(TENANT, USER);
        RedisRecoveryWorkQueue realQueue = newQueue();
        RedisRecoveryWorkQueue spyQueue = Mockito.spy(realQueue);
        AtomicInteger claims = new AtomicInteger();
        AtomicInteger handoffs = new AtomicInteger();
        AtomicInteger retries = new AtomicInteger();
        List<TransitionOutcome> handoffOutcomes = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(invocation -> {
            claims.incrementAndGet();
            return invocation.callRealMethod();
        }).when(spyQueue).claimRun(org.mockito.ArgumentMatchers.any(), anyString(), anyString());
        Mockito.doAnswer(invocation -> {
            TransitionOutcome outcome = (TransitionOutcome) invocation.callRealMethod();
            handoffs.incrementAndGet();
            handoffOutcomes.add(outcome);
            return outcome;
        }).when(spyQueue).handoff(org.mockito.ArgumentMatchers.any(), anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
        Mockito.doAnswer(invocation -> {
            retries.incrementAndGet();
            return invocation.callRealMethod();
        }).when(spyQueue).retry(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicInteger aResumeCalls = new AtomicInteger();
        ResumeService aResume = mock(ResumeService.class);
        when(aResume.resume(anyString())).thenAnswer(invocation -> {
            aResumeCalls.incrementAndGet();
            workerEntered.countDown();
            assertThat(releaseWorker.await(5, TimeUnit.SECONDS)).as("A worker 必须由测试释放").isTrue();
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", runId, "resumed", true));
        });
        ResumeService bResume = mock(ResumeService.class);
        when(bResume.resume(anyString())).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.ACCEPTED, Map.of("runId", runId, "resumed", true)));
        ExecutorService aExecutor = Executors.newSingleThreadExecutor();
        List<Runnable> bTasks = new CopyOnWriteArrayList<>();
        ConfirmGate gateA = confirmGate(runStore, aResume, spyQueue, aExecutor);
        ConfirmGate gateB = confirmGate(runStore, bResume, spyQueue, bTasks::add);
        String claimKey = this.store.claimKey(TENANT, USER, runId);
        String payloadKey = this.store.payloadKey(TENANT, USER, runId);
        ConfirmGate.ResumeTrigger first;
        ConfirmGate.ResumeTrigger second;
        String cycleIdBefore = null;
        try {
            first = gateA.triggerResumeForParked(runId);
            assertThat(workerEntered.await(5, TimeUnit.SECONDS)).as("A worker 应进入 resume 并阻塞").isTrue();
            RecoveryChain before = chainOf(runId, RecoveryChain.CONFIRM_CHAIN_KEY);
            assertThat(before).isNotNull();
            long generationBefore = before.confirm().generation();
            cycleIdBefore = before.confirm().cycleId();
            Object generationFieldBefore = this.redis.opsForHash().get(claimKey, "generation:confirm");
            Object revisionFieldBefore = this.redis.opsForHash().get(claimKey, "revision:confirm");
            assertThat(generationFieldBefore).isEqualTo(String.valueOf(generationBefore));
            assertThat(revisionFieldBefore).isNotNull();
            assertThat(claims.get()).isEqualTo(1);

            second = gateB.triggerResumeForParked(runId);

            RecoveryChain afterB = chainOf(runId, RecoveryChain.CONFIRM_CHAIN_KEY);
            assertThat(afterB).as("B 触发后共享 confirm 链必须仍在且不被覆盖").isNotNull();
            assertThat(afterB.confirm().generation()).as("B 不得覆盖共享 generation")
                    .isEqualTo(generationBefore);
            assertThat(afterB.confirm().cycleId()).isEqualTo(cycleIdBefore);
            assertThat(this.redis.opsForHash().get(claimKey, "generation:confirm"))
                    .isEqualTo(generationFieldBefore);
            assertThat(this.redis.opsForHash().get(claimKey, "revision:confirm"))
                    .as("B 不得覆盖共享 revision").isEqualTo(revisionFieldBefore);
            assertThat(claims.get()).as("B 不得新增 claim").isEqualTo(1);
            assertThat(bTasks).as("B 不得新增 executor 任务").isEmpty();
            assertThat(handoffs.get()).as("A 尚未完成前不得 handoff").isZero();
            assertThat(second.triggered()).as("B 跨实例重复触发不得另派驱动").isFalse();
            assertThat(second.outcome()).isEqualTo("IN_PROGRESS");
            assertThat(second.detail()).isEqualTo("已有续跑派发在处理中");
        } finally {
            releaseWorker.countDown();
            aExecutor.shutdown();
            assertThat(aExecutor.awaitTermination(5, TimeUnit.SECONDS)).as("A worker 应正常收尾").isTrue();
        }

        assertThat(first.triggered()).isTrue();
        assertThat(first.outcome()).isEqualTo("SCHEDULED");
        assertThat(aResumeCalls.get()).isEqualTo(1);
        assertThat(handoffs.get()).as("A ACCEPTED 只 handoff 一次").isEqualTo(1);
        assertThat(handoffOutcomes).singleElement().satisfies(outcome -> assertThat(outcome.applied()).isTrue());
        assertThat(retries.get()).as("ACCEPTED 不得产生额外 retry").isZero();
        assertThat(chainOf(runId, RecoveryChain.CONFIRM_CHAIN_KEY)).isNull();
        assertThat(this.redis.hasKey(payloadKey)).isFalse();
        assertThat(this.redis.hasKey(claimKey)).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        Mockito.verifyNoInteractions(bResume);

        ConfirmGate.ResumeTrigger afterCompleted = gateB.triggerResumeForParked(runId);

        assertThat(afterCompleted.triggered()).as("A 完成后合法后续触发仍可派发").isTrue();
        assertThat(afterCompleted.outcome()).isEqualTo("SCHEDULED");
        assertThat(bTasks).hasSize(1);
        RecoveryChain next = chainOf(runId, RecoveryChain.CONFIRM_CHAIN_KEY);
        assertThat(next).isNotNull();
        assertThat(next.confirm().cycleId()).isNotEqualTo(cycleIdBefore);
    }

    @Test
    void delayedConfirmRetryChainWithoutActiveClaimCanStillBeReplacedByExternalTrigger() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        String runId = "delayed-confirm-replace-" + UUID.randomUUID();
        seedSuspended(runStore, runId);
        TenantUser identity = new TenantUser(TENANT, USER);
        RedisRecoveryWorkQueue realQueue = newQueue();
        long now = System.currentTimeMillis();
        RecoveryChain delayed = RecoveryChain.confirmRetry(now + 60_000, 1,
                new RecoveryChain.ConfirmRetryState("old-cycle", 41L, "DISPATCH", 1, 0, "EXCEPTION",
                        RunSnapshot.SUSPENDED, false, false));
        assertThat(realQueue.offer(identity, runId, delayed).isAccepted()).isTrue();
        String claimKey = this.store.claimKey(TENANT, USER, runId);
        assertThat(this.redis.opsForHash().get(claimKey, "claimUntil")).isNull();
        List<Runnable> tasks = new CopyOnWriteArrayList<>();
        ResumeService resumeService = mock(ResumeService.class);
        ConfirmGate gate = confirmGate(runStore, resumeService, realQueue, tasks::add);

        ConfirmGate.ResumeTrigger trigger = gate.triggerResumeForParked(runId);

        assertThat(trigger.triggered()).isTrue();
        assertThat(trigger.outcome()).isEqualTo("SCHEDULED");
        RecoveryChain after = chainOf(runId, RecoveryChain.CONFIRM_CHAIN_KEY);
        assertThat(after).isNotNull();
        assertThat(after.confirm().generation()).isNotEqualTo(41L);
        assertThat(after.confirm().cycleId()).isNotEqualTo("old-cycle");
        assertThat(this.redis.opsForHash().get(claimKey, "revision:confirm")).isEqualTo("2");
        assertThat(this.redis.opsForHash().get(claimKey, "generation:confirm"))
                .isEqualTo(String.valueOf(after.confirm().generation()));
        assertThat(tasks).as("外部新周期已派发 executor").hasSize(1);
    }

    @Test
    void expiredConfirmClaimCanBeTakenOverByExternalTrigger() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        String runId = "expired-confirm-claim-" + UUID.randomUUID();
        seedSuspended(runStore, runId);
        TenantUser identity = new TenantUser(TENANT, USER);
        RedisRecoveryWorkQueue realQueue = newQueue();
        long now = System.currentTimeMillis();
        RecoveryChain existing = RecoveryChain.confirmRetry(now - 100, 0,
                new RecoveryChain.ConfirmRetryState("expired-cycle", 51L, "DISPATCH", 0, 0, null, null, false, false));
        assertThat(realQueue.offer(identity, runId, existing).isAccepted()).isTrue();
        RunClaimResult stale = realQueue.claimRun(identity, runId, "instance-old-owner");
        assertThat(stale.isClaimed()).isTrue();
        String claimKey = this.store.claimKey(TENANT, USER, runId);
        this.redis.opsForHash().put(claimKey, "claimUntil", String.valueOf(System.currentTimeMillis() - 1_000L));
        List<Runnable> tasks = new CopyOnWriteArrayList<>();
        ResumeService resumeService = mock(ResumeService.class);
        ConfirmGate gate = confirmGate(runStore, resumeService, realQueue, tasks::add);

        ConfirmGate.ResumeTrigger trigger = gate.triggerResumeForParked(runId);

        assertThat(trigger.triggered()).isTrue();
        assertThat(trigger.outcome()).isEqualTo("SCHEDULED");
        RecoveryChain after = chainOf(runId, RecoveryChain.CONFIRM_CHAIN_KEY);
        assertThat(after).isNotNull();
        assertThat(after.confirm().generation()).isNotEqualTo(51L);
        assertThat(after.confirm().cycleId()).isNotEqualTo("expired-cycle");
        long newEpoch = Long.parseLong(String.valueOf(this.redis.opsForHash().get(claimKey, "epoch")));
        assertThat(newEpoch).isGreaterThan(stale.token().epoch());
        assertThat(tasks).as("claim 过期后外部新周期应接管并派发").hasSize(1);
    }

    @Test
    void activeConfirmClaimGuardLeavesOtherChainsAndTheirRevisionsUnchanged() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        String runId = "active-confirm-other-" + UUID.randomUUID();
        seedSuspended(runStore, runId);
        TenantUser identity = new TenantUser(TENANT, USER);
        RedisRecoveryWorkQueue realQueue = newQueue();
        long now = System.currentTimeMillis();
        RecoveryChain confirm = RecoveryChain.confirmRetry(now - 100, 0,
                new RecoveryChain.ConfirmRetryState("active-cycle", 88L, "DISPATCH", 0, 0, null, null, false, false));
        assertThat(realQueue.offer(identity, runId, confirm).isAccepted()).isTrue();
        RunClaimResult activeClaim = realQueue.claimRun(identity, runId, "instance-a-active-owner");
        assertThat(activeClaim.isClaimed()).isTrue();
        RecoveryChain park = RecoveryChain.parkExpiry("call-other", "navigate_to", 120, now + 60_000, 0, 0);
        assertThat(realQueue.offer(identity, runId, park).isAccepted()).isTrue();
        String payloadKey = this.store.payloadKey(TENANT, USER, runId);
        String claimKey = this.store.claimKey(TENANT, USER, runId);
        String confirmPayloadBefore = String.valueOf(this.redis.opsForHash().get(payloadKey, "confirm"));
        String parkPayloadBefore = String.valueOf(this.redis.opsForHash().get(payloadKey, park.chainKey()));
        Object confirmGenerationBefore = this.redis.opsForHash().get(claimKey, "generation:confirm");
        Object confirmRevisionBefore = this.redis.opsForHash().get(claimKey, "revision:confirm");
        Object parkGenerationBefore = this.redis.opsForHash().get(claimKey, "generation:" + park.chainKey());
        Object parkRevisionBefore = this.redis.opsForHash().get(claimKey, "revision:" + park.chainKey());
        List<Runnable> tasks = new CopyOnWriteArrayList<>();
        ResumeService resumeService = mock(ResumeService.class);
        ConfirmGate gate = confirmGate(runStore, resumeService, realQueue, tasks::add);

        ConfirmGate.ResumeTrigger trigger = gate.triggerResumeForParked(runId);

        assertThat(trigger.triggered()).isFalse();
        assertThat(trigger.outcome()).isEqualTo("IN_PROGRESS");
        assertThat(this.redis.opsForHash().get(payloadKey, "confirm")).isEqualTo(confirmPayloadBefore);
        assertThat(this.redis.opsForHash().get(payloadKey, park.chainKey())).isEqualTo(parkPayloadBefore);
        assertThat(this.redis.opsForHash().get(claimKey, "generation:confirm")).isEqualTo(confirmGenerationBefore);
        assertThat(this.redis.opsForHash().get(claimKey, "revision:confirm")).isEqualTo(confirmRevisionBefore);
        assertThat(this.redis.opsForHash().get(claimKey, "generation:" + park.chainKey()))
                .isEqualTo(parkGenerationBefore);
        assertThat(this.redis.opsForHash().get(claimKey, "revision:" + park.chainKey()))
                .isEqualTo(parkRevisionBefore);
        assertThat(tasks).isEmpty();
        Mockito.verifyNoInteractions(resumeService);
        assertThat(realQueue.isClaimVerified(activeClaim.token(), "confirm", 88L, 1L)).isTrue();

        RecoveryChain laterPark = RecoveryChain.parkExpiry("call-later", "navigate_to", 120, now + 60_000, 0, 0);
        assertThat(realQueue.offer(identity, runId, laterPark).isAccepted()).isTrue();
        assertThat(chainOf(runId, laterPark.chainKey())).isNotNull();
        assertThat(this.redis.opsForHash().get(payloadKey, "confirm")).isEqualTo(confirmPayloadBefore);
    }

    @Test
    void externalConfirmOfferInProgressRollsBackReservedReadyMemberAndLeavesNoPhantomWork() {
        InProgressOfferStore inProgressStore = new InProgressOfferStore(this.redis);
        RedisRecoveryWorkQueue customQueue = new RedisRecoveryWorkQueue(this.redis, this.properties,
                new com.example.configmgr.ai.run.RunStore(this.redis, this.properties), Runnable::run, null,
                new RecoveryShutdownClock(Duration.ofSeconds(5)), inProgressStore);
        this.queue = customQueue;
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "in-progress-rollback-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        RecoveryChain chain = RecoveryChain.confirmRetry(now + 60_000, 0,
                new RecoveryChain.ConfirmRetryState("rollback-cycle", 99L, "NONE", 0, 0, null, null, false, false));

        RecoveryOfferResult result = customQueue.offerExternalConfirmCycle(identity, runId, chain);

        assertThat(result.status()).isEqualTo(RecoveryOfferResult.Status.IN_PROGRESS);
        assertThat(result.isAccepted()).isFalse();
        assertThat(inProgressStore.guardCalls).isEqualTo(1);
        assertThat(inProgressStore.lastNowMs).isPositive();
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.hasKey(this.store.dueKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.hasKey(this.store.claimKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
    }

    @Test
    void externalConfirmOfferRejectsNonConfirmChainWithoutReservingReadyOrWritingWork() {
        RedisRecoveryWorkQueue realQueue = newQueue();
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "non-confirm-external-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        RecoveryChain park = RecoveryChain.parkExpiry("call-non-confirm", "navigate_to", 120, now + 60_000, 0, 0);

        RecoveryOfferResult result = realQueue.offerExternalConfirmCycle(identity, runId, park);

        assertThat(result.status()).isEqualTo(RecoveryOfferResult.Status.REJECTED_INVALID);
        assertThat(result.isAccepted()).isFalse();
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.hasKey(this.store.dueKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.hasKey(this.store.claimKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
    }

    @Test
    void manualScanRunsInlineWithSharedQueueAndReturnsRealOutcomeWithoutOfferingWork() {
        ResumeService service = mock(ResumeService.class);
        com.example.configmgr.ai.run.RunStore mockStore = mock(com.example.configmgr.ai.run.RunStore.class);
        when(mockStore.instanceId()).thenReturn("inst-startup");
        when(mockStore.leaseService()).thenReturn(null);
        when(mockStore.recoveryDueRecordsAfter(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
        String runId = "startup-inline-" + UUID.randomUUID();
        when(service.listRunsForRecoveryAfter(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(List.of(Map.of("runId", runId, "tenantId", TENANT, "userId", USER,
                        "status", RunSnapshot.SUSPENDED, "updatedAtMs", System.currentTimeMillis(),
                        "activeAtMs", System.currentTimeMillis(), "cancelled", false,
                        "zombieRunning", false, "unresolvedExternal", List.of())));
        when(service.resume(runId, false)).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.ACCEPTED, Map.of("runId", runId, "resumed", true)));
        com.example.configmgr.ai.config.AiAvailability availability =
                mock(com.example.configmgr.ai.config.AiAvailability.class);
        when(availability.isAvailable()).thenReturn(true);
        AiProperties props = new AiProperties();
        props.getResume().setOnStartup(true);
        props.getResume().setMaxOnStartup(1);
        com.example.configmgr.ai.run.StartupResumeRunner runner =
                new com.example.configmgr.ai.run.StartupResumeRunner(service, mockStore, props, availability);
        runner.setRecoveryWorkQueue(newQueue());

        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(TENANT, USER)) {
            Map<String, Object> report = runner.scan(true);
            assertThat((List<Map<String, Object>>) report.get("resumed")).singleElement()
                    .satisfies(item -> {
                        assertThat(item).containsEntry("outcome", "ACCEPTED");
                        assertThat(item).doesNotContainEntry("outcome", "QUEUED");
                    });
        }
        org.mockito.Mockito.verify(service).resume(runId, false);
        assertThat(this.redis.opsForHash().get(this.store.payloadKey(TENANT, USER, runId), "startup"))
                .as("REQUEST_INLINE 手工首次恢复不得 offer STARTUP_FOLLOW_UP").isNull();
    }

    @Test
    void notifyUnavailableBacksOff30_60_120ThenSilentRearm300AndKeepsRegistration() {
        TestRecoveryWorkQueue.Scheduler recorder = recordingScheduler();
        List<Duration> delays = recordedDelays();
        TestRecoveryWorkQueue queue = new TestRecoveryWorkQueue(recorder);
        SimpleBus bus = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        AiProperties props = new AiProperties();
        props.getLease().setTtl(Duration.ofSeconds(30));
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        ReflectionTestUtils.setField(listener, "properties", props);
        listener.setRecoveryWorkQueue(queue);

        assertThat(listener.isRegistered(new TenantUser(TENANT, USER), "notify-" + UUID.randomUUID(), "inst-a", 7L))
                .isTrue();
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = bus.lastRunId;
        assertThat(delays).containsExactly(Duration.ofSeconds(30));
        truth.lease = ResumeNotifyTruth.LeaseState.UNAVAILABLE;
        runNextRecorded(0);
        assertThat(delays.get(delays.size() - 1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(queue.chain(identity, runId, RecoveryChain.notifyChainKey("inst-a", 7L)).notifyState()
                .failureCount()).isEqualTo(1);
        runNextRecorded(1);
        assertThat(delays.get(delays.size() - 1)).isEqualTo(Duration.ofSeconds(60));
        runNextRecorded(2);
        assertThat(delays.get(delays.size() - 1)).isEqualTo(Duration.ofSeconds(120));
        runNextRecorded(3);
        assertThat(delays.get(delays.size() - 1)).isEqualTo(Duration.ofSeconds(300));
        RecoveryChain rearmed = queue.chain(identity, runId, RecoveryChain.notifyChainKey("inst-a", 7L));
        assertThat(rearmed.notifyState().failureCount()).as("300s silent rearm resets failure count").isZero();
        assertThat(listener.activeRegistrations()).isEqualTo(1);
        assertThat(bus.activeSubscriptions(identity, runId)).isEqualTo(1);
        truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        runNextRecorded(4);
        assertThat(delays.get(delays.size() - 1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(listener.activeRegistrations()).isEqualTo(1);
        assertThat(queue.chain(identity, runId, RecoveryChain.notifyChainKey("inst-a", 7L)).notifyState()
                .failureCount()).isZero();
        listener.shutdown();
    }

    private void seedExpiredFrontend(InMemoryRunStore runStore, String runId, String callId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(callId);
        pending.setName("navigate_to");
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.PENDING);
        long now = System.currentTimeMillis();
        pending.setAtMs(now - 1_000L);
        pending.setExpiresAt(now - 100L);
        pending.setReq(Boolean.TRUE);
        runStore.putPending(runId, pending);
    }

    private RecoveryChain chainOf(String runId, String chainKey) {
        Object raw = this.redis.opsForHash().get(this.store.payloadKey(TENANT, USER, runId), chainKey);
        if (raw == null) {
            return null;
        }
        try {
            return RecoveryChain.fromJson(String.valueOf(raw));
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    private void forceDue(TenantUser identity, String runId, String chainKey) {
        long past = System.currentTimeMillis() - 1_000L;
        this.redis.opsForZSet().add(this.store.dueKey(identity.tenantId(), identity.userId(), runId), chainKey, past);
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId), past);
    }

    @Test
    void externalTriggerRejectsTerminalAndMissingSnapshotWithoutOfferingWork() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        String terminalRun = "terminal-trigger-" + UUID.randomUUID();
        seedSuspended(runStore, terminalRun);
        RunSnapshot snapshot = runStore.get(terminalRun);
        snapshot.setStatus(RunSnapshot.DONE);
        runStore.save(snapshot);
        ConfirmGate gate = confirmGate(runStore, resumeService);
        TenantUser identity = new TenantUser(TENANT, USER);

        ConfirmGate.ResumeTrigger terminal = gate.triggerResumeForParked(terminalRun);

        assertThat(terminal.triggered()).isFalse();
        assertThat(terminal.outcome()).isEqualTo("SNAPSHOT_NOT_SUSPENDED");
        assertThat(terminal.detail()).isEqualTo("快照状态 DONE");
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, terminalRun))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, terminalRun))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, terminalRun))).isNull();

        String missingRun = "missing-trigger-" + UUID.randomUUID();
        ConfirmGate.ResumeTrigger missing = gate.triggerResumeForParked(missingRun);

        assertThat(missing.triggered()).isFalse();
        assertThat(missing.outcome()).isEqualTo("SNAPSHOT_NOT_SUSPENDED");
        assertThat(missing.detail()).isEqualTo("快照不存在");
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, missingRun))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, missingRun))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, missingRun))).isNull();
        Mockito.verifyNoInteractions(resumeService);
    }

    @Test
    void parkExpiryInFlightHandlerDoesNotRecreateConfirmChainAfterTerminalOrCancel() throws Exception {
        TenantUser identity = new TenantUser(TENANT, USER);
        for (boolean terminal : new boolean[] {true, false}) {
            InMemoryRunStore baseStore = new InMemoryRunStore(true);
            ResumeService resumeService = mock(ResumeService.class);
            String runId = "park-late-" + (terminal ? "terminal-" : "cancel-") + UUID.randomUUID();
            String callId = "call-" + runId;
            seedSuspended(baseStore, runId);
            seedExpiredFrontend(baseStore, runId, callId);
            InMemoryRunStore spyStore = Mockito.spy(baseStore);
            ConfirmGate gate = confirmGate(spyStore, resumeService);
            AtomicBoolean injected = new AtomicBoolean();
            Mockito.doAnswer(invocation -> {
                Object outcome = invocation.callRealMethod();
                if (injected.compareAndSet(false, true)) {
                    if (terminal) {
                        RunSnapshot snapshot = spyStore.get(runId);
                        snapshot.setStatus(RunSnapshot.DONE);
                        spyStore.save(snapshot);
                    } else {
                        this.queue.cancelAllForRun(identity, runId);
                    }
                }
                return outcome;
            }).when(spyStore).tryApplyDecision(org.mockito.ArgumentMatchers.eq(runId),
                    org.mockito.ArgumentMatchers.any());

            long now = System.currentTimeMillis();
            assertThat(this.queue.offer(identity, runId,
                    RecoveryChain.parkExpiry(callId, "navigate_to", 120, now - 100, 0, 0)).isAccepted()).isTrue();
            this.queue.scanOnce();

            assertThat(injected.get()).isTrue();
            assertThat(this.redis.opsForHash().get(this.store.payloadKey(TENANT, USER, runId), "confirm"))
                    .as("迟到 park handler 不得重建 confirm 链 mode=" + terminal).isNull();
            assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(identity, runId))).isNull();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                    RunKeyScope.indexMember(identity, runId))).isNull();
            Mockito.verifyNoInteractions(resumeService);
        }
    }

    @Test
    void notifyReOfferRaceRejectsStaleRetryAndKeepsImmediateTrigger() {
        RedisRecoveryWorkQueue realQueue = newQueue();
        SimpleBus bus = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        AiProperties notifyProps = new AiProperties();
        notifyProps.getLease().setTtl(Duration.ofSeconds(30));
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        ReflectionTestUtils.setField(listener, "properties", notifyProps);
        listener.setRecoveryWorkQueue(realQueue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "notify-race-" + UUID.randomUUID();
        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isTrue();
        String chainKey = RecoveryChain.notifyChainKey("inst-a", 7L);
        String claimKey = this.store.claimKey(TENANT, USER, runId);
        long beforeNotify = System.currentTimeMillis();
        AtomicBoolean fired = new AtomicBoolean();
        truth.onVerify = () -> {
            if (fired.compareAndSet(false, true)) {
                bus.deliver(identity, runId, runId);
            }
        };
        truth.lease = ResumeNotifyTruth.LeaseState.UNAVAILABLE;
        forceDue(identity, runId, chainKey);
        try (TestLogCapture logs = TestLogCapture.attachTo(RedisRecoveryWorkQueue.class)) {
            realQueue.scanOnce();
            assertThat(logs.messages(Level.WARN)).anySatisfy(message ->
                    assertThat(message).contains("STALE_REVISION"));
        }
        long afterNotify = System.currentTimeMillis();
        RecoveryChain afterNotification = chainOf(runId, chainKey);
        assertThat(afterNotification).isNotNull();
        assertThat(afterNotification.notifyState().triggerResume()).isTrue();
        assertThat(afterNotification.dueAtMs()).isBetween(beforeNotify, afterNotify + 50L);
        assertThat(afterNotification.notifyState().failureCount()).isZero();
        assertThat(afterNotification.attempt()).isZero();
        assertThat(String.valueOf(this.redis.opsForHash().get(claimKey, "revision:" + chainKey))).isEqualTo("2");
        assertThat(this.redis.opsForHash().get(claimKey, "owner")).isEqualTo("");

        truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        truth.onVerify = null;
        forceDue(identity, runId, chainKey);
        realQueue.scanOnce();

        assertThat(trigger.calls).containsExactly(runId + ":false:true");
        RecoveryChain afterHeld = chainOf(runId, chainKey);
        assertThat(afterHeld).isNotNull();
        assertThat(afterHeld.notifyState().triggerResume()).isFalse();
        assertThat(afterHeld.attempt()).isEqualTo(1);
        listener.shutdown();
    }

    @Test
    void notifyRegisterOfferRejectedStaysPendingAndRecoversAfterCapacityFreed() {
        long now = System.currentTimeMillis();
        TenantUser filler = new TenantUser(TENANT, 700);
        for (int i = 0; i < RecoveryWorkStore.MAX_READY_MEMBERS; i++) {
            this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(filler, "slot-" + i), now + 60_000);
        }
        assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY))
                .isEqualTo((long) RecoveryWorkStore.MAX_READY_MEMBERS);
        RedisRecoveryWorkQueue realQueue = newQueue();
        SimpleBus bus = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        AiProperties notifyProps = new AiProperties();
        notifyProps.getLease().setTtl(Duration.ofSeconds(30));
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        ReflectionTestUtils.setField(listener, "properties", notifyProps);
        listener.setRecoveryWorkQueue(realQueue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "notify-pending-" + UUID.randomUUID();
        String chainKey = RecoveryChain.notifyChainKey("inst-a", 7L);

        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isFalse();
        assertThat(listener.activeRegistrations()).isEqualTo(1);
        assertThat(bus.activeSubscriptions(identity, runId)).isEqualTo(1);
        assertThat(bus.subscribeCalls.get()).isEqualTo(1);
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();

        this.redis.delete(RecoveryWorkStore.READY_KEY);
        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isTrue();
        assertThat(listener.activeRegistrations()).isEqualTo(1);
        assertThat(bus.subscribeCalls.get()).as("pending 重试复用既有订阅句柄").isEqualTo(1);
        assertThat(bus.activeSubscriptions(identity, runId)).isEqualTo(1);
        RecoveryChain offered = chainOf(runId, chainKey);
        assertThat(offered).isNotNull();
        assertThat(offered.notifyState().triggerResume()).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNotNull();

        truth.lease = ResumeNotifyTruth.LeaseState.LOST;
        forceDue(identity, runId, chainKey);
        realQueue.scanOnce();

        assertThat(listener.activeRegistrations()).isZero();
        assertThat(bus.activeSubscriptions(identity, runId)).isZero();
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        listener.shutdown();
    }

    @Test
    void pendingNotificationRejectedByCapacityReplaysImmediateTriggerAfterCapacityFreed() {
        long now = System.currentTimeMillis();
        TenantUser filler = new TenantUser(TENANT, 701);
        for (int i = 0; i < RecoveryWorkStore.MAX_READY_MEMBERS; i++) {
            this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(filler, "slot-" + i), now + 60_000);
        }
        RedisRecoveryWorkQueue realQueue = newQueue();
        SimpleBus bus = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        AiProperties notifyProps = new AiProperties();
        notifyProps.getLease().setTtl(Duration.ofSeconds(30));
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        ReflectionTestUtils.setField(listener, "properties", notifyProps);
        listener.setRecoveryWorkQueue(realQueue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "notify-pending-trigger-" + UUID.randomUUID();
        String chainKey = RecoveryChain.notifyChainKey("inst-a", 7L);

        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isFalse();
        bus.deliver(identity, runId, runId);
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
        assertThat(listener.activeRegistrations()).isEqualTo(1);
        assertThat(bus.subscribeCalls.get()).isEqualTo(1);

        this.redis.delete(RecoveryWorkStore.READY_KEY);
        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isTrue();
        RecoveryChain offered = chainOf(runId, chainKey);
        assertThat(offered).isNotNull();
        assertThat(offered.notifyState().triggerResume()).as("被拒通知事件在恢复后保留即时触发").isTrue();
        assertThat(offered.dueAtMs()).isLessThanOrEqualTo(System.currentTimeMillis() + 500L);
        assertThat(offered.attempt()).isZero();
        assertThat(bus.subscribeCalls.get()).isEqualTo(1);

        truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        truth.ready = true;
        forceDue(identity, runId, chainKey);
        realQueue.scanOnce();

        assertThat(trigger.calls).containsExactly(runId + ":false:true");
        RecoveryChain afterHeld = chainOf(runId, chainKey);
        assertThat(afterHeld).isNotNull();
        assertThat(afterHeld.notifyState().triggerResume()).isFalse();
        assertThat(afterHeld.attempt()).isEqualTo(1);
        listener.shutdown();
    }

    @Test
    void sharedConfirmHandlersDoNotAccumulateFinishedCyclesInDispatchRetries() throws Exception {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        ConfirmGate gate = confirmGate(runStore, resumeService);
        TenantUser identity = new TenantUser(TENANT, USER);
        List<String> runs = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 40; i++) {
            String runId = "confirm-finished-" + UUID.randomUUID();
            runs.add(runId);
            seedSuspended(runStore, runId);
            RunSnapshot snapshot = runStore.get(runId);
            snapshot.setStatus(RunSnapshot.DONE);
            runStore.save(snapshot);
            RecoveryChain chain = RecoveryChain.confirmRetry(now - 100, 0,
                    new RecoveryChain.ConfirmRetryState("cycle-" + i, 1000L + i, "NONE", 0, 0,
                            null, null, false, false));
            assertThat(this.queue.offer(identity, runId, chain).isAccepted()).isTrue();
        }
        for (int scan = 0; scan < 6; scan++) {
            this.queue.scanOnce();
            boolean remaining = runStore != null && runs.stream().anyMatch(runId ->
                    this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId)));
            if (!remaining) {
                break;
            }
        }
        for (String runId : runs) {
            assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(identity, runId))).isNull();
        }
        @SuppressWarnings("unchecked")
        Map<Object, Object> cycles = (Map<Object, Object>) ReflectionTestUtils.getField(gate, "dispatchRetries");
        assertThat(cycles).isEmpty();
    }

    @Test
    void dispatchRetryCycleCacheIsBoundedAt1024AndEvictsOldestActiveCycle() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        this.properties.getPark().setEnabled(true);
        List<Runnable> captured = new ArrayList<>();
        ConfirmGate gate = new ConfirmGate(runStore, TestRunRegistryFactory.create(runStore, null), this.properties,
                mock(CancellationRegistry.class), new ToolActivityBeacon(), List.of(), provider, captured::add, null,
                new TestRecoveryWorkQueue((TestRecoveryWorkQueue.Scheduler) null));
        int total = RecoveryWorkStore.MAX_READY_MEMBERS + 12;
        List<String> runs = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            String runId = "cycle-cap-" + i + "-" + UUID.randomUUID();
            runs.add(runId);
            RunSnapshot snapshot = runStore.seedRun(runId, "s-" + i);
            snapshot.setTenantId(TENANT);
            snapshot.setUserId(USER);
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            runStore.save(snapshot);
        }
        for (String runId : runs) {
            ConfirmGate.ResumeTrigger trigger = gate.triggerResumeForParked(runId);
            assertThat(trigger.triggered()).as("触发应派发到捕获执行器 runId=" + runId).isTrue();
        }
        @SuppressWarnings("unchecked")
        Map<Object, Object> cycles = (Map<Object, Object>) ReflectionTestUtils.getField(gate, "dispatchRetries");
        assertThat(cycles).as("dispatchRetries 受限容量 1024，不随 run 数无界增长")
                .hasSizeLessThanOrEqualTo(1024).isNotEmpty();
        assertThat(captured).hasSize(total);
        assertThat(cycles).containsKey(com.example.configmgr.ai.tenant.LocalRunKey.of(
                new TenantUser(TENANT, USER), runs.getLast()));
    }

    @Test
    void dispatchRetryCycleCacheEvictsOldestEndingCycleWhenAllCyclesAreEnding() throws Exception {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        this.properties.getPark().setEnabled(true);
        List<Runnable> captured = new ArrayList<>();
        ConfirmGate gate = new ConfirmGate(runStore, TestRunRegistryFactory.create(runStore, null), this.properties,
                mock(CancellationRegistry.class), new ToolActivityBeacon(), List.of(), provider, captured::add, null,
                new TestRecoveryWorkQueue((TestRecoveryWorkQueue.Scheduler) null));
        TenantUser identity = new TenantUser(TENANT, USER);
        List<String> runs = new ArrayList<>();
        for (int i = 0; i < RecoveryWorkStore.MAX_READY_MEMBERS; i++) {
            String runId = "cycle-ending-" + i + "-" + UUID.randomUUID();
            runs.add(runId);
            RunSnapshot snapshot = runStore.seedRun(runId, "es-" + i);
            snapshot.setTenantId(TENANT);
            snapshot.setUserId(USER);
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            runStore.save(snapshot);
            assertThat(gate.triggerResumeForParked(runId).triggered()).isTrue();
        }
        @SuppressWarnings("unchecked")
        Map<Object, Object> cycles = (Map<Object, Object>) ReflectionTestUtils.getField(gate, "dispatchRetries");
        assertThat(cycles).hasSize(RecoveryWorkStore.MAX_READY_MEMBERS);
        for (Object cycle : cycles.values()) {
            ReflectionTestUtils.setField(cycle, "ending", true);
        }
        String extraRun = "cycle-ending-extra-" + UUID.randomUUID();
        RunSnapshot extra = runStore.seedRun(extraRun, "es-extra");
        extra.setTenantId(TENANT);
        extra.setUserId(USER);
        extra.setStatus(RunSnapshot.SUSPENDED);
        extra.setContext(AiContext.empty().toMap());
        runStore.save(extra);

        try (TestLogCapture logs = TestLogCapture.attachTo(ConfirmGate.class)) {
            assertThat(gate.triggerResumeForParked(extraRun).triggered()).isTrue();
            assertThat(logs.messages(Level.WARN)).anySatisfy(message ->
                    assertThat(message).contains("all cycles ending"));
        }

        assertThat(cycles).as("全部 ending 时也必须兜底淘汰，map 严格 ≤1024")
                .hasSize(RecoveryWorkStore.MAX_READY_MEMBERS);
        assertThat(cycles).containsKey(com.example.configmgr.ai.tenant.LocalRunKey.of(identity, extraRun));
        assertThat(captured).hasSize(RecoveryWorkStore.MAX_READY_MEMBERS + 1);
    }

    @Test
    void externalTriggerCancelsFreshConfirmChainWhenSnapshotTurnsTerminalAfterOffer() {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        String runId = "post-offer-terminal-" + UUID.randomUUID();
        seedSuspended(runStore, runId);
        RedisRecoveryWorkQueue realQueue = newQueue();
        RedisRecoveryWorkQueue spyQueue = Mockito.spy(realQueue);
        AtomicInteger offers = new AtomicInteger();
        Mockito.doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            offers.incrementAndGet();
            RunSnapshot snapshot = runStore.get(runId);
            snapshot.setStatus(RunSnapshot.DONE);
            runStore.save(snapshot);
            return result;
        }).when(spyQueue).offerExternalConfirmCycle(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        ConfirmGate gate = confirmGate(runStore, resumeService, spyQueue);
        TenantUser identity = new TenantUser(TENANT, USER);

        ConfirmGate.ResumeTrigger trigger = gate.triggerResumeForParked(runId);

        assertThat(offers.get()).as("offer 确实写入后才发生终态切换").isEqualTo(1);
        assertThat(trigger.triggered()).isFalse();
        assertThat(trigger.outcome()).isEqualTo("SNAPSHOT_NOT_SUSPENDED");
        assertThat(trigger.detail()).isEqualTo("快照状态 DONE");
        assertThat(this.redis.hasKey(this.store.payloadKey(TENANT, USER, runId))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        Mockito.verifyNoInteractions(resumeService);
    }

    @Test
    void parkHandlerVerifyReadFailureRetainsWorkAndRecoversWhenRedisAvailable() {
        InMemoryRunStore runStore = new InMemoryRunStore(true);
        ResumeService resumeService = mock(ResumeService.class);
        String runId = "park-verify-error-" + UUID.randomUUID();
        String callId = "call-" + runId;
        seedSuspended(runStore, runId);
        seedExpiredFrontend(runStore, runId, callId);
        VerifyFailingStore verifyStore = new VerifyFailingStore(this.redis);
        RedisRecoveryWorkQueue customQueue = new RedisRecoveryWorkQueue(this.redis, this.properties,
                new com.example.configmgr.ai.run.RunStore(this.redis, this.properties), Runnable::run, null,
                new RecoveryShutdownClock(Duration.ofSeconds(5)), verifyStore);
        this.queue = customQueue;
        ConfirmGate gate = confirmGate(runStore, resumeService, customQueue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String payloadKey = this.store.payloadKey(TENANT, USER, runId);
        String claimKey = this.store.claimKey(TENANT, USER, runId);
        String chainKey = "park:" + callId;
        verifyStore.failVerify = true;
        long now = System.currentTimeMillis();
        assertThat(customQueue.offer(identity, runId,
                RecoveryChain.parkExpiry(callId, "navigate_to", 120, now - 100, 0, 0)).isAccepted()).isTrue();

        customQueue.scanOnce();

        assertThat(this.redis.hasKey(payloadKey)).as("verify 读异常不得误 complete 删 work").isTrue();
        RecoveryChain retained = chainOf(runId, chainKey);
        assertThat(retained).isNotNull();
        assertThat(retained.attempt()).isEqualTo(1);
        assertThat(retained.park().retryAttempt()).isEqualTo(1);
        assertThat(this.redis.opsForHash().get(claimKey, "owner")).isEqualTo("");
        assertThat(runStore.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.redis.opsForHash().get(payloadKey, "confirm")).isNull();

        verifyStore.failVerify = false;
        long past = System.currentTimeMillis() - 1_000L;
        this.redis.opsForZSet().add(this.store.dueKey(TENANT, USER, runId), chainKey, past);
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId), past);
        for (int tick = 0; tick < 4 && this.redis.hasKey(payloadKey); tick++) {
            customQueue.scanOnce();
            if (this.redis.hasKey(payloadKey)) {
                forceDue(identity, runId, chainKey);
                forceDue(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY);
            }
        }
        assertThat(runStore.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(this.redis.hasKey(payloadKey)).isFalse();
    }

    @Test
    void establishedNotificationRejectedReplaysImmediateTriggerOnNextRegister() {
        OfferRejectingStore rejectingStore = new OfferRejectingStore(this.redis);
        RedisRecoveryWorkQueue customQueue = new RedisRecoveryWorkQueue(this.redis, this.properties,
                new com.example.configmgr.ai.run.RunStore(this.redis, this.properties), Runnable::run, null,
                new RecoveryShutdownClock(Duration.ofSeconds(5)), rejectingStore);
        this.queue = customQueue;
        SimpleBus bus = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        AiProperties notifyProps = new AiProperties();
        notifyProps.getLease().setTtl(Duration.ofSeconds(30));
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        ReflectionTestUtils.setField(listener, "properties", notifyProps);
        listener.setRecoveryWorkQueue(customQueue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "notify-established-reject-" + UUID.randomUUID();
        String chainKey = RecoveryChain.notifyChainKey("inst-a", 7L);

        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isTrue();
        assertThat(bus.subscribeCalls.get()).isEqualTo(1);
        RecoveryChain initial = chainOf(runId, chainKey);
        assertThat(initial).isNotNull();
        assertThat(initial.notifyState().triggerResume()).isFalse();

        rejectingStore.rejectOffers = true;
        bus.deliver(identity, runId, runId);
        RecoveryChain afterReject = chainOf(runId, chainKey);
        assertThat(afterReject).isNotNull();
        assertThat(afterReject.notifyState().triggerResume()).isFalse();
        assertThat(listener.activeRegistrations()).isEqualTo(1);
        assertThat(bus.subscribeCalls.get()).isEqualTo(1);

        rejectingStore.rejectOffers = false;
        assertThat(listener.isRegistered(identity, runId, "inst-a", 7L)).isTrue();
        RecoveryChain compensated = chainOf(runId, chainKey);
        assertThat(compensated).isNotNull();
        assertThat(compensated.notifyState().triggerResume()).as("established 通知被拒后重试仍保留即时触发").isTrue();
        assertThat(compensated.dueAtMs()).isLessThanOrEqualTo(System.currentTimeMillis() + 500L);
        assertThat(compensated.attempt()).isZero();
        assertThat(bus.subscribeCalls.get()).isEqualTo(1);

        truth.lease = ResumeNotifyTruth.LeaseState.HELD;
        truth.ready = true;
        forceDue(identity, runId, chainKey);
        customQueue.scanOnce();

        assertThat(trigger.calls).containsExactly(runId + ":false:true");
        RecoveryChain afterHeld = chainOf(runId, chainKey);
        assertThat(afterHeld).isNotNull();
        assertThat(afterHeld.notifyState().triggerResume()).isFalse();
        assertThat(afterHeld.attempt()).isEqualTo(1);
        listener.shutdown();
    }

    @Test
    void parkDecisionAppliedThenVerifyReadFailureRetriesAndStillDispatchesResume() {
        InMemoryRunStore runStore = new InMemoryRunStore(true);
        ResumeService resumeService = mock(ResumeService.class);
        String runId = "park-applied-verify-error-" + UUID.randomUUID();
        String callId = "call-" + runId;
        seedSuspended(runStore, runId);
        seedExpiredFrontend(runStore, runId, callId);
        AtomicInteger resumeCalls = new AtomicInteger();
        when(resumeService.resume(anyString())).thenAnswer(invocation -> {
            resumeCalls.incrementAndGet();
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", runId, "resumed", true));
        });
        VerifyFailingStore verifyStore = new VerifyFailingStore(this.redis);
        RedisRecoveryWorkQueue customQueue = new RedisRecoveryWorkQueue(this.redis, this.properties,
                new com.example.configmgr.ai.run.RunStore(this.redis, this.properties), Runnable::run, null,
                new RecoveryShutdownClock(Duration.ofSeconds(5)), verifyStore);
        this.queue = customQueue;
        ConfirmGate gate = confirmGate(runStore, resumeService, customQueue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String payloadKey = this.store.payloadKey(TENANT, USER, runId);
        String chainKey = "park:" + callId;
        verifyStore.failOnCall = 2;
        long now = System.currentTimeMillis();
        assertThat(customQueue.offer(identity, runId,
                RecoveryChain.parkExpiry(callId, "navigate_to", 120, now - 100, 0, 0)).isAccepted()).isTrue();

        customQueue.scanOnce();

        assertThat(runStore.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(verifyStore.verifyCalls.get()).isGreaterThanOrEqualTo(2);
        assertThat(resumeCalls.get()).as("首次 verify 读异常按有界重试处理，不立即派发").isZero();
        RecoveryChain retained = chainOf(runId, chainKey);
        assertThat(retained).isNotNull();
        assertThat(retained.attempt()).isEqualTo(1);
        assertThat(retained.park().retryAttempt()).isEqualTo(1);
        assertThat(this.redis.opsForHash().get(payloadKey, "confirm")).isNull();

        for (int tick = 0; tick < 4 && (resumeCalls.get() == 0 || this.redis.hasKey(payloadKey)); tick++) {
            forceDue(identity, runId, chainKey);
            forceDue(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY);
            customQueue.scanOnce();
        }

        assertThat(resumeCalls.get()).as("决策已应用后读异常恢复仍能补偿派发 resume").isEqualTo(1);
        assertThat(runStore.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(this.redis.hasKey(payloadKey)).isFalse();
    }

    @Test
    void dispatchRetryCycleCacheStaysStrictlyBoundedUnderConcurrentInsertion() throws Exception {
        InMemoryRunStore runStore = new InMemoryRunStore();
        ResumeService resumeService = mock(ResumeService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        this.properties.getPark().setEnabled(true);
        AtomicInteger dispatched = new AtomicInteger();
        ConfirmGate gate = new ConfirmGate(runStore, TestRunRegistryFactory.create(runStore, null), this.properties,
                mock(CancellationRegistry.class), new ToolActivityBeacon(), List.of(), provider,
                command -> dispatched.incrementAndGet(), null,
                new TestRecoveryWorkQueue((TestRecoveryWorkQueue.Scheduler) null));
        int total = 1600;
        int threads = 16;
        List<String> runs = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            String runId = "cycle-concurrent-" + i + "-" + UUID.randomUUID();
            runs.add(runId);
            RunSnapshot snapshot = runStore.seedRun(runId, "cs-" + i);
            snapshot.setTenantId(TENANT);
            snapshot.setUserId(USER);
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            runStore.save(snapshot);
        }
        @SuppressWarnings("unchecked")
        Map<Object, Object> cycles = (Map<Object, Object>) ReflectionTestUtils.getField(gate, "dispatchRetries");
        AtomicInteger maxObserved = new AtomicInteger();
        AtomicBoolean stopMonitor = new AtomicBoolean();
        Thread monitor = new Thread(() -> {
            while (!stopMonitor.get()) {
                maxObserved.accumulateAndGet(cycles.size(), Math::max);
                Thread.onSpinWait();
            }
        }, "cycle-map-monitor");
        monitor.start();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger next = new AtomicInteger();
        AtomicInteger stale = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    try (RequestContextUtils.SafeCloseable ignored =
                                 RequestContextUtils.useContext(TENANT, USER)) {
                        while (true) {
                            int index = next.getAndIncrement();
                            if (index >= runs.size()) {
                                break;
                            }
                            String runId = runs.get(index);
                            ConfirmGate.ResumeTrigger trigger = gate.triggerResumeForParked(runId);
                            if (!trigger.triggered()) {
                                assertThat(trigger.outcome())
                                        .as("容量淘汰可致当前 cycle 失效，不得为其他失败 runId=%s detail=%s",
                                                runId, trigger.detail())
                                        .isEqualTo("STALE_RETRY_CYCLE");
                                stale.incrementAndGet();
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            stopMonitor.set(true);
            monitor.join(5_000L);
            pool.shutdownNow();
        }

        assertThat(dispatched.get() + stale.get()).isEqualTo(total);
        assertThat(dispatched.get()).isGreaterThan(0);
        assertThat(cycles).as("多 run 并发插入后 dispatchRetries 不得超过 1024")
                .hasSizeLessThanOrEqualTo(RecoveryWorkStore.MAX_READY_MEMBERS);
        assertThat(maxObserved.get()).as("并发插入期间任何时刻 dispatchRetries 均 ≤1024")
                .isLessThanOrEqualTo(RecoveryWorkStore.MAX_READY_MEMBERS);
    }

    @Test
    void convergeExpiryCompensationCancelsParkWorkAndDoesNotRepeatResume() {
        this.properties.getHitl().setFrontendToolTimeout(Duration.ofSeconds(1));
        InMemoryRunStore runStore = new InMemoryRunStore(true);
        ResumeService resumeService = mock(ResumeService.class);
        AtomicInteger resumeCalls = new AtomicInteger();
        String runId = "converge-cancel-park-" + UUID.randomUUID();
        String callId = "call-" + runId;
        seedSuspended(runStore, runId);
        seedExpiredFrontend(runStore, runId, callId);
        when(resumeService.resume(anyString())).thenAnswer(invocation -> {
            resumeCalls.incrementAndGet();
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", runId, "resumed", true));
        });
        ConfirmGate gate = confirmGate(runStore, resumeService);
        TenantUser identity = new TenantUser(TENANT, USER);
        long now = System.currentTimeMillis();
        assertThat(this.queue.offer(identity, runId,
                RecoveryChain.parkExpiry(callId, "navigate_to", 1, now - 100, 0, 0)).isAccepted()).isTrue();

        assertThat(runStore.pendingsLenient(runId)).hasSize(1);
        assertThat(runStore.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(runStore.pending(runId, callId).getExpiresAt()).isLessThanOrEqualTo(System.currentTimeMillis());
        assertThat(runStore.pending(runId, callId).getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(gate.suspendWaitSeconds(runStore.pending(runId, callId))).isNotNull();
        int converged = gate.convergeExpiredParkedFrontend(runId);

        assertThat(converged).isEqualTo(1);
        assertThat(runStore.pending(runId, callId).getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(resumeCalls.get()).as("converge 成功补偿 resume 一次").isEqualTo(1);
        assertThat(this.redis.opsForHash().hasKey(this.store.payloadKey(TENANT, USER, runId), "park:" + callId))
                .as("成功后按 chainKey/业务代次取消 park work").isFalse();

        this.queue.scanOnce();
        this.queue.scanOnce();
        assertThat(resumeCalls.get()).as("共享 park work 不再重复补偿 resume").isEqualTo(1);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
    }

    @Test
    void parkEntryTimedOutCheckReadFailureRetriesInsteadOfCompleting() {
        InMemoryRunStore baseStore = new InMemoryRunStore(true);
        ResumeService resumeService = mock(ResumeService.class);
        String runId = "park-timeout-read-error-" + UUID.randomUUID();
        String callId = "call-" + runId;
        seedSuspended(baseStore, runId);
        seedExpiredFrontend(baseStore, runId, callId);
        PendingToolCall timedOut = baseStore.pending(runId, callId);
        timedOut.setStatus(PendingToolCall.TIMEOUT);
        baseStore.putPending(runId, timedOut);
        AtomicInteger resumeCalls = new AtomicInteger();
        when(resumeService.resume(anyString())).thenAnswer(invocation -> {
            resumeCalls.incrementAndGet();
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", runId, "resumed", true));
        });
        InMemoryRunStore spyStore = Mockito.spy(baseStore);
        AtomicInteger pendingReads = new AtomicInteger();
        Mockito.doAnswer(invocation -> {
            if (pendingReads.incrementAndGet() == 2) {
                throw new IllegalStateException("pending read down");
            }
            return invocation.callRealMethod();
        }).when(spyStore).pendingLenient(org.mockito.ArgumentMatchers.eq(runId),
                org.mockito.ArgumentMatchers.anyString());
        ConfirmGate gate = confirmGate(spyStore, resumeService);
        TenantUser identity = new TenantUser(TENANT, USER);
        String payloadKey = this.store.payloadKey(TENANT, USER, runId);
        String chainKey = "park:" + callId;
        long now = System.currentTimeMillis();
        assertThat(this.queue.offer(identity, runId,
                RecoveryChain.parkExpiry(callId, "navigate_to", 120, now - 100, 0, 0)).isAccepted()).isTrue();

        this.queue.scanOnce();

        assertThat(pendingReads.get()).isGreaterThanOrEqualTo(2);
        assertThat(resumeCalls.get()).as("isParkEntryTimedOut 读异常不得误 complete 跳过补偿").isZero();
        RecoveryChain retained = chainOf(runId, chainKey);
        assertThat(retained).isNotNull();
        assertThat(retained.attempt()).isEqualTo(1);
        assertThat(retained.park().retryAttempt()).isEqualTo(1);
        assertThat(this.redis.opsForHash().get(payloadKey, "confirm")).isNull();

        for (int tick = 0; tick < 4 && (resumeCalls.get() == 0 || this.redis.hasKey(payloadKey)); tick++) {
            forceDue(identity, runId, chainKey);
            forceDue(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY);
            this.queue.scanOnce();
        }

        assertThat(resumeCalls.get()).as("读恢复后仍能补偿派发 resume").isEqualTo(1);
        assertThat(runStorePending(spyStore, runId, callId)).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(this.redis.hasKey(payloadKey)).isFalse();
    }

    private static String runStorePending(InMemoryRunStore runStore, String runId, String callId) {
        return runStore.pendingLenient(runId, callId).getStatus();
    }

    private static final List<Duration> DELAYS = new CopyOnWriteArrayList<>();
    private static final List<Runnable> TASKS = new CopyOnWriteArrayList<>();

    private static TestRecoveryWorkQueue.Scheduler recordingScheduler() {
        DELAYS.clear();
        TASKS.clear();
        return (task, delay) -> {
            DELAYS.add(delay);
            TASKS.add(task);
            return () -> {
            };
        };
    }

    private static List<Duration> recordedDelays() {
        return DELAYS;
    }

    private static void runNextRecorded(int expectedIndex) {
        while (TASKS.size() <= expectedIndex) {
            try {
                Thread.sleep(10L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
        }
        TASKS.get(expectedIndex).run();
    }

    @Test
    void notifyTakeoverRebuildsSubscriptionFromClaimAndLostRemovesOnlyExactKey() {
        TestRecoveryWorkQueue queue = new TestRecoveryWorkQueue(recordingScheduler());
        SimpleBus bus1 = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        ResumeNotifyListener listener1 = new ResumeNotifyListener(bus1, truth, trigger);
        listener1.setRecoveryWorkQueue(queue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "notify-takeover-" + UUID.randomUUID();
        assertThat(listener1.isRegistered(identity, runId, "inst-a", 7L)).isTrue();
        assertThat(listener1.isRegistered(identity, runId, "inst-a", 8L)).isTrue();
        assertThat(listener1.activeRegistrations()).isEqualTo(2);
        assertThat(TASKS).hasSize(2);

        SimpleBus bus2 = new SimpleBus();
        ResumeNotifyListener listener2 = new ResumeNotifyListener(bus2, truth, trigger);
        listener2.setRecoveryWorkQueue(queue);
        // 接管实例没有本地 registration：claim 边界按 payload 重建 epoch=7 的精确订阅
        Runnable task7 = TASKS.get(0);
        task7.run();
        assertThat(listener2.activeRegistrations()).as("claim boundary rebuilds registration").isEqualTo(1);
        assertThat(bus2.activeSubscriptions(identity, runId)).isEqualTo(1);
        assertThat(trigger.calls).isEmpty();

        truth.leaseByEpoch.put(7L, ResumeNotifyTruth.LeaseState.LOST);
        Runnable next7 = TASKS.get(TASKS.size() - 1);
        next7.run();
        assertThat(queue.chain(identity, runId, RecoveryChain.notifyChainKey("inst-a", 7L))).isNull();
        assertThat(queue.chain(identity, runId, RecoveryChain.notifyChainKey("inst-a", 8L))).isNotNull();
        assertThat(listener2.activeRegistrations()).isZero();
        assertThat(bus2.activeSubscriptions(identity, runId)).isZero();
        assertThat(bus2.closeCalls.get()).isEqualTo(1);
        assertThat(bus1.activeSubscriptions(identity, runId)).as("另一实例本地句柄不被旧实例退订影响")
                .isEqualTo(2);
        listener1.shutdown();
        listener2.shutdown();
    }

    @Test
    void notifyCallbackWithSharedQueueOnlyOffersAndDoesNotSubmitImmediateTrigger() {
        TestRecoveryWorkQueue queue = new TestRecoveryWorkQueue(recordingScheduler());
        SimpleBus bus = new SimpleBus();
        SimpleTruth truth = new SimpleTruth();
        SimpleTrigger trigger = new SimpleTrigger();
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        listener.setRecoveryWorkQueue(queue);
        TenantUser identity = new TenantUser(TENANT, USER);
        String runId = "notify-offer-" + UUID.randomUUID();
        assertThat(listener.isRegistered(identity, runId, "inst-a", 5L)).isTrue();
        bus.deliver(identity, runId, runId);
        assertThat(trigger.calls).as("Bus 回调只做 offer，不向 aiResumeTrigger 二次提交").isEmpty();
        RecoveryChain chain = queue.chain(identity, runId, RecoveryChain.notifyChainKey("inst-a", 5L));
        assertThat(chain).isNotNull();
        assertThat(chain.notifyState().triggerResume()).isTrue();
        assertThat(chain.dueAtMs()).isLessThanOrEqualTo(System.currentTimeMillis() + 100L);
        listener.shutdown();
    }

    private static final class VerifyFailingStore extends RecoveryWorkStore {

        private volatile boolean failVerify;
        private volatile int failOnCall = -1;
        private final AtomicInteger verifyCalls = new AtomicInteger();

        private VerifyFailingStore(StringRedisTemplate redis) {
            super(redis);
        }

        @Override
        public boolean isClaimVerified(TenantUser identity, String runId, String owner, long epoch, String chainKey,
                                   long businessGeneration, long expectedRevision) {
            int call = this.verifyCalls.incrementAndGet();
            if (this.failVerify || call == this.failOnCall) {
                throw new AiStateUnavailableException("verify read down",
                        new IllegalStateException("redis verify read down"));
            }
            return super.isClaimVerified(identity, runId, owner, epoch, chainKey, businessGeneration, expectedRevision);
        }

    }

    private static final class OfferRejectingStore extends RecoveryWorkStore {

        private volatile boolean rejectOffers;

        private OfferRejectingStore(StringRedisTemplate redis) {
            super(redis);
        }

        @Override
        public ReadyReserveResult reserveReady(TenantUser identity, String runId, long score) {
            if (this.rejectOffers) {
                return ReadyReserveResult.full();
            }
            return super.reserveReady(identity, runId, score);
        }

    }

    private static final class InProgressOfferStore extends RecoveryWorkStore {

        private int guardCalls;
        private long lastNowMs;

        private InProgressOfferStore(StringRedisTemplate redis) {
            super(redis);
        }

        @Override
        public OfferStoreResult offerChain(long tenantId, long userId, String runId, RecoveryChain chain,
                                           boolean onlyIfAbsent, boolean guardActiveClaim, long nowMs) {
            if (guardActiveClaim) {
                this.guardCalls++;
                this.lastNowMs = nowMs;
                return new OfferStoreResult(OfferStatus.IN_PROGRESS, 0L, 0L, "", 0L);
            }
            return super.offerChain(tenantId, userId, runId, chain, onlyIfAbsent, guardActiveClaim, nowMs);
        }

    }

    private static final class SimpleBus implements ResumeNotifyBus {

        private final Map<String, List<Subscription>> subs = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, List<Consumer<String>>> callbacks = new java.util.concurrent.ConcurrentHashMap<>();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private final AtomicInteger subscribeCalls = new AtomicInteger();
        private volatile String lastRunId;

        @Override
        public void publish(TenantUser identity, String runId) {
        }

        void deliver(TenantUser identity, String runId, String payload) {
            String key = identity.tenantId() + ":" + identity.userId() + ":" + runId;
            for (Consumer<String> callback : List.copyOf(this.callbacks.getOrDefault(key, List.of()))) {
                callback.accept(payload);
            }
        }

        @Override
        public Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
            this.lastRunId = runId;
            this.subscribeCalls.incrementAndGet();
            String key = identity.tenantId() + ":" + identity.userId() + ":" + runId;
            List<Consumer<String>> list = this.callbacks.computeIfAbsent(key, k -> new ArrayList<>());
            list.add(onNotify);
            Subscription sub = new Subscription() {
                private volatile boolean closed;

                @Override
                public void close() {
                    this.closed = true;
                    closeCalls.incrementAndGet();
                    list.remove(onNotify);
                }

                @Override
                public boolean isClosed() {
                    return this.closed;
                }
            };
            this.subs.computeIfAbsent(key, k -> new ArrayList<>()).add(sub);
            return sub;
        }

        int activeSubscriptions(TenantUser identity, String runId) {
            String key = identity.tenantId() + ":" + identity.userId() + ":" + runId;
            return this.subs.getOrDefault(key, List.of()).stream().filter(s -> !s.isClosed()).toList().size();
        }

    }

    private static final class SimpleTruth implements ResumeNotifyTruth {

        private volatile LeaseState lease = LeaseState.HELD;
        private boolean ready = true;
        private volatile Runnable onVerify;
        private final Map<Long, LeaseState> leaseByEpoch = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public LeaseState verifyLease(TenantUser identity, String runId, String owner, long epoch) {
            Runnable hook = this.onVerify;
            if (hook != null) {
                hook.run();
            }
            return leaseByEpoch.getOrDefault(epoch, lease);
        }

        @Override
        public boolean isResumeReady(TenantUser identity, String runId) {
            return ready;
        }

    }

    private static final class SimpleTrigger implements ResumeNotifyTrigger {

        private final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public void triggerResume(String runId, boolean woke, boolean fromNotify) {
            this.calls.add(runId + ":" + woke + ":" + fromNotify);
        }

    }

}
