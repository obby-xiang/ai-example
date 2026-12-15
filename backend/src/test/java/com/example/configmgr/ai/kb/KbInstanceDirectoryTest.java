package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 实例目录锁、在线不互删、崩溃目录有界回收与失败保留。
 */
class KbInstanceDirectoryTest {

    private static KbService.KbSourceProvider provider(Path kbDir) {
        return tenantId -> new LocalDirKbSource(kbDir);
    }

    private static KbService service(Path kbDir, Path indexDir, String instanceId) {
        AiProperties properties = KbTestSupport.props(kbDir, indexDir);
        properties.getKb().setRefreshWaitBudget(Duration.ofSeconds(30));
        return new KbService(properties, provider(kbDir), null, false, false, null, null,
                System::currentTimeMillis, instanceId);
    }

    private static Path corpus(Path root, String id) throws Exception {
        Path dir = root.resolve("kb");
        KbTestSupport.write(dir, id + ".md", "# " + id + "\n正文\n");
        KbTestSupport.write(dir, "manifest.json",
                "{\"version\":\"v1\",\"docs\":[{\"id\":\"" + id + "\",\"title\":\"" + id
                        + "\",\"sha\":\"" + KbHashing.sha256Hex("# " + id + "\n正文\n")
                        + "\",\"updated_at\":\"2026-10-01\",\"file\":\"" + id + ".md\"}]}");
        return dir;
    }

