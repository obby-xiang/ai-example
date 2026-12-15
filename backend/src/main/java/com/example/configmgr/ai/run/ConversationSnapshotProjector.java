package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * 会话级 Snapshot 投影器（B6 Batch1）：B1 全部 turn/pending 事实 + 当前活动 run 未落 B1 的
 * 同源事件投影，单次物化为一个 canonical Snapshot。不读取模型十轮投影，不作第二事实源。
 */
@Slf4j
public class ConversationSnapshotProjector {

    private static final int ACTIVE_EVENT_LIMIT = 200;

    private final ConversationFactStore facts;

    private final ConversationEventStore events;

    private final RecoveryViewMapper mapper;

    private final RecoveryViewMapper.ResultViewResolver resultViewResolver;

    public ConversationSnapshotProjector(ConversationFactStore facts, ConversationEventStore events) {
        this(facts, events, new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW);
    }

    public ConversationSnapshotProjector(ConversationFactStore facts, ConversationEventStore events,
                                         RecoveryViewMapper mapper,
                                         RecoveryViewMapper.ResultViewResolver resultViewResolver) {
        this.facts = Objects.requireNonNull(facts, "facts");
        this.events = Objects.requireNonNull(events, "events");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.resultViewResolver = resultViewResolver == null
                ? RecoveryViewMapper.NO_RESULT_VIEW : resultViewResolver;
    }

    /**
     * 单次物化 canonical Snapshot；B1 已完成消息在前，活动 run 事件投影的进行中消息在后。
     */
    public ConversationViewSnapshot project(String conversationId) {
        RequestContextUtils.require();
        ConversationSnapshot factSnapshot = this.facts.load(conversationId);
        if (!factSnapshot.exists()) {
            return new ConversationViewSnapshot(conversationId, 0L, 0L, null, "IDLE", List.of(), List.of(), false);
        }
        ConversationEventStore.ConversationHead before = this.events.head(conversationId);
        for (int attempt = 0; attempt < 2; attempt++) {
            ConversationViewSnapshot projected = projectOnce(conversationId, before);
            if (projected != null) {
                return projected;
            }
            before = this.events.head(conversationId);
            factSnapshot = this.facts.load(conversationId);
            if (!factSnapshot.exists()) {
                return new ConversationViewSnapshot(conversationId, 0L, 0L, null, "IDLE", List.of(), List.of(), false);
            }
        }
        throw new AiStateUnavailableException(
                "conversation snapshot projection unstable conversationId=" + conversationId);
    }

    /**
     * 将一条待归档事件叠加到既有快照，供 append 的 snapshotBase 同拍物化。
     */
    public ConversationViewSnapshot applyCandidate(ConversationViewSnapshot base, ConversationDelta delta) {
        if (base == null || delta == null || StringUtils.isBlank(delta.messageId())) {
            return base;
        }
        List<ConversationViewSnapshot.ViewMessage> messages = new ArrayList<>(base.messages());
        ConversationViewSnapshot.ViewMessage existing = messages.stream()
                .filter(message -> Objects.equals(message.messageId(), delta.messageId()))
                .findFirst().orElse(null);
        MutableMessage message = existing == null
                ? new MutableMessage(delta.messageId(), roleOf(delta))
                : new MutableMessage(existing.messageId(), existing.role(), existing.parts());
        applyDelta(message, delta);
        ConversationViewSnapshot.ViewMessage next = new ConversationViewSnapshot.ViewMessage(
                message.messageId, message.role,
                Boolean.TRUE.equals(delta.closed()) ? "CLOSED" : "STREAMING",
                message.parts, existing == null ? Map.of() : existing.metadata());
        if (existing == null) {
            messages.add(next);
        } else {
            for (int index = 0; index < messages.size(); index++) {
                if (Objects.equals(messages.get(index).messageId(), delta.messageId())) {
                    messages.set(index, next);
                    break;
                }
            }
        }
        return new ConversationViewSnapshot(base.conversationId(), base.version(), base.coveredSeq(),
                base.activeRunId(), base.runStatus(), messages, base.pendingCards(), base.degraded());
    }

