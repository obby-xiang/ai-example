package com.example.configmgr.ai.config;

import jakarta.annotation.PostConstruct;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 生产线程池 50 上限的可配置边界：{@code app.ai.suspend.pool-size}、{@code app.ai.resume.trigger-pool-size}
 * 允许 1..50，{@code app.ai.sse.delivery-pool-size} 保留 0=direct 并允许 0..50；51 必须启动失败且点名键与值，
 * 不得静默 clamp 成 50。
 */
class AiPropertiesThreadCapTest {

	@Test
	void defaultsStayWithinTheFiftyThreadCap() throws Exception {
		AiProperties properties = new AiProperties();

		assertThatCode(() -> invokeStartupGuards(properties)).doesNotThrowAnyException();
		assertThat(properties.getSuspend().getPoolSize()).isEqualTo(20);
		assertThat(properties.getResume().getTriggerPoolSize()).isEqualTo(2);
		assertThat(properties.getSse().getDeliveryPoolSize()).isEqualTo(8);
	}

	@Test
	void suspendPoolSizeAllowsOneToFiftyAndRejectsFiftyOne() throws Exception {
		AiProperties one = propertiesWithSuspendPoolSize(1);
		assertThatCode(() -> invokeStartupGuards(one)).doesNotThrowAnyException();
		AiProperties fifty = propertiesWithSuspendPoolSize(50);
		assertThatCode(() -> invokeStartupGuards(fifty)).doesNotThrowAnyException();

		AiProperties fiftyOne = propertiesWithSuspendPoolSize(51);
		assertThatThrownBy(() -> invokeStartupGuards(fiftyOne))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("app.ai.suspend.pool-size")
				.hasMessageContaining("51")
				.hasMessageContaining("50");
		assertThat(fiftyOne.getSuspend().getPoolSize()).as("失败时不得静默 clamp").isEqualTo(51);
	}

	@Test
	void suspendPoolSizeRejectsZero() {
		AiProperties zero = propertiesWithSuspendPoolSize(0);

		assertThatThrownBy(() -> invokeStartupGuards(zero))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("app.ai.suspend.pool-size")
				.hasMessageContaining("0");
	}

	@Test
	void resumeTriggerPoolSizeAllowsOneToFiftyAndRejectsFiftyOne() throws Exception {
		AiProperties one = propertiesWithTriggerPoolSize(1);
		assertThatCode(() -> invokeStartupGuards(one)).doesNotThrowAnyException();
		AiProperties fifty = propertiesWithTriggerPoolSize(50);
		assertThatCode(() -> invokeStartupGuards(fifty)).doesNotThrowAnyException();

		AiProperties fiftyOne = propertiesWithTriggerPoolSize(51);
		assertThatThrownBy(() -> invokeStartupGuards(fiftyOne))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("app.ai.resume.trigger-pool-size")
				.hasMessageContaining("51")
				.hasMessageContaining("50");
		assertThat(fiftyOne.getResume().getTriggerPoolSize()).as("失败时不得静默 clamp").isEqualTo(51);
	}

	@Test
	void resumeTriggerPoolSizeRejectsZero() {
		AiProperties zero = propertiesWithTriggerPoolSize(0);

		assertThatThrownBy(() -> invokeStartupGuards(zero))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("app.ai.resume.trigger-pool-size")
				.hasMessageContaining("0");
	}

	@Test
	void deliveryPoolSizeKeepsZeroAsDirectAndAllowsUpToFifty() throws Exception {
		AiProperties direct = propertiesWithDeliveryPoolSize(0);
		assertThatCode(() -> invokeStartupGuards(direct)).doesNotThrowAnyException();
		assertThat(direct.getSse().getDeliveryPoolSize()).as("0 = direct 既有装配契约保留").isZero();

		AiProperties fifty = propertiesWithDeliveryPoolSize(50);
		assertThatCode(() -> invokeStartupGuards(fifty)).doesNotThrowAnyException();

		AiProperties fiftyOne = propertiesWithDeliveryPoolSize(51);
		assertThatThrownBy(() -> invokeStartupGuards(fiftyOne))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("app.ai.sse.delivery-pool-size")
				.hasMessageContaining("51")
				.hasMessageContaining("50");
		assertThat(fiftyOne.getSse().getDeliveryPoolSize()).as("失败时不得静默 clamp").isEqualTo(51);
	}

	private static AiProperties propertiesWithSuspendPoolSize(int poolSize) {
		AiProperties properties = new AiProperties();
		properties.getSuspend().setPoolSize(poolSize);
		return properties;
	}

	private static AiProperties propertiesWithTriggerPoolSize(int poolSize) {
		AiProperties properties = new AiProperties();
		properties.getResume().setTriggerPoolSize(poolSize);
		return properties;
	}

	private static AiProperties propertiesWithDeliveryPoolSize(int poolSize) {
		AiProperties properties = new AiProperties();
		properties.getSse().setDeliveryPoolSize(poolSize);
		return properties;
	}

	/**
	 * 按真实启动路径执行全部 {@code @PostConstruct} 校验，避免测试直接绑定新增校验方法名。
	 */
	private static void invokeStartupGuards(AiProperties properties) throws Exception {
		for (Method method : AiProperties.class.getDeclaredMethods()) {
			if (!method.isAnnotationPresent(PostConstruct.class)) {
				continue;
			}
			method.setAccessible(true);
			try {
				method.invoke(properties);
			}
			catch (InvocationTargetException ex) {
				if (ex.getCause() instanceof RuntimeException runtime) {
					throw runtime;
				}
				throw ex;
			}
		}
	}

}
