package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 已确认导出输入的筛选摘要：只有明确有效空条件才是“不筛选”；可解析条件逐项输出，
 * 不可解析项跳过且不掩盖其他有效项；全部不可解析时仍退回确认卡提示，不用 String.valueOf
 * 伪造 Map/嵌套/空白值。
 */
class ToolPreflightServiceAppliedSummaryTest {

    private static final String HINT = "在确认卡中核对筛选条件";

    private static final String DEF = "MERP_HTAX_SS_140";

    @Test
    void appliedSummaryRendersFieldOperatorAndValueOrExplicitNoFilter() {
        ToolPreflightService service = service();

        ExportJobInput filtered = input(Map.of("taxCalcCommunityCode", List.of("0001")));
        assertThat(service.exportAppliedConditionSummary(filtered)).isEqualTo("计税单元：0001");

        ExportJobInput empty = input(Map.of());
        assertThat(service.exportAppliedConditionSummary(empty)).isEqualTo("不筛选（全部数据）");
    }

    @Test
    void nullInputOrEmptyItemsFallBackToConfirmationCard() {
        ToolPreflightService service = service();

        assertThat(service.exportAppliedConditionSummary(null)).isEqualTo(HINT);
        assertThat(service.exportAppliedConditionSummary(
                new ExportJobInput(7L, List.of(), 1L, "sha256:x"))).isEqualTo(HINT);
    }

    @Test
    void partiallyUnparseableConditionKeepsKnownClauses() {
        ToolPreflightService service = service();

        ExportJobInput mixed = input(Map.of(
                "taxCalcCommunityCode", List.of("0001"),
                "unknownField", "x"));
        assertThat(service.exportAppliedConditionSummary(mixed)).isEqualTo("计税单元：0001");
    }

    @Test
    void partiallyUnparseableItemDoesNotHideOtherItems() {
        ToolPreflightService service = service();

        ExportJobInput mixedItems = new ExportJobInput(7L, List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0001"))),
                new ExportJobInput.Item("", Map.of("unknownField", "x"))), 1L, "sha256:x");
        assertThat(service.exportAppliedConditionSummary(mixedItems)).isEqualTo("计税单元：0001");
    }

    @Test
    void mapNestedOrBlankValuesFallBackToConfirmationCard() {
        ToolPreflightService service = service();

        assertThat(service.exportAppliedConditionSummary(
                input(Map.of("taxCalcCommunityCode", Map.of("code", "0001"))))).isEqualTo(HINT);
        assertThat(service.exportAppliedConditionSummary(
                input(Map.of("taxCalcCommunityCode", List.of(List.of("0001")))))).isEqualTo(HINT);
        assertThat(service.exportAppliedConditionSummary(
                input(Map.of("taxCalcCommunityCode", "")))).isEqualTo(HINT);
    }

    @Test
    void multiValueConditionRendersInOperatorAndValues() {
        ToolPreflightService service = service();

        ExportJobInput multi = input(Map.of("taxCalcCommunityCode", List.of("0001", "0002")));
        assertThat(service.exportAppliedConditionSummary(multi)).isEqualTo("计税单元：0001、0002");
    }

    private static ToolPreflightService service() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(DEF)).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
        ToolPreflightService service = ToolPreflightServiceTestFactory.create(null, null);
        service.setExportFilterSchemaService(schemaService);
        return service;
    }

    private static ExportJobInput input(Map<String, Object> conditions) {
        return new ExportJobInput(7L, List.of(new ExportJobInput.Item(DEF, conditions)), 1L, "sha256:x");
    }
}
