package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class RunStoreRecoveryIndexTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "s-recovery";

    private static final String RUN = TestRunIds.of(SESSION, "recovery-1");

    private final AiProperties properties = new AiProperties();

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, this.properties);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void enterIdentity() {
        this.identity = RequestContextUtils.useContext(TENANT, USER);
    }

    @AfterEach
    void leaveIdentity() {
        this.identity.close();
    }

    @Test
    void markRecoveryDueRejectsNewMemberAtCapacityButUpdatesExisting() {
        Map<String, Double> due = this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignored -> new ConcurrentHashMap<>());
        String existing = RunKeyScope.indexMember(TENANT, USER, RUN);
        due.put(existing, 10.0);
        for (int i = 1; i < RunStore.RECOVERY_DUE_CAPACITY; i++) {
            due.put("other-" + i, 10.0);
        }
        assertThat(due).hasSize(RunStore.RECOVERY_DUE_CAPACITY);

        this.store.markRecoveryDue(TENANT, USER, RUN, 500L);

        assertThat(due.get(existing)).isEqualTo(500.0);
        String fresh = TestRunIds.of(SESSION, "recovery-new");
        assertThatThrownBy(() -> this.store.markRecoveryDue(TENANT, USER, fresh, 500L))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(due).doesNotContainKey(RunKeyScope.indexMember(TENANT, USER, fresh));
    }

    @Test
    void markRecoveryDueTtlOnlyIncreases() {
        String member = RunKeyScope.indexMember(TENANT, USER, RUN);
        this.store.markRecoveryDue(TENANT, USER, RUN, 500L);
        Duration longTtl = Duration.ofDays(6);
        this.fake.expiries.put(RunStore.RECOVERY_DUE_INDEX, longTtl);

        this.store.markRecoveryDue(TENANT, USER, RUN, 700L);

        assertThat(this.fake.expiries.get(RunStore.RECOVERY_DUE_INDEX)).isEqualTo(longTtl);
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member)).isEqualTo(700.0);
        this.fake.expiries.put(RunStore.RECOVERY_DUE_INDEX, Duration.ofSeconds(1));
        this.store.markRecoveryDue(TENANT, USER, RUN, 800L);
        assertThat(this.fake.expiries.get(RunStore.RECOVERY_DUE_INDEX))
                .isGreaterThan(Duration.ofSeconds(1));
    }

    @Test
    void indexFirstFailureBlocksDecisionWrite() {
        Map<String, Double> due = this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignored -> new ConcurrentHashMap<>());
        for (int i = 0; i < RunStore.RECOVERY_DUE_CAPACITY; i++) {
            due.put("other-" + i, 10.0);
        }

        assertThatThrownBy(() -> this.store.tryRecordDecision(RUN, "tool-1", PendingToolCall.APPROVED))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.fake.hashTables).doesNotContainKey(this.store.decidedKey(RUN));
    }

    @Test
    void deferScoreCasRequiresMatchingScoreAndForwardOnlyWithoutTtlChange() {
        String member = RunKeyScope.indexMember(TENANT, USER, RUN);
        Map<String, Double> due = this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignored -> new ConcurrentHashMap<>());
        due.put(member, 500.0);
        Duration ttl = Duration.ofMinutes(17);
        this.fake.expiries.put(RunStore.RECOVERY_DUE_INDEX, ttl);
        RunStore.RecoveryCandidate candidate = new RunStore.RecoveryCandidate(member,
                RunKeyScope.parseIndexMember(member), 500L);

        assertThat(this.store.isRecoveryCandidateDeferred(candidate, 500L)).isFalse();
        assertThat(this.store.isRecoveryCandidateDeferred(candidate, 600L)).isTrue();
        assertThat(due.get(member)).isEqualTo(600.0);
        assertThat(this.fake.expiries.get(RunStore.RECOVERY_DUE_INDEX)).isEqualTo(ttl);

        assertThat(this.store.isRecoveryCandidateDeferred(candidate, 700L)).isFalse();
        RunStore.RecoveryCandidate advanced = new RunStore.RecoveryCandidate(member,
                RunKeyScope.parseIndexMember(member), 600L);
        assertThat(this.store.isRecoveryCandidateDeferred(advanced, 550L)).isFalse();
        due.remove(member);
        assertThat(this.store.isRecoveryCandidateDeferred(advanced, 900L)).isFalse();
        assertThat(due).doesNotContainKey(member);
    }

    @Test
    void removeScoreCasRequiresMatchingScore() {
        String member = RunKeyScope.indexMember(TENANT, USER, RUN);
        Map<String, Double> due = this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignored -> new ConcurrentHashMap<>());
        due.put(member, 500.0);
        RunStore.RecoveryCandidate stale = new RunStore.RecoveryCandidate(member,
                RunKeyScope.parseIndexMember(member), 400L);
        RunStore.RecoveryCandidate current = new RunStore.RecoveryCandidate(member,
                RunKeyScope.parseIndexMember(member), 500L);

        assertThat(this.store.isRecoveryCandidateRemoved(stale)).isFalse();
        assertThat(due).containsKey(member);
        assertThat(this.store.isRecoveryCandidateRemoved(current)).isTrue();
        assertThat(due).doesNotContainKey(member);
    }

    @Test
    void recoveryDueRecordsBoundedToHundredAndKeepsRawIllegalMember() {
        Map<String, Double> due = this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignored -> new ConcurrentHashMap<>());
        due.put("illegal-member", 1.0);
        due.put(RunKeyScope.indexMember(TENANT, USER, RUN), 500.0);
        for (int i = 0; i < 101; i++) {
            due.put("tenant/1/user/101/run-" + i, 500.0);
        }

        var candidates = new java.util.ArrayList<RunStore.RecoveryCandidate>();
        try (com.example.configmgr.ai.tenant.RunIdentityScope.Scope ignored =
                     com.example.configmgr.ai.tenant.RunIdentityScope.denied()) {
            candidates.addAll(this.store.recoveryDueRecords(1000L, 100));
            assertThat(this.store.recoveryDueRecords(1000L, 500)).hasSize(100);
        }

        assertThat(candidates).hasSize(100);
        assertThat(candidates).anyMatch(candidate -> "illegal-member".equals(candidate.rawMember())
                && candidate.ref() == null);
    }

    @Test
    void runLeaseReviewAtMsUsesPttlAndFailsClosedOnMissingTtl() {
        String leaseKey = this.store.runLeaseKey(RUN);
        when(this.fake.redis.getExpire(eq(leaseKey), eq(TimeUnit.MILLISECONDS))).thenReturn(-2L);
        assertThat(this.store.runLeaseReviewAtMs(RUN, 1000L)).isEqualTo(1000L);

        when(this.fake.redis.getExpire(eq(leaseKey), eq(TimeUnit.MILLISECONDS))).thenReturn(2500L);
        assertThat(this.store.runLeaseReviewAtMs(RUN, 1000L)).isEqualTo(3500L);

        when(this.fake.redis.getExpire(eq(leaseKey), eq(TimeUnit.MILLISECONDS))).thenReturn(-1L);
        assertThatThrownBy(() -> this.store.runLeaseReviewAtMs(RUN, 1000L))
                .isInstanceOf(AiStateUnavailableException.class);

        when(this.fake.redis.getExpire(eq(leaseKey), eq(TimeUnit.MILLISECONDS))).thenReturn(null);
        assertThatThrownBy(() -> this.store.runLeaseReviewAtMs(RUN, 1000L))
                .isInstanceOf(AiStateUnavailableException.class);
    }
}
