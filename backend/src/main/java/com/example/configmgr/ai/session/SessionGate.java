package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.google.common.util.concurrent.MoreExecutors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 同 sessionId 单值门（会话串行化）。
 *
 * <h2>语义</h2>
 * 一个会话同时只允许一轮在跑：第二轮请求被拒（<b>409</b>，与挂起池饱和的 503
 * {@code SUSPEND_POOL_SATURATED} 语义区分），且响应必须携带<b>进行中那一轮的 runId</b> ——
 * 前端据此改用 {@code GET /api/ai/events/{runId}} 重挂（解决
 * "刷新不丢"与 409 之间的死锁）。
 *
 * <h2>两道锁</h2>
 * <ul>
 * <li><b>进程内单值门</b>（{@link ConcurrentHashMap}）：恒定生效，是降级形态的本体；</li>
 * <li><b>Redis 锁</b>{@code ai:session:lock:<sessionId>}：跨实例串行化，带 <b>watchdog 续期</b>
 * （每 {@code app.ai.session.lock.watchdog} 续一次 {@code app.ai.session.lock.ttl}），
 * 轮终态<b>主动释放</b>（只删自己的锁）。</li>
 * </ul>
 *
 * <h2>锁归属 = 每次 acquire 的 token</h2>
 * 只按 runId 判归属不够：park 后由 {@code ResumeService} 用<b>同一个 runId</b> 重新取门，
 * 而首轮任务那条迟到的 {@code finally} 会把新持有者的锁删掉、并 cancel 新持有者的 watchdog ⇒
 * 恢复执行在"无锁"状态下跑到终态，同会话可并发第二轮。因此：
 * <ul>
 * <li>每次 {@link #acquire(String, String, String)} 带一个 token，锁值为 {@code runId|token}
 * （{@code token == runId} 时退化为裸 runId，首轮/旧调用点行为不变）；</li>
 * <li>{@link #release(String, String, String)} 按 token <b>精确匹配</b>；旧 token 的迟到释放是 no-op；</li>
 * <li>同一 runId 用新 token 取门 = <b>接管</b>（park 后续跑重新取门），锁值换成新 token；</li>
 * <li>watchdog 续期<b>在脚本内同值校验</b>：锁已换主就停续期（不再替别人的锁续命）。</li>
 * </ul>
 * 判死路径（{@code AiController} 已确认进程内无订阅者）用 {@link #releaseDeadHeld(String, String)}
 * 按 runId 强释放：此时该轮已不可能再推进，无需（也无法）持有原 token。
 *
 * <h2>检查与写入必须是同一条单键 Lua（原子）</h2>
 * 只做"GET 比较 → 再写"是不够的：两个动作之间锁可能换主，于是释放会 DEL 掉别人的锁、
 * 续期会给别人续命、同 run 接管会用 plain SET 覆盖别人的锁。<b>本类所有写路径</b>
 * （取门/同 run 接管、续期、释放、强释放）都收敛到 {@code redis.execute(script, [lockKey], ...)}：
 * <ul>
 * <li><b>KEYS 恰好一个</b>（Cluster 单槽；一条 EVAL 只碰一个键）；</li>
 * <li>脚本内比对锁值后才写；比对不过返回 0，<b>永不</b>退回裸 SET/DEL/EXPIRE；</li>
 * <li>强释放只匹配该 runId（{@code runId} 或 {@code runId|*}），不匹配别的轮；</li>
 * <li>Redis 异常或结果不可知（{@code null}）⇒ 视为<b>未成功</b>：不写兜底、不宣称为
 * "已取门/已接管/已续期"（续期异常直接抛给 watchdog 按降级处理）。</li>
 * </ul>
 *
 * <h2>共享锁不可确认时失败关闭</h2>
 * 已配置 Redis 的取门/接管结果不可知时抛出 {@code AiStateUnavailableException}，由消费者映射为
 * 503/{@code AI_REDIS_UNAVAILABLE}；不得以进程内单值门冒充跨实例互斥继续。确定被他主占用仍返回 409。
 *
 * <h2>降级必须"事后也可见"</h2>
 * 两条曾经只在日志里说一句的路子现在已经收口：
 * <ul>
 * <li><b>续期失败</b>（脚本返回 0 或异常）⇒ 置 holder 的 {@code degraded} 并累加
 * {@link #lockLost()}：跨实例互斥已失效，后续 409 的 {@code degraded} 字段会把事实带给调用方，
 * 不再"日志里说一句、对外一切如常"；</li>
 * <li><b>诊断 GET 失败</b> ⇒ 持有者<b>不可知</b>（{@link Busy#unknown()}，{@code runId = null}），
 * <b>绝不</b>回退成调用方自己的 runId —— 否则续跑方会把"没取到门"读成"取到了"，
 * 在没有跨实例会话门的情况下与另一实例并发。</li>
 * </ul>
 *
 * <h2>身份隔离</h2>
 * 锁键 = {@code ai:session:lock:<tenantId>:<userId>:<sessionId>}（{@link TenantKeyScope}）：
 * 跨租户/跨用户即使 sessionId 相同，也<b>不是同一把锁</b>（不互斥、不互相强释放、不互相诊断）。
 * 进程内单值门按同一把锁键分桶，键形变了桶也就分开了。
 * 身份缺失时拼键直接失败：不存在不含身份段的会话锁。
 *
 * <h2>watchdog 必须按记录恢复身份</h2>
 * 续期跑在 {@code ai-session-lock-watchdog} 单线程上，<b>没有请求身份</b>。看门狗在调度时
 * 记录了这次持有属于哪个身份，每次续期都用 {@link RequestContextUtils#useContext} 恢复它再算锁键 ——
 * 否则续期会算到别的身份 / 无身份键上（续不上 ⇒ 误判丢锁 / 给别人续命）。
 *
 * <h2>释放与清扫也不得因"当拍身份"漏收</h2>
 * <ul>
 * <li><b>释放</b>：终态 {@code finally} 可能跑在带<b>别身份</b>上下文的线程上。直接身份桶没命中时
 * 一律按<b>完整持有记录</b>（sessionId + runId + token + 记录里的身份，且只有唯一命中）定位 holder，
 * 并落在<b>持有者自己的</b>锁键上释放 —— 既不永久残留，也不跨身份误放（见 {@link #release}）；</li>
 * <li><b>过期清扫</b>：进程内记录没有 Redis TTL，任何一条"取门后没走到释放"、且 watchdog 已停
 * （丢锁自停 / 取门降级从未启动）的路径都会把会话永久钉在 409。每次 {@link #acquire} 入口先做一次
 * 有界清扫，同会话冲突即将 409 时再做一次；只清"过期、watchdog 已停、且已不再持锁"的残留，
 * <b>仍活跃的持有不会被清</b>（见 {@link #sweepExpiredHolders(long)}）。仍被 watchdog 续期的
 * 僵尸轮由判死路径（{@code AiController} 的 isDeadRound → {@link #releaseDeadHeld}）收口，
 * 不在本清扫的判定面。</li>
 * </ul>
 */
@Slf4j
@Component
public class SessionGate {

    public static final String LOCK_PREFIX = "ai:session:lock:";

    /**
     * 锁键（<b>带当前身份</b>）：{@code ai:session:lock:<t>:<u>:<sessionId>}；
     * 无身份上下文 = 失败。
     */
    static String gateKey(String sessionId) {
        return TenantKeyScope.scoped(LOCK_PREFIX, sessionId);
    }

    /**
     * 锁键（显式身份；诊断/用例用）。
     */
    static String gateKey(String sessionId, long tenantId, long userId) {
        return TenantKeyScope.scoped(LOCK_PREFIX, tenantId, userId, sessionId);
    }

    /**
     * 取门 / 同 run 接管（单键原子）。
     *
     * <p>KEYS[1] = 锁键；ARGV[1] = 新值（{@code runId|token}）；ARGV[2] = TTL(ms)；ARGV[3] = runId。
     * 键不存在 ⇒ 取门；当前值就是本 run（{@code runId} 或 {@code runId|*}）⇒ 接管并换新 token；
     * 其余（别的轮持有）⇒ 返回 0，<b>不写</b>。
     */
    private static final RedisScript<Long> ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_LOCK_ACQUIRE
            local current = redis.call('GET', KEYS[1])
            if not current then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
              return 1
            end
            if current == ARGV[3] then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
              return 1
            end
            if string.sub(current, 1, string.len(ARGV[3]) + 1) == ARGV[3] .. '|' then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
              return 1
            end
            return 0
            """, Long.class);

    /**
     * 续期（单键原子）：只有锁值<b>恰好</b>是自己的那个值才 PEXPIRE。
     *
     * <p>KEYS[1] = 锁键；ARGV[1] = 期望值；ARGV[2] = TTL(ms)。返回 1 = 续到了自己的锁，0 = 键不存在/已换主。
     */
    private static final RedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_LOCK_RENEW
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);

    /**
     * 释放（单键原子）：只有锁值<b>恰好</b>是自己的那个值才 DEL。
     *
     * <p>KEYS[1] = 锁键；ARGV[1] = 期望值（精确含 token）。
     */
    private static final RedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_LOCK_RELEASE
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /**
     * 判死强释放（单键原子）：只按 runId 匹配（{@code runId} 或 {@code runId|*}），
     * 别的轮持有的锁一律不动。
     *
     * <p>KEYS[1] = 锁键；ARGV[1] = runId。
     */
    private static final RedisScript<Long> RELEASE_DEAD_SCRIPT = new DefaultRedisScript<>("""
            -- SESSION_LOCK_RELEASE_DEAD
            local current = redis.call('GET', KEYS[1])
            if not current then
              return 0
            end
            if current == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            if string.sub(current, 1, string.len(ARGV[1]) + 1) == ARGV[1] .. '|' then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /**
     * 看门狗调度器的有限停机等待上限（秒；超时后强制 {@code shutdownNow}）。
     */
    private static final long WATCHDOG_SHUTDOWN_WAIT_SECONDS = 2L;

    /**
     * 单次过期清扫最多检查的 holder 数（有界清理：取门路径不会因残留过多而线性变慢）。
     */
    private static final int MAX_SWEEP_INSPECTIONS = 64;

    /**
     * 单次过期清扫最多移除的 holder 数。
     *
     * <p>其余残留留待后续取门再清。
     */
    private static final int MAX_SWEEP_REMOVALS = 16;

    private final StringRedisTemplate redis;

    private final AiProperties.Session.Lock lockProperties;

    private final Map<String, Holder> inProcess = new ConcurrentHashMap<>();

    /**
     * 看门狗线程（平台线程：仅做续期，无业务阻塞；虚拟线程不适用）。
     */
    private final ScheduledExecutorService watchdog;

    private final AtomicLong renewals = new AtomicLong();

    /**
     * 取门、续期或释放不可确认的累计次数 —— 共享锁故障的可观测面。
     *
     * <p>对外接线在 {@code AiController} 的 {@code /api/ai/health}
     * （{@code sessionLockLost} / {@code sessionLockDegraded} 两个 additive 键；后者 =
     * 本计数 &gt; 0 <b>或</b> {@link #degradedSessions()} &gt; 0）。
     */
    private final AtomicLong lockLost = new AtomicLong();

    /**
     * 时钟（过期清扫判据用；单测注入可控时钟，生产 = 系统时钟）。
     */
    private final LongSupplier clock;

    @Autowired
    public SessionGate(StringRedisTemplate redis, AiProperties properties) {
        this(redis, properties, System::currentTimeMillis);
    }

    /**
     * 单测装配：可控时钟（过期清扫需要确定性地跨过一个 TTL）。
     */
    SessionGate(StringRedisTemplate redis, AiProperties properties, LongSupplier clock) {
        this.redis = redis;
        this.lockProperties = properties.getSession().getLock();
        this.clock = clock;
        CustomizableThreadFactory watchdogThreads = new CustomizableThreadFactory("ai-session-lock-watchdog");
        watchdogThreads.setDaemon(true);
        this.watchdog = new ScheduledThreadPoolExecutor(1, watchdogThreads);
    }

    /**
     * <b>应用停机</b>：停掉全部续期看门狗与看门狗线程（幂等）。
     *
     * <p>为什么必须显式关：{@code ai-session-lock-watchdog} 是每实例一条守护线程，且每个 holder 上
     * 还挂着周期任务。守护线程不阻止 JVM 退出，但多 Spring Context / 嵌入式部署下旧上下文的任务会
     * 继续对 Redis 续期（引用旧锁键/旧 holder）——停机后它没有任何归属者可取消。这里只停调度，
     * <b>不主动释放 Redis 锁</b>：锁按 TTL 自然到期，进程死亡/停机都不改变跨实例互斥语义。
     *
     * <p>每个 holder 的取消 RuntimeException/Error 独立记录 WARN，不阻断其他 holder；调度器关闭放在
     * 保证执行的 {@code finally} 中，由 Guava 在固定总预算内优雅停止、必要时强停并恢复中断标记，
     * 未终止记 WARN。聚合异常以首个为主、后续 {@code addSuppressed}，全部释放完成后按原类型抛出。
     */
    @PreDestroy
    void shutdown() {
        Throwable failure = null;
        try {
            for (Holder holder : List.copyOf(this.inProcess.values())) {
                try {
                    cancelWatchdog(holder);
                } catch (Throwable e) {
                    log.warn("Session gate watchdog cancel failed sessionId={} runId={}", holder.sessionId,
                            holder.runId, e);
                    failure = accumulate(failure, e);
                }
            }
        } finally {
            try {
                shutdownWatchdog();
            } catch (Throwable e) {
                log.warn("Session gate watchdog scheduler shutdown failed", e);
                failure = accumulate(failure, e);
            }
        }
        rethrow(failure);
    }

    private static Throwable accumulate(Throwable primary, Throwable next) {
        if (primary == null) {
            return next;
        }
        if (primary != next) {
            primary.addSuppressed(next);
        }
        return primary;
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
        throw new IllegalStateException("Session gate shutdown failed", failure);
    }

    /**
     * 优雅停止看门狗调度器：Guava 在 2 秒总预算内先 shutdown、必要时强停并恢复中断标记；未终止记 WARN。
     */
    private void shutdownWatchdog() {
        boolean terminated = MoreExecutors.shutdownAndAwaitTermination(this.watchdog,
                WATCHDOG_SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS);
        if (!terminated) {
            log.warn("Session gate watchdog scheduler did not terminate within shutdown budget "
                            + "pool={} role={} budgetMs={}",
                    "ai-session-lock-watchdog", "watchdog",
                    TimeUnit.SECONDS.toMillis(WATCHDOG_SHUTDOWN_WAIT_SECONDS));
        }
    }

    /**
     * 占用会话门（首轮/旧调用点：token = runId）。
     *
     * @return {@code null} = 取到门（可以开跑）；非 null = 已有一轮在跑，值里带进行中的 runId
     */
    public Busy acquire(String sessionId, String runId) {
        return acquire(sessionId, runId, runId);
    }

    /**
     * 占用会话门，并声明本次持有的 token。
     *
     * <p>同一 runId 用新 token 再取门 = 接管（park 后 ResumeService 重新取门），锁值与
     * watchdog 的期望值都换成新 token；不同 runId 仍然互斥。
     *
     * <p><b>取门与接管是同一条脚本</b>（{@link #ACQUIRE_SCRIPT}）：脚本内比对后才写，因此
     * "检查通过、写入已换主"的窗口不存在。三种结局：
     * <ul>
     * <li>脚本返回 1 ⇒ 已持有（取门或同 run 接管），换 token 并重启 watchdog，
     * 并<b>清掉此前的 {@code degraded}</b>（锁已由脚本确认 ⇒ 跨实例互斥已恢复，不得继续对外声称降级）；</li>
     * <li>脚本返回 0 ⇒ <b>另一轮持有</b>：按对方 runId 返回 {@link Busy}，
     * <b>不改</b>自己的 holder token、也不宣称接管成功（重入路径下 holder 仍是本轮的）；</li>
     * <li>异常 / 结果不可知 ⇒ 抛 {@code AiStateUnavailableException}，不写兜底、不允许本地门放行。</li>
     * </ul>
     *
     * <p><b>防永久 409</b>：进程内门已被一轮占着且 runId 不同时，先按 {@link #sweepExpiredHolders(long)}
     * 清一次"过期、watchdog 已停、且已不再持锁"的残留，再重试一次占位 —— 泄漏的 holder 因此最多
     * 多钉一个 TTL；仍活跃的持有不受影响。
     *
     * @return {@code null} = 取到门（含同轮接管）；非 null = 另一轮在跑
     */
    public Busy acquire(String sessionId, String runId, String token) {
        String gateKey = gateKey(sessionId);
        Holder candidate = new Holder(sessionId, gateKey, RequestContextUtils.require(), runId, token);
        // 有界清扫：只清"过期、watchdog 已停、且已不持锁"的本地残留；活跃持有与其他实例的 Redis 锁
        // 均不受影响（只读校验，不改 TTL、不删别人的键）。无新增线程/调度。
        long now = nowMs();
        sweepExpiredHolders(now);
        candidate.acquiredAtMs = now;
        Holder previous = this.inProcess.putIfAbsent(gateKey, candidate);
        if (previous != null && !previous.runId.equals(runId)) {
            // 防永久 409 的兜底：这一拍就要拒绝，先把"已过期且不再持锁"的残留清掉再试一次。
            // 仍持有 Redis 锁的活跃门不会被清（见 sweepExpiredHolders），因此单值门语义不变。
            if (sweepExpiredHolders(nowMs()) > 0) {
                previous = this.inProcess.putIfAbsent(gateKey, candidate);
            }
        }
        if (previous != null) {
            if (!previous.runId.equals(runId)) {
                return new Busy(previous.runId, previous.degraded);
            }
            // 重入（同一轮再次 acquire，例如"首轮 park 后由 ResumeService 重新取门"）
            Boolean taken = takeLock(gateKey, runId, token);
            if (BooleanUtils.isTrue(taken)) {
                previous.token = token;
                previous.lockValue = encode(runId, token);
                previous.lastConfirmedAtMs = nowMs();
                // 脚本确认了这次持有：此前因降级/续期失败置上的 degraded 必须清掉 ——
                // 否则跨实例互斥明明已恢复，409 的 degraded 与健康面却一直声称降级。
                previous.degraded = false;
                startWatchdog(gateKey, runId, previous.lockValue, previous);
                return null;
            }
            if (BooleanUtils.isFalse(taken)) {
                // 锁已被另一轮拿走（park 期间锁到期后别人接管）：不覆盖、不续看门狗，
                // holder 保持原 token（本轮进程内仍是它的门），对外如实报"另一轮在跑"
                return busyHeldByAnother(gateKey, sessionId);
            }
            // 结果不可知：保留上一次确认的 token/lockValue，由既有持有者收尾；本次接管不得继续。
            previous.degraded = true;
            this.lockLost.incrementAndGet();
            throw new AiStateUnavailableException("Session gate takeover could not be confirmed sessionId=" + sessionId
                    + " runId=" + runId);
        }

        Boolean taken = takeLock(gateKey, runId, token);
        if (BooleanUtils.isTrue(taken)) {
            candidate.lockValue = encode(runId, token);
            candidate.lastConfirmedAtMs = nowMs();
            startWatchdog(gateKey, runId, candidate.lockValue, candidate);
            return null;
        }
        if (BooleanUtils.isFalse(taken)) {
            // 另一实例持有：让出进程内门，按对方 runId 拒绝（读不到持有者 ⇒ unknown，不回退成自己）
            this.inProcess.remove(gateKey, candidate);
            return busyHeldByAnother(gateKey, sessionId);
        }
        // 已配置共享锁但结局不可知：移除本地候选，调用方映射为 503/AI_REDIS_UNAVAILABLE。
        this.inProcess.remove(gateKey, candidate);
        this.lockLost.incrementAndGet();
        throw new AiStateUnavailableException("Session gate acquisition could not be confirmed sessionId=" + sessionId
                + " runId=" + runId);
    }

    /**
     * 原子取门/同 run 接管。
     *
     * @return {@code TRUE} = 脚本确认本 run 现在持有；{@code FALSE} = 另一轮持有；
     * {@code null} = Redis 异常或结果不可知（<b>不得</b>当成功）
     */
    private Boolean takeLock(String gateKey, String runId, String token) {
        return runLockScript(gateKey, ACQUIRE_SCRIPT, "acquire/takeover", encode(runId, token), ttlMs(), runId);
    }

    /**
     * 轮终态主动释放（token = runId）。
     */
    public void release(String sessionId, String runId) {
        release(sessionId, runId, runId);
    }

    /**
     * 轮终态主动释放：只释放<b>自己这个 token</b> 持有的那一轮。
     *
     * <p>旧 token 的迟到 finally 对新持有者是 no-op —— 不会删掉续跑方的锁、
     * 也不会 cancel 对方刚起的 watchdog。Redis 侧是单键脚本
     * （{@link #RELEASE_SCRIPT}：锁值<b>精确等于</b>要释放的那个值才 DEL），因此
     * "GET 时还是自己的、DEL 时已被换主"的窗口不存在。
     *
     * <p>要释放的值取<b>本 holder 上一次确认过的锁值</b>（{@code lockValue}）：降级/结果不可知
     * 之后锁里可能仍是上一个 token 的值，而调用方手里已经是新 token —— 仍按真值释放，
     * 且脚本会验证它确实属于本轮。没有匹配的 holder（跨线程/进程收尾）时按协议值
     * {@code runId|token} 释放，同样由脚本精确验证。
     *
     * <p><b>当拍身份与 acquire 身份不一致时也必须收得回</b>：轮终态的 {@code finally}
     * 可能跑在带着<b>别身份</b>上下文的线程上（异步收尾/池化线程），按当拍身份算键会找不到 holder；
     * 只有"无身份"线程才按记录兜底时，holder 与其 watchdog 永久留在进程内表（锁被一直续期、
     * 之后同会话永远 409）。现在直接桶没命中就一律按<b>完整持有记录</b>（sessionId + runId + token
     * + 记录里的身份，见 {@link #findHolder}）唯一定位，并落在<b>持有者自己的</b>锁键上释放。
     *
     * @return 是否得到可确认的释放结局；Redis 异常/结果不可知返回 {@code false}，本地 holder 仍收尾
     */
    public boolean release(String sessionId, String runId, String token) {
        boolean released = false;
        String expected = encode(runId, token);
        String gateKey = gateKey(sessionId);
        Holder holder = this.inProcess.get(gateKey);
        if (!isMatches(holder, runId, token)) {
            Holder recorded = findHolder(sessionId, runId, token);
            if (recorded != null) {
                holder = recorded;
                gateKey = recorded.gateKey;
            }
        }
        if (isMatches(holder, runId, token)) {
            this.inProcess.remove(holder.gateKey, holder);
            cancelWatchdog(holder);
            released = true;
            if (holder.lockValue != null) {
                expected = holder.lockValue;
            }
        }
        Boolean deleted = runLockScript(gateKey, RELEASE_SCRIPT, "release", expected);
        if (BooleanUtils.isTrue(deleted)) {
            released = true;
        } else if (deleted == null) {
            this.lockLost.incrementAndGet();
            log.warn("Session lock release outcome unknown sessionId={} runId={} (no bare DEL; lock expires by TTL)",
                    sessionId, runId);
            return false;
        }
        return released;
    }

    private static boolean isMatches(Holder holder, String runId, String token) {
        return holder != null && holder.runId.equals(runId) && token.equals(holder.token);
    }

    /**
     * 按<b>完整持有记录</b>定位持有者：{@code sessionId + runId + token + 身份}。
     *
     * <p>token 是每次 acquire 的一次性值，只属于那一轮；再加上 sessionId/runId 与<b>记录里的身份</b>
     * （必须能拼出该 holder 的锁键，即记录自洽）之后，跨身份误放不可能发生 —— 别的身份即使
     * sessionId 相同，也是<b>另一把门</b>。同一三元组若出现在多个身份桶（正常调用下不会发生，
     * 只可能来自伪造/复用的 token），<b>拒绝释放</b>：宁可让各自按身份收尾，也不猜。
     *
     * <p>调用方（{@code release}）在直接身份桶没命中时用它兜底，覆盖"当拍身份 ≠ acquire 身份"
     * 的正常收尾线程。
     */
    private Holder findHolder(String sessionId, String runId, String token) {
        Holder found = null;
        for (Holder holder : this.inProcess.values()) {
            if (!holder.sessionId.equals(sessionId) || !isMatches(holder, runId, token)) {
                continue;
            }
            if (!holder.gateKey.equals(gateKeyOf(holder))) {
                // 记录自洽校验：身份必须与锁键逐字对应（防止按记录兜底时用错身份段的键）
                continue;
            }
            if (found != null) {
                log.warn("Session gate release matched holders under multiple identities; refusing to guess "
                        + "sessionId={} runId={} (each identity releases its own)", sessionId, runId);
                return null;
            }
            found = holder;
        }
        return found;
    }

    /**
     * holder 的锁键必须与它记录的身份一致。
     */
    private static String gateKeyOf(Holder holder) {
        return TenantKeyScope.scoped(LOCK_PREFIX, holder.identity.tenantId(), holder.identity.userId(),
                holder.sessionId);
    }

    /**
     * 判死路径的强释放：该轮已确认进程内无订阅者、不可能再推进，按 runId 释放
     * （调用方拿不到原 token）。<b>只给</b> {@code AiController} 的僵尸判定用。
     *
     * <p>Redis 侧是单键脚本（{@link #RELEASE_DEAD_SCRIPT}）：只删 {@code runId} 或
     * {@code runId|*} 形态的锁；另一轮的锁一个字节都不动。
     *
     * <p><b>匹配持有者时同时核对身份</b>：进程内门按锁键（含身份段）分桶，但"按记录找持有者"的兜底
     * 扫描跨全部桶 —— 只按 {@code sessionId + runId} 匹配会让<b>别的身份</b>的同名轮被误释放
     * （摘进程内门、取消 watchdog、并把锁键换成对方那把 ⇒ 删掉对方的会话锁）。
     * 不同身份之间永不互相强释放。
     */
    public void releaseDeadHeld(String sessionId, String runId) {
        if (StringUtils.isBlank(runId)) {
            // 持有者不可知（busy.unknown）：没有任何 runId 可以匹配，强释放必须放弃 ——
            // 猜一个 id 去删锁，删到别人那一任就是"静默抢门"。
            log.warn("Session gate force release missing runId sessionId={} (holder unknown: no guessing, no lock deleted)",
                    sessionId);
            return;
        }
        String gateKey = gateKey(sessionId);
        TenantUser identity = RequestContextUtils.require();
        Holder holder = this.inProcess.get(gateKey);
        if (holder == null) {
            holder = findDeadHolder(sessionId, runId, identity);
        }
        if (holder != null && holder.runId.equals(runId) && isSameIdentity(holder, identity)) {
            this.inProcess.remove(holder.gateKey, holder);
            cancelWatchdog(holder);
            gateKey = holder.gateKey;
        }
        Boolean deleted = runLockScript(gateKey, RELEASE_DEAD_SCRIPT, "force-release", runId);
        if (deleted == null) {
            log.warn("Session lock force release outcome unknown sessionId={} runId={} (no bare DEL; lock expires by TTL)",
                    sessionId, runId);
        }
    }

    /**
     * 进行中轮的 runId（null = 空闲）。锁值是 {@code runId|token}，取 {@code |} 前段。
     */
    public String currentRunId(String sessionId) {
        Holder holder = this.inProcess.get(gateKey(sessionId));
        if (holder != null) {
            return holder.runId;
        }
        try {
            return runIdOfValue(this.redis.opsForValue().get(gateKey(sessionId)));
        } catch (Exception ex) {
            log.warn("Failed to read session gate current run sessionId={}", sessionId, ex);
            return null;
        }
    }

    public String currentRunIdStrict(String sessionId) {
        Holder holder = this.inProcess.get(gateKey(sessionId));
        return holder != null ? holder.runId : runIdOfValue(this.redis.opsForValue().get(gateKey(sessionId)));
    }

    public int heldSessions() {
        return this.inProcess.size();
    }

    public long renewals() {
        return this.renewals.get();
    }

    /**
     * 取门、续期或释放不可确认的累计次数：共享锁故障的观测面。
     */
    public long lockLost() {
        return this.lockLost.get();
    }

    /**
     * 当前仍标记为降级的持有者数 —— {@link #lockLost()} 的<b>必要补充</b>。
     *
     * <p>重入接管不可知时保留既有 holder 并标 {@code degraded}；脚本成功确认取锁/重入后清掉，
     * 降级事实不是终身的。续期失败同样置位并累计 {@code lockLost}。
     */
    public int degradedSessions() {
        int degraded = 0;
        for (Holder holder : this.inProcess.values()) {
            if (holder.degraded) {
                degraded++;
            }
        }
        return degraded;
    }

    /**
     * 按记录（sessionId + runId + <b>身份</b>）定位持有者（只用于判死强释放的兜底扫描）。
     *
     * <p>身份必须相同：同 sessionId/runId 在不同身份下是<b>两轮互不相干的门</b>，
     * 跨身份匹配会误释放别人那一任。
     */
    private Holder findDeadHolder(String sessionId, String runId, TenantUser identity) {
        for (Holder holder : this.inProcess.values()) {
            if (holder.sessionId.equals(sessionId) && holder.runId.equals(runId)
                    && isSameIdentity(holder, identity)) {
                return holder;
            }
        }
        return null;
    }

    /**
     * 持有者身份与给定身份是否同一。
     */
    private static boolean isSameIdentity(Holder holder, TenantUser identity) {
        return holder.identity.equals(identity);
    }

    /**
     * 续期一次（单键脚本 {@link #RENEW_SCRIPT}：锁值<b>恰好</b>等于 {@code expectedValue} 才 PEXPIRE）。
     *
     * <p><b>异常不吞</b>：Redis 异常向上抛给 watchdog，由它按降级处理 ——
     * 绝不把异常/不可知当"续期成功"。键不存在或已换主返回 false（watchdog 据此停续期）。
     *
     * @return true = 确实续到了自己的锁；false = 键已不存在或已换主
     */
    boolean renewLockOnce(String sessionId, String expectedValue) {
        String gateKey = gateKey(sessionId);
        return renewLockAt(gateKey, sessionId, expectedValue, this.inProcess.get(gateKey));
    }

    /**
     * 按<b>锁键</b>续期（watchdog 用：它在调度时已把锁键与身份记在 holder 里，
     * 不能在续期线程上重新按"当前上下文"算键 —— 那算到的是别的身份/无身份键）。
     *
     * <p>续期成功即"这一条持有记录还活着"的证据：刷新 {@code lastConfirmedAtMs}，
     * 过期清扫因此不会碰仍在续期的活跃门（见 {@link #sweepExpiredHolders(long)}）。
     */
    private boolean renewLockAt(String gateKey, String sessionId, String expectedValue, Holder holder) {
        Long renewed = this.redis.execute(RENEW_SCRIPT, List.of(gateKey), expectedValue, ttlMs());
        if (renewed == null || renewed != 1L) {
            return false;
        }
        this.renewals.incrementAndGet();
        if (holder != null && expectedValue.equals(holder.lockValue)) {
            holder.lastConfirmedAtMs = nowMs();
        }
        return true;
    }

    /**
     * 过期清扫（防永久 409 的兜底）：剔除"过期且不再持锁"的进程内记录，返回剔除条数。
     *
     * <p><b>每次 {@link #acquire} 入口先调用一次，同会话冲突即将 409 时再调用一次</b>
     * （单测可直调）；单次最多检查 {@value #MAX_SWEEP_INSPECTIONS} 条、移除
     * {@value #MAX_SWEEP_REMOVALS} 条。泄漏的 holder 最多把会话多钉一个 TTL，不会永久。判据缺一不可：
     * <ul>
     * <li><b>过期</b>：自 {@code lastConfirmedAtMs}（取门成功/续期成功刷新）起超过一个锁 TTL；
     *     降级持有没有可确认的锁，改用 2×TTL 的保守窗口（单轮机器预算 300s 远小于它，
     *     且挂起等人期间门是释放的）；</li>
     * <li><b>watchdog 已停</b>：续期任务还在跑 = 这次持有仍在主动保活，<b>不删</b>；</li>
     * <li><b>已不持锁</b>：按记录里的锁值回读它自己的锁键，值仍相等 ⇒ 它确实还持有 ⇒ <b>不删</b>；
     *     回读失败同样不删（证明不了是残留就不猜）。</li>
     * </ul>
     * 因此活跃持有（watchdog 在续期、锁值仍是自己的）永远不会被清掉。
     */
    int sweepExpiredHolders(long nowMs) {
        int removed = 0;
        int inspected = 0;
        for (Holder holder : this.inProcess.values()) {
            if (inspected >= MAX_SWEEP_INSPECTIONS || removed >= MAX_SWEEP_REMOVALS) {
                break;
            }
            inspected++;
            if (!isExpired(holder, nowMs) || isWatchdogRunning(holder) || isStillHoldsLock(holder)) {
                continue;
            }
            if (this.inProcess.remove(holder.gateKey, holder)) {
                cancelWatchdog(holder);
                removed++;
                log.warn("Session gate: sweeping expired in-process residue sessionId={} runId={} key={} "
                                + "(watchdog stopped and lock no longer held; active holders are never swept)",
                        holder.sessionId, holder.runId, holder.gateKey);
            }
        }
        return removed;
    }

    /**
     * 续期任务是否仍在跑（= 这次持有仍在主动保活）。
     */
    private static boolean isWatchdogRunning(Holder holder) {
        ScheduledFuture<?> future = holder.watchdog;
        return future != null && !future.isCancelled() && !future.isDone();
    }

    /**
     * 过期判据：最后一次确认活着的时刻 + 宽限（降级记录用更长的保守窗口）。
     */
    private boolean isExpired(Holder holder, long nowMs) {
        long last = holder.lastConfirmedAtMs > 0L ? holder.lastConfirmedAtMs : holder.acquiredAtMs;
        if (last <= 0L) {
            return false;
        }
        long grace = holder.lockValue == null ? 2L * expiredAfterMs() : expiredAfterMs();
        return nowMs - last >= grace;
    }

    private long expiredAfterMs() {
        return Math.max(1L, this.lockProperties.getTtl().toMillis());
    }

    /**
     * 记录是否仍真的持有那把锁（读不到 ⇒ true：证明不了是残留，保留）。
     */
    private boolean isStillHoldsLock(Holder holder) {
        if (holder.lockValue == null) {
            return false;
        }
        try {
            return holder.lockValue.equals(this.redis.opsForValue().get(holder.gateKey));
        } catch (Exception ex) {
            if (log.isDebugEnabled()) {
                log.debug("Session gate sweep could not verify lock key={} (treated as still held)", holder.gateKey, ex);
            }
            return true;
        }
    }

    private long nowMs() {
        return this.clock.getAsLong();
    }

    /**
     * 单键脚本的唯一执行口：KEYS 恰好一个（Cluster 单槽），ARGV 逐项透传。
     *
     * @return {@code TRUE} = 脚本返回 1；{@code FALSE} = 脚本返回 0；{@code null} = 异常或结果不可知
     */
    private Boolean runLockScript(String gateKey, RedisScript<Long> script, String action, Object... args) {
        try {
            Long result = this.redis.execute(script, List.of(gateKey), args);
            if (result == null) {
                if (log.isDebugEnabled()) {
                    log.debug("Session lock {} outcome unknown (script returned null) key={} (no fallback write)", action, gateKey);
                }
                return null;
            }
            return result == 1L;
        } catch (Exception ex) {
            if (log.isDebugEnabled()) {
                log.debug("Session lock {} failed key={} (Redis error, no fallback write)", action, gateKey, ex);
            }
            return null;
        }
    }

    /**
     * 脚本已判定"不是本 run 的锁"时构造对外结论。
     *
     * <p>持有者读得到 ⇒ 按它报（调用方据此 reattach）；<b>读不到/键已消失 ⇒ unknown</b>：
     * 宁可如实报"不知道是谁"，也<b>不得</b>回退成调用方自己的 runId（见 {@link Busy} 的注）。
     * 诊断 GET 失败同时说明跨实例视图此刻不可确认 ⇒ {@code degraded=true}。
     */
    private Busy busyHeldByAnother(String gateKey, String sessionId) {
        String observed = observedRunId(gateKey);
        if (observed == null) {
            if (log.isDebugEnabled()) {
                log.debug("Session gate busy but holder unknown sessionId={} (diagnostic read failed / lock gone: "
                        + "reject as unknown, never fall back to the caller runId)", sessionId);
            }
            return new Busy(null, true, true);
        }
        return new Busy(observed, false);
    }

    /**
     * 诊断口径：只读一次锁值来填 409 的 heldBy / reattach（<b>不参与任何写决策</b>）。
     *
     * @return 锁值的 runId 段；读失败或锁已消失返回 {@code null}（持有者不可知，<b>不</b>回退兜底值）
     */
    private String observedRunId(String gateKey) {
        try {
            return runIdOfValue(this.redis.opsForValue().get(gateKey));
        } catch (Exception ex) {
            if (log.isDebugEnabled()) {
                log.debug("Failed to read session gate holder key={} (treated as unknown)", gateKey, ex);
            }
            return null;
        }
    }

    private String ttlMs() {
        return Long.toString(Math.max(1L, this.lockProperties.getTtl().toMillis()));
    }

    /**
     * 起/重启看门狗。
     *
     * <p><b>身份必须按记录恢复</b>：看门狗跑在 {@code ai-session-lock-watchdog} 单线程上，
     * 该线程没有请求身份。所以调度时把这次持有的锁键 {@code gateKey} 与身份
     * {@code tenantId/userId} 一起记在 holder 上；每次续期先 {@code useContext} 恢复身份
     * （即使续期本身只用到锁键 —— 这条路径将来一旦读身份字段，缺上下文就会 fail-closed 失败），
     * 再按<b>记录里的锁键</b>续期，绝不按续期线程的"当前上下文"重算键。
     */
    private void startWatchdog(String gateKey, String runId, String expectedValue, Holder holder) {
        Duration interval = this.lockProperties.getWatchdog();
        long period = Math.max(1, interval.toMillis());
        // 重入/重新取门时旧 watchdog 必须先停：同一 holder 上留两个续期任务既浪费也无法在
        // release 时一次性停掉（release 只 cancel 最新那一个）。
        String sessionId = holder.sessionId;
        synchronized (holder) {
            cancelWatchdogLocked(holder);
            // 安装新代次前清掉旧代次可能留下的降级标记：本次持有刚由脚本确认。
            holder.degraded = false;
            long generation = ++holder.watchdogGeneration;
            holder.watchdog = this.watchdog.scheduleAtFixedRate(() -> {
                try (RequestContextUtils.SafeCloseable scope = holder.useIdentity()) {
                    if (!renewLockAt(gateKey, sessionId, expectedValue, holder)) {
                        // 续期返回 0 是"锁已失效/换主"的确定结论 —— 必须与异常同口径记降级，
                        // 否则只在日志里说一句就没了，调用方看到的仍是"一切正常"。
                        // 先停 watchdog 再置 degraded：degraded 一旦可观测，"watchdog 已停"就必然成立，
                        // 过期清扫的判据（过期 + watchdog 已停 + 已不持锁）因此不会被观察窗口误伤。
                        // 只有仍是同一代次时才允许停/降级：同 run 新 token 接管后，旧任务不得取消新
                        // future，也不得把新持有标成降级（否则新锁失去续期，跨实例互斥被破坏）。
                        synchronized (holder) {
                            if (holder.watchdogGeneration != generation) {
                                return;
                            }
                            cancelWatchdogLocked(holder);
                            holder.degraded = true;
                            this.lockLost.incrementAndGet();
                            log.warn("Session lock expired or taken over: stop renewing and mark degraded sessionId={} runId={} key={} "
                                            + "(in-process gate still held; cross-instance exclusion lost, later 409s report degraded)", sessionId,
                                    runId, gateKey);
                        }
                    }
                } catch (Exception ex) {
                    // 续期异常会按 watchdog 周期（默认 30s）反复触发：只在"进入降级"时留一条 WARN，
                    // 之后降为 DEBUG —— 降级事实本身仍由 degraded/lockLost 与 409 的 degraded 如实上报。
                    synchronized (holder) {
                        if (holder.watchdogGeneration != generation) {
                            return;
                        }
                        boolean enteringDegraded = !holder.degraded;
                        holder.degraded = true;
                        this.lockLost.incrementAndGet();
                        if (enteringDegraded) {
                            log.warn("Session lock renew failed, degrading to in-process gate sessionId={} key={}",
                                    sessionId, gateKey, ex);
                        } else {
                            if (log.isDebugEnabled()) {
                                log.debug("Session lock renew still failing (degraded already reported) sessionId={} key={}",
                                        sessionId, gateKey, ex);
                            }
                        }
                    }
                }
            }, period, period, TimeUnit.MILLISECONDS);
        }
    }

    private static String encode(String runId, String token) {
        return token == null || token.equals(runId) ? runId : runId + "|" + token;
    }

    private static String runIdOfValue(String value) {
        if (value == null) {
            return null;
        }
        int separator = value.indexOf('|');
        return separator < 0 ? value : value.substring(0, separator);
    }

    private void cancelWatchdog(Holder holder) {
        synchronized (holder) {
            cancelWatchdogLocked(holder);
        }
    }

    private static void cancelWatchdogLocked(Holder holder) {
        ScheduledFuture<?> future = holder.watchdog;
        if (future != null) {
            future.cancel(false);
        }
    }

    /**
     * 占用失败的结局。
     *
     * <h2>为什么需要 {@code unknown}</h2>
     * 脚本判定"另一轮持有"后，本类会再读一次锁值来填 409 的 {@code heldBy}/{@code reattach}
     * （<b>只用于诊断</b>，不参与任何写决策）。这次诊断 GET <b>可能失败或键已消失</b> —— 那时
     * 持有者<b>不可知</b>，绝不能回退成调用方自己的 runId：
     * <ul>
     * <li>{@code AiController} 会拿它去判"死轮"并强释放，还会把 {@code reattach} 指到一个不存在的流；</li>
     * <li>{@code ResumeService} 的判据是 {@code runId.equals(busy.runId())} —— 回退成自己就等于把
     *     "没取到门"读成"取到了"，在没有跨实例会话门的情况下与另一实例并发。</li>
     * </ul>
     * 因此不可知时 {@code runId = null} + {@code unknown = true}：两个消费方都会把它当"被占用"
     * 而不是"自己持有"，也<b>不会</b>用它去猜着删锁。
     *
     * @param runId    进行中那一轮的 runId（前端据此 reattach）；{@code null} = 持有者不可知
     * @param degraded 是否为降级/不可确认形态（Redis 锁未确认，仅进程内互斥）
     * @param unknown  持有者是否不可知（诊断 GET 失败/锁已消失）
     */
    public record Busy(String runId, boolean degraded, boolean unknown) {

        /**
         * 持有者已知时的构造（例如进程内门被另一轮占着）。
         */
        public Busy(String runId, boolean degraded) {
            this(runId, degraded, false);
        }

    }

    private static final class Holder {

        private final String sessionId;

        /**
         * 这次持有落在哪把锁上（含身份段；释放/续期只认它）。
         */
        private final String gateKey;

        /**
         * 持有身份（不可为空）；watchdog 用它恢复上下文。
         */
        private final TenantUser identity;

        private final String runId;

        /**
         * 本次持有的 token（可被同轮接管改写；本地释放匹配用）。
         */
        private volatile String token;

        /**
         * <b>最后一次被脚本确认</b>写进 Redis 的锁值（null = 从未确认，如降级/结果不可知）。
         *
         * <p>释放与 watchdog 只认这个值，不按调用方手里的 token 去猜 —— 否则
         * "接管结果不可知但本地已换 token"会让释放指向一个不存在的值（锁白留到 TTL）。
         */
        private volatile String lockValue;

        private volatile boolean degraded;

        private volatile ScheduledFuture<?> watchdog;

        /**
         * 看门狗代次：每次安装续期任务递增。旧任务在取消/降级前必须确认代次未变，
         * 避免同 run 新 token 接管后旧任务取消新 future 或把新持有置为降级。
         */
        private long watchdogGeneration;

        /**
         * 这条记录的建立时刻（过期清扫在从未确认过锁时以它为起点）。
         */
        private volatile long acquiredAtMs;

        /**
         * <b>最后一次确认"这次持有还活着"</b>的时刻（取门成功与每次续期成功刷新；
         * 0 = 从未确认）。过期清扫只认它 —— 仍在续期的活跃门因此不会被判过期。
         */
        private volatile long lastConfirmedAtMs;

        Holder(String sessionId, String gateKey, TenantUser identity, String runId, String token) {
            this.sessionId = sessionId;
            this.gateKey = gateKey;
            this.identity = identity;
            this.runId = runId;
            this.token = token;
        }

        /**
         * 看门狗线程的身份作用域。
         */
        private RequestContextUtils.SafeCloseable useIdentity() {
            return RequestContextUtils.useContext(this.identity.tenantId(), this.identity.userId());
        }

    }

}
