package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
@Service
public class ExportFilterConditionValidator {

    private final ExportFilterSchemaService schemaService;

    private final ExportFilterOptionService optionService;

    public ExportFilterConditionValidator(@NonNull ExportFilterSchemaService schemaService,
                                          @NonNull ExportFilterOptionService optionService) {
        this.schemaService = Objects.requireNonNull(schemaService, "schemaService");
        this.optionService = Objects.requireNonNull(optionService, "optionService");
    }

    /**
     * 创建阶段一次性读取各配置的固定导出筛选字段：只用于"匹配/丢弃"，不产生校验结论。
     */
    public Map<String, Set<String>> fixedSchemaFields(List<String> defCodes) {
        DefinitionSlotCatalog.Snapshot snapshot = snapshotOrNull();
        Map<String, Set<String>> schemas = new LinkedHashMap<>();
        for (String defCode : distinctCodes(defCodes)) {
            schemas.put(defCode, Set.copyOf(declaredFieldsOrEmpty(snapshot, defCode).keySet()));
        }
        return Map.copyOf(schemas);
    }

    /**
     * 创建阶段/出卡阶段的宽松重建：按固定 schema 保留可用字段，丢弃不匹配、不可解析或选项非法的条目；
     * 不做 required 校验。定义层级无法读取（异常或空值）时 fail-closed 抛出，不把未知层级当作非 TAX_UNIT
     * 静默删除公共条件。
     */
    public List<ExportJobInput.Item> buildDraftItems(List<String> defCodes, JsonNode conditions) {
        List<String> selected = distinctCodes(defCodes);
        if (CollectionUtils.isEmpty(selected)) {
            return List.of();
        }
        return buildDraftItems(snapshotOrNull(), selected, conditions);
    }

    public List<ExportJobInput.Item> buildDraftItems(DefinitionSlotCatalog.Snapshot snapshot,
                                                     List<String> defCodes, JsonNode conditions) {
        List<String> selected = distinctCodes(defCodes);
        if (CollectionUtils.isEmpty(selected)) {
            return List.of();
        }
        return buildDraftItems(snapshot, selected, conditions, false);
    }

    /**
     * 后台批后续跑路径的草案重建：单个配置层级无法读取（异常或空值）记录 WARN 并跳过该配置，
     * 不影响其他正常配置，不按非 TAX_UNIT 继续。
     */
    public List<ExportJobInput.Item> buildDraftItemsForBatch(List<String> defCodes, JsonNode conditions) {
        List<String> selected = distinctCodes(defCodes);
        if (CollectionUtils.isEmpty(selected)) {
            return List.of();
        }
        return buildDraftItemsForBatch(snapshotOrNull(), selected, conditions);
    }

    public List<ExportJobInput.Item> buildDraftItemsForBatch(DefinitionSlotCatalog.Snapshot snapshot,
                                                             List<String> defCodes, JsonNode conditions) {
        List<String> selected = distinctCodes(defCodes);
        if (CollectionUtils.isEmpty(selected)) {
            return List.of();
        }
        return buildDraftItems(snapshot, selected, conditions, true);
    }

    private List<ExportJobInput.Item> buildDraftItems(DefinitionSlotCatalog.Snapshot snapshot,
                                                      List<String> selected, JsonNode conditions,
                                                      boolean isolateLevelFailures) {
        Map<String, Map<String, Object>> values = new LinkedHashMap<>();
        for (String defCode : selected) {
            values.put(defCode, new LinkedHashMap<>());
        }
        JsonNode fields = conditions == null || !conditions.isObject() ? null : conditions.get("fields");
        Map<String, Map<String, ExportFilterDefinition>> schemas = schemasFor(snapshot, selected);
        LevelLookup levelLookup = isolateLevelFailures
                ? levelsForBatch(snapshot, selected)
                : new LevelLookup(levelsFor(snapshot, selected), Set.of());
        if (fields instanceof ArrayNode array) {
            for (JsonNode entry : array) {
                addDraftEntry(selected, schemas, values, entry, levelLookup.levels());
            }
        }
        List<ExportJobInput.Item> items = new ArrayList<>(CollectionUtils.size(selected));
        for (String defCode : selected) {
            if (levelLookup.skippedDefCodes().contains(defCode)) {
                continue;
            }
            items.add(new ExportJobInput.Item(defCode, values.get(defCode)));
        }
        return List.copyOf(items);
    }

