package com.example.configmgr.ai.recovery;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 恢复 work 域的线程模型：4 线程/队列 32 的 work 执行器、Bus 有界执行器、扫描调度器与 5 秒共享关闭预算。
 */
@Configuration
public class RecoveryWorkConfig {

    public static final Duration RECOVERY_SHUTDOWN_BUDGET = Duration.ofSeconds(5);

    public static final int WORK_THREADS = 4;

    public static final int WORK_QUEUE_CAPACITY = 32;

    public static final int NOTIFY_THREADS = 2;

    public static final int NOTIFY_QUEUE_CAPACITY = 32;

    private static final int IDLE_KEEP_ALIVE_SECONDS = 60;

    @Bean(name = "recoveryShutdownClock")
    public RecoveryShutdownClock recoveryShutdownClock() {
        return new RecoveryShutdownClock(RECOVERY_SHUTDOWN_BUDGET);
    }

    @Bean(name = "recoveryWorkExecutorPool", destroyMethod = "")
    public ThreadPoolExecutor recoveryWorkExecutorPool() {
        CustomizableThreadFactory factory = new CustomizableThreadFactory("ai-recovery-work-");
        factory.setDaemon(false);
        return new ThreadPoolExecutor(WORK_THREADS, WORK_THREADS, IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(WORK_QUEUE_CAPACITY), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean(name = "recoveryWorkExecutor", destroyMethod = "")
    public RecoveryBoundedExecutor recoveryWorkExecutor(
            @Qualifier("recoveryWorkExecutorPool") ThreadPoolExecutor pool, TaskDecorator aiTaskDecorator) {
        return new RecoveryBoundedExecutor(pool, aiTaskDecorator);
    }

    @Bean(name = "recoveryNotifyExecutorPool", destroyMethod = "")
    public ThreadPoolExecutor recoveryNotifyExecutorPool() {
        CustomizableThreadFactory factory = new CustomizableThreadFactory("ai-recovery-notify-");
        factory.setDaemon(true);
        return new ThreadPoolExecutor(NOTIFY_THREADS, NOTIFY_THREADS, IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(NOTIFY_QUEUE_CAPACITY), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean(name = "recoveryNotifyExecutor", destroyMethod = "")
    public RecoveryBoundedExecutor recoveryNotifyExecutor(
            @Qualifier("recoveryNotifyExecutorPool") ThreadPoolExecutor pool, TaskDecorator aiTaskDecorator) {
        return new RecoveryBoundedExecutor(pool, aiTaskDecorator);
    }

    @Bean(name = "recoveryWorkSchedulerPool", destroyMethod = "")
    public ScheduledExecutorService recoveryWorkSchedulerPool() {
        CustomizableThreadFactory factory = new CustomizableThreadFactory("ai-recovery-scan-");
        factory.setDaemon(true);
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, factory);
        pool.setKeepAliveTime(IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return pool;
    }

    @Bean(name = "recoveryWorkScheduler", destroyMethod = "")
    public ConcurrentTaskScheduler recoveryWorkScheduler(
            @Qualifier("recoveryWorkSchedulerPool") ScheduledExecutorService pool, TaskDecorator aiTaskDecorator) {
        ConcurrentTaskScheduler scheduler = new ConcurrentTaskScheduler(pool);
        scheduler.setTaskDecorator(aiTaskDecorator);
        return scheduler;
    }

    @Bean(name = "recoveryWorkShutdownLifecycle", destroyMethod = "close")
    public RecoveryWorkShutdownLifecycle recoveryWorkShutdownLifecycle(
            @Qualifier("recoveryWorkExecutorPool") ThreadPoolExecutor workPool,
            @Qualifier("recoveryNotifyExecutorPool") ThreadPoolExecutor notifyPool,
            @Qualifier("recoveryWorkSchedulerPool") ScheduledExecutorService schedulerPool,
            RecoveryShutdownClock clock) {
        List<ExecutorService> executors = List.of(workPool, notifyPool, schedulerPool);
        return new RecoveryWorkShutdownLifecycle(executors, clock);
    }

}
