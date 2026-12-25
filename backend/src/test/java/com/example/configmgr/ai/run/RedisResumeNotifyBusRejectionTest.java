package com.example.configmgr.ai.run;

import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RedisResumeNotifyBusRejectionTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");
    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6391"));
    private static final TenantUser IDENTITY = new TenantUser(990_003L, 301L);

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private SwitchableExecutor executor;
    private RedisResumeNotifyBus bus;

    @BeforeEach
    void setUp() {
        this.factory = new LettuceConnectionFactory(HOST, PORT);
        this.factory.setDatabase(15);
        this.factory.afterPropertiesSet();
        boolean reachable;
        try (RedisConnection connection = this.factory.getConnection()) {
            reachable = "PONG".equals(connection.ping());
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        this.executor = new SwitchableExecutor();
        this.bus = new RedisResumeNotifyBus(this.redis, this.executor,
                new RecoveryShutdownClock(Duration.ofSeconds(5)));
    }

    @AfterEach
    void tearDown() {
        if (this.bus != null) {
            this.bus.stop();
        }
        if (this.factory != null) {
            this.factory.destroy();
        }
    }

    @Test
    void subscribeUnsubscribeAndMessageRejectionsAreObservableAndRetryable() throws Exception {
        String run1 = "bus-reject-" + UUID.randomUUID();
        CountDownLatch first = new CountDownLatch(1);
        ResumeNotifyBus.Subscription handle1 = this.bus.subscribe(IDENTITY, run1, payload -> first.countDown());
        assertThat(handle1).isNotNull();
        publishUntil(run1, first);
        assertThat(first.await(2, TimeUnit.SECONDS)).isTrue();

        this.executor.reject = true;
        String run2 = "bus-reject-" + UUID.randomUUID();
        ResumeNotifyBus.Subscription rejected = this.bus.subscribe(IDENTITY, run2, payload -> {
        });
        assertThat(rejected).as("订阅任务被拒绝时不得返回假 established").isNull();
        assertThat(this.bus.rejectedSubscribeTasks()).isEqualTo(1L);

        this.executor.reject = false;
        ResumeNotifyBus.Subscription handle2 = this.bus.subscribe(IDENTITY, run2, payload -> {
        });
        assertThat(handle2).isNotNull();
        assertThat(this.bus.rejectedSubscribeTasks()).isEqualTo(1L);

        this.executor.reject = true;
        handle1.close();
        assertThat(handle1.isClosed()).as("退订任务被拒绝时句柄保持可重试").isFalse();
        assertThat(this.bus.rejectedUnsubscribeTasks()).isEqualTo(1L);

        this.executor.reject = false;
        handle1.close();
        assertThat(handle1.isClosed()).isTrue();

        String run3 = "bus-reject-" + UUID.randomUUID();
        AtomicInteger delivered = new AtomicInteger();
        CountDownLatch one = new CountDownLatch(1);
        ResumeNotifyBus.Subscription handle3 = this.bus.subscribe(IDENTITY, run3, payload -> {
            delivered.incrementAndGet();
            one.countDown();
        });
        assertThat(handle3).isNotNull();
        publishUntil(run3, one);
        assertThat(one.await(2, TimeUnit.SECONDS)).isTrue();

        this.executor.reject = true;
        this.bus.publish(IDENTITY, run3);
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline && this.bus.rejectedMessageTasks() == 0L) {
            Thread.sleep(20L);
        }
        assertThat(this.bus.rejectedMessageTasks()).as("消息任务被拒绝可观测且容器继续运行").isGreaterThan(0L);
        int before = delivered.get();
        this.executor.reject = false;
        CountDownLatch second = new CountDownLatch(1);
        ResumeNotifyBus.Subscription handle4 = this.bus.subscribe(IDENTITY, run3, payload -> second.countDown());
        assertThat(handle4).isNotNull();
        this.bus.publish(IDENTITY, run3);
        assertThat(second.await(2, TimeUnit.SECONDS)).as("拒绝恢复后后续消息仍能送达").isTrue();
        assertThat(delivered.get()).isGreaterThan(before);
        handle2.close();
        handle3.close();
        handle4.close();
    }

    @Test
    void containerExecutorPropagatesSubscriptionRejectionButMessageRejectionDoesNotThrow() {
        this.executor.reject = true;
        AtomicLong subscriptionRejections = new AtomicLong();
        Executor subscription = ReflectionTestUtils.invokeMethod(this.bus, "containerExecutor",
                subscriptionRejections, "subscription");
        assertThat(subscription).isNotNull();
        assertThatThrownBy(() -> subscription.execute(() -> {
        })).isInstanceOf(RejectedExecutionException.class);
        assertThat(subscriptionRejections.get()).isEqualTo(1L);

        AtomicLong messageRejections = new AtomicLong();
        Executor message = ReflectionTestUtils.invokeMethod(this.bus, "containerExecutor",
                messageRejections, "message");
        assertThat(message).isNotNull();
        assertThatCode(() -> message.execute(() -> {
        })).doesNotThrowAnyException();
        assertThat(messageRejections.get()).isEqualTo(1L);
    }

    private void publishUntil(String runId, CountDownLatch latch) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (latch.getCount() > 0 && System.currentTimeMillis() < deadline) {
            this.bus.publish(IDENTITY, runId);
            latch.await(100, TimeUnit.MILLISECONDS);
        }
    }

    private static final class SwitchableExecutor implements Executor {

        private volatile boolean reject;

        @Override
        public void execute(Runnable command) {
            if (this.reject) {
                throw new RejectedExecutionException("bounded executor saturated (test)");
            }
            command.run();
        }

    }

}
