package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 待提交压缩的原始 HASH 值读取：无 pending ⇒ null（reconcile 返回 false），
 * 有 pending ⇒ 原字符串（可反序列化并完成补写）。
 */
class RedisContextStateStorePendingCompactionTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

	private final RedisContextStateStore store = new RedisContextStateStore(this.redis, new AiProperties());

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
		when(this.redis.opsForHash()).thenReturn(this.hashOps);
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
	}

	@Test
	void reconcileCompactionReturnsFalseWithoutPendingAndReadsPendingRawAsString() {
		when(this.hashOps.get(anyString(), eq("pendingCompaction"))).thenReturn(null);

		assertThat(this.store.isCompactionReconciled("s-no-pending")).isFalse();

		when(this.hashOps.get(anyString(), eq("pendingCompaction"))).thenReturn(
				"{\"compactionId\":\"c-1\",\"ledgerEvents\":[],\"event\":{\"eventId\":\"e-1\"}}");

		assertThat(this.store.isCompactionReconciled("s-pending")).isTrue();
	}

	@Test
	@SuppressWarnings("unchecked")
	void recordFuseFailureKeepsJdkParseFailureTypeAndMessageForMalformedScriptResults() {
		when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
				.thenReturn(Arrays.asList("closed", "abc", 2L, 3L));
		assertThatThrownBy(() -> this.store.recordFuseFailure("s-1", ContextState.EMPTY, 3, 10_000L, 1_000L))
				.isInstanceOf(NumberFormatException.class)
				.hasMessage("For input string: \"abc\"")
				.hasNoCause();

		when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
				.thenReturn(Arrays.asList("closed", null, 2L, 3L));
		assertThatThrownBy(() -> this.store.recordFuseFailure("s-1", ContextState.EMPTY, 3, 10_000L, 1_000L))
				.isInstanceOf(NumberFormatException.class)
				.hasMessage("For input string: \"null\"")
				.hasNoCause();

		when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
				.thenReturn(Arrays.asList("closed", 0, "bad-long", 3L));
		assertThatThrownBy(() -> this.store.recordFuseFailure("s-1", ContextState.EMPTY, 3, 10_000L, 1_000L))
				.isInstanceOf(NumberFormatException.class)
				.hasMessage("For input string: \"bad-long\"")
				.hasNoCause();

		when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
				.thenReturn(Arrays.asList("closed", 0, 2L, "bad-version"));
		assertThatThrownBy(() -> this.store.recordFuseFailure("s-1", ContextState.EMPTY, 3, 10_000L, 1_000L))
				.isInstanceOf(NumberFormatException.class)
				.hasMessage("For input string: \"bad-version\"")
				.hasNoCause();
	}

}
