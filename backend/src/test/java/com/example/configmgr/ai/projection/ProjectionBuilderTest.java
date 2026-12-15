package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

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
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING)),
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
}
