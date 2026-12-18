package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.LocalRunKey;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.google.common.util.concurrent.MoreExecutors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <b>取消收尾的接管者</b>：把"已确认取消、但写权限这一拍不可确认"的收尾交棒给一个
 * <b>不被本轮驱动线程（Reactor 上游已 dispose）牵连</b>的执行体，由它<b>重新取租</b>后走
 * 既有的 {@link ResumeService#cancelConfirmed(String)}（→ {@code cancelParked} → 取消终态）。
 *
 * <h2>为什么需要独立执行体</h2>
 * 用户在首个 {@code FRONTEND} 工具刚收到请求帧时取消，
 * 取消从 {@code ConfirmGate#await} 的等待循环出来（该轮<b>没有</b> {@code approval_park}/
 * {@code tool_call_park}）。日志只证明一件事：<b>一次在飞的 Redis 命令被打断</b>
 * （{@code Redis command interrupted}，工具线程），它把 {@code LeaseService} 的
 * <b>整实例</b>健康位打假，而自证恢复探针有 1s 节流 —— 4ms 之后的驱动线程
 * {@code cancelTerminal} 因此必然读到 {@link LeaseService.LeaseAuthority#UNAVAILABLE}
 * 而被写门拒绝，终帧被同一判据丢弃；之后<b>没有任何执行体再试一次</b>
 * ⇒ 快照停在 SUSPENDED、前端没有终帧。
 *
 * <p><b>不要把它读成"Redis 故障"</b>：同一进程 7ms 前的另一轮刚打过
 * {@code 租约设施自证恢复（PING 成功）}。本类不假设 Redis 坏掉，也不改通用健康检查；
 * 只把"一次不可确认的拒写被当成最终结论"改成<b>有界重试的交棒</b>。
 *
 * <h2>红线（不允许被本类放宽）</h2>
 * <ul>
 * <li>只做取消收尾：入口 {@link ResumeService#cancelConfirmed(String)} 在取消事实不成立或
 *     不可见时<b>直接返回</b>（交回本类按未知重试），不读历史、不重建、<b>不发起模型/工具</b>；</li>
 * <li>租约在别的实例手里（{@code LEASE_HELD_ELSEWHERE}）⇒ 不抢、不覆盖，按 TTL 之后再试；</li>
 * <li>有界：次数沿用 {@code app.ai.park.max-dispatch-retries}；指数退避走
 *     {@code app.ai.park.dispatch-retry-delay}，租约在别处时走 {@code app.ai.lease.retry-delay}
 *     （缺省 35s ⇒ 15 次上限的实际窗口约 525s；有终态保护，这段窗口不会造成改写）。用尽只 ERROR 留痕；</li>
 * <li>同一 run 同时只有一次交棒在飞（{@link #inFlight}），避免重试风暴与双终帧。</li>
 * </ul>
 */
@Slf4j
@Component
@DependsOn("aiModelExecutorShutdownLifecycle")
public class CancelledRunFinalizer {

    /**
     * 取消收尾交棒的既有触发原因（日志/取证用；不参与判定）。
     */
    public static final String CAUSE_PERSIST_DENIED = "CANCEL_PERSIST_DENIED";

    /**
     * park 退出时写权限已不可确认（{@code ConfirmGate} 的交棒原因）。
     */
    public static final String CAUSE_PARK_EXIT = "PARK_CANCEL_UNWRITABLE";

    /**
     * {@code POST /api/ai/cancel/{runId}} 的交棒原因：取消旗标已写，但这一轮<b>不存在</b>进程内
     * 触发点（驱动线程已死/在别的实例）—— 必须由交棒执行体重新取租后走
     * {@link ResumeService#cancelConfirmed(String)} 收敛，不能只留一个旗标。
     */
    public static final String CAUSE_REQUEST = "REQUEST_CANCEL";

    /**
     * 延迟重试只负责排期；到点任务必须转投既有 aiResumeTrigger。
     */
    interface Scheduler {

        AutoCloseable schedule(Runnable task, Duration delay);

    }

    /**
     * 取消收尾的进程内互斥（按 runId 分条）。
     *
     * <p>为什么需要：交棒执行体与驱动线程可能同时收尾同一轮（交棒刚取到租，驱动线程的写门又恰好
     * 恢复）。判据必须是"读快照判终态"与"写终态"的<b>原子</b>组合，否则两边都读到 SUSPENDED
     * ⇒ 两条终帧。条带化（而不是 Map）避免"每 run 一个监视器"的常驻增长。
     */
    private static final int MONITOR_STRIPES = 64;

    /**
     * 回退重试调度器关闭时等待在飞重试收尾的上界（毫秒）。
     */
    private static final long RETRY_EXECUTOR_SHUTDOWN_MILLIS = 2_000L;

    private final Object[] finalizeMonitors = new Object[MONITOR_STRIPES];

    private final ObjectProvider<ResumeService> resumeServiceProvider;

    private final Executor executor;

    private final Scheduler scheduler;

    private final ScheduledExecutorService retryExecutor;

    private final boolean ownsRetryExecutor;

    private final AiProperties properties;

    /**
     * 在飞的交棒（同一 run 只允许一次；重试任务通过同一集合自我续命）。
     */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    /**
     * 已尝试次数（用尽即停，不无限重排）。
     */
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();

    /**
     * runId → 该 run 已登记的 {@link LocalRunKey} 集合（清理索引）。
     *
     * <p>终态收尾可能发生在<b>没有线程身份</b>的调度线程上，{@link #forget(String)} 不能靠当前身份
     * 重算 local key；索引让它可以只按 runId 精确清掉本轮所有交棒位。所有增删都在
     * {@link #cleanupLock} 内完成，避免 forget 与 handOff/重试互相留下残影。
     */
    private final Map<String, Set<String>> keysByRunId = new HashMap<>();

    private final Object cleanupLock = new Object();

    /**
     * 应用停机标志：置位后不再派发/重排（重试链随上下文关闭一起收敛）。
     */
    private volatile boolean closed;

    public CancelledRunFinalizer(ObjectProvider<ResumeService> resumeServiceProvider,
                                 @Qualifier("aiResumeTrigger") Executor executor, AiProperties properties) {
        this(resumeServiceProvider, executor, properties, null);
    }

    @Autowired
    public CancelledRunFinalizer(ObjectProvider<ResumeService> resumeServiceProvider,
                                 @Qualifier("aiResumeTrigger") Executor executor, AiProperties properties,
                                 @Qualifier("aiCancelFinalizeRetryScheduler") ScheduledExecutorService retryExecutor) {
        this.resumeServiceProvider = resumeServiceProvider;
        this.executor = executor;
        this.properties = properties;
        if (retryExecutor == null) {
            ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, Executors.defaultThreadFactory());
            pool.setKeepAliveTime(60L, TimeUnit.SECONDS);
            pool.allowCoreThreadTimeOut(true);
            pool.setRemoveOnCancelPolicy(true);
            pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
            this.retryExecutor = pool;
            this.ownsRetryExecutor = true;
        } else {
            this.retryExecutor = retryExecutor;
            this.ownsRetryExecutor = false;
        }
        this.scheduler = (task, delay) -> {
            long millis = delay == null ? 0L : Math.max(1L, delay.toMillis());
            var future = this.retryExecutor.schedule(task, millis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        };
        for (int i = 0; i < MONITOR_STRIPES; i++) {
            this.finalizeMonitors[i] = new Object();
        }
    }

    /**
     * <b>应用停机</b>：拒绝之后的新派发/重排；只关闭实例自管的回退调度器，容器 Bean 不重复销毁。
     * 取消事实仍在 Redis，下一次取消/续跑/启动扫描会重新触发。
     */
    @PreDestroy
    void shutdown() {
        this.closed = true;
        if (this.ownsRetryExecutor) {
            try {
                boolean terminated = MoreExecutors.shutdownAndAwaitTermination(this.retryExecutor,
                        RETRY_EXECUTOR_SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS);
                if (!terminated) {
                    log.warn("Cancel finalize retry executor did not terminate within shutdown budget "
                                    + "pool={} role={} budgetMs={}",
                            "cancel-finalize-retry", "retryExecutor", RETRY_EXECUTOR_SHUTDOWN_MILLIS);
                }
            } catch (Throwable ex) {
                log.warn("cancel finalize retry executor shutdown failed", ex);
            }
        }
        // 停机时被取消的重试任务不会再执行，必须在本地补偿释放去重位与重试计数，
        // 否则同一实例/后续重入会看到"永久 inFlight"。取消事实仍在 Redis，不会因此漏收尾。
        synchronized (this.cleanupLock) {
            this.inFlight.clear();
            this.attempts.clear();
            this.keysByRunId.clear();
        }
    }

    /**
     * 取消收尾的进程内互斥对象（<b>裸 runId 条带</b>，不是 LocalRunKey 条带）。
     *
     * <p>条带只承担"同 run 串行化"；跨身份同名 runId 落进同一条带只会损失并行度，不共享状态。
     * 真正的去重/归属键是 {@link LocalRunKey}（见 {@link #isHandedOff}）。
     */
    public Object finalizeMonitor(String runId) {
        int hash = ObjectUtils.hashCode(runId);
        return this.finalizeMonitors[(hash & 0x7fffffff) % MONITOR_STRIPES];
    }

    /**
     * 交棒一次取消收尾。
     *
     * <p>幂等/去重：同一<b>身份 + run</b> 已有交棒在飞时返回 {@code false}（不重复派发；正在飞的那次会
     * 自己决定"成功 / 重试 / 用尽"）。交棒本身不阻塞调用线程，也不读快照。
     *
     * <p>去重粒度为什么必须带身份：runId 只在<b>一轮</b>内唯一，两个租户各自生成同形 runId 是合法且
     * 必然的。按裸 runId 去重会让 B 的取消收尾被 A 的在飞任务<b>静默拒绝</b> —— B 的终帧与终态都没人落。
     *
     * @return 本次是否真的派发了一次
     */
    public boolean isHandedOff(String runId, String cause) {
        if (StringUtils.isBlank(runId) || this.closed) {
            return false;
        }
        // 身份只取调用线程的显式 tenant/user 作用域（没有就拒绝交棒），再拼本地键 —— 键必须与
        // 执行体、重试、终态清理用的那把完全一致。
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("cancel finalize handoff refused runId={}: no explicit tenant/user identity in handoff scope",
                    runId);
            return false;
        }
        String key = LocalRunKey.of(identity, runId);
        synchronized (this.cleanupLock) {
            if (!this.inFlight.add(key)) {
                if (log.isDebugEnabled()) {
                    log.debug("cancel finalize already in handoff, not dispatched again runId={} cause={}", runId, cause);
                }
                return false;
            }
            this.attempts.put(key, new AtomicInteger());
            this.keysByRunId.computeIfAbsent(runId, ignored -> new HashSet<>()).add(key);
        }
        submit(runId, key, cause, identity);
        return true;
    }

    private void submit(String runId, String key, String cause, TenantUser identity) {
        if (isAbsentAfterCleanup(runId, key)) {
            // 已被 forget（终态收尾）/停机清理：排队的重试任务不再执行，避免重新登记出残影。
            if (log.isDebugEnabled()) {
                log.debug("cancel finalize handoff skipped (already forgotten) runId={} cause={}", runId, cause);
            }
            return;
        }
        registerKey(runId, key);
        if (this.closed) {
            // 停机中：不再向（可能已关闭的）触发池派发；交棒位立刻释放，取消事实仍留在 Redis。
            finish(runId, key);
            if (log.isDebugEnabled()) {
                log.debug("cancel finalize handoff skipped (app shutting down) runId={} cause={}", runId, cause);
            }
            return;
        }
        try {
            this.executor.execute(() -> attempt(runId, key, cause, identity));
        } catch (RejectedExecutionException ex) {
            // 触发池饱和：交棒动作本身很短，排一次重试即可 —— 但同样受 maxDispatchRetries 约束，
            // 池满时不会无界重排。
            log.warn("cancel finalize handoff not dispatched (trigger pool saturated) runId={}", runId, ex);
            rescheduleOrGiveUp(runId, key, cause, false, identity);
        } catch (RuntimeException ex) {
            log.warn("cancel finalize handoff dispatch failed runId={}", runId, ex);
            rescheduleOrGiveUp(runId, key, cause, false, identity);
        } catch (Error ex) {
            // 派发阶段就抛 Error（执行器实现异常/OOM）：交棒位必须释放，否则后续交棒永久被去重拒绝。
            finish(runId, key);
            throw ex;
        }
    }

    /**
     * 轮终态的进程内清理：释放本 run 的交棒位与已尝试次数。
     *
     * <p>为什么要显式接口：交棒去重（{@link #inFlight}）与重试预算（{@link #attempts}）都是
     * <b>进程内</b>状态，交棒成功后不会自行消失 —— 终态之后若不清，同一进程里既留着一个
     * 永不释放的去重位（下一次同 runId 交棒被静默拒绝），也留着一条无用的计数。
     *
     * <p><b>幂等且不改变取消语义</b>：未交棒过 / 已清理 / {@code runId=null} 都不报错；
     * 只清这两个进程内表与 runId 索引，<b>不碰</b>租约（{@code LeaseService} 的 ended/epoch）、帧册、快照与
     * {@code ai:cancel:{<tenantId>:<userId>:run:<runId>}} 取消事实 —— 清理不等于宣告完成，也不会触发任何交棒或驱动。
     *
     * <p><b>不要求线程身份</b>：终态可能由无身份的调度线程收尾；本方法只按 runId 查本地索引，
     * 不需要重算 {@link LocalRunKey}、不读快照、不伪造默认租户。索引里的每一项都由
     * {@link #isHandedOff}/{@link #submit} 登记，{@link #finish(String, String)} 移除。
     *
     * <p><b>Error 路径也覆盖</b>：{@link #attempt} 在执行体抛 {@link Error} 时会先 {@code finish} 再
     * 上抛；本方法则是终态收尾方的兜底入口（终态写成功/失败后都可调用）。
     */
    public void forget(String runId) {
        if (StringUtils.isBlank(runId)) {
            return;
        }
        synchronized (this.cleanupLock) {
            Set<String> keys = this.keysByRunId.remove(runId);
            if (keys == null) {
                return;
            }
            for (String key : keys) {
                this.inFlight.remove(key);
                this.attempts.remove(key);
            }
        }
    }

    private void attempt(String runId, String key, String cause, TenantUser identity) {
        if (isAbsentAfterCleanup(runId, key)) {
            return;
        }
        try {
            runAttempt(runId, key, cause, identity);
        } catch (Error ex) {
            // Error（OOM/断言失败等）若不释放交棒位，该 run 会永久 inFlight：后续交棒全被静默拒绝，
            // 重试链也无人重启。先清进程内状态再把 Error 原样上抛（不吞、不改写语义）。
            finish(runId, key);
            throw ex;
        }
    }

    private void runAttempt(String runId, String key, String cause, TenantUser identity) {
        ResumeService service = this.resumeServiceProvider == null ? null
                : this.resumeServiceProvider.getIfAvailable();
        if (service == null) {
            log.info("cancel finalize handoff abandoned runId={} (no resume service: degraded wiring without AI keys)", runId);
            finish(runId, key);
            return;
        }
        ResumeService.CancelFinalize outcome;
        try {
            // 身份 = 交棒时刻从显式作用域抓到的 tenant/user（随任务携带），不在执行线程上读快照猜归属。
            try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
                outcome = service.cancelConfirmed(runId);
            }
        } catch (RuntimeException ex) {
            log.warn("cancel finalize handoff execution failed runId={} cause={}", runId, cause, ex);
            rescheduleOrGiveUp(runId, key, cause, false, identity);
            return;
        }
        if (outcome == null) {
            rescheduleOrGiveUp(runId, key, cause, false, identity);
            return;
        }
        switch (outcome) {
            case FINALIZED, ALREADY_TERMINAL, NO_RUN -> {
                log.info("cancel finalize handoff completed runId={} outcome={} cause={}", runId, outcome, cause);
                finish(runId, key);
            }
            // 租约在别的实例手里：不抢、不覆盖；按租约 TTL 之后再确认一次（holder 死了也能接管）。
            case LEASE_HELD_ELSEWHERE -> rescheduleOrGiveUp(runId, key, cause, true, identity);
            // 其余结局都表示"这拍没落定"：有界重试，绝不宣告完成，也不驱动。
            default -> rescheduleOrGiveUp(runId, key, cause, false, identity);
        }
    }

    private void rescheduleOrGiveUp(String runId, String key, String cause, boolean leaseHeldElsewhere,
                                    TenantUser identity) {
        if (isAbsentAfterCleanup(runId, key)) {
            // forget 已按 runId 清掉本轮交棒位：不再排重试，也不重新登记索引。
            return;
        }
        int attempt = nextAttempt(runId, key);
        if (attempt < 0) {
            return;
        }
        int max = this.properties.getPark().getMaxDispatchRetries();
        if (max <= 0 || attempt > max) {
            finish(runId, key);
            log.error("cancel finalize not settled after {} handoffs runId={} cause={} (cancel "
                    + "fact still in ai:cancel key; next cancel/resume/startup scan retriggers)", max, runId, cause);
            return;
        }
        reschedule(runId, key, cause, leaseHeldElsewhere ? leaseRetryDelay() : delayFor(attempt), identity);
    }

    private void reschedule(String runId, String key, String cause, Duration delay, TenantUser identity) {
        if (isAbsentAfterCleanup(runId, key)) {
            return;
        }
        if (this.closed) {
            // 停机中：重试链在这里收敛（不重排、不留去重位；取消事实仍在 Redis，下次入口重新触发）。
            finish(runId, key);
            if (log.isDebugEnabled()) {
                log.debug("cancel finalize retry skipped (app shutting down) runId={} cause={}", runId, cause);
            }
            return;
        }
        try {
            this.scheduler.schedule(() -> submit(runId, key, cause, identity), delay);
        } catch (RuntimeException ex) {
            finish(runId, key);
            log.warn("cancel finalize retry not scheduled runId={}", runId, ex);
        } catch (Error ex) {
            finish(runId, key);
            throw ex;
        }
    }

    /**
     * handOff/submit 登记 runId → local key 索引（只登记仍持有交棒位的 key）。
     */
    private void registerKey(String runId, String key) {
        synchronized (this.cleanupLock) {
            if (this.inFlight.contains(key)) {
                this.keysByRunId.computeIfAbsent(runId, ignored -> new HashSet<>()).add(key);
            }
        }
    }

    /**
     * 释放一个交棒位，并同步从 runId 索引移除（缺项/空集合一并收敛）。
     */
    private void finish(String runId, String key) {
        synchronized (this.cleanupLock) {
            finishLocked(runId, key);
        }
    }

    /**
     * 交棒位已不存在时原子地清理索引并返回 true；仍存在返回 false。
     *
     * <p>与 handOff 的"加入"共用 {@link #cleanupLock}：要么 handOff 先加入（本方法看到在位，
     * 不清），要么本方法先清掉（handOff 随后加入的是新一代交棒，不受影响），避免晚到的旧任务
     * 把同名新交棒误清。
     */
    private boolean isAbsentAfterCleanup(String runId, String key) {
        synchronized (this.cleanupLock) {
            if (this.inFlight.contains(key)) {
                return false;
            }
            finishLocked(runId, key);
            return true;
        }
    }

    private void finishLocked(String runId, String key) {
        this.inFlight.remove(key);
        this.attempts.remove(key);
        Set<String> keys = this.keysByRunId.get(runId);
        if (keys != null) {
            keys.remove(key);
            if (keys.isEmpty()) {
                this.keysByRunId.remove(runId);
            }
        }
    }

    private int nextAttempt(String runId, String key) {
        synchronized (this.cleanupLock) {
            if (!this.inFlight.contains(key)) {
                finishLocked(runId, key);
                return -1;
            }
            AtomicInteger counter = this.attempts.get(key);
            if (counter == null) {
                finishLocked(runId, key);
                return -1;
            }
            return counter.incrementAndGet();
        }
    }

    /**
     * 与续跑派发同一套指数退避（{@code app.ai.park.dispatch-retry-delay/max-delay}，算式见
     * {@link DispatchRetryBackoff}）。
     *
     * <p>0/负值不归默认：沿用引入工具类之前的 1ms 下限（{@code DispatchRetryBackoff} 对
     * {@code base}/{@code cap} 都只做 {@code Math.max(1, …)}，首档仍取 base 本身）；
     * 只有 null 才取缺省 2s/30s。
     */
    private Duration delayFor(int attempt) {
        Duration base = this.properties.getPark().getDispatchRetryDelay();
        Duration cap = this.properties.getPark().getDispatchRetryMaxDelay();
        if (base == null) {
            base = Duration.ofSeconds(2);
        }
        if (cap == null) {
            cap = Duration.ofSeconds(30);
        }
        return DispatchRetryBackoff.delay(attempt, base, cap);
    }

    /**
     * 租约在别处时的重试间隔 = 租约 TTL + 余量（与 {@code ConfirmGate#scheduleLeaseRetry} 同口径）。
     */
    private Duration leaseRetryDelay() {
        return this.properties.getLease().getRetryDelay();
    }

}
