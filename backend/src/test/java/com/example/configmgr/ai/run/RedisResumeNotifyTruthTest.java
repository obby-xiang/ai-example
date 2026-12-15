package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisResumeNotifyTruthTest {

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);
    private static final String RUN_ID = "run-truth-1";
    private static final String OWNER = "instance-a";
    private static final String LEASE_KEY = "ai:lease:run:{1:101:run:run-truth-1}";

    private final RunStore store = mock(RunStore.class);
    private final LeaseService leases = mock(LeaseService.class);
    private final RedisResumeNotifyTruth truth = new RedisResumeNotifyTruth(this.store);

    @Test
    void leaseRequiresHeldOwnerEpochAndMatchingFence() {
        when(this.store.leaseService()).thenReturn(this.leases);
        when(this.store.runLeaseKey(RUN_ID)).thenReturn(LEASE_KEY);
        when(this.leases.verifyHeld(LEASE_KEY, 7L, OWNER)).thenReturn(LeaseService.Hold.HELD);
        when(this.store.fenceEpoch(RUN_ID)).thenReturn(7L);

        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, OWNER, 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.HELD);

        when(this.store.fenceEpoch(RUN_ID)).thenReturn(8L);
        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, OWNER, 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.LOST);

        when(this.leases.verifyHeld(LEASE_KEY, 7L, OWNER)).thenReturn(LeaseService.Hold.UNAVAILABLE);
        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, OWNER, 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.UNAVAILABLE);

        when(this.leases.verifyHeld(LEASE_KEY, 7L, OWNER)).thenThrow(new IllegalStateException("redis down"));
        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, OWNER, 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.UNAVAILABLE);
    }

    @Test
    void leaseReportsUnavailableWithoutLeaseFacilityOrInvalidArguments() {
        when(this.store.leaseService()).thenReturn(null);
        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, OWNER, 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.UNAVAILABLE);

        assertThat(this.truth.verifyLease(null, RUN_ID, OWNER, 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.LOST);
        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, " ", 7L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.LOST);
        assertThat(this.truth.verifyLease(IDENTITY, RUN_ID, OWNER, 0L))
            .isEqualTo(ResumeNotifyTruth.LeaseState.LOST);
    }

    @Test
    void resumeReadyRequiresSuspendedSnapshotAndNoPendingExternalItem() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        when(this.store.get(RUN_ID, IDENTITY.tenantId(), IDENTITY.userId())).thenReturn(snapshot);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());

        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isTrue();

        PendingToolCall resolved = new PendingToolCall();
        resolved.setKind(PendingToolCall.KIND_FRONTEND);
        resolved.setStatus(PendingToolCall.FRONTEND_RESULT);
        PendingToolCall backend = new PendingToolCall();
        backend.setKind(PendingToolCall.KIND_BACKEND);
        backend.setStatus(PendingToolCall.PENDING);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(resolved, backend));
        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isTrue();

        PendingToolCall pendingConfirm = new PendingToolCall();
        pendingConfirm.setKind(PendingToolCall.KIND_CONFIRM);
        pendingConfirm.setStatus(PendingToolCall.PENDING);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pendingConfirm));
        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isFalse();

        PendingToolCall pendingFrontend = new PendingToolCall();
        pendingFrontend.setKind(PendingToolCall.KIND_FRONTEND);
        pendingFrontend.setStatus(PendingToolCall.PENDING);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pendingFrontend));
        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isFalse();

        snapshot.setStatus(RunSnapshot.RUNNING);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isFalse();
    }

    @Test
    void resumeReadyFailsClosedOnMissingSnapshotOrReadFailure() {
        when(this.store.get(RUN_ID, IDENTITY.tenantId(), IDENTITY.userId())).thenReturn(null);
        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isFalse();

        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        when(this.store.get(RUN_ID, IDENTITY.tenantId(), IDENTITY.userId())).thenReturn(snapshot);
        when(this.store.pendings(RUN_ID)).thenThrow(new IllegalStateException("redis down"));
        assertThat(this.truth.isResumeReady(IDENTITY, RUN_ID)).isFalse();
    }

}
