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
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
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
            Map<String, ArtifactRef> artifactRefs = resolveArtifactRefs(conversationId, turn, facts);
            for (MessageFact message : turn.messages()) {
                Map<String, Object> item = byEntryId.remove(message.messageId());
                ConversationViewSnapshot.ViewMessage view = item == null ? null : toViewMessage(item, displayJson);
                List<ConversationViewSnapshot.ViewPart> artifacts =
                        artifactParts(message, callNames, artifactRefs, displayJson);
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
        appendToolCalls(parts, item.get("toolCalls"), displayJson);
        appendToolResponses(parts, item.get("toolResponses"), displayJson);
        return new ConversationViewSnapshot.ViewMessage(messageId, role, "CLOSED", parts, metadataOf(item));
    }

    private static void appendToolCalls(List<ConversationViewSnapshot.ViewPart> parts, Object rawCalls,
                                        Function<Object, String> displayJson) {
        if (!(rawCalls instanceof List<?> calls)) {
            return;
        }
        for (Object rawCall : calls) {
            if (rawCall instanceof Map<?, ?> call) {
                String id = StringUtils.defaultIfBlank(stringOf(call.get("id")), "tool-call");
                String name = StringUtils.defaultIfBlank(stringOf(call.get("name")), "tool");
                Object arguments = call.get("arguments");
                String argsText = arguments instanceof String text ? text : displayJson.apply(arguments);
                parts.add(new ConversationViewSnapshot.ViewPart(id, "tool_call",
                        StringUtils.join(List.of(name, StringUtils.defaultString(argsText)), '\u0000'),
                        false, true));
            }
        }
    }

    private static void appendToolResponses(List<ConversationViewSnapshot.ViewPart> parts, Object rawResponses,
                                            Function<Object, String> displayJson) {
        if (!(rawResponses instanceof List<?> responses)) {
            return;
        }
        for (Object rawResponse : responses) {
            if (rawResponse instanceof Map<?, ?> response) {
                String id = StringUtils.defaultIfBlank(stringOf(response.get("id")), "tool-result");
                parts.add(new ConversationViewSnapshot.ViewPart("tool_result:" + id, "tool_result",
                        displayJson.apply(response), false, true));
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
            MessageFact message, Map<String, String> callNames, Map<String, ArtifactRef> refs,
            Function<Object, String> displayJson) {
        List<ConversationViewSnapshot.ViewPart> parts = new ArrayList<>();
        for (PartFact part : message.parts()) {
            if (!"artifact_ref".equals(part.kind())) {
                continue;
            }
            String field = ArtifactRef.pointerField(part.payload());
            ArtifactRef ref = refs.get(field);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", part.partId());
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
            parts.add(new ConversationViewSnapshot.ViewPart("tool_result:" + part.partId(), "tool_result",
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
        for (MutableMessage message : active.values()) {
            messages.add(message.toViewMessage());
        }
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
        String payload = nextPayload(existing, delta, "delta".equals(delta.replay()));
        boolean open = delta.open() != null ? delta.open() : existing == null || existing.open();
        boolean closed = delta.closed() != null ? delta.closed() : existing != null && existing.closed();
        ConversationViewSnapshot.ViewPart next = new ConversationViewSnapshot.ViewPart(
                delta.partId(), kind, payload, open, closed);
        message.putPart(next);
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
