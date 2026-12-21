package com.example.configmgr.ai.memory;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型记忆消息的协议保真：合法字符串原样保留（不 trim）；content 的 null/空串、metadata 的数值/null、
 * reasoningContent 的缺失/null/空串/空白不被展示规则改写；工具载体的必填字段 null/空白、非数组容器、
 * 数组内非对象元素会显式失败。
 */
class MessageJsonCodecProtocolTest {

    private final MessageJsonCodec codec = new MessageJsonCodec();

    @Test
    void assistantNullContentStaysNullAndEmptyContentStaysEmpty() {
        AssistantMessage nullContent = AssistantMessage.builder()
                .content(null)
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "t", "{}")))
                .build();
        String nullJson = this.codec.serialize(nullContent);
        assertThat(nullJson).contains("\"content\":null");
        Message restoredNull = this.codec.deserialize(nullJson);
        assertThat(restoredNull.getText()).as("assistant 的 null content 必须保持 null").isNull();

        AssistantMessage emptyContent = AssistantMessage.builder().content("").build();
        Message restoredEmpty = this.codec.deserialize(this.codec.serialize(emptyContent));
        assertThat(restoredEmpty.getText()).as("空串不得被转成 null").isEmpty();
    }

    @Test
    void metadataNumbersAndNullValuesKeepProtocolTypes() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("big", 9007199254740993L);
        metadata.put("count", 7);
        metadata.put("ratio", 1.5d);
        metadata.put("reasoningContent", null);
        AssistantMessage message = AssistantMessage.builder().content("x").properties(metadata).build();

        Map<String, Object> restored = this.codec.deserialize(this.codec.serialize(message)).getMetadata();

        assertThat(restored.get("big")).as("Long 必须是数值").isInstanceOf(Long.class)
                .isEqualTo(9007199254740993L);
        assertThat(restored.get("count")).isInstanceOf(Integer.class).isEqualTo(7);
        assertThat(restored.get("ratio")).isInstanceOf(Double.class).isEqualTo(1.5d);
        assertThat(restored).as("显式 null metadata 值必须保留").containsKey("reasoningContent");
        assertThat(restored.get("reasoningContent")).isNull();

        AssistantMessage stamped = ReasoningOrigin.stamp(
                AssistantMessage.builder().content("x").build(), 9007199254740993L, "protocol-model");
        AssistantMessage restoredStamped = (AssistantMessage) this.codec.deserialize(
                this.codec.serialize(stamped));
        assertThat(ReasoningOrigin.fromMetadata(restoredStamped.getMetadata()))
                .isEqualTo(new ReasoningOrigin(9007199254740993L, "protocol-model"));
        assertThat(ReasoningOrigin.isReplayAllowed(restoredStamped.getMetadata(),
                9007199254740993L, "protocol-model")).isTrue();
    }

    @Test
    void toolCarrierDecodeFailuresAreExplicit() {
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":[{\"id\":null,\"type\":null,\"name\":null,\"arguments\":null}]}"))
                .as("不接受全 null 工具调用").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":[{\"id\":null,\"type\":\"function\",\"name\":\"t\",\"arguments\":\"{}\"}]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("id");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":[{\"id\":\"c1\",\"type\":\"function\",\"name\":null,\"arguments\":\"{}\"}]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("name");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":[{\"id\":\"c1\",\"type\":null,\"name\":\"t\",\"arguments\":\"{}\"}]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("type");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":[{\"id\":\"c1\",\"type\":\"function\",\"name\":\"t\",\"arguments\":null}]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("arguments");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":[1]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("element");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":null,\"toolCalls\":{}}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("array");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"TOOL\",\"content\":\"\",\"toolResponses\":[{\"id\":null,\"name\":\"t\",\"responseData\":\"ok\"}]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("id");
        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"TOOL\",\"content\":\"\",\"toolResponses\":[{\"id\":\"c1\",\"name\":\"t\",\"responseData\":null}]}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("responseData");
    }

    @Test
    void toolResponseNullIdFailsBeforeSpringAiRequestBoundaryAndOptionalNameStaysNull() {
        ToolResponseMessage response = (ToolResponseMessage) this.codec.deserialize(
                "{\"type\":\"TOOL\",\"content\":\"\",\"toolResponses\":[{\"id\":\"c1\",\"name\":null,\"responseData\":\"\"}]}");
        ToolResponseMessage.ToolResponse item = response.getResponses().getFirst();
        assertThat(item.id()).as("Spring AI OpenAiChatModel 对 ToolResponse.id 有显式非空断言").isEqualTo("c1");
        assertThat(item.name()).as("OpenAI tool 消息 name 可选，null 合法").isNull();
        assertThat(item.responseData()).isEmpty();

        assertThatThrownBy(() -> this.codec.deserialize(
                "{\"type\":\"TOOL\",\"content\":\"\",\"toolResponses\":[{\"id\":null,\"name\":\"t\",\"responseData\":\"ok\"}]}"))
                .as("非法 id 必须在 codec 提前失败，不能拖到 Spring AI 请求边界")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void toolCollectionsTreatAbsentNullAndEmptyArrayAsNoCalls() {
        assertThat(((AssistantMessage) this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":\"x\"}")).getToolCalls()).isEmpty();
        assertThat(((AssistantMessage) this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":\"x\",\"toolCalls\":null}")).getToolCalls()).isEmpty();
        assertThat(((AssistantMessage) this.codec.deserialize(
                "{\"type\":\"ASSISTANT\",\"content\":\"x\",\"toolCalls\":[]}")).getToolCalls()).isEmpty();
        assertThat(((ToolResponseMessage) this.codec.deserialize(
                "{\"type\":\"TOOL\",\"content\":\"\",\"toolResponses\":null}")).getResponses()).isEmpty();
        assertThat(((ToolResponseMessage) this.codec.deserialize(
                "{\"type\":\"TOOL\",\"content\":\"\",\"toolResponses\":[]}")).getResponses()).isEmpty();
    }

    @Test
    void deserializeAllSkipsNullAndBlankEntriesWhileKeepingValidOrder() {
        String first = this.codec.serialize(AssistantMessage.builder().content("first").build());
        String second = this.codec.serialize(AssistantMessage.builder().content("second").build());

        List<Message> messages = this.codec.deserializeAll(Arrays.asList(first, null, "  ", "", second));

        assertThat(messages).extracting(Message::getText).containsExactly("first", "second");
    }

    @Test
    void deserializeAllKeepsInvalidTypeAndMalformedJsonAsExplicitFailures() {
        String valid = this.codec.serialize(AssistantMessage.builder().content("valid").build());

        assertThatThrownBy(() -> this.codec.deserializeAll(List.of(valid, "{\"type\":\"BOGUS\",\"content\":\"x\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> this.codec.deserializeAll(List.of(valid, "{not-json")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reasoningContentKeepsMissingNullEmptyAndWhitespaceStates() {
        AssistantMessage missing = AssistantMessage.builder().content("x").build();
        String missingJson = this.codec.serialize(missing);
        assertThat(missingJson).doesNotContain("reasoningContent");
        assertThat(this.codec.deserialize(missingJson).getMetadata()).doesNotContainKey("reasoningContent");

        Map<String, Object> nullMetadata = new LinkedHashMap<>();
        nullMetadata.put("reasoningContent", null);
        AssistantMessage nullReasoning = AssistantMessage.builder().content("x").properties(nullMetadata).build();
        String nullJson = this.codec.serialize(nullReasoning);
        assertThat(nullJson).contains("\"reasoningContent\":null");
        Map<String, Object> nullRestored = this.codec.deserialize(nullJson).getMetadata();
        assertThat(nullRestored).containsKey("reasoningContent");
        assertThat(nullRestored.get("reasoningContent")).isNull();

        AssistantMessage emptyReasoning = AssistantMessage.builder().content("x")
                .properties(Map.of("reasoningContent", ""))
                .build();
        assertThat(this.codec.deserialize(this.codec.serialize(emptyReasoning)).getMetadata())
                .containsEntry("reasoningContent", "");

        String whitespace = "  第一段\n第二段  ";
        AssistantMessage whitespaceReasoning = AssistantMessage.builder().content("x")
                .properties(Map.of("reasoningContent", whitespace))
                .build();
        assertThat(this.codec.deserialize(this.codec.serialize(whitespaceReasoning)).getMetadata())
                .containsEntry("reasoningContent", whitespace);
    }
}
