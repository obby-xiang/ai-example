package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.HostFormParkFailedException;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.ReasoningOrigin;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StreamViolationException;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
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
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpToolCallingManagerReviewAssignmentTest {

    private static final String RUN_ID = "run-first-round-review";

    private static final String SESSION_ID = "session-first-round-review";

    private static final long TASK_ID = 61L;

    private static final String HOST_FORM_ID = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);

    private final TestRunStore store = new TestRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolResultLimiter limiter = new ToolResultLimiter(new AiProperties());

    private final ReviewService reviewService = mock(ReviewService.class);

    private final TaskService taskService = mock(TaskService.class);

    private final JobService jobService = mock(JobService.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final AiProperties properties = new AiProperties();

    private final AtomicReference<String> delegateResult = new AtomicReference<>("已收到提交复核请求");

    private final AtomicInteger delegateInvocations = new AtomicInteger();

    private RequestContextUtils.SafeCloseable identity;

    private SpToolCallingManager manager;

    private ImportPrepareForm importPrepareForm;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        ReviewAssignmentForm form = new ReviewAssignmentForm(this.store, this.registry, this.gate,
                new MessageJsonCodec(), this.properties, this.reviewService);
        this.importPrepareForm = new ImportPrepareForm(this.store, this.registry, this.gate,
                new MessageJsonCodec(), this.properties, this.taskService, this.jobService, this.preflight);
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
                new MessageJsonCodec(), mock(ToolActivityBeacon.class), this.cancellations, this.limiter, List.of(),
                null, null, null, null, this.properties, null) {
            @Override
            String delegateSingle(Prompt prompt, PendingToolCall pending) {
                SpToolCallingManagerReviewAssignmentTest.this.delegateInvocations.incrementAndGet();
                return SpToolCallingManagerReviewAssignmentTest.this.delegateResult.get();
            }
        };
        this.manager.setReviewAssignmentForm(form);
        this.manager.setImportPrepareForm(this.importPrepareForm);
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(new ToolPreflightService.PreflightReport(true, Map.of("taskId", String.valueOf(TASK_ID)),
                        List.of(), "将准备预检", "A", null, null, "prep-hash"));
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", Map.of()).toMap());
        this.store.save(snapshot);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(anyString())).thenReturn(ToolMeta.Category.U);
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(new Job());
        Reviewer reviewer = new Reviewer();
        reviewer.setId("102");
        reviewer.setName("复核人02");
        when(this.reviewService.listReviewers()).thenReturn(List.of(reviewer));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void firstRoundSettledStartReviewParksReviewerFormAtBatchHandoff() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> assertThat(((RunParkedException) error).toolCallId()).isEqualTo(HOST_FORM_ID));

        PendingToolCall hostForm = this.store.pending(RUN_ID, HOST_FORM_ID);
        assertThat(hostForm).isNotNull();
        assertThat(hostForm.isHostIssued()).isTrue();
        assertThat(hostForm.getName()).isEqualTo("generative_form");
        assertThat(hostForm.getArguments()).contains("\"purpose\":\"ASSIGN_REVIEWER\"")
                .contains("\"reviewerId\"").contains("\"102\"");
        assertThat(hostForm.getToolCallId()).isEqualTo(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(this.store.pending(RUN_ID, "call-review-1").effectiveOutcome())
                .isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.OK);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
    }

    @Test
    void firstRoundReviewHandoffKeepsModelAssistantAndAddsBlankHostAssistant() {
        String modelText = "先确认复核人，再提交复核。";
        String reasoning = "需要先调用 start_review，由宿主挂复核人表单。";
        Map<String, Object> modelMetadata = new LinkedHashMap<>();
        modelMetadata.put("reasoningContent", reasoning);
        modelMetadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
        modelMetadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
        modelMetadata.put("vendorOpaqueField", Map.of("nested", List.of("x", "y")));
        AssistantMessage modelAssistant = AssistantMessage.builder()
                .content(modelText)
                .properties(modelMetadata)
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-review-1", "function",
                        AiToolNames.START_REVIEW, "{}")))
                .build();

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), new ChatResponse(
                List.of(new Generation(modelAssistant)))))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> assertThat(((RunParkedException) error).toolCallId()).isEqualTo(HOST_FORM_ID));

        List<Message> persisted = this.store.lastSuspendedHistory();
        assertThat(persisted).isNotNull();
        AssistantMessage model = assistantByToolCall(persisted, "call-review-1");
        AssistantMessage host = assistantByToolCall(persisted, HOST_FORM_ID);
        assertThat(model.getText()).isEqualTo(modelText);
        assertThat(model.getMetadata()).containsAllEntriesOf(modelMetadata);
        assertThat(model.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("call-review-1");
        assertThat(host.getText()).isEmpty();
        assertThat(host.getMetadata()).containsOnlyKeys("messageType", "toolCallStates", "reasoningContent",
                ReasoningOrigin.KEY_PROVIDER_ID, ReasoningOrigin.KEY_MODEL_ID);
        assertThat(host.getMetadata().get("messageType")).isEqualTo(MessageType.ASSISTANT);
        assertThat(host.getMetadata().get("reasoningContent")).isEqualTo(reasoning);
        assertThat(host.getMetadata().get(ReasoningOrigin.KEY_PROVIDER_ID)).isEqualTo("7");
        assertThat(host.getMetadata().get(ReasoningOrigin.KEY_MODEL_ID)).isEqualTo("model-a");
        @SuppressWarnings("unchecked")
        Map<String, Object> states = (Map<String, Object>) host.getMetadata().get("toolCallStates");
        assertThat(states).containsOnlyKeys(HOST_FORM_ID);
        assertThat(host.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly(HOST_FORM_ID);
        assertThat(host.getMetadata()).doesNotContainKey("vendorOpaqueField");
        assertThat(persisted.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .filter(assistant -> modelText.equals(assistant.getText()))
                .count()).isEqualTo(1);
        assertThat(persisted.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .filter(assistant -> reasoning.equals(assistant.getMetadata().get("reasoningContent")))
                .count()).as("协议层模型与宿主两条工具 assistant 均回放同源 reasoningContent")
                .isEqualTo(2);
        assertThat(persisted).anySatisfy(message -> {
            assertThat(message).isInstanceOf(org.springframework.ai.chat.messages.ToolResponseMessage.class);
            assertThat(((org.springframework.ai.chat.messages.ToolResponseMessage) message).getResponses())
                    .extracting(org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse::id)
                    .contains("call-review-1");
        });
    }

    private static AssistantMessage assistantByToolCall(List<Message> history, String toolCallId) {
        return history.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .filter(assistant -> assistant.getToolCalls().stream()
                        .anyMatch(call -> toolCallId.equals(call.id())))
                .findFirst()
                .orElseThrow(() -> new AssertionError("历史里没有 toolCallId=" + toolCallId + " 的 assistant：" + history));
    }

    @Test
    void invalidPrecheckDoesNotParkFormAndReturnsToolResultNormally() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

        assertThat(result.returnDirect()).isFalse();
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> HOST_FORM_ID.equals(pending.getToolCallId()));
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && "generative_form".equals(pending.getName()));
    }

    @Test
    void precheckInfrastructureFailurePropagatesBeforeBatchSettlement() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID))
                .thenThrow(new IllegalStateException("precheck storage unavailable"));

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("precheck storage unavailable");

        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.get(RUN_ID).getToolSteps()).isZero();
    }

    @Test
    void reviewerCandidateReadFailurePropagatesBeforeBatchSettlement() {
        when(this.reviewService.listReviewers())
                .thenThrow(new IllegalStateException("reviewer config unavailable"));

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("reviewer config unavailable");

        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.get(RUN_ID).getToolSteps()).isZero();
    }

    @Test
    void sameDeterministicHostToolCallIdPreventsDuplicateFormAcrossRepeatBatches() {
        PendingToolCall existing = new PendingToolCall();
        existing.setToolCallId(HOST_FORM_ID);
        existing.setName("generative_form");
        existing.setKind(PendingToolCall.KIND_FRONTEND);
        existing.setArguments("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"fields\":[]}}");
        existing.setHostIssued(true);
        existing.setStatus(PendingToolCall.PENDING);
        this.store.putPending(RUN_ID, existing);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

        assertThat(result.returnDirect()).isFalse();
        long hostForms = this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && pending.isHostIssued()
                        && "generative_form".equals(pending.getName()))
                .count();
        assertThat(hostForms).isEqualTo(1);
        assertThat(HOST_FORM_ID).isEqualTo(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
    }

    @Test
    void validCurrentPrecheckParksReviewFormWithoutPrecheckFallback() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> assertThat(((RunParkedException) error).toolCallId()).isEqualTo(HOST_FORM_ID));

        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNotNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null
                        && AiToolNames.START_PRECHECK.equals(pending.getName()));
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
    }

    @Test
    void rejectedOldPrecheckFallsBackToPrecheckConfirmCard() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> {
                    RunParkedException parked = (RunParkedException) error;
                    assertThat(parked.toolCallId()).isEqualTo(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
                    assertThat(parked.kind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
                });

        PendingToolCall precheck = this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(precheck).isNotNull();
        assertThat(precheck.isHostIssued()).isTrue();
        assertThat(precheck.getName()).isEqualTo(AiToolNames.START_PRECHECK);
        assertThat(precheck.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        verify(this.preflight, times(1)).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
    }

    @Test
    void failedStartReviewDoesNotParkReviewOrPrecheckCard() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        this.delegateResult.set(null);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

        assertThat(result.returnDirect()).isFalse();
        PendingToolCall startReview = this.store.pending(RUN_ID, "call-review-1");
        assertThat(startReview.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
        assertThat(startReview.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued());
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void cancelledStartReviewDoesNotParkReviewOrPrecheckCard() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        AtomicInteger cancelReads = new AtomicInteger();
        when(this.cancellations.cancelState(RUN_ID)).thenAnswer(invocation ->
                cancelReads.incrementAndGet() == 1
                        ? CancellationRegistry.CancelState.NOT_CANCELLED
                        : CancellationRegistry.CancelState.CANCELLED);

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOfSatisfying(StreamViolationException.class,
                        error -> assertThat(error.getCode()).isEqualTo(StreamViolationException.CANCELLED));

        PendingToolCall startReview = this.store.pending(RUN_ID, "call-review-1");
        assertThat(startReview).isNotNull();
        assertThat(startReview.getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(startReview.effectiveOutcome()).isEqualTo(ToolOutcome.CANCELLED);
        assertThat(startReview.getCode()).isEqualTo(ToolOutcome.CODE_RUN_CANCELLED);
        assertThat(startReview.isExecuted()).isFalse();
        assertThat(this.delegateInvocations).hasValue(0);
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued());
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormParkFailedThrowsWithoutPrecheckFallbackOrSecondCard() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        this.store.failHostFormPark = true;

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(HostFormParkFailedException.class)
                .hasMessageContaining("Review assignment form was not parked");

        PendingToolCall review = this.store.pending(RUN_ID, HOST_FORM_ID);
        assertThat(review).isNotNull();
        assertThat(review.isHostIssued()).isTrue();
        assertThat(review.getName()).isEqualTo(AiToolNames.GENERATIVE_FORM);
        assertThat(review.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(review.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(review.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(review.isExecuted()).isFalse();
        assertThat(review.getResultText()).contains("表单未能打开");
        PendingToolCall startReview = this.store.pending(RUN_ID, "call-review-1");
        assertThat(startReview.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
        assertThat(startReview.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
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
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormParkFailedWithMissingPendingStillThrowsWithoutPrecheckFallback() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        this.store.failHostFormPark = true;

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(HostFormParkFailedException.class)
                .hasMessageContaining("Review assignment form was not parked");

        PendingToolCall review = this.store.pending(RUN_ID, HOST_FORM_ID);
        assertThat(review).isNotNull();
        assertThat(review.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(review.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(review.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.START_PRECHECK.equals(pending.getName()));
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormTopPendingReadFailureFailsClosedWithoutFallback() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        this.store.pendingReadThrowsForHostReview = true;

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(HostFormParkFailedException.class)
                .hasMessageContaining("Review assignment form was not parked");

        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued());
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void reviewFormExistingFailedPendingReadUnknownThrowsWithoutFallback() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        this.store.putPending(RUN_ID, failedReviewPending());
        this.store.pendingReadThrowsForHostReview = true;

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(HostFormParkFailedException.class)
                .hasMessageContaining("Review assignment form was not parked");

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
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    private PendingToolCall failedReviewPending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(HOST_FORM_ID);
        pending.setName(AiToolNames.GENERATIVE_FORM);
        pending.setType("function");
        pending.setArguments("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"fields\":[]}}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setHostIssued(true);
        pending.setStatus(PendingToolCall.BLOCKED);
        pending.setOutcome(ToolOutcome.FAILED.wire());
        pending.setCode("HOST_FORM_PARK_FAILED");
        pending.setReason("表单未能打开，本次未执行；请稍后重试。");
        pending.setResultText("表单未能打开，本次未执行；请稍后重试。");
        return pending;
    }

    @Test
    void precheckParkFailedThrowsWithoutSecondCard() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        this.store.failHostFormPark = true;

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(HostFormParkFailedException.class)
                .hasMessageContaining("Import precheck confirmation was not parked");

        PendingToolCall startReview = this.store.pending(RUN_ID, "call-review-1");
        assertThat(startReview.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
        assertThat(startReview.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        PendingToolCall precheck = this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(precheck).isNotNull();
        assertThat(precheck.isHostIssued()).isTrue();
        assertThat(precheck.getName()).isEqualTo(AiToolNames.START_PRECHECK);
        assertThat(precheck.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(precheck.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(precheck.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(precheck.isExecuted()).isFalse();
        assertThat(precheck.getResultText()).contains("表单未能打开");
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .filteredOn(pending -> pending != null && pending.isHostIssued())
                .hasSize(1);
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && PendingToolCall.PENDING.equals(pending.getStatus()));
        verify(this.preflight, times(1)).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void noStartReviewDoesNotTriggerPrecheckFallback() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), responseWithoutStartReview());

        assertThat(result.returnDirect()).isFalse();
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.pending(RUN_ID, ImportPrepareForm.toolCallId(RUN_ID, TASK_ID))).isNull();
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void existingPrecheckPendingIsNotDuplicated() {
        stubUploadTask(Task.TaskStatus.COMPLETED);
        useUploadContext("COMPLETED");
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        PendingToolCall existing = new PendingToolCall();
        existing.setToolCallId(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID));
        existing.setName(AiToolNames.START_PRECHECK);
        existing.setType("function");
        existing.setArguments("{\"taskId\":" + TASK_ID + "}");
        existing.setKind(PendingToolCall.KIND_CONFIRM);
        existing.setStatus(PendingToolCall.PENDING);
        existing.setHostIssued(true);
        this.store.putPending(RUN_ID, existing);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

        assertThat(result.returnDirect()).isFalse();
        long precheckCards = this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && pending.isHostIssued()
                        && AiToolNames.START_PRECHECK.equals(pending.getName()))
                .count();
        assertThat(precheckCards).isEqualTo(1);
        assertThat(this.store.pending(RUN_ID, existing.getToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    private Task stubUploadTask(Task.TaskStatus status) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(status);
        task.setSettingsJson("{\"selectionInitialized\":true}");
        List<TaskItem> items = new ArrayList<>();
        for (String code : List.of("A", "B")) {
            TaskItem item = new TaskItem();
            item.setDefCode(code);
            items.add(item);
        }
        task.setItems(items);
        when(this.taskService.findById(TASK_ID)).thenReturn(task);
        when(this.jobService.finalizedConflict(task, Job.JobType.PRECHECK)).thenReturn(null);
        when(this.jobService.inFlightConflict(TASK_ID, Job.JobType.PRECHECK)).thenReturn(null);
        when(this.jobService.runnerConflict(TASK_ID)).thenReturn(null);
        return task;
    }

    private void useUploadContext(String status) {
        RunSnapshot snapshot = this.store.get(RUN_ID);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, status, Map.of()).toMap());
        this.store.save(snapshot);
    }

    private static ChatResponse responseWithoutStartReview() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-workspace-1", "function",
                        AiToolNames.GET_WORKSPACE_STATE, "{}")))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static Prompt prompt() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        return new Prompt(List.of(new UserMessage("提交复核")), options);
    }

    private static ChatResponse response() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-review-1", "function",
                        AiToolNames.START_REVIEW, "{}")))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static final class TestRunStore extends InMemoryRunStore {

        private boolean failHostFormPark;

        private boolean pendingReadThrowsForHostReview;

        private List<Message> suspendedHistory;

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
            this.suspendedHistory = new ArrayList<>(history);
            super.saveSuspended(runId, assistantContent, fullText, items, history, codec, assistantMetadata);
        }

        private List<Message> lastSuspendedHistory() {
            return this.suspendedHistory;
        }
    }
}
