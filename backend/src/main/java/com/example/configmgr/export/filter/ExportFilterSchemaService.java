package com.example.configmgr.export.filter;

import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class ExportFilterSchemaService {

    public static final List<String> DEFAULT_EXPORT_DEF_CODES = List.of();

    private static final ExportFilterDefinition COMMON_TAX_UNIT = new ExportFilterDefinition(
            TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false);

    // 当前只保留公共计税单元筛选；配置专属筛选定义当前置空。
    private static final Map<String, ExportFilterDefinition> FILTER_DEFINITIONS = Map.of();

    // 与 FILTER_DEFINITIONS 同步置空，使定义与配置引用保持双向闭合。
    private static final Map<String, List<String>> CONFIGURATION_FILTER_KEYS = Map.of();

    static {
        validateFilterTables(FILTER_DEFINITIONS, CONFIGURATION_FILTER_KEYS);
    }

    static void validateFilterTables(Map<String, ExportFilterDefinition> definitions,
                                     Map<String, List<String>> configurationFilterKeys) {
        Set<String> referenced = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : configurationFilterKeys.entrySet()) {
            for (String filterKey : entry.getValue()) {
                if (!definitions.containsKey(filterKey)) {
                    throw new IllegalStateException("Configuration " + entry.getKey()
                            + " references unknown export filter: " + filterKey);
                }
                if (!referenced.add(filterKey)) {
                    throw new IllegalStateException("Export filter is referenced more than once: " + filterKey);
                }
            }
        }
        for (String filterKey : definitions.keySet()) {
            if (!referenced.contains(filterKey)) {
                throw new IllegalStateException("Export filter is not referenced by any configuration: " + filterKey);
            }
        }
    }

    private final DefinitionCatalog catalog;

    public ExportFilterSchemaService(@NonNull DefinitionCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    public List<ExportFilterDefinition> commonFilters() {
        return List.of(COMMON_TAX_UNIT);
    }

    public DefinitionSlotCatalog.Snapshot snapshot() {
        return DefinitionSlotCatalog.Snapshot.of(this.catalog.list());
    }

    public String executionQueryKey(@NonNull String defCode, @NonNull String fieldCode) {
        return executionQueryKey(snapshot(), defCode, fieldCode);
    }

    public String executionQueryKey(@NonNull DefinitionSlotCatalog.Snapshot snapshot,
                                    @NonNull String defCode, @NonNull String fieldCode) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(defCode, "defCode");
        SlotDefinition definition = snapshot.definitionFor(defCode);
        List<String> rowFields = definition == null ? List.of()
                : CollectionUtils.emptyIfNull(definition.fields()).stream()
                .filter(Objects::nonNull).map(SlotField::code).toList();
        return ExportFilterQueryMapper.queryKey(rowFields, fieldCode);
    }

    public List<ExportFilterDefinition> schemaFor(@NonNull String defCode) {
        return schemaFor(snapshot(), defCode);
    }

    public List<ExportFilterDefinition> schemaFor(@NonNull DefinitionSlotCatalog.Snapshot snapshot,
                                                   @NonNull String defCode) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(defCode, "defCode");
        SlotDefinition definition = snapshot.definitionFor(defCode);
        if (definition == null) {
            return List.of();
        }
        Map<String, SlotField> fields = new LinkedHashMap<>();
        for (SlotField field : CollectionUtils.emptyIfNull(definition.fields())) {
            if (field == null) {
                continue;
            }
            fields.put(field.code(), field);
        }
        List<ExportFilterDefinition> schema = new ArrayList<>();
        for (String filterKey : CONFIGURATION_FILTER_KEYS.getOrDefault(defCode, List.of())) {
            ExportFilterDefinition declared = FILTER_DEFINITIONS.get(filterKey);
            if (declared == null) {
                throw new IllegalStateException("Unknown export filter definition: " + filterKey);
            }
            SlotField field = fields.get(declared.key());
            if (field != null) {
                schema.add(new ExportFilterDefinition(declared.key(),
                        StringUtils.defaultIfBlank(field.label(), declared.label()), declared.control(),
                        declared.optionProvider(), declared.required()));
            }
        }
        schema.addAll(commonFilters());
        return List.copyOf(schema);
    }

    public String displayNameFor(@NonNull String defCode) {
        return displayNameFor(snapshot(), defCode);
    }

    public String displayNameFor(@NonNull DefinitionSlotCatalog.Snapshot snapshot, @NonNull String defCode) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(defCode, "defCode");
        return snapshot.displayNameFor(defCode);
    }

    public String levelFor(@NonNull String defCode) {
        return levelFor(snapshot(), defCode);
    }

    public String levelFor(@NonNull DefinitionSlotCatalog.Snapshot snapshot, @NonNull String defCode) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(defCode, "defCode");
        return snapshot.levelFor(defCode);
    }

    public List<String> defaultDefCodes() {
        return DEFAULT_EXPORT_DEF_CODES;
    }
}
