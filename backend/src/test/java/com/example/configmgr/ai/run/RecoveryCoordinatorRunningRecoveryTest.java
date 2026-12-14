package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Track C：RUNNING 僵尸轮窄接管。只验证公开两参 recoverRunning（不接受外部 lease/fence/dispatchId）。
 */
class RecoveryCoordinatorRunningRecoveryTest {

    private static final String SESSION = "s-running-recovery";

    private static final String RUN_ID = TestRunIds.of(SESSION, "running-recovery");

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final long ZOMBIE_AGE_MS = new com.example.configmgr.ai.config.AiProperties()
            .getResume().getZombieAge().toMillis();

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final com.example.configmgr.ai.config.AiProperties properties =
            new com.example.configmgr.ai.config.AiProperties();

    private final FakeRenewScheduler renewScheduler = new FakeRenewScheduler();

    private final LeaseService leases = new LeaseService(this.fake.redis, this.properties, this.renewScheduler,
            "inst-a");

    private final LeaseService otherLeases = new LeaseService(this.fake.redis, this.properties,
            new FakeRenewScheduler(), "inst-b");

    private final InMemoryRunStore memory = new InMemoryRunStore();

    private RunStore runs;

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final ClaimToken token = new ClaimToken("owner", 1L, Instant.now().plusSeconds(60));

    private final SpToolCallingManager tools = mock(SpToolCallingManager.class);

    private final AtomicBoolean chatDriving = new AtomicBoolean();

    private final AtomicInteger driveCalls = new AtomicInteger();

    private final AtomicInteger driveFailuresRemaining = new AtomicInteger();

    private final AtomicReference<Runnable> onDrive = new AtomicReference<>();

    private final List<Runnable> drives = new ArrayList<>();

    private SseChatEmitter emitter;

    private ResilientChatService chat;

    private RecoveryCoordinator coordinator;

    private RequestContextUtils.SafeCloseable scope;

    @BeforeEach
    void setUp() {
        this.scope = RequestContextUtils.useContext(TENANT, USER);
        this.memory.useLeaseFacility(this.leases);
        this.memory.save(snapshot(RunSnapshot.RUNNING, System.currentTimeMillis()));
        this.runs = spy(this.memory);
        this.emitter = mock(SseChatEmitter.class);
        this.chat = mock(ResilientChatService.class, invocation -> {
            String method = invocation.getMethod().getName();
            if ("isDriving".equals(method)) {
                return this.chatDriving.get();
            }
            if ("buildProjection".equals(method)) {
                return new ModelProjection("SYSTEM",
                        List.of(new ProjectionMessage("user", "继续执行")), List.of());
            }
            if ("emitterFor".equals(method)) {
                return this.emitter;
            }
            if ("driveResumed".equals(method)) {
                this.driveCalls.incrementAndGet();
                Runnable hook = this.onDrive.get();
                if (hook != null) {
                    hook.run();
                }
                if (this.driveFailuresRemaining.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                    throw new IllegalStateException("drive interrupted");
                }
                return null;
            }
            return null;
        });
        when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
        when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        wireCoordinator();
    }

    private void wireCoordinator() {
        doReturn(true).when(this.runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());
        this.coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
        this.coordinator.setDriveExecutor(this.drives::add);
    }

    @AfterEach
    void tearDown() {
        if (this.scope != null) {
            this.scope.close();
        }
    }

    @Test
    void activeSameInstanceDriverReturnsDriverActiveWithoutLeaseOrDrive() {
        makeStale();
        this.chatDriving.set(true);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("DRIVER_ACTIVE");
        verify(this.runs, never()).acquireRunLease(anyString());
        verify(this.claims, never()).tryClaim(any());
        assertThat(this.drives).isEmpty();
        assertThat(this.driveCalls.get()).isZero();
    }

