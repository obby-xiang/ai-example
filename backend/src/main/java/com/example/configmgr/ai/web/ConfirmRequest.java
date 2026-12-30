package com.example.configmgr.ai.web;

import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * POST /api/ai/confirm 请求体（确认门的人工决策）。
 *
 * @param runId            进行中那一轮的 runId（SSE {@code confirm_request} 帧携带）
 * @param toolCallId       待决工具调用 id
 * @param approved         true=放行（执行），false=拒绝（不执行、原因回填）
 * @param reason           拒绝原因（放行时可空），经输入归一化后回填给模型
 * @param context          当前工作区上下文（<b>PENDING 条目必填</b>）：用户在挂起期间可能已改页面/
 *                         步骤/勾选，续跑前按它更新快照并由 {@code TaskSlotResolver} 重算槽位；
 *                         缺失、空 page 或非法 context 按 400 失败关闭且不执行。非 PENDING 的重复
 *                         请求保持幂等语义、不校验 context。同一套 {@code ContextFieldGate} 消毒。
 * @param input            start_export 确认时用户刚编辑的完整任务配置、筛选值、revision 与指纹；
 *                         由确认门对照服务端 pending/草案复核，不作为直接授权依据。
 * @param importSubmission 仅批准 {@code start_precheck} 时携带的导入准备白名单元数据；
 *                         拒绝/取消及其它工具不得携带或消费该字段。
 * @param reviewSubmission 仅批准 {@code start_review} 时携带的复核人白名单参数；
 *                         拒绝/取消及其它工具不得携带或消费该字段。
 */
public record ConfirmRequest(@JsonProperty("runId") String runId,
                             @JsonProperty("toolCallId") String toolCallId, @JsonProperty("approved") Boolean approved,
                             @JsonProperty("reason") String reason,
                             @JsonProperty("context") AiChatRequest.Context context,
                             @JsonProperty("input") ExportJobInput input,
                             @JsonProperty("importSubmission") ImportPrepareSubmission importSubmission,
                             @JsonProperty("reviewSubmission") ReviewSubmission reviewSubmission) {

    public ConfirmRequest(String runId, String toolCallId, Boolean approved, String reason,
                          AiChatRequest.Context context, ExportJobInput input) {
        this(runId, toolCallId, approved, reason, context, input, null, null);
    }

    public ConfirmRequest(String runId, String toolCallId, Boolean approved, String reason,
                          AiChatRequest.Context context, ExportJobInput input,
                          ImportPrepareSubmission importSubmission) {
        this(runId, toolCallId, approved, reason, context, input, importSubmission, null);
    }

    @Override
    public String toString() {
        return "ConfirmRequest[runId=" + this.runId + ", toolCallId=" + this.toolCallId
                + ", approved=" + this.approved + "]";
    }
}
