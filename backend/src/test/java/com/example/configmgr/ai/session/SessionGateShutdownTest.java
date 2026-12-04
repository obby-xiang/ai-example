package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 停机释放顺序：单个 holder 的 watchdog 取消失败不得阻断其他 holder 和调度器释放。
 */
class SessionGateShutdownTest {

	@Test
	void cancelFailureForOneHolderDoesNotBlockOtherHoldersOrSchedulerShutdown() throws Exception {
		SessionGate gate = new SessionGate(mock(StringRedisTemplate.class), new AiProperties());
		Map<String, Object> holders = inProcess(gate);

		Object failing = holder("s-failing", "run-failing");
		ScheduledFuture<?> failingFuture = mock(ScheduledFuture.class);
		when(failingFuture.cancel(false)).thenThrow(new IllegalStateException("cancel failed"));
		setField(failing, "watchdog", failingFuture);

		Object healthy = holder("s-healthy", "run-healthy");
		ScheduledFuture<?> healthyFuture = mock(ScheduledFuture.class);
		setField(healthy, "watchdog", healthyFuture);

		holders.put(holderKey("s-failing"), failing);
		holders.put(holderKey("s-healthy"), healthy);

		assertThatThrownBy(gate::shutdown)
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("cancel failed");

		verify(healthyFuture).cancel(false);
		assertThat(watchdog(gate).isTerminated()).as("调度器必须在 finally 中释放").isTrue();
	}

	private static Map<String, Object> inProcess(SessionGate gate) throws Exception {
		Field field = SessionGate.class.getDeclaredField("inProcess");
		field.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<String, Object> holders = (Map<String, Object>) field.get(gate);
		return holders;
	}

	private static Object holder(String sessionId, String runId) throws Exception {
		Class<?> holderType = Class.forName("com.example.configmgr.ai.session.SessionGate$Holder");
		Constructor<?> constructor = holderType.getDeclaredConstructor(String.class, String.class,
				TenantUser.class, String.class, String.class);
		constructor.setAccessible(true);
		TenantUser identity = new TenantUser(1L, 101L);
		return constructor.newInstance(sessionId, holderKey(sessionId), identity, runId, runId);
	}

	private static String holderKey(String sessionId) {
		return TenantKeyScope.scoped(SessionGate.LOCK_PREFIX, 1L, 101L, sessionId);
	}

	private static void setField(Object target, String name, Object value) throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static ScheduledThreadPoolExecutor watchdog(SessionGate gate) throws Exception {
		Field field = SessionGate.class.getDeclaredField("watchdog");
		field.setAccessible(true);
		return (ScheduledThreadPoolExecutor) field.get(gate);
	}
}
