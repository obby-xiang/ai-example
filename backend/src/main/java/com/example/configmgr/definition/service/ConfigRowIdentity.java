package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.commons.collections4.CollectionUtils;

public final class ConfigRowIdentity {

    private ConfigRowIdentity() {
    }

    public static void requireWritable(ConfigDefinition definition) {
        if (CollectionUtils.emptyIfNull(definition.getFields()).stream().noneMatch(ConfigField::isKey)) {
            throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_PRIMARY_KEY_REQUIRED,
                    "Data writes are disabled because the definition has no key fields; "
                            + "define a row identity strategy before importing, publishing, or saving rows");
        }
    }
}
