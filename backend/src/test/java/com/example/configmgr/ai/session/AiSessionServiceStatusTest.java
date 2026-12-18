package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.SessionPurgedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 只读会话状态（{@code GET /api/ai/session/{sessionId}/status} 的实现点）的逐值口径：
 * ALIVE 不写不续、EXPIRED、PURGED、Redis 异常不冒充过期、身份隔离。
 */
class AiSessionServiceStatusTest {

	private static final String SESSION_ID = "1001";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final AiSessionService service = new AiSessionService(this.redis, new AiProperties());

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
	void aliveStatusDoesNotWriteOrRenewTtl() {
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);

		assertThat(this.service.status(SESSION_ID)).isEqualTo(AiSessionService.SessionState.ALIVE);

		verify(this.redis, never()).expire(anyString(), any(Duration.class));
		verify(this.redis, never()).opsForValue();
		verify(this.redis, never()).opsForHash();
	}

	@Test
	void missingKeyIsExpired() {
		assertThat(this.service.status(SESSION_ID)).isEqualTo(AiSessionService.SessionState.EXPIRED);
	}

	@Test
	void purgeGuardIsPurgedEvenWhenSessionKeyStillExists() {
		when(this.redis.hasKey(SessionPurgeGuard.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);

		assertThat(this.service.status(SESSION_ID)).isEqualTo(AiSessionService.SessionState.PURGED);
	}

	@Test
	void redisFailureIsUnavailableNotExpired() {
		when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));

		assertThatThrownBy(() -> this.service.status(SESSION_ID))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void sameSessionIdUnderAnotherIdentityIsExpired() {
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, 2L, 202L))).thenReturn(true);

		assertThat(this.service.status(SESSION_ID)).isEqualTo(AiSessionService.SessionState.EXPIRED);

		try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(2L, 202L)) {
			assertThat(this.service.status(SESSION_ID)).isEqualTo(AiSessionService.SessionState.ALIVE);
		}
	}

	@Test
	void ensureExistingDoesNotCreateAMissingSession() {
		assertThat(this.service.isExistingSessionEnsured(SESSION_ID)).isFalse();
		verify(this.redis, never()).opsForValue();
	}

	@Test
	void keyVanishesAfterRefreshIsClosed() {
		String key = AiSessionService.keyFor(SESSION_ID, TENANT, USER);
		when(this.redis.hasKey(key)).thenReturn(true, false);

		assertThat(this.service.isExistingSessionEnsured(SESSION_ID)).as("续期期间口子消失 ⇒ 失败关闭").isFalse();
	}

	@Test
	void purgeDuringRefreshIsClosed() {
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);
		when(this.redis.hasKey(SessionPurgeGuard.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);

		assertThatThrownBy(() -> this.service.isExistingSessionEnsured(SESSION_ID))
			.as("续期期间开始 purge ⇒ 以 purge 原因失败关闭")
			.isInstanceOf(SessionPurgedException.class);
	}

	@Test
	void refreshInternalGuardReadFailureIsUnavailable() {
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);
		when(this.redis.hasKey(SessionPurgeGuard.keyFor(SESSION_ID, TENANT, USER)))
			.thenThrow(new IllegalStateException("guard down"));

		assertThatThrownBy(() -> this.service.isExistingSessionEnsured(SESSION_ID))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void secondPurgeGuardReadFailureIsUnavailable() {
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);
		when(this.redis.expire(anyString(), any(Duration.class))).thenReturn(true);
		when(this.redis.hasKey(SessionPurgeGuard.keyFor(SESSION_ID, TENANT, USER)))
			.thenReturn(false)
			.thenThrow(new IllegalStateException("second guard read down"));

		assertThatThrownBy(() -> this.service.isExistingSessionEnsured(SESSION_ID))
			.as("第一次 guard 正常、第二次 guard 读失败 ⇒ 503 失败关闭")
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void secondSessionKeyReadFailureIsUnavailable() {
		String key = AiSessionService.keyFor(SESSION_ID, TENANT, USER);
		when(this.redis.hasKey(key)).thenReturn(true)
			.thenThrow(new IllegalStateException("second session read down"));
		when(this.redis.expire(anyString(), any(Duration.class))).thenReturn(true);

		assertThatThrownBy(() -> this.service.isExistingSessionEnsured(SESSION_ID))
			.as("refresh 后第二次口子读失败 ⇒ 503 失败关闭")
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void refreshFailureIsUnavailable() {
		when(this.redis.hasKey(AiSessionService.keyFor(SESSION_ID, TENANT, USER))).thenReturn(true);
		when(this.redis.expire(anyString(), any(Duration.class)))
			.thenThrow(new IllegalStateException("expire down"));

		assertThatThrownBy(() -> this.service.isExistingSessionEnsured(SESSION_ID))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void existingSessionStillAliveAfterRefreshReturnsTrue() {
		String key = AiSessionService.keyFor(SESSION_ID, TENANT, USER);
		when(this.redis.hasKey(key)).thenReturn(true);
		when(this.redis.expire(eq(key), any(Duration.class))).thenReturn(true);

		assertThat(this.service.isExistingSessionEnsured(SESSION_ID)).as("正常存在并续期 ⇒ true").isTrue();
		verify(this.redis).expire(eq(key), any(Duration.class));
	}

	@Test
	void pendingOnlyPurgeMarkerIsPurged() {
		when(this.redis.hasKey(SessionPurgeGuard.pendingKey(SESSION_ID, TENANT, USER))).thenReturn(true);

		assertThat(this.service.status(SESSION_ID)).isEqualTo(AiSessionService.SessionState.PURGED);
	}

}
