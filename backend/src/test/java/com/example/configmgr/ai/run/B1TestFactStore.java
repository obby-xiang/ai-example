package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.TurnFact;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 测试用进程内 B1 存储替身：seed 历史、记录 append/putPending，供真实服务读取 projection。
 */
public class B1TestFactStore extends ConversationFactStore {

    private final Map<String, List<TurnFact>> turns = new ConcurrentHashMap<>();

    private final Map<String, List<PendingCard>> pending = new ConcurrentHashMap<>();

    private final List<TurnFact> appendedTurns = new ArrayList<>();

    private final List<PendingCardFact> appendedPending = new ArrayList<>();

    private volatile boolean degraded;

    public B1TestFactStore() {
        super(null, new AiProperties(), Clock.systemUTC(),
                org.mockito.Mockito.mock(com.example.configmgr.ai.session.SessionDueIndex.class));
    }

    /**
     * 清空进程内事实表（同一用例内多次 seed 时保持“最后一次 seed 即当前事实”语义）。
     */
    public void reset() {
        this.turns.clear();
        this.pending.clear();
        this.appendedTurns.clear();
        this.appendedPending.clear();
        this.degraded = false;
    }

    public void setDegraded(boolean degraded) {
        this.degraded = degraded;
    }

    @Override
    public ConversationSnapshot load(String conversationId) {
        List<TurnFact> current = turns.get(conversationId);
        if (current == null) {
            return ConversationSnapshot.empty(conversationId);
        }
        Instant now = Instant.now();
        long epoch = current.stream().mapToLong(TurnFact::epoch).max().orElse(0L) + 1L;
        return new ConversationSnapshot(conversationId, 1L, 101L, now, now, now,
                "ACTIVE", 1, epoch, current, null, List.of(), this.degraded);
    }

    @Override
    public ConversationSnapshot loadTail(String conversationId, int maxTurns) {
        return load(conversationId);
    }

    @Override
    public ConversationSnapshot loadTail(String conversationId, int maxTurns,
                                         java.util.Set<String> requiredTurnIds) {
        return load(conversationId);
    }

    @Override
    public void create(String conversationId, Instant createdAt) {
        turns.putIfAbsent(conversationId, new ArrayList<>());
    }

    @Override
    public long currentEpoch(String conversationId) {
        return Math.max(1L, load(conversationId).epoch());
    }

    @Override
    public long currentFactVersion(String conversationId) {
        return Math.max(1L, load(conversationId).epoch());
    }

    @Override
    public long append(String conversationId, TurnFact turn) {
        long currentEpoch = load(conversationId).epoch();
        List<TurnFact> current = turns.computeIfAbsent(conversationId, key -> new ArrayList<>());
        String requestId = turn.clientRequestId();
        for (TurnFact existing : current) {
            if (StringUtils.isNotBlank(requestId) && StringUtils.equals(requestId, existing.clientRequestId())) {
                return currentEpoch;
            }
            if (StringUtils.equals(existing.turnId(), turn.turnId())) {
                return currentEpoch;
            }
        }
        TurnFact stored = turn.withEpoch(currentEpoch).withTurnSeq(currentEpoch);
        current.add(stored);
        appendedTurns.add(stored);
        return currentEpoch + 1L;
    }

    /**
     * 同一 turnId 的完整替换：保留既有 turnSeq，重复替换不递增；语义与生产
     * {@code ConversationFactStore.replaceTurn} 对齐。
     */
    @Override
    public long replaceTurn(String conversationId, TurnFact turn) {
        long currentEpoch = load(conversationId).epoch();
        List<TurnFact> current = turns.computeIfAbsent(conversationId, key -> new ArrayList<>());
        TurnFact existing = current.stream()
                .filter(item -> StringUtils.equals(item.turnId(), turn.turnId()))
                .findFirst().orElse(null);
        long seq = existing == null ? currentEpoch : existing.turnSeq();
        TurnFact stored = turn.withEpoch(currentEpoch).withTurnSeq(seq);
        current.removeIf(item -> StringUtils.equals(item.turnId(), turn.turnId()));
        current.add(stored);
        appendedTurns.add(stored);
        return currentEpoch + 1L;
    }

    @Override
    public long replaceTurn(String conversationId, TurnFact turn, ClaimToken claim) {
        return replaceTurn(conversationId, turn);
    }

    @Override
    public long putPending(String conversationId, PendingCardFact card, long expectedEpoch, ClaimToken claim) {
        List<PendingCard> current = pending.computeIfAbsent(conversationId, key -> new ArrayList<>());
        current.removeIf(existing -> existing.id().equals(card.cardId()));
        current.add(new PendingCard(card.cardId(), card.type(), card.status(), card.turnId()));
        appendedPending.add(card);
        return expectedEpoch + 1L;
    }

