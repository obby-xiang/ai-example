package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import com.example.configmgr.common.LogRateLimits;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class RedisFrameWakeBusShutdownTest {

    @Test
    void containerRuntimeFailureDoesNotBlockExecutorShutdownOrCleanupAndIsLogged() throws Exception {
        assertFirstResourceFailureIsolated(new IllegalStateException("container close failed"));
    }

    @Test
    void containerErrorDoesNotBlockExecutorShutdownOrCleanupAndIsLogged() throws Exception {
        assertFirstResourceFailureIsolated(new AssertionError("container close error"));
    }

    @Test
    void unterminatedExecutorsAreBoundedInterruptedAndWarnWithPoolRoleAndBudget() throws Exception {
        RedisFrameWakeBus bus = new RedisFrameWakeBus(mock(StringRedisTemplate.class));
        ThreadPoolExecutor subscription = (ThreadPoolExecutor) ReflectionTestUtils.getField(
                bus, "subscriptionExecutor");
        ThreadPoolExecutor dispatch = (ThreadPoolExecutor) ReflectionTestUtils.getField(
                bus, "dispatchExecutor");
        CountDownLatch subscriptionStarted = new CountDownLatch(1);
        CountDownLatch dispatchStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean subscriptionInterrupted = new AtomicBoolean();
        AtomicBoolean dispatchInterrupted = new AtomicBoolean();
        subscription.execute(() -> {
            subscriptionStarted.countDown();
            awaitIgnoringInterrupts(release, subscriptionInterrupted);
        });
        dispatch.execute(() -> {
            dispatchStarted.countDown();
            awaitIgnoringInterrupts(release, dispatchInterrupted);
        });
        try {
            assertThat(subscriptionStarted.await(5L, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatchStarted.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(RedisFrameWakeBus.class)) {
                long begin = System.nanoTime();

                bus.stop();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("两个池各自 2 秒总预算（Guava 半预算强停）")
                        .isBetween(3_500L, 7_000L);
                assertThat(subscriptionInterrupted).isTrue();
                assertThat(dispatchInterrupted).isTrue();
                assertThat(subscription.isShutdown()).isTrue();
                assertThat(dispatch.isShutdown()).isTrue();
                List<String> warnings = logs.messages(Level.WARN);
                assertThat(warnings).anySatisfy(message -> assertThat(message)
                        .contains("frame-wake-subscription").contains("subscription").contains("2000"));
                assertThat(warnings).anySatisfy(message -> assertThat(message)
                        .contains("frame-wake-dispatch").contains("dispatch").contains("2000"));
            }
        } finally {
            release.countDown();
            subscription.shutdownNow();
            dispatch.shutdownNow();
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch release, AtomicBoolean interrupted) {
        boolean released = false;
        while (!released) {
            try {
                released = release.await(10L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                interrupted.set(true);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void assertFirstResourceFailureIsolated(Throwable failure) throws Exception {
        LogRateLimits.clear();
        RedisFrameWakeBus bus = new RedisFrameWakeBus(mock(StringRedisTemplate.class));
        ThreadPoolExecutor subscription = (ThreadPoolExecutor) ReflectionTestUtils.getField(
                bus, "subscriptionExecutor");
        ThreadPoolExecutor dispatch = (ThreadPoolExecutor) ReflectionTestUtils.getField(
                bus, "dispatchExecutor");
        RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
        doThrow(failure).when(container).destroy();
        ReflectionTestUtils.setField(bus, "container", container);
        Map<String, Object> publishStates = (Map<String, Object>) ReflectionTestUtils.getField(
                bus, "publishStates");
        publishStates.put("state", publishState());
        try (TestLogCapture logs = TestLogCapture.attachTo(RedisFrameWakeBus.class)) {
            assertThatCode(bus::stop).doesNotThrowAnyException();

            assertThat(subscription.isShutdown()).as("订阅执行器仍须关闭").isTrue();
            assertThat(dispatch.isShutdown()).as("派发执行器仍须关闭").isTrue();
            assertThat(publishStates).as("publishStates 清理不得被前项 Error/RuntimeException 跳过").isEmpty();
            assertThat(logs.events(Level.WARN)).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("frame wake container close failed");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(failure.getClass().getName());
            });
        } finally {
            logsDetachAndFlush();
            subscription.shutdownNow();
            dispatch.shutdownNow();
        }
    }

    private static void logsDetachAndFlush() {
        LogRateLimits.clear();
    }

    private static Object publishState() {
        try {
            Class<?> type = Class.forName("com.example.configmgr.ai.run.RedisFrameWakeBus$PublishState");
            java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("failed to create PublishState", ex);
        }
    }
}
