package com.example.configmgr.ai.memory;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 消息 JSON 的时间戳只有一份：metadata 的 {@link MessageJsonCodec#FIELD_TIMESTAMP}，不再有顶层副本。
 */
class MessageJsonCodecTimestampTest {

    private final MessageJsonCodec codec = new MessageJsonCodec();

    @Test
    void timestampIsStoredOnceInMetadata() throws Exception {
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(this.codec.serialize(new UserMessage("hello")));

        assertThat(node.has("timestamp")).isFalse();
        assertThat(node.path("metadata").path(MessageJsonCodec.FIELD_TIMESTAMP).asText()).isNotBlank();
        assertThat(node.path("metadata").has("spikeTimestamp")).isFalse();
    }

    @Test
    void existingTimestampIsReusedAndSurvivesTheRoundTrip() {
        UserMessage message = UserMessage.builder()
                .text("hello")
                .metadata(Map.of(MessageJsonCodec.FIELD_TIMESTAMP, "2026-12-04T01:02:03Z"))
                .build();

        String json = this.codec.serialize(message);

        assertThat(json).contains("\"timestamp\":\"2026-12-04T01:02:03Z\"");
        assertThat(this.codec.deserialize(json).getMetadata())
                .containsEntry(MessageJsonCodec.FIELD_TIMESTAMP, "2026-12-04T01:02:03Z");
    }
}
