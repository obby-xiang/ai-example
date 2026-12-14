package com.example.configmgr.ai.tenant;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.RunStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>同一 sessionId 下安全事件台账读写必须按身份分开</b>（{@code ai:safety:<tenantId>:<userId>:<sessionId>}）。
 */
class SafetyKeyIdentityTest {

	private static final TenantUser IDENTITY_A = new TenantUser(1L, 101L);

	private static final TenantUser IDENTITY_B = new TenantUser(2L, 202L);

	private static final String SESSION_ID = "sess-shared-safety";

	private final AiProperties properties = new AiProperties();

	private final IdentityKeyedRedis redis = new IdentityKeyedRedis();

	private final RunStore runStore = new RunStore(this.redis.template(), this.properties);

	@Test
	void sameSessionIdAcrossIdentitiesKeepsSafetyLedgerInvisibleToEachOther() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY_A.tenantId(),
				IDENTITY_A.userId())) {
			this.runStore.appendSafetyEvent(SESSION_ID, Map.of("ruleId", "rule-a"));
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY_B.tenantId(),
				IDENTITY_B.userId())) {
			this.runStore.appendSafetyEvent(SESSION_ID, Map.of("ruleId", "rule-b"));
		}

		String safetyKeyA = "ai:safety:1:101:" + SESSION_ID;
		String safetyKeyB = "ai:safety:2:202:" + SESSION_ID;
		assertThat(this.redis.listKeys()).as("安全台账键必须带身份段").containsExactlyInAnyOrder(safetyKeyA, safetyKeyB);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY_A.tenantId(),
				IDENTITY_A.userId())) {
			assertThat(this.runStore.safetyLedger(SESSION_ID)).as("A 只看到自己的安全台账")
				.containsExactly(Map.of("ruleId", "rule-a"));
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY_B.tenantId(),
				IDENTITY_B.userId())) {
			assertThat(this.runStore.safetyLedger(SESSION_ID)).as("B 只看到自己的安全台账")
				.containsExactly(Map.of("ruleId", "rule-b"));
		}
		assertThat(this.redis.list(safetyKeyA)).containsExactly("{\"ruleId\":\"rule-a\"}");
		assertThat(this.redis.list(safetyKeyB)).containsExactly("{\"ruleId\":\"rule-b\"}");
	}

	/** 无身份上下文 = fail-closed：不得生成/读取无身份键。 */
	@Test
	void withoutIdentityTheSafetyKeysFailClosed() {
		assertThat(RequestContextUtils.currentOrNull()).isNull();

		assertThatThrownBy(() -> this.runStore.appendSafetyEvent(SESSION_ID, Map.of("ruleId", "rule-x")))
			.isInstanceOf(IllegalStateException.class);
		assertThat(this.runStore.safetyLedger(SESSION_ID)).isEmpty();
		assertThat(this.redis.listKeys()).as("没有任何键被写出").isEmpty();
	}

	private static final class IdentityKeyedRedis {

		private final Map<String, List<String>> lists = new ConcurrentHashMap<>();

		private final StringRedisTemplate template = mock(StringRedisTemplate.class);

		private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

		private final ListOperations<String, String> listOps = mock(ListOperations.class);

		@SuppressWarnings({ "unchecked", "rawtypes" })
		private IdentityKeyedRedis() {
			when(this.template.opsForValue()).thenReturn(this.valueOps);
			when(this.template.opsForList()).thenReturn(this.listOps);
			when(this.template.expire(anyString(), any(Duration.class))).thenReturn(true);
			when(this.listOps.range(anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
				List<String> list = this.lists.getOrDefault((String) invocation.getArgument(0), List.of());
				return new ArrayList<>(list);
			});
			when(this.template.execute(any(RedisScript.class), anyList(), any(Object[].class)))
				.thenAnswer(invocation -> appendSafety((Object[]) invocation.getArguments()));
		}

		private Object appendSafety(Object[] raw) {
			List<?> keys = (List<?>) raw[1];
			Object[] args = new Object[Math.max(0, raw.length - 2)];
			System.arraycopy(raw, 2, args, 0, args.length);
			String key = String.valueOf(keys.get(0));
			List<String> list = this.lists.computeIfAbsent(key, ignored -> new ArrayList<>());
			list.add(0, String.valueOf(args[0]));
			return 1L;
		}

		private StringRedisTemplate template() {
			return this.template;
		}

		private List<String> list(String key) {
			return this.lists.getOrDefault(key, List.of());
		}

		private Set<String> listKeys() {
			return Set.copyOf(this.lists.keySet());
		}

	}

}
