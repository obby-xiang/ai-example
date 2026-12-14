package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationFactStore.PurgeTarget;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationPurgeSweeperTest {

    private static final String CID = "1001";

    private static final long EXPIRES_MS = 1765750000000L;

    private final SessionDueIndex due = mock(SessionDueIndex.class);

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ConversationPurgeService service = mock(ConversationPurgeService.class);

    private final LeaseService leases = mock(LeaseService.class);

    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

    private final ConversationPurgeSweeper sweeper = new ConversationPurgeSweeper(this.due, this.facts,
            this.service, this.leases, new AiProperties(), this.scheduler);

    @BeforeEach
    void setUpLease() {
        when(this.leases.verifyHeld(anyString(), anyLong())).thenReturn(LeaseService.Hold.HELD);
    }

    @Test
    void leaseLoserDoesNotScan() {
        when(this.leases.tryAcquire(eq(ConversationPurgeSweeper.LOCK_KEY),
                eq(ConversationPurgeSweeper.LOCK_TTL))).thenReturn(Optional.empty());

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.lockAcquired()).isFalse();
        verify(this.due, never()).findDue(anyInt());
    }

    @Test
    void dueQueryIsBoundedToHundred() {
        Optional<LeaseService.Lease> lease = lease();
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease);
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any())).thenReturn(PurgeTarget.absent());
        when(this.due.removeIfScore(CID, EXPIRES_MS)).thenReturn(true);

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.scanned()).isEqualTo(1);
        assertThat(report.skipped()).isEqualTo(1);
        verify(this.due).findDue(100);
        verify(this.due).removeIfScore(CID, EXPIRES_MS);
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void absentWithAdvancedScoreKeepsNewDue() {
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease());
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any())).thenReturn(PurgeTarget.absent());
        when(this.due.removeIfScore(CID, EXPIRES_MS)).thenReturn(false);

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.scanned()).isEqualTo(1);
        assertThat(report.failed()).isZero();
        assertThat(report.skipped()).isEqualTo(1);
        verify(this.due).removeIfScore(CID, EXPIRES_MS);
        verify(this.due, never()).remove(anyString());
        verify(this.service, never()).purge(anyString(), any(TenantUser.class), anyLong(),
                any(Instant.class), anyBoolean());
    }

    @Test
    void absentRemoveIfScoreFailureFailsClosed() {
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease());
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any())).thenReturn(PurgeTarget.absent());
        when(this.due.removeIfScore(CID, EXPIRES_MS))
                .thenThrow(new AiStateUnavailableException("due score-cas failed"));

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.skipped()).isZero();
        verify(this.due).removeIfScore(CID, EXPIRES_MS);
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void foundTargetRunsUniqueServiceAndCompletes() {
        Optional<LeaseService.Lease> lease = lease();
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease);
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any()))
                .thenReturn(PurgeTarget.found(1L, 101L, 7L, Instant.ofEpochMilli(EXPIRES_MS), true));
        when(this.service.purge(eq(CID), any(TenantUser.class), eq(7L),
                eq(Instant.ofEpochMilli(EXPIRES_MS)), eq(false)))
                .thenReturn(ConversationPurgeService.PurgeOutcome.completed(2));

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.completed()).isEqualTo(1);
        verify(this.service).purge(eq(CID), any(TenantUser.class), eq(7L),
                eq(Instant.ofEpochMilli(EXPIRES_MS)), eq(false));
        verify(this.leases).release(lease.get());
    }

    @Test
    void unknownTargetIsReportedAsFailureWithoutPurge() {
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease());
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any())).thenReturn(PurgeTarget.unknown());

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.failed()).isEqualTo(1);
        verify(this.service, never()).purge(anyString(), any(TenantUser.class), anyLong(),
                any(Instant.class), anyBoolean());
    }

    @Test
    void notDueResultReschedulesAuthoritativeDeadline() {
        Instant later = Instant.ofEpochMilli(EXPIRES_MS + 60_000L);
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease());
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any()))
                .thenReturn(PurgeTarget.found(1L, 101L, 7L, later, true));
        when(this.service.purge(anyString(), any(TenantUser.class), anyLong(), any(Instant.class), eq(false)))
                .thenReturn(ConversationPurgeService.PurgeOutcome.notDue());

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.skipped()).isEqualTo(1);
        verify(this.due).rescheduleForward(CID, later);
    }

    @Test
    void leaseLostBeforeSecondEntryStopsWithoutProcessingIt() {
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease());
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry("1001"), dueEntry("1002")));
        when(this.facts.purgeTargetForSystem(eq("1001"), any())).thenReturn(PurgeTarget.absent());
        when(this.due.removeIfScore("1001", EXPIRES_MS)).thenReturn(true);
        when(this.leases.verifyHeld(anyString(), anyLong()))
                .thenReturn(LeaseService.Hold.HELD, LeaseService.Hold.LOST);

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.scanned()).isEqualTo(2);
        assertThat(report.skipped()).isEqualTo(1);
        verify(this.due).removeIfScore("1001", EXPIRES_MS);
        verify(this.due, never()).removeIfScore("1002", EXPIRES_MS);
        verify(this.facts, never()).purgeTargetForSystem(eq("1002"), any());
    }

    @Test
    void leaseVerifyFailureStopsWithoutProcessingAnyEntry() {
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease());
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.leases.verifyHeld(anyString(), anyLong()))
                .thenThrow(new IllegalStateException("lease read down"));

        ConversationPurgeSweeper.SweepReport report = this.sweeper.runOnce();

        assertThat(report.attempted()).isZero();
        verify(this.facts, never()).purgeTargetForSystem(anyString(), any());
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void renewalStartsForAcquiredLeaseAndStopsAfterRun() {
        Optional<LeaseService.Lease> lease = lease();
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease);
        when(this.due.findDue(100)).thenReturn(List.of());
        ArgumentCaptor<BooleanSupplier> alive = ArgumentCaptor.forClass(BooleanSupplier.class);

        this.sweeper.runOnce();

        InOrder order = inOrder(this.leases, this.due);
        order.verify(this.leases).markDriving(eq(lease.get()), alive.capture(), isNull(),
                eq(ConversationPurgeSweeper.LOCK_TTL));
        order.verify(this.due).findDue(100);
        order.verify(this.leases).stopDriving(lease.get());
        order.verify(this.leases).release(lease.get());
        assertThat(alive.getValue().getAsBoolean()).as("运行结束后存活判据必须转假").isFalse();
    }

    @Test
    void releaseFailureIsObservableAndDoesNotMaskCompletion() {
        Optional<LeaseService.Lease> lease = lease();
        when(this.leases.tryAcquire(anyString(), any())).thenReturn(lease);
        when(this.due.findDue(100)).thenReturn(List.of(dueEntry()));
        when(this.facts.purgeTargetForSystem(eq(CID), any())).thenReturn(PurgeTarget.absent());
        doThrow(new IllegalStateException("release down")).when(this.leases).release(lease.get());

        assertThatCode(() -> this.sweeper.runOnce()).doesNotThrowAnyException();

        verify(this.leases).stopDriving(lease.get());
        verify(this.leases).release(lease.get());
    }

    private static SessionDueIndex.DueEntry dueEntry() {
        return dueEntry(CID);
    }

    private static SessionDueIndex.DueEntry dueEntry(String conversationId) {
        return new SessionDueIndex.DueEntry(conversationId, EXPIRES_MS);
    }

    private static Optional<LeaseService.Lease> lease() {
        return Optional.of(new LeaseService.Lease(ConversationPurgeSweeper.LOCK_KEY, 1L, "owner"));
    }
}
