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
 * 已确认导出输入的筛选摘要：按 §3.10 四态输出；全部有效直接输出条件本身，部分有效且存在实际非法值/
 * 被丢弃输入时追加既有后缀；未知字段/定义或空 defCode 不得冒充非法，仅未知或无有效条件且无实际非法输入
 * 时输出“暂未确定”；全部实际非法输出固定无效句；不用 String.valueOf 伪造 Map/嵌套/空白值。
 */
class ToolPreflightServiceAppliedSummaryTest {

    private static final String NOT_DETERMINED = "暂未确定";

    private static final String NO_VALID_FILTERS = "未识别到有效的筛选条件";

    private static final String PARTIAL_SUFFIX = "；部分条件不合法，未予采纳";

    private static final String DEF = "MERP_HTAX_SS_140";

    @Test
    void appliedSummaryRendersFieldOperatorAndValueOrNotDetermined() {
        ToolPreflightService service = service();

        ExportJobInput filtered = input(Map.of("taxCalcCommunityCode", List.of("0001")));
        assertThat(service.exportAppliedConditionSummary(filtered)).isEqualTo("计税单元：0001");

        ExportJobInput empty = input(Map.of());
        assertThat(service.exportAppliedConditionSummary(empty)).isEqualTo(NOT_DETERMINED);
    }

    @Test
    void nullInputOrEmptyItemsAreNotDetermined() {
        ToolPreflightService service = service();

        assertThat(service.exportAppliedConditionSummary(null)).isEqualTo(NOT_DETERMINED);
        assertThat(service.exportAppliedConditionSummary(
                new ExportJobInput(7L, List.of(), 1L, "sha256:x"))).isEqualTo(NOT_DETERMINED);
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
    void unknownOnlyConditionIsNotDetermined() {
        ToolPreflightService service = service();

        ExportJobInput unknownOnly = input(Map.of("unknownField", "x"));
        assertThat(service.exportAppliedConditionSummary(unknownOnly)).isEqualTo(NOT_DETERMINED);
    }

    @Test
    void blankDefCodeOnlyIsNotDetermined() {
        ToolPreflightService service = service();

        ExportJobInput unknownItemOnly = new ExportJobInput(7L, List.of(
                new ExportJobInput.Item("", Map.of("unknownField", "x"))), 1L, "sha256:x");
        assertThat(service.exportAppliedConditionSummary(unknownItemOnly)).isEqualTo(NOT_DETERMINED);
    }

    @Test
    void validConditionMixedWithInvalidValueAppendsPartialSuffix() {
        ToolPreflightService service = service();

        ExportJobInput mixed = new ExportJobInput(7L, List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0001"))),
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", Map.of("code", "0001")))),
                1L, "sha256:x");
        assertThat(service.exportAppliedConditionSummary(mixed))
                .isEqualTo("计税单元：0001" + PARTIAL_SUFFIX);
    }

    @Test
    void validConditionWithUnknownAndInvalidKeepsClauseAndPartialSuffix() {
        ToolPreflightService service = service();

        ExportJobInput mixed = new ExportJobInput(7L, List.of(
                new ExportJobInput.Item(DEF, Map.of(
                        "taxCalcCommunityCode", List.of("0001"),
                        "unknownField", "x")),
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", Map.of("code", "0001"))),
                new ExportJobInput.Item("", Map.of("unknownField", "x"))), 1L, "sha256:x");
        assertThat(service.exportAppliedConditionSummary(mixed))
                .isEqualTo("计税单元：0001" + PARTIAL_SUFFIX);
    }

    @Test
    void mapNestedOrBlankValuesAreAllInvalid() {
        ToolPreflightService service = service();

        assertThat(service.exportAppliedConditionSummary(
                input(Map.of("taxCalcCommunityCode", Map.of("code", "0001"))))).isEqualTo(NO_VALID_FILTERS);
        assertThat(service.exportAppliedConditionSummary(
                input(Map.of("taxCalcCommunityCode", List.of(List.of("0001")))))).isEqualTo(NO_VALID_FILTERS);
        assertThat(service.exportAppliedConditionSummary(
                input(Map.of("taxCalcCommunityCode", "")))).isEqualTo(NO_VALID_FILTERS);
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
