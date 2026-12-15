package com.example.configmgr.ai.session;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class RedisClusterScanSupportTest {

	private static final String PENDING_PREFIX = "ai:purge:pending:";

	private static final RedisClusterScanSupport.ScanBudget DEFAULT_BUDGET =
			RedisClusterScanSupport.ScanBudget.of(1024, 4096, Duration.ofSeconds(2));

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private void pending(String sessionId) {
		this.fake.strings.put(PENDING_PREFIX + sessionId,
				"{\"sessionId\":\"" + sessionId + "\",\"purgeId\":\"p-" + sessionId
						+ "\",\"requestedBy\":\"t\",\"attempts\":0,\"nextAtMs\":0,\"createdAtMs\":0}");
	}

	private List<String> scanPending(int maxKeys) {
		RedisClusterScanSupport.ScanBudget budget = maxKeys > 0
				? RedisClusterScanSupport.ScanBudget.of(maxKeys, 4096, Duration.ofSeconds(2))
				: DEFAULT_BUDGET;
		return RedisClusterScanSupport.scan(this.fake.redis,
				ScanOptions.scanOptions().match(PENDING_PREFIX + "*").count(256).build(),
				budget);
	}

	@Test
	void onlyScanBudgetOverloadAndNoTopologyBranchTypesRemain() {
		assertThat(Arrays.stream(RedisClusterScanSupport.class.getDeclaredMethods())
				.filter(method -> "scan".equals(method.getName()))
				.map(method -> Arrays.asList(method.getParameterTypes())))
			.as("仅保留 ScanBudget 入口，删除旧 maxKeys 兼容重载")
			.containsExactly(List.of(StringRedisTemplate.class, ScanOptions.class,
					RedisClusterScanSupport.ScanBudget.class));
		assertThat(Arrays.stream(RedisClusterScanSupport.class.getDeclaredFields()).map(Field::getName))
			.as("旧重载专用的默认常量一并删除")
			.doesNotContain("DEFAULT_MAX_KEYS", "DEFAULT_MAX_CURSOR_ADVANCES", "DEFAULT_MAX_WORK");
		List<String> typeNames = Arrays.stream(RedisClusterScanSupport.class.getDeclaredMethods())
			.flatMap(method -> Stream.concat(Stream.of(method.getReturnType()), Arrays.stream(method.getParameterTypes())))
			.map(Class::getSimpleName)
			.toList();
		assertThat(typeNames)
			.as("扫描实现不得依赖连接类型或 Cluster 节点类型")
			.doesNotContain("RedisClusterConnection", "RedisClusterNode");
		assertThat(Arrays.stream(RedisClusterScanSupport.class.getDeclaredMethods()).map(Method::getName))
			.as("不得按连接拓扑拆分实现")
			.doesNotContain("scanCluster", "scanSingle");
	}

	@Test
	void standaloneAndClusterReturnTheSameResultThroughOneTemplateScan() {
		pending("s-1");
		pending("s-2");
		this.fake.clusterMode = false;
		List<String> standalone = scanPending(0);
		this.fake.clusterMode = true;
		List<String> cluster = scanPending(0);

		assertThat(cluster).containsExactlyInAnyOrderElementsOf(standalone);
		assertThat(standalone).containsExactlyInAnyOrder(
				PENDING_PREFIX + "s-1",
				PENDING_PREFIX + "s-2");
		verify(this.fake.redis, times(2)).scan(any(ScanOptions.class));
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void scanFailurePropagatesAndReturnsNoPartialResultInBothTopologies() {
		pending("s-1");
		this.fake.failScan = true;

		assertThatThrownBy(() -> scanPending(0))
			.as("扫描失败必须上抛，不能用部分结果冒充完整")
			.isInstanceOf(AiStateUnavailableException.class);
		this.fake.clusterMode = true;
		assertThatThrownBy(() -> scanPending(0))
			.as("Cluster 同样从同一模板抽象上抛")
			.isInstanceOf(AiStateUnavailableException.class);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void resultOverflowFailsInsteadOfReturningPartialResult() {
		pending("s-1");
		pending("s-2");

		assertThatThrownBy(() -> scanPending(1)).isInstanceOf(AiStateUnavailableException.class);
		assertThat(this.fake.standaloneCursorCloses).isEqualTo(1);
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void archivePatternEscapesGlobCharactersWithoutTopologyBranch() {
		this.fake.strings.put("ai:archive:a*b:1", "[]");
		this.fake.strings.put("ai:archive:axb:1", "[]");

		List<String> scanned = RedisClusterScanSupport.scan(this.fake.redis,
				ScanOptions.scanOptions().match("ai:archive:a\\*b:*").count(256).build(), DEFAULT_BUDGET);

		assertThat(scanned).containsExactly("ai:archive:a*b:1");
		verify(this.fake.redis).scan(any(ScanOptions.class));
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void conversationEnumerationKeepsFilteringUnescapeAndOrderingInBothTopologies() {
		this.fake.strings.put("chat:mem:1:101:{z}", "[]");
		this.fake.strings.put("chat:mem:1:101:{%7Ba%7Db}", "[]");
		this.fake.strings.put("chat:mem:staging:1:101:{ignored}:token", "[]");
		this.fake.strings.put("chat:mem:2:202:{other}", "[]");

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis,
					new MessageJsonCodec(), Duration.ofHours(1));

			this.fake.clusterMode = false;
			List<String> standalone = repository.findConversationIds();
			this.fake.clusterMode = true;
			List<String> cluster = repository.findConversationIds();

			assertThat(standalone).containsExactly("z", "{a}b");
			assertThat(cluster).containsExactlyElementsOf(standalone);
		}
		verify(this.fake.redis, times(2)).scan(any(ScanOptions.class));
		verify(this.fake.redis, never()).getConnectionFactory();
	}

	@Test
	void conversationEnumerationFailsClosedOnScanFailure() {
		this.fake.strings.put("chat:mem:1:101:{first}", "[]");
		this.fake.failScan = true;

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis,
					new MessageJsonCodec(), Duration.ofHours(1));

			assertThatThrownBy(repository::findConversationIds).isInstanceOf(AiStateUnavailableException.class);
		}
		verify(this.fake.redis, never()).getConnectionFactory();
	}

}
