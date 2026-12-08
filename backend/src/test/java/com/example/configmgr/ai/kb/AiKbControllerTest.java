package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiKbControllerTest {

    @Test
    void docsKeepsNullAndTruncatesOnlyLongSha() {
        KbService kbService = mock(KbService.class);
        when(kbService.catalog()).thenReturn(List.of(
                meta("a", null), meta("b", "12345678901"), meta("c", "1234567890123")));
        AiKbController controller = new AiKbController(kbService);

        List<Map<String, Object>> docs = controller.docs().getData();

        assertThat(docs).hasSize(3);
        assertThat(docs.get(0).get("sha")).isNull();
        assertThat(docs.get(1).get("sha")).isEqualTo("12345678901");
        assertThat(docs.get(2).get("sha")).isEqualTo("123456789012…");
    }

    private static KbDocMeta meta(String id, String sha) {
        return new KbDocMeta(id, id, null, null, null, sha, null, null, null, null);
    }
}
