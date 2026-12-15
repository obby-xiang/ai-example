package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
class D21ProtocolBackendTest {

    private static final String SESSION = "conv-d21-protocol";

    private static final String RUN_ID = TestRunIds.of(SESSION, "d21");

    private static final String TURN_ID = "turn-d21";

    private static final String CONVERSATION_ID = RunIds.conversationIdOf(RUN_ID);

    @Test
    void canonicalDeltaAndSnapshotSerializeTabIdAndRoundTripSnapshot() throws Exception {
        ConversationDelta delta = new ConversationDelta(CONVERSATION_ID, 7L, 3L, RUN_ID, "delta",
                Map.of("role", "ASSISTANT", "partKind", "text", "delta", "hi"), "m2", "m2:text",
                true, false, "delta");
        String deltaText = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(delta);
        JsonNode deltaJson = AiJsonUtils.OBJECT_MAPPER.readTree(deltaText);
        assertThat(deltaJson.has("tabId")).isTrue();
        assertThat(deltaJson.get("tabId").isNull()).isTrue();
        assertThat(deltaJson.get("conversationId").asText()).isEqualTo(CONVERSATION_ID);
        assertThat(deltaJson.get("version").asText()).isEqualTo("7");
        assertThat(deltaJson.get("eventSeq").asText()).isEqualTo("3");
        ConversationDelta deltaRoundTrip = AiJsonUtils.OBJECT_MAPPER.readValue(deltaText,
                ConversationDelta.class);
        assertThat(deltaRoundTrip).isEqualTo(delta);

        ConversationViewSnapshot snapshot = new ConversationViewSnapshot(CONVERSATION_ID, 7L, 3L, RUN_ID,
                RunSnapshot.RUNNING,
                List.of(new ConversationViewSnapshot.ViewMessage("m2", "ASSISTANT", "STREAMING",
                        List.of(new ConversationViewSnapshot.ViewPart("m2:text", "text", "hi", true, false),
                                new ConversationViewSnapshot.ViewPart("m2:reasoning", "reasoning", "think",
                                        false, true)),
                        Map.of("source", "d21", "nested", Map.of("k", "v")))),
                List.of(new ConversationViewSnapshot.ViewPendingCard("card-1", "select", RUN_ID, "turn-1",
                        1, 2, "PENDING", "decision-x", "call-1", 123456789L)), true);
        String snapshotText = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
        JsonNode snapshotJson = AiJsonUtils.OBJECT_MAPPER.readTree(snapshotText);
        assertThat(snapshotJson.has("tabId")).isTrue();
        assertThat(snapshotJson.get("tabId").isNull()).isTrue();
        assertThat(snapshotJson.get("conversationId").asText()).isEqualTo(CONVERSATION_ID);
        assertThat(snapshotJson.get("version").asText()).isEqualTo("7");
        assertThat(snapshotJson.get("coveredSeq").asText()).isEqualTo("3");
        assertThat(snapshotJson.get("activeRunId").asText()).isEqualTo(RUN_ID);
        assertThat(snapshotJson.get("runStatus").asText()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(snapshotJson.get("degraded").asBoolean()).isTrue();

        ConversationViewSnapshot roundTrip = AiJsonUtils.OBJECT_MAPPER.readValue(snapshotText,
                ConversationViewSnapshot.class);
        assertThat(roundTrip).isEqualTo(snapshot);
        assertThat(roundTrip.conversationId()).isEqualTo(CONVERSATION_ID);
        assertThat(roundTrip.version()).isEqualTo(7L);
        assertThat(roundTrip.coveredSeq()).isEqualTo(3L);
        assertThat(roundTrip.activeRunId()).isEqualTo(RUN_ID);
        assertThat(roundTrip.runStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(roundTrip.degraded()).isTrue();
        assertThat(roundTrip.messages()).singleElement().satisfies(message -> {
            assertThat(message.messageId()).isEqualTo("m2");
            assertThat(message.role()).isEqualTo("ASSISTANT");
            assertThat(message.status()).isEqualTo("STREAMING");
            assertThat(message.metadata()).containsEntry("source", "d21")
                    .containsEntry("nested", Map.of("k", "v"));
            assertThat(message.parts()).containsExactly(
                    new ConversationViewSnapshot.ViewPart("m2:text", "text", "hi", true, false),
                    new ConversationViewSnapshot.ViewPart("m2:reasoning", "reasoning", "think", false, true));
        });
        assertThat(roundTrip.pendingCards()).singleElement().satisfies(card -> {
            assertThat(card.cardId()).isEqualTo("card-1");
            assertThat(card.type()).isEqualTo("select");
            assertThat(card.runId()).isEqualTo(RUN_ID);
            assertThat(card.turnId()).isEqualTo("turn-1");
            assertThat(card.schemaVersion()).isEqualTo(1);
            assertThat(card.version()).isEqualTo(2);
            assertThat(card.status()).isEqualTo("PENDING");
            assertThat(card.decision()).isEqualTo("decision-x");
            assertThat(card.toolCallId()).isEqualTo("call-1");
            assertThat(card.createdAtMs()).isEqualTo(123456789L);
        });
        String reserialized = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(roundTrip);
        JsonNode roundTripJson = AiJsonUtils.OBJECT_MAPPER.readTree(reserialized);
        assertThat(roundTripJson.has("tabId")).isTrue();
        assertThat(roundTripJson.get("tabId").isNull()).isTrue();
    }

    @Test
    void realEmitterFramesAndHeartbeatCarryProtocolEnvelopeAndAppendVersion() {
        Fixture fixture = fixture(7L, 20L);
        SseChatEmitter emitter = fixture.newEmitter();
        FrameWire wire = FrameWire.attachTo(emitter);
        PendingToolCall pending = pending("call-d21", "list_tasks", PendingToolCall.KIND_BACKEND);
        PendingToolCall confirm = pending("call-confirm", "start_export", PendingToolCall.KIND_CONFIRM);
        confirm.setCardId("tool:call-confirm");
        confirm.setCardVersion(2);

        emitter.start(SESSION);
        emitter.isTextStarted();
        emitter.delta("hi");
        emitter.toolStart(pending);
        emitter.confirmRequest(confirm);
        emitter.heartbeat(Map.of("phase", "stage"));
        emitter.doneWithOutcome(Map.of("totalTokens", 2), "test-model", Map.of("cancelled", false), null);

        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).extracting(frame -> frame.get("type"))
                .containsExactly("start", "message_start", "delta", "tool_start", "confirm_request",
                        "heartbeat", "done");
        assertThat(frames).allSatisfy(frame -> {
            assertThat(frame).containsKey("tabId");
            assertThat(frame.get("tabId")).isNull();
            assertThat(frame).containsEntry("conversationId", CONVERSATION_ID);
            assertThat(frame.get("version")).isInstanceOf(Number.class);
            assertThat(((Number) frame.get("version")).longValue()).isEqualTo(7L);
        });
        assertThat(wire.payloads()).allSatisfy(payload -> {
            try {
                JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(payload);
                assertThat(node.has("tabId")).isTrue();
                assertThat(node.get("tabId").isNull()).isTrue();
                assertThat(node.get("version").isNumber()).isTrue();
                assertThat(node.get("version").asLong()).isEqualTo(7L);
                assertThat(node.get("conversationId").asText()).isEqualTo(CONVERSATION_ID);
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
        assertThat(fixture.appended()).allSatisfy(candidate -> {
            assertThat(candidate.payload()).doesNotContainKeys("conversationId", "version", "tabId");
            assertThat(candidate.version()).isEqualTo(7L);
        });
    }

    @Test
    void errorUnresolvedAndHeartbeatUseConfirmedOrHeadVersionWithoutFullReads() {
        Fixture fixture = fixture(7L, 20L);
        SseChatEmitter emitter = fixture.newEmitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION);
        clearInvocations(fixture.projector(), fixture.events());
        emitter.heartbeat(Map.of("phase", "stage"));
        emitter.heartbeat(Map.of("phase", "stage2"));
        emitter.error(ErrorCodes.AI_RUN_FAILED, "failed", Map.of("reason", "model"));

        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).extracting(frame -> frame.get("type"))
                .containsExactly("start", "heartbeat", "heartbeat", "error");
        assertThat(frames.stream().filter(frame -> "heartbeat".equals(frame.get("type"))))
                .hasSize(2)
                .extracting(frame -> ((Number) frame.get("heartbeatSeq")).longValue())
                .containsExactly(1L, 2L);
        assertThat(frames.get(3)).containsEntry("type", "error")
                .containsEntry("conversationId", CONVERSATION_ID)
                .containsEntry("code", ErrorCodes.AI_RUN_FAILED)
                .containsKey("tabId");
        assertThat(frames.get(3).get("tabId")).isNull();
        assertThat(((Number) frames.get(3).get("version")).longValue()).isEqualTo(7L);
        assertThat(frames.get(3)).doesNotContainKey("unconfirmed");
        assertThat(frames).allSatisfy(frame -> assertThat(((Number) frame.get("version")).longValue())
                .isEqualTo(7L));
        verify(fixture.events(), never()).head(anyString());
        verify(fixture.projector(), never()).project(anyString());

        Fixture knownErrorFixture = fixture(7L, 20L);
        SseChatEmitter knownErrorEmitter = knownErrorFixture.newEmitter();
        FrameWire knownErrorWire = FrameWire.attachTo(knownErrorEmitter);
        knownErrorEmitter.error(ErrorCodes.AI_RUN_FAILED, "known-error", Map.of());
        SseChatEmitter.TerminalEmitOutcome knownDuplicate = retryTerminal(knownErrorEmitter,
                errorFrame(ErrorCodes.AI_RUN_FAILED, "known-error"));
        SseChatEmitter.TerminalEmitOutcome knownConflict = retryTerminal(knownErrorEmitter,
                errorFrame(ErrorCodes.AI_RUN_FAILED, "changed-known-error"));
        assertThat(knownDuplicate).isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(knownConflict).isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(knownErrorWire.types()).containsExactly("error");
        assertThat(knownErrorWire.frames().getFirst()).doesNotContainKey("unconfirmed");

        Fixture unresolvedFixture = fixture(7L, 20L);
        SseChatEmitter unresolvedEmitter = unresolvedFixture.newEmitter();
        FrameWire unresolvedWire = FrameWire.attachTo(unresolvedEmitter);
        unresolvedEmitter.unresolvedEnding(ErrorCodes.AI_RUN_FAILED, "unresolved", Map.of());
        Map<String, Object> unresolved = unresolvedWire.frames().getFirst();
        assertThat(unresolved).containsEntry("type", "error")
                .containsEntry("conversationId", CONVERSATION_ID)
                .containsKey("tabId");
        assertThat(unresolved.get("tabId")).isNull();
        assertThat(((Number) unresolved.get("version")).longValue()).isEqualTo(7L);
    }

    @Test
    void recoveryFailureUsesHeadVersionAndUnknownDoneBecomesError() {
        Fixture fixture = fixture(7L, 20L);
        when(fixture.projector().project(CONVERSATION_ID))
                .thenThrow(new AiStateUnavailableException("projector unavailable"));
        when(fixture.events().head(CONVERSATION_ID))
                .thenReturn(new ConversationEventStore.ConversationHead(6L, 20L, RUN_ID,
                        RunSnapshot.RUNNING, 1L, 0L));
        SseChatEmitter emitter = fixture.newEmitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.heartbeat(Map.of("phase", "stage"));
        emitter.error(ErrorCodes.AI_RUN_FAILED, "failure", Map.of());
        assertThat(wire.types()).containsExactly("error");
        Map<String, Object> frame = wire.frames().getFirst();
        assertThat(frame).containsEntry("type", "error")
                .containsEntry("unconfirmed", true)
                .containsEntry("conversationId", CONVERSATION_ID)
                .containsKey("tabId");
        assertThat(frame.get("tabId")).isNull();
        assertThat(((Number) frame.get("version")).longValue()).isEqualTo(6L);
        assertThat(retryTerminal(emitter, errorFrame(ErrorCodes.AI_RUN_FAILED, "failure")))
                .isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(retryTerminal(emitter, errorFrame(ErrorCodes.AI_RUN_FAILED, "changed-failure")))
                .isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(wire.types()).containsExactly("error");
        verify(fixture.events(), org.mockito.Mockito.atLeastOnce()).head(CONVERSATION_ID);

        SseChatEmitter unresolvedEmitter = fixture.newEmitter();
        FrameWire unresolvedWire = FrameWire.attachTo(unresolvedEmitter);
        unresolvedEmitter.unresolvedEnding(ErrorCodes.AI_RUN_FAILED, "unresolved-recovery", Map.of());
        assertThat(unresolvedWire.frames()).singleElement().satisfies(item -> {
            assertThat(item).containsEntry("type", "error")
                    .containsEntry("code", ErrorCodes.AI_RUN_FAILED)
                    .containsEntry("message", "unresolved-recovery")
                    .containsEntry("unconfirmed", true)
                    .containsEntry("conversationId", CONVERSATION_ID)
                    .containsKey("tabId");
            assertThat(item.get("tabId")).isNull();
            assertThat(((Number) item.get("version")).longValue()).isEqualTo(6L);
        });

        Fixture doneFixture = fixture(7L, 20L);
        when(doneFixture.projector().project(CONVERSATION_ID))
                .thenThrow(new AiStateUnavailableException("projector unavailable"));
        when(doneFixture.events().head(CONVERSATION_ID))
                .thenReturn(new ConversationEventStore.ConversationHead(6L, 20L, RUN_ID,
                        RunSnapshot.RUNNING, 1L, 0L));
        SseChatEmitter doneEmitter = doneFixture.newEmitter();
        FrameWire doneWire = FrameWire.attachTo(doneEmitter);

        SseChatEmitter.TerminalEmitOutcome outcome = doneEmitter.doneWithOutcome(
                Map.of(), "test-model", Map.of(), null);
        SseChatEmitter.TerminalEmitOutcome duplicate = doneEmitter.doneWithOutcome(
                Map.of(), "test-model", Map.of(), null);

        assertThat(outcome).isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(duplicate).isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(doneWire.types()).containsExactly("error");
        Map<String, Object> doneFrame = doneWire.frames().getFirst();
        assertThat(doneFrame).containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true)
                .containsEntry("conversationId", CONVERSATION_ID)
                .containsKey("tabId");
        assertThat(doneFrame.get("tabId")).isNull();
        assertThat(((Number) doneFrame.get("version")).longValue()).isEqualTo(6L);
        assertThat(doneWire.types()).doesNotContain("done");
    }

    @Test
    void archiveMissingDoesNotDeliverNormalFramesAndUnknownTerminalIsUnconfirmedZero() {
        SseChatEmitter emitter = new SseChatEmitter(RUN_ID, null, null, null, null);
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION);
        emitter.delta("hi");
        emitter.heartbeat(Map.of("phase", "stage"));
        assertThat(wire.frames()).isEmpty();

        emitter.error(ErrorCodes.AI_RUN_FAILED, "failure", Map.of());
        assertThat(retryTerminal(emitter, errorFrame(ErrorCodes.AI_RUN_FAILED, "failure")))
                .isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(retryTerminal(emitter, errorFrame(ErrorCodes.AI_RUN_FAILED, "changed-failure")))
                .isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).singleElement().satisfies(frame -> {
            assertThat(frame).containsEntry("type", "error")
                    .containsEntry("conversationId", CONVERSATION_ID)
                    .containsEntry("unconfirmed", true)
                    .containsKey("tabId");
            assertThat(frame.get("tabId")).isNull();
            assertThat(frame.get("version")).isNotNull();
            assertThat(((Number) frame.get("version")).longValue()).isZero();
        });

