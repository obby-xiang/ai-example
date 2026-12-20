package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 宿主导入配置项选择卡：在导入向导 UPLOAD 步骤通过 {@code generative_form + SELECT_DEFINITIONS}
 * 挂起平铺多选，提交后保存 task_items 并交给 {@link ImportPrepareForm} 挂起 {@code start_precheck}。
 *
 * <p>默认选中：已有持久选择按持久事实恢复；请求已明确的配置只选已知；未明确时默认全选完整目录。
 * 空目录、不可枚举或候选编码无效时不下发表单（fail-closed）。
 */
@Slf4j
@Component
public class ImportDefinitionSelectionForm extends HostForm {

    public static final String FIELD_KEY = "defCodes";

    public static final String TITLE = "选择要导入的配置项";

    public static final String FIELD_LABEL = "配置项";

    public static final String TOOL_CALL_ID_PREFIX = "host-import-def-form-";

    public static final String RESELECT_SUFFIX = "-reselect";

    private static final String IMPORT_PAGE = "import";

    private final DefinitionCatalog catalog;

    private ImportPrepareForm importPrepareForm;

    @Autowired
    public ImportDefinitionSelectionForm(RunStore store, RunRegistry registry, ConfirmGate gate, MessageJsonCodec codec,
                                         AiProperties properties, DefinitionCatalog catalog) {
        super(store, registry, gate, codec, properties);
        this.catalog = catalog;
    }

    @Autowired
    public void setImportPrepareForm(ImportPrepareForm importPrepareForm) {
        this.importPrepareForm = importPrepareForm;
    }

