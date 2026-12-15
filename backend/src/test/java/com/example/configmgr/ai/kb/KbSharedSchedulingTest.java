package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 共享调度与请求收敛：公平批次、inactive 清理、leader 丢失停做、created 语义、cv3/no-op、lazy 恢复。
 */
class KbSharedSchedulingTest {

    private static final long T0 = 1_700_000_000_000L;

    private final InMemoryKbScheduleStore schedule = new InMemoryKbScheduleStore();

    private final AtomicLong clock = new AtomicLong(T0);

    private final AtomicLong sourceCalls = new AtomicLong();

    private KbService sharedService(KbService.KbSourceProvider provider, StubKbLeaseService leases) {
        return sharedService(provider, leases, Duration.ofSeconds(30));
    }

    private KbService sharedService(KbService.KbSourceProvider provider, StubKbLeaseService leases,
                                    Duration versionPollInterval) {
        AiProperties properties = KbTestSupport.props(KbTestSupport.tempDirUnchecked("kb-shared-"),
                KbTestSupport.tempDirUnchecked("kb-shared-idx-"));
        properties.getKb().setRefreshInterval(Duration.ofMinutes(10));
        properties.getKb().getCache().setVersionPollInterval(versionPollInterval);
        return new KbService(properties, provider, null, false, false, this.schedule, leases,
                this.clock::get, "inst-shared");
    }

