package com.example.configmgr.export.filter;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ExportLaunchService {

    private final ExportFilterSchemaService schemaService;

    private final ExportFilterOptionService optionService;

    private final ExportJobInputStore inputStore;

    private final TaskItemRepository taskItemRepository;

    private final JobService jobService;

    public Job launch(@NonNull ExportJobInput submitted) {
        ExportFilterDraftStore.Draft confirmed = validate(submitted);
        TenantUser identity = RequestContextUtils.require();
        return this.jobService.createAndStartExport(submitted.taskId(), jobId ->
                this.inputStore.freeze(identity.tenantId(), identity.userId(), jobId, submitted.taskId(), confirmed));
    }

    private ExportFilterDraftStore.Draft validate(ExportJobInput submitted) {
        List<TaskItem> selected = this.taskItemRepository.findByTaskIdOrderBySortOrder(submitted.taskId());
        if (submitted.items().isEmpty() || submitted.items().size() != selected.size()) {
            throw new IllegalArgumentException("Export configuration selection does not match the task");
        }
        Set<String> selectedCodes = new HashSet<>();
        for (TaskItem item : selected) {
            selectedCodes.add(item.getDefCode());
        }
        List<ExportJobInput.Item> normalized = new ArrayList<>();
        Set<String> submittedCodes = new HashSet<>();
        for (ExportJobInput.Item item : submitted.items()) {
            if (!selectedCodes.contains(item.defCode()) || !submittedCodes.add(item.defCode())) {
                throw new IllegalArgumentException("Export configuration selection does not match the task");
            }
            normalized.add(normalize(item));
        }
        return new ExportFilterDraftStore.Draft(normalized, submitted.revision());
    }

    private ExportJobInput.Item normalize(ExportJobInput.Item item) {
        List<ExportFilterDefinition> schema = this.schemaService.schemaFor(item.defCode());
        Set<String> knownFields = new HashSet<>();
        for (ExportFilterDefinition definition : schema) {
            knownFields.add(definition.key());
        }
        for (String field : item.conditions().keySet()) {
            if (!knownFields.contains(field)) {
                throw new IllegalArgumentException("Unknown export filter field");
            }
        }
        List<Map<String, Object>> fields = new ArrayList<>();
        for (ExportFilterDefinition definition : schema) {
            int fieldCount = fields.size();
            Object value = item.conditions().get(definition.key());
            if (value != null) {
                addField(fields, definition, value);
            }
            if (definition.required() && fieldCount == fields.size()) {
                throw new IllegalArgumentException("Required export filter is empty");
            }
        }
        Map<String, Object> conditions = fields.isEmpty() ? Map.of() : Map.of("fields", fields);
        return new ExportJobInput.Item(item.defCode(), conditions);
    }

    private void addField(List<Map<String, Object>> fields, ExportFilterDefinition definition, Object value) {
        if (definition.control() == ExportFilterControl.MULTI_SELECT) {
            addMultiSelect(fields, definition, value);
            return;
        }
        String text = textValue(value);
        if (text == null) {
            return;
        }
        if (definition.control() == ExportFilterControl.SINGLE_SELECT) {
            assertOptionsAllowed(definition, List.of(text));
        }
        String operator = definition.control() == ExportFilterControl.FUZZY_TEXT ? "CONTAINS" : "EQ";
        fields.add(Map.of("fieldCode", definition.key(), "operator", operator, "value", text));
    }

    private String textValue(Object value) {
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("Export filter value must be a string");
        }
        return StringUtils.isBlank(text) ? null : text;
    }

    private void addMultiSelect(List<Map<String, Object>> fields, ExportFilterDefinition definition, Object value) {
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException("Export multi-select value must be a list");
        }
        if (values.isEmpty()) {
            return;
        }
        List<String> selected = new ArrayList<>();
        for (Object option : values) {
            if (!(option instanceof String text)) {
                throw new IllegalArgumentException("Export multi-select values must be strings");
            }
            selected.add(text);
        }
        assertOptionsAllowed(definition, selected);
        fields.add(Map.of("fieldCode", definition.key(), "operator", "IN", "value", selected));
    }

    private void assertOptionsAllowed(ExportFilterDefinition definition, List<String> selected) {
        Set<String> allowed = new HashSet<>();
        for (Map<String, String> option : this.optionService.options(definition.optionProvider())) {
            allowed.add(option.get("value"));
        }
        for (String value : selected) {
            if (!allowed.contains(value)) {
                throw new IllegalArgumentException("Export filter option is not allowed");
            }
        }
    }
}
