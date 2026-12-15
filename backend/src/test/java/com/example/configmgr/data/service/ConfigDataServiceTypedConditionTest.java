package com.example.configmgr.data.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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

    @Test
    void exactlyFiftyThousandRowsMatchesAllWithFullTotal() {
        ConfigDataRow template = row("10", "2026/10/1", "001");
        List<ConfigDataRow> rows = new ArrayList<>(50_000);
        for (int i = 0; i < 50_000; i++) {
            rows.add(template);
        }
        ConfigDataService service = serviceWithRows(rows);

        var page = service.findPagedFiltered("D", null, cond("amount", "GT", "0"), 0, 200);

        assertThat(page.getContent()).hasSize(200);
        assertThat(page.getTotalElements()).isEqualTo(50_000);
        assertThat(page.getTotalPages()).isEqualTo(250);
    }

    @Test
    void fiftyThousandOneRowsFailsWithoutPartialPage() {
        ConfigDataRow template = row("10", "2026/10/1", "001");
        List<ConfigDataRow> rows = new ArrayList<>(50_001);
        for (int i = 0; i < 50_001; i++) {
            rows.add(template);
        }
        ConfigDataService service = serviceWithRows(rows);

        assertThatThrownBy(() -> service.findPagedFiltered("D", null, cond("amount", "GT", "0"), 0, 200))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("50000");
    }

    @Test
    void invalidStoredRowJsonPropagatesInsteadOfBeingSilentlyExcluded() {
        ConfigDataRow broken = row("10", "2026/10/1", "001");
        broken.setDataJson("{not-json");
        ConfigDataService service = serviceWithRows(List.of(row("10", "2026/10/1", "001"), broken));

        assertThatThrownBy(() -> service.findPagedFiltered("D", null, cond("amount", "GT", "0"), 0, 10))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void databaseFailurePropagates() {
        ConfigDataService service = serviceWithFailingRead("db down");

        assertThatThrownBy(() -> service.findPagedFiltered("D", null, cond("amount", "GT", "0"), 0, 10))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("db down");
    }

    @Test
    void zeroRowsIsSuccessfulEmptyPage() {
        ConfigDataService service = serviceWithRows(List.of());

        var page = service.findPagedFiltered("D", null, cond("amount", "GT", "0"), 0, 10);

        assertThat(page.getContent()).isEmpty();
        assertThat(page.getTotalElements()).isZero();
    }

    @Test
    void findPagedFilteredDeclaresRepeatableReadTransaction() throws Exception {
        Transactional tx = ConfigDataService.class
                .getMethod("findPagedFiltered", String.class, String.class, QueryCondition.class, int.class, int.class)
                .getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    private static ConfigDataService serviceWithRows(ConfigDataRow row) {
        return serviceWithRows(List.of(row));
    }

    private static ConfigDataService serviceWithRows(List<ConfigDataRow> rows) {
        ConfigDataRowRepository repository = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findByCode("D")).thenReturn(definition());
        when(repository.findByDefCodeOrderByRowKey("D")).thenReturn(rows);
        EntityManager entityManager = mock(EntityManager.class);
        stubBatchedQuery(entityManager, "D", rows);
        ConfigDataService service = new ConfigDataService(repository, definitions);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        return service;
    }

    private static ConfigDataService serviceWithFailingRead(String message) {
        ConfigDataRowRepository repository = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        when(definitions.findByCode("D")).thenReturn(definition());
        when(repository.findByDefCodeOrderByRowKey("D")).thenThrow(new IllegalStateException(message));
        EntityManager entityManager = mock(EntityManager.class);
        stubFailingQuery(entityManager, message);
        ConfigDataService service = new ConfigDataService(repository, definitions);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        return service;
    }

    @SuppressWarnings("unchecked")
    private static void stubBatchedQuery(EntityManager entityManager, String defCode, List<ConfigDataRow> rows) {
        TypedQuery<ConfigDataRow> query = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConfigDataRow.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        int[] offset = {0};
        int[] limit = {0};
        doAnswer(invocation -> {
            offset[0] = invocation.getArgument(0);
            return query;
        }).when(query).setFirstResult(anyInt());
        doAnswer(invocation -> {
            limit[0] = invocation.getArgument(0);
            return query;
        }).when(query).setMaxResults(anyInt());
        when(query.getResultList()).thenAnswer(invocation -> {
            int from = Math.min(offset[0], rows.size());
            int to = Math.min(from + limit[0], rows.size());
            return new ArrayList<>(rows.subList(from, to));
        });
    }

    @SuppressWarnings("unchecked")
    private static void stubFailingQuery(EntityManager entityManager, String message) {
        TypedQuery<ConfigDataRow> query = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConfigDataRow.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.setFirstResult(anyInt())).thenReturn(query);
        when(query.setMaxResults(anyInt())).thenReturn(query);
        when(query.getResultList()).thenThrow(new IllegalStateException(message));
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
