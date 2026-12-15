package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RunStore#recoveryDueRecordsAfter} 的游标分页表征：同分按 member 字典序续接、页容量内不提前
 * 带出更高 score 候选、仅在未满且 {@code afterDueAtMs < nowMs} 时用 {@code Math.nextUp} 补下一页。
 */
class RunStoreRecoveryDueCursorTest {

	private static final long NOW = 10_000L;

	private static final long DUE_A = 1_000L;

	private static final long DUE_B = 2_000L;

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final ZSetOperations<String, String> zset = mock(ZSetOperations.class);

	private final RunStore store = new RunStore(this.redis, new AiProperties());

	private final Map<String, Double> members = new LinkedHashMap<>();

	private RequestContextUtils.SafeCloseable identity;

	RunStoreRecoveryDueCursorTest() {
		when(this.redis.opsForZSet()).thenReturn(this.zset);
		when(this.zset.rangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
				.thenAnswer(invocation -> page((Double) invocation.getArgument(1),
						(Double) invocation.getArgument(2), (Long) invocation.getArgument(3),
						(Long) invocation.getArgument(4)));
	}

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private Set<ZSetOperations.TypedTuple<String>> page(double min, double max, long offset, long count) {
		List<Map.Entry<String, Double>> sorted = new ArrayList<>(this.members.entrySet());
		sorted.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
				.thenComparing(Map.Entry::getKey));
		List<ZSetOperations.TypedTuple<String>> out = new ArrayList<>();
		long skipped = 0L;
		for (Map.Entry<String, Double> entry : sorted) {
			double score = entry.getValue();
			if (score < min || score > max) {
				continue;
			}
			if (skipped < offset) {
				skipped++;
				continue;
			}
			if (out.size() >= count) {
				break;
			}
			out.add(ZSetOperations.TypedTuple.of(entry.getKey(), score));
		}
		return new LinkedHashSet<>(out);
	}

	private String member(String seed) {
		return RunKeyScope.indexMember(1L, 101L, TestRunIds.of("conv-due-cursor", seed));
	}

	@Test
	void continuesSameDueScoreByMemberOrderThenNextDueScorePageWithinLimit() {
		List<String> sameScore = new ArrayList<>();
		for (String seed : List.of("a", "b", "c", "d")) {
			String member = member(seed);
			sameScore.add(member);
			this.members.put(member, (double) DUE_A);
		}
		sameScore.sort(String::compareTo);
		String after = sameScore.getFirst();
		String later = member("x");
		this.members.put(later, (double) DUE_B);

		List<RunStore.RecoveryCandidate> page = this.store.recoveryDueRecordsAfter(NOW, DUE_A, after, 10);

		assertThat(page).extracting(RunStore.RecoveryCandidate::rawMember)
				.as("先同分按 member 续接（跳过 after 及更小项），再补下一 due score")
				.containsExactly(sameScore.get(1), sameScore.get(2), sameScore.get(3), later);
		assertThat(page).allSatisfy(candidate -> assertThat(candidate.ref()).isNotNull());
	}

	@Test
	void stopsAtLimitWithinSameDueScoreWithoutLeakingHigherScore() {
		List<String> sameScore = new ArrayList<>();
		for (String seed : List.of("a", "b", "c", "d", "e")) {
			String member = member(seed);
			sameScore.add(member);
			this.members.put(member, (double) DUE_A);
		}
		sameScore.sort(String::compareTo);
		this.members.put(member("x"), (double) DUE_B);

		List<RunStore.RecoveryCandidate> page = this.store.recoveryDueRecordsAfter(NOW, DUE_A,
				sameScore.getFirst(), 2);

		assertThat(page).extracting(RunStore.RecoveryCandidate::rawMember)
				.as("页容量满于同分内，不得带出更高 score 候选")
				.containsExactly(sameScore.get(1), sameScore.get(2));
	}

	@Test
	void withoutAfterMemberReadsFromStartBoundedByLimit() {
		List<String> sameScore = new ArrayList<>();
		for (String seed : List.of("a", "b", "c", "d", "e")) {
			String member = member(seed);
			sameScore.add(member);
			this.members.put(member, (double) DUE_A);
		}
		sameScore.sort(String::compareTo);

		List<RunStore.RecoveryCandidate> page = this.store.recoveryDueRecordsAfter(NOW, DUE_A, null, 3);

		assertThat(page).extracting(RunStore.RecoveryCandidate::rawMember)
				.containsExactly(sameScore.get(0), sameScore.get(1), sameScore.get(2));
	}

	@Test
	void nonPositiveLimitReturnsEmptyWithoutReadingRedis() {
		assertThat(this.store.recoveryDueRecordsAfter(NOW, DUE_A, member("a"), 0)).isEmpty();
		assertThat(this.store.recoveryDueRecordsAfter(NOW, DUE_A, member("a"), -5)).isEmpty();
	}
}
