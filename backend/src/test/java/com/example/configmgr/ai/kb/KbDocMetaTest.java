package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KbDocMetaTest {

    @Test
    void blankFileAndSummaryFallBackWithoutChangingNullTitle() {
        KbDocMeta nullFile = meta("doc", "Title", null, null);
        assertThat(nullFile.effectiveFile()).isEqualTo("doc.md");
        assertThat(meta("doc", "Title", null, "").effectiveFile()).isEqualTo("doc.md");
        assertThat(meta("doc", "Title", null, "   ").effectiveFile()).isEqualTo("doc.md");
        assertThat(meta("doc", "Title", null, "sub/a.md").effectiveFile()).isEqualTo("sub/a.md");

        assertThat(meta("doc", "Title", "  ", null).displaySummary()).isEqualTo("Title");
        assertThat(meta("doc", "Title", "summary", null).displaySummary()).isEqualTo("summary");
        KbDocMeta noTitle = new KbDocMeta("doc", null, null, null, null, null, null, null, null, null);
        assertThat(noTitle.displaySummary()).isNull();
    }

    private static KbDocMeta meta(String id, String title, String summary, String file) {
        return new KbDocMeta(id, title, summary, null, null, null, null, file, null, null);
    }
}
