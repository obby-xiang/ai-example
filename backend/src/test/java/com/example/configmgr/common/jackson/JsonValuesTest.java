package com.example.configmgr.common.jackson;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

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
                .isInstanceOf(IllegalArgumentException.class);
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
}
