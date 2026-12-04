package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.common.sse.SseWriteBudget;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Spring 上下文内<b>唯一</b>的 AI SSE 投递 / attach 保活资源：有界投递池 + 单线程保活调度器。
 *
 * <p>两池在本 Bean 的构造器中创建并由 {@code final} 字段持有；不再有进程级静态持有者、静态装配或
 * 懒建入口。{@link RunRegistry} 注入本 Bean 后把投递执行器交给写出器，并按需把保活调度器交给
 * {@code SseChatEmitter#enableAttachKeepalive}。</p>
 *
 * <h2>形状（沿用原共享池语义）</h2>
 * <ul>
 * <li><b>投递池</b>：核心/最大线程数 = {@code app.ai.sse.delivery-pool-size}，队列容量 =
 * {@code deliveryPoolSize × 64}，{@code AbortPolicy}（饱和即拒绝，由写出器摘除触发本次提交的订阅者），
 * 空闲 60s 回收；</li>
 * <li><b>attach 保活调度器</b>：单守护线程，空闲 60s 回收，{@code removeOnCancelPolicy}；
 * 线程体显式 {@link RunIdentityScope#denied()} —— 共享调度线程不得继承首个触发者的租户/用户身份；</li>
 * <li><b>线程</b>：两者都用 Spring {@link CustomizableThreadFactory} 生成守护线程，命名分别为
 * {@code ai-sse-delivery-N} 与 {@code ai-sse-attach-keepalive-N}。</li>
 * </ul>
 *
 * <h2>生命周期</h2>
 * 由 Spring 容器负责关闭（{@link DisposableBean}）：投递池与调度器<b>逐项独立</b>优雅停止、
 * 有限等待，超时才强制关闭；中断标记恢复，释放异常只记有界 WARN 且不阻断下一项释放。
 */
@Slf4j
@Component
public class AiSseDeliveryResource implements DisposableBean, AutoCloseable {

    /**
     * 空闲线程存活时间（秒）。
     */
    private static final long IDLE_KEEP_ALIVE_SECONDS = 60L;

    /**
     * 投递池停机等待上限（毫秒）。
     */
    private static final long DELIVERY_AWAIT_MILLIS = 2_000L;

    /**
     * attach 保活调度器停机等待上限（毫秒）。
     */
    private static final long ATTACH_AWAIT_MILLIS = 1_000L;

    private final ThreadPoolExecutor deliveryPool;

    private final ScheduledExecutorService attachKeepaliveScheduler;

    private final int poolSize;

    private final long writeTimeoutMillis;

    public AiSseDeliveryResource(AiProperties properties) {
        AiProperties.Sse sse = properties.getSse();
        this.poolSize = sse.getDeliveryPoolSize();
        int queueCapacity = this.poolSize * 64;
        long configuredWriteTimeout = sse.getWriteTimeout().toMillis();
        this.writeTimeoutMillis = configuredWriteTimeout > 0
                ? configuredWriteTimeout
                : SseWriteBudget.DEFAULT_TIMEOUT_MILLIS;

        // 池与调度器只在这里创建（§6.4：不得在普通方法内建池）。
        if (this.poolSize > 0) {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(this.poolSize, this.poolSize,
                    IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<>(queueCapacity),
                    daemonFactory("ai-sse-delivery-"), new ThreadPoolExecutor.AbortPolicy());
            pool.allowCoreThreadTimeOut(true);
            this.deliveryPool = pool;
        } else {
            this.deliveryPool = null;
        }

        CustomizableThreadFactory attachFactory = daemonFactory("ai-sse-attach-keepalive-");
        ThreadFactory deniedFactory = runnable -> attachFactory.newThread(() -> {
            try (RunIdentityScope.Scope ignored = RunIdentityScope.denied()) {
                runnable.run();
            }
        });
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, deniedFactory);
        scheduler.setKeepAliveTime(IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS);
        scheduler.allowCoreThreadTimeOut(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.attachKeepaliveScheduler = scheduler;
    }

    private static CustomizableThreadFactory daemonFactory(String threadNamePrefix) {
        CustomizableThreadFactory factory = new CustomizableThreadFactory(threadNamePrefix);
        factory.setDaemon(true);
        return factory;
    }

    /**
     * 投递执行器（池未启用时回落同步直执，与非 Spring 装配的确定性一致）。
     */
    public Executor deliveryExecutor() {
        return this.deliveryPool != null ? this.deliveryPool : Runnable::run;
    }

    /**
     * attach 保活调度器（本 Bean 持有；调用方不得关闭）。
     */
    public ScheduledExecutorService attachKeepaliveScheduler() {
        return this.attachKeepaliveScheduler;
    }

    public int getPoolSize() {
        return this.poolSize;
    }

    public long getWriteTimeoutMillis() {
        return this.writeTimeoutMillis;
    }

    int getActiveCount() {
        return this.deliveryPool == null ? 0 : this.deliveryPool.getActiveCount();
    }

    int getQueueDepth() {
        return this.deliveryPool == null ? 0 : this.deliveryPool.getQueue().size();
    }

    @Override
    public void destroy() {
        close();
    }

    /**
     * 优雅关闭：投递池与调度器各自 shutdown → 有限等待 → 必要时 shutdownNow。
     *
     * <p>两项释放相互独立：前一项失败不得阻断后一项；释放异常只记 WARN（异常对象为最后参数），
     * 不向容器抛出以免阻断其他 Bean 的销毁。
     */
    @Override
    public void close() {
        RuntimeException failure = null;
        try {
            shutdown(this.deliveryPool, DELIVERY_AWAIT_MILLIS);
        } catch (RuntimeException ex) {
            failure = ex;
        }
        try {
            shutdown(this.attachKeepaliveScheduler, ATTACH_AWAIT_MILLIS);
        } catch (RuntimeException ex) {
            if (failure == null) {
                failure = ex;
            } else {
                failure.addSuppressed(ex);
            }
        }
        if (failure != null) {
            LogThrottler.warn(log, "AiSseDeliveryResource.close", "AI SSE delivery resource close failed", failure);
        }
    }

    private static void shutdown(ExecutorService executor, long awaitMillis) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(awaitMillis, TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            LogThrottler.warn(log, "AiSseDeliveryResource.interrupted",
                    "AI SSE delivery resource shutdown interrupted", ex);
        }
    }
}
