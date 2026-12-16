package com.example.configmgr.data.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.definition.entity.ConfigField;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S20/S21：带字段类型上下文的求值边界。
 *
 * <p>NUMBER 只在这条路径走 BigDecimal；DATE 同时接受 ISO 与 Excel 文本并归一为 LocalDate；
 * STRING 保持字面量比较，不做任意数值化。
 */
class ConditionEvaluatorTypedTest {

    @Test
    void numberEqualityIgnoresScaleButKeepsDecimalPrecision() {
        Map<String, ConfigField.FieldType> types = types("amount", ConfigField.FieldType.NUMBER);

        assertThat(matches(row("amount", "10"), cond("amount", "EQ", "10.0"), types))
                .as("10 与 10.0 必须相等").isTrue();
        assertThat(matches(row("amount", "0.06"), cond("amount", "EQ", "0.060"), types))
                .as("0.06 与 0.060 必须相等").isTrue();
        assertThat(matches(row("amount", "10"), cond("amount", "NE", "10.00"), types))
                .as("NE 同样按数值比较").isFalse();
    }

    @Test
    void numberComparisonIsExactBeyondDoublePrecision() {
        Map<String, ConfigField.FieldType> types = types("amount", ConfigField.FieldType.NUMBER);

        assertThat(matches(row("amount", "9007199254740993"), cond("amount", "GT", "9007199254740992"), types))
                .as("> 2^53 的相邻整数必须精确可区分（double 会判等）").isTrue();
        assertThat(matches(row("amount", "9007199254740993"), cond("amount", "GT", "9007199254740993"), types))
                .isFalse();
        assertThat(matches(row("amount", "9007199254740992"),
                cond("amount", "IN", List.of("9007199254740991", "9007199254740992")), types))
                .as("IN 也走 BigDecimal").isTrue();
    }

    @Test
    void stringKeepsLeadingZerosAndDoesNotCoerceToNumber() {
        Map<String, ConfigField.FieldType> types = types("code", ConfigField.FieldType.STRING);

        assertThat(matches(row("code", "001"), cond("code", "EQ", "1"), types))
                .as("STRING 的 001 与 1 不是同一值").isFalse();
        assertThat(matches(row("code", "001"), cond("code", "NE", "1"), types)).isTrue();
        assertThat(matches(row("code", "001"), cond("code", "IN", List.of("1")), types)).isFalse();
        assertThat(matches(row("code", "001"), cond("code", "IN", List.of("001")), types)).isTrue();
    }

    @Test
    void dateAcceptsIsoAndExcelTextAndOrdersAcrossMonthAndYear() {
        Map<String, ConfigField.FieldType> types = types("bizDate", ConfigField.FieldType.DATE);

        assertThat(matches(row("bizDate", "2026/10/1"), cond("bizDate", "EQ", "2026-10-01"), types))
                .as("Excel 文本与 ISO 必须归一到同一 LocalDate").isTrue();
        assertThat(matches(row("bizDate", "2026-10-01"), cond("bizDate", "EQ", "2026/10/1"), types)).isTrue();
        assertThat(matches(row("bizDate", "2025/12/31"), cond("bizDate", "LT", "2026/1/1"), types))
                .as("跨年比较按日期而非字符串").isTrue();
        assertThat(matches(row("bizDate", "2026/2/1"), cond("bizDate", "GT", "2026/1/31"), types))
                .as("跨月比较按日期").isTrue();
        assertThat(matches(row("bizDate", "2026/10/01"),
                cond("bizDate", "IN", List.of("2026-09-30", "2026-10-01")), types)).isTrue();
    }

    @Test
    void invalidDateConditionIsRejectedInsteadOfFallingBackToStringOrder() {
        Map<String, ConfigField.FieldType> types = types("bizDate", ConfigField.FieldType.DATE);

        assertThatThrownBy(() -> ConditionEvaluator.validate(cond("bizDate", "EQ", "2026-02-30"), types))
                .as("不存在的日期必须明确拒绝").isInstanceOf(CodedIllegalArgumentException.class)
                .hasMessageContaining("DATE");
        assertThatThrownBy(() -> ConditionEvaluator.validate(cond("bizDate", "GT", "2026/13/1"), types))
                .isInstanceOf(CodedIllegalArgumentException.class);
    }

    @Test
    void stringComparisonKeepsNumericDateAndFallbackParsingBoundaries() {
        Map<String, ConfigField.FieldType> types = types("v", ConfigField.FieldType.STRING);

        assertThat(matches(row("v", " 11 "), cond("v", "GT", "9"), types))
                .as("trimmed numeric comparison beats lexical order").isTrue();
        assertThat(matches(row("v", "not-a-number"), cond("v", "GT", "1"), types))
                .as("invalid number falls back to lexical order").isTrue();
        assertThat(matches(row("v", "   "), cond("v", "GT", "1"), types))
                .as("blank does not parse as a number").isFalse();
        assertThat(matches(row("v", "NaN"), cond("v", "GT", "1"), types))
                .as("NaN keeps Double.compare semantics").isTrue();
        assertThat(matches(row("v", "Infinity"), cond("v", "GT", "1e308"), types)).isTrue();
        assertThat(matches(row("v", "0x1.0p2"), cond("v", "GT", "3"), types))
                .as("hex float grammar stays accepted").isTrue();
        assertThat(matches(row("v", "1e999999"), cond("v", "GT", "1"), types))
                .as("overflowing exponent becomes Infinity, not an exception").isTrue();
        assertThat(matches(row("v", "9999-12-31"), cond("v", "GT", "0000-01-01"), types))
                .as("bounded ISO date groups parse without overflow").isTrue();
        assertThat(matches(row("v", "2026-13-01"), cond("v", "GT", "2026-01-01"), types))
                .as("invalid date falls through date parsing").isTrue();
        assertThat(matches(row("v", "2026/2/30"), cond("v", "LT", "2026/3/1"), types))
                .as("invalid Excel date falls through date parsing").isTrue();
    }

    private static Map<String, ConfigField.FieldType> types(String code, ConfigField.FieldType type) {
        return Map.of(code, type);
    }

    private static Map<String, Object> row(String code, String value) {
        return Map.of(code, value);
    }

    private static QueryCondition cond(String fieldCode, String operator, Object value) {
        QueryCondition.FieldCondition fc = new QueryCondition.FieldCondition();
        fc.setFieldCode(fieldCode);
        fc.setOperator(operator);
        fc.setValue(value);
        QueryCondition condition = new QueryCondition();
        condition.setFields(List.of(fc));
        return condition;
    }

    private static boolean matches(Map<String, Object> row, QueryCondition cond,
                                   Map<String, ConfigField.FieldType> types) {
        return ConditionEvaluator.isMatched(row, cond, types);
    }
}
