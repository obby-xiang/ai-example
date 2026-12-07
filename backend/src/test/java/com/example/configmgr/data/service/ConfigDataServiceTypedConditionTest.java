package com.example.configmgr.data.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S20/S21：字段类型上下文由 ConfigDataService 从定义读取并传给求值器。
 */
class ConfigDataServiceTypedConditionTest {

    @Test
    void definitionTypesDriveNumberDateAndStringSemantics() {
        ConfigDataService service = serviceWithRows(row("10", "2026/10/1", "001"));

        assertThat(service.findPagedFiltered("D", null, cond("amount", "EQ", "10.0"), 0, 10).getTotalElements())
                .as("NUMBER 10 = 10.0").isEqualTo(1);
        assertThat(service.findPagedFiltered("D", null, cond("bizDate", "EQ", "2026-10-01"), 0, 10).getTotalElements())
                .as("DATE Excel 文本与 ISO 等价").isEqualTo(1);
        assertThat(service.findPagedFiltered("D", null, cond("code", "EQ", "1"), 0, 10).getTotalElements())
                .as("STRING 001 与 1 不相等").isZero();
    }

    @Test
    void invalidDateIsRejectedBeforeAnyRowScan() {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findByCode("D")).thenReturn(definition());
        ConfigDataService service = new ConfigDataService(rows, definitions);

        assertThatThrownBy(() -> service.findPagedFiltered("D", null, cond("bizDate", "EQ", "2026-02-30"), 0, 10))
                .isInstanceOf(CodedIllegalArgumentException.class)
                .hasMessageContaining("DATE");
        verify(rows, never()).findByDefCodeOrderByRowKey(anyString());
    }

    @Test
    void blankScopeTypeIsNormalizedToGlobalOnSave() throws Exception {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDefinition definition = definition();
        definition.getFields().getFirst().setKey(true);
        when(definitions.findByCode("D")).thenReturn(definition);
        when(rows.findRow(anyString(), anyString(), any(), anyString())).thenReturn(Optional.empty());
        when(rows.save(any(ConfigDataRow.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ConfigDataService service = new ConfigDataService(rows, definitions);

        ConfigDataRow saved = service.save("D", "  ", null, "k", Map.of("code", "1"));

        assertThat(saved.getScopeType()).isEqualTo("GLOBAL");
        verify(rows).findRow("D", "GLOBAL", null, "k");
    }

    @Test
    void hugePageSizeAfterFilteringDoesNotOverflow() {
        ConfigDataService service = serviceWithRows(row("10", "2026/10/1", "001"));

        var page = service.findPagedFiltered("D", null, cond("amount", "GT", "0"), 1, Integer.MAX_VALUE);

        assertThat(page.getContent()).isEmpty();
        assertThat(page.getTotalElements()).isEqualTo(1);
    }

    private static ConfigDataService serviceWithRows(ConfigDataRow row) {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findByCode("D")).thenReturn(definition());
        when(rows.findByDefCodeOrderByRowKey("D")).thenReturn(List.of(row));
        return new ConfigDataService(rows, definitions);
    }

    private static ConfigDefinition definition() {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("D");
        definition.setName("D");
        List<ConfigField> fields = new ArrayList<>();
        fields.add(field("amount", ConfigField.FieldType.NUMBER));
        fields.add(field("bizDate", ConfigField.FieldType.DATE));
        fields.add(field("code", ConfigField.FieldType.STRING));
        definition.setFields(fields);
        return definition;
    }

    private static ConfigField field(String code, ConfigField.FieldType type) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(code);
        field.setFieldType(type);
        return field;
    }

    private static ConfigDataRow row(String amount, String bizDate, String code) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode("D");
        row.setScopeType("GLOBAL");
        row.setRowKey("r1");
        row.setDataJson("{\"amount\":\"" + amount + "\",\"bizDate\":\"" + bizDate + "\",\"code\":\"" + code + "\"}");
        return row;
    }

    private static QueryCondition cond(String fieldCode, String operator, Object value) {
        QueryCondition.FieldCondition fc = new QueryCondition.FieldCondition();
        fc.setFieldCode(fieldCode);
        fc.setOperator(operator);
        fc.setValue(value);
        QueryCondition condition = new QueryCondition();
        condition.setFields(List.of(fc));
        return condition;
    }
}
