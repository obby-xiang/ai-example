package com.example.configmgr.common.sse;

import com.example.configmgr.common.LogThrottler;
import com.google.common.util.concurrent.MoreExecutors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Spring 上下文内<b>唯一</b>的 SSE 共享写资源（单例）：有界弹性写池 + 有界写超时调度器。
 *
 * <p>AI 通道（{@code ai/run/RunRegistry} → {@code SseChatEmitter}）与任务通道
 * （{@code task/service/TaskSseService}）注入<b>同一个</b> Bean，各自用
 * {@link #budget(long)} 得到只差超时预算的 {@link SseWriteBudget} —— 执行器与调度器不按通道拆分、
 * 也不按预算复制。
 *
 * <h2>形状（沿用原共享池语义）</h2>
 * <ul>
 * <li><b>写池</b>：{@code corePoolSize = 0}（空闲 60s 回收）+ {@code maximumPoolSize = }
 * {@link SseWriteBudget#DEFAULT_MAX_WRITER_THREADS} + {@code SynchronousQueue}（不排队）+
 * {@code AbortPolicy}（饱和立即拒绝 ⇒ {@link SseWriteBudget.Outcome#SATURATED}）；</li>
 * <li><b>超时调度器</b>：单守护线程，只承载"异步写 15s 预算到点取消"这一类短定时任务；
 * {@code removeOnCancelPolicy} 让已完成的写及时出队，停机后不再执行已排期任务；</li>
 * <li><b>线程</b>：两者都用 Spring {@link CustomizableThreadFactory} 生成守护线程，
 * 命名分别为 {@code sse-write-N} 与 {@code sse-write-timeout-N}。</li>
 * </ul>
 *
 * <h2>生命周期</h2>
 * 由 Spring 容器负责关闭（{@link DisposableBean}）：写池与调度器<b>逐项独立</b>优雅停止、有限等待，
 * 超时才强制关闭并记录未终止 WARN；中断标记恢复，释放异常（含 Error）只记有界 WARN 且不阻断下一项释放。
 */
@Slf4j
@Component
public class SseWriteResource implements DisposableBean, AutoCloseable {

    /**
     * 写出线程空闲存活时间（秒）。
     */
    private static final long WRITER_KEEP_ALIVE_SECONDS = 60L;

    /**
     * 写池停机等待上限（毫秒）。
     */
    private static final long WRITER_AWAIT_MILLIS = 2_000L;

    /**
     * 超时调度器停机等待上限（毫秒）。
     */
    private static final long SCHEDULER_AWAIT_MILLIS = 1_000L;

    private final ThreadPoolExecutor writerPool;

    private final ScheduledExecutorService timeoutScheduler;

    public SseWriteResource() {
        CustomizableThreadFactory writerFactory = new CustomizableThreadFactory("sse-write-");
        writerFactory.setDaemon(true);
        this.writerPool = new ThreadPoolExecutor(0, SseWriteBudget.DEFAULT_MAX_WRITER_THREADS,
                WRITER_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, new SynchronousQueue<>(), writerFactory,
                new ThreadPoolExecutor.AbortPolicy());
        this.writerPool.allowCoreThreadTimeOut(true);

        CustomizableThreadFactory timeoutFactory = new CustomizableThreadFactory("sse-write-timeout-");
        timeoutFactory.setDaemon(true);
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, timeoutFactory);
        scheduler.setKeepAliveTime(WRITER_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        scheduler.allowCoreThreadTimeOut(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        this.timeoutScheduler = scheduler;
    }

    /**
     * 用本资源的执行器/调度器创建一份写预算（只差 {@code timeoutMillis}）。
     */
    public SseWriteBudget budget(long timeoutMillis) {
        return SseWriteBudget.on(this.writerPool, this.timeoutScheduler, timeoutMillis);
    }

    ThreadPoolExecutor writerPool() {
        return this.writerPool;
    }

    ScheduledExecutorService timeoutScheduler() {
        return this.timeoutScheduler;
    }

    @Override
    public void destroy() {
        close();
    }

    /**
     * 优雅关闭：写池与调度器各自 shutdown → 有限等待 → 必要时 shutdownNow。
     *
     * <p>两项释放相互独立：前一项 RuntimeException/Error 不得阻断后一项；释放异常只记 WARN
     * （首个异常保留原类型并聚合后续 suppressed，异常对象为最后参数），不向容器抛出以免阻断其他 Bean 的销毁。
     */
    @Override
    public void close() {
        Throwable failure = null;
        try {
            shutdownWriterPool();
        } catch (Throwable ex) {
            failure = ex;
        }
        try {
            shutdownTimeoutScheduler();
        } catch (Throwable ex) {
            if (failure == null) {
                failure = ex;
            } else if (failure != ex) {
                failure.addSuppressed(ex);
            }
        }
        if (failure != null) {
            LogThrottler.warn(log, "SseWriteResource.close", "SSE write resource close failed", failure);
        }
    }

    void shutdownWriterPool() {
        shutdown(this.writerPool, WRITER_AWAIT_MILLIS, "writerPool");
    }

    void shutdownTimeoutScheduler() {
        shutdown(this.timeoutScheduler, SCHEDULER_AWAIT_MILLIS, "timeoutScheduler");
    }

    private static void shutdown(ExecutorService executor, long awaitMillis, String role) {
        boolean interruptedBefore = Thread.currentThread().isInterrupted();
        boolean terminated = MoreExecutors.shutdownAndAwaitTermination(executor, awaitMillis, TimeUnit.MILLISECONDS);
        if (!terminated) {
            log.warn("SSE write resource pool did not terminate within shutdown budget pool={} role={} budgetMs={}",
                    role, role, awaitMillis);
        }
        if (!interruptedBefore && Thread.currentThread().isInterrupted()) {
            LogThrottler.warn(log, "SseWriteResource.interrupted", "SSE write resource shutdown interrupted");
        }
    }
}