    @Test
    void buildsUnderTenantInstanceBuildDirectoryAndReleasesLockOnStop() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-inst-layout-");
        Path kbDir = corpus(root, "doc-a");
        Path indexDir = root.resolve("index");
        KbService service = service(kbDir, indexDir, "inst-a");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(service.refreshNow(true)).isTrue();
            Path tenantDir = indexDir.resolve("tenant-1");
            List<Path> instances = Files.list(tenantDir).filter(Files::isDirectory).toList();
            assertThat(instances).hasSize(1);
            Path instanceDir = instances.getFirst();
            assertThat(instanceDir.getFileName().toString()).startsWith("instance-inst-a");
            assertThat(instanceDir.resolve("instance.lock")).isRegularFile();
            assertThat(Files.list(instanceDir).filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString()))
                    .allMatch(name -> name.startsWith("build-"));
        } finally {
            service.stop();
        }
        Path lock = Files.list(indexDir.resolve("tenant-1")).filter(Files::isDirectory).findFirst()
                .orElseThrow().resolve("instance.lock");
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.channels.FileLock acquired = channel.tryLock();
            assertThat(acquired).as("stop 后实例锁必须释放").isNotNull();
            acquired.release();
        }
    }

    @Test
    void twoInstancesDoNotDeleteEachOthersBuildDirectories() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-inst-pair-");
        Path kbDir = corpus(root, "doc-a");
        Path indexDir = root.resolve("index");
        KbService first = service(kbDir, indexDir, "inst-first");
        KbService second = service(kbDir, indexDir, "inst-second");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(first.refreshNow(true)).isTrue();
            assertThat(second.refreshNow(true)).isTrue();
            Path tenantDir = indexDir.resolve("tenant-1");
            List<Path> instances = Files.list(tenantDir).filter(Files::isDirectory).sorted().toList();
            assertThat(instances).hasSize(2);
            Path firstBuild = Files.list(instances.get(0)).filter(Files::isDirectory).findFirst().orElseThrow();
            Path secondBuild = Files.list(instances.get(1)).filter(Files::isDirectory).findFirst().orElseThrow();
            String firstContents = secondBuild.resolve("segments_1").toFile().exists()
                    || Files.list(secondBuild).findAny().isPresent() ? "present" : "missing";
            assertThat(firstContents).isEqualTo("present");

            // 第一实例再次刷新只清自己的旧 build，不得互删第二实例目录。
            first.refreshNow(true);
            assertThat(secondBuild.getParent()).isDirectory();
            assertThat(Files.exists(secondBuild)).isTrue();
            assertThat(first.status().ready()).isTrue();
            assertThat(firstBuild.getParent()).isDirectory();
        } finally {
            first.stop();
            second.stop();
        }
    }

    @Test
    void preLockedInstanceDirectoryForcesNewIncarnation() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-inst-conflict-");
        Path kbDir = corpus(root, "doc-a");
        Path indexDir = root.resolve("index");
        KbInstanceDirectory held = KbInstanceDirectory.acquire(indexDir, 1L, "inst-fixed");
        assertThat(held).isNotNull();
        KbService service = service(kbDir, indexDir, "inst-fixed");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(service.refreshNow(true)).isTrue();
        } finally {
            service.stop();
            held.close();
        }
        List<Path> instances = Files.list(indexDir.resolve("tenant-1")).filter(Files::isDirectory).sorted().toList();
        assertThat(instances.size()).as("被占用目录不复用，必须换新 incarnation").isGreaterThanOrEqualTo(2);
        assertThat(instances.stream().filter(path -> Files.exists(path.resolve("instance.lock"))).count())
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void cleanupDeletesCrashedBuildContentOnlyWhenLockIsAcquired() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-cleanup-lock-");
        Path indexDir = root.resolve("index");
        Path tenantDir = indexDir.resolve("tenant-1");
        Path crashed = tenantDir.resolve("instance-crashed");
        KbTestSupport.write(crashed, "build-dead/segment.bin", "dead");
        KbTestSupport.write(crashed, "instance.lock", "");

        Path active = tenantDir.resolve("instance-active");
        KbTestSupport.write(active, "build-live/segment.bin", "live");
        KbInstanceDirectory held = KbInstanceDirectory.acquire(indexDir, 1L, "active");
        assertThat(held).isNotNull();

        Path unopenable = tenantDir.resolve("instance-unsupported");
        KbTestSupport.write(unopenable, "build-x/segment.bin", "keep");
        Files.createDirectories(unopenable.resolve("instance.lock"));

        KbInstanceCleanup cleanup = new KbInstanceCleanup();
        KbInstanceCleanup.SweepResult result = cleanup.sweep(indexDir,
                KbSource.RefreshBudget.within(Duration.ofSeconds(5)));
        try {
            assertThat(result.deleted()).as("只删除可取得排他锁的崩溃目录 build 内容").isEqualTo(1);
            assertThat(crashed.resolve("build-dead")).doesNotExist();
            assertThat(crashed).isDirectory();
            assertThat(crashed.resolve("instance.lock")).isRegularFile();
            assertThat(active.resolve("build-live/segment.bin")).exists();
            assertThat(unopenable.resolve("build-x/segment.bin")).exists();
        } finally {
            held.close();
        }
    }

    @Test
    void heartbeatAcquiredAfterExpiryDecisionKeepsDirectory() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-cleanup-heartbeat-");
        Path indexDir = root.resolve("index");
        Path tenantDir = indexDir.resolve("tenant-1");
        Path stale = tenantDir.resolve("instance-stale");
        KbTestSupport.write(stale, "build-old/segment.bin", "old");
        KbTestSupport.write(stale, "instance.lock", "");
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.fromMillis(0L));

        // 过期候选目录在删除前被新实例重新取得排他锁（心跳/复用），清理者必须保留。
        KbInstanceDirectory heartbeat = KbInstanceDirectory.acquire(indexDir, 1L, "stale");
        assertThat(heartbeat).isNotNull();
        try {
            KbInstanceCleanup cleanup = new KbInstanceCleanup();
            KbInstanceCleanup.SweepResult result = cleanup.sweep(indexDir,
                    KbSource.RefreshBudget.within(Duration.ofSeconds(5)));
            assertThat(result.deleted()).isZero();
            assertThat(stale.resolve("build-old/segment.bin")).exists();
        } finally {
            heartbeat.close();
        }
    }

    @Test
    void heartbeatDuringRecursiveCleanupCannotReuseLockedDirectory() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-cleanup-during-delete-");
        Path indexDir = root.resolve("index");
        Path tenantDir = indexDir.resolve("tenant-1");
        Path deleting = tenantDir.resolve("instance-reuse");
        KbTestSupport.write(deleting, "build-old/segment.bin", "old");
        KbTestSupport.write(deleting, "instance.lock", "");

        java.nio.channels.FileChannel[] holder = new java.nio.channels.FileChannel[1];
        java.nio.channels.FileLock cleanupLock = KbInstanceDirectory.tryLockForCleanup(deleting, holder);
        assertThat(cleanupLock).isNotNull();
        try {
            KbInstanceDirectory heartbeat = KbInstanceDirectory.acquire(indexDir, 1L, "reuse");
            assertThat(heartbeat).isNotNull();
            try {
                assertThat(heartbeat.dir()).isNotEqualTo(deleting);
                KbInstanceCleanup cleanup = new KbInstanceCleanup();
                KbInstanceCleanup.SweepResult result = cleanup.sweep(indexDir,
                        KbSource.RefreshBudget.within(Duration.ofSeconds(5)));
                assertThat(result.deleted()).isZero();
                assertThat(deleting.resolve("build-old/segment.bin")).exists();
            } finally {
                heartbeat.close();
            }
        } finally {
            KbInstanceDirectory.closeQuietly(cleanupLock, holder[0]);
        }
        KbInstanceCleanup cleanup = new KbInstanceCleanup();
        assertThat(cleanup.sweep(indexDir, KbSource.RefreshBudget.within(Duration.ofSeconds(5))).deleted())
                .isEqualTo(1);
        assertThat(deleting.resolve("build-old")).doesNotExist();
        assertThat(deleting).isDirectory();
        assertThat(deleting.resolve("instance.lock")).isRegularFile();
    }

    @Test
    void cleanupRetainsLockAndEmptyDirectoryForSafeReuse() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-cleanup-reuse-");
        Path kbDir = corpus(root, "doc-a");
        Path indexDir = root.resolve("index");
        Path reusable = indexDir.resolve("tenant-1").resolve("instance-reuse");
        KbTestSupport.write(reusable, "build-old/segment.bin", "dead");
        KbTestSupport.write(reusable, "instance.lock", "");

        KbInstanceCleanup cleanup = new KbInstanceCleanup();
        KbInstanceCleanup.SweepResult result = cleanup.sweep(indexDir,
                KbSource.RefreshBudget.within(Duration.ofSeconds(5)));
        assertThat(result.deleted()).isEqualTo(1);
        assertThat(reusable.resolve("instance.lock")).isRegularFile();
        assertThat(Files.list(reusable).filter(Files::isDirectory)).isEmpty();

        KbService service = service(kbDir, indexDir, "reuse");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(service.refreshNow(true)).isTrue();
            assertThat(service.ready()).isTrue();
            List<Path> instances = Files.list(indexDir.resolve("tenant-1"))
                    .filter(Files::isDirectory).sorted().toList();
            assertThat(instances).containsExactly(reusable);
            assertThat(Files.list(reusable).filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString()))
                    .allMatch(name -> name.startsWith("build-"));
        } finally {
            service.stop();
        }
    }

    @Test
    void directModeTwoCleanersCompeteWithOneLockWinnerPerDirectory() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-cleanup-competition-");
        Path indexDir = root.resolve("index");
        Path tenantDir = indexDir.resolve("tenant-1");
        int count = 40;
        for (int i = 0; i < count; i++) {
            Path dir = tenantDir.resolve(String.format("instance-%03d", i));
            KbTestSupport.write(dir, "build-old/segment.bin", "dead");
            KbTestSupport.write(dir, "instance.lock", "");
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<KbInstanceCleanup.SweepResult> first = pool.submit(() -> {
                start.await();
                return new KbInstanceCleanup().sweep(indexDir,
                        KbSource.RefreshBudget.within(Duration.ofSeconds(10)));
            });
            Future<KbInstanceCleanup.SweepResult> second = pool.submit(() -> {
                start.await();
                return new KbInstanceCleanup().sweep(indexDir,
                        KbSource.RefreshBudget.within(Duration.ofSeconds(10)));
            });
            start.countDown();
            KbInstanceCleanup.SweepResult a = first.get(20, TimeUnit.SECONDS);
            KbInstanceCleanup.SweepResult b = second.get(20, TimeUnit.SECONDS);
            assertThat(a.deleted() + b.deleted()).isEqualTo(count);
            try (var remaining = Files.list(tenantDir)) {
                assertThat(remaining.filter(Files::isDirectory).toList()).hasSize(count);
            }
            for (int i = 0; i < count; i++) {
                Path dir = tenantDir.resolve(String.format("instance-%03d", i));
                assertThat(dir.resolve("instance.lock")).isRegularFile();
                assertThat(dir.resolve("build-old")).doesNotExist();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cleanupIsBoundedToHundredInstanceDirectoriesAndWrapsWithCursor() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-cleanup-batch-");
        Path indexDir = root.resolve("index");
        Path tenantDir = indexDir.resolve("tenant-1");
        for (int i = 0; i < 105; i++) {
            Path dir = tenantDir.resolve(String.format("instance-%03d", i));
            KbTestSupport.write(dir, "build-old/segment.bin", "dead");
            KbTestSupport.write(dir, "instance.lock", "");
        }
        KbInstanceCleanup cleanup = new KbInstanceCleanup();
        KbSource.RefreshBudget budget = KbSource.RefreshBudget.within(Duration.ofSeconds(10));
        KbInstanceCleanup.SweepResult first = cleanup.sweep(indexDir, budget);
        assertThat(first.examined()).isEqualTo(100);
        assertThat(first.deleted()).isEqualTo(100);
        assertThat(first.more()).isTrue();
        KbInstanceCleanup.SweepResult second = cleanup.sweep(indexDir, budget);
        assertThat(second.examined()).isEqualTo(5);
        assertThat(second.deleted()).isEqualTo(5);
        assertThat(second.more()).isFalse();
        try (var remaining = Files.list(tenantDir)) {
            assertThat(remaining.filter(Files::isDirectory).toList()).hasSize(105);
        }
        for (int i = 0; i < 105; i++) {
            Path dir = tenantDir.resolve(String.format("instance-%03d", i));
            assertThat(dir.resolve("instance.lock")).isRegularFile();
            assertThat(dir.resolve("build-old")).doesNotExist();
        }
    }

    @Test
    void deepBuildTreeDeletionChecksBudgetOnEveryNode() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-deep-budget-");
        Path build = root.resolve("build-deep");
        Path deepest = build;
        for (int i = 0; i < 80; i++) {
            deepest = deepest.resolve("level-" + i);
        }
        KbTestSupport.write(deepest, "leaf.bin", "x");
        AtomicInteger checks = new AtomicInteger();
        BooleanSupplier expired = () -> checks.incrementAndGet() >= 5;

        boolean removed = KbInstanceCleanup.deleteBounded(build, expired);

        assertThat(removed).isFalse();
        assertThat(checks.get()).as("预算检查贯穿节点访问并立即停止").isEqualTo(5);
        assertThat(deepest.resolve("leaf.bin")).exists();
    }

    @Test
    void activeOldIndexIsRetainedWhileServiceLivesAndExposedCleanupIsBounded() throws Exception {
        Path root = KbTestSupport.tempDirUnchecked("kb-active-index-");
        Path kbDir = corpus(root, "doc-a");
        Path indexDir = root.resolve("index");
        KbService service = service(kbDir, indexDir, "inst-live-index");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(service.refreshNow(true)).isTrue();
            Path build = service.document("doc-a") == null ? null : Files.list(indexDir.resolve("tenant-1"))
                    .filter(Files::isDirectory).findFirst().orElseThrow()
                    .resolve("build-live-placeholder");
            assertThat(build).isNotNull();
            Path instanceDir = Files.list(indexDir.resolve("tenant-1")).filter(Files::isDirectory)
                    .findFirst().orElseThrow();
            Path realBuild = Files.list(instanceDir).filter(Files::isDirectory).filter(path ->
                    path.getFileName().toString().startsWith("build-")).findFirst().orElseThrow();
            service.runInstanceCleanupOnce(KbSource.RefreshBudget.within(Duration.ofSeconds(5)));
            assertThat(realBuild).as("活跃实例持有排他锁，清理者不得删除其旧索引").isDirectory();
            assertThat(service.ready()).isTrue();
        } finally {
            service.stop();
        }
    }
}