    private ConversationViewSnapshot projectOnce(String conversationId,
                                                 ConversationEventStore.ConversationHead before) {
        ConversationSnapshot factSnapshot = this.facts.load(conversationId);
        if (!factSnapshot.exists()) {
            return new ConversationViewSnapshot(conversationId, 0L, 0L, null, "IDLE", List.of(), List.of(), false);
        }
        if (factSnapshot.epoch() != before.factEpoch()) {
            return null;
        }
        List<PendingCardFact> pendingFacts = this.facts.listPendingFacts(conversationId);
        List<ConversationDelta> active = StringUtils.isBlank(before.activeRunId())
                ? List.of() : this.events.activeRunEvents(conversationId, before.activeRunId(), ACTIVE_EVENT_LIMIT);
        ConversationEventStore.ConversationHead after = this.events.head(conversationId);
        if (!sameHead(before, after)) {
            return null;
        }
        List<ConversationViewSnapshot.ViewMessage> messages =
                new ArrayList<>(completedMessages(conversationId, factSnapshot.turns()));
        mergeActiveEvents(messages, active);
        return new ConversationViewSnapshot(conversationId, after.version(), after.coveredSeq(),
                after.activeRunId(), after.runStatus(), messages, pendingCards(pendingFacts),
                factSnapshot.degraded());
    }

    private boolean sameHead(ConversationEventStore.ConversationHead before,
                             ConversationEventStore.ConversationHead after) {
        return Objects.equals(before, after);
    }

    private List<ConversationViewSnapshot.ViewMessage> completedMessages(String conversationId,
                                                                         List<TurnFact> turns) {
        return mapTurnMessages(conversationId, turns, this.facts, this.mapper, this.resultViewResolver,
                ConversationSnapshotProjector::json);
    }

    static List<ConversationViewSnapshot.ViewMessage> mapTurnMessages(String conversationId, List<TurnFact> turns,
                                                                      ConversationFactStore facts,
                                                                      RecoveryViewMapper mapper,
                                                                      RecoveryViewMapper.ResultViewResolver resolver,
                                                                      Function<Object, String> displayJson) {
        List<Map<String, Object>> mapped = mapper.mapTurns(turns, resolver);
        Map<String, Map<String, Object>> byEntryId = new LinkedHashMap<>();
        for (Map<String, Object> item : mapped) {
            String entryId = stringOf(item.get("entryId"));
            if (StringUtils.isNotBlank(entryId)) {
                byEntryId.putIfAbsent(entryId, item);
            }
        }
        List<ConversationViewSnapshot.ViewMessage> messages = new ArrayList<>();
        for (TurnFact turn : turns) {
            Map<String, String> callNames = toolCallNames(turn);
            Map<String, String> modelCallIds = toolModelIds(turn);
            Map<String, ArtifactRef> artifactRefs = resolveArtifactRefs(conversationId, turn, facts);
            for (MessageFact message : turn.messages()) {
                Map<String, Object> item = byEntryId.remove(message.messageId());
                ConversationViewSnapshot.ViewMessage view = item == null ? null
                        : toViewMessage(message, item, modelCallIds, displayJson);
                List<ConversationViewSnapshot.ViewPart> artifacts =
                        artifactParts(message, callNames, modelCallIds, artifactRefs, displayJson);
                view = mergeMappedView(message, view, artifacts);
                if (view != null) {
                    messages.add(view);
                }
            }
        }
        for (Map<String, Object> item : byEntryId.values()) {
            ConversationViewSnapshot.ViewMessage view = toViewMessage(item, displayJson);
            if (view != null) {
                messages.add(view);
            }
        }
        return List.copyOf(messages);
    }

