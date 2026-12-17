package com.example.configmgr.ai.run;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * {@code create_task} 创建槽 owner 续租的本域受管调度器。
 *
 * <p>单守护线程、取消即出队、关闭后不执行延迟/周期任务；{@code destroyMethod = ""} 禁用 Spring
 * 推断销毁，仅由 {@link AiTaskCreationStore}（唯一 lifecycle owner）在 5 秒预算内取消全部续租句柄
 * 后关闭原生池。{@link ConcurrentTaskScheduler} 复用同一原生池并挂现有 {@code aiTaskDecorator}
 * 传播日志锚点与身份上下文。
 */
@Configuration
public class AiTaskCreationConfig {

    static final int TASK_CREATION_SCHEDULER_THREADS = 1;

    static final long IDLE_KEEP_ALIVE_SECONDS = 60L;

    @Bean(name = "aiTaskCreationExecutor", destroyMethod = "")
    public ScheduledExecutorService aiTaskCreationExecutor() {
        CustomizableThreadFactory threadFactory = new CustomizableThreadFactory("ai-task-creation-");
        threadFactory.setDaemon(true);
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                TASK_CREATION_SCHEDULER_THREADS, threadFactory);
        executor.setKeepAliveTime(IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return executor;
    }

    @Bean(name = "aiTaskCreationScheduler", destroyMethod = "")
    public ConcurrentTaskScheduler aiTaskCreationScheduler(
            @Qualifier("aiTaskCreationExecutor") ScheduledExecutorService aiTaskCreationExecutor,
            @Qualifier("aiTaskDecorator") TaskDecorator taskDecorator) {
        ConcurrentTaskScheduler scheduler = new ConcurrentTaskScheduler(aiTaskCreationExecutor);
        scheduler.setTaskDecorator(taskDecorator);
        return scheduler;
    }

}
