package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.lang.NonNull;

import java.util.Objects;

public final class ConfigRowIdentity {

    private ConfigRowIdentity() {
    }

    public static void requireWritable(@NonNull ConfigDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        boolean hasKey = CollectionUtils.emptyIfNull(definition.getFields()).stream()
                .filter(Objects::nonNull)
                .anyMatch(ConfigField::isKey);
        if (!hasKey) {
            throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_PRIMARY_KEY_REQUIRED,
                    "该配置定义未设置主键，无法写入数据");
        }
    }
}
