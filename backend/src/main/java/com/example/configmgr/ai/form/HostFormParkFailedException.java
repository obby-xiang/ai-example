package com.example.configmgr.ai.form;

/**
 * 宿主表单挂起失败（{@code PARK_FAILED}）的受控异常。
 *
 * <p>宿主准备卡（{@code start_precheck} / 选择提交后的准备卡）在挂起失败时已经把待决条目收敛成
 * {@code BLOCKED + failed + HOST_FORM_PARK_FAILED}。此时**不得**交棒模型，也不得把裸异常当上游故障
 * 重试：本轮要保持/恢复 {@code SUSPENDED}，后续 resume 统一收敛为
 * {@code HTTP 503 + resumed=false + reason=STATE_UNKNOWN}。
 *
 * <p>继承 {@link IllegalStateException} 保持既有调用点与测试的异常族口径；新增的 runId/taskId/form
 * 只作日志与收敛归因，不参与业务分支。
 */
public class HostFormParkFailedException extends IllegalStateException {

    private final String runId;

    private final Long taskId;

    private final String form;

    public HostFormParkFailedException(String runId, Long taskId, String form, String message) {
        super(message);
        this.runId = runId;
        this.taskId = taskId;
        this.form = form;
    }

    public HostFormParkFailedException(String runId, Long taskId, String form, String message, Throwable cause) {
        super(message, cause);
        this.runId = runId;
        this.taskId = taskId;
        this.form = form;
    }

    public String getRunId() {
        return this.runId;
    }

    public Long getTaskId() {
        return this.taskId;
    }

    public String getForm() {
        return this.form;
    }
}
