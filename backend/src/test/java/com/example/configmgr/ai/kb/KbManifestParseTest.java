package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KbManifestParseTest {

    @Test
    void nullOrEmptyBytesFailWithSameSourceException() {
        assertThatThrownBy(() -> KbManifest.parse(null))
                .isInstanceOfSatisfying(KbSourceException.class,
                        ex -> assertThat(ex.getMessage()).contains("manifest.json is missing or empty"));
        assertThatThrownBy(() -> KbManifest.parse(new byte[0]))
                .isInstanceOfSatisfying(KbSourceException.class,
                        ex -> assertThat(ex.getMessage()).contains("manifest.json is missing or empty"));
        assertThatThrownBy(() -> KbManifest.parse("null".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(KbSourceException.class,
                        ex -> assertThat(ex.getMessage()).contains("parsed as null"));
    }
}
