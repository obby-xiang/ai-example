package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.RedisAvailability;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.lang.reflect.Field;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * {@link RedisTaskEventBus} 的自有执行器必须在构造器创建并 final 持有；{@code stop} 只关闭自有池。
 */
class RedisTaskEventBusOwnedExecutorsTest {

	private static final StringRedisTemplate REDIS = mock(StringRedisTemplate.class);

	@Test
	void ownedExecutorsAreCreatedInConstructorWithBoundedShapeAndNoPrestartedThreads() throws Exception {
		RedisTaskEventBus bus = new RedisTaskEventBus(REDIS, "redis", (RedisAvailability) null);
		try {
			ThreadPoolExecutor dispatch = owned(bus, "ownedDispatchExecutor");
			ThreadPoolExecutor subscription = owned(bus, "ownedSubscriptionExecutor");

			assertThat(dispatch).isNotNull();
			assertThat(dispatch.getCorePoolSize()).isEqualTo(2);
			assertThat(dispatch.getMaximumPoolSize()).isEqualTo(2);
			assertThat(dispatch.getQueue().remainingCapacity()).isEqualTo(256);
			assertThat(dispatch.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60L);
			assertThat(dispatch.getThreadFactory()).isInstanceOf(CustomizableThreadFactory.class);
			assertThat(dispatch.getPoolSize()).as("构造执行器不预启动线程").isZero();

			assertThat(subscription).isNotNull();
			assertThat(subscription.getCorePoolSize()).isEqualTo(1);
			assertThat(subscription.getMaximumPoolSize()).isEqualTo(2);
			assertThat(subscription.getQueue().remainingCapacity()).isEqualTo(64);
			assertThat(subscription.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60L);
			assertThat(subscription.getThreadFactory()).isInstanceOf(CustomizableThreadFactory.class);
			assertThat(subscription.getPoolSize()).isZero();

			Executor selectedDispatch = ReflectionTestUtils.invokeMethod(bus, "dispatchExecutor");
			Executor selectedSubscription = ReflectionTestUtils.invokeMethod(bus, "subscriptionExecutor");
			assertThat(delegate(selectedDispatch)).as("null 注入池回落到自有分发池").isSameAs(dispatch);
			assertThat(delegate(selectedSubscription)).as("null 注入池回落到自有订阅池").isSameAs(subscription);
		}
		finally {
			bus.stop();
		}
	}

	@Test
	void injectedExecutorsAreSelectedAndNeverClosedByStop() throws Exception {
		ThreadPoolExecutor injectedDispatch = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
				new LinkedBlockingQueue<>(8), new CustomizableThreadFactory("test-dispatch-"));
		ThreadPoolExecutor injectedSubscription = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
				new LinkedBlockingQueue<>(8), new CustomizableThreadFactory("test-subscribe-"));
		RedisTaskEventBus bus = new RedisTaskEventBus(REDIS, "memory", null, injectedDispatch,
				injectedSubscription);
		try {
			assertThat(owned(bus, "ownedDispatchExecutor")).isNull();
			assertThat(owned(bus, "ownedSubscriptionExecutor")).isNull();

			Executor selectedDispatch = ReflectionTestUtils.invokeMethod(bus, "dispatchExecutor");
			Executor selectedSubscription = ReflectionTestUtils.invokeMethod(bus, "subscriptionExecutor");
			assertThat(delegate(selectedDispatch)).as("注入分发池优先").isSameAs(injectedDispatch);
			assertThat(delegate(selectedSubscription)).as("注入订阅池优先").isSameAs(injectedSubscription);

			bus.stop();

			assertThat(injectedDispatch.isShutdown()).as("Spring 注入池由容器负责关闭").isFalse();
			assertThat(injectedSubscription.isShutdown()).isFalse();
		}
		finally {
			injectedDispatch.shutdownNow();
			injectedSubscription.shutdownNow();
		}
	}

	@Test
	void stopReleasesOwnedPoolsEvenWhenContainerDestroyFails() throws Exception {
		RedisTaskEventBus bus = new RedisTaskEventBus(REDIS, "redis", (RedisAvailability) null);
		ThreadPoolExecutor dispatch = owned(bus, "ownedDispatchExecutor");
		ThreadPoolExecutor subscription = owned(bus, "ownedSubscriptionExecutor");
		assertThat(dispatch).isNotNull();
		assertThat(subscription).isNotNull();

		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		doThrow(new IllegalStateException("destroy failed")).when(container).destroy();
		Field field = RedisTaskEventBus.class.getDeclaredField("container");
		field.setAccessible(true);
		field.set(bus, container);

		bus.stop();

		assertThat(dispatch.isShutdown()).isTrue();
		assertThat(subscription.isShutdown()).isTrue();
	}

	@Test
	void stopReleasesSubscriptionEvenWhenDispatchPoolShutdownFails() throws Exception {
		RedisTaskEventBus bus = new RedisTaskEventBus(REDIS, "redis", (RedisAvailability) null);
		ThreadPoolExecutor subscription = owned(bus, "ownedSubscriptionExecutor");
		assertThat(subscription).isNotNull();

		ThreadPoolExecutor failingDispatch = mock(ThreadPoolExecutor.class);
		doThrow(new IllegalStateException("dispatch shutdown failed")).when(failingDispatch).shutdown();
		setOwned(bus, "ownedDispatchExecutor", failingDispatch);

		bus.stop();

		assertThat(subscription.isShutdown()).as("dispatch 释放失败不得阻断 subscription 释放").isTrue();
	}

	private static ThreadPoolExecutor owned(RedisTaskEventBus bus, String name) throws Exception {
		Field field = RedisTaskEventBus.class.getDeclaredField(name);
		field.setAccessible(true);
		return (ThreadPoolExecutor) field.get(bus);
	}

	private static Executor delegate(Executor executor) throws Exception {
		Field field = executor.getClass().getDeclaredField("delegate");
		field.setAccessible(true);
		return (Executor) field.get(executor);
	}

	private static void setOwned(RedisTaskEventBus bus, String name, ThreadPoolExecutor executor) throws Exception {
		Field field = RedisTaskEventBus.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(bus, executor);
	}
}
