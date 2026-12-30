package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-2：taskType 只有缺失/null 才默认 EXPORT；非文本/非法文本原样保留交由预检失败关闭；
 * 不再读取未披露的旧 type 字段。
 */
class CreateTaskTypeNormalizationTest {

    @Test
    void missingTaskTypeDefaultsExportAndIgnoresLegacyTypeField() throws Exception {
        JsonNode result = normalize("{\"type\":\"IMPORT\",\"defCodes\":[]}");

        assertThat(result.path("taskType").asText()).isEqualTo("EXPORT");
        assertThat(result.has("type")).as("未披露旧 type 字段必须删除").isFalse();
    }

    @Test
    void nullTaskTypeDefaultsExport() throws Exception {
        JsonNode result = normalize("{\"taskType\":null,\"defCodes\":[]}");

        assertThat(result.path("taskType").asText()).isEqualTo("EXPORT");
    }

    @Test
    void nonTextTaskTypeIsNotSilentlyRewrittenToExport() throws Exception {
        JsonNode number = normalize("{\"taskType\":123,\"type\":\"IMPORT\"}");
        assertThat(number.get("taskType").isNumber()).isTrue();
        assertThat(number.get("taskType").asText()).isNotEqualTo("EXPORT");
        assertThat(number.has("type")).isFalse();

        JsonNode object = normalize("{\"taskType\":{\"v\":\"IMPORT\"},\"type\":\"IMPORT\"}");
        assertThat(object.get("taskType").isObject()).isTrue();
        assertThat(object.has("type")).isFalse();

        JsonNode bool = normalize("{\"taskType\":true}");
        assertThat(bool.get("taskType").isBoolean()).isTrue();
    }

    @Test
    void invalidTextTaskTypeIsKeptForPreflightFailClosed() throws Exception {
        JsonNode result = normalize("{\"taskType\":\"OTHER\",\"type\":\"EXPORT\"}");

        assertThat(result.path("taskType").asText()).isEqualTo("OTHER");
        assertThat(result.has("type")).isFalse();
    }

    @Test
    void textualImportIsPreserved() throws Exception {
        JsonNode result = normalize("{\"taskType\":\"IMPORT\",\"type\":\"EXPORT\"}");

        assertThat(result.path("taskType").asText()).isEqualTo("IMPORT");
        assertThat(result.has("type")).isFalse();
    }

    @Test
    void normalizationPreservesDecimalScaleLongAndJsonNull() throws Exception {
        String normalized = normalizeRaw(
                "{\"taskType\":\"EXPORT\",\"taskId\":null,\"amount\":1.2300,\"big\":9007199254740993}");

        assertThat(normalized).contains("\"taskId\":null");
        assertThat(normalized).contains("\"amount\":1.2300");
        assertThat(normalized).contains("\"big\":9007199254740993");
    }

    private static JsonNode normalize(String arguments) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readTree(normalizeRaw(arguments));
    }

    private static String normalizeRaw(String arguments) throws Exception {
        Method method = SpToolCallingManager.class.getDeclaredMethod("normalizeCreateTaskType", String.class);
        method.setAccessible(true);
        return (String) method.invoke(null, arguments);
    }
}