    private static Map<String, String> toolModelIds(TurnFact turn) {
        Map<String, String> calls = new LinkedHashMap<>();
        for (MessageFact message : turn.messages()) {
            validateUniquePartIds(message);
            if (countParts(message, "tool_call") > 1L) {
                throw new AiStateUnavailableException(
                        "canonical tool_call message must contain exactly one toolCallId messageId="
                                + message.messageId());
            }
            if (countToolResults(message) > 1L) {
                throw new AiStateUnavailableException(
                        "canonical tool result message must contain at most one result messageId="
                                + message.messageId());
            }
            for (PartFact part : message.parts()) {
                if (!"tool_call".equals(part.kind())) {
                    continue;
                }
                requireAssistantRole(message, part.kind());
                String modelId = requireModelToolCallId(message, "tool_call");
                if (calls.putIfAbsent(part.partId(), modelId) != null) {
                    throw new AiStateUnavailableException("canonical duplicate tool_call partId="
                            + part.partId());
                }
            }
        }
        Map<String, String> modelCallIds = new LinkedHashMap<>();
        Map<String, String> results = new LinkedHashMap<>();
        for (MessageFact message : turn.messages()) {
            for (PartFact part : message.parts()) {
                if ("tool_result".equals(part.kind()) || "artifact_ref".equals(part.kind())) {
                    requireToolRole(message, part.kind());
                    String modelId = requireModelToolCallId(message, part.kind());
                    String callId = calls.get(part.partId());
                    if (callId == null) {
                        throw new AiStateUnavailableException("canonical " + part.kind()
                                + " missing paired tool_call partId=" + part.partId());
                    }
                    if (!Objects.equals(callId, modelId)) {
                        throw new AiStateUnavailableException(
                                "canonical tool_call/tool_result toolCallId mismatch call=" + callId
                                        + " result=" + modelId);
                    }
                    if (results.putIfAbsent(part.partId(), modelId) != null) {
                        throw new AiStateUnavailableException("canonical duplicate result partId="
                                + part.partId());
                    }
                    modelCallIds.put(part.partId(), modelId);
                }
            }
        }
        modelCallIds.putAll(calls);
        return modelCallIds;
    }

    private static void validateUniquePartIds(MessageFact message) {
        Set<String> seen = new LinkedHashSet<>();
        for (PartFact part : message.parts()) {
            if (!seen.add(part.partId())) {
                throw new AiStateUnavailableException("canonical duplicate partId=" + part.partId()
                        + " messageId=" + message.messageId());
            }
        }
    }

    private static long countParts(MessageFact message, String kind) {
        return message.parts().stream().filter(part -> kind.equals(part.kind())).count();
    }

    private static long countToolResults(MessageFact message) {
        return message.parts().stream()
                .filter(part -> "tool_result".equals(part.kind()) || "artifact_ref".equals(part.kind()))
                .count();
    }

    private static void requireAssistantRole(MessageFact message, String context) {
        if (!Strings.CI.equals("assistant", StringUtils.defaultString(message.role()))) {
            throw new AiStateUnavailableException("canonical " + context
                    + " must be an assistant message messageId=" + message.messageId());
        }
    }

