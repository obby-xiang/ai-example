package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.run.RedisResumeNotifyBus;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryWorkConfigContextTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class, RecoveryWorkConfig.class);

    @Test
    void configCreatesBoundedAbortPolicyExecutorsSchedulerAndFiveSecondLifecycle() {
        Config.decorated.set(0);
        this.runner.run(context -> {
            assertThat(context).hasNotFailed();
            RecoveryBoundedExecutor work = context.getBean("recoveryWorkExecutor", RecoveryBoundedExecutor.class);
            RecoveryBoundedExecutor notify = context.getBean("recoveryNotifyExecutor", RecoveryBoundedExecutor.class);
            ThreadPoolExecutor workPool = work.pool();
            ThreadPoolExecutor notifyPool = notify.pool();
            assertThat(workPool.getCorePoolSize()).isEqualTo(RecoveryWorkConfig.WORK_THREADS);
            assertThat(workPool.getMaximumPoolSize()).isEqualTo(RecoveryWorkConfig.WORK_THREADS);
            assertThat(workPool.getQueue().remainingCapacity())
                    .isEqualTo(RecoveryWorkConfig.WORK_QUEUE_CAPACITY);
            assertThat(workPool.getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            assertThat(notifyPool.getCorePoolSize()).isEqualTo(RecoveryWorkConfig.NOTIFY_THREADS);
            assertThat(notifyPool.getQueue().remainingCapacity())
                    .isEqualTo(RecoveryWorkConfig.NOTIFY_QUEUE_CAPACITY);
            assertThat(notifyPool.getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            ConcurrentTaskScheduler scheduler =
                    context.getBean("recoveryWorkScheduler", ConcurrentTaskScheduler.class);
            assertThat(scheduler).isNotNull();
            CountDownLatch ran = new CountDownLatch(1);
            scheduler.execute(ran::countDown);
            assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(Config.decorated.get()).as("recoveryWorkScheduler 应用现有 aiTaskDecorator").isPositive();
            assertThat(context.getBean(RecoveryShutdownClock.class)).isNotNull();
            assertThat(context.getBean("recoveryWorkShutdownLifecycle"))
                    .isInstanceOf(RecoveryWorkShutdownLifecycle.class);
            assertThat(RecoveryWorkConfig.RECOVERY_SHUTDOWN_BUDGET.toSeconds()).isEqualTo(5L);
            DependsOn queueDepends = RedisRecoveryWorkQueue.class.getAnnotation(DependsOn.class);
            assertThat(queueDepends).isNotNull();
            assertThat(queueDepends.value()).contains("recoveryWorkShutdownLifecycle");
            DependsOn busDepends = RedisResumeNotifyBus.class.getAnnotation(DependsOn.class);
            assertThat(busDepends).isNotNull();
            assertThat(busDepends.value()).contains("recoveryWorkShutdownLifecycle");
        });
    }

    @Configuration
    static class Config {

        private static final AtomicInteger decorated = new AtomicInteger();

        @Bean
        TaskDecorator aiTaskDecorator() {
            return runnable -> () -> {
                decorated.incrementAndGet();
                runnable.run();
            };
        }

    }

}
