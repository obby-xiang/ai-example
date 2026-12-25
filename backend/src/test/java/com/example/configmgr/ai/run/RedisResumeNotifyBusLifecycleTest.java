package com.example.configmgr.ai.run;

import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * ResumeNotify 生命周期互斥：attach 锁等待计入 2s 总窗口、任务排队后 stop 失败关闭、
 * stop 预算内未获锁不锁外 destroy、abandoned+safeRemove 在同一可重入锁内无自死锁、中断恢复。
 */
class RedisResumeNotifyBusLifecycleTest {

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private RedisResumeNotifyBus bus(Executor executor, RecoveryShutdownClock clock) {
		return new RedisResumeNotifyBus(this.redis, executor, clock);
	}

	@Test
	void attachLockWaitIsBoundedByTwoSecondWindowAndDoesNotCountAsExecutorRejection() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		RedisResumeNotifyBus bus = bus(executor, new RecoveryShutdownClock(Duration.ofSeconds(5)));
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(bus, "container", container);
		ReentrantLock lock = (ReentrantLock) ReflectionTestUtils.getField(bus, "lifecycleLock");
		CountDownLatch held = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Thread holder = new Thread(() -> {
			lock.lock();
			held.countDown();
			await(release);
			lock.unlock();
		}, "resume-lifecycle-holder");
		holder.start();
		try {
			assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
			long begin = System.nanoTime();
			ResumeNotifyBus.Subscription subscription = bus.subscribe(IDENTITY, "run-lock", payload -> {
			});
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
			assertThat(subscription).as("锁等待超过 2s 窗口 ⇒ 未确认").isNull();
			assertThat(elapsedMs).as("attach 锁等待计入既有 2s 窗口").isBetween(1_800L, 3_500L);
			assertThat(bus.rejectedSubscribeTasks()).as("锁超时不得增加执行器拒绝计数").isZero();
			verify(container, never()).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
		} finally {
			release.countDown();
			holder.join(TimeUnit.SECONDS.toMillis(5));
			executor.shutdownNow();
			bus.stop();
		}
	}

	@Test
	void queuedAttachTaskFailsClosedWhenStopCompletesBeforeItRuns() throws Exception {
		QueueingExecutor queue = new QueueingExecutor();
		RedisResumeNotifyBus bus = bus(queue, new RecoveryShutdownClock(Duration.ofSeconds(5)));
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(bus, "container", container);

		AtomicReference<ResumeNotifyBus.Subscription> result = new AtomicReference<>();
		Thread subscriber = new Thread(() -> result.set(bus.subscribe(IDENTITY, "run-queued", payload -> {
		})), "queued-subscribe");
		subscriber.start();
		assertThat(queue.taskSubmitted.await(5, TimeUnit.SECONDS)).isTrue();

		bus.stop();
		verify(container, times(1)).destroy();
		queue.runQueued();
		subscriber.join(TimeUnit.SECONDS.toMillis(5));

		assertThat(subscriber.isAlive()).isFalse();
		assertThat(result.get()).as("旧 target 已 stop ⇒ 不得返回 established").isNull();
		verify(container, never()).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
	}

	@Test
	void stopDoesNotDestroyOutsideAHolderAndHolderDestroysBeforeUnlock() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		RedisResumeNotifyBus bus = bus(executor, new RecoveryShutdownClock(Duration.ofMillis(300)));
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(bus, "container", container);
		ReentrantLock lock = (ReentrantLock) ReflectionTestUtils.getField(bus, "lifecycleLock");
		CountDownLatch addEntered = new CountDownLatch(1);
		CountDownLatch releaseAdd = new CountDownLatch(1);
		AtomicBoolean destroyed = new AtomicBoolean();
		AtomicBoolean destroyedUnderLock = new AtomicBoolean();
		doAnswer(invocation -> {
			addEntered.countDown();
			await(releaseAdd);
			return null;
		}).when(container).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
		doAnswer(invocation -> {
			destroyed.set(true);
			destroyedUnderLock.set(lock.isHeldByCurrentThread());
			return null;
		}).when(container).destroy();

		AtomicReference<ResumeNotifyBus.Subscription> result = new AtomicReference<>();
		Thread subscriber = new Thread(() -> result.set(bus.subscribe(IDENTITY, "run-stop-held", payload -> {
		})), "resume-slow-attach");
		subscriber.start();
		assertThat(addEntered.await(5, TimeUnit.SECONDS)).isTrue();
		Thread.sleep(100L);

		long begin = System.nanoTime();
		bus.stop();
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
		assertThat(elapsedMs).as("stop 使用注入的 RecoveryShutdownClock 预算").isBetween(150L, 1_500L);
		assertThat(destroyed).as("stop 预算耗尽时禁止锁外 destroy").isFalse();
		verify(container, never()).destroy();

		releaseAdd.countDown();
		executor.submit(() -> { }).get(5, TimeUnit.SECONDS);
		subscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(result.get()).as("stop 后的旧 attach 不得返回 established").isNull();
		assertThat(destroyed).as("持有者在 finally 解锁前完成 destroy").isTrue();
		assertThat(destroyedUnderLock).as("destroy 必须发生在同一生命周期锁内").isTrue();
		verify(container, times(1)).destroy();
		executor.shutdownNow();
	}

	@Test
	void abandonedAttachRemovesItsOwnListenerInsideTheReentrantLockWithoutDeadlock() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		RedisResumeNotifyBus bus = bus(executor, new RecoveryShutdownClock(Duration.ofSeconds(5)));
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(bus, "container", container);
		CountDownLatch addEntered = new CountDownLatch(1);
		CountDownLatch releaseAdd = new CountDownLatch(1);
		doAnswer(invocation -> {
			addEntered.countDown();
			await(releaseAdd);
			return null;
		}).when(container).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));

		AtomicReference<ResumeNotifyBus.Subscription> result = new AtomicReference<>();
		Thread subscriber = new Thread(() -> result.set(bus.subscribe(IDENTITY, "run-abandoned", payload -> {
		})), "resume-abandoned");
		subscriber.start();
		assertThat(addEntered.await(5, TimeUnit.SECONDS)).isTrue();
		subscriber.join(3_500L);
		assertThat(subscriber.isAlive()).as("2s 窗口后订阅等待必须结束").isFalse();
		assertThat(result.get()).isNull();

		releaseAdd.countDown();
		verify(container, org.mockito.Mockito.timeout(5_000)).removeMessageListener(any(MessageListener.class));
		executor.shutdownNow();
		bus.stop();
	}

	@Test
	void destroyFailureKeepsPendingAndContainerUntilALaterStopRetriesSuccessfully() throws Exception {
		RedisResumeNotifyBus bus = bus(Runnable::run, new RecoveryShutdownClock(Duration.ofSeconds(5)));
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(bus, "container", container);
		doThrow(new IllegalStateException("destroy failed"))
			.doNothing()
			.when(container).destroy();

		try (com.example.configmgr.common.TestLogCapture logs =
				com.example.configmgr.common.TestLogCapture.attachTo(RedisResumeNotifyBus.class)) {
			bus.stop();

			verify(container, times(1)).destroy();
			assertThat(ReflectionTestUtils.getField(bus, "destroyPending"))
				.as("destroy 失败后必须保留 pending，不得伪报释放").isEqualTo(true);
			assertThat(ReflectionTestUtils.getField(bus, "container"))
				.as("destroy 失败后必须保留 container 供后续重试").isSameAs(container);
			assertThat(logs.messages(ch.qos.logback.classic.Level.WARN)).anySatisfy(message -> assertThat(message)
				.contains("resume notify listener container close failed"));

			bus.stop();
			verify(container, times(2)).destroy();
			assertThat(ReflectionTestUtils.getField(bus, "destroyPending"))
				.as("后续 stop 重试成功后清 pending").isEqualTo(false);
			assertThat(ReflectionTestUtils.getField(bus, "container")).isNull();
		}
	}

	@Test
	void interruptedAttachWaitRestoresInterruptFlagAndFailsClosed() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		RedisResumeNotifyBus bus = bus(executor, new RecoveryShutdownClock(Duration.ofSeconds(5)));
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(bus, "container", container);
		ReentrantLock lock = (ReentrantLock) ReflectionTestUtils.getField(bus, "lifecycleLock");
		CountDownLatch held = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Thread holder = new Thread(() -> {
			lock.lock();
			held.countDown();
			await(release);
			lock.unlock();
		}, "resume-interrupt-holder");
		holder.start();
		try {
			assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
			AtomicReference<ResumeNotifyBus.Subscription> result = new AtomicReference<>();
			AtomicBoolean interrupted = new AtomicBoolean();
			CountDownLatch finished = new CountDownLatch(1);
			Thread subscriber = new Thread(() -> {
				try {
					result.set(bus.subscribe(IDENTITY, "run-interrupted", payload -> {
					}));
				} finally {
					interrupted.set(Thread.currentThread().isInterrupted());
					finished.countDown();
				}
			}, "resume-interrupted");
			subscriber.start();
			Thread.sleep(200L);
			subscriber.interrupt();
			assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(result.get()).isNull();
			assertThat(interrupted).as("中断标记必须恢复").isTrue();
			verify(container, never()).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
		} finally {
			release.countDown();
			holder.join(TimeUnit.SECONDS.toMillis(5));
			executor.shutdownNow();
			bus.stop();
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private static final class QueueingExecutor implements Executor {

		private final CountDownLatch taskSubmitted = new CountDownLatch(1);

		private volatile Runnable queued;

		@Override
		public void execute(Runnable command) {
			this.queued = command;
			this.taskSubmitted.countDown();
		}

		void runQueued() {
			Runnable task = this.queued;
			assertThat(task).isNotNull();
			task.run();
		}

	}

}
