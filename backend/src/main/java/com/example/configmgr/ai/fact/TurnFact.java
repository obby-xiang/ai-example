package com.example.configmgr.ai.fact;

import java.time.Instant;
import java.util.List;

/**
 * 一轮对话的事实。{@code turnSeq} 由存储原子分配；{@code epoch} 为调用方从
 * {@code load}/{@code currentEpoch} 取得的当前代次，0 永远非法；{@code clientRequestId}
 * 用于 {@code (conversationId, clientRequestId)} 幂等。
 */
public record TurnFact(String turnId, long turnSeq, long epoch, String clientRequestId,
                       Instant startedAt, String status, List<MessageFact> messages) {

    public TurnFact {
        if (epoch <= 0L) {
            throw new IllegalArgumentException("epoch must be positive");
        }
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    public TurnFact withTurnSeq(long seq) {
        return new TurnFact(this.turnId, seq, this.epoch, this.clientRequestId,
                this.startedAt, this.status, this.messages);
    }

    public TurnFact withEpoch(long nextEpoch) {
        return new TurnFact(this.turnId, this.turnSeq, nextEpoch, this.clientRequestId,
                this.startedAt, this.status, this.messages);
    }
}
