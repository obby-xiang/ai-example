package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class KbSchedulerSmokeTest {

    @Test
    void immediateTaskRunsOnNamedDaemonThreadAndCallsTaskDecorator() throws Exception {
        try (AnnotationConfigApplicationContext context = context()) {
            SmokeState state = context.getBean(SmokeState.class);
            AsyncTaskExecutor executor = context.getBean("kbRefreshScheduler", AsyncTaskExecutor.class);
            TaskScheduler taskScheduler = context.getBean("kbRefreshScheduler", TaskScheduler.class);
            assertThat(executor).isSameAs(taskScheduler);
            int before = state.decoratorCalls.get();
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Thread> worker = new AtomicReference<>();
            executor.execute(() -> {
                worker.set(Thread.currentThread());
                done.countDown();
            });
            assertThat(done.await(2L, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.get().getName()).startsWith("kb-refresh-");
            assertThat(worker.get().isDaemon()).isTrue();
            assertThat(state.decoratorCalls.get()).as("立即任务必须经过 TaskDecorator").isGreaterThan(before);
        }
    }

    @Test
    void submitCallableReturnsValueAndCallsTaskDecorator() throws Exception {
        try (AnnotationConfigApplicationContext context = context()) {
            SmokeState state = context.getBean(SmokeState.class);
            AsyncTaskExecutor executor = context.getBean("kbRefreshScheduler", AsyncTaskExecutor.class);
            int before = state.decoratorCalls.get();
            Future<String> result = executor.submit(() -> "ok-" + Thread.currentThread().getName());
            assertThat(result.get(2L, TimeUnit.SECONDS)).startsWith("ok-kb-refresh-");
            assertThat(state.decoratorCalls.get()).as("submit(Callable) 必须经过 TaskDecorator").isGreaterThan(before);
        }
    }

    @Test
    void fixedDelayTaskRunsRepeatedlyThenCancelsAndCallsTaskDecorator() throws Exception {
        try (AnnotationConfigApplicationContext context = context()) {
            SmokeState state = context.getBean(SmokeState.class);
            TaskScheduler scheduler = context.getBean("kbRefreshScheduler", TaskScheduler.class);
            int before = state.decoratorCalls.get();
            CountDownLatch runs = new CountDownLatch(2);
            AtomicReference<Thread> worker = new AtomicReference<>();
            ScheduledFuture<?> future = scheduler.scheduleWithFixedDelay(() -> {
                worker.set(Thread.currentThread());
                runs.countDown();
            }, Duration.ofMillis(20L));
            assertThat(runs.await(2L, TimeUnit.SECONDS)).isTrue();
            future.cancel(false);
            assertThat(future.isCancelled()).isTrue();
            assertThat(worker.get().getName()).startsWith("kb-refresh-");
            assertThat(state.decoratorCalls.get()).as("固定延迟任务必须经过 TaskDecorator").isGreaterThan(before);
        }
    }

    @Test
    void cronTriggerTaskRunsAndCanBeCancelledWithTaskDecorator() throws Exception {
        try (AnnotationConfigApplicationContext context = context()) {
            SmokeState state = context.getBean(SmokeState.class);
            TaskScheduler scheduler = context.getBean("kbRefreshScheduler", TaskScheduler.class);
            int before = state.decoratorCalls.get();
            CountDownLatch runs = new CountDownLatch(1);
            AtomicReference<Thread> worker = new AtomicReference<>();
            ScheduledFuture<?> future = scheduler.schedule(() -> {
                worker.set(Thread.currentThread());
                runs.countDown();
            }, new CronTrigger("* * * * * *"));
            assertThat(runs.await(3L, TimeUnit.SECONDS)).isTrue();
            future.cancel(false);
            assertThat(future.isCancelled()).isTrue();
            assertThat(worker.get().getName()).startsWith("kb-refresh-");
            assertThat(state.decoratorCalls.get()).as("Trigger/cron 任务必须经过 TaskDecorator").isGreaterThan(before);
        }
    }

    private static AnnotationConfigApplicationContext context() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.register(KbSchedulerConfig.class, SmokeConfig.class);
        context.refresh();
        return context;
    }

    @Configuration
    static class SmokeConfig {

        @Bean
        SmokeState smokeState() {
            return new SmokeState();
        }

        @Bean("aiTaskDecorator")
        TaskDecorator aiTaskDecorator(SmokeState state) {
            return runnable -> {
                state.decoratorCalls.incrementAndGet();
                return runnable;
            };
        }
    }

    static final class SmokeState {

        private final AtomicInteger decoratorCalls = new AtomicInteger();
    }
}
