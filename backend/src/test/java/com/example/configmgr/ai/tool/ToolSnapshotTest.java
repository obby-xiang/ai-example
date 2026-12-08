package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolSnapshotTest {

    @Test
    void emptyAndNullByToolKeyAreImmutable() {
        ToolSnapshot nullMap = new ToolSnapshot(null, "v1", "zh");
        assertThat(nullMap.byToolKey()).isEmpty();
        assertThatThrownBy(() -> nullMap.byToolKey().put("x", null))
                .isInstanceOf(UnsupportedOperationException.class);

        Map<String, ToolDefinitionOverride> source = new LinkedHashMap<>();
        ToolDefinitionOverride override = override("tool.key", "model");
        source.put("tool.key", override);
        ToolSnapshot snapshot = new ToolSnapshot(source, "v1", "zh");
        source.clear();
        assertThat(snapshot.byToolKey()).containsKey("tool.key");
        assertThatThrownBy(() -> snapshot.byToolKey().put("other", override))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void findUsesValueEqualityAndRejectsNullName() {
        ToolDefinitionOverride override = override("tool.key", "model");
        ToolSnapshot snapshot = new ToolSnapshot(Map.of("tool.key", override), "v1", "zh");

        assertThat(snapshot.find(new String("model"))).isSameAs(override);
        assertThat(snapshot.find(null)).isNull();

        ToolDefinitionOverride nullModel = override("tool.key", null);
        ToolSnapshot nullModelSnapshot = new ToolSnapshot(Map.of("tool.key", nullModel), "v1", "zh");
        assertThat(nullModelSnapshot.find("anything")).isNull();
    }

    private static ToolDefinitionOverride override(String toolKey, String modelName) {
        return new ToolDefinitionOverride(toolKey, modelName, null, null, null, null, "zh", "published");
    }
}
