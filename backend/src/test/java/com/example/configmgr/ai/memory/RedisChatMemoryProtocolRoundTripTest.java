package com.example.configmgr.ai.memory;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模型记忆经 {@link RedisChatMemoryRepository} 的单条往返：仓储本身不做转换，协议保真由 codec 决定。
 */
class RedisChatMemoryProtocolRoundTripTest {

    private final FakeMemoryRedis fake = new FakeMemoryRedis();

    private final RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis,
            new MessageJsonCodec(), Duration.ofHours(6));

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void bindIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void releaseIdentity() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void singleMessageKeepsNullContentAndNumericMetadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoningContent", "  思考  ");
        metadata.put("big", 9007199254740993L);
        AssistantMessage message = AssistantMessage.builder()
                .content(null)
                .properties(metadata)
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "tool-1", "{}")))
                .build();

        this.repository.saveAll("conversation-protocol", List.of(message));
        List<Message> restored = this.repository.findByConversationId("conversation-protocol");

        assertThat(restored).hasSize(1);
        Message first = restored.getFirst();
        assertThat(first).isInstanceOf(AssistantMessage.class);
        assertThat(first.getText()).isNull();
        assertThat(first.getMetadata()).containsEntry("reasoningContent", "  思考  ");
        assertThat(first.getMetadata().get("big")).isInstanceOf(Long.class).isEqualTo(9007199254740993L);
        AssistantMessage.ToolCall call = ((AssistantMessage) first).getToolCalls().getFirst();
        assertThat(call.id()).isEqualTo("call-1");
        assertThat(call.name()).isEqualTo("tool-1");
        assertThat(call.arguments()).isEqualTo("{}");
    }
}
