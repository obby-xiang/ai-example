package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 经公开终态出口 {@link ResilientChatService#clearTerminalRunState} 覆盖 {@code completeClientRequest}
 * 的 fallback 复读、非终态、空快照、空白 clientRequestId/sessionId、isCompleted true/false 与异常边界。
 */
@ExtendWith(OutputCaptureExtension.class)
class ResilientChatServiceCompleteClientRequestTest {

    private static final String RUN_ID = "run-complete-client-request";

    private static final long TENANT_ID = 7L;

    private static final long USER_ID = 11L;

    private static final String SESSION_ID = "session-complete-client-request";

    private static final String CLIENT_REQUEST_ID = "client-request-1";

    private final RunStore store = mock(RunStore.class);

    private final ClientRequestRegistry clientRequests = mock(ClientRequestRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private ResilientChatService service;

    @BeforeEach
    void setUp() {
        this.service = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class),
                new MessageJsonCodec(), this.store, mock(RunRegistry.class), mock(ToolRegistry.class),
                mock(ContextBuilder.class), mock(AiSessionService.class), new AiProperties(),
                mock(CancellationRegistry.class), this.beacon, mock(ScheduledExecutorService.class));
        ReflectionTestUtils.setField(this.service, "clientRequests", this.clientRequests);
    }

    @Test
    void handedOverTerminalSnapshotCompletesWithoutReread() {
        RunSnapshot snapshot = snapshot(RunSnapshot.DONE, CLIENT_REQUEST_ID, SESSION_ID);
        when(this.clientRequests.isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID))
                .thenReturn(true);

        this.service.clearTerminalRunState(RUN_ID, snapshot);

        verify(this.store, never()).get(anyString());
        verify(this.clientRequests).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
    }

    @Test
    void nullHandedOverSnapshotRereadsTerminalSnapshotAndCompletes() {
        RunSnapshot snapshot = snapshot(RunSnapshot.FAILED, CLIENT_REQUEST_ID, SESSION_ID);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        when(this.clientRequests.isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID))
                .thenReturn(true);

        this.service.clearTerminalRunState(RUN_ID);

        verify(this.store).get(RUN_ID);
        verify(this.clientRequests).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
    }

    @Test
    void rereadNonTerminalSnapshotSkipsCompletion() {
        when(this.store.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.RUNNING, CLIENT_REQUEST_ID, SESSION_ID));

        this.service.clearTerminalRunState(RUN_ID);

        verify(this.store).get(RUN_ID);
        verify(this.clientRequests, never()).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
    }

    @Test
    void rereadEmptySnapshotSkipsCompletionAndLogsUnreadable(CapturedOutput output) {
        when(this.store.get(RUN_ID)).thenReturn(null);

        this.service.clearTerminalRunState(RUN_ID);

        verify(this.store).get(RUN_ID);
        verify(this.clientRequests, never()).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
        org.assertj.core.api.Assertions.assertThat(output.getAll())
                .contains("terminal completion skipped: snapshot unreadable runId=" + RUN_ID);
    }

    @Test
    void blankClientRequestIdOrSessionIdSkipsCompletion() {
        this.service.clearTerminalRunState(RUN_ID, snapshot(RunSnapshot.DONE, "", SESSION_ID));
        this.service.clearTerminalRunState(RUN_ID, snapshot(RunSnapshot.DONE, CLIENT_REQUEST_ID, "  "));

        verify(this.clientRequests, never()).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
        verify(this.clientRequests, never()).isCompleted(TENANT_ID, USER_ID, "  ", CLIENT_REQUEST_ID, RUN_ID);
        verify(this.clientRequests, never()).isCompleted(TENANT_ID, USER_ID, SESSION_ID, "", RUN_ID);
    }

    @Test
    void isCompletedFalseLogsInfoAndDoesNotThrow(CapturedOutput output) {
        when(this.clientRequests.isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID))
                .thenReturn(false);

        this.service.clearTerminalRunState(RUN_ID, snapshot(RunSnapshot.DONE, CLIENT_REQUEST_ID, SESSION_ID));

        verify(this.clientRequests).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
        org.assertj.core.api.Assertions.assertThat(output.getAll())
                .contains("clientRequestId completion state not written runId=" + RUN_ID + " status=DONE");
    }

    @Test
    void isCompletedTrueDoesNotLogNotWrittenInfo(CapturedOutput output) {
        when(this.clientRequests.isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID))
                .thenReturn(true);

        this.service.clearTerminalRunState(RUN_ID, snapshot(RunSnapshot.CANCELLED, CLIENT_REQUEST_ID, SESSION_ID));

        verify(this.clientRequests).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
        org.assertj.core.api.Assertions.assertThat(output.getAll())
                .doesNotContain("clientRequestId completion state not written runId=" + RUN_ID);
    }

    @Test
    void completionRegistryExceptionIsCaughtAndWarned(CapturedOutput output) {
        when(this.clientRequests.isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID))
                .thenThrow(new IllegalStateException("registry unavailable"));

        assertThatCode(() -> this.service.clearTerminalRunState(RUN_ID,
                snapshot(RunSnapshot.DONE, CLIENT_REQUEST_ID, SESSION_ID))).doesNotThrowAnyException();

        verify(this.beacon).clearRun(RUN_ID);
        org.assertj.core.api.Assertions.assertThat(output.getAll())
                .contains("clientRequestId completion state write failed runId=" + RUN_ID);
    }

    @Test
    void rereadExceptionDegradesToUnreadableWithoutPropagating(CapturedOutput output) {
        when(this.store.get(RUN_ID)).thenThrow(new IllegalStateException("redis unavailable"));

        assertThatCode(() -> this.service.clearTerminalRunState(RUN_ID)).doesNotThrowAnyException();

        verify(this.store).get(RUN_ID);
        verify(this.clientRequests, never()).isCompleted(TENANT_ID, USER_ID, SESSION_ID, CLIENT_REQUEST_ID, RUN_ID);
        org.assertj.core.api.Assertions.assertThat(output.getAll())
                .contains("post-write snapshot reread failed runId=" + RUN_ID)
                .contains("terminal completion skipped: snapshot unreadable runId=" + RUN_ID);
    }

    @Test
    void missingClientRequestRegistrySkipsCompletionWithoutTouchingStore() {
        ResilientChatService bare = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class),
                new MessageJsonCodec(), this.store, mock(RunRegistry.class), mock(ToolRegistry.class),
                mock(ContextBuilder.class), mock(AiSessionService.class), new AiProperties(),
                mock(CancellationRegistry.class), this.beacon, mock(ScheduledExecutorService.class));

        bare.clearTerminalRunState(RUN_ID, snapshot(RunSnapshot.DONE, CLIENT_REQUEST_ID, SESSION_ID));

        verify(this.store, never()).get(anyString());
        verify(this.beacon).clearRun(RUN_ID);
    }

    private static RunSnapshot snapshot(String status, String clientRequestId, String sessionId) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setStatus(status);
        snapshot.setTenantId(TENANT_ID);
        snapshot.setUserId(USER_ID);
        snapshot.setClientRequestId(clientRequestId);
        snapshot.setSessionId(sessionId);
        return snapshot;
    }
}
