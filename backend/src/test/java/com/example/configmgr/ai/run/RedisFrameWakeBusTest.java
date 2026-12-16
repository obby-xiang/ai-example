package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Task 1：发布侧的每波有界重试（最多 3 次，50/150ms 等待，最新 seq 保留）。
 */
class RedisFrameWakeBusTest {

	private static final String RUN_ID = "run-publish-retry";

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final RedisFrameWakeBus bus = new RedisFrameWakeBus(this.redis);

	@AfterEach
	void stopBus() {
		this.bus.stop();
	}

	@Test
	void publishFailsTwiceThenSucceedsWithBoundedWaits() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		List<Long> callTimes = new CopyOnWriteArrayList<>();
		List<String> payloads = new CopyOnWriteArrayList<>();
		CountDownLatch succeeded = new CountDownLatch(1);
		when(this.redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
			int call = calls.incrementAndGet();
			callTimes.add(System.nanoTime());
			payloads.add(invocation.getArgument(1));
			if (call <= 2) {
				throw new IllegalStateException("redis unavailable #" + call);
			}
			succeeded.countDown();
			return 1L;
		});

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			this.bus.publish(RUN_ID, 13L, true);
		}

		assertThat(succeeded.await(2, TimeUnit.SECONDS)).as("第三次发布应成功").isTrue();
		assertThat(payloads).containsExactly("13", "13", "13");
		long firstWaitMs = TimeUnit.NANOSECONDS.toMillis(callTimes.get(1) - callTimes.get(0));
		long secondWaitMs = TimeUnit.NANOSECONDS.toMillis(callTimes.get(2) - callTimes.get(1));
		assertThat(firstWaitMs).as("第一次失败后等待约 50ms").isBetween(40L, 1500L);
		assertThat(secondWaitMs).as("第二次失败后等待约 150ms").isBetween(130L, 2500L);
	}

	@Test
	void threeFailuresStopWithoutAFourthAttempt() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		CountDownLatch threeCalls = new CountDownLatch(3);
		when(this.redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
			calls.incrementAndGet();
			threeCalls.countDown();
			throw new IllegalStateException("redis unavailable");
		});

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			this.bus.publish(RUN_ID, 9L, true);
		}

		assertThat(threeCalls.await(2, TimeUnit.SECONDS)).as("每波最多三次发布尝试").isTrue();
		Thread.sleep(250L);
		assertThat(calls.get()).as("三次失败后停止，不再尝试第四次").isEqualTo(3);
	}

	@Test
	void newestUpperBoundWinsWhileFailedSeqWaitsForRetry() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		List<String> payloads = new CopyOnWriteArrayList<>();
		CountDownLatch firstFailed = new CountDownLatch(1);
		CountDownLatch succeeded = new CountDownLatch(1);
		AtomicLong firstCallAt = new AtomicLong();
		AtomicLong secondCallAt = new AtomicLong();
		when(this.redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
			int call = calls.incrementAndGet();
			payloads.add(invocation.getArgument(1));
			if (call == 1) {
				firstCallAt.set(System.nanoTime());
				firstFailed.countDown();
				throw new IllegalStateException("redis unavailable");
			}
			secondCallAt.set(System.nanoTime());
			succeeded.countDown();
			return 1L;
		});

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			this.bus.publish(RUN_ID, 1L, true);
			assertThat(firstFailed.await(2, TimeUnit.SECONDS)).isTrue();
			Thread.sleep(15L);
			this.bus.publish(RUN_ID, 5L, false);
		}

		assertThat(succeeded.await(2, TimeUnit.SECONDS)).as("重试成功").isTrue();
		assertThat(payloads).as("失败 seq 尚未成为最新时被更新的上界替换").containsExactly("1", "5");
		long gapMs = TimeUnit.NANOSECONDS.toMillis(secondCallAt.get() - firstCallAt.get());
		assertThat(gapMs).as("新上界仍在下一次有界重试等待后发出").isGreaterThanOrEqualTo(40L);
	}

	@Test
	void stopDuringRetryWaitAbandonsRemainingPublishAttempts() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		CountDownLatch firstFailed = new CountDownLatch(1);
		when(this.redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
			calls.incrementAndGet();
			firstFailed.countDown();
			throw new IllegalStateException("redis unavailable");
		});

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			this.bus.publish(RUN_ID, 11L, true);
		}
		assertThat(firstFailed.await(2, TimeUnit.SECONDS)).isTrue();
		this.bus.stop();

		Thread.sleep(250L);
		assertThat(calls.get()).as("停机后不得再尝试剩余重试发布").isEqualTo(1);
	}

	@Test
	void thirdFailureStartsANewWaveOnlyWhenANewerSeqIsPending() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		List<String> payloads = new CopyOnWriteArrayList<>();
		CountDownLatch thirdEntered = new CountDownLatch(1);
		CountDownLatch releaseThird = new CountDownLatch(1);
		CountDownLatch fourthSucceeded = new CountDownLatch(1);
		when(this.redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
			int call = calls.incrementAndGet();
			payloads.add(invocation.getArgument(1));
			if (call <= 3) {
				if (call == 3) {
					thirdEntered.countDown();
					releaseThird.await(2, TimeUnit.SECONDS);
				}
				throw new IllegalStateException("redis unavailable");
			}
			fourthSucceeded.countDown();
			return 1L;
		});

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			this.bus.publish(RUN_ID, 1L, true);
			assertThat(thirdEntered.await(2, TimeUnit.SECONDS)).as("第一波进行到第三次尝试").isTrue();
			this.bus.publish(RUN_ID, 5L, true);
			releaseThird.countDown();
		}

		assertThat(fourthSucceeded.await(2, TimeUnit.SECONDS)).as("有更新上界时开新波次").isTrue();
		assertThat(payloads).containsExactly("1", "1", "1", "5");
		assertThat(calls.get()).isEqualTo(4);
	}

}
