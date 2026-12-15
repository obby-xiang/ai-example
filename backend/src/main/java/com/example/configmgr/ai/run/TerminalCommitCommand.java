package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.TurnFact;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * 唯一 TerminalCommit 命令：B1 写入门、本 run 卡收口、终态/最终消息/Snapshot/终帧同拍提交。
 */
public record TerminalCommitCommand(
        @JsonProperty("conversationId") String conversationId,
        @JsonProperty("runId") String runId,
        @JsonProperty("runEpoch") long runEpoch,
        @JsonProperty("claimFence") long claimFence,
        @JsonProperty("claimOwnerToken") String claimOwnerToken,
        @JsonProperty("runLeaseOwner") String runLeaseOwner,
        @JsonProperty("terminalOutcome") String terminalOutcome,
        @JsonProperty("terminalEventId") String terminalEventId,
        @JsonProperty("version") long version,
        @JsonProperty("expectedFactEpoch") long expectedFactEpoch,
        @JsonProperty("expectedFactVersion") long expectedFactVersion,
        @JsonProperty("baseCoveredSeq") long baseCoveredSeq,
        @JsonProperty("finalTurn") TurnFact finalTurn,
        @JsonProperty("settlements") List<CardSettlement> settlements,
        @JsonProperty("snapshotBase") ConversationViewSnapshot snapshotBase,
        @JsonProperty("terminalPayload") Map<String, Object> terminalPayload) {

    public TerminalCommitCommand {
        settlements = List.copyOf(settlements == null ? List.of() : settlements);
        terminalPayload = terminalPayload == null ? Map.of() : Map.copyOf(terminalPayload);
    }

    /**
     * 本 run 卡收口命令：PENDING 卡按终态收口；已终态卡以 status/version 精确匹配的 settlement 用于一致性校验与 receipt 重放。
     */
    public record CardSettlement(
            @JsonProperty("cardId") String cardId,
            @JsonProperty("expectedVersion") int expectedVersion,
            @JsonProperty("status") String status,
            @JsonProperty("decision") String decision) {
    }
}
