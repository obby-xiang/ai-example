package com.example.configmgr.ai.conformance;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.AiSseDeliveryResource;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 装配路径的一致性锚定（源自 GLM S3-2 复核意见：{@code TestRunRegistryFactory.create(store, properties)}
 * 这条<b>生产</b>装配路径此前只有间接覆盖，无直接自动化用例）。
 *
 * <p>
 * 本类锁的是测试装配工厂的便捷入口，它同时决定两件事：
 * <ol>
 * <li><b>投递执行器</b>：显式注入 {@link AiSseDeliveryResource} ⇒ 使用该资源的共享有界投递池
 * （异步，快慢订阅者隔离）；不注入 ⇒ 固定 {@code Runnable::run}（同步直执，不读任何进程静态池）；</li>
 * <li><b>队列容量</b>：取 {@code AiProperties.Sse#getDeliveryQueueCapacity()}，缺省落在
 * {@link AiProperties.Sse#DEFAULT_DELIVERY_QUEUE_CAPACITY} 这一处单一事实源上。</li>
 * </ol>
 *
 * <p>资源由用例显式创建并关闭（try-with-resources），不存在跨用例静态池；因此本类无需静态复位。
 */
class ThreeArgAssemblyConformanceTest {

	private static final String RUN_ID = "run-three-arg";

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void openIdentity() {
		// RunRegistry.of 的键由当前身份拼出。作用域只覆盖本用例，用例结束立即关闭 ——
		// 类初始化期开一个永不关闭的作用域会把 1/101 泄漏给同一 JVM 内后续测试。
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		this.identity.close();
	}

	// ── 1. 注入资源的装配路径 = 异步共享投递池，队列容量取配置 ─────────────────

	@Test
	void threeArgAssemblyUsesTheSharedAsyncPoolAndTheConfiguredQueueCapacity() throws Exception {
		AiProperties defaults = new AiProperties();
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(defaults)) {
			RunRegistry registry = TestRunRegistryFactory.create(new InMemoryRunStore(), defaults, resource);

			SseChatEmitter out = registry.of(RUN_ID);
			assertThat((Executor) fieldOf(out, "deliveryExecutor"))
					.as("注入资源 ⇒ 使用共享有界投递池，而非 Runnable::run")
					.isSameAs(resource.deliveryExecutor());
			assertThat(((ThreadPoolExecutor) resource.deliveryExecutor()).getCorePoolSize())
					.as("池容量 = app.ai.sse.delivery-pool-size（R3 语义：容量即工作线程数）")
					.isEqualTo(defaults.getSse().getDeliveryPoolSize());
			assertThat(queueCapacityOf(out)).as("队列容量取配置缺省（单一事实源）")
					.isEqualTo(AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY)
					.isLessThan(com.example.configmgr.ai.run.RedisFrameStore.STREAM_WINDOW);
		}
	}

	@Test
	void threeArgAssemblyHonoursCustomDeliveryPoolAndQueueCapacity() throws Exception {
		AiProperties custom = new AiProperties();
		custom.getSse().setDeliveryPoolSize(3);
		custom.getSse().setDeliveryQueueCapacity(128);
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(custom)) {
			RunRegistry registry = TestRunRegistryFactory.create(new InMemoryRunStore(), custom, resource);

			SseChatEmitter out = registry.of(RUN_ID);
			assertThat(((ThreadPoolExecutor) fieldOf(out, "deliveryExecutor")).getCorePoolSize())
					.as("自定义 delivery-pool-size 生效").isEqualTo(3);
			assertThat(queueCapacityOf(out)).as("自定义 delivery-queue-capacity 生效").isEqualTo(128);
		}
	}

	// ── 2. 无资源的装配隔离性（不得被进程内其他资源悄悄变异步） ─────────────────

	@Test
	void twoArgAssemblyStaysInlineEvenWhenASharedDeliveryResourceExists() throws Exception {
		AiProperties defaults = new AiProperties();
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(defaults)) {
			assertThat(resource.deliveryExecutor())
					.as("前置：显式共享投递池存在").isInstanceOf(ThreadPoolExecutor.class);

			SseChatEmitter out = TestRunRegistryFactory.create(new InMemoryRunStore(), null).of(RUN_ID);
			assertThat((Executor) fieldOf(out, "deliveryExecutor"))
					.as("无资源装配固定同步直执，不受进程内共享资源影响").isNotInstanceOf(ThreadPoolExecutor.class);
			assertThat(queueCapacityOf(out)).as("无资源装配回落配置缺省容量")
					.isEqualTo(AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY);
		}
	}

	// ── 3. 无资源装配不会改动资源指标；EVICTED_TOTAL 只单调 ─────────────────────

	@Test
	void noResourceAssemblyDoesNotReportPoolMetricsAndEvictedTotalIsOnlyMonotonic() throws Exception {
		RunRegistry bare = TestRunRegistryFactory.create(new InMemoryRunStore(), null);
		Map<String, Object> bareMetrics = bare.deliveryPoolMetrics();
		assertThat(bareMetrics.get("poolSize")).as("无资源装配不谎报池容量").isEqualTo(0);
		assertThat(bareMetrics.get("active")).isEqualTo(0);
		assertThat(bareMetrics.get("queueDepth")).isEqualTo(0);

		// EVICTED_TOTAL 是进程级累计值（溢出/写出失败/池拒绝共用）：用例只断言单调不减，
		// 不断言绝对值 —— 绝对值随执行顺序漂移是它的既定语义，不是本用例的判据。
		long before = ((Number) bareMetrics.get("evicted")).longValue();
		AiProperties defaults = new AiProperties();
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(defaults)) {
			RunRegistry registry = TestRunRegistryFactory.create(new InMemoryRunStore(), defaults, resource);
			SseChatEmitter out = registry.of("run-evicted-monotonic");
			FrameWire wire = FrameWire.attachTo(out);
			out.messageBoundary("start", "text", null);
			awaitSize(wire, 1, 5_000L);

			long after = ((Number) registry.deliveryPoolMetrics().get("evicted")).longValue();
			assertThat(after).as("正常出帧不产生摘除；计数器单调不减（进程累计语义，非窗口值）")
					.isGreaterThanOrEqualTo(before);
			assertThat(before).as("正常路径无摘除 ⇒ 计数器不动").isEqualTo(after);
		}
	}

	// ── 4. 帧序语义不变：注入资源（异步池）路径下仍单订阅者 FIFO + seq 连续 ────────

	@Test
	void threeArgAssemblyKeepsSingleSubscriberFifoAndContiguousSeq() throws Exception {
		AiProperties props = new AiProperties();
		props.getSse().setDeliveryPoolSize(4);
		try (AiSseDeliveryResource resource = new AiSseDeliveryResource(props)) {
			SseChatEmitter out = TestRunRegistryFactory.create(new InMemoryRunStore(), props, resource).of(RUN_ID);
			FrameWire wire = FrameWire.attachTo(out);

			int frames = 200;
			for (int index = 1; index <= frames; index++) {
				out.messageBoundary("start", "text", Map.of("index", index));
			}
			awaitSize(wire, frames, 15_000L);

			List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
			assertThat(received).hasSize(frames);
			List<Long> seqs = new ArrayList<>();
			List<Long> indexes = new ArrayList<>();
			for (Map<String, Object> frame : received) {
				seqs.add(((Number) frame.get("seq")).longValue());
				indexes.add(((Number) frame.get("index")).longValue());
			}
			assertThat(seqs).as("注入资源（异步池）路径下 seq 连续无洞无重").containsExactlyElementsOf(
					java.util.stream.LongStream.rangeClosed(1, frames).boxed().toList());
			assertThat(indexes).as("单订阅者 FIFO：到达顺序 = 入队顺序（异步池不改变临界区内的入队序）")
					.containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1, frames).boxed().toList());
		}
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private static void awaitSize(FrameWire wire, int size, long timeoutMillis) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMillis;
		while (wire.size() < size && System.currentTimeMillis() < deadline) {
			TimeUnit.MILLISECONDS.sleep(10L);
		}
		assertThat(wire.size()).as("帧线在超时前收到 %d 帧（实际 %d）", size, wire.size()).isEqualTo(size);
	}

	/**
	 * 该写出器的队列容量。{@code SseChatEmitter#queueCapacity()} 是包内可见（只给
	 * "容量 &lt; 归档窗口"不变量断言用），本类在 conformance 包内故走反射读同一字段 ——
	 * 读的是生产装配真正落下的值，而不是在用例里重算一遍。
	 */
	private static int queueCapacityOf(SseChatEmitter out) throws Exception {
		return ((Number) fieldOf(out, "queueCapacity")).intValue();
	}

	/** 读私有字段（白盒理由见类注：装配选择没有对外可观测面）。 */
	private static Object fieldOf(Object target, String name) throws Exception {
		Class<?> type = target.getClass();
		while (type != null) {
			try {
				Field field = type.getDeclaredField(name);
				field.setAccessible(true);
				return field.get(target);
			}
			catch (NoSuchFieldException ex) {
				type = type.getSuperclass();
			}
		}
		throw new IllegalStateException("找不到字段 " + name);
	}

}
