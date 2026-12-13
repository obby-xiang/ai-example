package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.common.GraphemeText;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型投影构建：稳定 system + 业务现场（含 pendingCard 状态文本）+ 最近轮次。
 * 不摘要、不发模型调用、不读取全历史。
 */
public class ProjectionBuilder {

    /**
     * 工具结果预览上限（字符）。与 03 的 C_tool_max=min(8KiB,2048 tokens) 同量级，
     * 只用于更早轮的展示预览，不改变最近/待决轮的原文。
     */
    static final int TOOL_PREVIEW_MAX_CHARS = 2048;

    public ModelProjection build(ProjectionInput input) {
        List<ProjectionMessage> messages = new ArrayList<>();
        String business = businessText(input);
        String systemContent = StringUtils.isBlank(input.systemRules()) ? business
                : StringUtils.isBlank(business) ? input.systemRules()
                : input.systemRules() + "\n" + business;
        messages.add(new ProjectionMessage("system", systemContent));
        List<TurnFact> turns = new ArrayList<>(input.recentTurns());
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        String latestTurnId = turns.isEmpty() ? null
                : turns.get(turns.size() - 1).turnId();
        long protectedFrom = Long.MAX_VALUE;
        for (TurnFact turn : turns) {
            if (input.pendingTurnIds().contains(turn.turnId())) {
                protectedFrom = Math.min(protectedFrom, turn.turnSeq());
            }
        }
        for (TurnFact turn : turns) {
            List<MessageFact> turnMessages = new ArrayList<>(turn.messages());
            turnMessages.sort(Comparator.comparingLong(MessageFact::messageSeq));
            Set<String> completedCalls = completedToolCallIds(turnMessages);
            for (MessageFact message : turnMessages) {
                StringBuilder text = new StringBuilder();
                boolean metadataPlaced = false;
                List<PartFact> parts = new ArrayList<>(message.parts());
                parts.sort(Comparator.comparingInt(PartFact::partSeq));
                for (PartFact part : parts) {
                    if ("text".equals(part.kind()) && part.payload() != null) {
                        text.append(part.payload());
                    } else if ("tool_call".equals(part.kind())
                            && completedCalls.contains(part.partId())) {
                        messages.add(new ProjectionMessage("assistant", text.toString(), null,
                                List.of(toolCall(part)), message.metadata()));
                        metadataPlaced = true;
                        text.setLength(0);
                    } else if ("tool_result".equals(part.kind())) {
                        flushText(messages, message, text, metadataPlaced);
                        messages.add(new ProjectionMessage("tool",
                                toolResultContent(input, turn, latestTurnId, protectedFrom, part),
                                part.partId()));
                    }
                }
                flushText(messages, message, text, metadataPlaced);
            }
        }
        return new ModelProjection(input.systemRules(), messages, input.tools());
    }

    /**
     * 正文非空时按原顺序落位；正文为空但 assistant 带真实 metadata（reasoning/stopped/errorCode 等）时
     * 也要保留一条投影消息，否则“只输出思考后失败/取消”的轮次丢 reasoning；两者都空才跳过。
     * metadata 已随 tool_call 消息落盘时不再重复生成。
     */
    private static void flushText(List<ProjectionMessage> messages, MessageFact message, StringBuilder text,
                                  boolean metadataPlaced) {
        boolean hasText = StringUtils.isNotBlank(text);
        boolean metadataOnly = !hasText && !metadataPlaced && "assistant".equals(message.role())
                && hasMeaningfulMetadata(message.metadata());
        if (hasText || metadataOnly) {
            messages.add(new ProjectionMessage(message.role(), text.toString(), null,
                    List.of(), metadataPlaced ? Map.of() : message.metadata()));
            text.setLength(0);
        }
    }

    /**
     * 除 Spring AI 自动写入的 {@code messageType} 外还有协议 metadata。
     */
    private static boolean hasMeaningfulMetadata(Map<String, Object> metadata) {
        return metadata != null && metadata.keySet().stream()
                .anyMatch(key -> !org.springframework.ai.chat.messages.AbstractMessage.MESSAGE_TYPE.equals(key));
    }

    private static Set<String> completedToolCallIds(List<MessageFact> messages) {
        Set<String> results = new HashSet<>();
        for (MessageFact message : messages) {
            for (PartFact part : message.parts()) {
                if ("tool_result".equals(part.kind())) {
                    results.add(part.partId());
                }
            }
        }
        return results;
    }

    private static ProjectionToolCall toolCall(PartFact part) {
        String payload = StringUtils.defaultString(part.payload());
        int separator = payload.indexOf('\u0000');
        if (separator < 0) {
            return new ProjectionToolCall(part.partId(), "tool", payload);
        }
        return new ProjectionToolCall(part.partId(), payload.substring(0, separator),
                payload.substring(separator + 1));
    }

    private static String businessText(ProjectionInput input) {
        StringBuilder business = new StringBuilder();
        if (input.taskView() != null) {
            business.append(input.taskView());
        }
        for (PendingCard card : input.pendingCards()) {
            if (business.length() > 0) {
                business.append('\n');
            }
            business.append("[pending] ").append(card.id()).append('|')
                    .append(card.type()).append('|').append(card.status().name());
        }
        return business.toString();
    }

    private static String toolResultContent(ProjectionInput input, TurnFact turn, String latestTurnId,
                                            long protectedFrom, PartFact part) {
        boolean protectedTurn = turn.turnId().equals(latestTurnId) || turn.turnSeq() >= protectedFrom;
        ToolResultView view = findView(input, turn.turnId(), part.partId());
        if (protectedTurn) {
            if (view != null && StringUtils.isNotBlank(view.fullText())) {
                return view.fullText();
            }
            return StringUtils.defaultString(part.payload());
        }
        if (view != null && StringUtils.isNotBlank(view.summaryText())) {
            return view.summaryText();
        }
        String text = StringUtils.defaultString(part.payload());
        if (text.length() <= TOOL_PREVIEW_MAX_CHARS) {
            return text;
        }
        int boundary = GraphemeText.precedingBoundary(text, TOOL_PREVIEW_MAX_CHARS - 3);
        return text.substring(0, boundary) + "...";
    }

    private static ToolResultView findView(ProjectionInput input, String turnId, String toolCallId) {
        for (ToolResultView view : input.toolResults()) {
            if (toolCallId.equals(view.toolCallId()) && turnId.equals(view.turnId())) {
                return view;
            }
        }
        return null;
    }
}
