package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.ReviewService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfirmGateReviewAssignmentTest {

    private static final String RUN_ID = "run-confirm-review-assign";

    private static final String SESSION_ID = "session-confirm-review-assign";

    private static final long TASK_ID = 61L;

    private static final String TOOL_CALL_ID = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);

    private static final String FORM_ARGS = "{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\","
            + "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
            + "\"required\":true,\"options\":[{\"value\":\"102\",\"label\":\"复核人02\"}]}]}}";

    private final InMemoryRunStore store = new InMemoryRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ReviewService reviewService = mock(ReviewService.class);

    private ConfirmGate gate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of(), this.store);
        this.gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(guard), null, null);
        this.gate.setReviewService(this.reviewService);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.store.save(snapshot);
        this.store.putPending(RUN_ID, pending());
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void businessAssignmentRunsBeforeOkAndSettlementAndResultCarriesAssignedFacts() throws Exception {
        when(this.reviewService.assignReviewer(TASK_ID, 102L)).thenReturn(assignedTask());

        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                "{\"reviewerId\":\"102\"}", "http-post", false, "ok", null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.reviewService).assignReviewer(TASK_ID, 102L);
        PendingToolCall settled = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(settled.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(settled.getOutcome()).isEqualTo(ToolOutcome.OK.wire());
        JsonNode result = AiJsonUtils.OBJECT_MAPPER.readTree(settled.getResultText());
        assertThat(result.path("reviewerId").asText()).isEqualTo("102");
        assertThat(result.path("reviewerName").asText()).isEqualTo("复核人02");
        assertThat(result.path("currentStep").asText()).isEqualTo("REVIEW");
        assertThat(result.path("reviewStatus").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNotNull();
        verify(this.emitter).frontendToolResult(
                org.mockito.ArgumentMatchers.argThat(pending -> pending != null
                        && TOOL_CALL_ID.equals(pending.getToolCallId())
                        && pending.getResultText() != null
                        && pending.getResultText().contains("\"reviewerName\":\"复核人02\"")),
                anyString());
    }

    @Test
    void businessRejectionKeepsPendingUnconsumedWithoutOkFrameDecisionOrToolEnd() {
        when(this.reviewService.assignReviewer(TASK_ID, 102L))
                .thenThrow(new CodedIllegalArgumentException(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED,
                        "Submitter must not assign themselves as reviewer"));

        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                "{\"reviewerId\":\"102\"}", "http-post", false, "ok", null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(submission.verdict().code()).isEqualTo(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED);
        assertThat(submission.verdict().message()).contains("must not assign themselves");
        assertUnconsumed();
        verify(this.reviewService).assignReviewer(TASK_ID, 102L);
    }

    @Test
    void lockedOrStaleOrInvalidCandidateBusinessConflictsKeepPendingUnconsumed() {
        when(this.reviewService.assignReviewer(TASK_ID, 102L))
                .thenThrow(new ConflictException(ErrorCodes.REVIEW_STATE_INVALID, "already locked"))
                .thenThrow(new ConflictException(ErrorCodes.REVIEW_IMPORT_STALE, "precheck drifted"))
                .thenThrow(new CodedIllegalArgumentException(ErrorCodes.REVIEWER_INVALID, "not a candidate"));

        for (String expectedCode : List.of(ErrorCodes.REVIEW_STATE_INVALID, ErrorCodes.REVIEW_IMPORT_STALE,
                ErrorCodes.REVIEWER_INVALID)) {
            ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                    "{\"reviewerId\":\"102\"}", "http-post", false, "ok", null);
            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
            assertThat(submission.verdict().code()).isEqualTo(expectedCode);
            assertUnconsumed();
        }
        verify(this.reviewService, org.mockito.Mockito.times(3)).assignReviewer(TASK_ID, 102L);
    }

    @Test
    void forgedCrossIdentityOrNonHostEntryIsRejectedByGuardBeforeAssignment() {
        try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(1L, 202L)) {
            ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                    "{\"reviewerId\":\"102\"}", "http-post", false, "ok", null);
            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
            assertUnconsumed();
        }
        PendingToolCall forged = pending();
        forged.setHostIssued(false);
        this.store.putPending(RUN_ID, forged);
        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                "{\"reviewerId\":\"102\"}", "http-post", false, "ok", null);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        verify(this.reviewService, never()).assignReviewer(TASK_ID, 102L);
        PendingToolCall stillPending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(stillPending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNull();
        verify(this.emitter, never()).frontendToolResult(org.mockito.ArgumentMatchers.any(), anyString());
    }

    @Test
    void cancelPathDoesNotAssignAndClosesAsFrontendCancelled() {
        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                null, "http-post", true, null, null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.reviewService, never()).assignReviewer(TASK_ID, 102L);
        PendingToolCall cancelled = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(cancelled.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
        assertThat(cancelled.getOutcome()).isEqualTo(ToolOutcome.CANCELLED.wire());
    }

    @Test
    void selectDefinitionsSubmissionKeepsExistingSettlementAndNeverCallsReviewAssignment() {
        String selectId = "gf-select-1";
        PendingToolCall select = new PendingToolCall();
        select.setToolCallId(selectId);
        select.setName(AiToolNames.GENERATIVE_FORM);
        select.setType("function");
        select.setArguments("{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{"
                + "\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
                + "\"options\":[{\"value\":\"A\"}]}]}}");
        select.setKind(PendingToolCall.KIND_FRONTEND);
        select.setStatus(PendingToolCall.PENDING);
        this.store.putPending(RUN_ID, select);
        String result = "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[{"
                + "\"code\":\"A\",\"name\":\"A\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}]}";

        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, selectId, result,
                "http-post", false, "ok", null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.reviewService, never()).assignReviewer(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong());
        PendingToolCall settled = this.store.pending(RUN_ID, selectId);
        assertThat(settled.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(settled.getResultText()).isEqualTo(result);
        assertThat(this.store.decisionOf(RUN_ID, selectId)).isNotNull();
    }

    @Test
    void explicitNonOkOutcomeForReviewFormIsRejectedWithoutAssignment() {
        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                "{\"reviewerId\":\"102\"}", "frontend-executor", false, "failed", null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        verify(this.reviewService, never()).assignReviewer(TASK_ID, 102L);
        assertUnconsumed();
    }

    private void assertUnconsumed() {
        PendingToolCall stored = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(stored.getOutcome()).isNull();
        assertThat(stored.getResultText()).isNull();
        assertThat(stored.getResolvedAtMs()).isZero();
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNull();
        verify(this.emitter, never()).frontendToolResult(org.mockito.ArgumentMatchers.any(), anyString());
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(AiToolNames.GENERATIVE_FORM);
        pending.setType("function");
        pending.setArguments(FORM_ARGS);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setHostIssued(true);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    private static Task assignedTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setReviewerId(102L);
        task.setReviewerName("复核人02");
        task.setCurrentStep("REVIEW");
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        return task;
    }
}
