package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.context.CompactionPlanner;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.GraphemeText;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 模型投影构建：稳定 system、业务现场（含 pendingCard 状态文本）与 ACTIVE 摘要各自独立成段，
 * 其后加载全量历史轮与当前输入；不摘要、不发模型调用、不直接读取存储。
 */
@Slf4j
public class ProjectionBuilder {

    /**
     * 工具结果预览上限（字符）。与 03 的 C_tool_max=min(8KiB,2048 tokens) 同量级，
     * 只用于更早轮的展示预览，不改变最近/待决轮的原文。
     */
    static final int TOOL_PREVIEW_MAX_CHARS = 2048;

    /**
     * 被 ACTIVE 摘要覆盖的 turn 中，非 reasoning 可选 parts 的占位文本；turn 骨架、metadata/reasoning
     * 与 tool_call/tool_result 配对仍保留。
     */
    static final String COVERED_PLACEHOLDER = "[summary-covered]";

    public ModelProjection build(ProjectionInput input) {
        validateInput(input);
        ProjectionSummary summary = CompactionPlanner.validateActiveSummary(input);
        String integrityError = CompactionPlanner.findIntegrityViolation(input);
        if (integrityError != null) {
            throw new AiStateUnavailableException("projection integrity failed: " + integrityError);
        }
        List<ProjectionMessage> messages = new ArrayList<>();
        appendLeadingSections(input, summary, messages);
        List<TurnFact> turns = sortedTurns(input);
        long protectedFrom = CompactionPlanner.protectedTurnBoundary(turns, input);
        for (TurnFact turn : turns) {
            appendTurn(input, turn, summary, protectedFrom, messages);
        }
        return new ModelProjection(input.systemRules(), messages, input.tools().names());
    }

    private static void appendLeadingSections(ProjectionInput input, ProjectionSummary summary,
                                              List<ProjectionMessage> messages) {
        String business = businessText(input);
        if (StringUtils.isNotBlank(input.systemRules()) || StringUtils.isBlank(business)) {
            messages.add(new ProjectionMessage("system", StringUtils.defaultString(input.systemRules())));
        }
        if (StringUtils.isNotBlank(business)) {
            messages.add(new ProjectionMessage("system", business));
        }
        if (summary != null) {
            messages.add(new ProjectionMessage("system", summary.content()));
        }
    }

    private static List<TurnFact> sortedTurns(ProjectionInput input) {
        List<TurnFact> turns = new ArrayList<>(input.turns());
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        return turns;
    }

    private static void appendTurn(ProjectionInput input, TurnFact turn, ProjectionSummary summary,
                                   long protectedFrom, List<ProjectionMessage> messages) {
        boolean protectedTurn = turn.turnSeq() >= protectedFrom;
        boolean covered = summary != null && turn.turnSeq() <= summary.summaryCoveredSeq() && !protectedTurn;
        List<MessageFact> turnMessages = new ArrayList<>(turn.messages());
        turnMessages.sort(Comparator.comparingLong(MessageFact::messageSeq));
        Set<String> pairedCallIds = pairedCallPartIds(turnMessages);
        for (MessageFact message : turnMessages) {
            appendMessage(input, turn, protectedFrom, covered, pairedCallIds, messages, message);
        }
    }

    private static void appendMessage(ProjectionInput input, TurnFact turn, long protectedFrom, boolean covered,
                                      Set<String> pairedCallIds, List<ProjectionMessage> messages,
                                      MessageFact message) {
        StringBuilder text = new StringBuilder();
        boolean metadataPlaced = false;
        List<PartFact> parts = new ArrayList<>(message.parts());
        parts.sort(Comparator.comparingInt(PartFact::partSeq));
        for (PartFact part : parts) {
            metadataPlaced = appendPart(input, turn, protectedFrom, covered, pairedCallIds, messages, message,
                    text, metadataPlaced, part);
        }
        flushText(messages, message, text, metadataPlaced);
    }

    private static boolean appendPart(ProjectionInput input, TurnFact turn, long protectedFrom, boolean covered,
                                      Set<String> pairedCallIds, List<ProjectionMessage> messages,
                                      MessageFact message, StringBuilder text, boolean metadataPlaced,
                                      PartFact part) {
        if ("reasoning".equals(part.kind())) {
            throw new AiStateUnavailableException(
                    "non-canonical reasoning part messageId=" + message.messageId()
                            + " partId=" + part.partId());
        }
        if ("text".equals(part.kind()) && part.payload() != null) {
            appendTextPart(covered, text, part);
            return metadataPlaced;
        }
        if ("tool_call".equals(part.kind())) {
            if (pairedCallIds.contains(part.partId())) {
                appendToolCallPart(messages, message, text, part);
                return true;
            }
            return metadataPlaced;
        }
        if ("tool_result".equals(part.kind())) {
            appendToolResultPart(input, turn, protectedFrom, covered, messages, message, text, metadataPlaced, part);
            return metadataPlaced;
        }
        if ("artifact_ref".equals(part.kind())) {
            appendArtifactRefPart(input, turn, messages, message, text, metadataPlaced, part);
            return metadataPlaced;
        }
        return metadataPlaced;
    }

    private static void validateInput(ProjectionInput input) {
        if (input == null) {
            throw new IllegalArgumentException("projection input is required");
        }
    }

    private static Set<String> pairedCallPartIds(List<MessageFact> messages) {
        Set<String> ids = new HashSet<>();
        for (MessageFact message : messages) {
            for (PartFact part : message.parts()) {
                if ("tool_result".equals(part.kind()) || "artifact_ref".equals(part.kind())) {
                    ids.add(part.partId());
                }
            }
        }
        return ids;
    }

