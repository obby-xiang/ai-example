package com.example.configmgr.ai.web;

import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * POST /api/ai/confirm 请求体（确认门的人工决策）。
 *
 * @param runId      进行中那一轮的 runId（SSE {@code confirm_request} 帧携带）
 * @param toolCallId 待决工具调用 id
 * @param approved   true=放行（执行），false=拒绝（不执行、原因回填）
 * @param reason     拒绝原因（放行时可空），经输入归一化后回填给模型
 * @param context    挂起期的最新工作区上下文（<b>可选</b>；旧客户端不带 = 不更新快照）：
 *                   用户在挂起期间可能已在向导里改了步骤/勾选，续跑前按它更新快照，
 *                   由 {@code TaskSlotResolver} 重算槽位。同一套 {@code ContextFieldGate} 消毒。
 * @param input      start_export 确认时用户刚编辑的完整任务配置、筛选值、revision 与指纹；
 *                   由确认门对照服务端 pending/草案复核，不作为直接授权依据。
 */
public record ConfirmRequest(@JsonProperty("runId") String runId,
                             @JsonProperty("toolCallId") String toolCallId, @JsonProperty("approved") Boolean approved,
                             @JsonProperty("reason") String reason,
                             @JsonProperty("context") AiChatRequest.Context context,
                             @JsonProperty("input") ExportJobInput input) {

    /**
     * 兼容构造器：不带工作区上下文和编辑输入的旧调用点（含既有单测）无需改动。
     */
    public ConfirmRequest(String runId, String toolCallId, Boolean approved, String reason) {
        this(runId, toolCallId, approved, reason, null, null);
    }

    public ConfirmRequest(String runId, String toolCallId, Boolean approved, String reason,
                          AiChatRequest.Context context) {
        this(runId, toolCallId, approved, reason, context, null);
    }

    @Override
    public String toString() {
        return "ConfirmRequest[runId=" + this.runId + ", toolCallId=" + this.toolCallId
                + ", approved=" + this.approved + "]";
    }
}
