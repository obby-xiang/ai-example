package com.example.configmgr.file;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 真实 Redis（127.0.0.1:6379）集成：UUID 前缀键，结束后清理；验证 TTL、CAS 生命周期、
 * 并发唯一胜者与到期清理。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:file-upload-metadata-redis;DB_CLOSE_DELAY=-1"
})
class FileUploadMetadataStoreRedisTest {

    private static final String INDEX_KEY = FileUploadMetadataStore.INDEX_KEY;

    @Autowired
    private FileUploadMetadataStore store;

    @Autowired
    private StringRedisTemplate redis;

    private final long tenantId = 900_000_000L + Math.abs(UUID.randomUUID().getLeastSignificantBits() % 100_000L);

    private final long userId = 101L;

    private String fileId;

    @AfterEach
    void cleanup() {
        if (this.fileId != null) {
            this.redis.delete(FileUploadMetadataStore.key(this.tenantId, this.userId, this.fileId));
            this.redis.delete(FileUploadMetadataStore.ownerKey(this.fileId));
            this.redis.opsForZSet().remove(INDEX_KEY, this.tenantId + ":" + this.userId + ":" + this.fileId);
        }
        Long remaining = this.redis.opsForZSet().zCard(INDEX_KEY);
        if (remaining != null && remaining == 0L) {
            this.redis.delete(INDEX_KEY);
        }
    }

