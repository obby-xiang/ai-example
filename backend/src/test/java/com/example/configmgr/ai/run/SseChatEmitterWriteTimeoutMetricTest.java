package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/ai/health} 的写预算指标必须读<b>配置面的实际值</b>（超时面治理批① 第 3 项）。
 *
 * <p>修复前 {@code deliveryPoolMetrics().writeTimeoutMs} 恒为编译期缺省 15000 ——
 * 运维把 {@code app.ai.sse.write-timeout} 改成 8s 之后，可观测面仍说 15000（配置面与运行面两套话）。
 *
 * <p>指标池状态来自 Spring 管理的 {@link AiSseDeliveryResource}；本类用显式资源实例验证
 * "配置值 → 资源 → RunRegistry 指标"这条接线，不再依赖任何进程静态池。
 */
class SseChatEmitterWriteTimeoutMetricTest {

	@Test
	void metricReportsTheConfiguredWriteTimeout() {
		AiProperties properties = new AiProperties();
		properties.getSse().setWriteTimeout(Duration.ofMillis(24_000L));
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(properties)) {
			assertThat(resource.getWriteTimeoutMillis()).as("资源持有配置面的实际值").isEqualTo(24_000L);
		}
	}

	@Test
	void registryWiringFeedsTheBoundWriteTimeoutIntoTheMetric() {
		AiProperties properties = new AiProperties();
		properties.getSse().setWriteTimeout(Duration.ofSeconds(8));
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(properties)) {
			RunRegistry registry = TestRunRegistryFactory.create(new InMemoryRunStore(), properties, resource);

			Map<String, Object> metrics = registry.deliveryPoolMetrics();
			assertThat(metrics.get("writeTimeoutMs"))
				.as("RunRegistry 指标读入共享投递资源的实际写超时预算")
				.isEqualTo(8_000L);
		}
	}

	@Test
	void nonPositiveValueFallsBackToTheCompiledDefault() {
		AiProperties properties = new AiProperties();
		properties.getSse().setWriteTimeout(Duration.ZERO);
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(properties)) {
			assertThat(resource.getWriteTimeoutMillis())
				.as("非正值与启动期 fail-fast 守卫同口径：回落缺省")
				.isEqualTo(SseWriteBudget.DEFAULT_TIMEOUT_MILLIS);
		}
	}
}
