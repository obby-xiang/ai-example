package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code generative_form} 的复核器（DC-15 安全闸）：把模型给的表单 schema 与前端回灌的填写值，
 * 交给 {@link GenerativeFormRules} 的白名单规则判定，产出可回填的 {@link Verdict}。
 *
 * <p>生成式表单只剩配置项选择一种用途，且选择卡由宿主按任务步骤确定性下发；
 * 模型调用本工具不承担配置选择收集（槽位规则拒绝并引导宿主卡），宿主表单在
 * {@link HostForm#formArguments} 里过同一份 schema 规则。
 */
@Slf4j
@Component
public class GenerativeFormGuard implements FrontendToolGuard {

    @Override
    public boolean supports(String toolName) {
        return GenerativeFormRules.TOOL_NAME.equals(toolName);
    }

    /**
     * 下发前的 schema 白名单校验：不合法 ⇒ 调用方不挂起、前端看不到这张表单。
     */
    @Override
    public Verdict inspectArguments(String argumentsJson) {
        return inspectArguments(GenerativeFormRules.TOOL_NAME, argumentsJson, null);
    }

    @Override
    public Verdict inspectArguments(String toolName, String argumentsJson) {
        return inspectArguments(toolName, argumentsJson, null);
    }

    @Override
    public Verdict inspectArguments(String toolName, String argumentsJson, AiContext context) {
        JsonNode arguments = parse(argumentsJson);
        if (arguments == null) {
            List<FormIssue> issues = List.of(FormIssue.form(FormIssueCodes.ARG_NOT_OBJECT,
                    "工具参数无法解析为 JSON：" + abbreviate(argumentsJson)));
            return Verdict.rejectIssues(GenerativeFormRules.SCHEMA_REJECTED,
                    "表单 schema 不是合法 JSON，工具未执行（未向前端下发表单）", issues);
        }
        List<FormIssue> issues = GenerativeFormRules.argumentIssues(arguments);
        if (!issues.isEmpty()) {
            log.warn("generative_form schema failed whitelist validation (not parked, not sent to frontend) codes={}",
                    issues.stream().map(FormIssue::code).toList());
            return Verdict.rejectIssues(GenerativeFormRules.SCHEMA_REJECTED,
                    "表单 schema 未通过白名单校验，工具未执行（未向前端下发表单）", issues);
        }
        return inspectSlots(TaskSlots.fromExtra(context == null ? null : context.getExtra()));
    }

    /**
     * 选择卡由宿主按任务步骤下发；读取不可用时把"未知"如实说成未知，不据此生成新动作。
     */
    private Verdict inspectSlots(TaskSlots slots) {
        if (slots.isUnavailable()) {
            return new Verdict(false, ErrorCodes.AI_CONTEXT_UNAVAILABLE,
                    "任务信息暂不可用，配置项选择未下发（零副作用）",
                    List.of("任务信息暂不可用，配置项是未知而不是缺失", "请稍后重试，不要据此生成新的选择动作"),
                    List.of());
        }
        String known = slots.hasDefCodes() ? "已确定配置项：" + String.join(", ", slots.defCodes())
                : "配置项选择由宿主选择卡完成";
        List<FormIssue> issues = List.of(FormIssue.form(FormIssueCodes.FORM_SLOT_ALREADY_KNOWN, known));
        List<String> reasons = List.of(known,
                "下一步：继续导航/等待宿主的配置选择卡，不要用表单重复收集");
        return new Verdict(false, ErrorCodes.FORM_SLOTS_ALREADY_KNOWN,
                "配置选择不由模型表单收集，表单未下发（工具未执行、未向前端下发表单）", reasons, issues);
    }

    @Override
    public Verdict inspectResult(String argumentsJson, String resultJson) {
        return inspectResult(null, null, argumentsJson, resultJson);
    }

    @Override
    public Verdict inspectResult(String runId, String toolCallId, String argumentsJson, String resultJson) {
        JsonNode arguments = parse(argumentsJson);
        JsonNode form = arguments != null && arguments.isObject() ? arguments.get("form") : null;
        JsonNode values = parse(resultJson);
        if (values == null) {
            log.warn("generative_form submission is not valid JSON; submission rejected chars={}",
                    resultJson == null ? 0 : resultJson.length());
            List<FormIssue> issues = List.of(FormIssue.form(FormIssueCodes.RESULT_NOT_OBJECT,
                    "回灌内容无法解析为 JSON：" + abbreviate(resultJson)
                            + "（应回灌 defCodes 与 definitionDisplaySnapshot；用户放弃请带 cancelled=true）"));
            return Verdict.rejectIssues(GenerativeFormRules.RESULT_REJECTED,
                    "回灌的表单结果不是合法 JSON 对象，本次回灌被拒（挂起仍在等待）", issues);
        }
        List<FormIssue> issues = new ArrayList<>(GenerativeFormRules.resultIssues(form, values));
        if (!issues.isEmpty()) {
            log.warn("generative_form submission failed validation (rejected; park stays pending) codes={}",
                    issues.stream().map(FormIssue::code).toList());
            return Verdict.rejectIssues(GenerativeFormRules.RESULT_REJECTED,
                    "回灌的表单结果未通过复核，本次回灌被拒（挂起仍在等待，可修正后重试）", issues);
        }
        return Verdict.accept();
    }

    private JsonNode parse(String json) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.readTree(json);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 错误信息里的原文摘要（防止把超长入参整段回灌进日志/错误体）。
     */
    private static String abbreviate(String text) {
        if (text == null) {
            return "(空)";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

}
