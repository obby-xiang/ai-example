package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 同一真实总线锁下的跨 run 非阻塞与目标保留：锁竞争立即未确认但保留 bucket/target/registration，
 * 释放后既有 reattach 重试成功；旧补偿在飞时继任者立即 false 且旧句柄只摘自己的 listener。
 */
class FrameWakeListenerBusLockRetentionTest {

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	@Test
	void anotherRunRegisteringWhileLockIsHeldFailsImmediatelyAndRetainsItsTarget() throws Exception {
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		CountDownLatch firstAddEntered = new CountDownLatch(1);
		CountDownLatch releaseFirstAdd = new CountDownLatch(1);
		AtomicInteger addCalls = new AtomicInteger();
		doAnswer(invocation -> {
			if (addCalls.incrementAndGet() == 1) {
				firstAddEntered.countDown();
				await(releaseFirstAdd);
			}
			return null;
		}).when(container).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
		RedisFrameWakeBus bus = new RedisFrameWakeBus(mock(StringRedisTemplate.class));
		ReflectionTestUtils.setField(bus, "container", container);
		FrameWakeListener listener = new FrameWakeListener(bus);
		try {
			RecordingTarget runA = new RecordingTarget();
			AtomicBoolean runAResult = new AtomicBoolean();
			Thread addingA = new Thread(() -> runAResult.set(register(listener, "run-lock-a", runA)), "run-a-add");
			addingA.start();
			assertThat(firstAddEntered.await(5, TimeUnit.SECONDS)).isTrue();

			RecordingTarget runB = new RecordingTarget();
			long begin = System.nanoTime();
			boolean runBResult = register(listener, "run-lock-b", runB);
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
			assertThat(runBResult).as("run A 持锁时 run B 立即未确认").isFalse();
			assertThat(elapsedMs).as("run B 不得等待 run A 的 Redis 操作").isLessThan(500L);
			assertThat(listener.targetCount(IDENTITY, "run-lock-b")).as("run B 目标保留").isEqualTo(1);
			assertThat(listener.registrationCount()).as("两个 run 的 registration 都在").isEqualTo(2);
			assertThat(listener.subscribedRuns()).isZero();

			releaseFirstAdd.countDown();
			addingA.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(runAResult.get()).isTrue();
			assertThat(register(listener, "run-lock-b", runB)).as("释放后既有 reattach 重试成功").isTrue();
			assertThat(listener.subscribedRuns()).isEqualTo(2);
			assertThat(addCalls.get()).isEqualTo(2);
		} finally {
			releaseFirstAdd.countDown();
			bus.stop();
		}
	}

	@Test
	void successorRegisteringWhileOldCompensationCloseHoldsTheLockIsRetainedAndOnlyOldListenerIsRemoved()
			throws Exception {
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		Set<MessageListener> active = ConcurrentHashMap.newKeySet();
		List<MessageListener> removed = new CopyOnWriteArrayList<>();
		AtomicReference<MessageListener> firstInstalled = new AtomicReference<>();
		CountDownLatch removeEntered = new CountDownLatch(1);
		CountDownLatch releaseRemove = new CountDownLatch(1);
		AtomicInteger addCalls = new AtomicInteger();
		doAnswer(invocation -> {
			MessageListener listener = invocation.getArgument(0);
			if (addCalls.incrementAndGet() == 1) {
				firstInstalled.set(listener);
			}
			active.add(listener);
			return null;
		}).when(container).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
		doAnswer(invocation -> {
			MessageListener listener = invocation.getArgument(0);
			removeEntered.countDown();
			await(releaseRemove);
			removed.add(listener);
			active.remove(listener);
			return null;
		}).when(container).removeMessageListener(any(MessageListener.class));
		RedisFrameWakeBus bus = new RedisFrameWakeBus(mock(StringRedisTemplate.class));
		ReflectionTestUtils.setField(bus, "container", container);
		FrameWakeListener listener = new FrameWakeListener(bus);
		try {
			RecordingTarget leaving = new RecordingTarget();
			assertThat(register(listener, "run-compensation", leaving)).isTrue();
			AtomicReference<MessageListener> oldHandleListener = new AtomicReference<>(firstInstalled.get());

			Thread closing = new Thread(() -> listener.unregister("run-compensation", leaving), "old-compensation");
			closing.start();
			assertThat(removeEntered.await(5, TimeUnit.SECONDS)).as("旧补偿 close 已持锁阻塞在 remove").isTrue();

			RecordingTarget successor = new RecordingTarget();
			long begin = System.nanoTime();
			boolean successorResult = register(listener, "run-compensation", successor);
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
			assertThat(successorResult).as("旧补偿在飞时继任者立即未确认").isFalse();
			assertThat(elapsedMs).as("继任登记不得等待旧补偿").isLessThan(500L);
			assertThat(listener.targetCount(IDENTITY, "run-compensation")).as("继任目标保留").isEqualTo(1);
			assertThat(listener.registrationCount()).isEqualTo(1);
			assertThat(listener.subscribedRuns()).isZero();

			releaseRemove.countDown();
			closing.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(closing.isAlive()).isFalse();
			assertThat(register(listener, "run-compensation", successor)).as("释放后重试安装成功").isTrue();
			assertThat(addCalls.get()).isEqualTo(2);
			assertThat(active).as("最终只有一个有效订阅").hasSize(1);
			assertThat(active).doesNotContain(oldHandleListener.get());
			assertThat(removed).as("旧句柄只摘自己的 listener").containsExactly(oldHandleListener.get());
			Message message = mock(Message.class);
			when(message.getBody()).thenReturn("17".getBytes(StandardCharsets.UTF_8));
			active.iterator().next().onMessage(message, null);
			assertThat(successor.wakes).containsExactly(17L);
		} finally {
			releaseRemove.countDown();
			bus.stop();
		}
	}

	private static boolean register(FrameWakeListener listener, String runId, FrameWakeListener.WakeTarget target) {
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId())) {
			return listener.isRegistered(runId, target);
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private static final class RecordingTarget implements FrameWakeListener.WakeTarget {

		final List<Long> wakes = new CopyOnWriteArrayList<>();

		@Override
		public void onWake(String runId, long upperBoundSeq) {
			this.wakes.add(upperBoundSeq);
		}

	}

}
