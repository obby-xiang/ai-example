package com.example.configmgr.task.config;

import com.example.configmgr.task.service.RedisTaskEventBus;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

class TaskEventDispatchSmokeTest {

    @Test
    void bothPoolsExecuteTasksOnNamedDaemonThreads() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TaskEventDispatchConfig.class);
            context.refresh();

            Executor dispatch = context.getBean(TaskEventDispatchConfig.DISPATCH_EXECUTOR_BEAN, Executor.class);
            Executor subscription = context.getBean(
                    TaskEventDispatchConfig.SUBSCRIPTION_EXECUTOR_BEAN, Executor.class);

            assertRunsOnNamedDaemonThread(dispatch, "task-event-dispatch-");
            assertRunsOnNamedDaemonThread(subscription, "task-event-subscribe-");
        }
    }

    @Test
    void saturatedPoolsKeepRejectionFallbackSemantics() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TaskEventDispatchConfig.class);
            context.refresh();

            Executor dispatch = context.getBean(TaskEventDispatchConfig.DISPATCH_EXECUTOR_BEAN, Executor.class);
            Executor subscription = context.getBean(
                    TaskEventDispatchConfig.SUBSCRIPTION_EXECUTOR_BEAN, Executor.class);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch completed = new CountDownLatch(260 + 66);
            saturate(dispatch, 260, release, completed);
            saturate(subscription, 66, release, completed);

            RedisTaskEventBus bus = new RedisTaskEventBus(mock(StringRedisTemplate.class), "memory", null,
                    dispatch, subscription);
            Executor dispatchWrapper = ReflectionTestUtils.invokeMethod(bus, "dispatchExecutor");
            Executor subscriptionWrapper = ReflectionTestUtils.invokeMethod(bus, "subscriptionExecutor");
            assertThat(dispatchWrapper).isNotNull();
            assertThat(subscriptionWrapper).isNotNull();

            assertThatCode(() -> dispatchWrapper.execute(() -> {
            })).as("分发池拒绝按既有 DropFrame 回退：不抛回 Redis 订阅线程").doesNotThrowAnyException();

            CountDownLatch inlineDone = new CountDownLatch(1);
            AtomicReference<Thread> inlineThread = new AtomicReference<>();
            subscriptionWrapper.execute(() -> {
                inlineThread.set(Thread.currentThread());
                inlineDone.countDown();
            });
            assertThat(inlineDone.await(1L, TimeUnit.SECONDS)).isTrue();
            assertThat(inlineThread.get()).as("订阅池拒绝按既有 InlineOnReject 回退：调用线程内联执行")
                    .isSameAs(Thread.currentThread());

            Map<String, Object> metrics = bus.metrics();
            assertThat(metrics.get("dispatchRejections")).isEqualTo(1L);
            assertThat(metrics.get("subscriptionRejections")).isEqualTo(1L);

            release.countDown();
            assertThat(completed.await(5L, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void assertRunsOnNamedDaemonThread(Executor executor, String threadNamePrefix) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        executor.execute(() -> {
            worker.set(Thread.currentThread());
            done.countDown();
        });
        assertThat(done.await(2L, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.get().getName()).startsWith(threadNamePrefix);
        assertThat(worker.get().isDaemon()).isTrue();
    }

    private static void saturate(Executor executor, int taskCount, CountDownLatch release, CountDownLatch completed) {
        for (int i = 0; i < taskCount; i++) {
            executor.execute(() -> {
                try {
                    release.await(10L, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    completed.countDown();
                }
            });
        }
    }
}
