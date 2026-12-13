package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.history.SyntheticMessages;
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
                List<PartFact> parts = StringUtils.isNotBlank(message.getText())
                        ? List.of(new PartFact(turnId + ":p" + messageSeq, 1, "text", message.getText()))
                        : List.of();
                facts.add(new MessageFact(turnId + ":m" + messageSeq, messageSeq,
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
                .anyMatch(key -> !org.springframework.ai.chat.messages.AbstractMessage.MESSAGE_TYPE.equals(key));
    }

    private int adaptAssistant(String turnId, AssistantMessage assistant,
                               Map<String, ToolResponseMessage.ToolResponse> responses,
                               List<String> unresolved, List<MessageFact> facts, int messageSeq) {
        String text = assistant.getText();
        Map<String, Object> metadata = assistant.getMetadata();
        boolean metadataPlaced = false;
        boolean textPlaced = false;
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            messageSeq++;
            List<PartFact> parts = new ArrayList<>();
            if (!textPlaced && StringUtils.isNotBlank(text)) {
                parts.add(new PartFact(turnId + ":p" + messageSeq, 1, "text", text));
                textPlaced = true;
            }
            parts.add(new PartFact(call.id(), parts.size() + 1, "tool_call",
                    StringUtils.defaultString(call.name()) + "\u0000" + StringUtils.defaultString(call.arguments())));
            facts.add(new MessageFact(turnId + ":m" + messageSeq, messageSeq, "assistant",
                    "FINAL", parts, metadataPlaced ? Map.of() : metadata));
            metadataPlaced = true;
            ToolResponseMessage.ToolResponse response = responses.get(call.id());
            if (response == null) {
                unresolved.add(call.id());
                continue;
            }
            facts.add(new MessageFact(turnId + ":m" + messageSeq + ":r", messageSeq,
                    "tool", "FINAL",
                    List.of(new PartFact(response.id(), 1, "tool_result",
                            StringUtils.defaultString(response.responseData())))));
        }
        return messageSeq;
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