    /**
     * 已有草案按固定 schema 去噪：只保留仍可用的字段值，丢弃不可用项；定义层级无法读取（异常或空值）时
     * fail-closed 抛出，不把未知层级当作非 TAX_UNIT 静默删除公共条件。
     */
    public List<ExportJobInput.Item> sanitizeDraftItems(List<ExportJobInput.Item> items) {
        if (CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        return sanitizeDraftItems(snapshotOrNull(), items);
    }

    public List<ExportJobInput.Item> sanitizeDraftItems(DefinitionSlotCatalog.Snapshot snapshot,
                                                        List<ExportJobInput.Item> items) {
        if (CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        List<ExportJobInput.Item> safe = new ArrayList<>(CollectionUtils.size(items));
        Map<String, Map<String, ExportFilterDefinition>> schemas = new LinkedHashMap<>();
        List<String> defCodes = items.stream()
                .filter(Objects::nonNull)
                .map(ExportJobInput.Item::defCode)
                .filter(StringUtils::isNotBlank)
                .distinct()
                .toList();
        Map<String, String> levels = levelsFor(snapshot, defCodes);
        for (ExportJobInput.Item item : items) {
            if (item == null || StringUtils.isBlank(item.defCode())) {
                continue;
            }
            Map<String, ExportFilterDefinition> declared = schemas.computeIfAbsent(item.defCode(),
                    defCode -> declaredFieldsOrEmpty(snapshot, defCode));
            safe.add(new ExportJobInput.Item(item.defCode(),
                    sanitizeConditions(isTaxUnitLevel(levels, item.defCode()), declared, item.conditions())));
        }
        return List.copyOf(safe);
    }

    private Map<String, Object> sanitizeConditions(boolean taxUnitLevel,
                                                   Map<String, ExportFilterDefinition> declared,
                                                   Map<String, Object> conditions) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (MapUtils.isEmpty(conditions)) {
            return safe;
        }
        for (Map.Entry<String, Object> entry : conditions.entrySet()) {
            if (!taxUnitLevel && Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, entry.getKey())) {
                continue;
            }
            ExportFilterDefinition definition = declared.get(entry.getKey());
            if (definition == null) {
                continue;
            }
            Object value = draftValue(definition, AiJsonUtils.OBJECT_MAPPER.valueToTree(entry.getValue()));
            if (value != null) {
                safe.put(entry.getKey(), value);
            }
        }
        return safe;
    }

    private void addDraftEntry(List<String> selected, Map<String, Map<String, ExportFilterDefinition>> schemas,
                               Map<String, Map<String, Object>> values, JsonNode entry,
                               Map<String, String> levels) {
        if (!(entry instanceof ObjectNode object)) {
            return;
        }
        String fieldCode = text(object.get("fieldCode"));
        if (fieldCode == null) {
            fieldCode = TaxUnitCatalog.COMMON_FIELD_CODE;
        }
        String owner = text(object.get("defCode"));
        List<String> targets = draftTargets(selected, owner, fieldCode, levels);
        for (String target : targets) {
            ExportFilterDefinition definition = schemas.getOrDefault(target, Map.of()).get(fieldCode);
            if (definition == null) {
                continue;
            }
            Object value = draftValue(definition, object.get("value"));
            if (value != null) {
                values.get(target).putIfAbsent(fieldCode, value);
            }
        }
    }

