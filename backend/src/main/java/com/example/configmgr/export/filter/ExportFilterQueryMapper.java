package com.example.configmgr.export.filter;

import com.example.configmgr.data.service.QueryCondition;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

public final class ExportFilterQueryMapper {

    public static final String TAX_UNIT_ROW_FIELD = "taxUnitCode";

    private ExportFilterQueryMapper() {
    }

    public static String queryKey(Collection<String> rowFields, String fieldCode) {
        if (ObjectUtils.notEqual(TaxUnitCatalog.COMMON_FIELD_CODE, fieldCode)) {
            return fieldCode;
        }
        if (rowFields == null) {
            return null;
        }
        return rowFields.contains(TAX_UNIT_ROW_FIELD) ? TAX_UNIT_ROW_FIELD : null;
    }

    public static QueryCondition forDefinition(ConfigDefinition definition, QueryCondition source) {
        if (source == null || source.getFields() == null) {
            return source;
        }
        Objects.requireNonNull(definition, "definition");
        List<String> rowFields = CollectionUtils.emptyIfNull(definition.getFields()).stream()
                .filter(Objects::nonNull)
                .map(ConfigField::getCode).toList();
        List<QueryCondition.FieldCondition> fields = new ArrayList<>(CollectionUtils.size(source.getFields()));
        for (QueryCondition.FieldCondition field : source.getFields()) {
            if (field == null) {
                continue;
            }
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
        mapped.setScopeKeys(source.getScopeKeys() == null ? null : new ArrayList<>(source.getScopeKeys()));
        mapped.setFields(fields);
        return mapped;
    }
}