    public static String toolCallId(String runId, long taskId, boolean reselect) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("Host form toolCallId requires a non-blank runId");
        }
        return TOOL_CALL_ID_PREFIX + runId + "-" + taskId + (reselect ? RESELECT_SUFFIX : "");
    }

    /**
     * UPLOAD 步骤判据：未初始化或用户明确改选时挂起选择卡；已初始化且无改选时由准备卡接管。
     */
    public boolean hasParkedIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                  List<Message> history) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return false;
        }
        try {
            Optional<String> arguments = argumentsIfDue(runId, context, settledBatch);
            if (arguments.isEmpty()) {
                return false;
            }
            boolean reselect = isSelectionUpdate(context);
            long taskId = context.getTaskId();
            return shouldPark(runId, history, frontendForm(toolCallId(runId, taskId, reselect),
                    arguments.get()));
        } catch (RuntimeException ex) {
            log.warn("host import definition selection form was not parked runId={}", runId, ex);
            return false;
        }
    }

    Optional<String> argumentsIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch) {
        Long taskId = context.getTaskId();
        if (taskId == null || !IMPORT_PAGE.equals(context.getPage())
                || !TaskSteps.UPLOAD.equals(context.getStep())) {
            return Optional.empty();
        }
        TaskSlots slots = TaskSlots.fromExtra(context.getExtra());
        if (slots.isUnavailable()) {
            return Optional.empty();
        }
        boolean reselect = isSelectionUpdate(context);
        if (!reselect && slots.selectionInitialized()) {
            return Optional.empty();
        }
        if (isHostSelectionFormHandled(runId, settledBatch, taskId)) {
            return Optional.empty();
        }
        if (hasIssued(runId, toolCallId(runId, taskId, reselect))) {
            return Optional.empty();
        }
        return buildArguments(taskId, slots.defCodes(), slots.selectionInitialized() || reselect);
    }

    private static boolean isSelectionUpdate(AiContext context) {
        Map<String, Object> extra = context == null ? null : context.getExtra();
        return extra != null && Boolean.TRUE.equals(extra.get(RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE));
    }

    private static boolean isHostSelectionFormHandled(String runId, List<PendingToolCall> settledBatch, long taskId) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(settledBatch, List.<PendingToolCall>of())) {
            if (pending == null || !pending.isHostIssued()
                    || !GenerativeFormRules.TOOL_NAME.equals(pending.getName())
                    || !pending.isResolved() || pending.effectiveOutcome() != ToolOutcome.OK) {
                continue;
            }
            String id = pending.getToolCallId();
            if (toolCallId(runId, taskId, false).equals(id) || toolCallId(runId, taskId, true).equals(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 用户提交的 IMPORT 配置选择：保存 task_items 后挂起宿主 {@code start_precheck} 准备卡。
     */
    public boolean hasParkedSelectDefinitionsIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                                   List<Message> history) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return false;
        }
        try {
            if (!IMPORT_PAGE.equals(context.getPage()) || context.getTaskId() == null
                    || !TaskSteps.UPLOAD.equals(context.getStep())) {
                return false;
            }
            Optional<List<String>> submitted = submittedDefinitionCodes(settledBatch);
            if (submitted.isEmpty()) {
                return false;
            }
            if (this.importPrepareForm == null) {
                throw new IllegalStateException("ImportPrepareForm is required after a submitted definition selection");
            }
            log.info("user submitted import definitions; host saves them and parks start_precheck runId={} taskId={} codes={}",
                    runId, context.getTaskId(), submitted.get());
            ImportPrepareForm.ParkResult result = this.importPrepareForm.parkAfterSubmittedSelection(runId, context,
                    submitted.get(), history);
            if (result == ImportPrepareForm.ParkResult.PARK_FAILED) {
                throw new IllegalStateException("Import precheck confirmation could not be parked after definition save");
            }
            return result == ImportPrepareForm.ParkResult.PARKED;
        } catch (RuntimeException ex) {
            log.error("submitted import definition selection failed; resume must not hand off runId={}", runId, ex);
            throw ex;
        }
    }

    private static Optional<List<String>> submittedDefinitionCodes(List<PendingToolCall> settledBatch) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(settledBatch, List.<PendingToolCall>of())) {
            if (pending == null || !GenerativeFormRules.TOOL_NAME.equals(pending.getName()) || !pending.isResolved()
                    || !PendingToolCall.KIND_FRONTEND.equals(pending.getKind())
                    || !PendingToolCall.FRONTEND_RESULT.equals(pending.getStatus())
                    || pending.effectiveOutcome() != ToolOutcome.OK) {
                continue;
            }
            JsonNode arguments = parseJson(pending.getArguments());
            if (arguments == null || !GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS.equals(
                    arguments.path("form").path("purpose").asText())) {
                continue;
            }
            JsonNode result = parseJson(pending.getResultText());
            JsonNode values = result == null ? null : result.get(FIELD_KEY);
            if (values == null || !values.isArray() || values.isEmpty()) {
                return Optional.empty();
            }
            Set<String> codes = new LinkedHashSet<>();
            for (JsonNode value : values) {
                if (!value.isTextual() || StringUtils.isBlank(value.asText()) || !codes.add(value.asText())) {
                    return Optional.empty();
                }
            }
            return Optional.of(List.copyOf(codes));
        }
        return Optional.empty();
    }

    private Optional<String> buildArguments(Long taskId, List<String> selectedCodes, boolean selectionInitialized) {
        List<SlotDefinition> definitions;
        try {
            definitions = this.catalog == null ? List.of() : this.catalog.list();
        } catch (RuntimeException ex) {
            log.warn("could not read definition catalog; host skips the import selection form taskId={}", taskId, ex);
            return Optional.empty();
        }
        if (CollectionUtils.isEmpty(definitions)) {
            log.info("definition catalog is empty; host skips the empty import selection form taskId={}", taskId);
            return Optional.empty();
        }
        List<Map<String, Object>> options = new ArrayList<>(definitions.size());
        Set<String> seen = new LinkedHashSet<>();
        for (SlotDefinition definition : definitions) {
            String value = definition == null ? null : definition.code();
            if (StringUtils.isBlank(value) || value.length() > GenerativeFormRules.MAX_OPTION_TEXT_CHARS
                    || !seen.add(value)) {
                log.warn("definition code cannot be flattened; host skips the truncated import form taskId={} code={}",
                        taskId, value);
                return Optional.empty();
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("value", value);
            option.put("label", label(definition));
            options.add(option);
        }
        List<String> defaults = normalizedDefaults(selectionInitialized || CollectionUtils.isNotEmpty(selectedCodes)
                ? selectedCodes : new ArrayList<>(seen), seen);
        if ((selectionInitialized || CollectionUtils.isNotEmpty(selectedCodes)) && defaults.isEmpty()) {
            log.warn("import selection candidates are unknown or empty; host skips the form taskId={}", taskId);
            return Optional.empty();
        }
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("key", FIELD_KEY);
        field.put("label", FIELD_LABEL);
        field.put("type", "multi_select");
        field.put("required", true);
        field.put("options", options);
        field.put("defaultValue", defaults);
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("purpose", GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
        form.put("title", TITLE);
        form.put("fields", List.of(field));
        return formArguments(form);
    }

    private static List<String> normalizedDefaults(List<String> codes, Set<String> catalogCodes) {
        Set<String> defaults = new LinkedHashSet<>();
        for (String code : ObjectUtils.getIfNull(codes, List.<String>of())) {
            if (StringUtils.isNotBlank(code) && catalogCodes.contains(code)) {
                defaults.add(code);
            }
        }
        return List.copyOf(defaults);
    }

    private static String label(SlotDefinition definition) {
        String name = definition.name();
        if (StringUtils.isBlank(name)) {
            return definition.code();
        }
        String trimmed = StringUtils.trim(name);
        int end = GraphemeText.precedingBoundary(trimmed, GenerativeFormRules.MAX_OPTION_TEXT_CHARS);
        return StringUtils.left(trimmed, end);
    }
}
