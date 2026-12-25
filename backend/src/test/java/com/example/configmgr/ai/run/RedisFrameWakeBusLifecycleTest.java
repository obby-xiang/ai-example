package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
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
 * FrameWake 生命周期互斥：零等待失败、旧目标复查、close 重试、stop 锁内收尾与 4 秒单调预算。
 */
class RedisFrameWakeBusLifecycleTest {

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final RedisFrameWakeBus bus = new RedisFrameWakeBus(this.redis);

	@AfterEach
	void tearDown() {
		this.bus.stop();
	}

	@Test
	void addAndCloseFailImmediatelyWhenAnotherThreadHoldsLifecycleLock() throws Exception {
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(this.bus, "container", container);
		FrameWakeBus.Subscription existing = subscribe("run-lock-held");
		assertThat(existing).isNotNull();

		ReentrantLock lock = (ReentrantLock) ReflectionTestUtils.getField(this.bus, "lifecycleLock");
		CountDownLatch held = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Thread holder = new Thread(() -> {
			lock.lock();
			held.countDown();
			await(release);
			lock.unlock();
		}, "lifecycle-holder");
		holder.start();
		try {
			assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(subscribe("run-add-blocked")).as("add 锁失败立即未确认").isNull();
			verify(container, times(1)).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));
			existing.close();
			verify(container, never()).removeMessageListener(any(MessageListener.class));
		} finally {
			release.countDown();
			holder.join(TimeUnit.SECONDS.toMillis(5));
		}

		existing.close();
		verify(container, times(1)).removeMessageListener(any(MessageListener.class));
		assertThat(subscribe("run-after-release")).isNotNull();
	}

	@Test
	void closeSucceedsOnlyAfterRemoveAndCanBeRetriedAfterFailure() {
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(this.bus, "container", container);
		FrameWakeBus.Subscription handle = subscribe("run-close-retry");
		assertThat(handle).isNotNull();
		doThrow(new IllegalStateException("remove failed"))
			.doNothing()
			.when(container).removeMessageListener(any(MessageListener.class));

		handle.close();
		verify(container, times(1)).removeMessageListener(any(MessageListener.class));
		handle.close();
		verify(container, times(2)).removeMessageListener(any(MessageListener.class));
		handle.close();
		verify(container, times(2)).removeMessageListener(any(MessageListener.class));
	}

	@Test
	void oldHandleCloseFailsClosedWhenContainerWasReplaced() {
		RedisMessageListenerContainer oldContainer = mock(RedisMessageListenerContainer.class);
		RedisMessageListenerContainer replacement = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(this.bus, "container", oldContainer);
		FrameWakeBus.Subscription oldHandle = subscribe("run-old-target");
		assertThat(oldHandle).isNotNull();

		ReflectionTestUtils.setField(this.bus, "container", replacement);
		oldHandle.close();
		verify(oldContainer, never()).removeMessageListener(any(MessageListener.class));
		verify(replacement, never()).removeMessageListener(any(MessageListener.class));

		ReflectionTestUtils.setField(this.bus, "container", oldContainer);
		oldHandle.close();
		verify(oldContainer, times(1)).removeMessageListener(any(MessageListener.class));
	}

	@Test
	void destroyFailureKeepsPendingAndContainerUntilALaterHolderRetriesSuccessfully() throws Exception {
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(this.bus, "container", container);
		doThrow(new IllegalStateException("destroy failed"))
			.doNothing()
			.when(container).destroy();

		this.bus.stop();

		verify(container, times(1)).destroy();
		assertThat(ReflectionTestUtils.getField(this.bus, "destroyPending"))
			.as("destroy 失败后必须保留 pending，不得伪报释放").isEqualTo(true);
		assertThat(ReflectionTestUtils.getField(this.bus, "container"))
			.as("destroy 失败后必须保留 container 供后续重试").isSameAs(container);

		assertThat(subscribe("run-retry-after-destroy-failure")).isNull();
		verify(container, times(2)).destroy();
		assertThat(ReflectionTestUtils.getField(this.bus, "destroyPending"))
			.as("后续持有者重试成功后清 pending").isEqualTo(false);
		assertThat(ReflectionTestUtils.getField(this.bus, "container")).isNull();
	}

	@Test
	void stopReportsUnconfirmedWhenLockIsHeldAndDoesNotDestroyOutsideTheHolder() throws Exception {
		RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
		ReflectionTestUtils.setField(this.bus, "container", container);
		ReentrantLock lock = (ReentrantLock) ReflectionTestUtils.getField(this.bus, "lifecycleLock");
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

		AtomicReference<FrameWakeBus.Subscription> subscribed = new AtomicReference<>();
		Thread adding = new Thread(() -> subscribed.set(subscribe("run-stop-held")), "slow-add");
		adding.start();
		assertThat(addEntered.await(5, TimeUnit.SECONDS)).isTrue();

		long begin = System.nanoTime();
		this.bus.stop();
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);

		assertThat(elapsedMs).as("stop 在 4 秒单调关闭预算内返回").isBetween(3_500L, 6_000L);
		assertThat(destroyed).as("预算内未获锁时禁止锁外 destroy").isFalse();
		assertThat(subscribe("run-after-stop")).as("关闭后新订阅立即失败").isNull();
		verify(container, never()).destroy();

		releaseAdd.countDown();
		adding.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(subscribed.get()).as("旧 add 在 stop 后不得确认 established").isNull();
		assertThat(destroyed).as("持有者在 finally 解锁前完成 destroy").isTrue();
		assertThat(destroyedUnderLock).as("destroy 必须发生在同一生命周期锁内").isTrue();
		verify(container, times(1)).destroy();
	}

	private FrameWakeBus.Subscription subscribe(String runId) {
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId())) {
			return this.bus.subscribeHandle(runId, 1L, seq -> {
			});
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
