package com.example.configmgr.export.filter;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.common.TestLogCapture;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExportFilterConditionValidatorDraftTest {

    private static final String DEF_CODE = "DOC_TYPE";
    private static final String MULTI_FIELD = "taxType";
    private static final String PROVIDER = "static:DOC_TYPE.taxType";

    @Test
    void buildDraftItemsKeepsAllowedOptionsInOriginalOrderAndDeduplicates() throws Exception {
        ExportFilterConditionValidator validator = validatorWithOptions();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxType","operator":"IN",
                  "value":["VAT","BAD","PURCHASE","VAT","NOPE","SALES"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of(DEF_CODE), conditions);

        assertThat(items).containsExactly(new ExportJobInput.Item(DEF_CODE,
                Map.of(MULTI_FIELD, List.of("VAT", "PURCHASE", "SALES"))));
    }

    @Test
    void buildDraftItemsMapsOptionLabelsToValuesInOriginalOrderAndDeduplicates() throws Exception {
        ExportFilterConditionValidator validator = validatorWithOptions();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxType","operator":"IN",
                  "value":["增值税","BAD","VAT","采购"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of(DEF_CODE), conditions);

        assertThat(items).containsExactly(new ExportJobInput.Item(DEF_CODE,
                Map.of(MULTI_FIELD, List.of("VAT", "PURCHASE"))));
    }

    @Test
    void buildDraftItemsMapsTaxUnitNamesToCodesInOriginalOrderAndDeduplicates() throws Exception {
        ExportFilterConditionValidator validator = validatorWithTaxUnitSchema();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN",
                  "value":["Synthetic Tax Unit 0002","TU9999","0001","0002"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of("TAX_A"), conditions);

        assertThat(items).containsExactly(new ExportJobInput.Item("TAX_A",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0002", "0001"))));
    }

    @Test
    void buildDraftItemsOmitsMultiSelectFieldWhenAllOptionsAreInvalid() throws Exception {
        ExportFilterConditionValidator validator = validatorWithOptions();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxType","operator":"IN","value":["BAD","NOPE"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of(DEF_CODE), conditions);

        assertThat(items).containsExactly(new ExportJobInput.Item(DEF_CODE, Map.of()));
    }

    @Test
    void sanitizeDraftItemsKeepsAllowedOptionsAndOtherFields() {
        ExportFilterConditionValidator validator = validatorWithOptions();
        List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item(DEF_CODE, Map.of(
                MULTI_FIELD, List.of("VAT", "BAD", "SALES", "VAT"),
                "code", "D1")));

        List<ExportJobInput.Item> sanitized = validator.sanitizeDraftItems(items);

        assertThat(sanitized).containsExactly(new ExportJobInput.Item(DEF_CODE, Map.of(
                MULTI_FIELD, List.of("VAT", "SALES"),
                "code", "D1")));
    }

    @Test
    void sanitizeDraftItemsOmitsMultiSelectFieldWhenAllOptionsAreInvalid() {
        ExportFilterConditionValidator validator = validatorWithOptions();
        List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item(DEF_CODE,
                Map.of(MULTI_FIELD, List.of("BAD", "NOPE"), "code", "D1")));

        List<ExportJobInput.Item> sanitized = validator.sanitizeDraftItems(items);

        assertThat(sanitized).containsExactly(new ExportJobInput.Item(DEF_CODE, Map.of("code", "D1")));
    }

    @Test
    void buildDraftItemsKeepsValidTaxUnitSubsetInOriginalOrderAndDeduplicates() throws Exception {
        ExportFilterConditionValidator validator = validatorWithTaxUnitSchema();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN",
                  "value":["0002","TU9999","0001","0002","0001"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of("TAX_A"), conditions);

        assertThat(items).containsExactly(new ExportJobInput.Item("TAX_A",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0002", "0001"))));
    }

    @Test
    void sanitizeDraftItemsKeepsValidTaxUnitSubsetInOriginalOrderAndDeduplicates() {
        ExportFilterConditionValidator validator = validatorWithTaxUnitSchema();
        List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item("TAX_A",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0002", "TU9999", "0001", "0002"))));

        List<ExportJobInput.Item> sanitized = validator.sanitizeDraftItems(items);

        assertThat(sanitized).containsExactly(new ExportJobInput.Item("TAX_A",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0002", "0001"))));
    }

    @Test
    void normalizeLaunchItemStillRejectsInvalidMultiSelectOption() {
        ExportFilterConditionValidator validator = validatorWithOptions();
        ExportJobInput.Item item = new ExportJobInput.Item(DEF_CODE,
                Map.of(MULTI_FIELD, List.of("VAT", "BAD")));

        assertThatThrownBy(() -> validator.normalizeLaunchItem(item))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Export filter option is not allowed");
    }

    @Test
    void buildDraftItemsLogsWarnWithoutRawValueWhenMultiSelectValueIsNotArray() throws Exception {
        ExportFilterConditionValidator validator = validatorWithOptions();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxType","operator":"IN","value":"VAT-SECRET"}]}
                """);

        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            List<ExportJobInput.Item> items = validator.buildDraftItems(List.of(DEF_CODE), conditions);

            assertThat(items).containsExactly(new ExportJobInput.Item(DEF_CODE, Map.of()));
            List<String> warnings = capture.messages(Level.WARN);
            assertThat(warnings).anyMatch(message -> message.contains(MULTI_FIELD));
            assertThat(warnings).allMatch(message -> !message.contains("VAT-SECRET"));
        }
    }

    @Test
    void buildDraftItemsLogsWarnCountsWithoutRawValuesForUnusableMultiSelectElements() throws Exception {
        ExportFilterConditionValidator validator = validatorWithOptions();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxType","operator":"IN",
                  "value":["VAT",123,"","SECRET-BAD"]}]}
                """);

        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            List<ExportJobInput.Item> items = validator.buildDraftItems(List.of(DEF_CODE), conditions);

            assertThat(items).containsExactly(new ExportJobInput.Item(DEF_CODE,
                    Map.of(MULTI_FIELD, List.of("VAT"))));
            List<String> warnings = capture.messages(Level.WARN);
            assertThat(warnings).anyMatch(message -> message.contains(MULTI_FIELD)
                    && message.contains("nonTextCount=1") && message.contains("blankCount=1"));
            assertThat(warnings).anyMatch(message -> message.contains(MULTI_FIELD)
                    && message.contains("rejectedCount=1") && message.contains("keptCount=1"));
            assertThat(warnings).allMatch(message -> !message.contains("SECRET-BAD") && !message.contains("123"));
        }
    }

    @Test
    void buildDraftItemsDoesNotLogWarnForEmptyMultiSelectArray() throws Exception {
        ExportFilterConditionValidator validator = validatorWithOptions();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxType","operator":"IN","value":[]}]}
                """);

        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            List<ExportJobInput.Item> items = validator.buildDraftItems(List.of(DEF_CODE), conditions);

            assertThat(items).containsExactly(new ExportJobInput.Item(DEF_CODE, Map.of()));
            assertThat(capture.messages(Level.WARN)).isEmpty();
        }
    }

    @Test
    void buildDraftItemsMatchesTaxUnitReferencesCaseSensitively() throws Exception {
        ExportFilterConditionValidator validator = validatorWithTaxUnitSchema();
        JsonNode conditions = AiJsonUtils.OBJECT_MAPPER.readTree("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN",
                  "value":["synthetic tax unit 0002","0002"]}]}
                """);

        List<ExportJobInput.Item> items = validator.buildDraftItems(List.of("TAX_A"), conditions);

        assertThat(items).containsExactly(new ExportJobInput.Item("TAX_A",
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0002"))));
    }

    private static ExportFilterConditionValidator validatorWithOptions() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.snapshot()).thenReturn(DefinitionSlotCatalog.Snapshot.of(List.of()));
        when(schemaService.schemaFor(any(), eq(DEF_CODE))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition(MULTI_FIELD, "税种类型", ExportFilterControl.MULTI_SELECT,
                        PROVIDER, false)));
        when(schemaService.levelFor(any(), eq(DEF_CODE))).thenReturn("GLOBAL");
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        when(optionService.options(PROVIDER)).thenReturn(List.of(
                Map.of("value", "VAT", "label", "增值税"),
                Map.of("value", "PURCHASE", "label", "采购"),
                Map.of("value", "SALES", "label", "销售")));
        return new ExportFilterConditionValidator(schemaService, optionService);
    }

    private static ExportFilterConditionValidator validatorWithTaxUnitSchema() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.snapshot()).thenReturn(DefinitionSlotCatalog.Snapshot.of(List.of()));
        when(schemaService.schemaFor(any(), eq("TAX_A"))).thenReturn(List.of(new ExportFilterDefinition(
                TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.levelFor(any(), eq("TAX_A"))).thenReturn("TAX_UNIT");
        ExportFilterOptionService optionService = new ExportFilterOptionService(mock(DefinitionCatalog.class),
                mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());
        return new ExportFilterConditionValidator(schemaService, optionService);
    }
}
