package com.example.configmgr.perf.production;

import java.util.List;
import java.util.function.Supplier;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.perf.redis.Manifest;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisClusterNode;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

final class MemoryPurgeScenario {

	private MemoryPurgeScenario() {
	}

	static final class FindIdsScan implements ProductionScenario {
		@Override
		public String id() {
			return "memory_find_ids_scan";
		}

		/**
		 * 只按本次执行结果判断：大/未知 keyspace 跳过 SPI SCAN 才限制；隔离小 keyspace 成功路径会清掉旧限制。
		 */
		@Override
		public String coverageLimit(ProductionSupport support, Manifest.Dataset dataset) {
			if (dataset == null
					|| !"SKIPPED_LARGE_OR_UNKNOWN_KEYSPACE".equals(dataset.attributes.get("memorySpiExecution"))) {
				return null;
			}
			Object reason = dataset.attributes.get("coverageLimit");
			return reason == null
					? "Redis keyspace is unavailable or exceeds PERF_MEMORY_FIND_IDS_MAX_KEYSPACE; SPI SCAN was not executed"
					: String.valueOf(reason);
		}

		@Override
		public Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) {
			// 条件限制按本次执行重算：先清掉历史 manifest 里可能残留的跳过/限制标记。
			dataset.attributes.remove("coverageLimit");
			dataset.attributes.remove("memorySpiExecution");
			RedisChatMemoryRepository repository = repository(support);
			List<String> ids = List.of(dataset.sessionId + "-a", dataset.sessionId + "-%{x}", dataset.sessionId + "-z");
			dataset.attributes.put("memoryConversationIds", ids);
			support.stage(dataset, "memory_spi_seed_special_ids", () -> isolatedIdentity(support, () -> {
				for (String id : ids) {
					repository.saveAll(id, List.of(new UserMessage("memory-" + id)));
					String key = repository.keyFor(id);
					support.own(dataset, key);
					support.own(dataset, key + ":ver");
					support.own(dataset, key + ":gen");
					support.own(dataset, RedisChatMemoryRepository.stagingIndexKey(id));
				}
			}));
			return dataset;
		}

