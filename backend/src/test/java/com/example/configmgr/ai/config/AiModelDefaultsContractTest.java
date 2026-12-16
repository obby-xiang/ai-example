package com.example.configmgr.ai.config;

import com.example.configmgr.ai.config.db.AiProviderModel;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class AiModelDefaultsContractTest {

    private final AiConfigTestFixture fixture = new AiConfigTestFixture();

    @Test
    void h2V1SchemaOmitsCapabilityColumns() throws Exception {
        String sql = new ClassPathResource("db/migration/V1__schema.sql")
                .getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("\\s+", " ");

        assertThat(sql).doesNotContain("supports_tool_calling", "supports_reasoning", "supports_vision");
    }

    @Test
    void postgresqlV1SchemaOmitsCapabilityColumns() throws Exception {
        String sql = new ClassPathResource("db/postgresql/V1__schema.sql")
                .getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("\\s+", " ");

        assertThat(sql).doesNotContain("supports_tool_calling", "supports_reasoning", "supports_vision");
    }

    @Test
    void entityHasNoCapabilityFields() {
        assertThat(java.util.Arrays.stream(AiProviderModel.class.getDeclaredFields())
                .map(java.lang.reflect.Field::getName))
                .doesNotContain("supportsToolCalling", "supportsReasoning", "supportsVision");
    }

    @Test
    void envSeedLeavesWindowUnknownWithoutCapabilityFlags() {
        AiProviderModel model = this.fixture.service().envSeedModel();

        assertThat(model.getMaxContext()).isNull();
        assertThat(model.getModelId()).isNotBlank();
    }
}
