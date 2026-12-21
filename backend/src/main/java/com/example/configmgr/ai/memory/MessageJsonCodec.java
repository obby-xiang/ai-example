package com.example.configmgr.ai.memory;

import com.example.configmgr.ai.config.ProtocolJson;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * {@link Message} 与 JSON 的互转（Redis LIST 的元素格式）。
 *
 * <p>
 * 覆盖 Spring AI 1.1.7 在 {@code OpenAiChatModel.createRequest} 中真正回放到请求体的字段：
 * {@code messageType}、{@code text}、{@code AssistantMessage.toolCalls}、
 * {@code ToolResponseMessage.toolResponses}，外加 {@code metadata}（元数据不进入请求体，
 * 但 {@code reasoningContent} 等模型侧信息存在其中，一并保真以避免信息丢失）。
 *
 * <p>
 * 时间戳存于 metadata 的 {@value #FIELD_TIMESTAMP} 键（ISO-8601），不另存顶层副本；反序列化只读
 * metadata，因此序列化结果对同一消息是幂等的。
 */
@Slf4j
public final class MessageJsonCodec {

    /**
     * 时间戳键名，置于 metadata 中。
     */
    public static final String FIELD_TIMESTAMP = "timestamp";


    public MessageJsonCodec() {
    }

    public List<String> serializeAll(List<Message> messages) {
        List<String> out = new ArrayList<>(messages.size());
        for (Message message : messages) {
            out.add(serialize(message));
        }
        return out;
    }

    public List<Message> deserializeAll(List<String> rawMessages) {
        List<Message> out = new ArrayList<>(rawMessages.size());
        for (int index = 0; index < rawMessages.size(); index++) {
            String raw = rawMessages.get(index);
            if (StringUtils.isBlank(raw)) {
                log.warn("skipping blank stored chat message entry index={}", index);
                continue;
            }
            out.add(deserialize(raw));
        }
        return out;
    }

    public String serialize(Message message) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (message.getMetadata() != null) {
            metadata.putAll(message.getMetadata());
        }
        String timestamp = metadata.get(FIELD_TIMESTAMP) instanceof String existing ? existing
                : Instant.now().toString();
        metadata.put(FIELD_TIMESTAMP, timestamp);

        ObjectNode node = toNode(message, metadata);
        return write(node, message);
    }

    /**
     * 与 {@link #serialize} 结构相同，但去掉时间戳，用于"往返是否保真"的逐字段比较。
     *
     * <p>
     * 时间戳必须排除：{@link #serialize} 不修改入参消息，因此对同一个内存对象重复序列化会生成新的
     * 时间戳；而 Redis 中存下的副本会携带首次写入时的时间戳。生产路径上时间戳是按消息固定的
     * （旧消息读回后原样回写），只有"对未落库的内存对象再序列化一次"才会出现这种差异。
     */
    public String canonicalJson(Message message) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (message.getMetadata() != null) {
            metadata.putAll(message.getMetadata());
        }
        metadata.remove(FIELD_TIMESTAMP);
        ObjectNode node = toNode(message, metadata);
        return write(node, message);
    }

    private ObjectNode toNode(Message message, Map<String, Object> metadata) {
        ObjectNode node = ProtocolJson.newObjectNode();
        node.put("type", message.getMessageType().name());
        node.put("content", message.getText());
        try {
            node.set("metadata", ProtocolJson.treeOf(metadata));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize metadata of message type " + message.getMessageType(), ex);
        }

        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
            ArrayNode toolCalls = node.putArray("toolCalls");
            for (AssistantMessage.ToolCall toolCall : assistant.getToolCalls()) {
                ObjectNode item = toolCalls.addObject();
                item.put("id", toolCall.id());
                item.put("type", toolCall.type());
                item.put("name", toolCall.name());
                item.put("arguments", toolCall.arguments());
            }
        }

        if (message instanceof ToolResponseMessage toolResponse) {
            ArrayNode responses = node.putArray("toolResponses");
            for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                ObjectNode item = responses.addObject();
                item.put("id", response.id());
                item.put("name", response.name());
                item.put("responseData", response.responseData());
            }
        }
        return node;
    }

    private String write(ObjectNode node, Message message) {
        try {
            return ProtocolJson.write(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize message of type " + message.getMessageType(), ex);
        }
    }

    public Message deserialize(String json) {
        JsonNode node;
        try {
            node = ProtocolJson.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot parse stored chat message: " + json, ex);
        }

        MessageType type = MessageType.valueOf(node.path("type").asText());
        String content = nullableText(node, "content");
        Map<String, Object> metadata = readMetadata(node);
        String textContent = StringUtils.defaultString(content);

        return switch (type) {
            case SYSTEM -> SystemMessage.builder().text(textContent).metadata(metadata).build();
            case USER -> UserMessage.builder().text(textContent).metadata(metadata).build();
            case ASSISTANT -> AssistantMessage.builder()
                    .content(content)
                    .properties(metadata)
                    .toolCalls(readToolCalls(node))
                    .build();
            case TOOL -> ToolResponseMessage.builder().responses(readToolResponses(node)).metadata(metadata).build();
        };
    }

    private static Map<String, Object> readMetadata(JsonNode node) {
        JsonNode metadata = node.get("metadata");
        if (metadata == null || metadata.isNull()) {
            return Map.of();
        }
        try {
            return ProtocolJson.toMap(metadata);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot parse stored chat message metadata", ex);
        }
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private List<AssistantMessage.ToolCall> readToolCalls(JsonNode node) {
        JsonNode calls = node.get("toolCalls");
        if (calls == null || calls.isNull()) {
            return List.of();
        }
        if (!calls.isArray()) {
            throw new IllegalStateException("Stored chat message toolCalls is not a JSON array");
        }
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>(calls.size());
        for (JsonNode item : calls) {
            if (!item.isObject()) {
                throw new IllegalStateException("Stored chat message toolCalls element is not a JSON object");
            }
            toolCalls.add(new AssistantMessage.ToolCall(requiredToolText(item, "id", "tool call"),
                    requiredToolText(item, "type", "tool call"), requiredToolText(item, "name", "tool call"),
                    requiredToolText(item, "arguments", "tool call")));
        }
        return toolCalls;
    }

    private List<ToolResponseMessage.ToolResponse> readToolResponses(JsonNode node) {
        JsonNode responsesNode = node.get("toolResponses");
        if (responsesNode == null || responsesNode.isNull()) {
            return List.of();
        }
        if (!responsesNode.isArray()) {
            throw new IllegalStateException("Stored chat message toolResponses is not a JSON array");
        }
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(responsesNode.size());
        for (JsonNode item : responsesNode) {
            if (!item.isObject()) {
                throw new IllegalStateException("Stored chat message toolResponses element is not a JSON object");
            }
            responses.add(new ToolResponseMessage.ToolResponse(requiredToolText(item, "id", "tool response"),
                    optionalToolText(item, "name", "tool response"),
                    requiredToolRawText(item, "responseData", "tool response")));
        }
        return responses;
    }

    /**
     * 工具载体必填字段：id/name/type/arguments/responseData 必须是 JSON 字符串且非空白。
     *
     * <p>
     * 这些字段是 Spring AI 组装模型请求时的必需载体（{@code OpenAiChatModel} 对
     * {@code ToolResponse.id} 还有显式断言）；codec 在这里提前失败，避免把非法载体拖到模型请求边界。
     * 校验不 trim、不改写原值。
     */
    private static String requiredToolText(JsonNode item, String field, String kind) {
        String text = toolText(item, field, kind);
        if (text == null || StringUtils.isBlank(text)) {
            throw new IllegalStateException("Stored " + kind + " field '" + field + "' is missing or blank");
        }
        return text;
    }

    /**
     * 必填但允许空串的工具文本：tool 消息的 content 可以是空串，但不能缺失/null/非字符串。
     */
    private static String requiredToolRawText(JsonNode item, String field, String kind) {
        String text = toolText(item, field, kind);
        if (text == null) {
            throw new IllegalStateException("Stored " + kind + " field '" + field + "' is missing or null");
        }
        return text;
    }

    /**
     * 可选工具字段：只允许缺失/null 或 JSON 字符串；OpenAI 的 tool 消息 {@code name} 是可选字段。
     */
    private static String optionalToolText(JsonNode item, String field, String kind) {
        return toolText(item, field, kind);
    }

    private static String toolText(JsonNode item, String field, String kind) {
        JsonNode value = item.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalStateException("Stored " + kind + " field '" + field + "' is not a JSON string");
        }
        return value.asText();
    }

}
