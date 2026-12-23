package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.GraphemeText;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code generative_form} 的复核器（DC-15 安全闸）：把模型给的表单 schema 与前端回灌的填写值，
 * 交给 {@link GenerativeFormRules} 的白名单规则判定，产出可回填的 {@link Verdict}。
 *
 * <p>配置项选择（{@link FormPurposes#SELECT_DEFINITIONS}）仍以宿主选择卡为主；只有任务已初始化选择、
 * 仍在导出选择步时，模型才被允许用同一张 {@code generative_form} 展示增量结果（新增/删除/改选），
 * 且选项必须与当次完整目录精确一致。复核人单选（{@link FormPurposes#ASSIGN_REVIEWER}）仅宿主复核表单
 * 可构造，模型自发一律以 {@code SCHEMA_REJECTED} 拒绝，回灌核验宿主来源、确定性 toolCallId、
 * 当前任务与身份及候选闭集。首次/未初始化选择、错误上下文和目录不可用一律拒绝；宿主表单在
 * {@link HostForm#formArguments} 里过同一份 schema 规则。
 */
@Slf4j
@Component
public class GenerativeFormGuard implements FrontendToolGuard {

    private final DefinitionCatalog catalog;

    private final RunStore store;

    public GenerativeFormGuard(DefinitionCatalog catalog) {
        this(catalog, null);
    }

    @Autowired
    public GenerativeFormGuard(DefinitionCatalog catalog, RunStore store) {
        this.catalog = catalog;
        this.store = store;
    }

    @Override
    public boolean canSupport(String toolName) {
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
                    "表单不符合固定选择契约，未向前端下发；按当前完整目录重新生成唯一的 defCodes 字段，不添加其他字段。", issues);
        }
        List<FormIssue> issues = GenerativeFormRules.argumentIssues(arguments);
        if (CollectionUtils.isNotEmpty(issues)) {
            log.warn("generative_form schema failed whitelist validation (not parked, not sent to frontend) codes={}",
                    issues.stream().map(FormIssue::code).toList());
            if (FormPurposes.isReviewAssignment(arguments.get("form"))) {
                return Verdict.rejectIssues(GenerativeFormRules.SCHEMA_REJECTED,
                        "ASSIGN_REVIEWER 仅宿主复核表单可构造，模型不得生成；模型只能使用 "
                                + GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS + " 配置项选择表单。", issues);
            }
            return Verdict.rejectIssues(GenerativeFormRules.SCHEMA_REJECTED,
                    "表单不符合固定选择契约，未向前端下发；按当前完整目录重新生成唯一的 defCodes 字段，不添加其他字段。", issues);
        }
        TaskSlots slots = TaskSlots.fromExtra(context == null ? null : context.getExtra());
        if (!canSelectModel(context, slots)) {
            return rejectSlots(slots);
        }
        return inspectCatalogOptions(arguments);
    }

    /**
     * 模型重开选择卡的窄口径：已初始化选择、仍在导出选择步，才允许用现有 GF 展示增量结果；
     * 首次/未初始化仍由宿主选择卡负责。
     */
    private static boolean canSelectModel(AiContext context, TaskSlots slots) {
        if (context == null || context.getTaskId() == null || context.getTaskId() <= 0L
                || slots.isUnavailable() || !slots.selectionInitialized()) {
            return false;
        }
        if ("EXPORT".equals(context.getTaskType())) {
            return "export".equals(context.getPage()) && "SELECT_DEFS".equals(context.getStep());
        }
        if ("IMPORT".equals(context.getTaskType())) {
            return "import".equals(context.getPage()) && "UPLOAD".equals(context.getStep());
        }
        return false;
    }

    /**
     * 选项必须与当次完整目录精确一致：缺项、多项都拒绝，绝不静默补齐。
     */
    private Verdict inspectCatalogOptions(JsonNode arguments) {
        Set<String> expected;
        try {
            expected = catalogCodes();
        } catch (RuntimeException ex) {
            log.warn("could not read definition catalog for generative_form options; rejecting (fail-closed)", ex);
            return Verdict.reject(ErrorCodes.AI_CONTEXT_UNAVAILABLE,
                    "当前完整配置目录不可确认，本次未下发；恢复目录读取后再试，不生成不完整选项。",
                    List.of("无法读取当次完整配置目录，不能确认选项是否完整", "请稍后重试，不要据此生成新的选择动作"));
        }
        Set<String> provided = providedOptionValues(arguments);
        if (ObjectUtils.notEqual(expected, provided)) {
            log.warn("generative_form options do not match the current catalog (expected={} provided={}; not parked, not sent)",
                    expected.size(), provided.size());
            return Verdict.reject(GenerativeFormRules.SCHEMA_REJECTED,
                    "表单不符合固定选择契约，未向前端下发；按当前完整目录重新生成唯一的 defCodes 字段，不添加其他字段。",
                    List.of("options.value 必须与当次完整配置目录完全一致",
                            "不得缺少、不得多出、不得静默补齐"));
        }
        return Verdict.accept();
    }

    private Set<String> catalogCodes() {
        if (this.catalog == null) {
            return Set.of();
        }
        List<SlotDefinition> definitions = this.catalog.list();
        if (definitions == null) {
            return Set.of();
        }
        Set<String> codes = new LinkedHashSet<>();
        for (SlotDefinition definition : definitions) {
            if (definition != null && StringUtils.isNotBlank(definition.code())) {
                codes.add(definition.code());
            }
        }
        return codes;
    }

    private static Set<String> providedOptionValues(JsonNode arguments) {
        Set<String> values = new LinkedHashSet<>();
        JsonNode fields = arguments.path("form").path("fields");
        if (!fields.isArray() || fields.isEmpty()) {
            return values;
        }
        JsonNode options = fields.get(0).path("options");
        if (options.isArray()) {
            for (JsonNode option : options) {
                if (option != null && option.path("value").isTextual()
                        && StringUtils.isNotBlank(option.path("value").asText())) {
                    values.add(option.path("value").asText());
                }
            }
        }
        return values;
    }

    /**
     * 条件不满足：保持原拒绝语义，不新增收集动作。
     */
    private static Verdict rejectSlots(TaskSlots slots) {
        if (slots.isUnavailable()) {
            return new Verdict(false, ErrorCodes.AI_CONTEXT_UNAVAILABLE,
                    "当前完整配置目录不可确认，本次未下发；恢复目录读取后再试，不生成不完整选项。",
                    List.of("任务信息暂不可用，配置项是未知而不是缺失", "请稍后重试，不要据此生成新的选择动作"),
                    List.of());
        }
        String known = slots.hasDefCodes() ? "已确定配置项：" + StringUtils.join(slots.defCodes(), ", ")
                : "配置项选择由宿主选择卡完成";
        List<FormIssue> issues = List.of(FormIssue.form(FormIssueCodes.FORM_SLOT_ALREADY_KNOWN, known));
        List<String> reasons = List.of(known,
                "下一步：继续导航/等待宿主的配置选择卡，不要用表单重复收集");
        return new Verdict(false, ErrorCodes.FORM_SLOTS_ALREADY_KNOWN,
                "当前不是可由模型重开选择卡的步骤或选择尚未初始化，本次未下发；由宿主现有流程继续。", reasons, issues);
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
        if (FormPurposes.isReviewAssignment(form)) {
            Verdict binding = verifyReviewAssignmentBinding(runId, toolCallId, argumentsJson);
            if (binding != null) {
                return binding;
            }
        }
        List<FormIssue> issues = new ArrayList<>(GenerativeFormRules.resultIssues(form, values));
        if (CollectionUtils.isNotEmpty(issues)) {
            log.warn("generative_form submission failed validation (rejected; park stays pending) codes={}",
                    issues.stream().map(FormIssue::code).toList());
            return Verdict.rejectIssues(GenerativeFormRules.RESULT_REJECTED,
                    "回灌的表单结果未通过复核，本次回灌被拒（挂起仍在等待，可修正后重试）", issues);
        }
        return Verdict.accept();
    }

    private Verdict verifyReviewAssignmentBinding(String runId, String toolCallId, String argumentsJson) {
        if (ReviewAssignmentForm.verifiedHostTaskId(this.store, runId, toolCallId, argumentsJson) != null) {
            return null;
        }
        log.warn("review assignment form result rejected: host/run/toolCallId/purpose/task/identity binding invalid runId={}",
                runId);
        List<FormIssue> issues = List.of(FormIssue.form(FormIssueCodes.RESULT_SCHEMA_UNAVAILABLE,
                "回灌不属于当前身份与任务绑定的宿主复核表单"));
        return Verdict.rejectIssues(GenerativeFormRules.RESULT_REJECTED,
                "回灌不属于当前身份与任务绑定的宿主复核表单，本次回灌被拒（挂起仍在等待）", issues);
    }

    private JsonNode parse(String json) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.readTree(json);
        } catch (Exception ex) {
            log.warn("generative_form JSON payload could not be parsed; treating as invalid", ex);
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
        String flat = StringUtils.trim(RegExUtils.replaceAll(text, "\\s+", " "));
        if (flat.length() <= 200) {
            return flat;
        }
        int end = GraphemeText.precedingBoundary(flat, 200);
        return StringUtils.left(flat, end) + "…";
    }

}
