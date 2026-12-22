package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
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
import org.springframework.lang.NonNull;

import java.lang.reflect.Method;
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
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\"],\"openWizard\":true}",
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
    void newExportDefersOmittedNullAndEmptyDefCodesAndConditionsToCards() {
        List<String> cases = List.of(
                "{\"taskType\":\"EXPORT\"}",
                "{\"taskType\":\"EXPORT\",\"defCodes\":null}",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[]}",
                "{\"taskType\":\"EXPORT\",\"conditions\":{}}",
                "{\"taskType\":\"EXPORT\",\"defCodes\":null,\"conditions\":{}}");

        for (String args : cases) {
            ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task", args,
                    AiContext.empty());

            assertThat(report.pass()).as(args).isTrue();
            assertThat(report.checks()).as(args).extracting(ToolPreflightService.PreflightReport.Check::code)
                    .doesNotContain("CREATE_DEF_CODES", "CREATE_CONDITIONS");
            assertThat(report.target()).containsEntry("type", "EXPORT");
        }
        verify(this.definitionService, never()).findAll();
    }

    @Test
    void newExportKeepsKnownConfigurationAndFailsMixedUnknownAsWhole() {
        ToolPreflightService.PreflightReport known = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[\"A\"],\"conditions\":{}}", AiContext.empty());
        ToolPreflightService.PreflightReport mixed = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[\"A\",\"UNKNOWN\"],\"conditions\":{}}", AiContext.empty());

        assertThat(known.pass()).isTrue();
        assertThat(known.configSummary()).contains("A");
        assertThat(known.target()).containsEntry("defCodes", List.of("A"));
        assertThat(mixed.pass()).isFalse();
        ToolPreflightService.PreflightReport.Check failed = checkOf(mixed, "CREATE_DEF_CODES");
        assertThat(failed.pass()).isFalse();
        assertThat(failed.detail()).contains("UNKNOWN");
    }

    @Test
    void importNewRejectsAnyConditionsKeyBeforeTargetWriteWithFinalDetail() {
        List<String> shapes = List.of("null", "false", "{}", "{\"fields\":[]}",
                "{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"x\"}]}", "[]", "\"x\"");

        for (String shape : shapes) {
            String args = "{\"taskType\":\"IMPORT\",\"title\":\"导入任务\",\"conditions\":" + shape + "}";
            ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task", args,
                    AiContext.empty());

            assertThat(report.pass()).as(args).isFalse();
            ToolPreflightService.PreflightReport.Check failed = checkOf(report, "CREATE_CONDITIONS");
            assertThat(failed.pass()).as(args).isFalse();
            assertThat(failed.detail()).as(args).isEqualTo(
                    "IMPORT 任务不支持 conditions 参数；请省略该参数后重试，本次未创建任务。");
            assertThat(report.target()).doesNotContainKeys("conditions", "clearDefinitions");
        }
    }

    @Test
    void importNewRejectsAnyClearDefinitionsKeyBeforeTargetWriteWithFinalDetail() {
        List<String> shapes = List.of("null", "false", "{}", "true", "\"true\"", "[]");

        for (String shape : shapes) {
            String args = "{\"taskType\":\"IMPORT\",\"title\":\"导入任务\",\"clearDefinitions\":" + shape + "}";
            ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task", args,
                    AiContext.empty());

            assertThat(report.pass()).as(args).isFalse();
            ToolPreflightService.PreflightReport.Check failed = checkOf(report, "CREATE_CLEAR_DEFINITIONS");
            assertThat(failed.pass()).as(args).isFalse();
            assertThat(failed.detail()).as(args).isEqualTo(
                    "IMPORT 任务不支持 clearDefinitions 参数；请省略该参数后重试，本次未创建任务。");
            assertThat(report.target()).doesNotContainKeys("conditions", "clearDefinitions");
        }
    }

    @Test
    void importNewReportsBothUnsupportedParametersWithoutWritingTarget() {
        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"conditions\":null,\"clearDefinitions\":false}", AiContext.empty());

        assertThat(report.pass()).isFalse();
        assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .contains("CREATE_CONDITIONS", "CREATE_CLEAR_DEFINITIONS");
        assertThat(checkOf(report, "CREATE_CONDITIONS").pass()).isFalse();
        assertThat(checkOf(report, "CREATE_CLEAR_DEFINITIONS").pass()).isFalse();
        assertThat(report.target()).doesNotContainKeys("conditions", "clearDefinitions");
    }

    @Test
    void importNewUnsupportedParametersUseFinalEnglishCopy() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
                new TenantUser(1L, 101L), RequestContext.EN)) {
            ToolPreflightService.PreflightReport conditions = this.preflight.inspect("create_task",
                    "{\"taskType\":\"IMPORT\",\"conditions\":null}", AiContext.empty());
            ToolPreflightService.PreflightReport clear = this.preflight.inspect("create_task",
                    "{\"taskType\":\"IMPORT\",\"clearDefinitions\":false}", AiContext.empty());

            assertThat(checkOf(conditions, "CREATE_CONDITIONS").detail()).isEqualTo(
                    "IMPORT tasks do not support the conditions parameter. Omit it and try again; no task was created.");
            assertThat(checkOf(clear, "CREATE_CLEAR_DEFINITIONS").detail()).isEqualTo(
                    "IMPORT tasks do not support the clearDefinitions parameter. Omit it and try again; no task was created.");
        }
    }

    @Test
    void importContinuationKeepsExistingUnsupportedParameterSemantics() {
        Task importTask = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(importTask));
        AiContext bound = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport conditions = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID + ",\"conditions\":{}}", bound);
        ToolPreflightService.PreflightReport clear = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + TASK_ID
                        + ",\"clearDefinitions\":true}", bound);

        assertThat(conditions.pass()).isTrue();
        assertThat(conditions.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .doesNotContain("CREATE_CONDITIONS");
        assertThat(clear.pass()).isTrue();
        assertThat(clear.target()).containsEntry("clearDefinitions", true);
        assertThat(checkOf(clear, "CREATE_CLEAR_DEFINITIONS").pass()).isTrue();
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
    void importCreateRejectsUnknownDefCodeAndAllowsOmittedDefCodesWhileExportAlsoDefersToSelectionCard() {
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
        assertThat(exportMissing.pass()).isTrue();
        assertThat(exportMissing.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
                .doesNotContain("CREATE_DEF_CODES");
    }

    @Test
    void importNewCreateWithMixedKnownAndUnknownDefCodesFailsAsWhole() {
        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\",\"UNKNOWN\"]}", AiContext.empty());

        assertThat(report.pass()).isFalse();
        ToolPreflightService.PreflightReport.Check failed = checkOf(report, "CREATE_DEF_CODES");
        assertThat(failed.pass()).isFalse();
        assertThat(failed.detail()).contains("UNKNOWN");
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

    @Test
    void newImportHelperNonNullContractsAreAnnotated() throws Exception {
        Method isNewImport = java.util.Arrays.stream(ToolPreflightService.class.getDeclaredMethods())
                .filter(method -> "isNewImport".equals(method.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(isNewImport.getParameterCount()).isEqualTo(1);
        assertThat(isNewImport.getParameters()[0].isAnnotationPresent(NonNull.class))
                .as("isNewImport create").isTrue();

        Method hasArgument = ToolPreflightService.class.getDeclaredMethod(
                "hasArgument", String.class, String.class);
        assertThat(hasArgument.getParameters()[1].isAnnotationPresent(NonNull.class))
                .as("hasArgument name").isTrue();

        Method unsupportedDetail = ToolPreflightService.class.getDeclaredMethod(
                "importUnsupportedParameterDetail", boolean.class, String.class);
        assertThat(unsupportedDetail.isAnnotationPresent(NonNull.class))
                .as("importUnsupportedParameterDetail return").isTrue();
        assertThat(unsupportedDetail.getParameters()[1].isAnnotationPresent(NonNull.class))
                .as("importUnsupportedParameterDetail parameter").isTrue();
    }

    private static ToolPreflightService.PreflightReport.Check checkOf(
            ToolPreflightService.PreflightReport report, String code) {
        return report.checks().stream()
                .filter(check -> code.equals(check.code()))
                .findFirst()
                .orElseThrow();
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
