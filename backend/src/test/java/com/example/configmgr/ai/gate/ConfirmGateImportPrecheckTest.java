package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfirmGateImportPrecheckTest {

    private static final String RUN_ID = "run-confirm-import";

    private static final String SESSION_ID = "session-confirm-import";

    private static final long TASK_ID = 7L;

    private static final String TOOL_CALL_ID = ImportPrepareForm.toolCallId(RUN_ID, TASK_ID);

    private final InMemoryRunStore store = new InMemoryRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final ImportSubmissionService importSubmissions = mock(ImportSubmissionService.class);

    private ConfirmGate gate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        this.gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(), null, null);
        this.gate.setPreflight(this.preflight);
        this.gate.setImportSubmissionService(this.importSubmissions);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setLanguage("ZH");
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of()).toMap());
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.store.save(snapshot);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(AiToolNames.START_PRECHECK);
        pending.setType("function");
        pending.setArguments("{\"taskId\":" + TASK_ID + "}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setHostIssued(true);
        pending.setPreflight(report("prep-old", true).asMap());
        this.store.putPending(RUN_ID, pending);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void approvalWithoutImportSubmissionIsRejectedWithZeroDecision() {
        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertUnchangedPending();
        verify(this.importSubmissions, never()).accept(anyString(), any(), any());
        verify(this.importSubmissions, never()).cleanupRejectedSubmission(anyString(), anyString(), any());
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
    }

    @Test
    void approvalIsRefusedWhenImportPreparationBaselineChangedAndCandidateIsCleaned() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-new", true));
        ImportPrepareSubmission candidate = submission();

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null, candidate))
                .isInstanceOf(IllegalArgumentException.class);

        assertUnchangedPending();
        verify(this.importSubmissions).cleanupRejectedSubmission(RUN_ID, TOOL_CALL_ID, candidate);
        verify(this.importSubmissions, never()).accept(anyString(), any(), any());
    }

    @Test
    void acceptanceFailureWritesNoApprovalOrSubmission() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        ImportPrepareSubmission candidate = submission();
        when(this.importSubmissions.accept(eq(RUN_ID), any(PendingToolCall.class), eq(candidate)))
                .thenThrow(new IllegalArgumentException("Import launch precheck failed; confirmation must be refreshed"));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null, candidate))
                .isInstanceOf(IllegalArgumentException.class);

        assertUnchangedPending();
        verify(this.importSubmissions).accept(eq(RUN_ID), any(PendingToolCall.class), eq(candidate));
    }

    @Test
    void committedAcceptanceEmitsSingleReceiptAndReturnsAccepted() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        ImportPrepareSubmission candidate = submission();
        when(this.importSubmissions.accept(eq(RUN_ID), any(PendingToolCall.class), eq(candidate)))
                .thenAnswer(invocation -> {
                    PendingToolCall pending = this.store.pendingRaw(RUN_ID, TOOL_CALL_ID);
                    pending.setStatus(PendingToolCall.APPROVED);
                    pending.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
                    pending.setAcceptanceAttempt("attempt-1");
                    pending.setReason("用户在确认门中批准");
                    pending.setOutcome(null);
                    pending.setCode(null);
                    Map<String, Object> stored = new java.util.LinkedHashMap<>(pending.getPreflight());
                    stored.put("submission", candidate.toWhitelistMap());
                    pending.setPreflight(stored);
                    this.store.putPending(RUN_ID, pending);
                    return new ImportSubmissionService.AcceptResult(ImportSubmissionService.Outcome.COMMITTED, pending,
                            "attempt-1");
                });

        ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                candidate);

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pendingRaw(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        verify(this.emitter).confirmDecision(any(PendingToolCall.class), eq("approve"), anyString(), eq(0L));
    }

    @Test
    void idempotentAcceptanceReturnsAcceptedWithoutSecondReceipt() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        PendingToolCall approved = this.store.pendingRaw(RUN_ID, TOOL_CALL_ID);
        approved.setStatus(PendingToolCall.APPROVED);
        when(this.importSubmissions.accept(eq(RUN_ID), any(PendingToolCall.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ImportSubmissionService.AcceptResult(ImportSubmissionService.Outcome.IDEMPOTENT,
                        approved, "attempt-1"));

        ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                submission());

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.emitter, never()).confirmDecision(any(), anyString(), any(), eq(0L));
    }

    @Test
    void pendingCommittingAcceptanceReturnsDuplicateWithoutWake() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.importSubmissions.accept(eq(RUN_ID), any(PendingToolCall.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ImportSubmissionService.AcceptResult(
                        ImportSubmissionService.Outcome.PENDING_COMMITTING,
                        this.store.pendingRaw(RUN_ID, TOOL_CALL_ID), "attempt-1"));

        ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                submission());

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        verify(this.emitter, never()).confirmDecision(any(), anyString(), any(), eq(0L));
    }

    @Test
    void existingCommittingPendingIsDelegatedBeforeDuplicateStatusCheck() {
        PendingToolCall committing = this.store.pendingRaw(RUN_ID, TOOL_CALL_ID);
        committing.setStatus(PendingToolCall.APPROVED);
        committing.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
        committing.setAcceptanceAttempt("attempt-existing");
        this.store.putPending(RUN_ID, committing);
        when(this.importSubmissions.accept(eq(RUN_ID), any(PendingToolCall.class), any()))
                .thenReturn(new ImportSubmissionService.AcceptResult(ImportSubmissionService.Outcome.IDEMPOTENT,
                        committing, "attempt-existing"));

        ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null, null);

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        verify(this.importSubmissions).accept(eq(RUN_ID), any(PendingToolCall.class), eq(null));
    }

    @Test
    void rejectionAndOtherToolsCannotCarryOrConsumeImportSubmission() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "不要了", null,
                submission()))
                .as("拒绝不得携带 importSubmission").isInstanceOf(IllegalArgumentException.class);
        assertUnchangedPending();

        String otherCallId = "call-create-task";
        PendingToolCall other = new PendingToolCall();
        other.setToolCallId(otherCallId);
        other.setName(AiToolNames.CREATE_TASK);
        other.setType("function");
        other.setArguments("{\"taskType\":\"IMPORT\"}");
        other.setKind(PendingToolCall.KIND_CONFIRM);
        other.setStatus(PendingToolCall.PENDING);
        other.setHostIssued(true);
        other.setPreflight(report("create-hash", true).asMap());
        this.store.putPending(RUN_ID, other);

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, otherCallId, true, null, null,
                submission()))
                .as("其它工具不得消费 importSubmission").isInstanceOf(IllegalArgumentException.class);
        PendingToolCall untouched = this.store.pendingRaw(RUN_ID, otherCallId);
        assertThat(untouched.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(untouched.getPreflight()).doesNotContainKey("submission");
    }

    @Test
    void rejectionCleansCandidatesAndWritesDecision() {
        ConfirmGate.Submission result = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "不要了");

        assertThat(result.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall rejected = this.store.pendingRaw(RUN_ID, TOOL_CALL_ID);
        assertThat(rejected.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        verify(this.importSubmissions).cleanupToolCandidates(RUN_ID, TOOL_CALL_ID);
        verify(this.emitter).confirmDecision(any(PendingToolCall.class), eq("reject"), anyString(), eq(0L));
    }

    private void assertUnchangedPending() {
        PendingToolCall pending = this.store.pendingRaw(RUN_ID, TOOL_CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).containsEntry("reportHash", "prep-old")
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNull();
    }

    private static ImportPrepareSubmission submission() {
        return new ImportPrepareSubmission("attempt-1", "EXCEL", List.of("COUNTRY"),
                List.of(new ImportPrepareSubmission.File("upload-1", "COUNTRY.xlsx", 12L, "xlsx",
                        List.of("COUNTRY"))), List.of());
    }

    private static ToolPreflightService.PreflightReport report(String hash, boolean pass) {
        return new ToolPreflightService.PreflightReport(pass, Map.of("taskId", String.valueOf(TASK_ID)),
                List.of(), "将启动预检", "A", null, null, hash);
    }
}
