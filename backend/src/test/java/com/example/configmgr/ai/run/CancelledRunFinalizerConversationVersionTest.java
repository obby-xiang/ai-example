package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.ScheduledExecutorService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CancelledRunFinalizerConversationVersionTest {

    private static final String RUN_ID = "run-finalizer-version";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private RequestContextUtils.SafeCloseable identity;

    private final ScheduledExecutorService retryExecutor = mock(ScheduledExecutorService.class);

    private final ResumeService resumeService = mock(ResumeService.class);

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(TENANT, USER);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void oldVersionOrdinaryFinalizerIsRejectedWithoutCancelConfirmedOrRetry() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(this.resumeService);
        CancelledRunFinalizer finalizer = new CancelledRunFinalizer(provider, Runnable::run, new AiProperties(),
                this.retryExecutor);

        assertThat(finalizer).isNotNull();
        finalizer.isHandedOff(RUN_ID, CancelledRunFinalizer.CAUSE_REQUEST);

        verify(this.resumeService, never()).cancelConfirmed(anyString());
        verify(this.retryExecutor, never()).schedule(any(Runnable.class), anyLong(),
                any(java.util.concurrent.TimeUnit.class));
    }

    @Test
    void purgeDirectCancelConfirmedDoesNotPassThroughFinalizerVersionGate() {
        RunStore store = mock(RunStore.class);
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("1001");
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setLanguage("ZH");
        snapshot.setStatus(RunSnapshot.RUNNING);
        when(store.get(RUN_ID)).thenReturn(snapshot);
        when(cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ResumeService service = new ResumeService(store, mock(RunRegistry.class), new MessageJsonCodec(),
                mock(ResilientChatService.class), mock(SpToolCallingManager.class),
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class), new AiProperties(),
                cancellations, new ToolResultLimiter(new AiProperties()));

        assertThat(service.cancelConfirmed(RUN_ID))
                .isEqualTo(ResumeService.CancelFinalize.CANCEL_FACT_UNCONFIRMED);

        verify(store, never()).requireCurrentConversationVersion(anyString(), anyLong(), anyLong());
    }

}
