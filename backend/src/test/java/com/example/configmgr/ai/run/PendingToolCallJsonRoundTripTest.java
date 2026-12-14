package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PendingToolCallJsonRoundTripTest {

    @Test
    void resultTruncatedRoundTrips() throws Exception {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setName("list_tasks");
        pending.setResultText("完整结果");
        pending.setResultTruncated(true);
        pending.setCardId("tool:call-1");
        pending.setCardVersion(3);

        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);
        PendingToolCall restored = AiJsonUtils.OBJECT_MAPPER.readValue(json, PendingToolCall.class);

        assertThat(restored.isResultTruncated()).isTrue();
        assertThat(restored.getResultText()).isEqualTo("完整结果");
        assertThat(restored.getCardId()).isEqualTo("tool:call-1");
        assertThat(restored.getCardVersion()).isEqualTo(3);
    }
}
