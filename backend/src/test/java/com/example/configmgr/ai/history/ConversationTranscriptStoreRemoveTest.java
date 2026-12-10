package com.example.configmgr.ai.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 删除语义（同 epoch 防复活 / 旧 fence 拒绝 / 重复删除幂等）需要真实 Redis Lua 行为。
 *
 * <p>只在显式给出 {@code -Dai.test.redis.port=<一次性隔离实例端口>} 时执行，并明确拒绝共享 6379；
 * 未给端口时跳过 ⇒ 默认 CI 记为 <b>NOT_RUN</b>，不得算 PASS。
 */
class ConversationTranscriptStoreRemoveTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	/** 共享服务端口：真实 Redis 用例不得回落到它。 */
	private static final int SHARED_SERVICE_PORT = 6379;

	private LettuceConnectionFactory factory;

	private ConversationTranscriptStore store;

	private String sessionId;

	private TranscriptEntry plain;

	@BeforeEach
	void setUp() {
		String port = System.getProperty("ai.test.redis.port");
		Assumptions.assumeTrue(port != null && !port.isBlank(),
				"本类需 -Dai.test.redis.port=<一次性隔离实例端口>；默认 CI 记为 NOT_RUN（不是 PASS）");
		int isolatedPort = Integer.parseInt(port.trim());
		assertThat(isolatedPort).as("禁止连接共享 6379 服务实例").isNotEqualTo(SHARED_SERVICE_PORT);
		this.factory = new LettuceConnectionFactory("127.0.0.1", isolatedPort);
		this.factory.afterPropertiesSet();
		this.factory.start();
		this.store = new ConversationTranscriptStore(new StringRedisTemplate(this.factory),
				Duration.ofHours(1));
		this.sessionId = "remove-" + UUID.randomUUID();
		this.plain = TranscriptEntries.assistant("run-remove", 0L, 1L, "被接管正文", null, null);
	}

	@AfterEach
	void tearDown() {
		if (this.factory != null) {
			this.factory.destroy();
		}
	}

	@Test
	void sameEpochRemoveBlocksResurrectionAndAllowsNewEpoch() {
		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 5L)).isTrue();
		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 5L)).isTrue();

		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 5L)).isFalse();
		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 5L)).isTrue();
		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 6L)).isTrue();
		assertThat(entryIds()).containsExactly(this.plain.entryId());
	}

	@Test
	void olderFenceCannotRemoveOrResurrectTheEntry() {
		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 5L)).isTrue();

		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 4L)).isFalse();
		assertThat(entryIds()).containsExactly(this.plain.entryId());
		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 5L)).isTrue();
		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 4L)).isFalse();
		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 4L)).isFalse();
	}

	@Test
	void repeatedRemoveIsIdempotentWithoutReopeningTheSameFence() {
		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 5L)).isTrue();
		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 5L)).isTrue();

		assertThat(this.store.remove(this.sessionId, TENANT, USER, List.of(this.plain.entryId()), 5L)).isTrue();

		assertThat(entryIds()).isEmpty();
		assertThat(this.store.append(this.sessionId, TENANT, USER, List.of(this.plain), 5L)).isFalse();
	}

	private List<String> entryIds() {
		return this.store.readPage(this.sessionId, TENANT, USER, null, 500).entries()
			.stream().map(TranscriptEntry::entryId).toList();
	}
}
