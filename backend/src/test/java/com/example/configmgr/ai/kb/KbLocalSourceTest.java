package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 矩阵 M25 + 本地源契约：manifest 解析、sha 实算、路径越界、单篇缺失。
 */
class KbLocalSourceTest {

    @Test
    void sampleManifestIsValidAndShaMatchesFiles() throws Exception {
        Path dir = KbTestSupport.samples();
        KbSource.ManifestFetch fetch = new LocalDirKbSource(dir).fetchManifest(null);

        assertThat(fetch.notModified()).isFalse();
        KbManifest manifest = fetch.manifest();
        manifest.validate();
        assertThat(manifest.docs()).hasSize(20);
        for (KbDocMeta doc : manifest.docs()) {
            Path file = dir.resolve(doc.effectiveFile());
            assertThat(Files.isRegularFile(file)).as(doc.id()).isTrue();
            String actual = KbHashing.sha256Text(Files.readString(file, StandardCharsets.UTF_8));
            assertThat(doc.sha()).as("manifest sha 必须与文件一致：" + doc.id()).isEqualTo(actual);
        }
    }

    /**
     * PM-9：manifest 的 sha 口径是生产归一化（去 BOM、CRLF/CR → LF），LF/CRLF 语义相同；
     * 内容变化必须改变 sha，否则增量判据会漏重建。
     */
    @Test
    void shaIsLineEndingInsensitiveButContentSensitive() {
        String lf = "# A\n正文\n";

        assertThat(KbHashing.sha256Text(lf))
                .as("LF 与 CRLF 归一后同 sha").isEqualTo(KbHashing.sha256Text(lf.replace("\n", "\r\n")));
        assertThat(KbHashing.sha256Text("\uFEFF" + lf))
                .as("首个 BOM 不计入 sha").isEqualTo(KbHashing.sha256Text(lf));
        assertThat(KbHashing.sha256Text(lf))
                .as("内容变化必须改变 sha").isNotEqualTo(KbHashing.sha256Text("# A\n正文改\n"));
    }

    @Test
    void declaredShaMismatchIsRejectedByNormalizedActualContent() throws Exception {
        Path root = KbTestSupport.tempDir("kb-sha-");
        KbTestSupport.write(root, "a.md", "# A\n正文\n");
        KbTestSupport.write(root, "manifest.json", """
                {"version":"v1","docs":[{"id":"a","title":"A","sha":"deadbeef","updated_at":"2026-01-01","file":"a.md"}]}
                """);

        // 现行契约：声明 sha 必须与"归一化后的正文实算"一致，否则整轮 fail-fast（不再静默覆写声明）。
        assertThatThrownBy(() -> new LocalDirKbSource(root).fetchManifest(null))
                .isInstanceOf(KbSourceException.class)
                .hasMessageContaining("does not match manifest")
                .hasMessageContaining("a");
    }

    @Test
    void nullOrEmptyManifestBytesAreRejectedAsSourceFailure() {
        assertThatThrownBy(() -> KbManifest.parse(null))
                .isInstanceOf(KbSourceException.class)
                .hasMessageContaining("missing or empty");
        assertThatThrownBy(() -> KbManifest.parse(new byte[0]))
                .isInstanceOf(KbSourceException.class)
                .hasMessageContaining("missing or empty");
    }

    @Test
    void missingManifestFailsWithActionableMessage() throws Exception {
        Path root = KbTestSupport.tempDir("kb-nomanifest-");
        assertThatThrownBy(() -> new LocalDirKbSource(root).fetchManifest(null))
                .isInstanceOf(KbSourceException.class)
                .hasMessageContaining("manifest.json");
    }

    @Test
    void pathTraversalIsRejected() throws Exception {
        Path root = KbTestSupport.tempDir("kb-traversal-");
        KbTestSupport.write(root, "manifest.json", """
                {"version":"v1","docs":[{"id":"evil","title":"Evil","file":"../outside.md"}]}
                """);
        assertThatThrownBy(() -> new LocalDirKbSource(root).fetchManifest(null))
                .isInstanceOf(KbSourceException.class)
                .hasMessageContaining("escapes the knowledge directory");
    }

    @Test
    void missingDocumentFailsTheWholeRefresh() throws Exception {
        Path root = KbTestSupport.tempDir("kb-missingdoc-");
        KbTestSupport.write(root, "manifest.json", """
                {"version":"v1","docs":[{"id":"gone","title":"Gone","file":"gone.md"}]}
                """);
        assertThatThrownBy(() -> new LocalDirKbSource(root).fetchManifest(null))
                .isInstanceOf(KbSourceException.class)
                .hasMessageContaining("does not exist");
    }
}
