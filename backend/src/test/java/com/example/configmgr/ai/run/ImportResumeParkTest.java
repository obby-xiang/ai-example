package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.HostFormParkFailedException;
import com.example.configmgr.ai.form.ImportDefinitionSelectionForm;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续跑侧 IMPORT 宿主顺序：选择提交 → 选择卡 → 准备卡；命中任一即不交棒模型。
 */
class ImportResumeParkTest {

    private static final String RUN_ID = "run-import-resume";

    private static final String SESSION_ID = "s-import-resume";

    private static final long TASK_ID = 42L;

    private static final String CALL_NAVIGATE = "call-nav-import";

    private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n"
            + "</workspace_state>\n";

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ResilientChatService chatService = mock(ResilientChatService.class);

    private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
        @Override
        public void execute(Runnable task) {
            task.run();
        }
    };

    private final AiProperties properties = new AiProperties();

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final TaskService taskService = mock(TaskService.class);

    private final ImportDefinitionSelectionForm importSelectionForm = mock(ImportDefinitionSelectionForm.class);

    private final ImportPrepareForm importPrepareForm = mock(ImportPrepareForm.class);

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    private ResumeService service;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        when(this.taskService.findByIdRaw(any())).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get())
                .filter(task -> task.getId() != null && task.getId().equals(invocation.getArgument(0))));
        when(this.taskService.findById(any())).thenAnswer(invocation -> this.taskState.get() != null
                && this.taskState.get().getId() != null
                && this.taskState.get().getId().equals(invocation.getArgument(0)) ? this.taskState.get() : null);
        when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
                .thenAnswer(invocation -> invocation.<PendingToolCall>getArgument(2).getResultText());
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        when(this.chatService.systemPromptText(any())).thenReturn(SYSTEM_TEXT);
        when(this.chatService.workspaceStateText(any())).thenReturn("## 当前工作区状态\n<workspace_state>\n</workspace_state>\n");
        when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
                .thenAnswer(invocation -> new Prompt(invocation.<List<org.springframework.ai.chat.messages.Message>>getArgument(3),
                        ToolCallingChatOptions.builder().build()));
        this.service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
                this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);
        RunContextRefresher refresher = new RunContextRefresher(this.taskService);
        RunStore owners = mock(RunStore.class);
        when(owners.snapshotOwner(anyString())).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
        refresher.setExportFilterDependencies(owners,
                mock(com.example.configmgr.export.filter.ExportFilterDraftStore.class),
                mock(com.example.configmgr.export.filter.ExportFilterConditionValidator.class));
        this.service.setContextRefresher(refresher);
        this.service.setTaskSlotResolver(new TaskSlotResolver(this.taskService));
        this.service.setImportDefinitionSelectionForm(this.importSelectionForm);
        this.service.setImportPrepareForm(this.importPrepareForm);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void submittedImportSelectionSavesAndParksPrecheckWithoutDrivingModel() {
        seedSuspendedImportRun();
        when(this.importSelectionForm.hasParkedSelectDefinitionsIfDue(eq(RUN_ID), any(AiContext.class), anyList(),
                anyList())).thenReturn(true);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("reason", "IMPORT_SELECT_SAVED_PRECHECK_PARKED");
        assertThat(result.body()).containsEntry("taskId", TASK_ID);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.importSelectionForm, never()).hasParkedIfDue(anyString(), any(), anyList(), anyList());
        verify(this.importPrepareForm, never()).parkIfDueAtUpload(anyString(), any(), anyList());
    }

    @Test
    void uploadSplitChecksSelectionBeforePrepareCardInOrder() {
        seedSuspendedImportRun();
        when(this.importSelectionForm.hasParkedIfDue(eq(RUN_ID), any(AiContext.class), anyList(), anyList()))
                .thenReturn(true);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("reason", "IMPORT_DEFINITION_FORM_PARKED");
        InOrder order = inOrder(this.importSelectionForm);
        order.verify(this.importSelectionForm).hasParkedSelectDefinitionsIfDue(anyString(), any(), anyList(), anyList());
        order.verify(this.importSelectionForm).hasParkedIfDue(anyString(), any(), anyList(), anyList());
        verify(this.importPrepareForm, never()).parkIfDueAtUpload(anyString(), any(), anyList());
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void initializedSelectionParksPrepareCardWithoutDrivingModel() {
        seedSuspendedImportRun();
        when(this.importPrepareForm.parkIfDueAtUpload(eq(RUN_ID), any(AiContext.class), anyList()))
                .thenReturn(ImportPrepareForm.ParkResult.PARKED);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("reason", "IMPORT_PRECHECK_CONFIRM_PARKED");
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void parkFailedInImportSelectionReturnsStateUnknownAndRestoresSuspended() {
        seedSuspendedImportRun();
        when(this.importSelectionForm.hasParkedSelectDefinitionsIfDue(eq(RUN_ID), any(AiContext.class), anyList(),
                anyList())).thenThrow(new HostFormParkFailedException(RUN_ID, TASK_ID, "start_precheck",
                "Import precheck confirmation could not be parked after definition save runId=" + RUN_ID));
        when(this.registry.find(RUN_ID)).thenReturn(this.emitter);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN");
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.emitter).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
                eq(Map.of("unconfirmed", true)));
    }

    @Test
    void importPrepareParkFailedReturnsStateUnknownAndRestoresSuspended() {
        seedSuspendedImportRun();
        when(this.importSelectionForm.hasParkedIfDue(eq(RUN_ID), any(AiContext.class), anyList(), anyList()))
                .thenReturn(false);
        when(this.importPrepareForm.parkIfDueAtUpload(eq(RUN_ID), any(AiContext.class), anyList()))
                .thenReturn(ImportPrepareForm.ParkResult.PARK_FAILED);
        when(this.registry.find(RUN_ID)).thenReturn(this.emitter);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN");
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.emitter).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
                eq(Map.of("unconfirmed", true)));
    }

    private void seedSuspendedImportRun() {
        this.taskState.set(importTask());
        PendingToolCall navigate = new PendingToolCall();
        navigate.setToolCallId(CALL_NAVIGATE);
        navigate.setName(RunContextRefresher.TOOL_NAVIGATE);
        navigate.setType("function");
        navigate.setArguments("{\"page\":\"import\",\"taskId\":" + TASK_ID + "}");
        navigate.setKind(PendingToolCall.KIND_FRONTEND);
        navigate.setStatus(PendingToolCall.FRONTEND_RESULT);
        navigate.setOutcome(ToolOutcome.OK.wire());
        navigate.setResultText("已打开导入向导");
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("tasks", null, null, null, null).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("帮我导入配置"))));
        snapshot.setInFlightToolCalls(new ArrayList<>(List.of(navigate)));
        this.store.save(snapshot);
        this.store.putPending(RUN_ID, navigate);
    }

    private static Task importTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setItems(new ArrayList<>());
        return task;
    }
}
