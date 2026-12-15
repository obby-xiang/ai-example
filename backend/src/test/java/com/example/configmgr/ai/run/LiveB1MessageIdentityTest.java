package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
class LiveB1MessageIdentityTest {

    private static final String SESSION = "conv-live-b1-identity";

    private static final String RUN_ID = TestRunIds.of(SESSION, "live-b1");

    private static final String TURN_ID = "turn-live-b1";

    private static final String CONVERSATION_ID = RunIds.conversationIdOf(RUN_ID);

    private static final String TOOL_CALL_ID = "call-model-1";

    @Test
    void adapterGeneratesServerPartIdsSeparatedFromToolCallId() {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("查询中")
                .toolCalls(List.of(new AssistantMessage.ToolCall(TOOL_CALL_ID, "function", "tool-x", "{}")))
                .build();
        ToolResponseMessage response = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(TOOL_CALL_ID, "tool-x", "结果")))
                .build();
        List<Message> history = List.of(new UserMessage("问题"), assistant, response,
                new AssistantMessage("答案"));

        TurnFact turn = new MessageTurnFactAdapter().adapt(TURN_ID, 1L, "req-1", "DONE",
                Instant.parse("2026-12-15T00:00:00Z"), history).turn();

        assertThat(turn.messages()).extracting(MessageFact::messageId)
                .containsExactly(TURN_ID + ":m1", TURN_ID + ":m2", TURN_ID + ":m2:r", TURN_ID + ":m3");
        PartFact toolCall = part(turn, "tool_call");
        PartFact toolResult = part(turn, "tool_result");
        assertThat(toolCall.partId()).isEqualTo(TURN_ID + ":m2:tool:1").isNotEqualTo(TOOL_CALL_ID);
        assertThat(toolResult.partId()).isEqualTo(toolCall.partId()).isNotEqualTo(TOOL_CALL_ID);
        assertThat(part(turn, "text", TURN_ID + ":m1").partId()).isEqualTo(TURN_ID + ":m1:text");
        assertThat(part(turn, "text", TURN_ID + ":m2").partId()).isEqualTo(TURN_ID + ":m2:text");
        assertThat(part(turn, "text", TURN_ID + ":m3").partId()).isEqualTo(TURN_ID + ":m3:text");
        assertThat(message(turn, TURN_ID + ":m2").metadata()).containsEntry("toolCallId", TOOL_CALL_ID);
        assertThat(message(turn, TURN_ID + ":m2:r").metadata()).containsEntry("toolCallId", TOOL_CALL_ID);
    }

    @Test
    void liveEmitterArchivesUnifiedTurnMessageIdAndGeneratedToolPartId() {
        EmitterFixture fixture = emitterFixture();
        SseChatEmitter emitter = fixture.emitter();
        PendingToolCall pending = pending(TOOL_CALL_ID);

        emitter.isTextStarted();
        emitter.delta("答案");
        emitter.toolStart(pending);
        emitter.toolResult(pending, false, "结果");

        List<ConversationEventCandidate> archived = fixture.archived();
        assertThat(archived).isNotEmpty();
        assertThat(archived).filteredOn(candidate -> !"tool_result".equals(candidate.kind()))
                .allSatisfy(candidate -> assertThat(candidate.messageId()).isEqualTo(TURN_ID + ":m2"));
        ConversationEventCandidate toolResult = archived.stream()
                .filter(candidate -> "tool_result".equals(candidate.kind()))
                .findFirst().orElseThrow();
        assertThat(toolResult.messageId()).isEqualTo(TURN_ID + ":m2:r");
        assertThat(toolResult.partId()).isEqualTo(TURN_ID + ":m2:tool:1").isNotEqualTo(TOOL_CALL_ID);
        assertThat(archived).filteredOn(candidate -> "text".equals(candidate.payload().get("partKind")))
                .allSatisfy(candidate -> assertThat(candidate.partId()).isEqualTo(TURN_ID + ":m2:text"));
        List<ConversationEventCandidate> toolCandidates = archived.stream()
                .filter(candidate -> candidate.payload().containsKey("toolCallId"))
                .toList();
        assertThat(toolCandidates).isNotEmpty();
        assertThat(toolCandidates).allSatisfy(candidate -> {
            assertThat(candidate.partId()).isEqualTo(TURN_ID + ":m2:tool:1").isNotEqualTo(TOOL_CALL_ID);
            assertThat(candidate.payload()).containsEntry("toolCallId", TOOL_CALL_ID);
        });
    }

    @Test
    void fallbackFinalTurnUsesUnifiedMessageIds() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setTurnId(TURN_ID);
        snapshot.setSessionId(SESSION);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setClientRequestId("req-1");
        snapshot.setRequestText("问题");
        snapshot.setFinalText("答案");
        snapshot.setCreatedAtMs(1_000L);
        RunStore store = mock(RunStore.class);
        when(store.get(RUN_ID)).thenReturn(snapshot);
        ResilientChatService service = new ResilientChatService(null, null, store, null, null,
                mock(ContextBuilder.class), null, new AiProperties(), null, null, null);

        TurnFact turn = ReflectionTestUtils.invokeMethod(service, "kernelFinalTurn", snapshot,
                RunSnapshot.DONE, List.<Message>of());

        assertThat(turn).isNotNull();
        assertThat(turn.messages()).extracting(MessageFact::messageId)
                .containsExactly(TURN_ID + ":m1", TURN_ID + ":m2");
        assertThat(turn.messages()).extracting(MessageFact::role).containsExactly("user", "assistant");
        assertThat(turn.messages().get(0).parts().getFirst().partId()).isEqualTo(TURN_ID + ":m1:text");
        assertThat(turn.messages().get(1).parts().getFirst().partId()).isEqualTo(TURN_ID + ":m2:text");
    }

    @Test
    void terminalKernelSnapshotDeduplicatesLiveMessageAndKeepsSameTurnCard() {
        EmitterFixture fixture = emitterFixture();
        SseChatEmitter emitter = fixture.emitter();
        emitter.delta("答案");
        String liveMessageId = fixture.archived().getFirst().messageId();

        TurnFact finalTurn = new MessageTurnFactAdapter().adapt(TURN_ID, 1L, "req-1", "DONE",
                Instant.parse("2026-12-15T00:00:00Z"),
                List.of(new UserMessage("问题"), new AssistantMessage("答案"))).turn();
        ConversationViewSnapshot current = new ConversationViewSnapshot(CONVERSATION_ID, 1L, 6L, RUN_ID,
                RunSnapshot.RUNNING,
                List.of(new ConversationViewSnapshot.ViewMessage(liveMessageId, "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("live-text", "text", "答案", false, true)),
                        Map.of())),
                List.of(), false);
        PendingCardFact card = new PendingCardFact("tool:" + TOOL_CALL_ID, "TOOL", RUN_ID, TURN_ID, 1, 1,
                PendingStatus.PENDING, null, TOOL_CALL_ID, 1L);
        ConversationFactStore facts = mock(ConversationFactStore.class);
        when(facts.load(CONVERSATION_ID)).thenReturn(new ConversationSnapshot(CONVERSATION_ID, 1L, 101L,
                Instant.now(), Instant.now(), Instant.now(), "ACTIVE", 1, 1L, List.of(), null, List.of(), false));
        when(facts.currentEpoch(CONVERSATION_ID)).thenReturn(1L);
        when(facts.currentFactVersion(CONVERSATION_ID)).thenReturn(0L);
        when(facts.listPendingFacts(CONVERSATION_ID)).thenReturn(List.of(card));
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(events.head(CONVERSATION_ID)).thenReturn(
                new ConversationEventStore.ConversationHead(1L, 6L, RUN_ID, RunSnapshot.RUNNING, 1L, 0L));
        when(events.snapshot(CONVERSATION_ID)).thenReturn(current);
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        when(projector.project(CONVERSATION_ID)).thenReturn(current);
        TerminalCommit terminalCommit = mock(TerminalCommit.class);
        when(terminalCommit.receipt(CONVERSATION_ID, RUN_ID)).thenReturn(null);
        AtomicReference<TerminalCommitCommand> committed = new AtomicReference<>();
        when(terminalCommit.commit(any(TerminalCommitCommand.class))).thenAnswer(invocation -> {
            TerminalCommitCommand command = invocation.getArgument(0);
            committed.set(command);
            return new TerminalCommitResult(CONVERSATION_ID, RUN_ID, command.terminalEventId(),
                    command.terminalOutcome(), 7L, 6L, 1L, 1L, 2L, 1L, 1L, false);
        });
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN_ID);
        run.setTurnId(TURN_ID);
        run.setSessionId(CONVERSATION_ID);
        run.setTenantId(1L);
        run.setUserId(101L);
        run.setRunEpoch(1L);
        run.setCreatedAtMs(1_000L);
        ConversationTerminalKernel kernel = new ConversationTerminalKernel(terminalCommit, facts, events,
                projector, new RecoveryViewMapper());

        ConversationTerminalKernel.Result result = kernel.tryCommit(run, new ClaimToken("owner", 3L,
                Instant.now()), RunSnapshot.DONE, finalTurn, "lease-owner");

        assertThat(result.committed()).as("terminal commit should be captured").isTrue();
        ConversationViewSnapshot snapshot = committed.get().snapshotBase();
        assertThat(snapshot.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .containsExactly(TURN_ID + ":m1", TURN_ID + ":m2");
        assertThat(snapshot.messages()).filteredOn(message -> "assistant".equalsIgnoreCase(message.role()))
                .hasSize(1);
        assertThat(snapshot.pendingCards()).singleElement().satisfies(viewCard -> {
            assertThat(viewCard.cardId()).isEqualTo("tool:" + TOOL_CALL_ID);
            assertThat(viewCard.turnId()).isEqualTo(TURN_ID);
            assertThat(viewCard.toolCallId()).isEqualTo(TOOL_CALL_ID);
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void terminalCommitScriptRejectsLegacyToolResultPrefix() {
        RedisScript<Object> commit = (RedisScript<Object>) ReflectionTestUtils.getField(TerminalCommit.class,
                "COMMIT_SCRIPT");

        assertThat(commit.getScriptAsString())
                .doesNotContain("'tool_result:'")
                .doesNotContain("prefix")
                .contains("if pid == partId then return true end");
    }

    private EmitterFixture emitterFixture() {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN_ID);
        run.setTurnId(TURN_ID);
        run.setSessionId(SESSION);
        run.setTenantId(1L);
        run.setUserId(101L);
        RunStore store = mock(RunStore.class);
        when(store.get(RUN_ID)).thenReturn(run);
        when(store.claimFor(RUN_ID)).thenReturn(new ClaimToken("owner", 3L, Instant.now()));
        when(store.heldRunEpoch(RUN_ID)).thenReturn(7L);
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(events.append(any(ConversationEventCandidate.class))).thenReturn(null);
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        ConversationViewSnapshot base = new ConversationViewSnapshot(CONVERSATION_ID, 1L, 5L, RUN_ID,
                RunSnapshot.RUNNING, List.of(), List.of(), false);
        when(projector.project(CONVERSATION_ID)).thenReturn(base);
        when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(events.activeRunEvents(anyString(), anyString(), anyInt())).thenReturn(List.of());
        List<ConversationEventCandidate> archived = new ArrayList<>();
        when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            archived.add(candidate);
            return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                    5L + archived.size(), candidate.version(), 5L, 1L, false, "{}");
        });
        return new EmitterFixture(new SseChatEmitter(RUN_ID, store, events, projector, null), archived);
    }

    private static PartFact part(TurnFact turn, String kind) {
        return turn.messages().stream().flatMap(message -> message.parts().stream())
                .filter(part -> kind.equals(part.kind())).findFirst().orElseThrow();
    }

    private static PartFact part(TurnFact turn, String kind, String messageId) {
        return message(turn, messageId).parts().stream()
                .filter(part -> kind.equals(part.kind())).findFirst().orElseThrow();
    }

    private static MessageFact message(TurnFact turn, String messageId) {
        return turn.messages().stream().filter(message -> messageId.equals(message.messageId()))
                .findFirst().orElseThrow();
    }

    private static PendingToolCall pending(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("tool-x");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{}");
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
        return pending;
    }

    private record EmitterFixture(SseChatEmitter emitter, List<ConversationEventCandidate> archived) {
    }
}
