package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultUserText;
import com.example.configmgr.ai.tool.TruncationContract;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.AbstractMessage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * B1 turn 事实 → 既有 UI history 载荷形状的唯一展示映射。
 *
 * <p>输入必须是 {@code ConversationFactStore.load} 返回的全部 turn；不得用 B2 的十轮模型投影代替。
 * 工具结果按既有 {@code /history} 契约恢复用户面原文、截断事实与结果视图。
 */
@Slf4j
public class RecoveryViewMapper {

    /**
     * resultView 由调用方的业务投影器派生；恢复协调器没有业务投影器时使用空实现。
     */
    @FunctionalInterface
    public interface ResultViewResolver {
        Map<String, Object> resolve(String toolCallId, String toolName, String resultText);
    }

    public static final ResultViewResolver NO_RESULT_VIEW = (toolCallId, toolName, resultText) -> Map.of();

    private static final String TOOL_CALL_SEPARATOR = "\u0000";

    public List<Map<String, Object>> mapTurns(List<TurnFact> turns) {
        return mapTurns(turns, NO_RESULT_VIEW);
    }

    public List<Map<String, Object>> mapTurns(List<TurnFact> turns, ResultViewResolver resolver) {
        if (CollectionUtils.isEmpty(turns)) {
            return List.of();
        }
        ResultViewResolver effective = resolver == null ? NO_RESULT_VIEW : resolver;
        List<Map<String, Object>> items = new ArrayList<>();
        for (TurnFact turn : turns) {
            Map<String, HistoryToolCall> calls = historyToolCalls(turn);
            validateHistoryToolResults(turn, calls);
            for (MessageFact message : turn.messages()) {
                Map<String, Object> item = historyItem(turn, message, calls, effective);
                if (MapUtils.isNotEmpty(item)) {
                    items.add(item);
                }
            }
        }
        return List.copyOf(items);
    }

    /**
     * 本轮 tool_callId → 真实 name/arguments：B1 的 tool_call payload 是 {@code name\0arguments}，
     * 历史载荷必须拆回既有 {@code {id,type,name,arguments}} 形状，不能把整串当 arguments。
     */
    private static Map<String, HistoryToolCall> historyToolCalls(TurnFact turn) {
        Map<String, HistoryToolCall> calls = new LinkedHashMap<>();
        for (MessageFact message : turn.messages()) {
            long callCount = message.parts().stream().filter(part -> "tool_call".equals(part.kind())).count();
            if (callCount > 1L) {
                throw new AiStateUnavailableException(
                        "canonical tool_call message must contain exactly one toolCallId messageId="
                                + message.messageId());
            }
            for (PartFact part : message.parts()) {
                if (!"tool_call".equals(part.kind())) {
                    continue;
                }
                if (!"assistant".equalsIgnoreCase(StringUtils.defaultString(message.role()))) {
                    throw new AiStateUnavailableException(
                            "canonical tool_call must be hosted by assistant messageId=" + message.messageId());
                }
                String payload = StringUtils.defaultString(part.payload());
                String toolCallId = requireModelToolCallId(message, "tool_call");
                if (calls.containsKey(part.partId())) {
                    throw new AiStateUnavailableException("canonical duplicate tool_call partId="
                            + part.partId());
                }
                if (Strings.CS.contains(payload, TOOL_CALL_SEPARATOR)) {
                    calls.put(part.partId(), new HistoryToolCall(toolCallId,
                            StringUtils.substringBefore(payload, TOOL_CALL_SEPARATOR),
                            StringUtils.substringAfter(payload, TOOL_CALL_SEPARATOR)));
                } else {
                    calls.put(part.partId(), new HistoryToolCall(toolCallId, "tool", payload));
                }
            }
        }
        return calls;
    }

