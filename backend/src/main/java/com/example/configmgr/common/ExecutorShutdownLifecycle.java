package com.example.configmgr.common;

import com.google.common.util.concurrent.MoreExecutors;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Spring 容器池的统一有界关闭 owner：多个 {@link ExecutorService} 共享同一个单调时钟总预算，
 * 按列表顺序逐项优雅关闭、必要时强制关闭并记录未终止 WARN。
 *
 * <p>构造器只接收既有执行器列表与共享预算，不创建线程/池、不提交任务。关闭过程由
 * {@link MoreExecutors#shutdownAndAwaitTermination} 负责任务停止、半预算强停与中断标记恢复；
 * 本类只负责共享 deadline、多资源逐项释放以及首个 Throwable 保留与后续 suppressed 聚合。
 */
@Slf4j
public final class ExecutorShutdownLifecycle implements AutoCloseable {

    /**
     * 四个 Spring 生命周期 owner 各自使用的共享关闭总预算。
     */
    public static final Duration DEFAULT_SHUTDOWN_BUDGET = Duration.ofSeconds(2);

    private final List<ExecutorService> executors;

    private final Duration shutdownBudget;

    private final AtomicBoolean closed = new AtomicBoolean();

    public ExecutorShutdownLifecycle(List<ExecutorService> executors, Duration shutdownBudget) {
        this.executors = List.copyOf(Objects.requireNonNull(executors, "executors must not be null"));
        this.shutdownBudget = Objects.requireNonNull(shutdownBudget, "shutdownBudget must not be null");
        if (this.shutdownBudget.isZero() || this.shutdownBudget.isNegative()) {
            throw new IllegalArgumentException("shutdownBudget must be positive");
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        long deadlineNanos = System.nanoTime() + this.shutdownBudget.toNanos();
        Throwable failure = null;
        for (int index = 0; index < this.executors.size(); index++) {
            ExecutorService executor = this.executors.get(index);
            long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
            try {
                boolean terminated = MoreExecutors.shutdownAndAwaitTermination(
                        executor, remainingNanos, TimeUnit.NANOSECONDS);
                if (!terminated) {
                    log.warn("Executor shutdown lifecycle pool did not terminate within shared budget "
                                    + "poolIndex={} poolCount={} remainingBudgetMs={} totalBudgetMs={} executor={}",
                            index, this.executors.size(), TimeUnit.NANOSECONDS.toMillis(remainingNanos),
                            this.shutdownBudget.toMillis(), executor.getClass().getName());
                }
            } catch (Throwable ex) {
                if (failure == null) {
                    failure = ex;
                } else if (failure != ex) {
                    failure.addSuppressed(ex);
                }
            }
        }
        rethrow(failure);
    }

    private static void rethrow(Throwable failure) {
        if (failure == null) {
            return;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Executor shutdown failed", failure);
    }
}
