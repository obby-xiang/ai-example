package com.example.configmgr.export.filter;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.common.TestLogCapture;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaxUnitConditionValidatorTest {

    @Test
    void validatesEnabledCodesAsBatchAndNormalizesToUniqueInCondition() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("MERP_HTAX_SS_040"))).thenReturn(List.of(new ExportFilterDefinition(
                TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.levelFor(any(), eq("MERP_HTAX_SS_040"))).thenReturn("TAX_UNIT");
        ExportFilterOptionService optionService = new ExportFilterOptionService(mock(DefinitionCatalog.class),
                mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, optionService);
        ExportJobInput.Item input = new ExportJobInput.Item("MERP_HTAX_SS_040",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0001", "0002", "0001")));

        ExportJobInput.Item normalized = validator.normalizeLaunchItem(input);

        assertThat(normalized.conditions()).containsOnlyKeys("fields");
        assertThat(normalized.conditions().get("fields")).isEqualTo(List.of(Map.of(
                "fieldCode", "taxCalcCommunityCode", "operator", "IN", "value", List.of("0001", "0002"))));
        ExportJobInput.Item unknown = new ExportJobInput.Item("MERP_HTAX_SS_040",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0001", "TU0021")));
        assertThatThrownBy(() -> validator.normalizeLaunchItem(unknown))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown or disabled tax unit code");
    }

    @Test
    void commonDraftFieldWritesOnlySelectedTaxUnitItems() throws Exception {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        stubLevels(schemaService);
        for (String defCode : List.of("GLOBAL_A", "COUNTRY_B", "TAX_A", "TAX_B")) {
            when(schemaService.schemaFor(any(), eq(defCode))).thenReturn(List.of(commonDefinition()));
        }
        ExportFilterOptionService optionService = realOptionService();
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, optionService);
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(
                List.of("GLOBAL_A", "TAX_A", "COUNTRY_B", "TAX_B"), conditions);

        assertThat(items).containsExactly(
                new ExportJobInput.Item("GLOBAL_A", Map.of()),
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("COUNTRY_B", Map.of()),
                new ExportJobInput.Item("TAX_B", Map.of("taxCalcCommunityCode", List.of("0021"))));
    }

    @Test
    void commonDraftFieldWritesNothingWhenOnlyGlobalOrCountrySelected() throws Exception {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        stubLevels(schemaService);
        when(schemaService.schemaFor(any(), eq("GLOBAL_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("COUNTRY_B"))).thenReturn(List.of(commonDefinition()));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of("GLOBAL_A", "COUNTRY_B"), conditions);

        assertThat(items).containsExactly(
                new ExportJobInput.Item("GLOBAL_A", Map.of()),
                new ExportJobInput.Item("COUNTRY_B", Map.of()));
    }

    @Test
    void sanitizeRemovesCommonFieldFromGlobalAndCountryButKeepsTaxUnitAndOtherConditions() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        stubLevels(schemaService);
        when(schemaService.schemaFor(any(), eq("GLOBAL_A"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                commonDefinition()));
        when(schemaService.schemaFor(any(), eq("TAX_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("COUNTRY_B"))).thenReturn(List.of(
                new ExportFilterDefinition("countryCode", "国家编码", ExportFilterControl.EXACT_TEXT, null, false),
                commonDefinition()));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        List<ExportJobInput.Item> items = List.of(
                new ExportJobInput.Item("GLOBAL_A", Map.of(
                        "code", "G1", "taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("COUNTRY_B", Map.of(
                        "countryCode", "CN", "taxCalcCommunityCode", List.of("0022"))));

        List<ExportJobInput.Item> sanitized = validator.sanitizeDraftItems(items);

        assertThat(sanitized).containsExactly(
                new ExportJobInput.Item("GLOBAL_A", Map.of("code", "G1")),
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("COUNTRY_B", Map.of("countryCode", "CN")));
    }

    @Test
    void commonDraftFieldFailsClosedWhenCatalogLevelLookupFails() throws Exception {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("GLOBAL_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("TAX_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("UNKNOWN_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.levelFor(any(), eq("GLOBAL_A"))).thenReturn("GLOBAL");
        when(schemaService.levelFor(any(), eq("TAX_A"))).thenReturn("TAX_UNIT");
        when(schemaService.levelFor(any(), eq("UNKNOWN_A"))).thenThrow(new IllegalStateException("catalog down"));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0022"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0023"]}
                ]}
                """);

        assertThatThrownBy(() -> validator.buildDraftItems(
                List.of("GLOBAL_A", "TAX_A", "UNKNOWN_A"), conditions))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UNKNOWN_A");
        verify(schemaService, times(1)).levelFor(any(), eq("GLOBAL_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("TAX_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("UNKNOWN_A"));
    }

    @Test
    void sanitizeFailsClosedWhenCatalogLevelLookupFails() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("GLOBAL_A"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                commonDefinition()));
        when(schemaService.schemaFor(any(), eq("TAX_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("UNKNOWN_A"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                commonDefinition()));
        when(schemaService.levelFor(any(), eq("GLOBAL_A"))).thenReturn("GLOBAL");
        when(schemaService.levelFor(any(), eq("TAX_A"))).thenReturn("TAX_UNIT");
        when(schemaService.levelFor(any(), eq("UNKNOWN_A"))).thenThrow(new IllegalStateException("catalog down"));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        List<ExportJobInput.Item> items = List.of(
                new ExportJobInput.Item("GLOBAL_A", Map.of("code", "G1", "taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("UNKNOWN_A", Map.of("code", "U1", "taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))));

        assertThatThrownBy(() -> validator.sanitizeDraftItems(items))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UNKNOWN_A");
        verify(schemaService, times(1)).levelFor(any(), eq("GLOBAL_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("TAX_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("UNKNOWN_A"));
    }

    @Test
    void commonDraftFieldFailsClosedWhenCatalogLevelIsNull() throws Exception {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("GLOBAL_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("TAX_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("UNKNOWN_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.levelFor(any(), eq("GLOBAL_A"))).thenReturn("GLOBAL");
        when(schemaService.levelFor(any(), eq("TAX_A"))).thenReturn("TAX_UNIT");
        when(schemaService.levelFor(any(), eq("UNKNOWN_A"))).thenReturn(null);
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}]}
                """);

        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            assertThatThrownBy(() -> validator.buildDraftItems(
                    List.of("GLOBAL_A", "TAX_A", "UNKNOWN_A"), conditions))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("UNKNOWN_A");
            assertThat(capture.messages(Level.WARN))
                    .anyMatch(message -> message.contains("UNKNOWN_A"));
        }
        verify(schemaService, times(1)).levelFor(any(), eq("GLOBAL_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("TAX_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("UNKNOWN_A"));
    }

    @Test
    void sanitizeFailsClosedWhenCatalogLevelIsNull() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("GLOBAL_A"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                commonDefinition()));
        when(schemaService.schemaFor(any(), eq("TAX_A"))).thenReturn(List.of(commonDefinition()));
        when(schemaService.schemaFor(any(), eq("UNKNOWN_A"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                commonDefinition()));
        when(schemaService.levelFor(any(), eq("GLOBAL_A"))).thenReturn("GLOBAL");
        when(schemaService.levelFor(any(), eq("TAX_A"))).thenReturn("TAX_UNIT");
        when(schemaService.levelFor(any(), eq("UNKNOWN_A"))).thenReturn(null);
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        List<ExportJobInput.Item> items = List.of(
                new ExportJobInput.Item("GLOBAL_A", Map.of("code", "G1", "taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("UNKNOWN_A", Map.of("code", "U1", "taxCalcCommunityCode", List.of("0021"))));

        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            assertThatThrownBy(() -> validator.sanitizeDraftItems(items))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("UNKNOWN_A");
            assertThat(capture.messages(Level.WARN))
                    .anyMatch(message -> message.contains("UNKNOWN_A"));
        }
        verify(schemaService, times(1)).levelFor(any(), eq("GLOBAL_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("TAX_A"));
        verify(schemaService, times(1)).levelFor(any(), eq("UNKNOWN_A"));
    }

    @Test
    void buildDraftItemsReadsCatalogOnceForAllSelectedDefinitions() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(twoDefinitionCatalog(reads));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of("TAX_A", "TAX_B"), conditions);

        assertThat(items).containsExactly(
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_B", Map.of("taxCalcCommunityCode", List.of("0021"))));
        assertThat(reads).hasValue(1);
    }

    @Test
    void sanitizeDraftItemsReadsCatalogOnceForAllDefinitions() {
        AtomicInteger reads = new AtomicInteger();
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(twoDefinitionCatalog(reads));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        List<ExportJobInput.Item> items = List.of(
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_B", Map.of("taxCalcCommunityCode", List.of("0022"))));

        List<ExportJobInput.Item> sanitized = validator.sanitizeDraftItems(items);

        assertThat(sanitized).containsExactly(
                new ExportJobInput.Item("TAX_A", Map.of("taxCalcCommunityCode", List.of("0021"))),
                new ExportJobInput.Item("TAX_B", Map.of("taxCalcCommunityCode", List.of("0022"))));
        assertThat(reads).hasValue(1);
    }

    @Test
    void fixedSchemaFieldsReadsCatalogOnceForAllDefinitions() {
        AtomicInteger reads = new AtomicInteger();
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(twoDefinitionCatalog(reads));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());

        Map<String, java.util.Set<String>> fields = validator.fixedSchemaFields(List.of("TAX_A", "TAX_B"));

        assertThat(fields).containsOnlyKeys("TAX_A", "TAX_B");
        assertThat(fields.get("TAX_A")).contains("taxCalcCommunityCode");
        assertThat(reads).hasValue(1);
    }

    @Test
    void normalizeLaunchItemReadsCatalogOnceForSchemaAndExecutionQueryKey() {
        AtomicInteger reads = new AtomicInteger();
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(twoDefinitionCatalog(reads));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        ExportJobInput.Item input = new ExportJobInput.Item("TAX_A",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0001", "0002")));

        ExportJobInput.Item normalized = validator.normalizeLaunchItem(input);

        assertThat(normalized.conditions()).containsOnlyKeys("fields");
        assertThat(reads).hasValue(1);
    }

    @Test
    void normalizeLaunchItemsReadsCatalogOnceForAllItems() {
        AtomicInteger reads = new AtomicInteger();
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(twoDefinitionCatalog(reads));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService, realOptionService());
        List<ExportJobInput.Item> items = List.of(
                new ExportJobInput.Item("TAX_A", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0001"))),
                new ExportJobInput.Item("TAX_B", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0001"))));

        List<ExportJobInput.Item> normalized = validator.normalizeLaunchItems(items).items();

        assertThat(normalized).hasSize(2);
        assertThat(reads).hasValue(1);
    }

    private static DefinitionCatalog twoDefinitionCatalog(AtomicInteger reads) {
        List<SlotDefinition> definitions = List.of(
                new SlotDefinition("TAX_A", "税费A", "TAX_UNIT", List.of(
                        new SlotField("taxUnitCode", "计税单元", true, List.of()))),
                new SlotDefinition("TAX_B", "税费B", "TAX_UNIT", List.of(
                        new SlotField("taxUnitCode", "计税单元", true, List.of()))));
        return () -> {
            reads.incrementAndGet();
            return definitions;
        };
    }

    private static void stubLevels(ExportFilterSchemaService schemaService) {
        when(schemaService.levelFor(any(), eq("GLOBAL_A"))).thenReturn("GLOBAL");
        when(schemaService.levelFor(any(), eq("TAX_A"))).thenReturn("TAX_UNIT");
        when(schemaService.levelFor(any(), eq("COUNTRY_B"))).thenReturn("COUNTRY");
        when(schemaService.levelFor(any(), eq("TAX_B"))).thenReturn("TAX_UNIT");
    }

    private static ExportFilterDefinition commonDefinition() {
        return new ExportFilterDefinition(
                TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false);
    }

    private static ExportFilterOptionService realOptionService() {
        return new ExportFilterOptionService(mock(DefinitionCatalog.class),
                mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());
    }
}