        SseChatEmitter doneEmitter = new SseChatEmitter(RUN_ID, null, null, null, null);
        FrameWire doneWire = FrameWire.attachTo(doneEmitter);
        SseChatEmitter.TerminalEmitOutcome outcome = doneEmitter.doneWithOutcome(
                Map.of(), "test-model", Map.of(), null);
        SseChatEmitter.TerminalEmitOutcome doneDuplicate = doneEmitter.doneWithOutcome(
                Map.of(), "test-model", Map.of(), null);
        assertThat(outcome).isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(doneDuplicate).isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        Map<String, Object> doneFrame = doneWire.frames().getFirst();
        assertThat(doneFrame).containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true)
                .containsEntry("conversationId", CONVERSATION_ID)
                .containsKey("tabId");
        assertThat(doneFrame.get("tabId")).isNull();
        assertThat(((Number) doneFrame.get("version")).longValue()).isZero();
        assertThat(doneWire.types()).doesNotContain("done");

        SseChatEmitter unresolvedEmitter = new SseChatEmitter(RUN_ID, null, null, null, null);
        FrameWire unresolvedWire = FrameWire.attachTo(unresolvedEmitter);
        unresolvedEmitter.unresolvedEnding(ErrorCodes.AI_RUN_FAILED, "unresolved-missing", Map.of());
        assertThat(unresolvedWire.frames()).singleElement().satisfies(frame -> {
            assertThat(frame).containsEntry("type", "error")
                    .containsEntry("code", ErrorCodes.AI_RUN_FAILED)
                    .containsEntry("message", "unresolved-missing")
                    .containsEntry("unconfirmed", true)
                    .containsEntry("conversationId", CONVERSATION_ID)
                    .containsKey("tabId");
            assertThat(frame.get("tabId")).isNull();
            assertThat(((Number) frame.get("version")).longValue()).isZero();
        });
    }

    @Test
    void headFailureFailsClosedWithUnconfirmedZeroErrorAndNoHeartbeat() {
        Fixture fixture = fixture(7L, 20L);
        when(fixture.projector().project(CONVERSATION_ID))
                .thenThrow(new RedisConnectionFailureException("connection lost"));
        when(fixture.events().head(CONVERSATION_ID))
                .thenThrow(new RedisConnectionFailureException("connection lost"));
        SseChatEmitter emitter = fixture.newEmitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION);
        emitter.delta("hi");
        emitter.heartbeat(Map.of("phase", "stage"));
        emitter.error(ErrorCodes.AI_RUN_FAILED, "failure", Map.of());
        assertThat(retryTerminal(emitter, errorFrame(ErrorCodes.AI_RUN_FAILED, "failure")))
                .isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(retryTerminal(emitter, errorFrame(ErrorCodes.AI_RUN_FAILED, "changed-failure")))
                .isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);

        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).singleElement().satisfies(frame -> {
            assertThat(frame).containsEntry("type", "error")
                    .containsEntry("code", ErrorCodes.AI_RUN_FAILED)
                    .containsEntry("unconfirmed", true)
                    .containsEntry("conversationId", CONVERSATION_ID)
                    .containsKey("tabId");
            assertThat(frame.get("tabId")).isNull();
            assertThat(((Number) frame.get("version")).longValue()).isZero();
        });

        SseChatEmitter unresolvedEmitter = fixture.newEmitter();
        FrameWire unresolvedWire = FrameWire.attachTo(unresolvedEmitter);
        unresolvedEmitter.unresolvedEnding(ErrorCodes.AI_RUN_FAILED, "unresolved-head", Map.of());
        assertThat(unresolvedWire.frames()).singleElement().satisfies(item -> {
            assertThat(item).containsEntry("type", "error")
                    .containsEntry("code", ErrorCodes.AI_RUN_FAILED)
                    .containsEntry("message", "unresolved-head")
                    .containsEntry("unconfirmed", true)
                    .containsEntry("conversationId", CONVERSATION_ID)
                    .containsKey("tabId");
            assertThat(item.get("tabId")).isNull();
            assertThat(((Number) item.get("version")).longValue()).isZero();
        });
    }

    @Test
    void terminalIdempotencyRemainsConsistentWithUnifiedProtocolFields() {
        Fixture fixture = fixture(7L, 20L);
        SseChatEmitter emitter = fixture.newEmitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        SseChatEmitter.TerminalEmitOutcome first = emitter.doneWithOutcome(
                Map.of("totalTokens", 2), "test-model", Map.of("cancelled", false), null);
        SseChatEmitter.TerminalEmitOutcome duplicate = emitter.doneWithOutcome(
                Map.of("totalTokens", 2), "test-model", Map.of("cancelled", false), null);
        SseChatEmitter.TerminalEmitOutcome conflict = emitter.doneWithOutcome(
                Map.of("totalTokens", 3), "test-model", Map.of("cancelled", false), null);

        assertThat(first).isEqualTo(SseChatEmitter.TerminalEmitOutcome.APPENDED);
        assertThat(duplicate).isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(conflict).isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(wire.types()).containsExactly("done");
        Map<String, Object> frame = wire.frames().getFirst();
        assertThat(frame).containsEntry("conversationId", CONVERSATION_ID)
                .containsEntry("type", "done")
                .containsKey("tabId");
        assertThat(frame.get("tabId")).isNull();
        assertThat(((Number) frame.get("version")).longValue()).isEqualTo(7L);
    }

    @Test
    void restoredSnapshotVersionIsCachedForTerminalAndHeartbeatWithoutHeadRead() {
        Fixture fixture = fixture(11L, 30L);
        SseChatEmitter emitter = fixture.newEmitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.heartbeat(Map.of("phase", "stage"));
        emitter.isTextStarted();
        emitter.delta("hi");
        emitter.doneWithOutcome(Map.of(), "test-model", Map.of(), null);

        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).extracting(frame -> frame.get("type"))
                .containsExactly("heartbeat", "message_start", "delta", "done");
        assertThat(frames).allSatisfy(frame -> {
            assertThat(frame).containsEntry("conversationId", CONVERSATION_ID).containsKey("tabId");
            assertThat(frame.get("tabId")).isNull();
            assertThat(((Number) frame.get("version")).longValue()).isEqualTo(11L);
        });
        verify(fixture.events(), never()).head(anyString());
    }

    private static Map<String, Object> errorFrame(String code, String message) {
        Map<String, Object> frame = new java.util.LinkedHashMap<>();
        frame.put("type", "error");
        frame.put("runId", RUN_ID);
        frame.put("code", code);
        frame.put("message", message);
        return frame;
    }

    private static SseChatEmitter.TerminalEmitOutcome retryTerminal(SseChatEmitter emitter,
                                                                    Map<String, Object> frame) {
        return ReflectionTestUtils.invokeMethod(emitter, "emitTerminal", frame);
    }

    private static PendingToolCall pending(String toolCallId, String name, String kind) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(name);
        pending.setKind(kind);
        pending.setArguments("{}");
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
        return pending;
    }

    private static Fixture fixture(long version, long coveredSeq) {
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
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        ConversationViewSnapshot base = new ConversationViewSnapshot(CONVERSATION_ID, version, coveredSeq,
                RUN_ID, RunSnapshot.RUNNING, List.of(), List.of(), false);
        when(projector.project(CONVERSATION_ID)).thenReturn(base);
        when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(events.activeRunEvents(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(events.head(CONVERSATION_ID)).thenReturn(new ConversationEventStore.ConversationHead(
                version, coveredSeq, RUN_ID, RunSnapshot.RUNNING, 1L, 0L));
        List<ConversationEventCandidate> appended = new ArrayList<>();
        final long[] seq = {coveredSeq};
        when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            appended.add(candidate);
            seq[0]++;
            return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                    seq[0], candidate.version(), seq[0], 1L, false, "{}");
        });
        return new Fixture(store, events, projector, appended);
    }

    private record Fixture(RunStore store, ConversationEventStore events,
                           ConversationSnapshotProjector projector,
                           List<ConversationEventCandidate> appended) {

        private SseChatEmitter newEmitter() {
            return new SseChatEmitter(RUN_ID, store, events, projector, null);
        }
    }
}