    /**
     * 公共计税单元只共享到全部已选 TAX_UNIT 配置；专属字段必须指明所属配置，多配置下没有归属时丢弃。
     */
    private List<String> draftTargets(List<String> selected, String owner, String fieldCode,
                                      Map<String, String> levels) {
        if (Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, fieldCode)) {
            return selected.stream().filter(defCode -> isTaxUnitLevel(levels, defCode)).toList();
        }
        if (owner != null) {
            return selected.contains(owner) ? List.of(owner) : List.of();
        }
        if (CollectionUtils.size(selected) == 1) {
            return selected;
        }
        return List.of();
    }

    private Map<String, String> levelsFor(DefinitionSlotCatalog.Snapshot snapshot, List<String> defCodes) {
        Map<String, String> levels = new LinkedHashMap<>();
        for (String defCode : defCodes) {
            if (defCode == null || levels.containsKey(defCode)) {
                continue;
            }
            levels.put(defCode, requiredLevelFor(snapshot, defCode));
        }
        return levels;
    }

    private String requiredLevelFor(DefinitionSlotCatalog.Snapshot snapshot, String defCode) {
        String level;
        try {
            level = levelFor(snapshot, defCode);
        } catch (RuntimeException ex) {
            log.warn("could not read export filter definition level; failing export filter draft defCode={}",
                    defCode, ex);
            throw new IllegalStateException("Could not determine export filter definition level for " + defCode, ex);
        }
        if (StringUtils.isBlank(level)) {
            log.warn("could not read export filter definition level; failing export filter draft defCode={}", defCode);
            throw new IllegalStateException("Could not determine export filter definition level for " + defCode);
        }
        return level;
    }

    private LevelLookup levelsForBatch(DefinitionSlotCatalog.Snapshot snapshot, List<String> defCodes) {
        Map<String, String> levels = new LinkedHashMap<>();
        Set<String> skippedDefCodes = new HashSet<>();
        for (String defCode : defCodes) {
            if (defCode == null || levels.containsKey(defCode) || skippedDefCodes.contains(defCode)) {
                continue;
            }
            try {
                String level = levelFor(snapshot, defCode);
                if (StringUtils.isBlank(level)) {
                    log.warn("could not read export filter definition level in background batch; skipping defCode={}",
                            defCode);
                    skippedDefCodes.add(defCode);
                    continue;
                }
                levels.put(defCode, level);
            } catch (RuntimeException ex) {
                log.warn("could not read export filter definition level in background batch; skipping defCode={}",
                        defCode, ex);
                skippedDefCodes.add(defCode);
            }
        }
        return new LevelLookup(levels, skippedDefCodes);
    }

    private record LevelLookup(Map<String, String> levels, Set<String> skippedDefCodes) {
    }

    private String levelFor(DefinitionSlotCatalog.Snapshot snapshot, String defCode) {
        return snapshot == null ? this.schemaService.levelFor(defCode)
                : this.schemaService.levelFor(snapshot, defCode);
    }

    private static boolean isTaxUnitLevel(Map<String, String> levels, String defCode) {
        return Strings.CS.equals("TAX_UNIT", levels.get(defCode));
    }

    private Map<String, Map<String, ExportFilterDefinition>> schemasFor(DefinitionSlotCatalog.Snapshot snapshot,
                                                                        List<String> defCodes) {
        Map<String, Map<String, ExportFilterDefinition>> schemas = new LinkedHashMap<>();
        for (String defCode : distinctCodes(defCodes)) {
            schemas.put(defCode, declaredFieldsOrEmpty(snapshot, defCode));
        }
        return schemas;
    }

    private Map<String, ExportFilterDefinition> declaredFieldsOrEmpty(DefinitionSlotCatalog.Snapshot snapshot,
                                                                      String defCode) {
        try {
            return declaredFields(schemaFor(snapshot, defCode));
        } catch (RuntimeException ex) {
            log.warn("could not read export filter schema; dropping create-stage prefill defCode={}", defCode, ex);
            return Map.of();
        }
    }

    private List<ExportFilterDefinition> schemaFor(DefinitionSlotCatalog.Snapshot snapshot, String defCode) {
        return snapshot == null ? this.schemaService.schemaFor(defCode)
                : this.schemaService.schemaFor(snapshot, defCode);
    }

    private DefinitionSlotCatalog.Snapshot snapshotOrNull() {
        try {
            return this.schemaService.snapshot();
        } catch (RuntimeException ex) {
            log.warn("could not read export filter catalog snapshot; falling back to direct lookups", ex);
            return null;
        }
    }

    private Object draftValue(ExportFilterDefinition definition, JsonNode node) {
        try {
            if (definition.control() == ExportFilterControl.MULTI_SELECT) {
                return draftMultiSelectValue(definition, node);
            }
            NormalizedField normalized = normalizeValue(definition, createValue(definition.control(), node));
            return normalized == null ? null : normalized.value();
        } catch (RuntimeException ex) {
            log.warn("dropped unusable create-stage filter prefill field={}", definition.key(), ex);
            return null;
        }
    }

    private Object draftMultiSelectValue(ExportFilterDefinition definition, JsonNode node) {
        if (node == null || !node.isArray()) {
            log.warn("dropped unusable create-stage filter prefill field={} reason=NOT_A_LIST", definition.key());
            return null;
        }
        if (node.isEmpty()) {
            return null;
        }
        List<String> requested = new ArrayList<>();
        int nonTextCount = 0;
        int blankCount = 0;
        for (JsonNode element : node) {
            if (element == null || !element.isTextual()) {
                nonTextCount++;
                continue;
            }
            String text = textValue(element.asText());
            if (text == null) {
                blankCount++;
            } else {
                requested.add(text);
            }
        }
        if (nonTextCount > 0 || blankCount > 0) {
            log.warn("dropped unusable create-stage multi-select elements field={} nonTextCount={} blankCount={}",
                    definition.key(), nonTextCount, blankCount);
        }
        if (CollectionUtils.isEmpty(requested)) {
            return null;
        }
        List<String> selected = draftSelectedOptions(definition, requested);
        return CollectionUtils.isEmpty(selected) ? null : selected;
    }

    private List<String> draftSelectedOptions(ExportFilterDefinition definition, List<String> requested) {
        List<String> mapped = new ArrayList<>(requested.size());
        if (Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, definition.key())) {
            List<TaxUnitOption> units = ListUtils.emptyIfNull(this.optionService.taxUnits());
            for (String reference : requested) {
                String code = taxUnitCode(reference, units);
                if (code != null) {
                    mapped.add(code);
                }
            }
        } else {
            List<Map<String, String>> options = ListUtils.emptyIfNull(
                    this.optionService.options(definition.optionProvider()));
            for (String reference : requested) {
                String value = optionValue(reference, options);
                if (value != null) {
                    mapped.add(value);
                }
            }
        }
        int rejectedCount = requested.size() - mapped.size();
        if (rejectedCount > 0) {
            log.warn("dropped invalid create-stage multi-select options field={} rejectedCount={} keptCount={}",
                    definition.key(), rejectedCount, mapped.size());
        }
        return mapped.stream().distinct().toList();
    }

    private static String taxUnitCode(String reference, List<TaxUnitOption> units) {
        String token = StringUtils.trim(reference);
        if (StringUtils.isBlank(token)) {
            return null;
        }
        List<String> matches = units.stream().filter(Objects::nonNull)
                .filter(unit -> Strings.CS.equals(token, unit.taxCalcCommunityCode())
                        || Strings.CS.equals(token, unit.taxCalcCommunityName())
                        || Strings.CS.equals(token, unit.taxCalcCommunityNameAlias()))
                .map(TaxUnitOption::taxCalcCommunityCode).filter(Objects::nonNull).distinct().toList();
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    private static String optionValue(String reference, List<Map<String, String>> options) {
        List<String> exact = optionMatches(reference, options, false);
        if (exact.size() == 1) {
            return exact.getFirst();
        }
        if (exact.size() > 1) {
            return null;
        }
        List<String> ignoreCase = optionMatches(reference, options, true);
        return ignoreCase.size() == 1 ? ignoreCase.getFirst() : null;
    }

    private static List<String> optionMatches(String reference, List<Map<String, String>> options,
                                              boolean ignoreCase) {
        return options.stream().filter(Objects::nonNull)
                .filter(option -> ignoreCase
                        ? Strings.CI.equals(reference, option.get("value"))
                        || Strings.CI.equals(reference, option.get("label"))
                        : Strings.CS.equals(reference, option.get("value"))
                        || Strings.CS.equals(reference, option.get("label")))
                .map(option -> option.get("value")).filter(Objects::nonNull).distinct().toList();
    }

    private static List<String> distinctCodes(List<String> defCodes) {
        if (CollectionUtils.isEmpty(defCodes)) {
            return List.of();
        }
        return defCodes.stream().filter(StringUtils::isNotBlank).distinct().toList();
    }

    public ExportJobInput.Item normalizeLaunchItem(@NonNull ExportJobInput.Item item) {
        return normalizeLaunchItem(snapshotOrNull(), item);
    }

    public List<ExportJobInput.Item> normalizeLaunchItems(List<ExportJobInput.Item> items) {
        if (CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        return normalizeLaunchItems(snapshotOrNull(), items);
    }

    public List<ExportJobInput.Item> normalizeLaunchItems(DefinitionSlotCatalog.Snapshot snapshot,
                                                          List<ExportJobInput.Item> items) {
        if (CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        List<ExportJobInput.Item> normalized = new ArrayList<>(items.size());
        for (ExportJobInput.Item item : items) {
            normalized.add(normalizeLaunchItem(snapshot, item));
        }
        return List.copyOf(normalized);
    }

    private ExportJobInput.Item normalizeLaunchItem(DefinitionSlotCatalog.Snapshot snapshot,
                                                    @NonNull ExportJobInput.Item item) {
        List<ExportFilterDefinition> schema = schemaFor(snapshot, item.defCode());
        List<Map<String, Object>> fields = new ArrayList<>();
        for (NormalizedField field : normalizeValues(snapshot, item.defCode(), schema, item.conditions())) {
            fields.add(Map.of("fieldCode", field.key(), "operator", field.operator(), "value", field.value()));
        }
        Map<String, Object> conditions = CollectionUtils.isEmpty(fields) ? Map.of() : Map.of("fields", fields);
        return new ExportJobInput.Item(item.defCode(), conditions);
    }

    private List<NormalizedField> normalizeValues(DefinitionSlotCatalog.Snapshot snapshot, String defCode,
                                                  List<ExportFilterDefinition> schema,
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
                    && Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, definition.key())
                    && executionQueryKey(snapshot, defCode, definition.key()) == null) {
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

    private String executionQueryKey(DefinitionSlotCatalog.Snapshot snapshot, String defCode, String fieldCode) {
        return snapshot == null ? this.schemaService.executionQueryKey(defCode, fieldCode)
                : this.schemaService.executionQueryKey(snapshot, defCode, fieldCode);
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
        if (CollectionUtils.isEmpty(values)) {
            return null;
        }
        List<String> selected = new ArrayList<>();
        for (Object option : values) {
            String text = textValue(option);
            if (text != null) {
                selected.add(text);
            }
        }
        if (CollectionUtils.isEmpty(selected)) {
            return null;
        }
        if (Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, definition.key())) {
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
