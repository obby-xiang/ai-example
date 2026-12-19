package com.example.configmgr.health;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.RedisAvailability;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 就绪判定的语义（多实例专项 · 启动底座）。
 *
 * <h2>硬依赖 vs 降级维度（2026-10-25 跨分支裁决）</h2>
 * <ul>
 * <li><b>硬依赖</b>（{@code required()=true}）：{@code db} / {@code storage} / {@code seed}
 * —— 任一 DOWN ⇒ {@code ready=false} ⇒ 503（LB 摘除）。</li>
 * <li><b>非硬依赖</b>（{@code required()=false}）：只有 {@code redis}。Redis 故障时：
 * {@code checks.redis=DOWN}、`degraded=["redis"]`、{@code capabilities.ai.degraded=true}，
 * 但 <b>{@code ready} 仍为 true</b>。理由：Redis 是 AI 会话/帧/租约的设施，AI 端点本来就有
 * 503 快速失败与降级路径；若把 Redis 算进 ready，一次 Redis 抖动会让统一代理把所有实例一起摘掉，
 * 连"读配置/导出/任务"这些不依赖 Redis 的业务也进不来（可用性反而被放大成故障）。</li>
 * <li>探针抛异常收敛成 DOWN，不让端点 500；{@code draining} 仍必须 ready=false。</li>
 * <li><b>required 是探针自身声明的契约</b>，不是对名字的字符串特判：下面的
 * {@code fakeProbeNamedRedisIsStillRequiredByDefault} 锁住这一点。</li>
 * </ul>
 */
class ReadinessServiceTest {

	@Test
	void readyWhenAllHardDependenciesUp() {
		ReadinessService service = new ReadinessService(List.of(
				probe("db", ProbeResult.up("ok")),
				redisProbe(true),
				probe("storage", ProbeResult.up("/tmp/files")),
				probe("seed", ProbeResult.up(Map.of("base", "DONE", "glm", "DONE")))), null, defaultRunner());

		ReadinessService.Snapshot snapshot = service.check();

		assertThat(snapshot.ready()).isTrue();
		assertThat(snapshot.body()).containsEntry("status", "UP")
				.containsEntry("ready", true)
				.containsEntry("draining", false);
		assertThat(down(snapshot)).isEmpty();
		assertThat(degraded(snapshot)).isEmpty();
	}

	@Test
	void redisDownKeepsInstanceReadyButDegradesAiCapability() {
		ReadinessService service = new ReadinessService(List.of(
				probe("db", ProbeResult.up("ok")),
				redisProbe(false),
				probe("storage", ProbeResult.up("/tmp/files")),
				probe("seed", ProbeResult.up("ok"))), null, defaultRunner());

		ReadinessService.Snapshot snapshot = service.check();

		assertThat(snapshot.ready()).as("Redis 不是硬依赖：不得把整站摘流").isTrue();
		assertThat(snapshot.body()).containsEntry("status", "UP").containsEntry("ready", true);
		assertThat(down(snapshot)).as("硬依赖全 UP ⇒ down 为空").isEmpty();
		assertThat(degraded(snapshot)).containsExactly("redis");
		assertThat(check(snapshot, "redis")).containsEntry("status", "DOWN");
		assertThat(aiCapability(snapshot)).containsEntry("degraded", true);
	}

	@Test
	void optionalNonAiDimensionDownDoesNotMarkAiCapabilityDegraded() {
		// 未来的"可选维度"（例如指标推送、审计旁路）DOWN 只该出现在 degraded 列表；
		// AI capability 只由真正承载 AI 传输面的维度（Redis）决定，不能被别的降级维度连带误标。
		ReadinessProbe metrics = new ReadinessProbe() {
			@Override
			public String name() {
				return "metrics";
			}

			@Override
			public boolean isRequired() {
				return false;
			}

			@Override
			public ProbeResult check() {
				return ProbeResult.down("push gateway 不可达");
			}
		};
		ReadinessService service = new ReadinessService(List.of(
				probe("db", ProbeResult.up("ok")),
				redisProbe(true),
				probe("seed", ProbeResult.up("ok")),
				metrics), null, defaultRunner());

		ReadinessService.Snapshot snapshot = service.check();

		assertThat(snapshot.ready()).isTrue();
		assertThat(degraded(snapshot)).containsExactly("metrics");
		assertThat(aiCapability(snapshot))
				.as("只有 Redis 降级才允许标 AI 降级：其它 required=false 维度 DOWN 不得连带")
				.containsEntry("degraded", false);
	}

