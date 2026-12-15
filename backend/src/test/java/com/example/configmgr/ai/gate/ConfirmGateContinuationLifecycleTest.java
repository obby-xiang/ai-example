package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d Important2（新设计）：DISPATCHED 只保留 inflight；真实完成回调在 cleanup 后按最新状态排空；
 * async 末次失败保留 pending，下一次外部触发获得新预算。禁止定时轮询。
 */
class ConfirmGateContinuationLifecycleTest {

    private static final String CID = "1001";
    private static final String RUN_ID = "1001.00000000-0000-4000-8000-000000000001";
    private static final String KEY = com.example.configmgr.ai.tenant.LocalRunKey.of(1L, 101L, RUN_ID);

    private final RunStore store = mock(RunStore.class);
    private final RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);

    @Test
    void runningSecondCardDrainsAfterDriveCompletionWithoutScheduledPolling() {
        AtomicReference<RunSnapshot> current = new AtomicReference<>(snapshot(RunSnapshot.SUSPENDED));
        when(this.store.get(RUN_ID)).thenAnswer(invocation -> current.get());
        when(this.store.isWritePermitted(anyString(), any(ClaimToken.class), anyString())).thenReturn(true);
        ClaimCoordinator claims = mock(ClaimCoordinator.class);
        ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));
        when(claims.tryClaim(any())).thenReturn(Optional.of(token));
        when(claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        RunRegistry registry = mock(RunRegistry.class);
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        ResilientChatService chat = mock(ResilientChatService.class, invocation -> {
            String method = invocation.getMethod().getName();
            if ("buildProjection".equals(method)) {
                return new ModelProjection("", List.of(), List.of());
            }
            if ("emitterFor".equals(method)) {
                return emitter;
            }
            if ("driveResumed".equals(method)) {
                throw new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_CONFIRM);
            }
            return null;
        });
        List<Runnable> drives = new ArrayList<>();
        RecoveryCoordinator real = new RecoveryCoordinator(mock(ConversationFactStore.class), this.store,
                new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW, claims,
                mock(SpToolCallingManager.class), chat);
        real.setDriveExecutor(drives::add);
        real.setRunRegistry(registry);
        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", real);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        assertThat(inflight(gate)).containsKey(KEY);
        assertThat(drives).hasSize(1);
        String firstDispatchId = dispatchId(gate, KEY);

        current.set(snapshot(RunSnapshot.RUNNING));
        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        assertThat(pending(gate)).containsKey(KEY);
        assertThat(drives).as("RUNNING 期间不得轮询或提前派发第二卡").hasSize(1);

        current.set(snapshot(RunSnapshot.SUSPENDED));
        drives.getFirst().run();

        InOrder ordered = inOrder(this.store, registry, claims);
        ordered.verify(this.store).clearExecutionContext(RUN_ID, token);
        ordered.verify(registry).close(RUN_ID);
        ordered.verify(claims).release(CID, token);

        assertThat(pending(gate)).as("真实完成回调在 cleanup 后排空第二卡").doesNotContainKey(KEY);
        assertThat(drives).as("第二卡经真实 executeContinuation 再次派发").hasSize(2);
        assertThat(dispatchId(gate, KEY)).isNotEqualTo(firstDispatchId);
    }

    @Test
    void outerSuspendedInnerRunningKeepsOriginalDispatchAndDrainsAfterCleanup() {
        AtomicReference<RunSnapshot> current = new AtomicReference<>(snapshot(RunSnapshot.SUSPENDED));
        AtomicBoolean armed = new AtomicBoolean();
        AtomicInteger armedReads = new AtomicInteger();
        when(this.store.get(RUN_ID)).thenAnswer(invocation -> {
            if (!armed.get()) {
                return current.get();
            }
            return armedReads.incrementAndGet() == 1 ? current.get() : snapshot(RunSnapshot.RUNNING);
        });
        when(this.store.isWritePermitted(anyString(), any(ClaimToken.class), anyString())).thenReturn(true);
        ClaimCoordinator claims = mock(ClaimCoordinator.class);
        ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));
        when(claims.tryClaim(any())).thenReturn(Optional.of(token));
        when(claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        RunRegistry registry = mock(RunRegistry.class);
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        ResilientChatService chat = mock(ResilientChatService.class, invocation -> {
            String method = invocation.getMethod().getName();
            if ("buildProjection".equals(method)) {
                return new ModelProjection("", List.of(), List.of());
            }
            if ("emitterFor".equals(method)) {
                return emitter;
            }
            if ("driveResumed".equals(method)) {
                throw new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_CONFIRM);
            }
            return null;
        });
        List<Runnable> drives = new ArrayList<>();
        RecoveryCoordinator real = new RecoveryCoordinator(mock(ConversationFactStore.class), this.store,
                new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW, claims,
                mock(SpToolCallingManager.class), chat);
        real.setDriveExecutor(drives::add);
        real.setRunRegistry(registry);
        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", real);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        assertThat(drives).hasSize(1);
        String firstDispatchId = dispatchId(gate, KEY);

        armed.set(true);
        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        armed.set(false);

        assertThat(inflight(gate)).as("已有 inflight 时第二卡不得覆盖第一代派发").containsKey(KEY);
        assertThat(dispatchId(gate, KEY)).isEqualTo(firstDispatchId);
        assertThat(retries(gate).get(KEY)).as("合并到已有 inflight 不得虚增 attempts").hasValue(1);
        assertThat(pending(gate)).as("第二卡只保留待触发").containsKey(KEY);

        current.set(snapshot(RunSnapshot.SUSPENDED));
        drives.getFirst().run();

        InOrder ordered = inOrder(this.store, registry, claims);
        ordered.verify(this.store).clearExecutionContext(RUN_ID, token);
        ordered.verify(registry).close(RUN_ID);
        ordered.verify(claims).release(CID, token);

        assertThat(pending(gate)).as("原 dispatchId 回调在 cleanup 后必须有效并排空第二卡").doesNotContainKey(KEY);
        assertThat(drives).as("第二卡在 cleanup 后重新派发").hasSize(2);
        assertThat(dispatchId(gate, KEY)).isNotEqualTo(firstDispatchId);
    }

    @Test
    void innerNotSuspendedDefersTriggerInsteadOfSettling() {
        AtomicInteger reads = new AtomicInteger();
        when(this.store.get(RUN_ID)).thenAnswer(invocation ->
                reads.incrementAndGet() == 1 ? snapshot(RunSnapshot.SUSPENDED) : snapshot(RunSnapshot.RUNNING));
        when(this.store.isWritePermitted(anyString(), any(ClaimToken.class), anyString())).thenReturn(true);
        ClaimCoordinator claims = mock(ClaimCoordinator.class);
        ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));
        when(claims.tryClaim(any())).thenReturn(Optional.of(token));
        when(claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        List<Runnable> drives = new ArrayList<>();
        RecoveryCoordinator real = new RecoveryCoordinator(mock(ConversationFactStore.class), this.store,
                new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW, claims,
                mock(SpToolCallingManager.class), mock(ResilientChatService.class));
        real.setDriveExecutor(drives::add);
        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", real);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);

        assertThat(drives).as("内层未受理不得排 drive").isEmpty();
        assertThat(pending(gate)).as("内层 NOT_SUSPENDED 必须 deferred").containsKey(KEY);
        assertThat(retries(gate)).as("deferred 必须保留重试上下文").containsKey(KEY);
    }

    @Test
    void notSuspendedCompletionRetainsTriggerAndNextExternalDispatchDrainsIt() {
        when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        when(this.coordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
                .thenReturn(new RecoveryExecutionResult("DISPATCHED", null, CID, RUN_ID, null, null, null));
        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", this.coordinator);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String dispatchId = dispatchId(gate);
        assertThat(pending(gate)).doesNotContainKey(KEY);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                dispatchId, "NOT_SUSPENDED");

        assertThat(inflight(gate)).doesNotContainKey(KEY);
        assertThat(pending(gate)).as("真实完成回调 NOT_SUSPENDED 必须保留待触发").containsKey(KEY);
        assertThat(String.valueOf(pending(gate).get(KEY))).contains("NOT_SUSPENDED");
        assertThat(retries(gate)).as("deferred 必须保留重试上下文").containsKey(KEY);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);

        assertThat(pending(gate)).as("下一次外部触发有界排空").doesNotContainKey(KEY);
        assertThat(inflight(gate)).containsKey(KEY);
        verify(this.coordinator, times(2)).executeContinuation(anyString(), anyString(), any(), anyString());
    }

    @Test
    void asyncUnavailableRetainsBudgetAndRetriesReuseOriginalDispatch() {
        when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        List<Runnable> scheduled = new ArrayList<>();
        List<String> seenDispatchIds = new ArrayList<>();
        ConfirmGate gate = gate((task, delay) -> {
            scheduled.add(task);
            return () -> {
            };
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", this.coordinator);
        doAnswer(invocation -> {
            seenDispatchIds.add(invocation.getArgument(3));
            return RecoveryExecutionResult.of("DISPATCHED", null, CID, RUN_ID);
        }).when(this.coordinator).executeContinuation(anyString(), anyString(), any(), anyString());

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String key = LocalRunKey.of(1L, 101L, RUN_ID);
        AtomicInteger budget = retries(gate).get(key);
        assertThat(budget).isNotNull();
        String original = dispatchId(gate);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                original, "UNAVAILABLE");

        assertThat(retries(gate)).as("UNKNOWN 保留原预算引用").containsEntry(key, budget);
        assertThat(pending(gate)).as("UNAVAILABLE 必须保留待触发").containsKey(key);
        assertThat(String.valueOf(pending(gate).get(key))).contains("UNAVAILABLE");
        assertThat(scheduled).as("UNAVAILABLE 后安排有界补写重试").hasSize(1);

        doAnswer(invocation -> {
            seenDispatchIds.add(invocation.getArgument(3));
            return RecoveryExecutionResult.of("CLAIM_HELD", null, CID, RUN_ID);
        }).when(this.coordinator).executeContinuation(anyString(), anyString(), any(), anyString());
        scheduled.get(0).run();
        assertThat(scheduled).hasSize(2);
        scheduled.get(1).run();

        assertThat(scheduled).as("有界重试最多到第 3 次，不再排第 4 次").hasSize(2);
        assertThat(seenDispatchIds).hasSize(3);
        assertThat(seenDispatchIds.get(0)).as("初始派发").isEqualTo(original);
        assertThat(seenDispatchIds.get(1)).as("UNKNOWN 重试沿用原 dispatch").isEqualTo(original);
        assertThat(seenDispatchIds.get(2)).as("CLAIM_HELD 后续重试进入新代次").isNotEqualTo(original);
        assertThat(retries(gate)).as("耗尽后清理重试预算").doesNotContainKey(key);
        assertThat(pending(gate)).as("耗尽后仍保留 UNKNOWN 触发").containsKey(key);
    }

    @Test
    void unavailableExternalTriggerReusesOriginalDispatch() {
        when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        List<String> seenDispatchIds = new ArrayList<>();
        when(this.coordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
                .thenAnswer(invocation -> {
                    seenDispatchIds.add(invocation.getArgument(3));
                    return RecoveryExecutionResult.of("DISPATCHED", null, CID, RUN_ID);
                });
        ConfirmGate gate = gate((task, delay) -> () -> {
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", this.coordinator);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId(gate, KEY);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                original, "UNAVAILABLE");
        assertThat(pending(gate)).containsKey(KEY);
        assertThat(String.valueOf(pending(gate).get(KEY))).contains("UNAVAILABLE");

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);

        assertThat(seenDispatchIds).as("UNKNOWN 外部触发沿用原 dispatch").containsExactly(original, original);
        assertThat(dispatchId(gate, KEY)).isEqualTo(original);
        assertThat(pending(gate)).doesNotContainKey(KEY);
    }

    @Test
    void asyncDispatchedDriveFailureRetainsPendingForNextTrigger() {
        when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        when(this.store.isWritePermitted(anyString(), any(ClaimToken.class), anyString())).thenReturn(true);
        ClaimCoordinator claims = mock(ClaimCoordinator.class);
        ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));
        when(claims.tryClaim(any())).thenReturn(Optional.of(token));
        when(claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        List<Runnable> drives = new ArrayList<>();
        List<Runnable> retries = new ArrayList<>();
        RecoveryCoordinator real = new RecoveryCoordinator(mock(ConversationFactStore.class), this.store,
                new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW, claims,
                mock(SpToolCallingManager.class), mock(com.example.configmgr.ai.run.ResilientChatService.class));
        real.setDriveExecutor(task -> drives.add(task));
        ConfirmGate gate = gate((task, delay) -> {
            retries.add(task);
            return () -> {
            };
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", real);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);

        assertThat(inflight(gate)).containsKey(KEY);
        assertThat(drives).hasSize(1);
        String original = dispatchId(gate);
        drives.getFirst().run();

        assertThat(inflight(gate)).doesNotContainKey(KEY);
        assertThat(pending(gate)).containsKey(KEY);
        assertThat(String.valueOf(pending(gate).get(KEY))).contains("UNAVAILABLE");
        assertThat(retries).as("UNAVAILABLE 后安排有界补写重试").hasSize(1);

        retries.get(0).run();

        assertThat(inflight(gate)).containsKey(KEY);
        assertThat(dispatchId(gate)).as("有界重试沿用原 dispatch").isEqualTo(original);
        assertThat(drives).hasSize(2);
        verify(claims, times(2)).tryClaim(any());
    }

    @Test
    void foreignIdentityCompletionDoesNotDeleteOrDrainOtherIdentityState() {
        RunSnapshot suspendedB = snapshot(RunSnapshot.SUSPENDED);
        suspendedB.setTenantId(2L);
        suspendedB.setUserId(202L);
        RunSnapshot runningB = snapshot(RunSnapshot.RUNNING);
        runningB.setTenantId(2L);
        runningB.setUserId(202L);
        AtomicReference<RunSnapshot> current = new AtomicReference<>(suspendedB);
        when(this.store.get(RUN_ID)).thenAnswer(invocation -> current.get());
        when(this.coordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
                .thenReturn(new RecoveryExecutionResult("DISPATCHED", null, CID, RUN_ID, null, null, null));
        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", this.coordinator);
        String keyB = LocalRunKey.of(2L, 202L, RUN_ID);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String dispatchIdB = dispatchId(gate, keyB);
        current.set(runningB);
        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        current.set(suspendedB);
        assertThat(inflight(gate)).containsKey(keyB);
        assertThat(pending(gate)).containsKey(keyB);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                "foreign-dispatch", "CONTINUED");

        assertThat(inflight(gate)).as("异身份回调不得删除 B 的 inflight").containsKey(keyB);
        assertThat(pending(gate)).as("异身份回调不得排空 B 的 pending").containsKey(keyB);

        gate.onDriveCompleted(CID, RUN_ID, 2L, 202L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                dispatchIdB, "CONTINUED");

        assertThat(pending(gate)).as("有效回调排空 pending").doesNotContainKey(keyB);
        assertThat(dispatchId(gate, keyB)).as("排空后按新代次重新派发").isNotEqualTo(dispatchIdB);
    }

    @Test
    void lateCompletionFromPreviousDispatchKeepsNewGenerationState() {
        AtomicReference<RunSnapshot> current = new AtomicReference<>(snapshot(RunSnapshot.SUSPENDED));
        when(this.store.get(RUN_ID)).thenAnswer(invocation -> current.get());
        when(this.coordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
                .thenReturn(new RecoveryExecutionResult("DISPATCHED", null, CID, RUN_ID, null, null, null));
        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", this.coordinator);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String firstDispatchId = dispatchId(gate, KEY);

        current.set(snapshot(RunSnapshot.RUNNING));
        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        current.set(snapshot(RunSnapshot.SUSPENDED));
        assertThat(pending(gate)).containsKey(KEY);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                firstDispatchId, "CONTINUED");
        String secondDispatchId = dispatchId(gate, KEY);
        assertThat(secondDispatchId).as("第一代完成后按新代次派发第二卡").isNotEqualTo(firstDispatchId);
        assertThat(pending(gate)).doesNotContainKey(KEY);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                firstDispatchId, "CONTINUED");

        assertThat(dispatchId(gate, KEY)).as("旧代次回调不得删除新一代 inflight").isEqualTo(secondDispatchId);
        assertThat(pending(gate)).as("旧代次回调不得排空新一代 pending").doesNotContainKey(KEY);

        gate.onDriveCompleted(CID, RUN_ID, 1L, 101L, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                secondDispatchId, "CONTINUED");

        assertThat(inflight(gate)).as("有效回调收口新一代 inflight").doesNotContainKey(KEY);
    }

    @Test
    void oldSettleCannotRemoveNewGenerationBudgetInstalledInsideTheTransition() throws Exception {
        AtomicReference<RunSnapshot> current = new AtomicReference<>(snapshot(RunSnapshot.SUSPENDED));
        when(this.store.get(RUN_ID)).thenAnswer(invocation -> current.get());
        when(this.coordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
                .thenReturn(new RecoveryExecutionResult("DISPATCHED", null, CID, RUN_ID, null, null, null));

        CountDownLatch oldSettleAtBudgetRemoval = new CountDownLatch(1);
        CountDownLatch releaseOldSettle = new CountDownLatch(1);
        AtomicBoolean latched = new AtomicBoolean();
        Map<String, AtomicInteger> gatedRetries = new ConcurrentHashMap<>() {
            @Override
            public boolean remove(Object key, Object value) {
                awaitOldSettle(key);
                return super.remove(key, value);
            }

            @Override
            public AtomicInteger remove(Object key) {
                awaitOldSettle(key);
                return super.remove(key);
            }

            private void awaitOldSettle(Object key) {
                if (KEY.equals(key) && latched.compareAndSet(false, true)) {
                    oldSettleAtBudgetRemoval.countDown();
                    await(releaseOldSettle);
                }
            }
        };

        ConfirmGate gate = gate((task, delay) -> {
            throw new AssertionError("continuation must not schedule a timer");
        });
        ReflectionTestUtils.setField(gate, "dispatchRetries", gatedRetries);
        ReflectionTestUtils.setField(gate, "recoveryCoordinator", this.coordinator);

        gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String firstDispatchId = dispatchId(gate, KEY);

        Thread completion = new Thread(() -> gate.onDriveCompleted(CID, RUN_ID, 1L, 101L,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, firstDispatchId, "CONTINUED"));
        completion.start();
        assertThat(oldSettleAtBudgetRemoval.await(5, TimeUnit.SECONDS))
                .as("d1 必须到达 settle 的预算清理点").isTrue();

        CountDownLatch d2Done = new CountDownLatch(1);
        Thread d2 = new Thread(() -> {
            try {
                gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
            } finally {
                d2Done.countDown();
            }
        });
        d2.start();
        d2Done.await(1, TimeUnit.SECONDS);

        releaseOldSettle.countDown();
        completion.join(5_000);
        d2.join(5_000);

        assertThat(inflight(gate)).as("d2 必须是当前有效代次").containsKey(KEY);
        assertThat(dispatchId(gate, KEY)).as("d2 的 dispatchId 必须不同于 d1").isNotEqualTo(firstDispatchId);
        assertThat(retries(gate)).as("d1 不得删除 d2 的预算").containsKey(KEY);
        assertThat(retries(gate).get(KEY)).as("d2 的预算必须从 1 开始，不得被 d1 改写").hasValue(1);
        assertThat(pending(gate)).as("d1 不得为 d2 制造或删除 pending").doesNotContainKey(KEY);
        verify(this.coordinator, times(2)).executeContinuation(anyString(), anyString(), any(), anyString());
    }

    @Test
    void completionCallbackRunsAfterClaimAndRunLeaseAreCleaned() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            LifecycleAuthority local = newLifecycleAuthority(false);

            RecoveryExecutionResult result = local.coordinator().executeContinuation(CID, RUN_ID,
                    RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a");

            assertThat(result.outcome()).isEqualTo("DISPATCHED");
            verify(local.runs(), times(1)).acquireRunLease(RUN_ID);
            assertThat(local.memory().heldRunEpoch(RUN_ID)).isPositive();
            assertThat(local.runs().claimFor(RUN_ID)).isNotNull();
            assertThat(local.renewScheduler().activeCount()).isPositive();
            assertThat(local.drives()).hasSize(1);

            local.drives().getFirst().run();

            assertThat(local.notifiedOutcome()).isEqualTo("CONTINUED");
            assertThat(local.cleanedAtNotify()).as("完成回调必须发生在 execution context/claim/lease/续租清理之后").isTrue();
            assertThat(local.driveCalls()).hasValue(1);
            assertThat(local.memory().heldRunEpoch(RUN_ID)).isZero();
            assertThat(local.renewScheduler().activeCount()).isZero();
            assertThat(local.runs().claimFor(RUN_ID)).isNull();
            assertThat(local.leaseFake().redis.opsForValue().get(ClaimCoordinator.claimKey(CID))).isNull();
        }
    }

    @Test
    void executorRejectionCleansClaimContextRunLeaseAndRenewal() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            LifecycleAuthority local = newLifecycleAuthority(true);

            RecoveryExecutionResult result = local.coordinator().executeContinuation(CID, RUN_ID,
                    RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a");

            assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
            assertThat(result.code()).isEqualTo("DRIVE_EXECUTOR_UNAVAILABLE");
            verify(local.runs(), times(1)).acquireRunLease(RUN_ID);
            assertThat(local.drives()).isEmpty();
            assertThat(local.driveCalls()).hasValue(0);
            assertThat(local.notifiedOutcome()).isNull();
            assertThat(local.memory().heldRunEpoch(RUN_ID)).isZero();
            assertThat(local.renewScheduler().activeCount()).isZero();
            assertThat(local.runs().claimFor(RUN_ID)).isNull();
            assertThat(local.leaseFake().redis.opsForValue().get(ClaimCoordinator.claimKey(CID))).isNull();
        }
    }

    private LifecycleAuthority newLifecycleAuthority(boolean rejectExecutor) {
        FakeLeaseRedis leaseFake = new FakeLeaseRedis();
        AiProperties properties = new AiProperties();
        FakeRenewScheduler renewScheduler = new FakeRenewScheduler();
        LeaseService leases = new LeaseService(leaseFake.redis, properties, renewScheduler, "inst-life");
        InMemoryRunStore memory = new InMemoryRunStore();
        memory.useLeaseFacility(leases);
        RunSnapshot snapshot = memory.seedRun(RUN_ID, CID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setTurnId("turn-1");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        memory.save(snapshot);
        RunStore runs = spy(memory);
        ConversationFactStore facts = mock(ConversationFactStore.class);
        when(facts.ownerAccess(CID)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        ClaimCoordinator claims = new ClaimCoordinator(leases, facts, System::currentTimeMillis);
        List<Runnable> drives = new ArrayList<>();
        List<String> outcomes = new ArrayList<>();
        AtomicReference<String> notified = new AtomicReference<>();
        AtomicBoolean cleaned = new AtomicBoolean();
        AtomicInteger driveCalls = new AtomicInteger();
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        ResilientChatService chat = mock(ResilientChatService.class, invocation -> {
            String method = invocation.getMethod().getName();
            if ("buildProjection".equals(method)) {
                return new ModelProjection("", List.of(), List.of());
            }
            if ("emitterFor".equals(method)) {
                return emitter;
            }
            if ("driveResumed".equals(method)) {
                driveCalls.incrementAndGet();
                return null;
            }
            return null;
        });
        RecoveryCoordinator coordinator = new RecoveryCoordinator(facts, runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, claims, mock(SpToolCallingManager.class), chat);
        if (rejectExecutor) {
            coordinator.setDriveExecutor(task -> {
                throw new RejectedExecutionException("saturated");
            });
        } else {
            coordinator.setDriveExecutor(drives::add);
        }
        coordinator.setDriveCompletionListener((conversationId, runId, tenantId, userId, cause, dispatchId,
                                                      outcome) -> {
            notified.set(outcome);
            cleaned.set(runs.claimFor(RUN_ID) == null
                    && renewScheduler.activeCount() == 0
                    && memory.heldRunEpoch(RUN_ID) == 0L
                    && leaseFake.redis.opsForValue().get(ClaimCoordinator.claimKey(CID)) == null);
            outcomes.add(outcome);
        });
        return new LifecycleAuthority(leaseFake, renewScheduler, memory, runs, coordinator, drives, outcomes,
                notified, cleaned, driveCalls);
    }

    private record LifecycleAuthority(FakeLeaseRedis leaseFake, FakeRenewScheduler renewScheduler,
                                      InMemoryRunStore memory, RunStore runs, RecoveryCoordinator coordinator,
                                      List<Runnable> drives, List<String> outcomes,
                                      AtomicReference<String> notified, AtomicBoolean cleaned,
                                      AtomicInteger driveCalls) {

        String notifiedOutcome() {
            return this.notified.get();
        }

        boolean cleanedAtNotify() {
            return this.cleaned.get();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while controlling the interleaving", ex);
        }
    }

    private ConfirmGate gate(ConfirmGate.RetryScheduler scheduler) {
        return new ConfirmGate(this.store, mock(RunRegistry.class), new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(),
                Runnable::run, null, scheduler);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ?> pending(ConfirmGate gate) {
        return (Map<String, ?>) ReflectionTestUtils.getField(gate, "pendingContinuations");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ?> inflight(ConfirmGate gate) {
        return (Map<String, ?>) ReflectionTestUtils.getField(gate, "inflightContinuations");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, AtomicInteger> retries(ConfirmGate gate) {
        return (Map<String, AtomicInteger>) ReflectionTestUtils.getField(gate, "dispatchRetries");
    }

    private static String dispatchId(ConfirmGate gate) {
        return dispatchId(gate, KEY);
    }

    private static String dispatchId(ConfirmGate gate, String key) {
        Object info = inflight(gate).get(key);
        return (String) ReflectionTestUtils.invokeMethod(info, "dispatchId");
    }

    private static RunSnapshot snapshot(String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(CID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(status);
        snapshot.setTurnId("turn-1");
        return snapshot;
    }
}
