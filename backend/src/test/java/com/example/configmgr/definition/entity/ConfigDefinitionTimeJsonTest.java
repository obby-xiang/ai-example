package com.example.configmgr.definition.entity;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigDefinitionTimeJsonTest {

    @Test
    void timesSerializeAsIsoLocalSecondsAndInputCannotTamperServerValues() throws Exception {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("CODE");
        definition.setName("名称");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setCreatedAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_000_000));
        definition.setUpdatedAt(LocalDateTime.of(2026, 1, 2, 3, 4, 6, 456_000_000));

        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(definition);

        assertThat(json).contains("\"createdAt\":\"2026-01-02T03:04:05\"");
        assertThat(json).contains("\"updatedAt\":\"2026-01-02T03:04:06\"");
        assertThat(json).doesNotContain(".123").doesNotContain(".456");

        String request = """
                {"code":"CODE","name":"名称","level":"GLOBAL",
                 "createdAt":"2000-01-01T00:00:00","updatedAt":"2000-01-01T00:00:00"}""";
        ConfigDefinition parsed = AiJsonUtils.OBJECT_MAPPER.readValue(request, ConfigDefinition.class);

        assertThat(parsed.getCreatedAt()).isNull();
        assertThat(parsed.getUpdatedAt()).isNull();
    }
}
