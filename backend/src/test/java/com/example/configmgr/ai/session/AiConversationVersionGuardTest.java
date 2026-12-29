package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.SessionExpiredException;
import com.example.configmgr.common.SessionPurgedException;
import com.fasterxml.jackson.databind.JsonNode;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话主版本判定的逐状态口径：CURRENT、合法旧版、首版无版本/坏版本、缺锚点、Redis 不可知、purge 优先、
 * 身份隔离以及 purge arm 合并锚点时保留 conversationVersion。
 */
class AiConversationVersionGuardTest {

	private static final String SESSION = "1001";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final AiConversationVersionGuard guard = new AiConversationVersionGuard(this.fake.redis);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void currentVersionAnchorIsCurrent() {
		putAnchor("{\"sessionId\":\"1001\",\"tenantId\":\"1\",\"userId\":\"101\",\"conversationVersion\":1}");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.CURRENT);
		assertThat(this.guard.requireCurrent(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.CURRENT);
	}

	@Test
	void legalOlderIntegerVersionIsUnsupported() {
		putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.UNSUPPORTED);
		assertThatThrownBy(() -> this.guard.requireCurrent(SESSION))
			.isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
				assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);
				assertThat(ex.httpStatus().value()).isEqualTo(409);
			});
	}

	@Test
	void nonCurrentIntegerVersionIsUnsupported() {
		putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":2}");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.UNSUPPORTED);
	}

	@Test
	void legacyVersionlessAnchorIsInvalid() {
		putAnchor("{\"sessionId\":\"1001\",\"lastActivity\":\"2026-12-29T00:00:00Z\",\"tenantId\":\"1\",\"userId\":\"101\"}");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.INVALID);
		assertThatThrownBy(() -> this.guard.requireCurrent(SESSION))
			.isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
				assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
				assertThat(ex.httpStatus().value()).isEqualTo(503);
			});
	}

	@Test
	void nonIntegerVersionIsInvalid() {
		for (String version : new String[] { "\"1\"", "1.5", "null", "true" }) {
			putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":" + version + "}");

			assertThat(this.guard.evaluate(SESSION))
				.as("conversationVersion=%s 属于非整数", version)
				.isEqualTo(AiConversationVersionGuard.VersionDecision.INVALID);
		}
	}

	@Test
	void malformedOrNonObjectAnchorIsInvalid() {
		for (String raw : new String[] { "not-json", "[]", "null" }) {
			putAnchor(raw);

			assertThat(this.guard.evaluate(SESSION))
				.as("锚点不可解析或不是对象：%s", raw)
				.isEqualTo(AiConversationVersionGuard.VersionDecision.INVALID);
		}
	}

	@Test
	void missingAnchorIsNotFoundAndRequireCurrentFailsAsExpired() {
		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.NOT_FOUND);
		assertThatThrownBy(() -> this.guard.requireCurrent(SESSION))
			.isInstanceOf(SessionExpiredException.class);
	}

	@Test
	void redisFailureIsUnavailable() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
		AiConversationVersionGuard failing = new AiConversationVersionGuard(redis);

		assertThat(failing.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.UNAVAILABLE);
		assertThatThrownBy(() -> failing.requireCurrent(SESSION))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void anchorReadFailureIsUnavailable() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.hasKey(anyString())).thenReturn(false);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenThrow(new IllegalStateException("get down"));
		AiConversationVersionGuard failing = new AiConversationVersionGuard(redis);

		assertThat(failing.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.UNAVAILABLE);
	}

	@Test
	void directReadAllowsCurrentUnsupportedNotFoundAndPurgingButRejectsInvalidAndUnavailable() {
		putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");
		assertThat(this.guard.requireDirectReadAllowed(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.CURRENT);

		putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");
		assertThat(this.guard.requireDirectReadAllowed(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.UNSUPPORTED);

		this.fake.strings.remove(AiSessionService.keyFor(SESSION, TENANT, USER));
		assertThat(this.guard.requireDirectReadAllowed(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.NOT_FOUND);

		putAnchor("{\"sessionId\":\"1001\"}");
		assertThatThrownBy(() -> this.guard.requireDirectReadAllowed(SESSION))
			.isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
				assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
				assertThat(ex.httpStatus().value()).isEqualTo(503);
			});

		putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");
		this.fake.strings.put(SessionPurgeGuard.keyFor(SESSION, TENANT, USER), "purge-1|tester");
		assertThat(this.guard.requireDirectReadAllowed(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.PURGING);

		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
		AiConversationVersionGuard failing = new AiConversationVersionGuard(redis);
		assertThatThrownBy(() -> failing.requireDirectReadAllowed(SESSION))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void malformedAnchorLogsWarnWithSessionIdAndThrowableWithoutRawAnchor() {
		Logger logger = (Logger) LoggerFactory.getLogger(AiConversationVersionGuard.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			String raw = "{not-json-secret-anchor";
			putAnchor(raw);

			assertThat(this.guard.evaluate(SESSION))
				.isEqualTo(AiConversationVersionGuard.VersionDecision.INVALID);
			ILoggingEvent event = appender.list.stream()
				.filter(item -> item.getLevel() == Level.WARN
						&& item.getFormattedMessage().contains("Failed to parse conversation version anchor"))
				.findFirst()
				.orElseThrow();
			assertThat(event.getFormattedMessage()).contains("sessionId=" + SESSION);
			assertThat(event.getFormattedMessage()).doesNotContain(raw);
			assertThat(event.getThrowableProxy()).isNotNull();

			appender.list.clear();
			putAnchor("{\"sessionId\":\"1001\"}");
			assertThat(this.guard.evaluate(SESSION))
				.isEqualTo(AiConversationVersionGuard.VersionDecision.INVALID);
			assertThat(appender.list).isEmpty();
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	@Test
	void unknownGuardStateIsUnavailable() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.hasKey(anyString())).thenReturn((Boolean) null);
		AiConversationVersionGuard failing = new AiConversationVersionGuard(redis);

		assertThat(failing.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.UNAVAILABLE);
	}

	@Test
	void purgeGuardTakesPriorityOverVersionAndJsonValidity() {
		putAnchor("not-json");
		this.fake.strings.put(SessionPurgeGuard.keyFor(SESSION, TENANT, USER), "purge-1|tester");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.PURGING);
		assertThatThrownBy(() -> this.guard.requireCurrent(SESSION))
			.isInstanceOf(SessionPurgedException.class);
	}

	@Test
	void purgePendingTakesPriorityOverVersion() {
		putAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");
		this.fake.strings.put(SessionPurgePendingStore.pendingKey(SESSION, TENANT, USER), "{\"purgeId\":\"p1\"}");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.PURGING);
	}

	@Test
	void versionIsReadFromIdentityScopedAnchorKey() {
		this.fake.strings.put(AiSessionService.keyFor(SESSION, 2L, 202L),
				"{\"sessionId\":\"1001\",\"conversationVersion\":1}");

		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.NOT_FOUND);
		try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(2L, 202L)) {
			assertThat(this.guard.evaluate(SESSION))
				.isEqualTo(AiConversationVersionGuard.VersionDecision.CURRENT);
		}
	}

	@Test
	void purgeArmMergePreservesConversationVersionAndGuardStillWins() throws Exception {
		String anchorKey = AiSessionService.keyFor(SESSION, TENANT, USER);
		putAnchor("{\"sessionId\":\"1001\",\"tenantId\":\"1\",\"userId\":\"101\",\"conversationVersion\":1}");
		SessionPurgeGuard purgeGuard = new SessionPurgeGuard(this.fake.redis);

		purgeGuard.arm(SESSION, "purge-1|tester", Duration.ofHours(1));

		JsonNode merged = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.strings.get(anchorKey));
		assertThat(merged.get("conversationVersion").isIntegralNumber())
			.as("arm 合并锚点后 conversationVersion 仍是不可变整数")
			.isTrue();
		assertThat(merged.get("conversationVersion").asLong()).isEqualTo(1L);
		assertThat(merged.get("purging").asBoolean()).isTrue();
		assertThat(this.guard.evaluate(SESSION))
			.isEqualTo(AiConversationVersionGuard.VersionDecision.PURGING);
	}

	private void putAnchor(String raw) {
		this.fake.strings.put(AiSessionService.keyFor(SESSION, TENANT, USER), raw);
	}

}