	@Test
	void databaseStorageAndSeedDownStillMakeItNotReady() {
		for (String hard : List.of("db", "storage", "seed")) {
			ReadinessService service = new ReadinessService(List.of(
					probe("db", "db".equals(hard) ? ProbeResult.down("down") : ProbeResult.up("ok")),
					redisProbe(true),
					probe("storage", "storage".equals(hard) ? ProbeResult.down("down") : ProbeResult.up("ok")),
					probe("seed", "seed".equals(hard) ? ProbeResult.down("播种中") : ProbeResult.up("ok"))),
					null, defaultRunner());

			ReadinessService.Snapshot snapshot = service.check();

			assertThat(snapshot.ready()).as("硬依赖 %s DOWN ⇒ 不 ready", hard).isFalse();
			assertThat(snapshot.body()).containsEntry("status", "DOWN");
			assertThat(down(snapshot)).containsExactly(hard);
		}
	}

	@Test
	void fakeProbeNamedRedisIsStillRequiredByDefault() {
		// 不是"名字叫 redis 就降级"：required 由探针自己声明，未知探针默认是硬依赖。
		ReadinessService service = new ReadinessService(List.of(
				probe("db", ProbeResult.up("ok")),
				probe("redis", ProbeResult.down("模拟的非 Redis 实现")),
				probe("storage", ProbeResult.up("ok")),
				probe("seed", ProbeResult.up("ok"))), null, defaultRunner());

		ReadinessService.Snapshot snapshot = service.check();

		assertThat(snapshot.ready()).as("默认 required=true ⇒ 仍然拦 ready").isFalse();
		assertThat(down(snapshot)).containsExactly("redis");
		assertThat(degraded(snapshot)).isEmpty();
	}

	@Test
	void probeExceptionIsReportedAsDownInsteadOfFailingEndpoint() {
		ReadinessProbe boom = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public ProbeResult check() {
				throw new IllegalStateException("connection refused");
			}
		};

		ReadinessService.Snapshot snapshot = new ReadinessService(List.of(boom), null, defaultRunner()).check();

