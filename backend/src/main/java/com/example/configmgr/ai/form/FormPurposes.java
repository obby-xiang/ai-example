package com.example.configmgr.ai.form;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 生成式表单 {@code purpose} 的唯一注册定义与解析入口。
 *
 * <p>生成式表单只有两种用途：模型可用的 {@link #SELECT_DEFINITIONS} 配置项选择，以及仅宿主
 * {@code ReviewAssignmentForm} 可构造的 {@link #ASSIGN_REVIEWER} 复核人单选；选择表单必须显式声明
 * purpose，不再有缺省用途或其它通用澄清分支。
 */
public final class FormPurposes {

    /**
     * 收集配置项选择。
     */
    public static final String SELECT_DEFINITIONS = "SELECT_DEFINITIONS";

    /**
     * 提交复核的复核人单选（仅宿主可构造与下发）。
     */
    public static final String ASSIGN_REVIEWER = "ASSIGN_REVIEWER";

    private FormPurposes() {
    }

    /**
     * 表单是否显式声明为配置项选择。
     */
    public static boolean isSelection(JsonNode form) {
        return isPurpose(form, SELECT_DEFINITIONS);
    }

    /**
     * 表单是否显式声明为宿主复核人单选。
     */
    public static boolean isReviewAssignment(JsonNode form) {
        return isPurpose(form, ASSIGN_REVIEWER);
    }

    private static boolean isPurpose(JsonNode form, String expected) {
        if (form == null || !form.isObject()) {
            return false;
        }
        JsonNode purpose = form.get("purpose");
        return purpose != null && purpose.isTextual() && expected.equals(purpose.asText());
    }
}
