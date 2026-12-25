package com.example.configmgr.ai.run;

import com.example.configmgr.common.LogRateLimits;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.google.common.util.concurrent.MoreExecutors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.StringUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

/**
 * {@link FrameWakeBus} 的 Redis pub/sub 实现：{@code PUBLISH ai:wake:<tenantId>:<userId>:<runId> <上界seq>}
 * + 一个按需启动的 {@link RedisMessageListenerContainer}。
 *
 * <p><b>频道只存在身份形</b>：发布/订阅都要求显式 tenant/user 作用域；没有身份时本拍直接跳过，
 * 不生成裸 {@code ai:wake:<runId>} 频道。
 *
 * <p>
 * <b>懒启动</b>：容器在第一次 {@link #subscribeHandle} 时才建并启动 —— 没有挂起/重挂连接的进程
 * （含绝大多数单测上下文）不建立任何订阅连接，也就不会因为 Redis 不可用而拖慢启动。
 *
 * <p>
 * <b>按 run 订阅</b>（设计稿 §2.1 的硬约束）：频道粒度是 run，
 * <b>不做"每实例订阅全量频道"</b>——那会让每个实例的每条连接都被无关轮的唤醒打扰。
 *
 * <p>
 * <b>精确句柄退订</b>：一次订阅返回的句柄捕获本次安装的监听器对象，退订按对象摘 ——
 * 与"频道当前监听器是谁"无关。旧桶的补偿退订因此不会摘掉继任桶刚建立的监听器，
 * 晚到的旧订阅也只是短暂多一条监听器（桶已消失 ⇒ 回调 no-op），随后被自己的补偿退订摘掉。
 *
 * <p>
 * 失败口径：publish/subscribe 的 Redis 异常只记日志并降级（唤醒可丢；非驱动方按 lastSeq 游标
 * 低频对账，客户端 {@code ?lastSeq} 重连仍是最终兜底）。容器自身带重连，Redis 恢复后订阅自动重建。
 */
@Slf4j
@Component
public class RedisFrameWakeBus implements FrameWakeBus {

    private final StringRedisTemplate redis;

    private final Map<String, PublishState> publishStates = new ConcurrentHashMap<>();

    private static final long PUBLISH_COALESCE_MILLIS = 10L;

    private static final int PUBLISH_MAX_ATTEMPTS = 3;

    private static final long PUBLISH_RETRY_FIRST_DELAY_MILLIS = 50L;

    private static final long PUBLISH_RETRY_SECOND_DELAY_MILLIS = 150L;

    private static final class PublishState {
        private long pendingSeq;
        private boolean terminal;
        private boolean running;
        private int attempts;
        private long retryAtMs;
        private long attemptedSeq;
    }

    private volatile RedisMessageListenerContainer container;

    /**
     * 同一容器的 add/remove/start/destroy 生命周期互斥锁：所有映射更新与底层订阅/退订同区执行。
     */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    /**
     * stop 已请求 destroy、等待当前锁持有者在 finally 解锁前收尾。
     */
    private volatile boolean destroyPending;

    /**
     * 唤醒容器与两个执行器共享的单调关闭预算（锁等待、destroy、两池关闭总预算 4s）。
     */
    private static final long SHUTDOWN_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(4L);

    /**
     * 唤醒派发的<b>有界</b>执行器。
     *
     * <p>为什么必须显式配置：Spring 缺省是 {@code SimpleAsyncTaskExecutor}（每条消息一个无界线程），
     * 一旦某个目标的 {@code onWake} 变慢（读归档 + 入队），线程数就随唤醒速率无界增长。这里改成
     * "有界线程 + 有界队列"；饱和时<b>调用线程内联执行</b>（C1：不丢订阅/取消通知，避免容器内部
     * future.join 永久等待），饱和次数用 {@link #dispatchSaturations()} 观测。
     */
    private final ThreadPoolExecutor dispatchExecutor;

