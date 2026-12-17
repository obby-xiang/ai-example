package com.example.configmgr.health;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.LogRateLimits;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * 就绪判定（{@code GET /health/ready} 的唯一取数点）。
 *
 * <h2>ready 查什么（硬依赖 vs 降级维度）</h2>
 * <b>硬依赖</b>（{@link ReadinessProbe#isRequired()} 为 true，任一 DOWN ⇒ 503 / LB 摘流）：
 * <ul>
 * <li>{@code db}：数据库（一库多实例形态下的唯一共享真源）；</li>
 * <li>{@code storage}：文件存储目录（上传/导出/知识库语料的落点）；</li>
 * <li>{@code seed}：种子播种是否走完（播种中的实例数据不全，不能接业务流量）。</li>
 * </ul>
 * <b>降级维度</b>（DOWN 只记 {@code degraded}，不改 ready）：
 * <ul>
 * <li>{@code redis}：AI 会话/帧/租约设施。Redis 故障时 AI 面降级（capability 标 degraded），
 * 但业务面（配置目录/数据/任务/导出）仍可服务；把 Redis 算进 ready 会在一次 Redis 抖动时
 * 让统一代理把所有实例一起摘掉（见 {@link RedisReadinessProbe} 类注）。</li>
 * </ul>
 * 分级由探针自己声明（{@link ReadinessProbe#isRequired()}），本类<b>不按名字特判</b>。
 *
 * <h2>有界执行</h2>
 * 所有探针经 {@link ReadinessProbeRunner} 在固定容量 daemon 线程池里并发执行，共享一个总时限；
 * 超时/饱和/异常都收敛成该维度 DOWN。端点因此始终能在 {@code app.health.readiness.probe-timeout}
 * 量级内给出 200/503，不会被单个慢依赖（如远程共享卷上的目录探测）拖住。
 *
 * <h2>AI key 只是 capability</h2>
 * AI 未配置（无 provider/key/MODEL）**不影响 ready**：业务 API 与 CI 都不依赖 key，
 * AI 端点本来就是调用时惰性 503 AI_UNAVAILABLE。它只出现在 {@code capabilities.ai}；
 * Redis 降级时额外标 {@code capabilities.ai.degraded=true}（"AI 传输面不可用"）。
 * {@code /api/ai/health} 的既有语义不变。
 *
 * <h2>路由摘除（draining）</h2>
 * 应用开始关闭时（{@link ContextClosedEvent}，由 {@link ShutdownDrainGate} 以最高优先级监听）立刻置
 * draining，之后 {@code /health/ready} 一律 503 且**不再探测依赖**（快路径：摘流判定不需要知道依赖
 * 此刻的状态），并保持一段可配置的 draining 窗口（{@code app.health.readiness.drain-window}）——
 * 在这段窗口里 web 连接器仍接受连接，LB/探针**真的能读到 503**；窗口结束后
 * {@code server.shutdown=graceful} 才停止接受新请求并在途请求收尾。
 *
 * <p>为什么必须有窗口：Spring Boot 的 {@code GracefulShutdown} 是同一个 {@code ContextClosedEvent}
 * 的监听器，它<b>立刻</b> pause 连接器并关闭监听 socket（三实例实测：SIGTERM 后 +2ms 还是 200，
 * +53ms 起全部 ECONNREFUSED）。只靠"事件里写一行日志"等于没有摘流链。
 *
 * <h2>draining 是终态</h2>
 * {@code drainingSince} 是<b>唯一真源</b>（volatile，先写后读一次取齐）：一旦置位永不清除，
 * 因此端点不会在 draining 期间"恢复 available"；也避免"draining=false 但 drainingSince 已存在"
 * 这种自相矛盾的快照（修复前两个字段各自读，跨线程会读到半更新状态）。
 *
 * <h2>fail 的口径</h2>
 * 探针抛异常不会让端点 500：收敛成该维度 DOWN + 异常摘要（诊断可读、不带堆栈）。
 */
@Slf4j
@Component
public class ReadinessService {

    private static final long CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final long FOLLOWER_WAIT_GRACE_MILLIS = 250L;

    private final List<ReadinessProbe> probes;

    private final ReadinessProbeRunner runner;

    private final AiConfigService aiConfigService;

    private final LongSupplier nanoClock;

    private final AtomicReference<CompletableFuture<Snapshot>> probeInFlight = new AtomicReference<>();

    private volatile CacheEntry cache;

    /**
     * draining 起始时刻 = "是否 draining"的唯一真源（null = 未进入 draining；置位后永不清除）。
     */
    private volatile Instant drainingSince;

    @Autowired
    public ReadinessService(List<ReadinessProbe> probes, ObjectProvider<AiConfigService> aiConfigService,
                            ReadinessProbeRunner runner) {
        this(probes, aiConfigService, runner, System::nanoTime);
    }

    ReadinessService(List<ReadinessProbe> probes, ObjectProvider<AiConfigService> aiConfigService,
                     ReadinessProbeRunner runner, LongSupplier nanoClock) {
        this.probes = List.copyOf(probes);
        this.aiConfigService = aiConfigService == null ? null : aiConfigService.getIfAvailable();
        this.runner = runner;
        this.nanoClock = nanoClock;
    }

    /**
     * 测试/极简装配用：无 AI 能力段，用缺省探测执行器（2s / 4 线程 / 队列 8）。
     */
    public ReadinessService(List<ReadinessProbe> probes) {
        this(probes, null, ReadinessProbeRunner.defaults());
    }

    /**
     * 测试用：无 AI 能力段 + 指定执行器（超时/饱和用例）。
     */
    public ReadinessService(List<ReadinessProbe> probes, ReadinessProbeRunner runner) {
        this(probes, null, runner);
    }

    /**
     * 关闭开始：后续 ready 一律 503（幂等、终态）。先写 {@code drainingSince} 再对读方可见。
     */
    public void markDraining() {
        if (this.drainingSince != null) {
            return;
        }
        synchronized (this) {
            if (this.drainingSince != null) {
                return;
            }
            this.drainingSince = Instant.now();
        }
        log.info("Instance entering draining, /health/ready returns 503 while LB drains drainingSince={}",
                this.drainingSince);
        CompletableFuture<Snapshot> flight = this.probeInFlight.get();
        Snapshot drainingSnapshot = drainingSnapshotIfNeeded();
        if (flight != null && drainingSnapshot != null) {
            flight.complete(drainingSnapshot);
        }
    }

    /**
     * 关闭事件的<b>兜底</b>监听（与 {@link ShutdownDrainGate} 同序，二者都只做幂等的置位）：
     * 真正负责"窗口"的是 drain gate —— 它保证本方法所置的状态在连接器停接之前可见。
     */
    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void onContextClosed(ContextClosedEvent event) {
        markDraining();
    }

    public boolean isDraining() {
        return this.drainingSince != null;
    }

    /**
     * 返回就绪快照：最多每秒复用一轮完整探测，并发请求共享同一轮 single-flight。
     *
     * @return 快照；{@link Snapshot#ready()} 为 false 时端点回 503
     */
    public Snapshot check() {
        Snapshot draining = drainingSnapshotIfNeeded();
        if (draining != null) {
            return draining;
        }
        CacheEntry cached = this.cache;
        if (cached != null && !cached.isExpired(this.nanoClock.getAsLong())) {
            Snapshot afterRead = drainingSnapshotIfNeeded();
            return afterRead != null ? afterRead : cached.snapshot();
        }
        return checkWithSingleFlight();
    }

    private Snapshot checkWithSingleFlight() {
        while (true) {
            Snapshot draining = drainingSnapshotIfNeeded();
            if (draining != null) {
                return draining;
            }
            CompletableFuture<Snapshot> existing = this.probeInFlight.get();
            if (existing != null) {
                return awaitInFlight(existing);
            }
            CompletableFuture<Snapshot> candidate = new CompletableFuture<>();
            if (!this.probeInFlight.compareAndSet(null, candidate)) {
                continue;
            }
            return runOwnerFlight(candidate);
        }
    }

    private Snapshot runOwnerFlight(CompletableFuture<Snapshot> flight) {
        try {
            Snapshot draining = drainingSnapshotIfNeeded();
            if (draining != null) {
                flight.complete(draining);
                return draining;
            }
            CacheEntry cached = this.cache;
            if (cached != null && !cached.isExpired(this.nanoClock.getAsLong())) {
                Snapshot afterCache = drainingSnapshotIfNeeded();
                Snapshot result = afterCache != null ? afterCache : cached.snapshot();
                flight.complete(result);
                return recheckDraining(result);
            }
            Snapshot snapshot = probeSnapshot();
            Snapshot afterProbe = drainingSnapshotIfNeeded();
            if (afterProbe != null) {
                flight.complete(afterProbe);
                return afterProbe;
            }
            this.cache = new CacheEntry(snapshot, this.nanoClock.getAsLong());
            flight.complete(snapshot);
            return recheckDraining(snapshot);
        } catch (RuntimeException ex) {
            flight.completeExceptionally(ex);
            log.warn("readiness probe round failed", ex);
            return failureSnapshotAfterDrainingCheck();
        } catch (Error ex) {
            flight.completeExceptionally(ex);
            throw ex;
        } finally {
            this.probeInFlight.compareAndSet(flight, null);
        }
    }

    private Snapshot awaitInFlight(CompletableFuture<Snapshot> flight) {
        long waitMillis = followerWaitMillis();
        try {
            Snapshot snapshot = flight.get(waitMillis, TimeUnit.MILLISECONDS);
            return recheckDraining(snapshot);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("readiness probe wait interrupted after {}ms", waitMillis, ex);
            return fallbackAfterWaitFailure();
        } catch (TimeoutException ex) {
            log.warn("readiness probe wait timed out after {}ms", waitMillis, ex);
            return fallbackAfterWaitFailure();
        } catch (ExecutionException ex) {
            log.warn("readiness probe owner failed while follower waited", ex);
            return fallbackAfterWaitFailure();
        } catch (RuntimeException ex) {
            log.warn("readiness probe wait failed", ex);
            return fallbackAfterWaitFailure();
        }
    }

    private long followerWaitMillis() {
        Duration timeout = this.runner == null ? null : this.runner.timeout();
        long probeBudget = timeout == null ? 0L : Math.max(0L, timeout.toMillis());
        return probeBudget + FOLLOWER_WAIT_GRACE_MILLIS;
    }

    private Snapshot fallbackAfterWaitFailure() {
        Snapshot draining = drainingSnapshotIfNeeded();
        if (draining != null) {
            return draining;
        }
        CacheEntry cached = this.cache;
        if (cached != null && !cached.isExpired(this.nanoClock.getAsLong())) {
            return recheckDraining(cached.snapshot());
        }
        return failureSnapshotAfterDrainingCheck();
    }

    private Snapshot recheckDraining(Snapshot snapshot) {
        Snapshot draining = drainingSnapshotIfNeeded();
        return draining != null ? draining : snapshot;
    }

    private Snapshot failureSnapshotAfterDrainingCheck() {
        Snapshot draining = drainingSnapshotIfNeeded();
        return draining != null ? draining : coordinationFailureSnapshot();
    }

    private Snapshot probeSnapshot() {
        List<ReadinessProbeRunner.Outcome> outcomes = this.runner.probe(this.probes);
        Snapshot draining = drainingSnapshotIfNeeded();
        if (draining != null) {
            return draining;
        }
        Map<String, Object> checks = new LinkedHashMap<>();
        List<String> down = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        Set<String> degradedCapabilities = new HashSet<>();
        for (ReadinessProbeRunner.Outcome outcome : outcomes) {
            ReadinessProbe probe = outcome.probe();
            ProbeResult result = outcome.result();
            String name = nameOf(probe);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("status", result.up() ? "UP" : "DOWN");
            if (result.detail() != null) {
                entry.put("detail", result.detail());
            }
            entry.put("required", probe == null || probe.isRequired());
            checks.put(name, entry);
            if (!result.up()) {
                if (probe != null && !probe.isRequired()) {
                    degraded.add(name);
                    if (probe.capability() != null) {
                        degradedCapabilities.add(probe.capability());
                    }
                } else {
                    down.add(name);
                }
            }
        }
        boolean ready = CollectionUtils.isEmpty(down);
        Map<String, Object> capabilities = Map.of("ai",
                aiCapability(degradedCapabilities.contains(ReadinessProbe.CAPABILITY_AI)));
        return buildSnapshot(false, null, ready, down, degraded, checks, capabilities);
    }

    private Snapshot drainingSnapshotIfNeeded() {
        Instant since = this.drainingSince;
        if (since == null) {
            return null;
        }
        Map<String, Object> capabilities = Map.of("ai", unavailableCapability());
        return buildSnapshot(true, since, false, List.of(), List.of(), Map.of(), capabilities);
    }

    private Snapshot coordinationFailureSnapshot() {
        Map<String, Object> capabilities = Map.of("ai", unavailableCapability());
        return buildSnapshot(false, null, false, List.of(), List.of(), Map.of(), capabilities);
    }

    private static Map<String, Object> unavailableCapability() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", false);
        out.put("code", ErrorCodes.AI_UNAVAILABLE);
        out.put("degraded", false);
        return out;
    }

    private static Snapshot buildSnapshot(boolean draining, Instant since, boolean ready, List<String> down,
                                          List<String> degraded, Map<String, Object> checks,
                                          Map<String, Object> capabilities) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", ready ? "UP" : "DOWN");
        body.put("draining", draining);
        if (since != null) {
            body.put("drainingSince", since.toString());
        }
        body.put("ready", ready);
        body.put("down", down);
        body.put("degraded", degraded);
        body.put("checks", checks);
        body.put("capabilities", capabilities);
        body.put("checkedAt", Instant.now().toString());
        return new Snapshot(ready, body);
    }

    private record CacheEntry(Snapshot snapshot, long checkedAtNanos) {

        private boolean isExpired(long nowNanos) {
            return nowNanos - checkedAtNanos >= CACHE_TTL_NANOS;
        }
    }

    /**
     * 响应键：探针缺失或未声明名字时统一记 {@code unknown}，不让 null 键进入 {@code checks}/{@code down}。
     */
    private static String nameOf(ReadinessProbe probe) {
        if (probe == null) {
            return "unknown";
        }
        String name = probe.name();
        return StringUtils.isBlank(name) ? "unknown" : name;
    }

    /**
     * AI 能力段（**只作 capability**，不参与 ready）。
     *
     * <p>值来自内存快照（{@link AiConfigService#cachedAvailability()}），不打上游、不读密钥、不触发 DB 刷新；
     * 只回 {@code configured/code/degraded}，永不回 key 本身或 key 片段。
     *
     * @param transportDegraded 承载 AI 能力面的探针（Redis，声明 {@code capability()="ai"}）已 DOWN
     *                          ⇒ AI 传输面不可用。与 {@code configured} 是两件事：配置齐全但 Redis 掉了，AI 同样不可用，
     *                          运维要在一个字段上看得出来。**只有声明了 AI 能力面的维度**才会点亮它，其它 required=false
     *                          维度 DOWN 不影响本字段（见 {@link ReadinessProbe#capability()}）。
     */
    private Map<String, Object> aiCapability(boolean transportDegraded) {
        if (this.aiConfigService == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("configured", false);
            out.put("code", ErrorCodes.AI_UNAVAILABLE);
            out.put("reason", "not-wired");
            out.put("degraded", transportDegraded);
            return out;
        }
        try {
            AiConfigService.Availability availability = this.aiConfigService.cachedAvailability();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("configured", availability.available());
            out.put("code", availability.code());
            out.put("degraded", transportDegraded);
            return out;
        } catch (RuntimeException ex) {
            if (LogRateLimits.shouldLog(log, org.slf4j.event.Level.WARN, "ReadinessService.aiCapability")) {
                log.warn("AI capability lookup failed further occurrences may be suppressed", ex);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("configured", false);
            out.put("code", ErrorCodes.AI_UNAVAILABLE);
            out.put("reason", ex.getClass().getSimpleName());
            out.put("degraded", transportDegraded);
            return out;
        }
    }

    /**
     * 一次就绪判定的结果（{@code body} 直接作为响应体）。
     */
    public record Snapshot(boolean ready, Map<String, Object> body) {
    }

}
