package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.ValueOperations;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 守卫读失败必须 <b>fail-closed</b>：销毁场景下"守卫状态不可知"不等于"没装守卫"。
 *
 * <p>证红：把 {@link SessionPurgeGuard#isArmed(String)} 的 catch 改回 {@code return false}，
 * 两条用例都会红（读失败被当成"可以写"，记忆/历史就会在销毁后复活）。
 */
class SessionPurgeGuardFailClosedTest {

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	@Test
	void readFailureThrowsInsteadOfPretendingNotArmed() {
		when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("Redis 抖动"));
		SessionPurgeGuard guard = new SessionPurgeGuard(this.redis);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			assertThatThrownBy(() -> guard.isArmed("s-1"))
				.as("销毁场景：读不出来必须拒绝写回，不能按未装守卫放行")
				.isInstanceOf(AiStateUnavailableException.class);
		}
	}

	@Test
	void memorySaveAllDoesNotWriteWhenGuardStateIsUnknown() {
		when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("Redis 抖动"));
		@SuppressWarnings("unchecked")
		org.springframework.data.redis.core.ValueOperations<String, String> values = mock(
				org.springframework.data.redis.core.ValueOperations.class);
		when(this.redis.opsForValue()).thenReturn(values);
		SessionPurgeGuard guard = new SessionPurgeGuard(this.redis);
		RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.redis,
				new MessageJsonCodec(), Duration.ofHours(24), guard);

		assertThatThrownBy(() -> repository.saveAll("s-1", List.of(new UserMessage("收盘写回"))))
			.as("守卫状态不可知时不得写回记忆")
			.isInstanceOf(AiStateUnavailableException.class);
		// 守卫在读失败后立刻抛出，后续任何 Redis 写口都不应被触达（写入路径已中止）
		verifyNoInteractions(values);
	}

	@Test
	void blankSessionIsNotArmedAndTrueMeansArmed() {
		when(this.redis.hasKey("ai:purge:guard:s-1")).thenReturn(Boolean.TRUE);
		SessionPurgeGuard guard = new SessionPurgeGuard(this.redis);

		assertThat(guard.isArmed(" ")).isFalse();
		assertThat(guard.isArmed("s-1")).isTrue();
	}

	@Test
	void pendingKeepsArmedAndRetentionCannotBeStolenByOldPurgeId() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		SessionPurgeGuard guard = new SessionPurgeGuard(fake.redis);
		fake.strings.put(SessionPurgeGuard.PENDING_PREFIX + "s-1", "{\"purgeId\":\"p-new\"}");

		assertThat(guard.isArmed("s-1")).as("guard key 不存在时 pending 仍使其 armed").isTrue();

		guard.arm("s-1", "p-new|tester", Duration.ofHours(24));
		assertThat(guard.isRetainedOrArmedIfOwner("s-1", "p-old", "old", Duration.ofHours(1)))
			.as("旧 purgeId 不得改新守卫").isFalse();
		assertThat(fake.strings.get("ai:purge:guard:s-1")).isEqualTo("p-new|tester");
		assertThat(guard.isRetainedOrArmedIfOwner("s-1", "p-new", "tester", Duration.ofHours(1))).isTrue();
		assertThat(fake.ttls.get("ai:purge:guard:s-1")).isEqualTo(Duration.ofHours(1));
	}

	@Test
	void disarmOnlyRemovesGuardOwnedBySamePurgeId() {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		SessionPurgeGuard guard = new SessionPurgeGuard(fake.redis);
		guard.arm("s-1", "p-new|tester", Duration.ofHours(1));

		assertThat(guard.disarmQuietly("s-1", "p-old")).as("旧 purgeId 不得删新守卫").isFalse();
		assertThat(fake.strings).as("他主守卫必须保留").containsKey(SessionPurgeGuard.KEY_PREFIX + "s-1");

		assertThat(guard.disarmQuietly("s-1", "p-new")).isTrue();
		assertThat(fake.strings).doesNotContainKey(SessionPurgeGuard.KEY_PREFIX + "s-1");
	}

	@Test
	void malformedAndNonObjectAnchorsFailClosedForReadsButArmRebuildsMinimalAnchor() throws Exception {
		PurgeFakeRedis fake = new PurgeFakeRedis();
		SessionPurgeGuard guard = new SessionPurgeGuard(fake.redis);
		String anchorKey = AiSessionService.keyFor("s-1", 1L, 101L);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			fake.strings.put(anchorKey, "{malformed");
			assertThatThrownBy(() -> guard.isArmed("s-1"))
				.as("普通读取对坏 JSON 保持失败关闭")
				.isInstanceOf(AiStateUnavailableException.class);

			guard.arm("s-1", "p-new|tester", Duration.ofHours(1));

			JsonNode anchor = AiJsonUtils.OBJECT_MAPPER.readTree(fake.strings.get(anchorKey));
			assertThat(anchor.path("sessionId").asText()).isEqualTo("s-1");
			assertThat(anchor.path("tenantId").asText()).isEqualTo("1");
			assertThat(anchor.path("userId").asText()).isEqualTo("101");
			assertThat(anchor.path("purging").asBoolean()).isTrue();
			assertThat(anchor.path("purgingOwner").asText()).isEqualTo("p-new|");
			assertThat(fake.strings.get("ai:purge:guard:1:101:s-1")).isEqualTo("p-new|tester");

			String nonObjectKey = AiSessionService.keyFor("s-2", 1L, 101L);
			fake.strings.put(nonObjectKey, "[\"not-object\"]");
			assertThatThrownBy(() -> guard.isArmed("s-2"))
				.as("非对象锚点普通读取同样失败关闭")
				.isInstanceOf(AiStateUnavailableException.class);
			guard.arm("s-2", "p-next|tester", Duration.ofHours(1));
			JsonNode rebuilt = AiJsonUtils.OBJECT_MAPPER.readTree(fake.strings.get(nonObjectKey));
			assertThat(rebuilt.isObject()).isTrue();
			assertThat(rebuilt.path("purgingOwner").asText()).isEqualTo("p-next|");
		}
	}

	@Test
	void armStillThrowsWhenRedisReadFails() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenThrow(new IllegalStateException("Redis 抖动"));
		SessionPurgeGuard guard = new SessionPurgeGuard(redis);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			assertThatThrownBy(() -> guard.arm("s-1", "p-1|tester", Duration.ofHours(1)))
				.as("Redis 读取异常不得被坏锚点容忍逻辑吞掉")
				.isInstanceOf(AiStateUnavailableException.class);
		}
	}

}
