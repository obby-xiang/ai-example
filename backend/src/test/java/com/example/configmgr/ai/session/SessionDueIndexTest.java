package com.example.configmgr.ai.session;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings({"unchecked", "rawtypes"})
class SessionDueIndexTest {

    private static final long NOW_MS = Instant.parse("2026-12-13T00:00:00Z").toEpochMilli();

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final ZSetOperations<String, String> zset = mock(ZSetOperations.class);

    private final Map<String, Double> due = new LinkedHashMap<>();

    private final Map<String, Long> dueTtls = new LinkedHashMap<>();

    private final Set<String> existingKeys = new LinkedHashSet<>();

    private final RedisSessionClock clock = new RedisSessionClock(() -> NOW_MS);

    private SessionDueIndex index;

    @BeforeEach
    void setUp() {
        when(this.redis.opsForZSet()).thenReturn(this.zset);
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    RedisScript<?> script = invocation.getArgument(0);
                    String body = script.getScriptAsString();
                    Object[] all = invocation.getArguments();
                    Object[] args = Arrays.copyOfRange(all, 2, all.length);
                    if (body.contains("DUE_PUT_FORWARD")) {
                        return putForwardScript(body, args);
                    }
                    if (body.contains("DUE_REMOVE_IF_SCORE")) {
                        return removeIfScoreScript(args);
                    }
                    if (body.contains("DUE_REMOVE")) {
                        return removeScript(args);
                    }
                    throw new IllegalStateException("unknown due script");
                });
        when(this.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    double max = ((Number) invocation.getArgument(2)).doubleValue();
                    long limit = ((Number) invocation.getArgument(4)).longValue();
                    List<Map.Entry<String, Double>> ordered = new ArrayList<>(this.due.entrySet());
                    ordered.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
                            .thenComparing(Map.Entry::getKey));
                    Set<ZSetOperations.TypedTuple<String>> out = new LinkedHashSet<>();
                    for (Map.Entry<String, Double> entry : ordered) {
                        if (entry.getValue() <= max && out.size() < limit) {
                            out.add(new DefaultTypedTuple<>(entry.getKey(), entry.getValue()));
                        }
                    }
                    return out;
                });
        when(this.zset.remove(anyString(), any())).thenAnswer(invocation -> {
            String member = String.valueOf((Object) invocation.getArgument(1));
            boolean removed = this.due.remove(member) != null;
            if (this.due.isEmpty()) {
                this.dueTtls.remove(SessionDueIndex.DUE_KEY);
            }
            return removed ? 1L : 0L;
        });
        when(this.redis.hasKey(anyString())).thenAnswer(invocation ->
                this.existingKeys.contains(String.valueOf((Object) invocation.getArgument(0))));
        this.index = new SessionDueIndex(this.redis, this.clock);
    }

    private long putForwardScript(String body, Object[] args) {
        String member = String.valueOf(args[0]);
        double target = Double.parseDouble(String.valueOf(args[1]));
        long graceMs = args.length > 2
                ? Long.parseLong(String.valueOf(args[2]))
                : Duration.ofHours(48).toMillis();
        Double current = this.due.get(member);
        long changed = 0L;
        if (current == null || current < target) {
            this.due.put(member, target);
            changed = 1L;
        }
        if (this.due.isEmpty()) {
            this.dueTtls.remove(SessionDueIndex.DUE_KEY);
            return changed;
        }
        if (!body.contains("TIME") || !body.contains("ZREVRANGE")
                || !body.contains("PTTL") || !body.contains("PEXPIRE")) {
            return changed;
        }
        long latestScore = this.due.values().stream().mapToLong(Double::longValue).max().orElse(0L);
        long targetTtl = Math.max(1L, latestScore + graceMs - NOW_MS);
        long currentTtl = this.dueTtls.getOrDefault(SessionDueIndex.DUE_KEY, -1L);
        if (currentTtl == -1L || currentTtl < targetTtl) {
            this.dueTtls.put(SessionDueIndex.DUE_KEY, targetTtl);
        }
        return changed;
    }

    private long removeIfScoreScript(Object[] args) {
        String member = String.valueOf(args[0]);
        long expectedScore = Long.parseLong(String.valueOf(args[1]));
        Double current = this.due.get(member);
        if (current == null) {
            return 0L;
        }
        if (current.longValue() != expectedScore) {
            return -1L;
        }
        this.due.remove(member);
        if (this.due.isEmpty()) {
            this.dueTtls.remove(SessionDueIndex.DUE_KEY);
        }
        return 1L;
    }

    private long removeScript(Object[] args) {
        String member = String.valueOf(args[0]);
        boolean removed = this.due.remove(member) != null;
        if (this.due.isEmpty()) {
            this.dueTtls.remove(SessionDueIndex.DUE_KEY);
        }
        return removed ? 1L : 0L;
    }

    @Test
    void registerAddsAndOnlyMovesForward() {
        Instant first = Instant.ofEpochMilli(NOW_MS + 10_000L);
        Instant older = Instant.ofEpochMilli(NOW_MS + 5_000L);
        Instant newer = Instant.ofEpochMilli(NOW_MS + 20_000L);

        assertThat(this.index.register("c-1", first)).isTrue();
        assertThat(this.due.get("c-1")).isEqualTo((double) first.toEpochMilli());

        assertThat(this.index.register("c-1", older)).isFalse();
        assertThat(this.due.get("c-1")).isEqualTo((double) first.toEpochMilli());

        assertThat(this.index.register("c-1", newer)).isTrue();
        assertThat(this.due.get("c-1")).isEqualTo((double) newer.toEpochMilli());
    }

    @Test
    void rescheduleForwardDoesNotMoveBackward() {
        Instant first = Instant.ofEpochMilli(NOW_MS + 10_000L);
        Instant earlier = Instant.ofEpochMilli(NOW_MS + 1_000L);
        Instant later = Instant.ofEpochMilli(NOW_MS + 30_000L);

        assertThat(this.index.rescheduleForward("c-1", first)).isTrue();
        assertThat(this.index.rescheduleForward("c-1", earlier)).isFalse();
        assertThat(this.due.get("c-1")).isEqualTo((double) first.toEpochMilli());
        assertThat(this.index.rescheduleForward("c-1", later)).isTrue();
        assertThat(this.due.get("c-1")).isEqualTo((double) later.toEpochMilli());
    }

    @Test
    void findDueUsesRedisClockNowAndLimit() {
        this.due.put("c-before", (double) NOW_MS - 1_000L);
        this.due.put("c-now", (double) NOW_MS);
        this.due.put("c-after", (double) NOW_MS + 1_000L);

        List<SessionDueIndex.DueEntry> rows = this.index.findDue(100);

        assertThat(rows).extracting(SessionDueIndex.DueEntry::conversationId)
                .containsExactly("c-before", "c-now");
        assertThat(rows).extracting(SessionDueIndex.DueEntry::expiresAtEpochMs)
                .containsExactly(NOW_MS - 1_000L, NOW_MS);
        verify(this.zset).rangeByScoreWithScores(eq(SessionDueIndex.DUE_KEY),
                eq(Double.NEGATIVE_INFINITY), eq((double) NOW_MS), eq(0L), eq(100L));
    }

    @Test
    void findDueRejectsNonPositiveLimitAndCapsAt100() {
        assertThatThrownBy(() -> this.index.findDue(0))
                .isInstanceOf(IllegalArgumentException.class);

        this.index.findDue(101);

        verify(this.zset).rangeByScoreWithScores(eq(SessionDueIndex.DUE_KEY),
                anyDouble(), anyDouble(), eq(0L), eq(100L));
    }

    @Test
    void removeIsIdempotent() {
        this.due.put("c-1", 1.0);
        this.due.put("c-2", 2.0);

        assertThat(this.index.remove("c-1")).isTrue();
        assertThat(this.index.remove("c-1")).isFalse();
        assertThat(this.due).containsOnlyKeys("c-2");
    }

    @Test
    void removeOrphansDropsMembersWithoutMetaAndGuard() {
        this.due.put("c-orphan", (double) NOW_MS);
        this.due.put("c-meta", (double) NOW_MS);
        this.due.put("c-guard", (double) NOW_MS);
        this.existingKeys.add(ConversationFactStore.baseKey("c-meta") + ":meta");
        this.existingKeys.add(ConversationFactStore.baseKey("c-guard") + ":guard");

        SessionDueIndex.OrphanSweepResult result = this.index.removeOrphans(100);

        assertThat(result.scanned()).isEqualTo(3);
        assertThat(result.removed()).isEqualTo(1);
        assertThat(this.due).containsOnlyKeys("c-meta", "c-guard");
    }

    @Test
    void removeOrphansIsBoundedByLimit() {
        this.due.put("c-1", (double) NOW_MS);
        this.due.put("c-2", (double) NOW_MS);
        this.due.put("c-3", (double) NOW_MS);

        SessionDueIndex.OrphanSweepResult result = this.index.removeOrphans(1);

        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.removed()).isEqualTo(1);
        assertThat(this.due).hasSize(2);
    }

    @Test
    void orphanCheckFailsClosedWhenRedisCannotAnswer() {
        this.due.put("c-1", (double) NOW_MS);
        when(this.redis.hasKey(anyString())).thenReturn(null);

        assertThatThrownBy(() -> this.index.removeOrphans(100))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.due).containsKey("c-1");
    }

    @Test
    void redisFailureIsObservable() {
        when(this.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.index.findDue(100))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void blankConversationIdIsRejected() {
        assertThatThrownBy(() -> this.index.register(" ", Instant.ofEpochMilli(NOW_MS)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> this.index.remove(""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void registerCreatesDueTtlAtLatestScorePlus48h() {
        this.index.register("c-1", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(1).toMillis()));

        assertThat(this.dueTtls).containsKey(SessionDueIndex.DUE_KEY);
        assertThat(this.dueTtls.get(SessionDueIndex.DUE_KEY))
                .isEqualTo(Duration.ofHours(49).toMillis());
    }

    @Test
    void registerEarlierScoreDoesNotShortenDueTtl() {
        this.index.register("c-1", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(10).toMillis()));
        assertThat(this.dueTtls).containsKey(SessionDueIndex.DUE_KEY);
        long before = this.dueTtls.get(SessionDueIndex.DUE_KEY);

        this.index.register("c-2", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(1).toMillis()));

        assertThat(this.dueTtls.get(SessionDueIndex.DUE_KEY)).isEqualTo(before);
    }

    @Test
    void registerLaterScoreExtendsDueTtl() {
        this.index.register("c-1", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(1).toMillis()));
        assertThat(this.dueTtls).containsKey(SessionDueIndex.DUE_KEY);
        long before = this.dueTtls.get(SessionDueIndex.DUE_KEY);

        this.index.register("c-2", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(2).toMillis()));

        assertThat(this.dueTtls.get(SessionDueIndex.DUE_KEY))
                .isEqualTo(before + Duration.ofHours(1).toMillis());
    }

    @Test
    void dueTtlExtendsWhenExistingTtlIsShorter() {
        this.due.put("c-1", (double) (NOW_MS + Duration.ofHours(1).toMillis()));
        this.dueTtls.put(SessionDueIndex.DUE_KEY, Duration.ofHours(10).toMillis());

        this.index.register("c-2", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(2).toMillis()));

        assertThat(this.dueTtls.get(SessionDueIndex.DUE_KEY))
                .isEqualTo(Duration.ofHours(50).toMillis());
    }

    @Test
    void dueTtlNeverShrinksBelowExistingTtl() {
        this.due.put("c-1", (double) (NOW_MS + Duration.ofHours(1).toMillis()));
        long existing = Duration.ofHours(100).toMillis();
        this.dueTtls.put(SessionDueIndex.DUE_KEY, existing);

        this.index.register("c-2", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(2).toMillis()));

        assertThat(this.dueTtls.get(SessionDueIndex.DUE_KEY)).isEqualTo(existing);
    }

    @Test
    void removeLastMemberDeletesDueKeyAndTtl() {
        this.index.register("c-1", Instant.ofEpochMilli(NOW_MS + Duration.ofHours(1).toMillis()));
        assertThat(this.dueTtls).containsKey(SessionDueIndex.DUE_KEY);

        assertThat(this.index.remove("c-1")).isTrue();

        assertThat(this.due).isEmpty();
        assertThat(this.dueTtls).doesNotContainKey(SessionDueIndex.DUE_KEY);
    }

    @Test
    void orphanRemovalDoesNotDeleteScoreAdvancedAfterQuery() {
        this.due.put("c-1", (double) NOW_MS);
        when(this.redis.hasKey(anyString())).thenAnswer(invocation -> {
            String key = String.valueOf((Object) invocation.getArgument(0));
            if (key.endsWith(":meta")) {
                this.due.put("c-1", (double) (NOW_MS + Duration.ofMinutes(1).toMillis()));
            }
            return false;
        });

        SessionDueIndex.OrphanSweepResult result = this.index.removeOrphans(100);

        assertThat(result.scanned()).isEqualTo(1);
        assertThat(result.removed()).isZero();
        assertThat(this.due.get("c-1"))
                .isEqualTo((double) (NOW_MS + Duration.ofMinutes(1).toMillis()));
    }

    @Test
    void findDueNullResultFailsClosed() {
        when(this.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(null);

        assertThatThrownBy(() -> this.index.findDue(100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void findDueNullTupleFailsClosed() {
        Set<ZSetOperations.TypedTuple<String>> rows = new LinkedHashSet<>();
        rows.add(null);
        when(this.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(rows);

        assertThatThrownBy(() -> this.index.findDue(100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void findDueIncompleteTupleFailsClosed() {
        Set<ZSetOperations.TypedTuple<String>> rows = new LinkedHashSet<>();
        rows.add(new DefaultTypedTuple<>("c-1", null));
        when(this.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(rows);

        assertThatThrownBy(() -> this.index.findDue(100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void removeNullResultFailsClosed() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(null);

        assertThatThrownBy(() -> this.index.remove("c-1"))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void registerRedisFailureIsObservable() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.index.register("c-1", Instant.ofEpochMilli(NOW_MS)))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void removeRedisFailureIsObservable() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.index.remove("c-1"))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }
}
