package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.B1TestFactStore;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpToolCallingManagerHistoryTest {

    private static final String SESSION_ID = "conv-1";

    private static final String RUN_ID = "run-1";

    @Test
    void b1HistoryAppendsCurrentUserWhenCurrentRunHasNoTurn() {
        B1TestFactStore facts = new B1TestFactStore();
        seedPreviousToolRound(facts);
        SpToolCallingManager manager = manager(mock(RunStore.class), facts);

        List<Message> history = b1History(manager, run("新请求"));

        assertThat(history.getLast()).isInstanceOf(UserMessage.class);
        assertThat(history.getLast().getText()).isEqualTo("新请求");
        assertThat(currentTurnPartIds(history)).doesNotContain("prior");
    }

    @Test
    void b1HistoryDoesNotDuplicateCurrentUserWhenCurrentRunTurnExists() {
        B1TestFactStore facts = new B1TestFactStore();
        seedPreviousToolRound(facts);
        MessageTurnFactAdapter.AdaptedTurn current = new MessageTurnFactAdapter().adapt(RUN_ID,
                facts.load(SESSION_ID).epoch(), RUN_ID, "DONE", Instant.now(),
                List.of(new UserMessage("新请求"), new AssistantMessage("本轮已答")));
        facts.append(SESSION_ID, current.turn());
        SpToolCallingManager manager = manager(mock(RunStore.class), facts);

        List<Message> history = b1History(manager, run("新请求"));

        assertThat(history.stream().filter(message -> message instanceof UserMessage
                && "新请求".equals(message.getText()))).hasSize(1);
        assertThat(history.getLast()).isInstanceOf(AssistantMessage.class);
        assertThat(history.getLast().getText()).isEqualTo("本轮已答");
    }

    @Test
    void sameRequestTextAsPreviousRunStillDropsPreviousToolCall() {
        B1TestFactStore facts = new B1TestFactStore();
        facts.seedHistory(SESSION_ID, "seed-same-text", List.of(new UserMessage("新请求"),
                toolCallAssistant("prior"),
                toolResponse("prior")));
        SpToolCallingManager manager = manager(mock(RunStore.class), facts);

        List<Message> history = b1History(manager, run("新请求"));

        assertThat(history.stream().filter(message -> message instanceof UserMessage
                && "新请求".equals(message.getText()))).hasSize(2);
        assertThat(history.getLast()).isInstanceOf(UserMessage.class);
        assertThat(currentTurnPartIds(history)).doesNotContain("prior");
    }

    @Test
    void toolBatchAppendUsesCurrentTurnAndDoesNotReusePriorToolCall() {
        B1TestFactStore facts = new B1TestFactStore();
        seedPreviousToolRound(facts);
        RunSnapshot snapshot = run("新请求");
        RunStore store = mock(RunStore.class);
        when(store.get(RUN_ID)).thenReturn(snapshot);
        SpToolCallingManager manager = manager(store, facts);
        List<Message> history = new java.util.ArrayList<>(b1History(manager, snapshot));
        history.add(toolCallAssistant("call-now"));
        history.add(toolResponse("call-now"));

        ReflectionTestUtils.invokeMethod(manager, "appendHistoryFacts", RUN_ID, history, "RUNNING");

        TurnFact appended = facts.appendedTurns().getLast();
        List<String> partIds = appended.messages().stream()
                .flatMap(message -> message.parts().stream())
                .map(PartFact::partId)
                .toList();
        assertThat(partIds).contains(RUN_ID + ":m2:tool:1").doesNotContain("call-now", "prior");
        assertThat(appended.messages()).extracting(MessageFact::role)
                .containsExactly("user", "assistant", "tool");
    }

    @Test
    void b1HistoryPropagatesPendingReadFailureInsteadOfEmptyFallback() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        AiStateUnavailableException failure = new AiStateUnavailableException("pending read failed");
        when(facts.listPending(SESSION_ID)).thenThrow(failure);
        SpToolCallingManager manager = manager(mock(RunStore.class), facts);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(manager, "b1History", run("新请求")))
                .isSameAs(failure);
    }

    @Test
    void b1HistoryPropagatesTailReadFailureInsteadOfEmptyFallback() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        AiStateUnavailableException failure = new AiStateUnavailableException("tail read failed");
        when(facts.listPending(SESSION_ID)).thenReturn(List.of());
        when(facts.loadTail(SESSION_ID, 10, Set.of())).thenThrow(failure);
        SpToolCallingManager manager = manager(mock(RunStore.class), facts);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(manager, "b1History", run("新请求")))
                .isSameAs(failure);
    }

    @Test
    void b1HistoryLoadsTenTailTurnsWhenNoPendingCards() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        when(facts.listPending(SESSION_ID)).thenReturn(List.of());
        when(facts.loadTail(SESSION_ID, 10, Set.of())).thenReturn(
                new ConversationSnapshot(SESSION_ID, 1L, 101L, Instant.now(), Instant.now(), Instant.now(),
                        "ACTIVE", 1, 2L, List.of(), null, List.of(), false));
        SpToolCallingManager manager = manager(mock(RunStore.class), facts);

        List<Message> history = b1History(manager, run("新请求"));

        verify(facts).loadTail(SESSION_ID, 10, Set.of());
        assertThat(history).isNotEmpty();
        assertThat(history.getLast()).isInstanceOf(UserMessage.class);
        assertThat(history.getLast().getText()).isEqualTo("新请求");
    }

    @Test
    void b1HistoryLoadsPendingTurnOlderThanTail() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        TurnFact oldPending = new TurnFact("turn-old", 1L, 2L, null, Instant.now(), "SUSPENDED",
                List.of(new MessageFact("m-old", 1L, "user", "FINAL",
                        List.of(new PartFact("p-old", 1, "text", "旧挂起轮")))));
        when(facts.listPending(SESSION_ID)).thenReturn(List.of(
                new PendingCard("tool:call-old", "TOOL", PendingStatus.PENDING, "turn-old")));
        when(facts.loadTail(eq(SESSION_ID), eq(11), eq(Set.of("turn-old")))).thenReturn(
                new ConversationSnapshot(SESSION_ID, 1L, 101L, Instant.now(), Instant.now(), Instant.now(),
                        "ACTIVE", 1, 2L, List.of(oldPending), null, List.of(), false));
        SpToolCallingManager manager = new SpToolCallingManager(mock(RunStore.class), null, null, null,
                null, null, null, null, List.of(), null, null, null, null, new AiProperties(),
                mock(ExecutorService.class));
        ReflectionTestUtils.setField(manager, "conversationFactStore", facts);

        List<Message> history = b1History(manager, run("新请求"));

        assertThat(history).anyMatch(message -> "旧挂起轮".equals(message.getText()));
        verify(facts).loadTail(SESSION_ID, 11, Set.of("turn-old"));
    }

    private static SpToolCallingManager manager(RunStore store, ConversationFactStore facts) {
        SpToolCallingManager manager = new SpToolCallingManager(store, null, null, null, null, null, null,
                null, List.of(), null, null, null, null, new AiProperties(), mock(ExecutorService.class));
        ReflectionTestUtils.setField(manager, "conversationFactStore", facts);
        return manager;
    }

    private static List<Message> b1History(SpToolCallingManager manager, RunSnapshot snapshot) {
        List<Message> history = ReflectionTestUtils.invokeMethod(manager, "b1History", snapshot);
        assertThat(history).isNotNull();
        return history;
    }

    private static RunSnapshot run(String requestText) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setTurnId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setRequestText(requestText);
        return snapshot;
    }

    private static void seedPreviousToolRound(B1TestFactStore facts) {
        facts.seedHistory(SESSION_ID, "seed-prior-tool", List.of(new UserMessage("旧请求"),
                toolCallAssistant("prior"),
                toolResponse("prior")));
    }

    private static List<String> currentTurnPartIds(List<Message> history) {
        List<Message> current = MessageTurnFactAdapter.currentTurn(history, "新请求");
        return new MessageTurnFactAdapter().adapt(RUN_ID, 1L, RUN_ID, "RUNNING", Instant.now(), current)
                .turn().messages().stream()
                .flatMap(message -> message.parts().stream())
                .map(PartFact::partId)
                .toList();
    }

    private static AssistantMessage toolCallAssistant(String toolCallId) {
        return AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(toolCallId, "function", "tool-x", "{}")))
                .build();
    }

    private static ToolResponseMessage toolResponse(String toolCallId) {
        return ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(toolCallId, "tool-x", "ok"))).build();
    }
}
