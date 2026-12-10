package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PendingToolCall 的持久化 JSON 必须只含真实字段：派生事实（如 {@code isClaimed()}）不得进入 wire，
 * 否则写入方与严格读取方（同一 mapper，FAIL_ON_UNKNOWN_PROPERTIES 开启）不对称。
 */
class PendingToolCallJsonRoundTripTest {

    @Test
    void claimEvidenceRoundTripOmitsDerivedClaimed() throws Exception {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-claim-1");
        pending.setName("start_export");
        pending.setType("function");
        pending.setArguments("{\"definitionCodes\":[\"MERP_HTAX_SS_030\"]}");
        pending.setStatus(PendingToolCall.PENDING);
        pending.setClaimedAtMs(1_700_000_000_123L);
        pending.setClaimedEpoch(2L);
        pending.setClaimantId("tab-owner");
        pending.setExecutedBy("instance-1");
        pending.setExecuted(false);

        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);

        assertThat(json).as("派生 getter 不得序列化为持久化字段").doesNotContain("\"claimed\":");
        assertThat(json).as("真实认领字段必须保留").contains("\"claimedAtMs\"").contains("\"claimedEpoch\"")
                .contains("\"claimantId\"").contains("\"executedBy\"");

        PendingToolCall restored = AiJsonUtils.OBJECT_MAPPER.readValue(json, PendingToolCall.class);

        assertThat(restored.getToolCallId()).isEqualTo("call-claim-1");
        assertThat(restored.getName()).isEqualTo("start_export");
        assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(restored.getClaimedAtMs()).isEqualTo(1_700_000_000_123L);
        assertThat(restored.getClaimedEpoch()).isEqualTo(2L);
        assertThat(restored.getClaimantId()).isEqualTo("tab-owner");
        assertThat(restored.getExecutedBy()).isEqualTo("instance-1");
        assertThat(restored.isClaimed()).isTrue();
    }
}
