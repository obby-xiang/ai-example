package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.projection.ProjectionMessages;
import com.example.configmgr.ai.projection.ProjectionToolCall;
import com.example.configmgr.ai.projection.ToolResultView;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdentityTrackARegressionTest {

    private static final String TURN = "turn-track-a";

    private static final String MODEL_CALL_1 = "model-call-1";

    private static final String MODEL_CALL_2 = "model-call-2";

    private static final String PART_1 = TURN + ":m2:tool:1";

    private static final String PART_2 = TURN + ":m3:tool:1";

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void projectionUsesCanonicalModelIdsAndInternalPartIdsForMatching() {
        Instant t0 = Instant.parse("2026-12-15T00:00:00Z");
        TurnFact turn = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:text", 1, "text", "问题"))),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m2:r", 2L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果一")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m3", 3L, "assistant", "FINAL",
                        List.of(new PartFact(PART_2, 1, "tool_call", "export_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2)),
                new MessageFact(TURN + ":m3:r", 3L, "tool", "FINAL",
                        List.of(new PartFact(PART_2, 1, "artifact_ref",
                                "{\"artifactId\":\"file-1\",\"version\":3}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2))));
        ArtifactRef ref = new ArtifactRef("file-1", 3L, SHA, "报告.xlsx", "application/vnd.ms-excel",
                4096L, "导出完成", "预览文本");
        ProjectionInput input = new ProjectionInput("rules", "", List.of(), List.of(turn),
                List.of(new ToolResultView(TURN, PART_1, "结果一", "结果一"),
                        new ToolResultView(TURN, PART_2, null, null, ref)));

        ModelProjection projection = new ProjectionBuilder().build(input);

        assertThat(projection.messages()).filteredOn(message -> "assistant".equals(message.role()))
                .flatExtracting(ProjectionMessage::toolCalls)
                .extracting(ProjectionToolCall::id)
                .containsExactly(MODEL_CALL_1, MODEL_CALL_2);
        List<ProjectionMessage> tools = projection.messages().stream()
                .filter(message -> "tool".equals(message.role())).toList();
        assertThat(tools).extracting(ProjectionMessage::toolCallId)
                .containsExactly(MODEL_CALL_1, MODEL_CALL_2);
        assertThat(tools.get(1).content()).contains("\"artifactId\":\"file-1\"");
    }

    @Test
    void projectionFailsClosedOnMissingOrMismatchedCanonicalToolCallId() {
        Instant t0 = Instant.parse("2026-12-15T00:00:00Z");
        TurnFact missing = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}"))),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));
        TurnFact mismatch = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2))));

        assertThatThrownBy(() -> new ProjectionBuilder().build(
                new ProjectionInput("rules", "", List.of(), List.of(missing))))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThatThrownBy(() -> new ProjectionBuilder().build(
                new ProjectionInput("rules", "", List.of(), List.of(mismatch))))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void projectionDoesNotTreatToolCallIdMetadataAsMeaningfulAssistantContent() {
        Instant t0 = Instant.parse("2026-12-15T00:00:00Z");
        TurnFact turn = new TurnFact(TURN, 1L, 1L, "req-1", t0, "SUSPENDED", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));

        ModelProjection projection = new ProjectionBuilder().build(
                new ProjectionInput("rules", "", List.of(), List.of(turn), List.of(),
                        java.util.Set.of(TURN), com.example.configmgr.ai.context.ToolSchemaSnapshot.empty()));

        assertThat(projection.messages()).noneMatch(message -> "assistant".equals(message.role()));
    }

    @Test
    void projectionToAdapterRoundTripPreservesOriginalModelToolCallId() {
        Instant t0 = Instant.parse("2026-12-15T00:00:00Z");
        TurnFact turn = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:text", 1, "text", "问题"))),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m2:r", 2L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m3", 3L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m3:text", 1, "text", "完成")))));
        ProjectionInput input = new ProjectionInput("rules", "", List.of(), List.of(turn),
                List.of(new ToolResultView(TURN, PART_1, "结果", "结果")));

        ModelProjection projection = new ProjectionBuilder().build(input);
        List<Message> history = ProjectionMessages.toSpringMessages(projection.messages());
        TurnFact adapted = new MessageTurnFactAdapter().adapt(TURN, 2L, "req-1", "DONE", t0, history).turn();

        assertThat(adapted.messages()).extracting(MessageFact::role)
                .containsExactly("user", "assistant", "tool", "assistant");
        assertThat(adapted.messages().get(1).metadata())
                .containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);
        assertThat(adapted.messages().get(2).metadata())
                .containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);
        assertThat(adapted.messages().get(1).parts().getFirst().partId()).isEqualTo(PART_1);
        assertThat(adapted.messages().get(2).parts().getFirst().partId()).isEqualTo(PART_1);
    }

    @Test
    void adapterPreservesExistingMetadataToolCallIdAndFailsClosedOnBlankId() {
        AssistantMessage assistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("service-part-id", "function", "tool-x", "{}")))
                .properties(Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))
                .build();
        TurnFact adapted = new MessageTurnFactAdapter().adapt(TURN, 1L, "req-1", "DONE",
                Instant.parse("2026-12-15T00:00:00Z"),
                List.of(new UserMessage("问题"), assistant)).turn();
        assertThat(adapted.messages().get(1).metadata())
                .containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);

        AssistantMessage blankCall = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(null, "function", "tool-x", "{}")))
                .build();
        ToolResponseMessage blankResponse = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(null, "tool-x", "ok"))).build();
        assertThatThrownBy(() -> new MessageTurnFactAdapter().adapt(TURN, 1L, "req-1", "DONE",
                Instant.parse("2026-12-15T00:00:00Z"), List.of(new UserMessage("问题"), blankCall, blankResponse)))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void recoveryUpdateToolResultInsertsCanonicalIndependentToolMessage() throws Exception {
        List<MessageFact> messages = List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:text", 1, "text", "问题"))),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)));

        List<MessageFact> updated = updateToolResult(messages, MODEL_CALL_1, "新结果");

        assertThat(updated).extracting(MessageFact::role).containsExactly("user", "assistant", "tool");
        assertThat(updated).extracting(MessageFact::messageId)
                .containsExactly(TURN + ":m1", TURN + ":m2", TURN + ":m2:r");
        assertThat(updated.get(1).parts()).singleElement()
                .satisfies(part -> assertThat(part.kind()).isEqualTo("tool_call"));
        MessageFact toolMessage = updated.get(2);
        assertThat(toolMessage.metadata()).containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);
        assertThat(toolMessage.parts()).singleElement().satisfies(part -> {
            assertThat(part.kind()).isEqualTo("tool_result");
            assertThat(part.partId()).isEqualTo(PART_1);
            assertThat(part.payload()).isEqualTo("新结果");
        });
    }

    @Test
    void recoveryUpdateToolResultUpdatesExistingCanonicalToolMessageOnly() throws Exception {
        List<MessageFact> messages = List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:text", 1, "text", "问题"))),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m2:r", 2L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "旧结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m3", 3L, "assistant", "FINAL",
                        List.of(new PartFact(PART_2, 1, "tool_call", "other\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2)),
                new MessageFact(TURN + ":m3:r", 3L, "tool", "FINAL",
                        List.of(new PartFact(PART_2, 1, "tool_result", "另一结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2)));

        List<MessageFact> updated = updateToolResult(messages, MODEL_CALL_1, "新结果");

        assertThat(updated).extracting(MessageFact::role)
                .containsExactly("user", "assistant", "tool", "assistant", "tool");
        assertThat(updated).extracting(MessageFact::messageId)
                .containsExactly(TURN + ":m1", TURN + ":m2", TURN + ":m2:r", TURN + ":m3", TURN + ":m3:r");
        assertThat(updated.get(2).metadata()).containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);
        assertThat(updated.get(2).parts().getFirst().partId()).isEqualTo(PART_1);
        assertThat(updated.get(2).parts().getFirst().payload()).isEqualTo("新结果");
        assertThat(updated.get(4).parts().getFirst().payload()).isEqualTo("另一结果");
    }

    @Test
    void recoveryUpdateToolResultFailsClosedWhenMetadataMissingOrMismatched() {
        List<MessageFact> missing = List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(MODEL_CALL_1, 1, "tool_call", "tool\u0000{}"))));
        assertThatThrownBy(() -> updateToolResult(missing, MODEL_CALL_1, "结果"))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("toolCallId");

        List<MessageFact> mismatch = List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(MODEL_CALL_1, 1, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(MODEL_CALL_1, 1, "tool_result", "旧")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2)));
        assertThatThrownBy(() -> updateToolResult(mismatch, MODEL_CALL_1, "结果"))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("toolCallId");
    }

    @Test
    void historyMapperUsesModelIdFromMetadataAndFailsClosedOnMissingOrMismatch() {
        RecoveryViewMapper mapper = new RecoveryViewMapper();
        TurnFact canonical = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));
        List<String> resolverIds = new ArrayList<>();
        List<Map<String, Object>> items = mapper.mapTurns(List.of(canonical), (id, name, text) -> {
            resolverIds.add(id);
            return Map.of("id", "rv-" + id);
        });
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) items.get(0).get("toolCalls");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> responses = (List<Map<String, Object>>) items.get(1).get("toolResponses");
        assertThat(calls.getFirst()).containsEntry("id", MODEL_CALL_1);
        assertThat(responses.getFirst()).containsEntry("id", MODEL_CALL_1);
        assertThat(resolverIds).containsExactly(MODEL_CALL_1);

        TurnFact missing = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}"))),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")))));
        assertThatThrownBy(() -> mapper.mapTurns(List.of(missing)))
                .isInstanceOf(AiStateUnavailableException.class);
        TurnFact mismatch = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2))));
        assertThatThrownBy(() -> mapper.mapTurns(List.of(mismatch)))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void failedOutsideTurnFinalTurnCarriesFailureHistoryTextAndErrorMetadata() {
        String sessionId = "conv-track-a-fail";
        String runId = TestRunIds.of(sessionId, "fail");
        String turnId = "turn-track-a-fail";
        Instant now = Instant.parse("2026-12-15T00:00:00Z");
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setTurnId(turnId);
        snapshot.setSessionId(sessionId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setCreatedAtMs(1L);
        snapshot.setContext(AiContext.empty().toMap());
        snapshot.setStatus(RunSnapshot.FAILED);
        snapshot.setRequestText("问题");
        snapshot.setFinalText("半截正文");
        snapshot.setAssistantContent("半截正文");
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ConversationSnapshot empty = new ConversationSnapshot(sessionId, 1L, 101L, now, now, now,
                "ACTIVE", 1, 1L, List.of(), null, List.of(), false);
        when(facts.listPending(sessionId)).thenReturn(List.of());
        when(facts.load(sessionId)).thenReturn(empty);
        when(facts.loadTail(eq(sessionId), anyInt())).thenReturn(empty);
        when(facts.loadTail(eq(sessionId), anyInt(), anySet())).thenReturn(empty);
        when(facts.currentEpoch(sessionId)).thenReturn(1L);
        ProjectionBuilder projectionBuilder = mock(ProjectionBuilder.class);
        when(projectionBuilder.build(any(ProjectionInput.class)))
                .thenReturn(new ModelProjection("rules", List.of(), List.of()));
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildBoundedBusiness(any(), any())).thenReturn(null);
        when(contextBuilder.buildContextMessage(any())).thenReturn("");
        RunStore store = mock(RunStore.class);
        when(store.claimFor(runId)).thenReturn(new ClaimToken("owner", 1L, now.plusSeconds(60)));
        when(store.get(runId)).thenReturn(snapshot);
        ResilientChatService service = new ResilientChatService(null, null, store, null, null,
                contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", facts);
        ReflectionTestUtils.setField(service, "projectionBuilder", projectionBuilder);
        AtomicReference<TurnFact> captured = new AtomicReference<>();
        ConversationTerminalKernel kernel = new ConversationTerminalKernel(null, null, null, null, null) {
            @Override
            public Result tryCommit(RunSnapshot run, ClaimToken claim, String status, TurnFact finalTurn,
                                    String runLeaseOwner) {
                captured.set(finalTurn);
                return Result.success();
            }
        };
        ReflectionTestUtils.setField(service, "terminalKernel", kernel);

        service.failOutsideTurn(snapshot, null, "AI_UPSTREAM_TIMEOUT", "上游超时");

        TurnFact finalTurn = captured.get();
        assertThat(finalTurn).isNotNull();
        assertThat(finalTurn.messages()).extracting(MessageFact::role).containsExactly("user", "assistant");
        MessageFact assistant = finalTurn.messages().get(1);
        assertThat(assistant.parts().getFirst().payload()).isEqualTo("半截正文");
        assertThat(assistant.metadata())
                .containsEntry(TranscriptEntries.ERROR_CODE_KEY, "AI_UPSTREAM_TIMEOUT")
                .containsEntry(TranscriptEntries.ERROR_MESSAGE_KEY, "上游超时");
    }

    @Test
    void emptyReplyTerminalFinalTurnCarriesFailureHistoryErrorMetadata() throws Exception {
        String sessionId = "conv-track-a-empty";
        String runId = TestRunIds.of(sessionId, "empty");
        String turnId = "turn-track-a-empty";
        Instant now = Instant.parse("2026-12-15T00:00:00Z");
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setTurnId(turnId);
        snapshot.setSessionId(sessionId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setCreatedAtMs(1L);
        snapshot.setContext(AiContext.empty().toMap());
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setRequestText("问题");
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ConversationSnapshot empty = new ConversationSnapshot(sessionId, 1L, 101L, now, now, now,
                "ACTIVE", 1, 1L, List.of(), null, List.of(), false);
        when(facts.listPending(sessionId)).thenReturn(List.of());
        when(facts.load(sessionId)).thenReturn(empty);
        when(facts.loadTail(eq(sessionId), anyInt())).thenReturn(empty);
        when(facts.loadTail(eq(sessionId), anyInt(), anySet())).thenReturn(empty);
        when(facts.currentEpoch(sessionId)).thenReturn(1L);
        ProjectionBuilder projectionBuilder = mock(ProjectionBuilder.class);
        when(projectionBuilder.build(any(ProjectionInput.class)))
                .thenReturn(new ModelProjection("rules", List.of(), List.of()));
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildBoundedBusiness(any(), any())).thenReturn(null);
        when(contextBuilder.buildContextMessage(any())).thenReturn("");
        RunStore store = mock(RunStore.class);
        when(store.claimFor(runId)).thenReturn(new ClaimToken("owner", 1L, now.plusSeconds(60)));
        when(store.get(runId)).thenReturn(snapshot);
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(runId)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ResilientChatService service = new ResilientChatService(null, null, store, null, null,
                contextBuilder, null, new AiProperties(), cancellations, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", facts);
        ReflectionTestUtils.setField(service, "projectionBuilder", projectionBuilder);
        AtomicReference<TurnFact> captured = new AtomicReference<>();
        ConversationTerminalKernel kernel = new ConversationTerminalKernel(null, null, null, null, null) {
            @Override
            public Result tryCommit(RunSnapshot run, ClaimToken claim, String status, TurnFact finalTurn,
                                    String runLeaseOwner) {
                captured.set(finalTurn);
                return Result.success();
            }
        };
        ReflectionTestUtils.setField(service, "terminalKernel", kernel);
        SpToolCallingManager.TurnTextCapture capture = new SpToolCallingManager.TurnTextCapture();
        capture.reset("");
        Class<?> accumulatorType = Class.forName("com.example.configmgr.ai.run.ResilientChatService$Accumulator");
        java.lang.reflect.Constructor<?> accumulatorCtor = accumulatorType.getDeclaredConstructor(String.class,
                SpToolCallingManager.TurnTextCapture.class);
        accumulatorCtor.setAccessible(true);
        Object accumulator = accumulatorCtor.newInstance(runId, capture);
        Class<?> turnContextType = Class.forName("com.example.configmgr.ai.run.ResilientChatService$TurnContext");
        Method method = ResilientChatService.class.getDeclaredMethod("commitEmptyReplyTerminal", String.class,
                String.class, accumulatorType, int.class, SseChatEmitter.class, turnContextType, String.class,
                String.class, String.class);
        method.setAccessible(true);
        String message = "模型本轮未产出任何正文";

        method.invoke(service, runId, sessionId, accumulator, 1, null, null, ErrorCodes.EMPTY_REPLY, message, "");

        TurnFact finalTurn = captured.get();
        assertThat(finalTurn).isNotNull();
        assertThat(finalTurn.messages()).extracting(MessageFact::role).containsExactly("user", "assistant");
        MessageFact assistant = finalTurn.messages().get(1);
        assertThat(assistant.metadata())
                .containsEntry(TranscriptEntries.ERROR_CODE_KEY, ErrorCodes.EMPTY_REPLY)
                .containsEntry(TranscriptEntries.ERROR_MESSAGE_KEY, message);
    }

    @Test
    void adapterBlankMetadataToolCallIdFailsClosedInsteadOfUsingCallId() {
        AssistantMessage assistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-id-fallback", "function", "tool-x", "{}")))
                .properties(Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "   "))
                .build();

        assertThatThrownBy(() -> new MessageTurnFactAdapter().adapt(TURN, 1L, "req-1", "DONE",
                Instant.parse("2026-12-15T00:00:00Z"), List.of(new UserMessage("问题"), assistant)))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void projectionValidatesToolHostsAndDuplicateResults() {
        Instant t0 = Instant.parse("2026-12-15T00:00:00Z");
        TurnFact callOnTool = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));
        TurnFact resultOnAssistant = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));
        TurnFact duplicateResultPartId = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果一")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r2", 2L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果二")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));
        TurnFact multiResult = new TurnFact(TURN, 1L, 1L, "req-1", t0, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}"),
                                new PartFact(PART_2, 2, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果一"),
                                new PartFact(PART_2, 2, "tool_result", "结果二")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1))));

        for (TurnFact bad : List.of(callOnTool, resultOnAssistant, duplicateResultPartId, multiResult)) {
            assertThatThrownBy(() -> new ProjectionBuilder().build(
                    new ProjectionInput("rules", "", List.of(), List.of(bad))))
                    .isInstanceOf(AiStateUnavailableException.class);
        }
    }

    @Test
    void historyMapperValidatesToolHostsDuplicatePartIdsAndMultipleResults() {
        RecoveryViewMapper mapper = new RecoveryViewMapper();
        Map<String, Object> meta1 = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);
        Map<String, Object> meta2 = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_2);
        TurnFact callOnTool = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")), meta1)));
        TurnFact duplicateCallPartId = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")), meta1),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")), meta2)));
        TurnFact duplicateResultPartId = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")), meta1),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果一")), meta1),
                new MessageFact(TURN + ":m1:r2", 2L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果二")), meta1)));
        TurnFact multiResult = new TurnFact(TURN, 1L, 1L, null, Instant.now(), "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}"), new PartFact(PART_2, 2,
                                "tool_call", "tool\u0000{}")), meta1),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_result", "结果一"), new PartFact(PART_2, 2,
                                "tool_result", "结果二")), meta1)));

        for (TurnFact bad : List.of(callOnTool, duplicateCallPartId, duplicateResultPartId, multiResult)) {
            assertThatThrownBy(() -> mapper.mapTurns(List.of(bad)))
                    .isInstanceOf(AiStateUnavailableException.class);
        }
    }

    @Test
    void recoveryUpdateToolResultReplacesExistingArtifactRefResultCanonically() throws Exception {
        List<MessageFact> messages = List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(PART_1, 1, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(PART_1, 1, "artifact_ref",
                                "{\"artifactId\":\"file-1\",\"version\":3}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1)));

        List<MessageFact> updated = updateToolResult(messages, MODEL_CALL_1, "新结果");

        assertThat(updated).extracting(MessageFact::role).containsExactly("assistant", "tool");
        assertThat(updated.get(1).messageId()).isEqualTo(TURN + ":m1:r");
        assertThat(updated.get(1).metadata())
                .containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, MODEL_CALL_1);
        assertThat(updated.get(1).parts()).singleElement().satisfies(part -> {
            assertThat(part.kind()).isEqualTo("tool_result");
            assertThat(part.partId()).isEqualTo(PART_1);
            assertThat(part.payload()).isEqualTo("新结果");
        });
    }

    @Test
    void resolveToolStatesBlankMetadataToolCallIdFailsClosed() {
        ResilientChatService service = new ResilientChatService(null, null, mock(RunStore.class), null, null,
                mock(ContextBuilder.class), null, new AiProperties(), null, null, null);
        AssistantMessage assistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-id-fallback", "function", "tool-x", "{}")))
                .properties(Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "   "))
                .build();

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service, "resolveToolStates", "run-1",
                assistant, Map.<String, PendingToolCall>of(), "RUNNING"))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    private static List<MessageFact> updateToolResult(List<MessageFact> messages, String modelToolCallId,
                                                      String resultText) throws Exception {
        Method method = RecoveryCoordinator.class.getDeclaredMethod("updateToolResult", List.class, String.class,
                String.class);
        method.setAccessible(true);
        try {
            @SuppressWarnings("unchecked")
            List<MessageFact> result = (List<MessageFact>) method.invoke(null, messages, modelToolCallId,
                    resultText);
            return result;
        } catch (java.lang.reflect.InvocationTargetException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ex;
        }
    }
}
