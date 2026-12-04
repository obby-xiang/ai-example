package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.config.AiJsonUtils;

import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * select_definitions 参数与配置定义复核，以及 EXPORT 离开选择步骤前的任务条目复核。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WizardActionGuard implements FrontendToolGuard {

    public static final String REJECTED_CODE = "WIZARD_ARGUMENTS_REJECTED";

    private static final Set<String> SELECT_KEYS = Set.of("codes", "defCodes", "mode");

    private static final Set<String> MODES = Set.of("REPLACE", "ADD");

    private final DefinitionService definitionService;

    private final TaskService taskService;

    private final TaskSlotResolver taskSlotResolver;

    private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

    @Override
    public boolean supports(String toolName) {
        return AiToolNames.SELECT_DEFINITIONS.equals(toolName) || AiToolNames.CONFIRM_STEP.equals(toolName);
    }

    @Override
    public Verdict inspectArguments(String toolName, String argumentsJson) {
        if (!supports(toolName) || !AiToolNames.SELECT_DEFINITIONS.equals(toolName)) {
            return Verdict.accept();
        }
        if (StringUtils.isBlank(argumentsJson)) {
            return reject("入参不能为空：至少要有 codes。");
        }
        JsonNode root = parse(argumentsJson);
        if (root == null) {
            return reject("入参必须是合法 JSON 对象。");
        }
        List<String> reasons = validateSelect(root);
        if (reasons.isEmpty()) {
            return Verdict.accept();
        }
        return Verdict.reject(REJECTED_CODE, "向导动作入参不合法，未下发前端、未产生任何持久化写入。", reasons);
    }

    public Verdict inspectArgumentsFor(String toolName, String argumentsJson) {
        return inspectArguments(toolName, argumentsJson);
    }

    @Override
    public Verdict inspectArguments(String toolName, String argumentsJson, AiContext context) {
        if (!AiToolNames.CONFIRM_STEP.equals(toolName)) {
            return inspectArguments(toolName, argumentsJson);
        }
        return inspectConfirmStep(argumentsJson, context);
    }

    private Verdict inspectConfirmStep(String argumentsJson, AiContext context) {
        if (context == null || context.getTaskId() == null || !TaskSteps.SELECT_DEFS.equals(context.getStep())) {
            return Verdict.accept();
        }
        JsonNode root = parse(argumentsJson);
        String target = root == null ? null : text(root.get("step"));
        if (StringUtils.isBlank(target)) {
            target = TaskSteps.EXPORT;
        }
        if (!TaskSteps.EXPORT.equals(target)) {
            return Verdict.accept();
        }
        Task task;
        try {
            task = this.taskService.findById(context.getTaskId());
        } catch (RuntimeException ex) {
            log.warn("could not verify task definitions before confirm_step; step not advanced taskId={}",
                    context.getTaskId(), ex);
            return Verdict.reject(REJECTED_CODE, "暂时无法核对任务配置项，本次未推进步骤。",
                    List.of("请先使用 get_workspace_state 核对任务状态，再继续。"));
        }
        TaskSlotResolver.PageSelection pageSelection = this.taskSlotResolver.pageSelection(context);
        boolean selectedOnPage = pageSelection.isPresent() && !pageSelection.defCodes().isEmpty();
        if (task.getType() == Task.TaskType.EXPORT && TaskSteps.SELECT_DEFS.equals(task.getCurrentStep())
                && (task.getItems() == null || task.getItems().isEmpty()) && !selectedOnPage) {
            return Verdict.reject(REJECTED_CODE, "尚未选择配置项，本次未推进步骤。",
                    List.of("请先调用 select_definitions 选择至少一个配置项；导出选择成功后会直接生成筛选启动确认卡，"
                            + "不要再调用 confirm_step。"));
        }
        return Verdict.accept();
    }

    @Override
    public Verdict inspectResult(String argumentsJson, String resultJson) {
        return Verdict.accept();
    }

    private JsonNode parse(String argumentsJson) {
        try {
            JsonNode root = this.mapper.readTree(StringUtils.defaultString(argumentsJson));
            return root != null && root.isObject() ? root : null;
        } catch (Exception error) {
            return null;
        }
    }

    private List<String> validateSelect(JsonNode root) {
        List<String> reasons = new ArrayList<>();
        for (String key : fieldNames(root)) {
            if (!SELECT_KEYS.contains(key)) {
                reasons.add("不认识的参数 `" + key + "`：select_definitions 只接受 codes / defCodes / mode。");
            }
        }
        JsonNode codesNode = root.has("codes") ? root.get("codes") : root.get("defCodes");
        List<String> codes = validateSelectCodes(codesNode, reasons);
        if (root.hasNonNull("mode") && !MODES.contains(text(root.get("mode")))) {
            reasons.add("mode 只能是 REPLACE 或 ADD（大小写敏感）：实际 " + root.get("mode") + "。");
        }
        if (reasons.isEmpty() && !codes.isEmpty()) {
            validateKnownDefinitions(codes, reasons);
        }
        return reasons;
    }

    private List<String> validateSelectCodes(JsonNode codesNode, List<String> reasons) {
        List<String> codes = new ArrayList<>();
        if (codesNode == null || codesNode.isNull()) {
            reasons.add("codes 必填（要勾选的配置定义编码列表，不能为空）。");
        } else if (!codesNode.isArray()) {
            reasons.add("codes 必须是配置定义编码的数组，例如 [\"CONFIG_CODE\"]。");
        } else {
            for (JsonNode item : codesNode) {
                String code = item != null && item.isTextual() ? item.asText() : null;
                if (StringUtils.isBlank(code)) {
                    reasons.add("codes 的每一项都必须是非空字符串（实际出现：" + item + "）。");
                } else if (!codes.contains(code.trim())) {
                    codes.add(code.trim());
                }
            }
            if (codesNode.isEmpty()) {
                reasons.add("codes 不能为空数组（要勾选哪些配置项必须写明；清空选择请让用户手动操作）。");
            }
        }
        return codes;
    }

    private void validateKnownDefinitions(List<String> codes, List<String> reasons) {
        List<String> known = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String code : codes) {
            if (isDefinitionPresent(code)) {
                known.add(code);
            } else {
                unknown.add(code);
            }
        }
        if (!unknown.isEmpty()) {
            reasons.add("以下配置定义不存在（未下发、未勾选任何不存在的项）：" + String.join("、", unknown)
                    + (known.isEmpty() ? "" : "；本次可用的 codes：" + String.join("、", known))
                    + "。可用 list_config_defs 查编码。");
        }
    }

    private boolean isDefinitionPresent(String code) {
        try {
            return this.definitionService.findByCode(code) != null;
        } catch (ResourceNotFoundException ex) {
            return false;
        }
    }

    private static Verdict reject(String reason) {
        return Verdict.reject(REJECTED_CODE, "向导动作入参不合法，未下发前端、未产生任何持久化写入。", List.of(reason));
    }

    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new ArrayList<>();
        for (Iterator<String> iterator = object.fieldNames(); iterator.hasNext(); ) {
            names.add(iterator.next());
        }
        return names;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

}