    @Test
    void dueBatchBeyondHundredIsFairWithTiedScoresAndAdvancesOnlyProcessed() {
        StubKbLeaseService leases = new StubKbLeaseService("inst-fair");
        KbSource source = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                sourceCalls.incrementAndGet();
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        List<Long> dueTenants = new ArrayList<>();
        for (long tenant = 1; tenant <= 120; tenant++) {
            long id = 1000L + tenant;
            dueTenants.add(id);
            this.schedule.registerActivity(id, T0);
            this.schedule.due.put(id, (double) T0);
            this.schedule.lastRefresh.put(id, T0);
        }
        KbService service = sharedService(tenantId -> source, leases);
        try {
            service.runLeaderTickForTests();
            long processedFirst = this.schedule.due.entrySet().stream()
                    .filter(e -> e.getValue() <= T0)
                    .count();
            assertThat(processedFirst).as("首拍仍有 20 个未到期种子（score=T0 未被推进前）").isEqualTo(20L);
            assertThat(sourceCalls.get()).as("首拍最多处理 100 个且不重复").isEqualTo(100L);
            assertThat(this.schedule.due.values().stream().filter(score -> score > T0).count()).isEqualTo(100L);

            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).as("第二拍处理剩余 20 个，总处理 120 个").isEqualTo(120L);
            assertThat(this.schedule.due.values().stream().filter(score -> score > T0).count()).isEqualTo(120L);
        } finally {
            service.stop();
        }
    }

    @Test
    void inactiveCleanupRemovesOnlyUnrenewedMembersAndProtectsRenewed() {
        StubKbLeaseService leases = new StubKbLeaseService("inst-clean");
        KbSource source = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) {
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        long now = T0 + KbScheduleStore.ACTIVITY_TTL_MILLIS + 1_000L;
        this.clock.set(now);
        this.schedule.registerActivity(1L, T0);
        this.schedule.registerActivity(2L, T0);
        this.schedule.registerActivity(3L, now);
        this.schedule.due.put(1L, (double) T0);
        this.schedule.due.put(2L, (double) T0);
        this.schedule.due.put(3L, (double) (now + 30_000L));
        this.schedule.lastRefresh.put(1L, T0);
        this.schedule.lastRefresh.put(2L, T0);
        this.schedule.lastRefresh.put(3L, now);
        // 1 未续期 -> 清理；2 在判定前被真实请求续期 -> 不删；3 新活动 -> 不删。
        this.schedule.active.put(2L, (double) now);
        KbService service = sharedService(tenantId -> source, leases);
        try {
            service.runLeaderTickForTests();

            assertThat(this.schedule.active).doesNotContainKey(1L);
            assertThat(this.schedule.due).doesNotContainKey(1L);
            assertThat(this.schedule.lastRefresh).doesNotContainKey(1L);
            assertThat(this.schedule.active).containsEntry(2L, (double) now);
            assertThat(this.schedule.due).containsKey(2L);
            assertThat(this.schedule.lastRefresh).containsKey(2L);
            assertThat(this.schedule.active).containsKey(3L);
        } finally {
            service.stop();
        }
    }

    @Test
    void leaderLostMidBatchStopsSubsequentTenantWork() {
        StubKbLeaseService leases = new StubKbLeaseService("inst-lost");
        leases.verifySequence.add(LeaseService.Hold.HELD);
        leases.verifySequence.add(LeaseService.Hold.HELD);
        leases.verifySequence.add(LeaseService.Hold.HELD);
        leases.verifySequence.add(LeaseService.Hold.HELD);
        leases.verifySequence.add(LeaseService.Hold.LOST);
        KbSource source = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                sourceCalls.incrementAndGet();
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        for (long id = 1; id <= 10; id++) {
            this.schedule.registerActivity(id, T0);
            this.schedule.due.put(id, (double) T0);
            this.schedule.lastRefresh.put(id, T0);
        }
        KbService service = sharedService(tenantId -> source, leases);
        try {
            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).as("丢租后停止后续租户工作").isLessThan(10L);
            assertThat(leases.drivingStops.get()).isPositive();
        } finally {
            service.stop();
        }
    }

    @Test
    void sameOwnerCreatedFalseLeaderDoesNotReleaseCreatorLease() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        AiProperties properties = KbTestSupport.props(KbTestSupport.tempDirUnchecked("kb-lease-"),
                KbTestSupport.tempDirUnchecked("kb-lease-idx-"));
        LeaseService sharedLease = new LeaseService(fake.redis, properties,
                (task, interval) -> () -> {
                }, "inst-same-owner");
        KbSource source = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) {
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        KbService leader = new KbService(properties, tenantId -> source, null, false, false, this.schedule,
                sharedLease, this.clock::get, "inst-same-owner");
        KbService reentrant = new KbService(properties, tenantId -> source, null, false, false, this.schedule,
                sharedLease, this.clock::get, "inst-same-owner");
        try {
            leader.runLeaderTickForTests();
            assertThat(sharedLease.verifyHeld(KbScheduleStore.LEADER_LEASE_KEY,
                    sharedLease.heldLease(KbScheduleStore.LEADER_LEASE_KEY).orElseThrow().epoch(),
                    "inst-same-owner")).isEqualTo(LeaseService.Hold.HELD);
            reentrant.runLeaderTickForTests();
            reentrant.stop();
            assertThat(sharedLease.heldLease(KbScheduleStore.LEADER_LEASE_KEY)).isPresent();
        } finally {
            leader.stop();
        }
    }

    @Test
    void sharedCv3ConvergenceIgnoresGenerationChangeWithSameCv3AndConvergesAcrossInstances() throws Exception {
        InMemoryKbCacheStore cacheStore = new InMemoryKbCacheStore();
        FakeKbSource delegateA = new FakeKbSource().put("doc-a", "文档A", "# 文档A\n版本一。\n");
        KbCache cacheA = new KbCache(cacheStore, 1L);
        CachedKbSource cachedA = new CachedKbSource(delegateA, cacheA, new AiProperties().getKb());
        KbSource sourceA = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                return cachedA.fetchManifest(previousEtag);
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag, boolean force, RefreshBudget budget)
                    throws KbSourceException {
                return cachedA.fetchManifest(previousEtag, force, budget);
            }

            @Override
            public String fetchContent(KbDocMeta meta) throws KbSourceException {
                return cachedA.fetchContent(meta);
            }
        };
        CachedKbSource cachedB = new CachedKbSource(new FakeKbSource(), new KbCache(cacheStore, 1L),
                new AiProperties().getKb());
        KbSource sourceB = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                return cachedB.fetchManifest(previousEtag);
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag, boolean force, RefreshBudget budget)
                    throws KbSourceException {
                return cachedB.fetchManifest(previousEtag, force, budget);
            }

            @Override
            public String fetchContent(KbDocMeta meta) throws KbSourceException {
                return cachedB.fetchContent(meta);
            }
        };
        StubKbLeaseService leasesA = new StubKbLeaseService("inst-a");
        KbService serviceA = sharedService(tenantId -> sourceA, leasesA);
        KbService serviceB = sharedService(tenantId -> sourceB, new StubKbLeaseService("inst-b"));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(serviceA.refreshNow(true)).isTrue();
            String cv1 = cacheA.corpusVersion();
            long generationBefore = cacheA.generation();
            long generationAfterBump = cacheA.nextGeneration();
            assertThat(generationAfterBump).isGreaterThan(generationBefore);
            assertThat(cacheA.corpusVersion()).isEqualTo(cv1);
            long builtAtBefore = serviceA.status().builtAt().toEpochMilli();
            int delegateCallsBefore = delegateA.manifestCalls.get();
            // generation 前进但 cv3 不变：零重建、零回源。
            assertThat(serviceA.search("版本一", 5).hits()).isNotEmpty();
            assertThat(delegateA.manifestCalls.get()).as("cv3 未变且本地快照可用 => 零重建/零回源")
                    .isEqualTo(delegateCallsBefore);
            assertThat(serviceA.status().builtAt().toEpochMilli()).isEqualTo(builtAtBefore);
            assertThat(cacheA.generation()).isEqualTo(generationAfterBump);

            // 另一个实例只按共享 cv3 从共享缓存收敛，不要求命中其 delegate。
            assertThat(serviceB.search("版本一", 5).hits()).isNotEmpty();
            assertThat(serviceB.ready()).isTrue();
            assertThat(cachedB.cachedCorpusVersion()).isEqualTo(cv1);
        } finally {
            serviceA.stop();
            serviceB.stop();
        }
    }

    @Test
    void lazyRecoveryRebuildsWhenSharedManifestMissingOnRealRequest() throws Exception {
        InMemoryKbCacheStore sharedCacheStore = new InMemoryKbCacheStore();
        FakeKbSource delegate = new FakeKbSource().put("doc-a", "文档A", "# 文档A\n懒恢复内容。\n");
        CachedKbSource cached = new CachedKbSource(delegate, new KbCache(sharedCacheStore, 1L),
                new AiProperties().getKb());
        KbSource source = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                return cached.fetchManifest(previousEtag);
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag, boolean force, RefreshBudget budget)
                    throws KbSourceException {
                return cached.fetchManifest(previousEtag, force, budget);
            }

            @Override
            public String fetchContent(KbDocMeta meta) throws KbSourceException {
                return cached.fetchContent(meta);
            }
        };
        StubKbLeaseService leases = new StubKbLeaseService("inst-lazy");
        KbService service = sharedService(tenantId -> source, leases);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(sharedCacheStore.hashGetAll(KbCache.manifestKey(1L))).isEmpty();
            // 首次真实请求 shared manifest 缺失：必须 lazy 刷新并重新发布，而不是把 null 当无变化。
            assertThat(service.search("懒恢复", 5).hits()).isNotEmpty();
            assertThat(service.ready()).isTrue();
            assertThat(sharedCacheStore.hashGetAll(KbCache.manifestKey(1L))).isNotEmpty();
            assertThat(this.schedule.active).containsKey(1L);
        } finally {
            service.stop();
        }
    }

    @Test
    void leaderStopsOnCloseAndAnotherInstanceTakesOverTheDueWork() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        AiProperties properties = KbTestSupport.props(KbTestSupport.tempDirUnchecked("kb-takeover-"),
                KbTestSupport.tempDirUnchecked("kb-takeover-idx-"));
        LeaseService leaseA = new LeaseService(fake.redis, properties, (task, interval) -> () -> {
        }, "inst-a");
        LeaseService leaseB = new LeaseService(fake.redis, properties, (task, interval) -> () -> {
        }, "inst-b");
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();
        KbSource sourceA = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) {
                callsA.incrementAndGet();
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        KbSource sourceB = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) {
                callsB.incrementAndGet();
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        KbService serviceA = new KbService(properties, tenantId -> sourceA, null, false, false, this.schedule,
                leaseA, this.clock::get, "inst-a");
        KbService serviceB = new KbService(properties, tenantId -> sourceB, null, false, false, this.schedule,
                leaseB, this.clock::get, "inst-b");
        this.schedule.registerActivity(11L, T0);
        this.schedule.due.put(11L, (double) T0);
        this.schedule.lastRefresh.put(11L, T0);
        try {
            serviceA.runLeaderTickForTests();
            assertThat(callsA.get()).isEqualTo(1);
            serviceB.runLeaderTickForTests();
            assertThat(callsB.get()).as("leader 仍被 A 持有时 B 不工作").isZero();
            serviceA.stop();
            this.schedule.registerActivity(12L, T0);
            this.schedule.due.put(12L, (double) T0);
            this.schedule.lastRefresh.put(12L, T0);
            serviceB.runLeaderTickForTests();
            assertThat(callsB.get()).as("A 关闭释放后 B 接管").isEqualTo(1);
        } finally {
            serviceA.stop();
            serviceB.stop();
        }
    }

    @Test
    void expiredLeaderLeaseIsTakenOverByAnotherInstanceAndOldLeaderStops() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        AiProperties properties = KbTestSupport.props(KbTestSupport.tempDirUnchecked("kb-crash-"),
                KbTestSupport.tempDirUnchecked("kb-crash-idx-"));
        LeaseService leaseA = new LeaseService(fake.redis, properties, (task, interval) -> () -> {
        }, "inst-crash-a");
        LeaseService leaseB = new LeaseService(fake.redis, properties, (task, interval) -> () -> {
        }, "inst-crash-b");
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();
        KbSource sourceA = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) {
                callsA.incrementAndGet();
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        KbSource sourceB = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) {
                callsB.incrementAndGet();
                return ManifestFetch.notModified(null);
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        KbService serviceA = new KbService(properties, tenantId -> sourceA, null, false, false, this.schedule,
                leaseA, this.clock::get, "inst-crash-a");
        KbService serviceB = new KbService(properties, tenantId -> sourceB, null, false, false, this.schedule,
                leaseB, this.clock::get, "inst-crash-b");
        this.schedule.registerActivity(31L, T0);
        this.schedule.due.put(31L, (double) T0);
        this.schedule.lastRefresh.put(31L, T0);
        try {
            serviceA.runLeaderTickForTests();
            assertThat(callsA.get()).isEqualTo(1);
            // A 崩溃/失联：推进共享时间超过 30s lease TTL，不执行 A.stop() 释放。
            this.clock.set(T0 + 40_000L);
            fake.advanceTime(Duration.ofSeconds(31));
            this.schedule.registerActivity(32L, T0 + 40_000L);
            this.schedule.due.put(32L, (double) (T0 + 40_000L));
            this.schedule.lastRefresh.put(32L, T0 + 40_000L);
            serviceB.runLeaderTickForTests();
            assertThat(callsB.get()).as("A 租约过期后 B 接管到期租户").isEqualTo(2);
            // A 再拍必须发现丢租并停止后续工作（这里不再处理新的到期租户）。
            this.schedule.registerActivity(33L, T0 + 40_000L);
            this.schedule.due.put(33L, (double) (T0 + 40_000L));
            this.schedule.lastRefresh.put(33L, T0 + 40_000L);
            serviceA.runLeaderTickForTests();
            assertThat(callsA.get()).as("旧 leader 丢租后不继续处理").isEqualTo(1);
        } finally {
            serviceB.stop();
            serviceA.stop();
        }
    }

    @Test
    void missingManifestFailureRetriesWithBackoffAndTouchesAttemptTime() {
        StubKbLeaseService leases = new StubKbLeaseService("inst-missing");
        KbSource failing = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                sourceCalls.incrementAndGet();
                throw new KbSourceException("injected source outage");
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        this.schedule.registerActivity(41L, T0);
        this.schedule.due.put(41L, (double) T0);
        this.schedule.lastRefresh.put(41L, T0);
        KbService service = sharedService(tenantId -> failing, leases, Duration.ofSeconds(30));
        try {
            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).isEqualTo(1L);
            assertThat(this.schedule.lastRefresh.get(41L)).isEqualTo(T0);

            this.clock.set(T0 + 30_000L);
            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).isEqualTo(2L);
            assertThat(this.schedule.lastRefresh.get(41L)).as("每次实际源尝试更新时间").isEqualTo(T0 + 30_000L);

            this.clock.set(T0 + 60_000L);
            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).as("退避期内不得回源").isEqualTo(2L);

            this.clock.set(T0 + 90_000L);
            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).isEqualTo(3L);
            assertThat(this.schedule.lastRefresh.get(41L)).isEqualTo(T0 + 90_000L);

            this.clock.set(T0 + 120_000L);
            service.runLeaderTickForTests();
            this.clock.set(T0 + 180_000L);
            service.runLeaderTickForTests();
            assertThat(sourceCalls.get()).as("达到 attempt 上限后不再每拍回源").isEqualTo(3L);
            assertThat(this.schedule.due.get(41L)).as("失败租户 due 必须推进到明确未来").isGreaterThan(T0 + 180_000L);
        } finally {
            service.stop();
        }
    }

    @Test
    void singleTenantFailureDoesNotBlockOtherDueTenantsAndDefersDue() {
        StubKbLeaseService leases = new StubKbLeaseService("inst-isolate");
        FakeKbSource okSource = new FakeKbSource().put("doc-2", "文档2", "# 文档2\n隔离内容。\n");
        AtomicInteger failingCalls = new AtomicInteger();
        KbSource failingSource = new KbSource() {
            @Override
            public String kind() {
                return "local";
            }

            @Override
            public ManifestFetch fetchManifest(String previousEtag) throws KbSourceException {
                failingCalls.incrementAndGet();
                throw new KbSourceException("injected refresh failure");
            }

            @Override
            public String fetchContent(KbDocMeta meta) {
                return "";
            }
        };
        this.schedule.registerActivity(1L, T0);
        this.schedule.due.put(1L, (double) T0);
        this.schedule.lastRefresh.put(1L, T0);
        this.schedule.registerActivity(2L, T0);
        this.schedule.due.put(2L, (double) T0);
        this.schedule.lastRefresh.put(2L, T0);
        this.schedule.registerActivity(3L, T0);
        this.schedule.due.put(3L, (double) T0);
        this.schedule.lastRefresh.put(3L, T0);
        KbService service = sharedService(tenantId -> {
            if (tenantId == 1L) {
                throw new IllegalStateException("injected state/lock failure");
            }
            return tenantId == 3L ? failingSource : okSource;
        }, leases, Duration.ofSeconds(120));
        try {
            service.runLeaderTickForTests();
            assertThat(okSource.manifestCalls.get()).as("state 失败隔离后 tenant 2 必须继续处理").isEqualTo(1);
            assertThat(failingCalls.get()).as("tenant 3 刷新失败尝试一次").isEqualTo(1);
            assertThat(this.schedule.due.get(1L)).as("state 失败租户 due 必须推进到明确退避时间")
                    .isGreaterThan(T0 + 30_000L);
            assertThat(this.schedule.due.get(2L)).isEqualTo(T0 + 30_000L);
            assertThat(this.schedule.due.get(3L)).as("刷新失败租户 due 按退避推进").isGreaterThan(T0 + 30_000L);
        } finally {
            service.stop();
        }
    }

    @Test
    void directProviderModeUsesLocalInstanceDirectoryLockWithoutSharedSchedule() throws Exception {
        Path dir = KbTestSupport.copySamples();
        Path idx = KbTestSupport.tempDirUnchecked("kb-direct-idx-");
        AiProperties properties = KbTestSupport.props(dir, idx);
        AtomicInteger sourceCreations = new AtomicInteger();
        KbService.KbSourceProvider provider = tenantId -> {
            sourceCreations.incrementAndGet();
            return new LocalDirKbSource(dir);
        };
        org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler scheduler =
                new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("kb-direct-test-");
        scheduler.initialize();
        KbService service = new KbService(properties, provider, scheduler, false, false, null, null,
                this.clock::get, "inst-direct");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(sourceCreations.get()).isZero();
            service.start();
            assertThat(sourceCreations.get()).as("direct 模式不从租户目录枚举后台工作").isZero();
            assertThat(service.refreshNow(true)).isTrue();
            assertThat(service.ready()).isTrue();
            assertThat(service.search("区域费率", 5).hits()).isNotEmpty();
            Path lock = idx.resolve("tenant-1").resolve("instance-inst-direct").resolve("instance.lock");
            assertThat(lock).as("direct 模式仍使用本地实例目录排他锁").isRegularFile();
            assertThat(Files.list(lock.getParent()).filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString()))
                    .allMatch(name -> name.startsWith("build-"));
            assertThat(this.schedule.active).isEmpty();
            assertThat(this.schedule.due).isEmpty();
        } finally {
            service.stop();
            scheduler.shutdown();
        }
    }
}
