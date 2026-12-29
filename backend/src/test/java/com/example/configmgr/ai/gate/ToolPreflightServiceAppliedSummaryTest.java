package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 冻结 fields 的筛选摘要：唯一事实是冻结 fields 与持久化 dropped；四态逐字固定。
 */
class ToolPreflightServiceAppliedSummaryTest {

    private static final String NOT_DETERMINED = "暂未确定";

    private static final String NO_FILTERS = "不筛选（全部数据）";

    private static final String ALL_DROPPED = "未识别到有效的筛选条件；本次未应用筛选（全部数据）";

    private static final String PARTIAL_SUFFIX = "；部分条件不合法，未予采纳";

    private static final String DEF = "MERP_HTAX_SS_140";

    private static final String DEF_B = "MERP_HTAX_SS_030";

    @Test
    void fourStatesMatchFrozenFieldsAndDropped() {
        ToolPreflightService service = service();
        ExportJobInput empty = input(fields());
        ExportJobInput filtered = input(fields(field("taxCalcCommunityCode", "IN", List.of("0031"))));

        assertThat(service.exportAppliedConditionSummary(empty, false)).isEqualTo(NO_FILTERS);
        assertThat(service.exportAppliedConditionSummary(empty, true)).isEqualTo(ALL_DROPPED);
        assertThat(service.exportAppliedConditionSummary(filtered, false)).isEqualTo("计税单元：0031");
        assertThat(service.exportAppliedConditionSummary(filtered, true))
                .isEqualTo("计税单元：0031" + PARTIAL_SUFFIX);
    }

    @Test
    void nullInputOrEmptyItemsAreNotDetermined() {
        ToolPreflightService service = service();

        assertThat(service.exportAppliedConditionSummary(null, false)).isEqualTo(NOT_DETERMINED);
        assertThat(service.exportAppliedConditionSummary(
                new ExportJobInput(7L, List.of(), 1L, "sha256:x"), true)).isEqualTo(NOT_DETERMINED);
    }

    @Test
    void commonConditionRendersOnceWithoutDefCodeAcrossItems() {
        ToolPreflightService service = service();
        ExportJobInput confirmed = input(
                new ExportJobInput.Item(DEF, fields(field("taxCalcCommunityCode", "IN", List.of("0031")))),
                new ExportJobInput.Item(DEF_B, fields(field("taxCalcCommunityCode", "IN", List.of("0031")))));

        assertThat(service.exportAppliedConditionSummary(confirmed, false))
                .isEqualTo("计税单元：0031")
                .containsOnlyOnce("计税单元");
    }

    @Test
    void dedicatedConditionsRenderPerItemWithDefCodeWhileCommonRendersOnce() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.commonFilters()).thenReturn(List.of(
                new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                        ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.schemaFor(any(), eq(DEF))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码A", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                        ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.schemaFor(any(), eq(DEF_B))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码B", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                        ExportFilterControl.MULTI_SELECT, null, false)));
        ToolPreflightService service = service(schemaService);
        Map<String, Object> first = fields(
                field("taxCalcCommunityCode", "IN", List.of("0031")),
                field("code", "EQ", "A1"));
        Map<String, Object> second = fields(
                field("taxCalcCommunityCode", "IN", List.of("0031")),
                field("code", "EQ", "B1"));

        ExportJobInput confirmed = input(
                new ExportJobInput.Item(DEF, first),
                new ExportJobInput.Item(DEF_B, second));

        assertThat(service.exportAppliedConditionSummary(confirmed, false))
                .isEqualTo("计税单元：0031；编码A：A1；编码B：B1")
                .containsOnlyOnce("计税单元");
    }

    @Test
    void multiValueAndOrderedValuesRenderInFrozenOrder() {
        ToolPreflightService service = service();
        ExportJobInput multi = input(fields(
                field("taxCalcCommunityCode", "IN", List.of("0001", "0002"))));

        assertThat(service.exportAppliedConditionSummary(multi, false)).isEqualTo("计税单元：0001、0002");
    }

    @Test
    void malformedFrozenFieldsFailClosedInsteadOfBeingSkipped() {
        ToolPreflightService service = service();

        ExportJobInput legacyFlat = new ExportJobInput(7L, List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0031")))), 1L, "sha256:x");
        assertThatThrownBy(() -> service.exportAppliedConditionSummary(legacyFlat, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ToolPreflightService service() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        ExportFilterDefinition common = new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
                ExportFilterControl.MULTI_SELECT, null, false);
        for (String defCode : List.of(DEF, DEF_B, "MERP_HTAX_SS_020", "MERP_HTAX_SS_021")) {
            when(schemaService.schemaFor(any(), eq(defCode))).thenReturn(List.of(common));
        }
        when(schemaService.commonFilters()).thenReturn(List.of(common));
        return service(schemaService);
    }

    private static ToolPreflightService service(ExportFilterSchemaService schemaService) {
        ToolPreflightService service = ToolPreflightServiceTestFactory.create(null, null);
        service.setExportFilterSchemaService(schemaService);
        return service;
    }

    private static ExportJobInput input(Map<String, Object> conditions) {
        return new ExportJobInput(7L, List.of(new ExportJobInput.Item(DEF, conditions)), 1L, "sha256:x");
    }

    private static ExportJobInput input(ExportJobInput.Item... items) {
        return new ExportJobInput(7L, List.of(items), 1L, "sha256:x");
    }

    private static Map<String, Object> fields(Map<String, Object>... values) {
        if (values.length == 0) {
            return Map.of();
        }
        return Map.of("fields", List.of(values));
    }

    private static Map<String, Object> field(String fieldCode, String operator, Object value) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("fieldCode", fieldCode);
        field.put("operator", operator);
        field.put("value", value);
        return field;
    }
}
