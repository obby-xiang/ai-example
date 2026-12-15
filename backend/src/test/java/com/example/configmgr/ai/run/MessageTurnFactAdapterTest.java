package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MessageTurnFactAdapterTest {

    private final MessageTurnFactAdapter adapter = new MessageTurnFactAdapter();

    @Test
    void multiToolCallsStayAdjacentWithTheirResults() {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("answer")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-a", "function", "tool-a", "{}"),
                        new AssistantMessage.ToolCall("call-b", "function", "tool-b", "{}")))
                .build();
        ToolResponseMessage responses = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call-a", "tool-a", "result-a"),
                        new ToolResponseMessage.ToolResponse("call-b", "tool-b", "result-b")))
                .build();
        List<Message> history = List.of(new UserMessage("go"), assistant, responses);

        MessageTurnFactAdapter.AdaptedTurn adapted = this.adapter.adapt("turn-1", 2L, "req-1",
                "DONE", Instant.parse("2026-12-13T00:00:00Z"), history);

        assertThat(adapted.turn().messages()).extracting(MessageFact::role)
                .containsExactly("user", "assistant", "tool", "assistant", "tool");
        assertThat(adapted.turn().messages()).extracting(MessageFact::parts)
                .satisfies(parts -> {
                    assertThat(parts.get(1)).extracting(PartFact::kind)
                            .containsExactly("text", "tool_call");
                    assertThat(parts.get(1).getFirst().partId()).isEqualTo("turn-1:m2:text");
                    assertThat(parts.get(1).getLast().partId()).isEqualTo("turn-1:m2:tool:1");
                    assertThat(parts.get(2).getFirst().kind()).isEqualTo("tool_result");
                    assertThat(parts.get(2).getFirst().partId()).isEqualTo("turn-1:m2:tool:1");
                    assertThat(parts.get(3).getFirst().kind()).isEqualTo("tool_call");
                    assertThat(parts.get(3).getFirst().partId()).isEqualTo("turn-1:m3:tool:1");
                    assertThat(parts.get(4).getFirst().kind()).isEqualTo("tool_result");
                    assertThat(parts.get(4).getFirst().partId()).isEqualTo("turn-1:m3:tool:1");
                });
        assertThat(adapted.unresolvedToolCallIds()).isEmpty();
        assertThat(adapted.turn().status()).isEqualTo("DONE");
    }

    @Test
    void unresolvedToolCallDoesNotFabricateResult() {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-x", "function", "tool-x", "{}")))
                .build();

        MessageTurnFactAdapter.AdaptedTurn adapted = this.adapter.adapt("turn-1", 2L, "req-1",
                "DONE", Instant.parse("2026-12-13T00:00:00Z"),
                List.of(new UserMessage("go"), assistant));

        assertThat(adapted.turn().messages()).extracting(MessageFact::role)
                .containsExactly("user", "assistant");
        assertThat(adapted.turn().messages().getLast().parts()).extracting(PartFact::kind)
                .containsExactly("tool_call");
        assertThat(adapted.turn().messages().getLast().parts().getFirst().partId())
                .isEqualTo("turn-1:m2:tool:1");
        assertThat(adapted.turn().messages().getLast().metadata())
                .containsEntry("toolCallId", "call-x");
        assertThat(adapted.turn().status()).isEqualTo("SUSPENDED");
        assertThat(adapted.unresolvedToolCallIds()).containsExactly("call-x");
    }

    @Test
    void epochAndClientRequestIdAreCarriedForB1Append() {
        TurnFact turn = this.adapter.adapt("turn-9", 7L, "client-9", "DONE",
                Instant.parse("2026-12-13T00:00:00Z"), List.of(new UserMessage("hi"))).turn();

        assertThat(turn.turnId()).isEqualTo("turn-9");
        assertThat(turn.epoch()).isEqualTo(7L);
        assertThat(turn.clientRequestId()).isEqualTo("client-9");
        assertThat(turn.messages()).extracting(MessageFact::parts)
                .anySatisfy(parts -> assertThat(parts).extracting(PartFact::payload).contains("hi"));
    }
}
