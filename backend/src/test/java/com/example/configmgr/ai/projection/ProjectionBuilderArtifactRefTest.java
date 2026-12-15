package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProjectionBuilderArtifactRefTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final ProjectionBuilder builder = new ProjectionBuilder();

    private static ArtifactRef ref(String sha256) {
        return new ArtifactRef("file-1", 3L, sha256, "报告.xlsx", "application/vnd.ms-excel",
                4096L, "导出完成", "预览文本");
    }

    private static TurnFact turn() {
        return new TurnFact("turn-1", 1L, 2L, null, Instant.parse("2026-12-13T00:00:00Z"), "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                                List.of(new PartFact("call-1", 1, "tool_call", "read_file\u0000{}")),
                                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1")),
                        new MessageFact("m2", 2L, "tool", "FINAL",
                                List.of(new PartFact("call-1", 1, "artifact_ref",
                                        "{\"artifactId\":\"file-1\",\"version\":3}")),
                                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));
    }

    @Test
    void artifactRefRendersEnvelopeAndVerifiableWithoutFullText() {
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(turn()),
                List.of(new ToolResultView("turn-1", "call-1", "SECRET-FULL-TEXT",
                        "summary-should-not-render", ref(SHA))));

        ModelProjection projection = this.builder.build(input);

        String content = projection.messages().stream().filter(message -> "tool".equals(message.role()))
                .findFirst().orElseThrow().content();
        assertThat(content).contains("\"artifactId\":\"file-1\"", "\"version\":3",
                "\"sha256\":\"" + SHA + "\"", "\"name\":\"报告.xlsx\"",
                "\"mime\":\"application/vnd.ms-excel\"", "\"size\":4096",
                "\"summary\":\"导出完成\"", "\"preview\":\"预览文本\"", "\"verifiable\":true");
        assertThat(content).doesNotContain("SECRET-FULL-TEXT", "summary-should-not-render",
                "\"content\"", "\"url\"", "\"path\"", "\"toolCallId\"");
    }

    @Test
    void unverifiableArtifactRefIsMarked() {
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(turn()),
                List.of(new ToolResultView("turn-1", "call-1", null, null, ref(null))));

        String content = this.builder.build(input).messages().stream()
                .filter(message -> "tool".equals(message.role()))
                .findFirst().orElseThrow().content();

        assertThat(content).contains("\"sha256\":null", "\"verifiable\":false");
    }

    @Test
    void artifactRefWithoutViewFailsClosed() {
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(turn()));

        assertThatThrownBy(() -> this.builder.build(input))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void pairedToolCallIsRenderedWhenArtifactRefCompletesIt() {
        ProjectionInput input = new ProjectionInput("rules", "view", List.of(), List.of(turn()),
                List.of(new ToolResultView("turn-1", "call-1", null, null, ref(SHA))));

        ModelProjection projection = this.builder.build(input);

        assertThat(projection.messages()).filteredOn(message -> "assistant".equals(message.role()))
                .flatExtracting(ProjectionMessage::toolCalls)
                .extracting(ProjectionToolCall::id)
                .containsExactly("model-call-1");
        assertThat(projection.messages()).filteredOn(message -> "tool".equals(message.role()))
                .extracting(ProjectionMessage::toolCallId)
                .containsExactly("model-call-1");
    }

}
