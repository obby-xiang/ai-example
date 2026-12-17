package com.example.configmgr.common;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 严格数字解析入口：三个方法必须与 JDK 原方法逐输入一致，异常类型、消息和 cause 完全不变。
 */
class StrictNumberParserTest {

    private static final List<String> LONG_VALID = List.of(
            "0", "42", "-42", "+42", "9223372036854775807", "-9223372036854775808", "１２３", "١٢٣");

    private static final List<String> LONG_INVALID = Arrays.asList(
            null, "", " ", "   ", " 42 ", "\t42\n", "+42 ", "+", "-", "12a", "0x10", "1.0", "1e3",
            "9223372036854775808", "-9223372036854775809");

    private static final List<String> INT_VALID = List.of(
            "0", "42", "-42", "+42", "2147483647", "-2147483648", "１２３", "١٢٣");

    private static final List<String> INT_INVALID = Arrays.asList(
            null, "", " ", "   ", " 42 ", "\t42\n", "+42 ", "+", "-", "12a", "0x10", "1.0", "1e3",
            "2147483648", "-2147483649", "9223372036854775808");

    private static final List<String> DOUBLE_VALID = List.of(
            "0.25", "-1", "+1.5", "1e3", ".5", "5.", " 0.25 ", "\t2\n", "NaN", "+NaN", "Infinity",
            "+Infinity", "-Infinity", "0x1.0p3", "0X1.8P1", "0x1.0p3f", "1.0f", "1.0F", "1.0d", "1.0D",
            "1e999", "-1e999", "1e-999", "-0.0");

    private static final List<String> DOUBLE_INVALID = Arrays.asList(
            null, "", "   ", "\t\n", "  abc  ", "\tabc\n", "1.2.3", "1.2.3.4", "nan", "infinity", "0x", "0x1p",
            "1f2", "1.0e", "1.0x", "1,5", "+", "-", ".", "e1");

