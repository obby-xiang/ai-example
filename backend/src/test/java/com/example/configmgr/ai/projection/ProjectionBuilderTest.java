package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.context.ToolSchemaSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProjectionBuilderTest {

    private final ProjectionBuilder builder = new ProjectionBuilder();

    @Test
    void projectionSkipsUnpairedToolCallAndRendersTextMessages() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact turn = new TurnFact("turn-1", 1L, 2L, null, t0, "RUNNING",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                                List.of(new PartFact("p1", 1, "text", "hello"))),
                        new MessageFact("m2", 2L, "assistant", "FINAL",
                                List.of(new PartFact("p2", 1, "text", "answer"),
                                        new PartFact("secret-call", 2, "tool_call",
                                                "{\"secret\":1}")),
                                java.util.Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-secret"))));
        ProjectionInput input = new ProjectionInput("system-rules", "task-view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING, "turn-1")),
                List.of(turn));

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.messages()).extracting(ProjectionMessage::content)
                .contains("hello", "answer");
        assertThat(projection.messages()).extracting(ProjectionMessage::content)
                .noneMatch(content -> content.contains("secret-call")
                        || content.contains("{\"secret\":1}"));
        assertThat(projection.messages()).filteredOn(message -> "assistant".equals(message.role()))
                .allSatisfy(message -> assertThat(message.content()).isNotBlank());
    }

    private static MessageFact toolCallMessage(String messageId, long seq, String partId, String modelId) {
        return new MessageFact(messageId, seq, "assistant", "FINAL",
                List.of(new PartFact(partId, 1, "tool_call", "tool\u0000{}")),
                java.util.Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelId));
    }

    private static MessageFact toolResultMessage(String messageId, long seq, String partId, String modelId,
                                                 String payload) {
        return new MessageFact(messageId, seq, "tool", "FINAL",
                List.of(new PartFact(partId, 1, "tool_result", payload)),
                java.util.Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelId));
    }

    @Test
    void toolResultsUseFullTextForLatestTurnAndSummaryForOlderTurns() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact older = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(toolCallMessage("m1-call", 1L, "call-1", "model-old"),
                        toolResultMessage("m1", 2L, "call-1", "model-old", "full-old")));
        TurnFact latest = new TurnFact("turn-2", 2L, 2L, null, t0, "DONE",
                List.of(toolCallMessage("m2-call", 1L, "call-2", "model-new"),
                        toolResultMessage("m2", 2L, "call-2", "model-new", "full-new")));
        ProjectionInput input = new ProjectionInput("system-rules", "task-view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING)),
                List.of(older, latest),
                List.of(new ToolResultView("turn-1", "call-1", "full-old", "summary-old"),
                        new ToolResultView("turn-2", "call-2", "full-new", "summary-new")));

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.messages()).filteredOn(message -> "tool".equals(message.role()))
                .extracting(ProjectionMessage::content)
                .containsExactly("summary-old", "full-new");
        assertThat(projection.messages()).filteredOn(message -> "tool".equals(message.role()))
                .extracting(ProjectionMessage::toolCallId)
                .containsExactly("model-old", "model-new");
    }

    @Test
    void projectionProtectsPendingTurnToolsKeepsOrderAndTools() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact older = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(toolCallMessage("m1-call", 1L, "call-1", "model-old"),
                        toolResultMessage("m1", 2L, "call-1", "model-old", "payload-old")));
        TurnFact latest = new TurnFact("turn-2", 2L, 2L, null, t0, "DONE",
                List.of(new MessageFact("m2", 1L, "assistant", "FINAL",
                                List.of(new PartFact("t", 1, "text", "answer"))),
                        toolCallMessage("m2-call", 2L, "call-2", "model-new"),
                        toolResultMessage("m2-tool", 3L, "call-2", "model-new", "payload-new")));
        ProjectionInput input = new ProjectionInput("system-rules", "task-view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING)),
                List.of(older, latest),
                List.of(new ToolResultView("turn-1", "call-1", "full-old", "summary-old"),
                        new ToolResultView("turn-2", "call-2", "full-new", "summary-new")),
                java.util.Set.of("turn-1"), List.of("tool-a", "tool-b"));

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.tools()).containsExactly("tool-a", "tool-b");
        assertThat(projection.messages()).filteredOn(message -> "tool".equals(message.role()))
                .extracting(ProjectionMessage::content)
                .containsExactly("full-old", "full-new");
        assertThat(projection.messages()).extracting(ProjectionMessage::content)
                .containsSubsequence("answer", "full-new");
    }

    @Test
    void olderPreviewIsGraphemeSafeAndBounded() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        String payload = "a".repeat(ProjectionBuilder.TOOL_PREVIEW_MAX_CHARS - 1) + "😀" + "b";
        TurnFact older = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(toolCallMessage("m1-call", 1L, "call-1", "model-old"),
                        toolResultMessage("m1", 2L, "call-1", "model-old", payload)));
        TurnFact latest = new TurnFact("turn-2", 2L, 2L, null, t0, "DONE",
                List.of(new MessageFact("m2", 1L, "user", "FINAL",
                        List.of(new PartFact("p2", 1, "text", "latest")))));
        ProjectionInput input = new ProjectionInput("system-rules", "task-view", List.of(),
                List.of(older, latest));

        String content = this.builder.build(input).messages().stream()
                .filter(message -> "tool".equals(message.role()))
                .findFirst().orElseThrow().content();

        assertThat(content).endsWith("...");
        assertThat(content.length()).isLessThanOrEqualTo(
                ProjectionBuilder.TOOL_PREVIEW_MAX_CHARS + 3);
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertThat(i + 1 < content.length()).isTrue();
                assertThat(Character.isLowSurrogate(content.charAt(i + 1))).isTrue();
                i++;
            } else {
                assertThat(Character.isLowSurrogate(ch)).isFalse();
            }
        }
    }

    @Test
    void projectionContainsSystemTaskViewAndPendingStatusText() {
        ProjectionInput input = new ProjectionInput(
                "system-rules",
                "task-view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING)),
                List.of());

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.system()).isEqualTo("system-rules");
        assertThat(projection.messages()).hasSize(2);
        assertThat(projection.messages().get(0).role()).isEqualTo("system");
        assertThat(projection.messages().get(0).content()).isEqualTo("system-rules");
        assertThat(projection.messages().get(1).role()).isEqualTo("system");
        assertThat(projection.messages().get(1).content())
                .contains("task-view", "card-1", "CONFIRM", "PENDING");
    }

    @Test
    void stableSystemRulesAndBusinessTextAreSeparateSystemMessages() {
        ProjectionInput input = new ProjectionInput(
                "stable-rules",
                "task-view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING)),
                List.of());

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.messages()).hasSize(2);
        assertThat(projection.messages().get(0).role()).isEqualTo("system");
        assertThat(projection.messages().get(0).content()).isEqualTo("stable-rules");
        assertThat(projection.messages().get(1).role()).isEqualTo("system");
        assertThat(projection.messages().get(1).content())
                .contains("task-view", "card-1", "CONFIRM", "PENDING")
                .doesNotContain("stable-rules");
    }

    @Test
    void closedHistoryWithUnpairedToolCallFailsClosedInsteadOfFiltering() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("p-text", 1, "text", "answer"),
                                new PartFact("call-1", 2, "tool_call", "tool\u0000{}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-1"))));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        assertThatThrownBy(() -> this.builder.build(input))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void closedHistoryWithOrphanToolResultFailsClosed() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(toolResultMessage("m1", 1L, "call-1", "model-1", "orphan-result")));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        assertThatThrownBy(() -> this.builder.build(input))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void closedHistoryWithInterleavedToolCallsAndResultsFailsClosed() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE", List.of(
                toolCallMessage("m1-call", 1L, "call-1", "model-1"),
                toolCallMessage("m2-call", 2L, "call-2", "model-2"),
                toolResultMessage("m1-tool", 3L, "call-1", "model-1", "r1"),
                toolResultMessage("m2-tool", 4L, "call-2", "model-2", "r2")));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        assertThatThrownBy(() -> this.builder.build(input))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void crossTurnToolPairingFailsClosed() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact callTurn = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(toolCallMessage("m1-call", 1L, "call-x", "model-x")));
        TurnFact resultTurn = new TurnFact("turn-2", 2L, 2L, null, t0, "DONE",
                List.of(toolResultMessage("m2-tool", 1L, "call-x", "model-x", "cross-turn")));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(),
                List.of(callTurn, resultTurn));

        assertThatThrownBy(() -> this.builder.build(input))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void nonCanonicalReasoningPartFailsClosedInsteadOfSplicingIntoMetadata() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("p-r", 1, "reasoning", "TRUNCATED-REASON"),
                                new PartFact("p-t", 2, "text", "answer")),
                        Map.of("reasoningContent", "CANONICAL-FULL-REASON"))));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        assertThatThrownBy(() -> this.builder.build(input))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void metadataTypesAndValuesRoundTripVerbatimWithoutSplicing() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoningContent", "THINK-\n-EXACT");
        metadata.put("stopped", Boolean.TRUE);
        metadata.put("errorCode", "E1");
        metadata.put("count", 7);
        metadata.put("nested", List.of("a", Map.of("flag", false, "nums", List.of(1, 2, 3)), List.of()));
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("p-t", 1, "text", "answer")), metadata)));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        ModelProjection projection = this.builder.build(input);

        ProjectionMessage assistant = projection.messages().stream()
                .filter(message -> "assistant".equals(message.role())).findFirst().orElseThrow();
        assertThat(assistant.metadata()).isEqualTo(metadata);
        assertThat(assistant.metadata().get("reasoningContent")).isEqualTo("THINK-\n-EXACT");
        assertThat(assistant.metadata().get("stopped")).isInstanceOf(Boolean.class).isEqualTo(Boolean.TRUE);
        assertThat(assistant.metadata().get("count")).isInstanceOf(Integer.class).isEqualTo(7);
        assertThat(assistant.metadata().get("nested")).isInstanceOf(List.class);
        List<Message> springMessages = ProjectionMessages.toSpringMessages(projection.messages());
        AssistantMessage springAssistant = springMessages.stream()
                .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                .findFirst().orElseThrow();
        assertThat(springAssistant.getMetadata()).containsAllEntriesOf(metadata);
        assertThat(springAssistant.getMetadata().get("reasoningContent")).isEqualTo("THINK-\n-EXACT");
        assertThat(springAssistant.getMetadata().get("stopped")).isInstanceOf(Boolean.class);
        assertThat(springAssistant.getMetadata().get("nested")).isEqualTo(metadata.get("nested"));
        assertThat(springAssistant.getMetadata().keySet())
                .containsAll(metadata.keySet());
        assertThat(springAssistant.getMetadata().keySet())
                .allMatch(key -> metadata.containsKey(key)
                        || org.springframework.ai.chat.messages.AbstractMessage.MESSAGE_TYPE.equals(key));
    }

    @Test
    void nonStringReasoningContentMetadataKeepsOriginalTypeAndValue() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        Map<String, Object> typed = Map.of("kind", "structured", "parts", List.of("x", 2));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoningContent", typed);
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("p-t", 1, "text", "answer")), metadata)));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        ModelProjection projection = this.builder.build(input);

        ProjectionMessage assistant = projection.messages().stream()
                .filter(message -> "assistant".equals(message.role())).findFirst().orElseThrow();
        assertThat(assistant.metadata().get("reasoningContent")).isEqualTo(typed).isNotInstanceOf(String.class);
    }

    @Test
    void multiToolCallMetadataOnlyRestoredOnFirstAssistantAndNotDuplicated() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        Map<String, Object> rich = new LinkedHashMap<>();
        rich.put("reasoningContent", "RICH-REASON");
        rich.put("stopped", Boolean.FALSE);
        rich.put("errorCode", "NONE");
        rich.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-1");
        MessageFact call1 = new MessageFact("m1-call", 1L, "assistant", "FINAL",
                List.of(new PartFact("call-1", 1, "tool_call", "tool-a\u0000{\"x\":1}")), rich);
        MessageFact tool1 = new MessageFact("m1-tool", 2L, "tool", "FINAL",
                List.of(new PartFact("call-1", 1, "tool_result", "r1")),
                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-1"));
        MessageFact call2 = new MessageFact("m2-call", 3L, "assistant", "FINAL",
                List.of(new PartFact("call-2", 1, "tool_call", "tool-a\u0000{\"x\":2}")),
                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-2"));
        MessageFact tool2 = new MessageFact("m2-tool", 4L, "tool", "FINAL",
                List.of(new PartFact("call-2", 1, "tool_result", "r2")),
                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-2"));
        TurnFact closed = new TurnFact("turn-1", 1L, 2L, null, t0, "DONE",
                List.of(call1, tool1, call2, tool2));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(closed));

        ModelProjection projection = this.builder.build(input);

        List<ProjectionMessage> assistantCalls = projection.messages().stream()
                .filter(message -> "assistant".equals(message.role()) && !message.toolCalls().isEmpty())
                .toList();
        assertThat(assistantCalls).hasSize(2);
        assertThat(assistantCalls.getFirst().metadata()).isEqualTo(rich);
        assertThat(assistantCalls.get(1).metadata())
                .doesNotContainKeys("reasoningContent", "stopped", "errorCode");
        long reasoningCount = projection.messages().stream()
                .filter(message -> message.metadata().containsKey("reasoningContent")).count();
        assertThat(reasoningCount).as("metadata 只随首条 assistant 恢复，不复制重复").isEqualTo(1L);
    }

    @Test
    void pendingTurnRawCallIsOmittedAndOnlyStatusTextAppears() {
        Instant t0 = Instant.parse("2026-12-13T00:00:00Z");
        TurnFact pending = new TurnFact("turn-pending", 1L, 2L, null, t0, "SUSPENDED",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("pending-call", 1, "tool_call", "tool-a\u0000{\"secret\":1}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "secret-model-id"))));
        ProjectionInput input = new ProjectionInput("rules", "view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING, "turn-pending")),
                List.of(pending), List.of(), java.util.Set.of("turn-pending"), ToolSchemaSnapshot.empty());

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.messages()).allSatisfy(message ->
                assertThat(message.content()).doesNotContain("secret", "pending-call", "secret-model-id"));
        assertThat(projection.messages()).extracting(ProjectionMessage::content)
                .anyMatch(content -> content.contains("[pending] card-1|CONFIRM|PENDING")
                        && !content.contains("turn-pending"));
        assertThat(projection.messages()).noneMatch(message -> "tool".equals(message.role()));
    }
}
