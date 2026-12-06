package com.example.configmgr.ai.form;

/**
 * 配置项选择表单结构化错误的机器可读码白名单（前端按码点亮字段 / 决定是否可重试）。
 *
 * <p>命名口径：{@code 层级_对象_问题}，层级三档 —— {@code ARG_}（工具入参）、
 * {@code FORM_/FIELD_/OPTION_}（schema 本身）、{@code VALUE_}（回灌值）。
 */
public final class FormIssueCodes {

    private FormIssueCodes() {
    }

    // ── 工具入参 ────────────────────────────────────────────────────────────

    public static final String ARG_NOT_OBJECT = "ARG_NOT_OBJECT";
    public static final String ARG_EXTRA_KEY = "ARG_EXTRA_KEY";
    public static final String ARG_MISSING_FORM = "ARG_MISSING_FORM";

    // ── 表单级 ──────────────────────────────────────────────────────────────

    public static final String FORM_NOT_OBJECT = "FORM_NOT_OBJECT";
    public static final String FORM_EXTRA_ATTRIBUTE = "FORM_EXTRA_ATTRIBUTE";
    public static final String FORM_TOO_LARGE = "FORM_TOO_LARGE";
    public static final String FORM_PURPOSE_INVALID = "FORM_PURPOSE_INVALID";
    public static final String FORM_SLOT_ALREADY_KNOWN = "FORM_SLOT_ALREADY_KNOWN";
    public static final String FORM_TITLE_INVALID = "FORM_TITLE_INVALID";
    public static final String FORM_TITLE_TOO_LONG = "FORM_TITLE_TOO_LONG";
    public static final String FORM_FIELDS_MISSING = "FORM_FIELDS_MISSING";
    public static final String FORM_FIELDS_NOT_ARRAY = "FORM_FIELDS_NOT_ARRAY";
    public static final String FORM_FIELDS_TOO_MANY = "FORM_FIELDS_TOO_MANY";

    // ── 字段级 ──────────────────────────────────────────────────────────────

    public static final String FIELD_NOT_OBJECT = "FIELD_NOT_OBJECT";
    public static final String FIELD_EXTRA_ATTRIBUTE = "FIELD_EXTRA_ATTRIBUTE";
    public static final String FIELD_KEY_MISSING = "FIELD_KEY_MISSING";
    public static final String FIELD_KEY_INVALID = "FIELD_KEY_INVALID";
    public static final String FIELD_LABEL_MISSING = "FIELD_LABEL_MISSING";
    public static final String FIELD_LABEL_TOO_LONG = "FIELD_LABEL_TOO_LONG";
    public static final String FIELD_TYPE_MISSING = "FIELD_TYPE_MISSING";
    public static final String FIELD_TYPE_UNSUPPORTED = "FIELD_TYPE_UNSUPPORTED";
    public static final String FIELD_REQUIRED_INVALID = "FIELD_REQUIRED_INVALID";

    // ── 选项级 ──────────────────────────────────────────────────────────────

    public static final String OPTIONS_MISSING = "OPTIONS_MISSING";
    public static final String OPTIONS_NOT_ARRAY = "OPTIONS_NOT_ARRAY";
    public static final String OPTIONS_EMPTY = "OPTIONS_EMPTY";
    public static final String OPTION_NOT_OBJECT = "OPTION_NOT_OBJECT";
    public static final String OPTION_EXTRA_ATTRIBUTE = "OPTION_EXTRA_ATTRIBUTE";
    public static final String OPTION_VALUE_MISSING = "OPTION_VALUE_MISSING";
    public static final String OPTION_VALUE_TOO_LONG = "OPTION_VALUE_TOO_LONG";
    public static final String OPTION_VALUE_DUPLICATE = "OPTION_VALUE_DUPLICATE";
    public static final String OPTION_LABEL_TOO_LONG = "OPTION_LABEL_TOO_LONG";

    // ── 默认值 ──────────────────────────────────────────────────────────────

    public static final String DEFAULT_TYPE_MISMATCH = "DEFAULT_TYPE_MISMATCH";
    public static final String DEFAULT_OUT_OF_OPTIONS = "DEFAULT_OUT_OF_OPTIONS";
    public static final String DEFAULT_DUPLICATE = "DEFAULT_DUPLICATE";

    // ── 回灌值 ──────────────────────────────────────────────────────────────

    public static final String RESULT_NOT_OBJECT = "RESULT_NOT_OBJECT";
    public static final String RESULT_SCHEMA_UNAVAILABLE = "RESULT_SCHEMA_UNAVAILABLE";
    public static final String RESULT_TOO_LARGE = "RESULT_TOO_LARGE";
    public static final String RESULT_UNKNOWN_FIELD = "RESULT_UNKNOWN_FIELD";
    /**
     * 选择提交的展示快照形状/编码对应/行数或体积不合法（不是表单字段）。
     */
    public static final String RESULT_DISPLAY_SNAPSHOT_INVALID = "RESULT_DISPLAY_SNAPSHOT_INVALID";
    public static final String VALUE_REQUIRED_MISSING = "VALUE_REQUIRED_MISSING";
    public static final String VALUE_TYPE_MISMATCH = "VALUE_TYPE_MISMATCH";
    public static final String VALUE_OUT_OF_OPTIONS = "VALUE_OUT_OF_OPTIONS";
    public static final String VALUE_DUPLICATE = "VALUE_DUPLICATE";
    public static final String VALUE_TOO_FEW_ITEMS = "VALUE_TOO_FEW_ITEMS";

}
