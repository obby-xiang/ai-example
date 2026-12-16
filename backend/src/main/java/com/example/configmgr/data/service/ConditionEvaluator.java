package com.example.configmgr.data.service;

import com.example.configmgr.common.BlankText;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 查询条件求值器：对动态 JSON 行应用范围过滤与字段级过滤。
 * 导出作业与带条件的列表查询共用，保证两处口径一致。
 *
 * <p><b>未知操作符 = 异常，不静默放行</b>：
 * 若对未登记的操作符走 {@code default → true}（等于忽略该条件），后果是<b>导出范围比用户预期更宽</b>
 * （数据面风险：用户以为筛掉了，实际全量导出/发布）。这里改为抛 {@link IllegalArgumentException}：
 * <ul>
 * <li>列表端点：{@link ConfigDataService#parseCondition} 先用 {@link #validate} 早失败 → 400；</li>
 * <li>导出作业：{@link com.example.configmgr.job.service.ExportJobRunner} 逐配置项捕获 → 该配置项与作业
 *     {@code FAILED}（不产出"更宽"的文件）。</li>
 * </ul>
 */
public final class ConditionEvaluator {

    /**
     * 已登记的操作符（唯一注册定义在 {@link ConditionOperators}；{@link #validate} 与 {@link #isOperatorMatch} 同源）。
     */
    private static final Set<String> OPERATORS = Set.copyOf(ConditionOperators.NAMES);

    /**
     * 需要做类型收敛的操作符：只有这些对 NUMBER 走 BigDecimal、对 DATE 走 LocalDate。
     */
    private static final Set<String> TYPED_VALUE_OPERATORS = Set.of(
            "EQ", "NE", "IN", "GT", "GTE", "LT", "LTE");

    /**
     * 类型收敛只接受业务数据中的两种日期文本与十进制数文本；正则先校验，解析不依赖异常控制流。
     * ISO 与 Excel 斜杠日期均严格校验：非法日期（如 {@code 2026-02-30}、{@code 2026/2/30}）返回 null。
     * 十进制文本使用 BMP 范围内的 Unicode Nd 数字类（等价 {@link Character#digit(char, int)} 的十进制接受面），
     * 指数先去除符号与前导零后按数值判界；补充平面 Nd 与 HEAD 的 {@code BigDecimal} char 解析一致，不接受。
     */
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    private static final Pattern EXCEL_DATE_PATTERN = Pattern.compile("(\\d{4})/(\\d{1,2})/(\\d{1,2})");
    private static final Pattern DOUBLE_LITERAL = Pattern.compile(
            "[+-]?(?:NaN|Infinity|"
                    + "(?:(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?[fFdD]?)"
                    + "|(?:0[xX](?:[0-9a-fA-F]+(?:\\.[0-9a-fA-F]*)?|\\.[0-9a-fA-F]+)[pP][+-]?\\d+[fFdD]?)"
                    + ")");
    private static final Pattern DECIMAL_PATTERN = Pattern.compile(
            "[+-]?(?:[\\p{Nd}&&[\\x00-\\x{FFFF}]]+(?:\\.[\\p{Nd}&&[\\x00-\\x{FFFF}]]*)?"
                    + "|\\.[\\p{Nd}&&[\\x00-\\x{FFFF}]]+)"
                    + "(?:[eE][+-]?[\\p{Nd}&&[\\x00-\\x{FFFF}]]+)?");

    private ConditionEvaluator() {
    }

    /**
     * 在原始 JSON 上拒绝会被反序列化 coercion 或 trim 掩盖的非法形状。
     */
    public static void validateShape(JsonNode cond) {
        if (cond == null || cond.isNull() || !cond.isObject()) {
            throw invalidCondition();
        }
        var names = cond.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (ObjectUtils.notEqual("fields", name) && ObjectUtils.notEqual("scopeKeys", name)) {
                throw invalidCondition();
            }
        }
        validateFieldNodes(cond.get("fields"));
        validateScopeKeyNodes(cond.get("scopeKeys"));
    }

    private static void validateFieldNodes(JsonNode fields) {
        if (fields == null) {
            return;
        }
        if (!fields.isArray() || fields.isEmpty()) {
            throw invalidCondition();
        }
        for (JsonNode field : fields) {
            if (field == null || !field.isObject() || isBlankText(field.get("fieldCode"))
                    || isBlankText(field.get("operator"))) {
                throw invalidCondition();
            }
            String fieldCode = field.get("fieldCode").asText();
            String operator = field.get("operator").asText();
            if (BlankText.hasBoundaryWhitespace(fieldCode) || BlankText.hasBoundaryWhitespace(operator)) {
                throw invalidCondition();
            }
            String op = StringUtils.upperCase(operator, Locale.ROOT);
            if (!OPERATORS.contains(op)) {
                throw unknownOperator(op, fieldCode);
            }
            validateValueNode(field.get("value"), op);
        }
    }

    private static void validateValueNode(JsonNode value, String operator) {
        if (!ConditionOperators.hasValue(operator)) {
            return;
        }
        if (value == null || value.isNull()) {
            throw invalidCondition();
        }
        if (Strings.CS.equals("IN", operator)) {
            validateInValueNode(value);
            return;
        }
        if (value.isTextual() && BlankText.isBlank(value.asText())) {
            throw invalidCondition();
        }
    }

    private static void validateInValueNode(JsonNode value) {
        if (!value.isArray() || value.isEmpty()) {
            throw invalidCondition();
        }
        for (JsonNode item : value) {
            if (item == null || item.isNull() || item.isTextual() && BlankText.isBlank(item.asText())) {
                throw invalidCondition();
            }
        }
    }

    private static void validateScopeKeyNodes(JsonNode scopeKeys) {
        if (scopeKeys == null) {
            return;
        }
        if (!scopeKeys.isArray() || scopeKeys.isEmpty()) {
            throw invalidCondition();
        }
        for (JsonNode key : scopeKeys) {
            if (isBlankText(key) || BlankText.hasBoundaryWhitespace(key.asText())) {
                throw invalidCondition();
            }
        }
    }

    private static boolean isBlankText(JsonNode value) {
        return value == null || !value.isTextual() || BlankText.isBlank(value.asText());
    }

    /**
     * 操作符白名单校验（与行数据无关，故行数为 0 时同样能失败 —— 列表端点对空结果集也必须给 400，
     * 而不是"恰好没行所以没报错"）。
     *
     * @throws IllegalArgumentException 出现未登记的操作符或非法条件结构
     */
    public static void validate(QueryCondition cond) {
        if (cond == null) {
            throw invalidCondition();
        }
        validateFieldConditions(cond.getFields());
        validateScopeKeys(cond.getScopeKeys());
    }

    /**
     * 带字段类型的校验：在通用校验之上，对 NUMBER / DATE 的条件值做类型收敛（非法值 → 400）。
     */
    public static void validate(QueryCondition cond, Map<String, ConfigField.FieldType> fieldTypes) {
        validate(cond);
        if (MapUtils.isEmpty(fieldTypes) || cond.getFields() == null) {
            return;
        }
        for (QueryCondition.FieldCondition fc : cond.getFields()) {
            if (fc == null || StringUtils.isBlank(fc.getOperator())) {
                continue;
            }
            ConfigField.FieldType type = fieldTypes.get(fc.getFieldCode());
            String op = StringUtils.upperCase(fc.getOperator(), Locale.ROOT);
            if (type == null || !TYPED_VALUE_OPERATORS.contains(op)) {
                continue;
            }
            if (type == ConfigField.FieldType.NUMBER) {
                requireDecimal(fc, op);
            } else if (type == ConfigField.FieldType.DATE) {
                requireDate(fc, op);
            }
        }
    }

    private static void requireDecimal(QueryCondition.FieldCondition fc, String op) {
        if (Strings.CS.equals("IN", op)) {
            for (Object item : inValues(fc.getValue())) {
                requireDecimalValue(fc.getFieldCode(), item);
            }
            return;
        }
        requireDecimalValue(fc.getFieldCode(), fc.getValue());
    }

    private static void requireDate(QueryCondition.FieldCondition fc, String op) {
        if (Strings.CS.equals("IN", op)) {
            for (Object item : inValues(fc.getValue())) {
                requireDateValue(fc.getFieldCode(), item);
            }
            return;
        }
        requireDateValue(fc.getFieldCode(), fc.getValue());
    }

    private static List<?> inValues(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static void requireDecimalValue(String fieldCode, Object value) {
        if (decimalOrNull(value) == null) {
            throw invalidTypedValue(fieldCode, ConfigField.FieldType.NUMBER);
        }
    }

    private static void requireDateValue(String fieldCode, Object value) {
        if (dateOrNull(value) == null) {
            throw invalidTypedValue(fieldCode, ConfigField.FieldType.DATE);
        }
    }

    private static CodedIllegalArgumentException invalidTypedValue(String fieldCode, ConfigField.FieldType type) {
        return new CodedIllegalArgumentException(ErrorCodes.CONDITION_JSON_INVALID,
                "Invalid " + type + " condition value for field " + fieldCode);
    }

    private static void validateFieldConditions(List<QueryCondition.FieldCondition> fields) {
        if (fields == null) {
            return;
        }
        if (CollectionUtils.isEmpty(fields)) {
            throw invalidCondition();
        }
        for (QueryCondition.FieldCondition fc : fields) {
            if (fc == null || BlankText.isBlank(fc.getFieldCode()) || BlankText.isBlank(fc.getOperator())
                    || BlankText.hasBoundaryWhitespace(fc.getFieldCode()) || BlankText.hasBoundaryWhitespace(fc.getOperator())) {
                throw invalidCondition();
            }
            String op = StringUtils.upperCase(fc.getOperator(), Locale.ROOT);
            if (!OPERATORS.contains(op)) {
                throw unknownOperator(op, fc.getFieldCode());
            }
            validateValue(fc.getValue(), op);
        }
    }

    private static void validateValue(Object value, String operator) {
        if (!ConditionOperators.hasValue(operator)) {
            return;
        }
        if (value == null) {
            throw invalidCondition();
        }
        if (Strings.CS.equals("IN", operator)) {
            validateInValue(value);
            return;
        }
        if (value instanceof String text && BlankText.isBlank(text)) {
            throw invalidCondition();
        }
    }

    private static void validateInValue(Object value) {
        if (!(value instanceof List<?> items) || CollectionUtils.isEmpty(items)) {
            throw invalidCondition();
        }
        for (Object item : items) {
            if (item == null || item instanceof String text && BlankText.isBlank(text)) {
                throw invalidCondition();
            }
        }
    }

    private static void validateScopeKeys(List<String> scopeKeys) {
        if (scopeKeys == null) {
            return;
        }
        if (CollectionUtils.isEmpty(scopeKeys)) {
            throw invalidCondition();
        }
        for (String key : scopeKeys) {
            if (BlankText.isBlank(key) || BlankText.hasBoundaryWhitespace(key)) {
                throw invalidCondition();
            }
        }
    }

    private static CodedIllegalArgumentException invalidCondition() {
        return new CodedIllegalArgumentException(ErrorCodes.CONDITION_JSON_INVALID,
                "Invalid query condition structure");
    }

    private static IllegalArgumentException unknownOperator(String op, String fieldCode) {
        return new CodedIllegalArgumentException(ErrorCodes.CONDITION_OPERATOR_UNKNOWN, "Unknown query condition operator: " + op
                + " (field " + fieldCode + "); registered operators: " + OPERATORS);
    }

    /**
     * 从配置定义构建字段类型表（调用方已有定义时直接使用，不额外查库）。
     */
    public static Map<String, ConfigField.FieldType> fieldTypes(ConfigDefinition definition) {
        if (definition == null) {
            return Map.of();
        }
        Map<String, ConfigField.FieldType> types = new LinkedHashMap<>();
        for (ConfigField field : CollectionUtils.emptyIfNull(definition.getFields())) {
            if (field != null && StringUtils.isNotBlank(field.getCode()) && field.getFieldType() != null) {
                types.put(field.getCode(), field.getFieldType());
            }
        }
        return Map.copyOf(types);
    }

    /**
     * 带字段类型上下文的求值：NUMBER 走 BigDecimal、DATE 走 LocalDate；其余字段类型沿用既有口径。
     */
    public static boolean isMatched(Map<String, Object> row, QueryCondition cond,
                                    Map<String, ConfigField.FieldType> fieldTypes) {
        if (cond == null) {
            return true;
        }

        // 1. 范围过滤（地区/项目）
        if (CollectionUtils.isNotEmpty(cond.getScopeKeys())) {
            Object scopeVal = ObjectUtils.getIfNull(
                    row.get("regionCode"), () -> row.get("projectCode"));
            if (scopeVal == null || !cond.getScopeKeys().contains(scopeVal.toString())) {
                return false;
            }
        }

        // 2. 字段级过滤（AND）
        if (CollectionUtils.isNotEmpty(cond.getFields())) {
            for (QueryCondition.FieldCondition fc : cond.getFields()) {
                if (fc == null) {
                    // 非法条件必须失败关闭；跳过 null 条件会把范围放宽
                    throw invalidCondition();
                }
                if (StringUtils.isBlank(fc.getOperator())) {
                    continue;
                }
                Object val = row.get(fc.getFieldCode());
                ConfigField.FieldType type = fieldTypes == null ? null : fieldTypes.get(fc.getFieldCode());
                if (!isOperatorMatch(val, fc, type)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isOperatorMatch(Object val, QueryCondition.FieldCondition fc,
                                           ConfigField.FieldType type) {
        if (type == ConfigField.FieldType.NUMBER) {
            return isNumberMatch(val, fc);
        }
        if (type == ConfigField.FieldType.DATE) {
            return isDateMatch(val, fc);
        }
        return isOperatorMatch(val, fc);
    }

    private static boolean isNumberMatch(Object val, QueryCondition.FieldCondition fc) {
        String op = StringUtils.upperCase(fc.getOperator(), Locale.ROOT);
        if (!TYPED_VALUE_OPERATORS.contains(op)) {
            return isOperatorMatch(val, fc);
        }
        if (val == null) {
            return Strings.CS.equals("NE", op);
        }
        BigDecimal actual = decimalOrNull(val);
        if (actual == null) {
            return false;
        }
        if (Strings.CS.equals("IN", op)) {
            for (Object item : inValues(fc.getValue())) {
                BigDecimal expected = decimalOrNull(item);
                if (expected != null && actual.compareTo(expected) == 0) {
                    return true;
                }
            }
            return false;
        }
        BigDecimal expected = decimalOrNull(fc.getValue());
        return expected != null && isComparisonMatch(op, actual.compareTo(expected));
    }

    private static boolean isDateMatch(Object val, QueryCondition.FieldCondition fc) {
        String op = StringUtils.upperCase(fc.getOperator(), Locale.ROOT);
        if (!TYPED_VALUE_OPERATORS.contains(op)) {
            return isOperatorMatch(val, fc);
        }
        if (val == null) {
            return Strings.CS.equals("NE", op);
        }
        LocalDate actual = dateOrNull(val);
        if (actual == null) {
            return false;
        }
        if (Strings.CS.equals("IN", op)) {
            for (Object item : inValues(fc.getValue())) {
                LocalDate expected = dateOrNull(item);
                if (expected != null && actual.isEqual(expected)) {
                    return true;
                }
            }
            return false;
        }
        LocalDate expected = dateOrNull(fc.getValue());
        return expected != null && isComparisonMatch(op, actual.compareTo(expected));
    }

    private static boolean isComparisonMatch(String op, int cmp) {
        return switch (op) {
            case "EQ" -> cmp == 0;
            case "NE" -> cmp != 0;
            case "GT" -> cmp > 0;
            case "GTE" -> cmp >= 0;
            case "LT" -> cmp < 0;
            case "LTE" -> cmp <= 0;
            default -> false;
        };
    }

    private static BigDecimal decimalOrNull(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        String text = StringUtils.trimToNull(Objects.toString(value, null));
        if (text == null || !DECIMAL_PATTERN.matcher(text).matches() || hasUnboundedExponent(text)) {
            return null;
        }
        return new BigDecimal(text);
    }

    /**
     * BigDecimal 的指数必须落在 int 标度内；先去除指数符号与前导零，再按数值判定，
     * 与 HEAD {@code BigDecimal} 对 {@code 1e000…005} 的接受面一致；真正超界仍返回 true。
     */
    private static boolean hasUnboundedExponent(String text) {
        int index = Strings.CS.indexOf(text, "e");
        if (index < 0) {
            index = Strings.CS.indexOf(text, "E");
        }
        if (index < 0) {
            return false;
        }
        int start = index + 1;
        int length = StringUtils.length(text);
        boolean negative = false;
        if (start < length) {
            char sign = text.charAt(start);
            if (sign == '+' || sign == '-') {
                negative = sign == '-';
                start++;
            }
        }
        while (start < length && Character.digit(text.charAt(start), 10) == 0) {
            start++;
        }
        int digits = length - start;
        if (digits > 18) {
            return true;
        }
        long exponent = 0L;
        for (int i = start; i < length; i++) {
            exponent = exponent * 10 + Character.digit(text.charAt(i), 10);
        }
        if (negative) {
            exponent = -exponent;
        }
        int dot = Strings.CS.indexOf(text, ".");
        int fractionDigits = dot < 0 || dot > index ? 0 : index - dot - 1;
        long scale = fractionDigits - exponent;
        return scale > Integer.MAX_VALUE || scale < Integer.MIN_VALUE;
    }

    private static LocalDate dateOrNull(Object value) {
        if (value instanceof LocalDate date) {
            return date;
        }
        String text = StringUtils.trimToNull(Objects.toString(value, null));
        if (text == null) {
            return null;
        }
        LocalDate iso = parseDateOrNull(text, ISO_DATE_PATTERN);
        return iso != null ? iso : parseExcelDateOrNull(text);
    }

    private static LocalDate parseExcelDateOrNull(String text) {
        Matcher matcher = EXCEL_DATE_PATTERN.matcher(text);
        if (!matcher.matches()) {
            return null;
        }
        int year = NumberUtils.toInt(matcher.group(1));
        int month = NumberUtils.toInt(matcher.group(2));
        int day = NumberUtils.toInt(matcher.group(3));
        if (month < 1 || month > 12 || day < 1) {
            return null;
        }
        int lastDay = YearMonth.of(year, month).lengthOfMonth();
        return day >= 1 && day <= lastDay ? LocalDate.of(year, month, day) : null;
    }

    private static LocalDate parseDateOrNull(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        if (!matcher.matches()) {
            return null;
        }
        int year = NumberUtils.toInt(matcher.group(1));
        int month = NumberUtils.toInt(matcher.group(2));
        int day = NumberUtils.toInt(matcher.group(3));
        if (month < 1 || month > 12) {
            return null;
        }
        int lastDay = YearMonth.of(year, month).lengthOfMonth();
        return day >= 1 && day <= lastDay ? LocalDate.of(year, month, day) : null;
    }

    private static boolean isOperatorMatch(Object val, QueryCondition.FieldCondition fc) {
        String op = StringUtils.upperCase(fc.getOperator(), Locale.ROOT);
        String s = Objects.toString(val, null);
        String expect = Objects.toString(fc.getValue(), null);

        return switch (op) {
            case "EMPTY" -> StringUtils.isBlank(s);
            case "NOT_EMPTY" -> StringUtils.isNotBlank(s);
            case "EQ" -> s != null && Strings.CS.equals(s, expect);
            case "NE" -> s == null || ObjectUtils.notEqual(s, expect);
            case "CONTAINS", "LIKE" -> Strings.CS.contains(s, expect);
            case "STARTS_WITH" -> Strings.CS.startsWith(s, expect);
            case "IN" -> isInMatch(s, expect, fc.getValue());
            case "GT", "GTE", "LT", "LTE" -> isComparisonMatch(s, expect, op);
            default -> throw unknownOperator(op, fc.getFieldCode());
        };
    }

    private static boolean isInMatch(String actual, String expect, Object expectedValue) {
        if (actual == null || expectedValue == null) {
            return false;
        }
        if (expectedValue instanceof List<?> list) {
            return list.stream().anyMatch(x -> x != null && Strings.CS.equals(x.toString(), actual));
        }
        return Objects.equals(actual, expect);
    }

    private static boolean isComparisonMatch(String actual, String expect, String op) {
        if (actual == null || expect == null) {
            return false;
        }
        int cmp = compareValues(actual, expect);
        return switch (op) {
            case "GT" -> cmp > 0;
            case "GTE" -> cmp >= 0;
            case "LT" -> cmp < 0;
            default -> cmp <= 0;
        };
    }

    /**
     * 日期优先、数值次之、字符串兜底的比较
     */
    private static int compareValues(String a, String b) {
        LocalDate dateA = parseDateOrNull(a, ISO_DATE_PATTERN);
        LocalDate dateB = parseDateOrNull(b, ISO_DATE_PATTERN);
        if (dateA != null && dateB != null) {
            return dateA.compareTo(dateB);
        }
        Double numberA = parseDoubleOrNull(a);
        Double numberB = parseDoubleOrNull(b);
        if (numberA != null && numberB != null) {
            return Double.compare(numberA, numberB);
        }
        return a.compareTo(b);
    }

    /**
     * 与 {@link Double#parseDouble(String)} 同文法（空白、NaN/Infinity、十进制/十六进制、类型后缀），
     * 先正则校验再解析，非法值返回 null。
     */
    private static Double parseDoubleOrNull(String text) {
        String trimmed = StringUtils.trim(text);
        if (trimmed == null || !DOUBLE_LITERAL.matcher(trimmed).matches()) {
            return null;
        }
        return NumberUtils.toDouble(trimmed);
    }
}
