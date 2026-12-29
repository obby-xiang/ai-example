package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedisRecoveryWorkQueueConversationVersionTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String RUN_ID = "run-queue-version";

    private static final String SESSION = "1001";

    private static final TenantUser IDENTITY = new TenantUser(TENANT, USER);

    private static final String CALLEE = "owner-version";

    private final AiProperties properties = new AiProperties();

    private static final class DenyingRunStore extends InMemoryRunStore {

        private DenyingRunStore() {
            super();
        }

        @Override
        public void requireCurrentConversationVersion(String sessionId, long tenantId, long userId) {
            throw AiConversationVersionException.unsupported(sessionId);
        }
    }

    private DenyingRunStore denyingStore() {
        DenyingRunStore store = new DenyingRunStore();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION);
            snapshot.setTenantId(TENANT);
            snapshot.setUserId(USER);
            snapshot.setLanguage("ZH");
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            store.save(snapshot);
        }
        return store;
    }

    private RedisRecoveryWorkQueue queue(RunStore runStore, RecoveryWorkStore workStore) {
        return new RedisRecoveryWorkQueue(mock(StringRedisTemplate.class), this.properties, runStore,
                Runnable::run, null, new RecoveryShutdownClock(Duration.ofSeconds(5)), workStore);
    }

    private RecoveryChain chain() {
        return RecoveryChain.startupFollowUp(System.currentTimeMillis() + 1_000L, 0, false);
    }

    @Test
    void oldVersionOfferIsRejectedBeforeAnyStoreWrite() {
        RecoveryWorkStore workStore = mock(RecoveryWorkStore.class);
        RedisRecoveryWorkQueue queue = queue(denyingStore(), workStore);

        RecoveryOfferResult result = queue.offer(IDENTITY, RUN_ID, chain());

        assertThat(result.isAccepted()).isFalse();
        verifyNoInteractions(workStore);
    }

    @Test
    void oldVersionClaimIsNotClaimedBeforeAnyStoreWrite() {
        RecoveryWorkStore workStore = mock(RecoveryWorkStore.class);
        RedisRecoveryWorkQueue queue = queue(denyingStore(), workStore);

        RunClaimResult claim = queue.claimRun(IDENTITY, RUN_ID, CALLEE);

        assertThat(claim.isClaimed()).isFalse();
        verifyNoInteractions(workStore);
    }

    @Test
    void oldVersionClaimedWorkIsDiscardedLocallyWithoutCompleteRetryOrRelease() {
        RecoveryWorkStore workStore = mock(RecoveryWorkStore.class);
        when(workStore.removeChain(any(), anyString(), anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(new RecoveryWorkStore.TransitionStoreResult(
                        RecoveryWorkStore.TransitionStatus.APPLIED, false, 0L, 0L, 1, "OK"));
        when(workStore.retryChain(any(), anyString(), anyString(), anyLong(), any()))
                .thenReturn(new RecoveryWorkStore.TransitionStoreResult(
                        RecoveryWorkStore.TransitionStatus.APPLIED, false, 0L, 0L, 1, "OK"));
        when(workStore.releaseClaim(any(), anyString(), anyString(), anyLong()))
                .thenReturn(new RecoveryWorkStore.ReleaseStoreResult(true, 0L, false));
        RedisRecoveryWorkQueue queue = queue(denyingStore(), workStore);
        AtomicInteger handlerCalls = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.STARTUP_FOLLOW_UP, context -> {
            handlerCalls.incrementAndGet();
            context.markAsyncPending();
        });
        ClaimToken token = new ClaimToken(IDENTITY, RUN_ID, CALLEE, 1L, System.currentTimeMillis() + 30_000L);
        RecoveryChain chain = chain();

        TransitionOutcome complete = queue.complete(token, chain.chainKey(), chain.businessGeneration(),
                chain.payloadRevision());
        TransitionOutcome handoff = queue.handoff(token, chain.chainKey(), chain.businessGeneration(),
                chain.payloadRevision());
        TransitionOutcome retry = queue.retry(token, chain);
        boolean released = queue.isClaimReleased(token);
        boolean inline = queue.isChainHandledInline(token, chain);
        ReflectionTestUtils.invokeMethod(queue, "executeClaimed",
                new RunClaimResult(RunClaimResult.Status.CLAIMED, token, List.of(chain), 0L));

        assertThat(complete.applied()).isFalse();
        assertThat(handoff.applied()).isFalse();
        assertThat(retry.applied()).isFalse();
        assertThat(released).isFalse();
        assertThat(inline).isFalse();
        assertThat(handlerCalls.get()).isZero();
        verify(workStore, never()).removeChain(any(), anyString(), anyString(), anyLong(), anyString(),
                anyLong(), anyLong());
        verify(workStore, never()).retryChain(any(), anyString(), anyString(), anyLong(), any());
        verify(workStore, never()).releaseClaim(any(), anyString(), anyString(), anyLong());
        verify(workStore, never()).isWorkIndexAdded(any(), anyString());
        verify(workStore, never()).isReadyUpdated(any(), anyString(), anyLong());
        verify(workStore, never()).isWorkIndexRemoved(any(), anyString());
        verify(workStore, never()).isReadyCasRemoved(any(), anyString(), anyLong());
    }

    @Test
    void oldVersionReconcileEntriesDoNotCleanOrRepair() {
        RecoveryWorkStore workStore = mock(RecoveryWorkStore.class);
        when(workStore.readWork(any(), anyString())).thenReturn(RecoveryWorkStore.WorkReadResult.absent());
        when(workStore.readyScore(any(), anyString())).thenReturn(null);
        when(workStore.pageReady(anyLong(), any(), anyInt())).thenReturn(
                new RecoveryWorkStore.ReadyPage(1L, List.of(
                        new RecoveryWorkStore.ReadyEntry(IDENTITY, RUN_ID,
                                RunKeyScope.indexMember(IDENTITY, RUN_ID), 100L))));
        RedisRecoveryWorkQueue queue = queue(denyingStore(), workStore);
        RecoveryWorkStore.ReadyEntry entry = new RecoveryWorkStore.ReadyEntry(IDENTITY, RUN_ID,
                RunKeyScope.indexMember(IDENTITY, RUN_ID), 100L);

        Boolean indexReconciled = ReflectionTestUtils.invokeMethod(queue, "isIndexEntryReconciled", entry);
        Integer ghosts = ReflectionTestUtils.invokeMethod(queue, "reconcileGhosts");

        assertThat(indexReconciled).isFalse();
        assertThat(ghosts).isZero();
        verify(workStore, never()).readWork(any(), anyString());
        verify(workStore, never()).isWorkIndexRemoved(any(), anyString());
        verify(workStore, never()).isWorkIndexAdded(any(), anyString());
        verify(workStore, never()).isReadyUpdated(any(), anyString(), anyLong());
        verify(workStore, never()).isReadyCasRemoved(any(), anyString(), anyLong());
        verify(workStore, never()).isReadyCasUpdated(any(), anyString(), anyLong(), anyLong());
    }

}
