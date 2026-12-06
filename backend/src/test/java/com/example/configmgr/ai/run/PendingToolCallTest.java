package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class PendingToolCallTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Test
    void rejectedStatusMapsToRejectedCode() {
        PendingToolCall call = new PendingToolCall();
        call.setStatus(PendingToolCall.REJECTED);
        call.setOutcome(ToolOutcome.REJECTED.wire());
        call.setResultText("用户拒绝了该操作，工具未执行。");

        assertThat(call.effectiveCode()).isEqualTo(ToolOutcome.CODE_REJECTED);
    }

    @Test
    void legacyDraftDefCodeIsIgnoredAndHasNoAccessors() throws Exception {
        String legacy = "{\"draftRunId\":\"run-1\",\"draftTaskId\":\"42\",\"draftDefCode\":\"CURRENCY\"}";

        // 当前 mapper 配置 FAIL_ON_UNKNOWN_PROPERTIES=false：未知的旧字段被忽略，不会被采纳。
        PendingToolCall call = this.mapper.readValue(legacy, PendingToolCall.class);
        assertThat(call.asMap()).doesNotContainKey("draftDefCode");
        assertThat(Arrays.stream(PendingToolCall.class.getMethods()).map(Method::getName))
                .doesNotContain("getDraftDefCode", "setDraftDefCode");
    }
}
