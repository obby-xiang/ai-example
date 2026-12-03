package com.example.configmgr.export.filter;

import com.example.configmgr.data.service.QueryCondition;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.commons.collections4.CollectionUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public final class ExportFilterQueryMapper {

    public static final String TAX_UNIT_ROW_FIELD = "taxUnitCode";

    private ExportFilterQueryMapper() {
    }

    public static String queryKey(Collection<String> rowFields, String fieldCode) {
        if (!TaxUnitCatalog.COMMON_FIELD_CODE.equals(fieldCode)) {
            return fieldCode;
        }
        return rowFields.contains(TAX_UNIT_ROW_FIELD) ? TAX_UNIT_ROW_FIELD : null;
    }

    public static QueryCondition forDefinition(ConfigDefinition definition, QueryCondition source) {
        if (source == null || source.getFields() == null) {
            return source;
        }
        List<String> rowFields = CollectionUtils.emptyIfNull(definition.getFields()).stream()
                .map(ConfigField::getCode).toList();
        List<QueryCondition.FieldCondition> fields = new ArrayList<>(source.getFields().size());
        for (QueryCondition.FieldCondition field : source.getFields()) {
            String mappedFieldCode = queryKey(rowFields, field.getFieldCode());
            if (mappedFieldCode == null) {
                continue;
            }
            QueryCondition.FieldCondition mapped = new QueryCondition.FieldCondition();
            mapped.setFieldCode(mappedFieldCode);
            mapped.setOperator(field.getOperator());
            mapped.setValue(field.getValue());
            fields.add(mapped);
        }
        QueryCondition mapped = new QueryCondition();
        mapped.setScopeKeys(source.getScopeKeys());
        mapped.setFields(fields);
        return mapped;
    }
}
