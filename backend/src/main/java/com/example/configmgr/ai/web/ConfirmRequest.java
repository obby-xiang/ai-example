package com.example.configmgr.ai.web;

import com.example.configmgr.ai.run.ResumeDecision;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * POST /api/ai/confirm 请求体（B3d 版本化决策）。
 *
 * @param conversationId  会话 id（与 runId 自带会话一致）
 * @param runId           进行中那一轮的 runId
 * @param cardId          待决卡 id（B1 PendingCardFact.cardId）
 * @param decision        APPROVE / REJECT / CANCEL
 * @param expectedVersion 调用方读到的卡版本；必须为正
 * @param reason          REJECT/CANCEL 原因（可空）
 * @param context         挂起期最新工作区上下文（可选）
 * @param input           start_export 的完整任务配置/筛选值（仅 APPROVE，可空）
 */
public record ConfirmRequest(@JsonProperty("conversationId") String conversationId,
                             @JsonProperty("runId") String runId,
                             @JsonProperty("cardId") String cardId,
                             @JsonProperty("decision") ResumeDecision decision,
                             @JsonProperty("expectedVersion") Integer expectedVersion,
                             @JsonProperty("reason") String reason,
                             @JsonProperty("context") AiChatRequest.Context context,
                             @JsonProperty("input") ExportJobInput input) {

    public ConfirmRequest {
        if (expectedVersion == null || expectedVersion <= 0) {
            throw new IllegalArgumentException("expectedVersion must be positive");
        }
    }

    @Override
    public String toString() {
        return "ConfirmRequest[conversationId=" + this.conversationId + ", runId=" + this.runId
                + ", cardId=" + this.cardId + ", decision=" + this.decision
                + ", expectedVersion=" + this.expectedVersion + "]";
    }
}
