package com.example.configmgr.export.filter;

import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.data.service.QueryCondition;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExportFilterSchemaServiceTest {

    @Test
    void declaresOnlySupportedAndCommonFilters() {
        DefinitionCatalog catalog = () -> List.of(
                new SlotDefinition("MERP_HTAX_SS_040", "税制配置", List.of(
                        new SlotField("taxRegimeCode", "税制编码", true, List.of()),
                        new SlotField("taxRegimeName", "税制名称", false, List.of()),
                        new SlotField("taxSystemType", "税务体系类型", false, List.of("ITX", "WHT")),
                        new SlotField("enableFlag", "有效标识", false, List.of("Y", "N")),
                        new SlotField("taxZoneClass", "税区分类", false, List.of("Admin Division", "Tax Zone")))),
                new SlotDefinition("MERP_HTAX_SS_050", "税种配置", List.of(
                        new SlotField("taxCategoryCode", "税种编码", true, List.of()),
                        new SlotField("taxCategoryName", "税种名称", false, List.of()),
                        new SlotField("taxCategoryType", "税种类型", false, List.of()),
                        new SlotField("enableFlag", "有效标识", false, List.of("Y", "N")),
                        new SlotField("taxCurrencyCode", "税币", false, List.of()))),
                new SlotDefinition("MERP_HTAX_SS_090", "税码配置", List.of(
                        new SlotField("taxRateCode", "税码编码", true, List.of()),
                        new SlotField("taxRateCodeName", "税码名称", false, List.of()),
                        new SlotField("enableFlag", "有效标识", false, List.of("Y", "N")),
                        new SlotField("taxRateType", "税率类型", false, List.of("Percentage")))),
                new SlotDefinition("MERP_HTAX_SS_110", "计税公式配置", List.of(
                        new SlotField("taxFormulaCode", "计税公式编码", true, List.of()),
                        new SlotField("taxFormulaName", "计税公式名称", false, List.of()))));
        ExportFilterSchemaService service = new ExportFilterSchemaService(catalog);
        ExportFilterDefinition common = new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
                ExportFilterControl.MULTI_SELECT, null, false);

        assertThat(service.commonFilters()).containsExactly(common);
        assertThat(service.schemaFor("MERP_HTAX_SS_040")).containsExactly(
                new ExportFilterDefinition("taxRegimeCode", "税制编码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("taxRegimeName", "税制名称", ExportFilterControl.FUZZY_TEXT, null, false),
                new ExportFilterDefinition("taxSystemType", "税务体系类型", ExportFilterControl.SINGLE_SELECT,
                        "static:MERP_HTAX_SS_040.taxSystemType", false),
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.SINGLE_SELECT,
                        "static:MERP_HTAX_SS_040.enableFlag", false), common);
        assertThat(service.schemaFor("MERP_HTAX_SS_050")).containsExactly(
                new ExportFilterDefinition("taxCategoryCode", "税种编码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("taxCategoryName", "税种名称", ExportFilterControl.FUZZY_TEXT, null, false),
                new ExportFilterDefinition("taxCategoryType", "税种类型", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.SINGLE_SELECT,
                        "static:MERP_HTAX_SS_050.enableFlag", false), common);
        assertThat(service.schemaFor("MERP_HTAX_SS_090")).containsExactly(
                new ExportFilterDefinition("taxRateCode", "税码编码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("taxRateCodeName", "税码名称", ExportFilterControl.FUZZY_TEXT, null, false),
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.SINGLE_SELECT,
                        "static:MERP_HTAX_SS_090.enableFlag", false), common);
        assertThat(service.schemaFor("MERP_HTAX_SS_110")).containsExactly(common);
        assertThat(service.schemaFor("UNKNOWN")).isEmpty();
        assertThat(service.schemaFor("CURRENCY")).isEmpty();
        assertThat(service.schemaFor("DOC_TYPE")).isEmpty();
        assertThat(service.schemaFor("TAX_RATE")).isEmpty();
        assertThat(service.schemaFor("APPROVE_ROLE")).isEmpty();
        assertThat(service.defaultDefCodes()).isEmpty();
        assertThat(service.commonFilters()).noneMatch(field -> field.key().equals("name")
                || field.key().equals("territoryCode"));
    }

    @Test
    void queryMapperHandlesNullRowFieldsAndCopiesScopeKeys() {
        QueryCondition.FieldCondition condition = new QueryCondition.FieldCondition();
        condition.setFieldCode("taxCalcCommunityCode");
        condition.setOperator("IN");
        condition.setValue(List.of("A"));
        QueryCondition source = new QueryCondition();
        source.setFields(new ArrayList<>(List.of(condition)));
        source.setScopeKeys(new ArrayList<>(List.of("scope-a")));
        ConfigDefinition definition = new ConfigDefinition();
        ConfigField field = new ConfigField();
        field.setCode("taxUnitCode");
        definition.setFields(new ArrayList<>(List.of(field)));

        QueryCondition mapped = ExportFilterQueryMapper.forDefinition(definition, source);

        assertThat(mapped.getFields().getFirst().getFieldCode()).isEqualTo("taxUnitCode");
        assertThat(mapped.getScopeKeys()).containsExactly("scope-a").isNotSameAs(source.getScopeKeys());
        source.getScopeKeys().add("scope-b");
        assertThat(mapped.getScopeKeys()).containsExactly("scope-a");
        assertThat(ExportFilterQueryMapper.queryKey(null, "taxCalcCommunityCode")).isNull();
        assertThat(ExportFilterQueryMapper.queryKey(null, "code")).isEqualTo("code");
        assertThatThrownBy(() -> ExportFilterQueryMapper.forDefinition(null, source))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void filterTableValidationRejectsMissingDuplicateAndOrphanReferences() {
        Map<String, ExportFilterDefinition> definitions = new LinkedHashMap<>();
        definitions.put("a", new ExportFilterDefinition("a", "A", ExportFilterControl.EXACT_TEXT, null, false));
        definitions.put("b", new ExportFilterDefinition("b", "B", ExportFilterControl.EXACT_TEXT, null, false));
        Map<String, List<String>> valid = new LinkedHashMap<>();
        valid.put("CONFIG_A", List.of("a"));
        valid.put("CONFIG_B", List.of("b"));
        assertThatCode(() -> ExportFilterSchemaService.validateFilterTables(definitions, valid))
                .doesNotThrowAnyException();

        Map<String, List<String>> missing = new LinkedHashMap<>();
        missing.put("CONFIG_A", List.of("missing"));
        assertThatThrownBy(() -> ExportFilterSchemaService.validateFilterTables(definitions, missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing");

        Map<String, ExportFilterDefinition> duplicateDefinitions = new LinkedHashMap<>();
        duplicateDefinitions.put("a", definitions.get("a"));
        Map<String, List<String>> duplicate = new LinkedHashMap<>();
        duplicate.put("CONFIG_A", List.of("a"));
        duplicate.put("CONFIG_B", List.of("a"));
        assertThatThrownBy(() -> ExportFilterSchemaService.validateFilterTables(duplicateDefinitions, duplicate))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("more than once");

        Map<String, List<String>> orphan = new LinkedHashMap<>();
        orphan.put("CONFIG_A", List.of("a"));
        assertThatThrownBy(() -> ExportFilterSchemaService.validateFilterTables(definitions, orphan))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not referenced")
                .hasMessageContaining("b");
    }
}
