package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 已有挂起轮的人工入口必须按 run 反查会话并失败关闭：会话自然过期/已销毁时
 * {@code /confirm}、{@code /frontend-tool-result}、{@code /resume} 在写决策/回灌/续跑之前返回 410；
 * 会话状态读不出来返回 503（不冒充过期）；ALIVE 与既有归属出口保持不变。
 */
class AiControllerRunSessionGuardTest {

    private static final String RUN_ID = "run-session-guard";

    private static final String TOOL_CALL_ID = "call-session-guard";

    private static final String SESSION_ID = "1001";

    private final RequestContextUtils.SafeCloseable identity = RequestContextUtils.useContext(1L, 101L);

    private final AiAvailability availability = mock(AiAvailability.class);

    private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

    private final RunStore runStore = mock(RunStore.class);

    private final RunRegistry runRegistry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final AiSessionService sessionService = mock(AiSessionService.class);

    private final ResumeService resumeService = mock(ResumeService.class);

    private AiController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.redisAvailability.isAvailable()).thenReturn(true);
        when(this.redisAvailability.reason()).thenReturn("redis down");
        when(this.redisAvailability.describeForResponse()).thenReturn(Map.of());
        when(this.runStore.instanceId()).thenReturn("instance-test");
        when(this.runStore.touchActiveRun(RUN_ID)).thenReturn(true);
        when(this.runStore.get(RUN_ID)).thenReturn(snapshot(1L, 101L));
        ObjectProvider<ResilientChatService> chatProvider = mock(ObjectProvider.class);
        ObjectProvider<ResumeService> resumeProvider = mock(ObjectProvider.class);
        when(resumeProvider.getIfAvailable()).thenReturn(this.resumeService);
        ObjectProvider<StartupResumeRunner> startupProvider = mock(ObjectProvider.class);
        this.controller = new AiController(this.availability, chatProvider, resumeProvider, startupProvider,
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class), this.gate,
                this.runStore, this.runRegistry, mock(CancellationRegistry.class), this.redisAvailability,
                mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
                mock(com.example.configmgr.job.service.JobWatchdog.class));
        ReflectionTestUtils.setField(this.controller, "inputSanitizer", new InputSanitizer());
        ReflectionTestUtils.setField(this.controller, "aiSessionService", this.sessionService);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void confirmRejectsExpiredPurgedAndUnreadableSessionStatesBeforeDecision() {
        when(this.runStore.pendingLenient(RUN_ID, TOOL_CALL_ID)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
        when(this.gate.submitDecision(anyString(), anyString(), anyBoolean(), any())).thenReturn(accepted());

        when(this.sessionService.status(SESSION_ID)).thenReturn(AiSessionService.SessionState.EXPIRED);
        ResponseEntity<?> expired = this.controller.confirm(
                new ConfirmRequest(RUN_ID, TOOL_CALL_ID, true, null, null, null));
        assertThat(expired.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(expired.getBody().toString()).contains(ErrorCodes.SESSION_EXPIRED).contains("NEW_SESSION");

        when(this.sessionService.status(SESSION_ID)).thenReturn(AiSessionService.SessionState.PURGED);
        ResponseEntity<?> purged = this.controller.confirm(
                new ConfirmRequest(RUN_ID, TOOL_CALL_ID, true, null, null, null));
        assertThat(purged.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(purged.getBody().toString()).contains(ErrorCodes.SESSION_PURGED);

        when(this.sessionService.status(SESSION_ID)).thenThrow(new AiStateUnavailableException("redis down"));
        ResponseEntity<?> unreadable = this.controller.confirm(
                new ConfirmRequest(RUN_ID, TOOL_CALL_ID, true, null, null, null));
        assertThat(unreadable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(unreadable.getBody().toString()).contains(ErrorCodes.AI_REDIS_UNAVAILABLE);

        verify(this.runStore, never()).touchActiveRun(RUN_ID);
        verify(this.runStore, never()).pendingLenient(anyString(), anyString());
        verifyNoInteractions(this.gate);
    }

    @Test
    void frontendResultRejectsExpiredSessionBeforeCallbackSideEffect() {
        when(this.runStore.pendingLenient(RUN_ID, TOOL_CALL_ID)).thenReturn(pending(PendingToolCall.KIND_FRONTEND));
        when(this.gate.submitFrontendResult(anyString(), anyString(), any(), any(), anyBoolean(), any(), any(),
                isNull(), isNull()))
                .thenReturn(accepted());
        when(this.sessionService.status(SESSION_ID)).thenReturn(AiSessionService.SessionState.EXPIRED);

        ResponseEntity<?> response = this.controller.frontendToolResult(
                new FrontendToolResultRequest(RUN_ID, TOOL_CALL_ID, "", "http-post", false, null, null, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody().toString()).contains(ErrorCodes.SESSION_EXPIRED);
        verify(this.runStore, never()).touchActiveRun(RUN_ID);
        verify(this.runStore, never()).pendingLenient(anyString(), anyString());
        verifyNoInteractions(this.gate);
    }

    @Test
    void resumeRejectsExpiredSessionBeforeResumeSideEffect() {
        when(this.sessionService.status(SESSION_ID)).thenReturn(AiSessionService.SessionState.EXPIRED);
        when(this.resumeService.resume(anyString(), any())).thenReturn(
                new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID)));

        ResponseEntity<?> response = this.controller.resume(RUN_ID);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody().toString()).contains(ErrorCodes.SESSION_EXPIRED);
        verify(this.resumeService, never()).resume(anyString(), any());
    }

    @Test
    void aliveSessionKeepsConfirmFrontendAndResumeWorking() {
        when(this.sessionService.status(SESSION_ID)).thenReturn(AiSessionService.SessionState.ALIVE);
        when(this.runStore.pendingLenient(RUN_ID, TOOL_CALL_ID))
                .thenReturn(pending(PendingToolCall.KIND_CONFIRM), pending(PendingToolCall.KIND_FRONTEND));
        when(this.gate.submitDecision(anyString(), anyString(), anyBoolean(), any())).thenReturn(accepted());
        when(this.gate.submitFrontendResult(anyString(), anyString(), any(), any(), anyBoolean(), any(), any(),
                isNull(), isNull()))
                .thenReturn(accepted());
        when(this.resumeService.resume(anyString(), any())).thenReturn(
                new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID)));

        ResponseEntity<?> confirmed = this.controller.confirm(
                new ConfirmRequest(RUN_ID, TOOL_CALL_ID, true, null, null, null));
        ResponseEntity<?> frontend = this.controller.frontendToolResult(
                new FrontendToolResultRequest(RUN_ID, TOOL_CALL_ID, "", "http-post", false, null, null, null));
        ResponseEntity<?> resumed = this.controller.resume(RUN_ID);

        assertThat(confirmed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(frontend.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resumed.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        verify(this.runStore, times(2)).touchActiveRun(RUN_ID);
        verify(this.gate).submitDecision(anyString(), anyString(), anyBoolean(), any());
        verify(this.gate).submitFrontendResult(anyString(), anyString(), any(), any(), anyBoolean(), any(), any(),
                isNull(), isNull());
        verify(this.resumeService).resume(anyString(), any());
    }

    @Test
    void foreignRunKeepsExistingOutletWithoutSessionProbe() {
        when(this.runStore.get(RUN_ID)).thenReturn(snapshot(2L, 202L));
        when(this.runStore.pendingLenient(RUN_ID, TOOL_CALL_ID)).thenReturn(null);
        when(this.gate.submitDecision(anyString(), anyString(), anyBoolean(), any())).thenReturn(
                new ConfirmGate.Submission(ConfirmGate.Outcome.NOT_FOUND, null, false, null));

        ResponseEntity<?> response = this.controller.confirm(
                new ConfirmRequest(RUN_ID, TOOL_CALL_ID, true, null, null, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verifyNoInteractions(this.sessionService);
    }

    private RunSnapshot snapshot(long tenantId, long userId) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setTenantId(tenantId);
        snapshot.setUserId(userId);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        return snapshot;
    }

    private PendingToolCall pending(String kind) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName("create_task");
        pending.setKind(kind);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setArguments("{}");
        return pending;
    }

    private ConfirmGate.Submission accepted() {
        return new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending(PendingToolCall.KIND_CONFIRM),
                false, null);
    }
}