    @Test
    void leaseHeldElsewhereReturnsLeaseHeldWithoutClaimOrDrive() {
        makeStale();
        LeaseService.AcquireResult other = this.otherLeases.acquireFenced(this.memory.runLeaseKey(RUN_ID),
                this.memory.fenceKey(RUN_ID), this.properties.getLease().getTtl());
        assertThat(other.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("LEASE_HELD");
        verify(this.runs, times(1)).acquireRunLease(RUN_ID);
        verify(this.claims, never()).tryClaim(any());
        assertThat(this.drives).isEmpty();
        assertThat(this.driveCalls.get()).isZero();
    }

    @Test
    void freshRunningActivityReturnsNotStaleWithoutLeaseAcquire() {
        makeFresh();

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("NOT_STALE");
        verify(this.runs, never()).acquireRunLease(anyString());
        verify(this.claims, never()).tryClaim(any());
        assertThat(this.drives).isEmpty();
    }

    @Test
    void terminalBeforeLeaseReturnsAlreadyTerminalWithoutAcquire() {
        setStatus(RunSnapshot.DONE);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("ALREADY_TERMINAL");
        assertThat(result.code()).isEqualTo(RunSnapshot.DONE);
        verify(this.runs, never()).acquireRunLease(anyString());
        verify(this.claims, never()).tryClaim(any());
    }

    @Test
    void suspendedRunIsNotHandledByRunningRecovery() {
        setStatus(RunSnapshot.SUSPENDED);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("NOT_RUNNING");
        verify(this.runs, never()).acquireRunLease(anyString());
        assertThat(this.drives).isEmpty();
    }

    @Test
    void expiredRunningRunIsTakenOverOnceWithLeaseRenewalAndCleanup() {
        makeStale();

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.runs, times(1)).acquireRunLease(RUN_ID);
        verify(this.claims, times(1)).tryClaim(any());
        verify(this.runs, times(1)).registerExecutionContext(any());
        assertThat(this.renewScheduler.activeCount()).as("接管期间续租任务存活").isEqualTo(1);
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isPositive();
        assertThat(this.drives).hasSize(1);

        this.drives.getFirst().run();

        assertThat(this.driveCalls.get()).isEqualTo(1);
        verify(this.chat, times(1)).driveResumed(eq(RUN_ID), eq(SESSION), any(AiContext.class), any(), eq(this.emitter));
        verify(this.runs, times(1)).clearExecutionContext(RUN_ID, this.token);
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.renewScheduler.activeCount()).as("完成后停止续租").isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).as("仅释放本 created lease").isZero();
        verify(this.runs, times(1)).acquireRunLease(RUN_ID);
    }

    @Test
    void realDriveCompletionPersistsTerminalAndReleasesOwnership() {
        makeStale();
        this.onDrive.set(() -> {
            RunSnapshot snapshot = this.memory.get(RUN_ID);
            snapshot.setStatus(RunSnapshot.DONE);
            snapshot.setFinalText("done-by-takeover");
            this.memory.save(snapshot);
        });
        this.coordinator.setDriveExecutor(Runnable::run);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        assertThat(this.driveCalls.get()).isEqualTo(1);
        verify(this.chat, times(1)).driveResumed(eq(RUN_ID), eq(SESSION), any(AiContext.class), any(),
                eq(this.emitter));
        assertThat(this.memory.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.memory.get(RUN_ID).getFinalText()).isEqualTo("done-by-takeover");
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.renewScheduler.activeCount()).isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
    }

    @Test
    void terminalAfterLeaseAcquisitionReleasesLeaseAndDoesNotDrive() {
        long now = System.currentTimeMillis();
        RunSnapshot running = snapshot(RunSnapshot.RUNNING, now - ZOMBIE_AGE_MS - 60_000L);
        RunSnapshot done = snapshot(RunSnapshot.DONE, now - ZOMBIE_AGE_MS - 60_000L);
        doReturn(running).doReturn(done).when(this.runs).get(RUN_ID);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("ALREADY_TERMINAL");
        assertThat(result.code()).isEqualTo(RunSnapshot.DONE);
        verify(this.runs, times(1)).acquireRunLease(RUN_ID);
        verify(this.claims, never()).tryClaim(any());
        assertThat(this.drives).isEmpty();
        assertThat(this.driveCalls.get()).isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).as("复核终态后释放本 created lease").isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void activityRefreshAfterLeaseAcquisitionReturnsNotStaleAndReleasesLease() {
        long now = System.currentTimeMillis();
        RunSnapshot stale = snapshot(RunSnapshot.RUNNING, now - ZOMBIE_AGE_MS - 60_000L);
        RunSnapshot fresh = snapshot(RunSnapshot.RUNNING, now);
        doReturn(stale).doReturn(fresh).when(this.runs).get(RUN_ID);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("NOT_STALE");
        verify(this.runs, times(1)).acquireRunLease(RUN_ID);
        verify(this.claims, never()).tryClaim(any());
        assertThat(this.drives).isEmpty();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void writeGateRejectedAfterLeaseReleasesClaimAndLeaseWithoutDrive() {
        makeStale();
        doReturn(false).when(this.runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("WRITE_GATE_REJECTED");
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.drives).isEmpty();
        assertThat(this.driveCalls.get()).isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void staleFenceAheadRejectsTakeoverBeforeDriveAndReleasesLease() {
        makeStale();
        this.memory.seedFence(RUN_ID, 99L);
        doCallRealMethod().when(this.runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("WRITE_GATE_REJECTED");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.drives).isEmpty();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void dispatchFailureWithMissingExecutorReleasesClaimContextAndLease() {
        makeStale();
        this.coordinator.setDriveExecutor(null);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("DRIVE_EXECUTOR_UNAVAILABLE");
        verify(this.runs, times(1)).clearExecutionContext(RUN_ID, this.token);
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.drives).isEmpty();
        assertThat(this.driveCalls.get()).isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void dispatchRejectionReleasesClaimContextAndLeaseOnce() {
        makeStale();
        this.coordinator.setDriveExecutor(task -> {
            throw new RejectedExecutionException("saturated");
        });

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("DRIVE_EXECUTOR_UNAVAILABLE");
        verify(this.runs, times(1)).clearExecutionContext(RUN_ID, this.token);
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.driveCalls.get()).isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void markDrivingFailureReleasesClaimContextAndLease() {
        makeStale();
        LeaseService failing = spy(this.leases);
        doThrow(new IllegalStateException("renew capacity exhausted")).when(failing).markDriving(any(), any(), any());
        this.memory.useLeaseFacility(failing);
        this.runs = spy(this.memory);
        wireCoordinator();

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        verify(this.runs, times(1)).clearExecutionContext(RUN_ID, this.token);
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.drives).isEmpty();
        assertThat(this.driveCalls.get()).isZero();
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void writeGateLostBeforeRetryDoesNotDriveAgain() {
        makeStale();
        this.coordinator.setDriveExecutor(Runnable::run);
        this.driveFailuresRemaining.set(1);
        doReturn(true).doReturn(true).doReturn(false)
                .when(this.runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        assertThat(this.driveCalls.get()).as("首次真实驱动后写门丢失，不再重试驱动").isEqualTo(1);
        verify(this.chat, times(1)).driveResumed(eq(RUN_ID), eq(SESSION), any(AiContext.class), any(),
                eq(this.emitter));
        verify(this.claims, times(1)).release(SESSION, this.token);
        assertThat(this.memory.heldRunEpoch(RUN_ID)).isZero();
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void reentrantLeaseNotCreatedHereIsNotReleasedOnCleanup() {
        makeStale();
        LeaseService.Lease existing = this.leases.acquireFenced(this.memory.runLeaseKey(RUN_ID),
                this.memory.fenceKey(RUN_ID), this.properties.getLease().getTtl()).lease();
        assertThat(existing).isNotNull();

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        this.drives.getFirst().run();
        assertThat(this.driveCalls.get()).isEqualTo(1);
        assertThat(this.memory.heldRunEpoch(RUN_ID)).as("created=false 的既有租约不得被本次释放")
                .isEqualTo(existing.epoch());
        assertThat(this.renewScheduler.activeCount()).isZero();
    }

    @Test
    void foreignOrMissingRunReturnsUnavailableWithoutLeaseOrDrive() {
        makeStale();
        this.memory.get(RUN_ID).setUserId(USER + 1L);

        RecoveryExecutionResult result = this.coordinator.recoverRunning(SESSION, RUN_ID);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        verify(this.runs, never()).acquireRunLease(anyString());
        verify(this.claims, never()).tryClaim(any());
        assertThat(this.drives).isEmpty();
    }

    private void makeStale() {
        this.memory.get(RUN_ID).setUpdatedAtMs(System.currentTimeMillis() - ZOMBIE_AGE_MS - 60_000L);
    }

    private void makeFresh() {
        this.memory.get(RUN_ID).setUpdatedAtMs(System.currentTimeMillis());
    }

    private void setStatus(String status) {
        this.memory.get(RUN_ID).setStatus(status);
    }

    private static RunSnapshot snapshot(String status, long updatedAtMs) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setTurnId("turn-1");
        snapshot.setStatus(status);
        snapshot.setUpdatedAtMs(updatedAtMs);
        snapshot.setContext(AiContext.empty().toMap());
        return snapshot;
    }
}
