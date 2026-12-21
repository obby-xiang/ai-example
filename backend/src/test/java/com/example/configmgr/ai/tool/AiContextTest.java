package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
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

    @Test
    void fromMapRoundTripsNormalStringsAndDecimalTaskId() {
        AiContext original = AiContext.of("tasks", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE", Map.of("k", "v"));

        AiContext restored = AiContext.fromMap(original.toMap());

        assertThat(restored.getPage()).isEqualTo("tasks");
        assertThat(restored.getTaskType()).isEqualTo("EXPORT");
        assertThat(restored.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(restored.getTaskStatus()).isEqualTo("ACTIVE");
        assertThat(restored.getTaskId()).isEqualTo(42L);
        assertThat(restored.getExtra()).containsEntry("k", "v");
        assertThat(AiContext.fromMap(Map.<String, Object>of("taskId", "42")).getTaskId()).isEqualTo(42L);
    }

    @Test
    void fromMapAcceptsMathematicallyExactIntegerTaskIds() {
        assertThat(AiContext.fromMap(Map.<String, Object>of("taskId", 7)).getTaskId()).isEqualTo(7L);
        assertThat(AiContext.fromMap(Map.<String, Object>of("taskId", 7.0d)).getTaskId()).isEqualTo(7L);
    }

    @Test
    void fromMapRejectsNonStringTextFields() {
        for (String field : List.of("page", "taskType", "step", "taskStatus")) {
            assertThatThrownBy(() -> AiContext.fromMap(Map.<String, Object>of(field, 123)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(field);
        }
    }

    @Test
    void fromMapRejectsInvalidTaskIdTypesAndNonExactValues() {
        List<Object> invalid = List.of("not-a-number", "", "   ", "1.5", true, Map.of("x", 1), 1.5d,
                Double.NaN, Double.POSITIVE_INFINITY, "9223372036854775808");
        for (Object value : invalid) {
            assertThatThrownBy(() -> AiContext.fromMap(Map.<String, Object>of("taskId", value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("taskId");
        }
    }

    @Test
    void fromMapRejectsNonMapExtra() {
        assertThatThrownBy(() -> AiContext.fromMap(Map.<String, Object>of("extra", "not-a-map")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("extra");
        assertThatThrownBy(() -> AiContext.fromMap(Map.<String, Object>of("extra", List.of("x"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("extra");
    }
}
