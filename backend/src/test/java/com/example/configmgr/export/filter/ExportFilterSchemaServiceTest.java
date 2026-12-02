package com.example.configmgr.export.filter;

import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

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
}
