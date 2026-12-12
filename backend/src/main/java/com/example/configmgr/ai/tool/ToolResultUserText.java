package com.example.configmgr.ai.tool;

import com.example.configmgr.common.ErrorCodes;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具结果的两份人读文案（2026-10-26 批次 6C / N9；2026-12-06 任务 3 复核修订）。
 *
 * <p><b>模型面</b>是 {@code ToolResponseMessage} 信封里的 {@code message}：保留可行动指令与排障码，
 * 模型据此收尾或改道。<b>用户面</b>是 {@code tool_result}/{@code frontend_tool_result} 帧的
 * {@code result} 与 {@code /history} 的 {@code responseData}：按结构化 {@code outcome} 与
 * {@code code} 选择安全摘要，只回答"发生了什么、接下来怎么办"。
 *
 * <p><b>安全投影</b>：成功（{@code ok}）保留必要业务结果；非 OK 的未映射码不再透传模型/技术原文，
 * 未知或可能已执行使用"结果尚未确认、先核对再决定是否重试"，确定失败使用已知码的可行动摘要或
 * 通用失败文案。内部诊断原文仍保留在模型记忆、执行台账与服务端日志。
 *
 * <p>机器可读真值（{@code outcome}/{@code code}/{@code retryable}）不经过本类，仍由
 * {@link ToolResultEnvelope} 原样下发；本类按 {@code outcome} 与 {@code code} 选择用户摘要，
 * 并把命中摘要的稳定码作为 {@code userTextCode} 供前端本地化；中文摘要继续作为回退。
 * {@code create_task} 成功结果只投影 {@code target.taskId}，不从任何语言的回执文本反解任务事实。
 */
public final class ToolResultUserText {

    public static final String CREATE_TASK_SUCCESS = "CREATE_TASK_SUCCESS";

    public static final String CREATE_TASK_CREATE_ONLY = "CREATE_TASK_CREATE_ONLY";

    /**
     * 未映射失败码的通用用户文案码；内部原文仍留在模型记忆、台账与日志。
     */
    public static final String TOOL_FAILED_GENERIC = "TOOL_FAILED_GENERIC";

    /**
     * 未知或可能已执行结局的用户文案码：先核对、不要盲目重复。
     */
    public static final String TOOL_RESULT_UNCERTAIN = "TOOL_RESULT_UNCERTAIN";

    private static final String GENERIC_FAILURE_TEXT = "本次操作未完成，请稍后重试或联系管理员。";

    private static final String UNCERTAIN_TEXT = "结果尚未确认，可能已有部分变化；请先核对页面实际状态，再决定是否重试。";

    private static final String TOOL_CREATE_TASK = "create_task";

    private static final String TASK_ID = "taskId";

    private static final String OPEN_WIZARD = "openWizard";

