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
        List<ProjectionMessage> messages = new ArrayList<>();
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
        List<TurnFact> turns = new ArrayList<>(input.turns());
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        String latestTurnId = turns.isEmpty() ? null
                : turns.getLast().turnId();
        long protectedFrom = protectedFrom(turns, input);
        for (TurnFact turn : turns) {
            boolean covered = summary != null && turn.turnSeq() <= summary.summaryCoveredSeq();
            List<MessageFact> turnMessages = new ArrayList<>(turn.messages());
            turnMessages.sort(Comparator.comparingLong(MessageFact::messageSeq));
            Set<String> completedCalls = completedToolCallIds(turnMessages);
            Map<String, String> toolCallModelIds = validateToolIdentity(turnMessages);
            for (MessageFact message : turnMessages) {
                StringBuilder text = new StringBuilder();
                StringBuilder reasoning = new StringBuilder();
                boolean metadataPlaced = false;
                List<PartFact> parts = new ArrayList<>(message.parts());
                parts.sort(Comparator.comparingInt(PartFact::partSeq));
                for (PartFact part : parts) {
                    metadataPlaced = isMetadataPlacedAfterPart(input, turn, latestTurnId, protectedFrom,
                            covered, completedCalls, toolCallModelIds, messages, message, text, reasoning,
                            metadataPlaced, part);
                }
                flushText(messages, message, text, reasoning, metadataPlaced);
            }
        }
        return new ModelProjection(input.systemRules(), messages, input.tools().names());
    }

    private static void validateInput(ProjectionInput input) {
        if (input == null) {
            throw new IllegalArgumentException("projection input is required");
        }
    }

    private static long protectedFrom(List<TurnFact> turns, ProjectionInput input) {
        long pendingBoundary = Long.MAX_VALUE;
        for (TurnFact turn : turns) {
            if (input.pendingTurnIds().contains(turn.turnId())) {
                pendingBoundary = Math.min(pendingBoundary, turn.turnSeq());
            }
        }
        long latestClosed = Long.MIN_VALUE;
        for (TurnFact turn : turns) {
            if (turn.turnSeq() < pendingBoundary) {
                latestClosed = Math.max(latestClosed, turn.turnSeq());
            }
        }
        return latestClosed == Long.MIN_VALUE ? pendingBoundary : Math.min(pendingBoundary, latestClosed);
    }

    /**
     * 按 part 类型把投影消息追加到 messages：text 累积，完成的 tool_call、tool_result 与
     * artifact_ref 依次落位；被摘要覆盖的 turn 只把非 reasoning 可选 parts 替换为占位/引用，
     * 保留消息骨架、metadata/reasoning 与工具配对。显式 reasoning part 按原始 part 顺序保留到
     * assistant metadata（tool_call 前后的 reasoning 不因 metadataPlaced 或空 text 丢失）。
     */
    private static boolean isMetadataPlacedAfterPart(ProjectionInput input, TurnFact turn, String latestTurnId,
                                                      long protectedFrom, boolean covered, Set<String> completedCalls,
                                                      Map<String, String> toolCallModelIds,
                                                      List<ProjectionMessage> messages, MessageFact message,
                                                      StringBuilder text, StringBuilder reasoning,
                                                      boolean metadataPlaced, PartFact part) {
        if ("text".equals(part.kind()) && part.payload() != null) {
            appendTextPart(covered, text, part);
        } else if ("reasoning".equals(part.kind()) && part.payload() != null) {
            appendReasoningPart(messages, message, text, reasoning, metadataPlaced, part);
        } else if ("tool_call".equals(part.kind()) && completedCalls.contains(part.partId())) {
            appendToolCallPart(messages, message, text, reasoning, part,
                    toolCallModelIds.get(part.partId()));
            return true;
        } else if ("tool_result".equals(part.kind())) {
            appendToolResultPart(input, turn, latestTurnId, protectedFrom, covered, messages, message,
                    text, reasoning, metadataPlaced, part);
        } else if ("artifact_ref".equals(part.kind())) {
            appendArtifactRefPart(input, turn, messages, message, text, reasoning, metadataPlaced, part);
        }
        return metadataPlaced;
    }

    private static Map<String, String> validateToolIdentity(List<MessageFact> messages) {
        Map<String, String> callModelIds = collectAndValidateToolCalls(messages);
        validateToolResults(messages, callModelIds);
        return callModelIds;
    }

    private static Map<String, String> collectAndValidateToolCalls(List<MessageFact> messages) {
        Map<String, String> callModelIds = new LinkedHashMap<>();
        for (MessageFact message : messages) {
            int callCount = 0;
            for (PartFact part : message.parts()) {
                if (!"tool_call".equals(part.kind())) {
                    continue;
                }
                callCount++;
                if (!"assistant".equalsIgnoreCase(StringUtils.defaultString(message.role()))) {
                    throw new AiStateUnavailableException(
                            "canonical tool_call must be hosted by assistant messageId=" + message.messageId());
                }
                String modelId = requireModelToolCallId(message, "tool_call");
                if (callModelIds.putIfAbsent(part.partId(), modelId) != null) {
                    throw new AiStateUnavailableException("canonical duplicate tool_call partId=" + part.partId());
                }
            }
            if (callCount > 1) {
                throw new AiStateUnavailableException(
                        "canonical tool_call message must contain exactly one tool_call messageId="
                                + message.messageId());
            }
        }
        return callModelIds;
    }

    private static void validateToolResults(List<MessageFact> messages, Map<String, String> callModelIds) {
        Set<String> resultPartIds = new HashSet<>();
        for (MessageFact message : messages) {
            int resultCount = 0;
            for (PartFact part : message.parts()) {
                if (!"tool_result".equals(part.kind()) && !"artifact_ref".equals(part.kind())) {
                    continue;
                }
                resultCount++;
                if (!"tool".equalsIgnoreCase(StringUtils.defaultString(message.role()))) {
                    throw new AiStateUnavailableException(
                            "canonical tool_result must be an independent tool message messageId="
                                    + message.messageId());
                }
                if (!resultPartIds.add(part.partId())) {
                    throw new AiStateUnavailableException("canonical duplicate tool_result partId="
                            + part.partId());
                }
                String modelId = requireModelToolCallId(message, "tool_result");
                String callModelId = callModelIds.get(part.partId());
                if (callModelId == null) {
                    throw new AiStateUnavailableException(
                            "canonical tool_result missing paired tool_call partId=" + part.partId());
                }
                if (!Objects.equals(callModelId, modelId)) {
                    throw new AiStateUnavailableException(
                            "canonical tool_call/tool_result toolCallId mismatch call=" + callModelId
                                    + " result=" + modelId);
                }
            }
            if (resultCount > 1) {
                throw new AiStateUnavailableException(
                        "canonical tool message must contain exactly one tool_result messageId="
                                + message.messageId());
            }
        }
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

    private static void appendReasoningPart(List<ProjectionMessage> messages, MessageFact message,
                                            StringBuilder text, StringBuilder reasoning,
                                            boolean metadataPlaced, PartFact part) {
        if (text.length() > 0) {
            flushText(messages, message, text, reasoning, metadataPlaced);
        }
        reasoning.append(part.payload());
    }

    private static void appendToolCallPart(List<ProjectionMessage> messages, MessageFact message,
                                           StringBuilder text, StringBuilder reasoning, PartFact part,
                                           String modelToolCallId) {
        messages.add(new ProjectionMessage("assistant", text.toString(), null,
                List.of(toolCall(part, modelToolCallId)), metadataWithReasoning(message.metadata(), reasoning)));
        text.setLength(0);
        reasoning.setLength(0);
    }

    private static void appendToolResultPart(ProjectionInput input, TurnFact turn, String latestTurnId,
                                             long protectedFrom, boolean covered, List<ProjectionMessage> messages,
                                             MessageFact message, StringBuilder text, StringBuilder reasoning,
                                             boolean metadataPlaced, PartFact part) {
        flushText(messages, message, text, reasoning, metadataPlaced);
        String content = covered
                ? coveredToolResultContent(input, turn, part)
                : toolResultContent(input, turn, latestTurnId, protectedFrom, part);
        messages.add(new ProjectionMessage("tool", content, requireModelToolCallId(message, "tool_result")));
    }

    private static void appendArtifactRefPart(ProjectionInput input, TurnFact turn,
                                              List<ProjectionMessage> messages, MessageFact message,
                                              StringBuilder text, StringBuilder reasoning,
                                              boolean metadataPlaced, PartFact part) {
        flushText(messages, message, text, reasoning, metadataPlaced);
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
     * 或仍有尾部显式 reasoning 时也要保留一条投影消息；metadata 已随 tool_call 落盘时不再重复生成，
     * 但后续 reasoning 仍需独立 assistant metadata 落点。
     */
    private static void flushText(List<ProjectionMessage> messages, MessageFact message, StringBuilder text,
                                  StringBuilder reasoning, boolean metadataPlaced) {
        boolean hasText = StringUtils.isNotBlank(text);
        boolean hasReasoning = reasoning != null && reasoning.length() > 0;
        boolean metadataOnly = !hasText && "assistant".equals(message.role())
                && (hasReasoning || (!metadataPlaced && hasMeaningfulMetadata(message.metadata())));
        if (hasText || metadataOnly) {
            Map<String, Object> metadata = metadataPlaced && !hasReasoning ? Map.of()
                    : metadataWithReasoning(message.metadata(), reasoning);
            messages.add(new ProjectionMessage(message.role(), text.toString(), null, List.of(), metadata));
            text.setLength(0);
            if (reasoning != null) {
                reasoning.setLength(0);
            }
        }
    }

    private static Map<String, Object> metadataWithReasoning(Map<String, Object> metadata,
                                                             StringBuilder reasoning) {
        if (reasoning == null || reasoning.length() == 0) {
            return metadata;
        }
        Map<String, Object> copy = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
        Object existing = copy.get("reasoningContent");
        if (existing instanceof String text && StringUtils.isNotEmpty(text)) {
            copy.put("reasoningContent", text + reasoning);
        } else {
            copy.put("reasoningContent", reasoning.toString());
        }
        return copy;
    }

    /**
     * 除 Spring AI 自动写入的 {@code messageType} 外还有协议 metadata。
     */
    private static boolean hasMeaningfulMetadata(Map<String, Object> metadata) {
        return metadata != null && metadata.keySet().stream()
                .anyMatch(key -> !org.springframework.ai.chat.messages.AbstractMessage.MESSAGE_TYPE.equals(key)
                        && !MessageTurnFactAdapter.TOOL_CALL_ID_KEY.equals(key));
    }

    private static Set<String> completedToolCallIds(List<MessageFact> messages) {
        Set<String> results = new HashSet<>();
        for (MessageFact message : messages) {
            for (PartFact part : message.parts()) {
                if ("tool_result".equals(part.kind()) || "artifact_ref".equals(part.kind())) {
                    results.add(part.partId());
                }
            }
        }
        return results;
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

    private static String toolResultContent(ProjectionInput input, TurnFact turn, String latestTurnId,
                                            long protectedFrom, PartFact part) {
        boolean protectedTurn = turn.turnId().equals(latestTurnId) || turn.turnSeq() >= protectedFrom;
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
