package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ImportPrepareFormTest {

    private static final String RUN_ID = "run-import-prepare";

    private static final long TASK_ID = 51L;

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final TaskService taskService = mock(TaskService.class);

    private final JobService jobService = mock(JobService.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private ImportPrepareForm form;

    @BeforeEach
    void setUp() {
        this.properties.getPark().setEnabled(true);
        this.form = new ImportPrepareForm(this.store, this.registry, mock(ConfirmGate.class),
                new MessageJsonCodec(), this.properties, this.taskService, this.jobService, this.preflight);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
        when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
        when(this.store.instanceId()).thenReturn("test-instance");
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of());
        when(this.store.ledgerFor(eq(RUN_ID), anyString())).thenReturn(Map.of());
        when(this.store.get(RUN_ID)).thenReturn(mock(RunSnapshot.class));
        when(this.jobService.finalizedConflict(eq(TASK_ID), any())).thenReturn(null);
        when(this.jobService.inFlightConflict(eq(TASK_ID), any())).thenReturn(null);
        when(this.jobService.runnerConflict(TASK_ID)).thenReturn(null);
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report(true, "hash-ok"));
    }

    @Test
    void uploadStepWithPersistedSelectionParksHostPrecheckConfirmCard() throws Exception {
        when(this.taskService.findById(TASK_ID)).thenReturn(importTask());
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ImportPrepareForm.ParkResult result = this.form.parkIfDueAtUpload(RUN_ID, context,
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        PendingToolCall parked = parkedPending();
        assertThat(parked.getName()).isEqualTo(AiToolNames.START_PRECHECK);
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(parked.isHostIssued()).isTrue();
        assertThat(parked.getToolCallId()).isEqualTo(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        JsonNode taskId = AiJsonUtils.OBJECT_MAPPER.readTree(parked.getArguments()).path("taskId");
        assertThat(taskId.isNumber()).as("宿主 start_precheck 参数 taskId 必须是 JSON number").isTrue();
        assertThat(taskId.asLong()).isEqualTo(TASK_ID);
        assertThat(parked.getPreflight()).containsEntry("reportHash", "hash-ok");
    }

    @Test
    void completedAndFailedUploadTasksCanParkPrecheck() {
        for (Task.TaskStatus status : List.of(Task.TaskStatus.COMPLETED, Task.TaskStatus.FAILED)) {
            clearInvocations(this.store);
            Task task = importTask();
            task.setStatus(status);
            when(this.taskService.findById(TASK_ID)).thenReturn(task);
            AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, status.name(), Map.of());

            ImportPrepareForm.ParkResult result = this.form.parkIfDueAtUpload(RUN_ID, context,
                    List.of(new UserMessage("start")));

            assertThat(result).as("status %s", status).isEqualTo(ImportPrepareForm.ParkResult.PARKED);
            PendingToolCall parked = parkedPending();
            assertThat(parked.getName()).isEqualTo(AiToolNames.START_PRECHECK);
            assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
            assertThat(parked.getToolCallId()).isEqualTo(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        }
    }

    @Test
    void uninitializedSelectionOrSelectionUpdateDoesNotParkPrepareCard() {
        Task task = importTask();
        task.setItems(List.of());
        when(this.taskService.findById(TASK_ID)).thenReturn(task);
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        assertThat(this.form.parkIfDueAtUpload(RUN_ID, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.NOT_DUE);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
    }

    @Test
    void submittedSelectionSavesDefsThenParksPrecheckCard() {
        Task current = importTask();
        current.setItems(List.of());
        Task selected = importTask();
        when(this.taskService.findById(TASK_ID)).thenReturn(current, selected);
        when(this.taskService.selectDefs(TASK_ID, List.of("A", "B"))).thenReturn(selected);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("IMPORT", List.of("A")).toMap());
        extra.put(RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE, true);
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", extra);

        ImportPrepareForm.ParkResult result = this.form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("A", "B"), List.of(new UserMessage("submit")));

        assertThat(result).isEqualTo(ImportPrepareForm.ParkResult.PARKED);
        verify(this.taskService).selectDefs(TASK_ID, List.of("A", "B"));
        verify(this.taskService, times(1)).findById(TASK_ID);
        ArgumentCaptor<RunSnapshot> saved = ArgumentCaptor.forClass(RunSnapshot.class);
        verify(this.store).save(saved.capture());
        AiContext savedContext = AiContext.fromMap(saved.getValue().getContext());
        assertThat(savedContext.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE);
        assertThat(parkedPending().getName()).isEqualTo(AiToolNames.START_PRECHECK);
    }

    @Test
    void strictPathReturnsParkFailedWhenPreflightFails() {
        when(this.taskService.findById(TASK_ID)).thenReturn(importTask());
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report(false, "hash-bad"));
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ImportPrepareForm.ParkResult result = this.form.parkAfterSubmittedSelection(RUN_ID, context,
                List.of("A", "B"), List.of(new UserMessage("submit")));

        assertThat(result).isEqualTo(ImportPrepareForm.ParkResult.PARK_FAILED);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
    }

    @Test
    void persistedParkFailedPendingIsDetectedBeforeIssuedShortCircuit() {
        when(this.taskService.findById(TASK_ID)).thenReturn(importTask());
        PendingToolCall failed = hostPending();
        failed.setStatus(PendingToolCall.BLOCKED);
        failed.setOutcome(ToolOutcome.FAILED.wire());
        failed.setCode("HOST_FORM_PARK_FAILED");
        failed.setExecuted(false);
        String toolCallId = ImportPrepareForm.toolCallId(RUN_ID, TASK_ID);
        when(this.store.pending(RUN_ID, toolCallId)).thenReturn(failed);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(failed));
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        ImportPrepareForm.ParkResult result = this.form.parkIfDueAtUpload(RUN_ID, context,
                List.of(new UserMessage("start")));

        assertThat(result).isEqualTo(ImportPrepareForm.ParkResult.PARK_FAILED);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
    }

    @Test
    void nonStrictPathSkipsWhenJobConflictExists() {
        when(this.jobService.inFlightConflict(eq(TASK_ID), any()))
                .thenReturn(new com.example.configmgr.common.ConflictException("JOB_ALREADY_RUNNING", "running"));
        when(this.taskService.findById(TASK_ID)).thenReturn(importTask());
        AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

        assertThat(this.form.parkIfDueAtUpload(RUN_ID, context, List.of(new UserMessage("start"))))
                .isEqualTo(ImportPrepareForm.ParkResult.NOT_DUE);
    }

    @Test
    void hostPrecheckIdentityRequiresExactStoredHostEntry() {
        PendingToolCall pending = hostPending();
        when(this.store.pending(RUN_ID, pending.getToolCallId())).thenReturn(pending);
        assertThat(ImportPrepareForm.isHostPrecheckPending(this.store, RUN_ID, pending)).isTrue();
        assertThat(ImportPrepareForm.isHostPrecheckApproved(this.store, RUN_ID, pending)).isFalse();

        pending.setStatus(PendingToolCall.APPROVED);
        assertThat(ImportPrepareForm.isHostPrecheckApproved(this.store, RUN_ID, pending)).isTrue();

        PendingToolCall forged = hostPending();
        forged.setHostIssued(false);
        when(this.store.pending(RUN_ID, forged.getToolCallId())).thenReturn(forged);
        assertThat(ImportPrepareForm.isHostPrecheckPending(this.store, RUN_ID, forged)).isFalse();
    }

    @SuppressWarnings("unchecked")
    private PendingToolCall parkedPending() {
        ArgumentCaptor<List<PendingToolCall>> pendings = ArgumentCaptor.forClass(List.class);
        verify(this.store).saveSuspended(eq(RUN_ID), any(), any(), pendings.capture(), anyList(), any(), any());
        return pendings.getValue().getFirst();
    }

    private PendingToolCall hostPending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        pending.setName(AiToolNames.START_PRECHECK);
        pending.setArguments("{\"taskId\":" + TASK_ID + "}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setHostIssued(true);
        return pending;
    }

    private static ToolPreflightService.PreflightReport report(boolean pass, String hash) {
        return new ToolPreflightService.PreflightReport(pass, Map.of("taskId", String.valueOf(TASK_ID)),
                List.of(), "将启动预检", "A", null, null, hash);
    }

    private static Task importTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setSettingsJson("{\"selectionInitialized\":true}");
        TaskItem a = new TaskItem();
        a.setDefCode("A");
        TaskItem b = new TaskItem();
        b.setDefCode("B");
        task.setItems(new java.util.ArrayList<>(List.of(a, b)));
        return task;
    }
}
