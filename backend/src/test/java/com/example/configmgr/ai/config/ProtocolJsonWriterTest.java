package com.example.configmgr.ai.config;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 协议 writer 的数值单点：BigInteger/BigDecimal 直接写成 JSON 数值并保留 scale，
 * 不再走项目展示规则的字符串化/去尾零。
 */
class ProtocolJsonWriterTest {

    @Test
    void writerKeepsBigIntegerAndBigDecimalScale() throws Exception {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("big", new BigInteger("900719925474099312345678901"));
        value.put("decimal", new BigDecimal("1.2300"));

        String json = ProtocolJson.WRITER.writeValueAsString(value);

        assertThat(json).contains("900719925474099312345678901");
        assertThat(json).contains("1.2300");
        assertThat(json).doesNotContain("\"900719925474099312345678901\"");
        assertThat(json).doesNotContain("\"1.2300\"");
        Map<String, Object> restored = ProtocolJson.EXTRA_BODY_READER.readValue(json);
        assertThat(restored.get("big")).isInstanceOf(BigInteger.class)
                .isEqualTo(new BigInteger("900719925474099312345678901"));
        assertThat(restored.get("decimal")).isInstanceOf(BigDecimal.class);
        assertThat(((BigDecimal) restored.get("decimal")).scale()).isEqualTo(4);
    }
}
