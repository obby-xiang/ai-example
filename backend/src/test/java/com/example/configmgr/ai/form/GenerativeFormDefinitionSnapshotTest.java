package com.example.configmgr.ai.form;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #9：只有选择用途允许 {@code definitionDisplaySnapshot} 展示元数据；业务校验仍只认 {@code defCodes}，
 * 普通表单继续把该键当未知字段拒绝。
 */
class GenerativeFormDefinitionSnapshotTest {

    private static final String SELECTION_FORM = "{\"form\":{\"scenario\":\"CLARIFY\","
            + "\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
            + "\"type\":\"multi_select\",\"required\":true,\"options\":["
            + "{\"value\":\"A\",\"label\":\"甲\"},{\"value\":\"B\",\"label\":\"乙\"}]}]}}";

    private static final String GENERAL_FORM = "{\"form\":{\"scenario\":\"CLARIFY\","
            + "\"purpose\":\"GENERAL_CLARIFY\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
            + "\"type\":\"multi_select\",\"required\":true,\"options\":["
            + "{\"value\":\"A\",\"label\":\"甲\"},{\"value\":\"B\",\"label\":\"乙\"}]}]}}";

    private static final String TWO_ITEM_SNAPSHOT = "[{\"code\":\"A\",\"name\":\"甲\",\"level\":\"GLOBAL\","
            + "\"description\":\"甲说明\"},{\"code\":\"B\",\"name\":\"乙\",\"level\":\"TAX_UNIT\","
            + "\"description\":\"乙说明\"}]";

    @Test
    void selectionPurposeAcceptsMatchingSnapshot() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\",\"B\"],\"definitionDisplaySnapshot\":" + TWO_ITEM_SNAPSHOT + "}");

        assertThat(issues).isEmpty();
    }

    @Test
    void selectionPurposeAllowsMissingSnapshot() {
        List<FormIssue> issues = inspect(SELECTION_FORM, "{\"defCodes\":[\"A\",\"B\"]}");

        assertThat(issues).isEmpty();
    }

    @Test
    void selectionPurposeRejectsSnapshotCodeMismatch() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[{\"code\":\"B\",\"name\":\"乙\","
                        + "\"level\":\"GLOBAL\",\"description\":\"\"}]}");

        assertThat(issues).extracting(FormIssue::code).contains("RESULT_DISPLAY_SNAPSHOT_INVALID");
    }

    @Test
    void selectionPurposeRejectsMalformedSnapshot() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[{\"code\":\"A\"}]}");

        assertThat(issues).extracting(FormIssue::code).contains("RESULT_DISPLAY_SNAPSHOT_INVALID");
    }

    @Test
    void ordinaryPurposeStillRejectsSnapshot() {
        List<FormIssue> issues = inspect(GENERAL_FORM,
                "{\"defCodes\":[\"A\",\"B\"],\"definitionDisplaySnapshot\":" + TWO_ITEM_SNAPSHOT + "}");

        assertThat(issues).extracting(FormIssue::code).contains("RESULT_UNKNOWN_FIELD");
    }

    @Test
    void selectionPurposeStillValidatesDefCodesBusinessRules() {
        List<FormIssue> issues = inspect(SELECTION_FORM, "{\"defCodes\":[\"C\"]}");

        assertThat(issues).extracting(FormIssue::code).contains("VALUE_OUT_OF_OPTIONS");
    }

    private static List<FormIssue> inspect(String argumentsJson, String resultJson) {
        GenerativeFormGuard.Verdict verdict = new GenerativeFormGuard().inspectResult(argumentsJson, resultJson);
        return verdict.issues();
    }
}
