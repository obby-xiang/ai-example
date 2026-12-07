package com.example.configmgr.ai.config;

import com.example.configmgr.common.jackson.ObjectMapperCustomizers;
import com.example.configmgr.common.jackson.StringUpperCaseConverter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiJsonUtilsTest {

    @Test
    void longAndBigIntegerUseDecimalStringsIncludingMapKeys() throws Exception {
        Map<String, Object> value = Map.of(
                "long", 9007199254740993L,
                "integer", new BigInteger("9007199254740994"));

        JsonNode result = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value));

        assertThat(result.get("long").isTextual()).isTrue();
        assertThat(result.get("long").textValue()).isEqualTo("9007199254740993");
        assertThat(result.get("integer").isTextual()).isTrue();
        assertThat(result.get("integer").textValue()).isEqualTo("9007199254740994");
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"9007199254740993\"", Long.class))
                .isEqualTo(9007199254740993L);
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("9007199254740993", long.class))
                .isEqualTo(9007199254740993L);
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"9007199254740994\"", BigInteger.class))
                .isEqualTo(new BigInteger("9007199254740994"));
        JsonNode longKey = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                Map.of(9007199254740993L, "value")));
        JsonNode bigIntegerKey = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                Map.of(new BigInteger("9007199254740994"), "value")));
        assertThat(longKey.fieldNames()).toIterable().containsExactly("9007199254740993");
        assertThat(bigIntegerKey.fieldNames()).toIterable().containsExactly("9007199254740994");
    }

    @Test
    void bigDecimalIsPlainStringWithoutTrailingZeros() throws Exception {
        JsonNode result = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                new BigDecimal("1.2300")));

        assertThat(result.isTextual()).isTrue();
        assertThat(result.textValue()).isEqualTo("1.23");
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("1.2300", BigDecimal.class)).isEqualByComparingTo("1.23");
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new BigDecimal("0.000"))).isEqualTo("\"0\"");
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new BigDecimal("1E+10")))
                .isEqualTo("\"10000000000\"");
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new BigDecimal("1E-10")))
                .isEqualTo("\"0.0000000001\"");
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("null", BigDecimal.class)).isNull();
        assertThatThrownBy(() -> AiJsonUtils.OBJECT_MAPPER.readValue("\"not-a-number\"", BigDecimal.class))
                .isInstanceOf(JsonProcessingException.class);
    }

    @Test
    void javaTimeUsesConfiguredDateTimeFormat() throws Exception {
        JsonNode dateTime = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                LocalDateTime.of(2026, 12, 4, 1, 2, 3)));
        JsonNode date = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                LocalDate.of(2026, 12, 4)));
        JsonNode time = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                LocalTime.of(1, 2, 3)));

        assertThat(dateTime.textValue()).isEqualTo("2026-12-04 01:02:03");
        assertThat(date.textValue()).isEqualTo("2026-12-04");
        assertThat(time.textValue()).isEqualTo("01:02:03");
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"2026-12-04 01:02:03\"", LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 12, 4, 1, 2, 3));
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"2026-12-04\"", LocalDate.class))
                .isEqualTo(LocalDate.of(2026, 12, 4));
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"01:02:03\"", LocalTime.class))
                .isEqualTo(LocalTime.of(1, 2, 3));
    }

    @Test
    void stringsAreTrimmedAndBlankStringsBecomeNull() throws Exception {
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"  value  \"", String.class)).isEqualTo("value");
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("\"   \"", String.class)).isNull();
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("null", String.class)).isNull();
        assertThat(ObjectMapperCustomizers.createCustomizer()).isNotNull();
    }

    @Test
    void upperCaseConverterTransformsOnlyStrings() {
        assertThat(StringUpperCaseConverter.INSTANCE.convert("aBc")).isEqualTo("ABC");
        assertThat(StringUpperCaseConverter.INSTANCE.convert(1)).isNull();
        assertThat(StringUpperCaseConverter.INSTANCE.convert(null)).isNull();
    }

    @Test
    void unknownPropertiesAreIgnored() throws Exception {
        KnownField value = AiJsonUtils.OBJECT_MAPPER.readValue("{\"name\":\"a\",\"unknown\":1}", KnownField.class);

        assertThat(value.name()).isEqualTo("a");
    }

    private record KnownField(String name) {
    }
}
