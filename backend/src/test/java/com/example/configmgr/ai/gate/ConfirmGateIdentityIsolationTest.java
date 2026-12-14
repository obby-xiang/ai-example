package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * <b>确认门的进程内表按「身份 + runId」分条</b>。
 *
 * <p>挂起起点与重派发预算必须只在本身份内生效：A 的失败次数不能吃光 B 的预算，
 * B 的轮终态清理也不能清掉 A 的重派发计数。
 */
class ConfirmGateIdentityIsolationTest {

	private static final String RUN_ID = "run-shared-gate";

	private static final String TOOL_CALL_ID = "call-shared-gate";

	private static final TenantUser A = new TenantUser(1L, 101L);

	private static final TenantUser B = new TenantUser(2L, 202L);

	private final RunStore store = mock(RunStore.class);

	private final RunRegistry registry = mock(RunRegistry.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, new AiProperties(), this.cancellations,
			this.beacon, List.of());

	@Test
	void runScopedMapsAreClearedOnlyForTheCallingIdentityAndIdempotent() {
		@SuppressWarnings("unchecked")
		Map<String, AtomicInteger> retries = (Map<String, AtomicInteger>) internal("dispatchRetries");
		@SuppressWarnings("unchecked")
		Map<String, Object> pending = (Map<String, Object>) internal("pendingContinuations");
		@SuppressWarnings("unchecked")
		Map<String, Object> inflight = (Map<String, Object>) internal("inflightContinuations");
		String keyA = LocalRunKey.of(A, RUN_ID);
		String keyB = LocalRunKey.of(B, RUN_ID);
		seed(retries, pending, inflight, keyA);
		seed(retries, pending, inflight, keyB);

		as(A, () -> {
			this.gate.clearRunState(RUN_ID);
			return null;
		});
		assertThat(retries).as("A 的清理只摘 A 的重派发计数").doesNotContainKey(keyA);
		assertThat(pending).as("A 的清理只摘 A 的待触发").doesNotContainKey(keyA);
		assertThat(inflight).as("A 的清理只摘 A 的已受理驱动").doesNotContainKey(keyA);
		assertThat(retries).as("A 的清理不得清掉 B 的重派发计数").containsKey(keyB);
		assertThat(pending).as("A 的清理不得清掉 B 的待触发").containsKey(keyB);
		assertThat(inflight).as("A 的清理不得清掉 B 的已受理驱动").containsKey(keyB);

		as(A, () -> {
			this.gate.clearRunState(RUN_ID);
			return null;
		});
		assertThat(retries).as("重复清理必须幂等").containsKey(keyB);

		as(B, () -> {
			this.gate.clearRunState(RUN_ID);
			return null;
		});
		assertThat(retries).as("B 的清理只摘 B 的三张表条目").doesNotContainKey(keyB);
		assertThat(pending).doesNotContainKey(keyB);
		assertThat(inflight).doesNotContainKey(keyB);

		as(B, () -> {
			this.gate.clearRunState(RUN_ID);
			return null;
		});
		assertThat(retries).as("B 重复清理幂等").isEmpty();
		assertThat(pending).isEmpty();
		assertThat(inflight).isEmpty();
	}

	private static void seed(Map<String, AtomicInteger> retries, Map<String, Object> pending,
			Map<String, Object> inflight, String key) {
		retries.put(key, new AtomicInteger(3));
		pending.put(key, new Object());
		inflight.put(key, new Object());
	}

	private Object internal(String field) {
		try {
			Field declared = ConfirmGate.class.getDeclaredField(field);
			declared.setAccessible(true);
			return declared.get(this.gate);
		}
		catch (ReflectiveOperationException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static <T> T as(TenantUser identity, Supplier<T> body) {
		try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
			return body.get();
		}
	}

}