    private static void validateHistoryToolResults(TurnFact turn, Map<String, HistoryToolCall> calls) {
        Set<String> resultPartIds = new HashSet<>();
        for (MessageFact message : turn.messages()) {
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
                String toolCallId = requireModelToolCallId(message, "tool_result");
                HistoryToolCall call = calls.get(part.partId());
                if (call == null) {
                    throw new AiStateUnavailableException(
                            "canonical tool_result missing paired tool_call partId=" + part.partId());
                }
                if (!Objects.equals(call.id(), toolCallId)) {
                    throw new AiStateUnavailableException("canonical tool_call/tool_result toolCallId mismatch call="
                            + call.id() + " result=" + toolCallId);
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
        Object metadataValue = message == null || message.metadata() == null ? null
                : message.metadata().get(MessageTurnFactAdapter.TOOL_CALL_ID_KEY);
        if (metadataValue instanceof String value && StringUtils.isNotBlank(value)) {
            return value;
        }
        throw new AiStateUnavailableException("canonical " + context
                + " missing model toolCallId messageId=" + (message == null ? null : message.messageId()));
    }

    private static String toolResultCallId(MessageFact message, PartFact part,
                                           Map<String, HistoryToolCall> calls) {
        if (!"tool".equalsIgnoreCase(StringUtils.defaultString(message.role()))) {
            throw new AiStateUnavailableException(
                    "canonical tool_result must be an independent tool message messageId="
                            + message.messageId());
        }
        String toolCallId = requireModelToolCallId(message, "tool_result");
        HistoryToolCall call = calls.get(part.partId());
        if (call == null) {
            throw new AiStateUnavailableException(
                    "canonical tool_result missing paired tool_call partId=" + part.partId());
        }
        if (!Objects.equals(call.id(), toolCallId)) {
            throw new AiStateUnavailableException("canonical tool_call/tool_result toolCallId mismatch call="
                    + call.id() + " result=" + toolCallId);
        }
        return toolCallId;
    }

    private record HistoryToolCall(String id, String name, String arguments) {
    }

    private Map<String, Object> historyItem(TurnFact turn, MessageFact message,
                                            Map<String, HistoryToolCall> calls,
                                            ResultViewResolver resolver) {
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        List<Map<String, Object>> toolResponses = new ArrayList<>();
        for (PartFact part : message.parts()) {
            if ("text".equals(part.kind())) {
                text.append(StringUtils.defaultString(part.payload()));
            } else if ("tool_call".equals(part.kind())) {
                String toolCallId = requireModelToolCallId(message, "tool_call");
                HistoryToolCall call = calls.getOrDefault(part.partId(),
                        new HistoryToolCall(toolCallId, "tool", StringUtils.defaultString(part.payload())));
                toolCalls.add(Map.of("id", call.id(), "type", "function", "name", call.name(),
                        "arguments", call.arguments()));
            } else if ("tool_result".equals(part.kind())) {
                toolResponses.add(historyToolResponse(part, toolResultCallId(message, part, calls),
                        calls.get(part.partId()), resolver));
            }
        }
        String type = historyType(message.role());
        boolean metadataOnlyAssistant = "ASSISTANT".equals(type) && text.length() == 0
                && CollectionUtils.isEmpty(toolCalls) && CollectionUtils.isEmpty(toolResponses)
                && hasHistoryMetadata(message.metadata());
        if (type == null || (text.length() == 0 && CollectionUtils.isEmpty(toolCalls)
                && CollectionUtils.isEmpty(toolResponses) && !metadataOnlyAssistant)) {
            return Map.of();
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("text", text.toString());
        item.put("entryId", message.messageId());
        item.put("runId", turn.turnId());
        if (turn.startedAt() != null) {
            item.put("timestamp", turn.startedAt().toEpochMilli());
        }
        if (CollectionUtils.isNotEmpty(toolCalls)) {
            item.put("toolCalls", toolCalls);
        }
        if (CollectionUtils.isNotEmpty(toolResponses)) {
            item.put("toolResponses", toolResponses);
        }
        if ("ASSISTANT".equals(type)) {
            addHistoryAssistantMetadata(item, message.metadata());
        }
        return item;
    }

    private static String historyType(String role) {
        String upper = StringUtils.upperCase(StringUtils.defaultString(role), Locale.ROOT);
        return switch (upper) {
            case "USER" -> "USER";
            case "ASSISTANT" -> "ASSISTANT";
            case "TOOL" -> "TOOL";
            default -> null;
        };
    }

    /**
     * assistant metadata 按旧载荷契约 additive 透出；空正文但带 reasoning/stopped/errorCode 的失败事实
     * 仍保留为 ASSISTANT 条目。
     */
    private static void addHistoryAssistantMetadata(Map<String, Object> item, Map<String, Object> metadata) {
        if (MapUtils.isEmpty(metadata)) {
            return;
        }
        Object states = metadata.get("toolCallStates");
        if (states instanceof Map<?, ?> map && MapUtils.isNotEmpty(map)) {
            item.put("toolCallStates", map);
        }
        Object reasoning = metadata.get(ResilientChatService.REASONING_METADATA_KEY);
        if (reasoning instanceof String value && StringUtils.isNotBlank(value)) {
            item.put(ResilientChatService.REASONING_METADATA_KEY, value);
        }
        if (BooleanUtils.isTrue(bool(metadata.get("stopped")))) {
            item.put("stopped", true);
        }
        if (BooleanUtils.isTrue(bool(metadata.get(ResilientChatService.TRUNCATED_KEY)))) {
            item.put(ResilientChatService.TRUNCATED_KEY, true);
        }
        putIfNotBlank(item, TranscriptEntries.ERROR_CODE_KEY, metadata.get(TranscriptEntries.ERROR_CODE_KEY));
        putIfNotBlank(item, TranscriptEntries.ERROR_MESSAGE_KEY, metadata.get(TranscriptEntries.ERROR_MESSAGE_KEY));
        putIfNotBlank(item, "outcome", metadata.get("outcome"));
        putIfNotBlank(item, "errorCardKey", metadata.get("errorCardKey"));
        if (BooleanUtils.isTrue(bool(metadata.get("unconfirmed")))) {
            item.put("unconfirmed", true);
        }
    }

    private static Boolean bool(Object value) {
        return value instanceof Boolean flag ? flag : null;
    }

    private static void putIfNotBlank(Map<String, Object> item, String key, Object value) {
        if (value instanceof String text && StringUtils.isNotBlank(text)) {
            item.put(key, text);
        }
    }

    private static boolean hasHistoryMetadata(Map<String, Object> metadata) {
        return MapUtils.isNotEmpty(metadata) && metadata.keySet().stream()
                .anyMatch(key -> !AbstractMessage.MESSAGE_TYPE.equals(key)
                        && !MessageTurnFactAdapter.TOOL_CALL_ID_KEY.equals(key));
    }

    /**
     * tool_result 按旧 /history 契约恢复用户面原文：先剥模型侧 {@code <tool_result>} 外壳，再解信封取
     * message/outcome/code/截断事实，最后走 {@link ToolResultUserText#forUser}；非信封结果回退剥壳后的原文。
     */
    private Map<String, Object> historyToolResponse(PartFact part, String toolCallId, HistoryToolCall call,
                                                    ResultViewResolver resolver) {
        String raw = StringUtils.defaultString(part.payload());
        String modelStripped = ToolResultEnvelope.unwrapModelJson(raw);
        ToolResultEnvelope envelope = parseHistoryEnvelope(modelStripped);
        String name = call == null ? "tool" : call.name();
        ToolOutcome outcome = envelope == null ? null : ToolOutcome.fromWire(envelope.outcome());
        String code = envelope == null ? null : envelope.code();
        String messageText = envelope == null ? modelStripped : envelope.message();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", toolCallId);
        item.put("name", name);
        item.put("responseData", ToolResultUserText.forUser(outcome, name, code, messageText, Map.of()));
        String userTextCode = ToolResultUserText.userTextCode(outcome, name, code, Map.of());
        if (StringUtils.isNotBlank(userTextCode)) {
            item.put("userTextCode", userTextCode);
        }
        if (envelope != null && envelope.truncated()) {
            item.put(TruncationContract.TRUNCATED_FIELD, true);
            item.put(TruncationContract.NOTICE_CODE_FIELD, TruncationContract.NOTICE_CODE_MODEL_VIEW_TRUNCATED);
            if (envelope.strategy() != null) {
                item.put(TruncationContract.STRATEGY_FIELD, envelope.strategy());
            }
            if (envelope.originalChars() > 0) {
                item.put(TruncationContract.ORIGINAL_CHARS_FIELD, envelope.originalChars());
            }
            if (envelope.returnedChars() > 0) {
                item.put(TruncationContract.RETURNED_CHARS_FIELD, envelope.returnedChars());
            }
        }
        if (outcome == null || outcome == ToolOutcome.OK) {
            Map<String, Object> view = resolver.resolve(toolCallId, name, messageText);
            if (MapUtils.isNotEmpty(view)) {
                item.put("resultView", view);
            }
        }
        return item;
    }

    /**
     * 结构化识别工具结果信封：非 JSON 文本与缺少三键字段名的普通 JSON 都在 Jackson 前按普通结果
     * 处理，不 WARN；三键字段名同现但 JSON 语法非法时 WARN+Throwable。语法合法后继续按
     * {@code outcome}/{@code retryable}/{@code message} 的类型签名过滤，普通 JSON 不 WARN。
     * 调用方在信封缺失时回退到剥壳后的原文。
     */
    private static ToolResultEnvelope parseHistoryEnvelope(String responseData) {
        String candidate = StringUtils.trimToNull(responseData);
        if (candidate == null || !Strings.CS.startsWith(candidate, "{")) {
            return null;
        }
        // 字段名预检只用于日志分类，不代替 Jackson 业务反序列化：缺任一字段名即普通结果。
        if (!hasEnvelopeSignatureFields(candidate)) {
            return null;
        }
        JsonNode node;
        try {
            node = AiJsonUtils.OBJECT_MAPPER.readTree(candidate);
        } catch (JsonProcessingException ex) {
            log.warn("tool result JSON candidate is not valid JSON, treating as plain result chars={}",
                    StringUtils.length(candidate), ex);
            return null;
        }
        if (node == null || !node.isObject()
                || !node.path("outcome").isTextual()
                || !node.path("retryable").isBoolean()
                || !node.path("message").isTextual()) {
            return null;
        }
        try {
            return ToolResultEnvelope.fromJson(candidate);
        } catch (RuntimeException ex) {
            log.warn("tool result envelope candidate could not be parsed chars={}",
                    StringUtils.length(candidate), ex);
            return null;
        }
    }

    /**
     * 信封候选的字段名门槛：三字段名必须同现。
     */
    private static boolean hasEnvelopeSignatureFields(String candidate) {
        return Strings.CS.contains(candidate, "\"outcome\"")
                && Strings.CS.contains(candidate, "\"retryable\"")
                && Strings.CS.contains(candidate, "\"message\"");
    }
}
