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
    public static final String UNSUPPORTED_MESSAGE = "配置主表未定义 taxUnitCode 字段，不支持公共计税单元筛选；请移除该条件";

    private ExportFilterQueryMapper() {
    }

    public static String queryKey(Collection<String> rowFields, String fieldCode) {
        if (!TaxUnitCatalog.COMMON_FIELD_CODE.equals(fieldCode)) {
            return fieldCode;
        }
        if (rowFields.contains(TAX_UNIT_ROW_FIELD)) {
            return TAX_UNIT_ROW_FIELD;
        }
        throw new UnsupportedTaxUnitFilterException();
    }

    public static QueryCondition forDefinition(ConfigDefinition definition, QueryCondition source) {
        if (source == null || source.getFields() == null) {
            return source;
        }
        List<String> rowFields = CollectionUtils.emptyIfNull(definition.getFields()).stream()
                .map(ConfigField::getCode).toList();
        List<QueryCondition.FieldCondition> fields = new ArrayList<>(source.getFields().size());
        for (QueryCondition.FieldCondition field : source.getFields()) {
            QueryCondition.FieldCondition mapped = new QueryCondition.FieldCondition();
            mapped.setFieldCode(queryKey(rowFields, field.getFieldCode()));
            mapped.setOperator(field.getOperator());
            mapped.setValue(field.getValue());
            fields.add(mapped);
        }
        QueryCondition mapped = new QueryCondition();
        mapped.setScopeKeys(source.getScopeKeys());
        mapped.setFields(fields);
        return mapped;
    }

    public static final class UnsupportedTaxUnitFilterException extends IllegalArgumentException {
        public UnsupportedTaxUnitFilterException() {
            super(UNSUPPORTED_MESSAGE);
        }
    }
}
