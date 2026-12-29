package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryWorkContext;
import com.example.configmgr.ai.recovery.RecoveryWorkHandler;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConfirmGateConversationVersionTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String RUN_ID = "run-confirm-version";

    private static final String TOOL_CALL_ID = "call-confirm-version";

    private static final String SESSION = "1001";

    private final AiProperties properties = new AiProperties();

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);

    private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties,
            this.cancellations, this.beacon, List.of(), this.provider, Runnable::run, null, this.queue);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(TENANT, USER);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setLanguage("ZH");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        doThrow(AiConversationVersionException.unsupported(SESSION))
                .when(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void oldVersionSubmitDecisionIsRejectedBeforeAnyWrite() {
        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "同意");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.store, never()).pendingLenient(anyString(), anyString());
        verify(this.store, never()).tryApplyDecision(anyString(), any(PendingToolCall.class));
        verify(this.store, never()).putPending(anyString(), any(PendingToolCall.class));
        verify(this.store, never()).markDecidedSuspendedRecoveryDue(anyString(), anyString());
        verifyNoInteractions(this.registry);
    }

    @Test
    void oldVersionSubmitFrontendResultIsRejectedBeforeAnyWrite() {
        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID, "{}", "test",
                false, "OK", null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.store, never()).pendingLenient(anyString(), anyString());
        verify(this.store, never()).tryApplyDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void oldVersionTriggerExternalCycleDoesNotOfferClaimOrLease() {
        ConfirmGate.ResumeTrigger trigger = this.gate.triggerResumeForParked(RUN_ID);

        assertThat(trigger.triggered()).isFalse();
        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.queue, never()).offerExternalConfirmCycle(any(), anyString(), any());
        verify(this.queue, never()).claimRun(any(), anyString(), anyString());
        verify(this.store, never()).acquireRunLease(anyString());
        verify(this.store, never()).leaseService();
    }

    @Test
    void oldVersionExpiryConvergenceStopsBeforePendingReadOrDecision() {
        int converged = this.gate.convergeExpiredParkedFrontend(RUN_ID);

        assertThat(converged).isZero();
        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.store, never()).pendingsLenient(anyString());
        verify(this.store, never()).tryApplyDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void oldVersionScheduledParkExpiryOfferIsNotQueued() {
        ReflectionTestUtils.invokeMethod(this.gate, "scheduleParkedFrontendExpiry", RUN_ID,
                new PendingToolCall(), 120);

        verify(this.queue, never()).offerIfAbsent(any(), anyString(), any());
    }

}
