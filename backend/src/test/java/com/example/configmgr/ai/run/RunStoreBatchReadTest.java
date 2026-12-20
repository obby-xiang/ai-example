package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings({ "unchecked", "rawtypes" })
class RunStoreBatchReadTest {

    private static final String SESSION = "s-batch-read";

    @Test
    void activeRunIdsFallsBackPerRunWhenStatesPipelineIsUnavailable() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            Fixture fixture = new Fixture();
            String activeId = "run-state-active";
            String doneId = "run-state-done";
            fixture.stubActiveOrder(activeId, doneId);
            fixture.stubPipelineCalls(new Object[] { null });
            when(fixture.values.get(fixture.store.runStateKey(activeId))).thenReturn(RunSnapshot.RUNNING);
            when(fixture.values.get(fixture.store.runStateKey(doneId))).thenReturn(RunSnapshot.DONE);

            Set<String> active = fixture.store.activeRunIds(SESSION);

            assertThat(active).containsExactly(activeId);
            verify(fixture.redis, times(1)).executePipelined(any(RedisCallback.class));
            verify(fixture.values).get(fixture.store.runStateKey(activeId));
            verify(fixture.values).get(fixture.store.runStateKey(doneId));
            verify(fixture.values, never()).get(fixture.store.runKey(activeId));
            verify(fixture.values, never()).get(fixture.store.runKey(doneId));
        }
    }

    @Test
    void activeRunIdsKeepsParsedStatusesAndMarksOnlyMissingUnknownWhenSnapshotPipelineIsUnavailable() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            Fixture fixture = new Fixture();
            String doneId = "run-resolved-done";
            String missingId = "run-missing-state";
            String activeId = "run-resolved-active";
            fixture.stubActiveOrder(doneId, missingId, activeId);
            fixture.stubPipelineCalls(new Object[] {
                    Arrays.asList(RunSnapshot.DONE, null, RunSnapshot.RUNNING),
                    null
            });

            Set<String> active = fixture.store.activeRunIds(SESSION);

            assertThat(active).containsExactly(missingId, activeId);
            verify(fixture.redis, times(2)).executePipelined(any(RedisCallback.class));
            verifyNoInteractions(fixture.values);
        }
    }

    @Test
    void activeRunIdsCoversMissingGoneUnknownAndInsertionOrder() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            Fixture fixture = new Fixture();
            String stateActive = "run-state-active";
            String stateDone = "run-state-done";
            String snapshotActive = "run-snapshot-active";
            String snapshotGone = "run-snapshot-gone";
            String snapshotUnknown = "run-snapshot-unknown";
            fixture.stubActiveOrder(stateActive, stateDone, snapshotActive, snapshotGone, snapshotUnknown);
            fixture.stubPipelineCalls(new Object[] {
                    Arrays.asList(RunSnapshot.RUNNING, RunSnapshot.CANCELLED, null, "  ", null),
                    Arrays.asList("{\"status\":\"SUSPENDED\"}", null, "{}")
            });

            Set<String> active = fixture.store.activeRunIds(SESSION);

            assertThat(active).containsExactly(stateActive, snapshotActive, snapshotUnknown);
            verify(fixture.redis, times(2)).executePipelined(any(RedisCallback.class));
            verifyNoInteractions(fixture.values);
        }
    }

    @Test
    void activeRunIdsTreatsShortStatesPipelineResultAsUnavailableAndFallsBackPerRun() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            Fixture fixture = new Fixture();
            String activeId = "run-short-state-active";
            String doneId = "run-short-state-done";
            fixture.stubActiveOrder(activeId, doneId);
            fixture.stubPipelineCalls(new Object[] { List.of(RunSnapshot.RUNNING) });
            when(fixture.values.get(fixture.store.runStateKey(activeId))).thenReturn(RunSnapshot.RUNNING);
            when(fixture.values.get(fixture.store.runStateKey(doneId))).thenReturn(RunSnapshot.DONE);

            Set<String> active = fixture.store.activeRunIds(SESSION);

            assertThat(active).containsExactly(activeId);
            verify(fixture.redis, times(1)).executePipelined(any(RedisCallback.class));
            verify(fixture.values).get(fixture.store.runStateKey(activeId));
            verify(fixture.values).get(fixture.store.runStateKey(doneId));
        }
    }

    @Test
    void activeRunIdsMarksMissingUnknownWhenSnapshotPipelineReturnsShortList() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            Fixture fixture = new Fixture();
            String activeId = "run-resolved-active";
            String doneId = "run-resolved-done";
            String missingA = "run-missing-a";
            String missingB = "run-missing-b";
            fixture.stubActiveOrder(activeId, doneId, missingA, missingB);
            fixture.stubPipelineCalls(new Object[] {
                    Arrays.asList(RunSnapshot.RUNNING, RunSnapshot.DONE, null, null),
                    List.of("{\"status\":\"DONE\"}")
            });

            Set<String> active = fixture.store.activeRunIds(SESSION);

            assertThat(active).containsExactly(activeId, missingA, missingB);
            verify(fixture.redis, times(2)).executePipelined(any(RedisCallback.class));
            verifyNoInteractions(fixture.values);
        }
    }

    @Test
    void recoveryDueRecordsAfterUsesLegacyKeySameScoreCursorAndNextUpQuery() {
        ZSetFixture zset = new ZSetFixture();
        zset.add(RunStore.RECOVERY_DUE_INDEX, "1/101/run-a", 1000d);
        zset.add(RunStore.RECOVERY_DUE_INDEX, "1/101/run-b", 1000d);
        zset.add(RunStore.RECOVERY_DUE_INDEX, "1/101/run-c", 1000d);
        zset.add(RunStore.RECOVERY_DUE_INDEX, "1/101/run-late", 2000d);
        RunStore store = storeWithZSet(zset);

        List<RunStore.RecoveryCandidate> result =
                store.recoveryDueRecordsAfter(3000L, 1000L, "1/101/run-a", 10);

        assertThat(result).containsExactly(
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(1L, 101L, "run-b"), 1000L, "1/101/run-b"),
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(1L, 101L, "run-c"), 1000L, "1/101/run-c"),
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(1L, 101L, "run-late"), 2000L,
                        "1/101/run-late"));
        assertThat(zset.queries).containsExactly(
                new Query(RunStore.RECOVERY_DUE_INDEX, 1000d, 1000d, 0L, 256L),
                new Query(RunStore.RECOVERY_DUE_INDEX, Math.nextUp(1000d), 3000d, 0L, 8L));
    }

    @Test
    void recoveryDueRecordsAfterUsesIdentityKeyWhenRequestContextIsPresent() {
        ZSetFixture zset = new ZSetFixture();
        String identityKey = RunStore.RECOVERY_DUE_IDENTITY_PREFIX + "7:88";
        zset.add(identityKey, "run-x", 500d);
        zset.add(identityKey, "run-y", 500d);
        zset.add(RunStore.RECOVERY_DUE_INDEX, "9/99/legacy", 500d);
        RunStore store = storeWithZSet(zset);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(7L, 88L)) {
            List<RunStore.RecoveryCandidate> firstPage = store.recoveryDueRecordsAfter(1000L, 0L, null, 5);

            assertThat(firstPage).containsExactly(
                    new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(7L, 88L, "run-x"), 500L, "run-x"),
                    new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(7L, 88L, "run-y"), 500L, "run-y"));
            assertThat(zset.queries).containsExactly(
                    new Query(identityKey, Double.NEGATIVE_INFINITY, 1000d, 0L, 5L));

            zset.queries.clear();
            List<RunStore.RecoveryCandidate> cursorPage =
                    store.recoveryDueRecordsAfter(1000L, 500L, "run-a", 5);

            assertThat(cursorPage).containsExactly(
                    new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(7L, 88L, "run-x"), 500L, "run-x"),
                    new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(7L, 88L, "run-y"), 500L, "run-y"));
            assertThat(zset.queries).containsExactly(
                    new Query(identityKey, 500d, 500d, 0L, 256L),
                    new Query(identityKey, Math.nextUp(500d), 1000d, 0L, 3L));
        }
    }

    @Test
    void recoveryDueRecordsAfterSkips256RawPageOfOldMembersAndInvalidRefsThenHonorsLimit() {
        ZSetFixture zset = new ZSetFixture();
        for (int i = 0; i < 128; i++) {
            zset.add(RunStore.RECOVERY_DUE_INDEX, String.format("9/0/old-%03d", i), 1000d);
        }
        for (int i = 0; i < 128; i++) {
            zset.add(RunStore.RECOVERY_DUE_INDEX, String.format("9/x/bad-%03d", i), 1000d);
        }
        for (int i = 0; i < 3; i++) {
            zset.add(RunStore.RECOVERY_DUE_INDEX, "9999999/1/run-new-" + i, 1000d);
        }
        RunStore store = storeWithZSet(zset);

        List<RunStore.RecoveryCandidate> result =
                store.recoveryDueRecordsAfter(3000L, 1000L, "9/0/zzz", 2);

        assertThat(result).containsExactly(
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(9999999L, 1L, "run-new-0"), 1000L,
                        "9999999/1/run-new-0"),
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(9999999L, 1L, "run-new-1"), 1000L,
                        "9999999/1/run-new-1"));
        assertThat(zset.queries).containsExactly(
                new Query(RunStore.RECOVERY_DUE_INDEX, 1000d, 1000d, 0L, 256L),
                new Query(RunStore.RECOVERY_DUE_INDEX, 1000d, 1000d, 256L, 256L));
    }

    @Test
    void recoveryCandidatesPreserveNonCanonicalRawMemberVerbatim() {
        ZSetFixture zset = new ZSetFixture();
        zset.add(RunStore.RECOVERY_DUE_INDEX, "01/1/run-weird-a", 1000d);
        zset.add(RunStore.RECOVERY_DUE_INDEX, "01/1/run-weird-b", 1000d);
        RunStore store = storeWithZSet(zset);

        List<RunStore.RecoveryCandidate> due = store.recoveryDueRecords(3000L, 10);
        assertThat(due).containsExactly(
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(1L, 1L, "run-weird-a"), 1000L,
                        "01/1/run-weird-a"),
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(1L, 1L, "run-weird-b"), 1000L,
                        "01/1/run-weird-b"));

        List<RunStore.RecoveryCandidate> next = store.recoveryDueRecordsAfter(3000L, 1000L,
                "01/1/run-weird-a", 10);
        assertThat(next).containsExactly(
                new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(1L, 1L, "run-weird-b"), 1000L,
                        "01/1/run-weird-b"));
    }

    private static RunStore storeWithZSet(ZSetFixture zset) {
        Fixture fixture = new Fixture();
        when(fixture.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenAnswer(zset.answer());
        return fixture.store;
    }

    private static final class Fixture {

        private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

        private final ValueOperations<String, String> values = mock(ValueOperations.class);

        private final ZSetOperations<String, String> zset = mock(ZSetOperations.class);

        private final RunStore store;

        private Fixture() {
            when(this.redis.opsForValue()).thenReturn(this.values);
            when(this.redis.opsForZSet()).thenReturn(this.zset);
            this.store = new RunStore(this.redis, new AiProperties());
        }

        private void stubActiveOrder(String... runIds) {
            Set<ZSetOperations.TypedTuple<String>> ordered = new LinkedHashSet<>();
            double score = runIds.length;
            for (String runId : runIds) {
                ordered.add(ZSetOperations.TypedTuple.of(runId, score--));
            }
            when(this.zset.reverseRangeWithScores(eq(this.store.sessionActiveKey(SESSION)), anyLong(), anyLong()))
                    .thenReturn(ordered);
        }

        private void stubPipelineCalls(Object... responses) {
            List<Object> queue = new ArrayList<>(Arrays.asList(responses));
            doAnswer(invocation -> queue.isEmpty() ? null : queue.remove(0))
                    .when(this.redis).executePipelined(any(RedisCallback.class));
        }
    }

    private static final class ZSetFixture {

        private final Map<String, List<ScoredMember>> entries = new HashMap<>();

        private final List<Query> queries = new ArrayList<>();

        private void add(String key, String member, double score) {
            List<ScoredMember> members = this.entries.computeIfAbsent(key, ignored -> new ArrayList<>());
            members.add(new ScoredMember(member, score));
            members.sort(Comparator.comparingDouble(ScoredMember::score).thenComparing(ScoredMember::member));
        }

        private Answer<Set<ZSetOperations.TypedTuple<String>>> answer() {
            return invocation -> {
                String key = invocation.getArgument(0);
                double min = invocation.getArgument(1);
                double max = invocation.getArgument(2);
                long offset = invocation.getArgument(3);
                long limit = invocation.getArgument(4);
                this.queries.add(new Query(key, min, max, offset, limit));
                Set<ZSetOperations.TypedTuple<String>> out = new LinkedHashSet<>();
                long matched = 0;
                for (ScoredMember entry : this.entries.getOrDefault(key, List.of())) {
                    if (entry.score() < min || entry.score() > max) {
                        continue;
                    }
                    long index = matched++;
                    if (index < offset) {
                        continue;
                    }
                    if (out.size() >= limit) {
                        break;
                    }
                    out.add(ZSetOperations.TypedTuple.of(entry.member(), entry.score()));
                }
                return out;
            };
        }
    }

    private record ScoredMember(String member, double score) {
    }

    private record Query(String key, double min, double max, long offset, long limit) {
    }
}
