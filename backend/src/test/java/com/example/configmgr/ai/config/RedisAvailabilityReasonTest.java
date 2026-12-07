package com.example.configmgr.ai.config;

import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * A10 R-11 残留收口：Redis 探活失败的 503 用户文案不得拼异常类名与连接地址，
 * <b>503 响应体里的诊断子对象也不得带 {@code lastError}</b>。
 *
 * <p>诊断不丢：原始异常与地址只进服务端日志；{@code describe()}（仅 {@code /health} 运维面）
 * 与 503 体一样只暴露稳定失败分类，不含异常类名或地址。
 */
class RedisAvailabilityReasonTest {

	@Test
	void codeUsesTheSharedErrorCodeConstant() {
		assertThat(RedisAvailability.code()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);
	}

	@SuppressWarnings("unchecked")
	@Test
	void reasonIsUserFacingWhileLastErrorStaysASafeCategory() {
		StringRedisTemplate template = mock(StringRedisTemplate.class);
		doThrow(new RedisConnectionFailureException("Unable to connect to Redis server: 127.0.0.1:6379"))
				.when(template).execute(any(RedisCallback.class));
		RedisAvailability availability = new RedisAvailability(template);

		assertThat(availability.isAvailable()).isFalse();

		assertThat(availability.reason())
				.as("用户文案：短句、可操作、不含类名/地址/SSE 等内部实现词")
				.isEqualTo("AI 服务暂不可用，请稍后重试。")
				.doesNotContain("Redis")
				.doesNotContain("127.0.0.1")
				.doesNotContain("RedisConnectionFailureException");
		assertThat((String) availability.describe().get("lastError"))
				.as("健康面只暴露稳定失败分类，不含异常类名与地址")
				.isEqualTo("PROBE_ERROR")
				.doesNotContain("RedisConnectionFailureException")
				.doesNotContain("127.0.0.1:6379");
	}

	@SuppressWarnings("unchecked")
	@Test
	void nullPongIsClassifiedWithoutInternalDetails() {
		StringRedisTemplate template = mock(StringRedisTemplate.class);
		doReturn(null).when(template).execute(any(RedisCallback.class));
		RedisAvailability availability = new RedisAvailability(template);

		assertThat(availability.isAvailable()).isFalse();
		assertThat((String) availability.describe().get("lastError"))
				.as("空 PING 也使用稳定分类，不拼接响应细节")
				.isEqualTo("PING_WITHOUT_PONG");
		assertThat(availability.describeForResponse()).doesNotContainKey("lastError");
	}

	@SuppressWarnings("unchecked")
	@Test
	void responseBodyDiagnosticsDropLastErrorButKeepSafeFacts() {
		StringRedisTemplate template = mock(StringRedisTemplate.class);
		doThrow(new RedisConnectionFailureException("Unable to connect to Redis server: 127.0.0.1:6379"))
				.when(template).execute(any(RedisCallback.class));
		RedisAvailability availability = new RedisAvailability(template);
		assertThat(availability.isAvailable()).isFalse();

		Map<String, Object> body = availability.describeForResponse();

		assertThat(body)
				.as("503 body 只留安全事实（判据、探活次数、失败次数、时间），异常类名/地址只进服务端日志")
				.containsKey("available")
				.containsKey("probes")
				.containsKey("failures")
				.containsKey("checkedAgoMs")
				.doesNotContainKey("lastError");
		assertThat(String.valueOf(body))
				.doesNotContain("RedisConnectionFailureException")
				.doesNotContain("127.0.0.1:6379");
	}
}
