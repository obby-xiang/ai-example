package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.InstanceId;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import com.example.configmgr.ai.observe.LogSampling;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * 知识库服务（定稿 §2）：索引生命周期 + BM25 检索 + 精确术语查表。
 *
 * <h2>启动与刷新</h2>
 * 启动期先做源准备（{@link KbSource#prepare()}：local 源在知识目录缺失/为空时从 classpath 播种
 * 样例），再<b>异步</b>建索引（{@link #start()} 只提交任务，不阻塞就绪）；未就绪时三个工具 fail-open 回
 * 「知识库加载中」。之后按 {@code app.ai.kb.refresh-interval}（默认 10m）定时刷新，管理端点可同步热重载。
 *
 * <h2>增量</h2>
 * 以 manifest 的 {@code sha} 为唯一判据：未变的文档<b>不重新拉取正文</b>，直接复用上一份
 * {@link KbDoc}（切块/章节引用不变，用例按实例断言）；变的只重建该篇。HTTP 源另用 ETag 做
 * "整份未变"短路（{@code notModified=true} ⇒ 直接返回，不重建）。
 *
 * <h2>热重载原子性</h2>
 * 每次重建都写一个独立的 {@code build-*} 子目录，建好后打开 reader 再<b>一次性换 volatile 快照</b>；
 * 旧快照按引用计数延迟关闭（并发检索持旧引用时不会被抽走 reader），最后一个使用者释放后关闭
 * reader/目录并删除旧构建目录 —— 检索侧永远只会看到"完整的旧索引"或"完整的新索引"。
 */
@Slf4j
@Service
public class KbService {

    private static final String F_DOC_ID = "doc_id";

    private static final String F_TITLE = "title";

    private static final String F_SECTION = "section";

    private static final String F_ALIASES = "aliases";

    private static final String F_ALIASES_EN = "aliases_en";

    private static final String F_TAGS = "tags";

    private static final String F_UPDATED = "updated_at";

    private static final String F_BODY = "body";

    /**
     * 字段权重（标题/章节/别名高于正文：定稿要求标题域加权）。
     */
    private static final Map<String, Float> BOOSTS = Map.of(
            F_TITLE, 3.0f, F_SECTION, 2.0f, F_ALIASES, 4.0f, F_ALIASES_EN, 4.0f,
            F_TAGS, 1.0f, F_BODY, 1.0f);

    /**
     * 首屏正文长度（定稿：省略 section 时"目录 + 前 1200 字"）。
     */
    static final int FIRST_SCREEN_CHARS = 1200;

    /**
     * 一次检索内部多取的候选数（去重到文档级后仍够 top_k）。
     */
    private static final int SEARCH_OVERFETCH = 4;

    private final AiProperties properties;

    /**
     * 每个租户独立的知识源工厂；生产按租户目录/缓存实例创建，测试可直接给单源。
     */
    @FunctionalInterface
    public interface KbSourceProvider {

        KbSource sourceFor(long tenantId);
    }

    private final KbSourceProvider sourceProvider;

    private final boolean fixedSource;

    private final KbScheduleStore scheduleStore;

    private final LeaseService leaseService;

    private final LongSupplier clock;

    private final String instanceId;

    private final KbInstanceCleanup instanceCleanup = new KbInstanceCleanup();

    private static final long SHARED_VERSION_CHECK_INTERVAL_MILLIS = 30_000L;

    private static final long INSTANCE_CLEANUP_INTERVAL_MILLIS = 24L * 60L * 60L * 1000L;

    private static final long LEADER_TTL_MILLIS = 30_000L;

    private static final long LEADER_RENEW_INTERVAL_MILLIS = 10_000L;

    private static final String MISSING_SHARED_VERSION_KEY = "<missing-shared-corpus>";

    private final Object leaderLock = new Object();

    private final Object stopResourceLock = new Object();

    private boolean analyzerClosed;

    private volatile boolean stopFinalizeDone;

    private final Map<Long, Integer> tenantWorkFailures = new ConcurrentHashMap<>();

    private volatile LeaderLease leaderLease;

    private volatile boolean cleanupMorePending;

    private volatile long lastCleanupSweepStartMillis = Long.MIN_VALUE;

    private record LeaderLease(LeaseService.Lease lease, boolean created) {
    }

    /**
     * 索引/查询分析器：默认 smartcn（中文），{@code aliases_en} 单独用 standard（英文词干外的
     * 小写/分词口径）。单语料原则下英文只经别名桥接，不建翻译副本。
     */
    private final Analyzer analyzer = new PerFieldAnalyzerWrapper(new SmartChineseAnalyzer(),
            Map.of(F_ALIASES_EN, new StandardAnalyzer()));

    /**
     * 每个租户独立的状态（缓存源、快照、版本、失败计数、单飞刷新）。
     */
    private final Map<Long, TenantState> tenantStates = new ConcurrentHashMap<>();

    private final ThreadLocal<TenantState> currentState = new ThreadLocal<>();

    /**
     * 同一版本最多自动重建几次（版本轮询通道）。用完即停，把该版本交回 10m 定时刷新 ——
     * 否则"manifest 改了但建索引必失败"的故障会变成每 30s 一次全量回源 + 全量重建 + 一条 WARN。
     */
    static final int MAX_VERSION_REBUILD_ATTEMPTS = 3;

    /**
     * 连续失败满几次再打一条 WARN，其余失败不重复记录。
     */
    private static final int FAILURE_WARN_EVERY = 4;

    private static final class TenantState {

        private final long tenantId;

        private final KbSource source;

        private volatile Snapshot snapshot;

        private volatile String lastEtag;

        private volatile String lastError = "";

        private volatile Instant lastRefreshAt;

        private volatile String lastObservedVersion;

        private volatile long lastSharedCheckAtMillis;

        private volatile boolean lastSharedCheckOk;

        private volatile KbInstanceDirectory instanceDirectory;

        private final Object instanceDirectoryMonitor = new Object();

        private String retryVersion;

        private int retryAttempts;

        private long retryNotBeforeMillis;

        private final AtomicBoolean resourcesClosed = new AtomicBoolean();

        private volatile int consecutiveFailures;

        private volatile RefreshSubmission submittedRefresh;

        private final Object refreshMonitor = new Object();

        private final AtomicBoolean reloadRunning = new AtomicBoolean();

        private TenantState(long tenantId, KbSource source) {
            this.tenantId = tenantId;
            this.source = source;
        }
    }

    private final ThreadPoolTaskScheduler scheduler;

    private final boolean ownsScheduler;

    private volatile Future<?> initialRefreshTask;

    private volatile ScheduledFuture<?> refreshTask;

    private volatile ScheduledFuture<?> versionPollTask;

    private final ThreadLocal<Boolean> refreshWorker = ThreadLocal.withInitial(() -> false);

    private record RefreshSubmission(Future<Boolean> task, AtomicBoolean started, AtomicBoolean cancelled,
                                     AtomicBoolean waitBudgetReported) {
    }

    public KbService(AiProperties properties, KbSource source) {
        this(properties, fixedSourceProvider(source), createOwnedScheduler(), true, true, null, null,
                System::currentTimeMillis, InstanceId.get());
    }

    public KbService(AiProperties properties, KbSource source,
                     @Qualifier("kbRefreshScheduler") ThreadPoolTaskScheduler scheduler) {
        this(properties, fixedSourceProvider(source), scheduler, false, true, null, null,
                System::currentTimeMillis, InstanceId.get());
    }

    public KbService(AiProperties properties, KbSourceProvider sourceProvider,
                     @Qualifier("kbRefreshScheduler") ThreadPoolTaskScheduler scheduler) {
        this(properties, sourceProvider, scheduler, false, false, null, null,
                System::currentTimeMillis, InstanceId.get());
    }

    @Autowired
    public KbService(AiProperties properties, KbSourceProvider sourceProvider,
                     @Qualifier("kbRefreshScheduler") ThreadPoolTaskScheduler scheduler,
                     ObjectProvider<StringRedisTemplate> redisProvider,
                     ObjectProvider<LeaseService> leaseProvider) {
        this(properties, sourceProvider, scheduler, false, false, sharedScheduleStore(properties, redisProvider),
                leaseProvider.getIfAvailable(), System::currentTimeMillis, InstanceId.get());
    }

    private static KbScheduleStore sharedScheduleStore(AiProperties properties,
                                                       ObjectProvider<StringRedisTemplate> redisProvider) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null || !properties.getKb().getCache().isEnabled()) {
            return null;
        }
        return new RedisKbScheduleStore(redis);
    }

    /**
     * 测试装配：允许注入共享调度存储、LeaseService、时钟和实例标识。
     */
    KbService(AiProperties properties, KbSourceProvider sourceProvider, ThreadPoolTaskScheduler scheduler,
              boolean ownsScheduler, boolean fixedSource, KbScheduleStore scheduleStore, LeaseService leaseService,
              LongSupplier clock, String instanceId) {
        this.properties = properties;
        this.sourceProvider = sourceProvider;
        this.scheduler = scheduler;
        this.ownsScheduler = ownsScheduler;
        this.fixedSource = fixedSource;
        this.scheduleStore = scheduleStore;
        this.leaseService = leaseService;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.instanceId = instanceId == null ? InstanceId.get() : instanceId;
    }

    private static ThreadPoolTaskScheduler createOwnedScheduler() {
        ThreadPoolTaskScheduler owned = new ThreadPoolTaskScheduler();
        owned.setPoolSize(1);
        owned.setThreadNamePrefix("kb-refresh-");
        owned.setDaemon(true);
        owned.setRemoveOnCancelPolicy(true);
        owned.initialize();
        return owned;
    }

    private static KbSourceProvider fixedSourceProvider(KbSource source) {
        return tenantId -> source;
    }

    Object refreshMonitorForTenant(long tenantId) {
        return stateFor(tenantId).refreshMonitor;
    }

    AtomicBoolean reloadRunningForTenant(long tenantId) {
        return stateFor(tenantId).reloadRunning;
    }

    private TenantState stateFor(long tenantId) {
        if (tenantId <= 0L) {
            throw new IllegalArgumentException("tenantId must be positive: " + tenantId);
        }
        return this.tenantStates.computeIfAbsent(tenantId, id -> {
            KbSource created = this.sourceProvider.sourceFor(id);
            created.prepare();
            TenantState state = new TenantState(id, created);
            ensureInstanceDirectory(state);
            return state;
        });
    }

    private KbInstanceDirectory ensureInstanceDirectory(TenantState state) {
        KbInstanceDirectory existing = state.instanceDirectory;
        if (existing != null && existing.isHeld()) {
            return existing;
        }
        synchronized (state.instanceDirectoryMonitor) {
            existing = state.instanceDirectory;
            if (existing != null && existing.isHeld()) {
                return existing;
            }
            Path baseIndexDir = Path.of(this.properties.getKb().getIndexDir()).toAbsolutePath().normalize();
            KbInstanceDirectory acquired = KbInstanceDirectory.acquire(baseIndexDir, state.tenantId, this.instanceId);
            if (acquired == null) {
                throw new IllegalStateException("KB instance index directory lock unavailable tenantId="
                        + state.tenantId + " indexDir=" + baseIndexDir);
            }
            state.instanceDirectory = acquired;
            return acquired;
        }
    }

    private TenantState currentTenantState() {
        com.example.configmgr.ai.tenant.TenantUser identity =
                com.example.configmgr.ai.tenant.RequestContextUtils.currentOrNull();
        if (identity != null) {
            return bindTenantState(identity.tenantId());
        }
        TenantState bound = this.currentState.get();
        if (bound != null) {
            return bound;
        }
        return bindTenantState(com.example.configmgr.ai.tenant.RequestContextUtils.getTenantId());
    }

    private TenantState bindTenantState(long tenantId) {
        TenantState state = stateFor(tenantId);
        this.currentState.set(state);
        return state;
    }

    private TenantState st() {
        return currentTenantState();
    }

    @Getter
    private volatile boolean stopped;

    // ---------------------------------------------------------------- lifecycle

    @PostConstruct
    public void start() {
        if (!enabled()) {
            log.info("Business knowledge base disabled (app.ai.kb.enabled=false)");
            return;
        }
        if (this.scheduleStore != null && this.leaseService != null) {
            startSharedMode();
        } else {
            startLocalMode();
        }
    }

    private void startSharedMode() {
        long tick = Math.max(1L, this.properties.getKb().getCache().getVersionPollInterval().toMillis());
        this.initialRefreshTask = this.scheduler.submit(this::leaderTickQuietly);
        this.refreshTask = this.scheduler.scheduleWithFixedDelay(withClearedIdentity(this::leaderTickQuietly),
                Instant.now().plusMillis(tick), Duration.ofMillis(tick));
        log.info("Business KB started in shared cache mode: scheduleTick={}ms refreshInterval={} dir={} index={}",
                tick, this.properties.getKb().getRefreshInterval(), this.properties.getKb().getDir(),
                this.properties.getKb().getIndexDir());
    }

    private void startLocalMode() {
        List<Long> tenantIds = List.of();
        if (this.fixedSource) {
            long tenantId = RequestContextUtils.getTenantId();
            stateFor(tenantId);
            tenantIds = List.of(tenantId);
        }
        this.initialRefreshTask = this.scheduler.submit(this::refreshAllQuietly);
        long interval = Math.max(1, this.properties.getKb().getRefreshInterval().toMillis());
        this.refreshTask = this.scheduler.scheduleWithFixedDelay(withClearedIdentity(this::refreshAllQuietly),
                Instant.now().plusMillis(interval), Duration.ofMillis(interval));
        if (this.fixedSource && hasCachedSource(tenantIds)) {
            long poll = Math.max(1, this.properties.getKb().getCache().getVersionPollInterval().toMillis());
            this.versionPollTask = this.scheduler.scheduleWithFixedDelay(withClearedIdentity(this::pollAllQuietly),
                    Duration.ofMillis(poll));
        }
        log.info("Business KB started in local mode: fixedSource={} dir={} index={} refresh={}",
                this.fixedSource, this.properties.getKb().getDir(), this.properties.getKb().getIndexDir(),
                this.properties.getKb().getRefreshInterval());
    }

    private boolean hasCachedSource(List<Long> tenantIds) {
        for (long tenantId : tenantIds) {
            TenantState state = this.tenantStates.get(tenantId);
            if (state != null && state.source instanceof CachedKbSource) {
                return true;
            }
        }
        return false;
    }

    @PreDestroy
    public void stop() {
        this.stopped = true;
        cancelTask(this.initialRefreshTask);
        cancelTask(this.refreshTask);
        cancelTask(this.versionPollTask);
        stopLeaderLease();
        List<TenantState> states = List.copyOf(this.tenantStates.values());
        for (TenantState state : states) {
            synchronized (state.refreshMonitor) {
                if (state.submittedRefresh != null) {
                    cancelSubmittedRefresh(state, state.submittedRefresh);
                }
            }
        }
        for (TenantState state : states) {
            awaitRefreshCompletion(state);
        }
        if (this.ownsScheduler) {
            this.scheduler.shutdown();
        }
        finalizeStopResourcesIfIdle();
        this.stopFinalizeDone = true;
        finalizeStopResourcesIfIdle();
        this.currentState.remove();
    }

    private void finalizeStopResourcesIfIdle() {
        if (!this.stopped) {
            return;
        }
        boolean allIdle = true;
        for (TenantState state : List.copyOf(this.tenantStates.values())) {
            boolean running;
            synchronized (state.refreshMonitor) {
                running = state.reloadRunning.get();
            }
            if (running) {
                allIdle = false;
                continue;
            }
            releaseStateResources(state);
        }
        if (allIdle) {
            synchronized (this.stopResourceLock) {
                if (!this.analyzerClosed) {
                    this.analyzerClosed = true;
                    try {
                        this.analyzer.close();
                    } catch (Exception e) {
                        // 停机阶段继续释放其余资源。
                        if (LogSampling.canAcquire("kb-shutdown-close")) {
                            log.warn("could not close the KB analyzer during shutdown; continuing with remaining resources", e);
                        }
                    }
                }
            }
        } else {
            log.info("KB stop resources retained until in-flight refreshes complete");
        }
    }

    private void releaseStateResources(TenantState state) {
        if (!state.resourcesClosed.compareAndSet(false, true)) {
            return;
        }
        Snapshot current = state.snapshot;
        state.snapshot = null;
        if (current != null) {
            current.retire();
        }
        KbInstanceDirectory instanceDirectory = state.instanceDirectory;
        if (instanceDirectory != null) {
            instanceDirectory.close();
        }
        if (state.source instanceof CachedKbSource cached) {
            cached.close();
        }
    }

    private void stopLeaderLease() {
        LeaderLease held = this.leaderLease;
        if (held == null) {
            return;
        }
        this.leaderLease = null;
        if (this.leaseService != null) {
            this.leaseService.stopDriving(held.lease());
            if (held.created()) {
                this.leaseService.release(held.lease());
            }
        }
    }

    private void awaitRefreshCompletion(TenantState state) {
        Duration waitBudget = this.properties.getKb().getRefreshWaitBudget();
        long deadline = System.nanoTime() + Math.max(1L, waitBudget.toNanos());
        try {
            synchronized (state.refreshMonitor) {
                while (state.reloadRunning.get()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        state.lastError = "KB stop wait exceeded budget " + waitBudget.toMillis()
                                + "ms; closing resources while refresh remains running";
                        log.warn("KB stop wait exceeded budget {}ms tenantId={}; refresh remains running",
                                waitBudget.toMillis(), state.tenantId);
                        return;
                    }
                    TimeUnit.NANOSECONDS.timedWait(state.refreshMonitor, remaining);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            state.lastError = "KB stop wait was interrupted; closing resources while refresh remains running";
            log.warn("KB stop wait interrupted tenantId={}; refresh remains running", state.tenantId, e);
        }
    }

    private void cancelSubmittedRefresh(TenantState state, RefreshSubmission submission) {
        if (submission != null) {
            cancelAwaitedRefresh(state, submission);
        }
    }

    private void clearReloadRunning(TenantState state) {
        synchronized (state.refreshMonitor) {
            state.reloadRunning.set(false);
            state.refreshMonitor.notifyAll();
        }
    }

    private void completeRefreshFuture() {
        if (this.stopFinalizeDone) {
            finalizeStopResourcesIfIdle();
        }
    }

    private void clearReloadRunning() {
        clearReloadRunning(st());
    }

    private static Runnable withClearedIdentity(Runnable task) {
        return () -> {
            try (RunIdentityScope.Scope ignored = RunIdentityScope.denied()) {
                task.run();
            }
        };
    }

    private static void cancelTask(Future<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    private void refreshAllQuietly() {
        for (TenantState state : List.copyOf(this.tenantStates.values())) {
            runWithState(state, () -> refreshQuietly(state));
        }
        if (!this.stopped && this.scheduleStore == null) {
            maybeRunInstanceCleanup(this.clock.getAsLong());
        }
    }

    private void pollAllQuietly() {
        for (TenantState state : List.copyOf(this.tenantStates.values())) {
            runWithState(state, () -> pollVersionQuietly(state));
        }
    }

    private void runWithState(TenantState state, Runnable action) {
        callWithState(state, () -> {
            action.run();
            return null;
        });
    }

    private <T> T callWithState(TenantState state, java.util.function.Supplier<T> action) {
        TenantState previous = this.currentState.get();
        this.currentState.set(state);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                this.currentState.remove();
            } else {
                this.currentState.set(previous);
            }
        }
    }

    private void refreshQuietly(TenantState state) {
        this.refreshWorker.set(true);
        try {
            runWithState(state, () -> isRefreshNowPerformed(false));
        } catch (Throwable e) {
            // doRefresh 已兜住业务失败；这里只兜"兜底逻辑自身"（绝不让定时线程死亡）
            log.warn("KB scheduled refresh threw unexpectedly (old index kept) tenantId={}", state.tenantId, e);
        } finally {
            this.refreshWorker.remove();
            completeRefreshFuture();
        }
    }

    /**
     * 其它实例发布新 corpus version 后，从本租户缓存清单重建；只把成功构建的版本记为已见。
     */
    private void pollVersionQuietly(TenantState state) {
        if (!(state.source instanceof CachedKbSource cached)) {
            return;
        }
        String version = cached.cachedCorpusVersion();
        if (version == null || Objects.equals(version, state.lastObservedVersion)) {
            return;
        }
        long now = this.clock.getAsLong();
        if (!Objects.equals(version, state.retryVersion)) {
            state.retryVersion = version;
            state.retryAttempts = 0;
            state.retryNotBeforeMillis = 0L;
        }
        if (state.retryAttempts >= MAX_VERSION_REBUILD_ATTEMPTS) {
            return;
        }
        if (now < state.retryNotBeforeMillis) {
            return;
        }
        refreshQuietly(state);
        if (Objects.equals(state.lastObservedVersion, version)) {
            resetSharedRebuildRetry(state);
            return;
        }
        recordSharedRebuildFailure(state, version, now);
    }

    /**
     * 第 {@code attempt} 次失败后的退避：{@code poll × attempt}，封顶定时刷新间隔（都用既有配置口径）。
     */
    private long backoffMillis(int attempt) {
        long poll = Math.max(1L, this.properties.getKb().getCache().getVersionPollInterval().toMillis());
        long cap = Math.max(poll, this.properties.getKb().getRefreshInterval().toMillis());
        return Math.min(cap, poll * Math.max(1, attempt));
    }

    // ---------------------------------------------------------------- shared cache coordination

    void runLeaderTickForTests() {
        leaderTickQuietly();
    }

    private void leaderTickQuietly() {
        if (this.stopped || this.scheduleStore == null || this.leaseService == null) {
            return;
        }
        try {
            LeaderLease leader = ensureLeaderLease();
            if (leader == null) {
                return;
            }
            long now = this.clock.getAsLong();
            List<KbScheduleStore.DueTenant> due = this.scheduleStore.dueBefore(now,
                    KbInstanceCleanup.MAX_INSTANCES_PER_SWEEP);
            for (KbScheduleStore.DueTenant entry : due) {
                if (this.stopped || !isLeaderHeld(leader)) {
                    return;
                }
                long deferMillis = SHARED_VERSION_CHECK_INTERVAL_MILLIS;
                try {
                    TenantState state = stateFor(entry.tenantId());
                    deferMillis = runWithStateValue(state, () -> processLeaderTenant(state, now));
                    this.tenantWorkFailures.remove(entry.tenantId());
                } catch (RuntimeException ex) {
                    int attempts = this.tenantWorkFailures.merge(entry.tenantId(), 1, Integer::sum);
                    deferMillis = Math.max(SHARED_VERSION_CHECK_INTERVAL_MILLIS, backoffMillis(attempts));
                    log.warn("KB shared leader tenant work failed tenantId={} attempts={} deferMs={} (old index kept)",
                            entry.tenantId(), attempts, deferMillis, ex);
                }
                if (this.stopped || !isLeaderHeld(leader)) {
                    return;
                }
                try {
                    this.scheduleStore.advanceDue(entry.tenantId(),
                            now + Math.max(SHARED_VERSION_CHECK_INTERVAL_MILLIS, deferMillis));
                } catch (RuntimeException ex) {
                    log.warn("KB shared leader advanceDue failed tenantId={} (will retry next tick)",
                            entry.tenantId(), ex);
                }
            }
            if (this.stopped || !isLeaderHeld(leader)) {
                return;
            }
            cleanupInactiveTenants(leader, now);
            if (this.stopped || !isLeaderHeld(leader)) {
                return;
            }
            maybeRunInstanceCleanup(now);
        } catch (RuntimeException ex) {
            log.warn("KB shared leader tick failed (old index kept)", ex);
        }
    }

    private LeaderLease ensureLeaderLease() {
        LeaderLease current = this.leaderLease;
        if (current != null) {
            LeaseService.Hold hold = this.leaseService.verifyHeld(current.lease().key(), current.lease().epoch(),
                    current.lease().owner());
            if (hold == LeaseService.Hold.HELD) {
                return current;
            }
            if (hold == LeaseService.Hold.LOST) {
                this.leaseService.stopDriving(current.lease());
                this.leaderLease = null;
            }
            return null;
        }
        synchronized (this.leaderLock) {
            if (this.stopped) {
                return null;
            }
            LeaseService.AcquireResult acquired = this.leaseService.acquireFenced(
                    KbScheduleStore.LEADER_LEASE_KEY, KbScheduleStore.LEADER_FENCE_KEY,
                    Duration.ofMillis(LEADER_TTL_MILLIS));
            if (acquired.outcome() != LeaseService.AcquireOutcome.ACQUIRED || acquired.lease() == null) {
                return null;
            }
            if (!acquired.created()) {
                return null;
            }
            LeaderLease candidate = new LeaderLease(acquired.lease(), true);
            try {
                this.leaseService.markDriving(candidate.lease(), () -> !this.stopped, null,
                        Duration.ofMillis(LEADER_TTL_MILLIS), Duration.ofMillis(LEADER_RENEW_INTERVAL_MILLIS));
            } catch (RuntimeException ex) {
                this.leaseService.release(candidate.lease());
                log.warn("KB leader lease renewal registration failed; released leader lease", ex);
                return null;
            }
            this.leaderLease = candidate;
            return candidate;
        }
    }

    private boolean isLeaderHeld(LeaderLease leader) {
        if (this.stopped || leader == null || this.leaseService == null) {
            return false;
        }
        LeaseService.Hold hold = this.leaseService.verifyHeld(leader.lease().key(), leader.lease().epoch(),
                leader.lease().owner());
        if (hold == LeaseService.Hold.HELD) {
            return true;
        }
        if (hold == LeaseService.Hold.LOST) {
            this.leaseService.stopDriving(leader.lease());
            if (this.leaderLease == leader) {
                this.leaderLease = null;
            }
        }
        return false;
    }

    private long processLeaderTenant(TenantState state, long nowMillis) {
        Long lastRefresh = this.scheduleStore.lastRefreshAt(state.tenantId);
        long refreshInterval = Math.max(1L, this.properties.getKb().getRefreshInterval().toMillis());
        boolean sourceDue = lastRefresh == null || nowMillis - lastRefresh >= refreshInterval;
        String shared = sharedCorpusVersion(state);
        if (sourceDue) {
            refreshInline(state, true);
            if (isSharedRefreshSatisfied(state)) {
                resetSharedRebuildRetry(state);
                return SHARED_VERSION_CHECK_INTERVAL_MILLIS;
            }
            String retryKey = retryKey(shared);
            ensureRetryKey(state, retryKey);
            recordSharedRebuildFailure(state, retryKey, nowMillis);
            return retryDeferMillis(state, nowMillis, refreshInterval);
        }
        boolean snapshotMissing = state.snapshot == null;
        boolean manifestMissing = StringUtils.isBlank(shared);
        if (snapshotMissing || manifestMissing) {
            String retryKey = retryKey(shared);
            if (!shouldAttemptSharedRebuild(state, retryKey, nowMillis)) {
                return retryDeferMillis(state, nowMillis, refreshInterval);
            }
            refreshInline(state, true);
            if (isSharedRefreshSatisfied(state)) {
                resetSharedRebuildRetry(state);
                return SHARED_VERSION_CHECK_INTERVAL_MILLIS;
            }
            recordSharedRebuildFailure(state, retryKey, nowMillis);
            return retryDeferMillis(state, nowMillis, refreshInterval);
        }
        if (Objects.equals(shared, state.lastObservedVersion)) {
            resetSharedRebuildRetry(state);
            return SHARED_VERSION_CHECK_INTERVAL_MILLIS;
        }
        if (!shouldAttemptSharedRebuild(state, shared, nowMillis)) {
            return retryDeferMillis(state, nowMillis, refreshInterval);
        }
        refreshInline(state, false);
        if (Objects.equals(shared, state.lastObservedVersion)) {
            resetSharedRebuildRetry(state);
            return SHARED_VERSION_CHECK_INTERVAL_MILLIS;
        }
        recordSharedRebuildFailure(state, shared, nowMillis);
        return retryDeferMillis(state, nowMillis, refreshInterval);
    }

    private boolean isSharedRefreshSatisfied(TenantState state) {
        if (state.snapshot == null || StringUtils.isNotBlank(state.lastError)) {
            return false;
        }
        if (state.source instanceof CachedKbSource) {
            return StringUtils.isNotBlank(sharedCorpusVersion(state));
        }
        return true;
    }

    private static String retryKey(String sharedVersion) {
        return StringUtils.isBlank(sharedVersion) ? MISSING_SHARED_VERSION_KEY : sharedVersion;
    }

    private String sharedCorpusVersion(TenantState state) {
        if (!(state.source instanceof CachedKbSource cached)) {
            return null;
        }
        try {
            return cached.cachedCorpusVersion();
        } catch (RuntimeException ex) {
            log.warn("KB shared corpus version read failed tenantId={}", state.tenantId, ex);
            return null;
        }
    }

    private void ensureRetryKey(TenantState state, String retryKey) {
        if (!Objects.equals(retryKey, state.retryVersion)) {
            state.retryVersion = retryKey;
            state.retryAttempts = 0;
            state.retryNotBeforeMillis = 0L;
        }
    }

    private boolean shouldAttemptSharedRebuild(TenantState state, String retryKey, long nowMillis) {
        ensureRetryKey(state, retryKey);
        if (state.retryAttempts >= MAX_VERSION_REBUILD_ATTEMPTS) {
            return false;
        }
        return nowMillis >= state.retryNotBeforeMillis;
    }

    private void resetSharedRebuildRetry(TenantState state) {
        state.retryVersion = null;
        state.retryAttempts = 0;
        state.retryNotBeforeMillis = 0L;
    }

    private void recordSharedRebuildFailure(TenantState state, String retryKey, long nowMillis) {
        if (!Objects.equals(retryKey, state.retryVersion)) {
            ensureRetryKey(state, retryKey);
        }
        state.retryAttempts++;
        state.retryNotBeforeMillis = nowMillis + backoffMillis(state.retryAttempts);
        if (state.retryAttempts == MAX_VERSION_REBUILD_ATTEMPTS) {
            log.warn("KB version {} failed to rebuild {} times in a row tenantId={}; auto-retry paused "
                            + "(old index kept, next attempt via scheduled refresh every {} or a new version)",
                    retryKey, state.retryAttempts, state.tenantId, this.properties.getKb().getRefreshInterval());
        }
    }

    private long retryDeferMillis(TenantState state, long nowMillis, long refreshInterval) {
        if (state.retryAttempts >= MAX_VERSION_REBUILD_ATTEMPTS) {
            return Math.max(SHARED_VERSION_CHECK_INTERVAL_MILLIS, refreshInterval);
        }
        return Math.max(SHARED_VERSION_CHECK_INTERVAL_MILLIS, state.retryNotBeforeMillis - nowMillis);
    }

    private boolean refreshInline(TenantState state, boolean force) {
        synchronized (state.refreshMonitor) {
            if (!isRefreshAdmissionAllowed(state)) {
                return false;
            }
        }
        KbSource.RefreshBudget budget = KbSource.RefreshBudget.within(this.properties.getKb().getRefreshWaitBudget());
        try {
            return runWithStateValue(state, () -> isRefreshPerformed(force, budget, null));
        } catch (RuntimeException ex) {
            state.lastError = "KB refresh failed; retry later";
            log.warn("KB inline refresh failed tenantId={} (old index kept)", state.tenantId, ex);
            return false;
        } finally {
            clearReloadRunning(state);
            completeRefreshFuture();
        }
    }

    private void cleanupInactiveTenants(LeaderLease leader, long nowMillis) {
        long cutoff = nowMillis - KbScheduleStore.ACTIVITY_TTL_MILLIS;
        List<KbScheduleStore.ActiveTenant> expired = this.scheduleStore.expiredActive(cutoff,
                KbInstanceCleanup.MAX_INSTANCES_PER_SWEEP);
        for (KbScheduleStore.ActiveTenant entry : expired) {
            if (this.stopped || !isLeaderHeld(leader)) {
                return;
            }
            if (this.scheduleStore.removeInactiveIfScore(entry.tenantId(), entry.score())) {
                this.tenantWorkFailures.remove(entry.tenantId());
            }
        }
    }

    private void noteTenantActivity(TenantState state) {
        if (this.scheduleStore == null) {
            return;
        }
        try {
            this.scheduleStore.registerActivity(state.tenantId, this.clock.getAsLong());
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("kb-schedule-activity")) {
                log.warn("KB real tenant activity registration failed tenantId={}", state.tenantId, ex);
            }
        }
    }

    private TenantState beginRealTenantRequest() {
        TenantState state = currentTenantState();
        if (this.scheduleStore == null || BooleanUtils.isTrue(this.refreshWorker.get())) {
            return state;
        }
        noteTenantActivity(state);
        convergeFromSharedVersion(state);
        return state;
    }

    private void convergeFromSharedVersion(TenantState state) {
        long now = this.clock.getAsLong();
        if (state.snapshot != null && state.lastSharedCheckOk
                && now - state.lastSharedCheckAtMillis < SHARED_VERSION_CHECK_INTERVAL_MILLIS) {
            return;
        }
        state.lastSharedCheckAtMillis = now;
        String shared = sharedCorpusVersion(state);
        boolean snapshotMissing = state.snapshot == null;
        boolean manifestMissing = StringUtils.isBlank(shared);
        boolean lazyRecovery = snapshotMissing || manifestMissing;
        String retryKey = lazyRecovery ? retryKey(shared) : shared;
        if (!lazyRecovery && Objects.equals(shared, state.lastObservedVersion)) {
            state.lastSharedCheckOk = true;
            resetSharedRebuildRetry(state);
            return;
        }
        if (!shouldAttemptSharedRebuild(state, retryKey, now)) {
            state.lastSharedCheckOk = false;
            return;
        }
        performRequestRefresh(state, lazyRecovery);
        if (Objects.equals(shared, state.lastObservedVersion) && !lazyRecovery) {
            resetSharedRebuildRetry(state);
        } else if (isSharedRefreshSatisfied(state)) {
            resetSharedRebuildRetry(state);
        } else {
            recordSharedRebuildFailure(state, retryKey, now);
        }
        state.lastSharedCheckOk = isSharedRefreshSatisfied(state);
    }

    private boolean performRequestRefresh(TenantState state, boolean force) {
        return runWithStateValue(state, () -> isRefreshNowPerformedWithState(state, force));
    }

    private <T> T runWithStateValue(TenantState state, java.util.function.Supplier<T> action) {
        return callWithState(state, action);
    }

    private void maybeRunInstanceCleanup(long nowMillis) {
        if (this.stopped) {
            return;
        }
        boolean intervalElapsed = this.lastCleanupSweepStartMillis == Long.MIN_VALUE
                || nowMillis - this.lastCleanupSweepStartMillis >= INSTANCE_CLEANUP_INTERVAL_MILLIS;
        if (!this.cleanupMorePending && !intervalElapsed) {
            return;
        }
        if (intervalElapsed) {
            this.lastCleanupSweepStartMillis = nowMillis;
        }
        KbSource.RefreshBudget budget = KbSource.RefreshBudget.within(this.properties.getKb().getRefreshWaitBudget());
        try {
            KbInstanceCleanup.SweepResult result = this.instanceCleanup.sweep(
                    Path.of(this.properties.getKb().getIndexDir()).toAbsolutePath().normalize(), budget);
            this.cleanupMorePending = result.more();
        } catch (RuntimeException ex) {
            log.warn("KB stale instance directory cleanup failed (directories kept)", ex);
        }
    }

    int runInstanceCleanupOnce(KbSource.RefreshBudget budget) {
        KbInstanceCleanup.SweepResult result = this.instanceCleanup.sweep(
                Path.of(this.properties.getKb().getIndexDir()).toAbsolutePath().normalize(), budget);
        this.cleanupMorePending = result.more();
        return result.deleted();
    }

    // ---------------------------------------------------------------- refresh

    /**
     * 单飞刷新；管理端点按 refresh-wait-budget 有界等待，工作线程仅在可控点停止，不硬中断底层 I/O。
     *
     * @return true = 本次真的重建了索引；false = 未变化、已有刷新在飞、超时或失败
     */
    public boolean refreshNow() {
        return isRefreshNowPerformed();
    }

    public boolean refreshNow(boolean force) {
        return isRefreshNowPerformed(force);
    }

    public boolean isRefreshNowPerformed() {
        return isRefreshNowPerformed(false);
    }

    public boolean isRefreshNowPerformed(boolean force) {
        TenantState state = currentTenantState();
        if (this.scheduleStore != null && !BooleanUtils.isTrue(this.refreshWorker.get())) {
            noteTenantActivity(state);
        }
        return isRefreshNowPerformedWithState(state, force);
    }

    private boolean isRefreshNowPerformedWithState(TenantState state, boolean force) {
        return isRefreshNowPerformedBound(state, force);
    }

    private boolean isRefreshNowPerformedBound(TenantState state, boolean force) {
        Duration refreshWaitBudget = this.properties.getKb().getRefreshWaitBudget();
        KbSource.RefreshBudget budget = KbSource.RefreshBudget.within(refreshWaitBudget);
        if (this.scheduler == null || BooleanUtils.isTrue(this.refreshWorker.get())) {
            synchronized (state.refreshMonitor) {
                if (!isRefreshAdmissionAllowed(state)) {
                    return false;
                }
            }
            return isRefreshPerformed(force, budget);
        }

        RefreshSubmission submission;
        synchronized (state.refreshMonitor) {
            if (!isRefreshAdmissionAllowed(state)) {
                return false;
            }
            submission = submitRefresh(state, force, budget);
        }
        if (submission == null) {
            return false;
        }
        return isRefreshAwaited(state, submission, refreshWaitBudget, budget);
    }

    private boolean isRefreshAdmissionAllowed(TenantState state) {
        return enabled() && !this.stopped && state.reloadRunning.compareAndSet(false, true);
    }

    private RefreshSubmission submitRefresh(TenantState state, boolean force, KbSource.RefreshBudget budget) {
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean waitBudgetReported = new AtomicBoolean();
        try {
            Future<Boolean> task = this.scheduler.submit(() -> callWithState(state, () -> {
                try {
                    synchronized (state.refreshMonitor) {
                        if (cancelled.get()) {
                            return false;
                        }
                        started.set(true);
                    }
                    return isRefreshPerformed(force, budget, waitBudgetReported);
                } finally {
                    completeRefreshFuture();
                }
            }));
            RefreshSubmission submission = new RefreshSubmission(task, started, cancelled, waitBudgetReported);
            state.submittedRefresh = submission;
            return submission;
        } catch (RejectedExecutionException e) {
            clearReloadRunning(state);
            state.lastError = "KB refresh executor is stopped";
            if (LogSampling.canAcquire("kb-refresh-rejected")) {
                log.warn("KB refresh executor is stopped; the refresh request was rejected", e);
            }
            return null;
        }
    }

    private boolean isRefreshAwaited(TenantState state, RefreshSubmission submission, Duration refreshWaitBudget,
                                     KbSource.RefreshBudget budget) {
        long waitNanos;
        try {
            waitNanos = budget.remaining().toNanos();
        } catch (KbSourceException e) {
            return waitBudgetExceeded(state, submission, refreshWaitBudget, e);
        }
        try {
            return submission.task.get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return waitBudgetExceeded(state, submission, refreshWaitBudget, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelAwaitedRefresh(state, submission);
            state.lastError = "KB reload wait was interrupted";
            if (LogSampling.canAcquire("kb-refresh-wait-interrupted")) {
                log.warn("interrupted while waiting for the KB refresh; the reload was cancelled", e);
            }
            return false;
        } catch (ExecutionException | CancellationException e) {
            if (e instanceof CancellationException && !submission.started.get()) {
                clearReloadRunning(state);
            }
            state.lastError = "KB refresh failed; retry later";
            log.warn("KB refresh execution failed", ObjectUtils.getIfNull(e.getCause(), e));
            return false;
        }
    }

    private boolean waitBudgetExceeded(TenantState state, RefreshSubmission submission, Duration refreshWaitBudget,
                                       Throwable cause) {
        submission.waitBudgetReported().set(true);
        boolean cancelledBeforeExecution = cancelAwaitedRefresh(state, submission);
        state.lastError = "KB reload wait exceeded budget " + refreshWaitBudget.toMillis()
                + "ms; running I/O was not forcibly interrupted";
        if (cancelledBeforeExecution) {
            log.warn("KB refresh wait exceeded budget {}ms; queued refresh was cancelled before execution",
                    refreshWaitBudget.toMillis(), cause);
        } else {
            log.warn("KB refresh wait exceeded budget {}ms; running refresh was not forcibly interrupted",
                    refreshWaitBudget.toMillis(), cause);
        }
        return false;
    }

    private boolean cancelAwaitedRefresh(TenantState state, RefreshSubmission submission) {
        synchronized (state.refreshMonitor) {
            submission.cancelled.set(true);
            if (submission.task.cancel(false) && !submission.started.get()) {
                clearReloadRunning(state);
                return true;
            }
            return false;
        }
    }

    private boolean isRefreshPerformed(boolean force, KbSource.RefreshBudget budget) {
        return isRefreshPerformed(force, budget, null);
    }

    private boolean isRefreshPerformed(boolean force, KbSource.RefreshBudget budget,
                                       AtomicBoolean waitBudgetReported) {
        TenantState state = st();
        if (this.scheduleStore != null) {
            try {
                this.scheduleStore.touchLastRefreshAttempt(state.tenantId, this.clock.getAsLong());
            } catch (RuntimeException ex) {
                log.warn("KB last-refresh attempt timestamp update failed tenantId={}", state.tenantId, ex);
            }
        }
        this.refreshWorker.set(true);
        state.lastRefreshAt = Instant.now();
        Path buildDir = null;
        try {
            KbSource.ManifestFetch fetched = state.source.fetchManifest(state.lastEtag, force, budget);
            if (fetched.notModified()) {
                if (fetched.etag() != null) {
                    state.lastEtag = fetched.etag();
                }
                state.consecutiveFailures = 0;
                state.lastError = "";
                markObservedVersion(fetched);
                return false;
            }
            KbManifest manifest = fetched.manifest();
            if (manifest == null) {
                throw new KbSourceException("Knowledge source returned no manifest");
            }
            manifest.validate();

            Snapshot old = state.snapshot;
            Map<String, KbDoc> nextDocs = collectDocs(manifest, fetched, old, budget);
            if (old != null && isSameDocuments(old, nextDocs)
                    && Objects.equals(old.manifest.version(), manifest.version())) {
                state.lastEtag = fetched.etag();
                state.consecutiveFailures = 0;
                state.lastError = "";
                markObservedVersion(fetched);
                return false;
            }
            budget.check();
            buildDir = newBuildDir(budget);
            return isSnapshotPublished(manifest, nextDocs, buildDir, fetched, budget);
        } catch (Exception e) {
            handleRefreshFailure(e, buildDir, budget, waitBudgetReported != null && waitBudgetReported.get());
            return false;
        } finally {
            this.refreshWorker.remove();
            clearReloadRunning(state);
        }
    }

    private Map<String, KbDoc> collectDocs(KbManifest manifest, KbSource.ManifestFetch fetched, Snapshot old,
                                           KbSource.RefreshBudget budget) throws Exception {
        TenantState state = st();
        Map<String, KbDoc> nextDocs = new LinkedHashMap<>();
        for (KbDocMeta meta : manifest.docs()) {
            budget.check();
            KbDoc previous = old == null ? null : old.docs.get(meta.id());
            if (previous != null && isSameSha(previous.meta().sha(), meta.sha())) {
                nextDocs.put(meta.id(), Objects.equals(previous.meta(), meta) ? previous : previous.withMeta(meta));
                continue;
            }
            String rawContent = fetched.contentFor(meta.id());
            if (rawContent == null) {
                rawContent = state.source.fetchContent(meta, budget);
            }
            String content = MarkdownChunker.normalize(rawContent);
            String actualSha = KbHashing.sha256Text(content);
            if (StringUtils.isNotBlank(meta.sha()) && !meta.sha().equalsIgnoreCase(actualSha)) {
                throw new KbSourceException("KB content SHA-256 (BOM stripped, LF normalized) does not match manifest: " + meta.id());
            }
            KbDocMeta effectiveMeta = StringUtils.isBlank(meta.sha()) ? meta.withSha(actualSha) : meta;
            List<KbSection> sections = MarkdownChunker.sections(content, effectiveMeta.title());
            List<KbChunk> chunks = MarkdownChunker.chunk(effectiveMeta.id(), effectiveMeta.title(), content,
                    this.properties.getKb().getChunkMinChars(), this.properties.getKb().getChunkMaxChars());
            budget.check();
            nextDocs.put(meta.id(), new KbDoc(effectiveMeta, content, sections, chunks));
        }
        return nextDocs;
    }

    private boolean isSnapshotPublished(KbManifest manifest, Map<String, KbDoc> nextDocs, Path buildDir,
                                        KbSource.ManifestFetch fetched, KbSource.RefreshBudget budget) throws Exception {
        TenantState state = st();
        Snapshot built = buildSnapshot(manifest, nextDocs, buildDir, budget);
        if (this.stopped) {
            built.retire();
            return false;
        }
        Snapshot previous = state.snapshot;
        state.snapshot = built;
        state.lastEtag = fetched.etag();
        state.consecutiveFailures = 0;
        state.lastError = "";
        markObservedVersion(fetched);
        if (previous != null) {
            previous.retire();
        }
        log.info("Business KB index rebuilt tenantId={}: docs={} chunks={} source={} dir={}", state.tenantId,
                MapUtils.size(nextDocs), built.chunkCount, state.source.kind(), buildDir.getFileName());
        return true;
    }

    private void handleRefreshFailure(Exception e, Path buildDir, KbSource.RefreshBudget budget,
                                      boolean waitBudgetReported) {
        TenantState state = st();
        boolean waitBudget = waitBudgetReported || isWaitBudgetExceeded(e);
        if (!waitBudget || isWaitBudgetExceeded(e)) {
            state.lastError = waitBudget ? waitBudgetFailureMessage(e) : "KB refresh failed; retry later";
        }
        state.consecutiveFailures++;
        if ((state.consecutiveFailures - 1) % FAILURE_WARN_EVERY == 0) {
            log.warn("KB refresh failed tenantId={} (old index kept, search surface unchanged; consecutive failure #{})",
                    state.tenantId, state.consecutiveFailures, e);
        }
        if (buildDir != null) {
            try {
                deleteRecursively(buildDir, budget);
            } catch (KbSourceException cleanupError) {
                if (!waitBudget) {
                    state.lastError = "KB refresh failed; retry later";
                }
                log.warn("KB build cleanup failed", cleanupError);
            }
        }
    }

    private static boolean isWaitBudgetExceeded(Exception e) {
        return e instanceof KbSourceException && e.getMessage() != null
                && e.getMessage().contains("wait exceeded budget");
    }

    private static String waitBudgetFailureMessage(Exception e) {
        return StringUtils.isNotBlank(e.getMessage()) ? e.getMessage()
                : "KB refresh wait exceeded budget; underlying I/O may not be interruptible";
    }

    private void markObservedVersion(KbSource.ManifestFetch fetched) {
        if (StringUtils.isNotBlank(fetched.corpusVersion())) {
            st().lastObservedVersion = fetched.corpusVersion();
        }
    }

    private Path newBuildDir(KbSource.RefreshBudget budget) throws Exception {
        TenantState state = st();
        KbInstanceDirectory instanceDirectory = ensureInstanceDirectory(state);
        Path instanceDir = instanceDirectory.dir();
        budget.check();
        cleanupStaleBuildDirs(instanceDir, budget);
        budget.check();
        return Files.createDirectories(instanceDir.resolve("build-" + UUID.randomUUID()));
    }

    private void cleanupStaleBuildDirs(Path instanceDir, KbSource.RefreshBudget budget) throws KbSourceException {
        Snapshot snapshot = st().snapshot;
        Path live = snapshot == null ? null : snapshot.dir;
        try (Stream<Path> children = Files.list(instanceDir)) {
            for (Path path : (Iterable<Path>) children::iterator) {
                budget.check();
                if (Files.isDirectory(path) && Strings.CS.startsWith(path.getFileName().toString(), "build-")
                        && (live == null || !path.equals(live))) {
                    deleteRecursively(path, budget);
                }
            }
            budget.check();
        } catch (IOException e) {
            // 仅清理当前 instance 自己的旧 build；失败不影响当前索引，下一轮重试。
            if (LogSampling.canAcquire("kb-cleanup-stale-build-dir")) {
                log.warn("could not clean a stale KB build directory; the next refresh will retry", e);
            }
        }
    }

    private Snapshot buildSnapshot(KbManifest manifest, Map<String, KbDoc> docs, Path buildDir,
                                   KbSource.RefreshBudget budget) throws Exception {
        budget.check();
        Directory directory = FSDirectory.open(buildDir);
        DirectoryReader reader = null;
        try {
            writeDocuments(docs, directory, budget);
            reader = DirectoryReader.open(directory);
            budget.check();
            Map<String, KbTermEntry> terms = buildTermIndex(manifest, docs, budget);
            budget.check();
            return new Snapshot(manifest, docs, reader, directory, buildDir, terms);
        } catch (Exception e) {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                    // 构建失败路径：清理优先（关闭失败不掩盖原始构建异常）
                    if (LogSampling.canAcquire("kb-close-reader-on-failure")) {
                        log.warn("could not close the KB index reader while handling a build failure", ignored);
                    }
                }
            }
            try {
                directory.close();
            } catch (IOException ignored) {
                // 同上（关闭失败不掩盖原始构建异常）
                if (LogSampling.canAcquire("kb-close-dir-on-failure")) {
                    log.warn("could not close the KB index directory while handling a build failure", ignored);
                }
            }
            throw e;
        }
    }

    private void writeDocuments(Map<String, KbDoc> docs, Directory directory, KbSource.RefreshBudget budget)
            throws Exception {
        budget.check();
        IndexWriterConfig config = new IndexWriterConfig(this.analyzer);
        config.setSimilarity(new BM25Similarity());
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
        try (IndexWriter writer = new IndexWriter(directory, config)) {
            for (KbDoc doc : docs.values()) {
                budget.check();
                String aliases = StringUtils.join(doc.meta().aliases(), " ");
                String aliasesEn = StringUtils.join(doc.meta().aliasesEn(), " ");
                String tags = StringUtils.join(doc.meta().tags(), " ");
                for (KbChunk chunk : doc.chunks()) {
                    budget.check();
                    Document document = new Document();
                    document.add(new StringField(F_DOC_ID, doc.meta().id(), Field.Store.YES));
                    document.add(new TextField(F_TITLE, doc.meta().title(), Field.Store.YES));
                    document.add(new TextField(F_SECTION, chunk.sectionPath(), Field.Store.YES));
                    document.add(new TextField(F_ALIASES, aliases, Field.Store.NO));
                    document.add(new TextField(F_ALIASES_EN, aliasesEn, Field.Store.NO));
                    document.add(new TextField(F_TAGS, tags, Field.Store.NO));
                    document.add(new StringField(F_UPDATED, nullSafe(doc.meta().updatedAt()), Field.Store.YES));
                    // 正文入索引的文本带章节路径前缀（定稿要求），展示/摘要仍用不带前缀的 body
                    document.add(new TextField(F_BODY, chunk.indexText(), Field.Store.YES));
                    writer.addDocument(document);
                }
            }
            budget.check();
            // commit/close 不可硬中断；等待方独立超时，工作线程只在下一可控点停止。
            writer.commit();
        }
        budget.check();
    }

    private Map<String, KbTermEntry> buildTermIndex(KbManifest manifest, Map<String, KbDoc> docs,
                                                    KbSource.RefreshBudget budget) throws KbSourceException {
        Map<String, KbTermEntry> index = new LinkedHashMap<>();
        for (KbDocMeta meta : manifest.docs()) {
            budget.check();
            KbDoc doc = docs.get(meta.id());
            if (doc == null) {
                continue;
            }
            for (KbTerm term : meta.terms()) {
                KbTermEntry entry = new KbTermEntry(term.answer(), meta.id(), meta.title(),
                        term.section(), meta.updatedAt());
                addTerm(index, term.name(), entry);
                for (String alias : term.aliases()) {
                    addTerm(index, alias, entry);
                }
            }
            // 文档级别名：答案回落到摘要/标题（"费率表"这类叫法至少能指向正确文档）
            KbTermEntry docEntry = new KbTermEntry(meta.displaySummary(), meta.id(), meta.title(),
                    null, meta.updatedAt());
            for (String alias : meta.aliases()) {
                addTerm(index, alias, docEntry);
            }
        }
        return index;
    }

    private static void addTerm(Map<String, KbTermEntry> index, String raw, KbTermEntry entry) {
        String normalized = KbText.normalizeTerm(raw);
        if (StringUtils.isEmpty(normalized)) {
            return;
        }
        // 先登记者优先（术语级在前、文档级别名在后），避免后登记的文档别名覆盖明确术语
        index.putIfAbsent(normalized, entry);
    }

    // ---------------------------------------------------------------- search

    public KbSearchResult search(String query, Integer topK) {
        beginRealTenantRequest();
        if (!enabled()) {
            return KbSearchResult.disabled();
        }
        String trimmed = StringUtils.stripToEmpty(query);
        if (StringUtils.isEmpty(trimmed)) {
            return KbSearchResult.invalid("Search query is required; provide a business term, section name, or question");
        }
        Snapshot acquired = acquire();
        if (acquired == null) {
            return KbSearchResult.notReady();
        }
        try {
            List<String> terms = analyzeTerms(trimmed);
            if (CollectionUtils.isEmpty(terms) || terms.stream().allMatch(StringUtils::isBlank)) {
                return KbSearchResult.invalid("Search query has no searchable content because it contains only punctuation or stop words; add business keywords");
            }
            int limit = effectiveTopK(topK);
            RankedResult ranked = rankHits(acquired, terms, limit);
            if (CollectionUtils.isEmpty(ranked.hits())) {
                return KbSearchResult.noMatch(terms, suggestTitles(trimmed));
            }
            return toSearchResult(ranked, limit, terms);
        } catch (Exception e) {
            log.error("KB search failed", e);
            return KbSearchResult.error("Knowledge base search failed; retry later");
        } finally {
            acquired.release();
        }
    }

    private RankedResult rankHits(Snapshot acquired, List<String> terms, int limit) throws IOException {
        Query parsed = buildQuery(terms);
        TopDocs topDocs = acquired.searcher.search(parsed, Math.max(limit * SEARCH_OVERFETCH, 20));
        Map<String, ScoredHit> deduped = new LinkedHashMap<>();
        float topScore = 0f;
        for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
            topScore = Math.max(topScore, scoreDoc.score);
            Document stored = acquired.searcher.storedFields().document(scoreDoc.doc);
            String docId = stored.get(F_DOC_ID);
            if (docId == null || deduped.containsKey(docId)) {
                continue;
            }
            String section = stored.get(F_SECTION);
            String body = stored.get(F_BODY);
            KbSearchHit hit = new KbSearchHit(docId, stored.get(F_TITLE), section,
                    KbText.snippet(stripPathPrefix(body, section), terms, 160),
                    nullSafe(stored.get(F_UPDATED)), KbSearchHit.LOW);
            deduped.put(docId, new ScoredHit(hit, scoreDoc.score));
        }
        List<ScoredHit> ranked = new ArrayList<>(deduped.values());
        if (CollectionUtils.size(ranked) > limit) {
            ranked = new ArrayList<>(ranked.subList(0, limit));
        }
        return new RankedResult(ranked, topScore);
    }

    private KbSearchResult toSearchResult(RankedResult ranked, int limit, List<String> terms) {
        List<KbSearchHit> hits = new ArrayList<>(CollectionUtils.size(ranked.hits()));
        boolean lowConfidence = CollectionUtils.size(ranked.hits()) <= 2;
        float highThreshold = ranked.topScore() * (float) this.properties.getKb().getMatchHighRatio();
        float mediumThreshold = ranked.topScore() * (float) this.properties.getKb().getMatchMediumRatio();
        for (ScoredHit scored : ranked.hits()) {
            KbSearchHit hit = scored.hit;
            String match = lowConfidence ? KbSearchHit.LOW
                    : scored.score >= highThreshold ? KbSearchHit.HIGH
                    : scored.score >= mediumThreshold ? KbSearchHit.MEDIUM : KbSearchHit.LOW;
            hits.add(new KbSearchHit(hit.docId(), hit.title(), hit.section(), hit.snippet(),
                    hit.updatedAt(), match));
        }
        return lowConfidence ? KbSearchResult.lowConfidence(hits, terms)
                : KbSearchResult.ok(hits, terms);
    }

    private record RankedResult(List<ScoredHit> hits, float topScore) {
    }

    /**
     * 多字段 OR 查询（不引入 lucene-queryparser：依赖面只保留 core + analysis-common + smartcn）。
     *
     * <p>每个分析后的词在各字段上各生成一个 {@link TermQuery} 并按字段权重 {@link BoostQuery}
     * （标题 3 / 章节 2 / 别名 4 / 标签 1 / 正文 1）。词间是 OR —— 中文查询经 smartcn 切出多个词，
     * 要求全部命中会把"区域费率怎么计算"这类自然问句挡在门外；排序交给 BM25。
     */
    private Query buildQuery(List<String> terms) {
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (String term : terms) {
            for (Map.Entry<String, Float> field : BOOSTS.entrySet()) {
                Query clause = new TermQuery(new Term(field.getKey(), term));
                builder.add(new BoostQuery(clause, field.getValue()), BooleanClause.Occur.SHOULD);
            }
        }
        return builder.build();
    }

    private List<String> analyzeTerms(String query) throws IOException {
        Set<String> terms = new LinkedHashSet<>();
        try (TokenStream stream = this.analyzer.tokenStream(F_BODY, query)) {
            CharTermAttribute term = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                String value = StringUtils.strip(term.toString());
                if (!StringUtils.isEmpty(value)) {
                    terms.add(value);
                }
                if (CollectionUtils.size(terms) >= 10) {
                    break;
                }
            }
            stream.end();
        }
        return CollectionUtils.isEmpty(terms) ? List.of() : new ArrayList<>(terms);
    }

    private static String stripPathPrefix(String body, String section) {
        if (body == null) {
            return "";
        }
        if (section != null && Strings.CS.startsWith(body, section + "\n")) {
            return Strings.CS.removeStart(body, section + "\n");
        }
        return body;
    }

    /**
     * 0 命中时的近似标题（<b>只给标题文本</b>，按字面二元组重合度排序；始终给 2–3 个可读入口）。
     *
     * <p>为什么不再拼 {@code id（title）}：真机 run 40220039653 的 K-10 —— 英文查询
     * {@code flurbox quota} 0 命中，候选串里的 doc_id 字母（{@code ta}/{@code qu}/{@code bo}）
     * 与 query 的二元组相撞，把 region-tariff / tariff-boundary / data-quality 顶到前 3；
     * 模型逐字复述了这些候选 doc_id；原文同时明确它们只是近似标题、并非命中。候选只服务"换词重查"，
     * 不需要也不应该携带可引用的 doc_id。
     */
    private List<String> suggestTitles(String query) {
        Snapshot current = st().snapshot;
        if (current == null) {
            return List.of();
        }
        List<String> titles = current.manifest.docs().stream().map(KbDocMeta::title).toList();
        List<String> ranked = new ArrayList<>(titles);
        ranked.sort(Comparator.comparingDouble((String title) -> overlap(query, title)).reversed());
        int count = Math.min(3, CollectionUtils.size(ranked));
        return count == 0 ? List.of() : new ArrayList<>(ranked.subList(0, count));
    }

    /**
     * 字面二元组重合度（0–1）；只对标题计算，用于"近似标题"排序，不参与命中判定。
     */
    static double overlap(String query, String title) {
        Set<String> queryGrams = bigrams(KbText.normalizeTerm(query));
        Set<String> titleGrams = bigrams(KbText.normalizeTerm(title));
        if (CollectionUtils.isEmpty(queryGrams) || CollectionUtils.isEmpty(titleGrams)) {
            return 0;
        }
        long common = queryGrams.stream().filter(titleGrams::contains).count();
        return (double) common / CollectionUtils.size(queryGrams);
    }

    private static Set<String> bigrams(String text) {
        Set<String> grams = new HashSet<>();
        String normalized = RegExUtils.replaceAll(text, "\\s+", "");
        for (int i = 0; i + 1 < StringUtils.length(normalized); i++) {
            grams.add(normalized.substring(i, i + 2));
        }
        if (StringUtils.length(normalized) == 1) {
            grams.add(normalized);
        }
        return grams;
    }

    // ---------------------------------------------------------------- read

    public KbReadResult readDoc(String docId, String section, Integer offset, Integer maxChars) {
        return readDoc(docId, section, offset, maxChars, 0);
    }

    /**
     * 按 offset 读一页；{@code maxRows} 是<b>本页正文的行数上限</b>（0 = 不限）。
     *
     * <p>行预算与模型侧 {@code app.ai.result-budget.model.max-rows} 同源（由调用方
     * {@code KbTools} 从限流器取数）：<b>在行边界上切页</b>，于是 {@code next_offset} 恰好是
     * "这一页最后一个可见字符"的下一位 —— 模型照 next_offset 翻页不会跳读（L-87）。
     * 先按字符切、再按行切，两者谁先到就按谁切；空页不会发生（至少前进 1 字符）。
     */
    public KbReadResult readDoc(String docId, String section, Integer offset, Integer maxChars, int maxRows) {
        beginRealTenantRequest();
        if (!enabled()) {
            return KbReadResult.disabled();
        }
        if (StringUtils.isBlank(docId)) {
            return KbReadResult.docNotFound("", List.of());
        }
        Snapshot acquired = acquire();
        if (acquired == null) {
            return KbReadResult.notReady();
        }
        try {
            KbDoc doc = acquired.docs.get(StringUtils.strip(docId));
            if (doc == null) {
                return KbReadResult.docNotFound(docId, docCandidates(acquired, docId));
            }
            int limit = effectiveMaxChars(maxChars);
            int from = offset == null || offset < 0 ? 0 : offset;
            KbSection target = null;
            if (StringUtils.isNotBlank(section)) {
                SectionMatch match = resolveSection(doc, section);
                if (match.section == null) {
                    return KbReadResult.sectionNotFound(docId, doc.meta().title(), section,
                            match.candidates);
                }
                target = match.section;
            }
            return readPage(doc, target, from, limit, maxRows);
        } catch (Exception e) {
            log.error("KB document read failed", e);
            return KbReadResult.error("Knowledge base read failed; retry later");
        } finally {
            acquired.release();
        }
    }

    private static KbReadResult readPage(KbDoc doc, KbSection target, int from, int limit, int maxRows) {
        int scopeStart = target == null ? 0 : Math.min(target.bodyOffset(), StringUtils.length(doc.content()));
        int scopeEnd = target == null ? StringUtils.length(doc.content())
                : Math.min(Math.max(target.endOffset(), scopeStart), StringUtils.length(doc.content()));
        int scopeLength = scopeEnd - scopeStart;
        if (from > scopeLength) {
            from = scopeLength;
        }
        boolean firstScreen = target == null && from == 0;
        int effectiveLimit = firstScreen ? Math.min(limit, FIRST_SCREEN_CHARS) : limit;
        int to = Math.min(scopeLength, from + effectiveLimit);
        if (maxRows > 0) {
            int cut = rowAlignedEnd(doc.content(), scopeStart + from, scopeStart + to, maxRows);
            to = Math.max(from, cut - scopeStart);
            if (to == from && from < scopeLength) {
                to = Math.min(scopeLength, from + 1);
            }
        }
        String text = doc.content().substring(scopeStart + from, scopeStart + to);
        boolean truncated = to < scopeLength;
        int nextOffset = truncated ? to : -1;
        List<String> toc = firstScreen ? doc.sections().stream().map(s -> s.tocLine()).toList()
                : List.of();
        return KbReadResult.ok(doc.meta().id(), doc.meta().title(),
                target == null ? null : target.path(), text, toc, truncated, nextOffset);
    }

    /**
     * 在行边界上切到前 {@code maxRows} 行，返回<b>绝对结束下标</b>（不含）。
     *
     * <p>行数口径 = 换行符数 + 1（与 {@code ToolResultLimiter} 的 {@code rowsOf} 同一把尺子）。
     * 切点落在第 {@code maxRows} 个换行符之前 ⇒ 本页恰好 {@code maxRows} 行。
     * 窗口内行数不足时返回 {@code end}（整段都要）。
     */
    private static int rowAlignedEnd(String content, int start, int end, int maxRows) {
        int newlines = 0;
        for (int i = start; i < end; i++) {
            if (content.charAt(i) != '\n') {
                continue;
            }
            if (newlines + 1 >= maxRows) {
                // 至少前进 1 字符：绝不返回空页（否则 next_offset 原地不动、翻页死循环）
                return i > start ? i : Math.min(end, start + 1);
            }
            newlines++;
        }
        return end;
    }

    private SectionMatch resolveSection(KbDoc doc, String section) {
        String wanted = StringUtils.strip(section);
        KbSection exact = null;
        List<KbSection> suffixMatches = new ArrayList<>();
        for (KbSection candidate : doc.sections()) {
            if (Strings.CS.equals(candidate.path(), wanted) || Strings.CS.equals(candidate.title(), wanted)) {
                exact = candidate;
                break;
            }
            if (Strings.CS.endsWith(candidate.path(), " > " + wanted)) {
                suffixMatches.add(candidate);
            }
        }
        if (exact != null) {
            return new SectionMatch(exact, List.of());
        }
        if (CollectionUtils.size(suffixMatches) == 1) {
            return new SectionMatch(suffixMatches.getFirst(), List.of());
        }
        List<String> candidates = (CollectionUtils.isEmpty(suffixMatches) ? nearSections(doc, wanted)
                : suffixMatches.stream().map(KbSection::path).toList());
        return new SectionMatch(null, candidates);
    }

    private static List<String> nearSections(KbDoc doc, String wanted) {
        List<KbSection> ranked = new ArrayList<>(doc.sections());
        ranked.sort(Comparator.comparingDouble((KbSection s) -> overlap(wanted, s.path())).reversed());
        return ranked.stream().limit(3).map(KbSection::path).toList();
    }

    private List<String> docCandidates(Snapshot snapshot, String docId) {
        List<KbDocMeta> metas = new ArrayList<>(snapshot.manifest.docs());
        metas.sort(Comparator.comparingDouble((KbDocMeta meta) -> overlap(docId, meta.id() + meta.title())).reversed());
        return metas.stream().limit(3).map(meta -> meta.id() + "（" + meta.title() + "）").toList();
    }

    // ---------------------------------------------------------------- lookup

    public KbLookupResult lookup(String term) {
        beginRealTenantRequest();
        String normalized = KbText.normalizeTerm(term);
        if (!enabled()) {
            return KbLookupResult.disabled(nullSafe(term), normalized);
        }
        if (StringUtils.isEmpty(normalized)) {
            return KbLookupResult.error(nullSafe(term), normalized, "Term is required; provide a formal or colloquial term");
        }
        Snapshot acquired = acquire();
        if (acquired == null) {
            return KbLookupResult.notReady(nullSafe(term), normalized);
        }
        try {
            KbTermEntry entry = acquired.terms.get(normalized);
            if (entry == null) {
                List<String> suggestions = new ArrayList<>(acquired.terms.keySet());
                suggestions.sort(Comparator.comparingDouble((String key) -> overlap(normalized, key)).reversed());
                return KbLookupResult.miss(nullSafe(term), normalized,
                        suggestions.stream().limit(3).toList());
            }
            return KbLookupResult.hit(nullSafe(term), normalized, entry.answer, entry.docId,
                    entry.title, entry.section, entry.updatedAt);
        } catch (Exception e) {
            log.error("KB term lookup failed", e);
            return KbLookupResult.error(nullSafe(term), normalized, "Knowledge base term lookup failed; retry later");
        } finally {
            acquired.release();
        }
    }

    // ---------------------------------------------------------------- accessors

    public boolean enabled() {
        return this.properties.getKb().isEnabled();
    }

    public boolean ready() {
        return isReady();
    }

    public boolean isReady() {
        beginRealTenantRequest();
        return st().snapshot != null;
    }

    public KbStatus status() {
        TenantState state = beginRealTenantRequest();
        Snapshot current = state.snapshot;
        if (!enabled()) {
            return new KbStatus(false, false, state.source.kind(), "", 0, 0, null, state.lastRefreshAt, "");
        }
        if (current == null) {
            return new KbStatus(true, false, state.source.kind(), "", 0, 0, null, state.lastRefreshAt,
                    state.lastError);
        }
        return new KbStatus(true, true, state.source.kind(), current.manifest.version(),
                MapUtils.size(current.docs), current.chunkCount, current.builtAt, state.lastRefreshAt,
                state.lastError);
    }

    public List<KbDocMeta> catalog() {
        beginRealTenantRequest();
        Snapshot current = st().snapshot;
        return current == null ? List.of() : current.manifest.docs();
    }

    /**
     * 单篇已解析文档（诊断/增量用例用）。
     */
    public KbDoc document(String docId) {
        beginRealTenantRequest();
        Snapshot current = st().snapshot;
        return current == null || docId == null ? null : current.docs.get(docId);
    }

    public int effectiveTopK(Integer requested) {
        AiProperties.Kb kb = this.properties.getKb();
        if (requested == null || requested <= 0) {
            return kb.getTopKDefault();
        }
        return Math.min(requested, kb.getTopKMax());
    }

    public int effectiveMaxChars(Integer requested) {
        AiProperties.Kb kb = this.properties.getKb();
        if (requested == null || requested <= 0) {
            return kb.getReadMaxCharsDefault();
        }
        return Math.min(requested, kb.getReadMaxCharsMax());
    }

    public String sourceKind() {
        beginRealTenantRequest();
        return st().source.kind();
    }

    // ---------------------------------------------------------------- snapshot

    /**
     * 取一份可用快照（引用计数 +1，用完必须 {@link Snapshot#release()}）。
     *
     * <p>循环条件是"还有快照可试"，且<b>停机即退出</b>：{@code canAcquire()} 只在快照已退休时返回
     * false，而 {@code this.snapshot} 只会指向活的快照或 null（{@link #stop()} 先摘引用再退休）。
     * 少了这两个前提（停机后仍留着已退休快照），失败分支重读到的还是同一个 retired 快照 ⇒ 死循环。
     */
    private Snapshot acquire() {
        while (!this.stopped) {
            Snapshot current = st().snapshot;
            if (current == null) {
                return null;
            }
            if (current.canAcquire()) {
                return current;
            }
            // 读到的是刚被热重载替换掉的快照：重读一次（新快照可继续用；停机则下一轮退出）
        }
        return null;
    }

    private static boolean isSameDocuments(Snapshot old, Map<String, KbDoc> next) {
        if (!Objects.equals(new ArrayList<>(old.docs.keySet()), new ArrayList<>(next.keySet()))) {
            return false;
        }
        for (Map.Entry<String, KbDoc> entry : next.entrySet()) {
            KbDoc previous = old.docs.get(entry.getKey());
            if (previous == null || !Objects.equals(previous.meta(), entry.getValue().meta())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSameSha(String left, String right) {
        return StringUtils.isNotBlank(left) && Objects.equals(left, right);
    }

    private static String nullSafe(String value) {
        return StringUtils.defaultString(value);
    }


    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(item -> {
                try {
                    Files.deleteIfExists(item);
                } catch (IOException ignored) {
                    // 关闭失败/占用时保留目录，下次刷新再清（不影响检索面）
                    if (LogSampling.canAcquire("kb-delete-old-snapshot")) {
                        log.warn("could not delete an old KB snapshot path; it will be cleaned on a later refresh",
                                ignored);
                    }
                }
            });
        } catch (IOException ignored) {
            // 同上
            if (LogSampling.canAcquire("kb-delete-old-snapshot")) {
                log.warn("could not walk an old KB snapshot directory; it will be cleaned on a later refresh",
                        ignored);
            }
        }
    }

    private static void deleteRecursively(Path path, KbSource.RefreshBudget budget) throws KbSourceException {
        if (path == null) {
            return;
        }
        budget.check();
        if (!Files.exists(path)) {
            return;
        }
        budget.check();
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path item : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                budget.check();
                try {
                    Files.deleteIfExists(item);
                } catch (IOException ignored) {
                    // 单个文件系统调用不可硬中断；下一可控点再检查预算。
                    if (LogSampling.canAcquire("kb-delete-build-dir")) {
                        log.warn("could not delete a KB build path under a refresh budget", ignored);
                    }
                }
            }
            budget.check();
        } catch (IOException ignored) {
            // 与无预算的快照清理一致：占用或删除失败留待后续收口。
            if (LogSampling.canAcquire("kb-delete-build-dir")) {
                log.warn("could not walk a KB build directory under a refresh budget", ignored);
            }
        }
    }

    private record SectionMatch(KbSection section, List<String> candidates) {
    }

    private record ScoredHit(KbSearchHit hit, float score) {
    }

    private record KbTermEntry(String answer, String docId, String title, String section,
                               String updatedAt) {
    }

    /**
     * 术语表（归一化键 → 预制答案）。
     */
    private static final class Snapshot {

        private final KbManifest manifest;

        private final Map<String, KbDoc> docs;

        private final DirectoryReader reader;

        private final Directory directory;

        private final IndexSearcher searcher;

        private final Path dir;

        private final Instant builtAt;

        private final Map<String, KbTermEntry> terms;

        private final int chunkCount;

        private final AtomicInteger refs = new AtomicInteger();

        private final AtomicBoolean retired = new AtomicBoolean();

        private final AtomicBoolean closed = new AtomicBoolean();

        private Snapshot(KbManifest manifest, Map<String, KbDoc> docs, DirectoryReader reader,
                         Directory directory, Path dir, Map<String, KbTermEntry> terms) {
            this.manifest = manifest;
            this.docs = docs;
            this.reader = reader;
            this.directory = directory;
            this.dir = dir;
            this.searcher = new IndexSearcher(reader);
            this.searcher.setSimilarity(new BM25Similarity());
            this.terms = terms;
            this.chunkCount = docs.values().stream().mapToInt(doc -> CollectionUtils.size(doc.chunks())).sum();
            this.builtAt = Instant.now();
        }

        private boolean canAcquire() {
            this.refs.incrementAndGet();
            if (this.retired.get()) {
                release();
                return false;
            }
            return true;
        }

        private void release() {
            if (this.refs.decrementAndGet() == 0 && this.retired.get()) {
                close();
            }
        }

        private void retire() {
            if (this.retired.compareAndSet(false, true) && this.refs.get() == 0) {
                close();
            }
        }

        private void close() {
            if (!this.closed.compareAndSet(false, true)) {
                return;
            }
            try {
                this.reader.close();
            } catch (IOException e) {
                // 关闭失败不掩盖检索面；目录清理仍继续
                if (LogSampling.canAcquire("kb-close-snapshot-resources")) {
                    log.warn("could not close the KB index reader; the search surface is unaffected", e);
                }
            }
            try {
                this.directory.close();
            } catch (IOException e) {
                // 同上
                if (LogSampling.canAcquire("kb-close-snapshot-resources")) {
                    log.warn("could not close the KB index directory; the search surface is unaffected", e);
                }
            }
            deleteRecursively(this.dir);
        }
    }


}
