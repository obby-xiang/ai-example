package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话事件写入候选（B6 Batch1）。{@code snapshotBase} 是调用方按同一投影规则物化的
 * 全量快照；服务端 Lua 在归档事件时同拍写入 {@code coveredSeq} 与低水位。
 */
public record ConversationEventCandidate(
        @JsonProperty("conversationId") String conversationId,
        @JsonProperty("runId") String runId,
        @JsonProperty("runEpoch") long runEpoch,
        @JsonProperty("claimFence") long claimFence,
        @JsonProperty("eventId") String eventId,
        @JsonProperty("version") long version,
        @JsonProperty("kind") String kind,
        @JsonProperty("payload") Map<String, Object> payload,
        @JsonProperty("replay") String replay,
        @JsonProperty("messageId") String messageId,
        @JsonProperty("partId") String partId,
        @JsonProperty("open") Boolean open,
        @JsonProperty("closed") Boolean closed,
        @JsonProperty("baseCoveredSeq") long baseCoveredSeq,
        @JsonProperty("snapshotBase") ConversationViewSnapshot snapshotBase) {

    public ConversationEventCandidate {
        payload = payload == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }
}