    private static void requireToolRole(MessageFact message, String context) {
        if (!Strings.CI.equals("tool", StringUtils.defaultString(message.role()))) {
            throw new AiStateUnavailableException("canonical " + context
                    + " must be an independent tool message messageId=" + message.messageId());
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

    private static ConversationViewSnapshot.ViewMessage toViewMessage(
            MessageFact message, Map<String, Object> item, Map<String, String> modelCallIds,
            Function<Object, String> displayJson) {
        String messageId = StringUtils.defaultIfBlank(stringOf(item.get("entryId")), message.messageId());
        String role = StringUtils.defaultIfBlank(stringOf(item.get("type")), "ASSISTANT");
        if (messageId == null) {
            return null;
        }
        List<ConversationViewSnapshot.ViewPart> parts = new ArrayList<>();
        String text = stringOf(item.get("text"));
        if (StringUtils.isNotEmpty(text)) {
            String textPartId = message.parts().stream()
                    .filter(part -> "text".equals(part.kind()))
                    .map(PartFact::partId)
                    .findFirst()
                    .orElse(messageId + ":text");
            parts.add(new ConversationViewSnapshot.ViewPart(textPartId, "text", text, false, true));
        }
        appendToolCalls(parts, item.get("toolCalls"), message, modelCallIds, displayJson);
        appendToolResponses(parts, item.get("toolResponses"), message, modelCallIds, displayJson);
        return new ConversationViewSnapshot.ViewMessage(messageId, role, "CLOSED", parts, metadataOf(item));
    }

    private static ConversationViewSnapshot.ViewMessage toViewMessage(Map<String, Object> item,
                                                                      Function<Object, String> displayJson) {
        String messageId = StringUtils.defaultIfBlank(stringOf(item.get("entryId")), null);
        String role = StringUtils.defaultIfBlank(stringOf(item.get("type")), "ASSISTANT");
        if (messageId == null) {
            return null;
        }
        List<ConversationViewSnapshot.ViewPart> parts = new ArrayList<>();
        String text = stringOf(item.get("text"));
        if (StringUtils.isNotEmpty(text)) {
            parts.add(new ConversationViewSnapshot.ViewPart(messageId + ":text", "text", text, false, true));
        }
        appendFallbackToolCalls(parts, item.get("toolCalls"), displayJson);
        appendFallbackToolResponses(parts, item.get("toolResponses"), displayJson);
        return new ConversationViewSnapshot.ViewMessage(messageId, role, "CLOSED", parts, metadataOf(item));
    }

    private static void appendToolCalls(List<ConversationViewSnapshot.ViewPart> parts, Object rawCalls,
                                        MessageFact message, Map<String, String> modelCallIds,
                                        Function<Object, String> displayJson) {
        List<PartFact> canonical = message.parts().stream()
                .filter(part -> "tool_call".equals(part.kind())).toList();
        List<?> calls = rawCalls instanceof List<?> list ? list : List.of();
        for (int index = 0; index < CollectionUtils.size(canonical); index++) {
            PartFact part = canonical.get(index);
            String modelId = modelCallIds.get(part.partId());
            if (StringUtils.isBlank(modelId)) {
                throw new AiStateUnavailableException(
                        "canonical tool_call missing model toolCallId partId=" + part.partId());
            }
            Map<?, ?> call = index < CollectionUtils.size(calls)
                    && calls.get(index) instanceof Map<?, ?> map ? map : Map.of();
            Map<String, Object> payload = copyMap(call);
            String fallbackName = StringUtils.substringBefore(
                    StringUtils.defaultString(part.payload()), "\u0000");
            String name = StringUtils.defaultIfBlank(stringOf(call.get("name")),
                    StringUtils.defaultIfBlank(fallbackName, "tool"));
            Object arguments = call.get("arguments");
            String argsText = arguments instanceof String text ? text
                    : (arguments != null ? displayJson.apply(arguments)
                    : StringUtils.substringAfter(StringUtils.defaultString(part.payload()), "\u0000"));
            payload.put("id", modelId);
            payload.put("toolCallId", modelId);
            payload.put("type", "function");
            payload.put("name", name);
            payload.put("arguments", argsText);
            parts.add(new ConversationViewSnapshot.ViewPart(part.partId(), "tool_call",
                    displayJson.apply(payload), false, true));
        }
    }

    private static void appendToolResponses(List<ConversationViewSnapshot.ViewPart> parts, Object rawResponses,
                                            MessageFact message, Map<String, String> modelCallIds,
                                            Function<Object, String> displayJson) {
        List<PartFact> canonical = message.parts().stream()
                .filter(part -> "tool_result".equals(part.kind())).toList();
        List<?> responses = rawResponses instanceof List<?> list ? list : List.of();
        for (int index = 0; index < CollectionUtils.size(canonical); index++) {
            PartFact part = canonical.get(index);
            String modelId = modelCallIds.get(part.partId());
            if (StringUtils.isBlank(modelId)) {
                throw new AiStateUnavailableException(
                        "canonical tool_result missing model toolCallId partId=" + part.partId());
            }
            Map<?, ?> response = index < CollectionUtils.size(responses)
                    && responses.get(index) instanceof Map<?, ?> map ? map : Map.of();
            Map<String, Object> payload = copyMap(response);
            payload.put("id", modelId);
            payload.put("toolCallId", modelId);
            parts.add(new ConversationViewSnapshot.ViewPart(part.partId(), "tool_result",
                    displayJson.apply(payload), false, true));
        }
    }

    private static void appendFallbackToolCalls(List<ConversationViewSnapshot.ViewPart> parts, Object rawCalls,
                                                Function<Object, String> displayJson) {
        if (!(rawCalls instanceof List<?> calls)) {
            return;
        }
        for (Object rawCall : calls) {
            if (rawCall instanceof Map<?, ?> call) {
                String id = StringUtils.defaultIfBlank(stringOf(call.get("id")), "tool-call");
                Map<String, Object> payload = copyMap(call);
                if (StringUtils.isBlank(stringOf(call.get("id")))) {
                    payload.put("id", id);
                }
                parts.add(new ConversationViewSnapshot.ViewPart(id, "tool_call",
                        displayJson.apply(payload), false, true));
            }
        }
    }

    private static Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(Objects.toString(key, "null"), value));
        return copy;
    }