    /**
     * 订阅/退订操作的独立有界执行器（T-07）。
     *
     * <p>{@link RedisMessageListenerContainer} 有<b>两个</b>执行器：{@code taskExecutor} 跑消息派发，
     * {@code subscriptionExecutor} 跑 subscribe/unsubscribe。<b>后者的缺省不是一个新的
     * {@code SimpleAsyncTaskExecutor}</b>：{@code RedisMessageListenerContainer#afterPropertiesSet}
     * 在未设置时执行 {@code subscriptionExecutor = taskExecutor}（spring-data-redis 3.5.11）。
     * 本类已把 {@code taskExecutor} 设成上面的派发池，所以"不设 {@code subscriptionExecutor}"
     * 的真实后果是<b>与派发共用同一个有界池</b>，而不是线程风暴。
     *
     * <p>仍然必须显式分开：订阅侧的任务不是派发，其中<b>订阅失败恢复</b>在容器里是一段
     * {@code Thread.sleep(recoveryInterval)}（缺省 5s；仅当执行器本身是
     * {@code ScheduledExecutorService} 才改为异步排期），而本类给的是普通有界池 ⇒ 每次恢复尝试
     * 会在订阅线程上睡满一个退避间隔。若与派发共池，这段睡眠会直接占住派发线程（core=2），
     * 把跨实例唤醒一起拖慢，重连风暴时更明显。因此这里给它一条<b>独立、有界</b>的时间线：
     * {@code core=1 / max=2 / queue=64}，与 Bean 同寿命，在 {@link #stop()} 里一起关闭；
     * 饱和时调用线程内联执行（不丢订阅操作，容器内部的等待不会悬挂）。
     */
    private final ThreadPoolExecutor subscriptionExecutor;

    /**
     * 唤醒派发执行器<b>饱和</b>次数（进程级；C1：饱和时改为调用线程内联执行，<b>不丢</b>订阅通知）。
     *
     * <p>静态计数便于从既有 {@code /api/ai/health} 的 SSE 段直接读出，无需注入本 bean。
     */
    private static final AtomicLong WAKE_DISPATCH_SATURATIONS = new AtomicLong();

    /**
     * 应用停机标志：置位后不再发布/订阅（容器与执行器已 destroy）。
     */
    private volatile boolean closed;

    /**
     * 唤醒派发线程数下限/上限与队列容量（显式有界；正常唤醒是毫秒级读档 + 入队）。
     */
    private static final int DISPATCH_CORE_THREADS = 2;

    private static final int DISPATCH_MAX_THREADS = 8;

    private static final int DISPATCH_QUEUE_CAPACITY = 1024;

    /**
     * 订阅操作执行器：core/max/queue（订阅任务极短，1–2 条线程足够；队列有界以免重连风暴堆积）。
     */
    private static final int SUBSCRIBE_CORE_THREADS = 1;

    private static final int SUBSCRIBE_MAX_THREADS = 2;

    private static final int SUBSCRIBE_QUEUE_CAPACITY = 64;

    /**
     * 唤醒派发饱和（内联执行）累计次数（诊断/健康指标）。
     */
    static long dispatchSaturations() {
        return WAKE_DISPATCH_SATURATIONS.get();
    }

    public RedisFrameWakeBus(StringRedisTemplate redis) {
        this.redis = redis;
        this.dispatchExecutor = new ThreadPoolExecutor(DISPATCH_CORE_THREADS, DISPATCH_MAX_THREADS, 60L,
                TimeUnit.SECONDS, new LinkedBlockingQueue<>(DISPATCH_QUEUE_CAPACITY), Executors.defaultThreadFactory(),
                (runnable, executor) -> {
                    WAKE_DISPATCH_SATURATIONS.incrementAndGet();
                    if (log.isDebugEnabled()) {
                        log.debug("frame wake dispatch executor saturated (threads {} / queue {}): running inline on caller (no notification lost)",
                                executor.getMaximumPoolSize(), executor.getQueue().size());
                    }
                    runnable.run();
                });
        this.dispatchExecutor.allowCoreThreadTimeOut(true);
        this.subscriptionExecutor = new ThreadPoolExecutor(SUBSCRIBE_CORE_THREADS, SUBSCRIBE_MAX_THREADS,
                60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(SUBSCRIBE_QUEUE_CAPACITY), Executors.defaultThreadFactory(),
                (runnable, executor) -> {
                    if (log.isDebugEnabled()) {
                        log.debug("frame wake subscription executor saturated (threads {} / queue {}): running inline on caller",
                                executor.getMaximumPoolSize(), executor.getQueue().size());
                    }
                    runnable.run();
                });
        this.subscriptionExecutor.allowCoreThreadTimeOut(true);
    }

