package com.example.configmgr.ai.gate;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d 轨道 D：ConfirmGate 唯一 continuation 入口对池拒绝、CLAIM_HELD、UNAVAILABLE
 * 必须有界重试且结局可观测。
 *
 * <p>不使用 RecoveryCoordinatorExecuteTest；直接驱动 ConfirmGate 的派发入口，
 * 以现有 RetryScheduler 接缝观察重试次数与日志结局。
 */
class ConfirmGateContinuationRetryTest {

    private static final String CONVERSATION = "conv-d-continuation";

    private static final String RUN_ID = "conv-d-continuation.00000000-0000-3000-8000-000000000003";

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);

    private final AtomicInteger coordinatorCalls = new AtomicInteger();

    private final AtomicInteger scheduledRetries = new AtomicInteger();

    private final AtomicInteger executorAttempts = new AtomicInteger();

    private final ConfirmGate.RetryScheduler retryScheduler = (task, delay) -> {
        scheduledRetries.incrementAndGet();
        if (scheduledRetries.get() <= 4) {
            task.run();
        }
        return () -> {
        };
    };

    private final Executor directExecutor = Runnable::run;

    private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
            mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
            this.directExecutor, null, this.retryScheduler);

    private final Logger logger = (Logger) LoggerFactory.getLogger(ConfirmGate.class);

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(CONVERSATION);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        ReflectionTestUtils.setField(this.gate, "recoveryCoordinator", this.coordinator);
        this.logs.start();
        this.logger.addAppender(this.logs);
    }

    @AfterEach
    void tearDown() {
        this.logger.detachAppender(this.logs);
        this.logs.stop();
        this.identity.close();
    }

    @Test
    void terminalRunIsNotDispatched() {
        RunSnapshot done = new RunSnapshot();
        done.setRunId(RUN_ID);
        done.setSessionId(CONVERSATION);
        done.setTenantId(1L);
        done.setUserId(101L);
        done.setStatus(RunSnapshot.DONE);
        when(this.store.get(RUN_ID)).thenReturn(done);

        dispatch();

        verify(this.coordinator, never()).executeContinuation(any(), any(), any(), any());
        assertThat(this.coordinatorCalls).as("终态不得派发 continuation").hasValue(0);
        assertThat(this.scheduledRetries).as("终态不得排重试").hasValue(0);
    }

    @Test
    void claimHeldIsRetriedBoundedAndObservable() {
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    this.coordinatorCalls.incrementAndGet();
                    return RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID);
                });

        dispatch();

        assertThat(this.coordinatorCalls.get()).as("CLAIM_HELD 必须触发有界重试").isBetween(2, 3);
        assertThat(this.scheduledRetries.get()).isPositive();
        assertObservable("CLAIM_HELD");
    }

    @Test
    void unavailableIsRetriedBoundedAndObservable() {
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    this.coordinatorCalls.incrementAndGet();
                    return RecoveryExecutionResult.of("UNAVAILABLE", "WRITE_GATE_REJECTED", CONVERSATION, RUN_ID);
                });

        dispatch();

        assertThat(this.coordinatorCalls.get()).as("UNAVAILABLE 必须触发有界重试").isBetween(2, 3);
        assertThat(this.scheduledRetries.get()).isPositive();
        assertObservable("UNAVAILABLE");
    }

    @Test
    void poolRejectionIsRetriedBoundedAndObservable() {
        Executor rejectingThenRunning = task -> {
            if (this.executorAttempts.getAndIncrement() == 0) {
                throw new RejectedExecutionException("pool saturated");
            }
            task.run();
        };
        ConfirmGate retryingGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                rejectingThenRunning, null, this.retryScheduler);
        ReflectionTestUtils.setField(retryingGate, "recoveryCoordinator", this.coordinator);
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    this.coordinatorCalls.incrementAndGet();
                    return RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID);
                });

        ReflectionTestUtils.invokeMethod(retryingGate, "continueViaRecovery", RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);

        assertThat(this.coordinatorCalls.get()).as("池拒绝必须重派发，不得只记 WARN 吞掉唯一 continuation")
                .isBetween(2, 3);
        assertThat(this.scheduledRetries.get()).isPositive();
        assertObservable("CLAIM_HELD");
    }

    @Test
    void scheduledRetryFromOldDispatchIsInvalidAfterNewExternalDispatch() {
        List<Runnable> scheduled = new ArrayList<>();
        ConfirmGate.RetryScheduler manualScheduler = (task, delay) -> {
            scheduled.add(task);
            return () -> {
            };
        };
        ConfirmGate retryGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                this.directExecutor, null, manualScheduler);
        ReflectionTestUtils.setField(retryGate, "recoveryCoordinator", this.coordinator);
        AtomicInteger calls = new AtomicInteger();
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> calls.incrementAndGet() == 1
                        ? RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID)
                        : new RecoveryExecutionResult("DISPATCHED", null, CONVERSATION, RUN_ID, null, null, null));

        dispatchVia(retryGate);
        assertThat(scheduled).as("d1 的 CLAIM_HELD 必须排一次重试").hasSize(1);
        assertThat(this.pendingOf(retryGate)).as("d1 保留待触发").containsKey(this.key());

        dispatchVia(retryGate);
        assertThat(calls).as("外部新触发必须安装 d2").hasValue(2);
        String secondDispatchId = this.dispatchIdOf(retryGate);

        scheduled.get(0).run();

        assertThat(calls).as("旧定时重试不得再驱动").hasValue(2);
        assertThat(this.pendingOf(retryGate)).as("旧定时重试不得写 pending").doesNotContainKey(this.key());
        assertThat(this.dispatchIdOf(retryGate)).as("d2 仍是当前代次").isEqualTo(secondDispatchId);
    }

    @Test
    void claimHeldScheduledRetryUsesFreshDispatchAndIgnoresOldCompletion() {
        List<Runnable> scheduled = new ArrayList<>();
        ConfirmGate retryGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                this.directExecutor, null, (task, delay) -> {
                    scheduled.add(task);
                    return () -> {
                    };
                });
        ReflectionTestUtils.setField(retryGate, "recoveryCoordinator", this.coordinator);
        List<String> seenDispatchIds = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    seenDispatchIds.add(invocation.getArgument(3));
                    return calls.incrementAndGet() == 1
                            ? RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID)
                            : new RecoveryExecutionResult("DISPATCHED", null, CONVERSATION, RUN_ID, null, null,
                                    null);
                });

        dispatchVia(retryGate);
        assertThat(seenDispatchIds).hasSize(1);
        assertThat(scheduled).hasSize(1);
        String first = seenDispatchIds.get(0);
        assertThat(this.latestIdOf(retryGate)).isEqualTo(first);

        scheduled.get(0).run();

        assertThat(seenDispatchIds).hasSize(2);
        String second = seenDispatchIds.get(1);
        assertThat(second).as("CLAIM_HELD 的 scheduled retry 必须生成新代次").isNotEqualTo(first);
        assertThat(this.dispatchIdOf(retryGate)).as("新 inflight 为新一代").isEqualTo(second);
        assertThat(this.latestIdOf(retryGate)).isEqualTo(second);

        retryGate.onDriveCompleted(CONVERSATION, RUN_ID, 1L, 101L,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, first, "CONTINUED");

        assertThat(this.dispatchIdOf(retryGate)).as("旧 dispatch 迟到完成不得匹配新 inflight").isEqualTo(second);
        assertThat(this.latestIdOf(retryGate)).isEqualTo(second);
    }

    @Test
    void poolRejectionScheduledRetryUsesFreshDispatchAndIgnoresOldCompletion() {
        AtomicInteger submitAttempts = new AtomicInteger();
        Executor rejectingThenRunning = task -> {
            if (submitAttempts.getAndIncrement() == 0) {
                throw new RejectedExecutionException("pool saturated");
            }
            task.run();
        };
        List<Runnable> scheduled = new ArrayList<>();
        ConfirmGate retryGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                rejectingThenRunning, null, (task, delay) -> {
                    scheduled.add(task);
                    return () -> {
                    };
                });
        ReflectionTestUtils.setField(retryGate, "recoveryCoordinator", this.coordinator);
        List<String> seenDispatchIds = new ArrayList<>();
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    seenDispatchIds.add(invocation.getArgument(3));
                    return new RecoveryExecutionResult("DISPATCHED", null, CONVERSATION, RUN_ID, null, null, null);
                });

        dispatchVia(retryGate);
        assertThat(seenDispatchIds).as("首次提交被池拒绝，未进入 executeContinuation").isEmpty();
        assertThat(scheduled).hasSize(1);
        String first = this.latestIdOf(retryGate);
        assertThat(first).isNotBlank();

        scheduled.get(0).run();

        assertThat(seenDispatchIds).hasSize(1);
        String second = seenDispatchIds.get(0);
        assertThat(second).as("POOL_REJECTED 的 scheduled retry 必须生成新代次").isNotEqualTo(first);
        assertThat(this.dispatchIdOf(retryGate)).as("新 inflight 为新一代").isEqualTo(second);
        assertThat(this.latestIdOf(retryGate)).isEqualTo(second);

        retryGate.onDriveCompleted(CONVERSATION, RUN_ID, 1L, 101L,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, first, "CONTINUED");

        assertThat(this.dispatchIdOf(retryGate)).as("旧 dispatch 迟到完成不得匹配新 inflight").isEqualTo(second);
        assertThat(this.latestIdOf(retryGate)).isEqualTo(second);
    }

    @Test
    void schedulingFailureOfSupersededPlanKeepsNewDispatchBudget() throws Exception {
        CountDownLatch d1Scheduling = new CountDownLatch(1);
        CountDownLatch releaseD1 = new CountDownLatch(1);
        AtomicInteger scheduleCalls = new AtomicInteger();
        ConfirmGate.RetryScheduler blockingThenFailing = (task, delay) -> {
            if (scheduleCalls.getAndIncrement() == 0) {
                d1Scheduling.countDown();
                await(releaseD1);
            }
            throw new IllegalStateException("scheduler down");
        };
        ConfirmGate retryGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                this.directExecutor, null, blockingThenFailing);
        ReflectionTestUtils.setField(retryGate, "recoveryCoordinator", this.coordinator);
        AtomicInteger calls = new AtomicInteger();
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> calls.incrementAndGet() == 1
                        ? RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID)
                        : new RecoveryExecutionResult("DISPATCHED", null, CONVERSATION, RUN_ID, null, null, null));

        Thread d1 = new Thread(() -> dispatchVia(retryGate));
        d1.start();
        assertThat(d1Scheduling.await(5, TimeUnit.SECONDS))
                .as("d1 必须在 scheduler 调用处暂停").isTrue();

        dispatchVia(retryGate);
        String d2DispatchId = this.dispatchIdOf(retryGate);
        AtomicInteger d2Budget = retriesOf(retryGate).get(this.key());
        assertThat(d2Budget).as("d2 复用同一预算对象").isNotNull();
        assertThat(d2Budget).hasValue(2);

        releaseD1.countDown();
        d1.join(5_000);

        assertThat(retriesOf(retryGate)).as("d1 排期失败不得删除 d2 的预算").containsKey(this.key());
        assertThat(retriesOf(retryGate).get(this.key())).isSameAs(d2Budget);
        assertThat(d2Budget).hasValue(2);
        assertThat(this.dispatchIdOf(retryGate)).as("d2 dispatchId 不受旧计划影响").isEqualTo(d2DispatchId);
        assertThat(this.pendingOf(retryGate)).as("旧计划不得写 pending").doesNotContainKey(this.key());
        assertThat(calls).hasValue(2);
    }

    @Test
    void exhaustedSupersededPlanKeepsNewDispatchBudgetAndPending() throws Exception {
        List<Runnable> scheduled = new ArrayList<>();
        ConfirmGate.RetryScheduler manualScheduler = (task, delay) -> {
            scheduled.add(task);
            return () -> {
            };
        };
        ConfirmGate retryGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                this.directExecutor, null, manualScheduler);
        ReflectionTestUtils.setField(retryGate, "recoveryCoordinator", this.coordinator);
        AtomicReference<String> firstDispatchId = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    if (calls.incrementAndGet() == 1) {
                        firstDispatchId.set(invocation.getArgument(3));
                        return RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID);
                    }
                    return new RecoveryExecutionResult("DISPATCHED", null, CONVERSATION, RUN_ID, null, null, null);
                });

        dispatchVia(retryGate);
        AtomicInteger sharedBudget = retriesOf(retryGate).get(this.key());
        assertThat(sharedBudget).hasValue(1);

        dispatchVia(retryGate);
        String d2DispatchId = this.dispatchIdOf(retryGate);
        assertThat(retriesOf(retryGate).get(this.key())).isSameAs(sharedBudget);
        assertThat(sharedBudget).hasValue(2);

        Object stalePlan = retryPlan(sharedBudget, firstDispatchId.get(), "CLAIM_HELD", 3);
        ReflectionTestUtils.invokeMethod(retryGate, "scheduleContinuationRetry", stalePlan);

        assertThat(retriesOf(retryGate)).as("旧计划耗尽不得删除 d2 的预算").containsKey(this.key());
        assertThat(retriesOf(retryGate).get(this.key())).isSameAs(sharedBudget);
        assertThat(sharedBudget).hasValue(2);
        assertThat(this.dispatchIdOf(retryGate)).as("d2 dispatchId 不受旧计划影响").isEqualTo(d2DispatchId);
        assertThat(this.pendingOf(retryGate)).as("旧计划不得写 pending").doesNotContainKey(this.key());
    }

    private Object retryPlan(AtomicInteger attempts, String dispatchId, String outcome, int attempt) throws Exception {
        Class<?> retryPlanType = Class.forName("com.example.configmgr.ai.gate.ConfirmGate$RetryPlan");
        var constructor = retryPlanType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(this.coordinator, CONVERSATION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, new TenantUser(1L, 101L), attempts,
                this.key(), dispatchId, outcome, attempt);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while controlling the interleaving", ex);
        }
    }

    private String key() {
        return LocalRunKey.of(1L, 101L, RUN_ID);
    }

    @SuppressWarnings("unchecked")
    private Map<String, ?> pendingOf(ConfirmGate gate) {
        return (Map<String, ?>) ReflectionTestUtils.getField(gate, "pendingContinuations");
    }

    @SuppressWarnings("unchecked")
    private String latestIdOf(ConfirmGate gate) {
        Map<String, String> latest = (Map<String, String>) ReflectionTestUtils.getField(gate,
                "latestDispatchIds");
        return latest.get(this.key());
    }

    @SuppressWarnings("unchecked")
    private String dispatchIdOf(ConfirmGate gate) {
        Map<String, Object> inflight = (Map<String, Object>) ReflectionTestUtils.getField(gate,
                "inflightContinuations");
        Object info = inflight.get(this.key());
        return (String) ReflectionTestUtils.invokeMethod(info, "dispatchId");
    }

    private void dispatch() {
        ReflectionTestUtils.invokeMethod(this.gate, "continueViaRecovery", RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
    }

    @Test
    void exhaustedRetryBudgetIsClearedAndNextExternalTriggerGetsIndependentBudget() {
        List<Runnable> pending = new ArrayList<>();
        ConfirmGate.RetryScheduler manualScheduler = (task, delay) -> {
            pending.add(task);
            return () -> {
            };
        };
        ConfirmGate retryingGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                this.directExecutor, null, manualScheduler);
        ReflectionTestUtils.setField(retryingGate, "recoveryCoordinator", this.coordinator);
        when(this.coordinator.executeContinuation(eq(CONVERSATION), eq(RUN_ID), any(), any()))
                .thenAnswer(invocation -> {
                    this.coordinatorCalls.incrementAndGet();
                    return RecoveryExecutionResult.of("CLAIM_HELD", null, CONVERSATION, RUN_ID);
                });

        dispatchVia(retryingGate);
        assertThat(pending).hasSize(1);
        pending.get(0).run();
        assertThat(pending).hasSize(2);
        pending.get(1).run();
        assertThat(pending).as("第 3 次耗尽后不得再排期").hasSize(2);
        assertThat(this.coordinatorCalls.get()).isEqualTo(3);
        assertThat(retriesOf(retryingGate)).as("耗尽后必须按 retryKey+attempts 精确移除").isEmpty();

        dispatchVia(retryingGate);
        assertThat(pending).as("新的外部结算触发必须获得独立预算").hasSize(3);
        pending.get(2).run();
        pending.get(3).run();
        assertThat(this.coordinatorCalls.get()).isEqualTo(6);
        assertThat(retriesOf(retryingGate)).as("第二周期耗尽后同样清理").isEmpty();
    }

    private void dispatchVia(ConfirmGate gate) {
        ReflectionTestUtils.invokeMethod(gate, "continueViaRecovery", RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, AtomicInteger> retriesOf(ConfirmGate gate) {
        return (Map<String, AtomicInteger>) ReflectionTestUtils.getField(gate, "dispatchRetries");
    }

    private void assertObservable(String outcome) {
        assertThat(this.logs.list)
                .as("continuation 结局必须可观测且带 runId")
                .anyMatch(event -> event.getFormattedMessage().contains(outcome)
                        && event.getFormattedMessage().contains(RUN_ID));
    }
}
