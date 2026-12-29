package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 登记不确认 = 不可用；受控新建写入不可变整数 conversationVersion；已有锚点撞号直接 EXISTED，
 * 不覆盖版本、不续期；存在性读取不再隐式登记或续期。
 */
class AiSessionServiceRegistrationUnavailableTest {

	private static final String SESSION = "1700000000123";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	@Test
	void anUnavailableRedisYieldsUnavailableInsteadOfACreatedSession() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
			.thenThrow(new IllegalStateException("Redis 不可用（用例）"));
		AiSessionService sessions = new AiSessionService(redis, new AiProperties());

		AiSessionService.Registration result = sessions.register(SESSION, 1L, 101L);

		assertThat(result).as("记录没有写成 ⇒ 不得报 CREATED（发号入口据此返回不可用）")
			.isEqualTo(AiSessionService.Registration.UNAVAILABLE);
	}

	@Test
	void newRegistrationWritesCurrentConversationVersionAsImmutableInteger() throws Exception {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		AiSessionService sessions = new AiSessionService(fake.redis, new AiProperties());

		AiSessionService.Registration result = sessions.register(SESSION, TENANT, USER);

		assertThat(result).isEqualTo(AiSessionService.Registration.CREATED);
		String raw = fake.strings.get(AiSessionService.keyFor(SESSION, TENANT, USER));
		assertThat(raw).isNotNull();
		JsonNode anchor = AiJsonUtils.OBJECT_MAPPER.readTree(raw);
		assertThat(anchor.get("conversationVersion").isIntegralNumber())
			.as("conversationVersion 必须写成 JSON 整数")
			.isTrue();
		assertThat(anchor.get("conversationVersion").asLong())
			.isEqualTo(AiConversationVersionGuard.CURRENT);
		assertThat(raw).contains("\"conversationVersion\":1");
	}

	@Test
	void existingAnchorIsExistedWithoutOverwritingVersionOrRenewingTtl() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		AiSessionService sessions = new AiSessionService(fake.redis, new AiProperties());
		String key = AiSessionService.keyFor(SESSION, TENANT, USER);
		String existing = "{\"sessionId\":\"" + SESSION + "\",\"conversationVersion\":1,"
				+ "\"tenantId\":\"1\",\"userId\":\"101\"}";
		Duration originalTtl = Duration.ofMinutes(5);
		fake.strings.put(key, existing);
		fake.ttls.put(key, originalTtl);

		AiSessionService.Registration result = sessions.register(SESSION, TENANT, USER);

		assertThat(result).isEqualTo(AiSessionService.Registration.EXISTED);
		assertThat(fake.strings.get(key)).isEqualTo(existing);
		assertThat(fake.ttls.get(key)).as("撞号旧锚点不得续期").isEqualTo(originalTtl);
	}

	@Test
	void existingLegacyAnchorIsNotBackfilledOrRenewed() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		AiSessionService sessions = new AiSessionService(fake.redis, new AiProperties());
		String key = AiSessionService.keyFor(SESSION, TENANT, USER);
		String legacy = "{\"sessionId\":\"" + SESSION + "\",\"lastActivity\":\"2026-12-29T00:00:00Z\","
				+ "\"tenantId\":\"1\",\"userId\":\"101\"}";
		Duration originalTtl = Duration.ofMinutes(5);
		fake.strings.put(key, legacy);
		fake.ttls.put(key, originalTtl);

		assertThat(sessions.register(SESSION, TENANT, USER)).isEqualTo(AiSessionService.Registration.EXISTED);
		assertThat(fake.strings.get(key)).as("撞号不得为无版本旧锚点回填版本").isEqualTo(legacy);
		assertThat(fake.ttls.get(key)).isEqualTo(originalTtl);
	}

	@Test
	void hasExistingSessionDoesNotImplicitlyCreateAnchor() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		AiSessionService sessions = new AiSessionService(fake.redis, new AiProperties());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
			assertThat(sessions.hasExistingSession(SESSION)).isFalse();
		}

		assertThat(fake.strings).doesNotContainKey(AiSessionService.keyFor(SESSION, TENANT, USER));
		assertThat(fake.ttls).isEmpty();
		assertThat(fake.deleted).isEmpty();
	}

	@Test
	void hasExistingSessionDoesNotRenewExistingAnchor() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		AiSessionService sessions = new AiSessionService(fake.redis, new AiProperties());
		String key = AiSessionService.keyFor(SESSION, TENANT, USER);
		String existing = "{\"sessionId\":\"" + SESSION + "\",\"conversationVersion\":1}";
		Duration originalTtl = Duration.ofMinutes(5);
		fake.strings.put(key, existing);
		fake.ttls.put(key, originalTtl);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
			assertThat(sessions.hasExistingSession(SESSION)).isTrue();
		}

		assertThat(fake.strings.get(key)).isEqualTo(existing);
		assertThat(fake.ttls.get(key)).isEqualTo(originalTtl);
	}

	@Test
	void hasSessionNeitherCreatesNorRenewsAnchor() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		AiSessionService sessions = new AiSessionService(fake.redis, new AiProperties());
		String key = AiSessionService.keyFor(SESSION, TENANT, USER);
		Duration originalTtl = Duration.ofMinutes(5);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
			assertThat(sessions.hasSession(SESSION)).isFalse();
			assertThat(fake.strings).doesNotContainKey(key);

			String existing = "{\"sessionId\":\"" + SESSION + "\",\"conversationVersion\":1}";
			fake.strings.put(key, existing);
			fake.ttls.put(key, originalTtl);
			assertThat(sessions.hasSession(SESSION)).isTrue();
			assertThat(fake.strings.get(key)).isEqualTo(existing);
			assertThat(fake.ttls.get(key)).isEqualTo(originalTtl);
		}
	}

}
