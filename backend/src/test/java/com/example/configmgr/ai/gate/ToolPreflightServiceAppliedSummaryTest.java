package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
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

    private static final String DEF_B = "MERP_HTAX_SS_030";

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

    @Test
    void confirmedCommonValueRendersOnceAcrossMultipleTaxUnitItemsWithoutOldValue() {
        ToolPreflightService service = service();

        ExportJobInput confirmed = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item(DEF_B, Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item("MERP_HTAX_SS_020", Map.of("taxCalcCommunityCode", List.of("0031")))));

        assertThat(service.exportAppliedConditionSummary(confirmed))
                .isEqualTo("计税单元：0031")
                .doesNotContain("0021")
                .containsOnlyOnce("计税单元");
    }

    @Test
    void confirmedExportArgumentsReplaceInitialCommonValueBeforeSummary() {
        ToolPreflightService service = service();
        String initialArguments = "{\"taskId\":\"7\",\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\","
                + "\"conditions\":{\"taxCalcCommunityCode\":[\"0021\"]}}],"
                + "\"revision\":\"1\",\"fingerprint\":\"sha256:initial\"}";
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item(DEF_B, Map.of("taxCalcCommunityCode", List.of("0031")))), 2L);

        String confirmedArguments = ToolPreflightService.confirmedExportArguments(initialArguments, confirmed);
        ExportJobInput finalInput = ToolPreflightService.readExportInput(confirmedArguments);

        assertThat(finalInput.items()).hasSize(2);
        assertThat(service.exportAppliedConditionSummary(finalInput))
                .isEqualTo("计税单元：0031")
                .doesNotContain("0021")
                .containsOnlyOnce("计税单元");
    }

    @Test
    void differentCommonValuesArePreservedInEncounterOrderWhileExactDuplicatesAreRemoved() {
        ToolPreflightService service = service();

        ExportJobInput mixed = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item(DEF_B, Map.of("taxCalcCommunityCode", List.of("0041"))),
                new ExportJobInput.Item("MERP_HTAX_SS_020", Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item("MERP_HTAX_SS_021",
                        Map.of("taxCalcCommunityCode", List.of("0031", "0041")))));

        assertThat(service.exportAppliedConditionSummary(mixed))
                .isEqualTo("计税单元：0031；计税单元：0041；计税单元：0031、0041");
    }

    @Test
    void dedicatedConditionsRenderPerItemWithDefCodeWhileCommonRendersOnce() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.commonFilters()).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
                        ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.schemaFor(DEF)).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码A", ExportFilterControl.EXACT_TEXT, null, false)));
        when(schemaService.schemaFor(DEF_B)).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码B", ExportFilterControl.EXACT_TEXT, null, false)));
        ToolPreflightService service = service(schemaService);
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("taxCalcCommunityCode", List.of("0031"));
        first.put("code", "A1");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("taxCalcCommunityCode", List.of("0031"));
        second.put("code", "B1");

        ExportJobInput confirmed = inputItems(List.of(
                new ExportJobInput.Item(DEF, first),
                new ExportJobInput.Item(DEF_B, second)));

        assertThat(service.exportAppliedConditionSummary(confirmed))
                .isEqualTo("计税单元：0031；编码A：A1；编码B：B1")
                .containsOnlyOnce("计税单元");
    }

    @Test
    void clearedCommonConditionDoesNotFallBackToOldValue() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.commonFilters()).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
                        ExportFilterControl.MULTI_SELECT, null, false)));
        when(schemaService.schemaFor(DEF)).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码A", ExportFilterControl.EXACT_TEXT, null, false)));
        when(schemaService.schemaFor(DEF_B)).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码B", ExportFilterControl.EXACT_TEXT, null, false)));
        ToolPreflightService service = service(schemaService);

        ExportJobInput dedicatedOnly = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of("code", "A1")),
                new ExportJobInput.Item(DEF_B, Map.of("code", "B1"))));
        assertThat(service.exportAppliedConditionSummary(dedicatedOnly))
                .isEqualTo("编码A：A1；编码B：B1")
                .doesNotContain("计税单元", "0021");

        ExportJobInput cleared = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of()),
                new ExportJobInput.Item(DEF_B, Map.of())));
        assertThat(service.exportAppliedConditionSummary(cleared))
                .isEqualTo(NOT_DETERMINED)
                .doesNotContain("0021", "计税单元");
    }

    @Test
    void invalidCommonValuesStillDropWithSingleSuffixAndAllInvalidStaysFixedText() {
        ToolPreflightService service = service();

        ExportJobInput partial = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item(DEF_B, Map.of("taxCalcCommunityCode", List.of("0031"))),
                new ExportJobInput.Item("MERP_HTAX_SS_020",
                        Map.of("taxCalcCommunityCode", Map.of("code", "0031"))),
                new ExportJobInput.Item("MERP_HTAX_SS_021",
                        Map.of("taxCalcCommunityCode", List.of("0031")))));
        assertThat(service.exportAppliedConditionSummary(partial))
                .isEqualTo("计税单元：0031" + PARTIAL_SUFFIX)
                .containsOnlyOnce("计税单元")
                .containsOnlyOnce("部分条件不合法");

        ExportJobInput allInvalid = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of("taxCalcCommunityCode", Map.of("code", "0031"))),
                new ExportJobInput.Item(DEF_B, Map.of("taxCalcCommunityCode", ""))));
        assertThat(service.exportAppliedConditionSummary(allInvalid)).isEqualTo(NO_VALID_FILTERS);
    }

    @Test
    void unknownDedicatedFieldStillSkippedWithoutSuffixWhileCommonRendersOnce() {
        ToolPreflightService service = service();

        ExportJobInput mixed = inputItems(List.of(
                new ExportJobInput.Item(DEF, Map.of(
                        "taxCalcCommunityCode", List.of("0031"),
                        "unknownField", "x")),
                new ExportJobInput.Item(DEF_B, Map.of("taxCalcCommunityCode", List.of("0031")))));

        assertThat(service.exportAppliedConditionSummary(mixed)).isEqualTo("计税单元：0031");
    }

    private static ToolPreflightService service() {
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        ExportFilterDefinition common = new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
                ExportFilterControl.MULTI_SELECT, null, false);
        for (String defCode : List.of(DEF, DEF_B, "MERP_HTAX_SS_020", "MERP_HTAX_SS_021")) {
            when(schemaService.schemaFor(defCode)).thenReturn(List.of(common));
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

    private static ExportJobInput inputItems(List<ExportJobInput.Item> items) {
        return new ExportJobInput(7L, items, 1L, "sha256:x");
    }
}
