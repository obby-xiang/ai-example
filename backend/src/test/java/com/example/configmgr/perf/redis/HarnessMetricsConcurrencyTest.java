package com.example.configmgr.perf.redis;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HarnessMetricsConcurrencyTest {

	@Test
	void aggregatesContainerIsConcurrentMap() throws Exception {
		Field field = HarnessMetrics.class.getDeclaredField("aggregates");
		field.setAccessible(true);
		assertThat(field.get(new HarnessMetrics())).isInstanceOf(ConcurrentMap.class);
	}

	@Test
	void concurrentCommandLatencyAndReadersDoNotLoseSamples() throws Exception {
		HarnessMetrics metrics = new HarnessMetrics();
		int writers = 8;
		int samplesPerWriter = 200;
		int readers = 2;
		ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<?>> futures = new ArrayList<>();
		try {
			for (int writer = 0; writer < writers; writer++) {
				int id = writer;
				futures.add(pool.submit(() -> {
					await(start);
					for (int i = 0; i < samplesPerWriter; i++) {
						metrics.commandLatency("shared", i + 1L);
						metrics.commandLatency("scenario-" + id, i + 1L);
					}
					return null;
				}));
			}
			for (int reader = 0; reader < readers; reader++) {
				futures.add(pool.submit(() -> {
					await(start);
					for (int i = 0; i < 300; i++) {
						metrics.summary("shared");
						metrics.outcome("shared");
						metrics.allSummaries();
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> future : futures) {
				future.get(20L, TimeUnit.SECONDS);
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(metrics.summary("shared").get("count")).isEqualTo((long) (writers * samplesPerWriter));
		for (int writer = 0; writer < writers; writer++) {
			assertThat(metrics.summary("scenario-" + writer).get("count")).isEqualTo((long) samplesPerWriter);
		}
	}

	@Test
	void concurrentStageExternalAndReadersRemainConsistent() throws Exception {
		HarnessMetrics metrics = new HarnessMetrics();
		int writers = 8;
		int recordsPerWriter = 150;
		int readers = 2;
		ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<?>> futures = new ArrayList<>();
		CountingRedis.Snapshot delta = new CountingRedis.Snapshot(1L, 0L, 0L, 0L, 10L, 20L);
		try {
			for (int writer = 0; writer < writers; writer++) {
				int id = writer;
				futures.add(pool.submit(() -> {
					await(start);
					for (int i = 0; i < recordsPerWriter; i++) {
						metrics.stageExternal("shared", 1, "stage-" + id, 1_000L, delta, "ok", "");
						metrics.scenarioStatus("shared", "ok", "detail-" + id);
					}
					return null;
				}));
			}
			for (int reader = 0; reader < readers; reader++) {
				futures.add(pool.submit(() -> {
					await(start);
					for (int i = 0; i < 500; i++) {
						metrics.stages();
						metrics.summary("shared");
						metrics.outcome("shared");
						metrics.lastCounter("shared");
						metrics.protocolsPassed();
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> future : futures) {
				future.get(20L, TimeUnit.SECONDS);
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(metrics.stages()).hasSize(writers * recordsPerWriter);
		assertThat(metrics.summary("shared").get("commands")).isEqualTo((long) (writers * recordsPerWriter));
		assertThat(metrics.lastCounter("shared").commands).isEqualTo((long) (writers * recordsPerWriter));
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

}
