package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdentityTrackBSnapshotTest {

    private static final String CID = "conv-identity-snapshot";

    private static final String TURN = "turn-track-b";

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private static Map<String, Object> payloadMap(ConversationViewSnapshot.ViewPart part) throws Exception {
        return ProtocolJson.MAP_READER.readValue(part.payload());
    }

    private static ConversationViewSnapshot.ViewMessage messageByPrefix(ConversationViewSnapshot snapshot,
                                                                        String messageId) {
        return snapshot.messages().stream()
                .filter(message -> messageId.equals(message.messageId()))
                .findFirst().orElseThrow();
    }

    private static TurnFact canonicalTurn() {
        return new TurnFact(TURN, 1L, 1L, "req-track-b", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:text", 1, "text", "问题"))),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(
                                new PartFact(TURN + ":m2:text", 1, "text", "查询"),
                                new PartFact(TURN + ":m2:tool:1", 2, "tool_call", "list_tasks\u0000{\"page\":1}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m2:r", 2L, "tool", "FINAL",
                        List.of(new PartFact(TURN + ":m2:tool:1", 1, "tool_result",
                                "{\"outcome\":\"ok\",\"retryable\":false,\"message\":\"结果一\"}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m3", 3L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m3:tool:1", 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-2")),
                new MessageFact(TURN + ":m3:r", 3L, "tool", "FINAL",
                        List.of(new PartFact(TURN + ":m3:tool:1", 1, "artifact_ref",
                                "{\"artifactId\":\"file-1\",\"version\":3}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-2"))));
    }

    private static ConversationSnapshot factsSnapshot(TurnFact turn) {
        return new ConversationSnapshot(CID, 1L, 101L, NOW, NOW, NOW.plusSeconds(86400),
                "ACTIVE", 1, 1L, List.of(turn), null, List.of(), false);
    }

    private static ConversationSnapshotProjector projector(ConversationFactStore facts,
                                                           ConversationEventStore events) {
        return new ConversationSnapshotProjector(facts, events);
    }

    private static ConversationEventStore.ConversationHead head(String activeRunId) {
        return new ConversationEventStore.ConversationHead(2L, 10L, activeRunId, "RUNNING", 1L, 0L);
    }

    private ConversationViewSnapshot projectWith(ConversationSnapshot factsSnapshot,
                                                 String activeRunId,
                                                 List<ConversationDelta> activeEvents) {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(facts.load(CID)).thenReturn(factsSnapshot);
        when(facts.listPendingFacts(CID)).thenReturn(List.of());
        when(facts.findArtifactRefs(eq(CID), anySet())).thenReturn(Map.of());
        when(events.head(CID)).thenReturn(head(activeRunId));
        if (activeRunId != null) {
            when(events.activeRunEvents(CID, activeRunId, 200)).thenReturn(activeEvents);
        }
        return projector(facts, events).project(CID);
    }

    @Test
    void projectedSnapshotUsesCanonicalB1ToolIdentitiesAndSameRunActiveDeltas() throws Exception {
        List<ConversationDelta> active = List.of(
                new ConversationDelta(CID, 2L, 11L, "run-1", "delta",
                        Map.of("role", "ASSISTANT", "partKind", "text", "delta", "后续正文"),
                        TURN + ":m4", TURN + ":m4:text", true, false, "delta"),
                new ConversationDelta(CID, 2L, 12L, "run-1", "tool_result",
                        Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-1",
                                "name", "list_tasks", "toolKind", "BACKEND", "status", "EXECUTED",
                                "outcome", "ok", "result", "结果一"),
                        TURN + ":m2:r", TURN + ":m2:tool:1", false, true, "delta"),
                new ConversationDelta(CID, 2L, 13L, "run-1", "tool_start",
                        Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-3",
                                "name", "export_file", "args", "{}", "toolKind", "BACKEND", "status", "running"),
                        TURN + ":m5", TURN + ":m5:tool:1", true, false, "delta"));

        ConversationViewSnapshot projected = projectWith(factsSnapshot(canonicalTurn()), "run-1", active);

        assertThat(projected.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .containsExactly(TURN + ":m1", TURN + ":m2", TURN + ":m2:r", TURN + ":m3",
                        TURN + ":m3:r", TURN + ":m4", TURN + ":m5");
        assertThat(projected.messages()).flatExtracting(ConversationViewSnapshot.ViewMessage::parts)
                .allSatisfy(part -> assertThat(part.partId()).doesNotStartWith("tool_result:"));

        ConversationViewSnapshot.ViewMessage assistant = messageByPrefix(projected, TURN + ":m2");
        assertThat(assistant.role()).isEqualTo("ASSISTANT");
        assertThat(assistant.parts()).extracting(ConversationViewSnapshot.ViewPart::partId)
                .containsExactly(TURN + ":m2:text", TURN + ":m2:tool:1");
        ConversationViewSnapshot.ViewPart call = assistant.parts().get(1);
        assertThat(call.kind()).isEqualTo("tool_call");
        assertThat(payloadMap(call))
                .containsEntry("id", "model-call-1")
                .containsEntry("toolCallId", "model-call-1")
                .containsEntry("type", "function")
                .containsEntry("name", "list_tasks")
                .containsEntry("arguments", "{\"page\":1}");

        ConversationViewSnapshot.ViewMessage result = messageByPrefix(projected, TURN + ":m2:r");
        assertThat(result.role()).isEqualTo("TOOL");
        assertThat(result.parts()).singleElement().satisfies(part -> {
            assertThat(part.kind()).isEqualTo("tool_result");
            assertThat(part.partId()).isEqualTo(TURN + ":m2:tool:1");
            try {
                assertThat(payloadMap(part))
                        .containsEntry("id", "model-call-1")
                        .containsEntry("toolCallId", "model-call-1")
                        .containsEntry("name", "list_tasks")
                        .containsEntry("responseData", "结果一");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });

        ConversationViewSnapshot.ViewMessage secondCall = messageByPrefix(projected, TURN + ":m3");
        assertThat(secondCall.parts()).singleElement().satisfies(part -> {
            assertThat(part.kind()).isEqualTo("tool_call");
            assertThat(part.partId()).isEqualTo(TURN + ":m3:tool:1");
            try {
                assertThat(payloadMap(part)).containsEntry("id", "model-call-2")
                        .containsEntry("toolCallId", "model-call-2")
                        .containsEntry("name", "read_file");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
        ConversationViewSnapshot.ViewMessage artifact = messageByPrefix(projected, TURN + ":m3:r");
        assertThat(artifact.parts()).singleElement().satisfies(part -> {
            assertThat(part.kind()).isEqualTo("tool_result");
            assertThat(part.partId()).isEqualTo(TURN + ":m3:tool:1");
            try {
                Map<String, Object> payload = payloadMap(part);
                assertThat(payload).containsEntry("id", "model-call-2")
                        .containsEntry("toolCallId", "model-call-2")
                        .containsEntry("name", "read_file");
                @SuppressWarnings("unchecked")
                Map<String, Object> artifactRef = (Map<String, Object>) payload.get("artifactRef");
                assertThat(artifactRef).containsEntry("artifactId", "file-1");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });

        ConversationViewSnapshot.ViewMessage activeText = messageByPrefix(projected, TURN + ":m4");
        assertThat(activeText.parts()).singleElement().satisfies(part -> {
            assertThat(part.partId()).isEqualTo(TURN + ":m4:text");
            assertThat(part.payload()).isEqualTo("后续正文");
        });
        ConversationViewSnapshot.ViewMessage activeTool = messageByPrefix(projected, TURN + ":m5");
        assertThat(activeTool.parts()).singleElement().satisfies(part -> {
            assertThat(part.partId()).isEqualTo(TURN + ":m5:tool:1");
            try {
                assertThat(payloadMap(part)).containsEntry("id", "model-call-3")
                        .containsEntry("toolCallId", "model-call-3")
                        .containsEntry("name", "export_file");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
    }

    @Test
    void applyCandidateMergesSameRunToolDeltaIntoExistingB1ToolPartByServerPartId() throws Exception {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(facts.load(CID)).thenReturn(factsSnapshot(canonicalTurn()));
        when(facts.listPendingFacts(CID)).thenReturn(List.of());
        when(facts.findArtifactRefs(eq(CID), anySet())).thenReturn(Map.of());
        when(events.head(CID)).thenReturn(head(null));
        ConversationSnapshotProjector projector = projector(facts, events);
        ConversationViewSnapshot base = projector.project(CID);
        int messageCount = base.messages().size();
        ConversationDelta toolResultDelta = new ConversationDelta(CID, 2L, 11L, "run-1", "tool_result",
                Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-1",
                        "name", "list_tasks", "toolKind", "BACKEND", "status", "EXECUTED",
                        "outcome", "ok", "result", "结果一"),
                TURN + ":m2:r", TURN + ":m2:tool:1", false, true, "delta");

        ConversationViewSnapshot merged = projector.applyCandidate(base, toolResultDelta);

        assertThat(merged.messages()).hasSize(messageCount);
        ConversationViewSnapshot.ViewMessage result = messageByPrefix(merged, TURN + ":m2:r");
        assertThat(result.parts()).singleElement().satisfies(part -> {
            assertThat(part.partId()).isEqualTo(TURN + ":m2:tool:1");
            try {
                assertThat(payloadMap(part)).containsEntry("id", "model-call-1")
                        .containsEntry("toolCallId", "model-call-1");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
        assertThat(merged.messages()).flatExtracting(ConversationViewSnapshot.ViewMessage::parts)
                .allSatisfy(part -> assertThat(part.partId()).doesNotStartWith("tool_result:"));
    }

    @Test
    void projectorFailsClosedWhenCanonicalToolModelIdsMissingOrMismatched() {
        TurnFact missingCall = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}")))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(missingCall), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class);

        TurnFact mismatch = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-2"))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(mismatch), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class);

        TurnFact artifactMissing = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "artifact_ref",
                                "{\"artifactId\":\"file-1\",\"version\":3}")))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(artifactMissing), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void projectorFailsClosedOnMultipleToolCallsInSingleAssistantMessage() {
        TurnFact multiple = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(
                                new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}"),
                                new PartFact(TURN + ":m1:tool:2", 2, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));

        assertThatThrownBy(() -> projectWith(factsSnapshot(multiple), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void projectorFailsClosedWhenToolCallIsNotAssistant() {
        TurnFact toolRole = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(toolRole), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("tool_call");

        TurnFact resultRole = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m1:r", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_result", "结果")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(resultRole), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("tool_result");
    }

    @Test
    void projectorFailsClosedOnDuplicatePartIdOrMultipleToolResults() {
        TurnFact duplicateInMessage = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(
                                new PartFact(TURN + ":m1:shared", 1, "text", "查询"),
                                new PartFact(TURN + ":m1:shared", 2, "tool_call", "list_tasks\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(duplicateInMessage), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("duplicate");

        TurnFact duplicateCallPart = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "read_file\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-2"))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(duplicateCallPart), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("duplicate");

        TurnFact multipleResults = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact(TURN + ":m1:tool:1", 1, "tool_call", "list_tasks\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                new MessageFact(TURN + ":m1:r", 1L, "tool", "FINAL",
                        List.of(
                                new PartFact(TURN + ":m1:tool:1", 1, "tool_result", "结果一"),
                                new PartFact(TURN + ":m1:tool:1", 2, "tool_result", "结果二")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));
        assertThatThrownBy(() -> projectWith(factsSnapshot(multipleResults), null, List.of()))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void activeSnapshotOrdersEachResultMessageImmediatelyAfterItsHost() {
        TurnFact userOnly = new TurnFact(TURN, 1L, 1L, "req-1", NOW, "DONE", List.of(
                new MessageFact(TURN + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact(TURN + ":m1:text", 1, "text", "问题")))));
        List<ConversationDelta> active = List.of(
                new ConversationDelta(CID, 2L, 11L, "run-1", "tool_start",
                        Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-1",
                                "name", "list_tasks", "args", "{}", "toolKind", "BACKEND", "status", "running"),
                        TURN + ":m2", TURN + ":m2:tool:1", true, false, "delta"),
                new ConversationDelta(CID, 2L, 12L, "run-1", "tool_start",
                        Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-2",
                                "name", "read_file", "args", "{}", "toolKind", "BACKEND", "status", "running"),
                        TURN + ":m3", TURN + ":m3:tool:1", true, false, "delta"),
                new ConversationDelta(CID, 2L, 13L, "run-1", "tool_result",
                        Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-1",
                                "name", "list_tasks", "toolKind", "BACKEND", "status", "EXECUTED",
                                "outcome", "ok", "result", "结果一"),
                        TURN + ":m2:r", TURN + ":m2:tool:1", false, true, "delta"),
                new ConversationDelta(CID, 2L, 14L, "run-1", "tool_result",
                        Map.of("role", "ASSISTANT", "partKind", "tool", "toolCallId", "model-call-2",
                                "name", "read_file", "toolKind", "BACKEND", "status", "EXECUTED",
                                "outcome", "ok", "result", "结果二"),
                        TURN + ":m3:r", TURN + ":m3:tool:1", false, true, "delta"));

        ConversationViewSnapshot projected = projectWith(factsSnapshot(userOnly), "run-1", active);

        assertThat(projected.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .containsExactly(TURN + ":m1", TURN + ":m2", TURN + ":m2:r", TURN + ":m3", TURN + ":m3:r");
        assertThat(messageByPrefix(projected, TURN + ":m2:r").parts()).singleElement().satisfies(part -> {
            assertThat(part.partId()).isEqualTo(TURN + ":m2:tool:1");
            try {
                assertThat(payloadMap(part)).containsEntry("id", "model-call-1")
                        .containsEntry("toolCallId", "model-call-1");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
        assertThat(messageByPrefix(projected, TURN + ":m3:r").parts()).singleElement().satisfies(part -> {
            assertThat(part.partId()).isEqualTo(TURN + ":m3:tool:1");
            try {
                assertThat(payloadMap(part)).containsEntry("id", "model-call-2")
                        .containsEntry("toolCallId", "model-call-2");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
    }
}
