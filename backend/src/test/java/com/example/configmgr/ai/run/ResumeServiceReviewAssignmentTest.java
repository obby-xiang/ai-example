package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续跑侧 {@code start_review} 持久 PARK_FAILED 收敛与原生 CONFIRM 卡恢复：
 * 不重新开放失败卡、不生成旧宿主复核表、不触发成功 start_review 驱动的预检 fallback。
 */
class ResumeServiceReviewAssignmentTest {

    private static final String RUN_ID = "run-resume-review-action";

    private static final String SESSION_ID = "s-resume-review-action";

    private static final long TASK_ID = 42L;

    private static final String CALL_START_REVIEW = "call-start-review";

    private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n"
            + "</workspace_state>\n";

    private final TestRunStore store = new TestRunStore(true);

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

    private final ImportPrepareForm importPrepareForm = mock(ImportPrepareForm.class);

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    private final AtomicReference<String> resolvedText = new AtomicReference<>("{\"taskId\":\"42\",\"reviewerId\":\"102\","
            + "\"reviewerName\":\"复核人02\",\"reviewStatus\":\"PENDING_REVIEW\",\"currentStep\":\"REVIEW\","
            + "\"reviewPrecheckJobId\":\"88\"}");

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
                .thenReturn(this.resolvedText.get());
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.importPrepareForm.persistedParkFailed(anyString(), any())).thenReturn(false);
        when(this.importPrepareForm.parkIfDueAtUpload(anyString(), any(), anyList()))
                .thenReturn(ImportPrepareForm.ParkResult.NOT_DUE);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        when(this.chatService.systemPromptText(any())).thenReturn(SYSTEM_TEXT);
        when(this.chatService.workspaceStateText(any())).thenReturn("## 当前工作区状态\n<workspace_state>\n</workspace_state>\n");
        when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
                .thenAnswer(invocation -> new Prompt(invocation.<List<Message>>getArgument(3),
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
        this.service.setImportPrepareForm(this.importPrepareForm);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void parkFailedStartReviewReturnsStateUnknownWithoutDrivingModelOrReopeningCard() {
        seedSuspendedReviewRun(parkFailedStartReview());

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall failed = this.store.pending(RUN_ID, CALL_START_REVIEW);
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(failed.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(failed.isExecuted()).isFalse();
        assertThat(countHostReviewForms()).isZero();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.toolCallingManager, never()).resolvePending(anyString(), any(), any());
        verify(this.importPrepareForm, never()).parkIfDueAtUpload(anyString(), any(), anyList());

        ResumeService.ResumeResult again = this.service.resume(RUN_ID);
        assertThat(again.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void unreadablePersistedStartReviewStateFailsClosedAsStateUnknown() {
        seedSuspendedReviewRun(approvedStartReview());
        this.store.failPendingReadForStartReview = true;

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "STATE_UNKNOWN");
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void approvedStartReviewRestoresSameConfirmCardWithoutHostFormOrPrecheckFallback() {
        seedSuspendedReviewRun(approvedStartReview());

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED");
        verify(this.toolCallingManager).resolvePending(eq(RUN_ID), any(Prompt.class),
                org.mockito.ArgumentMatchers.argThat(pending -> pending != null
                        && CALL_START_REVIEW.equals(pending.getToolCallId())
                        && PendingToolCall.KIND_CONFIRM.equals(pending.getKind())));
        verify(this.chatService, times(1)).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(),
                any());
        assertThat(countHostReviewForms()).isZero();
        assertThat(this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && AiToolNames.START_REVIEW.equals(pending.getName()))
                .count()).isEqualTo(1);
        verify(this.importPrepareForm, never()).parkIfDueAtUpload(anyString(), any(), anyList());
    }

    private long countHostReviewForms() {
        return this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && pending.isHostIssued()
                        && "generative_form".equals(pending.getName()))
                .count();
    }

    private void seedSuspendedReviewRun(PendingToolCall startReview) {
        Task task = uploadTask();
        this.taskState.set(task);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, task.getStatus().name(), null).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("提交复核"))));
        snapshot.setInFlightToolCalls(new ArrayList<>(List.of(startReview)));
        this.store.save(snapshot);
        this.store.putPending(RUN_ID, startReview);
    }

    private static Task uploadTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.COMPLETED);
        task.setSettingsJson("{\"selectionInitialized\":true}");
        List<TaskItem> items = new ArrayList<>();
        for (String code : List.of("A", "B")) {
            TaskItem item = new TaskItem();
            item.setDefCode(code);
            items.add(item);
        }
        task.setItems(items);
        return task;
    }

    private static PendingToolCall approvedStartReview() {
        PendingToolCall startReview = startReviewPending();
        startReview.setStatus(PendingToolCall.APPROVED);
        startReview.setArguments("{\"reviewerId\":\"102\"}");
        return startReview;
    }

    private static PendingToolCall parkFailedStartReview() {
        PendingToolCall startReview = startReviewPending();
        startReview.setStatus(PendingToolCall.BLOCKED);
        startReview.setOutcome(ToolOutcome.FAILED.wire());
        startReview.setCode("HOST_FORM_PARK_FAILED");
        startReview.setExecuted(false);
        return startReview;
    }

    private static PendingToolCall startReviewPending() {
        PendingToolCall startReview = new PendingToolCall();
        startReview.setToolCallId(CALL_START_REVIEW);
        startReview.setName(AiToolNames.START_REVIEW);
        startReview.setType("function");
        startReview.setArguments("{}");
        startReview.setKind(PendingToolCall.KIND_CONFIRM);
        startReview.setStatus(PendingToolCall.PENDING);
        return startReview;
    }

    private static final class TestRunStore extends InMemoryRunStore {

        private boolean failPendingReadForStartReview;

        private TestRunStore(boolean deepCopyPending) {
            super(deepCopyPending);
        }

        @Override
        public PendingToolCall pendingLenient(String runId, String toolCallId) {
            if (this.failPendingReadForStartReview && CALL_START_REVIEW.equals(toolCallId)) {
                throw new IllegalStateException("simulated start_review pending read failure");
            }
            return super.pendingLenient(runId, toolCallId);
        }
    }
}