		@Override
		public void measure(ProductionSupport support, Manifest.Dataset dataset) {
			RedisChatMemoryRepository repository = repository(support);
			@SuppressWarnings("unchecked")
			List<String> expected = ((List<String>) dataset.attributes.get("memoryConversationIds")).stream().sorted().toList();
			int maxKeyspace = support.intEnv("PERF_MEMORY_FIND_IDS_MAX_KEYSPACE", 200_000);
			if (maxKeyspace < 1) {
				throw new IllegalArgumentException("PERF_MEMORY_FIND_IDS_MAX_KEYSPACE must be positive");
			}
			long keyspaceSize = support.stage(dataset, "memory_spi_keyspace_preflight", () -> keyspaceSize(support));
			dataset.attributes.put("memorySpiObservedDbSize", keyspaceSize);
			dataset.attributes.put("memorySpiDbSizeScope",
					"CLUSTER".equals(support.cfg.mode.name()) ? "sum_of_master_dbSize" : "standalone");
			dataset.attributes.put("memorySpiMaxKeyspace", maxKeyspace);
			if (keyspaceSize < 0 || keyspaceSize > maxKeyspace) {
				String limit = keyspaceSize < 0
						? "Redis DBSIZE is unavailable; SPI keyspace SCAN was not executed; use an isolated small keyspace for behavioral coverage"
						: "Redis DBSIZE=" + keyspaceSize + " exceeds PERF_MEMORY_FIND_IDS_MAX_KEYSPACE=" + maxKeyspace
								+ "; SPI keyspace SCAN was not executed; use an isolated small keyspace for behavioral coverage";
				dataset.attributes.put("memorySpiExecution", "SKIPPED_LARGE_OR_UNKNOWN_KEYSPACE");
				dataset.attributes.put("memorySpiScanPages", 0L);
				dataset.attributes.put("coverageLimit", limit);
				support.coverageStatus = "PARTIAL";
				support.coverageReason = id() + ": " + limit;
				support.faultSkipped(dataset, "scan");
				support.check(dataset, "memory_spi_large_keyspace_scan_refused", true, limit);
				dataset.state = "measured";
				return;
			}

			dataset.attributes.put("memorySpiExecution", "EXECUTED_BOUNDED_KEYSPACE");
			dataset.attributes.remove("coverageLimit");
			long scanBefore = support.commandMetrics.keyspaceScanPages();
			List<String> actual = support.stage(dataset, "memory_spi_find_ids",
					() -> isolatedIdentity(support, repository::findConversationIds));
			dataset.attributes.put("memorySpiScanPages", support.commandMetrics.keyspaceScanPages() - scanBefore);
			support.require(dataset, "memory_spi_real_ids_sorted", actual.equals(expected),
					"real SPI enumeration returns this scenario's unescaped sorted conversation ids, excluding ver/gen/staging");
			support.require(dataset, "memory_spi_scan_measured", support.commandMetrics.keyspaceScanPages() > scanBefore,
					"the real SPI SCAN is included in command evidence");
			if (!support.faultEnabled("scan")) {
				support.faultSkipped(dataset, "scan");
			}
			else {
				support.stage(dataset, "memory_spi_scan_fault", () -> {
					support.faults.failNext("scan", "");
					RuntimeException thrown = null;
					List<String> partial = null;
					try {
						partial = isolatedIdentity(support, repository::findConversationIds);
					}
					catch (RuntimeException ex) {
						thrown = ex;
					}
					try {
						support.requireFaultsDrained(dataset, "memory_spi_scan_rule_consumed");
					}
					finally {
						support.faults.clear();
					}
					support.require(dataset, "memory_spi_fault_throws_state_unavailable",
							thrown instanceof AiStateUnavailableException,
							"production SPI scan failure throws AiStateUnavailableException: " + thrown);
					support.require(dataset, "memory_spi_fault_no_partial_result", partial == null,
							"production SPI scan failure returns no partial id list");
					dataset.attributes.put("memorySpiFaultException",
							thrown == null ? null : thrown.getClass().getSimpleName());
					dataset.attributes.put("memorySpiFaultConsumed", true);
					dataset.attributes.put("memorySpiFaultResultCount", 0);
				});
				support.require(dataset, "memory_spi_recovers_after_fault", support.stage(dataset, "memory_spi_recover",
						() -> isolatedIdentity(support, repository::findConversationIds)).equals(expected),
						"SPI enumeration returns the exact ids again after the fault clears");
			}
			dataset.state = "measured";
		}

		private static RedisChatMemoryRepository repository(ProductionSupport support) {
			return new RedisChatMemoryRepository(support.redis, new MessageJsonCodec(), support.ttl());
		}

		private static long keyspaceSize(ProductionSupport support) {
			RedisConnectionFactory factory = support.redis.getConnectionFactory();
			if (factory == null) {
				return -1L;
			}
			try (RedisConnection connection = factory.getConnection()) {
				if (connection instanceof RedisClusterConnection cluster) {
					long total = 0L;
					boolean foundMaster = false;
					for (RedisClusterNode node : cluster.clusterGetNodes()) {
						if (!node.isMaster()) {
							continue;
						}
						foundMaster = true;
						Long size = cluster.serverCommands().dbSize(node);
						if (size == null || size < 0) {
							return -1L;
						}
						total += size;
					}
					return foundMaster ? total : -1L;
				}
				if (connection.serverCommands() == null) {
					return -1L;
				}
				Long size = connection.serverCommands().dbSize();
				return size == null ? -1L : size;
			}
			catch (RuntimeException ex) {
				return -1L;
			}
		}

		private static <T> T isolatedIdentity(ProductionSupport support, Supplier<T> body) {
			try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(support.cfg.tenantId,
					scenarioUserId(support))) {
				return body.get();
			}
		}

		private static void isolatedIdentity(ProductionSupport support, Runnable body) {
			isolatedIdentity(support, () -> {
				body.run();
				return null;
			});
		}

		private static long scenarioUserId(ProductionSupport support) {
			return support.cfg.userId + 1_000_000_000L + (support.cfg.namespace.hashCode() & 0x3fffffffL);
		}
	}
}