    @Override
    public List<PendingCard> listPending(String conversationId) {
        return List.copyOf(pending.getOrDefault(conversationId, List.of()));
    }

    private final java.util.concurrent.atomic.AtomicLong seedSeq = new java.util.concurrent.atomic.AtomicLong();

    public void seedHistory(String sessionId, String turnId, List<Message> history) {
        create(sessionId, Instant.now());
        String uniqueTurnId = turnId + "#" + this.seedSeq.incrementAndGet() + "-" + System.nanoTime();
        MessageTurnFactAdapter.AdaptedTurn adapted = new MessageTurnFactAdapter().adapt(uniqueTurnId,
                load(sessionId).epoch(), uniqueTurnId, "DONE", Instant.now(), history);
        append(sessionId, adapted.turn());
    }

    public List<TurnFact> turns(String sessionId) {
        return List.copyOf(turns.getOrDefault(sessionId, List.of()));
    }

    public List<TurnFact> appendedTurns() {
        return List.copyOf(appendedTurns);
    }

    public List<PendingCardFact> appendedPending() {
        return List.copyOf(appendedPending);
    }

    public Map<String, List<TurnFact>> allTurns() {
        return new LinkedHashMap<>(turns);
    }

    /**
     * 把 B1 {@link TurnFact} 还原成 Spring AI 消息历史；连续的单调用 assistant 事实会合并回
     * 一条多 tool_call assistant，供测试继续按 {@code List<Message>} 断言。
     */
    public static List<Message> messagesOf(TurnFact turn) {
        List<Message> out = new ArrayList<>();
        AssistantMessage.Builder pendingAssistant = null;
        List<AssistantMessage.ToolCall> pendingCalls = null;
        Map<String, Object> pendingMetadata = Map.of();
        StringBuilder pendingText = new StringBuilder();
        for (MessageFact message : turn.messages()) {
            boolean hasCall = message.parts().stream().anyMatch(part -> "tool_call".equals(part.kind()));
            if ("assistant".equals(message.role()) && hasCall) {
                if (pendingAssistant == null) {
                    pendingAssistant = AssistantMessage.builder();
                    pendingCalls = new ArrayList<>();
                    pendingMetadata = message.metadata();
                }
                for (PartFact part : message.parts()) {
                    if ("text".equals(part.kind())) {
                        pendingText.append(StringUtils.defaultString(part.payload()));
                    } else if ("tool_call".equals(part.kind())) {
                        String payload = StringUtils.defaultString(part.payload());
                        int separator = payload.indexOf('\u0000');
                        pendingCalls.add(new AssistantMessage.ToolCall(toolCallIdOf(message, part), "function",
                                separator < 0 ? "tool" : payload.substring(0, separator),
                                separator < 0 ? payload : payload.substring(separator + 1)));
                    }
                }
                continue;
            }
            flushAssistant(out, pendingAssistant, pendingText, pendingCalls, pendingMetadata);
            pendingAssistant = null;
            pendingCalls = null;
            pendingMetadata = Map.of();
            pendingText = new StringBuilder();
            if ("tool".equals(message.role())) {
                List<ToolResponseMessage.ToolResponse> responses = message.parts().stream()
                        .filter(part -> "tool_result".equals(part.kind()))
                        .map(part -> new ToolResponseMessage.ToolResponse(toolCallIdOf(message, part), "tool",
                                part.payload()))
                        .toList();
                out.add(ToolResponseMessage.builder().responses(responses).build());
            } else {
                String text = message.parts().stream()
                        .filter(part -> "text".equals(part.kind()))
                        .map(part -> StringUtils.defaultString(part.payload()))
                        .reduce("", String::concat);
                if ("assistant".equals(message.role())) {
                    AssistantMessage.Builder builder = AssistantMessage.builder().content(text);
                    if (!message.metadata().isEmpty()) {
                        builder.properties(message.metadata());
                    }
                    out.add(builder.build());
                } else {
                    out.add(new UserMessage(text));
                }
            }
        }
        flushAssistant(out, pendingAssistant, pendingText, pendingCalls, pendingMetadata);
        return out;
    }

    private static String toolCallIdOf(MessageFact message, PartFact part) {
        Object toolCallId = message == null || message.metadata() == null ? null
                : message.metadata().get(MessageTurnFactAdapter.TOOL_CALL_ID_KEY);
        return toolCallId instanceof String value && StringUtils.isNotBlank(value) ? value : part.partId();
    }

    private static void flushAssistant(List<Message> out, AssistantMessage.Builder builder, StringBuilder text,
                                       List<AssistantMessage.ToolCall> calls, Map<String, Object> metadata) {
        if (builder == null) {
            return;
        }
        builder.content(text.toString());
        if (calls != null && !calls.isEmpty()) {
            builder.toolCalls(calls);
        }
        if (metadata != null && !metadata.isEmpty()) {
            builder.properties(metadata);
        }
        out.add(builder.build());
    }
}