    private static void appendFallbackToolResponses(List<ConversationViewSnapshot.ViewPart> parts,
                                                    Object rawResponses,
                                                    Function<Object, String> displayJson) {
        if (!(rawResponses instanceof List<?> responses)) {
            return;
        }
        for (Object rawResponse : responses) {
            if (rawResponse instanceof Map<?, ?> response) {
                String id = StringUtils.defaultIfBlank(stringOf(response.get("id")), "tool-result");
                Map<String, Object> payload = copyMap(response);
                payload.putIfAbsent("id", id);
                payload.putIfAbsent("toolCallId", id);
                parts.add(new ConversationViewSnapshot.ViewPart(id, "tool_result",
                        displayJson.apply(payload), false, true));
            }
        }
    }

    private static Map<String, Object> metadataOf(Map<String, Object> item) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        item.forEach((key, value) -> {
            if (!"type".equals(key) && !"text".equals(key) && !"entryId".equals(key)
                    && !"runId".equals(key) && !"toolCalls".equals(key) && !"toolResponses".equals(key)) {
                metadata.put(key, value);
            }
        });
        return metadata;
    }

    private static ConversationViewSnapshot.ViewMessage mergeMappedView(
            MessageFact message, ConversationViewSnapshot.ViewMessage view,
            List<ConversationViewSnapshot.ViewPart> artifacts) {
        if (view == null) {
            List<ConversationViewSnapshot.ViewPart> parts = !artifacts.isEmpty()
                    ? artifacts : fallbackParts(message);
            if (parts.isEmpty()) {
                return null;
            }
            return new ConversationViewSnapshot.ViewMessage(message.messageId(),
                    StringUtils.upperCase(StringUtils.defaultString(message.role()), Locale.ROOT),
                    "CLOSED", parts, message.metadata());
        }
        if (artifacts.isEmpty()) {
            return view;
        }
        List<ConversationViewSnapshot.ViewPart> merged = new ArrayList<>(view.parts());
        for (ConversationViewSnapshot.ViewPart part : artifacts) {
            boolean exists = merged.stream().anyMatch(existing -> Objects.equals(existing.partId(), part.partId()));
            if (!exists) {
                merged.add(part);
            }
        }
        return view.withParts(merged);
    }

    private static List<ConversationViewSnapshot.ViewPart> fallbackParts(MessageFact message) {
        if (message.parts().isEmpty()) {
            return List.of();
        }
        List<ConversationViewSnapshot.ViewPart> parts = new ArrayList<>();
        for (PartFact part : message.parts()) {
            parts.add(new ConversationViewSnapshot.ViewPart(part.partId(), part.kind(),
                    StringUtils.defaultString(part.payload()), false, true));
        }
        return parts;
    }

    private static Map<String, String> toolCallNames(TurnFact turn) {
        Map<String, String> names = new LinkedHashMap<>();
        for (MessageFact message : turn.messages()) {
            for (PartFact part : message.parts()) {
                if (!"tool_call".equals(part.kind())) {
                    continue;
                }
                String payload = StringUtils.defaultString(part.payload());
                int separator = payload.indexOf('\u0000');
                String name = separator < 0 ? "tool" : payload.substring(0, separator);
                names.putIfAbsent(part.partId(), StringUtils.defaultIfBlank(name, "tool"));
            }
        }
        return names;
    }

    private static Map<String, ArtifactRef> resolveArtifactRefs(String conversationId, TurnFact turn,
                                                                ConversationFactStore facts) {
        Set<String> fields = new LinkedHashSet<>();
        for (MessageFact message : turn.messages()) {
            for (PartFact part : message.parts()) {
                if ("artifact_ref".equals(part.kind())) {
                    fields.add(ArtifactRef.pointerField(part.payload()));
                }
            }
        }
        if (fields.isEmpty()) {
            return Map.of();
        }
        return facts.findArtifactRefs(conversationId, fields);
    }

    private static List<ConversationViewSnapshot.ViewPart> artifactParts(
            MessageFact message, Map<String, String> callNames, Map<String, String> modelCallIds,
            Map<String, ArtifactRef> refs, Function<Object, String> displayJson) {
        List<ConversationViewSnapshot.ViewPart> parts = new ArrayList<>();
        for (PartFact part : message.parts()) {
            if (!"artifact_ref".equals(part.kind())) {
                continue;
            }
            String modelId = modelCallIds.get(part.partId());
            if (StringUtils.isBlank(modelId)) {
                throw new AiStateUnavailableException(
                        "canonical artifact_ref missing model toolCallId partId=" + part.partId());
            }
            String field = ArtifactRef.pointerField(part.payload());
            ArtifactRef ref = refs.get(field);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", modelId);
            payload.put("toolCallId", modelId);
            payload.put("name", callNames.getOrDefault(part.partId(), "tool"));
            payload.put("responseData", ref == null ? StringUtils.defaultString(part.payload()) : ref.summary());
            Map<String, Object> artifactRef = new LinkedHashMap<>();
            if (ref != null) {
                artifactRef.put("artifactId", ref.artifactId());
                artifactRef.put("version", ref.version());
                artifactRef.put("sha256", ref.sha256());
                artifactRef.put("name", ref.name());
                artifactRef.put("mime", ref.mime());
                artifactRef.put("size", ref.size());
                artifactRef.put("summary", ref.summary());
                artifactRef.put("preview", ref.preview());
                artifactRef.put("verifiable", ref.isVerifiable());
            } else {
                artifactRef.putAll(readPointer(part.payload()));
            }
            payload.put("artifactRef", artifactRef);
            parts.add(new ConversationViewSnapshot.ViewPart(part.partId(), "tool_result",
                    displayJson.apply(payload), false, true));
        }
        return parts;
    }

    private static Map<String, Object> readPointer(String payload) {
        try {
            Map<String, Object> pointer = ProtocolJson.MAP_READER.readValue(payload);
            return pointer == null ? Map.of() : pointer;
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("artifact_ref pointer invalid", ex);
        }
    }

    private List<ConversationViewSnapshot.ViewPendingCard> pendingCards(List<PendingCardFact> pendingFacts) {
        List<ConversationViewSnapshot.ViewPendingCard> cards = new ArrayList<>(pendingFacts.size());
        for (PendingCardFact fact : pendingFacts) {
            cards.add(new ConversationViewSnapshot.ViewPendingCard(fact.cardId(), fact.type(), fact.runId(),
                    fact.turnId(), fact.schemaVersion(), fact.version(), fact.status().name(),
                    fact.decision(), fact.toolCallId(), fact.createdAtMs()));
        }
        return cards;
    }

    private void mergeActiveEvents(List<ConversationViewSnapshot.ViewMessage> messages,
                                   List<ConversationDelta> deltas) {
        Map<String, MutableMessage> active = new LinkedHashMap<>();
        for (ConversationDelta delta : deltas) {
            if (StringUtils.isBlank(delta.messageId())) {
                continue;
            }
            if (containsMessage(messages, delta.messageId())) {
                continue;
            }
            MutableMessage message = active.computeIfAbsent(delta.messageId(),
                    id -> new MutableMessage(id, roleOf(delta)));
            applyDelta(message, delta);
        }
        List<MutableMessage> ordered = new ArrayList<>(active.values());
        ordered.sort(Comparator.comparingLong(item -> activeOrderKey(item.messageId)));
        for (MutableMessage message : ordered) {
            messages.add(message.toViewMessage());
        }
    }

    private static long activeOrderKey(String messageId) {
        int marker = Strings.CS.lastIndexOf(messageId, ":m");
        if (marker < 0) {
            return Long.MAX_VALUE;
        }
        String suffix = StringUtils.substring(messageId, marker + 2);
        String digits = StringUtils.substringBefore(suffix, ":");
        if (!StringUtils.isNumeric(digits)) {
            return Long.MAX_VALUE;
        }
        long parsed = NumberUtils.toLong(digits, Long.MIN_VALUE);
        if (parsed < 0L) {
            throw new NumberFormatException("message sequence invalid or overflow: " + messageId);
        }
        if (parsed > Long.MAX_VALUE / 2L) {
            throw new NumberFormatException("message sequence overflow: " + messageId);
        }
        long base = parsed * 2L;
        return Strings.CS.startsWith(suffix, digits + ":r") ? base + 1L : base;
    }

    private boolean containsMessage(List<ConversationViewSnapshot.ViewMessage> messages, String messageId) {
        return messages.stream().anyMatch(item -> Objects.equals(messageId, item.messageId()));
    }

    private String roleOf(ConversationDelta delta) {
        String role = stringOf(delta.payload().get("role"));
        return StringUtils.defaultIfBlank(role, "ASSISTANT");
    }

    private void applyDelta(MutableMessage message, ConversationDelta delta) {
        if ("full".equals(delta.replay())) {
            message.parts.clear();
        }
        if (delta.closed() != null) {
            message.closed = delta.closed();
        }
        if (StringUtils.isBlank(delta.partId())) {
            return;
        }
        ConversationViewSnapshot.ViewPart existing = message.findPart(delta.partId());
        String kind = StringUtils.defaultIfBlank(stringOf(delta.payload().get("partKind")),
                existing == null ? "text" : existing.kind());
        boolean toolPart = Strings.CI.contains(kind, "tool");
        String payload = toolPart
                && (hasToolIdentity(delta.payload()) || hasToolIdentity(
                existing == null ? Map.of() : parseJsonObject(existing.payload())))
                ? nextToolPayload(existing, delta.payload())
                : nextPayload(existing, delta, "delta".equals(delta.replay()));
        boolean open = delta.open() != null ? delta.open() : existing == null || existing.open();
        boolean closed = delta.closed() != null ? delta.closed() : existing != null && existing.closed();
        ConversationViewSnapshot.ViewPart next = new ConversationViewSnapshot.ViewPart(
                delta.partId(), kind, payload, open, closed);
        message.putPart(next);
    }

    private String nextToolPayload(ConversationViewSnapshot.ViewPart existing, Map<String, Object> deltaPayload) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (existing != null) {
            merged.putAll(parseJsonObject(existing.payload()));
        }
        merged.putAll(deltaPayload);
        Object toolCallId = merged.get("toolCallId");
        if (toolCallId instanceof String id && StringUtils.isNotBlank(id)) {
            merged.put("id", id);
        } else if (merged.get("id") instanceof String id && StringUtils.isNotBlank(id)) {
            merged.put("toolCallId", id);
        }
        return json(merged);
    }

    private static boolean hasToolIdentity(Map<String, Object> payload) {
        return payload.get("toolCallId") instanceof String toolCallId && StringUtils.isNotBlank(toolCallId)
                || payload.get("id") instanceof String id && StringUtils.isNotBlank(id);
    }

    private static Map<String, Object> parseJsonObject(String raw) {
        if (!Strings.CS.startsWith(StringUtils.trim(StringUtils.defaultString(raw)), "{")) {
            return Map.of();
        }
        try {
            return ProtocolJson.MAP_READER.readValue(raw);
        } catch (JsonProcessingException ex) {
            log.warn("invalid snapshot tool payload JSON chars={}", StringUtils.length(raw), ex);
            return Map.of();
        }
    }

    private String nextPayload(ConversationViewSnapshot.ViewPart existing, ConversationDelta delta,
                               boolean continuation) {
        String deltaText = stringOf(delta.payload().get("delta"));
        if (StringUtils.isNotEmpty(deltaText)) {
            return StringUtils.defaultString(existing == null ? null : existing.payload()) + deltaText;
        }
        String content = stringOf(delta.payload().get("content"));
        if (content != null) {
            return continuation && existing != null
                    ? StringUtils.defaultString(existing.payload()) + content : content;
        }
        String text = stringOf(delta.payload().get("text"));
        if (text != null) {
            return continuation && existing != null
                    ? StringUtils.defaultString(existing.payload()) + text : text;
        }
        return existing == null ? "" : StringUtils.defaultString(existing.payload());
    }

    private static String stringOf(Object value) {
        if (value == null) {
            return null;
        }
        return String.valueOf(value);
    }

    private static String json(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            log.warn("failed to serialize snapshot projection value type={}",
                    value == null ? "null" : value.getClass().getSimpleName(), ex);
            throw new AiStateUnavailableException("failed to serialize snapshot projection value", ex);
        }
    }

    private static final class MutableMessage {

        private final String messageId;

        private final String role;

        private final List<ConversationViewSnapshot.ViewPart> parts = new ArrayList<>();

        private boolean closed;

        private MutableMessage(String messageId, String role) {
            this.messageId = messageId;
            this.role = role;
        }

        private MutableMessage(String messageId, String role, List<ConversationViewSnapshot.ViewPart> initial) {
            this(messageId, role);
            if (initial != null) {
                this.parts.addAll(initial);
            }
        }

        private ConversationViewSnapshot.ViewPart findPart(String partId) {
            for (ConversationViewSnapshot.ViewPart part : this.parts) {
                if (Objects.equals(partId, part.partId())) {
                    return part;
                }
            }
            return null;
        }

        private void putPart(ConversationViewSnapshot.ViewPart next) {
            for (int index = 0; index < this.parts.size(); index++) {
                if (Objects.equals(next.partId(), this.parts.get(index).partId())) {
                    this.parts.set(index, next);
                    return;
                }
            }
            this.parts.add(next);
        }

        private ConversationViewSnapshot.ViewMessage toViewMessage() {
            return new ConversationViewSnapshot.ViewMessage(this.messageId, this.role,
                    this.closed ? "CLOSED" : "STREAMING", this.parts, Map.of());
        }
    }
}
