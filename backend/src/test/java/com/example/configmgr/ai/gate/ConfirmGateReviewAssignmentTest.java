package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.web.ReviewSubmission;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.ReviewService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfirmGateReviewAssignmentTest {

    private static final String RUN_ID = "run-confirm-review-action";

    private static final String SESSION_ID = "session-confirm-review-action";

    private static final long TASK_ID = 61L;

    private static final long PRECHECK_ID = 88L;

    private static final String TOOL_CALL_ID = "call-start-review-1";

    private final InMemoryRunStore store = new InMemoryRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ReviewService reviewService = mock(ReviewService.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private ConfirmGate gate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        this.gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(), null, null);
        this.gate.setReviewService(this.reviewService);
        this.gate.setPreflight(this.preflight);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.store.save(snapshot);
        this.store.putPending(RUN_ID, pending());
        when(this.reviewService.inspectAssignment(TASK_ID, 102L))
                .thenReturn(new ReviewService.AssignmentInspection(ReviewService.AssignmentStatus.READY,
                        task(102L), precheck()));
        when(this.preflight.inspectStartReviewConfirmation(any(AiContext.class), eq(102L)))
                .thenReturn(report("approved-hash", List.of(Map.of("value", "102", "label", "复核人02"))));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void approvalValidatesAndWritesBackArgumentsAndPreflightWithoutExecutingAssignment() {
        ConfirmGate.Submission submission = submitApproved("102");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.reviewService).inspectAssignment(TASK_ID, 102L);
        verify(this.reviewService, never()).assignReviewer(any(), any());
        PendingToolCall stored = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(stored.getArguments()).as("宿主表单不写回模型工具参数").isEqualTo("{}");
        assertThat(stored.getPreflight()).containsEntry("reportHash", "approved-hash")
                .containsEntry("submission", Map.of("reviewerId", "102"));
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNotNull();
    }

    @Test
    void alreadyAssignedReviewerIsRejectedOnApprovalWithoutConsumingPending() {
        when(this.reviewService.inspectAssignment(TASK_ID, 102L))
                .thenThrow(new ConflictException(ErrorCodes.REVIEW_STATE_INVALID, "already assigned"));

        ConfirmGate.Submission submission = submitApproved("102");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(submission.verdict().code()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID);
        assertUnconsumed();
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void rejectionDoesNotInspectOrAssignAndClosesPending() {
        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "不提交",
                null, null, null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
        PendingToolCall stored = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(stored.getArguments()).isEqualTo("{}");
    }

    @Test
    void forgedModelReviewerArgumentsAreRejectedBeforeInspectionOrAssignment() {
        PendingToolCall forged = pending();
        forged.setArguments("{\"reviewerId\":\"102\"}");
        this.store.putPending(RUN_ID, forged);

        ConfirmGate.Submission result = submitApproved("102");

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(result.verdict().code()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID);
        PendingToolCall stored = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(stored.getArguments()).isEqualTo("{\"reviewerId\":\"102\"}");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNull();
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void missingBlankInvalidAndWrongTypeReviewerSubmissionsAreRejectedUnconsumed() {
        List<ReviewSubmission> invalid = List.of(new ReviewSubmission(null), new ReviewSubmission(""),
                new ReviewSubmission("abc"), new ReviewSubmission("0"), new ReviewSubmission("102.0"));
        for (ReviewSubmission submission : invalid) {
            ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null,
                    null, null, submission);
            assertThat(result.outcome()).as("submission=%s", submission).isEqualTo(ConfirmGate.Outcome.REJECTED);
            assertThat(result.verdict().code()).isEqualTo(ErrorCodes.REVIEWER_INVALID);
            assertUnconsumed();
        }
        ConfirmGate.Submission missing = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null,
                null, null, null);
        assertThat(missing.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(missing.verdict().code()).isEqualTo(ErrorCodes.REVIEWER_INVALID);
        assertUnconsumed();
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void unknownOrWrongTypedJsonReviewSubmissionFieldsAreRejectedUnconsumed() throws Exception {
        ReviewSubmission wrongType = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
                "{\"reviewerId\":102}", ReviewSubmission.class);
        ReviewSubmission extraField = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
                "{\"reviewerId\":\"102\",\"taskId\":\"61\"}", ReviewSubmission.class);

        for (ReviewSubmission submission : List.of(wrongType, extraField)) {
            ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null,
                    null, null, submission);
            assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
            assertThat(result.verdict().code()).isEqualTo(ErrorCodes.REVIEWER_INVALID);
            assertUnconsumed();
        }
        verify(this.reviewService, never()).inspectAssignment(any(), any());
    }

    @Test
    void businessRejectionsKeepRealCodesAndLeavePendingUnconsumed() {
        when(this.reviewService.inspectAssignment(TASK_ID, 102L))
                .thenThrow(new CodedIllegalArgumentException(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED, "self"))
                .thenThrow(new ConflictException(ErrorCodes.REVIEW_STATE_INVALID, "locked"))
                .thenThrow(new ConflictException(ErrorCodes.REVIEW_IMPORT_STALE, "drifted"))
                .thenThrow(new CodedIllegalArgumentException(ErrorCodes.REVIEWER_INVALID, "non-candidate"));

        for (String code : List.of(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED, ErrorCodes.REVIEW_STATE_INVALID,
                ErrorCodes.REVIEW_IMPORT_STALE, ErrorCodes.REVIEWER_INVALID)) {
            ConfirmGate.Submission result = submitApproved("102");
            assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
            assertThat(result.verdict().code()).isEqualTo(code);
            assertUnconsumed();
        }
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void precheckOrOptionDriftAfterCardOpenIsRejectedWithoutAssignment() {
        PendingToolCall drifted = pending();
        Map<String, Object> preflightMap = new LinkedHashMap<>(drifted.getPreflight());
        @SuppressWarnings("unchecked")
        Map<String, Object> target = new LinkedHashMap<>((Map<String, Object>) preflightMap.get("target"));
        @SuppressWarnings("unchecked")
        Map<String, Object> review = new LinkedHashMap<>((Map<String, Object>) target.get("review"));
        review.put("precheckJobId", "87");
        target.put("review", review);
        preflightMap.put("target", target);
        drifted.setPreflight(preflightMap);
        this.store.putPending(RUN_ID, drifted);

        ConfirmGate.Submission result = submitApproved("102");

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(result.verdict().code()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void crossIdentityOrMissingIdentityIsRejectedBeforeInspection() {
        try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(1L, 202L)) {
            ConfirmGate.Submission result = submitApproved("102");
            assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
            assertThat(result.verdict().code()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID);
            assertUnconsumed();
        }
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void cancelConfirmedBeforeApprovalRejectsWithoutInspectionOrAssignment() {
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
        ConfirmGate cancelledGate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                cancellations, mock(ToolActivityBeacon.class), List.of(), null, null);
        cancelledGate.setReviewService(this.reviewService);
        cancelledGate.setPreflight(this.preflight);

        ConfirmGate.Submission result = cancelledGate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null,
                null, null, new ReviewSubmission("102"));

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertUnconsumed();
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void infrastructureFailurePropagatesWithoutConsumingPending() {
        when(this.reviewService.inspectAssignment(TASK_ID, 102L))
                .thenThrow(new IllegalStateException("review storage unavailable"));

        assertThatThrownBy(() -> submitApproved("102"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("review storage unavailable");
        assertUnconsumed();
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void reviewSubmissionOnWrongToolOrRejectionIsRejected() {
        PendingToolCall export = new PendingToolCall();
        export.setToolCallId("call-start-export-1");
        export.setName(AiToolNames.START_EXPORT);
        export.setType("function");
        export.setArguments("{\"taskId\":\"" + TASK_ID + "\"}");
        export.setKind(PendingToolCall.KIND_CONFIRM);
        export.setStatus(PendingToolCall.PENDING);
        this.store.putPending(RUN_ID, export);

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, "call-start-export-1", true, null,
                null, null, new ReviewSubmission("102")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, null,
                null, null, new ReviewSubmission("102")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.store.pending(RUN_ID, "call-start-export-1").getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    private ConfirmGate.Submission submitApproved(String reviewerId) {
        return this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null, null,
                new ReviewSubmission(reviewerId));
    }

    private void assertUnconsumed() {
        PendingToolCall stored = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(stored.getArguments()).isEqualTo("{}");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNull();
        verify(this.emitter, never()).confirmDecision(any(), anyString(), any(), anyLong());
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(AiToolNames.START_REVIEW);
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setPreflight(cardPreflight());
        return pending;
    }

    private static Map<String, Object> cardPreflight() {
        Map<String, Object> review = new LinkedHashMap<>();
        review.put("taskId", String.valueOf(TASK_ID));
        review.put("precheckJobId", String.valueOf(PRECHECK_ID));
        review.put("options", List.of(Map.of("value", "102", "label", "复核人02")));
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("review", review);
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("target", target);
        preflight.put("reportHash", "card-hash");
        preflight.put("pass", true);
        return preflight;
    }

    private static ToolPreflightService.PreflightReport report(String hash,
                                                               List<Map<String, Object>> options) {
        Map<String, Object> review = new LinkedHashMap<>();
        review.put("taskId", String.valueOf(TASK_ID));
        review.put("precheckJobId", String.valueOf(PRECHECK_ID));
        review.put("options", options);
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("review", review);
        return new ToolPreflightService.PreflightReport(true, target,
                List.of(new ToolPreflightService.PreflightReport.Check("REVIEW_ASSIGNMENT", "复核提交条件", true, "",
                        Map.<String, Object>of("taskId", String.valueOf(TASK_ID), "reviewerId", "102"))),
                "will assign", null, null, null, hash);
    }

    private static Job precheck() {
        Job job = new Job();
        job.setId(PRECHECK_ID);
        job.setTaskId(TASK_ID);
        job.setJobType(Job.JobType.PRECHECK);
        job.setStatus(Job.JobStatus.COMPLETED);
        return job;
    }

    private static Task task(long reviewerId) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setReviewerId(reviewerId);
        task.setReviewerName("复核人02");
        task.setCurrentStep("REVIEW");
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        task.setReviewPrecheckJobId(PRECHECK_ID);
        return task;
    }
}
