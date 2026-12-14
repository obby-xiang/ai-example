package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 会话事件归档结果；{@code deltaJson} 与 Stream 实际归档字段同源，可直接用于实时扇出与 wake。
 */
public record AppendResult(
        @JsonProperty("conversationId") String conversationId,
        @JsonProperty("runId") String runId,
        @JsonProperty("eventId") String eventId,
        @JsonProperty("eventSeq") long eventSeq,
        @JsonProperty("version") long version,
        @JsonProperty("coveredSeq") long coveredSeq,
        @JsonProperty("lowSeq") long lowSeq,
        @JsonProperty("duplicate") boolean duplicate,
        @JsonProperty("deltaJson") String deltaJson) {
}
