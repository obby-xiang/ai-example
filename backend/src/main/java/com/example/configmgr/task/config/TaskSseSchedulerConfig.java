package com.example.configmgr.task.config;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.util.concurrent.MoreExecutors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 任务通道 SSE 的<b>专用</b>有界事件调度器（线程治理·T-01/T-03）。
 *
 * <h2>为什么不复用 {@code aiStreamWatchdog}</h2>
 * 任务通道的跨实例注册重试原先复用 AI 的 2 线程看门狗（{@code app.ai.exec#aiStreamWatchdog}）。
 * 那个调度器承担每轮一条 1Hz 判定节拍 + 一条 5s 心跳，且线程数固定 2；任务通道的重试量随
 * "打开的任务页数"增长，和 AI 轮次抢同一组线程 —— 跨模块耦合，任务通道的推送/重试跟着
 * AI 链路是否健康一起抖动。本 Bean 给它一条<b>独立、有界</b>的时间线：任务通道的推送/重试不再依赖
 * AI 链路是否健康，也不会反向占用 AI 的判定线程（AI 的取消读已另有 {@code aiCancelPoll}）。
 *
 * <h2>形状</h2>
 * <ul>
 * <li>线程数固定 {@value #EVENT_SCHEDULER_THREADS}、守护线程、{@code task-sse-event-N} 命名 ——
 * 有界且可在线程转储里一眼归因；任务体是一次性轻量动作（Redis publish + 入队），
 * 不多开线程就足以覆盖"每个任务一次重试"的量级；</li>
 * <li>{@code setRemoveOnCancelPolicy(true)}：末订阅会 {@code cancel} 尚未到期的重试任务，
 * 不开这条策略它们会在延迟队列里滞留到原定 10s 到期（队列里堆"已取消的空任务"）；</li>
 * <li>停机：由 {@link TaskEventSchedulerLifecycle} 组合持有原生调度器，先 {@code shutdown()}，
 * 固定有限等待，超时或中断才 {@code shutdownNow()}；不继承池、不重复关闭容器池；</li>
 * <li>身份（<b>勿误读</b>）：{@link TtlExecutors} 包装只为与其它调度器保持同一纪律 ——
 * 在<b>提交时刻</b>捕获、执行时回放提交侧的 {@code TransmittableThreadLocal} 快照；
 * 它<b>不是</b>重试回调的身份来源：{@code TaskSseService#runRemoteRetry} 在重试体里显式开
 * {@code RunIdentityScope.denied()}，调度线程不得沿用"排期那一刻的调用者身份"
 * （同一池会被所有任务复用）。任务事件频道是 {@code task:events:<taskId>}，不带身份段，
 * 也不按身份分键，因此重试回调不需要、也不应该带租户身份。</li>
 * </ul>
 *
 * <p>Bean 是<b>单例、启动期就绪</b>（不是"用到时才在循环里现建"）：{@link ScheduledThreadPoolExecutor}
 * 本身不在构造时起线程，没有订阅者时零线程开销，因此无需懒加载包装。
 */
@Slf4j
@Configuration
public class TaskSseSchedulerConfig {

    /**
     * 任务通道事件线程数（有界；重试是每任务一次的一次性动作）。
     */
    private static final int EVENT_SCHEDULER_THREADS = 2;

    /**
     * 关闭时等待在飞重试收尾的固定上限（秒；超时或中断才强制 shutdownNow）。
     */
    private static final long SHUTDOWN_WAIT_SECONDS = 2L;

    /**
     * 调度器的唯一生命周期 owner：由 Spring 销毁并关闭原生池。
     */
    @Bean(name = "taskEventSchedulerLifecycle", destroyMethod = "close")
    public TaskEventSchedulerLifecycle taskEventSchedulerLifecycle() {
        return new TaskEventSchedulerLifecycle(EVENT_SCHEDULER_THREADS);
    }

    /**
     * 任务通道专用调度器：供 {@code TaskSseService} 的延迟重试使用。
     *
     * <p>与 {@code aiStreamWatchdog} 相互独立，避免跨模块共用 2 条判定线程（见类注）。
     * 本 Bean 禁用推断销毁（{@code destroyMethod = ""}），原生池只由
     * {@link TaskEventSchedulerLifecycle#close()} 释放，避免重复关闭。
     */
    @Bean(name = "taskEventScheduler", destroyMethod = "")
    public ScheduledExecutorService taskEventScheduler(
            @Qualifier("taskEventSchedulerLifecycle") TaskEventSchedulerLifecycle lifecycle) {
        return lifecycle.scheduler();
    }

    /**
     * 组合式生命周期 owner：持有原生调度器与 TTL 包装，由 Spring 在销毁时关闭一次。
     *
     * <p>不继承任何线程池；调度器只在构造器创建。关闭时由 Guava 在 2 秒总预算内先 {@code shutdown()}
     * （停机策略会取消已排期的延迟/周期任务），半预算未收尾才 {@code shutdownNow()} 并恢复 interrupt；
     * 未终止记录未终止 WARN。
     */
    public static final class TaskEventSchedulerLifecycle implements AutoCloseable {

        private final ScheduledThreadPoolExecutor scheduler;

        private final ScheduledExecutorService ttlScheduler;

        TaskEventSchedulerLifecycle(int threads) {
            CustomizableThreadFactory eventThreads = new CustomizableThreadFactory("task-sse-event-");
            eventThreads.setDaemon(true);
            this.scheduler = new ScheduledThreadPoolExecutor(threads, eventThreads);
            // 已取消的延迟任务立即出队（末订阅会 cancel 未到期的重试）。
            this.scheduler.setRemoveOnCancelPolicy(true);
            // 停机后不再执行已排期的重试（避免对已关闭的 Redis/上下文发请求）。
            this.scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            this.ttlScheduler = TtlExecutors.getTtlScheduledExecutorService(this.scheduler);
        }

        ScheduledExecutorService scheduler() {
            return this.ttlScheduler;
        }

        @Override
        public void close() {
            boolean terminated = MoreExecutors.shutdownAndAwaitTermination(this.scheduler,
                    SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!terminated) {
                log.warn("Task SSE scheduler did not terminate within shutdown budget "
                                + "pool={} role={} budgetMs={}",
                        "task-sse-event", "scheduler", TimeUnit.SECONDS.toMillis(SHUTDOWN_WAIT_SECONDS));
            }
        }
    }

}
