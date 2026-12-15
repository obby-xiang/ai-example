package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B3d-b：run 与 turn 的身份分离。
 *
 * <p>runId 是这一轮 Redis 键的身份，turnId 是 B1 事实的身份。新 run 复用原 turn 时，
 * 事实写入必须继续落回原 turn（同 turn 替换），不得按新 runId 再建一条 user/tool_call。
 */
class ResilientChatServiceTurnIdentityTest {

    private static final String SESSION = "conv-b3d-b";

    private static final String RUN_A = TestRunIds.of(SESSION, "turn-a");

    private static final String RUN_B = TestRunIds.of(SESSION, "turn-b");

    private static final String TURN = "turn-b3d-b-1";

    private static final String REQUEST_TEXT = "你好";

    @Test
    void newRunAppendDoesNotDuplicateUserOrToolCall() {
        B1TestFactStore facts = new B1TestFactStore();
        ResilientChatService service = serviceFor(facts, snapshot(RUN_A, TURN, "req-a"));

        invokeAppend(service, RUN_A, history("req-a"));

        RunSnapshot reused = snapshot(RUN_B, TURN, "req-b");
        ResilientChatService second = serviceFor(facts, reused);
        invokeAppend(second, RUN_B, history("req-b"));

        List<TurnFact> turns = facts.turns(SESSION);
        assertThat(turns).as("两个 run 复用同一 turn，B1 只能有一条 turn").hasSize(1);
        TurnFact turn = turns.getFirst();
        assertThat(turn.turnId()).isEqualTo(TURN);
        assertThat(countRole(turn, "user")).as("user 事实不得因新 run 再写一份").isEqualTo(1);
        assertThat(countPart(turn, "tool_call")).as("tool_call 事实不得因新 run 再写一份").isEqualTo(1);
        assertThat(partIds(turn, "tool_call")).containsExactly(TURN + ":m2:tool:1");
    }

    @Test
    void newRunAppendKeepsOneTurnOneUserAndOneToolCallWithoutMinusSeven() {
        B1TestFactStore facts = new B1TestFactStore();
        ResilientChatService first = serviceFor(facts, snapshot(RUN_A, TURN, "req-a"));
        ResilientChatService second = serviceFor(facts, snapshot(RUN_B, TURN, "req-b"));

        assertThatCode(() -> {
            invokeAppend(first, RUN_A, history("req-a"));
            invokeAppend(second, RUN_B, history("req-b"));
        }).as("同 turn 复用不得触发 B1 -7（toolCallId reused across turns）")
                .doesNotThrowAnyException();

        TurnFact turn = facts.turns(SESSION).getFirst();
        assertThat(facts.turns(SESSION)).hasSize(1);
        assertThat(turn.turnId()).isEqualTo(TURN);
        assertThat(countRole(turn, "user")).isEqualTo(1);
        assertThat(countPart(turn, "tool_call")).isEqualTo(1);
        assertThat(countPart(turn, "tool_result")).isEqualTo(1);
        assertThat(facts.appendedPending()).as("同 turn 复用不得再产生重复 pending 卡").isEmpty();
    }

    @Test
    void createAssignsTurnIdAndExplicitTurnIdIsKeptForTheNewRun() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        RunStore store = new RunStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot first = store.create(RUN_A, SESSION, AiContext.empty(), List.of(new UserMessage(REQUEST_TEXT)),
                    new com.example.configmgr.ai.memory.MessageJsonCodec(), 7L, "model-x",
                    new RunSnapshot.FrozenParams(null, null, 4096, false), "req-a", REQUEST_TEXT, 1_000L);
            assertThat(first.getTurnId()).as("创建时必须明确 turn 身份").isNotBlank().isNotEqualTo(RUN_A);

            RunSnapshot second = store.createWithTurnId(first.getTurnId(), RUN_B, SESSION, AiContext.empty(),
                    List.of(new UserMessage(REQUEST_TEXT)),
                    new com.example.configmgr.ai.memory.MessageJsonCodec(), 7L, "model-x",
                    new RunSnapshot.FrozenParams(null, null, 4096, false), "req-b", REQUEST_TEXT, 1_000L);
            assertThat(second.getRunId()).isEqualTo(RUN_B);
            assertThat(second.getTurnId()).as("新 run 复用原 turn 时必须保留显式 turnId")
                    .isEqualTo(first.getTurnId());
        }
    }

    private static ResilientChatService serviceFor(B1TestFactStore facts, RunSnapshot snapshot) {
        RunStore runStore = mock(RunStore.class);
        when(runStore.get(snapshot.getRunId())).thenReturn(snapshot);
        ResilientChatService service = new ResilientChatService(null, null, runStore, null, null,
                mock(ContextBuilder.class), null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", facts);
        return service;
    }

    private static RunSnapshot snapshot(String runId, String turnId, String clientRequestId) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setTurnId(turnId);
        snapshot.setSessionId(SESSION);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setClientRequestId(clientRequestId);
        snapshot.setRequestText(REQUEST_TEXT);
        snapshot.setCreatedAtMs(1_000L);
        return snapshot;
    }

    private static List<Message> history(String clientRequestId) {
        return List.of(
                new UserMessage(REQUEST_TEXT),
                AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("call-b3d-b", "function", "tool-x", "{\"q\":1}"))).build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("call-b3d-b", "tool-x", "ok"))).build());
    }

    private static void invokeAppend(ResilientChatService service, String runId, List<Message> history) {
        ReflectionTestUtils.invokeMethod(service, "appendTurnFacts", runId, SESSION, history, "RUNNING");
    }

    private static long countRole(TurnFact turn, String role) {
        return turn.messages().stream().filter(message -> role.equals(message.role())).count();
    }

    private static long countPart(TurnFact turn, String kind) {
        return turn.messages().stream().flatMap(message -> message.parts().stream())
                .filter(part -> kind.equals(part.kind())).count();
    }

    private static List<String> partIds(TurnFact turn, String kind) {
        return turn.messages().stream().flatMap(message -> message.parts().stream())
                .filter(part -> kind.equals(part.kind())).map(PartFact::partId).toList();
    }
}
