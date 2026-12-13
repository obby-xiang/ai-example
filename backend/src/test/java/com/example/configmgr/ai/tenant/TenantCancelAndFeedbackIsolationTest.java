package com.example.configmgr.ai.tenant;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.feedback.RedisFeedbackStore;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.TestRunIds;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 跨租户同 id 的三条"不共享"底线（租户任务 2 收尾组的最小单点）。
 *
 * <ol>
 * <li>{@code ai:cancel:{c:<cid>}:<runId>}：不同 run 的取消旗标必须<b>各自一份</b>；</li>
 * <li>{@code ai:observed:<tenant>:<user>:<runId>}：结算观测位按身份单键，跨身份不得共享；</li>
 * <li>{@code ai:fb}：两个身份用同一个 sessionId，销毁 A 的会话<b>不得</b>删掉 B 的反馈 HASH。</li>
 * </ol>
 *
 * <p>三条断言用软断言汇总：一次红跑就能看全<b>三个</b>面的串身份事实，而不是只看到第一条。
 */
class TenantCancelAndFeedbackIsolationTest {

	private static final TenantUser TENANT_A = new TenantUser(1L, 101L);

	private static final TenantUser TENANT_B = new TenantUser(2L, 201L);

	private static final String SESSION_ID = "sess-shared";

	private static final String RUN_A = TestRunIds.of(SESSION_ID, "tenant-a");

	private static final String RUN_B = TestRunIds.of(SESSION_ID, "tenant-b");

	@Test
	void crossTenantSameRunIdCancelAndSameSessionIdFeedbackStayIsolated() {
		SoftAssertions softly = new SoftAssertions();
		assertCancelFlagIsNotShared(softly);
		assertObservationSlotIsNotShared(softly);
		assertFeedbackPurgeDoesNotCrossTenants(softly);
		softly.assertAll();
	}

	private void assertCancelFlagIsNotShared(SoftAssertions softly) {
		StringRedisTemplate redis = stringRedis();
		CancellationRegistry registry = new CancellationRegistry(redis, new AiProperties());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A.tenantId(),
				TENANT_A.userId())) {
			registry.cancel(RUN_A, "inst-a");
			softly.assertThat(registry.cancelState(RUN_A)).as("A 自己发起的取消必须可见")
				.isEqualTo(CancellationRegistry.CancelState.CANCELLED);
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B.tenantId(),
				TENANT_B.userId())) {
			softly.assertThat(registry.cancelState(RUN_B)).as("B 不得看到 A 的取消旗标")
				.isEqualTo(CancellationRegistry.CancelState.NOT_CANCELLED);
		}
	}

	private void assertObservationSlotIsNotShared(SoftAssertions softly) {
		SettlementObservationStore store = new SettlementObservationStore();
		boolean claimedByA;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A.tenantId(),
				TENANT_A.userId())) {
			claimedByA = store.claim(RUN_A, "call-1").claimed();
		}
		boolean claimedByB;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B.tenantId(),
				TENANT_B.userId())) {
			claimedByB = store.claim(RUN_B, "call-1").claimed();
		}

		softly.assertThat(claimedByA).isTrue();
		softly.assertThat(claimedByB).as("B 的结算观测位不得被 A 占掉（同 runId + 同 toolCallId）").isTrue();
	}

	private void assertFeedbackPurgeDoesNotCrossTenants(SoftAssertions softly) {
		String keyA = RedisFeedbackStore.keyFor(SESSION_ID, TENANT_A.tenantId(), TENANT_A.userId());
		String keyB = RedisFeedbackStore.keyFor(SESSION_ID, TENANT_B.tenantId(), TENANT_B.userId());
		softly.assertThat(keyA).as("跨租户同 sessionId 必须落在不同反馈键").isNotEqualTo(keyB);

		Map<String, Boolean> present = new ConcurrentHashMap<>(Map.of(keyA, true, keyB, true));
		StringRedisTemplate template = mock(StringRedisTemplate.class);
		when(template.delete(anyString())).thenAnswer(invocation -> present.remove(invocation.getArgument(0)) != null);
		RedisFeedbackStore store = new RedisFeedbackStore(template, new AiProperties());

		boolean deleted = store.deleteSession(SESSION_ID, TENANT_A.tenantId(), TENANT_A.userId());

		softly.assertThat(deleted).as("只删本身份的反馈 HASH").isTrue();
		softly.assertThat(present).as("A 的键已删").doesNotContainKey(keyA);
		softly.assertThat(present).as("B 的反馈键不得被跨租户同 sessionId 的销毁误删").containsKey(keyB);
	}

	@SuppressWarnings("unchecked")
	private static StringRedisTemplate stringRedis() {
		Map<String, String> values = new ConcurrentHashMap<>();
		StringRedisTemplate template = mock(StringRedisTemplate.class);
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(template.opsForValue()).thenReturn(ops);
		when(ops.get(any())).thenAnswer(invocation -> values.get(invocation.getArgument(0)));
		doAnswer(invocation -> {
			// 显式转型：{@code String.valueOf(<T>)}} 会按 char[] 重载解析，String 实参会 CCE
			values.put((String) invocation.getArgument(0), (String) invocation.getArgument(1));
			return null;
		}).when(ops).set(anyString(), anyString(), any(Duration.class));
		return template;
	}

}
