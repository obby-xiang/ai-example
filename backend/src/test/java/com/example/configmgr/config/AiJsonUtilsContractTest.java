package com.example.configmgr.config;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AiJsonUtils#OBJECT_MAPPER} 的当前序列化契约（以用户提供的 JSON 配置为权威基线）。
 *
 * <p>这些断言由已删除的 {@code AppJsonTest} 中仍有现行价值的行为迁移而来，并按当前基线固定：
 * Long/long 十进制字符串、显式 {@code @JsonFormat(STRING)} 优先、固定日期格式
 * {@code yyyy-MM-dd HH:mm:ss}、{@code NON_NULL}（null 字段省略）、全局字符串 trim/空白转 null、
 * 以及忽略未知属性。旧 canonical number、ISO 日期、严格未知属性等旧协议断言不恢复。
 */
class AiJsonUtilsContractTest {

    record Longs(@JsonProperty("boxed") Long boxed, @JsonProperty("primitive") long primitive,
                 @JsonProperty("small") Long small) {
    }

    record Event(@JsonProperty("id") String id, @JsonProperty("at") LocalDateTime at,
                 @JsonProperty("big") Long big) {
    }

    record AnnotatedId(@JsonProperty("id") @JsonFormat(shape = JsonFormat.Shape.STRING) Long id) {
    }

    record Nullable(@JsonProperty("name") String name) {
    }

    record Text(@JsonProperty("text") String text) {
    }

    record Loose(@JsonProperty("a") String a) {
    }

    @Test
    void longValuesSerializeAsDecimalStringsAndReadBack() throws Exception {
        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new Longs(9007199254740992L, 9007199254740993L, 42L));
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(json);

        assertThat(node.get("boxed").isTextual()).isTrue();
        assertThat(node.get("boxed").asText()).isEqualTo("9007199254740992");
        assertThat(node.get("primitive").isTextual()).isTrue();
        assertThat(node.get("primitive").asText()).isEqualTo("9007199254740993");
        assertThat(node.get("small").isTextual()).isTrue();
        assertThat(node.get("small").asText()).isEqualTo("42");

        Longs back = AiJsonUtils.OBJECT_MAPPER.readValue(json, Longs.class);
        assertThat(back.boxed()).isEqualTo(9007199254740992L);
        assertThat(back.primitive()).isEqualTo(9007199254740993L);
        assertThat(back.small()).isEqualTo(42L);
    }

    @Test
    void jsonFormatStringShapeStillWins() throws Exception {
        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new AnnotatedId(42L));

        assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(json).get("id").asText()).isEqualTo("42");
    }

    @Test
    void localDateTimeUsesConfiguredFixedFormatAndRoundTrips() throws Exception {
        LocalDateTime at = LocalDateTime.of(2026, 12, 3, 10, 30, 0);
        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new Event("r-1", at, 9007199254740993L));
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(json);

        assertThat(node.get("at").isTextual()).isTrue();
        assertThat(node.get("at").asText()).isEqualTo("2026-12-03 10:30:00");
        assertThat(node.get("big").asText()).isEqualTo("9007199254740993");

        Event back = AiJsonUtils.OBJECT_MAPPER.readValue(json, Event.class);
        assertThat(back.at()).isEqualTo(at);
        assertThat(back.big()).isEqualTo(9007199254740993L);
    }

    @Test
    void nullFieldsAreOmittedUnderNonNullInclusion() throws Exception {
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new Nullable(null)));

        assertThat(node.has("name")).isFalse();
    }

    @Test
    void stringValuesAreTrimmedAndBlankBecomesNull() throws Exception {
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("{\"text\":\"  x  \"}", Text.class).text()).isEqualTo("x");
        assertThat(AiJsonUtils.OBJECT_MAPPER.readValue("{\"text\":\"   \"}", Text.class).text()).isNull();
    }

    @Test
    void unknownPropertiesAreIgnored() throws Exception {
        Loose loose = AiJsonUtils.OBJECT_MAPPER.readValue("{\"a\":\"1\",\"b\":2}", Loose.class);

        assertThat(loose.a()).isEqualTo("1");
    }
}
