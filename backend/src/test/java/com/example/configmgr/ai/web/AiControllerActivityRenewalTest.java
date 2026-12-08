package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClientRequestRegistry;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.session.SessionGate;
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
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R1-T5：取消（两处）与 resume 成功后的统一活动续期接线；失败不改主响应；probe 不续期。
 */
@ExtendWith(OutputCaptureExtension.class)
class AiControllerActivityRenewalTest {

    private static final String RUN = "r-1";
    private static final String SESSION = "1001";

    private final AiAvailability availability = mock(AiAvailability.class);
    private final RedisAvailability redisAvailability = mock(RedisAvailability.class);
    private final RunStore runStore = mock(RunStore.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ClientRequestRegistry clientRequests = mock(ClientRequestRegistry.class);
    private final ResumeService resumeService = mock(ResumeService.class);
    private final SessionActivityRenewal renewal = mock(SessionActivityRenewal.class);
    private final com.example.configmgr.ai.run.FrameStore frameStore =
            mock(com.example.configmgr.ai.run.FrameStore.class);

    private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

    private AiController controller;

    @BeforeEach
    void setUp() {
        when(this.frameStore.lastSeqIfKnown(RUN)).thenReturn(java.util.OptionalLong.of(1L));
        this.controller = controller();
        this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.redisAvailability.isAvailable()).thenReturn(true);
        when(this.runStore.instanceId()).thenReturn("inst");
        when(this.runStore.get(RUN)).thenReturn(snapshot(RunSnapshot.SUSPENDED));
        this.cancellations.status(RUN);
        when(this.cancellations.status(anyString())).thenReturn(Map.of("cancelled", false));
        when(this.cancellations.cancel(anyString(), anyString()))
                .thenReturn(new CancellationRegistry.CancelResult(true, false, RUN));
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

        verify(this.renewal).renewActivity(eq(1L), eq(101L), eq(SESSION), eq(RUN), anyString());
    }

    @Test
    void cancelClientRequestRenewsSessionActivityEvenWithoutBoundRun() throws Exception {
        when(this.clientRequests.cancel(eq(SESSION), eq("req-1")))
                .thenReturn(new ClientRequestRegistry.CancelOutcome(true, false, null));

        mockMvc().perform(post("/api/ai/cancel/client-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + SESSION + "\",\"clientRequestId\":\"req-1\"}"))
                .andExpect(status().isOk());

        verify(this.renewal).renewActivity(eq(1L), eq(101L), eq(SESSION), isNull(), anyString());
    }

    @Test
    void resumeAcceptedRenewsSessionActivityOnce() throws Exception {
        when(this.resumeService.resume(eq(RUN), any()))
                .thenReturn(new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN)));

        mockMvc().perform(post("/api/ai/runs/" + RUN + "/resume")).andExpect(status().isAccepted());

        verify(this.renewal).renewActivity(eq(1L), eq(101L), eq(SESSION), eq(RUN), anyString());
    }

    @Test
    void renewalFailureDoesNotChangeTheAuthoritativeResponse() throws Exception {
        when(this.renewal.renewActivity(eq(1L), eq(101L), eq(SESSION), eq(RUN), anyString()))
                .thenThrow(new IllegalStateException("renewal boom"));

        mockMvc().perform(post("/api/ai/cancel/" + RUN)).andExpect(status().isOk());
    }

    /**
     * 续期被明确判失败（返回 FAILED，不是抛异常）：主响应不变，但失败必须留可观测日志。
     */
    @Test
    void renewalResultFailedKeepsTheResponseAndIsLogged(CapturedOutput output) throws Exception {
        when(this.renewal.renewActivity(eq(1L), eq(101L), eq(SESSION), eq(RUN), anyString()))
                .thenReturn(SessionActivityRenewal.Result.FAILED);

        mockMvc().perform(post("/api/ai/cancel/" + RUN)).andExpect(status().isOk());

        assertThat(output.getAll()).contains("session activity renewal after user action did not renew")
                .contains("result=FAILED");
    }

    /**
     * 续期被跳过（别人持有 60s 窗口）：主响应不变，且不得报失败告警。
     */
    @Test
    void renewalResultSkippedKeepsTheResponseAndStaysQuiet(CapturedOutput output) throws Exception {
        when(this.renewal.renewActivity(eq(1L), eq(101L), eq(SESSION), eq(RUN), anyString()))
                .thenReturn(SessionActivityRenewal.Result.SKIPPED);

        mockMvc().perform(post("/api/ai/cancel/" + RUN)).andExpect(status().isOk());

        assertThat(output.getAll()).doesNotContain("session activity renewal after user action did not renew");
    }

    @Test
    void eventsProbeDoesNotRenewActivity() throws Exception {
        mockMvc().perform(get("/api/ai/events/" + RUN).param("probe", "1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());

        verify(this.renewal, never()).renewActivity(any(Long.class), any(Long.class), anyString(), anyString(),
                anyString());
    }

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(this.controller).build();
    }

    private AiController controller() {
        ObjectProvider<ResumeService> resumes = mock(ObjectProvider.class);
        when(resumes.getIfAvailable()).thenReturn(this.resumeService);
        AiController built = new AiController(this.availability, provider(), resumes, provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
                mock(ConfirmGate.class), this.runStore, mock(RunRegistry.class), this.cancellations,
                this.redisAvailability, mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(Environment.class), mock(com.example.configmgr.job.service.JobWatchdog.class));
        ReflectionTestUtils.setField(built, "inputSanitizer", new com.example.configmgr.ai.gate.InputSanitizer());
        ReflectionTestUtils.setField(built, "frameStore", this.frameStore);
        ReflectionTestUtils.setField(built, "clientRequests", this.clientRequests);
        ReflectionTestUtils.setField(built, "sessionActivityRenewal", this.renewal);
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
        snapshot.setMessageJson(new java.util.ArrayList<>());
        return snapshot;
    }
}
