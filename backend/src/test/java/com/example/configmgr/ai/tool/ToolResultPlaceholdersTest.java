package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultPlaceholdersTest {

    @Test
    void placeholderIsNeutralWithoutTechnicalIdentifiersOrTruncationMarker() {
        String placeholder = ToolResultPlaceholders.PLACEHOLDER_TEXT;

        assertThat(placeholder).isEqualTo("[较早的工具结果已清理]");
        assertThat(placeholder).startsWith(ToolResultPlaceholders.PLACEHOLDER_PREFIX)
                .doesNotContain("list_tasks")
                .doesNotContain("toolCallId")
                .doesNotContain("tokens")
                .doesNotContain("ai:ledger");
        ToolResultLimiter limiter = new ToolResultLimiter(new AiProperties());
        assertThat(limiter.isTruncated(placeholder)).isFalse();
        assertThat(placeholder).doesNotContain(ToolResultLimiter.TRUNCATION_MARKER);
    }

    @Test
    void isAlreadyClearedRecognizesOnlyCurrentPlaceholder() {
        assertThat(ToolResultPlaceholders.isAlreadyCleared(ToolResultPlaceholders.PLACEHOLDER_TEXT)).isTrue();
        assertThat(ToolResultPlaceholders.isAlreadyCleared(ToolResultPlaceholders.PLACEHOLDER_TEXT + " extra")).isTrue();
        assertThat(ToolResultPlaceholders.isAlreadyCleared("普通工具结果")).isFalse();
        assertThat(ToolResultPlaceholders.isAlreadyCleared("")).isFalse();
        assertThat(ToolResultPlaceholders.isAlreadyCleared(null)).isFalse();
    }
}
