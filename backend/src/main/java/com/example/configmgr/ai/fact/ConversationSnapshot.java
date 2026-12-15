package com.example.configmgr.ai.fact;

import java.time.Instant;
import java.util.List;

/**
 * 一次会话的只读事实快照。未知会话或跨租户/用户访问返回 {@link #empty(String)}。
 */
public record ConversationSnapshot(String conversationId, long tenantId, long userId,
                                   Instant createdAt, Instant lastUserActivityAt, Instant expiresAt,
                                   String state, int schemaVersion, long epoch,
                                   List<TurnFact> turns, SummaryView summaryView,
                                   List<FeedbackFact> feedback, boolean degraded) {

    public ConversationSnapshot {
        turns = turns == null ? List.of() : List.copyOf(turns);
        feedback = feedback == null ? List.of() : List.copyOf(feedback);
    }

    public static ConversationSnapshot empty(String conversationId) {
        return new ConversationSnapshot(conversationId, 0L, 0L, null, null, null,
                null, 0, 0L, List.of(), null, List.of(), false);
    }

    public boolean exists() {
        return this.tenantId > 0L;
    }
}
