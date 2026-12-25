package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.util.AbstractSubscription;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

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
 * 主竞态确定性验证：真实 {@link RedisMessageListenerContainer} 的 add/remove 映射与底层
 * {@link AbstractSubscription} 生命周期不原子。旧实现下 remove 先退掉最后一个低层 channel 关闭订阅，
 * 随后的 add 在已关闭订阅上 subscribe 触发 checkPulse；新实现用同一生命周期互斥锁把 add/remove 串行化。
 */
class RedisSubscriptionContainerRaceTest {

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	@Test
	void concurrentAddAndRemoveCannotCloseTheSubscriptionBetweenWasListeningAndSubscribe() throws Exception {
		FakeSubscriptionState state = new FakeSubscriptionState();
		RedisConnection connection = mock(RedisConnection.class);
		when(connection.isSubscribed()).thenAnswer(invocation -> state.subscription() != null
				&& state.subscription().isAlive());
		when(connection.getSubscription()).thenAnswer(invocation -> state.subscription());
		doAnswer(invocation -> {
			Object[] args = invocation.getArguments();
			MessageListener listener = (MessageListener) args[0];
			byte[][] channels = new byte[args.length - 1][];
			for (int index = 1; index < args.length; index++) {
				channels[index - 1] = (byte[]) args[index];
			}
			if (state.subscription() == null) {
				state.install(new FakeSubscription(state, listener));
			}
			state.subscription().subscribe(channels);
			return null;
		}).when(connection).subscribe(any(MessageListener.class), any(byte[][].class));

		FakeLettuceConnectionFactory factory = new FakeLettuceConnectionFactory(connection);
		HookContainer container = new HookContainer();
		container.setConnectionFactory(factory);
		container.setTaskExecutor(Runnable::run);
		container.afterPropertiesSet();
		container.start();

		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.getConnectionFactory()).thenReturn(factory);
		RedisFrameWakeBus bus = new RedisFrameWakeBus(redis);
		ReflectionTestUtils.setField(bus, "container", container);
		try {
			FrameWakeBus.Subscription first = subscribe(bus, "run-race-first");
			assertThat(first).isNotNull();
			assertThat(container.isListening()).isTrue();

			AtomicReference<FrameWakeBus.Subscription> secondResult = new AtomicReference<>();
			container.armListeningHook();
			Thread adding = new Thread(() -> secondResult.set(subscribe(bus, "run-race-second")), "race-add");
			adding.start();
			assertThat(container.listeningEntered.await(5, TimeUnit.SECONDS)).as("add 已读取 wasListening 并暂停").isTrue();

			first.close();
			container.releaseListeningHook();
			adding.join(TimeUnit.SECONDS.toMillis(5));

			assertThat(adding.isAlive()).isFalse();
			assertThat(secondResult.get()).as("新实现不得在已关闭的订阅上 subscribe").isNotNull();
			assertThat(state.closedSubscribeAttempts.get()).as("不得出现关闭后 subscribe/checkPulse").isZero();
			assertThat(state.subscription()).isNotNull();
			assertThat(state.subscription().isAlive()).isTrue();

			secondResult.get().close();
			first.close();
			assertThat(state.subscription()).as("两目标退订后底层订阅正常关闭").isNotNull();
			assertThat(state.subscription().isAlive()).isFalse();
		} finally {
			bus.stop();
			container.destroy();
		}
	}

	private static FrameWakeBus.Subscription subscribe(RedisFrameWakeBus bus, String runId) {
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId())) {
			return bus.subscribeHandle(runId, 1L, seq -> {
			});
		}
	}

	private static final class FakeLettuceConnectionFactory extends LettuceConnectionFactory {

		private final RedisConnection connection;

		FakeLettuceConnectionFactory(RedisConnection connection) {
			super("127.0.0.1", 6379);
			this.connection = connection;
		}

		@Override
		public RedisConnection getConnection() {
			return this.connection;
		}

		@Override
		public void destroy() {
		}
	}

	private static final class FakeSubscriptionState {

		private final AtomicReference<FakeSubscription> ref = new AtomicReference<>();

		private final AtomicInteger closedSubscribeAttempts = new AtomicInteger();

		void install(FakeSubscription subscription) {
			this.ref.set(subscription);
		}

		FakeSubscription subscription() {
			return this.ref.get();
		}
	}

	private static final class FakeSubscription extends AbstractSubscription {

		private final FakeSubscriptionState state;

		FakeSubscription(FakeSubscriptionState state, MessageListener listener) {
			super(listener);
			this.state = state;
		}

		@Override
		public void subscribe(byte[]... channels) {
			if (!isAlive()) {
				this.state.closedSubscribeAttempts.incrementAndGet();
			}
			super.subscribe(channels);
		}

		@Override
		protected void doSubscribe(byte[]... channels) {
			if (getListener() instanceof SubscriptionListener listener) {
				for (byte[] channel : channels) {
					listener.onChannelSubscribed(channel, 1L);
				}
			}
		}

		@Override
		protected void doUnsubscribe(boolean all, byte[]... channels) {
		}

		@Override
		protected void doPsubscribe(byte[]... patterns) {
		}

		@Override
		protected void doPUnsubscribe(boolean all, byte[]... patterns) {
		}

		@Override
		protected void doClose() {
		}

	}

	private static final class HookContainer extends RedisMessageListenerContainer {

		private final AtomicBoolean armed = new AtomicBoolean();

		final CountDownLatch listeningEntered = new CountDownLatch(1);

		private final CountDownLatch release = new CountDownLatch(1);

		void armListeningHook() {
			this.armed.set(true);
		}

		void releaseListeningHook() {
			this.release.countDown();
		}

		@Override
		public boolean isListening() {
			boolean listening = super.isListening();
			if (this.armed.compareAndSet(true, false)) {
				this.listeningEntered.countDown();
				try {
					this.release.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			}
			return listening;
		}

	}

}
