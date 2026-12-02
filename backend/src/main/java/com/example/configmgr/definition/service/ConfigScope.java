package com.example.configmgr.definition.service;

import com.example.configmgr.definition.entity.ConfigDefinition;

import java.util.Map;

public final class ConfigScope {

    private ConfigScope() {
    }

    public static String scopeType(ConfigDefinition definition) {
        return definition.getLevel().name();
    }

    public static String scopeKey(ConfigDefinition definition, Map<String, Object> row) {
        if (definition.getLevel() == ConfigDefinition.ConfigLevel.GLOBAL) {
            return null;
        }
        String fieldCode = definition.getLevel() == ConfigDefinition.ConfigLevel.COUNTRY
                ? "territoryCode" : "taxUnitCode";
        Object value = row.get(fieldCode);
        return value == null ? null : String.valueOf(value);
    }
}
