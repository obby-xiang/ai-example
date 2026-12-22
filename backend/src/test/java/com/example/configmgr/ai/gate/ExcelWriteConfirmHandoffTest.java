package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ExcelWriteConfirmHandoffTest {

    private final InMemoryRunStore store = new InMemoryRunStore();

    private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identityScope;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        this.identityScope = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() throws Exception {
        if (this.identityScope != null) {
            this.identityScope.close();
        }
    }

    private PendingToolCall approvedConfirm(String args, String reportHash) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-handoff");
        pending.setName("excel_replace");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setArguments(args);
        pending.setPreflight(Map.of("reportHash", reportHash));
        return pending;
    }

    @Test
    void transitionsApprovedConfirmToFrontendPendingAndClearsReqAtomicallyAndIdempotently() {
        String runId = "run-handoff";
        this.store.seedRun(runId, "s-handoff");
        String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"b\"}";
        this.store.putPending(runId, approvedConfirm(args, "hash-1"));
        this.store.markRequestEmitted(runId, "call-handoff", 100L);

        RunStore.ConfirmHandoffResult first = this.store.handoffConfirmedToFrontend(runId, "call-handoff", args, "hash-1");
        assertThat(first.outcome()).isEqualTo(RunStore.ConfirmHandoffOutcome.TRANSITIONED);
        PendingToolCall after = this.store.pending(runId, "call-handoff");
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(after.getArguments()).isEqualTo(args);
        assertThat(after.getPreflight()).containsEntry("reportHash", "hash-1");
        assertThat(after.getReq()).isNotEqualTo(Boolean.TRUE);
        assertThat(this.store.pendingRaw(runId, "call-handoff").getReq()).isNotEqualTo(Boolean.TRUE);

        RunStore.ConfirmHandoffResult second = this.store.handoffConfirmedToFrontend(runId, "call-handoff", args, "hash-1");
        assertThat(second.outcome()).isEqualTo(RunStore.ConfirmHandoffOutcome.ALREADY_FRONTEND);
        assertThat(this.store.pending(runId, "call-handoff").getStatus()).isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void clearingApprovalDecisionGuardAllowsFrontendResultAfterHandoff() {
        String runId = "run-handoff-guard";
        this.store.seedRun(runId, "s-handoff-guard");
        String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"b\"}";
        PendingToolCall seeded = new PendingToolCall();
        seeded.setToolCallId("call-handoff");
        seeded.setName("excel_replace");
        seeded.setKind(PendingToolCall.KIND_CONFIRM);
        seeded.setStatus(PendingToolCall.PENDING);
        seeded.setArguments(args);
        this.store.putPending(runId, seeded);
        PendingToolCall approved = approvedConfirm(args, "hash-1");
        assertThat(this.store.tryApplyDecision(runId, approved).won()).isTrue();
        assertThat(this.store.decidedStatus(runId, "call-handoff")).isEqualTo(PendingToolCall.APPROVED);

        RunStore.ConfirmHandoffResult handoff = this.store.handoffConfirmedToFrontend(runId, "call-handoff",
                args, "hash-1");

        assertThat(handoff.outcome()).isEqualTo(RunStore.ConfirmHandoffOutcome.TRANSITIONED);
        assertThat(this.store.decidedStatus(runId, "call-handoff")).isNull();
        PendingToolCall handed = this.store.pending(runId, "call-handoff");
        PendingToolCall result = new PendingToolCall();
        result.setToolCallId(handed.getToolCallId());
        result.setName(handed.getName());
        result.setKind(handed.getKind());
        result.setArguments(handed.getArguments());
        result.setPreflight(handed.getPreflight());
        result.setStatus(PendingToolCall.FRONTEND_RESULT);
        result.setOutcome("ok");
        result.setResultText("{\"status\":\"succeeded\",\"planId\":\"plan-1\",\"contentVersion\":2}");
        assertThat(this.store.tryApplyDecision(runId, result).won()).isTrue();
        assertThat(this.store.pending(runId, "call-handoff").getStatus())
                .isEqualTo(PendingToolCall.FRONTEND_RESULT);
    }

    @Test
    void rejectsChangedArgumentsOrReportWithoutTouchingEntry() {
        String runId = "run-handoff-mismatch";
        this.store.seedRun(runId, "s-handoff-mismatch");
        String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"b\"}";
        this.store.putPending(runId, approvedConfirm(args, "hash-1"));
        RunStore.ConfirmHandoffResult mismatch = this.store.handoffConfirmedToFrontend(runId, "call-handoff",
                args, "hash-2");
        assertThat(mismatch.outcome()).isEqualTo(RunStore.ConfirmHandoffOutcome.NOT_MATCHING);
        PendingToolCall after = this.store.pending(runId, "call-handoff");
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }
}
