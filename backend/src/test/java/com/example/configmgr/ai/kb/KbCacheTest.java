package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 追加 3 矩阵：租户键族、TTL 策略（文档/索引/清单/代次 30 分钟、锁 30s）、版本号、比对删除锁。
 */
class KbCacheTest {

    private final InMemoryKbCacheStore store = new InMemoryKbCacheStore();

    private final KbCache cache = new KbCache(this.store, 1L);

    @Test
    void keyFamilyIsStableAndTenantScoped() {
        assertThat(KbCache.docKey(1L, "region-tariff")).isEqualTo("kb:cache:t:1:doc:region-tariff");
        assertThat(KbCache.docKey(2L, "region-tariff")).isEqualTo("kb:cache:t:2:doc:region-tariff");
        assertThat(KbCache.manifestKey(1L)).isEqualTo("kb:cache:t:1:manifest");
        assertThat(KbCache.generationKey(1L)).isEqualTo("kb:cache:t:1:manifest:generation");
        assertThat(KbCache.docsKey(1L)).isEqualTo("kb:cache:t:1:docs");
        assertThat(KbCache.lockKey(1L)).isEqualTo("kb:cache:{kb:cache:t:1:manifest}:refresh:lock");
        assertThat(this.cache.docKeyOf("region-tariff")).isEqualTo(KbCache.docKey(1L, "region-tariff"));
    }

    @Test
    void docIndexManifestAndGenerationHaveThirtyMinuteTtlWhileLockHas30s() {
        this.cache.putDoc("a", new KbCache.DocEntry("# A\\n正文", "etag-a", "sha-a", "2026-10-01"));
        long generation = this.cache.nextGeneration();
        this.cache.putDocIds(List.of("a"), generation);
        assertThat(this.cache.tryLock("token-m", Duration.ofSeconds(30))).isTrue();
        assertThat(this.cache.publishManifest(new KbCache.ManifestEntry("etag-m", "1", "{\"docs\":[]}"),
                generation, "token-m")).isTrue();

        // 30 分钟 = 默认 10 分钟刷新周期的 3 倍（允许两次短暂失败后由下一次恢复刷新续期）。
        assertThat(this.cache.ttl(this.cache.docKeyOf("a"))).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(this.cache.docsKey())).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(this.cache.manifestKey())).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(this.cache.generationKey())).isEqualTo(Duration.ofMinutes(30));
        assertThat(this.cache.ttl(this.cache.lockKey())).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void generationIsMonotonicAndManifestRoundTrips() {
        assertThat(this.cache.generation()).isZero();
        assertThat(this.cache.nextGeneration()).isEqualTo(1L);
        assertThat(this.cache.nextGeneration()).isEqualTo(2L);
        assertThat(this.cache.generation()).isEqualTo(2L);

        assertThat(this.cache.tryLock("token-v", Duration.ofSeconds(30))).isTrue();
        assertThat(this.cache.publishManifest(new KbCache.ManifestEntry("etag", "2",
                "{\"version\":\"v2\",\"docs\":[]}"), 2L, "token-v")).isTrue();
        KbCache.ManifestEntry entry = this.cache.manifest().orElseThrow();
        assertThat(entry.etag()).isEqualTo("etag");
        assertThat(entry.version()).isEqualTo("2");
        assertThat(entry.json()).contains("\"v2\"");
    }

    @Test
    void unlockOnlyDeletesOwnToken() {
        this.cache.tryLock("mine", Duration.ofSeconds(30));

        assertThat(this.cache.unlock("theirs")).isFalse();
        assertThat(this.cache.ttl(this.cache.lockKey())).isEqualTo(Duration.ofSeconds(30));
        assertThat(this.cache.unlock("mine")).isTrue();
        assertThat(this.cache.ttl(this.cache.lockKey())).isEqualTo(Duration.ofMillis(-2));
    }

    @Test
    void lockExpiresAfterTtl() {
        this.cache.tryLock("token", Duration.ofSeconds(30));
        this.store.advance(Duration.ofSeconds(31));

        assertThat(this.cache.tryLock("next", Duration.ofSeconds(30))).isTrue();
    }
}
