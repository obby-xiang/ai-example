package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RunContextRefresherWorkbookExtraTest {

    @Test
    void clearTaskScopedExtraRemovesWorkbookIdentityAndKeepsOtherPageFacts() {
        AiContext context = AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L, Map.of(
                "pageId", "excel-editor",
                "workbookId", "7:OLD",
                "workbooks", List.of(Map.of("workbookId", "7:OLD", "defCode", "OLD", "name", "旧工作簿")),
                "selectedDefs", List.of("OLD"),
                "selectionSynced", true));

        RunContextRefresher.clearTaskScopedExtra(context);

        assertThat(context.getExtra()).as("换任务后旧任务的 Workbook 身份不得残留")
                .doesNotContainKeys("workbookId", "workbooks");
        assertThat(context.getExtra()).containsEntry("pageId", "excel-editor");
    }
}
