package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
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

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private ConfirmGate gate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.registry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
        this.gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(), null, null);
        this.gate.setPreflight(this.preflight);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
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
    void approvalIsRefusedWhenImportPreparationBaselineChanged() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-new", true));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        verify(this.preflight, never()).inspectStartPrecheckLaunch(anyString(), any(AiContext.class));
    }

    @Test
    void approvalIsRefusedWhenImportLaunchPrecheckFails() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class)))
                .thenReturn(report("launch-fail", false));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getPreflight())
                .containsEntry("reportHash", "prep-old");
    }

    @Test
    void approvalRecordsLaunchFactsHashOnSamePendingAfterTwoStageChecks() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class)))
                .thenReturn(report("launch-new", true));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(approved.getPreflight())
                .as("批准时把完整启动报告/launchFactsHash 写入同一 pending.preflight")
                .containsEntry("reportHash", "launch-new");
    }

    private static ToolPreflightService.PreflightReport report(String hash, boolean pass) {
        return new ToolPreflightService.PreflightReport(pass, Map.of("taskId", String.valueOf(TASK_ID)),
                List.of(), "将启动预检", "A", null, null, hash);
    }
}
