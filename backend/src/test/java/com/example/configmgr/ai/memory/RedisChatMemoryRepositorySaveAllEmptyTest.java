package com.example.configmgr.ai.memory;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code saveAll} 空列表分支的真 Redis 契约（fix round 1）。
 *
 * <p>空（或 null）列表 = "清空该会话记忆"，委托 {@code deleteByConversationId}：
 * 一条同槽脚本删除<b>本身份</b>的会话数据键并推进版本/代次，不再做「数据键 + 全局索引」多键 Lua。
 * 数据键形如 {@code chat:mem:<tenantId>:<userId>:{<escapedId>}}，所以本类用
 * {@link TenantContextExtension} 按用例提供身份作用域，不依赖其他测试类泄漏的线程上下文。
 *
 * <p>真 Redis 用例使用<b>独立 DB 9</b>（`LettuceConnectionFactory#setDatabase(9)`），
 * 只清理本用例的随机 cid 键，<b>不碰开发库 DB 0</b>。
 */
@ExtendWith(TenantContextExtension.class)
class RedisChatMemoryRepositorySaveAllEmptyTest {

	private static final Duration TTL = Duration.ofHours(6);

	@Test
	void emptySaveAllClearsTheIdentityScopedConversationKey() {
		FakeMemoryRedis fake = new FakeMemoryRedis();
		RedisChatMemoryRepository repository = new RedisChatMemoryRepository(fake.redis,
				new MessageJsonCodec(), TTL);
		String taggedKey = repository.keyFor("s-1");
		fake.lists.put(taggedKey, new java.util.concurrent.CopyOnWriteArrayList<>(List.of("tagged")));

		repository.saveAll("s-1", List.of());

		assertFalse(fake.hasKey(taggedKey));
		assertEquals(1, fake.scriptCalls.get(), "清空是一条同槽脚本（删数据 + 推进代次/版本 + 续 TTL）");
		assertEquals(List.of(taggedKey), fake.deletedKeys,
				"只删本身份的会话数据键；版本/代次计数器保留并推进");
	}

	@Test
	void nullSaveAllClearsTheIdentityScopedConversationKey() {
		FakeMemoryRedis fake = new FakeMemoryRedis();
		RedisChatMemoryRepository repository = new RedisChatMemoryRepository(fake.redis,
				new MessageJsonCodec(), TTL);
		String taggedKey = repository.keyFor("s-1");
		fake.lists.put(taggedKey, new java.util.concurrent.CopyOnWriteArrayList<>(List.of("tagged")));

		repository.saveAll("s-1", null);

		assertFalse(fake.hasKey(taggedKey));
		assertEquals(1, fake.scriptCalls.get(), "清空走一条同槽脚本（删数据 + 推进代次/版本）");
	}

	// ── 真 Redis 行为实证：独立 DB 9（不可用时跳过） ──────────────────────────

	// 端点默认同本机 Memurai（127.0.0.1:6379）；可被系统属性覆盖（-Dtest.redis.host / -Dtest.redis.port）。
	// 库号固定 DB 9，避免清理开发库 DB 0 的索引/会话键。
	private static final String REDIS_HOST = System.getProperty("test.redis.host", "127.0.0.1");

	private static final int REDIS_PORT = Integer.parseInt(System.getProperty("test.redis.port", "6379"));

	private static final int REDIS_DB = Integer.parseInt(System.getProperty("test.redis.db", "9"));

	private LettuceConnectionFactory connectionFactory;

	private StringRedisTemplate template;

	private final String conversationId = "o-r3-" + UUID.randomUUID();

	@AfterEach
	void cleanup() {
		if (this.template != null) {
			try {
				RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.template,
						new MessageJsonCodec(), TTL);
				// 默认身份（1/101）与跨身份用例使用的 2/202 都按同一 cid 清理，避免 DB9 残留。
				this.template.delete(repository.keyFor(this.conversationId));
				try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
					this.template.delete(repository.keyFor(this.conversationId));
				}
			}
			catch (Exception ignore) {
				// 不可达态：用例已被 assumeTrue 跳过，清理同样无从执行 —— 不得因此把 SKIP 变成 ERROR
			}
			this.connectionFactory.destroy();
		}
	}

	@Test
	void emptySaveAllOnRealRedisRemovesTheConversationKey() {
		Assumptions.assumeTrue(connect(),
				"Redis 不可达（" + REDIS_HOST + ":" + REDIS_PORT + "）或 DB " + REDIS_DB + " 不可用，跳过真 Redis 实证");
		MessageJsonCodec codec = new MessageJsonCodec();
		RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.template, codec, TTL);
		String taggedKey = repository.keyFor(this.conversationId);

		// 前置：本身份的数据键写入成功并带 TTL
		repository.saveAll(this.conversationId, List.of(new UserMessage("hello")));
		assertTrue(Boolean.TRUE.equals(this.template.hasKey(taggedKey)), "数据键应存在");
		Long ttl = this.template.getExpire(taggedKey);
		assertNotNull(ttl);
		assertTrue(ttl > 0 && ttl <= repository.getTtl().toSeconds(),
				"RENAME 后 final TTL 应为内容 TTL（口子 TTL + 宽限），实际 " + ttl);

		repository.saveAll(this.conversationId, List.of());
		assertFalse(Boolean.TRUE.equals(this.template.hasKey(taggedKey)), "空列表应删除数据键");
		assertTrue(repository.findByConversationId(this.conversationId).isEmpty(), "历史应读空");
		assertEquals(List.of(), repository.findByConversationId(this.conversationId));
	}

	@Test
	void sameConversationIdUnderAnotherIdentityIsIsolatedOnRealRedis() {
		Assumptions.assumeTrue(connect(),
				"Redis 不可达（" + REDIS_HOST + ":" + REDIS_PORT + "）或 DB " + REDIS_DB + " 不可用，跳过真 Redis 实证");
		RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.template,
				new MessageJsonCodec(), TTL);
		repository.saveAll(this.conversationId, List.of(new UserMessage("tenant-1")));

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
			assertEquals(List.of(), texts(repository.findByConversationId(this.conversationId)),
					"另一身份不得读到本会话");
			repository.saveAll(this.conversationId, List.of(new UserMessage("tenant-2")));
		}

		assertEquals(List.of("tenant-1"), texts(repository.findByConversationId(this.conversationId)),
				"另一身份的写入不得覆盖本身份窗口");
	}

	private boolean connect() {
		this.connectionFactory = new LettuceConnectionFactory(REDIS_HOST, REDIS_PORT);
		this.connectionFactory.setDatabase(REDIS_DB);
		this.connectionFactory.afterPropertiesSet();
		this.template = new StringRedisTemplate(this.connectionFactory);
		try {
			assertEquals(REDIS_DB, this.connectionFactory.getDatabase());
			try (RedisConnection connection = this.connectionFactory.getConnection()) {
				return "PONG".equalsIgnoreCase(connection.ping());
			}
		}
		catch (Exception ex) {
			return false;
		}
	}

	private static List<String> texts(List<org.springframework.ai.chat.messages.Message> messages) {
		return messages.stream().map(org.springframework.ai.chat.messages.Message::getText).toList();
	}

}