    /**
     * 内部/降级码 → 用户摘要。措辞只讲事实与下一步，不复述配置键、接口路径或模型指令。
     */
    private static final Map<String, String> SUMMARIES = Map.ofEntries(
            Map.entry(ErrorCodes.TOOL_STEP_LIMIT,
                    "本轮工具调用次数已用完，这一步没有执行；AI 会用已有信息继续回答。"),
            Map.entry(ErrorCodes.TOOL_BUDGET_EXHAUSTED,
                    "本轮对话上下文已满，这一步没有执行；AI 会用已有信息继续回答。"),
            Map.entry(ErrorCodes.UPSTREAM_FAILED,
                    "上一个步骤没有成功，这一步没有执行；AI 会用已有信息继续回答。"),
            Map.entry(ErrorCodes.CREATE_TASK_TURN_LIMIT,
                    "同一轮只允许创建一次任务，这一次没有再创建；需要新任务请在下一轮提出。"),
            Map.entry(ErrorCodes.RESOURCE_LOCKED,
                    "该任务已有作业在执行，本次未执行；请等待作业结束后再试。"),
            Map.entry(ErrorCodes.TOOL_KIND_MISMATCH,
                    "这一步没有执行；该操作需要由当前页面完成。"),
            Map.entry(ErrorCodes.SCOPE_NOT_DISCLOSED,
                    "当前页面或步骤不支持这个操作，本次未执行。"),
            Map.entry(ErrorCodes.TOOL_TIMEOUT,
                    "这一步没有在时限内完成，结果尚未确认；该操作可能已产生部分变化，请核对后再继续。"),
            Map.entry(ErrorCodes.TOOL_ALREADY_CLAIMED,
                    "系统正在处理该操作，本次没有重复执行。"),
            Map.entry(ToolOutcome.CODE_REJECTED,
                    "已拒绝，本次未执行。"),
            Map.entry(ErrorCodes.RUN_CANCELLED,
                    "本轮已停止，该操作未执行。"),
            Map.entry(ErrorCodes.FRONTEND_CANCELLED,
                    "已取消，本次操作未完成。"),
            Map.entry(ErrorCodes.TOOL_EXECUTION_FAILED,
                    "操作未能完成，可能已有部分变化；请核对当前状态后再继续，或联系管理员。"),
            Map.entry("HOST_FORM_PARK_FAILED", "表单未能打开，本次未执行；请稍后重试。"),
            Map.entry("CREATE_TASK_REFERENCE_RESOLUTION_FAILED", "本次未创建任务，请稍后重试。"),
            Map.entry(ErrorCodes.TARGET_INVALID,
                    "目标任务不存在或不再可用，本次未执行；请核对或更换目标任务。"),
            Map.entry(ErrorCodes.PRECHECK_UNAVAILABLE,
                    "暂时无法完成预检，本次未执行；请稍后重试。"),
            Map.entry(ErrorCodes.TOOL_RESULT_MISSING,
                    "这次操作没有返回结果，是否已执行尚不确定；请先核对页面状态，不要直接重复执行。"),
            Map.entry(ErrorCodes.ILLEGAL_ARGUMENT,
                    "参数不符合要求，本次未执行；请调整后重试。"),
            Map.entry(ErrorCodes.RESOURCE_NOT_FOUND,
                    "目标任务或数据不存在，本次未执行；请核对后重试。"),
            Map.entry("READ_BEFORE_CREATE_NOT_ALLOWED",
                    "这一步没有执行；请直接创建任务。"),
            Map.entry("UI_REF_NOT_SNAPSHOTTED",
                    "当前页面引用已失效，本次未执行；请回到当前页面重新获取后再操作。"),
            Map.entry("UI_BUDGET_EXHAUSTED",
                    "本次操作未完成；请确认页面没有残留变化后再重新执行。"),
            Map.entry("UI_PRIMITIVE_ARGUMENTS_REJECTED",
                    "上传请求参数不符合要求，本次未执行；请重新发起上传。"));

    private ToolResultUserText() {
    }

    /**
     * 用户文案码：成功返回创建摘要码或 null；未知/超时返回不确定码；其余按结构化码映射。
     *
     * @param outcome        信封/待决条目的权威结局；{@code null} 按未知处理
     * @param structuredArgs 实时帧取 {@code target + userTextArgs}，历史取信封 {@code target}
     */
    public static String userTextCode(ToolOutcome outcome, String toolName, String code,
                                      Map<String, Object> structuredArgs) {
        ToolOutcome effective = effectiveOutcome(outcome);
        if (effective == ToolOutcome.OK) {
            if (Strings.CS.equals(TOOL_CREATE_TASK, toolName) && positiveTaskId(structuredArgs) != null) {
                return isCreateOnly(structuredArgs) ? CREATE_TASK_CREATE_ONLY : CREATE_TASK_SUCCESS;
            }
            return null;
        }
        if (effective == ToolOutcome.UNKNOWN) {
            return TOOL_RESULT_UNCERTAIN;
        }
        if (effective == ToolOutcome.TIMEOUT) {
            return summaryOf(code) != null ? code : TOOL_RESULT_UNCERTAIN;
        }
        if (StringUtils.isBlank(code)) {
            return TOOL_FAILED_GENERIC;
        }
        return Strings.CS.equals(ErrorCodes.PRECHECK_FAILED, code) || summaryOf(code) != null
                ? code : TOOL_FAILED_GENERIC;
    }

    /**
     * 用户面文案：按 outcome 分流；非 OK 的未映射码不回显模型原文，OK 保留必要业务结果，
     * 内部诊断原文仍保留在模型记忆、台账和日志。
     *
     * @param outcome        权威结局；{@code null} 按未知处理
     * @param code           信封里的机器可读码（可为 null）
     * @param modelText      模型面原文
     * @param structuredArgs 实时帧取 {@code target + userTextArgs}，历史取信封 {@code target}
     */
    public static String forUser(ToolOutcome outcome, String toolName, String code, String modelText,
                                 Map<String, Object> structuredArgs) {
        ToolOutcome effective = effectiveOutcome(outcome);
        Long taskId = positiveTaskId(structuredArgs);
        if (effective == ToolOutcome.OK) {
            if (Strings.CS.equals(TOOL_CREATE_TASK, toolName) && taskId != null) {
                return "任务 #" + taskId + " 已创建";
            }
            return modelText;
        }
        if (effective == ToolOutcome.UNKNOWN) {
            return UNCERTAIN_TEXT;
        }
        if (effective == ToolOutcome.TIMEOUT) {
            String summary = summaryOf(code);
            return summary == null ? UNCERTAIN_TEXT : summary;
        }
        if (Strings.CS.equals(ErrorCodes.CREATE_TASK_TURN_LIMIT, code) && taskId != null) {
            return "本轮已创建任务 #" + taskId + "；同一轮只允许创建一次任务，这一次没有再创建。";
        }
        if (Strings.CS.equals(ErrorCodes.PRECHECK_FAILED, code)) {
            return preflightSummary(structuredArgs);
        }
        String summary = summaryOf(code);
        return summary == null ? GENERIC_FAILURE_TEXT : summary;
    }

