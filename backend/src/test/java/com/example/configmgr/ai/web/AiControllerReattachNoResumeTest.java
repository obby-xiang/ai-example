package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d refresh/heal：reattach 不得再触发续跑（不得创建 run / 调用模型或工具）。
 */
class AiControllerReattachNoResumeTest {

    private static final String CID = "conv-reattach-b3d";

    private static final String RUN_ID = TestRunIds.of(CID, "reattach");

    private final RunStore store = mock(RunStore.class);

    private final ConfirmGate confirmGate = mock(ConfirmGate.class);

    private final RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final FrameStore frameStore = mock(FrameStore.class);

    private RequestContextUtils.SafeCloseable identity;

    private AiController controller;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        AiProperties properties = new AiProperties();
        properties.getPark().setEnabled(true);
        this.controller = new AiController(mock(AiAvailability.class), provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class),
                this.confirmGate, this.store, this.registry, this.cancellations,
                mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), properties,
                mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(this.controller, "frameStore", this.frameStore);
        ReflectionTestUtils.setField(this.controller, "recoveryCoordinator", this.coordinator);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setTurnId(RUN_ID);
        snapshot.setSessionId(CID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        when(this.frameStore.lastSeqIfKnown(RUN_ID)).thenReturn(java.util.OptionalLong.of(1L));
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        SseChatEmitter out = mock(SseChatEmitter.class);
        when(out.replayAndAttachWithStatus(any(), any(), anyBoolean()))
                .thenReturn(new SseChatEmitter.ReplayResult(1, false, false));
        when(this.registry.of(RUN_ID)).thenReturn(out);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void refreshReconnectAndHistoryNeverExecuteContinuation() {
        this.controller.events(RUN_ID, null);

        verify(this.coordinator, never()).expire(anyString(), anyString());
        verify(this.coordinator, never()).executeContinuation(anyString(), anyString(), any(), anyString());
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }
}
