package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * KB 缓存条目与快照必须落在当前租户边界内。
 */
class KbTenantIsolationTest {

    @Test
    void cacheEntriesAndKeysAreScopedToCurrentTenant() {
        InMemoryKbCacheStore store = new InMemoryKbCacheStore();

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            KbCache tenantOne = new KbCache(store);
            tenantOne.putDoc("same-doc", new KbCache.DocEntry("# one", "etag-1", "sha-1", "2026-10-01"));
            tenantOne.putDocIds(java.util.List.of("same-doc"));
            tenantOne.tryLock("token-1", java.time.Duration.ofSeconds(30));

            try (RequestContextUtils.SafeCloseable ignored2 = RequestContextUtils.useContext(2L, 201L)) {
                KbCache tenantTwo = new KbCache(store);
                assertThat(tenantTwo.doc("same-doc")).as("租户二不得读到租户一缓存").isEmpty();
                assertThat(tenantTwo.docIds()).isEmpty();
                assertThat(tenantTwo.tryLock("token-2", java.time.Duration.ofSeconds(30)))
                        .as("刷新锁按租户隔离").isTrue();
                tenantTwo.putDoc("same-doc", new KbCache.DocEntry("# two", "etag-2", "sha-2", "2026-10-02"));
                assertThat(tenantTwo.doc("same-doc").orElseThrow().content()).isEqualTo("# two");
            }

            assertThat(tenantOne.doc("same-doc").orElseThrow().content())
                    .as("租户二写同名文档不得覆盖租户一").isEqualTo("# one");
        }
    }

    @Test
    void serviceSnapshotsAndAdminViewsAreIsolatedByTenant() throws Exception {
        java.nio.file.Path root = KbTestSupport.tempDir("kb-tenant-iso-");
        java.nio.file.Path sharedDir = root.resolve("shared");
        KbTestSupport.write(sharedDir, "manifest.json",
                "{\"version\":\"v1\",\"docs\":[{\"id\":\"only-doc\",\"title\":\"隔离测试\",\"sha\":\""
                        + KbHashing.sha256Hex("# 隔离测试\n正文\n")
                        + "\",\"updated_at\":\"2026-10-01\",\"file\":\"only-doc.md\"}]}");
        KbTestSupport.write(sharedDir, "only-doc.md", "# 隔离测试\n正文\n");
        KbService service = new KbService(KbTestSupport.props(sharedDir, root.resolve("idx")),
                new LocalDirKbSource(sharedDir));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(service.refreshNow()).isTrue();
            assertThat(service.ready()).isTrue();
            assertThat(service.catalog()).hasSize(1);
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 201L)) {
            assertThat(service.ready()).as("租户二不得复用租户一快照").isFalse();
            assertThat(service.catalog()).isEmpty();
            assertThat(service.readDoc("only-doc", null, null, null).state())
                    .isEqualTo(KbReadResult.State.NOT_READY);
        }
        service.stop();
    }

    @Test
    void perTenantSourcesIndexesAndAdminViewsStaySeparated() throws Exception {
        java.nio.file.Path root = KbTestSupport.tempDir("kb-tenant-provider-");
        java.nio.file.Path tenantOneDir = root.resolve("tenant-1");
        java.nio.file.Path tenantTwoDir = root.resolve("tenant-2");
        KbTestSupport.write(tenantOneDir, "one.md", "# 租户一文档\n独占内容甲\n");
        KbTestSupport.write(tenantOneDir, "manifest.json",
                "{\"version\":\"v1\",\"docs\":[{\"id\":\"tenant-one-doc\",\"title\":\"租户一文档\",\"sha\":\""
                        + KbHashing.sha256Hex("# 租户一文档\n独占内容甲\n")
                        + "\",\"updated_at\":\"2026-10-01\",\"file\":\"one.md\"}]}");
        KbTestSupport.write(tenantTwoDir, "two.md", "# 租户二文档\n独占内容乙\n");
        KbTestSupport.write(tenantTwoDir, "manifest.json",
                "{\"version\":\"v1\",\"docs\":[{\"id\":\"tenant-two-doc\",\"title\":\"租户二文档\",\"sha\":\""
                        + KbHashing.sha256Hex("# 租户二文档\n独占内容乙\n")
                        + "\",\"updated_at\":\"2026-10-02\",\"file\":\"two.md\"}]}");
        KbService.KbSourceProvider provider = tenantId -> new LocalDirKbSource(
                tenantId == 1L ? tenantOneDir : tenantTwoDir);
        KbService service = new KbService(KbTestSupport.props(root, root.resolve("idx")), provider, null);
        try {
            try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                assertThat(service.refreshNow()).isTrue();
                assertThat(service.catalog()).extracting(KbDocMeta::id).containsExactly("tenant-one-doc");
                assertThat(service.readDoc("tenant-one-doc", null, null, null).state())
                        .isEqualTo(KbReadResult.State.OK);
                AiKbController controller = new AiKbController(service);
                assertThat(controller.docs().getData()).hasSize(1);
                assertThat(controller.docs().getData().getFirst().get("id")).isEqualTo("tenant-one-doc");
            }
            try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 201L)) {
                assertThat(service.ready()).as("租户二未刷新前看不到租户一快照").isFalse();
                assertThat(service.refreshNow()).isTrue();
                assertThat(service.catalog()).extracting(KbDocMeta::id).containsExactly("tenant-two-doc");
                assertThat(service.readDoc("tenant-two-doc", null, null, null).state())
                        .isEqualTo(KbReadResult.State.OK);
                assertThat(service.readDoc("tenant-one-doc", null, null, null).state())
                        .as("租户二读租户一文档必须不可见").isEqualTo(KbReadResult.State.DOC_NOT_FOUND);
                AiKbController controller = new AiKbController(service);
                assertThat(controller.docs().getData()).hasSize(1);
                assertThat(controller.docs().getData().getFirst().get("id")).isEqualTo("tenant-two-doc");
                assertThat(controller.status().getData()).containsEntry("doc_count", 1);
            }
        } finally {
            service.stop();
        }
    }
}
