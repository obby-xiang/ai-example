package com.example.configmgr;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.SpringApplication;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 应用入口的 Reactor {@code boundedElastic} 全局上限：在任何 Spring/调度器初始化之前通过官方系统属性
 * 固定 50 线程、每线程 100 队列；不启动完整服务。
 */
class ConfigMgrApplicationThreadCapTest {

	private static final String SIZE_KEY = "reactor.schedulers.defaultBoundedElasticSize";

	private static final String QUEUE_KEY = "reactor.schedulers.defaultBoundedElasticQueueSize";

	private final String originalSize = System.getProperty(SIZE_KEY);

	private final String originalQueue = System.getProperty(QUEUE_KEY);

	@AfterEach
	void restoreReactorProperties() {
		restore(SIZE_KEY, this.originalSize);
		restore(QUEUE_KEY, this.originalQueue);
	}

	@Test
	void configureThreadCapsSetsOfficialReactorProperties() {
		System.clearProperty(SIZE_KEY);
		System.clearProperty(QUEUE_KEY);

		ConfigMgrApplication.configureThreadCaps();

		assertThat(System.getProperty(SIZE_KEY)).isEqualTo("50");
		assertThat(System.getProperty(QUEUE_KEY)).isEqualTo("100");
	}

	@Test
	void mainAppliesReactorThreadCapsBeforeSpringApplicationStarts() {
		System.setProperty(SIZE_KEY, "200");
		System.setProperty(QUEUE_KEY, "100000");
		AtomicReference<String> sizeAtStart = new AtomicReference<>();
		AtomicReference<String> queueAtStart = new AtomicReference<>();
		String[] args = new String[0];

		try (MockedStatic<SpringApplication> spring = Mockito.mockStatic(SpringApplication.class)) {
			spring.when(() -> SpringApplication.run(ConfigMgrApplication.class, args))
					.thenAnswer(invocation -> {
						sizeAtStart.set(System.getProperty(SIZE_KEY));
						queueAtStart.set(System.getProperty(QUEUE_KEY));
						return null;
					});

			ConfigMgrApplication.main(args);
		}

		assertThat(sizeAtStart.get()).as("SpringApplication.run 启动前必须已设置 boundedElastic 线程上限 50")
				.isEqualTo("50");
		assertThat(queueAtStart.get()).as("SpringApplication.run 启动前必须已设置每线程队列上限 100")
				.isEqualTo("100");
	}

	private static void restore(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		}
		else {
			System.setProperty(key, value);
		}
	}

}