    @Override
    public void publish(String runId, long upperBoundSeq, boolean terminal) {
        if (this.closed || upperBoundSeq <= 0L) {
            return;
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("frame wake publish skipped runId={} seq={} (no explicit tenant/user identity; never publishing a bare-run channel)",
                    runId, upperBoundSeq);
            return;
        }
        String channel = channel(identity, runId);
        while (true) {
            PublishState state = this.publishStates.computeIfAbsent(channel, ignored -> new PublishState());
            boolean submit = false;
            synchronized (state) {
                if (this.publishStates.get(channel) != state) {
                    continue;
                }
                state.pendingSeq = Math.max(state.pendingSeq, upperBoundSeq);
                state.terminal |= terminal;
                if (!state.running) {
                    state.running = true;
                    submit = true;
                }
                if (terminal) {
                    state.notifyAll();
                }
            }
            if (submit) {
                try {
                    this.dispatchExecutor.execute(() -> drainPublish(channel, state));
                } catch (RuntimeException ex) {
                    synchronized (state) {
                        state.running = false;
                        this.publishStates.remove(channel, state);
                    }
                    log.warn("frame wake coalesced publish not dispatched runId={} seq={}", runId, upperBoundSeq, ex);
                }
            }
            return;
        }
    }

    private void drainPublish(String channel, PublishState state) {
        try {
            while (true) {
                long seq = nextPublishSeq(channel, state);
                if (seq <= 0L) {
                    return;
                }
                if (isPublishedNow(channel, seq)) {
                    onPublishSuccess(state);
                    continue;
                }
                if (!canContinueAfterPublishFailure(channel, state, seq)) {
                    return;
                }
            }
        } catch (InterruptedException ex) {
            log.warn("frame wake publish drain interrupted", ex);
            Thread.currentThread().interrupt();
        } finally {
            synchronized (state) {
                if (state.running) {
                    state.running = false;
                    this.publishStates.remove(channel, state);
                }
            }
        }
    }

    private long nextPublishSeq(String channel, PublishState state) throws InterruptedException {
        synchronized (state) {
            while (true) {
                if (state.pendingSeq <= 0L) {
                    state.running = false;
                    this.publishStates.remove(channel, state);
                    return 0L;
                }
                if (!this.closed && !state.terminal) {
                    long waitMs = state.attempts == 0
                            ? PUBLISH_COALESCE_MILLIS
                            : state.retryAtMs - System.currentTimeMillis();
                    if (waitMs > 0L) {
                        state.wait(waitMs);
                    }
                }
                if (this.closed) {
                    state.pendingSeq = 0L;
                    resetAttemptState(state);
                    state.running = false;
                    this.publishStates.remove(channel, state);
                    return 0L;
                }
                long seq = state.pendingSeq;
                if (seq <= 0L) {
                    continue;
                }
                state.pendingSeq = 0L;
                state.terminal = false;
                if (state.attemptedSeq != seq) {
                    state.attemptedSeq = seq;
                    state.attempts = 0;
                    state.retryAtMs = 0L;
                }
                return seq;
            }
        }
    }

    private static void onPublishSuccess(PublishState state) {
        synchronized (state) {
            state.attempts = 0;
            state.retryAtMs = 0L;
            state.attemptedSeq = 0L;
        }
    }

