package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.gate.ToolPreflightServiceTestFactory;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExportStartFormTest {

    private static final String RUN_ID = "run-export-start-form";

    private static final long TASK_ID = 42L;

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final AiProperties properties = new AiProperties();

    private DefinitionSelectionForm selectionForm;

    private final ExportFilterSchemaService filterSchemaService = mock(ExportFilterSchemaService.class);

    @BeforeEach
    void setUp() {
        this.properties.getPark().setEnabled(true);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
        when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
        when(this.store.instanceId()).thenReturn("test-instance");
        when(this.store.ledger(RUN_ID)).thenReturn(List.of(Map.of(
                "name", AiToolNames.CREATE_TASK,
                "outcome", ToolOutcome.OK.wire(),
                "resultText", "已创建导出任务 #42（当前步骤：SELECT_DEFS）",
                PendingToolCall.CREATED_TASK_ID, TASK_ID)));
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of());
        when(this.filterSchemaService.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
        DefinitionCatalog catalog = () -> List.of(
                new SlotDefinition("CURRENCY", "货币字典", List.of()),
                new SlotDefinition("DOC_TYPE", "单据类型", List.of()));
        this.selectionForm = new DefinitionSelectionForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, catalog);
    }

    @Test
    void legacyConditionStepAndSetConditionsAreNotDisclosed() {
        assertThat(TaskSteps.sequence(Task.TaskType.EXPORT)).containsExactly(TaskSteps.SELECT_DEFS, TaskSteps.EXPORT);
        assertThat(TaskSteps.isKnownFor(Task.TaskType.EXPORT, "QUERY_COND")).isFalse();
        assertThat(TaskSteps.isKnownFor(Task.TaskType.IMPORT, "QUERY_COND")).isFalse();
        assertThat(AiToolNames.ALL).doesNotContain("set_conditions");
        assertThat(com.example.configmgr.ai.tools.AiTools.class.getDeclaredMethods())
                .noneMatch(method -> method.getName().equals("setConditions"));
        assertThat(ExportStartForm.class.getConstructors())
                .allSatisfy(constructor -> assertThat(constructor.getParameterTypes())
                        .noneMatch(type -> type.getSimpleName().equals("ConditionsForm")));
    }

    @Test
    void legacyConditionPutAndTaskItemColumnAreRemoved() {
        assertThat(com.example.configmgr.task.controller.TaskController.class.getDeclaredMethods())
                .noneMatch(method -> method.getName().equals("setCondition"));
        assertThat(TaskItem.class.getDeclaredFields()).noneMatch(field -> field.getName().equals("conditionJson"));
    }

    @Test
    void draftWriteFailurePreventsEmptyLaunchForm() {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);
        ExportStartForm form = hostForm(task, jobService, preflight);
        stubHostContinuation();

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE",
                        Map.of(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, true)),
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.NOT_DUE);
    }

    @Test
    void draftWriteFailurePersistsBlockedContextAndPreventsCard() {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(task));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(this.filterSchemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.filterSchemaService, mock(ExportFilterOptionService.class)));
        preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterDraftStore(draftStore);
        when(this.filterSchemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList()))
                .thenThrow(new IllegalStateException("draft write failed"));
        ExportStartForm form = hostForm(task, jobService, preflight);
        stubHostContinuation();

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()),
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.NOT_DUE);
        ArgumentCaptor<RunSnapshot> saved = ArgumentCaptor.forClass(RunSnapshot.class);
        org.mockito.Mockito.verify(this.store).save(saved.capture());
        assertThat(AiContext.fromMap(saved.getValue().getContext()).getExtra())
                .containsEntry(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, true);
        org.mockito.Mockito.verify(this.store, org.mockito.Mockito.never())
                .saveSuspended(eq(RUN_ID), any(), any(), any(), any(), any(), any());
    }

    @Test
    void hostParksEmptyFilterFormWithoutCallingLegacyConditions() {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);
        ExportStartForm form = hostForm(task, jobService, preflight);
        stubHostContinuation();

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()),
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        JsonNode arguments = read(parkedPending().getArguments());
        assertThat(arguments.path("currentValues")).singleElement().satisfies(item ->
                assertThat(item.path("conditions").isEmpty()).isTrue());
    }

    @Test
    void hostParkingReadsTaskOnceAndPreflightUsesPassedReadyTaskWithoutFindTask() {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(task);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
        stubHostContinuation();

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()),
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService, times(1)).findById(TASK_ID);
        verify(jobService, never()).findTask(any());
    }

    @Test
    void submittedSelectionPassesSelectedReadyTaskWithoutSecondTaskLookup() {
        Task before = exportTaskAtSelectDefs();
        before.setItems(List.of());
        Task selected = exportTaskAtSelectDefs();
        Task stale = exportTaskAtSelectDefs();
        stale.setItems(List.of());
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, stale, null);
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(before);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY"))).thenReturn(selected);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
        stubHostParking();
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService, times(1)).findById(TASK_ID);
        verify(taskService, times(1)).selectDefs(TASK_ID, List.of("CURRENCY"));
        verify(jobService, never()).findTask(any());
        JsonNode arguments = read(parkedPending().getArguments());
        assertThat(arguments.path("currentValues").get(0).path("defCode").asText()).isEqualTo("CURRENCY");
    }

    @Test
    void submittedSelectionPassesSameReadyTaskInstanceToPrepareExportAndInspect() {
        Task before = exportTaskAtSelectDefs();
        before.setItems(List.of());
        Task selected = exportTaskAtSelectDefs();
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = org.mockito.Mockito.spy(hostPreflight(jobService, before, null));
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(before);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY"))).thenReturn(selected);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
        stubHostParking();
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(preflight).prepareExport(anyString(), eq(RUN_ID), anyString(), any(AiContext.class),
                any(ToolPreflightService.SchemaSnapshotContext.class),
                org.mockito.ArgumentMatchers.same(selected));
        verify(preflight).inspect(eq(AiToolNames.START_EXPORT), anyString(), any(AiContext.class),
                any(ToolPreflightService.ExportStepPolicy.class),
                any(ToolPreflightService.SchemaSnapshotContext.class),
                org.mockito.ArgumentMatchers.same(selected));
        verify(jobService, never()).findTask(any());
    }

    @Test
    void hostParkingBuildsAndValidatesExportSchemaWithSingleCatalogRead() {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(task));
        when(jobService.finalizedConflict(any(Task.class), any())).thenReturn(null);
        when(jobService.inFlightConflict(eq(TASK_ID), any())).thenReturn(null);
        when(jobService.latestPrecheck(TASK_ID)).thenReturn(java.util.Optional.empty());
        TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);
        when(taskFileRepository.findByTaskId(TASK_ID)).thenReturn(List.of());
        AtomicInteger reads = new AtomicInteger();
        DefinitionCatalog catalog = () -> {
            reads.incrementAndGet();
            return List.of(new SlotDefinition("CURRENCY", "货币字典", "GLOBAL", List.of()));
        };
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(catalog);
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService, taskFileRepository,
                mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(schemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemaService, optionService));
        preflight.setExportFilterOptionService(optionService);
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterDraftStore(draftStore);
        when(draftStore.read("session-export", RUN_ID)).thenReturn(new ExportFilterDraftStore.Draft(List.of(), 0L));
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2), 1L));
        ExportStartForm form = hostForm(task, jobService, preflight);
        stubHostContinuation();

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()),
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        assertThat(reads).hasValue(1);
    }

    @Test
    void hostFilterCardUsesCurrentDraftInsteadOfLegacyUsd() {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        ExportFilterDraftStore.Draft current = new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "CNY"))), 6L);
        ToolPreflightService preflight = hostPreflight(jobService, task, current);
        ExportStartForm form = hostForm(task, jobService, preflight);
        stubHostContinuation();

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()),
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        JsonNode arguments = read(parkedPending().getArguments());
        assertThat(arguments.path("currentValues").get(0).path("conditions").path("code").asText())
                .isEqualTo("CNY");
    }

    @Test
    void alwaysPrefillsEditableFilterForm() {
        JobService jobService = mock(JobService.class);
        Task task = exportTask();
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(task));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterSchemaService(schemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                schemaService, mock(ExportFilterOptionService.class)));
        preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        preflight.setExportFilterDraftStore(draftStore);
        when(schemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("name", "货币名称", ExportFilterControl.FUZZY_TEXT, null, false)));
        when(schemaService.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
        when(draftStore.read("session-export", RUN_ID)).thenReturn(new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "CNY"))), 6L));
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 7L));

        JsonNode arguments = read(preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":42}", AiContext.empty()));

        assertThat(arguments.path("schema")).hasSize(1);
        assertThat(arguments.path("schema").get(0).path("defCode").asText()).isEqualTo("CURRENCY");
        assertThat(arguments.path("schema").get(0).path("fields")).hasSize(2);
        assertThat(arguments.path("currentValues").get(0).path("defCode").asText()).isEqualTo("CURRENCY");
        assertThat(arguments.path("currentValues").get(0).path("conditions").path("code").asText())
                .isEqualTo("CNY");
        assertThat(arguments.path("revision").asLong()).isEqualTo(7L);
        assertThat(arguments.path("fingerprint").asText()).startsWith("sha256:");
    }

    @Test
    void exportArgumentsWriteNumericTaskIdAndRevisionAsDecimalStringOnPrepareAndConfirm() throws Exception {
        Task task = exportTask();
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);

        String preparedRaw = preflight.prepareExport("session-export", RUN_ID,
                "{\"taskId\":42,\"free\":1.2300}", AiContext.empty());
        JsonNode prepared = read(preparedRaw);
        assertThat(prepared.path("taskId").isNumber()).as("prepare 写回 taskId 必须是 JSON number").isTrue();
        assertThat(prepared.path("taskId").asLong()).isEqualTo(42L);
        assertThat(preparedRaw).as("prepare 重写树必须保留协议 decimal scale").contains("\"free\":1.2300");
        assertThat(prepared.path("revision").isTextual()).as("prepare 写回 revision 必须是十进制字符串").isTrue();
        assertThat(prepared.path("revision").asText()).isEqualTo("7");
        assertThat(prepared.path("schema")).isNotEmpty();
        assertThat(prepared.path("fingerprint").asText()).startsWith("sha256:");

        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "CNY"))), 9L);
        String confirmedRaw = ToolPreflightService.confirmedExportArguments(preparedRaw, confirmed);
        JsonNode confirmedArguments = read(confirmedRaw);

        assertThat(confirmedArguments.path("taskId").isNumber()).as("confirmed 写回 taskId 必须是 JSON number").isTrue();
        assertThat(confirmedArguments.path("taskId").asLong()).isEqualTo(42L);
        assertThat(confirmedRaw).as("confirmed 重写树必须保留协议 decimal scale").contains("\"free\":1.2300");
        assertThat(confirmedArguments.path("revision").isTextual()).as("confirmed 写回 revision 必须是十进制字符串").isTrue();
        assertThat(confirmedArguments.path("revision").asText()).isEqualTo("9");
        assertThat(confirmedArguments.path("items")).isEqualTo(confirmedArguments.path("currentValues"));
        assertThat(confirmedArguments.path("items").get(0).path("conditions").path("code").asText()).isEqualTo("CNY");
        assertThat(confirmedArguments.path("fingerprint").asText()).startsWith("sha256:");
    }

    @Test
    void hostExportArgumentsWriteTaskIdAsJsonNumber() throws Exception {
        java.lang.reflect.Method method = ExportStartForm.class.getDeclaredMethod("exportArguments", long.class);
        method.setAccessible(true);

        String arguments = (String) method.invoke(null, TASK_ID);

        assertThat(arguments).isEqualTo("{\"taskId\":42}");
    }

    @Test
    void prepareExportKeepsExisting0031OverInitial0021AndClearsCreateConditionsAfterWrite() {
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(exportTask()));
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        when(draftStore.read("session-export", RUN_ID)).thenReturn(new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "0031"))), 6L));
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 7L));
        ToolPreflightService preflight = preparePreflight(jobService, schemaService, draftStore,
                mock(ExportFilterOptionService.class));
        AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE",
                Map.of(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
                        "{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"0021\"}]}"));

        preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":\"42\"}", context);

        assertThat(capturedWritten(draftStore).getFirst().conditions()).isEqualTo(Map.of("code", "0031"));
        assertThat(context.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    @Test
    void prepareExportDropsInvalidCreatePrefill8848AndKeepsLaterValidValue() {
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(exportTask()));
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
                "code", "货币代码", ExportFilterControl.SINGLE_SELECT, "static:CURRENCY.code", false)));
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        when(optionService.options("static:CURRENCY.code"))
                .thenReturn(List.of(Map.of("value", "0031", "label", "0031")));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        java.util.concurrent.atomic.AtomicReference<ExportFilterDraftStore.Draft> current =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(draftStore.read("session-export", RUN_ID)).thenAnswer(invocation -> current.get());
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation -> {
            ExportFilterDraftStore.Draft written = new ExportFilterDraftStore.Draft(
                    invocation.getArgument(2, java.util.List.class), 7L);
            current.set(written);
            return written;
        });
        ToolPreflightService preflight = preparePreflight(jobService, schemaService, draftStore, optionService);
        AiContext firstContext = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE",
                Map.of(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
                        "{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"8848\"}]}"));

        preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":\"42\"}", firstContext);
        ExportJobInput.Item firstWritten = capturedWritten(draftStore).getFirst();
        assertThat(firstWritten.conditions()).isEmpty();
        assertThat(firstContext.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);

        current.set(new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "0031"))), 7L));
        preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":\"42\"}",
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));
        ExportJobInput.Item secondWritten = capturedWritten(draftStore).getLast();
        assertThat(secondWritten.conditions()).isEqualTo(Map.of("code", "0031"));
    }

    @Test
    void prepareExportKeepsExistingExplicitEmptyDraftItemOverCreatePrefill() {
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(exportTask()));
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        when(schemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        when(draftStore.read("session-export", RUN_ID)).thenReturn(new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of())), 6L));
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 7L));
        ToolPreflightService preflight = preparePreflight(jobService, schemaService, draftStore,
                mock(ExportFilterOptionService.class));
        AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE",
                Map.of(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
                        "{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"0031\"}]}"));

        preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":\"42\"}", context);

        assertThat(capturedWritten(draftStore).getFirst().conditions()).isEmpty();
        assertThat(context.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    @Test
    void legacyConditionIsNeverReadWhenCurrentDraftIsMissing() {
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(exportTask()));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(this.filterSchemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.filterSchemaService, mock(ExportFilterOptionService.class)));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterDraftStore(draftStore);
        when(this.filterSchemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of());
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 1L));

        JsonNode arguments = read(preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":42}", AiContext.empty()));

        assertThat(arguments.path("currentValues")).singleElement().satisfies(item -> {
            assertThat(item.path("defCode").asText()).isEqualTo("CURRENCY");
            assertThat(item.path("conditions").isEmpty()).isTrue();
        });
        org.mockito.Mockito.verify(draftStore).read("session-export", RUN_ID);
    }

    @Test
    void emptyDedicatedFieldsAreOmittedFromLaunchSchemaButItemsRemain() {
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(exportTask()));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(this.filterSchemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.filterSchemaService, mock(ExportFilterOptionService.class)));
        preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterDraftStore(draftStore);
        when(this.filterSchemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of());
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 1L));

        JsonNode arguments = read(preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":42}", AiContext.empty()));

        assertThat(arguments.path("schema")).isEmpty();
        assertThat(arguments.path("currentValues")).singleElement().satisfies(item ->
                assertThat(item.path("defCode").asText()).isEqualTo("CURRENCY"));
    }

    @Test
    void currentDraftReadFailureCannotBecomeAnEmptyForm() {
        JobService jobService = mock(JobService.class);
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(exportTask()));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(this.filterSchemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.filterSchemaService, mock(ExportFilterOptionService.class)));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterDraftStore(draftStore);
        IllegalStateException unreadable = new IllegalStateException("current draft read failed");
        when(draftStore.read("session-export", RUN_ID)).thenThrow(unreadable);
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 1L));

        assertThatThrownBy(() -> preflight.prepareExport("session-export", RUN_ID, "{\"taskId\":42}", AiContext.empty()))
                .isInstanceOf(IllegalStateException.class)
                .cause().isSameAs(unreadable);
        org.mockito.Mockito.verify(draftStore, org.mockito.Mockito.never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void emptyFormIgnoresLegacyConditionsButEmptySelectionCannotStart() {
        JobService jobService = mock(JobService.class);
        Task task = exportTask();
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(task));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(this.filterSchemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.filterSchemaService, mock(ExportFilterOptionService.class)));
        String emptyForm = "{\"taskId\":42,\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{}}],"
                + "\"currentValues\":[{\"defCode\":\"CURRENCY\",\"conditions\":{}}],\"revision\":7}";

        ToolPreflightService.PreflightReport emptyValues = preflight.inspect(AiToolNames.START_EXPORT, emptyForm,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));

        assertThat(emptyValues.pass()).as("an explicitly empty edited form means all data").isTrue();
        task.setItems(List.of());
        String emptySelection = "{\"taskId\":42,\"items\":[],\"currentValues\":[],\"revision\":8}";
        ToolPreflightService.PreflightReport noDefinitions = preflight.inspect(AiToolNames.START_EXPORT,
                emptySelection, AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));
        assertThat(noDefinitions.pass()).as("starting without any selected definition is forbidden").isFalse();
    }

    @Test
    void launchPreflightRejectsEmptyRawFields() {
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, exportTask(), null);
        String arguments = "{\"taskId\":42,\"items\":[{\"defCode\":\"CURRENCY\","
                + "\"conditions\":{\"fields\":[]}}],\"revision\":7}";

        ToolPreflightService.PreflightReport report = preflight.inspect(AiToolNames.START_EXPORT, arguments,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));

        assertThat(report.pass()).isFalse();
    }

    @Test
    void launchPreflightRejectsUnknownOperator() {
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, exportTask(), null);
        String arguments = "{\"taskId\":42,\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"code\",\"operator\":\"LIKE\",\"value\":\"CNY\"}]}}],\"revision\":7}";

        ToolPreflightService.PreflightReport report = preflight.inspect(AiToolNames.START_EXPORT, arguments,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));

        assertThat(report.pass()).isFalse();
    }

    @Test
    void launchPreflightSkipsBlankText() {
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, exportTask(), null);
        String arguments = "{\"taskId\":42,\"items\":[{\"defCode\":\"CURRENCY\","
                + "\"conditions\":{\"code\":\"  \"}}],\"revision\":7}";

        ToolPreflightService.PreflightReport report = preflight.inspect(AiToolNames.START_EXPORT, arguments,
                AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of()));

        assertThat(report.pass()).isTrue();
    }

    @Test
    void unspecifiedDefinitionsPrefillTheWholeCatalog() throws Exception {
        JsonNode selection = selectionArguments(List.of());

        assertThat(selection.path("form").path("fields").get(0).path("defaultValue"))
                .isEqualTo(this.mapper.readTree("[\"CURRENCY\",\"DOC_TYPE\"]"));
    }

    @Test
    void knownDefinitionsStayEditableAndReplaceDefaults() throws Exception {
        JsonNode currency = selectionArguments(List.of("CURRENCY"));
        JsonNode document = selectionArguments(List.of("DOC_TYPE"));

        assertThat(currency.path("form").path("fields").get(0).path("defaultValue"))
                .isEqualTo(this.mapper.readTree("[\"CURRENCY\"]"));
        assertThat(document.path("form").path("fields").get(0).path("defaultValue"))
                .isEqualTo(this.mapper.readTree("[\"DOC_TYPE\"]"));
        assertThat(this.selectionForm.hasParkedSelectDefinitionsIfDue(RUN_ID, selectionContext(List.of("CURRENCY")),
                List.of(navigateTo()), List.of(new UserMessage("next"))))
                .as("known definitions must wait for the visible selection card instead of auto-selection")
                .isFalse();
    }

    @Test
    void definitionSelectionKeepsTaskAtSelectDefsAndParksHostCard() {
        Task task = exportTaskAtSelectDefs();
        List<TaskItem> savedItems = task.getItems();
        // 尚未持久化选择（空集），提交值必须真正走一次 selectDefs，而不是被幂等跳过
        task.setItems(List.of());
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);
        TaskService taskService = mock(TaskService.class);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY"))).thenAnswer(invocation -> {
            task.setItems(savedItems);
            return task;
        });
        when(taskService.findById(TASK_ID)).thenReturn(task);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
        stubHostParking();
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE",
                Map.of(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY"), false, true).toMap()));

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService).selectDefs(TASK_ID, List.of("CURRENCY"));
        verify(taskService, times(1)).findById(TASK_ID);
        verify(taskService, never()).goToStep(any(), any());
        assertThat(parkedPending().getToolCallId()).isEqualTo(ExportStartForm.toolCallId(RUN_ID, TASK_ID));
    }

    @Test
    void submittedSelectionSavesSubmittedCodesNotContextSlots() {
        Task task = exportTaskAtSelectDefs();
        TaskItem item = new TaskItem();
        item.setDefCode("FX_RATE");
        item.setStatus("READY");
        // 尚未持久化选择（空集），提交值必须真正走一次 selectDefs，而不是被幂等跳过
        task.setItems(List.of());
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);
        TaskService taskService = mock(TaskService.class);
        when(taskService.selectDefs(TASK_ID, List.of("FX_RATE"))).thenAnswer(invocation -> {
            task.setItems(List.of(item));
            return task;
        });
        when(taskService.findById(TASK_ID)).thenReturn(task);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
        stubHostParking();
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE",
                Map.of(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY"), false, true).toMap()));

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("FX_RATE"), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService).selectDefs(TASK_ID, List.of("FX_RATE"));
        verify(taskService, never()).selectDefs(TASK_ID, List.of("CURRENCY"));
        assertThat(parkedPending().getArguments()).contains("FX_RATE").doesNotContain("CURRENCY");
    }

    @Test
    void submittedSelectionClearsContinuationCandidatesAndPendingFlag() {
        Task task = exportTaskAtSelectDefs();
        task.setItems(List.of());
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, task, null);
        TaskService taskService = mock(TaskService.class);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY"))).thenAnswer(invocation -> {
            TaskItem item = new TaskItem();
            item.setDefCode("CURRENCY");
            item.setStatus("READY");
            task.setItems(List.of(item));
            return task;
        });
        when(taskService.findById(TASK_ID)).thenReturn(task);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
        stubHostParking();
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY", "ROLE"), false, false).toMap());
        extra.put(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES, List.of("CURRENCY", "ROLE"));
        extra.put(RunContextRefresher.EXTRA_CREATE_TASK_TASK_ID, String.valueOf(TASK_ID));
        extra.put(RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE, true);
        extra.put(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS, "{\"fields\":[]}");
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", extra);

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        ArgumentCaptor<RunSnapshot> saved = ArgumentCaptor.forClass(RunSnapshot.class);
        verify(this.store, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> savedExtra = (Map<String, Object>) saved.getAllValues().getLast()
                .getContext().get("extra");
        assertThat(savedExtra).doesNotContainKeys(
                RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES,
                RunContextRefresher.EXTRA_CREATE_TASK_TASK_ID,
                RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE,
                RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
        assertThat(context.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    @Test
    void emptySubmittedSelectionDoesNotSaveOrPark() {
        TaskService taskService = mock(TaskService.class);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, mock(JobService.class),
                mock(ToolPreflightService.class));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of(), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.NOT_DUE);
        verifyNoInteractions(taskService);
    }

    @Test
    void selectionSaveFailurePropagatesAndParksNothing() {
        Task task = exportTaskAtSelectDefs();
        task.setItems(List.of());
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(task);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY")))
                .thenThrow(new IllegalStateException("save failed"));
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, mock(JobService.class),
                mock(ToolPreflightService.class));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("save failed");
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any());
    }

    @Test
    void postSaveParkFailurePropagatesAndRetryDoesNotSaveTwice() {
        Task task = exportTaskAtSelectDefs();
        task.setItems(List.of());
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(task);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY"))).thenAnswer(invocation -> {
            TaskItem item = new TaskItem();
            item.setDefCode("CURRENCY");
            task.setItems(List.of(item));
            return task;
        });
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        when(preflight.prepareExport(anyString(), eq(RUN_ID), anyString(), any(AiContext.class), any(Task.class)))
                .thenThrow(new IllegalStateException("park read failed"))
                .thenReturn("{\"taskId\":\"" + TASK_ID + "\"}");
        when(preflight.inspect(eq(AiToolNames.START_EXPORT), anyString(), any(AiContext.class),
                any(ToolPreflightService.ExportStepPolicy.class), any(Task.class)))
                .thenReturn(new ToolPreflightService.PreflightReport(true, Map.of(), List.of(),
                        "ok", null, "", null, "report"));
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, mock(JobService.class), preflight);
        stubHostParking();
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("park read failed");
        ExportStartForm.ParkResult retried = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(retried).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService, times(1)).selectDefs(TASK_ID, List.of("CURRENCY"));
        verify(this.store, times(1)).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void retryAfterSuccessfulParkReturnsParkedWithoutSavingAgain() {
        Task task = exportTaskAtSelectDefs();
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(task);
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, mock(JobService.class), preflight);
        PendingToolCall parked = hostStartExport(ExportStartForm.toolCallId(RUN_ID, TASK_ID), "42",
                PendingToolCall.KIND_CONFIRM);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(parked));
        when(this.store.pending(RUN_ID, ExportStartForm.toolCallId(RUN_ID, TASK_ID))).thenReturn(parked);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        ExportStartForm.ParkResult retried = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(retried).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService, never()).selectDefs(any(), any());
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(preflight);
    }

    @Test
    void strictRejectsMissingRunSnapshotWithIllegalState() {
        Task task = exportTaskAtSelectDefs();
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        ExportStartForm form = hostForm(task, mock(JobService.class), preflight);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        when(this.store.get(RUN_ID)).thenReturn(null);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUN_ID);
        verifyNoInteractions(preflight);
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void nonStrictMissingRunSnapshotStaysNotDue() {
        stubHostContinuation();
        when(this.store.get(RUN_ID)).thenReturn(null);
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        ExportStartForm form = hostForm(exportTask(), mock(JobService.class), preflight);
        AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of());

        ExportStartForm.ParkResult result = form.parkIfDueAtExportResult(RUN_ID, context,
                List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.NOT_DUE);
        verifyNoInteractions(preflight);
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void strictRejectsHostCardForAnotherTask() {
        Task task = exportTaskAtSelectDefs();
        ExportStartForm form = hostForm(task, mock(JobService.class), mock(ToolPreflightService.class));
        PendingToolCall wrongTask = hostStartExport(ExportStartForm.toolCallId(RUN_ID, TASK_ID), "43",
                PendingToolCall.KIND_CONFIRM);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(wrongTask));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be reused");
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void strictRejectsHostCardWithoutTaskId() {
        Task task = exportTaskAtSelectDefs();
        ExportStartForm form = hostForm(task, mock(JobService.class), mock(ToolPreflightService.class));
        PendingToolCall missingTaskId = hostStartExport(ExportStartForm.toolCallId(RUN_ID, TASK_ID), "42",
                PendingToolCall.KIND_CONFIRM);
        missingTaskId.setArguments("{}");
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(missingTaskId));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be reused");
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void strictRejectsHostCardWithDifferentToolCallId() {
        Task task = exportTaskAtSelectDefs();
        ExportStartForm form = hostForm(task, mock(JobService.class), mock(ToolPreflightService.class));
        PendingToolCall otherId = hostStartExport("call-model-start", "42", PendingToolCall.KIND_CONFIRM);
        otherId.setHostIssued(false);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(otherId));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be reused");
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void strictRejectsRejectedExecutedOrFailedHostCard() {
        Task task = exportTaskAtSelectDefs();
        String expected = ExportStartForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall old = hostStartExport(expected, "42", PendingToolCall.KIND_CONFIRM);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(old));
        when(this.store.pending(RUN_ID, expected)).thenReturn(old);
        ExportStartForm form = hostForm(task, mock(JobService.class), mock(ToolPreflightService.class));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        old.setStatus(PendingToolCall.REJECTED);
        old.setOutcome(ToolOutcome.REJECTED.wire());
        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be reused");

        old.setStatus(PendingToolCall.EXECUTED);
        old.setExecuted(true);
        old.setOutcome(ToolOutcome.OK.wire());
        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be reused");

        old.setStatus(PendingToolCall.PRECHECK_FAILED);
        old.setExecuted(false);
        old.setOutcome(ToolOutcome.FAILED.wire());
        assertThatThrownBy(() -> form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be reused");
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void strictReusesValidPendingHostCardAndSavesDefinitionsExactlyOnce() {
        Task task = exportTaskAtSelectDefs();
        task.setItems(List.of());
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(task);
        when(taskService.selectDefs(TASK_ID, List.of("CURRENCY"))).thenAnswer(invocation -> {
            TaskItem item = new TaskItem();
            item.setDefCode("CURRENCY");
            item.setStatus("READY");
            task.setItems(List.of(item));
            return task;
        });
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        ExportStartForm form = new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, mock(JobService.class), preflight);
        String expected = ExportStartForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall pendingHost = hostStartExport(expected, "42", PendingToolCall.KIND_CONFIRM);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pendingHost));
        when(this.store.pending(RUN_ID, expected)).thenReturn(pendingHost);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        ExportStartForm.ParkResult result = form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("CURRENCY"), List.of(new UserMessage("next")));

        assertThat(result).isEqualTo(ExportStartForm.ParkResult.PARKED);
        verify(taskService, times(1)).selectDefs(TASK_ID, List.of("CURRENCY"));
        verify(this.store, never()).saveSuspended(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(preflight);
    }

    @Test
    void hostLaunchIdentityRequiresExactToolCallIdNameKindAndTask() {
        String expected = ExportStartForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall exact = hostStartExport(expected, "42", PendingToolCall.KIND_CONFIRM);
        when(this.store.pending(RUN_ID, expected)).thenReturn(exact);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, exact)).isTrue();

        PendingToolCall prefixed = hostStartExport("host-start-export-other-42", "42",
                PendingToolCall.KIND_CONFIRM);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, prefixed)).isFalse();

        PendingToolCall wrongTask = hostStartExport(expected, "43", PendingToolCall.KIND_CONFIRM);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, wrongTask)).isFalse();

        PendingToolCall wrongKind = hostStartExport(expected, "42", PendingToolCall.KIND_BACKEND);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, wrongKind)).isFalse();

        PendingToolCall notStored = hostStartExport(expected, "42", PendingToolCall.KIND_CONFIRM);
        when(this.store.pending(RUN_ID, expected)).thenReturn(null);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, notStored)).isFalse();

        PendingToolCall storedKindDiffers = hostStartExport(expected, "42", PendingToolCall.KIND_BACKEND);
        when(this.store.pending(RUN_ID, expected)).thenReturn(storedKindDiffers);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, exact)).isFalse();

        PendingToolCall storedTaskDiffers = hostStartExport(expected, "43", PendingToolCall.KIND_CONFIRM);
        when(this.store.pending(RUN_ID, expected)).thenReturn(storedTaskDiffers);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, exact)).isFalse();

        PendingToolCall storedIdDiffers = hostStartExport("host-start-export-other-42", "42",
                PendingToolCall.KIND_CONFIRM);
        when(this.store.pending(RUN_ID, expected)).thenReturn(storedIdDiffers);
        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, exact)).isFalse();
    }

    @Test
    void approvedHostLaunchStillPassesExecutionRecheck() {
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, exportTaskAtSelectDefs(), null);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());
        String expected = ExportStartForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall approved = hostStartExport(expected, "42", PendingToolCall.KIND_CONFIRM);
        approved.setStatus(PendingToolCall.APPROVED);
        when(this.store.pending(RUN_ID, expected)).thenReturn(approved);

        assertThat(ExportStartForm.isHostLaunchPending(this.store, RUN_ID, approved))
                .as("approval must not invalidate the exact host identity")
                .isTrue();

        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(
                List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 7L);
        preflight.refreshConfirmedExport(approved, context, draft,
                ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION);

        assertThat(approved.getPreflight())
                .as("the approved host card keeps a passing refreshed report at SELECT_DEFS")
                .isNotNull();
    }

    @Test
    void modelDirectStartExportAtSelectDefsStaysRejectedWhileHostPolicyPasses() {
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, exportTaskAtSelectDefs(), null);
        String arguments = "{\"taskId\":42,\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{}}],\"revision\":7}";
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThat(preflight.inspect(AiToolNames.START_EXPORT, arguments, context).pass())
                .as("a model-direct call while the task still sits on SELECT_DEFS must be rejected").isFalse();
        assertThat(preflight.inspect(AiToolNames.START_EXPORT, arguments, context,
                ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION).pass())
                .as("the narrow host policy may start right after a persisted definition selection").isTrue();
    }

    @Test
    void refreshConfirmedExportCarriesTheNarrowHostPolicy() {
        JobService jobService = mock(JobService.class);
        ToolPreflightService preflight = hostPreflight(jobService, exportTaskAtSelectDefs(), null);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());
        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(
                List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 7L);
        PendingToolCall host = hostStartExport(ExportStartForm.toolCallId(RUN_ID, TASK_ID), "42",
                PendingToolCall.KIND_CONFIRM);

        preflight.refreshConfirmedExport(host, context, draft,
                ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION);

        assertThat(host.getPreflight()).as("the host card keeps a passing refreshed report").isNotNull();
        PendingToolCall modelDirect = hostStartExport("call-model-42", "42", PendingToolCall.KIND_CONFIRM);
        assertThatThrownBy(() -> preflight.refreshConfirmedExport(modelDirect, context, draft,
                ToolPreflightService.ExportStepPolicy.EXPORT_ONLY))
                .as("a model-direct refresh must still reject the SELECT_DEFS step")
                .isInstanceOf(IllegalStateException.class);
    }

    private static ToolPreflightService preparePreflight(JobService jobService,
                                                         ExportFilterSchemaService schemaService,
                                                         ExportFilterDraftStore draftStore,
                                                         ExportFilterOptionService optionService) {
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        preflight.setExportFilterSchemaService(schemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemaService, optionService));
        preflight.setExportFilterOptionService(optionService);
        preflight.setExportFilterDraftStore(draftStore);
        when(schemaService.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
        return preflight;
    }

    @SuppressWarnings("unchecked")
    private static List<ExportJobInput.Item> capturedWritten(ExportFilterDraftStore draftStore) {
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(draftStore, org.mockito.Mockito.atLeastOnce())
                .write(eq("session-export"), eq(RUN_ID), captor.capture());
        return captor.getAllValues().getLast();
    }

    private ToolPreflightService hostPreflight(JobService jobService, Task task,
                                               ExportFilterDraftStore.Draft current) {
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(task));
        ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        preflight.setExportFilterSchemaService(schemaService);
        preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                schemaService, mock(ExportFilterOptionService.class)));
        preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        preflight.setExportFilterDraftStore(draftStore);
        when(schemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        when(schemaService.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
        when(schemaService.levelFor(any(), eq("FX_RATE"))).thenReturn("GLOBAL");
        when(draftStore.read("session-export", RUN_ID)).thenReturn(current);
        when(draftStore.write(eq("session-export"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
                new ExportFilterDraftStore.Draft(invocation.getArgument(2, java.util.List.class), 7L));
        return preflight;
    }

    private ExportStartForm hostForm(Task task, JobService jobService, ToolPreflightService preflight) {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenReturn(task);
        return new ExportStartForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, taskService, jobService, preflight);
    }

    private void stubHostParking() {
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        when(this.store.ledgerFor(eq(RUN_ID), anyString())).thenReturn(Map.of());
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("session-export");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
    }

    private static PendingToolCall hostStartExport(String toolCallId, String taskId, String kind) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(kind);
        pending.setArguments("{\"taskId\":\"" + taskId + "\"}");
        pending.setHostIssued(true);
        return pending;
    }

    private static Task exportTaskAtSelectDefs() {
        Task task = new Task();
        TaskItem item = new TaskItem();
        item.setDefCode("CURRENCY");
        item.setStatus("READY");
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("Export");
        task.setCurrentStep(TaskSteps.SELECT_DEFS);
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setItems(List.of(item));
        return task;
    }

    private void stubHostContinuation() {
        PendingToolCall created = new PendingToolCall();
        created.setToolCallId("call-create-export");
        created.setName(AiToolNames.CREATE_TASK);
        created.setKind(PendingToolCall.KIND_CONFIRM);
        created.setStatus(PendingToolCall.EXECUTED);
        created.setOutcome(ToolOutcome.OK.wire());
        created.setArguments("{\"type\":\"EXPORT\",\"openWizard\":true}");
        created.setCreatedTaskId(TASK_ID);
        created.setExecuted(true);
        created.setResolvedAtMs(1L);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(created));
        when(this.store.ledgerFor(eq(RUN_ID), anyString())).thenReturn(Map.of());
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("session-export");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
    }

    private PendingToolCall parkedPending() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(this.store).saveSuspended(eq(RUN_ID), any(), any(), captor.capture(),
                any(), any(), any());
        return captor.getValue().getFirst();
    }

    private Task exportTask() {
        TaskItem item = new TaskItem();
        item.setDefCode("CURRENCY");
        item.setStatus("READY");
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("Export");
        task.setCurrentStep("EXPORT");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setItems(List.of(item));
        return task;
    }

    private JsonNode selectionArguments(List<String> defCodes) {
        String arguments = this.selectionForm.argumentsIfDue(RUN_ID, selectionContext(defCodes), List.of(navigateTo()))
                .orElse(null);
        assertThat(arguments).as("known definitions must still produce a selection card").isNotNull();
        return read(arguments);
    }

    private AiContext selectionContext(List<String> defCodes) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", defCodes).toMap());
        extra.put("pageId", "export");
        extra.put("selectionSynced", true);
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", extra);
    }

    private PendingToolCall navigateTo() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-navigate");
        pending.setName(AiToolNames.NAVIGATE_TO);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setArguments("{\"page\":\"export\",\"taskId\":42}");
        pending.setExecuted(true);
        pending.setResolvedAtMs(1L);
        return pending;
    }

    private JsonNode read(String json) {
        try {
            return this.mapper.readTree(json);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }
}
