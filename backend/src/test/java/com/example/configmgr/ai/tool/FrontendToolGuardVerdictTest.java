package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.form.FormIssue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FrontendToolGuardVerdictTest {

    @Test
    void structuredResultDetectionUsesParsedJsonShapeNotFirstCharOnly() {
        assertThat(FrontendToolGuard.isStructuredResult("any", null)).isFalse();
        assertThat(FrontendToolGuard.isStructuredResult("any", "   ")).isFalse();
        assertThat(FrontendToolGuard.isStructuredResult("any", "普通文本 {x}")).isFalse();
        assertThat(FrontendToolGuard.isStructuredResult("any", "{\"a\":1}")).isTrue();
        assertThat(FrontendToolGuard.isStructuredResult("any", " [1,2] ")).isTrue();
        assertThat(FrontendToolGuard.isStructuredResult("any", "{bad")).isFalse();
    }

    @Test
    void nullListsNormalizeToImmutableCopies() {
        FrontendToolGuard.Verdict empty = new FrontendToolGuard.Verdict(false, "CODE", "message", null, null);
        assertThat(empty.reasons()).isEmpty();
        assertThat(empty.issues()).isEmpty();
        assertThatThrownBy(() -> empty.reasons().add("x"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<String> reasons = new ArrayList<>(List.of("reason"));
        List<FormIssue> issues = new ArrayList<>(List.of(FormIssue.form("CODE", "message")));
        FrontendToolGuard.Verdict verdict = new FrontendToolGuard.Verdict(false, "CODE", "message", reasons, issues);
        reasons.add("later");
        issues.add(FormIssue.form("OTHER", "other"));
        assertThat(verdict.reasons()).containsExactly("reason");
        assertThat(verdict.issues()).extracting(FormIssue::code).containsExactly("CODE");
        assertThatThrownBy(() -> verdict.issues().add(FormIssue.form("OTHER", "other")))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
