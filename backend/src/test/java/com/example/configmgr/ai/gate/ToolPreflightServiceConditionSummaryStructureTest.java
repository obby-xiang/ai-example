package com.example.configmgr.ai.gate;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * createConditionSummary 的结构化状态契约：recognizedFilterSummary 必须返回明确记录而不是靠本地化
 * 文本与 notDetermined 比较；四态/IMPORT/中英文与未知项不掩盖有效项保持不变。
 */
class ToolPreflightServiceConditionSummaryStructureTest {

    private static final String DEF = "MERP_HTAX_SS_140";

    private static final String VALID_FIELDS = "[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
            + "\"value\":[\"0021\"]}]";

    private static final String TWO_VALID_FIELDS = "[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
            + "\"value\":[\"0021\"]},{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
            + "\"value\":[\"0022\"]}]";

    private static final String INVALID_FIELDS = "[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
            + "\"value\":{\"bad\":\"x\"}}]";

    private static final String UNKNOWN_FIELDS = "[{\"fieldCode\":\"unknownField\",\"operator\":\"IN\","
            + "\"value\":[\"0021\"]}]";

    private static final String KNOWN_AND_UNKNOWN_FIELDS = "[{\"fieldCode\":\"unknownField\",\"operator\":\"IN\","
            + "\"value\":[\"0021\"]},{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
            + "\"value\":[\"0021\"]}]";

    @Test
    void recognizedFilterSummaryReturnsStructuredRecordWithHasRecognizedClause() throws Exception {
        Method method = Arrays.stream(ToolPreflightService.class.getDeclaredMethods())
                .filter(candidate -> "recognizedFilterSummary".equals(candidate.getName()))
                .findFirst()
                .orElseThrow();

        assertThat(method.getReturnType()).isNotEqualTo(String.class);
        assertThat(method.getReturnType().isRecord()).isTrue();
        assertThat(Arrays.stream(method.getReturnType().getRecordComponents()).map(RecordComponent::getName))
                .contains("hasRecognizedClause", "text");
    }

    @Test
    void chineseFourStatesImportAndKnownPlusUnknownRemainUnchanged() {
        ToolPreflightService service = service();

        assertThat(summary(service, "EXPORT", VALID_FIELDS, false))
                .isEqualTo("计税单元A：0021");
        assertThat(summary(service, "EXPORT", TWO_VALID_FIELDS, false))
                .isEqualTo("计税单元A：0021；计税单元A：0022");
        assertThat(summary(service, "EXPORT", VALID_FIELDS, true))
                .isEqualTo("计税单元A：0021；部分条件不合法，未予采纳");
        assertThat(summary(service, "EXPORT", INVALID_FIELDS, true))
                .isEqualTo("未识别到有效的筛选条件");
        assertThat(summary(service, "EXPORT", UNKNOWN_FIELDS, false))
                .isEqualTo("暂未确定");
        assertThat(summary(service, "EXPORT", KNOWN_AND_UNKNOWN_FIELDS, false))
                .isEqualTo("计税单元A：0021");
        assertThat(summary(service, "IMPORT", VALID_FIELDS, true)).isNull();
    }

    @Test
    void englishFourStatesImportAndKnownPlusUnknownRemainUnchanged() {
        ToolPreflightService service = service();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
                new TenantUser(1L, 101L), RequestContext.EN)) {
            assertThat(summary(service, "EXPORT", VALID_FIELDS, false))
                    .isEqualTo("计税单元A: 0021");
            assertThat(summary(service, "EXPORT", VALID_FIELDS, true))
                    .isEqualTo("计税单元A: 0021; some conditions were invalid and were not applied");
            assertThat(summary(service, "EXPORT", INVALID_FIELDS, true))
                    .isEqualTo("No valid filters recognized");
            assertThat(summary(service, "EXPORT", UNKNOWN_FIELDS, false))
                    .isEqualTo("Not determined");
            assertThat(summary(service, "EXPORT", KNOWN_AND_UNKNOWN_FIELDS, false))
                    .isEqualTo("计税单元A: 0021");
            assertThat(summary(service, "IMPORT", VALID_FIELDS, true)).isNull();
        }
    }

    private static String summary(ToolPreflightService service, String type, String fields,
                                  boolean hasDroppedConditions) {
        String arguments = "{\"taskType\":\"" + type + "\",\"defCodes\":[\"" + DEF
                + "\"],\"conditions\":{\"fields\":" + fields + "}}";
        return service.inspect("create_task", arguments, AiContext.empty(),
                        ToolPreflightService.ExportStepPolicy.EXPORT_ONLY, service.newSchemaSnapshotContext(),
                        hasDroppedConditions)
                .conditionSummary();
    }

    private static ToolPreflightService service() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(DEF);
        when(definitions.findAll()).thenReturn(List.of(definition));
        ToolPreflightService service = new ToolPreflightService(mock(JobService.class),
                mock(TaskFileRepository.class), definitions);
        ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
        service.setExportFilterSchemaService(schemas);
        when(schemas.displayNameFor(any(), eq(DEF))).thenReturn("税则配置");
        when(schemas.schemaFor(any(), eq(DEF))).thenReturn(List.of(new ExportFilterDefinition(
                "taxCalcCommunityCode", "计税单元A", ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemas.commonFilters()).thenReturn(List.of(new ExportFilterDefinition(
                TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
        return service;
    }
}
