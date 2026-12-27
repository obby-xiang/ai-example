package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.ReviewService;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续跑侧复核人表单纯挂起：settled start_review 到批间交棒点后由宿主重新读取最新 PRECHECK 再挂卡，
 * 不重复分配也不驱动模型。
 */
class ResumeServiceReviewAssignmentTest {

    private static final String RUN_ID = "run-resume-review-assign";

    private static final String SESSION_ID = "s-resume-review-assign";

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

    private final ReviewService reviewService = mock(ReviewService.class);

    private final ConfirmGate confirmGate = mock(ConfirmGate.class);

    private final JobService jobService = mock(JobService.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private ReviewAssignmentForm reviewAssignmentForm;

    private ImportPrepareForm importPrepareForm;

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
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(new Job());
        Reviewer reviewer = new Reviewer();
        reviewer.setId("102");
        reviewer.setName("复核人02");
        when(this.reviewService.listReviewers()).thenReturn(List.of(reviewer));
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
        this.reviewAssignmentForm = new ReviewAssignmentForm(this.store, this.registry, this.confirmGate,
                this.codec, this.properties, this.reviewService);
        this.service.setReviewAssignmentForm(this.reviewAssignmentForm);
        this.importPrepareForm = new ImportPrepareForm(this.store, this.registry, this.confirmGate, this.codec,
                this.properties, this.taskService, this.jobService, this.preflight);
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(new ToolPreflightService.PreflightReport(true, Map.of("taskId", String.valueOf(TASK_ID)),
                        List.of(), "将准备预检", "A", null, null, "prep-hash"));
        this.service.setImportPrepareForm(this.importPrepareForm);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void settledStartReviewInResumeBatchParksReviewerFormWithoutDrivingModel() {
        seedSuspendedReviewRun();

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED");
        assertThat(result.body()).containsEntry("taskId", TASK_ID);
        PendingToolCall hostForm = this.store.pending(RUN_ID,
                ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(hostForm).isNotNull();
        assertThat(hostForm.isHostIssued()).isTrue();
        assertThat(hostForm.getName()).isEqualTo("generative_form");
        assertThat(hostForm.getArguments()).contains("\"purpose\":\"ASSIGN_REVIEWER\"")
                .contains("\"reviewerId\"").contains("\"102\"");
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        assertThat(this.store.pending(RUN_ID, CALL_START_REVIEW).getStatus()).isEqualTo(PendingToolCall.EXECUTED);
    }

    @Test
    void resumeNeverAssignsReviewerOrWritesTaskDirectly() {
        seedSuspendedReviewRun();

        this.service.resume(RUN_ID);

        verify(this.taskService, never()).lockForUpdate(any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void resumeDoesNotParkWhenStartReviewFailed() {
        PendingToolCall failed = settledStartReview();
        failed.setOutcome(ToolOutcome.FAILED.wire());
        assertResumeDrivesWithoutReviewPark(List.of(failed));
    }

    @Test
    void resumeDoesNotParkWhenStartReviewCancelled() {
        PendingToolCall cancelled = settledStartReview();
        cancelled.setStatus(PendingToolCall.CANCELLED);
        cancelled.setOutcome(ToolOutcome.CANCELLED.wire());
        assertResumeDrivesWithoutReviewPark(List.of(cancelled));
    }

    @Test
    void resumeDoesNotParkWhenPrecheckUnassignableFromDriftOrExpiry() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        assertResumeDrivesWithoutReviewPark(List.of(settledStartReview()));
    }

    @Test
    void resumePropagatesPrecheckInfrastructureFailureWithoutDrivingModel() {
        seedSuspendedReviewRun();
        when(this.reviewService.assignablePrecheckForReview(TASK_ID))
                .thenThrow(new IllegalStateException("precheck storage unavailable"));

        assertThatThrownBy(() -> this.service.resume(RUN_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("precheck storage unavailable");

        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
    }

    @Test
    void resumePropagatesReviewerCandidateReadFailureWithoutDrivingModel() {
        seedSuspendedReviewRun();
        when(this.reviewService.listReviewers())
                .thenThrow(new IllegalStateException("reviewer config unavailable"));

        assertThatThrownBy(() -> this.service.resume(RUN_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("reviewer config unavailable");

        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
    }

    @Test
    void resumeDoesNotDuplicateAlreadySubmittedHostReviewForm() {
        PendingToolCall submitted = hostReviewForm();
        submitted.setStatus(PendingToolCall.FRONTEND_RESULT);
        submitted.setOutcome(ToolOutcome.OK.wire());
        submitted.setResultText("{\"reviewerId\":\"102\",\"reviewerName\":\"复核人02\","
                + "\"currentStep\":\"REVIEW\",\"reviewStatus\":\"PENDING_REVIEW\"}");
        seedSuspendedReviewRun(List.of(settledStartReview(), submitted));

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED");
        PendingToolCall stored = this.store.pending(RUN_ID, submitted.getToolCallId());
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(stored.getResultText()).contains("\"reviewerName\":\"复核人02\"");
        assertThat(countHostReviewForms()).isEqualTo(1);
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    @Test
    void pendingHostReviewFormBlocksResumeWithoutDuplicatingOrClearingPending() {
        PendingToolCall pendingForm = hostReviewForm();
        pendingForm.setStatus(PendingToolCall.PENDING);
        seedSuspendedReviewRun(List.of(pendingForm));

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
        assertThat(result.body()).containsEntry("reason", "PENDING_UNRESOLVED");
        PendingToolCall stored = this.store.pending(RUN_ID, pendingForm.getToolCallId());
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(stored.getResultText()).isNull();
        assertThat(countHostReviewForms()).isEqualTo(1);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void validCurrentPrecheckParksReviewFormBeforePrecheckFallbackOnUploadTask() {
        seedUploadReviewRun(List.of(settledStartReview()));

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED");
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNotNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
    }

    @Test
    void rejectedOldPrecheckFallsBackToPrecheckConfirmCardOnUploadTask() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        seedUploadReviewRun(List.of(settledStartReview()));

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("reason", "IMPORT_PRECHECK_CONFIRM_PARKED");
        PendingToolCall precheck = this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(precheck).isNotNull();
        assertThat(precheck.isHostIssued()).isTrue();
        assertThat(precheck.getName()).isEqualTo(AiToolNames.START_PRECHECK);
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void failedStartReviewDoesNotParkPrecheckCardOnUploadTask() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        PendingToolCall failed = settledStartReview();
        failed.setOutcome(ToolOutcome.FAILED.wire());
        seedUploadReviewRun(List.of(failed));

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED")
                .doesNotContainEntry("reason", "IMPORT_PRECHECK_CONFIRM_PARKED");
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void cancelledStartReviewDoesNotParkPrecheckCardOnUploadTask() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        PendingToolCall cancelled = settledStartReview();
        cancelled.setStatus(PendingToolCall.CANCELLED);
        cancelled.setOutcome(ToolOutcome.CANCELLED.wire());
        seedUploadReviewRun(List.of(cancelled));

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED")
                .doesNotContainEntry("reason", "IMPORT_PRECHECK_CONFIRM_PARKED");
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormParkFailedFailsClosedOnUploadTaskWithoutPrecheckFallback() {
        seedUploadReviewRun(List.of(settledStartReview()));
        this.store.failHostFormPark = true;

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        PendingToolCall review = this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(review).isNotNull();
        assertThat(review.isHostIssued()).isTrue();
        assertThat(review.getName()).isEqualTo(AiToolNames.GENERATIVE_FORM);
        assertThat(review.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(review.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(review.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(review.isExecuted()).isFalse();
        assertThat(review.getResultText()).contains("表单未能打开");
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .filteredOn(pending -> pending != null && pending.isHostIssued())
                .hasSize(1);
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && PendingToolCall.PENDING.equals(pending.getStatus()));
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.START_PRECHECK.equals(pending.getName()));
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
        // B1 review-form 同源收敛：快照保持/恢复 SUSPENDED，重复手动 resume 仍 503 STATE_UNKNOWN（不得 ALREADY_RUNNING）
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        ResumeService.ResumeResult again = this.service.resume(RUN_ID);
        assertThat(again.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(again.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void reviewFormParkFailureDeliversRecoverableUnknownOutcomeToCurrentEmitter() {
        seedUploadReviewRun(List.of(settledStartReview()));
        this.store.failHostFormPark = true;
        when(this.registry.find(RUN_ID)).thenReturn(this.emitter);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        verify(this.emitter).unresolvedEnding(eq(ErrorCodes.AI_REDIS_UNAVAILABLE), anyString(),
                eq(Map.of("unconfirmed", true)));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void reviewFormParkFailedWithMissingPendingFailsClosedWithoutFallback() {
        seedUploadReviewRun(List.of(settledStartReview()));
        this.store.failHostFormPark = true;

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        PendingToolCall review = this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(review).isNotNull();
        assertThat(review.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(review.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(review.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.START_PRECHECK.equals(pending.getName()));
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormTopPendingReadFailureFailsClosedWithoutFallback() {
        seedUploadReviewRun(List.of(settledStartReview()));
        this.store.pendingReadThrowsForHostReview = true;

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued());
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormExistingFailedPendingReadUnknownFailsClosedWithoutFallback() {
        seedUploadReviewRun(List.of(settledStartReview()));
        PendingToolCall failed = hostReviewForm();
        failed.setStatus(PendingToolCall.BLOCKED);
        failed.setOutcome(ToolOutcome.FAILED.wire());
        failed.setCode("HOST_FORM_PARK_FAILED");
        failed.setReason("表单未能打开，本次未执行；请稍后重试。");
        failed.setResultText("表单未能打开，本次未执行；请稍后重试。");
        this.store.putPending(RUN_ID, failed);
        this.store.pendingReadThrowsForHostReview = true;

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(this.store.pendingsLenient(RUN_ID))
                .filteredOn(pending -> pending != null && pending.isHostIssued())
                .hasSize(1)
                .allSatisfy(pending -> {
                    assertThat(pending.getName()).isEqualTo(AiToolNames.GENERATIVE_FORM);
                    assertThat(pending.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
                    assertThat(pending.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
                    assertThat(pending.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
                });
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.START_PRECHECK.equals(pending.getName()));
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void precheckParkFailedFailsClosedOnUploadTask() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        seedUploadReviewRun(List.of(settledStartReview()));
        this.store.failHostFormPark = true;

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        PendingToolCall precheck = this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(precheck).isNotNull();
        assertThat(precheck.isHostIssued()).isTrue();
        assertThat(precheck.getName()).isEqualTo(AiToolNames.START_PRECHECK);
        assertThat(precheck.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(precheck.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(precheck.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(precheck.isExecuted()).isFalse();
        assertThat(precheck.getResultText()).contains("表单未能打开");
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .filteredOn(pending -> pending != null && pending.isHostIssued())
                .hasSize(1);
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && PendingToolCall.PENDING.equals(pending.getStatus()));
        verify(this.preflight, times(1)).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
        // B1 导入路径同源收敛：快照 SUSPENDED，重复手动 resume 仍 503 STATE_UNKNOWN（不得交棒模型）
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        ResumeService.ResumeResult again = this.service.resume(RUN_ID);
        assertThat(again.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(again.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID)).getCode())
                .isEqualTo("HOST_FORM_PARK_FAILED");
        verify(this.preflight, times(1)).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void persistedPrecheckParkFailureWithoutInFlightStillFailsClosedOnRepeatedResume() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        seedUploadReviewRun(List.of());
        PendingToolCall failed = new PendingToolCall();
        failed.setToolCallId(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        failed.setName(AiToolNames.START_PRECHECK);
        failed.setType("function");
        failed.setArguments("{\"taskId\":" + TASK_ID + "}");
        failed.setKind(PendingToolCall.KIND_CONFIRM);
        failed.setHostIssued(true);
        failed.setStatus(PendingToolCall.BLOCKED);
        failed.setOutcome(ToolOutcome.FAILED.wire());
        failed.setCode("HOST_FORM_PARK_FAILED");
        failed.setReason("表单未能打开，本次未执行；请稍后重试。");
        failed.setResultText("表单未能打开，本次未执行；请稍后重试。");
        this.store.putPending(RUN_ID, failed);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall precheck = this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(precheck.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(precheck.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());

        ResumeService.ResumeResult again = this.service.resume(RUN_ID);

        assertThat(again.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(again.body()).containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("resumed", false)
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void existingPrecheckPendingIsNotDuplicatedOnUploadTask() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        seedUploadReviewRun(List.of(settledStartReview()));
        PendingToolCall existing = new PendingToolCall();
        existing.setToolCallId(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        existing.setName(AiToolNames.START_PRECHECK);
        existing.setType("function");
        existing.setArguments("{\"taskId\":" + TASK_ID + "}");
        existing.setKind(PendingToolCall.KIND_CONFIRM);
        existing.setStatus(PendingToolCall.PENDING);
        existing.setHostIssued(true);
        this.store.putPending(RUN_ID, existing);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
        assertThat(result.body()).containsEntry("reason", "PENDING_UNRESOLVED");
        long precheckCards = this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.START_PRECHECK.equals(pending.getName()))
                .count();
        assertThat(precheckCards).isEqualTo(1);
        assertThat(this.store.pending(RUN_ID, existing.getToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void noStartReviewOnCompletedUploadTaskDoesNotTriggerPrecheckFallback() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        seedUploadReviewRun(List.of());

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED")
                .doesNotContainEntry("reason", "IMPORT_PRECHECK_CONFIRM_PARKED");
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    private void seedUploadReviewRun(List<PendingToolCall> inFlight) {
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
        snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
        this.store.save(snapshot);
        for (PendingToolCall pending : inFlight) {
            this.store.putPending(RUN_ID, pending);
        }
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

    private void assertResumeDrivesWithoutReviewPark(List<PendingToolCall> inFlight) {
        seedSuspendedReviewRun(inFlight);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "REVIEW_ASSIGNMENT_FORM_PARKED");
        assertThat(this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    private long countHostReviewForms() {
        return this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && pending.isHostIssued()
                        && "generative_form".equals(pending.getName()))
                .count();
    }

    private void seedSuspendedReviewRun() {
        seedSuspendedReviewRun(List.of(settledStartReview()));
    }

    private void seedSuspendedReviewRun(List<PendingToolCall> inFlight) {
        this.taskState.set(importTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", null).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("提交复核"))));
        snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
        this.store.save(snapshot);
        for (PendingToolCall pending : inFlight) {
            this.store.putPending(RUN_ID, pending);
        }
    }

    private static PendingToolCall settledStartReview() {
        PendingToolCall startReview = new PendingToolCall();
        startReview.setToolCallId(CALL_START_REVIEW);
        startReview.setName(AiToolNames.START_REVIEW);
        startReview.setType("function");
        startReview.setArguments("{}");
        startReview.setKind(PendingToolCall.KIND_BACKEND);
        startReview.setStatus(PendingToolCall.EXECUTED);
        startReview.setOutcome(ToolOutcome.OK.wire());
        startReview.setExecuted(true);
        startReview.setResultText("已收到提交复核请求");
        return startReview;
    }

    private static PendingToolCall hostReviewForm() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        pending.setName(AiToolNames.GENERATIVE_FORM);
        pending.setType("function");
        pending.setArguments("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\","
                + "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
                + "\"required\":true,\"options\":[{\"value\":\"102\",\"label\":\"复核人02\"}]}]}}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setHostIssued(true);
        return pending;
    }

    private static Task importTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("PRECHECK");
        task.setStatus(Task.TaskStatus.COMPLETED);
        task.setItems(new ArrayList<>());
        return task;
    }

    private static final class TestRunStore extends InMemoryRunStore {

        private boolean failHostFormPark;

        private boolean pendingReadThrowsForHostReview;

        private TestRunStore(boolean deepCopyPending) {
            super(deepCopyPending);
        }

        @Override
        public PendingToolCall pending(String runId, String toolCallId) {
            if (isHostReviewToolCall(toolCallId) && this.pendingReadThrowsForHostReview) {
                throw new IllegalStateException("simulated strict pending read failure");
            }
            return super.pending(runId, toolCallId);
        }

        @Override
        public PendingToolCall pendingLenient(String runId, String toolCallId) {
            if (isHostReviewToolCall(toolCallId) && this.pendingReadThrowsForHostReview) {
                return null;
            }
            return super.pendingLenient(runId, toolCallId);
        }

        private static boolean isHostReviewToolCall(String toolCallId) {
            return toolCallId != null && toolCallId.startsWith(ReviewAssignmentForm.TOOL_CALL_ID_PREFIX);
        }

        @Override
        public void saveSuspended(String runId, String assistantContent, String fullText,
                                  List<PendingToolCall> items, List<Message> history, MessageJsonCodec codec,
                                  Map<String, Object> assistantMetadata) {
            if (this.failHostFormPark && items.stream().anyMatch(item -> item != null && item.isHostIssued())) {
                throw new IllegalStateException("simulated host form park snapshot write failure");
            }
            super.saveSuspended(runId, assistantContent, fullText, items, history, codec, assistantMetadata);
        }
    }
}
