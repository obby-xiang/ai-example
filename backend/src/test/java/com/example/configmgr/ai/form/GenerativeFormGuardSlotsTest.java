package com.example.configmgr.ai.form;

import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GenerativeFormGuardSlotsTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final GenerativeFormGuard guard = new GenerativeFormGuard();

    @Test
    void selectDefinitionsFormIsRejectedWhenDefCodesKnown() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                form("SELECT_DEFINITIONS", "defs"), context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
        assertThat(verdict.render()).contains("CURRENCY").contains("宿主选择卡").contains("未向前端下发表单");
    }

    @Test
    void unavailableSlotsFailSelectionCollectionClosed() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                form("SELECT_DEFINITIONS", "defs"), context(Map.of("taskType", "EXPORT", "unavailable", true)));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.render()).contains("暂不可用");
    }

    @Test
    void unknownSlotsLetTheFormThrough() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                form("SELECT_DEFINITIONS", "defs"), AiContext.empty());

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void emptyRequiredMultiSelectSelectionIsRejected() {
        String arguments = "{\"form\":{\"scenario\":\"CLARIFY\",\"purpose\":\"SELECT_DEFINITIONS\","
                + "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
                + "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"}]}]}}";

        FrontendToolGuard.Verdict verdict = this.guard.inspectResult(arguments, "{\"defCodes\":[]}");

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.render()).contains("必填");
    }

    @Test
    void generalClarifyIsNeverBlockedByKnownSlots() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                form("GENERAL_CLARIFY", "note"), context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void missingPurposeDefaultsToGeneralClarifyAndIsAllowed() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                form(null, "note"), context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void invalidSchemaIsRejectedBeforeSlotRules() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}", context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
    }

    @Test
    void missingPurposeIsGeneralClarifyEvenWithDefinitionsSource() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                definitionSelectionForm(null), context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void missingPurposeWithDefinitionsSourceStillAllowsUnknownDefinitions() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                definitionSelectionForm(null), AiContext.empty());

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void explicitGeneralClarifyIsNotOverriddenByShape() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                definitionSelectionForm("GENERAL_CLARIFY"),
                AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, Map.of()));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void filterScenarioWithoutPurposeIsGeneralClarify() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                filterForm(), context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void titleAndLabelAloneDoNotInferPurpose() {
        String form = "{\"form\":{\"scenario\":\"CLARIFY\",\"title\":\"选择配置项\",\"fields\":["
                + "{\"key\":\"defs\",\"label\":\"配置项\",\"type\":\"text\"}]}}";
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                form, context(List.of("CURRENCY")));

        assertThat(verdict.accepted()).isTrue();
    }

    private static AiContext context(List<String> defCodes) {
        TaskSlots slots = new TaskSlots(null, defCodes);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
        return AiContext.of("tasks", null, null, 42L, extra);
    }

    private static AiContext context(Map<String, Object> slots) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, slots);
        return AiContext.of("tasks", null, null, 42L, extra);
    }

    private String form(String purpose, String fieldKey) {
        String purposeField = purpose == null ? "" : "\"purpose\":\"" + purpose + "\",";
        return "{\"form\":{" + purposeField + "\"scenario\":\"CLARIFY\",\"fields\":["
                + "{\"key\":\"" + fieldKey + "\",\"label\":\"值\",\"type\":\"text\"}]}}";
    }

    private static String definitionSelectionForm(String purpose) {
        String purposeField = purpose == null ? "" : "\"purpose\":\"" + purpose + "\",";
        return "{\"form\":{" + purposeField + "\"scenario\":\"CLARIFY\",\"fields\":["
                + "{\"key\":\"level\",\"label\":\"层级\",\"type\":\"enum\",\"required\":true,"
                + "\"options\":[{\"value\":\"GLOBAL\",\"label\":\"全局\"},{\"value\":\"PROJECT\",\"label\":\"项目\"}]},"
                + "{\"key\":\"defs\",\"label\":\"配置项\",\"type\":\"multi_select\","
                + "\"optionsFrom\":{\"dependsOn\":\"level\",\"sourceId\":\"definitions\"}}]}}";
    }

    private static String filterForm() {
        return "{\"form\":{\"scenario\":\"FILTER\",\"fields\":["
                + "{\"key\":\"value\",\"label\":\"值\",\"type\":\"text\"}]}}";
    }

}
