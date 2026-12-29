package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.gate.LaunchNormalization;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExportFilterConditionValidatorSnapshotFailureTest {

    private static final IllegalStateException CATALOG_DOWN = new IllegalStateException("catalog down");

    @Test
    void fixedSchemaFieldsPropagatesSnapshotReadFailureWithoutDirectLookups() {
        ExportFilterSchemaService schemaService = failingSchemaService();

        assertThatThrownBy(() -> validator(schemaService).fixedSchemaFields(List.of("A")))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups(schemaService);
    }

    @Test
    void buildDraftItemsPropagatesSnapshotReadFailureWithoutDirectLookups() throws Exception {
        ExportFilterSchemaService schemaService = failingSchemaService();

        assertThatThrownBy(() -> validator(schemaService).buildDraftItems(List.of("A"), conditions()))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups(schemaService);
    }

    @Test
    void buildDraftItemsForBatchPropagatesSnapshotReadFailureWithoutDirectLookups() throws Exception {
        ExportFilterSchemaService schemaService = failingSchemaService();

        assertThatThrownBy(() -> validator(schemaService).buildDraftItemsForBatch(List.of("A"), conditions()))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups(schemaService);
    }

    @Test
    void sanitizeDraftItemsPropagatesSnapshotReadFailureWithoutDirectLookups() {
        ExportFilterSchemaService schemaService = failingSchemaService();

        assertThatThrownBy(() -> validator(schemaService).sanitizeDraftItems(
                List.of(new ExportJobInput.Item("A", Map.of()))))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups(schemaService);
    }

    @Test
    void normalizeLaunchItemPropagatesSnapshotReadFailureWithoutDirectLookups() {
        ExportFilterSchemaService schemaService = failingSchemaService();

        assertThatThrownBy(() -> validator(schemaService).normalizeLaunchItem(
                new ExportJobInput.Item("A", Map.of())))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups(schemaService);
    }

    @Test
    void normalizeLaunchItemsPropagatesSnapshotReadFailureWithoutDirectLookups() {
        ExportFilterSchemaService schemaService = failingSchemaService();

        assertThatThrownBy(() -> validator(schemaService).normalizeLaunchItems(
                List.of(new ExportJobInput.Item("A", Map.of()))))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups(schemaService);
    }

    @Test
    void unknownDefinitionKeepsNormalMissingSemanticsWhenSnapshotReadSucceeds() {
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(() -> List.of(
                new SlotDefinition("TAX_A", "税费A", "TAX_UNIT", List.of(
                        new SlotField("taxUnitCode", "计税单元", true, List.of())))));
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemaService,
                realOptionService());

        Map<String, java.util.Set<String>> fields = validator.fixedSchemaFields(List.of("UNKNOWN"));
        LaunchNormalization normalization = validator.normalizeLaunchItems(
                List.of(new ExportJobInput.Item("UNKNOWN", Map.of())));

        assertThat(fields).containsOnlyKeys("UNKNOWN");
        assertThat(fields.get("UNKNOWN")).isEmpty();
        assertThat(normalization.items()).containsExactly(new ExportJobInput.Item("UNKNOWN", Map.of()));
        assertThat(normalization.conditionsDropped()).isFalse();
    }

    private static ExportFilterConditionValidator validator(ExportFilterSchemaService schemaService) {
        return new ExportFilterConditionValidator(schemaService, realOptionService());
    }

    private static ExportFilterSchemaService failingSchemaService() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.snapshot()).thenThrow(CATALOG_DOWN);
        return schemaService;
    }

    private static void assertNoDirectLookups(ExportFilterSchemaService schemaService) {
        verify(schemaService, never()).schemaFor(anyString());
        verify(schemaService, never()).displayNameFor(anyString());
        verify(schemaService, never()).levelFor(anyString());
    }

    private static JsonNode conditions() throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readTree("{\"fields\":[]}");
    }

    private static ExportFilterOptionService realOptionService() {
        return new ExportFilterOptionService(mock(DefinitionCatalog.class),
                mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());
    }
}
