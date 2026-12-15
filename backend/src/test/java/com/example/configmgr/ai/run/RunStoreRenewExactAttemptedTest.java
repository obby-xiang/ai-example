package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续期计数口径：同槽脚本不可用回退逐键 {@code EXPIRE} 时，每次单键尝试（包括非连接异常失败）
 * 都必须推进 attempted，后续连接类失败只能把真正未尝试的剩余键计入
 * {@link RedisDegradation#L139_RENEW_NOT_ATTEMPTED}。
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
class RunStoreRenewExactAttemptedTest {

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

	private final AiProperties properties = new AiProperties();

	private final RunStore store = new RunStore(this.redis, this.properties);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.redis.opsForValue()).thenReturn(this.valueOps);
		when(this.valueOps.get(anyString())).thenReturn(null);
		// 同槽脚本未执行（替身返回 null）⇒ isRenewSameSlot=false ⇒ 回退逐键 EXPIRE
		doAnswer(invocation -> null).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void nonConnectionFailureCountsAsAttemptedAndLaterConnectionFailureCountsOnlyTheRemainingKey() throws Exception {
		String runId = TestRunIds.of("conv-renew-exact", "mixed-failures");
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId("conv-renew-exact");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setCreatedAtMs(System.currentTimeMillis());
		when(this.valueOps.get(this.store.runKey(runId)))
				.thenReturn(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		when(this.redis.expire(eq(this.store.runKey(runId)), any(Duration.class)))
				.thenThrow(new IllegalStateException("模拟首个键非连接异常"));
		when(this.redis.expire(eq(this.store.runStateKey(runId)), any(Duration.class)))
				.thenThrow(new RedisConnectionFailureException("模拟第二个键连接失败"));
		long failuresBefore = RedisDegradation.count(RedisDegradation.L139_RENEW_KEY);
		long notAttemptedBefore = RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED);

		this.store.renewSuspensionTtl(runId);

		verify(this.redis).expire(eq(this.store.runKey(runId)),
				org.mockito.ArgumentMatchers.argThat(duration -> duration != null
						&& duration.compareTo(Duration.ofMinutes(64)) >= 0
						&& duration.compareTo(Duration.ofMinutes(65)) <= 0));
		verify(this.redis).expire(eq(this.store.runStateKey(runId)),
				org.mockito.ArgumentMatchers.argThat(duration -> duration != null
						&& duration.compareTo(Duration.ofMinutes(64)) >= 0
						&& duration.compareTo(Duration.ofMinutes(65)) <= 0));
		verify(this.redis, never()).expire(this.store.pendingKey(runId), Duration.ofHours(26));
		assertThat(RedisDegradation.count(RedisDegradation.L139_RENEW_KEY) - failuresBefore)
				.as("非连接异常与连接异常各计一次键失败")
				.isEqualTo(2L);
		assertThat(RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED) - notAttemptedBefore)
				.as("首键非连接失败已算一次尝试，连接失败时仅剩最后一个键未尝试")
				.isEqualTo(1L);
	}
}
