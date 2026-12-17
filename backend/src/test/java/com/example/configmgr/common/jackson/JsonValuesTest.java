package com.example.configmgr.common.jackson;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JsonValues} 的当前读口径：线上十进制字符串、进程内 {@link Long} 投影；其余一律明确失败。
 */
class JsonValuesTest {

    @Test
    void parsesTheCurrentDecimalStringForm() {
        assertThat(JsonValues.longValue("1700000000123")).isEqualTo(1700000000123L);
        assertThat(JsonValues.longValue("9007199254740993")).isEqualTo(9007199254740993L);
        assertThat(JsonValues.longValue("-1")).isEqualTo(-1L);
        assertThat(JsonValues.longValue("+5")).as("JDK parseLong accepts leading plus").isEqualTo(5L);
        assertThat(JsonValues.longValue("１２３")).as("JDK parseLong accepts Unicode digits").isEqualTo(123L);
    }

    @Test
    void missingValueStaysNull() {
        assertThat(JsonValues.longValue(null)).isNull();
    }

    @Test
    void keepsTheInProcessLongProjection() {
        assertThat(JsonValues.longValue(1700000000123L)).isEqualTo(1700000000123L);
    }

    @Test
    void rejectsMalformedStringsInsteadOfReturningNull() {
        assertThatThrownBy(() -> JsonValues.longValue(""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonValues.longValue(" 12 "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonValues.longValue("1.5"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonValues.longValue("12a"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JSON long is not a decimal long: 12a")
                .satisfies(ex -> assertThat(ex.getCause())
                        .isInstanceOf(NumberFormatException.class)
                        .hasMessage("For input string: \"12a\"")
                        .hasNoCause());
        assertThatThrownBy(() -> JsonValues.longValue("9223372036854775808"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsJsonNumbersThatAreNotTheLongProjection() {
        assertThatThrownBy(() -> JsonValues.longValue(12))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonValues.longValue(new BigDecimal("12")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonValues.longValue(12.0d))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exactLongAcceptsOnlyMathematicallyIntegralValuesWithinLongRange() throws Exception {
        // 数学精确整数：1.0 规范为 1，不保留 ".0"、不截断
        assertThat(JsonValues.longValueExact((Object) 1)).isEqualTo(1L);
        assertThat(JsonValues.longValueExact((Object) 1.0d)).isEqualTo(1L);
        assertThat(JsonValues.longValueExact((Object) new BigDecimal("1.000"))).isEqualTo(1L);
        assertThat(JsonValues.longValueExact((Object) "5")).isEqualTo(5L);
        assertThat(JsonValues.longValueExact((Object) Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("1.0"))).isEqualTo(1L);
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("\"5\""))).isEqualTo(5L);
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("9223372036854775807")))
                .isEqualTo(Long.MAX_VALUE);

        // 小数、布尔、空白、超 Long 范围：null（失败关闭，不截断、不回绕）
        assertThat(JsonValues.longValueExact((Object) 1.9d)).isNull();
        assertThat(JsonValues.longValueExact((Object) new BigDecimal("1.9"))).isNull();
        assertThat(JsonValues.longValueExact((Object) "1.0")).isNull();
        assertThat(JsonValues.longValueExact((Object) " ")).isNull();
        assertThat(JsonValues.longValueExact((Object) Boolean.TRUE)).isNull();
        assertThat(JsonValues.longValueExact((Object) new BigInteger("18446744073709551621"))).isNull();
        assertThat(JsonValues.longValueExact((Object) Double.NaN)).isNull();
        assertThat(JsonValues.longValueExact((Object) null)).isNull();
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("1.9"))).isNull();
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("true"))).isNull();
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("18446744073709551621")))
                .isNull();
    }

    @Test
    void integerTextAndFloatingTextKeepTheirContract() {
        assertThat(JsonValues.longValue("1")).isEqualTo(1L);
        assertThatThrownBy(() -> JsonValues.longValue("1.0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(JsonValues.longValueExact((Object) "1")).isEqualTo(1L);
        assertThat(JsonValues.longValueExact((Object) "1.0")).isNull();
        assertThat(JsonValues.longValueExact((Object) "1.9")).isNull();
    }

    @Test
    void jsonNodeNullAndMissingAreTreatedAsMissing() throws Exception {
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("null"))).isNull();
        assertThat(JsonValues.longValueExact(AiJsonUtils.OBJECT_MAPPER.readTree("{}").path("taskId"))).isNull();
    }

    @Test
    void bigDecimalStripsTrailingZerosInBothDirections() throws Exception {
        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new BigDecimal("1.2300"));
        assertThat(json).isEqualTo("\"1.23\"");

        BigDecimal parsed = AiJsonUtils.OBJECT_MAPPER.readValue("\"1.2300\"", BigDecimal.class);
        assertThat(parsed).isEqualByComparingTo("1.23");
        assertThat(parsed.scale()).isEqualTo(2);
    }
}
