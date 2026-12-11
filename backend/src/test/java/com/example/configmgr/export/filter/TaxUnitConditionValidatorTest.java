package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TaxUnitConditionValidatorTest {

    @Test
    void validatesEnabledCodesAsBatchAndNormalizesToUniqueInCondition() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor("MERP_HTAX_SS_040")).thenReturn(List.of(new ExportFilterDefinition(
                TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.executionQueryKey("MERP_HTAX_SS_040", TaxUnitCatalog.COMMON_FIELD_CODE))
                .thenReturn(ExportFilterQueryMapper.TAX_UNIT_ROW_FIELD);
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
}
