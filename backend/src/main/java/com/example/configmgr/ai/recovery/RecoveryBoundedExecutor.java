package com.example.configmgr.ai.recovery;

import org.springframework.core.task.TaskDecorator;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 恢复域有界执行器门面：底层为配置类创建的原始 {@link ThreadPoolExecutor}，提交时复用现有 TaskDecorator。
 *
 * <p>不实现 Spring SmartLifecycle/DisposableBean，关闭只由本域 {@link RecoveryWorkShutdownLifecycle}
 * 在共享 5 秒单调预算内统一执行。
 */
public final class RecoveryBoundedExecutor implements Executor {

    private final ThreadPoolExecutor pool;

    private final TaskDecorator taskDecorator;

    public RecoveryBoundedExecutor(ThreadPoolExecutor pool, TaskDecorator taskDecorator) {
        this.pool = Objects.requireNonNull(pool, "pool must not be null");
        this.taskDecorator = Objects.requireNonNull(taskDecorator, "taskDecorator must not be null");
    }

    @Override
    public void execute(Runnable command) {
        this.pool.execute(this.taskDecorator.decorate(command));
    }

    public ThreadPoolExecutor pool() {
        return this.pool;
    }

}
