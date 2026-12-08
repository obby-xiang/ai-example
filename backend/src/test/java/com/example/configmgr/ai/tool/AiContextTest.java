package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiContextTest {

    @Test
    void toMapAndOfNormalizeNullEmptyExtra() {
        AiContext nullExtra = AiContext.of("tasks", "EXPORT", "SELECT_DEFS", 1L, null);
        nullExtra.setExtra(null);
        assertThat(nullExtra.toMap().get("extra")).isEqualTo(Map.of());

        AiContext emptyExtra = AiContext.of("tasks", "EXPORT", "SELECT_DEFS", 1L, Map.of());
        assertThat(emptyExtra.toMap().get("extra")).isEqualTo(Map.of());

        Map<String, Object> source = new LinkedHashMap<>();
        source.put("b", 2);
        source.put("a", 1);
        AiContext nonEmpty = AiContext.of("tasks", "EXPORT", "SELECT_DEFS", 1L, source);
        @SuppressWarnings("unchecked")
        Map<String, Object> mapped = (Map<String, Object>) nonEmpty.toMap().get("extra");
        assertThat(mapped).containsExactly(Map.entry("b", 2), Map.entry("a", 1));
        assertThatThrownBy(() -> mapped.put("c", 3)).isInstanceOf(UnsupportedOperationException.class);
        source.put("c", 3);
        assertThat(mapped).doesNotContainKey("c");

        AiContext copied = AiContext.of("tasks", "EXPORT", "SELECT_DEFS", 1L, null);
        assertThat(copied.getExtra()).isEmpty();
    }
}
