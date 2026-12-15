package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 协调器 continuation 认领门：外来 fresh 活跃认领与已消费条目不得驱动模型；
 * 旧 consumed 与新未消费并存时仍只续跑新条目。
 */
class RecoveryCoordinatorContinuationClaimTest {

    private static final String SESSION = "s-cont-claim";

    private static final String RUN_ID = TestRunIds.of(SESSION, "cont-claim");

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private final InMemoryRunStore memory = new InMemoryRunStore();

    private final RunStore runs = spy(this.memory);

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));

    private final AtomicInteger driveCalls = new AtomicInteger();

    private final List<Runnable> drives = new ArrayList<>();

    private final List<String> outcomes = new ArrayList<>();

    private volatile boolean parkFirstDrive;

    private ResilientChatService chat;

    private RecoveryCoordinator coordinator;

    private RequestContextUtils.SafeCloseable scope;

    @BeforeEach
    void setUp() {
        this.scope = RequestContextUtils.useContext(TENANT, USER);
        RunSnapshot snapshot = this.memory.seedRun(RUN_ID, SESSION);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setTurnId("turn-1");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.memory.save(snapshot);
        when(this.facts.ownerAccess(SESSION)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
        when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        doReturn(true).when(this.runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        this.chat = mock(ResilientChatService.class, invocation -> {
            String method = invocation.getMethod().getName();
            if ("buildProjection".equals(method)) {
                return new ModelProjection("", List.of(), List.of());
            }
            if ("emitterFor".equals(method)) {
                return emitter;
            }
            if ("driveResumed".equals(method)) {
                int call = this.driveCalls.incrementAndGet();
                if (this.parkFirstDrive && call == 1) {
                    throw new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_FRONTEND);
                }
                return null;
            }
            return null;
        });
        this.coordinator = buildCoordinator();
    }

    private RecoveryCoordinator buildCoordinator() {
        RecoveryCoordinator real = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, mock(SpToolCallingManager.class), this.chat);
        real.setDriveExecutor(this.drives::add);
        real.setDriveCompletionListener((conversationId, runId, tenantId, userId, cause, dispatchId, outcome) ->
                this.outcomes.add(outcome));
        return real;
    }

    @AfterEach
    void tearDown() {
        if (this.scope != null) {
            this.scope.close();
        }
    }

    @Test
    void foreignFreshClaimBlocksDriveWhenNothingNewWon() {
        seedFrontend("call-a", "foreign-dispatch", System.currentTimeMillis());

        assertThat(start("dispatch-b").outcome()).isEqualTo("DISPATCHED");
        assertThat(this.drives).hasSize(1);
        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).as("外来 fresh 活跃认领且本 dispatch 零新消费权时不得驱动").isZero();
        assertThat(this.outcomes).containsExactly("ALREADY_CLAIMED");
    }

    @Test
    void parkedByFirstDispatchThenSecondDispatchStillDrivesOnce() {
        seedFrontend("call-a", null, 0L);
        this.parkFirstDrive = true;

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(0).run();
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.outcomes).containsExactly("PARKED");

        assertThat(start("dispatch-b").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();

        assertThat(this.driveCalls.get()).as("A PARKED 后 B 不得再次驱动模型").isEqualTo(1);
        assertThat(this.outcomes).containsExactly("PARKED", "ALREADY_CLAIMED");
        PendingToolCall after = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(after.getContinuationDrivenId()).isEqualTo("dispatch-a");
        assertThat(after.getContinuationConsumedId()).isEqualTo("dispatch-a");
    }

    @Test
    void consumedOldAndUnconsumedNewStillDrivesNewEntry() {
        seedConsumed("call-old");
        seedFrontend("call-new", null, 0L);

        assertThat(start("dispatch-new").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).as("旧 consumed 与新未消费并存仍续跑新条目").isEqualTo(1);
        assertThat(this.outcomes).containsExactly("CONTINUED");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-old").getContinuationConsumedId())
                .isEqualTo("dispatch-old");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").getContinuationConsumedId())
                .isEqualTo("dispatch-new");
    }

    @Test
    void parkedConsumeFalseReportsUnknownAndBlocksStaleRedrive() {
        assertConsumeFailureBlocksRedrive(true, false);
    }

    @Test
    void parkedConsumeExceptionReportsUnknownAndBlocksStaleRedrive() {
        assertConsumeFailureBlocksRedrive(true, true);
    }

    @Test
    void continuedConsumeFalseReportsUnknownAndBlocksStaleRedrive() {
        assertConsumeFailureBlocksRedrive(false, false);
    }

    @Test
    void continuedConsumeExceptionReportsUnknownAndBlocksStaleRedrive() {
        assertConsumeFailureBlocksRedrive(false, true);
    }

    @Test
    void partialConsumeFailureBlocksBothOldResultsAfterStale() {
        seedFrontend("call-a", null, 0L);
        seedFrontend("call-b", null, 0L);
        doReturn(false).when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-b"), eq("dispatch-a"), anyLong());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-b").getContinuationConsumedId()).isNull();

        advanceStale("call-a");
        advanceStale("call-b");
        assertThat(start("dispatch-b").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();

        assertThat(this.driveCalls.get()).as("部分消费失败后两条旧结果都不得重驱").isEqualTo(1);
        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE", "ALREADY_CLAIMED");
    }

    @Test
    void startGateFailureStopsBeforeModelAndReleasesClaim() {
        seedFrontend("call-a", null, 0L);
        doReturn(new RunStore.ContinuationStart(RunStore.ContinuationStartOutcome.UNAVAILABLE, "TEST"))
                .when(this.runs).startContinuation(eq(RUN_ID), anyList(), eq("dispatch-a"), anyLong(), any());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).as("started 门失败不得进入模型").isZero();
        assertThat(this.outcomes).containsExactly("UNAVAILABLE");
        PendingToolCall pending = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(pending.hasContinuationStarted()).isFalse();
        assertThat(pending.getContinuationId()).as("未 started 的认领已释放").isNull();
    }

    @Test
    void sameDispatchRepairsFailedConsumeWithoutRedriveAndBlocksOtherDispatch() {
        seedFrontend("call-a", null, 0L);
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), eq("dispatch-a"), anyLong());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(0).run();
        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isNull();

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();
        assertThat(this.outcomes).as("同 dispatch 只补写，不重报 CONTINUED/PARKED")
                .containsExactly("CONSUME_UNAVAILABLE", "REPAIRED");
        assertThat(this.driveCalls.get()).as("补写不得重驱模型").isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo("dispatch-a");

        advanceStale("call-a");
        assertThat(start("dispatch-b").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(2).run();
        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE", "REPAIRED", "ALREADY_CLAIMED");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.runs.consumeContinuation(RUN_ID, "call-a", "dispatch-b", System.currentTimeMillis()))
                .as("其他 dispatch 不得补写 consumed").isFalse();
    }

    @Test
    void partialConsumeFailureRepairsOnlyIncompleteEntries() {
        seedFrontend("call-a", null, 0L);
        seedFrontend("call-b", null, 0L);
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-b"), eq("dispatch-a"), anyLong());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(0).run();
        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-b").getContinuationConsumedId()).isNull();

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();
        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE", "REPAIRED");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-b").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
        verify(this.runs, times(1)).consumeContinuation(eq(RUN_ID), eq("call-a"), eq("dispatch-a"), anyLong());
        verify(this.runs, times(2)).consumeContinuation(eq(RUN_ID), eq("call-b"), eq("dispatch-a"), anyLong());
    }

    @Test
    void ownStartedAndNewWonRepairsOldThenDrivesNewEntry() {
        seedOwnStartedDriven("call-old", "dispatch-a");
        seedFrontend("call-new", null, 0L);

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("CONTINUED");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-old").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
    }

    @Test
    void ownStartedWithoutRepairEligibilityStaysUnknownAndDoesNotConsumeOrDrive() {
        seedOwnStarted("call-old", "dispatch-a");
        seedFrontend("call-new", null, 0L);

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).as("drive UNKNOWN 无补写资格不得 REPAIRED/ALREADY_CLAIMED/CONTINUED")
                .containsExactly("UNAVAILABLE");
        assertThat(this.driveCalls.get()).as("无资格不得驱动模型").isZero();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-old").getContinuationConsumedId()).isNull();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-old").getContinuationDrivenId()).isNull();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").hasContinuationStarted()).isFalse();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").getContinuationConsumedId()).isNull();
    }

    @Test
    void ownStartedRepairFailureDoesNotDriveNewEntry() {
        seedOwnStartedDriven("call-old", "dispatch-a");
        seedFrontend("call-new", null, 0L);
        doReturn(false).when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-old"), eq("dispatch-a"), anyLong());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).as("旧补写失败不得驱动新条目").isZero();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").hasContinuationStarted()).isFalse();
    }

    @Test
    void timeoutEntryUsesSameGateAndNeverDoubleDrives() {
        PendingToolCall pending = pending("call-timeout");
        pending.setStatus(PendingToolCall.TIMEOUT);
        this.memory.putPending(RUN_ID, pending);

        assertThat(startTimeout("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.outcomes).containsExactly("CONTINUED");
        PendingToolCall after = this.memory.pendingRaw(RUN_ID, "call-timeout");
        assertThat(after.getContinuationId()).isEqualTo("dispatch-a");
        assertThat(after.getContinuationStartedId()).isEqualTo("dispatch-a");
        assertThat(after.getContinuationDrivenId()).isEqualTo("dispatch-a");
        assertThat(after.getContinuationConsumedId()).isEqualTo("dispatch-a");

        advanceStale("call-timeout");
        assertThat(startTimeout("dispatch-b").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();
        assertThat(this.driveCalls.get()).as("TIMEOUT 已消费后不得再次驱动模型").isEqualTo(1);
        assertThat(this.outcomes).containsExactly("CONTINUED", "ALREADY_CLAIMED");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-timeout").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
    }

    @Test
    void crossProcessDrivenRepairConsumesWithoutRedrive() {
        seedOwnStartedDriven("call-a", "dispatch-a");

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("REPAIRED");
        assertThat(this.driveCalls.get()).as("跨进程 driven 补写不得重驱模型").isZero();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
    }

    @Test
    void crossProcessDriverRepairByFreshCoordinatorKeepsSingleModelCall() {
        seedFrontend("call-a", null, 0L);
        doReturn(false).doCallRealMethod().when(this.runs)
                .consumeContinuation(eq(RUN_ID), eq("call-a"), eq("dispatch-a"), anyLong());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        PendingToolCall afterDriver = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(afterDriver.getContinuationStartedId()).isEqualTo("dispatch-a");
        assertThat(afterDriver.getContinuationDrivenId()).isEqualTo("dispatch-a");
        assertThat(afterDriver.getContinuationConsumedId()).isNull();

        RecoveryCoordinator fresh = buildCoordinator();
        assertThat(fresh.executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a").outcome())
                .isEqualTo("DISPATCHED");
        this.drives.get(1).run();

        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE", "REPAIRED");
        assertThat(this.driveCalls.get()).as("跨进程 repair 不得再次调用模型").isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
    }

    @Test
    void mixedDrivenOldAndNewWonRepairsOldThenDrivesNew() {
        seedOwnStartedDriven("call-old", "dispatch-a");
        seedFrontend("call-new", null, 0L);

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("CONTINUED");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-old").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
        assertThat(this.memory.pendingRaw(RUN_ID, "call-new").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
    }

    @Test
    void otherDispatchStartedCannotBeRepairedOrDriven() {
        seedOwnStarted("call-a", "dispatch-other");

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("ALREADY_CLAIMED");
        assertThat(this.driveCalls.get()).isZero();
        assertThat(this.runs.consumeContinuation(RUN_ID, "call-a", "dispatch-a", System.currentTimeMillis()))
                .as("其他 dispatch 不得补写已 started 条目").isFalse();
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isNull();
    }

    private void seedOwnStarted(String toolCallId, String dispatchId) {
        PendingToolCall pending = pending(toolCallId);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId(dispatchId);
        pending.setContinuationAtMs(System.currentTimeMillis());
        pending.setContinuationStartedId(dispatchId);
        pending.setContinuationStartedAtMs(System.currentTimeMillis());
        this.memory.putPending(RUN_ID, pending);
    }

    private void seedOwnStartedDriven(String toolCallId, String dispatchId) {
        seedOwnStarted(toolCallId, dispatchId);
        PendingToolCall seeded = this.memory.pendingRaw(RUN_ID, toolCallId);
        seeded.setContinuationDrivenId(dispatchId);
        this.memory.putPending(RUN_ID, seeded);
    }

    @Test
    void drivenWriteFailureKeepsUnknownWithoutConsumeOrRedrive() {
        seedFrontend("call-a", null, 0L);
        doReturn(new RunStore.ContinuationDriven(RunStore.ContinuationDrivenOutcome.UNAVAILABLE, "TEST"))
                .when(this.runs).markContinuationDriven(eq(RUN_ID), anyList(), eq("dispatch-a"), anyLong(), any());

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();

        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).as("drive 已成功一次但 driven 未落库").isEqualTo(1);
        PendingToolCall after = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(after.getContinuationStartedId()).isEqualTo("dispatch-a");
        assertThat(after.getContinuationDrivenId()).isNull();
        assertThat(after.getContinuationConsumedId()).isNull();

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();
        assertThat(this.outcomes).as("无 driven 只能 UNKNOWN，不 consume 不 REPAIRED 不重驱")
                .containsExactly("CONSUME_UNAVAILABLE", "UNAVAILABLE");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.pendingRaw(RUN_ID, "call-a").getContinuationConsumedId()).isNull();
    }

    @Test
    void crossInstanceContinuationDriveHoldsRealLeaseAndClaimAndArchivesHostForm() {
        LocalAuthority local = newLocalAuthority(false);
        seedLocalFrontend(local.memory(), "call-a");

        RecoveryExecutionResult result = local.coordinator().executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        assertThat(local.drives()).hasSize(1);
        assertThat(local.memory().heldRunEpoch(RUN_ID)).as("异步任务期间持有真实 run lease").isPositive();
        assertThat(local.runs().claimFor(RUN_ID)).isNotNull();
        assertThat(local.renewScheduler().activeCount()).isPositive();

        local.drives().getFirst().run();

        assertThat(local.driveCalls()).hasValue(1);
        assertThat(local.outcomes()).containsExactly("PARKED");
        assertThat(local.archived()).extracting(ConversationEventCandidate::kind)
                .contains("suspended", "frontend_tool_request");
        assertThat(local.archived()).allSatisfy(candidate -> {
            assertThat(candidate.runEpoch()).isPositive();
            assertThat(candidate.claimFence()).isPositive();
        });
        assertThat(local.memory().heldRunEpoch(RUN_ID)).isZero();
        assertThat(local.renewScheduler().activeCount()).isZero();
        assertThat(local.runs().claimFor(RUN_ID)).isNull();
        assertThat(local.leaseFake().redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(local.memory().pendingRaw(RUN_ID, "call-a").getContinuationConsumedId())
                .isEqualTo("dispatch-a");
    }

    @Test
    void runLeaseHeldElsewhereReturnsClaimHeldWithoutDriveThenRetrySucceedsAfterRelease() {
        LocalAuthority local = newLocalAuthority(false);
        seedLocalFrontend(local.memory(), "call-a");
        LeaseService.AcquireResult held = local.otherLeases().acquireFenced(local.memory().runLeaseKey(RUN_ID),
                local.memory().fenceKey(RUN_ID), Duration.ofSeconds(30));
        assertThat(held.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);

        RecoveryExecutionResult blocked = local.coordinator().executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a");

        assertThat(blocked.outcome()).isEqualTo("CLAIM_HELD");
        assertThat(local.drives()).isEmpty();
        assertThat(local.driveCalls()).hasValue(0);
        assertThat(local.archived()).isEmpty();
        assertThat(local.outcomes()).isEmpty();
        assertThat(local.runs().claimFor(RUN_ID)).isNull();
        PendingToolCall pending = local.memory().pendingRaw(RUN_ID, "call-a");
        assertThat(pending.getContinuationId()).isNull();
        assertThat(pending.getContinuationConsumedId()).isNull();

        local.otherLeases().release(held.lease());
        RecoveryExecutionResult retried = local.coordinator().executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-b");

        assertThat(retried.outcome()).isEqualTo("DISPATCHED");
        assertThat(local.drives()).hasSize(1);
        local.drives().getFirst().run();
        assertThat(local.driveCalls()).hasValue(1);
        assertThat(local.outcomes()).containsExactly("PARKED");
    }

    @Test
    void conversationClaimHeldElsewhereReleasesOnlyCreatedRunLease() {
        LocalAuthority local = newLocalAuthority(true);
        seedLocalFrontend(local.memory(), "call-a");

        RecoveryExecutionResult result = local.coordinator().executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a");

        assertThat(result.outcome()).isEqualTo("CLAIM_HELD");
        verify(local.runs(), times(1)).acquireRunLease(RUN_ID);
        assertThat(local.drives()).isEmpty();
        assertThat(local.driveCalls()).hasValue(0);
        assertThat(local.memory().heldRunEpoch(RUN_ID)).isZero();
        assertThat(local.renewScheduler().activeCount()).isZero();
        assertThat(local.runs().claimFor(RUN_ID)).isNull();
    }

    @Test
    void fenceAdvancedBeforeDrivePreventsModelAndConsumption() {
        LocalAuthority local = newLocalAuthority(false);
        seedLocalFrontend(local.memory(), "call-a");
        RecoveryExecutionResult result = local.coordinator().executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-a");
        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        assertThat(local.drives()).hasSize(1);
        long epoch = local.memory().heldRunEpoch(RUN_ID);
        assertThat(epoch).isPositive();

        local.memory().seedFence(RUN_ID, epoch + 99L);
        local.drives().getFirst().run();

        assertThat(local.driveCalls()).hasValue(0);
        assertThat(local.outcomes()).containsExactly("UNAVAILABLE");
        assertThat(local.archived()).isEmpty();
        PendingToolCall pending = local.memory().pendingRaw(RUN_ID, "call-a");
        assertThat(pending.getContinuationConsumedId()).isNull();
        assertThat(local.memory().heldRunEpoch(RUN_ID)).isZero();
    }

    private LocalAuthority newLocalAuthority(boolean conversationClaimHeldElsewhere) {
        FakeLeaseRedis leaseFake = new FakeLeaseRedis();
        AiProperties properties = new AiProperties();
        FakeRenewScheduler renewScheduler = new FakeRenewScheduler();
        LeaseService leases = new LeaseService(leaseFake.redis, properties, renewScheduler, "inst-a");
        LeaseService otherLeases = new LeaseService(leaseFake.redis, properties, new FakeRenewScheduler(), "inst-b");
        InMemoryRunStore memory = new InMemoryRunStore();
        memory.useLeaseFacility(leases);
        RunSnapshot snapshot = memory.seedRun(RUN_ID, SESSION);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setTurnId("turn-1");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        memory.save(snapshot);
        RunStore runs = spy(memory);
        ClaimCoordinator claimCoordinator;
        if (conversationClaimHeldElsewhere) {
            ClaimCoordinator held = mock(ClaimCoordinator.class);
            when(held.tryClaim(any())).thenReturn(Optional.empty());
            when(held.release(anyString(), any(ClaimToken.class))).thenReturn(true);
            claimCoordinator = held;
        } else {
            claimCoordinator = new ClaimCoordinator(leases, this.facts, System::currentTimeMillis);
        }
        List<ConversationEventCandidate> archived = new ArrayList<>();
        SseChatEmitter emitter = recordingEmitter(runs, archived);
        List<Runnable> drives = new ArrayList<>();
        List<String> outcomes = new ArrayList<>();
        AtomicInteger driveCalls = new AtomicInteger();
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
                assertThat(runs.claimFor(RUN_ID)).as("drive 时必须已有真实执行上下文").isNotNull();
                assertThat(runs.heldRunEpoch(RUN_ID)).as("drive 时必须持有真实 run lease").isPositive();
                PendingToolCall form = pending("host-def-form-1");
                emitter.suspended(List.of(form), runs.runKey(RUN_ID), runs.pendingKey(RUN_ID), "inst-a");
                emitter.frontendToolRequest(form, 300);
                throw new RunParkedException(RUN_ID, "call-a", PendingToolCall.KIND_FRONTEND);
            }
            return null;
        });
        RecoveryCoordinator coordinator = new RecoveryCoordinator(this.facts, runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, claimCoordinator, mock(SpToolCallingManager.class), chat);
        coordinator.setDriveExecutor(drives::add);
        coordinator.setDriveCompletionListener((conversationId, runId, tenantId, userId, cause, dispatchId,
                                                      outcome) -> outcomes.add(outcome));
        return new LocalAuthority(leaseFake, leases, otherLeases, renewScheduler, memory, runs, coordinator,
                drives, outcomes, archived, driveCalls);
    }

    private SseChatEmitter recordingEmitter(RunStore runs, List<ConversationEventCandidate> archived) {
        ConversationEventStore events = mock(ConversationEventStore.class);
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        ConversationViewSnapshot base = new ConversationViewSnapshot(SESSION, 1L, 0L, RUN_ID,
                RunSnapshot.SUSPENDED, List.of(), List.of(), false);
        when(projector.project(SESSION)).thenReturn(base);
        when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(events.activeRunEvents(eq(SESSION), eq(RUN_ID), anyInt())).thenReturn(List.of());
        when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            archived.add(candidate);
            return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                    100L + archived.size(), candidate.version(), archived.size(), 0L, false, "{}");
        });
        return new SseChatEmitter(RUN_ID, runs, events, projector, null);
    }

    private static void seedLocalFrontend(InMemoryRunStore memory, String toolCallId) {
        PendingToolCall pending = pending(toolCallId);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId(null);
        pending.setContinuationAtMs(0L);
        memory.putPending(RUN_ID, pending);
    }

    private record LocalAuthority(FakeLeaseRedis leaseFake, LeaseService leases, LeaseService otherLeases,
                                  FakeRenewScheduler renewScheduler, InMemoryRunStore memory, RunStore runs,
                                  RecoveryCoordinator coordinator, List<Runnable> drives, List<String> outcomes,
                                  List<ConversationEventCandidate> archived, AtomicInteger driveCalls) {
    }

    private void advanceStale(String toolCallId) {
        PendingToolCall pending = this.memory.pendingRaw(RUN_ID, toolCallId);
        pending.setContinuationAtMs(System.currentTimeMillis() - 61_000L);
        this.memory.putPending(RUN_ID, pending);
    }

    private void assertConsumeFailureBlocksRedrive(boolean parked, boolean throwFailure) {
        seedFrontend("call-a", null, 0L);
        this.parkFirstDrive = parked;
        if (throwFailure) {
            doThrow(new IllegalStateException("consume down")).when(this.runs)
                    .consumeContinuation(eq(RUN_ID), eq("call-a"), eq("dispatch-a"), anyLong());
        } else {
            doReturn(false).when(this.runs)
                    .consumeContinuation(eq(RUN_ID), eq("call-a"), eq("dispatch-a"), anyLong());
        }

        assertThat(start("dispatch-a").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(0).run();

        assertThat(this.outcomes).as("consume 失败不得报告成功").containsExactly("CONSUME_UNAVAILABLE");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        PendingToolCall afterA = this.memory.pendingRaw(RUN_ID, "call-a");
        assertThat(afterA.hasContinuationStarted()).isTrue();
        assertThat(afterA.getContinuationConsumedId()).isNull();

        advanceStale("call-a");
        assertThat(start("dispatch-b").outcome()).isEqualTo("DISPATCHED");
        this.drives.get(1).run();

        assertThat(this.driveCalls.get()).as("started 后 stale 也不得重驱").isEqualTo(1);
        assertThat(this.outcomes).containsExactly("CONSUME_UNAVAILABLE", "ALREADY_CLAIMED");
    }

    private RecoveryExecutionResult start(String dispatchId) {
        return this.coordinator.executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, dispatchId);
    }

    private RecoveryExecutionResult startTimeout(String dispatchId) {
        return this.coordinator.executeContinuation(SESSION, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT, dispatchId);
    }

    private void seedConsumed(String toolCallId) {
        PendingToolCall pending = pending(toolCallId);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId("dispatch-old");
        pending.setContinuationAtMs(System.currentTimeMillis() - 61_000L);
        pending.setContinuationConsumedId("dispatch-old");
        pending.setContinuationConsumedAtMs(System.currentTimeMillis() - 61_000L);
        this.memory.putPending(RUN_ID, pending);
    }

    private void seedFrontend(String toolCallId, String continuationId, long continuationAtMs) {
        PendingToolCall pending = pending(toolCallId);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId(continuationId);
        pending.setContinuationAtMs(continuationAtMs);
        this.memory.putPending(RUN_ID, pending);
    }

    private static PendingToolCall pending(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("generative_form");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setArguments("{}");
        return pending;
    }
}
