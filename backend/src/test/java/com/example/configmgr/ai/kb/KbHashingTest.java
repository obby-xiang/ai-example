package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KbHashingTest {

    @Test
    void normalizeTextNullIsEmptyAndKeepsCrlfBomContract() {
        assertThat(KbHashing.normalizeText(null)).isEmpty();
        assertThat(KbHashing.normalizeText("a\r\nb\rc")).isEqualTo("a\nb\nc");
        assertThat(KbHashing.normalizeText("\uFEFFa\nb")).isEqualTo("a\nb");
        assertThat(KbHashing.sha256Text(null)).isEqualTo(KbHashing.sha256Text(""));
    }
}
