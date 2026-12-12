package com.example.configmgr.ai.form;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.Strings;

/**
 * 生成式表单 {@code purpose} 的唯一注册定义与解析入口。
 *
 * <p>生成式表单只剩配置项选择一种用途；选择表单必须显式声明 purpose，
 * 不再有缺省用途或其它通用澄清分支。
 */
public final class FormPurposes {

    /**
     * 收集配置项选择。
     */
    public static final String SELECT_DEFINITIONS = "SELECT_DEFINITIONS";

    private FormPurposes() {
    }

    /**
     * 表单是否显式声明为配置项选择。
     */
    public static boolean isSelection(JsonNode form) {
        if (form == null || !form.isObject()) {
            return false;
        }
        JsonNode purpose = form.get("purpose");
        return purpose != null && purpose.isTextual() && Strings.CS.equals(SELECT_DEFINITIONS, purpose.asText());
    }
}