    @Test
    void parseLongMatchesJdkForValidBoundaryUnicodeAndInvalidInputs() {
        for (String input : LONG_VALID) {
            assertLongMatchesJdk(input);
        }
        assertThat(StrictNumberParser.parseLong("+42")).isEqualTo(42L);
        assertThat(StrictNumberParser.parseLong("１２３")).isEqualTo(123L);
        assertThat(StrictNumberParser.parseLong("١٢٣")).isEqualTo(123L);
        assertThat(StrictNumberParser.parseLong("9223372036854775807")).isEqualTo(Long.MAX_VALUE);
        assertThat(StrictNumberParser.parseLong("-9223372036854775808")).isEqualTo(Long.MIN_VALUE);

        for (String input : LONG_INVALID) {
            assertLongMatchesJdk(input);
            assertThatThrownBy(() -> StrictNumberParser.parseLong(input))
                    .as("parseLong(%s)", input)
                    .isInstanceOf(NumberFormatException.class)
                    .hasNoCause();
        }
        assertThatThrownBy(() -> StrictNumberParser.parseLong(null))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("Cannot parse null string");
        assertThatThrownBy(() -> StrictNumberParser.parseLong(""))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"\"");
        assertThatThrownBy(() -> StrictNumberParser.parseLong(" 42 "))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \" 42 \"");
        assertThatThrownBy(() -> StrictNumberParser.parseLong("9223372036854775808"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"9223372036854775808\"");
        assertThatThrownBy(() -> StrictNumberParser.parseLong("-9223372036854775809"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"-9223372036854775809\"");
        assertThatThrownBy(() -> StrictNumberParser.parseLong("12a"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"12a\"");
    }

    @Test
    void parseIntMatchesJdkForValidBoundaryUnicodeAndInvalidInputs() {
        for (String input : INT_VALID) {
            assertIntMatchesJdk(input);
        }
        assertThat(StrictNumberParser.parseInt("+42")).isEqualTo(42);
        assertThat(StrictNumberParser.parseInt("１２３")).isEqualTo(123);
        assertThat(StrictNumberParser.parseInt("١٢٣")).isEqualTo(123);
        assertThat(StrictNumberParser.parseInt("2147483647")).isEqualTo(Integer.MAX_VALUE);
        assertThat(StrictNumberParser.parseInt("-2147483648")).isEqualTo(Integer.MIN_VALUE);

        for (String input : INT_INVALID) {
            assertIntMatchesJdk(input);
            assertThatThrownBy(() -> StrictNumberParser.parseInt(input))
                    .as("parseInt(%s)", input)
                    .isInstanceOf(NumberFormatException.class)
                    .hasNoCause();
        }
        assertThatThrownBy(() -> StrictNumberParser.parseInt(null))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("Cannot parse null string");
        assertThatThrownBy(() -> StrictNumberParser.parseInt(""))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"\"");
        assertThatThrownBy(() -> StrictNumberParser.parseInt(" 42 "))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \" 42 \"");
        assertThatThrownBy(() -> StrictNumberParser.parseInt("2147483648"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"2147483648\"");
        assertThatThrownBy(() -> StrictNumberParser.parseInt("-2147483649"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"-2147483649\"");
        assertThatThrownBy(() -> StrictNumberParser.parseInt("12a"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"12a\"");
    }

    @Test
    void parseDoubleMatchesJdkForValidSpecialAndInvalidInputs() {
        for (String input : DOUBLE_VALID) {
            assertDoubleMatchesJdk(input);
        }
        assertThat(StrictNumberParser.parseDouble("0.25")).isEqualTo(0.25d);
        assertThat(StrictNumberParser.parseDouble("+1.5")).isEqualTo(1.5d);
        assertThat(StrictNumberParser.parseDouble(" 0.25 ")).isEqualTo(0.25d);
        assertThat(StrictNumberParser.parseDouble("\t2\n")).isEqualTo(2.0d);
        assertThat(Double.isNaN(StrictNumberParser.parseDouble("NaN"))).isTrue();
        assertThat(Double.isNaN(StrictNumberParser.parseDouble("+NaN"))).isTrue();
        assertThat(StrictNumberParser.parseDouble("Infinity")).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(StrictNumberParser.parseDouble("-Infinity")).isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(StrictNumberParser.parseDouble("0x1.0p3")).isEqualTo(8.0d);
        assertThat(StrictNumberParser.parseDouble("0X1.8P1")).isEqualTo(3.0d);
        assertThat(StrictNumberParser.parseDouble("0x1.0p3f")).isEqualTo(8.0d);
        assertThat(StrictNumberParser.parseDouble("1.0f")).isEqualTo(1.0d);
        assertThat(StrictNumberParser.parseDouble("1.0D")).isEqualTo(1.0d);
        assertThat(StrictNumberParser.parseDouble("1e999")).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(StrictNumberParser.parseDouble("-1e999")).isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(StrictNumberParser.parseDouble("1e-999")).isZero();
        assertThat(Double.doubleToRawLongBits(StrictNumberParser.parseDouble("-0.0")))
                .isEqualTo(Double.doubleToRawLongBits(-0.0d));

        for (String input : DOUBLE_INVALID) {
            assertDoubleMatchesJdk(input);
        }
        assertThatThrownBy(() -> StrictNumberParser.parseDouble(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> StrictNumberParser.parseDouble(""))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("empty String")
                .hasNoCause();
        assertThatThrownBy(() -> StrictNumberParser.parseDouble("   "))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("empty String")
                .hasNoCause();
        assertThatThrownBy(() -> StrictNumberParser.parseDouble("1.2.3"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("multiple points")
                .hasNoCause();
        assertThatThrownBy(() -> StrictNumberParser.parseDouble("  abc  "))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"abc\"")
                .hasNoCause();
        assertThatThrownBy(() -> StrictNumberParser.parseDouble("\tabc\n"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"abc\"")
                .hasNoCause();
        assertThatThrownBy(() -> StrictNumberParser.parseDouble("nan"))
                .isInstanceOf(NumberFormatException.class)
                .hasMessage("For input string: \"nan\"")
                .hasNoCause();
    }

    private static void assertLongMatchesJdk(String input) {
        try {
            long expected = Long.parseLong(input);
            assertThat(StrictNumberParser.parseLong(input)).as("parseLong(%s)", input).isEqualTo(expected);
        } catch (RuntimeException ex) {
            assertThatThrownBy(() -> StrictNumberParser.parseLong(input))
                    .as("parseLong(%s)", input)
                    .isInstanceOf(ex.getClass())
                    .hasMessage(ex.getMessage())
                    .hasNoCause();
        }
    }

    private static void assertIntMatchesJdk(String input) {
        try {
            int expected = Integer.parseInt(input);
            assertThat(StrictNumberParser.parseInt(input)).as("parseInt(%s)", input).isEqualTo(expected);
        } catch (RuntimeException ex) {
            assertThatThrownBy(() -> StrictNumberParser.parseInt(input))
                    .as("parseInt(%s)", input)
                    .isInstanceOf(ex.getClass())
                    .hasMessage(ex.getMessage())
                    .hasNoCause();
        }
    }

    private static void assertDoubleMatchesJdk(String input) {
        try {
            double expected = Double.parseDouble(input);
            assertThat(Double.doubleToRawLongBits(StrictNumberParser.parseDouble(input)))
                    .as("parseDouble(%s)", input)
                    .isEqualTo(Double.doubleToRawLongBits(expected));
        } catch (RuntimeException ex) {
            assertThatThrownBy(() -> StrictNumberParser.parseDouble(input))
                    .as("parseDouble(%s)", input)
                    .isInstanceOf(ex.getClass())
                    .hasMessage(ex.getMessage())
                    .hasNoCause();
        }
    }
}
