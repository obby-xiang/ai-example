package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 前端工具结果文本是模型协议原文：REST 反序列化不得 trim，也不得把空串转成 null。
 */
class FrontendToolResultProtocolTest {

    @Test
    void resultTextKeepsLeadingTrailingWhitespaceAndEmptyString() throws Exception {
        FrontendToolResultRequest request = AiJsonUtils.OBJECT_MAPPER.readValue(
                "{\"runId\":\"r-1\",\"toolCallId\":\"c-1\",\"result\":\"  keep\\n\"}",
                FrontendToolResultRequest.class);
        assertThat(request.result()).isEqualTo("  keep\n");

        FrontendToolResultRequest empty = AiJsonUtils.OBJECT_MAPPER.readValue(
                "{\"runId\":\"r-1\",\"toolCallId\":\"c-1\",\"result\":\"\"}",
                FrontendToolResultRequest.class);
        assertThat(empty.result()).as("空串不得被转成 null").isEmpty();
    }
}
