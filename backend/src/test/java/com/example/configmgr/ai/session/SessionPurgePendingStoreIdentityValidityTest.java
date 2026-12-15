package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 台账身份有效性：任意 long（含 0、负数）均为有效身份；任一 id 为 {@code null} 时拒绝并隔离。
 */
class SessionPurgePendingStoreIdentityValidityTest {

	private static final long NOW_MS = 1_000L;

	private static final String NEGATIVE_SESSION = "s-negative-id";

	private static final String ZERO_SESSION = "s-zero-id";

	private static final String NULL_SESSION = "s-null-id";

	private static final String GOOD_SESSION = "s-good-identity";

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final SessionPurgePendingStore store = new SessionPurgePendingStore(this.fake.redis,
			new AiProperties());

	@Test
	void zeroAndNegativeIdsAreValidAndNullIdentityIsRejectedAndQuarantined() throws Exception {
		String negativeKey = SessionPurgePendingStore.pendingKey(NEGATIVE_SESSION, 1L, -5L);
		String zeroKey = SessionPurgePendingStore.pendingKey(ZERO_SESSION, 0L, 0L);
		String nullKey = SessionPurgePendingStore.PENDING_PREFIX + "1:101:" + NULL_SESSION;
		Map<String, String> initial = new ConcurrentHashMap<>();
		initial.put(negativeKey, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
				new SessionPurgePendingStore.Pending(NEGATIVE_SESSION, "purge-neg", "tester", 0, NOW_MS, NOW_MS, null,
						null, 1L, -5L, null, null, null, null)));
		initial.put(zeroKey, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
				new SessionPurgePendingStore.Pending(ZERO_SESSION, "purge-zero", "tester", 0, NOW_MS, NOW_MS, null,
						null, 0L, 0L, null, null, null, null)));
		initial.put(nullKey, "{\"sessionId\":\"" + NULL_SESSION + "\",\"purgeId\":\"purge-null\","
				+ "\"requestedBy\":\"tester\",\"attempts\":0,\"nextAtMs\":" + NOW_MS + ",\"createdAtMs\":" + NOW_MS + "}");
		this.fake.strings.putAll(initial);
		Map<String, Double> dueMembers = this.fake.zsets.computeIfAbsent(SessionPurgePendingStore.DUE_KEY,
				ignored -> new ConcurrentHashMap<>());
		initial.keySet().forEach(key -> dueMembers.put(key, (double) NOW_MS));
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 201L)) {
			this.store.register(new TenantUser(2L, 201L), GOOD_SESSION, "purge-good", "tester", NOW_MS);
		}

		List<SessionPurgePendingStore.Pending> due = this.store.listDue(NOW_MS, 10);

		assertThat(due).extracting(SessionPurgePendingStore.Pending::sessionId)
			.as("0/负数身份台账照常进入待重试集合；缺 id 台账被隔离且不打断同批")
			.containsExactlyInAnyOrder(NEGATIVE_SESSION, ZERO_SESSION, GOOD_SESSION);
		Double nullScore = this.fake.zsets.getOrDefault(SessionPurgePendingStore.DUE_KEY, Map.of()).get(nullKey);
		assertThat(nullScore).as("缺 id 成员不摘除、只隔离到未来").isNotNull().isGreaterThan((double) NOW_MS);

		assertThat(TenantKeyScope.hasIdentity(1L, -5L)).isTrue();
		assertThat(TenantKeyScope.hasIdentity(0L, 0L)).isTrue();
		assertThat(TenantKeyScope.hasIdentity(null, 1L)).isFalse();
		assertThat(TenantKeyScope.hasIdentity(1L, null)).isFalse();
		assertThatThrownBy(() -> SessionPurgePendingStore.pendingKey("s", null, 1L))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> SessionPurgePendingStore.pendingKey("s", 1L, null))
			.isInstanceOf(IllegalArgumentException.class);
		SessionPurgePendingStore.Pending missing = new SessionPurgePendingStore.Pending(NULL_SESSION, "p", "tester", 0,
				NOW_MS, NOW_MS, null, null, null, 1L, null, null, null, null);
		assertThatThrownBy(missing::identity).isInstanceOf(IllegalStateException.class);
	}

}
