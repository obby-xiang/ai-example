package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 共享调度键同槽与活动/due/续期/条件删除契约。
 */
class KbScheduleStoreContractTest {

    @Test
    void allScheduleKeysShareTheSameSlotAndExactNames() {
        List<String> keys = List.of(
                KbScheduleStore.ACTIVE_KEY,
                KbScheduleStore.DUE_KEY,
                KbScheduleStore.LAST_REFRESH_KEY,
                KbScheduleStore.LEADER_LEASE_KEY,
                KbScheduleStore.LEADER_FENCE_KEY);
        assertThat(keys).containsExactly(
                "kb:cache:{kb:schedule}:active",
                "kb:cache:{kb:schedule}:due",
                "kb:cache:{kb:schedule}:last-refresh",
                "kb:cache:{kb:schedule}:lease",
                "kb:cache:{kb:schedule}:fence");
        assertThat(keys).allMatch(key -> key.contains("{kb:schedule}"));
    }

    @Test
    void dueUsesAddIfAbsentThenLeaderAdvancesAndConditionalRemovalProtectsRenewedMember() {
        InMemoryKbScheduleStore store = new InMemoryKbScheduleStore();
        store.registerActivity(1L, 100L);
        store.registerActivity(2L, 100L);
        store.advanceDue(1L, 500L);
        store.registerActivity(1L, 200L);
        assertThat(store.dueBefore(300L, 10)).extracting(KbScheduleStore.DueTenant::tenantId)
                .containsExactly(2L);
        store.registerActivity(2L, 300L);
        store.registerActivity(3L, 100L);
        assertThat(store.expiredActive(150L, 10)).extracting(KbScheduleStore.ActiveTenant::tenantId)
                .containsExactly(3L);
        assertThat(store.removeInactiveIfScore(1L, 100L)).as("score 已变化不得误删").isFalse();
        assertThat(store.removeInactiveIfScore(1L, 200L)).isTrue();
        assertThat(store.active).containsKeys(2L, 3L);
        assertThat(store.due).containsKeys(2L, 3L);
    }

    @Test
    void dueAndExpiredOrderTiesLexicographicallyByMemberLikeRedisZset() {
        InMemoryKbScheduleStore store = new InMemoryKbScheduleStore();
        store.registerActivity(2L, 100L);
        store.registerActivity(10L, 100L);
        store.due.put(2L, 100.0);
        store.due.put(10L, 100.0);
        store.active.put(2L, 50.0);
        store.active.put(10L, 50.0);
        assertThat(store.dueBefore(100L, 10)).extracting(KbScheduleStore.DueTenant::tenantId)
                .containsExactly(10L, 2L);
        assertThat(store.expiredActive(100L, 10)).extracting(KbScheduleStore.ActiveTenant::tenantId)
                .containsExactly(10L, 2L);
    }

    @Test
    void bareOrExpiredActiveDoesNotCreateLastRefreshField() {
        InMemoryKbScheduleStore store = new InMemoryKbScheduleStore();
        store.active.put(5L, 100.0); // 存在但无 TTL，等价 Redis PTTL=-1
        store.touchLastRefreshAttempt(5L, 200L);
        assertThat(store.lastRefresh).doesNotContainKey(5L);

        store.registerActivity(6L, 100L); // 有 24h TTL
        store.touchLastRefreshAttempt(6L, 200L);
        assertThat(store.lastRefresh).containsEntry(6L, 200L);

        store.registerActivity(7L, 100L);
        store.activeExpireAt(7L, 150L); // 边界到期/已过期
        store.touchLastRefreshAttempt(7L, 150L);
        assertThat(store.lastRefresh).doesNotContainKey(7L);
    }

    @Test
    void lastRefreshKeyTtlOnlyGrowsAndIsNeverShortenedByAnotherTenantTouch() {
        InMemoryKbScheduleStore store = new InMemoryKbScheduleStore();
        store.registerActivity(1L, 100L);
        store.touchLastRefreshAttempt(1L, 110L);
        long afterFirst = store.lastRefreshKeyExpiresAt();
        assertThat(afterFirst).isEqualTo(100L + KbScheduleStore.ACTIVITY_TTL_MILLIS);

        store.registerActivity(2L, 5_000L);
        store.touchLastRefreshAttempt(2L, 5_010L);
        long afterSecond = store.lastRefreshKeyExpiresAt();
        assertThat(afterSecond).isEqualTo(5_000L + KbScheduleStore.ACTIVITY_TTL_MILLIS)
                .isGreaterThan(afterFirst);

        // tenant 1 的 active 剩余 TTL 更短：touch 只能延不能缩短共享 HASH 键 TTL。
        store.touchLastRefreshAttempt(1L, 5_100L);
        assertThat(store.lastRefreshKeyExpiresAt()).isEqualTo(afterSecond);
    }
}
