package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TerminalTranscriptOrderTest {

    private static final String RUN_ID = "run-terminal-order";

    private static final String SESSION_ID = "session-terminal-order";

    private final MessageJsonCodec codec = new MessageJsonCodec();

    @Test
    void doneSnapshotIsPersistedBeforeTranscriptAppend() {
        RunStore store = mock(RunStore.class);
        ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
        RunSnapshot snapshot = snapshot();
        when(store.get(RUN_ID)).thenReturn(snapshot);
        when(store.isWritePermitted(RUN_ID, "terminal snapshot/memory")).thenReturn(true);
        when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
        when(store.ledger(RUN_ID)).thenReturn(List.of());
        when(transcript.readPage(SESSION_ID, 1L, 101L, null, 500))
                .thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
        when(transcript.append(anyString(), anyLong(), anyLong(), any(), anyLong())).thenReturn(true);
        ResilientChatService service = service(store, transcript);

        persist(service, snapshot);

        InOrder order = inOrder(store, transcript);
        order.verify(store).save(snapshot);
        order.verify(transcript).append(anyString(), anyLong(), anyLong(), any(), anyLong());
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void transcriptFailureKeepsDoneSnapshotForResume() {
        RunStore store = mock(RunStore.class);
        ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
        RunSnapshot snapshot = snapshot();
        when(store.get(RUN_ID)).thenReturn(snapshot);
        when(store.isWritePermitted(RUN_ID, "terminal snapshot/memory")).thenReturn(true);
        when(store.isWritePermitted(RUN_ID, "memory convergence")).thenReturn(true);
        when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
        when(store.ledger(RUN_ID)).thenReturn(List.of());
        when(transcript.readPage(SESSION_ID, 1L, 101L, null, 500))
                .thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
        when(transcript.append(anyString(), anyLong(), anyLong(), any(), anyLong())).thenReturn(false);
        ResilientChatService service = service(store, transcript);

        persist(service, snapshot);

        verify(store).save(snapshot);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(snapshot.getFinalText()).isEqualTo("终");
    }

    @Test
    void degradedTerminalStillEmittedWhenMemoryReadFails() {
        RunStore store = mock(RunStore.class);
        ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
        RunSnapshot snapshot = snapshot();
        java.util.concurrent.atomic.AtomicBoolean failMemory = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(store.get(RUN_ID)).thenAnswer(invocation -> {
            if (failMemory.get()) {
                throw new IllegalStateException("memory read failed");
            }
            return snapshot;
        });
        when(store.isWritePermitted(RUN_ID, "terminal snapshot/memory")).thenReturn(true);
        when(store.isWritePermitted(RUN_ID, "memory convergence")).thenReturn(true);
        when(store.pendingsLenient(RUN_ID)).thenReturn(List.of());
        when(store.ledger(RUN_ID)).thenReturn(List.of());
        when(transcript.readPage(SESSION_ID, 1L, 101L, null, 500))
                .thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
        when(transcript.append(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(invocation -> {
            failMemory.set(true);
            return false;
        });
        ResilientChatService service = service(store, transcript);
        SseChatEmitter out = mock(SseChatEmitter.class);

        org.assertj.core.api.Assertions.assertThatCode(() -> persist(service, snapshot, out))
                .doesNotThrowAnyException();

        org.mockito.Mockito.verify(out).error(org.mockito.ArgumentMatchers.eq(
                        com.example.configmgr.common.ErrorCodes.AI_TRANSCRIPT_WRITE_FAILED),
                anyString(), org.mockito.ArgumentMatchers.argThat(extra ->
                        Boolean.TRUE.equals(extra.get("transcriptDegraded"))
                                && Boolean.FALSE.equals(extra.get("historyComplete"))
                                && RunSnapshot.DONE.equals(extra.get("runStatus"))));
    }

    private RunSnapshot snapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setCreatedAtMs(1L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setMessageJson(this.codec.serializeAll(List.of(new org.springframework.ai.chat.messages.UserMessage("问"))));
        snapshot.setContext(AiContext.empty().toMap());
        return snapshot;
    }

    private ResilientChatService service(RunStore store, ConversationTranscriptStore transcript) {
        ResilientChatService service = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class),
                this.codec, store, mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
                mock(AiSessionService.class), new AiProperties(), mock(CancellationRegistry.class),
                mock(ToolActivityBeacon.class), null);
        ReflectionTestUtils.setField(service, "transcript", transcript);
        return service;
    }

    private void persist(ResilientChatService service, RunSnapshot snapshot) {
        persist(service, snapshot, mock(SseChatEmitter.class));
    }

    private void persist(ResilientChatService service, RunSnapshot snapshot, SseChatEmitter out) {
        SpToolCallingManager.TurnTextCapture capture = new SpToolCallingManager.TurnTextCapture();
        capture.reset("终");
        Object accumulator = accumulator(capture);
        ReflectionTestUtils.invokeMethod(service, "persistSuccessSnapshot", RUN_ID, SESSION_ID, accumulator, 1,
                null, out, turnContext(), "", false, "终", "", "终", snapshot);
    }

    private Object turnContext() {
        try {
            Class<?> type = Class.forName("com.example.configmgr.ai.run.ResilientChatService$TurnContext");
            java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            return constructor.newInstance(0, 0, 0, 0, 0, "model", null, 1L, false, "provider", 0L, null, 0);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Object accumulator(SpToolCallingManager.TurnTextCapture capture) {
        try {
            java.lang.reflect.Constructor<?> constructor = Class.forName(
                            "com.example.configmgr.ai.run.ResilientChatService$Accumulator")
                    .getDeclaredConstructor(String.class, SpToolCallingManager.TurnTextCapture.class);
            constructor.setAccessible(true);
            return constructor.newInstance(RUN_ID, capture);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
