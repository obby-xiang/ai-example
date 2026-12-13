package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.ProtocolJson;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactRefTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static ArtifactRef ref() {
        return new ArtifactRef("file-1", 3L, SHA, "报告.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", 4096L,
                "导出完成", "前 2048 字预览");
    }

    @Test
    void completeEnvelopeCarriesEightFieldsAndStorageField() throws Exception {
        ArtifactRef ref = ref();

        assertThat(ref.artifactId()).isEqualTo("file-1");
        assertThat(ref.version()).isEqualTo(3L);
        assertThat(ref.sha256()).isEqualTo(SHA);
        assertThat(ref.name()).isEqualTo("报告.xlsx");
        assertThat(ref.mime()).isEqualTo(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        assertThat(ref.size()).isEqualTo(4096L);
        assertThat(ref.summary()).isEqualTo("导出完成");
        assertThat(ref.preview()).isEqualTo("前 2048 字预览");
        assertThat(ref.storageField()).isEqualTo("file-1:3");
        assertThat(ArtifactRef.storageField("file-1", 3L)).isEqualTo("file-1:3");
        assertThat(ref.isVerifiable()).isTrue();
        assertThat(ArtifactRef.class.getRecordComponents()).extracting(
                component -> component.getName()).containsExactly("artifactId", "version", "sha256",
                "name", "mime", "size", "summary", "preview");
        for (RecordComponent component : ArtifactRef.class.getRecordComponents()) {
            assertThat(ArtifactRef.class.getDeclaredField(component.getName())
                    .getAnnotation(JsonProperty.class)).as(component.getName()).isNotNull();
        }
    }

    @Test
    void rejectsMissingOrInvalidRequiredFields() {
        assertThatThrownBy(() -> new ArtifactRef(" ", 1L, SHA, "n", "m", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 0L, SHA, "n", "m", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 1L, SHA, " ", "m", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 1L, SHA, "n", "", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 1L, SHA, "n", "m", -1L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 1L, SHA, "n", "m", 0L, " ", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingHashIsUnverifiableButMalformedHashIsRejected() {
        ArtifactRef missing = new ArtifactRef("id", 1L, null, "n", "m", 0L, "s", null);
        assertThat(missing.sha256()).isNull();
        assertThat(missing.isVerifiable()).isFalse();

        assertThatThrownBy(() -> new ArtifactRef("id", 1L, SHA.toUpperCase(), "n", "m", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 1L, SHA.substring(1), "n", "m", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactRef("id", 1L, "g".repeat(64), "n", "m", 0L, "s", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void previewIsGraphemeBoundedAndJsonHasNoForbiddenFields() throws Exception {
        String preview = "a".repeat(ArtifactRef.PREVIEW_MAX_CHARS - 1) + "😀" + "b";
        ArtifactRef ref = new ArtifactRef("id", 1L, SHA, "n", "m", 0L, "s", preview);

        assertThat(ref.preview().length()).isLessThanOrEqualTo(ArtifactRef.PREVIEW_MAX_CHARS);
        for (int i = 0; i < ref.preview().length(); i++) {
            char ch = ref.preview().charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertThat(i + 1 < ref.preview().length()).isTrue();
                assertThat(Character.isLowSurrogate(ref.preview().charAt(i + 1))).isTrue();
                i++;
            } else {
                assertThat(Character.isLowSurrogate(ch)).isFalse();
            }
        }

        String json = ProtocolJson.WRITER.writeValueAsString(ref);
        Map<String, Object> fields = ProtocolJson.MAP_READER.readValue(json);
        assertThat(fields).containsOnlyKeys("artifactId", "version", "sha256", "name", "mime",
                "size", "summary", "preview");
        assertThat(fields).doesNotContainKeys("toolCallId", "content", "url", "path", "token",
                "storagePath", "signedUrl");
    }

    @Test
    void pointerRejectsVersionOutsideLongRange() {
        assertThatThrownBy(() -> ArtifactRef.pointerField(
                "{\"artifactId\":\"file-1\",\"version\":18446744073709551621}"))
                .as("2^64+5 的 BigInteger 不得折成 5")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pointerRejectsTrailingTokens() {
        assertThatThrownBy(() -> ArtifactRef.pointerField(
                "{\"artifactId\":\"file-1\",\"version\":1} true"))
                .as("合法指针后的尾随 token 必须拒绝")
                .isInstanceOf(IllegalArgumentException.class);
    }

}
