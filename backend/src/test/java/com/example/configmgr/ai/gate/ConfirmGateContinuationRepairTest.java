package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ConfirmGate 交错：真实协调器 consume 失败产生 UNKNOWN 后，pending/原 dispatch 保留；
 * 有界重试与外部触发都沿用原 dispatch 进入只补写路径；REPAIRED 后才收口，模型调用不增加。
 */
class ConfirmGateContinuationRepairTest {

    private static final String SESSION = "s-gate-repair";

    private static final String RUN_ID = TestRunIds.of(SESSION, "gate-repair");

    private static final String KEY = LocalRunKey.of(1L, 101L, RUN_ID);

    private final InMemoryRunStore memory = new InMemoryRunStore();

    private final RunStore runs = spy(this.memory);

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));

    private final AtomicInteger driveCalls = new AtomicInteger();

    private final List<Runnable> drives = new ArrayList<>();

    private final List<Runnable> retries = new ArrayList<>();

    private volatile boolean driveThrows;

    private volatile boolean parkFirstDrive;

    private ConfirmGate gate;

    private RequestContextUtils.SafeCloseable scope;

    @BeforeEach
    void setUp() {
        this.scope = RequestContextUtils.useContext(1L, 101L);
        RunSnapshot snapshot = this.memory.seedRun(RUN_ID, SESSION);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setTurnId("turn-1");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.memory.save(snapshot);
        when(this.facts.ownerAccess(SESSION)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
        when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        doReturn(true).when(this.runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());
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
                int call = this.driveCalls.incrementAndGet();
                if (this.driveThrows) {
                    throw new IllegalStateException("drive unavailable");
                }
                if (this.parkFirstDrive && call == 1) {
                    throw new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_FRONTEND);
                }
                return null;
            }
            return null;
        });
        RecoveryCoordinator coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, mock(SpToolCallingManager.class), chat);
        coordinator.setDriveExecutor(this.drives::add);
        this.gate = new ConfirmGate(this.runs, mock(RunRegistry.class), new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(), Runnable::run, null,
                (task, delay) -> {
                    this.retries.add(task);
                    return () -> {
                    };
                });
        ReflectionTestUtils.setField(this.gate, "recoveryCoordinator", coordinator);
    }

    @AfterEach
    void tearDown() {
        if (this.scope != null) {
            this.scope.close();
        }
    }

    @Test
    void unknownRetainedWithOriginalDispatchUntilRepairedClearsState() {
        seedFrontend("call-a");
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), anyString(), anyLong());

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        assertThat(this.drives).hasSize(1);
        this.drives.get(0).run();

        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(pending()).containsKey(KEY);
        assertThat(String.valueOf(pending().get(KEY))).contains("CONSUME_UNAVAILABLE");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationDrivenId()).isEqualTo(original);
        assertThat(this.retries).hasSize(1);
        assertThat(retries()).containsKey(KEY);
        assertThat(latest()).containsEntry(KEY, original);
        assertThat(inflight()).doesNotContainKey(KEY);

        this.retries.get(0).run();
        assertThat(this.drives).hasSize(2);
        assertThat(dispatchId()).as("有界重试沿用原 dispatch").isEqualTo(original);
        assertThat(latest()).as("补写成功前代次仍绑定原 dispatch").containsEntry(KEY, original);
        assertThat(inflight()).containsKey(KEY);

        this.drives.get(1).run();
        assertThat(pending()).isEmpty();
        assertThat(retries()).isEmpty();
        assertThat(latest()).doesNotContainKey(KEY);
        assertThat(inflight()).doesNotContainKey(KEY);
        assertThat(this.driveCalls.get()).as("补写不增加模型调用").isEqualTo(1);
        assertThat(this.retries).hasSize(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo(original);
    }

    @Test
    void retryRepairFailureKeepsUnknownUntilExhausted() {
        seedFrontend("call-a");
        doReturn(false).when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), anyString(), anyLong());

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        this.drives.get(0).run();
        assertThat(this.retries).hasSize(1);

        this.retries.get(0).run();
        this.drives.get(1).run();
        assertThat(pending()).as("补写失败仍保留 UNKNOWN").containsKey(KEY);
        assertThat(latest()).containsEntry(KEY, original);
        assertThat(this.retries).hasSize(2);

        this.retries.get(1).run();
        this.drives.get(2).run();

        assertThat(pending()).as("耗尽后仍保留 UNKNOWN，不被 settled 清除").containsKey(KEY);
        assertThat(String.valueOf(pending().get(KEY))).contains("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).as("补写重试不调用模型").isEqualTo(1);
        assertThat(this.retries).hasSize(2);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isNull();
    }

    @Test
    void externalTriggerReusesOriginalDispatchAndOldRetryCannotTouchNewState() {
        seedFrontend("call-a");
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), anyString(), anyLong());

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        this.drives.get(0).run();
        assertThat(this.retries).hasSize(1);

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        assertThat(this.drives).hasSize(2);
        assertThat(dispatchId()).as("外部触发复用 pending 原 dispatch").isEqualTo(original);
        assertThat(latest()).containsEntry(KEY, original);

        this.retries.get(0).run();
        assertThat(inflight()).as("旧定时任务不得删除新 inflight").containsKey(KEY);
        assertThat(dispatchId()).isEqualTo(original);
        assertThat(this.retries).hasSize(1);

        this.drives.get(1).run();
        assertThat(pending()).isEmpty();
        assertThat(latest()).doesNotContainKey(KEY);
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo(original);
    }

    @Test
    void partialConsumeFailureRepairsOnlyIncompleteThroughGate() {
        seedFrontend("call-a");
        seedFrontend("call-b");
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-b"), anyString(), anyLong());

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        this.drives.get(0).run();
        assertThat(String.valueOf(pending().get(KEY))).contains("CONSUME_UNAVAILABLE");
        assertThat(this.retries).hasSize(1);

        this.retries.get(0).run();
        this.drives.get(1).run();

        assertThat(pending()).isEmpty();
        assertThat(latest()).doesNotContainKey(KEY);
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isEqualTo(original);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-b").getContinuationConsumedId()).isEqualTo(original);
        verify(this.runs, times(1)).consumeContinuation(eq(RUN_ID), eq("call-a"), eq(original), anyLong());
        verify(this.runs, times(2)).consumeContinuation(eq(RUN_ID), eq("call-b"), eq(original), anyLong());
    }

    @Test
    void driveFailureUnknownIsNeverRepairedConsumedOrRedrivenByRetries() {
        seedFrontend("call-a");
        this.driveThrows = true;

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        assertThat(this.drives).hasSize(1);
        this.drives.get(0).run();

        assertThat(this.driveCalls.get()).as("drive 本身有界重试两次后报告 UNAVAILABLE").isEqualTo(2);
        assertThat(pending()).as("drive UNKNOWN 必须保留待触发").containsKey(KEY);
        assertThat(String.valueOf(pending().get(KEY))).contains("UNAVAILABLE")
                .doesNotContain("CONSUME_UNAVAILABLE");
        assertThat(latest()).containsEntry(KEY, original);
        assertThat(inflight()).doesNotContainKey(KEY);
        assertThat(this.retries).hasSize(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").hasContinuationStarted()).isTrue();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationDrivenId()).isNull();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isNull();

        this.retries.get(0).run();
        assertThat(this.drives).hasSize(2);
        assertThat(dispatchId()).as("UNKNOWN 重试沿用原 dispatch").isEqualTo(original);
        this.drives.get(1).run();

        assertThat(this.driveCalls.get()).as("drive UNKNOWN 后不得重复模型调用").isEqualTo(2);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .as("drive 未 CONTINUED/PARKED 时不得补写 consumed").isNull();
        assertThat(pending()).as("drive UNKNOWN 不得被 REPAIRED settled 清除").containsKey(KEY);
        assertThat(String.valueOf(pending().get(KEY))).contains("UNAVAILABLE")
                .doesNotContain("CONSUME_UNAVAILABLE");
        assertThat(inflight()).doesNotContainKey(KEY);
        assertThat(this.retries).as("补写任务失败继续有界重试").hasSize(2);

        this.retries.get(1).run();
        this.drives.get(2).run();

        assertThat(this.driveCalls.get()).as("耗尽后模型仍不重复调用").isEqualTo(2);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isNull();
        assertThat(pending()).as("耗尽后仍保留 UNKNOWN").containsKey(KEY);
        assertThat(this.retries).as("耗尽后不再排期").hasSize(2);
        assertThat(latest()).doesNotContainKey(KEY);
    }

    @Test
    void parkedConsumeFailureRepairsAfterExplicitConsumeFailureOutcome() {
        seedFrontend("call-a");
        this.parkFirstDrive = true;
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), anyString(), anyLong());

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        this.drives.get(0).run();

        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(String.valueOf(pending().get(KEY))).as("PARKED 后 consume 失败须标记 CONSUME_UNAVAILABLE")
                .contains("CONSUME_UNAVAILABLE");
        assertThat(latest()).containsEntry(KEY, original);
        assertThat(this.retries).hasSize(1);

        this.retries.get(0).run();
        assertThat(this.drives).hasSize(2);
        assertThat(dispatchId()).isEqualTo(original);
        this.drives.get(1).run();

        assertThat(this.driveCalls.get()).as("补写不增加模型调用").isEqualTo(1);
        assertThat(pending()).isEmpty();
        assertThat(retries()).isEmpty();
        assertThat(latest()).doesNotContainKey(KEY);
        assertThat(inflight()).doesNotContainKey(KEY);
        assertThat(this.retries).hasSize(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo(original);
    }

    @Test
    void repairedCompletionKeepsNewPendingAndInstallsFreshCycleDispatch() throws Exception {
        seedFrontend("call-a");
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), anyString(), anyLong());

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        String original = dispatchId();
        this.drives.get(0).run();
        assertThat(this.retries).hasSize(1);

        this.retries.get(0).run();
        assertThat(this.drives).hasSize(2);
        assertThat(dispatchId()).isEqualTo(original);

        this.gate.continueViaRecovery(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT);
        assertThat(pending()).as("REPAIRED inflight 期间新触发保存在 pending").containsKey(KEY);
        assertThat(this.drives).as("合并到 inflight 不立即新派发").hasSize(2);

        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean armed = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (armed.compareAndSet(true, false)) {
                paused.countDown();
                await(release);
            }
            return this.memory.get((String) invocation.getArgument(0));
        }).when(this.runs).get(RUN_ID);

        Thread callback = new Thread(() -> this.drives.get(1).run());
        callback.start();
        assertThat(paused.await(5, TimeUnit.SECONDS)).as("REPAIRED 完成回调必须暂停在权威 run 复核处").isTrue();
        assertThat(pending()).as("暂停期间新 pending 仍存在").containsKey(KEY);

        release.countDown();
        callback.join(5_000L);

        assertThat(pending()).as("REPAIRED 完成不得丢弃新触发").isEmpty();
        assertThat(inflight()).as("REPAIRED 完成后须安装新周期 dispatch").containsKey(KEY);
        String nextDispatchId = dispatchId();
        assertThat(nextDispatchId).as("新周期必须是新代次").isNotEqualTo(original);
        assertThat(latest()).containsEntry(KEY, nextDispatchId);
        assertThat(retries()).containsKey(KEY);
        assertThat(((AtomicInteger) retries().get(KEY)).get())
                .as("新周期 attempts 从 1 开始").isEqualTo(1);
        assertThat(this.drives).as("新周期 dispatch 已提交异步任务").hasSize(3);

        seedFrontend("call-new");
        this.drives.get(2).run();

        assertThat(this.driveCalls.get()).as("旧条目不重驱，新条目驱动一次").isEqualTo(2);
        assertThat(pending()).isEmpty();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo(original);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").getContinuationConsumedId())
                .isEqualTo(nextDispatchId);
    }

    @Test
    void recoverContinuationPreferredDispatchRepairsCrossProcessWithoutModel() {
        seedRepairable("call-a", "dispatch-dead");

        this.gate.recoverContinuation(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                "dispatch-dead");

        assertThat(this.drives).hasSize(1);
        assertThat(dispatchId()).as("跨进程 repair 复用持久 driven dispatchId").isEqualTo("dispatch-dead");
        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).as("只补写 consumed，不调用模型").isZero();
        assertThat(pending()).isEmpty();
        assertThat(inflight()).doesNotContainKey(KEY);
        assertThat(latest()).doesNotContainKey(KEY);
        PendingToolCall after = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(after.getContinuationDrivenId()).isEqualTo("dispatch-dead");
        assertThat(after.getContinuationConsumedId()).isEqualTo("dispatch-dead");
    }

    @Test
    void recoverContinuationBlankPreferredDrivesFreshResultOnce() {
        seedFrontend("call-a");

        this.gate.recoverContinuation(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "   ");

        String dispatch = dispatchId();
        assertThat(dispatch).isNotBlank();
        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(pending()).isEmpty();
        PendingToolCall after = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(after.getContinuationId()).isEqualTo(dispatch);
        assertThat(after.getContinuationStartedId()).isEqualTo(dispatch);
        assertThat(after.getContinuationDrivenId()).isEqualTo(dispatch);
        assertThat(after.getContinuationConsumedId()).isEqualTo(dispatch);
    }

    @Test
    void recoverContinuationWhileRunningRetainsPreferredDispatch() {
        seedFrontend("call-a");
        RunSnapshot running = this.memory.get(RUN_ID);
        running.setStatus(RunSnapshot.RUNNING);
        this.memory.save(running);

        this.gate.recoverContinuation(RUN_ID, RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT,
                "dispatch-preferred");

        assertThat(this.drives).isEmpty();
        Object stored = pending().get(KEY);
        assertThat(stored).isNotNull();
        assertThat((String) ReflectionTestUtils.invokeMethod(stored, "dispatchId"))
                .isEqualTo("dispatch-preferred");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while controlling the interleaving", ex);
        }
    }

    private void seedFrontend(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("generative_form");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setArguments("{}");
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        this.memory.putPending(RUN_ID, pending);
    }

    private void seedRepairable(String toolCallId, String dispatchId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("generative_form");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setArguments("{}");
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId(dispatchId);
        pending.setContinuationAtMs(System.currentTimeMillis());
        pending.setContinuationStartedId(dispatchId);
        pending.setContinuationStartedAtMs(System.currentTimeMillis());
        pending.setContinuationDrivenId(dispatchId);
        this.memory.putPending(RUN_ID, pending);
    }

    private String dispatchId() {
        Object info = inflight().get(KEY);
        return info == null ? null : (String) ReflectionTestUtils.invokeMethod(info, "dispatchId");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> pending() {
        return (Map<String, Object>) ReflectionTestUtils.getField(this.gate, "pendingContinuations");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> inflight() {
        return (Map<String, Object>) ReflectionTestUtils.getField(this.gate, "inflightContinuations");
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> latest() {
        return (Map<String, String>) ReflectionTestUtils.getField(this.gate, "latestDispatchIds");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> retries() {
        return (Map<String, Object>) ReflectionTestUtils.getField(this.gate, "dispatchRetries");
    }
}
