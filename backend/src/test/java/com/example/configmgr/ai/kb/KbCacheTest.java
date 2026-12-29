package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 追加 3 矩阵：键族、TTL 策略（文档/索引/清单/代次 30 分钟、锁 30s）、版本号、比对删除锁。
 */
class KbCacheTest {

    private final InMemoryKbCacheStore store = new InMemoryKbCacheStore();

    private final KbCache cache = new KbCache(this.store);

    @Test
    void keyFamilyIsStable() {
        assertThat(KbCache.DOC_PREFIX).isEqualTo("kb:cache:v1:doc:");
        assertThat(KbCache.docKey("region-tariff")).isEqualTo("kb:cache:v1:doc:region-tariff");
        assertThat(KbCache.DOC_IDS_KEY).isEqualTo("kb:cache:v1:docs");
        assertThat(KbCache.MANIFEST_KEY).isEqualTo("kb:cache:v1:manifest");
        assertThat(KbCache.GENERATION_KEY).isEqualTo("kb:cache:v1:manifest:generation");
        assertThat(KbCache.LOCK_KEY).isEqualTo("kb:cache:v1:{kb:cache:v1:manifest}:refresh:lock");
        String hashTag = KbCache.LOCK_KEY.substring(KbCache.LOCK_KEY.indexOf('{') + 1, KbCache.LOCK_KEY.indexOf('}'));
        assertThat(hashTag).isEqualTo(KbCache.MANIFEST_KEY);
    }

    @Test
    void docIndexManifestAndGenerationHaveThirtyMinuteTtlWhileLockHas30s() {
        this.cache.putDoc("a", new KbCache.DocEntry("# A\\n正文", "etag-a", "sha-a", "2026-10-01"));
        long generation = this.cache.nextGeneration();
        this.cache.putDocIds(List.of("a"), generation);
        assertThat(this.cache.lock("token-m", Duration.ofSeconds(30))).isTrue();
        assertThat(this.cache.isManifestPublished(new KbCache.ManifestEntry("etag-m", "1", "{\"docs\":[]}"),
                generation, "token-m")).isTrue();

        // 30 分钟 = 默认 10 分钟刷新周期的 3 倍（允许两次短暂失败后由下一次恢复刷新续期）。
        assertThat(this.cache.ttl(KbCache.docKey("a"))).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(KbCache.DOC_IDS_KEY)).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(KbCache.MANIFEST_KEY)).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(KbCache.GENERATION_KEY)).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(KbCache.LOCK_KEY)).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void generationIsMonotonicAndManifestRoundTrips() {
        assertThat(this.cache.generation()).isZero();
        assertThat(this.cache.nextGeneration()).isEqualTo(1L);
        assertThat(this.cache.nextGeneration()).isEqualTo(2L);
        assertThat(this.cache.generation()).isEqualTo(2L);

        assertThat(this.cache.lock("token-v", Duration.ofSeconds(30))).isTrue();
        assertThat(this.cache.isManifestPublished(new KbCache.ManifestEntry("etag", "2",
                "{\"version\":\"v2\",\"docs\":[]}"), 2L, "token-v")).isTrue();
        KbCache.ManifestEntry entry = this.cache.manifest().orElseThrow();
        assertThat(entry.etag()).isEqualTo("etag");
        assertThat(entry.version()).isEqualTo("2");
        assertThat(entry.json()).contains("\"v2\"");
    }

    @Test
    void unlockOnlyDeletesOwnToken() {
        this.cache.lock("mine", Duration.ofSeconds(30));

        assertThat(this.cache.isUnlocked("theirs")).isFalse();
        assertThat(this.cache.ttl(KbCache.LOCK_KEY)).isEqualTo(Duration.ofSeconds(30));
        assertThat(this.cache.isUnlocked("mine")).isTrue();
        assertThat(this.cache.ttl(KbCache.LOCK_KEY)).isEqualTo(Duration.ofMillis(-2));
    }

    @Test
    void lockExpiresAfterTtl() {
        this.cache.lock("token", Duration.ofSeconds(30));
        this.store.advance(Duration.ofSeconds(31));

        assertThat(this.cache.lock("next", Duration.ofSeconds(30))).isTrue();
    }
}
