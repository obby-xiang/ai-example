package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryWorkContext;
import com.example.configmgr.ai.recovery.RecoveryWorkHandler;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ResumeNotifyListenerConversationVersionTest {

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

    private static final String RUN_ID = "run-notify-version";

    private static final String OWNER = "owner-a";

    private static final String SESSION = "1001";

    private static final long EPOCH = 7L;

    private static final class DenyingStore extends InMemoryRunStore {

        @Override
        public void requireCurrentConversationVersion(String sessionId, long tenantId, long userId) {
            throw AiConversationVersionException.unsupported(sessionId);
        }
    }

    private static ResumeService service(RunStore store) {
        return new ResumeService(store, mock(RunRegistry.class), new MessageJsonCodec(),
                mock(ResilientChatService.class), mock(SpToolCallingManager.class),
                mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(CancellationRegistry.class),
                new ToolResultLimiter(new AiProperties()));
    }

    private static void seeded(InMemoryRunStore store) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setLanguage("ZH");
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            store.save(snapshot);
        }
    }

    private static ResumeNotifyBus bus(AtomicReference<Consumer<String>> callback) {
        ResumeNotifyBus bus = mock(ResumeNotifyBus.class);
        when(bus.subscribe(any(), anyString(), any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(2));
            return (ResumeNotifyBus.Subscription) () -> {
            };
        });
        return bus;
    }

    @Test
    void oldVersionRegistrationDoesNotOfferVerification() {
        DenyingStore store = new DenyingStore();
        seeded(store);
        ResumeNotifyBus bus = bus(new AtomicReference<>());
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, mock(ResumeNotifyTruth.class),
                mock(ResumeNotifyTrigger.class));
        listener.setResumeServiceForTest(service(store));
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        when(queue.offerIfAbsent(any(), anyString(), any())).thenReturn(
                RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CHAINS, "version"));
        when(queue.offer(any(), anyString(), any())).thenReturn(
                RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CHAINS, "version"));
        listener.setRecoveryWorkQueueForTest(queue);

        listener.isRegistered(IDENTITY, RUN_ID, OWNER, EPOCH);

        verify(queue, never()).offerIfAbsent(any(), anyString(), any());
        verify(queue, never()).offer(any(), anyString(), any());
    }

    @Test
    void oldVersionNotificationDoesNotTriggerResume() {
        DenyingStore store = new DenyingStore();
        seeded(store);
        AtomicReference<Consumer<String>> callback = new AtomicReference<>();
        ResumeNotifyBus bus = bus(callback);
        ResumeNotifyTruth truth = mock(ResumeNotifyTruth.class);
        ResumeNotifyTrigger trigger = mock(ResumeNotifyTrigger.class);
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        listener.setResumeServiceForTest(service(store));

        assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, EPOCH)).isTrue();
        callback.get().accept(RUN_ID);

        verifyNoInteractions(truth, trigger);
    }

    @Test
    void oldVersionNotifyHandlerDoesNotVerifyLeaseOrSettle() throws Exception {
        DenyingStore store = new DenyingStore();
        seeded(store);
        AtomicReference<Consumer<String>> callback = new AtomicReference<>();
        ResumeNotifyTruth truth = mock(ResumeNotifyTruth.class);
        ResumeNotifyTrigger trigger = mock(ResumeNotifyTrigger.class);
        ResumeNotifyListener listener = new ResumeNotifyListener(bus(callback), truth, trigger);
        listener.setResumeServiceForTest(service(store));
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        listener.setRecoveryWorkQueueForTest(queue);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<RecoveryWorkHandler> handler = ArgumentCaptor.forClass(RecoveryWorkHandler.class);
        verify(queue).registerHandler(eq(com.example.configmgr.ai.recovery.RecoveryChainType.NOTIFY_VERIFY),
                handler.capture());
        RecoveryWorkContext context = mock(RecoveryWorkContext.class);
        when(context.identity()).thenReturn(IDENTITY);
        when(context.runId()).thenReturn(RUN_ID);
        when(context.chain()).thenReturn(RecoveryChain.notifyVerify(1L, 101L, RUN_ID, OWNER, EPOCH,
                System.currentTimeMillis(), 0, 0, true));

        handler.getValue().handle(context);

        verifyNoInteractions(truth, trigger);
        verify(context, never()).complete();
        verify(context, never()).retry(any());
        verify(context, never()).handoff();
    }

    @Test
    void oldVersionNotificationLostDoesNotReconcileTerminalFrame() {
        DenyingStore store = new DenyingStore();
        seeded(store);
        AtomicReference<Consumer<String>> callback = new AtomicReference<>();
        ResumeNotifyBus bus = bus(callback);
        ResumeService resumeService = mock(ResumeService.class);
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, mock(ResumeNotifyTruth.class),
                mock(ResumeNotifyTrigger.class));
        listener.setResumeServiceForTest(resumeService);
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        when(queue.offerIfAbsent(any(), anyString(), any())).thenReturn(RecoveryOfferResult.offered());
        when(queue.offer(any(), anyString(), any())).thenReturn(
                RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CHAINS, "version"));
        listener.setRecoveryWorkQueueForTest(queue);

        listener.isRegistered(IDENTITY, RUN_ID, OWNER, EPOCH);
        callback.get().accept(RUN_ID);

        verify(resumeService, never()).reconcileTerminalFrame(anyString(), anyLong(), anyLong(), anyString());
    }

    @Test
    void currentVersionNotificationDirectStillTriggersResume() {
        InMemoryRunStore store = new InMemoryRunStore();
        seeded(store);
        AtomicReference<Consumer<String>> callback = new AtomicReference<>();
        ResumeNotifyBus bus = bus(callback);
        ResumeNotifyTruth truth = mock(ResumeNotifyTruth.class);
        when(truth.verifyLease(IDENTITY, RUN_ID, OWNER, EPOCH)).thenReturn(ResumeNotifyTruth.LeaseState.HELD);
        when(truth.isResumeReady(IDENTITY, RUN_ID)).thenReturn(true);
        ResumeNotifyTrigger trigger = mock(ResumeNotifyTrigger.class);
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        listener.setResumeServiceForTest(service(store));

        assertThat(listener.isRegistered(IDENTITY, RUN_ID, OWNER, EPOCH)).isTrue();
        callback.get().accept(RUN_ID);

        verify(trigger).triggerResume(RUN_ID, false, true);
    }

}
