package com.example.configmgr.export.filter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.NonNull;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class ExportFilterConditionValidator {

    private final ExportFilterSchemaService schemaService;

    private final ExportFilterOptionService optionService;

    public ExportFilterConditionValidator(@NonNull ExportFilterSchemaService schemaService,
                                          @NonNull ExportFilterOptionService optionService) {
        this.schemaService = schemaService;
        this.optionService = optionService;
    }

    public Map<String, Object> normalizeCreateConditions(@NonNull String defCode, @NonNull JsonNode conditions) {
        if (!conditions.isObject()) {
            throw new IllegalArgumentException("Export filter conditions must be an object");
        }
        if (conditions.isEmpty()) {
            return Map.of();
        }
        JsonNode fields = conditions.get("fields");
        if (conditions.size() != 1 || fields == null || !fields.isArray() || fields.isEmpty()) {
            throw new IllegalArgumentException("Export filter fields must be a non-empty array without unknown keys");
        }
        List<ExportFilterDefinition> schema = this.schemaService.schemaFor(defCode);
        Map<String, ExportFilterDefinition> declared = declaredFields(schema);
        Map<String, Object> values = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode field : fields) {
            addCreateValue(declared, seen, values, field);
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (NormalizedField field : normalizeValues(defCode, schema, values)) {
            normalized.put(field.key(), field.value());
        }
        return normalized;
    }

    public List<ExportJobInput.Item> normalizeCreateConditions(@NonNull List<String> defCodes,
                                                               @NonNull JsonNode conditions) {
        if (!conditions.isObject()) {
            throw new IllegalArgumentException("Export filter conditions must be an object");
        }
        if (new HashSet<>(defCodes).size() != defCodes.size()) {
            throw new IllegalArgumentException("Export filter defCodes must not contain duplicates");
        }
        if (conditions.isEmpty()) {
            return defCodes.stream().map(defCode -> new ExportJobInput.Item(defCode, Map.of())).toList();
        }
        ArrayNode fields = createFields(conditions);
        Map<String, ArrayNode> grouped = new LinkedHashMap<>();
        for (String defCode : defCodes) {
            grouped.put(defCode, JsonNodeFactory.instance.arrayNode());
        }
        for (JsonNode field : fields) {
            for (String target : targetsFor(defCodes, field)) {
                ObjectNode copy = ((ObjectNode) field).deepCopy();
                copy.remove("defCode");
                grouped.get(target).add(copy);
            }
        }
        List<ExportJobInput.Item> items = new ArrayList<>();
        for (String defCode : defCodes) {
            ArrayNode owned = grouped.get(defCode);
            Map<String, Object> values = owned.isEmpty() ? Map.of()
                    : normalizeCreateConditions(defCode, groupedConditions(owned));
            items.add(new ExportJobInput.Item(defCode, values));
        }
        return List.copyOf(items);
    }

    private ArrayNode createFields(JsonNode conditions) {
        if (!conditions.isObject()) {
            throw new IllegalArgumentException("Export filter conditions must be an object");
        }
        JsonNode fields = conditions.get("fields");
        if (conditions.size() != 1 || !(fields instanceof ArrayNode array) || array.isEmpty()) {
            throw new IllegalArgumentException("Export filter fields must be a non-empty array without unknown keys");
        }
        return array;
    }

    private List<String> targetsFor(List<String> defCodes, JsonNode field) {
        if (!(field instanceof ObjectNode object) || (object.size() != 3 && object.size() != 4)) {
            throw new IllegalArgumentException("Export filter field entries have an invalid shape");
        }
        String key = text(object.get("fieldCode"));
        boolean common = TaxUnitCatalog.COMMON_FIELD_CODE.equals(key);
        String owner = object.has("defCode") ? text(object.get("defCode")) : null;
        if (owner == null && (defCodes.size() == 1 || common)) {
            if (defCodes.isEmpty()) {
                throw new IllegalArgumentException("Export filter conditions require selected defCodes");
            }
            return common && defCodes.size() > 1 ? defCodes : List.of(defCodes.getFirst());
        }
        if (owner == null) {
            throw new IllegalArgumentException("Multi-configuration dedicated conditions require defCode");
        }
        if (!defCodes.contains(owner)) {
            throw new IllegalArgumentException("Export filter condition defCode must belong to selected defCodes");
        }
        return List.of(owner);
    }

    private ObjectNode groupedConditions(ArrayNode fields) {
        ObjectNode conditions = JsonNodeFactory.instance.objectNode();
        conditions.set("fields", fields);
        return conditions;
    }

    public ExportJobInput.Item normalizeLaunchItem(@NonNull ExportJobInput.Item item) {
        List<ExportFilterDefinition> schema = this.schemaService.schemaFor(item.defCode());
        List<Map<String, Object>> fields = new ArrayList<>();
        for (NormalizedField field : normalizeValues(item.defCode(), schema, item.conditions())) {
            fields.add(Map.of("fieldCode", field.key(), "operator", field.operator(), "value", field.value()));
        }
        Map<String, Object> conditions = fields.isEmpty() ? Map.of() : Map.of("fields", fields);
        return new ExportJobInput.Item(item.defCode(), conditions);
    }

    private void addCreateValue(Map<String, ExportFilterDefinition> declared, Set<String> seen,
                                Map<String, Object> values, JsonNode field) {
        if (field == null || !field.isObject() || field.size() != 3
                || !field.has("fieldCode") || !field.has("operator") || !field.has("value")) {
            throw new IllegalArgumentException("Export filter field entries must contain only fieldCode, operator and value");
        }
        String key = text(field.get("fieldCode"));
        ExportFilterDefinition definition = declared.get(key);
        if (definition == null) {
            throw new IllegalArgumentException("Unknown export filter field");
        }
        if (!seen.add(key)) {
            throw new IllegalArgumentException("Duplicate export filter field");
        }
        if (!expectedOperator(definition.control()).equals(text(field.get("operator")))) {
            throw new IllegalArgumentException("Export filter operator is invalid");
        }
        values.put(key, createValue(definition.control(), field.get("value")));
    }

    private List<NormalizedField> normalizeValues(String defCode, List<ExportFilterDefinition> schema,
                                                  Map<String, Object> values) {
        Set<String> knownFields = new HashSet<>();
        for (ExportFilterDefinition definition : schema) {
            knownFields.add(definition.key());
        }
        for (String field : values.keySet()) {
            if (!knownFields.contains(field)) {
                throw new IllegalArgumentException("Unknown export filter field");
            }
        }
        List<NormalizedField> normalized = new ArrayList<>();
        for (ExportFilterDefinition definition : schema) {
            if (values.containsKey(definition.key())
                    && TaxUnitCatalog.COMMON_FIELD_CODE.equals(definition.key())
                    && this.schemaService.executionQueryKey(defCode, definition.key()) == null) {
                continue;
            }
            NormalizedField field = values.containsKey(definition.key())
                    ? normalizeValue(definition, values.get(definition.key())) : null;
            if (field != null) {
                normalized.add(field);
            }
            if (definition.required() && field == null) {
                throw new IllegalArgumentException("Required export filter is empty");
            }
        }
        return normalized;
    }

    private NormalizedField normalizeValue(ExportFilterDefinition definition, Object value) {
        if (definition.control() == ExportFilterControl.MULTI_SELECT) {
            return normalizeMultiSelect(definition, value);
        }
        String text = textValue(value);
        if (text == null) {
            return null;
        }
        if (definition.control() == ExportFilterControl.SINGLE_SELECT) {
            assertOptionsAllowed(definition, List.of(text));
        }
        return new NormalizedField(definition.key(), expectedOperator(definition.control()), text);
    }

    private NormalizedField normalizeMultiSelect(ExportFilterDefinition definition, Object value) {
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException("Export multi-select value must be a list");
        }
        if (values.isEmpty()) {
            return null;
        }
        List<String> selected = new ArrayList<>();
        for (Object option : values) {
            String text = textValue(option);
            if (text != null) {
                selected.add(text);
            }
        }
        if (selected.isEmpty()) {
            return null;
        }
        if (TaxUnitCatalog.COMMON_FIELD_CODE.equals(definition.key())) {
            this.optionService.assertTaxUnitsAllowed(selected);
            return new NormalizedField(definition.key(), "IN", selected.stream().distinct().toList());
        }
        assertOptionsAllowed(definition, selected);
        return new NormalizedField(definition.key(), "IN", List.copyOf(selected));
    }

    private Object createValue(ExportFilterControl control, JsonNode value) {
        if (control == ExportFilterControl.MULTI_SELECT) {
            if (value == null || !value.isArray()) {
                throw new IllegalArgumentException("Export multi-select value must be a list");
            }
            List<Object> values = new ArrayList<>();
            for (JsonNode element : value) {
                values.add(javaValue(element));
            }
            return values;
        }
        if (control == ExportFilterControl.SINGLE_SELECT && value != null && value.isArray()) {
            if (value.size() != 1) {
                throw new IllegalArgumentException("Export single-select value must contain exactly one option");
            }
            return javaValue(value.get(0));
        }
        return javaValue(value);
    }

    private static Object javaValue(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isTextual() ? value.asText() : value;
    }

    private static Map<String, ExportFilterDefinition> declaredFields(List<ExportFilterDefinition> schema) {
        Map<String, ExportFilterDefinition> declared = new LinkedHashMap<>();
        for (ExportFilterDefinition definition : schema) {
            declared.put(definition.key(), definition);
        }
        return declared;
    }

    private static String expectedOperator(ExportFilterControl control) {
        if (control == ExportFilterControl.FUZZY_TEXT) {
            return "CONTAINS";
        }
        return control == ExportFilterControl.MULTI_SELECT ? "IN" : "EQ";
    }

    private static String text(JsonNode value) {
        if (value == null || !value.isTextual() || StringUtils.isBlank(value.asText())) {
            return null;
        }
        return value.asText();
    }

    private static String textValue(Object value) {
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("Export filter value must be a string");
        }
        return StringUtils.isBlank(text) ? null : text;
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

    private record NormalizedField(String key, String operator, Object value) {
    }
}
