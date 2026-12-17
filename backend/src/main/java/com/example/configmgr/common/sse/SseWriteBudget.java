package com.example.configmgr.common.sse;

import com.example.configmgr.common.LogRateLimits;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * SSE 写侧的<b>单帧写超时预算</b>（AI 通道 {@code ai/run/SseChatEmitter} 与任务通道
 * {@code task/service/TaskSseService} 共用同一份执行器/调度器，见 {@link SseWriteResource}）。
 *
 * <h2>为什么需要</h2>
 * {@code SseEmitter.send} 最终是 Servlet 容器的<b>阻塞式</b>输出流写；Tomcat NIO 的写超时由
 * {@code server.tomcat.connection-timeout}（本配置 120s）派生，是业务无关的宽兜底。客户端
 * "不读也不断开"时，写线程会被挂住——它可能是投递池线程、作业线程，甚至持有事务/DB 连接的请求线程。
 * 本预算把单帧写出的释放时间收紧到 {@link #DEFAULT_TIMEOUT_MILLIS}，并把网络写挪出调用线程
 * （投递池 / 作业线程 / 请求线程）与任务通道的 {@code synchronized(list)} 锁。
 *
 * <h2>与 emitter 生命周期超时的分工</h2>
 * {@code SseEmitter(timeout)} 约束的是<b>整条响应</b>的寿命（容器 {@code AsyncContext#setTimeout}），
 * 不是单帧写出的时长；本类约束单帧。任务通道用 5m 流寿命，AI 通道不设传输层死线
 * （{@code new SseEmitter(-1L)}，确认门/表单等人工输入没有上限）。
 *
 * <h2>线程占用与饱和</h2>
 * 每次写出占用共享写池的一条线程（上界 {@link #DEFAULT_MAX_WRITER_THREADS} = 32，见
 * {@link SseWriteResource}），而不是调用线程所在的池。池满（{@code SynchronousQueue} 无处排队）
 * 时提交被拒 ⇒ {@link Outcome#SATURATED}，调用方摘除<b>触发本次写出的</b>订阅者（前端重挂、
 * 帧仍在归档/台账中，不是丢帧）。写超时（{@link Outcome#TIMED_OUT}）同理由调用方摘除；
 * 本类<b>不</b>在调用线程 complete（{@code send}/{@code complete} 同为 {@code synchronized}，
 * 写线程仍持有 emitter 监视器，此时 complete 只会一起挂住）。
 *
 * <h2>跨通道（已知代价）</h2>
 * 写池由两条通道共用，饱和时被摘的可能是<b>健康</b>连接，也可能来自<b>另一条通道</b>——池满时
 * 无法判断谁慢。不按通道拆池：切分比例需要真实并发/慢连接分布数据，拍一个比例等于把资源
 * 上限变成猜测。策略明确为"最后无法获得写线程者"，不宣称"只摘慢订阅者"。
 */
@Slf4j
public final class SseWriteBudget {

    /**
     * 单帧写出的缺省预算（毫秒，<b>单一事实源</b>）。
     *
     * <p>取值 15s 的依据：单帧上界是 64KB，T3-5 实测本机状态帧 p99 写出成本 1.15ms，15s 是其四个
     * 数量级；即便按每帧 64KB 计，15s 仍容许约 4.4KB/s 的持续链路，筛掉的是"停读/挂起"的客户端，
     * 而不是"慢但仍在推进"的客户端。任务通道 {@code app.task.sse.write-timeout} 取同一缺省。
     */
    public static final long DEFAULT_TIMEOUT_MILLIS = 15_000L;

    /**
     * 写出线程的<b>硬上限</b>（线程治理批由 256 收敛到 64，本批进一步收敛到 32）。
     *
     * <p>取值 32 = 投递池缺省（8）的 4 倍：AI 通道与任务通道共用同一写池，通常同时在线
     * AI 用户不超过 10 个、再加少量任务浏览器订阅；线程按需创建而非预建 32 条。真正占住
     * 线程的是停读客户端，其数量由并发订阅者上界兜底。任务通道在调用线程同步等待写结果
     * （最多 15s 写预算），AI 通道按每订阅者 FIFO 异步写出；池满（{@code SynchronousQueue}
     * 无处排队）时<b>不扩容</b>，直接按 {@link Outcome#SATURATED} 拒绝并由调用方摘除触发
     * 本次写出的订阅者，写超时同理由调用方摘除（沿用既有恢复语义）。旧池的
     * {@code maximumPoolSize = Integer.MAX_VALUE} 会让线程数被外部拉高（每线程默认 1MB 栈）；
     * 本批保持 core=0、60s 回收、守护线程与 AbortPolicy，不通过扩大队列堆积慢写。
     */
    public static final int DEFAULT_MAX_WRITER_THREADS = 32;

    /**
     * 累计写超时次数（进程级，供 {@code GET /api/ai/health} 的 sseDelivery 段）。
     */
    private static final AtomicLong WRITE_TIMEOUTS = new AtomicLong();

    /**
     * 累计写池饱和次数（进程级：饱和 = 写线程已全部占用，<b>触发本次写出的订阅者</b>被摘除）。
     *
     * <p>被摘者可能完全健康（它自己没卡住，只是来晚了），也可能来自另一条通道（写池共用）；
     * 本计数器统计的是"这种误伤发生了多少次"。
     */
    private static final AtomicLong WRITE_SATURATIONS = new AtomicLong();

    /**
     * 写出执行器；{@code null} = 直执（调用线程内写出，无预算 —— 单测/非 Spring 路径）。
     */
    private final ExecutorService executor;

    /**
     * 写超时定时器；{@code null} 仅与 {@link #executor} 同为 {@code null}（直执）。
     */
    private final ScheduledExecutorService timeoutScheduler;

    private final long timeoutMillis;

    private SseWriteBudget(ExecutorService executor, ScheduledExecutorService timeoutScheduler, long timeoutMillis) {
        this.executor = executor;
        this.timeoutScheduler = timeoutScheduler;
        this.timeoutMillis = timeoutMillis;
    }

    /**
     * 直执预算：写出发生在调用线程内、异常原样交回调用方，供单测与非 Spring 装配路径保持确定性。
     */
    public static SseWriteBudget direct() {
        return new SseWriteBudget(null, null, 0L);
    }

    /**
     * 带预算的写出（{@code executor}/{@code timeoutScheduler} 非空；{@code timeoutMillis} 必须为正）。
     *
     * <p>非正预算静默回落 {@link #DEFAULT_TIMEOUT_MILLIS}（属性绑定侧已 fail-fast 拦截，
     * 这里只保护直接注入的调用方）。
     */
    public static SseWriteBudget on(ExecutorService executor, ScheduledExecutorService timeoutScheduler,
                                    long timeoutMillis) {
        if (executor == null) {
            return direct();
        }
        Objects.requireNonNull(timeoutScheduler, "timeoutScheduler");
        return new SseWriteBudget(executor, timeoutScheduler,
                timeoutMillis > 0 ? timeoutMillis : DEFAULT_TIMEOUT_MILLIS);
    }

    /**
     * 累计写超时次数（进程级）。
     */
    public static long writeTimeouts() {
        return WRITE_TIMEOUTS.get();
    }

    /**
     * 累计写池饱和次数（进程级）。
     */
    public static long saturations() {
        return WRITE_SATURATIONS.get();
    }

    /**
     * 本预算是否真的约束写出（false = 直执）。
     */
    public boolean isBudgeted() {
        return this.executor != null;
    }

    /**
     * 单帧写出的预算（毫秒）。
     */
    public long timeoutMillis() {
        return this.timeoutMillis;
    }

    /**
     * 在预算内完成一次写出。
     *
     * <p>直执模式：调用线程内写出，异常即 {@link Outcome#FAILED}。预算模式：写出提交到共享写池，
     * 调用线程最多等 {@code timeoutMillis}：
     * <ul>
     * <li>{@link Outcome#SENT}：写出成功；</li>
     * <li>{@link Outcome#FAILED}：写出抛异常（客户端断开 / 已完成的 emitter），异常原样交回；</li>
     * <li>{@link Outcome#TIMED_OUT}：超出预算——<b>本类不碰 emitter</b>，计数并交回调用方摘除；</li>
     * <li>{@link Outcome#SATURATED}：写池已达硬上限且无处排队，本次写出没有发生；</li>
     * <li>{@link Outcome#INTERRUPTED}：调用线程被中断（已复位中断位并 {@code cancel(true)}）。</li>
     * </ul>
     */
    public Result write(SendTask task) {
        if (this.executor == null) {
            return writeDirect(task);
        }
        Future<?> future;
        try {
            future = this.executor.submit(() -> {
                try {
                    task.send();
                } catch (Exception ex) {
                    throw new WriteFailure(ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            // 硬上限 + SynchronousQueue + AbortPolicy ⇒ 池满即拒。这不是"客户端断开"，而是
            // "这条写挤不进来"：计数，交回调用方摘除触发本次写出的订阅者（可能健康/跨通道）。
            WRITE_SATURATIONS.incrementAndGet();
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.saturated")) {
                log.warn("SSE writer pool saturated, write rejected further occurrences may be suppressed", ex);
            }
            return Result.saturated();
        }
        try {
            future.get(this.timeoutMillis, TimeUnit.MILLISECONDS);
            return Result.sent();
        } catch (TimeoutException ex) {
            future.cancel(true);
            WRITE_TIMEOUTS.incrementAndGet();
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.timeout")) {
                log.warn("SSE write exceeded budget timeoutMillis={} further occurrences may be suppressed", this.timeoutMillis, ex);
            }
            return Result.timedOut();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.writeFailed")) {
                log.warn("SSE write failed further occurrences may be suppressed", ex);
            }
            if (cause instanceof WriteFailure failure) {
                return Result.failed(failure.failure);
            }
            return Result.failed(cause instanceof Exception exception ? exception
                    : new IllegalStateException("SSE write failed", cause));
        } catch (InterruptedException ex) {
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.interrupted")) {
                log.warn("SSE writer was interrupted further occurrences may be suppressed", ex);
            }
            Thread.currentThread().interrupt();
            future.cancel(true);
            return Result.interrupted();
        }
    }

    private static Result writeDirect(SendTask task) {
        try {
            task.send();
            return Result.sent();
        } catch (Exception ex) {
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.directWriteFailed")) {
                log.warn("SSE direct write failed further occurrences may be suppressed", ex);
            }
            return Result.failed(ex);
        }
    }

    /**
     * <b>异步写</b>：提交后立即返回，结果通过 {@code onDone} 回调（恰一次）。
     *
     * <p>调用线程（AI 通道的 drain）不再 {@code future.get(timeout)} 占住最长 15s，而是由
     * "写出完成"或"超时定时器"回调继续下一帧；15s 预算、饱和拒绝与线程硬上限语义全部保留。
     * 超时后仍会 {@code cancel(true)}（尽力而为；阻塞 socket 写对中断无效的边界见类注），
     * 写出线程返回时由 {@code settled} 的 CAS 去重，不再重复回调。
     */
    public void writeAsync(SendTask task, Consumer<Result> onDone) {
        if (onDone == null) {
            return;
        }
        if (this.executor == null) {
            notifyDone(onDone, writeDirect(task));
            return;
        }
        AtomicBoolean settled = new AtomicBoolean();
        AtomicReference<ScheduledFuture<?>> timeout = new AtomicReference<>();
        Future<?> future;
        try {
            future = this.executor.submit(() -> finishAsyncWrite(task, onDone, settled, timeout));
        } catch (RejectedExecutionException ex) {
            WRITE_SATURATIONS.incrementAndGet();
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.asyncSaturated")) {
                log.warn("SSE writer pool saturated, async write rejected further occurrences may be suppressed", ex);
            }
            if (settled.compareAndSet(false, true)) {
                notifyDone(onDone, Result.saturated());
            }
            return;
        }
        scheduleAsyncTimeout(future, onDone, settled, timeout);
    }

    private static void finishAsyncWrite(SendTask task, Consumer<Result> onDone, AtomicBoolean settled,
                                         AtomicReference<ScheduledFuture<?>> timeout) {
        Exception failure = null;
        try {
            task.send();
        } catch (Exception ex) {
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.asyncWriteFailed")) {
                log.warn("SSE async write failed further occurrences may be suppressed", ex);
            }
            failure = ex;
        } catch (Throwable error) {
            // Error 也必须回调（否则 drain 链永不继续）：折成可上报的异常。
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.asyncWriteError")) {
                log.warn("SSE async write failed with error further occurrences may be suppressed", error);
            }
            failure = new IllegalStateException("SSE write failed", error);
        }
        ScheduledFuture<?> timer = timeout.get();
        if (timer != null) {
            timer.cancel(false);
        }
        if (settled.compareAndSet(false, true)) {
            notifyDone(onDone, failure == null ? Result.sent() : Result.failed(failure));
        }
    }

    private void scheduleAsyncTimeout(Future<?> future, Consumer<Result> onDone, AtomicBoolean settled,
                                      AtomicReference<ScheduledFuture<?>> timeout) {
        ScheduledFuture<?> timer = null;
        try {
            timer = this.timeoutScheduler.schedule(() -> {
                if (settled.compareAndSet(false, true)) {
                    future.cancel(true);
                    WRITE_TIMEOUTS.incrementAndGet();
                    notifyDone(onDone, Result.timedOut());
                }
            }, this.timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ex) {
            // 定时器已关闭（停机）：不再施加写预算，写出线程返回时仍会回调（恰一次）。
            if (LogRateLimits.shouldLog(log, Level.WARN, "SseWriteBudget.schedulerClosed")) {
                log.warn("SSE write timeout scheduler closed further occurrences may be suppressed", ex);
            }
        }
        timeout.set(timer);
        if (settled.get() && timer != null) {
            timer.cancel(false);
        }
    }

    /**
     * 完成回调的隔离层：回调异常不得杀死写出池/定时器线程（否则 drain 链会悬挂）。
     */
    private static void notifyDone(Consumer<Result> onDone, Result result) {
        try {
            onDone.accept(result);
        } catch (RuntimeException | Error ex) {
            if (LogRateLimits.shouldLog(log, Level.ERROR, "SseWriteBudget.callback")) {
                log.error("SSE write completion callback failed, further delivery on this connection may stall further occurrences may be suppressed", ex);
            }
        }
    }

    /**
     * 写出结果：成功 / 失败（带原因）/ 超时 / 池饱和 / 调用线程被中断。
     */
    public enum Outcome {
        SENT, FAILED, TIMED_OUT, SATURATED, INTERRUPTED
    }

    /**
     * 写出结果。
     *
     * <p>{@code failure} 只在 {@link Outcome#FAILED} 时非空：写出线程抛出的原始异常
     * （{@code IOException} / {@code AsyncRequestNotUsableException} / 已完成 emitter 的
     * {@code IllegalStateException}），供调用方按既有口径记日志（不改变日志文本）。
     */
    public record Result(Outcome outcome, Exception failure) {

        static Result sent() {
            return new Result(Outcome.SENT, null);
        }

        static Result failed(Exception failure) {
            return new Result(Outcome.FAILED, failure);
        }

        static Result timedOut() {
            return new Result(Outcome.TIMED_OUT, null);
        }

        static Result interrupted() {
            return new Result(Outcome.INTERRUPTED, null);
        }

        static Result saturated() {
            return new Result(Outcome.SATURATED, null);
        }
    }

    /**
     * 一次写出任务（可抛受检异常的 {@code Runnable}）。
     */
    @FunctionalInterface
    public interface SendTask {

        void send() throws Exception;
    }

    /**
     * 把写出异常从 {@code ExecutionException} 里原样带回调用方（不包成其它类型）。
     */
    private static final class WriteFailure extends RuntimeException {

        private final transient Exception failure;

        WriteFailure(Exception failure) {
            super(failure);
            this.failure = failure;
        }
    }
}
