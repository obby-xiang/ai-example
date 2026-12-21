package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolPreflightDirectorySnapshotTest {

    private static final long TASK_ID = 42L;

    private final JobService jobService = mock(JobService.class);

    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final AtomicInteger catalogReads = new AtomicInteger();

    private ExportFilterSchemaService schemaService;

    private ToolPreflightService preflight;

    @BeforeEach
    void setUp() {
        DefinitionCatalog catalog = () -> {
            this.catalogReads.incrementAndGet();
            return List.of(
                    new SlotDefinition("A", "配置A", "TAX_UNIT", List.of(
                            new SlotField("taxUnitCode", "计税单元", true, List.of()))),
                    new SlotDefinition("B", "配置B", "TAX_UNIT", List.of(
                            new SlotField("taxUnitCode", "计税单元", true, List.of()))));
        };
        this.schemaService = new ExportFilterSchemaService(catalog);
        ExportFilterOptionService optionService = new ExportFilterOptionService(mock(DefinitionCatalog.class),
                mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());
        this.preflight = new ToolPreflightService(this.jobService, this.taskFileRepository, this.definitionService);
        this.preflight.setExportFilterSchemaService(this.schemaService);
        this.preflight.setExportFilterOptionService(optionService);
        this.preflight.setExportFilterConditionValidator(
                new ExportFilterConditionValidator(this.schemaService, optionService));
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.empty());
        when(this.jobService.finalizedConflict(any(Task.class), any())).thenReturn(null);
        when(this.jobService.inFlightConflict(anyLong(), any())).thenReturn(null);
        when(this.jobService.latestPrecheck(anyLong())).thenReturn(Optional.empty());
        when(this.jobService.runnerConflict(anyLong())).thenReturn(null);
        when(this.definitionService.findAll()).thenReturn(List.of(definition("A"), definition("B")));
        when(this.definitionService.findByCode("A")).thenReturn(definition("A"));
        when(this.definitionService.findByCode("B")).thenReturn(definition("B"));
    }

    @Test
    void createPreflightRendersMultipleConfigCodesWithSingleCatalogRead() {
        ToolPreflightService.PreflightReport report = this.preflight.inspect("create_task",
                "{\"taskType\":\"EXPORT\",\"defCodes\":[\"A\",\"B\"],\"conditions\":{}}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("A（配置A）、B（配置B）");
        assertThat(this.catalogReads).hasValue(1);
    }

    @Test
    void startPrecheckPreparationRendersMultipleCodesWithSingleCatalogRead() {
        Task task = importTask();
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(task));

        ToolPreflightService.PreflightReport report = this.preflight.inspectStartPrecheckPreparation(
                "{\"taskId\":42}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("A（配置A）、B（配置B）");
        assertThat(this.catalogReads).hasValue(1);
    }

    @Test
    void startPrecheckLaunchRendersMultipleCodesWithSingleCatalogRead() throws Exception {
        Task task = importTask();
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(task));
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD"))
                .thenReturn(List.of(upload("A"), upload("B")));
        FileStorageService storage = mock(FileStorageService.class);
        when(storage.digest("A.xlsx")).thenReturn(new FileStorageService.FileDigest("shaA", 1L));
        when(storage.digest("B.xlsx")).thenReturn(new FileStorageService.FileDigest("shaB", 1L));
        @SuppressWarnings("unchecked")
        ObjectProvider<FileStorageService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(storage);
        this.preflight.setFileStorageProvider(provider);

        ToolPreflightService.PreflightReport report = this.preflight.inspectStartPrecheckLaunch(
                "{\"taskId\":42}", AiContext.empty());

        assertThat(report.pass()).isTrue();
        assertThat(report.configSummary()).isEqualTo("A（配置A）、B（配置B）");
        assertThat(this.catalogReads).hasValue(1);
        verify(storage, times(1)).digest("A.xlsx");
        verify(storage, times(1)).digest("B.xlsx");
    }

    @Test
    void prepareExportBuildsSchemaAndSanitizesWithSingleCatalogRead() {
        Task task = exportTask();
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(task));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        when(draftStore.read("session", "run")).thenReturn(new ExportFilterDraftStore.Draft(List.of(), 0L));
        when(draftStore.write(eq("session"), eq("run"), any())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2), 1L));
        this.preflight.setExportFilterDraftStore(draftStore);

        String arguments = this.preflight.prepareExport("session", "run", "{\"taskId\":\"42\"}",
                AiContext.empty());

        assertThat(arguments).contains("\"defCode\":\"A\"").contains("\"defCode\":\"B\"");
        assertThat(this.catalogReads).hasValue(1);
    }

    @Test
    void startExportInspectNormalizesAllItemsWithSingleCatalogRead() {
        Task task = exportTask();
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(task));
        when(this.taskFileRepository.findByTaskId(TASK_ID)).thenReturn(List.of());
        String arguments = "{\"taskId\":42,\"revision\":1,\"fingerprint\":\"f\",\"items\":["
                + "{\"defCode\":\"A\",\"conditions\":{\"taxCalcCommunityCode\":[\"0001\"]}},"
                + "{\"defCode\":\"B\",\"conditions\":{\"taxCalcCommunityCode\":[\"0002\"]}}]}";

        ToolPreflightService.PreflightReport report = this.preflight.inspect("start_export", arguments,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));

        assertThat(report.pass()).isTrue();
        assertThat(this.catalogReads).hasValue(1);
    }

    private static ConfigDefinition definition(String code) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName("配置" + code);
        definition.setLevel(ConfigDefinition.ConfigLevel.TAX_UNIT);
        return definition;
    }

    private static Task importTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setSettingsJson("{\"selectionInitialized\":true}");
        task.setItems(new ArrayList<>(List.of(item("A"), item("B"))));
        return task;
    }

    private static Task exportTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("导出任务");
        task.setCurrentStep("EXPORT");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setItems(new ArrayList<>(List.of(item("A"), item("B"))));
        return task;
    }

    private static TaskItem item(String code) {
        TaskItem item = new TaskItem();
        item.setDefCode(code);
        return item;
    }

    private static TaskFile upload(String code) {
        TaskFile file = new TaskFile();
        file.setTaskId(TASK_ID);
        file.setDefCode(code);
        file.setFileType("UPLOAD");
        file.setStoragePath(code + ".xlsx");
        file.setVersion(1L);
        return file;
    }
}