    @Test
    void saveFindAndMetadataTtl() {
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata();
        this.store.save(metadata);

        String key = FileUploadMetadataStore.key(this.tenantId, this.userId, this.fileId);
        assertThat(this.store.find(this.tenantId, this.userId, this.fileId)).contains(metadata);
        Long ttlSeconds = this.redis.getExpire(key);
        assertThat(ttlSeconds).isNotNull().isGreaterThan(0L)
                .isLessThanOrEqualTo(FileUploadMetadataStore.METADATA_TTL.toSeconds());
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, this.tenantId + ":" + this.userId + ":" + this.fileId))
                .isNotNull();
        assertThat(this.redis.getExpire(INDEX_KEY, TimeUnit.SECONDS))
                .as("索引不设置与成员相同的固定 TTL，空索引由清理维护").isEqualTo(-1L);
        assertThat(this.redis.getExpire(FileUploadMetadataStore.ownerKey(this.fileId), TimeUnit.SECONDS))
                .isNotNull().isPositive();
        assertThat(this.redis.opsForValue().get(FileUploadMetadataStore.ownerKey(this.fileId)))
                .isEqualTo(this.tenantId + ":" + this.userId);
    }

    @Test
    void consumeAndReleaseRenewOwnerAndIndexMemberScoreWithoutIndexTtl() {
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata();
        this.store.save(metadata);
        String member = this.tenantId + ":" + this.userId + ":" + this.fileId;
        String ownerKey = FileUploadMetadataStore.ownerKey(this.fileId);
        this.redis.expire(ownerKey, Duration.ofSeconds(5));
        this.redis.opsForZSet().add(INDEX_KEY, member, 1.0);
        long consumeStartedAt = System.currentTimeMillis();

        assertThat(this.store.consume(metadata, 77L, "A", "EXCEL", "b1").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED);
        assertOwnerAndIndexRenewed(ownerKey, member, consumeStartedAt);

        this.redis.expire(ownerKey, Duration.ofSeconds(5));
        this.redis.opsForZSet().add(INDEX_KEY, member, 1.0);
        long releaseStartedAt = System.currentTimeMillis();
        this.store.release(metadata, 77L, "b1");
        assertOwnerAndIndexRenewed(ownerKey, member, releaseStartedAt);
        assertThat(this.store.find(this.tenantId, this.userId, this.fileId))
                .hasValueSatisfying(found -> assertThat(found.status())
                        .isEqualTo(FileUploadMetadataStore.STATUS_AVAILABLE));
    }

    private void assertOwnerAndIndexRenewed(String ownerKey, String member, long startedAt) {
        long ttlMs = FileUploadMetadataStore.METADATA_TTL.toMillis();
        assertThat(this.redis.getExpire(FileUploadMetadataStore.key(this.tenantId, this.userId, this.fileId),
                TimeUnit.SECONDS)).isNotNull().isGreaterThan(FileUploadMetadataStore.METADATA_TTL.toSeconds() / 2);
        assertThat(this.redis.getExpire(ownerKey, TimeUnit.SECONDS))
                .as("consume/release 必须同步续 owner TTL").isNotNull()
                .isGreaterThan(FileUploadMetadataStore.METADATA_TTL.toSeconds() / 2);
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, member))
                .as("consume/release 必须同步更新索引成员 score 为当前时间加元数据 TTL")
                .isNotNull().isGreaterThan((double) (startedAt + ttlMs - 60_000L));
        assertThat(this.redis.getExpire(INDEX_KEY, TimeUnit.SECONDS))
                .as("索引不再设置固定 TTL").isEqualTo(-1L);
    }

    @Test
    void consumeReleaseAndSettleLifecycle() {
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata();
        this.store.save(metadata);

        FileUploadMetadataStore.ConsumeResult first = this.store.consume(metadata, 77L, "A", "EXCEL", "b1");
        assertThat(first.outcome()).isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED);
        assertThat(this.store.consume(metadata, 77L, "B", "EXCEL", "b1").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONFLICT);
        assertThat(this.store.consume(metadata, 77L, "A", "EXCEL", "b2").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.SAME_TARGET_IN_PROGRESS);

        this.store.release(metadata, 77L, "b1");
        assertThat(this.store.find(this.tenantId, this.userId, this.fileId))
                .hasValueSatisfying(found -> assertThat(found.status())
                        .isEqualTo(FileUploadMetadataStore.STATUS_AVAILABLE));
        assertThat(this.store.consume(metadata, 77L, "A", "EXCEL", "b3").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED);

        this.store.settleAndDelete(metadata, 77L, "A", "b3");
        assertThat(this.store.find(this.tenantId, this.userId, this.fileId)).isEmpty();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.key(this.tenantId, this.userId, this.fileId)))
                .isFalse();
        assertThat(this.redis.hasKey(FileUploadMetadataStore.ownerKey(this.fileId))).isFalse();
        assertThat(this.redis.opsForZSet().score(INDEX_KEY,
                this.tenantId + ":" + this.userId + ":" + this.fileId)).isNull();
        assertThat(this.store.consume(metadata, 77L, "A", "EXCEL", "b4").outcome())
                .isEqualTo(FileUploadMetadataStore.ConsumeResult.Outcome.MISSING);
    }

    @Test
    void concurrentConsumeHasExactlyOneWinner() throws Exception {
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata();
        this.store.save(metadata);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<FileUploadMetadataStore.ConsumeResult> left = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return this.store.consume(metadata, 88L, "A", "EXCEL", "left");
            });
            Future<FileUploadMetadataStore.ConsumeResult> right = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return this.store.consume(metadata, 88L, "B", "EXCEL", "right");
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<FileUploadMetadataStore.ConsumeResult.Outcome> outcomes = List.of(left.get(10, TimeUnit.SECONDS).outcome(),
                    right.get(10, TimeUnit.SECONDS).outcome());
            assertThat(outcomes).containsExactlyInAnyOrder(
                    FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED,
                    FileUploadMetadataStore.ConsumeResult.Outcome.CONFLICT);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cleanupExpiredDeletesOnlyUnreferencedFilesAndKeepsLiveMetadata() {
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata();
        this.store.save(metadata);
        FileStorageService storage = mock(FileStorageService.class);
        String member = this.tenantId + ":" + this.userId + ":" + this.fileId;

        this.redis.opsForZSet().add(INDEX_KEY, member, System.currentTimeMillis() - 1_000L);
        assertThat(this.store.cleanupExpired(storage, key -> false)).isZero();
        verify(storage, never()).isDeleted(anyString());
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, member))
                .isNotNull().isGreaterThan((double) System.currentTimeMillis());

        this.redis.delete(FileUploadMetadataStore.key(this.tenantId, this.userId, this.fileId));
        this.redis.opsForZSet().add(INDEX_KEY, member, System.currentTimeMillis() - 1_000L);
        assertThat(this.store.cleanupExpired(storage, key -> true)).isZero();
        verify(storage, never()).isDeleted(anyString());
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, member)).isNull();

        this.redis.opsForZSet().add(INDEX_KEY, member, System.currentTimeMillis() - 1_000L);
        when(storage.isDeleted(this.fileId)).thenReturn(true);
        assertThat(this.store.cleanupExpired(storage, key -> false)).isEqualTo(1);
        verify(storage).isDeleted(this.fileId);
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, member)).isNull();
    }

    @Test
    void deleteFailureKeepsIndexForRetryAndIsNotCountedAsSuccess() {
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata();
        String member = this.tenantId + ":" + this.userId + ":" + this.fileId;
        this.redis.opsForZSet().add(INDEX_KEY, member, System.currentTimeMillis() - 1_000L);
        FileStorageService storage = mock(FileStorageService.class);
        when(storage.isDeleted(this.fileId)).thenReturn(false);

        assertThat(this.store.cleanupExpired(storage, key -> false)).isZero();

        verify(storage).isDeleted(this.fileId);
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, member))
                .as("物理删除失败必须保留索引等待下轮重试").isNotNull();

        when(storage.isDeleted(this.fileId)).thenReturn(true);
        assertThat(this.store.cleanupExpired(storage, key -> false)).isEqualTo(1);
        assertThat(this.redis.opsForZSet().score(INDEX_KEY, member)).isNull();
        assertThat(metadata.fileId()).isEqualTo(this.fileId);
    }

    private FileUploadMetadataStore.FileUploadMetadata metadata() {
        this.fileId = UUID.randomUUID() + ".xlsx";
        return new FileUploadMetadataStore.FileUploadMetadata(this.tenantId, this.userId, this.fileId,
                "TASKS.xlsx", 10L, "digest", FileUploadMetadataStore.STATUS_AVAILABLE, null, null, null, null);
    }
}
