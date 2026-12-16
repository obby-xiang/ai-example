package com.example.configmgr.ai.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.model.ModelOptionsUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code $defs} 提升路径的协议保真：数值仍是数值、描述字符串原样、参数级定义被搬走。
 *
 * <p>
 * 该路径只做树搬移；本用例锁的是“搬移不改变协议值”，改用 Spring AI 协议 mapper 后语义不变。
 */
class ToolSchemaNormalizerProtocolTest {

    @Test
    void hoistingKeepsProtocolNumbersAndDescriptions() throws Exception {
        String schema = """
                {"type":"object","properties":{"form":{"type":"object","properties":{"x":{"type":"number","minimum":0.10,"maximum":9007199254740993,"description":"  保留 空格  "}},"$defs":{"Node":{"type":"object","properties":{"n":{"type":"integer","maximum":9007199254740993},"d":{"type":"string","description":"  描述 空格  "}}}},"$ref":"#/$defs/Node"},"y":{"$ref":"#/$defs/Node"}}}
                """;

        String normalized = ToolSchemaNormalizer.normalize("protocol-tool", schema);

        JsonNode root = ModelOptionsUtils.OBJECT_MAPPER.readTree(normalized);
        JsonNode nodeDef = root.path("$defs").path("Node");
        assertThat(nodeDef.path("properties").path("n").path("maximum").isNumber())
                .as("最大整数必须保持 JSON 数值").isTrue();
        assertThat(nodeDef.path("properties").path("n").path("maximum").longValue())
                .isEqualTo(9007199254740993L);
        assertThat(nodeDef.path("properties").path("d").path("description").asText())
                .as("描述首尾空白属于协议原文").isEqualTo("  描述 空格  ");
        assertThat(root.path("properties").path("form").has("$defs"))
                .as("参数级 $defs 必须被提升后移除").isFalse();
        assertThat(root.path("properties").path("form").path("properties").path("x").path("minimum").isNumber())
                .as("小数约束必须保持数值").isTrue();
        assertThat(root.path("properties").path("form").path("properties").path("x").path("description").asText())
                .isEqualTo("  保留 空格  ");
    }

    @Test
    void jsonPointerParsingKeepsArrayIndexBoundsTokensAndOverflowFallback() throws Exception {
        String valid = """
                {"allOf":[{"type":"object"}],"":{"type":"string"},"properties":{"form":{"type":"object","$defs":{"Node":{"type":"object"}},"properties":{"x":{"$ref":"#/allOf/0"},"root":{"$ref":"#/"}}}}}
                """;
        String normalized = ToolSchemaNormalizer.normalize("pointer-tool", valid);
        JsonNode root = ModelOptionsUtils.OBJECT_MAPPER.readTree(normalized);
        assertThat(root.path("properties").path("form").path("properties").path("x").path("$ref").asText())
                .isEqualTo("#/allOf/0");

        for (String badRef : java.util.List.of("#/allOf/1", "#/allOf/-1", "#/allOf/not-a-number",
                "#/allOf/99999999999999999999", "#/allOf/0/extra")) {
            String schema = "{\"allOf\":[{\"type\":\"object\"}],\"properties\":{\"form\":{\"type\":\"object\","
                    + "\"$defs\":{\"Node\":{\"type\":\"object\"}},\"properties\":{\"x\":{\"$ref\":\"" + badRef
                    + "\"}}}}}";
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> ToolSchemaNormalizer.normalize("pointer-tool", schema))
                    .as("bad ref %s", badRef)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("unresolved ref");
        }
    }
}
