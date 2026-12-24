package com.example.configmgr.ai.form;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.service.ReviewService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewAssignmentFormTest {

    private static final String RUN_ID = "run-review-assign-form";

    private static final long TASK_ID = 61L;

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final AiProperties properties = new AiProperties();

    private final ReviewService reviewService = mock(ReviewService.class);

    private ReviewAssignmentForm form;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        this.form = new ReviewAssignmentForm(this.store, this.registry, this.gate, new MessageJsonCodec(),
                this.properties, this.reviewService);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
        when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
        when(this.store.instanceId()).thenReturn("test-instance");
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        when(this.store.get(RUN_ID)).thenReturn(mock(RunSnapshot.class));
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(new Job());
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void parksSingleSelectReviewerFormFromConfiguredCandidatesExcludingCurrentUser() throws Exception {
        when(this.reviewService.listReviewers()).thenReturn(List.of(
                reviewer("101", "当前用户"), reviewer("102", "复核人02"), reviewer("103", "")));

        ReviewAssignmentForm.ParkResult parked = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(parked).isEqualTo(ReviewAssignmentForm.ParkResult.PARKED);
        PendingToolCall pending = parkedPending();
        assertThat(pending.getName()).isEqualTo(GenerativeFormRules.TOOL_NAME);
        assertThat(pending.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(pending.isHostIssued()).isTrue();
        JsonNode formNode = AiJsonUtils.OBJECT_MAPPER.readTree(pending.getArguments()).get("form");
        assertThat(GenerativeFormRules.purposeOf(formNode)).isEqualTo(GenerativeFormRules.PURPOSE_ASSIGN_REVIEWER);
        assertThat(formNode.path("title").asText()).isEqualTo(ReviewAssignmentForm.TITLE);
        assertThat(formNode.path("fields")).hasSize(1);
        JsonNode field = formNode.path("fields").get(0);
        assertThat(field.path("key").asText()).isEqualTo("reviewerId");
        assertThat(field.path("type").asText()).isEqualTo("single_select");
        assertThat(field.path("required").asBoolean()).isTrue();
        assertThat(field.has("defaultValue")).isFalse();
        assertThat(field.path("options")).hasSize(2);
        assertThat(field.path("options").get(0).path("value").asText()).isEqualTo("102");
        assertThat(field.path("options").get(0).path("label").asText()).isEqualTo("复核人02");
        assertThat(field.path("options").get(1).path("value").asText()).isEqualTo("103");
        assertThat(field.path("options").get(1).path("label").asText()).isEqualTo("103");
        assertThat(field.path("options").toString()).doesNotContain("101");
        verify(this.gate).publishRequestsForParkedBatch(eq(RUN_ID), anyList());
    }

    @Test
    void emptyCandidatesStillBuildDisplayableHostFormAndSubmissionFailsClosed() throws Exception {
        when(this.reviewService.listReviewers()).thenReturn(List.of(reviewer("101", "当前用户")));

        ReviewAssignmentForm.ParkResult parked = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(parked).isEqualTo(ReviewAssignmentForm.ParkResult.PARKED);
        JsonNode formNode = AiJsonUtils.OBJECT_MAPPER.readTree(parkedPending().getArguments()).get("form");
        JsonNode field = formNode.path("fields").get(0);
        assertThat(field.path("options").isArray()).isTrue();
        assertThat(field.path("options")).isEmpty();
        assertThat(GenerativeFormRules.resultReasons(formNode, AiJsonUtils.OBJECT_MAPPER.readTree(
                "{\"reviewerId\":\"102\"}"))).isNotEmpty();
    }

    @Test
    void doesNotParkWithoutSettledStartReviewOrWhenPrecheckIsNotAssignable() {
        assertThat(this.form.parkIfDue(RUN_ID, context(), List.of(), List.of(new UserMessage("hi"))))
                .isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);
        assertThat(this.form.parkIfDue(RUN_ID, context(), List.of(settledStartReview()),
                List.of(new UserMessage("hi")))).isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
    }

    @Test
    void doesNotParkWhenStartReviewFailedOrCancelled() {
        PendingToolCall failed = settledStartReview();
        failed.setOutcome(ToolOutcome.FAILED.wire());
        PendingToolCall cancelled = settledStartReview();
        cancelled.setStatus(PendingToolCall.CANCELLED);
        cancelled.setOutcome(ToolOutcome.CANCELLED.wire());

        assertThat(this.form.parkIfDue(RUN_ID, context(), List.of(failed), List.of(new UserMessage("hi"))))
                .isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);
        assertThat(this.form.parkIfDue(RUN_ID, context(), List.of(cancelled), List.of(new UserMessage("hi"))))
                .isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);

        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
    }

    @Test
    void identityMissingWarningKeepsThrowableAndContext() {
        Logger logger = (Logger) LoggerFactory.getLogger(ReviewAssignmentForm.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            this.identity.close();
            assertThat(this.form.parkIfDue(RUN_ID, context(), List.of(settledStartReview()),
                    List.of(new UserMessage("hi")))).isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);
        } finally {
            logger.detachAppender(logs);
        }
        assertThat(logs.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("taskId=" + TASK_ID);
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    void doesNotParkWithoutTaskIdentityOrWhenHostFormAlreadyIssued() {
        assertThat(this.form.parkIfDue(RUN_ID, AiContext.of("import", "IMPORT", "PRECHECK", null, "COMPLETED",
                Map.of()), List.of(settledStartReview()), List.of(new UserMessage("hi"))))
                .isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);
        PendingToolCall existing = new PendingToolCall();
        existing.setToolCallId(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        existing.setHostIssued(true);
        when(this.store.pending(RUN_ID, existing.getToolCallId())).thenReturn(existing);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(existing));
        assertThat(this.form.parkIfDue(RUN_ID, context(), List.of(settledStartReview()),
                List.of(new UserMessage("hi")))).isEqualTo(ReviewAssignmentForm.ParkResult.NOT_DUE);
    }

    @Test
    void parkFailedIsDistinctFromNotDueWhenPersistedReviewPendingConvergesToFailed() {
        AtomicReference<PendingToolCall> persisted = new AtomicReference<>();
        doThrow(new IllegalStateException("save suspended failed")).when(this.store)
                .saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
        doAnswer(invocation -> {
            persisted.set(invocation.getArgument(1));
            return null;
        }).when(this.store).putPending(eq(RUN_ID), any(PendingToolCall.class));
        when(this.store.pending(eq(RUN_ID), eq(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID))))
                .thenReturn(null);

        ReviewAssignmentForm.ParkResult result = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(result).isEqualTo(ReviewAssignmentForm.ParkResult.PARK_FAILED);
        PendingToolCall failed = persisted.get();
        assertThat(failed).isNotNull();
        assertThat(failed.isHostIssued()).isTrue();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(failed.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(failed.isExecuted()).isFalse();
        verify(this.gate, never()).publishRequestsForParkedBatch(any(), anyList());
    }

    @Test
    void shouldParkFalseWithNullPendingAndConvergenceFailureStillReturnsParkFailed() {
        String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
        doThrow(new IllegalStateException("save suspended failed")).when(this.store)
                .saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
        doThrow(new IllegalStateException("convergence write failed")).when(this.store)
                .putPending(eq(RUN_ID), any(PendingToolCall.class));
        when(this.store.pending(eq(RUN_ID), eq(toolCallId))).thenReturn(null);

        ReviewAssignmentForm.ParkResult result = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(result).isEqualTo(ReviewAssignmentForm.ParkResult.PARK_FAILED);
        verify(this.gate, never()).publishRequestsForParkedBatch(any(), anyList());
    }

    @Test
    void shouldParkFalseDoesNotRequeryStrictPendingAfterAttempt() {
        String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
        doThrow(new IllegalStateException("save suspended failed")).when(this.store)
                .saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
        when(this.store.pending(eq(RUN_ID), eq(toolCallId)))
                .thenReturn(null)
                .thenThrow(new IllegalStateException("pending re-query must not happen"));

        ReviewAssignmentForm.ParkResult result = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(result).isEqualTo(ReviewAssignmentForm.ParkResult.PARK_FAILED);
        verify(this.store, times(1)).pending(eq(RUN_ID), eq(toolCallId));
        verify(this.gate, never()).publishRequestsForParkedBatch(any(), anyList());
    }

    @Test
    void strictPendingReadFailureReturnsParkFailedWithoutAttemptingPark() {
        String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
        when(this.store.pending(eq(RUN_ID), eq(toolCallId)))
                .thenThrow(new IllegalStateException("strict pending read failed"));

        ReviewAssignmentForm.ParkResult result = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(result).isEqualTo(ReviewAssignmentForm.ParkResult.PARK_FAILED);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
        verify(this.gate, never()).publishRequestsForParkedBatch(any(), anyList());
    }

    @Test
    void existingFailedPendingReturnsParkFailedWithoutAttemptingPark() {
        String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall failed = new PendingToolCall();
        failed.setToolCallId(toolCallId);
        failed.setName(GenerativeFormRules.TOOL_NAME);
        failed.setKind(PendingToolCall.KIND_FRONTEND);
        failed.setHostIssued(true);
        failed.setStatus(PendingToolCall.BLOCKED);
        failed.setOutcome(ToolOutcome.FAILED.wire());
        failed.setCode("HOST_FORM_PARK_FAILED");
        when(this.store.pending(eq(RUN_ID), eq(toolCallId))).thenReturn(failed);

        ReviewAssignmentForm.ParkResult result = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(result).isEqualTo(ReviewAssignmentForm.ParkResult.PARK_FAILED);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
        verify(this.gate, never()).publishRequestsForParkedBatch(any(), anyList());
    }

    @Test
    void unconfirmableExistingPendingStateReturnsParkFailed() {
        String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall forged = new PendingToolCall();
        forged.setToolCallId(toolCallId);
        forged.setHostIssued(false);
        forged.setStatus(PendingToolCall.PENDING);
        when(this.store.pending(eq(RUN_ID), eq(toolCallId))).thenReturn(forged);

        ReviewAssignmentForm.ParkResult result = this.form.parkIfDue(RUN_ID, context(),
                List.of(settledStartReview()), List.of(new UserMessage("提交复核")));

        assertThat(result).isEqualTo(ReviewAssignmentForm.ParkResult.PARK_FAILED);
        verify(this.store, never()).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), any(), any());
    }

    @Test
    void hostBindingVerificationRequiresHostIssuedExactRunToolCallPurposeTaskAndIdentity() {
        PendingToolCall pending = hostAssignPending();
        org.mockito.Mockito.lenient().when(this.store.pending(RUN_ID, pending.getToolCallId())).thenReturn(pending);
        when(this.store.pendingLenient(RUN_ID, pending.getToolCallId())).thenReturn(pending);
        when(this.store.get(RUN_ID)).thenReturn(snapshot());

        assertThat(ReviewAssignmentForm.isHostAssignReviewerEntry(this.store, RUN_ID, pending)).isTrue();
        assertThat(ReviewAssignmentForm.verifiedHostTaskId(this.store, RUN_ID, pending.getToolCallId(),
                pending.getArguments())).isEqualTo(TASK_ID);

        PendingToolCall forged = copy(pending);
        forged.setHostIssued(false);
        assertThat(ReviewAssignmentForm.isHostAssignReviewerEntry(this.store, RUN_ID, forged)).isFalse();

        PendingToolCall otherRun = copy(pending);
        otherRun.setToolCallId(ReviewAssignmentForm.toolCallId("other-run", TASK_ID));
        assertThat(ReviewAssignmentForm.isHostAssignReviewerEntry(this.store, RUN_ID, otherRun)).isFalse();

        PendingToolCall otherTask = copy(pending);
        otherTask.setToolCallId(ReviewAssignmentForm.toolCallId(RUN_ID, 99L));
        assertThat(ReviewAssignmentForm.isHostAssignReviewerEntry(this.store, RUN_ID, otherTask)).isFalse();

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 202L)) {
            assertThat(ReviewAssignmentForm.verifiedHostTaskId(this.store, RUN_ID, pending.getToolCallId(),
                    pending.getArguments())).isNull();
        }
    }

    @Test
    void successResultJsonCarriesAssignedReviewerAndTaskState() throws Exception {
        com.example.configmgr.task.entity.Task task = new com.example.configmgr.task.entity.Task();
        task.setId(TASK_ID);
        task.setReviewerId(102L);
        task.setReviewerName("复核人02");
        task.setCurrentStep("REVIEW");
        task.setReviewStatus(com.example.configmgr.task.entity.ReviewStatus.PENDING_REVIEW);

        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(ReviewAssignmentForm.successResultJson(task));

        assertThat(json.path("reviewerId").asText()).isEqualTo("102");
        assertThat(json.path("reviewerName").asText()).isEqualTo("复核人02");
        assertThat(json.path("currentStep").asText()).isEqualTo("REVIEW");
        assertThat(json.path("reviewStatus").asText()).isEqualTo("PENDING_REVIEW");
    }

    private PendingToolCall parkedPending() {
        ArgumentCaptor<List<PendingToolCall>> pendings = ArgumentCaptor.forClass(List.class);
        verify(this.store).saveSuspended(eq(RUN_ID), any(), any(), pendings.capture(), anyList(), any(), any());
        return pendings.getValue().getFirst();
    }

    private static Reviewer reviewer(String id, String name) {
        Reviewer reviewer = new Reviewer();
        reviewer.setId(id);
        reviewer.setName(name);
        return reviewer;
    }

    private static PendingToolCall settledStartReview() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-review-1");
        pending.setName(AiToolNames.START_REVIEW);
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        pending.setResultText("已收到提交复核请求");
        return pending;
    }

    private static AiContext context() {
        return AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", Map.of());
    }

    private RunSnapshot snapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(context().toMap());
        return snapshot;
    }

    private static PendingToolCall hostAssignPending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        pending.setName(GenerativeFormRules.TOOL_NAME);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setArguments("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\","
                + "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
                + "\"required\":true,\"options\":[{\"value\":\"102\",\"label\":\"复核人02\"}]}]}}");
        pending.setHostIssued(true);
        return pending;
    }

    private static PendingToolCall copy(PendingToolCall source) {
        PendingToolCall copy = new PendingToolCall();
        copy.setToolCallId(source.getToolCallId());
        copy.setName(source.getName());
        copy.setKind(source.getKind());
        copy.setArguments(source.getArguments());
        copy.setHostIssued(source.isHostIssued());
        copy.setStatus(source.getStatus());
        return copy;
    }
}
