package com.example.configmgr.data.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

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
    void literalNullStoredJsonRowIsSkippedWhileObjectRowStillMatches() {
        ConfigDataRow nullJsonRow = row("10", "2026/10/1", "001");
        nullJsonRow.setRowKey("null-json");
        nullJsonRow.setDataJson("null");
        ConfigDataRow validRow = row("10", "2026/10/1", "002");
        validRow.setRowKey("valid");
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findByCode("D")).thenReturn(definition());
        when(rows.findByDefCodeOrderByRowKey("D")).thenReturn(List.of(nullJsonRow, validRow));
        ConfigDataService service = new ConfigDataService(rows, definitions,
                mock(ConfigStagingRowRepository.class), mock(ManagedEntityReleaser.class));

        var filtered = service.findPagedFiltered("D", null, cond("code", "EQ", "002"), 0, 10);

        assertThat(filtered.getTotalElements()).isEqualTo(1);
        assertThat(filtered.getContent()).singleElement()
                .satisfies(row -> assertThat(row.getRowKey()).isEqualTo("valid"));
        var unfiltered = service.findPagedFiltered("D", null, null, 0, 10);
        assertThat(unfiltered.getContent()).singleElement()
                .satisfies(row -> assertThat(row.getRowKey()).isEqualTo("valid"));
    }

    @Test
    void invalidDateIsRejectedBeforeAnyRowScan() {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findByCode("D")).thenReturn(definition());
        ConfigDataService service = new ConfigDataService(rows, definitions,
                mock(ConfigStagingRowRepository.class), mock(ManagedEntityReleaser.class));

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
        ConfigDataService service = new ConfigDataService(rows, definitions,
                mock(ConfigStagingRowRepository.class), mock(ManagedEntityReleaser.class));

        ConfigDataRow saved = service.save("D", "  ", null, "k", Map.of("code", "1"));

        assertThat(saved.getScopeType()).isEqualTo("GLOBAL");
        verify(rows).findRow("D", "GLOBAL", null, "k");
    }

    @Test
    void protectedRowsAreConsumedImmediatelyInOrderPerPage() throws Exception {
        var method = ConfigDataService.class.getMethod("deleteRowsOutOfRange",
                String.class, String.class, Long.class, LocalDateTime.class, Consumer.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        ConfigStagingRowRepository staging = mock(ConfigStagingRowRepository.class);
        ConfigDataService service = new ConfigDataService(rows, mock(DefinitionService.class), staging,
                mock(ManagedEntityReleaser.class));
        LocalDateTime importedAt = LocalDateTime.of(2026, 1, 1, 0, 0);
        when(staging.findDistinctScopeKeysPaged(10L, "D", PageRequest.of(0, 200)))
                .thenReturn(new PageImpl<>(List.of("HE"), PageRequest.of(0, 200), 1));
        ConfigDataRow first = rowWithId(1L, "R1");
        ConfigDataRow second = rowWithId(2L, "R2");
        ConfigDataRow third = rowWithId(3L, "R3");
        List<String> consumed = new ArrayList<>();
        when(rows.findProtectedRowsAfterId("D", "REGION", "HE", 10L, importedAt, 0L, PageRequest.of(0, 200)))
                .thenReturn(List.of(first, second));
        when(rows.findProtectedRowsAfterId("D", "REGION", "HE", 10L, importedAt, 2L, PageRequest.of(0, 200)))
                .thenAnswer(invocation -> {
                    assertThat(consumed).as("上一页保护行必须在查询下一页前即时消费")
                            .containsExactly("R1", "R2");
                    return List.of(third);
                });
        when(rows.findProtectedRowsAfterId("D", "REGION", "HE", 10L, importedAt, 3L, PageRequest.of(0, 200)))
                .thenReturn(List.of());

        @SuppressWarnings("unchecked")
        Consumer<ConfigDataRow> consumer = row -> consumed.add(row.getRowKey());
        int conflicts = (Integer) method.invoke(service, "D", "REGION", 10L, importedAt, consumer);

        assertThat(conflicts).isEqualTo(3);
        assertThat(consumed).containsExactly("R1", "R2", "R3");
        verify(rows).deleteRangeExcludingStaged("D", "REGION", "HE", 10L, importedAt);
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
        return new ConfigDataService(rows, definitions,
                mock(ConfigStagingRowRepository.class), mock(ManagedEntityReleaser.class));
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

    private static ConfigDataRow rowWithId(long id, String rowKey) {
        ConfigDataRow row = new ConfigDataRow();
        row.setId(id);
        row.setDefCode("D");
        row.setScopeType("REGION");
        row.setScopeKey("HE");
        row.setRowKey(rowKey);
        row.setDataJson("{}");
        return row;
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
