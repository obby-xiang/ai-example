package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class HtaxCreateTaskProtocolTest {

    private static final String DEF_040 = "MERP_HTAX_SS_040";
    private static final String DEF_050 = "MERP_HTAX_SS_050";
    private static final String DEF_115 = "MERP_HTAX_SS_115";

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
    private final ExportFilterConditionValidator validator = new ExportFilterConditionValidator(
            new ExportFilterSchemaService(catalog()), new ExportFilterOptionService(catalog(),
            mock(FormOptionSourceRegistry.class), new TaxUnitCatalog()));

    @Test
    void groupsDedicatedConditionsIntoExistingDraftItemsWithoutCrossConfigurationValues() throws Exception {
        JsonNode conditions = read("""
                {"fields":[
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":"taxSystemType","operator":"EQ","value":"ITX"},
                  {"defCode":"MERP_HTAX_SS_050","fieldCode":"enableFlag","operator":"EQ","value":"Y"}
                ]}
                """);

        List<ExportJobInput.Item> items = this.validator.normalizeCreateConditions(List.of(DEF_040, DEF_050), conditions);

        assertThat(items).containsExactly(
                new ExportJobInput.Item(DEF_040, Map.of("taxSystemType", "ITX")),
                new ExportJobInput.Item(DEF_050, Map.of("enableFlag", "Y")));
    }

    @Test
    void sharesCommonTaxUnitsAcrossSelectedConfigurationsAndKeepsDedicatedValuesSeparate() throws Exception {
        JsonNode conditions = read("""
                {"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0001","0002"]},
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":"enableFlag","operator":"EQ","value":"Y"}
                ]}
                """);

        List<ExportJobInput.Item> items = this.validator.normalizeCreateConditions(List.of(DEF_040, DEF_050), conditions);

        assertThat(items).containsExactly(
                new ExportJobInput.Item(DEF_040, Map.of(
                        "taxCalcCommunityCode", List.of("0001", "0002"), "enableFlag", "Y")),
                new ExportJobInput.Item(DEF_050, Map.of(
                        "taxCalcCommunityCode", List.of("0001", "0002"))));
    }

    @Test
    void rejectsInvalidDedicatedConditionsAndSkipsUnsupportedCommonTargets() throws Exception {
        JsonNode cross = read("""
                {"fields":[{"defCode":"MERP_HTAX_SS_090","fieldCode":"enableFlag","operator":"EQ","value":"Y"}]}
                """);
        JsonNode duplicate = read("""
                {"fields":[
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":"enableFlag","operator":"EQ","value":"Y"},
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":"enableFlag","operator":"EQ","value":"N"}
                ]}
                """);
        JsonNode ownerless = read("""
                {"fields":[{"fieldCode":"enableFlag","operator":"EQ","value":"Y"}]}
                """);
        JsonNode common = read("""
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0001"]}]}
                """);

        assertThatThrownBy(() -> this.validator.normalizeCreateConditions(List.of(DEF_040, DEF_050), cross))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("belong to selected defCodes");
        assertThatThrownBy(() -> this.validator.normalizeCreateConditions(List.of(DEF_040, DEF_050), duplicate))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate export filter field");
        assertThatThrownBy(() -> this.validator.normalizeCreateConditions(List.of(DEF_040, DEF_050), ownerless))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("require defCode");
        assertThat(this.validator.normalizeCreateConditions(List.of(DEF_040, DEF_115), common)).containsExactly(
                new ExportJobInput.Item(DEF_040, Map.of("taxCalcCommunityCode", List.of("0001"))),
                new ExportJobInput.Item(DEF_115, Map.of()));
    }

    @Test
    void singleConfigurationThreeFieldEntriesRemainUnchanged() throws Exception {
        JsonNode conditions = read("""
                {"fields":[
                  {"fieldCode":"taxSystemType","operator":"EQ","value":"ITX"},
                  {"fieldCode":"enableFlag","operator":"EQ","value":"Y"}
                ]}
                """);

        Map<String, Object> values = this.validator.normalizeCreateConditions(DEF_040, conditions);

        assertThat(values).containsExactlyInAnyOrderEntriesOf(Map.of("taxSystemType", "ITX", "enableFlag", "Y"));
    }

    private JsonNode read(String json) throws Exception {
        return this.mapper.readTree(json);
    }

    private static DefinitionCatalog catalog() {
        return () -> List.of(
                new SlotDefinition(DEF_040, "税制配置", List.of(
                        new SlotField("taxRegimeCode", "税制编码", true, List.of()),
                        new SlotField("taxSystemType", "税务体系类型", false, List.of("ITX", "WHT")),
                        new SlotField("enableFlag", "有效标识", false, List.of("Y", "N")),
                        new SlotField("taxUnitCode", "计税单元编码", false, List.of()))),
                new SlotDefinition(DEF_050, "税种配置", List.of(
                        new SlotField("taxCategoryCode", "税种编码", true, List.of()),
                        new SlotField("taxCategoryType", "税种类型", false, List.of()),
                        new SlotField("enableFlag", "有效标识", false, List.of("Y", "N")),
                        new SlotField("taxUnitCode", "计税单元编码", false, List.of()))),
                new SlotDefinition(DEF_115, "值集配置", List.of(
                        new SlotField("valueSetCode", "值集编码", true, List.of()))));
    }
}
