package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigScopeNullnessTest {

    @Test
    void scopeTypeAndKeyRejectNullDefinition() {
        assertThatThrownBy(() -> ConfigScope.scopeType(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ConfigScope.scopeKey(null, Map.of())).isInstanceOf(NullPointerException.class);
    }

    @Test
    void scopeKeySerializesNumericValueAndKeepsNull() {
        ConfigDefinition country = definition(ConfigDefinition.ConfigLevel.COUNTRY);
        assertThat(ConfigScope.scopeKey(country, Map.of("territoryCode", 123))).isEqualTo("123");
        assertThat(ConfigScope.scopeKey(country, Map.of())).isNull();

        ConfigDefinition global = definition(ConfigDefinition.ConfigLevel.GLOBAL);
        assertThat(ConfigScope.scopeKey(global, null)).isNull();
    }

    @Test
    void requireWritableKeepsNullFieldBoundaries() {
        assertThatThrownBy(() -> ConfigRowIdentity.requireWritable(null)).isInstanceOf(NullPointerException.class);

        ConfigDefinition nullFields = definition(ConfigDefinition.ConfigLevel.GLOBAL);
        nullFields.setFields(null);
        assertThatThrownBy(() -> ConfigRowIdentity.requireWritable(nullFields))
                .isInstanceOf(CodedIllegalArgumentException.class)
                .satisfies(ex -> assertThat(((CodedIllegalArgumentException) ex).getCode())
                        .isEqualTo(ErrorCodes.DEFINITION_PRIMARY_KEY_REQUIRED));

        ConfigDefinition nullElement = definition(ConfigDefinition.ConfigLevel.GLOBAL);
        List<ConfigField> fields = new ArrayList<>();
        fields.add(null);
        nullElement.setFields(fields);
        assertThatThrownBy(() -> ConfigRowIdentity.requireWritable(nullElement))
                .isInstanceOf(CodedIllegalArgumentException.class)
                .satisfies(ex -> assertThat(((CodedIllegalArgumentException) ex).getCode())
                        .isEqualTo(ErrorCodes.DEFINITION_PRIMARY_KEY_REQUIRED));
    }

    private static ConfigDefinition definition(ConfigDefinition.ConfigLevel level) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("TEST");
        definition.setName("测试定义");
        definition.setLevel(level);
        definition.setFields(new ArrayList<>());
        return definition;
    }
}
