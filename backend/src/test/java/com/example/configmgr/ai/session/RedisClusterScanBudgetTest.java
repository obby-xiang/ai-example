package com.example.configmgr.ai.session;

import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ScanOptions;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class RedisClusterScanBudgetTest {

	private static final String PENDING_PREFIX = "ai:purge:pending:";

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private void pending(String sessionId) {
		this.fake.strings.put(PENDING_PREFIX + sessionId, sessionId);
	}

	private List<String> scan(RedisClusterScanSupport.ScanBudget budget) {
		return RedisClusterScanSupport.scan(this.fake.redis,
				ScanOptions.scanOptions().match(PENDING_PREFIX + "*").count(256).build(), budget);
	}

	@Test
	void cursorAdvanceOverflowFailsInsteadOfReturningPartialResult() {
		pending("s-1");
		pending("s-2");

		assertThatThrownBy(() -> scan(RedisClusterScanSupport.ScanBudget.of(10, 1, Duration.ofSeconds(2))))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThat(this.fake.standaloneCursorCloses).isEqualTo(1);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void zeroMatchLargeKeyspaceAlsoFailsWhenWorkBudgetIsExceeded() {
		this.fake.strings.put("other:large-keyspace", "x");
		this.fake.beforeHasNext = () -> LockSupport.parkNanos(3_000_000_000L);

		assertThatThrownBy(() -> scan(RedisClusterScanSupport.ScanBudget.of(10, 10, Duration.ofSeconds(2))))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThat(this.fake.hasNextCalls).hasValue(1);
		assertThat(this.fake.standaloneCursorCloses).isEqualTo(1);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void exactMaxKeysWithDuplicateResultsIsAccepted() {
		pending("s-1");
		this.fake.standaloneScanDuplicates.add(PENDING_PREFIX + "s-1");

		List<String> scanned = scan(RedisClusterScanSupport.ScanBudget.of(1, 10, Duration.ofSeconds(2)));

		assertThat(scanned).containsExactly(PENDING_PREFIX + "s-1");
		assertThat(this.fake.hasNextCalls).hasValue(3);
		assertThat(this.fake.standaloneCursorCloses).isEqualTo(1);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void topologyModeDoesNotChangeBudgetOutcome() {
		pending("s-1");
		pending("s-2");
		RedisClusterScanSupport.ScanBudget tight = RedisClusterScanSupport.ScanBudget.of(1, 10, Duration.ofSeconds(2));
		this.fake.clusterMode = false;
		Throwable standalone = catchThrowable(() -> scan(tight));
		this.fake.clusterMode = true;
		Throwable cluster = catchThrowable(() -> scan(tight));

		assertThat(standalone).isInstanceOf(AiStateUnavailableException.class);
		assertThat(cluster).isInstanceOf(AiStateUnavailableException.class);
		assertThat(cluster.getClass()).isEqualTo(standalone.getClass());
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void templateScanTimeoutRejectsNullCursor() {
		doAnswer(invocation -> {
			LockSupport.parkNanos(3_000_000_000L);
			return null;
		}).when(this.fake.redis).scan(any(ScanOptions.class));

		assertThatThrownBy(() -> scan(RedisClusterScanSupport.ScanBudget.of(10, 10, Duration.ofSeconds(2))))
			.isInstanceOf(AiStateUnavailableException.class);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void nullCursorFailsClosedInsteadOfPretendingEmptyKeyspace() {
		doAnswer(invocation -> null).when(this.fake.redis).scan(any(ScanOptions.class));

		assertThatThrownBy(() -> scan(RedisClusterScanSupport.ScanBudget.of(10, 10, Duration.ofSeconds(2))))
			.isInstanceOf(AiStateUnavailableException.class);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	private static Throwable catchThrowable(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
		try {
			callable.call();
			return null;
		}
		catch (Throwable ex) {
			return ex;
		}
	}

}