    private static String summaryOf(String code) {
        return StringUtils.isBlank(code) ? null : SUMMARIES.get(code);
    }

    private static ToolOutcome effectiveOutcome(ToolOutcome outcome) {
        return ObjectUtils.getIfNull(outcome, ToolOutcome.UNKNOWN);
    }

    public static Map<String, Object> preflightUserTextArgs(Map<String, Object> preflight) {
        Object rawChecks = preflight == null ? null : preflight.get("checks");
        if (!(rawChecks instanceof List<?> checks)) {
            return Map.of();
        }
        Set<String> reasons = new LinkedHashSet<>();
        boolean taskMissing = false;
        for (Object rawCheck : checks) {
            if (rawCheck instanceof Map<?, ?> check && check.get("pass") instanceof Boolean pass
                    && BooleanUtils.isFalse(pass) && Strings.CS.equals("TASK_EXISTS", String.valueOf(check.get("code")))) {
                taskMissing = true;
            }
        }
        for (Object rawCheck : checks) {
            if (rawCheck instanceof Map<?, ?> check && check.get("pass") instanceof Boolean pass
                    && BooleanUtils.isFalse(pass)) {
                String code = String.valueOf(check.get("code"));
                reasons.add(taskMissing && Strings.CS.equals("NO_JOB_IN_FLIGHT", code)
                        ? "PREPARATION_REQUIRED" : preflightReasonCode(code));
            }
        }
        return CollectionUtils.isEmpty(reasons) ? Map.of() : Map.of("reasons", List.copyOf(reasons));
    }

    private static String preflightReasonCode(String checkCode) {
        return switch (checkCode) {
            case "HAS_ITEMS" -> "MISSING_ITEMS";
            case "HAS_UPLOAD" -> "MISSING_UPLOAD";
            case "NO_JOB_IN_FLIGHT" -> "JOB_IN_FLIGHT";
            case "CONDITIONS_DECIDED" -> "CONDITIONS_UNDECIDED";
            default -> "PREPARATION_REQUIRED";
        };
    }

    private static String preflightSummary(Map<String, Object> structuredArgs) {
        Object raw = structuredArgs == null ? null : structuredArgs.get("reasons");
        List<String> items = new ArrayList<>();
        if (raw instanceof List<?> reasons) {
            for (Object reason : reasons) {
                items.add(preflightReasonText(String.valueOf(reason)));
            }
        }
        if (CollectionUtils.isEmpty(items)) {
            items.add(preflightReasonText("PREPARATION_REQUIRED"));
        }
        return "本次操作未执行，请先完成以下准备：\n- " + StringUtils.join(items, "\n- ");
    }

    private static String preflightReasonText(String reason) {
        return switch (reason) {
            case "MISSING_ITEMS" -> "尚未选择配置项";
            case "MISSING_UPLOAD" -> "尚未上传数据文件";
            case "JOB_IN_FLIGHT" -> "已有作业正在执行";
            case "CONDITIONS_UNDECIDED" -> "筛选条件尚未设置";
            default -> "当前操作的前置条件尚未满足";
        };
    }

    private static boolean isCreateOnly(Map<String, Object> structuredArgs) {
        Object raw = structuredArgs == null ? null : structuredArgs.get(OPEN_WIZARD);
        return raw instanceof Boolean openWizard && BooleanUtils.isFalse(openWizard);
    }

    private static Long positiveTaskId(Map<String, Object> structuredArgs) {
        Object raw = structuredArgs == null ? null : structuredArgs.get(TASK_ID);
        long taskId = raw == null ? 0L : NumberUtils.toLong(StringUtils.trim(String.valueOf(raw)), 0L);
        return taskId > 0L ? taskId : null;
    }

}
