package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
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
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.Strings;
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
 * <p>配置项选择仍以宿主选择卡为主；只有任务已初始化选择、仍在导出选择步时，模型才被允许用
 * 同一张 {@code generative_form} 展示增量结果（新增/删除/改选），且选项必须与当次完整目录精确一致。
 * 首次/未初始化选择、错误上下文和目录不可用一律拒绝；宿主表单在 {@link HostForm#formArguments}
 * 里过同一份 schema 规则。
 */
@Slf4j
@Component
public class GenerativeFormGuard implements FrontendToolGuard {

    private final DefinitionCatalog catalog;

    @Autowired
    public GenerativeFormGuard(DefinitionCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public boolean isSupported(String toolName) {
        return Strings.CS.equals(GenerativeFormRules.TOOL_NAME, toolName);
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
        if (!CollectionUtils.isEmpty(issues)) {
            log.warn("generative_form schema failed whitelist validation (not parked, not sent to frontend) codes={}",
                    issues.stream().map(FormIssue::code).toList());
            return Verdict.rejectIssues(GenerativeFormRules.SCHEMA_REJECTED,
                    "表单 schema 未通过白名单校验，工具未执行（未向前端下发表单）", issues);
        }
        TaskSlots slots = TaskSlots.fromExtra(context == null ? null : context.getExtra());
        if (!isModelSelectionAllowed(context, slots)) {
            return rejectSlots(slots);
        }
        return inspectCatalogOptions(arguments);
    }

    /**
     * 模型重开选择卡的窄口径：已初始化选择、仍在导出选择步，才允许用现有 GF 展示增量结果；
     * 首次/未初始化仍由宿主选择卡负责。
     */
    private static boolean isModelSelectionAllowed(AiContext context, TaskSlots slots) {
        return context != null
                && Strings.CS.equals("export", context.getPage())
                && context.getTaskId() != null && context.getTaskId() > 0L
                && Strings.CS.equals("EXPORT", context.getTaskType())
                && Strings.CS.equals("SELECT_DEFS", context.getStep())
                && !slots.isUnavailable()
                && slots.selectionInitialized();
    }

    /**
     * 选项必须与当次完整目录精确一致：缺项、多项都拒绝，绝不静默补齐。
     */
    private Verdict inspectCatalogOptions(JsonNode arguments) {
        CatalogCodes catalog = catalogCodes();
        if (!catalog.isAvailable()) {
            return Verdict.reject(ErrorCodes.AI_CONTEXT_UNAVAILABLE,
                    "配置目录暂不可用，选择表单未下发（零副作用）",
                    List.of("无法读取当次完整配置目录，不能确认选项是否完整", "请稍后重试，不要据此生成新的选择动作"));
        }
        Set<String> expected = catalog.codes();
        Set<String> provided = providedOptionValues(arguments);
        if (!CollectionUtils.isEqualCollection(expected, provided)) {
            log.warn("generative_form options do not match the current catalog (expected={} provided={}; not parked, not sent)",
                    CollectionUtils.size(expected), CollectionUtils.size(provided));
            return Verdict.reject(GenerativeFormRules.SCHEMA_REJECTED,
                    "表单选项与当前完整配置目录不一致，工具未执行（未向前端下发表单）",
                    List.of("options.value 必须与当次完整配置目录完全一致",
                            "不得缺少、不得多出、不得静默补齐"));
        }
        return Verdict.accept();
    }

    private CatalogCodes catalogCodes() {
        if (this.catalog == null) {
            return new CatalogCodes(true, Set.of());
        }
        List<SlotDefinition> definitions;
        try {
            definitions = this.catalog.list();
        } catch (RuntimeException ex) {
            log.warn("could not read definition catalog for generative_form options; rejecting (fail-closed)", ex);
            return CatalogCodes.unavailable();
        }
        if (definitions == null) {
            return new CatalogCodes(true, Set.of());
        }
        Set<String> codes = new LinkedHashSet<>();
        for (SlotDefinition definition : definitions) {
            if (definition != null && StringUtils.isNotBlank(definition.code())) {
                codes.add(definition.code());
            }
        }
        return new CatalogCodes(true, codes);
    }

    private record CatalogCodes(boolean isAvailable, Set<String> codes) {

        private CatalogCodes {
            codes = Set.copyOf(CollectionUtils.emptyIfNull(codes));
        }

        private static CatalogCodes unavailable() {
            return new CatalogCodes(false, Set.of());
        }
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
                    "任务信息暂不可用，配置项选择未下发（零副作用）",
                    List.of("任务信息暂不可用，配置项是未知而不是缺失", "请稍后重试，不要据此生成新的选择动作"),
                    List.of());
        }
        String known = slots.hasDefCodes() ? "已确定配置项：" + StringUtils.join(slots.defCodes(), ", ")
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
                    resultJson == null ? 0 : StringUtils.length(resultJson));
            List<FormIssue> issues = List.of(FormIssue.form(FormIssueCodes.RESULT_NOT_OBJECT,
                    "回灌内容无法解析为 JSON：" + abbreviate(resultJson)
                            + "（应回灌 defCodes 与 definitionDisplaySnapshot；用户放弃请带 cancelled=true）"));
            return Verdict.rejectIssues(GenerativeFormRules.RESULT_REJECTED,
                    "回灌的表单结果不是合法 JSON 对象，本次回灌被拒（挂起仍在等待）", issues);
        }
        List<FormIssue> issues = new ArrayList<>(GenerativeFormRules.resultIssues(form, values));
        if (!CollectionUtils.isEmpty(issues)) {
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
            log.warn("generative_form JSON could not be parsed; treating it as missing chars={}",
                    StringUtils.length(json), ex);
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
        return StringUtils.length(flat) <= 200
                ? flat
                : StringUtils.left(flat, GraphemeText.precedingBoundary(flat, 200)) + "…";
    }

}
