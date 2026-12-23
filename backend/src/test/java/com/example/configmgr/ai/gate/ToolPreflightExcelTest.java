package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@ExtendWith(OutputCaptureExtension.class)
class ToolPreflightExcelTest {

    private final ToolPreflightService service = new ToolPreflightService(mock(JobService.class),
            mock(TaskFileRepository.class), mock(DefinitionService.class));

    private static Map<String, Object> workbook(String id, String code, String name) {
        return Map.of("workbookId", id, "defCode", code, "name", name);
    }

    private static AiContext excelContext() {
        return AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L,
                Map.of("workbookId", "7:DEMO",
                        "workbooks", List.of(workbook("7:DEMO", "DEMO", "演示配置"),
                                workbook("7:OTHER", "OTHER", "另一配置"))));
    }

    @Test
    void replacePreflightCarriesOnlyD0D2IntentAndStableHash() {
        String args = "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0,"
                + "\"range\":{\"row\":0,\"col\":0,\"rowCount\":2,\"colCount\":2},"
                + "\"searchString\":\"Alpha\",\"replacement\":\"\",\"searchTarget\":\"VALUE\","
                + "\"searchOrder\":\"ROW\",\"matchCase\":false,\"wholeCell\":false,\"useWildcard\":false}";
        ToolPreflightService.PreflightReport report = this.service.inspect(AiToolNames.EXCEL_REPLACE, args,
                excelContext());
        assertThat(report.pass()).isTrue();
        assertThat(report.target()).containsEntry("workbookId", "7:DEMO")
                .containsEntry("workbookName", "演示配置")
                .containsEntry("replacement", "")
                .containsEntry("searchString", "Alpha")
                .containsEntry("searchTarget", "VALUE")
                .containsEntry("searchOrder", "ROW");
        assertThat(report.target().toString()).doesNotContain("rows")
                .doesNotContain("matches").doesNotContain("before").doesNotContain("after")
                .doesNotContain("contentVersion").doesNotContain("secret-cell");
        assertThat(report.reportHash()).isNotBlank();
        ToolPreflightService.PreflightReport again = this.service.inspect(AiToolNames.EXCEL_REPLACE, args,
                excelContext());
        assertThat(again.reportHash()).isEqualTo(report.reportHash());
    }

    @Test
    void editPreflightCarriesOnlyOperationTypesRangesAndImpact() {
        String args = "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"operations\":["
                + "{\"action\":\"SET_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":2,\"colCount\":2},\"values\":[[\"secret-cell\"]]},"
                + "{\"action\":\"COPY_RANGE\",\"sourceRange\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"targetRange\":{\"row\":2,\"col\":1,\"rowCount\":1,\"colCount\":1}},"
                + "{\"action\":\"INSERT_ROWS\",\"row\":2,\"count\":3}]}";
        ToolPreflightService.PreflightReport report = this.service.inspect(AiToolNames.EXCEL_EDIT, args,
                excelContext());
        assertThat(report.pass()).isTrue();
        assertThat(report.target()).containsEntry("workbookId", "7:DEMO")
                .containsEntry("workbookName", "演示配置")
                .containsEntry("sheetName", "Sheet1")
                .containsEntry("sheetIndex", 0)
                .containsEntry("operationCount", 3)
                .containsEntry("impactCells", 8L);
        assertThat(report.target().toString()).doesNotContain("secret-cell")
                .doesNotContain("values").doesNotContain("before").doesNotContain("after")
                .doesNotContain("contentVersion");
        assertThat(report.reportHash()).isNotBlank();
        assertThat(this.service.inspect(AiToolNames.EXCEL_EDIT, args, excelContext()).reportHash())
                .isEqualTo(report.reportHash());
        assertThat(ToolPreflightService.isSupported(AiToolNames.EXCEL_EDIT)).isTrue();
    }

    @Test
    void historyPreflightUsesCurrentWorkbookActionAndSteps() {
        ToolPreflightService.PreflightReport report = this.service.inspect(AiToolNames.EXCEL_HISTORY,
                "{\"action\":\"UNDO\",\"steps\":2}", excelContext());
        assertThat(report.pass()).isTrue();
        assertThat(report.target()).containsEntry("workbookId", "7:DEMO")
                .containsEntry("workbookName", "演示配置")
                .containsEntry("action", "UNDO").containsEntry("steps", 2);
        assertThat(report.target().toString()).doesNotContain("before").doesNotContain("after")
                .doesNotContain("contentVersion");
    }

    @Test
    void wrongPageOrWorkbookFailsClosed() {
        String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"Alpha\",\"replacement\":\"B\"}";
        assertThat(this.service.inspect(AiToolNames.EXCEL_REPLACE, args,
                AiContext.of("tasks", "IMPORT", "UPLOAD", 7L, Map.of("workbookId", "7:DEMO",
                        "workbooks", List.of(workbook("7:DEMO", "DEMO", "演示配置"))))).pass()).isFalse();
        assertThat(this.service.inspect(AiToolNames.EXCEL_REPLACE,
                "{\"workbookId\":\"7:OTHER\",\"searchString\":\"Alpha\",\"replacement\":\"B\"}",
                excelContext()).pass()).isFalse();
        assertThat(ToolPreflightService.isSupported(AiToolNames.EXCEL_REPLACE)).isTrue();
        assertThat(ToolPreflightService.isSupported(AiToolNames.EXCEL_HISTORY)).isTrue();
        assertThat(ToolPreflightService.isSupported(AiToolNames.EXCEL_FIND)).isFalse();
    }

    @Test
    void missingOrBlankWorkbookMetadataFailsClosedForReplaceAndHistory() {
        String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"Alpha\",\"replacement\":\"B\"}";
        for (Map<String, Object> extra : List.of(
                Map.<String, Object>of("workbookId", "7:DEMO"),
                Map.<String, Object>of("workbookId", "7:DEMO",
                        "workbooks", List.of()),
                Map.<String, Object>of("workbookId", "7:DEMO",
                        "workbooks", List.of(workbook("7:OTHER", "OTHER", "另一配置"))),
                Map.<String, Object>of("workbookId", "7:DEMO",
                        "workbooks", List.of(workbook("7:DEMO", "DEMO", ""))))) {
            AiContext context = AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L, extra);
            ToolPreflightService.PreflightReport replace = this.service.inspect(AiToolNames.EXCEL_REPLACE, args,
                    context);
            assertThat(replace.pass()).as("missing workbook metadata fails closed: %s", extra).isFalse();
            assertThat(replace.target().get("workbookName")).isNull();
            ToolPreflightService.PreflightReport history = this.service.inspect(AiToolNames.EXCEL_HISTORY,
                    "{\"action\":\"UNDO\",\"steps\":1}", context);
            assertThat(history.pass()).as("history missing workbook metadata fails closed: %s", extra).isFalse();
            assertThat(history.target().get("workbookName")).isNull();
        }
    }

    @Test
    void malformedJsonLogsEnglishWarnWithContextAndFailsClosed(CapturedOutput output) {
        ToolPreflightService.PreflightReport report = this.service.inspect(AiToolNames.EXCEL_REPLACE,
                "not-json", excelContext());

        assertThat(report.pass()).isFalse();
        assertThat(report.target()).containsOnlyKeys("workbookId", "workbookName");
        assertThat(report.target()).containsEntry("workbookId", "7:DEMO");
        assertThat(output.getAll())
                .contains("Failed to parse Excel write arguments")
                .contains("toolName=excel_replace")
                .contains("context=excel-write-preflight")
                .contains("JsonParseException");
    }
}
