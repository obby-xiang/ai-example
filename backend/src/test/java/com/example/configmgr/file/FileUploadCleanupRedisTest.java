package com.example.configmgr.file;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实 Redis + 真实本地存储：共享锁单飞、启动立即有界清理、孤儿/缺索引/过期删除与引用保护。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:file-upload-cleanup-redis;DB_CLOSE_DELAY=-1"
})
class FileUploadCleanupRedisTest {

    @Autowired
    private FileUploadMetadataStore metadataStore;

    @Autowired
    private StringRedisTemplate redis;

    private final AppProperties appProperties = new AppProperties();

    private FileStorageService fileStorage;

    private TaskFileRepository taskFileRepository;

    private Path storageRoot;

    private long tenantId;

    private String savedFileId;

    @BeforeEach
    void setUp() throws Exception {
        this.storageRoot = Files.createTempDirectory("upload-cleanup-test-");
        this.appProperties.getFile().setStoragePath(this.storageRoot.toString());
        this.fileStorage = new FileStorageService(this.appProperties);
        this.taskFileRepository = mock(TaskFileRepository.class);
        when(this.taskFileRepository.existsByStoragePath(anyString())).thenReturn(false);
        this.tenantId = 910_000_000L + Math.abs(UUID.randomUUID().getLeastSignificantBits() % 100_000L);
        this.redis.delete(FileUploadCleanup.LOCK_KEY);
        this.redis.delete(FileUploadMetadataStore.ORPHAN_SCAN_KEY);
        this.savedFileId = null;
    }

    @AfterEach
    void tearDown() throws Exception {
        this.redis.delete(FileUploadCleanup.LOCK_KEY);
        this.redis.delete(FileUploadMetadataStore.ORPHAN_SCAN_KEY);
        if (this.savedFileId != null) {
            this.redis.delete(FileUploadMetadataStore.key(this.tenantId, 101L, this.savedFileId));
            this.redis.delete(FileUploadMetadataStore.ownerKey(this.savedFileId));
            this.redis.opsForZSet().remove(FileUploadMetadataStore.INDEX_KEY,
                    this.tenantId + ":101:" + this.savedFileId);
        }
        Long remaining = this.redis.opsForZSet().zCard(FileUploadMetadataStore.INDEX_KEY);
        if (remaining != null && remaining == 0L) {
            this.redis.delete(FileUploadMetadataStore.INDEX_KEY);
        }
        try (var walk = Files.walk(this.storageRoot)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void startupRunsImmediatelyAndDeletesOnlyExpiredOrphans() throws Exception {
        String oldFile = storeFile("old.xlsx");
        String freshFile = storeFile("fresh.xlsx");
        ageFile(oldFile);
        FileUploadCleanup cleanup = cleanup();
        try {
            cleanup.start();

            assertThat(this.fileStorage.resolve(oldFile)).as("启动立即清理过期未引用孤儿").doesNotExist();
            assertThat(this.fileStorage.resolve(freshFile)).as("新鲜文件不得删除").exists();
            assertThat(this.redis.hasKey(FileUploadCleanup.LOCK_KEY)).as("单次清理后释放共享锁").isFalse();
        } finally {
            cleanup.stop();
        }
    }

    @Test
    void lockHeldByAnotherInstanceSkipsRunAndKeepsForeignOwnerUntouched() throws Exception {
        String oldFile = storeFile("old-lock.xlsx");
        ageFile(oldFile);
        FileUploadCleanup cleanup = cleanup();
        this.redis.opsForValue().set(FileUploadCleanup.LOCK_KEY, "other-instance-owner", Duration.ofMinutes(1));

        assertThat(cleanup.cleanupOnceIfLeader()).isFalse();

        assertThat(this.fileStorage.resolve(oldFile)).exists();
        assertThat(this.redis.opsForValue().get(FileUploadCleanup.LOCK_KEY)).isEqualTo("other-instance-owner");

        this.redis.delete(FileUploadCleanup.LOCK_KEY);
        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();
        assertThat(this.fileStorage.resolve(oldFile)).doesNotExist();
        assertThat(this.redis.hasKey(FileUploadCleanup.LOCK_KEY)).isFalse();
    }

    @Test
    void referencedTaskFileIsNeverDeletedEvenWhenOld() throws Exception {
        String oldFile = storeFile("referenced.xlsx");
        ageFile(oldFile);
        when(this.taskFileRepository.existsByStoragePath(oldFile)).thenReturn(true);
        FileUploadCleanup cleanup = cleanup();

        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();

        assertThat(this.fileStorage.resolve(oldFile)).exists();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ORPHAN_SCAN_KEY)).isFalse();
        when(this.taskFileRepository.existsByStoragePath(oldFile)).thenReturn(false);
        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();
        assertThat(this.fileStorage.resolve(oldFile)).as("新代次重新评估旧文件并清理").doesNotExist();
    }

