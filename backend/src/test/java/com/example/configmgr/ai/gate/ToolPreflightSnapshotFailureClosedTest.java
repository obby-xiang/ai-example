package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolPreflightSnapshotFailureClosedTest {

    private static final long TASK_ID = 42L;
    private static final long CONTINUATION_TASK_ID = 5L;
    private static final IllegalStateException CATALOG_DOWN = new IllegalStateException("catalog down");

    private final JobService jobService = mock(JobService.class);
    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);
    private final DefinitionService definitionService = mock(DefinitionService.class);
    private final ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
    private final ExportFilterOptionService options = mock(ExportFilterOptionService.class);
    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
    private final ToolPreflightService preflight = new ToolPreflightService(jobService,
            taskFileRepository, definitionService);

    @BeforeEach
    void setUp() {
        when(schemas.snapshot()).thenThrow(CATALOG_DOWN);
        preflight.setExportFilterSchemaService(schemas);
        preflight.setExportFilterOptionService(options);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemas, options));
        preflight.setExportFilterDraftStore(draftStore);
        Task task = exportTask(TASK_ID, "CURRENCY");
        Task continuation = exportTask(CONTINUATION_TASK_ID, "CURRENCY");
        when(jobService.findTask(TASK_ID)).thenReturn(Optional.of(task));
        when(jobService.findTask(CONTINUATION_TASK_ID)).thenReturn(Optional.of(continuation));
        when(jobService.finalizedConflict(any(Task.class), any())).thenReturn(null);
        when(jobService.inFlightConflict(anyLong(), any())).thenReturn(null);
        when(jobService.precheckConflict(anyLong(), any())).thenReturn(null);
        when(jobService.latestPrecheck(anyLong())).thenReturn(Optional.empty());
        when(jobService.runnerConflict(anyLong())).thenReturn(null);
        when(taskFileRepository.findByTaskId(anyLong())).thenReturn(List.of());
        when(taskFileRepository.findByTaskIdAndFileType(anyLong(), anyString())).thenReturn(List.of());
        when(definitionService.findAll()).thenReturn(List.of());
        when(draftStore.read(anyString(), anyString()))
                .thenReturn(new ExportFilterDraftStore.Draft(List.of(), 0L));
        when(draftStore.write(anyString(), anyString(), anyList()))
                .thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 1L));
    }

    @Test
    void prepareExportWrapsSnapshotReadFailureAtDraftWriteBoundaryWithoutDirectLookups() {
        AiContext context = AiContext.empty();

        assertThatThrownBy(() -> preflight.prepareExport("session", "run", "{\"taskId\":\"42\"}", context))
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
                .satisfies(ex -> assertThat(ex.getCause()).isSameAs(CATALOG_DOWN));
        verify(draftStore, never()).write(anyString(), anyString(), anyList());
        assertNoDirectLookups();
    }

    @Test
    void inspectStartExportPropagatesSnapshotReadFailureWithoutDirectLookups() {
        String arguments = "{\"taskId\":42,\"revision\":1,\"fingerprint\":\"f\",\"items\":["
                + "{\"defCode\":\"CURRENCY\",\"conditions\":{}}]}";
        AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> preflight.inspect("start_export", arguments, context))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups();
    }

    @Test
    void inspectCreateTaskPropagatesSnapshotReadFailureWithoutDirectLookups() {
        String arguments = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}";

        assertThatThrownBy(() -> preflight.inspect("create_task", arguments, AiContext.empty()))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups();
    }

    @Test
    void continuationConfigSummaryPropagatesSnapshotReadFailureWithoutDirectLookups() {
        String arguments = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}";
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", CONTINUATION_TASK_ID,
                "ACTIVE", Map.of());

        assertThatThrownBy(() -> preflight.inspect("create_task", arguments, context))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups();
    }

    @Test
    void continuationConditionSummaryPropagatesSnapshotReadFailureWithoutDirectLookups() {
        String arguments = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"CURRENCY\",5],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"0021\"]}]}}";
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", CONTINUATION_TASK_ID,
                "ACTIVE", Map.of());

        assertThatThrownBy(() -> preflight.inspect("create_task", arguments, context))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups();
    }

    @Test
    void normalizeExportLaunchItemsPropagatesSnapshotReadFailureForTimeoutReconciliation() {
        ExportJobInput input = new ExportJobInput(TASK_ID,
                List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 1L, "sha256:x");

        assertThatThrownBy(() -> preflight.normalizeExportLaunchItems(input))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups();
    }

    @Test
    void exportAppliedConditionSummaryPropagatesSnapshotReadFailureForTimeoutReconciliation() {
        ExportJobInput input = new ExportJobInput(TASK_ID,
                List.of(new ExportJobInput.Item("CURRENCY", Map.of("fields", List.of(Map.of(
                        "fieldCode", "code", "operator", "EQ", "value", "CNY"))))), 1L, "sha256:x");

        assertThatThrownBy(() -> preflight.exportAppliedConditionSummary(input, false))
                .isSameAs(CATALOG_DOWN);
        assertNoDirectLookups();
    }

    @Test
    void prepareExportKeepsAssemblyMissingGuardWhenSchemaServiceMissing() {
        ToolPreflightService unconfigured = new ToolPreflightService(jobService, taskFileRepository,
                definitionService);

        assertThatThrownBy(() -> unconfigured.prepareExport("session", "run", "{\"taskId\":\"42\"}",
                AiContext.empty()))
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
                .satisfies(ex -> assertThat(ex.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Export filter form is not configured"));
    }

    @Test
    void inspectContinuationKeepsAssemblyMissingSemanticsWithoutSchemaService() {
        ToolPreflightService unconfigured = new ToolPreflightService(jobService, taskFileRepository,
                definitionService);
        String arguments = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}";
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", CONTINUATION_TASK_ID,
                "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport report = unconfigured.inspect("create_task", arguments, context);

        assertThat(report.configSummary()).isEqualTo("当前：CURRENCY");
        assertThat(report.conditionSummary()).isEqualTo("暂未确定");
    }

    @Test
    void inspectCreateTaskKeepsMissingDefinitionSemanticsWithRealSchemaService() {
        ExportFilterSchemaService realSchemaService = new ExportFilterSchemaService(() -> List.of(
                new SlotDefinition("CURRENCY", "货币字典", "GLOBAL", List.of(
                        new SlotField("code", "编码", true, List.of())))));
        ToolPreflightService realService = new ToolPreflightService(jobService, taskFileRepository,
                definitionService);
        realService.setExportFilterSchemaService(realSchemaService);
        realService.setExportFilterOptionService(options);
        realService.setExportFilterConditionValidator(
                new ExportFilterConditionValidator(realSchemaService, options));
        String arguments = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"UNKNOWN\"],\"conditions\":{}}";

        ToolPreflightService.PreflightReport report = realService.inspect("create_task", arguments,
                AiContext.empty());

        assertThat(report.pass()).isFalse();
        assertThat(report.configSummary()).isEqualTo("UNKNOWN");
        assertThat(report.checks()).anySatisfy(check -> {
            assertThat(check.code()).isEqualTo("CREATE_DEF_CODES");
            assertThat(check.pass()).isFalse();
            assertThat(check.detail()).contains("配置项不存在：UNKNOWN");
        });
    }

    @Test
    void inspectStartExportKeepsUnknownDefinitionAsMissingSchema() {
        ExportFilterSchemaService realSchemaService = new ExportFilterSchemaService(() -> List.of(
                new SlotDefinition("CURRENCY", "货币字典", "GLOBAL", List.of(
                        new SlotField("code", "编码", true, List.of())))));
        Task task = exportTask(TASK_ID, "UNKNOWN");
        when(jobService.findTask(TASK_ID)).thenReturn(Optional.of(task));
        ToolPreflightService realService = new ToolPreflightService(jobService, taskFileRepository,
                definitionService);
        realService.setExportFilterSchemaService(realSchemaService);
        realService.setExportFilterOptionService(options);
        realService.setExportFilterConditionValidator(
                new ExportFilterConditionValidator(realSchemaService, options));
        String arguments = "{\"taskId\":42,\"revision\":1,\"fingerprint\":\"f\",\"items\":[]}";
        AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of());

        ToolPreflightService.PreflightReport report = realService.inspect("start_export", arguments, context);

        assertThat(report).isNotNull();
        assertThat(report.checks()).anyMatch(check -> "HAS_ITEMS".equals(check.code()) && check.pass());
    }

    private void assertNoDirectLookups() {
        verify(schemas, never()).schemaFor(anyString());
        verify(schemas, never()).displayNameFor(anyString());
        verify(schemas, never()).levelFor(anyString());
    }

    private static Task exportTask(long id, String... defCodes) {
        Task task = new Task();
        task.setId(id);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("导出任务");
        task.setCurrentStep("EXPORT");
        task.setStatus(Task.TaskStatus.ACTIVE);
        List<TaskItem> items = new ArrayList<>();
        for (String defCode : defCodes) {
            TaskItem item = new TaskItem();
            item.setTaskId(id);
            item.setDefCode(defCode);
            items.add(item);
        }
        task.setItems(items);
        return task;
    }
}
