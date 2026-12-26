package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.recovery.ClaimToken;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.recovery.RunClaimResult;
import com.example.configmgr.ai.recovery.TestRecoveryWorkQueue;
import com.example.configmgr.ai.recovery.TransitionOutcome;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 本进程外部续跑触发按 run 单飞：活跃 Cycle 不被第二次外部触发替换，
 * 已耗尽/已本地结算/正在 ending 的收尾窗口语义保持不变。
 */
class ConfirmGateExternalCycleSingleFlightTest {

    private static final String RUN_ID = "run-single-flight";

    private static final String OTHER_RUN_ID = "run-single-flight-other";

    private static final String SESSION_ID = "s-single-flight";

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

    private final AiProperties properties = new AiProperties();

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);

    private final ResumeService resumeService = mock(ResumeService.class);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.properties.getPark().setEnabled(true);
        this.properties.getSse().setWriteTimeout(Duration.ofSeconds(3));
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(invocation ->
                (AutoCloseable) () -> {
                });
        when(this.provider.getIfAvailable()).thenReturn(this.resumeService);
        when(this.resumeService.resume(anyString())).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID, "resumed", true)));
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void secondExternalTriggerWhileFirstDispatchPendingReturnsInProgressWithoutReplacingCycleOrWork() throws Exception {
        CountingRecoveryWorkQueue queue = new CountingRecoveryWorkQueue();
        List<Runnable> workers = Collections.synchronizedList(new ArrayList<>());
        ConfirmGate gate = gate(queue, workers::add);
        seedSuspended(RUN_ID);

        ConfirmGate.ResumeTrigger first = gate.triggerResumeForParked(RUN_ID);

        assertThat(first.triggered()).isTrue();
        assertThat(first.outcome()).isEqualTo("SCHEDULED");
        assertThat(queue.offers.get()).as("第一触发只 offer 一次").isEqualTo(1);
        assertThat(queue.claims.get()).as("第一触发只 claim 一次").isEqualTo(1);
        assertThat(workers).as("第一触发只派发一个 worker").hasSize(1);
        Map<Object, Object> cycles = retryCycles(gate);
        assertThat(cycles).hasSize(1);
        Object cycleKey = cycles.keySet().iterator().next();
        Object firstCycle = cycles.get(cycleKey);
        Object firstGeneration = ReflectionTestUtils.getField(firstCycle, "generation");
        Object firstClaim = ReflectionTestUtils.getField(firstCycle, "claimToken");
        Runnable firstWorker = workers.get(0);
        RecoveryChain firstChain = queue.chain(IDENTITY, RUN_ID, RecoveryChain.CONFIRM_CHAIN_KEY);
        assertThat(firstChain).isNotNull();
        assertThat(firstClaim).isNotNull();

        ConfirmGate.ResumeTrigger second = gate.triggerResumeForParked(RUN_ID);

        assertThat(second.triggered()).as("活跃 Cycle 期间第二次触发不得再派发").isFalse();
        assertThat(second.outcome()).isEqualTo("IN_PROGRESS");
        assertThat(second.detail()).isEqualTo("已有续跑派发在处理中");
        assertThat(queue.offers.get()).as("第二触发不得再 offer").isEqualTo(1);
        assertThat(queue.claims.get()).as("第二触发不得再 claim").isEqualTo(1);
        assertThat(workers).as("第二触发不得增加 executor 任务").hasSize(1);
        assertThat(workers.get(0)).isSameAs(firstWorker);
        assertThat(retryCycles(gate)).containsEntry(cycleKey, firstCycle);
        assertThat(ReflectionTestUtils.getField(firstCycle, "generation")).isEqualTo(firstGeneration);
        assertThat(ReflectionTestUtils.getField(firstCycle, "claimToken")).isSameAs(firstClaim);
        assertThat(queue.chain(IDENTITY, RUN_ID, RecoveryChain.CONFIRM_CHAIN_KEY)).isSameAs(firstChain);

        firstWorker.run();

        assertThat(queue.handoffs.get()).as("第一触发 ACCEPTED 只 handoff 一次").isEqualTo(1);
        assertThat(queue.pendingChains()).as("handoff 后共享链已移除").isZero();
        assertThat(retryCycles(gate)).as("settleHandoff 后 Cycle 已清理").isEmpty();
        assertThat(queue.offers.get()).as("无额外 offer/retry").isEqualTo(1);
        assertThat(queue.claims.get()).as("无额外 claim").isEqualTo(1);
        assertThat(queue.retries.get()).as("ACCEPTED 不产生 retry").isZero();
        verify(this.resumeService, times(1)).resume(anyString());
    }

    @Test
    void exhaustedCycleBeforeEndingAllowsNewExternalTriggerToTakeOver() {
        List<Runnable> workers = Collections.synchronizedList(new ArrayList<>());
        ConfirmGate gate = gate(null, workers::add);
        seedSuspended(RUN_ID);

        ConfirmGate.ResumeTrigger first = gate.triggerResumeForParked(RUN_ID);
        assertThat(first.triggered()).isTrue();
        assertThat(workers).hasSize(1);
        Object firstCycle = retryCycles(gate).values().iterator().next();
        ReflectionTestUtils.setField(firstCycle, "exhausted", true);
        ReflectionTestUtils.setField(firstCycle, "ending", false);
        ReflectionTestUtils.setField(firstCycle, "localSettled", false);

        ConfirmGate.ResumeTrigger second = gate.triggerResumeForParked(RUN_ID);

        assertThat(second.triggered()).as("exhausted 收尾窗口不得被 IN_PROGRESS 误挡").isTrue();
        assertThat(second.outcome()).isEqualTo("SCHEDULED");
        assertThat(workers).hasSize(2);
        Object secondCycle = retryCycles(gate).values().iterator().next();
        assertThat(secondCycle).isNotSameAs(firstCycle);
        assertThat(ReflectionTestUtils.getField(secondCycle, "generation"))
                .isNotEqualTo(ReflectionTestUtils.getField(firstCycle, "generation"));
    }

    @Test
    void locallySettledCycleCanBeReplacedByNewExternalTrigger() {
        List<Runnable> workers = Collections.synchronizedList(new ArrayList<>());
        ConfirmGate gate = gate(null, workers::add);
        seedSuspended(RUN_ID);

        gate.triggerResumeForParked(RUN_ID);
        Object firstCycle = retryCycles(gate).values().iterator().next();
        ReflectionTestUtils.setField(firstCycle, "localSettled", true);
        ReflectionTestUtils.setField(firstCycle, "exhausted", false);
        ReflectionTestUtils.setField(firstCycle, "ending", false);

        ConfirmGate.ResumeTrigger second = gate.triggerResumeForParked(RUN_ID);

        assertThat(second.triggered()).isTrue();
        assertThat(second.outcome()).isEqualTo("SCHEDULED");
        assertThat(workers).hasSize(2);
        assertThat(retryCycles(gate).values().iterator().next()).isNotSameAs(firstCycle);
    }

    @Test
    void endingCycleStillWaitsBeforeNewTriggerCanReplaceIt() throws Exception {
        List<Runnable> workers = Collections.synchronizedList(new ArrayList<>());
        ConfirmGate gate = gate(null, workers::add);
        seedSuspended(RUN_ID);

        gate.triggerResumeForParked(RUN_ID);
        Object cycleKey = retryCycles(gate).keySet().iterator().next();
        Object firstCycle = retryCycles(gate).get(cycleKey);
        CountDownLatch endingDone = new CountDownLatch(1);
        ReflectionTestUtils.setField(firstCycle, "ending", true);
        ReflectionTestUtils.setField(firstCycle, "endingDone", endingDone);

        AtomicReference<ConfirmGate.ResumeTrigger> secondResult = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread external = new Thread(() -> {
            try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                secondResult.set(gate.triggerResumeForParked(RUN_ID));
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                done.countDown();
            }
        }, "single-flight-ending-wait");
        external.setDaemon(true);
        external.start();
        try {
            awaitWaiting(external);
            assertThat(done.await(100, TimeUnit.MILLISECONDS)).as("ending 中仍应等待而非 IN_PROGRESS").isFalse();
            assertThat(workers).hasSize(1);
        } finally {
            retryCycles(gate).remove(cycleKey);
            ReflectionTestUtils.setField(firstCycle, "ending", false);
            endingDone.countDown();
            external.join(5_000L);
        }

        assertThat(external.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(secondResult.get().triggered()).isTrue();
        assertThat(secondResult.get().outcome()).isEqualTo("SCHEDULED");
        assertThat(workers).hasSize(2);
        assertThat(retryCycles(gate).values().iterator().next()).isNotSameAs(firstCycle);
    }

    @Test
    void firstTriggerPoolSaturatedDoesNotLeaveStaleInProgressBlock() {
        AtomicInteger resumeCalls = new AtomicInteger();
        doAnswer(invocation -> resumeCalls.incrementAndGet() == 1
                ? new ResumeService.ResumeResult(ResumeService.Outcome.POOL_SATURATED,
                        Map.of("runId", RUN_ID, "resumed", false))
                : new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                        Map.of("runId", RUN_ID, "resumed", true)))
                .when(this.resumeService).resume(anyString());
        ConfirmGate gate = gate(null, Runnable::run);
        seedSuspended(RUN_ID);

        ConfirmGate.ResumeTrigger first = gate.triggerResumeForParked(RUN_ID);
        assertThat(first.triggered()).isTrue();
        assertThat(resumeCalls.get()).isEqualTo(1);

        ConfirmGate.ResumeTrigger second = gate.triggerResumeForParked(RUN_ID);

        assertThat(second.triggered()).as("第一触发非 ACCEPTED 已结算后不得返回 IN_PROGRESS").isTrue();
        assertThat(second.outcome()).isEqualTo("SCHEDULED");
        assertThat(resumeCalls.get()).isEqualTo(2);
    }

    @Test
    void differentRunIsNotBlockedByActiveCycleOnAnotherRun() {
        List<Runnable> workers = Collections.synchronizedList(new ArrayList<>());
        ConfirmGate gate = gate(null, workers::add);
        seedSuspended(RUN_ID);
        seedSuspended(OTHER_RUN_ID);

        ConfirmGate.ResumeTrigger first = gate.triggerResumeForParked(RUN_ID);
        ConfirmGate.ResumeTrigger other = gate.triggerResumeForParked(OTHER_RUN_ID);

        assertThat(first.triggered()).isTrue();
        assertThat(other.triggered()).isTrue();
        assertThat(other.outcome()).isEqualTo("SCHEDULED");
        assertThat(workers).hasSize(2);
        assertThat(retryCycles(gate)).hasSize(2);
    }

    @Test
    void concurrentExternalTriggersOnSameRunOnlyDispatchOne() throws Exception {
        CountingRecoveryWorkQueue queue = new CountingRecoveryWorkQueue();
        List<Runnable> workers = Collections.synchronizedList(new ArrayList<>());
        ConfirmGate gate = gate(queue, workers::add);
        seedSuspended(RUN_ID);
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<ConfirmGate.ResumeTrigger> results = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        List<Thread> workersThreads = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread thread = new Thread(() -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await(5, TimeUnit.SECONDS);
                    results.add(gate.triggerResumeForParked(RUN_ID));
                } catch (Throwable error) {
                    failures.add(error);
                } finally {
                    done.countDown();
                }
            }, "single-flight-concurrent-" + i);
            thread.setDaemon(true);
            workersThreads.add(thread);
            thread.start();
        }
        start.countDown();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        for (Thread thread : workersThreads) {
            thread.join(3_000L);
        }

        assertThat(failures).isEmpty();
        assertThat(results).hasSize(threads);
        assertThat(results.stream().filter(ConfirmGate.ResumeTrigger::triggered).count())
                .as("同 run 并发触发只能派发一个").isEqualTo(1L);
        assertThat(results.stream().filter(result -> "IN_PROGRESS".equals(result.outcome())).count())
                .isEqualTo(threads - 1L);
        assertThat(queue.offers.get()).isEqualTo(1);
        assertThat(queue.claims.get()).isEqualTo(1);
        assertThat(workers).hasSize(1);
        assertThat(retryCycles(gate)).hasSize(1);
    }

    @Test
    void externalConfirmOfferOnTestQueueReturnsInProgressOnlyWhileClaimActive() {
        CountingRecoveryWorkQueue queue = new CountingRecoveryWorkQueue();
        long now = System.currentTimeMillis();
        RecoveryChain initial = RecoveryChain.confirmRetry(now - 100, 0,
                new RecoveryChain.ConfirmRetryState("cycle-a", 11L, "NONE", 0, 0, null, null, false, false));
        assertThat(queue.offer(IDENTITY, RUN_ID, initial).isAccepted()).isTrue();
        RunClaimResult claim = queue.claimRun(IDENTITY, RUN_ID, "owner-a");
        assertThat(claim.isClaimed()).isTrue();
        RecoveryChain replacement = RecoveryChain.confirmRetry(now, 0,
                new RecoveryChain.ConfirmRetryState("cycle-b", 22L, "NONE", 0, 0, null, null, false, false));

        RecoveryOfferResult blocked = queue.offerExternalConfirmCycle(IDENTITY, RUN_ID, replacement);

        assertThat(blocked.status()).isEqualTo(RecoveryOfferResult.Status.IN_PROGRESS);
        assertThat(blocked.isAccepted()).isFalse();
        RecoveryChain retained = queue.chain(IDENTITY, RUN_ID, RecoveryChain.CONFIRM_CHAIN_KEY);
        assertThat(retained.businessGeneration()).isEqualTo(11L);
        assertThat(retained.confirm().cycleId()).isEqualTo("cycle-a");

        RecoveryOfferResult nonConfirm = queue.offerExternalConfirmCycle(IDENTITY, RUN_ID,
                RecoveryChain.parkExpiry("call-x", "navigate_to", 120, now + 60_000, 0, 0));
        assertThat(nonConfirm.status()).isEqualTo(RecoveryOfferResult.Status.REJECTED_INVALID);
        assertThat(queue.chain(IDENTITY, RUN_ID, "park:call-x")).isNull();

        assertThat(queue.isClaimReleased(claim.token())).isTrue();
        RecoveryOfferResult accepted = queue.offerExternalConfirmCycle(IDENTITY, RUN_ID, replacement);
        assertThat(accepted.status()).isEqualTo(RecoveryOfferResult.Status.OFFERED);
        RecoveryChain replaced = queue.chain(IDENTITY, RUN_ID, RecoveryChain.CONFIRM_CHAIN_KEY);
        assertThat(replaced.businessGeneration()).isEqualTo(22L);
        assertThat(replaced.confirm().cycleId()).isEqualTo("cycle-b");
    }

    private ConfirmGate gate(RecoveryWorkQueue queue, Executor executor) {
        return new ConfirmGate(this.store, TestRunRegistryFactory.create(this.store, null), this.properties,
                this.cancellations, new ToolActivityBeacon(), List.of(), this.provider, executor, null, queue);
    }

    private void seedSuspended(String runId) {
        RunSnapshot snapshot = this.store.seedRun(runId, "s-" + runId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.empty().toMap());
        this.store.save(snapshot);
    }

    @SuppressWarnings("unchecked")
    private Map<Object, Object> retryCycles(ConfirmGate gate) {
        return (Map<Object, Object>) ReflectionTestUtils.getField(gate, "dispatchRetries");
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.isAlive() && thread.getState() != Thread.State.WAITING
                && thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5L);
        }
        assertThat(thread.getState()).as("外部触发线程必须已进入等待 ending 的状态")
                .isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);
    }

    private static final class CountingRecoveryWorkQueue extends TestRecoveryWorkQueue {

        private final AtomicInteger offers = new AtomicInteger();

        private final AtomicInteger claims = new AtomicInteger();

        private final AtomicInteger handoffs = new AtomicInteger();

        private final AtomicInteger retries = new AtomicInteger();

        private CountingRecoveryWorkQueue() {
            super((TestRecoveryWorkQueue.Scheduler) null);
        }

        @Override
        public synchronized RecoveryOfferResult offer(TenantUser identity, String runId, RecoveryChain chain) {
            this.offers.incrementAndGet();
            return super.offer(identity, runId, chain);
        }

        @Override
        public synchronized RecoveryOfferResult offerExternalConfirmCycle(TenantUser identity, String runId,
                                                                          RecoveryChain chain) {
            this.offers.incrementAndGet();
            return super.offerExternalConfirmCycle(identity, runId, chain);
        }

        @Override
        public synchronized RunClaimResult claimRun(TenantUser identity, String runId, String owner) {
            this.claims.incrementAndGet();
            return super.claimRun(identity, runId, owner);
        }

        @Override
        public synchronized TransitionOutcome handoff(ClaimToken token, String chainKey, long businessGeneration,
                                                      long payloadRevision) {
            this.handoffs.incrementAndGet();
            return super.handoff(token, chainKey, businessGeneration, payloadRevision);
        }

        @Override
        public synchronized TransitionOutcome retry(ClaimToken token, RecoveryChain updatedChain) {
            this.retries.incrementAndGet();
            return super.retry(token, updatedChain);
        }

    }

}
