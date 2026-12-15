package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.fact.PurgeResult;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConversationPurgeServiceTest {

    private static final String CID = "s-b4-purge";

    private static final String RUN = "s-b4-purge.0cc175b9-c0f1-36a8-b1c3-99e269772661";

    private static final long EPOCH = 7L;

    private static final TenantUser OWNER = new TenantUser(1L, 101L);

    private static final Instant EXPIRED_AT = Instant.parse("2026-12-14T00:00:00Z");

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ZSetOperations<String, String> zsets = mock(ZSetOperations.class);

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);

    private final RunStore runs = mock(RunStore.class);

    private final RecoveryCoordinator recovery = mock(RecoveryCoordinator.class);

    private final SessionDueIndex due = mock(SessionDueIndex.class);

    private final RedisSessionClock clock = mock(RedisSessionClock.class);

    private ConversationPurgeService service;

    @BeforeEach
    void setUp() {
        this.service = new ConversationPurgeService(this.redis, this.facts, this.guard, this.runs, this.recovery,
                this.due, this.clock);
        when(this.redis.opsForZSet()).thenReturn(this.zsets);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(this.redis.opsForHash()).thenReturn(hashes);
        when(hashes.get(anyString(), any())).thenReturn(null);
        when(this.clock.now()).thenReturn(Instant.parse("2026-12-14T01:00:00Z"));
        when(this.clock.nowMillis()).thenReturn(Instant.parse("2026-12-14T01:00:00Z").toEpochMilli());
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(1,
                        new ConversationPurgeGuard.GuardState("PURGING", EPOCH, 1L)));
        when(this.guard.finish(CID, EPOCH, 1L)).thenReturn(true);
        when(this.redis.delete(anyString())).thenReturn(true);
        when(this.redis.hasKey(anyString())).thenReturn(false);
        when(this.redis.delete(any(Collection.class))).thenReturn(3L);
        stubEmptyRunIndex(this.redis);
        when(this.zsets.score(SessionDueIndex.DUE_KEY, CID)).thenReturn(null);
        when(this.due.remove(CID)).thenReturn(true);
        when(this.runs.readRunIndexPage(eq(CID), eq("close-active-runs"), isNull(), eq(100)))
                .thenReturn(new RunStore.SessionRunPage(1L, true,
                        List.of(new RunStore.IndexedRun(RUN, 1.0))));
        when(this.runs.readRunIndexHeadPage(CID, 64))
                .thenReturn(new RunStore.SessionRunPage(1L, true,
                        List.of(new RunStore.IndexedRun(RUN, 1.0))));
        when(this.runs.readRunIndexCount(CID)).thenReturn(0L);
        when(this.runs.get(RUN)).thenReturn(run(RunSnapshot.RUNNING), run(RunSnapshot.EXPIRED));
        when(this.recovery.expire(CID, RUN)).thenReturn(RecoveryExecutionResult.of("EXPIRED", null, CID, RUN));
        when(this.facts.delete(CID, EPOCH)).thenReturn(PurgeResult.completed(10));
    }

    @Test
    void notDueBeforeExpiryDoesNotTouchRedis() {
        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH,
                Instant.parse("2026-12-15T00:00:00Z"), false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.NOT_DUE);
        verifyNoInteractions(this.redis, this.facts, this.runs, this.recovery, this.due, this.guard);
    }

    @Test
    void guardWinnerRunsPhasesInOrder() {
        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        InOrder order = inOrder(this.recovery, this.guard, this.redis, this.runs, this.facts, this.due);
        order.verify(this.recovery).expire(CID, RUN);
        order.verify(this.guard).acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class));
        order.verify(this.redis).delete(ConversationFactStore.compactionLeaseKey(CID));
        order.verify(this.runs).deleteRun(RUN, 1L, 101L);
        order.verify(this.redis).delete(List.of(ClaimCoordinator.claimKey(CID),
                ClaimCoordinator.claimFenceKey(CID), ClaimCoordinator.claimEpochKey(CID)));
        order.verify(this.facts).delete(CID, EPOCH);
        order.verify(this.guard).finish(CID, EPOCH, 1L);
        order.verify(this.due).remove(CID);
    }

    @Test
    void sameOwnerPurgingResumesPhasesInsteadOfInProgress() {
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(1,
                        new ConversationPurgeGuard.GuardState("PURGING", EPOCH, 1L)));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        verify(this.facts).delete(CID, EPOCH);
        verify(this.guard).finish(CID, EPOCH, 1L);
    }

    @Test
    void guardLoserDoesNotDeleteOrTouchDue() {
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(-1,
                        new ConversationPurgeGuard.GuardState("PURGING", EPOCH, 2L)));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.IN_PROGRESS);
        verify(this.redis, never()).delete(anyString());
        verify(this.facts, never()).delete(anyString(), eq(EPOCH));
        verify(this.due, never()).remove(CID);
    }

    @Test
    void factsFailurePreservesDueAndDoesNotMarkPurged() {
        when(this.facts.delete(CID, EPOCH)).thenReturn(PurgeResult.partial("pending", 3, List.of("pending-key")));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("pending");
        verify(this.guard, never()).finish(anyString(), eq(EPOCH), eq(1L));
        verify(this.due, never()).remove(CID);
    }

    @Test
    void expireUnavailableRetriesBeforeAnyDelete() {
        when(this.recovery.expire(CID, RUN))
                .thenReturn(RecoveryExecutionResult.of("UNAVAILABLE", null, CID, RUN));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("ACTIVE_RUN");
        verify(this.guard, never()).acquire(anyString(), eq(EPOCH), eq(1L), any(Duration.class));
        verify(this.redis, never()).delete(anyString());
        verify(this.due, never()).remove(CID);
    }

    @Test
    void expireOutcomeWithoutPersistedTerminalRunRetriesBeforeAnyDelete() {
        when(this.runs.get(RUN)).thenReturn(run(RunSnapshot.RUNNING));
        when(this.recovery.expire(CID, RUN)).thenReturn(RecoveryExecutionResult.of("EXPIRED", null, CID, RUN));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("ACTIVE_RUN");
        verify(this.guard, never()).acquire(anyString(), eq(EPOCH), eq(1L), any(Duration.class));
        verify(this.redis, never()).delete(anyString());
        verify(this.due, never()).remove(CID);
    }

    @Test
    void terminalRunDoesNotBlockPurge() {
        when(this.runs.get(RUN)).thenReturn(run(RunSnapshot.DONE));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        verify(this.recovery, never()).expire(anyString(), anyString());
    }

    @Test
    void invalidGuardStateDoesNotDeleteOrTouchDue() {
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(-2,
                        ConversationPurgeGuard.GuardState.corrupted()));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.STALE_FENCE);
        verify(this.redis, never()).delete(anyString());
        verify(this.redis, never()).delete(any(Collection.class));
        verify(this.facts, never()).delete(anyString(), anyLong());
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void absentFactsResultDoesNotFinishOrRemoveDue() {
        when(this.facts.delete(CID, EPOCH)).thenReturn(PurgeResult.absent());

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("ABSENT");
        verify(this.facts).delete(CID, EPOCH);
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void factsDeleteRunsUnderSystemScopeAndRestoresOwner() {
        StringRedisTemplate factsRedis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        ZSetOperations<String, String> factZsets = mock(ZSetOperations.class);
        Map<Object, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", "1");
        meta.put("userId", "101");
        meta.put("epoch", String.valueOf(EPOCH));
        meta.put("expiresAt", "1765750000000");
        when(factsRedis.opsForHash()).thenReturn(hashes);
        when(factsRedis.opsForZSet()).thenReturn(factZsets);
        when(hashes.entries(ConversationFactStore.metaKey(CID))).thenAnswer(invocation -> {
            assertThat(RequestContextUtils.currentOrNull())
                    .isEqualTo(new TenantUser(1L, TenantUser.SYSTEM_USER_ID));
            return meta;
        });
        when(factsRedis.countExistingKeys(any())).thenReturn(0L);
        when(factsRedis.delete(anyString())).thenAnswer(invocation -> {
            assertThat(RequestContextUtils.currentOrNull())
                    .isEqualTo(new TenantUser(1L, TenantUser.SYSTEM_USER_ID));
            return false;
        });
        when(factZsets.range(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        stubEmptyRunIndex(factsRedis);
        ConversationFactStore realFacts = new ConversationFactStore(factsRedis, new AiProperties(),
                Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneOffset.UTC));
        ConversationPurgeService scoped = new ConversationPurgeService(this.redis, realFacts, this.guard,
                this.runs, this.recovery, this.due, this.clock);
        TenantUser before = RequestContextUtils.currentOrNull();

        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(OWNER);
            return RecoveryExecutionResult.of("EXPIRED", null, CID, RUN);
        }).when(this.recovery).expire(CID, RUN);
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(OWNER);
            return null;
        }).when(this.runs).deleteRun(RUN, 1L, 101L);

        ConversationPurgeService.PurgeOutcome outcome = scoped.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(RequestContextUtils.currentOrNull()).isEqualTo(before);
    }

    @Test
    void nullMetaEntriesRetriesWithoutFinishOrDueRemoval() {
        StringRedisTemplate factsRedis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        ZSetOperations<String, String> factZsets = mock(ZSetOperations.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(factsRedis.opsForValue()).thenReturn(values);
        when(values.get(ConversationFactStore.guardKey(CID))).thenReturn("PURGING:" + EPOCH + ":1");
        when(hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(null);
        ConversationPurgeService scoped = serviceWithRealFacts(factsRedis, hashes, factZsets);

        ConversationPurgeService.PurgeOutcome outcome = scoped.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("meta");
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void nullTurnRangeRetriesWithoutFinishOrDueRemoval() {
        StringRedisTemplate factsRedis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        ZSetOperations<String, String> factZsets = mock(ZSetOperations.class);
        Map<Object, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", "1");
        meta.put("userId", "101");
        meta.put("epoch", String.valueOf(EPOCH));
        when(hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);
        ConversationPurgeService scoped = serviceWithRealFacts(factsRedis, hashes, factZsets);
        when(factZsets.range(ConversationFactStore.turnsKey(CID), 0L, 63L)).thenReturn(null);

        ConversationPurgeService.PurgeOutcome outcome = scoped.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("turn");
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
    }

    private ConversationPurgeService serviceWithRealFacts(StringRedisTemplate factsRedis,
                                                          HashOperations<String, Object, Object> hashes,
                                                          ZSetOperations<String, String> factZsets) {
        when(factsRedis.opsForHash()).thenReturn(hashes);
        when(factsRedis.opsForZSet()).thenReturn(factZsets);
        when(factsRedis.countExistingKeys(any())).thenReturn(0L);
        when(factsRedis.delete(anyString())).thenReturn(false);
        when(factZsets.range(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        stubEmptyRunIndex(factsRedis);
        ConversationFactStore realFacts = new ConversationFactStore(factsRedis, new AiProperties(),
                Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneOffset.UTC));
        return new ConversationPurgeService(this.redis, realFacts, this.guard, this.runs, this.recovery,
                this.due, this.clock);
    }

    @Test
    void guardOnlyResidualContentDeleteFailureDoesNotFinishOrRemoveDue() {
        FakeFactRedis factRedis = new FakeFactRedis();
        factRedis.putStringValue(ConversationFactStore.guardKey(CID), "PURGING:" + EPOCH + ":1");
        factRedis.putStringValue(ConversationFactStore.runCountKey(CID), "0");
        factRedis.putHashValue(ConversationFactStore.pendingKey(CID), "card-1", "{}");
        factRedis.setFailDeleteContaining(":pending");
        ConversationFactStore realFacts = new ConversationFactStore(factRedis.redis, new AiProperties(),
                Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneOffset.UTC));
        ConversationPurgeService scoped = new ConversationPurgeService(this.redis, realFacts, this.guard,
                this.runs, this.recovery, this.due, this.clock);

        ConversationPurgeService.PurgeOutcome outcome = scoped.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("pending");
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void purgedGuardWithLeftoverDueIsReclaimedIdempotently() {
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(0,
                        new ConversationPurgeGuard.GuardState("PURGED", EPOCH, 1L)));
        when(this.facts.delete(CID, EPOCH)).thenReturn(PurgeResult.completed(0));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(outcome.deletedKeys()).isZero();
        verify(this.facts).delete(CID, EPOCH);
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due).remove(CID);
    }

    @Test
    void purgedGuardWithResidualContentReDeletesBeforeDueRemoval() {
        FakeFactRedis factRedis = new FakeFactRedis();
        factRedis.putStringValue(ConversationFactStore.guardKey(CID), "PURGED:" + EPOCH + ":1");
        factRedis.putStringValue(ConversationFactStore.runCountKey(CID), "0");
        factRedis.putHashValue(ConversationFactStore.pendingKey(CID), "card-1", "{}");
        factRedis.putHashValue(ConversationFactStore.summaryKey(CID), "view", "s");
        factRedis.putHashValue(ConversationFactStore.feedbackKey(CID), "m1", "{}");
        factRedis.putHashValue(ConversationFactStore.artifactRefsKey(CID), "file-1", "{}");
        ConversationFactStore realFacts = new ConversationFactStore(factRedis.redis, new AiProperties(),
                Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneOffset.UTC));
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(0,
                        new ConversationPurgeGuard.GuardState("PURGED", EPOCH, 1L)));
        ConversationPurgeService scoped = new ConversationPurgeService(this.redis, realFacts, this.guard,
                this.runs, this.recovery, this.due, this.clock);

        ConversationPurgeService.PurgeOutcome outcome = scoped.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(outcome.deletedKeys()).isGreaterThanOrEqualTo(4);
        assertThat(factRedis.redis.hasKey(ConversationFactStore.pendingKey(CID))).isFalse();
        assertThat(factRedis.redis.hasKey(ConversationFactStore.summaryKey(CID))).isFalse();
        assertThat(factRedis.redis.hasKey(ConversationFactStore.feedbackKey(CID))).isFalse();
        assertThat(factRedis.redis.hasKey(ConversationFactStore.artifactRefsKey(CID))).isFalse();
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due).remove(CID);
    }

    @Test
    void purgedGuardResidualDeleteFailureRetriesWithoutDueRemoval() {
        FakeFactRedis factRedis = new FakeFactRedis();
        factRedis.putStringValue(ConversationFactStore.guardKey(CID), "PURGED:" + EPOCH + ":1");
        factRedis.putStringValue(ConversationFactStore.runCountKey(CID), "0");
        factRedis.putHashValue(ConversationFactStore.pendingKey(CID), "card-1", "{}");
        factRedis.setFailDeleteContaining(":pending");
        ConversationFactStore realFacts = new ConversationFactStore(factRedis.redis, new AiProperties(),
                Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneOffset.UTC));
        when(this.guard.acquire(eq(CID), eq(EPOCH), eq(1L), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(0,
                        new ConversationPurgeGuard.GuardState("PURGED", EPOCH, 1L)));
        ConversationPurgeService scoped = new ConversationPurgeService(this.redis, realFacts, this.guard,
                this.runs, this.recovery, this.due, this.clock);

        ConversationPurgeService.PurgeOutcome outcome = scoped.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("pending");
        assertThat(factRedis.redis.hasKey(ConversationFactStore.pendingKey(CID))).isTrue();
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
    }

    @Test
    void guardPttlFailureRetriesWithoutDueRemoval() {
        when(this.guard.finish(CID, EPOCH, 1L)).thenReturn(false);

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("PURGED");
        verify(this.due, never()).remove(CID);
    }

    @Test
    void guardFinishFailureRetriesWithoutDueRemoval() {
        when(this.guard.finish(CID, EPOCH, 1L)).thenReturn(false);

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("PURGED");
        verify(this.due, never()).remove(CID);
    }

    @Test
    void dueStillPresentAfterRemoveRetries() {
        when(this.zsets.score(SessionDueIndex.DUE_KEY, CID)).thenReturn(1.0);

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("DUE");
    }

    @Test
    void invalidGuardParsesAsCorrupt() {
        assertThat(ConversationPurgeGuard.parse("not-a-guard").corrupt()).isTrue();
        assertThat(ConversationPurgeGuard.parse("PURGING:x:1").corrupt()).isTrue();
    }

    @Test
    void exactlyHundredRunsProceeds() {
        List<RunStore.IndexedRun> entries = new java.util.ArrayList<>();
        for (int index = 0; index < 100; index++) {
            entries.add(new RunStore.IndexedRun("run-" + index, (double) index));
        }
        when(this.runs.readRunIndexPage(eq(CID), eq("close-active-runs"), isNull(), eq(100)))
                .thenReturn(new RunStore.SessionRunPage(100L, true, entries));
        when(this.runs.readRunIndexHeadPage(CID, 64))
                .thenReturn(new RunStore.SessionRunPage(100L, true, entries.subList(0, 64)));
        when(this.runs.get(anyString())).thenReturn(run(RunSnapshot.DONE));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("RUN_LIMIT");
        verify(this.recovery, never()).expire(anyString(), anyString());
        verify(this.runs, org.mockito.Mockito.times(60)).deleteRun(anyString(), eq(1L), eq(101L));
    }

    @Test
    void sixtyRunsProceedToCompletionWithinOtherKeyBudget() {
        List<RunStore.IndexedRun> entries = new java.util.ArrayList<>();
        for (int index = 0; index < 60; index++) {
            entries.add(new RunStore.IndexedRun("run-" + index, (double) index));
        }
        when(this.runs.readRunIndexPage(eq(CID), eq("close-active-runs"), isNull(), eq(100)))
                .thenReturn(new RunStore.SessionRunPage(60L, true, entries));
        when(this.runs.readRunIndexHeadPage(CID, 64))
                .thenReturn(new RunStore.SessionRunPage(60L, true, entries));
        when(this.runs.get(anyString())).thenReturn(run(RunSnapshot.DONE));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        verify(this.recovery, never()).expire(anyString(), anyString());
        verify(this.runs, org.mockito.Mockito.times(60)).deleteRun(anyString(), eq(1L), eq(101L));
    }

    @Test
    void oneHundredOneRunsFailsClosed() {
        when(this.runs.readRunIndexPage(eq(CID), eq("close-active-runs"), isNull(), eq(100)))
                .thenThrow(new com.example.configmgr.common.AiStateUnavailableException("too many runs"));

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("ACTIVE_RUN_LIMIT");
        verify(this.guard, never()).acquire(anyString(), eq(EPOCH), eq(1L), any(Duration.class));
    }

    @Test
    void runChainUsesOwnerIdentityWithoutExternalContext() {
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(com.example.configmgr.ai.tenant.RequestContextUtils.currentOrNull()).isEqualTo(OWNER);
            return RecoveryExecutionResult.of("EXPIRED", null, CID, RUN);
        }).when(this.recovery).expire(CID, RUN);
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(com.example.configmgr.ai.tenant.RequestContextUtils.currentOrNull()).isEqualTo(OWNER);
            return null;
        }).when(this.runs).deleteRun(RUN, 1L, 101L);

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
    }

    @Test
    void compactionLeaseUsesFactStoreKey() {
        String leaseKey = ConversationFactStore.compactionLeaseKey(CID);
        String fenceKey = ConversationFactStore.compactionLeaseFenceKey(CID);
        String epochKey = com.example.configmgr.ai.run.LeaseService.epochKeyFor(leaseKey);
        when(this.redis.hasKey(anyString())).thenReturn(false);

        this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        verify(this.redis).delete(leaseKey);
        verify(this.redis).delete(fenceKey);
        verify(this.redis).delete(epochKey);
        verify(this.redis).hasKey(leaseKey);
        verify(this.redis).hasKey(fenceKey);
        verify(this.redis).hasKey(epochKey);
        assertThat(leaseKey).isEqualTo(ConversationFactStore.baseKey(CID) + ":compaction-lease");
    }

    @Test
    void compactionResidualKeyRetriesWithoutDueRemoval() {
        when(this.redis.hasKey(anyString())).thenReturn(false);
        String leaseKey = ConversationFactStore.compactionLeaseKey(CID);
        String fenceKey = ConversationFactStore.compactionLeaseFenceKey(CID);
        when(this.redis.hasKey(fenceKey)).thenReturn(true);

        ConversationPurgeService.PurgeOutcome outcome = this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        verify(this.redis).delete(leaseKey);
        verify(this.redis).delete(fenceKey);
        verify(this.redis).delete(com.example.configmgr.ai.run.LeaseService.epochKeyFor(leaseKey));
        verify(this.guard, never()).finish(anyString(), anyLong(), anyLong());
        verify(this.due, never()).remove(anyString());
        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
    }

    @Test
    void runEnumerationIsBounded() {
        this.service.purge(CID, OWNER, EPOCH, EXPIRED_AT, false);

        verify(this.runs).readRunIndexPage(CID, "close-active-runs", null, 100);
        verify(this.runs).readRunIndexHeadPage(CID, 64);
        verify(this.runs).readRunIndexCount(CID);
        verify(this.runs, never()).sessionRunIds(anyString());
        verify(this.runs, never()).activeRunIdsStrict(anyString(),
                org.mockito.ArgumentMatchers.anyInt());
    }

    private static RunSnapshot run(String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN);
        snapshot.setStatus(status);
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private static void stubEmptyRunIndex(StringRedisTemplate template) {
        when(template.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(0L, "0"));
    }
}