    private static String requireModelToolCallId(MessageFact message, String context) {
        Object value = message.metadata() == null ? null
                : message.metadata().get(MessageTurnFactAdapter.TOOL_CALL_ID_KEY);
        if (value instanceof String text && StringUtils.isNotBlank(text)) {
            return text;
        }
        throw new AiStateUnavailableException("canonical " + context
                + " missing model toolCallId messageId=" + message.messageId());
    }

    private static void appendTextPart(boolean covered, StringBuilder text, PartFact part) {
        if (!covered) {
            text.append(part.payload());
            return;
        }
        if (text.length() == 0) {
            text.append(COVERED_PLACEHOLDER);
        }
    }

    private static void appendToolCallPart(List<ProjectionMessage> messages, MessageFact message,
                                           StringBuilder text, PartFact part) {
        messages.add(new ProjectionMessage("assistant", text.toString(), null,
                List.of(toolCall(part, requireModelToolCallId(message, "tool_call"))), message.metadata()));
        text.setLength(0);
    }

    private static void appendToolResultPart(ProjectionInput input, TurnFact turn,
                                             long protectedFrom, boolean covered, List<ProjectionMessage> messages,
                                             MessageFact message, StringBuilder text,
                                             boolean metadataPlaced, PartFact part) {
        flushText(messages, message, text, metadataPlaced);
        String content = covered
                ? coveredToolResultContent(input, turn, part)
                : toolResultContent(input, turn, protectedFrom, part);
        messages.add(new ProjectionMessage("tool", content, requireModelToolCallId(message, "tool_result")));
    }

    private static void appendArtifactRefPart(ProjectionInput input, TurnFact turn,
                                              List<ProjectionMessage> messages, MessageFact message,
                                              StringBuilder text, boolean metadataPlaced, PartFact part) {
        flushText(messages, message, text, metadataPlaced);
        ToolResultView view = findView(input, turn.turnId(), part.partId());
        if (view == null || view.artifactRef() == null) {
            throw new IllegalStateException(
                    "artifact_ref projection input is missing the envelope: " + part.partId());
        }
        messages.add(new ProjectionMessage("tool",
                artifactRefContent(view.artifactRef()), requireModelToolCallId(message, "tool_result")));
    }

    private static String coveredToolResultContent(ProjectionInput input, TurnFact turn, PartFact part) {
        ToolResultView view = findView(input, turn.turnId(), part.partId());
        if (view != null && view.artifactRef() != null) {
            return artifactRefContent(view.artifactRef());
        }
        return COVERED_PLACEHOLDER;
    }

    /**
     * 正文非空时按原顺序落位；正文为空但 assistant 带真实 metadata（reasoning/stopped/errorCode 等）
     * 时也要保留一条投影消息；metadata 已随 tool_call 落盘时不再重复生成。metadata 原样透传。
     */
    private static void flushText(List<ProjectionMessage> messages, MessageFact message, StringBuilder text,
                                  boolean metadataPlaced) {
        boolean hasText = StringUtils.isNotBlank(text);
        boolean metadataOnly = !hasText && "assistant".equals(message.role())
                && !metadataPlaced && hasMeaningfulMetadata(message.metadata());
        if (hasText || metadataOnly) {
            messages.add(new ProjectionMessage(message.role(), text.toString(), null, List.of(),
                    message.metadata()));
            text.setLength(0);
        }
    }

    /**
     * 除 Spring AI 自动写入的 {@code messageType} 外还有协议 metadata。
     */
    private static boolean hasMeaningfulMetadata(Map<String, Object> metadata) {
        return metadata != null && metadata.keySet().stream()
                .anyMatch(key -> !org.springframework.ai.chat.messages.AbstractMessage.MESSAGE_TYPE.equals(key)
                        && !MessageTurnFactAdapter.TOOL_CALL_ID_KEY.equals(key));
    }

    private static ProjectionToolCall toolCall(PartFact part, String modelToolCallId) {
        String payload = StringUtils.defaultString(part.payload());
        int separator = payload.indexOf('\u0000');
        if (separator < 0) {
            return new ProjectionToolCall(modelToolCallId, "tool", payload);
        }
        return new ProjectionToolCall(modelToolCallId, payload.substring(0, separator),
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

    private static String toolResultContent(ProjectionInput input, TurnFact turn, long protectedFrom,
                                            PartFact part) {
        boolean protectedTurn = turn.turnSeq() >= protectedFrom;
        ToolResultView view = findView(input, turn.turnId(), part.partId());
        if (protectedTurn) {
            if (view != null && StringUtils.isNotBlank(view.fullText())) {
                return view.fullText();
            }
            if (view != null && StringUtils.isNotBlank(view.summaryText())) {
                return view.summaryText();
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

    /**
     * artifact 信封投影：只渲染八字段与派生的 verifiable，不回退 fullText / part.payload。
     */
    private static String artifactRefContent(ArtifactRef ref) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("artifactId", ref.artifactId());
        envelope.put("version", ref.version());
        envelope.put("sha256", ref.sha256());
        envelope.put("name", ref.name());
        envelope.put("mime", ref.mime());
        envelope.put("size", ref.size());
        envelope.put("summary", ref.summary());
        envelope.put("preview", ref.preview());
        envelope.put("verifiable", ref.isVerifiable());
        try {
            return ProtocolJson.WRITER.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            log.warn("artifact_ref projection envelope serialization failed artifactId={} version={}",
                    ref.artifactId(), ref.version(), ex);
            throw new IllegalStateException("artifact_ref projection envelope failed", ex);
        }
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
