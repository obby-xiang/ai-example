package com.example.configmgr.ai.form;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #9：只有选择用途允许 {@code definitionDisplaySnapshot} 展示元数据；业务校验仍只认 {@code defCodes}，
 * 普通表单继续把该键当未知字段拒绝。
 *
 * <p>快照契约为**全量展示行 + 选择状态**：每行含 code/name/level/description/selected 五个字段；
 * 行编码唯一；selected=true 的编码集合必须与 defCodes 精确一致。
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

    private static final String ROW_A_SELECTED = "{\"code\":\"A\",\"name\":\"甲\",\"level\":\"GLOBAL\","
            + "\"description\":\"甲说明\",\"selected\":true}";
    private static final String ROW_A_UNSELECTED = "{\"code\":\"A\",\"name\":\"甲\",\"level\":\"GLOBAL\","
            + "\"description\":\"甲说明\",\"selected\":false}";
    private static final String ROW_B_SELECTED = "{\"code\":\"B\",\"name\":\"乙\",\"level\":\"TAX_UNIT\","
            + "\"description\":\"乙说明\",\"selected\":true}";
    private static final String ROW_B_UNSELECTED = "{\"code\":\"B\",\"name\":\"乙\",\"level\":\"TAX_UNIT\","
            + "\"description\":\"乙说明\",\"selected\":false}";

    private static final String FULL_ROWS_BOTH_SELECTED = "[" + ROW_A_SELECTED + "," + ROW_B_SELECTED + "]";
    private static final String FULL_ROWS_ONLY_A = "[" + ROW_A_SELECTED + "," + ROW_B_UNSELECTED + "]";

    @Test
    void selectionPurposeAcceptsFullRowsWithUnselectedItems() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":" + FULL_ROWS_ONLY_A + "}");

        assertThat(issues).isEmpty();
    }

    @Test
    void selectionPurposeAcceptsFullRowsWhenAllSelected() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\",\"B\"],\"definitionDisplaySnapshot\":" + FULL_ROWS_BOTH_SELECTED + "}");

        assertThat(issues).isEmpty();
    }

    @Test
    void selectionPurposeAllowsMissingSnapshot() {
        List<FormIssue> issues = inspect(SELECTION_FORM, "{\"defCodes\":[\"A\",\"B\"]}");

        assertThat(issues).isEmpty();
    }

    @Test
    void selectionPurposeRejectsSelectedCodesMismatch() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":["
                        + ROW_A_UNSELECTED + "," + ROW_B_SELECTED + "]}");

        assertThat(issues).extracting(FormIssue::code).contains("RESULT_DISPLAY_SNAPSHOT_INVALID");
    }

    @Test
    void selectionPurposeRejectsDuplicateSnapshotCodes() {
        List<FormIssue> issues = inspect(SELECTION_FORM,
                "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":["
                        + ROW_A_SELECTED + "," + ROW_A_UNSELECTED + "]}");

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
                "{\"defCodes\":[\"A\",\"B\"],\"definitionDisplaySnapshot\":" + FULL_ROWS_BOTH_SELECTED + "}");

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
