package com.example.configmgr.ai.gate;

import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaxUnitModelPayloadTest {

    @Test
    void modelSchemaContainsOnlyTaxUnitMetadataAndNeverTheFullOptions() {
        ToolPreflightService service = ToolPreflightServiceTestFactory.create(mock(JobService.class), mock(TaskFileRepository.class),
                mock(ConfigStagingRowRepository.class));
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        service.setExportFilterOptionService(optionService);
        List<Map<String, String>> fullOptions = new TaxUnitCatalog().enabledUnits().stream()
                .map(unit -> Map.of("value", unit.taxCalcCommunityCode(), "label", unit.taxCalcCommunityName()))
                .toList();
        when(optionService.options("tax-units")).thenReturn(fullOptions);
        when(optionService.options("static:MERP_HTAX_SS_040.enableFlag"))
                .thenReturn(List.of(Map.of("value", "Y", "label", "Y"), Map.of("value", "N", "label", "N")));
        List<ExportFilterDefinition> definitions = List.of(
                new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                        ExportFilterControl.MULTI_SELECT, "tax-units", false),
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.SINGLE_SELECT,
                        "static:MERP_HTAX_SS_040.enableFlag", false));

        List<Map<String, Object>> fields = ReflectionTestUtils.invokeMethod(service, "exportFields", definitions);

        assertThat(fields).hasSize(2);
        assertThat(fields.getFirst()).containsOnlyKeys("key", "label", "control", "required");
        assertThat(fields.getFirst().toString()).doesNotContain("TU0001", "Synthetic Tax Unit", "示例计税单元");
        assertThat(fields.get(1).get("options")).asList().hasSize(2);
        verify(optionService, never()).options("tax-units");
    }
}
