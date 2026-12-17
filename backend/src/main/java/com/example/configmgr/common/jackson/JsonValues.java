package com.example.configmgr.common.jackson;

import com.example.configmgr.common.StrictNumberParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.primitives.Longs;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.regex.Pattern;

/**
 * 统一 JSON 数字读取的边界工具。
 *
 * <p>
 * JSON 线上形态是十进制字符串（{@code AiJsonUtils.OBJECT_MAPPER} 把 long 序列化为字符串）；
 * 进程内尚未序列化的帧/元数据仍是 {@code long}，因此只额外接受精确的 {@link Long} 投影。
 * 其他数值类型（{@code Integer}/{@code Double}/{@code BigDecimal} 等）与非十进制字符串一律视为
 * 契约漂移并明确失败，不再静默折算成 {@code null}。
 *
 * <p>
 * 工具入参还需要另一种更宽松的"严格"：JSON 数字可能以 {@code 1.0} 的形式出现，但语义必须是
 * <b>数学精确整数</b>且落在 Long 范围内。该口径由 {@link #longValueExact(Object)} /
 * {@link #longValueExact(JsonNode)} 提供 —— 精确整数规范化，小数/布尔/溢出仍返回 {@code null}。
 */
public final class JsonValues {

    private static final Pattern DECIMAL_TEXT =
            Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?");

    private JsonValues() {
    }

    /**
     * 读取 JSON 往返后的 Long；{@code null} 只表示字段缺失。
     *
     * @throws IllegalArgumentException 值既不是十进制字符串，也不是进程内 {@link Long} 投影
     */
    public static Long longValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Long number) {
            return number;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("JSON long must be a decimal string, got " + value.getClass().getName());
        }
        if (StringUtils.isBlank(text)) {
            throw new IllegalArgumentException("JSON long must not be blank");
        }
        try {
            return StrictNumberParser.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("JSON long is not a decimal long: " + text, ex);
        }
    }

    /**
     * 读取进程内/反序列化后的数值并归一到 Long：只接受十进制整数文本或数学精确整数。
     *
     * <p>用于工具入参这类可能由 JSON 数字、模型文本或进程内投影混入的 ID：
     * {@code 1.0} 视为 {@code 1}；{@code 1.9}、布尔、空值、超出 Long 范围一律返回
     * {@code null}（调用方按"缺失/非法"失败关闭，不截断）。
     */
    public static Long longValueExact(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return exactLong(number);
        }
        if (value instanceof String text) {
            return parseDecimalLong(text);
        }
        return null;
    }

    /**
     * 读取 JSON 节点并归一到 Long（口径同 {@link #longValueExact(Object)}）。
     */
    public static Long longValueExact(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.canConvertToLong() ? node.asLong() : null;
        }
        if (node.isFloatingPointNumber()) {
            double value = node.doubleValue();
            if (!Double.isFinite(value)) {
                return null;
            }
            return exactLong(node.decimalValue());
        }
        if (node.isTextual()) {
            return parseDecimalLong(node.asText());
        }
        return null;
    }

    private static Long exactLong(Number number) {
        if (number instanceof BigDecimal decimal) {
            return exactLong(decimal);
        }
        if (number instanceof Double value) {
            return value.isNaN() || value.isInfinite() ? null : exactLong(BigDecimal.valueOf(value));
        }
        if (number instanceof Float value) {
            return value.isNaN() || value.isInfinite() ? null : exactLong(new BigDecimal(Float.toString(value)));
        }
        if (number instanceof BigInteger value) {
            return exactLong(new BigDecimal(value));
        }
        BigDecimal decimal = decimalOrNull(number.toString());
        return decimal == null ? null : exactLong(decimal);
    }

    private static BigDecimal decimalOrNull(String text) {
        if (!DECIMAL_TEXT.matcher(text).matches()) {
            return null;
        }
        int exponent = Strings.CS.indexOf(text, "e");
        if (exponent < 0) {
            exponent = Strings.CS.indexOf(text, "E");
        }
        if (exponent >= 0 && StringUtils.length(text) - exponent - 1 > 9) {
            return null;
        }
        return new BigDecimal(text);
    }

    private static Long exactLong(BigDecimal decimal) {
        BigDecimal normalized = decimal.stripTrailingZeros();
        if (normalized.scale() > 0
                || normalized.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) < 0
                || normalized.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
            return null;
        }
        return normalized.longValue();
    }

    private static Long parseDecimalLong(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        return parseLongOrNull(StringUtils.trim(text));
    }

    /**
     * 与 {@link Long#parseLong(String)} 的十进制口径一致（允许前导正负号），溢出/非十进制返回 null。
     */
    private static Long parseLongOrNull(String text) {
        String digits = Strings.CS.startsWith(text, "+") ? StringUtils.substring(text, 1) : text;
        return Longs.tryParse(digits);
    }
}
