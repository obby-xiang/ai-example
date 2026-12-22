package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolPreflightImportCreateTest {

    private static final long TASK_ID = 42L;

    private final JobService jobService = mock(JobService.class);

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(this.jobService,
            mock(TaskFileRepository.class), this.definitionService);

    @BeforeEach
    void setUp() {
        when(this.jobService.findTask(anyLong())).thenReturn(Optional.empty());
        when(this.jobService.findTask(null)).thenReturn(Optional.empty());
        when(this.jobService.finalizedConflict(anyLong(), any())).thenReturn(null);
        when(this.jobService.inFlightConflict(anyLong(), any())).thenReturn(null);
        when(this.jobService.latestPrecheck(anyLong())).thenReturn(Optional.empty());
        when(this.definitionService.findAll()).thenReturn(List.of(definition("A"), definition("B")));
    }

    @Test
    void importNewCreatePreflightHasIndependentSummaryAndHash() {
        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\"],\"openWizard\":true,\"conditions\":{}}",
                AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.target()).containsEntry("type", "IMPORT");
        assertThat(report.configSummary()).contains("A");
        assertThat(report.conditionSummary()).isNull();

        ToolPreflightService.PreflightReport export = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[\"A\"],\"openWizard\":true,\"conditions\":{}}",
                AiContext.empty());
        assertThat(export.pass()).isTrue();
        assertThat(export.reportHash()).isNotEqualTo(report.reportHash());
        assertThat(export.conditionSummary()).doesNotContain("不适用");
    }

    @Test
    void importCreateWithEmptyDefCodesOmitsUndeterminedSummaries() {
        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"title\":\"导入任务\",\"defCodes\":[]}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isNull();
        assertThat(report.conditionSummary()).isNull();
        assertThat(report.asMap().get("conditionSummary")).isNull();
        assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .contains("CREATE_TYPE")
                .doesNotContain("CREATE_DEF_CODES");

        verify(this.definitionService, never()).findAll();
    }

    @Test
    void importCreateWithOmittedDefCodesPassesWithUndeterminedSummaries() {
        ToolPreflightService.PreflightReport omitted = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"title\":\"导入任务\"}", AiContext.empty());
        ToolPreflightService.PreflightReport nullCodes = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"title\":\"导入任务\",\"defCodes\":null}", AiContext.empty());

        assertThat(omitted.pass()).isTrue();
        assertThat(omitted.target()).containsEntry("type", "IMPORT");
        assertThat(omitted.configSummary()).isNull();
        assertThat(omitted.conditionSummary()).isNull();
        assertThat(omitted.asMap().get("configSummary")).isNull();
        assertThat(omitted.asMap().get("conditionSummary")).isNull();
        assertThat(omitted.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .contains("CREATE_TYPE")
                .doesNotContain("CREATE_DEF_CODES");

        assertThat(nullCodes.pass()).isTrue();
        assertThat(nullCodes.configSummary()).isNull();
        assertThat(nullCodes.conditionSummary()).isNull();
        assertThat(nullCodes.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .doesNotContain("CREATE_DEF_CODES");

        verify(this.definitionService, never()).findAll();
    }

    @Test
    void importOpenWizardChangesReportHash() {
        ToolPreflightService.PreflightReport open = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\"],\"openWizard\":true}", AiContext.empty());
        ToolPreflightService.PreflightReport closed = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\"],\"openWizard\":false}", AiContext.empty());

        assertThat(open.pass()).isTrue();
        assertThat(closed.pass()).isTrue();
        assertThat(open.target()).containsEntry("openWizard", true);
        assertThat(closed.target()).containsEntry("openWizard", false);
        assertThat(open.reportHash()).isNotEqualTo(closed.reportHash());
    }

    @Test
    void importContinuationAcceptsBoundActiveImportTaskAndRejectsOtherTypes() {
        Task importTask = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(importTask));
        AiContext bound = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + "}", bound);

        assertThat(report.pass()).isTrue();
        assertThat(report.target()).containsEntry("taskId", String.valueOf(TASK_ID));
        assertThat(report.impact()).contains("IMPORT");
        assertThat(report.conditionSummary()).isNull();

        Task exportTask = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(exportTask));
        ToolPreflightService.PreflightReport mismatch = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + "}", bound);
        assertThat(mismatch.pass()).isFalse();
    }

    @Test
    void importContinuationWithEmptyCurrentItemsOmitsUndeterminedConfigSummary() {
        Task importTask = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        importTask.setItems(List.of());
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(importTask));
        AiContext bound = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport omitted = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + "}", bound);
        ToolPreflightService.PreflightReport empty = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + ",\"defCodes\":[]}", bound);

        assertThat(omitted.pass()).isTrue();
        assertThat(omitted.configSummary()).isNull();
        assertThat(omitted.conditionSummary()).isNull();
        assertThat(empty.pass()).isTrue();
        assertThat(empty.configSummary()).isNull();
        assertThat(empty.conditionSummary()).isNull();
    }

    @Test
    void importContinuationWithEmptyCurrentKeepsRealCandidateSummary() {
        Task importTask = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        importTask.setItems(List.of());
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(importTask));
        AiContext bound = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + ",\"defCodes\":[\"A\"]}", bound);

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("当前：暂未确定；本次候选：A");
    }

    @Test
    void importContinuationExplicitClearWithEmptyCurrentKeepsEmptyCandidateSummary() {
        Task importTask = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        importTask.setItems(List.of());
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(importTask));
        AiContext bound = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID
                        + ",\"clearDefinitions\":true,\"defCodes\":[]}", bound);

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("当前：暂未确定；本次候选：（空）");
    }

    @Test
    void exportContinuationWithEmptyCurrentKeepsUndeterminedSummary() {
        Task exportTask = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
        exportTask.setItems(List.of());
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(exportTask));
        AiContext bound = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":" + TASK_ID
                        + ",\"defCodes\":[],\"conditions\":{}}", bound);

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("当前：暂未确定");
    }

    @Test
    void importContinuationRejectsNonActiveOrNonCurrentTask() {
        Task active = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(active));

        ToolPreflightService.PreflightReport otherBound = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + "}",
                AiContext.of("import", "IMPORT", "UPLOAD", 99L, "ACTIVE", Map.of()));
        assertThat(otherBound.pass()).isFalse();

        Task completed = task(Task.TaskType.IMPORT, Task.TaskStatus.COMPLETED);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(completed));
        ToolPreflightService.PreflightReport notActive = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + "}",
                AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()));
        assertThat(notActive.pass()).isFalse();
    }

    @Test
    void importCreateRejectsUnknownDefCodeAndAllowsOmittedDefCodesWhileExportStillRequiresExplicit() {
        ToolPreflightService.PreflightReport unknown = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"UNKNOWN\"]}", AiContext.empty());
        assertThat(unknown.pass()).isFalse();
        assertThat(unknown.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .contains("CREATE_DEF_CODES");

        ToolPreflightService.PreflightReport importMissing = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\"}", AiContext.empty());
        assertThat(importMissing.pass()).isTrue();
        assertThat(importMissing.configSummary()).isNull();
        assertThat(importMissing.conditionSummary()).isNull();
        assertThat(importMissing.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .doesNotContain("CREATE_DEF_CODES");

        ToolPreflightService.PreflightReport exportMissing = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"conditions\":{}}", AiContext.empty());
        assertThat(exportMissing.pass()).isFalse();
        assertThat(exportMissing.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .contains("CREATE_DEF_CODES");
    }

    @Test
    void createPreflightValidatesDefCodesInSingleBatchWithoutPerCodeLookup() {
        when(this.definitionService.findAll()).thenReturn(List.of(definition("A"), definition("B")));

        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\",\"B\"]}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        verify(this.definitionService, times(1)).findAll();
        verify(this.definitionService, never()).findByCode(anyString());
    }

    @Test
    void createPreflightAcceptsMoreThanTwoHundredValidDefCodesWithSingleRead() {
        when(this.definitionService.findAll()).thenReturn(IntStream.rangeClosed(1, 201)
                .mapToObj(index -> definition("C" + index)).toList());
        String codes = IntStream.rangeClosed(1, 201)
                .mapToObj(index -> "\"C" + index + "\"")
                .collect(Collectors.joining(","));

        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[" + codes + "]}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        verify(this.definitionService, times(1)).findAll();
        verify(this.definitionService, never()).findByCode(anyString());
    }

    @Test
    void createPreflightSharesSingleDefinitionCatalogSnapshotWithSummary() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDefinition a = definition("A");
        a.setName("配置A");
        ConfigDefinition b = definition("B");
        b.setName("配置B");
        when(definitions.findAll()).thenReturn(List.of(a, b));
        DefinitionSlotCatalog catalog = new DefinitionSlotCatalog(definitions);
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(this.jobService,
                mock(TaskFileRepository.class), definitions);
        preflight.setExportFilterSchemaService(new ExportFilterSchemaService(catalog));

        ToolPreflightService.PreflightReport report = preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[\"A\",\"B\"],\"conditions\":{}}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("A（配置A）、B（配置B）");
        verify(definitions, times(1)).findAll();
        verify(definitions, never()).findByCode(anyString());
    }

    @Test
    void createPreflightAcceptsMoreThanTwoHundredValidDefCodesWithSingleSharedSnapshotAndSummary() {
        DefinitionService definitions = mock(DefinitionService.class);
        List<ConfigDefinition> all = IntStream.rangeClosed(1, 201)
                .mapToObj(index -> {
                    ConfigDefinition definition = definition("C" + index);
                    definition.setName("配置C" + index);
                    return definition;
                })
                .toList();
        when(definitions.findAll()).thenReturn(all);
        DefinitionSlotCatalog catalog = new DefinitionSlotCatalog(definitions);
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(this.jobService,
                mock(TaskFileRepository.class), definitions);
        preflight.setExportFilterSchemaService(new ExportFilterSchemaService(catalog));
        String codes = IntStream.rangeClosed(1, 201)
                .mapToObj(index -> "\"C" + index + "\"")
                .collect(Collectors.joining(","));

        ToolPreflightService.PreflightReport report = preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[" + codes + "],\"conditions\":{}}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).contains("C1（配置C1）").contains("C201（配置C201）");
        verify(definitions, times(1)).findAll();
        verify(definitions, never()).findByCode(anyString());
    }

    @Test
    void exportCreatePreflightContractRemainsUnchanged() {
        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[\"A\",\"B\"],\"conditions\":{}}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.target()).containsEntry("type", "EXPORT");
        assertThat(report.impact()).contains("EXPORT");
    }

    @Test
    void nonTextOrInvalidTaskTypeFailsClosedInCreatePreflight() {
        assertThat(this.preflight.inspect("create_task",
                "{\"taskType\":123,\"defCodes\":[\"A\"]}", AiContext.empty()).pass()).isFalse();
        assertThat(this.preflight.inspect("create_task",
                "{\"taskType\":{\"v\":\"IMPORT\"},\"defCodes\":[\"A\"]}", AiContext.empty()).pass()).isFalse();
        assertThat(this.preflight.inspect("create_task",
                "{\"taskType\":\"OTHER\",\"defCodes\":[\"A\"]}", AiContext.empty()).pass()).isFalse();
    }

    private static ConfigDefinition definition(String code) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        return definition;
    }

    private static Task task(Task.TaskType type, Task.TaskStatus status) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(type);
        task.setTitle("任务");
        task.setCurrentStep(type == Task.TaskType.IMPORT ? "UPLOAD" : "SELECT_DEFS");
        task.setStatus(status);
        List<TaskItem> items = new ArrayList<>();
        TaskItem item = new TaskItem();
        item.setDefCode("A");
        items.add(item);
        task.setItems(items);
        return task;
    }
}
