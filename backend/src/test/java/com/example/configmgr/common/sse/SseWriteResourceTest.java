package com.example.configmgr.common.sse;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSE 共享写资源的生命周期单测（{@link SseWriteResource}）。
 *
 * <p>契约：Spring 管理的单个资源持有<b>有界弹性写池</b>（max 32、{@code SynchronousQueue}、60s 回收、
 * 守护线程）与<b>有界超时调度器</b>；两个预算共享同一对执行器/调度器；关闭时两个执行器各自优雅停止，
 * 第一项释放失败不得阻断第二项。
 */
class SseWriteResourceTest {

    @Test
    void writerPoolIsBoundedElasticDaemonAndSharedByBudgets() throws Exception {
        try (SseWriteResource resource = new SseWriteResource()) {
            ThreadPoolExecutor pool = resource.writerPool();
            assertThat(pool.getCorePoolSize()).as("空闲即回收（core = 0）").isZero();
            assertThat(pool.getMaximumPoolSize()).as("写线程硬上限").isEqualTo(32);
            assertThat(pool.getQueue()).as("不排队：饱和即拒绝").isInstanceOf(SynchronousQueue.class);
            assertThat(pool.getKeepAliveTime(TimeUnit.SECONDS)).as("60s 回收").isEqualTo(60L);
            assertThat(pool.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);

            SseWriteBudget first = resource.budget(1_000L);
            SseWriteBudget second = resource.budget(2_000L);
            assertThat(fieldOf(first, "executor"))
                    .as("两个预算必须共享同一个写池").isSameAs(fieldOf(second, "executor"))
                    .isSameAs(pool);
            assertThat(fieldOf(first, "timeoutScheduler"))
                    .as("两个预算必须共享同一个超时调度器").isSameAs(fieldOf(second, "timeoutScheduler"))
                    .isSameAs(resource.timeoutScheduler());

            AtomicReference<Thread> writer = new AtomicReference<>();
            AtomicReference<SseWriteBudget.Result> result = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            CountDownLatch callback = new CountDownLatch(1);
            first.writeAsync(() -> {
                writer.set(Thread.currentThread());
                done.countDown();
            }, outcome -> {
                result.set(outcome);
                callback.countDown();
            });
            assertThat(callback.await(5L, TimeUnit.SECONDS)).as("异步写回调到达").isTrue();
            assertThat(done.await(5L, TimeUnit.SECONDS)).isTrue();
            assertThat(result.get().outcome()).isEqualTo(SseWriteBudget.Outcome.SENT);
            assertThat(writer.get().getName()).as("线程名保留 sse-write- 前缀").startsWith("sse-write-");
            assertThat(writer.get().isDaemon()).as("守护线程（不阻止进程退出）").isTrue();
        }
    }

    @Test
    void closeStopsWriterPoolAndTimeoutSchedulerIndependentlyAndIsIdempotent() {
        SseWriteResource resource = new SseWriteResource();

        resource.close();

        assertThat(resource.writerPool().isShutdown()).as("写池已关闭").isTrue();
        assertThat(resource.timeoutScheduler().isShutdown()).as("超时调度器已关闭").isTrue();
        // 释放幂等：第二次 close 不抛异常
        resource.close();
    }

    @Test
    void closeRestoresInterruptFlagWhileReleasingBothResources() throws Exception {
        SseWriteResource resource = new SseWriteResource();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        resource.writerPool().execute(() -> {
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.currentThread().interrupt();
            resource.close();

            assertThat(Thread.currentThread().isInterrupted()).as("中断位由关闭流程恢复").isTrue();
            assertThat(resource.writerPool().isShutdown()).as("写池已关闭").isTrue();
            assertThat(resource.timeoutScheduler().isShutdown()).as("超时调度器已关闭").isTrue();
        }
        finally {
            release.countDown();
            Thread.interrupted();
            resource.writerPool().shutdownNow();
        }
    }

    /**
     * 故障注入：第一项（写池）释放抛出异常时，第二项（超时调度器）仍必须执行释放。
     */
    @Test
    void firstReleaseFailureStillClosesTheTimeoutScheduler() {
        AtomicBoolean writerReleaseAttempted = new AtomicBoolean();
        SseWriteResource resource = new SseWriteResource() {
            @Override
            void shutdownWriterPool() {
                writerReleaseAttempted.set(true);
                throw new IllegalStateException("injected writer pool release failure");
            }
        };
        try {
            resource.close();

            assertThat(writerReleaseAttempted).as("第一项释放确实被尝试过").isTrue();
            assertThat(resource.timeoutScheduler().isShutdown())
                    .as("第一项释放失败不得阻断第二项释放").isTrue();
        } finally {
            resource.writerPool().shutdownNow();
        }
    }

    private static Object fieldOf(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