    private boolean canContinueAfterPublishFailure(String channel, PublishState state, long seq) {
        synchronized (state) {
            state.attempts++;
            if (state.attempts >= PUBLISH_MAX_ATTEMPTS) {
                if (state.pendingSeq > seq) {
                    resetAttemptState(state);
                    return true;
                }
                if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "frame-wake-publish-exhausted")) {
                    log.warn("frame wake publish abandoned channel={} seq={} attempts={} (wake is best-effort; archive reconcile is authoritative) further occurrences may be suppressed", channel, seq, state.attempts);
                }
                state.pendingSeq = 0L;
                resetAttemptState(state);
                state.running = false;
                this.publishStates.remove(channel, state);
                return false;
            }
            if (state.pendingSeq > seq) {
                resetAttemptState(state);
                return true;
            }
            state.pendingSeq = seq;
            long delayMs = state.attempts == 1
                    ? PUBLISH_RETRY_FIRST_DELAY_MILLIS
                    : PUBLISH_RETRY_SECOND_DELAY_MILLIS;
            state.retryAtMs = System.currentTimeMillis() + delayMs;
            return true;
        }
    }

    private static void resetAttemptState(PublishState state) {
        state.attempts = 0;
        state.retryAtMs = 0L;
        state.attemptedSeq = 0L;
    }

    boolean isPublishedNow(String channel, long upperBoundSeq) {
        try {
            this.redis.convertAndSend(channel, Long.toString(upperBoundSeq));
            return true;
        } catch (Exception ex) {
            if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "frame-wake-publish")) {
                log.warn("frame wake publish failed channel={} seq={} (wake is best-effort; archive reconcile is authoritative) further occurrences may be suppressed", channel, upperBoundSeq, ex);
            }
            return false;
        }
    }

    @Override
    public Subscription subscribeHandle(String runId, long generation, LongConsumer onWake) {
        // 订阅侧的身份在这一刻固定（调用方是出帧/挂起路径，带着请求或恢复身份）；
        // 监听回调跑在 Redis 监听线程上，那里没有请求身份 ⇒ 回调内按这份身份 useContext。
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("frame wake subscribe skipped runId={} (no explicit tenant/user identity; never subscribing a bare-run channel)",
                    runId);
            return null;
        }
        String channel = channel(identity, runId);
        MessageListener listener = listenerFor(identity, onWake);
        if (!this.lifecycleLock.tryLock()) {
            log.debug("frame wake subscribe skipped runId={} (lifecycle busy; reattach retries)", runId);
            return null;
        }
        try {
            if (this.closed) {
                return null;
            }
            RedisMessageListenerContainer target = containerLocked();
            if (target == null || this.container != target) {
                return null;
            }
            if (!addListener(runId, channel, listener, target)) {
                return null;
            }
            return subscriptionHandle(runId, listener, target);
        } finally {
            destroyPendingLockedIfNeeded();
            this.lifecycleLock.unlock();
        }
    }

    private static MessageListener listenerFor(TenantUser identity, LongConsumer onWake) {
        return (Message message, byte[] pattern) -> {
            long upper = parseUpperBound(message == null ? null : message.getBody());
            try (RunContextScope.Scope ignored = RunContextScope.open(identity)) {
                onWake.accept(upper);
            }
        };
    }

    private boolean addListener(String runId, String channel, MessageListener listener,
                                RedisMessageListenerContainer target) {
        try {
            target.addMessageListener(listener, new ChannelTopic(channel));
            return !this.closed;
        } catch (Exception ex) {
            log.warn("frame wake subscribe failed runId={} (cross-instance wake unavailable; reattach replays)", runId, ex);
            return false;
        }
    }

    private Subscription subscriptionHandle(String runId, MessageListener listener,
                                            RedisMessageListenerContainer installedOn) {
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.get()) {
                return;
            }
            if (!this.lifecycleLock.tryLock()) {
                log.debug("frame wake unsubscribe skipped runId={} (lifecycle busy; handle retained for retry)", runId);
                return;
            }
            try {
                if (closed.get()) {
                    return;
                }
                if (this.closed || this.container != installedOn) {
                    return;
                }
                try {
                    installedOn.removeMessageListener(listener);
                    closed.set(true);
                } catch (Exception ex) {
                    log.warn("frame wake unsubscribe failed runId={}", runId, ex);
                }
            } finally {
                destroyPendingLockedIfNeeded();
                this.lifecycleLock.unlock();
            }
        };
    }

    /**
     * 唤醒频道名：{@code ai:wake:<tenantId>:<userId>:<runId>}。
     *
     * <p>身份必须显式给出：不存在 {@code ai:wake:<runId>} 的无身份频道（裸 runId 频道会与
     * 身份频道形成两套唤醒面，跨实例补帧静默缺席）。
     */
    public static String channel(TenantUser identity, String runId) {
        if (identity == null) {
            throw new IllegalArgumentException("frame wake channel requires explicit tenant/user identity");
        }
        return CHANNEL_PREFIX + identity.tenantId() + ":" + identity.userId() + ":" + runId;
    }

    /**
     * 持有生命周期锁时按需创建/启动容器；stop 置 closed 后不再新建。
     */
    private RedisMessageListenerContainer containerLocked() {
        if (this.closed) {
            return null;
        }
        if (this.container == null) {
            this.container = startContainer();
        }
        return this.closed ? null : this.container;
    }

    private RedisMessageListenerContainer startContainer() {
        RedisConnectionFactory factory = this.redis.getConnectionFactory();
        if (factory == null) {
            if (log.isDebugEnabled()) {
                log.debug("no Redis connection factory: frame wake runs without subscription (single-instance semantics unaffected)");
            }
            return null;
        }
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        try {
            container.setConnectionFactory(factory);
            // 唤醒派发显式有界（缺省 SimpleAsyncTaskExecutor 是无界线程）。
            container.setTaskExecutor(this.dispatchExecutor);
            // T-07：订阅/退订单独一条有界时间线 —— 容器缺省会直接把 subscriptionExecutor 指向
            // taskExecutor（即上面的派发池），订阅失败恢复里的 Thread.sleep(5s) 会占住派发线程。
            container.setSubscriptionExecutor(this.subscriptionExecutor);
            container.afterPropertiesSet();
            container.start();
            return container;
        } catch (Exception ex) {
            try {
                container.destroy();
            } catch (Exception closeEx) {
                ex.addSuppressed(closeEx);
            }
            log.warn("frame wake container start failed (cross-instance wake unavailable; reattach replays)", ex);
            return null;
        }
    }

    /**
     * 唤醒派发饱和（内联执行）的累计次数（诊断/断言用）。
     */
    long dispatchDrops() {
        return dispatchSaturations();
    }

    /**
     * <b>应用停机</b>：destroy 按需启动的订阅容器与两个有界执行器（派发、订阅）。
     *
     * <p>先原子置 closed/destroyPending 阻止新入口；在 4 秒单调总预算内争生命周期锁，
     * 获锁后在锁内 destroy 当前容器并清状态。预算内未获锁只 WARN 返回，禁止锁外 destroy；
     * 当前锁持有者在 finally 解锁前检查 destroyPending 并完成 destroy。
     */
    @PreDestroy
    void stop() {
        long deadline = System.nanoTime() + SHUTDOWN_BUDGET_NANOS;
        this.closed = true;
        this.destroyPending = true;
        for (PublishState state : this.publishStates.values()) {
            synchronized (state) {
                state.notifyAll();
            }
        }
        boolean locked = false;
        try {
            long waitNanos = remainingNanos(deadline);
            if (waitNanos > 0L && this.lifecycleLock.tryLock(waitNanos, TimeUnit.NANOSECONDS)) {
                locked = true;
                destroyPendingLockedIfNeeded();
            } else {
                log.warn("frame wake container close not completed; waiting for current lifecycle holder to finish cleanup");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("frame wake container close interrupted waiting for lifecycle lock", ex);
        } finally {
            if (locked) {
                this.lifecycleLock.unlock();
            }
        }
        try {
            try {
                shutdownBounded(this.subscriptionExecutor, "subscription", remainingNanos(deadline));
            } catch (Throwable ex) {
                log.warn("frame wake subscription close failed", ex);
            }
            try {
                shutdownBounded(this.dispatchExecutor, "dispatch", remainingNanos(deadline));
            } catch (Throwable ex) {
                log.warn("frame wake dispatch close failed", ex);
            }
        } finally {
            this.publishStates.clear();
        }
    }

    /**
     * 锁持有者在 finally 解锁前完成 stop 挂起的容器 destroy。
     */
    private void destroyPendingLockedIfNeeded() {
        if (!this.destroyPending) {
            return;
        }
        RedisMessageListenerContainer current = this.container;
        if (current == null) {
            this.destroyPending = false;
            return;
        }
        try {
            current.destroy();
            this.container = null;
            this.destroyPending = false;
        } catch (Throwable ex) {
            log.warn("frame wake container close failed", ex);
        }
    }

    private static long remainingNanos(long deadline) {
        return Math.max(0L, deadline - System.nanoTime());
    }

    /**
     * 有界停机：Guava 在剩余单调预算内先 {@code shutdown()}（不中断在飞任务），半预算未收尾才
     * {@code shutdownNow()} 并恢复中断标记；未终止记 WARN。
     */
    private static void shutdownBounded(ThreadPoolExecutor executor, String role, long remainingNanos) {
        if (executor == null) {
            return;
        }
        long budgetNanos = Math.max(0L, remainingNanos);
        boolean terminated = MoreExecutors.shutdownAndAwaitTermination(executor, budgetNanos, TimeUnit.NANOSECONDS);
        if (!terminated) {
            log.warn("Frame wake executor did not terminate within shutdown budget pool={} role={} budgetMs={}",
                    "frame-wake-" + role, role, TimeUnit.NANOSECONDS.toMillis(budgetNanos));
        }
    }

    private static long parseUpperBound(byte[] body) {
        if (ArrayUtils.isEmpty(body)) {
            return 0L;
        }
        try {
            return Long.parseLong(org.apache.commons.lang3.StringUtils.trim(StringUtils.newStringUtf8(body)));
        } catch (NumberFormatException ex) {
            log.warn("Ignoring malformed wake upper bound", ex);
            return 0L;
        }
    }

}
