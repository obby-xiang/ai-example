package com.example.configmgr.export.filter;

import com.example.configmgr.ai.slot.DefinitionCatalog;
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

    private static final Map<String, ExportFilterDefinition> FILTER_DEFINITIONS = Map.ofEntries(
            Map.entry("040.taxRegimeCode", new ExportFilterDefinition("taxRegimeCode", "税制编码",
                    ExportFilterControl.EXACT_TEXT, null, false)),
            Map.entry("040.taxRegimeName", new ExportFilterDefinition("taxRegimeName", "税制名称",
                    ExportFilterControl.FUZZY_TEXT, null, false)),
            Map.entry("040.taxSystemType", new ExportFilterDefinition("taxSystemType", "税务体系类型",
                    ExportFilterControl.SINGLE_SELECT, "static:MERP_HTAX_SS_040.taxSystemType", false)),
            Map.entry("040.enableFlag", new ExportFilterDefinition("enableFlag", "有效标识",
                    ExportFilterControl.SINGLE_SELECT, "static:MERP_HTAX_SS_040.enableFlag", false)),
            Map.entry("050.taxCategoryCode", new ExportFilterDefinition("taxCategoryCode", "税种编码",
                    ExportFilterControl.EXACT_TEXT, null, false)),
            Map.entry("050.taxCategoryName", new ExportFilterDefinition("taxCategoryName", "税种名称",
                    ExportFilterControl.FUZZY_TEXT, null, false)),
            Map.entry("050.taxCategoryType", new ExportFilterDefinition("taxCategoryType", "税种类型",
                    ExportFilterControl.EXACT_TEXT, null, false)),
            Map.entry("050.enableFlag", new ExportFilterDefinition("enableFlag", "有效标识",
                    ExportFilterControl.SINGLE_SELECT, "static:MERP_HTAX_SS_050.enableFlag", false)),
            Map.entry("090.taxRateCode", new ExportFilterDefinition("taxRateCode", "税码编码",
                    ExportFilterControl.EXACT_TEXT, null, false)),
            Map.entry("090.taxRateCodeName", new ExportFilterDefinition("taxRateCodeName", "税码名称",
                    ExportFilterControl.FUZZY_TEXT, null, false)),
            Map.entry("090.enableFlag", new ExportFilterDefinition("enableFlag", "有效标识",
                    ExportFilterControl.SINGLE_SELECT, "static:MERP_HTAX_SS_090.enableFlag", false)));

    private static final Map<String, List<String>> CONFIGURATION_FILTER_KEYS = Map.of(
            "MERP_HTAX_SS_040", List.of("040.taxRegimeCode", "040.taxRegimeName", "040.taxSystemType",
                    "040.enableFlag"),
            "MERP_HTAX_SS_050", List.of("050.taxCategoryCode", "050.taxCategoryName", "050.taxCategoryType",
                    "050.enableFlag"),
            "MERP_HTAX_SS_090", List.of("090.taxRateCode", "090.taxRateCodeName", "090.enableFlag"));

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

    public String executionQueryKey(@NonNull String defCode, @NonNull String fieldCode) {
        Objects.requireNonNull(defCode, "defCode");
        Objects.requireNonNull(fieldCode, "fieldCode");
        SlotDefinition definition = definitionFor(this.catalog.list(), defCode);
        List<String> rowFields = definition == null ? List.of()
                : CollectionUtils.emptyIfNull(definition.fields()).stream()
                .filter(Objects::nonNull).map(SlotField::code).toList();
        return ExportFilterQueryMapper.queryKey(rowFields, fieldCode);
    }

    public List<ExportFilterDefinition> schemaFor(@NonNull String defCode) {
        Objects.requireNonNull(defCode, "defCode");
        SlotDefinition definition = definitionFor(this.catalog.list(), defCode);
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
        Objects.requireNonNull(defCode, "defCode");
        SlotDefinition definition = definitionFor(this.catalog.list(), defCode);
        return definition == null ? defCode : StringUtils.defaultIfBlank(definition.name(), defCode);
    }

    public String levelFor(@NonNull String defCode) {
        Objects.requireNonNull(defCode, "defCode");
        SlotDefinition definition = definitionFor(this.catalog.list(), defCode);
        return definition == null ? null : definition.level();
    }

    public List<String> defaultDefCodes() {
        return DEFAULT_EXPORT_DEF_CODES;
    }

    private SlotDefinition definitionFor(List<SlotDefinition> definitions, String defCode) {
        if (CollectionUtils.isNotEmpty(definitions)) {
            for (SlotDefinition definition : definitions) {
                if (definition != null && defCode.equals(definition.code())) {
                    return definition;
                }
            }
        }
        return null;
    }
}
