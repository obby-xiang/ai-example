package com.example.configmgr.common;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ApiResponseJsonContractTest {

    @Test
    void successResponseSerializesOnlySuccessAndData() throws Exception {
        ApiResponse<Map<String, String>> response = ApiResponse.ok(Map.of("name", "demo"));

        String raw = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(response);
        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(raw);

        assertThat(raw).containsOnlyOnce("\"success\"");
        assertThat(raw).containsOnlyOnce("\"data\"");
        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder("success", "data");
        assertThat(json.get("success").booleanValue()).isTrue();
        assertThat(json.get("data").get("name").textValue()).isEqualTo("demo");
    }

    @Test
    void errorResponseSerializesCodeMessageAndArgs() throws Exception {
        ApiResponse<Object> response = ApiResponse.error(ErrorCodes.TASK_FINALIZED, "task is final");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("definitionCode", "ORDER");
        response.setArgs(args);

        String raw = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(response);
        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(raw);

        assertThat(raw).containsOnlyOnce("\"success\"");
        assertThat(raw).containsOnlyOnce("\"message\"");
        assertThat(raw).containsOnlyOnce("\"code\"");
        assertThat(raw).containsOnlyOnce("\"args\"");
        assertThat(raw).doesNotContain("\"data\"");
        assertThat(json.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("success", "message", "code", "args");
        assertThat(json.get("success").booleanValue()).isFalse();
        assertThat(json.get("message").textValue()).isEqualTo("task is final");
        assertThat(json.get("code").textValue()).isEqualTo(ErrorCodes.TASK_FINALIZED);
        assertThat(json.get("args").get("definitionCode").textValue()).isEqualTo("ORDER");
        assertThat(json.has("data")).isFalse();
    }

    @Test
    void errorWithoutOptionalFieldsSerializesSuccessAndMessage() throws Exception {
        ApiResponse<Object> response = ApiResponse.error("bad request");

        String raw = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(response);
        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(raw);

        assertThat(raw).containsOnlyOnce("\"success\"");
        assertThat(raw).containsOnlyOnce("\"message\"");
        assertThat(raw).doesNotContain("\"code\"", "\"args\"", "\"data\"");
        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder("success", "message");
        assertThat(json.get("success").booleanValue()).isFalse();
        assertThat(json.get("message").textValue()).isEqualTo("bad request");
    }
}
