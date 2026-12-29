package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.recovery.TestRecoveryWorkQueue;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StartupResumeRunnerConversationVersionTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String RUN_ID = "run-startup-version";

    private static final String SESSION = "1001";

    private static final TenantUser IDENTITY = new TenantUser(TENANT, USER);

    private final AiProperties properties = new AiProperties();

    private final RunStore store = mock(RunStore.class);

    private final ResumeService resumeService = mock(ResumeService.class);

    private final AiAvailability availability = mock(AiAvailability.class);

    private StartupResumeRunner runner() {
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.store.instanceId()).thenReturn("inst-version");
        when(this.store.leaseService()).thenReturn(null);
        when(this.store.get(RUN_ID, TENANT, USER)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        doThrow(AiConversationVersionException.unsupported(SESSION))
                .when(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        return new StartupResumeRunner(this.resumeService, this.store, this.properties, this.availability);
    }

    private static RunSnapshot snapshot(String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setLanguage("ZH");
        snapshot.setStatus(status);
        snapshot.setContext(AiContext.empty().toMap());
        return snapshot;
    }

    private static Map<String, Object> candidate(String status, boolean cancelled) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("runId", RUN_ID);
        run.put("tenantId", TENANT);
        run.put("userId", USER);
        run.put("sessionId", SESSION);
        run.put("status", status);
        run.put("cancelled", cancelled);
        run.put("unresolvedExternal", List.of());
        run.put("zombieRunning", false);
        run.put("updatedAtMs", System.currentTimeMillis() - 600_000L);
        run.put("activeAtMs", System.currentTimeMillis() - 600_000L);
        return run;
    }

    @Test
    void oldVersionStartupCandidateIsSkippedBeforeResumeOrOffer() {
        StartupResumeRunner runner = runner();
        when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RunSnapshot.SUSPENDED, false)));

        Map<String, Object> report = runner.scan(true);

        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.resumeService, never()).resume(anyString());
        verify(this.resumeService, never()).resume(anyString(), anyBoolean());
        assertThat((List<?>) report.get("resumed")).isEmpty();
        runner.destroyRuntimeSweep();
    }

    @Test
    void oldVersionTerminalCandidateDoesNotBackfillTerminalFrame() {
        StartupResumeRunner runner = runner();
        when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RunSnapshot.DONE, false)));

        runner.scan(true);

        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.resumeService, never()).reconcileTerminalFrame(anyString(), anyLong(), anyLong(), anyString());
        runner.destroyRuntimeSweep();
    }

    @Test
    void oldVersionRuntimeCancelAndExpiryAreSkippedBeforeWrites() {
        StartupResumeRunner runner = runner();
        ConfirmGate confirmGate = mock(ConfirmGate.class);
        ReflectionTestUtils.setField(runner, "confirmGate", confirmGate);
        when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RunSnapshot.RUNNING, true)));

        runner.sweep();

        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(this.resumeService, never()).cancelConfirmed(anyString());
        verify(confirmGate, never()).convergeExpiredParkedFrontend(anyString());
        verify(this.resumeService, never()).resume(anyString());
        runner.destroyRuntimeSweep();
    }

    @Test
    void oldVersionStartupExpiryPrePassIsSkippedBeforeConfirmGate() {
        StartupResumeRunner runner = runner();
        ConfirmGate confirmGate = mock(ConfirmGate.class);
        ReflectionTestUtils.setField(runner, "confirmGate", confirmGate);
        when(this.store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt()))
                .thenReturn(List.of(new RunStore.RecoveryCandidate(
                        new RunKeyScope.IndexRef(TENANT, USER, RUN_ID), 500L,
                        RunKeyScope.indexMember(TENANT, USER, RUN_ID))));
        when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of());

        runner.scan(true);

        verify(this.store).requireCurrentConversationVersion(SESSION, TENANT, USER);
        verify(confirmGate, never()).convergeExpiredParkedFrontend(anyString());
        runner.destroyRuntimeSweep();
    }

    @Test
    void oldVersionOfferAndWorkHandlerAreSkippedBeforeQueueOrResume() throws Exception {
        StartupResumeRunner runner = runner();
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        runner.setRecoveryWorkQueueForTest(queue);

        RecoveryOfferResult offer = ReflectionTestUtils.invokeMethod(runner, "offerStartupWork", RUN_ID, TENANT, USER,
                false, System.currentTimeMillis(), 0, true);

        assertThat(offer == null || !offer.isAccepted()).isTrue();
        verify(queue, never()).offer(any(), anyString(), any());
        verify(queue, never()).offerIfAbsent(any(), anyString(), any());

        ArgumentCaptor<com.example.configmgr.ai.recovery.RecoveryWorkHandler> handler =
                ArgumentCaptor.forClass(com.example.configmgr.ai.recovery.RecoveryWorkHandler.class);
        verify(queue).registerHandler(any(), handler.capture());
        com.example.configmgr.ai.recovery.RecoveryWorkContext context =
                mock(com.example.configmgr.ai.recovery.RecoveryWorkContext.class);
        when(context.identity()).thenReturn(IDENTITY);
        when(context.runId()).thenReturn(RUN_ID);
        when(context.chain()).thenReturn(RecoveryChain.startupFollowUp(System.currentTimeMillis(), 0, false));
        handler.getValue().handle(context);

        verify(this.resumeService, never()).resume(anyString(), anyBoolean());
        verify(context, never()).complete();
        verify(context, never()).retry(any());
        verify(context, never()).handoff();
        runner.destroyRuntimeSweep();
    }

    @Test
    void currentVersionCandidateStillResumes() {
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.store.instanceId()).thenReturn("inst-version");
        when(this.store.leaseService()).thenReturn(null);
        when(this.store.get(RUN_ID, TENANT, USER)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RunSnapshot.SUSPENDED, false)));
        when(this.resumeService.resume(eq(RUN_ID), anyBoolean())).thenReturn(
                new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID, "resumed", true)));
        StartupResumeRunner runner = new StartupResumeRunner(this.resumeService, this.store, this.properties,
                this.availability);

        Map<String, Object> report = runner.scan(true);

        verify(this.resumeService).resume(RUN_ID, false);
        assertThat((List<?>) report.get("resumed")).hasSize(1);
        runner.destroyRuntimeSweep();
    }

}
