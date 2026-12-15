package com.example.configmgr.ai.context;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.projection.ToolResultView;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CompactionPlannerG4Test {

    private static final Instant T0 = Instant.parse("2026-12-13T00:00:00Z");

    private final CompactionPlanner planner = new CompactionPlanner();

    private static PartFact text(String partId, int seq, String payload) {
        return new PartFact(partId, seq, "text", payload);
    }

    private static MessageFact assistantText(String messageId, long seq, String payload, Map<String, Object> metadata) {
        return new MessageFact(messageId, seq, "assistant", "FINAL",
                List.of(text(messageId + ":text", 1, payload)), metadata);
    }

    private static MessageFact callMessage(String messageId, long seq, String partId, String modelId) {
        return new MessageFact(messageId, seq, "assistant", "FINAL",
                List.of(new PartFact(partId, 1, "tool_call", "tool-a\u0000{\"x\":1}")),
                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelId));
    }

    private static MessageFact resultMessage(String messageId, long seq, String partId, String modelId, String payload) {
        return new MessageFact(messageId, seq, "tool", "FINAL",
                List.of(new PartFact(partId, 1, "tool_result", payload)),
                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelId));
    }

    private static TurnFact turn(String id, long seq, String status, List<MessageFact> messages) {
        return new TurnFact(id, seq, 2L, null, T0, status, messages);
    }

    private static TurnFact toolTurn(String id, long seq, String payload) {
        String partId = id + ":call";
        String modelId = "model-" + id;
        return turn(id, seq, "DONE", List.of(
                callMessage(id + ":assistant", 1L, partId, modelId),
                resultMessage(id + ":tool", 2L, partId, modelId, payload)));
    }

    @Test
    void shrinkToolResultsProtectsLatestClosedAndPendingTurnsAndOnlyShrinksOlderClosed() {
        String huge = "x".repeat(20_000);
        TurnFact older = toolTurn("t1", 1L, "old-" + huge);
        TurnFact latest = toolTurn("t2", 2L, "latest-" + huge);
        TurnFact pending = toolTurn("t3", 3L, "pending-" + huge);
        ProjectionInput input = new ProjectionInput("rules", "view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING, "t3")),
                List.of(older, latest, pending),
                List.of(new ToolResultView("t1", "t1:call", "old-" + huge, null),
                        new ToolResultView("t2", "t2:call", "latest-" + huge, null),
                        new ToolResultView("t3", "t3:call", "pending-" + huge, null)),
                Set.of("t3"), ToolSchemaSnapshot.empty());

        CompactionPlanner.Step1Result result = this.planner.shrinkToolResults(input);

        List<TurnFact> adjusted = result.input().turns();
        String olderPayload = adjusted.get(0).messages().get(1).parts().getFirst().payload();
        String latestPayload = adjusted.get(1).messages().get(1).parts().getFirst().payload();
        String pendingPayload = adjusted.get(2).messages().get(1).parts().getFirst().payload();
        assertThat(olderPayload).as("普通步骤1只收缩更早闭合轮")
                .endsWith("...").hasSizeLessThan(("old-" + huge).length());
        assertThat(latestPayload).as("最新完整闭合轮在步骤1始终保护")
                .isEqualTo("latest-" + huge);
        assertThat(pendingPayload).as("pending轮及之后始终保护")
                .isEqualTo("pending-" + huge);
    }

    @Test
    void dryRunFailsIntegrityOnNonCanonicalReasoningPart() {
        String bigLatest = "L".repeat(80_000);
        TurnFact old = turn("t1", 1L, "DONE", List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                List.of(text("p1", 1, "OLD"), new PartFact("p1-r", 2, "reasoning", "TRUNCATED-REASON")),
                Map.of("reasoningContent", "CANONICAL-REASON"))));
        TurnFact latest = turn("t2", 2L, "DONE", List.of(assistantText("m2", 1L, bigLatest, Map.of())));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(old, latest));

        CompactionPlanner.DryRun dry = this.planner.dryRun(input, 100_000, 8_192, false);

        assertThat(dry.hasPlan()).isFalse();
        assertThat(dry.reason()).isEqualTo(CompactionPlanner.REASON_INTEGRITY_FAILED);
    }

    @Test
    void dryRunFailsIntegrityOnInterleavedToolPairing() {
        TurnFact interleaved = turn("t1", 1L, "DONE", List.of(
                callMessage("m1", 1L, "call-1", "model-1"),
                callMessage("m2", 2L, "call-2", "model-2"),
                resultMessage("m3", 3L, "call-1", "model-1", "r1"),
                resultMessage("m4", 4L, "call-2", "model-2", "r2")));
        TurnFact latest = turn("t2", 2L, "DONE", List.of(
                assistantText("m5", 1L, "L".repeat(80_000), Map.of())));
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(),
                List.of(interleaved, latest));

        CompactionPlanner.DryRun dry = this.planner.dryRun(input, 100_000, 8_192, false);

        assertThat(dry.hasPlan()).isFalse();
        assertThat(dry.reason()).isEqualTo(CompactionPlanner.REASON_INTEGRITY_FAILED);
    }

    @Test
    void dryRunFailsIntegrityOnMissingCallAndCrossTurnPairing() {
        String big = "L".repeat(80_000);
        TurnFact missingResult = turn("t1", 1L, "DONE", List.of(callMessage("m1", 1L, "call-1", "model-1")));
        TurnFact latest = turn("t2", 2L, "DONE", List.of(assistantText("m2", 1L, big, Map.of())));
        assertThat(this.planner.dryRun(new ProjectionInput("rules", "view", List.of(),
                List.of(missingResult, latest)), 100_000, 8_192, false).reason())
                .isEqualTo(CompactionPlanner.REASON_INTEGRITY_FAILED);

        TurnFact callTurn = turn("c1", 1L, "DONE", List.of(callMessage("m1", 1L, "call-x", "model-x")));
        TurnFact resultTurn = turn("c2", 2L, "DONE", List.of(
                resultMessage("m2", 1L, "call-x", "model-x", "r"),
                assistantText("m2t", 2L, big, Map.of())));
        assertThat(this.planner.dryRun(new ProjectionInput("rules", "view", List.of(),
                List.of(callTurn, resultTurn)), 100_000, 8_192, false).reason())
                .isEqualTo(CompactionPlanner.REASON_INTEGRITY_FAILED);
    }

    @Test
    void summaryDeltaExcludesReasoningAndPendingRawCardsAndCardsUseOnlyStatusText() {
        String big = "L".repeat(80_000);
        TurnFact old = turn("t1", 1L, "DONE", List.of(
                assistantText("m1", 1L, "OLD-BODY", Map.of("reasoningContent", "SECRET-REASONING"))));
        TurnFact latest = turn("t2", 2L, "DONE", List.of(assistantText("m2", 1L, big, Map.of())));
        TurnFact pending = turn("t3", 3L, "SUSPENDED", List.of(
                new MessageFact("m3", 1L, "assistant", "FINAL",
                        List.of(new PartFact("pending-call", 1, "tool_call", "tool-a\u0000{\"secret\":1}")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "pending-model"))));
        ProjectionInput input = new ProjectionInput("rules", "view",
                List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING, "t3")),
                List.of(old, latest, pending), List.of(), Set.of("t3"), ToolSchemaSnapshot.empty());

        CompactionPlanner.DryRun dry = this.planner.dryRun(input, 100_000, 8_192, false);

        assertThat(dry.hasPlan()).isTrue();
        SummaryRequest request = dry.summaryRequest();
        assertThat(request.deltaSegments().toString()).contains("OLD-BODY")
                .doesNotContain("SECRET-REASONING", "L".repeat(100), "pending-model", "secret");
        assertThat(request.businessPrefix()).contains("[pending] card-1|CONFIRM|PENDING")
                .doesNotContain("t3", "pending-model", "secret");
    }

    @Test
    void overflowDryRunKeepsLatestClosedTurnOutOfSummaryCandidatesAndDelta() {
        TurnFact old = turn("t1", 1L, "DONE", List.of(assistantText("m1", 1L, "OLD-CONTENT", Map.of())));
        TurnFact latest = turn("t2", 2L, "DONE", List.of(assistantText("m2", 1L, "LATEST-CONTENT-" + "L".repeat(80_000), Map.of())));

        CompactionPlanner.DryRun dry = this.planner.dryRun(new ProjectionInput("rules", "view", List.of(),
                List.of(old, latest)), 100_000, 8_192, true);

        assertThat(dry.hasPlan()).isTrue();
        assertThat(dry.toSeq()).isLessThan(2L);
        assertThat(dry.summaryRequest().deltaSegments().toString())
                .contains("OLD-CONTENT").doesNotContain("LATEST-CONTENT-");
    }
}
