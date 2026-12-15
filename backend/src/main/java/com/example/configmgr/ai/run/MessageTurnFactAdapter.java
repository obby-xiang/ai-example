package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.history.SyntheticMessages;
import com.example.configmgr.common.AiStateUnavailableException;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Spring AI 消息历史到 B1 {@link TurnFact} 的唯一转换口。
 *
 * <p>每个逻辑轮只转换一次；多工具按 {@code toolCallId} 展开为
 * {@code assistant(tool_call) → tool(tool_result)} 相邻对，满足 B1 的相邻配对契约。
 * 没有结果的调用不伪造结果：保留未配对 tool_call，由调用方写 PENDING pendingCard，
 * 并把轮次状态降为 {@code SUSPENDED}。
 *
 * <p>
 * assistant 的 metadata（reasoning 全文、stopped、errorCode 等）原样写入 {@link MessageFact#metadata()}：
 * 不筛选、不改写、不做字符串化；一个 assistant 被拆成多个 tool_call 消息时，metadata 只随第一条落盘。
 */
public class MessageTurnFactAdapter {

    public static final String TOOL_CALL_ID_KEY = "toolCallId";

    /**
     * 服务端统一消息身份：live、B1 与终态回退共用同一分配规则。
     */
    public static String messageId(String turnId, int messageSeq) {
        return StringUtils.join(turnId, ":m", messageSeq);
    }

    public static String resultMessageId(String assistantMessageId) {
        return StringUtils.join(assistantMessageId, ":r");
    }

    public static String textPartId(String messageId) {
        return StringUtils.join(messageId, ":text");
    }

    public static String reasoningPartId(String messageId) {
        return StringUtils.join(messageId, ":reasoning");
    }

    public static String toolPartId(String messageId, int toolSeq) {
        return StringUtils.join(messageId, ":tool:", toolSeq);
    }

    /**
     * 从历史尾部截取当前轮：定位最后一个文本等于 requestText 的非 synthetic UserMessage，
     * 返回其后的子列表；找不到时回退原历史（首轮/无 requestText）。
     */
    public static List<Message> currentTurn(List<Message> history, String requestText) {
        if (history == null || StringUtils.isBlank(requestText)) {
            return history == null ? List.of() : history;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            Message message = history.get(i);
            if (message.getMessageType() == MessageType.USER
                    && !SyntheticMessages.isSynthetic(message)
                    && StringUtils.equals(message.getText(), requestText)) {
                return new ArrayList<>(history.subList(i, history.size()));
            }
        }
        return history;
    }

    public AdaptedTurn adapt(String turnId, long epoch, String clientRequestId, String status,
                             Instant startedAt, List<Message> history) {
        List<MessageFact> facts = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        Map<String, ToolResponseMessage.ToolResponse> responses = responsesById(history);
        int messageSeq = 0;
        for (Message message : history) {
            if (message.getMessageType() == MessageType.SYSTEM
                    || message.getMessageType() == MessageType.TOOL) {
                continue;
            }
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                messageSeq = adaptAssistant(turnId, assistant, responses, unresolved, facts, messageSeq);
                continue;
            }
            if (StringUtils.isNotBlank(message.getText())
                    || message instanceof AssistantMessage && hasStoredMetadata(message)) {
                messageSeq++;
                String currentMessageId = messageId(turnId, messageSeq);
                List<PartFact> parts = StringUtils.isNotBlank(message.getText())
                        ? List.of(new PartFact(textPartId(currentMessageId), 1, "text", message.getText()))
                        : List.of();
                facts.add(new MessageFact(currentMessageId, messageSeq,
                        roleOf(message), "FINAL", parts, assistantMetadata(message)));
            }
        }
        String effectiveStatus = unresolved.isEmpty() ? status : "SUSPENDED";
        return new AdaptedTurn(new TurnFact(turnId, 0L, epoch, clientRequestId, startedAt,
                effectiveStatus, facts), List.copyOf(unresolved));
    }

    /**
     * 除 {@code messageType} 外还有真实协议 metadata（reasoning/stopped/errorCode 等）：
     * 空正文的失败 assistant 靠这些事实保留本轮结局。
     */
    private static boolean hasStoredMetadata(Message message) {
        return message.getMetadata().keySet().stream()
                .anyMatch(key -> !org.springframework.ai.chat.messages.AbstractMessage.MESSAGE_TYPE.equals(key)
                        && !TOOL_CALL_ID_KEY.equals(key));
    }

    private static String existingToolCallId(Map<String, Object> metadata) {
        if (metadata == null || !metadata.containsKey(TOOL_CALL_ID_KEY)) {
            return null;
        }
        Object value = metadata.get(TOOL_CALL_ID_KEY);
        if (value instanceof String text && StringUtils.isNotBlank(text)) {
            return text;
        }
        throw new AiStateUnavailableException("canonical tool_call model toolCallId is blank or invalid");
    }

    private static String requireModelToolCallId(String value, String context) {
        if (StringUtils.isBlank(value)) {
            throw new AiStateUnavailableException("canonical " + context + " missing model toolCallId");
        }
        return value;
    }

    private int adaptAssistant(String turnId, AssistantMessage assistant,
                               Map<String, ToolResponseMessage.ToolResponse> responses,
                               List<String> unresolved, List<MessageFact> facts, int messageSeq) {
        String text = assistant.getText();
        Map<String, Object> metadata = assistant.getMetadata();
        String existingModelId = existingToolCallId(metadata);
        requireSingleCallForExistingModelId(existingModelId, assistant);
        boolean metadataPlaced = false;
        boolean textPlaced = false;
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            messageSeq++;
            String currentMessageId = messageId(turnId, messageSeq);
            String modelCallId = requireModelToolCallId(
                    existingModelId != null ? existingModelId : call.id(), "tool_call");
            String generatedToolPartId = toolPartId(currentMessageId, 1);
            boolean includeText = !textPlaced && StringUtils.isNotBlank(text);
            List<PartFact> parts = assistantCallParts(currentMessageId, call, text, includeText,
                    generatedToolPartId);
            textPlaced = textPlaced || includeText;
            facts.add(new MessageFact(currentMessageId, messageSeq, "assistant", "FINAL", parts,
                    assistantCallMetadata(metadata, metadataPlaced, modelCallId)));
            metadataPlaced = true;
            ToolResponseMessage.ToolResponse response = findToolResponse(responses, call.id(), modelCallId);
            if (response == null) {
                unresolved.add(modelCallId);
                continue;
            }
            facts.add(adaptedToolResult(currentMessageId, messageSeq, generatedToolPartId, modelCallId,
                    response));
        }
        return messageSeq;
    }

    private static void requireSingleCallForExistingModelId(String existingModelId, AssistantMessage assistant) {
        if (existingModelId != null && assistant.getToolCalls().size() != 1) {
            throw new AiStateUnavailableException(
                    "canonical tool_call message must contain exactly one toolCallId");
        }
    }

    private static List<PartFact> assistantCallParts(String currentMessageId, AssistantMessage.ToolCall call,
                                                     String text, boolean includeText,
                                                     String generatedToolPartId) {
        List<PartFact> parts = new ArrayList<>();
        if (includeText) {
            parts.add(new PartFact(textPartId(currentMessageId), 1, "text", text));
        }
        parts.add(new PartFact(generatedToolPartId, parts.size() + 1, "tool_call",
                StringUtils.join(StringUtils.defaultString(call.name()), '\u0000',
                        StringUtils.defaultString(call.arguments()))));
        return parts;
    }

    private static Map<String, Object> assistantCallMetadata(Map<String, Object> metadata,
                                                             boolean metadataPlaced, String modelCallId) {
        Map<String, Object> messageMetadata = metadataPlaced ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
        messageMetadata.put(TOOL_CALL_ID_KEY, modelCallId);
        return messageMetadata;
    }

    private static ToolResponseMessage.ToolResponse findToolResponse(
            Map<String, ToolResponseMessage.ToolResponse> responses, String callId, String modelCallId) {
        ToolResponseMessage.ToolResponse response = responses.get(callId);
        if (response == null && !Objects.equals(callId, modelCallId)) {
            response = responses.get(modelCallId);
        }
        return response;
    }

    private static MessageFact adaptedToolResult(String currentMessageId, long messageSeq,
                                                 String generatedToolPartId, String modelCallId,
                                                 ToolResponseMessage.ToolResponse response) {
        String resultModelId = requireModelToolCallId(response.id(), "tool_result");
        if (!Objects.equals(resultModelId, modelCallId)) {
            throw new AiStateUnavailableException(
                    "canonical tool_call/tool_result toolCallId mismatch call=" + modelCallId
                            + " result=" + resultModelId);
        }
        Map<String, Object> resultMetadata = new LinkedHashMap<>();
        resultMetadata.put(TOOL_CALL_ID_KEY, resultModelId);
        return new MessageFact(resultMessageId(currentMessageId), messageSeq,
                "tool", "FINAL",
                List.of(new PartFact(generatedToolPartId, 1, "tool_result",
                        StringUtils.defaultString(response.responseData()))),
                resultMetadata);
    }

    private static Map<String, Object> assistantMetadata(Message message) {
        return message instanceof AssistantMessage assistant ? assistant.getMetadata() : Map.of();
    }

    private static Map<String, ToolResponseMessage.ToolResponse> responsesById(List<Message> history) {
        Map<String, ToolResponseMessage.ToolResponse> responses = new LinkedHashMap<>();
        for (Message message : history) {
            if (message instanceof ToolResponseMessage toolMessage) {
                for (ToolResponseMessage.ToolResponse response : toolMessage.getResponses()) {
                    responses.putIfAbsent(response.id(), response);
                }
            }
        }
        return responses;
    }

    private static String roleOf(Message message) {
        return switch (message.getMessageType()) {
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case TOOL -> "tool";
            default -> "user";
        };
    }

    /**
     * 转换结果：待写入的轮次事实与未决 toolCallId（调用方据此写 PENDING pendingCard）。
     */
    public record AdaptedTurn(TurnFact turn, List<String> unresolvedToolCallIds) {

        public AdaptedTurn {
            unresolvedToolCallIds = unresolvedToolCallIds == null ? List.of()
                    : List.copyOf(unresolvedToolCallIds);
        }
    }
}
