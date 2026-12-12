package com.example.configmgr.ai.config;

import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.common.ErrorCodes;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Redis 可用性前置探活（AI 端点要"快速失败"，不能在 Redis 不可用时挂十几秒）。
 *
 * <h2>为什么需要它</h2>
 * AI 运行时把三类状态都放在 Redis（会话记忆 {@code chat:mem:*}、挂起态 {@code ai:run:*}、
 * 会话锁 {@code ai:session:lock:*}）。Redis 不可用时，一次 {@code POST /api/ai/chat} 会依次撞上
 * 5 次同步 Redis 操作，每次都要等 {@code spring.data.redis.timeout}（实测 3s × 5 ≈ 15.1s）
 * 才以一个 `Redis command timed out` 的 error 帧收场 —— 前端体验与语义都不好。
 * 本类在**进入流式管道之前**做一次带短超时的 PING，把这种情形变成
 * <b>HTTP 503 + {@code AI_REDIS_UNAVAILABLE}</b>（≤ {@code spring.data.redis.timeout}，默认已收紧到 2s）。
 *
 * <h2>为什么不给每次请求都加一次往返</h2>
 * 探活结果带缓存（正/负分开），健康时每 {@value #POSITIVE_TTL_MS}ms 才真发一次 PING，
 * 不可用时每 {@value #NEGATIVE_TTL_MS}ms 才重试一次 —— 稳态开销可忽略，且"Redis 刚恢复"
 * 最多延迟 {@value #NEGATIVE_TTL_MS}ms 被感知。
 *
 * <h2>降级而不是阻断业务</h2>
 * 只有 AI 端点用它。业务 API（H2/JPA）与纯 Redis 读端点（历史、取消标志）不经过这里，
 * 与 §13.1 的降级口径一致：Redis 挂掉不该连带把业务前端一起判死。
 */
@Slf4j
@Component
public class RedisAvailability {

    /**
     * 探活成功后的缓存时长（毫秒）：<b>0 = 健康时不缓存</b>。
     *
     * <p>
     * 为什么不缓存：一次本地 PING 的成本远低于"Redis 恰好在上一次探活之后挂掉"的漏检代价 ——
     * 实测踩到过：{@code /health} 刚探活成功（缓存 1s 内），紧接着 Redis 被 {@code CLIENT PAUSE}，
     * 进来的一次 {@code /chat} 因为命中正缓存而跳过探活，于是照样走了 5 次串行 Redis 操作、10.1s 才报错。
     * PING 本身是微秒级（同一台机器），AI 端点每次请求多一次 PING 可以忽略。
     */
    public static final long POSITIVE_TTL_MS = 0L;

    /**
     * 探活失败后的缓存时长（毫秒）：不可用期间每本间隔才重探一次（其余请求立即 503），
     * 也是"Redis 恢复后最迟多久被重新感知"的上界。
     */
    public static final long NEGATIVE_TTL_MS = 5000L;

    private static final long PROBE_WAIT_SECONDS = 5L;

    private final StringRedisTemplate redis;

    private final AtomicLong probes = new AtomicLong();

    private final AtomicLong failures = new AtomicLong();

    private final AtomicReference<CompletableFuture<Boolean>> probeInFlight = new AtomicReference<>();

    private volatile long checkedAtMs;

    private volatile boolean available = true;

    private volatile String lastError;

    public RedisAvailability(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 同一批并发调用共享一次 PING；不设置正向结果缓存。
     */
    public boolean isAvailable() {
        long now = System.currentTimeMillis();
        long ttl = this.available ? POSITIVE_TTL_MS : NEGATIVE_TTL_MS;
        if (now - this.checkedAtMs < ttl) {
            return this.available;
        }
        CompletableFuture<Boolean> existing = this.probeInFlight.get();
        if (existing != null) {
            return isProbeAvailable(existing);
        }
        CompletableFuture<Boolean> candidate = new CompletableFuture<>();
        if (!this.probeInFlight.compareAndSet(null, candidate)) {
            CompletableFuture<Boolean> winner = this.probeInFlight.get();
            return winner == null ? isAvailable() : isProbeAvailable(winner);
        }
        this.checkedAtMs = now;
        this.probes.incrementAndGet();
        try {
            String pong = this.redis.execute((RedisCallback<String>) (RedisConnection connection) -> connection.ping());
            if (pong != null) {
                this.available = true;
                this.lastError = null;
            } else {
                recordFailure("PING_WITHOUT_PONG", null);
            }
        } catch (Exception ex) {
            recordFailure("PROBE_ERROR", ex);
        } finally {
            candidate.complete(this.available);
            this.probeInFlight.compareAndSet(candidate, null);
        }
        return this.available;
    }

    private boolean isProbeAvailable(CompletableFuture<Boolean> flight) {
        try {
            return BooleanUtils.isTrue(flight.get(PROBE_WAIT_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (LogSampling.canAcquire("redis-availability-probe-interrupted")) {
                log.warn("redis availability probe wait was interrupted; keeping the last known availability lastKnownAvailable={}",
                        this.available, ex);
            }
        } catch (Exception ex) {
            // 保留最近一次可用性，等待下一次探活。
            if (LogSampling.canAcquire("redis-availability-probe-wait-failed")) {
                log.warn("could not read the in-flight redis availability probe; keeping the last known availability lastKnownAvailable={}",
                        this.available, ex);
            }
        }
        return this.available;
    }

    /**
     * 记一次探活失败：翻转（可用 → 不可用）时 WARN，持续失败不重复记录。
     *
     * <p>异常与 {@code PONG == null} 两条失败路径共用这一处，保证翻转告警不会漏记。
     * 仅 single-flight 的探活执行者调用。
     */
    private void recordFailure(String error, Throwable cause) {
        boolean wasAvailable = this.available;
        this.available = false;
        this.failures.incrementAndGet();
        this.lastError = error;
        if (wasAvailable) {
            if (cause == null) {
                log.warn("Redis preflight probe failed, AI endpoints fail fast from now on"
                        + " (503 AI_REDIS_UNAVAILABLE) error={}", error);
            } else {
                log.warn("Redis preflight probe failed, AI endpoints fail fast from now on"
                        + " (503 AI_REDIS_UNAVAILABLE) error={}", error, cause);
            }
        }
    }

    /**
     * <b>只读</b>已知可用性（<b>不触发探活、不发命令</b>）：返回上一次
     * {@link #isAvailable()} 的缓存结论。
     *
     * <p>专供非 AI 热路径（任务 SSE 跨实例发布）在"已知 Redis DOWN"时快速降级 ——
     * 否则每一帧都要等 {@code spring.data.redis.timeout} 才失败，作业事务线程随分片线性变慢。
     * 本方法不刷新 {@code checkedAt}：恢复仍由下一次 {@link #isAvailable()} 探活感知
     * （调用方按 {@link #NEGATIVE_TTL_MS} 节奏重探，避免每帧探活）。
     */
    public boolean isKnownUnavailable() {
        return !this.available;
    }

    /**
     * 探活态（仅供 {@code GET /api/ai/health} 与证据）：含安全分类 {@code lastError} 与统一降级计数。
     */
    public Map<String, Object> describe() {
        Map<String, Object> out = describeForResponse();
        out.put("lastError", this.lastError);
        // 降级事件计数只进运维健康面；503 响应体（describeForResponse）的键面与判定不改。
        out.put("degradations", RedisDegradation.snapshot());
        return out;
    }

    /**
     * 503 响应体里的 redis 子对象：只回安全事实（判据、探活次数、失败次数、时间锚点）。
     *
     * <p>普通用户可见的 503 body 不带 {@code lastError}；运维健康面只补充稳定失败分类。
     * 原始异常对象与连接细节仅通过服务端日志的 {@link Throwable} 参数保留。
     */
    public Map<String, Object> describeForResponse() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", this.available);
        out.put("probes", this.probes.get());
        out.put("failures", this.failures.get());
        out.put("checkedAgoMs", System.currentTimeMillis() - this.checkedAtMs);
        out.put("positiveTtlMs", POSITIVE_TTL_MS);
        out.put("negativeTtlMs", NEGATIVE_TTL_MS);
        return out;
    }

    /**
     * 503 响应体的 code。
     */
    public static String code() {
        return ErrorCodes.AI_REDIS_UNAVAILABLE;
    }

    /**
     * 503 响应体的 message（用户面）：短句、可操作，不含异常类名/连接地址等内部实现细节。
     *
     * <p>诊断信息不丢：探活异常通过服务端 WARN/DEBUG 日志保留；/health 的 {@code lastError}
     * 只含安全分类，503 体走 {@link #describeForResponse()}，不带 {@code lastError}。
     */
    public String reason() {
        return "AI 服务暂不可用，请稍后重试。";
    }

}
