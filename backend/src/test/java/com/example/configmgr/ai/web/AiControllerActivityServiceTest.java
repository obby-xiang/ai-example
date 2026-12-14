package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClientRequestRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.ResumeCommand;
import com.example.configmgr.ai.run.ResumeDecision;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionActivityService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 控制器活动续期接线（迁移自旧 AiControllerActivityRenewalTest）与 /confirm 成功/失败语义。
 */
@ExtendWith(OutputCaptureExtension.class)
class AiControllerActivityServiceTest {

    private static final String SESSION = "1001";

    private static final String RUN = TestRunIds.of(SESSION, "activity-renewal");

    private static final String CARD = "card-1";

    private final AiAvailability availability = mock(AiAvailability.class);

    private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

    private final RunStore runStore = mock(RunStore.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ClientRequestRegistry clientRequests = mock(ClientRequestRegistry.class);

    private final RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);

    private final SessionActivityService activity = mock(SessionActivityService.class);

    private final FrameStore frameStore = mock(FrameStore.class);

    private RequestContextUtils.SafeCloseable identity;

    private AiController controller;

    @BeforeEach
    void setUp() {
        when(this.frameStore.lastSeqIfKnown(RUN)).thenReturn(OptionalLong.of(1L));
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.redisAvailability.isAvailable()).thenReturn(true);
        when(this.runStore.instanceId()).thenReturn("inst");
        when(this.runStore.get(RUN)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        when(this.cancellations.status(anyString())).thenReturn(Map.of("cancelled", false));
        when(this.cancellations.cancel(anyString(), anyString()))
                .thenReturn(new CancellationRegistry.CancelResult(true, false, RUN));
        this.controller = controller();
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
            this.identity = null;
        }
    }

    @Test
    void cancelRunRenewsSessionActivityOnce() throws Exception {
        mockMvc().perform(post("/api/ai/cancel/" + RUN)).andExpect(status().isOk());

        verify(this.activity).recordUserActivity(eq(SESSION));
    }

    @Test
    void cancelClientRequestRenewsSessionActivityEvenWithoutBoundRun() throws Exception {
        when(this.clientRequests.cancel(eq(SESSION), eq("req-1")))
                .thenReturn(new ClientRequestRegistry.CancelOutcome(true, false, null));

        mockMvc().perform(post("/api/ai/cancel/client-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + SESSION + "\",\"clientRequestId\":\"req-1\"}"))
                .andExpect(status().isOk());

        verify(this.activity).recordUserActivity(eq(SESSION));
    }

    @Test
    void renewalFailureDoesNotChangeResponseAndLogsWarn(CapturedOutput output) throws Exception {
        when(this.activity.recordUserActivity(eq(SESSION))).thenThrow(new IllegalStateException("renewal boom"));

        mockMvc().perform(post("/api/ai/cancel/" + RUN)).andExpect(status().isOk());

        assertThat(output.getAll()).contains("session activity renewal after user action failed");
    }

    @Test
    void eventsProbeDoesNotRenewActivity() throws Exception {
        mockMvc().perform(get("/api/ai/events/" + RUN).param("probe", "1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());

        verify(this.activity, never()).recordUserActivity(anyString());
    }

    @Test
    void confirmApprovedRenewsSessionActivityOnce() {
        stubDecision("APPROVED", PendingStatus.APPROVED);

        ResponseEntity<?> response = confirm();

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        verify(this.activity).recordUserActivity(eq(SESSION));
    }

    @Test
    void confirmAlreadySettledRenewsSessionActivityOnce() {
        stubDecision("ALREADY_SETTLED", null);

        ResponseEntity<?> response = confirm();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(this.activity).recordUserActivity(eq(SESSION));
    }

    @Test
    void confirmRejectedDoesNotRenewSessionActivity() {
        stubDecision("REJECTED", null);

        ResponseEntity<?> response = confirm();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(this.activity, never()).recordUserActivity(anyString());
    }

    @Test
    void confirmConflictDoesNotRenewSessionActivity() {
        stubDecision("VERSION_MISMATCH", null);

        ResponseEntity<?> response = confirm();

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        verify(this.activity, never()).recordUserActivity(anyString());
    }

    @Test
    void confirmUnavailableDoesNotRenewSessionActivity() {
        stubDecision("UNAVAILABLE", null);

        ResponseEntity<?> response = confirm();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        verify(this.activity, never()).recordUserActivity(anyString());
    }

    @Test
    void confirmPendingReadFailureDoesNotRenewSessionActivity() {
        when(this.runStore.pending(eq(RUN), anyString())).thenThrow(new RuntimeException("read boom"));

        ResponseEntity<?> response = confirm();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        verify(this.activity, never()).recordUserActivity(anyString());
    }

    private void stubDecision(String outcome, PendingStatus cardStatus) {
        doReturn(new RecoveryExecutionResult(outcome, null, SESSION, RUN, "new-run", CARD, cardStatus))
                .when(this.coordinator).execute(eq(SESSION), eq(RUN), any(ResumeCommand.class));
    }

    private ResponseEntity<?> confirm() {
        return this.controller.confirm(new ConfirmRequest(SESSION, RUN, CARD, ResumeDecision.APPROVE, 3,
                null, null, null));
    }

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(this.controller).build();
    }

    private AiController controller() {
        AiController built = new AiController(this.availability, provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class),
                mock(ConfirmGate.class), this.runStore, mock(RunRegistry.class), this.cancellations,
                this.redisAvailability, mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(Environment.class), mock(com.example.configmgr.job.service.JobWatchdog.class));
        ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
        ReflectionTestUtils.setField(built, "frameStore", this.frameStore);
        ReflectionTestUtils.setField(built, "clientRequests", this.clientRequests);
        ReflectionTestUtils.setField(built, "sessionActivityService", this.activity);
        ReflectionTestUtils.setField(built, "recoveryCoordinator", this.coordinator);
        return built;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }

    private static RunSnapshot snapshot(String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN);
        snapshot.setSessionId(SESSION);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(status);
        return snapshot;
    }
}
