package com.example.configmgr.ai.tool;

import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultUserTextTest {

    @Test
    void cancelOutcomesUseApprovedUserSummariesWithoutChangingModelText() {
        String activeModelText = "模型侧主动停止原文";
        String frontendModelText = "FRONTEND_CANCELLED：模型侧指令";
        String publishModelText = "模型侧发布取消原文";

        assertThat(ToolResultUserText.forUser(ToolOutcome.CANCELLED, "start_export", ErrorCodes.RUN_CANCELLED,
                activeModelText, null)).isEqualTo("本轮已停止，该操作未执行。");
        assertThat(ToolResultUserText.forUser(ToolOutcome.CANCELLED, "generative_form",
                ErrorCodes.FRONTEND_CANCELLED, frontendModelText, null)).isEqualTo("已取消，本次操作未完成。");
        assertThat(ToolResultUserText.forUser(ToolOutcome.CANCELLED, "start_export", ErrorCodes.RUN_CANCELLED,
                publishModelText, null)).isEqualTo("本轮已停止，该操作未执行。");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.CANCELLED, "start_export",
                ErrorCodes.RUN_CANCELLED, null)).isEqualTo("RUN_CANCELLED");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.CANCELLED, "generative_form",
                ErrorCodes.FRONTEND_CANCELLED, null)).isEqualTo("FRONTEND_CANCELLED");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.CANCELLED, "start_export",
                ErrorCodes.RUN_CANCELLED, null)).isEqualTo("RUN_CANCELLED");
    }

    @Test
    void okOutcomeKeepsIdempotentSuccessAndIgnoresSuccessCode() {
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.OK, "navigate_to", "UI_ALREADY_ON_PAGE", null))
                .isNull();
        assertThat(ToolResultUserText.forUser(ToolOutcome.OK, "navigate_to", "UI_ALREADY_ON_PAGE",
                "已打开任务 #7", null)).isEqualTo("已打开任务 #7");
    }

    @Test
    void preflightUsesStructuredBusinessReasonsWithoutExposingChecksOrTools() {
        Map<String, Object> preflight = Map.of("checks", List.of(
                Map.of("code", "HAS_ITEMS", "pass", false),
                Map.of("code", "HAS_UPLOAD", "pass", false),
                Map.of("code", "NO_JOB_IN_FLIGHT", "pass", false),
                Map.of("code", "CONDITIONS_DECIDED", "pass", false),
                Map.of("code", "SOME_UNKNOWN_CHECK", "pass", false),
                Map.of("code", "TASK_EXISTS", "pass", true)));
        Map<String, Object> args = ToolResultUserText.preflightUserTextArgs(preflight);
        String modelText = "NOT APPROVED: HAS_ITEMS / HAS_UPLOAD / start_export";

        assertThat(args).containsEntry("reasons", List.of("MISSING_ITEMS", "MISSING_UPLOAD",
                "JOB_IN_FLIGHT", "CONDITIONS_UNDECIDED", "PREPARATION_REQUIRED"));
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.FAILED, "start_export",
                ErrorCodes.PRECHECK_FAILED, args)).isEqualTo("PRECHECK_FAILED");
        assertThat(ToolResultUserText.forUser(ToolOutcome.FAILED, "start_export",
                ErrorCodes.PRECHECK_FAILED, modelText, args))
                .startsWith("本次操作未执行，请先完成以下准备：")
                .contains("尚未选择配置项", "尚未上传数据文件", "已有作业正在执行", "筛选条件尚未设置")
                .doesNotContain("HAS_ITEMS", "HAS_UPLOAD", "start_export", "确认门");
        assertThat(modelText).isEqualTo("NOT APPROVED: HAS_ITEMS / HAS_UPLOAD / start_export");
    }

    @Test
    void unknownCodesUseSafeGenericUserTextAndKeepRawDiagnosticsOutOfUserChannel() {
        String raw = "FUTURE_CODE：task 7 not found\nat com.example.configmgr.TaskService.get";

        assertThat(ToolResultUserText.userTextCode(ToolOutcome.FAILED, "start_export", "FUTURE_CODE", null))
                .isEqualTo("TOOL_FAILED_GENERIC");
        assertThat(ToolResultUserText.forUser(ToolOutcome.FAILED, "start_export", "FUTURE_CODE", raw, null))
                .isEqualTo("本次操作未完成，请稍后重试或联系管理员。")
                .doesNotContain("FUTURE_CODE", "com.example", "task 7");
    }

    @Test
    void targetInvalidKeepsActionableGuidance() {
        String raw = "TARGET_INVALID：task 7 not found";

        assertThat(ToolResultUserText.userTextCode(ToolOutcome.BLOCKED, "start_export",
                ToolOutcome.CODE_TARGET_INVALID, null)).isEqualTo("TARGET_INVALID");
        assertThat(ToolResultUserText.forUser(ToolOutcome.BLOCKED, "start_export",
                ToolOutcome.CODE_TARGET_INVALID, raw, null))
                .contains("核对或更换目标任务")
                .doesNotContain("稍后重试", "TARGET_INVALID", "task 7");
    }

    @Test
    void nullOutcomeBehavesAsUnknown() {
        assertThat(ToolResultUserText.userTextCode(null, "run_job", null, null))
                .isEqualTo(ToolResultUserText.TOOL_RESULT_UNCERTAIN);
        assertThat(ToolResultUserText.forUser(null, "run_job", null, "原文", null))
                .contains("结果尚未确认");
    }

    @Test
    void unknownAndTimeoutOutcomesPreferUncertainCopy() {
        String raw = "UI_BUDGET_EXHAUSTED：已滚动/高亮后预算耗尽，不要重复执行同一调用。";

        assertThat(ToolResultUserText.userTextCode(ToolOutcome.UNKNOWN, "run_job", "UI_BUDGET_EXHAUSTED", null))
                .isEqualTo("TOOL_RESULT_UNCERTAIN");
        assertThat(ToolResultUserText.forUser(ToolOutcome.UNKNOWN, "run_job", "UI_BUDGET_EXHAUSTED", raw, null))
                .contains("结果尚未确认", "先核对")
                .doesNotContain("稍后重试", "UI_BUDGET_EXHAUSTED");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.TIMEOUT, "run_job", "FUTURE_CODE", null))
                .isEqualTo("TOOL_RESULT_UNCERTAIN");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.TIMEOUT, "run_job", ErrorCodes.TOOL_TIMEOUT, null))
                .isEqualTo("TOOL_TIMEOUT");
    }

    @Test
    void deterministicUiBudgetFailureUsesDistinctCopy() {
        String raw = "UI_BUDGET_EXHAUSTED：预算耗尽";
        String text = ToolResultUserText.forUser(ToolOutcome.FAILED, "run_job", "UI_BUDGET_EXHAUSTED", raw, null);

        assertThat(text).isEqualTo("本次操作未完成；请确认页面没有残留变化后再重新执行。")
                .doesNotContain("结果尚未确认", "UI_BUDGET_EXHAUSTED");
    }

    @Test
    void createReferenceResolutionFailureUsesActionableUserTextWithoutInternalCode() {
        String raw = "CREATE_TASK_REFERENCE_RESOLUTION_FAILED：创建参数引用解析失败，本次未进入预检或确认门、未执行。";
        String code = com.example.configmgr.ai.gate.CreateTaskReferenceResolver.FAILED_CODE;

        assertThat(ToolResultUserText.userTextCode(ToolOutcome.BLOCKED, "create_task", code, null))
                .isEqualTo(code);
        assertThat(ToolResultUserText.forUser(ToolOutcome.BLOCKED, "create_task", code, raw, null))
                .isEqualTo("本次未创建任务，请稍后重试。")
                .doesNotContain("CREATE_TASK_REFERENCE_RESOLUTION_FAILED", "预检", "确认门");
    }

    @Test
    void createOnlyRequiresExplicitBooleanFalseAndPreflightChecksBooleanFalseStrictly() {
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.OK, "create_task", null,
                Map.of("taskId", 7, "openWizard", false))).isEqualTo(ToolResultUserText.CREATE_TASK_CREATE_ONLY);
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.OK, "create_task", null,
                Map.of("taskId", 7, "openWizard", true))).isEqualTo(ToolResultUserText.CREATE_TASK_SUCCESS);
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.OK, "create_task", null,
                Map.of("taskId", 7))).isEqualTo(ToolResultUserText.CREATE_TASK_SUCCESS);
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.OK, "create_task", null,
                Map.of("taskId", 7, "openWizard", "false"))).isEqualTo(ToolResultUserText.CREATE_TASK_SUCCESS);

        Map<String, Object> nullPass = new LinkedHashMap<>();
        nullPass.put("code", "HAS_UPLOAD");
        nullPass.put("pass", null);
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("checks", List.of(
                Map.of("code", "HAS_ITEMS", "pass", false),
                nullPass,
                Map.of("code", "NO_JOB_IN_FLIGHT", "pass", "false")));
        assertThat(ToolResultUserText.preflightUserTextArgs(preflight))
                .containsEntry("reasons", List.of("MISSING_ITEMS"));
    }

    @Test
    void createSuccessUserTextKeepsOnlyShortBusinessFact() {
        assertThat(ToolResultUserText.forUser(ToolOutcome.OK, "create_task", null, "长模型指令",
                Map.of("taskId", 7))).isEqualTo("任务 #7 已创建");
        assertThat(ToolResultUserText.forUser(ToolOutcome.OK, "create_task", null, "长模型指令",
                Map.of("taskId", 7, "openWizard", false))).isEqualTo("任务 #7 已创建");
    }

    @Test
    void rejectedWithoutCodeUsesRejectedCopyWhenMappedAndGenericWhenLegacyNull() {
        String raw = "用户拒绝了该操作，工具未执行。拒绝原因：用户取消";

        assertThat(ToolResultUserText.forUser(ToolOutcome.REJECTED, "start_export",
                ToolOutcome.CODE_REJECTED, raw, null)).isEqualTo("已拒绝，本次未执行。");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.REJECTED, "start_export",
                ToolOutcome.CODE_REJECTED, null)).isEqualTo("REJECTED");

        assertThat(ToolResultUserText.forUser(ToolOutcome.REJECTED, "start_export", null, raw, null))
                .isEqualTo("本次操作未完成，请稍后重试或联系管理员。");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.REJECTED, "start_export", null, null))
                .isEqualTo("TOOL_FAILED_GENERIC");
    }

    @Test
    void timeoutWithoutCodeUsesUncertainInsteadOfThrowing() {
        assertThat(ToolResultUserText.forUser(ToolOutcome.TIMEOUT, "run_job", null, "超时原文", null))
                .contains("结果尚未确认");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.TIMEOUT, "run_job", null, null))
                .isEqualTo("TOOL_RESULT_UNCERTAIN");
    }

    @Test
    void cancelledUnknownOkAndUnmappedFailureKeepExistingCopy() {
        assertThat(ToolResultUserText.forUser(ToolOutcome.CANCELLED, "start_export",
                ErrorCodes.RUN_CANCELLED, "取消原文", null)).isEqualTo("本轮已停止，该操作未执行。");
        assertThat(ToolResultUserText.forUser(ToolOutcome.UNKNOWN, "run_job", null, "未知原文", null))
                .contains("结果尚未确认");
        assertThat(ToolResultUserText.forUser(ToolOutcome.OK, "navigate_to", null, "已打开任务 #7", null))
                .isEqualTo("已打开任务 #7");
        assertThat(ToolResultUserText.forUser(ToolOutcome.FAILED, "start_export", "FUTURE_CODE", "原文", null))
                .isEqualTo("本次操作未完成，请稍后重试或联系管理员。");
    }

    @Test
    void preflightMissingTaskDoesNotClaimThatAJobIsRunning() {
        Map<String, Object> args = ToolResultUserText.preflightUserTextArgs(Map.of("checks", List.of(
                Map.of("code", "TASK_EXISTS", "pass", false),
                Map.of("code", "NO_JOB_IN_FLIGHT", "pass", false))));

        assertThat(args).containsEntry("reasons", List.of("PREPARATION_REQUIRED"));
        assertThat(ToolResultUserText.forUser(ToolOutcome.FAILED, "start_export",
                ErrorCodes.PRECHECK_FAILED, "raw", args)).doesNotContain("已有作业正在执行");
    }

    @Test
    void taskContextMismatchUsesDedicatedNonRetryUserCopyWithoutChangingOtherOutcomes() {
        String raw = "TASK_CONTEXT_MISMATCH：本次调用未执行 —— 当前页面上下文属于任务 #7，该调用挂起于任务 #42；结果已结算，无需重试。";

        assertThat(ToolResultUserText.forUser(ToolOutcome.REJECTED, "start_review",
                ErrorCodes.TASK_CONTEXT_MISMATCH, raw, null)).isEqualTo("本次调用未执行，无需重试。");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.REJECTED, "start_review",
                ErrorCodes.TASK_CONTEXT_MISMATCH, null)).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);

        assertThat(ToolResultUserText.forUser(ToolOutcome.OK, "navigate_to", "UI_ALREADY_ON_PAGE",
                "已打开任务 #7", null)).isEqualTo("已打开任务 #7");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.OK, "navigate_to", "UI_ALREADY_ON_PAGE", null)).isNull();
        assertThat(ToolResultUserText.forUser(ToolOutcome.UNKNOWN, "run_job", null, "未知原文", null))
                .contains("结果尚未确认");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.UNKNOWN, "run_job", null, null))
                .isEqualTo(ToolResultUserText.TOOL_RESULT_UNCERTAIN);
        assertThat(ToolResultUserText.forUser(ToolOutcome.REJECTED, "start_export",
                ToolOutcome.CODE_REJECTED, "拒绝原文", null)).isEqualTo("已拒绝，本次未执行。");
        assertThat(ToolResultUserText.userTextCode(ToolOutcome.REJECTED, "start_export",
                ToolOutcome.CODE_REJECTED, null)).isEqualTo(ToolOutcome.CODE_REJECTED);
    }
}
