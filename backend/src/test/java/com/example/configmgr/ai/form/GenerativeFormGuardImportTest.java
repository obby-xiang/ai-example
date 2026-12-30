package com.example.configmgr.ai.form;

import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GenerativeFormGuardImportTest {

    private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of(
            new SlotDefinition("A", "配置A", List.of()),
            new SlotDefinition("B", "配置B", List.of())));

    @Test
    void malformedArgumentsAndResultJsonFailClosedWithSameCodes() {
        GenerativeFormGuard.Verdict badArguments = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                "{bad", context("import", "IMPORT", "UPLOAD", true));
        assertThat(badArguments.accepted()).isFalse();
        assertThat(badArguments.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
        assertThat(badArguments.issues()).extracting(FormIssue::code)
                .contains(FormIssueCodes.ARG_NOT_OBJECT);

        GenerativeFormGuard.Verdict badResult = this.guard.inspectResult(formArguments(), "{bad");
        assertThat(badResult.accepted()).isFalse();
        assertThat(badResult.code()).isEqualTo(GenerativeFormRules.RESULT_REJECTED);
        assertThat(badResult.issues()).extracting(FormIssue::code)
                .contains(FormIssueCodes.RESULT_NOT_OBJECT);
    }

    @Test
    void removedAssignReviewerPurposeIsRejectedBySchemaWhitelist() {
        String reviewArgs = "{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\","
                + "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
                + "\"required\":true,\"options\":[{\"value\":\"102\",\"label\":\"复核人02\"}]}]}}";

        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                reviewArgs, context("import", "IMPORT", "UPLOAD", true));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
        assertThat(verdict.issues()).extracting(FormIssue::code)
                .contains(FormIssueCodes.FORM_PURPOSE_INVALID);
    }

    @Test
    void importUploadWithInitializedSelectionAndCatalogOptionsIsAccepted() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                formArguments(), context("import", "IMPORT", "UPLOAD", true));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void importUninitializedSelectionIsRejected() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                formArguments(), context("import", "IMPORT", "UPLOAD", false));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo("FORM_SLOTS_ALREADY_KNOWN");
    }

    @Test
    void importOutsideUploadStepIsRejected() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                formArguments(), context("import", "IMPORT", "PRECHECK", true));

        assertThat(verdict.accepted()).isFalse();
    }

    @Test
    void exportStepContractIsUnchanged() {
        assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, formArguments(),
                context("export", "EXPORT", "SELECT_DEFS", true)).accepted()).isTrue();
        assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, formArguments(),
                context("export", "EXPORT", "EXPORT", true)).accepted()).isFalse();
        assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, formArguments(),
                context("import", "EXPORT", "UPLOAD", true)).accepted()).isFalse();
    }

    private static AiContext context(String page, String taskType, String step, boolean initialized) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots(taskType, List.of("A"), false, initialized).toMap());
        return AiContext.of(page, taskType, step, 31L, "ACTIVE", extra);
    }

    private static String formArguments() {
        return "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
                + "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\","
                + "\"required\":true,\"defaultValue\":[\"A\"],"
                + "\"options\":[{\"value\":\"A\",\"label\":\"配置A\"},{\"value\":\"B\",\"label\":\"配置B\"}]}]}}";
    }
}
