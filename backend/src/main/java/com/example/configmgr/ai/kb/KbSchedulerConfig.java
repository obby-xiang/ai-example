package com.example.configmgr.ai.kb;

import com.example.configmgr.common.ExecutorShutdownLifecycle;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Configuration
public class KbSchedulerConfig {

    /**
     * 知识库刷新原生调度池：单守护线程、空闲回收、取消即出队、关闭后不执行既有延迟/周期任务；
     * {@code destroyMethod = ""} 禁用 Spring 推断销毁，仅由
     * {@link #kbRefreshExecutorShutdownLifecycle} 在共享 2 秒预算内统一有界关闭。
     */
    @Bean(name = "kbRefreshExecutor", destroyMethod = "")
    public ScheduledThreadPoolExecutor kbRefreshExecutor() {
        CustomizableThreadFactory threadFactory = new CustomizableThreadFactory("kb-refresh-");
        threadFactory.setDaemon(true);
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, threadFactory);
        executor.setKeepAliveTime(60L, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return executor;
    }

    /**
     * 复用 Spring 既有 {@link ConcurrentTaskScheduler} 适配同一原生池，设置任务装饰器；
     * 该适配器不实现容器销毁/生命周期钩子且不另建池，与原生池同由
     * {@link #kbRefreshExecutorShutdownLifecycle} 单一关闭。
     */
    @Bean(name = "kbRefreshScheduler", destroyMethod = "")
    public ConcurrentTaskScheduler kbRefreshScheduler(
            @Qualifier("kbRefreshExecutor") ScheduledExecutorService kbRefreshExecutor,
            @Qualifier("aiTaskDecorator") TaskDecorator taskDecorator) {
        ConcurrentTaskScheduler scheduler = new ConcurrentTaskScheduler(kbRefreshExecutor);
        scheduler.setTaskDecorator(taskDecorator);
        return scheduler;
    }

    /**
     * 知识库刷新原生池的生命周期 owner：共享 2 秒总预算有界关闭并记录未终止 WARN。
     */
    @Bean(name = "kbRefreshExecutorShutdownLifecycle", destroyMethod = "close")
    public ExecutorShutdownLifecycle kbRefreshExecutorShutdownLifecycle(
            @Qualifier("kbRefreshExecutor") ExecutorService kbRefreshExecutor) {
        return new ExecutorShutdownLifecycle(List.of(kbRefreshExecutor),
                ExecutorShutdownLifecycle.DEFAULT_SHUTDOWN_BUDGET);
    }
}
