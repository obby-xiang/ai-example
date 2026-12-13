package com.example.configmgr.ai.fact;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一条消息事实。{@code messageSeq} 在会话内单调，FINAL 后不可变。
 *
 * <p>
 * {@code metadata} 原样承载 assistant 的协议 metadata（reasoning 全文、stopped、
 * errorCode 等）：不筛选、不改写、不做字符串化，下一次请求由投影逐字恢复。
 */
public record MessageFact(String messageId, long messageSeq, String role, String status,
                          List<PartFact> parts, Map<String, Object> metadata) {

    public MessageFact {
        parts = parts == null ? List.of() : List.copyOf(parts);
        metadata = metadata == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public MessageFact(String messageId, long messageSeq, String role, String status, List<PartFact> parts) {
        this(messageId, messageSeq, role, status, parts, Map.of());
    }

    public MessageFact withMessageSeq(long seq) {
        return new MessageFact(this.messageId, seq, this.role, this.status, this.parts, this.metadata);
    }
}
