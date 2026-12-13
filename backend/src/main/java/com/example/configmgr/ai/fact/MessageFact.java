package com.example.configmgr.ai.fact;

import java.util.List;

/**
 * 一条消息事实。{@code messageSeq} 在会话内单调，FINAL 后不可变。
 */
public record MessageFact(String messageId, long messageSeq, String role, String status,
                          List<PartFact> parts) {

    public MessageFact {
        parts = parts == null ? List.of() : List.copyOf(parts);
    }

    public MessageFact withMessageSeq(long seq) {
        return new MessageFact(this.messageId, seq, this.role, this.status, this.parts);
    }
}
