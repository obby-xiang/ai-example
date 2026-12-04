package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.lang.reflect.Field;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 会话锁看门狗必须是受 Spring 管理的单线程调度器：{@link CustomizableThreadFactory} 命名 + daemon。
 */
class SessionGateWatchdogThreadTest {

	@Test
	void watchdogUsesSpringCustomizableThreadFactoryAndKeepsDaemonName() throws Exception {
		SessionGate gate = new SessionGate(mock(StringRedisTemplate.class), new AiProperties());
		try {
			Field field = SessionGate.class.getDeclaredField("watchdog");
			field.setAccessible(true);
			ScheduledThreadPoolExecutor watchdog = (ScheduledThreadPoolExecutor) field.get(gate);

			assertThat(watchdog.getThreadFactory()).isInstanceOf(CustomizableThreadFactory.class);
			assertThat(watchdog.getCorePoolSize()).as("单线程看门狗").isEqualTo(1);

			Future<String> name = watchdog.submit(() -> Thread.currentThread().getName());
			Future<Boolean> daemon = watchdog.submit(() -> Thread.currentThread().isDaemon());
			assertThat(name.get(1, TimeUnit.SECONDS)).startsWith("ai-session-lock-watchdog");
			assertThat(daemon.get(1, TimeUnit.SECONDS)).isTrue();
		}
		finally {
			gate.shutdown();
		}
	}
}
