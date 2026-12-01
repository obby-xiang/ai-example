package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CreateTaskIntentTest {

    @Test
    void negatedChineseExportIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("不要导出");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void negatedEnglishImportIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("do not import");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void chineseOperationQuestionIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("如何导出");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void chineseHowToCreateQuestionIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("导出任务怎么创建");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void englishHowToCreateQuestionIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("how do I create an export task?");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void chineseExportFileDownloadIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("下载导出文件");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void chineseOpenExportTaskIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("打开导出任务");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void englishExportFileDownloadIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("download the export file");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void englishOpenExportTaskIsNotCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("open the export task");

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void existingTaskIdSuppressesImplicitEnglishImportCreation() {
        AiContext context = AiContext.of("tasks", "IMPORT", null, 42L, Map.of());

        AiContext enriched = CreateTaskIntent.enrich(context, "import currency dictionary");

        assertThat(CreateTaskIntent.fromContext(enriched).isCreationRequested()).isFalse();
    }

    @Test
    void existingTaskIdAllowsExplicitAnotherExportCreation() {
        AiContext context = AiContext.of("tasks", "EXPORT", null, 42L, Map.of());

        AiContext enriched = CreateTaskIntent.enrich(context, "另建导出任务");
        CreateTaskIntent intent = CreateTaskIntent.fromContext(enriched);

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("EXPORT");
    }

    @Test
    void directChineseExportRemainsCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("导出货币字典");

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("EXPORT");
    }

    @Test
    void explicitChineseExportConfigurationTaskRemainsCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("创建导出配置任务");

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("EXPORT");
    }

    @Test
    void directEnglishImportRemainsCreationRequest() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("import currency dictionary");

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("IMPORT");
    }

    @Test
    void existingTaskIdAllowsExplicitEnglishAnotherImportCreation() {
        AiContext context = AiContext.of("tasks", "EXPORT", null, 42L, Map.of());

        CreateTaskIntent intent = CreateTaskIntent.resolve("create another import task", context);

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("IMPORT");
    }

    @Test
    void completedTaskContextAllowsDirectExportAsNewCreation() {
        AiContext context = AiContext.of("tasks", "EXPORT", null, 898L, "COMPLETED", Map.of());

        CreateTaskIntent intent = CreateTaskIntent.resolve("导出cny货币字典", context);

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("EXPORT");
    }

    @Test
    void cancelledTaskContextAllowsDirectImportAsNewCreation() {
        AiContext context = AiContext.of("tasks", "IMPORT", null, 898L, "CANCELLED", Map.of());

        CreateTaskIntent intent = CreateTaskIntent.resolve("导入货币字典", context);

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isEqualTo("IMPORT");
    }

    @Test
    void activeTaskContextKeepsDirectExportAsExecution() {
        AiContext context = AiContext.of("tasks", "EXPORT", null, 898L, "ACTIVE", Map.of());

        CreateTaskIntent intent = CreateTaskIntent.resolve("导出cny货币字典", context);

        assertThat(intent.isCreationRequested()).isFalse();
    }

    @Test
    void terminalTaskNegationAndQuestionAreNotNewCreation() {
        AiContext context = AiContext.of("tasks", "EXPORT", null, 898L, "COMPLETED", Map.of());

        assertThat(CreateTaskIntent.resolve("不要导出", context).isCreationRequested()).isFalse();
        assertThat(CreateTaskIntent.resolve("如何导出", context).isCreationRequested()).isFalse();
    }

    @Test
    void englishTypeConflictRemainsAmbiguous() {
        CreateTaskIntent intent = CreateTaskIntent.resolve("create a task for export or import");

        assertThat(intent.isCreationRequested()).isTrue();
        assertThat(intent.taskType()).isNull();
    }
}
