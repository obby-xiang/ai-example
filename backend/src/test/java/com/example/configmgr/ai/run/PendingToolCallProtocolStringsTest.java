package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PendingToolCall 的协议字符串字段：快照/pending HASH 共用的 AiJson 读写不得 trim
 * arguments/resultText 的首尾空白。
 */
class PendingToolCallProtocolStringsTest {

    @Test
    void argumentsAndResultTextKeepLeadingAndTrailingWhitespace() throws Exception {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setName("tool-1");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("  {\"taskId\":\"1\"}  ");
        pending.setResultText("  result  ");

        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);
        PendingToolCall restored = AiJsonUtils.OBJECT_MAPPER.readValue(json, PendingToolCall.class);

        assertThat(restored.getArguments()).isEqualTo("  {\"taskId\":\"1\"}  ");
        assertThat(restored.getResultText()).isEqualTo("  result  ");
    }
}
