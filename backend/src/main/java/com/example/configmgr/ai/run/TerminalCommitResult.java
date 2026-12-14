package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * TerminalCommit 成功（或精确重放）结果；四件与终帧在同一同槽 Lua 内完成。
 */
public record TerminalCommitResult(
        @JsonProperty("conversationId") String conversationId,
        @JsonProperty("runId") String runId,
        @JsonProperty("terminalEventId") String terminalEventId,
        @JsonProperty("terminalOutcome") String terminalOutcome,
        @JsonProperty("eventSeq") long eventSeq,
        @JsonProperty("coveredSeq") long coveredSeq,
        @JsonProperty("version") long version,
        @JsonProperty("lowSeq") long lowSeq,
        @JsonProperty("factEpoch") long factEpoch,
        @JsonProperty("factVersion") long factVersion,
        @JsonProperty("turnSeq") long turnSeq,
        @JsonProperty("duplicate") boolean duplicate) {
}
