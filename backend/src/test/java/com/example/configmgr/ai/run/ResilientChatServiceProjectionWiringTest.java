package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ResilientChatServiceProjectionWiringTest {

    @Test
    void workspaceStateUsesFactStoreAndProjectionWhenWired() {
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildContextMessage(org.mockito.ArgumentMatchers.any()))
                .thenReturn("task-view");
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anySet()))
                .thenReturn(ConversationSnapshot.empty("conv-1"));
        when(factStore.listPending("conv-1")).thenReturn(List.of(
                new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING)));
        ResilientChatService service = new ResilientChatService(null, null, null, null, null,
                contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());

        String text = service.workspaceStateText(new AiContext(), "conv-1");

        assertThat(text).contains("task-view", "card-1|CONFIRM|PENDING");
        verify(factStore).loadTail(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.eq(11), org.mockito.ArgumentMatchers.eq(java.util.Set.of()));
        verify(factStore).listPending("conv-1");
    }

    @Test
    void workspaceStateFailsClosedInsteadOfFallingBack() {
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildContextMessage(org.mockito.ArgumentMatchers.any()))
                .thenReturn("task-view");
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anySet()))
                .thenThrow(new IllegalStateException("store down"));
        ResilientChatService service = new ResilientChatService(null, null, null, null, null,
                contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.workspaceStateText(new AiContext(), "conv-1"))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void buildProjectionReturnsFullMessagesToolsAndPendingTurnIds() {
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildContextMessage(org.mockito.ArgumentMatchers.any()))
                .thenReturn("task-view");
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        TurnFact turn = new TurnFact("turn-1", 1L, 2L, null,
                Instant.parse("2026-12-13T00:00:00Z"), "DONE",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "hello")))));
        when(factStore.loadTail(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.eq(11), org.mockito.ArgumentMatchers.eq(java.util.Set.of("turn-1"))))
                .thenReturn(new ConversationSnapshot("conv-1", 1L, 101L,
                Instant.now(), Instant.now(), Instant.now(), "ACTIVE", 1, 2L,
                List.of(turn), null, List.of()));
        when(factStore.listPending("conv-1")).thenReturn(List.of(
                new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING, "turn-1")));
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        ToolCallback first = toolCallback("tool-a");
        ToolCallback second = toolCallback("tool-b");
        when(toolRegistry.forContext(org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(first, second));
        ChatMemory chatMemory = mock(ChatMemory.class);
        ResilientChatService service = new ResilientChatService(null, null, null, null, null,
                contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());
        ReflectionTestUtils.setField(service, "toolRegistry", toolRegistry);

        ModelProjection projection = service.buildProjection("conv-1", new AiContext(), true, "now");

        assertThat(projection.messages()).extracting(ProjectionMessage::content)
                .anyMatch(content -> content.contains("task-view") && content.contains("card-1|CONFIRM|PENDING"))
                .contains("hello", "now");
        assertThat(projection.messages().getLast().content()).isEqualTo("now");
        assertThat(projection.messages().getLast().role()).isEqualTo("user");
        assertThat(projection.tools()).containsExactly("tool-a", "tool-b");
        verify(factStore).loadTail("conv-1", 11, java.util.Set.of("turn-1"));
        verify(factStore).listPending("conv-1");
        verifyNoInteractions(chatMemory);
    }

    @Test
    void buildProjectionFailsClosedWhenFactStoreFails() {
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildContextMessage(org.mockito.ArgumentMatchers.any()))
                .thenReturn("task-view");
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anySet()))
                .thenThrow(new IllegalStateException("store down"));
        ResilientChatService service = new ResilientChatService(null, null, null, null,
                null, contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.buildProjection("conv-1", new AiContext(), true, "now"))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void persistMemoryWritesOnlyB1TurnFactAndNeverChatMemory() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.eq(1)))
                .thenReturn(ConversationSnapshot.empty("conv-1"));
        when(factStore.replaceTurn(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.any(TurnFact.class))).thenReturn(2L);
        ChatMemory chatMemory = mock(ChatMemory.class);
        RunStore runStore = mock(RunStore.class);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setClientRequestId("req-1");
        snapshot.setCreatedAtMs(1_000L);
        when(runStore.get("run-1")).thenReturn(snapshot);
        ResilientChatService service = new ResilientChatService(null, null, runStore,
                null, null, mock(ContextBuilder.class), null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);

        ReflectionTestUtils.invokeMethod(service, "appendTurnFacts", "run-1", "conv-1",
                List.of(new org.springframework.ai.chat.messages.UserMessage("hi")), "DONE");
        org.mockito.ArgumentCaptor<TurnFact> captor =
                org.mockito.ArgumentCaptor.forClass(TurnFact.class);
        verify(factStore).create(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.any());
        verify(factStore).replaceTurn(org.mockito.ArgumentMatchers.eq("conv-1"), captor.capture());
        assertThat(captor.getValue().epoch()).isEqualTo(1L);
        assertThat(captor.getValue().messages()).extracting(MessageFact::role).containsExactly("user");
        verifyNoInteractions(chatMemory);
    }

    @Test
    void persistPendingCardCarriesResolvedToolCallId() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.eq(1)))
                .thenReturn(ConversationSnapshot.empty("conv-1"));
        when(factStore.replaceTurn(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.any(TurnFact.class))).thenReturn(2L);
        when(factStore.putPending(org.mockito.ArgumentMatchers.eq("conv-1"),
                org.mockito.ArgumentMatchers.any(com.example.configmgr.ai.fact.PendingCardFact.class),
                org.mockito.ArgumentMatchers.eq(2L))).thenReturn(3L);
        RunStore runStore = mock(RunStore.class);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setClientRequestId("req-1");
        snapshot.setCreatedAtMs(1_000L);
        when(runStore.get("run-1")).thenReturn(snapshot);
        ResilientChatService service = new ResilientChatService(null, null,
                runStore, null, null, mock(ContextBuilder.class), null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        org.springframework.ai.chat.messages.AssistantMessage assistant =
                org.springframework.ai.chat.messages.AssistantMessage.builder()
                        .content("")
                        .toolCalls(List.of(new org.springframework.ai.chat.messages.AssistantMessage.ToolCall(
                                "call-x", "function", "tool-x", "{}")))
                        .build();

        ReflectionTestUtils.invokeMethod(service, "appendTurnFacts", "run-1", "conv-1",
                List.of(assistant), "DONE");

        org.mockito.ArgumentCaptor<com.example.configmgr.ai.fact.PendingCardFact> captor =
                org.mockito.ArgumentCaptor.forClass(com.example.configmgr.ai.fact.PendingCardFact.class);
        verify(factStore).putPending(org.mockito.ArgumentMatchers.eq("conv-1"), captor.capture(),
                org.mockito.ArgumentMatchers.eq(2L));
        assertThat(captor.getValue().toolCallId()).isEqualTo("call-x");
        assertThat(captor.getValue().cardId()).isEqualTo("tool:call-x");
    }

    @Test
    void resumedPromptConsumesB1ProjectionMessagesAndToolOrder() {
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildContextMessage(org.mockito.ArgumentMatchers.any()))
                .thenReturn("task-view");
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        TurnFact turn = new TurnFact("turn-1", 1L, 2L, null,
                Instant.parse("2026-12-13T00:00:00Z"), "DONE",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "hello")))));
        when(factStore.loadTail(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anySet()))
                .thenReturn(new ConversationSnapshot("conv-1", 1L, 101L,
                Instant.now(), Instant.now(), Instant.now(), "ACTIVE", 1, 2L,
                List.of(turn), null, List.of()));
        when(factStore.listPending("conv-1")).thenReturn(List.of());
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        ToolCallback toolA = toolCallback("tool-a");
        ToolCallback toolB = toolCallback("tool-b");
        when(toolRegistry.forContext(org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(toolA, toolB));
        RunStore runStore = mock(RunStore.class);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setProviderId(1L);
        snapshot.setModelId("model-a");
        when(runStore.get("run-1")).thenReturn(snapshot);
        when(runStore.lastIssuedSeq("run-1")).thenReturn(0L);
        org.springframework.ai.chat.model.ChatModel chatModel =
                mock(org.springframework.ai.chat.model.ChatModel.class);
        when(chatModel.getDefaultOptions()).thenReturn(
                org.springframework.ai.openai.OpenAiChatOptions.builder().model("model-a").build());
        ProviderRuntime runtime = new ProviderRuntime(null, "provider-a", "model-a", "http://localhost",
                "/chat/completions", "id", org.springframework.ai.openai.OpenAiChatOptions.builder()
                .model("model-a").build(), null, chatModel, null);
        AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);
        when(providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(runtime));
        when(providerRegistry.supportsToolCalling(1L, "model-a")).thenReturn(true);
        ChatMemory chatMemory = mock(ChatMemory.class);
        ResilientChatService service = new ResilientChatService(providerRegistry, null,
                runStore, null, toolRegistry, contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());

        ModelProjection projection = service.buildProjection("conv-1", new AiContext(), true, null);
        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>(
                ResilientChatService.toSpringMessages(projection.messages()));
        history.add(new org.springframework.ai.chat.messages.UserMessage("now"));
        var prompt = service.buildResumedPrompt("run-1", "conv-1", new AiContext(), history);

        assertThat(prompt.getInstructions()).extracting(org.springframework.ai.chat.messages.Message::getText)
                .anyMatch(text -> text.contains("task-view"))
                .contains("hello", "now");
        assertThat(((org.springframework.ai.openai.OpenAiChatOptions) prompt.getOptions())
                .getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("tool-a", "tool-b");
        verifyNoInteractions(chatMemory);
    }

    @Test
    void currentTurnStartsAtLatestMatchingUserMessageAndDropsPriorToolCall() {
        AssistantMessage priorAssistant = AssistantMessage.builder().content("old")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-old", "function", "tool", "{}")))
                .build();
        ToolResponseMessage priorTool = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call-old", "tool", "old-result")))
                .build();
        List<Message> history = List.of(new UserMessage("old-question"), priorAssistant, priorTool,
                new UserMessage("new-question"), new AssistantMessage("new-answer"));

        List<Message> current = MessageTurnFactAdapter.currentTurn(history, "new-question");

        assertThat(current).containsExactly(new UserMessage("new-question"), new AssistantMessage("new-answer"));
        assertThat(current).noneMatch(message -> message instanceof ToolResponseMessage);
    }

    private static ToolCallback toolCallback(String name) {
        ToolCallback callback = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn(name);
        when(callback.getToolDefinition()).thenReturn(definition);
        return callback;
    }
}
