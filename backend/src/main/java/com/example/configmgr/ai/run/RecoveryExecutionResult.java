package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.PendingStatus;

/**
 * 恢复执行类端点（stop/expire/后续 confirm）的统一结果。
 *
 * <p>{@code outcome} 是业务结局（如 CANCELLED/EXPIRED/ALREADY_TERMINAL/NOT_FOUND/UNAVAILABLE），
 * {@code code} 为可选的稳定错误/说明码；卡相关字段只描述本次实际收口的卡。
 */
public record RecoveryExecutionResult(String outcome, String code, String conversationId, String runId,
                                      String newRunId, String cardId, PendingStatus cardStatus) {

    public boolean isSettled() {
        return "CANCELLED".equals(this.outcome) || "EXPIRED".equals(this.outcome)
                || "ALREADY_TERMINAL".equals(this.outcome) || "NOT_FOUND".equals(this.outcome);
    }

    public static RecoveryExecutionResult of(String outcome, String code, String conversationId, String runId) {
        return new RecoveryExecutionResult(outcome, code, conversationId, runId, null, null, null);
    }
}
