package com.example.configmgr.ai.fact;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * 摘要派生视图（同键 activeId + v:&lt;summaryId&gt; 存储，仅 ACTIVE/SUPERSEDED 两态）。
 */
public record SummaryView(
        @JsonProperty("summaryId") String summaryId,
        @JsonProperty("version") long version,
        @JsonProperty("summaryCoveredSeq") long summaryCoveredSeq,
        @JsonProperty("coveredHash") String coveredHash,
        @JsonProperty("model") String model,
        @JsonProperty("promptVersion") String promptVersion,
        @JsonProperty("status") String status,
        @JsonProperty("inputTokens") long inputTokens,
        @JsonProperty("outputTokens") long outputTokens,
        @JsonProperty("createdAt") Instant createdAt,
        @JsonProperty("reason") String reason,
        @JsonProperty("content") String content) {

    public static final String ACTIVE = "ACTIVE";

    public static final String SUPERSEDED = "SUPERSEDED";
}
