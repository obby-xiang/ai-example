package com.example.configmgr.definition.service;

import com.example.configmgr.definition.entity.ConfigDefinition;
import org.springframework.lang.NonNull;

import java.util.Map;
import java.util.Objects;

public final class ConfigScope {

    private ConfigScope() {
    }

    public static String scopeType(@NonNull ConfigDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        ConfigDefinition.ConfigLevel level = Objects.requireNonNull(definition.getLevel(), "definition.level");
        return level.name();
    }

    public static String scopeKey(@NonNull ConfigDefinition definition, Map<String, Object> row) {
        Objects.requireNonNull(definition, "definition");
        ConfigDefinition.ConfigLevel level = Objects.requireNonNull(definition.getLevel(), "definition.level");
        if (level == ConfigDefinition.ConfigLevel.GLOBAL) {
            return null;
        }
        Objects.requireNonNull(row, "row");
        String fieldCode = level == ConfigDefinition.ConfigLevel.COUNTRY
                ? "territoryCode" : "taxUnitCode";
        Object value = row.get(fieldCode);
        return value == null ? null : String.valueOf(value);
    }
}
