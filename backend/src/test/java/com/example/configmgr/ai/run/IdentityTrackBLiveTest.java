package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
class IdentityTrackBLiveTest {

    private static final String SESSION = "conv-identity-track-b";

    private static final String RUN_ID = TestRunIds.of(SESSION, "track-b");

    private static final String TURN_ID = "turn-track-b";

    private static final String CONVERSATION_ID = RunIds.conversationIdOf(RUN_ID);

    private static final String MODEL_CALL_1 = "model-call-1";

    private static final String MODEL_CALL_2 = "model-call-2";

    @Test
    void liveMultiToolAndPostToolTextMatchCanonicalB1Identities() {
        Fixture fixture = fixture(RUN_ID, TURN_ID, baseSnapshot(RUN_ID, 5L, List.of()), List.of());
        SseChatEmitter emitter = fixture.emitter();
        FrameWire wire = FrameWire.attachTo(emitter);
        PendingToolCall first = pending(MODEL_CALL_1, "list_tasks", PendingToolCall.KIND_BACKEND);
        PendingToolCall second = pending(MODEL_CALL_2, "read_file", PendingToolCall.KIND_BACKEND);

        emitter.isTextStarted();
        emitter.delta("先查再读");
        emitter.toolStart(first);
        emitter.toolStart(second);
        emitter.toolResult(first, false, "结果一");
        emitter.toolResult(second, false, "结果二");
        emitter.isTextStarted();
        emitter.delta("最终答案");

        List<ConversationEventCandidate> archived = fixture.archived();
        assertTextCandidate(archived, "先查再读", TURN_ID + ":m2:text");
        assertTextCandidate(archived, "最终答案", TURN_ID + ":m4:text");
        assertToolStart(archived, MODEL_CALL_1, TURN_ID + ":m2", TURN_ID + ":m2:tool:1");
        assertToolStart(archived, MODEL_CALL_2, TURN_ID + ":m3", TURN_ID + ":m3:tool:1");
        assertToolResult("tool_result", archived, MODEL_CALL_1, TURN_ID + ":m2:r", TURN_ID + ":m2:tool:1");
        assertToolResult("tool_result", archived, MODEL_CALL_2, TURN_ID + ":m3:r", TURN_ID + ":m3:tool:1");
        assertThat(archived).allSatisfy(candidate -> {
            if (candidate.partId() != null) {
                assertThat(candidate.partId()).doesNotStartWith("tool_result:");
            }
        });
        assertThat(wire.frames()).filteredOn(frame -> frame.get("messageId") != null)
                .allSatisfy(frame -> assertThat(String.valueOf(frame.get("partId"))).doesNotStartWith("tool_result:"));
        assertThat(wire.frames()).filteredOn(frame -> "tool_result".equals(frame.get("type")))
                .allSatisfy(frame -> assertThat(String.valueOf(frame.get("messageId")))
                        .endsWith(":r"));
        assertMatchesB1History(archived, List.of(
                new UserMessage("问题"),
                AssistantMessage.builder().content("先查再读")
                        .toolCalls(List.of(
                                new AssistantMessage.ToolCall(MODEL_CALL_1, "function", "list_tasks", "{}"),
                                new AssistantMessage.ToolCall(MODEL_CALL_2, "function", "read_file", "{}")))
                        .build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(MODEL_CALL_1, "list_tasks", "结果一"),
                        new ToolResponseMessage.ToolResponse(MODEL_CALL_2, "read_file", "结果二"))).build(),
                new AssistantMessage("最终答案")));
    }

    @Test
    void liveMultipleAssistantHopsMatchCanonicalB1Identities() {
        Fixture fixture = fixture(RUN_ID, TURN_ID, baseSnapshot(RUN_ID, 5L, List.of()), List.of());
        SseChatEmitter emitter = fixture.emitter();
        PendingToolCall first = pending(MODEL_CALL_1, "list_tasks", PendingToolCall.KIND_BACKEND);
        PendingToolCall second = pending(MODEL_CALL_2, "read_file", PendingToolCall.KIND_BACKEND);

        emitter.isTextStarted();
        emitter.delta("第一段");
        emitter.toolStart(first);
        emitter.toolResult(first, false, "结果一");
        emitter.isTextStarted();
        emitter.delta("第二段");
        emitter.toolStart(second);
        emitter.toolResult(second, false, "结果二");
        emitter.isTextStarted();
        emitter.delta("第三段");

        List<ConversationEventCandidate> archived = fixture.archived();
        assertTextCandidate(archived, "第一段", TURN_ID + ":m2:text");
        assertTextCandidate(archived, "第二段", TURN_ID + ":m3:text");
        assertTextCandidate(archived, "第三段", TURN_ID + ":m4:text");
        assertToolStart(archived, MODEL_CALL_1, TURN_ID + ":m2", TURN_ID + ":m2:tool:1");
        assertToolStart(archived, MODEL_CALL_2, TURN_ID + ":m3", TURN_ID + ":m3:tool:1");
        assertToolResult("tool_result", archived, MODEL_CALL_1, TURN_ID + ":m2:r", TURN_ID + ":m2:tool:1");
        assertToolResult("tool_result", archived, MODEL_CALL_2, TURN_ID + ":m3:r", TURN_ID + ":m3:tool:1");
        assertMatchesB1History(archived, List.of(
                new UserMessage("问题"),
                AssistantMessage.builder().content("第一段")
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                MODEL_CALL_1, "function", "list_tasks", "{}")))
                        .build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(MODEL_CALL_1, "list_tasks", "结果一"))).build(),
                AssistantMessage.builder().content("第二段")
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                MODEL_CALL_2, "function", "read_file", "{}")))
                        .build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(MODEL_CALL_2, "read_file", "结果二"))).build(),
                new AssistantMessage("第三段")));
    }

    @Test
    void sameRunResumeContinuesFromRestoredMaximumMessageSequence() {
        ConversationViewSnapshot snapshot = baseSnapshot(RUN_ID, 5L, List.of(
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m1", "USER", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m1:text", "text",
                                "问题", false, true)), java.util.Map.of()),
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m2", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:tool:1", "tool_call",
                                "{\"id\":\"model-call-1\",\"toolCallId\":\"model-call-1\",\"name\":\"list_tasks\",\"arguments\":\"{}\"}",
                                false, true)), java.util.Map.of()),
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m2:r", "TOOL", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:tool:1", "tool_result",
                                "{\"id\":\"model-call-1\",\"toolCallId\":\"model-call-1\",\"name\":\"list_tasks\",\"responseData\":\"结果一\"}",
                                false, true)), java.util.Map.of())));
        List<ConversationDelta> archivedEvents = List.of(
                new ConversationDelta(CONVERSATION_ID, 1L, 1L, RUN_ID, "tool_start",
                        java.util.Map.of("toolCallId", MODEL_CALL_1, "role", "ASSISTANT", "partKind", "tool"),
                        TURN_ID + ":m2", TURN_ID + ":m2:tool:1", true, false, "delta"),
                new ConversationDelta(CONVERSATION_ID, 1L, 2L, RUN_ID, "tool_result",
                        java.util.Map.of("toolCallId", MODEL_CALL_1, "role", "ASSISTANT", "partKind", "tool"),
                        TURN_ID + ":m2:r", TURN_ID + ":m2:tool:1", false, true, "delta"));
        Fixture fixture = fixture(RUN_ID, TURN_ID, snapshot, archivedEvents);
        SseChatEmitter emitter = fixture.emitter();
        PendingToolCall next = pending("model-call-2", "read_file", PendingToolCall.KIND_BACKEND);

        emitter.toolStart(next);
        emitter.toolResult(next, false, "结果二");
        emitter.isTextStarted();
        emitter.delta("续跑答案");

        List<ConversationEventCandidate> archived = fixture.archived();
        assertThat(fixture.archivedAll()).hasSizeGreaterThanOrEqualTo(4);
        List<ConversationEventCandidate> newEvents = fixture.newEvents();
        assertToolStart(newEvents, "model-call-2", TURN_ID + ":m3", TURN_ID + ":m3:tool:1");
        assertToolResult("tool_result", newEvents, "model-call-2", TURN_ID + ":m3:r", TURN_ID + ":m3:tool:1");
        assertTextCandidate(newEvents, "续跑答案", TURN_ID + ":m4:text");
        assertThat(archived).isNotNull();
    }

    @Test
    void restoreUsesArchivedMaximumSequenceWhenItExceedsSnapshot() {
        ConversationViewSnapshot snapshot = baseSnapshot(RUN_ID, 5L, List.of(
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m2", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:text", "text",
                                "旧正文", false, true)), java.util.Map.of())));
        List<ConversationDelta> archivedEvents = List.of(
                new ConversationDelta(CONVERSATION_ID, 1L, 1L, RUN_ID, "delta",
                        java.util.Map.of("role", "ASSISTANT", "partKind", "text", "delta", "更晚"),
                        TURN_ID + ":m4", TURN_ID + ":m4:text", true, false, "delta"));
        Fixture fixture = fixture(RUN_ID, TURN_ID, snapshot, archivedEvents);
        SseChatEmitter emitter = fixture.emitter();
        PendingToolCall next = pending("model-call-9", "export_file", PendingToolCall.KIND_BACKEND);

        emitter.toolStart(next);
        emitter.toolResult(next, false, "结果九");

        List<ConversationEventCandidate> newEvents = fixture.newEvents();
        assertToolStart(newEvents, "model-call-9", TURN_ID + ":m5", TURN_ID + ":m5:tool:1");
        assertToolResult("tool_result", newEvents, "model-call-9", TURN_ID + ":m5:r", TURN_ID + ":m5:tool:1");
    }

    @Test
    void newRunResumeContinuesSameTurnFromSnapshotMaximum() {
        String run2 = TestRunIds.of(SESSION, "track-b-new-run");
        ConversationViewSnapshot snapshot = baseSnapshot(run2, 5L, List.of(
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m1", "USER", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m1:text", "text",
                                "问题", false, true)), java.util.Map.of()),
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m2", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:text", "text",
                                "第一轮", false, true)), java.util.Map.of()),
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m3", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m3:text", "text",
                                "第二轮", false, true)), java.util.Map.of())));
        Fixture fixture = fixture(run2, TURN_ID, snapshot, List.of());
        SseChatEmitter emitter = fixture.emitter();
        PendingToolCall next = pending("model-call-new-run", "list_tasks", PendingToolCall.KIND_BACKEND);

        emitter.toolStart(next);
        emitter.toolResult(next, false, "新 run 结果");

        List<ConversationEventCandidate> newEvents = fixture.newEvents();
        assertToolStart(newEvents, "model-call-new-run", TURN_ID + ":m4", TURN_ID + ":m4:tool:1");
        assertToolResult("tool_result", newEvents, "model-call-new-run", TURN_ID + ":m4:r",
                TURN_ID + ":m4:tool:1");
    }

    @Test
    void newRunWithNewTurnStartsAtCanonicalM2() {
        String run2 = TestRunIds.of(SESSION, "track-b-new-turn");
        String newTurn = "turn-track-b-new";
        Fixture fixture = fixture(run2, newTurn, baseSnapshot(run2, 5L, List.of()), List.of());
        SseChatEmitter emitter = fixture.emitter();
        PendingToolCall next = pending("model-call-new-turn", "list_tasks", PendingToolCall.KIND_BACKEND);

        emitter.toolStart(next);
        emitter.toolResult(next, false, "新轮结果");

        List<ConversationEventCandidate> newEvents = fixture.newEvents();
        assertToolStart(newEvents, "model-call-new-turn", newTurn + ":m2", newTurn + ":m2:tool:1");
        assertToolResult("tool_result", newEvents, "model-call-new-turn", newTurn + ":m2:r",
                newTurn + ":m2:tool:1");
    }

    @Test
    void concurrentToolAllocationsAreUniqueAndMonotonic() throws Exception {
        Fixture fixture = fixture(RUN_ID, TURN_ID, baseSnapshot(RUN_ID, 5L, List.of()), List.of());
        SseChatEmitter emitter = fixture.emitter();
        int count = 8;
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                        emitter.toolStart(pending("call-concurrent-" + index, "tool-" + index,
                                PendingToolCall.KIND_BACKEND));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        List<ConversationEventCandidate> starts = fixture.newEvents().stream()
                .filter(candidate -> "tool_start".equals(candidate.kind())).toList();
        assertThat(starts).hasSize(count);
        assertThat(starts).extracting(ConversationEventCandidate::messageId).doesNotHaveDuplicates()
                .allSatisfy(messageId -> assertThat(messageId).startsWith(TURN_ID + ":m"));
        assertThat(starts).extracting(ConversationEventCandidate::partId).doesNotHaveDuplicates()
                .allSatisfy(partId -> assertThat(partId).doesNotStartWith("tool_result:"));
        assertThat(starts).allMatch(candidate -> candidate.partId().equals(candidate.messageId() + ":tool:1"));
        assertThat(starts.stream().map(ConversationEventCandidate::messageId).collect(java.util.stream.Collectors.toSet()))
                .isEqualTo(java.util.Set.of(
                        TURN_ID + ":m2", TURN_ID + ":m3", TURN_ID + ":m4", TURN_ID + ":m5",
                        TURN_ID + ":m6", TURN_ID + ":m7", TURN_ID + ":m8", TURN_ID + ":m9"));
    }

    @Test
    void frontendToolResultFramePayloadAndArchiveShareToolResultIdentity() {
        Fixture fixture = fixture(RUN_ID, TURN_ID, baseSnapshot(RUN_ID, 5L, List.of()), List.of());
        SseChatEmitter emitter = fixture.emitter();
        FrameWire wire = FrameWire.attachTo(emitter);
        PendingToolCall pending = pending(MODEL_CALL_1, "ui_highlight", PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());

        emitter.toolStart(pending);
        emitter.frontendToolResult(pending, "{\"ok\":true}");

        List<java.util.Map<String, Object>> frames = wire.frames();
        java.util.Map<String, Object> startFrame = frames.stream()
                .filter(frame -> "tool_start".equals(frame.get("type"))).findFirst().orElseThrow();
        java.util.Map<String, Object> resultFrame = frames.stream()
                .filter(frame -> "frontend_tool_result".equals(frame.get("type"))).findFirst().orElseThrow();
        assertThat(startFrame).containsEntry("messageId", TURN_ID + ":m2")
                .containsEntry("partId", TURN_ID + ":m2:tool:1");
        assertThat(resultFrame).containsEntry("messageId", TURN_ID + ":m2:r")
                .containsEntry("partId", TURN_ID + ":m2:tool:1")
                .containsEntry("toolCallId", MODEL_CALL_1);
        List<ConversationEventCandidate> archived = fixture.newEvents().stream()
                .filter(candidate -> "frontend_tool_result".equals(candidate.kind())).toList();
        assertThat(archived).singleElement().satisfies(candidate -> {
            assertThat(candidate.messageId()).isEqualTo(String.valueOf(resultFrame.get("messageId")))
                    .isEqualTo(TURN_ID + ":m2:r");
            assertThat(candidate.partId()).isEqualTo(String.valueOf(resultFrame.get("partId")))
                    .isEqualTo(TURN_ID + ":m2:tool:1");
            assertThat(candidate.open()).isFalse();
            assertThat(candidate.closed()).isTrue();
            assertThat(candidate.payload()).containsEntry("toolCallId", MODEL_CALL_1)
                    .containsEntry("partKind", "tool")
                    .containsEntry("toolKind", PendingToolCall.KIND_FRONTEND)
                    .containsEntry("role", "ASSISTANT");
        });
    }

    @Test
    void restoredOpenTextOnToolHostedStreamingMessageEndsOnOriginalMessage() {
        ConversationViewSnapshot snapshot = baseSnapshot(RUN_ID, 5L, List.of(
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m2", "ASSISTANT", "STREAMING",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:text", "text",
                                        "已输出", true, false),
                                new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:tool:1", "tool_call",
                                        "{\"id\":\"model-call-1\",\"toolCallId\":\"model-call-1\",\"type\":\"function\",\"name\":\"list_tasks\",\"arguments\":\"{}\"}",
                                        true, false)),
                        java.util.Map.of())));
        Fixture fixture = fixture(RUN_ID, TURN_ID, snapshot, List.of());
        SseChatEmitter emitter = fixture.emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        boolean ended = emitter.isTextEnded(3);

        assertThat(ended).isTrue();
        java.util.Map<String, Object> endFrame = wire.frames().stream()
                .filter(frame -> "message_end".equals(frame.get("type")))
                .findFirst().orElseThrow();
        assertThat(endFrame).containsEntry("messageId", TURN_ID + ":m2")
                .containsEntry("partId", TURN_ID + ":m2:text")
                .containsEntry("kind", "text");
        assertThat(fixture.newEvents()).allSatisfy(candidate -> {
            assertThat(candidate.messageId()).isEqualTo(TURN_ID + ":m2");
            assertThat(candidate.partId()).isEqualTo(TURN_ID + ":m2:text");
        });
    }

    @Test
    void restoredOpenReasoningOnToolHostedStreamingMessageEndsOnOriginalMessage() {
        ConversationViewSnapshot snapshot = baseSnapshot(RUN_ID, 5L, List.of(
                new ConversationViewSnapshot.ViewMessage(TURN_ID + ":m2", "ASSISTANT", "STREAMING",
                        List.of(new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:reasoning", "reasoning",
                                        "思考中", true, false),
                                new ConversationViewSnapshot.ViewPart(TURN_ID + ":m2:tool:1", "tool_call",
                                        "{\"id\":\"model-call-1\",\"toolCallId\":\"model-call-1\",\"type\":\"function\",\"name\":\"list_tasks\",\"arguments\":\"{}\"}",
                                        true, false)),
                        java.util.Map.of())));
        Fixture fixture = fixture(RUN_ID, TURN_ID, snapshot, List.of());
        SseChatEmitter emitter = fixture.emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        boolean ended = emitter.isReasoningEnded();

        assertThat(ended).isTrue();
        java.util.Map<String, Object> endFrame = wire.frames().stream()
                .filter(frame -> "message_end".equals(frame.get("type")))
                .findFirst().orElseThrow();
        assertThat(endFrame).containsEntry("messageId", TURN_ID + ":m2")
                .containsEntry("partId", TURN_ID + ":m2:reasoning")
                .containsEntry("kind", "reasoning");
        assertThat(fixture.newEvents()).allSatisfy(candidate -> {
            assertThat(candidate.messageId()).isEqualTo(TURN_ID + ":m2");
            assertThat(candidate.partId()).isEqualTo(TURN_ID + ":m2:reasoning");
        });
    }

    @Test
    void missingModelToolCallIdFailsClosedWithoutArchiveOrFrame() {
        Fixture fixture = fixture(RUN_ID, TURN_ID, baseSnapshot(RUN_ID, 5L, List.of()), List.of());
        SseChatEmitter emitter = fixture.emitter();
        FrameWire wire = FrameWire.attachTo(emitter);
        PendingToolCall missing = pending(null, "list_tasks", PendingToolCall.KIND_BACKEND);

        assertThatThrownBy(() -> emitter.toolStart(missing))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("toolCallId");
        assertThatThrownBy(() -> emitter.toolResult(missing, false, "结果"))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("toolCallId");
        assertThat(fixture.newEvents()).isEmpty();
        assertThat(wire.types()).isEmpty();
    }

    private static void assertTextCandidate(List<ConversationEventCandidate> archived, String text,
                                            String expectedPartId) {
        ConversationEventCandidate candidate = archived.stream()
                .filter(item -> "delta".equals(item.kind()) && text.equals(item.payload().get("delta")))
                .findFirst().orElseThrow();
        assertThat(candidate.messageId() + ":text").isEqualTo(expectedPartId);
        assertThat(candidate.partId()).isEqualTo(expectedPartId);
        assertThat(candidate.open()).isTrue();
        assertThat(candidate.closed()).isFalse();
    }

    private static void assertToolStart(List<ConversationEventCandidate> archived, String toolCallId,
                                        String expectedMessageId, String expectedPartId) {
        ConversationEventCandidate candidate = archived.stream()
                .filter(item -> "tool_start".equals(item.kind())
                        && toolCallId.equals(item.payload().get("toolCallId")))
                .findFirst().orElseThrow();
        assertThat(candidate.messageId()).isEqualTo(expectedMessageId);
        assertThat(candidate.partId()).isEqualTo(expectedPartId);
        assertThat(candidate.open()).isTrue();
        assertThat(candidate.closed()).isFalse();
    }

    private static void assertToolResult(String kind, List<ConversationEventCandidate> archived, String toolCallId,
                                         String expectedMessageId, String expectedPartId) {
        ConversationEventCandidate candidate = archived.stream()
                .filter(item -> kind.equals(item.kind()) && toolCallId.equals(item.payload().get("toolCallId")))
                .findFirst().orElseThrow();
        assertThat(candidate.messageId()).isEqualTo(expectedMessageId);
        assertThat(candidate.partId()).isEqualTo(expectedPartId);
        assertThat(candidate.partId()).doesNotStartWith("tool_result:");
        assertThat(candidate.payload()).containsEntry("toolCallId", toolCallId);
        assertThat(candidate.open()).isFalse();
        assertThat(candidate.closed()).isTrue();
    }

    private static void assertMatchesB1History(List<ConversationEventCandidate> archived, List<Message> history) {
        TurnFact turn = new MessageTurnFactAdapter().adapt(TURN_ID, 1L, "req-track-b", "DONE",
                Instant.parse("2026-12-15T00:00:00Z"), history).turn();
        assertThat(turn.messages()).extracting(MessageFact::messageId)
                .contains(TURN_ID + ":m2", TURN_ID + ":m2:r", TURN_ID + ":m3", TURN_ID + ":m3:r");
        Set<String> b1ToolIds = new java.util.LinkedHashSet<>();
        for (MessageFact message : turn.messages()) {
            for (PartFact part : message.parts()) {
                if ("tool_call".equals(part.kind()) || "tool_result".equals(part.kind())) {
                    b1ToolIds.add(message.messageId() + "|" + part.partId());
                }
            }
        }
        Set<String> archivedToolIds = archived.stream()
                .filter(candidate -> candidate.payload().containsKey("toolCallId"))
                .filter(candidate -> "tool_start".equals(candidate.kind()) || "tool_result".equals(candidate.kind()))
                .map(candidate -> candidate.messageId() + "|" + candidate.partId())
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        assertThat(archivedToolIds).isEqualTo(b1ToolIds);
    }

    private static Fixture fixture(String runId, String turnId, ConversationViewSnapshot base,
                                   List<ConversationDelta> archivedEvents) {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(runId);
        run.setTurnId(turnId);
        run.setSessionId(SESSION);
        run.setTenantId(1L);
        run.setUserId(101L);
        RunStore store = mock(RunStore.class);
        when(store.get(runId)).thenReturn(run);
        when(store.claimFor(runId)).thenReturn(new ClaimToken("owner", 3L, Instant.now()));
        when(store.heldRunEpoch(runId)).thenReturn(7L);
        ConversationEventStore events = mock(ConversationEventStore.class);
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        when(projector.project(base.conversationId())).thenReturn(base);
        when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(events.activeRunEvents(anyString(), anyString(), anyInt())).thenReturn(archivedEvents);
        List<ConversationEventCandidate> archived = new ArrayList<>();
        List<ConversationEventCandidate> restored = List.copyOf(archivedEvents.stream()
                .map(delta -> new ConversationEventCandidate(base.conversationId(), runId, 7L, 3L,
                        runId + ":restored:" + delta.eventSeq(), delta.version(), delta.kind(), delta.payload(),
                        delta.replay(), delta.messageId(), delta.partId(), delta.open(), delta.closed(),
                        delta.eventSeq(), base))
                .toList());
        when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            archived.add(candidate);
            return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                    base.coveredSeq() + archived.size(), candidate.version(), base.coveredSeq(), 1L, false, "{}");
        });
        return new Fixture(new SseChatEmitter(runId, store, events, projector, null), archived, restored);
    }

    private static ConversationViewSnapshot baseSnapshot(String runId, long coveredSeq,
                                                         List<ConversationViewSnapshot.ViewMessage> messages) {
        String conversationId = RunIds.conversationIdOf(runId);
        return new ConversationViewSnapshot(conversationId, 1L, coveredSeq, runId, RunSnapshot.RUNNING,
                messages, List.of(), false);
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

    private record Fixture(SseChatEmitter emitter, List<ConversationEventCandidate> appended,
                           List<ConversationEventCandidate> restored) {

        private List<ConversationEventCandidate> archived() {
            return List.copyOf(this.appended);
        }

        private List<ConversationEventCandidate> newEvents() {
            return List.copyOf(this.appended);
        }

        private List<ConversationEventCandidate> archivedAll() {
            List<ConversationEventCandidate> all = new ArrayList<>(this.restored);
            all.addAll(this.appended);
            return all;
        }
    }
}
