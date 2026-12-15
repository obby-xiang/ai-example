package com.example.configmgr.ai.fact;

/**
 * 待决卡写入事实。原始 tool_call 参数不在此模型内，避免进入模型投影。
 */
public record PendingCardFact(String cardId, String type, String runId, String turnId,
                              int schemaVersion, int version, PendingStatus status,
                              String decision, String toolCallId, long createdAtMs) {

    public PendingCardFact(String cardId, String type, String runId, String turnId,
                           int version, PendingStatus status, long createdAtMs) {
        this(cardId, type, runId, turnId, 1, version, status, null, null, createdAtMs);
    }

    public PendingCardFact withStatus(PendingStatus next, String nextDecision) {
        return new PendingCardFact(this.cardId, this.type, this.runId, this.turnId,
                this.schemaVersion, this.version, next, nextDecision, this.toolCallId,
                this.createdAtMs);
    }
}