    @Test
    void liveMetadataWithMissingIndexIsRepairedNotDeleted() throws Exception {
        String fileId = storeFile("live.xlsx");
        ageFile(fileId);
        this.savedFileId = fileId;
        this.metadataStore.save(metadata(fileId));
        String member = this.tenantId + ":101:" + fileId;
        this.redis.opsForZSet().remove(FileUploadMetadataStore.INDEX_KEY, member);
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member)).isNull();
        FileUploadCleanup cleanup = cleanup();

        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();

        assertThat(this.fileStorage.resolve(fileId)).exists();
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member))
                .as("元数据仍有效时补回缺失索引").isNotNull();
    }

    @Test
    void existingIndexRenewsOwnerTtlWithoutRewritingOrWarn() throws Exception {
        String fileId = storeFile("existing-index.xlsx");
        ageFile(fileId);
        this.savedFileId = fileId;
        this.metadataStore.save(metadata(fileId));
        String member = this.tenantId + ":101:" + fileId;
        long sentinelScore = System.currentTimeMillis() + 3_600_000L;
        this.redis.opsForZSet().add(FileUploadMetadataStore.INDEX_KEY, member, sentinelScore);
        String ownerKey = FileUploadMetadataStore.ownerKey(fileId);
        this.redis.expire(ownerKey, Duration.ofSeconds(30));
        Logger logger = (Logger) LoggerFactory.getLogger(FileUploadMetadataStore.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(cleanup().cleanupOnceIfLeader()).isTrue();
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member))
                .as("已存在索引不得重复 ZADD").isEqualTo((double) sentinelScore);
        assertThat(this.redis.getExpire(ownerKey, TimeUnit.SECONDS))
                .as("已存在索引时仍必须续齐 owner TTL").isNotNull()
                .isGreaterThan(FileUploadMetadataStore.METADATA_TTL.toSeconds() / 2);
        assertThat(appender.list)
                .noneMatch(event -> event.getFormattedMessage().contains("Repaired missing upload index entry"));
    }

    @Test
    void missingIndexRepairHasSingleConcurrentRepairerAndRenewsOwnerTtl() throws Exception {
        String fileId = storeFile("concurrent-repair.xlsx");
        ageFile(fileId);
        this.savedFileId = fileId;
        this.metadataStore.save(metadata(fileId));
        String member = this.tenantId + ":101:" + fileId;
        this.redis.opsForZSet().remove(FileUploadMetadataStore.INDEX_KEY, member);
        String ownerKey = FileUploadMetadataStore.ownerKey(fileId);
        this.redis.expire(ownerKey, Duration.ofSeconds(30));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        java.util.function.Predicate<String> barrier = key -> {
            ready.countDown();
            try {
                start.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for concurrent repair", ex);
            }
            return false;
        };
        Logger logger = (Logger) LoggerFactory.getLogger(FileUploadMetadataStore.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> left = pool.submit(
                    () -> this.metadataStore.reconcileOrphans(this.fileStorage, barrier, 10));
            Future<Integer> right = pool.submit(
                    () -> this.metadataStore.reconcileOrphans(this.fileStorage, barrier, 10));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(left.get(10, TimeUnit.SECONDS)).isZero();
            assertThat(right.get(10, TimeUnit.SECONDS)).isZero();
        } finally {
            pool.shutdownNow();
            logger.detachAppender(appender);
        }

        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member)).isNotNull();
        assertThat(this.redis.getExpire(ownerKey, TimeUnit.SECONDS))
                .as("真实修复仍按元数据剩余 TTL 续齐 owner").isNotNull()
                .isGreaterThan(FileUploadMetadataStore.METADATA_TTL.toSeconds() / 2);
        long repairs = appender.list.stream()
                .filter(event -> event.getFormattedMessage().contains("Repaired missing upload index entry"))
                .count();
        assertThat(repairs).as("并发修复只允许实际修复者写 WARN").isEqualTo(1L);
    }

    @Test
    void expiredMetadataAndOldUnreferencedFileAreDeleted() throws Exception {
        String fileId = storeFile("expired.xlsx");
        ageFile(fileId);
        this.savedFileId = fileId;
        this.metadataStore.save(metadata(fileId));
        String member = this.tenantId + ":101:" + fileId;
        this.redis.delete(FileUploadMetadataStore.key(this.tenantId, 101L, fileId));
        FileUploadCleanup cleanup = cleanup();

        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();

        assertThat(this.fileStorage.resolve(fileId)).doesNotExist();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ownerKey(fileId))).isFalse();
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member)).isNull();
    }

    @Test
    void releasedUploadKeepsOwnerIndexAndPhysicalFileDuringRetryWindow() throws Exception {
        String fileId = storeFile("retry.xlsx");
        this.savedFileId = fileId;
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata(fileId);
        this.metadataStore.save(metadata);
        String member = this.tenantId + ":101:" + fileId;
        String ownerKey = FileUploadMetadataStore.ownerKey(fileId);
        assertThat(this.metadataStore.consume(metadata, 7L, "A", "EXCEL", "b1").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED);
        this.redis.expire(ownerKey, Duration.ofSeconds(5));
        this.redis.opsForZSet().add(FileUploadMetadataStore.INDEX_KEY, member, 1.0);
        long releaseStartedAt = System.currentTimeMillis();
        this.metadataStore.release(metadata, 7L, "b1");
        ageFile(fileId);

        assertThat(this.redis.getExpire(ownerKey, TimeUnit.SECONDS))
                .as("release 后续期 owner 与 metadata 同期").isNotNull()
                .isGreaterThan(FileUploadMetadataStore.METADATA_TTL.toSeconds() / 2);
        assertThat(this.redis.getExpire(FileUploadMetadataStore.INDEX_KEY, TimeUnit.SECONDS))
                .isEqualTo(-1L);
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member))
                .isNotNull().isGreaterThan((double) (releaseStartedAt
                        + FileUploadMetadataStore.METADATA_TTL.toMillis() - 60_000L));
        FileUploadCleanup cleanup = cleanup();

        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();

        assertThat(this.fileStorage.resolve(fileId)).as("可重试期间物理文件不得被清理").exists();
        assertThat(this.redis.hasKey(ownerKey)).isTrue();
        assertThat(this.redis.opsForZSet().score(FileUploadMetadataStore.INDEX_KEY, member)).isNotNull();
        assertThat(this.metadataStore.find(this.tenantId, 101L, fileId))
                .hasValueSatisfying(found -> assertThat(found.status())
                        .isEqualTo(FileUploadMetadataStore.STATUS_AVAILABLE));
    }

    @Test
    void orphanScanGenerationAdvancesPastMoreThanThousandReferencedFilesAndResets() throws Exception {
        for (int i = 0; i < 1105; i++) {
            writeOldFile(String.format("referenced-%04d.xlsx", i));
        }
        writeOldFile("zzz-tail-orphan.xlsx");
        when(this.taskFileRepository.existsByStoragePath(anyString()))
                .thenAnswer(invocation -> invocation.<String>getArgument(0).startsWith("referenced-"));
        FileUploadCleanup cleanup = cleanup();

        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();

        String generation = (String) this.redis.opsForHash().get(FileUploadMetadataStore.ORPHAN_SCAN_KEY,
                FileUploadMetadataStore.ORPHAN_SCAN_GENERATION_FIELD);
        assertThat(generation).isNotBlank();
        assertThat(this.redis.getExpire(FileUploadMetadataStore.ORPHAN_SCAN_KEY, TimeUnit.SECONDS))
                .isNotNull().isGreaterThan(0L)
                .isLessThanOrEqualTo(FileUploadMetadataStore.ORPHAN_SCAN_TTL.toSeconds());
        assertThat(this.redis.opsForHash().size(FileUploadMetadataStore.ORPHAN_SCAN_KEY))
                .as("每批最多处理 100 个未处理文件并写入标记").isLessThanOrEqualTo(101L);

        for (int round = 0; round < 20
                && Boolean.TRUE.equals(this.redis.hasKey(FileUploadMetadataStore.ORPHAN_SCAN_KEY)); round++) {
            assertThat(cleanup.cleanupOnceIfLeader()).isTrue();
        }

        assertThat(this.fileStorage.resolve("zzz-tail-orphan.xlsx"))
                .as("超过 1000 个长期引用文件后末尾孤儿在后续轮次被清理").doesNotExist();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ORPHAN_SCAN_KEY))
                .as("整目录完整枚举完成后删除该代次标记并重置").isFalse();
        assertThat(this.fileStorage.resolve("referenced-0000.xlsx")).exists();
        assertThat(this.fileStorage.resolve("referenced-1104.xlsx")).exists();
    }

    @Test
    void singleFileExceptionDoesNotBlockOtherOrphansAndIsRetried() throws Exception {
        writeOldFile("000-poison.xlsx");
        for (int i = 0; i < 150; i++) {
            writeOldFile(String.format("z-orphan-%03d.xlsx", i));
        }
        AtomicBoolean poisonFails = new AtomicBoolean(true);
        when(this.taskFileRepository.existsByStoragePath(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            if ("000-poison.xlsx".equals(key) && poisonFails.get()) {
                throw new IllegalStateException("poison reference check");
            }
            return false;
        });
        FileUploadCleanup cleanup = cleanup();

        for (int round = 0; round < 3; round++) {
            assertThat(cleanup.cleanupOnceIfLeader()).isTrue();
        }

        assertThat(this.fileStorage.resolve("000-poison.xlsx")).exists();
        assertThat(this.fileStorage.resolve("z-orphan-000.xlsx")).doesNotExist();
        assertThat(this.fileStorage.resolve("z-orphan-149.xlsx")).doesNotExist();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ORPHAN_SCAN_KEY))
                .as("异常文件未标记已处理，代次保留待后续轮次重试").isTrue();
        poisonFails.set(false);
        assertThat(cleanup.cleanupOnceIfLeader()).isTrue();
        assertThat(this.fileStorage.resolve("000-poison.xlsx")).doesNotExist();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ORPHAN_SCAN_KEY))
                .as("重试成功且整目录完成后重置代次").isFalse();
    }

    private void writeOldFile(String name) throws Exception {
        Path path = this.storageRoot.resolve(name);
        Files.write(path, "bytes".getBytes(StandardCharsets.UTF_8));
        long expiredAt = System.currentTimeMillis() - FileUploadMetadataStore.METADATA_TTL.toMillis() - 60_000L;
        Files.setLastModifiedTime(path, FileTime.fromMillis(expiredAt));
    }

    private FileUploadCleanup cleanup() {
        return new FileUploadCleanup(this.metadataStore, this.fileStorage, this.taskFileRepository, this.redis);
    }

    private String storeFile(String name) throws Exception {
        return this.fileStorage.store(new ByteArrayInputStream("bytes".getBytes(StandardCharsets.UTF_8)), name).key();
    }

    private void ageFile(String fileId) throws Exception {
        long expiredAt = System.currentTimeMillis() - FileUploadMetadataStore.METADATA_TTL.toMillis() - 60_000L;
        Files.setLastModifiedTime(this.fileStorage.resolve(fileId), FileTime.fromMillis(expiredAt));
    }

    private FileUploadMetadataStore.FileUploadMetadata metadata(String fileId) {
        return new FileUploadMetadataStore.FileUploadMetadata(this.tenantId, 101L, fileId, "live.xlsx", 5L,
                "digest", FileUploadMetadataStore.STATUS_AVAILABLE, null, null, null, null);
    }
}
