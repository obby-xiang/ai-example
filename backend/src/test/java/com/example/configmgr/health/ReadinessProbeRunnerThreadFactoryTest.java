package com.example.configmgr.health;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 就绪探针执行器必须使用 Spring {@link CustomizableThreadFactory}（不再手写 daemon 工厂）。
 */
class ReadinessProbeRunnerThreadFactoryTest {

	@Test
	void executorUsesSpringCustomizableThreadFactory() throws Exception {
		try (ReadinessProbeRunner runner = new ReadinessProbeRunner(1, 1, Duration.ofSeconds(1))) {
			Field field = ReadinessProbeRunner.class.getDeclaredField("executor");
			field.setAccessible(true);
			ThreadPoolExecutor executor = (ThreadPoolExecutor) field.get(runner);

			assertThat(executor.getThreadFactory()).isInstanceOf(CustomizableThreadFactory.class);
			assertThat(executor.getCorePoolSize()).isEqualTo(1);
			assertThat(executor.getMaximumPoolSize()).isEqualTo(1);
		}
	}
}
