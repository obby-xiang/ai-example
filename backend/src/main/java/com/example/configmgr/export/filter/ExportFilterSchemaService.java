package com.example.configmgr.export.filter;

import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import lombok.NonNull;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ExportFilterSchemaService {

    public static final List<String> DEFAULT_EXPORT_DEF_CODES = List.of("CURRENCY");

    private static final Map<String, ExportFilterDefinition> FILTER_DEFINITIONS = Map.of(
            "code", new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
            "name", new ExportFilterDefinition("name", "名称", ExportFilterControl.FUZZY_TEXT, null, false),
            "DOC_TYPE.category", new ExportFilterDefinition("category", "单据分类",
                    ExportFilterControl.SINGLE_SELECT, "static:DOC_TYPE.category", false),
            "TAX_RATE.taxType", new ExportFilterDefinition("taxType", "税种类型",
                    ExportFilterControl.MULTI_SELECT, "static:TAX_RATE.taxType", false));

    private static final Map<String, List<String>> CONFIGURATION_FILTER_KEYS = Map.of(
            "CURRENCY", List.of("code", "name"),
            "DOC_TYPE", List.of("code", "DOC_TYPE.category"),
            "TAX_RATE", List.of("TAX_RATE.taxType"),
            "APPROVE_ROLE", List.of());

    private final DefinitionCatalog catalog;

    public ExportFilterSchemaService(@NonNull DefinitionCatalog catalog) {
        this.catalog = catalog;
    }

    public List<ExportFilterDefinition> schemaFor(@NonNull String defCode) {
        SlotDefinition definition = definitionFor(this.catalog.list(), defCode);
        List<String> filterKeys = CONFIGURATION_FILTER_KEYS.get(defCode);
        if (definition == null || CollectionUtils.isEmpty(filterKeys)) {
            return List.of();
        }
        Map<String, SlotField> fields = new LinkedHashMap<>();
        for (SlotField field : definition.fields()) {
            fields.put(field.code(), field);
        }
        List<ExportFilterDefinition> schema = new ArrayList<>();
        for (String filterKey : filterKeys) {
            ExportFilterDefinition declared = FILTER_DEFINITIONS.get(filterKey);
            SlotField field = fields.get(declared.key());
            if (field != null) {
                schema.add(new ExportFilterDefinition(declared.key(),
                        StringUtils.defaultIfBlank(field.label(), declared.label()), declared.control(),
                        declared.optionProvider(), declared.required()));
            }
        }
        return List.copyOf(schema);
    }

    public String displayNameFor(@NonNull String defCode) {
        SlotDefinition definition = definitionFor(this.catalog.list(), defCode);
        return definition == null ? defCode : StringUtils.defaultIfBlank(definition.name(), defCode);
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