		assertThat(snapshot.ready()).isFalse();
		assertThat(down(snapshot)).containsExactly("db");
		assertThat(String.valueOf(check(snapshot, "db").get("detail"))).contains("connection refused");
	}

	@Test
	void nullProbeResultIsDown() {
		ReadinessProbe nullResult = new ReadinessProbe() {
			@Override
			public String name() {
				return "storage";
			}

			@Override
			public ProbeResult check() {
				return null;
			}
		};

		ReadinessService.Snapshot snapshot = new ReadinessService(List.of(nullResult), null, defaultRunner()).check();

		assertThat(snapshot.ready()).isFalse();
		assertThat(down(snapshot)).containsExactly("storage");
	}

	@Test
	void nullProbeNameIsReportedAsUnknownInsteadOfANullKey() {
		ReadinessProbe nameless = new ReadinessProbe() {
			@Override
			public String name() {
				return null;
			}

			@Override
			public ProbeResult check() {
				return ProbeResult.down("x");
			}
		};

		ReadinessService.Snapshot snapshot = new ReadinessService(List.of(nameless), null, defaultRunner()).check();

		assertThat(snapshot.ready()).isFalse();
		assertThat(down(snapshot)).as("null 名字不得进入 down 列表").containsExactly("unknown");
		assertThat(check(snapshot, "unknown")).containsEntry("status", "DOWN");
	}

	@Test
	void aiAvailabilityIsCapabilityOnly() {
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability())
				.thenReturn(new AiConfigService.Availability(false, "AI_KEY_MISSING", "缺少 key"));

		ReadinessService service = new ReadinessService(
				List.of(probe("db", ProbeResult.up("ok")), probe("seed", ProbeResult.up("ok"))),
				singleProvider(configService), defaultRunner());

		ReadinessService.Snapshot snapshot = service.check();

		assertThat(snapshot.ready()).as("AI 未配置不影响 ready").isTrue();
		assertThat(aiCapability(snapshot)).containsEntry("configured", false)
				.containsEntry("code", "AI_KEY_MISSING");
		verify(configService, times(1)).cachedAvailability();
		verify(configService, never()).availability();
	}

	@Test
	void aiFailureInsideCapabilityProbeDoesNotBreakReady() {
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenThrow(new IllegalStateException("snapshot broken"));

		ReadinessService service = new ReadinessService(List.of(probe("db", ProbeResult.up("ok"))),
				singleProvider(configService), defaultRunner());

		ReadinessService.Snapshot snapshot = service.check();

		assertThat(snapshot.ready()).isTrue();
		assertThat(aiCapability(snapshot)).containsEntry("configured", false);
		verify(configService, times(1)).cachedAvailability();
		verify(configService, never()).availability();
	}

	@Test
	void drainingTakesPrecedenceOverHealthyDependencies() {
		ReadinessService service = new ReadinessService(List.of(probe("db", ProbeResult.up("ok"))), null,
				defaultRunner());

		service.markDraining();
		ReadinessService.Snapshot snapshot = service.check();

		assertThat(service.isDraining()).isTrue();
		assertThat(snapshot.ready()).isFalse();
		assertThat(snapshot.body()).containsEntry("status", "DOWN").containsEntry("draining", true);
		assertThat(snapshot.body()).containsKey("drainingSince");
		assertThat(down(snapshot)).as("依赖仍 UP，只有 draining 让 ready=false").isEmpty();
		assertSyntheticAiCapability(snapshot);
	}

	@Test
	void markDrainingIsIdempotent() {
		ReadinessService service = new ReadinessService(List.of(), null, defaultRunner());

		service.markDraining();
		Object first = service.check().body().get("drainingSince");
		service.markDraining();

		assertThat(service.check().body().get("drainingSince")).isEqualTo(first);
	}

	@Test
	void missingAiServiceReportsNotWired() {
		ReadinessService service = new ReadinessService(List.of(probe("db", ProbeResult.up("ok"))), null,
				defaultRunner());

		assertThat(aiCapability(service.check())).containsEntry("configured", false)
				.containsEntry("reason", "not-wired");
	}

	@Test
	void checkCachesOneProbeRoundAndAiCapabilityForOneSecond() {
		AtomicInteger probeCalls = new AtomicInteger();
		AtomicInteger aiCalls = new AtomicInteger();
		ReadinessProbe db = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public ProbeResult check() {
				probeCalls.incrementAndGet();
				return ProbeResult.up("ok");
			}
		};
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		AtomicLong clock = new AtomicLong(0L);
		ReadinessProbeRunner runner = defaultRunner();
		try {
			ReadinessService service = serviceWithClock(List.of(db), configService, runner, clock);
			ReadinessService.Snapshot first = service.check();
			ReadinessService.Snapshot second = service.check();
			clock.set(999_999_999L);
			ReadinessService.Snapshot withinTtl = service.check();

			assertThat(first.ready()).isTrue();
			assertThat(second.ready()).isTrue();
			assertThat(withinTtl.ready()).isTrue();
			assertThat(withinTtl.body().get("checkedAt"))
					.as("缓存命中复用真实探测时间").isEqualTo(first.body().get("checkedAt"));
			assertThat(probeCalls).hasValue(1);
			assertThat(aiCalls).hasValue(1);
			verify(configService, times(1)).cachedAvailability();
			verify(configService, never()).availability();

			clock.set(1_000_000_000L);
			ReadinessService.Snapshot refreshed = service.check();

			assertThat(refreshed.ready()).isTrue();
			assertThat(probeCalls).hasValue(2);
			assertThat(aiCalls).hasValue(2);
			verify(configService, times(2)).cachedAvailability();
			verify(configService, never()).availability();
		}
		finally {
			runner.close();
		}
	}

	@Test
	void twentyConcurrentChecksShareSingleFlightWithoutPoolSaturation() throws Exception {
		AtomicInteger probeCalls = new AtomicInteger();
		AtomicInteger aiCalls = new AtomicInteger();
		CountDownLatch probeStarted = new CountDownLatch(1);
		CountDownLatch releaseProbe = new CountDownLatch(1);
		ReadinessProbe db = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public ProbeResult check() {
				probeCalls.incrementAndGet();
				probeStarted.countDown();
				try {
					if (releaseProbe.await(5, TimeUnit.SECONDS)) {
						return ProbeResult.up("ok");
					}
					return ProbeResult.down("latch timeout");
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					return ProbeResult.down("interrupted");
				}
			}
		};
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		ReadinessProbeRunner runner = new ReadinessProbeRunner(4, 8, Duration.ofSeconds(5));
		ExecutorService pool = Executors.newFixedThreadPool(20);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch tasksReady = new CountDownLatch(20);
		try {
			ReadinessService service = new ReadinessService(List.of(db), singleProvider(configService), runner);
			List<Future<ReadinessService.Snapshot>> futures = new ArrayList<>();
			for (int i = 0; i < 20; i++) {
				futures.add(pool.submit(() -> {
					tasksReady.countDown();
					start.await();
					return service.check();
				}));
			}
			assertThat(tasksReady.await(2, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			assertThat(probeStarted.await(2, TimeUnit.SECONDS)).isTrue();
			Thread.sleep(100L);
			releaseProbe.countDown();
			for (Future<ReadinessService.Snapshot> future : futures) {
				ReadinessService.Snapshot snapshot = future.get(5, TimeUnit.SECONDS);
				assertThat(snapshot.ready()).isTrue();
				assertThat(down(snapshot)).isEmpty();
				assertThat(check(snapshot, "db")).containsEntry("status", "UP");
			}
			assertThat(probeCalls).hasValue(1);
			assertThat(aiCalls).hasValue(1);
			verify(configService, times(1)).cachedAvailability();
			verify(configService, never()).availability();
		}
		finally {
			releaseProbe.countDown();
			start.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void drainingOnCacheHitShortCircuitsWithoutProbeOrAiAccess() {
		AtomicInteger probeCalls = new AtomicInteger();
		AtomicInteger aiCalls = new AtomicInteger();
		ReadinessProbe db = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public ProbeResult check() {
				probeCalls.incrementAndGet();
				return ProbeResult.up("ok");
			}
		};
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		AtomicLong clock = new AtomicLong(0L);
		ReadinessProbeRunner runner = defaultRunner();
		try {
			ReadinessService service = serviceWithClock(List.of(db), configService, runner, clock);
			assertThat(service.check().ready()).isTrue();
			assertThat(probeCalls).hasValue(1);
			assertThat(aiCalls).hasValue(1);

			service.markDraining();
			ReadinessService.Snapshot draining = service.check();

			assertThat(draining.ready()).isFalse();
			assertThat(draining.body()).containsEntry("status", "DOWN")
					.containsEntry("draining", true)
					.containsEntry("ready", false);
			assertThat(draining.body().get("checks")).isEqualTo(Map.of());
			assertSyntheticAiCapability(draining);
			assertThat(probeCalls).hasValue(1);
			assertThat(aiCalls).hasValue(1);
			verify(configService, times(1)).cachedAvailability();
			verify(configService, never()).availability();
		}
		finally {
			runner.close();
		}
	}

	@Test
	void drainingWhileOwnerProbesReturnsImmediatelyWithoutAiAccess() throws Exception {
		CountDownLatch probeStarted = new CountDownLatch(1);
		CountDownLatch releaseProbe = new CountDownLatch(1);
		AtomicInteger aiCalls = new AtomicInteger();
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		ReadinessProbeRunner runner = new ReadinessProbeRunner(1, 1, Duration.ofSeconds(5));
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			ReadinessService service = new ReadinessService(
					List.of(blockingUpProbe("db", probeStarted, releaseProbe)),
					singleProvider(configService), runner);
			Future<ReadinessService.Snapshot> owner = pool.submit(service::check);
			assertThat(probeStarted.await(2, TimeUnit.SECONDS)).isTrue();

			service.markDraining();
			long startedAt = System.nanoTime();
			ReadinessService.Snapshot immediate = service.check();
			long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

			assertThat(elapsedMs).isLessThan(500L);
			assertThat(immediate.ready()).isFalse();
			assertThat(immediate.body()).containsEntry("draining", true).containsEntry("ready", false);
			assertThat(immediate.body().get("checks")).isEqualTo(Map.of());
			assertSyntheticAiCapability(immediate);
			assertThat(aiCalls).hasValue(0);

			releaseProbe.countDown();
			ReadinessService.Snapshot ownerResult = owner.get(5, TimeUnit.SECONDS);
			assertThat(ownerResult.ready()).isFalse();
			assertThat(ownerResult.body()).containsEntry("draining", true);
			assertSyntheticAiCapability(ownerResult);
			assertThat(aiCalls).hasValue(0);
			verify(configService, never()).cachedAvailability();
			verify(configService, never()).availability();
		}
		finally {
			releaseProbe.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void drainingWhileFollowerWaitsReturnsImmediately() throws Exception {
		CountDownLatch probeStarted = new CountDownLatch(1);
		CountDownLatch releaseProbe = new CountDownLatch(1);
		AtomicInteger aiCalls = new AtomicInteger();
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		ReadinessProbeRunner runner = new ReadinessProbeRunner(2, 2, Duration.ofSeconds(5));
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch followerStarted = new CountDownLatch(1);
		try {
			ReadinessService service = new ReadinessService(
					List.of(blockingUpProbe("db", probeStarted, releaseProbe)),
					singleProvider(configService), runner);
			Future<ReadinessService.Snapshot> owner = pool.submit(service::check);
			assertThat(probeStarted.await(2, TimeUnit.SECONDS)).isTrue();
			Future<ReadinessService.Snapshot> follower = pool.submit(() -> {
				followerStarted.countDown();
				return service.check();
			});
			assertThat(followerStarted.await(1, TimeUnit.SECONDS)).isTrue();
			Thread.sleep(100L);

			service.markDraining();
			ReadinessService.Snapshot followerResult = follower.get(1, TimeUnit.SECONDS);

			assertThat(followerResult.ready()).isFalse();
			assertThat(followerResult.body()).containsEntry("draining", true).containsEntry("ready", false);
			assertThat(followerResult.body().get("checks")).isEqualTo(Map.of());
			assertSyntheticAiCapability(followerResult);
			assertThat(aiCalls).hasValue(0);
			assertThat(owner.isDone()).as("owner 仍在真实探测中").isFalse();

			releaseProbe.countDown();
			ReadinessService.Snapshot ownerResult = owner.get(5, TimeUnit.SECONDS);
			assertThat(ownerResult.ready()).isFalse();
			assertThat(ownerResult.body()).containsEntry("draining", true);
			assertSyntheticAiCapability(ownerResult);
			assertThat(aiCalls).hasValue(0);
			verify(configService, never()).cachedAvailability();
		}
		finally {
			releaseProbe.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void expiredReadyCacheWithFollowerWaitTimeoutReturnsNotReady() throws Exception {
		AtomicInteger aiCalls = new AtomicInteger();
		CountDownLatch secondAiStarted = new CountDownLatch(1);
		CountDownLatch releaseSecondAi = new CountDownLatch(1);
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			if (aiCalls.incrementAndGet() == 1) {
				return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
			}
			secondAiStarted.countDown();
			releaseSecondAi.await(5, TimeUnit.SECONDS);
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		AtomicLong clock = new AtomicLong(0L);
		ReadinessProbeRunner runner = new ReadinessProbeRunner(1, 1, Duration.ofMillis(100));
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			ReadinessService service = serviceWithClock(List.of(probe("db", ProbeResult.up("ok"))),
					configService, runner, clock);
			assertThat(service.check().ready()).isTrue();
			clock.set(1_000_000_001L);

			Future<ReadinessService.Snapshot> owner = pool.submit(service::check);
			assertThat(secondAiStarted.await(2, TimeUnit.SECONDS)).isTrue();
			long startedAt = System.nanoTime();
			Future<ReadinessService.Snapshot> follower = pool.submit(service::check);
			ReadinessService.Snapshot followerResult = follower.get(3, TimeUnit.SECONDS);
			long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

			assertThat(elapsedMs).isLessThan(3_000L);
			assertThat(followerResult.ready()).isFalse();
			assertThat(followerResult.body()).containsEntry("status", "DOWN").containsEntry("ready", false);
			assertThat(followerResult.body().get("checks")).isEqualTo(Map.of());
			assertSyntheticAiCapability(followerResult);
			assertThat(aiCalls).hasValue(2);
			verify(configService, never()).availability();

			releaseSecondAi.countDown();
			assertThat(owner.get(3, TimeUnit.SECONDS).ready()).isTrue();
		}
		finally {
			releaseSecondAi.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void expiredReadyCacheWithFollowerExecutionFailureReturnsNotReadyAndNextCallReprobes() throws Exception {
		AtomicInteger probeCalls = new AtomicInteger();
		AtomicInteger aiCalls = new AtomicInteger();
		AtomicBoolean failRequired = new AtomicBoolean(false);
		CountDownLatch secondProbeStarted = new CountDownLatch(1);
		CountDownLatch releaseSecondProbe = new CountDownLatch(1);
		ReadinessProbe db = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public boolean isRequired() {
				if (failRequired.get()) {
					throw new IllegalStateException("probe metadata broken");
				}
				return true;
			}

			@Override
			public ProbeResult check() {
				int call = probeCalls.incrementAndGet();
				if (call == 1) {
					return ProbeResult.up("ok");
				}
				if (call == 2) {
					secondProbeStarted.countDown();
					try {
						releaseSecondProbe.await(5, TimeUnit.SECONDS);
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
						return ProbeResult.down("interrupted");
					}
				}
				return ProbeResult.up("ok");
			}
		};
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		AtomicLong clock = new AtomicLong(0L);
		ReadinessProbeRunner runner = defaultRunner();
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch followerStarted = new CountDownLatch(1);
		try {
			ReadinessService service = serviceWithClock(List.of(db), configService, runner, clock);
			assertThat(service.check().ready()).isTrue();
			clock.set(1_000_000_001L);
			failRequired.set(true);

			Future<ReadinessService.Snapshot> owner = pool.submit(service::check);
			assertThat(secondProbeStarted.await(2, TimeUnit.SECONDS)).isTrue();
			Future<ReadinessService.Snapshot> follower = pool.submit(() -> {
				followerStarted.countDown();
				return service.check();
			});
			assertThat(followerStarted.await(1, TimeUnit.SECONDS)).isTrue();
			Thread.sleep(100L);
			releaseSecondProbe.countDown();

			ReadinessService.Snapshot ownerResult = owner.get(3, TimeUnit.SECONDS);
			ReadinessService.Snapshot followerResult = follower.get(3, TimeUnit.SECONDS);

			assertThat(ownerResult.ready()).isFalse();
			assertThat(followerResult.ready()).isFalse();
			assertThat(followerResult.body()).containsEntry("status", "DOWN").containsEntry("ready", false);
			assertThat(followerResult.body().get("checks")).isEqualTo(Map.of());
			assertSyntheticAiCapability(ownerResult);
			assertSyntheticAiCapability(followerResult);
			assertThat(aiCalls).hasValue(1);
			verify(configService, times(1)).cachedAvailability();
			verify(configService, never()).availability();

			int probesBeforeRecovery = probeCalls.get();
			failRequired.set(false);
			ReadinessService.Snapshot recovered = service.check();
			assertThat(recovered.ready()).isTrue();
			assertThat(probeCalls.get()).isGreaterThan(probesBeforeRecovery);
			assertThat(aiCalls).hasValue(2);
		}
		finally {
			releaseSecondProbe.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void followerFailureReusesOnlyFreshCacheWithinTtl() throws Exception {
		AtomicInteger probeCalls = new AtomicInteger();
		AtomicInteger aiCalls = new AtomicInteger();
		AtomicBoolean failRequired = new AtomicBoolean(false);
		CountDownLatch secondProbeStarted = new CountDownLatch(1);
		CountDownLatch releaseSecondProbe = new CountDownLatch(1);
		ReadinessProbe db = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public boolean isRequired() {
				if (failRequired.get()) {
					throw new IllegalStateException("probe metadata broken");
				}
				return true;
			}

			@Override
			public ProbeResult check() {
				int call = probeCalls.incrementAndGet();
				if (call == 2) {
					secondProbeStarted.countDown();
					try {
						releaseSecondProbe.await(5, TimeUnit.SECONDS);
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
						return ProbeResult.down("interrupted");
					}
				}
				return ProbeResult.up("ok");
			}
		};
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		AtomicLong clock = new AtomicLong(0L);
		ReadinessProbeRunner runner = defaultRunner();
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch followerStarted = new CountDownLatch(1);
		try {
			ReadinessService service = serviceWithClock(List.of(db), configService, runner, clock);
			assertThat(service.check().ready()).isTrue();
			clock.set(1_000_000_001L);
			failRequired.set(true);

			Future<ReadinessService.Snapshot> owner = pool.submit(service::check);
			assertThat(secondProbeStarted.await(2, TimeUnit.SECONDS)).isTrue();
			Future<ReadinessService.Snapshot> follower = pool.submit(() -> {
				followerStarted.countDown();
				return service.check();
			});
			assertThat(followerStarted.await(1, TimeUnit.SECONDS)).isTrue();
			Thread.sleep(100L);
			clock.set(500_000_000L);
			releaseSecondProbe.countDown();

			ReadinessService.Snapshot ownerResult = owner.get(3, TimeUnit.SECONDS);
			ReadinessService.Snapshot followerResult = follower.get(3, TimeUnit.SECONDS);

			assertThat(ownerResult.ready()).isFalse();
			assertSyntheticAiCapability(ownerResult);
			assertThat(followerResult.ready()).as("异常后重读仍处 TTL 内的完整缓存").isTrue();
			assertThat(probeCalls).hasValue(2);
			assertThat(aiCalls).hasValue(1);
			verify(configService, times(1)).cachedAvailability();
			verify(configService, never()).availability();
		}
		finally {
			releaseSecondProbe.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void interruptedFollowerRestoresInterruptAndReturnsNotReadyWithoutFreshCache() throws Exception {
		CountDownLatch probeStarted = new CountDownLatch(1);
		CountDownLatch releaseProbe = new CountDownLatch(1);
		AtomicInteger aiCalls = new AtomicInteger();
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		ReadinessProbeRunner runner = new ReadinessProbeRunner(1, 1, Duration.ofSeconds(5));
		ExecutorService pool = Executors.newSingleThreadExecutor();
		AtomicReference<ReadinessService.Snapshot> followerResult = new AtomicReference<>();
		AtomicBoolean interruptRestored = new AtomicBoolean(false);
		try {
			ReadinessService service = new ReadinessService(
					List.of(blockingUpProbe("db", probeStarted, releaseProbe)),
					singleProvider(configService), runner);
			Future<ReadinessService.Snapshot> owner = pool.submit(service::check);
			assertThat(probeStarted.await(2, TimeUnit.SECONDS)).isTrue();

			Thread followerThread = new Thread(() -> {
				followerResult.set(service.check());
				interruptRestored.set(Thread.currentThread().isInterrupted());
			}, "readiness-follower-interrupt-test");
			followerThread.start();
			Thread.sleep(100L);
			followerThread.interrupt();
			followerThread.join(3_000L);

			assertThat(followerThread.isAlive()).isFalse();
			assertThat(interruptRestored.get()).isTrue();
			assertThat(followerResult.get()).isNotNull();
			assertThat(followerResult.get().ready()).isFalse();
			assertThat(followerResult.get().body()).containsEntry("status", "DOWN").containsEntry("ready", false);
			assertSyntheticAiCapability(followerResult.get());
			assertThat(aiCalls).hasValue(0);

			releaseProbe.countDown();
			assertThat(owner.get(5, TimeUnit.SECONDS).ready()).isTrue();
			assertThat(aiCalls).hasValue(1);
		}
		finally {
			releaseProbe.countDown();
			pool.shutdownNow();
			runner.close();
		}
	}

	@Test
	void ownerFailureClearsFlightAndNextCallReprobes() {
		AtomicInteger probeCalls = new AtomicInteger();
		AtomicInteger aiCalls = new AtomicInteger();
		AtomicBoolean failRequired = new AtomicBoolean(true);
		ReadinessProbe db = new ReadinessProbe() {
			@Override
			public String name() {
				return "db";
			}

			@Override
			public boolean isRequired() {
				if (failRequired.get()) {
					throw new IllegalStateException("probe metadata broken");
				}
				return true;
			}

			@Override
			public ProbeResult check() {
				probeCalls.incrementAndGet();
				return ProbeResult.up("ok");
			}
		};
		AiConfigService configService = mock(AiConfigService.class);
		when(configService.cachedAvailability()).thenAnswer(invocation -> {
			aiCalls.incrementAndGet();
			return new AiConfigService.Availability(true, "AI_AVAILABLE", null);
		});
		ReadinessProbeRunner runner = defaultRunner();
		try {
			ReadinessService service = new ReadinessService(List.of(db), singleProvider(configService), runner);
			ReadinessService.Snapshot failed = service.check();

			assertThat(failed.ready()).isFalse();
			assertThat(failed.body()).containsEntry("status", "DOWN").containsEntry("ready", false);
			assertThat(failed.body().get("checks")).isEqualTo(Map.of());
			assertSyntheticAiCapability(failed);
			assertThat(probeCalls).hasValue(1);
			assertThat(aiCalls).hasValue(0);

			failRequired.set(false);
			ReadinessService.Snapshot recovered = service.check();

			assertThat(recovered.ready()).isTrue();
			assertThat(probeCalls).hasValue(2);
			assertThat(aiCalls).hasValue(1);
		}
		finally {
			runner.close();
		}
	}

	// ---------- helpers ----------

	private static ReadinessProbe probe(String name, ProbeResult result) {
		return new ReadinessProbe() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public ProbeResult check() {
				return result;
			}
		};
	}

	/** 真实的 Redis 探针（非硬依赖契约在它身上声明），只把 PING 结果用 mock 固定。 */
	private static ReadinessProbe redisProbe(boolean available) {
		RedisAvailability availability = mock(RedisAvailability.class);
		when(availability.isAvailable()).thenReturn(available);
		when(availability.reason()).thenReturn("PING 失败");
		return new RedisReadinessProbe(availability);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> check(ReadinessService.Snapshot snapshot, String name) {
		return (Map<String, Object>) ((Map<String, Object>) snapshot.body().get("checks")).get(name);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> aiCapability(ReadinessService.Snapshot snapshot) {
		return (Map<String, Object>) ((Map<String, Object>) snapshot.body().get("capabilities")).get("ai");
	}

	@SuppressWarnings("unchecked")
	private static List<String> down(ReadinessService.Snapshot snapshot) {
		return new ArrayList<>((List<String>) snapshot.body().get("down"));
	}

	@SuppressWarnings("unchecked")
	private static List<String> degraded(ReadinessService.Snapshot snapshot) {
		return new ArrayList<>((List<String>) snapshot.body().get("degraded"));
	}

	private static void assertSyntheticAiCapability(ReadinessService.Snapshot snapshot) {
		assertThat(aiCapability(snapshot))
				.containsOnlyKeys("configured", "code", "degraded")
				.containsEntry("configured", false)
				.containsEntry("code", "AI_UNAVAILABLE")
				.containsEntry("degraded", false);
	}

	private static ReadinessProbeRunner defaultRunner() {
		return new ReadinessProbeRunner(ReadinessProbeRunner.DEFAULT_THREADS,
				ReadinessProbeRunner.DEFAULT_QUEUE_CAPACITY, ReadinessProbeRunner.DEFAULT_TIMEOUT);
	}

	private static ReadinessService serviceWithClock(List<ReadinessProbe> probes, AiConfigService service,
			ReadinessProbeRunner runner, AtomicLong clock) {
		org.springframework.beans.factory.ObjectProvider<AiConfigService> provider =
				service == null ? null : singleProvider(service);
		return new ReadinessService(probes, provider, runner, clock::get);
	}

	private static ReadinessProbe blockingUpProbe(String name, CountDownLatch started, CountDownLatch release) {
		return new ReadinessProbe() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public ProbeResult check() {
				started.countDown();
				try {
					if (release.await(5, TimeUnit.SECONDS)) {
						return ProbeResult.up("ok");
					}
					return ProbeResult.down("latch timeout");
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					return ProbeResult.down("interrupted");
				}
			}
		};
	}

	private static org.springframework.beans.factory.ObjectProvider<AiConfigService> singleProvider(
			AiConfigService service) {
		return new org.springframework.beans.factory.ObjectProvider<>() {
			@Override
			public AiConfigService getObject() {
				return service;
			}

			@Override
			public AiConfigService getIfAvailable() {
				return service;
			}
		};
	}

}
