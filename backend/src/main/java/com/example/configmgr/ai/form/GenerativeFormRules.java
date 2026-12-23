package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 生成式表单的<b>白名单 schema 规则</b>（纯函数、无 Spring 依赖）。
 *
 * <p>生成式表单有两种用途：
 * <ul>
 * <li>{@link FormPurposes#SELECT_DEFINITIONS} 配置项选择：表单恰好一个字段 {@code defCodes}
 * （{@code multi_select}、{@code required=true}），选项是当次完整配置目录；回灌值为非空去重编码集合，
 * 并必须携带全量展示快照 {@code definitionDisplaySnapshot}（仅展示，不参与业务校验）。</li>
 * <li>{@link FormPurposes#ASSIGN_REVIEWER} 复核人单选：仅宿主可构造，恰好一个字段 {@code reviewerId}
 * （{@code single_select}、{@code required=true}），选项允许空数组仅展示，禁止 {@code defaultValue}
 * 与展示快照；回灌只接受候选闭集内的单个非空 {@code reviewerId}。</li>
 * </ul>
 *
 * <h2>上限</h2>
 * <p>生产配置目录固定少于 50 项；下列上限是<b>独立安全上限</b>，不是为更大的目录做通用扩张：
 * <ul>
 * <li>表单 schema ≤ {@value #MAX_FORM_CHARS} 字符（完整目录的承载上限，不按 50 项截断）；</li>
 * <li>普通回灌字段（{@code defCodes} 等，不含快照）按移除快照后的完整 JSON 对象 ≤ {@value #MAX_RESULT_CHARS} 字符；</li>
 * <li>展示快照独立校验：行数 ≤ {@value #MAX_SNAPSHOT_ROWS}、序列化 ≤ {@value #MAX_SNAPSHOT_CHARS}
 * 字符（1000 行 × 最大字段宽度仍在该字符预算内），逐字段沿用配置定义列宽；</li>
 * <li>标题/标签/选项文本 ≤ {@value #MAX_TITLE_CHARS} 字符。</li>
 * </ul>
 */
public final class GenerativeFormRules {

    /**
     * 工具名（唯一注册定义在 {@link AiToolNames#GENERATIVE_FORM}）。
     */
    public static final String TOOL_NAME = AiToolNames.GENERATIVE_FORM;

    /**
     * schema 级拒绝码（下发前端之前，工具错误结果）。
     */
    public static final String SCHEMA_REJECTED = ErrorCodes.FORM_SCHEMA_REJECTED;

    /**
     * 回灌结果级拒绝码（HTTP 400，挂起不被消费）。
     */
    public static final String RESULT_REJECTED = ErrorCodes.FORM_RESULT_REJECTED;

    public static final String PURPOSE_SELECT_DEFINITIONS = FormPurposes.SELECT_DEFINITIONS;

    /**
     * 宿主复核人单选用途（仅宿主可构造）。
     */
    public static final String PURPOSE_ASSIGN_REVIEWER = FormPurposes.ASSIGN_REVIEWER;

    /**
     * 宿主复核人单选唯一字段键。
     */
    public static final String REVIEWER_ID_KEY = "reviewerId";

    /**
     * 宿主复核人单选字段类型。
     */
    public static final String SINGLE_SELECT = "single_select";

    /**
     * 选择字段键（唯一合法字段）。
     */
    public static final String DEF_CODES_KEY = "defCodes";

    /**
     * 选择提交的展示快照键（不是表单字段，不参与业务校验）。
     */
    public static final String DISPLAY_SNAPSHOT_KEY = "definitionDisplaySnapshot";

    public static final Set<String> FORM_ATTRIBUTES = Set.of("purpose", "title", "fields");

    public static final Set<String> FIELD_ATTRIBUTES = Set.of("key", "label", "type", "required",
            "defaultValue", "options");

    public static final Set<String> ASSIGN_REVIEWER_FIELD_ATTRIBUTES = Set.of("key", "label", "type", "required",
            "options");

    public static final Set<String> OPTION_ATTRIBUTES = Set.of("value", "label");

    public static final int MAX_TITLE_CHARS = 100;

    public static final int MAX_LABEL_CHARS = 100;

    public static final int MAX_OPTION_TEXT_CHARS = 100;

    public static final int MAX_FORM_CHARS = 1_048_576;

    public static final int MAX_RESULT_CHARS = 8000;

    public static final int MAX_SNAPSHOT_ROWS = 1000;

    public static final int MAX_SNAPSHOT_CHARS = 1_048_576;

    public static final int SNAPSHOT_CODE_MAX_CHARS = 64;

    public static final int SNAPSHOT_NAME_MAX_CHARS = 128;

    public static final int SNAPSHOT_LEVEL_MAX_CHARS = 16;

    public static final int SNAPSHOT_DESCRIPTION_MAX_CHARS = 512;

    private GenerativeFormRules() {
    }

    // ── 两道校验的入口 ────────────────────────────────────────────────────────

    /**
     * 工具入参（{@code {"form":{…}}}）的白名单校验：返回被拒原因清单，空列表 = 通过。
     */
    public static List<String> argumentReasons(JsonNode arguments) {
        return messages(argumentIssues(arguments));
    }

    /**
     * 工具入参的结构化校验（{@link FormIssue}：机器码 + 归属字段 + 人读说明）。
     */
    public static List<FormIssue> argumentIssues(JsonNode arguments) {
        return argumentIssues(arguments, false);
    }

    /**
     * 带宿主来源标记的工具入参白名单校验。
     */
    public static List<FormIssue> argumentIssues(JsonNode arguments, boolean hostIssued) {
        List<FormIssue> issues = new ArrayList<>();
        if (arguments == null || !arguments.isObject()) {
            issues.add(FormIssue.form(FormIssueCodes.ARG_NOT_OBJECT,
                    "工具参数必须是 JSON 对象（形如 {\"form\":{…}}）"));
            return issues;
        }
        for (String name : names(arguments)) {
            if (!"form".equals(name)) {
                issues.add(FormIssue.form(FormIssueCodes.ARG_EXTRA_KEY,
                        "工具参数只接受 form 一个键，出现了多余的键：" + name));
            }
        }
        if (!arguments.has("form")) {
            issues.add(FormIssue.form(FormIssueCodes.ARG_MISSING_FORM,
                    "缺少 form 参数（表单 schema 的载体）"));
            return issues;
        }
        issues.addAll(schemaIssues(arguments.get("form"), hostIssued));
        return issues;
    }

    /**
     * 表单 schema 本身的白名单校验（人读原因）。
     */
    public static List<String> schemaReasons(JsonNode form) {
        return messages(schemaIssues(form, false));
    }

    /**
     * 表单 schema 本身的结构化校验（模型来源，宿主复核用途不可通过）。
     */
    public static List<FormIssue> schemaIssues(JsonNode form) {
        return schemaIssues(form, false);
    }

    /**
     * 表单 schema 本身的结构化校验（带宿主来源标记）。
     */
    public static List<FormIssue> schemaIssues(JsonNode form, boolean hostIssued) {
        List<FormIssue> issues = new ArrayList<>();
        if (form == null || !form.isObject()) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_NOT_OBJECT,
                    "form 必须是 JSON 对象（{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[…]})"));
            return issues;
        }
        for (String name : names(form)) {
            if (!FORM_ATTRIBUTES.contains(name)) {
                issues.add(FormIssue.form(FormIssueCodes.FORM_EXTRA_ATTRIBUTE,
                        "form 不允许的属性：" + name + "（表单属性白名单：" + StringUtils.join(sorted(FORM_ATTRIBUTES), "/")
                                + "）"));
            }
        }
        int size = form.toString().length();
        if (size > MAX_FORM_CHARS) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_TOO_LARGE,
                    "表单 schema 过大：" + size + " 字符（上限 " + MAX_FORM_CHARS + "）"));
        }
        String purpose = purposeOf(form);
        boolean reviewAssignment = PURPOSE_ASSIGN_REVIEWER.equals(purpose);
        if (reviewAssignment) {
            if (!hostIssued) {
                issues.add(FormIssue.form(FormIssueCodes.FORM_PURPOSE_INVALID,
                        "purpose 不能为 " + PURPOSE_ASSIGN_REVIEWER + "：该用途仅宿主复核表单单选可用，模型只能使用 "
                                + PURPOSE_SELECT_DEFINITIONS));
            } else {
                issues.addAll(reviewAssignmentFieldIssues(form.get("fields")));
            }
        } else {
            issues.addAll(purposeIssues(form));
            issues.addAll(selectionFieldIssues(form.get("fields")));
        }
        JsonNode title = form.get("title");
        if (title != null) {
            if (!title.isTextual()) {
                issues.add(FormIssue.form(FormIssueCodes.FORM_TITLE_INVALID, "title 必须是文本"));
            } else if (title.asText().length() > MAX_TITLE_CHARS) {
                issues.add(FormIssue.form(FormIssueCodes.FORM_TITLE_TOO_LONG,
                        "title 过长：" + title.asText().length() + " 字符（上限 " + MAX_TITLE_CHARS + "）"));
            }
        }
        return dedupe(issues);
    }

    private static List<FormIssue> reviewAssignmentFieldIssues(JsonNode fields) {
        List<FormIssue> issues = new ArrayList<>();
        if (fields == null) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_FIELDS_MISSING, "fields 必填（恰好 1 个字段）"));
            return issues;
        }
        if (!fields.isArray()) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_FIELDS_NOT_ARRAY, "fields 必须是数组"));
            return issues;
        }
        if (fields.size() != 1) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_FIELDS_TOO_MANY,
                    "fields 必须恰好 1 个字段（实际 " + fields.size() + " 个）"));
        }
        for (int index = 0; index < fields.size(); index++) {
            issues.addAll(singleReviewAssignmentFieldIssues(fields.get(index)));
        }
        return issues;
    }

    private static List<FormIssue> singleReviewAssignmentFieldIssues(JsonNode field) {
        if (field == null || !field.isObject()) {
            return List.of(FormIssue.form(FormIssueCodes.FIELD_NOT_OBJECT, "字段必须是 JSON 对象"));
        }
        List<FormIssue> issues = new ArrayList<>();
        for (String name : names(field)) {
            if (!ASSIGN_REVIEWER_FIELD_ATTRIBUTES.contains(name)) {
                issues.add(FormIssue.form(FormIssueCodes.FIELD_EXTRA_ATTRIBUTE,
                        "字段不允许的属性：" + name + "（复核字段属性白名单：key/label/type/required/options）"));
            }
        }
        JsonNode key = field.get("key");
        if (key == null || !key.isTextual()) {
            issues.add(FormIssue.form(FormIssueCodes.FIELD_KEY_MISSING, "字段缺少 key"));
        } else if (!REVIEWER_ID_KEY.equals(key.asText())) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.FIELD_KEY_INVALID,
                    "字段 key 必须是 " + REVIEWER_ID_KEY + "（实际：" + key.asText() + "）"));
        }
        JsonNode label = field.get("label");
        if (label == null || !label.isTextual() || StringUtils.isBlank(label.asText())) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.FIELD_LABEL_MISSING, "字段 label 必填且不得为空"));
        } else if (label.asText().length() > MAX_LABEL_CHARS) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.FIELD_LABEL_TOO_LONG,
                    "字段 label 过长：" + label.asText().length() + " 字符（上限 " + MAX_LABEL_CHARS + "）"));
        }
        JsonNode type = field.get("type");
        if (type == null || !type.isTextual()) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.FIELD_TYPE_MISSING, "字段缺少 type"));
        } else if (!SINGLE_SELECT.equals(type.asText())) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.FIELD_TYPE_UNSUPPORTED,
                    "字段 type 必须是 single_select（实际：" + type.asText() + "）"));
        }
        JsonNode required = field.get("required");
        if (required == null || !required.isBoolean() || !required.booleanValue()) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.FIELD_REQUIRED_INVALID,
                    "字段 required 必须为 true"));
        }
        reviewAssignmentOptionIssues(field.get("options"), issues);
        return issues;
    }

    private static void reviewAssignmentOptionIssues(JsonNode options, List<FormIssue> issues) {
        if (options == null) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTIONS_MISSING, "options 必填（可为空数组）"));
            return;
        }
        if (!options.isArray()) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTIONS_NOT_ARRAY, "options 必须是数组"));
            return;
        }
        Set<String> values = new LinkedHashSet<>();
        for (int index = 0; index < options.size(); index++) {
            reviewAssignmentOptionItemIssues(index, options.get(index), values, issues);
        }
    }

    private static void reviewAssignmentOptionItemIssues(int index, JsonNode option, Set<String> values,
                                                        List<FormIssue> issues) {
        String where = "options[" + index + "]";
        if (option == null || !option.isObject()) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTION_NOT_OBJECT, where + " 必须是对象"));
            return;
        }
        for (String name : names(option)) {
            if (!OPTION_ATTRIBUTES.contains(name)) {
                issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTION_EXTRA_ATTRIBUTE,
                        where + " 不允许的属性：" + name + "（选项属性白名单：value/label）"));
            }
        }
        JsonNode value = option.get("value");
        if (value == null || !value.isTextual() || StringUtils.isBlank(value.asText())) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTION_VALUE_MISSING,
                    where + ".value 必填且不得为空"));
            return;
        }
        reviewAssignmentOptionValueIssues(value.asText(), where, values, issues);
        reviewAssignmentOptionLabelIssues(option.get("label"), where, issues);
    }

    private static void reviewAssignmentOptionValueIssues(String value, String where, Set<String> values,
                                                         List<FormIssue> issues) {
        if (value.length() > MAX_OPTION_TEXT_CHARS) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTION_VALUE_TOO_LONG,
                    where + ".value 过长（上限 " + MAX_OPTION_TEXT_CHARS + "）"));
        }
        if (!values.add(value)) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTION_VALUE_DUPLICATE,
                    where + ".value 重复：" + value));
        }
    }

    private static void reviewAssignmentOptionLabelIssues(JsonNode optionLabel, String where,
                                                         List<FormIssue> issues) {
        if (optionLabel != null && (!optionLabel.isTextual()
                || optionLabel.asText().length() > MAX_OPTION_TEXT_CHARS)) {
            issues.add(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.OPTION_LABEL_TOO_LONG,
                    where + ".label 必须是不超过 " + MAX_OPTION_TEXT_CHARS + " 字符的文本"));
        }
    }

    private static List<FormIssue> purposeIssues(JsonNode form) {
        List<FormIssue> issues = new ArrayList<>();
        JsonNode purpose = form.get("purpose");
        if (purpose == null || !purpose.isTextual() || !PURPOSE_SELECT_DEFINITIONS.equals(purpose.asText())) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_PURPOSE_INVALID,
                    "purpose 必须是 " + PURPOSE_SELECT_DEFINITIONS + "（实际："
                            + (purpose == null ? "缺失" : purpose.asText()) + "）"));
        }
        return issues;
    }

    private static List<FormIssue> selectionFieldIssues(JsonNode fields) {
        List<FormIssue> issues = new ArrayList<>();
        if (fields == null) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_FIELDS_MISSING, "fields 必填（恰好 1 个字段）"));
            return issues;
        }
        if (!fields.isArray()) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_FIELDS_NOT_ARRAY, "fields 必须是数组"));
            return issues;
        }
        if (fields.size() != 1) {
            issues.add(FormIssue.form(FormIssueCodes.FORM_FIELDS_TOO_MANY,
                    "fields 必须恰好 1 个字段（实际 " + fields.size() + " 个）"));
        }
        for (int index = 0; index < fields.size(); index++) {
            issues.addAll(singleSelectionFieldIssues(fields.get(index)));
        }
        return issues;
    }

    private static List<FormIssue> singleSelectionFieldIssues(JsonNode field) {
        if (field == null || !field.isObject()) {
            return List.of(FormIssue.form(FormIssueCodes.FIELD_NOT_OBJECT, "字段必须是 JSON 对象"));
        }
        List<FormIssue> issues = new ArrayList<>();
        for (String name : names(field)) {
            if (!FIELD_ATTRIBUTES.contains(name)) {
                issues.add(FormIssue.form(FormIssueCodes.FIELD_EXTRA_ATTRIBUTE,
                        "字段不允许的属性：" + name + "（字段属性白名单：" + StringUtils.join(sorted(FIELD_ATTRIBUTES), "/")
                                + "）"));
            }
        }
        JsonNode key = field.get("key");
        if (key == null || !key.isTextual()) {
            issues.add(FormIssue.form(FormIssueCodes.FIELD_KEY_MISSING, "字段缺少 key"));
        } else if (!DEF_CODES_KEY.equals(key.asText())) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.FIELD_KEY_INVALID,
                    "字段 key 必须是 " + DEF_CODES_KEY + "（实际：" + key.asText() + "）"));
        }
        JsonNode label = field.get("label");
        if (label == null || !label.isTextual() || StringUtils.isBlank(label.asText())) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.FIELD_LABEL_MISSING, "字段 label 必填且不得为空"));
        } else if (label.asText().length() > MAX_LABEL_CHARS) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.FIELD_LABEL_TOO_LONG,
                    "字段 label 过长：" + label.asText().length() + " 字符（上限 " + MAX_LABEL_CHARS + "）"));
        }
        JsonNode type = field.get("type");
        if (type == null || !type.isTextual()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.FIELD_TYPE_MISSING, "字段缺少 type"));
        } else if (!"multi_select".equals(type.asText())) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.FIELD_TYPE_UNSUPPORTED,
                    "字段 type 必须是 multi_select（实际：" + type.asText() + "）"));
        }
        JsonNode required = field.get("required");
        if (required == null || !required.isBoolean() || !required.booleanValue()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.FIELD_REQUIRED_INVALID,
                    "字段 required 必须为 true"));
        }
        Set<String> optionValues = optionIssues(field.get("options"), issues);
        JsonNode defaultValue = field.get("defaultValue");
        if (defaultValue != null) {
            issues.addAll(defaultValueIssues(defaultValue, optionValues));
        }
        return issues;
    }

    private static Set<String> optionIssues(JsonNode options, List<FormIssue> issues) {
        Set<String> values = new LinkedHashSet<>();
        if (options == null) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTIONS_MISSING, "options 必填（完整配置目录）"));
            return values;
        }
        if (!options.isArray()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTIONS_NOT_ARRAY, "options 必须是数组"));
            return values;
        }
        if (options.isEmpty()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTIONS_EMPTY, "options 至少 1 个选项"));
            return values;
        }
        for (int index = 0; index < options.size(); index++) {
            optionItemIssues(index, options.get(index), values, issues);
        }
        return values;
    }

    private static void optionItemIssues(int index, JsonNode option, Set<String> values, List<FormIssue> issues) {
        String where = "options[" + index + "]";
        if (option == null || !option.isObject()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTION_NOT_OBJECT, where + " 必须是对象"));
            return;
        }
        for (String name : names(option)) {
            if (!OPTION_ATTRIBUTES.contains(name)) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTION_EXTRA_ATTRIBUTE,
                        where + " 不允许的属性：" + name + "（选项属性白名单：value/label）"));
            }
        }
        JsonNode value = option.get("value");
        if (value == null || !value.isTextual() || StringUtils.isBlank(value.asText())) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTION_VALUE_MISSING,
                    where + ".value 必填且不得为空"));
            return;
        }
        if (value.asText().length() > MAX_OPTION_TEXT_CHARS) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTION_VALUE_TOO_LONG,
                    where + ".value 过长（上限 " + MAX_OPTION_TEXT_CHARS + "）"));
        }
        if (!values.add(value.asText())) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTION_VALUE_DUPLICATE,
                    where + ".value 重复：" + value.asText()));
        }
        JsonNode label = option.get("label");
        if (label != null && (!label.isTextual() || label.asText().length() > MAX_OPTION_TEXT_CHARS)) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.OPTION_LABEL_TOO_LONG,
                    where + ".label 必须是不超过 " + MAX_OPTION_TEXT_CHARS + " 字符的文本"));
        }
    }

    private static List<FormIssue> defaultValueIssues(JsonNode value, Set<String> optionValues) {
        List<FormIssue> issues = new ArrayList<>();
        if (!value.isArray()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.DEFAULT_TYPE_MISMATCH,
                    "defaultValue 必须是数组（multi_select）"));
            return issues;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : value) {
            if (item == null || !item.isTextual() || StringUtils.isBlank(item.asText())) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.DEFAULT_TYPE_MISMATCH,
                        "defaultValue 的每一项都必须是非空文本"));
                continue;
            }
            String code = item.asText();
            if (!seen.add(code)) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.DEFAULT_DUPLICATE,
                        "defaultValue 不得重复：" + code));
            }
            if (!optionValues.contains(code)) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.DEFAULT_OUT_OF_OPTIONS,
                        "defaultValue 含不在选项内的值：" + code));
            }
        }
        return issues;
    }

    private static List<FormIssue> reviewAssignmentResultIssues(JsonNode form, JsonNode values) {
        List<FormIssue> issues = new ArrayList<>();
        if (values == null || !values.isObject()) {
            issues.add(FormIssue.form(FormIssueCodes.RESULT_NOT_OBJECT,
                    "回灌结果必须是 JSON 对象（{\"reviewerId\":\"…\"}）"));
            return issues;
        }
        Set<String> optionValues = formOptionValues(form);
        if (optionValues.isEmpty()) {
            issues.add(FormIssue.form(FormIssueCodes.RESULT_SCHEMA_UNAVAILABLE,
                    "表单 schema 不可用（没有可选的复核人），无法复核回灌结果"));
            return issues;
        }
        for (String name : names(values)) {
            if (!REVIEWER_ID_KEY.equals(name)) {
                issues.add(FormIssue.form(FormIssueCodes.RESULT_UNKNOWN_FIELD,
                        "未知字段：" + name + "（只接受 " + REVIEWER_ID_KEY + "）"));
            }
        }
        issues.addAll(reviewerIdIssues(values.get(REVIEWER_ID_KEY), optionValues));
        int size = values.toString().length();
        if (size > MAX_RESULT_CHARS) {
            issues.add(FormIssue.form(FormIssueCodes.RESULT_TOO_LARGE,
                    "回灌结果过大：" + size + " 字符（上限 " + MAX_RESULT_CHARS + "）"));
        }
        return issues;
    }

    private static List<FormIssue> reviewerIdIssues(JsonNode reviewerId, Set<String> optionValues) {
        if (reviewerId == null || reviewerId.isNull()) {
            return List.of(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.VALUE_REQUIRED_MISSING,
                    "缺少必填字段：reviewerId（必须是非空文本）"));
        }
        if (!reviewerId.isTextual() || StringUtils.isBlank(reviewerId.asText())) {
            return List.of(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.VALUE_TYPE_MISMATCH,
                    "reviewerId 必须是非空文本"));
        }
        if (!optionValues.contains(reviewerId.asText())) {
            return List.of(FormIssue.field(REVIEWER_ID_KEY, FormIssueCodes.VALUE_OUT_OF_OPTIONS,
                    "reviewerId 含不在选项内的值：" + reviewerId.asText()));
        }
        return List.of();
    }

    // ── 回灌结果 ────────────────────────────────────────────────────────────

    /**
     * 回灌结果的复核：返回被拒原因清单，空列表 = 通过。
     */
    public static List<String> resultReasons(JsonNode form, JsonNode values) {
        return messages(resultIssues(form, values));
    }

    /**
     * 回灌结果的结构化复核（{@code key} 即字段键）。
     */
    public static List<FormIssue> resultIssues(JsonNode form, JsonNode values) {
        if (form != null && form.isObject() && PURPOSE_ASSIGN_REVIEWER.equals(purposeOf(form))) {
            return reviewAssignmentResultIssues(form, values);
        }
        List<FormIssue> issues = new ArrayList<>();
        if (values == null || !values.isObject()) {
            issues.add(FormIssue.form(FormIssueCodes.RESULT_NOT_OBJECT,
                    "回灌结果必须是 JSON 对象（{\"defCodes\":[…]}）"));
            return issues;
        }
        Set<String> optionValues = formOptionValues(form);
        if (optionValues.isEmpty()) {
            issues.add(FormIssue.form(FormIssueCodes.RESULT_SCHEMA_UNAVAILABLE,
                    "表单 schema 不可用（缺少 defCodes 选项），无法复核回灌结果"));
            return issues;
        }
        for (String name : names(values)) {
            if (!DEF_CODES_KEY.equals(name) && !DISPLAY_SNAPSHOT_KEY.equals(name)) {
                issues.add(FormIssue.form(FormIssueCodes.RESULT_UNKNOWN_FIELD,
                        "未知字段：" + name + "（只接受 " + DEF_CODES_KEY + " 与 " + DISPLAY_SNAPSHOT_KEY + "）"));
            }
        }
        issues.addAll(defCodesIssues(values.get(DEF_CODES_KEY), optionValues));
        issues.addAll(ordinarySizeIssues(values));
        JsonNode snapshot = values.get(DISPLAY_SNAPSHOT_KEY);
        if (snapshot == null || snapshot.isNull()) {
            issues.add(FormIssue.form(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID,
                    DISPLAY_SNAPSHOT_KEY + " 必填（全量定义展示行）"));
        } else {
            issues.addAll(displaySnapshotIssues(snapshot, values.get(DEF_CODES_KEY), optionValues));
        }
        return issues;
    }

    private static Set<String> formOptionValues(JsonNode form) {
        if (form == null || !form.isObject() || !form.path("fields").isArray() || form.path("fields").size() != 1) {
            return Set.of();
        }
        JsonNode options = form.path("fields").get(0).path("options");
        if (!options.isArray()) {
            return Set.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode option : options) {
            if (option != null && option.isObject() && option.path("value").isTextual()
                    && StringUtils.isNotBlank(option.path("value").asText())) {
                values.add(option.path("value").asText());
            }
        }
        return values;
    }

    private static List<FormIssue> defCodesIssues(JsonNode defCodes, Set<String> optionValues) {
        List<FormIssue> issues = new ArrayList<>();
        if (defCodes == null || !defCodes.isArray()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.VALUE_REQUIRED_MISSING,
                    "缺少必填字段：defCodes（必须是非空数组）"));
            return issues;
        }
        if (defCodes.isEmpty()) {
            issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.VALUE_TOO_FEW_ITEMS, "defCodes 至少选择 1 项"));
            return issues;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : defCodes) {
            if (item == null || !item.isTextual() || StringUtils.isBlank(item.asText())) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.VALUE_TYPE_MISMATCH,
                        "defCodes 的每一项都必须是非空文本"));
                continue;
            }
            String code = item.asText();
            if (!seen.add(code)) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.VALUE_DUPLICATE,
                        "defCodes 不得重复：" + code));
            }
            if (!optionValues.contains(code)) {
                issues.add(FormIssue.field(DEF_CODES_KEY, FormIssueCodes.VALUE_OUT_OF_OPTIONS,
                        "defCodes 含不在选项内的值：" + code));
            }
        }
        return issues;
    }

    /**
     * 普通字段（不含展示快照）按<b>移除快照后的完整普通 JSON 对象</b>序列化长度校验：
     * 快照有独立预算，不能被它挤占，也不能借扩展后的 HTTP 预算绕过普通 8KB。
     */
    private static List<FormIssue> ordinarySizeIssues(JsonNode values) {
        ObjectNode ordinary = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
        for (String name : names(values)) {
            if (!DISPLAY_SNAPSHOT_KEY.equals(name)) {
                ordinary.set(name, values.get(name));
            }
        }
        int size = ordinary.toString().length();
        if (size <= MAX_RESULT_CHARS) {
            return List.of();
        }
        return List.of(FormIssue.form(FormIssueCodes.RESULT_TOO_LARGE,
                "回灌结果（不含展示快照）过大：" + size + " 字符（上限 " + MAX_RESULT_CHARS + "）"));
    }

    private static List<FormIssue> displaySnapshotIssues(JsonNode snapshot, JsonNode defCodes, Set<String> optionValues) {
        List<FormIssue> issues = new ArrayList<>();
        if (!snapshot.isArray()) {
            issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 必须是数组"));
            return issues;
        }
        addSnapshotLimitIssues(snapshot, issues);
        Set<String> seenCodes = new LinkedHashSet<>();
        Set<String> selectedCodes = new LinkedHashSet<>();
        for (int index = 0; index < snapshot.size(); index++) {
            JsonNode item = snapshot.get(index);
            if (item == null || !item.isObject()) {
                issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 第 " + (index + 1) + " 条必须是对象"));
                continue;
            }
            String code = snapshotItemIssues(item, index, issues, selectedCodes);
            if (code == null) {
                continue;
            }
            if (!seenCodes.add(code)) {
                issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 第 " + (index + 1) + " 条.code 重复：" + code));
            }
            if (!optionValues.contains(code)) {
                issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 第 " + (index + 1) + " 条.code 不在选项内：" + code));
            }
        }
        Set<String> expectedCodes = expectedSnapshotCodes(defCodes);
        if (ObjectUtils.notEqual(seenCodes, optionValues)) {
            Set<String> missing = new LinkedHashSet<>(optionValues);
            missing.removeAll(seenCodes);
            issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 必须覆盖当次 options 的全量行（缺少："
                    + StringUtils.join(missing, ", ") + "）"));
        }
        if (ObjectUtils.notEqual(selectedCodes, expectedCodes)) {
            issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 的 selected=true 项必须与 defCodes 精确一致"));
        }
        return issues;
    }

    private static Set<String> expectedSnapshotCodes(JsonNode defCodes) {
        Set<String> expectedCodes = new LinkedHashSet<>();
        if (defCodes != null && defCodes.isArray()) {
            for (JsonNode code : defCodes) {
                if (code != null && code.isTextual() && StringUtils.isNotBlank(code.asText())) {
                    expectedCodes.add(code.asText());
                }
            }
        }
        return expectedCodes;
    }

    private static void addSnapshotLimitIssues(JsonNode snapshot, List<FormIssue> issues) {
        if (snapshot.size() > MAX_SNAPSHOT_ROWS) {
            issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 行数过多：" + snapshot.size()
                    + " 行（上限 " + MAX_SNAPSHOT_ROWS + "）"));
        }
        int chars = snapshot.toString().length();
        if (chars > MAX_SNAPSHOT_CHARS) {
            issues.add(snapshotInvalid(DISPLAY_SNAPSHOT_KEY + " 过大：" + chars
                    + " 字符（上限 " + MAX_SNAPSHOT_CHARS + "）"));
        }
    }

    private static String snapshotItemIssues(JsonNode item, int index, List<FormIssue> issues,
                                             Set<String> selectedCodes) {
        String where = DISPLAY_SNAPSHOT_KEY + " 第 " + (index + 1) + " 条";
        if (item.size() != 5 || !item.has("code") || !item.has("name") || !item.has("level")
                || !item.has("description") || !item.has("selected") || !item.get("selected").isBoolean()) {
            issues.add(snapshotInvalid(where + "必须只含 code/name/level/description/selected 五个字段，且 selected 为布尔"));
            return null;
        }
        String code = snapshotText(item.get("code"), SNAPSHOT_CODE_MAX_CHARS, where + ".code", issues);
        snapshotText(item.get("name"), SNAPSHOT_NAME_MAX_CHARS, where + ".name", issues);
        String level = snapshotText(item.get("level"), SNAPSHOT_LEVEL_MAX_CHARS, where + ".level", issues);
        snapshotText(item.get("description"), SNAPSHOT_DESCRIPTION_MAX_CHARS, where + ".description", issues);
        if (code != null && StringUtils.isBlank(code)) {
            issues.add(snapshotInvalid(where + ".code 不得为空"));
        }
        if (level != null && StringUtils.isBlank(level)) {
            issues.add(snapshotInvalid(where + ".level 不得为空"));
        }
        if (item.get("selected").asBoolean() && code != null && StringUtils.isNotBlank(code)) {
            selectedCodes.add(code);
        }
        return code;
    }

    private static String snapshotText(JsonNode node, int maxChars, String where, List<FormIssue> issues) {
        if (node == null || !node.isTextual()) {
            issues.add(snapshotInvalid(where + " 必须是文本"));
            return null;
        }
        String text = node.asText();
        if (text.length() > maxChars) {
            issues.add(snapshotInvalid(where + " 过长：" + text.length() + " 字符（上限 " + maxChars + "）"));
        }
        return text;
    }

    private static FormIssue snapshotInvalid(String message) {
        return FormIssue.form(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID, message);
    }

    /**
     * 解析后的原始 {@code purpose} 文本：表单不是对象、或 purpose 缺失/非文本时返回 {@code null}；
     * 任意其它文本原样返回（是否受支持由白名单校验判定）。
     */
    public static String purposeOf(JsonNode form) {
        if (form == null || !form.isObject()) {
            return null;
        }
        JsonNode purpose = form.get("purpose");
        return purpose != null && purpose.isTextual() ? purpose.asText() : null;
    }

    // ── 工具函数 ─────────────────────────────────────────────────────────────

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> sorted(Set<String> values) {
        List<String> list = new ArrayList<>(values);
        list.sort(String::compareTo);
        return list;
    }

    private static List<String> messages(List<FormIssue> issues) {
        return issues.stream().map(FormIssue::message).toList();
    }

    private static List<FormIssue> dedupe(List<FormIssue> issues) {
        List<FormIssue> unique = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (FormIssue issue : issues) {
            String key = issue.key() + "\u0000" + issue.code() + "\u0000" + issue.message();
            if (seen.add(key)) {
                unique.add(issue);
            }
        }
        return unique;
    }
}
