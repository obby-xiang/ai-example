package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.HostFormParkFailedException;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B1 真实首轮 {@code saveSuspended} 失败（pending 写入后 snapshot 写失败或 pending 写失败）后
 * snapshot 无 inFlight 的真实状态，经 {@link ResumeService} 必须稳定收敛为 STATE_UNKNOWN/不交棒。
 */
class StartReviewParkFailedResumeIntegrationTest {

    private static final String RUN_ID = "run-start-review-park-failed-real";

    private static final String SESSION_ID = "session-start-review-park-failed-real";

    private static final long TASK_ID = 61L;

    private static final String CALL_ID = "call-review-1";

    private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n"
            + "</workspace_state>\n";

    private final ScenarioStore store = new ScenarioStore(true);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final AiProperties properties = new AiProperties();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ResilientChatService chatService = mock(ResilientChatService.class);

    private final SpToolCallingManager resumeToolManager = mock(SpToolCallingManager.class);

    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
        @Override
        public void execute(Runnable task) {
            task.run();
        }
    };

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final TaskService taskService = mock(TaskService.class);

    private final ImportPrepareForm importPrepareForm = mock(ImportPrepareForm.class);

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    private final AtomicReference<String> resolvedText = new AtomicReference<>("普通工具结果");

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final AtomicReference<CancellationRegistry.CancelState> cancelState =
            new AtomicReference<>(CancellationRegistry.CancelState.NOT_CANCELLED);

    private RequestContextUtils.SafeCloseable identity;

    private SpToolCallingManager firstRoundManager;

    private ResumeService resumeService;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        when(this.taskService.findByIdRaw(any())).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get())
                .filter(task -> task.getId() != null && task.getId().equals(invocation.getArgument(0))));
        when(this.taskService.findById(any())).thenAnswer(invocation -> this.taskState.get() != null
                && this.taskState.get().getId() != null
                && this.taskState.get().getId().equals(invocation.getArgument(0)) ? this.taskState.get() : null);
        when(this.resumeToolManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
                .thenReturn(this.resolvedText.get());
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.importPrepareForm.persistedParkFailed(anyString(), any())).thenReturn(false);
        when(this.importPrepareForm.parkIfDueAtUpload(anyString(), any(), anyList()))
                .thenReturn(ImportPrepareForm.ParkResult.NOT_DUE);
        when(this.cancellations.cancelState(anyString())).thenAnswer(invocation -> this.cancelState.get());
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        when(this.chatService.systemPromptText(any())).thenReturn(SYSTEM_TEXT);
        when(this.chatService.workspaceStateText(any()))
                .thenReturn("## 当前工作区状态\n<workspace_state>\n</workspace_state>\n");
        when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
                .thenAnswer(invocation -> new Prompt(invocation.<List<Message>>getArgument(3),
                        ToolCallingChatOptions.builder().build()));
        this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.chatService,
                this.resumeToolManager, this.executor, this.properties, this.cancellations, this.limiter);
        RunContextRefresher refresher = new RunContextRefresher(this.taskService);
        RunStore owners = mock(RunStore.class);
        when(owners.snapshotOwner(anyString())).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
        refresher.setExportFilterDependencies(owners,
                mock(com.example.configmgr.export.filter.ExportFilterDraftStore.class),
                mock(com.example.configmgr.export.filter.ExportFilterConditionValidator.class));
        this.resumeService.setContextRefresher(refresher);
        this.resumeService.setTaskSlotResolver(new TaskSlotResolver(this.taskService));
        this.resumeService.setImportPrepareForm(this.importPrepareForm);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(eq(AiToolNames.START_REVIEW))).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(this.toolRegistry.riskOf(org.mockito.ArgumentMatchers.argThat(
                name -> name != null && !AiToolNames.START_REVIEW.equals(name)))).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(anyString())).thenReturn(ToolMeta.Category.W);
        com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
        this.firstRoundManager = new SpToolCallingManager(this.store, this.registry, mock(ConfirmGate.class),
                this.toolRegistry, this.codec, mock(ToolActivityBeacon.class), this.cancellations, this.limiter,
                List.of(), null, null, null, null, this.properties, null);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void realFirstRoundSnapshotWriteFailureLeavesNoInFlightAndResumeFailsClosedRepeatedly() {
        simulateFailedFirstRound(false, false);

        RunSnapshot afterFailure = this.store.get(RUN_ID);
        assertFailedSuspendedInFlight(afterFailure);
        assertThat(this.store.pendingLenient(RUN_ID, CALL_ID)).isNotNull();
        assertThat(historyContainsStartReview()).isFalse();

        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        PendingToolCall failed = this.store.pending(RUN_ID, CALL_ID);
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(failed.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(failed.isExecuted()).isFalse();
        assertThat(countStartReviewPendings()).isEqualTo(1);
        assertNoSecondCard();
        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(this.store.pending(RUN_ID, CALL_ID).isExecuted()).isFalse();
        assertNoSecondCard();
    }

    @Test
    void realFirstRoundPendingWriteFailureWithMissingPendingAndNoInFlightFailsClosed() {
        simulateFailedFirstRound(true, false);

        RunSnapshot afterFailure = this.store.get(RUN_ID);
        assertFailedSuspendedInFlight(afterFailure);
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(historyContainsStartReview()).as("不得靠无配对历史写补救").isFalse();
        this.store.resetPendingPuts();

        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(historyContainsStartReview()).isFalse();
        assertNoSecondCard();
        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(historyContainsStartReview()).isFalse();
        assertNoSecondCard();
    }

    @Test
    void historySnapshotWriteFailureStillRestoresFailedInFlightAndFailsClosed() {
        boolean restored = simulateFailedFirstRound(true, false, true);

        assertThat(restored).as("同一受守卫快照写成功，普通历史写失败不影响恢复").isTrue();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(historyContainsStartReview()).isFalse();
        this.store.resetPendingPuts();

        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(historyContainsStartReview()).isFalse();
        assertNoSecondCard();
        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.getPendingPuts()).isZero();
        assertNoSecondCard();
    }

    @Test
    void snapshotWriteFailureAfterPendingAndConvergenceFailuresDoesNotHandOffToModel() {
        boolean restored = simulateFailedFirstRound(true, true);

        assertThat(restored).as("模拟同一受守卫快照写失败").isFalse();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).isEmpty();
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(historyContainsStartReview()).isFalse();
        this.store.resetPendingPuts();

        ResumeService.ResumeResult normal = this.resumeService.resume(RUN_ID);
        assertThat(normal.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_RUNNING);
        assertThat(normal.body()).containsEntry("resumed", false);
        assertNoModelDriveOrPendingWrites();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);

        ResumeService.ResumeResult takeover = this.resumeService.resume(RUN_ID, true);
        assertThat(takeover.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_RUNNING);
        assertThat(takeover.body()).containsEntry("resumed", false);
        assertNoModelDriveOrPendingWrites();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);

        assertThat(this.resumeService.resume(RUN_ID).outcome()).isEqualTo(ResumeService.Outcome.ALREADY_RUNNING);
        assertNoModelDriveOrPendingWrites();
        assertNoSecondCard();
        assertThat(this.store.getPendingPuts()).isZero();
    }

    @Test
    void snapshotWriteFailureWithReadableParkFailedPendingStillFailsClosedAsStateUnknown() {
        boolean restored = simulateFailedFirstRound(false, true);

        assertThat(restored).as("模拟同一受守卫快照写失败").isFalse();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).isEmpty();
        PendingToolCall failed = this.store.pending(RUN_ID, CALL_ID);
        assertThat(failed).isNotNull();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(failed.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(failed.isExecuted()).isFalse();
        assertThat(historyContainsStartReview()).isFalse();
        this.store.resetPendingPuts();

        this.store.setFailStatusWrites(true);
        assertStateUnknownWithoutDrive();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertNoSecondCard();
        assertStateUnknownWithoutDrive();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.store.getPendingPuts()).isZero();

        this.store.setFailStatusWrites(false);
        assertStateUnknownWithoutDrive();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertNoSecondCard();
    }

    @Test
    void runningSnapshotWithReadableFailedStartReviewInFlightFailsClosedAsStateUnknown() {
        this.taskState.set(uploadTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("提交复核"))));
        PendingToolCall failedInFlight = pending(CALL_ID, AiToolNames.START_REVIEW,
                PendingToolCall.KIND_CONFIRM, PendingToolCall.BLOCKED, "{}");
        failedInFlight.setOutcome(ToolOutcome.FAILED.wire());
        failedInFlight.setCode("HOST_FORM_PARK_FAILED");
        failedInFlight.setExecuted(false);
        snapshot.setInFlightToolCalls(new ArrayList<>(List.of(failedInFlight)));
        this.store.save(snapshot);
        this.store.resetPendingPuts();

        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.getPendingPuts()).isZero();
        assertNoSecondCard();
        assertStateUnknownWithoutDrive();
        assertFailedSuspendedInFlight(this.store.get(RUN_ID));
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(historyContainsStartReview()).isFalse();
        assertNoSecondCard();
    }

    @Test
    void staleZombieRunningWithoutProvableFactsFailsClosedWithoutHandoff() {
        boolean restored = simulateFailedFirstRound(true, true);

        assertThat(restored).as("全写失败保持旧 RUNNING").isFalse();
        RunSnapshot stale = this.store.get(RUN_ID);
        stale.setUpdatedAtMs(System.currentTimeMillis() - Duration.ofMinutes(10).toMillis());
        this.store.resetPendingPuts();

        ResumeService.ResumeResult normal = this.resumeService.resume(RUN_ID);
        assertThat(normal.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_RUNNING);
        assertThat(normal.body()).containsEntry("resumed", false);
        assertNoModelDriveOrPendingWrites();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);

        ResumeService.ResumeResult takeover = this.resumeService.resume(RUN_ID, true);
        assertThat(takeover.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(takeover.body()).containsEntry("resumed", false)
                .containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertNoModelDriveOrPendingWrites();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).isEmpty();
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(historyContainsStartReview()).isFalse();
        assertNoSecondCard();
    }

    @Test
    void staleZombieRunningWithNormalInFlightStillTakesOverAndDrives() {
        this.taskState.set(uploadTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("继续"))));
        PendingToolCall normal = pending("call-check-job", AiToolNames.GET_WORKSPACE_STATE,
                PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING, "{}");
        snapshot.setInFlightToolCalls(new ArrayList<>(List.of(normal)));
        this.store.save(snapshot);
        this.store.putPending(RUN_ID, normal);
        snapshot.setUpdatedAtMs(System.currentTimeMillis() - Duration.ofMinutes(10).toMillis());
        this.resolvedText.set("作业正在执行");

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID, true);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).containsEntry("zombieTakeover", true);
        verify(this.resumeToolManager).resolvePending(eq(RUN_ID), any(Prompt.class),
                org.mockito.ArgumentMatchers.argThat(pending -> pending != null
                        && "call-check-job".equals(pending.getToolCallId())));
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    @Test
    void missingPendingWithStartReviewInFlightAlsoFailsClosedInsteadOfRebuilding() {
        seedSuspendedRun(List.of(pending("call-start-review", AiToolNames.START_REVIEW,
                PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING, "{}")), false);

        assertStateUnknownWithoutDrive();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertNoSecondCard();
        assertStateUnknownWithoutDrive();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
    }

    @Test
    void cancelledFailedResumeReturnsAlreadyCancelledWithoutDriveOrSecondCard() {
        simulateFailedFirstRound(true, false);
        this.cancelState.set(CancellationRegistry.CancelState.CANCELLED);

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_CANCELLED);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "ALREADY_CANCELLED");
        assertNoModelDriveOrPendingWrites();
        assertNoSecondCard();
    }

    @Test
    void normalSuspendedPendingStillResumesAndDrivesControlPath() {
        PendingToolCall normal = pending("call-check-job", AiToolNames.GET_WORKSPACE_STATE,
                PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING, "{}");
        seedSuspendedRun(List.of(normal), true);
        this.resolvedText.set("作业正在执行");

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "STATE_UNKNOWN");
        verify(this.resumeToolManager).resolvePending(eq(RUN_ID), any(Prompt.class),
                org.mockito.ArgumentMatchers.argThat(pending -> pending != null
                        && "call-check-job".equals(pending.getToolCallId())));
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    @Test
    void suspendedWithoutStartReviewHistoryStillResumesAndDrivesControlPath() {
        seedSuspendedRunWithHistory(List.of(
                new SystemMessage(SYSTEM_TEXT),
                new UserMessage("继续")));

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "STATE_UNKNOWN");
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    @Test
    void suspendedWithOtherToolHistoryStillResumesAndDrivesControlPath() {
        seedSuspendedRunWithHistory(List.of(
                new SystemMessage(SYSTEM_TEXT),
                new UserMessage("继续"),
                AssistantMessage.builder()
                        .toolCalls(List.of(new AssistantMessage.ToolCall("call-other", "function",
                                AiToolNames.GET_WORKSPACE_STATE, "{}")))
                        .build()));

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "STATE_UNKNOWN");
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    @Test
    void suspendedWithOldStartReviewHistoryBeforeLastUserStillResumesAndDrivesControlPath() {
        seedSuspendedRunWithHistory(List.of(
                new SystemMessage(SYSTEM_TEXT),
                new UserMessage("上一轮"),
                AssistantMessage.builder()
                        .toolCalls(List.of(new AssistantMessage.ToolCall("call-old-review", "function",
                                AiToolNames.START_REVIEW, "{}")))
                        .build(),
                new UserMessage("继续")));

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "STATE_UNKNOWN");
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    private void assertStateUnknownWithoutDrive() {
        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);
        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertNoModelDriveOrPendingWrites();
    }

    private void assertNoModelDriveOrPendingWrites() {
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.resumeToolManager, never()).resolvePending(anyString(), any(), any());
        verify(this.importPrepareForm, never()).parkIfDueAtUpload(anyString(), any(), anyList());
    }

    private void assertFailedSuspendedInFlight(RunSnapshot snapshot) {
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(snapshot.getInFlightToolCalls()).hasSize(1);
        PendingToolCall failed = snapshot.getInFlightToolCalls().getFirst();
        assertThat(failed.getToolCallId()).isEqualTo(CALL_ID);
        assertThat(failed.getName()).isEqualTo(AiToolNames.START_REVIEW);
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(failed.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(failed.isExecuted()).isFalse();
    }

    private boolean historyContainsStartReview() {
        List<Message> history = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
        return history.stream().anyMatch(message -> message instanceof AssistantMessage assistant
                && assistant.getToolCalls() != null
                && assistant.getToolCalls().stream().anyMatch(call -> call != null
                        && AiToolNames.START_REVIEW.equals(call.name())));
    }

    private boolean simulateFailedFirstRound(boolean rejectPendingWrite, boolean failStatusWrite) {
        return simulateFailedFirstRound(rejectPendingWrite, failStatusWrite, false);
    }

    private boolean simulateFailedFirstRound(boolean rejectPendingWrite, boolean failStatusWrite,
                                             boolean failHistorySaveDuringFailure) {
        this.taskState.set(uploadTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("提交复核"))));
        snapshot.setInFlightToolCalls(new ArrayList<>());
        this.store.save(snapshot);
        this.store.setModes(true, rejectPendingWrite);
        this.store.setFailHistorySaves(failHistorySaveDuringFailure);

        Throwable thrown = catchThrowable(() -> this.firstRoundManager.executeToolCalls(prompt(),
                new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function",
                                AiToolNames.START_REVIEW, "{}")))
                        .build())))));
        assertThat(thrown).isInstanceOf(HostFormParkFailedException.class);
        this.store.setModes(false, false);
        this.store.setFailHistorySaves(false);

        this.store.setFailStatusWrites(failStatusWrite);
        boolean restored = ResilientChatService.keepSuspendedAfterParkFailure(this.store, RUN_ID,
                (HostFormParkFailedException) thrown);
        this.store.setFailStatusWrites(false);
        return restored;
    }

    private void seedSuspendedRunWithHistory(List<Message> history) {
        seedSuspendedRun(List.of(), false, history);
    }

    private void seedSuspendedRun(List<PendingToolCall> inFlight, boolean writePendings) {
        seedSuspendedRun(inFlight, writePendings, List.of(
                new SystemMessage(SYSTEM_TEXT), new UserMessage("继续")));
    }

    private void seedSuspendedRun(List<PendingToolCall> inFlight, boolean writePendings, List<Message> history) {
        this.taskState.set(uploadTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(history));
        snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
        this.store.save(snapshot);
        if (writePendings) {
            for (PendingToolCall pending : inFlight) {
                this.store.putPending(RUN_ID, pending);
            }
        }
    }

    private long countStartReviewPendings() {
        return this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && AiToolNames.START_REVIEW.equals(pending.getName()))
                .count();
    }

    private void assertNoSecondCard() {
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.GENERATIVE_FORM.equals(pending.getName()));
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

    private static PendingToolCall pending(String toolCallId, String name, String kind, String status,
                                           String arguments) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(name);
        pending.setType("function");
        pending.setArguments(arguments);
        pending.setKind(kind);
        pending.setStatus(status);
        return pending;
    }

    private static Prompt prompt() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        return new Prompt(List.of(new UserMessage("提交复核")), options);
    }

    private static final class ScenarioStore extends InMemoryRunStore {

        private boolean failSaveSuspendedSnapshot;

        private boolean rejectStartReviewPendingWrites;

        private boolean failStatusWrites;

        private boolean failHistorySaves;

        private final AtomicInteger pendingPutCount = new AtomicInteger();

        private ScenarioStore(boolean deepCopyPending) {
            super(deepCopyPending);
        }

        private void setModes(boolean failSnapshot, boolean rejectStartReviewPuts) {
            this.failSaveSuspendedSnapshot = failSnapshot;
            this.rejectStartReviewPendingWrites = rejectStartReviewPuts;
        }

        private void setFailStatusWrites(boolean failStatus) {
            this.failStatusWrites = failStatus;
        }

        private void setFailHistorySaves(boolean failHistory) {
            this.failHistorySaves = failHistory;
        }

        @Override
        public void save(RunSnapshot snapshot) {
            if (this.failHistorySaves && snapshot.getMessageJson().stream()
                    .anyMatch(json -> json != null && json.contains(AiToolNames.START_REVIEW))) {
                throw new IllegalStateException("simulated snapshot history save failure");
            }
            super.save(snapshot);
        }

        private void resetPendingPuts() {
            this.pendingPutCount.set(0);
        }

        private int getPendingPuts() {
            return this.pendingPutCount.get();
        }

        @Override
        public boolean isStatusSavedUnlessCancelled(RunSnapshot snapshot) {
            if (this.failStatusWrites) {
                snapshot.setStatus(RunSnapshot.RUNNING);
                snapshot.setInFlightToolCalls(new ArrayList<>());
                throw new IllegalStateException("simulated suspended snapshot write failure");
            }
            return super.isStatusSavedUnlessCancelled(snapshot);
        }

        @Override
        public void putPending(String runId, PendingToolCall pending) {
            this.pendingPutCount.incrementAndGet();
            if (this.rejectStartReviewPendingWrites && pending != null
                    && AiToolNames.START_REVIEW.equals(pending.getName())) {
                throw new IllegalStateException("simulated start_review pending write failure");
            }
            super.putPending(runId, pending);
        }

        @Override
        public void saveSuspended(String runId, String assistantContent, String fullText,
                                  List<PendingToolCall> items, List<Message> history, MessageJsonCodec codec,
                                  Map<String, Object> assistantMetadata) {
            if (this.failSaveSuspendedSnapshot) {
                for (PendingToolCall item : items) {
                    if (item != null && PendingToolCall.PENDING.equals(item.getStatus())) {
                        item.setRequestedAtMs(System.currentTimeMillis());
                        putPending(runId, item);
                    }
                }
                throw new IllegalStateException("simulated snapshot save failure after pending write");
            }
            super.saveSuspended(runId, assistantContent, fullText, items, history, codec, assistantMetadata);
        }
    }
}
