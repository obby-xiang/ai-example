package com.example.configmgr.definition.service;

import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.ImportJobRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:htax-scope;DB_CLOSE_DELAY=-1")
class HtaxScopeTest {

    @Autowired
    private ImportJobRunner importJobRunner;

    @Test
    void countryAndTaxUnitScopesUseTheirOwnKeys() {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("SCOPE_TEST");
        definition.setLevel(ConfigDefinition.ConfigLevel.valueOf("COUNTRY"));
        ConfigField key = new ConfigField();
        key.setCode("code");
        key.setKey(true);
        definition.setFields(List.of(key));
        Job job = new Job();
        job.setTaskId(1L);

        ConfigStagingRow country = ReflectionTestUtils.invokeMethod(this.importJobRunner, "stagingRow",
                job, definition, "SCOPE_TEST", "COUNTRY", definition.getFields(),
                Map.of("code", "A", "territoryCode", "CN"));
        assertThat(country.getScopeType()).isEqualTo("COUNTRY");
        assertThat(country.getScopeKey()).isEqualTo("CN");
        String countryScope = ReflectionTestUtils.invokeMethod(ToolPreflightService.class, "scopeTypeOf", definition);
        assertThat(countryScope).isEqualTo("COUNTRY");

        definition.setLevel(ConfigDefinition.ConfigLevel.valueOf("TAX_UNIT"));
        ConfigStagingRow taxUnit = ReflectionTestUtils.invokeMethod(this.importJobRunner, "stagingRow",
                job, definition, "SCOPE_TEST", "TAX_UNIT", definition.getFields(),
                Map.of("code", "B", "taxUnitCode", "TU-001"));
        assertThat(taxUnit.getScopeType()).isEqualTo("TAX_UNIT");
        assertThat(taxUnit.getScopeKey()).isEqualTo("TU-001");
        String taxUnitScope = ReflectionTestUtils.invokeMethod(ToolPreflightService.class, "scopeTypeOf", definition);
        assertThat(taxUnitScope).isEqualTo("TAX_UNIT");
    }

    @Test
    void scopeNullBoundariesFailFastAndGlobalAcceptsNullRow() {
        assertThatThrownBy(() -> ConfigScope.scopeType(null))
                .isInstanceOf(NullPointerException.class);
        ConfigDefinition noLevel = new ConfigDefinition();
        assertThatThrownBy(() -> ConfigScope.scopeType(noLevel))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ConfigScope.scopeKey(null, Map.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ConfigScope.scopeKey(noLevel, Map.of()))
                .isInstanceOf(NullPointerException.class);

        ConfigDefinition global = new ConfigDefinition();
        global.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        assertThat(ConfigScope.scopeKey(global, null)).isNull();

        ConfigDefinition country = new ConfigDefinition();
        country.setLevel(ConfigDefinition.ConfigLevel.COUNTRY);
        assertThatThrownBy(() -> ConfigScope.scopeKey(country, null))
                .isInstanceOf(NullPointerException.class);
    }
}
