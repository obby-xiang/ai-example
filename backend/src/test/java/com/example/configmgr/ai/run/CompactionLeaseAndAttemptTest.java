package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CompactionLeaseAndAttemptTest {

    private static final String SESSION = "s-attempt";

    private static final String RUN = TestRunIds.of(SESSION, "attempt-1");

    private final AiProperties properties = new AiProperties();

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    @Test
    void compactionLeaseSingleOwnerCreatedTrueAndCompareDelete() {
        LeaseService leases = new LeaseService(this.fake.redis, this.properties);
        String key = ConversationFactStore.compactionLeaseKey(SESSION);
        String fenceKey = ConversationFactStore.compactionLeaseFenceKey(SESSION);
        assertThat(LeaseService.epochKeyFor(key)).isNotNull();
        assertThat(ConversationFactStore.COMPACTION_LEASE_TTL).isEqualTo(java.time.Duration.ofSeconds(60));
        assertThat(ConversationFactStore.COMPACTION_LEASE_RENEW_INTERVAL)
                .isEqualTo(java.time.Duration.ofSeconds(20));

        LeaseService.AcquireResult first = leases.acquireFenced(key, fenceKey,
                ConversationFactStore.COMPACTION_LEASE_TTL, "owner-a");
        assertThat(first.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);
        assertThat(first.created()).isTrue();
        assertThat(first.lease()).isNotNull();
        LeaseService.AcquireResult second = leases.acquireFenced(key, fenceKey,
                ConversationFactStore.COMPACTION_LEASE_TTL, "owner-b");
        assertThat(second.outcome()).isEqualTo(LeaseService.AcquireOutcome.HELD_ELSEWHERE);
        assertThat(second.created()).isFalse();

        assertThat(leases.release(first.lease())).isTrue();
        assertThat(this.fake.strings).doesNotContainKey(key);
        assertThat(this.fake.strings).containsKey(fenceKey);
        assertThat(leases.release(first.lease())).isFalse();
    }

    @Test
    void runCompactionCountersAreAtomicAndIndependent() throws Exception {
        LeaseService leases = mock(LeaseService.class);
        when(leases.heldEpoch(anyString())).thenReturn(1L);
        RunStore store = new RunStore(this.fake.redis, this.properties, leases);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot snapshot = new RunSnapshot();
            snapshot.setRunId(RUN);
            snapshot.setSessionId(SESSION);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setStatus(RunSnapshot.RUNNING);
            String runKey = RunStore.runScopedKey(RunStore.RUN_PREFIX, RUN);
            this.fake.strings.put(runKey,
                    com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
            this.fake.expiries.put(runKey, java.time.Duration.ofMinutes(10));
            this.fake.strings.put(store.fenceKey(RUN), "1");
            ClaimToken claim = new ClaimToken("claim-owner", 2L, Instant.now());
            this.fake.strings.put(ClaimCoordinator.claimKey(SESSION), "2|claim-owner");

            assertThat(store.tryConsumeAutoCompactionAttempt(RUN, claim)).isTrue();
            assertThat(store.tryConsumeAutoCompactionAttempt(RUN, claim)).isFalse();
            assertThat(store.tryConsumeOverflowCompactionAttempt(RUN, claim)).isTrue();
            assertThat(store.tryConsumeOverflowCompactionAttempt(RUN, claim)).isFalse();
            assertThat(store.tryConsumeAutoCompactionAttempt(RUN, new ClaimToken("other", 2L, Instant.now())))
                    .isFalse();

            Map<?, ?> persisted = readSnapshot(runKey);
            assertThat(((Number) persisted.get("autoCompactionAttempts")).intValue()).isEqualTo(1);
            assertThat(((Number) persisted.get("overflowCompactionAttempts")).intValue()).isEqualTo(1);
        }
    }

    @Test
    void consumeRejectsNullOrWrongClaimAndMissingSnapshotTtl() throws Exception {
        LeaseService leases = mock(LeaseService.class);
        when(leases.heldEpoch(anyString())).thenReturn(1L);
        RunStore store = new RunStore(this.fake.redis, this.properties, leases);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot snapshot = new RunSnapshot();
            snapshot.setRunId(RUN);
            snapshot.setSessionId(SESSION);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setStatus(RunSnapshot.RUNNING);
            String runKey = RunStore.runScopedKey(RunStore.RUN_PREFIX, RUN);
            String json = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
            this.fake.strings.put(runKey, json);
            this.fake.strings.put(store.fenceKey(RUN), "1");
            this.fake.strings.put(ClaimCoordinator.claimKey(SESSION), "2|claim-owner");
            ClaimToken good = new ClaimToken("claim-owner", 2L, Instant.now());

            assertThatThrownBy(() -> store.tryConsumeAutoCompactionAttempt(RUN, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(store.tryConsumeAutoCompactionAttempt(RUN,
                    new ClaimToken("wrong-owner", 2L, Instant.now()))).isFalse();
            assertThat(store.tryConsumeAutoCompactionAttempt(RUN,
                    new ClaimToken("claim-owner", 3L, Instant.now()))).isFalse();
            assertThat(((Number) readSnapshot(runKey).get("autoCompactionAttempts")).intValue()).isZero();

            this.fake.expiries.remove(runKey);
            assertThatThrownBy(() -> store.tryConsumeAutoCompactionAttempt(RUN, good))
                    .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
            assertThat(((Number) readSnapshot(runKey).get("autoCompactionAttempts")).intValue()).isZero();
        }
    }

    private Map<?, ?> readSnapshot(String key) {
        try {
            return com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
                    this.fake.strings.get(key), Map.class);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
