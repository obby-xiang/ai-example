package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 上传交接（{@code ui_request_upload}）的后端入参闸 / 回灌闸。
 *
 * <p>这是"模型产选择器"与"接受文件路径"两条明文禁令的**结构性**落点：
 * 不靠前端事后拒绝，而是在下发之前整条拒掉（不挂起、不发 {@code frontend_tool_request}）。
 */
class UiPrimitiveGuardTest {

    private final UiPrimitiveGuard guard = new UiPrimitiveGuard();

    @Test
    void claimsOnlyUploadHandoff() {
        assertThat(this.guard.supports("ui_request_upload")).isTrue();
        for (String retired : new String[] { "ui_snapshot", "ui_click", "ui_fill", "ui_select", "ui_scroll",
                "ui_highlight" }) {
            assertThat(this.guard.supports(retired)).as("%s 已退役，不归本闸门", retired).isFalse();
        }
        for (String other : new String[] { "generative_form", "replace_values", "navigate_to", null }) {
            assertThat(this.guard.supports(other)).as("%s 不归本闸门", other).isFalse();
        }
    }

    @Test
    void acceptsLegalArgumentsIncludingUpperCaseAndUnderscoreRef() {
        // ref 段字符集 = [A-Za-z0-9_-]+（CURRENCY / E2E_TEMP 是真实 defCode）；缺省取区域声明的 uploadEntry
        assertThat(this.guard.inspectArguments("{}").accepted()).as("上传入口可缺省").isTrue();
        assertThat(this.guard.inspectArguments("{\"ref\":\"import.upload.choose\"}").accepted()).isTrue();
        assertThat(this.guard.inspectArguments(
                "{\"ref\":\"import.selectDefs.CURRENCY\",\"accept\":[\"xlsx\"]}").accepted()).isTrue();
        assertThat(this.guard.inspectArguments(
                "{\"ref\":\"import.selectDefs.E2E_TEMP\",\"accept\":[\"zip\"]}").accepted()).isTrue();
    }

    @Test
    void rejectsSelectorAndPathKeys() {
        String drive = "C";
        for (String json : new String[] {
                "{\"ref\":\"import.upload.choose\",\"selector\":\"#upload\"}",
                "{\"ref\":\"import.upload.choose\",\"xpath\":\"//button\"}",
                "{\"ref\":\"import.upload.choose\",\"html\":\"<b>x</b>\"}",
                "{\"ref\":\"import.upload.choose\",\"filePath\":\"" + drive + ":/tmp/a.xlsx\"}",
                "{\"ref\":\"import.upload.choose\",\"path\":\"/tmp/a.xlsx\"}" }) {
            FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(json);
            assertThat(verdict.accepted()).as(json).isFalse();
            assertThat(verdict.render()).contains("禁止键");
        }
    }

    @Test
    void rejectsIllegalRef() {
        assertThat(this.guard.inspectArguments("{\"ref\":\"import\"}").accepted()).isFalse();
        assertThat(this.guard.inspectArguments("{\"ref\":\"import.upload\"}").accepted()).isFalse();
        assertThat(this.guard.inspectArguments("{\"ref\":\"import.upload.a.b.c\"}").accepted()).isTrue();
        assertThat(this.guard.inspectArguments("{\"ref\":\"#id .cls\"}").accepted()).isFalse();
    }

    @Test
    void acceptCanOnlyNarrowToXlsxOrZip() {
        assertThat(this.guard.inspectArguments("{\"accept\":[\"xlsx\"]}").accepted()).isTrue();
        assertThat(this.guard.inspectArguments("{\"accept\":[\"zip\"]}").accepted()).isTrue();
        assertThat(this.guard.inspectArguments("{\"accept\":[\"csv\"]}").accepted()).isFalse();
        assertThat(this.guard.inspectArguments("{\"accept\":\"xlsx\"}").accepted()).isFalse();
    }

    @Test
    void rejectsMalformedArgumentsJson() {
        assertThat(this.guard.inspectArguments("not json").accepted()).isFalse();
        assertThat(this.guard.inspectArguments("[]").accepted()).isFalse();
    }

    @Test
    void renderGivesNumberedReasons() {
        String rendered = this.guard.inspectArguments(
                "{\"selector\":\"#x\",\"accept\":[\"csv\"]}").render();
        assertThat(rendered).contains("UI_PRIMITIVE_ARGUMENTS_REJECTED");
        assertThat(rendered).contains("被拒原因：");
        assertThat(rendered).contains("1.");
        assertThat(rendered).contains("2.");
    }

    @Test
    void rejectsPathsAndHtmlInResult() {
        String drive = "C";
        for (String bad : new String[] {
                "已选择 " + drive + ":\\tmp\\a.xlsx",
                "见 file:///tmp/a.xlsx",
                "结果 <script>alert(1)</script>",
                "javascript:void(0)" }) {
            assertThat(this.guard.inspectResult("{}", bad).accepted()).as(bad).isFalse();
        }
        assertThat(this.guard.inspectResult("{}", "用户已选择文件「币种.xlsx」并交给导入向导；匹配 1 个配置项")
                .accepted()).isTrue();
    }
}
